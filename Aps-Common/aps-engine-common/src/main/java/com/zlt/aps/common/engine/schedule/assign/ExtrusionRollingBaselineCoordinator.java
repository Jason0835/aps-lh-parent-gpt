package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger;
import com.zlt.aps.common.engine.schedule.engine.*;
import com.zlt.aps.common.engine.schedule.retained.RetainedFactSeeder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧滚动 K 班重算基线协调器。
 *
 * <p>统一承载重算任务排序、冻结班轻量关账、K 班接班库存/成型余量台账校准以及可用工装重算，
 * 通过参数化排序键与工装扣减策略保留 TM/TC 各自的既有口径。</p>
 */
public final class ExtrusionRollingBaselineCoordinator {

    /**
     * 对重算任务列表进行排序，保留事实任务优先。
     *
     * @param taskList      待排序任务列表
     * @param byProcessCode true 按工序编码排序（TM），false 按计划量计算顺序排序（TC）
     * @param <T>           任务类型
     */
    public <T extends ScheduleTaskDraftModel> void sortRecalculationTasks(List<T> taskList, boolean byProcessCode) {
        Comparator<T> comparator = Comparator.<T>comparingInt(task ->
                task != null && task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT ? 0 : 1);
        if (byProcessCode) {
            comparator = comparator.thenComparing(ScheduleTaskDraftModel::getProcessCode,
                    Comparator.nullsLast(Comparator.naturalOrder()));
        } else {
            comparator = comparator.thenComparing(ScheduleTaskDraftModel::getPlanCalcOrderIndex,
                    Comparator.nullsLast(Comparator.naturalOrder()));
        }
        taskList.sort(comparator
                .thenComparing(ScheduleTaskDraftModel::getBaseSortIndex,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleTaskDraftModel::getBusinessKey,
                        Comparator.nullsLast(Comparator.naturalOrder())));
    }

    /**
     * 滚动重算冻结班轻量关账：供给取已结束班次 MES 完成量，消耗取成型计划，
     * 仅驱动收尾确认与间隔停机判定，不扣减成型余量额度台账。
     *
     * @param context          排程上下文
     * @param shiftOrder       当前冻结班次
     * @param frozenShiftTasks 当前冻结班次任务
     * @param runtimeStockMap  当前运行态库存映射
     * @param <T>              任务类型
     */
    public <T extends ScheduleTaskDraftModel> void replayFrozenShift(ScheduleContextModel<T, ?, ?, ?, ?> context,
                                                                     int shiftOrder,
                                                                     List<T> frozenShiftTasks,
                                                                     Map<String, BigDecimal> runtimeStockMap,
                                                                     RetainedFactSeeder.SeedResult<T> seedResult) {
        Map<String, BigDecimal> finishQtyMap = seedResult == null
                ? Collections.emptyMap()
                : seedResult.getFrozenFinishQtyByShift().getOrDefault(shiftOrder, Collections.emptyMap());
        Map<String, BigDecimal> demandQtyMap = this.resolveFrozenShiftDemandMap(
                context, shiftOrder, frozenShiftTasks);
        Set<String> productCodes = new LinkedHashSet<>(demandQtyMap.keySet());
        productCodes.addAll(finishQtyMap.keySet());
        for (String productCode : productCodes) {
            BigDecimal opening = runtimeStockMap.getOrDefault(productCode, BigDecimal.ZERO);
            BigDecimal supply = this.nvl(finishQtyMap.get(productCode));
            BigDecimal demand = this.nvl(demandQtyMap.get(productCode));
            BigDecimal rawBalance = opening.add(supply).subtract(demand);
            BigDecimal shortageQty = rawBalance.min(BigDecimal.ZERO).abs();
            BigDecimal closingStock = rawBalance.max(BigDecimal.ZERO);
            runtimeStockMap.put(productCode, closingStock);
            context.getProductShiftShortageMap().put(productCode + "|" + shiftOrder, shortageQty);
        }
        context.setRemainingStockMap(new HashMap<>(runtimeStockMap));
        SchedulePostTailCloseOutEvaluator.confirmAfterInventoryClose(context.getTaskDraftList(),
                context.getProductShiftShortageMap(), runtimeStockMap,
                context.getPostTailCloseOutStateMap(), shiftOrder);
    }

    /**
     * 滚动重算进入起始班 K 前一次性校准接班基线：
     * 覆写 K 班实测接班净库存、扣减冻结保留事实已排米数至成型余量台账并重算 K 班可用工装。
     *
     * @param context            排程上下文
     * @param startShiftOrder    起始重算班次 K
     * @param availableToolQty   当前可用工装数量
     * @param runtimeStockMap    当前运行态库存映射
     * @param seedResult         冻结与保底保留事实种子结果
     * @param totalToolParamCode 工装总数参数编码
     * @param vehicleRateParam   整车率参数编码
     * @param defaultCurlParam   默认卷曲长度参数编码
     * @param calcScale          计算精度
     * @param deductFloorTasks   重算可用工装时是否扣减 K 班保底任务占用（TM=true，TC=false）
     * @param <T>                任务类型
     * @return 校准后的 K 班可用工装数量；未启用工装约束时返回 {@code null}
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal applyRecalcBaseline(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            int startShiftOrder,
            BigDecimal availableToolQty,
            Map<String, BigDecimal> runtimeStockMap,
            RetainedFactSeeder.SeedResult<T> seedResult,
            String totalToolParamCode,
            String vehicleRateParam,
            String defaultCurlParam,
            int calcScale,
            boolean deductFloorTasks) {
        ScheduleRecalcScope scope = context.getRecalcScope();
        Map<String, BigDecimal> openingOverride = scope.getOpeningStockOverride();
        runtimeStockMap.clear();
        if (openingOverride != null && !openingOverride.isEmpty()) {
            openingOverride.forEach((code, qty) -> runtimeStockMap.put(code, this.nvl(qty).max(BigDecimal.ZERO)));
        }
        int measuredStockCount = runtimeStockMap.size();
        if (context.getTaskDraftList() != null) {
            for (T task : context.getTaskDraftList()) {
                if (task != null && StrUtil.isNotBlank(task.getProcessCode())) {
                    runtimeStockMap.putIfAbsent(task.getProcessCode(), BigDecimal.ZERO);
                }
            }
        }
        context.setRemainingStockMap(new HashMap<>(runtimeStockMap));

        Map<String, BigDecimal> retainedPlanQtyByProcess = this.collectRetainedPlanQtyByProcess(seedResult);
        int deductedLedgerCount = this.deductRetainedPlanFromTailLedgers(context, retainedPlanQtyByProcess);

        BigDecimal calibratedToolQty = scope.getOpeningToolQtyOverride() != null
                ? scope.getOpeningToolQtyOverride().max(BigDecimal.ZERO)
                : this.recalculateRollingAvailableToolQty(context, runtimeStockMap, availableToolQty, seedResult,
                totalToolParamCode, vehicleRateParam, defaultCurlParam, calcScale, deductFloorTasks);
        context.appendProcessLog("滚动重算进入第{0}班基线校准：实测接班库存规格数={1}，校准后可用工装={2}，冻结班扣减成型余量台账桶数={3}。",
                startShiftOrder, measuredStockCount, this.displayToolQuantity(calibratedToolQty),
                deductedLedgerCount);
        return calibratedToolQty;
    }

    /**
     * 按首排相同公式重算 K 班可用工装。
     * 当工装总数参数未配置或非正数（未启用工装约束）时返回 {@code null}，与首排初始化口径一致。
     *
     * @param context            排程上下文
     * @param openingStockMap    接班实测净库存映射
     * @param fallbackToolQty    参数缺失时的兜底工装数（当前未启用工装约束时返回 {@code null}）
     * @param seedResult         冻结与保底保留事实种子结果
     * @param totalToolParamCode 工装总数参数编码
     * @param vehicleRateParam   整车率参数编码
     * @param defaultCurlParam   默认卷曲长度参数编码
     * @param calcScale          计算精度
     * @param deductFloorTasks   是否扣减 K 班保底任务占用工装
     * @param <T>                任务类型
     * @return 重算后的可用工装数量；未启用工装约束时返回 {@code null}
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal recalculateRollingAvailableToolQty(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            Map<String, BigDecimal> openingStockMap,
            BigDecimal fallbackToolQty,
            RetainedFactSeeder.SeedResult<T> seedResult,
            String totalToolParamCode,
            String vehicleRateParam,
            String defaultCurlParam,
            int calcScale,
            boolean deductFloorTasks) {
        BigDecimal totalToolQty = this.parseDecimalParam(context, totalToolParamCode, null);
        if (totalToolQty == null || totalToolQty.signum() <= 0) {
            return null;
        }
        BigDecimal vehicleRate = this.parseDecimalParam(context, vehicleRateParam, BigDecimal.ONE);
        BigDecimal defaultCurlLength = this.parseDecimalParam(context, defaultCurlParam, BigDecimal.ZERO);
        Map<String, BigDecimal> curlLengthMap = context.getCurlLengthMap() == null
                ? Collections.emptyMap() : context.getCurlLengthMap();
        BigDecimal occupiedToolQty = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal> entry : openingStockMap.entrySet()) {
            BigDecimal stockQty = this.nvl(entry.getValue());
            if (stockQty.signum() <= 0) {
                continue;
            }
            BigDecimal curlLength = this.resolveEffectiveCurlLength(curlLengthMap, entry.getKey(), defaultCurlLength);
            if (curlLength != null && curlLength.signum() > 0) {
                occupiedToolQty = occupiedToolQty.add(stockQty.divide(curlLength, calcScale, RoundingMode.HALF_UP));
            }
        }
        if (deductFloorTasks && seedResult != null
                && CollUtil.isNotEmpty(seedResult.getFloorTasks())) {
            for (T floorTask : seedResult.getFloorTasks()) {
                if (floorTask == null || StrUtil.isBlank(floorTask.getProcessCode())) {
                    continue;
                }
                BigDecimal floorQty = this.nvl(floorTask.getPlanQty());
                if (floorQty.signum() <= 0) {
                    continue;
                }
                BigDecimal curlLength = this.resolveEffectiveCurlLength(
                        curlLengthMap, floorTask.getProcessCode(), defaultCurlLength);
                if (curlLength != null && curlLength.signum() > 0) {
                    occupiedToolQty = occupiedToolQty.add(floorQty.divide(curlLength, calcScale, RoundingMode.HALF_UP));
                }
            }
        }
        return totalToolQty.multiply(vehicleRate).subtract(occupiedToolQty).max(BigDecimal.ZERO);
    }

    /**
     * 汇总冻结班及 K 班保底保留事实的已排米数。
     *
     * @param context 排程上下文
     * @param <T>     任务类型
     * @return 按规格编码聚合的保留已排米数
     */
    private <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> collectRetainedPlanQtyByProcess(
            RetainedFactSeeder.SeedResult<T> seedResult) {
        Map<String, BigDecimal> retainedPlanQtyByProcess = new LinkedHashMap<>();
        if (seedResult == null) {
            return retainedPlanQtyByProcess;
        }
        Map<String, BigDecimal> frozenPlanQtyMap = seedResult.getFrozenPlanQtyByProcess();
        if (frozenPlanQtyMap != null) {
            frozenPlanQtyMap.forEach((code, qty) -> {
                if (StrUtil.isNotBlank(code) && qty != null && qty.signum() > 0) {
                    retainedPlanQtyByProcess.merge(code, qty, BigDecimal::add);
                }
            });
        }
        List<T> floorTasks = seedResult.getFloorTasks();
        if (floorTasks != null) {
            for (T floorTask : floorTasks) {
                if (floorTask != null && StrUtil.isNotBlank(floorTask.getProcessCode())
                        && floorTask.getPlanQty() != null && floorTask.getPlanQty().signum() > 0) {
                    retainedPlanQtyByProcess.merge(floorTask.getProcessCode(), floorTask.getPlanQty(), BigDecimal::add);
                }
            }
        }
        return retainedPlanQtyByProcess;
    }

    /**
     * 单点扣减保留事实已排米数至成型总余量额度台账。
     *
     * @param context                  排程上下文
     * @param retainedPlanQtyByProcess 按规格聚合的保留已排米数
     * @return 发生扣减的台账桶数
     */
    private int deductRetainedPlanFromTailLedgers(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                  Map<String, BigDecimal> retainedPlanQtyByProcess) {
        if (retainedPlanQtyByProcess.isEmpty() || context.getTailQuotaLedgerMap() == null) {
            return 0;
        }
        Map<String, List<ScheduleTailQuotaLedger>> ledgersByProduct = new LinkedHashMap<>();
        for (ScheduleTailQuotaLedger ledger : context.getTailQuotaLedgerMap().values()) {
            if (ledger == null || StrUtil.isBlank(ledger.getBucketKey())) {
                continue;
            }
            String[] parts = ledger.getBucketKey().split("\\|");
            if (parts.length >= 3 && StrUtil.isNotBlank(parts[2])) {
                ledgersByProduct.computeIfAbsent(parts[2], key -> new ArrayList<>()).add(ledger);
            }
        }
        int deductedLedgerCount = 0;
        for (Map.Entry<String, List<ScheduleTailQuotaLedger>> entry : ledgersByProduct.entrySet()) {
            String productCode = entry.getKey();
            BigDecimal remaining = retainedPlanQtyByProcess.get(productCode);
            if (remaining == null || remaining.signum() <= 0) {
                continue;
            }
            List<ScheduleTailQuotaLedger> ledgers = entry.getValue();
            String assignKey = "RETAINED_FROZEN_TOTAL|" + productCode;
            for (int bucketIndex = 0; bucketIndex < ledgers.size() && remaining.signum() > 0; bucketIndex++) {
                ScheduleTailQuotaLedger ledger = ledgers.get(bucketIndex);
                BigDecimal deduct = bucketIndex == ledgers.size() - 1
                        ? remaining
                        : remaining.min(this.nvl(ledger.availableFor(assignKey)).max(BigDecimal.ZERO));
                if (deduct.signum() > 0) {
                    ledger.assign(assignKey, deduct);
                    remaining = remaining.subtract(deduct);
                    deductedLedgerCount++;
                }
            }
        }
        return deductedLedgerCount;
    }

    /**
     * 解析冻结班次各规格消耗需求量映射。
     *
     * @param context          排程上下文
     * @param shiftOrder       冻结班次序号
     * @param frozenShiftTasks 冻结班次任务草稿列表
     * @param <T>              任务类型
     * @return 按规格编码聚合的需求量映射
     */
    private <T extends ScheduleTaskDraftModel> Map<String, BigDecimal> resolveFrozenShiftDemandMap(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            int shiftOrder,
            List<T> frozenShiftTasks) {
        if (context.isTwoPhaseEnabled()) {
            return context.getTwoPhaseConsumptionMap().getOrDefault(shiftOrder, Collections.emptyMap());
        }
        if (CollUtil.isEmpty(frozenShiftTasks)) {
            return Collections.emptyMap();
        }
        return frozenShiftTasks.stream()
                .filter(Objects::nonNull)
                .filter(task -> StrUtil.isNotBlank(task.getProcessCode()))
                .collect(Collectors.groupingBy(ScheduleTaskDraftModel::getProcessCode, LinkedHashMap::new,
                        Collectors.reducing(BigDecimal.ZERO,
                                task -> this.nvl(task.getCurrentShiftDemandQty()), BigDecimal::max)));
    }

    /**
     * 解析有效卷曲长度。
     *
     * @param curlLengthMap     卷曲长度映射
     * @param productCode       产品编码
     * @param defaultCurlLength 默认卷曲长度
     * @return 有效卷曲长度
     */
    private BigDecimal resolveEffectiveCurlLength(Map<String, BigDecimal> curlLengthMap,
                                                  String productCode,
                                                  BigDecimal defaultCurlLength) {
        BigDecimal curlLength = curlLengthMap.get(productCode);
        if (curlLength == null || curlLength.signum() <= 0) {
            return defaultCurlLength;
        }
        return curlLength;
    }

    /**
     * 解析十进制参数，缺失或格式非法时返回默认值。
     *
     * @param context      排程上下文
     * @param paramCode    参数编码
     * @param defaultValue 默认值
     * @return 数值参数
     */
    private BigDecimal parseDecimalParam(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                         String paramCode,
                                         BigDecimal defaultValue) {
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        String value = paramValue == null ? null : paramValue.getEffectiveValue();
        if (StrUtil.isBlank(value)) {
            return defaultValue;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException exception) {
            return defaultValue;
        }
    }

    /**
     * 空值转零。
     *
     * @param value 原始数值
     * @return 非空数值
     */
    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 格式化校准后可用工装日志展示值，未启用工装约束时返回“未计算”。
     *
     * @param quantity 工装数量
     * @return 展示文本
     */
    private String displayToolQuantity(BigDecimal quantity) {
        return quantity == null ? "未计算" : quantity.stripTrailingZeros().toPlainString();
    }
}
