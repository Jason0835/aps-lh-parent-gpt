package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.engine.strategy.support.RepairPlanResult;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.PrecisionMaintenanceJudgeDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhPrecisionPlan;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.engine.strategy.support.ContinuationEndingAllocationSnapshot;
import com.zlt.aps.lh.engine.strategy.support.ContinuationMachineFinishPlan;
import com.zlt.aps.lh.engine.strategy.support.ContinuationSurplusCompletionSupport;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanArrangement;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanRuntimeState;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanTimeline;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.engine.strategy.impl.ContinuousProductionStrategy;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.FirstInspectionAllocationUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 轻量设备计划公共编排。集中处理输入、复评、物理归集、时间适配和安排状态。
 * SKU选择、班次排量、截量以及资源消费仍由原排产策略执行。
 */
@Component
@Slf4j
public class LhEquipmentPlanScheduleService {

    /** 唯一精度业务判定入口。 */
    @Resource
    private LhMaintenanceScheduleService maintenanceScheduleService = new LhMaintenanceScheduleService();
    /** 纯时间适配，不解释精度业务条件。 */
    @Resource
    private LhEquipmentPlanTimelineResolver timelineResolver = new LhEquipmentPlanTimelineResolver();
    /** 晚阶段只将受影响续作交回原策略恢复并重算，公共层不操作生产账本。 */
    @Resource
    @Lazy
    private ContinuousProductionStrategy continuousProductionStrategy;

    /**
     * 续作容量计算前建立长期在机强制精度停产窗口，扣账前再次调用时复用已接受安排。
     * 资格来自冻结的历史在机天数和精度到期日，不依赖续作准备结果或自然收尾。
     * @param context 已形成待提交续作结果的上下文
     * @return 是否发布了新的约束
     */
    public boolean prepareBeforeContinuousCommit(LhScheduleContext context) {
        return this.evaluateChangedInputs(context, true);
    }

    /**
     * 续作收口后复评真实收尾，先撤销普通余量或历史承接依据已经失效的自然精度安排。
     * 普通零判定不撤销其他有效安排，强制精度继续沿原规则执行。
     *
     * @param context 已提交当前生产事实的上下文
     * @return 是否改变约束，调用方须失效本轮候选、容量及时间缓存
     */
    public boolean reviewConfirmedEndings(LhScheduleContext context) {
        if (context.isTimedMachineOffLoadPreview() || context.isNewSpecProposalPreview()) {
            return false;
        }
        boolean changed = this.revokeInvalidNaturalArrangements(context);
        changed = this.restoreUnboundParallelInspections(context) || changed;
        changed = this.evaluateChangedInputs(context, false) || changed;
        if (changed && context.isContinuousDailyQuotaSynced() && this.hasUnreconciledForceConstraint(context)) {
            if (Objects.isNull(continuousProductionStrategy)) {
                throw new IllegalStateException("精度复评需要续作消费恢复服务，禁止直接改写已扣账结果");
            }
            continuousProductionStrategy.reconcileEquipmentPlanConstraints(context);
        }
        return changed;
    }

    /**
     * 正式接受已由专用策略核验的喷砂置换精度组合，复用原安排、窗口和每日额度生命周期。
     *
     * @param context 续作数量计算前的排程上下文
     * @param decision 置换当日的有效精度判定
     * @param replacementStart 已落实的模具交接开始时间
     * @param inspectionStart 两项准备完成后唯一首检可开始时间
     * @param inspectionEnd 唯一置换首检真实结束时间
     * @return 本次组合是否成为有效安排
     */
    public boolean acceptReplacementPrecision(LhScheduleContext context, PrecisionMaintenanceJudgeDTO decision,
            Date replacementStart, Date inspectionStart, Date inspectionEnd) {
        EquipmentPlanTimeline original = timelineResolver.resolvePrecision(context, decision,
                "喷砂置换:" + decision.getMachineCode() + ":" + inspectionStart.getTime());
        String conflict = timelineResolver.resolveAdditionalOverlapReason(context,
                original.withInspection(inspectionStart, inspectionEnd), replacementStart);
        if (StringUtils.isNotBlank(conflict)) {
            this.recordUnsupported(context, original.getPhysicalMachineCode(), conflict);
            return false;
        }
        // 唯一首检仍由置换容量窗口计量；公共精度只发布准备边界，不能再占用同一首检时间。
        EquipmentPlanTimeline timeline = original.withInspection(inspectionStart, inspectionStart);
        this.acceptTimeline(context, timeline);
        EquipmentPlanArrangement accepted = context.getEquipmentPlanRuntimeState().getArrangementMap()
                .get(timeline.getPrecisionPlanId());
        return Objects.nonNull(accepted) && accepted.isEffective()
                && Objects.equals(accepted.getTimeline().getInputVersion(), timeline.getInputVersion());
    }

    /**
     * 接受在机喷砂、05维修及精度的显式组合，首检由喷砂链路唯一计量。
     *
     * @param context 续作排量前的排程上下文
     * @param decision 已通过资格、日历及当日额度判断的精度
     * @param sources 完整物理机台的同源喷砂窗口
     * @param inspectionStart 各项准备实际完成的最晚时刻
     * @param inspectionEnd 按喷砂参数执行唯一首检后的恢复时刻
     * @return 完整组合通过门禁且已正式登记时返回true
     */
    public boolean acceptSandBlastRepairPrecision(LhScheduleContext context, PrecisionMaintenanceJudgeDTO decision,
            List<MachineCleaningWindowDTO> sources, Date inspectionStart, Date inspectionEnd) {
        if (!LhPrecisionDatePolicy.isPrecisionAllowedOnDate(context, decision.getPrecisionStartTime())) {
            return false;
        }
        EquipmentPlanTimeline original = timelineResolver.resolvePrecision(context, decision,
                "喷砂维修精度:" + decision.getMachineCode() + ":" + inspectionStart.getTime());
        if (this.hasEffectiveArrangement(context, original.getPhysicalMachineCode())) {
            return false;
        }
        EquipmentPlanTimeline complete = original.withInspection(inspectionStart, inspectionEnd);
        String conflict = LhSandBlastRepairPrecisionOverlapPolicy.resolveConflict(context, complete, sources);
        boolean inWindow = context.getScheduleWindowShifts().stream().anyMatch(shift ->
                shift.getShiftStartDateTime().before(inspectionEnd)
                        && shift.getShiftEndDateTime().after(original.getMaintenanceStartTime()));
        if (StringUtils.isNotBlank(conflict) || !inWindow) {
            this.recordUnsupported(context, original.getPhysicalMachineCode(),
                    StringUtils.isNotBlank(conflict) ? conflict : "三项组合不在本轮排程窗口内");
            return false;
        }
        // 精度仅发布准备边界，首检恢复由喷砂窗口发布，避免相同时间被重复扣减或领取首检。
        this.registerAcceptedTimeline(context, original.withInspection(inspectionStart, inspectionStart));
        return true;
    }

    /**
     * 判断本次精度首检是否已经由清洗主链统一计量。
     *
     * @param context 当前设备计划运行态
     * @param planId 有效精度计划主键
     * @return 置换或在机喷砂组合已拥有唯一首检时返回true
     */
    private boolean isCleaningInspectionManaged(LhScheduleContext context, Long planId) {
        EquipmentPlanRuntimeState state = context.getEquipmentPlanRuntimeState();
        return state.getReplacementPrecisionPlanMap().containsValue(planId)
                || state.getSandBlastRepairPrecisionPlanMap().containsValue(planId);
    }

    /**
     * 原机原模无切换恢复时，允许明确的SKU承接已冻结的精度首检。
     * 只返回未被实际结果消费的时间计划；普通换模/换活字块不得据此合并首检。
     * 喷砂置换及在机维修组合的首检均由清洗容量窗口唯一承接，本入口不再分配。
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param readyTime 原模恢复的就绪时刻
     * @return 待按参数分配数量和时长的准备计划，无待分配首检时为空
     */
    public EquipmentPlanTimeline resolveUnallocatedPrecisionInspection(LhScheduleContext context,
            MachineScheduleDTO machine, Date readyTime) {
        if (Objects.isNull(machine) || Objects.isNull(readyTime)) {
            return null;
        }
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode());
        return context.getEquipmentPlanRuntimeState().getArrangementMap().values().stream()
                .filter(EquipmentPlanArrangement::isEffective).map(EquipmentPlanArrangement::getTimeline)
                .filter(timeline -> !this.isCleaningInspectionManaged(context, timeline.getPrecisionPlanId()))
                .filter(timeline -> StringUtils.equals(physical, timeline.getPhysicalMachineCode()))
                .filter(timeline -> !readyTime.before(timeline.getProductionResumeTime()))
                .filter(timeline -> context.getScheduleResultList().stream()
                        .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0).noneMatch(result ->
                        Objects.nonNull(context.getFirstInspectionResultPlanMap().get(result))
                                && Objects.equals(timeline.getPrecisionPlanId(), context.getFirstInspectionResultPlanMap()
                                        .get(result).getEquipmentPlanId())))
                .findFirst().orElse(null);
    }

    /**
     * 原策略完成结果、首检和数量账本提交后，发布已冻结的公共首检时间，不重新排量或消费额度。
     * 候选预演不调用本方法；安排和实际窗口均由既有快照深拷贝恢复。
     * @param context 已提交结果的上下文
     * @param result 本次正式结果（L/R使用同一首检计划，只发布一次物理约束）
     */
    public void commitPrecisionInspection(LhScheduleContext context, LhScheduleResult result) {
        FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
        if (Objects.isNull(inspection) || Objects.isNull(inspection.getEquipmentPlanId())) {
            return;
        }
        EquipmentPlanArrangement arrangement = context.getEquipmentPlanRuntimeState().getArrangementMap()
                .get(inspection.getEquipmentPlanId());
        if (Objects.isNull(arrangement) || !arrangement.isEffective() || !inspection.isValid()
                || !context.getScheduleResultList().contains(result) || ShiftFieldUtil.resolveScheduledQty(result) <= 0
                || !StringUtils.equals(arrangement.getTimeline().getPhysicalMachineCode(),
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))) {
            throw new IllegalStateException("精度计件首检缺少同一物理机台的有效安排或数量时间计划");
        }
        EquipmentPlanTimeline combined = arrangement.getTimeline().withInspection(
                inspection.getInspectionStartTime(), inspection.getInspectionEndTime());
        this.replaceInspectionTimeline(context, arrangement, combined, "切换与精度并行，首检按当班参数条数占用实际生产时间");
        if ("1".equals(result.getIsChangeMould()) || "1".equals(result.getIsTypeBlock())) {
            Date changeEnd = LhScheduleTimeUtil.addHours(result.getMouldChangeStartTime(), "1".equals(result.getIsTypeBlock())
                    ? LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context) : LhScheduleTimeUtil.getMouldChangeTotalHours(context));
            PriorityTraceLogHelper.appendProcessLog(context, "精度与切换并行时间轴",
                    "批次=" + context.getBatchNo() + "，工厂=" + context.getFactoryCode()
                            + "，物料=" + result.getMaterialCode() + "，产品状态=" + result.getProductStatus()
                            + "，物理机台=" + combined.getPhysicalMachineCode() + "，计划主键=" + combined.getPrecisionPlanId()
                            + "，动作=" + ("1".equals(result.getIsTypeBlock()) ? "换活字块" : "换模")
                            + "，切换开始=" + LhScheduleTimeUtil.formatDateTime(result.getMouldChangeStartTime())
                            + "，切换结束=" + LhScheduleTimeUtil.formatDateTime(changeEnd)
                            + "，保养开始=" + LhScheduleTimeUtil.formatDateTime(combined.getMaintenanceStartTime())
                            + "，保养结束=" + LhScheduleTimeUtil.formatDateTime(combined.getMaintenanceEndTime())
                            + "，上胶囊及预热完成=" + LhScheduleTimeUtil.formatDateTime(combined.getMaintenanceReadyTime())
                            + "，公共首检开始=" + LhScheduleTimeUtil.formatDateTime(combined.getInspectionStartTime())
                            + "，公共首检量=" + inspection.getInspectionQty()
                            + "，恢复生产=" + LhScheduleTimeUtil.formatDateTime(combined.getProductionResumeTime()));
        }
    }

    /** 只替换首检约束；精度每日额度、原始判定和维护主键不重复登记。 */
    private void replaceInspectionTimeline(LhScheduleContext context, EquipmentPlanArrangement arrangement,
            EquipmentPlanTimeline timeline, String reason) {
        EquipmentPlanTimeline previous = arrangement.getTimeline();
        if (Objects.equals(previous.getInspectionStartTime(), timeline.getInspectionStartTime())
                && Objects.equals(previous.getProductionResumeTime(), timeline.getProductionResumeTime())) {
            return;
        }
        for (MachineScheduleDTO side : this.physicalMachines(context, timeline.getPhysicalMachineCode())) {
            side.getMaintenanceWindowList().replaceAll(window -> Objects.nonNull(window) && window.isEquipmentPlanManaged()
                    && Objects.equals(window.getPrecisionPlanId(), timeline.getPrecisionPlanId())
                    ? timeline.toMaintenanceWindow(side.getMachineCode(), context.getParamIntValue(
                            LhScheduleParamConstant.PRECISION_PLAN_FIXED_QTY, LhScheduleConstant.PRECISION_PLAN_FIXED_QTY)) : window);
        }
        context.getEquipmentPlanRuntimeState().getArrangementMap().put(timeline.getPrecisionPlanId(),
                arrangement.withTimeline(timeline, reason));
        context.getEquipmentPlanRuntimeState().constraintsChanged();
    }

    /**
     * 后置撤销了全部承接结果时，恢复独立精度首检；独立精度本身继续有效。
     * 仅扫描本批有效安排与已提交结果，不重排整批，也不恢复已由策略回退的生产账本。
     *
     * @param context 当前上下文
     * @return 是否恢复了组合约束
     */
    private boolean restoreUnboundParallelInspections(LhScheduleContext context) {
        long version = context.getEquipmentPlanRuntimeState().getConstraintVersion();
        for (EquipmentPlanArrangement arrangement : new ArrayList<>(
                context.getEquipmentPlanRuntimeState().getArrangementMap().values())) {
            EquipmentPlanTimeline timeline = arrangement.getTimeline();
            if (!arrangement.isEffective() || Objects.equals(timeline.getProductionResumeTime(), timeline.getMaintenanceReadyTime())) {
                continue;
            }
            boolean bound = context.getScheduleResultList().stream()
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .map(result -> context.getFirstInspectionResultPlanMap().get(result)).filter(Objects::nonNull)
                    .anyMatch(plan -> Objects.equals(timeline.getPrecisionPlanId(), plan.getEquipmentPlanId()));
            if (!bound && !this.isCleaningInspectionManaged(context, timeline.getPrecisionPlanId())) {
                Date inspectionStart = timeline.getMaintenanceReadyTime();
                this.replaceInspectionTimeline(context, arrangement, timeline.withInspection(inspectionStart, inspectionStart),
                        "切换承接结果已撤销，恢复精度准备边界，首检待明确SKU后按参数分配");
                PriorityTraceLogHelper.appendProcessLog(context, "精度并行安排恢复",
                        "批次=" + context.getBatchNo() + "，工厂=" + context.getFactoryCode()
                            + "，物理机台=" + timeline.getPhysicalMachineCode()
                                + "，计划主键=" + timeline.getPrecisionPlanId() + "，原因=有效承接结果已撤销"
                                + "，首检准备完成=" + LhScheduleTimeUtil.formatDateTime(inspectionStart));
            }
        }
        return version != context.getEquipmentPlanRuntimeState().getConstraintVersion();
    }

    /** @param context 已扣账上下文 @return 是否仍有续作生产穿过新强制截止 */
    private boolean hasUnreconciledForceConstraint(LhScheduleContext context) {
        return context.getScheduleResultList().stream().filter(result -> "01".equals(result.getScheduleType())
                        && !"1".equals(result.getIsTypeBlock()) && !"1".equals(result.getIsChangeMould()))
                .anyMatch(result -> {
                    MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
                    Date cutoff = maintenanceScheduleService.resolveForceDownCutoffTime(machine);
                    Date end = ShiftFieldUtil.getShiftEndTime(result, ShiftFieldUtil.resolveLastPlannedShiftIndex(result));
                    Date start = ShiftFieldUtil.getShiftStartTime(result, ShiftFieldUtil.resolveFirstPlannedShiftIndex(result));
                    return Objects.nonNull(cutoff) && Objects.nonNull(start)
                            && (start.before(cutoff) || context.getContinuousProductionConsumptionMap().containsKey(result))
                            && Objects.nonNull(end) && end.after(cutoff);
                });
    }

    /**
     * 同一稳定输入只判断一次；已接受安排通过独立生命周期管理，不参加重复判定。
     * @param context 排程上下文
     * @param beforeCommit 是否为最终续作扣账前
     * @return 约束是否变化
     */
    private boolean evaluateChangedInputs(LhScheduleContext context, boolean beforeCommit) {
        if (Objects.isNull(context) || context.getMaintenancePlanMap().isEmpty()) {
            return false;
        }
        EquipmentPlanRuntimeState state = context.getEquipmentPlanRuntimeState();
        long startedNanos = System.nanoTime();
        long previousVersion = state.getConstraintVersion();
        Map<String, Date> predictions = new LinkedHashMap<>();
        Map<String, Date> confirmed = new LinkedHashMap<>();
        Map<String, String> versions = new LinkedHashMap<>();
        String quotaVersion = this.quotaFingerprint(context);
        List<MachineScheduleDTO> machines = context.getMachineScheduleMap().values().stream()
                .filter(Objects::nonNull).filter(machine -> StringUtils.isNotBlank(machine.getMachineCode()))
                .filter(machine -> Objects.nonNull(maintenanceScheduleService.resolveMaintenancePlan(context, machine.getMachineCode())))
                .sorted(Comparator.comparing(MachineScheduleDTO::getMachineCode)).collect(Collectors.toList());
        Set<String> changedPhysicalMachines = new LinkedHashSet<>();
        for (MachineScheduleDTO machine : machines) {
            String physicalMachine = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode());
            // 额度变化不重开已失去的普通机会，提前跳过收尾事实及占用指纹的扫描。
            if (state.isOrdinaryOpportunityClosed(physicalMachine)
                    || this.hasEffectiveArrangement(context, physicalMachine)
                    || (beforeCommit && !maintenanceScheduleService.shouldCheckLongOnlineMaintenance(context, machine))) {
                continue;
            }
            Date prediction = beforeCommit ? this.resolvePreparedPhysicalEnding(context, machine) : null;
            Date ending = beforeCommit ? this.resolveInitiallyIdleEnding(context, machine)
                    : this.resolveConfirmedPhysicalEnding(context, machine);
            String version = this.inputFingerprint(context, machine, prediction, ending, beforeCommit, quotaVersion);
            predictions.put(machine.getMachineCode(), prediction);
            confirmed.put(machine.getMachineCode(), ending);
            versions.put(machine.getMachineCode(), version);
            // 指纹按运行态机台保存，判定结果按物理归集，避免L/R的0覆盖有效一侧。
            if (!Objects.equals(state.getInputVersionMap().get(machine.getMachineCode()), version)) {
                changedPhysicalMachines.add(physicalMachine);
                LhMouldChangePlan handoff = this.historicalPreparationPlan(context, machine.getMachineCode());
                if (!beforeCommit && ending == null && handoff != null) {
                    log.info("普通精度等待历史后料合规收尾, 工厂={}, 批次={}, 机台={}, 历史计划={}, 后料={}/{}",
                            context.getFactoryCode(), context.getBatchNo(), machine.getMachineCode(), handoff.getId(),
                            handoff.getAfterMaterialCode(), handoff.getProductStatus());
                }
            }
        }
        // 任一侧事实变化时整台复评，仍由唯一判定入口按精度优先级选择有效计划主键。
        List<MachineScheduleDTO> changedMachines = machines.stream()
                .filter(machine -> versions.containsKey(machine.getMachineCode()))
                .filter(machine -> changedPhysicalMachines.contains(
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode())))
                .collect(Collectors.toList());
        if (changedMachines.isEmpty()) {
            return false;
        }
        changedMachines.forEach(machine -> state.getInputVersionMap().put(machine.getMachineCode(), versions.get(machine.getMachineCode())));
        Map<String, PrecisionMaintenanceJudgeDTO> physicalDecisions = this.resolveSupportedDecisions(
                context, changedMachines, predictions, confirmed, versions);
        for (Map.Entry<String, PrecisionMaintenanceJudgeDTO> entry : physicalDecisions.entrySet()) {
            PrecisionMaintenanceJudgeDTO decision = entry.getValue();
            state.getDecisionMap().put(entry.getKey(), EquipmentPlanRuntimeState.copyDecision(decision));
            if (decision.getDurationHours() <= 0) {
                if (decision.isOrdinaryOpportunityClosed()) {
                    state.getPendingPhysicalMachines().remove(entry.getKey());
                } else {
                    state.getPendingPhysicalMachines().add(entry.getKey());
                }
                state.getCandidateTimelineMap().remove(entry.getKey());
                continue;
            }
            if (Objects.isNull(decision.getPrecisionPlanId())) {
                this.recordUnsupported(context, entry.getKey(), "有效精度判定未返回计划主键，不能登记安排");
                continue;
            }
            EquipmentPlanTimeline timeline = timelineResolver.resolvePrecisionWithRepair(context, decision,
                    versions.get(decision.getMachineCode()));
            state.getCandidateTimelineMap().put(entry.getKey(), timeline);
            state.getPendingPhysicalMachines().add(entry.getKey());
            this.acceptTimeline(context, timeline);
        }
        log.info("设备计划受控复评完成，批次={}，工厂={}，阶段={}，物理机台数={}，新增约束数={}，耗时毫秒={}",
                context.getBatchNo(), context.getFactoryCode(), beforeCommit ? "续作扣账前" : "确认收尾后",
                changedPhysicalMachines.size(), state.getConstraintVersion() - previousVersion,
                (System.nanoTime() - startedNanos) / 1000000L);
        return previousVersion != state.getConstraintVersion();
    }

    /**
     * 未覆盖组合不能继续占用纯判定的批内预留。每轮剔除至少一台拒绝机台后重新判断其余机台，
     * 包括因先前临时额度而返回0的长期预测；只重评设备计划，不重跑续作或改生产账本。
     * @param context 上下文
     * @param machines 本次输入变化的物理组
     * @param predictions 准备预测
     * @param confirmed 确认事实
     * @param versions 稳定输入版本
     * @return 没有被未接受预留阻挡的最终判定
     */
    private Map<String, PrecisionMaintenanceJudgeDTO> resolveSupportedDecisions(LhScheduleContext context,
            List<MachineScheduleDTO> machines, Map<String, Date> predictions,
            Map<String, Date> confirmed, Map<String, String> versions) {
        List<MachineScheduleDTO> remaining = new ArrayList<>(machines);
        EquipmentPlanRuntimeState state = context.getEquipmentPlanRuntimeState();
        while (!remaining.isEmpty()) {
            Map<String, PrecisionMaintenanceJudgeDTO> physicalDecisions = new LinkedHashMap<>();
            for (PrecisionMaintenanceJudgeDTO decision : maintenanceScheduleService.resolvePrecisionMaintenanceList(
                    context, remaining, predictions, confirmed)) {
                String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(decision.getMachineCode());
                PrecisionMaintenanceJudgeDTO previous = physicalDecisions.get(physical);
                // L/R 中仅一侧代表实际判定；占位零结果不能覆盖该侧的终止结论。
                if (previous == null || decision.getDurationHours() > 0 || decision.isOrdinaryOpportunityClosed()) {
                    physicalDecisions.put(physical, decision);
                }
            }
            Set<String> rejected = new LinkedHashSet<>();
            for (Map.Entry<String, PrecisionMaintenanceJudgeDTO> entry : physicalDecisions.entrySet()) {
                PrecisionMaintenanceJudgeDTO decision = entry.getValue();
                if (decision.getDurationHours() <= 0) {
                    continue;
                }
                String reason = "有效精度判定未返回计划主键，不能登记安排";
                if (Objects.nonNull(decision.getPrecisionPlanId())) {
                    EquipmentPlanTimeline timeline = timelineResolver.resolvePrecisionWithRepair(context, decision,
                            versions.get(decision.getMachineCode()));
                    state.getCandidateTimelineMap().put(entry.getKey(), timeline);
                    reason = this.resolveAcceptanceRejectReason(context, timeline);
                }
                if (StringUtils.isNotBlank(reason)) {
                    rejected.add(entry.getKey());
                    decision.setOrdinaryOpportunityClosed(!decision.isForceDown());
                    state.getDecisionMap().put(entry.getKey(), EquipmentPlanRuntimeState.copyDecision(decision));
                    if (decision.isOrdinaryOpportunityClosed()) {
                        state.getPendingPhysicalMachines().remove(entry.getKey());
                        state.getCandidateTimelineMap().remove(entry.getKey());
                    } else {
                        state.getPendingPhysicalMachines().add(entry.getKey());
                    }
                    this.recordUnsupported(context, entry.getKey(), reason);
                }
            }
            if (rejected.isEmpty()) {
                return physicalDecisions;
            }
            remaining.removeIf(machine -> rejected.contains(LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode())));
        }
        return java.util.Collections.emptyMap();
    }

    /** @param context 上下文 @param timeline 候选时间计划 @return 正式接受门禁的拒绝原因 */
    private String resolveAcceptanceRejectReason(LhScheduleContext context, EquipmentPlanTimeline timeline) {
        if (!LhPrecisionDatePolicy.isPrecisionAllowedOnDate(context, timeline.getMaintenanceStartTime())) {
            return "计划性维修日期不允许精度";
        }
        String conflict = this.resolveUnsupportedCombination(context, timeline);
        if (StringUtils.isNotBlank(conflict)) {
            return conflict;
        }
        boolean inWindow = context.getScheduleWindowShifts().stream().anyMatch(shift ->
                this.overlaps(timeline.getMaintenanceStartTime(), timeline.getMaintenanceEndTime(),
                        shift.getShiftStartDateTime(), shift.getShiftEndDateTime()));
        return inWindow ? null : "精度候选不在本次班次覆盖范围，不登记安排或回填";
    }

    /**
     * 抽取物理机台全部在机侧准备结果的最晚自然收尾；缺少任一侧证明即返回未知。
     * @param context 续作准备上下文
     * @param machine 任一运行态侧
     * @return 预测事实，仅供长期在机等待复评
     */
    private Date resolvePreparedPhysicalEnding(LhScheduleContext context, MachineScheduleDTO machine) {
        Date latestEnding = context.getScheduleDate();
        for (MachineScheduleDTO side : this.physicalMachines(context, machine.getMachineCode())) {
            List<LhScheduleResult> results = context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(side.getMachineCode(), result.getLhMachineCode()))
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0).collect(Collectors.toList());
            if (results.isEmpty()) {
                if (StringUtils.isBlank(side.getCurrentMaterialCode())) {
                    continue;
                }
                if (!context.getReleasedContinuousMachineCodeSet().contains(side.getMachineCode())) {
                    return null;
                }
                latestEnding = this.later(latestEnding, side.getEstimatedEndTime());
                continue;
            }
            LhScheduleResult last = results.stream().max(Comparator.comparing(
                    LhScheduleResult::getSpecEndTime, Comparator.nullsFirst(Date::compareTo))).orElse(null);
            if (ContinuationSurplusCompletionSupport.isUnfinishedContinuation(context, last)) {
                return null;
            }
            ContinuationEndingAllocationSnapshot snapshot = context.getContinuationSurplusEndingSnapshotMap().get(last);
            boolean completedSnapshot = Objects.nonNull(snapshot)
                    && Objects.nonNull(snapshot.getProductionEndTime())
                    && Objects.equals(snapshot.getProductionEndTime(), ShiftFieldUtil.getShiftEndTime(last,
                            ShiftFieldUtil.resolveLastPlannedShiftIndex(last)))
                    && Objects.nonNull(snapshot.getShiftQuantities())
                    && snapshot.getShiftQuantities().length == LhScheduleConstant.MAX_SHIFT_SLOT_COUNT
                    && IntStream.rangeClosed(1, snapshot.getShiftQuantities().length).allMatch(index ->
                            snapshot.getShiftQuantities()[index - 1] == (Objects.isNull(ShiftFieldUtil.getShiftPlanQty(last, index))
                                    ? 0 : ShiftFieldUtil.getShiftPlanQty(last, index)))
                    && snapshot.getFinishState() == ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED;
            if (!completedSnapshot && (!"1".equals(last.getIsEnd()) || Objects.isNull(last.getSpecEndTime()))) {
                return null;
            }
            latestEnding = this.later(latestEnding, completedSnapshot ? snapshot.getProductionEndTime() : last.getSpecEndTime());
        }
        return latestEnding;
    }

    /** @param context 排程上下文 @param machine 任一侧 @return 全部侧确实空闲时的已知起点 */
    private Date resolveInitiallyIdleEnding(LhScheduleContext context, MachineScheduleDTO machine) {
        boolean idle = this.physicalMachines(context, machine.getMachineCode()).stream()
                .allMatch(side -> StringUtils.isBlank(side.getCurrentMaterialCode())
                        && context.getScheduleResultList().stream().noneMatch(result ->
                                StringUtils.equals(side.getMachineCode(), result.getLhMachineCode())));
        return idle ? context.getScheduleDate() : null;
    }

    /**
     * 只有有效释放事件、确认收尾快照或最终正量收尾结果才能提供确认事实。
     * 运行态ending和初始化estimatedEndTime本身不能证明在机SKU已经收尾。
     * 已重新开产的物料必须先核对自己的最终结果，历史续作释放标记不得越过该门禁。
     *
     * @param context 当前已提交上下文
     * @param machine 任一物理侧
     * @return 全部活跃侧均被证明后的最晚释放时间
     */
    private Date resolveConfirmedPhysicalEnding(LhScheduleContext context, MachineScheduleDTO machine) {
        List<MachineScheduleDTO> sides = this.physicalMachines(context, machine.getMachineCode());
        for (MachineScheduleDTO side : sides) {
            if (ContinuationSurplusCompletionSupport.hasUnfinishedContinuation(context, side)) {
                return null;
            }
            if (StringUtils.isBlank(side.getCurrentMaterialCode())) {
                continue;
            }
            List<LhScheduleResult> currentResults = context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(side.getMachineCode(), result.getLhMachineCode()))
                    .filter(result -> StringUtils.equals(side.getCurrentMaterialCode(), result.getMaterialCode()))
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .collect(Collectors.toList());
            if (currentResults.isEmpty()) {
                if (context.getReleasedContinuousMachineCodeSet().contains(side.getMachineCode())) {
                    continue;
                }
                return null;
            }
            // 同一物料再次上机时，任一在产结果未完成都不能借旧结果的收尾触发精度。
            if (Objects.isNull(side.getEstimatedEndTime())
                    || currentResults.stream().anyMatch(result -> !"1".equals(result.getIsEnd())
                            || Objects.isNull(result.getSpecEndTime())
                            || result.getSpecEndTime().after(side.getEstimatedEndTime()))) {
                return null;
            }
        }
        Date knownEnding = maintenanceScheduleService.resolvePhysicalKnownEndingTime(context, machine);
        if (knownEnding == null) {
            return null;
        }
        return this.resolveHistoricalPreparationEnding(context, this.historicalPreparationPlans(context, sides,
                maintenanceScheduleService.resolveMaintenancePlan(context, machine.getMachineCode()).getId()),
                knownEnding);
    }

    /**
     * 取得本侧仍须核实后料生产的历史计划。
     *
     * @param context 本批历史交替事件
     * @param machineCode 运行侧编码
     * @return 后料待准备事件的来源计划，其他生产身份返回空
     */
    private LhMouldChangePlan historicalPreparationPlan(LhScheduleContext context, String machineCode) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
        return event != null && event.resolveProductionRole()
                == PreviousAlternatePlanReleaseEvent.ProductionRole.AFTER_MATERIAL_PREPARATION
                ? event.getPlan() : null;
    }

    /**
     * 取物理机台上必须完成历史后料的运行侧及其正式计划。
     *
     * @param context 当前有效历史交替事件
     * @param sides 同一物理机台上的各运行侧
     * @param precisionPlanId 本轮候选年度精度计划主键
     * @return 需确认指定生产结果的来源表
     */
    private Map<String, LhMouldChangePlan> historicalPreparationPlans(LhScheduleContext context,
            List<MachineScheduleDTO> sides, Long precisionPlanId) {
        // 已接受过的来源可越过局部交替作用域，防止撤销后立即使用同一旧释放时间重新挂窗。
        EquipmentPlanArrangement prior = context.getEquipmentPlanRuntimeState().getArrangementMap().get(precisionPlanId);
        Map<String, LhMouldChangePlan> plans = prior == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(prior.getHistoricalPlans());
        for (MachineScheduleDTO side : sides) {
            LhMouldChangePlan plan = this.historicalPreparationPlan(context, side.getMachineCode());
            if (plan != null) {
                plans.put(side.getMachineCode(), plan);
            }
        }
        return plans;
    }

    /**
     * 按指定来源核实后料的实际收尾。待准备、跨日尚有余量或任一运行侧缺少正量收尾结果时继续等待。
     *
     * @param context 含正式结果、历史来源及生产余额的上下文
     * @param plans 各侧已冻结的指定后料来源
     * @param knownEnding 已知的其他生产或释放边界
     * @return 整机最晚真实收尾时刻，后料事实不足时返回空，由普通精度判定统一校验时刻
     */
    private Date resolveHistoricalPreparationEnding(LhScheduleContext context, Map<String, LhMouldChangePlan> plans,
            Date knownEnding) {
        Date latest = knownEnding;
        for (Map.Entry<String, LhMouldChangePlan> entry : plans.entrySet()) {
            LhMouldChangePlan plan = entry.getValue();
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    plan.getAfterMaterialCode(), plan.getProductStatus());
            if (!Integer.valueOf(0).equals(context.getSkuProductionRemainingQtyMap().get(skuKey))) {
                return null;
            }
            // 预演恢复、同料旧行和其他机台上的承接均不能证明本侧指定生产段已经结束。
            boolean hasProduction = false;
            for (LhScheduleResult row : context.getScheduleResultList()) {
                if (!entry.getKey().equals(row.getLhMachineCode())
                        || context.getPreviousAlternateResultPlanMap().get(row) != plan
                        || !context.matchesPreviousAlternateAfterMaterial(plan, row.getMaterialCode(), row.getProductStatus())) {
                    continue;
                }
                int lastShift = ShiftFieldUtil.resolveLastPlannedShiftIndex(row);
                if (lastShift <= 0) {
                    continue;
                }
                hasProduction = true;
                Date productionEnd = ShiftFieldUtil.getShiftEndTime(row, lastShift);
                if (!"1".equals(row.getIsEnd()) || productionEnd == null || row.getSpecEndTime() == null) {
                    return null;
                }
                latest = this.later(latest, this.later(productionEnd, row.getSpecEndTime()));
            }
            if (!hasProduction) {
                return null;
            }
        }
        return latest;
    }

    /**
     * 正式接受精度及维修并行准备时间计划，同时发布L/R实际窗口与物理额度。
     *
     * @param context 排程上下文
     * @param timeline 已适配的候选时间计划
     */
    private void acceptTimeline(LhScheduleContext context, EquipmentPlanTimeline timeline) {
        if (this.hasEffectiveArrangement(context, timeline.getPhysicalMachineCode())) {
            return;
        }
        String conflict = this.resolveAcceptanceRejectReason(context, timeline);
        if (StringUtils.isNotBlank(conflict)) {
            this.recordUnsupported(context, timeline.getPhysicalMachineCode(), conflict);
            return;
        }
        this.registerAcceptedTimeline(context, timeline);
        RepairPlanResult repair = LhRepairOverlapResolver.resolvePrecisionPreparation(context, timeline,
                timeline.getMaintenanceReadyTime());
        if (!repair.getSourcePlans().isEmpty() && repair.getOverlapStatus() == RepairPlanResult.OverlapStatus.SUPPORTED) {
            PriorityTraceLogHelper.appendProcessLog(context, "维修精度并行准备时间轴",
                    "批次=" + context.getBatchNo() + "，物理机台=" + timeline.getPhysicalMachineCode()
                            + "，精度计划主键=" + timeline.getPrecisionPlanId()
                            + "，维修来源=" + repair.getSourcePlans().stream().map(plan -> String.valueOf(plan.getId()))
                                    .collect(Collectors.joining(","))
                            + "，共同准备完成=" + LhScheduleTimeUtil.formatDateTime(timeline.getMaintenanceReadyTime())
                            + "，规则=各事项实际准备完成时刻取晚，首检由后续SKU唯一承接");
        }
    }

    /**
     * 发布已经完成对应场景门禁的精度安排，共用窗口、每日额度及回填生命周期。
     *
     * @param context 当前排程上下文
     * @param timeline 已核验资格及实际占用的时间计划
     */
    private void registerAcceptedTimeline(LhScheduleContext context, EquipmentPlanTimeline timeline) {
        for (MachineScheduleDTO side : this.physicalMachines(context, timeline.getPhysicalMachineCode())) {
            side.getMaintenanceWindowList().add(timeline.toMaintenanceWindow(side.getMachineCode(), context.getParamIntValue(
                    LhScheduleParamConstant.PRECISION_PLAN_FIXED_QTY, LhScheduleConstant.PRECISION_PLAN_FIXED_QTY)));
            side.setHasMaintenancePlan(true);
            side.setMaintenancePlanTime(LhScheduleTimeUtil.clearTime(timeline.getMaintenanceStartTime()));
        }
        String dateKey = LhScheduleTimeUtil.formatDate(timeline.getMaintenanceStartTime());
        Set<String> machines = context.getDailyMaintenancePhysicalMachineSetMap()
                .computeIfAbsent(dateKey, key -> new LinkedHashSet<>());
        int legacyCount = Math.max(0, context.getDailyMaintenanceCountMap().getOrDefault(dateKey, 0) - machines.size());
        machines.add(timeline.getPhysicalMachineCode());
        context.getDailyMaintenanceCountMap().put(dateKey, machines.size() + legacyCount);
        EquipmentPlanRuntimeState state = context.getEquipmentPlanRuntimeState();
        List<LhScheduleResult> sources = context.getScheduleResultList().stream().filter(result -> StringUtils.equals(
                timeline.getPhysicalMachineCode(), LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))
                .collect(Collectors.toList());
        MachineScheduleDTO source = context.getMachineScheduleMap().get(timeline.getSourceMachineCode());
        Map<String, LhMouldChangePlan> historicalPlans = timeline.isForceDown() ? Collections.emptyMap()
                : this.historicalPreparationPlans(context, this.physicalMachines(context, timeline.getPhysicalMachineCode()),
                        timeline.getPrecisionPlanId());
        Date independentEnding = this.resolveIndependentEnding(context, source, historicalPlans, sources);
        state.getArrangementMap().put(timeline.getPrecisionPlanId(), new EquipmentPlanArrangement(
                timeline, EquipmentPlanArrangement.Status.ACCEPTED, "单场景时间计划正式接受", sources, independentEnding, historicalPlans));
        state.getPendingPhysicalMachines().remove(timeline.getPhysicalMachineCode());
        state.constraintsChanged();
        PriorityTraceLogHelper.appendProcessLog(context, "精准计划最终安排",
                "批次=" + context.getBatchNo() + "，工厂=" + context.getFactoryCode()
                        + "，物理机台=" + timeline.getPhysicalMachineCode() + "，计划主键=" + timeline.getPrecisionPlanId()
                        + "，保养开始=" + LhScheduleTimeUtil.formatDateTime(timeline.getMaintenanceStartTime())
                        + "，保养结束=" + LhScheduleTimeUtil.formatDateTime(timeline.getMaintenanceEndTime())
                        + "，上胶囊及预热完成=" + LhScheduleTimeUtil.formatDateTime(timeline.getMaintenanceReadyTime())
                        + "，首检=待明确SKU后按当班参数分配"
                        + "，强制精度=" + timeline.isForceDown());
    }

    /**
     * 冻结普通精度接受时独立于历史承接的最晚释放时刻，供后料延长或回裁后重新比较。
     *
     * @param context 当前已确认的物理机台状态
     * @param source 判定来源运行侧
     * @param historicalPlans 本次需要确认收尾的交替来源
     * @param sources 接受时在该物理机台上的结果
     * @return 独立释放时刻，后料本身提供最晚边界或无需冻结时返回空
     */
    private Date resolveIndependentEnding(LhScheduleContext context, MachineScheduleDTO source,
            Map<String, LhMouldChangePlan> historicalPlans, List<LhScheduleResult> sources) {
        if (source == null || historicalPlans.isEmpty()) {
            return null;
        }
        Date knownEnding = maintenanceScheduleService.resolvePhysicalKnownEndingTime(context, source);
        if (knownEnding != null) {
            for (LhScheduleResult row : sources) {
                LhMouldChangePlan plan = historicalPlans.get(row.getLhMachineCode());
                if (plan != null && context.getPreviousAlternateResultPlanMap().get(row) == plan
                        && knownEnding.equals(row.getSpecEndTime())) {
                    return null;
                }
            }
        }
        return knownEnding;
    }

    /**
     * 撤销本安排发布的窗口及额度，并恢复依赖它的置换时间投影。
     * 生产撤销由策略按消费记录完成后调用。
     *
     * @param context 排程上下文
     * @param planId 有效判定主键
     * @param reason 撤销原因
     */
    public void revokeArrangement(LhScheduleContext context, Long planId, String reason) {
        EquipmentPlanRuntimeState state = context.getEquipmentPlanRuntimeState();
        EquipmentPlanArrangement arrangement = state.getArrangementMap().get(planId);
        if (Objects.isNull(arrangement) || !arrangement.isEffective()) {
            return;
        }
        EquipmentPlanTimeline timeline = arrangement.getTimeline();
        for (MachineScheduleDTO side : this.physicalMachines(context, timeline.getPhysicalMachineCode())) {
            side.getMaintenanceWindowList().removeIf(window -> window.isEquipmentPlanManaged()
                    && Objects.equals(planId, window.getPrecisionPlanId()));
            side.setHasMaintenancePlan(!side.getMaintenanceWindowList().isEmpty());
            if (!side.isHasMaintenancePlan()) {
                side.setMaintenancePlanTime(null);
            }
            state.getInputVersionMap().remove(side.getMachineCode());
        }
        String dateKey = LhScheduleTimeUtil.formatDate(timeline.getMaintenanceStartTime());
        Set<String> occupied = context.getDailyMaintenancePhysicalMachineSetMap().get(dateKey);
        if (Objects.nonNull(occupied) && occupied.remove(timeline.getPhysicalMachineCode())) {
            context.getDailyMaintenanceCountMap().computeIfPresent(dateKey,
                    (key, count) -> Math.max(occupied.size(), count - 1));
        }
        state.getArrangementMap().put(planId, arrangement.withStatus(EquipmentPlanArrangement.Status.REVOKED, reason));
        state.getCandidateTimelineMap().remove(timeline.getPhysicalMachineCode());
        state.getPendingPhysicalMachines().add(timeline.getPhysicalMachineCode());
        LhSandBlastPrecisionOverlapPolicy.restoreReplacementProjection(context, planId);
        LhSandBlastRepairPrecisionOverlapPolicy.restoreCleaningTimeline(context, planId);
        state.constraintsChanged();
        PriorityTraceLogHelper.appendProcessLog(context, "精准计划安排撤销",
                "计划主键=" + planId + "，物理机台=" + timeline.getPhysicalMachineCode() + "，原因=" + reason);
    }

    /**
     * 恢复原机续作之前撤销其自然精度，已被正量首检或清洗组合消费的安排不得局部拆除。
     * 调用者在历史交接完整快照内处理拒绝，强制精度不进入撤销集合。
     *
     * @param context 当前设备安排及实际消费
     * @param machineCodes 需要恢复的运行侧编码
     * @return 全部自然精度可安全撤销时返回真；已有正式消费者时返回假且不修改安排
     */
    public boolean revokeNaturalPrecisionForContinuation(LhScheduleContext context, Set<String> machineCodes) {
        Set<String> physicalCodes = machineCodes.stream()
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode).collect(Collectors.toSet());
        List<EquipmentPlanArrangement> arrangements = context.getEquipmentPlanRuntimeState().getArrangementMap()
                .values().stream().filter(EquipmentPlanArrangement::isEffective)
                .filter(arrangement -> !arrangement.getTimeline().isForceDown()
                        && physicalCodes.contains(arrangement.getTimeline().getPhysicalMachineCode()))
                .collect(Collectors.toList());
        boolean consumed = arrangements.stream().anyMatch(arrangement -> {
            Long planId = arrangement.getTimeline().getPrecisionPlanId();
            return this.isCleaningInspectionManaged(context, planId) || context.getScheduleResultList().stream()
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .map(context.getFirstInspectionResultPlanMap()::get).filter(Objects::nonNull)
                    .anyMatch(inspection -> Objects.equals(planId, inspection.getEquipmentPlanId()));
        });
        if (consumed) {
            return false;
        }
        arrangements.forEach(arrangement -> this.revokeArrangement(context,
                arrangement.getTimeline().getPrecisionPlanId(), "历史交接后自然收尾依据失效，恢复机台排程"));
        return true;
    }

    /**
     * 在复评及保存前核对普通余量和历史后料的自然收尾依据，并撤销已失效的安排。
     *
     * @param context 当前最终有效生产及精度安排
     * @return 是否撤销了失效的自然精度
     * @throws IllegalStateException 失效安排已有正式消费者，无法脱离原生产恢复边界撤销
     */
    private boolean revokeInvalidNaturalArrangements(LhScheduleContext context) {
        Set<String> machines = new LinkedHashSet<>();
        for (EquipmentPlanArrangement arrangement : context.getEquipmentPlanRuntimeState().getArrangementMap().values()) {
            EquipmentPlanTimeline timeline = arrangement.getTimeline();
            if (!arrangement.isEffective() || timeline.isForceDown()) {
                continue;
            }
            List<MachineScheduleDTO> sides = this.physicalMachines(context, timeline.getPhysicalMachineCode());
            boolean unfinished = sides.stream().anyMatch(side ->
                    ContinuationSurplusCompletionSupport.hasUnfinishedContinuation(context, side));
            // 清洗停机提供独立机会，只有依赖自然收尾的安排才核对指定后料。
            if (!unfinished && !this.isCleaningInspectionManaged(context, timeline.getPrecisionPlanId())
                    && !arrangement.getHistoricalPlans().isEmpty()) {
                Date independentEnding = arrangement.getIndependentEnding();
                Date ending = this.resolveHistoricalPreparationEnding(context, arrangement.getHistoricalPlans(),
                        independentEnding == null ? context.getScheduleDate() : independentEnding);
                unfinished = ending == null || !ending.before(timeline.getMaintenanceStartTime())
                        || !LhScheduleTimeUtil.isSameDay(ending, timeline.getMaintenanceStartTime());
            }
            if (unfinished) {
                machines.add(timeline.getPhysicalMachineCode());
            }
        }
        long version = context.getEquipmentPlanRuntimeState().getConstraintVersion();
        if (!this.revokeNaturalPrecisionForContinuation(context, machines)) {
            throw new IllegalStateException("自然收尾依据失效的精度已有正式消费，必须恢复原交接尝试");
        }
        return version != context.getEquipmentPlanRuntimeState().getConstraintVersion();
    }

    /**
     * 后置裁量结束后校验自然收尾依据及实际窗口，再形成有效安排的日期回填清单。
     *
     * @param context 最终结果上下文
     * @return 按有效判定主键去重的安排日期
     */
    public Map<Long, Date> finalizeArrangements(LhScheduleContext context) {
        this.revokeInvalidNaturalArrangements(context);
        this.restoreUnboundParallelInspections(context);
        Map<Long, Date> result = new LinkedHashMap<>();
        for (EquipmentPlanArrangement arrangement : new ArrayList<>(
                context.getEquipmentPlanRuntimeState().getArrangementMap().values())) {
            if (!arrangement.isEffective()) {
                continue;
            }
            EquipmentPlanTimeline timeline = arrangement.getTimeline();
            List<MachineScheduleDTO> sides = this.physicalMachines(context, timeline.getPhysicalMachineCode());
            boolean valid = !sides.isEmpty() && sides.stream().allMatch(side ->
                    side.getMaintenanceWindowList().stream().anyMatch(window -> window.isEquipmentPlanManaged()
                            && Objects.equals(window.getPrecisionPlanId(), timeline.getPrecisionPlanId())
                            && Objects.equals(window.getMaintenanceStartTime(), timeline.getMaintenanceStartTime())
                            && Objects.equals(window.getMaintenanceEndTime(), timeline.getMaintenanceEndTime())
                            && Objects.equals(window.getMaintenanceReadyTime(), timeline.getMaintenanceReadyTime())
                            && Objects.equals(window.getFirstInspectionStartTime(), timeline.getInspectionStartTime())
                            && Objects.equals(window.getFirstInspectionEndTime(), timeline.getProductionResumeTime())
                            && Objects.equals(window.getProductionResumeTime(), timeline.getProductionResumeTime())));
            if (!valid) {
                this.revokeArrangement(context, timeline.getPrecisionPlanId(), "最终实际窗口已撤销或与接受时间计划不一致");
                continue;
            }
            if (!LhPrecisionDatePolicy.isPrecisionAllowedOnDate(context, timeline.getMaintenanceStartTime())) {
                throw new IllegalStateException(com.ruoyi.common.i18n.utils.I18nUtil.getMessage("ui.data.excut.error"));
            }
            this.validateFinalProduction(context, timeline);
            context.getEquipmentPlanRuntimeState().getArrangementMap().put(timeline.getPrecisionPlanId(),
                    arrangement.withStatus(EquipmentPlanArrangement.Status.FINALIZED, "后置裁量及安排一致性收口完成"));
            result.put(timeline.getPrecisionPlanId(), LhScheduleTimeUtil.clearTime(timeline.getMaintenanceStartTime()));
        }
        return result;
    }

    /**
     * 后置回裁完成后，按正式排量同一维护容量窗口审计受影响班次。
     * <p>本方法只做只读核对并输出告警日志：命中穿透截止、首检时间不一致或班次容量超限时
     * 不再抛出异常中止保存，也不登记未支持组合、不改写已扣账数量，便于先观察真实数据分布。</p>
     * @param context 最终上下文
     * @param timeline 仍有效的安排
     */
    private void validateFinalProduction(LhScheduleContext context, EquipmentPlanTimeline timeline) {
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!StringUtils.equals(timeline.getPhysicalMachineCode(),
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))) {
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
            EquipmentPlanArrangement arrangement = context.getEquipmentPlanRuntimeState().getArrangementMap().get(timeline.getPrecisionPlanId());
            Date lastEnd = ShiftFieldUtil.getShiftEndTime(result, ShiftFieldUtil.resolveLastPlannedShiftIndex(result));
            if (!timeline.isForceDown() && arrangement.constrainsSourceResult(result) && Objects.nonNull(lastEnd)
                    && lastEnd.after(timeline.getMaintenanceStartTime())) {
                log.warn("原生产结果在设备安排接受后穿透维护截止, 批次: {}, 工厂: {}, 物理机台: {}, 机台: {}, 物料: {}, "
                                + "产品状态: {}, 排程类型: {}, 计划主键: {}, 最后班次结束: {}, 保养开始: {}, 强制下机: {}",
                        context.getBatchNo(), context.getFactoryCode(), timeline.getPhysicalMachineCode(),
                        result.getLhMachineCode(), result.getMaterialCode(), result.getProductStatus(),
                        result.getScheduleType(), timeline.getPrecisionPlanId(),
                        LhScheduleTimeUtil.formatDateTime(lastEnd),
                        LhScheduleTimeUtil.formatDateTime(timeline.getMaintenanceStartTime()), timeline.isForceDown());
            }
            SkuScheduleDTO sku = context.getScheduleResultSourceSkuMap().get(result);
            FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
            if (Objects.nonNull(inspection) && Objects.equals(timeline.getPrecisionPlanId(), inspection.getEquipmentPlanId())
                    && (!Objects.equals(timeline.getInspectionStartTime(), inspection.getInspectionStartTime())
                    || !Objects.equals(timeline.getProductionResumeTime(), inspection.getInspectionEndTime()))) {
                log.warn("精度公共首检与最终有效安排时间不一致, 批次: {}, 机台: {}, 物料: {}, 计划主键: {}, "
                                + "首检开始: {}, 首检结束: {}, 安排首检开始: {}, 安排恢复生产: {}",
                        context.getBatchNo(), result.getLhMachineCode(), result.getMaterialCode(),
                        timeline.getPrecisionPlanId(),
                        LhScheduleTimeUtil.formatDateTime(inspection.getInspectionStartTime()),
                        LhScheduleTimeUtil.formatDateTime(inspection.getInspectionEndTime()),
                        LhScheduleTimeUtil.formatDateTime(timeline.getInspectionStartTime()),
                        LhScheduleTimeUtil.formatDateTime(timeline.getProductionResumeTime()));
            }
            Map<Integer, Integer> inspectionQuantities = Objects.nonNull(inspection)
                    && Objects.equals(timeline.getPrecisionPlanId(), inspection.getEquipmentPlanId())
                    ? FirstInspectionAllocationUtil.toShiftQtyMap(inspection) : java.util.Collections.emptyMap();
            if (Objects.isNull(machine)) {
                log.warn("精度最终容量审计缺少运行态机台, 批次: {}, 物理机台: {}, 机台: {}, 物料: {}",
                        context.getBatchNo(), timeline.getPhysicalMachineCode(), result.getLhMachineCode(),
                        result.getMaterialCode());
                continue;
            }
            List<MachineMaintenanceWindowDTO> windows = ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                    context, context.getDevicePlanShutList(), machine.getMachineCode(), machine.getMaintenanceWindowList());
            for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
                Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                Date start = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
                Date end = ShiftFieldUtil.getShiftEndTime(result, shift.getShiftIndex());
                if (Objects.isNull(quantity) || quantity <= 0 || start == null || end == null
                        || !this.overlaps(shift.getShiftStartDateTime(), shift.getShiftEndDateTime(),
                                timeline.getMaintenanceStartTime(), timeline.getProductionResumeTime())) {
                    continue;
                }
                if (Objects.isNull(sku)) {
                    log.warn("精度最终容量审计缺少结果来源SKU, 批次: {}, 机台: {}, 物料: {}, 班次: {}, 计划量: {}",
                            context.getBatchNo(), result.getLhMachineCode(), result.getMaterialCode(),
                            shift.getShiftIndex(), quantity);
                    continue;
                }
                int baseCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(context, machine, sku.getShiftCapacity());
                int normalCapacity = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                        context.getDevicePlanShutList(), machine.getCleaningWindowList(), windows,
                        machine.getMachineCode(), start, end, baseCapacity, sku.getLhTimeSeconds(),
                        ShiftCapacityResolverUtil.resolveMachineMouldQty(result.getMouldQty()),
                        ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                        context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY),
                        context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS),
                        shift, ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context), result.getScheduleType(),
                        context.getParamIntValue(LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY));
                int inspectionQty = inspectionQuantities.getOrDefault(shift.getShiftIndex(), 0);
                if (quantity > normalCapacity + inspectionQty) {
                    log.warn("精度最终班次容量不一致, 批次: {}, 工厂: {}, 物理机台: {}, 机台: {}, 物料: {}, 产品状态: {}, "
                                    + "班次: {}, 实际: {}, 正常产能: {}, 已归属首检: {}",
                            context.getBatchNo(), context.getFactoryCode(), timeline.getPhysicalMachineCode(),
                            machine.getMachineCode(), result.getMaterialCode(), result.getProductStatus(),
                            shift.getShiftIndex(), quantity, normalCapacity, inspectionQty);
                }
            }
        }
    }

    /** @param context 上下文 @param machineCode 任一侧或物理机台 @return 是否已有有效安排 */
    private boolean hasEffectiveArrangement(LhScheduleContext context, String machineCode) {
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        return context.getEquipmentPlanRuntimeState().getArrangementMap().values().stream()
                .anyMatch(arrangement -> arrangement.isEffective()
                        && StringUtils.equals(physical, arrangement.getTimeline().getPhysicalMachineCode()));
    }

    /** @param context 上下文 @param machineCode 任一侧或物理机台 @return 全部物理侧 */
    private List<MachineScheduleDTO> physicalMachines(LhScheduleContext context, String machineCode) {
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        return context.getMachineScheduleMap().values().stream().filter(Objects::nonNull)
                .filter(side -> StringUtils.equals(physical,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(side.getMachineCode())))
                .collect(Collectors.toList());
    }

    /**
     * 检查维修并行之外的设备、清洗及已提交切换冲突。
     *
     * @param context 上下文
     * @param timeline 已合并准备边界的精度候选
     * @return 未覆盖的组合原因，无冲突时返回null
     */
    private String resolveUnsupportedCombination(LhScheduleContext context, EquipmentPlanTimeline timeline) {
        Date start = timeline.getMaintenanceStartTime();
        Date end = timeline.getProductionResumeTime();
        RepairPlanResult repairOverlap = LhRepairOverlapResolver.resolvePrecisionPreparation(
                context, timeline, end);
        if (repairOverlap.getOverlapStatus() == RepairPlanResult.OverlapStatus.UNSUPPORTED) {
            return repairOverlap.getReason();
        }
        for (MachineScheduleDTO side : this.physicalMachines(context, timeline.getPhysicalMachineCode())) {
            for (MachineCleaningWindowDTO cleaning : side.getCleaningWindowList()) {
                if (Objects.nonNull(cleaning) && this.overlaps(start, end, cleaning.getCleanStartTime(), cleaning.getReadyTime())) {
                    return "精度与清洗重叠尚未接入";
                }
            }
            for (MachineMaintenanceWindowDTO window : side.getMaintenanceWindowList()) {
                if (Objects.nonNull(window) && this.overlaps(start, end, window.getMaintenanceStartTime(),
                        Objects.nonNull(window.getProductionResumeTime())
                                ? window.getProductionResumeTime() : window.getMaintenanceEndTime())) {
                    return "维护之间的重叠尚未接入";
                }
            }
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            Date changeoverEnd = Objects.isNull(result.getMouldChangeStartTime()) ? null
                    : LhScheduleTimeUtil.addHours(result.getMouldChangeStartTime(), "1".equals(result.getIsTypeBlock())
                            ? LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context)
                            : LhScheduleTimeUtil.getMouldChangeTotalHours(context));
            if (StringUtils.equals(timeline.getPhysicalMachineCode(),
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                    && this.overlaps(start, end, result.getMouldChangeStartTime(), changeoverEnd)) {
                return "精度与已提交换模/换活字块重叠尚未接入";
            }
        }
        return null;
    }

    /** @param context 上下文 @param physicalMachine 物理机台 @param reason 组合拒绝原因 */
    private void recordUnsupported(LhScheduleContext context, String physicalMachine, String reason) {
        if (context.getEquipmentPlanRuntimeState().getDiagnosticKeys().add(physicalMachine + "|" + reason)) {
            PriorityTraceLogHelper.appendProcessLog(context, "设备计划未覆盖组合",
                    "批次=" + context.getBatchNo() + "，工厂=" + context.getFactoryCode()
                            + "，物理机台=" + physicalMachine + "，原因=" + reason);
        }
    }

    /** @param context 上下文 @return 包含兼容计数的稳定物理额度指纹 */
    private String quotaFingerprint(LhScheduleContext context) {
        return context.getDailyMaintenancePhysicalMachineSetMap().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + "=" + entry.getValue().stream().sorted().collect(Collectors.joining(",")))
                .collect(Collectors.joining(";")) + "|" + context.getDailyMaintenanceCountMap().entrySet().stream()
                .sorted(Map.Entry.comparingByKey()).map(Object::toString).collect(Collectors.joining(";"));
    }

    /** 构造与当前判定事实关联的指纹，额度或收尾事实变化时0结论允许复评。 */
    private String inputFingerprint(LhScheduleContext context, MachineScheduleDTO machine,
                                    Date prediction, Date confirmed, boolean beforeCommit, String quotaVersion) {
        LhPrecisionPlan plan = maintenanceScheduleService.resolveMaintenancePlan(context, machine.getMachineCode());
        return beforeCommit + "|" + machine.getCurrentMaterialCode() + "|" + machine.isEnding()
                + "|" + (Objects.isNull(prediction) ? null : prediction.getTime())
                + "|" + (Objects.isNull(confirmed) ? null : confirmed.getTime())
                + "|" + (Objects.isNull(plan) ? null : plan.getId() + ":" + plan.getDaysToDue() + ":" + plan.getPlanDate())
                + "|" + context.getRepairPlanRuntimeState().getPrecisionBlockedDates().keySet()
                + "|" + LhPrecisionDatePolicy.isEnabled(context)
                + "|" + quotaVersion + "|" + this.occupationFingerprint(context, machine.getMachineCode());
    }

    /**
     * 清洗处置、维修实际时间或配对侧状态变化也须触发复评，不能永久缓存曾被组合冲突拒绝的0结果。
     * @param context 当前上下文
     * @param machineCode 任一物理侧
     * @return 只含相关机台实际占用的稳定指纹
     */
    private String occupationFingerprint(LhScheduleContext context, String machineCode) {
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        List<String> occupations = new ArrayList<>();
        for (MachineScheduleDTO side : this.physicalMachines(context, machineCode)) {
            occupations.add(side.getMachineCode() + ":" + side.getCurrentMaterialCode() + ":" + side.isEnding()
                    + ":" + side.getEstimatedEndTime());
            side.getCleaningWindowList().stream().filter(Objects::nonNull).forEach(window ->
                    occupations.add("清洗:" + window.getCleanStartTime() + ":" + window.getReadyTime()));
            side.getMaintenanceWindowList().stream().filter(Objects::nonNull).forEach(window ->
                    occupations.add("维护:" + window.getPrecisionPlanId() + ":" + window.getMaintenanceStartTime()
                            + ":" + window.getProductionResumeTime()));
        }
        LhInventoryPlanMatcher.matchPhysicalStopPlans(context.getDevicePlanShutList(), physical).stream()
                .forEach(stop -> occupations.add("停机:" + stop.getMachineStopType() + ":" + stop.getBeginDate() + ":" + stop.getEndDate()));
        return occupations.stream().sorted().collect(Collectors.joining(";"));
    }

    /** @param first 当前时间 @param second 候选时间 @return 非空较晚值 */
    private Date later(Date first, Date second) {
        return Objects.isNull(first) || (Objects.nonNull(second) && second.after(first)) ? second : first;
    }

    /** 按半开区间判断已知占用重叠；未定义重叠策略时仅报告冲突，不计算串并行结果。 */
    private boolean overlaps(Date firstStart, Date firstEnd, Date secondStart, Date secondEnd) {
        return Objects.nonNull(firstStart) && Objects.nonNull(firstEnd)
                && Objects.nonNull(secondStart) && Objects.nonNull(secondEnd)
                && firstStart.before(secondEnd) && secondStart.before(firstEnd);
    }
}
