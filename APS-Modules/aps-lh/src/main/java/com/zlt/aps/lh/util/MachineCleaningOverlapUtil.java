package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.CleaningTypeEnum;
import com.zlt.aps.lh.api.enums.MachineStopTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 清洗窗口与换模/换活字块窗口重叠判定工具。
 *
 * @author APS
 */
public final class MachineCleaningOverlapUtil {
    /**
     * 解析在机喷砂首检的真实开始时刻，组合场景与清洗本体结束分别表达。
     *
     * @param window 已安排的喷砂窗口
     * @return 显式首检开始；普通喷砂沿用清洗结束，空窗口返回空
     */
    public static Date resolveSandBlastInspectionStartTime(MachineCleaningWindowDTO window) {
        if (window == null) {
            return null;
        }
        Date start = window.getSandBlastInspectionStartTime();
        return start == null ? window.getCleanEndTime() : start;
    }


    private MachineCleaningOverlapUtil() {
    }

    /**
     * 判断切换窗口是否与任一清洗窗口严格相交。
     *
     * @param cleaningWindowList 清洗窗口列表
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-存在重叠；false-不存在重叠
     */
    public static boolean hasOverlap(List<MachineCleaningWindowDTO> cleaningWindowList,
                                     Date switchStartTime,
                                     Date switchEndTime) {
        if (CollectionUtils.isEmpty(cleaningWindowList)
                || Objects.isNull(switchStartTime)
                || Objects.isNull(switchEndTime)
                || !switchStartTime.before(switchEndTime)) {
            return false;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (isOverlap(cleaningWindow, switchStartTime, switchEndTime)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断切换窗口是否命中过“清洗阻塞切换”的组合场景。
     * <p>用于原因分析：喷砂允许命中 cleanEndTime 边界，表示切换正是被喷砂卡到结束时刻后才开始。</p>
     *
     * @param cleaningWindowList 清洗窗口列表
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-命中阻塞场景；false-未命中
     */
    public static boolean hasBlockingOverlap(List<MachineCleaningWindowDTO> cleaningWindowList,
                                             Date switchStartTime,
                                             Date switchEndTime) {
        if (CollectionUtils.isEmpty(cleaningWindowList)
                || Objects.isNull(switchStartTime)
                || Objects.isNull(switchEndTime)
                || !switchStartTime.before(switchEndTime)) {
            return false;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (isBlockingOverlap(cleaningWindow, switchStartTime, switchEndTime)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断指定清洗类型是否与目标窗口存在阻塞重叠。
     *
     * @param cleaningWindowList 清洗窗口列表
     * @param cleanType 清洗类型
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-存在指定清洗类型的重叠；false-不存在
     */
    public static boolean hasCleaningTypeBlockingOverlap(List<MachineCleaningWindowDTO> cleaningWindowList,
                                                         String cleanType,
                                                         Date switchStartTime,
                                                         Date switchEndTime) {
        if (CollectionUtils.isEmpty(cleaningWindowList)) {
            return false;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (Objects.nonNull(cleaningWindow)
                    && Objects.equals(cleanType, cleaningWindow.getCleanType())
                    && isBlockingOverlap(cleaningWindow, switchStartTime, switchEndTime)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析重叠窗口归属的最后一个班次索引。
     *
     * @param shifts 排程窗口班次
     * @param overlapStartTime 重叠开始时间
     * @param overlapEndTime 重叠结束时间
     * @return 最后一个重叠班次索引；未命中返回 -1
     */
    public static int resolveLastOverlapShiftIndex(List<LhShiftConfigVO> shifts,
                                                   Date overlapStartTime,
                                                   Date overlapEndTime) {
        if (CollectionUtils.isEmpty(shifts)
                || Objects.isNull(overlapStartTime)
                || Objects.isNull(overlapEndTime)
                || !overlapStartTime.before(overlapEndTime)) {
            return -1;
        }
        int lastShiftIndex = -1;
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift)
                    || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            if (shift.getShiftStartDateTime().before(overlapEndTime)
                    && shift.getShiftEndDateTime().after(overlapStartTime)) {
                lastShiftIndex = shift.getShiftIndex();
            }
        }
        return lastShiftIndex;
    }

    /**
     * 判断单个清洗窗口是否与切换窗口严格相交。
     *
     * @param cleaningWindow 清洗窗口
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-存在重叠；false-不存在重叠
     */
    public static boolean isOverlap(MachineCleaningWindowDTO cleaningWindow,
                                    Date switchStartTime,
                                    Date switchEndTime) {
        if (Objects.isNull(cleaningWindow)
                || Objects.isNull(cleaningWindow.getCleanStartTime())
                || Objects.isNull(switchStartTime)
                || Objects.isNull(switchEndTime)
                || !switchStartTime.before(switchEndTime)) {
            return false;
        }
        Date cleanEndTime = resolveEffectiveCleanEndTime(cleaningWindow);
        if (Objects.isNull(cleanEndTime)
                || !cleaningWindow.getCleanStartTime().before(cleanEndTime)) {
            return false;
        }
        // 严格相交才算重叠：仅端点相接不视为命中。
        return isWindowOverlap(cleaningWindow.getCleanStartTime(), cleanEndTime, switchStartTime, switchEndTime);
    }

    /**
     * 判断单个清洗窗口是否阻塞了切换窗口。
     * <p>喷砂允许切换开始时间与 cleanEndTime 相接，表示切换正好等待喷砂完整结束。</p>
     *
     * @param cleaningWindow 清洗窗口
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-存在阻塞；false-不存在阻塞
     */
    public static boolean isBlockingOverlap(MachineCleaningWindowDTO cleaningWindow,
                                            Date switchStartTime,
                                            Date switchEndTime) {
        if (Objects.isNull(cleaningWindow)
                || Objects.isNull(cleaningWindow.getCleanStartTime())
                || Objects.isNull(switchStartTime)
                || Objects.isNull(switchEndTime)
                || !switchStartTime.before(switchEndTime)) {
            return false;
        }
        Date cleanEndTime = resolveEffectiveCleanEndTime(cleaningWindow);
        if (Objects.isNull(cleanEndTime)
                || !cleaningWindow.getCleanStartTime().before(cleanEndTime)) {
            return false;
        }
        if (isSandBlastCleaning(cleaningWindow)) {
            return !switchStartTime.after(cleanEndTime)
                    && switchEndTime.after(cleaningWindow.getCleanStartTime());
        }
        return isOverlap(cleaningWindow, switchStartTime, switchEndTime);
    }

    /**
     * 获取清洗窗口的有效结束时间。
     *
     * @param cleaningWindow 清洗窗口
     * @return 优先取 readyTime，否则取 cleanEndTime
     */
    public static Date resolveEffectiveCleanEndTime(MachineCleaningWindowDTO cleaningWindow) {
        if (Objects.isNull(cleaningWindow)) {
            return null;
        }
        return Objects.nonNull(cleaningWindow.getReadyTime())
                ? cleaningWindow.getReadyTime() : cleaningWindow.getCleanEndTime();
    }

    /**
     * 解析窗口起点约束下机台最早可开产时间。
     *
     * <p>仅当清洗或计划停机在窗口起点或之前已经开始且尚未结束时，机台初始收尾/释放时间
     * 顺延到清洗可开产时间或停机结束时间；约束晚于窗口起点时保持原时间，由排产主链按
     * 实际生产窗口继续处理，避免把未来约束误当成窗口起点已占用来推迟机台。</p>
     *
     * @param baseTime 窗口起点等基础可用时间
     * @param cleaningWindowList 清洗窗口列表
     * @param planStopStartTime 计划停机开始时间
     * @param planStopEndTime 计划停机结束时间
     * @return 考虑窗口起点已占用约束后的最早可开产时间；基础时间为空时返回 null
     */
    public static Date resolveEarliestAvailableTime(Date baseTime,
                                                    List<MachineCleaningWindowDTO> cleaningWindowList,
                                                    Date planStopStartTime,
                                                    Date planStopEndTime) {
        if (Objects.isNull(baseTime)) {
            return null;
        }
        Date availableTime = baseTime;
        if (!CollectionUtils.isEmpty(cleaningWindowList)) {
            for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
                if (Objects.isNull(cleaningWindow)
                        || Objects.isNull(cleaningWindow.getCleanStartTime())
                        || cleaningWindow.getCleanStartTime().after(baseTime)) {
                    continue;
                }
                Date cleanReadyTime = resolveEffectiveCleanEndTime(cleaningWindow);
                if (Objects.nonNull(cleanReadyTime) && cleanReadyTime.after(availableTime)) {
                    availableTime = cleanReadyTime;
                }
            }
        }
        if (Objects.nonNull(planStopStartTime)
                && !planStopStartTime.after(baseTime)
                && Objects.nonNull(planStopEndTime)
                && planStopEndTime.after(availableTime)) {
            availableTime = planStopEndTime;
        }
        return availableTime;
    }

    /**
     * 过滤掉与切换窗口严格相交的清洗窗口。
     *
     * @param cleaningWindowList 清洗窗口列表
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return 过滤后的清洗窗口列表
     */
    public static List<MachineCleaningWindowDTO> excludeOverlapWindows(List<MachineCleaningWindowDTO> cleaningWindowList,
                                                                       Date switchStartTime,
                                                                       Date switchEndTime) {
        if (CollectionUtils.isEmpty(cleaningWindowList)) {
            return java.util.Collections.emptyList();
        }
        // 切换后的后料不再承接此前已经完成的喷砂首检事件，防止同一时刻衔接重复补量。
        cleaningWindowList = CleaningScheduleRuleUtil.excludeCompletedWindows(cleaningWindowList, switchEndTime);
        if (Objects.isNull(switchStartTime)
                || Objects.isNull(switchEndTime)
                || !switchStartTime.before(switchEndTime)) {
            return cleaningWindowList;
        }
        return cleaningWindowList.stream()
                .filter(cleaningWindow -> !isSwitchOverlap(cleaningWindow, switchStartTime, switchEndTime))
                .collect(Collectors.toList());
    }

    /**
     * 判断清洗窗口是否与换模/换活字块窗口重叠。
     *
     * <p>只检查实际清洗窗口是否与切换窗口严格相交，不检查来源设备停机计划窗口。
     * 实际清洗时间已由硫化排程按 T～T+2 窗口班次重新安排，来源计划时间不再作为
     * 产能扣减过滤和重叠判定的依据。来源计划窗口只用于备注分析的场景识别。</p>
     *
     * @param cleaningWindow 清洗窗口
     * @param switchStartTime 切换开始时间
     * @param switchEndTime 切换结束时间
     * @return true-清洗与切换窗口存在重叠；false-不存在重叠
     */
    public static boolean isSwitchOverlap(MachineCleaningWindowDTO cleaningWindow,
                                          Date switchStartTime,
                                          Date switchEndTime) {
        return isOverlap(cleaningWindow, switchStartTime, switchEndTime);
    }

    public static boolean isDryIceCleaning(MachineCleaningWindowDTO cleaningWindow) {
        return Objects.nonNull(cleaningWindow)
                && CleaningTypeEnum.DRY_ICE.getCode().equals(cleaningWindow.getCleanType());
    }

    public static boolean isSandBlastCleaning(MachineCleaningWindowDTO cleaningWindow) {
        return Objects.nonNull(cleaningWindow)
                && CleaningTypeEnum.SAND_BLAST.getCode().equals(cleaningWindow.getCleanType());
    }

    /**
     * 选择有正式来源、保留在机且包含首检的喷砂本体。
     *
     * @param window 已加载的运行侧清洗窗口
     * @return 是否可作为原模并行候选
     */
    public static boolean isInPlaceSandBlast(MachineCleaningWindowDTO window) {
        return isSandBlastCleaning(window) && !window.isOffMachineCleaning()
                && window.getHistoricalSourceChangePlanId() == null && window.getSourcePlanId() != null
                && window.getCleanStartTime() != null && window.getCleanEndTime() != null
                && window.getReadyTime() != null && window.getCleanEndTime().after(window.getCleanStartTime())
                && window.getReadyTime().after(window.getCleanEndTime())
                && window.getSandBlastFirstInspectionQty() != null && window.getSandBlastFirstInspectionQty() > 0;
    }

    /**
     * 判断清洗实际占用区间内是否存在需要组合处理的其他停机窗口。
     * <p>判断范围按物理机台统一覆盖普通设备停机、独立故障、精度/维保及其他清洗窗口；
     * 同一来源清洗事件派生的单控L/R窗口视为同一次事件，不构成“其他停机”。区间采用
     * {@code [start,end)} 严格相交口径，仅端点相接不算重叠。</p>
     *
     * @param context 排程上下文
     * @param machineCode 当前续作机台编码
     * @param cleaningWindow 待判断的清洗窗口
     * @return true-存在其他重叠停机；false-该时间段仅命中本次清洗
     */
    public static boolean hasOtherDowntimeOverlap(LhScheduleContext context,
                                                   String machineCode,
                                                   MachineCleaningWindowDTO cleaningWindow) {
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)
                || (!isSandBlastCleaning(cleaningWindow) && !isDryIceCleaning(cleaningWindow))
                || Objects.isNull(cleaningWindow.getCleanStartTime())) {
            return false;
        }
        Date cleaningEndTime = resolveEffectiveCleanEndTime(cleaningWindow);
        if (Objects.isNull(cleaningEndTime)
                || !cleaningWindow.getCleanStartTime().before(cleaningEndTime)) {
            return false;
        }
        Date cleaningStartTime = cleaningWindow.getCleanStartTime();
        String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        if (hasDeviceStopOverlap(context, physicalMachineCode, cleaningStartTime, cleaningEndTime)
                || hasFaultOverlap(context, physicalMachineCode, cleaningStartTime, cleaningEndTime)) {
            return true;
        }
        return hasMachineWindowOverlap(context, physicalMachineCode, cleaningWindow,
                cleaningStartTime, cleaningEndTime);
    }

    /**
     * 判断非清洗设备停机是否与喷砂区间重叠。
     *
     * @param context 排程上下文
     * @param physicalMachineCode 物理机台编码
     * @param startTime 喷砂开始时间
     * @param endTime 喷砂占用结束时间
     * @return true-存在重叠；false-不存在重叠
     */
    private static boolean hasDeviceStopOverlap(LhScheduleContext context,
                                                String physicalMachineCode,
                                                Date startTime,
                                                Date endTime) {
        if (CollectionUtils.isEmpty(context.getDevicePlanShutList())) {
            return false;
        }
        return LhInventoryPlanMatcher.matchPhysicalStopPlans(
                context.getDevicePlanShutList(), physicalMachineCode).stream()
                .filter(plan -> !StringUtils.equals(
                        MachineStopTypeEnum.DRY_ICE_CLEANING.getCode(), plan.getMachineStopType()))
                .filter(plan -> !StringUtils.equals(
                        MachineStopTypeEnum.SANDBLASTING_CLEANING.getCode(), plan.getMachineStopType()))
                .anyMatch(plan -> isWindowOverlap(
                        plan.getBeginDate(), plan.getEndDate(), startTime, endTime));
    }

    /**
     * 判断独立临时故障是否与喷砂区间重叠。
     *
     * @param context 排程上下文
     * @param physicalMachineCode 物理机台编码
     * @param startTime 喷砂开始时间
     * @param endTime 喷砂占用结束时间
     * @return true-存在重叠；false-不存在重叠
     */
    private static boolean hasFaultOverlap(LhScheduleContext context,
                                           String physicalMachineCode,
                                           Date startTime,
                                           Date endTime) {
        if (CollectionUtils.isEmpty(context.getTemporaryFaultWindowMap())) {
            return false;
        }
        return context.getTemporaryFaultWindowMap().values().stream()
                .filter(Objects::nonNull)
                .filter(fault -> StringUtils.equals(physicalMachineCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(fault.getMachineCode())))
                .anyMatch(fault -> isWindowOverlap(
                        fault.getStartTime(), fault.getEndTime(), startTime, endTime));
    }

    /**
     * 判断精度/维保或其他清洗窗口是否与喷砂区间重叠。
     *
     * @param context 排程上下文
     * @param physicalMachineCode 物理机台编码
     * @param sandBlastWindow 当前喷砂事件
     * @param startTime 喷砂开始时间
     * @param endTime 喷砂占用结束时间
     * @return true-存在重叠；false-不存在重叠
     */
    private static boolean hasMachineWindowOverlap(LhScheduleContext context,
                                                   String physicalMachineCode,
                                                   MachineCleaningWindowDTO sandBlastWindow,
                                                   Date startTime,
                                                   Date endTime) {
        if (CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return false;
        }
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (Objects.isNull(machine) || !StringUtils.equals(physicalMachineCode,
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode()))) {
                continue;
            }
            List<MachineMaintenanceWindowDTO> maintenanceWindowList =
                    CollectionUtils.isEmpty(machine.getMaintenanceWindowList())
                            ? Collections.<MachineMaintenanceWindowDTO>emptyList()
                            : machine.getMaintenanceWindowList();
            boolean maintenanceOverlap = maintenanceWindowList.stream()
                    .filter(Objects::nonNull)
                    .anyMatch(window -> isWindowOverlap(window.getMaintenanceStartTime(),
                            Objects.nonNull(window.getProductionResumeTime())
                                    ? window.getProductionResumeTime() : window.getMaintenanceEndTime(),
                            startTime, endTime));
            if (maintenanceOverlap) {
                return true;
            }
            List<MachineCleaningWindowDTO> cleaningWindowList =
                    CollectionUtils.isEmpty(machine.getCleaningWindowList())
                            ? Collections.<MachineCleaningWindowDTO>emptyList()
                            : machine.getCleaningWindowList();
            boolean otherCleaningOverlap = cleaningWindowList.stream()
                    .filter(Objects::nonNull)
                    .filter(window -> !isSameCleaningEvent(window, sandBlastWindow))
                    .anyMatch(window -> isWindowOverlap(window.getCleanStartTime(),
                            resolveEffectiveCleanEndTime(window), startTime, endTime));
            if (otherCleaningOverlap) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断两个运行侧窗口是否属于同一物理清洗事件。
     *
     * @param left 左侧窗口
     * @param right 右侧窗口
     * @return true-同一清洗事件；false-不同事件
     */
    private static boolean isSameCleaningEvent(MachineCleaningWindowDTO left,
                                               MachineCleaningWindowDTO right) {
        if (left == right) {
            return true;
        }
        if (Objects.isNull(left) || Objects.isNull(right)) {
            return false;
        }
        if (Objects.nonNull(left.getSourcePlanId()) || Objects.nonNull(right.getSourcePlanId())) {
            return Objects.equals(left.getSourcePlanId(), right.getSourcePlanId());
        }
        return Objects.equals(left.getCleanType(), right.getCleanType())
                && Objects.equals(left.getCleanStartTime(), right.getCleanStartTime())
                && Objects.equals(resolveEffectiveCleanEndTime(left), resolveEffectiveCleanEndTime(right));
    }

    /**
     * 解析用于换模重叠备注的清洗开始时间。
     *
     * @param cleaningWindow 清洗窗口
     * @return 来源计划开始时间优先；无来源计划时返回实际清洗开始时间
     */
    public static Date resolveMouldChangeAnalysisStartTime(MachineCleaningWindowDTO cleaningWindow) {
        if (Objects.isNull(cleaningWindow)) {
            return null;
        }
        return Objects.nonNull(cleaningWindow.getSourcePlanStartTime())
                ? cleaningWindow.getSourcePlanStartTime() : cleaningWindow.getCleanStartTime();
    }

    /**
     * 解析用于换模重叠备注的清洗结束时间。
     *
     * @param cleaningWindow 清洗窗口
     * @return 来源计划结束时间优先；无来源计划时返回实际清洗结束时间
     */
    public static Date resolveMouldChangeAnalysisEndTime(MachineCleaningWindowDTO cleaningWindow) {
        if (Objects.isNull(cleaningWindow)) {
            return null;
        }
        return Objects.nonNull(cleaningWindow.getSourcePlanEndTime())
                ? cleaningWindow.getSourcePlanEndTime() : cleaningWindow.getCleanEndTime();
    }

    private static boolean isWindowOverlap(Date leftStartTime,
                                           Date leftEndTime,
                                           Date rightStartTime,
                                           Date rightEndTime) {
        return Objects.nonNull(leftStartTime)
                && Objects.nonNull(leftEndTime)
                && Objects.nonNull(rightStartTime)
                && Objects.nonNull(rightEndTime)
                && leftEndTime.after(leftStartTime)
                && rightEndTime.after(rightStartTime)
                && leftStartTime.before(rightEndTime)
                && leftEndTime.after(rightStartTime);
    }

    private static Date later(Date current, Date candidate) {
        if (candidate == null) {
            return current;
        }
        if (current == null || candidate.after(current)) {
            return candidate;
        }
        return current;
    }
}
