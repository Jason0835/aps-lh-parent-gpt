package com.zlt.aps.common.engine.schedule.engine;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * 新行需求窗口与静态口型校验输入，不读取数据库、不保存生产事实。
 *
 * <p>停放上下限与生产起止时点门禁已按业务确认下线，本输入不再承载生产节点时间；
 * 数量上限由目标、产能、工装与成型余量额度在数量计算器中约束。</p>
 */
@Data
public class ScheduleExtraCreateWindowRequest {
    /**
     * 已应用成型偏移后的当前成型逻辑班，禁止再减一次偏移。
     */
    private Integer currentFormingLogicalShiftOrder;
    /**
     * 已按物料匹配深度及批准兜底的有效保证班数（支持小数）。
     */
    private BigDecimal guardShiftCount;
    /**
     * 当前来源口型编码。
     */
    private String mouthPlateCode;
    /**
     * 同工厂目标机台支持的口型板静态适配白名单集合。
     */
    private Set<String> allowedMouthPlateCodes;
    /**
     * 工厂级已配置的静态口型编码集合；非 null 时按普通选机口径校验（口型为空或未在工厂集合中维护时放行），为 null 时沿用机台静态白名单强校验。
     */
    private Set<String> configuredMouthPlateCodes;
    /**
     * 生产窗口对应的成型日历也必须明确开放；不沿用缺日历默认开放。
     */
    private Boolean productionWindowFormingCalendarOpen;
    /**
     * 同一来源日期轴的成型消费段。
     */
    private List<ScheduleExtraCreateDemandSlice> demandSlices;
}
