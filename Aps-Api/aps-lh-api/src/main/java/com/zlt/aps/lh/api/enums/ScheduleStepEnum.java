/**
 * Copyright (c) 2008, 智立通（厦门）科技有限公司 All rights reserved。
 */
package com.zlt.aps.lh.api.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 排程步骤枚举
 *
 * @author zlt
 */
@Getter
@AllArgsConstructor
public enum ScheduleStepEnum {

    S4_1_PRE_VALIDATION("S4.1", "前置校验与数据清理"),
    S4_2_DATA_INIT("S4.2", "基础数据初始化"),
    S4_3_ADJUST_AND_GATHER("S4.3", "排程调整与SKU归集"),
    S4_4_CONTINUOUS_PRODUCTION("S4.4", "续作规格排产"),
    /**
     * 续作及换活字块完成后，按真实班次优先安排结构切换。
     */
    S4_4_7_STRUCTURE_SWITCH("S4.4.7", "结构切换排产"),
    /**
     * 结构切换后先完成续作增机，再追加原机合法剩余产能。
     */
    S4_4_8_STRUCTURE_ENDING_CONTINUATION("S4.4.8", "结构收尾续作增机回补"),
    S4_5_NEW_PRODUCTION("S4.5", "新增规格排产"),
    /**
     * 结构切换及回补之后、新增之前的专供机台转产下机与后料接续。
     */
    S4_5_4_DEDICATED_SUPPLY_TRANSFER("S4.5.4", "硫化机专供成型机转产处理"),
    /** S4.5.2 硫化日计划调整排产：新增排产全部完成后，基于剩余机台/产能处理月计划不存在的日计划调整物料 */
    S4_5_2_DAY_PLAN_ADJUST("S4.5.2", "硫化日计划调整排产"),
    /** S4.5.1 特殊材料硫化机置换：续作、换活字块、新增排产全部完成后，对仍未排上机台的特殊材料SKU执行兜底置换 */
    S4_5_1_SPECIAL_MATERIAL_SUBSTITUTION("S4.5.1", "特殊材料硫化机置换"),
    /** S4.5.3 试制/量试虚拟机台排产：全部实际机台排产阶段完成后，对仍有硫化余量的试制/量试新增候选执行最终兜底 */
    S4_5_3_TRIAL_VIRTUAL_MACHINE_PRODUCTION("S4.5.3", "试制/量试虚拟机台排产"),
    /**
     * 置换后的累计欠产余量收尾实机增产。
     */
    S4_5_5_SHORTAGE_ENDING_EXPANSION("S4.5.5", "累计欠产余量收尾增机"),
    S4_6_RESULT_VALIDATION("S4.6", "结果校验与发布保存");

    /** 步骤编码 */
    private final String code;

    /** 步骤描述 */
    private final String description;

    /**
     * 根据编码获取枚举
     *
     * @param code 步骤编码
     * @return 排程步骤枚举，未找到返回null
     */
    public static ScheduleStepEnum getByCode(String code) {
        if (code == null) {
            return null;
        }
        for (ScheduleStepEnum e : values()) {
            if (e.getCode().equals(code)) {
                return e;
            }
        }
        return null;
    }
}
