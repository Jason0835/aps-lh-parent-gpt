package com.zlt.aps.common.engine.schedule.engine;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.exception.ServiceException;
import com.zlt.aps.common.engine.schedule.*;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleToolLedgerSnapshot;
import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.springframework.beans.BeanUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * TM/TC 自动排程公共运行态上下文模型。
 *
 * <p>该模型不落库，只统一两侧步骤服务共享的数据总线；产品差异通过领域上下文和边界模型承载。</p>
 */
@Data
public abstract class ScheduleContextModel<T extends ScheduleTaskDraftModel,
        S extends ScheduleSnapshotBuildResultModel, R extends ScheduleRuleTrace,
        F extends ScheduleInventoryForecast, M extends ScheduleMachineCandidateModel>
        implements InventoryPredictionContext<F>,
        PlanCalculationContext<T, F, SchedulePlanTaskGroup<T>>,
        TaskChainContextAccess<T>, MachineAssignmentContext<T> {

    /**
     * 工厂编码。
     */
    protected String factoryCode;
    /** 本次排程批次号。 */
    protected String batchNo;
    /**
     * 本次排程的重算范围，默认整批重算（起始班为 1）。
     */
    protected ScheduleRecalcScope recalcScope = ScheduleRecalcScope.full();
    /**
     * 内部流水线模式；仅自动排程入口显式启用，人工和滚动默认关闭。
     */
    protected boolean twoPhaseEnabled;
    /**
     * 任务链起止时间延迟终算模式；仅自动排程入口与两阶段开关同点显式启用。
     * 启用后链变更只维护换型资源字段，起止时间由分配结束后的统一终算写入；
     * 人工和滚动上下文保持缺省关闭，链变更即时重算时间。
     */
    protected boolean chainTimeDeferred;
    /**
     * 基础轮独立供应时长排序模式，不更改全局策略。
     */
    protected String twoPhaseBaseSortMode;
    /**
     * 当前两阶段执行阶段，用于运行快照与排序作用域。
     */
    protected String twoPhasePhase;
    /**
     * 活动需求消费快照；不随生产任务前移、删除或复制变化。
     */
    protected Map<Integer, Map<String, BigDecimal>> twoPhaseConsumptionMap = new LinkedHashMap<>();
    /**
     * 空班也生成的逐班关账证据，最终解释按物料关联查询。
     */
    protected List<Map<String, Object>> twoPhaseShiftCloseEvidence = new ArrayList<>();
    /**
     * 基础残量与后班原生量的同源吸收账本。
     */
    protected ScheduleTwoPhaseCarryLedger<T> twoPhaseCarryLedger = new ScheduleTwoPhaseCarryLedger<>();
    /**
     * 按原基础额度保存阶段事件，零生产/后班失败意图也可在最终解释查询。
     */
    protected Map<String, List<Map<String, Object>>> twoPhaseTaskEvents = new LinkedHashMap<>();
    /** 排程运行链路追踪 ID。 */
    protected String traceId;
    /** 参数为空消息工厂，保持领域国际化消息在使用时读取。 */
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    private final Supplier<String> paramEmptyMessageSupplier;
    /** 批次过程日志缓冲器。 */
    protected ScheduleProcessTraceBuffer processTraceBuffer = new ScheduleProcessTraceBuffer();
    /** 排程基准日期。 */
    protected LocalDate scheduleDate;
    /** 操作人账号。 */
    protected String operator;
    /** 工厂系统排程参数映射，键为参数编码。 */
    protected Map<String, ScheduleParamValueModel> paramMap = new HashMap<>();
    /**
     * 本批次固定使用的收尾后起排班次参数快照。
     */
    protected SchedulePostTailShiftParameter postTailShiftParameter;
    /**
     * 按工序产品保存的实际收尾确认状态。
     */
    protected Map<String, SchedulePostTailCloseOutState> postTailCloseOutStateMap = new LinkedHashMap<>();
    /** 排程日期为空消息工厂，保持领域国际化消息在使用时读取。 */
    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    private final Supplier<String> scheduleDateEmptyMessageSupplier;
    /** 最大班次配置。 */
    @EqualsAndHashCode.Exclude
    private final int maxShiftOrder;
    /** 待排程任务草稿列表。 */
    protected List<T> taskDraftList = new ArrayList<>();
    /** 原始加载的任务草稿列表（未经拆分或顺延复制）。 */
    protected List<T> sourceTaskDraftList = new ArrayList<>();
    /** 计划任务组映射，键为组标识。 */
    protected Map<String, SchedulePlanTaskGroup<T>> planTaskGroupMap = new LinkedHashMap<>();
    /** 按机台与班次组织的双向任务链容器。 */
    protected MachineShiftTaskChain<T> taskChainGroup = new MachineShiftTaskChain<>();
    /** 任务 ID 到任务链节点的索引映射。 */
    protected Map<String, ScheduleTaskNode<T>> taskNodeIndex = new HashMap<>();
    /** 任务解释快照映射，键为任务业务键或任务标识。 */
    protected Map<String, S> snapshotMap = new HashMap<>();
    /** 任务规则轨迹映射，键为任务标识。 */
    protected Map<String, R> ruleTraceMap = new HashMap<>();
    /** 过程日志规则轨迹游标映射。 */
    protected Map<String, Integer> processRuleTraceCursorMap = new HashMap<>();
    /** 当前正在执行的排程步骤名称。 */
    protected String currentProcessStep;
    /** 已完成的排程步骤名称列表。 */
    protected List<String> completedProcessSteps = new ArrayList<>();
    /** 本次异步自动排程任务编号。 */
    protected String taskId;
    /** 排程质量与统计摘要映射。 */
    protected Map<String, Object> qualitySummary = new LinkedHashMap<>();
    /** 产品库存预测快照映射，键为产品编码。 */
    protected Map<String, F> stockForecastMap = new HashMap<>();
    /** 加载阶段获取的前日六点净库存。 */
    protected Map<String, BigDecimal> sixClockStockSnapshot;
    /** 加载阶段基于施工基础资料计算的首班需求。 */
    protected Map<String, BigDecimal> firstShiftDemandSnapshot;
    /**
     * 本次排程加载的产品卷曲长度快照。
     */
    protected Map<String, BigDecimal> curlLengthMap = new HashMap<>();
    /** 用于库存预测和工装占用的产品集合，与可排任务集合严格分离。 */
    protected Set<String> inventoryProductCodeSet = new LinkedHashSet<>();
    /** 各产品当前剩余可用库存映射，键为产品编码。 */
    protected Map<String, BigDecimal> remainingStockMap = new HashMap<>();
    /** 各产品初始可用库存映射，键为产品编码。 */
    protected Map<String, BigDecimal> initialStockMap = new HashMap<>();
    /** 按产品与班次记录的供料缺口映射。 */
    protected Map<String, BigDecimal> productShiftShortageMap = new LinkedHashMap<>();
    /** 本次排程加载的候选机台列表。 */
    protected List<M> machineCandidateList = new ArrayList<>();
    /** 工厂已配置口型板关系的口型板编码集合。 */
    protected Set<String> configuredMouthPlateCodeSet = new HashSet<>();
    /** 工厂已配置机台关系的胶料编码集合。 */
    protected Set<String> configuredGlueCodeSet = new HashSet<>();
    /**
     * 兼容旧流程的实验规格映射；当前 TM/TC 任务按成型计划来源行字段直接判断。
     */
    protected Map<String, ScheduleExperimentSpecInfoModel> experimentSpecInfoMap = new LinkedHashMap<>();
    /** 班初初始可用工装数量。 */
    protected BigDecimal initialAvailableToolQty;
    /** 当前实时剩余可用工装数量。 */
    protected BigDecimal currentAvailableToolQty;
    /** 工装台账占用与释放快照映射。 */
    protected Map<String, ScheduleToolLedgerSnapshot> toolLedgerSnapshotMap = new LinkedHashMap<>();
    /**
     * 当日成型总余量额度台账，按「工厂|排程日期|产品|单位长度」分桶。
     *
     * <p>来源未配置成型余量时该映射为空，全链路保持既有行为。</p>
     */
    protected Map<String, ScheduleTailQuotaLedger> tailQuotaLedgerMap = new LinkedHashMap<>();
    /**
     * 成型总余量台账是否已初始化，避免两阶段工作区重入时重复初始化。
     */
    protected boolean tailQuotaPrepared;
    /** 已完成当班成型释放的班次+产品键，避免同一产品重复释放。 */
    protected Set<String> settledToolDemandKeySet = new HashSet<>();
    /** 全局工装账本递增序号。 */
    protected Integer toolLedgerSequence = 0;
    /** 小料/小药胶料编码集合。 */
    protected Set<String> smallGlueCodeSet = new HashSet<>();
    /** 小料/小药胶料到指定机台的映射。 */
    protected Map<String, String> smallGlueMachineMap = new HashMap<>();
    /** 本次排程使用的胶料组合顺序只读快照。 */
    protected Map<String, Long> glueCombinedOrderMap = Collections.emptyMap();
    /** 排程进度监听器。 */
    protected ScheduleProgressListener progressListener;
    /** 排程落库结果汇总模型。 */
    protected SchedulePersistResultModel persistResult;
    /** 任务选机候选跟踪映射，键为任务标识。 */
    protected Map<String, List<M>> candidateTraceMap = new HashMap<>();
    /** 各班次可用生产时长映射（小时），键为班次序号。 */
    protected Map<Integer, BigDecimal> shiftHoursMap = new HashMap<>();
    /** 已启用的开班班次序号集合。 */
    protected Set<Integer> startupShiftOrderSet = new HashSet<>();
    /** 工作日历停产的班次序号集合。 */
    protected Set<Integer> workCalendarStoppedShiftOrderSet = new HashSet<>();
    /** 工作日历停产班次的证据详情映射，键为班次序号。 */
    protected Map<Integer, Map<String, Object>> workCalendarStoppedShiftEvidenceMap = new LinkedHashMap<>();
    /** 当日停机班次的证据详情映射，键为班次序号。 */
    protected Map<Integer, Map<String, Object>> currentDayShutdownEvidenceMap = new LinkedHashMap<>();
    /** 各排程班次的物理起止时间窗口映射，键为班次序号。 */
    protected Map<Integer, ScheduleShiftTimeWindowModel> shiftTimeWindowMap = new HashMap<>();
    /**
     * 当前来源日期轴CLASS1至CLASS8的成型日历快照；缺失不视为开放。
     */
    protected Map<Integer, Boolean> extraCreateFormingCalendarOpenMap = new LinkedHashMap<>();
    /**
     * 成型日历明确配置为停产的逻辑班次集合（与远端未维护日历行区分）。
     */
    protected Set<Integer> formingCalendarExplicitClosedShiftSet = new LinkedHashSet<>();
    /**
     * 是否已显式冻结成型日历停产班次集合（区分“全开无停产”与“未初始化”）。
     */
    protected boolean formingCalendarExplicitClosedInitialized;
    /** 成型需求为空时的国际化提示信息。 */
    protected String emptyFormingTaskMessage;
    /** 延后按最终展示顺序渲染的任务过程日志列表。 */
    protected List<ScheduleTaskProcessLogEntry> deferredTaskProcessLogList = new ArrayList<>();
    /** 延后任务过程日志递增序号。 */
    protected Long deferredTaskProcessLogSequence = 0L;
    /** 工艺损耗率规则列表。 */
    protected List<ScheduleLossRuleModel> lossRuleList = new ArrayList<>();
    /** 排程异常与诊断问题收集器。 */
    protected ScheduleIssueCollector issueCollector = new ScheduleIssueCollector();
    /** 各机台继承的前班尾任务前驱信息映射，键为机台编码。 */
    protected Map<String, ScheduleTaskPredecessorModel> machinePredecessorMap = new HashMap<>();
    /**
     * 前一排程日早班形成的产品机台初始绑定，键为工序产品编码，值为机台编码。
     */
    protected Map<String, String> previousDayProductMachineBindingMap = new LinkedHashMap<>();
    /**
     * 本次排程运行中产品机台绑定的变更历史，键为产品编码，内层键为实际生产班次。
     * 绑定解析时只读取不晚于目标班次的最近一次成功排产记录。
     */
    protected Map<String, NavigableMap<Integer, String>> productMachineBindingHistoryMap = new LinkedHashMap<>();
    /**
     * 同日单机停机换机凭证映射，键为产品编码，内层键为发生换机的班次序号。
     */
    protected Map<String, NavigableMap<Integer, ScheduleShutdownHandoverRecord>> shutdownMachineHandoverMap =
            new LinkedHashMap<>();
    /**
     * 排序重放快照轮次序号；只存在于本次运行上下文，不落库。
     */
    protected long sortSnapshotRoundSequence;

    /**
     * 创建公共排程上下文并初始化领域差异配置。
     *
     * @param maxShiftOrder 最大支持班次
     * @param paramEmptyMessageSupplier 参数为空消息工厂
     * @param scheduleDateEmptyMessageSupplier 排程日期为空消息工厂
     */
    protected ScheduleContextModel(int maxShiftOrder, Supplier<String> paramEmptyMessageSupplier,
                                   Supplier<String> scheduleDateEmptyMessageSupplier) {
        this.paramEmptyMessageSupplier = Objects.requireNonNull(paramEmptyMessageSupplier,
                "参数为空消息工厂不能为空");
        this.scheduleDateEmptyMessageSupplier = Objects.requireNonNull(scheduleDateEmptyMessageSupplier,
                "排程日期为空消息工厂不能为空");
        this.maxShiftOrder = maxShiftOrder;
    }

    /**
     * 将本次排程中可变运行态复制到同类型工作区，所有任务链节点和组对象均重连到工作区任务。
     *
     * @param target         同模块新建的工作区上下文
     * @param taskCopier     领域任务复制器
     * @param machineCopier  领域机台候选复制器
     * @param snapshotCopier 快照复制器
     * @param traceCopier    规则轨迹复制器
     * @param forecastCopier 库存预测复制器
     * @throws IllegalArgumentException 目标上下文为空时抛出
     */
    public void copyWorkspaceStateTo(ScheduleContextModel<T, S, R, F, M> target,
                                     Function<T, T> taskCopier,
                                     Function<M, M> machineCopier,
                                     Function<S, S> snapshotCopier,
                                     Function<R, R> traceCopier,
                                     Function<F, F> forecastCopier) {
        this.copyWorkspaceStateTo(target, taskCopier, machineCopier, snapshotCopier, traceCopier, forecastCopier, true);
    }

    /**
     * 将本次排程中可变运行态复制到同类型工作区，可选择是否复制解释证据类集合。
     *
     * <p>备库试算的失败副本会被直接丢弃，其规则轨迹和解释快照不会被任何下游读取；
     * 这类副本可以跳过证据集合的深拷贝，只复制判定所需的运行态，避免每次试算都复制整份解释证据。</p>
     *
     * @param target         同模块新建的工作区上下文
     * @param taskCopier     领域任务复制器
     * @param machineCopier  领域机台候选复制器
     * @param snapshotCopier 快照复制器
     * @param traceCopier    规则轨迹复制器
     * @param forecastCopier 库存预测复制器
     * @param copyEvidence   是否深拷贝解释快照与规则轨迹
     * @throws IllegalArgumentException 目标上下文为空时抛出
     */
    public void copyWorkspaceStateTo(ScheduleContextModel<T, S, R, F, M> target,
                                     Function<T, T> taskCopier,
                                     Function<M, M> machineCopier,
                                     Function<S, S> snapshotCopier,
                                     Function<R, R> traceCopier,
                                     Function<F, F> forecastCopier,
                                     boolean copyEvidence) {
        if (target == null) {
            throw new IllegalArgumentException("排程工作区上下文不能为空");
        }
        IdentityHashMap<T, T> taskCopyMap = new IdentityHashMap<>();
        Function<T, T> copyTask = task -> task == null ? null
                : taskCopyMap.computeIfAbsent(task, taskCopier);
        IdentityHashMap<M, M> machineCopyMap = new IdentityHashMap<>();
        Function<M, M> copyMachine = machine -> machine == null ? null
                : machineCopyMap.computeIfAbsent(machine, machineCopier);

        target.setTaskDraftList(ScheduleWorkspaceCopyUtils.copyList(this.taskDraftList, copyTask));
        target.setSourceTaskDraftList(ScheduleWorkspaceCopyUtils.copyList(this.sourceTaskDraftList, copyTask));
        target.setPlanTaskGroupMap(this.planTaskGroupMap.entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getKey, entry -> this.copyPlanTaskGroup(entry.getValue(), copyTask),
                (left, right) -> right, LinkedHashMap::new)));
        target.setTaskChainGroup(this.taskChainGroup.copy(copyTask,
                new ScheduleOperationContext(this.operator, "EXTRA_CREATE_WORKSPACE_COPY", this.traceId)));
        Map<String, ScheduleTaskNode<T>> copiedNodeIndex = new HashMap<>();
        target.getTaskChainGroup().values().stream().flatMap(chain -> chain.toList().stream())
                .filter(Objects::nonNull)
                .forEach(node -> copiedNodeIndex.put(node.getTaskId(), node));
        target.setTaskNodeIndex(copiedNodeIndex);
        // 解释证据（快照、规则轨迹）体积随任务数与规则命中数增长，且试算失败副本不会被下游读取，
        // 因此试算副本跳过这两项的深拷贝；其余运行态（任务、链、账本、候选、库存预测、参数）仍完整复制。
        if (copyEvidence) {
            target.setSnapshotMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.snapshotMap, snapshotCopier));
            target.setRuleTraceMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.ruleTraceMap, traceCopier));
        }
        target.setProcessRuleTraceCursorMap(ScheduleWorkspaceCopyUtils.copyMap(this.processRuleTraceCursorMap));
        target.setCandidateTraceMap(this.candidateTraceMap.entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getKey,
                entry -> ScheduleWorkspaceCopyUtils.copyList(entry.getValue(), copyMachine),
                (left, right) -> right, HashMap::new)));
        target.setMachineCandidateList(ScheduleWorkspaceCopyUtils.copyList(this.machineCandidateList, copyMachine));
        target.setStockForecastMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.stockForecastMap, forecastCopier));
        target.setSixClockStockSnapshot(ScheduleWorkspaceCopyUtils.copyMap(this.sixClockStockSnapshot));
        target.setFirstShiftDemandSnapshot(ScheduleWorkspaceCopyUtils.copyMap(this.firstShiftDemandSnapshot));
        target.setCurlLengthMap(ScheduleWorkspaceCopyUtils.copyMap(this.curlLengthMap));
        target.setParamMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.paramMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, ScheduleParamValueModel.class)));
        target.getParamMap().values().stream().filter(Objects::nonNull)
                .forEach(value -> value.setConfiguredValues(new ArrayList<>(value.getConfiguredValues() == null
                        ? Collections.emptyList() : value.getConfiguredValues())));
        target.setTwoPhaseConsumptionMap(this.twoPhaseConsumptionMap.entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getKey, entry -> new LinkedHashMap<>(entry.getValue()),
                (left, right) -> right, LinkedHashMap::new)));
        target.setTwoPhaseShiftCloseEvidence(this.twoPhaseShiftCloseEvidence.stream()
                .map(ScheduleWorkspaceCopyUtils::copyEvidenceMap).collect(Collectors.toCollection(ArrayList::new)));
        target.setTwoPhaseTaskEvents(this.twoPhaseTaskEvents.entrySet().stream().collect(Collectors.toMap(
                Map.Entry::getKey,
                entry -> entry.getValue().stream().map(ScheduleWorkspaceCopyUtils::copyEvidenceMap)
                        .collect(Collectors.toCollection(ArrayList::new)),
                (left, right) -> right, LinkedHashMap::new)));
        target.setTwoPhaseCarryLedger(this.twoPhaseCarryLedger.copy(copyTask));
        target.setQualitySummary(ScheduleWorkspaceCopyUtils.copyEvidenceMap(this.qualitySummary));
        target.setInventoryProductCodeSet(ScheduleWorkspaceCopyUtils.copySet(this.inventoryProductCodeSet));
        target.setRemainingStockMap(ScheduleWorkspaceCopyUtils.copyMap(this.remainingStockMap));
        target.setInitialStockMap(ScheduleWorkspaceCopyUtils.copyMap(this.initialStockMap));
        target.setProductShiftShortageMap(ScheduleWorkspaceCopyUtils.copyMap(this.productShiftShortageMap));
        target.setConfiguredMouthPlateCodeSet(ScheduleWorkspaceCopyUtils.copySet(this.configuredMouthPlateCodeSet));
        target.setConfiguredGlueCodeSet(ScheduleWorkspaceCopyUtils.copySet(this.configuredGlueCodeSet));
        target.setExperimentSpecInfoMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.experimentSpecInfoMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, value.getClass())));
        target.setToolLedgerSnapshotMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.toolLedgerSnapshotMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, value.getClass())));
        // 额度台账必须深拷贝值，copyMap 是浅拷贝会让工作区扣减污染主台账；幂等标记同步复制，
        // 否则两阶段工作区重入会把已扣减的额度冲回总余量。
        target.setTailQuotaLedgerMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.tailQuotaLedgerMap,
                ScheduleTailQuotaLedger::copy));
        target.setTailQuotaPrepared(this.tailQuotaPrepared);
        target.setSettledToolDemandKeySet(ScheduleWorkspaceCopyUtils.copySet(this.settledToolDemandKeySet));
        target.setSmallGlueCodeSet(ScheduleWorkspaceCopyUtils.copySet(this.smallGlueCodeSet));
        target.setSmallGlueMachineMap(ScheduleWorkspaceCopyUtils.copyMap(this.smallGlueMachineMap));
        target.setGlueCombinedOrderMap(new LinkedHashMap<>(this.glueCombinedOrderMap));
        target.setShiftHoursMap(ScheduleWorkspaceCopyUtils.copyMap(this.shiftHoursMap));
        target.setExtraCreateFormingCalendarOpenMap(
                ScheduleWorkspaceCopyUtils.copyMap(this.extraCreateFormingCalendarOpenMap));
        target.setFormingCalendarExplicitClosedShiftSet(
                ScheduleWorkspaceCopyUtils.copySet(this.formingCalendarExplicitClosedShiftSet));
        target.setFormingCalendarExplicitClosedInitialized(this.formingCalendarExplicitClosedInitialized);
        target.setCompletedProcessSteps(new ArrayList<>(this.completedProcessSteps));
        target.setStartupShiftOrderSet(ScheduleWorkspaceCopyUtils.copySet(this.startupShiftOrderSet));
        target.setWorkCalendarStoppedShiftOrderSet(
                ScheduleWorkspaceCopyUtils.copySet(this.workCalendarStoppedShiftOrderSet));
        target.setWorkCalendarStoppedShiftEvidenceMap(this.copyEvidenceMapMap(this.workCalendarStoppedShiftEvidenceMap));
        target.setCurrentDayShutdownEvidenceMap(this.copyEvidenceMapMap(this.currentDayShutdownEvidenceMap));
        target.setShiftTimeWindowMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.shiftTimeWindowMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, ScheduleShiftTimeWindowModel.class)));
        target.setDeferredTaskProcessLogList(ScheduleWorkspaceCopyUtils.copyList(this.deferredTaskProcessLogList,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, ScheduleTaskProcessLogEntry.class)));
        target.setLossRuleList(ScheduleWorkspaceCopyUtils.copyList(this.lossRuleList,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, ScheduleLossRuleModel.class)));
        target.setIssueCollector(this.issueCollector.copy());
        target.setMachinePredecessorMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.machinePredecessorMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, ScheduleTaskPredecessorModel.class)));
        target.setPreviousDayProductMachineBindingMap(
                ScheduleWorkspaceCopyUtils.copyMap(this.previousDayProductMachineBindingMap));
        target.setProductMachineBindingHistoryMap(ScheduleWorkspaceCopyUtils.copyMapValues(
                this.productMachineBindingHistoryMap, value -> new TreeMap<>(value)));
        target.setShutdownMachineHandoverMap(ScheduleWorkspaceCopyUtils.copyMapValues(
                this.shutdownMachineHandoverMap, value -> new TreeMap<>(value)));
        target.setPostTailCloseOutStateMap(ScheduleWorkspaceCopyUtils.copyMapValues(this.postTailCloseOutStateMap,
                value -> ScheduleWorkspaceCopyUtils.copyBean(value, value.getClass())));
        target.setRecalcScope(this.getRecalcScope());
        target.setProcessTraceBuffer(this.getOrCreateProcessTraceBuffer().copy());
    }

    /**
     * 复制汇总组并保持汇总任务、来源任务与工作区任务列表的对象身份一致。
     *
     * @param source     原计划汇总组
     * @param taskCopier 身份一致的任务复制器
     * @return 工作区汇总组副本
     */
    private SchedulePlanTaskGroup<T> copyPlanTaskGroup(SchedulePlanTaskGroup<T> source,
                                                       Function<T, T> taskCopier) {
        SchedulePlanTaskGroup<T> copy = new SchedulePlanTaskGroup<>();
        if (source != null) {
            BeanUtils.copyProperties(source, copy);
            copy.setAggregateTask(source.getAggregateTask() == null ? null : taskCopier.apply(source.getAggregateTask()));
            copy.setSourceTaskList(ScheduleWorkspaceCopyUtils.copyList(source.getSourceTaskList(), taskCopier));
            copy.setSourceWeightMap(ScheduleWorkspaceCopyUtils.copyMap(source.getSourceWeightMap()));
        }
        return copy;
    }

    /**
     * 复制班次证据外层映射与内层常见容器。
     *
     * @param source 来源证据映射
     * @return 独立证据映射
     */
    private Map<Integer, Map<String, Object>> copyEvidenceMapMap(
            Map<Integer, Map<String, Object>> source) {
        Map<Integer, Map<String, Object>> copy = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((shiftOrder, evidence) ->
                    copy.put(shiftOrder, ScheduleWorkspaceCopyUtils.copyEvidenceMap(evidence)));
        }
        return copy;
    }

    /**
     * 生成本次运行内唯一的排序快照轮次编号。
     *
     * @param phase      排序阶段
     * @param shiftOrder 参与排序的班次
     * @return 轮次编号
     */
    public synchronized String nextSortSnapshotRoundId(String phase, Integer shiftOrder) {
        this.sortSnapshotRoundSequence++;
        return (phase == null ? "UNKNOWN" : phase) + "#"
                + (shiftOrder == null ? "ALL" : shiftOrder) + "#"
                + this.sortSnapshotRoundSequence;
    }

    /**
     * 获取本次排程的重算范围配置；为空时兜底返回整批重算范围。
     *
     * @return 重算范围
     */
    @Override
    public ScheduleRecalcScope getRecalcScope() {
        return this.recalcScope == null ? ScheduleRecalcScope.full() : this.recalcScope;
    }

    /**
     * 设置本次排程的重算范围配置；传入空值时恢复整批重算范围。
     *
     * @param recalcScope 重算范围
     */
    public void setRecalcScope(ScheduleRecalcScope recalcScope) {
        this.recalcScope = recalcScope == null ? ScheduleRecalcScope.full() : recalcScope;
    }

    /**
     * 返回领域允许参与自动排程的最大班次序号。
     *
     * @return 最大班次序号
     */
    @Override
    public int getMaxShiftOrder() {
        return this.maxShiftOrder;
    }

    /**
     * 追加必须在所有班次日志之后输出的完整过程事件。
     *
     * @param event 完整过程事件
     */
    public void appendTailFullProcessTrace(ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendTailFull(event);
    }

    /**
     * 设置胶料组合顺序快照，并复制为不可变映射。
     *
     * @param glueCombinedOrderMap 胶料编码到组合顺序的映射
     */
    public void setGlueCombinedOrderMap(Map<String, Long> glueCombinedOrderMap) {
        this.glueCombinedOrderMap = glueCombinedOrderMap == null || glueCombinedOrderMap.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(glueCombinedOrderMap));
    }

    /**
     * 按参数编码读取本次排程参数快照。
     *
     * @param paramCode 参数编码
     * @return 参数快照值
     * @throws ServiceException 参数不存在或没有有效值时抛出
     */
    public ScheduleParamValueModel getParam(String paramCode) {
        ScheduleParamValueModel paramValue = this.paramMap.get(paramCode);
        if (paramValue == null || StrUtil.isBlank(paramValue.getEffectiveValue())) {
            throw new ServiceException(this.paramEmptyMessageSupplier.get() + ":" + paramCode);
        }
        return paramValue;
    }

    /**
     * 获取指定机台班次任务链。
     *
     * @param machineCode 机台编码
     * @param shiftOrder 班次顺序
     * @return 已存在任务链；不存在时返回空
     * @throws ServiceException 排程日期为空时抛出
     */
    public ScheduleTaskLinkedList<T> getTaskChain(String machineCode, Integer shiftOrder) {
        if (this.scheduleDate == null) {
            throw new ServiceException(this.scheduleDateEmptyMessageSupplier.get());
        }
        return this.taskChainGroup.get(machineCode, this.scheduleDate, shiftOrder);
    }

    /**
     * 解析产品在目标班次的最近机台绑定。
     *
     * <p>两阶段与非两阶段统一按 {@code floorEntry(shiftOrder)} 递进解析不晚于目标班次的最近绑定机台，
     * 从而在发生单机停机换机后由后续班次自动接力新机台且不回跳原机台。</p>
     *
     * @param processCode 产品或工序代码
     * @param shiftOrder  目标班次；为空时取本次运行内最后一次成功绑定
     * @return 绑定机台编码；没有绑定时返回 {@code null}
     */
    public String resolveProductMachineBinding(String processCode, Integer shiftOrder) {
        if (StrUtil.isBlank(processCode)) {
            return null;
        }
        String currentDayMachine = this.resolveCurrentDayProductMachineBinding(processCode, shiftOrder);
        return currentDayMachine != null
                ? currentDayMachine
                : this.previousDayProductMachineBindingMap.get(processCode.trim());
    }

    /**
     * 仅从当日运行绑定历史中解析不晚于目标班次的最近绑定机台（不回退昨日绑定）。
     *
     * @param processCode 产品或工序代码
     * @param shiftOrder  目标班次；为空时取最后一次绑定
     * @return 当日最近绑定机台编码；当日尚未绑定时返回 {@code null}
     */
    public String resolveCurrentDayProductMachineBinding(String processCode, Integer shiftOrder) {
        if (StrUtil.isBlank(processCode)) {
            return null;
        }
        NavigableMap<Integer, String> bindingHistory = this.productMachineBindingHistoryMap.get(processCode.trim());
        if (bindingHistory == null || bindingHistory.isEmpty()) {
            return null;
        }
        Map.Entry<Integer, String> bindingEntry = shiftOrder == null
                ? bindingHistory.lastEntry()
                : bindingHistory.floorEntry(shiftOrder);
        return bindingEntry == null || StrUtil.isBlank(bindingEntry.getValue()) ? null : bindingEntry.getValue();
    }

    /**
     * 记录产品一次成功排产后的机台绑定。
     *
     * <p>同一班次禁止将同一物料绑定到两台不同机台；两阶段模式下跨班变更机台必须先登记停机换机凭证。</p>
     *
     * @param processCode 产品或工序代码
     * @param shiftOrder  实际成功排产班次
     * @param machineCode 成功排产机台编码
     */
    public void recordProductMachineBinding(String processCode, Integer shiftOrder, String machineCode) {
        if (StrUtil.isBlank(processCode) || StrUtil.isBlank(machineCode)) {
            return;
        }
        String normalizedProcessCode = processCode.trim();
        String normalizedMachineCode = machineCode.trim();
        int bindingShiftOrder = shiftOrder == null ? Integer.MAX_VALUE : shiftOrder;
        NavigableMap<Integer, String> dailyHistory = this.productMachineBindingHistoryMap.get(normalizedProcessCode);
        if (dailyHistory != null) {
            String sameShiftMachine = dailyHistory.get(bindingShiftOrder);
            if (StrUtil.isNotBlank(sameShiftMachine) && !Objects.equals(sameShiftMachine, normalizedMachineCode)) {
                throw new IllegalStateException("Same-shift material binding cannot move to another machine");
            }
            if (this.twoPhaseEnabled && shiftOrder != null) {
                Map.Entry<Integer, String> previousEntry = dailyHistory.lowerEntry(bindingShiftOrder);
                if (previousEntry != null && StrUtil.isNotBlank(previousEntry.getValue())
                        && !Objects.equals(previousEntry.getValue(), normalizedMachineCode)
                        && !this.hasShutdownMachineHandover(normalizedProcessCode, bindingShiftOrder,
                        previousEntry.getValue(), normalizedMachineCode)) {
                    throw new IllegalStateException(
                            "Two-phase daily material binding cannot move to another machine without shutdown handover");
                }
            }
        }
        this.productMachineBindingHistoryMap
                .computeIfAbsent(normalizedProcessCode, key -> new TreeMap<>())
                .put(bindingShiftOrder, normalizedMachineCode);
    }

    /**
     * 登记同日单机停机换机凭证，并将目标班次绑定更新为新承接机台。
     *
     * @param processCode     产品或工序编码
     * @param shiftOrder      发生停机换机的目标班次序号
     * @param fromMachineCode 原绑定停机机台编码
     * @param toMachineCode   新承接机台编码
     * @param reasonCode      停机换机原因码
     * @return 已登记的停机换机凭证
     */
    public ScheduleShutdownHandoverRecord recordShutdownMachineHandover(String processCode,
                                                                        Integer shiftOrder,
                                                                        String fromMachineCode,
                                                                        String toMachineCode,
                                                                        String reasonCode) {
        if (shiftOrder == null) {
            throw new IllegalArgumentException("停机换机的班次序号不能为空");
        }
        ScheduleShutdownHandoverRecord record = ScheduleShutdownHandoverRecord.of(
                processCode, shiftOrder, fromMachineCode, toMachineCode, reasonCode);
        NavigableMap<Integer, String> dailyHistory = this.productMachineBindingHistoryMap.get(record.getProcessCode());
        if (dailyHistory != null) {
            String sameShiftMachine = dailyHistory.get(record.getShiftOrder());
            if (StrUtil.isNotBlank(sameShiftMachine) && !Objects.equals(sameShiftMachine, record.getToMachineCode())) {
                throw new IllegalStateException("Same-shift material binding cannot move to another machine");
            }
        }
        this.shutdownMachineHandoverMap
                .computeIfAbsent(record.getProcessCode(), key -> new TreeMap<>())
                .put(record.getShiftOrder(), record);
        this.productMachineBindingHistoryMap
                .computeIfAbsent(record.getProcessCode(), key -> new TreeMap<>())
                .put(record.getShiftOrder(), record.getToMachineCode());
        return record;
    }

    /**
     * 查询指定物料在指定班次的停机换机凭证。
     *
     * @param processCode 产品或工序编码
     * @param shiftOrder  班次序号
     * @return 停机换机凭证；不存在时返回 {@code null}
     */
    public ScheduleShutdownHandoverRecord getShutdownMachineHandover(String processCode, Integer shiftOrder) {
        if (StrUtil.isBlank(processCode) || shiftOrder == null) {
            return null;
        }
        NavigableMap<Integer, ScheduleShutdownHandoverRecord> handoverMap =
                this.shutdownMachineHandoverMap.get(processCode.trim());
        return handoverMap == null ? null : handoverMap.get(shiftOrder);
    }

    /**
     * 判断目标班次任务链中是否已存在同一物料的其他正计划量节点（用于同班禁拆单判定）。
     *
     * @param processCode        产品或工序编码
     * @param shiftOrder         班次序号
     * @param excludeBusinessKey 需要排除的当前任务业务键，可为空
     * @return 存在其他正计划量节点时返回 {@code true}
     */
    public boolean hasOtherPositiveMaterialAssignmentInShift(String processCode,
                                                             int shiftOrder,
                                                             String excludeBusinessKey) {
        if (StrUtil.isBlank(processCode) || this.taskChainGroup == null) {
            return false;
        }
        String normalizedCode = processCode.trim();
        return this.taskChainGroup.values().stream()
                .filter(Objects::nonNull)
                .flatMap(chain -> chain.toList().stream())
                .filter(Objects::nonNull)
                .filter(node -> Objects.equals(shiftOrder, node.getShiftOrder()))
                .filter(node -> !Objects.equals(excludeBusinessKey, node.getTaskId()))
                .filter(node -> node.getTask() != null
                        && Objects.equals(normalizedCode, StrUtil.trim(node.getTask().getProcessCode())))
                .anyMatch(node -> node.getPlanQty() != null && node.getPlanQty().signum() > 0);
    }

    /**
     * 判断是否存在与原机台、新机台完全匹配的停机换机凭证。
     *
     * @param processCode     产品或工序编码
     * @param shiftOrder      班次序号
     * @param fromMachineCode 原绑定机台编码
     * @param toMachineCode   新承接机台编码
     * @return 存在匹配凭证返回 {@code true}
     */
    public boolean hasShutdownMachineHandover(String processCode,
                                              Integer shiftOrder,
                                              String fromMachineCode,
                                              String toMachineCode) {
        ScheduleShutdownHandoverRecord record = this.getShutdownMachineHandover(processCode, shiftOrder);
        if (record == null || StrUtil.isBlank(fromMachineCode) || StrUtil.isBlank(toMachineCode)) {
            return false;
        }
        return Objects.equals(record.getFromMachineCode(), fromMachineCode.trim())
                && Objects.equals(record.getToMachineCode(), toMachineCode.trim());
    }

    /**
     * 设置质量摘要；传入空值时使用空摘要。
     *
     * @param qualitySummary 质量摘要
     */
    public void setQualitySummary(Map<String, Object> qualitySummary) {
        this.qualitySummary = qualitySummary == null ? new LinkedHashMap<>() : qualitySummary;
    }

/**
     * 追加一条中文自动排程过程日志。
     *
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args   日志参数
     */
    public void appendProcessLog(String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendSummary(format, args);
    }

/**
     * 追加指定班次的中文自动排程过程日志。
     *
     * @param shiftOrder 班次顺序
     * @param format     日志格式，使用 MessageFormat 占位符
     * @param args       日志参数
     */
    public void appendShiftProcessLog(Integer shiftOrder, String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendShiftSummary(shiftOrder, format, args);
    }

/**
     * 追加指定班次和业务分区的 TM/TC 过程日志。
     *
     * @param shiftOrder 班次顺序
     * @param section    过程日志分区
     * @param format     日志格式，使用 MessageFormat 占位符
     * @param args       日志参数
     */
    public void appendShiftProcessLog(Integer shiftOrder, ScheduleProcessLogSection section,
                                      String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendShiftSummary(shiftOrder, section, format, args);
    }

/**
     * 追加指定班次的延后过程日志，渲染时位于库存、计划量和机台评分日志之后。
     *
     * @param shiftOrder 班次顺序
     * @param format     日志格式，使用 MessageFormat 占位符
     * @param args       日志参数
     */
    public void appendDeferredShiftProcessLog(Integer shiftOrder, String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendDeferredShiftSummary(shiftOrder, format, args);
    }

/**
     * 追加指定班次和业务分区的延后 TM/TC 过程日志。
     *
     * @param shiftOrder 班次顺序
     * @param section    过程日志分区
     * @param format     日志格式，使用 MessageFormat 占位符
     * @param args       日志参数
     */
    public void appendDeferredShiftProcessLog(Integer shiftOrder, ScheduleProcessLogSection section,
                                               String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendDeferredShiftSummary(shiftOrder, section, format, args);
    }

/**
     * 追加一条必须在所有班次日志之后输出的批次尾部日志。
     *
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args   日志参数
     */
    public void appendTailProcessLog(String format, Object... args) {
        this.getOrCreateProcessTraceBuffer().appendTailSummary(format, args);
    }

/**
     * 追加一条完整中文过程事件。
     *
     * @param event 完整过程事件
     */
    public void appendFullProcessTrace(ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendFull(event);
    }

/**
     * 追加指定班次的完整中文过程事件。
     *
     * @param shiftOrder 班次顺序
     * @param event      完整过程事件
     */
    public void appendShiftFullProcessTrace(Integer shiftOrder, ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendShiftFull(shiftOrder, event);
    }

/**
     * 追加指定班次和业务分区的 TM/TC FULL 过程事件。
     *
     * @param shiftOrder 班次顺序
     * @param section    过程日志分区
     * @param event      完整过程事件
     */
    public void appendShiftFullProcessTrace(Integer shiftOrder, ScheduleProcessLogSection section,
                                            ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendShiftFull(shiftOrder, section, event);
    }

/**
     * 追加指定班次的延后完整过程事件，渲染时位于该班次普通事件之后。
     *
     * @param shiftOrder 班次顺序
     * @param event      完整过程事件
     */
    public void appendDeferredShiftFullProcessTrace(Integer shiftOrder, ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendDeferredShiftFull(shiftOrder, event);
    }

/**
     * 追加指定班次和业务分区的延后 TM/TC FULL 过程事件。
     *
     * @param shiftOrder 班次顺序
     * @param section    过程日志分区
     * @param event      完整过程事件
     */
    public void appendDeferredShiftFullProcessTrace(Integer shiftOrder, ScheduleProcessLogSection section,
                                                    ScheduleProcessTraceEvent event) {
        this.getOrCreateProcessTraceBuffer().appendDeferredShiftFull(shiftOrder, section, event);
    }

/**
     * 按参数配置过程日志级别。
     *
     * @param configuredValue 日志级别参数值
     */
    public void configureProcessLogLevel(String configuredValue) {
        this.getOrCreateProcessTraceBuffer().configure(configuredValue);
    }

/**
     * 获取当前有效过程日志级别。
     *
     * @return 有效日志级别
     */
    public ScheduleProcessLogLevel getProcessLogLevel() {
        return this.getOrCreateProcessTraceBuffer().getLevel();
    }

    /**
     * 将试算中独立记录的过程事件按原分类追加到本工作区。
     *
     * @param source 只承载本次试算输出的上下文
     */
    public void appendIsolatedProcessEvents(ScheduleContextModel<T, S, R, F, M> source) {
        this.getOrCreateProcessTraceBuffer().appendFrom(source.getOrCreateProcessTraceBuffer());
        source.getDeferredTaskProcessLogList().forEach(entry -> {
            entry.setOccurrenceOrder(this.nextDeferredTaskProcessLogSequence());
            this.getOrCreateDeferredTaskProcessLogList().add(entry);
        });
    }

/**
     * 获取本次自动排程已收集的中文过程日志。
     *
     * @return 中文过程日志文本
     */
    public String getProcessLogText() {
        this.flushRemainingDeferredTaskProcessLogs();
        return this.getOrCreateProcessTraceBuffer().render();
    }

    /**
     * 暂存一条任务关联摘要日志。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args 日志参数
     */
    public void appendDeferredTaskProcessLog(String taskBusinessKey, Integer shiftOrder,
                                             String format, Object... args) {
        this.appendDeferredTaskProcessLogByCategory(taskBusinessKey, shiftOrder,
                ScheduleTaskProcessLogEntry.CATEGORY_CAPACITY_DEDUCTION, format, args);
    }

    /**
     * 暂存一条选机后的工装预校验日志。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args 日志参数
     */
    public void appendDeferredToolPrecheckProcessLog(String taskBusinessKey, Integer shiftOrder,
                                                     String format, Object... args) {
        this.appendDeferredTaskProcessLogByCategory(taskBusinessKey, shiftOrder,
                ScheduleTaskProcessLogEntry.CATEGORY_TOOL_PRECHECK, format, args);
    }

    /**
     * 暂存一条工装账本结算日志。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args 日志参数
     */
    public void appendDeferredToolLedgerSettlementProcessLog(String taskBusinessKey, Integer shiftOrder,
                                                              String format, Object... args) {
        this.appendDeferredTaskProcessLogByCategory(taskBusinessKey, shiftOrder,
                ScheduleTaskProcessLogEntry.CATEGORY_TOOL_LEDGER_SETTLEMENT, format, args);
    }

    /**
     * 兼容历史工装日志入口。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param format 日志格式，使用 MessageFormat 占位符
     * @param args 日志参数
     */
    public void appendDeferredToolProcessLog(String taskBusinessKey, Integer shiftOrder,
                                              String format, Object... args) {
        this.appendDeferredToolLedgerSettlementProcessLog(taskBusinessKey, shiftOrder, format, args);
    }

    /**
     * 暂存一条任务关联 FULL 事件。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param event 完整过程事件
     */
    public void appendDeferredTaskFullProcessTrace(String taskBusinessKey, Integer shiftOrder,
                                                    ScheduleProcessTraceEvent event) {
        if (event == null) {
            return;
        }
        ScheduleTaskProcessLogEntry entry = this.newDeferredTaskProcessLogEntry(taskBusinessKey, shiftOrder,
                ScheduleTaskProcessLogEntry.CATEGORY_MACHINE_ASSIGN);
        entry.setFullEvent(event);
        this.getOrCreateDeferredTaskProcessLogList().add(entry);
    }

    /**
     * 将指定任务的产能扣减日志写入当前班次日志块。
     *
     * @param task 当前最终任务
     */
    public void flushDeferredTaskProcessLogs(T task) {
        this.flushDeferredTaskProcessLogs(task, ScheduleTaskProcessLogEntry.CATEGORY_CAPACITY_DEDUCTION);
    }

    /**
     * 将指定任务的工装预校验日志写入当前班次日志块。
     *
     * @param task 当前最终任务
     */
    public void flushDeferredToolPrecheckProcessLogs(T task) {
        this.flushDeferredTaskProcessLogs(task, ScheduleTaskProcessLogEntry.CATEGORY_TOOL_PRECHECK);
    }

    /**
     * 将指定任务的工装账本结算日志写入当前班次日志块。
     *
     * @param task 当前最终任务
     */
    public void flushDeferredToolProcessLogs(T task) {
        this.flushDeferredTaskProcessLogs(task, ScheduleTaskProcessLogEntry.CATEGORY_TOOL_LEDGER_SETTLEMENT);
    }

    /**
     * 按日志类别刷新指定任务的延后日志。
     *
     * @param task 当前最终任务
     * @param logCategory 日志类别
     */
    protected void flushDeferredTaskProcessLogs(T task, String logCategory) {
        if (task == null || StrUtil.isBlank(task.getBusinessKey())) {
            return;
        }
        this.getOrCreateDeferredTaskProcessLogList().stream()
                .filter(entry -> !entry.isRendered())
                .filter(entry -> task.getBusinessKey().equals(entry.getTaskBusinessKey()))
                .filter(entry -> this.isLogCategory(entry, logCategory))
                .sorted(Comparator.comparing(ScheduleTaskProcessLogEntry::getOccurrenceOrder,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(this::renderDeferredTaskProcessLog);
    }

    /** 输出尚未归入任务块的过程日志。 */
    public void flushRemainingDeferredTaskProcessLogs() {
        this.getOrCreateDeferredTaskProcessLogList().stream()
                .filter(entry -> !entry.isRendered())
                .sorted(this.buildDeferredTaskProcessLogComparator())
                .forEach(this::renderDeferredTaskProcessLog);
    }

    /** 输出尚未关联到任务列表的工装账本日志。 */
    public void flushRemainingDeferredToolProcessLogs() {
        this.flushRemainingDeferredToolProcessLogs(null);
    }

    /**
     * 输出指定班次尚未关联到任务列表的工装账本日志。
     *
     * @param shiftOrder 班次顺序；为空时输出全部班次
     */
    public void flushRemainingDeferredToolProcessLogs(Integer shiftOrder) {
        this.getOrCreateDeferredTaskProcessLogList().stream()
                .filter(entry -> !entry.isRendered())
                .filter(entry -> ScheduleTaskProcessLogEntry.CATEGORY_TOOL_LEDGER_SETTLEMENT
                        .equals(entry.getLogCategory()))
                .filter(entry -> shiftOrder == null || Objects.equals(shiftOrder, entry.getShiftOrder()))
                .sorted(Comparator
                        .comparing((ScheduleTaskProcessLogEntry entry) -> this.resolveTaskToolLedgerOrder(entry),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(this.buildTaskDisplayOrderComparator()))
                .forEach(this::renderDeferredTaskProcessLog);
    }

    /** 输出尚未关联到任务列表的机台分配日志。 */
    public void flushRemainingDeferredMachineProcessLogs() {
        this.flushRemainingDeferredMachineProcessLogs(null);
    }

    /**
     * 输出指定班次尚未关联到任务列表的机台分配日志。
     *
     * @param shiftOrder 班次顺序；为空时输出全部班次
     */
    public void flushRemainingDeferredMachineProcessLogs(Integer shiftOrder) {
        this.getOrCreateDeferredTaskProcessLogList().stream()
                .filter(entry -> !entry.isRendered())
                .filter(entry -> this.isLogCategory(entry, ScheduleTaskProcessLogEntry.CATEGORY_CAPACITY_DEDUCTION))
                .filter(entry -> shiftOrder == null || Objects.equals(shiftOrder, entry.getShiftOrder()))
                .sorted(this.buildTaskDisplayOrderComparator())
                .forEach(this::renderDeferredTaskProcessLog);
    }

    /**
     * 获取当前已收集的有效过程事件数量。
     *
     * @return 过程事件数量
     */
    public int getProcessLogEventCount() {
        int bufferedEventCount = this.getOrCreateProcessTraceBuffer().getEventCount();
        if (ScheduleProcessLogLevel.OFF == this.getProcessLogLevel()) {
            return bufferedEventCount;
        }
        long pendingEventCount = this.getOrCreateDeferredTaskProcessLogList().stream()
                .filter(entry -> !entry.isRendered())
                .filter(entry -> ScheduleProcessLogLevel.FULL == this.getProcessLogLevel()
                        || entry.getFullEvent() == null)
                .count();
        return bufferedEventCount + (int) pendingEventCount;
    }

    /** 创建一条带发生序号的公共任务日志条目。 */
    protected ScheduleTaskProcessLogEntry newDeferredTaskProcessLogEntry(String taskBusinessKey,
                                                                          Integer shiftOrder,
                                                                          String logCategory) {
        ScheduleTaskProcessLogEntry entry = new ScheduleTaskProcessLogEntry();
        entry.setTaskBusinessKey(taskBusinessKey);
        entry.setShiftOrder(shiftOrder);
        entry.setLogCategory(logCategory);
        entry.setOccurrenceOrder(this.nextDeferredTaskProcessLogSequence());
        return entry;
    }

    /**
     * 按类别创建并追加任务日志。
     *
     * @param taskBusinessKey 任务业务键
     * @param shiftOrder 班次顺序
     * @param logCategory 日志类别
     * @param format 日志格式
     * @param args 日志参数
     */
    protected void appendDeferredTaskProcessLogByCategory(String taskBusinessKey, Integer shiftOrder,
                                                          String logCategory, String format, Object... args) {
        ScheduleTaskProcessLogEntry entry = this.newDeferredTaskProcessLogEntry(taskBusinessKey, shiftOrder,
                logCategory);
        entry.setFormat(format);
        entry.setArgs(args == null ? new Object[0] : args.clone());
        this.getOrCreateDeferredTaskProcessLogList().add(entry);
    }

    /** 获取非空的任务关联延后日志集合。 */
    protected List<ScheduleTaskProcessLogEntry> getOrCreateDeferredTaskProcessLogList() {
        if (this.deferredTaskProcessLogList == null) {
            this.deferredTaskProcessLogList = new ArrayList<>();
        }
        return this.deferredTaskProcessLogList;
    }

    /** 获取下一个从 1 开始递增的任务日志发生序号。 */
    protected long nextDeferredTaskProcessLogSequence() {
        this.deferredTaskProcessLogSequence = Optional.ofNullable(this.deferredTaskProcessLogSequence).orElse(0L) + 1L;
        return this.deferredTaskProcessLogSequence;
    }

    /** 构建未输出任务日志的稳定排序器。 */
    private Comparator<ScheduleTaskProcessLogEntry> buildDeferredTaskProcessLogComparator() {
        Comparator<ScheduleTaskProcessLogEntry> toolLedgerComparator = Comparator
                .comparing((ScheduleTaskProcessLogEntry entry) -> this.resolveTaskToolLedgerOrder(entry),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(this.buildTaskDisplayOrderComparator());
        Comparator<ScheduleTaskProcessLogEntry> taskComparator = this.buildTaskDisplayOrderComparator();
        return Comparator.comparingInt((ScheduleTaskProcessLogEntry entry) ->
                        this.resolveTaskProcessLogSection(entry).ordinal())
                .thenComparing((left, right) -> {
                    boolean leftIsTool = this.isToolLedgerStage(left);
                    boolean rightIsTool = this.isToolLedgerStage(right);
                    if (leftIsTool && rightIsTool) {
                        return toolLedgerComparator.compare(left, right);
                    }
                    if (!leftIsTool && !rightIsTool) {
                        return taskComparator.compare(left, right);
                    }
                    return 0;
                });
    }

    /** 判断日志是否属于工装阶段。 */
    private boolean isToolLedgerStage(ScheduleTaskProcessLogEntry entry) {
        return entry != null && (ScheduleTaskProcessLogEntry.CATEGORY_TOOL_PRECHECK.equals(entry.getLogCategory())
                || ScheduleTaskProcessLogEntry.CATEGORY_TOOL_LEDGER_SETTLEMENT.equals(entry.getLogCategory()));
    }

    /** 构建按最终任务链稳定展示的比较器。 */
    private Comparator<ScheduleTaskProcessLogEntry> buildTaskDisplayOrderComparator() {
        return Comparator.comparing(ScheduleTaskProcessLogEntry::getShiftOrder,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(entry -> this.resolveTaskNode(entry) == null ? 1 : 0)
                .thenComparing(entry -> this.resolveTaskNodeMachineCode(entry),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(entry -> this.resolveTaskNodeSequence(entry),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleTaskProcessLogEntry::getOccurrenceOrder,
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /** 获取日志关联的最终任务链节点。 */
    private ScheduleTaskNode<T> resolveTaskNode(ScheduleTaskProcessLogEntry entry) {
        return entry == null ? null : this.getTaskNode(entry.getTaskBusinessKey());
    }

    /** 获取日志关联任务的最终机台编码。 */
    private String resolveTaskNodeMachineCode(ScheduleTaskProcessLogEntry entry) {
        ScheduleTaskNode<T> node = this.resolveTaskNode(entry);
        return node == null ? null : node.getMachineCode();
    }

    /** 获取日志关联任务的最终班内序号。 */
    private Integer resolveTaskNodeSequence(ScheduleTaskProcessLogEntry entry) {
        ScheduleTaskNode<T> node = this.resolveTaskNode(entry);
        return node == null ? null : node.getSequence();
    }

    /** 将公共任务日志条目写入过程日志缓冲。 */
    private void renderDeferredTaskProcessLog(ScheduleTaskProcessLogEntry entry) {
        if (entry == null || entry.isRendered()) {
            return;
        }
        if (entry.getFullEvent() != null) {
            this.getOrCreateProcessTraceBuffer().appendShiftFull(entry.getShiftOrder(),
                    this.resolveTaskProcessLogSection(entry), entry.getFullEvent());
        } else {
            this.getOrCreateProcessTraceBuffer().appendShiftSummary(entry.getShiftOrder(),
                    this.resolveTaskProcessLogSection(entry), entry.getFormat(), entry.getArgs());
        }
        entry.setRendered(true);
    }

    /** 根据日志类别解析过程日志分区。 */
    private ScheduleProcessLogSection resolveTaskProcessLogSection(ScheduleTaskProcessLogEntry entry) {
        if (entry == null) {
            return ScheduleProcessLogSection.MACHINE_SELECTION;
        }
        if (ScheduleTaskProcessLogEntry.CATEGORY_TOOL_PRECHECK.equals(entry.getLogCategory())) {
            return ScheduleProcessLogSection.TOOL_LIMIT;
        }
        if (ScheduleTaskProcessLogEntry.CATEGORY_CAPACITY_DEDUCTION.equals(entry.getLogCategory())) {
            return ScheduleProcessLogSection.CAPACITY_DEDUCTION;
        }
        if (ScheduleTaskProcessLogEntry.CATEGORY_TOOL_LEDGER_SETTLEMENT.equals(entry.getLogCategory())) {
            return ScheduleProcessLogSection.TOOL_LEDGER_SETTLEMENT;
        }
        return ScheduleProcessLogSection.MACHINE_SELECTION;
    }

    /** 获取日志关联任务的全局工装账本序号。 */
    private Integer resolveTaskToolLedgerOrder(ScheduleTaskProcessLogEntry entry) {
        if (entry == null || StrUtil.isBlank(entry.getTaskBusinessKey())) {
            return null;
        }
        return this.getTaskDraftList().stream()
                .filter(Objects::nonNull)
                .filter(task -> entry.getTaskBusinessKey().equals(task.getBusinessKey()))
                .map(ScheduleTaskDraftModel::getToolLedgerOrder)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /** 判断日志是否属于指定类别，兼容未标记类别的历史机台日志。 */
    private boolean isLogCategory(ScheduleTaskProcessLogEntry entry, String logCategory) {
        if (entry == null) {
            return false;
        }
        if (logCategory.equals(entry.getLogCategory())) {
            return true;
        }
        return ScheduleTaskProcessLogEntry.CATEGORY_CAPACITY_DEDUCTION.equals(logCategory)
                && StrUtil.isBlank(entry.getLogCategory());
    }

/**
     * 获取过程日志缓冲器，避免反序列化或测试注入后出现空引用。
     *
     * @return 过程日志缓冲器
     */
    protected ScheduleProcessTraceBuffer getOrCreateProcessTraceBuffer() {
        if (this.processTraceBuffer == null) {
            this.processTraceBuffer = new ScheduleProcessTraceBuffer();
        }
        return this.processTraceBuffer;
    }

/**
     * 获取下一个全局工装账本序号。
     *
     * @return 从 1 开始递增的账本序号
     */
    public int nextToolLedgerOrder() {
        this.toolLedgerSequence = Optional.ofNullable(this.toolLedgerSequence).orElse(0) + 1;
        return this.toolLedgerSequence;
    }

    /**
     * 标记指定班次和产品的成型需求是否已经完成工装释放。
     *
     * @param shiftOrder 班次顺序
     * @param productCode 产品编码
     * @return 本次首次标记返回true，已标记或参数无效返回false
     */
    public boolean markToolDemandSettled(Integer shiftOrder, String productCode) {
        if (shiftOrder == null || StrUtil.isBlank(productCode)) {
            return false;
        }
        return this.settledToolDemandKeySet.add(shiftOrder + "#" + StrUtil.trim(productCode));
    }


    /** 设置工厂排程参数映射，传入空值时兜底为空映射。 */
    public void setParamMap(Map<String, ScheduleParamValueModel> paramMap) {
        this.paramMap = paramMap == null ? new HashMap<>() : paramMap;
    }

    /**
     * 设置本次排程的可修改任务列表，列表元素保持原引用和顺序。
     *
     * @param taskDraftList 输入任务列表
     */
    public void setTaskDraftList(List<T> taskDraftList) {
        this.taskDraftList = taskDraftList == null ? new ArrayList<>() : new ArrayList<>(taskDraftList);
    }

    /** 设置原始加载任务列表，传入空值时兜底为空列表。 */
    public void setSourceTaskDraftList(List<T> sourceTaskDraftList) {
        this.sourceTaskDraftList = sourceTaskDraftList == null ? new ArrayList<>() : sourceTaskDraftList;
    }

    /** 设置计划任务组映射，传入空值时兜底为空映射。 */
    public void setPlanTaskGroupMap(Map<String, SchedulePlanTaskGroup<T>> planTaskGroupMap) {
        this.planTaskGroupMap = planTaskGroupMap == null ? new LinkedHashMap<>() : planTaskGroupMap;
    }

    /** 设置机台班次任务链容器，传入空值时兜底为空容器。 */
    public void setTaskChainGroup(MachineShiftTaskChain<T> taskChainGroup) {
        this.taskChainGroup = taskChainGroup == null ? new MachineShiftTaskChain<>() : taskChainGroup;
    }

    /** 设置任务链节点索引映射，传入空值时兜底为空映射。 */
    public void setTaskNodeIndex(Map<String, ScheduleTaskNode<T>> taskNodeIndex) {
        this.taskNodeIndex = taskNodeIndex == null ? new HashMap<>() : taskNodeIndex;
    }

/**
     * 注册任务链节点索引。
     *
     * @param taskId 任务标识
     * @param node   任务链节点
     */
    public void registerTaskNode(String taskId, ScheduleTaskNode<T> node) {
        if (StrUtil.isBlank(taskId) || node == null) {
            return;
        }
        taskNodeIndex.put(taskId, node);
    }

/**
     * 根据任务标识获取任务链节点。
     *
     * @param taskId 任务标识
     * @return 任务链节点，不存在时返回 null
     */
    public ScheduleTaskNode<T> getTaskNode(String taskId) {
        if (StrUtil.isBlank(taskId)) {
            return null;
        }
        return taskNodeIndex.get(taskId);
    }

/**
     * 移除任务链节点索引。
     *
     * @param taskId 任务标识
     */
    public void removeTaskNode(String taskId) {
        if (StrUtil.isBlank(taskId)) {
            return;
        }
        taskNodeIndex.remove(taskId);
    }

    /** 设置任务解释快照映射，传入空值时兜底为空映射。 */
    public void setSnapshotMap(Map<String, S> snapshotMap) {
        this.snapshotMap = snapshotMap == null ? new HashMap<>() : snapshotMap;
    }

    /** 设置任务规则轨迹映射，传入空值时兜底为空映射。 */
    public void setRuleTraceMap(Map<String, R> ruleTraceMap) {
        this.ruleTraceMap = ruleTraceMap == null ? new HashMap<>() : ruleTraceMap;
    }

    /** 设置产品库存预测映射，传入空值时兜底为空映射。 */
    public void setStockForecastMap(Map<String, F> stockForecastMap) {
        this.stockForecastMap = stockForecastMap == null ? new HashMap<>() : stockForecastMap;
    }

    /** 设置各产品剩余库存映射，传入空值时兜底为空映射。 */
    public void setRemainingStockMap(Map<String, BigDecimal> remainingStockMap) {
        this.remainingStockMap = remainingStockMap == null ? new HashMap<>() : remainingStockMap;
    }

    /** 设置小料/小药胶料编码集合，传入空值时兜底为空集合。 */
    public void setSmallGlueCodeSet(Set<String> smallGlueCodeSet) {
        this.smallGlueCodeSet = smallGlueCodeSet == null ? new HashSet<>() : smallGlueCodeSet;
    }

    /** 设置小料/小药胶料机台映射，传入空值时兜底为空映射。 */
    public void setSmallGlueMachineMap(Map<String, String> smallGlueMachineMap) {
        this.smallGlueMachineMap = smallGlueMachineMap == null ? new HashMap<>() : smallGlueMachineMap;
    }

    /**
     * 设置公共异常收集器；传入空值时恢复默认收集器。
     *
     * @param issueCollector 公共异常收集器
     */
    public void setIssueCollector(ScheduleIssueCollector issueCollector) {
        this.issueCollector = issueCollector == null ? new ScheduleIssueCollector() : issueCollector;
    }

    /** 设置机台前驱任务映射，传入空值时兜底为空映射。 */
    public void setMachinePredecessorMap(Map<String, ScheduleTaskPredecessorModel> machinePredecessorMap) {
        this.machinePredecessorMap = machinePredecessorMap == null ? new HashMap<>() : machinePredecessorMap;
    }

    /**
     * 设置前一排程日早班产品机台初始绑定。
     *
     * @param previousDayProductMachineBindingMap 产品编码到机台编码的初始绑定
     */
    public void setPreviousDayProductMachineBindingMap(Map<String, String> previousDayProductMachineBindingMap) {
        this.previousDayProductMachineBindingMap = previousDayProductMachineBindingMap == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(previousDayProductMachineBindingMap);
    }

    /**
     * 设置本次运行产品机台绑定历史，供场景测试或领域加载器初始化。
     *
     * @param productMachineBindingHistoryMap 产品编码到班次绑定历史
     */
    public void setProductMachineBindingHistoryMap(
            Map<String, NavigableMap<Integer, String>> productMachineBindingHistoryMap) {
        this.productMachineBindingHistoryMap = new LinkedHashMap<>();
        if (productMachineBindingHistoryMap == null) {
            return;
        }
        productMachineBindingHistoryMap.forEach((processCode, bindingHistory) -> {
            if (StrUtil.isBlank(processCode) || bindingHistory == null) {
                return;
            }
            this.productMachineBindingHistoryMap.put(processCode.trim(), new TreeMap<>(bindingHistory));
        });
    }

    /**
     * 设置同日单机停机换机凭证映射。
     *
     * @param shutdownMachineHandoverMap 产品编码到班次换机凭证映射
     */
    public void setShutdownMachineHandoverMap(
            Map<String, NavigableMap<Integer, ScheduleShutdownHandoverRecord>> shutdownMachineHandoverMap) {
        this.shutdownMachineHandoverMap = new LinkedHashMap<>();
        if (shutdownMachineHandoverMap == null) {
            return;
        }
        shutdownMachineHandoverMap.forEach((processCode, handoverMap) -> {
            if (StrUtil.isBlank(processCode) || handoverMap == null) {
                return;
            }
            this.shutdownMachineHandoverMap.put(processCode.trim(), new TreeMap<>(handoverMap));
        });
    }

    /** 设置候选机台跟踪映射，传入空值时兜底为空映射。 */
    public void setCandidateTraceMap(Map<String, List<M>> candidateTraceMap) {
        this.candidateTraceMap = candidateTraceMap == null ? new HashMap<>() : candidateTraceMap;
    }

    /** 设置各班次可用生产时长映射，传入空值时兜底为空映射。 */
    public void setShiftHoursMap(Map<Integer, BigDecimal> shiftHoursMap) {
        this.shiftHoursMap = shiftHoursMap == null ? new HashMap<>() : shiftHoursMap;
    }

    /** 设置已启用开班班次集合，传入空值时兜底为空集合。 */
    public void setStartupShiftOrderSet(Set<Integer> startupShiftOrderSet) {
        this.startupShiftOrderSet = startupShiftOrderSet == null ? new HashSet<>() : startupShiftOrderSet;
    }

    /** 设置工作日历停产班次集合，传入空值时兜底为空集合。 */
    public void setWorkCalendarStoppedShiftOrderSet(Set<Integer> workCalendarStoppedShiftOrderSet) {
        this.workCalendarStoppedShiftOrderSet = workCalendarStoppedShiftOrderSet == null
                ? new HashSet<>() : workCalendarStoppedShiftOrderSet;
    }

    /** 设置工作日历停产班次证据映射，传入空值时兜底为空映射。 */
    public void setWorkCalendarStoppedShiftEvidenceMap(
            Map<Integer, Map<String, Object>> workCalendarStoppedShiftEvidenceMap) {
        this.workCalendarStoppedShiftEvidenceMap = workCalendarStoppedShiftEvidenceMap == null
                ? new LinkedHashMap<>() : workCalendarStoppedShiftEvidenceMap;
    }

/**
     * 将工作日历停机证据追加到批次级过程日志。
     *
     * @throws NullPointerException 不抛出；停机证据为空时直接跳过
     */
    public void appendWorkCalendarStoppedShiftProcessLogs() {
        if (this.workCalendarStoppedShiftEvidenceMap == null
                || this.workCalendarStoppedShiftEvidenceMap.isEmpty()) {
            return;
        }
        this.workCalendarStoppedShiftEvidenceMap.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(entry -> entry.getValue() != null)
                .forEach(entry -> {
                    Map<String, Object> evidence = entry.getValue();
                    String calendarField = String.valueOf(evidence.get("calendarField"));
                    String stopReason = "DAY_FLAG".equals(calendarField)
                            ? "工作日历整日停产（DAY_FLAG=0）"
                            : "工作日历指定班次停产（" + calendarField + "=0）";
                    this.appendProcessLog("工作日历停机：工序={0}，生产日期={1}，排程班次={2}，日历字段={3}，字段值={4}，停机原因={5}",
                            evidence.get("procCode"), evidence.get("productionDate"),
                            evidence.get("shiftOrder"), calendarField,
                            evidence.get("calendarFieldValue"), stopReason);
                });
    }

    /** 设置排程班次物理起止时间窗口映射，传入空值时兜底为空映射。 */
    public void setShiftTimeWindowMap(Map<Integer, ScheduleShiftTimeWindowModel> shiftTimeWindowMap) {
        this.shiftTimeWindowMap = shiftTimeWindowMap == null ? new HashMap<>() : shiftTimeWindowMap;
    }

    /** 设置工艺损耗率规则列表，传入空值时兜底为空列表。 */
    public void setLossRuleList(List<ScheduleLossRuleModel> lossRuleList) {
        this.lossRuleList = lossRuleList == null ? new ArrayList<>() : lossRuleList;
    }

    /**
     * 设置显式停产的成型逻辑班次集合，并同步标记该集合是否已由加载阶段显式冻结。
     */
    public void setFormingCalendarExplicitClosedShiftSet(Set<Integer> formingCalendarExplicitClosedShiftSet) {
        this.formingCalendarExplicitClosedShiftSet = formingCalendarExplicitClosedShiftSet == null
                ? new LinkedHashSet<>() : formingCalendarExplicitClosedShiftSet;
        this.formingCalendarExplicitClosedInitialized = formingCalendarExplicitClosedShiftSet != null;
    }
}
