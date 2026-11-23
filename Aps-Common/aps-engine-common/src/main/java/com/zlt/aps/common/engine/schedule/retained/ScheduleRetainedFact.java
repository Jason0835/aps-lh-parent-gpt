package com.zlt.aps.common.engine.schedule.retained;

import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 滚动重算中从存量排程结果提取的标准保留事实。
 *
 * <p>既用于承载冻结班（{@code 1..K-1}）的已排正计划量事实，
 * 也用于承载起始重算班次（{@code K} 班）的已报工保底事实（{@code floorNode = true}）。</p>
 */
@Data
public class ScheduleRetainedFact {

    /**
     * 来源存量结果行主键。
     */
    private Long rowId;

    /**
     * 来源工单号。
     */
    private String orderNo;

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
     * 主胶料编码。
     */
    private String mainGlueCode;

    /**
     * 基部胶编码。
     */
    private String baseGlueCode;

    /**
     * 口型板编码。
     */
    private String mouthPlateCode;

    /**
     * 所在班次序号（1-based）。
     */
    private Integer shiftOrder;

    /**
     * 保留计划量（冻结班取原计划量，K 班保底节点取 {@code ceil(finishQty)}）。
     */
    private BigDecimal planQty;

    /**
     * MES 回写报工完成量。
     */
    private BigDecimal finishQty;

    /**
     * 原班内顺位。
     */
    private Integer sequence;

    /**
     * 原预计开始时间。
     */
    private Date startTime;

    /**
     * 原预计结束时间。
     */
    private Date endTime;

    /**
     * 是否为 K 班已报工保底节点。
     */
    private boolean floorNode;
}
