package com.zlt.aps.common.engine.schedule.merge;

import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 增量合并规划器的单条重算分配输入（针对 {@code shiftOrder >= K}）。
 */
@Data
public class ScheduleMergeAssignment {

    /**
     * 生产机台编码。
     */
    private String machineCode;

    /**
     * 产品或工序编码（胎面代码/胎侧代码）。
     */
    private String processCode;

    /**
     * 施工表版本。
     */
    private String constructionVersion;

    /**
     * 班次序号（>= K）。
     */
    private Integer shiftOrder;

    /**
     * 计划量。
     */
    private BigDecimal planQty;

    /**
     * 班内顺位。
     */
    private Integer sequence;

    /**
     * 预计开始时间。
     */
    private Date startTime;

    /**
     * 预计结束时间。
     */
    private Date endTime;

    /**
     * 是否为 K 班已报工保底节点（同班聚合时优先采用保底节点顺位）。
     */
    private boolean floorNode;
}
