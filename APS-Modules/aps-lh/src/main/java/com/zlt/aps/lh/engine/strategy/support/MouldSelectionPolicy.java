package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import lombok.Getter;
import org.apache.commons.lang3.StringUtils;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 指定模具偏好及候选调用作用域，不分配资源、不修改全局模具顺序。
 *
 * @author APS
 * @date 2026/11/17
 */
public final class MouldSelectionPolicy {
    /**
     * 前日指定来源。
     */
    public static final String PREVIOUS_PLAN = "前日交替计划";
    /**
     * 月计划指定来源。
     */
    public static final String MONTH_PLAN = "月计划备注";
    /**
     * 既有排序来源。
     */
    public static final String DEFAULT = "现有分配顺序";

    /**
     * 禁止实例化。
     */
    private MouldSelectionPolicy() {
    }

    /**
     * 解析精确历史来源和 SKU 所属月计划备注，并缓存不可变解析结果。
     *
     * @param context 当前上下文
     * @param sku 候选物料状态
     * @param machineCode 候选运行侧
     * @return 保序的指定偏好
     */
    public static Preference preference(LhScheduleContext context, SkuScheduleDTO sku, String machineCode) {
        LhMouldChangePlan plan = context.getMouldSelectionSourcePlan();
        PreviousAlternatePlanReleaseEvent event = context.getActivePreviousAlternateEvent();
        if (!matches(context, plan, sku, machineCode)) {
            plan = event == null ? null : event.getPlan();
        }
        if (!matches(context, plan, sku, machineCode)) {
            event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
            plan = event == null ? null : event.getPlan();
            if (plan != null) {
                LhMouldChangePlan sourcePlan = plan;
                boolean consumed = context.getMachineAssignmentMap().getOrDefault(machineCode, Collections.emptyList())
                        .stream().anyMatch(result -> context.getPreviousAlternateResultPlanMap().get(result) == sourcePlan);
                if (consumed) {
                    plan = null;
                }
            }
        }
        if (!matches(context, plan, sku, machineCode)) {
            plan = null;
        }
        String remark = sku.getMonthPlanRemark();
        if (remark == null && sku.getMonthPlanYear() != null && sku.getMonthPlanMonth() != null) {
            FactoryMonthPlanProductionFinalResult month = MonthPlanDateResolver.resolvePlan(context,
                    sku.getMaterialCode(), sku.getProductStatus(),
                    LocalDate.of(sku.getMonthPlanYear(), sku.getMonthPlanMonth(), 1));
            remark = month == null ? null : month.getRemark();
        }
        List<String> key = Arrays.asList(plan == null ? null : String.valueOf(plan.getId()), plan == null ? null : plan.getMouldCode(),
                plan == null ? null : plan.getChangeMouldType(), remark);
        Preference cached = context.getMouldSelectionPreferenceCache().get(key);
        if (cached == null) {
            cached = new Preference(plan, remark);
            context.getMouldSelectionPreferenceCache().put(key, cached);
        }
        return cached;
    }

    /**
     * 精确核对历史运行侧和后物料状态。
     *
     * @param context 排程上下文
     * @param plan 历史计划
     * @param sku 后物料候选
     * @param machineCode 运行侧
     * @return 是否同一历史目标
     */
    private static boolean matches(LhScheduleContext context, LhMouldChangePlan plan,
            SkuScheduleDTO sku, String machineCode) {
        return plan != null && StringUtils.equals(machineCode, plan.getLhMachineCode())
                && context.matchesPreviousAlternateAfterMaterial(plan, sku.getMaterialCode(), sku.getProductStatus());
    }

    /**
     * 读取动作前实际组：有效运行态绑定优先，已释放机台按前序真实结果或冻结历史事实取组。
     *
     * @param context 本轮结果及模具账本
     * @param machineCode 运行侧
     * @return 完整原组副本
     */
    public static LinkedHashSet<String> actualMoulds(LhScheduleContext context, String machineCode) {
        if (context.getMouldResourceContext() != null) {
            LinkedHashSet<String> bound = context.getMouldResourceContext().resolveMachineBoundMouldCodes(machineCode);
            if (!bound.isEmpty()) {
                return bound;
            }
        }
        List<LhScheduleResult> assigned = context.getMachineAssignmentMap().getOrDefault(machineCode,
                Collections.emptyList());
        LhScheduleResult latest = assigned.stream().filter(Objects::nonNull)
                .filter(result -> "0".equals(result.getDataSource()) && ShiftFieldUtil.resolveScheduledQty(result) > 0)
                .max(Comparator.comparing(LhScheduleResult::getSpecEndTime, Comparator.nullsFirst(Date::compareTo)))
                .orElse(null);
        if (latest != null) {
            return LhMouldCodeUtil.splitMouldCode(latest.getMouldCode());
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
        if (event != null && !event.getOriginalMouldCodes().isEmpty()) {
            return new LinkedHashSet<>(event.getOriginalMouldCodes());
        }
        return LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machineCode);
    }

    /**
     * 使用已有模具内核只读生成有限完整候选，未就绪时返回空集合。
     *
     * @param context 当前上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param resourceTime 资源查询时刻
     * @return 按偏好排列的合法动作组合
     */
    public static List<MouldSelectionDecision> candidates(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine, Date resourceTime) {
        if (context.getMouldResourceContext() == null) {
            context.setMouldResourceContext(MouldResourceContext.from(context));
        }
        return context.getMouldResourceContext().previewSelectionCandidates(sku, machine, resourceTime,
                Collections.emptySet());
    }

    /**
     * 开启历史来源作用域，包含没有活动释放事件的历史组合。
     *
     * @param context 当前上下文
     * @param plan 本次历史来源
     * @return 退出时恢复原调用身份的作用域
     */
    public static Scope sourceScope(LhScheduleContext context, LhMouldChangePlan plan) {
        return new Scope(context, plan, context.getActiveMouldSelections());
    }

    /**
     * 开启时间轴或提交所使用的精确模具决定作用域。
     *
     * @param context 当前上下文
     * @param decisions 各运行侧不可变决定
     * @return 退出时恢复原决定的作用域
     */
    public static Scope decisionScope(LhScheduleContext context, Map<String, MouldSelectionDecision> decisions) {
        return new Scope(context, context.getMouldSelectionSourcePlan(), decisions);
    }

    /**
     * 请求相关的不可变模具偏好；默认候选由资源内核提供。
     */
    @Getter
    public static final class Preference {
        /**
         * 历史计划主键。
         */
        private final Long planId;
        /**
         * 历史动作软优先级。
         */
        private final String actionType;
        /**
         * 前日指定的有序编码。
         */
        private final List<String> previous;
        /**
         * 月计划指定的有序编码。
         */
        private final List<String> monthly;
        /**
         * 合并后指定编码到优先序的索引。
         */
        private final Map<String, Integer> ranks;

        /**
         * 从固定来源建立有序偏好，不执行任何资源校验。
         *
         * @param plan 已精确匹配的历史计划
         * @param remark 当前 SKU 的月计划备注
         */
        private Preference(LhMouldChangePlan plan, String remark) {
            planId = plan == null ? null : plan.getId();
            actionType = plan == null ? null : plan.getChangeMouldType();
            previous = Collections.unmodifiableList(new ArrayList<>(LhMouldCodeUtil.parseSpecifiedMouldCodes(
                    plan == null ? null : plan.getMouldCode())));
            monthly = Collections.unmodifiableList(new ArrayList<>(LhMouldCodeUtil.parseSpecifiedMouldCodes(remark)));
            Map<String, Integer> priority = new LinkedHashMap<>();
            previous.forEach(code -> priority.putIfAbsent(code, priority.size()));
            monthly.forEach(code -> priority.putIfAbsent(code, priority.size()));
            ranks = Collections.unmodifiableMap(priority);
        }

        /**
         * 在本次合法候选副本上应用来源顺序，保留默认序列的稳定性。
         *
         * @param legal 已通过资源过滤的候选
         * @param tier 0为全部偏好，1跳过前日，2仅默认
         * @return 本次候选的独立有序副本
         */
        public List<String> order(List<String> legal, int tier) {
            Set<String> allowed = new HashSet<>(legal);
            LinkedHashSet<String> ordered = new LinkedHashSet<>();
            if (tier == 0) {
                previous.stream().filter(allowed::contains).forEach(ordered::add);
            }
            if (tier < 2) {
                monthly.stream().filter(allowed::contains).forEach(ordered::add);
            }
            ordered.addAll(legal);
            return new ArrayList<>(ordered);
        }

        /**
         * 逐副记录命中的最高优先来源。
         *
         * @param selected 最终完整模具组
         * @return 模具到来源的有序映射
         */
        public Map<String, String> sources(Collection<String> selected) {
            Map<String, String> result = new LinkedHashMap<>();
            selected.forEach(code -> {
                String source = DEFAULT;
                if (previous.contains(code)) {
                    source = PREVIOUS_PLAN;
                } else if (monthly.contains(code)) {
                    source = MONTH_PLAN;
                }
                result.put(code, source);
            });
            return result;
        }

        /**
         * 比较完整组的指定优先级，同级再优先历史动作及原换块路径。
         *
         * @param left 左候选
         * @param right 右候选
         * @return 优先序比较结果
         */
        public int compare(MouldSelectionDecision left, MouldSelectionDecision right) {
            List<Integer> leftRanks = left.getMouldCodes().stream().map(code -> ranks.getOrDefault(code,
                    Integer.MAX_VALUE)).sorted().collect(Collectors.toList());
            List<Integer> rightRanks = right.getMouldCodes().stream().map(code -> ranks.getOrDefault(code,
                    Integer.MAX_VALUE)).sorted().collect(Collectors.toList());
            for (int index = 0; index < Math.min(leftRanks.size(), rightRanks.size()); index++) {
                int result = Integer.compare(leftRanks.get(index), rightRanks.get(index));
                if (result != 0) {
                    return result;
                }
            }
            String preferredAction = StringUtils.isBlank(actionType) ? MouldChangeTypeEnum.TYPE_BLOCK.getCode() : actionType;
            return Boolean.compare(!preferredAction.equals(left.getActionType()),
                    !preferredAction.equals(right.getActionType()));
        }
    }

    /**
     * 候选局部调用身份，使用 try-with-resources 保证异常和预演退出无残留。
     */
    public static final class Scope implements AutoCloseable {
        /**
         * 当前排程上下文。
         */
        private final LhScheduleContext context;
        /**
         * 进入前的历史来源。
         */
        private final LhMouldChangePlan previousPlan;
        /**
         * 进入前的精确决定。
         */
        private final Map<String, MouldSelectionDecision> previousDecisions;

        /**
         * 安装候选局部状态，资源账本由原内核和快照控制。
         *
         * @param context 当前上下文
         * @param plan 当前历史来源
         * @param decisions 当前动作决定
         */
        private Scope(LhScheduleContext context, LhMouldChangePlan plan,
                Map<String, MouldSelectionDecision> decisions) {
            this.context = context;
            previousPlan = context.getMouldSelectionSourcePlan();
            previousDecisions = context.getActiveMouldSelections();
            context.setMouldSelectionSourcePlan(plan);
            context.setActiveMouldSelections(decisions);
        }

        /**
         * 恢复进入前的调用身份，不提交候选资源。
         */
        @Override
        public void close() {
            context.setMouldSelectionSourcePlan(previousPlan);
            context.setActiveMouldSelections(previousDecisions);
        }
    }
}
