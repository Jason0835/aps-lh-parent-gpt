package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.util.SandBlastChangeoverSupport;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.CleaningPlanRuntimeState;
import com.zlt.aps.lh.engine.strategy.support.MouldSelectionPolicy;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.SprayMouldCrossMachineTransfer;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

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

/**
 * 仅喷砂原模跨机转移协调器，将续作释放与历史指定接收放在同一个可回滚阶段。
 * 只使用批次已加载数据，原生产链负责全部硬约束、数量扣账和实际交替计划。
 *
 * @author APS
 * @date 2026/11/17
 */
@Slf4j
@Component
public class SprayMouldCrossMachineTransferService {
    /**
     * 有候选时执行有限的联合尝试，无候选直接沿原续作链。
     * 业务不兑现时恢复后淘汰失败组合；异常恢复后原样抛出，不能留下半完成状态。
     *
     * @param context 当前排程上下文
     * @param stage 从喷砂备用模具准备至历史指定承接的完整阶段
     */
    public void execute(LhScheduleContext context, Runnable stage) {
        if (!context.getCleaningPlanRuntimeState().getCrossMachineTransferSources().isEmpty()) {
            return;
        }
        long started = System.nanoTime();
        List<SprayMouldCrossMachineTransfer> candidates = this.discover(context);
        if (log.isInfoEnabled()) {
            log.info("仅喷砂跨机转移候选识别, 工厂: {}, 批次: {}, 候选: {}, 耗时毫秒: {}",
                    context.getFactoryCode(), context.getBatchNo(), candidates.size(),
                    (System.nanoTime() - started) / 1_000_000L);
        }
        Map<String, Long> typeBlockSources = this.findTypeBlockSandBlastSources(context);
        int typeBlockCandidateCount = typeBlockSources.size();
        if (candidates.isEmpty() && typeBlockSources.isEmpty()) {
            stage.run();
            return;
        }
        Set<String> rejected = new LinkedHashSet<>();
        SprayMouldTransferStageSnapshot snapshot = new SprayMouldTransferStageSnapshot(context);
        int attempts = 0;
        while (true) {
            List<SprayMouldCrossMachineTransfer> selected = this.reserve(context, candidates, rejected);
            context.getCleaningPlanRuntimeState().getTypeBlockSandBlastSourceIds().putAll(typeBlockSources);
            attempts++;
            List<SprayMouldCrossMachineTransfer> failed;
            Set<String> failedTypeBlocks;
            try {
                stage.run();
                failed = selected.stream().filter(transfer -> !this.isReceived(context, transfer)).collect(Collectors.toList());
                failedTypeBlocks = this.findUnfulfilledTypeBlocks(context);
            } catch (RuntimeException | Error failure) {
                snapshot.restore(context);
                throw failure;
            }
            if (failed.isEmpty() && failedTypeBlocks.isEmpty()) {
                context.getCleaningPlanRuntimeState().getTypeBlockSandBlastSourceIds().clear();
                context.getCleaningPlanRuntimeState().getRetainedTypeBlockSandBlasts().clear();
                // 正式占用已由结果和模具账本承担；解除候选预留，后续跨日续排仍可使用目标在机组。
                context.getCleaningPlanRuntimeState().getCrossMachineTransferMoulds().clear();
                if (log.isInfoEnabled()) {
                    selected.forEach(transfer -> log.info("仅喷砂原模跨机转移成功, 工厂: {}, 批次: {}, 来源: {}, 目标: {}, 模具: {}",
                            context.getFactoryCode(), context.getBatchNo(), transfer.getSources().keySet(),
                            transfer.getTargets().keySet(), transfer.getMouldCodes()));
                    selected.forEach(transfer -> log.info("仅喷砂原模跨机转移来源, 事件: {}, 物料: {}, 状态: {}, "
                                    + "匹配来源: {}, 清洗开始: {}, 清洗完成: {}, 首检尾段结束: {}",
                            transfer.getKey(), transfer.getSources().values().iterator().next().getSourceMaterialCode(),
                            transfer.getSources().values().iterator().next().getSourceProductStatus(),
                            transfer.isPreviousSpecified() ? "前日交替" : "月计划备注",
                            transfer.getSources().values().iterator().next().getCleanStartTime(),
                            new Date(transfer.getCleaningCompletedAt()), new Date(transfer.getReadyAt())));
                    log.info("仅喷砂跨机转移阶段完成, 工厂: {}, 批次: {}, 候选: {}, 尝试: {}, 回退组合: {}, "
                                    + "原机换活字块候选: {}, 原机回退: {}, 阶段耗时毫秒: {}",
                            context.getFactoryCode(), context.getBatchNo(), candidates.size(), attempts,
                            rejected.size(), typeBlockCandidateCount, typeBlockCandidateCount - typeBlockSources.size(), (System.nanoTime() - started) / 1_000_000L);
                }
                return;
            }
            if (!failedTypeBlocks.isEmpty()) {
                typeBlockSources.keySet().removeAll(failedTypeBlocks);
                log.info("原模喷砂指定换活字块未兑现，恢复原离机规则, 工厂={}, 批次={}, 机台={}, 尝试次数={}",
                        context.getFactoryCode(), context.getBatchNo(), failedTypeBlocks, attempts);
            }
            for (SprayMouldCrossMachineTransfer transfer : failed) {
                rejected.add(transfer.getKey());
                log.warn("仅喷砂原模跨机转移回退, 工厂: {}, 批次: {}, 来源: {}, 目标: {}, 模具: {}, 原因: 历史承接未形成完整正量接收结果",
                        context.getFactoryCode(), context.getBatchNo(), transfer.getSources().keySet(),
                        transfer.getTargets().keySet(), transfer.getMouldCodes());
            }
            snapshot.restore(context);
        }
    }

    /**
     * 按已冻结的异料原模动作查找同一运行侧的喷砂来源，排除历史离机清洗和不相交的计划。
     *
     * @param context 已冻结指定动作与原模组的批次
     * @return 运行侧对应的喷砂来源主键
     */
    private Map<String, Long> findTypeBlockSandBlastSources(LhScheduleContext context) {
        Map<String, Long> sources = new LinkedHashMap<>();
        for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
            if (machine == null || CollectionUtils.isEmpty(machine.getCleaningWindowList())
                    || event.getActualActionPlan() == null
                    || !MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(event.getActualActionPlan().getChangeMouldType())
                    || !Objects.equals(event.getMaterialCode(), event.getPlan().getBeforeMaterialCode())
                    || Objects.equals(event.getMaterialCode(), event.getPlan().getAfterMaterialCode())
                    || event.isOriginalMouldsTransferred() || event.getPlannedShiftEndTime() == null
                    || event.getPlannedShiftStartTime() == null) {
                continue;
            }
            Date start = event.getPlannedShiftStartTime();
            // 早中班内的实际开始可受额度而后移，此处只排除不可能相交的窗口，提交后按真实起点核验。
            Date end = LhScheduleTimeUtil.addHours(event.getPlannedShiftEndTime(),
                    LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context));
            machine.getCleaningWindowList().stream().filter(MachineCleaningOverlapUtil::isSandBlastCleaning)
                    .filter(window -> window.getHistoricalSourceChangePlanId() == null && !window.isOffMachineCleaning()
                            && window.getSourcePlanId() != null && window.getReadyTime() != null
                            && Objects.equals(event.getMaterialCode(), window.getSourceMaterialCode())
                            && window.getCleanStartTime() != null && window.getCleanEndTime() != null
                            && window.getReadyTime().after(window.getCleanEndTime())
                            && start.before(window.getCleanEndTime()) && end.after(window.getCleanStartTime()))
                    .min(Comparator.comparing(MachineCleaningWindowDTO::getCleanStartTime))
                    .ifPresent(window -> sources.put(event.getMachineCode(), window.getSourcePlanId()));
        }
        return sources;
    }

    /**
     * 核验保留在机的来源是否由同一历史动作正量接收，一次遍历已提交的历史结果。
     *
     * @param context 历史阶段结束后的排程上下文
     * @return 应回滚并按原规则离机的运行侧
     */
    private Set<String> findUnfulfilledTypeBlocks(LhScheduleContext context) {
        Map<String, MachineCleaningWindowDTO> retained = context.getCleaningPlanRuntimeState().getRetainedTypeBlockSandBlasts();
        if (retained.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> failed = new LinkedHashSet<>(retained.keySet());
        context.getPreviousAlternateResultPlanMap().forEach((result, plan) -> {
            String side = result.getLhMachineCode();
            if (!failed.contains(side)) {
                return;
            }
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(side);
            MachineCleaningWindowDTO window = retained.get(side);
            Date start = result.getMouldChangeStartTime();
            if (event != null && event.getPlan() == plan && "1".equals(result.getIsTypeBlock())
                    && result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0
                    && event.getOriginalMouldCodes().equals(LhMouldCodeUtil.splitMouldCode(result.getMouldCode()))
                    && start != null && start.before(window.getCleanEndTime())
                    && LhCleaningRepairOverlapPolicy.resolveSwitchEnd(context, result).after(window.getCleanStartTime())) {
                failed.remove(side);
                log.info("原模喷砂指定换活字块正量核验, 工厂={}, 批次={}, 计划={}, 机台={}, 后料={}, 停机计划={}, 数量={}",
                        context.getFactoryCode(), context.getBatchNo(), plan.getId(), side, result.getMaterialCode(),
                        window.getSourcePlanId(), result.getDailyPlanQty());
            }
        });
        return failed;
    }

    /**
     * 按物料状态索引历史目标，再按物理来源组成完整原模组。
     *
     * @param context 已完成历史释放事件准备的批次
     * @return 按前日指定优先、既有历史顺序稳定排序的候选
     */
    List<SprayMouldCrossMachineTransfer> discover(LhScheduleContext context) {
        Map<String, List<PreviousAlternatePlanReleaseEvent>> targetIndex = context
                .getPreviousAlternateReleaseEventMap().values().stream()
                .filter(event -> event.getPlan() != null)
                .collect(Collectors.groupingBy(event -> this.skuKey(event.getPlan().getAfterMaterialCode(),
                        event.getPlan().getProductStatus()), LinkedHashMap::new, Collectors.toList()));
        Map<String, SkuScheduleDTO> sourceSkus = context.getContinuousSkuList().stream()
                .filter(sku -> StringUtils.isNotBlank(sku.getContinuousMachineCode()))
                .collect(Collectors.toMap(SkuScheduleDTO::getContinuousMachineCode, sku -> sku,
                        (first, second) -> first, LinkedHashMap::new));
        Map<String, List<SkuScheduleDTO>> sourceGroups = sourceSkus.values().stream()
                .collect(Collectors.groupingBy(sku -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                        sku.getContinuousMachineCode()), LinkedHashMap::new, Collectors.toList()));
        List<SprayMouldCrossMachineTransfer> candidates = new ArrayList<>();
        ContinuationSandBlastDispositionService disposition = new ContinuationSandBlastDispositionService();
        for (List<SkuScheduleDTO> group : sourceGroups.values()) {
            SkuScheduleDTO sku = group.get(0);
            Map<String, MachineCleaningWindowDTO> sources = new LinkedHashMap<>();
            Set<String> moulds = new LinkedHashSet<>();
            int required = 0;
            for (SkuScheduleDTO side : group) {
                String machineCode = side.getContinuousMachineCode();
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
                MachineCleaningWindowDTO window = disposition.resolveWindow(context, machine);
                if (window == null || window.getReadyTime() == null
                        || !this.skuKey(sku.getMaterialCode(), sku.getProductStatus()).equals(
                                this.skuKey(side.getMaterialCode(), side.getProductStatus()))) {
                    break;
                }
                MachineCleaningWindowDTO source = CleaningPlanRuntimeState.copyWindow(window);
                source.setLhCode(machineCode);
                source.setSourceMaterialCode(sku.getMaterialCode());
                source.setSourceProductStatus(sku.getProductStatus());
                source.setContinuationMaterialCode(sku.getMaterialCode());
                source.setContinuationProductStatus(sku.getProductStatus());
                Set<String> installed = LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machineCode);
                source.setMouldCode(LhMouldCodeUtil.joinMouldCode(installed));
                sources.put(machineCode, source);
                moulds.addAll(installed);
                required += ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
            }
            if (sources.size() != group.size() || moulds.size() != required) {
                continue;
            }
            Map<String, List<PreviousAlternatePlanReleaseEvent>> targetGroups = targetIndex.getOrDefault(
                    this.skuKey(sku.getMaterialCode(), sku.getProductStatus()), Collections.emptyList()).stream()
                    .collect(Collectors.groupingBy(event -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                            event.getMachineCode()), LinkedHashMap::new, Collectors.toList()));
            for (List<PreviousAlternatePlanReleaseEvent> targets : targetGroups.values()) {
                SprayMouldCrossMachineTransfer transfer = this.match(context, sku, sources, moulds, targets);
                if (transfer != null) {
                    candidates.add(transfer);
                }
            }
        }
        candidates.sort(Comparator.comparing(SprayMouldCrossMachineTransfer::isPreviousSpecified).reversed());
        return candidates;
    }

    /**
     * 严格匹配同一物理目标的完整指定组，显式前日指定冲突不由月备注覆盖。
     *
     * @param context 当前资源快照
     * @param sku 来源物料状态及所属月计划
     * @param sources 来源运行侧窗口
     * @param moulds 完整在机原模
     * @param targets 同一物理目标的历史事件
     * @return 匹配候选；身份、模数或整套不一致时为空
     */
    private SprayMouldCrossMachineTransfer match(LhScheduleContext context, SkuScheduleDTO sku,
            Map<String, MachineCleaningWindowDTO> sources, Set<String> moulds,
            List<PreviousAlternatePlanReleaseEvent> targets) {
        String sourcePhysical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(sources.keySet().iterator().next());
        String targetPhysical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(targets.get(0).getMachineCode());
        if (sourcePhysical.equals(targetPhysical)) {
            return null;
        }
        Map<String, LhMouldChangePlan> plans = new LinkedHashMap<>();
        Map<String, Set<String>> assignments = new LinkedHashMap<>();
        Set<String> assigned = new LinkedHashSet<>();
        boolean previousSpecified = true;
        for (PreviousAlternatePlanReleaseEvent target : targets) {
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(target.getMachineCode());
            if (machine == null || "0".equals(machine.getStatus())) {
                return null;
            }
            LhMouldChangePlan plan = target.getPlan();
            Set<String> specified;
            try (MouldSelectionPolicy.Scope scope = MouldSelectionPolicy.sourceScope(context, plan)) {
                MouldSelectionPolicy.Preference preference = MouldSelectionPolicy.preference(context, sku, target.getMachineCode());
                // “模具在某机台”等说明文字不构成具体模具号指定。
                boolean previous = !preference.getPrevious().isEmpty();
                previousSpecified &= previous;
                specified = new LinkedHashSet<>(previous ? preference.getPrevious() : preference.getMonthly());
            }
            int required = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
            // 左右侧共用整套备注时按固定编码顺序分配；明确单侧指定仍精确核对。
            if (specified.equals(moulds) && targets.size() > 1) {
                specified = specified.stream().sorted().filter(code -> !assigned.contains(code))
                        .limit(required).collect(Collectors.toCollection(LinkedHashSet::new));
            }
            if (specified.size() != required || !moulds.containsAll(specified)
                    || !Collections.disjoint(assigned, specified)) {
                return null;
            }
            assigned.addAll(specified);
            plans.put(target.getMachineCode(), plan);
            assignments.put(target.getMachineCode(), specified);
        }
        if (!assigned.equals(moulds)) {
            return null;
        }
        return new SprayMouldCrossMachineTransfer(sourcePhysical + "->" + targetPhysical,
                sources, plans, moulds, assignments, previousSpecified);
    }

    /**
     * 按确定顺序预留不冲突的整组，失败组合不重复尝试。
     *
     * @param context 批次清洗运行态
     * @param candidates 已匹配候选
     * @param rejected 已失败组合
     * @return 本轮联合尝试的候选
     */
    private List<SprayMouldCrossMachineTransfer> reserve(LhScheduleContext context,
            List<SprayMouldCrossMachineTransfer> candidates, Set<String> rejected) {
        CleaningPlanRuntimeState state = context.getCleaningPlanRuntimeState();
        List<SprayMouldCrossMachineTransfer> selected = new ArrayList<>();
        for (SprayMouldCrossMachineTransfer transfer : candidates) {
            if (rejected.contains(transfer.getKey())
                    || !Collections.disjoint(state.getCrossMachineTransferSources().keySet(), transfer.getSources().keySet())
                    || !Collections.disjoint(state.getCrossMachineTransferTargets().keySet(), transfer.getTargets().keySet())
                    || !Collections.disjoint(state.getCrossMachineTransferSources().keySet(), transfer.getTargets().keySet())
                    || !Collections.disjoint(state.getCrossMachineTransferTargets().keySet(), transfer.getSources().keySet())
                    || !Collections.disjoint(state.getCrossMachineTransferMoulds().keySet(), transfer.getMouldCodes())) {
                continue;
            }
            transfer.getSources().keySet().forEach(machine -> state.getCrossMachineTransferSources().put(machine, transfer));
            transfer.getTargets().keySet().forEach(machine -> state.getCrossMachineTransferTargets().put(machine, transfer));
            transfer.getMouldCodes().forEach(mould -> state.getCrossMachineTransferMoulds().put(mould, transfer));
            selected.add(transfer);
        }
        return selected;
    }

    /**
     * 核对精确历史身份、各侧正量、原模完整组及清洗后的实际准备起点。
     *
     * @param context 已执行历史承接的批次
     * @param transfer 本次尝试
     * @return 所有来源已离机且目标全部兑现时返回 true
     */
    boolean isReceived(LhScheduleContext context, SprayMouldCrossMachineTransfer transfer) {
        boolean detached = transfer.getSources().keySet().stream().allMatch(machine -> {
            MachineCleaningWindowDTO window = context.getOnlySandBlastContinuationReleaseWindowMap().get(machine);
            return window != null && window.isOffMachineCleaning();
        });
        if (!detached) {
            return false;
        }
        return transfer.getTargets().entrySet().stream().allMatch(target -> {
            MachineCleaningWindowDTO source = transfer.receivingSource(target.getKey());
            return context.getPreviousAlternateResultPlanMap().entrySet().stream().anyMatch(entry -> {
                LhScheduleResult result = entry.getKey();
                return entry.getValue() == target.getValue()
                        && Objects.equals(target.getKey(), result.getLhMachineCode())
                        && result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0
                        && result.getMouldChangeStartTime() != null
                        && (!result.getMouldChangeStartTime().before(source.getCleanEndTime())
                        || SandBlastChangeoverSupport.isCommittedReceiver(context, result, source))
                        && transfer.getTargetMoulds().get(target.getKey()).equals(
                                LhMouldCodeUtil.splitMouldCode(result.getMouldCode()));
            });
        });
    }

    /**
     * 生成物料状态的批次索引键，空状态沿用现有空白归一规则。
     *
     * @param material 物料编码
     * @param status 产品状态
     * @return 不混淆物料状态的索引键
     */
    private String skuKey(String material, String status) {
        return material + "|" + StringUtils.trimToEmpty(status);
    }
}
