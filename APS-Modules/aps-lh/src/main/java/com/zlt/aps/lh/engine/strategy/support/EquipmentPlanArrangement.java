package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 排程接受的设备计划安排。状态变化返回新对象，允许快照只读共享。
 */
public final class EquipmentPlanArrangement {

    /** 安排生命周期，候选时间计划本身不进入本记录。 */
    public enum Status { ACCEPTED, REVOKED, FINALIZED }

    /** 已接受的只读时间约束。 */
    private final EquipmentPlanTimeline timeline;
    /** 当前安排状态。 */
    private final Status status;
    /** 撤销或收口原因。 */
    private final String reason;
    /** 接受时已有生产结果的身份集合；维护后新生成的结果不受原生产截止约束。 */
    private final Set<LhScheduleResult> sourceResults;

    /**
     * 接受时由其他生产或释放提供的独立时间下限，避免后续物料污染原收尾班次。
     */
    private final Date independentEnding;

    /**
     * 普通精度所依赖的运行侧及正式交替来源，复评时保持接受当刻的来源身份。
     */
    private final Map<String, LhMouldChangePlan> historicalPlans;

    /** @param timeline 时间计划 @param status 安排状态 @param reason 原因 */
    public EquipmentPlanArrangement(EquipmentPlanTimeline timeline, Status status, String reason) {
        this(timeline, status, reason, Collections.emptySet());
    }

    /**
     * 按原生产结果创建安排。
     *
     * @param timeline 已发布的时间计划
     * @param status 安排状态
     * @param reason 状态原因
     * @param sourceResults 原生产结果身份
     */
    public EquipmentPlanArrangement(EquipmentPlanTimeline timeline, Status status, String reason,
                                    Collection<LhScheduleResult> sourceResults) {
        this(timeline, status, reason, sourceResults, null, Collections.emptyMap());
    }

    /**
     * 冻结普通精度接受时的其他释放边界和受约束生产结果。
     *
     * @param timeline 已发布的精度时间轴
     * @param status 当前状态
     * @param reason 状态原因
     * @param sourceResults 接受时已有的生产结果
     * @param independentEnding 独立于历史后料的收尾下限
     * @param historicalPlans 接受时必须完成的各侧历史计划
     */
    public EquipmentPlanArrangement(EquipmentPlanTimeline timeline, Status status, String reason,
            Collection<LhScheduleResult> sourceResults, Date independentEnding, Map<String, LhMouldChangePlan> historicalPlans) {
        this.historicalPlans = historicalPlans.isEmpty() ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(historicalPlans));
        this.independentEnding = independentEnding == null ? null : new Date(independentEnding.getTime());
        this.timeline = timeline;
        this.status = status;
        this.reason = reason;
        Set<LhScheduleResult> identities = Collections.newSetFromMap(new IdentityHashMap<LhScheduleResult, Boolean>());
        identities.addAll(sourceResults);
        this.sourceResults = Collections.unmodifiableSet(identities);
    }

    /**
     * 保留原收尾依据并更新安排状态。
     *
     * @param status 新状态
     * @param reason 状态变化原因
     * @return 新安排记录
     */
    public EquipmentPlanArrangement withStatus(Status status, String reason) {
        return new EquipmentPlanArrangement(timeline, status, reason, sourceResults, independentEnding, historicalPlans);
    }

    /**
     * 使用已接受的组合时间轴替换安排。
     *
     * @param timeline 已正式接受的组合时间轴
     * @param reason 变化原因
     * @return 保留原生产约束和收尾依据的安排副本
     */
    public EquipmentPlanArrangement withTimeline(EquipmentPlanTimeline timeline, String reason) {
        return new EquipmentPlanArrangement(timeline, status, reason, sourceResults, independentEnding, historicalPlans);
    }

    /**
     * 取得接受时需要复核的后料来源。
     *
     * @return 按运行侧索引的只读来源表
     */
    public Map<String, LhMouldChangePlan> getHistoricalPlans() {
        return historicalPlans;
    }

    /**
     * 读取接受时的独立边界，供核对承接行的最新收尾使用。
     *
     * @return 独立时间副本，只有历史承接提供收尾时为空
     */
    public Date getIndependentEnding() {
        return independentEnding == null ? null : new Date(independentEnding.getTime());
    }

    /** @param result 当前结果 @return 是否为接受安排时已存在的原生产结果 */
    public boolean constrainsSourceResult(LhScheduleResult result) {
        return sourceResults.contains(result);
    }

    /** @return 只读时间计划 */
    public EquipmentPlanTimeline getTimeline() {
        return timeline;
    }
    /** @return 当前安排状态 */
    public Status getStatus() {
        return status;
    }
    /** @return 当前状态原因 */
    public String getReason() {
        return reason;
    }
    /** @return 安排是否仍然有效 */
    public boolean isEffective() {
        return status != Status.REVOKED;
    }
}
