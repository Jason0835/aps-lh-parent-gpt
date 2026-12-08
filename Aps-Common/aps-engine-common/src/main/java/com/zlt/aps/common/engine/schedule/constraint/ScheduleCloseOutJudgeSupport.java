package com.zlt.aps.common.engine.schedule.constraint;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/**
 * TM/TC 共用成型收尾判定与胎胚八班计划量汇总工具。
 *
 * <p>统一口径：按胎胚汇总去重后的成型 {@code CLASS1~CLASS8} 正计划量之和，
 * 仅当 {@code 成型余量 >= 0}、{@code 正计划量合计 > 0} 且 {@code 正计划量合计 >= 成型余量} 时判定为收尾。</p>
 */
public final class ScheduleCloseOutJudgeSupport {

    private ScheduleCloseOutJudgeSupport() {
    }

    /**
     * 汇总成型来源行原始八班（CLASS1~CLASS8）的正计划条数。
     *
     * @param classQtyArray 原始八班计划量数组
     * @return 正计划条数合计
     */
    public static BigDecimal sumPositiveFormingClassQty(BigDecimal[] classQtyArray) {
        if (classQtyArray == null || classQtyArray.length == 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal classQty : classQtyArray) {
            if (classQty != null && classQty.compareTo(BigDecimal.ZERO) > 0) {
                total = total.add(classQty);
            }
        }
        return total;
    }

    /**
     * 判断成型八班计划总量是否达到成型余量（收尾）。
     *
     * <p>月计划余量为空、为负或八班正计划合计为零（含 {@code (0, 0)}）时均返回 {@code false}。</p>
     *
     * @param planSurplusQty      成型余量，单位条
     * @param totalFormingPlanQty 八班正计划量合计，单位条
     * @return true-收尾，false-非收尾
     */
    public static boolean isCloseOutByPlanSurplus(BigDecimal planSurplusQty, BigDecimal totalFormingPlanQty) {
        return planSurplusQty != null
                && planSurplusQty.compareTo(BigDecimal.ZERO) >= 0
                && totalFormingPlanQty != null
                && totalFormingPlanQty.compareTo(BigDecimal.ZERO) > 0
                && planSurplusQty.compareTo(totalFormingPlanQty) <= 0;
    }

    /**
     * 按胎胚聚合去重后的成型来源行 CLASS1~CLASS8 正计划量之和。
     *
     * <p>同一成型来源行（如因一对多 SKU 关系展开为多行）仅计入一次。</p>
     *
     * @param demandRowList          成型需求行列表
     * @param embryoCodeExtractor    胎胚编码取值器
     * @param sourceRowKeyExtractor  唯一成型来源行键取值器
     * @param classQtyArrayExtractor 八班计划量数组取值器
     * @param <R>                    需求行类型
     * @return 胎胚编码（trim 后） -> 去重汇总后的八班正计划条数
     */
    public static <R> Map<String, BigDecimal> aggregateFormingPlanQtyByEmbryo(
            List<R> demandRowList,
            Function<R, String> embryoCodeExtractor,
            Function<R, String> sourceRowKeyExtractor,
            Function<R, BigDecimal[]> classQtyArrayExtractor) {
        Map<String, BigDecimal> resultMap = new LinkedHashMap<>();
        if (demandRowList == null || demandRowList.isEmpty()
                || embryoCodeExtractor == null || classQtyArrayExtractor == null) {
            return resultMap;
        }
        Map<String, Set<String>> seenSourceKeysByEmbryo = new LinkedHashMap<>();
        for (int index = 0; index < demandRowList.size(); index++) {
            R row = demandRowList.get(index);
            if (row == null) {
                continue;
            }
            String rawEmbryoCode = embryoCodeExtractor.apply(row);
            String embryoCode = rawEmbryoCode == null ? null : rawEmbryoCode.trim();
            if (embryoCode == null || embryoCode.isEmpty()) {
                continue;
            }
            String rawSourceKey = sourceRowKeyExtractor == null ? null : sourceRowKeyExtractor.apply(row);
            String sourceKey = (rawSourceKey != null && !rawSourceKey.trim().isEmpty())
                    ? rawSourceKey.trim()
                    : ("ROW_IDX:" + index);
            Set<String> seenKeys = seenSourceKeysByEmbryo.computeIfAbsent(
                    embryoCode, ignored -> new LinkedHashSet<>());
            if (!seenKeys.add(sourceKey)) {
                continue;
            }
            BigDecimal rowTotal = sumPositiveFormingClassQty(classQtyArrayExtractor.apply(row));
            resultMap.merge(embryoCode, rowTotal, BigDecimal::add);
        }
        return resultMap;
    }
}
