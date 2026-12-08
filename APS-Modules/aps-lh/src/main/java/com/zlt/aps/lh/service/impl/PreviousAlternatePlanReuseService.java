package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.engine.strategy.support.MouldSelectionPolicy;
import com.zlt.aps.lh.engine.strategy.support.MouldSelectionDecision;
import com.zlt.aps.lh.engine.strategy.support.SprayMouldCrossMachineTransfer;

import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateAdditionalMachinePolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationState;

import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.engine.strategy.impl.ContinuousProductionStrategy;
import org.springframework.context.annotation.Lazy;
import com.zlt.aps.lh.engine.strategy.support.ContinuationEndingAllocationSnapshot;
import cn.hutool.core.bean.BeanUtil;
import java.time.ZoneId;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.SandBlastChangeoverSupport;
import com.zlt.aps.lh.util.HistoricalMouldCleaningTransferSupport;
import com.zlt.aps.lh.engine.strategy.support.ContinuationCutoverResult;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.api.enums.SkuScheduleSourceTypeEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.LhScheduleSceneTypeEnum;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.api.domain.entity.LhMachineOnlineInfo;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.NewProductionDateAdmissionPolicy;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import com.zlt.aps.lh.component.StructureEndingAlignmentService;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.LhShiftRemarkRuntime;
import com.zlt.aps.lh.engine.strategy.support.ScheduleResultSceneTypeSupport;
import com.zlt.aps.lh.engine.strategy.support.LhShiftDelayEvidence;
import com.zlt.aps.lh.engine.strategy.support.LhShiftDelayReason;
import com.zlt.aps.lh.engine.strategy.support.LhConstraintTimeDecision;
import com.zlt.aps.lh.engine.factory.ScheduleStrategyFactory;
import com.zlt.aps.lh.engine.strategy.impl.NewSpecProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.ActiveMachineBinding;
import com.zlt.aps.lh.engine.strategy.support.DailyCandidateReason;
import com.zlt.aps.lh.engine.strategy.support.DailyMachineExpansionPlanner;
import com.zlt.aps.lh.engine.strategy.support.DailyNewSpecCandidate;
import com.zlt.aps.lh.engine.strategy.support.DailySchedulePhase;
import com.zlt.aps.lh.engine.strategy.support.DayScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.ContinuationTemporaryFaultTransferEvent;
import com.zlt.aps.lh.engine.strategy.support.MouldResourceAllocationResult;
import com.zlt.aps.lh.engine.strategy.support.MouldResourceContext;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateStructureLimitExemptionPolicy;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateTrialSideAdmissionPolicy;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateActionPlan;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateExecutionPlan;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchSchedulingPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchFirstShiftDecision;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchFirstShiftPolicy;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.engine.strategy.support.EmbryoSupplyNewMachineLimitPolicy;
import com.zlt.aps.cx.entity.config.CxEmbryoLhTime;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateAdditionalMachineDemand;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.MachineStatusUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Consumer;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 续作完成后的前次交替关系复用阶段。
 * <p>T/T+1历史动作先按时释放，再共同预检指定承接及等台数置换；其余历史沿用原复用规则。
 * 后续阶段消费正式结果、实际余量与资源时间，不重新放大目标台数。</p>
 */
@Slf4j
@Service
public class PreviousAlternatePlanReuseService {

    /**
     * 复用结构步骤的单机完整提案，以实际首班生产占用比较历史交替。
     */
    @Lazy
    @Resource
    private StructureSwitchSchedulingService structureSwitchSchedulingService;

    /**
     * 最终零产量前料的较早早班完整承接及原子恢复。
     */
    @Resource
    private PreviousAlternateZeroProductionAdvanceService zeroProductionAdvanceService;

    /**
     * 原历史流程之后的独立补充交接编排。
     */
    @Resource
    private PreviousAlternateHandoffExtensionService handoffExtensionService;

    /**
     * 复用原续作截量与消费机制，延迟注入以隔离策略工厂的循环装配。
     */
    @Lazy
    @Resource
    private ContinuousProductionStrategy continuousProductionStrategy;

    @Resource
    private NewSpecMaterialEligibilityService materialEligibilityService;
    @Resource
    private ContinuationCutoverService continuationCutoverService;
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;

    @Resource
    private NewSpecProductionStrategy newSpecProductionStrategy;
    @Resource
    private ScheduleStrategyFactory strategyFactory;
    @Resource
    private PreviousAlternatePlanEligibilityService previousAlternatePlanEligibilityService;
    @Resource
    private StructureEndingAlignmentService structureEndingAlignmentService;
    @Resource
    private ContinuationTemporaryFaultTransferService continuationTemporaryFaultTransferService;

    /**
     * 在续作排量前冻结历史交替动作和实际在机身份。
     *
     * <p>历史前料本次不参与本机续作时以T日历史班次起点确定默认释放；其他动作以计划班次起点为边界。
     * 续作排量稳定后，再由真实完工时刻与边界共同确定实际下机时刻。</p>
     *
     * @param context 已完成MES续作识别的上下文
     */
    public void prepareReleaseEvents(LhScheduleContext context) {
        LocalDate firstDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        Date handoffWindowEnd = this.resolveHandoffWindowEnd(context);
        this.previousAlternatePlanEligibilityService.buildPlanIndex(context).values().stream()
                .flatMap(List::stream)
                .filter(plan -> Objects.nonNull(plan.getPlanDate()))
                .filter(plan -> MouldChangeTypeEnum.containsAnyCode(plan.getChangeMouldType(),
                        MouldChangeTypeEnum.REGULAR.getCode(),
                        MouldChangeTypeEnum.TYPE_BLOCK.getCode()))
                .filter(plan -> {
                    if (this.isBeforeMaterialNotScheduled(context, plan)) {
                        return true;
                    }
                    LocalDate date = plan.getPlanDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
                    return date.equals(firstDate) || date.equals(firstDate.plusDays(1));
                })
                .sorted(PreviousAlternatePlanEligibilityService.planOrder())
                .forEach(plan -> {
                    String machineCode = plan.getLhMachineCode();
                    MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
                    if (Objects.isNull(machine) || context.getPreviousAlternateReleaseEventMap().containsKey(machineCode)) {
                        return;
                    }
                    LhMachineOnlineInfo transferredSource = this.resolveTransferredMouldSource(context, plan, machine);
                    boolean beforeNotScheduled = Objects.nonNull(transferredSource)
                            || this.isBeforeMaterialNotScheduled(context, plan);
                    String currentMaterialCode = machine.getCurrentMaterialCode();
                    // 仅移除第三种在机前料的拒绝；已在产后料仍沿用原准备身份准入。
                    if ((StringUtils.isBlank(currentMaterialCode) && Objects.isNull(transferredSource))
                            || (!beforeNotScheduled && !StringUtils.equals(currentMaterialCode, plan.getBeforeMaterialCode())
                            && StringUtils.equals(currentMaterialCode, plan.getAfterMaterialCode()))) {
                        return;
                    }
                    PreviousAlternatePlanReleaseEvent event = new PreviousAlternatePlanReleaseEvent();
                    event.setPlan(plan);
                    event.setMachineCode(machineCode);
                    event.setOriginalMouldsTransferred(Objects.nonNull(transferredSource));
                    event.setMaterialCode(Objects.nonNull(transferredSource)
                            ? transferredSource.getMaterialCode() : currentMaterialCode);
                    event.setBeforeMaterialNotScheduled(beforeNotScheduled);
                    // 历史班次编码与结果CLASS序号不同，按实际工作日和早中班配置冻结边界。
                    LhShiftConfigVO plannedShift = this.resolvePreviousAlternatePlanShift(context, plan, plan.getPlanDate());
                    event.setPlannedShiftStartTime(plannedShift.getShiftStartDateTime());
                    event.setPlannedShiftEndTime(plannedShift.getShiftEndDateTime());
                    event.setHandoffWindowEndTime(handoffWindowEnd);
                    event.setNoProductionStartTime(this.resolvePreviousAlternatePlanShift(
                            context, plan, context.getScheduleDate()).getShiftStartDateTime());
                    LhMachineOnlineInfo online = Objects.nonNull(transferredSource)
                            ? transferredSource : context.resolveContinuationOnlineInfo(machineCode);
                    event.setProductStatus(Objects.nonNull(online) ? online.getProductStatus() : null);
                    if (StringUtils.isBlank(plan.getBeforeMaterialCode())) {
                        this.traceAlternate(context, "历史交替空前料解析",
                                String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 实际前料=%s, "
                                                + "实际状态=%s, 指定后料=%s, 后料状态=%s, 前料无需生产=%s",
                                        context.getFactoryCode(), context.getBatchNo(), plan.getId(), machineCode,
                                        currentMaterialCode, event.getProductStatus(), plan.getAfterMaterialCode(),
                                        plan.getProductStatus(), beforeNotScheduled));
                    }
                    if (Objects.isNull(transferredSource)
                            && StringUtils.isNotBlank(plan.getBeforeMaterialCode())
                            && !StringUtils.equals(currentMaterialCode, plan.getBeforeMaterialCode())
                            && !StringUtils.equals(currentMaterialCode, plan.getAfterMaterialCode())) {
                        this.traceAlternate(context, "历史交替实际前料变更",
                                String.format("批次=%s, 计划ID=%s, 机台=%s, 历史前料=%s, 实际前料=%s, "
                                                + "实际状态=%s, 指定后料=%s, 处理=保留指定后料，按实际在机生产及释放",
                                        context.getBatchNo(), plan.getId(), machineCode, plan.getBeforeMaterialCode(),
                                        currentMaterialCode, event.getProductStatus(), plan.getAfterMaterialCode()));
                    }
                    // 已转移模具仅作为历史证据，事件不得再次释放其他机台的实体模具。
                    if (!event.isOriginalMouldsTransferred()) {
                        event.setOriginalMouldCodes(LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machineCode));
                    } else {
                        this.traceAlternate(context, "模具转移后历史指定承接",
                                String.format("批次=%s, 计划ID=%s, 机台=%s, 历史前料=%s, 前料状态=%s, 后料=%s, "
                                                + "原模具=%s, 处理=保留历史身份，不恢复续作或模具占用",
                                        context.getBatchNo(), plan.getId(), machineCode, event.getMaterialCode(),
                                        event.getProductStatus(), plan.getAfterMaterialCode(),
                                        transferredSource.getInMachineMouldCode()));
                    }
                    PreviousAlternateActionPlan action = PreviousAlternateActionPlan.resolve(context, event);
                    log.info("前日交替实际动作冻结, factoryCode: {}, batchNo: {}, planId: {}, machineCode: {}, "
                                    + "beforeMaterial: {}, afterMaterial: {}, historicalType: {}, actualType: {}, "
                                    + "originalMouldCodes: {}, reason: {}",
                            context.getFactoryCode(), context.getBatchNo(), plan.getId(), machineCode,
                            currentMaterialCode, plan.getAfterMaterialCode(), plan.getChangeMouldType(),
                            action.getChangeMouldType(), action.getOriginalMouldCodes(), action.getReason());
                    // 单副换模优先下共用性最高的一副，另一副在关联预演前就保持原机占用。
                    this.freezeRetainedMouldCodes(context, event);
                    event.setOfflineTime(this.resolvePreviousAlternateReleaseTime(event));
                    log.info("前日交替动作冻结, batchNo: {}, planId: {}, machineCode: {}, historicalBefore: {}, "
                                    + "actualOnline: {}, afterMaterial: {}, beforeSurplus: {}, releaseTime: {}, "
                                    + "historicalShift: {}, plannedStart: {}, plannedEnd: {}",
                            context.getBatchNo(), plan.getId(), machineCode, plan.getBeforeMaterialCode(),
                            currentMaterialCode, plan.getAfterMaterialCode(),
                            this.resolveBeforeMaterialSurplus(context, plan),
                            LhScheduleTimeUtil.formatDateTime(event.getOfflineTime()), plan.getClassIndex(),
                            LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftStartTime()),
                            LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftEndTime()));
                    context.getPreviousAlternateReleaseEventMap().put(machineCode, event);
                });
    }

    /**
     * 按原历史顺序保护指定后料所需的空闲模具，先于续作喷砂置换决策。
     * 独立资源视图只模拟完整模具组合，不消费生产、首检或换模额度。
     *
     * @param context 已冻结历史身份及实机胎胚份额的上下文
     */
    public void prepareSandBlastMouldReservations(LhScheduleContext context) {
        Map<String, List<String>> reservations = context.getCleaningPlanRuntimeState()
                .getHistoricalMouldReservationMap();
        reservations.clear();
        if (context.getScheduleWindowShifts().isEmpty()
                || context.getMachineScheduleMap().values().stream()
                .noneMatch(machine -> machine.getCleaningWindowList().stream()
                        .anyMatch(MachineCleaningOverlapUtil::isSandBlastCleaning))) {
            return;
        }
        List<LocalDate> dates = new ArrayList<>(LhScheduleTimeUtil.groupByWorkDate(
                context.getScheduleWindowShifts()).keySet());
        Date windowStart = context.getScheduleWindowShifts().get(0).getShiftStartDateTime();
        Date windowEnd = context.getScheduleWindowShifts().get(
                context.getScheduleWindowShifts().size() - 1).getShiftEndDateTime();
        Date previousDate = context.getCurrentScheduleDate();
        boolean previousScope = context.isPreviousAlternateScheduling();
        PreviousAlternatePlanReleaseEvent previousEvent = context.getActivePreviousAlternateEvent();
        MouldResourceContext resources = MouldResourceContext.from(context);
        Set<String> initiallyOccupied = context.getMachineScheduleMap().keySet().stream()
                .flatMap(machine -> resources.resolveMachineBoundMouldCodes(machine).stream())
                .collect(Collectors.toSet());
        Set<String> preparedMachines = new LinkedHashSet<>();
        Map<String, Long> typeBlockSources = context.getCleaningPlanRuntimeState().getTypeBlockSandBlastSourceIds();
        Set<String> confirmedTypeBlocks = new LinkedHashSet<>();
        try {
            context.setPreviousAlternateScheduling(true);
            for (LhMouldChangePlan plan : context.getEligiblePreviousAlternatePlans().stream()
                    .sorted(PreviousAlternatePlanEligibilityService.planOrder()).collect(Collectors.toList())) {
                if (preparedMachines.contains(plan.getLhMachineCode())
                        || !this.hasReservableHistoricalDemand(context, plan, dates)) {
                    continue;
                }
                PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                        .get(plan.getLhMachineCode());
                context.setActivePreviousAlternateEvent(event);
                Date resourceTime = event == null ? this.resolvePreviousAlternatePlanShift(context, plan,
                        plan.getPlanDate()).getShiftStartDateTime() : event.getOfflineTime();
                resourceTime = resourceTime == null || resourceTime.before(windowStart) ? windowStart : resourceTime;
                if (!resourceTime.before(windowEnd)) {
                    continue;
                }
                context.setCurrentScheduleDate(LhScheduleTimeUtil.clearTime(resourceTime));
                resources.refreshAvailability(context);
                Set<String> freeMoulds = new LinkedHashSet<>(resources.resolveFreeValidMouldCodes(
                        plan.getAfterMaterialCode(), Collections.emptySet(), resourceTime));
                SkuScheduleDTO reservedSku = context.getAllSkuScheduleDtoMap().get(
                        MonthPlanDateResolver.buildMaterialStatusKey(plan.getAfterMaterialCode(), plan.getProductStatus()));
                if (reservedSku == null) {
                    // 尚未建立规范SKU来源时仍可读取前日指定，但不得用历史动作日期猜测月计划月份。
                    reservedSku = new SkuScheduleDTO();
                    reservedSku.setMaterialCode(plan.getAfterMaterialCode());
                    reservedSku.setProductStatus(plan.getProductStatus());
                }
                MouldResourceAllocationResult allocation;
                try (MouldSelectionPolicy.Scope sourceScope = MouldSelectionPolicy.sourceScope(context, plan)) {
                    MouldResourceAllocationResult preview = resources.previewPreferredAllocation(reservedSku,
                            context.getMachineScheduleMap().get(plan.getLhMachineCode()), resourceTime);
                    allocation = preview.isAllowed() ? resources.tryAllocateExact(plan.getAfterMaterialCode(),
                            plan.getLhMachineCode(), preview.getAllocatedMouldCodeList(), resourceTime) : preview;
                }
                if (!allocation.isAllowed()) {
                    continue;
                }
                preparedMachines.add(plan.getLhMachineCode());
                if (typeBlockSources.containsKey(plan.getLhMachineCode()) && event != null && event.getPlan() == plan
                        && event.getOriginalMouldCodes().equals(new LinkedHashSet<>(allocation.getAllocatedMouldCodeList()))) {
                    confirmedTypeBlocks.add(plan.getLhMachineCode());
                }
                List<String> reserved = allocation.getAllocatedMouldCodeList().stream()
                        .filter(freeMoulds::contains).filter(mould -> !initiallyOccupied.contains(mould))
                        .collect(Collectors.toList());
                if (!reserved.isEmpty()) {
                    reservations.put(plan.getLhMachineCode(), reserved);
                    this.traceAlternate(context, "历史指定模具优先预留", String.format(
                            "工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 后料=%s, 状态=%s, 资源时刻=%s, 预留空闲模具=%s",
                            context.getFactoryCode(), context.getBatchNo(), plan.getId(), plan.getLhMachineCode(),
                            plan.getAfterMaterialCode(), plan.getProductStatus(), resourceTime, reserved));
                }
            }
            // 复用已有历史需求及模具预检，缺少合法需求或已选其他组时直接沿用离机分支。
            typeBlockSources.keySet().retainAll(confirmedTypeBlocks);
        } finally {
            context.setPreviousAlternateScheduling(previousScope);
            context.setActivePreviousAlternateEvent(previousEvent);
            context.setCurrentScheduleDate(previousDate);
        }
    }

    /**
     * 按正式承接的精确历史身份及来源范围核对预留资格，续作补机副本尚未生成时读取原来源。
     *
     * @param context 本轮原始需求及历史事件
     * @param plan 待保护的指定关系
     * @param dates 本窗口业务日期
     * @return 机台、动作及后料需求均可参与指定承接时返回true
     */
    private boolean hasReservableHistoricalDemand(LhScheduleContext context, LhMouldChangePlan plan,
            List<LocalDate> dates) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(plan.getLhMachineCode());
        if (machine == null || !MachineStatusUtil.isEnabled(machine.getStatus())
                || context.isContinuousStopHoldMachine(plan.getLhMachineCode())
                || !StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, plan)
                || !MouldChangeTypeEnum.containsAnyCode(plan.getChangeMouldType(),
                        MouldChangeTypeEnum.REGULAR.getCode(), MouldChangeTypeEnum.TYPE_BLOCK.getCode())
                || (!ShiftEnum.MORNING_SHIFT.getCode().equals(plan.getClassIndex())
                        && !ShiftEnum.AFTERNOON_SHIFT.getCode().equals(plan.getClassIndex()))) {
            return false;
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(plan.getLhMachineCode());
        if ((event != null && event.getPlan() != plan)
                || (event == null && !StringUtils.equals(StringUtils.defaultString(machine.getCurrentMaterialCode()),
                        PreviousAlternatePlanEligibilityService.resolveMatchBeforeMaterial(context, plan)))) {
            return false;
        }
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getPreviousAlternateNewSpecCandidates());
        if (event != null) {
            sources.addAll(context.getContinuousSkuList());
        }
        PreviousAlternatePlanReleaseEvent previousEvent = context.getActivePreviousAlternateEvent();
        context.setActivePreviousAlternateEvent(event);
        try {
            return previousAlternatePlanEligibilityService.hasEligibleAfterMaterialDemand(context, plan, dates, sources);
        } finally {
            context.setActivePreviousAlternateEvent(previousEvent);
        }
    }

    /**
     * 正式历史阶段确认后解除临时预留，按实际剩余模具复评受影响喷砂来源。
     * 此入口位于联合回滚边界之外，预演不得提前释放正式阶段的预留。
     *
     * @param context 历史承接已确认的共享资源与数量账本
     */
    public void completeSandBlastMouldReservations(LhScheduleContext context) {
        context.getCleaningPlanRuntimeState().getHistoricalMouldReservationMap().clear();
        new ContinuationSandBlastDispositionService().reconcileHistoricalReservations(context);
    }

    /**
     * 确认空机是否具有本轮模具全部转移的精确历史前料证据。
     * 普通空机不能猜测前料，同料动作及仍有续作或停产保机的机台保持原规则。
     *
     * @param context 本轮资源归属和续作来源
     * @param plan 已筛选有效日期的历史计划
     * @param machine 当前精确运行机台
     * @return 已转移旧MES来源；未满足限定条件时为空
     */
    private LhMachineOnlineInfo resolveTransferredMouldSource(LhScheduleContext context,
            LhMouldChangePlan plan, MachineScheduleDTO machine) {
        LhMachineOnlineInfo source = context.getTransferredMouldOnlineSourceMap().get(plan.getLhMachineCode());
        if (Objects.isNull(source) || StringUtils.isNotBlank(machine.getCurrentMaterialCode())
                || StringUtils.isBlank(source.getMaterialCode()) || StringUtils.isBlank(source.getProductStatus())
                || !StringUtils.equals(source.getMaterialCode(), plan.getBeforeMaterialCode())
                || StringUtils.equals(plan.getBeforeMaterialCode(), plan.getAfterMaterialCode())
                || context.isContinuousStopHoldMachine(plan.getLhMachineCode())
                || context.getContinuousSkuList().stream().anyMatch(sku ->
                        StringUtils.equals(plan.getLhMachineCode(), sku.getContinuousMachineCode()))) {
            return null;
        }
        return source;
    }

    /**
     * 读取S4.3清理之前冻结的历史前料硫化余量。
     * @param context 排程上下文
     * @param plan 前日交替计划
     * @return 前料各产品状态的原始硫化余量之和，未加载该物料时返回null
     */
    private Integer resolveBeforeMaterialSurplus(LhScheduleContext context, LhMouldChangePlan plan) {
        return context.getInitialMaterialSurplusQtyMap().get(plan.getBeforeMaterialCode());
    }

    /**
     * 判断本机动作前物料是否无需在本次续作阶段生产，零库存收尾前料不再等待余量生产。
     * 第三种在机物料仍按自身真实需求判断。
     *
     * @param context 排程上下文
     * @param plan 前日交替计划
     * @return 实际前料无本机需求，或实际已在产后料且本机没有历史前料续作时为true
     */
    private boolean isBeforeMaterialNotScheduled(LhScheduleContext context, LhMouldChangePlan plan) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(plan.getLhMachineCode());
        if (Objects.nonNull(machine) && StringUtils.isNotBlank(machine.getCurrentMaterialCode())
                && !StringUtils.equals(machine.getCurrentMaterialCode(), plan.getBeforeMaterialCode())
                && !StringUtils.equals(machine.getCurrentMaterialCode(), plan.getAfterMaterialCode())) {
            // 初始化仅保证中心账本已建立，DTO拆量剩余尚未同步，必须只读中心真实余量。
            // 旧前料的零余量不能释放仍有真实需求的第三种在机物料，含本机胎胚收尾需求。
            return context.getContinuousSkuList().stream().filter(Objects::nonNull)
                    .noneMatch(sku -> StringUtils.equals(plan.getLhMachineCode(), sku.getContinuousMachineCode())
                            && StringUtils.equals(machine.getCurrentMaterialCode(), sku.getMaterialCode())
                            && targetScheduleQtyResolver.previewProductionRemainingQty(context, sku) > 0);
        }
        LhMachineOnlineInfo online = context.resolveContinuationOnlineInfo(plan.getLhMachineCode());
        if (Objects.nonNull(machine) && Objects.nonNull(online)
                && StringUtils.equals(machine.getCurrentMaterialCode(), plan.getBeforeMaterialCode())
                && StringUtils.equals(online.getMaterialCode(), machine.getCurrentMaterialCode())) {
            LocalDate firstDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            FactoryMonthPlanProductionFinalResult beforePlan = MonthPlanDateResolver.resolvePlan(
                    context, online.getMaterialCode(), online.getProductStatus(), firstDate);
            if (Objects.nonNull(beforePlan)) {
                // 前料已在归集时禁排，不能依赖续作候选仍然存在来判断零生产释放。
                SkuScheduleDTO beforeSku = new SkuScheduleDTO();
                beforeSku.setMaterialCode(beforePlan.getMaterialCode());
                beforeSku.setProductStatus(beforePlan.getProductStatus());
                beforeSku.setEmbryoCode(beforePlan.getEmbryoCode());
                if (PendingSkuUnscheduledRule.isEndingWithoutStock(context, beforeSku)) {
                    return true;
                }
            }
        }
        Integer surplusQty = this.resolveBeforeMaterialSurplus(context, plan);
        if (Objects.nonNull(surplusQty) && surplusQty == 0) {
            // 零月余量不代表胎胚库存已消耗；本机仍有单胎胚硬目标时必须先保留前料生产身份。
            return context.getContinuousSkuList().stream().filter(Objects::nonNull)
                    .noneMatch(sku -> StringUtils.equals(plan.getLhMachineCode(), sku.getContinuousMachineCode())
                            && StringUtils.equals(plan.getBeforeMaterialCode(), sku.getMaterialCode())
                            && sku.getRemainingScheduleQty() > 0
                            && targetScheduleQtyResolver.isNonSharedEmbryoStockEnding(context, sku));
        }
        if (Objects.isNull(machine)
                || StringUtils.equals(plan.getBeforeMaterialCode(), plan.getAfterMaterialCode())
                || !StringUtils.equals(machine.getCurrentMaterialCode(), plan.getAfterMaterialCode())) {
            return false;
        }
        // 历史前料仍有遗留余量也不能把后料冒充前料续作；按本机真实续作归属决定是否等待。
        return context.getContinuousSkuList().stream().filter(Objects::nonNull)
                .noneMatch(sku -> StringUtils.equals(plan.getLhMachineCode(), sku.getContinuousMachineCode())
                        && StringUtils.equals(plan.getBeforeMaterialCode(), sku.getMaterialCode()));
    }

    /**
     * 解析前日交替的原物料下机时刻。
     * <p>前料未排时按T日历史班次释放；同料及仍需生产的异料按历史计划班次起点截断。
     * 最终真实收尾可以提前释放，换模、首检、结构及供胚限制仍由原时间轴校验。</p>
     *
     * @param event 已冻结实际在机物料与历史前料余量的交替事件
     * @return 本次原物料下机边界
     */
    private Date resolvePreviousAlternateReleaseTime(PreviousAlternatePlanReleaseEvent event) {
        return event.isBeforeMaterialNotScheduled()
                && !StringUtils.equals(event.resolveBeforeMaterialCode(), event.getPlan().getAfterMaterialCode())
                ? event.getNoProductionStartTime() : event.getPlannedShiftStartTime();
    }

    /**
     * 冻结指定后料可顺延的本次排程窗口末端，历史日期和前料真实释放另行保留。
     *
     * @param context 已初始化本次班次窗口的上下文
     * @return 本次窗口最后一个班次的结束时刻
     */
    private Date resolveHandoffWindowEnd(LhScheduleContext context) {
        return LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate()).stream()
                .map(LhShiftConfigVO::getShiftEndDateTime)
                .filter(Objects::nonNull).max(Date::compareTo)
                .orElseThrow(() -> new IllegalStateException("历史指定承接缺少排程窗口"));
    }

    /**
     * 按历史02早班、03中班编码与本次班次配置映射工作日，历史日期在窗口外时仍保留原截止。
     * @param context 当前八班窗口
     * @param plan 历史交替计划
     * @param actionDate 需要映射的工作日
     * @return 该工作日对应的历史班次
     */
    private LhShiftConfigVO resolvePreviousAlternatePlanShift(
            LhScheduleContext context, LhMouldChangePlan plan, Date actionDate) {
        LhShiftConfigVO template = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate()).stream()
                .filter(Objects::nonNull)
                .filter(shift -> Objects.nonNull(shift.getWorkDate())
                        && LhScheduleTimeUtil.isSameDay(shift.getWorkDate(), context.getScheduleDate()))
                .filter(shift -> (StringUtils.equals(ShiftEnum.MORNING_SHIFT.getCode(), plan.getClassIndex())
                        && shift.isMorningShift())
                        || (StringUtils.equals(ShiftEnum.AFTERNOON_SHIFT.getCode(), plan.getClassIndex())
                        && shift.isAfternoonShift()))
                .findFirst().orElseThrow(() -> new IllegalStateException(
                        "前日交替计划日期或早中班配置无效，计划ID=" + plan.getId() + "，班次=" + plan.getClassIndex()));
        LhShiftConfigVO shift = BeanUtil.copyProperties(template, LhShiftConfigVO.class);
        shift.setScheduleBaseDate(LhScheduleTimeUtil.clearTime(actionDate));
        shift.setDateOffset(0);
        return shift;
    }

    /**
     * 冻结单副置换中不下机的原模具，共用性相同时按模具号稳定选择下机模具。
     *
     * @param context 本次模具关系快照
     * @param event 已识别实际在机模具的历史事件
     */
    private void freezeRetainedMouldCodes(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event) {
        if (!event.isSingleMouldReplacement()) {
            return;
        }
        Map<String, Integer> sharedSkuCountMap = LhMouldCodeUtil.buildMouldSharedSkuCountMap(context);
        event.setRetainedMouldCodes(event.getOriginalMouldCodes().stream()
                .sorted(Comparator.comparing((String mouldCode) -> sharedSkuCountMap.getOrDefault(mouldCode, 1))
                        .reversed().thenComparing(Comparator.naturalOrder()))
                .skip(PreviousAlternatePlanReleaseEvent.SINGLE_REPLACEMENT_MOULD_QTY)
                .collect(Collectors.toCollection(() -> new LinkedHashSet<String>(event.getOriginalMouldCodes().size()))));
    }

    /**
     * 在续作最终收口后优先执行指定复用，包括已冻结的结构切换后料。
     * 退出后恢复候选分流，普通换活字块和新增只能消费更新后的状态。
     *
     * @param context 本次统一排程上下文
     */
    public void reuse(LhScheduleContext context) {
        this.prepareConfirmedTimedHandoffs(context);
        boolean originalScope = context.isPreviousAlternateScheduling();
        context.setPreviousAlternateScheduling(true);
        try {
            this.reusePlans(context);
            this.applyHandoffExtensions(context);
        } finally {
            context.setPreviousAlternateScheduling(originalScope);
        }
    }

    /**
     * 原复用完整结束后调用独立扩展，正常组合不重新试排。
     *
     * @param context 已执行原历史链的上下文
     */
    private void applyHandoffExtensions(LhScheduleContext context) {
        if (context.isTimedMachineOffLoadPreview() || context.isTimedMachineOffHandoffPreview()
                || context.isPreviousAlternateGroupPreview() || !context.isContinuousDailyQuotaSynced()) {
            return;
        }
        List<LhMouldChangePlan> plans = context.getEligiblePreviousAlternatePlans().stream()
                .filter(plan -> StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, plan))
                .sorted(PreviousAlternatePlanEligibilityService.planOrder())
                .collect(Collectors.toList());
        handoffExtensionService.continueFormalChains(context, plans,
                (plan, previous) -> this.createFormalChainEvent(context, plan, previous),
                (event, day) -> this.executeExtensionHandoff(context, event, day));
        handoffExtensionService.recoverUnfulfilled(context,
                (event, cutoff) -> continuousProductionStrategy.releaseForHistoricalHandoff(context, event, cutoff),
                (event, day) -> this.executeExtensionHandoff(context, event, day));
        context.getNewSpecSkuList().removeIf(sku -> StringUtils.equals(
                SkuScheduleSourceTypeEnum.DAY_PLAN_ADJUST.getCode(), sku.getSourceType())
                || StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sku.getSourceType()));
        context.rebuildStructureSkuMapFromPending(context.getNewSpecSkuList());
    }

    /**
     * 用已完成正规前段建立局部后段事件，不覆盖原续作释放事件。
     *
     * @param context 本轮班次配置
     * @param plan 后段原始历史计划
     * @param previous 同机已完成前段正量结果
     * @return 保留计划身份及真实模具的局部交接事件
     */
    private PreviousAlternatePlanReleaseEvent createFormalChainEvent(LhScheduleContext context,
            LhMouldChangePlan plan, LhScheduleResult previous) {
        PreviousAlternatePlanReleaseEvent event = new PreviousAlternatePlanReleaseEvent();
        event.setPlan(plan);
        event.setMachineCode(plan.getLhMachineCode());
        event.setMaterialCode(previous.getMaterialCode());
        event.setProductStatus(previous.getProductStatus());
        LhShiftConfigVO shift = this.resolvePreviousAlternatePlanShift(context, plan, plan.getPlanDate());
        event.setPlannedShiftStartTime(shift.getShiftStartDateTime());
        event.setPlannedShiftEndTime(shift.getShiftEndDateTime());
        event.setHandoffWindowEndTime(this.resolveHandoffWindowEnd(context));
        event.setOfflineTime(previous.getSpecEndTime());
        event.setCompletedStrictEndingReleaseTime(previous.getSpecEndTime());
        event.setOriginalMouldCodes(new LinkedHashSet<>(LhMouldCodeUtil.splitMouldCode(previous.getMouldCode())));
        this.freezeRetainedMouldCodes(context, event);
        return event;
    }

    /**
     * 单次扩展复用既有指定机台提交，并在后续换料前补齐本次新建绑定的跨日生产。
     * 承接与续排位于扩展原快照内，续排异常由外层统一恢复，不重复历史选机及准备。
     *
     * @param context 单次完整快照中的实时资源
     * @param event 待兑现的精确事件
     * @param day 当前允许准备的业务日
     * @return 指定后料已提交时为真
     */
    private boolean executeExtensionHandoff(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event,
            DayScheduleContext day) {
        if (Objects.isNull(context.getMouldResourceContext())) {
            context.setMouldResourceContext(MouldResourceContext.from(context));
        }
        context.getMouldResourceContext().refreshAvailability(context);
        Set<ActiveMachineBinding> previousBindings = Collections.newSetFromMap(new IdentityHashMap<>());
        previousBindings.addAll(context.getPreScheduledMachineBindingList());
        Set<String> completed = new LinkedHashSet<>();
        this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
        if (!completed.contains(event.getMachineCode())) {
            return false;
        }
        List<ActiveMachineBinding> bindings = context.getPreScheduledMachineBindingList().stream()
                .filter(binding -> !previousBindings.contains(binding))
                .collect(Collectors.toList());
        this.continueExtensionBindings(context, event, bindings);
        return true;
    }

    /**
     * 在扩展交接提交后按业务日续排本次新建绑定，避免仅首检的临时结束被后续换料误用。
     * 已处理日期由原续排内核去重，数量和合法停产边界仍由原规则校验。
     *
     * @param context 当前扩展快照内的排程上下文
     * @param event 本次已正式承接的精确历史事件
     * @param bindings 本次交接新增的绑定，含单控整机配对关系
     */
    private void continueExtensionBindings(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event,
            List<ActiveMachineBinding> bindings) {
        if (bindings.isEmpty()) {
            return;
        }
        LinkedHashMap<LocalDate, List<LhShiftConfigVO>> days =
                LhScheduleTimeUtil.groupByWorkDate(context.getScheduleWindowShifts());
        Date originalBusinessDate = context.getCurrentScheduleDate();
        int continuedCount = 0;
        try {
            int dayIndex = 0;
            for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : days.entrySet()) {
                dayIndex++;
                DayScheduleContext productionDay = new DayScheduleContext(entry.getKey(), entry.getValue(),
                        dayIndex == 1, dayIndex == days.size());
                context.setCurrentScheduleDate(LhScheduleTimeUtil.clearTime(entry.getValue().get(0).getWorkDate()));
                continuedCount += newSpecProductionStrategy.continueSpecifiedMachines(context, productionDay, bindings);
            }
        } finally {
            context.setCurrentScheduleDate(originalBusinessDate);
        }
        this.traceAlternate(context, "历史扩展指定后料跨日续排",
                String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 后料=%s, 状态=%s, 新建绑定数=%s, 续排日组数=%s",
                        context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                        event.getPlan().getAfterMaterialCode(), event.getPlan().getProductStatus(),
                        bindings.size(), continuedCount));
    }

    /**
     * 正式时间下机发布后放行指定后料的剩余窗口承接，历史班次及前料释放决定保持原事实。
     *
     * @param context 已发布释放的上下文，联合承接预演在隔离状态校验同一窗口资格
     */
    private void prepareConfirmedTimedHandoffs(LhScheduleContext context) {
        if ((context.isTimedMachineOffLoadPreview() && !context.isTimedMachineOffHandoffPreview())
                || context.getScheduleWindowShifts().isEmpty()) {
            return;
        }
        Date windowEnd = context.getScheduleWindowShifts().stream()
                .map(LhShiftConfigVO::getShiftEndDateTime).max(Date::compareTo).get();
        for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
            if (!StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, event.getPlan())
                    || event.isSharedEmbryoEndingPending() || event.isSupplementalReleasePending()
                    || event.isRemainderFinishDeferred()
                    || Objects.nonNull(event.getCompletedEmbryoEndingWindowEndTime())
                    || event.resolveProductionRole()
                    != PreviousAlternatePlanReleaseEvent.ProductionRole.BEFORE_MATERIAL_PRODUCTION) {
                continue;
            }
            Date release = context.getTimedMachineOffBoundary(event.getMachineCode());
            if (Objects.isNull(release) || !release.before(windowEnd)
                    || !release.equals(context.getPreviousAlternateReleasedMachineTimeMap().get(event.getMachineCode()))) {
                continue;
            }
            event.setOfflineTime(release);
            event.setConfirmedTimedHandoffWindowEndTime(windowEnd);
            this.traceAlternate(context, "正式时间下机后历史指定承接",
                    String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 前料=%s, 后料=%s, 状态=%s, "
                                    + "物理释放=%s, 历史班次截止=%s, 承接窗口截止=%s",
                            context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(),
                            event.getMachineCode(), event.getMaterialCode(), event.getPlan().getAfterMaterialCode(),
                            event.getPlan().getProductStatus(), LhScheduleTimeUtil.formatDateTime(release),
                            LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftEndTime()),
                            LhScheduleTimeUtil.formatDateTime(windowEnd)));
        }
    }

    /**
     * 在精确历史关系内优先承接后料，结构切换身份与公共供胚、首检和提交门禁继续生效。
     *
     * @param context 已进入历史指定承接作用域的共享上下文
     */
    private void reusePlans(LhScheduleContext context) {
        Map<String, List<LhMouldChangePlan>> index =
                this.previousAlternatePlanEligibilityService.buildPlanIndex(context);
        if (CollectionUtils.isEmpty(index) || (CollectionUtils.isEmpty(context.getPreviousAlternateNewSpecCandidates())
                && CollectionUtils.isEmpty(context.getPreviousAlternateReleaseEventMap()))) {
            this.recordUnresolvedTemporaryFaultTransfers(context, CollectionUtils.isEmpty(index)
                    ? "前日有效计划没有可复用交替关系，转入正常候选池"
                    : "故障SKU没有剩余待排需求");
            return;
        }
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        LinkedHashMap<LocalDate, List<LhShiftConfigVO>> dayShifts = LhScheduleTimeUtil.groupByWorkDate(shifts);
        if (CollectionUtils.isEmpty(dayShifts)) {
            this.recordUnresolvedTemporaryFaultTransfers(
                    context, "当前排程窗口没有可执行班次，转入正常候选池");
            return;
        }
        List<String> machineCodes = this.buildRemainingMachinePool(context, shifts);
        if (context.isTimedMachineOffLoadPreview()) {
            machineCodes.removeIf(code -> !context.getNewSpecMachineResourceScopeCodeSet().contains(code));
        }
        if (CollectionUtils.isEmpty(machineCodes)) {
            this.recordUnresolvedTemporaryFaultTransfers(
                    context, "当前排程窗口没有剩余可用机台，转入正常候选池");
            return;
        }
        // 候选快照必须早于任何前置消费，班次9及试制虚拟计划仍能查询最终剩余量。
        context.getNewSpecSkuList().forEach(context::registerNextShiftNewPlanCandidate);
        context.getNewSpecSkuList().stream().filter(PendingSkuUnscheduledRule::isTrialOrMassTrialSku)
                .filter(sku -> sku.getSurplusQty() > 0).forEach(context::registerTrialVirtualMachineCandidate);
        context.rebuildScheduledMachineCountMaps(shifts);
        structureEndingAlignmentService.prepareStructureEndingAlignmentIndex(context);
        if (Objects.isNull(context.getMouldResourceContext())) {
            context.setMouldResourceContext(MouldResourceContext.from(context));
        }
        Date originalBusinessDate = context.getCurrentScheduleDate();
        Set<String> completedMachineCodes = new LinkedHashSet<String>(machineCodes.size());
        List<LhMouldChangePlan> eligiblePlanList = index.values().stream()
                .flatMap(List::stream)
                .filter(plan -> StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, plan))
                .filter(plan -> !context.isTimedMachineOffLoadPreview()
                        || context.getNewSpecMachineResourceScopeCodeSet().contains(plan.getLhMachineCode()))
                .sorted(PreviousAlternatePlanEligibilityService.planOrder())
                .collect(Collectors.toList());
        int dayIndex = 0;
        try {
            for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : dayShifts.entrySet()) {
                dayIndex++;
                DayScheduleContext day = new DayScheduleContext(entry.getKey(), entry.getValue(),
                        dayIndex == 1, dayIndex == dayShifts.size());
                context.setCurrentScheduleDate(LhScheduleTimeUtil.clearTime(entry.getValue().get(0).getWorkDate()));
                context.getMouldResourceContext().refreshAvailability(context);
                // 指定承接与普通新增共用按日到期转换，候选预演仍只读消费恢复后的账本。
                context.getNewSpecSkuList().forEach(sku ->
                        materialEligibilityService.prepareNormalPlanOnDueDate(context, sku, day.getScheduleDate()));
                // 前日复用已在机的组合先连续生产，不能把其次日产能交给普通换活字块抢占。
                newSpecProductionStrategy.continueSpecifiedMachines(context, day);
                List<LhMouldChangePlan> dayPlans = eligiblePlanList;
                List<String> dayMachines = machineCodes;
                if (NewProductionDateAdmissionPolicy.restrictsHistoricalCandidates(context, day.getScheduleDate())) {
                    dayPlans = eligiblePlanList.stream()
                            .filter(plan -> !NewProductionDateAdmissionPolicy.requiresHistoricalDateFloor(context, plan))
                            .collect(Collectors.toList());
                    // 首日仅扫描有合法指令的机台，保持原机台顺序及同机多计划的独立校验。
                    Set<String> allowedMachines = dayPlans.stream().map(LhMouldChangePlan::getLhMachineCode)
                            .collect(Collectors.toSet());
                    dayMachines = machineCodes.stream().filter(allowedMachines::contains).collect(Collectors.toList());
                    this.traceAlternate(context, "历史指定交替首日准入", String.format(
                            "工厂=%s, 批次=%s, 业务日=%s, 原始指定当日=%d, 顺延计划=%d",
                            context.getFactoryCode(), context.getBatchNo(), day.getScheduleDate(), dayPlans.size(),
                            eligiblePlanList.size() - dayPlans.size()));
                }
                // 故障释放SKU先按“历史后物料→目标机台”尝试，失败后仍保留在普通候选池。
                this.tryReuseTemporaryFaultTransfers(
                        context, day, dayPlans, completedMachineCodes);
                // 同日历史交替先共用一份已释放资源快照预演，再重放确定的模具组合。
                this.tryReuseReleasedGroup(context, day, completedMachineCodes);
                for (String machineCode : dayMachines) {
                    if (!completedMachineCodes.contains(machineCode)) {
                        this.tryReuseMachine(context, day, machineCode, index, completedMachineCodes);
                    }
                }
                // 覆盖强制释放与普通历史复用，前段全部完成后才推进同侧下一段试验。
                this.tryReuseTrialChains(context, day, dayPlans);
                context.rebuildScheduledMachineCountMaps(shifts);
            }
        } finally {
            context.setCurrentScheduleDate(originalBusinessDate);
            // 指定提交可能回流调整原对象或派生副本；后续普通换活字块、新增不得消费这些来源。
            context.getNewSpecSkuList().removeIf(sku -> StringUtils.equals(
                    SkuScheduleSourceTypeEnum.DAY_PLAN_ADJUST.getCode(), sku.getSourceType())
                    || StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sku.getSourceType()));
            context.getMouldResourceContext().refreshAvailability(context);
            context.rebuildStructureSkuMapFromPending(context.getNewSpecSkuList());
        }
        this.recordUnresolvedTemporaryFaultTransfers(
                context, "前日交替计划没有可提交的目标机台，转入正常候选池");
        log.info("前次交替复用阶段完成, batchNo: {}, 已占用运行态机台数: {}, 剩余SKU: {}",
                context.getBatchNo(), completedMachineCodes.size(), context.getNewSpecSkuList().size());
    }

    /**
     * 按历史顺序推进试制量试连续交替，每次只消费真实完成的前段释放。
     * 进度由已提交结果关联推导，失败和预演恢复不会遗留额外完成标记。
     *
     * @param context 当前真实结果及有效历史关系
     * @param day 当前准备业务日
     * @param plans 已按历史顺序排列的计划
     */
    private void tryReuseTrialChains(LhScheduleContext context, DayScheduleContext day,
            List<LhMouldChangePlan> plans) {
        for (LhMouldChangePlan plan : plans) {
            if (!MouldChangeTypeEnum.containsAnyCode(plan.getChangeMouldType(),
                    MouldChangeTypeEnum.REGULAR.getCode(), MouldChangeTypeEnum.TYPE_BLOCK.getCode())
                    || (!ShiftEnum.MORNING_SHIFT.getCode().equals(plan.getClassIndex())
                    && !ShiftEnum.AFTERNOON_SHIFT.getCode().equals(plan.getClassIndex()))) {
                continue;
            }
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    plan.getAfterMaterialCode(), plan.getProductStatus());
            if (!context.getPreviousAlternateTrialSkuMap().containsKey(skuKey)
                    || context.getPreviousAlternateResultPlanMap().entrySet().stream()
                    .anyMatch(entry -> entry.getValue() == plan
                            && context.getScheduleResultList().contains(entry.getKey())
                            && ShiftFieldUtil.resolveScheduledQty(entry.getKey()) > 0)) {
                continue;
            }
            LhScheduleResult previous = context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(plan.getLhMachineCode(), result.getLhMachineCode()))
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0
                            && Objects.nonNull(result.getSpecEndTime()))
                    .max(Comparator.comparing(LhScheduleResult::getSpecEndTime)).orElse(null);
            LhMouldChangePlan previousPlan = context.getPreviousAlternateResultPlanMap().get(previous);
            if (Objects.isNull(previousPlan)
                    || PreviousAlternatePlanEligibilityService.planOrder().compare(previousPlan, plan) >= 0
                    || !StringUtils.equals(previous.getMaterialCode(), plan.getBeforeMaterialCode())
                    || !this.isTrialChainPredecessorCompleted(context, previous)) {
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(plan.getLhMachineCode());
            if (Objects.isNull(machine) || (StringUtils.isNotEmpty(machine.getCurrentMaterialCode())
                    && !StringUtils.equals(machine.getCurrentMaterialCode(), previous.getMaterialCode()))) {
                continue;
            }
            PreviousAlternatePlanReleaseEvent event = new PreviousAlternatePlanReleaseEvent();
            event.setPlan(plan);
            event.setMachineCode(plan.getLhMachineCode());
            event.setMaterialCode(previous.getMaterialCode());
            event.setProductStatus(previous.getProductStatus());
            LhShiftConfigVO plannedShift = this.resolvePreviousAlternatePlanShift(context, plan, plan.getPlanDate());
            event.setPlannedShiftStartTime(plannedShift.getShiftStartDateTime());
            event.setPlannedShiftEndTime(plannedShift.getShiftEndDateTime());
            event.setHandoffWindowEndTime(this.resolveHandoffWindowEnd(context));
            event.setOfflineTime(previous.getSpecEndTime());
            event.setCompletedStrictEndingReleaseTime(previous.getSpecEndTime());
            event.setOriginalMouldCodes(new LinkedHashSet<>(LhMouldCodeUtil.splitMouldCode(previous.getMouldCode())));
            this.freezeRetainedMouldCodes(context, event);
            Set<String> completed = new LinkedHashSet<>();
            this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
            this.traceAlternate(context, "历史指定试制量试连续承接",
                    String.format("工厂=%s, 批次=%s, 前段计划ID=%s, 计划ID=%s, 机台=%s, 前料=%s, 后料=%s, "
                                    + "状态=%s, 真实释放=%s, 成功=%s",
                            context.getFactoryCode(), context.getBatchNo(), previousPlan.getId(), plan.getId(),
                            plan.getLhMachineCode(), plan.getBeforeMaterialCode(), plan.getAfterMaterialCode(),
                            plan.getProductStatus(), LhScheduleTimeUtil.formatDateTime(event.getOfflineTime()),
                            completed.contains(plan.getLhMachineCode())));
        }
    }

    /**
     * 以前段共享合法目标和最终已提交量确认完成，部分成功不能触发后段交替。
     *
     * @param context 当前批次共享数量账本及真实结果
     * @param previous 精确侧别上的前段结果
     * @return 前段为试制量试且总目标已完成时返回true
     */
    private boolean isTrialChainPredecessorCompleted(LhScheduleContext context, LhScheduleResult previous) {
        String key = MonthPlanDateResolver.buildMaterialStatusKey(previous.getMaterialCode(), previous.getProductStatus());
        Integer target = context.getSkuProductionTargetQtyMap().get(key);
        if (!context.getPreviousAlternateTrialSkuMap().containsKey(key) || Objects.isNull(target) || target <= 0) {
            return false;
        }
        int scheduled = context.getScheduleResultList().stream()
                .filter(result -> StringUtils.equals(previous.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(previous.getProductStatus(), result.getProductStatus()))
                .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
        return scheduled >= target;
    }

    /**
     * 统一记录尚未由前日交替计划落实的故障迁移事件。
     *
     * @param context 排程上下文
     * @param defaultReason 当前阶段默认失败原因
     */
    private void recordUnresolvedTemporaryFaultTransfers(
            LhScheduleContext context, String defaultReason) {
        if (CollectionUtils.isEmpty(context.getContinuationTemporaryFaultTransferEventMap())) {
            return;
        }
        context.getContinuationTemporaryFaultTransferEventMap().values().stream()
                .filter(Objects::nonNull)
                .filter(event -> StringUtils.isEmpty(event.getTargetMachineCode()))
                .forEach(event -> continuationTemporaryFaultTransferService
                        .recordPreviousAlternateNotMatched(context, event,
                                StringUtils.defaultIfEmpty(event.getFailureReason(), defaultReason)));
    }

    /**
     * 优先按历史后物料关系为故障释放SKU尝试目标机台。
     *
     * @param context 排程上下文
     * @param day 当前业务日
     * @param eligiblePlanList 前日有效交替关系
     * @param completedMachineCodes 已由历史阶段落实的机台
     */
    private void tryReuseTemporaryFaultTransfers(LhScheduleContext context, DayScheduleContext day,
            List<LhMouldChangePlan> eligiblePlanList, Set<String> completedMachineCodes) {
        if (CollectionUtils.isEmpty(context.getContinuationTemporaryFaultTransferEventMap())
                || CollectionUtils.isEmpty(context.getNewSpecSkuList())
                || CollectionUtils.isEmpty(eligiblePlanList)) {
            return;
        }
        for (ContinuationTemporaryFaultTransferEvent event
                : context.getContinuationTemporaryFaultTransferEventMap().values()) {
            if (Objects.isNull(event) || StringUtils.isNotEmpty(event.getTargetMachineCode())) {
                continue;
            }
            List<SkuScheduleDTO> candidateSkuList = context.getNewSpecSkuList().stream()
                    .filter(Objects::nonNull)
                    .filter(sku -> !StructureSwitchCandidateScope.shouldDefer(context, sku))
                    .filter(sku -> StringUtils.equals(event.getMaterialCode(), sku.getMaterialCode()))
                    .filter(sku -> StringUtils.equals(StringUtils.trimToEmpty(event.getProductStatus()),
                            StringUtils.trimToEmpty(sku.getProductStatus())))
                    .filter(sku -> sku.getTemporaryFaultSourceMachineCodeSet()
                            .contains(event.getOriginalPhysicalMachineCode()))
                    .collect(Collectors.toList());
            if (CollectionUtils.isEmpty(candidateSkuList)) {
                event.setFailureReason("故障SKU已无待排余量或未进入候选池");
                continue;
            }
            List<LhMouldChangePlan> targetPlanList = eligiblePlanList.stream()
                    .filter(plan -> context.matchesPreviousAlternateAfterMaterial(
                            plan, event.getMaterialCode(), event.getProductStatus()))
                    .filter(plan -> StringUtils.isNotEmpty(plan.getLhMachineCode()))
                    .filter(plan -> !StringUtils.equals(event.getOriginalPhysicalMachineCode(),
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(plan.getLhMachineCode())))
                    .collect(Collectors.toList());
            if (CollectionUtils.isEmpty(targetPlanList)) {
                event.setFailureReason("前日交替计划后物料不存在当前故障SKU");
                continue;
            }
            for (LhMouldChangePlan plan : targetPlanList) {
                if (this.tryReuseTemporaryFaultMachine(
                        context, day, event, plan, candidateSkuList, completedMachineCodes)) {
                    break;
                }
            }
        }
    }

    /**
     * 在指定历史目标机台上复用完整新增时间轴和硬约束提交故障SKU。
     *
     * @param context 排程上下文
     * @param day 当前业务日
     * @param event 故障迁移事件
     * @param plan 命中的前日交替关系
     * @param candidateSkuList 同物料同状态候选
     * @param completedMachineCodes 已落实历史机台
     * @return 是否形成有效结果
     */
    private boolean tryReuseTemporaryFaultMachine(LhScheduleContext context, DayScheduleContext day,
            ContinuationTemporaryFaultTransferEvent event, LhMouldChangePlan plan,
            List<SkuScheduleDTO> candidateSkuList, Set<String> completedMachineCodes) {
        String machineCode = plan.getLhMachineCode();
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        if (Objects.isNull(machine) || completedMachineCodes.contains(machineCode)
                || !MachineStatusUtil.isEnabled(machine.getStatus())
                || context.isContinuousStopHoldMachine(machineCode)
                || (Objects.nonNull(machine.getEstimatedEndTime())
                && !machine.getEstimatedEndTime().before(day.getDayEndTime()))) {
            candidateSkuList.forEach(sku -> this.recordTrialFailure(
                    context, sku, plan, "历史目标机台当前不可用"));
            continuationTemporaryFaultTransferService.recordPreviousAlternateAttempt(
                    context, event, machineCode, false, null, "历史目标机台当前不可用");
            return false;
        }
        for (SkuScheduleDTO sku : candidateSkuList) {
            DailyNewSpecCandidate candidate = materialEligibilityService.resolvePreviousAlternateCandidate(
                    context, sku, day.getScheduleDate(), plan, machineCode);
            this.previousAlternatePlanEligibilityService.fillMachineDemand(
                    context, day.getScheduleDate(), candidate);
            MouldResourceAllocationResult mould = context.getMouldResourceContext().previewAllocate(
                    sku.getMaterialCode(), machineCode,
                    LhScheduleTimeUtil.resolveDayResourceReferenceTime(
                            context, day.getDayShifts().get(0).getWorkDate(), machine));
            String rejection = this.resolveRejection(context, candidate, mould, plan, Collections.emptyList());
            if (StringUtils.isNotEmpty(rejection)) {
                this.recordTrialFailure(context, sku, plan, rejection);
                continuationTemporaryFaultTransferService.recordPreviousAlternateAttempt(
                        context, event, machineCode, false, null, rejection);
                continue;
            }
            Set<LhScheduleResult> beforeResultSet = java.util.Collections.newSetFromMap(
                    new IdentityHashMap<LhScheduleResult, Boolean>(context.getScheduleResultList().size()));
            beforeResultSet.addAll(context.getScheduleResultList());
            day.setCurrentPhase(candidate.hasReason(DailyCandidateReason.EARLY_PRODUCTION)
                    ? DailySchedulePhase.EARLY_PRODUCTION
                    : DailySchedulePhase.NORMAL_RESOURCE_COMPETITION);
            boolean success = this.executeHistoricalCombination(context, day, candidate, machine, plan);
            LhScheduleResult transferResult = context.getScheduleResultList().stream()
                    .filter(result -> !beforeResultSet.contains(result))
                    .filter(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode()))
                    .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode()))
                    .findFirst().orElse(null);
            if (!success) {
                this.recordTrialFailure(context, sku, plan, candidate.getLastFailure());
            }
            String transferMode = Objects.nonNull(transferResult)
                    && StringUtils.equals("1", transferResult.getIsTypeBlock()) ? "换活字块" : "换模";
            continuationTemporaryFaultTransferService.recordPreviousAlternateAttempt(
                    context, event,
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                    success, success ? transferMode : null,
                    success ? null : StringUtils.defaultIfEmpty(candidate.getLastFailure(),
                            "本次时间轴或计划量无法落地"));
            if (success) {
                // 故障迁移实际使用历史目标机台时，同步登记本次承接的历史来源。
                this.bindPreviousAlternateResults(context, plan, beforeResultSet);
                context.getContinuationTemporaryFaultTransferEventMap().values().stream()
                        .filter(other -> Objects.nonNull(other)
                                && StringUtils.equals(event.getOriginalPhysicalMachineCode(),
                                other.getOriginalPhysicalMachineCode())
                                && StringUtils.equals(event.getMaterialCode(), other.getMaterialCode())
                                && StringUtils.equals(StringUtils.trimToEmpty(event.getProductStatus()),
                                StringUtils.trimToEmpty(other.getProductStatus())))
                        .forEach(other -> {
                            other.setPreviousAlternateMatched(true);
                            other.setPreviousAlternateMachineCode(plan.getLhMachineCode());
                            other.setTargetMachineCode(event.getTargetMachineCode());
                            other.setTransferMode(transferMode);
                            other.setFailureReason(null);
                        });
                if (Objects.nonNull(transferResult)) {
                    completedMachineCodes.add(transferResult.getLhMachineCode());
                } else {
                    completedMachineCodes.add(machineCode);
                }
                return true;
            }
            machine = context.getMachineScheduleMap().get(machineCode);
        }
        return false;
    }

    /**
     * 从全量启用机台构建剩余产能池，同时包含续作尾部和完全空闲机台。
     * @param context 续作完成后的实时上下文
     * @param shifts 本次窗口班次
     * @return 按真实释放时间和编码稳定排列的运行态机台编码
     */
    List<String> buildRemainingMachinePool(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        Date windowStart = shifts.get(0).getShiftStartDateTime();
        Date windowEnd = shifts.get(shifts.size() - 1).getShiftEndDateTime();
        return context.getMachineScheduleMap().values().stream().filter(Objects::nonNull)
                .filter(machine -> StringUtils.isNotEmpty(machine.getMachineCode()))
                .filter(machine -> MachineStatusUtil.isEnabled(machine.getStatus()))
                .filter(machine -> !context.isContinuousStopHoldMachine(machine.getMachineCode()))
                .filter(machine -> Objects.isNull(machine.getEstimatedEndTime())
                        || machine.getEstimatedEndTime().before(windowEnd))
                .sorted(Comparator.comparing((MachineScheduleDTO machine) ->
                        Objects.nonNull(machine.getEstimatedEndTime()) ? machine.getEstimatedEndTime() : windowStart)
                        .thenComparing(MachineScheduleDTO::getMachineCode))
                .map(MachineScheduleDTO::getMachineCode).collect(Collectors.toList());
    }

    /**
     * 同一机台按历史计划顺序逐条尝试，每次成功只消费实际声明的机台需求。
     * 空历史前料使用资格阶段的运行态匹配键，真实空机也可按明确指定关系承接。
     *
     * @param context 排程上下文
     * @param day 实际生产业务日
     * @param machineCode 当前机台
     * @param index 本批冻结的历史关系列表
     * @param completedMachines 已成功复用的运行态机台编码，不对物料全局去重
     */
    private void tryReuseMachine(LhScheduleContext context, DayScheduleContext day, String machineCode,
            Map<String, List<LhMouldChangePlan>> index, Set<String> completedMachines) {
        PreviousAlternatePlanReleaseEvent forcedEvent = context.getPreviousAlternateReleaseEventMap().get(machineCode);
        if (Objects.nonNull(forcedEvent)) {
            // 强制交替已在本日关联预检与提交阶段处理，禁止普通历史循环重复尝试。
            return;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        if (Objects.isNull(machine) || (Objects.nonNull(machine.getEstimatedEndTime())
                && !machine.getEstimatedEndTime().before(day.getDayEndTime()))) {
            return;
        }
        Date availableTime = Objects.nonNull(machine.getEstimatedEndTime())
                ? machine.getEstimatedEndTime() : day.getDayStartTime();
        String beforeMaterial = machine.getCurrentMaterialCode();
        List<LhMouldChangePlan> plans = index.get(
                this.previousAlternatePlanEligibilityService.buildKey(machineCode, beforeMaterial));
        if (CollectionUtils.isEmpty(plans)) {
            this.trace(context, day, machine, beforeMaterial, availableTime, null, 0, null, null, false,
                    StringUtils.isEmpty(beforeMaterial) ? "没有可识别的前物料" : "未匹配到前次交替关系");
            return;
        }
        int order = 0;
        for (LhMouldChangePlan plan : plans) {
            if (!StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, plan)
                    || !NewProductionDateAdmissionPolicy.isHistoricalDateAllowed(context, plan, day.getScheduleDate())) {
                continue;
            }
            order++;
            if (StringUtils.equals(beforeMaterial, plan.getAfterMaterialCode())) {
                this.trace(context, day, machine, beforeMaterial, availableTime, plan, order, null, null, false, "前后物料相同，无交替关系");
                continue;
            }
            List<SkuScheduleDTO> candidates = context.getPreviousAlternateNewSpecCandidates().stream().filter(Objects::nonNull)
                    .filter(sku -> !StructureSwitchCandidateScope.shouldDefer(context, sku))
                    .filter(sku -> context.matchesPreviousAlternateAfterMaterial(
                            plan, sku.getMaterialCode(), sku.getProductStatus()))
                    .collect(Collectors.toList());
            if (CollectionUtils.isEmpty(candidates)) {
                this.trace(context, day, machine, beforeMaterial, availableTime, plan, order, null, null, false, "历史后物料及产品状态不在本次待排范围");
            }
            for (SkuScheduleDTO sku : candidates) {
                DailyNewSpecCandidate candidate = materialEligibilityService.resolvePreviousAlternateCandidate(
                        context, sku, day.getScheduleDate(), plan, machineCode);
                this.previousAlternatePlanEligibilityService.fillMachineDemand(
                        context, day.getScheduleDate(), candidate);
                MouldResourceAllocationResult mould = context.getMouldResourceContext().previewAllocate(
                        sku.getMaterialCode(), machineCode,
                        LhScheduleTimeUtil.resolveDayResourceReferenceTime(
                                context, day.getDayShifts().get(0).getWorkDate(), machine));
                String rejection = this.resolveRejection(context, candidate, mould, plan, Collections.emptyList());
                boolean success = false;
                if (StringUtils.isEmpty(rejection)) {
                    // 只有通过准入的尝试才需要冻结已有结果，用于成功后的历史来源登记。
                    Set<LhScheduleResult> beforeResults = Collections.newSetFromMap(
                            new IdentityHashMap<LhScheduleResult, Boolean>(context.getScheduleResultList().size()));
                    beforeResults.addAll(context.getScheduleResultList());
                    day.setCurrentPhase(candidate.hasReason(DailyCandidateReason.EARLY_PRODUCTION)
                            ? DailySchedulePhase.EARLY_PRODUCTION : DailySchedulePhase.NORMAL_RESOURCE_COMPETITION);
                    // 普通历史复用也需将独立调整来源临时送入正式内核，阶段退出时统一隔离。
                    if (StringUtils.equals(SkuScheduleSourceTypeEnum.DAY_PLAN_ADJUST.getCode(), sku.getSourceType())
                            && context.getNewSpecSkuList().stream().noneMatch(pending -> pending == sku)) {
                        context.getNewSpecSkuList().add(sku);
                    }
                    success = this.executeHistoricalCombination(context, day, candidate, machine, plan);
                    rejection = success ? "无" : StringUtils.defaultIfEmpty(candidate.getLastFailure(), "本次时间轴或计划量无法落地");
                    if (success) {
                        // 普通历史复用与强制承接使用同一来源登记，失败尝试不留关联。
                        this.bindPreviousAlternateResults(context, plan, beforeResults);
                    }
                }
                if (!success) {
                    this.recordTrialFailure(context, sku, plan, rejection);
                }
                this.trace(context, day, machine, beforeMaterial, availableTime, plan, order, candidate, mould, success, rejection);
                if (success) {
                    // 单控整机可能生成左右侧两行；运行态编码用于去重，需求份数仍按物理机台计算。
                    for (ActiveMachineBinding binding : context.getPreScheduledMachineBindingList()) {
                        completedMachines.add(binding.getMachineCode());
                        if (StringUtils.isNotEmpty(binding.getPairMachineCode())) {
                            completedMachines.add(binding.getPairMachineCode());
                        }
                    }
                    return;
                }
                // 失败提交可能恢复Map，下一关系必须重新取得权威机台对象。
                machine = context.getMachineScheduleMap().get(machineCode);
            }
        }
    }

    /**
     * 关联交替在同一资源状态中预检，强制下机已完成，失败关系不会恢复旧续作。
     * 较早承接会改变历史事件字段，组预演结束后须连同资源恢复，再重放正式组合。
     *
     * @param context 排程上下文
     * @param day 当前业务日
     * @param completed 已提交的机台
     */
    private void tryReuseReleasedGroup(LhScheduleContext context, DayScheduleContext day, Set<String> completed) {
        List<PreviousAlternatePlanReleaseEvent> events = context.getPreviousAlternateReleaseEventMap().values().stream()
                .filter(event -> StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, event.getPlan()))
                .filter(event -> !event.isSupplementalReleasePending() && !event.isSharedEmbryoEndingPending())
                .filter(event -> !StructureSwitchCandidateScope.shouldDefer(context,
                        context.getStructureSwitchCandidateSkuMap().get(MonthPlanDateResolver.buildMaterialStatusKey(
                                event.getPlan().getAfterMaterialCode(), event.getPlan().getProductStatus()))))
                .filter(event -> !context.isTimedMachineOffLoadPreview()
                        || context.getNewSpecMachineResourceScopeCodeSet().contains(event.getMachineCode()))
                .filter(event -> !completed.contains(event.getMachineCode()))
                .filter(event -> NewProductionDateAdmissionPolicy.isHistoricalDateAllowed(
                        context, event.getPlan(), day.getScheduleDate()))
                .filter(event -> event.getOfflineTime().before(day.getDayEndTime()))
                .sorted(this.resolveReleasedHandoffOrder(context))
                .collect(Collectors.toList());
        if (events.isEmpty()) {
            return;
        }
        this.prioritizeSupplyHandoffs(context, events);
        Map<Long, MachineCleaningWindowDTO> cleaningSources = this.findReceiverCleaningSources(context, events);
        if (context.isTimedMachineOffLoadPreview()) {
            // 外层已捕获整批快照，负荷只需要原关联预演的成功事实，不再恢复并重放同一组。
            boolean originalPreview = context.isPreviousAlternateGroupPreview();
            try {
                context.setPreviousAlternateGroupPreview(true);
                this.visitReleasedHandoffs(context, events, cleaningSources,
                        event -> this.reuseWithEarlierFirstShift(context, day, event, completed));
            } finally {
                context.setPreviousAlternateGroupPreview(originalPreview);
            }
            return;
        }
        List<SkuScheduleDTO> sources = new ArrayList<SkuScheduleDTO>(context.getPreviousAlternateNewSpecCandidates());
        sources.addAll(context.getContinuousSkuList());
        TimedMachineOffPreviewSnapshot snapshot = new TimedMachineOffPreviewSnapshot(context, sources);
        Set<String> previewCompleted = new LinkedHashSet<String>(completed);
        Map<String, List<String>> chosenMoulds = new LinkedHashMap<String, List<String>>(events.size());
        Map<LhMouldChangePlan, PreviousAlternateExecutionPlan> chosenExecutions = new IdentityHashMap<>();
        Map<LhMouldChangePlan, PreviousAlternateExecutionPlan> originalExecutions = new IdentityHashMap<>();
        events.forEach(event -> originalExecutions.put(event.getPlan(), event.getExecutionPlan()));
        boolean originalPreview = context.isPreviousAlternateGroupPreview();
        try {
            context.setPreviousAlternateGroupPreview(true);
            this.visitReleasedHandoffs(context, events, cleaningSources,
                    event -> this.reuseWithEarlierFirstShift(context, day, event, previewCompleted));
            context.getPreviousAlternateResultPlanMap().forEach((result, plan) -> {
                if (!completed.contains(result.getLhMachineCode())) {
                    chosenMoulds.put(result.getLhMachineCode(), new ArrayList<String>(
                            LhMouldCodeUtil.splitMouldCode(result.getMouldCode())));
                    PreviousAlternatePlanReleaseEvent selectedEvent = context.getPreviousAlternateReleaseEventMap()
                            .get(result.getLhMachineCode());
                    if (selectedEvent != null && selectedEvent.getPlan() == plan
                            && selectedEvent.getExecutionPlan() != null) {
                        chosenExecutions.put(plan, selectedEvent.getExecutionPlan());
                    }
                }
            });
        } finally {
            snapshot.restore(context);
            context.setPreviousAlternateGroupPreview(originalPreview);
        }
        try {
            context.getPreviousAlternatePlannedMouldMap().putAll(chosenMoulds);
            this.visitReleasedHandoffs(context, events, cleaningSources, event -> {
                if (chosenExecutions.containsKey(event.getPlan())) {
                    event.setExecutionPlan(chosenExecutions.get(event.getPlan()));
                }
                this.reuseWithEarlierFirstShift(context, day, event, completed);
            });
        } finally {
            context.getPreviousAlternatePlannedMouldMap().clear();
            // 重放失败只撤销该任务的候选决定，已经兑现的动作留给清洗与结果后处理。
            for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
                if (!completed.contains(event.getMachineCode()) && originalExecutions.containsKey(event.getPlan())) {
                    event.setExecutionPlan(originalExecutions.get(event.getPlan()));
                }
            }
        }
    }

    /**
     * 找出同组内依赖另一台机当日换料卸模的收尾接收计划，供预演和正式提交共用。
     *
     * @param context 已冻结历史计划和清洗来源的上下文
     * @param events 本轮已通过资格过滤的交替事件
     * @return 接收计划主键与待确认离机的精确清洗来源
     */
    private Map<Long, MachineCleaningWindowDTO> findReceiverCleaningSources(LhScheduleContext context,
            List<PreviousAlternatePlanReleaseEvent> events) {
        if (events.size() < 2 || context.getCleaningPlanRuntimeState().getSourceWindowMap().isEmpty()) {
            return Collections.emptyMap();
        }
        Set<String> materials = HistoricalMouldCleaningTransferSupport.sources(context)
                .map(MachineCleaningWindowDTO::getSourceMaterialCode).collect(Collectors.toSet());
        if (materials.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, LhMouldChangePlan> plans = new LinkedHashMap<>();
        events.forEach(event -> plans.put(event.getPlan().getId(), event.getPlan()));
        Map<Long, MachineCleaningWindowDTO> dependencies = new LinkedHashMap<>();
        for (PreviousAlternatePlanReleaseEvent event : events) {
            LhMouldChangePlan receiver = event.getPlan();
            if (event.getCompletedStrictEndingReleaseTime() == null || event.getActualActionPlan() == null
                    || !MouldChangeTypeEnum.REGULAR.getCode().equals(event.getActualActionPlan().getChangeMouldType())
                    || !materials.contains(receiver.getAfterMaterialCode())) {
                continue;
            }
            MachineCleaningWindowDTO window = HistoricalMouldCleaningTransferSupport.resolveReceivingSource(
                    context, receiver);
            if (window == null || window.getHistoricalSourceChangePlanId() == null) {
                continue;
            }
            LhMouldChangePlan source = plans.get(window.getHistoricalSourceChangePlanId());
            if (source != null && LhScheduleTimeUtil.isSameDay(source.getPlanDate(), receiver.getPlanDate())
                    && !LhSingleControlMachineUtil.resolvePhysicalMachineCode(source.getLhMachineCode()).equals(
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(receiver.getLhMachineCode()))
                    && StringUtils.equals(window.getSourceProductStatus(), receiver.getProductStatus())
                    && !HistoricalMouldCleaningTransferSupport.isDetached(context, window)) {
                dependencies.put(receiver.getId(), window);
            }
        }
        return dependencies;
    }

    /**
     * 按原顺序尝试历史承接，遇到待卸原模时暂存接收计划，来源尝试后以本阶段真实离机事实放行。
     *
     * @param context 当前预演或正式重放的资源上下文
     * @param events 按既有业务优先级排列的事件
     * @param dependencies 精确接收计划与离机喷砂来源
     * @param attempt 保留本阶段原有快照、数量与额度处理的承接动作
     */
    private void visitReleasedHandoffs(LhScheduleContext context, List<PreviousAlternatePlanReleaseEvent> events,
            Map<Long, MachineCleaningWindowDTO> dependencies, Consumer<PreviousAlternatePlanReleaseEvent> attempt) {
        if (dependencies.isEmpty()) {
            events.forEach(attempt);
            return;
        }
        Deque<PreviousAlternatePlanReleaseEvent> remaining = new ArrayDeque<>(events);
        Map<Long, List<PreviousAlternatePlanReleaseEvent>> waiting = new LinkedHashMap<>();
        while (!remaining.isEmpty()) {
            PreviousAlternatePlanReleaseEvent event = remaining.removeFirst();
            Long id = event.getPlan().getId();
            MachineCleaningWindowDTO source = dependencies.get(id);
            if (source != null && !HistoricalMouldCleaningTransferSupport.isDetached(context, source)) {
                waiting.computeIfAbsent(source.getHistoricalSourceChangePlanId(), key -> new ArrayList<>()).add(event);
                this.traceAlternate(context, "历史接收等待喷砂旧模离机", String.format(
                        "工厂=%s, 批次=%s, 来源计划=%s, 接收计划=%s, 机台=%s, 后料=%s, 模具=%s",
                        context.getFactoryCode(), context.getBatchNo(), source.getHistoricalSourceChangePlanId(),
                        id, event.getMachineCode(), event.getPlan().getAfterMaterialCode(), source.getMouldCode()));
                continue;
            }
            attempt.accept(event);
            List<PreviousAlternatePlanReleaseEvent> receivers = waiting.remove(id);
            if (receivers != null) {
                // 同源竞争保留原候选顺序；来源失败时再次校验仍不放行，其他机台继续尝试。
                for (int index = receivers.size() - 1; index >= 0; index--) {
                    remaining.addFirst(receivers.get(index));
                }
            }
        }
    }

    /**
     * 在等结果结构的指定交替只占次班时，回到相同资源时点比较首班组合。
     * 两台必须分别兑现首班和原指定班次，任一失败恢复原方案。
     *
     * @param context 当前资源与数量账本
     * @param day 指定交替的准备日
     * @param event 原历史交替事件
     * @param completed 已完成的运行机台
     */
    private void reuseWithEarlierFirstShift(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, Set<String> completed) {
        String key = MonthPlanDateResolver.buildMaterialStatusKey(event.getPlan().getAfterMaterialCode(),
                event.getPlan().getProductStatus());
        SkuScheduleDTO sku = context.getStructureSwitchCandidateSkuMap().get(key);
        CxEmbryoLhTime source = context.getStructureSwitchCandidateSourceMap().get(key);
        StructureSwitchFirstShiftDecision decision = source != null && Objects.equals(1, source.getIsWaitNotify())
                ? StructureSwitchFirstShiftPolicy.resolve(context, source, sku, event.getMachineCode()) : null;
        LhShiftConfigVO first = decision == null ? null : decision.getFirstShift();
        if (first == null || day.getDayShifts().stream().noneMatch(shift -> shift.getShiftIndex().equals(first.getShiftIndex())) || completed.contains(event.getMachineCode())
                || context.getScheduleResultList().stream().anyMatch(row ->
                Objects.equals(row.getStructureName(), sku.getStructureName())
                        && hasShiftQuantity(row, first))) {
            this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
            return;
        }
        LhShiftConfigVO next = StructureSwitchSchedulingPolicy.nextShift(context, first.getShiftStartDateTime());
        if (next == null) {
            this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
            return;
        }
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getPreviousAlternateNewSpecCandidates());
        sources.addAll(context.getContinuousSkuList());
        sources.add(sku);
        Set<String> originalCompleted = new LinkedHashSet<>(completed);
        TimedMachineOffPreviewSnapshot before = new TimedMachineOffPreviewSnapshot(context, sources);
        this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
        if (!completed.contains(event.getMachineCode()) || !this.hasDesignatedQuantity(context, event, next)
                || this.hasDesignatedQuantity(context, event, first)) {
            return;
        }
        TimedMachineOffPreviewSnapshot baseline = new TimedMachineOffPreviewSnapshot(context, sources);
        Set<String> baselineCompleted = new LinkedHashSet<>(completed);
        boolean firstDayPair = day.isFirstScheduleDay() && day.contains(next.getShiftStartDateTime());
        boolean accepted = false;
        try {
            Set<String> attempted = new LinkedHashSet<>();
            int previousCount;
            do {
                previousCount = attempted.size();
                before.restore(context);
                completed.clear();
                completed.addAll(originalCompleted);
                String earlier = structureSwitchSchedulingService.commitEarlierFirstShift(
                        context, day, first, sku, event, attempted);
                if (earlier != null) {
                    this.tryReuseReleasedMachineAcrossDays(context, day, event, completed);
                    accepted = completed.contains(event.getMachineCode()) && this.hasDesignatedQuantity(context, event, next)
                            && (!firstDayPair || (this.hasJointQuantity(context, key, earlier, first)
                            && this.hasJointQuantity(context, key, earlier, next)));
                    if (accepted) {
                        this.traceAlternate(context, "结构首班与指定次班联合承接", String.format(
                                "批次=%s, 来源=%s, 物料=%s, 首班=%s, 首台=%s, 指定机台=%s, 计划ID=%s",
                                context.getBatchNo(), source.getId(), key, first.getShiftIndex(), earlier,
                                event.getMachineCode(), event.getPlan().getId()));
                    }
                }
                if (!accepted) {
                    log.info("结构切换首班联合试排未兑现, batchNo={}, sku={}, firstShift={}, designated={}, "
                                    + "attempted={}, reason={}", context.getBatchNo(), key, first.getShiftIndex(),
                            event.getMachineCode(), attempted, earlier != null ? "复核未同时兑现替代机首、次班及原指定机次班正量"
                                    : context.getStructureSwitchFailureReasonMap().getOrDefault(key, "无其他可参加首班试排的物理机"));
                }
            } while (firstDayPair && !accepted && attempted.size() > previousCount);
        } finally {
            if (!accepted) {
                baseline.restore(context);
                completed.clear();
                completed.addAll(baselineCompleted);
                log.info("结构首班联合承接未兑现，恢复指定方案, 批次={}, 物料={}, 指定机台={}",
                        context.getBatchNo(), key, event.getMachineCode());
            }
        }
    }

    /**
     * 核对联合替代机在指定班次实际保留的同物料状态正量。
     *
     * @param context 指定机重试后的完整结果
     * @param skuKey 物料状态业务键
     * @param machineCode 替代机台
     * @param shift 待兑现的班次
     * @return 实际保留正量时为真
     */
    private boolean hasJointQuantity(LhScheduleContext context, String skuKey, String machineCode,
            LhShiftConfigVO shift) {
        return context.getScheduleResultList().stream().anyMatch(row -> machineCode.equals(row.getLhMachineCode())
                && skuKey.equals(MonthPlanDateResolver.buildMaterialStatusKey(row.getMaterialCode(), row.getProductStatus()))
                && hasShiftQuantity(row, shift));
    }

    /**
     * 判断原指定来源在目标班是否具有实际计划量。
     *
     * @param context 本轮结果与来源
     * @param event 精确交替事件
     * @param shift 需要兑现的班次
     * @return 原机原计划是否已兑现
     */
    private boolean hasDesignatedQuantity(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event,
            LhShiftConfigVO shift) {
        return context.getScheduleResultList().stream().anyMatch(row ->
                context.getPreviousAlternateResultPlanMap().get(row) == event.getPlan()
                        && event.getMachineCode().equals(row.getLhMachineCode()) && hasShiftQuantity(row, shift));
    }

    /**
     * 判断班次是否存在含首检在内的正量。
     *
     * @param row 实际排程结果
     * @param shift 待核实班次
     * @return 班次计划量是否为正
     */
    private static boolean hasShiftQuantity(LhScheduleResult row, LhShiftConfigVO shift) {
        Integer quantity = ShiftFieldUtil.getShiftPlanQty(row, shift.getShiftIndex());
        return quantity != null && quantity > 0;
    }

    /**
     * 为已完成试制前料的同机正规后段恢复精确历史来源。
     *
     * @param context 当前前段的结果及共享目标
     * @param plan 候选历史后段
     * @return 合法局部释放事件，无衔接关系时为空
     */
    PreviousAlternatePlanReleaseEvent completedTrialHandoff(LhScheduleContext context, LhMouldChangePlan plan) {
        if (!TrialStatusEnum.FORMAL.getCode().equals(plan.getProductStatus())) {
            return null;
        }
        LhScheduleResult previous = context.getScheduleResultList().stream()
                .filter(row -> plan.getLhMachineCode().equals(row.getLhMachineCode())
                        && row.getSpecEndTime() != null && ShiftFieldUtil.resolveScheduledQty(row) > 0)
                .max(Comparator.comparing(LhScheduleResult::getSpecEndTime)).orElse(null);
        LhMouldChangePlan prior = context.getPreviousAlternateResultPlanMap().get(previous);
        return prior != null && previous.getMaterialCode().equals(plan.getBeforeMaterialCode())
                && PreviousAlternatePlanEligibilityService.planOrder().compare(prior, plan) < 0
                && this.isTrialChainPredecessorCompleted(context, previous)
                ? this.createFormalChainEvent(context, plan, previous) : null;
    }

    /**
     * 在原历史事件位置内按SKU优先级整理共享供胚名额的指定后料。
     * 同历史业务日、释放分组及真实释放时刻才允许换位，其他事件保持原位置。
     * 该顺序同时用于时间下机负荷预演、关联预演和正式提交，不改写前料及释放账本。
     *
     * @param context 已确定释放事实的本轮上下文
     * @param events 按原释放规则排序的可承接历史事件，原位更新局部顺序
     */
    private void prioritizeSupplyHandoffs(LhScheduleContext context,
            List<PreviousAlternatePlanReleaseEvent> events) {
        if (!StructureSwitchSchedulingPolicy.isEnabled(context) || events.size() < 2) {
            return;
        }
        List<SkuScheduleDTO> sources = context.getPreviousAlternateNewSpecCandidates();
        sources.addAll(context.getContinuousSkuList());
        Map<PreviousAlternatePlanReleaseEvent, SkuScheduleDTO> eventSkus = new IdentityHashMap<>(events.size());
        Map<String, List<Integer>> positionsByGroup = new LinkedHashMap<>();
        for (int index = 0; index < events.size(); index++) {
            PreviousAlternatePlanReleaseEvent event = events.get(index);
            SkuScheduleDTO sku = sources.stream().filter(Objects::nonNull)
                    .filter(source -> context.matchesPreviousAlternateAfterMaterial(event.getPlan(),
                            source.getMaterialCode(), source.getProductStatus()))
                    .findFirst().orElse(null);
            String groupKey = this.resolveSupplyHandoffGroup(context, event, sku);
            if (Objects.nonNull(groupKey)) {
                eventSkus.put(event, sku);
                positionsByGroup.computeIfAbsent(groupKey, key -> new ArrayList<>()).add(index);
            }
        }
        positionsByGroup.forEach((groupKey, positions) -> {
            if (positions.size() < 2) {
                return;
            }
            List<SkuScheduleDTO> orderedSkus = positions.stream().map(events::get)
                    .map(eventSkus::get).collect(Collectors.toList());
            // 只读日期池排序不回写共享SKU名次，避免影响前置分摊及后续全局排序快照。
            strategyFactory.getSkuPriorityStrategy().sortNewSpecPoolByPriority(context, orderedSkus);
            Map<SkuScheduleDTO, Integer> ranks = new IdentityHashMap<>(orderedSkus.size());
            for (int index = 0; index < orderedSkus.size(); index++) {
                ranks.putIfAbsent(orderedSkus.get(index), index);
            }
            List<PreviousAlternatePlanReleaseEvent> orderedEvents = positions.stream().map(events::get)
                    .sorted(Comparator.comparingInt(event -> ranks.get(eventSkus.get(event))))
                    .collect(Collectors.toList());
            for (int index = 0; index < positions.size(); index++) {
                events.set(positions.get(index), orderedEvents.get(index));
            }
            this.traceAlternate(context, "历史指定后料供胚名额竞争顺序",
                    String.format("工厂=%s, 批次=%s, 分组=%s, 原事件位置=%s, 后料顺序=%s",
                            context.getFactoryCode(), context.getBatchNo(), groupKey, positions,
                            orderedEvents.stream().map(event -> event.getMachineCode() + "/"
                                    + event.getPlan().getAfterMaterialCode() + "/"
                                    + event.getPlan().getProductStatus() + "/计划" + event.getPlan().getId())
                                    .collect(Collectors.toList())));
        });
    }

    /**
     * 解析局部供胚竞争组，原历史释放分组和真实释放时刻均作为不可跨越的边界。
     * 来源只读复用独立结构切换或普通供胚新增名额规则，不建立新的资格或数量账本。
     *
     * @param context 本轮供胚来源及已确认释放状态
     * @param event 指定机台的原历史事件
     * @param sku 与事件精确匹配的后料来源，缺失时不调整顺序
     * @return 局部竞争组标识；没有有效来源时返回null
     */
    private String resolveSupplyHandoffGroup(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return null;
        }
        CxEmbryoLhTime source = StructureSwitchSchedulingPolicy.resolveSource(context, sku);
        if (Objects.isNull(source)) {
            source = EmbryoSupplyNewMachineLimitPolicy.resolveSource(context, sku);
        }
        if (Objects.isNull(source) || Objects.isNull(source.getId())
                || Objects.isNull(source.getEarliestLhTime())) {
            return null;
        }
        return source.getId() + "|" + LhScheduleTimeUtil.clearTime(event.getPlan().getPlanDate()).getTime()
                + "|" + this.resolveReleasedHandoffPriority(context, event)
                + "|" + event.getOfflineTime().getTime();
    }

    /**
     * 保留历史业务日优先级，同日固定后料按真实释放先后申请资源，普通时间下机后料随后承接。
     *
     * @param context 当前已确认的释放状态
     * @return 预演及正式提交共用的稳定比较器
     */
    private Comparator<PreviousAlternatePlanReleaseEvent> resolveReleasedHandoffOrder(LhScheduleContext context) {
        return Comparator.comparing((PreviousAlternatePlanReleaseEvent event) ->
                        LhScheduleTimeUtil.clearTime(event.getPlan().getPlanDate()))
                .thenComparingInt(event -> this.resolveReleasedHandoffPriority(context, event))
                .thenComparing(event -> this.resolveReleasedHandoffPriority(context, event) == 0
                                ? event.getOfflineTime() : null,
                        Comparator.nullsLast(Comparator.<Date>naturalOrder()))
                .thenComparing(PreviousAlternatePlanReleaseEvent::getPlan,
                        PreviousAlternatePlanEligibilityService.planOrder());
    }

    /**
     * 同一历史业务日内，已固定释放的后料先申请资源，可继续前料生产的普通时间下机后料随后承接。
     * 预演和正式提交共用此分组，固定组按真实释放时刻排序，同刻及时间请求组继续使用历史顺序。
     *
     * @param context 已选时间下机请求及固定余量收尾结果
     * @param event 当前历史承接关系
     * @return 历史原模喷砂节点及其他固定交接为 0，可调整时间下机为 1
     */
    private int resolveReleasedHandoffPriority(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event) {
        if (this.isHistoricalSandBlastHandoff(context, event)) {
            return 0;
        }
        String physicalCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(event.getMachineCode());
        return context.getTimedMachineOffRequests().stream()
                .flatMap(request -> request.getProfile().getOriginals().stream())
                .filter(result -> !context.getContinuationSurplusEndingAllocatedResults().contains(result))
                .anyMatch(result -> StringUtils.equals(physicalCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                        && context.getTimedMachineOffDecisionMap().containsKey(result)) ? 1 : 0;
    }

    /**
     * 判断正式释放是否已赶在同侧历史指定班次和保留喷砂之前。
     *
     * @param context 当前历史联合尝试的喷砂来源
     * @param event 正在排序或准备的历史交替
     * @return 此次时间下机可按固定历史交接申请资源时为真
     */
    private boolean isHistoricalSandBlastHandoff(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event) {
        MachineCleaningWindowDTO window = context.getCleaningPlanRuntimeState().getRetainedTypeBlockSandBlasts()
                .get(event.getMachineCode());
        if (window == null || event.getConfirmedTimedHandoffWindowEndTime() == null
                || event.getPlannedShiftStartTime() == null) {
            return false;
        }
        Date historicalStart = event.getPlannedShiftStartTime();
        Date boundary = window.getCleanStartTime().before(historicalStart) ? window.getCleanStartTime() : historicalStart;
        return boundary.equals(event.getOfflineTime());
    }

    /**
     * 为本次成功提交的新结果登记历史来源及场景，覆盖整机拆分结果并隔离单侧历史动作。
     * 独立历史试制量试成对提交时分别登记两侧有效关系，其他配对侧仍只补前料展示来源。
     *
     * @param context 排程上下文，关联随既有尝试快照恢复
     * @param plan 本次实际承接的历史计划
     * @param beforeResults 尝试前的结果对象集合，按对象身份排除已有结果
     */
    void bindPreviousAlternateResults(LhScheduleContext context, LhMouldChangePlan plan,
            Set<LhScheduleResult> beforeResults) {
        String machineCode = plan.getLhMachineCode();
        boolean wholeMachine = StringUtils.equals(machineCode,
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode));
        context.getScheduleResultList().stream()
                .filter(result -> !beforeResults.contains(result))
                .filter(result -> context.matchesPreviousAlternateAfterMaterial(
                        plan, result.getMaterialCode(), result.getProductStatus()))
                .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode())
                        || (wholeMachine && StringUtils.equals(machineCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))))
                .forEach(result -> {
                    context.getPreviousAlternateResultPlanMap().put(result, plan);
                    this.freezeCommittedMouldAction(context, plan, result);
                    StructureEndingContinuationPolicy.recordHistoricalCommit(context, plan, result);
                    ScheduleResultSceneTypeSupport.assign(result, LhScheduleSceneTypeEnum.PREVIOUS_ALTERNATE);
                    PreviousAlternateStructureLimitExemptionPolicy.logCommittedStatistics(context, plan, result);
                });
        this.bindPairedBeforeMaterialSources(context, plan, beforeResults);
        this.bindPairedTrialResults(context, plan, beforeResults);
        this.bindCrossMachineTransferResults(context, plan, beforeResults);
    }

    /**
     * 在正量结果已正式关联后冻结真实动作，防止重放沿用时间轴回退前的旧类型。
     *
     * @param context 当前上下文
     * @param plan 实际来源历史计划
     * @param result 本次新提交结果
     */
    private void freezeCommittedMouldAction(LhScheduleContext context, LhMouldChangePlan plan, LhScheduleResult result) {
        PreviousAlternatePlanReleaseEvent event = context.getActivePreviousAlternateEvent();
        if (event == null || event.getPlan() != plan || !StringUtils.equals(event.getMachineCode(), result.getLhMachineCode())
                || result.getMouldChangeStartTime() == null || ShiftFieldUtil.resolveScheduledQty(result) <= 0) {
            return;
        }
        String actionType = "1".equals(result.getIsTypeBlock())
                ? MouldChangeTypeEnum.TYPE_BLOCK.getCode() : MouldChangeTypeEnum.REGULAR.getCode();
        PreviousAlternateActionPlan action = PreviousAlternateActionPlan.resolve(context, event)
                .withActionType(actionType, "本次完整时间轴及实际模具确认动作");
        PreviousAlternateExecutionPlan execution = event.getExecutionPlan();
        Set<String> actualMoulds = LhMouldCodeUtil.splitMouldCode(result.getMouldCode());
        boolean parallel = execution != null && execution.getParallelCleaningSourceId() != null
                && MouldChangeTypeEnum.REGULAR.getCode().equals(actionType)
                && actualMoulds.equals(new LinkedHashSet<>(execution.getMouldCodes()));
        long start = result.getMouldChangeStartTime().getTime();
        event.setExecutionPlan(new PreviousAlternateExecutionPlan(action, new ArrayList<>(actualMoulds),
                parallel ? Math.max(start, execution.getResourceReadyTime()) : start,
                parallel ? execution.getParallelCleaningSourceId() : null));
    }

    /**
     * 为没有活动释放事件的历史组合传递普通结构上限身份，预演与提交使用同一源计划。
     * 失败或异常时只恢复调用身份，资源与结果仍由原提交快照负责恢复。
     *
     * @param context 当前排程上下文
     * @param day 当前业务日
     * @param candidate 已通过历史资格的后料候选
     * @param machine 历史计划指定的机台
     * @param plan 本轮有效历史源计划
     * @return 是否形成有效排产结果
     */
    private boolean executeHistoricalCombination(LhScheduleContext context, DayScheduleContext day,
            DailyNewSpecCandidate candidate, MachineScheduleDTO machine, LhMouldChangePlan plan) {
        try (MouldSelectionPolicy.Scope mouldSourceScope = MouldSelectionPolicy.sourceScope(context, plan);
             LhShiftRemarkRuntime.Scope remarkScope = context.getShiftRemarkRuntime().openScope(
                candidate.getSku(), machine.getMachineCode());
                PreviousAlternateStructureLimitExemptionPolicy.Scope scope =
                     PreviousAlternateStructureLimitExemptionPolicy.openScope(
                             context, candidate.getSku(), plan, machine.getMachineCode())) {
            boolean success = newSpecProductionStrategy.executeSpecifiedMachine(context, day, candidate, machine,
                    strategyFactory.getMachineMatchStrategy(), strategyFactory.getMouldChangeBalanceStrategy(),
                    strategyFactory.getFirstInspectionBalanceStrategy(), strategyFactory.getCapacityCalculateStrategy());
            context.getShiftRemarkRuntime().retainHistorical(plan, remarkScope.freeze());
            return success;
        }
    }

    /**
     * 为原模跨机整机承接的配对侧登记本侧历史来源，普通正规整机也必须完整对账。
     * 只接受本次实际新增的正量和精确原模组，不补造结果或放宽配对排产约束。
     *
     * @param context 本次正式提交后的上下文
     * @param plan 触发整机动作的历史计划
     * @param beforeResults 提交前已有结果身份
     */
    private void bindCrossMachineTransferResults(LhScheduleContext context, LhMouldChangePlan plan,
            Set<LhScheduleResult> beforeResults) {
        SprayMouldCrossMachineTransfer transfer = context.getCleaningPlanRuntimeState()
                .getCrossMachineTransferTargets().get(plan.getLhMachineCode());
        if (transfer == null || transfer.getTargets().get(plan.getLhMachineCode()) != plan) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            LhMouldChangePlan sidePlan = transfer.getTargets().get(result.getLhMachineCode());
            if (sidePlan == null || beforeResults.contains(result) || ShiftFieldUtil.resolveScheduledQty(result) <= 0
                    || !context.matchesPreviousAlternateAfterMaterial(sidePlan, result.getMaterialCode(), result.getProductStatus())
                    || !transfer.getTargetMoulds().get(result.getLhMachineCode()).equals(
                    LhMouldCodeUtil.splitMouldCode(result.getMouldCode()))
                    || context.getPreviousAlternateResultPlanMap().get(result) == sidePlan) {
                continue;
            }
            context.getPreviousAlternateResultPlanMap().put(result, sidePlan);
            this.freezeCommittedMouldAction(context, sidePlan, result);
            StructureEndingContinuationPolicy.recordHistoricalCommit(context, sidePlan, result);
            ScheduleResultSceneTypeSupport.assign(result, LhScheduleSceneTypeEnum.PREVIOUS_ALTERNATE);
        }
    }

    /**
     * 将独立历史试制量试整机提交的配对结果关联到其本侧指令并标记历史场景。
     * 配对关联继续供原有续排与完成判定共用。
     *
     * @param context 已正式提交两侧结果的上下文
     * @param plan 触发整机提交的历史计划
     * @param beforeResults 尝试前的结果身份集合
     */
    private void bindPairedTrialResults(LhScheduleContext context, LhMouldChangePlan plan,
            Set<LhScheduleResult> beforeResults) {
        String pairMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(plan.getLhMachineCode());
        context.getScheduleResultList().stream()
                .filter(result -> !beforeResults.contains(result))
                .filter(result -> StringUtils.equals(pairMachineCode, result.getLhMachineCode()))
                .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                .forEach(result -> {
                    SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
                    if (Objects.isNull(sourceSku) || !StringUtils.equals(
                            SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sourceSku.getSourceType())
                            || !LhSingleControlMachineUtil.isWholeMachineGranularitySku(
                            context, sourceSku, result.getLhMachineCode())) {
                        return;
                    }
                    LhMouldChangePlan pairPlan = LhSingleControlMachineUtil.resolvePairedPreviousAlternatePlan(
                            context, sourceSku, plan);
                    if (Objects.nonNull(pairPlan)) {
                        context.getPreviousAlternateResultPlanMap().put(result, pairPlan);
                        StructureEndingContinuationPolicy.recordHistoricalCommit(context, pairPlan, result);
                        ScheduleResultSceneTypeSupport.assign(result, LhScheduleSceneTypeEnum.PREVIOUS_ALTERNATE);
                        log.info("历史指定试制量试成对来源登记, factoryCode: {}, batchNo: {}, materialCode: {}, "
                                        + "productStatus: {}, machineCode: {}, planId: {}, triggerPlanId: {}",
                                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                                sourceSku.getProductStatus(), result.getLhMachineCode(), pairPlan.getId(), plan.getId());
                    }
                });
    }

    /**
     * 为同次成功提交的配对侧首次换模冻结本侧历史前料，避免回退到MES第三种在机物料。
     * 只补展示来源；历史动作、配额、结构保护及释放资格仍以原正式来源映射为准。
     *
     * @param context 本次结果及前日有效历史关系
     * @param plan 成功承接的来源侧历史计划
     * @param beforeResults 本次尝试前的结果对象集合
     */
    private void bindPairedBeforeMaterialSources(LhScheduleContext context, LhMouldChangePlan plan,
            Set<LhScheduleResult> beforeResults) {
        String pairedMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(plan.getLhMachineCode());
        if (StringUtils.isBlank(pairedMachineCode)
                || context.getEligiblePreviousAlternatePlans().stream().noneMatch(eligible -> eligible == plan)
                || beforeResults.stream().anyMatch(result -> this.isPositiveMouldChangeResult(result)
                && StringUtils.equals(pairedMachineCode, result.getLhMachineCode()))) {
            return;
        }
        List<LhScheduleResult> newChangeResults = context.getScheduleResultList().stream()
                .filter(result -> !beforeResults.contains(result))
                .filter(this::isPositiveMouldChangeResult)
                .filter(result -> context.matchesPreviousAlternateAfterMaterial(
                        plan, result.getMaterialCode(), result.getProductStatus()))
                .collect(Collectors.toList());
        newChangeResults.stream()
                .filter(result -> StringUtils.equals(pairedMachineCode, result.getLhMachineCode()))
                .filter(result -> Objects.nonNull(result.getMouldChangeStartTime()))
                .filter(result -> newChangeResults.stream().anyMatch(source ->
                        context.getPreviousAlternateResultPlanMap().get(source) == plan
                                && StringUtils.equals(plan.getLhMachineCode(), source.getLhMachineCode())
                                && result.getMouldChangeStartTime().equals(source.getMouldChangeStartTime())))
                .forEach(result -> {
                    LhMouldChangePlan source = this.resolvePairedBeforeMaterialSource(context, plan, result);
                    if (Objects.nonNull(source)) {
                        context.getPreviousAlternateBeforeMaterialSourceMap().put(result, source);
                        log.info("成对历史承接冻结本侧前料展示来源, factoryCode: {}, batchNo: {}, "
                                        + "triggerPlanId: {}, sourcePlanId: {}, machineCode: {}, beforeMaterial: {}, "
                                        + "afterMaterial: {}, productStatus: {}, changeStart: {}",
                                context.getFactoryCode(), context.getBatchNo(), plan.getId(), source.getId(),
                                result.getLhMachineCode(), source.getBeforeMaterialCode(), result.getMaterialCode(),
                                result.getProductStatus(), result.getMouldChangeStartTime());
                    }
                });
    }

    /**
     * 精确查找与来源侧同计划日和班次的配对侧历史关系，批次号不参与匹配，歧义关系不作展示来源。
     *
     * @param context 前日有效历史关系集合
     * @param plan 成功承接的来源侧历史计划
     * @param result 本次同步提交的配对侧换模结果
     * @return 唯一匹配的本侧历史计划；无匹配或多条匹配时返回空
     */
    private LhMouldChangePlan resolvePairedBeforeMaterialSource(LhScheduleContext context,
            LhMouldChangePlan plan, LhScheduleResult result) {
        if (Objects.isNull(plan.getPlanDate())
                || StringUtils.isBlank(plan.getClassIndex())) {
            return null;
        }
        List<LhMouldChangePlan> sources = context.getEligiblePreviousAlternatePlans().stream()
                .filter(source -> StringUtils.equals(result.getLhMachineCode(), source.getLhMachineCode()))
                .filter(source -> Objects.nonNull(source.getPlanDate())
                        && LhScheduleTimeUtil.isSameDay(plan.getPlanDate(), source.getPlanDate()))
                .filter(source -> StringUtils.equals(plan.getClassIndex(), source.getClassIndex()))
                .filter(source -> MouldChangeTypeEnum.containsAnyCode(source.getChangeMouldType(),
                        MouldChangeTypeEnum.REGULAR.getCode(), MouldChangeTypeEnum.TYPE_BLOCK.getCode()))
                .filter(source -> StringUtils.isNotBlank(source.getBeforeMaterialCode()))
                .filter(source -> context.matchesPreviousAlternateAfterMaterial(
                        source, result.getMaterialCode(), result.getProductStatus()))
                .collect(Collectors.toList());
        return sources.size() == 1 ? sources.get(0) : null;
    }

    /**
     * 判断结果是否为需要生成交替计划的正量换模结果。
     *
     * @param result 本次已提交或尝试前的排程结果
     * @return 换模标记生效且日计划量为正时返回true
     */
    private boolean isPositiveMouldChangeResult(LhScheduleResult result) {
        return StringUtils.equals("1", result.getIsChangeMould())
                && Objects.nonNull(result.getDailyPlanQty()) && result.getDailyPlanQty() > 0;
    }

    /**
     * 当前准备窗口内按生产日校验完整提案，成功后才占用换模、模具、首检及数量账本。
     * 零产量前料先尝试较早早班，未通过时继续原历史安排；指定试制量试沿用既有截止规则。
     *
     * @param context 共享实时资源
     * @param preparationDay 当前轮到的准备业务日
     * @param event 历史指定交替
     * @param completed 已成功提交机台
     */
    private void tryReuseReleasedMachineAcrossDays(LhScheduleContext context, DayScheduleContext preparationDay,
            PreviousAlternatePlanReleaseEvent event, Set<String> completed) {
        // 同组前一事件可能已同步提交配对侧，不能再执行其历史动作并重复占用资源。
        if (!StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, event.getPlan())
                || completed.contains(event.getMachineCode())) {
            return;
        }
        Set<String> advancedCompleted = new LinkedHashSet<>(completed);
        if (zeroProductionAdvanceService.tryAdvance(context, preparationDay, event, (candidate, day) -> {
            this.reuseReleasedMachineAcrossProductionDays(context, day, candidate, advancedCompleted);
            return advancedCompleted.contains(candidate.getMachineCode());
        })) {
            completed.addAll(advancedCompleted);
            return;
        }
        this.reuseReleasedMachineAcrossProductionDays(context, preparationDay, event, completed);
    }

    /**
     * 使用原生产日候选和完整资源内核执行指定承接，提前尝试与历史安排共用同一入口。
     *
     * @param context 共享实时资源
     * @param preparationDay 当前准备业务日
     * @param event 本次尝试的历史交替事件
     * @param completed 本次尝试已经提交的机台集合
     */
    private void reuseReleasedMachineAcrossProductionDays(LhScheduleContext context,
            DayScheduleContext preparationDay, PreviousAlternatePlanReleaseEvent event, Set<String> completed) {
        if (!StructureEndingContinuationPolicy.acceptsHistoricalPlan(context, event.getPlan())) {
            return;
        }
        if (Objects.isNull(context.getMouldResourceContext())) {
            context.setMouldResourceContext(MouldResourceContext.from(context));
            context.getMouldResourceContext().refreshAvailability(context);
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                event.getPlan().getAfterMaterialCode(), event.getPlan().getProductStatus());
        if (context.getPreviousAlternateTrialSkuMap().containsKey(skuKey)) {
            // 只放宽本次指定试验提案的准备上限，不改已冻结的原料下机和整组收尾事实。
            event = BeanUtil.copyProperties(event, PreviousAlternatePlanReleaseEvent.class);
            event.setTrialHandoffWindowEndTime(context.getScheduleWindowShifts()
                    .get(context.getScheduleWindowShifts().size() - 1).getShiftEndDateTime());
        }
        LinkedHashMap<LocalDate, List<LhShiftConfigVO>> productionDays =
                LhScheduleTimeUtil.groupByWorkDate(context.getScheduleWindowShifts());
        int lastShiftIndex = context.getScheduleWindowShifts()
                .get(context.getScheduleWindowShifts().size() - 1).getShiftIndex();
        Date originalDate = context.getCurrentScheduleDate();
        Date originalPreparationEnd = event.getPreparationWindowEndTime();
        event.setPreparationWindowEndTime(preparationDay.getDayEndTime());
        try {
            for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : productionDays.entrySet()) {
                if (entry.getKey().isBefore(preparationDay.getScheduleDate())) {
                    continue;
                }
                DayScheduleContext productionDay = entry.getKey().equals(preparationDay.getScheduleDate())
                        ? preparationDay : new DayScheduleContext(entry.getKey(), entry.getValue(), false,
                        entry.getValue().get(entry.getValue().size() - 1).getShiftIndex()
                                .equals(lastShiftIndex));
                // 候选资格及dayN属于实际生产日，准备动作可顺延但仍受本轮窗口及当前准备日约束。
                context.setCurrentScheduleDate(LhScheduleTimeUtil.clearTime(entry.getValue().get(0).getWorkDate()));
                this.tryReuseReleasedMachine(context, productionDay, event, completed);
                if (completed.contains(event.getMachineCode())) {
                    log.info("历史交替完整提案提交, 批次={}, 计划ID={}, 机台={}, 后料={}, 准备业务日={}, 生产业务日={}, 准备截止={}",
                            context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                            event.getPlan().getAfterMaterialCode(), preparationDay.getScheduleDate(), entry.getKey(),
                            LhScheduleTimeUtil.formatDateTime(event.getPreparationDeadline()));
                    break;
                }
            }
        } finally {
            event.setPreparationWindowEndTime(originalPreparationEnd);
            context.setCurrentScheduleDate(originalDate);
        }
    }

    /**
     * 强制下机后的指定承接；原续作没有下机依据时按独立指定增机承接，不裁掉原承载。
     * 失败恢复到强制下机之后的快照，不撤销必须执行的历史下机。
     * 指定试验的跨日额度迁移与数量消费同属尝试快照，失败必须一起还原。
     *
     * @param context 排程上下文
     * @param day 当前业务日
     * @param event 历史交替事件
     * @param completedMachines 已落实机台
     */
    private void tryReuseReleasedMachine(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, Set<String> completedMachines) {
        SkuScheduleDTO remarkSku = new SkuScheduleDTO();
        remarkSku.setMaterialCode(event.getPlan().getAfterMaterialCode());
        remarkSku.setProductStatus(event.getPlan().getProductStatus());
        try (LhShiftRemarkRuntime.Scope remarkScope = context.getShiftRemarkRuntime().openScope(remarkSku, event.getMachineCode())) {
            this.tryReuseReleasedMachineWithEvidence(context, day, event, completedMachines);
            context.getShiftRemarkRuntime().retainHistorical(event.getPlan(), remarkScope.freeze());
        }
    }

    /**
     * 执行原指定承接内核，快照和失败处理保持原顺序。
     *
     * @param context 本轮排程上下文
     * @param day 原业务日
     * @param event 原历史任务
     * @param completedMachines 原已完成机台集合
     */
    private void tryReuseReleasedMachineWithEvidence(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, Set<String> completedMachines) {
        if (!event.getOfflineTime().before(day.getDayEndTime())) {
            return;
        }
        List<SkuScheduleDTO> sources = new ArrayList<SkuScheduleDTO>(context.getPreviousAlternateNewSpecCandidates());
        sources.addAll(context.getContinuousSkuList());
        Set<String> attemptedKeys = new LinkedHashSet<String>(4);
        for (SkuScheduleDTO source : sources) {
            if (StructureSwitchCandidateScope.shouldDefer(context, source)) {
                continue;
            }
            if (!context.matchesPreviousAlternateAfterMaterial(
                    event.getPlan(), source.getMaterialCode(), source.getProductStatus())) {
                continue;
            }
            String key = MonthPlanDateResolver.buildMaterialStatusKey(
                    source.getMaterialCode(), source.getProductStatus());
            if (!attemptedKeys.add(key)) {
                continue;
            }
            ScheduleSubstitutionAttemptSnapshot snapshot = ScheduleSubstitutionAttemptSnapshot.capture(context, sources);
            PreviousAlternatePlanReleaseEvent previousEvent = context.getActivePreviousAlternateEvent();
            PreviousAlternateExecutionPlan previousExecution = event.getExecutionPlan();
            boolean success = false;
            String reason = "指定组合未形成有效排产";
            try {
                context.setActivePreviousAlternateEvent(event);
                // 额度迁移纳入本次快照，失败可还原；生产目标和已消费量不会重新初始化。
                if (StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), source.getSourceType())) {
                    materialEligibilityService.prepareNormalPlanOnDueDate(context, source, day.getScheduleDate());
                }
                DailyNewSpecCandidate demand = materialEligibilityService.resolvePreviousAlternateCandidate(
                        context, source, day.getScheduleDate(), event.getPlan(), event.getMachineCode());
                previousAlternatePlanEligibilityService.fillMachineDemand(context, day.getScheduleDate(), demand);
                // 实际动作先于指定增机资格确定，替代01不能在资格仍读取旧02之后才生效。
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
                Date machineReady = this.resolvePreviousAlternateResourceTime(context, event, machine);
                Date resourceTime = machineReady;
                if (previousExecution != null && previousExecution.getResourceReadyTime() > resourceTime.getTime()) {
                    resourceTime = new Date(previousExecution.getResourceReadyTime());
                }
                MachineCleaningWindowDTO receiverSource = SandBlastChangeoverSupport.resolveEndingReceiverSource(
                        context, source, event);
                // 两副指定模具的已知清洗时段属于正常准备，放行后仍缺模才进入原等待原因判断。
                if (receiverSource != null && receiverSource.getCleanEndTime().after(resourceTime)) {
                    resourceTime = receiverSource.getCleanEndTime();
                }
                LhConstraintTimeDecision mouldResourceDecision = this.resolvePreviousAlternateMouldResourceDecision(
                        context, day, source, machine, resourceTime);
                resourceTime = mouldResourceDecision.getStartTime();
                Date preparationTime = resourceTime;
                List<MouldSelectionDecision> mouldChoices =
                        MouldSelectionPolicy.candidates(context, source, machine, resourceTime);
                if (!mouldChoices.isEmpty()) {
                    MouldSelectionDecision selected = mouldChoices.get(0);
                    boolean parallel = receiverSource != null && MouldChangeTypeEnum.REGULAR.getCode().equals(selected.getActionType())
                            && LhMouldCodeUtil.splitMouldCode(receiverSource.getMouldCode())
                            .equals(new LinkedHashSet<>(selected.getMouldCodes()));
                    if (parallel) {
                        preparationTime = SandBlastChangeoverSupport.receivingPreparationStart(machineReady,
                                resourceTime, receiverSource, LhScheduleTimeUtil.getMouldChangeTotalHours(context));
                    }
                    event.setExecutionPlan(new PreviousAlternateExecutionPlan(
                            PreviousAlternateActionPlan.resolve(context, event).withActionType(
                                    selected.getActionType(), selected.getReason()), selected.getMouldCodes(),
                            resourceTime.getTime(), parallel ? receiverSource.getSourcePlanId() : null));
                }
                boolean retainingContinuation =
                        this.prepareAdditionalMachineDemand(context, day, event, source, demand);
                if (retainingContinuation) {
                    // 数量已完成也不能转入等台数截断；本次尝试由外层快照恢复指定登记。
                    if (targetScheduleQtyResolver.resolveProductionRemainingQty(context, source) <= 0) {
                        reason = "指定后料真实余量已完成，保留原续作";
                        continue;
                    }
                    previousAlternatePlanEligibilityService.fillMachineDemand(context, day.getScheduleDate(), demand);
                }
                boolean completingSpecifiedSide =
                        PreviousAlternateTrialSideAdmissionPolicy.canCompleteSpecifiedSide(context, source);
                if (completingSpecifiedSide) {
                    log.info("历史指定试制量试补齐单控侧别, 工厂={}, 批次={}, 计划ID={}, 机台={}, 后料={}, 状态={}, "
                                    + "目标物理机台数={}, 已落实物理机台数={}, 阶段={}",
                            context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(),
                            event.getMachineCode(), source.getMaterialCode(), source.getProductStatus(),
                            demand.getTargetMachineCount(), demand.getScheduledMachineCount(),
                            context.isPreviousAlternateGroupPreview() ? "关联预演" : "正式提交");
                }
                // 同一物理机的另一侧有独立历史计划时继续资源校验，不增加物理名额或释放原侧承载。
                if (!retainingContinuation && !completingSpecifiedSide && demand.getTargetMachineCount() > 0
                        && demand.getScheduledMachineCount() >= demand.getTargetMachineCount()) {
                    if (!this.releaseReplacementCarrier(context, day, event, source)) {
                        reason = "目标台数已满足且没有可置换的同状态续作承载";
                        continue;
                    }
                }
                SkuScheduleDTO candidateSku = this.buildAlternateCandidate(context, source, day);
                // 正常账本为零不代表未来需求耗尽，统一由候选资格按获准的提前生产视图判断数量。
                DailyNewSpecCandidate candidate = materialEligibilityService.resolvePreviousAlternateCandidate(
                        context, candidateSku, day.getScheduleDate(), event.getPlan(), event.getMachineCode());
                previousAlternatePlanEligibilityService.fillMachineDemand(context, day.getScheduleDate(), candidate);
                if (event.isBeforeMaterialNotScheduled()) {
                    log.info("前日交替前料未排承接, batchNo: {}, planId: {}, machineCode: {}, materialCode: {}, "
                                    + "businessDate: {}, originalDayPlanQty: {}, scheduledMachines: {}, targetMachines: {}",
                            context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                            candidateSku.getMaterialCode(), day.getScheduleDate(), candidate.getOriginalDayPlanQty(),
                            candidate.getScheduledMachineCount(), candidate.getTargetMachineCount());
                }
                candidateSku.setContinuationRequiredMachineCount(candidate.getTargetMachineCount());
                candidateSku.setContinuationActiveMachineCount(candidate.getScheduledMachineCount());
                candidateSku.setContinuationShortageMachineCount(Math.max(0,
                        candidate.getTargetMachineCount() - candidate.getScheduledMachineCount()));
                context.getPreviousAlternateCandidateAvailableTimeMap().put(candidateSku, preparationTime);
                log.info("前日交替准备资源时刻, batchNo: {}, planId: {}, businessDate: {}, machineCode: {}, "
                                + "materialCode: {}, offlineTime: {}, resourceTime: {}, preparationTime: {}",
                        context.getBatchNo(), event.getPlan().getId(), day.getScheduleDate(), event.getMachineCode(),
                        candidateSku.getMaterialCode(), LhScheduleTimeUtil.formatDateTime(event.getOfflineTime()),
                        LhScheduleTimeUtil.formatDateTime(resourceTime), LhScheduleTimeUtil.formatDateTime(preparationTime));
                MouldResourceAllocationResult allocation = context.getMouldResourceContext()
                        .previewPreferredAllocation(candidateSku, machine, resourceTime);
                reason = this.resolveRejection(context, candidate, allocation, event.getPlan(),
                        mouldResourceDecision.getDelayEvidence());
                if (StringUtils.isNotEmpty(reason)) {
                    continue;
                }
                Set<LhScheduleResult> before = Collections.newSetFromMap(new IdentityHashMap<LhScheduleResult, Boolean>(16));
                before.addAll(context.getScheduleResultList());
                // 未来需求使用原候选，普通承接使用副本，工作列表均按对象身份只登记一次。
                if (context.getNewSpecSkuList().stream().noneMatch(pending -> pending == candidateSku)) {
                    context.getNewSpecSkuList().add(candidateSku);
                }
                day.setCurrentPhase(candidate.hasReason(DailyCandidateReason.EARLY_PRODUCTION)
                        ? DailySchedulePhase.EARLY_PRODUCTION : DailySchedulePhase.NORMAL_RESOURCE_COMPETITION);
                // 从真实释放时刻逐班预演，截止只限制交替开始，首检和正式生产仍使用完整时间轴。
                success = this.executePreviousAlternateByShift(context, day, event, candidate, preparationTime);
                reason = success ? "指定交替已提交" : candidate.getLastFailure();
                if (success) {
                    // 正式承接成功后按本次新增结果身份登记来源，避免同机其他结果误继承。
                    this.bindPreviousAlternateResults(context, event.getPlan(), before);
                    // 试制准备窗口可能使用事件副本，成功动作仍须归还精确原任务供重放及后处理使用。
                    PreviousAlternatePlanReleaseEvent canonicalEvent = context.getPreviousAlternateReleaseEventMap()
                            .get(event.getMachineCode());
                    if (canonicalEvent != null && canonicalEvent.getPlan() == event.getPlan()) {
                        canonicalEvent.setExecutionPlan(event.getExecutionPlan());
                    }
                    completedMachines.add(event.getMachineCode());
                    context.getScheduleResultList().stream()
                            .filter(result -> !before.contains(result))
                            .filter(result -> context.getPreviousAlternateResultPlanMap().containsKey(result))
                            .map(LhScheduleResult::getLhMachineCode)
                            .forEach(completedMachines::add);
                }
            } finally {
                if (!success) {
                    snapshot.restore(context);
                    event.setExecutionPlan(previousExecution);
                }
                context.setActivePreviousAlternateEvent(previousEvent);
                // 失败证据在恢复后保存，指定身份和诊断不属于需要撤销的资源状态。
                if (!success) {
                    this.recordTrialFailure(context, source, event.getPlan(), reason);
                }
                // 日志位于恢复之后，既保留失败原因，也不把失败预演的生产日志当正式结果。
                this.traceAlternate(context, "前日交替指定承接",
                        String.format("批次=%s, 计划ID=%s, 业务日=%s, 机台=%s, 后物料=%s, 状态=%s, 成功=%s, 原因=%s",
                                context.getBatchNo(), event.getPlan().getId(), day.getScheduleDate(),
                                event.getMachineCode(), source.getMaterialCode(), source.getProductStatus(), success, reason));
            }
            if (success) {
                return;
            }
        }
        if (attemptedKeys.isEmpty()) {
            this.traceAlternate(context, "前日交替指定承接",
                    String.format("批次=%s, 计划ID=%s, 机台=%s, 后物料=%s, 成功=false, 历史状态=%s, 原因=本次无对应物料及产品状态的有效来源",
                            context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                            event.getPlan().getAfterMaterialCode(), event.getPlan().getProductStatus()));
        }
    }

    /**
     * 已有正规续作没有下机依据时，为异机历史正规交替登记一份指定需求。
     * <p>只在已匹配的历史组合内扫描一次当前结果；登记后按机台直接查询，失败由既有快照恢复。
     * 普通余量收尾保留已归整的严格总目标；严格调整、试制、未来专用需求和明确时间下机仍沿用各自规则。</p>
     *
     * @param context 当前资源和数量账本
     * @param day 本次生产业务日
     * @param event 精确历史指令
     * @param source 后物料原需求
     * @param candidate 原目标份数
     * @return 是否按指定增机保护原续作
     */
    private boolean prepareAdditionalMachineDemand(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, SkuScheduleDTO source, DailyNewSpecCandidate candidate) {
        PreviousAlternateAdditionalMachineDemand registered =
                context.resolvePreviousAlternateAdditionalMachineDemand(source);
        if (registered != null) {
            return !day.getScheduleDate().isBefore(registered.getProductionDate());
        }
        StructureEndingContinuationState endingState = StructureEndingContinuationPolicy.state(context, source);
        PreviousAlternateAdditionalMachineDemand additional = endingState == null
                ? PreviousAlternateAdditionalMachinePolicy.preview(context, day, event, source, candidate)
                : endingState.getHistoricalAdditionalDemands().get(event.getPlan().getId());
        if (additional == null || day.getScheduleDate().isBefore(additional.getProductionDate())) {
            return false;
        }
        // 严格目标已经按实际模数归整，不能用原始奇数余量覆盖或重新恢复已消费数量。
        int remaining = source.isStrictTargetQty()
                ? targetScheduleQtyResolver.resolveProductionRemainingQty(context, source)
                : targetScheduleQtyResolver.applyProductionTargetState(
                        context, source, source.getSurplusQty(), "历史指定增机保留续作并恢复真实需求");
        // 前置冻结保存资格，正式承接按最新已落实台数登记本动作份数，避免多条历史计划共用旧上限。
        int specifiedTargetCount = candidate.getScheduledMachineCount() + 1;
        if (additional.getTargetMachineCount() != specifiedTargetCount) {
            additional = new PreviousAlternateAdditionalMachineDemand(additional.getPlan(), additional.getSkuKey(),
                    additional.getProductionDate(), specifiedTargetCount, additional.getRetainedMachineCodes());
        }
        context.getPreviousAlternateAdditionalMachineDemandMap().put(event.getMachineCode(), additional);
        this.traceAlternate(context, "历史指定增机保留原续作",
                String.format("批次=%s, 计划ID=%s, 物料=%s, 状态=%s, 保留机台=%s, 指定机台=%s, 生效日=%s, "
                                + "普通目标台数=%s, 指定目标台数=%s, 真实需求剩余=%s",
                        context.getBatchNo(), event.getPlan().getId(), source.getMaterialCode(), source.getProductStatus(),
                        additional.getRetainedMachineCodes(), event.getMachineCode(), day.getScheduleDate(),
                                candidate.getTargetMachineCount(),
                        additional.getTargetMachineCount(), remaining));
        return true;
    }

    /**
     * 从真实释放起在本次允许准备窗口内逐班尝试，同一组合失败后恢复资源和数量账本。
     *
     * @param context 本次排程上下文
     * @param day 当前生产业务日，可回看此前合法准备时间
     * @param event 已冻结本次承接窗口的历史交替事件
     * @param candidate 后料候选及实际剩余需求
     * @param resourceTime 接收机最早准备时间，模具另按冻结的放行时刻校验
     * @return 是否成功提交一次历史承接
     */
    private boolean executePreviousAlternateByShift(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, DailyNewSpecCandidate candidate, Date resourceTime) {
        List<Date> attemptTimes = new ArrayList<Date>(context.getScheduleWindowShifts().size() + 1);
        if (!resourceTime.before(event.getPreparationDeadline())) {
            candidate.setLastFailure("历史指定交替已到本次允许准备窗口截止");
            return false;
        }
        attemptTimes.add(resourceTime);
        context.getScheduleWindowShifts().stream().map(LhShiftConfigVO::getShiftStartDateTime)
                .filter(start -> start.after(resourceTime) && start.before(day.getDayEndTime()))
                .filter(start -> start.before(event.getPreparationDeadline()))
                .filter(start -> !LhScheduleTimeUtil.isNoMouldChangeTime(context, start))
                .sorted().forEach(attemptTimes::add);
        for (Date attemptTime : attemptTimes) {
            ScheduleSubstitutionAttemptSnapshot snapshot =
                    ScheduleSubstitutionAttemptSnapshot.capture(context, candidate.getSku());
            boolean success = false;
            try {
                context.getPreviousAlternateCandidateAvailableTimeMap().put(candidate.getSku(), attemptTime);
                success = newSpecProductionStrategy.executeSpecifiedMachine(context, day, candidate,
                        context.getMachineScheduleMap().get(event.getMachineCode()),
                        strategyFactory.getMachineMatchStrategy(), strategyFactory.getMouldChangeBalanceStrategy(),
                        strategyFactory.getFirstInspectionBalanceStrategy(), strategyFactory.getCapacityCalculateStrategy());
                this.traceAlternate(context, "前日交替逐班尝试",
                        String.format("批次=%s, 计划ID=%s, 机台=%s, 后物料=%s, 状态=%s, 尝试开始=%s, "
                                        + "历史班次截止=%s, 有效准备截止=%s, 成功=%s, 原因=%s",
                                context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                                candidate.getSku().getMaterialCode(), candidate.getSku().getProductStatus(),
                                LhScheduleTimeUtil.formatDateTime(attemptTime),
                                LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftEndTime()),
                                LhScheduleTimeUtil.formatDateTime(event.getPreparationDeadline()),
                                success, success ? "指定交替已提交" : candidate.getLastFailure()));
                if (success) {
                    return true;
                }
            } finally {
                if (!success) {
                    snapshot.restore(context);
                }
            }
        }
        return false;
    }

    /**
     * 解析指定交替在本窗口内最早可准备的资源时刻。
     * <p>日计划和目标台数仍按当前生产业务日准入；仅准备动作回看已释放的机台，
     * 原定未来且固定开启时叠加T+1首班下限，两种模式均保留机台占用与实际下机边界。
     * 固定前料前缀即使提前完成，后料仍不得早于原历史指定班次起点准备。</p>
     *
     * @param context 本次排程窗口及资源状态
     * @param event 已完成续作收口的交替事件
     * @param machine 指定承接机台
     * @return 可继续校验完整模具组的最早准备时刻
     */
    private Date resolvePreviousAlternateResourceTime(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, MachineScheduleDTO machine) {
        Date resourceTime = LhScheduleTimeUtil.resolveWindowResourceReferenceTime(context, machine);
        // 前料余量不足可提前完成，但指定后料不能借此跨到历史指定班次之前准备。
        if ((event.isFixedHistoricalCutover() || this.isHistoricalSandBlastHandoff(context, event))
                && event.getPlannedShiftStartTime().after(resourceTime)) {
            resourceTime = event.getPlannedShiftStartTime();
        }
        if (event.getCrossDayPreparationStart() != null && event.getCrossDayPreparationStart().after(resourceTime)) {
            resourceTime = event.getCrossDayPreparationStart();
        }
        resourceTime = event.getOfflineTime().after(resourceTime) ? event.getOfflineTime() : resourceTime;
        return NewProductionDateAdmissionPolicy.alignHistoricalStart(context, event.getPlan(), resourceTime);
    }

    /**
     * 返回原资源时刻及局部模具等待附件，资格和需求的优先拒绝仍由原调用方确认。
     *
     * @param context 本轮上下文
     * @param day 原业务日
     * @param sku 历史后物料
     * @param machine 指定机台
     * @param initialResourceTime 原资源时刻
     * @return 原时刻及尚未生效的局部附件
     */
    private LhConstraintTimeDecision resolvePreviousAlternateMouldResourceDecision(LhScheduleContext context,
            DayScheduleContext day, SkuScheduleDTO sku, MachineScheduleDTO machine, Date initialResourceTime) {
        try (LhShiftRemarkRuntime.Scope scope = context.getShiftRemarkRuntime().openScope(
                sku, machine == null ? null : machine.getMachineCode())) {
            Date time = this.resolvePreviousAlternateMouldResourceTime(context, day, sku, machine, initialResourceTime);
            return new LhConstraintTimeDecision(time, scope.freeze());
        }
    }

    /**
     * 解析关联交替可取得完整模具组的最早资源时刻。
     * <p>同日关联事件可能先后释放共用模具。目标机台早于关联模具释放时，不能直接判定模具不足，
     * 应按已登记的真实释放时刻依次重试，并把首个可用时刻继续传入正式换模时间轴。</p>
     * 连续探测均为数量不足且最终可用时，记录已证实的等待区间，由上层资格校验后采纳。
     *
     * @param context 排程上下文
     * @param day 当前业务日
     * @param sku 历史指定后物料
     * @param machine 历史指定机台
     * @param initialResourceTime 机台自身最早资源时刻
     * @return 同时满足机台和完整模具组的最早资源时刻
     */
    private Date resolvePreviousAlternateMouldResourceTime(
            LhScheduleContext context,
            DayScheduleContext day,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Date initialResourceTime) {
        if (Objects.isNull(context) || Objects.isNull(day) || Objects.isNull(sku)
                || Objects.isNull(machine) || Objects.isNull(initialResourceTime)
                || Objects.isNull(context.getMouldResourceContext())) {
            return initialResourceTime;
        }
        PreviousAlternatePlanReleaseEvent event = context.getActivePreviousAlternateEvent();
        boolean historicalAction = context.isPreviousAlternateAction(sku, machine.getMachineCode());
        MouldResourceAllocationResult initialAllocation = historicalAction
                ? context.getMouldResourceContext().previewPreferredAllocation(sku, machine, initialResourceTime)
                : context.getMouldResourceContext().previewAllocate(
                        sku.getMaterialCode(), machine.getMachineCode(), initialResourceTime);
        if (initialAllocation.isAllowed()
                || CollectionUtils.isEmpty(context.getPreScheduledMouldReleaseTimeMap())) {
            return initialResourceTime;
        }
        context.getShiftRemarkRuntime().recordMould(context, sku, initialAllocation, "HISTORICAL_MOULD_RELEASE_WAIT");
        boolean quantityShortageOnly = initialAllocation.isQuantityShortage();
        Date deadline = historicalAction && event.getPreparationDeadline().before(day.getDayEndTime())
                ? event.getPreparationDeadline() : day.getDayEndTime();
        List<Date> releaseTimeList = context.getMouldResourceContext().resolveMouldReleaseTimes(
                sku.getMaterialCode(), initialResourceTime, deadline);
        for (Date releaseTime : releaseTimeList) {
            MouldResourceAllocationResult allocation = historicalAction
                    ? context.getMouldResourceContext().previewPreferredAllocation(sku, machine, releaseTime)
                    : context.getMouldResourceContext().previewAllocate(
                            sku.getMaterialCode(), machine.getMachineCode(), releaseTime);
            if (!allocation.isAllowed()) {
                quantityShortageOnly = quantityShortageOnly && allocation.isQuantityShortage();
                context.getShiftRemarkRuntime().recordMould(context, sku, allocation, "HISTORICAL_MOULD_RELEASE_WAIT");
                continue;
            }
            // 原扫描已确认首个可用释放点，只补证据，不新增分配或外推模具释放后的准备等待。
            if (quantityShortageOnly) {
                context.getShiftRemarkRuntime().record(LhShiftDelayReason.MOULD_SHORTAGE,
                        "HISTORICAL_MOULD_RELEASE_WAIT", machine.getMachineCode(), sku, initialResourceTime, releaseTime,
                        "required=" + initialAllocation.getRequiredMouldQty()
                                + ",remaining=" + initialAllocation.getRemainingAvailableMouldQty()
                                + ",allocated=" + allocation.getAllocatedMouldCodeList());
            }
            log.info("前日关联交替等待共用模具释放, batchNo: {}, businessDate: {}, materialCode: {}, "
                            + "machineCode: {}, machineAvailableTime: {}, mouldAvailableTime: {}",
                    context.getBatchNo(), day.getScheduleDate(), sku.getMaterialCode(), machine.getMachineCode(),
                    LhScheduleTimeUtil.formatDateTime(initialResourceTime),
                    LhScheduleTimeUtil.formatDateTime(releaseTime));
            return releaseTime;
        }
        return initialResourceTime;
    }

    /**
     * 等台数置换原承载，截断和日账本恢复复用已有服务；不增加目标机台数。
     * @param context 排程上下文
     * @param day 当前业务日
     * @param event 目标交替
     * @param sku 待承接物料
     * @return 是否已经释放一份真实承载
     */
    private boolean releaseReplacementCarrier(LhScheduleContext context, DayScheduleContext day,
            PreviousAlternatePlanReleaseEvent event, SkuScheduleDTO sku) {
        Date offline = event.getOfflineTime().after(day.getDayStartTime()) ? event.getOfflineTime() : day.getDayStartTime();
        LhScheduleResult donor = context.getScheduleResultList().stream()
                .filter(result -> StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), result.getScheduleType()))
                .filter(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(sku.getProductStatus(), result.getProductStatus()))
                .filter(result -> !StringUtils.equals(event.getMachineCode(), result.getLhMachineCode()))
                .filter(result -> !context.getPreviousAlternateReleasedMachineTimeMap().containsKey(result.getLhMachineCode()))
                .filter(result -> this.isWholeCarrierCompatible(context, result, sku, offline))
                .filter(result -> Objects.nonNull(result.getSpecEndTime()) && result.getSpecEndTime().after(offline))
                .sorted(Comparator.comparing(LhScheduleResult::getLhMachineCode))
                .findFirst().orElse(null);
        if (Objects.isNull(donor)) {
            return false;
        }
        String machineCode = donor.getLhMachineCode();
        SkuScheduleDTO source = context.getScheduleResultSourceSkuMap().get(donor);
        if (Objects.isNull(source)) {
            return false;
        }
        ContinuationCutoverResult cutover = continuationCutoverService
                .cutoverCurrentContinuation(context, source,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode), offline);
        if (cutover.getRemovedQty() <= 0) {
            return false;
        }
        // 承载置换属于独立强制下机，快照必须更新为本次真实截断量，不能冒充原余量收尾。
        for (LhScheduleResult retained : cutover.getRetainedResultList()) {
            ContinuationEndingAllocationSnapshot finishSnapshot =
                    context.getContinuationSurplusEndingSnapshotMap().get(retained);
            if (Objects.nonNull(finishSnapshot)) {
                // 替换快照对象，确保失败尝试恢复原映射时不会带回被原地修改的快照。
                ContinuationEndingAllocationSnapshot updated =
                        BeanUtil.copyProperties(finishSnapshot,
                                ContinuationEndingAllocationSnapshot.class);
                updated.setShiftQuantities(context.getScheduleWindowShifts().stream()
                        .mapToInt(shift -> ShiftFieldUtil.getShiftPlanQty(retained, shift.getShiftIndex()))
                        .toArray());
                int lastShift = ShiftFieldUtil.resolveLastPlannedShiftIndex(retained);
                updated.setProductionEndTime(lastShift > 0
                        ? ShiftFieldUtil.getShiftEndTime(retained, lastShift) : null);
                updated.setReleaseTime(offline);
                context.getContinuationSurplusEndingSnapshotMap().put(retained, updated);
            }
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
        context.getMachineScheduleMap().values().stream()
                .filter(machine -> StringUtils.equals(LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode())))
                .forEach(machine -> {
                    String code = machine.getMachineCode();
                    LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, code).forEach(mould ->
                            context.getPreScheduledMouldReleaseTimeMap().put(mould, offline));
                    context.getPreviousAlternateReleasedMachineTimeMap().put(code, offline);
                    context.getPreviousAlternateReleasedSkuKeyMap().put(code, skuKey);
                    machine.setPreviousMaterialCode(machine.getCurrentMaterialCode());
                    machine.setCurrentMaterialCode(null);
                    machine.setCurrentMaterialDesc(null);
                    machine.setEstimatedEndTime(offline);
                    machine.setEnding(false);
                });
        context.setMouldResourceContext(MouldResourceContext.from(context));
        this.traceAlternate(context, "前日交替等台数承载置换",
                String.format("批次=%s, 物料=%s, 状态=%s, 原机台=%s, 目标机台=%s, 下机=%s, 恢复量=%s",
                        context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), machineCode,
                        event.getMachineCode(), LhScheduleTimeUtil.formatDateTime(offline), cutover.getRemovedQty()));
        return true;
    }

    /**
     * 物理机台整体迁移只能包含同物料同状态，不能误释放另一单控侧。
     * @param context 排程上下文
     * @param donor 候选承载结果
     * @param sku 待承接物料
     * @param offline 下机时刻
     * @return 整体资源是否属于可迁移的同一物料
     */
    private boolean isWholeCarrierCompatible(LhScheduleContext context, LhScheduleResult donor,
            SkuScheduleDTO sku, Date offline) {
        String physicalCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(donor.getLhMachineCode());
        return context.getScheduleResultList().stream()
                .filter(result -> StringUtils.equals(physicalCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))
                .filter(result -> Objects.nonNull(result.getSpecEndTime()) && result.getSpecEndTime().after(offline))
                .allMatch(result -> StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), result.getScheduleType())
                        && StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(sku.getProductStatus(), result.getProductStatus())
                        && !context.isContinuousStopHoldMachine(result.getLhMachineCode()));
    }

    /**
     * 保存指定试制量试的实际失败证据，供窗口结束后核对未排，不以开关原因覆盖。
     * @param context 当前上下文
     * @param sku 已命中指定关系的候选
     * @param plan 当前源计划
     * @param reason 本次真实拒绝原因
     */
    private void recordTrialFailure(LhScheduleContext context, SkuScheduleDTO sku,
            LhMouldChangePlan plan, String reason) {
        if (!context.isPreviousAlternateGroupPreview()
                && context.hasPreviousAlternateTrialPlan(sku) && StringUtils.isNotEmpty(reason)) {
            String key = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
            context.getPreviousAlternateTrialFailureMap().put(key,
                    String.format("计划ID=%s, 指定机台=%s, 后料=%s, 状态=%s, 原因=%s",
                            plan.getId(), plan.getLhMachineCode(), sku.getMaterialCode(), sku.getProductStatus(), reason));
        }
    }

    /**
     * 创建指定承接视图，与原物料共享数量及日计划账本；未来专用需求复用原运行对象。
     *
     * @param context 排程上下文
     * @param source 原需求
     * @param day 当前业务日
     * @return 普通需求的候选副本，或未来专用需求原对象；不改变原续作身份
     */
    private SkuScheduleDTO buildAlternateCandidate(LhScheduleContext context, SkuScheduleDTO source, DayScheduleContext day) {
        if (context.isFutureOnlyEarlyProductionCandidate(source)
                && StringUtils.isEmpty(source.getContinuousMachineCode())
                && StringUtils.isEmpty(source.getOnlySandBlastRequeueSourceMachineCode())) {
            // 未来专用需求没有续作身份，直接复用原对象及中心视图，避免复制后丢失路由或重复消费日计划。
            // 本方法处于承接快照内，试算失败仍统一恢复原对象、运行视图和数量账本。
            context.getPreviousAlternateCandidateAvailableTimeMap().put(source,
                    context.getActivePreviousAlternateEvent().getOfflineTime());
            return source;
        }
        SkuScheduleDTO target = new SkuScheduleDTO();
        BeanUtil.copyProperties(source, target);
        // 指定承接属于独立历史动作，不能继承普通收尾延期补机的T日限定身份。
        target.setEndingDeferredExpansion(false);
        // 历史指定承接共享需求账本，但资源来源属于本次历史动作，不继承另一机台的喷砂转机绑定。
        target.setOnlySandBlastRequeueSourceMachineCode(null);
        target.setContinuousMachineCode(null);
        target.setPreferredContinuousMachineCode(null);
        target.setScheduleType(ScheduleTypeEnum.NEW_SPEC.getCode());
        int remaining = targetScheduleQtyResolver.resolveProductionRemainingQty(context, source);
        // 严格调整目标保留原始总额，中心账本已经扣除前序消费，不能把剩余量再次当作总目标。
        boolean preserveTotalTarget = StringUtils.equals(
                SkuScheduleSourceTypeEnum.DAY_PLAN_ADJUST.getCode(), source.getSourceType())
                || StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), source.getSourceType())
                || Objects.nonNull(context.resolvePreviousAlternateAdditionalMachineDemand(source));
        target.setTargetScheduleQty(preserveTotalTarget ? source.resolveTargetScheduleQty() : remaining);
        target.setRemainingScheduleQty(remaining);
        target.setPendingQty(remaining);
        target.setDailyPlanQuotaMap(source.getDailyPlanQuotaMap());
        if (StringUtils.isNotEmpty(source.getContinuousMachineCode()) || source.isContinuousCompensationSku()) {
            target.setContinuousCompensationSku(true);
            target.setSourceType(SkuScheduleSourceTypeEnum.CONTINUATION_ADD_MACHINE.getCode());
            // 跨日完整提案不改变已有续作补偿的需求生效日，避免未来绑定遗漏原日需求。
            target.setFirstAddMachineProductionDate(Objects.nonNull(source.getFirstAddMachineProductionDate())
                    ? source.getFirstAddMachineProductionDate() : day.getScheduleDate());
        }
        unscheduledResultCollector.bindDerivedDemand(context, source, target);
        if (context.getTimedMachineOffActionPreviewCapture() != null) {
            // 只给本轮有界重评记录真实派生关系，不改变正式候选或数量口径。
            context.getTimedMachineOffActionPreviewCapture().registerDerivedSource(source, target, preserveTotalTarget);
        }
        context.getPreviousAlternateCandidateAvailableTimeMap().put(target,
                context.getActivePreviousAlternateEvent().getOfflineTime());
        return target;
    }

    /**
     * 同步记录实际交替尝试的应用日志与过程日志。
     * @param context 排程上下文
     * @param title 业务阶段
     * @param detail 决策与失败原因
     */
    private void traceAlternate(LhScheduleContext context, String title, String detail) {
        String phase = context.isPreviousAlternateGroupPreview() ? "关联预演" : "正式提交";
        log.info("{}, 阶段={}, {}", title, phase, detail);
        PriorityTraceLogHelper.appendProcessLog(context, title, String.format("阶段=%s, %s", phase, detail));
    }

    /**
     * 检查物料资格、物理需求或指定补侧机会及统一模具资源，不检查选型优先级。
     * 补侧只豁免重复物理名额判断，物料资格和模具不足仍返回真实拒绝原因。
     *
     * @param context 当前精确历史动作及共享资源上下文
     * @param candidate 物料资格与需求
     * @param mould 实时模具分配预检
     * @param plan 精确历史任务来源
     * @param precedingMouldEvidence 原资源顺延的局部附件，资格和需求未通过时丢弃
     * @return 拒绝原因，通过时为空
     */
    private String resolveRejection(LhScheduleContext context, DailyNewSpecCandidate candidate,
            MouldResourceAllocationResult mould, LhMouldChangePlan plan,
            List<LhShiftDelayEvidence> precedingMouldEvidence) {
        if (candidate.getReasons().isEmpty()) {
            return candidate.getLastFailure();
        }
        if (candidate.getTargetMachineCount() <= candidate.getScheduledMachineCount()
                && !PreviousAlternateTrialSideAdmissionPolicy.canCompleteSpecifiedSide(context, candidate.getSku())) {
            return "本次剩余机台需求份数为0";
        }
        context.getShiftRemarkRuntime().retainHistorical(plan, precedingMouldEvidence);
        context.getShiftRemarkRuntime().includeCurrent(precedingMouldEvidence);
        if (!mould.isAllowed()) {
            List<LhShiftDelayEvidence> evidence;
            try (LhShiftRemarkRuntime.Scope scope = context.getShiftRemarkRuntime().openScope(
                    candidate.getSku(), mould.getMachineCode())) {
                context.getShiftRemarkRuntime().recordMould(context, candidate.getSku(), mould, "HISTORICAL_MOULD_PRECHECK");
                evidence = scope.freeze();
            }
            context.getShiftRemarkRuntime().retainHistorical(plan, evidence);
            // 指定承接内部快照可能恢复映射，外层局部域保留本次真正采纳的拒绝。
            context.getShiftRemarkRuntime().includeCurrent(evidence);
        }
        return mould.isAllowed() ? null : "剩余有效模具不足：" + mould.getSkipReason();
    }

    /**
     * 输出独立决策证据，成功必须以实际提交为准。
     * @param context 排程上下文
     * @param day 本次实际业务日
     * @param machine 当前机台
     * @param beforeMaterial 尝试前冻结的实时前物料
     * @param availableTime 尝试前的机台释放时间
     * @param plan 历史计划，未命中为空
     * @param order 历史排序序号
     * @param candidate 本次候选，未找到为空
     * @param mould 模具预检，未执行为空
     * @param success 是否实际提交成功
     * @param reason 跳过或执行原因
     */
    private void trace(LhScheduleContext context, DayScheduleContext day, MachineScheduleDTO machine,
            String beforeMaterial, Date availableTime, LhMouldChangePlan plan, int order, DailyNewSpecCandidate candidate,
            MouldResourceAllocationResult mould, boolean success, String reason) {
        int target = Objects.isNull(candidate) ? 0 : candidate.getTargetMachineCount();
        int scheduled = Objects.isNull(candidate) ? 0 : DailyMachineExpansionPlanner.countScheduledPhysicalMachines(
                context, candidate.getSku(), day.getScheduleDate());
        long reservedCount = Objects.isNull(candidate) ? 0 : context.getPreScheduledMachineBindingList().stream()
                .filter(binding -> StringUtils.equals(binding.getSkuKey(), MonthPlanDateResolver.buildMaterialStatusKey(
                        candidate.getSku().getMaterialCode(), candidate.getSku().getProductStatus())))
                .map(binding -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(binding.getMachineCode()))
                .distinct().count();
        String detail = new StringBuilder(512).append("批次=").append(context.getBatchNo())
                .append(", 本次业务日=").append(day.getScheduleDate()).append(", 机台=").append(machine.getMachineCode())
                .append(", 续作后前物料=").append(beforeMaterial)
                .append(", 续作后机台释放时间=").append(availableTime)
                .append(", 本日剩余可用窗口毫秒=").append(Math.max(0L,
                        day.getDayEndTime().getTime() - Math.max(day.getDayStartTime().getTime(), availableTime.getTime())))
                .append(", 提交后机台释放时间=").append(machine.getEstimatedEndTime())
                .append(", 本日窗口结束=").append(day.getDayEndTime())
                .append(", 前次计划日期=").append(Objects.isNull(plan) ? null : plan.getPlanDate())
                .append(", 前次后物料=").append(Objects.isNull(plan) ? null : plan.getAfterMaterialCode())
                .append(", 前次后物料状态=").append(Objects.isNull(plan) ? null : plan.getProductStatus())
                .append(", 排序序号=").append(order)
                .append(", 产品状态=").append(Objects.isNull(candidate) ? null : candidate.getSku().getProductStatus())
                .append(", 本次是否可排=").append(Objects.nonNull(candidate) && !candidate.getReasons().isEmpty())
                .append(", 分配前剩余模具数=").append(Objects.isNull(mould) ? 0
                        : Math.max(0, mould.getAvailableMouldQty() - mould.getOccupiedMouldQty()))
                .append(", SKU总需求机台数=").append(target).append(", 已排份数=").append(scheduled)
                .append(", 已预占份数=").append(reservedCount)
                .append(", 本次预占份数=").append(success ? 1 : 0)
                .append(", 剩余需求份数=").append(Math.max(0, target - scheduled))
                .append(", 是否复用成功=").append(success).append(", 跳过原因=").append(reason).toString();
        log.info("前次交替计划复用, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "前次交替计划复用", detail);
    }
}
