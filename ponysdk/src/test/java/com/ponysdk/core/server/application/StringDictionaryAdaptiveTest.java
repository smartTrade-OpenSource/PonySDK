/*
 * Copyright (c) 2026 PonySDK — Licensed under the Apache License, Version 2.0
 */

package com.ponysdk.core.server.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.ponysdk.core.server.application.StringDictionary.InternResult;

/**
 * {@link StringDictionary#setAdaptiveEviction(boolean)}: properties over random streams (100 seeds each), then the
 * behaviours the adaptive eviction was built for.
 */
public class StringDictionaryAdaptiveTest {

    private static final int ITERATIONS = 100;

    /** What the client knows: the id table rebuilt from the DICTIONARY_ADD it receives. */
    private static final class Client {
        final Map<Integer, String> table = new HashMap<>();
        int references, additions, replacedSinceFlush;

        /** Applies one decision as the pusher would write it, and checks a reference decodes to the value. */
        void receive(final String value, final long result) {
            final int id = InternResult.id(result);
            if (id == StringDictionary.NOT_INTERNED) return;
            if (InternResult.isExisting(result)) {
                assertEquals(value, table.get(id), "reference " + id + " decodes to another string");
                references++;
            } else {
                final String previous = table.put(id, value);
                if (previous != null && !previous.equals(value)) replacedSinceFlush++;
                additions++;
            }
        }
    }

    private static StringDictionary adaptive(final int maxSize, final int budget) {
        final StringDictionary d = new StringDictionary(maxSize, 4, budget);
        d.setAdaptiveEviction(true);
        return d;
    }

    /** A stream whose popular values change every {@code phaseLength} values, with one-off values mixed in. */
    private static List<String> stream(final Random rnd, final int length, final int phaseLength) {
        final List<String> out = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            final int phase = i / phaseLength;
            if (rnd.nextInt(10) == 0) out.add("one-off " + i);
            else out.add("value " + phase + "-" + (int) Math.abs(rnd.nextGaussian() * 20));
        }
        return out;
    }

    // ---- properties (ADR-0111: 100 iterations each) ------------------------------------------------------

    /** Every reference the client receives decodes to the string the server wrote. */
    @Test
    public void everyReferenceDecodesToTheWrittenString() {
        for (int seed = 0; seed < ITERATIONS; seed++) {
            final Random rnd = new Random(seed);
            final StringDictionary d = adaptive(8 + rnd.nextInt(56), 1 + rnd.nextInt(8));
            final Client client = new Client();
            int i = 0;
            for (final String value : stream(rnd, 3_000, 200 + rnd.nextInt(800))) {
                if (i++ % 16 == 0) d.resetEvictionBudget();
                client.receive(value, d.internOrGet(value));
            }
            assertTrue(client.references > 0, "seed " + seed + ": no reference at all");
        }
    }

    /** The dictionary never holds more than its size, and every held string maps back to its own id. */
    @Test
    public void theMappingStaysABijectionWithinTheSize() {
        for (int seed = 0; seed < ITERATIONS; seed++) {
            final Random rnd = new Random(seed);
            final int maxSize = 8 + rnd.nextInt(56);
            final StringDictionary d = adaptive(maxSize, 32);
            int i = 0;
            for (final String value : stream(rnd, 2_000, 300)) {
                if (i++ % 16 == 0) d.resetEvictionBudget();
                d.internOrGet(value);
            }
            assertTrue(d.size() <= maxSize, "seed " + seed + ": size " + d.size());
            for (int id = 0; id < d.size(); id++) {
                final String held = d.getString(id);
                assertNotNull(held, "seed " + seed + ": hole at " + id);
                assertEquals(id, d.getId(held), "seed " + seed + ": " + held);
            }
        }
    }

    /** No more replacements between two flushes than the eviction budget. */
    @Test
    public void replacementsStayWithinTheBudgetOfAFlush() {
        for (int seed = 0; seed < ITERATIONS; seed++) {
            final Random rnd = new Random(seed);
            final int budget = 1 + rnd.nextInt(4);
            final StringDictionary d = adaptive(16, budget);
            final Client client = new Client();
            int i = 0;
            for (final String value : stream(rnd, 2_000, 100)) {
                if (i++ % 32 == 0) {
                    d.resetEvictionBudget();
                    client.replacedSinceFlush = 0;
                }
                client.receive(value, d.internOrGet(value));
                assertTrue(client.replacedSinceFlush <= budget, "seed " + seed + ": " + client.replacedSinceFlush);
            }
        }
    }

    /** Pre-seeded entries keep their ids whatever the stream. */
    @Test
    public void preSeededEntriesAreNeverEvicted() {
        final SharedDictionaryProvider provider = Mockito.mock(SharedDictionaryProvider.class);
        Mockito.when(provider.getPreSeedStrings()).thenReturn(List.of("seed alpha", "seed beta", "seed gamma"));
        for (int seed = 0; seed < ITERATIONS; seed++) {
            final Random rnd = new Random(seed);
            final StringDictionary d = adaptive(8, 32);
            d.initFromSharedProvider(provider);
            int i = 0;
            for (final String value : stream(rnd, 1_000, 100)) {
                if (i++ % 8 == 0) d.resetEvictionBudget();
                d.internOrGet(value);
            }
            assertEquals("seed alpha", d.getString(0));
            assertEquals("seed beta", d.getString(1));
            assertEquals("seed gamma", d.getString(2));
        }
    }

    // ---- behaviours --------------------------------------------------------------------------------------

    @Test
    public void offByDefaultAndSwitchable() {
        final StringDictionary d = new StringDictionary(64, 4);
        assertFalse(d.isAdaptiveEviction());
        d.setAdaptiveEviction(true);
        assertTrue(d.isAdaptiveEviction());
        d.setAdaptiveEviction(false);
        assertFalse(d.isAdaptiveEviction());
    }

    @Test
    public void aStringIsAdmittedOnItsSecondEstimatedUse() {
        final StringDictionary d = adaptive(64, 32);
        assertEquals(InternResult.NOT_FOUND, d.internOrGet("unique tooltip"));
        assertEquals(0, d.size());
        assertFalse(InternResult.isExisting(d.internOrGet("unique tooltip"))); // DICTIONARY_ADD now
        assertTrue(InternResult.isExisting(d.internOrGet("unique tooltip")));
    }

    /**
     * The case it was built for: after a phase change, the new popular strings take the places of the old ones even
     * though the old ones were used many more times. The LFU scan without forgetting keeps the old ones.
     */
    @Test
    public void theNewPhaseTakesOverDespiteTheOldCounts() {
        final double adaptiveRate = newPhaseReferenceRate(true);
        final double lfuRate = newPhaseReferenceRate(false);
        assertTrue(adaptiveRate > 0.9, "adaptive: " + adaptiveRate);
        assertTrue(adaptiveRate > lfuRate + 0.2, "adaptive " + adaptiveRate + " vs LFU " + lfuRate);
    }

    private static double newPhaseReferenceRate(final boolean adaptiveEviction) {
        final StringDictionary d = new StringDictionary(64, 4, 32);
        d.setAdmitOnSecondUse(true);
        d.setAdaptiveEviction(adaptiveEviction);
        final Client client = new Client();
        int i = 0;
        for (int round = 0; round < 200; round++) {
            for (int k = 0; k < 64; k++) {
                if (i++ % 64 == 0) d.resetEvictionBudget();
                final String value = "old phase " + k;
                client.receive(value, d.internOrGet(value));
            }
        }
        int before = 0;
        for (int round = 0; round < 400; round++) {
            if (round == 300) before = client.references;
            for (int k = 0; k < 64; k++) {
                if (i++ % 64 == 0) d.resetEvictionBudget();
                final String value = "new phase " + k;
                client.receive(value, d.internOrGet(value));
            }
        }
        return (client.references - before) / (100.0 * 64);
    }

    @Test
    public void aFloodOfOneOffStringsKeepsTheHotOnes() {
        final StringDictionary d = adaptive(64, 32);
        final Client client = new Client();
        int before = 0;
        for (int i = 0; i < 20_000; i++) {
            if (i % 64 == 0) d.resetEvictionBudget();
            if (i == 10_000) before = client.references;
            final String value = i % 2 == 0 ? "request id " + i : "hot value " + i % 32;
            client.receive(value, d.internOrGet(value));
        }
        final int hot = 5_000;
        assertTrue(client.references - before > 0.95 * hot, (client.references - before) + " of " + hot);
    }
}
