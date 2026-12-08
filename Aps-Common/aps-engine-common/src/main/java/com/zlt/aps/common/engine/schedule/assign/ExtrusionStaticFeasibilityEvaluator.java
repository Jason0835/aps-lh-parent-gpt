package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.engine.schedule.ScheduleRuleResult;
import com.zlt.aps.common.engine.schedule.engine.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 压出工序（胎面/胎侧）静态可行压出机台预评估器。
 *
 * <p>在各阶段任务排序前，基于本班静态机台过滤规则（跳过动态剩余产能，且不含当日动态机台绑定）
 * 统计每个任务本班静态可行的压出机台数量；当可行机台数等于 1 时，标记为单机台受限物料，
 * 避免可多机台生产的物料抢先占满单一受限机台产能。</p>
 */
public final class ExtrusionStaticFeasibilityEvaluator {

    /**
     * 单机受限主因：允许定点配置仅匹配 1 台本班可用机台。
     */
    public static final String REASON_FIXED_MACHINE_SINGLE = "FIXED_MACHINE_SINGLE";

    /**
     * 单机受限主因：口型板配置仅匹配 1 台本班可用机台。
     */
    public static final String REASON_MOUTH_PLATE_SINGLE = "MOUTH_PLATE_SINGLE";

    /**
     * 单机受限主因：胶料机台关系仅匹配 1 台本班可用机台。
     */
    public static final String REASON_GLUE_MACHINE_SINGLE = "GLUE_MACHINE_SINGLE";

    /**
     * 单机受限主因：多项静态约束（含禁排、开班或错班）叠加后仅剩 1 台可行机台。
     */
    public static final String REASON_COMBINED_STATIC_SINGLE = "COMBINED_STATIC_SINGLE";

    /**
     * 过滤规则编码：定点机台优选校验。
     */
    private static final String RULE_FIXED_MACHINE = "FIXED_MACHINE";

    /**
     * 过滤规则编码：口型板匹配校验。
     */
    private static final String RULE_MOUTH_PLATE = "MOUTH_PLATE";

    /**
     * 过滤规则编码：胶料机台关系校验。
     */
    private static final String RULE_GLUE_MACHINE = "GLUE_MACHINE";

    /**
     * 机台-班次级不可用拒绝原因编码集合（用于剔除本班本身停机/未开班/错班的机台）。
     */
    private static final Set<String> MACHINE_SHIFT_UNAVAILABLE_REASONS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "MACHINE_DISABLED",
                    "MACHINE_SHIFT_NOT_OPEN",
                    "WORK_CALENDAR_SHIFT_STOPPED",
                    "SHARED_MACHINE_SHIFT_NOT_MATCH"
            )));

    /**
     * 批量评估待排任务列表在本班静态硬约束下的可行压出机台数量并写回任务模型。
     *
     * @param context                 排程上下文
     * @param tasks                   待评估任务列表
     * @param filterRule              领域机台过滤规则（提供 {@code evaluateStatic} 静态评估）
     * @param candidateCopier         候选机台隔离副本构造器
     * @param candidateCapacityHelper 公共候选静态标记准备助手
     * @param engine                  公共机台分配引擎
     * @param <C>                     排程上下文类型
     * @param <T>                     排程任务类型
     * @param <M>                     候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void evaluateTasks(
            C context,
            List<T> tasks,
            IScheduleMachineFilterRule<C, T, M> filterRule,
            Function<M, M> candidateCopier,
            ExtrusionCandidateCapacityHelper candidateCapacityHelper,
            MachineAssignmentEngine<C, T, ?> engine) {
        if (context == null || CollUtil.isEmpty(tasks) || filterRule == null
                || candidateCopier == null || candidateCapacityHelper == null || engine == null) {
            return;
        }
        List<M> rawCandidates = context.getMachineCandidateList() == null
                ? Collections.emptyList()
                : context.getMachineCandidateList().stream()
                .filter(Objects::nonNull)
                .filter(candidate -> StrUtil.isNotBlank(candidate.getMachineCode()))
                .collect(Collectors.toList());
        if (rawCandidates.isEmpty()) {
            return;
        }
        for (T task : tasks) {
            if (task == null) {
                continue;
            }
            this.evaluateSingleTask(context, task, rawCandidates, filterRule, candidateCopier,
                    candidateCapacityHelper, engine);
        }
    }

    /**
     * 评估单个任务在本班的静态可行机台集合，并回写受限标记、可行机台数、受限主因与唯一机台编码。
     *
     * @param context                 排程上下文
     * @param task                    当前待评估任务
     * @param rawCandidates           上下文中的有效候选机台列表
     * @param filterRule              领域机台过滤规则
     * @param candidateCopier         候选机台隔离副本构造器
     * @param candidateCapacityHelper 公共候选静态标记准备助手
     * @param engine                  公共机台分配引擎
     * @param <C>                     排程上下文类型
     * @param <T>                     排程任务类型
     * @param <M>                     候选机台类型
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void evaluateSingleTask(
            C context,
            T task,
            List<M> rawCandidates,
            IScheduleMachineFilterRule<C, T, M> filterRule,
            Function<M, M> candidateCopier,
            ExtrusionCandidateCapacityHelper candidateCapacityHelper,
            MachineAssignmentEngine<C, T, ?> engine) {
        List<M> copiedCandidates = rawCandidates.stream()
                .map(candidateCopier)
                .filter(Objects::nonNull)
                .peek(this::resetCandidateEvaluationState)
                .collect(Collectors.toList());
        if (copiedCandidates.isEmpty()) {
            return;
        }
        candidateCapacityHelper.prepareStaticCandidateFlags(task, context, copiedCandidates, engine);
        ScheduleMachineRuleContext<T, C> ruleContext = new ScheduleMachineRuleContext<>();
        ruleContext.setTaskDraft(task);
        ruleContext.setScheduleContext(context);

        List<M> feasibleCandidates = new ArrayList<>();
        List<M> shiftAvailableCandidates = new ArrayList<>();
        for (M candidateCopy : copiedCandidates) {
            ScheduleRuleResult ruleResult = filterRule.evaluateStatic(candidateCopy, ruleContext);
            boolean passed = ruleResult != null && ruleResult.isPassed();
            if (passed) {
                feasibleCandidates.add(candidateCopy);
                shiftAvailableCandidates.add(candidateCopy);
                continue;
            }
            String rejectReasonCode = ruleResult == null ? candidateCopy.getFilterReasonCode() : ruleResult.getReasonCode();
            if (!MACHINE_SHIFT_UNAVAILABLE_REASONS.contains(rejectReasonCode)
                    && filterRule.isMachineAvailableForShift(candidateCopy, ruleContext)) {
                shiftAvailableCandidates.add(candidateCopy);
            }
        }

        int feasibleCount = feasibleCandidates.size();
        task.setStaticFeasibleMachineCount(feasibleCount);
        if (feasibleCount == 1) {
            M onlyCandidate = feasibleCandidates.get(0);
            task.setSingleMachineRestricted(Boolean.TRUE);
            task.setSingleMachineRestrictMachineCode(onlyCandidate.getMachineCode());
            task.setSingleMachineRestrictReason(this.resolveSingleRestrictReason(
                    task, context, copiedCandidates, shiftAvailableCandidates, onlyCandidate,
                    candidateCapacityHelper, engine));
            return;
        }
        task.setSingleMachineRestricted(Boolean.FALSE);
        task.setSingleMachineRestrictMachineCode(null);
        task.setSingleMachineRestrictReason(null);
    }

    /**
     * 清空候选副本的过滤与证据状态，确保静态评估彼此完全隔离。
     *
     * @param candidateCopy 候选机台副本
     * @param <M>           候选机台类型
     */
    private <M extends ScheduleMachineCandidateModel> void resetCandidateEvaluationState(M candidateCopy) {
        candidateCopy.setFiltered(false);
        candidateCopy.setFilterReasonCode(null);
        candidateCopy.setFilterReasonDesc(null);
        if (candidateCopy.getEvidence() != null) {
            candidateCopy.getEvidence().clear();
        }
    }

    /**
     * 归类单机台受限主因，优先识别单一生效规则直接锁定到 1 台的场景，其余归为静态叠加受限。
     *
     * @param task                     当前任务
     * @param context                  排程上下文
     * @param copiedCandidates         全量候选副本列表
     * @param shiftAvailableCandidates 本班启用且开班的候选副本列表
     * @param onlyCandidate            唯一通过静态过滤的候选副本
     * @param candidateCapacityHelper  公共候选静态标记准备助手
     * @param engine                   公共机台分配引擎
     * @param <C>                      排程上下文类型
     * @param <T>                      排程任务类型
     * @param <M>                      候选机台类型
     * @return 单机受限主因编码
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> String resolveSingleRestrictReason(
            T task,
            C context,
            List<M> copiedCandidates,
            List<M> shiftAvailableCandidates,
            M onlyCandidate,
            ExtrusionCandidateCapacityHelper candidateCapacityHelper,
            MachineAssignmentEngine<C, T, ?> engine) {
        if (shiftAvailableCandidates.size() <= 1) {
            return REASON_COMBINED_STATIC_SINGLE;
        }
        if (this.isRuleActiveInStaticEvaluation(onlyCandidate, RULE_FIXED_MACHINE)
                && candidateCapacityHelper.hasConfiguredFixedAllowRule(task, copiedCandidates, engine)) {
            long fixedMatchedCount = shiftAvailableCandidates.stream()
                    .filter(candidate -> Boolean.TRUE.equals(candidate.getFixedMachineMatched()))
                    .count();
            if (fixedMatchedCount == 1L) {
                return REASON_FIXED_MACHINE_SINGLE;
            }
        }
        if (this.isRuleActiveInStaticEvaluation(onlyCandidate, RULE_MOUTH_PLATE)
                && candidateCapacityHelper.isMouthPlateConfigured(task, context, engine)) {
            long mouthMatchedCount = shiftAvailableCandidates.stream()
                    .filter(candidate -> Boolean.TRUE.equals(candidate.getMouthPlateMatched()))
                    .count();
            if (mouthMatchedCount == 1L) {
                return REASON_MOUTH_PLATE_SINGLE;
            }
        }
        if (this.isRuleActiveInStaticEvaluation(onlyCandidate, RULE_GLUE_MACHINE)
                && candidateCapacityHelper.isGlueMachineConfigured(task, context, engine)) {
            long glueMatchedCount = shiftAvailableCandidates.stream()
                    .filter(candidate -> Boolean.TRUE.equals(candidate.getGlueMachineMatched()))
                    .count();
            if (glueMatchedCount == 1L) {
                return REASON_GLUE_MACHINE_SINGLE;
            }
        }
        return REASON_COMBINED_STATIC_SINGLE;
    }

    /**
     * 基于通过候选记录的静态过滤证据判断指定规则是否在本轮评估中生效。
     *
     * @param passedCandidate 通过静态过滤的候选副本
     * @param ruleCode        过滤规则编码
     * @return 规则在静态过滤中生效返回 true
     */
    private boolean isRuleActiveInStaticEvaluation(ScheduleMachineCandidateModel passedCandidate, String ruleCode) {
        Map<String, Object> evidence = passedCandidate == null ? null : passedCandidate.getEvidence();
        if (evidence == null || !evidence.containsKey("staticFilterRuleOrder")) {
            return true;
        }
        Object ruleOrderValue = evidence.get("staticFilterRuleOrder");
        if (!(ruleOrderValue instanceof Collection<?>)) {
            return true;
        }
        Collection<?> ruleOrder = (Collection<?>) ruleOrderValue;
        return ruleOrder.contains(ruleCode)
                && !Boolean.TRUE.equals(evidence.get("filterRuleDisabled:" + ruleCode));
    }
}
