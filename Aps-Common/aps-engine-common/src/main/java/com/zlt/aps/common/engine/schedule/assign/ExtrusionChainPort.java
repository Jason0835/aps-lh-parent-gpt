package com.zlt.aps.common.engine.schedule.assign;

import com.zlt.aps.common.engine.schedule.ScheduleTaskLinkedList;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.math.BigDecimal;

/**
 * 胎面/胎侧机台分配服务对任务链排程服务的最小抽象端口。
 *
 * @param <C> 排程上下文类型
 * @param <T> 任务草稿类型
 */
public interface ExtrusionChainPort<C, T extends ScheduleTaskDraftModel> {

    /**
     * 按任务链重新计算起止时间。
     *
     * @param context     排程上下文
     * @param chain       任务链
     * @param machineCode 机台编码
     * @param shiftOrder  班次顺序
     */
    void recalculateChainTimes(C context, ScheduleTaskLinkedList<T> chain,
                               String machineCode, Integer shiftOrder);

    /**
     * 将自动排程任务追加到指定机台任务链尾部。
     *
     * @param task      待追加任务
     * @param candidate 目标机台候选
     * @param context   排程上下文
     */
    void appendAutoTask(T task, ScheduleMachineCandidateModel candidate, C context);

    /**
     * 修改既有链上任务的计划量。
     *
     * @param taskId     任务业务键
     * @param planQty    新计划量
     * @param shiftOrder 班次顺序
     * @param context    排程上下文
     */
    void changeQty(String taskId, BigDecimal planQty, Integer shiftOrder, C context);

    /**
     * 重新维护任务链上各节点的换型工时与换胶产能扣减字段。
     *
     * @param context     排程上下文
     * @param chain       任务链
     * @param machineCode 机台编码
     * @param shiftOrder  班次顺序
     */
    void maintainChainSwitchResources(C context, ScheduleTaskLinkedList<T> chain,
                                      String machineCode, Integer shiftOrder);
}
