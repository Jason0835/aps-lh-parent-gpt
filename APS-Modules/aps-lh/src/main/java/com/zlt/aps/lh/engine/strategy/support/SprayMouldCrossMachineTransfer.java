package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 一次物理原模跨机转移的冻结身份，左右侧共用同一提交或回退边界。
 * 字段在候选建立后不变，清洗窗口以副本投影给消费者。
 *
 * @author APS
 * @date 2026/11/17
 */
@Getter
public final class SprayMouldCrossMachineTransfer {
    /**
     * 来源和目标组成的稳定尝试编号。
     */
    private final String key;
    /**
     * 来源运行侧的清洗事实。
     */
    private final Map<String, MachineCleaningWindowDTO> sources;
    /**
     * 目标运行侧的精确历史计划身份。
     */
    private final Map<String, LhMouldChangePlan> targets;
    /**
     * 整套原模具身份，禁止拆分给不同物理机台。
     */
    private final Set<String> mouldCodes;
    /**
     * 各目标运行侧领取的模具组。
     */
    private final Map<String, Set<String>> targetMoulds;
    /**
     * 前日明确指定优先于月计划备注。
     */
    private final boolean previousSpecified;
    /**
     * 整套原模最晚完成清洗的毫秒时刻，资源热点查询直接读取。
     */
    private final long cleaningCompletedAt;
    /**
     * 整套首检尾段结束的毫秒时刻。
     */
    private final long readyAt;
    /**
     * 按目标运行侧分摊同一次物理喷砂首检条数，奇数尾差给编码靠前侧。
     */
    private final Map<String, Integer> targetInspectionQuantities;

    /**
     * 冻结已匹配的来源、接收者和完整模具组。
     *
     * @param key 稳定尝试编号
     * @param sources 来源清洗窗口
     * @param targets 目标历史计划
     * @param mouldCodes 完整原模组
     * @param targetMoulds 各运行侧精确领取组
     * @param previousSpecified 是否全部来自前日明确指定
     */
    public SprayMouldCrossMachineTransfer(String key, Map<String, MachineCleaningWindowDTO> sources,
            Map<String, LhMouldChangePlan> targets, Set<String> mouldCodes,
            Map<String, Set<String>> targetMoulds, boolean previousSpecified) {
        this.key = key;
        Map<String, MachineCleaningWindowDTO> copied = new LinkedHashMap<>();
        sources.forEach((machine, window) -> copied.put(machine, CleaningPlanRuntimeState.copyWindow(window)));
        this.sources = Collections.unmodifiableMap(copied);
        this.targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
        this.mouldCodes = Collections.unmodifiableSet(new LinkedHashSet<>(mouldCodes));
        Map<String, Set<String>> assignments = new LinkedHashMap<>();
        targetMoulds.forEach((machine, moulds) -> assignments.put(machine,
                Collections.unmodifiableSet(new LinkedHashSet<>(moulds))));
        this.targetMoulds = Collections.unmodifiableMap(assignments);
        this.previousSpecified = previousSpecified;
        this.cleaningCompletedAt = sources.values().stream().map(MachineCleaningWindowDTO::getCleanEndTime)
                .max(Date::compareTo).get().getTime();
        this.readyAt = sources.values().stream().map(MachineCleaningWindowDTO::getReadyTime)
                .max(Date::compareTo).get().getTime();
        Map<String, Integer> inspectionQuantities = new LinkedHashMap<>();
        if (sources.values().stream().allMatch(source -> source.getSandBlastFirstInspectionQty() != null)) {
            int totalInspectionQty = sources.values().stream()
                    .mapToInt(MachineCleaningWindowDTO::getSandBlastFirstInspectionQty).sum();
            List<String> targetMachines = new ArrayList<>(targets.keySet());
            Collections.sort(targetMachines);
            for (int index = 0; index < targetMachines.size(); index++) {
                inspectionQuantities.put(targetMachines.get(index), totalInspectionQty / targetMachines.size()
                        + (index < totalInspectionQty % targetMachines.size() ? 1 : 0));
            }
        }
        this.targetInspectionQuantities = Collections.unmodifiableMap(inspectionQuantities);
    }

    /**
     * 核对当前历史动作属于本次整机转移，配对侧可共享主侧作用域。
     *
     * @param active 当前历史动作
     * @return 当前动作身份确属冻结目标时返回 true
     */
    public boolean matchesActivePlan(PreviousAlternatePlanReleaseEvent active) {
        return active != null && targets.get(active.getMachineCode()) == active.getPlan();
    }

    /**
     * 投影目标运行侧的离机喷砂来源，整套以最晚清洗完成时刻接收。
     *
     * @param machineCode 目标运行侧
     * @return 本侧来源副本；非本事件目标时为空
     */
    public MachineCleaningWindowDTO receivingSource(String machineCode) {
        Set<String> moulds = targetMoulds.get(machineCode);
        if (moulds == null) {
            return null;
        }
        MachineCleaningWindowDTO source = CleaningPlanRuntimeState.copyWindow(sources.values().iterator().next());
        source.setCleanEndTime(new Date(cleaningCompletedAt));
        source.setReadyTime(new Date(readyAt));
        source.setMouldCode(LhMouldCodeUtil.joinMouldCode(moulds));
        source.setSandBlastFirstInspectionQty(targetInspectionQuantities.get(machineCode));
        source.setOffMachineCleaning(true);
        return source;
    }
}
