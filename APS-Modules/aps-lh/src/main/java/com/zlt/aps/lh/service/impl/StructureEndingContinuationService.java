package com.zlt.aps.lh.service.impl;

import cn.hutool.core.bean.BeanUtil;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.enums.UnscheduledReasonEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.factory.ScheduleStrategyFactory;
import com.zlt.aps.lh.engine.strategy.impl.ContinuousProductionStrategy;
import com.zlt.aps.lh.engine.strategy.impl.NewSpecProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationState;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchShiftAuditEntry;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftFieldUtil;

import lombok.extern.slf4j.Slf4j;

import org.springframework.stereotype.Service;

import javax.annotation.Resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 结构切换后的续作增机及原机回补编排，原需求与资源仍由公共内核消费。
 *
 * @author Codex
 * @date 2026/10/29
 */
@Slf4j
@Service
public class StructureEndingContinuationService {
    /**
     * 指定历史关系及扩展承接原入口。
     */
    @Resource
    private PreviousAlternatePlanReuseService historicalReuseService;
    /**
     * 公共新增、跨日与单组合提交策略。
     */
    @Resource
    private NewSpecProductionStrategy newProductionStrategy;
    /**
     * 原机真实产能、增量扣账和结果同步能力。
     */
    @Resource
    private ContinuousProductionStrategy continuationStrategy;
    /**
     * 既有匹配、换模、首检和产能策略工厂。
     */
    @Resource
    private ScheduleStrategyFactory strategyFactory;
    /**
     * 唯一物料状态消费账本。
     */
    @Resource
    private TargetScheduleQtyResolver quantityResolver;
    /**
     * 统一未排需求归属及去重。
     */
    @Resource
    private UnscheduledResultCollector unscheduledCollector;

    /**
     * 在普通新增和落库之前确认结构收尾交接。失败物料一并退出专用流程，每次重算都减少候选。
     *
     * @param context 已完成需求归集、尚未分配续作资源的上下文
     * @param stages 从续作到结构收尾增机的正式阶段
     */
    public void runConfirmedStages(LhScheduleContext context, Runnable stages) {
        boolean possible = context.getStructureContinuationPreviousStructureMap().keySet().stream()
                .anyMatch(name -> StructureEndingContinuationPolicy.evaluateContinuationEnding(context, name)
                        .getEndingShift() != null);
        if (!possible) {
            stages.run();
            return;
        }
        long started = System.nanoTime();
        Runnable restore = this.captureStage(context);
        int attempts = 0;
        try {
            while (true) {
                attempts++;
                stages.run();
                if (context.isInterrupted()) {
                    // 中断原因和诊断保留给接口，阶段内的生产及资源占用仍须撤销。
                    String failedStep = context.getCurrentStep();
                    List<String> warnings = new ArrayList<>(context.getWarningMessageList());
                    restore.run();
                    context.setCurrentStep(failedStep);
                    context.setWarningMessageList(warnings);
                    return;
                }
                Set<String> failed = context.getStructureEndingContinuationStates().entrySet().stream()
                        .filter(entry -> !entry.getValue().isCompleted())
                        .map(Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
                if (failed.isEmpty()) {
                    if (!context.getUnfulfilledStructureEndingSkuKeys().isEmpty()) {
                        PriorityTraceLogHelper.appendProcessLog(context, "结构收尾增机未兑现，恢复普通续作",
                                String.format("批次=%s，物料状态=%s，阶段执行次数=%s", context.getBatchNo(),
                                        context.getUnfulfilledStructureEndingSkuKeys(), attempts));
                    }
                    return;
                }
                restore.run();
                if (!context.getUnfulfilledStructureEndingSkuKeys().addAll(failed)) {
                    throw new IllegalStateException("结构收尾增机回退重复接管同一物料状态");
                }
            }
        } catch (RuntimeException | Error failure) {
            restore.run();
            throw failure;
        } finally {
            log.info("结构收尾增机联合确认, 工厂={}, 批次={}, 阶段执行次数={}, 回退物料={}, 耗时毫秒={}",
                    context.getFactoryCode(), context.getBatchNo(), attempts, context.getUnfulfilledStructureEndingSkuKeys(),
                    (System.nanoTime() - started) / 1_000_000L);
            context.getUnfulfilledStructureEndingSkuKeys().clear();
        }
    }

    /**
     * 复用续作阶段数量与资源快照，补齐后续结构切换及新增候选准备写入的索引。
     *
     * @param context 续作初始化完成、正式竞争开始之前的上下文
     * @return 可重复执行的内存恢复动作
     */
    private Runnable captureStage(LhScheduleContext context) {
        SprayMouldTransferStageSnapshot production = new SprayMouldTransferStageSnapshot(context);
        Map<String, SkuScheduleDTO> allSources = new LinkedHashMap<>(context.getAllSkuScheduleDtoMap());
        Map<String, SkuScheduleDTO> trialSources = new LinkedHashMap<>(context.getPreviousAlternateTrialSkuMap());
        Map<String, String> trialFailures = new LinkedHashMap<>(context.getPreviousAlternateTrialFailureMap());
        Map<String, String> switchFailures = new LinkedHashMap<>(context.getStructureSwitchFailureReasonMap());
        Map<String, StructureSwitchShiftAuditEntry> switchAudit = new LinkedHashMap<>();
        context.getStructureSwitchShiftAuditMap().forEach((key, entry) ->
                switchAudit.put(key, BeanUtil.copyProperties(entry, StructureSwitchShiftAuditEntry.class)));
        Set<LhScheduleResult> originalRows = Collections.newSetFromMap(new IdentityHashMap<>());
        originalRows.addAll(context.getSpecialMaterialContinuationResultSnapshot());
        boolean prepared = context.isNewProductionSnapshotsPrepared();
        return () -> {
            production.restore(context);
            context.setAllSkuScheduleDtoMap(new LinkedHashMap<>(allSources));
            context.setPreviousAlternateTrialSkuMap(new LinkedHashMap<>(trialSources));
            context.setPreviousAlternateTrialFailureMap(new LinkedHashMap<>(trialFailures));
            context.setStructureSwitchFailureReasonMap(new LinkedHashMap<>(switchFailures));
            context.getStructureSwitchShiftAuditMap().clear();
            switchAudit.forEach((key, entry) -> context.getStructureSwitchShiftAuditMap().put(key,
                    BeanUtil.copyProperties(entry, StructureSwitchShiftAuditEntry.class)));
            context.getSpecialMaterialContinuationResultSnapshot().clear();
            context.getSpecialMaterialContinuationResultSnapshot().addAll(originalRows);
            context.setNewProductionSnapshotsPrepared(prepared);
        };
    }

    /**
     * 完成所有允许的新增尝试后，逐台复核并追加原机合法后缀。
     *
     * @param context 结构切换完成后的实时上下文
     */
    public void schedule(LhScheduleContext context) {
        if (context.getStructureEndingContinuationStates().values().stream()
                .allMatch(StructureEndingContinuationState::isCompleted)) {
            return;
        }
        boolean previousScope = context.isStructureEndingContinuationScheduling();
        context.setStructureEndingContinuationScheduling(true);
        try {
            // 历史和普通资格分别保留，但对所有SKU都先完成增机，再进入原机回补。
            historicalReuseService.reuse(context);
            newProductionStrategy.scheduleStructureEndingExpansion(context,
                    strategyFactory.getMachineMatchStrategy(), strategyFactory.getMouldChangeBalanceStrategy(),
                    strategyFactory.getFirstInspectionBalanceStrategy(), strategyFactory
                            .getCapacityCalculateStrategy());
            if (context.isInterrupted()) {
                return;
            }
            // 登记过的新增机还须在当前正式结果中保有正量；一次扫描覆盖所有物料和左右侧。
            Set<String> fulfilled = new LinkedHashSet<>();
            context.getScheduleResultList().forEach(result -> {
                String key = MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus());
                StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(key);
                String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode());
                if (state != null && !state.isCompleted() && state.getAddedPhysicalMachines().contains(physical)
                        && StructureEndingContinuationPolicy.ownsResult(context, result)
                        && ShiftFieldUtil.resolveScheduledQty(result) > 0) {
                    fulfilled.add(key);
                }
            });
            // 回补仍沿资格冻结顺序竞争共享资源。
            for (String key : new ArrayList<>(context.getStructureEndingContinuationStates().keySet())) {
                if (!fulfilled.contains(key)) {
                    continue;
                }
                boolean backfilled = this.backfillOriginalMachines(context, key);
                if (context.isInterrupted()) {
                    return;
                }
                StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(key);
                if (!backfilled) {
                    continuationStrategy.refreshStructureEndingContinuationFacts(context, key);
                }
                state.setCompleted(true);
                int remaining = quantityResolver.previewProductionRemainingQty(context, state.getSourceSku());
                if (remaining > 0) {
                    unscheduledCollector.addOrReplace(context, state.getSourceSku(), unscheduledCollector.buildResult(
                            context, state.getSourceSku(), remaining, UnscheduledReasonEnum.PARTIAL_UNSCHEDULED,
                            null, null));
                } else {
                    unscheduledCollector.remove(context, state.getSourceSku());
                }
                PriorityTraceLogHelper.appendProcessLog(context, "结构收尾续作三步收口",
                        String.format("工厂=%s，日期=%s，批次=%s，物料=%s，状态=%s，原机=%s，新增机=%s，"
                                        + "第一截止=%s，最终截止=%s，原机累计=%s，真实剩余=%s，规则=不预留原机，只追加合法后缀",
                                context.getFactoryCode(), context.getScheduleDate(), context.getBatchNo(),
                                state.getSourceSku().getMaterialCode(), state.getSourceSku().getProductStatus(),
                                state.getOriginalPhysicalMachines(), state.getAddedPhysicalMachines(),
                                state.getFirstDeadline(), state.getFinalDeadline(),
                                state.getOriginalCommittedQuantities(), remaining));
            }
        } finally {
            context.setStructureEndingContinuationScheduling(previousScope);
        }
    }

    /**
     * 实际增机后扫描原机，后缀统一分量并使用完整快照原子提交。
     *
     * @param context 当前资源及共享余额
     * @param key 冻结物料状态键
     * @return 已提交并刷新完整原机事实时为真
     */
    private boolean backfillOriginalMachines(LhScheduleContext context, String key) {
        StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(key);
        if (context.isInterrupted() || state.isCompleted()
                || quantityResolver.previewProductionRemainingQty(context, state.getSourceSku()) <= 0) {
            return false;
        }
        ScheduleSubstitutionAttemptSnapshot snapshot = ScheduleSubstitutionAttemptSnapshot.capture(
                context, state.getSourceSku());
        boolean committed = false;
        try {
            int quantity = continuationStrategy.appendStructureEndingOriginalMachines(context, key);
            if (!StructureEndingContinuationPolicy.withinDeadlines(context)) {
                throw new IllegalStateException("结构收尾原机回补越过已冻结生产截止");
            }
            committed = quantity > 0;
            return committed;
        } finally {
            if (!committed) {
                snapshot.restore(context);
            }
        }
    }
}
