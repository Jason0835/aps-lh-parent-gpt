package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateExecutionPlan;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastRecoveryService;
import org.apache.commons.lang3.StringUtils;

import java.util.Date;
import java.util.List;

/**
 * 喷砂原模恢复及历史指定接收共用的准备和首检时间来源。
 * 历史指定跨机正规换模按接收机完整准备时长计时，原机恢复沿用清洗窗口尾段。
 *
 * @author APS
 * @date 2026/11/16
 */
public final class SandBlastChangeoverSupport {

    /**
     * 小时换算毫秒数。
     */
    private static final long MILLIS_PER_HOUR = 60L * 60L * 1000L;

    /**
     * 禁止实例化无状态规则工具。
     */
    private SandBlastChangeoverSupport() {
    }

    /**
     * 按明确恢复来源和目标运行侧取得喷砂首检窗口，普通同料候选及备用模具置换不继承。
     * 来源索引直接按机台读取，配对侧复用现有同源原模校验，不扫描全量模具或排产结果。
     *
     * @param context 本批清洗来源及历史承接作用域
     * @param sku 当前物料状态与恢复来源
     * @param machineCode 本次目标运行侧
     * @return 对应运行侧的固定首检来源；未命中时为空
     */
    public static MachineCleaningWindowDTO resolveInspectionSource(LhScheduleContext context,
            SkuScheduleDTO sku, String machineCode) {
        if (context == null || sku == null) {
            return null;
        }
        if (!ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku)) {
            return HistoricalMouldCleaningTransferSupport.resolveReceiving(context, sku, machineCode);
        }
        List<MachineCleaningWindowDTO> events = context.resolveOnlySandBlastRequeueEvents(sku);
        if (events.isEmpty() || StringUtils.isNotBlank(events.get(0).getDeferredReplacementMouldCode())
                || !ContinuationSandBlastRecoveryService.allowsMachine(context, sku, machineCode)) {
            return null;
        }
        MachineCleaningWindowDTO source = context.getOnlySandBlastContinuationReleaseWindowMap().get(machineCode);
        return source != null && source.isOffMachineCleaning()
                && StringUtils.isBlank(source.getReplacementMouldCode())
                && StringUtils.isBlank(source.getDeferredReplacementMouldCode()) ? source : null;
    }

    /**
     * 读取历史指定或已登记降模联合交接的原机喷砂窗口，后续切换沿用其自身首检。
     *
     * @param context 当前候选所在批次
     * @param sku 承接物料及状态
     * @param machineCode 历史指定运行侧
     * @param scheduleType 本次实际交替对应的排产类型
     * @return 同侧同指令的喷砂首检来源，未保留时为空
     */
    public static MachineCleaningWindowDTO resolveRetainedTypeBlockWindow(LhScheduleContext context,
            SkuScheduleDTO sku, String machineCode, String scheduleType) {
        if (context == null || !ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(scheduleType)) {
            return null;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        MachineCleaningWindowDTO parallel = context.getCleaningPlanRuntimeState().reductionTypeBlockWindow(machine);
        if (parallel != null && sku != null && !StringUtils.equals(machine.getCurrentMaterialCode(), sku.getMaterialCode())) {
            return parallel;
        }
        MachineCleaningWindowDTO window = context.getCleaningPlanRuntimeState()
                .getRetainedTypeBlockSandBlasts().get(machineCode);
        if (window == null || !context.isPreviousAlternateAction(sku, machineCode)) {
            return null;
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
        return event != null && event.getPlan() == context.getActivePreviousAlternateEvent().getPlan() ? window : null;
    }

    /**
     * 识别已离机喷砂原模的历史指定正规换模接收任务。机台可准备时间另由实际释放边界决定。
     *
     * @param context 当前批次
     * @param sku 指定后物料
     * @param event 正在尝试的接收事件
     * @return 能证明完整旧模已经离机清洗的来源，否则为空
     */
    public static MachineCleaningWindowDTO resolveParallelReceiverSource(LhScheduleContext context,
            SkuScheduleDTO sku, PreviousAlternatePlanReleaseEvent event) {
        if (event.getActualActionPlan() == null
                || !MouldChangeTypeEnum.REGULAR.getCode().equals(event.getActualActionPlan().getChangeMouldType())
                || !context.isPreviousAlternateAction(sku, event.getMachineCode())) {
            return null;
        }
        MachineCleaningWindowDTO source = HistoricalMouldCleaningTransferSupport.resolveReceiving(
                context, sku, event.getMachineCode());
        if (source == null || source.getHistoricalSourceChangePlanId() == null || source.getSourcePlanId() == null) {
            return null;
        }
        // 同一物理机左右侧仅沿用原有真实收尾准入。
        if (event.getCompletedStrictEndingReleaseTime() == null
                && LhSingleControlMachineUtil.resolvePhysicalMachineCode(event.getMachineCode()).equals(
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(source.getLhCode()))) {
            return null;
        }
        // 固定首检本身已经覆盖整个换模时长时，现有清洗后接收时间轴即可覆盖两端约束。
        long inspectionMillis = source.getReadyTime().getTime() - source.getCleanEndTime().getTime();
        return LhScheduleTimeUtil.getMouldChangeTotalHours(context) * MILLIS_PER_HOUR > inspectionMillis
                ? source : null;
    }

    /**
     * 读取当前指定接收组合冻结的模具放行边界，仅在实际领取模具时使用。
     *
     * @param context 当前批次
     * @param sku 本次物料状态
     * @param machineCode 领取机台
     * @return 并行准备对应的历史决定，其余场景为空
     */
    public static PreviousAlternateExecutionPlan parallelReceiver(LhScheduleContext context,
            SkuScheduleDTO sku, String machineCode) {
        PreviousAlternatePlanReleaseEvent event = context.getActivePreviousAlternateEvent();
        PreviousAlternateExecutionPlan plan = event == null ? null : event.getExecutionPlan();
        return plan != null && plan.getParallelCleaningSourceId() != null && context.isPreviousAlternateAction(sku, machineCode)
                ? plan : null;
    }

    /**
     * 将模具校验时刻限制在整组释放之后，接收机本身仍可提前准备。
     *
     * @param context 当前批次
     * @param sku 接收物料
     * @param machineCode 目标机台
     * @param referenceTime 原资源校验时刻
     * @return 用于预演或正式领取整组模具的时刻
     */
    public static Date mouldReferenceTime(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode, Date referenceTime) {
        PreviousAlternateExecutionPlan plan = parallelReceiver(context, sku, machineCode);
        return plan != null && referenceTime != null && referenceTime.getTime() < plan.getResourceReadyTime()
                ? new Date(plan.getResourceReadyTime()) : referenceTime;
    }

    /**
     * 按机台释放和固定首检两端的限制反推最早准备起点。清洗后仍须留出完整首检时段。
     *
     * @param machineReady 接收机自身的合法准备起点
     * @param mouldReady 完整旧模实际放行时刻
     * @param source 对应离线喷砂窗口
     * @param hours 整次正规换模耗时
     * @return 保留到毫秒的最早准备时刻
     */
    public static Date receivingPreparationStart(Date machineReady, Date mouldReady,
            MachineCleaningWindowDTO source, int hours) {
        long inspectionMillis = source.getReadyTime().getTime() - source.getCleanEndTime().getTime();
        long earliestStart = mouldReady.getTime() + inspectionMillis - hours * MILLIS_PER_HOUR;
        return earliestStart > machineReady.getTime() ? new Date(earliestStart) : machineReady;
    }

    /**
     * 根据正式历史结果和首检时间确认提前准备的接收动作，供转移确认和交替输出共用。
     *
     * @param context 当前已提交资源
     * @param result 接收机正量结果
     * @param source 需要确认的喷砂来源
     * @return 接收来源一致且首检在整组模具释放后开始时返回真
     */
    public static boolean isCommittedReceiver(LhScheduleContext context, LhScheduleResult result,
            MachineCleaningWindowDTO source) {
        PreviousAlternatePlanReleaseEvent receiver = context.getPreviousAlternateReleaseEventMap()
                .get(result.getLhMachineCode());
        if (result.getDailyPlanQty() == null || result.getDailyPlanQty() <= 0
                || receiver == null || receiver.getExecutionPlan() == null || source.getSourcePlanId() == null
                || !source.getSourcePlanId().equals(receiver.getExecutionPlan().getParallelCleaningSourceId())
                || context.getPreviousAlternateResultPlanMap().get(result) != receiver.getPlan()) {
            return false;
        }
        FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
        return inspection != null && inspection.getInspectionQty() > 0 && inspection.getInspectionStartTime() != null
                && inspection.getInspectionStartTime().getTime() >= receiver.getExecutionPlan().getResourceReadyTime();
    }

    /**
     * 已冻结并行准备的接收机使用完整换模时长，其余原模恢复与历史接收承接清洗首检尾段。
     * 原机占用、换模时段和额度造成的真实延期仍由公共时间轴处理。
     *
     * @param context 排程上下文
     * @param sku 当前物料状态
     * @param machineCode 目标运行侧
     * @param ordinaryHours 普通换模总时长
     * @return 喷砂首检尾段小时数或普通换模时长
     */
    public static int resolvePreparationHours(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode, int ordinaryHours) {
        if (context != null && parallelReceiver(context, sku, machineCode) != null) {
            return ordinaryHours;
        }
        MachineCleaningWindowDTO source = resolveInspectionSource(context, sku, machineCode);
        return source == null ? ordinaryHours
                : Math.toIntExact((source.getReadyTime().getTime() - source.getCleanEndTime().getTime())
                        / MILLIS_PER_HOUR);
    }
}
