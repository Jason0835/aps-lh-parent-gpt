package com.zlt.aps.lh.component;

import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldResult;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldSummary;
import com.zlt.aps.lh.util.MonthPlanDayQtyUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuLhCapacity;
import com.zlt.aps.mp.api.domain.capacity.MpDailyCapacityLimitVo;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 冻结累计净欠产对应的追补机台需求，保留月计划基础目标和实际数量账本。
 *
 * @author APS
 * @date 2026/11/18
 */
@Slf4j
public final class ShortageMachineDemandCalculator {

    /**
     * 仅提供无状态计算入口。
     */
    private ShortageMachineDemandCalculator() {
    }

    /**
     * 在基础数据就绪后一次计算窗口追补目标，避免续作预演、正式提交和补偿重复扩机。
     *
     * @param context 已加载月计划、实际完成量、余量、班次与基础机台目标的上下文
     */
    public static void initialize(LhScheduleContext context) {
        Map<String, Map<LocalDate, Integer>> demandMap = new LinkedHashMap<>();
        if (context.getScheduleDate() == null || context.getScheduleWindowShifts().isEmpty()) {
            context.setShortageRequiredMachineCountMap(Collections.emptyMap());
            return;
        }
        LocalDate startDate = toLocalDate(context.getScheduleDate());
        int threshold = context.getScheduleConfig().getNewSpecShortageAddMachineThreshold();
        for (Map.Entry<String, DailyMouldSummary> entry : context.getDailyMouldResultMap().entrySet()) {
            Map<LocalDate, Integer> targets = calculateTargets(context, entry.getValue(), startDate, threshold);
            if (!targets.isEmpty()) {
                demandMap.put(entry.getKey(), Collections.unmodifiableMap(targets));
            }
        }
        context.setShortageRequiredMachineCountMap(Collections.unmodifiableMap(demandMap));
    }

    /**
     * 读取已在机续作的保留参考上限；该数值仅适用于现有物理机台。
     *
     * @param context 本轮排程上下文
     * @param summary 物料与产品状态对应的原始日模具汇总
     * @param productionDate 目标业务日
     * @return 有效物理机台目标，基础维度缺失时为零
     */
    public static int resolveRetentionMachineCount(
            LhScheduleContext context, DailyMouldSummary summary, LocalDate productionDate) {
        if (summary == null || summary.getDayMould(productionDate) == null) {
            return 0;
        }
        String key = DailyMouldResult.buildCacheKey(summary.getMaterialCode(), summary.getProductStatus());
        return context.getShortageRequiredMachineCountMap().getOrDefault(key, Collections.emptyMap())
                .getOrDefault(productionDate, summary.getDayMachineQty(productionDate));
    }

    /**
     * 按排程月的同物料、同状态原始计划与完成量计算净欠产。
     *
     * @param context 本轮排程上下文
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @return 本月截至排程前一日的非负净欠产
     */
    public static int resolveNetShortage(LhScheduleContext context, String materialCode, String productStatus) {
        LocalDate start = toLocalDate(context.getScheduleDate());
        String key = MonthPlanDateResolver.buildMaterialStatusKey(materialCode, productStatus);
        FactoryMonthPlanProductionFinalResult plan = context.getMonthPlanByMaterialMonthMap().get(
                MonthPlanDateResolver.buildMaterialMonthKey(key, start.getYear(), start.getMonthValue()));
        return plan == null ? 0 : calculateNetShortage(context, plan, start);
    }

    /**
     * 读取原始月计划目标，仅供依赖原dayN的专用流程冻结准入，不作为普通补机上限。
     *
     * @param context 本轮排程上下文
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @param productionDate 原始计划业务日
     * @return 原始目标，日期或基础维度缺失时为零
     */
    public static int resolveBaseMachineCount(LhScheduleContext context, String materialCode,
            String productStatus, LocalDate productionDate) {
        DailyMouldSummary summary = context.getDailyMouldResultMap().get(
                DailyMouldResult.buildCacheKey(materialCode, productStatus));
        return summary == null || productionDate == null ? 0 : summary.getDayMachineQty(productionDate);
    }

    /**
     * 用基础目标覆盖量和标准班产计算最小追补机台数，只调整原有正目标日期。
     * 实际落量仍由候选机台的资源、时间及真实剩余量控制，不恢复旧历史欠产追加账本。
     *
     * @param context 已加载基础输入的上下文
     * @param summary 原始日目标汇总
     * @param startDate 实际窗口T日
     * @param threshold 严格大于才触发的欠产阈值
     * @return 当前月实际窗口内需要覆盖的有效目标
     */
    private static Map<LocalDate, Integer> calculateTargets(LhScheduleContext context,
            DailyMouldSummary summary, LocalDate startDate, int threshold) {
        String materialKey = MonthPlanDateResolver.buildMaterialStatusKey(
                summary.getMaterialCode(), summary.getProductStatus());
        FactoryMonthPlanProductionFinalResult plan = context.getMonthPlanByMaterialMonthMap().get(
                MonthPlanDateResolver.buildMaterialMonthKey(materialKey, startDate.getYear(), startDate.getMonthValue()));
        if (plan == null) {
            return Collections.emptyMap();
        }
        int historyShortage = calculateNetShortage(context, plan, startDate);
        int surplus = Math.max(0, context.getCleaningInitialSurplusQtyMap().getOrDefault(materialKey, 0));
        if (historyShortage <= threshold || surplus <= 0) {
            return Collections.emptyMap();
        }
        Map<LocalDate, Integer> capacities = calculateDailyCapacities(context, summary);
        long windowDemand = historyShortage
                - Math.max(0, context.getMaterialScheDayFinishQtyMap().getOrDefault(materialKey, 0));
        long baseCapacity = 0;
        long additionalMachineCapacity = 0;
        Map<LocalDate, Integer> targets = new LinkedHashMap<>();
        for (Map.Entry<LocalDate, Integer> entry : capacities.entrySet()) {
            LocalDate date = entry.getKey();
            if (date.getYear() != startDate.getYear() || date.getMonthValue() != startDate.getMonthValue()) {
                continue;
            }
            windowDemand += MonthPlanDayQtyUtil.resolveDayQty(plan, date.getDayOfMonth());
            int baseTarget = summary.getDayMachineQty(date);
            if (baseTarget > 0 && entry.getValue() > 0) {
                baseCapacity += (long) baseTarget * entry.getValue();
                additionalMachineCapacity += entry.getValue();
                targets.put(date, baseTarget);
            }
        }
        // 月余量已包含历史实际完成量，欠产只用于需求节奏，不能成为另一份可生产数量。
        windowDemand = Math.min(surplus, Math.max(0, windowDemand));
        long uncoveredQty = windowDemand - baseCapacity - threshold;
        if (uncoveredQty <= 0 || additionalMachineCapacity <= 0) {
            return Collections.emptyMap();
        }
        int additionalCount = Math.toIntExact((uncoveredQty + additionalMachineCapacity - 1)
                / additionalMachineCapacity);
        targets.replaceAll((date, baseTarget) -> Math.addExact(baseTarget, additionalCount));
        log.info("净欠产续作原机保留上限冻结, 工厂: {}, 批次: {}, T日: {}, 物料: {}, 状态: {}, "
                        + "累计净欠产: {}, 阈值: {}, 真实余量: {}, 窗口需求: {}, 基础目标容量: {}, "
                        + "每台追补容量: {}, 追补机台数: {}, 有效目标: {}",
                context.getFactoryCode(), context.getBatchNo(), startDate, summary.getMaterialCode(),
                summary.getProductStatus(), historyShortage, threshold, surplus, windowDemand,
                baseCapacity, additionalMachineCapacity, additionalCount, targets);
        return targets;
    }

    /**
     * 按当前自然月T日前的计划与实际合计求净差，允许超产日抵消欠产日。
     *
     * @param context 已按物料、状态和自然日加载完成量的上下文
     * @param plan T日所属月份计划
     * @param startDate 本轮T日，完成量统计不含当天
     * @return 非负累计净欠产
     */
    private static int calculateNetShortage(LhScheduleContext context,
            FactoryMonthPlanProductionFinalResult plan, LocalDate startDate) {
        String key = MonthPlanDateResolver.buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus());
        long netShortage = 0;
        for (LocalDate date = startDate.withDayOfMonth(1); date.isBefore(startDate); date = date.plusDays(1)) {
            netShortage += MonthPlanDayQtyUtil.resolveDayQty(plan, date.getDayOfMonth());
            netShortage -= Math.max(0, context.getMaterialMonthDailyFinishedQtyMap().getOrDefault(key + "_" + date, 0));
        }
        return Math.toIntExact(Math.max(0, netShortage));
    }

    /**
     * 按实际八班及已有班产修正规则构建单个物理机台的标准容量，停产日不提供追补机会。
     * 该容量只用于机台需求预估，不替代实际机台停机、维护、清洗或换模后的可排产能。
     *
     * @param context 本轮班次、工作日历与产能配置
     * @param summary 物料、产品状态及结构
     * @return 按业务日归集的非负标准容量
     */
    private static Map<LocalDate, Integer> calculateDailyCapacities(
            LhScheduleContext context, DailyMouldSummary summary) {
        MdmSkuLhCapacity capacity = context.getSkuLhCapacityMap().get(summary.getMaterialCode());
        if (capacity == null || capacity.getClassCapacity() == null || capacity.getClassCapacity() <= 0) {
            log.warn("净欠产追补缺少班产依据, 工厂: {}, 批次: {}, 物料: {}, 状态: {}",
                    context.getFactoryCode(), context.getBatchNo(), summary.getMaterialCode(), summary.getProductStatus());
            return Collections.emptyMap();
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        Map<Integer, Integer> shiftQuantities = new LinkedHashMap<>();
        for (LhShiftConfigVO shift : shifts) {
            shiftQuantities.put(shift.getShiftIndex(), ShiftCapacityResolverUtil.resolveActualShiftPlanQty(
                    capacity.getClassCapacity(), shift,
                    ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context),
                    ScheduleTypeEnum.CONTINUOUS.getCode()));
        }
        if (ShiftCapacityResolverUtil.isDailyStandardCapacityStructureMatched(context, summary.getStructureName())) {
            shiftQuantities = ShiftCapacityResolverUtil.adjustShiftPlanQtyMapByDailyStandard(
                    shifts, shiftQuantities, ShiftCapacityResolverUtil.resolveDailyStandardQty(capacity),
                    capacity.getClassCapacity(),
                    ShiftCapacityResolverUtil.resolveDailyStandardRemainShiftCapacityUpperLimit(
                            context, summary.getMaterialCode(), capacity.getClassCapacity()),
                    ShiftCapacityResolverUtil.resolveDailyStandardCapacityRemainShiftType(context),
                    false, ScheduleTypeEnum.CONTINUOUS.getCode());
        }
        Map<LocalDate, Integer> capacities = new LinkedHashMap<>();
        for (LhShiftConfigVO shift : shifts) {
            LocalDate date = toLocalDate(shift.getWorkDate());
            MpDailyCapacityLimitVo limit = context.getDailyCapacityLimitVoMap().get(date);
            int rate = limit == null || limit.getDayProductionRate() == null ? 0 : limit.getDayProductionRate();
            int quantity = Math.toIntExact((long) shiftQuantities.get(shift.getShiftIndex()) * rate / 100);
            capacities.merge(date, Math.max(0, quantity), Integer::sum);
        }
        return capacities;
    }

    /**
     * 按项目统一运行时区解析业务日期。
     *
     * @param date 已校验的业务时间
     * @return 业务自然日
     */
    private static LocalDate toLocalDate(java.util.Date date) {
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }
}
