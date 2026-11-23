package com.zlt.aps.common.engine.schedule.engine;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自动排程重算范围配置。
 *
 * <p>整批重算时起始班次为 1、无冻结班次；滚动重算时冻结 {@code 1..startShiftOrder-1} 班，
 * 并在进入 {@code startShiftOrder} 班前应用接班净库存与可用工装覆写基线。</p>
 */
public final class ScheduleRecalcScope {

    /**
     * 默认整批重算单例。
     */
    private static final ScheduleRecalcScope FULL_INSTANCE = new ScheduleRecalcScope(
            ScheduleRecalcMode.FULL, 1, null, Collections.emptyMap(), null);

    /**
     * 重算模式。
     */
    private final ScheduleRecalcMode mode;

    /**
     * 起始重算班次序号（1-based）。
     */
    private final int startShiftOrder;

    /**
     * 起始班重算起点；班中触发时为触发时间，整批或开班前触发可为空或班次开始时间。
     */
    private final Date recalcStartTime;

    /**
     * 起始班接班净库存覆写值（键为产品编码）。
     */
    private final Map<String, BigDecimal> openingStockOverride;

    /**
     * 起始班可用工装覆写值；为空时由领域策略按接班库存重算。
     */
    private final BigDecimal openingToolQtyOverride;

    /**
     * 构造不可变的重算范围对象。
     *
     * @param mode                   重算模式
     * @param startShiftOrder        起始重算班次序号
     * @param recalcStartTime        起始班重算起点
     * @param openingStockOverride   起始班接班净库存覆写映射
     * @param openingToolQtyOverride 起始班可用工装覆写值
     */
    private ScheduleRecalcScope(ScheduleRecalcMode mode,
                                int startShiftOrder,
                                Date recalcStartTime,
                                Map<String, BigDecimal> openingStockOverride,
                                BigDecimal openingToolQtyOverride) {
        if (startShiftOrder < 1) {
            throw new IllegalArgumentException("起始重算班次序号必须大于等于 1");
        }
        this.mode = mode == null ? ScheduleRecalcMode.FULL : mode;
        this.startShiftOrder = startShiftOrder;
        this.recalcStartTime = recalcStartTime == null ? null : new Date(recalcStartTime.getTime());
        this.openingStockOverride = openingStockOverride == null || openingStockOverride.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(openingStockOverride));
        this.openingToolQtyOverride = openingToolQtyOverride;
    }

    /**
     * 获取整批重算范围（默认模式，起始班为 1）。
     *
     * @return 整批重算范围
     */
    public static ScheduleRecalcScope full() {
        return FULL_INSTANCE;
    }

    /**
     * 构造滚动重算范围。
     *
     * @param startShiftOrder        起始重算班次序号 K（K >= 1）
     * @param recalcStartTime        K 班重算起点（通常为 max(K班开始时间, 触发时间)）
     * @param openingStockOverride   K 班接班净库存覆写映射
     * @param openingToolQtyOverride K 班可用工装覆写值（可为空）
     * @return 滚动重算范围
     */
    public static ScheduleRecalcScope rolling(int startShiftOrder,
                                              Date recalcStartTime,
                                              Map<String, BigDecimal> openingStockOverride,
                                              BigDecimal openingToolQtyOverride) {
        return new ScheduleRecalcScope(ScheduleRecalcMode.ROLLING, startShiftOrder,
                recalcStartTime, openingStockOverride, openingToolQtyOverride);
    }

    /**
     * 获取重算模式。
     *
     * @return 重算模式
     */
    public ScheduleRecalcMode getMode() {
        return this.mode;
    }

    /**
     * 获取起始重算班次序号。
     *
     * @return 起始重算班次序号
     */
    public int getStartShiftOrder() {
        return this.startShiftOrder;
    }

    /**
     * 获取起始班重算起点副本。
     *
     * @return 起始班重算起点，未设置时返回 {@code null}
     */
    public Date getRecalcStartTime() {
        return this.recalcStartTime == null ? null : new Date(this.recalcStartTime.getTime());
    }

    /**
     * 获取起始班接班净库存覆写值（不可变映射）。
     *
     * @return 接班净库存覆写映射
     */
    public Map<String, BigDecimal> getOpeningStockOverride() {
        return this.openingStockOverride;
    }

    /**
     * 获取起始班可用工装覆写值。
     *
     * @return 可用工装覆写值，未显式覆写时返回 {@code null}
     */
    public BigDecimal getOpeningToolQtyOverride() {
        return this.openingToolQtyOverride;
    }

    /**
     * 判断当前是否为滚动重算模式。
     *
     * @return 滚动重算模式返回 {@code true}
     */
    public boolean isRolling() {
        return this.mode == ScheduleRecalcMode.ROLLING;
    }

    /**
     * 判断当前是否为整批重算模式。
     *
     * @return 整批重算模式返回 {@code true}
     */
    public boolean isFull() {
        return this.mode == ScheduleRecalcMode.FULL;
    }

    /**
     * 判断指定班次是否为冻结班次。
     *
     * @param shiftOrder 班次序号
     * @return 滚动模式且班次序号小于起始重算班次时返回 {@code true}
     */
    public boolean isFrozen(Integer shiftOrder) {
        return this.isRolling() && shiftOrder != null && shiftOrder < this.startShiftOrder;
    }

    /**
     * 判断指定班次是否为滚动重算的起始班次。
     *
     * @param shiftOrder 班次序号
     * @return 滚动模式且班次序号等于起始重算班次时返回 {@code true}
     */
    public boolean isRecalcStart(Integer shiftOrder) {
        return this.isRolling() && shiftOrder != null && shiftOrder == this.startShiftOrder;
    }
}
