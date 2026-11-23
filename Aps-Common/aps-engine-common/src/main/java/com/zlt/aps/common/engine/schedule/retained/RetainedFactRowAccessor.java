package com.zlt.aps.common.engine.schedule.retained;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 存量排程结果行字段读取适配器接口。
 *
 * <p>由胎面/胎侧领域各自实现，屏蔽实体类名与 6 班动态字段读写细节。</p>
 *
 * @param <R> 领域存量排程结果实体类型
 */
public interface RetainedFactRowAccessor<R> {

    /**
     * 获取结果行主键 ID。
     *
     * @param row 存量结果行
     * @return 主键 ID
     */
    Long getRowId(R row);

    /**
     * 获取工单号。
     *
     * @param row 存量结果行
     * @return 工单号
     */
    String getOrderNo(R row);

    /**
     * 获取机台编码。
     *
     * @param row 存量结果行
     * @return 机台编码
     */
    String getMachineCode(R row);

    /**
     * 获取产品或工序编码（如胎面代码、胎侧代码）。
     *
     * @param row 存量结果行
     * @return 产品编码
     */
    String getProcessCode(R row);

    /**
     * 获取施工表版本。
     *
     * @param row 存量结果行
     * @return 施工表版本
     */
    String getConstructionVersion(R row);

    /**
     * 获取主胶料编码。
     *
     * @param row 存量结果行
     * @return 主胶料编码
     */
    String getMainGlueCode(R row);

    /**
     * 获取基部胶编码。
     *
     * @param row 存量结果行
     * @return 基部胶编码
     */
    String getBaseGlueCode(R row);

    /**
     * 获取口型板编码。
     *
     * @param row 存量结果行
     * @return 口型板编码
     */
    String getMouthPlateCode(R row);

    /**
     * 获取指定班次计划量。
     *
     * @param row        存量结果行
     * @param shiftOrder 班次序号（1-based）
     * @return 计划量
     */
    BigDecimal getShiftPlanQty(R row, int shiftOrder);

    /**
     * 获取指定班次 MES 完成量。
     *
     * @param row        存量结果行
     * @param shiftOrder 班次序号（1-based）
     * @return 完成量
     */
    BigDecimal getShiftFinishQty(R row, int shiftOrder);

    /**
     * 获取指定班次顺位。
     *
     * @param row        存量结果行
     * @param shiftOrder 班次序号（1-based）
     * @return 顺位
     */
    Integer getShiftSequence(R row, int shiftOrder);

    /**
     * 获取指定班次预计开始时间。
     *
     * @param row        存量结果行
     * @param shiftOrder 班次序号（1-based）
     * @return 预计开始时间
     */
    Date getShiftStartTime(R row, int shiftOrder);

    /**
     * 获取指定班次预计结束时间。
     *
     * @param row        存量结果行
     * @param shiftOrder 班次序号（1-based）
     * @return 预计结束时间
     */
    Date getShiftEndTime(R row, int shiftOrder);
}
