package com.zlt.aps.lh.engine.strategy.support;

import lombok.Getter;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 精确历史任务在当前资源时刻选定的执行动作与完整目标模具组。
 * 原装机事实仍保存在事件的初始动作中，本决定随候选失败恢复、随成功组合重放。
 *
 * @author APS
 * @date 2026/11/05
 */
@Getter
public final class PreviousAlternateExecutionPlan implements Serializable {
    /**
     * 序列化版本。
     */
    private static final long serialVersionUID = 1L;
    /**
     * 本次执行动作，保留原前料及原装机事实。
     */
    private final PreviousAlternateActionPlan action;
    /**
     * 本次正规换模选定的完整目标模具组，按现有分配优先序保存。
     */
    private final List<String> mouldCodes;
    /**
     * 本次完整模具组通过资源校验的时刻，单位毫秒。并行准备允许机台先行交接。
     */
    private final long resourceReadyTime;
    /**
     * 接收机可在旧模放行前开始准备时，对应的离线喷砂停机计划主键。
     */
    private final Long parallelCleaningSourceId;

    /**
     * 冻结已通过资源预检的替代组合，后续仍需完整提案验证。
     *
     * @param action 实际执行动作
     * @param mouldCodes 已选择的完整目标组
     * @param resourceReadyTime 通过预检的资源时刻
     */
    public PreviousAlternateExecutionPlan(PreviousAlternateActionPlan action,
            List<String> mouldCodes, long resourceReadyTime) {
        this(action, mouldCodes, resourceReadyTime, null);
    }

    /**
     * 一并冻结接收模具时刻和并行准备的清洗来源，随既有历史快照恢复。
     *
     * @param action 实际执行动作
     * @param mouldCodes 精确模具组
     * @param resourceReadyTime 整组模具可领取时刻，单位毫秒
     * @param parallelCleaningSourceId 收尾机接收旧模的喷砂来源，普通动作传空
     */
    public PreviousAlternateExecutionPlan(PreviousAlternateActionPlan action,
            List<String> mouldCodes, long resourceReadyTime, Long parallelCleaningSourceId) {
        this.action = action;
        this.mouldCodes = Collections.unmodifiableList(new ArrayList<>(mouldCodes));
        this.resourceReadyTime = resourceReadyTime;
        this.parallelCleaningSourceId = parallelCleaningSourceId;
    }
}
