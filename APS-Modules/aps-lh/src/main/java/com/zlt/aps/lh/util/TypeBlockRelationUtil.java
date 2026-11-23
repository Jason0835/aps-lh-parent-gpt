package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.MouldSelectionDecision;
import com.zlt.aps.lh.engine.strategy.support.MouldSelectionPolicy;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import java.util.Date;
import java.util.List;

import java.util.Objects;

/**
 * 换活字块关系判定工具。
 *
 * <p>换块必须保留动作前实际完整模具组且全部适配后料；指定模具需要实体更换时，
 * 由新增链按正规换模重新评估完整时间轴。关系有交集不能代替实际装机事实。</p>
 *
 * @author APS
 */
public final class TypeBlockRelationUtil {

    /**
     * 私有构造器，禁止实例化工具类。
     */
    private TypeBlockRelationUtil() {
    }

    /**
     * 判断当前首选合法完整组合是否可以按换活字块执行。
     *
     * <p>实际完整组缺失、不适配、资源不可用或首选组合需要拆装时返回 false。
     * 专用喷砂恢复候选执行正规换模，其他喷砂来源沿用原模整组核验。</p>
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param sku 候选SKU
     * @return true-同模具，允许按换活字块处理；false-不满足换活字块关系
     */
    public static boolean canChangeTypeBlock(LhScheduleContext context,
                                             MachineScheduleDTO machine,
                                             SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(machine) || Objects.isNull(sku)) {
            return false;
        }
        MouldSelectionDecision active = context.getActiveMouldSelections().get(machine.getMachineCode());
        if (active != null && active.matches(sku, machine.getMachineCode())) {
            return MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(active.getActionType());
        }
        Date reference = context.getCurrentScheduleDate() == null ? context.getScheduleDate() : context.getCurrentScheduleDate();
        if (reference == null) {
            return false;
        }
        reference = LhScheduleTimeUtil.resolveDayResourceReferenceTime(context, reference, machine);
        List<MouldSelectionDecision> decisions = MouldSelectionPolicy.candidates(context, sku, machine, reference);
        return !decisions.isEmpty() && MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(decisions.get(0).getActionType());
    }

}
