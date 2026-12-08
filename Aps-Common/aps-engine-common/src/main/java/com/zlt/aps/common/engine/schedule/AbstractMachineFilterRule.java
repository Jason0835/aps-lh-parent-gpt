package com.zlt.aps.common.engine.schedule;

import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineRuleContext;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.util.List;
import java.util.Map;

/**
 * 公共默认机台过滤规则链模板。
 *
 * <p>模板统一处理工作日历门禁、规则顺序、静态过滤跳过产能、规则启停、通过证据和拒绝状态写回，
 * TM/TC 通过适配方法保留领域规则编码、参数和独有约束。</p>
 *
 * @param <C> 机台规则上下文类型
 * @param <T> 待排任务类型
 * @param <M> 候选机台类型
 */
public abstract class AbstractMachineFilterRule<C extends ScheduleMachineRuleContext<T, ?>,
        T extends ScheduleTaskDraftModel, M extends ScheduleMachineCandidateModel> {

    /**
     * 执行完整机台过滤规则链。
     *
     * @param candidate 候选机台
     * @param context   机台规则上下文
     * @return 过滤结果
     * @throws RuntimeException 候选机台或上下文校验失败时由领域适配器抛出业务异常
     */
    public final ScheduleRuleResult evaluate(M candidate, C context) {
        return this.evaluateInternal(candidate, context, false);
    }

    /**
     * 执行不含当前班次剩余产能判断的静态过滤规则链。
     *
     * @param candidate 候选机台
     * @param context   机台规则上下文
     * @return 静态过滤结果
     * @throws RuntimeException 候选机台或上下文校验失败时由领域适配器抛出业务异常
     */
    public final ScheduleRuleResult evaluateStatic(M candidate, C context) {
        return this.evaluateInternal(candidate, context, true);
    }

    /**
     * 独立校验机台-班次级可用性（工作日历停产、机台启用、班次开班及共享机台静态错班），
     * 不受口型/胶料/定点等产品级规则在规则链中先短路的影响。
     *
     * @param candidate 候选机台
     * @param context   机台规则上下文
     * @return 本班机台本身可用返回 true
     */
    public final boolean isMachineAvailableForShift(M candidate, C context) {
        this.validateCandidateAndContext(candidate, context);
        if (this.checkWorkCalendarConflict(candidate, context) != null) {
            return false;
        }
        List<String> ruleOrder = this.resolveRuleOrder(context);
        for (String ruleCode : ruleOrder) {
            if (!this.isMachineShiftAvailabilityRule(ruleCode)) {
                continue;
            }
            if (!this.isRuleEnabled(context, ruleCode)) {
                continue;
            }
            if (this.evaluateRule(ruleCode, candidate, context) != null) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断规则编码是否属于机台-班次级可用性约束。
     *
     * @param ruleCode 规则编码
     * @return 属于机台-班次级可用性规则返回 true
     */
    protected boolean isMachineShiftAvailabilityRule(String ruleCode) {
        return "MACHINE_STATUS".equals(ruleCode)
                || "MACHINE_OPEN_SHIFT".equals(ruleCode)
                || "SHARED_MACHINE".equals(ruleCode);
    }

    /**
     * 执行指定过滤范围。
     *
     * @param candidate 候选机台
     * @param context   机台规则上下文
     * @param staticOnly 是否跳过剩余产能规则
     * @return 过滤结果
     */
    private ScheduleRuleResult evaluateInternal(M candidate, C context, boolean staticOnly) {
        this.validateCandidateAndContext(candidate, context);
        ScheduleRuleResult calendarResult = this.checkWorkCalendarConflict(candidate, context);
        if (calendarResult != null) {
            return this.reject(candidate, calendarResult);
        }

        T task = context.getTaskDraft();
        List<String> ruleOrder = this.resolveRuleOrder(context);
        Map<String, Object> evidence = candidate.getEvidence();
        evidence.put(staticOnly ? "staticFilterRuleOrder" : "filterRuleOrder", ruleOrder);
        for (String ruleCode : ruleOrder) {
            if (staticOnly && this.getRemainCapacityRuleCode().equals(ruleCode)) {
                evidence.put("staticFilterSkipped:" + ruleCode, Boolean.TRUE);
                continue;
            }
            if (!this.isRuleEnabled(context, ruleCode)) {
                evidence.put("filterRuleDisabled:" + ruleCode, Boolean.TRUE);
                continue;
            }
            ScheduleRuleResult ruleResult = this.evaluateRule(ruleCode, candidate, context);
            if (ruleResult != null) {
                return this.reject(candidate, ruleResult);
            }
        }

        candidate.setFiltered(false);
        Map<String, Object> passEvidence = candidate.getEvidence();
        passEvidence.put("task", task == null ? null : task.getBusinessKey());
        passEvidence.put("machineCode", candidate.getMachineCode());
        return ScheduleRuleResult.pass(this.getDefaultPassCode(), this.getDefaultPassDescription(), passEvidence);
    }

    /**
     * 校验候选机台和规则上下文。
     *
     * @param candidate 候选机台
     * @param context   规则上下文
     */
    protected abstract void validateCandidateAndContext(M candidate, C context);

    /**
     * 检查工作日历停产门禁，并由领域实现写入日历证据。
     *
     * @param candidate 候选机台
     * @param context   规则上下文
     * @return 发生门禁冲突时返回拒绝结果，否则返回 null
     */
    protected abstract ScheduleRuleResult checkWorkCalendarConflict(M candidate, C context);

    /**
     * 解析本次排程实际使用的规则顺序。
     *
     * @param context 规则上下文
     * @return 规则编码顺序
     */
    protected abstract List<String> resolveRuleOrder(C context);

    /**
     * 判断规则是否启用。
     *
     * @param context  规则上下文
     * @param ruleCode 规则编码
     * @return 是否启用
     */
    protected abstract boolean isRuleEnabled(C context, String ruleCode);

    /**
     * 执行单项领域过滤规则。
     *
     * @param ruleCode 规则编码
     * @param candidate 候选机台
     * @param context 规则上下文
     * @return 规则拒绝结果；通过或未知规则返回 null
     */
    protected abstract ScheduleRuleResult evaluateRule(String ruleCode, M candidate, C context);

    /**
     * 获取剩余产能规则编码。
     *
     * @return 剩余产能规则编码
     */
    protected String getRemainCapacityRuleCode() {
        return "REMAIN_CAPACITY";
    }

    /**
     * 获取默认通过原因编码。
     *
     * @return 通过原因编码
     */
    protected abstract String getDefaultPassCode();

    /**
     * 获取默认通过原因说明。
     *
     * @return 通过原因说明
     */
    protected abstract String getDefaultPassDescription();

    /**
     * 写入候选过滤原因并构建拒绝结果。
     *
     * @param candidate 候选机台
     * @param result    领域规则拒绝结果
     * @return 公共拒绝结果
     */
    private ScheduleRuleResult reject(M candidate, ScheduleRuleResult result) {
        candidate.setFiltered(true);
        candidate.setFilterReasonCode(result.getReasonCode());
        candidate.setFilterReasonDesc(result.getReasonDesc());
        Map<String, Object> evidence = candidate.getEvidence();
        evidence.put("ruleCode", result.getReasonCode());
        evidence.put("reasonDesc", result.getReasonDesc());
        return ScheduleRuleResult.reject(result.getReasonCode(), result.getReasonDesc(), evidence);
    }
}
