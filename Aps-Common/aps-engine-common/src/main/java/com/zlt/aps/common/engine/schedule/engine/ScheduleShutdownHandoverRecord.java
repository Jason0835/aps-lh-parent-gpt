package com.zlt.aps.common.engine.schedule.engine;

import cn.hutool.core.util.StrUtil;

import java.util.Objects;

/**
 * 同日排程单机停机换机凭证。
 *
 * <p>同一排程日内同一物料默认绑定唯一机台；仅当绑定机台在目标班次发生单机停机时，
 * 允许切换至其他合格机台并登记本凭证，供后续班次接力绑定、不变量校验及过程日志追溯。</p>
 */
public final class ScheduleShutdownHandoverRecord {

    /**
     * 产品或工序编码（如胎面代码、胎侧代码）。
     */
    private final String processCode;

    /**
     * 发生停机换机的目标班次序号（1-based）。
     */
    private final int shiftOrder;

    /**
     * 原绑定且当班停机的机台编码。
     */
    private final String fromMachineCode;

    /**
     * 换机后新承接机台编码。
     */
    private final String toMachineCode;

    /**
     * 停机换机原因码。
     */
    private final String reasonCode;

    /**
     * 构造不可变的停机换机凭证。
     *
     * @param processCode     产品或工序编码
     * @param shiftOrder      换机班次序号
     * @param fromMachineCode 原绑定机台编码
     * @param toMachineCode   新承接机台编码
     * @param reasonCode      停机换机原因码
     */
    private ScheduleShutdownHandoverRecord(String processCode,
                                           int shiftOrder,
                                           String fromMachineCode,
                                           String toMachineCode,
                                           String reasonCode) {
        this.processCode = processCode;
        this.shiftOrder = shiftOrder;
        this.fromMachineCode = fromMachineCode;
        this.toMachineCode = toMachineCode;
        this.reasonCode = reasonCode;
    }

    /**
     * 创建并校验同日停机换机凭证。
     *
     * @param processCode     产品或工序编码
     * @param shiftOrder      换机班次序号（>= 1）
     * @param fromMachineCode 原绑定机台编码
     * @param toMachineCode   新承接机台编码
     * @param reasonCode      停机换机原因码
     * @return 停机换机凭证
     */
    public static ScheduleShutdownHandoverRecord of(String processCode,
                                                    int shiftOrder,
                                                    String fromMachineCode,
                                                    String toMachineCode,
                                                    String reasonCode) {
        if (StrUtil.isBlank(processCode)) {
            throw new IllegalArgumentException("停机换机凭证的产品编码不能为空");
        }
        if (shiftOrder < 1) {
            throw new IllegalArgumentException("停机换机凭证的班次序号必须大于等于 1");
        }
        if (StrUtil.isBlank(fromMachineCode) || StrUtil.isBlank(toMachineCode)) {
            throw new IllegalArgumentException("停机换机凭证的原机台与新机台编码不能为空");
        }
        String normalizedFrom = fromMachineCode.trim();
        String normalizedTo = toMachineCode.trim();
        if (Objects.equals(normalizedFrom, normalizedTo)) {
            throw new IllegalArgumentException("停机换机凭证的原机台与新机台不能相同");
        }
        if (StrUtil.isBlank(reasonCode)) {
            throw new IllegalArgumentException("停机换机凭证的原因码不能为空");
        }
        return new ScheduleShutdownHandoverRecord(
                processCode.trim(), shiftOrder, normalizedFrom, normalizedTo, reasonCode.trim());
    }

    /**
     * 获取产品或工序编码。
     *
     * @return 产品或工序编码
     */
    public String getProcessCode() {
        return this.processCode;
    }

    /**
     * 获取换机班次序号。
     *
     * @return 换机班次序号
     */
    public int getShiftOrder() {
        return this.shiftOrder;
    }

    /**
     * 获取原绑定停机机台编码。
     *
     * @return 原机台编码
     */
    public String getFromMachineCode() {
        return this.fromMachineCode;
    }

    /**
     * 获取新承接机台编码。
     *
     * @return 新机台编码
     */
    public String getToMachineCode() {
        return this.toMachineCode;
    }

    /**
     * 获取停机换机原因码。
     *
     * @return 停机换机原因码
     */
    public String getReasonCode() {
        return this.reasonCode;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ScheduleShutdownHandoverRecord)) {
            return false;
        }
        ScheduleShutdownHandoverRecord record = (ScheduleShutdownHandoverRecord) other;
        return this.shiftOrder == record.shiftOrder
                && Objects.equals(this.processCode, record.processCode)
                && Objects.equals(this.fromMachineCode, record.fromMachineCode)
                && Objects.equals(this.toMachineCode, record.toMachineCode)
                && Objects.equals(this.reasonCode, record.reasonCode);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.processCode, this.shiftOrder,
                this.fromMachineCode, this.toMachineCode, this.reasonCode);
    }

    @Override
    public String toString() {
        return "ScheduleShutdownHandoverRecord{"
                + "processCode='" + this.processCode + '\''
                + ", shiftOrder=" + this.shiftOrder
                + ", fromMachineCode='" + this.fromMachineCode + '\''
                + ", toMachineCode='" + this.toMachineCode + '\''
                + ", reasonCode='" + this.reasonCode + '\''
                + '}';
    }
}
