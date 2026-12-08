package com.zlt.aps.common.engine.schedule.engine;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 机台分配公共引擎领域策略端口。
 *
 * @param <C> 上下文类型
 * @param <T> 任务类型
 */
public interface MachineAssignmentPolicy<C, T extends ScheduleTaskDraftModel, P> {

    void validateContext(C context);

    /**
     * 上报逐班机台分配的整体进度。
     *
     * <p>机台分配在胎面排程中占绝大部分耗时，而进度条此前只在步骤结束时刷新一次，
     * 因此需要在分配过程中按已完成班次/任务推进进度，避免长时间停留在同一个百分比。</p>
     *
     * @param context 排程上下文
     * @param done    已完成的任务数（跨班累计）
     * @param total   本次需要分配的任务总数
     */
    default void reportAssignProgress(C context, int done, int total) {
        // 默认不上报进度，未接入进度能力的领域保持原行为。
    }

    boolean isInventoryClosedLoopEnabled(C context);

    void recalculateShiftPlans(C context, List<T> shiftTaskList, Map<String, BigDecimal> runtimeStockMap);

    /**
     * 在兼容的公共逐班重算路径中写入收尾后起排班次判定。
     *
     * @param context         排程上下文
     * @param shiftTaskList   当前班次任务
     * @param runtimeStockMap 上一班实际关账库存
     */
    default void beforeRecalculateShiftPlans(C context, List<T> shiftTaskList,
                                             Map<String, BigDecimal> runtimeStockMap) {
        // 默认不增加逐班重算前置判定。
    }

    /**
     * 在兼容逐任务重算路径写入班初库存后补充计划量入口判定。
     *
     * @param context      排程上下文
     * @param task         当前任务
     * @param openingStock 当前任务实际班初库存
     */
    default void beforeRecalculateTaskPlanQty(C context, T task, BigDecimal openingStock) {
        // 默认不增加逐任务重算前置判定。
    }

    /**
     * 滚动重算模式下重放冻结班次的轻量关账与收尾确认。
     *
     * <p>冻结班跳过工装台账准备、计划量重算、机台分配、原地扩增与备库新行，
     * 仅执行轻量关账并推进收尾确认状态；不扣减成型余量额度台账。</p>
     *
     * @param context          排程上下文
     * @param shiftOrder       当前冻结班次序号
     * @param frozenShiftTasks 当前冻结班次任务列表
     * @param runtimeStockMap  当前运行态库存映射
     */
    default void replayFrozenShift(C context, int shiftOrder, List<T> frozenShiftTasks,
                                   Map<String, BigDecimal> runtimeStockMap) {
        // 默认不执行冻结班重放，保持整批排程原行为。
    }

    /**
     * 滚动重算模式下进入起始重算班次 K 之前一次性校准接班基线。
     *
     * <p>该方法在读取班前可用工装之前执行，用于将运行时库存覆写为 K 班实测接班净库存、
     * 重算 K 班可用工装并将 1..K-1 保留事实已排米数单点扣入成型余量额度台账。</p>
     *
     * @param context          排程上下文
     * @param startShiftOrder  起始重算班次序号 K
     * @param availableToolQty 当前上下文记录的可用工装数量
     * @param runtimeStockMap  当前运行态库存映射
     * @return 校准后的 K 班可用工装数量
     */
    default BigDecimal applyRecalcBaseline(C context, int startShiftOrder, BigDecimal availableToolQty,
                                           Map<String, BigDecimal> runtimeStockMap) {
        return availableToolQty;
    }

    /**
     * 在机台分配开始前建立班次级成型需求快照，供各班次计划量计算前的工装释放使用。
     *
     * @param context 排程上下文
     * @return 按实际排程班次分组且按产品去重的不可变需求快照
     */
    default Map<Integer, List<ScheduleShiftToolDemand>> snapshotShiftToolDemand(C context) {
        return Collections.emptyMap();
    }

    /**
     * 在当前班次计划量计算和机台分配开始前，预处理当班成型消耗对应的工装释放。
     *
     * @param context                    排程上下文
     * @param shiftOrder                 当前班次
     * @param availableToolQtyBeforeShift 当前班次开始前的可用工装数量
     * @param currentShiftDemandList     当前班次按产品去重后的成型需求快照
     * @return 班次计划量计算前的可用工装数量；未启用工装约束时保留传入值
     */
    default BigDecimal prepareShiftToolLedger(C context, Integer shiftOrder,
                                               BigDecimal availableToolQtyBeforeShift,
                                               List<ScheduleShiftToolDemand> currentShiftDemandList) {
        return availableToolQtyBeforeShift;
    }

    String getProductCode(T task);

    P resolvePlanQtyStrategy(C context);

    void recalculateTaskPlanQty(C context, T task, P planQtyStrategy);

    boolean isPresetPlanTask(T task);

    void sortRecalculationTasks(List<T> taskList);

    boolean isMachineAssignmentRequired(T task);

    void prepareTaskOrder(List<T> taskList);

    /**
     * 在基础任务排序之后、冻结工装台账消费顺序之前执行的上下文精修重排钩子。
     * 默认无动作以兼容既有策略与单测桩；非两阶段压出路径可在此补做静态单机受限预评估并同步重排，
     * 保证工装台账消费顺序与实际选任务顺序一致。
     *
     * @param context  排程上下文
     * @param taskList 当前班次任务列表
     */
    default void refineTaskOrderWithContext(C context, List<T> taskList) {
    }

    T selectNextTask(List<T> remainingTaskList, C context, int assignmentSequence);

    /**
     * 每次基础派机尝试后补齐未排请求证据；兼容路径默认无动作。
     *
     * @param context 本次上下文
     * @param task    已尝试的任务
     */
    default void afterBaseAssignmentAttempt(C context, T task) {
        // 两阶段领域服务负责登记未选机意图，不影响旧流水线。
    }

    void assignSingleTask(T task, C context);

    void fillCurrentShiftIdleCapacity(Integer shiftOrder, Map<Integer, List<T>> shiftTaskMap, C context);

    /**
     * 基础轮屏障后只扩增本班已有合法任务；默认实现保留旧入口兼容性。
     *
     * @param shiftOrder    当前班次
     * @param shiftTaskList 本班完整任务，包含无实际行的诊断任务
     * @param context       内部排程上下文
     */
    default void expandExtraInPlace(Integer shiftOrder, List<T> shiftTaskList, C context) {
        // 非两阶段领域默认不扩增。
    }

    /**
     * 两阶段阶段 2A/2B：按谓词过滤后原地扩增同班已有行。
     */
    default void expandExtraInPlace(Integer shiftOrder, List<T> shiftTaskList, C context, Predicate<T> taskFilter) {
        if (taskFilter == null) {
            this.expandExtraInPlace(shiftOrder, shiftTaskList, context);
            return;
        }
        if (shiftTaskList == null || shiftTaskList.isEmpty()) {
            return;
        }
        List<T> filtered = new ArrayList<>();
        for (T task : shiftTaskList) {
            if (task != null && taskFilter.test(task)) {
                filtered.add(task);
            }
        }
        if (!filtered.isEmpty()) {
            this.expandExtraInPlace(shiftOrder, filtered, context);
        }
    }

    /**
     * 两阶段阶段 3：备库完成后，使用剩余产能原地逐班延伸合并本班已有规格在需求计算窗口内的后续成型需求。
     */
    default void advanceExistingSpecsFutureDemand(Integer shiftOrder, List<T> shiftTaskList, C context) {
        // 非两阶段或未接入领域默认不延伸。
    }

    /**
     * 提供具有完整领域证明与隔离工作区的新行端口；未接入默认禁用。
     *
     * @return 新行端口，null时保持现有行为，不影响已有行扩增
     */
    default ScheduleExtraCreatePolicy<C, T> extraCreatePolicy() {
        return null;
    }

    /**
     * 本班原生请求重算后补充已结算基础残量意图，不提前扣资源。
     *
     * @param shiftOrder 当前实际生产班
     * @param tasks      当前班可变任务集合
     * @param context    排程上下文
     */
    default void prepareBaseCarryTasks(Integer shiftOrder, List<T> tasks, C context) {
        // 兼容入口不增加基础carry。
    }

    void closeShiftInventory(C context, Integer shiftOrder, List<T> shiftTaskList,
                             Map<String, BigDecimal> runtimeStockMap);

    /**
     * 结算不需要进入机台分配的任务，保持班前工装释放后的任务账本状态。
     *
     * @param context 排程上下文
     * @param task 不进入机台分配的任务
     */
    default void settleNonAssignedTaskToolLedger(C context, T task) {
        // 默认策略不处理未进入机台分配的任务。
    }

    /**
     * 完成一个班次的机台处理后保留兼容扩展点；班前成型释放和任务生产占用已在前置及任务阶段完成。
     *
     * @param context 排程上下文
     * @param shiftOrder 当前班次
     * @param availableToolQtyBeforeShift 当前班次开始前的可用工装
     * @param nextShiftDemandList 兼容保留的下一班成型需求快照，当前自动排程不使用
     */
    default void settleShiftToolLedger(C context, Integer shiftOrder,
                                       BigDecimal availableToolQtyBeforeShift,
                                       List<ScheduleShiftToolDemand> nextShiftDemandList) {
        // 默认策略不启用工装班次级结算。
    }

    /**
     * 单班分配与备库建行完成后、关账前执行班内机台链表顺序优化。
     *
     * @param context    排程上下文
     * @param shiftOrder 当前班次顺序
     */
    default void optimizeShiftMachineChains(C context, int shiftOrder) {
        // 默认策略不执行班内顺序优化。
    }

    void finishAssignment(C context);
}
