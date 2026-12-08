package com.zlt.aps.common.engine.schedule.engine;

import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;

import java.math.BigDecimal;
import java.util.*;

/**
 * 两阶段输入证明及物理结果守恒检查，不读库、不改变事实或资源。
 */
public final class ScheduleTwoPhaseInvariant {

    /**
     * 统一终算后核对数量守恒及已分配备库新行的时间完整性。
     *
     * <p>延迟模式在分配阶段允许备库节点时间为空，但完成分配后必须具有起止时间。
     * 只对原提交校验涉及的非冻结班已分配备库新行检查时间，不扩大普通任务和保留事实的校验范围。</p>
     *
     * @param context 已完成任务链时间终算的排程上下文
     * @return 数量守恒且全部非冻结班已分配备库新行的节点起止时间完整时返回 true
     */
    public boolean validFinalAssignments(ScheduleContextModel<?, ?, ?, ?, ?> context) {
        if (context == null || !this.validAssignments(context)) {
            return false;
        }
        ScheduleRecalcScope recalcScope = context.getRecalcScope();
        return context.getTaskDraftList().stream().filter(Objects::nonNull)
                .filter(task -> !recalcScope.isFrozen(task.getShiftOrder()))
                .filter(task -> Boolean.TRUE.equals(task.getExtraCreateTask()))
                .filter(task -> task.getQuantityStage() == ScheduleQuantityStage.ASSIGNED)
                .allMatch(task -> {
                    ScheduleTaskNode<?> node = context.getTaskNode(task.getBusinessKey());
                    return node != null && node.getStartTime() != null && node.getEndTime() != null;
                });
    }

    /**
     * 检查已结算输入证明，保证顺延与显式预置不会重新损耗或换机套用旧候选。
     *
     * @param task        待选中任务
     * @param machineCode 即将承接的机台
     * @return 证明是否完整且与候选机台相符
     */
    public boolean validPostLossInput(ScheduleTaskDraftModel task, String machineCode) {
        return this.validPostLossInput(task, machineCode, false);
    }

    /**
     * 检查已结算输入证明；允许在上下文已登记停机换机凭证时放行独立 {@code POST_LOSS_CARRY} 换机。
     *
     * @param context     排程上下文
     * @param task        待选中任务
     * @param machineCode 即将承接的机台
     * @return 证明是否完整且满足原机台或合法停机换机条件
     */
    public boolean validPostLossInput(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                      ScheduleTaskDraftModel task,
                                      String machineCode) {
        boolean shutdownHandoverAllowed = context != null && task != null
                && task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY
                && task.getProcessCode() != null && task.getShiftOrder() != null
                && task.getSettlementMachineCode() != null
                && context.hasShutdownMachineHandover(task.getProcessCode(), task.getShiftOrder(),
                task.getSettlementMachineCode(), machineCode);
        return this.validPostLossInput(task, machineCode, shutdownHandoverAllowed);
    }

    /**
     * 检查已结算输入证明，支持在已判定原绑定机台当班停机时放行独立 {@code POST_LOSS_CARRY} 沿用已结算米数换机。
     *
     * @param task                    待选中任务
     * @param machineCode             即将承接的机台
     * @param shutdownHandoverAllowed 是否已确认当班允许停机换机
     * @return 证明是否完整且与候选机台相符
     */
    public boolean validPostLossInput(ScheduleTaskDraftModel task,
                                      String machineCode,
                                      boolean shutdownHandoverAllowed) {
        if (task == null) {
            return false;
        }
        if (task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_PRESET) {
            return task.getInputQuantityStage() == ScheduleQuantityStage.POST_LOSS_PRESET
                    && task.getInputSnapshotKey() != null && task.getPresetInputPlanQty() != null
                    && task.getPresetInputPlanQty().signum() >= 0
                    && task.getPresetInputPlanQty().stripTrailingZeros().scale() <= 0;
        }
        if (task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY) {
            boolean machineMatched = Objects.equals(task.getSettlementMachineCode(), machineCode)
                    || (shutdownHandoverAllowed && machineCode != null && !machineCode.trim().isEmpty());
            return task.getCopyPurpose() == ScheduleCopyPurpose.BASE_CARRY
                    && task.getInputQuantityStage() == ScheduleQuantityStage.POST_LOSS_CARRY
                    && task.getParentInputSnapshotKey() != null && task.getOriginBaseQuotaKey() != null
                    && task.getSettlementMachineCode() != null
                    && machineMatched
                    && task.getCarryRequestQty() != null && task.getCarryRequestQty().signum() >= 0;
        }
        return true;
    }

    /**
     * 按重算范围与停机换机凭证核对物理结果单机、整数米及分量守恒。
     *
     * <p>校验口径：① 跳过冻结班（{@code 1..K-1}），不因历史冻结班数据阻断滚动重算；
     * ② 非冻结班内同一物料的正量非保留事实任务只能落在唯一机台，且若当班存在已报工保底节点则不能跨机拆单；
     * ③ 跨班机台变更必须逐次具备 {@link ScheduleShutdownHandoverRecord} 停机换机凭证（或由当班已报工保底机台确立）。</p>
     *
     * @param context 排程上下文（含重算范围、绑定历史与停机换机凭证）
     * @return 满足全部不变量时返回 true
     */
    public boolean validAssignments(ScheduleContextModel<?, ?, ?, ?, ?> context) {
        if (context == null || context.getTaskDraftList() == null) {
            return false;
        }
        ScheduleRecalcScope recalcScope = context.getRecalcScope();
        // 按 物料 -> 班次 收集非保留事实任务机台与保留事实保底机台集合。
        Map<String, NavigableMap<Integer, String>> normalShiftMachineMap = new LinkedHashMap<>();
        Map<String, NavigableMap<Integer, Set<String>>> retainedShiftMachinesMap = new LinkedHashMap<>();
        for (ScheduleTaskDraftModel task : context.getTaskDraftList()) {
            if (task == null || task.getQuantityStage() != ScheduleQuantityStage.ASSIGNED) {
                continue;
            }
            Integer shiftOrder = task.getShiftOrder();
            int normalizedShift = shiftOrder == null ? 1 : shiftOrder;
            if (recalcScope.isFrozen(normalizedShift)) {
                continue;
            }
            if (this.isRetainedFact(task)) {
                if (BigDecimalUtils.valueOf(task.getPlanQty()).signum() > 0) {
                    if (task.getMachineCode() == null || task.getProcessCode() == null) {
                        return false;
                    }
                    retainedShiftMachinesMap
                            .computeIfAbsent(task.getProcessCode().trim(), key -> new TreeMap<>())
                            .computeIfAbsent(normalizedShift, key -> new LinkedHashSet<>())
                            .add(task.getMachineCode().trim());
                }
                continue;
            }
            if (!this.isValidNormalTaskQuantity(task)) {
                return false;
            }
            BigDecimal quantity = BigDecimalUtils.valueOf(task.getPlanQty());
            if (quantity.signum() > 0) {
                if (task.getMachineCode() == null || task.getProcessCode() == null) {
                    return false;
                }
                String processCode = task.getProcessCode().trim();
                String machineCode = task.getMachineCode().trim();
                NavigableMap<Integer, String> shiftMap = normalShiftMachineMap
                        .computeIfAbsent(processCode, key -> new TreeMap<>());
                String existingInShift = shiftMap.putIfAbsent(normalizedShift, machineCode);
                if (existingInShift != null && !Objects.equals(existingInShift, machineCode)) {
                    return false;
                }
            }
        }
        return this.isValidMaterialShiftContinuity(
                context, recalcScope, normalShiftMachineMap, retainedShiftMachinesMap);
    }

    /**
     * 核对物理结果单机、整数米及分量守恒；诊断副本不作为生产事实。
     *
     * @param tasks 领域真实任务集合
     * @return 是否满足同日单机和数量守恒
     */
    public boolean validAssignments(List<? extends ScheduleTaskDraftModel> tasks) {
        Map<String, String> machines = new HashMap<>();
        for (ScheduleTaskDraftModel task : tasks) {
            if (task == null || task.getQuantityStage() != ScheduleQuantityStage.ASSIGNED) {
                continue;
            }
            // 保留已执行事实沿用历史数量精度，不参与本次两阶段整数米与分量重算，但仍参与同日单机校验。
            if (this.isRetainedFact(task)) {
                if (BigDecimalUtils.valueOf(task.getPlanQty()).signum() > 0) {
                    if (task.getMachineCode() == null || task.getProcessCode() == null) {
                        return false;
                    }
                    String retainedMachine = machines.putIfAbsent(task.getProcessCode(), task.getMachineCode());
                    if (retainedMachine != null && !Objects.equals(retainedMachine, task.getMachineCode())) {
                        return false;
                    }
                }
                continue;
            }
            if (!this.isValidNormalTaskQuantity(task)) {
                return false;
            }
            BigDecimal quantity = BigDecimalUtils.valueOf(task.getPlanQty());
            if (quantity.signum() > 0) {
                if (task.getMachineCode() == null || task.getProcessCode() == null) {
                    return false;
                }
                String previous = machines.putIfAbsent(task.getProcessCode(), task.getMachineCode());
                if (previous != null && !Objects.equals(previous, task.getMachineCode())) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 判断任务是否属于保留的已执行或保底事实。
     */
    private boolean isRetainedFact(ScheduleTaskDraftModel task) {
        return task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT
                || task.getRequestSourceMode() == ScheduleRequestSourceMode.RETAINED_FACT;
    }

    /**
     * 校验非保留任务的独立备库归属、非负性、三段分量守恒与整数米约束。
     */
    private boolean isValidNormalTaskQuantity(ScheduleTaskDraftModel task) {
        BigDecimal quantity = BigDecimalUtils.valueOf(task.getPlanQty());
        BigDecimal base = BigDecimalUtils.valueOf(task.getBaseAssignQty());
        BigDecimal extra = BigDecimalUtils.valueOf(task.getExtraAssignQty());
        BigDecimal advance = BigDecimalUtils.valueOf(task.getExtraAdvanceQty());
        // 独立备库行不能混入基础额度，阶段3原地提前合并记入 extraAdvanceQty。
        if (Boolean.TRUE.equals(task.getExtraCreateTask())
                && (base.signum() != 0 || extra.signum() < 0 || advance.signum() < 0
                || !Boolean.TRUE.equals(task.getExtraEligibleTask())
                || extra.compareTo(BigDecimalUtils.valueOf(task.getExtraTargetQty())) > 0
                || extra.add(advance).compareTo(quantity) != 0)) {
            return false;
        }
        return quantity.signum() >= 0 && base.signum() >= 0 && extra.signum() >= 0 && advance.signum() >= 0
                && base.add(extra).add(advance).compareTo(quantity) == 0
                && quantity.stripTrailingZeros().scale() <= 0;
    }

    /**
     * 校验各物料在非冻结班次间的单机一致性及停机换机凭证完整性。
     */
    private boolean isValidMaterialShiftContinuity(
            ScheduleContextModel<?, ?, ?, ?, ?> context,
            ScheduleRecalcScope recalcScope,
            Map<String, NavigableMap<Integer, String>> normalShiftMachineMap,
            Map<String, NavigableMap<Integer, Set<String>>> retainedShiftMachinesMap) {
        Set<String> allProcessCodes = new LinkedHashSet<>(normalShiftMachineMap.keySet());
        allProcessCodes.addAll(retainedShiftMachinesMap.keySet());
        for (String processCode : allProcessCodes) {
            NavigableMap<Integer, String> normalByShift = normalShiftMachineMap.getOrDefault(
                    processCode, Collections.emptyNavigableMap());
            NavigableMap<Integer, Set<String>> retainedByShift = retainedShiftMachinesMap.getOrDefault(
                    processCode, Collections.emptyNavigableMap());
            Set<Integer> shiftOrders = new TreeSet<>(normalByShift.keySet());
            shiftOrders.addAll(retainedByShift.keySet());
            String previousMachine = recalcScope.isRolling() && recalcScope.getStartShiftOrder() > 1
                    ? context.resolveCurrentDayProductMachineBinding(processCode, recalcScope.getStartShiftOrder() - 1)
                    : null;
            for (Integer shiftOrder : shiftOrders) {
                String normalMachine = normalByShift.get(shiftOrder);
                Set<String> retainedMachines = retainedByShift.get(shiftOrder);
                if (normalMachine != null && retainedMachines != null && !retainedMachines.isEmpty()
                        && !retainedMachines.contains(normalMachine)) {
                    return false;
                }
                String effectiveMachine;
                boolean establishedByRetained;
                if (normalMachine != null) {
                    effectiveMachine = normalMachine;
                    establishedByRetained = retainedMachines != null && retainedMachines.contains(normalMachine);
                } else {
                    // 当班仅有保底节点（如 K 班历史报工）时，按上下文记录的该班绑定机台或首个保底机台接续。
                    String contextBound = context.resolveCurrentDayProductMachineBinding(processCode, shiftOrder);
                    effectiveMachine = (contextBound != null && retainedMachines.contains(contextBound))
                            ? contextBound
                            : retainedMachines.iterator().next();
                    establishedByRetained = true;
                }
                if (previousMachine != null && !Objects.equals(previousMachine, effectiveMachine)
                        && !establishedByRetained
                        && !context.hasShutdownMachineHandover(processCode, shiftOrder,
                        previousMachine, effectiveMachine)) {
                    return false;
                }
                previousMachine = effectiveMachine;
            }
        }
        return true;
    }
}
