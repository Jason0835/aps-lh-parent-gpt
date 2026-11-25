package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.component.EmbryoEndingStructureMachineExemptionPolicy;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldSummary;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 在首次提前上机至来源日之前，逐班核对已绑定机台与其他物料正常计划需要的名额。
 *
 * @author APS
 * @since 2026/11/19
 */
public final class StructureSwitchEarlyMachineReservation {

    /**
     * 仅提供只读试算。
     */
    private StructureSwitchEarlyMachineReservation() {
    }

    /**
     * 核对提前候选跨班占用，返回首个无法兼顾正常计划的班次。
     *
     * @param context 当前已提交的计划、绑定及数量账本
     * @param plan 已冻结的结构切换提案
     * @param sku 当前提前生产物料
     * @param machineCode 候选机台
     * @param futureDate 原计划首日
     * @param shifts 实际占用或仍需试算的有序班次
     * @return 拒绝明细，全部通过时为空
     */
    public static StructureMachineLimitDecision evaluate(LhScheduleContext context, StructureSwitchPlan plan,
            SkuScheduleDTO sku, String machineCode, LocalDate futureDate, Iterable<LhShiftConfigVO> shifts) {
        if (plan == null || sku == null || futureDate == null || context.isIsolatedNextShiftPlan()
                || PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)
                || PreviousAlternateStructureLimitExemptionPolicy.resolvePlan(context, sku, machineCode) != null) {
            return null;
        }
        String structure = sku.getStructureName();
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        String skuKey = StructureSwitchCandidateScope.skuKey(sku);
        LhShiftConfigVO first = StructureSwitchSchedulingPolicy.resolveFirstShift(context, plan);
        if (first == null) {
            return null;
        }
        LhShiftConfigVO lastSpecial = Integer.valueOf(1).equals(plan.getSource().getIsWaitNotify())
                ? StructureSwitchSchedulingPolicy.nextShift(context, first.getShiftStartDateTime()) : first;
        Map<LocalDate, List<LhShiftConfigVO>> shiftsByDate =
                LhScheduleTimeUtil.groupByWorkDate(context.getScheduleWindowShifts());
        for (LhShiftConfigVO shift : shifts) {
            LocalDate date = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            if (!date.isBefore(futureDate)) {
                continue;
            }
            if (shift.getShiftIndex() < plan.getFirstQuantityShift().getShiftIndex()
                    || lastSpecial == null || !shift.getShiftStartDateTime().after(lastSpecial.getShiftStartDateTime())
                    || EmbryoEndingStructureMachineExemptionPolicy.isExempt(context, structure,
                    sku.getEmbryoCode(), structure, shift)) {
                continue;
            }
            int limit = EarlyProductionChecker.resolveEffectiveStructurePlanMachineCount(context, sku, date, futureDate);
            Set<String> occupied = StructureSwitchSchedulingPolicy.resolveOccupiedPhysicalMachines(context, structure, shift);
            Map<String, Set<String>> bySku = new LinkedHashMap<>();
            for (ActiveMachineBinding binding : context.getPreScheduledMachineBindingList()) {
                if (!structure.equals(binding.getSku().getStructureName()) || !binding.isCurrent(context)
                        || binding.getMachineDemandStartDate() == null || date.isBefore(binding.getMachineDemandStartDate())
                        || context.getScheduleWindowShifts().stream().noneMatch(prior ->
                        prior.getShiftIndex() <= shift.getShiftIndex() && FirstInspectionQtyUtil.hasProductionOccupation(
                                context, binding.getScheduleResult(), prior.getShiftIndex()))
                        || context.getSkuProductionRemainingQtyMap().getOrDefault(
                        binding.getSkuKey(), binding.getSku().getRemainingScheduleQty()) <= 0
                        || EmbryoEndingStructureMachineExemptionPolicy.isExempt(context, structure,
                        binding.getSku().getEmbryoCode(), structure, shift)) {
                    continue;
                }
                String code = LhSingleControlMachineUtil.resolvePhysicalMachineCode(binding.getMachineCode());
                occupied.add(code);
                bySku.computeIfAbsent(binding.getSkuKey(), ignored -> new LinkedHashSet<>()).add(code);
            }
            List<LhShiftConfigVO> dayShifts = shiftsByDate.getOrDefault(date, Collections.emptyList());
            for (LhScheduleResult row : context.getScheduleResultList()) {
                if (!structure.equals(row.getStructureName())) {
                    continue;
                }
                String code = LhSingleControlMachineUtil.resolvePhysicalMachineCode(row.getLhMachineCode());
                if (occupied.contains(code) && coversNormalMachineDemand(context, row, shift, dayShifts)) {
                    bySku.computeIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(row.getMaterialCode(),
                            row.getProductStatus()), ignored -> new LinkedHashSet<>()).add(code);
                }
            }
            int normalGap = 0;
            for (DailyMouldSummary summary : context.getDailyMouldResultMap().values()) {
                if (!structure.equals(summary.getStructureName())) {
                    continue;
                }
                String key = MonthPlanDateResolver.buildMaterialStatusKey(summary.getMaterialCode(), summary.getProductStatus());
                if (skuKey.equals(key)) {
                    continue;
                }
                int target = summary.getDayMachineQty(date);
                SkuScheduleDTO other = context.getStructureSwitchCandidateSkuMap().get(key);
                Integer remaining = context.getSkuProductionRemainingQtyMap().get(key);
                Integer futureRemaining = other == null ? null : context.resolveInactiveFutureDemandQty(other);
                if (futureRemaining != null) {
                    remaining = futureRemaining;
                }
                if (target > 0 && (remaining == null || remaining > 0)
                        && (other == null || !EmbryoEndingStructureMachineExemptionPolicy.isExempt(
                        context, structure, other.getEmbryoCode(), structure, shift))) {
                    normalGap += Math.max(0, target - bySku.getOrDefault(key, Collections.emptySet()).size());
                }
            }
            int delta = occupied.contains(physical) ? 0 : 1;
            if (occupied.size() + delta + normalGap > limit) {
                String reason = "结构切换提前机台名额不足，班次=" + shift.getShiftIndex() + "，已占=" + occupied
                        + "，新增=" + delta + "，正常计划待补=" + normalGap + "，上限=" + limit;
                return new StructureMachineLimitDecision(true, false, DailySchedulePhase.EARLY_PRODUCTION, date,
                        shift.getShiftIndex(), shift.getShiftStartDateTime(), shift.getShiftEndDateTime(), machineCode,
                        physical, sku.getMaterialCode(), structure, futureDate, occupied, occupied, delta, limit,
                        reason, StructureLimitRejectionCode.MACHINE_COUNT_LIMIT);
            }
        }
        return null;
    }

    /**
     * 判断本班已占物理机上的结果是否落实了该物料的正常日目标台数。
     *
     * @param context 保存已提交结果及首检占用的上下文
     * @param row 同结构、同物理机的排程结果
     * @param shift 当前核对名额的班次
     * @param dayShifts 当前业务日的窗口班次
     * @return 本班或同日后续班次存在有效的非豁免生产占用时返回真
     */
    private static boolean coversNormalMachineDemand(LhScheduleContext context, LhScheduleResult row,
            LhShiftConfigVO shift, List<LhShiftConfigVO> dayShifts) {
        String structure = row.getStructureName();
        if (FirstInspectionQtyUtil.hasProductionOccupation(context, row, shift.getShiftIndex())
                && !EmbryoEndingStructureMachineExemptionPolicy.isExempt(
                context, structure, row.getEmbryoCode(), structure, shift)) {
            return true;
        }
        // 后料已落实到本班计数的机台，只抵扣其日目标，不增加本班实际占机。
        for (LhShiftConfigVO laterShift : dayShifts) {
            if (laterShift.getShiftIndex() > shift.getShiftIndex()
                    && FirstInspectionQtyUtil.hasProductionOccupation(context, row, laterShift.getShiftIndex())
                    && !EmbryoEndingStructureMachineExemptionPolicy.isExempt(
                    context, structure, row.getEmbryoCode(), structure, laterShift)) {
                return true;
            }
        }
        return false;
    }
}
