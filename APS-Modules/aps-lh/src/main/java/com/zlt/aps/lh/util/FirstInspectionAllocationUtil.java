package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.enums.UnscheduledReasonEnum;
import com.zlt.aps.lh.service.impl.LhInventoryOverlapResolver;
import com.zlt.aps.cx.entity.config.CxEmbryoLhTime;
import com.zlt.aps.lh.engine.strategy.support.HistoricalStructureHandoffPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchSchedulingPolicy;
import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.ConstructionStageEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionShiftAllocation;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionTimelinePlan;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchFirstShiftQuantityPolicy;
import com.zlt.aps.lh.service.impl.LhRepairPlanScheduleService;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 换模和换活字块共用的首检时间分摊工具。
 *
 * <p>本工具只做无副作用计算：先按项目参数取得一次首检总量，再根据班产和班次有效时长
 * 计算真实首检区间，保留各班真实占用，并将实际切换的首检条数归集到完成班次。调用方只有在候选机台正式
 * 命中后才提交计数和结果，避免候选预演污染首检账本。</p>
 *
 * @author APS
 */
public final class FirstInspectionAllocationUtil {

    /** 小时换算秒数。 */
    private static final long SECONDS_PER_HOUR = 3600L;

    /** 秒换算毫秒数。 */
    private static final long MILLIS_PER_SECOND = 1000L;

    private FirstInspectionAllocationUtil() {
    }

    /**
     * 构建一次首检的跨班时间分摊计划。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param shifts 完整排程窗口班次
     * @param changeoverEndTime 换模或换活字块结束时间
     * @param shiftCapacity 当前 SKU 在目标机台的运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param machineCode 机台编码，用于单控首检折半
     * @param availableCapacityMap 各班次实际可供首检占用的容量；为空时使用班产上限
     * @return 无副作用首检分摊计划
     */
    public static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts,
            Date changeoverEndTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            String machineCode,
            Map<Integer, Integer> availableCapacityMap) {
        return buildPlan(
                context, sku, shifts, changeoverEndTime, null, shiftCapacity,
                remainingQty, scheduleType, machineCode, availableCapacityMap, false);
    }

    /**
     * 按统一时间与实际产能口径构建首检分摊计划，并支持量试首检生产门禁。
     *
     * <p>共享入口默认保持普通SKU从换模/换活字块结束时间向前倒推的既有语义；量试SKU
     * 的首检属于开产，当统一门禁不早于准备完成时间时，从门禁开始向后分摊。新增排产
     * 需要统一“首检即开产”时，调用带方向参数的重载并显式传入真实生产就绪时间。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param shifts 排程班次
     * @param changeoverEndTime 换模或换活字块结束时间
     * @param inspectionNotBeforeTime 首检不得早于的统一生产门禁；无门禁时传 null
     * @param shiftCapacity 当前 SKU 在目标机台的运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param machineCode 机台编码，用于单控首检折半
     * @param availableCapacityMap 各班次实际可供首检占用的容量；为空时使用班产上限
     * @return 无副作用首检分摊计划
     */
    public static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts,
            Date changeoverEndTime,
            Date inspectionNotBeforeTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            String machineCode,
            Map<Integer, Integer> availableCapacityMap) {
        return buildPlan(
                context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                shiftCapacity, remainingQty, scheduleType, machineCode,
                availableCapacityMap, false);
    }

    /**
     * 按统一时间与实际产能口径构建首检分摊计划。
     *
     * <p>新增排产确认“首检即开产”时，通过 {@code forwardFromProductionReadyTime}
     * 将首检从真实生产就绪时间向后执行；其它共享入口继续保持既有倒推语义。
     * 前日交替指定承接的后物料按正规排产方式解析，量试首检不再自动正向执行。</p>
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param shifts 排程班次
     * @param changeoverEndTime 换模或换活字块结束时间
     * @param inspectionNotBeforeTime 首检不得早于的生产就绪时间
     * @param shiftCapacity 当前SKU在目标机台的运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param machineCode 机台编码
     * @param availableCapacityMap 各班次首检可用容量
     * @param forwardFromProductionReadyTime 是否从生产就绪时间向后执行首检
     * @return 无副作用首检分摊计划
     */
    @Deprecated
    public static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts,
            Date changeoverEndTime,
            Date inspectionNotBeforeTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            String machineCode,
            Map<Integer, Integer> availableCapacityMap,
            boolean forwardFromProductionReadyTime) {
        return buildPlan(
                context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap,
                resolveCompatibilityTimingMode(
                        context, sku, scheduleType, forwardFromProductionReadyTime));
    }

    /**
     * 按显式时间模式构建首检分摊计划，原机原模恢复及精确历史旧模接收沿用喷砂的固定首检时长和条数。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param shifts 排程班次
     * @param changeoverEndTime 切换完成时间
     * @param inspectionNotBeforeTime 生产就绪或硬性生产门禁时间
     * @param shiftCapacity 当前SKU在目标机台的运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param machineCode 机台编码
     * @param availableCapacityMap 各班次首检可用容量
     * @param timingMode 集中解析出的首检时间模式
     * @return 无副作用首检分摊计划
     */
    public static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts,
            Date changeoverEndTime,
            Date inspectionNotBeforeTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            String machineCode,
            Map<Integer, Integer> availableCapacityMap,
            FirstInspectionTimingMode timingMode) {
        MachineCleaningWindowDTO retained = SandBlastChangeoverSupport.resolveRetainedTypeBlockWindow(
                context, sku, machineCode, scheduleType);
        if (retained != null && changeoverEndTime != null) {
            boolean reductionHandoff = retained == context.getCleaningPlanRuntimeState()
                    .getReductionTypeBlockWindows().get(machineCode);
            Date switchStart = reductionHandoff ? retained.getCleanStartTime()
                    : LhScheduleTimeUtil.addHours(changeoverEndTime, -LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context));
            if (!switchStart.before(retained.getCleanEndTime()) || !changeoverEndTime.after(retained.getCleanStartTime())) {
                return FirstInspectionAllocationPlan.invalid(UnscheduledReasonEnum.NO_AVAILABLE_MOULD.getDescription(),
                        null, changeoverEndTime);
            }
            // 喷砂和换活字块各自已含首检，取较晚完成时刻，并只分摊一次喷砂首检尾段。
            long durationMillis = retained.getReadyTime().getTime() - retained.getCleanEndTime().getTime();
            Date combinedEnd = resolveLaterTime(changeoverEndTime, retained.getReadyTime());
            Date start = new Date(combinedEnd.getTime() - durationMillis);
            // 降模联合交接的产能预演传裸换块终点及组合就绪值，正式排量传组合终点；两者共用同一首检尾段。
            boolean combinedReadyReference = reductionHandoff && combinedEnd.equals(inspectionNotBeforeTime);
            if (isForwardTimingMode(timingMode)
                    || (!combinedReadyReference && !Objects.equals(inspectionNotBeforeTime, changeoverEndTime))) {
                start = resolveLaterTime(start, inspectionNotBeforeTime);
            }
            return buildPlan(context, sku, shifts, start, start, shiftCapacity, remainingQty, scheduleType,
                    machineCode, availableCapacityMap, FirstInspectionTimingMode.START_AT_PRODUCTION_READY,
                    durationMillis / MILLIS_PER_SECOND);
        }
        MachineCleaningWindowDTO transfer = SandBlastChangeoverSupport.resolveInspectionSource(
                context, sku, machineCode);
        long fixedSeconds = transfer == null ? 0L
                : (transfer.getReadyTime().getTime() - transfer.getCleanEndTime().getTime()) / MILLIS_PER_SECOND;
        // 原模恢复与历史接收承担同一次喷砂固定首检，任何倒推结果均不得早于原模清洗完成。
        if (transfer != null && changeoverEndTime != null
                && changeoverEndTime.getTime() - fixedSeconds * MILLIS_PER_SECOND
                < transfer.getCleanEndTime().getTime()) {
            return FirstInspectionAllocationPlan.invalid(
                    UnscheduledReasonEnum.NO_AVAILABLE_MOULD.getDescription(), null, changeoverEndTime);
        }
        return buildPlan(context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap, timingMode, fixedSeconds);
    }

    /**
     * 按明确固定时长分配首检数量，数量、单控折算、跨班取整及容量校验沿用公共实现。
     * 固定时长不随数量和班产变化，调用方仅在业务对象及可消费量明确后使用。
     * @param context 排程上下文
     * @param sku 首检所属SKU
     * @param shifts 完整班次
     * @param inspectionStartTime 固定首检开始
     * @param durationSeconds 固定秒数
     * @param shiftCapacity 运行态班产
     * @param remainingQty 可消费数量
     * @param scheduleType 排程类型
     * @param machineCode 运行态机台
     * @param availableCapacityMap 首检可用容量
     * @return 首检分摊计划
     */
    public static FirstInspectionAllocationPlan buildFixedDurationPlan(
            LhScheduleContext context, SkuScheduleDTO sku, List<LhShiftConfigVO> shifts,
            Date inspectionStartTime, long durationSeconds, int shiftCapacity, int remainingQty,
            String scheduleType, String machineCode, Map<Integer, Integer> availableCapacityMap) {
        if (durationSeconds <= 0L) {
            return FirstInspectionAllocationPlan.invalid("固定首检时长必须为正数", null, inspectionStartTime);
        }
        return buildPlan(context, sku, shifts, inspectionStartTime, inspectionStartTime,
                shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap,
                FirstInspectionTimingMode.START_AT_PRODUCTION_READY, durationSeconds);
    }

    /**
     * SKU尚未确定时仅冻结固定首检时间，不生成首检条数或占用首检计数。
     * @param shifts 当前班次，可用于确定区间归属
     * @param inspectionStartTime 维护返回的结束时间
     * @param durationSeconds 固定首检秒数
     * @return 保留完整首检区间及恢复边界的公共时间计划
     */
    public static FirstInspectionTimelinePlan buildFixedDurationTimelinePlan(
            List<LhShiftConfigVO> shifts, Date inspectionStartTime, long durationSeconds) {
        if (Objects.isNull(inspectionStartTime) || durationSeconds <= 0L) {
            throw new IllegalArgumentException("固定首检缺少有效开始时间或时长");
        }
        Date startTime = new Date(inspectionStartTime.getTime());
        Date endTime = new Date(startTime.getTime() + durationSeconds * MILLIS_PER_SECOND);
        FirstInspectionAllocationPlan allocation = FirstInspectionAllocationPlan.valid(
                0, 0, BigDecimal.ZERO, durationSeconds, startTime, endTime, null,
                new ArrayList<FirstInspectionShiftAllocation>(0));
        return FirstInspectionTimelinePlan.of(allocation, FirstInspectionTimingMode.START_AT_PRODUCTION_READY,
                "设备计划固定首检，待明确SKU后分配数量与计数", startTime, startTime, startTime,
                endTime, FirstInspectionQtyUtil.resolveAttributionShift(shifts, endTime),
                FirstInspectionQtyUtil.resolveAttributionShift(shifts, startTime));
    }

    /**
     * 精度准备完成后复用普通计件首检：按当班顺序及SYS0303002/3003取条数，再按班产折算真实时长。
     * 首检是班次总计划量的一部分，不预留固定两小时，也不额外增加班次总产能。
     * @param context 上下文 @param sku SKU @param shifts 班次 @param inspectionStart 首检可开始时间
     * @param shiftCapacity 完整班产 @param remainingQty 目标量 @param scheduleType 排程类型 @param machineCode 机台
     * @param availableCapacityMap 实际首检容量 @param precisionPlanId 精度主键
     * @return 与普通换模共用参数及计数器的首检计划
     */
    public static FirstInspectionAllocationPlan buildPrecisionQuantityPlan(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts, Date inspectionStart, int shiftCapacity, int remainingQty,
            String scheduleType, String machineCode, Map<Integer, Integer> availableCapacityMap, Long precisionPlanId) {
        return buildPlan(context, sku, shifts, inspectionStart, inspectionStart, shiftCapacity, remainingQty,
                scheduleType, machineCode, availableCapacityMap, FirstInspectionTimingMode.START_AT_PRODUCTION_READY,
                0L, false).withEquipmentPlanId(precisionPlanId);
    }

    /**
     * 构建精度与切换共用的计件首检，换活字块沿用总时长包含首检的口径。
     * 按真实开始班次解析参数后倒推首检，精度及维修准备下限较晚时完整后移。
     *
     * @param context 排程上下文
     * @param sku 首检所属物料
     * @param shifts 完整排程窗口班次
     * @param inspectionNotBeforeTime 精度及维修预热完成下限
     * @param changeoverEndTime 包含原首检的切换结束时间，独立精度为空
     * @param shiftCapacity 运行态完整班产
     * @param remainingQty 当前可消费数量
     * @param scheduleType 实际切换类型
     * @param machineCode 运行态机台编码
     * @param availableCapacityMap 真实首检区间容量
     * @param precisionPlanId 有效精度计划主键
     * @return 保留精度归属、计数及真实时间分摊的首检计划
     */
    public static FirstInspectionAllocationPlan buildPrecisionQuantityPlan(
            LhScheduleContext context, SkuScheduleDTO sku, List<LhShiftConfigVO> shifts,
            Date inspectionNotBeforeTime, Date changeoverEndTime, int shiftCapacity, int remainingQty,
            String scheduleType, String machineCode, Map<Integer, Integer> availableCapacityMap,
            Long precisionPlanId) {
        if (!ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(scheduleType)
                || Objects.isNull(changeoverEndTime) || Objects.isNull(inspectionNotBeforeTime)
                || CollectionUtils.isEmpty(shifts) || shiftCapacity <= 0) {
            return buildPrecisionQuantityPlan(context, sku, shifts, inspectionNotBeforeTime,
                    shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap, precisionPlanId);
        }
        List<LhShiftConfigVO> orderedShifts = shifts.stream()
                .filter(Objects::nonNull)
                .filter(shift -> Objects.nonNull(shift.getShiftIndex())
                        && Objects.nonNull(shift.getShiftStartDateTime())
                        && Objects.nonNull(shift.getShiftEndDateTime()))
                .sorted(Comparator.comparing(LhShiftConfigVO::getShiftStartDateTime))
                .collect(Collectors.toList());
        for (LhShiftConfigVO shift : orderedShifts) {
            if (!inspectionNotBeforeTime.before(shift.getShiftEndDateTime())) {
                continue;
            }
            int sequence = FirstInspectionQtyUtil.resolveNextFirstInspectionSequence(context, shift);
            int configuredQty = FirstInspectionQtyUtil.resolveAdjustedFirstInspectionQty(
                    context, sequence, machineCode, false);
            int inspectionQty = Math.min(Math.max(0, configuredQty), Math.max(0, remainingQty));
            long durationSeconds = resolveInspectionDurationSeconds(inspectionQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift), shiftCapacity);
            Date inspectionStart = resolvePrecisionTypeBlockInspectionStartTime(
                    inspectionNotBeforeTime, changeoverEndTime, durationSeconds, shift);
            if (inspectionStart.before(shift.getShiftEndDateTime())) {
                // 容量失败交回原候选重试流程，不能为了换参数或取得容量而跳到另一个班次。
                return buildPrecisionQuantityPlan(context, sku, shifts, inspectionStart,
                        shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap, precisionPlanId);
            }
        }
        return FirstInspectionAllocationPlan.invalid("精度换活字块首检未命中排程班次", null, changeoverEndTime);
    }

    /**
     * 用实际首检时长扣除换活字块总时长中已包含的首检，并遵守准备及计数班次下限。
     *
     * @param inspectionNotBeforeTime 精度及维修预热完成下限
     * @param changeoverEndTime 包含首检的换活字块结束时间
     * @param durationSeconds 当前计数班次及目标量确定的首检秒数
     * @param countingShift 首检真实开始班次
     * @return 倒推时间与各项下限取晚后的首检开始时间
     */
    public static Date resolvePrecisionTypeBlockInspectionStartTime(Date inspectionNotBeforeTime,
            Date changeoverEndTime, long durationSeconds, LhShiftConfigVO countingShift) {
        long includedStart = changeoverEndTime.getTime() - durationSeconds * MILLIS_PER_SECOND;
        long allowedStart = Math.max(inspectionNotBeforeTime.getTime(),
                countingShift.getShiftStartDateTime().getTime());
        return new Date(Math.max(includedStart, allowedStart));
    }

    /**
     * 按固定时长或计件时长分摊首检，历史指定试制量试共用正规数量和时间轴。
     *
     * @param context 当前历史规则和首检计数
     * @param sku 当前来源对象
     * @param shifts 实际可用班次
     * @param changeoverEndTime 准备完成时间
     * @param inspectionNotBeforeTime 首检硬门禁
     * @param shiftCapacity 运行态班产
     * @param remainingQty 当前机台剩余目标
     * @param scheduleType 排程类型
     * @param machineCode 精确运行态机台
     * @param availableCapacityMap 各班次可用于首检的产能
     * @param timingMode 首检时间模式
     * @param fixedDurationSeconds 指定固定秒数，为0时按数量折算
     * @return 完整首检时间及逐班数量，无合法时间轴时返回拒绝计划
     */
    private static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context, SkuScheduleDTO sku, List<LhShiftConfigVO> shifts,
            Date changeoverEndTime, Date inspectionNotBeforeTime, int shiftCapacity, int remainingQty,
            String scheduleType, String machineCode, Map<Integer, Integer> availableCapacityMap,
            FirstInspectionTimingMode timingMode, long fixedDurationSeconds) {
        boolean changeoverQuantity = fixedDurationSeconds == 0L
                && (ScheduleTypeEnum.NEW_SPEC.getCode().equals(scheduleType)
                || ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(scheduleType));
        return buildPlan(context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime, shiftCapacity,
                remainingQty, scheduleType, machineCode, availableCapacityMap, timingMode,
                fixedDurationSeconds, changeoverQuantity);
    }

    /**
     * 构建保留真实资源占用的首检计划，实际切换的条数统一归集到一个计量班次。
     *
     * @param context 排程上下文
     * @param sku 当前物料
     * @param shifts 完整排程窗口
     * @param changeoverEndTime 实际切换完成时间
     * @param inspectionNotBeforeTime 首检生产门禁
     * @param shiftCapacity 运行态班产
     * @param remainingQty 当前可消费量
     * @param scheduleType 排程类型
     * @param machineCode 运行态机台
     * @param availableCapacityMap 真实首检区间可用产能
     * @param timingMode 首检时间模式
     * @param fixedDurationSeconds 固定首检时长，零表示按条数折算
     * @param changeoverQuantity 是否启用实际切换首检单班计量
     * @return 已校验占用与数量的无副作用计划
     */
    private static FirstInspectionAllocationPlan buildPlan(
            LhScheduleContext context, SkuScheduleDTO sku, List<LhShiftConfigVO> shifts,
            Date changeoverEndTime, Date inspectionNotBeforeTime, int shiftCapacity, int remainingQty,
            String scheduleType, String machineCode, Map<Integer, Integer> availableCapacityMap,
            FirstInspectionTimingMode timingMode, long fixedDurationSeconds, boolean changeoverQuantity) {
        if (CollectionUtils.isEmpty(shifts) || Objects.isNull(changeoverEndTime)) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检缺少完整班次或切换结束时间", null, changeoverEndTime);
        }
        List<LhShiftConfigVO> orderedShifts = shifts.stream()
                .filter(Objects::nonNull)
                .filter(shift -> Objects.nonNull(shift.getShiftIndex()))
                .filter(shift -> Objects.nonNull(shift.getShiftStartDateTime()))
                .filter(shift -> Objects.nonNull(shift.getShiftEndDateTime()))
                .sorted(Comparator.comparing(LhShiftConfigVO::getShiftStartDateTime))
                .collect(Collectors.toList());
        boolean productionReadyForward = Objects.nonNull(inspectionNotBeforeTime)
                && FirstInspectionTimingMode.START_AT_PRODUCTION_READY == timingMode;
        boolean occupationBoundaryForward = Objects.nonNull(inspectionNotBeforeTime)
                && FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY == timingMode;
        boolean forwardInspection = productionReadyForward || occupationBoundaryForward;
        Date inspectionReferenceTime = changeoverEndTime;
        if (occupationBoundaryForward) {
            inspectionReferenceTime = inspectionNotBeforeTime;
        } else if (productionReadyForward && inspectionNotBeforeTime.after(changeoverEndTime)) {
            inspectionReferenceTime = inspectionNotBeforeTime;
        }
        boolean trialChangeover = sku != null && ConstructionStageEnum.TRIAL.getCode().equals(sku.getConstructionStage())
                && (changeoverQuantity || (context != null && context.isPreviousAlternateAction(sku, machineCode)))
                && (ScheduleTypeEnum.NEW_SPEC.getCode().equals(scheduleType)
                || ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(scheduleType));
        // 零条数或固定时长的首检也须在中班开始，不能只校验后续计件分摊。
        if (trialChangeover) {
            Date allowed = resolveTrialInspectionStart(orderedShifts, inspectionReferenceTime);
            if (allowed == null || (fixedDurationSeconds > 0L && allowed.after(inspectionReferenceTime))) {
                return FirstInspectionAllocationPlan.invalid("试制切换缺少合法中班首检时段", null, inspectionReferenceTime);
            }
            if (allowed.after(inspectionReferenceTime)) {
                inspectionReferenceTime = resolveLaterTime(allowed, inspectionNotBeforeTime);
                forwardInspection = true;
            }
        }
        LhShiftConfigVO countingShift = fixedDurationSeconds > 0L
                ? FirstInspectionQtyUtil.resolveAttributionShift(orderedShifts, inspectionReferenceTime)
                : FirstInspectionQtyUtil.resolveFirstInspectionAttributionShift(
                        context, sku, orderedShifts, inspectionReferenceTime, scheduleType);
        if (!forwardInspection && timingMode == FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER_AFTER_REPAIR) {
            // 维修换模首检位于切换尾段，班末完成的首检按该班顺序取参数，不能借用下一夜班顺序。
            countingShift = FirstInspectionQtyUtil.resolveChangeoverCompletionShift(orderedShifts, changeoverEndTime);
        }
        // 倒推首检的结束是区间右边界。恰好在窗口末端结束时，计数归属末班而非不存在的下一班。
        if (!forwardInspection && Objects.isNull(countingShift) && !orderedShifts.isEmpty()) {
            LhShiftConfigVO lastShift = orderedShifts.get(orderedShifts.size() - 1);
            if (Objects.equals(inspectionReferenceTime, lastShift.getShiftEndDateTime())) {
                countingShift = lastShift;
            }
        }
        if (Objects.isNull(countingShift)) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检时间未命中排程班次", null, inspectionReferenceTime);
        }

        // 参数计数和首检时间继续沿用原规则；只为计划条数另行解析完成班次。
        LhShiftConfigVO quantityShift = changeoverQuantity && !forwardInspection
                ? FirstInspectionQtyUtil.resolveChangeoverCompletionShift(orderedShifts, changeoverEndTime)
                : countingShift;
        if (Objects.isNull(quantityShift)) {
            return FirstInspectionAllocationPlan.invalid("切换完成事件未命中计量班次", countingShift, inspectionReferenceTime);
        }

        int sequence = FirstInspectionQtyUtil.resolveNextFirstInspectionSequence(context, countingShift);
        if (FirstInspectionQtyUtil.isTrialTimeBasedFirstInspection(context, sku, countingShift, scheduleType)) {
            // 普通试制沿用固定2小时/75%规则；有效历史指定已由统一判断转入正规计件。
            return FirstInspectionAllocationPlan.valid(
                    sequence, 0, BigDecimal.ZERO, fixedDurationSeconds, inspectionReferenceTime,
                    new Date(inspectionReferenceTime.getTime() + fixedDurationSeconds * MILLIS_PER_SECOND),
                    countingShift, new ArrayList<FirstInspectionShiftAllocation>(0));
        }
        MachineCleaningWindowDTO transfer = SandBlastChangeoverSupport.resolveRetainedTypeBlockWindow(
                context, sku, machineCode, scheduleType);
        if (transfer == null) {
            transfer = SandBlastChangeoverSupport.resolveInspectionSource(context, sku, machineCode);
        }
        int configuredQty = transfer != null && transfer.getSandBlastFirstInspectionQty() != null
                ? transfer.getSandBlastFirstInspectionQty()
                : FirstInspectionQtyUtil.resolveAdjustedFirstInspectionQty(context, sequence, machineCode, false);
        int inspectionQty = Math.min(Math.max(0, configuredQty), Math.max(0, remainingQty));
        if (inspectionQty <= 0) {
            FirstInspectionAllocationPlan emptyPlan = FirstInspectionAllocationPlan.valid(
                    sequence, 0, BigDecimal.ZERO, fixedDurationSeconds, inspectionReferenceTime,
                    new Date(inspectionReferenceTime.getTime() + fixedDurationSeconds * MILLIS_PER_SECOND),
                    countingShift, new ArrayList<FirstInspectionShiftAllocation>(0));
            return changeoverQuantity ? emptyPlan.withSingleShiftQuantity(quantityShift) : emptyPlan;
        }

        long effectiveSeconds = ShiftCapacityResolverUtil.resolveShiftDurationSeconds(countingShift);
        if (shiftCapacity <= 0 || effectiveSeconds <= 0L) {
            return FirstInspectionAllocationPlan.invalid(
                    "班产或班次有效生产时长配置非法", countingShift, inspectionReferenceTime);
        }
        BigDecimal hourlyOutput = BigDecimalUtils.div(
                (long) shiftCapacity * SECONDS_PER_HOUR, effectiveSeconds, 4).stripTrailingZeros();
        if (hourlyOutput.compareTo(BigDecimal.ZERO) <= 0) {
            return FirstInspectionAllocationPlan.invalid(
                    "班产与有效生产时长折算后的小时产量为0", countingShift, inspectionReferenceTime);
        }
        /*
         * 首检时长直接按“首检量×班次有效秒数÷班产”计算，最后只在秒级向上取整。
         * 禁止先把小时产量截断为整数，否则班产14条/8小时会从1.75条/小时被降为1条/小时，
         * 将本应落在后续班次的首检区间错误拉长到前一班次。
         */
        long durationSeconds = fixedDurationSeconds > 0L ? fixedDurationSeconds
                : resolveInspectionDurationSeconds(inspectionQty, effectiveSeconds, shiftCapacity);
        long durationMillis = durationSeconds * MILLIS_PER_SECOND;
        Date inspectionStartTime = forwardInspection
                ? inspectionReferenceTime
                : new Date(inspectionReferenceTime.getTime() - durationMillis);
        Date inspectionEndTime = forwardInspection
                ? new Date(inspectionStartTime.getTime() + durationMillis)
                : inspectionReferenceTime;

        if (trialChangeover && !forwardInspection) {
            Date allowed = resolveTrialInspectionStart(orderedShifts, inspectionStartTime);
            if (allowed == null || (fixedDurationSeconds > 0L && allowed.after(inspectionStartTime))) {
                return FirstInspectionAllocationPlan.invalid("试制切换缺少合法中班首检时段", countingShift, inspectionStartTime);
            }
            if (allowed.after(inspectionStartTime)) {
                // 换模完成可以在中班，倒推的首检却在早班；重算完整区间及新班次的计数和容量。
                return buildPlan(context, sku, shifts, changeoverEndTime, resolveLaterTime(allowed, inspectionNotBeforeTime),
                        shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap,
                        FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY, fixedDurationSeconds, changeoverQuantity);
            }
        }

        if (timingMode == FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER_AFTER_REPAIR
                && inspectionNotBeforeTime != null && inspectionStartTime.before(inspectionNotBeforeTime)) {
            // 尾段放不下完整首检时保留原正向规则；不拆分首检来提前计量，也不重新换模。
            return buildPlan(context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                    shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap,
                    FirstInspectionTimingMode.START_AT_PRODUCTION_READY, fixedDurationSeconds, changeoverQuantity);
        }

        // 仅切换计件首检适用盘点后移；设备精度及清洗固定首检保留原契约。
        Date inventoryReady = changeoverQuantity && fixedDurationSeconds == 0L
                ? LhInventoryOverlapResolver.resolveInspectionNotBefore(
                        context, machineCode, inspectionStartTime, inspectionEndTime) : null;
        if (inventoryReady != null) {
            Date nextInspectionStart = resolveLaterTime(inventoryReady, inspectionNotBeforeTime);
            // 只重建同一次首检，不移动真实切换或登记资源；新班次重新解析参数和完整容量。
            return buildPlan(context, sku, shifts, changeoverEndTime, nextInspectionStart,
                    shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap,
                    FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY, fixedDurationSeconds, changeoverQuantity);
        }

        // 首检必须完整落在本次结构收尾截止内，不允许裁掉部分首检后仍占用完整首检资格。
        Date productionDeadline = context.getActiveStructureEndingProductionDeadline();
        if (productionDeadline != null && inspectionEndTime.after(productionDeadline)) {
            return FirstInspectionAllocationPlan.invalid(com.zlt.aps.lh.api.enums.UnscheduledReasonEnum
                    .CAPACITY_INSUFFICIENT.getDescription(), countingShift, inspectionEndTime);
        }
        List<FirstInspectionShiftAllocation> allocations = new ArrayList<FirstInspectionShiftAllocation>(4);
        long coveredMillis = 0L;
        long endMillis = inspectionEndTime.getTime();
        long startMillis = inspectionStartTime.getTime();
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        for (LhShiftConfigVO shift : orderedShifts) {
            long overlapStartMillis = Math.max(startMillis, shift.getShiftStartDateTime().getTime());
            long overlapEndMillis = Math.min(endMillis, shift.getShiftEndDateTime().getTime());
            if (overlapStartMillis >= overlapEndMillis) {
                continue;
            }
            long overlapMillis = overlapEndMillis - overlapStartMillis;
            coveredMillis += overlapMillis;
            long numerator = (long) inspectionQty * overlapMillis;
            int baseQty = (int) (numerator / durationMillis);
            long fractionalRemainder = numerator % durationMillis;
            int shiftCapacityLimit = Math.max(0, ShiftCapacityResolverUtil.resolveActualShiftPlanQty(
                    shiftCapacity, shift, configPlusShiftType, scheduleType));
            if (!CollectionUtils.isEmpty(availableCapacityMap)
                    && availableCapacityMap.containsKey(shift.getShiftIndex())) {
                shiftCapacityLimit = Math.min(shiftCapacityLimit,
                        Math.max(0, availableCapacityMap.get(shift.getShiftIndex())));
            }
            allocations.add(new FirstInspectionShiftAllocation(
                    shift, new Date(overlapStartMillis), new Date(overlapEndMillis), overlapMillis,
                    fractionalRemainder, shiftCapacityLimit, baseQty));
        }
        if (coveredMillis != durationMillis) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检时间区间未被排程班次完整覆盖", countingShift, inspectionEndTime);
        }

        int allocatedQty = allocations.stream()
                .mapToInt(FirstInspectionShiftAllocation::getQuantity)
                .sum();
        int remainingTailQty = inspectionQty - allocatedQty;
        List<FirstInspectionShiftAllocation> compensationOrder = allocations.stream()
                .sorted(Comparator.comparingLong(FirstInspectionShiftAllocation::getFractionalRemainder)
                        .reversed()
                        .thenComparing(allocation -> allocation.getShift().getShiftStartDateTime()))
                .collect(Collectors.toList());
        for (FirstInspectionShiftAllocation allocation : compensationOrder) {
            if (remainingTailQty <= 0) {
                break;
            }
            allocation.increaseQuantity();
            remainingTailQty--;
        }
        if (remainingTailQty > 0) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检取整尾差无法按真实时间顺序完成补偿", countingShift, inspectionEndTime);
        }
        // 故障仅减少原首检时间段的产出，不改变首检起止、计数日期，也不把损失量补到其他班次。
        if (Objects.nonNull(context) && !context.getTemporaryFaultWindowMap().isEmpty()) {
            List<FirstInspectionShiftAllocation> faultAdjustedAllocations = new ArrayList<>(allocations.size());
            for (FirstInspectionShiftAllocation allocation : allocations) {
                int availableQty = ShiftCapacityResolverUtil.resolveFaultAdjustedQty(context, machineCode,
                        allocation.getOverlapStartTime(), allocation.getOverlapEndTime(), allocation.getQuantity());
                faultAdjustedAllocations.add(new FirstInspectionShiftAllocation(allocation.getShift(),
                        allocation.getOverlapStartTime(), allocation.getOverlapEndTime(), allocation.getOverlapMillis(),
                        allocation.getFractionalRemainder(), allocation.getCapacityLimit(), availableQty));
            }
            allocations = faultAdjustedAllocations;
        }
        int faultAdjustedInspectionQty = allocations.stream()
                .mapToInt(FirstInspectionShiftAllocation::getQuantity).sum();
        boolean capacityExceeded = allocations.stream()
                .anyMatch(allocation -> allocation.getQuantity() > allocation.getCapacityLimit());
        if (capacityExceeded) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检跨班分摊超过班次实际可用产能", countingShift, inspectionEndTime);
        }

        List<FirstInspectionShiftAllocation> positiveAllocations = allocations.stream()
                .filter(allocation -> allocation.getQuantity() > 0)
                .collect(Collectors.toList());
        int finalQty = positiveAllocations.stream()
                .mapToInt(FirstInspectionShiftAllocation::getQuantity)
                .sum();
        if (finalQty != faultAdjustedInspectionQty) {
            return FirstInspectionAllocationPlan.invalid(
                    "首检跨班分摊总量不守恒", countingShift, inspectionEndTime);
        }
        FirstInspectionAllocationPlan plan = FirstInspectionAllocationPlan.valid(
                sequence, faultAdjustedInspectionQty, hourlyOutput, durationSeconds,
                inspectionStartTime, inspectionEndTime, countingShift, positiveAllocations);
        if (changeoverQuantity) {
            int quantityCapacity = Math.max(0, ShiftCapacityResolverUtil.resolveActualShiftPlanQty(
                    shiftCapacity, quantityShift, configPlusShiftType, scheduleType));
            if (finalQty > quantityCapacity) {
                return FirstInspectionAllocationPlan.invalid("完整首检超过计量班次班产", countingShift, inspectionEndTime);
            }
            plan = plan.withSingleShiftQuantity(quantityShift);
        }
        // 完整首检参与结构胎胚首班共享额度预演；不足时拒绝整次首检，禁止截断后继续生产。
        return StructureSwitchFirstShiftQuantityPolicy.validateInspection(context, sku, machineCode, plan);
    }

    /**
     * 构建候选预演和正式提交共用的冻结首检时间轴。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param machineCode 机台编码
     * @param shifts 完整排程窗口班次
     * @param changeoverAction 切换动作
     * @param businessScene 业务场景
     * @param changeoverStartTime 切换开始时间
     * @param changeoverEndTime 切换完成时间
     * @param productionReadyTime 生产就绪或硬性生产门禁时间
     * @param shiftCapacity 运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param availableCapacityMap 首检可用容量；为空时按班产上限
     * @return 冻结时间轴
     */
    public static FirstInspectionTimelinePlan buildTimelinePlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            String machineCode,
            List<LhShiftConfigVO> shifts,
            String changeoverAction,
            String businessScene,
            Date changeoverStartTime,
            Date changeoverEndTime,
            Date productionReadyTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            Map<Integer, Integer> availableCapacityMap) {
        return buildTimelinePlan(
                context, sku, machineCode, shifts, changeoverAction, businessScene,
                changeoverStartTime, changeoverEndTime, productionReadyTime,
                shiftCapacity, remainingQty, scheduleType, availableCapacityMap, null);
    }

    /**
     * 构建带结构占用起点约束的统一首检时间轴。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param machineCode 机台编码
     * @param shifts 完整排程窗口班次
     * @param changeoverAction 切换动作
     * @param businessScene 业务场景
     * @param changeoverStartTime 切换开始时间
     * @param changeoverEndTime 切换完成时间
     * @param productionReadyTime 生产就绪或硬性生产门禁时间
     * @param shiftCapacity 运行态班产
     * @param remainingQty 当前机台最多允许消费的目标量
     * @param scheduleType 排程类型
     * @param availableCapacityMap 首检可用容量；为空时按班产上限
     * @param productionOccupationNotBeforeTime 首检或正式生产不得早于的结构占用时刻
     * @return 冻结时间轴
     */
    public static FirstInspectionTimelinePlan buildTimelinePlan(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            String machineCode,
            List<LhShiftConfigVO> shifts,
            String changeoverAction,
            String businessScene,
            Date changeoverStartTime,
            Date changeoverEndTime,
            Date productionReadyTime,
            int shiftCapacity,
            int remainingQty,
            String scheduleType,
            Map<Integer, Integer> availableCapacityMap,
            Date productionOccupationNotBeforeTime) {
        // 前日交替指定承接的后物料按正规排产方式解析，量试/试制首检仍包含在切换时长内倒推。
        boolean previousAlternateNormalMode = Objects.nonNull(context)
                && context.isPreviousAlternateAfterMaterialSku(sku);
        FirstInspectionTimingModeDecision decision = FirstInspectionTimingModeResolver.resolve(
                sku, scheduleType, changeoverAction, businessScene,
                productionReadyTime, changeoverEndTime,
                productionOccupationNotBeforeTime, previousAlternateNormalMode);
        Date includedRepairReady = LhRepairPlanScheduleService.resolveIncludedInspectionReady(
                context, sku, machineCode, scheduleType, changeoverStartTime, changeoverEndTime);
        Date combinedReadyTime = includedRepairReady != null ? includedRepairReady
                : LhRepairPlanScheduleService.resolveForwardInspectionReady(
                context, machineCode, scheduleType, changeoverStartTime, changeoverEndTime);
        if (combinedReadyTime != null) {
            if (includedRepairReady != null) {
                // 换模完成是正常生产下限，不能把它当成换模内首检的硬门禁。
                productionReadyTime = Objects.equals(productionReadyTime, changeoverEndTime)
                        ? combinedReadyTime : resolveLaterTime(productionReadyTime, combinedReadyTime);
                FirstInspectionTimingMode repairMode = productionOccupationNotBeforeTime != null
                        ? FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY
                        : FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER_AFTER_REPAIR;
                decision = FirstInspectionTimingModeDecision.of(repairMode,
                        "维修正规换模总时长包含首检，首检不得早于维修预热及真实生产门禁");
            } else {
                productionReadyTime = resolveLaterTime(productionReadyTime, combinedReadyTime);
                decision = FirstInspectionTimingModeDecision.of(FirstInspectionTimingMode.START_AT_PRODUCTION_READY,
                        "维修切换或已有清洗组合准备完成后正向首检，首检与生产共用首班上限");
            }
        }
        Date inspectionNotBeforeTime = Objects.nonNull(productionOccupationNotBeforeTime)
                ? productionOccupationNotBeforeTime : productionReadyTime;
        if (includedRepairReady != null) {
            inspectionNotBeforeTime = resolveLaterTime(inspectionNotBeforeTime, productionReadyTime);
        }
        inspectionNotBeforeTime = resolveLaterTime(inspectionNotBeforeTime, combinedReadyTime);
        FirstInspectionAllocationPlan allocationPlan = buildPlan(
                context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                shiftCapacity, remainingQty, scheduleType, machineCode,
                availableCapacityMap, decision.getTimingMode());
        CxEmbryoLhTime historicalSource = StructureSwitchSchedulingPolicy.resolveSource(context, sku);
        if (!context.isStructureSwitchSelectionProbe()
                && HistoricalStructureHandoffPolicy.isWaitingExempt(context, sku, machineCode)
                && Objects.nonNull(historicalSource) && Objects.nonNull(historicalSource.getEarliestLhTime())
                && Objects.nonNull(allocationPlan.getInspectionStartTime())
                && allocationPlan.getInspectionStartTime().before(historicalSource.getEarliestLhTime())) {
            // 同步冻结正向模式及完整分摊，不能只后移正式生产而保留供胚前的首检。
            Date historicalHardGate = resolveLaterTime(productionOccupationNotBeforeTime, combinedReadyTime);
            if (Objects.nonNull(productionReadyTime) && productionReadyTime.after(changeoverEndTime)) {
                historicalHardGate = resolveLaterTime(historicalHardGate, productionReadyTime);
            }
            inspectionNotBeforeTime = resolveLaterTime(historicalHardGate, historicalSource.getEarliestLhTime());
            decision = FirstInspectionTimingModeDecision.of(FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY,
                    "历史指定承接从真实供胚及其他硬门禁之后执行完整首检");
            allocationPlan = buildPlan(context, sku, shifts, changeoverEndTime, inspectionNotBeforeTime,
                    shiftCapacity, remainingQty, scheduleType, machineCode, availableCapacityMap, decision.getTimingMode());
        }
        // 盘点或维修预热可使倒推首检越过切换终点；冻结实际模式，不能按新班次反推旧区间。
        if (!isForwardTimingMode(decision.getTimingMode()) && allocationPlan.isValid()
                && allocationPlan.getInspectionEndTime() != null
                && allocationPlan.getInspectionEndTime().after(changeoverEndTime)) {
            decision = FirstInspectionTimingModeDecision.of(FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY,
                    "按实际占用下限正向执行完整首检，不重新换模");
        }
        Date formalProductionStartTime = isForwardTimingMode(decision.getTimingMode())
                        ? resolveLaterTime(
                        resolveLaterTime(productionReadyTime, changeoverEndTime),
                        allocationPlan.getInspectionEndTime())
                        : changeoverEndTime;
        LhShiftConfigVO formalProductionShift = FirstInspectionQtyUtil.resolveAttributionShift(
                shifts, formalProductionStartTime);
        return FirstInspectionTimelinePlan.of(
                allocationPlan, decision.getTimingMode(), decision.getModeReason(),
                changeoverStartTime, changeoverEndTime, productionReadyTime,
                formalProductionStartTime, formalProductionShift,
                FirstInspectionQtyUtil.resolveAttributionShift(
                        shifts, allocationPlan.getInspectionQty() > 0
                                ? allocationPlan.getInspectionStartTime() : formalProductionStartTime));
    }

    /**
     * 将早班的试制首检推至同一业务日中班，其他时刻交由原时间窗校验。
     *
     * @param shifts 完整排程班次
     * @param proposedStart 待核验的首检起点
     * @return 最早允许时刻，早班缺少对应中班时返回空
     */
    private static Date resolveTrialInspectionStart(List<LhShiftConfigVO> shifts, Date proposedStart) {
        LhShiftConfigVO shift = FirstInspectionQtyUtil.resolveAttributionShift(shifts, proposedStart);
        if (shift == null || !shift.isMorningShift()) {
            return proposedStart;
        }
        LhShiftConfigVO afternoon = FirstInspectionQtyUtil.resolveAfternoonShiftOnSameWorkDate(shifts, shift);
        return afternoon == null ? null : afternoon.getShiftStartDateTime();
    }

    /**
     * 判断首检是否按明确起点向后执行。
     *
     * @param timingMode 首检时间模式
     * @return true-从生产就绪或结构占用边界正向执行；false-包含在切换时长内倒推
     */
    private static boolean isForwardTimingMode(FirstInspectionTimingMode timingMode) {
        return FirstInspectionTimingMode.START_AT_PRODUCTION_READY == timingMode
                || FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY == timingMode;
    }

    /**
     * 解析旧布尔入口的兼容模式。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param scheduleType 排程类型
     * @param forwardFromProductionReadyTime 旧正向标识
     * @return 兼容模式
     */
    private static FirstInspectionTimingMode resolveCompatibilityTimingMode(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            String scheduleType,
            boolean forwardFromProductionReadyTime) {
        if (forwardFromProductionReadyTime) {
            return FirstInspectionTimingMode.START_AT_PRODUCTION_READY;
        }
        // 前日交替指定承接按正规排产方式解析，量试首检不再自动正向执行。
        if (Objects.nonNull(context) && context.isPreviousAlternateAfterMaterialSku(sku)) {
            return FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER;
        }
        if (FirstInspectionQtyUtil.isMassTrialQuantityFirstInspection(sku, scheduleType)) {
            return FirstInspectionTimingMode.START_AT_PRODUCTION_READY;
        }
        return FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER;
    }

    /**
     * 取两个时间的较晚值。
     *
     * @param first 第一个时间
     * @param second 第二个时间
     * @return 较晚时间；两个时间均为空时返回null
     */
    private static Date resolveLaterTime(Date first, Date second) {
        if (Objects.isNull(first)) {
            return second;
        }
        if (Objects.isNull(second)) {
            return first;
        }
        return first.after(second) ? first : second;
    }

    /**
     * 将分摊计划转换为班次首检占用量映射。
     *
     * @param plan 首检分摊计划
     * @return 班次索引到首检数量的有序映射
     */
    public static Map<Integer, Integer> toShiftQtyMap(FirstInspectionAllocationPlan plan) {
        Map<Integer, Integer> shiftQtyMap = new LinkedHashMap<Integer, Integer>(4);
        if (Objects.isNull(plan) || !plan.isValid()) {
            return shiftQtyMap;
        }
        for (FirstInspectionShiftAllocation allocation : plan.getQuantityAllocations()) {
            shiftQtyMap.put(allocation.getShift().getShiftIndex(), allocation.getQuantity());
        }
        return shiftQtyMap;
    }

    /**
     * 统一计件首检时长，供首检分摊和结构切换倒推使用，避免跨班两次计算采用不同精度。
     * @param inspectionQty 本次配置及剩余需求约束后的首检量
     * @param effectiveSeconds 实际计数班次的完整时长
     * @param shiftCapacity 当前运行态班产
     * @return 按秒向上取整的时长；无有效数量或容量时返回0，调用方拒绝时间轴
     */
    public static long resolveInspectionDurationSeconds(int inspectionQty, long effectiveSeconds, int shiftCapacity) {
        if (inspectionQty <= 0 || effectiveSeconds <= 0L || shiftCapacity <= 0) {
            return 0L;
        }
        return ceilDivide((long) inspectionQty * effectiveSeconds, shiftCapacity);
    }

    private static long ceilDivide(long dividend, long divisor) {
        return dividend / divisor + (dividend % divisor == 0L ? 0L : 1L);
    }
}
