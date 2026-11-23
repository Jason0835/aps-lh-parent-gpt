package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.component.ShortageMachineDemandCalculator;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;

/**
 * 欠产收尾实机提交的结构班次与数量边界。
 */
public final class ShortageEndingExpansionPolicy {
    /**
     * 限制为无状态规则。
     */
    private ShortageEndingExpansionPolicy() {
    }

    /**
     * 检查实际业务日有计划且物理机并入班次实际占用集合后未超过上限。
     *
     * @param context 共享在机索引
     * @param sku 收尾需求
     * @param shift 首检或生产班次
     * @param machineCode 候选机台
     * @return 班次允许占用
     */
    public static boolean allows(LhScheduleContext context, SkuScheduleDTO sku, LhShiftConfigVO shift,
            String machineCode) {
        if (context.getStructureShiftInMachineIndex() == null || shift == null || shift.getWorkDate() == null
                || shift.getShiftIndex() == null || sku.getStructureName() == null || machineCode == null) {
            return false;
        }
        LocalDate date = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        if (!YearMonth.from(date).equals(YearMonth.from(
                context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate()))) {
            return false;
        }
        if (ShortageMachineDemandCalculator.resolveBaseMachineCount(context, sku.getMaterialCode(),
                sku.getProductStatus(), date) <= 0) {
            return false;
        }
        Set<String> actual = context.getStructureShiftInMachineIndex()
                .resolveRawInMachinePhysicalCodes(sku.getStructureName(), shift.getShiftIndex());
        int delta = actual.contains(LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode)) ? 0 : 1;
        return actual.size() + delta <= context.getStructurePlanMachineCount(date, sku.getStructureName());
    }

    /**
     * 在已落实的同侧生产结束后才允许追加新的换模，保护置换和前序排产形成的时间轴。
     *
     * @param context 已完成置换的资源上下文
     * @param plan 已声明单侧或整机的提案
     * @return 涉及机台均有可用的追加时段
     */
    public static boolean hasFreeTimeline(LhScheduleContext context, NewSpecMachineAssignmentPlan plan) {
        Date preparation = plan.getAvailabilityPlan().getChangeoverStartTime();
        if (preparation == null) {
            return false;
        }
        for (String machineCode : plan.getMatchResult().getDeclaredMachineCodes()) {
            for (LhScheduleResult row : context.getMachineAssignmentMap().getOrDefault(machineCode, Collections.emptyList())) {
                int last = ShiftFieldUtil.resolveLastPlannedShiftIndex(row);
                Date end = last > 0 ? ShiftFieldUtil.getShiftEndTime(row, last) : null;
                if (last > 0 && (end == null || end.after(preparation))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 从实际首检开始保留连续合法的生产时段，达到结构上限时截断该段。
     *
     * @param context 实际班次与占用
     * @param plan 已通过硬匹配的机料组合
     * @return 可提交的连续班次
     */
    public static List<LhShiftConfigVO> productionShifts(LhScheduleContext context, NewSpecMachineAssignmentPlan plan) {
        LhShiftConfigVO first = plan.getAvailabilityPlan().getProductionOccupationShift();
        if (first == null) {
            return Collections.emptyList();
        }
        List<LhShiftConfigVO> result = new ArrayList<>();
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (shift.getShiftIndex() < first.getShiftIndex()) {
                continue;
            }
            if (!allows(context, plan.getCandidate().getSku(), shift, plan.getMatchResult().getMachine().getMachineCode())) {
                break;
            }
            result.add(shift);
        }
        return result;
    }

    /**
     * 在提交快照内核对实际结果，包括单控双侧、跨班及仅首检占用。
     *
     * @param context 试提交后的运行态
     * @param firstResult 本次提交开始前结果条数
     * @return 拒绝原因，成功时为空
     */
    public static String validateCommit(LhScheduleContext context, int firstResult) {
        long quantity = 0;
        for (LhScheduleResult result : context.getScheduleResultList().subList(firstResult, context.getScheduleResultList().size())) {
            SkuScheduleDTO sku = context.getScheduleResultSourceSkuMap().get(result);
            quantity += ShiftFieldUtil.resolveScheduledQty(result);
            for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
                if (FirstInspectionQtyUtil.hasProductionOccupation(context, result, shift.getShiftIndex())
                        && (sku == null || !allows(context, sku, shift, result.getLhMachineCode()))) {
                    return "欠产增机实际首检或生产班次超过结构名额";
                }
            }
        }
        return quantity > 0 && quantity <= context.getShortageEndingAttemptQty()
                ? null : "欠产增机实排量为零或超过真实余量";
    }
}
