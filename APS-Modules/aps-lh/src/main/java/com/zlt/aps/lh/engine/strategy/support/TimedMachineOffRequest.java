package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import lombok.Data;

import java.time.LocalDate;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/** 前置选机冻结的按时间下机需求，仅在本批运行期使用，不重新决定机台及排序。 */
@Data
public class TimedMachineOffRequest {
    /** 来源 SKU，正式数量消费仍使用原账本。 */
    private SkuScheduleDTO sourceSku;
    /**
     * 正常班产分配所属业务日，由前置选机冻结，预演只读。
     */
    private LocalDate earlyProductionDate;
    /**
     * 扣减业务占用前的物理机当日生产额度。
     */
    private int earlyProductionQty;
    /**
     * 本请求仅由等台数提前下机产生，原流程没有更早的交机决定。
     */
    private boolean earlyReleaseOnly;
    /**
     * 自目标日首班起的冻结排量，含禁换模时段紧接的夜班，预演和正式提交共用。
     */
    private int[] earlyShiftQuantities;
    /**
     * 跨日提前下机冲突时保留原机已分配的生产段，最晚生产到指定交替班初。
     */
    private LhShiftConfigVO crossDayHandoffShift;

    /**
     * 取得已确定的历史交接班次，用于选班和判断是否需要整批负荷预演。
     *
     * @return 固定的前料交接班次，普通均衡请求为空
     */
    public LhShiftConfigVO resolveFixedHandoffShift() {
        return crossDayHandoffShift == null ? designatedHandoffShift : crossDayHandoffShift;
    }

    /** 原选机规则确定的最早下机业务日。 */
    private LocalDate startDate;
    /**
     * 已分配日末降模前缀与保留机预算，正式节点确定后仅以剩余预算补空班。
     */
    private boolean reductionProductionAllocated;
    /**
     * 最后一台已经清完组内余量，按实际完工时刻办理释放。
     */
    private boolean releasedOnCompletion;
    /**
     * 非指定原机独立清量时冻结的历史交接班次，普通降模请求为空。
     */
    private LhShiftConfigVO designatedHandoffShift;
    /**
     * 顺延次日的原机喷砂候选，按精确班初与运行侧索引；选班前不占用清洗或换块资源。
     */
    private final Map<Date, Map<String, MachineCleaningWindowDTO>> deferredSandBlastWindows = new HashMap<>();
    /**
     * 本次普通降模请求已确认参与历史原模联合尝试的运行侧与喷砂来源，供扣账后复算使用。
     */
    private final Map<String, MachineCleaningWindowDTO> historicalSandBlastWindows = new HashMap<>();

    /**
     * 本次降模日仍须执行的在机喷砂及同机历史班次给前料设定的生产截止。
     */
    private Date productionDeadline;

    /**
     * 限制前料生产，后料的真实物理释放及可用额度由各自流程判定。
     *
     * @param ruleTime 原时间规则允许的生产截止
     * @return 两个有效截止中的较早者
     */
    public Date limitProductionTime(Date ruleTime) {
        return productionDeadline != null && (ruleTime == null || productionDeadline.before(ruleTime))
                ? productionDeadline : ruleTime;
    }

    /**
     * 判断指定交接是否已按完整月计划冻结了提前下机班量。
     *
     * @return 历史交接随前料实际完成时间移动时返回真
     */
    public boolean hasMonthlyHandoffAllocation() {
        return designatedHandoffShift != null && earlyProductionDate != null;
    }

    /**
     * 判断普通降模选定的交机节点是否限制已冻结的提前下机班量。
     * 按月量接管的历史班次仅指定后料，独立的设备生产截止仍然生效。
     *
     * @return 需要按原规则节点截断前料时返回真
     */
    public boolean limitsEarlyProductionAtRuleTime() {
        return !earlyReleaseOnly && !this.hasMonthlyHandoffAllocation();
    }

    /**
     * 解析提前下机允许交接的最早时刻，已有的硬截止优先于夜间补满。
     *
     * @param dayStart 提前下机业务日首个生产班次的起点
     * @param ruleTime 原降模请求的交接节点
     * @return 当日允许实际交接的时间下界
     */
    public Date resolveEarlyHandoffStart(Date dayStart, Date ruleTime) {
        Date nightEnd = profile.getEarlyNightHandoffTime();
        if (nightEnd == null) {
            return dayStart;
        }
        Date cutoff = this.limitProductionTime(this.limitsEarlyProductionAtRuleTime() ? ruleTime : null);
        Date handoff = cutoff != null && cutoff.before(nightEnd) ? cutoff : nightEnd;
        return handoff.after(dayStart) ? handoff : dayStart;
    }

    /** 清零前构造的真实物理机台产能画像，双模单控包含两侧。 */
    private ContinuationEndingMachineProfile profile;
}
