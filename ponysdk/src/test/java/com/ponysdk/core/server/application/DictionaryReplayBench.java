/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

package com.ponysdk.core.server.application;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.zip.Deflater;

import com.ponysdk.core.util.StringIntMap;

/**
 * Replays a synthetic, non-stationary day of live updates through the per-session string dictionary and measures, per
 * policy: reference rate per phase and how fast it recovers after a phase change, protocol and deflated bytes, the
 * time of one decision (distribution and worst case) and the bytes it allocates.
 * <p>
 * The day is synthetic: four phases (open, rotation, burst of one-off values, close) drawn from Zipf laws over
 * item pools whose popularity is reshuffled at each phase, plus a constant share of status values and of
 * one-off identifiers. It does not come from a recording. The policies:
 * <ul>
 * <li>{@code off}: no dictionary, every value inline (the reference for bytes);</li>
 * <li>{@code v3}: {@link StringDictionary} as shipped (4096 entries, minimum length 8, admit on second use, LFU scan,
 * 32 evictions per flush);</li>
 * <li>{@code v3-noadmit}, {@code v3-nobudget}: the same with one mechanism off;</li>
 * <li>{@code v3-reconnect}: the same with a transparent reconnection at the start of each phase;</li>
 * <li>{@code lru}: a least-recently-used reference that admits everything;</li>
 * <li>{@code aging-scan}: the prototype's continuous aging with V3's full LFU scan, no gain comparison;</li>
 * <li>{@code aging}: the same prototype without the gain comparison (the sampled victim is always replaced);</li>
 * <li>{@code aging-gain}: a prototype that ages its counters continuously (one halving per decision) and admits a
 * value only when its expected byte gain beats the victim's, the victim taken among 8 sampled entries;</li>
 * <li>{@code belady}: the offline optimum (evicts the entry used again farthest in the future, no admission delay,
 * no budget), an upper bound for the reference rate, not a policy one can run.</li>
 * </ul>
 * A second scenario learns the shared pre-seed on a first day ({@link SharedDictionaryProvider}) and replays a second
 * day with and without it.
 *
 * <pre>./gradlew :ponysdk:dictionaryBench [-Pbench.args="[events per phase] [seed] [explore]"]</pre>
 */
public final class DictionaryReplayBench {

    static final int CAPACITY = 4096;
    static final int MIN_LENGTH = 8;
    static final int BUDGET = 32;
    /** Values written between two flushes (one write cycle of the pusher). */
    static final int TICK = 64;
    static final int WINDOW = 10_000;

    static final int INLINE = 0, ADD = 1, REF = 2;

    // ---- workload -------------------------------------------------------------------------------------------

    static final class Day {
        final String[] text; // by token
        final int[] tokens; // by event
        final int[] phaseStart;
        final String[] phaseName;
        String[] events; // one distinct String per event, as a decoded message would give

        Day(final String[] text, final int[] tokens, final int[] phaseStart, final String[] phaseName) {
            this.text = text;
            this.tokens = tokens;
            this.phaseStart = phaseStart;
            this.phaseName = phaseName;
        }

        int size() {
            return tokens.length;
        }

        /** Fresh String objects, hash not yet computed: the decision pays for it as it would on a live value. */
        void materialize() {
            events = null;
            final String[] e = new String[tokens.length];
            for (int i = 0; i < e.length; i++) e[i] = new String(text[tokens[i]].toCharArray());
            events = e;
        }
    }

    /** Same item universe whatever the seed; the seed drives popularity and one-off values. */
    static Day generate(final long seed, final int perPhase) {
        final Random rnd = new Random(seed);
        final List<String> text = new ArrayList<>();
        final int[] statuses = range(text, 64, i -> STATUS[i % STATUS.length] + (i < STATUS.length ? "" : "_" + i / STATUS.length));
        final int[] a = range(text, 3000, i -> "KX" + String.format(Locale.ROOT, "%010d", 7_000_000L + i * 37L) + ".NODE");
        final int[] bNew = range(text, 4500, i -> String.format(Locale.ROOT, "%s/%s %dM LVL", CODE[i % 12], CODE[(i / 12) % 12], 1 + i / 144));
        final int[] cNew = range(text, 2000, i -> "PEER-" + PEER[i % PEER.length] + "-" + String.format(Locale.ROOT, "%05d", i));
        final int[] b = concat(Arrays.copyOfRange(a, 1500, 3000), bNew);
        final int[] c = concat(Arrays.copyOfRange(a, 0, 2000), cNew);

        final Zipf za = new Zipf(a.length, 1.1), zb = new Zipf(b.length, 1.1), zc = new Zipf(c.length, 1.1);
        final Zipf zs = new Zipf(statuses.length, 0.9);
        final int[] permA = shuffle(a.length, rnd), permB = shuffle(b.length, rnd), permC = shuffle(c.length, rnd);
        final int[] permS = shuffle(statuses.length, rnd);

        final String[] names = {"open", "rotation", "burst", "close"};
        // share of status values, of one-off values; the rest is drawn from the phase pool
        final double[][] mix = {{0.15, 0.10}, {0.15, 0.10}, {0.15, 0.45}, {0.15, 0.10}};
        final int[][] pools = {a, b, b, c};
        final Zipf[] laws = {za, zb, zb, zc};
        final int[][] perms = {permA, permB, permB, permC};

        final int[] tokens = new int[4 * perPhase];
        final int[] start = new int[4];
        long oneOff = 9_000_000_000L + (seed & 0xFFFF) * 1_000_000L;
        for (int p = 0, e = 0; p < 4; p++) {
            start[p] = e;
            for (int k = 0; k < perPhase; k++, e++) {
                final double u = rnd.nextDouble();
                if (u < mix[p][0]) {
                    tokens[e] = statuses[permS[zs.sample(rnd)]];
                } else if (u < mix[p][0] + mix[p][1]) {
                    text.add("TMP-" + oneOff++);
                    tokens[e] = text.size() - 1;
                } else {
                    tokens[e] = pools[p][perms[p][laws[p].sample(rnd)]];
                }
            }
        }
        return new Day(text.toArray(new String[0]), tokens, start, names);
    }

    private static final String[] STATUS = {"PARTIALLY_LOADED", "LOADED", "WAITING_NEW", "CANCELLED", "REJECTED",
                                            "EXPIRED", "PENDING_REMOVE", "REPLACED", "SUSPENDED", "DONE_FOR_NOW",
                                            "STREAMING", "UNVERIFIED", "FIRM_VALUE", "LAST_CALL", "EDITABLE",
                                            "NOT_EDITABLE"};
    private static final String[] CODE = {"ALP", "BET", "GAM", "DEL", "EPS", "ZET", "ETA", "THE", "IOT", "KAP", "LAM",
                                          "MUU"};
    private static final String[] PEER = {"ALFA", "BRVO", "CHAR", "DELT", "ECHO", "FOXT", "GOLF", "HOTL"};

    private interface Namer {
        String name(int i);
    }

    private static int[] range(final List<String> text, final int n, final Namer namer) {
        final int[] ids = new int[n];
        for (int i = 0; i < n; i++) {
            text.add(namer.name(i));
            ids[i] = text.size() - 1;
        }
        return ids;
    }

    private static int[] concat(final int[] x, final int[] y) {
        final int[] r = Arrays.copyOf(x, x.length + y.length);
        System.arraycopy(y, 0, r, x.length, y.length);
        return r;
    }

    private static int[] shuffle(final int n, final Random rnd) {
        final int[] p = new int[n];
        for (int i = 0; i < n; i++) p[i] = i;
        for (int i = n - 1; i > 0; i--) {
            final int j = rnd.nextInt(i + 1);
            final int t = p[i];
            p[i] = p[j];
            p[j] = t;
        }
        return p;
    }

    static final class Zipf {
        final double[] cdf;

        Zipf(final int n, final double s) {
            cdf = new double[n];
            double sum = 0;
            for (int i = 0; i < n; i++) cdf[i] = sum += 1 / Math.pow(i + 1, s);
            for (int i = 0; i < n; i++) cdf[i] /= sum;
        }

        int sample(final Random rnd) {
            final int i = Arrays.binarySearch(cdf, rnd.nextDouble());
            return Math.min(cdf.length - 1, i >= 0 ? i : -i - 1);
        }
    }

    // ---- policies -------------------------------------------------------------------------------------------

    /** One decision per value: {@code kind << 16 | id}. */
    interface Policy {
        int decide(String value);

        /** End of a write cycle (the pusher's flush). */
        default void flush() {}

        /** Transparent reconnection: the client cache is lost. */
        default void reconnect() {}
    }

    static final class V3 implements Policy {
        final StringDictionary d;

        V3(final boolean admit, final int budget, final SharedDictionaryProvider seed) {
            this(admit, budget, seed, false);
        }

        V3(final boolean admit, final int budget, final SharedDictionaryProvider seed, final boolean adaptive) {
            d = new StringDictionary(CAPACITY, MIN_LENGTH, budget);
            d.setAdmitOnSecondUse(admit);
            d.setAdaptiveEviction(adaptive);
            if (seed != null) d.initFromSharedProvider(seed);
        }

        @Override
        public int decide(final String value) {
            final long r = d.internOrGet(value);
            final int id = StringDictionary.InternResult.id(r);
            if (id == StringDictionary.NOT_INTERNED) return INLINE << 16;
            return (StringDictionary.InternResult.isExisting(r) ? REF : ADD) << 16 | id;
        }

        @Override
        public void flush() {
            d.resetEvictionBudget();
        }

        @Override
        public void reconnect() {
            d.resetClientSync();
        }
    }

    static final class Off implements Policy {
        @Override
        public int decide(final String value) {
            return INLINE << 16;
        }
    }

    /** Least recently used, admits every eligible value. A reference for the rate, not allocation-free. */
    static final class Lru implements Policy {
        final LinkedHashMap<String, Integer> map = new LinkedHashMap<>(CAPACITY * 2, 0.75f, true);
        int next;

        @Override
        public int decide(final String value) {
            if (value.length() < MIN_LENGTH) return INLINE << 16;
            final Integer id = map.get(value);
            if (id != null) return REF << 16 | id;
            final int slot;
            if (map.size() < CAPACITY) {
                slot = next++;
            } else {
                final Iterator<Map.Entry<String, Integer>> it = map.entrySet().iterator();
                slot = it.next().getValue();
                it.remove();
            }
            map.put(value, slot);
            return ADD << 16 | slot;
        }
    }

    /** How a candidate is compared with its victim once the dictionary is full. */
    enum Admit {
        /** Always replace the victim (the candidate already passed the second-use doorkeeper). */
        ALWAYS,
        /** Expected byte gain of the candidate against the expected loss of the victim, bytes before compression. */
        GAIN,
        /** TinyLFU: replace only if the candidate's estimated frequency beats the victim's, both read in the sketch. */
        TINYLFU
    }

    /**
     * Online prototype, allocation-free once warm. Every decision costs one hash, two sketch cells, at most one aging
     * step and, on a full miss, {@code samples} candidates for the victim.
     * <ul>
     * <li>{@code samples}: entries examined for the victim, from a rotating cursor ({@link #CAPACITY}: full LFU scan
     * as in V3);</li>
     * <li>{@code agingPeriod}: decisions between two aging steps of the scores (one score halved), 0 for none;</li>
     * <li>{@code sketchPeriod}: the same for the frequency sketch (one cell halved), 0 for none;</li>
     * <li>{@code adaptive}: the scores' period is learnt: halved when the reference rate of the last 4096 decisions drops by
     * more than 3 points, doubled (up to 64) when it does not drop;</li>
     * <li>{@code minUses}: estimated uses before admission (2 = V3's admission on second use).</li>
     * </ul>
     */
    static final class Online implements Policy {
        static final int SKETCH = 4096; // power of two, one byte per cell
        static final int RATE_WINDOW = 4096;
        final StringIntMap map = new StringIntMap(16, CAPACITY - 1);
        final String[] idToString = new String[CAPACITY];
        final int[] score = new int[CAPACITY];
        final byte[] sketch = new byte[SKETCH];
        final int samples, minUses;
        final Admit admit;
        final boolean adaptive;
        final int sketchPeriod;
        int agingPeriod, size, agingCursor, sketchCursor, sampleCursor, evictions, sinceAging, sinceSketchAging;
        int windowDecisions, windowRefs;
        double lastRate = -1;

        Online(final int samples, final int agingPeriod, final boolean adaptive, final Admit admit, final int minUses) {
            this(samples, agingPeriod, agingPeriod, adaptive, admit, minUses);
        }

        Online(final int samples, final int agingPeriod, final int sketchPeriod, final boolean adaptive, final Admit admit,
               final int minUses) {
            this.samples = samples;
            this.agingPeriod = agingPeriod;
            this.sketchPeriod = sketchPeriod;
            this.adaptive = adaptive;
            this.admit = admit;
            this.minUses = minUses;
        }

        @Override
        public int decide(final String value) {
            if (value.length() < MIN_LENGTH) return INLINE << 16;
            if (agingPeriod > 0 && ++sinceAging >= agingPeriod) {
                sinceAging = 0;
                final int i = agingCursor;
                agingCursor = (i + 1) & (CAPACITY - 1);
                score[i] >>>= 1;
            }
            if (sketchPeriod > 0 && ++sinceSketchAging >= sketchPeriod) {
                sinceSketchAging = 0;
                final int i = sketchCursor;
                sketchCursor = (i + 1) & (SKETCH - 1);
                sketch[i] = (byte) ((sketch[i] & 0xFF) >>> 1);
            }
            final int d = choose(value);
            if (adaptive) learn(d >>> 16 == REF);
            return d;
        }

        private int choose(final String value) {
            final int existing = map.get(value);
            if (existing != StringIntMap.MISSING) {
                if (score[existing] < 0x3FFF_FFFF) score[existing]++;
                return REF << 16 | existing;
            }
            final int f = touch(value.hashCode(), true);
            if (f < minUses) return INLINE << 16;
            final int slot;
            if (size < CAPACITY) {
                slot = size++;
            } else {
                if (evictions >= BUDGET) return INLINE << 16;
                int victim = -1, victimLoss = Integer.MAX_VALUE;
                for (int k = 0; k < samples; k++) {
                    final int i = sampleCursor;
                    sampleCursor = (sampleCursor + 1) & (CAPACITY - 1);
                    final int loss = score[i] * (idToString[i].length() - 2);
                    if (loss < victimLoss) {
                        victimLoss = loss;
                        victim = i;
                    }
                }
                // a reference saves length - 2 bytes, an addition costs 3 bytes more than the inline value
                if (admit == Admit.GAIN && f * (value.length() - 2) - 3 <= victimLoss) return INLINE << 16;
                if (admit == Admit.TINYLFU && f <= touch(idToString[victim].hashCode(), false)) return INLINE << 16;
                map.remove(idToString[victim]);
                slot = victim;
                evictions++;
            }
            final String canonical = value.intern();
            map.put(canonical, slot);
            idToString[slot] = canonical;
            score[slot] = 1;
            return ADD << 16 | slot;
        }

        /** Learns the aging period from the reference rate: forget faster when it drops, slower when it holds. */
        private void learn(final boolean ref) {
            if (ref) windowRefs++;
            if (++windowDecisions < RATE_WINDOW) return;
            final double rate = (double) windowRefs / windowDecisions;
            if (lastRate >= 0) {
                if (rate < lastRate - 0.03) agingPeriod = Math.max(1, agingPeriod >> 1);
                else if (rate >= lastRate) agingPeriod = Math.min(64, agingPeriod << 1);
            }
            lastRate = rate;
            windowDecisions = 0;
            windowRefs = 0;
        }

        /** Count-min with two cells and conservative update; the estimate after the increment, or as is. */
        private int touch(final int hash, final boolean increment) {
            int h = hash * 0x9E3779B9;
            h ^= h >>> 16;
            final int i = h & (SKETCH - 1), j = (h >>> 12) & (SKETCH - 1);
            final int ci = sketch[i] & 0xFF, cj = sketch[j] & 0xFF;
            final int min = Math.min(ci, cj);
            if (increment && min < 255) {
                if (ci == min) sketch[i] = (byte) (min + 1);
                if (cj == min) sketch[j] = (byte) (min + 1);
                return min + 1;
            }
            return min;
        }

        @Override
        public void flush() {
            evictions = 0;
        }
    }

    /** Offline optimum on the token sequence: computed up front, replayed by index. */
    static final class Belady implements Policy {
        final int[] kinds;
        int cursor;

        Belady(final Day day) {
            final int n = day.size();
            final int[] next = new int[n];
            final Map<Integer, Integer> last = new HashMap<>();
            for (int i = n - 1; i >= 0; i--) {
                final Integer nx = last.put(day.tokens[i], i);
                next[i] = nx == null ? Integer.MAX_VALUE : nx;
            }
            kinds = new int[n];
            final Map<Integer, Long> resident = new HashMap<>(); // token -> key in byNext
            final Map<Integer, Integer> slotOf = new HashMap<>();
            final TreeMap<Long, Integer> byNext = new TreeMap<>();
            int slots = 0;
            for (int i = 0; i < n; i++) {
                final int t = day.tokens[i];
                // a value never used again sorts after every real position, ties broken by token
                final long key = next[i] == Integer.MAX_VALUE ? (1L << 40) + t : next[i];
                final Long old = resident.get(t);
                if (old != null) {
                    byNext.remove(old);
                    byNext.put(key, t);
                    resident.put(t, key);
                    kinds[i] = REF << 16 | slotOf.get(t);
                    continue;
                }
                if (next[i] == Integer.MAX_VALUE) {
                    kinds[i] = INLINE << 16; // never used again: an addition can only cost
                    continue;
                }
                final int slot;
                if (slots < CAPACITY) {
                    slot = slots++;
                } else {
                    final Map.Entry<Long, Integer> far = byNext.lastEntry();
                    if (far.getKey() <= key) {
                        kinds[i] = INLINE << 16;
                        continue;
                    }
                    byNext.pollLastEntry();
                    resident.remove(far.getValue());
                    slot = slotOf.remove(far.getValue());
                }
                byNext.put(key, t);
                resident.put(t, key);
                slotOf.put(t, slot);
                kinds[i] = ADD << 16 | slot;
            }
        }

        @Override
        public int decide(final String value) {
            return kinds[cursor++];
        }
    }

    // ---- measurement ----------------------------------------------------------------------------------------

    static final class Result {
        final String name;
        final long[] eligible, refs, adds, protocol;
        long deflated, protocolTotal;
        double meanNs, allocPerDecision;
        long p50, p99, p999, p9999, max, maxPerFlush;
        double overMicro; // % of decisions above 1 us
        double[] window; // reference rate per window
        boolean timed = true;

        Result(final String name, final int phases) {
            this.name = name;
            eligible = new long[phases];
            refs = new long[phases];
            adds = new long[phases];
            protocol = new long[phases];
        }

        double rate(final int p) {
            return eligible[p] == 0 ? 0 : 100.0 * refs[p] / eligible[p];
        }

        double rate() {
            long r = 0, e = 0;
            for (int p = 0; p < refs.length; p++) {
                r += refs[p];
                e += eligible[p];
            }
            return e == 0 ? 0 : 100.0 * r / e;
        }
    }

    private static final byte[] stream = new byte[1 << 28];
    private static final int[] flushEnds = new int[1 << 22];

    static Result measure(final String name, final Day day, final Supplier<Policy> factory, final boolean reconnectAtPhase,
                          final boolean timed, final long overhead) {
        final Result r = new Result(name, day.phaseStart.length);
        stats(day, factory.get(), reconnectAtPhase, r);
        if (!timed) {
            r.timed = false;
            return r;
        }
        throughput(day, factory.get(), reconnectAtPhase); // JIT warm-up, discarded
        final long[] ta = throughput(day, factory.get(), reconnectAtPhase);
        r.meanNs = (double) ta[0] / day.size();
        r.allocPerDecision = (double) ta[1] / day.size();
        latency(day, factory.get(), reconnectAtPhase, overhead, r);
        return r;
    }

    /** Counts per phase, writes the protocol stream as the pusher would, deflates it at level 3. */
    private static void stats(final Day day, final Policy policy, final boolean reconnectAtPhase, final Result r) {
        final int n = day.size();
        day.materialize();
        int pos = 0, flushes = 0, phase = 0, nextPhase = day.phaseStart.length > 1 ? day.phaseStart[1] : n;
        final int windows = (n + WINDOW - 1) / WINDOW;
        r.window = new double[windows];
        final long[] wRef = new long[windows], wElig = new long[windows];
        for (int i = 0; i < n; i++) {
            if (i > 0 && i % TICK == 0) {
                policy.flush();
                flushEnds[flushes++] = pos;
            }
            if (i == nextPhase) {
                phase++;
                nextPhase = phase + 1 < day.phaseStart.length ? day.phaseStart[phase + 1] : n;
                if (reconnectAtPhase) policy.reconnect();
            }
            final String s = day.events[i];
            final int d = policy.decide(s);
            final int kind = d >>> 16, id = d & 0xFFFF;
            final int start = pos;
            stream[pos++] = 0x10; // model key
            if (kind == REF) {
                stream[pos++] = (byte) 249;
                stream[pos++] = (byte) (id >>> 8);
                stream[pos++] = (byte) id;
            } else {
                if (kind == ADD) {
                    stream[pos++] = (byte) 248;
                    stream[pos++] = (byte) (id >>> 8);
                    stream[pos++] = (byte) id;
                }
                stream[pos++] = (byte) s.length();
                for (int k = 0; k < s.length(); k++) stream[pos++] = (byte) s.charAt(k);
            }
            r.protocol[phase] += pos - start;
            if (s.length() >= MIN_LENGTH) {
                r.eligible[phase]++;
                wElig[i / WINDOW]++;
                if (kind == REF) {
                    r.refs[phase]++;
                    wRef[i / WINDOW]++;
                } else if (kind == ADD) {
                    r.adds[phase]++;
                }
            }
        }
        flushEnds[flushes++] = pos;
        r.protocolTotal = pos;
        for (int w = 0; w < windows; w++) r.window[w] = wElig[w] == 0 ? 0 : 100.0 * wRef[w] / wElig[w];
        r.deflated = deflate(flushes);
    }

    /** permessage-deflate size: raw deflate, level 3, one context for the session, sync flush per message. */
    private static long deflate(final int flushes) {
        final Deflater d = new Deflater(3, true);
        final byte[] out = new byte[1 << 20];
        long total = 0;
        int from = 0;
        for (int f = 0; f < flushes; f++) {
            d.setInput(stream, from, flushEnds[f] - from);
            int n = 0, k;
            do {
                k = d.deflate(out, 0, out.length, Deflater.SYNC_FLUSH);
                n += k;
            } while (k == out.length);
            n -= 4;
            total += n + (n < 126 ? 2 : n < 65536 ? 4 : 10);
            from = flushEnds[f];
        }
        d.end();
        return total;
    }

    /** {total ns, allocated bytes} of the decisions alone. */
    private static long[] throughput(final Day day, final Policy policy, final boolean reconnectAtPhase) {
        day.materialize();
        System.gc();
        final String[] ev = day.events;
        final int n = ev.length;
        final int[] starts = day.phaseStart;
        int phase = 0, sink = 0;
        final com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long tid = Thread.currentThread().threadId();
        final long a0 = mx.getThreadAllocatedBytes(tid);
        final long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            if ((i & (TICK - 1)) == 0) policy.flush();
            if (reconnectAtPhase && phase + 1 < starts.length && i == starts[phase + 1]) {
                phase++;
                policy.reconnect();
            }
            sink += policy.decide(ev[i]);
        }
        final long t1 = System.nanoTime();
        final long a1 = mx.getThreadAllocatedBytes(tid);
        if (sink == 42) System.out.print("");
        return new long[] {t1 - t0, a1 - a0};
    }

    private static void latency(final Day day, final Policy policy, final boolean reconnectAtPhase, final long overhead,
                                final Result r) {
        day.materialize();
        System.gc();
        final String[] ev = day.events;
        final int n = ev.length;
        final long[] lat = new long[n];
        final int[] starts = day.phaseStart;
        int phase = 0, sink = 0;
        long flushSum = 0, maxFlush = 0;
        for (int i = 0; i < n; i++) {
            if ((i & (TICK - 1)) == 0) {
                policy.flush();
                maxFlush = Math.max(maxFlush, flushSum);
                flushSum = 0;
            }
            if (reconnectAtPhase && phase + 1 < starts.length && i == starts[phase + 1]) {
                phase++;
                policy.reconnect();
            }
            final long t0 = System.nanoTime();
            sink += policy.decide(ev[i]);
            final long dt = Math.max(0, System.nanoTime() - t0 - overhead);
            lat[i] = dt;
            flushSum += dt;
        }
        if (sink == 42) System.out.print("");
        r.maxPerFlush = Math.max(maxFlush, flushSum);
        Arrays.sort(lat);
        r.p50 = lat[n / 2];
        r.p99 = lat[(int) (n * 0.99)];
        r.p999 = lat[(int) (n * 0.999)];
        r.p9999 = lat[(int) (n * 0.9999)];
        int over = 0;
        for (int i = n - 1; i >= 0 && lat[i] > 1_000; i--) over++;
        r.overMicro = 100.0 * over / n;
        r.max = lat[n - 1];
    }

    /** Smallest non-zero step of System.nanoTime: the resolution of every per-decision sample. */
    private static long timerResolution() {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < 1_000_000; i++) {
            final long t0 = System.nanoTime();
            long t1;
            while ((t1 = System.nanoTime()) == t0) {}
            min = Math.min(min, t1 - t0);
        }
        return min;
    }

    /** Median cost of an empty nanoTime pair, subtracted from every sample. */
    private static long timerOverhead() {
        final long[] s = new long[1_000_000];
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < s.length; i++) {
                final long t0 = System.nanoTime();
                s[i] = System.nanoTime() - t0;
            }
        }
        Arrays.sort(s);
        return s[s.length / 2];
    }

    /** Events after a phase change until the windowed rate reaches 90 % of the rate the phase ends with. */
    static int recovery(final Result r, final Day day, final int phase) {
        final int first = day.phaseStart[phase] / WINDOW;
        final int last = (phase + 1 < day.phaseStart.length ? day.phaseStart[phase + 1] : day.size()) / WINDOW - 1;
        final double target = 0.9 * r.window[last];
        for (int w = first; w <= last; w++) {
            if (r.window[w] >= target) return (w - first + 1) * WINDOW;
        }
        return -1;
    }

    // ---- main -----------------------------------------------------------------------------------------------

    public static void main(final String[] args) throws IOException {
        final int perPhase = args.length > 0 ? Integer.parseInt(args[0]) : 500_000;
        final long seed = args.length > 1 ? Long.parseLong(args[1]) : 42;
        final boolean explore = args.length > 2 && args[2].equals("explore");
        final StringBuilder out = new StringBuilder();
        final long overhead = timerOverhead();

        out.append("# Dictionary replay bench\n\n");
        out.append(String.format(Locale.ROOT, "- JVM: %s %s, %s %s, %d cores%n", System.getProperty("java.vm.name"),
            System.getProperty("java.version"), System.getProperty("os.name"), System.getProperty("os.arch"),
            Runtime.getRuntime().availableProcessors()));
        out.append(String.format(Locale.ROOT,
            "- Day: synthetic, 4 phases x %,d values, seed %d; capacity %d, minimum length %d, %d evictions per flush, flush every %d values%n",
            perPhase, seed, CAPACITY, MIN_LENGTH, BUDGET, TICK));
        out.append(String.format(Locale.ROOT,
            "- Per-decision samples: System.nanoTime, resolution %d ns, median overhead subtracted %d ns; mean ns comes from an untimed loop%n%n",
            timerResolution(), overhead));

        final Day day = generate(seed, perPhase);
        out.append(String.format(Locale.ROOT, "- Distinct values in the day: %,d%n%n", Arrays.stream(day.tokens).distinct().count()));

        final List<Result> results = new ArrayList<>();
        results.add(measure("off", day, Off::new, false, true, overhead));
        results.add(measure("v3", day, () -> new V3(true, BUDGET, null), false, true, overhead));
        results.add(measure("v3-noadmit", day, () -> new V3(false, BUDGET, null), false, true, overhead));
        results.add(measure("v3-nobudget", day, () -> new V3(true, Integer.MAX_VALUE, null), false, true, overhead));
        results.add(measure("v3-reconnect", day, () -> new V3(true, BUDGET, null), true, true, overhead));
        // The shipped class with stringDictionaryAdaptiveEviction on: must match the s32-adaptive-tinylfu-sk64 prototype
        results.add(measure("v3-adaptive", day, () -> new V3(true, BUDGET, null, true), false, true, overhead));
        results.add(measure("lru", day, Lru::new, false, true, overhead));
        results.add(measure("aging-scan", day, () -> new Online(CAPACITY, 1, false, Admit.ALWAYS, 2), false, true, overhead));
        results.add(measure("aging", day, () -> new Online(8, 1, false, Admit.ALWAYS, 2), false, true, overhead));
        results.add(measure("aging-gain", day, () -> new Online(8, 1, false, Admit.GAIN, 2), false, true, overhead));
        if (explore) {
            // A1 first iteration: bounded victim search, no comparison with the victim, nothing aged
            results.add(measure("s8-noage", day, () -> new Online(8, 0, 0, false, Admit.ALWAYS, 2), false, true, overhead));
            // A1 sweep: number of candidates with TinyLFU admission, sketch never aged
            for (final int samples : new int[] {8, 16, 32}) {
                results.add(measure("s" + samples + "-tinylfu", day, () -> new Online(samples, 0, 0, false, Admit.TINYLFU, 2), false, true, overhead));
            }
            // A1 sweep: sketch aging period with 32 candidates (sk64 is measured below)
            for (final int sketchPeriod : new int[] {4, 16}) {
                results.add(measure("s32-tinylfu-sk" + sketchPeriod, day, () -> new Online(32, 0, sketchPeriod, false, Admit.TINYLFU, 2), false, true, overhead));
            }
            // A1: bounded victim search with TinyLFU admission; A2: learnt aging speed. Sketch aged every 64 decisions.
            for (final int samples : new int[] {16, 32}) {
                results.add(measure("s" + samples + "-tinylfu-sk64", day, () -> new Online(samples, 0, 64, false, Admit.TINYLFU, 2), false, true, overhead));
                results.add(measure("s" + samples + "-adaptive-tinylfu-sk64", day, () -> new Online(samples, 16, 64, true, Admit.TINYLFU, 2), false, true, overhead));
            }
            results.add(measure("s16-age16-tinylfu-sk16", day, () -> new Online(16, 16, 16, false, Admit.TINYLFU, 2), false, true, overhead));
        }
        final Belady belady = new Belady(day);
        results.add(measure("belady", day, () -> {
            belady.cursor = 0;
            return belady;
        }, false, false, overhead));

        table(out, "Day 1", day, results);

        // Shared pre-seed: learnt on the day above, replayed on a second day (same universe, new popularity)
        final Path dir = Files.createTempDirectory("dictionary-replay");
        final SharedDictionaryProvider provider = new SharedDictionaryProvider(dir, SharedDictionaryProvider.DEFAULT_PRESEED_SIZE,
            Duration.ofDays(1));
        final V3 learner = new V3(true, BUDGET, provider);
        day.materialize();
        for (int i = 0; i < day.size(); i++) {
            if (i % TICK == 0) learner.flush();
            learner.decide(day.events[i]);
            if (i % 100_000 == 99_999) learner.d.flushToSharedProvider();
        }
        learner.d.flushToSharedProvider();
        provider.persist();
        final Day day2 = generate(seed + 1, perPhase);
        final List<Result> seeded = new ArrayList<>();
        seeded.add(measure("v3", day2, () -> new V3(true, BUDGET, null), false, true, overhead));
        seeded.add(measure("v3-preseed", day2, () -> new V3(true, BUDGET, provider), false, true, overhead));
        provider.shutdown();
        out.append(String.format(Locale.ROOT, "Pre-seed learnt on day 1: %d values%n%n", provider.getPreSeedStrings().size()));
        table(out, "Day 2", day2, seeded);
        firstValues(out, seeded, day2);

        System.out.print(out);
        final Path reports = Path.of("build", "reports", "dictionary-replay");
        Files.createDirectories(reports);
        final String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Files.writeString(reports.resolve(stamp + ".md"), out, StandardCharsets.UTF_8);
        Files.writeString(reports.resolve(stamp + "-windows.csv"), windows(results), StandardCharsets.UTF_8);
        System.out.println("Written to " + reports.toAbsolutePath().resolve(stamp + ".md"));
    }

    private static void table(final StringBuilder out, final String title, final Day day, final List<Result> results) {
        out.append("## ").append(title).append(": reference rate per phase (% of eligible values sent as a reference)\n\n");
        out.append("| policy |");
        for (final String p : day.phaseName) out.append(' ').append(p).append(" |");
        out.append(" day | additions |");
        for (int p = 1; p < day.phaseName.length; p++) out.append(" recovery ").append(day.phaseName[p]).append(" |");
        out.append('\n').append("|---|");
        for (int p = 0; p < day.phaseName.length * 2 + 1; p++) out.append("---|");
        out.append('\n');
        for (final Result r : results) {
            out.append("| ").append(r.name).append(" |");
            for (int p = 0; p < day.phaseName.length; p++) out.append(String.format(Locale.ROOT, " %.1f |", r.rate(p)));
            long adds = 0, elig = 0;
            for (int p = 0; p < r.adds.length; p++) {
                adds += r.adds[p];
                elig += r.eligible[p];
            }
            out.append(String.format(Locale.ROOT, " %.1f | %.2f |", r.rate(), elig == 0 ? 0 : 100.0 * adds / elig));
            for (int p = 1; p < day.phaseName.length; p++) {
                final int rec = r.refs[p] == 0 ? -1 : recovery(r, day, p);
                out.append(rec < 0 ? " - |" : String.format(Locale.ROOT, " %,d |", rec));
            }
            out.append('\n');
        }
        final Result off = results.get(0).name.equals("off") ? results.get(0) : null;
        out.append("\n## ").append(title).append(": bytes and decision cost\n\n");
        out.append("| policy | protocol MB | vs off | deflated MB | vs off | mean ns | p50 ns | p99 ns | p99.9 ns | p99.99 ns | > 1 us | max ns | max per flush ns | B allocated / decision |\n");
        out.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (final Result r : results) {
            out.append(String.format(Locale.ROOT, "| %s | %.2f | %s | %.2f | %s |", r.name, r.protocolTotal / 1e6,
                off == null ? "-" : pct(r.protocolTotal, off.protocolTotal), r.deflated / 1e6,
                off == null ? "-" : pct(r.deflated, off.deflated)));
            if (r.timed) {
                out.append(String.format(Locale.ROOT, " %.1f | %d | %d | %d | %,d | %.4f %% | %,d | %,d | %.2f |%n", r.meanNs,
                    r.p50, r.p99, r.p999, r.p9999, r.overMicro, r.max, r.maxPerFlush, r.allocPerDecision));
            } else {
                out.append(" offline | - | - | - | - | - | - | - | - |\n");
            }
        }
        out.append('\n');
    }

    private static void firstValues(final StringBuilder out, final List<Result> results, final Day day) {
        out.append("## Day 2: reference rate over the first windows (start of session)\n\n| policy |");
        for (int w = 0; w < 5; w++) out.append(String.format(Locale.ROOT, " %,d-%,d |", w * WINDOW, (w + 1) * WINDOW));
        out.append("\n|---|---|---|---|---|---|\n");
        for (final Result r : results) {
            out.append("| ").append(r.name).append(" |");
            for (int w = 0; w < 5; w++) out.append(String.format(Locale.ROOT, " %.1f |", r.window[w]));
            out.append('\n');
        }
        out.append('\n');
    }

    private static String pct(final long v, final long ref) {
        return String.format(Locale.ROOT, "%+.1f %%", 100.0 * (v - ref) / ref);
    }

    private static String windows(final List<Result> results) {
        final StringBuilder csv = new StringBuilder("window_start");
        for (final Result r : results) csv.append(',').append(r.name);
        csv.append('\n');
        for (int w = 0; w < results.get(0).window.length; w++) {
            csv.append(w * WINDOW);
            for (final Result r : results) csv.append(String.format(Locale.ROOT, ",%.2f", r.window[w]));
            csv.append('\n');
        }
        return csv.toString();
    }
}
