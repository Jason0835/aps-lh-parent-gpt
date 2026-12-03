package com.zlt.aps.common.engine.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link EmbryoSurplusContinuityFilter} 排产周期锚断点过滤单测。
 */
public class EmbryoSurplusContinuityFilterTest {

    @Test
    @DisplayName("与排产周期相接的账户纳入，断开的次月账户跳过")
    public void skipsSegmentsDisconnectedFromCycle() {
        String keyNow = "A|*|S";
        String keyFuture = "B|*|S";
        Map<String, long[]> segments = new HashMap<>();
        segments.put(keyNow, range(LocalDate.of(2026, 11, 20), LocalDate.of(2026, 11, 27)));
        segments.put(keyFuture, range(LocalDate.of(2026, 12, 22), LocalDate.of(2026, 12, 29)));
        long[] cycle = range(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 27));

        Set<String> included = EmbryoSurplusContinuityFilter.filterContinuousAccountKeys(
                Arrays.asList(keyNow, keyFuture), segments, cycle, 0);

        assertEquals(new LinkedHashSet<>(Arrays.asList(keyNow)), included);
        assertFalse(included.contains(keyFuture));
    }

    @Test
    @DisplayName("无余量段账户按旧口径纳入")
    public void nullSegmentIncluded() {
        String keyNoSeg = "C|*|S";
        String keySeg = "D|*|S";
        Map<String, long[]> segments = new HashMap<>();
        segments.put(keySeg, range(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 27)));
        long[] cycle = range(LocalDate.of(2026, 11, 25), LocalDate.of(2026, 11, 27));

        Set<String> included = EmbryoSurplusContinuityFilter.filterContinuousAccountKeys(
                Arrays.asList(keyNoSeg, keySeg), segments, cycle, 0);

        assertTrue(included.contains(keyNoSeg));
        assertTrue(included.contains(keySeg));
    }

    @Test
    @DisplayName("与已纳入段相邻的账户链式补入")
    public void chainsFromCycleConnectedSeed() {
        String keyA = "A|*|S";
        String keyB = "B|*|S";
        Map<String, long[]> segments = new HashMap<>();
        segments.put(keyA, range(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10)));
        segments.put(keyB, range(LocalDate.of(2026, 11, 11), LocalDate.of(2026, 11, 20)));
        long[] cycle = range(LocalDate.of(2026, 11, 5), LocalDate.of(2026, 11, 7));

        Set<String> included = EmbryoSurplusContinuityFilter.filterContinuousAccountKeys(
                Arrays.asList(keyA, keyB), segments, cycle, 0);

        assertEquals(new LinkedHashSet<>(Arrays.asList(keyA, keyB)), included);
    }

    @Test
    @DisplayName("buildSegmentMap 仅保留首尾齐全的账户")
    public void buildSegmentMapSkipsIncomplete() {
        Map<String, Long> first = new HashMap<>();
        Map<String, Long> last = new HashMap<>();
        first.put("A", 10L);
        last.put("A", 20L);
        first.put("B", 11L);
        List<String> keys = Arrays.asList("A", "B", "C");
        Map<String, long[]> map = EmbryoSurplusContinuityFilter.buildSegmentMap(keys, first, last);
        assertEquals(1, map.size());
        assertTrue(map.containsKey("A"));
    }

    private static long[] range(LocalDate first, LocalDate last) {
        return new long[]{first.toEpochDay(), last.toEpochDay()};
    }
}
