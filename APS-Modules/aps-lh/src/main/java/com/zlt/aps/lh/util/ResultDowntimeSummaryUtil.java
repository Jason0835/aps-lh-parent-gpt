package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.CleaningTypeEnum;
import com.zlt.aps.lh.service.impl.LhInventoryOverlapResolver;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import org.springframework.util.CollectionUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 排程结果停机摘要工具。
 *
 * <p>将结果实际命中的保养、停机、清洗窗口回填到结果主表，便于排查定位。</p>
 *
 * @author APS
 */
public final class ResultDowntimeSummaryUtil {

    /**
     * 强制精度停产及准备区间覆盖班次追加的原因。
     */
    private static final String FORCED_PRECISION_PLAN_ANALYSIS = "强制精度计划";
    /** 精度保养结束时间所在班次必须写入的固定原因 */
    private static final String PRECISION_PLAN_ANALYSIS = "精度计划";
    /** 正规换模与精度计划重叠时写入班次分析的组合原因 */
    private static final String MOULD_CHANGE_PRECISION_PLAN_ANALYSIS = "换模+精度计划";
    /**
     * 正规换模与精度真实并行时的组合原因。
     */
    private static final String PRECISION_MOULD_CHANGE_ANALYSIS = "精度计划+换模";
    /**
     * 换活字块与精度真实并行时的组合原因。
     */
    private static final String PRECISION_TYPE_BLOCK_ANALYSIS = "精度计划+换活字块";
    /** 喷砂与精度保养重叠时写入班次分析的固定原因 */
    private static final String SAND_BLAST_PRECISION_ANALYSIS = "喷砂清洗+精度";
    /** 喷砂与设备停机计划重叠时写入班次分析的固定原因 */
    private static final String SAND_BLAST_SHUTDOWN_ANALYSIS = "喷砂清洗+维修(设备停机计划)";
    /** 干冰清洗与普通换模重叠时写入班次分析的固定原因 */
    private static final String DRY_ICE_MOULD_CHANGE_ANALYSIS = "干冰清洗+换模";
    /**
     * 保留原模且干冰与换活字块重叠时的班次原因。
     */
    private static final String DRY_ICE_TYPE_BLOCK_ANALYSIS = "干冰清洗+换活字块";
    /** 喷砂清洗与普通换模重叠时写入班次分析的固定原因 */
    private static final String SAND_BLAST_MOULD_CHANGE_ANALYSIS = "喷砂清洗+换模";
    /** 单独干冰清洗时写入班次分析的固定原因 */
    private static final String DRY_ICE_ANALYSIS = "干冰清洗";
    /** 单独喷砂清洗时写入班次分析的固定原因 */
    private static final String SAND_BLAST_ANALYSIS = "喷砂清洗";
    /** 标识为是的固定值 */
    private static final String YES_FLAG = "1";
    /**
     * 硫化精度备注可识别的精度原因项封闭集合。
     *
     * <p>包含单独精度保养以及与换模/换活字块真实并行时的组合写法，供排产小结等下游消费方统一匹配，
     * 避免算法新增组合写法后下游精确匹配不到导致备注漏取。注意：喷砂清洗与精度重叠的
     * {@code 喷砂清洗+精度} 表示清洗动作，不属于精度备注口径，故不在此集合中。</p>
     */
    private static final Set<String> PRECISION_ANALYSIS_ITEMS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    PRECISION_PLAN_ANALYSIS,
                    FORCED_PRECISION_PLAN_ANALYSIS,
                    PRECISION_MOULD_CHANGE_ANALYSIS,
                    PRECISION_TYPE_BLOCK_ANALYSIS,
                    MOULD_CHANGE_PRECISION_PLAN_ANALYSIS)));

    private ResultDowntimeSummaryUtil() {
    }

    /**
     * 判断班次分析中的单个原因项是否表示硫化精度保养。
     *
     * <p>仅做精确等于匹配，命中范围为 {@link #PRECISION_ANALYSIS_ITEMS} 封闭集合：
     * 单独精度（{@code 精度计划}）、与正规换模并行的 {@code 精度计划+换模}、
     * 与换活字块并行的 {@code 精度计划+换活字块}，以及历史残留写法 {@code 换模+精度计划}。
     * {@code 喷砂清洗+精度} 等清洗组合原因不命中，仍归模具清洗栏位展示。</p>
     *
     * @param analysisItem 已完成分隔符拆分和 trim 的独立原因项
     * @return true-表示硫化精度保养；false-不是或入参为空
     */
    public static boolean isPrecisionAnalysisItem(String analysisItem) {
        return Objects.nonNull(analysisItem) && PRECISION_ANALYSIS_ITEMS.contains(analysisItem);
    }

    /**
     * 按结果实际排产时间段回填停机摘要。
     *
     * @param result 排程结果
     * @param maintenanceWindowList 保养窗口
     * @param cleaningWindowList 清洗窗口
     * @param devicePlanShutList 设备停机窗口
     * @param scheduleWindowShifts 完整排程班次窗口
     */
    public static void fillDowntimeSummary(LhScheduleResult result,
                                           List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                           List<MachineCleaningWindowDTO> cleaningWindowList,
                                           List<MdmDevicePlanShut> devicePlanShutList,
                                           List<LhShiftConfigVO> scheduleWindowShifts) {
        clearDowntimeSummary(result);
        if (Objects.isNull(result)) {
            return;
        }
        Date productionStartTime = resolveFirstPlannedShiftStartTime(result);
        Date productionEndTime = result.getSpecEndTime();
        if (Objects.isNull(productionStartTime) || Objects.isNull(productionEndTime)
                || !productionEndTime.after(productionStartTime)) {
            return;
        }
        fillMaintenanceSummary(result, maintenanceWindowList, productionStartTime, productionEndTime);
        // “精度计划”固定原因只允许在最终结果阶段统一绑定一次；此处只回填中间态摘要，
        // 避免同一机台多个结果在反复重算时残留重复原因。
        // 清洗摘要是机台级口径：只要该机台存在有效清洗窗口就回填，不按结果生产时段截断，
        // 避免清洗恰好从完工时刻开始时被边界判定漏掉。
        // 离机喷砂的置换容量投影只表达新模具准备，不属于机台实际清洗摘要或清洗原因。
        if (!CollectionUtils.isEmpty(cleaningWindowList)) {
            cleaningWindowList = cleaningWindowList.stream().filter(Objects::nonNull)
                    .filter(window -> !window.isOffMachineCleaning()).collect(java.util.stream.Collectors.toList());
        }
        fillCleaningSummary(result, cleaningWindowList);
        fillShutdownSummary(result, devicePlanShutList, productionStartTime, productionEndTime);
        // 喷砂清洗与精度/维修实际重叠时，才在对应的最后一个重叠班次追加固定原因。
        appendSandBlastDowntimeAnalysis(result, cleaningWindowList, maintenanceWindowList,
                devicePlanShutList, scheduleWindowShifts);
        // 未与换模/维修/精度重叠的单独清洗，也要在实际开始清洗的班次写入简洁原因。
        // 换模区间上界取换模完成时间（换模开始+换模总时长）与首个生产班次开始时间的较大者，
        // 避免换模开始时间与生产开始时间相同时（零时长区间）重叠检测失效导致重复写单独清洗原因。
        Date mouldChangeStartTime = result.getMouldChangeStartTime();
        Date switchOverlapEndTime = productionStartTime;
        if (Objects.nonNull(mouldChangeStartTime)) {
            Date mouldChangeCompleteTime = LhScheduleTimeUtil.addHours(mouldChangeStartTime,
                    LhScheduleConstant.MOULD_CHANGE_TOTAL_HOURS);
            switchOverlapEndTime = mouldChangeCompleteTime.after(productionStartTime)
                    ? mouldChangeCompleteTime : productionStartTime;
        }
        // 换活字块结果的清洗备注由 TypeBlockProductionStrategy.applyTypeBlockCleaningAnalysis 统一处理，
        // 此处跳过单独清洗备注，避免与"清洗+换活字块"重复。
        if (!YES_FLAG.equals(result.getIsTypeBlock())) {
            appendStandaloneCleaningAnalysis(result, cleaningWindowList, maintenanceWindowList,
                    devicePlanShutList, mouldChangeStartTime, switchOverlapEndTime,
                    scheduleWindowShifts);
        }
    }

    /**
     * 清空停机摘要字段。
     *
     * @param result 排程结果
     */
    public static void clearDowntimeSummary(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return;
        }
        clearMaintenanceSummaryAndAnalysis(result);
        result.setShutdownStartTime(null);
        result.setShutdownEndTime(null);
        result.setCleaningStartTime(null);
        result.setCleaningEndTime(null);
    }

    /**
     * 根据同一来源事件的最终处置更新清洗摘要，移除取消事件遗留的独立清洗原因。
     * 只修改清洗摘要，不重新分配数量，也不清除维修、普通首检和换模等原因。
     *
     * @param result 当前机台排程结果
     * @param effectiveWindows 仍在机执行的独立清洗窗口
     * @param cancelledWindows 已取消的来源清洗窗口
     * @param shifts 当前排程窗口班次
     */
    public static void refreshCancelledCleaningSummary(LhScheduleResult result,
            List<MachineCleaningWindowDTO> effectiveWindows,
            List<MachineCleaningWindowDTO> cancelledWindows, List<LhShiftConfigVO> shifts) {
        result.setCleaningStartTime(null);
        result.setCleaningEndTime(null);
        fillCleaningSummary(result, effectiveWindows);
        for (MachineCleaningWindowDTO cancelled : cancelledWindows) {
            for (LhShiftConfigVO shift : shifts) {
                if (!MachineCleaningOverlapUtil.isOverlap(cancelled,
                        shift.getShiftStartDateTime(), shift.getShiftEndDateTime())
                        && !(MachineCleaningOverlapUtil.isSandBlastCleaning(cancelled)
                        && Objects.equals(cancelled.getSandBlastInspectionShiftStartTime(), shift.getShiftStartDateTime()))) {
                    continue;
                }
                // 同班仍有相同类型的独立清洗时，不能把另一个来源事件的有效原因清掉。
                boolean retained = effectiveWindows.stream()
                        .filter(window -> Objects.equals(window.getCleanType(), cancelled.getCleanType()))
                        .anyMatch(window -> MachineCleaningOverlapUtil.isOverlap(window,
                                shift.getShiftStartDateTime(), shift.getShiftEndDateTime()));
                if (retained) {
                    continue;
                }
                ShiftFieldUtil.removeShiftAnalysis(result, shift.getShiftIndex(),
                        resolveStandaloneCleaningAnalysis(cancelled));
                if (MachineCleaningOverlapUtil.isSandBlastCleaning(cancelled)) {
                    ShiftFieldUtil.removeShiftAnalysis(result, shift.getShiftIndex(), "喷砂清洗首检");
                    ShiftFieldUtil.removeShiftAnalysis(result, shift.getShiftIndex(), SAND_BLAST_PRECISION_ANALYSIS);
                    ShiftFieldUtil.removeShiftAnalysis(result, shift.getShiftIndex(), SAND_BLAST_SHUTDOWN_ANALYSIS);
                }
            }
        }
    }

    /**
     * 清除单条结果上的精度保养摘要和固定班次原因。
     * <p>最终结果绑定前先清理同机台所有结果，再仅对唯一目标结果重新绑定，保证“精度计划”及
     * “换模+精度计划”不会因中间态重算、结果复制或无后续 SKU 回退而重复落到多条结果；
     * 清洗、维修及其他班次原因保持不变。</p>
     *
     * @param result 待清理的排程结果
     */
    public static void clearMaintenanceSummaryAndAnalysis(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return;
        }
        result.setMaintenanceStartTime(null);
        result.setMaintenanceEndTime(null);
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, PRECISION_PLAN_ANALYSIS);
            ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, FORCED_PRECISION_PLAN_ANALYSIS);
            ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, MOULD_CHANGE_PRECISION_PLAN_ANALYSIS);
            ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, PRECISION_MOULD_CHANGE_ANALYSIS);
            ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, PRECISION_TYPE_BLOCK_ANALYSIS);
        }
    }

    /**
     * 将机台实际挂载的精度保养窗口绑定到最终选定的排程结果，并写入班次原因。
     * <p>正常情况下绑定首条保养后结果；保养后没有后续 SKU 时由调用方传入机台最后一条结果。
     * 只有保养结束时间真实落入本批标准班次窗口时才绑定；未来保养继续保留运行态窗口、过程日志和
     * 计划日期回填，待后续排程覆盖该日期时再生成结果摘要及“精度计划”原因。</p>
     *
     * @param result 待绑定结果
     * @param maintenanceWindowList 机台精度保养窗口
     * @param scheduleWindowShifts 排程窗口标准班次
     * @return true-已绑定当前排程窗口内的保养；false-没有可绑定的当前窗口保养
     */
    public static boolean bindMaintenanceSummaryAndAnalysis(
            LhScheduleResult result,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            List<LhShiftConfigVO> scheduleWindowShifts) {
        return bindMaintenanceSummaryAndAnalysis(result, maintenanceWindowList,
                scheduleWindowShifts, LhScheduleConstant.MOULD_CHANGE_TOTAL_HOURS);
    }

    /**
     * 将机台精度计划绑定到最终结果，并按实际换模区间写入互斥班次原因。
     *
     * @param result 待绑定结果
     * @param maintenanceWindowList 机台精度计划窗口
     * @param scheduleWindowShifts 排程窗口标准班次
     * @param mouldChangeHours 现有正规换模参数解析结果
     * @return true-已绑定当前排程窗口内的精度计划；false-没有可绑定窗口
     */
    public static boolean bindMaintenanceSummaryAndAnalysis(
            LhScheduleResult result,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            List<LhShiftConfigVO> scheduleWindowShifts,
            int mouldChangeHours) {
        if (Objects.isNull(result) || CollectionUtils.isEmpty(maintenanceWindowList)) {
            return false;
        }
        appendForcedPrecisionAnalysis(result, maintenanceWindowList, scheduleWindowShifts);
        Date earliestStartTime = null;
        Date latestEndTime = null;
        for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
            if (Objects.isNull(maintenanceWindow)
                    || Objects.isNull(maintenanceWindow.getMaintenanceStartTime())
                    || Objects.isNull(maintenanceWindow.getMaintenanceEndTime())
                    || !maintenanceWindow.getMaintenanceStartTime().before(
                    maintenanceWindow.getMaintenanceEndTime())) {
                continue;
            }
            // 结果仅有固定数量的班次字段。未来保养若尚未进入本批班次窗口，不应把摘要错误绑定到
            // 当前最后一条生产结果，也不存在可填写“精度计划”的对应班次。
            if (resolveShiftIndexByStartTime(
                    scheduleWindowShifts, maintenanceWindow.getMaintenanceEndTime()) <= 0) {
                continue;
            }
            earliestStartTime = earlier(earliestStartTime, maintenanceWindow.getMaintenanceStartTime());
            latestEndTime = later(latestEndTime, maintenanceWindow.getMaintenanceEndTime());
        }
        if (Objects.isNull(earliestStartTime) || Objects.isNull(latestEndTime)) {
            return false;
        }
        result.setMaintenanceStartTime(earliestStartTime);
        result.setMaintenanceEndTime(latestEndTime);
        appendMaintenanceEndShiftAnalysis(
                result, maintenanceWindowList, scheduleWindowShifts, mouldChangeHours);
        return true;
    }

    /**
     * 向强制精度及胶囊准备占用到的每个标准班次追加原因，重复绑定不覆盖其他原因。
     *
     * @param result 最终选定的物理机台结果
     * @param windows 机台精度窗口
     * @param shifts 本轮标准班次
     */
    private static void appendForcedPrecisionAnalysis(LhScheduleResult result,
            List<MachineMaintenanceWindowDTO> windows, List<LhShiftConfigVO> shifts) {
        if (CollectionUtils.isEmpty(shifts)) {
            return;
        }
        for (MachineMaintenanceWindowDTO window : windows) {
            if (Objects.isNull(window) || !window.isForceDown()) {
                continue;
            }
            Date endTime = Objects.nonNull(window.getProductionResumeTime())
                    ? window.getProductionResumeTime() : window.getMaintenanceEndTime();
            for (LhShiftConfigVO shift : shifts) {
                if (Objects.nonNull(shift) && isWindowOverlap(window.getMaintenanceStartTime(), endTime,
                        shift.getShiftStartDateTime(), shift.getShiftEndDateTime())) {
                    ShiftFieldUtil.appendShiftAnalysis(result, shift.getShiftIndex(), FORCED_PRECISION_PLAN_ANALYSIS);
                }
            }
        }
    }

    private static void fillMaintenanceSummary(LhScheduleResult result,
                                               List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                               Date productionStartTime,
                                               Date productionEndTime) {
        if (CollectionUtils.isEmpty(maintenanceWindowList)) {
            return;
        }
        Date earliestStartTime = null;
        Date latestEndTime = null;
        for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
            if (Objects.isNull(maintenanceWindow)
                    || Objects.isNull(maintenanceWindow.getMaintenanceStartTime())
                    || Objects.isNull(maintenanceWindow.getMaintenanceEndTime())
                    || !isWindowOverlap(maintenanceWindow.getMaintenanceStartTime(),
                    maintenanceWindow.getMaintenanceEndTime(), productionStartTime, productionEndTime)) {
                continue;
            }
            earliestStartTime = earlier(earliestStartTime, maintenanceWindow.getMaintenanceStartTime());
            latestEndTime = later(latestEndTime, maintenanceWindow.getMaintenanceEndTime());
        }
        result.setMaintenanceStartTime(earliestStartTime);
        result.setMaintenanceEndTime(latestEndTime);
    }

    /**
     * 在精度保养结束时间所在标准班次追加互斥原因。
     * <p>实际正规换模区间与“精度计划+胶囊预热”完整占用区间重叠时，仅写
     * “换模+精度计划”；未重叠时写“精度计划”。</p>
     *
     * @param result 排程结果
     * @param maintenanceWindowList 精度计划窗口
     * @param scheduleWindowShifts 排程窗口标准班次
     * @param mouldChangeHours 现有正规换模时长
     */
    private static void appendMaintenanceEndShiftAnalysis(LhScheduleResult result,
                                                          List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                          List<LhShiftConfigVO> scheduleWindowShifts,
                                                          int mouldChangeHours) {
        if (Objects.isNull(result) || Objects.isNull(result.getMaintenanceEndTime())) {
            return;
        }
        int shiftIndex = resolveShiftIndexByStartTime(scheduleWindowShifts, result.getMaintenanceEndTime());
        if (shiftIndex > 0) {
            ShiftFieldUtil.appendShiftAnalysis(result, shiftIndex,
                    resolveMaintenanceAnalysis(result, maintenanceWindowList, mouldChangeHours));
        }
    }

    /**
     * 解析最终结果的精度计划班次原因。
     *
     * @param result 最终排程结果
     * @param maintenanceWindowList 精度计划窗口
     * @param mouldChangeHours 现有正规换模时长
     * @return 真实切换重叠时返回组合原因（换活字块与正规换模文案不同），否则返回单独精度原因
     */
    public static String resolveMaintenanceAnalysis(
            LhScheduleResult result,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            int mouldChangeHours) {
        // 备注消费已提交的时间轴，不因历史计划存在就推断并行，也不修改生产或首检时刻。
        if (!isMouldChangeMaintenanceOverlap(result, maintenanceWindowList, mouldChangeHours)) {
            return PRECISION_PLAN_ANALYSIS;
        }
        // 换活字块结果同样置换模标志，须按真实切换动作区分文案，避免误写为换模。
        return YES_FLAG.equals(result.getIsTypeBlock())
                ? PRECISION_TYPE_BLOCK_ANALYSIS : PRECISION_MOULD_CHANGE_ANALYSIS;
    }

    /**
     * 判断最终结果的正规换模是否与精度计划完整占用区间重叠。
     *
     * @param result 最终排程结果
     * @param maintenanceWindowList 精度计划窗口
     * @param mouldChangeHours 现有正规换模时长
     * @return true-重叠；false-不重叠或不是换模结果
     */
    public static boolean isMouldChangeMaintenanceOverlap(
            LhScheduleResult result,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            int mouldChangeHours) {
        if (Objects.isNull(result) || !YES_FLAG.equals(result.getIsChangeMould())
                || Objects.isNull(result.getMouldChangeStartTime()) || mouldChangeHours <= 0
                || CollectionUtils.isEmpty(maintenanceWindowList)) {
            return false;
        }
        Date mouldChangeEndTime = LhScheduleTimeUtil.addHours(
                result.getMouldChangeStartTime(), mouldChangeHours);
        for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
            if (Objects.isNull(maintenanceWindow)
                    || Objects.isNull(maintenanceWindow.getMaintenanceStartTime())) {
                continue;
            }
            Date occupationEndTime = Objects.nonNull(maintenanceWindow.getProductionResumeTime())
                    ? maintenanceWindow.getProductionResumeTime()
                    : maintenanceWindow.getMaintenanceEndTime();
            if (Objects.nonNull(occupationEndTime)
                    && isWindowOverlap(maintenanceWindow.getMaintenanceStartTime(), occupationEndTime,
                    result.getMouldChangeStartTime(), mouldChangeEndTime)) {
                return true;
            }
        }
        return false;
    }

    private static void fillCleaningSummary(LhScheduleResult result,
                                            List<MachineCleaningWindowDTO> cleaningWindowList) {
        if (CollectionUtils.isEmpty(cleaningWindowList)) {
            return;
        }
        Date earliestStartTime = null;
        Date latestEndTime = null;
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (Objects.isNull(cleaningWindow)
                    || Objects.isNull(cleaningWindow.getCleanStartTime())
                    || Objects.isNull(cleaningWindow.getCleanEndTime())) {
                continue;
            }
            earliestStartTime = earlier(earliestStartTime, cleaningWindow.getCleanStartTime());
            latestEndTime = later(latestEndTime, cleaningWindow.getCleanEndTime());
        }
        result.setCleaningStartTime(earliestStartTime);
        result.setCleaningEndTime(latestEndTime);
    }

    private static void fillShutdownSummary(LhScheduleResult result,
                                            List<MdmDevicePlanShut> devicePlanShutList,
                                            Date productionStartTime,
                                            Date productionEndTime) {
        if (CollectionUtils.isEmpty(devicePlanShutList)) {
            return;
        }
        Date earliestStartTime = null;
        Date latestEndTime = null;
        for (MdmDevicePlanShut planShut : devicePlanShutList) {
            if (Objects.isNull(planShut)
                    || Objects.isNull(planShut.getBeginDate())
                    || Objects.isNull(planShut.getEndDate())
                    || !isWindowOverlap(planShut.getBeginDate(),
                    planShut.getEndDate(), productionStartTime, productionEndTime)) {
                continue;
            }
            earliestStartTime = earlier(earliestStartTime, planShut.getBeginDate());
            latestEndTime = later(latestEndTime, planShut.getEndDate());
        }
        result.setShutdownStartTime(earliestStartTime);
        result.setShutdownEndTime(latestEndTime);
    }

    /**
     * 追加喷砂清洗与精度/维修重叠原因。
     *
     * @param result 排程结果
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 精度保养窗口
     * @param devicePlanShutList 设备停机窗口
     * @param scheduleWindowShifts 当前排程窗口的标准班次
     */
    private static void appendSandBlastDowntimeAnalysis(LhScheduleResult result,
                                                        List<MachineCleaningWindowDTO> cleaningWindowList,
                                                        List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                        List<MdmDevicePlanShut> devicePlanShutList,
                                                        List<LhShiftConfigVO> scheduleWindowShifts) {
        if (Objects.isNull(result) || CollectionUtils.isEmpty(cleaningWindowList)) {
            return;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (!isSandBlastWindow(cleaningWindow)) {
                continue;
            }
            if (cleaningWindow.getSandBlastRepairPrecisionPlanId() != null) {
                // 三项组合只在最终首检承接班次展示一次，不再生成两两组合的拆分原因。
                continue;
            }
            // 喷砂与精度保养窗口实际相交时，产能扣减走并行取最大，原因写入最后一个重叠班次。
            appendSandBlastMaintenanceAnalysis(result, cleaningWindow, maintenanceWindowList, scheduleWindowShifts);
            // 喷砂与普通设备停机计划实际相交时，写入设备停机计划组合原因。
            appendSandBlastShutdownAnalysis(result, cleaningWindow, devicePlanShutList, scheduleWindowShifts);
        }
    }

    /**
     * 追加喷砂清洗与精度保养重叠原因。
     *
     * @param result 排程结果
     * @param cleaningWindow 喷砂清洗窗口
     * @param maintenanceWindowList 精度保养窗口
     */
    private static void appendSandBlastMaintenanceAnalysis(LhScheduleResult result,
                                                           MachineCleaningWindowDTO cleaningWindow,
                                                           List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                           List<LhShiftConfigVO> scheduleWindowShifts) {
        if (CollectionUtils.isEmpty(maintenanceWindowList)) {
            return;
        }
        for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
            if (Objects.isNull(maintenanceWindow)) {
                continue;
            }
            appendOverlapAnalysis(result, cleaningWindow.getCleanStartTime(),
                    MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow),
                    maintenanceWindow.getMaintenanceStartTime(), maintenanceWindow.getMaintenanceEndTime(),
                    SAND_BLAST_PRECISION_ANALYSIS, scheduleWindowShifts);
        }
    }

    /**
     * 追加喷砂清洗与设备停机计划重叠原因，盘点由其独立备注入口处理。
     *
     * @param result 排程结果
     * @param cleaningWindow 喷砂清洗窗口
     * @param devicePlanShutList 设备停机窗口
     * @param scheduleWindowShifts 当前排程窗口的标准班次
     */
    private static void appendSandBlastShutdownAnalysis(LhScheduleResult result,
                                                        MachineCleaningWindowDTO cleaningWindow,
                                                        List<MdmDevicePlanShut> devicePlanShutList,
                                                        List<LhShiftConfigVO> scheduleWindowShifts) {
        if (CollectionUtils.isEmpty(devicePlanShutList)) {
            return;
        }
        for (MdmDevicePlanShut planShut : devicePlanShutList) {
            if (Objects.isNull(planShut) || LhInventoryOverlapResolver.isInventory(planShut)) {
                continue;
            }
            appendOverlapAnalysis(result, cleaningWindow.getCleanStartTime(),
                    MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow),
                    planShut.getBeginDate(), planShut.getEndDate(), SAND_BLAST_SHUTDOWN_ANALYSIS,
                    scheduleWindowShifts);
        }
    }

    /**
     * 追加清洗与普通换模重叠原因。
     * <p>清洗 + 普通换模是特殊场景：只执行换模、耗时按换模口径计算；该方法只负责写入原因备注，
     * 不改变排程开始/结束时间，也不参与产能扣减。</p>
     *
     * @param result 排程结果
     * @param cleaningWindowList 清洗窗口
     * @param mouldChangeStartTime 换模开始时间
     * @param productionStartTime 换模完成后首个生产班次开始时间
     */
    public static void appendCleaningMouldChangeAnalysis(LhScheduleResult result,
                                                         List<MachineCleaningWindowDTO> cleaningWindowList,
                                                         Date mouldChangeStartTime,
                                                         Date mouldChangeCompleteTime,
                                                         List<LhShiftConfigVO> scheduleWindowShifts) {
        if (Objects.isNull(result) || CollectionUtils.isEmpty(cleaningWindowList)) {
            return;
        }
        int fallbackShiftIndex = resolveFirstPlannedShiftIndex(result);
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (cleaningWindow != null && cleaningWindow.isOffMachineCleaning()) {
                continue;
            }
            String analysis = resolveCleaningMouldChangeAnalysis(cleaningWindow);
            if (Objects.isNull(analysis)) {
                continue;
            }
            // 只有实际清洗窗口与换模窗口重叠时才写“清洗+换模”备注；
            // 实际清洗时间已由硫化排程重新安排，来源计划窗口不再作为重叠判定依据。
            // 换模窗口必须按真实换模总时长(8h)判断，不能用首个生产班次开始时间截断，否则首检落在换模班次时会漏判。
            appendOverlapAnalysis(result,
                    cleaningWindow.getCleanStartTime(),
                    MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow),
                    mouldChangeStartTime, mouldChangeCompleteTime, analysis, fallbackShiftIndex,
                    scheduleWindowShifts);
        }
    }

    /**
     * 追加单独清洗原因。
     *
     * <p>只有清洗没有与换模、精度保养、普通设备停机重叠时才写“干冰清洗/喷砂清洗”，
     * 避免与“清洗+换模”等组合原因重复。</p>
     *
     * @param result 排程结果
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 精度保养窗口
     * @param devicePlanShutList 普通设备停机窗口
     * @param mouldChangeStartTime 换模开始时间
     * @param productionStartTime 换模完成后首个生产班次开始时间
     */
    private static void appendStandaloneCleaningAnalysis(LhScheduleResult result,
                                                         List<MachineCleaningWindowDTO> cleaningWindowList,
                                                         List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                         List<MdmDevicePlanShut> devicePlanShutList,
                                                         Date mouldChangeStartTime,
                                                         Date productionStartTime,
                                                         List<LhShiftConfigVO> scheduleWindowShifts) {
        if (Objects.isNull(result) || CollectionUtils.isEmpty(cleaningWindowList)) {
            return;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            if (cleaningWindow != null && cleaningWindow.isOffMachineCleaning()) {
                continue;
            }
            String analysis = resolveStandaloneCleaningAnalysis(cleaningWindow);
            if (Objects.isNull(analysis) || isCleaningOverlapOtherDowntime(cleaningWindow,
                    maintenanceWindowList, devicePlanShutList, mouldChangeStartTime, productionStartTime)) {
                continue;
            }
            int inventoryShift = resolveSandBlastInventoryShift(cleaningWindow, devicePlanShutList,
                    scheduleWindowShifts);
            if (inventoryShift > 0) {
                // 单独的喷砂原因放在与盘点相交的班次，避免跨班清洗将它移到首检班。
                ShiftFieldUtil.appendShiftAnalysis(result, inventoryShift, analysis);
            } else {
                appendCleaningStartShiftAnalysis(result, cleaningWindow, analysis, scheduleWindowShifts);
            }
        }
    }

    /**
     * 计算喷砂本体与有效盘点相交的最后一个班次。
     *
     * @param cleaningWindow 已排清洗窗口
     * @param devicePlanShutList 已按当前机台筛选的停机计划
     * @param scheduleWindowShifts 当前排程窗口的标准班次
     * @return 最后一个重叠班次索引，无匹配时返回 -1
     */
    private static int resolveSandBlastInventoryShift(MachineCleaningWindowDTO cleaningWindow,
                                                      List<MdmDevicePlanShut> devicePlanShutList,
                                                      List<LhShiftConfigVO> scheduleWindowShifts) {
        if (!isSandBlastWindow(cleaningWindow) || CollectionUtils.isEmpty(devicePlanShutList)) {
            return -1;
        }
        Date cleaningStart = cleaningWindow.getCleanStartTime();
        Date cleaningEnd = cleaningWindow.getCleanEndTime();
        int lastShift = -1;
        for (MdmDevicePlanShut plan : devicePlanShutList) {
            if (LhInventoryOverlapResolver.isInventory(plan)
                    && isWindowOverlap(cleaningStart, cleaningEnd, plan.getBeginDate(), plan.getEndDate())) {
                lastShift = Math.max(lastShift, resolveLastOverlapShiftIndex(scheduleWindowShifts,
                        later(cleaningStart, plan.getBeginDate()), earlier(cleaningEnd, plan.getEndDate())));
            }
        }
        return lastShift;
    }

    /**
     * 判断清洗是否与需要组合备注的停机事项重叠，喷砂与盘点分别展示。
     *
     * @param cleaningWindow 清洗窗口
     * @param maintenanceWindowList 精度保养窗口
     * @param devicePlanShutList 普通设备停机窗口
     * @param mouldChangeStartTime 换模开始时间
     * @param productionStartTime 换模完成后首个生产班次开始时间
     * @return 存在需要组合展示的重叠时返回 true
     */
    private static boolean isCleaningOverlapOtherDowntime(MachineCleaningWindowDTO cleaningWindow,
                                                          List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                          List<MdmDevicePlanShut> devicePlanShutList,
                                                          Date mouldChangeStartTime,
                                                          Date productionStartTime) {
        if (MachineCleaningOverlapUtil.isSwitchOverlap(cleaningWindow, mouldChangeStartTime, productionStartTime)) {
            return true;
        }
        if (!CollectionUtils.isEmpty(maintenanceWindowList)) {
            for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
                if (Objects.nonNull(maintenanceWindow) && isWindowOverlap(cleaningWindow.getCleanStartTime(),
                        MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow),
                        maintenanceWindow.getMaintenanceStartTime(),
                        maintenanceWindow.getMaintenanceEndTime())) {
                    return true;
                }
            }
        }
        if (!CollectionUtils.isEmpty(devicePlanShutList)) {
            boolean sandBlast = isSandBlastWindow(cleaningWindow);
            for (MdmDevicePlanShut planShut : devicePlanShutList) {
                if (Objects.isNull(planShut) || (sandBlast && LhInventoryOverlapResolver.isInventory(planShut))) {
                    continue;
                }
                if (isWindowOverlap(cleaningWindow.getCleanStartTime(),
                        MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow),
                        planShut.getBeginDate(), planShut.getEndDate())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 将单独清洗原因写入实际开始清洗的班次。
     *
     * @param result 排程结果
     * @param cleaningWindow 清洗窗口
     * @param analysis 固定原因
     */
    private static void appendCleaningStartShiftAnalysis(LhScheduleResult result,
                                                         MachineCleaningWindowDTO cleaningWindow,
                                                         String analysis,
                                                         List<LhShiftConfigVO> scheduleWindowShifts) {
        // 单独清洗横跨多个班次时，备注应写入最后一个重叠班次（Spec：清洗重叠原因备注规则第2条）；
        // 未命中重叠班次时回退到按开始时间定位，避免边界场景漏写备注。
        int shiftIndex = resolveLastOverlapShiftIndex(scheduleWindowShifts,
                cleaningWindow.getCleanStartTime(),
                MachineCleaningOverlapUtil.resolveEffectiveCleanEndTime(cleaningWindow));
        if (shiftIndex <= 0) {
            shiftIndex = resolveShiftIndexByStartTime(scheduleWindowShifts, cleaningWindow.getCleanStartTime());
        }
        if (shiftIndex > 0) {
            ShiftFieldUtil.appendShiftAnalysis(result, shiftIndex, analysis);
        }
    }

    /**
     * 解析单独清洗固定原因。
     *
     * @param cleaningWindow 清洗窗口
     * @return 固定原因；非干冰/喷砂清洗返回 null
     */
    private static String resolveStandaloneCleaningAnalysis(MachineCleaningWindowDTO cleaningWindow) {
        if (isDryIceWindow(cleaningWindow)) {
            return DRY_ICE_ANALYSIS;
        }
        if (isSandBlastWindow(cleaningWindow)) {
            return SAND_BLAST_ANALYSIS;
        }
        return null;
    }

    /**
     * 解析清洗与普通换模重叠的固定原因。
     *
     * @param cleaningWindow 清洗窗口
     * @return 固定原因；非干冰/喷砂清洗返回 null
     */
    private static String resolveCleaningMouldChangeAnalysis(MachineCleaningWindowDTO cleaningWindow) {
        if (isDryIceWindow(cleaningWindow)) {
            return DRY_ICE_MOULD_CHANGE_ANALYSIS;
        }
        if (isSandBlastWindow(cleaningWindow)) {
            return SAND_BLAST_MOULD_CHANGE_ANALYSIS;
        }
        return null;
    }

    /**
     * 按两个窗口的真实交集追加班次原因。
     *
     * @param result 排程结果
     * @param leftStartTime 左窗口开始时间
     * @param leftEndTime 左窗口结束时间
     * @param rightStartTime 右窗口开始时间
     * @param rightEndTime 右窗口结束时间
     * @param analysis 固定原因
     */
    private static void appendOverlapAnalysis(LhScheduleResult result,
                                              Date leftStartTime,
                                              Date leftEndTime,
                                              Date rightStartTime,
                                              Date rightEndTime,
                                              String analysis,
                                              List<LhShiftConfigVO> scheduleWindowShifts) {
        appendOverlapAnalysis(result, leftStartTime, leftEndTime, rightStartTime, rightEndTime,
                analysis, -1, scheduleWindowShifts);
    }

    /**
     * 按两个窗口的真实交集追加班次原因，干冰组合采用结果已确认的动作名称，必要时回退到首个生产班次。
     *
     * @param result 排程结果
     * @param leftStartTime 左窗口开始时间
     * @param leftEndTime 左窗口结束时间
     * @param rightStartTime 右窗口开始时间
     * @param rightEndTime 右窗口结束时间
     * @param analysis 固定原因
     * @param fallbackShiftIndex 未命中重叠班次时的回退班次
     * @param scheduleWindowShifts 本次排程窗口班次
     */
    private static void appendOverlapAnalysis(LhScheduleResult result,
                                              Date leftStartTime,
                                              Date leftEndTime,
                                              Date rightStartTime,
                                              Date rightEndTime,
                                              String analysis,
                                              int fallbackShiftIndex,
                                              List<LhShiftConfigVO> scheduleWindowShifts) {
        if (!isWindowOverlap(leftStartTime, leftEndTime, rightStartTime, rightEndTime)) {
            return;
        }
        Date overlapStartTime = later(leftStartTime, rightStartTime);
        Date overlapEndTime = earlier(leftEndTime, rightEndTime);
        int shiftIndex = resolveLastOverlapShiftIndex(scheduleWindowShifts, overlapStartTime, overlapEndTime);
        if (shiftIndex <= 0) {
            shiftIndex = fallbackShiftIndex;
        }
        if (shiftIndex > 0) {
            if (DRY_ICE_MOULD_CHANGE_ANALYSIS.equals(analysis) && YES_FLAG.equals(result.getIsTypeBlock())) {
                // 历史新增先构建换模结果，正式确认换块后仅更正本班干冰组合项。
                ShiftFieldUtil.removeShiftAnalysis(result, shiftIndex, DRY_ICE_MOULD_CHANGE_ANALYSIS);
                analysis = DRY_ICE_TYPE_BLOCK_ANALYSIS;
            }
            ShiftFieldUtil.appendShiftAnalysis(result, shiftIndex, analysis);
        }
    }

    /**
     * 判断是否为有效喷砂清洗窗口。
     *
     * @param cleaningWindow 清洗窗口
     * @return true-喷砂清洗窗口
     */
    private static boolean isSandBlastWindow(MachineCleaningWindowDTO cleaningWindow) {
        return Objects.nonNull(cleaningWindow)
                && CleaningTypeEnum.SAND_BLAST.getCode().equals(cleaningWindow.getCleanType())
                && Objects.nonNull(cleaningWindow.getCleanStartTime())
                && Objects.nonNull(cleaningWindow.getCleanEndTime())
                && cleaningWindow.getCleanStartTime().before(cleaningWindow.getCleanEndTime());
    }

    /**
     * 判断是否为有效干冰清洗窗口。
     *
     * @param cleaningWindow 清洗窗口
     * @return true-干冰清洗窗口
     */
    private static boolean isDryIceWindow(MachineCleaningWindowDTO cleaningWindow) {
        return Objects.nonNull(cleaningWindow)
                && CleaningTypeEnum.DRY_ICE.getCode().equals(cleaningWindow.getCleanType())
                && Objects.nonNull(cleaningWindow.getCleanStartTime())
                && Objects.nonNull(cleaningWindow.getCleanEndTime())
                && cleaningWindow.getCleanStartTime().before(cleaningWindow.getCleanEndTime());
    }

    /**
     * 解析指定重叠区间对应的最后一个结果班次。
     *
     * @param result 排程结果
     * @param overlapStartTime 重叠开始时间
     * @param overlapEndTime 重叠结束时间
     * @return 最后一个重叠班次索引；未命中返回 -1
     */
    private static int resolveLastOverlapShiftIndex(List<LhShiftConfigVO> scheduleWindowShifts,
                                                    Date overlapStartTime,
                                                    Date overlapEndTime) {
        if (CollectionUtils.isEmpty(scheduleWindowShifts)) {
            return -1;
        }
        int lastShiftIndex = -1;
        for (LhShiftConfigVO shift : scheduleWindowShifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())) {
                continue;
            }
            if (isWindowOverlap(shift.getShiftStartDateTime(), shift.getShiftEndDateTime(),
                    overlapStartTime, overlapEndTime)) {
                lastShiftIndex = shift.getShiftIndex();
            }
        }
        return lastShiftIndex;
    }

    /**
     * 按时间点定位其落入的排程窗口标准班次索引。
     *
     * @param scheduleWindowShifts 排程窗口标准班次
     * @param time 待定位时间
     * @return 班次索引；未命中返回 -1
     */
    private static int resolveShiftIndexByStartTime(List<LhShiftConfigVO> scheduleWindowShifts, Date time) {
        if (CollectionUtils.isEmpty(scheduleWindowShifts) || Objects.isNull(time)) {
            return -1;
        }
        for (LhShiftConfigVO shift : scheduleWindowShifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())) {
                continue;
            }
            Date start = shift.getShiftStartDateTime();
            Date end = shift.getShiftEndDateTime();
            if (Objects.nonNull(start) && Objects.nonNull(end) && !time.before(start) && time.before(end)) {
                return shift.getShiftIndex();
            }
        }
        return -1;
    }

    private static Date resolveFirstPlannedShiftStartTime(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return null;
        }
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer shiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            if (Objects.nonNull(shiftPlanQty) && shiftPlanQty > 0 && Objects.nonNull(shiftStartTime)) {
                return shiftStartTime;
            }
        }
        return null;
    }

    /**
     * 解析结果中首个有计划量的班次索引。
     *
     * @param result 排程结果
     * @return 首个生产班次索引；未找到返回 -1
     */
    private static int resolveFirstPlannedShiftIndex(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return -1;
        }
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer shiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            if (Objects.nonNull(shiftPlanQty) && shiftPlanQty > 0 && Objects.nonNull(shiftStartTime)) {
                return shiftIndex;
            }
        }
        return -1;
    }

    private static boolean isWindowOverlap(Date windowStartTime,
                                           Date windowEndTime,
                                           Date productionStartTime,
                                           Date productionEndTime) {
        return Objects.nonNull(windowStartTime)
                && Objects.nonNull(windowEndTime)
                && Objects.nonNull(productionStartTime)
                && Objects.nonNull(productionEndTime)
                && windowEndTime.after(windowStartTime)
                && productionEndTime.after(productionStartTime)
                && windowStartTime.before(productionEndTime)
                && windowEndTime.after(productionStartTime);
    }

    private static Date earlier(Date left, Date right) {
        if (Objects.isNull(left)) {
            return right;
        }
        if (Objects.isNull(right)) {
            return left;
        }
        return left.before(right) ? left : right;
    }

    private static Date later(Date left, Date right) {
        if (Objects.isNull(left)) {
            return right;
        }
        if (Objects.isNull(right)) {
            return left;
        }
        return left.after(right) ? left : right;
    }
}
