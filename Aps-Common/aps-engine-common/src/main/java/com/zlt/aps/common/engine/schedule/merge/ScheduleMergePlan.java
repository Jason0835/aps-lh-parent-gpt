package com.zlt.aps.common.engine.schedule.merge;

import lombok.Data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 增量合并规划结果。
 *
 * <p>包含需要落库更新的存量行（含承接更新与置零保留）、未发生变更的存量行、
 * 新增机台/物料组合行，以及各组合对应的承接存量行主键映射。</p>
 */
@Data
public class ScheduleMergePlan {

    /**
     * 起始重算班次 K。
     */
    private final int startShiftOrder;

    /**
     * 最大班次序号。
     */
    private final int maxShiftOrder;

    /**
     * K..maxShiftOrder 实际发生变更、需落库更新的存量行列表。
     */
    private final List<RowUpdatePlan> changedUpdatePlans;

    /**
     * K..maxShiftOrder 未发生变更、无需更新升版的存量行列表。
     */
    private final List<RowUpdatePlan> unchangedRowPlans;

    /**
     * 无存量行承接、需新增入库的结果行列表。
     */
    private final List<NewRowPlan> newRowPlans;

    /**
     * 按 {@code machineCode|processCode} 记录被选中的承接存量行 ID，供解释表回填 resultId。
     */
    private final Map<String, Long> matchedRowIdByGroupKey;

    /**
     * 构造不可变合并计划。
     *
     * @param startShiftOrder        起始重算班次 K
     * @param maxShiftOrder          最大班次序号
     * @param changedUpdatePlans     发生变更的存量行更新计划
     * @param unchangedRowPlans      未变更的存量行计划
     * @param newRowPlans            新增行计划
     * @param matchedRowIdByGroupKey 组合键到承接行 ID 映射
     */
    public ScheduleMergePlan(int startShiftOrder,
                             int maxShiftOrder,
                             List<RowUpdatePlan> changedUpdatePlans,
                             List<RowUpdatePlan> unchangedRowPlans,
                             List<NewRowPlan> newRowPlans,
                             Map<String, Long> matchedRowIdByGroupKey) {
        this.startShiftOrder = startShiftOrder;
        this.maxShiftOrder = maxShiftOrder;
        this.changedUpdatePlans = Collections.unmodifiableList(changedUpdatePlans);
        this.unchangedRowPlans = Collections.unmodifiableList(unchangedRowPlans);
        this.newRowPlans = Collections.unmodifiableList(newRowPlans);
        this.matchedRowIdByGroupKey = Collections.unmodifiableMap(matchedRowIdByGroupKey);
    }

    /**
     * 获取本次因换机或新分配产生的新增结果行数。
     *
     * @return 新增行数
     */
    public int getNewMachineRowCount() {
        return this.newRowPlans.size();
    }

    /**
     * 存量行更新计划。
     */
    @Data
    public static class RowUpdatePlan {

        /**
         * 原存量行视图。
         */
        private ScheduleMergeRowView existingRow;

        /**
         * 是否为未命中或重复行被整体置零（K..maxShiftOrder 全 0）。
         */
        private boolean zeroed;

        /**
         * K..maxShiftOrder 是否至少有一个字段发生实际变化。
         */
        private boolean changed;

        /**
         * K..maxShiftOrder 的目标槽位值映射。
         */
        private Map<Integer, ScheduleMergeRowView.ShiftSlot> targetSlots = new LinkedHashMap<>();
    }

    /**
     * 新增结果行计划。
     */
    @Data
    public static class NewRowPlan {

        /**
         * 机台编码。
         */
        private String machineCode;

        /**
         * 产品或工序编码。
         */
        private String processCode;

        /**
         * 施工表版本。
         */
        private String constructionVersion;

        /**
         * K..maxShiftOrder 的目标槽位值映射。
         */
        private Map<Integer, ScheduleMergeRowView.ShiftSlot> targetSlots = new LinkedHashMap<>();
    }
}
