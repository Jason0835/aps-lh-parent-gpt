package com.zlt.aps.common.engine.schedule.engine;

import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 自动排程机台分配公共主流程引擎。
 *
 * @param <C> 上下文类型
 * @param <T> 任务类型
 */
public final class MachineAssignmentEngine<C extends MachineAssignmentContext<T>,
        T extends ScheduleTaskDraftModel, P> {

    /**
     * 逐班机台分配性能计时日志，用于定位分配主流程各分段耗时。
     */
    private static final Logger PERF_LOG = LoggerFactory.getLogger(MachineAssignmentEngine.class);

    /**
     * 单任务分配耗时超过该阈值时输出慢任务日志，避免高频明细刷屏。
     */
    private static final long SLOW_TASK_LOG_THRESHOLD_MS = 50L;

    /**
     * 执行逐班机台分配主流程。
     *
     * @param context 排程上下文
     * @param policy 领域策略
     */
    public void assign(C context, MachineAssignmentPolicy<C, T, P> policy) {
        policy.validateContext(context);
        List<T> taskDraftList = context.getTaskDraftList() == null
                ? Collections.emptyList() : new ArrayList<>(context.getTaskDraftList());
        Map<Integer, List<ScheduleShiftToolDemand>> shiftToolDemandMap = policy.snapshotShiftToolDemand(context);
        if (taskDraftList.isEmpty()
                && shiftToolDemandMap.isEmpty() && context.getTwoPhaseConsumptionMap().isEmpty()) {
            return;
        }
        if (context.getCurrentAvailableToolQty() == null) {
            context.setCurrentAvailableToolQty(context.getInitialAvailableToolQty());
        }
        Map<String, BigDecimal> runtimeStockMap = new java.util.HashMap<>(context.getInitialStockMap());
        boolean inventoryClosedLoopEnabled = policy.isInventoryClosedLoopEnabled(context);
        if (context.isTwoPhaseEnabled() && !inventoryClosedLoopEnabled) {
            throw new IllegalStateException("Two-phase scheduling requires inventory closed loop");
        }
        Map<Integer, List<T>> shiftTaskMap = taskDraftList.stream()
                .filter(Objects::nonNull)
                .filter(task -> !Boolean.TRUE.equals(task.getSourceExplainTask()))
                .collect(Collectors.groupingBy(task -> this.normalizeShiftOrder(task.getShiftOrder(),
                        context.getMaxShiftOrder()),
                        TreeMap::new, Collectors.toList()));
        ScheduleRecalcScope recalcScope = context.getRecalcScope() == null
                ? ScheduleRecalcScope.full() : context.getRecalcScope();
        int maxShiftOrder = this.resolveMaxShiftOrder(context, shiftTaskMap, shiftToolDemandMap);
        // 进度上报：本次需要分配的任务总数，与逐班分配循环使用同一过滤口径（排除来源解释任务及冻结班任务）。
        int totalAssignableCount = (int) taskDraftList.stream()
                .filter(Objects::nonNull)
                .filter(task -> !Boolean.TRUE.equals(task.getSourceExplainTask()))
                .filter(task -> !recalcScope.isFrozen(
                        this.normalizeShiftOrder(task.getShiftOrder(), context.getMaxShiftOrder())))
                .filter(policy::isMachineAssignmentRequired)
                .count();
        int assignedCount = 0;
        // 性能计时：总入口和批次号，逐班输出分段耗时
        long assignStartMs = System.currentTimeMillis();
        String batchNo = context.getBatchNo();
        for (int shiftOrder = 1; shiftOrder <= maxShiftOrder; shiftOrder++) {
            long shiftStartMs = System.currentTimeMillis();
            if (recalcScope.isFrozen(shiftOrder)) {
                List<T> frozenShiftTasks = context.isTwoPhaseEnabled()
                        ? this.resolveTwoPhaseShiftTasks(context, shiftOrder)
                        : shiftTaskMap.getOrDefault(shiftOrder, Collections.emptyList());
                policy.replayFrozenShift(context, shiftOrder, frozenShiftTasks, runtimeStockMap);
                this.clearTailQuotaReservations(context);
                policy.reportAssignProgress(context, assignedCount, totalAssignableCount);
                continue;
            }
            if (recalcScope.isRecalcStart(shiftOrder)) {
                BigDecimal calibratedToolQty = policy.applyRecalcBaseline(
                        context, shiftOrder, context.getCurrentAvailableToolQty(), runtimeStockMap);
                context.setCurrentAvailableToolQty(calibratedToolQty);
            }
            BigDecimal availableToolQtyBeforeShift = context.getCurrentAvailableToolQty();
            List<ScheduleShiftToolDemand> currentShiftDemandList = shiftToolDemandMap.getOrDefault(
                    shiftOrder, Collections.emptyList());
            // 分段计时：班次工装台账准备
            long prepareLedgerStartMs = System.currentTimeMillis();
            BigDecimal availableToolQtyBeforePlan = policy.prepareShiftToolLedger(context, shiftOrder,
                    availableToolQtyBeforeShift, currentShiftDemandList);
            context.setCurrentAvailableToolQty(availableToolQtyBeforePlan);
            long prepareLedgerMs = System.currentTimeMillis() - prepareLedgerStartMs;
            List<T> shiftTaskList = context.isTwoPhaseEnabled()
                    ? this.resolveTwoPhaseShiftTasks(context, shiftOrder)
                    : shiftTaskMap.getOrDefault(shiftOrder, Collections.emptyList());
            // 分段计时：班内计划量重算（两阶段含基础顺延准备）
            long recalcMs = 0L;
            if (context.isTwoPhaseEnabled()) {
                long recalcStartMs = System.currentTimeMillis();
                if (!shiftTaskList.isEmpty()) {
                    policy.recalculateShiftPlans(context, shiftTaskList, runtimeStockMap);
                }
                policy.prepareBaseCarryTasks(shiftOrder, shiftTaskList, context);
                recalcMs = System.currentTimeMillis() - recalcStartMs;
            }
            // 分段计时：分配主循环与班尾钩子
            int shiftTaskCount = shiftTaskList.size();
            long orderMs = 0L;
            long assignLoopMs = 0L;
            long idleFillMs = 0L;
            long closeInventoryMs = 0L;
            long slowTaskMs = 0L;
            int slowTaskCount = 0;
            if (!shiftTaskList.isEmpty()) {
                if (inventoryClosedLoopEnabled && !context.isTwoPhaseEnabled()) {
                    long recalcStartMs = System.currentTimeMillis();
                    policy.recalculateShiftPlans(context, shiftTaskList, runtimeStockMap);
                    recalcMs += System.currentTimeMillis() - recalcStartMs;
                }
                List<T> ledgerOrderedTaskList = new ArrayList<>(shiftTaskList);
                long orderStartMs = System.currentTimeMillis();
                policy.prepareTaskOrder(ledgerOrderedTaskList);
                policy.refineTaskOrderWithContext(context, ledgerOrderedTaskList);
                orderMs = System.currentTimeMillis() - orderStartMs;
                List<T> remainingTaskList = ledgerOrderedTaskList.stream()
                        .filter(policy::isMachineAssignmentRequired)
                        .collect(Collectors.toCollection(LinkedList::new));
                Map<T, Integer> ledgerOrderMap = new IdentityHashMap<>();
                for (int index = 0; index < ledgerOrderedTaskList.size(); index++) {
                    T task = ledgerOrderedTaskList.get(index);
                    if (task != null) {
                        ledgerOrderMap.put(task, index);
                    }
                }
                List<T> nonAssignedTaskList = ledgerOrderedTaskList.stream()
                        .filter(Objects::nonNull)
                        .filter(task -> !policy.isMachineAssignmentRequired(task))
                        .collect(Collectors.toCollection(LinkedList::new));
                long assignLoopStartMs = System.currentTimeMillis();
                int assignmentSequence = 0;
                while (!remainingTaskList.isEmpty()) {
                    long taskStartMs = System.currentTimeMillis();
                    T task = policy.selectNextTask(remainingTaskList, context, ++assignmentSequence);
                    while (!nonAssignedTaskList.isEmpty()
                            && this.resolveLedgerOrder(ledgerOrderMap, nonAssignedTaskList.get(0))
                            < this.resolveLedgerOrder(ledgerOrderMap, task)) {
                        policy.settleNonAssignedTaskToolLedger(context, nonAssignedTaskList.remove(0));
                    }
                    remainingTaskList.remove(task);
                    policy.assignSingleTask(task, context);
                    assignedCount++;
                    // 进度上报：每完成一个任务推进一次，由领域策略自行节流，避免高频写库。
                    policy.reportAssignProgress(context, assignedCount, totalAssignableCount);
                    if (context.isTwoPhaseEnabled()) {
                        policy.afterBaseAssignmentAttempt(context, task);
                    }
                    if (!policy.isMachineAssignmentRequired(task)) {
                        policy.settleNonAssignedTaskToolLedger(context, task);
                    }
                    // 分段计时：单任务从取队首到工装结算的完整耗时，超阈值输出慢任务
                    long taskElapsedMs = System.currentTimeMillis() - taskStartMs;
                    if (taskElapsedMs >= SLOW_TASK_LOG_THRESHOLD_MS) {
                        slowTaskCount++;
                        slowTaskMs += taskElapsedMs;
                        PERF_LOG.info("[SCHEDULE_PERF] 逐班机台分配慢任务 batchNo={}, shiftOrder={}, businessKey={}, ms={}",
                                batchNo, shiftOrder, task == null ? null : task.getBusinessKey(), taskElapsedMs);
                    }
                }
                while (!nonAssignedTaskList.isEmpty()) {
                    policy.settleNonAssignedTaskToolLedger(context, nonAssignedTaskList.remove(0));
                }
                assignLoopMs = System.currentTimeMillis() - assignLoopStartMs;
                // 分段计时：非两阶段班内闲置产能填充与顺位优化（两阶段统一在下方 2A/2B/阶段3 编排）
                long idleFillStartMs = System.currentTimeMillis();
                if (!context.isTwoPhaseEnabled()) {
                    policy.fillCurrentShiftIdleCapacity(shiftOrder, shiftTaskMap, context);
                    policy.optimizeShiftMachineChains(context, shiftOrder);
                }
                idleFillMs = System.currentTimeMillis() - idleFillStartMs;
                if (inventoryClosedLoopEnabled && !context.isTwoPhaseEnabled()) {
                    // 通过领域策略生命周期钩子关账，确保 TM/TC 在公共库存结算后执行各自的实际收尾确认。
                    long closeStartMs = System.currentTimeMillis();
                    policy.closeShiftInventory(context, shiftOrder, shiftTaskList, runtimeStockMap);
                    closeInventoryMs = System.currentTimeMillis() - closeStartMs;
                }
            }
            // 分段计时：两阶段 原行扩增(2A 1台机 -> 2B 其余规格) -> 备库新建行(2A 1台机 -> 2B 其余规格) -> 阶段3(后续需求合并) -> 顺序优化 -> 唯一关账
            long extraCreateMs = 0L;
            if (context.isTwoPhaseEnabled()) {
                // 空基础班也保留入口；新行成功必须先入链，再由后续阶段和唯一关账读取实际生产。
                long extraStartMs = System.currentTimeMillis();
                ScheduleExtraCreateEngine<C, T> extraCreateEngine = new ScheduleExtraCreateEngine<>();
                ScheduleExtraCreatePolicy<C, T> extraCreatePolicy = policy.extraCreatePolicy();
                if (!shiftTaskList.isEmpty()) {
                    policy.expandExtraInPlace(shiftOrder, shiftTaskList, context,
                            ScheduleTwoPhaseTaskOrder::isSingleDepthMachine);
                    policy.expandExtraInPlace(shiftOrder, shiftTaskList, context,
                            task -> !ScheduleTwoPhaseTaskOrder.isSingleDepthMachine(task));
                }
                extraCreateEngine.create(context, shiftOrder, extraCreatePolicy,
                        ScheduleTwoPhaseTaskOrder::isSingleDepthMachine);
                // 新行工作区发布会替换上下文任务对象；后续阶段和关账必须读取发布后的同一批任务。
                shiftTaskList = this.resolveTwoPhaseShiftTasks(context, shiftOrder);
                extraCreateEngine.create(context, shiftOrder, extraCreatePolicy,
                        task -> !ScheduleTwoPhaseTaskOrder.isSingleDepthMachine(task));
                shiftTaskList = this.resolveTwoPhaseShiftTasks(context, shiftOrder);
                if (!shiftTaskList.isEmpty()) {
                    policy.advanceExistingSpecsFutureDemand(shiftOrder, shiftTaskList, context);
                }
                policy.optimizeShiftMachineChains(context, shiftOrder);
                extraCreateMs = System.currentTimeMillis() - extraStartMs;
                // 活动需求独立于生产行，空班也必须扣需求并形成后班开库存。
                long closeStartMs = System.currentTimeMillis();
                policy.closeShiftInventory(context, shiftOrder, shiftTaskList, runtimeStockMap);
                closeInventoryMs += System.currentTimeMillis() - closeStartMs;
            }
            // 班末清空成型总余量预扣：预扣只在班内有效，残留会压低后续班次的可用额度。
            this.clearTailQuotaReservations(context);
            // 分段计时：班末台账清空与工装结算
            long ledgerTailStartMs = System.currentTimeMillis();
            policy.settleShiftToolLedger(context, shiftOrder, availableToolQtyBeforeShift,
                    shiftToolDemandMap.getOrDefault(shiftOrder + 1, Collections.emptyList()));
            long ledgerTailMs = System.currentTimeMillis() - ledgerTailStartMs;
            long shiftMs = System.currentTimeMillis() - shiftStartMs;
            // 进度上报：班次收尾补报一次，保证空班或全部未分配时进度条也能推进。
            policy.reportAssignProgress(context, assignedCount, totalAssignableCount);
            PERF_LOG.info("[SCHEDULE_PERF] 逐班机台分配分段耗时 batchNo={}, shiftOrder={}, taskCount={}, "
                            + "ledgerPrepare={}ms, recalc={}ms, order={}ms, assignLoop={}ms, idleFill={}ms, "
                            + "closeInventory={}ms, extraCreate={}ms, ledgerTail={}ms, shiftTotal={}ms, "
                            + "slowTaskCount={}, slowTaskMs={}ms",
                    batchNo, shiftOrder, shiftTaskCount, prepareLedgerMs, recalcMs, orderMs, assignLoopMs,
                    idleFillMs, closeInventoryMs, extraCreateMs, ledgerTailMs, shiftMs, slowTaskCount, slowTaskMs);
        }
        policy.finishAssignment(context);
        // 性能计时：逐班机台分配总耗时，与模板步骤耗时、逐班分段日志配合定位热点
        PERF_LOG.info("[SCHEDULE_PERF] 逐班机台分配总耗时 batchNo={}, maxShiftOrder={}, ms={}",
                batchNo, maxShiftOrder, System.currentTimeMillis() - assignStartMs);
    }

    /**
     * 清空成型总余量额度台账的班内预扣。
     *
     * @param context 排程上下文
     */
    private void clearTailQuotaReservations(C context) {
        Map<String, com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger> ledgerMap =
                context.getTailQuotaLedgerMap();
        if (ledgerMap == null || ledgerMap.isEmpty()) {
            return;
        }
        for (com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger ledger
                : ledgerMap.values()) {
            if (ledger != null) {
                ledger.clearReservations();
            }
        }
    }

    /**
     * 从当前上下文读取指定班次任务，兼容新行隔离工作区发布后的任务对象替换。
     *
     * @param context    当前排程上下文
     * @param shiftOrder 班次顺序
     * @return 不包含来源解释任务的班次可变副本列表
     */
    private List<T> resolveTwoPhaseShiftTasks(C context, int shiftOrder) {
        if (context.getTaskDraftList() == null) {
            return new ArrayList<>();
        }
        return context.getTaskDraftList().stream()
                .filter(Objects::nonNull)
                .filter(task -> !Boolean.TRUE.equals(task.getSourceExplainTask()))
                .filter(task -> this.normalizeShiftOrder(task.getShiftOrder(), context.getMaxShiftOrder())
                        == shiftOrder)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * 获取任务在本班账本事件中的稳定顺序。
     *
     * @param ledgerOrderMap 任务顺序映射
     * @param task 当前任务
     * @return 任务顺序，无法解析时返回最大值
     */
    private int resolveLedgerOrder(Map<T, Integer> ledgerOrderMap, T task) {
        return ledgerOrderMap.getOrDefault(task, Integer.MAX_VALUE);
    }

    /**
     * 解析本次排程需要处理的最后班次，保证停产或空班也能执行班次结算。
     *
     * @param context 排程上下文
     * @param shiftTaskMap 班次任务集合
     * @param shiftToolDemandMap 班次成型需求快照
     * @return 最后班次序号
     */
    private int resolveMaxShiftOrder(C context, Map<Integer, List<T>> shiftTaskMap,
                                     Map<Integer, List<ScheduleShiftToolDemand>> shiftToolDemandMap) {
        int configuredMaxShiftOrder = context.getMaxShiftOrder();
        if (configuredMaxShiftOrder > 0 && configuredMaxShiftOrder < Integer.MAX_VALUE) {
            return configuredMaxShiftOrder;
        }
        return Stream.concat(Stream.concat(shiftTaskMap.keySet().stream(),
                                shiftToolDemandMap.keySet().stream()),
                        context.getTwoPhaseConsumptionMap().keySet().stream())
                .filter(Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(0);
    }

    /**
     * 按产品稳定顺序重算当前班次计划量，并维护重算期间的产品库存游标。
     *
     * @param context 排程上下文
     * @param shiftTaskList 当前班次任务
     * @param runtimeStockMap 当前运行库存
     * @param policy 领域机台分配策略
     */
    public void recalculateShiftPlans(C context, List<T> shiftTaskList,
                                       Map<String, BigDecimal> runtimeStockMap,
                                       MachineAssignmentPolicy<C, T, P> policy) {
        if (shiftTaskList == null || shiftTaskList.isEmpty()) {
            return;
        }
        P planQtyStrategy = policy.resolvePlanQtyStrategy(context);
        Map<String, BigDecimal> planningStockMap = new java.util.HashMap<>(runtimeStockMap);
        Set<String> recalculatedProductCodeSet = new java.util.HashSet<>();
        // 原实现只对流排序，不改变班次任务原列表；保留原列表顺序，避免影响后续补量和关账遍历。
        List<T> sortedTaskList = new ArrayList<>(shiftTaskList);
        policy.sortRecalculationTasks(sortedTaskList);
        policy.beforeRecalculateShiftPlans(context, sortedTaskList, runtimeStockMap);
        sortedTaskList.stream()
                .filter(Objects::nonNull)
                .forEach(task -> {
                    String productCode = policy.getProductCode(task);
                    if (this.isBlank(productCode)) {
                        return;
                    }
                    BigDecimal fallbackOpeningStock = (context != null && context.getRecalcScope() != null
                            && context.getRecalcScope().isRecalcStart(task.getShiftOrder()))
                            ? BigDecimal.ZERO
                            : this.nvl(task.getRollingStockQty());
                    BigDecimal openingStock = planningStockMap.getOrDefault(productCode, fallbackOpeningStock);
                    runtimeStockMap.putIfAbsent(productCode, openingStock);
                    task.setRollingStockQty(openingStock);
                    policy.beforeRecalculateTaskPlanQty(context, task, openingStock);
                    if (this.isNotBlank(task.getUnplannedReasonCode())) {
                        return;
                    }
                    if (policy.isPresetPlanTask(task)) {
                        planningStockMap.put(productCode, openingStock.add(this.nvl(task.getPlanQty()))
                                .subtract(this.nvl(task.getCurrentShiftDemandQty())).max(BigDecimal.ZERO));
                        return;
                    }
                    if (!recalculatedProductCodeSet.add(productCode)) {
                        this.clearDuplicateProductShiftPlan(task, openingStock);
                        return;
                    }
                    task.setPlanQty(null);
                    policy.recalculateTaskPlanQty(context, task, planQtyStrategy);
                    planningStockMap.put(productCode, this.nvl(task.getPlanStockQty()));
                });
    }

    /**
     * 使用本班实际承接量关账，生成产品库存和班次短缺台账。
     *
     * @param context 排程上下文
     * @param shiftOrder 当前班次
     * @param shiftTaskList 当前班次任务
     * @param runtimeStockMap 当前运行库存
     * @param policy 领域机台分配策略
     */
    public void closeShiftInventory(C context, Integer shiftOrder, List<T> shiftTaskList,
                                     Map<String, BigDecimal> runtimeStockMap,
                                     MachineAssignmentPolicy<C, T, P> policy) {
        Map<String, BigDecimal> demandQtyMap = shiftTaskList.stream()
                .filter(Objects::nonNull)
                .filter(task -> this.isNotBlank(policy.getProductCode(task)))
                .collect(Collectors.groupingBy(policy::getProductCode, java.util.LinkedHashMap::new,
                        Collectors.reducing(BigDecimal.ZERO,
                                task -> this.nvl(task.getCurrentShiftDemandQty()), BigDecimal::max)));
        if (context.isTwoPhaseEnabled()) {
            demandQtyMap = new LinkedHashMap<>(context.getTwoPhaseConsumptionMap()
                    .getOrDefault(shiftOrder, Collections.emptyMap()));
        }
        Map<String, BigDecimal> assignedQtyMap = context.getTaskChainGroup().values().stream()
                .filter(Objects::nonNull)
                .flatMap(chain -> chain.toList().stream())
                .map(ScheduleTaskNode::getTask)
                .filter(Objects::nonNull)
                .filter(task -> Objects.equals(this.normalizeShiftOrder(task.getShiftOrder(),
                                context.getMaxShiftOrder()), shiftOrder))
                .filter(task -> this.isNotBlank(policy.getProductCode(task)))
                .collect(Collectors.groupingBy(policy::getProductCode, java.util.LinkedHashMap::new,
                        Collectors.reducing(BigDecimal.ZERO,
                                task -> this.nvl(task.getPlanQty()), BigDecimal::add)));
        Set<String> productCodeSet = new java.util.LinkedHashSet<>(demandQtyMap.keySet());
        productCodeSet.addAll(assignedQtyMap.keySet());
        shiftTaskList.stream()
                .filter(Objects::nonNull)
                .map(policy::getProductCode)
                .filter(this::isNotBlank)
                .forEach(productCodeSet::add);
        for (String productCode : productCodeSet) {
            BigDecimal rawBalance = runtimeStockMap.getOrDefault(productCode, BigDecimal.ZERO)
                    .add(assignedQtyMap.getOrDefault(productCode, BigDecimal.ZERO))
                    .subtract(demandQtyMap.getOrDefault(productCode, BigDecimal.ZERO));
            BigDecimal shortageQty = rawBalance.min(BigDecimal.ZERO).abs();
            BigDecimal availableStockQty = rawBalance.max(BigDecimal.ZERO);
            runtimeStockMap.put(productCode, availableStockQty);
            context.getProductShiftShortageMap().put(productCode + "|" + shiftOrder, shortageQty);
            shiftTaskList.stream()
                    .filter(task -> Objects.equals(productCode, policy.getProductCode(task)))
                    .forEach(task -> task.setPlanStockQty(availableStockQty));
        }
        context.setRemainingStockMap(new java.util.HashMap<>(runtimeStockMap));
    }

    /**
     * 将班次序号规范化到 [1, maxShiftOrder] 范围内。
     */
    private Integer normalizeShiftOrder(Integer shiftOrder, int maxShiftOrder) {
        if (shiftOrder == null || shiftOrder < 1) {
            return 1;
        }
        int normalizedMaxShiftOrder = maxShiftOrder < 1 ? Integer.MAX_VALUE : maxShiftOrder;
        return Math.min(shiftOrder, normalizedMaxShiftOrder);
    }

    /** 判断字符串是否非空白。 */
    private boolean isNotBlank(String value) {
        return !this.isBlank(value);
    }

    /**
     * 判断任务是否需要参与机台分配。
     *
     * @param task 待排程任务
     * @return 需要选机分配返回 true
     */
    public boolean isMachineAssignmentRequired(T task) {
        return task != null && (this.nvl(task.getPlanQty()).compareTo(BigDecimal.ZERO) > 0
                || this.nvl(task.getToolOverflowQty()).compareTo(BigDecimal.ZERO) > 0)
                && !Boolean.TRUE.equals(task.getDispatchBlocked())
                && task.getSettlementMode() != ScheduleSettlementMode.RETAINED_FACT
                && this.isBlank(task.getUnplannedReasonCode());
    }

    /**
     * 清理同班重复产品任务的旧计划与库存覆盖判定状态。
     *
     * @param task         同班重复任务
     * @param openingStock 班初可用库存
     */
    public void clearDuplicateProductShiftPlan(T task, BigDecimal openingStock) {
        // 同班重复任务不重新计算覆盖规则，清除旧判定避免后续解释沿用过期状态。
        task.setStockCoverageStockGapQty(null);
        task.setStockCoverageCovered(null);
        task.setTwoShiftStockCovered(null);
        task.setPreLossPlanQty(BigDecimal.ZERO);
        task.setLossAddQty(BigDecimal.ZERO);
        task.setPlanQtyBeforeToolLimit(BigDecimal.ZERO);
        task.setPlanQty(BigDecimal.ZERO);
        task.setPlanStockQty(openingStock);
    }

    /**
     * 从原数量中扣减指定数量（最小归零）。
     *
     * @param value       原数量
     * @param deductedQty 扣减数量
     * @return 扣减后的非负数量，原值为 null 时返回 null
     */
    public BigDecimal deductQty(BigDecimal value, BigDecimal deductedQty) {
        return value == null ? null : value.subtract(this.nvl(deductedQty)).max(BigDecimal.ZERO);
    }

    /**
     * 根据产能溢出和工装溢出情况解析顺延来源类型标签。
     *
     * @param capacityOverflowQty 产能溢出量
     * @param toolOverflowQty     工装溢出量
     * @param capacitySource      产能溢出标识
     * @param toolSource          工装溢出标识
     * @return 顺延来源类型文本
     */
    public String resolveCarryoverSourceType(BigDecimal capacityOverflowQty, BigDecimal toolOverflowQty,
                                              String capacitySource, String toolSource) {
        boolean capacityOverflow = this.nvl(capacityOverflowQty).compareTo(BigDecimal.ZERO) > 0;
        boolean toolOverflow = this.nvl(toolOverflowQty).compareTo(BigDecimal.ZERO) > 0;
        if (capacityOverflow && toolOverflow) {
            return capacitySource + "," + toolSource;
        }
        return toolOverflow ? toolSource : capacitySource;
    }

    /**
     * 从候选机台证据映射中读取 BigDecimal 字段，缺失或非数值时返回 0。
     *
     * @param evidence 证据映射
     * @param key      字段键
     * @return BigDecimal 数值
     */
    public BigDecimal getCandidateEvidenceDecimal(Map<String, Object> evidence, String key) {
        Object value = evidence.get(key);
        return value instanceof BigDecimal ? (BigDecimal) value : BigDecimal.ZERO;
    }

    /**
     * 规范化业务键片段，保留可读前缀并附加哈希后缀保证唯一性。
     *
     * @param value 原始业务值
     * @return 规范化后的业务键片段
     */
    public String normalizeBusinessKeyToken(String value) {
        if (this.isBlank(value)) {
            return null;
        }
        String normalized = value.trim().replaceAll("[^A-Za-z0-9]", "_");
        String prefix = normalized.length() > 24 ? normalized.substring(0, 24) : normalized;
        return prefix + "_" + Integer.toHexString(value.hashCode());
    }

    /**
     * 将机台产能拆分结果回写到任务对象。
     *
     * @param task           当前任务
     * @param beforeAssignQty 分配前计划量
     * @param assignedQty    实际分配计划量
     * @param remainCapacity 机台分配后剩余产能
     * @param machineSpeed   机台生产速度
     * @param splitDesc      拆分计算说明
     */
    public void applyCapacitySplitResult(T task, BigDecimal beforeAssignQty, BigDecimal assignedQty,
                                         BigDecimal remainCapacity, BigDecimal machineSpeed, String splitDesc) {
        task.setPlanQty(assignedQty);
        task.setMachineRemainCapacity(remainCapacity);
        task.setMachineSpeed(machineSpeed);
        task.setCapacityAdjustQty(this.nvl(task.getCapacityAdjustQty())
                .add(assignedQty.subtract(this.nvl(beforeAssignQty))));
        task.setCalcFormulaDesc(this.appendFormulaDesc(task.getCalcFormulaDesc(), splitDesc));
    }

    /**
     * 向已有计算公式说明追加新步骤（自动去重）。
     *
     * @param current  当前公式说明
     * @param addition 新增步骤说明
     * @return 拼接后的公式说明
     */
    public String appendFormulaDesc(String current, String addition) {
        if (this.isBlank(current)) {
            return addition;
        }
        return current.contains(addition) ? current : current + "->" + addition;
    }

    /**
     * 按机台编码从候选机台列表中查找对应候选对象。
     *
     * @param candidates  候选机台列表
     * @param machineCode 机台编码
     * @return 匹配的候选机台，未找到返回 null
     */
    public <M extends ScheduleMachineCandidateModel> M findCandidateByMachineCode(List<M> candidates,
                                                                                String machineCode) {
        if (candidates == null || candidates.isEmpty() || this.isBlank(machineCode)) {
            return null;
        }
        return candidates.stream().filter(candidate -> machineCode.equals(candidate.getMachineCode()))
                .findFirst().orElse(null);
    }

    /**
     * 判断非空集合中是否包含指定非空白字符串。
     *
     * @param values 字符串集合
     * @param value  待检查字符串
     * @return 包含返回 true
     */
    public boolean contains(Set<String> values, String value) {
        return values != null && !this.isBlank(value) && values.contains(value);
    }

    /**
     * 判断前后两个胶料编码是否发生换胶。
     *
     * @param previousGlueCode 前序胶料编码
     * @param currentGlueCode  当前胶料编码
     * @return 均非空白且不一致时返回 true
     */
    public boolean isGlueSwitch(String previousGlueCode, String currentGlueCode) {
        return !this.isBlank(previousGlueCode) && !this.isBlank(currentGlueCode)
                && !Objects.equals(previousGlueCode.trim(), currentGlueCode.trim());
    }

    /**
     * 解析任务在候选机台对应班次的检修时长（小时）。
     *
     * @param task          当前任务
     * @param candidate     候选机台
     * @param maxShiftOrder 最大排程班次
     * @return 检修时长（小时）
     */
    public <M extends ScheduleMachineCandidateModel> BigDecimal resolveMaintenanceHours(T task, M candidate,
                                                                                        int maxShiftOrder) {
        Map<Integer, BigDecimal> hoursByShift = candidate.getMaintenanceHoursByShift();
        if (hoursByShift != null && !hoursByShift.isEmpty()) {
            int shiftOrder = task.getShiftOrder() == null || task.getShiftOrder() < 1
                    ? 1 : Math.min(task.getShiftOrder(), maxShiftOrder);
            return this.nvl(hoursByShift.get(shiftOrder));
        }
        return this.nvl(candidate.getMaintenanceHours());
    }

    /** 空值转零。 */
    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 判断字符串是否为空白。 */
    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
