package com.zlt.aps.common.engine.schedule.merge;

import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.core.utils.BigDecimalUtils;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 公共增量合并规划器（无状态纯函数）。
 *
 * <p>根据存量排程结果行视图、{@code K..maxShiftOrder} 班次重算分配结果与起始班次 {@code K}，
 * 按 {@code MACHINE_CODE + 物料编码} 分组匹配承接行（多行优先同施工版本、再取最小 ID），
 * 其余重复行与未命中存量行在 {@code K..maxShiftOrder} 置零保留，无存量行组合输出新增行计划，
 * 并严格按 {@code K..maxShiftOrder} 计划量/顺位/起止时间是否实际变化判定变更标记。</p>
 */
public final class ScheduleIncrementalMergePlanner {

    /**
     * 构造分组键 {@code machineCode|processCode}。
     *
     * @param machineCode 机台编码
     * @param processCode 物料编码
     * @return 分组键
     */
    public static String buildGroupKey(String machineCode, String processCode) {
        return StrUtil.trimToEmpty(machineCode) + "|" + StrUtil.trimToEmpty(processCode);
    }

    /**
     * 按毫秒时间戳比较两个日期，避免 {@link java.sql.Timestamp} 与 {@link Date} 类型不一致导致误判。
     */
    private static boolean isDateEqual(Date left, Date right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        return left.getTime() == right.getTime();
    }

    /**
     * 计算存量结果与重算分配的增量合并计划。
     *
     * @param existingRows    主侧存量排程结果行视图列表
     * @param assignments     重算生成的 {@code K..maxShiftOrder} 分配结果列表
     * @param startShiftOrder 起始重算班次 K（>= 1）
     * @param maxShiftOrder   最大排程班次序号（>= K）
     * @return 增量合并计划
     */
    public ScheduleMergePlan plan(List<ScheduleMergeRowView> existingRows,
                                  List<ScheduleMergeAssignment> assignments,
                                  int startShiftOrder,
                                  int maxShiftOrder) {
        if (startShiftOrder < 1 || maxShiftOrder < startShiftOrder) {
            throw new IllegalArgumentException("增量合并班次范围无效: start=" + startShiftOrder + ", max=" + maxShiftOrder);
        }
        List<ScheduleMergeRowView> safeExistingRows = existingRows == null
                ? Collections.emptyList()
                : existingRows.stream().filter(Objects::nonNull).collect(Collectors.toList());
        List<ScheduleMergeAssignment> safeAssignments = assignments == null
                ? Collections.emptyList()
                : assignments.stream().filter(Objects::nonNull).collect(Collectors.toList());

        // 1. 按机台 + 物料 + 班次聚合 K..maxShiftOrder 的正计划量分配（兼容同班保底节点 + 普通任务聚合）。
        Map<String, AggregatedGroup> assignedGroupMap = this.aggregateAssignments(
                safeAssignments, startShiftOrder, maxShiftOrder);

        // 2. 按机台 + 物料分组存量行。
        Map<String, List<ScheduleMergeRowView>> existingByGroup = safeExistingRows.stream()
                .collect(Collectors.groupingBy(
                        row -> buildGroupKey(row.getMachineCode(), row.getProcessCode()),
                        LinkedHashMap::new, Collectors.toList()));

        List<ScheduleMergePlan.RowUpdatePlan> changedUpdatePlans = new ArrayList<>();
        List<ScheduleMergePlan.RowUpdatePlan> unchangedRowPlans = new ArrayList<>();
        List<ScheduleMergePlan.NewRowPlan> newRowPlans = new ArrayList<>();
        Map<String, Long> matchedRowIdByGroupKey = new LinkedHashMap<>();

        // 3. 遍历存量分组，选出承接行并对其余行置零。
        for (Map.Entry<String, List<ScheduleMergeRowView>> entry : existingByGroup.entrySet()) {
            String groupKey = entry.getKey();
            List<ScheduleMergeRowView> groupRows = entry.getValue();
            AggregatedGroup assignedGroup = assignedGroupMap.get(groupKey);
            ScheduleMergeRowView carrier = null;
            if (assignedGroup != null && assignedGroup.hasPositiveQty()) {
                carrier = this.selectCarrierRow(groupRows, assignedGroup.constructionVersion);
                if (carrier.getRowId() != null) {
                    matchedRowIdByGroupKey.put(groupKey, carrier.getRowId());
                }
            }
            for (ScheduleMergeRowView row : groupRows) {
                ScheduleMergePlan.RowUpdatePlan plan = this.buildRowUpdatePlan(
                        row, row == carrier ? assignedGroup : null, startShiftOrder, maxShiftOrder);
                this.classifyUpdatePlan(plan, changedUpdatePlans, unchangedRowPlans);
            }
        }

        // 4. 遍历无存量行的新增分组，生成新增行计划。
        for (Map.Entry<String, AggregatedGroup> entry : assignedGroupMap.entrySet()) {
            String groupKey = entry.getKey();
            AggregatedGroup assignedGroup = entry.getValue();
            if (existingByGroup.containsKey(groupKey) || !assignedGroup.hasPositiveQty()) {
                continue;
            }
            ScheduleMergePlan.NewRowPlan newRowPlan = new ScheduleMergePlan.NewRowPlan();
            newRowPlan.setMachineCode(assignedGroup.machineCode);
            newRowPlan.setProcessCode(assignedGroup.processCode);
            newRowPlan.setConstructionVersion(assignedGroup.constructionVersion);
            Map<Integer, ScheduleMergeRowView.ShiftSlot> targetSlots = new LinkedHashMap<>();
            for (int shiftOrder = startShiftOrder; shiftOrder <= maxShiftOrder; shiftOrder++) {
                targetSlots.put(shiftOrder, assignedGroup.resolveSlot(shiftOrder));
            }
            newRowPlan.setTargetSlots(targetSlots);
            newRowPlans.add(newRowPlan);
        }

        return new ScheduleMergePlan(startShiftOrder, maxShiftOrder,
                changedUpdatePlans, unchangedRowPlans, newRowPlans, matchedRowIdByGroupKey);
    }

    /**
     * 按机台 + 物料 + 班次聚合重算分配结果。
     */
    private Map<String, AggregatedGroup> aggregateAssignments(List<ScheduleMergeAssignment> assignments,
                                                              int startShiftOrder,
                                                              int maxShiftOrder) {
        Map<String, AggregatedGroup> groupMap = new LinkedHashMap<>();
        for (ScheduleMergeAssignment assignment : assignments) {
            Integer shiftOrder = assignment.getShiftOrder();
            if (shiftOrder == null || shiftOrder < startShiftOrder || shiftOrder > maxShiftOrder) {
                continue;
            }
            String machineCode = StrUtil.trim(assignment.getMachineCode());
            String processCode = StrUtil.trim(assignment.getProcessCode());
            if (StrUtil.isBlank(machineCode) || StrUtil.isBlank(processCode)) {
                continue;
            }
            BigDecimal planQty = BigDecimalUtils.valueOf(assignment.getPlanQty());
            if (planQty.signum() <= 0) {
                continue;
            }
            String groupKey = buildGroupKey(machineCode, processCode);
            AggregatedGroup group = groupMap.computeIfAbsent(groupKey,
                    key -> new AggregatedGroup(machineCode, processCode));
            if (StrUtil.isBlank(group.constructionVersion) && StrUtil.isNotBlank(assignment.getConstructionVersion())) {
                group.constructionVersion = assignment.getConstructionVersion().trim();
            }
            group.mergeShift(shiftOrder, planQty, assignment.getSequence(),
                    assignment.getStartTime(), assignment.getEndTime(), assignment.isFloorNode());
        }
        return groupMap;
    }

    /**
     * 在同机台、同物料的多条存量行中选择唯一承接行：优先同施工版本，再取最小主键 ID。
     */
    private ScheduleMergeRowView selectCarrierRow(List<ScheduleMergeRowView> groupRows,
                                                  String targetConstructionVersion) {
        return groupRows.stream()
                .min(Comparator
                        .<ScheduleMergeRowView>comparingInt(row -> this.isSameVersion(
                                row.getConstructionVersion(), targetConstructionVersion) ? 0 : 1)
                        .thenComparing(ScheduleMergeRowView::getRowId, Comparator.nullsLast(Comparator.naturalOrder())))
                .orElse(groupRows.get(0));
    }

    /**
     * 判断两施工版本是否一致（目标版本为空时不区分优先）。
     */
    private boolean isSameVersion(String rowVersion, String targetVersion) {
        if (StrUtil.isBlank(targetVersion)) {
            return false;
        }
        return Objects.equals(StrUtil.trim(rowVersion), StrUtil.trim(targetVersion));
    }

    /**
     * 构建存量行的更新计划（承接行按聚合组回填，其余行置零）并比较 K..maxShiftOrder 是否实际变化。
     */
    private ScheduleMergePlan.RowUpdatePlan buildRowUpdatePlan(ScheduleMergeRowView row,
                                                               AggregatedGroup assignedGroup,
                                                               int startShiftOrder,
                                                               int maxShiftOrder) {
        ScheduleMergePlan.RowUpdatePlan plan = new ScheduleMergePlan.RowUpdatePlan();
        plan.setExistingRow(row);
        plan.setZeroed(assignedGroup == null);
        Map<Integer, ScheduleMergeRowView.ShiftSlot> targetSlots = new LinkedHashMap<>();
        boolean changed = false;
        for (int shiftOrder = startShiftOrder; shiftOrder <= maxShiftOrder; shiftOrder++) {
            ScheduleMergeRowView.ShiftSlot targetSlot = assignedGroup == null
                    ? ScheduleMergeRowView.ShiftSlot.zero()
                    : assignedGroup.resolveSlot(shiftOrder);
            targetSlots.put(shiftOrder, targetSlot);
            ScheduleMergeRowView.ShiftSlot existingSlot = row.getShiftSlots() == null
                    ? null : row.getShiftSlots().get(shiftOrder);
            if (!this.isSlotEqual(existingSlot, targetSlot)) {
                changed = true;
            }
        }
        plan.setTargetSlots(targetSlots);
        plan.setChanged(changed);
        return plan;
    }

    /**
     * 将存量行更新计划按是否变化归类。
     */
    private void classifyUpdatePlan(ScheduleMergePlan.RowUpdatePlan plan,
                                    List<ScheduleMergePlan.RowUpdatePlan> changedUpdatePlans,
                                    List<ScheduleMergePlan.RowUpdatePlan> unchangedRowPlans) {
        if (plan.isChanged()) {
            changedUpdatePlans.add(plan);
        } else {
            unchangedRowPlans.add(plan);
        }
    }

    /**
     * 比较存量槽位与目标槽位是否完全一致。
     */
    private boolean isSlotEqual(ScheduleMergeRowView.ShiftSlot existingSlot,
                                ScheduleMergeRowView.ShiftSlot targetSlot) {
        BigDecimal existingQty = existingSlot == null
                ? BigDecimal.ZERO : BigDecimalUtils.valueOf(existingSlot.getPlanQty());
        BigDecimal targetQty = targetSlot == null
                ? BigDecimal.ZERO : BigDecimalUtils.valueOf(targetSlot.getPlanQty());
        if (existingQty.compareTo(targetQty) != 0) {
            return false;
        }
        Integer existingSeq = existingSlot == null ? null : existingSlot.getSequence();
        Integer targetSeq = targetSlot == null ? null : targetSlot.getSequence();
        if (!Objects.equals(existingSeq, targetSeq)) {
            return false;
        }
        Date existingStart = existingSlot == null ? null : existingSlot.getStartTime();
        Date targetStart = targetSlot == null ? null : targetSlot.getStartTime();
        if (!isDateEqual(existingStart, targetStart)) {
            return false;
        }
        Date existingEnd = existingSlot == null ? null : existingSlot.getEndTime();
        Date targetEnd = targetSlot == null ? null : targetSlot.getEndTime();
        return isDateEqual(existingEnd, targetEnd);
    }

    /**
     * 内部聚合载体：按机台 + 物料汇总各班次计划量、顺位与起止时间。
     */
    private static final class AggregatedGroup {
        private final String machineCode;
        private final String processCode;
        private final Map<Integer, AggregatedShift> shiftMap = new LinkedHashMap<>();
        private String constructionVersion;

        private AggregatedGroup(String machineCode, String processCode) {
            this.machineCode = machineCode;
            this.processCode = processCode;
        }

        private void mergeShift(int shiftOrder, BigDecimal planQty, Integer sequence,
                                Date startTime, Date endTime, boolean floorNode) {
            AggregatedShift shift = this.shiftMap.computeIfAbsent(shiftOrder, key -> new AggregatedShift());
            shift.planQty = shift.planQty.add(planQty);
            if (floorNode && sequence != null) {
                // 保底节点顺位优先，若存在多个保底节点取较小顺位。
                if (shift.floorSequence == null || sequence < shift.floorSequence) {
                    shift.floorSequence = sequence;
                }
            } else if (sequence != null) {
                if (shift.normalSequence == null || sequence < shift.normalSequence) {
                    shift.normalSequence = sequence;
                }
            }
            if (startTime != null && (shift.startTime == null || startTime.before(shift.startTime))) {
                shift.startTime = new Date(startTime.getTime());
            }
            if (endTime != null && (shift.endTime == null || endTime.after(shift.endTime))) {
                shift.endTime = new Date(endTime.getTime());
            }
        }

        private boolean hasPositiveQty() {
            return this.shiftMap.values().stream()
                    .anyMatch(shift -> shift.planQty.signum() > 0);
        }

        private ScheduleMergeRowView.ShiftSlot resolveSlot(int shiftOrder) {
            AggregatedShift shift = this.shiftMap.get(shiftOrder);
            if (shift == null || shift.planQty.signum() <= 0) {
                return ScheduleMergeRowView.ShiftSlot.zero();
            }
            Integer effectiveSeq = shift.floorSequence != null ? shift.floorSequence : shift.normalSequence;
            return ScheduleMergeRowView.ShiftSlot.of(shift.planQty, effectiveSeq, shift.startTime, shift.endTime);
        }
    }

    /**
     * 单班次聚合明细。
     */
    private static final class AggregatedShift {
        private BigDecimal planQty = BigDecimal.ZERO;
        private Integer floorSequence;
        private Integer normalSequence;
        private Date startTime;
        private Date endTime;
    }
}
