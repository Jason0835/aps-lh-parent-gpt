package com.zlt.aps.lh.component;

import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldResult;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldSummary;
import com.zlt.aps.lh.util.MonthPlanDayQtyUtil;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 读取原始月计划机台目标，并为置换后的余量收尾增机计算累计净欠产。
 *
 * @author APS
 * @date 2026/11/18
 */
public final class ShortageMachineDemandCalculator {

    /**
     * 仅提供无状态计算入口。
     */
    private ShortageMachineDemandCalculator() {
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
     * 按项目统一运行时区解析业务日期。
     *
     * @param date 已校验的业务时间
     * @return 业务自然日
     */
    private static LocalDate toLocalDate(java.util.Date date) {
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }
}
