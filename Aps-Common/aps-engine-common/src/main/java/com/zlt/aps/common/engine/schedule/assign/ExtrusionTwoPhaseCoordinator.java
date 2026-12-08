package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.engine.schedule.ScheduleTaskLinkedList;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleConstraintCalculator;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger;
import com.zlt.aps.common.engine.schedule.engine.*;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧两阶段排程协调器。
 *
 * <p>负责延迟任务链时间终算、基础轮未完成请求登记、基础轮与备库轮任务准备、
 * 已有行备库扩增、同源请求吸收及两阶段日志输出。</p>
 */
public final class ExtrusionTwoPhaseCoordinator {

    private static final BigDecimal MILLIS_PER_HOUR = new BigDecimal("3600000");

    /**
     * 延迟时间终算模式下，对每条需要生成本次计划时间的任务链统一重算一次顺序与起止时间。
     *
     * @param context          排程上下文
     * @param chainService     任务链服务
     * @param logger           领域服务日志实例
     * @param <C>              上下文类型
     * @param <T>              任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void recalculateDeferredChainTimes(
            C context,
            ExtrusionChainPort<C, T> chainService,
            Logger logger) {
        if (context == null || !context.isChainTimeDeferred()) {
            return;
        }
        long finalCalcStartMs = System.currentTimeMillis();
        List<ScheduleTaskLinkedList<T>> chains = context.getTaskChainGroup().values().stream()
                .filter(chain -> chain != null && chain.getSize() > 0)
                .collect(Collectors.toList());
        for (ScheduleTaskLinkedList<T> chain : chains) {
            ScheduleTaskNode<T> head = chain.toList().get(0);
            if (context.getRecalcScope().isFrozen(head.getShiftOrder())) {
                continue;
            }
            chainService.recalculateChainTimes(context, chain, head.getMachineCode(), head.getShiftOrder());
        }
        logger.info("[SCHEDULE_PERF] 任务链时间统一终算 batchNo={}, chainCount={}, ms={}",
                context.getBatchNo(), chains.size(), System.currentTimeMillis() - finalCalcStartMs);
    }

    /**
     * 按基础实际量刷新最晚开始时点供解释追溯。
     *
     * @param context                 排程上下文
     * @param task                    基础实际行
     * @param standingHoursParamCode  静置时长参数编码
     */
    public void refreshTwoPhaseLatestStart(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                           ScheduleTaskDraftModel task,
                                           String standingHoursParamCode) {
        if (task == null || task.getStockShortageTime() == null || this.nvl(task.getMachineSpeed()).signum() <= 0) {
            return;
        }
        ScheduleParamValueModel standingParam = context.getParamMap().get(standingHoursParamCode);
        if (standingParam == null || StrUtil.isBlank(standingParam.getEffectiveValue())) {
            return;
        }
        BigDecimal standingHours = new BigDecimal(standingParam.getEffectiveValue().trim());
        BigDecimal productionHours = this.nvl(task.getBaseAssignQty())
                .divide(task.getMachineSpeed(), 12, RoundingMode.HALF_UP);
        long offsetMillis = standingHours.add(productionHours).multiply(MILLIS_PER_HOUR).longValue();
        task.setLatestStartTime(new Date(task.getStockShortageTime().getTime() - offsetMillis));
    }

    /**
     * 解释轨迹和过程日志读取同一组数量与原因，不在日志中重新求目标。
     *
     * @param context          排程上下文
     * @param task             当前草稿或片段
     * @param event            稳定阶段事件
     * @param i18nPrefix       国际化前缀（如 ui.tm.schedule.twoPhase / ui.tc.schedule.twoPhase）
     * @param traceSupplier    轨迹工厂
     * @param <T>              任务类型
     * @param <R>              轨迹类型
     */
    public <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void appendTwoPhaseLog(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            T task,
            String event,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new ScheduleTwoPhaseEvidence().snapshot(task);
        evidence.put("event", event);
        evidence.put("twoPhaseEnabled", true);
        evidence.put("twoPhaseBaseSortMode", context.getTwoPhaseBaseSortMode());
        context.getTwoPhaseTaskEvents().computeIfAbsent(task.getOriginBaseQuotaKey(),
                key -> new ArrayList<>()).add(evidence);
        ExtrusionAssignTraceSupport.traceOf(context, task, traceSupplier).addRuleHit(event, "PASS", evidence);
        String reasonText = task.getTwoPhaseReasonCodes() == null ? "" : task.getTwoPhaseReasonCodes().stream()
                .map(reason -> I18nUtil.getMessage(i18nPrefix + ".reason." + reason))
                .distinct().collect(Collectors.joining("; "));
        if (StrUtil.isBlank(reasonText)) {
            reasonText = I18nUtil.getMessage(i18nPrefix + ".reason.none");
        }
        String message = MessageFormat.format(
                I18nUtil.getMessage(i18nPrefix + ".allocation"),
                I18nUtil.getMessage(i18nPrefix + ".event." + event),
                task.getProcessCode(), this.displayTwoPhaseQty(task.getBaseRequestQty()),
                this.displayTwoPhaseQty(task.getTargetRequestQty()),
                this.displayTwoPhaseQty(task.getBaseAssignQty()), this.displayTwoPhaseQty(task.getExtraAssignQty()),
                this.displayTwoPhaseQty(task.getBaseRemaining()),
                this.displayTwoPhaseQty(task.getExtraRemaining()), reasonText,
                this.displayTwoPhaseQty(task.getExtraPotentialQty()), this.displayTwoPhaseQty(task.getExtraTargetQty()),
                this.displayTwoPhaseQty(task.getExtraAllowedQty()),
                this.displayTwoPhaseQty(task.getExtraActualQty()),
                Objects.toString(task.getMachineCode(), "-"));
        context.appendDeferredShiftProcessLog(task.getShiftOrder(), "{0}", message);
    }

    /**
     * 阶段 3（EXTRA_ADVANCE）专用轨迹与过程日志：显式输出目标成型班、本次提前合并量、累计提前合并量与最新计划量。
     */
    private <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void appendExtraAdvanceLog(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            T task,
            Integer targetFormingShift,
            BigDecimal stepAllowed,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new ScheduleTwoPhaseEvidence().snapshot(task);
        evidence.put("event", "EXTRA_ADVANCE");
        evidence.put("twoPhaseEnabled", true);
        evidence.put("twoPhaseBaseSortMode", context.getTwoPhaseBaseSortMode());
        evidence.put("advanceTargetFormingShift", targetFormingShift);
        evidence.put("advanceStepAllowed", stepAllowed);
        context.getTwoPhaseTaskEvents().computeIfAbsent(task.getOriginBaseQuotaKey(),
                key -> new ArrayList<>()).add(evidence);
        ExtrusionAssignTraceSupport.traceOf(context, task, traceSupplier).addRuleHit("EXTRA_ADVANCE", "PASS", evidence);
        String message = MessageFormat.format(
                I18nUtil.getMessage(i18nPrefix + ".advanceAllocation"),
                I18nUtil.getMessage(i18nPrefix + ".event.EXTRA_ADVANCE"),
                task.getProcessCode(),
                Objects.toString(targetFormingShift, "-"),
                this.displayTwoPhaseQty(stepAllowed),
                this.displayTwoPhaseQty(task.getExtraAdvanceQty()),
                Objects.toString(task.getExtraAdvanceEndShift(), "-"),
                this.displayTwoPhaseQty(task.getBaseAssignQty()),
                this.displayTwoPhaseQty(task.getExtraAssignQty()),
                this.displayTwoPhaseQty(task.getPlanQty()),
                Objects.toString(task.getMachineCode(), "-"));
        context.appendDeferredShiftProcessLog(task.getShiftOrder(), "{0}", message);
    }

    /**
     * 所有派机出口统一登记无候选请求，避免无机台或版本拒绝路径遗漏后班保供。
     *
     * @param context         排程上下文
     * @param task            本轮已尝试任务
     * @param carryoverActive 是否启用计划量顺延
     * @param i18nPrefix      国际化前缀
     * @param traceSupplier   轨迹工厂
     * @param <T>             任务类型
     * @param <R>             轨迹类型
     */
    public <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void afterBaseAssignmentAttempt(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            T task,
            boolean carryoverActive,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        if (task.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY
                || task.getQuantityStage() != ScheduleQuantityStage.PRE_LOSS_REQUEST
                || Boolean.TRUE.equals(task.getDispatchBlocked()) || !carryoverActive) {
            return;
        }
        BigDecimal request = task.getSettlementMode() == ScheduleSettlementMode.TAIL_DUAL_INPUT
                ? this.nvl(task.getTailPlanBaseRequestQty()) : this.nvl(task.getBaseRequestQty());
        if (request.signum() > 0) {
            task.setBaseAssignQty(BigDecimal.ZERO);
            task.setExtraAssignQty(BigDecimal.ZERO);
            task.setBaseRemaining(request);
            context.getTwoPhaseCarryLedger().stageRequestQuota(task, task, request,
                    this.resolveTwoPhaseSourceIdentities(task, context));
            new ScheduleTwoPhaseQuantityCalculator().addReason(task, "BASE_INCOMPLETE");
            this.appendTwoPhaseLog(context, task, "BASE_ASSIGN", i18nPrefix, traceSupplier);
        }
    }

    /**
     * 基础轮屏障后按原优先级扩增本班合法原行，产能与工装只结算增量。
     *
     * @param shiftOrder            当前班次
     * @param shiftTaskList         本班任务
     * @param context               排程上下文
     * @param host                  分配服务宿主回调
     * @param chainService          任务链服务
     * @param constraintCalculator  公共约束计算器
     * @param engine                公共机台分配引擎
     * @param filterRetainedFact    是否过滤保留事实任务
     * @param useTaskOverload       是否调用带任务的 calculateAllowedExtraForRow 重载
     * @param fallbackRemainOnNull  maxCapacity 为空时是否先回退到 remainCapacity（TC 特判）
     * @param standingParamCode     静置时长参数编码
     * @param i18nPrefix            国际化前缀
     * @param traceSupplier         轨迹工厂
     * @param <C>                   上下文类型
     * @param <T>                   任务类型
     * @param <R>                   轨迹类型
     * @param <M>                   候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void expandExtraInPlace(
            Integer shiftOrder,
            List<T> shiftTaskList,
            C context,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            ExtrusionChainPort<C, T> chainService,
            ScheduleConstraintCalculator constraintCalculator,
            MachineAssignmentEngine<C, T, ?> engine,
            boolean filterRetainedFact,
            boolean useTaskOverload,
            boolean fallbackRemainOnNull,
            String standingParamCode,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        this.expandExtraInPlace(shiftOrder, shiftTaskList, context, host, chainService, constraintCalculator,
                engine, filterRetainedFact, useTaskOverload, fallbackRemainOnNull,
                standingParamCode, i18nPrefix, traceSupplier, task -> true);
    }

    /**
     * 按谓词过滤后执行两阶段备库原地扩增（阶段 2A 仅 1 台机，阶段 2B 仅其余规格）。
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void expandExtraInPlace(
            Integer shiftOrder,
            List<T> shiftTaskList,
            C context,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            ExtrusionChainPort<C, T> chainService,
            ScheduleConstraintCalculator constraintCalculator,
            MachineAssignmentEngine<C, T, ?> engine,
            boolean filterRetainedFact,
            boolean useTaskOverload,
            boolean fallbackRemainOnNull,
            String standingParamCode,
            String i18nPrefix,
            Supplier<R> traceSupplier,
            Predicate<T> taskFilter) {
        context.setTwoPhasePhase("EXTRA");
        ScheduleTwoPhaseQuantityCalculator quantities = new ScheduleTwoPhaseQuantityCalculator();
        List<T> extraTasks = shiftTaskList.stream()
                .filter(Objects::nonNull)
                .filter(task -> !filterRetainedFact || task.getSettlementMode() != ScheduleSettlementMode.RETAINED_FACT)
                .filter(task -> taskFilter == null || taskFilter.test(task))
                .collect(Collectors.toList());
        this.evaluateUnassessedStaticFeasibility(context, extraTasks, host::evaluateStaticMachineFeasibility);
        new ScheduleTwoPhaseTaskOrder().sortExtraTasks(extraTasks);
        for (T task : extraTasks) {
            ScheduleTaskNode<T> node = context.getTaskNode(task.getBusinessKey());
            boolean existingRow = node != null && node.getOwnerList() != null
                    && Objects.equals(node.getShiftOrder(), shiftOrder) && this.nvl(node.getPlanQty()).signum() > 0;
            quantities.freezeExtraTarget(task, existingRow,
                    Objects.equals(task.getMachineCode(),
                            context.resolveProductMachineBinding(task.getProcessCode(), shiftOrder)), true);
            if (!Boolean.TRUE.equals(task.getExtraEligibleTask())) {
                this.appendTwoPhaseLog(context, task, "EXTRA_REDUCE", i18nPrefix, traceSupplier);
                continue;
            }
            M candidate = engine.findCandidateByMachineCode(context.getMachineCandidateList(), task.getMachineCode());
            if (candidate == null) {
                quantities.addReason(task, "BINDING_MACHINE_UNAVAILABLE_IN_LATER_SHIFT");
                this.appendTwoPhaseLog(context, task, "EXTRA_REDUCE", i18nPrefix, traceSupplier);
                continue;
            }
            BigDecimal remainingCapacity = this.resolveRemainingCapacity(
                    shiftOrder, task, context, candidate, host, fallbackRemainOnNull);
            BigDecimal curlLength = host.resolveCurlLength(task);
            BigDecimal quotaAvailable = host.resolveTailQuotaAvailable(task, context);
            BigDecimal rawAllowed = this.calculateRawAllowedExtra(task, context, host, quantities,
                    task.getExtraRemaining(), curlLength, remainingCapacity, quotaAvailable, useTaskOverload);
            BigDecimal allowed = constraintCalculator.capByTailQuota(rawAllowed, quotaAvailable);
            if (allowed.compareTo(rawAllowed) < 0) {
                task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "成型余量额度封顶"));
            }
            node.getOwnerList().toList().forEach(baseNode ->
                    this.refreshTwoPhaseLatestStart(context, baseNode.getTask(), standingParamCode));
            task.setExtraAllowedQty(allowed);
            if (allowed.signum() > 0) {
                quantities.recordExtraAssignment(task, allowed);
                chainService.changeQty(task.getBusinessKey(), task.getPlanQty(), shiftOrder, context);
                host.registerTailQuotaAssignment(task, context);
                host.applyCommittedToolState(task, allowed, context, "EXTRA_EXPAND");
                task.setMachineRemainCapacity(remainingCapacity.subtract(allowed).max(BigDecimal.ZERO));
            } else if (task.getExtraRemaining().signum() > 0) {
                quantities.addReason(task, "EXTRA_RESOURCE_LIMITED");
            }
            this.appendTwoPhaseLog(context, task, allowed.signum() > 0 ? "EXTRA_EXPAND" : "EXTRA_REDUCE",
                    i18nPrefix, traceSupplier);
        }
    }

    /**
     * 阶段 3（EXTRA_ADVANCE）：备库完成后，使用机台剩余产能原地逐班延伸合并本班已有规格
     * 在本批需求计算窗口（含超 CLASS8 外推）内的后续成型计划需求（0 新增换型）。
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void advanceExistingSpecsFutureDemand(
            Integer shiftOrder,
            List<T> shiftTaskList,
            C context,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            ExtrusionChainPort<C, T> chainService,
            ScheduleConstraintCalculator constraintCalculator,
            MachineAssignmentEngine<C, T, ?> engine,
            boolean filterRetainedFact,
            boolean useTaskOverload,
            boolean fallbackRemainOnNull,
            String standingParamCode,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        if (shiftTaskList == null || shiftTaskList.isEmpty()) {
            return;
        }
        context.setTwoPhasePhase("EXTRA_ADVANCE");
        ScheduleTwoPhaseQuantityCalculator quantities = new ScheduleTwoPhaseQuantityCalculator();
        List<T> candidates = shiftTaskList.stream()
                .filter(Objects::nonNull)
                .filter(task -> !filterRetainedFact || task.getSettlementMode() != ScheduleSettlementMode.RETAINED_FACT)
                .filter(task -> task.getExtraPolicy() == ScheduleExtraPolicy.ALLOW)
                .filter(task -> !ScheduleDemandOnlyQuantityPolicy.enabled(task))
                .filter(task -> this.nvl(task.getBaseRemaining()).signum() == 0)
                .filter(task -> task.getTailLimitQty() == null
                        || this.nvl(task.getPlanQty()).compareTo(task.getTailLimitQty()) < 0)
                .filter(task -> {
                    ScheduleTaskNode<T> node = context.getTaskNode(task.getBusinessKey());
                    return node != null && node.getOwnerList() != null
                            && Objects.equals(node.getShiftOrder(), shiftOrder)
                            && this.nvl(node.getPlanQty()).signum() > 0
                            && Objects.equals(task.getMachineCode(),
                            context.resolveProductMachineBinding(task.getProcessCode(), shiftOrder));
                })
                .collect(Collectors.toList());
        if (candidates.isEmpty()) {
            return;
        }
        this.evaluateUnassessedStaticFeasibility(context, candidates, host::evaluateStaticMachineFeasibility);
        new ScheduleTwoPhaseTaskOrder().sortExtraAdvanceTasks(candidates);
        int calcScale = host.getCalcScale();
        List<AdvanceCandidateState<T, M>> activeStates = this.buildAdvanceCandidateStates(
                candidates, context, host, engine, quantities, calcScale);
        int step = 0;
        while (!activeStates.isEmpty()) {
            boolean roundProgressed = false;
            Iterator<AdvanceCandidateState<T, M>> iterator = activeStates.iterator();
            while (iterator.hasNext()) {
                AdvanceCandidateState<T, M> state = iterator.next();
                if (step >= state.pendingShifts.size()) {
                    iterator.remove();
                    continue;
                }
                T task = state.task;
                ScheduleTaskNode<T> node = context.getTaskNode(task.getBusinessKey());
                if (node == null || node.getOwnerList() == null) {
                    iterator.remove();
                    continue;
                }
                Map.Entry<Integer, BigDecimal> shiftEntry = state.pendingShifts.get(step);
                Integer targetFormingShift = shiftEntry.getKey();
                BigDecimal cumulativeNetDemand = shiftEntry.getValue()
                        .subtract(state.rollingStock).max(BigDecimal.ZERO);
                BigDecimal newTargetCommitted = quantities.calculateAdvanceTargetCommittedQty(
                        task, cumulativeNetDemand, state.lossRate, state.curlLength, calcScale);
                BigDecimal rawStepNeeded = newTargetCommitted.subtract(this.nvl(task.getPlanQty())).max(BigDecimal.ZERO);
                if (rawStepNeeded.signum() == 0) {
                    if (task.getExtraAdvanceEndShift() == null
                            || targetFormingShift > task.getExtraAdvanceEndShift()) {
                        task.setExtraAdvanceEndShift(targetFormingShift);
                    }
                    roundProgressed = true;
                    continue;
                }
                BigDecimal stepNeeded = rawStepNeeded;
                if (task.getTailLimitQty() != null) {
                    BigDecimal tailHeadroom = task.getTailLimitQty()
                            .subtract(this.nvl(task.getPlanQty())).max(BigDecimal.ZERO);
                    if (tailHeadroom.signum() == 0) {
                        iterator.remove();
                        continue;
                    }
                    stepNeeded = stepNeeded.min(tailHeadroom);
                }
                BigDecimal remainingCapacity = this.resolveRemainingCapacity(
                        shiftOrder, task, context, state.candidate, host, fallbackRemainOnNull);
                BigDecimal quotaAvailable = host.resolveTailQuotaAvailable(task, context);
                BigDecimal rawAllowed = this.calculateRawAllowedExtra(task, context, host, quantities,
                        stepNeeded, state.curlLength, remainingCapacity, quotaAvailable, useTaskOverload);
                BigDecimal allowed = constraintCalculator.capByTailQuota(rawAllowed, quotaAvailable);
                if (allowed.compareTo(rawAllowed) < 0) {
                    task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "成型余量额度封顶"));
                }
                if (allowed.signum() > 0) {
                    node.getOwnerList().toList().forEach(baseNode ->
                            this.refreshTwoPhaseLatestStart(context, baseNode.getTask(), standingParamCode));
                    quantities.recordExtraAdvanceAssignment(task, allowed, targetFormingShift);
                    chainService.changeQty(task.getBusinessKey(), task.getPlanQty(), shiftOrder, context);
                    host.registerTailQuotaAssignment(task, context);
                    host.applyCommittedToolState(task, allowed, context, "EXTRA_ADVANCE");
                    task.setMachineRemainCapacity(remainingCapacity.subtract(allowed).max(BigDecimal.ZERO));
                    this.appendExtraAdvanceLog(context, task, targetFormingShift, allowed, i18nPrefix, traceSupplier);
                    roundProgressed = true;
                }
                boolean reachedTailLimit = task.getTailLimitQty() != null
                        && this.nvl(task.getPlanQty()).compareTo(task.getTailLimitQty()) >= 0;
                if (allowed.compareTo(rawStepNeeded) < 0 || reachedTailLimit) {
                    iterator.remove();
                }
            }
            if (!roundProgressed) {
                break;
            }
            step++;
        }
    }

    private <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> List<AdvanceCandidateState<T, M>> buildAdvanceCandidateStates(
            List<T> candidates,
            C context,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            MachineAssignmentEngine<C, T, ?> engine,
            ScheduleTwoPhaseQuantityCalculator quantities,
            int calcScale) {
        List<AdvanceCandidateState<T, M>> activeStates = new ArrayList<>();
        for (T task : candidates) {
            M machineCandidate = engine.findCandidateByMachineCode(
                    context.getMachineCandidateList(), task.getMachineCode());
            if (machineCandidate == null) {
                continue;
            }
            NavigableMap<Integer, BigDecimal> realDemandByShift =
                    ScheduleExtraCreateWindowSupport.resolveAdvanceDemandByShift(context, task);
            if (realDemandByShift.isEmpty()) {
                continue;
            }
            BigDecimal rollingStock = this.nvl(task.getRollingStockQty());
            BigDecimal lossRate = this.nvl(task.getResolvedLossRate());
            BigDecimal curlLength = host.resolveCurlLength(task);
            BigDecimal currentPlanQty = this.nvl(task.getPlanQty());
            List<Map.Entry<Integer, BigDecimal>> pendingShifts = new ArrayList<>();
            BigDecimal cumulativeDemand = BigDecimal.ZERO;
            boolean startFound = false;
            for (Map.Entry<Integer, BigDecimal> entry : realDemandByShift.entrySet()) {
                cumulativeDemand = cumulativeDemand.add(entry.getValue());
                if (!startFound) {
                    BigDecimal cumulativeNetDemand = cumulativeDemand.subtract(rollingStock).max(BigDecimal.ZERO);
                    BigDecimal newTargetCommitted = quantities.calculateAdvanceTargetCommittedQty(
                            task, cumulativeNetDemand, lossRate, curlLength, calcScale);
                    if (newTargetCommitted.compareTo(currentPlanQty) > 0) {
                        startFound = true;
                    }
                }
                if (startFound) {
                    pendingShifts.add(new AbstractMap.SimpleImmutableEntry<>(entry.getKey(), cumulativeDemand));
                }
            }
            if (!pendingShifts.isEmpty()) {
                activeStates.add(new AdvanceCandidateState<>(
                        task, machineCandidate, rollingStock, lossRate, curlLength, pendingShifts));
            }
        }
        return activeStates;
    }

    private <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> BigDecimal resolveRemainingCapacity(
            Integer shiftOrder,
            T task,
            C context,
            M candidate,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            boolean fallbackRemainOnNull) {
        BigDecimal speed = this.nvl(task.getMachineSpeed());
        BigDecimal maxCapacity = fallbackRemainOnNull && candidate.getMaxCapacity() == null
                ? this.nvl(candidate.getRemainCapacity())
                : host.resolveEffectiveShiftMaxCapacity(task, context, candidate);
        return maxCapacity
                .subtract(host.resolveMaintenanceHours(task, candidate).multiply(speed))
                .subtract(host.resolveAssignedPlanQty(context, task.getMachineCode(), shiftOrder))
                .subtract(host.resolveExistingSwitchDeduct(context, task.getMachineCode(), shiftOrder))
                .max(BigDecimal.ZERO);
    }

    private <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> BigDecimal calculateRawAllowedExtra(
            T task,
            C context,
            ExtrusionTwoPhaseCoordinator.TwoPhaseExpandOperations<C, T, M> host,
            ScheduleTwoPhaseQuantityCalculator quantities,
            BigDecimal targetExtraQty,
            BigDecimal curlLength,
            BigDecimal remainingCapacity,
            BigDecimal quotaAvailable,
            boolean useTaskOverload) {
        BigDecimal toolBalance = host.resolveCurrentAvailableToolQty(context, task);
        BigDecimal toolAllowed = toolBalance == null ? null : toolBalance.multiply(curlLength);
        return useTaskOverload
                ? quantities.calculateAllowedExtraForRow(task, task.getPlanQty(), targetExtraQty,
                curlLength, remainingCapacity, toolAllowed, quotaAvailable)
                : quantities.calculateAllowedExtraForRow(task.getPlanQty(), targetExtraQty,
                curlLength, remainingCapacity, toolAllowed, quotaAvailable);
    }

    /**
     * 冻结本班基础实际承接与缺口；缺口解释和生产事实分离，不把备库余额顺延。
     *
     * @param context         排程上下文
     * @param task            首轮原任务
     * @param actualQty       本班成功实际承接量
     * @param carryoverActive 是否启用计划量顺延
     * @param unplannedStatus 未排状态码
     * @param host            两阶段收尾回调
     * @param i18nPrefix      国际化前缀
     * @param traceSupplier   轨迹工厂
     * @param <C>             上下文类型
     * @param <T>             任务类型
     * @param <R>             轨迹类型
     * @param <M>             候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void finishTwoPhaseBaseAttempt(
            C context,
            T task,
            BigDecimal actualQty,
            boolean carryoverActive,
            String unplannedStatus,
            TwoPhaseBaseAttemptOperations<C, T, M> host,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        ScheduleTwoPhaseQuantityCalculator quantities = new ScheduleTwoPhaseQuantityCalculator();
        quantities.recordBaseAssignment(task, actualQty, task.getBaseRequired());
        if (task.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY) {
            if (this.nvl(actualQty).signum() > 0) {
                context.getTwoPhaseCarryLedger().commitRequestQuota(task);
            }
            context.getTwoPhaseCarryLedger().assignCarryBase(task, actualQty);
            quantities.acceptCommittedCandidates(task, actualQty, actualQty);
            quantities.recordBaseAssignment(task, actualQty, actualQty);
            this.appendTwoPhaseLog(context, task, "BASE_ASSIGN", i18nPrefix, traceSupplier);
            return;
        }
        Set<String> sourceIdentities = this.resolveTwoPhaseSourceIdentities(task, context);
        if (this.nvl(actualQty).signum() > 0) {
            this.commitOverlappingTwoPhaseRequests(context, task, sourceIdentities, host);
        }
        BigDecimal ownRemaining = context.getTwoPhaseCarryLedger().assignNativeBase(task, actualQty, sourceIdentities);
        if (this.nvl(task.getBaseRemaining()).signum() > 0) {
            quantities.addReason(task, "BASE_INCOMPLETE");
        }
        if (ownRemaining.signum() > 0) {
            T diagnostic = this.nvl(actualQty).signum() > 0
                    ? host.copyOverflowTask(task, task.getShiftOrder(), ownRemaining,
                    task.getShiftOrder(), 1, unplannedStatus) : task;
            if (diagnostic != task) {
                task.copyTwoPhaseStateTo(diagnostic);
            }
            diagnostic.setCopyPurpose(ScheduleCopyPurpose.UNPLANNED_DIAGNOSTIC);
            diagnostic.setQuantityStage(ScheduleQuantityStage.POST_LOSS_CANDIDATE);
            diagnostic.setPlanQty(ownRemaining);
            diagnostic.setBaseAssignQty(BigDecimal.ZERO);
            diagnostic.setExtraAssignQty(BigDecimal.ZERO);
            diagnostic.setExtraAdvanceQty(BigDecimal.ZERO);
            diagnostic.setExtraAdvanceEndShift(null);
            diagnostic.setExtraPotentialQty(BigDecimal.ZERO);
            diagnostic.setExtraTargetQty(BigDecimal.ZERO);
            diagnostic.setExtraRemaining(BigDecimal.ZERO);
            diagnostic.setMachineCode(null);
            host.markCapacityUnplanned(diagnostic);
            host.addContextTask(context, diagnostic);
            if (carryoverActive) {
                context.getTwoPhaseCarryLedger().stageQuota(task, diagnostic, ownRemaining, sourceIdentities);
            }
        }
        this.appendTwoPhaseLog(context, task, "BASE_ASSIGN", i18nPrefix, traceSupplier);
    }

    /**
     * 准备本班基础轮及独立保底承接任务。
     *
     * @param shiftOrder         当前班次
     * @param tasks              本班可变任务集合
     * @param context            排程上下文
     * @param filterRetainedFact 是否保留冻结/保底保留事实不参与重排排序
     * @param carryoverActive    是否启用顺延
     * @param host               基础顺延复制回调
     * @param <C>                上下文类型
     * @param <T>                任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void prepareBaseCarryTasks(
            Integer shiftOrder,
            List<T> tasks,
            C context,
            boolean filterRetainedFact,
            boolean carryoverActive,
            BaseCarryTaskOperations<C, T> host) {
        context.setTwoPhasePhase("BASE");
        if (tasks == null) {
            return;
        }
        if (filterRetainedFact) {
            List<T> retainedTasks = new ArrayList<>();
            List<T> assignableTasks = new ArrayList<>(tasks.size());
            for (T task : tasks) {
                if (task == null) {
                    continue;
                }
                if (task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT) {
                    retainedTasks.add(task);
                } else {
                    assignableTasks.add(task);
                }
            }
            this.appendBaseCarryIntents(shiftOrder, assignableTasks, context, carryoverActive, host);
            this.evaluateUnassessedStaticFeasibility(context, assignableTasks, host::evaluateStaticMachineFeasibility);
            new ScheduleTwoPhaseTaskOrder().sortBaseTasks(assignableTasks);
            tasks.clear();
            tasks.addAll(retainedTasks);
            tasks.addAll(assignableTasks);
            return;
        }
        this.appendBaseCarryIntents(shiftOrder, tasks, context, carryoverActive, host);
        this.evaluateUnassessedStaticFeasibility(context, tasks, host::evaluateStaticMachineFeasibility);
        new ScheduleTwoPhaseTaskOrder().sortBaseTasks(tasks);
    }

    /**
     * 按当前实际班初库存重新计算本班计划量。
     *
     * @param context               排程上下文
     * @param shiftTaskList         当前班原始生产任务
     * @param runtimeStockMap       已完成班次形成的实际可用库存
     * @param planCalcService       逐班计划量计算服务（可为空）
     * @param engine                公共机台分配引擎
     * @param policy                分配策略
     * @param fallbackEngineOnNull  planCalcService 为空时是否回退公共引擎重算（TC=true）
     * @param host                  两阶段请求准备回调
     * @param i18nPrefix            国际化前缀
     * @param traceSupplier         轨迹工厂
     * @param <C>                   上下文类型
     * @param <T>                   任务类型
     * @param <R>                   轨迹类型
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, ?>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace> void recalculateShiftPlans(
            C context,
            List<T> shiftTaskList,
            Map<String, BigDecimal> runtimeStockMap,
            ISchedulePlanCalcService<C, T> planCalcService,
            MachineAssignmentEngine<C, T, ISchedulePlanQtyStrategy<C, T>> engine,
            MachineAssignmentPolicy<C, T, ISchedulePlanQtyStrategy<C, T>> policy,
            boolean fallbackEngineOnNull,
            ShiftRecalculateOperations<C, T> host,
            String i18nPrefix,
            Supplier<R> traceSupplier) {
        if (planCalcService != null) {
            planCalcService.calculateShiftWithActualStock(context, shiftTaskList, runtimeStockMap);
        } else if (fallbackEngineOnNull) {
            engine.recalculateShiftPlans(context, shiftTaskList, runtimeStockMap, policy);
        }
        if (context.isTwoPhaseEnabled() && shiftTaskList != null && !shiftTaskList.isEmpty()) {
            context.setTwoPhasePhase("BASE");
            context.setTwoPhaseBaseSortMode("SUPPLY_HOURS");
            ScheduleTwoPhaseRequestPreparer preparer = new ScheduleTwoPhaseRequestPreparer();
            List<T> retainedTasks = new ArrayList<>();
            List<T> assignableTasks = new ArrayList<>(shiftTaskList.size());
            for (T task : shiftTaskList) {
                if (task == null) {
                    continue;
                }
                if (task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT) {
                    retainedTasks.add(task);
                    continue;
                }
                preparer.prepare(task, host.isTailTask(task), host.resolveTailLimitQty(task));
                host.reserveTailQuota(task, context);
                assignableTasks.add(task);
            }
            host.evaluateStaticMachineFeasibility(context, assignableTasks);
            for (T task : assignableTasks) {
                this.appendTwoPhaseLog(context, task, "TWO_PHASE_REQUEST", i18nPrefix, traceSupplier);
            }
            new ScheduleTwoPhaseTaskOrder().sortBaseTasks(assignableTasks);
            shiftTaskList.clear();
            shiftTaskList.addAll(retainedTasks);
            shiftTaskList.addAll(assignableTasks);
        }
    }

    /**
     * 仅对本班尚未评估静态可行压出机台的任务执行补评，避免同班多阶段重复评估与候选副本拷贝。
     *
     * @param context   排程上下文
     * @param tasks     待检查任务列表
     * @param evaluator 宿主静态评估回调
     * @param <C>       上下文类型
     * @param <T>       任务类型
     */
    private <C, T extends ScheduleTaskDraftModel> void evaluateUnassessedStaticFeasibility(
            C context,
            List<T> tasks,
            BiConsumer<C, List<T>> evaluator) {
        if (context == null || tasks == null || tasks.isEmpty() || evaluator == null) {
            return;
        }
        List<T> unassessedTasks = tasks.stream()
                .filter(Objects::nonNull)
                .filter(task -> task.getSingleMachineRestricted() == null)
                .collect(Collectors.toList());
        if (!unassessedTasks.isEmpty()) {
            evaluator.accept(context, unassessedTasks);
        }
    }

    /**
     * 专用已结算基础顺延任务复制器。
     *
     * @param quota           唯一原基础残量
     * @param shiftOrder      新生产班
     * @param allocationIndex 本班稳定分片序号
     * @param context         排程上下文
     * @param host            复制回调
     * @param <C>             上下文类型
     * @param <T>             任务类型
     * @return 尚未承接的独立顺延意图
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> T copyBaseCarryTask(
            ScheduleBaseCarryQuota<T> quota,
            Integer shiftOrder,
            int allocationIndex,
            C context,
            BaseCarryTaskOperations<C, T> host) {
        T source = quota.getSourceTask();
        T carry = host.copyOverflowTask(source, shiftOrder, quota.getRemainingQty(),
                quota.getSourceProductionShift(), allocationIndex, null);
        source.copyTwoPhaseStateTo(carry);
        carry.setDepthMachineCodeSet(source.getDepthMachineCodeSet() == null
                ? null : new LinkedHashSet<>(source.getDepthMachineCodeSet()));
        carry.setCopyPurpose(ScheduleCopyPurpose.BASE_CARRY);
        carry.setSettlementMode(quota.isCommitted() ? ScheduleSettlementMode.POST_LOSS_CARRY
                : source.getSettlementMode());
        carry.setQuantityStage(quota.isCommitted() ? ScheduleQuantityStage.POST_LOSS_CARRY
                : ScheduleQuantityStage.PRE_LOSS_REQUEST);
        carry.setExtraPolicy(ScheduleExtraPolicy.FORBID_BASE_CARRY);
        carry.setDispatchBlocked(false);
        carry.setPlanQty(quota.getRemainingQty());
        carry.setCarryRequestQty(quota.getRemainingQty());
        if (!quota.isCommitted()) {
            carry.setBaseRequestQty(quota.getRemainingQty());
            carry.setTargetRequestQty(quota.getRemainingQty());
            carry.setPreLossPlanQty(quota.getRemainingQty());
            if (carry.getSettlementMode() == ScheduleSettlementMode.TAIL_DUAL_INPUT) {
                carry.setBaseDemandQty(quota.getRemainingQty());
                carry.setTailPlanBaseRequestQty(quota.getRemainingQty());
            }
        }
        carry.setBaseCommittedQty(quota.getRemainingQty());
        carry.setTargetCommittedQty(quota.getRemainingQty());
        carry.setBaseRequired(quota.getRemainingQty());
        carry.setBaseAssignQty(BigDecimal.ZERO);
        carry.setBaseRemaining(quota.getRemainingQty());
        carry.setExtraAssignQty(BigDecimal.ZERO);
        carry.setExtraAdvanceQty(BigDecimal.ZERO);
        carry.setExtraAdvanceEndShift(null);
        // 静态可行压出机台强依赖班次开班、工作日历及共享错班，跨班顺延必须清零以在目标班次重新评估。
        carry.setSingleMachineRestricted(null);
        carry.setStaticFeasibleMachineCount(null);
        carry.setSingleMachineRestrictReason(null);
        carry.setSingleMachineRestrictMachineCode(null);
        carry.setExtraPotentialQty(BigDecimal.ZERO);
        carry.setExtraTargetQty(BigDecimal.ZERO);
        carry.setExtraAllowedQty(BigDecimal.ZERO);
        carry.setExtraActualQty(BigDecimal.ZERO);
        carry.setExtraRemaining(BigDecimal.ZERO);
        carry.setUnplannedReasonCode(null);
        carry.setUnplannedReasonDesc(null);
        carry.setRollingStockQty(context.getRemainingStockMap().getOrDefault(carry.getProcessCode(), BigDecimal.ZERO));
        new ScheduleTwoPhaseRequestPreparer().relocateBaseCarry(carry, context.getScheduleDate(), shiftOrder,
                source.getProductionAllocKey(), carry.getBusinessKey());
        return carry;
    }

    /**
     * 展示两阶段数量，未取得时输出短横线。
     *
     * @param value 数量
     * @return 去尾零文本
     */
    public String displayTwoPhaseQty(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    /**
     * 后班原生生产吸收同源请求前，使用本次实际机台结算原请求。
     *
     * @param context    排程上下文
     * @param actualTask 已成功承接的后班任务
     * @param identities 可证明重叠的来源身份
     * @param host       两阶段收尾回调
     * @param <C>        上下文类型
     * @param <T>        任务类型
     * @param <M>        候选机台类型
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void commitOverlappingTwoPhaseRequests(
            C context,
            T actualTask,
            Set<String> identities,
            TwoPhaseBaseAttemptOperations<C, T, M> host) {
        M selected = host.findCandidateByMachineCode(context.getMachineCandidateList(), actualTask.getMachineCode());
        if (selected == null) {
            throw new IllegalStateException("Assigned task has no settlement machine");
        }
        ScheduleTailQuotaLedger ledger = host.resolveTailQuotaLedger(actualTask, context);
        String actualBusinessKey = actualTask.getBusinessKey();
        BigDecimal actualRegisteredQty = ledger == null ? BigDecimal.ZERO : ledger.assignedOf(actualBusinessKey);
        int index = 1;
        for (ScheduleBaseCarryQuota<T> quota : context.getTwoPhaseCarryLedger()
                .matchingRequests(actualTask, identities)) {
            T request;
            try {
                if (ledger != null) {
                    ledger.removeAssignment(actualBusinessKey);
                }
                request = this.copyBaseCarryTask(quota, actualTask.getShiftOrder(), index++, context, host);
                host.finalizeSelectedTaskPlan(request, selected, context, "BASE_REQUEST_ABSORPTION");
            } finally {
                if (ledger != null) {
                    ledger.assign(actualBusinessKey, actualRegisteredQty);
                }
            }
            host.removeTailQuotaAssignment(request, context);
            context.getTwoPhaseCarryLedger().commitRequestQuota(request);
        }
    }

    /**
     * 追加独立基础顺延意图任务。
     *
     * @param shiftOrder      当前班次
     * @param targetList      目标任务列表
     * @param context         排程上下文
     * @param carryoverActive 是否启用顺延
     * @param host            基础顺延复制回调
     * @param <C>             上下文类型
     * @param <T>             任务类型
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void appendBaseCarryIntents(
            Integer shiftOrder,
            List<T> targetList,
            C context,
            boolean carryoverActive,
            BaseCarryTaskOperations<C, T> host) {
        if (!carryoverActive) {
            return;
        }
        List<ScheduleBaseCarryQuota<T>> intents = context.getTwoPhaseCarryLedger()
                .standaloneIntents(shiftOrder, targetList);
        int allocationIndex = 1;
        for (ScheduleBaseCarryQuota<T> quota : intents) {
            T carry = this.copyBaseCarryTask(quota, shiftOrder, allocationIndex++, context, host);
            host.refreshPostTailTargetDecision(context, carry);
            host.beforeRecalculateTaskPlanQty(context, carry, carry.getRollingStockQty());
            new ScheduleTwoPhaseRequestPreparer().prepare(carry, false, null);
            targetList.add(carry);
        }
    }

    /**
     * 已有行备库扩增回调契约。
     *
     * @param <C> 上下文类型
     * @param <T> 任务类型
     * @param <M> 候选机台类型
     */
    public interface TwoPhaseExpandOperations<C, T, M> {
        BigDecimal resolveEffectiveShiftMaxCapacity(T task, C context, M candidate);

        BigDecimal resolveMaintenanceHours(T task, M candidate);

        BigDecimal resolveAssignedPlanQty(C context, String machineCode, Integer shiftOrder);

        BigDecimal resolveExistingSwitchDeduct(C context, String machineCode, Integer shiftOrder);

        BigDecimal resolveCurlLength(T task);

        BigDecimal resolveCurrentAvailableToolQty(C context, T task);

        BigDecimal resolveTailQuotaAvailable(T task, C context);

        void registerTailQuotaAssignment(T task, C context);

        void applyCommittedToolState(T task, BigDecimal assignedQty, C context, String taskSource);

        default int getCalcScale() {
            return 2;
        }

        /**
         * 在阶段二/阶段三排序前预评估任务本班静态可行压出机台，默认无动作以兼容精简单测。
         *
         * @param context 排程上下文
         * @param tasks   待评估任务列表
         */
        default void evaluateStaticMachineFeasibility(C context, List<T> tasks) {
        }
    }

    /**
     * 从完整来源组解析成型身份。
     *
     * @param task    原生任务
     * @param context 排程上下文
     * @param <T>     任务类型
     * @return 可证明的来源身份集合
     */
    private <T extends ScheduleTaskDraftModel> Set<String> resolveTwoPhaseSourceIdentities(
            T task,
            ScheduleContextModel<T, ?, ?, ?, ?> context) {
        SchedulePlanTaskGroup<T> group = context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        List<T> sources = group == null ? Collections.singletonList(task) : group.getSourceTaskList();
        return sources.stream()
                .map(source -> StrUtil.isNotBlank(source.getFormingSourceKey())
                        ? source.getFormingSourceKey() : source.getSourceBusinessKey())
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 空值转零。
     *
     * @param value 原始数值
     * @return 非空数值
     */
    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 基础顺延任务复制回调契约。
     *
     * @param <C> 上下文类型
     * @param <T> 任务类型
     */
    public interface BaseCarryTaskOperations<C, T> {
        T copyOverflowTask(T source, Integer shiftOrder, BigDecimal planQty,
                           Integer sourceShift, int sequence, String assignStatus);

        void refreshPostTailTargetDecision(C context, T task);

        void beforeRecalculateTaskPlanQty(C context, T task, BigDecimal openingStockQty);

        /**
         * 在基础顺延任务合入后预评估本班静态可行压出机台，默认无动作以兼容精简单测。
         *
         * @param context 排程上下文
         * @param tasks   待评估任务列表
         */
        default void evaluateStaticMachineFeasibility(C context, List<T> tasks) {
        }
    }

    /**
     * 班次计划量重算回调契约。
     *
     * @param <C> 上下文类型
     * @param <T> 任务类型
     */
    public interface ShiftRecalculateOperations<C, T> {
        boolean isTailTask(T task);

        BigDecimal resolveTailLimitQty(T task);

        void reserveTailQuota(T task, C context);

        /**
         * 在基础轮排序前预评估任务本班静态可行压出机台，默认无动作以兼容精简单测。
         *
         * @param context 排程上下文
         * @param tasks   待评估任务列表
         */
        default void evaluateStaticMachineFeasibility(C context, List<T> tasks) {
        }
    }

    /**
     * 基础轮尝试收尾回调契约。
     *
     * @param <C> 上下文类型
     * @param <T> 任务类型
     * @param <M> 候选机台类型
     */
    public interface TwoPhaseBaseAttemptOperations<C, T, M> extends BaseCarryTaskOperations<C, T> {
        M findCandidateByMachineCode(List<M> candidates, String machineCode);

        ScheduleTailQuotaLedger resolveTailQuotaLedger(T task, C context);

        void finalizeSelectedTaskPlan(T task, M selectedCandidate, C context, String taskSource);

        void removeTailQuotaAssignment(T task, C context);

        void markCapacityUnplanned(T task);

        void addContextTask(C context, T task);
    }

    private static final class AdvanceCandidateState<T extends ScheduleTaskDraftModel, M> {
        private final T task;
        private final M candidate;
        private final BigDecimal rollingStock;
        private final BigDecimal lossRate;
        private final BigDecimal curlLength;
        private final List<Map.Entry<Integer, BigDecimal>> pendingShifts;

        private AdvanceCandidateState(T task, M candidate, BigDecimal rollingStock,
                                      BigDecimal lossRate, BigDecimal curlLength,
                                      List<Map.Entry<Integer, BigDecimal>> pendingShifts) {
            this.task = task;
            this.candidate = candidate;
            this.rollingStock = rollingStock;
            this.lossRate = lossRate;
            this.curlLength = curlLength;
            this.pendingShifts = pendingShifts;
        }
    }
}
