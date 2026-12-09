package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.context.LhScheduleContext;
import lombok.Data;
import lombok.ToString;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 延期评估专用的隔离产能快照，不挂接正式生产结果、数量账本或持久化流程。
 *
 * @author APS
 * @date 2026/10/27
 */
@Data
public class EndingDeferredCapacitySnapshot {
    /**
     * 正式窗口末班结束时刻，作为生成工厂延期班次的模板。
     */
    private Date windowEndTime;
    /**
     * 本批独立预测班次的最晚结束时刻。
     */
    private Date deferredEndTime;
    /**
     * 各临近收尾结构的产能截止时刻，随批次冻结，竞争时按结构直接读取。
     */
    private final Map<String, Date> structureDeadlines = new LinkedHashMap<>();
    /**
     * 只用于公共产能公式的隔离上下文，全部可变运行态与正式上下文分离。
     */
    @ToString.Exclude
    private LhScheduleContext capacityContext;
}
