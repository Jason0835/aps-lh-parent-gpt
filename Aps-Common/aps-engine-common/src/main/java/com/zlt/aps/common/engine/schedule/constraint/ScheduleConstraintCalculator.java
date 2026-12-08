package com.zlt.aps.common.engine.schedule.constraint;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * 胎面、胎侧共用的排程约束纯计算器。
 *
 * <p>本类无数据库、Spring 和运行态上下文依赖，相同输入必须得到相同结果。</p>
 */
public class ScheduleConstraintCalculator {

    private static final BigDecimal MINUTES_PER_HOUR = new BigDecimal("60");

    private static final int CALCULATION_SCALE = 8;

    /** 保持 TM/TC 既有切换小时折算精度，避免公共化改变排程结果。 */
    private static final int SWITCH_CALCULATION_SCALE = 6;

    private static final BigDecimal ONE_HUNDRED = new BigDecimal("100");

    /**
     * 按损耗率、最小起排量和卷曲长度依次结算计划量。
     *
     * <p>损耗率使用百分比口径。收尾任务可通过 {@code skipMinStartAndRound} 跳过最小起排和卷曲取整，
     * 但仍会计算损耗补偿量。</p>
     *
     * @param preLossPlanQty 损耗计算前计划量
     * @param lossRatePercent 损耗率百分比
     * @param minStartQty 最小起排量
     * @param curlRollLength 卷曲长度
     * @param skipMinStartAndRound 是否跳过最小起排和卷曲取整
     * @param calculationScale 小数计算精度；负数按0处理
     * @return 计划量各阶段结算结果
     */
    public SchedulePlanQtyAdjustmentResult calculatePlanQtyAfterLoss(BigDecimal preLossPlanQty,
                                                                     BigDecimal lossRatePercent,
                                                                     BigDecimal minStartQty,
                                                                     BigDecimal curlRollLength,
                                                                     boolean skipMinStartAndRound,
                                                                      int calculationScale) {
        int normalizedScale = Math.max(calculationScale, 0);
        BigDecimal normalizedPreLossPlanQty = this.nonNegative(preLossPlanQty)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        BigDecimal normalizedLossRate = this.nonNegative(lossRatePercent);
        BigDecimal lossAddQty = BigDecimal.ZERO.setScale(normalizedScale, RoundingMode.HALF_UP);
        if (normalizedPreLossPlanQty.compareTo(BigDecimal.ZERO) > 0
                && normalizedLossRate.compareTo(BigDecimal.ZERO) > 0) {
            lossAddQty = normalizedPreLossPlanQty.multiply(normalizedLossRate)
                    .divide(ONE_HUNDRED, normalizedScale, RoundingMode.HALF_UP);
        }
        BigDecimal planQtyAfterLoss = normalizedPreLossPlanQty.add(lossAddQty)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        BigDecimal planQtyAfterMinStart = planQtyAfterLoss;
        BigDecimal normalizedMinStartQty = this.nonNegative(minStartQty)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        if (!skipMinStartAndRound
                && planQtyAfterLoss.compareTo(BigDecimal.ZERO) > 0
                && normalizedMinStartQty.compareTo(BigDecimal.ZERO) > 0
                && planQtyAfterLoss.compareTo(normalizedMinStartQty) < 0) {
            planQtyAfterMinStart = normalizedMinStartQty;
        }
        BigDecimal minStartAdjustQty = planQtyAfterMinStart.subtract(planQtyAfterLoss)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        BigDecimal finalPlanQty = planQtyAfterMinStart;
        BigDecimal normalizedCurlRollLength = this.nonNegative(curlRollLength)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        if (!skipMinStartAndRound
                && planQtyAfterMinStart.compareTo(BigDecimal.ZERO) > 0
                && normalizedCurlRollLength.compareTo(BigDecimal.ZERO) > 0) {
            finalPlanQty = planQtyAfterMinStart.divide(normalizedCurlRollLength, 0, RoundingMode.CEILING)
                    .multiply(normalizedCurlRollLength)
                    .setScale(normalizedScale, RoundingMode.HALF_UP);
        }
        BigDecimal roundAdjustQty = finalPlanQty.subtract(planQtyAfterMinStart)
                .setScale(normalizedScale, RoundingMode.HALF_UP);

        SchedulePlanQtyAdjustmentResult result = new SchedulePlanQtyAdjustmentResult();
        result.setPreLossPlanQty(normalizedPreLossPlanQty);
        result.setLossAddQty(lossAddQty);
        result.setPlanQtyAfterLoss(planQtyAfterLoss);
        result.setMinStartAdjustQty(minStartAdjustQty);
        result.setPlanQtyAfterMinStart(planQtyAfterMinStart);
        result.setRoundAdjustQty(roundAdjustQty);
        result.setFinalPlanQty(finalPlanQty);
        return result;
    }

    /**
     * 将资源限制后的非收尾正计划量向上补齐为整卷。
     *
     * <p>计划量在资源限制前已经完成常规卷数取整。工装余额或机台剩余产能再次截断后，
     * 需要恢复为完整卷生产量；资源可用量为零、收尾任务、卷曲长度无效以及未发生截断时
     * 保留限制结果。调用方必须以本方法返回的实际生产量扣减剩余需求和资源余额。</p>
     *
     * @param requestedPlanQty 资源限制前请求量
     * @param limitedPlanQty   资源限制得到的原始承接量
     * @param curlRollLength   有效卷曲长度
     * @param tailTask         是否为收尾任务
     * @return 实际承接量；满足补整卷条件时按有效卷曲长度向上取整
     */
    public BigDecimal roundUpLimitedPlanQty(BigDecimal requestedPlanQty, BigDecimal limitedPlanQty,
                                            BigDecimal curlRollLength, boolean tailTask) {
        BigDecimal normalizedRequestedPlanQty = this.nonNegative(requestedPlanQty);
        BigDecimal normalizedLimitedPlanQty = this.nonNegative(limitedPlanQty);
        BigDecimal normalizedCurlRollLength = this.nonNegative(curlRollLength);
        if (tailTask || normalizedLimitedPlanQty.compareTo(BigDecimal.ZERO) <= 0
                || normalizedLimitedPlanQty.compareTo(normalizedRequestedPlanQty) >= 0
                || normalizedCurlRollLength.compareTo(BigDecimal.ZERO) <= 0) {
            return normalizedLimitedPlanQty;
        }
        return normalizedLimitedPlanQty.divide(normalizedCurlRollLength, 0, RoundingMode.CEILING)
                .multiply(normalizedCurlRollLength);
    }

    /**
     * 按当日成型总余量额度封顶计划量。
     *
     * <p>额度为未配置（空）时保持原值；额度为零或负值时当日不允许排产，返回零；
     * 计划量未超过额度时保持原值且不做整数取整，保证未超限任务继续走既有整卷取整；
     * 超过额度时取额度并向上取整到整数米。</p>
     *
     * <p>向上取整可能使结果略微超过工装上限（不足一米），这是业务已接受的取舍，
     * 调用方需记录 {@code tailQuotaToolOverdrawnQty} 证据。</p>
     *
     * @param planQty   封顶前计划量
     * @param available 当日可用额度；为空表示未启用额度
     * @return 封顶后的计划量
     */
    public BigDecimal capByTailQuota(BigDecimal planQty, BigDecimal available) {
        BigDecimal normalizedPlanQty = this.nonNegative(planQty);
        if (available == null) {
            return normalizedPlanQty;
        }
        if (available.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        if (normalizedPlanQty.compareTo(available) <= 0) {
            return normalizedPlanQty;
        }
        return available.setScale(0, RoundingMode.CEILING);
    }

    /**
     * 解析生效的收尾最小计划量（向上取整为整数米，0 表示不限制）。
     *
     * @param tailMinPlanQty 任务配置的收尾最小计划量
     * @return 生效的收尾最小计划量（整数米）
     */
    public BigDecimal resolveEffectiveTailMinPlanQty(BigDecimal tailMinPlanQty) {
        BigDecimal normalized = this.nonNegative(tailMinPlanQty);
        return normalized.signum() > 0 ? normalized.setScale(0, RoundingMode.CEILING) : BigDecimal.ZERO;
    }

    /**
     * 计算两个相邻任务之间的切换产能。
     *
     * @param previousTask 前置任务；班次没有有效前置时可为空
     * @param currentTask 当前任务
     * @param constraintConfig 约束参数；为空时按零扣减
     * @return 切换产能扣减明细
     */
    public ScheduleTransitionConstraintResult calculateTransition(ScheduleTaskConstraint previousTask,
                                                                  ScheduleTaskConstraint currentTask,
                                                                  ScheduleConstraintConfig constraintConfig) {
        ScheduleTransitionConstraintResult result = new ScheduleTransitionConstraintResult();
        if (previousTask == null || currentTask == null || constraintConfig == null) {
            return result;
        }
        if (this.isConfirmedChange(previousTask.getSpecCode(), currentTask.getSpecCode())) {
            BigDecimal specSwitchHours = this.nonNegative(constraintConfig.getSpecChangeMinutes())
                    .divide(MINUTES_PER_HOUR, CALCULATION_SCALE, RoundingMode.HALF_UP);
            result.setSpecSwitchCapacityDeduct(specSwitchHours
                    .multiply(this.nonNegative(currentTask.getMachineSpeed())));
        }
        if (this.isConfirmedChange(previousTask.getGlueCode(), currentTask.getGlueCode())) {
            result.setGlueSwitchCapacityDeduct(
                    this.nonNegative(constraintConfig.getGlueChangeCapacityDeduct()));
        }
        return result;
    }

    /**
     * 分别计算收尾计划候选和收尾上限候选的含损耗数量，并取两者较小值。
     *
     * @param planBaseQty      计划候选损耗前数量
     * @param tailLimitQty     收尾上限损耗前数量
     * @param lossRatePercent  损耗率百分比
     * @param calculationScale 计算小数位数
     * @return 两类候选及最终选中候选
     */
    public ScheduleTailPlanQtyAdjustmentResult calculateTailPlanQtyAfterLoss(BigDecimal planBaseQty,
                                                                             BigDecimal tailLimitQty,
                                                                             BigDecimal lossRatePercent,
                                                                             BigDecimal tailMinPlanQty,
                                                                             int calculationScale) {
        return this.calculateTailPlanQtyAfterLoss(planBaseQty, tailLimitQty, lossRatePercent,
                tailMinPlanQty, calculationScale, false);
    }

    /**
     * 分别计算收尾计划候选和收尾上限候选的含损耗数量，并取两者较小值。
     *
     * <p>{@code ceilToInteger} 为真时，选中候选的最终计划量向上取整到整数米；收尾最低量分支的
     * 最小起排调整量改为按取整后的值计算，避免出现超出最低量的负向调整。损耗后计划量始终保留
     * 真实结算值，不被取整结果回写。</p>
     *
     * @param planBaseQty      计划候选损耗前数量
     * @param tailLimitQty     收尾上限损耗前数量
     * @param lossRatePercent  损耗率百分比
     * @param tailMinPlanQty   收尾最低起排量
     * @param calculationScale 计算小数位数
     * @param ceilToInteger    是否把选中候选向上取整到整数米
     * @return 两类候选及最终选中候选
     */
    public ScheduleTailPlanQtyAdjustmentResult calculateTailPlanQtyAfterLoss(BigDecimal planBaseQty,
                                                                             BigDecimal tailLimitQty,
                                                                             BigDecimal lossRatePercent,
                                                                             BigDecimal tailMinPlanQty,
                                                                             int calculationScale,
                                                                             boolean ceilToInteger) {
        SchedulePlanQtyAdjustmentResult planCandidate = this.calculatePlanQtyAfterLoss(
                planBaseQty, lossRatePercent, null, null, true, calculationScale);
        SchedulePlanQtyAdjustmentResult tailLimitCandidate = this.calculatePlanQtyAfterLoss(
                tailLimitQty, lossRatePercent, null, null, true, calculationScale);
        ScheduleTailPlanQtyAdjustmentResult result = new ScheduleTailPlanQtyAdjustmentResult();
        result.setPlanCandidate(planCandidate);
        result.setTailLimitCandidate(tailLimitCandidate);
        SchedulePlanQtyAdjustmentResult selected = planCandidate.getFinalPlanQty()
                .compareTo(tailLimitCandidate.getFinalPlanQty()) <= 0
                ? planCandidate : tailLimitCandidate;

        int normalizedScale = Math.max(calculationScale, 0);
        SchedulePlanQtyAdjustmentResult finalSelected = new SchedulePlanQtyAdjustmentResult();
        finalSelected.setPreLossPlanQty(selected.getPreLossPlanQty());
        finalSelected.setLossAddQty(selected.getLossAddQty());
        finalSelected.setPlanQtyAfterLoss(selected.getPlanQtyAfterLoss());
        finalSelected.setRoundAdjustQty(selected.getRoundAdjustQty());

        BigDecimal ceiledQty = ceilToInteger
                ? selected.getFinalPlanQty().setScale(0, RoundingMode.CEILING)
                .setScale(normalizedScale, RoundingMode.HALF_UP)
                : selected.getFinalPlanQty();

        BigDecimal normalizedTailMinPlanQty = this.nonNegative(tailMinPlanQty)
                .setScale(normalizedScale, RoundingMode.HALF_UP);
        BigDecimal currentPlanQty = selected.getFinalPlanQty();
        if (currentPlanQty.compareTo(BigDecimal.ZERO) > 0
                && normalizedTailMinPlanQty.compareTo(BigDecimal.ZERO) > 0
                && currentPlanQty.compareTo(normalizedTailMinPlanQty) < 0) {
            // 收尾最低量分支：取整开启时用取整后的值做被减数，否则沿用损耗后计划量
            BigDecimal subtrahend = ceilToInteger ? ceiledQty : selected.getPlanQtyAfterLoss();
            finalSelected.setPlanQtyAfterMinStart(normalizedTailMinPlanQty);
            finalSelected.setMinStartAdjustQty(normalizedTailMinPlanQty.subtract(subtrahend)
                    .setScale(normalizedScale, RoundingMode.HALF_UP));
            finalSelected.setFinalPlanQty(normalizedTailMinPlanQty);
        } else {
            finalSelected.setPlanQtyAfterMinStart(selected.getPlanQtyAfterMinStart());
            finalSelected.setMinStartAdjustQty(selected.getMinStartAdjustQty());
            finalSelected.setFinalPlanQty(ceiledQty);
        }
        result.setSelectedCandidate(finalSelected);
        return result;
    }

    /**
     * 分别计算收尾计划候选和收尾上限候选的含损耗数量，并取两者较小值。
     *
     * @param planBaseQty      计划候选损耗前数量
     * @param tailLimitQty     收尾上限损耗前数量
     * @param lossRatePercent  损耗率百分比
     * @param calculationScale 计算小数位数
     * @return 两类候选及最终选中候选
     */
    public ScheduleTailPlanQtyAdjustmentResult calculateTailPlanQtyAfterLoss(BigDecimal planBaseQty,
                                                                             BigDecimal tailLimitQty,
                                                                             BigDecimal lossRatePercent,
                                                                             int calculationScale) {
        return this.calculateTailPlanQtyAfterLoss(planBaseQty, tailLimitQty, lossRatePercent, null, calculationScale);
    }

    /**
     * 将固定产能扣减量按生产速度换算为切换小时数。
     *
     * @param capacityDeduct 固定产能扣减量
     * @param machineSpeed 当前任务生产速度
     * @return 非负切换小时数；扣减量或速度无效时返回零
     */
    public BigDecimal convertCapacityDeductToHours(BigDecimal capacityDeduct, BigDecimal machineSpeed) {
        BigDecimal normalizedCapacityDeduct = this.nonNegative(capacityDeduct);
        BigDecimal normalizedMachineSpeed = this.nonNegative(machineSpeed);
        if (normalizedCapacityDeduct.compareTo(BigDecimal.ZERO) <= 0
                || normalizedMachineSpeed.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        return normalizedCapacityDeduct.divide(normalizedMachineSpeed, SWITCH_CALCULATION_SCALE,
                RoundingMode.HALF_UP);
    }

    /**
     * 计算班次扣除已排计划量和完整任务链切换后的剩余产能。
     *
     * @param baseCapacity 已扣除维修等班次静态限制的基础产能
     * @param assignedPlanQty 班次已排计划量
     * @param switchCapacityDeduct 班次完整任务链切换扣减
     * @return 非负剩余产能
     */
    public BigDecimal calculateRemainCapacity(BigDecimal baseCapacity, BigDecimal assignedPlanQty,
                                              BigDecimal switchCapacityDeduct) {
        return this.nonNegative(baseCapacity)
                .subtract(this.nonNegative(assignedPlanQty))
                .subtract(this.nonNegative(switchCapacityDeduct))
                .max(BigDecimal.ZERO);
    }

    /**
     * 计算扣除检修、已排计划和切换损失后的剩余产能。
     *
     * @param maxCapacity 班次最大产能
     * @param maintenanceDeduct 检修产能扣减量
     * @param assignedPlanQty 班次已排计划量
     * @param existingSwitchDeduct 班次内已发生切换扣减量
     * @param currentSwitchDeduct 当前候选任务切换扣减量
     * @return 不小于零的剩余产能
     */
    public BigDecimal calculateRemainCapacity(BigDecimal maxCapacity, BigDecimal maintenanceDeduct,
                                              BigDecimal assignedPlanQty, BigDecimal existingSwitchDeduct,
                                              BigDecimal currentSwitchDeduct) {
        BigDecimal baseCapacity = this.nonNegative(maxCapacity).subtract(this.nonNegative(maintenanceDeduct));
        BigDecimal totalSwitchDeduct = this.nonNegative(existingSwitchDeduct)
                .add(this.nonNegative(currentSwitchDeduct));
        return this.calculateRemainCapacity(baseCapacity, assignedPlanQty, totalSwitchDeduct);
    }

    /**
     * 根据当前可用工装数量限制任务可排量。
     *
     * @param requestedPlanQty 当前希望安排的计划量
     * @param availableToolQty 当前全局可用工装数量；为空表示未启用工装限制
     * @param curlRollLength 单套工装可生产长度
     * @return 工装允许的非负计划量
     */
    public BigDecimal limitPlanQtyByTool(BigDecimal requestedPlanQty, BigDecimal availableToolQty,
                                         BigDecimal curlRollLength) {
        BigDecimal normalizedRequestedQty = this.nonNegative(requestedPlanQty);
        if (availableToolQty == null || this.nonNegative(curlRollLength).compareTo(BigDecimal.ZERO) <= 0) {
            return normalizedRequestedQty;
        }
        BigDecimal maxPlanQty = this.nonNegative(availableToolQty)
                .multiply(this.nonNegative(curlRollLength));
        return normalizedRequestedQty.min(maxPlanQty).max(BigDecimal.ZERO);
    }

    /**
     * 计算实际计划量占用的工装数量。
     *
     * @param assignedPlanQty 实际安排计划量
     * @param curlRollLength 单套工装可生产长度
     * @return 非负工装占用量；长度无效时返回0
     */
    public BigDecimal calculateToolUsedQty(BigDecimal assignedPlanQty, BigDecimal curlRollLength) {
        if (this.nonNegative(curlRollLength).compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        return this.nonNegative(assignedPlanQty).divide(this.nonNegative(curlRollLength),
                CALCULATION_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 按历史班次级接口口径计算成型消耗折算的释放工装，并限制在工装池上下限内。
     *
     * <p>自动排程的班前释放由机台分配策略调用本方法完成；任务结算阶段不再重复释放成型需求。
     * 本方法仍保留给兼容调用方使用。</p>
     *
     * @param availableToolQty 释放前可用工装数量
     * @param releasedToolQty 成型消耗折算的释放工装数量
     * @param totalToolQty 工装池上限；为空时不限制上限
     * @return 释放后的可用工装数量；释放前余额为空时返回空
     */
    public BigDecimal settleReleasedToolLedger(BigDecimal availableToolQty,
                                               BigDecimal releasedToolQty,
                                               BigDecimal totalToolQty) {
        if (availableToolQty == null) {
            return null;
        }
        BigDecimal settledQty = this.nonNegative(availableToolQty)
                .add(this.nonNegative(releasedToolQty));
        if (totalToolQty != null) {
            settledQty = settledQty.min(this.nonNegative(totalToolQty));
        }
        return settledQty.max(BigDecimal.ZERO).setScale(CALCULATION_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 按生产增量和成型消耗量结算一次全局工装账本。
     *
     * <p>生产增量受当前可用工装限制，成型消耗量用于释放已占用工装。人工滚动仍可传入命令增量，
     * 自动排程的班前释放和任务生产占用也通过本计算器保持同一工装折算口径。</p>
     *
     * @param requestedProductionQty 请求新增的生产量
     * @param releasedDemandQty 当前结算释放的成型需求量
     * @param availableToolQty 结算前可用工装；为空表示未启用工装限制
     * @param totalToolQty 工装池上限；为空时不额外限制上限
     * @param curlRollLength 单套工装可生产长度
     * @return 工装账本结算结果
     */
    public ScheduleToolLedgerResult settleToolLedger(BigDecimal requestedProductionQty,
                                                     BigDecimal releasedDemandQty,
                                                     BigDecimal availableToolQty,
                                                     BigDecimal totalToolQty,
                                                     BigDecimal curlRollLength) {
        ScheduleToolLedgerResult result = new ScheduleToolLedgerResult();
        BigDecimal normalizedProductionQty = this.nonNegative(requestedProductionQty);
        BigDecimal normalizedReleasedQty = this.nonNegative(releasedDemandQty);
        result.setAvailableToolQty(availableToolQty);
        if (availableToolQty == null || this.nonNegative(curlRollLength).compareTo(BigDecimal.ZERO) <= 0) {
            result.setAllowedPlanQty(normalizedProductionQty);
            result.setOverflowPlanQty(BigDecimal.ZERO);
            result.setToolUsedQty(BigDecimal.ZERO.setScale(CALCULATION_SCALE, RoundingMode.HALF_UP));
            result.setRemainingToolQty(availableToolQty);
            return result;
        }
        BigDecimal releasedToolQty = this.calculateToolUsedQty(normalizedReleasedQty, curlRollLength);
        BigDecimal balanceAfterRelease = this.nonNegative(availableToolQty).add(releasedToolQty);
        if (totalToolQty != null) {
            balanceAfterRelease = balanceAfterRelease.min(this.nonNegative(totalToolQty));
        }
        BigDecimal allowedPlanQty = this.limitPlanQtyByTool(
                normalizedProductionQty, balanceAfterRelease, curlRollLength);
        BigDecimal productionToolQty = this.calculateToolUsedQty(allowedPlanQty, curlRollLength);
        BigDecimal toolUsedQty = productionToolQty.subtract(releasedToolQty)
                .setScale(CALCULATION_SCALE, RoundingMode.HALF_UP);
        BigDecimal remainingToolQty = balanceAfterRelease.subtract(productionToolQty).max(BigDecimal.ZERO);
        if (totalToolQty != null) {
            remainingToolQty = remainingToolQty.min(this.nonNegative(totalToolQty));
        }
        result.setAllowedPlanQty(allowedPlanQty);
        result.setOverflowPlanQty(normalizedProductionQty.subtract(allowedPlanQty).max(BigDecimal.ZERO));
        result.setToolUsedQty(toolUsedQty);
        result.setRemainingToolQty(remainingToolQty.setScale(CALCULATION_SCALE, RoundingMode.HALF_UP));
        return result;
    }

    /**
     * 结算已经通过前置约束确认的生产量，不再次压缩计划量。
     *
     * @param committedProductionQty 已确认生产量
     * @param releasedDemandQty 当前结算释放的成型需求量
     * @param availableToolQty 结算前可用工装
     * @param totalToolQty 工装池上限
     * @param curlRollLength 单套工装可生产长度
     * @return 工装账本结算结果
     */
    public ScheduleToolLedgerResult settleCommittedToolLedger(BigDecimal committedProductionQty,
                                                              BigDecimal releasedDemandQty,
                                                              BigDecimal availableToolQty,
                                                              BigDecimal totalToolQty,
                                                              BigDecimal curlRollLength) {
        ScheduleToolLedgerResult result = new ScheduleToolLedgerResult();
        BigDecimal normalizedProductionQty = this.nonNegative(committedProductionQty);
        result.setAvailableToolQty(availableToolQty);
        result.setAllowedPlanQty(normalizedProductionQty);
        result.setOverflowPlanQty(BigDecimal.ZERO);
        if (availableToolQty == null || this.nonNegative(curlRollLength).compareTo(BigDecimal.ZERO) <= 0) {
            result.setToolUsedQty(BigDecimal.ZERO.setScale(CALCULATION_SCALE, RoundingMode.HALF_UP));
            result.setRemainingToolQty(availableToolQty);
            return result;
        }
        BigDecimal toolUsedQty = this.calculateToolUsedQty(
                normalizedProductionQty.subtract(this.nonNegative(releasedDemandQty)), curlRollLength);
        if (normalizedProductionQty.compareTo(this.nonNegative(releasedDemandQty)) < 0) {
            toolUsedQty = this.nonNegative(releasedDemandQty).subtract(normalizedProductionQty)
                    .divide(this.nonNegative(curlRollLength), CALCULATION_SCALE, RoundingMode.HALF_UP)
                    .negate();
        }
        BigDecimal remainingToolQty = this.nonNegative(availableToolQty).subtract(toolUsedQty).max(BigDecimal.ZERO);
        if (totalToolQty != null) {
            remainingToolQty = remainingToolQty.min(this.nonNegative(totalToolQty));
        }
        result.setToolUsedQty(toolUsedQty.setScale(CALCULATION_SCALE, RoundingMode.HALF_UP));
        result.setRemainingToolQty(remainingToolQty.setScale(CALCULATION_SCALE, RoundingMode.HALF_UP));
        return result;
    }

    /**
     * 按生产前已有工装余额限制本任务计划量，并按兼容参数结算成型消耗释放。
     *
     * <p>本方法与人工滚动使用的“先释放再计算增量”口径相互独立。自动排程调用时
     * {@code releasedDemandQty} 传 0，班前成型释放已经写入 {@code availableToolQty}；兼容调用方
     * 仍可传入释放量，但不会改变班前预释放的流程语义。</p>
     *
     * @param requestedProductionQty 本任务请求计划量
     * @param releasedDemandQty 本任务结算时释放的当班成型消耗量
     * @param availableToolQty 生产前可用工装数量；为空表示未启用工装约束
     * @param totalToolQty 总工装数量上限
     * @param curlRollLength 有效卷曲长度
     * @return 允许计划量、工装溢出量、净占用量和任务后余额
     */
    public ScheduleToolLedgerResult settleProductionBeforeReleaseToolLedger(BigDecimal requestedProductionQty,
                                                                            BigDecimal releasedDemandQty,
                                                                            BigDecimal availableToolQty,
                                                                            BigDecimal totalToolQty,
                                                                            BigDecimal curlRollLength) {
        BigDecimal normalizedRequestedQty = this.nonNegative(requestedProductionQty);
        if (availableToolQty == null || this.nonNegative(curlRollLength).compareTo(BigDecimal.ZERO) <= 0) {
            return this.settleCommittedToolLedger(normalizedRequestedQty, releasedDemandQty, availableToolQty,
                    totalToolQty, curlRollLength);
        }
        BigDecimal allowedPlanQty = this.limitPlanQtyByTool(
                normalizedRequestedQty, this.nonNegative(availableToolQty), curlRollLength);
        ScheduleToolLedgerResult result = this.settleCommittedToolLedger(
                allowedPlanQty, releasedDemandQty, availableToolQty, totalToolQty, curlRollLength);
        result.setOverflowPlanQty(normalizedRequestedQty.subtract(allowedPlanQty).max(BigDecimal.ZERO));
        return result;
    }

    /**
     * 判断两个非空编码是否发生变化。
     *
     * @param previousCode 前置编码
     * @param currentCode 当前编码
     * @return 两个编码均有效且不相同时返回true
     */
    private boolean isConfirmedChange(String previousCode, String currentCode) {
        return !this.isBlank(previousCode) && !this.isBlank(currentCode)
                && !Objects.equals(previousCode, currentCode);
    }

    /**
     * 判断字符串是否为空。
     *
     * @param value 待判断字符串
     * @return 为空或全空白时返回true
     */
    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 将空值或负值归零。
     *
     * @param value 原始数值
     * @return 非负数值
     */
    private BigDecimal nonNegative(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value.max(BigDecimal.ZERO);
    }
}
