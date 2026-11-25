package com.zlt.aps.common.engine.schedule;

import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * TM/TC 最终排程汇总公共计算类。
 *
 * <p>固定已排正计划量按机台、产品、胎胚和六班聚合的顺序，直接从 {@link ScheduleTaskDraftModel} 读取字段；
 * 是否纳入汇总由领域服务保留未排判定。</p>
 *
 * @param <T> 领域任务类型
 */
public class AbstractFinalScheduleSummaryCalculator<T extends ScheduleTaskDraftModel> {

    /** 分组键分隔符，避免常规编码拼接冲突。 */
    private static final String GROUP_SEPARATOR = "\u0001";

    /**
     * 汇总任务计划量。
     *
     * @param tasks 待汇总任务
     * @param includePredicate 领域纳入条件
     * @return 按稳定分组键排序的汇总结果
     */
    public final List<ScheduleFinalQuantitySummaryItem> calculate(Collection<T> tasks,
                                                                    Predicate<T> includePredicate) {
        if (tasks == null || tasks.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, ScheduleFinalQuantitySummaryItem> summaryMap = new TreeMap<>();
        tasks.stream()
                .filter(task -> task != null && (includePredicate == null || includePredicate.test(task)))
                .forEach(task -> {
                    String machineCode = this.normalizeCode(this.getMachineCode(task));
                    String productCode = this.normalizeCode(this.getProductCode(task));
                    String embryoCode = this.normalizeEmbryoCode(this.getEmbryoCode(task));
                    String groupKey = machineCode + GROUP_SEPARATOR + productCode + GROUP_SEPARATOR + embryoCode;
                    ScheduleFinalQuantitySummaryItem summaryItem = summaryMap.computeIfAbsent(groupKey,
                            key -> new ScheduleFinalQuantitySummaryItem(machineCode, productCode, embryoCode));
                    summaryItem.add(this.getShiftOrder(task), this.getPlanQty(task));
                });
        return summaryMap.values().stream().collect(Collectors.toList());
    }

    /**
     * 读取机台编码。
     *
     * @param task 领域任务
     * @return 机台编码
     */
    protected String getMachineCode(T task) {
        return task.getMachineCode();
    }

    /**
     * 读取产品编码。
     *
     * @param task 领域任务
     * @return 产品编码
     */
    protected String getProductCode(T task) {
        return task.getProcessCode();
    }

    /**
     * 读取胎胚编码。
     *
     * @param task 领域任务
     * @return 胎胚编码
     */
    protected String getEmbryoCode(T task) {
        return task.getEmbryoCode();
    }

    /**
     * 读取班次顺序。
     *
     * @param task 领域任务
     * @return 班次顺序
     */
    protected Integer getShiftOrder(T task) {
        return task.getShiftOrder();
    }

    /**
     * 读取计划量。
     *
     * @param task 领域任务
     * @return 计划量
     */
    protected BigDecimal getPlanQty(T task) {
        return task.getPlanQty();
    }

    /**
     * 归一化普通编码。
     *
     * @param value 原始编码
     * @return 非空编码
     */
    private String normalizeCode(String value) {
        return String.valueOf(value);
    }

    /**
     * 归一化胎胚编码，保持现有日志的缺省文本。
     *
     * @param value 原始胎胚编码
     * @return 非空胎胚编码
     */
    private String normalizeEmbryoCode(String value) {
        return value == null || value.trim().isEmpty() ? "未提供" : value;
    }
}
