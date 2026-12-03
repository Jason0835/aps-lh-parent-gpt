package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.enums.MachineStopTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanTimeline;
import com.zlt.aps.lh.engine.strategy.support.RepairPlanResult;
import com.zlt.aps.lh.engine.strategy.support.RepairPlanRuntimeState;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 计划性维修组合解析，统一真实切换容量投影、普通精度准备边界及其他组合拒绝范围。
 * 故障不进入组合编排，清洗及未定义多事项仍沿用原占用并集和调用顺序。
 *
 * @author APS
 * @date 2026/10/21
 */
public final class LhRepairOverlapResolver {

    /**
     * 禁止创建无状态组合解析器实例。
     */
    private LhRepairOverlapResolver() {
    }

    /**
     * 一次计算维修命中及生产下限，零预热时也保留独立命中标志。
     * 真实重叠时维修及一次预热与切换并行，准备完成后再执行首检。
     *
     * @param context 当前批次，可为空
     * @param plans 实际停机列表
     * @param machineCode 当前运行侧
     * @param previousProductionEndTime 前序生产结束时间
     * @param switchStartTime 当前切换开始时间
     * @param switchEndTime 当前切换自身完成时间
     * @return 不修改固定事实或生产资源的独立维修结果
     */
    public static RepairPlanResult resolveSwitch(LhScheduleContext context, List<MdmDevicePlanShut> plans,
            String machineCode, Date previousProductionEndTime, Date switchStartTime, Date switchEndTime) {
        RepairPlanResult result = new RepairPlanResult();
        result.setMachineCode(machineCode);
        result.setPhysicalMachineCode(LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode));
        result.setProductionNotBefore(RepairPlanRuntimeState.copyDate(switchEndTime));
        List<MachineMaintenanceWindowDTO> windows =
                LhPlannedRepairResolver.resolveCapacityWindows(context, plans, machineCode);
        result.setPlannedRepairItems(windows);
        List<MachineMaintenanceWindowDTO> capacityWindows =
                adaptCapacityWindowsForSwitch(windows, switchStartTime, switchEndTime);
        result.getCapacityWindows().addAll(capacityWindows);
        if (context != null) {
            result.setInputVersion(context.getRepairPlanRuntimeState().getConstraintVersion());
        }
        if (StringUtils.isEmpty(machineCode) || switchStartTime == null || switchEndTime == null) {
            return result;
        }
        Date productionReadyTime = switchEndTime;
        boolean repairTimelineStarted = false;
        for (MachineMaintenanceWindowDTO window : capacityWindows) {
            Date repairStartTime = window.getMaintenanceStartTime();
            Date repairResumeTime = window.getProductionResumeTime();
            // 前序生产已越过该恢复点时，不再让已完成维修影响后续切换。
            if (previousProductionEndTime != null && !previousProductionEndTime.before(repairResumeTime)) {
                continue;
            }
            if (!repairTimelineStarted) {
                if (!switchStartTime.before(repairResumeTime)) {
                    continue;
                }
                if (switchEndTime.before(repairStartTime)) {
                    break;
                }
                repairTimelineStarted = true;
            } else if (repairStartTime.after(productionReadyTime)) {
                // 尚未进入当前恢复区间的未来维修，继续交给班次容量处理。
                break;
            }
            // 维修及一次预热与切换并行取最晚完成，准备下限不代表首检已经完成。
            Date candidateReadyTime = repairResumeTime.after(switchEndTime) ? repairResumeTime : switchEndTime;
            if (candidateReadyTime.after(productionReadyTime)) {
                productionReadyTime = candidateReadyTime;
            }
        }
        result.setPlannedRepairAffectingSwitch(repairTimelineStarted);
        result.setProductionNotBefore(RepairPlanRuntimeState.copyDate(productionReadyTime));
        if (repairTimelineStarted) {
            result.setOverlapStatus(RepairPlanResult.OverlapStatus.SUPPORTED);
            result.setReason("维修及一次预热与切换并行取最晚完成点，准备完成后按真实容量正向首检");
        }
        return result;
    }

    /**
     * 将真实相交的05窗口投影为当前切换专用容量，准备完成前禁产并隔离候选状态。
     * 非相交维修、精度、故障及其他窗口原样复制；不得将该投影写回批次固定事实。
     *
     * @param windows 已解析的容量窗口，未提供窗口时不产生额外约束
     * @param switchStartTime 真实切换开始时间
     * @param switchEndTime 真实切换自身完成时间，不使用后移的生产或首检结束时间
     * @return 当前候选持有的独立容量窗口
     */
    public static List<MachineMaintenanceWindowDTO> adaptCapacityWindowsForSwitch(
            List<MachineMaintenanceWindowDTO> windows, Date switchStartTime, Date switchEndTime) {
        return adaptCapacityWindowsForSwitch(windows, switchStartTime, switchEndTime, false);
    }

    /**
     * 按首检时间契约构造当前切换的独立维修容量副本。
     * 换模内首检仅保留维修及一次预热禁产，正常生产仍由切换完成时间约束。
     *
     * @param windows 原始容量窗口
     * @param switchStartTime 真实切换开始
     * @param switchEndTime 真实切换完成
     * @param inspectionIncluded 首检是否允许位于换模总时长内
     * @return 不修改固定来源的候选容量窗口
     */
    public static List<MachineMaintenanceWindowDTO> adaptCapacityWindowsForSwitch(
            List<MachineMaintenanceWindowDTO> windows, Date switchStartTime, Date switchEndTime,
            boolean inspectionIncluded) {
        if (CollectionUtils.isEmpty(windows)) {
            return Collections.emptyList();
        }
        return windows.stream().map(MachineMaintenanceWindowDTO::copy).map(window -> {
            if (StringUtils.equals(LhPlannedRepairResolver.PLANNED_REPAIR_CAPACITY_WINDOW_TYPE,
                    window.getMaintenanceType())
                    && overlaps(switchStartTime, switchEndTime,
                    window.getMaintenanceStartTime(), window.getMaintenanceEndTime())) {
                // 组合后料不继承维修前固定量；含首检时保留真实预热，不延长到换模末端。
                window.setRepairCombinedWithSwitch(true);
                if (!inspectionIncluded && switchEndTime.after(window.getProductionResumeTime())) {
                    window.setProductionResumeTime(RepairPlanRuntimeState.copyDate(switchEndTime));
                }
            }
            return window;
        }).collect(Collectors.toList());
    }

    /**
     * 保留精度正式接受或组合复核中与设备停机实际相交的原拒绝范围。
     * 不扩大为同日拒绝，不处理独立故障，也不撤销维修来源。
     *
     * @param plans 原实际停机列表，保持原顺序
     * @param physicalMachineCode 精度所属物理机台
     * @param start 精度或完整组合起点
     * @param end 精度或完整组合终点
     * @param reasonPrefix 原调用位置的拒绝说明
     * @return 当前候选的原拒绝结果，无相交时状态为无重叠
     */
    public static RepairPlanResult resolveWithPrecision(List<MdmDevicePlanShut> plans, String physicalMachineCode,
            Date start, Date end, String reasonPrefix) {
        RepairPlanResult result = new RepairPlanResult();
        result.setPhysicalMachineCode(physicalMachineCode);
        for (MdmDevicePlanShut stop : LhInventoryPlanMatcher.matchPhysicalStopPlans(plans, physicalMachineCode)) {
            if (overlaps(start, end, stop.getBeginDate(), stop.getEndDate())) {
                result.setOverlapStatus(RepairPlanResult.OverlapStatus.UNSUPPORTED);
                result.setReason(reasonPrefix + stop.getMachineStopType());
                return result;
            }
        }
        return result;
    }

    /**
     * 合并普通精度与05维修的准备完成边界，保持其他停机的原拒绝范围。
     * 维修按实际开始排序，新增相交维修可延长准备区间；各段预热并行取晚，不累加时长。
     *
     * @param context 当前参数上下文
     * @param physicalMachineCode 物理机台或运行侧编码
     * @param start 精度与切换组合的最早开始时间
     * @param readyTime 已知准备完成时间，复核时可传入首检结束时间
     * @return 独立结果，productionNotBefore为各项准备的最晚完成时刻
     */
    public static RepairPlanResult resolvePrecisionPreparation(LhScheduleContext context,
            String physicalMachineCode, Date start, Date readyTime) {
        return resolvePrecisionPreparation(context, physicalMachineCode, start, readyTime, null);
    }

    /**
     * 从独立精度安排读取本体区间，试算与正式接受共享强制精度身份。
     *
     * @param context 排程上下文
     * @param timeline 本次接受或复核的设备安排
     * @param readyTime 对应阶段需要检查的准备或恢复边界
     * @return 物理机台停机组合判定
     */
    static RepairPlanResult resolvePrecisionPreparation(LhScheduleContext context, EquipmentPlanTimeline timeline,
            Date readyTime) {
        return resolvePrecisionPreparation(context, timeline.getPhysicalMachineCode(), timeline.getMaintenanceStartTime(),
                readyTime, timeline.isForceDown() ? timeline.getMaintenanceEndTime() : null);
    }

    /**
     * 按实际停机来源解析精度准备边界。仅强制精度本体相交的盘点可并行，盘点结束无需追加预热。
     *
     * @param context 排程上下文
     * @param physicalMachineCode 精度所属机台
     * @param start 精度或准备开始时间
     * @param readyTime 已知准备完成时间
     * @param forcedPrecisionEnd 强制精度本体结束时间，普通精度及切换组合传空
     * @return 停机组合判定及最早恢复时间
     */
    static RepairPlanResult resolvePrecisionPreparation(LhScheduleContext context, String physicalMachineCode,
            Date start, Date readyTime, Date forcedPrecisionEnd) {
        RepairPlanResult result = new RepairPlanResult();
        result.setPhysicalMachineCode(LhSingleControlMachineUtil.resolvePhysicalMachineCode(physicalMachineCode));
        result.setProductionNotBefore(RepairPlanRuntimeState.copyDate(readyTime));
        if (Objects.isNull(context) || Objects.isNull(start) || Objects.isNull(readyTime)) {
            return result;
        }
        List<MdmDevicePlanShut> plans = LhInventoryPlanMatcher.matchPhysicalStopPlans(
                context.getDevicePlanShutList(), physicalMachineCode).stream()
                .filter(plan -> Objects.nonNull(plan.getBeginDate()) && Objects.nonNull(plan.getEndDate()))
                .sorted(Comparator.comparing(MdmDevicePlanShut::getBeginDate)).collect(Collectors.toList());
        Date combinedReady = readyTime;
        for (MdmDevicePlanShut plan : plans) {
            if (!overlaps(start, combinedReady, plan.getBeginDate(), plan.getEndDate())) {
                continue;
            }
            if (isPrecisionInventoryOverlap(plan, start, forcedPrecisionEnd)) {
                result.setOverlapStatus(RepairPlanResult.OverlapStatus.SUPPORTED);
                if (plan.getEndDate().after(combinedReady)) {
                    combinedReady = plan.getEndDate();
                }
                continue;
            }
            if (!MachineStopTypeEnum.PLANNED_REPAIR.getCode().equals(plan.getMachineStopType())) {
                result.setOverlapStatus(RepairPlanResult.OverlapStatus.UNSUPPORTED);
                result.setReason("精度与其他设备停机重叠尚未接入，停机类型=" + plan.getMachineStopType());
                return result;
            }
            Date repairReady = LhScheduleTimeUtil.addMinutes(plan.getEndDate(),
                    LhScheduleTimeUtil.getCapsulePreheatMinutes(context));
            if (repairReady.after(combinedReady)) {
                combinedReady = repairReady;
            }
            result.getSourcePlans().add(RepairPlanRuntimeState.copySource(plan));
            result.setOverlapStatus(RepairPlanResult.OverlapStatus.SUPPORTED);
        }
        result.setProductionNotBefore(RepairPlanRuntimeState.copyDate(combinedReady));
        if (result.getOverlapStatus() == RepairPlanResult.OverlapStatus.SUPPORTED && result.getSourcePlans().isEmpty()) {
            result.setReason("强制精度与盘点并行，恢复取盘点和精度准备的较晚结束");
        } else {
            result.setReason("维修及精度、切换按实际准备完成时刻取最晚值，公共首检仅执行一次");
        }
        return result;
    }

    /**
     * 判断已匹配到物理机台的盘点是否与强制精度本体真正相交。
     *
     * @param plan 匹配后的停机来源
     * @param start 精度本体开始
     * @param end 强制精度本体结束，普通精度传空
     * @return 两个有效区间有交集时允许并行
     */
    static boolean isPrecisionInventoryOverlap(MdmDevicePlanShut plan, Date start, Date end) {
        return LhInventoryOverlapResolver.isInventory(plan)
                && overlaps(start, end, plan.getBeginDate(), plan.getEndDate());
    }

    /**
     * 清洗组合保留原独立有效窗口及容量并集，不增加取消或拒绝规则。
     *
     * @param result 本次维修候选结果
     * @return 明确沿用原路径的结果，不改变时间和窗口
     */
    public static RepairPlanResult resolveWithCleaning(RepairPlanResult result) {
        result.setOverlapStatus(RepairPlanResult.OverlapStatus.EXISTING_PATH);
        result.setReason("维修与清洗沿用现有有效窗口和容量并集，不增加协同处置");
        return result;
    }

    /**
     * 多事项扩展口保留现有执行顺序，不拼接尚未定义的协同规则。
     *
     * @param result 本次维修候选结果
     * @return 标记原路径且保留全部约束的结果
     */
    public static RepairPlanResult resolveMultipleOverlaps(RepairPlanResult result) {
        result.setOverlapStatus(RepairPlanResult.OverlapStatus.EXISTING_PATH);
        result.setReason("维修多事项协同规则待扩展，继续执行既有各业务约束和容量并集");
        return result;
    }

    /**
     * 按原半开区间判断实际相交，端点相等不算重叠。
     *
     * @param start 当前起点
     * @param end 当前终点
     * @param otherStart 另一实际起点
     * @param otherEnd 另一实际终点
     * @return 是否存在真实交集
     */
    private static boolean overlaps(Date start, Date end, Date otherStart, Date otherEnd) {
        return start != null && end != null && otherStart != null && otherEnd != null
                && start.before(end) && otherStart.before(otherEnd)
                && start.before(otherEnd) && end.after(otherStart);
    }
}
