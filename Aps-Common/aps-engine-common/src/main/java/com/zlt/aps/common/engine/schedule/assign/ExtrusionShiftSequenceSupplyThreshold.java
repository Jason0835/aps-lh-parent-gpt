package com.zlt.aps.common.engine.schedule.assign;

import lombok.Getter;

import java.math.BigDecimal;

/**
 * 班内顺序优化供料小时阈值参数快照。
 */
@Getter
public class ExtrusionShiftSequenceSupplyThreshold {

    private final BigDecimal extremeUrgentSupplyHours;
    private final BigDecimal urgentSupplyHours;

    public ExtrusionShiftSequenceSupplyThreshold(BigDecimal extremeUrgentSupplyHours, BigDecimal urgentSupplyHours) {
        this.extremeUrgentSupplyHours = normalizeNonNegative(extremeUrgentSupplyHours);
        this.urgentSupplyHours = normalizeNonNegative(urgentSupplyHours);
    }

    private static BigDecimal normalizeNonNegative(BigDecimal value) {
        if (value == null || value.signum() < 0) {
            return BigDecimal.ZERO;
        }
        return value;
    }
}
