package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.engine.schedule.ScheduleProcessLogSection;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import com.zlt.aps.common.engine.schedule.constraint.AbstractToolLedgerCalculator;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleConstraintCalculator;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleToolLedgerResult;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleToolLedgerSnapshot;
import com.zlt.aps.common.engine.schedule.engine.MachineAssignmentEngine;
import com.zlt.aps.common.engine.schedule.engine.MachineAssignmentPolicy;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleDemandOnlyQuantityPolicy;
import com.zlt.aps.common.engine.schedule.engine.ScheduleParamValueModel;
import com.zlt.aps.common.engine.schedule.engine.SchedulePostTailCloseOutEvaluator;
import com.zlt.aps.common.engine.schedule.engine.ScheduleProcessLogFormatter;
import com.zlt.aps.common.engine.schedule.engine.ScheduleRuleTrace;
import com.zlt.aps.common.engine.schedule.engine.ScheduleSettlementMode;
import com.zlt.aps.common.engine.schedule.engine.ScheduleShiftToolDemand;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTwoPhaseQuantityCalculator;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTwoPhaseSourceWindows;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧工装账本与班次库存关账公共协作器。
 *
 * <p>统一承载班次工装需求快照、班前释放与证据、当前班次工装限制、已排/未排/增量工装状态结算
 * 以及库存关账，通过参数化的标签与国际化前缀保留 TM/TC 各自的日志和边界口径。</p>
 */
public final class ExtrusionToolAndInventoryLedgerHelper {

    private final AbstractToolLedgerCalculator<ScheduleTaskDraftModel> toolLedgerCalculator =
            new AbstractToolLedgerCalculator<>();
    private final ScheduleConstraintCalculator constraintCalculator = new ScheduleConstraintCalculator();
    private final ScheduleProcessLogFormatter processLogFormatter = new ScheduleProcessLogFormatter();

    /**
     * 按任务最初归属班次和产品汇总各班次成型消耗，避免在逐班顺延和合并过程中丢失原有释放节奏。
     *
     * @param context            排程上下文
     * @param maxShiftOrder      最大排程班次
     * @param curlLengthResolver 卷曲长度解析器
     * @param <T>                任务类型
     * @return 按班次不可变索引的成型需求快照
     */
    public <T extends ScheduleTaskDraftModel> Map<Integer, List<ScheduleShiftToolDemand>> snapshotShiftToolDemand(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            int maxShiftOrder,
            Function<T, BigDecimal> curlLengthResolver) {
        if (context == null) {
            return Collections.emptyMap();
        }
        if (context.isTwoPhaseEnabled()) {
            List<T> sources = CollUtil.isNotEmpty(context.getSourceTaskDraftList())
                    ? context.getSourceTaskDraftList() : context.getTaskDraftList();
            return new ScheduleTwoPhaseSourceWindows().toolDemands(sources, context.getMaxShiftOrder(),
                    curlLengthResolver);
        }
        if (CollUtil.isEmpty(context.getTaskDraftList())) {
            return Collections.emptyMap();
        }
        Map<Integer, Map<String, ScheduleShiftToolDemand>> demandByShift = context.getTaskDraftList().stream()
                .map(task -> this.buildShiftToolDemand(task, maxShiftOrder, curlLengthResolver))
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(ScheduleShiftToolDemand::getShiftOrder,
                        LinkedHashMap::new,
                        Collectors.toMap(ScheduleShiftToolDemand::getProductCode,
                                demand -> demand,
                                this::mergeShiftToolDemand,
                                LinkedHashMap::new)));
        Map<Integer, List<ScheduleShiftToolDemand>> snapshot = demandByShift.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey,
                        entry -> Collections.unmodifiableList(new ArrayList<>(entry.getValue().values())),
                        (left, right) -> left,
                        LinkedHashMap::new));
        return Collections.unmodifiableMap(snapshot);
    }

    /**
     * 在当前班次计划量限制前释放当班成型消耗对应的工装，并记录班次级解释证据。
     *
     * @param context                     排程上下文
     * @param shiftOrder                  当前班次
     * @param availableToolQtyBeforeShift 当前班次开始前的可用工装数量
     * @param currentShiftDemandList      当前班次成型需求快照
     * @param vehicleRateParamCode        整车率参数编码
     * @param calcScale                   计算精度
     * @param maxShiftOrder               最大班次
     * @param productLabel                产品代码标签（如“胎面代码”/“胎侧代码”）
     * @param traceSupplier               轨迹工厂
     * @param <T>                         任务类型
     * @param <R>                         轨迹类型
     * @return 班次计划量限制前的可用工装数量
     */
    public <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> BigDecimal prepareShiftToolLedger(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            Integer shiftOrder,
            BigDecimal availableToolQtyBeforeShift,
            List<ScheduleShiftToolDemand> currentShiftDemandList,
            String vehicleRateParamCode,
            int calcScale,
            int maxShiftOrder,
            String productLabel,
            Supplier<R> traceSupplier) {
        if (availableToolQtyBeforeShift == null) {
            return null;
        }
        BigDecimal effectiveToolQtyLimit = this.resolveEffectiveToolQtyLimit(context, vehicleRateParamCode, calcScale);
        if (effectiveToolQtyLimit == null) {
            return availableToolQtyBeforeShift;
        }
        BigDecimal normalizedAvailableToolQty = availableToolQtyBeforeShift.max(BigDecimal.ZERO);
        if (CollUtil.isEmpty(currentShiftDemandList)) {
            return normalizedAvailableToolQty.min(effectiveToolQtyLimit).max(BigDecimal.ZERO)
                    .setScale(calcScale, RoundingMode.HALF_UP);
        }
        BigDecimal formingReleaseToolQty = currentShiftDemandList.stream()
                .filter(Objects::nonNull)
                .map(demand -> this.constraintCalculator.calculateToolUsedQty(
                        demand.getFormingDemandQty(), demand.getCurlRollLength()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal availableToolQtyBeforePlan = normalizedAvailableToolQty.add(formingReleaseToolQty)
                .min(effectiveToolQtyLimit).max(BigDecimal.ZERO)
                .setScale(calcScale, RoundingMode.HALF_UP);
        this.appendShiftToolPreReleaseLogs(context, shiftOrder, currentShiftDemandList,
                normalizedAvailableToolQty, effectiveToolQtyLimit, calcScale, productLabel);
        this.addShiftToolPreReleaseTrace(context, shiftOrder, currentShiftDemandList,
                normalizedAvailableToolQty, formingReleaseToolQty, availableToolQtyBeforePlan,
                effectiveToolQtyLimit, maxShiftOrder, traceSupplier);
        return availableToolQtyBeforePlan;
    }

    /**
     * 解析自动排程使用的有效工装上限，统一采用总工装数量乘整车率。
     *
     * @param context              排程上下文
     * @param vehicleRateParamCode 整车率参数编码
     * @param calcScale            计算精度
     * @return 有效工装上限；总工装未配置时返回 null
     */
    public BigDecimal resolveEffectiveToolQtyLimit(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                   String vehicleRateParamCode,
                                                   int calcScale) {
        BigDecimal totalToolQty = this.resolveTotalToolQty(context);
        if (totalToolQty == null || totalToolQty.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(vehicleRateParamCode);
        if (paramValue == null || StrUtil.isBlank(paramValue.getEffectiveValue())) {
            return null;
        }
        BigDecimal vehicleRate = new BigDecimal(paramValue.getEffectiveValue().trim());
        return totalToolQty.multiply(vehicleRate)
                .max(BigDecimal.ZERO)
                .setScale(calcScale, RoundingMode.HALF_UP);
    }

    /**
     * 解析当前可用的剩余工装数量，未启用工装约束时返回 null。
     *
     * @param context 排程上下文
     * @param task    当前任务
     * @return 当前可用工装数量
     */
    public BigDecimal resolveCurrentAvailableToolQty(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                     ScheduleTaskDraftModel task) {
        if (context != null && context.getCurrentAvailableToolQty() != null) {
            return context.getCurrentAvailableToolQty();
        }
        return task == null ? null : task.getAvailableToolQty();
    }

    /**
     * 对外暴露公共工装账本纯计算器，供额度二次收紧时复算工装允许量。
     *
     * @param task                   当前任务
     * @param requestedQty           请求计划量
     * @param currentAvailableToolQty 当前可用工装数量
     * @param effectiveToolQtyLimit  有效工装上限
     * @param <T>                    任务类型
     * @return 工装允许量结算结果
     */
    public <T extends ScheduleTaskDraftModel> ScheduleToolLedgerResult settleProductionBeforeRelease(
            T task,
            BigDecimal requestedQty,
            BigDecimal currentAvailableToolQty,
            BigDecimal effectiveToolQtyLimit) {
        return this.toolLedgerCalculator.settleProductionBeforeRelease(
                task, this.nvl(requestedQty), BigDecimal.ZERO, currentAvailableToolQty, effectiveToolQtyLimit);
    }

    /**
     * 按当前班次可用工装池限制计划量。
     *
     * @param task                      当前任务
     * @param context                   排程上下文
     * @param requestedQty              请求计划量
     * @param taskSource                日志来源描述
     * @param processLogTaskBusinessKey 过程日志归属任务业务键
     * @param logShiftOrder             过程日志归属班次
     * @param quotaBinding              是否已命中成型余量额度封顶
     * @param productLabel              产品代码标签
     * @param vehicleRateParamCode      整车率参数编码
     * @param calcScale                 计算精度
     * @param curlLengthResolver        卷曲长度解析器
     * @param isTailTask                是否收尾任务判定
     * @param tailQuotaAvailable        成型余量剩余额度
     * @param overdrawnRecorder         额度突破工装超支记录回调
     * @param <T>                       任务类型
     * @return 工装限制与整数卷取整后的实际允许计划量
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal limitPlanQtyByCurrentTool(
            T task,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            BigDecimal requestedQty,
            String taskSource,
            String processLogTaskBusinessKey,
            Integer logShiftOrder,
            boolean quotaBinding,
            String productLabel,
            String vehicleRateParamCode,
            int calcScale,
            Function<T, BigDecimal> curlLengthResolver,
            Function<T, Boolean> isTailTask,
            BigDecimal tailQuotaAvailable,
            OverdrawnRecorder<T> overdrawnRecorder) {
        return this.limitPlanQtyByCurrentTool(task, context, context, requestedQty, taskSource,
                processLogTaskBusinessKey, logShiftOrder, quotaBinding, false, productLabel,
                vehicleRateParamCode, calcScale, curlLengthResolver, isTailTask,
                tailQuotaAvailable, overdrawnRecorder);
    }

    /**
     * 按当前班次可用工装池限制计划量（支持指定独立证据输出上下文与 35 米试制策略）。
     *
     * @param task                      当前任务
     * @param context                   读取资源状态的排程上下文
     * @param evidenceContext           写入过程日志的证据上下文
     * @param requestedQty              请求计划量
     * @param taskSource                日志来源描述
     * @param processLogTaskBusinessKey 过程日志归属任务业务键
     * @param logShiftOrder             过程日志归属班次
     * @param quotaBinding              是否已命中成型余量额度封顶
     * @param supportsDemandOnlyPolicy  是否支持 35 米试制需求直排策略
     * @param productLabel              产品代码标签
     * @param vehicleRateParamCode      整车率参数编码
     * @param calcScale                 计算精度
     * @param curlLengthResolver        卷曲长度解析器
     * @param isTailTask                是否收尾任务判定
     * @param tailQuotaAvailable        成型余量剩余额度
     * @param overdrawnRecorder         额度突破工装超支记录回调
     * @param <T>                       任务类型
     * @return 工装限制与整数卷取整后的实际允许计划量
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal limitPlanQtyByCurrentTool(
            T task,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            ScheduleContextModel<T, ?, ?, ?, ?> evidenceContext,
            BigDecimal requestedQty,
            String taskSource,
            String processLogTaskBusinessKey,
            Integer logShiftOrder,
            boolean quotaBinding,
            boolean supportsDemandOnlyPolicy,
            String productLabel,
            String vehicleRateParamCode,
            int calcScale,
            Function<T, BigDecimal> curlLengthResolver,
            Function<T, Boolean> isTailTask,
            BigDecimal tailQuotaAvailable,
            OverdrawnRecorder<T> overdrawnRecorder) {
        ScheduleContextModel<T, ?, ?, ?, ?> logContext = evidenceContext == null ? context : evidenceContext;
        BigDecimal normalizedRequestedQty = this.nvl(requestedQty).max(BigDecimal.ZERO);
        BigDecimal currentAvailableToolQty = this.resolveCurrentAvailableToolQty(context, task);
        Integer effectiveLogShiftOrder = logShiftOrder == null
                ? (task == null ? null : task.getShiftOrder()) : logShiftOrder;
        if (currentAvailableToolQty == null) {
            logContext.appendDeferredToolPrecheckProcessLog(processLogTaskBusinessKey, effectiveLogShiftOrder,
                    "工装生产前校验：来源={0}，" + productLabel + "={1}，请求量={2}米；总工装未配置或非正数，未启用工装约束，实际承接量={2}米。",
                    taskSource, task.getProcessCode(), normalizedRequestedQty);
            return normalizedRequestedQty;
        }
        BigDecimal curlLength = curlLengthResolver.apply(task);
        if (curlLength.compareTo(BigDecimal.ZERO) <= 0) {
            logContext.appendDeferredToolPrecheckProcessLog(processLogTaskBusinessKey, effectiveLogShiftOrder,
                    "工装生产前校验：来源={0}，" + productLabel + "={1}，请求量={2}米；规格卷曲长度及默认卷曲长度均无效，无法计算工装允许量，沿用请求量。",
                    taskSource, task.getProcessCode(), normalizedRequestedQty);
            return normalizedRequestedQty;
        }
        BigDecimal effectiveToolQtyLimit = this.resolveEffectiveToolQtyLimit(context, vehicleRateParamCode, calcScale);
        if (effectiveToolQtyLimit == null) {
            logContext.appendDeferredToolPrecheckProcessLog(processLogTaskBusinessKey, effectiveLogShiftOrder,
                    "工装生产前校验：来源={0}，" + productLabel + "={1}，请求量={2}米；有效工装上限未计算，沿用请求量。",
                    taskSource, task.getProcessCode(), normalizedRequestedQty);
            return normalizedRequestedQty;
        }
        ScheduleToolLedgerResult limitResult = this.toolLedgerCalculator.settleProductionBeforeRelease(
                task, normalizedRequestedQty, BigDecimal.ZERO, currentAvailableToolQty, effectiveToolQtyLimit);
        boolean tailTask = Boolean.TRUE.equals(isTailTask.apply(task));
        boolean tailQuotaCapped = quotaBinding || Boolean.TRUE.equals(task.getTailQuotaCappedFlag());
        boolean normalTwoPhase = context.isTwoPhaseEnabled() && !tailTask
                && task.getSettlementMode() != ScheduleSettlementMode.POST_LOSS_PRESET
                && task.getSettlementMode() != ScheduleSettlementMode.POST_LOSS_CARRY;
        BigDecimal actualAssignedQty;
        if (supportsDemandOnlyPolicy && ScheduleDemandOnlyQuantityPolicy.enabled(task)) {
            ScheduleTaskNode<T> existingNode = context.getTaskNode(processLogTaskBusinessKey);
            BigDecimal existingQty = existingNode == null ? BigDecimal.ZERO : this.nvl(existingNode.getPlanQty());
            actualAssignedQty = ScheduleDemandOnlyQuantityPolicy.allowed(task, normalizedRequestedQty.add(existingQty),
                    limitResult.getAllowedPlanQty().add(existingQty)).subtract(existingQty).max(BigDecimal.ZERO);
        } else if (normalTwoPhase) {
            if (tailQuotaCapped) {
                BigDecimal quotaCappedQty = this.constraintCalculator.capByTailQuota(
                        normalizedRequestedQty, tailQuotaAvailable);
                BigDecimal toolCeilingQty = limitResult.getAllowedPlanQty().setScale(0, RoundingMode.CEILING);
                actualAssignedQty = quotaCappedQty.min(toolCeilingQty).max(BigDecimal.ZERO);
                overdrawnRecorder.record(task, actualAssignedQty, limitResult.getAllowedPlanQty());
            } else {
                actualAssignedQty = new ScheduleTwoPhaseQuantityCalculator().calculateAllowedPlanQty(
                        normalizedRequestedQty, curlLength, limitResult.getAllowedPlanQty());
            }
        } else {
            actualAssignedQty = this.constraintCalculator.roundUpLimitedPlanQty(
                    normalizedRequestedQty, limitResult.getAllowedPlanQty(), curlLength, tailTask || tailQuotaCapped);
        }
        String assignmentDetail = normalTwoPhase
                ? "按当前数量规则实际承接量={8}米，与原允许量差额={9}米。"
                : "补整卷后实际承接量={8}米，补量={9}米。";
        logContext.appendDeferredToolPrecheckProcessLog(processLogTaskBusinessKey, effectiveLogShiftOrder,
                "工装生产前校验：来源={0}，" + productLabel + "={1}，校验前可用工装={2}套，请求量={3}米，有效卷曲长度={4}米/套，"
                        + "有效工装上限={7}套；允许量=min({3}米,max({2}套,0)×{4}米/套)={5}米；"
                        + "工装溢出量=max({3}米-{5}米,0)={6}米；" + assignmentDetail,
                taskSource, task.getProcessCode(), currentAvailableToolQty, normalizedRequestedQty, curlLength,
                limitResult.getAllowedPlanQty(), limitResult.getOverflowPlanQty(), effectiveToolQtyLimit,
                actualAssignedQty, actualAssignedQty.subtract(limitResult.getAllowedPlanQty()));
        return actualAssignedQty;
    }

    /**
     * 在任务实际落到班次机台后结算生产占用和剩余工装。
     *
     * @param task                 当前任务
     * @param context              排程上下文
     * @param taskSource           任务来源
     * @param totalToolParamCode   总工装参数编码
     * @param vehicleRateParamCode 整车率参数编码
     * @param productLabel         产品代码标签
     * @param calcScale            计算精度
     * @param curlLengthResolver   卷曲长度解析器
     * @param <T>                  任务类型
     */
    public <T extends ScheduleTaskDraftModel> void settleAssignedTaskToolState(
            T task,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String taskSource,
            String totalToolParamCode,
            String vehicleRateParamCode,
            String productLabel,
            int calcScale,
            Function<T, BigDecimal> curlLengthResolver) {
        BigDecimal currentAvailableToolQty = this.resolveCurrentAvailableToolQty(context, task);
        if (currentAvailableToolQty == null) {
            context.appendDeferredToolLedgerSettlementProcessLog(task.getBusinessKey(), task.getShiftOrder(),
                    this.processLogFormatter.buildToolSettlementSummary(task, context.getToolLedgerSnapshotMap(),
                            totalToolParamCode, productLabel, taskSource));
            return;
        }
        task.setAvailableToolQty(currentAvailableToolQty);
        BigDecimal curlLength = curlLengthResolver.apply(task);
        if (curlLength.compareTo(BigDecimal.ZERO) <= 0) {
            task.setToolUsedQty(BigDecimal.ZERO.setScale(calcScale, RoundingMode.HALF_UP));
            task.setRemainingToolQty(currentAvailableToolQty);
            task.setToolLedgerOrder(context.nextToolLedgerOrder());
            context.setCurrentAvailableToolQty(currentAvailableToolQty);
            this.recordToolLedgerSnapshot(context, task, currentAvailableToolQty, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, currentAvailableToolQty, vehicleRateParamCode, calcScale);
            context.appendDeferredToolLedgerSettlementProcessLog(task.getBusinessKey(), task.getShiftOrder(),
                    this.processLogFormatter.buildToolSettlementSummary(task, context.getToolLedgerSnapshotMap(),
                            totalToolParamCode, productLabel, taskSource));
            return;
        }
        BigDecimal effectiveToolQtyLimit = this.resolveEffectiveToolQtyLimit(context, vehicleRateParamCode, calcScale);
        ScheduleToolLedgerResult ledgerResult = this.toolLedgerCalculator.settleCommitted(
                task, task.getPlanQty(), BigDecimal.ZERO, currentAvailableToolQty, effectiveToolQtyLimit);
        BigDecimal productionOccupationQty = this.constraintCalculator.calculateToolUsedQty(task.getPlanQty(), curlLength);
        task.setToolUsedQty(productionOccupationQty.setScale(calcScale, RoundingMode.HALF_UP));
        task.setRemainingToolQty(ledgerResult.getRemainingToolQty());
        task.setToolLedgerOrder(context.nextToolLedgerOrder());
        task.setPlanStockQty(this.nvl(task.getRollingStockQty()).add(this.nvl(task.getPlanQty()))
                .subtract(this.nvl(task.getCurrentShiftDemandQty())).max(BigDecimal.ZERO));
        context.setCurrentAvailableToolQty(ledgerResult.getRemainingToolQty());
        this.recordToolLedgerSnapshot(context, task, ledgerResult.getAvailableToolQty(), productionOccupationQty,
                BigDecimal.ZERO, ledgerResult.getToolUsedQty(), ledgerResult.getRemainingToolQty(),
                vehicleRateParamCode, calcScale);
        context.appendDeferredToolLedgerSettlementProcessLog(task.getBusinessKey(), task.getShiftOrder(),
                this.processLogFormatter.buildToolSettlementSummary(task, context.getToolLedgerSnapshotMap(),
                        totalToolParamCode, productLabel, taskSource));
    }

    /**
     * 结算未排任务的生产工装状态；班前成型释放不在此处重复执行。
     *
     * @param task                 未排任务
     * @param context              排程上下文
     * @param vehicleRateParamCode 整车率参数编码
     * @param calcScale            计算精度
     * @param <T>                  任务类型
     */
    public <T extends ScheduleTaskDraftModel> void settleUnplannedTaskToolState(
            T task,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String vehicleRateParamCode,
            int calcScale) {
        BigDecimal currentAvailableToolQty = this.resolveCurrentAvailableToolQty(context, task);
        if (currentAvailableToolQty == null) {
            task.setToolLedgerOrder(context.nextToolLedgerOrder());
            return;
        }
        task.setAvailableToolQty(currentAvailableToolQty);
        task.setToolUsedQty(BigDecimal.ZERO.setScale(calcScale, RoundingMode.HALF_UP));
        task.setRemainingToolQty(currentAvailableToolQty);
        task.setToolLedgerOrder(context.nextToolLedgerOrder());
        context.setCurrentAvailableToolQty(currentAvailableToolQty);
        this.recordToolLedgerSnapshot(context, task, currentAvailableToolQty, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, currentAvailableToolQty, vehicleRateParamCode, calcScale);
    }

    /**
     * 按真实业务动作结算一次已承接增量，工装公式不随日志动作改变。
     *
     * @param mergeTarget          实际承接任务
     * @param carryoverQty         本次增加的米数
     * @param context              排程上下文
     * @param actionCode           稳定工装动作编码
     * @param i18nActionPrefix     动作国际化前缀
     * @param totalToolParamCode   总工装参数编码
     * @param vehicleRateParamCode 整车率参数编码
     * @param productLabel         产品代码标签
     * @param calcScale            计算精度
     * @param curlLengthResolver   卷曲长度解析器
     * @param <T>                  任务类型
     */
    public <T extends ScheduleTaskDraftModel> void applyCommittedToolState(
            T mergeTarget,
            BigDecimal carryoverQty,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String actionCode,
            String i18nActionPrefix,
            String totalToolParamCode,
            String vehicleRateParamCode,
            String productLabel,
            int calcScale,
            Function<T, BigDecimal> curlLengthResolver) {
        String actionName = I18nUtil.getMessage(i18nActionPrefix + actionCode);
        BigDecimal currentAvailableToolQty = this.resolveCurrentAvailableToolQty(context, mergeTarget);
        if (currentAvailableToolQty == null) {
            return;
        }
        BigDecimal curlLength = curlLengthResolver.apply(mergeTarget);
        if (curlLength.compareTo(BigDecimal.ZERO) <= 0) {
            mergeTarget.setRemainingToolQty(currentAvailableToolQty);
            mergeTarget.setToolLedgerOrder(context.nextToolLedgerOrder());
            context.setCurrentAvailableToolQty(currentAvailableToolQty);
            this.recordToolLedgerSnapshot(context, mergeTarget, currentAvailableToolQty,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, currentAvailableToolQty,
                    vehicleRateParamCode, calcScale);
            context.appendDeferredToolLedgerSettlementProcessLog(mergeTarget.getBusinessKey(), mergeTarget.getShiftOrder(),
                    this.processLogFormatter.buildToolSettlementSummary(mergeTarget,
                            context.getToolLedgerSnapshotMap(), totalToolParamCode, productLabel, actionName));
            return;
        }
        ScheduleToolLedgerResult ledgerResult = this.toolLedgerCalculator.settleCommitted(
                mergeTarget, carryoverQty, BigDecimal.ZERO, currentAvailableToolQty,
                this.resolveEffectiveToolQtyLimit(context, vehicleRateParamCode, calcScale));
        mergeTarget.setAvailableToolQty(currentAvailableToolQty);
        mergeTarget.setToolUsedQty(this.nvl(mergeTarget.getToolUsedQty()).add(ledgerResult.getToolUsedQty()));
        mergeTarget.setRemainingToolQty(ledgerResult.getRemainingToolQty());
        mergeTarget.setToolLedgerOrder(context.nextToolLedgerOrder());
        mergeTarget.setPlanStockQty(this.nvl(mergeTarget.getPlanStockQty()).add(this.nvl(carryoverQty)));
        context.setCurrentAvailableToolQty(ledgerResult.getRemainingToolQty());
        this.recordToolLedgerSnapshot(context, mergeTarget, ledgerResult.getAvailableToolQty(),
                ledgerResult.getToolUsedQty(), BigDecimal.ZERO, ledgerResult.getToolUsedQty(),
                ledgerResult.getRemainingToolQty(), vehicleRateParamCode, calcScale);
        context.appendDeferredToolLedgerSettlementProcessLog(mergeTarget.getBusinessKey(), mergeTarget.getShiftOrder(),
                this.processLogFormatter.buildToolSettlementSummary(mergeTarget,
                        context.getToolLedgerSnapshotMap(), totalToolParamCode, productLabel, actionName));
    }

    /**
     * 使用本班实际已排量关账并生成可用库存与短缺台账。
     *
     * @param context         排程上下文
     * @param shiftOrder      当前班次
     * @param shiftTaskList   当前班原始生产任务
     * @param runtimeStockMap 实际库存运行态
     * @param engine          公共机台分配引擎
     * @param policy          分配策略
     * @param shiftCloseI18n  两阶段关账日志国际化键
     * @param <C>             上下文类型
     * @param <T>             任务类型
     * @param <P>             策略类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel, P> void closeShiftInventory(
            C context,
            Integer shiftOrder,
            List<T> shiftTaskList,
            Map<String, BigDecimal> runtimeStockMap,
            MachineAssignmentEngine<C, T, P> engine,
            MachineAssignmentPolicy<C, T, P> policy,
            String shiftCloseI18n) {
        Map<String, BigDecimal> openingStock = context.isTwoPhaseEnabled()
                ? new LinkedHashMap<>(runtimeStockMap) : Collections.emptyMap();
        engine.closeShiftInventory(context, shiftOrder, shiftTaskList, runtimeStockMap, policy);
        if (context.isTwoPhaseEnabled()) {
            Set<String> products = new LinkedHashSet<>(context.getTwoPhaseConsumptionMap()
                    .getOrDefault(shiftOrder, Collections.emptyMap()).keySet());
            shiftTaskList.forEach(task -> products.add(task.getProcessCode()));
            products.forEach(product -> {
                BigDecimal consumed = context.getTwoPhaseConsumptionMap()
                        .getOrDefault(shiftOrder, Collections.emptyMap()).getOrDefault(product, BigDecimal.ZERO);
                BigDecimal assigned = context.getTaskChainGroup().values().stream()
                        .flatMap(chain -> chain.toList().stream())
                        .filter(node -> Objects.equals(shiftOrder, node.getShiftOrder()))
                        .filter(node -> node.getTask() != null && Objects.equals(product, node.getTask().getProcessCode()))
                        .map(ScheduleTaskNode::getPlanQty)
                        .map(this::nvl)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                Map<String, Object> evidence = new LinkedHashMap<>();
                evidence.put("event", "SHIFT_CLOSE");
                evidence.put("shiftOrder", shiftOrder);
                evidence.put("productCode", product);
                evidence.put("emptyTaskShift", shiftTaskList.isEmpty());
                evidence.put("opening", openingStock.getOrDefault(product, BigDecimal.ZERO));
                evidence.put("assigned", assigned);
                evidence.put("consumed", consumed);
                evidence.put("closing", runtimeStockMap.getOrDefault(product, BigDecimal.ZERO));
                evidence.put("shortage", context.getProductShiftShortageMap().get(product + "|" + shiftOrder));
                context.getTwoPhaseShiftCloseEvidence().add(evidence);
                context.appendDeferredShiftProcessLog(shiftOrder, "{0}", MessageFormat.format(
                        I18nUtil.getMessage(shiftCloseI18n), product,
                        evidence.get("opening"), assigned, consumed, evidence.get("closing"), evidence.get("shortage")));
            });
        }
        SchedulePostTailCloseOutEvaluator.confirmAfterInventoryClose(context.getTaskDraftList(),
                context.getProductShiftShortageMap(), runtimeStockMap,
                context.getPostTailCloseOutStateMap(), shiftOrder);
    }

    /**
     * 按成型需求快照顺序输出班次工装班前释放日志。
     */
    private void appendShiftToolPreReleaseLogs(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                               Integer shiftOrder,
                                               List<ScheduleShiftToolDemand> currentShiftDemandList,
                                               BigDecimal availableToolQtyBeforeShift,
                                               BigDecimal effectiveToolQtyLimit,
                                               int calcScale,
                                               String productLabel) {
        BigDecimal currentAvailableToolQty = availableToolQtyBeforeShift;
        for (ScheduleShiftToolDemand demand : currentShiftDemandList) {
            if (demand == null) {
                continue;
            }
            BigDecimal releaseToolQty = this.constraintCalculator.calculateToolUsedQty(
                    demand.getFormingDemandQty(), demand.getCurlRollLength());
            BigDecimal availableToolQtyAfterRelease = currentAvailableToolQty.add(releaseToolQty)
                    .min(effectiveToolQtyLimit).max(BigDecimal.ZERO)
                    .setScale(calcScale, RoundingMode.HALF_UP);
            context.appendShiftProcessLog(shiftOrder, ScheduleProcessLogSection.SHIFT_TOOL_PRE_RELEASE,
                    productLabel + "={0}，成型代码={1}，可用工装=min(可用工装数量 {2}套 + 释放{3}套, "
                            + "有效工装上限 {4}套)={5}套",
                    StrUtil.blankToDefault(demand.getProductCode(), "未提供"),
                    StrUtil.blankToDefault(demand.getFormingCode(), "未提供"),
                    this.displayToolQuantity(currentAvailableToolQty), this.displayToolQuantity(releaseToolQty),
                    this.displayToolQuantity(effectiveToolQtyLimit),
                    this.displayToolQuantity(availableToolQtyAfterRelease));
            context.appendShiftProcessLog(shiftOrder, ScheduleProcessLogSection.SHIFT_TOOL_PRE_RELEASE,
                    productLabel + "={0}，成型代码={1}，释放工装=成型需求量({2}) ÷ 有效卷曲长度 {3}米/套={4}套",
                    StrUtil.blankToDefault(demand.getProductCode(), "未提供"),
                    StrUtil.blankToDefault(demand.getFormingCode(), "未提供"),
                    this.buildFormingDemandExpression(demand), this.displayToolQuantity(demand.getCurlRollLength()),
                    this.displayToolQuantity(releaseToolQty));
            currentAvailableToolQty = availableToolQtyAfterRelease;
        }
    }

    /**
     * 保存班次计划量计算前的工装释放解释证据。
     */
    private <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void addShiftToolPreReleaseTrace(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            Integer shiftOrder,
            List<ScheduleShiftToolDemand> currentShiftDemandList,
            BigDecimal availableToolQtyBeforeShift,
            BigDecimal formingReleaseToolQty,
            BigDecimal availableToolQtyBeforePlan,
            BigDecimal effectiveToolQtyLimit,
            int maxShiftOrder,
            Supplier<R> traceSupplier) {
        T traceTask = context.getTaskDraftList().stream()
                .filter(Objects::nonNull)
                .filter(task -> !Boolean.TRUE.equals(task.getSourceExplainTask()))
                .filter(task -> Objects.equals(
                        this.normalizeToolDemandShiftOrder(task.getShiftOrder(), maxShiftOrder), shiftOrder))
                .findFirst().orElse(null);
        if (traceTask == null) {
            return;
        }
        List<Map<String, Object>> releaseDetails = currentShiftDemandList.stream()
                .filter(Objects::nonNull)
                .map(demand -> {
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("productCode", demand.getProductCode());
                    detail.put("formingCode", demand.getFormingCode());
                    detail.put("formingDemandQty", demand.getFormingDemandQty());
                    detail.put("formingDemandQtyDetails", demand.getFormingDemandQtyDetails());
                    detail.put("curlRollLength", demand.getCurlRollLength());
                    detail.put("curlRollLengthConflict", demand.isCurlRollLengthConflict());
                    detail.put("formingReleaseQty", this.constraintCalculator.calculateToolUsedQty(
                            demand.getFormingDemandQty(), demand.getCurlRollLength()));
                    return detail;
                }).collect(Collectors.toList());
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("stage", "SHIFT_BEFORE_PLAN");
        evidence.put("shiftOrder", shiftOrder);
        evidence.put("availableToolQtyBeforeShift", availableToolQtyBeforeShift);
        evidence.put("formingReleaseQtyBeforePlan", formingReleaseToolQty);
        evidence.put("availableToolQtyBeforePlan", availableToolQtyBeforePlan);
        evidence.put("effectiveToolQtyLimit", effectiveToolQtyLimit);
        evidence.put("releaseDetails", releaseDetails);
        ExtrusionAssignTraceSupport.traceOf(context, traceTask, traceSupplier)
                .addRuleHit("TOOL_SHIFT_PRE_RELEASE", "PASS", evidence);
    }

    /**
     * 构造成型需求明细与汇总值组成的可读公式。
     */
    private String buildFormingDemandExpression(ScheduleShiftToolDemand demand) {
        List<BigDecimal> demandDetails = demand.getFormingDemandQtyDetails();
        if (CollUtil.isEmpty(demandDetails)) {
            return this.displayToolQuantity(demand.getFormingDemandQty()) + "米="
                    + this.displayToolQuantity(demand.getFormingDemandQty()) + "米";
        }
        String detailExpression = demandDetails.stream()
                .map(this::displayToolQuantity)
                .collect(Collectors.joining("米+"));
        return detailExpression + "米=" + this.displayToolQuantity(demand.getFormingDemandQty()) + "米";
    }

    /**
     * 构造单个任务的班次级成型需求快照。
     */
    private <T extends ScheduleTaskDraftModel> ScheduleShiftToolDemand buildShiftToolDemand(
            T task,
            int maxShiftOrder,
            Function<T, BigDecimal> curlLengthResolver) {
        if (task == null || Boolean.TRUE.equals(task.getSourceExplainTask())
                || StrUtil.isBlank(task.getProcessCode())) {
            return null;
        }
        BigDecimal formingDemandQty = this.nvl(task.getCurrentShiftDemandQty());
        BigDecimal curlRollLength = curlLengthResolver.apply(task);
        if (formingDemandQty.compareTo(BigDecimal.ZERO) <= 0
                || curlRollLength.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        return new ScheduleShiftToolDemand(this.normalizeToolDemandShiftOrder(task.getShiftOrder(), maxShiftOrder),
                task.getProcessCode().trim(), task.getEmbryoCode(), formingDemandQty, curlRollLength);
    }

    /**
     * 按产品汇总多个任务的成型需求。
     */
    private ScheduleShiftToolDemand mergeShiftToolDemand(ScheduleShiftToolDemand first,
                                                          ScheduleShiftToolDemand second) {
        List<BigDecimal> demandDetails = new ArrayList<>(first.getFormingDemandQtyDetails());
        demandDetails.addAll(second.getFormingDemandQtyDetails());
        if (demandDetails.isEmpty()) {
            demandDetails.add(first.getFormingDemandQty());
            demandDetails.add(second.getFormingDemandQty());
        }
        return new ScheduleShiftToolDemand(first.getShiftOrder(), first.getProductCode(),
                this.mergeFormingCodes(first.getFormingCode(), second.getFormingCode()),
                first.getFormingDemandQty().add(second.getFormingDemandQty()), first.getCurlRollLength(),
                demandDetails,
                first.isCurlRollLengthConflict()
                        || this.isCurlRollLengthConflict(first.getCurlRollLength(), second.getCurlRollLength()));
    }

    private String mergeFormingCodes(String first, String second) {
        if (StrUtil.isBlank(first)) {
            return second;
        }
        if (StrUtil.isBlank(second) || Objects.equals(first.trim(), second.trim())) {
            return first;
        }
        Set<String> codes = new LinkedHashSet<>();
        for (String code : first.split(",")) {
            if (StrUtil.isNotBlank(code)) {
                codes.add(code.trim());
            }
        }
        for (String code : second.split(",")) {
            if (StrUtil.isNotBlank(code)) {
                codes.add(code.trim());
            }
        }
        return String.join(",", codes);
    }

    private boolean isCurlRollLengthConflict(BigDecimal first, BigDecimal second) {
        return first != null && second != null && first.compareTo(second) != 0;
    }

    private Integer normalizeToolDemandShiftOrder(Integer shiftOrder, int maxShiftOrder) {
        if (shiftOrder == null || shiftOrder < 1) {
            return 1;
        }
        return Math.min(shiftOrder, maxShiftOrder);
    }

    private BigDecimal resolveTotalToolQty(ScheduleContextModel<?, ?, ?, ?, ?> context) {
        return context.getTaskDraftList().stream()
                .filter(Objects::nonNull)
                .map(ScheduleTaskDraftModel::getTotalToolQty)
                .filter(Objects::nonNull)
                .filter(quantity -> quantity.compareTo(BigDecimal.ZERO) > 0)
                .findFirst()
                .orElse(null);
    }

    private String displayToolQuantity(BigDecimal quantity) {
        return quantity == null ? "未计算" : quantity.stripTrailingZeros().toPlainString();
    }

    /**
     * 保存任务本次工装结算快照，供过程日志按实际分配结果展示。
     */
    private void recordToolLedgerSnapshot(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                          ScheduleTaskDraftModel task,
                                          BigDecimal availableToolQty,
                                          BigDecimal productionOccupationQty,
                                          BigDecimal formingReleaseQty,
                                          BigDecimal toolUsedQty,
                                          BigDecimal remainingToolQty,
                                          String vehicleRateParamCode,
                                          int calcScale) {
        if (context == null || task == null || StrUtil.isBlank(task.getBusinessKey())) {
            return;
        }
        ScheduleToolLedgerSnapshot snapshot = new ScheduleToolLedgerSnapshot();
        snapshot.setAvailableToolQty(availableToolQty);
        snapshot.setProductionOccupationQty(productionOccupationQty);
        snapshot.setFormingReleaseQty(formingReleaseQty);
        snapshot.setToolUsedQty(toolUsedQty);
        snapshot.setRemainingToolQty(remainingToolQty);
        snapshot.setEffectiveToolQtyLimit(this.resolveEffectiveToolQtyLimit(context, vehicleRateParamCode, calcScale));
        context.getToolLedgerSnapshotMap().put(task.getBusinessKey(), snapshot);
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 额度突破工装超支记录回调。
     *
     * @param <T> 任务类型
     */
    @FunctionalInterface
    public interface OverdrawnRecorder<T> {
        void record(T task, BigDecimal assignedQty, BigDecimal toolAllowedQty);
    }
}
