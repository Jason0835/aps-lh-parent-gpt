package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.engine.schedule.*;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleConstraintCalculator;
import com.zlt.aps.common.engine.schedule.constraint.SchedulePlanQtyAdjustmentResult;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger;
import com.zlt.aps.common.engine.schedule.engine.*;
import com.zlt.aps.common.engine.schedule.retained.RetainedFactSeeder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧机台分配公共抽象服务基类。
 *
 * <p>统一承载逐班机台分配主流程、滚动 K 班基线校准、两阶段基础轮与备库扩增协调、
 * 候选过滤评分、产能拆分、跨班/同班顺延、提前补产、工装与成型余量额度台账结算，
 * 并通过显式 {@code protected} 钩子完整保留 TM/TC 各自的真实业务差异。</p>
 *
 * @param <C> 排程上下文类型
 * @param <T> 待排任务类型
 * @param <S> 快照结果类型
 * @param <R> 规则轨迹类型
 * @param <F> 库存预测类型
 * @param <M> 候选机台类型
 */
public abstract class AbstractExtrusionMachineAssignService<
        C extends ScheduleContextModel<T, S, R, F, M>,
        T extends ScheduleTaskDraftModel,
        S extends ScheduleSnapshotBuildResultModel,
        R extends ScheduleRuleTrace,
        F extends StockForecast,
        M extends ScheduleMachineCandidateModel>
        extends AbstractMachineCandidateEvaluation<C, T, M, ScheduleMachineRuleContext<T, C>>
        implements IScheduleMachineAssignService<C>,
        MachineAssignmentPolicy<C, T, ISchedulePlanQtyStrategy<C, T>>,
        ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M>,
        ExtrusionTwoPhaseCoordinator.TwoPhaseBaseAttemptOperations<C, T, M>,
        ExtrusionTwoPhaseCoordinator.ShiftRecalculateOperations<C, T>,
        ExtrusionPlanFinalizeAndQuotaHelper.PlanFinalizeOperations<C, T, M> {

    private static final long SLOW_LOG_THRESHOLD_MS = 50L;

    /** 按实际子类类型创建 Logger，确保测试 ListAppender 兼容。 */
    protected final Logger log = LoggerFactory.getLogger(this.getClass());

    /** 公共机台分配主流程引擎。 */
    protected final MachineAssignmentEngine<C, T, ISchedulePlanQtyStrategy<C, T>> machineAssignmentEngine =
            new MachineAssignmentEngine<>();

    /** 公共约束纯计算器。 */
    protected final ScheduleConstraintCalculator constraintCalculator = new ScheduleConstraintCalculator();

    /** 公共机台容量拆分计算器。 */
    protected final AbstractMachineCapacityAllocator<T> machineCapacityAllocator =
            new AbstractMachineCapacityAllocator<>();

    /** 当前班任务分配分支决策计算器。 */
    protected final ScheduleTaskAllocationDecisionCalculator allocationDecisionCalculator =
            new ScheduleTaskAllocationDecisionCalculator();

    /** 滚动 K 班重算基线协调器。 */
    protected final ExtrusionRollingBaselineCoordinator rollingBaselineCoordinator =
            new ExtrusionRollingBaselineCoordinator();

    /** 两阶段排程协调器。 */
    protected final ExtrusionTwoPhaseCoordinator twoPhaseCoordinator = new ExtrusionTwoPhaseCoordinator();

    /** 工装账本与关账协作器。 */
    protected final ExtrusionToolAndInventoryLedgerHelper toolLedgerHelper =
            new ExtrusionToolAndInventoryLedgerHelper();

    /** 计划量终算与成型余量额度协作器。 */
    protected final ExtrusionPlanFinalizeAndQuotaHelper planFinalizeHelper =
            new ExtrusionPlanFinalizeAndQuotaHelper();

    /** 候选机台产能与评分协作器。 */
    protected final ExtrusionCandidateCapacityHelper candidateCapacityHelper =
            new ExtrusionCandidateCapacityHelper();

    /**
     * 静态可行压出机台预评估器。
     */
    protected final ExtrusionStaticFeasibilityEvaluator staticFeasibilityEvaluator =
            new ExtrusionStaticFeasibilityEvaluator();

    /**
     * 单班班内顺序优化器。
     */
    protected final ExtrusionShiftChainSequenceOptimizer shiftChainSequenceOptimizer =
            new ExtrusionShiftChainSequenceOptimizer();

    private final ExtrusionChainPort<C, T> taskChainScheduleService;
    private final ISchedulePlanCalcService<C, T> planCalcService;

    /**
     * 构造公共挤压机台分配服务。
     *
     * @param taskChainScheduleService 任务链排程端口
     * @param planCalcService          逐班计划量计算服务（可为空）
     */
    protected AbstractExtrusionMachineAssignService(ExtrusionChainPort<C, T> taskChainScheduleService,
                                                    ISchedulePlanCalcService<C, T> planCalcService) {
        this.taskChainScheduleService = taskChainScheduleService;
        this.planCalcService = planCalcService;
    }

    @Override
    public void assign(C context) {
        this.validateContext(context);
        if (context.isTwoPhaseEnabled()) {
            ScheduleTwoPhaseRequestPreparer preparer = new ScheduleTwoPhaseRequestPreparer();
            // 使用聚合前来源快照关账，避免将多个原需求班错误归到聚合行的首个目标班。
            List<T> consumptionSources = CollUtil.isNotEmpty(context.getSourceTaskDraftList())
                    ? context.getSourceTaskDraftList() : context.getTaskDraftList();
            if (consumptionSources != null) {
                consumptionSources.stream()
                        .filter(Objects::nonNull)
                        .forEach(task -> preparer.freezeInput(
                                task, context.getBatchNo(), context.getFactoryCode(), context.getScheduleDate()));
            }
            Map<Integer, Map<String, BigDecimal>> consumptionMap =
                    new ScheduleTwoPhaseSourceWindows().consumption(consumptionSources, context.getMaxShiftOrder());
            context.setTwoPhaseConsumptionMap(consumptionMap);
        }
        this.machineAssignmentEngine.assign(context, this);
    }

    /**
     * 按已准备的排序任务直接执行机台分配，供只验证机台分配行为的单元测试复用。
     *
     * @param context  排程上下文
     * @param taskList 已准备的任务列表
     */
    public void assignPrepared(C context, List<T> taskList) {
        this.validateContext(context);
        context.setTaskDraftList(taskList);
        this.assign(context);
    }

    @Override
    public String getProductCode(T task) {
        return task.getProcessCode();
    }

    @Override
    public boolean isPresetPlanTask(T task) {
        if (task == null) {
            return false;
        }
        return task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT
                || StrUtil.contains(task.getPlanGroupKey(), "|PRESET|");
    }

    @Override
    public void sortRecalculationTasks(List<T> taskList) {
        this.rollingBaselineCoordinator.sortRecalculationTasks(taskList, this.sortRecalcByProcessCode());
    }

    @Override
    public void replayFrozenShift(C context, int shiftOrder, List<T> frozenShiftTasks,
                                  Map<String, BigDecimal> runtimeStockMap) {
        this.rollingBaselineCoordinator.replayFrozenShift(
                context, shiftOrder, frozenShiftTasks, runtimeStockMap,
                this.resolveRetainedFactSeedResult(context));
    }

    @Override
    public BigDecimal applyRecalcBaseline(C context, int startShiftOrder, BigDecimal availableToolQty,
                                          Map<String, BigDecimal> runtimeStockMap) {
        return this.rollingBaselineCoordinator.applyRecalcBaseline(
                context, startShiftOrder, availableToolQty, runtimeStockMap,
                this.resolveRetainedFactSeedResult(context),
                this.getTotalToolParamCode(), this.getVehicleRateParamCode(),
                this.getDefaultCurlLengthParamCode(), this.getCalcScale(),
                this.shouldDeductFloorTasksInRolling());
    }

    @Override
    public T selectNextTask(List<T> remainingTaskList, C context, int assignmentSequence) {
        return this.selectNextTaskByBaseSortIndex(remainingTaskList, context, assignmentSequence);
    }

    @Override
    public void finishAssignment(C context) {
        this.twoPhaseCoordinator.recalculateDeferredChainTimes(context, this.taskChainScheduleService, this.log);
        if (context.isTwoPhaseEnabled() && !new ScheduleTwoPhaseInvariant().validFinalAssignments(context)) {
            throw new ServiceException(I18nUtil.getMessage(this.getTwoPhaseI18nPrefix() + ".invalidAssignment"));
        }
        this.afterFinishAssignment(context);
    }

    @Override
    public void afterBaseAssignmentAttempt(C context, T task) {
        this.twoPhaseCoordinator.afterBaseAssignmentAttempt(
                context, task, this.isPlanQtyCarryoverEnabled(context),
                this.getTwoPhaseI18nPrefix(), this::newRuleTrace);
    }

    @Override
    public void expandExtraInPlace(Integer shiftOrder, List<T> shiftTaskList, C context) {
        this.expandExtraInPlace(shiftOrder, shiftTaskList, context, task -> true);
    }

    @Override
    public void expandExtraInPlace(Integer shiftOrder, List<T> shiftTaskList, C context, Predicate<T> taskFilter) {
        this.twoPhaseCoordinator.expandExtraInPlace(
                shiftOrder, shiftTaskList, context, this, this.taskChainScheduleService,
                this.constraintCalculator, this.machineAssignmentEngine,
                this.filterRetainedFactInTwoPhase(), this.useTaskOverloadInTwoPhase(),
                this.fallbackRemainOnNullInExpand(), this.getStandingHoursParamCode(),
                this.getTwoPhaseI18nPrefix(), this::newRuleTrace, taskFilter);
    }

    @Override
    public void advanceExistingSpecsFutureDemand(Integer shiftOrder, List<T> shiftTaskList, C context) {
        this.twoPhaseCoordinator.advanceExistingSpecsFutureDemand(
                shiftOrder, shiftTaskList, context, this, this.taskChainScheduleService,
                this.constraintCalculator, this.machineAssignmentEngine,
                this.filterRetainedFactInTwoPhase(), this.useTaskOverloadInTwoPhase(),
                this.fallbackRemainOnNullInExpand(), this.getStandingHoursParamCode(),
                this.getTwoPhaseI18nPrefix(), this::newRuleTrace);
    }

    @Override
    public void prepareBaseCarryTasks(Integer shiftOrder, List<T> tasks, C context) {
        this.twoPhaseCoordinator.prepareBaseCarryTasks(
                shiftOrder, tasks, context, this.filterRetainedFactInTwoPhase(),
                this.isPlanQtyCarryoverEnabled(context), this);
    }

    @Override
    public void settleNonAssignedTaskToolLedger(C context, T task) {
        if (context == null || task == null || StrUtil.isBlank(task.getUnplannedReasonCode())) {
            return;
        }
        this.settleUnplannedTaskToolState(task, context);
    }

    @Override
    public void recalculateShiftPlans(C context, List<T> shiftTaskList, Map<String, BigDecimal> runtimeStockMap) {
        this.twoPhaseCoordinator.recalculateShiftPlans(
                context, shiftTaskList, runtimeStockMap, this.planCalcService,
                this.machineAssignmentEngine, this, this.fallbackEngineOnNullPlanCalc(),
                this, this.getTwoPhaseI18nPrefix(), this::newRuleTrace);
    }

    @Override
    public void recalculateTaskPlanQty(C context, T task, ISchedulePlanQtyStrategy<C, T> strategy) {
        SchedulePlanQtyResultModel result = strategy.calculate(task, context);
        this.applyRuntimePlanQtyResult(task, result);
    }

    @Override
    public Map<Integer, List<ScheduleShiftToolDemand>> snapshotShiftToolDemand(C context) {
        return this.toolLedgerHelper.snapshotShiftToolDemand(
                context, this.getMaxShiftOrder(), this::resolveCurlLength);
    }

    @Override
    public BigDecimal prepareShiftToolLedger(C context, Integer shiftOrder, BigDecimal availableToolQtyBeforeShift,
                                             List<ScheduleShiftToolDemand> currentShiftDemandList) {
        return this.toolLedgerHelper.prepareShiftToolLedger(
                context, shiftOrder, availableToolQtyBeforeShift, currentShiftDemandList,
                this.getVehicleRateParamCode(), this.getCalcScale(), this.getMaxShiftOrder(),
                this.getProductLabel(), this::newRuleTrace);
    }

    @Override
    public void closeShiftInventory(C context, Integer shiftOrder, List<T> shiftTaskList,
                                    Map<String, BigDecimal> runtimeStockMap) {
        this.toolLedgerHelper.closeShiftInventory(
                context, shiftOrder, shiftTaskList, runtimeStockMap,
                this.machineAssignmentEngine, this, this.getTwoPhaseI18nPrefix() + ".shiftClose");
    }

    @Override
    public boolean isMachineAssignmentRequired(T task) {
        return this.machineAssignmentEngine.isMachineAssignmentRequired(task);
    }

    @Override
    public void assignSingleTask(T task, C context) {
        if (task == null || context == null) {
            return;
        }
        if (this.nvl(task.getPlanQty()).compareTo(BigDecimal.ZERO) <= 0
                && this.nvl(task.getToolOverflowQty()).compareTo(BigDecimal.ZERO) <= 0) {
            // 零计划任务只保留解释，不执行硬约束过滤，避免资料不匹配被误写为未排任务。
            this.fillDefaultMachineForZeroPlanTask(task, context);
            context.getCandidateTraceMap().put(task.getBusinessKey(), Collections.emptyList());
            this.addAssignTrace(context, task, "SKIP", null,
                    this.getNoProductionNeededCode(), this.getNoProductionNeededDesc());
            return;
        }
        this.validateUsedShiftResources(task, context);
        String productBindingMachine = context.resolveProductMachineBinding(task.getProcessCode(),
                this.normalizeShiftOrder(task.getShiftOrder()));
        if (StrUtil.isNotBlank(productBindingMachine)) {
            // 自动排程已有产品绑定时统一重新走候选过滤，避免预置机台绕过绑定机台的硬约束判断。
            task.setMachineCode(null);
            this.assignByFilterAndScore(task, context);
            return;
        }
        if (task.isUnassigned()) {
            this.assignByFilterAndScore(task, context);
            return;
        }
        M presetCandidate = this.findCandidateByMachineCode(
                context.getMachineCandidateList(), task.getMachineCode());
        if (!this.isMachineShiftOpen(task, context, presetCandidate)) {
            // 预置机台同样不能绕过机台开机班次；清除预置值后复用完整候选与顺延规则。
            task.setMachineCode(null);
            this.assignByFilterAndScore(task, context);
            return;
        }
        M candidate = this.resolvePresetMachineCandidate(task, context);
        context.getCandidateTraceMap().put(task.getBusinessKey(), Collections.singletonList(candidate));
        this.addAssignTrace(context, task, "PASS", task.getMachineCode(), null, null);
        this.bindSmallGlueMachine(context, task, task.getMachineCode(), null, Collections.singletonList(candidate));
        this.appendTaskWithCapacityOverflow(task, candidate, Collections.singletonList(candidate),
                this.resolveMachineFilterRule(context), this.resolveMachineScoreStrategy(context),
                context, "预置机台");
    }

    /**
     * 对未预置机台的任务执行候选过滤与评分，选择最优机台承接。
     *
     * @param task    待排任务
     * @param context 排程上下文
     */
    protected void assignByFilterAndScore(T task, C context) {
        if (task.getShiftOrder() == null) {
            // 未指定班次的新增任务从第一班开始尝试，保证开机班次硬约束有明确匹配目标。
            task.setShiftOrder(1);
        }
        List<M> candidateList = context.getMachineCandidateList();
        if (CollUtil.isEmpty(candidateList)) {
            this.log.warn("[{}_MACHINE_ASSIGN] 工厂无可用机台候选列表，任务[{}]标记无可用机台",
                    this.getDomainTag(), task.getBusinessKey());
            context.getCandidateTraceMap().put(task.getBusinessKey(), Collections.emptyList());
            this.addAssignTrace(context, task, "REJECT", null,
                    this.getNoAvailableMachineCode(), this.getNoAvailableMachineDesc());
            this.logMachineAssignSummary(context, task, Collections.emptyList(), Collections.emptyList(),
                    null, "REJECT", this.getNoAvailableMachineCode(), this.getNoAvailableMachineDesc());
            this.markNoAvailableMachine(task);
            return;
        }
        IScheduleMachineFilterRule<C, T, M> filterRule = this.resolveMachineFilterRule(context);
        IScheduleMachineScoreStrategy<C, T, M> scoreStrategy = this.resolveMachineScoreStrategy(context);
        long evaluateStartMs = System.currentTimeMillis();
        ScheduleCandidateEvaluationResult<M> evaluationResult = this.evaluate(
                context, task, candidateList, filterRule, scoreStrategy);
        long evaluateMs = System.currentTimeMillis() - evaluateStartMs;
        if (evaluateMs >= SLOW_LOG_THRESHOLD_MS) {
            this.log.info("[{}_PERF] 候选评估慢调用 batchNo={}, businessKey={}, shiftOrder={}, ms={}",
                    this.getDomainTag(), context.getBatchNo(), task.getBusinessKey(), task.getShiftOrder(), evaluateMs);
        }
        List<M> candidates = evaluationResult.getAllCandidates();
        List<M> passedCandidates = this.candidateCapacityHelper.restrictPassedCandidatesByProductBinding(
                task, context, candidates, evaluationResult.getPassedCandidates(), this.getCandidateCapacityConfig(),
                this.machineAssignmentEngine, this::isSharedMachineShiftMismatch);
        boolean productBindingCapacityBlocked = this.isProductBindingCapacityBlocked(task, context, candidates);
        List<M> carryoverCandidates = productBindingCapacityBlocked
                ? Collections.singletonList(this.candidateCapacityHelper.findProductBindingCandidate(
                task, context, candidates, this.getCandidateCapacityConfig(), this.machineAssignmentEngine))
                : candidateList;
        carryoverCandidates = carryoverCandidates.stream().filter(Objects::nonNull).collect(Collectors.toList());
        if (passedCandidates.isEmpty()) {
            this.handleNoPassedCandidates(task, context, candidates, carryoverCandidates,
                    productBindingCapacityBlocked, filterRule, scoreStrategy);
            return;
        }
        String originalSmallGlueMachine = this.resolveSmallGlueBoundMachine(task, context);
        passedCandidates = this.sortPassedCandidatesForDomain(task, context, passedCandidates);
        M bestCandidate = passedCandidates.get(0);
        boolean hasFullCapacityFit = passedCandidates.stream()
                .anyMatch(c -> Boolean.TRUE.equals(c.getEvidence().get("fullCapacityFit")));
        bestCandidate.getEvidence().put("selectPolicyMode", hasFullCapacityFit ? "足额优先" : "全员不足额按评分");
        this.bindSmallGlueMachine(context, task, bestCandidate.getMachineCode(), originalSmallGlueMachine, candidates);
        if (task.getShiftOrder() == null) {
            task.setShiftOrder(1);
        }
        this.log.info("[{}_MACHINE_ASSIGN] 任务[{}]选中机台[{}]，评分={}",
                this.getDomainTag(), task.getBusinessKey(), bestCandidate.getMachineCode(), bestCandidate.getScore());
        this.logMachineAssignSummary(context, task, candidates, passedCandidates, bestCandidate, "PASS", null, null);
        this.addAssignTrace(context, task, "PASS", bestCandidate.getMachineCode(), null, null);
        this.appendTaskWithCapacityOverflow(task, bestCandidate, passedCandidates, filterRule, scoreStrategy,
                context, "普通排产");
    }

    @Override
    public void fillCurrentShiftIdleCapacity(Integer currentShiftOrder,
                                             Map<Integer, List<T>> shiftTaskMap,
                                             C context) {
        if (currentShiftOrder == null || context == null || shiftTaskMap == null) {
            return;
        }
        int targetShiftOrder = this.normalizeShiftOrder(currentShiftOrder);
        if (!this.isEarlyFillEnabled(context) || targetShiftOrder >= this.getMaxShiftOrder()
                || CollUtil.isEmpty(context.getMachineCandidateList())) {
            return;
        }
        IScheduleMachineFilterRule<C, T, M> filterRule = this.resolveMachineFilterRule(context);
        IScheduleMachineScoreStrategy<C, T, M> scoreStrategy = this.resolveMachineScoreStrategy(context);
        int earlyFillIndex = 1;
        boolean hasAssigned = true;
        while (hasAssigned) {
            hasAssigned = false;
            for (M machineCandidate : context.getMachineCandidateList()) {
                if (machineCandidate == null || StrUtil.isBlank(machineCandidate.getMachineCode())) {
                    continue;
                }
                T sourceTask = this.selectFutureEarlyFillTask(targetShiftOrder, shiftTaskMap, context,
                        filterRule, scoreStrategy, machineCandidate.getMachineCode(), earlyFillIndex);
                if (sourceTask == null) {
                    continue;
                }
                int sourceShiftOrder = this.normalizeShiftOrder(sourceTask.getShiftOrder());
                M runtimeCandidate = this.resolveEarlyFillRuntimeCandidate(sourceTask, targetShiftOrder,
                        sourceShiftOrder, context, filterRule, scoreStrategy,
                        machineCandidate.getMachineCode(), earlyFillIndex);
                if (runtimeCandidate == null || this.nvl(runtimeCandidate.getRemainCapacity()).compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                BigDecimal sourcePlanQty = this.nvl(sourceTask.getPlanQty());
                BigDecimal capacityLimitedQty = sourcePlanQty.min(this.nvl(runtimeCandidate.getRemainCapacity()));
                T earlyFillLogTask = this.copyFutureEarlyFillTask(sourceTask, targetShiftOrder,
                        capacityLimitedQty, sourceShiftOrder, earlyFillIndex, runtimeCandidate.getMachineCode());
                this.refreshDemandPolicyIfNeeded(earlyFillLogTask, context);
                BigDecimal capacityAllowedQty = this.resolveResourceQuantity(
                        earlyFillLogTask, sourcePlanQty, capacityLimitedQty);
                boolean demandOnlyEarlyFill = this.supportsDemandOnlyPolicy()
                        && ScheduleDemandOnlyQuantityPolicy.enabled(earlyFillLogTask);
                boolean pureTailEarlyFillTask = this.isTailTask(earlyFillLogTask);
                boolean quotaCappedEarlyFillTask = Boolean.TRUE.equals(sourceTask.getTailQuotaCappedFlag())
                        || Boolean.TRUE.equals(earlyFillLogTask.getTailQuotaCappedFlag());
                boolean tailEarlyFillTask = pureTailEarlyFillTask || quotaCappedEarlyFillTask;
                BigDecimal earlyFillTailMinPlanQty = this.resolveEffectiveTailMinPlanQty(earlyFillLogTask);
                if (earlyFillTailMinPlanQty.signum() <= 0) {
                    earlyFillTailMinPlanQty = this.resolveEffectiveTailMinPlanQty(sourceTask);
                }
                BigDecimal effectiveEarlyFillTailMinFloor = !pureTailEarlyFillTask && quotaCappedEarlyFillTask
                        ? earlyFillTailMinPlanQty.min(sourcePlanQty.setScale(0, RoundingMode.FLOOR))
                        : earlyFillTailMinPlanQty;
                if (!demandOnlyEarlyFill && tailEarlyFillTask && effectiveEarlyFillTailMinFloor.signum() > 0
                        && capacityAllowedQty.signum() > 0
                        && capacityAllowedQty.compareTo(effectiveEarlyFillTailMinFloor) < 0) {
                    capacityAllowedQty = effectiveEarlyFillTailMinFloor;
                }
                this.refreshPostTailTargetDecision(context, earlyFillLogTask);
                if (Boolean.TRUE.equals(earlyFillLogTask.getPostTailShiftBlocked())) {
                    continue;
                }
                T earlyFillToolCheckTask = this.useTargetTaskForEarlyFillToolCheck() ? earlyFillLogTask : sourceTask;
                BigDecimal assignedQty = this.limitPlanQtyByCurrentTool(
                        earlyFillToolCheckTask, context, capacityAllowedQty, "提前补产",
                        earlyFillLogTask.getBusinessKey(), targetShiftOrder);
                if (assignedQty.compareTo(BigDecimal.ZERO) <= 0) {
                    this.logMachineAssignFinal(context, earlyFillLogTask, runtimeCandidate.getMachineCode(),
                            sourcePlanQty, capacityLimitedQty, capacityAllowedQty, BigDecimal.ZERO, sourcePlanQty,
                            sourcePlanQty, targetShiftOrder, "EARLY_FILL_TOOL_BLOCKED");
                    continue;
                }
                T earlyFillTask = this.copyFutureEarlyFillTask(sourceTask, targetShiftOrder, assignedQty,
                        sourceShiftOrder, earlyFillIndex, runtimeCandidate.getMachineCode());
                this.refreshDemandPolicyIfNeeded(earlyFillTask, context);
                this.refreshPostTailTargetDecision(context, earlyFillTask);
                if (Boolean.TRUE.equals(earlyFillTask.getPostTailShiftBlocked())) {
                    continue;
                }
                this.validateUsedShiftResources(earlyFillTask, context);
                this.applyCapacitySplitResult(earlyFillTask, sourcePlanQty, assignedQty,
                        this.nvl(runtimeCandidate.getRemainCapacity()),
                        this.nvl(runtimeCandidate.getMachineSpeed()), "后续班次提前补产");
                this.settleAssignedTaskToolState(earlyFillTask, context, "提前补产");
                this.addContextTask(context, earlyFillTask);
                this.mergeSelectedCandidateTrace(context, earlyFillTask, runtimeCandidate);
                this.logMachineAssignFinal(context, earlyFillTask, runtimeCandidate.getMachineCode(),
                        sourcePlanQty, capacityLimitedQty, capacityAllowedQty, assignedQty,
                        sourcePlanQty.subtract(assignedQty).max(BigDecimal.ZERO), BigDecimal.ZERO,
                        targetShiftOrder, "EARLY_FILL");
                this.candidateCapacityHelper.appendTaskNodeToChain(
                        earlyFillTask, runtimeCandidate, context, this.taskChainScheduleService,
                        this.getCandidateCapacityConfig());
                context.recordProductMachineBinding(earlyFillTask.getProcessCode(), targetShiftOrder,
                        runtimeCandidate.getMachineCode());
                this.appendCapacityDeductProcessLog(context, earlyFillTask, runtimeCandidate, sourcePlanQty,
                        capacityLimitedQty, capacityAllowedQty, assignedQty,
                        sourcePlanQty.subtract(assignedQty).max(BigDecimal.ZERO),
                        "第" + sourceShiftOrder + "班提前补产到第" + targetShiftOrder + "班");
                this.deductFutureTaskPlan(sourceTask, assignedQty, shiftTaskMap, context);
                this.addFutureEarlyFillTrace(context, earlyFillTask, sourceTask, targetShiftOrder,
                        sourceShiftOrder, runtimeCandidate.getMachineCode(), assignedQty);
                hasAssigned = true;
                earlyFillIndex++;
            }
        }
    }

    /**
     * 处理当前班选中机台承接、工装限制与容量溢出顺延。
     *
     * @param task                 当前任务
     * @param selectedCandidate    选中机台
     * @param firstShiftCandidates 原始班次候选机台列表
     * @param filterRule           机台过滤规则
     * @param scoreStrategy        机台评分策略
     * @param context              排程上下文
     * @param taskSource           任务来源
     */
    protected void appendTaskWithCapacityOverflow(T task,
                                                  M selectedCandidate,
                                                  List<M> firstShiftCandidates,
                                                  IScheduleMachineFilterRule<C, T, M> filterRule,
                                                  IScheduleMachineScoreStrategy<C, T, M> scoreStrategy,
                                                  C context,
                                                  String taskSource) {
        long appendStartMs = System.currentTimeMillis();
        BigDecimal originalToolOverflowQty = this.nvl(task.getToolOverflowQty());
        this.finalizeSelectedTaskPlan(task, selectedCandidate, context, taskSource);
        BigDecimal currentShiftPlanQty = this.nvl(task.getPlanQty());
        BigDecimal toolOverflowQty = this.nvl(task.getToolOverflowQty());
        BigDecimal requestQtyForLog = currentShiftPlanQty.add(toolOverflowQty);
        Integer startShiftOrder = task.getShiftOrder() == null ? 1 : task.getShiftOrder();
        ScheduleTaskAllocationDecision initialDecision = this.allocationDecisionCalculator.calculate(
                currentShiftPlanQty, toolOverflowQty, BigDecimal.ZERO);
        if (initialDecision.isZeroPlan()) {
            if (this.tryMarkQuotaExhaustedUnplanned(task, context)) {
                return;
            }
            this.registerTailQuotaAssignment(task, context, BigDecimal.ZERO);
            this.appendZeroPlanTask(task, selectedCandidate, context, startShiftOrder);
            return;
        }
        if (initialDecision.isToolOnlyOverflow()) {
            this.registerTailQuotaAssignment(task, context, BigDecimal.ZERO);
            this.settleAssignedTaskToolState(task, context, taskSource);
            this.logMachineAssignFinal(context, task, selectedCandidate.getMachineCode(), requestQtyForLog,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, toolOverflowQty, toolOverflowQty,
                    startShiftOrder, "TOOL_ONLY_OVERFLOW");
            if (context.isTwoPhaseEnabled()) {
                this.finishTwoPhaseBaseAttempt(context, task, BigDecimal.ZERO);
                return;
            }
            this.appendCarryoverQty(task, selectedCandidate, firstShiftCandidates, filterRule, scoreStrategy,
                    context, toolOverflowQty, BigDecimal.ZERO, toolOverflowQty, startShiftOrder, false);
            return;
        }

        BigDecimal capacityOverflowQty = BigDecimal.ZERO;
        BigDecimal capacityLimitedQtyForLog = BigDecimal.ZERO;
        BigDecimal capacityAssignedQtyForLog = BigDecimal.ZERO;
        BigDecimal actualAssignedQtyForLog = BigDecimal.ZERO;
        task.setShiftOrder(startShiftOrder);
        if (currentShiftPlanQty.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal machineSpeed = this.resolveMachineSpeed(task, selectedCandidate, context);
            M runtimeCandidate = this.copyCandidate(selectedCandidate);
            runtimeCandidate.setMachineSpeed(machineSpeed);
            runtimeCandidate.setRemainCapacity(this.resolveRemainCapacity(task, context, runtimeCandidate, machineSpeed));
            BigDecimal remainCapacity = this.nvl(runtimeCandidate.getRemainCapacity());
            ScheduleCapacityAllocationResult allocationResult = this.machineCapacityAllocator.allocate(
                    task, remainCapacity);
            BigDecimal capacityLimitedQty = allocationResult.getAssignedPlanQty();
            boolean tailQuotaCapped = Boolean.TRUE.equals(task.getTailQuotaCappedFlag());
            boolean twoPhaseNormalTask = context.isTwoPhaseEnabled() && !this.isTailTask(task)
                    && task.getSettlementMode() != ScheduleSettlementMode.POST_LOSS_PRESET
                    && task.getSettlementMode() != ScheduleSettlementMode.POST_LOSS_CARRY;
            BigDecimal assignedQty = this.constraintCalculator.roundUpLimitedPlanQty(currentShiftPlanQty,
                    capacityLimitedQty, this.resolveCurlLength(task), this.isTailTask(task) || tailQuotaCapped);
            if (context.isTwoPhaseEnabled() && (this.isTailTask(task) || tailQuotaCapped
                    || task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_PRESET
                    || task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY)) {
                assignedQty = currentShiftPlanQty.min(capacityLimitedQty).max(BigDecimal.ZERO)
                        .setScale(0, RoundingMode.FLOOR);
            }
            if (twoPhaseNormalTask && !tailQuotaCapped) {
                ScheduleTwoPhaseQuantityCalculator quantities = new ScheduleTwoPhaseQuantityCalculator();
                assignedQty = this.useTaskOverloadInTwoPhase()
                        ? quantities.calculateAllowedPlanQty(task, currentShiftPlanQty,
                        this.resolveCurlLength(task), capacityLimitedQty)
                        : quantities.calculateAllowedPlanQty(currentShiftPlanQty,
                        this.resolveCurlLength(task), capacityLimitedQty);
                if (task.getSettlementMode() != ScheduleSettlementMode.POST_LOSS_CARRY
                        && !(this.supportsDemandOnlyPolicy() && ScheduleDemandOnlyQuantityPolicy.enabled(task))
                        && assignedQty.signum() > 0 && assignedQty.compareTo(this.nvl(task.getMinStartQty())) < 0) {
                    assignedQty = BigDecimal.ZERO;
                }
            }
            boolean demandOnly = this.supportsDemandOnlyPolicy()
                    && ScheduleDemandOnlyQuantityPolicy.enabled(task);
            if (demandOnly) {
                assignedQty = ScheduleDemandOnlyQuantityPolicy.capacity(task, currentShiftPlanQty, capacityLimitedQty);
                assignedQty = this.limitPlanQtyByCurrentTool(task, context, assignedQty, taskSource,
                        task.getBusinessKey(), task.getShiftOrder());
                this.acceptTrialMinimumAssignment(task, assignedQty);
                task.getDemandOnlyEvidence().put("capacityLimitedQty", capacityLimitedQty);
                task.getDemandOnlyEvidence().put("actualAssignedQty", assignedQty);
                task.getDemandOnlyEvidence().put("capacityOveruseQty",
                        assignedQty.subtract(remainCapacity).max(BigDecimal.ZERO));
            }
            BigDecimal tailMinPlanQty = this.resolveEffectiveTailMinPlanQty(task);
            BigDecimal effectiveTailMinFloor = toolOverflowQty.signum() > 0
                    ? tailMinPlanQty.min(currentShiftPlanQty.setScale(0, RoundingMode.FLOOR))
                    : tailMinPlanQty;
            boolean tailMinFloorApplied = !demandOnly
                    && (this.isTailTask(task) || tailQuotaCapped)
                    && assignedQty.signum() > 0 && effectiveTailMinFloor.signum() > 0
                    && assignedQty.compareTo(effectiveTailMinFloor) < 0;
            if (tailMinFloorApplied) {
                assignedQty = effectiveTailMinFloor;
            }
            if (tailQuotaCapped) {
                assignedQty = assignedQty.min(currentShiftPlanQty.max(effectiveTailMinFloor)).max(BigDecimal.ZERO);
            }
            if (this.resolvePostLossQuotaCapEnabled(task, context)) {
                BigDecimal beforePostLossCapQty = assignedQty;
                assignedQty = this.constraintCalculator.capByTailQuota(assignedQty,
                        this.resolveTailQuotaAvailableExcludingSelf(task, context));
                if ((this.isTailTask(task) || tailQuotaCapped)
                        && assignedQty.compareTo(beforePostLossCapQty) < 0
                        && assignedQty.signum() > 0 && effectiveTailMinFloor.signum() > 0
                        && assignedQty.compareTo(effectiveTailMinFloor) < 0) {
                    assignedQty = effectiveTailMinFloor.min(beforePostLossCapQty);
                }
            }
            capacityLimitedQtyForLog = capacityLimitedQty;
            capacityAssignedQtyForLog = assignedQty;
            capacityOverflowQty = currentShiftPlanQty.subtract(assignedQty).max(BigDecimal.ZERO);
            if (assignedQty.compareTo(BigDecimal.ZERO) > 0) {
                actualAssignedQtyForLog = assignedQty;
                this.applyCapacitySplitResult(task, currentShiftPlanQty, assignedQty, remainCapacity, machineSpeed,
                        capacityOverflowQty.compareTo(BigDecimal.ZERO) > 0 ? "当前班产能受限" : "当前班选中机台承接");
                if (originalToolOverflowQty.compareTo(BigDecimal.ZERO) > 0) {
                    task.setPlanQty(assignedQty);
                }
                this.settleAssignedTaskToolState(task, context, taskSource);
                if (context.isTwoPhaseEnabled()) {
                    new ScheduleTwoPhaseQuantityCalculator().recordBaseAssignment(task, assignedQty,
                            task.getBaseRequired());
                }
                this.addContextTask(context, task);
                this.mergeSelectedCandidateTrace(context, task, runtimeCandidate);
                this.addCapacitySplitTrace(context, task, currentShiftPlanQty, capacityLimitedQty, assignedQty,
                        assignedQty, capacityOverflowQty, remainCapacity, runtimeCandidate.getMachineCode(), true);
                this.bindSmallGlueMachine(context, task, runtimeCandidate.getMachineCode(),
                        this.resolveSmallGlueBoundMachine(task, context), null);
                this.addAssignTrace(context, task, "PASS", runtimeCandidate.getMachineCode(), null, null);
                this.taskChainScheduleService.appendAutoTask(task, runtimeCandidate, context);
                this.recordProductMachineBindingOrHandover(context, task, startShiftOrder,
                        runtimeCandidate.getMachineCode());
                this.appendCapacityDeductProcessLog(context, task, runtimeCandidate, currentShiftPlanQty,
                        capacityLimitedQty, assignedQty, assignedQty, capacityOverflowQty,
                        capacityOverflowQty.compareTo(BigDecimal.ZERO) > 0
                                ? "当前班产能受限拆分" : "当前班选中机台承接");
            }
        }

        this.registerTailQuotaAssignment(task, context, actualAssignedQtyForLog);
        this.logMachineAssignFinal(context, task, selectedCandidate.getMachineCode(), requestQtyForLog,
                capacityLimitedQtyForLog, capacityAssignedQtyForLog, actualAssignedQtyForLog,
                requestQtyForLog.subtract(actualAssignedQtyForLog).max(BigDecimal.ZERO),
                this.nvl(task.getToolOverflowQty()), startShiftOrder, "CURRENT_SHIFT");

        if (context.isTwoPhaseEnabled()) {
            this.finishTwoPhaseBaseAttempt(context, task, actualAssignedQtyForLog);
            return;
        }
        ScheduleTaskAllocationDecision finalDecision = this.allocationDecisionCalculator.calculate(
                currentShiftPlanQty, toolOverflowQty, capacityOverflowQty);
        BigDecimal carryoverQty = finalDecision.getCarryoverQty();
        if (carryoverQty.compareTo(BigDecimal.ZERO) > 0) {
            this.appendCarryoverQty(task, selectedCandidate, firstShiftCandidates, filterRule, scoreStrategy, context,
                    carryoverQty, capacityOverflowQty, toolOverflowQty, startShiftOrder, false);
        }
        long appendElapsedMs = System.currentTimeMillis() - appendStartMs;
        if (appendElapsedMs >= SLOW_LOG_THRESHOLD_MS) {
            this.log.info("[" + this.getDomainTag() + "_PERF] 顺延拆分慢调用 batchNo={}, businessKey={}, shiftOrder={}, ms={}",
                    context.getBatchNo(), task.getBusinessKey(), startShiftOrder, appendElapsedMs);
        }
    }

    /**
     * 将未承接完的溢出量或整班受阻计划量顺延至后续班次（或同班其他机台）。
     *
     * @param sourceTask               来源任务
     * @param selectedCandidate        来源班次选中机台
     * @param firstShiftCandidates     来源班次候选机台列表
     * @param filterRule               机台过滤规则
     * @param scoreStrategy            机台评分策略
     * @param context                  排程上下文
     * @param carryoverQty             待顺延计划量
     * @param capacityOverflowQty      产能溢出量
     * @param toolOverflowQty          工装溢出量
     * @param sourceShiftOrder         来源班次
     * @param capacityBlockedCarryover 是否整班受阻顺延
     */
    protected void appendCarryoverQty(T sourceTask,
                                      M selectedCandidate,
                                      List<M> firstShiftCandidates,
                                      IScheduleMachineFilterRule<C, T, M> filterRule,
                                      IScheduleMachineScoreStrategy<C, T, M> scoreStrategy,
                                      C context,
                                      BigDecimal carryoverQty,
                                      BigDecimal capacityOverflowQty,
                                      BigDecimal toolOverflowQty,
                                      Integer sourceShiftOrder,
                                      boolean capacityBlockedCarryover) {
        BigDecimal remainingQty = this.nvl(carryoverQty);
        if (context.isTwoPhaseEnabled()) {
            if (sourceTask.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY) {
                this.appendTwoPhaseLog(context, sourceTask, "BASE_ASSIGN");
                return;
            }
            new ScheduleTwoPhaseQuantityCalculator().addReason(sourceTask, "BASE_INCOMPLETE");
            sourceTask.setCopyPurpose(ScheduleCopyPurpose.UNPLANNED_DIAGNOSTIC);
            sourceTask.setBaseRemaining(remainingQty);
            sourceTask.setPlanQty(remainingQty);
            sourceTask.setBaseAssignQty(BigDecimal.ZERO);
            sourceTask.setExtraAssignQty(BigDecimal.ZERO);
            if (this.isPlanQtyCarryoverEnabled(context)) {
                Set<String> identities = this.resolveTwoPhaseSourceIdentities(sourceTask, context);
                if (selectedCandidate == null) {
                    context.getTwoPhaseCarryLedger().stageRequestQuota(sourceTask, sourceTask, remainingQty, identities);
                } else {
                    context.getTwoPhaseCarryLedger().stageQuota(sourceTask, sourceTask, remainingQty, identities);
                }
            }
            this.addContextTask(context, sourceTask);
            this.markUnplannedCapacity(sourceTask);
            this.appendTwoPhaseLog(context, sourceTask, "BASE_ASSIGN");
            return;
        }
        BigDecimal sameShiftCapacityQty = this.supportsSameShiftCapacityRelay()
                ? this.nvl(capacityOverflowQty) : BigDecimal.ZERO;
        boolean quotaLimited = false;
        String sourceType = capacityBlockedCarryover
                ? (this.nvl(capacityOverflowQty).compareTo(BigDecimal.ZERO) > 0
                ? "CAPACITY_BLOCKED_CARRYOVER" : "MACHINE_SHIFT_BLOCKED_CARRYOVER")
                : this.resolveCarryoverSourceType(capacityOverflowQty, toolOverflowQty);
        boolean planQtyCarryoverEnabled = this.isPlanQtyCarryoverEnabled(context);
        int lastTargetShiftOrder = planQtyCarryoverEnabled ? this.getMaxShiftOrder() : sourceShiftOrder;
        int overflowIndex = 1;
        boolean hasAllowedCarryoverTarget = false;
        boolean hasPostTailBlockedTarget = false;
        int firstTargetShiftOrder = sameShiftCapacityQty.compareTo(BigDecimal.ZERO) > 0
                ? sourceShiftOrder : sourceShiftOrder + 1;
        for (int shiftOrder = firstTargetShiftOrder;
             shiftOrder <= lastTargetShiftOrder && remainingQty.compareTo(BigDecimal.ZERO) > 0;
             shiftOrder++) {
            if (this.isPostTailShiftBlockedForTarget(context, sourceTask, shiftOrder)) {
                hasPostTailBlockedTarget = true;
                continue;
            }
            BigDecimal shiftProbeQty = shiftOrder == sourceShiftOrder
                    ? remainingQty.min(sameShiftCapacityQty) : remainingQty;
            if (shiftProbeQty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            hasAllowedCarryoverTarget = true;
            List<M> shiftCandidates = this.resolveShiftAssignableCandidates(sourceTask, context,
                    filterRule, scoreStrategy, firstShiftCandidates, selectedCandidate, shiftOrder, shiftProbeQty,
                    sourceShiftOrder, overflowIndex);
            for (M candidate : shiftCandidates) {
                if (remainingQty.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }
                BigDecimal candidateAssignableQty = shiftOrder == sourceShiftOrder
                        ? remainingQty.min(sameShiftCapacityQty) : remainingQty;
                if (candidateAssignableQty.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }
                BigDecimal machineSpeed = this.resolveMachineSpeed(sourceTask, candidate, context);
                M runtimeCandidate = this.copyCandidate(candidate);
                runtimeCandidate.setMachineSpeed(machineSpeed);
                T capacityProbeTask = this.copyOverflowTask(sourceTask, shiftOrder, candidateAssignableQty,
                        sourceShiftOrder, overflowIndex, candidate.getMachineCode());
                this.refreshPostTailTargetDecision(context, capacityProbeTask);
                T mergeTarget = this.findMergeTarget(context, candidate.getMachineCode(), shiftOrder, sourceTask);
                this.refreshPostTailTargetDecision(context, mergeTarget);
                runtimeCandidate.setRemainCapacity(mergeTarget == null
                        ? this.resolveRemainCapacity(capacityProbeTask, context, runtimeCandidate, machineSpeed)
                        : this.resolveRemainCapacityWithoutNewSwitch(
                        capacityProbeTask, context, runtimeCandidate, machineSpeed));
                BigDecimal remainCapacity = this.nvl(runtimeCandidate.getRemainCapacity());
                if (remainCapacity.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                BigDecimal beforeAssignQty = remainingQty;
                BigDecimal capacityLimitedQty = candidateAssignableQty.min(remainCapacity);
                this.refreshDemandPolicyIfNeeded(capacityProbeTask, context);
                BigDecimal capacityAllowedQty = this.resolveResourceQuantity(
                        capacityProbeTask, candidateAssignableQty, capacityLimitedQty);
                boolean demandOnlyCarry = this.supportsDemandOnlyPolicy()
                        && ScheduleDemandOnlyQuantityPolicy.enabled(capacityProbeTask);
                if (demandOnlyCarry && mergeTarget != null) {
                    // 原行追加只约束最终总量，不把35米再次补到每次顺延增量上。
                    BigDecimal minimumAdd = capacityProbeTask.getDemandOnlyMinimumQty()
                            .subtract(this.nvl(mergeTarget.getPlanQty())).max(BigDecimal.ZERO);
                    capacityAllowedQty = capacityLimitedQty.signum() > 0
                            ? capacityLimitedQty.setScale(0, RoundingMode.FLOOR).max(minimumAdd)
                            : BigDecimal.ZERO;
                }
                boolean tailCarryTask = this.isTailTask(capacityProbeTask)
                        || Boolean.TRUE.equals(sourceTask.getTailQuotaCappedFlag());
                BigDecimal tailMinPlanQty = this.resolveEffectiveTailMinPlanQty(capacityProbeTask);
                if (!demandOnlyCarry && tailCarryTask && tailMinPlanQty.signum() > 0
                        && capacityAllowedQty.signum() > 0) {
                    BigDecimal minimumRequiredQty = mergeTarget == null ? tailMinPlanQty
                            : tailMinPlanQty.subtract(this.nvl(mergeTarget.getPlanQty())).max(BigDecimal.ZERO);
                    if (capacityAllowedQty.compareTo(minimumRequiredQty) < 0) {
                        capacityAllowedQty = minimumRequiredQty;
                    }
                }
                String processLogTaskBusinessKey = mergeTarget == null
                        ? capacityProbeTask.getBusinessKey() : mergeTarget.getBusinessKey();
                BigDecimal quotaAvailable = this.resolveNormalTaskCapEnabled(sourceTask, context)
                        ? this.resolveTailQuotaAvailable(sourceTask, context) : null;
                BigDecimal quotaAllowedQty = this.constraintCalculator.capByTailQuota(capacityAllowedQty, quotaAvailable);
                if (tailCarryTask && mergeTarget == null && tailMinPlanQty.signum() > 0
                        && quotaAllowedQty.compareTo(capacityAllowedQty) < 0
                        && quotaAllowedQty.signum() > 0 && quotaAllowedQty.compareTo(tailMinPlanQty) < 0) {
                    quotaAllowedQty = tailMinPlanQty.min(capacityAllowedQty);
                }
                boolean quotaCutThisRow = quotaAllowedQty.compareTo(capacityAllowedQty) < 0;
                // 额度不大于请求量（含恰好相等）时，额度就是该行的约束：工装校验不得再按卷长补整。
                boolean quotaBinding = quotaAvailable != null && quotaAvailable.compareTo(capacityAllowedQty) <= 0;
                if (quotaCutThisRow) {
                    quotaLimited = true;
                }
                capacityAllowedQty = quotaAllowedQty;
                BigDecimal toolLimitedQty = this.toolLedgerHelper.limitPlanQtyByCurrentTool(
                        capacityProbeTask, context, capacityAllowedQty,
                        "MACHINE_SHIFT_BLOCKED_CARRYOVER".equals(sourceType) ? "停产顺延" : "容量/工装顺延",
                        processLogTaskBusinessKey, shiftOrder, quotaBinding,
                        this.getProductLabel(), this.getVehicleRateParamCode(), this.getCalcScale(),
                        this::resolveCurlLength, this::isTailTask, quotaAvailable,
                        this::recordTailQuotaToolOverdrawn);
                if (toolLimitedQty.compareTo(capacityAllowedQty) < 0) {
                    toolOverflowQty = remainingQty.max(this.nvl(toolOverflowQty));
                    sourceType = this.resolveCarryoverSourceType(capacityOverflowQty, toolOverflowQty);
                }
                // 工装校验会为补整卷向上取整，取整后可能超出剩余额度，实际承接量必须在取整结束后再收紧
                BigDecimal quotaClampedQty = this.constraintCalculator.capByTailQuota(toolLimitedQty, quotaAvailable);
                if (tailCarryTask && mergeTarget == null && tailMinPlanQty.signum() > 0
                        && quotaClampedQty.signum() > 0 && quotaClampedQty.compareTo(tailMinPlanQty) < 0) {
                    quotaClampedQty = tailMinPlanQty.min(toolLimitedQty);
                }
                if (quotaClampedQty.compareTo(toolLimitedQty) < 0) {
                    quotaCutThisRow = true;
                    quotaLimited = true;
                }
                BigDecimal actualAssignedQty = quotaClampedQty;
                BigDecimal overflowQty = remainingQty.subtract(actualAssignedQty).max(BigDecimal.ZERO);
                if (actualAssignedQty.compareTo(BigDecimal.ZERO) <= 0) {
                    T finalLogTask = mergeTarget == null ? capacityProbeTask : mergeTarget;
                    this.logMachineAssignFinal(context, finalLogTask, candidate.getMachineCode(), beforeAssignQty,
                            capacityLimitedQty, capacityAllowedQty, BigDecimal.ZERO, remainingQty,
                            remainingQty, shiftOrder,
                            quotaCutThisRow ? "CARRYOVER_QUOTA_BLOCKED" : "CARRYOVER_TOOL_BLOCKED");
                    continue;
                }
                BigDecimal beforeMergeQty = mergeTarget == null ? BigDecimal.ZERO : this.nvl(mergeTarget.getPlanQty());
                T targetTask;
                boolean merged = mergeTarget != null;
                if (mergeTarget != null) {
                    BigDecimal afterMergeQty = beforeMergeQty.add(actualAssignedQty);
                    this.taskChainScheduleService.changeQty(mergeTarget.getBusinessKey(),
                            afterMergeQty, shiftOrder, context);
                    context.recordProductMachineBinding(mergeTarget.getProcessCode(), shiftOrder,
                            candidate.getMachineCode());
                    mergeTarget.setPlanQty(afterMergeQty);
                    mergeTarget.setPreLossPlanQty(this.nvl(mergeTarget.getPreLossPlanQty()).add(actualAssignedQty));
                    mergeTarget.setPlanQtyBeforeToolLimit(
                            this.nvl(mergeTarget.getPlanQtyBeforeToolLimit()).add(actualAssignedQty));
                    mergeTarget.setMachineRemainCapacity(remainCapacity.subtract(actualAssignedQty).max(BigDecimal.ZERO));
                    this.registerTailQuotaAssignment(mergeTarget, context);
                    this.applyCarryoverMergeToolState(mergeTarget, actualAssignedQty, context);
                    if (capacityBlockedCarryover) {
                        mergeTarget.setCalcFormulaDesc(this.machineAssignmentEngine.appendFormulaDesc(
                                mergeTarget.getCalcFormulaDesc(), "当前班无可用承接，后续班承接"));
                    }
                    targetTask = mergeTarget;
                } else {
                    T overflowTask = this.copyOverflowTask(sourceTask, shiftOrder, actualAssignedQty,
                            sourceShiftOrder, overflowIndex, runtimeCandidate.getMachineCode());
                    this.refreshPostTailTargetDecision(context, overflowTask);
                    this.applyCapacitySplitResult(overflowTask, beforeAssignQty, actualAssignedQty, remainCapacity,
                            machineSpeed, "顺延量承接");
                    this.registerTailQuotaAssignment(overflowTask, context, actualAssignedQty);
                    if (capacityBlockedCarryover) {
                        overflowTask.setCalcFormulaDesc(this.machineAssignmentEngine.appendFormulaDesc(
                                overflowTask.getCalcFormulaDesc(), "当前班无可用承接，后续班承接"));
                    }
                    this.settleAssignedTaskToolState(overflowTask, context, "顺延新建");
                    this.addContextTask(context, overflowTask);
                    this.candidateCapacityHelper.appendTaskNodeToChain(overflowTask, runtimeCandidate, context,
                            this.taskChainScheduleService, this.getCandidateCapacityConfig());
                    context.recordProductMachineBinding(overflowTask.getProcessCode(), shiftOrder,
                            runtimeCandidate.getMachineCode());
                    targetTask = overflowTask;
                }
                this.mergeSelectedCandidateTrace(context, targetTask, runtimeCandidate);
                this.bindSmallGlueMachine(context, targetTask, runtimeCandidate.getMachineCode(),
                        this.resolveSmallGlueBoundMachine(targetTask, context), null);
                this.addAssignTrace(context, targetTask, "PASS", runtimeCandidate.getMachineCode(), null, null);
                BigDecimal afterMergeQty = this.nvl(targetTask.getPlanQty());
                remainingQty = overflowQty;
                if (!merged) {
                    this.addCapacitySplitTrace(context, targetTask, beforeAssignQty, capacityLimitedQty,
                            capacityAllowedQty, actualAssignedQty, remainingQty, remainCapacity,
                            runtimeCandidate.getMachineCode(), false);
                }
                this.appendCapacityDeductProcessLog(context, targetTask, runtimeCandidate, beforeAssignQty,
                        capacityLimitedQty, capacityAllowedQty, actualAssignedQty, remainingQty,
                        merged ? "顺延量合并承接" : "顺延量承接");
                ExtrusionAssignTraceSupport.addCarryoverTrace(context, targetTask, sourceTask, sourceType,
                        actualAssignedQty, sourceShiftOrder, shiftOrder, runtimeCandidate.getMachineCode(),
                        beforeMergeQty, afterMergeQty, merged, capacityLimitedQty, capacityAllowedQty,
                        actualAssignedQty, remainingQty, this::resolveCurlLength, this::newRuleTrace);
                ExtrusionAssignTraceSupport.logCarryoverSummary(this.log, this.getDomainTag(), context, targetTask,
                        sourceTask, sourceType, actualAssignedQty, capacityOverflowQty, toolOverflowQty,
                        sourceShiftOrder, shiftOrder, runtimeCandidate.getMachineCode(),
                        beforeMergeQty, afterMergeQty, beforeAssignQty, merged);
                this.logMachineAssignFinal(context, targetTask, runtimeCandidate.getMachineCode(), beforeAssignQty,
                        capacityLimitedQty, capacityAllowedQty, actualAssignedQty, remainingQty,
                        this.nvl(targetTask.getToolOverflowQty()), shiftOrder,
                        merged ? "CARRYOVER_MERGE" : "CARRYOVER_NEW");
                overflowIndex++;
                if (shiftOrder == sourceShiftOrder) {
                    sameShiftCapacityQty = sameShiftCapacityQty.subtract(actualAssignedQty).max(BigDecimal.ZERO);
                }
            }
        }
        if (remainingQty.compareTo(BigDecimal.ZERO) > 0) {
            if (hasPostTailBlockedTarget && !hasAllowedCarryoverTarget) {
                T unplannedTask = this.copyOverflowTask(sourceTask, this.getMaxShiftOrder(), remainingQty,
                        sourceShiftOrder, overflowIndex, this.getUnplannedStatusCode());
                unplannedTask.setPlanQty(remainingQty);
                unplannedTask.setShiftOrder(this.getMaxShiftOrder());
                unplannedTask.setMachineCode(null);
                this.refreshPostTailTargetDecision(context, unplannedTask);
                unplannedTask.setPostTailBlockedQty(remainingQty);
                unplannedTask.setUnplannedReasonCode(this.getPostTailBlockedCode());
                unplannedTask.setUnplannedReasonDesc(this.resolvePostTailBlockedReasonDesc());
                this.settleUnplannedTaskToolState(unplannedTask, context);
                this.addContextTask(context, unplannedTask);
                R postTailTrace = ExtrusionAssignTraceSupport.traceOf(context, unplannedTask, this::newRuleTrace);
                if (postTailTrace instanceof ScheduleRuleTraceModel) {
                    ((ScheduleRuleTraceModel) postTailTrace)
                            .addExplainOnlyRuleHit(this.getPostTailBlockedCode(), "REJECT",
                                    SchedulePostTailEvidenceBuilder.build(unplannedTask));
                } else {
                    postTailTrace.addRuleHit(this.getPostTailBlockedCode(), "REJECT",
                            SchedulePostTailEvidenceBuilder.build(unplannedTask));
                }
                return;
            }
            if (!planQtyCarryoverEnabled) {
                this.appendCarryoverDisabledUnplanned(sourceTask, context, remainingQty, sourceType,
                        sourceShiftOrder, overflowIndex, hasPostTailBlockedTarget, hasAllowedCarryoverTarget);
                return;
            }
            T unplannedTask = this.copyOverflowTask(sourceTask, this.getMaxShiftOrder(), remainingQty,
                    sourceShiftOrder, overflowIndex, this.getUnplannedStatusCode());
            unplannedTask.setPlanQty(remainingQty);
            unplannedTask.setShiftOrder(this.getMaxShiftOrder());
            unplannedTask.setMachineCode(null);
            if (quotaLimited) {
                this.markQuotaExhaustedUnplanned(unplannedTask);
                ExtrusionAssignTraceSupport.addCarryoverQuotaUnplannedTrace(context, unplannedTask, remainingQty,
                        sourceShiftOrder, this.resolveTailQuotaAvailable(sourceTask, context),
                        this.resolveTailQuotaLedger(sourceTask, context),
                        this.getQuotaExhaustedCode(), this.getQuotaExhaustedDesc(), this::newRuleTrace);
            } else {
                this.markCarryoverUnplanned(unplannedTask, capacityOverflowQty, toolOverflowQty, sourceType,
                        hasPostTailBlockedTarget, hasAllowedCarryoverTarget);
                if (this.nvl(toolOverflowQty).compareTo(BigDecimal.ZERO) > 0
                        && this.nvl(capacityOverflowQty).compareTo(BigDecimal.ZERO) <= 0) {
                    ExtrusionAssignTraceSupport.addToolLimitUnplannedTrace(context, unplannedTask, remainingQty,
                            sourceShiftOrder, sourceType, unplannedTask.getUnplannedReasonCode(),
                            unplannedTask.getUnplannedReasonDesc(), this::newRuleTrace);
                } else {
                    ExtrusionAssignTraceSupport.addCapacityUnplannedTrace(context, unplannedTask, remainingQty,
                            this.getCapacityNotEnoughCode(), this.getCapacityNotEnoughDesc(), this::newRuleTrace);
                }
            }
            this.settleUnplannedTaskToolState(unplannedTask, context);
            if (capacityBlockedCarryover) {
                unplannedTask.setCalcFormulaDesc(this.machineAssignmentEngine.appendFormulaDesc(
                        unplannedTask.getCalcFormulaDesc(), "6班承接结束仍有剩余"));
            }
            this.addContextTask(context, unplannedTask);
            this.buildPassedAndScoredCandidates(unplannedTask, context, filterRule, scoreStrategy);
            ExtrusionAssignTraceSupport.addCarryoverTrace(context, unplannedTask, sourceTask, sourceType, remainingQty,
                    sourceShiftOrder, this.getMaxShiftOrder(), null, BigDecimal.ZERO, BigDecimal.ZERO, false,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, remainingQty,
                    this::resolveCurlLength, this::newRuleTrace);
            ExtrusionAssignTraceSupport.logCarryoverSummary(this.log, this.getDomainTag(), context, unplannedTask,
                    sourceTask, sourceType, remainingQty, capacityOverflowQty, toolOverflowQty,
                    sourceShiftOrder, this.getMaxShiftOrder(), null, BigDecimal.ZERO, BigDecimal.ZERO, remainingQty, false);
            this.addAssignTrace(context, unplannedTask, "REJECT", null,
                    unplannedTask.getUnplannedReasonCode(), unplannedTask.getUnplannedReasonDesc());
        }
    }

    // ==================== 公共协作方法与默认实现 ====================

    @Override
    protected ScheduleMachineRuleContext<T, C> buildRuleContext(T task, C context) {
        ScheduleMachineRuleContext<T, C> ruleContext = new ScheduleMachineRuleContext<>();
        ruleContext.setTaskDraft(task);
        ruleContext.setScheduleContext(context);
        return ruleContext;
    }

    @Override
    public void recordFilterResult(C context, T task, M candidate, ScheduleRuleResult result) {
        ExtrusionAssignTraceSupport.addFilterTrace(context, task, candidate,
                result.isPassed() ? "PASS" : "REJECT",
                result.getReasonCode(), result.getReasonDesc(), this::newRuleTrace);
    }

    @Override
    public void recordScoreResult(C context, T task, M candidate, ScheduleScoreResult result) {
        ExtrusionAssignTraceSupport.addScoreTrace(context, task, candidate, result, this::newRuleTrace);
    }

    @Override
    public void recordCandidateTrace(C context, T task, List<M> candidates) {
        context.getCandidateTraceMap().put(task.getBusinessKey(), candidates);
    }

    @Override
    protected boolean isShiftAvailable(C context, int shiftOrder) {
        if (context == null) {
            return false;
        }
        return context.getWorkCalendarStoppedShiftOrderSet() == null
                || !context.getWorkCalendarStoppedShiftOrderSet().contains(shiftOrder);
    }

    @Override
    protected void prepareCandidatesForTask(T task, C context, List<M> candidates) {
        this.candidateCapacityHelper.prepareCandidatesForTask(
                task, context, candidates, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
        this.populateCapacityFitEvidence(task, candidates);
    }

    private void populateCapacityFitEvidence(T task, List<M> candidates) {
        if (task == null || CollUtil.isEmpty(candidates)) {
            return;
        }
        BigDecimal requiredQty = task.getPlanQty() == null ? BigDecimal.ZERO : task.getPlanQty();
        for (M candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            BigDecimal remainCapacity = candidate.getRemainCapacity() == null
                    ? BigDecimal.ZERO : candidate.getRemainCapacity();
            boolean fullCapacityFit = requiredQty.signum() > 0 && remainCapacity.signum() > 0
                    && remainCapacity.add(ExtrusionShiftChainSequenceOptimizer.FULL_CAPACITY_EPSILON)
                    .compareTo(requiredQty) >= 0;
            String capacityFitMode;
            BigDecimal capacityGapQty;
            if (remainCapacity.signum() <= 0) {
                capacityFitMode = "NONE";
                capacityGapQty = requiredQty.max(BigDecimal.ZERO);
            } else if (fullCapacityFit) {
                capacityFitMode = "FULL";
                capacityGapQty = BigDecimal.ZERO;
            } else {
                capacityFitMode = "PARTIAL";
                capacityGapQty = requiredQty.subtract(remainCapacity).max(BigDecimal.ZERO);
            }
            candidate.getEvidence().put("fullCapacityFit", fullCapacityFit);
            candidate.getEvidence().put("capacityFitMode", capacityFitMode);
            candidate.getEvidence().put("capacityGapQty", capacityGapQty);
        }
    }

    @Override
    public BigDecimal resolveEffectiveShiftMaxCapacity(T task, C context, M candidate) {
        return this.candidateCapacityHelper.resolveEffectiveShiftMaxCapacity(
                task, context, candidate, this.getCandidateCapacityConfig());
    }

    @Override
    public BigDecimal resolveMaintenanceHours(T task, M candidate) {
        return this.candidateCapacityHelper.resolveMaintenanceHours(
                task, candidate, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
    }

    @Override
    public BigDecimal resolveAssignedPlanQty(C context, String machineCode, Integer shiftOrder) {
        return this.candidateCapacityHelper.resolveAssignedPlanQty(context, machineCode, shiftOrder);
    }

    @Override
    public BigDecimal resolveExistingSwitchDeduct(C context, String machineCode, Integer shiftOrder) {
        return this.candidateCapacityHelper.resolveExistingSwitchDeduct(context, machineCode, shiftOrder);
    }

    @Override
    public BigDecimal resolveCurlLength(T task) {
        if (task.getCurlRollLength() != null && task.getCurlRollLength().compareTo(BigDecimal.ZERO) > 0) {
            return task.getCurlRollLength();
        }
        return this.nvl(task.getDefaultCurlRollLength());
    }

    @Override
    public BigDecimal resolveCurrentAvailableToolQty(C context, T task) {
        return this.toolLedgerHelper.resolveCurrentAvailableToolQty(context, task);
    }

    @Override
    public BigDecimal resolveTailQuotaAvailable(T task, C context) {
        return this.planFinalizeHelper.resolveTailQuotaAvailable(task, context, this);
    }

    @Override
    public void registerTailQuotaAssignment(T task, C context) {
        this.registerTailQuotaAssignment(task, context, task == null ? null : task.getPlanQty());
    }

    public void registerTailQuotaAssignment(T task, C context, BigDecimal assignedQty) {
        this.planFinalizeHelper.registerTailQuotaAssignment(task, context, assignedQty, this);
    }

    @Override
    public void applyCommittedToolState(T task, BigDecimal assignedQty, C context, String taskSource) {
        this.toolLedgerHelper.applyCommittedToolState(
                task, assignedQty, context, taskSource, this.getTwoPhaseI18nPrefix() + ".toolAction.",
                this.getTotalToolParamCode(), this.getVehicleRateParamCode(), this.getProductLabel(),
                this.getCalcScale(), this::resolveCurlLength);
    }

    @Override
    public M findCandidateByMachineCode(List<M> candidates, String machineCode) {
        return this.machineAssignmentEngine.findCandidateByMachineCode(candidates, machineCode);
    }

    @Override
    public ScheduleTailQuotaLedger resolveTailQuotaLedger(T task, C context) {
        return this.planFinalizeHelper.resolveTailQuotaLedger(task, context, this.resolveProductLength(task));
    }

    @Override
    public void finalizeSelectedTaskPlan(T task, M selectedCandidate, C context, String taskSource) {
        this.planFinalizeHelper.finalizeSelectedTaskPlan(
                task, selectedCandidate, context, taskSource, this,
                this.toolLedgerHelper, this.machineAssignmentEngine, this::newRuleTrace);
    }

    /**
     * 执行选中机台后的计划量终算与额度预占，支持传入独立证据上下文与试算阶段隔离参数。
     *
     * @param task                  当前任务
     * @param selectedCandidate     选中机台
     * @param context               排程上下文
     * @param taskSource            任务来源说明
     * @param evidenceContext       证据日志写入上下文（试算隔离时传入临时上下文）
     * @param dryRunProbe           是否试算探测（true 时不回写正式额度/账本）
     * @param stageCarryQuotaCommit 试算阶段顺延额度暂存回调（可为空）
     */
    public void finalizeSelectedTaskPlan(T task,
                                         M selectedCandidate,
                                         C context,
                                         String taskSource,
                                         C evidenceContext,
                                         boolean dryRunProbe,
                                         Runnable stageCarryQuotaCommit) {
        this.planFinalizeHelper.finalizeSelectedTaskPlan(
                task, selectedCandidate, context, evidenceContext, dryRunProbe, stageCarryQuotaCommit,
                taskSource, this, this.toolLedgerHelper, this.machineAssignmentEngine, this::newRuleTrace);
    }

    @Override
    public void beforeFinalizeSelectedTaskPlan(T task, M selectedCandidate, C context) {
        this.beforeDomainFinalizeSelectedTaskPlan(task, selectedCandidate, context);
        if (context != null && context.isTwoPhaseEnabled()) {
            String selectedMachine = selectedCandidate == null
                    ? task.getMachineCode() : selectedCandidate.getMachineCode();
            boolean shutdownHandoverAllowed = task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY
                    && StrUtil.isNotBlank(task.getSettlementMachineCode())
                    && !Objects.equals(task.getSettlementMachineCode(), selectedMachine)
                    && (context.hasShutdownMachineHandover(task.getProcessCode(),
                    this.normalizeShiftOrder(task.getShiftOrder()),
                    task.getSettlementMachineCode(), selectedMachine)
                    || StrUtil.isNotBlank(this.resolveBoundMachineShutdownReason(
                    task, context, task.getSettlementMachineCode(), null)));
            if (!new ScheduleTwoPhaseInvariant().validPostLossInput(task, selectedMachine, shutdownHandoverAllowed)) {
                throw new ServiceException(I18nUtil.getMessage(this.getTwoPhaseI18nPrefix() + ".invalidQuantityProof"));
            }
            task.setSettlementMachineCode(selectedMachine);
        }
    }

    protected void beforeDomainFinalizeSelectedTaskPlan(T task, M selectedCandidate, C context) {
        // 默认空实现，由 TM 子类覆写刷新试制需求政策。
    }

    @Override
    public void removeTailQuotaAssignment(T task, C context) {
        this.planFinalizeHelper.removeTailQuotaAssignment(task, context, this);
    }

    @Override
    public void addContextTask(C context, T task) {
        if (context != null && task != null && !context.getTaskDraftList().contains(task)) {
            context.getTaskDraftList().add(task);
        }
    }

    @Override
    public void markCapacityUnplanned(T task) {
        this.markUnplannedCapacity(task);
    }

    @Override
    public void reserveTailQuota(T task, C context) {
        this.planFinalizeHelper.reserveTailQuota(task, context, this);
    }

    @Override
    public boolean isTailTask(T task) {
        return this.planFinalizeHelper.isTailTask(task, this.resolveProductLength(task));
    }

    /**
     * 解析收尾上限。
     *
     * @param task 当前收尾任务
     * @return 收尾上限，单位米
     */
    @Override
    public BigDecimal resolveTailLimitQty(T task) {
        BigDecimal tailQuotaQty = this.resolveTailQuotaLimitQty(task);
        if (tailQuotaQty != null) {
            return tailQuotaQty;
        }
        BigDecimal baseRemainQty = this.resolveBaseTailRemainQty(task);
        BigDecimal configuredTailLimitQty = this.nvl(baseRemainQty).multiply(this.nvl(this.resolveProductLength(task)));
        if (configuredTailLimitQty.compareTo(BigDecimal.ZERO) > 0) {
            return configuredTailLimitQty;
        }
        if (!Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                || task.getFormingClassQtyMap() == null || task.getFormingClassQtyMap().isEmpty()) {
            return configuredTailLimitQty;
        }
        int lastOpenFormingShiftOrder = task.getFormingLogicalShiftOrder() == null
                ? 0 : task.getFormingLogicalShiftOrder();
        BigDecimal formingPlanQty = task.getFormingClassQtyMap().entrySet().stream()
                .filter(entry -> entry.getKey() != null && entry.getKey() <= lastOpenFormingShiftOrder)
                .map(entry -> this.nvl(entry.getValue()))
                .filter(value -> value.compareTo(BigDecimal.ZERO) > 0)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return formingPlanQty.multiply(this.nvl(this.resolveProductLength(task)));
    }

    @Override
    public String resolveTailLimitSource(T task) {
        if (this.resolveTailQuotaLimitQty(task) != null) {
            return "TAIL_QUOTA_LEDGER";
        }
        return Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && this.nvl(this.resolveBaseTailRemainQty(task)).compareTo(BigDecimal.ZERO) <= 0
                ? "FORMING_PLAN_FALLBACK" : "CX_REMAIN_QTY";
    }

    @Override
    public int getCalcScale() {
        return 2;
    }

    @Override
    public boolean isStartupShift(C context, T task) {
        if (task == null || context == null) {
            return false;
        }
        Integer shiftOrder = this.normalizeShiftOrder(task.getShiftOrder());
        return context.getStartupShiftOrderSet() != null
                && context.getStartupShiftOrderSet().contains(shiftOrder);
    }

    @Override
    public void refineTaskOrderWithContext(C context, List<T> taskList) {
        if (context == null || context.isTwoPhaseEnabled() || CollUtil.isEmpty(taskList)) {
            return;
        }
        this.evaluateUnassessedStaticMachineFeasibility(context, taskList);
        taskList.sort(Comparator.nullsLast(this.buildBaseSelectionComparator()));
    }

    /**
     * 构造与基础选任务严格一致的排序比较器，供非两阶段台账排序与选任务共用。
     *
     * @return 单机受限优先的基础任务比较器
     */
    private Comparator<T> buildBaseSelectionComparator() {
        return Comparator
                .<T, Boolean>comparing(ScheduleTwoPhaseTaskOrder::isSingleMachineRestricted, Comparator.reverseOrder())
                .thenComparing(T::getPlanCalcOrderIndex, Comparator.nullsLast(Integer::compareTo))
                .thenComparing(T::getBaseSortIndex, Comparator.nullsLast(Integer::compareTo))
                .thenComparing(T::getBusinessKey, Comparator.nullsLast(String::compareTo));
    }

    /**
     * 仅对尚未完成静态可行压出机台评估的任务执行补评，避免同班重复评估。
     *
     * @param context 排程上下文
     * @param tasks   待检查任务列表
     */
    private void evaluateUnassessedStaticMachineFeasibility(C context, List<T> tasks) {
        if (context == null || CollUtil.isEmpty(tasks)) {
            return;
        }
        List<T> unassessedTasks = tasks.stream()
                .filter(Objects::nonNull)
                .filter(task -> task.getSingleMachineRestricted() == null)
                .collect(Collectors.toList());
        if (!unassessedTasks.isEmpty()) {
            this.evaluateStaticMachineFeasibility(context, unassessedTasks);
        }
    }

    /**
     * 按静态单机台受限优先与基础排序索引选择下一个待排任务（供同包单测直接调用）。
     *
     * @param remainingTaskList  待排任务列表
     * @param context            排程上下文
     * @param assignmentSequence 分配序号
     * @return 下一个待排任务
     */
    protected T selectNextTaskByBaseSortIndex(List<T> remainingTaskList, C context, int assignmentSequence) {
        if (CollUtil.isEmpty(remainingTaskList)) {
            return null;
        }
        if (context != null && !context.isTwoPhaseEnabled()) {
            this.evaluateUnassessedStaticMachineFeasibility(context, remainingTaskList);
        }
        T selectedTask = remainingTaskList.stream()
                .filter(Objects::nonNull)
                .min(this.buildBaseSelectionComparator())
                .orElse(remainingTaskList.get(0));
        selectedTask.setMachineAssignmentSequence(assignmentSequence);
        Map<String, Object> sortEvidence = new LinkedHashMap<>();
        sortEvidence.put("phase", "MACHINE_ASSIGN");
        sortEvidence.put("strategyCode", "BASE_SORT_INDEX_FIRST");
        sortEvidence.put("shiftOrder", selectedTask.getShiftOrder());
        sortEvidence.put("singleMachineRestricted", selectedTask.getSingleMachineRestricted());
        sortEvidence.put("staticFeasibleMachineCount", selectedTask.getStaticFeasibleMachineCount());
        sortEvidence.put("singleMachineRestrictReason", selectedTask.getSingleMachineRestrictReason());
        sortEvidence.put("singleMachineRestrictMachineCode", selectedTask.getSingleMachineRestrictMachineCode());
        sortEvidence.put("planCalcOrderIndex", selectedTask.getPlanCalcOrderIndex());
        sortEvidence.put("baseSortIndex", selectedTask.getBaseSortIndex());
        sortEvidence.put("machineAssignmentSequence", assignmentSequence);
        sortEvidence.put("remainingTaskCountBeforeSelection", remainingTaskList.size());
        sortEvidence.put("presetMachine", !selectedTask.isUnassigned());
        sortEvidence.put("sortPriority",
                "SINGLE_MACHINE_RESTRICTED_DESC,PLAN_CALC_ORDER_ASC,BASE_SORT_INDEX_ASC,BUSINESS_KEY_ASC");
        sortEvidence.put("selectionDecision", "排序优先选择");
        ExtrusionAssignTraceSupport.traceOf(context, selectedTask, this::newRuleTrace)
                .addRuleHit("TASK_SORT", "PASS", sortEvidence);
        ScheduleSortSnapshotSupport.appendAssignmentSnapshot(
                ExtrusionAssignTraceSupport.traceOf(context, selectedTask, this::newRuleTrace),
                "MACHINE_ASSIGN",
                context.nextSortSnapshotRoundId("MACHINE_ASSIGN", selectedTask.getShiftOrder()),
                this.buildAssignmentSnapshotScope(context), remainingTaskList, selectedTask,
                assignmentSequence);
        this.log.info("[{}_MACHINE_ASSIGN_TASK_ORDER] batchNo={}, traceId={}, factoryCode={}, scheduleDate={}, shiftOrder={}, machineAssignmentSequence={}, planCalcOrderIndex={}, baseSortIndex={}, selectedBusinessKey={}, selectedProcessCode={}, selectedGlueCode={}, strategyCode={}, selectionDecision={}, remainingTaskCount={}",
                this.getDomainTag(), context.getBatchNo(), context.getTraceId(), context.getFactoryCode(),
                ExtrusionAssignTraceSupport.formatScheduleDate(context),
                this.normalizeShiftOrder(selectedTask.getShiftOrder()), assignmentSequence,
                selectedTask.getPlanCalcOrderIndex(), selectedTask.getBaseSortIndex(), selectedTask.getBusinessKey(),
                selectedTask.getProcessCode(), selectedTask.getGlueCode(),
                "BASE_SORT_INDEX_FIRST", "排序优先选择", remainingTaskList.size());
        return selectedTask;
    }

    /**
     * 对机台定稿阶段传入的最终计划量执行开产阈值封顶（供同包单测直接调用）。
     *
     * @param context      排程上下文
     * @param task         当前任务
     * @param finalPlanQty 封顶前计划量
     * @return 封顶后计划量
     */
    public BigDecimal applyStartupFinalPlanQtyLimit(C context, T task, BigDecimal finalPlanQty) {
        return this.planFinalizeHelper.applyStartupFinalPlanQtyLimit(context, task, finalPlanQty, this);
    }

    /**
     * 解析开产阈值（供同包单测反射调用）。
     *
     * @param context 排程上下文
     * @return 开产阈值小时数
     */
    protected BigDecimal resolveStartupThreshold(C context) {
        return this.planFinalizeHelper.resolveStartupThreshold(context, this.getStartupThresholdParamCode());
    }

    /**
     * 解析兜底损耗率（供同包单测直接调用）。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @return 损耗率
     */
    public BigDecimal resolveFallbackLossRate(C context, T task) {
        return this.resolveFallbackLossRate(task, context);
    }

    protected BigDecimal resolveFallbackLossRate(T task, C context) {
        return this.planFinalizeHelper.resolveFallbackLossRate(task, context, this.getFallbackLossParamCode());
    }

    /**
     * 判断是否配置了有效默认损耗率参数（供同包单测反射调用）。
     *
     * @param context 排程上下文
     * @return 已配置返回 true
     */
    protected boolean hasConfiguredLossRate(C context) {
        return this.planFinalizeHelper.hasConfiguredLossRate(context, this.getFallbackLossParamCode());
    }

    /**
     * 解析有效工装上限（供同包单测反射调用）。
     *
     * @param context 排程上下文
     * @return 有效工装上限
     */
    protected BigDecimal resolveEffectiveToolQtyLimit(C context) {
        return this.toolLedgerHelper.resolveEffectiveToolQtyLimit(
                context, this.getVehicleRateParamCode(), this.getCalcScale());
    }

    /**
     * 刷新两阶段最晚开始时间（供同包单测反射调用）。
     *
     * @param context 排程上下文
     * @param task    当前任务
     */
    protected void refreshTwoPhaseLatestStart(C context, T task) {
        this.twoPhaseCoordinator.refreshTwoPhaseLatestStart(context, task, this.getStandingHoursParamCode());
    }

    /**
     * 解析机台速度（供同包单测反射调用）。
     *
     * @param task      当前任务
     * @param candidate 候选机台
     * @param context   排程上下文
     * @return 机台速度
     */
    protected BigDecimal resolveMachineSpeed(T task, M candidate, C context) {
        return this.candidateCapacityHelper.resolveMachineSpeed(
                task, candidate, context, this.getCandidateCapacityConfig());
    }

    /**
     * 判断额度对本任务是否适用（供同包单测直接调用）。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @return 适用返回 true
     */
    public boolean resolveTailQuotaApplicable(T task, C context) {
        return this.planFinalizeHelper.resolveTailQuotaApplicable(task, context, this);
    }

    public boolean resolveTailQuotaRegisterApplicable(T task, C context) {
        return this.resolveTailQuotaLedger(task, context) != null
                && !Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag());
    }

    /**
     * 计算收尾任务双候选含损耗计划量。
     *
     * @param task             当前收尾任务
     * @param resolvedLossRate 已解析损耗率
     * @return 选中候选的计划量结算结果
     */
    protected SchedulePlanQtyAdjustmentResult calculateTailPlanQtyAfterLoss(T task, BigDecimal resolvedLossRate) {
        return this.planFinalizeHelper.calculateTailPlanQtyAfterLoss(task, resolvedLossRate, false, this);
    }

    /**
     * 扣减未来班次任务需求口径（保留 TM 先扣当班再扣保证 vs TC 独立扣减的差异）。
     *
     * @param sourceTask   未来班次任务
     * @param deductedQty  扣减量
     * @param shiftTaskMap 班次任务映射
     * @param context      排程上下文
     */
    protected abstract void deductFutureTaskPlan(T sourceTask, BigDecimal deductedQty,
                                                 Map<Integer, List<T>> shiftTaskMap, C context);

    protected ScheduleChainSortScoreModel calculateChainSortScore(T task, C context, M candidate) {
        return this.candidateCapacityHelper.calculateChainSortScore(
                task, context, candidate, this.getCandidateCapacityConfig());
    }

    protected BigDecimal resolveRemainCapacity(T task, C context, M candidate, BigDecimal machineSpeed) {
        return this.candidateCapacityHelper.resolveRemainCapacity(
                task, context, candidate, machineSpeed, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
    }

    protected BigDecimal resolveRemainCapacityWithoutNewSwitch(T task, C context, M candidate, BigDecimal machineSpeed) {
        return this.candidateCapacityHelper.resolveRemainCapacityWithoutNewSwitch(
                task, context, candidate, machineSpeed, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
    }

    protected BigDecimal resolveEffectiveShiftMaxCapacityForAssign(T task, C context, M candidate) {
        return this.candidateCapacityHelper.resolveEffectiveShiftMaxCapacity(
                task, context, candidate, this.getCandidateCapacityConfig());
    }

    protected BigDecimal limitPlanQtyByCurrentTool(T task, C context, BigDecimal requestedQty, String taskSource,
                                                   String logBusinessKey, Integer logShiftOrder) {
        return this.toolLedgerHelper.limitPlanQtyByCurrentTool(
                task, context, requestedQty, taskSource, logBusinessKey, logShiftOrder,
                Boolean.TRUE.equals(task.getTailQuotaCappedFlag()),
                this.getProductLabel(), this.getVehicleRateParamCode(), this.getCalcScale(),
                this::resolveCurlLength, this::isTailTask,
                this.resolveTailQuotaAvailable(task, context),
                this::recordTailQuotaToolOverdrawn);
    }

    private void recordTailQuotaToolOverdrawn(T overdrawnTask, BigDecimal assignedQty, BigDecimal toolAllowedQty) {
        if (assignedQty != null && toolAllowedQty != null && assignedQty.compareTo(toolAllowedQty) > 0) {
            overdrawnTask.setTailQuotaToolOverdrawnQty(
                    assignedQty.subtract(toolAllowedQty).setScale(this.getCalcScale(), RoundingMode.HALF_UP));
        }
    }

    protected void settleAssignedTaskToolState(T task, C context, String taskSource) {
        this.toolLedgerHelper.settleAssignedTaskToolState(
                task, context, taskSource, this.getTotalToolParamCode(), this.getVehicleRateParamCode(),
                this.getProductLabel(), this.getCalcScale(), this::resolveCurlLength);
    }

    protected void settleUnplannedTaskToolState(T task, C context) {
        this.toolLedgerHelper.settleUnplannedTaskToolState(
                task, context, this.getVehicleRateParamCode(), this.getCalcScale());
    }

    protected void applyCarryoverMergeToolState(T mergeTarget, BigDecimal carryoverQty, C context) {
        this.applyCommittedToolState(mergeTarget, carryoverQty, context, "CARRYOVER_MERGE");
    }

    @Override
    public void appendTwoPhaseLog(C context, T task, String event) {
        this.twoPhaseCoordinator.appendTwoPhaseLog(
                context, task, event, this.getTwoPhaseI18nPrefix(), this::newRuleTrace);
    }

    protected void finishTwoPhaseBaseAttempt(C context, T task, BigDecimal actualQty) {
        this.twoPhaseCoordinator.finishTwoPhaseBaseAttempt(
                context, task, actualQty, this.isPlanQtyCarryoverEnabled(context),
                this.getUnplannedStatusCode(), this, this.getTwoPhaseI18nPrefix(), this::newRuleTrace);
    }

    protected void addAssignTrace(C context, T task, String resultCode, String selectedMachineCode,
                                  String reasonCode, String reasonDesc) {
        ExtrusionAssignTraceSupport.addAssignTrace(
                context, task, resultCode, selectedMachineCode, reasonCode, reasonDesc, this::newRuleTrace);
    }

    protected void addCapacitySplitTrace(C context, T task, BigDecimal beforeAssignQty, BigDecimal capacityLimitedQty,
                                         BigDecimal capacityAssignedQty, BigDecimal assignedQty,
                                         BigDecimal overflowQty, BigDecimal remainCapacity,
                                         String machineCode, boolean sameShift) {
        ExtrusionAssignTraceSupport.addCapacitySplitTrace(
                context, task, beforeAssignQty, capacityLimitedQty, capacityAssignedQty, assignedQty,
                overflowQty, remainCapacity, machineCode, sameShift,
                this.getSameShiftSplitType(), this.getNextShiftSplitType(),
                this::resolveCurlLength, this::newRuleTrace);
    }

    protected void appendCapacityDeductProcessLog(C context, T task, M candidate, BigDecimal beforeAssignQty,
                                                  BigDecimal capacityLimitedQty, BigDecimal capacityRoundedQty,
                                                  BigDecimal assignedQty, BigDecimal overflowQty, String splitDesc) {
        ExtrusionAssignTraceSupport.appendCapacityDeductProcessLog(
                context, task, candidate, beforeAssignQty, capacityLimitedQty, capacityRoundedQty,
                assignedQty, overflowQty, splitDesc, this.getProductLabel(),
                this.machineAssignmentEngine, this::resolveCurlLength);
    }

    protected void logMachineAssignSummary(C context, T task, List<M> candidates, List<M> passedCandidates,
                                           M selectedCandidate, String resultCode,
                                           String reasonCode, String reasonDesc) {
        ExtrusionAssignTraceSupport.logMachineAssignSummary(
                this.log, this.getDomainTag(), this.getLossProductFieldName(),
                context, task, candidates, passedCandidates, selectedCandidate,
                resultCode, reasonCode, reasonDesc);
    }

    protected void logMachineAssignFinal(C context, T task, String selectedMachineCode, BigDecimal requestQty,
                                         BigDecimal capacityLimitedQty, BigDecimal capacityRoundedQty,
                                         BigDecimal actualAssignedQty, BigDecimal remainingQty,
                                         BigDecimal toolOverflowQty, Integer shiftOrder, String phase) {
        ExtrusionAssignTraceSupport.logMachineAssignFinal(
                this.log, this.getDomainTag(), this.getLossProductFieldName(),
                context, task, selectedMachineCode, requestQty, capacityLimitedQty, capacityRoundedQty,
                actualAssignedQty, remainingQty, toolOverflowQty, shiftOrder, phase,
                this.getAssignedStatusCode(), this.getUnplannedStatusCode());
    }

    protected String resolveSmallGlueBoundMachine(T task, C context) {
        return this.candidateCapacityHelper.resolveSmallGlueBoundMachine(task, context);
    }

    protected void bindSmallGlueMachine(C context, T task, String selectedMachineCode,
                                        String originalBoundCode, List<M> candidates) {
        this.candidateCapacityHelper.bindSmallGlueMachine(
                context, task, selectedMachineCode, originalBoundCode, candidates,
                this.getSmallGlueCodesParamCode(), this::newRuleTrace);
    }

    protected void recordProductMachineBindingOrHandover(C context, T task, Integer shiftOrder,
                                                         String selectedMachineCode) {
        this.candidateCapacityHelper.recordProductMachineBindingOrHandover(
                context, task, shiftOrder, selectedMachineCode, this.getProductLabel(),
                this.getCandidateCapacityConfig(), this.machineAssignmentEngine, this::isSharedMachineShiftMismatch);
    }

    protected boolean isMachineShiftOpen(T task, C context, M candidate) {
        return this.candidateCapacityHelper.isMachineShiftOpen(
                task, context, candidate, this.getCandidateCapacityConfig());
    }

    protected String resolveBoundMachineShutdownReason(T task, C context, String boundMachineCode, M boundCandidate) {
        return this.candidateCapacityHelper.resolveBoundMachineShutdownReason(
                task, context, boundMachineCode, boundCandidate,
                this.getCandidateCapacityConfig(), this.machineAssignmentEngine, this::isSharedMachineShiftMismatch);
    }

    protected boolean isSharedMachineShiftMismatch(M candidate, String currentShiftCode) {
        return false;
    }

    protected boolean tryMarkQuotaExhaustedUnplanned(T task, C context) {
        return this.planFinalizeHelper.tryMarkQuotaExhaustedUnplanned(
                task, context, this, this.getQuotaExhaustedCode(), this::newRuleTrace);
    }

    protected boolean isPlanQtyCarryoverEnabled(C context) {
        ScheduleParamValueModel paramValue = context.getParamMap().get(this.getCarryoverEnabledParamCode());
        return paramValue != null && StrUtil.isNotBlank(paramValue.getEffectiveValue())
                && "1".equals(paramValue.getEffectiveValue().trim());
    }

    protected Integer normalizeShiftOrder(Integer shiftOrder) {
        if (shiftOrder == null || shiftOrder < 1) {
            return 1;
        }
        return Math.min(shiftOrder, this.getMaxShiftOrder());
    }

    protected BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    // ==================== 内部辅助方法 ====================

    private void handleNoPassedCandidates(T task,
                                          C context,
                                          List<M> candidates,
                                          List<M> carryoverCandidates,
                                          boolean productBindingCapacityBlocked,
                                          IScheduleMachineFilterRule<C, T, M> filterRule,
                                          IScheduleMachineScoreStrategy<C, T, M> scoreStrategy) {
        int currentShiftOrder = this.normalizeShiftOrder(task.getShiftOrder());
        if (context.isTwoPhaseEnabled()) {
            NavigableMap<Integer, String> history = context.getProductMachineBindingHistoryMap()
                    .get(task.getProcessCode());
            if (history != null && !history.isEmpty() && history.firstKey() < currentShiftOrder) {
                M bound = this.findCandidateByMachineCode(candidates,
                        context.resolveProductMachineBinding(task.getProcessCode(), task.getShiftOrder()));
                if (bound == null
                        || !"NO_REMAIN_CAPACITY".equals(bound.getFilterReasonCode())
                        || this.candidateCapacityHelper.isFullShiftMaintenanceBlocked(
                        task, context, bound, this.getCandidateCapacityConfig(), this.machineAssignmentEngine)) {
                    new ScheduleTwoPhaseQuantityCalculator().addReason(
                            task, "BINDING_MACHINE_UNAVAILABLE_IN_LATER_SHIFT");
                    this.appendTwoPhaseLog(context, task, "BASE_ASSIGN");
                }
            }
        }
        if (this.isCapacityOrShiftBlockedCarryover(
                context, task, carryoverCandidates, currentShiftOrder, this.getMaxShiftOrder(), filterRule)) {
            boolean machineShiftBlocked = !productBindingCapacityBlocked && candidates.stream().anyMatch(candidate ->
                    "MACHINE_SHIFT_NOT_OPEN".equals(candidate.getFilterReasonCode()));
            String carryoverSourceType = machineShiftBlocked
                    ? "MACHINE_SHIFT_BLOCKED_CARRYOVER" : "CAPACITY_BLOCKED_CARRYOVER";
            context.getCandidateTraceMap().put(task.getBusinessKey(), candidates);
            if (!this.isPlanQtyCarryoverEnabled(context)) {
                String reasonCode;
                String reasonDesc;
                if (productBindingCapacityBlocked || !machineShiftBlocked) {
                    reasonCode = this.getCapacityNotEnoughCode();
                    reasonDesc = this.getCapacityNotEnoughDesc();
                } else {
                    reasonCode = this.getNoAvailableMachineCode();
                    reasonDesc = this.getNoAvailableMachineDesc();
                }
                this.markUnplannedByCode(task, reasonCode, reasonDesc);
                this.addCarryoverDisabledTrace(context, task, task, carryoverSourceType,
                        this.nvl(task.getPlanQty()), currentShiftOrder, reasonCode, reasonDesc);
                this.addAssignTrace(context, task, "REJECT", null, reasonCode, reasonDesc);
                this.log.info("[{}_PLAN_QTY_CARRYOVER_DISABLED] 任务[{}]来源班[{}]剩余量[{}]直接转未排，原因={}",
                        this.getDomainTag(), task.getBusinessKey(), task.getShiftOrder(), task.getPlanQty(), reasonCode);
                return;
            }
            ExtrusionAssignTraceSupport.addSourceCarryoverFailureTrace(
                    context, task, candidates, carryoverSourceType, this.nvl(task.getPlanQty()), this::newRuleTrace);
            this.log.info("[{}_MACHINE_ASSIGN] 任务[{}]当前班无可用承接，进入后续班次继续尝试",
                    this.getDomainTag(), task.getBusinessKey());
            if (context.isTwoPhaseEnabled()) {
                // 两阶段只登记基础额度，不创建旧式跨班补产行；afterBaseAssignmentAttempt统一登记缺口。
                return;
            }
            this.removeContextTask(context, task);
            BigDecimal capacityOverflowQty = machineShiftBlocked ? BigDecimal.ZERO : this.nvl(task.getPlanQty());
            this.appendCarryoverQty(task, null, Collections.emptyList(), filterRule, scoreStrategy, context,
                    this.nvl(task.getPlanQty()), capacityOverflowQty, BigDecimal.ZERO, currentShiftOrder, true);
            return;
        }
        String[] reasonPair = productBindingCapacityBlocked
                ? new String[]{this.getCapacityNotEnoughCode(), this.getCapacityNotEnoughDesc()}
                : this.resolveUnplannedReasonPairFromCandidates(candidates);
        this.log.info("[{}_MACHINE_ASSIGN] 任务[{}]所有候选机台均被过滤，未排原因={}",
                this.getDomainTag(), task.getBusinessKey(), reasonPair[0]);
        this.logMachineAssignSummary(context, task, candidates, Collections.emptyList(),
                null, "REJECT", reasonPair[0], reasonPair[1]);
        context.getCandidateTraceMap().put(task.getBusinessKey(), candidates);
        ExtrusionAssignTraceSupport.addSmallGlueContinuousTrace(context, task,
                this.getSmallGlueCodesParamCode(), this.resolveSmallGlueBoundMachine(task, context), null,
                false, this.candidateCapacityHelper.resolveSmallGlueSwitchReason(
                        this.resolveSmallGlueBoundMachine(task, context), candidates),
                this::newRuleTrace);
        this.addAssignTrace(context, task, "REJECT", null, reasonPair[0], reasonPair[1]);
        this.markUnplannedByCode(task, reasonPair[0], reasonPair[1]);
    }

    private void appendZeroPlanTask(T task, M selectedCandidate, C context, Integer shiftOrder) {
        task.setShiftOrder(shiftOrder);
        BigDecimal machineSpeed = this.resolveMachineSpeed(task, selectedCandidate, context);
        M runtimeCandidate = this.copyCandidate(selectedCandidate);
        runtimeCandidate.setMachineSpeed(machineSpeed);
        runtimeCandidate.setRemainCapacity(this.resolveRemainCapacity(task, context, runtimeCandidate, machineSpeed));
        task.setMachineCode(runtimeCandidate.getMachineCode());
        task.setMachineRemainCapacity(runtimeCandidate.getRemainCapacity());
        task.setMachineSpeed(machineSpeed);
        this.mergeSelectedCandidateTrace(context, task, runtimeCandidate);
        this.addCapacitySplitTrace(context, task, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO,
                this.nvl(runtimeCandidate.getRemainCapacity()), runtimeCandidate.getMachineCode(), true);
        this.logMachineAssignFinal(context, task, runtimeCandidate.getMachineCode(), BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                this.nvl(task.getToolOverflowQty()), shiftOrder, "ZERO_PLAN");
        this.addAssignTrace(context, task, "PASS", runtimeCandidate.getMachineCode(), null, null);
    }

    private void applyCapacitySplitResult(T task, BigDecimal beforePlanQty, BigDecimal assignedQty,
                                          BigDecimal remainCapacity, BigDecimal machineSpeed, String splitDesc) {
        this.machineAssignmentEngine.applyCapacitySplitResult(
                task, beforePlanQty, assignedQty, remainCapacity, machineSpeed, splitDesc);
    }

    public boolean resolveNormalTaskCapEnabled(T task, C context) {
        return !this.isTailTask(task) && this.resolveTailQuotaApplicable(task, context);
    }

    public boolean resolvePostLossQuotaCapEnabled(T task, C context) {
        return task != null
                && (task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_PRESET
                || task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY)
                && !this.isTailTask(task)
                && this.resolveTailQuotaLedger(task, context) != null;
    }

    private BigDecimal resolveTailQuotaAvailableExcludingSelf(T task, C context) {
        ScheduleTailQuotaLedger ledger = this.resolveTailQuotaLedger(task, context);
        if (ledger == null) {
            return null;
        }
        BigDecimal available = this.nvl(ledger.availableFor(task.getBusinessKey()));
        BigDecimal selfAssigned = this.nvl(ledger.assignedOf(task.getBusinessKey()));
        return available.add(selfAssigned);
    }

    private BigDecimal resolveTailQuotaLimitQty(T task) {
        if (task == null || Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                || this.planFinalizeHelper.isPostLossInputTask(task)) {
            return null;
        }
        return task.getTailQuotaAvailableQty();
    }

    private Set<String> resolveTwoPhaseSourceIdentities(T task, C context) {
        SchedulePlanTaskGroup<T> group =
                context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        List<T> sources = group == null ? Collections.singletonList(task) : group.getSourceTaskList();
        return sources.stream()
                .map(source -> StrUtil.isNotBlank(source.getFormingSourceKey())
                        ? source.getFormingSourceKey() : source.getSourceBusinessKey())
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private List<M> sortPassedCandidatesForDomain(T task, C context, List<M> passedCandidates) {
        return this.sortPassedCandidatesForDomain(task, context, passedCandidates, null);
    }

    private List<M> sortPassedCandidatesForDomain(T task, C context, List<M> passedCandidates, M selectedCandidate) {
        List<M> sorted = this.sortPassedCandidates(task, passedCandidates);
        String boundMachineCode = this.resolveSmallGlueBoundMachine(task, context);
        if (StrUtil.isNotBlank(boundMachineCode)) {
            M boundCandidate = this.findCandidateByMachineCode(sorted, boundMachineCode);
            if (boundCandidate != null) {
                List<M> reordered = new ArrayList<>(sorted);
                reordered.remove(boundCandidate);
                reordered.add(0, boundCandidate);
                return reordered;
            }
        }
        if (!this.candidateCapacityHelper.isSmallGlueTask(task) && selectedCandidate != null) {
            return this.sortSelectedFirst(task, sorted, selectedCandidate);
        }
        return sorted;
    }

    private M resolvePresetMachineCandidate(T task, C context) {
        M sourceCandidate = this.findCandidateByMachineCode(context.getMachineCandidateList(), task.getMachineCode());
        M candidate = sourceCandidate == null ? this.newCandidateInstance() : this.copyCandidate(sourceCandidate);
        candidate.setMachineCode(task.getMachineCode());
        BigDecimal machineSpeed = this.resolveMachineSpeed(task, candidate, context);
        BigDecimal remainCapacity = this.resolveRemainCapacity(task, context, candidate, machineSpeed);
        candidate.setMachineSpeed(machineSpeed);
        candidate.setRemainCapacity(remainCapacity);
        task.setMachineSpeed(machineSpeed);
        task.setMachineRemainCapacity(remainCapacity);
        task.setMaintenanceHours(candidate.getMaintenanceHours());
        return candidate;
    }

    private List<M> resolveShiftAssignableCandidates(T sourceTask, C context,
                                                     IScheduleMachineFilterRule<C, T, M> filterRule,
                                                     IScheduleMachineScoreStrategy<C, T, M> scoreStrategy,
                                                     List<M> firstShiftCandidates,
                                                     M selectedCandidate,
                                                     int shiftOrder,
                                                     BigDecimal remainingQty,
                                                     Integer sourceShiftOrder,
                                                     int overflowIndex) {
        if (shiftOrder == sourceShiftOrder) {
            List<M> remainingCandidates = firstShiftCandidates.stream()
                    .filter(candidate -> !Boolean.TRUE.equals(candidate.isFiltered()))
                    .filter(candidate -> selectedCandidate == null
                            || !Objects.equals(candidate.getMachineCode(), selectedCandidate.getMachineCode()))
                    .collect(Collectors.toList());
            if (remainingCandidates.size() > 1 && remainingQty != null && remainingQty.signum() > 0) {
                T relayProbeTask = this.copyOverflowTask(sourceTask, shiftOrder, remainingQty, sourceShiftOrder,
                        overflowIndex, "_PROBE");
                relayProbeTask.setShiftOrder(shiftOrder);
                relayProbeTask.setPlanQty(remainingQty);
                return this.sortPassedCandidates(relayProbeTask, remainingCandidates);
            }
            return remainingCandidates;
        }
        T probeTask = this.copyOverflowTask(sourceTask, shiftOrder, remainingQty, sourceShiftOrder,
                overflowIndex, "_PROBE");
        probeTask.setShiftOrder(shiftOrder);
        probeTask.setPlanQty(remainingQty);
        this.validateUsedShiftResources(probeTask, context);
        this.refreshPostTailTargetDecision(context, probeTask);
        List<M> passed = this.buildPassedAndScoredCandidates(probeTask, context, filterRule, scoreStrategy);
        if (this.supportsSameShiftCapacityRelay() && CollUtil.isEmpty(passed) && CollUtil.isNotEmpty(firstShiftCandidates)) {
            passed = this.buildPassedAndScoredCandidates(probeTask, context, filterRule, scoreStrategy);
        }
        return this.sortPassedCandidatesForDomain(probeTask, context, passed, selectedCandidate);
    }

    private List<M> buildPassedAndScoredCandidates(T task,
                                                   C context,
                                                   IScheduleMachineFilterRule<C, T, M> filterRule,
                                                   IScheduleMachineScoreStrategy<C, T, M> scoreStrategy) {
        long evaluateStartMs = System.currentTimeMillis();
        ScheduleCandidateEvaluationResult<M> evaluationResult = this.evaluate(
                context, task, context.getMachineCandidateList(), filterRule, scoreStrategy);
        long evaluateMs = System.currentTimeMillis() - evaluateStartMs;
        if (evaluateMs >= SLOW_LOG_THRESHOLD_MS) {
            this.log.info("[{}_PERF] 溢出候选评估慢调用 batchNo={}, businessKey={}, shiftOrder={}, ms={}",
                    this.getDomainTag(), context.getBatchNo(), task.getBusinessKey(), task.getShiftOrder(), evaluateMs);
        }
        return this.candidateCapacityHelper.restrictPassedCandidatesByProductBinding(
                task, context, evaluationResult.getAllCandidates(), evaluationResult.getPassedCandidates(),
                this.getCandidateCapacityConfig(), this.machineAssignmentEngine, this::isSharedMachineShiftMismatch);
    }

    private boolean isProductBindingCapacityBlocked(T task, C context, List<M> candidates) {
        M bindingCandidate = this.candidateCapacityHelper.findProductBindingCandidate(
                task, context, candidates, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
        return bindingCandidate != null
                && "NO_REMAIN_CAPACITY".equals(bindingCandidate.getFilterReasonCode())
                && !this.candidateCapacityHelper.isFullShiftMaintenanceBlocked(
                task, context, bindingCandidate, this.getCandidateCapacityConfig(), this.machineAssignmentEngine);
    }

    private void removeContextTask(C context, T task) {
        List<T> taskList = context.getTaskDraftList();
        if (taskList != null && !taskList.isEmpty()) {
            taskList.remove(task);
        }
    }

    private void addCarryoverDisabledTrace(C context, T targetTask, T sourceTask, String sourceType,
                                           BigDecimal remainingQty, Integer sourceShiftOrder,
                                           String reasonCode, String reasonDesc) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("sourceTask", sourceTask.getBusinessKey());
        evidence.put("sourceType", sourceType);
        evidence.put("remainingQty", remainingQty);
        evidence.put("sourceShiftOrder", sourceShiftOrder);
        evidence.put("unplannedReasonCode", reasonCode);
        evidence.put("unplannedReasonDesc", reasonDesc);
        ExtrusionAssignTraceSupport.traceOf(context, targetTask, this::newRuleTrace)
                .addRuleHit("PLAN_QTY_CARRYOVER_DISABLED", "REJECT", evidence);
    }

    private BigDecimal resolveResourceQuantity(T task, BigDecimal requested, BigDecimal limited) {
        return this.supportsDemandOnlyPolicy() && ScheduleDemandOnlyQuantityPolicy.enabled(task)
                ? ScheduleDemandOnlyQuantityPolicy.capacity(task, requested, limited)
                : this.constraintCalculator.roundUpLimitedPlanQty(requested, limited,
                this.resolveCurlLength(task), this.isTailTask(task));
    }

    /**
     * 解析任务生效的收尾最小计划量（向上取整为整数米，0 表示不限制）。
     *
     * @param task 当前任务
     * @return 收尾最小计划量
     */
    private BigDecimal resolveEffectiveTailMinPlanQty(ScheduleTaskDraftModel task) {
        return task == null ? BigDecimal.ZERO
                : this.constraintCalculator.resolveEffectiveTailMinPlanQty(task.getTailMinPlanQty());
    }

    private boolean isEarlyFillEnabled(C context) {
        String paramCode = this.getEarlyFillParamCode();
        if (StrUtil.isBlank(paramCode)) {
            return true;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        return paramValue != null && "Y".equalsIgnoreCase(paramValue.getEffectiveValue().trim());
    }

    private T selectFutureEarlyFillTask(int targetShiftOrder,
                                        Map<Integer, List<T>> shiftTaskMap,
                                        C context,
                                        IScheduleMachineFilterRule<C, T, M> filterRule,
                                        IScheduleMachineScoreStrategy<C, T, M> scoreStrategy,
                                        String machineCode,
                                        int earlyFillIndex) {
        T bestTask = null;
        BigDecimal bestScore = BigDecimal.ZERO;
        Integer bestSourceShiftOrder = null;
        int bestTaskIndex = Integer.MAX_VALUE;
        for (Map.Entry<Integer, List<T>> entry : shiftTaskMap.entrySet()) {
            int sourceShiftOrder = this.normalizeShiftOrder(entry.getKey());
            if (sourceShiftOrder <= targetShiftOrder || CollUtil.isEmpty(entry.getValue())) {
                continue;
            }
            List<T> entryTasks = entry.getValue();
            for (int taskIndex = 0; taskIndex < entryTasks.size(); taskIndex++) {
                T sourceTask = entryTasks.get(taskIndex);
                if (sourceTask == null || this.nvl(sourceTask.getPlanQty()).compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                if (this.isPostTailShiftBlockedForTarget(context, sourceTask, targetShiftOrder)) {
                    continue;
                }
                M runtimeCandidate = this.resolveEarlyFillRuntimeCandidate(sourceTask, targetShiftOrder,
                        sourceShiftOrder, context, filterRule, scoreStrategy, machineCode, earlyFillIndex);
                if (runtimeCandidate == null
                        || this.nvl(runtimeCandidate.getRemainCapacity()).compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                BigDecimal score = this.nvl(runtimeCandidate.getScore());
                if (bestTask == null || score.compareTo(bestScore) > 0
                        || (score.compareTo(bestScore) == 0 && sourceShiftOrder < bestSourceShiftOrder)
                        || (score.compareTo(bestScore) == 0 && sourceShiftOrder == bestSourceShiftOrder
                        && taskIndex < bestTaskIndex)) {
                    bestTask = sourceTask;
                    bestScore = score;
                    bestSourceShiftOrder = sourceShiftOrder;
                    bestTaskIndex = taskIndex;
                }
            }
        }
        return bestTask;
    }

    private M resolveEarlyFillRuntimeCandidate(T sourceTask,
                                              int targetShiftOrder,
                                              int sourceShiftOrder,
                                              C context,
                                              IScheduleMachineFilterRule<C, T, M> filterRule,
                                              IScheduleMachineScoreStrategy<C, T, M> scoreStrategy,
                                              String machineCode,
                                              int earlyFillIndex) {
        T probeTask = this.copyFutureEarlyFillTask(sourceTask, targetShiftOrder,
                this.nvl(sourceTask.getPlanQty()), sourceShiftOrder, earlyFillIndex, machineCode + "_PROBE");
        List<M> candidates = this.buildPassedAndScoredCandidates(probeTask, context, filterRule, scoreStrategy);
        M candidate = this.findCandidateByMachineCode(candidates, machineCode);
        if (candidate == null) {
            return null;
        }
        BigDecimal machineSpeed = this.resolveMachineSpeed(probeTask, candidate, context);
        M runtimeCandidate = this.copyCandidate(candidate);
        runtimeCandidate.setMachineSpeed(machineSpeed);
        runtimeCandidate.setRemainCapacity(this.resolveRemainCapacity(probeTask, context, runtimeCandidate, machineSpeed));
        return runtimeCandidate;
    }

    private String resolveCarryoverSourceType(BigDecimal capacityOverflowQty, BigDecimal toolOverflowQty) {
        if (this.nvl(capacityOverflowQty).compareTo(BigDecimal.ZERO) > 0) {
            return "CAPACITY_OVERFLOW_CARRYOVER";
        }
        if (this.nvl(toolOverflowQty).compareTo(BigDecimal.ZERO) > 0) {
            return "TOOL_LIMIT_CARRYOVER";
        }
        return "PLAN_QTY_CARRYOVER";
    }

    private void appendCarryoverDisabledUnplanned(T sourceTask, C context, BigDecimal remainingQty,
                                                  String sourceType, Integer sourceShiftOrder, int overflowIndex,
                                                  boolean hasPostTailBlockedTarget, boolean hasAllowedCarryoverTarget) {
        T unplannedTask = this.copyOverflowTask(sourceTask, sourceShiftOrder, remainingQty,
                sourceShiftOrder, overflowIndex, null);
        this.refreshPostTailTargetDecision(context, unplannedTask);
        this.markCarryoverUnplanned(unplannedTask, remainingQty, BigDecimal.ZERO, sourceType,
                hasPostTailBlockedTarget, hasAllowedCarryoverTarget);
        this.addContextTask(context, unplannedTask);
        this.settleUnplannedTaskToolState(unplannedTask, context);
    }

    private void validateUsedShiftResources(T task, C context) {
        if (task == null || context == null || CollUtil.isEmpty(context.getMachineCandidateList())) {
            return;
        }
        List<M> openMachines = context.getMachineCandidateList().stream()
                .filter(Objects::nonNull)
                .filter(candidate -> !Boolean.FALSE.equals(candidate.getEnabled()))
                .filter(candidate -> this.isMachineShiftOpen(task, context, candidate))
                .collect(Collectors.toList());
        if (openMachines.isEmpty()) {
            return;
        }
        String i18nPrefix = "TM".equals(this.getDomainTag()) ? "ui.tm.schedule" : "ui.tc.schedule";
        BigDecimal shiftHours = context.getShiftHoursMap().get(task.getShiftOrder());
        if (shiftHours == null || shiftHours.signum() <= 0) {
            throw new ServiceException(java.text.MessageFormat.format(
                    I18nUtil.getMessage(i18nPrefix + ".usedShiftHoursInvalid"), task.getShiftOrder()));
        }
        for (M candidate : openMachines) {
            if (candidate.getMaxCapacity() == null || candidate.getMaxCapacity().signum() <= 0) {
                throw new ServiceException(java.text.MessageFormat.format(
                        I18nUtil.getMessage(i18nPrefix + ".usedMachineCapacityInvalid"), candidate.getMachineCode()));
            }
        }
    }

    // ==================== 领域抽象契约与差异钩子 ====================

    protected abstract String getDomainTag();

    public abstract String getProductLabel();

    public abstract String getLossProductFieldName();

    public abstract String getTwoPhaseI18nPrefix();

    protected abstract int getMaxShiftOrder();

    protected abstract String getTotalToolParamCode();

    public abstract String getVehicleRateParamCode();

    protected abstract String getDefaultCurlLengthParamCode();

    protected abstract String getStandingHoursParamCode();

    public abstract String getFallbackLossParamCode();

    public abstract String getStartupThresholdParamCode();

    protected abstract String getSmallGlueCodesParamCode();

    protected abstract String getCarryoverEnabledParamCode();

    protected abstract String getEarlyFillParamCode();

    protected abstract String getAssignedStatusCode();

    protected abstract String getUnplannedStatusCode();

    protected abstract String getSameShiftSplitType();

    protected abstract String getNextShiftSplitType();

    protected abstract String getNoAvailableMachineCode();

    protected abstract String getNoAvailableMachineDesc();

    protected abstract String getQuotaExhaustedCode();

    protected abstract String getQuotaExhaustedDesc();

    protected abstract String getCapacityNotEnoughCode();

    protected abstract String getCapacityNotEnoughDesc();

    protected abstract R newRuleTrace();

    protected abstract M copyCandidate(M source);

    protected abstract ExtrusionCandidateCapacityHelper.CandidateCapacityConfig getCandidateCapacityConfig();

    protected abstract IScheduleMachineFilterRule<C, T, M> resolveMachineFilterRule(C context);

    /**
     * 解析用于静态可行压出机台预评估的机台过滤规则。
     * 子类可按自身策略参数先做空值安全检查，避免精简单测上下文缺少参数时抛出异常。
     *
     * @param context 排程上下文
     * @return 可用的机台过滤规则；上下文未配置策略参数时返回 null
     */
    protected IScheduleMachineFilterRule<C, T, M> resolveStaticMachineFilterRule(C context) {
        if (context == null || context.getParamMap() == null) {
            return null;
        }
        return this.resolveMachineFilterRule(context);
    }

    /**
     * 预评估待排任务列表在本班静态硬约束（定点、口型、胶料、禁排、开班及共享错班）下的可行机台数，
     * 仅 1 台可行时打标 {@code singleMachineRestricted=true}，供后续各阶段排序优先保护紧缺机台产能。
     *
     * @param context 排程上下文
     * @param tasks   待评估任务列表
     */
    @Override
    public void evaluateStaticMachineFeasibility(C context, List<T> tasks) {
        if (context == null || CollUtil.isEmpty(tasks)) {
            return;
        }
        IScheduleMachineFilterRule<C, T, M> filterRule = this.resolveStaticMachineFilterRule(context);
        if (filterRule == null) {
            return;
        }
        this.staticFeasibilityEvaluator.evaluateTasks(
                context, tasks, filterRule, this::copyCandidate,
                this.candidateCapacityHelper, this.machineAssignmentEngine);
    }

    protected abstract IScheduleMachineScoreStrategy<C, T, M> resolveMachineScoreStrategy(C context);

    protected void applyRuntimePlanQtyResult(T task, SchedulePlanQtyResultModel result) {
        if (task == null || result == null) {
            return;
        }
        task.setBaseDemandQty(result.getBaseDemandQty());
        task.setPreLossPlanQty(result.getPreLossPlanQty());
        task.setPlanQtyBeforeToolLimit(result.getPlanQtyBeforeToolLimit());
        task.setLossAddQty(result.getLossAddQty());
        task.setMinStartAdjustQty(result.getMinStartAdjustQty());
        task.setTailRoundAdjustQty(result.getTailRoundAdjustQty());
        task.setToolLimitAdjustQty(result.getToolLimitAdjustQty());
        task.setToolOverflowQty(result.getToolOverflowQty());
        task.setCapacityAdjustQty(result.getCapacityAdjustQty());
        task.setPlanQty(result.getFinalPlanQty());
        task.setCalcFormulaDesc(result.getCalcFormulaDesc());
    }

    public abstract T copyOverflowTask(T source, Integer shiftOrder, BigDecimal planQty,
                                       Integer sourceShift, int overflowIndex, String machineCode);

    protected abstract T copyFutureEarlyFillTask(T sourceTask, Integer targetShiftOrder, BigDecimal planQty,
                                                 Integer sourceShiftOrder, int earlyFillIndex, String machineCode);

    protected void addFutureEarlyFillTrace(C context, T targetTask, T sourceTask, Integer currentShiftOrder,
                                           Integer targetShiftOrder, String machineCode, BigDecimal qty) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("sourceTask", sourceTask.getBusinessKey());
        evidence.put("sourceShiftOrder", targetShiftOrder);
        evidence.put("targetShiftOrder", currentShiftOrder);
        evidence.put("machineCode", machineCode);
        evidence.put("earlyFillQty", qty);
        ExtrusionAssignTraceSupport.traceOf(context, targetTask, this::newRuleTrace)
                .addRuleHit("EARLY_FILL", "PASS", evidence);
    }

    protected T findMergeTarget(C context, String machineCode, Integer shiftOrder, T sourceTask) {
        if (context == null || sourceTask == null || StrUtil.isBlank(machineCode) || shiftOrder == null) {
            return null;
        }
        ScheduleTaskLinkedList<T> chain =
                context.getTaskChain(machineCode, shiftOrder);
        if (chain == null || CollUtil.isEmpty(chain.toList())) {
            return null;
        }
        for (ScheduleTaskNode<T> node : chain.toList()) {
            T targetTask = node.getTask();
            if (targetTask != null
                    && Objects.equals(targetTask.getProcessCode(), sourceTask.getProcessCode())
                    && Objects.equals(targetTask.getGlueCode(), sourceTask.getGlueCode())
                    && Objects.equals(targetTask.getMouthPlateCode(), sourceTask.getMouthPlateCode())) {
                return targetTask;
            }
        }
        return null;
    }

    @Override
    public void beforeRecalculateShiftPlans(C context, List<T> shiftTaskList, Map<String, BigDecimal> runtimeStockMap) {
        if (context == null || CollUtil.isEmpty(shiftTaskList)) {
            return;
        }
        SchedulePostTailShiftParameter parameter = context.getPostTailShiftParameter();
        for (T task : shiftTaskList) {
            if (task == null) {
                continue;
            }
            SchedulePostTailCloseOutState closeOutState = context.getPostTailCloseOutStateMap()
                    .get(task.getProcessCode());
            SchedulePostTailDecision decision = SchedulePostTailTaskRuleApplier.apply(
                    task, closeOutState, parameter,
                    this.getPostTailBlockedCode(), this.resolvePostTailBlockedReasonDesc());
            if (Boolean.TRUE.equals(decision == null ? null : decision.getBlocked())) {
                if (context.isTwoPhaseEnabled()) {
                    SchedulePostTailPlanQtyCalculator.calculateTwoPhase(task);
                } else {
                    SchedulePostTailPlanQtyCalculator.calculate(task);
                }
                SchedulePostTailTaskRuleApplier.clearReasonWhenBlockedGapIsZero(
                        task, this.getPostTailBlockedCode());
            }
        }
    }

    protected String resolvePostTailBlockedReasonDesc() {
        String i18nKey = this.getPostTailBlockedI18nKey();
        String message = StrUtil.isBlank(i18nKey) ? null : I18nUtil.getMessage(i18nKey);
        return StrUtil.isBlank(message) || message.startsWith("ui.")
                ? this.getPostTailBlockedDefaultDesc() : message;
    }

    public boolean isPostTailShiftBlockedForTarget(C context, T task, int shiftOrder) {
        if (context == null || task == null || StrUtil.isBlank(task.getProcessCode())) {
            return false;
        }
        SchedulePostTailCloseOutState closeOutState = context.getPostTailCloseOutStateMap()
                .get(task.getProcessCode());
        SchedulePostTailDecision decision = SchedulePostTailRuleEvaluator.evaluate(
                closeOutState, shiftOrder, context.getPostTailShiftParameter());
        return Boolean.TRUE.equals(decision.getBlocked());
    }

    public void refreshPostTailTargetDecision(C context, T task) {
        if (context == null || task == null) {
            return;
        }
        SchedulePostTailCloseOutState closeOutState = context.getPostTailCloseOutStateMap()
                .get(task.getProcessCode());
        SchedulePostTailTaskRuleApplier.apply(
                task, closeOutState, context.getPostTailShiftParameter(),
                this.getPostTailBlockedCode(), this.resolvePostTailBlockedReasonDesc());
    }

    @Override
    public void beforeRecalculateTaskPlanQty(C context, T task, BigDecimal openingStockQty) {
        if (task == null || !Boolean.TRUE.equals(task.getPostTailShiftBlocked())) {
            return;
        }
        task.setRollingStockQty(openingStockQty);
        if (ScheduleDemandWindowSupport.isSpecialSpecCoverageExempt(task)) {
            task.setStockCoverageCovered(null);
            task.setStockCoverageStockGapQty(null);
            task.setTwoShiftStockCovered(null);
            task.setTwoShiftStockGapQty(null);
        } else {
            if (task.getStockCoverageDemandQty() != null) {
                BigDecimal coverageDemand = task.getStockCoverageDemandQty();
                task.setStockCoverageCovered(coverageDemand.compareTo(this.nvl(openingStockQty)) <= 0);
                task.setStockCoverageStockGapQty(coverageDemand.subtract(this.nvl(openingStockQty)));
            }
            BigDecimal twoShiftDemandQty = task.getTwoShiftDemandQty() == null
                    ? this.nvl(task.getCurrentShiftDemandQty()).add(this.nvl(task.getNextShiftDemandQty()))
                    : task.getTwoShiftDemandQty();
            task.setTwoShiftStockCovered(twoShiftDemandQty.compareTo(this.nvl(openingStockQty)) <= 0);
            task.setTwoShiftStockGapQty(twoShiftDemandQty.subtract(this.nvl(openingStockQty)));
        }
        // 基础顺延量已经冻结，禁排复核只记录缺口，不能重算并覆盖原请求。
        if (task.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY) {
            task.setPostTailBlockedQty(this.nvl(task.getPlanQty()).max(this.nvl(task.getBaseRequestQty())));
        } else if (context != null && context.isTwoPhaseEnabled()) {
            SchedulePostTailPlanQtyCalculator.calculateTwoPhase(task);
        } else {
            SchedulePostTailPlanQtyCalculator.calculate(task);
        }
        if (task.getPostTailBlockedQty().compareTo(BigDecimal.ZERO) > 0
                && task.getUnplannedReasonCode() == null) {
            task.setUnplannedReasonCode(this.getPostTailBlockedCode());
            task.setUnplannedReasonDesc(this.resolvePostTailBlockedReasonDesc());
        }
        SchedulePostTailTaskRuleApplier.clearReasonWhenBlockedGapIsZero(
                task, this.getPostTailBlockedCode());
    }

    protected abstract String getPostTailBlockedCode();

    protected abstract String getPostTailBlockedI18nKey();

    protected abstract String getPostTailBlockedDefaultDesc();

    protected abstract String getNoProductionNeededCode();

    protected abstract String getNoProductionNeededDesc();

    protected abstract String getPresetMachineBindSource();

    protected abstract M newCandidateInstance();

    protected List<M> sortSelectedFirst(T task, List<M> sortedCandidates, M selectedCandidate) {
        return sortedCandidates;
    }

    protected void refreshDemandPolicyIfNeeded(T task, C context) {
        // 默认空实现，由 TM 子类覆写刷新试制需求政策。
    }

    protected Map<String, Object> buildAssignmentSnapshotScope(C context) {
        return Collections.emptyMap();
    }

    protected abstract void markNoAvailableMachine(T task);

    protected abstract void markUnplannedCapacity(T task);

    protected void markUnplannedByCode(T task, String reasonCode, String reasonDesc) {
        task.setUnplannedReasonCode(reasonCode);
        task.setUnplannedReasonDesc(reasonDesc);
    }

    protected abstract void markCarryoverUnplanned(T task, BigDecimal capacityOverflowQty, BigDecimal toolOverflowQty,
                                                   String sourceType, boolean hasPostTailBlockedTarget,
                                                   boolean hasAllowedCarryoverTarget);

    protected abstract String[] resolveUnplannedReasonPairFromCandidates(List<M> candidates);

    protected abstract RetainedFactSeeder.SeedResult<T> resolveRetainedFactSeedResult(C context);

    protected abstract BigDecimal resolveBaseTailRemainQty(T task);

    protected boolean sortRecalcByProcessCode() {
        return false;
    }

    protected boolean shouldDeductFloorTasksInRolling() {
        return false;
    }

    protected boolean filterRetainedFactInTwoPhase() {
        return false;
    }

    protected boolean fallbackRemainOnNullInExpand() {
        return false;
    }

    protected boolean fallbackEngineOnNullPlanCalc() {
        return false;
    }

    protected boolean supportsSameShiftCapacityRelay() {
        return false;
    }

    protected boolean useTargetTaskForEarlyFillToolCheck() {
        return false;
    }

    protected void fillDefaultMachineForZeroPlanTask(T task, C context) {
        // 默认不回填，由 TM 子类覆写。
    }

    protected void mergeSelectedCandidateTrace(C context, T task, M runtimeCandidate) {
        context.getCandidateTraceMap().put(task.getBusinessKey(), Collections.singletonList(runtimeCandidate));
    }

    protected void acceptTrialMinimumAssignment(T task, BigDecimal assigned) {
        // 默认空实现，由 TM 子类覆写。
    }

    @Override
    public void optimizeShiftMachineChains(C context, int shiftOrder) {
        if (context == null || context.getTaskChainGroup() == null
                || context.getRecalcScope().isFrozen(shiftOrder)) {
            return;
        }
        ExtrusionShiftSequenceSupplyThreshold threshold = this.resolveShiftSequenceSupplyThreshold(context);
        List<ScheduleTaskLinkedList<T>> shiftChains = context.getTaskChainGroup().values().stream()
                .filter(chain -> chain != null && chain.getSize() >= 2)
                .filter(chain -> {
                    ScheduleTaskNode<T> head = chain.toList().get(0);
                    return head != null && Objects.equals(shiftOrder, head.getShiftOrder());
                })
                .sorted(Comparator.comparing(chain -> {
                    ScheduleTaskNode<T> head = chain.toList().get(0);
                    return head.getMachineCode() == null ? "" : head.getMachineCode();
                }))
                .collect(Collectors.toList());
        for (ScheduleTaskLinkedList<T> chain : shiftChains) {
            ScheduleTaskNode<T> head = chain.toList().get(0);
            String machineCode = head.getMachineCode();
            ExtrusionShiftChainSequenceOptimizer.OptimizeResult result = this.shiftChainSequenceOptimizer.optimize(
                    context,
                    chain,
                    machineCode,
                    shiftOrder,
                    this.candidateCapacityHelper,
                    this.getCandidateCapacityConfig(),
                    this.taskChainScheduleService,
                    threshold);
            if (result.isEvaluated()) {
                context.appendProcessLog(result.toProcessLogText());
            }
        }
    }

    /**
     * 解析当前领域班内顺序优化的极急/紧缺供料小时阈值配置。
     *
     * @param context 排程上下文
     * @return 供料小时阈值快照
     */
    protected abstract ExtrusionShiftSequenceSupplyThreshold resolveShiftSequenceSupplyThreshold(C context);

    /**
     * 从排程上下文参数表中解析非负数值参数，缺失或非法时回退默认值。
     *
     * @param context      排程上下文
     * @param paramCode    参数编码
     * @param defaultValue 默认值文本
     * @return 解析后的非负数值
     */
    protected final BigDecimal resolveDecimalParam(C context, String paramCode, String defaultValue) {
        if (context == null || context.getParamMap() == null || context.getParamMap().get(paramCode) == null) {
            return new BigDecimal(defaultValue);
        }
        String raw = context.getParamMap().get(paramCode).getEffectiveValue();
        if (StrUtil.isBlank(raw)) {
            return new BigDecimal(defaultValue);
        }
        try {
            BigDecimal parsed = new BigDecimal(raw.trim());
            return parsed.signum() < 0 ? new BigDecimal(defaultValue) : parsed;
        } catch (NumberFormatException exception) {
            return new BigDecimal(defaultValue);
        }
    }

    protected void afterFinishAssignment(C context) {
        // 默认空实现，由 TM 子类覆写输出未排汇总。
    }
}
