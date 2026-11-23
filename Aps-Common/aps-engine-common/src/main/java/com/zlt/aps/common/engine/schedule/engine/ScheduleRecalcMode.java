package com.zlt.aps.common.engine.schedule.engine;

/**
 * 自动排程公共引擎重算模式枚举。
 *
 * <p>默认使用整批重算模式；自动滚动复用自动排程引擎时切换为滚动重算模式，
 * 冻结起始班次之前已执行的班次，仅从起始班次起向后重算。</p>
 */
public enum ScheduleRecalcMode {

    /**
     * 整批重算模式（默认，起始班次为 1）。
     */
    FULL,

    /**
     * 滚动重算模式（冻结 1..K-1 班，从起始班次 K 起重算 K..6）。
     */
    ROLLING
}
