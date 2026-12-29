package com.comphenix.protocol.timing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StatisticsStreamTest {
    @Test
    void combiningLargeStreamsMatchesSinglePassVariance() {
        StatisticsStream first = new StatisticsStream();
        StatisticsStream second = new StatisticsStream();
        StatisticsStream all = new StatisticsStream();
        for (int i = 0; i < 50_000; i++) {
            first.observe(1);
            second.observe(3);
            all.observe(1);
            all.observe(3);
        }

        StatisticsStream combined = first.add(second);
        assertEquals(all.getCount(), combined.getCount());
        assertEquals(all.getVariance(), combined.getVariance(), 1e-12);
    }
}
