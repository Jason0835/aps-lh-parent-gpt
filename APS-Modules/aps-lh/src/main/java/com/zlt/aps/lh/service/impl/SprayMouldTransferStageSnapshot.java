package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.context.LhScheduleContext;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 跨机转移覆盖续作前置计算的阶段快照，补齐晚阶段预演原本不修改的状态。
 *
 * @author APS
 * @date 2026/11/17
 */
final class SprayMouldTransferStageSnapshot {
    /**
     * 数量、模具、结果、设备、清洗和历史承接的已有完整快照。
     */
    private final TimedMachineOffPreviewSnapshot production;
    /**
     * 前置清洗及设备处理会更新的初始化机台窗口。
     */
    private final Map<String, MachineScheduleDTO> initialMachines;
    /**
     * 本轮降模分组记录。
     */
    private final Set<String> reducedGroups;
    /**
     * 单机降模分组记录。
     */
    private final Set<String> singleReducedGroups;
    /**
     * 前置按时间降模来源，保持对象身份。
     */
    private final Set<SkuScheduleDTO> timedReductionSkus = Collections.newSetFromMap(new IdentityHashMap<>());
    /**
     * 同料多状态锁定分组。
     */
    private final Set<String> lockedFormalSkus;
    /**
     * 停产保机业务日期。
     */
    private final Map<String, Set<LocalDate>> holdDates;
    /**
     * 停产保机班次。
     */
    private final Map<String, Set<Integer>> holdShifts;

    /**
     * 在任何备用模具预留和续作计算之前捕获状态。
     *
     * @param context 当前排程状态
     */
    SprayMouldTransferStageSnapshot(LhScheduleContext context) {
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getAllSkuScheduleDtoMap().values());
        sources.addAll(context.getContinuousSkuList());
        sources.addAll(context.getNewSpecSkuList());
        production = new TimedMachineOffPreviewSnapshot(context, sources);
        initialMachines = ScheduleSubstitutionAttemptSnapshot.copyMachineScheduleMap(context.getInitialMachineScheduleMap());
        reducedGroups = new LinkedHashSet<>(context.getReducedContinuationGroupKeySet());
        singleReducedGroups = new LinkedHashSet<>(context.getSingleMachineReducedContinuationGroupKeySet());
        timedReductionSkus.addAll(context.getContinuationTimedReductionSkus());
        lockedFormalSkus = new LinkedHashSet<>(context.getContinuationFinishLockedFormalSkuKeys());
        holdDates = this.copySets(context.getContinuousStopHoldDateMap());
        holdShifts = this.copySets(context.getContinuousStopHoldShiftIndexMap());
    }

    /**
     * 恢复原阶段，容器再次复制以允许同一基线承接多次有限尝试。
     *
     * @param context 本轮尝试后的排程状态
     */
    void restore(LhScheduleContext context) {
        production.restore(context);
        context.setInitialMachineScheduleMap(ScheduleSubstitutionAttemptSnapshot.copyMachineScheduleMap(initialMachines));
        context.setReducedContinuationGroupKeySet(new LinkedHashSet<>(reducedGroups));
        context.setSingleMachineReducedContinuationGroupKeySet(new LinkedHashSet<>(singleReducedGroups));
        Set<SkuScheduleDTO> restoredSkus = Collections.newSetFromMap(new IdentityHashMap<>());
        restoredSkus.addAll(timedReductionSkus);
        context.setContinuationTimedReductionSkus(restoredSkus);
        context.setContinuationFinishLockedFormalSkuKeys(new LinkedHashSet<>(lockedFormalSkus));
        context.setContinuousStopHoldDateMap(this.copySets(holdDates));
        context.setContinuousStopHoldShiftIndexMap(this.copySets(holdShifts));
    }

    /**
     * 复制两层可变集合；日期和班次元素为不可变值。
     *
     * @param source 原集合
     * @param <T> 不可变元素类型
     * @return 独立容器
     */
    private <T> Map<String, Set<T>> copySets(Map<String, Set<T>> source) {
        Map<String, Set<T>> copied = new LinkedHashMap<>();
        source.forEach((machine, values) -> copied.put(machine, new LinkedHashSet<>(values)));
        return copied;
    }
}
