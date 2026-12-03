package com.zlt.aps.common.engine.utils;

import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 胎胚维度余量账户断点过滤（成型 / 硫化同源）。
 *
 * <p>以排产周期为锚：余量段与周期相接的账户先纳入，再与已纳入段链式扩展；
 * 始终接不上的账户视为断点（次月或更远未来才开工等），不计入胎胚余量合并。</p>
 */
public final class EmbryoSurplusContinuityFilter {

    private EmbryoSurplusContinuityFilter() {
    }

    /**
     * 返回与当前排产周期连续的账户键。
     *
     * <ol>
     *   <li>无可靠余量段的账户无法判定断点，沿用旧口径纳入；</li>
     *   <li>余量段与排产周期相接（允许 {@code skuMaxDiscontinueDays} 天间隔）的账户作为种子纳入；</li>
     *   <li>剩余账户与已纳入账户的余量段相接时链式纳入，直到无新增；</li>
     *   <li>始终接不上的账户视为断点，不返回；</li>
     *   <li>无周期锚（数据异常）时带段账户全部纳入，避免误判收尾。</li>
     * </ol>
     *
     * @param accountKeys           同一胎胚（及可选同状态）下的账户键列表
     * @param segmentMap            账户键 → 余量段 [起始日, 断点日]（epochDay）
     * @param anchorRange           排产周期区间 [首日, 末日]（epochDay），可空
     * @param skuMaxDiscontinueDays 允许断开的自然日数
     * @return 纳入胎胚余量的账户键（LinkedHashSet 保序）
     */
    public static Set<String> filterContinuousAccountKeys(List<String> accountKeys,
                                                          Map<String, long[]> segmentMap,
                                                          long[] anchorRange,
                                                          int skuMaxDiscontinueDays) {
        Set<String> includedKeys = new LinkedHashSet<>();
        if (CollectionUtils.isEmpty(accountKeys)) {
            return includedKeys;
        }
        int maxGapDays = Math.max(0, skuMaxDiscontinueDays);
        Map<String, long[]> includedRanges = new LinkedHashMap<>();
        List<String> pendingKeys = new ArrayList<>();
        for (String accountKey : accountKeys) {
            long[] range = Objects.isNull(segmentMap) ? null : segmentMap.get(accountKey);
            if (Objects.isNull(range)) {
                // 无可靠余量段：无法判定断点，沿用旧口径纳入
                includedKeys.add(accountKey);
                continue;
            }
            pendingKeys.add(accountKey);
        }
        // 与排产周期相接的账户先纳入；无周期锚时全部纳入
        Iterator<String> iterator = pendingKeys.iterator();
        while (iterator.hasNext()) {
            String accountKey = iterator.next();
            long[] range = segmentMap.get(accountKey);
            if (Objects.isNull(anchorRange) || rangesConnected(range, anchorRange, maxGapDays)) {
                includedKeys.add(accountKey);
                includedRanges.put(accountKey, range);
                iterator.remove();
            }
        }
        // 链式扩展：与已纳入区间相接的账户继续纳入，直到无新增
        boolean expanded = true;
        while (expanded && !pendingKeys.isEmpty()) {
            expanded = false;
            Iterator<String> pendingIterator = pendingKeys.iterator();
            while (pendingIterator.hasNext()) {
                String accountKey = pendingIterator.next();
                long[] range = segmentMap.get(accountKey);
                boolean connected = false;
                for (long[] includedRange : includedRanges.values()) {
                    if (rangesConnected(range, includedRange, maxGapDays)) {
                        connected = true;
                        break;
                    }
                }
                if (connected) {
                    includedKeys.add(accountKey);
                    includedRanges.put(accountKey, range);
                    pendingIterator.remove();
                    expanded = true;
                }
            }
        }
        return includedKeys;
    }

    /**
     * 判断两个余量段是否相接/重叠（允许 {@code maxGapDays} 天间隔）。
     *
     * @param leftRange  待判断余量段
     * @param rightRange 已纳入余量段
     * @param maxGapDays 允许断开的自然日数
     * @return true=相接（同一段连续生产）
     */
    public static boolean rangesConnected(long[] leftRange, long[] rightRange, int maxGapDays) {
        if (leftRange == null || rightRange == null || leftRange.length < 2 || rightRange.length < 2) {
            return false;
        }
        int gap = Math.max(0, maxGapDays);
        return leftRange[0] <= rightRange[1] + gap + 1
                && leftRange[1] >= rightRange[0] - gap - 1;
    }

    /**
     * 由首值日/断点日映射组装账户余量段。
     *
     * @param accountKeys 账户键
     * @param firstDayMap statusKey → 首值日 epochDay
     * @param lastDayMap  statusKey → 断点日 epochDay
     * @return 仅包含首尾均有值的账户段
     */
    public static Map<String, long[]> buildSegmentMap(Collection<String> accountKeys,
                                                      Map<String, Long> firstDayMap,
                                                      Map<String, Long> lastDayMap) {
        Map<String, long[]> segmentMap = new LinkedHashMap<>();
        if (CollectionUtils.isEmpty(accountKeys)) {
            return segmentMap;
        }
        for (String accountKey : accountKeys) {
            Long first = firstDayMap == null ? null : firstDayMap.get(accountKey);
            Long last = lastDayMap == null ? null : lastDayMap.get(accountKey);
            if (first == null || last == null) {
                continue;
            }
            segmentMap.put(accountKey, new long[]{first, last});
        }
        return segmentMap;
    }
}
