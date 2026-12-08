package com.zlt.aps.common.engine.schedule.engine;

import java.math.BigDecimal;

/**
 * 收尾间隔内禁排计划量结果构造器。
 *
 * <p>只保留待承接数量，不产生实际生产量、库存入账或工装消耗；领域服务负责写入
 * 对应 TM/TC 未排原因和解释证据。</p>
 */
public final class SchedulePostTailPlanQtyCalculator {

    private SchedulePostTailPlanQtyCalculator() {
    }

    /**
     * 按“当班需求＋保证需求－班初可用库存”的口径构造禁排结果。
     *
     * @param task 当前任务
     * @return 公共计划量结果
     */
    public static SchedulePlanQtyResultModel calculate(ScheduleTaskDraftModel task) {
        if (task == null) {
            return null;
        }
        return calculate(task, new SchedulePlanQtyResultModel());
    }

    /**
     * 两阶段禁排缺口同时考虑基础两班与原保证窗口。
     *
     * @param task 当前任务
     * @return 禁排计划量结果
     */
    public static SchedulePlanQtyResultModel calculateTwoPhase(ScheduleTaskDraftModel task) {
        if (task == null) {
            return null;
        }
        return calculate(task, new SchedulePlanQtyResultModel(), true);
    }

    /**
     * 使用调用方创建的结果对象构造收尾间隔内禁排结果，保留 TM/TC 的具体结果类型。
     *
     * @param <R>    计划量结果类型
     * @param task   当前任务
     * @param result 调用方创建的计划量结果对象
     * @return 填充后的原结果对象
     */
    public static <R extends SchedulePlanQtyResultModel> R calculate(
            ScheduleTaskDraftModel task, R result) {
        return calculate(task, result, false);
    }

    /**
     * 计算禁排班次待承接量并保留真实库存消耗。
     *
     * @param <R>      结果类型
     * @param task     当前任务
     * @param result   待填充的结果对象
     * @param twoPhase 是否使用两阶段基础请求口径
     * @return 填充后的结果对象
     */
    private static <R extends SchedulePlanQtyResultModel> R calculate(
            ScheduleTaskDraftModel task, R result, boolean twoPhase) {
        if (task == null || result == null) {
            return result;
        }
        BigDecimal currentDemandQty = nvl(task.getCurrentShiftDemandQty());
        BigDecimal guardDemandQty = nvl(task.getGuardDemandQty());
        BigDecimal stockQty = nvl(task.getRollingStockQty());
        boolean coverageCovered = ScheduleDemandWindowSupport.isEffectiveStockCoverageCovered(task);
        BigDecimal blockedQty;
        BigDecimal stockDeductQty;
        if (coverageCovered) {
            // 库存覆盖起排硬门禁优先于收尾间隔禁排：已覆盖时本班不起排，不再产生禁排缺口。
            blockedQty = BigDecimal.ZERO;
            BigDecimal coverageDemandQty = task.getStockCoverageDemandQty() != null
                    ? nvl(task.getStockCoverageDemandQty())
                    : currentDemandQty.add(nvl(task.getNextShiftDemandQty()));
            stockDeductQty = stockQty.min(coverageDemandQty).max(BigDecimal.ZERO);
        } else {
            BigDecimal demandAfterCurrent;
            if (ScheduleDemandOnlyQuantityPolicy.enabled(task)) {
                // 纯试制/量试按需生产仅覆盖当班，不以备库或跨班优先需求放大禁排缺口。
                demandAfterCurrent = BigDecimal.ZERO;
            } else {
                // 两阶段基础请求按参数化优先分配窗口计算，禁排缺口须覆盖优先分配与备库窗口两者较大值。
                BigDecimal priorityAfterCurrent = task.getBasePriorityDemandQty() != null
                        ? nvl(task.getBasePriorityDemandQty()).subtract(currentDemandQty).max(BigDecimal.ZERO)
                        : nvl(task.getNextShiftDemandQty());
                demandAfterCurrent = twoPhase ? guardDemandQty.max(priorityAfterCurrent)
                        : guardDemandQty;
            }
            BigDecimal grossDemandQty = currentDemandQty.add(demandAfterCurrent);
            blockedQty = grossDemandQty.subtract(stockQty).max(BigDecimal.ZERO);
            stockDeductQty = stockQty.min(grossDemandQty).max(BigDecimal.ZERO);
        }
        task.setPostTailBlockedQty(blockedQty);
        task.setStockDeductQty(stockDeductQty);
        // 禁排不代表生产，班末库存仍须扣除本班实际消耗，避免把班初库存冻结到下一班。
        task.setPlanStockQty(stockQty.subtract(currentDemandQty).max(BigDecimal.ZERO));
        task.setBaseDemandQty(blockedQty);
        task.setLossAddQty(BigDecimal.ZERO);
        task.setToolLimitAdjustQty(BigDecimal.ZERO);
        task.setToolOverflowQty(BigDecimal.ZERO);
        task.setMinStartAdjustQty(BigDecimal.ZERO);
        task.setTailRoundAdjustQty(BigDecimal.ZERO);
        task.setCapacityAdjustQty(BigDecimal.ZERO);
        task.setPreLossPlanQty(blockedQty);
        task.setPlanQtyBeforeToolLimit(blockedQty);
        task.setPlanQty(blockedQty);
        task.setCalcFormulaDesc(coverageCovered ? "配置库存覆盖窗口已覆盖，本班不起排" : "收尾后起排班次限制");

        result.setBaseDemandQty(blockedQty);
        result.setLossAddQty(BigDecimal.ZERO);
        result.setToolLimitAdjustQty(BigDecimal.ZERO);
        result.setToolOverflowQty(BigDecimal.ZERO);
        result.setMinStartAdjustQty(BigDecimal.ZERO);
        result.setTailRoundAdjustQty(BigDecimal.ZERO);
        result.setCapacityAdjustQty(BigDecimal.ZERO);
        result.setPreLossPlanQty(blockedQty);
        result.setPlanQtyBeforeToolLimit(blockedQty);
        result.setFinalPlanQty(blockedQty);
        result.setCalcFormulaDesc(task.getCalcFormulaDesc());
        return result;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
