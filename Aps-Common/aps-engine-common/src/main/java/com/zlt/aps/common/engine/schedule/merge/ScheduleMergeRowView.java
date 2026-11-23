package com.zlt.aps.common.engine.schedule.merge;

import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 增量合并规划器的存量排程结果行只读视图。
 *
 * <p>与领域实体解耦，仅携带增量合并与变更判定所需的标识及各班次槽位值。</p>
 */
@Data
public class ScheduleMergeRowView {

    /**
     * 存量结果行主键 ID。
     */
    private Long rowId;

    /**
     * 工单号。
     */
    private String orderNo;

    /**
     * 生产机台编码。
     */
    private String machineCode;

    /**
     * 产品或工序编码（胎面代码/胎侧代码）。
     */
    private String processCode;

    /**
     * 施工表版本。
     */
    private String constructionVersion;

    /**
     * 当前发布状态编码。
     */
    private String releaseStatus;

    /**
     * 当前任务版本号。
     */
    private Long taskVersion;

    /**
     * 各班次现有槽位值（键为班次序号 1..maxShiftOrder）。
     */
    private Map<Integer, ShiftSlot> shiftSlots = new LinkedHashMap<>();

    /**
     * 单班次槽位值对象。
     */
    @Data
    public static class ShiftSlot {

        /**
         * 计划量。
         */
        private BigDecimal planQty;

        /**
         * 班内顺位。
         */
        private Integer sequence;

        /**
         * 预计开始时间。
         */
        private Date startTime;

        /**
         * 预计结束时间。
         */
        private Date endTime;

        /**
         * 构造零计划量空槽位（计划量 0、顺位与起止时间为 {@code null}）。
         *
         * @return 零量槽位
         */
        public static ShiftSlot zero() {
            ShiftSlot slot = new ShiftSlot();
            slot.setPlanQty(BigDecimal.ZERO);
            slot.setSequence(null);
            slot.setStartTime(null);
            slot.setEndTime(null);
            return slot;
        }

        /**
         * 构造指定值的槽位。
         *
         * @param planQty   计划量
         * @param sequence  顺位
         * @param startTime 预计开始时间
         * @param endTime   预计结束时间
         * @return 槽位对象
         */
        public static ShiftSlot of(BigDecimal planQty, Integer sequence, Date startTime, Date endTime) {
            ShiftSlot slot = new ShiftSlot();
            slot.setPlanQty(planQty);
            slot.setSequence(sequence);
            slot.setStartTime(startTime == null ? null : new Date(startTime.getTime()));
            slot.setEndTime(endTime == null ? null : new Date(endTime.getTime()));
            return slot;
        }
    }
}
