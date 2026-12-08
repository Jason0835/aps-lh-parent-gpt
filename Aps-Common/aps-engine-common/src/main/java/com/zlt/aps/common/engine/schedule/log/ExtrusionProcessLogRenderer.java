package com.zlt.aps.common.engine.schedule.log;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.core.utils.SixShiftWorkCalendarUtil;
import com.zlt.aps.common.engine.enums.ScheduleStepEnum;
import com.zlt.aps.common.engine.schedule.*;
import com.zlt.aps.common.engine.schedule.engine.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 压出（胎面/胎侧）自动排程过程日志统一渲染器。
 *
 * <p>集中承载步骤摘要、逐班库存滚动、实际计划量公式、机台候选过滤与评分、
 * 工装/未排明细及 FULL 过程事件构建，通过 {@link ExtrusionProcessLogDomainAdapter}
 * 隔离胎面与胎侧的文案、字段及历史回退差异。</p>
 *
 * @param <C> 排程上下文类型
 * @param <T> 排程任务草稿类型
 * @param <R> 规则证据类型
 * @param <M> 候选机台类型
 */
public final class ExtrusionProcessLogRenderer<
        C extends ScheduleContextModel<T, ?, R, StockForecast, M>,
        T extends ScheduleTaskDraftModel,
        R extends ScheduleRuleTrace,
        M extends ScheduleMachineCandidateModel> {

    /**
     * 通用过程日志格式化器。
     */
    private final ScheduleProcessLogFormatter commonLogFormatter = new ScheduleProcessLogFormatter();

    /**
     * 领域过程日志适配器。
     */
    private final ExtrusionProcessLogDomainAdapter<C, T> domainAdapter;

    /**
     * 创建压出过程日志统一渲染器。
     *
     * @param domainAdapter 领域过程日志适配器，不能为空
     */
    public ExtrusionProcessLogRenderer(ExtrusionProcessLogDomainAdapter<C, T> domainAdapter) {
        this.domainAdapter = Objects.requireNonNull(domainAdapter, "domainAdapter must not be null");
    }

    /**
     * 构建步骤开始或结束时写入的过程日志摘要。
     *
     * @param context  排程上下文
     * @param stepEnum 排程步骤
     * @param input    {@code true} 表示步骤开始摘要，{@code false} 表示步骤结束摘要
     * @return 当前步骤摘要
     */
    public String buildStepSummary(C context, ScheduleStepEnum stepEnum, boolean input) {
        if (context == null) {
            return "排程上下文为空";
        }
        if (this.domainAdapter.persistStepEnum() == stepEnum) {
            return this.buildPersistStepSummary(context, input);
        }
        switch (stepEnum) {
            case BOOTSTRAP:
                return input ? "工厂编号=" + context.getFactoryCode() + "，排程日期="
                        + (context.getScheduleDate() == null ? null : context.getScheduleDate().toString())
                        : "任务数量=" + context.getTaskDraftList().size() + "，机台数量="
                        + context.getMachineCandidateList().size() + "，参数数量=" + context.getParamMap().size();
            case INVENTORY_PREDICT:
                return input ? this.domainAdapter.productName() + "数量=" + context.getTaskDraftList().stream()
                        .map(ScheduleTaskDraftModel::getProcessCode)
                        .filter(code -> code != null && code.trim().length() > 0)
                        .collect(Collectors.toSet()).size()
                        : "库存预测数量=" + context.getStockForecastMap().size();
            case PLAN_CALC:
                return input ? "任务数量=" + context.getTaskDraftList().size()
                        : "已计算计划量任务数量=" + context.getTaskDraftList().stream()
                        .filter(task -> task.getPlanQty() != null).count()
                        + "，未排任务数量=" + context.getTaskDraftList().stream()
                        .filter(task -> task.isUnassigned() || (task.getUnplannedReasonCode() != null
                                && task.getUnplannedReasonCode().trim().length() > 0)).count();
            case TASK_SORT:
                return input ? "任务数量=" + context.getTaskDraftList().size()
                        : "已排序任务数量=" + context.getTaskDraftList().size();
            case MACHINE_ASSIGN:
                return input ? "任务数量=" + context.getTaskDraftList().size()
                        : "已分配任务数量=" + context.getTaskDraftList().stream()
                        .filter(task -> !task.isUnassigned()).count()
                        + "，未排任务数量=" + context.getTaskDraftList().stream()
                        .filter(ScheduleTaskDraftModel::isUnassigned).count();
            default:
                return stepEnum.getDesc();
        }
    }

    /**
     * 按阶段将已产生的关键计算结果写入中文过程日志。
     *
     * @param context  排程上下文
     * @param stepEnum 已完成的排程阶段
     */
    public void appendStepCalculationDetail(C context, ScheduleStepEnum stepEnum) {
        if (context == null) {
            return;
        }
        switch (stepEnum) {
            case INVENTORY_PREDICT:
            case PLAN_CALC:
                break;
            case TASK_SORT:
                this.appendFullStepDetail(context, ScheduleStepEnum.INVENTORY_PREDICT);
                break;
            case MACHINE_ASSIGN:
                this.appendActualPlanCalculationDetail(context);
                this.appendShiftRollingInventory(context);
                this.appendFullStepDetail(context, stepEnum);
                this.appendShiftMachineCalculationDetail(context);
                break;
            default:
                this.appendFullStepDetail(context, stepEnum);
                break;
        }
    }

    /**
     * 构建任务计划量及计划调整公式。
     *
     * @param context 排程上下文
     * @param task    排程任务
     * @return 中文公式文本
     */
    public String buildPlanFormula(C context, T task) {
        List<String> adjustmentTerms = new ArrayList<>();
        boolean tailCandidateLogged = this.hasTailLossCandidates(task);
        if (!tailCandidateLogged) {
            this.appendSignedTerm(adjustmentTerms, "损耗率补量", task.getLossAddQty());
        }
        this.appendSignedTerm(adjustmentTerms, "最小起排补量", task.getMinStartAdjustQty());
        if (tailCandidateLogged) {
            BigDecimal tailCandidateQty = task.getTailPlanCandidateQty()
                    .min(task.getTailLimitCandidateQty());
            this.appendSignedTerm(adjustmentTerms, "收尾余量调整",
                    this.nvl(task.getPlanQtyBeforeToolLimit()).subtract(tailCandidateQty));
        } else {
            this.appendSignedTerm(adjustmentTerms, this.domainAdapter.resolveRoundAdjustmentName(task),
                    task.getTailRoundAdjustQty());
        }
        this.appendSignedTerm(adjustmentTerms, "开产阈值截断调整",
                this.domainAdapter.startupThresholdAdjustQty(task));
        this.appendSignedTerm(adjustmentTerms, "工装限额调整", task.getToolLimitAdjustQty());
        this.appendSignedTerm(adjustmentTerms, "机台产能调整", task.getCapacityAdjustQty());
        BigDecimal currentShiftDemandQty = this.nvl(task.getCurrentShiftDemandQty());
        String newSpecCurrentShiftDemandDetail = this.buildNewSpecCurrentShiftDemandDetail(context, task);
        String startupPlanDetail = this.buildStartupPlanDetail(context, task);
        String baseFormula = "基础应排量=" + this.nvl(task.getBaseDemandQty()).toPlainString();
        if (task.getCurrentShiftDemandQty() != null || task.getGuardDemandQty() != null
                || task.getStockDeductQty() != null) {
            baseFormula = "基础应排量=" + this.domainAdapter.baseFormulaCurrentShiftDemandLabel()
                    + currentShiftDemandQty.toPlainString()
                    + "+保证范围需求" + this.nvl(task.getGuardDemandQty()).toPlainString()
                    + "-库存抵扣" + this.nvl(task.getStockDeductQty()).toPlainString()
                    + "=" + this.nvl(task.getBaseDemandQty()).toPlainString();
        }
        String tailBalanceDetail = this.buildTailBalanceDetail(context, task);
        String stockDeductFormula = this.buildStockDeductFormula(task);
        String productName = this.domainAdapter.productName();
        String productLengthLabel = this.domainAdapter.productLengthLabel();
        String planCalculationPrefix = "计划量计算：" + productName + "代码=" + task.getProcessCode()
                + "，成型代码=" + this.displayEmbryoCode(task.getEmbryoCode())
                + this.buildDemandFormingCodeDetail(context, task)
                + "，是否新规格=" + this.isNewSpec(task)
                + "，是否量试/试制=" + this.isExperimentSpec(task)
                + "，是否收尾=" + this.domainAdapter.isTailFlagYes(task.getTailFlag())
                + "，" + this.displayMachineSummary(
                this.domainAdapter.downstreamMachineCode(task),
                this.domainAdapter.downstreamMachineLabel())
                + "，深度（备库班数）=" + this.displayGuardShiftCount(task.getGuardShiftCount())
                + startupPlanDetail
                + "，" + productLengthLabel + "=" + this.nvl(this.domainAdapter.productLength(task)).toPlainString()
                + "，当班成型消耗=" + currentShiftDemandQty.toPlainString()
                + newSpecCurrentShiftDemandDetail
                + "，" + this.domainAdapter.currentTaskSettlementDemandLabel() + "="
                + currentShiftDemandQty.toPlainString()
                + "，\n库存供应时长=" + this.displaySupplyHours(task.getSupplyHours())
                + "，" + this.displayGuardWindow(task.getFormingGuardWindowQtyMap(),
                task.getFormingLogicalShiftOrder(), task.getGuardShiftCount())
                + "，" + this.buildSupplyHoursFormula(task)
                + "，\n" + stockDeductFormula;
        if (!Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && Boolean.TRUE.equals(this.domainAdapter.resolveStockCoverageCovered(task))
                && !(context != null && context.isTwoPhaseEnabled()
                && (this.nvl(task.getBaseRequestQty()).signum() > 0
                || this.nvl(task.getTargetRequestQty()).signum() > 0))) {
            return planCalculationPrefix;
        }
        SchedulePlanTaskGroup<T> planTaskGroup = context == null || context.getPlanTaskGroupMap() == null
                ? null : context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        String guardDemandCapDetail = this.commonLogFormatter.buildGuardDemandCapDetail(task,
                planTaskGroup == null ? null : planTaskGroup.getSourceTaskList(), productLengthLabel);
        if (context != null && context.isTwoPhaseEnabled()
                && task.getSettlementMode() == ScheduleSettlementMode.NORMAL) {
            return planCalculationPrefix + "\n" + guardDemandCapDetail + "\n"
                    + this.commonLogFormatter.buildTwoPhasePlanQuantityDetail(task);
        }
        return planCalculationPrefix + "\n" + guardDemandCapDetail + "\n计划量=" + baseFormula
                + tailBalanceDetail + String.join("", adjustmentTerms) + "="
                + this.nvl(task.getPlanQty()).toPlainString();
    }

    /**
     * 构建当前任务班初滚动库存的可审计计算公式。
     *
     * @param context 排程上下文
     * @param task    当前班次任务
     * @return 班初滚动库存计算公式
     */
    public String buildOpeningStockFormula(C context, T task) {
        T previousTask = context.getTaskDraftList().stream()
                .filter(candidate -> candidate != null
                        && Objects.equals(task.getProcessCode(), candidate.getProcessCode())
                        && candidate.getShiftOrder() != null
                        && task.getShiftOrder() != null
                        && candidate.getShiftOrder() < task.getShiftOrder())
                .max(Comparator.comparing(ScheduleTaskDraftModel::getShiftOrder))
                .orElse(null);
        if (previousTask != null) {
            BigDecimal previousOpeningStockQty = this.nvl(previousTask.getRollingStockQty());
            BigDecimal previousPlanQty = this.resolveActualShiftPlanQty(context, task.getProcessCode(),
                    previousTask.getShiftOrder());
            BigDecimal previousDemandQty = this.nvl(previousTask.getCurrentShiftDemandQty());
            BigDecimal rawOpeningStockQty = previousOpeningStockQty.add(previousPlanQty).subtract(previousDemandQty);
            BigDecimal displayOpeningStockQty = rawOpeningStockQty.max(BigDecimal.ZERO);
            return displayOpeningStockQty.toPlainString() + "=上一班班初库存"
                    + previousOpeningStockQty.toPlainString() + "+上一班计划量"
                    + previousPlanQty.toPlainString() + "-上一班成型消耗" + previousDemandQty.toPlainString()
                    + "=" + rawOpeningStockQty.toPlainString();
        }
        StockForecast stockForecast = context.getStockForecastMap().get(task.getProcessCode());
        if (stockForecast != null) {
            BigDecimal sixClockStockQty = this.nvl(stockForecast.getSixClockStockQty());
            BigDecimal previousPlanQty = this.nvl(stockForecast.getFirstShiftPlanQty());
            BigDecimal formingDemandQty = this.nvl(stockForecast.getFirstShiftDemandQty());
            BigDecimal rawOpeningStockQty = sixClockStockQty.add(previousPlanQty).subtract(formingDemandQty);
            return this.nvl(task.getRollingStockQty()).toPlainString() + "=6点库存"
                    + sixClockStockQty.toPlainString() + "+前日早班计划量"
                    + previousPlanQty.toPlainString() + "-成型消耗" + formingDemandQty.toPlainString()
                    + "=" + rawOpeningStockQty.toPlainString();
        }
        return this.nvl(task.getRollingStockQty()).toPlainString();
    }

    /**
     * 构建新规格计划组的当班成型需求汇总过程。
     *
     * @param context 排程上下文
     * @param task    当前计划量汇总任务
     * @return 新规格多来源汇总明细；不满足条件时返回空字符串
     */
    public String buildNewSpecCurrentShiftDemandDetail(C context, T task) {
        if (context == null || task == null || !this.isNewSpec(task)
                || StrUtil.isBlank(task.getPlanGroupKey()) || context.getPlanTaskGroupMap() == null) {
            return "";
        }
        SchedulePlanTaskGroup<T> taskGroup = context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        if (taskGroup == null || taskGroup.getSourceTaskList() == null
                || taskGroup.getSourceTaskList().size() <= 1
                || taskGroup.getSourceTaskList().stream().anyMatch(sourceTask -> sourceTask == null
                || !this.isNewSpec(sourceTask))) {
            return "";
        }
        String sourceDemandDetail = taskGroup.getSourceTaskList().stream()
                .filter(sourceTask -> task.getFormingLogicalShiftOrder() == null
                        || Objects.equals(sourceTask.getFormingLogicalShiftOrder(),
                        task.getFormingLogicalShiftOrder()))
                .map(ScheduleTaskDraftModel::getCurrentShiftDemandQty)
                .map(this::formatNewSpecDemandQty)
                .collect(Collectors.joining("+"));
        return "，新规格汇总计算：当班成型需求=" + this.formatNewSpecDemandQty(task.getCurrentShiftDemandQty())
                + "米=" + sourceDemandDetail;
    }

    /**
     * 构建快照构建/落库步骤的过程日志摘要。
     *
     * @param context 排程上下文
     * @param input   是否输入摘要
     * @return 摘要文本
     */
    private String buildPersistStepSummary(C context, boolean input) {
        return input ? "任务数量=" + context.getTaskDraftList().size()
                : "解释快照数量=" + context.getSnapshotMap().size()
                + "，结果数量=" + (context.getPersistResult() == null ? 0 : context.getPersistResult().getResultCount())
                + "，未排数量=" + (context.getPersistResult() == null ? 0 : context.getPersistResult().getUnplannedCount())
                + "，异常数量=" + (context.getPersistResult() == null ? 0 : context.getPersistResult().getErrorCount());
    }

    /**
     * 按班次归集机台分配后的计划量、候选机台和未排明细。
     *
     * @param context 排程上下文
     */
    private void appendShiftMachineCalculationDetail(C context) {
        Integer defaultShiftOrder = this.domainAdapter.defaultShiftOrderWhenNull();
        Map<Integer, List<T>> shiftTaskMap = this.sortedLogTaskStream(context)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(task -> {
                    if (task.getShiftOrder() != null) {
                        return task.getShiftOrder();
                    }
                    return defaultShiftOrder != null ? defaultShiftOrder : 1;
                }, TreeMap::new, Collectors.toList()));
        String productName = this.domainAdapter.productName();
        shiftTaskMap.forEach((shiftOrder, shiftTaskList) -> {
            shiftTaskList.sort(this.buildMachineProcessLogTaskComparator(context));
            Map<String, Integer> displayOrderMap = new HashMap<>();
            for (int index = 0; index < shiftTaskList.size(); index++) {
                T task = shiftTaskList.get(index);
                if (task != null && StrUtil.isNotBlank(task.getBusinessKey())) {
                    displayOrderMap.put(task.getBusinessKey(), index);
                }
            }
            List<T> machineSelectionTaskList = shiftTaskList.stream()
                    .sorted(this.buildMachineSelectionProcessLogTaskComparator())
                    .collect(Collectors.toList());
            machineSelectionTaskList.forEach(task -> {
                this.appendMachineCandidateDetail(context, task);
                if (!task.isUnassigned() && StrUtil.isNotBlank(task.getMachineCode())) {
                    context.appendShiftProcessLog(shiftOrder, ScheduleProcessLogSection.MACHINE_SELECTION,
                            "机台确认：" + productName + "代码={0}，机台={1}",
                            task.getProcessCode(), task.getMachineCode());
                }
            });
            shiftTaskList.stream()
                    .sorted(this.buildToolLedgerProcessLogTaskComparator(displayOrderMap))
                    .forEach(task -> {
                        if (!task.isUnassigned() && StrUtil.isNotBlank(task.getMachineCode())) {
                            context.appendShiftProcessLog(shiftOrder, ScheduleProcessLogSection.TOOL_LIMIT,
                                    "最终计划量重算（选机后计划量定稿）：{0}", this.buildPlanFormula(context, task));
                            this.appendFinalPlanCalculationFullDetail(context, task);
                        }
                    });
            shiftTaskList.forEach(task -> {
                String unplannedReasonDesc = this.resolveProcessUnplannedReasonDesc(task);
                if (StrUtil.isNotBlank(unplannedReasonDesc)) {
                    context.appendShiftProcessLog(shiftOrder, ScheduleProcessLogSection.UNPLANNED_TASK,
                            "未排任务：" + productName + "代码={0}（胎胚号={1}），班次={2}，计划量={3}，未排原因={4}",
                            task.getProcessCode(), this.displayEmbryoCode(task.getEmbryoCode()), task.getShiftOrder(),
                            task.getPlanQty(), unplannedReasonDesc);
                }
            });
        });
        context.flushRemainingDeferredTaskProcessLogs();
    }

    /**
     * 构建按产品代码归集的有需求成型代码，优先使用原始来源任务。
     *
     * @param context 排程上下文
     * @return 产品代码与成型代码列表的映射，成型代码按来源顺序去重
     */
    private Map<String, List<String>> buildDemandFormingCodeMap(C context) {
        List<T> sourceTaskList = context.getSourceTaskDraftList() != null
                && !context.getSourceTaskDraftList().isEmpty()
                ? context.getSourceTaskDraftList() : context.getTaskDraftList();
        return sourceTaskList.stream()
                .filter(Objects::nonNull)
                .filter(task -> StrUtil.isNotBlank(task.getProcessCode()))
                .filter(this::hasPositiveFormingDemand)
                .filter(task -> StrUtil.isNotBlank(task.getEmbryoCode()))
                .collect(Collectors.groupingBy(task -> StrUtil.trim(task.getProcessCode()), LinkedHashMap::new,
                        Collectors.mapping(task -> StrUtil.trim(task.getEmbryoCode()),
                                Collectors.collectingAndThen(Collectors.toCollection(LinkedHashSet::new),
                                        ArrayList::new))));
    }

    /**
     * 判断来源任务 CLASS1 至 CLASS8 是否存在正成型需求。
     *
     * @param task 来源任务
     * @return 存在正需求返回 {@code true}，否则返回 {@code false}
     */
    private boolean hasPositiveFormingDemand(T task) {
        Map<Integer, BigDecimal> formingClassQtyMap = task.getFormingClassQtyMap();
        return formingClassQtyMap != null && formingClassQtyMap.entrySet().stream()
                .filter(entry -> entry.getKey() != null && entry.getKey() >= 1 && entry.getKey() <= 8)
                .map(Map.Entry::getValue)
                .filter(Objects::nonNull)
                .anyMatch(value -> value.compareTo(BigDecimal.ZERO) > 0);
    }

    /**
     * 构建当前任务计划量公式中的有需求成型代码字段。
     *
     * @param context 排程上下文
     * @param task    当前计划量任务
     * @return 有需求成型代码字段；没有符合条件的成型代码时返回空字符串
     */
    private String buildDemandFormingCodeDetail(C context, T task) {
        if (context == null || task == null || StrUtil.isBlank(task.getProcessCode())) {
            return StrUtil.EMPTY;
        }
        List<String> formingCodeList = this.buildDemandFormingCodeMap(context)
                .get(StrUtil.trim(task.getProcessCode()));
        return formingCodeList == null || formingCodeList.isEmpty()
                ? StrUtil.EMPTY : "，有需求成型代码=" + String.join("、", formingCodeList);
    }

    /**
     * 构建机台选择过程日志任务排序器。
     *
     * @return 按计划量计算顺序、基础排序序号和业务键排序的比较器
     */
    private Comparator<T> buildMachineSelectionProcessLogTaskComparator() {
        return Comparator.<T, Integer>comparing(ScheduleTaskDraftModel::getPlanCalcOrderIndex,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleTaskDraftModel::getBaseSortIndex,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(task -> StrUtil.blankToDefault(task.getBusinessKey(), ""));
    }

    /**
     * 构建工装账本过程日志任务排序器。
     *
     * @param displayOrderMap 当前班次任务展示顺序，作为无账本序号时的稳定兜底
     * @return 按工装账本序号及展示顺序排序的比较器
     */
    private Comparator<T> buildToolLedgerProcessLogTaskComparator(Map<String, Integer> displayOrderMap) {
        return Comparator.<T, Integer>comparing(ScheduleTaskDraftModel::getToolLedgerOrder,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(task -> displayOrderMap.getOrDefault(task.getBusinessKey(), Integer.MAX_VALUE));
    }

    /**
     * 构建工装日志无账本时的任务排序器。
     *
     * @param context 排程上下文
     * @return 按最终机台任务链排序的日志任务比较器
     */
    private Comparator<T> buildMachineProcessLogTaskComparator(C context) {
        return Comparator.comparing((T task) -> this.resolveFinalTaskNode(context, task) == null ? 1 : 0)
                .thenComparing(task -> this.resolveFinalMachineCode(context, task),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(task -> this.resolveFinalTaskSequence(context, task),
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(this.buildLogTaskComparator());
    }

    /**
     * 获取任务对应的最终任务链节点。
     *
     * @param context 排程上下文
     * @param task    当前任务
     * @return 最终任务链节点；未进入任务链时返回 {@code null}
     */
    private ScheduleTaskNode<T> resolveFinalTaskNode(C context, T task) {
        if (context == null || task == null || StrUtil.isBlank(task.getBusinessKey())) {
            return null;
        }
        return context.getTaskNode(task.getBusinessKey());
    }

    /**
     * 获取任务最终机台编码。
     *
     * @param context 排程上下文
     * @param task    当前任务
     * @return 最终机台编码
     */
    private String resolveFinalMachineCode(C context, T task) {
        ScheduleTaskNode<T> node = this.resolveFinalTaskNode(context, task);
        return node == null ? null : node.getMachineCode();
    }

    /**
     * 获取任务最终班内生产序号。
     *
     * @param context 排程上下文
     * @param task    当前任务
     * @return 最终班内生产序号
     */
    private Integer resolveFinalTaskSequence(C context, T task) {
        ScheduleTaskNode<T> node = this.resolveFinalTaskNode(context, task);
        return node == null ? null : node.getSequence();
    }

    /**
     * 解析过程日志使用的未排中文原因。
     *
     * @param task 当前排程任务
     * @return 实际中文未排原因；无法确认时返回 {@code null}
     */
    private String resolveProcessUnplannedReasonDesc(T task) {
        if (task == null || !task.isUnassigned()) {
            return null;
        }
        if (StrUtil.isNotBlank(task.getUnplannedReasonDesc())) {
            return task.getUnplannedReasonDesc();
        }
        if (StrUtil.isNotBlank(task.getUnplannedReasonCode())) {
            return this.domainAdapter.resolveUnplannedReasonDesc(task.getUnplannedReasonCode());
        }
        if (task.getToolOverflowQty() != null
                && task.getToolOverflowQty().compareTo(BigDecimal.ZERO) > 0) {
            return this.domainAdapter.toolNotEnoughReasonDesc();
        }
        return null;
    }

    /**
     * 按产品记录当前班次的库存滚动结果，班次一的班初库存为库存预测计算结果。
     *
     * @param context       排程上下文
     * @param shiftOrder    班次顺序
     * @param shiftTaskList 当前班次任务
     */
    private void appendShiftRollingInventory(C context, Integer shiftOrder, List<T> shiftTaskList) {
        Map<String, T> productTaskMap = shiftTaskList.stream()
                .filter(task -> StrUtil.isNotBlank(task.getProcessCode()))
                .sorted(this.buildLogTaskComparator())
                .collect(Collectors.toMap(ScheduleTaskDraftModel::getProcessCode, task -> task,
                        (left, right) -> left, LinkedHashMap::new));
        productTaskMap.forEach((processCode, task) -> context.appendShiftProcessLog(
                shiftOrder, ScheduleProcessLogSection.INVENTORY_ROLLING,
                this.buildRollingInventoryFormula(context, task)));
    }

    /**
     * 在机台分配完成后按班次记录库存滚动日志，确保日志使用实际落入各班次的计划量。
     *
     * @param context 排程上下文
     */
    private void appendShiftRollingInventory(C context) {
        Map<Integer, List<T>> shiftTaskMap = this.sortedLogTaskStream(context)
                .filter(Objects::nonNull)
                .filter(task -> task.getShiftOrder() != null)
                .collect(Collectors.groupingBy(ScheduleTaskDraftModel::getShiftOrder, TreeMap::new, Collectors.toList()));
        shiftTaskMap.forEach((shiftOrder, shiftTaskList) ->
                this.appendShiftRollingInventory(context, shiftOrder, shiftTaskList));
    }

    /**
     * 获取仅用于过程日志展示的待排任务流，不修改排程上下文中的实际任务顺序。
     *
     * @param context 排程上下文
     * @return 按待排名次稳定排序的任务流
     */
    private Stream<T> sortedLogTaskStream(C context) {
        if (context == null || context.getTaskDraftList() == null) {
            return Stream.empty();
        }
        return context.getTaskDraftList().stream().filter(Objects::nonNull).sorted(this.buildLogTaskComparator());
    }

    /**
     * 获取计划量服务实际计算顺序的任务流，不重新排序。
     *
     * @param context 排程上下文
     * @return 按计划量计算实际顺序排列的任务流
     */
    private Stream<T> planCalculationTaskStream(C context) {
        if (context == null || context.getTaskDraftList() == null) {
            return Stream.empty();
        }
        return context.getTaskDraftList().stream().filter(Objects::nonNull);
    }

    /**
     * 构建逐班实际库存计划量日志任务流，按实际计划量计算顺序输出。
     *
     * @param context 排程上下文
     * @return 按库存供应时长升序排列的计划量初算日志任务流
     */
    private Stream<T> planCalculationLogTaskStream(C context) {
        return this.planCalculationTaskStream(context)
                .sorted(Comparator.comparing(ScheduleTaskDraftModel::getPlanCalcOrderIndex,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ScheduleTaskDraftModel::getBusinessKey,
                                Comparator.nullsLast(Comparator.naturalOrder())));
    }

    /**
     * 构建过程日志任务排序器，以 TASK_SORT 名次为主，班次和业务键仅用于稳定兜底。
     *
     * @return 过程日志任务排序器
     */
    private Comparator<T> buildLogTaskComparator() {
        return Comparator.<T, Integer>comparing(ScheduleTaskDraftModel::getBaseSortIndex,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleTaskDraftModel::getShiftOrder, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleTaskDraftModel::getBusinessKey, Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /**
     * 构建班次库存滚动日志。
     *
     * @param context 排程上下文
     * @param task    当前产品班次任务
     * @return 中文库存滚动日志
     */
    private String buildRollingInventoryFormula(C context, T task) {
        return "库存滚动：" + this.domainAdapter.productName() + "代码=" + task.getProcessCode()
                + "，班次=" + task.getShiftOrder()
                + "，班初滚动库存=" + this.buildOpeningStockFormula(context, task);
    }

    /**
     * 汇总指定产品在目标班次任务链中的实际计划量，仅用于过程日志展示。
     *
     * @param context     排程上下文
     * @param processCode 产品代码
     * @param shiftOrder  目标班次顺序
     * @return 目标班次实际计划量
     */
    private BigDecimal resolveActualShiftPlanQty(C context, String processCode, Integer shiftOrder) {
        if (context == null || context.getTaskChainGroup() == null || StrUtil.isBlank(processCode)
                || shiftOrder == null) {
            return BigDecimal.ZERO;
        }
        return context.getTaskChainGroup().values().stream()
                .filter(Objects::nonNull)
                .flatMap(chain -> chain.toList().stream())
                .filter(Objects::nonNull)
                .filter(node -> Objects.equals(shiftOrder, node.getShiftOrder()))
                .filter(node -> node.getTask() != null
                        && Objects.equals(processCode, node.getTask().getProcessCode()))
                .map(node -> this.nvl(node.getPlanQty()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 将当前步骤即时产生的结构化证据转换为中文 FULL 事件。
     *
     * @param context  排程上下文
     * @param stepEnum 已完成步骤
     */
    private void appendFullStepDetail(C context, ScheduleStepEnum stepEnum) {
        if (ScheduleStepEnum.BOOTSTRAP == stepEnum) {
            this.appendBootstrapFullDetail(context);
        }
        String productName = this.domainAdapter.productName();
        if (ScheduleStepEnum.INVENTORY_PREDICT == stepEnum) {
            this.sortedLogTaskStream(context)
                    .filter(task -> StrUtil.isNotBlank(task.getProcessCode()))
                    .collect(Collectors.toMap(ScheduleTaskDraftModel::getProcessCode, task -> task,
                            (left, right) -> left, LinkedHashMap::new))
                    .keySet().stream()
                    .map(context.getStockForecastMap()::get)
                    .filter(Objects::nonNull)
                    .forEach(stock -> context.appendShiftFullProcessTrace(1,
                            ScheduleProcessLogSection.INVENTORY_ROLLING,
                            new ScheduleProcessTraceEvent(
                                    stepEnum.getDesc(),
                                    StrUtil.blankToDefault(stock.getProcessCode(), "未知" + productName),
                                    "班次库存滚动",
                                    "排程日前库存快照、前日首班计划和成型首班需求。",
                                    "六点库存=" + this.nvl(stock.getSixClockStockQty()) + "米，前日早班计划量="
                                            + this.nvl(stock.getFirstShiftPlanQty()) + "米，首班消耗量="
                                            + this.nvl(stock.getFirstShiftDemandQty()) + "米。",
                                    "滚动库存=max(六点库存+前日早班计划量-首班消耗量,0)。",
                                    this.buildInventoryFormula(stock),
                                    "滚动库存=" + this.nvl(stock.getRollingStockQty()) + "米。",
                                    "作为该" + productName + "首个待排任务的班初库存，并随任务逐班滚动。"
                            )));
        }
        this.appendUnrenderedRuleTrace(context, stepEnum);
        if (ScheduleStepEnum.MACHINE_ASSIGN == stepEnum) {
            this.sortedLogTaskStream(context)
                    .filter(task -> StrUtil.isNotBlank(this.resolveProcessUnplannedReasonDesc(task)))
                    .forEach(task -> {
                        String unplannedReasonDesc = this.resolveProcessUnplannedReasonDesc(task);
                        context.appendShiftFullProcessTrace(task.getShiftOrder(),
                                ScheduleProcessLogSection.UNPLANNED_TASK,
                                new ScheduleProcessTraceEvent(
                                        stepEnum.getDesc(), task.getBusinessKey(), "未排判定",
                                        this.domainAdapter.machineAssignFullTargetDesc(),
                                        "计划量=" + this.nvl(task.getPlanQty()) + "米。",
                                        this.domainAdapter.machineAssignFullActionDesc(),
                                        "候选机台逐项处理后仍有剩余量=" + this.nvl(task.getPlanQty()) + "米。",
                                        "未排原因=" + unplannedReasonDesc + "。",
                                        "写入未排记录和解释记录，不写入已排结果。"
                                ));
                    });
        }
    }

    /**
     * 记录批次初始化、有效参数及基础资料装载来源。
     *
     * @param context 排程上下文
     */
    private void appendBootstrapFullDetail(C context) {
        String productName = this.domainAdapter.productName();
        context.appendFullProcessTrace(new ScheduleProcessTraceEvent(
                ScheduleStepEnum.BOOTSTRAP.getDesc(), "批次级", "批次初始化",
                "自动排程请求和" + productName + "基础资料加载服务。",
                "批次=" + context.getBatchNo() + "，工厂=" + context.getFactoryCode() + "，排程日期="
                        + (context.getScheduleDate() == null ? "未提供" : context.getScheduleDate().toString()) + "。",
                this.domainAdapter.bootstrapFullInputDesc(),
                "来源任务=" + context.getSourceTaskDraftList().size() + "条，待排任务="
                        + context.getTaskDraftList().size() + "条，可用机台="
                        + context.getMachineCandidateList().size() + "台。",
                "初始化完成，参数=" + context.getParamMap().size() + "项，日志级别=" + context.getProcessLogLevel()
                        + this.domainAdapter.bootstrapFullOutputSuffix() + "。",
                "进入库存预测；所有后续事件沿用本批次和任务业务键。"
        ));
        context.getParamMap().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            ScheduleParamValueModel value = entry.getValue();
            context.appendFullProcessTrace(new ScheduleProcessTraceEvent(
                    ScheduleStepEnum.BOOTSTRAP.getDesc(), "批次级", "有效参数快照",
                    productName + "参数表或代码缺省值（" + entry.getKey() + "）。",
                    "配置值=" + StrUtil.blankToDefault(value.getParamValue(), "未配置") + "，默认值="
                            + StrUtil.blankToDefault(value.getDefaultValue(), "未配置") + "。",
                    "参数表有有效值时优先使用参数表，否则使用默认值。",
                    "有效值=" + StrUtil.blankToDefault(value.getEffectiveValue(), "未提供") + "，来源="
                            + StrUtil.blankToDefault(value.getSource(), "未提供") + "。",
                    "本批次固定使用有效值=" + StrUtil.blankToDefault(value.getEffectiveValue(), "未提供") + "。",
                    "供后续对应业务规则计算使用，批次运行中不再重新读取。"
            ));
        });
    }

    /**
     * 消费当前步骤新增的规则证据，保证同一证据只写入一次 FULL 日志。
     *
     * @param context  排程上下文
     * @param stepEnum 当前步骤
     */
    private void appendUnrenderedRuleTrace(C context, ScheduleStepEnum stepEnum) {
        context.getRuleTraceMap().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            R trace = entry.getValue();
            if (trace == null) {
                return;
            }
            int startIndex = context.getProcessRuleTraceCursorMap().getOrDefault(entry.getKey(), 0);
            List<? extends ScheduleRuleTraceItemModel> ruleHits = trace.getRuleHits();
            for (int index = startIndex; index < ruleHits.size(); index++) {
                ScheduleRuleTraceItemModel item = ruleHits.get(index);
                String ruleName = this.domainAdapter.resolveRuleName(item.getRuleCode());
                String resultName = this.domainAdapter.resolveRuleResultName(item.getResult());
                String evidenceText = ScheduleProcessEvidenceFormatter.format(item.getEvidence());
                context.appendShiftFullProcessTrace(this.resolveTaskShiftOrder(context, entry.getKey()),
                        this.resolveRuleProcessLogSection(stepEnum, item.getRuleCode()),
                        new ScheduleProcessTraceEvent(
                                stepEnum.getDesc(), entry.getKey(), ruleName,
                                "当前计算位置即时写入的结构化规则证据（" + item.getRuleCode() + "）。",
                                evidenceText,
                                "执行“" + ruleName + "”并保留调整前值、规则参数和业务条件。",
                                "按证据字段代入本规则：" + evidenceText,
                                "规则结果=" + resultName + "（" + item.getResult() + "）。",
                                this.resolveRuleDestination(stepEnum)
                        ));
            }
            context.getProcessRuleTraceCursorMap().put(entry.getKey(), ruleHits.size());
        });
    }

    /**
     * 将 FULL 规则证据映射到过程日志分区；班前工装释放独立展示在库存滚动之后。
     *
     * @param stepEnum 排程步骤
     * @param ruleCode 规则编码
     * @return 过程日志分区
     */
    private ScheduleProcessLogSection resolveRuleProcessLogSection(ScheduleStepEnum stepEnum, String ruleCode) {
        if (this.domainAdapter.isToolShiftPreReleaseRule(ruleCode)) {
            return ScheduleProcessLogSection.SHIFT_TOOL_PRE_RELEASE;
        }
        return this.resolveStepProcessLogSection(stepEnum);
    }

    /**
     * 获取规则证据在各步骤之后的结果去向。
     *
     * @param stepEnum 当前步骤
     * @return 中文结果去向
     */
    private String resolveRuleDestination(ScheduleStepEnum stepEnum) {
        switch (stepEnum) {
            case BOOTSTRAP:
                return "进入库存预测和计划量计算。";
            case INVENTORY_PREDICT:
                return "回写任务滚动库存并进入计划量计算。";
            case PLAN_CALC:
                return "完成任务和快照准备，进入逐班实际库存计划量计算。";
            case TASK_SORT:
                return "确定基础排序名次并进入机台分配。";
            case MACHINE_ASSIGN:
                return "更新机台、班次、数量或未排状态并进入落库。";
            default:
                return "写入结果和解释证据。";
        }
    }

    /**
     * 输出使用实际班初库存完成的计划量计算日志。
     *
     * @param context 排程上下文
     */
    private void appendActualPlanCalculationDetail(C context) {
        String productName = this.domainAdapter.productName();
        this.planCalculationLogTaskStream(context)
                .forEach(task -> {
                    if (this.isPostTailIntervalStockCoverageTask(task)) {
                        SchedulePostTailDecision decision = task.getPostTailDecision();
                        context.appendShiftProcessLog(task.getShiftOrder(),
                                ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                                "收尾后起排判定：" + productName
                                        + "代码={0}，班次={1}，班次{2}已收尾，当前为收尾后第{3}个班次，班次{4}起恢复排产，当前不排计划量。",
                                task.getProcessCode(), task.getShiftOrder(),
                                decision.getActualCloseOutShiftOrder(), decision.getIntervalShiftCount(),
                                decision.getRecoveryShiftOrder());
                        BigDecimal priorityBaseDemandQty = ScheduleDemandOnlyQuantityPolicy.enabled(task)
                                ? this.nvl(task.getCurrentShiftDemandQty())
                                : ScheduleDemandWindowSupport.resolveBasePriorityDemandQty(task);
                        context.appendShiftProcessLog(task.getShiftOrder(),
                                ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                                "收尾禁排与库存覆盖：{0}代码={1}，班次={2}，覆盖命中={3}，窗口班数={4}，逐班需求={5}，窗口需求={6}米，班初库存={7}米，优先基础缺口={8}米，禁排缺口={9}米，未排原因={10}。",
                                productName, task.getProcessCode(), task.getShiftOrder(),
                                task.getStockCoverageCovered(),
                                task.getStockCoverageWindow() == null
                                        ? null : task.getStockCoverageWindow().getShiftCount(),
                                task.getStockCoverageWindow() == null
                                        ? null : task.getStockCoverageWindow().getDemandQtyByOffset(),
                                task.getStockCoverageDemandQty(), task.getRollingStockQty(),
                                priorityBaseDemandQty.subtract(this.nvl(task.getRollingStockQty())).max(BigDecimal.ZERO),
                                task.getPostTailBlockedQty(), task.getUnplannedReasonCode());
                    } else if (this.isTwoShiftStockCoveredTask(task)) {
                        BigDecimal coverageShiftCount = task.getStockCoverageWindow() == null
                                || task.getStockCoverageWindow().getShiftCount() == null
                                ? BigDecimal.valueOf(2)
                                : task.getStockCoverageWindow().getShiftCount();
                        BigDecimal coverageDemandQty = this.domainAdapter.resolveStockCoverageDemandQty(task);
                        if (context.isTwoPhaseEnabled() && (this.nvl(task.getBaseRequestQty()).signum() > 0
                                || this.nvl(task.getTargetRequestQty()).signum() > 0)) {
                            context.appendShiftProcessLog(task.getShiftOrder(),
                                    ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                                    "库存覆盖判定：" + productName
                                            + "代码={0}，班次={1}，{2}={3}米，滚动库存={4}米，配置窗口已覆盖；优先基础请求={5}米，备库目标={6}米，按阶段和资源条件分配。",
                                    task.getProcessCode(), task.getShiftOrder(),
                                    this.commonLogFormatter.resolveStockCoverageProcessDemandLabel(coverageShiftCount),
                                    coverageDemandQty, task.getRollingStockQty(),
                                    task.getBaseRequestQty(), task.getTargetRequestQty());
                        } else {
                            context.appendShiftProcessLog(task.getShiftOrder(),
                                    ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                                    "库存覆盖判定：" + productName
                                            + "代码={0}，班次={1}，{2}={3}米，滚动库存={4}米，已被滚动库存覆盖，不需排产。",
                                    task.getProcessCode(), task.getShiftOrder(),
                                    this.commonLogFormatter.resolveStockCoverageProcessDemandLabel(coverageShiftCount),
                                    coverageDemandQty, task.getRollingStockQty());
                        }
                    } else {
                        if (this.isStockCoverageMissTask(task)
                                && !Boolean.TRUE.equals(task.getPostTailShiftBlocked())) {
                            this.appendStockCoverageMissLog(context, task);
                            this.appendDisabledExtraCreateLog(context, task);
                        }
                        if (this.needActualPlanFormulaLog(task)) {
                            context.appendShiftProcessLog(task.getShiftOrder(),
                                    ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                                    "实际库存计划量计算：{0}", this.buildPlanFormula(context, task));
                        }
                    }
                    this.appendShiftPlanConclusionLog(context, task);
                });
    }

    /**
     * 输出本班计划量结论，说明基础与备库各自是否排产以及零计划的具体原因。
     *
     * @param context 排程上下文
     * @param task    当前任务
     */
    private void appendShiftPlanConclusionLog(C context, T task) {
        if (task == null || task.isUnassigned() || StrUtil.isNotBlank(task.getUnplannedReasonCode())) {
            return;
        }
        BigDecimal planQty = this.nvl(task.getPlanQty());
        BigDecimal baseRequestQty = this.nvl(task.getBaseRequestQty());
        BigDecimal targetRequestQty = this.nvl(task.getTargetRequestQty());
        String codeLabel = this.domainAdapter.planConclusionCodeLabel();
        if (planQty.signum() > 0) {
            if (this.nvl(task.getExtraAssignQty()).signum() <= 0
                    && this.nvl(task.getExtraAdvanceQty()).signum() <= 0) {
                return;
            }
            context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                    "计划结论：" + codeLabel + "={0}，班次={1}，基础实排={2}米，备库实排={3}米，提前合并={4}米，机台={5}，本班计划量={6}米。",
                    task.getProcessCode(), task.getShiftOrder(), this.nvl(task.getBaseAssignQty()),
                    this.nvl(task.getExtraAssignQty()), this.nvl(task.getExtraAdvanceQty()),
                    StrUtil.blankToDefault(task.getMachineCode(), "-"), planQty);
            return;
        }
        boolean coverageMiss = this.isStockCoverageMissTask(task);
        if (targetRequestQty.signum() <= 0 && !coverageMiss) {
            return;
        }
        String baseReason = this.resolveZeroPlanBaseReason(task, baseRequestQty);
        String i18nPrefix = this.domainAdapter.twoPhaseReasonI18nPrefix();
        String extraReason = task.getTwoPhaseReasonCodes() == null ? "" : task.getTwoPhaseReasonCodes().stream()
                .map(reason -> I18nUtil.getMessage(i18nPrefix + reason))
                .distinct().collect(Collectors.joining("；"));
        if (StrUtil.isBlank(extraReason)) {
            Object disabledSwitch = context != null && context.getQualitySummary() != null
                    && task.getShiftOrder() != null
                    ? context.getQualitySummary().get(
                    ScheduleExtraCreateDomainPolicy.disabledShiftSummaryKey(task.getShiftOrder()))
                    : null;
            if (disabledSwitch != null
                    && baseRequestQty.signum() == 0
                    && (task.getExtraPolicy() == null || task.getExtraPolicy() == ScheduleExtraPolicy.ALLOW)) {
                extraReason = "纯备库新行开关" + disabledSwitch + "已关闭，未创建独立备库行";
            } else {
                extraReason = "未记录具体原因";
            }
        }
        context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                "计划结论：" + codeLabel + "={0}，班次={1}，基础请求={2}米（{3}），备库目标={4}米，"
                        + "本班计划量=0米；不排原因：{5}。",
                task.getProcessCode(), task.getShiftOrder(), baseRequestQty, baseReason, targetRequestQty, extraReason);
    }

    /**
     * 构造零计划任务在计划结论中的基础请求判定说明。
     *
     * @param task           当前任务
     * @param baseRequestQty 基础请求量
     * @return 基础请求判定说明
     */
    private String resolveZeroPlanBaseReason(T task, BigDecimal baseRequestQty) {
        if (baseRequestQty.signum() > 0) {
            return "基础请求" + baseRequestQty.toPlainString() + "米未承接";
        }
        String stockText = this.nvl(task.getRollingStockQty()).toPlainString();
        if (task.getBasePriorityDemandQty() != null) {
            BigDecimal priorityShifts = task.getBasePriorityShiftCount() == null
                    ? BigDecimal.valueOf(2) : task.getBasePriorityShiftCount();
            return "优先分配" + priorityShifts.stripTrailingZeros().toPlainString() + "班需求"
                    + this.nvl(task.getBasePriorityDemandQty()).toPlainString() + "米≤班初库存" + stockText + "米";
        }
        return "当班" + this.nvl(task.getCurrentShiftDemandQty()).toPlainString()
                + "米+下班" + this.nvl(task.getNextShiftDemandQty()).toPlainString()
                + "米≤班初库存" + stockText + "米";
    }

    /**
     * 判断任务是否明确记录了库存覆盖未命中。
     *
     * @param task 当前排程任务
     * @return 已执行覆盖判断且未命中时返回 {@code true}
     */
    private boolean isStockCoverageMissTask(T task) {
        return Boolean.FALSE.equals(task.getStockCoverageCovered()) && task.getStockCoverageDemandQty() != null;
    }

    /**
     * 输出覆盖窗口、库存和缺口的同口径逐班证据。
     *
     * @param context 排程上下文
     * @param task    当前排程任务
     */
    private void appendStockCoverageMissLog(C context, T task) {
        ScheduleStockCoverageWindowModel window = task.getStockCoverageWindow();
        BigDecimal coverageShiftCount = window == null || window.getShiftCount() == null
                ? BigDecimal.valueOf(2) : window.getShiftCount();
        Map<Integer, BigDecimal> demandQtyByOffset;
        if (window == null) {
            demandQtyByOffset = new LinkedHashMap<>();
            demandQtyByOffset.put(0, this.nvl(task.getCurrentShiftDemandQty()));
            demandQtyByOffset.put(1, this.nvl(task.getNextShiftDemandQty()));
        } else {
            demandQtyByOffset = window.getDemandQtyByOffset();
        }
        BigDecimal coverageDemandQty = window == null || window.getTotalDemandQty() == null
                ? this.nvl(task.getStockCoverageDemandQty()) : window.getTotalDemandQty();
        BigDecimal rollingStockQty = this.nvl(task.getRollingStockQty());
        BigDecimal stockGapQty = coverageDemandQty.subtract(rollingStockQty);
        BigDecimal twoShiftDemandQty = task.getTwoShiftDemandQty() == null
                ? this.nvl(task.getCurrentShiftDemandQty()).add(this.nvl(task.getNextShiftDemandQty()))
                : task.getTwoShiftDemandQty();
        BigDecimal twoShiftStockGapQty = twoShiftDemandQty.subtract(rollingStockQty);
        String paramCode = window == null || StrUtil.isBlank(window.getParamCode())
                ? "两班兼容窗口" : window.getParamCode();
        int extrapolatedStartOffset = window == null || window.getExtrapolatedStartOffset() == null
                ? -1 : window.getExtrapolatedStartOffset();
        BigDecimal extrapolatedShiftCount = window == null || window.getExtrapolatedShiftCount() == null
                ? BigDecimal.ZERO : window.getExtrapolatedShiftCount();
        BigDecimal extrapolatedDemandQty = window == null
                ? BigDecimal.ZERO : this.nvl(window.getExtrapolatedDemandQtyPerShift());
        context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                "库存覆盖未命中：" + this.domainAdapter.productName()
                        + "代码={0}，班次={1}，参数={2}，覆盖班数={3}，逐班需求偏移量={4}，"
                        + "CLASS8后外推起始偏移={5}、班数={6}、单班={7}米，窗口需求合计={8}米，"
                        + "班初滚动库存={9}米，库存缺口={10}米；两班需求={11}米、两班库存差={12}米、两班覆盖={13}。",
                task.getProcessCode(), task.getShiftOrder(), paramCode,
                coverageShiftCount.stripTrailingZeros().toPlainString(),
                demandQtyByOffset, extrapolatedStartOffset,
                extrapolatedShiftCount.stripTrailingZeros().toPlainString(), extrapolatedDemandQty,
                coverageDemandQty, rollingStockQty, stockGapQty, twoShiftDemandQty, twoShiftStockGapQty,
                twoShiftStockGapQty.compareTo(BigDecimal.ZERO) <= 0);
    }

    /**
     * 说明基础请求为零且纯备库新行开关未启用时未建立独立备库行。
     *
     * @param context 排程上下文
     * @param task    当前排程任务
     */
    private void appendDisabledExtraCreateLog(C context, T task) {
        if (!context.isTwoPhaseEnabled() || task.getBaseRequestQty() == null
                || task.getBaseRequestQty().signum() != 0 || context.getQualitySummary() == null
                || (task.getExtraPolicy() != null && task.getExtraPolicy() != ScheduleExtraPolicy.ALLOW)
                || this.nvl(task.getPlanQty()).signum() != 0) {
            return;
        }
        boolean hasTarget = task.getTargetRequestQty() != null && task.getTargetRequestQty().signum() > 0;
        BigDecimal coverageGap = this.nvl(task.getStockCoverageDemandQty())
                .subtract(this.nvl(task.getRollingStockQty()));
        boolean hasCoverageMiss = Boolean.FALSE.equals(task.getStockCoverageCovered())
                && coverageGap.signum() > 0;
        if (!hasTarget && !hasCoverageMiss) {
            return;
        }
        if (task.getShiftOrder() == null) {
            return;
        }
        Object disabledSwitch = context.getQualitySummary()
                .get(ScheduleExtraCreateDomainPolicy.disabledShiftSummaryKey(task.getShiftOrder()));
        if (disabledSwitch == null) {
            return;
        }
        if (hasTarget) {
            context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                    "两阶段备库判定：" + this.domainAdapter.productName()
                            + "代码={0}，基础请求为0米，备库目标={1}米；纯备库新行开关{2}未启用，未创建独立备库行。",
                    task.getProcessCode(), task.getTargetRequestQty(), disabledSwitch);
            return;
        }
        String loggedKey = ScheduleExtraCreateDomainPolicy.disabledLoggedSummaryKey(
                task.getShiftOrder(), task.getBusinessKey());
        if (Boolean.TRUE.equals(context.getQualitySummary().get(loggedKey))) {
            return;
        }
        context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.PLAN_QTY_CALCULATION,
                "两阶段备库判定：" + this.domainAdapter.productName()
                        + "代码={0}，基础请求为0米，未覆盖起排缺口={1}米；纯备库新行开关{2}未启用，未创建独立备库行。",
                task.getProcessCode(), coverageGap, disabledSwitch);
    }

    /**
     * 判断任务是否同时命中收尾后禁排和库存覆盖。
     *
     * @param task 当前排程任务
     * @return 命中返回 {@code true}
     */
    private boolean isPostTailIntervalStockCoverageTask(T task) {
        if (task == null || task.getPostTailDecision() == null
                || !Boolean.TRUE.equals(task.getPostTailDecision().getBlocked())
                || !Boolean.TRUE.equals(task.getPostTailDecision().getCloseOutConfirmed())
                || task.getPostTailDecision().getActualCloseOutShiftOrder() == null
                || task.getPostTailDecision().getIntervalShiftCount() == null
                || task.getPostTailDecision().getRecoveryShiftOrder() == null) {
            return false;
        }
        SchedulePostTailCloseOutState closeOutState = task.getPostTailCloseOutState();
        return closeOutState != null && Boolean.TRUE.equals(closeOutState.getConfirmed());
    }

    /**
     * 判断任务是否为库存覆盖后无需排产任务，不以任务是否已分配机台为前提。
     *
     * @param task 当前排程任务
     * @return 库存覆盖窗口已由滚动库存覆盖且无计划量时返回 {@code true}
     */
    private boolean isTwoShiftStockCoveredTask(T task) {
        return task != null && StrUtil.isBlank(task.getUnplannedReasonCode())
                && !Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && Boolean.TRUE.equals(this.domainAdapter.resolveStockCoverageCovered(task))
                && (task.getPlanQty() == null || task.getPlanQty().compareTo(BigDecimal.ZERO) <= 0);
    }

    /**
     * 判断任务是否需要输出实际库存计划量公式。
     *
     * @param task 当前排程任务
     * @return 需要输出公式时返回 {@code true}
     */
    private boolean needActualPlanFormulaLog(T task) {
        if (task == null || task.isUnassigned() || StrUtil.isNotBlank(task.getUnplannedReasonCode())) {
            return false;
        }
        return task.getPlanQty() != null && task.getPlanQty().compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * 输出机台确认后的最终计划量 FULL 事件。
     *
     * @param context 排程上下文
     * @param task    已完成机台确认的任务
     */
    private void appendFinalPlanCalculationFullDetail(C context, T task) {
        context.appendShiftFullProcessTrace(task.getShiftOrder(), ScheduleProcessLogSection.TOOL_LIMIT,
                this.buildPlanCalculationFullEvent(context, task, true));
    }

    /**
     * 构建计划量初算或机台确认后的最终计划量 FULL 事件。
     *
     * @param context            排程上下文
     * @param task               排程任务
     * @param finalRecalculation 是否为机台确认后的最终重算
     * @return 计划量计算过程事件
     */
    private ScheduleProcessTraceEvent buildPlanCalculationFullEvent(C context, T task, boolean finalRecalculation) {
        return new ScheduleProcessTraceEvent(
                finalRecalculation ? ScheduleStepEnum.MACHINE_ASSIGN.getDesc()
                        : ScheduleStepEnum.PLAN_CALC.getDesc(),
                task.getBusinessKey(), finalRecalculation ? "最终计划量重算（选机后计划量定稿）" : "计划量初算",
                "成型来源任务、滚动库存、施工资料、本批次参数和即时规则证据。",
                this.domainAdapter.productName() + "=" + task.getProcessCode() + "，班次=" + task.getShiftOrder()
                        + "，当班成型需求=" + this.nvl(task.getCurrentShiftDemandQty()) + "米，保证范围需求="
                        + this.nvl(task.getGuardDemandQty()) + "米，库存抵扣="
                        + this.nvl(task.getStockDeductQty()) + "米。",
                "依次执行需求汇总、库存抵扣、新规格/实验规格、损耗、最小起排、卷长取整、工装和产能约束。",
                this.buildPlanFormula(context, task),
                "当前最终计划量=" + this.nvl(task.getPlanQty()) + "米，未排标记="
                        + (task.isUnassigned() ? "是" : "否") + "。",
                finalRecalculation ? "进入结果、未排和解释记录的数量分摊。" : "进入任务排序和机台候选计算。"
        );
    }

    /**
     * 将 FULL 规则证据步骤映射到班次过程日志分区。
     *
     * @param stepEnum 排程步骤
     * @return 过程日志分区
     */
    private ScheduleProcessLogSection resolveStepProcessLogSection(ScheduleStepEnum stepEnum) {
        if (ScheduleStepEnum.INVENTORY_PREDICT == stepEnum) {
            return ScheduleProcessLogSection.INVENTORY_ROLLING;
        }
        if (ScheduleStepEnum.MACHINE_ASSIGN == stepEnum) {
            return ScheduleProcessLogSection.MACHINE_SELECTION;
        }
        return ScheduleProcessLogSection.PLAN_QTY_CALCULATION;
    }

    /**
     * 根据任务业务键定位规则证据所属班次。
     *
     * @param context     排程上下文
     * @param businessKey 任务业务键
     * @return 班次顺序；无法定位时返回 {@code null} 并按批次级输出
     */
    private Integer resolveTaskShiftOrder(C context, String businessKey) {
        return context.getTaskDraftList().stream()
                .filter(Objects::nonNull)
                .filter(task -> Objects.equals(businessKey, task.getBusinessKey()))
                .filter(task -> task.getShiftOrder() != null)
                .map(ScheduleTaskDraftModel::getShiftOrder)
                .findFirst().orElse(null);
    }

    /**
     * 构建库存预测的实际计算公式。
     *
     * @param stock 库存预测结果
     * @return 中文公式文本
     */
    private String buildInventoryFormula(StockForecast stock) {
        BigDecimal rawRollingStock = this.nvl(stock.getSixClockStockQty())
                .add(this.nvl(stock.getFirstShiftPlanQty()))
                .subtract(this.nvl(stock.getFirstShiftDemandQty()));
        return "库存滚动：" + this.domainAdapter.productName() + "代码=" + stock.getProcessCode()
                + "，班次=1，班初滚动库存=六点库存"
                + this.nvl(stock.getSixClockStockQty()).toPlainString() + "+前日早班计划量"
                + this.nvl(stock.getFirstShiftPlanQty()).toPlainString() + "-成型消耗"
                + this.nvl(stock.getFirstShiftDemandQty()).toPlainString() + "="
                + rawRollingStock.toPlainString();
    }

    /**
     * 判断任务是否已经完成收尾双候选含损耗计算。
     *
     * @param task 当前收尾任务
     * @return 双候选字段均已写入时返回 {@code true}
     */
    private boolean hasTailLossCandidates(T task) {
        return task != null && (this.domainAdapter.isTailFlagYes(task.getTailFlag())
                || Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag()))
                && task.getTailPlanCandidateQty() != null
                && task.getTailPlanLossAddQty() != null
                && task.getTailLimitQty() != null
                && task.getTailLimitCandidateQty() != null
                && task.getTailLimitLossAddQty() != null;
    }

    /**
     * 构建收尾成型余量汇总明细，说明胎胚去重和长度换算口径。
     *
     * @param context 排程上下文
     * @param task    当前计划组任务
     * @return 收尾余量汇总明细；非收尾任务返回空字符串
     */
    private String buildTailBalanceDetail(C context, T task) {
        if (task == null || (!this.domainAdapter.isTailFlagYes(task.getTailFlag())
                && !Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag()))) {
            return StrUtil.EMPTY;
        }
        Map<String, BigDecimal> embryoRemainQtyMap = new LinkedHashMap<>();
        SchedulePlanTaskGroup<T> taskGroup = context == null || context.getPlanTaskGroupMap() == null
                ? null : context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        if (taskGroup != null && taskGroup.getSourceTaskList() != null) {
            taskGroup.getSourceTaskList().stream()
                    .filter(Objects::nonNull)
                    .filter(sourceTask -> this.domainAdapter.tailRemainQty(sourceTask) != null)
                    .forEach(sourceTask -> embryoRemainQtyMap.putIfAbsent(this.resolveEmbryoKey(sourceTask),
                            this.domainAdapter.tailRemainQty(sourceTask)));
        }
        BigDecimal productLength = this.nvl(this.domainAdapter.productLength(task));
        boolean appendTailDetail = this.domainAdapter.alwaysAppendTailLimitSource()
                || this.hasTailLossCandidates(task);
        String tailCandidateDetail = appendTailDetail
                ? this.resolveTailLimitSource(task) + this.buildTailLossCandidateDetail(task)
                : StrUtil.EMPTY;
        if (embryoRemainQtyMap.isEmpty()) {
            BigDecimal remainQty = this.nvl(this.domainAdapter.tailRemainQty(task));
            BigDecimal tailLimitQty = task.getTailLimitQty() == null
                    ? remainQty.multiply(productLength)
                    : this.nvl(task.getTailLimitQty());
            return "，收尾余量汇总=" + remainQty.toPlainString()
                    + "条，收尾上限=" + tailLimitQty.toPlainString() + "米"
                    + tailCandidateDetail;
        }
        String embryoRemainText = embryoRemainQtyMap.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue().toPlainString())
                .collect(Collectors.joining(","));
        BigDecimal totalRemainQty = embryoRemainQtyMap.values().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal tailLimitQty = task.getTailLimitQty() == null
                ? totalRemainQty.multiply(productLength)
                : this.nvl(task.getTailLimitQty());
        return "，收尾余量汇总=" + embryoRemainText + "=" + totalRemainQty.toPlainString()
                + "条，收尾上限=" + totalRemainQty.toPlainString() + "×" + this.domainAdapter.tailLengthLabel()
                + productLength.toPlainString() + "=" + tailLimitQty.toPlainString() + "米"
                + tailCandidateDetail;
    }

    /**
     * 构建收尾计划量和收尾上限分别含损耗后取最小值的过程说明。
     *
     * @param task 当前收尾任务
     * @return 双候选公式文本
     */
    private String buildTailLossCandidateDetail(T task) {
        if (!this.hasTailLossCandidates(task)) {
            return StrUtil.EMPTY;
        }
        BigDecimal planBaseQty = task.getTailPlanCandidateQty().subtract(task.getTailPlanLossAddQty());
        BigDecimal selectedQty = task.getTailPlanCandidateQty().min(task.getTailLimitCandidateQty());
        return "，收尾含损耗计划候选=min(计划量" + planBaseQty.toPlainString()
                + "+计划损耗补量" + task.getTailPlanLossAddQty().toPlainString()
                + "=" + task.getTailPlanCandidateQty().toPlainString()
                + ",收尾上限" + task.getTailLimitQty().toPlainString()
                + "+收尾损耗补量" + task.getTailLimitLossAddQty().toPlainString()
                + "=" + task.getTailLimitCandidateQty().toPlainString()
                + ")=" + selectedQty.toPlainString();
    }

    /**
     * 解析收尾上限来源，用于区分成型余量和停产前计划汇总回退口径。
     *
     * @param task 当前任务
     * @return 来源说明
     */
    private String resolveTailLimitSource(T task) {
        if (StrUtil.isNotBlank(task.getTailLimitSource())) {
            return "FORMING_PLAN_FALLBACK".equals(task.getTailLimitSource())
                    ? "（上限来源=停产前原始成型计划汇总）" : "（上限来源=成型余量）";
        }
        BigDecimal remainQty = this.domainAdapter.tailRemainQty(task);
        if (Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && (remainQty == null || this.nvl(remainQty).compareTo(BigDecimal.ZERO) <= 0)) {
            return "（上限来源=停产前原始成型计划汇总）";
        }
        return "（上限来源=成型余量）";
    }

    /**
     * 解析过程日志汇总使用的胎胚键。
     *
     * @param task 来源任务
     * @return 去除首尾空格后的胎胚编码；胎胚编码为空时使用任务业务键
     */
    private String resolveEmbryoKey(T task) {
        if (task == null) {
            return null;
        }
        String embryoCode = StrUtil.trim(task.getEmbryoCode());
        if (StrUtil.isNotBlank(embryoCode)) {
            return embryoCode;
        }
        return task.getBusinessKey();
    }

    /**
     * 格式化新规格汇总日志中的需求量，统一保留两位小数。
     *
     * @param quantity 待格式化需求量
     * @return 两位小数的需求量文本
     */
    private String formatNewSpecDemandQty(BigDecimal quantity) {
        return this.commonLogFormatter.formatNewSpecDemandQty(quantity);
    }

    /**
     * 构建开产班次的过程日志说明。
     *
     * @param context 排程上下文
     * @param task    排程任务
     * @return 开产说明；非开产任务返回空字符串
     */
    private String buildStartupPlanDetail(C context, T task) {
        if (context == null || task == null || task.getShiftOrder() == null
                || context.getStartupShiftOrderSet() == null
                || !context.getStartupShiftOrderSet().contains(task.getShiftOrder())) {
            return "";
        }
        return "，是否开产=true，开产日期="
                + SixShiftWorkCalendarUtil.resolveProductionDate(
                context.getScheduleDate(), task.getShiftOrder())
                + "，开产班次=班次" + task.getShiftOrder()
                + "，开产保证范围不按排产深度计算";
    }

    /**
     * 构建库存供应时长的实际代入公式。
     *
     * @param task 排程任务
     * @return 中文公式文本
     */
    private String buildSupplyHoursFormula(T task) {
        return this.commonLogFormatter.buildSupplyHoursFormula(task);
    }

    /**
     * 构建库存抵扣的实际代入公式。
     *
     * @param task 排程任务
     * @return 中文库存抵扣公式
     */
    private String buildStockDeductFormula(T task) {
        BigDecimal rollingStockQty = this.nvl(task.getRollingStockQty());
        BigDecimal stockDeductQty = this.nvl(task.getStockDeductQty());
        if (!Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag())
                && Boolean.TRUE.equals(this.domainAdapter.resolveStockCoverageCovered(task))) {
            BigDecimal coverageDemandQty = this.nvl(this.domainAdapter.resolveStockCoverageDemandQty(task));
            String coverageRelation = coverageDemandQty.compareTo(rollingStockQty) < 0 ? "<" : "=";
            BigDecimal coverageShiftCount = task.getStockCoverageWindow() == null
                    || task.getStockCoverageWindow().getShiftCount() == null
                    ? BigDecimal.valueOf(2)
                    : task.getStockCoverageWindow().getShiftCount();
            String conclusion = task.getBaseRequestQty() != null
                    && (this.nvl(task.getBaseRequestQty()).signum() > 0
                    || this.nvl(task.getTargetRequestQty()).signum() > 0)
                    ? "米，配置窗口已覆盖；两阶段请求独立判断。" : "米，不需排产。";
            return "库存抵扣判断：" + this.commonLogFormatter.resolveStockCoverageFormulaDemandLabel(coverageShiftCount)
                    + coverageDemandQty.stripTrailingZeros().toPlainString() + "米"
                    + coverageRelation + "班初滚动库存" + rollingStockQty.stripTrailingZeros().toPlainString()
                    + conclusion;
        }
        BigDecimal currentShiftDemandQty = this.nvl(task.getCurrentShiftDemandQty());
        BigDecimal guardDemandQty = this.nvl(task.getGuardDemandQty());
        return "库存抵扣（默认策略）=min(班初滚动库存" + rollingStockQty.toPlainString()
                + "米" + this.domainAdapter.stockDeductFormulaComma()
                + "当班成型需求" + currentShiftDemandQty.toPlainString() + "米+保证范围需求"
                + guardDemandQty.toPlainString() + "米)=" + stockDeductQty.toPlainString() + "米。";
    }

    /**
     * 判断任务是否命中新规格规则。
     *
     * @param task 排程任务
     * @return {@code true} 表示新规格
     */
    private boolean isNewSpec(T task) {
        return this.commonLogFormatter.isNewSpec(task);
    }

    /**
     * 判断任务是否命中量试/试制对应的实验规格规则。
     *
     * @param task 排程任务
     * @return {@code true} 表示量试/试制
     */
    private boolean isExperimentSpec(T task) {
        return this.commonLogFormatter.isExperimentSpec(task);
    }

    /**
     * 展示库存保证班数，避免日志中出现空值。
     *
     * @param guardShiftCount 库存保证班数
     * @return 可展示的库存保证班数
     */
    private String displayGuardShiftCount(BigDecimal guardShiftCount) {
        return this.commonLogFormatter.displayGuardShiftCount(guardShiftCount);
    }

    /**
     * 格式化成型来源机台数量和去重后的编码列表。
     *
     * @param machineText  来源机台编码，使用英文逗号分隔
     * @param machineLabel 日志中的机台名称
     * @return 机台数量及编码展示文本
     */
    private String displayMachineSummary(String machineText, String machineLabel) {
        return this.commonLogFormatter.displayMachineSummary(machineText, machineLabel);
    }

    /**
     * 格式化库存供应时长并追加小时单位。
     *
     * @param supplyHours 库存供应时长
     * @return 去除无意义末尾零后的时长文本
     */
    private String displaySupplyHours(BigDecimal supplyHours) {
        return this.commonLogFormatter.displaySupplyHours(supplyHours);
    }

    /**
     * 格式化成型备库窗口班次明细。
     *
     * @param windowQtyMap             窗口班次到换算后长度的映射
     * @param currentFormingShiftOrder 当前任务成型班次
     * @param effectiveGuardShiftCount 当前任务最终有效备库班数
     * @return 合计及按班次顺序排列的明细
     */
    private String displayGuardWindow(Map<Integer, BigDecimal> windowQtyMap, Integer currentFormingShiftOrder,
                                      BigDecimal effectiveGuardShiftCount) {
        return this.commonLogFormatter.displayGuardWindow(windowQtyMap, currentFormingShiftOrder,
                effectiveGuardShiftCount);
    }

    /**
     * 追加实际参与的计划量调整项。
     *
     * @param terms 调整项文本集合
     * @param name  调整项名称
     * @param value 调整值
     */
    private void appendSignedTerm(List<String> terms, String name, BigDecimal value) {
        this.commonLogFormatter.appendSignedTerm(terms, name, value);
    }

    /**
     * 追加候选机台的筛选汇总和实际评分明细。
     *
     * @param context 排程上下文
     * @param task    排程任务
     */
    private void appendMachineCandidateDetail(C context, T task) {
        List<M> candidateList = context.getCandidateTraceMap()
                .getOrDefault(task.getBusinessKey(), Collections.emptyList());
        if (ScheduleProcessLogLevel.FULL == context.getProcessLogLevel()) {
            candidateList.forEach(candidate -> {
                String evidenceText = ScheduleProcessEvidenceFormatter.format(candidate.getFilterEvidence());
                context.appendShiftFullProcessTrace(task.getShiftOrder(), ScheduleProcessLogSection.MACHINE_SELECTION,
                        new ScheduleProcessTraceEvent(
                                ScheduleStepEnum.MACHINE_ASSIGN.getDesc(), task.getBusinessKey(), "候选机台逐项过滤",
                                this.domainAdapter.machineCandidateFullEvidenceDesc(),
                                "机台=" + StrUtil.blankToDefault(candidate.getMachineCode(), "未提供") + "，计划量="
                                        + this.nvl(task.getPlanQty()) + "米，过滤证据=" + evidenceText + "。",
                                this.domainAdapter.machineCandidateFullRuleDesc(),
                                "逐项检查结果由过滤策略现场写入候选证据，本日志直接翻译该证据，不重新计算：" + evidenceText,
                                candidate.isFiltered() ? "机台被拒绝；原因="
                                        + StrUtil.blankToDefault(candidate.getFilterReasonDesc(), "未提供具体原因") + "。"
                                        : "机台通过全部启用的过滤规则。",
                                candidate.isFiltered() ? "保留为拒绝证据，不参与后续评分。" : "进入逐评分项计算和机台优选。"
                        ));
                if (!candidate.isFiltered() && candidate.getScoreResult() != null) {
                    candidate.getScoreResult().getScoreItems().forEach((scoreCode, scoreValue) ->
                            context.appendShiftFullProcessTrace(task.getShiftOrder(),
                                    ScheduleProcessLogSection.MACHINE_SELECTION,
                                    new ScheduleProcessTraceEvent(
                                            ScheduleStepEnum.MACHINE_ASSIGN.getDesc(), task.getBusinessKey(),
                                            this.resolveScoreItemName(scoreCode),
                                            "机台评分策略、任务输入、候选机台状态和参数权重（评分项编码=" + scoreCode + "）。",
                                            "机台=" + candidate.getMachineCode() + "，计划量=" + this.nvl(task.getPlanQty())
                                                    + "米，剩余产能=" + this.nvl(candidate.getRemainCapacity()) + "米。",
                                            "评分值由当前评分策略按本批次权重和候选输入现场计算，并写入结构化评分结果。",
                                            "评分项=" + scoreCode + "，现场计算得分=" + this.nvl(scoreValue) + "。",
                                            "本评分项得分=" + this.nvl(scoreValue) + "；候选总分="
                                                    + this.nvl(candidate.getScoreResult().getTotalScore()) + "。",
                                            "与该机台其他评分项求和后参加最终机台比较。"
                                    )));
                }
            });
        }
        Map<String, List<String>> filteredMachineMap = candidateList.stream()
                .filter(ScheduleMachineCandidateModel::isFiltered)
                .collect(Collectors.groupingBy(
                        candidate -> StrUtil.blankToDefault(candidate.getFilterReasonDesc(), "未提供原因"),
                        LinkedHashMap::new,
                        Collectors.mapping(ScheduleMachineCandidateModel::getMachineCode, Collectors.toList())));
        if (!filteredMachineMap.isEmpty()) {
            context.appendShiftProcessLog(task.getShiftOrder(), ScheduleProcessLogSection.MACHINE_SELECTION,
                    "机台筛选：" + this.domainAdapter.productName() + "代码={0}，已过滤机台={1}",
                    task.getProcessCode(), filteredMachineMap);
        }
        candidateList.stream().filter(candidate -> !candidate.isFiltered())
                .forEach(candidate -> context.appendShiftProcessLog(task.getShiftOrder(),
                        ScheduleProcessLogSection.MACHINE_SELECTION, this.buildScoreDetail(task, candidate)));
        if (ScheduleProcessLogLevel.FULL == context.getProcessLogLevel()) {
            context.appendShiftFullProcessTrace(task.getShiftOrder(), ScheduleProcessLogSection.MACHINE_SELECTION,
                    new ScheduleProcessTraceEvent(
                            ScheduleStepEnum.MACHINE_ASSIGN.getDesc(), task.getBusinessKey(), "最终机台选择",
                            "通过过滤的候选机台、各项评分、总分以及当前机台和班次状态。",
                            "通过候选=" + candidateList.stream().filter(candidate -> !candidate.isFiltered())
                                    .map(candidate -> candidate.getMachineCode() + "=" + this.nvl(candidate.getScore()))
                                    .collect(Collectors.joining("，", "[", "]")) + "。",
                            "优先选择总分最优机台；总分并列时沿用既有策略的稳定顺序和连续生产决胜口径。",
                            "比较候选总分与并列决胜条件后，回写任务机台。",
                            "最终机台=" + StrUtil.blankToDefault(task.getMachineCode(), "未选中") + "，班次="
                                    + task.getShiftOrder() + "。",
                            StrUtil.isBlank(task.getMachineCode())
                                    ? "进入顺延或未排处理。"
                                    : "进入工装预校验、计划量定稿、产能扣减和工装账本结算。"
                    ));
        }
    }

    /**
     * 获取评分项中文名称。
     *
     * @param scoreCode 评分项编码
     * @return 评分项中文名称
     */
    private String resolveScoreItemName(String scoreCode) {
        Map<String, String> scoreNameMap = new LinkedHashMap<>();
        scoreNameMap.put("capacityScore", "剩余产能适配评分");
        scoreNameMap.put("mainGlueScore", "主胶料连续评分");
        scoreNameMap.put("baseGlueScore", "基部胶连续评分");
        scoreNameMap.put("mouthPlateScore", "口型连续评分");
        scoreNameMap.put("switchCostScore", "切换成本评分");
        scoreNameMap.put("fixedScore", "定点生产评分");
        return scoreNameMap.getOrDefault(scoreCode, "补充评分项（" + scoreCode + "）");
    }

    /**
     * 构建候选机台的中文评分明细。
     *
     * @param task      排程任务
     * @param candidate 候选机台
     * @return 中文评分文本
     */
    private String buildScoreDetail(T task, M candidate) {
        Map<String, BigDecimal> scoreItems = candidate.getScoreResult() == null
                ? Collections.emptyMap() : candidate.getScoreResult().getScoreItems();
        int baseGlueCount = calculateGlueIntersectionCount(
                parseGlueCodeSet(task.getBaseGlueCode()),
                parseGlueCodeSet(candidate.getTailBaseGlueCode()));
        return "机台评分：" + this.domainAdapter.productName() + "代码=" + task.getProcessCode()
                + "，机台=" + candidate.getMachineCode()
                + "，剩余产能适配（计划量=" + this.nvl(task.getPlanQty()).toPlainString() + "，剩余产能="
                + this.nvl(candidate.getRemainCapacity()).toPlainString() + "）得分="
                + this.scoreValue(scoreItems, "capacityScore")
                + "，主胶料连续（当前=" + StrUtil.blankToDefault(task.getGlueCode(), "无") + "，链尾="
                + StrUtil.blankToDefault(candidate.getTailMainGlueCode(), "无") + "）得分="
                + this.scoreValue(scoreItems, "mainGlueScore")
                + "，基部胶相同个数=" + baseGlueCount + "，得分=" + this.scoreValue(scoreItems, "baseGlueScore")
                + "，口型连续得分=" + this.scoreValue(scoreItems, "mouthPlateScore")
                + "，切换成本（小时=" + this.nvl(candidate.getSwitchCostHours()).toPlainString() + "）得分="
                + this.scoreValue(scoreItems, "switchCostScore") + "，定点生产得分="
                + this.scoreValue(scoreItems, "fixedScore")
                + "，总分=" + this.nvl(candidate.getScore()).toPlainString();
    }

    /**
     * 将逗号分隔的胶料编码拆分为去重集合，消除 TM/TC 胶料工具类重复。
     *
     * @param codeText 逗号分隔的胶料编码文本
     * @return 去重后的胶料编码集合
     */
    private static Set<String> parseGlueCodeSet(String codeText) {
        if (codeText == null || codeText.trim().isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> codeSet = new HashSet<>();
        for (String item : codeText.split(",")) {
            String trimmedValue = item == null ? "" : item.trim();
            if (!trimmedValue.isEmpty()) {
                codeSet.add(trimmedValue);
            }
        }
        return codeSet;
    }

    /**
     * 计算两个去重胶料编码集合的交集元素数量。
     *
     * @param leftSet  左侧集合
     * @param rightSet 右侧集合
     * @return 交集元素数量
     */
    private static int calculateGlueIntersectionCount(Set<String> leftSet, Set<String> rightSet) {
        if (leftSet == null || leftSet.isEmpty() || rightSet == null || rightSet.isEmpty()) {
            return 0;
        }
        int intersectionCount = 0;
        for (String item : leftSet) {
            if (rightSet.contains(item)) {
                intersectionCount++;
            }
        }
        return intersectionCount;
    }

    /**
     * 获取评分项值并转为普通数字文本。
     *
     * @param scoreItems 评分项集合
     * @param scoreKey   评分项键
     * @return 普通数字文本
     */
    private String scoreValue(Map<String, BigDecimal> scoreItems, String scoreKey) {
        return this.commonLogFormatter.scoreValue(scoreItems, scoreKey);
    }

    /**
     * 将空胎胚号转换为可追溯的中文占位文本。
     *
     * @param embryoCode 胎胚号
     * @return 可展示胎胚号
     */
    private String displayEmbryoCode(String embryoCode) {
        return this.commonLogFormatter.displayEmbryoCode(embryoCode);
    }

    /**
     * 空数值按零处理。
     *
     * @param value 数值
     * @return 非空数值
     */
    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
