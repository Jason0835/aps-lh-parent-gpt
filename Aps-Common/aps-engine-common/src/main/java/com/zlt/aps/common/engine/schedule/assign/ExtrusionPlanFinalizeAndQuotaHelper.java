package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.engine.schedule.constraint.*;
import com.zlt.aps.common.engine.schedule.engine.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 胎面/胎侧计划量终算、损耗、收尾双候选、成型余量额度与开产阈值协作器。
 *
 * <p>通过显式参数与回调保留 TM/TC 在试制 35 米规则、收尾上限基准字段、损耗来源标签及
 * 国际化前缀上的真实业务差异。</p>
 */
public final class ExtrusionPlanFinalizeAndQuotaHelper {

    private final ScheduleConstraintCalculator constraintCalculator = new ScheduleConstraintCalculator();

    /**
     * 在机台确认后按损耗率、收尾双候选、最小起排、卷曲取整、开产阈值、成型余量额度与工装限制结算最终计划量。
     *
     * @param task               当前任务
     * @param selectedCandidate  选中机台候选
     * @param context            排程上下文
     * @param taskSource         日志来源描述
     * @param host               终算领域回调
     * @param toolHelper         工装账本协作器
     * @param engine             公共机台分配引擎
     * @param traceSupplier      轨迹工厂
     * @param <C>                上下文类型
     * @param <T>                任务类型
     * @param <R>                轨迹类型
     * @param <M>                候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void finalizeSelectedTaskPlan(
            T task,
            M selectedCandidate,
            C context,
            String taskSource,
            PlanFinalizeOperations<C, T, M> host,
            ExtrusionToolAndInventoryLedgerHelper toolHelper,
            MachineAssignmentEngine<C, T, ?> engine,
            Supplier<R> traceSupplier) {
        this.finalizeSelectedTaskPlan(task, selectedCandidate, context, context, false, null,
                taskSource, host, toolHelper, engine, traceSupplier);
    }

    /**
     * 在机台确认后按损耗率、收尾双候选、最小起排、卷曲取整、开产阈值、成型余量额度与工装限制结算最终计划量（支持试算隔离）。
     *
     * @param task                    当前任务
     * @param selectedCandidate       选中机台候选
     * @param context                 读取资源状态的上下文
     * @param evidenceContext         写入过程日志与轨迹的证据上下文
     * @param dryRunProbe             是否为试算预览模式（为 true 时不写台账且不直接提交跨班基础额度）
     * @param stageCarryQuotaCommit   试算模式下需暂存跨班额度提交意图时的回调
     * @param taskSource              日志来源描述
     * @param host                    终算领域回调
     * @param toolHelper              工装账本协作器
     * @param engine                  公共机台分配引擎
     * @param traceSupplier           轨迹工厂
     * @param <C>                     上下文类型
     * @param <T>                     任务类型
     * @param <R>                     轨迹类型
     * @param <M>                     候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> void finalizeSelectedTaskPlan(
            T task,
            M selectedCandidate,
            C context,
            C evidenceContext,
            boolean dryRunProbe,
            Runnable stageCarryQuotaCommit,
            String taskSource,
            PlanFinalizeOperations<C, T, M> host,
            ExtrusionToolAndInventoryLedgerHelper toolHelper,
            MachineAssignmentEngine<C, T, ?> engine,
            Supplier<R> traceSupplier) {
        if (task == null || context == null) {
            return;
        }
        C logContext = evidenceContext == null ? context : evidenceContext;
        host.beforeFinalizeSelectedTaskPlan(task, selectedCandidate, context);
        int calcScale = host.getCalcScale();
        boolean postLossInput = context.isTwoPhaseEnabled() && this.isPostLossInputTask(task);
        BigDecimal preLossPlanQty = task.getPreLossPlanQty() == null
                ? this.nvl(task.getPlanQty()) : this.nvl(task.getPreLossPlanQty());
        ScheduleLossRuleMatchResult matchResult = host.resolveLossRule(task, selectedCandidate, context);
        BigDecimal resolvedLossRate = matchResult == null || matchResult.getLossRate() == null
                ? this.resolveFallbackLossRate(task, context, host.getFallbackLossParamCode())
                : this.nvl(matchResult.getLossRate());
        if (postLossInput && task.getResolvedLossRate() != null) {
            resolvedLossRate = task.getResolvedLossRate();
        }
        if (!postLossInput) {
            this.clearTailLossCandidateEvidence(task);
        }
        boolean tailTask = this.isTailTask(task, host.resolveProductLength(task));
        if (tailTask) {
            task.setTailQuotaAvailableQty(this.resolveTailQuotaAvailable(task, context, host));
        }
        BigDecimal curlLength = host.resolveCurlLength(task);
        ScheduleTwoPhaseQuantityCalculator phaseQuantities = new ScheduleTwoPhaseQuantityCalculator();
        boolean demandOnlyEnabled = host.supportsDemandOnlyPolicy() && ScheduleDemandOnlyQuantityPolicy.enabled(task);
        SchedulePlanQtyAdjustmentResult planQtyAdjustmentResult;
        if (postLossInput) {
            planQtyAdjustmentResult = phaseQuantities.postLossView(
                    task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY
                            ? task.getPlanQty() : task.getPresetInputPlanQty());
        } else if (demandOnlyEnabled && !context.isTwoPhaseEnabled() && !tailTask) {
            planQtyAdjustmentResult = ScheduleDemandOnlyQuantityPolicy.settle(
                    task, preLossPlanQty, resolvedLossRate, calcScale);
        } else if (tailTask) {
            planQtyAdjustmentResult = this.calculateTailPlanQtyAfterLoss(
                    task, resolvedLossRate, this.resolveTailQuotaApplicable(task, context, host), host);
        } else if (context.isTwoPhaseEnabled()) {
            planQtyAdjustmentResult = phaseQuantities.calculateNormalCandidates(
                    task, resolvedLossRate, curlLength, calcScale);
        } else {
            planQtyAdjustmentResult = this.constraintCalculator.calculatePlanQtyAfterLoss(
                    preLossPlanQty, resolvedLossRate, task.getMinStartQty(), curlLength, false, calcScale);
        }
        if (demandOnlyEnabled && tailTask && !postLossInput) {
            BigDecimal selectedPreLoss = planQtyAdjustmentResult.getPreLossPlanQty();
            planQtyAdjustmentResult = ScheduleDemandOnlyQuantityPolicy.settle(
                    task, selectedPreLoss, resolvedLossRate, calcScale);
        }
        if (demandOnlyEnabled && postLossInput
                && task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY
                && planQtyAdjustmentResult.getFinalPlanQty().signum() > 0
                && planQtyAdjustmentResult.getFinalPlanQty().compareTo(task.getDemandOnlyMinimumQty()) < 0) {
            planQtyAdjustmentResult.setMinStartAdjustQty(task.getDemandOnlyMinimumQty()
                    .subtract(planQtyAdjustmentResult.getFinalPlanQty()));
            planQtyAdjustmentResult.setFinalPlanQty(task.getDemandOnlyMinimumQty());
            planQtyAdjustmentResult.setPlanQtyAfterMinStart(task.getDemandOnlyMinimumQty());
        }
        if (demandOnlyEnabled) {
            task.setIntegerRoundingBeforeQty(planQtyAdjustmentResult.getPlanQtyAfterMinStart());
            task.setIntegerRoundingAddedQty(planQtyAdjustmentResult.getFinalPlanQty()
                    .subtract(planQtyAdjustmentResult.getPlanQtyAfterMinStart()).max(BigDecimal.ZERO));
        }

        BigDecimal planQtyAfterStandardRules = planQtyAdjustmentResult.getFinalPlanQty();
        BigDecimal startupPlanQtyLimit = this.resolveStartupPlanQtyLimit(context, task, host);
        BigDecimal planQtyBeforeQuotaCap = postLossInput ? planQtyAfterStandardRules
                : this.applyStartupFinalPlanQtyLimit(context, task, planQtyAfterStandardRules, host);
        task.setPlanQtyBeforeQuotaCap(planQtyBeforeQuotaCap);
        task.setTailQuotaCappedFlag(Boolean.FALSE);
        task.setTailQuotaCappedDiffQty(BigDecimal.ZERO);
        BigDecimal planQtyBeforeToolLimit = planQtyBeforeQuotaCap;
        if (this.resolveNormalTaskCapEnabled(task, context, host)) {
            BigDecimal tailQuotaAvailable = this.resolveTailQuotaAvailable(task, context, host);
            BigDecimal cappedPlanQty = this.capByTailQuotaWithMinFloor(
                    task, planQtyBeforeQuotaCap, tailQuotaAvailable);
            boolean quotaCapped = tailQuotaAvailable != null
                    && planQtyBeforeQuotaCap.compareTo(tailQuotaAvailable) > 0;
            boolean quotaReduced = quotaCapped && cappedPlanQty.compareTo(planQtyBeforeQuotaCap) < 0;
            planQtyBeforeToolLimit = cappedPlanQty;
            task.setTailQuotaCappedFlag(quotaCapped);
            task.setTailQuotaCappedDiffQty(quotaReduced
                    ? planQtyBeforeQuotaCap.subtract(cappedPlanQty).max(BigDecimal.ZERO)
                    : BigDecimal.ZERO);
            if (quotaReduced) {
                this.appendTailQuotaCapEvidence(logContext, task, tailQuotaAvailable, planQtyBeforeQuotaCap,
                        cappedPlanQty, host.resolveTailQuotaLedger(task, context), traceSupplier);
            }
        }
        if (context.isTwoPhaseEnabled()) {
            BigDecimal targetCandidate = tailTask || postLossInput ? planQtyAfterStandardRules
                    : this.nvl(task.getTargetCommittedQty());
            BigDecimal targetLegal = postLossInput ? targetCandidate
                    : this.applyStartupFinalPlanQtyLimit(context, task, targetCandidate, host);
            String twoPhaseI18nPrefix = host.getTwoPhaseI18nPrefix();
            if (tailTask && !postLossInput) {
                planQtyBeforeToolLimit = phaseQuantities.normalizeTailIntegerQty(task, planQtyBeforeToolLimit);
                targetLegal = targetLegal.setScale(0, RoundingMode.CEILING);
                if (!demandOnlyEnabled && this.nvl(task.getIntegerRoundingAddedQty()).signum() > 0) {
                    logContext.appendDeferredShiftProcessLog(task.getShiftOrder(),
                            I18nUtil.getMessage(twoPhaseI18nPrefix + ".integerCeiling"),
                            task.getProcessCode(), task.getIntegerRoundingBeforeQty(),
                            planQtyBeforeToolLimit, task.getIntegerRoundingAddedQty());
                }
            }
            if (!tailTask && !postLossInput) {
                if (!demandOnlyEnabled && this.nvl(task.getIntegerRoundingAddedQty()).signum() > 0) {
                    logContext.appendDeferredShiftProcessLog(task.getShiftOrder(),
                            I18nUtil.getMessage(twoPhaseI18nPrefix + ".normalIntegerCeiling"),
                            task.getProcessCode(), task.getIntegerRoundingBeforeQty(),
                            planQtyAfterStandardRules, task.getIntegerRoundingAddedQty());
                }
                if (!Boolean.TRUE.equals(task.getTailQuotaCappedFlag())) {
                    if (host.useTaskOverloadInTwoPhase()) {
                        planQtyBeforeToolLimit = phaseQuantities.calculateAllowedPlanQty(
                                task, planQtyBeforeToolLimit, curlLength);
                        targetLegal = phaseQuantities.calculateAllowedPlanQty(task, targetLegal, curlLength);
                    } else {
                        planQtyBeforeToolLimit = phaseQuantities.calculateAllowedPlanQty(
                                planQtyBeforeToolLimit, curlLength);
                        targetLegal = phaseQuantities.calculateAllowedPlanQty(targetLegal, curlLength);
                    }
                } else {
                    BigDecimal cappedTargetLegal = this.capByTailQuotaWithMinFloor(
                            task, targetLegal, this.resolveTailQuotaAvailable(task, context, host));
                    targetLegal = cappedTargetLegal.min(planQtyBeforeToolLimit);
                }
            }
            phaseQuantities.acceptCommittedCandidates(task, planQtyBeforeToolLimit, targetLegal);
            planQtyBeforeToolLimit = phaseQuantities.resolveBaseRequired(task);
            if (task.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY
                    && context.getTwoPhaseCarryLedger().isRequestQuota(task)) {
                planQtyBeforeToolLimit = context.getTwoPhaseCarryLedger().resolveRequestRequired(task);
                if (Boolean.TRUE.equals(task.getTailQuotaCappedFlag())) {
                    planQtyBeforeToolLimit = this.capByTailQuotaWithMinFloor(
                            task, planQtyBeforeToolLimit, this.resolveTailQuotaAvailable(task, context, host));
                }
                phaseQuantities.acceptCommittedCandidates(task, planQtyBeforeToolLimit, planQtyBeforeToolLimit);
                phaseQuantities.resolveBaseRequired(task);
                if (planQtyBeforeToolLimit.signum() == 0) {
                    if (!dryRunProbe) {
                        context.getTwoPhaseCarryLedger().commitRequestQuota(task);
                    } else if (stageCarryQuotaCommit != null) {
                        stageCarryQuotaCommit.run();
                    }
                }
            }
        }
        boolean startupThresholdAdjusted = planQtyBeforeQuotaCap.compareTo(planQtyAfterStandardRules) < 0;
        BigDecimal currentAvailableToolQty = toolHelper.resolveCurrentAvailableToolQty(context, task);
        BigDecimal originalToolLimitAdjustQty = this.nvl(task.getToolLimitAdjustQty());
        BigDecimal originalToolOverflowQty = this.nvl(task.getToolOverflowQty());
        BigDecimal finalPlanQty = planQtyBeforeToolLimit;
        BigDecimal toolLimitAdjustQty = BigDecimal.ZERO;
        BigDecimal toolOverflowQty = BigDecimal.ZERO;
        BigDecimal tailQuotaAvailable = this.resolveTailQuotaAvailable(task, context, host);
        BigDecimal toolLimitedQty = toolHelper.limitPlanQtyByCurrentTool(
                task, context, logContext, planQtyBeforeToolLimit, taskSource,
                task.getBusinessKey(), task.getShiftOrder(),
                Boolean.TRUE.equals(task.getTailQuotaCappedFlag()),
                host.supportsDemandOnlyPolicy(),
                host.getProductLabel(), host.getVehicleRateParamCode(), calcScale,
                host::resolveCurlLength, candidateTask -> this.isTailTask(candidateTask,
                        host.resolveProductLength(candidateTask)),
                tailQuotaAvailable,
                (overdrawnTask, assignedQty, toolAllowedQty) ->
                        this.recordTailQuotaToolOverdrawn(overdrawnTask, assignedQty, toolAllowedQty, engine));
        if (currentAvailableToolQty != null && curlLength.compareTo(BigDecimal.ZERO) > 0) {
            finalPlanQty = this.clampToolLimitedQtyByTailQuota(
                    task, context, logContext, toolLimitedQty, planQtyBeforeToolLimit,
                    host, toolHelper, traceSupplier);
            toolLimitAdjustQty = finalPlanQty.subtract(planQtyBeforeToolLimit)
                    .setScale(calcScale, RoundingMode.HALF_UP);
            toolOverflowQty = planQtyBeforeToolLimit.subtract(finalPlanQty).max(BigDecimal.ZERO)
                    .setScale(calcScale, RoundingMode.HALF_UP);
        } else if (originalToolOverflowQty.compareTo(BigDecimal.ZERO) > 0) {
            toolLimitAdjustQty = originalToolLimitAdjustQty;
            toolOverflowQty = originalToolOverflowQty;
        }
        task.setAvailableToolQty(currentAvailableToolQty);
        task.setResolvedLossRate(resolvedLossRate);
        task.setLossMatchLevel(this.resolveLossMatchLevel(task, context, matchResult, host.getFallbackLossParamCode()));
        task.setLossMatchSource(this.buildLossMatchSource(
                task, selectedCandidate, matchResult, task.getLossMatchLevel(), host.getLossProductFieldName()));
        task.setPreLossPlanQty(planQtyAdjustmentResult.getPreLossPlanQty());
        task.setLossAddQty(planQtyAdjustmentResult.getLossAddQty());
        task.setMinStartAdjustQty(planQtyAdjustmentResult.getMinStartAdjustQty());
        task.setTailRoundAdjustQty(tailTask
                ? planQtyAdjustmentResult.getPreLossPlanQty().subtract(this.nvl(task.getBaseDemandQty()))
                .setScale(calcScale, RoundingMode.HALF_UP)
                : planQtyAdjustmentResult.getRoundAdjustQty());
        task.setStartupThresholdAdjustQty(startupThresholdAdjusted
                ? planQtyBeforeQuotaCap.subtract(planQtyAfterStandardRules)
                : BigDecimal.ZERO);
        task.setPlanQtyBeforeToolLimit(planQtyBeforeToolLimit);
        task.setToolLimitAdjustQty(toolLimitAdjustQty);
        task.setToolOverflowQty(toolOverflowQty);
        task.setPlanQty(finalPlanQty);
        if (!dryRunProbe) {
            this.registerTailQuotaAssignment(task, context, finalPlanQty, host);
        }
        if (finalPlanQty.signum() <= 0 && task.getUnplannedReasonCode() == null
                && task.getTailQuotaAvailableQty() != null
                && task.getTailQuotaAvailableQty().compareTo(BigDecimal.ZERO) <= 0) {
            host.markQuotaExhaustedUnplanned(task);
        }
        if (host.supportsDemandOnlyPolicy()) {
            if (demandOnlyEnabled) {
                task.getDemandOnlyEvidence().put("netRequestQty", preLossPlanQty);
                task.getDemandOnlyEvidence().put("lossAddQty", planQtyAdjustmentResult.getLossAddQty());
                task.getDemandOnlyEvidence().put("minimumAddedQty", planQtyAdjustmentResult.getMinStartAdjustQty());
                task.getDemandOnlyEvidence().put("integerAddedQty", task.getIntegerRoundingAddedQty());
                task.getDemandOnlyEvidence().put("finalPlanQty", finalPlanQty);
                logContext.appendDeferredTaskProcessLog(task.getBusinessKey(), task.getShiftOrder(),
                        I18nUtil.getMessage("ui.tm.schedule.trialDemand.quantity"),
                        task.getProcessCode(), preLossPlanQty, resolvedLossRate,
                        planQtyAdjustmentResult.getMinStartAdjustQty(), finalPlanQty);
            }
            ExtrusionAssignTraceSupport.traceOf(logContext, task, traceSupplier).addRuleHit(
                    "TRIAL_DEMAND_ONLY", demandOnlyEnabled ? "PASS" : "SKIP", task.getDemandOnlyEvidence());
        }
        BigDecimal stockConsumptionDemandQty = Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                ? this.nvl(task.getFormingShutdownCloseOutDemandQty()) : this.nvl(task.getCurrentShiftDemandQty());
        task.setPlanStockQty(this.nvl(task.getRollingStockQty()).add(finalPlanQty)
                .subtract(stockConsumptionDemandQty).max(BigDecimal.ZERO));
        task.setCalcFormulaDesc(demandOnlyEnabled
                ? I18nUtil.getMessage("ui.tm.schedule.trialDemand.formula")
                : this.buildFinalPlanCalcFormulaDesc(task.getCalcFormulaDesc(), tailTask, engine));
        if (tailTask && this.nvl(task.getMinStartAdjustQty()).compareTo(BigDecimal.ZERO) > 0) {
            task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "收尾最小计划量补齐"));
        }
        if (startupPlanQtyLimit != null) {
            if (startupThresholdAdjusted) {
                task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "开产阈值封顶"));
            }
            Map<String, Object> startupEvidence = new LinkedHashMap<>();
            startupEvidence.put("phase", "MACHINE_FINALIZE");
            startupEvidence.put("shiftOrder", task.getShiftOrder());
            startupEvidence.put("currentShiftDemandQty", task.getCurrentShiftDemandQty());
            startupEvidence.put("rollingStockQty", task.getRollingStockQty());
            startupEvidence.put("supplyHours", task.getSupplyHours());
            startupEvidence.put("threshold", this.resolveStartupThreshold(context, host.getStartupThresholdParamCode()));
            startupEvidence.put("planQtyAfterStandardRules", planQtyAfterStandardRules);
            startupEvidence.put("planQtyLimit", startupPlanQtyLimit);
            startupEvidence.put("finalPlanQtyBeforeToolLimit", planQtyBeforeToolLimit);
            ExtrusionAssignTraceSupport.traceOf(logContext, task, traceSupplier).addRuleHit(
                    "STARTUP_THRESHOLD_ADJUST", startupThresholdAdjusted ? "PASS" : "SKIP", startupEvidence);
        }
        if (toolOverflowQty.compareTo(BigDecimal.ZERO) > 0) {
            task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "工装限制"));
        }
        if (context.isTwoPhaseEnabled()) {
            host.appendTwoPhaseLog(logContext, task, "MACHINE_FINALIZE");
        }
    }

    /**
     * 计算收尾任务的双候选含损耗计划量。
     *
     * @param task             当前收尾任务
     * @param resolvedLossRate 已解析损耗率
     * @param ceilToInteger    是否向上取整到整数米
     * @param host             终算领域回调
     * @param <T>              任务类型
     * @return 选中候选的计划量结算结果
     */
    public <T extends ScheduleTaskDraftModel> SchedulePlanQtyAdjustmentResult calculateTailPlanQtyAfterLoss(
            T task,
            BigDecimal resolvedLossRate,
            boolean ceilToInteger,
            PlanFinalizeOperations<?, T, ?> host) {
        BigDecimal basePlanQty = this.nvl(task.getBaseDemandQty());
        BigDecimal tailLimitQty = host.resolveTailLimitQty(task);
        ScheduleTailPlanQtyAdjustmentResult calculationResult = this.constraintCalculator.calculateTailPlanQtyAfterLoss(
                basePlanQty, tailLimitQty, resolvedLossRate, task.getTailMinPlanQty(),
                host.getCalcScale(), ceilToInteger);
        SchedulePlanQtyAdjustmentResult planCandidate = calculationResult.getPlanCandidate();
        SchedulePlanQtyAdjustmentResult tailLimitCandidate = calculationResult.getTailLimitCandidate();
        task.setTailPlanLossAddQty(planCandidate.getLossAddQty());
        task.setTailPlanCandidateQty(planCandidate.getFinalPlanQty());
        task.setTailLimitQty(tailLimitCandidate.getPreLossPlanQty());
        task.setTailLimitLossAddQty(tailLimitCandidate.getLossAddQty());
        task.setTailLimitCandidateQty(tailLimitCandidate.getFinalPlanQty());
        task.setTailSelectedPreLossPlanQty(calculationResult.getSelectedCandidate().getPreLossPlanQty());
        task.setTailLimitSource(host.resolveTailLimitSource(task));
        return calculationResult.getSelectedCandidate();
    }

    /**
     * 解析任务所属的当日成型总余量额度台账。
     *
     * @param task          当前任务
     * @param context       排程上下文
     * @param productLength 产品标准长度
     * @return 额度台账
     */
    public ScheduleTailQuotaLedger resolveTailQuotaLedger(ScheduleTaskDraftModel task,
                                                          ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                          BigDecimal productLength) {
        if (context == null || task == null) {
            return null;
        }
        Map<String, ScheduleTailQuotaLedger> ledgerMap = context.getTailQuotaLedgerMap();
        if (ledgerMap == null || ledgerMap.isEmpty()) {
            return null;
        }
        String bucketKey = ScheduleTailQuotaSourceCollector.resolveBucketKey(context.getFactoryCode(),
                context.getScheduleDate(), ScheduleTailQuotaSourceCollector.resolveProductCode(task), productLength);
        return ledgerMap.get(bucketKey);
    }

    /**
     * 解析当前任务还可使用的当日成型总余量剩余额度。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     * @return 剩余额度；未启用额度或任务不参与额度时返回 null
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> BigDecimal resolveTailQuotaAvailable(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        ScheduleTailQuotaLedger ledger = host.resolveTailQuotaLedger(task, context);
        return ledger == null ? null : ledger.availableFor(task.getBusinessKey());
    }

    /**
     * 判断额度对本任务是否适用，决定取整门控与台账登记。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     * @return 适用时返回 true
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> boolean resolveTailQuotaApplicable(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        return task != null && host.resolveTailQuotaLedger(task, context) != null
                && !Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && !this.isPostLossInputTask(task);
    }

    /**
     * 判断是否应将任务的实际承接量登记入成型余量额度台账。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     * @return 应登记时返回 true
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> boolean resolveTailQuotaRegisterApplicable(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        return task != null && host.resolveTailQuotaLedger(task, context) != null
                && !Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag());
    }

    /**
     * 解析未登记额度台账的原因编码。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     * @return 原因编码；未启用额度时返回 null
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> String resolveTailQuotaSkippedReason(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        if (host.resolveTailQuotaLedger(task, context) == null) {
            return null;
        }
        if (Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())) {
            return "SHUTDOWN_CLOSEOUT";
        }
        return null;
    }

    /**
     * 登记当前任务实际占用的当日成型总余量额度。
     *
     * @param task        当前任务
     * @param context     排程上下文
     * @param assignedQty 实际占用量
     * @param host        终算领域回调
     * @param <C>         上下文类型
     * @param <T>         任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void registerTailQuotaAssignment(
            T task,
            C context,
            BigDecimal assignedQty,
            PlanFinalizeOperations<C, T, ?> host) {
        if (this.resolveTailQuotaRegisterApplicable(task, context, host)) {
            ScheduleTailQuotaLedger ledger = host.resolveTailQuotaLedger(task, context);
            if (ledger != null) {
                ledger.assign(task.getBusinessKey(), this.nvl(assignedQty));
            }
            return;
        }
        if (task != null) {
            task.setTailQuotaSkippedReason(this.resolveTailQuotaSkippedReason(task, context, host));
        }
    }

    /**
     * 移除任务在当日成型总余量额度台账中的占位记录与班内预留。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void removeTailQuotaAssignment(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        if (task == null || context == null) {
            return;
        }
        ScheduleTailQuotaLedger ledger = host.resolveTailQuotaLedger(task, context);
        if (ledger != null) {
            ledger.removeAssignment(task.getBusinessKey());
            ledger.release(task.getBusinessKey());
        }
    }

    /**
     * 在两阶段请求准备后预占目标上限额度，避免同桶后序任务误读虚高可用额度。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param host    终算领域回调
     * @param <C>     上下文类型
     * @param <T>     任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void reserveTailQuota(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        if (!this.resolveTailQuotaApplicable(task, context, host)) {
            return;
        }
        ScheduleTailQuotaLedger ledger = host.resolveTailQuotaLedger(task, context);
        if (ledger == null) {
            return;
        }
        BigDecimal baseRequestQty = task.getBaseRequestQty();
        BigDecimal targetRequestQty = task.getTargetRequestQty();
        BigDecimal reserveQty = baseRequestQty == null ? targetRequestQty
                : (targetRequestQty == null ? baseRequestQty : baseRequestQty.max(targetRequestQty));
        if (reserveQty == null || reserveQty.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        ledger.reserve(task.getBusinessKey(), reserveQty);
    }

    /**
     * 额度耗尽导致计划量归零时，按封顶前计划量登记未排缺口。
     *
     * @param task          当前任务
     * @param context       排程上下文
     * @param host          终算领域回调
     * @param reasonCode    未排原因编码
     * @param traceSupplier 轨迹工厂
     * @param <C>           上下文类型
     * @param <T>           任务类型
     * @param <R>           轨迹类型
     * @return 已登记未排时返回 true
     */
    public <C extends ScheduleContextModel<T, ?, R, ?, ?>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace> boolean tryMarkQuotaExhaustedUnplanned(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host,
            String reasonCode,
            Supplier<R> traceSupplier) {
        if (!Boolean.TRUE.equals(task.getTailQuotaCappedFlag())) {
            return false;
        }
        BigDecimal quotaAvailable = this.resolveTailQuotaAvailable(task, context, host);
        if (quotaAvailable == null || quotaAvailable.signum() > 0) {
            return false;
        }
        BigDecimal quotaGapQty = this.nvl(task.getPlanQtyBeforeQuotaCap());
        if (quotaGapQty.signum() <= 0) {
            return false;
        }
        task.setTailQuotaCappedDiffQty(BigDecimal.ZERO);
        task.setPlanQty(quotaGapQty);
        BigDecimal stockConsumptionDemandQty = Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                ? this.nvl(task.getFormingShutdownCloseOutDemandQty()) : this.nvl(task.getCurrentShiftDemandQty());
        task.setPlanStockQty(this.nvl(task.getRollingStockQty())
                .subtract(stockConsumptionDemandQty).max(BigDecimal.ZERO));
        host.markQuotaExhaustedUnplanned(task);
        this.registerTailQuotaAssignment(task, context, BigDecimal.ZERO, host);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("phase", "MACHINE_FINALIZE");
        evidence.put("shiftOrder", task.getShiftOrder());
        evidence.put("reasonCode", reasonCode);
        evidence.put("planQtyBeforeQuotaCap", quotaGapQty);
        evidence.put("tailQuotaAvailableQty", quotaAvailable);
        evidence.put("quotaGapQty", quotaGapQty);
        ExtrusionAssignTraceSupport.traceOf(context, task, traceSupplier)
                .addRuleHit("FORMING_QUOTA_CAP", "REJECT", evidence);
        return true;
    }

    /**
     * 对机台定稿阶段传入的最终计划量执行开产阈值封顶。
     *
     * @param context      排程上下文
     * @param task         当前任务
     * @param finalPlanQty 封顶前计划量
     * @param host         终算领域回调
     * @param <C>          上下文类型
     * @param <T>          任务类型
     * @return 封顶后的计划量
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> BigDecimal applyStartupFinalPlanQtyLimit(
            C context,
            T task,
            BigDecimal finalPlanQty,
            PlanFinalizeOperations<C, T, ?> host) {
        BigDecimal normalizedFinalPlanQty = this.nvl(finalPlanQty).max(BigDecimal.ZERO);
        BigDecimal limit = this.resolveStartupPlanQtyLimit(context, task, host);
        if (limit == null) {
            return normalizedFinalPlanQty;
        }
        return normalizedFinalPlanQty.min(limit).max(BigDecimal.ZERO);
    }

    /**
     * 解析开产阈值小时数。
     *
     * @param context                 排程上下文
     * @param startupThresholdParam   开产阈值参数编码
     * @return 开产阈值小时数；未启用时返回 null
     */
    public BigDecimal resolveStartupThreshold(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                              String startupThresholdParam) {
        if (context == null || context.getParamMap() == null || StrUtil.isBlank(startupThresholdParam)) {
            return null;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(startupThresholdParam);
        if (paramValue == null || StrUtil.isBlank(paramValue.getEffectiveValue())) {
            return null;
        }
        try {
            BigDecimal threshold = new BigDecimal(paramValue.getEffectiveValue().trim());
            return threshold.compareTo(BigDecimal.ZERO) > 0 ? threshold : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * 解析兜底损耗率。
     *
     * @param task                   当前任务
     * @param context                排程上下文
     * @param fallbackLossParamCode  默认损耗率参数编码
     * @return 损耗率
     */
    public BigDecimal resolveFallbackLossRate(ScheduleTaskDraftModel task,
                                              ScheduleContextModel<?, ?, ?, ?, ?> context,
                                              String fallbackLossParamCode) {
        if (task != null && task.getLossRate() != null) {
            return task.getLossRate().max(BigDecimal.ZERO);
        }
        if (context == null || context.getParamMap() == null) {
            return BigDecimal.ZERO;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(fallbackLossParamCode);
        if (paramValue == null || StrUtil.isBlank(paramValue.getEffectiveValue())) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(paramValue.getEffectiveValue().trim()).max(BigDecimal.ZERO);
        } catch (NumberFormatException exception) {
            return BigDecimal.ZERO;
        }
    }

    /**
     * 判断是否配置了有效的默认损耗率参数。
     *
     * @param context               排程上下文
     * @param fallbackLossParamCode 默认损耗率参数编码
     * @return 已配置返回 true
     */
    public boolean hasConfiguredLossRate(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                         String fallbackLossParamCode) {
        if (context == null || context.getParamMap() == null) {
            return false;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(fallbackLossParamCode);
        return paramValue != null && "TABLE".equals(paramValue.getSource())
                && StrUtil.isNotBlank(paramValue.resolveConfiguredValue());
    }

    /**
     * 判断任务是否为有效收尾任务。
     *
     * @param task          当前任务
     * @param productLength 产品标准长度
     * @return 有效收尾任务返回 true
     */
    public boolean isTailTask(ScheduleTaskDraftModel task, BigDecimal productLength) {
        if (task == null) {
            return false;
        }
        if (Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())) {
            return true;
        }
        return "1".equals(task.getTailFlag())
                && this.nvl(task.getTailBalanceQty()).compareTo(BigDecimal.ZERO) > 0
                && this.nvl(productLength).compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * 判断任务是否为损耗后置输入任务。
     *
     * @param task 当前任务
     * @return 损耗后置预设或结转任务返回 true
     */
    public boolean isPostLossInputTask(ScheduleTaskDraftModel task) {
        return task != null && (task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_PRESET
                || task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY);
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> boolean resolveNormalTaskCapEnabled(
            T task,
            C context,
            PlanFinalizeOperations<C, T, ?> host) {
        return !this.isTailTask(task, host.resolveProductLength(task))
                && this.resolveTailQuotaApplicable(task, context, host);
    }

    private <C extends ScheduleContextModel<T, ?, R, ?, M>, T extends ScheduleTaskDraftModel,
            R extends ScheduleRuleTrace, M extends ScheduleMachineCandidateModel> BigDecimal clampToolLimitedQtyByTailQuota(
            T task,
            C context,
            C evidenceContext,
            BigDecimal toolLimitedQty,
            BigDecimal requestedQty,
            PlanFinalizeOperations<C, T, M> host,
            ExtrusionToolAndInventoryLedgerHelper toolHelper,
            Supplier<R> traceSupplier) {
        if (!this.resolveNormalTaskCapEnabled(task, context, host)
                || Boolean.TRUE.equals(task.getTailQuotaCappedFlag())) {
            return toolLimitedQty;
        }
        BigDecimal tailQuotaAvailable = this.resolveTailQuotaAvailable(task, context, host);
        if (tailQuotaAvailable == null || this.nvl(toolLimitedQty).compareTo(tailQuotaAvailable) <= 0) {
            return toolLimitedQty;
        }
        BigDecimal quotaCappedQty = this.capByTailQuotaWithMinFloor(task, toolLimitedQty, tailQuotaAvailable);
        BigDecimal toolAllowedQty = this.resolveToolAllowedPlanQty(task, context, requestedQty, host, toolHelper);
        BigDecimal clampedQty = toolAllowedQty == null ? quotaCappedQty
                : quotaCappedQty.min(toolAllowedQty.setScale(0, RoundingMode.CEILING));
        clampedQty = clampedQty.max(BigDecimal.ZERO);
        if (clampedQty.compareTo(toolLimitedQty) < 0) {
            this.appendToolRoundingQuotaClampEvidence(evidenceContext, task, tailQuotaAvailable, toolAllowedQty,
                    toolLimitedQty, clampedQty, host.resolveTailQuotaLedger(task, context), traceSupplier);
        }
        return clampedQty;
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> BigDecimal resolveToolAllowedPlanQty(
            T task,
            C context,
            BigDecimal requestedQty,
            PlanFinalizeOperations<C, T, ?> host,
            ExtrusionToolAndInventoryLedgerHelper toolHelper) {
        BigDecimal currentAvailableToolQty = toolHelper.resolveCurrentAvailableToolQty(context, task);
        BigDecimal effectiveToolQtyLimit = toolHelper.resolveEffectiveToolQtyLimit(
                context, host.getVehicleRateParamCode(), host.getCalcScale());
        if (currentAvailableToolQty == null || effectiveToolQtyLimit == null) {
            return null;
        }
        ScheduleToolLedgerResult limitResult = toolHelper.settleProductionBeforeRelease(
                task, this.nvl(requestedQty), currentAvailableToolQty, effectiveToolQtyLimit);
        return limitResult == null ? null : limitResult.getAllowedPlanQty();
    }

    private <R extends ScheduleRuleTrace> void appendToolRoundingQuotaClampEvidence(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal availableQty,
            BigDecimal toolAllowedQty,
            BigDecimal toolLimitedQty,
            BigDecimal clampedQty,
            ScheduleTailQuotaLedger ledger,
            Supplier<R> traceSupplier) {
        task.setCalcFormulaDesc(this.appendQuotaClampFormulaDesc(
                task.getCalcFormulaDesc(), availableQty, toolAllowedQty, clampedQty));
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("phase", "TOOL_ROUNDING_QUOTA_CLAMP");
        evidence.put("shiftOrder", task.getShiftOrder());
        evidence.put("bucketKey", ledger == null ? null : ledger.getBucketKey());
        evidence.put("availableQuota", availableQty);
        evidence.put("toolAllowedQty", toolAllowedQty);
        evidence.put("toolLimitedQty", toolLimitedQty);
        evidence.put("clampedQty", clampedQty);
        evidence.put("clampedDiffQty", toolLimitedQty.subtract(clampedQty).max(BigDecimal.ZERO));
        ExtrusionAssignTraceSupport.traceOf(context, task, traceSupplier)
                .addRuleHit("FORMING_QUOTA_CAP", "PASS", evidence);
    }

    private String appendQuotaClampFormulaDesc(String currentDesc,
                                               BigDecimal availableQty,
                                               BigDecimal toolAllowedQty,
                                               BigDecimal clampedQty) {
        String addition = "工装补整卷后超出当日成型余量额度，实际承接量按 min(额度"
                + this.displayQty(availableQty) + "米,工装允许量"
                + this.displayQty(toolAllowedQty) + "米)="
                + this.displayQty(clampedQty) + "米收紧";
        return StrUtil.isBlank(currentDesc) ? addition : currentDesc + "；" + addition;
    }

    private String displayQty(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    /**
     * 按成型余量额度截断，并在非零截断时按生效的收尾最小计划量保底（不超过原请求量）。
     *
     * @param task               当前任务
     * @param requestedQty       截断前请求量
     * @param tailQuotaAvailable 可用成型余量额度
     * @return 截断并保底后的计划量
     */
    private BigDecimal capByTailQuotaWithMinFloor(
            ScheduleTaskDraftModel task,
            BigDecimal requestedQty,
            BigDecimal tailQuotaAvailable) {
        BigDecimal safeRequestedQty = this.nvl(requestedQty);
        BigDecimal cappedQty = this.constraintCalculator.capByTailQuota(safeRequestedQty, tailQuotaAvailable);
        BigDecimal tailMinPlanQty = this.constraintCalculator.resolveEffectiveTailMinPlanQty(
                task == null ? null : task.getTailMinPlanQty());
        if (tailQuotaAvailable != null && cappedQty.compareTo(safeRequestedQty) < 0
                && cappedQty.signum() > 0 && tailMinPlanQty.signum() > 0
                && cappedQty.compareTo(tailMinPlanQty) < 0) {
            return tailMinPlanQty.min(safeRequestedQty);
        }
        return cappedQty;
    }

    private <R extends ScheduleRuleTrace> void appendTailQuotaCapEvidence(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal availableQty,
            BigDecimal beforeCapQty,
            BigDecimal afterCapQty,
            ScheduleTailQuotaLedger ledger,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("phase", "MACHINE_FINALIZE");
        evidence.put("shiftOrder", task.getShiftOrder());
        evidence.put("bucketKey", ledger == null ? null : ledger.getBucketKey());
        evidence.put("totalQuota", ledger == null ? null : ledger.getTotalQuota());
        evidence.put("assignedBefore", ledger == null ? null : ledger.assigned());
        evidence.put("availableQuota", availableQty);
        evidence.put("beforeCapQty", beforeCapQty);
        evidence.put("afterCapQty", afterCapQty);
        evidence.put("cappedDiffQty", beforeCapQty.subtract(afterCapQty).max(BigDecimal.ZERO));
        ExtrusionAssignTraceSupport.traceOf(context, task, traceSupplier)
                .addRuleHit("FORMING_QUOTA_CAP", "PASS", evidence);
    }

    private void recordTailQuotaToolOverdrawn(ScheduleTaskDraftModel task,
                                              BigDecimal assignedQty,
                                              BigDecimal allowedByToolQty,
                                              MachineAssignmentEngine<?, ?, ?> engine) {
        if (task == null) {
            return;
        }
        BigDecimal overdrawnQty = this.nvl(assignedQty).subtract(this.nvl(allowedByToolQty)).max(BigDecimal.ZERO);
        task.setTailQuotaToolOverdrawnQty(overdrawnQty);
        if (overdrawnQty.compareTo(BigDecimal.ZERO) > 0) {
            task.setCalcFormulaDesc(engine.appendFormulaDesc(task.getCalcFormulaDesc(), "成型余量封顶超出工装上限"));
        }
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> BigDecimal resolveStartupPlanQtyLimit(
            C context,
            T task,
            PlanFinalizeOperations<C, T, ?> host) {
        BigDecimal threshold = this.resolveStartupThreshold(context, host.getStartupThresholdParamCode());
        if (threshold == null || task == null || !host.isStartupShift(context, task)) {
            return null;
        }
        if (this.nvl(task.getCurrentShiftDemandQty()).compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        return this.nvl(task.getCurrentShiftDemandQty()).multiply(threshold)
                .subtract(this.nvl(task.getRollingStockQty())).max(BigDecimal.ZERO);
    }

    private void clearTailLossCandidateEvidence(ScheduleTaskDraftModel task) {
        task.setTailPlanLossAddQty(null);
        task.setTailPlanCandidateQty(null);
        task.setTailLimitQty(null);
        task.setTailLimitLossAddQty(null);
        task.setTailLimitCandidateQty(null);
        task.setTailSelectedPreLossPlanQty(null);
        task.setTailLimitSource(null);
    }

    private String resolveLossMatchLevel(ScheduleTaskDraftModel task,
                                         ScheduleContextModel<?, ?, ?, ?, ?> context,
                                         ScheduleLossRuleMatchResult matchResult,
                                         String fallbackLossParamCode) {
        if (matchResult != null) {
            return matchResult.getMatchLevel();
        }
        if (task.getLossRate() != null) {
            return "LEGACY_TASK";
        }
        return this.hasConfiguredLossRate(context, fallbackLossParamCode) ? "PARAM_DEFAULT" : "NONE";
    }

    private String buildLossMatchSource(ScheduleTaskDraftModel task,
                                        ScheduleMachineCandidateModel selectedCandidate,
                                        ScheduleLossRuleMatchResult matchResult,
                                        String lossMatchLevel,
                                        String productFieldName) {
        String machineCode = selectedCandidate == null ? task.getMachineCode() : selectedCandidate.getMachineCode();
        String capitalizedField = productFieldName.substring(0, 1).toUpperCase() + productFieldName.substring(1);
        if (matchResult == null || matchResult.getMatchedRule() == null) {
            return "machineCode=" + machineCode + "," + productFieldName + "=" + task.getProcessCode()
                    + ",lossMatchLevel=" + lossMatchLevel;
        }
        ScheduleLossRuleModel matchedRule = matchResult.getMatchedRule();
        return "machineCode=" + machineCode + "," + productFieldName + "=" + task.getProcessCode()
                + ",ruleMachineCode=" + matchedRule.getMachineCode()
                + ",rule" + capitalizedField + "=" + matchedRule.getProcessCode()
                + ",priority=" + matchedRule.getPriority();
    }

    private String buildFinalPlanCalcFormulaDesc(String currentFormulaDesc,
                                                 boolean tailTask,
                                                 MachineAssignmentEngine<?, ?, ?> engine) {
        if (tailTask) {
            return engine.appendFormulaDesc(currentFormulaDesc, "机台确认后双候选含损耗结算");
        }
        return engine.appendFormulaDesc(currentFormulaDesc, "机台确认后含损耗并按规则重算");
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 计划量终算领域回调契约。
     *
     * @param <C> 上下文类型
     * @param <T> 任务类型
     * @param <M> 候选机台类型
     */
    public interface PlanFinalizeOperations<C, T, M> {
        int getCalcScale();

        String getFallbackLossParamCode();

        String getStartupThresholdParamCode();

        String getVehicleRateParamCode();

        String getProductLabel();

        String getLossProductFieldName();

        String getTwoPhaseI18nPrefix();

        boolean supportsDemandOnlyPolicy();

        boolean useTaskOverloadInTwoPhase();

        boolean isStartupShift(C context, T task);

        BigDecimal resolveProductLength(T task);

        BigDecimal resolveCurlLength(T task);

        BigDecimal resolveTailLimitQty(T task);

        String resolveTailLimitSource(T task);

        ScheduleLossRuleMatchResult resolveLossRule(T task, M selectedCandidate, C context);

        ScheduleTailQuotaLedger resolveTailQuotaLedger(T task, C context);

        void markQuotaExhaustedUnplanned(T task);

        default void beforeFinalizeSelectedTaskPlan(T task, M selectedCandidate, C context) {
        }

        default void appendTwoPhaseLog(C evidenceContext, T task, String event) {
        }
    }
}
