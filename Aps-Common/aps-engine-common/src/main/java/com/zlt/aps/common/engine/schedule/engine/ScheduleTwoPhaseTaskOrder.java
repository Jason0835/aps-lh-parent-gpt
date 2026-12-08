package com.zlt.aps.common.engine.schedule.engine;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 两阶段基础排序适配器，不改变全局排序策略和自动滚动入口。
 */
public final class ScheduleTwoPhaseTaskOrder {

    /**
     * 判断任务是否属于库存深度口径下的单机台规格（机台数 == 1）。
     *
     * @param task 当前任务
     * @return 供硫化机台数为 1 返回 true
     */
    public static boolean isSingleDepthMachine(ScheduleTaskDraftModel task) {
        return task != null && task.getDepthMachineQty() == 1;
    }

    /**
     * 判断任务是否属于本班静态硬约束下仅 1 台压出机台可行的单机受限物料。
     *
     * @param task 当前任务
     * @return 本班静态可行压出机台数等于 1 返回 true
     */
    public static boolean isSingleMachineRestricted(ScheduleTaskDraftModel task) {
        return task != null && Boolean.TRUE.equals(task.getSingleMachineRestricted());
    }

    /**
     * 冻结原规则次序，基础轮优先排本班静态单机台受限物料，再以供应时长升序排序并同步两个消费索引。
     * 空供应时长排在已知任务之后，不伪造为零；同紧迫度沿原序稳定排序。
     *
     * @param tasks 当前班次在原策略下排好的任务
     */
    public void sortBaseTasks(List<? extends ScheduleTaskDraftModel> tasks) {
        tasks.stream().filter(Objects::nonNull).forEach(task -> {
            if (task.getExtraPrioritySnapshot() == null) {
                task.setExtraPrioritySnapshot(task.getBaseSortIndex() == null
                        ? task.getPlanCalcOrderIndex() : task.getBaseSortIndex());
            }
        });
        tasks.sort(Comparator.comparing(ScheduleTwoPhaseTaskOrder::isSingleMachineRestricted,
                        Comparator.reverseOrder())
                .thenComparing(ScheduleTaskDraftModel::getSupplyHours,
                        Comparator.nullsLast(BigDecimal::compareTo))
                .thenComparing(ScheduleTaskDraftModel::getExtraPrioritySnapshot,
                        Comparator.nullsLast(Integer::compareTo))
                .thenComparing(ScheduleTaskDraftModel::getBusinessKey,
                        Comparator.nullsLast(String::compareTo)));
        int startIndex = tasks.stream().map(ScheduleTaskDraftModel::getBaseSortIndex)
                .filter(Objects::nonNull).min(Integer::compareTo).orElse(1);
        for (int index = 0; index < tasks.size(); index++) {
            tasks.get(index).setPlanCalcOrderIndex(startIndex + index);
            tasks.get(index).setBaseSortIndex(startIndex + index);
        }
    }

    /**
     * 扩增轮按本班单压出机台受限优先，再恢复原规则次序，不反写基础轮消费索引。
     *
     * @param tasks 备库原地扩增候选
     */
    public void sortExtraTasks(List<? extends ScheduleTaskDraftModel> tasks) {
        tasks.sort(Comparator.comparing(ScheduleTwoPhaseTaskOrder::isSingleMachineRestricted,
                        Comparator.reverseOrder())
                .thenComparing(ScheduleTaskDraftModel::getExtraPrioritySnapshot,
                        Comparator.nullsLast(Integer::compareTo))
                .thenComparing(ScheduleTaskDraftModel::getBusinessKey,
                        Comparator.nullsLast(String::compareTo)));
    }

    /**
     * 阶段 3（已有规格后续需求逐班延伸合并）排序：
     * 供 1 台硫化机（depthMachineQty == 1）优先 → 本班单压出机台受限优先 → supplyHours 升序 → extraPrioritySnapshot 升序 → businessKey 升序。
     *
     * @param tasks 阶段 3 提前合并候选任务
     */
    public void sortExtraAdvanceTasks(List<? extends ScheduleTaskDraftModel> tasks) {
        tasks.sort(Comparator.comparing(ScheduleTwoPhaseTaskOrder::isSingleDepthMachine,
                        Comparator.reverseOrder())
                .thenComparing(ScheduleTwoPhaseTaskOrder::isSingleMachineRestricted,
                        Comparator.reverseOrder())
                .thenComparing(ScheduleTaskDraftModel::getSupplyHours,
                        Comparator.nullsLast(BigDecimal::compareTo))
                .thenComparing(ScheduleTaskDraftModel::getExtraPrioritySnapshot,
                        Comparator.nullsLast(Integer::compareTo))
                .thenComparing(ScheduleTaskDraftModel::getBusinessKey,
                        Comparator.nullsLast(String::compareTo)));
    }
}
