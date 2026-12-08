package com.zlt.aps.common.engine.schedule.engine;

import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.core.utils.BigDecimalUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 从真实来源、已偏移窗口和成型日历构建公共窗口证明。
 *
 * <p>停放上下限、生产起止时点与期限净请求裁量已按业务确认下线：本支撑类只负责
 * 需求归集（参数化覆盖窗口、真实保证需求兼容路径）、需求侧窗口证明与来源权重；
 * 备库数量上限由目标、产能、工装与成型余量额度在数量计算器中约束。</p>
 */
public final class ScheduleExtraCreateWindowSupport {
    /**
     * 纯备库新行支持的最远成型逻辑班，不作为普通基础排程的覆盖参数上限。
     */
    public static final int MAX_FORMING_LOGICAL_SHIFT_ORDER = 15;

    private ScheduleExtraCreateWindowSupport() {
    }

    /**
     * 解析纯备库与阶段3预加载所需的日历边界，保留CLASS1至CLASS8快照且最多准备到CLASS15。
     * 此处只限制额外日历的资源范围，不校验普通任务的覆盖窗口，也不截断业务需求。
     *
     * @param tasks 本批任务及其冻结的参数化覆盖窗口或需求计算窗口
     * @return CLASS8至CLASS15范围内的最远成型逻辑班
     */
    public static int resolveMaxFormingLogicalShiftOrder(List<? extends ScheduleTaskDraftModel> tasks) {
        long endShift = tasks.stream().filter(Objects::nonNull)
                .mapToLong(task -> Math.max(
                        approvedWindowEndShift(task),
                        resolveGuardWindowMaxLogicalShift(task)))
                .max().orElse(8L);
        return (int) Math.max(8L, Math.min(MAX_FORMING_LOGICAL_SHIFT_ORDER, endShift));
    }

    /**
     * 解析单任务需求计算保证窗口覆盖的最远成型逻辑班次。
     *
     * @param task 待排任务草稿
     * @return 最远成型逻辑班次，无窗口时返回0
     */
    private static long resolveGuardWindowMaxLogicalShift(ScheduleTaskDraftModel task) {
        if (task == null || task.getFormingGuardWindowQtyMap() == null
                || task.getFormingGuardWindowQtyMap().isEmpty()) {
            return 0L;
        }
        return task.getFormingGuardWindowQtyMap().keySet().stream()
                .filter(Objects::nonNull)
                .mapToLong(Integer::longValue)
                .max().orElse(0L);
    }

    /**
     * 判断实际纯备库候选能否在支持范围内证明整份批准窗口；不修改普通任务或窗口。
     *
     * @param task 已确认零基础且有正备库请求的候选
     * @return 批准窗口是否在CLASS15以内；无覆盖窗口的特殊规格沿用原兼容路径
     */
    public static boolean isApprovedWindowSupported(ScheduleTaskDraftModel task) {
        return approvedWindowEndShift(task) <= MAX_FORMING_LOGICAL_SHIFT_ORDER;
    }

    /**
     * 以long解析单任务批准窗口终点，不对普通覆盖参数施加纯备库范围限制。
     *
     * @param task 冻结覆盖窗口的任务
     * @return 有效窗口的终点；窗口缺失或基础字段无效返回零
     */
    private static long approvedWindowEndShift(ScheduleTaskDraftModel task) {
        return approvedWindowEndShift(task == null ? null : task.getStockCoverageWindow(),
                task == null ? null : task.getFormingLogicalShiftOrder());
    }

    private static long approvedWindowEndShift(ScheduleStockCoverageWindowModel window, Integer startShift) {
        if (window == null || window.getShiftCount() == null || window.getShiftCount().signum() <= 0
                || startShift == null || startShift <= 0) {
            return 0;
        }
        return (long) startShift + window.resolveSlotCount() - 1L;
    }

    /**
     * 独立新行按已冻结的参数化库存覆盖窗口重建损耗前净请求，不沿用普通库存覆盖清零后的全量请求。
     * 优先分配基础需求必须已被库存覆盖，且未命中库存覆盖起排门禁或纯试制按需禁扩增。
     *
     * @param context 工作区 @param task 零基础普通候选 @param <T> 任务类型
     * @return 参数化覆盖窗口需求减班初库存后的正缺口；覆盖命中、基础未满足或资料不足返回0
     */
    public static <T extends ScheduleTaskDraftModel> BigDecimal resolveRequest(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        if (task == null || Boolean.TRUE.equals(task.getStockCoverageCovered())
                || ScheduleDemandOnlyQuantityPolicy.enabled(task)) {
            return BigDecimal.ZERO;
        }
        BigDecimal stock = BigDecimalUtils.valueOf(task.getRollingStockQty()).max(BigDecimal.ZERO);
        BigDecimal baseDemand = ScheduleDemandWindowSupport.resolveBasePriorityDemandQty(task);
        if (baseDemand.compareTo(stock) > 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal demand = task.getStockCoverageWindow() == null
                ? actualGuardDemandByShift(context, task).values().stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                : approvedDemandTotal(task);
        return demand.subtract(stock).max(BigDecimal.ZERO);
    }

    /**
     * 按显式偏移与压缩外推段计算整窗需求，避免尚未筛选的超长窗口按班展开。
     * 显式零值或空值也占用偏移位置，不再由外推均值补回；范围外偏移不参与。
     *
     * @param task 冻结批准窗口的任务
     * @return 整份窗口的非负需求合计，不受纯备库CLASS15支持范围截断
     */
    private static BigDecimal approvedDemandTotal(ScheduleTaskDraftModel task) {
        if (approvedWindowEndShift(task) == 0) {
            return BigDecimal.ZERO;
        }
        ScheduleStockCoverageWindowModel window = task.getStockCoverageWindow();
        Map<Integer, BigDecimal> quantities = window.getDemandQtyByOffset() == null
                ? Collections.emptyMap() : window.getDemandQtyByOffset();
        int slotCount = Math.max(window.resolveSlotCount(), 1);
        BigDecimal explicitDemand = quantities.entrySet().stream()
                .filter(entry -> entry.getKey() != null && entry.getKey() >= 0
                        && entry.getKey() < slotCount)
                .map(entry -> BigDecimalUtils.valueOf(entry.getValue()).max(BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (window.getExtrapolatedStartOffset() == null || window.getExtrapolatedShiftCount() == null
                || window.getExtrapolatedShiftCount().signum() <= 0) {
            return explicitDemand;
        }
        BigDecimal startOffset = BigDecimal.valueOf(Math.max(0, window.getExtrapolatedStartOffset()));
        BigDecimal endOffset = window.getShiftCount().min(startOffset.add(window.getExtrapolatedShiftCount()));
        if (endOffset.compareTo(startOffset) <= 0) {
            return explicitDemand;
        }
        long startLong = startOffset.longValue();
        long endCeilLong = endOffset.setScale(0, RoundingMode.CEILING).longValue();
        BigDecimal overriddenShifts = quantities.keySet().stream().filter(Objects::nonNull)
                .filter(offset -> offset >= startLong && offset < endCeilLong)
                .map(offset -> endOffset.subtract(BigDecimal.valueOf(offset))
                        .min(BigDecimal.ONE).max(BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal effectiveExtShifts = endOffset.subtract(startOffset)
                .subtract(overriddenShifts).max(BigDecimal.ZERO);
        return explicitDemand.add(BigDecimalUtils.valueOf(window.getExtrapolatedDemandQtyPerShift())
                .max(BigDecimal.ZERO).multiply(effectiveExtShifts));
    }

    /**
     * 按当前批次参数化覆盖窗口展开已批准需求；窗口缺失时使用特殊规格真实保证需求兼容路径。
     *
     * @param context 工作区
     * @param task 已匹配来源工艺的候选
     * @param <T> 任务类型
     * @return 按成型逻辑班升序的候选需求
     */
    private static <T extends ScheduleTaskDraftModel> Map<Integer, BigDecimal> candidateDemandByShift(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        if (task.getStockCoverageWindow() != null) {
            return approvedDemandByShift(task);
        }
        return actualGuardDemandByShift(context, task);
    }

    /**
     * 展开本批已冻结的库存覆盖窗口。覆盖窗口之外的保证需求不得混入纯备库候选。
     *
     * @param task 已冻结库存覆盖窗口的候选
     * @param <T>  任务类型
     * @return 按成型逻辑班升序的批准需求
     */
    private static <T extends ScheduleTaskDraftModel> Map<Integer, BigDecimal> approvedDemandByShift(T task) {
        Map<Integer, BigDecimal> demand = new TreeMap<>();
        long endShift = approvedWindowEndShift(task);
        if (endShift == 0 || endShift > MAX_FORMING_LOGICAL_SHIFT_ORDER) {
            return demand;
        }
        int startShift = task.getFormingLogicalShiftOrder();
        ScheduleStockCoverageWindowModel window = task.getStockCoverageWindow();
        for (int logicalShift = startShift; logicalShift <= endShift; logicalShift++) {
            BigDecimal approvedQuantity = approvedDemandQtyByOffset(window, logicalShift - startShift);
            if (approvedQuantity.signum() > 0) {
                demand.put(logicalShift, approvedQuantity);
            }
        }
        return demand;
    }

    /**
     * 按逻辑班直接读取来源覆盖窗口的单班需求，避免来源权重逐班重复展开整份窗口。
     * 显式偏移（包括零值和空值）优先于外推段；窗口外班次不参与。
     *
     * @param task         来源任务及其冻结覆盖窗口
     * @param logicalShift 待读取的成型逻辑班
     * @return 该班非负需求；窗口缺失或班次不在窗口内返回零
     */
    private static BigDecimal approvedDemandQtyAtShift(ScheduleTaskDraftModel task, int logicalShift) {
        ScheduleStockCoverageWindowModel window = ScheduleDemandWindowSupport.resolveSourceCoverageWindow(task);
        long endShift = approvedWindowEndShift(window, task == null ? null : task.getFormingLogicalShiftOrder());
        if (endShift == 0 || logicalShift > MAX_FORMING_LOGICAL_SHIFT_ORDER
                || logicalShift < task.getFormingLogicalShiftOrder() || logicalShift > endShift) {
            return BigDecimal.ZERO;
        }
        return approvedDemandQtyByOffset(window, logicalShift - task.getFormingLogicalShiftOrder());
    }

    /**
     * 读取已校验窗口中的单个偏移；供整窗展开和来源单班权重共同复用。
     *
     * @param window 已通过范围校验的批准窗口
     * @param offset 已确认位于窗口内的相对班次偏移
     * @return 显式需求优先、外推需求补充后的非负米数
     */
    private static BigDecimal approvedDemandQtyByOffset(ScheduleStockCoverageWindowModel window, int offset) {
        Map<Integer, BigDecimal> demandQtyByOffset = window.getDemandQtyByOffset();
        if (demandQtyByOffset != null && demandQtyByOffset.containsKey(offset)) {
            return BigDecimalUtils.valueOf(demandQtyByOffset.get(offset)).max(BigDecimal.ZERO);
        }
        BigDecimal factor = window.resolveExtrapolatedShiftFactor(offset);
        if (factor.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal perShift = BigDecimalUtils.valueOf(window.getExtrapolatedDemandQtyPerShift()).max(BigDecimal.ZERO);
        return factor.compareTo(BigDecimal.ONE) >= 0 ? perShift : perShift.multiply(factor);
    }

    /**
     * 特殊规格没有参数化库存覆盖快照时，沿用CLASS1至CLASS8的真实保证需求口径。
     *
     * @param context 工作区
     * @param task    已匹配来源工艺的候选
     * @param <T>     任务类型
     * @return 按成型逻辑班升序的真实保证需求
     */
    private static <T extends ScheduleTaskDraftModel> Map<Integer, BigDecimal> actualGuardDemandByShift(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        Map<Integer, BigDecimal> demand = new TreeMap<>();
        SchedulePlanTaskGroup<T> group = context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        if (group == null || task.getFormingGuardWindowQtyMap() == null
                || task.getFormingLogicalShiftOrder() == null || task.getGuardShiftCount() == null
                || task.getGuardShiftCount().signum() <= 0) {
            return demand;
        }
        long guardSlotCount = task.getGuardShiftCount().setScale(0, RoundingMode.CEILING).longValue();
        Map<String, List<T>> sources = groupSourcesByFormingKey(context, group);
        task.getFormingGuardWindowQtyMap().entrySet().stream()
                .filter(entry -> entry.getKey() != null && entry.getKey() >= 1 && entry.getKey() <= 8)
                .filter(entry -> entry.getKey() >= task.getFormingLogicalShiftOrder()
                        && (long) entry.getKey() <= (long) task.getFormingLogicalShiftOrder() + guardSlotCount)
                .forEach(entry -> {
                    int logical = entry.getKey();
                    BigDecimal raw = resolveSourceDemandForLogicalShift(sources, task.getProcessCode(), logical);
                    BigDecimal quantity = raw.min(BigDecimalUtils.valueOf(entry.getValue()));
                    if (quantity.signum() > 0) {
                        demand.put(logical, quantity);
                    }
                });
        return demand;
    }

    /**
     * 阶段 3 专用：使用本批 S1~S6 需求计算产出的成型保证窗口（含 CLASS8 后外推需求）提取延伸需求，
     * 按工艺兼容的同规格来源（formingSourceKey）去重取最大后跨来源累加，并跳过显式停产的成型班次。
     *
     * @param context 排程上下文
     * @param task    本班已有规格任务
     * @param <T>     任务类型
     * @return 按成型逻辑班升序的需求计算需求映射
     */
    public static <T extends ScheduleTaskDraftModel> NavigableMap<Integer, BigDecimal> resolveAdvanceDemandByShift(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        NavigableMap<Integer, BigDecimal> demand = new TreeMap<>();
        if (context == null || task == null) {
            return demand;
        }
        Integer startShiftValue = resolveAdvanceStartShift(task);
        SchedulePlanTaskGroup<T> group = context.getPlanTaskGroupMap() == null
                ? null : context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        if (group == null || startShiftValue == null) {
            return demand;
        }
        int startShift = Math.max(1, startShiftValue);
        if (startShift > MAX_FORMING_LOGICAL_SHIFT_ORDER) {
            return demand;
        }
        Map<String, List<T>> sources = groupRealDemandSourcesByFormingKey(context, group, task);
        if (sources.isEmpty()) {
            return demand;
        }
        for (int logical = startShift; logical <= MAX_FORMING_LOGICAL_SHIFT_ORDER; logical++) {
            if (isAdvanceFormingShiftClosed(context, logical)) {
                continue;
            }
            BigDecimal quantity = resolveAdvanceDemandForLogicalShift(sources, task.getProcessCode(), logical);
            if (quantity.signum() > 0) {
                demand.put(logical, quantity);
            }
        }
        return demand;
    }

    /**
     * 兼容历史调用入口：委托给 {@link #resolveAdvanceDemandByShift(ScheduleContextModel, ScheduleTaskDraftModel)}。
     *
     * @param context 排程上下文
     * @param task    本班已有规格任务
     * @param <T>     任务类型
     * @return 按成型逻辑班升序的需求计算需求映射
     */
    public static <T extends ScheduleTaskDraftModel> NavigableMap<Integer, BigDecimal> resolveRealFormingDemandByShift(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        return resolveAdvanceDemandByShift(context, task);
    }

    private static Integer resolveAdvanceStartShift(ScheduleTaskDraftModel task) {
        if (task.getFormingLogicalShiftOrder() != null) {
            return task.getFormingLogicalShiftOrder();
        }
        if (task.getFormingGuardWindowQtyMap() == null || task.getFormingGuardWindowQtyMap().isEmpty()) {
            return null;
        }
        return task.getFormingGuardWindowQtyMap().keySet().stream()
                .filter(Objects::nonNull)
                .filter(shift -> shift >= 1)
                .min(Integer::compareTo)
                .orElse(null);
    }

    private static <T extends ScheduleTaskDraftModel> boolean isAdvanceFormingShiftClosed(
            ScheduleContextModel<T, ?, ?, ?, ?> context, int logical) {
        if (context.isFormingCalendarExplicitClosedInitialized()) {
            Set<Integer> explicitClosedSet = context.getFormingCalendarExplicitClosedShiftSet();
            return explicitClosedSet != null && explicitClosedSet.contains(logical);
        }
        Map<Integer, Boolean> calendarOpenMap = context.getExtraCreateFormingCalendarOpenMap();
        return logical <= 8 && calendarOpenMap != null && Boolean.FALSE.equals(calendarOpenMap.get(logical));
    }

    private static <T extends ScheduleTaskDraftModel> Map<String, List<T>> groupRealDemandSourcesByFormingKey(
            ScheduleContextModel<T, ?, ?, ?, ?> context, SchedulePlanTaskGroup<T> currentGroup, T currentTask) {
        Map<String, List<T>> sources = new LinkedHashMap<>();
        Set<T> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        groupSourcesByFormingKey(context, currentGroup).forEach((key, list) -> {
            List<T> bucket = new ArrayList<>(list);
            sources.put(key, bucket);
            seen.addAll(bucket);
        });
        String processCode = currentTask.getProcessCode();
        if (StrUtil.isBlank(processCode)) {
            return sources;
        }
        if (context.getPlanTaskGroupMap() != null) {
            for (SchedulePlanTaskGroup<T> otherGroup : context.getPlanTaskGroupMap().values()) {
                if (otherGroup == null || otherGroup == currentGroup || otherGroup.getSourceTaskList() == null) {
                    continue;
                }
                if (otherGroup.getAggregateTask() != null
                        && Boolean.TRUE.equals(otherGroup.getAggregateTask().getFormingShutdownCloseOutFlag())) {
                    continue;
                }
                appendMatchingFormingSources(sources, seen, otherGroup.getSourceTaskList(), context, currentTask);
            }
        }
        if (context.getSourceTaskDraftList() != null && !context.getSourceTaskDraftList().isEmpty()) {
            appendMatchingFormingSources(sources, seen, context.getSourceTaskDraftList(), context, currentTask);
        }
        return sources;
    }

    private static <T extends ScheduleTaskDraftModel> void appendMatchingFormingSources(
            Map<String, List<T>> target,
            Set<T> seen,
            List<T> candidateSources,
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            T currentTask) {
        String processCode = currentTask.getProcessCode();
        for (T source : candidateSources) {
            if (source == null || !seen.add(source)
                    || Boolean.TRUE.equals(source.getFormingShutdownCloseOutFlag())
                    || !Objects.equals(source.getFormingSourceScheduleDate(), context.getScheduleDate())
                    || !Objects.equals(source.getProcessCode(), processCode)
                    || !isCompatibleAdvanceProcess(currentTask, source)) {
                continue;
            }
            String formingSourceKey = source.getFormingSourceKey();
            if (StrUtil.isBlank(formingSourceKey)) {
                continue;
            }
            target.computeIfAbsent(formingSourceKey, key -> new ArrayList<>()).add(source);
        }
    }

    private static boolean isCompatibleAdvanceProcess(ScheduleTaskDraftModel currentTask,
                                                      ScheduleTaskDraftModel candidateSource) {
        return isCompatibleNonBlankCode(currentTask.getMouthPlateCode(), candidateSource.getMouthPlateCode())
                && isCompatibleNonBlankCode(currentTask.getGlueCode(), candidateSource.getGlueCode())
                && isCompatibleNonBlankCode(currentTask.getBaseGlueCode(), candidateSource.getBaseGlueCode());
    }

    private static boolean isCompatibleNonBlankCode(String expected, String actual) {
        if (StrUtil.isBlank(expected) || StrUtil.isBlank(actual)) {
            return true;
        }
        return Objects.equals(expected.trim(), actual.trim());
    }

    private static <T extends ScheduleTaskDraftModel> Map<String, List<T>> groupSourcesByFormingKey(
            ScheduleContextModel<T, ?, ?, ?, ?> context, SchedulePlanTaskGroup<T> group) {
        if (group.getSourceTaskList() == null) {
            return Collections.emptyMap();
        }
        return group.getSourceTaskList().stream()
                .filter(Objects::nonNull)
                .filter(source -> Objects.equals(source.getFormingSourceScheduleDate(), context.getScheduleDate()))
                .filter(source -> StrUtil.isNotBlank(source.getFormingSourceKey())
                        || StrUtil.isNotBlank(source.getBusinessKey()))
                .collect(Collectors.groupingBy(source -> StrUtil.isNotBlank(source.getFormingSourceKey())
                        ? source.getFormingSourceKey() : source.getBusinessKey()));
    }

    private static <T extends ScheduleTaskDraftModel> BigDecimal resolveSourceDemandForLogicalShift(
            Map<String, List<T>> sources, String processCode, int logical) {
        return sources.values().stream()
                .map(sourceList -> resolveRawFormingBucketDemandForLogicalShift(sourceList, processCode, logical))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static <T extends ScheduleTaskDraftModel> BigDecimal resolveAdvanceDemandForLogicalShift(
            Map<String, List<T>> sources, String processCode, int logical) {
        return sources.values().stream()
                .map(sourceList -> resolveSourceBucketDemandForLogicalShift(sourceList, processCode, logical))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static <T extends ScheduleTaskDraftModel> BigDecimal resolveSourceBucketDemandForLogicalShift(
            List<T> sourceList, String processCode, int logical) {
        boolean hasComputedGuardWindow = sourceList.stream()
                .anyMatch(source -> source.getFormingGuardWindowQtyMap() != null
                        && !source.getFormingGuardWindowQtyMap().isEmpty());
        if (hasComputedGuardWindow) {
            return sourceList.stream()
                    .map(source -> source.getFormingGuardWindowQtyMap() == null
                            ? null : source.getFormingGuardWindowQtyMap().get(logical))
                    .filter(Objects::nonNull)
                    .map(qty -> BigDecimalUtils.valueOf(qty).max(BigDecimal.ZERO))
                    .reduce(BigDecimal.ZERO, BigDecimal::max);
        }
        return resolveRawFormingBucketDemandForLogicalShift(sourceList, processCode, logical);
    }

    private static <T extends ScheduleTaskDraftModel> BigDecimal resolveRawFormingBucketDemandForLogicalShift(
            List<T> sourceList, String processCode, int logical) {
        if (logical > 8) {
            return BigDecimal.ZERO;
        }
        return sourceList.stream()
                .filter(source -> Objects.equals(source.getFormingClassProductCodeMap().get(logical), processCode))
                .map(source -> BigDecimalUtils.valueOf(source.getFormingClassQtyMap().get(logical))
                        .multiply(BigDecimalUtils.valueOf(source.getFormingClassLengthMap().get(logical))))
                .reduce(BigDecimal.ZERO, BigDecimal::max);
    }

    /**
     * 将新行来源权重限定为本次合格的真实消费班；同一来源的派生快照只向稳定锚点归属一次。
     *
     * @param group 当前计划组 @param task 已确认工艺 @param proof 窗口证明
     * @param <T>   来源任务类型
     * @return 含所有来源键的独立权重表；不符合窗口的来源权重为0
     */
    public static <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> sourceWeights(
            SchedulePlanTaskGroup<T> group, T task, ScheduleExtraCreateWindowProof proof) {
        if (task.getStockCoverageWindow() != null) {
            return approvedSourceWeights(group, task, proof.getEligibleFormingShiftOrders());
        }
        return sourceWeights(group, task, proof.getEligibleFormingShiftOrders());
    }

    /**
     * 普通覆盖分配权重可能全为0，独立新行必须按批准窗口内真实消费重建来源权重。
     *
     * @param context 工作区 @param task 当前候选 @param <T> 任务类型
     * @return 本次独立备库请求的来源权重，不修改原始需求量
     */
    public static <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> requestSourceWeights(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task) {
        SchedulePlanTaskGroup<T> group = context.getPlanTaskGroupMap().get(task.getPlanGroupKey());
        if (task.getStockCoverageWindow() != null) {
            return approvedSourceWeights(group, task, candidateDemandByShift(context, task).keySet());
        }
        return sourceWeights(group, task, candidateDemandByShift(context, task).keySet());
    }

    /**
     * 根据来源各自冻结的覆盖窗口重建解释权重，同源同班取最大值并归属稳定锚点。
     *
     * @param group  当前计划组
     * @param task   已匹配来源工艺的候选
     * @param shifts 本次参与计算的成型逻辑班
     * @param <T>    来源任务类型
     * @return 含全部来源业务键的独立权重表
     */
    private static <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> approvedSourceWeights(
            SchedulePlanTaskGroup<T> group, T task, Collection<Integer> shifts) {
        Map<String, BigDecimal> weights = new LinkedHashMap<>();
        if (group == null || group.getSourceTaskList() == null) {
            return weights;
        }
        group.getSourceTaskList().stream().filter(Objects::nonNull)
                .forEach(source -> weights.put(source.getBusinessKey(), BigDecimal.ZERO));
        group.getSourceTaskList().stream().filter(Objects::nonNull)
                .collect(Collectors.groupingBy(source -> {
                    String formingSourceKey = source.getFormingSourceKey();
                    return formingSourceKey == null || formingSourceKey.trim().isEmpty()
                            ? source.getBusinessKey() : formingSourceKey;
                }))
                .values().forEach(sources -> {
                    T anchor = sources.stream().min(java.util.Comparator.comparing(
                            ScheduleTaskDraftModel::getBusinessKey)).orElse(null);
                    if (anchor == null) {
                        return;
                    }
                    BigDecimal weight = shifts.stream().distinct().map(logical -> sources.stream()
                                    .filter(source -> Objects.equals(source.getProcessCode(), task.getProcessCode()))
                                    .map(source -> approvedDemandQtyAtShift(source, logical))
                                    .max(BigDecimal::compareTo).orElse(BigDecimal.ZERO))
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                    weights.put(anchor.getBusinessKey(), weight);
                });
        return weights;
    }

    /**
     * @param group 来源组 @param task 工艺候选 @param shifts 合法消费班 @param <T> 任务类型 @return 来源权重
     */
    private static <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> sourceWeights(
            SchedulePlanTaskGroup<T> group, T task, Collection<Integer> shifts) {
        Map<String, BigDecimal> weights = new LinkedHashMap<>();
        group.getSourceTaskList().forEach(source -> weights.put(source.getBusinessKey(), BigDecimal.ZERO));
        group.getSourceTaskList().stream().collect(Collectors.groupingBy(source -> source.getFormingSourceKey() == null
                ? source.getBusinessKey() : source.getFormingSourceKey())).values().forEach(sources -> {
            T anchor = sources.stream().min(java.util.Comparator.comparing(
                    ScheduleTaskDraftModel::getBusinessKey)).orElse(null);
            if (anchor != null) {
                BigDecimal weight = shifts.stream().distinct().map(logical ->
                                sources.stream().filter(source -> Objects.equals(
                                                source.getFormingClassProductCodeMap().get(logical), task.getProcessCode()))
                                        .map(source -> BigDecimalUtils.valueOf(source.getFormingClassQtyMap().get(logical))
                                                .multiply(BigDecimalUtils.valueOf(source.getFormingClassLengthMap().get(logical))))
                                        .reduce(BigDecimal.ZERO, BigDecimal::max))
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                weights.put(anchor.getBusinessKey(), weight);
            }
        });
        return weights;
    }

    /**
     * 从来源及已批准窗口构建需求侧窗口证明（窗口范围、成型日历与口型白名单）。
     *
     * @param context 工作区 @param task 已试排候选 @param machine 目标机台 @param <T> 任务类型
     * @return 需求侧窗口证明，不修改上下文
     */
    public static <T extends ScheduleTaskDraftModel> ScheduleExtraCreateWindowProof evaluate(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task, ScheduleMachineCandidateModel machine) {
        return new ScheduleExtraCreateWindowGuard().evaluate(windowRequest(context, task, machine));
    }

    /**
     * 从来源及已批准窗口组装窗口输入，供需求侧证明使用。
     *
     * @param context 工作区 @param task 候选 @param machine 目标机台 @param <T> 任务类型
     * @return 独立的窗口输入，不修改上下文
     */
    private static <T extends ScheduleTaskDraftModel> ScheduleExtraCreateWindowRequest windowRequest(
            ScheduleContextModel<T, ?, ?, ?, ?> context, T task, ScheduleMachineCandidateModel machine) {
        ScheduleExtraCreateWindowRequest request = new ScheduleExtraCreateWindowRequest();
        request.setCurrentFormingLogicalShiftOrder(task.getFormingLogicalShiftOrder());
        ScheduleStockCoverageWindowModel stockCoverageWindow = task.getStockCoverageWindow();
        BigDecimal guardShiftCount = stockCoverageWindow == null
                ? BigDecimalUtils.valueOf(task.getGuardShiftCount()).max(BigDecimal.ZERO)
                : BigDecimalUtils.valueOf(stockCoverageWindow.getShiftCount()).subtract(BigDecimal.ONE).max(BigDecimal.ZERO);
        request.setGuardShiftCount(guardShiftCount);
        request.setMouthPlateCode(task.getMouthPlateCode());
        request.setAllowedMouthPlateCodes(machine.getMouthPlateCodes());
        request.setConfiguredMouthPlateCodes(context.getConfiguredMouthPlateCodeSet() == null
                ? Collections.emptySet() : context.getConfiguredMouthPlateCodeSet());
        // 压出CLASS1为中班，对应成型CLASS2；这里按同时段检查，不能再次应用供料偏移。
        request.setProductionWindowFormingCalendarOpen(
                context.getExtraCreateFormingCalendarOpenMap().get(task.getShiftOrder() + 1));
        List<ScheduleExtraCreateDemandSlice> slices = new ArrayList<>();
        candidateDemandByShift(context, task).entrySet().forEach(entry -> {
            int logical = entry.getKey();
            ScheduleExtraCreateDemandSlice slice = new ScheduleExtraCreateDemandSlice();
            slice.setFormingLogicalShiftOrder(logical);
            slice.setDemandQty(entry.getValue());
            slice.setRealDemand(logical <= 8);
            slice.setApprovedDemand(stockCoverageWindow != null);
            slice.setExtrapolatedDemand(logical > 8);
            slice.setCalendarOpen(context.getExtraCreateFormingCalendarOpenMap().get(logical));
            slices.add(slice);
        });
        request.setDemandSlices(slices);
        return request;
    }
}
