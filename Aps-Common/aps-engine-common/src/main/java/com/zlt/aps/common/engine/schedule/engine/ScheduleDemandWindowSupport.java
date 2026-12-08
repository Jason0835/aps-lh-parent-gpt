package com.zlt.aps.common.engine.schedule.engine;

import com.zlt.aps.common.core.utils.BigDecimalUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * 压出排程优先分配窗口与库存覆盖窗口的纯计算支撑工具。
 *
 * <p>收敛 TM/TC 共用的成型余量封顶窗口构建、开班窗口收紧、未来停产前移需求累加以及
 * 覆盖豁免/有效覆盖判定等无状态计算逻辑，不依赖数据库或具体业务模块常量。</p>
 */
public final class ScheduleDemandWindowSupport {

    /**
     * 外推段按逐班明细展开的班数阈值；超过该阈值保持紧凑外推段表示，避免创建大量偏移条目。
     */
    private static final int MAX_EXPANDED_EXTRAPOLATED_SHIFTS = 64;

    private ScheduleDemandWindowSupport() {
    }

    /**
     * 计算当班成型量扣除后的后续可用成型余量上限。
     *
     * @param cxRemainQty       成型总余量；为空表示不限制余量
     * @param currentFormingQty 当班自身成型量
     * @return 后续可用成型余量上限；不限制余量时返回 {@code null}
     */
    public static BigDecimal resolveFollowFormingQtyLimit(BigDecimal cxRemainQty, BigDecimal currentFormingQty) {
        if (cxRemainQty == null) {
            return null;
        }
        return cxRemainQty.subtract(nonNegative(currentFormingQty)).max(BigDecimal.ZERO);
    }

    /**
     * 按给定总班数与后续成型余量上限构建封顶需求窗口（偏移 0 表示当班）。
     *
     * @param currentDemandQty                  当班需求量（米）
     * @param unitLength                        单条产品长度（米）
     * @param followLimitFormingQty             当班之后的成型余量上限（条）；为空表示不封顶
     * @param totalShiftCount                   窗口总班数（含当班，至少为 1）
     * @param followStartIndex                  后续班次在成型计划数组中的起始下标
     * @param maxExplicitShiftOrder             成型计划显式班数上限（如 8）
     * @param followFormingQtyByClassIndex      按成型班下标读取单班成型需求条数的函数
     * @param extrapolatedAvgFormingQtySupplier 超出显式班次时的单班外推成型均值提供器（仅存在外推段时求值）
     * @param paramCode                         参数编码
     * @param paramSource                       参数来源
     * @param fallbackReason                    参数回退原因
     * @return 封顶后的需求窗口模型
     */
    public static ScheduleStockCoverageWindowModel buildCappedDemandWindow(
            BigDecimal currentDemandQty,
            BigDecimal unitLength,
            BigDecimal followLimitFormingQty,
            BigDecimal totalShiftCount,
            int followStartIndex,
            int maxExplicitShiftOrder,
            IntFunction<BigDecimal> followFormingQtyByClassIndex,
            Supplier<BigDecimal> extrapolatedAvgFormingQtySupplier,
            String paramCode,
            String paramSource,
            String fallbackReason) {
        BigDecimal effectiveShiftCount = totalShiftCount == null || totalShiftCount.compareTo(BigDecimal.ONE) < 0
                ? BigDecimal.ONE : totalShiftCount;
        BigDecimal safeUnitLength = nonNegative(unitLength);
        Map<Integer, BigDecimal> demandQtyByOffset = new LinkedHashMap<>();
        BigDecimal safeCurrentDemand = nonNegative(currentDemandQty);
        demandQtyByOffset.put(0, safeCurrentDemand);
        ScheduleStockCoverageWindowModel window = new ScheduleStockCoverageWindowModel();
        window.setParamCode(paramCode);
        window.setParamSource(paramSource);
        window.setFallbackReason(fallbackReason);
        window.setShiftCount(effectiveShiftCount);
        BigDecimal followTotal = effectiveShiftCount.subtract(BigDecimal.ONE).max(BigDecimal.ZERO);
        if (followTotal.signum() <= 0) {
            window.setDemandQtyByOffset(demandQtyByOffset);
            window.setTotalDemandQty(safeCurrentDemand);
            return window;
        }
        int totalSlotCount = effectiveShiftCount.setScale(0, RoundingMode.CEILING).intValue();
        int fullFollowShifts = followTotal.setScale(0, RoundingMode.DOWN).intValue();
        BigDecimal tailFraction = followTotal.subtract(BigDecimal.valueOf(fullFollowShifts));
        int explicitEndOffset = Math.min(totalSlotCount,
                Math.max(1, 1 + Math.max(0, maxExplicitShiftOrder - followStartIndex)));
        BigDecimal remainingFollowLimit = followLimitFormingQty;
        for (int offset = 1; offset < explicitEndOffset; offset++) {
            int classIndex = followStartIndex + offset - 1;
            BigDecimal rawFormingQty = BigDecimalUtils.valueOf(followFormingQtyByClassIndex.apply(classIndex));
            if (offset > fullFollowShifts && tailFraction.signum() > 0) {
                rawFormingQty = rawFormingQty.multiply(tailFraction);
            }
            BigDecimal appliedFormingQty;
            if (remainingFollowLimit == null) {
                appliedFormingQty = rawFormingQty;
            } else {
                appliedFormingQty = rawFormingQty.min(remainingFollowLimit).max(BigDecimal.ZERO);
                remainingFollowLimit = remainingFollowLimit.subtract(appliedFormingQty).max(BigDecimal.ZERO);
            }
            demandQtyByOffset.put(offset, appliedFormingQty.multiply(safeUnitLength));
        }
        BigDecimal extrapolatedCount = followTotal.subtract(BigDecimal.valueOf(explicitEndOffset - 1L)).max(BigDecimal.ZERO);
        if (extrapolatedCount.signum() > 0) {
            populateExtrapolatedSegment(window, demandQtyByOffset, explicitEndOffset, extrapolatedCount,
                    safeUnitLength, remainingFollowLimit, extrapolatedAvgFormingQtySupplier);
        }
        window.setDemandQtyByOffset(demandQtyByOffset);
        window.setTotalDemandQty(calculateWindowTotalDemand(window));
        return window;
    }

    /**
     * 将来源任务计算得到的优先分配窗口与覆盖窗口写入草稿；特殊来源仅写入内部封顶覆盖窗口。
     *
     * @param task                   来源任务草稿
     * @param basePriorityShiftCount 优先分配有效班数
     * @param basePriorityWindow     优先分配窗口
     * @param coverageWindow         库存覆盖窗口
     * @param specialSpecSource      是否为新规格或实验规格来源
     */
    public static void applySourceDemandWindows(ScheduleTaskDraftModel task,
                                                BigDecimal basePriorityShiftCount,
                                                ScheduleStockCoverageWindowModel basePriorityWindow,
                                                ScheduleStockCoverageWindowModel coverageWindow,
                                                boolean specialSpecSource) {
        if (task == null) {
            return;
        }
        task.setBasePriorityShiftCount(basePriorityShiftCount);
        task.setBasePriorityWindow(basePriorityWindow);
        task.setBasePriorityDemandQty(basePriorityWindow == null ? null : basePriorityWindow.getTotalDemandQty());
        if (specialSpecSource) {
            task.setStockCoverageWindow(null);
            task.setStockCoverageDemandQty(null);
            task.setInternalStockCoverageWindow(coverageWindow);
        } else {
            task.setStockCoverageWindow(coverageWindow);
            task.setStockCoverageDemandQty(coverageWindow == null ? null : coverageWindow.getTotalDemandQty());
            task.setInternalStockCoverageWindow(null);
        }
        task.setStockCoverageStockGapQty(null);
        task.setStockCoverageCovered(null);
    }

    /**
     * 将未来停产前移至目标班的增量需求同步累加到优先分配窗口、覆盖窗口与供应窗口的当班偏移上。
     *
     * @param targetTask   承接前移需求的目标任务
     * @param allocatedQty 前移分配的需求量（米）
     */
    public static void appendFutureShutdownDemandToWindows(ScheduleTaskDraftModel targetTask, BigDecimal allocatedQty) {
        if (targetTask == null || allocatedQty == null || allocatedQty.signum() <= 0) {
            return;
        }
        ScheduleStockCoverageWindowModel basePriorityWindow = addOffsetZeroDemand(
                targetTask.getBasePriorityWindow(), allocatedQty);
        if (basePriorityWindow != null) {
            targetTask.setBasePriorityWindow(basePriorityWindow);
            targetTask.setBasePriorityDemandQty(basePriorityWindow.getTotalDemandQty());
        } else if (targetTask.getBasePriorityDemandQty() != null) {
            targetTask.setBasePriorityDemandQty(targetTask.getBasePriorityDemandQty().add(allocatedQty));
        }
        ScheduleStockCoverageWindowModel coverageWindow = addOffsetZeroDemand(
                targetTask.getStockCoverageWindow(), allocatedQty);
        if (coverageWindow != null) {
            targetTask.setStockCoverageWindow(coverageWindow);
            targetTask.setStockCoverageDemandQty(coverageWindow.getTotalDemandQty());
        } else if (targetTask.getStockCoverageDemandQty() != null) {
            targetTask.setStockCoverageDemandQty(targetTask.getStockCoverageDemandQty().add(allocatedQty));
        }
        ScheduleStockCoverageWindowModel internalCoverage = addOffsetZeroDemand(
                targetTask.getInternalStockCoverageWindow(), allocatedQty);
        if (internalCoverage != null) {
            targetTask.setInternalStockCoverageWindow(internalCoverage);
        }
        if (targetTask.getFormingGuardWindowQtyMap() != null && targetTask.getFormingLogicalShiftOrder() != null) {
            Map<Integer, BigDecimal> updatedMap = new LinkedHashMap<>(targetTask.getFormingGuardWindowQtyMap());
            updatedMap.merge(targetTask.getFormingLogicalShiftOrder(), allocatedQty, BigDecimal::add);
            targetTask.setFormingGuardWindowQtyMap(updatedMap);
        }
    }

    /**
     * 在开班保护场景下，将任务的优先分配窗口与覆盖窗口同步收紧至不超过两班（当班 + 开班保证班）。
     *
     * @param task                  待收紧窗口的任务
     * @param currentDemandQty      当前班需求量（含已前移需求）
     * @param startupGuardDemandQty 收紧后的下一班保证需求量
     */
    public static void tightenTaskWindowsForStartupShift(ScheduleTaskDraftModel task,
                                                         BigDecimal currentDemandQty,
                                                         BigDecimal startupGuardDemandQty) {
        tightenTaskWindowsForStartupShift(task, currentDemandQty, startupGuardDemandQty, null);
    }

    /**
     * 在开班保护场景下，将任务的优先分配窗口与覆盖窗口同步收紧至不超过两班（当班 + 开班保证班）；
     * 当窗口原班数处于 {@code (1, 2)} 时，按“先将下一班原始需求乘以小数比例、再受后续余量封顶”折算，
     * 避免对已封顶值二次折算导致与 {@code guardDemandQty} 口径偏差。
     *
     * @param task                         待收紧窗口的任务
     * @param currentDemandQty             当前班需求量（含已前移需求）
     * @param rawStartupNextShiftDemandQty 下一班未封顶原始需求量（米）
     * @param followLimitDemandQty         后续成型余量换算后的最大需求量（米），为空表示不封顶
     */
    public static void tightenTaskWindowsForStartupShift(ScheduleTaskDraftModel task,
                                                         BigDecimal currentDemandQty,
                                                         BigDecimal rawStartupNextShiftDemandQty,
                                                         BigDecimal followLimitDemandQty) {
        if (task == null) {
            return;
        }
        BigDecimal safeCurrentDemand = BigDecimalUtils.valueOf(currentDemandQty);
        BigDecimal safeRawNextDemand = nonNegative(rawStartupNextShiftDemandQty);
        BigDecimal safeFullStartupGuard = followLimitDemandQty == null
                ? safeRawNextDemand : safeRawNextDemand.min(nonNegative(followLimitDemandQty));
        ScheduleStockCoverageWindowModel tightenedPriorityWindow = tightenWindowForStartupShift(
                task.getBasePriorityWindow(), safeCurrentDemand, safeRawNextDemand, followLimitDemandQty);
        if (tightenedPriorityWindow != null) {
            task.setBasePriorityWindow(tightenedPriorityWindow);
            task.setBasePriorityShiftCount(tightenedPriorityWindow.getShiftCount());
            task.setBasePriorityDemandQty(tightenedPriorityWindow.getTotalDemandQty());
        } else if (task.getBasePriorityShiftCount() != null
                && task.getBasePriorityShiftCount().compareTo(BigDecimal.valueOf(2)) > 0) {
            task.setBasePriorityShiftCount(BigDecimal.valueOf(2));
            task.setBasePriorityDemandQty(safeCurrentDemand.add(safeFullStartupGuard));
        }
        ScheduleStockCoverageWindowModel tightenedCoverageWindow = tightenWindowForStartupShift(
                task.getStockCoverageWindow(), safeCurrentDemand, safeRawNextDemand, followLimitDemandQty);
        if (tightenedCoverageWindow != null) {
            task.setStockCoverageWindow(tightenedCoverageWindow);
            task.setStockCoverageDemandQty(tightenedCoverageWindow.getTotalDemandQty());
        }
        ScheduleStockCoverageWindowModel tightenedInternalCoverage = tightenWindowForStartupShift(
                task.getInternalStockCoverageWindow(), safeCurrentDemand, safeRawNextDemand, followLimitDemandQty);
        if (tightenedInternalCoverage != null) {
            task.setInternalStockCoverageWindow(tightenedInternalCoverage);
        }
    }

    /**
     * 将单个需求窗口收紧为开班保护窗口（原班数不大于 1 保留 1 班，否则收紧为当班 + 保证班共 2 班）。
     *
     * @param window                原窗口
     * @param currentDemandQty      当班需求量
     * @param startupGuardDemandQty 下一班保证需求量
     * @return 收紧后的新窗口副本；入参为空返回 {@code null}
     */
    public static ScheduleStockCoverageWindowModel tightenWindowForStartupShift(
            ScheduleStockCoverageWindowModel window,
            BigDecimal currentDemandQty,
            BigDecimal startupGuardDemandQty) {
        return tightenWindowForStartupShift(window, currentDemandQty, startupGuardDemandQty, null);
    }

    /**
     * 将单个需求窗口收紧为开班保护窗口（原班数不大于 1 保留 1 班，处于 {@code (1, 2)} 按原始需求先折算再封顶，
     * 不小于 2 收紧为 2 班）。
     *
     * @param window                       原窗口
     * @param currentDemandQty             当班需求量
     * @param rawStartupNextShiftDemandQty 下一班未封顶原始需求量（米）
     * @param followLimitDemandQty         后续成型余量换算后的最大需求量（米），为空表示不封顶
     * @return 收紧后的新窗口副本；入参为空返回 {@code null}
     */
    public static ScheduleStockCoverageWindowModel tightenWindowForStartupShift(
            ScheduleStockCoverageWindowModel window,
            BigDecimal currentDemandQty,
            BigDecimal rawStartupNextShiftDemandQty,
            BigDecimal followLimitDemandQty) {
        if (window == null) {
            return null;
        }
        ScheduleStockCoverageWindowModel copy = window.copy();
        BigDecimal origShiftCount = copy.getShiftCount() == null ? BigDecimal.ONE : copy.getShiftCount();
        Map<Integer, BigDecimal> offsetMap = new LinkedHashMap<>();
        BigDecimal safeCurrent = nonNegative(currentDemandQty);
        offsetMap.put(0, safeCurrent);
        copy.setExtrapolatedStartOffset(null);
        copy.setExtrapolatedShiftCount(null);
        copy.setExtrapolatedDemandQtyPerShift(null);
        if (origShiftCount.compareTo(BigDecimal.ONE) <= 0) {
            copy.setShiftCount(BigDecimal.ONE);
            copy.setDemandQtyByOffset(offsetMap);
            copy.setTotalDemandQty(safeCurrent);
            return copy;
        }
        BigDecimal safeRawNext = nonNegative(rawStartupNextShiftDemandQty);
        BigDecimal safeFollowLimit = followLimitDemandQty == null ? null : nonNegative(followLimitDemandQty);
        BigDecimal two = BigDecimal.valueOf(2);
        if (origShiftCount.compareTo(two) < 0) {
            BigDecimal fractionalRawGuard = safeRawNext.multiply(origShiftCount.subtract(BigDecimal.ONE));
            BigDecimal fractionalStartupGuard = safeFollowLimit == null
                    ? fractionalRawGuard : fractionalRawGuard.min(safeFollowLimit);
            BigDecimal existingNextDemand = copy.getDemandQtyByOffset() == null
                    ? null : copy.getDemandQtyByOffset().get(1);
            BigDecimal boundedNextDemand = existingNextDemand == null
                    ? fractionalStartupGuard
                    : nonNegative(existingNextDemand).min(fractionalStartupGuard);
            offsetMap.put(1, boundedNextDemand);
            copy.setShiftCount(origShiftCount);
            copy.setDemandQtyByOffset(offsetMap);
            copy.setTotalDemandQty(safeCurrent.add(boundedNextDemand));
            return copy;
        }
        BigDecimal safeFullGuard = safeFollowLimit == null ? safeRawNext : safeRawNext.min(safeFollowLimit);
        offsetMap.put(1, safeFullGuard);
        copy.setShiftCount(two);
        copy.setDemandQtyByOffset(offsetMap);
        copy.setTotalDemandQty(safeCurrent.add(safeFullGuard));
        return copy;
    }

    /**
     * 解析来源级覆盖窗口（优先对外覆盖窗口，特殊来源在混排组中回退内部封顶覆盖窗口）。
     *
     * @param source 来源任务
     * @return 来源覆盖窗口；不存在时返回 {@code null}
     */
    public static ScheduleStockCoverageWindowModel resolveSourceCoverageWindow(ScheduleTaskDraftModel source) {
        if (source == null) {
            return null;
        }
        return source.getStockCoverageWindow() != null
                ? source.getStockCoverageWindow() : source.getInternalStockCoverageWindow();
    }

    /**
     * 解析阶段 1 优先分配的非负需求量；未显式设置优先分配需求时回退为当班 + 下班非负需求之和。
     *
     * @param task 待排任务
     * @return 非负优先分配需求量（米）
     */
    public static BigDecimal resolveBasePriorityDemandQty(ScheduleTaskDraftModel task) {
        if (task == null) {
            return BigDecimal.ZERO;
        }
        if (task.getBasePriorityDemandQty() != null) {
            return nonNegative(task.getBasePriorityDemandQty());
        }
        return nonNegative(task.getCurrentShiftDemandQty()).add(nonNegative(task.getNextShiftDemandQty()));
    }

    /**
     * 判断来源任务是否属于新规格或实验规格来源。
     *
     * @param task 来源任务
     * @return 命中新规格或实验规格返回 {@code true}
     */
    public static boolean isSpecialSpecSourceTask(ScheduleTaskDraftModel task) {
        if (task == null) {
            return false;
        }
        boolean newSpecHit = task.getCommonNewSpecInfo() != null && task.getCommonNewSpecInfo().isNewSpecHit();
        boolean experimentHit = task.getCommonExperimentSpecInfo() != null
                && task.getCommonExperimentSpecInfo().isExperimentSpecHit();
        return newSpecHit || experimentHit;
    }

    /**
     * 判断任务是否因新规格/实验来源而豁免库存覆盖起排门禁（优先读取组级标记，缺失时回退单任务标记）。
     *
     * @param task 排程任务
     * @return 豁免返回 {@code true}
     */
    public static boolean isSpecialSpecCoverageExempt(ScheduleTaskDraftModel task) {
        if (task == null) {
            return false;
        }
        if (task.getStockCoverageExemptBySpecialSpec() != null) {
            return Boolean.TRUE.equals(task.getStockCoverageExemptBySpecialSpec());
        }
        return isSpecialSpecSourceTask(task);
    }

    /**
     * 判断任务是否因全组特殊豁免或成型停产收尾而不适用库存覆盖起排门禁。
     *
     * @param task 排程任务
     * @return 豁免或不适用返回 {@code true}
     */
    public static boolean isStockCoverageExempt(ScheduleTaskDraftModel task) {
        return task != null && (isSpecialSpecCoverageExempt(task)
                || Boolean.TRUE.equals(task.getFormingShutdownCloseOutFlag()));
    }

    /**
     * 判断任务是否有效命中库存覆盖起排门禁（豁免/停产收尾恒为 {@code false}；否则优先取覆盖窗口结论并回退两班结论）。
     *
     * @param task 排程任务
     * @return 有效命中库存覆盖返回 {@code true}
     */
    public static boolean isEffectiveStockCoverageCovered(ScheduleTaskDraftModel task) {
        if (task == null || isStockCoverageExempt(task)) {
            return false;
        }
        return task.getStockCoverageCovered() != null
                ? Boolean.TRUE.equals(task.getStockCoverageCovered())
                : Boolean.TRUE.equals(task.getTwoShiftStockCovered());
    }

    /**
     * 根据逐班显式需求与外推段重新计算窗口累计需求量。
     *
     * @param window 需求窗口
     * @return 窗口累计需求量（米）
     */
    public static BigDecimal calculateWindowTotalDemand(ScheduleStockCoverageWindowModel window) {
        if (window == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal totalDemandQty = BigDecimal.ZERO;
        if (window.getDemandQtyByOffset() != null) {
            for (BigDecimal quantity : window.getDemandQtyByOffset().values()) {
                totalDemandQty = totalDemandQty.add(BigDecimalUtils.valueOf(quantity));
            }
        }
        BigDecimal extrapolatedShiftCount = window.getExtrapolatedShiftCount();
        if (extrapolatedShiftCount != null && extrapolatedShiftCount.signum() > 0) {
            totalDemandQty = totalDemandQty.add(BigDecimalUtils.valueOf(window.getExtrapolatedDemandQtyPerShift())
                    .multiply(extrapolatedShiftCount));
        }
        return totalDemandQty;
    }

    /**
     * 判断任务是否携带参数化优先分配/库存覆盖窗口契约（用于区分主循环任务与旧式单测手造任务）。
     *
     * @param task 待检任务草稿
     * @return 是否存在窗口契约字段
     */
    public static boolean hasDemandWindowContract(ScheduleTaskDraftModel task) {
        if (task == null) {
            return false;
        }
        return task.getBasePriorityShiftCount() != null
                || task.getBasePriorityWindow() != null
                || task.getStockCoverageWindow() != null
                || task.getInternalStockCoverageWindow() != null;
    }

    /**
     * 解析任务的有效优先分配班数（含当班，至少为 1）。
     *
     * @param task 任务草稿
     * @return 有效优先分配班数
     */
    public static BigDecimal resolveEffectiveBasePriorityShiftCount(ScheduleTaskDraftModel task) {
        if (task == null) {
            return BigDecimal.ONE;
        }
        if (task.getBasePriorityShiftCount() != null) {
            return task.getBasePriorityShiftCount().max(BigDecimal.ONE);
        }
        ScheduleStockCoverageWindowModel priorityWindow = task.getBasePriorityWindow();
        if (priorityWindow != null && priorityWindow.getShiftCount() != null) {
            return priorityWindow.getShiftCount().max(BigDecimal.ONE);
        }
        return BigDecimal.ONE;
    }

    /**
     * 解析任务的有效库存覆盖起排班数（含当班，至少为 1）。
     *
     * @param task 任务草稿
     * @return 有效库存覆盖班数
     */
    public static BigDecimal resolveEffectiveCoverageShiftCount(ScheduleTaskDraftModel task) {
        ScheduleStockCoverageWindowModel coverageWindow = resolveSourceCoverageWindow(task);
        if (coverageWindow != null && coverageWindow.getShiftCount() != null) {
            return coverageWindow.getShiftCount().max(BigDecimal.ONE);
        }
        return BigDecimal.ONE;
    }

    /**
     * 判断下一排程班任务是否允许在上一空班生成零需求前置候选（{@code leadTask}）。
     *
     * <p>若来源成型余量上限 {@code cxRemainQty <= 0}，则前置候选没有任何后续可拉动需求；
     * 若任务已携带参数化窗口契约且优先分配、库存覆盖、保证范围均只覆盖当班（无跨班拉动），
     * 同样禁止复活已被主循环跳过的班次，避免击穿深度表硬上限（如 {@code DEPTH_CLASS_QTY=1}）与余量封顶。</p>
     *
     * @param nextTask 下一排程班同产品任务
     * @return 是否允许生成前置候选
     */
    public static boolean canCreateTwoShiftLeadTask(ScheduleTaskDraftModel nextTask) {
        if (nextTask == null) {
            return false;
        }
        if (nextTask.getFormingGuardFormingQtyLimit() != null
                && nextTask.getFormingGuardFormingQtyLimit().signum() <= 0) {
            return false;
        }
        if (!hasDemandWindowContract(nextTask)) {
            return true;
        }
        BigDecimal priorityShifts = resolveEffectiveBasePriorityShiftCount(nextTask);
        BigDecimal coverageShifts = resolveEffectiveCoverageShiftCount(nextTask);
        BigDecimal guardShifts = nonNegative(nextTask.getGuardShiftCount());
        return priorityShifts.compareTo(BigDecimal.ONE) > 0
                || coverageShifts.compareTo(BigDecimal.ONE) > 0
                || guardShifts.signum() > 0;
    }

    /**
     * 将 {@code 1..maxShiftOrder} 的成型班次数量映射转换为定长数组（下标从 0 开始）。
     *
     * @param formingClassQtyMap 成型逻辑班次到需求条数的映射
     * @param maxShiftOrder      数组长度（如 8）
     * @return 成型班次数量数组，缺失项填 0
     */
    public static BigDecimal[] toFormingClassQtyArray(Map<Integer, BigDecimal> formingClassQtyMap, int maxShiftOrder) {
        BigDecimal[] classQtyArray = new BigDecimal[Math.max(maxShiftOrder, 0)];
        for (int index = 0; index < classQtyArray.length; index++) {
            BigDecimal value = formingClassQtyMap == null ? null : formingClassQtyMap.get(index + 1);
            classQtyArray[index] = nonNegative(value);
        }
        return classQtyArray;
    }

    /**
     * 当带窗口契约的前置候选缺少 {@code formingClassQtyMap} 时，基于下一班需求与成型余量构造封顶窗口兜底。
     *
     * @param nextShiftDemandQty    下一班需求量（米）
     * @param unitLength            单条长度（米）
     * @param followLimitFormingQty 后续成型余量上限（条）；为空表示不封顶
     * @param totalShiftCount       窗口总班数（含当班）
     * @param templateWindow        来源任务原窗口（用于继承参数元数据，可为空）
     * @param defaultParamCode      默认参数编码
     * @return 封顶后的前置候选窗口
     */
    public static ScheduleStockCoverageWindowModel buildLeadFallbackCappedWindow(
            BigDecimal nextShiftDemandQty,
            BigDecimal unitLength,
            BigDecimal followLimitFormingQty,
            BigDecimal totalShiftCount,
            ScheduleStockCoverageWindowModel templateWindow,
            String defaultParamCode) {
        BigDecimal effectiveShiftCount = totalShiftCount == null || totalShiftCount.compareTo(BigDecimal.ONE) < 0
                ? BigDecimal.ONE : totalShiftCount;
        Map<Integer, BigDecimal> demandQtyByOffset = new LinkedHashMap<>();
        demandQtyByOffset.put(0, BigDecimal.ZERO);
        if (effectiveShiftCount.compareTo(BigDecimal.ONE) > 0) {
            BigDecimal nextRatio = effectiveShiftCount.subtract(BigDecimal.ONE).min(BigDecimal.ONE);
            BigDecimal nextDemand = nonNegative(nextShiftDemandQty).multiply(nextRatio);
            BigDecimal safeUnitLength = nonNegative(unitLength);
            if (followLimitFormingQty != null && safeUnitLength.signum() > 0) {
                nextDemand = nextDemand.min(nonNegative(followLimitFormingQty).multiply(safeUnitLength));
            }
            demandQtyByOffset.put(1, nextDemand);
        }
        ScheduleStockCoverageWindowModel window = new ScheduleStockCoverageWindowModel();
        window.setParamCode(templateWindow != null && templateWindow.getParamCode() != null
                ? templateWindow.getParamCode() : defaultParamCode);
        window.setParamSource(templateWindow == null ? null : templateWindow.getParamSource());
        window.setFallbackReason(templateWindow == null ? null : templateWindow.getFallbackReason());
        window.setShiftCount(effectiveShiftCount);
        window.setDemandQtyByOffset(demandQtyByOffset);
        window.setTotalDemandQty(calculateWindowTotalDemand(window));
        return window;
    }

    private static void populateExtrapolatedSegment(ScheduleStockCoverageWindowModel window,
                                                    Map<Integer, BigDecimal> demandQtyByOffset,
                                                    int explicitEndOffset,
                                                    BigDecimal extrapolatedCount,
                                                    BigDecimal unitLength,
                                                    BigDecimal remainingFollowLimit,
                                                    Supplier<BigDecimal> extrapolatedAvgFormingQtySupplier) {
        BigDecimal avgFormingQty = nonNegative(extrapolatedAvgFormingQtySupplier.get());
        BigDecimal avgDemandPerShift = avgFormingQty.multiply(unitLength);
        if (remainingFollowLimit == null || avgFormingQty.signum() <= 0) {
            setExtrapolatedSegment(window, explicitEndOffset, extrapolatedCount, avgDemandPerShift);
            return;
        }
        if (remainingFollowLimit.signum() <= 0) {
            return;
        }
        BigDecimal fullExtrapolatedFormingQty = avgFormingQty.multiply(extrapolatedCount);
        if (remainingFollowLimit.compareTo(fullExtrapolatedFormingQty) >= 0) {
            setExtrapolatedSegment(window, explicitEndOffset, extrapolatedCount, avgDemandPerShift);
            return;
        }
        int maxFullShifts = extrapolatedCount.setScale(0, RoundingMode.DOWN).intValue();
        int fullShifts = Math.min(maxFullShifts,
                remainingFollowLimit.divideToIntegralValue(avgFormingQty).intValue());
        BigDecimal tailFormingQty = remainingFollowLimit
                .subtract(avgFormingQty.multiply(BigDecimal.valueOf(fullShifts))).max(BigDecimal.ZERO);
        if (fullShifts <= MAX_EXPANDED_EXTRAPOLATED_SHIFTS) {
            for (int i = 0; i < fullShifts; i++) {
                demandQtyByOffset.put(explicitEndOffset + i, avgDemandPerShift);
            }
        } else {
            setExtrapolatedSegment(window, explicitEndOffset, BigDecimal.valueOf(fullShifts), avgDemandPerShift);
        }
        if (BigDecimal.valueOf(fullShifts).compareTo(extrapolatedCount) < 0 && tailFormingQty.signum() > 0) {
            BigDecimal maxTailRatio = extrapolatedCount.subtract(BigDecimal.valueOf(fullShifts)).min(BigDecimal.ONE);
            BigDecimal cappedTailFormingQty = tailFormingQty.min(avgFormingQty.multiply(maxTailRatio));
            demandQtyByOffset.put(explicitEndOffset + fullShifts, cappedTailFormingQty.multiply(unitLength));
        }
    }

    private static void setExtrapolatedSegment(ScheduleStockCoverageWindowModel window,
                                               int startOffset, BigDecimal shiftCount, BigDecimal demandPerShift) {
        window.setExtrapolatedStartOffset(startOffset);
        window.setExtrapolatedShiftCount(shiftCount);
        window.setExtrapolatedDemandQtyPerShift(demandPerShift);
    }

    /**
     * 计算支持小数班数的离散班次槽位数（向上取整，非正数返回 0）。
     *
     * @param shiftCount 班数
     * @return 离散班次槽位数
     */
    public static int resolveShiftSlotCount(BigDecimal shiftCount) {
        if (shiftCount == null || shiftCount.signum() <= 0) {
            return 0;
        }
        return shiftCount.setScale(0, RoundingMode.CEILING).intValue();
    }

    /**
     * 按班数在指定偏移位置折算需求量或工时；完整班原样返回，小数尾班按比例折算，超出范围返回 0。
     *
     * @param value           原始单班数值
     * @param totalShiftCount 总班数
     * @param offset          从 0 开始的相对班次偏移
     * @return 折算后的数值
     */
    public static BigDecimal applyShiftSlotFraction(BigDecimal value, BigDecimal totalShiftCount, int offset) {
        if (value == null || totalShiftCount == null || offset < 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal remaining = totalShiftCount.subtract(BigDecimal.valueOf(offset));
        if (remaining.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return remaining.compareTo(BigDecimal.ONE) >= 0 ? value : value.multiply(remaining);
    }

    private static ScheduleStockCoverageWindowModel addOffsetZeroDemand(ScheduleStockCoverageWindowModel window,
                                                                        BigDecimal addedQty) {
        if (window == null) {
            return null;
        }
        ScheduleStockCoverageWindowModel copy = window.copy();
        Map<Integer, BigDecimal> offsetMap = new LinkedHashMap<>(copy.getDemandQtyByOffset());
        offsetMap.merge(0, addedQty, BigDecimal::add);
        copy.setDemandQtyByOffset(offsetMap);
        BigDecimal total = copy.getTotalDemandQty() == null
                ? calculateWindowTotalDemand(copy)
                : copy.getTotalDemandQty().add(addedQty);
        copy.setTotalDemandQty(total);
        return copy;
    }

    private static BigDecimal nonNegative(BigDecimal value) {
        return BigDecimalUtils.valueOf(value).max(BigDecimal.ZERO);
    }
}
