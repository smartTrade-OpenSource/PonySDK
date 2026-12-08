/*
 * Copyright (c) 2017 PonySDK
 *  Owners:
 *  Luciano Broussal  <luciano.broussal AT gmail.com>
 *  Mathieu Barbier   <mathieu.barbier AT gmail.com>
 *  Nicolas Ciaravola <nicolas.ciaravola.pro AT gmail.com>
 *
 *  WebSite:
 *  http://code.google.com/p/pony-sdk/
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */

package com.ponysdk.core.server.application;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.ponysdk.core.util.StringIntMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A bidirectional mapping between strings and numeric IDs for protocol optimization.
 * <p>
 * This dictionary enables string interning in the WebSocket protocol, replacing
 * frequently used strings with compact numeric IDs to reduce bandwidth consumption.
 * </p>
 * <p>
 * Supports LFU eviction: when the dictionary is full, the least-frequently-used
 * non-pre-seeded entry is evicted to make room for new strings. Evicted IDs are
 * reused, and the client is notified via a DICTIONARY_ADD with the same ID.
 * </p>
 * <p>
 * Thread safety: This class is NOT thread-safe. It should only be accessed
 * within the UIContext lock (via UIContext.execute()).
 * </p>
 */
public class StringDictionary {

    private static final Logger log = LoggerFactory.getLogger(StringDictionary.class);

    /**
     * Sentinel value returned when a string cannot be interned.
     */
    public static final int NOT_INTERNED = -1;

    /**
     * Default maximum number of entries in the dictionary.
     */
    public static final int DEFAULT_MAX_SIZE = 4096;

    /**
     * Default minimum string length required for interning.
     */
    public static final int DEFAULT_MIN_STRING_LENGTH = 4;

    private final int maxSize;
    private final int minStringLength;

    // String -> ID mapping for O(1) lookup
    // String -> ID (open addressing: no Node / boxed Integer per entry)
    private final StringIntMap stringToId;

    // ID -> String mapping for reverse lookup
    private final List<String> idToString;

    // Per-ID usage count (dense array, indexed by ID) — lazily grown
    private int[] usageCount;

    // Snapshot of usageCount at last flush — lazily grown to match usageCount
    private int[] lastFlushedCount;

    // Rotating start position of the LFU scan: spreads evictions across equally-cold entries
    // instead of always recycling the lowest id.
    private int evictionCursor;

    // Number of pre-seeded entries (IDs 0..preSeedCount-1 are known by client at startup)
    private int preSeedCount;


    // Tracks which IDs have been sent to the client (via DICTIONARY_ADD)
    // Pre-seeded entries must be sent as ADD on first use since the client doesn't know them yet
    private final BitSet sentToClient;

    /**
     * Max evictions allowed per flush cycle — configurable via constructor.
     */
    private final int maxEvictionsPerFlush;

    /** Evictions performed in the current flush cycle — reset by {@link #resetEvictionBudget()}. */
    private int evictionsThisFlush = 0;

    // Optional shared provider for frequency reporting
    private SharedDictionaryProvider sharedProvider;

    /**
     * Second-use admission: a string enters the dictionary only the second time it is written. A value
     * seen once (unique tooltip, one-off label, rarely repeated price) is sent inline: its DICTIONARY_ADD
     * would never be amortized, it would occupy a slot (and keep the String alive) for nothing, and
     * its fresh id bytes defeat the deflater's matching. Off by default for direct users of this class;
     * the UIContext enables it from {@link ApplicationConfiguration#isStringDictionaryAdmitOnSecondUse()}.
     */
    private boolean admitOnSecondUse;

    /**
     * Strings seen once, as hashes only (never references), in 2-way LRU buckets; overflow forgets the oldest.
     * A false match (two strings with the same tag) only admits a string one use early. Lazy.
     */
    private char[] seenOnce;
    private static final int SEEN_ONCE_SIZE = 1024; // power of two, 2 KB per session once used

    /** Adaptive eviction, or null for the LFU scan. See {@link #setAdaptiveEviction(boolean)}. */
    private Adaptive adaptive;

    public StringDictionary() {
        this(DEFAULT_MAX_SIZE, DEFAULT_MIN_STRING_LENGTH, 32);
    }

    public StringDictionary(final int maxSize, final int minStringLength) {
        this(maxSize, minStringLength, 32);
    }

    public StringDictionary(final int maxSize, final int minStringLength, final int maxEvictionsPerFlush) {
        if (maxSize <= 0) throw new IllegalArgumentException("maxSize must be positive: " + maxSize);
        if (minStringLength < 0) throw new IllegalArgumentException("minStringLength must be non-negative: " + minStringLength);
        if (maxEvictionsPerFlush < 0) throw new IllegalArgumentException("maxEvictionsPerFlush must be non-negative: " + maxEvictionsPerFlush);
        this.maxSize = maxSize;
        this.minStringLength = minStringLength;
        this.maxEvictionsPerFlush = maxEvictionsPerFlush;
        // ids are in [0, maxSize): packed map, the hash tag shares the id's int
        this.stringToId = new StringIntMap(16, maxSize - 1);
        this.idToString = new ArrayList<>();
        // Start small — arrays grow on demand up to maxSize
        final int initialArraySize = Math.min(64, maxSize);
        this.usageCount = new int[initialArraySize];
        // lastFlushedCount: allocated by the first flushToSharedProvider (null = nothing flushed yet)
        this.sentToClient = new BitSet();
        this.preSeedCount = 0;
    }

    /**
     * Ensures the usageCount and lastFlushedCount arrays can hold the given ID.
     * Grows by doubling (capped at maxSize) to amortize allocation cost.
     */
    private void ensureArrayCapacity(final int id) {
        if (id < usageCount.length) return;
        final int newLen = Math.min(maxSize, Math.max(id + 1, usageCount.length * 2));
        usageCount = java.util.Arrays.copyOf(usageCount, newLen);
        if (lastFlushedCount != null) lastFlushedCount = java.util.Arrays.copyOf(lastFlushedCount, newLen);
        if (adaptive != null) adaptive.score = java.util.Arrays.copyOf(adaptive.score, newLen);
    }

    /**
     * Pre-seeds the dictionary with strings from the shared provider.
     * These entries are assigned IDs starting from 0 and are assumed to be
     * already known by the client, so they never need a DICTIONARY_ADD on the wire.
     * <p>
     * Must be called before any regular {@link #intern(String)} calls.
     * </p>
     *
     * @param provider The shared dictionary provider (may be null)
     */
    public void initFromSharedProvider(final SharedDictionaryProvider provider) {
        this.sharedProvider = provider;
        if (provider == null) return;

        final List<String> seeds = provider.getPreSeedStrings();
        for (final String s : seeds) {
            if (idToString.size() >= maxSize) break;
            if (s != null && !s.isEmpty() && !stringToId.containsKey(s)) {
                final int id = idToString.size();
                stringToId.put(s, id);
                idToString.add(s);
                ensureArrayCapacity(id);
                usageCount[id] = 0;
            }
        }
        this.preSeedCount = idToString.size();
    }

    /**
     * Returns true if the given ID corresponds to a pre-seeded entry.
     */
    public boolean isPreSeeded(final int id) {
        return id >= 0 && id < preSeedCount;
    }

    /**
     * Returns the number of pre-seeded entries.
     */
    public int getPreSeedCount() {
        return preSeedCount;
    }

    /**
     * Gets or creates an ID for the given string.
     * If the dictionary is full, evicts the least-frequently-used non-pre-seeded entry.
     *
     * @param value The string to intern
     * @return The string ID, or {@link #NOT_INTERNED} if the string cannot be interned
     */
    public int intern(final String value) {
        if (!canIntern(value)) {
            return NOT_INTERNED;
        }

        final int existingId = stringToId.get(value);
        if (existingId != StringIntMap.MISSING) {
            trackUsage(existingId);
            return existingId;
        }

        final int newId = allocateId();
        if (newId == NOT_INTERNED) {
            return NOT_INTERNED;
        }

        stringToId.put(value, newId);
        if (newId < idToString.size()) {
            idToString.set(newId, value);
        } else {
            idToString.add(value);
        }
        ensureArrayCapacity(newId);
        usageCount[newId] = 0;
        if (adaptive != null) adaptive.score[newId] = 0;
        trackUsage(newId);
        return newId;
    }

    public void setAdmitOnSecondUse(final boolean admitOnSecondUse) {
        this.admitOnSecondUse = admitOnSecondUse;
    }

    public boolean isAdmitOnSecondUse() {
        return admitOnSecondUse;
    }

    /**
     * Adaptive eviction (off by default): a decision in constant time that learns how fast to forget.
     * <ul>
     * <li>admission: an approximate frequency of every candidate (count-min sketch, 4 KB) replaces the second-use
     * filter; a string is a candidate from its second estimated use;</li>
     * <li>victim: the least valuable of {@value Adaptive#SAMPLES} entries taken from a rotating cursor (score x bytes
     * saved by a reference), instead of a scan of the whole dictionary;</li>
     * <li>replacement: only if the candidate's estimated frequency beats the victim's (TinyLFU), so an addition is
     * paid for by a string that comes back more;</li>
     * <li>forgetting: one score halved every P decisions and one sketch cell every
     * {@value Adaptive#SKETCH_AGING_PERIOD}; P is learnt from the reference rate of the last
     * {@value Adaptive#RATE_WINDOW} decisions: halved when it drops by more than 3 points, doubled (up to
     * {@value Adaptive#MAX_AGING_PERIOD}) when it holds.</li>
     * </ul>
     * No allocation on the decision path once the arrays are sized. Usage counts, the shared provider and the
     * eviction budget per flush are unchanged. Call before the first use of the dictionary.
     */
    public void setAdaptiveEviction(final boolean adaptiveEviction) {
        if (adaptiveEviction == (adaptive != null)) return;
        adaptive = adaptiveEviction ? new Adaptive(usageCount.length) : null;
    }

    public boolean isAdaptiveEviction() {
        return adaptive != null;
    }

    /** True the second time a hash is presented (and forgets it); false the first time (and records it). */
    private boolean seenBefore(final String value) {
        int h = value.hashCode() * 0x9E3779B9;
        h ^= h >>> 15;
        // 16-bit tag from bits not used by the bucket index; never 0 (= empty slot)
        final char tag = (char) (h | 1);
        if (seenOnce == null) seenOnce = new char[SEEN_ONCE_SIZE];
        // 2-way buckets with LRU replacement: [2k] newest, [2k+1] older. A burst of one-off values
        // then evicts the oldest candidate of a bucket, not a repeated value just recorded.
        final char[] f = seenOnce;
        final int i = ((h >>> 22) & (SEEN_ONCE_SIZE / 2 - 1)) << 1;
        if (f[i] == tag) {
            f[i] = f[i + 1];
            f[i + 1] = 0;
            return true;
        }
        if (f[i + 1] == tag) {
            f[i + 1] = 0;
            return true;
        }
        f[i + 1] = f[i];
        f[i] = tag;
        return false;
    }

    /**
     * Result holder for {@link #internOrGet(String)} to avoid double HashMap lookups.
     */
    public static final class InternResult {
        private static final long EXISTING_FLAG = 1L << 32;

        /** Sentinel: string could not be interned */
        public static final long NOT_FOUND = encodeRaw(NOT_INTERNED, false);

        private InternResult() {}

        public static long ofExisting(final int id) {
            return encodeRaw(id, true);
        }

        public static long ofNew(final int id) {
            return encodeRaw(id, false);
        }

        private static long encodeRaw(final int id, final boolean existing) {
            return (existing ? EXISTING_FLAG : 0L) | (id & 0xFFFFFFFFL);
        }

        public static int id(final long result) {
            return (int) result;
        }

        public static boolean isExisting(final long result) {
            return (result & EXISTING_FLAG) != 0;
        }
    }

    /**
     * Single-pass intern: looks up the string and, if absent, adds it.
     * If the dictionary is full, evicts the least-frequently-used entry.
     *
     * @param value The string to intern
     * @return Encoded result (use InternResult to decode), or InternResult.NOT_FOUND
     */
    public long internOrGet(final String value) {
        if (!canIntern(value)) {
            return InternResult.NOT_FOUND;
        }

        final int existingId = stringToId.get(value);
        if (existingId != StringIntMap.MISSING) {
            trackUsage(existingId);
            // If this ID was never sent to the client, treat it as new (needs DICTIONARY_ADD)
            if (!sentToClient.get(existingId)) {
                sentToClient.set(existingId);
                if (adaptive != null) adaptive.tick(false);
                return InternResult.ofNew(existingId);
            }
            if (adaptive != null) adaptive.tick(true);
            return InternResult.ofExisting(existingId);
        }

        if (adaptive != null) {
            adaptive.tick(false);
            final int newId = adaptive.admit(value);
            return newId == NOT_INTERNED ? InternResult.NOT_FOUND : InternResult.ofNew(insert(value, newId, true));
        }

        if (admitOnSecondUse && !seenBefore(value)) return InternResult.NOT_FOUND;

        final int newId = allocateId();
        if (newId == NOT_INTERNED) {
            return InternResult.NOT_FOUND;
        }
        return InternResult.ofNew(insert(value, newId, admitOnSecondUse));
    }

    /**
     * Maps a new string to the free id, marks it sent (the caller writes the DICTIONARY_ADD) and counts this use.
     * Admitted strings repeat, across sessions too: {@code canonicalize} keeps one instance (JVM string table, weakly
     * held - released once no dictionary references it) instead of one copy per session.
     */
    private int insert(final String value, final int newId, final boolean canonicalize) {
        final String canonical = canonicalize ? value.intern() : value;
        stringToId.put(canonical, newId);
        if (newId < idToString.size()) {
            idToString.set(newId, canonical);
        } else {
            idToString.add(canonical);
        }
        ensureArrayCapacity(newId);
        usageCount[newId] = 0;
        if (adaptive != null) adaptive.score[newId] = 0;
        sentToClient.set(newId);
        trackUsage(newId);
        return newId;
    }

    /**
     * Allocates an ID for a new entry.
     * - Uses the free list first (previously evicted IDs).
     * - Grows the dictionary if below maxSize.
     * - If full, evicts the LFU entry — but only if the per-flush eviction budget
     *   ({@code maxEvictionsPerFlush}) has not been exhausted. This prevents a burst
     *   of DICTIONARY_ADD frames (e.g. 1960/tick from a grid) from saturating the socket buffer.
     *   Strings that exceed the budget are simply sent inline (not interned).
     *
     * @return an available ID, or NOT_INTERNED if the dictionary is full and budget exhausted
     */
    private int allocateId() {
        if (idToString.size() < maxSize) {
            return idToString.size();
        }
        // Full — evict only if budget allows
        if (evictionsThisFlush >= maxEvictionsPerFlush) {
            return NOT_INTERNED;
        }
        final int evicted = evictLFU();
        if (evicted != NOT_INTERNED) evictionsThisFlush++;
        return evicted;
    }

    public void resetEvictionBudget() {
        evictionsThisFlush = 0;
    }

    /**
     * Forgets which entries the client knows about, so every id is re-announced with a
     * DICTIONARY_ADD on its next use. Server-side mappings and usage counts are kept.
     * <p>
     * Call this when the client-side cache can no longer be trusted, typically on transparent
     * reconnection: DICTIONARY_ADD frames still in flight when the old socket dropped never reached
     * the client, and a later reference to such an id would fail with "Unknown dictionary ID".
     * Re-announcing reuses the same ids, so a client that did receive them just overwrites the slot.
     */
    public void resetClientSync() {
        sentToClient.clear();
    }

    /**
     * Finds and evicts the least-frequently-used non-pre-seeded entry.
     * <p>
     * Linear scan over the dense {@code usageCount} array: O(maxSize) per eviction, but evictions are
     * capped per flush cycle and only happen once the dictionary is full, whereas the previous sorted
     * frequency index charged a TreeMap + boxed-set update on <em>every</em> dictionary hit. The scan
     * starts at a rotating cursor (fair among equally-cold entries) and stops early on an entry used
     * at most once, which is the minimum for a live entry.
     *
     * @return the evicted ID, or NOT_INTERNED if no evictable entry exists
     */
    private int evictLFU() {
        final int size = idToString.size();
        final int candidates = size - preSeedCount;
        if (candidates <= 0) return NOT_INTERNED; // only pre-seeded entries — never evicted

        int idx = evictionCursor >= preSeedCount && evictionCursor < size ? evictionCursor : preSeedCount;
        int victim = idx;
        int victimCount = usageCount[idx];
        // Every slot holds a string: an evicted one is refilled by the caller at once. A single use is the least
        for (int n = 1; n < candidates && victimCount > 1; n++) {
            if (++idx == size) idx = preSeedCount;
            final int count = usageCount[idx];
            if (count < victimCount) {
                victim = idx;
                victimCount = count;
            }
        }

        evictionCursor = victim + 1;
        evict(victim);
        return victim;
    }

    /** Frees an id: the caller refills it at once. */
    private void evict(final int victim) {
        stringToId.remove(idToString.get(victim));
        idToString.set(victim, null);
        usageCount[victim] = 0;
        if (lastFlushedCount != null) lastFlushedCount[victim] = 0;
        sentToClient.clear(victim);
    }

    private void trackUsage(final int id) {
        // Saturating increment — a plain int write, no allocation on the hot path
        if (usageCount[id] != Integer.MAX_VALUE) usageCount[id]++;
        if (adaptive != null) {
            final int score = adaptive.score[id] + 1;
            adaptive.score[id] = score - (score >>> 31); // saturates at Integer.MAX_VALUE, scores are never negative
        }
    }

    /** The current score aging period of the adaptive eviction, or 0 when it is off: for tests. */
    int adaptiveAgingPeriod() {
        return adaptive == null ? 0 : adaptive.agingPeriod;
    }

    /** State of the adaptive eviction: see {@link #setAdaptiveEviction(boolean)}. */
    private final class Adaptive {
        static final int SAMPLES = 32;
        static final int SKETCH_SIZE = 4096; // power of two, one byte per cell
        static final int SKETCH_AGING_PERIOD = 64;
        static final int RATE_WINDOW = 4096;
        static final int MAX_AGING_PERIOD = 64;

        /** Usage counts that forget, beside {@link #usageCount} which feeds the shared provider and the hit rate. */
        int[] score;
        final byte[] sketch = new byte[SKETCH_SIZE];
        int agingPeriod = 16, sinceAging, agingCursor;
        int sinceSketchAging, sketchCursor, sampleCursor;
        int windowDecisions, windowRefs, lastRatePercent = -1;

        Adaptive(final int length) {
            score = new int[length];
        }

        /** One decision on an eligible string: aging steps and, every window, the aging period. */
        void tick(final boolean reference) {
            if (++sinceAging >= agingPeriod) {
                sinceAging = 0;
                if (agingCursor >= score.length) agingCursor = 0;
                score[agingCursor++] >>>= 1;
            }
            if (++sinceSketchAging >= SKETCH_AGING_PERIOD) {
                sinceSketchAging = 0;
                sketch[sketchCursor] = (byte) ((sketch[sketchCursor] & 0xFF) >>> 1);
                sketchCursor = (sketchCursor + 1) & (SKETCH_SIZE - 1);
            }
            if (reference) windowRefs++;
            if (++windowDecisions < RATE_WINDOW) return;
            final int rate = windowRefs * 100 / windowDecisions;
            if (lastRatePercent >= 0) {
                if (rate < lastRatePercent - 3) agingPeriod = Math.max(1, agingPeriod >> 1);
                else if (rate >= lastRatePercent) agingPeriod = Math.min(MAX_AGING_PERIOD, agingPeriod << 1);
            }
            lastRatePercent = rate;
            windowDecisions = 0;
            windowRefs = 0;
        }

        /** The id for a new string, or NOT_INTERNED: estimated once only, budget spent, or worth less than its victim. */
        int admit(final String value) {
            final int estimate = touch(value.hashCode(), true);
            if (estimate < 2) return NOT_INTERNED;
            final int size = idToString.size();
            if (size < maxSize) return size;
            if (evictionsThisFlush >= maxEvictionsPerFlush) return NOT_INTERNED;
            final int victim = sampleVictim(size);
            if (victim == NOT_INTERNED || estimate <= touch(idToString.get(victim).hashCode(), false)) return NOT_INTERNED;
            evict(victim);
            evictionsThisFlush++;
            return victim;
        }

        /** The entry of least expected value among SAMPLES non-pre-seeded ones from a rotating cursor. */
        private int sampleVictim(final int size) {
            final int candidates = size - preSeedCount;
            if (candidates <= 0) return NOT_INTERNED;
            int victim = NOT_INTERNED;
            long least = Long.MAX_VALUE;
            for (int n = Math.min(SAMPLES, candidates); n > 0; n--) {
                if (sampleCursor < preSeedCount || sampleCursor >= size) sampleCursor = preSeedCount;
                final int i = sampleCursor++;
                // a reference saves the string's bytes minus the id's
                final long value = (long) score[i] * Math.max(1, idToString.get(i).length() - 2);
                if (value < least) {
                    least = value;
                    victim = i;
                }
            }
            return victim;
        }

        /** Count-min over two cells with conservative update: the estimate after the increment, or as is. */
        private int touch(final int hash, final boolean increment) {
            int h = hash * 0x9E3779B9;
            h ^= h >>> 16;
            final int i = h & (SKETCH_SIZE - 1), j = (h >>> 12) & (SKETCH_SIZE - 1);
            final int ci = sketch[i] & 0xFF, cj = sketch[j] & 0xFF;
            final int min = Math.min(ci, cj);
            if (increment && min < 255) {
                if (ci == min) sketch[i] = (byte) (min + 1);
                if (cj == min) sketch[j] = (byte) (min + 1);
                return min + 1;
            }
            return min;
        }
    }

    /**
     * Gets the ID for an existing string without creating a new entry.
     * Only returns the ID if it has already been sent to the client.
     */
    public int getId(final String value) {
        if (value == null) {
            return NOT_INTERNED;
        }
        final int id = stringToId.get(value);
        if (id != StringIntMap.MISSING && sentToClient.get(id)) {
            trackUsage(id);
            return id;
        }
        return NOT_INTERNED;
    }

    /**
     * Gets the string for a given ID.
     */
    public String getString(final int id) {
        return idToString.get(id);
    }

    /**
     * Checks if a string is eligible for interning.
     */
    public boolean canIntern(final String value) {
        return value != null && !value.isEmpty() && value.length() >= minStringLength;
    }

    /**
     * Returns the current number of active entries in the dictionary.
     */
    public int size() {
        return stringToId.size();
    }

    /**
     * Checks if the dictionary has reached its maximum size with no free slots.
     */
    public boolean isFull() {
        return idToString.size() >= maxSize;
    }

    public int getMaxSize() {
        return maxSize;
    }

    public int getMinStringLength() {
        return minStringLength;
    }

    /**
     * Flushes the per-session frequency deltas to the shared provider.
     * Computes deltas from usageCount vs lastFlushedCount — zero allocation on the hot path.
     */
    public void flushToSharedProvider() {
        if (sharedProvider == null) return;
        final int size = Math.min(idToString.size(), usageCount.length);
        // Once allocated, ensureArrayCapacity grows it with usageCount
        if (lastFlushedCount == null) lastFlushedCount = new int[usageCount.length];
        final Map<String, Long> deltas = new HashMap<>();
        for (int i = 0; i < size; i++) {
            final long delta = (long) usageCount[i] - lastFlushedCount[i];
            if (delta > 0) {
                deltas.put(idToString.get(i), delta);
                lastFlushedCount[i] = usageCount[i];
            }
        }
        if (!deltas.isEmpty()) {
            sharedProvider.recordBulkUsage(deltas);
        }
    }

    /**
     * Share of this session's dictionary uses served as a reference, 0-100 (every use of an entry after its addition;
     * a pre-seeded entry is never added). For a periodic display: unlike {@link #getSessionFrequency()}, no map.
     */
    public int getSessionHitRate() {
        final int size = Math.min(idToString.size(), usageCount.length);
        long uses = 0, references = 0;
        for (int i = 0; i < size; i++) {
            final int count = usageCount[i]; // every use, the one that added the entry included
            if (count == 0) continue;
            uses += count;
            references += isPreSeeded(i) ? count : count - 1;
        }
        return uses > 0 ? (int) (references * 100 / uses) : 0;
    }

    /**
     * Returns the per-session frequency map (for diagnostics).
     * Computed on demand from usageCount — not maintained in a separate map.
     */
    public Map<String, Long> getSessionFrequency() {
        final int size = Math.min(idToString.size(), usageCount.length);
        final Map<String, Long> freq = new HashMap<>(size);
        for (int i = 0; i < size; i++) {
            if (usageCount[i] > 0) freq.put(idToString.get(i), (long) usageCount[i]);
        }
        return java.util.Collections.unmodifiableMap(freq);
    }
}
