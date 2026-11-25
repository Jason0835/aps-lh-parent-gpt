package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import lombok.Data;

import java.time.LocalDate;

/** 前置选机冻结的按时间下机需求，仅在本批运行期使用，不重新决定机台及排序。 */
@Data
public class TimedMachineOffRequest {
    /** 来源 SKU，正式数量消费仍使用原账本。 */
    private SkuScheduleDTO sourceSku;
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
    /** 清零前构造的真实物理机台产能画像，双模单控包含两侧。 */
    private ContinuationEndingMachineProfile profile;
}
