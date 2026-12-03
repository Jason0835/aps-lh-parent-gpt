package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.CleaningTypeEnum;
import com.zlt.aps.lh.component.CapsuleReplacementRuleService;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.ChangeoverFirstShiftQuantityPolicy;
import com.zlt.aps.lh.engine.strategy.support.CleaningPlanRuntimeState;
import com.zlt.aps.lh.engine.strategy.support.ContinuationReplacementInspectionSupport;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchFirstShiftQuantityPolicy;
import com.zlt.aps.lh.engine.strategy.support.ContinuationMachineCapacitySupport;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.ResultDowntimeSummaryUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.ShiftProductionControlUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 以实际收尾取消的物理早班预约，为同日顺延的普通干冰试排早班。
 */
@Slf4j
@Component
public class FutureDryIceMorningPromotion {
    /**
     * 与续作共用的停机及日标准容量算法。
     */
    @Resource
    private ContinuationMachineCapacitySupport capacitySupport = new ContinuationMachineCapacitySupport();

    /**
     * 已兑现的胶囊更换容量约束。
     */
    @Resource
    private CapsuleReplacementRuleService capsuleService = new CapsuleReplacementRuleService();

    /**
     * 沿用正式落班的数量单位。
     */
    @Resource
    private TargetScheduleQtyResolver quantityResolver = new TargetScheduleQtyResolver();

    /**
     * 从归一来源识别原可排早班的事件，仅在同一物理事件所有运行侧试算成功后提交。
     *
     * @param context 已完成生产裁量的批次上下文
     */
    public void apply(LhScheduleContext context) {
        CleaningPlanRuntimeState runtime = context.getCleaningPlanRuntimeState();
        if (context.getScheduleDate() == null || runtime.getIndependentQuotaStartMap().isEmpty()
                || context.getScheduleResultList().isEmpty()) {
            return;
        }
        Map<Long, List<MachineCleaningWindowDTO>> events = runtime.getSourceWindowMap().values().stream()
                .flatMap(List::stream).filter(MachineCleaningOverlapUtil::isDryIceCleaning)
                .filter(source -> source.getSourcePlanId() != null && source.getCleanStartTime() != null
                        && source.getSourcePlanStartTime() != null)
                .filter(source -> LhScheduleTimeUtil.clearTime(source.getCleanStartTime()).after(context.getScheduleDate())
                        && LhScheduleTimeUtil.isMorningShift(context, source.getCleanStartTime()))
                .sorted(Comparator.comparing(MachineCleaningWindowDTO::getSourcePlanStartTime)
                        .thenComparing(MachineCleaningWindowDTO::getLhCode))
                .collect(Collectors.groupingBy(MachineCleaningWindowDTO::getSourcePlanId,
                        LinkedHashMap::new, Collectors.toList()));
        Map<String, Date> reservations = runtime.getIndependentQuotaStartMap();
        Map<Date, Deque<List<MachineCleaningWindowDTO>>> released = new HashMap<>();
        for (List<MachineCleaningWindowDTO> sides : events.values()) {
            if (sides.stream().allMatch(source -> Objects.equals(source.getCleanStartTime(),
                    reservations.get(LhCleaningRepairOverlapPolicy.sourceKey(source)))
                    && !LhCleaningRepairOverlapPolicy.hasRepairOverlap(context, source)
                    && CleaningDispositionResolver.resolve(context, source.getLhCode(), source).getDisposition()
                    == CleaningDispositionResolver.Disposition.ENDING_CANCELLED)) {
                released.computeIfAbsent(sides.get(0).getCleanStartTime(), key -> new ArrayDeque<>()).add(sides);
            }
        }
        if (released.isEmpty()) {
            return;
        }
        // 所有收尾事实先统一认定。即使没有候选试排成功，已取消的普通干冰也不再占预约。
        released.values().forEach(slots -> slots.forEach(sides -> sides.forEach(side ->
                reservations.remove(LhCleaningRepairOverlapPolicy.sourceKey(side)))));
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        for (List<MachineCleaningWindowDTO> sides : events.values()) {
            Deque<List<MachineCleaningWindowDTO>> slots = released.get(sides.get(0).getCleanStartTime());
            if (slots == null || slots.isEmpty()) {
                continue;
            }
            List<Runnable> changes = new ArrayList<>(sides.size());
            Map<String, List<Integer>> pairedTransfers = new HashMap<>();
            for (MachineCleaningWindowDTO source : sides) {
                Runnable change = trial(context, source, shifts, pairedTransfers);
                if (change == null) {
                    break;
                }
                changes.add(change);
            }
            // 整机生产按两侧同步扣量；两侧均能试排也要核对同料同状态的搬量一致。
            boolean pairedQuantitiesMatch = pairedTransfers.values().stream()
                    .allMatch(amounts -> amounts.size() == 2 && amounts.get(0).equals(amounts.get(1)));
            if (changes.size() == sides.size() && pairedQuantitiesMatch) {
                List<MachineCleaningWindowDTO> donor = slots.removeFirst();
                changes.forEach(Runnable::run);
                log.info("未来干冰收尾释放早班并补位, 工厂={}, 批次={}, 取消来源={}, 取消机台={}, "
                                + "补位来源={}, 补位机台={}, 清洗开始={}", context.getFactoryCode(), context.getBatchNo(),
                        donor.get(0).getSourcePlanId(), donor.get(0).getLhCode(), sides.get(0).getSourcePlanId(),
                        sides.get(0).getLhCode(), LhScheduleTimeUtil.formatDateTime(sides.get(0).getCleanStartTime()));
            }
        }
    }

    /**
     * 验证目标运行侧的原预约、两班占用和真实产能，并暂存守恒的班次调整。
     *
     * @param context 本批已提交结果
     * @param source 初始化保留的原早班窗口
     * @param shifts 正式班次日历
     * @param pairedTransfers 本次整机试算的各侧搬量
     * @return 全部物理侧确认后执行的提交，无法维持原生产或交接约束时为空
     */
    private Runnable trial(LhScheduleContext context, MachineCleaningWindowDTO source, List<LhShiftConfigVO> shifts,
            Map<String, List<Integer>> pairedTransfers) {
        String machine = source.getLhCode();
        String key = LhCleaningRepairOverlapPolicy.sourceKey(source);
        Date start = source.getCleanStartTime();
        Date afternoon = LhScheduleTimeUtil.getAfternoonShiftStart(context, start);
        Map<String, Date> reservations = context.getCleaningPlanRuntimeState().getIndependentQuotaStartMap();
        MachineScheduleDTO equipment = context.getMachineScheduleMap().get(machine);
        if (!afternoon.equals(reservations.get(key)) || equipment == null || source.getReadyTime() == null
                || source.getReadyTime().after(afternoon)
                || MachineCleaningOverlapUtil.hasOtherDowntimeOverlap(context, machine, source)) {
            return null;
        }
        MachineCleaningWindowDTO previous = equipment.getCleaningWindowList().stream()
                .filter(window -> source.getSourcePlanId().equals(window.getSourcePlanId())
                        && afternoon.equals(window.getCleanStartTime())).findFirst().orElse(null);
        if (previous == null || MachineCleaningOverlapUtil.hasOtherDowntimeOverlap(context, machine, previous)
                || !independent(context, previous) || !independent(context, source)) {
            return null;
        }
        LhShiftConfigVO early = shifts.stream().filter(s -> start.equals(s.getShiftStartDateTime()))
                .findFirst().orElse(null);
        LhShiftConfigVO middle = shifts.stream().filter(s -> afternoon.equals(s.getShiftStartDateTime()))
                .findFirst().orElse(null);
        if (early == null || middle == null || !Objects.equals(early.getWorkDate(), middle.getWorkDate())
                || !afternoon.equals(early.getShiftEndDateTime()) || previous.getReadyTime() == null
                || previous.getReadyTime().after(middle.getShiftEndDateTime())) {
            return null;
        }
        Runnable production = trialProduction(context, source, early, middle, shifts, pairedTransfers);
        if (production == null) {
            log.info("干冰早班补位试排保留中班, 工厂={}, 批次={}, 机台={}, 来源={}, 原预约={}, "
                            + "试排早班={}, 原因=无法在已提交占用及班产内完成同日守恒调整",
                    context.getFactoryCode(), context.getBatchNo(), machine, source.getSourcePlanId(),
                    LhScheduleTimeUtil.formatDateTime(afternoon), LhScheduleTimeUtil.formatDateTime(start));
            return null;
        }
        return () -> {
            production.run();
            LhCleaningPlanResolver.updateDryIceMachineWindow(context, source, true);
            reservations.put(key, start);
            // 清洗摘要按机台回填，后料行也可能带有原中班摘要；收尾及换模取消的窗口继续过滤。
            List<MachineCleaningWindowDTO> effective = CleaningDispositionResolver.resolveEffectiveWindows(
                    context, machine, equipment.getCleaningWindowList()).stream()
                    .filter(window -> !window.isOffMachineCleaning()).collect(Collectors.toList());
            context.getScheduleResultList().stream()
                    .filter(row -> CleaningDispositionResolver.coversMachineSide(row.getLhMachineCode(), machine))
                    .filter(row -> row.getCleaningStartTime() != null || quantity(row, early.getShiftIndex()) > 0
                            || quantity(row, middle.getShiftIndex()) > 0 || ShiftFieldUtil.hasShiftAnalysis(
                                    row, early.getShiftIndex(), CleaningTypeEnum.DRY_ICE.getDescription()))
                    .forEach(row -> ResultDowntimeSummaryUtil.refreshCancelledCleaningSummary(
                            row, effective, Collections.singletonList(previous), shifts));
        };
    }

    /**
     * 对两班实际承接的生产结果试算日内搬量，保留已确认的首检、模具占用和后料交接边界。
     *
     * @param context 已完成裁量的批次上下文
     * @param source 拟采用的早班窗口
     * @param early 同日早班
     * @param middle 同日中班
     * @param shifts 排程窗口班次
     * @param pairedTransfers 本次整机试算的各侧搬量
     * @return 已验证的提交动作，存在冲突时为空
     */
    private Runnable trialProduction(LhScheduleContext context, MachineCleaningWindowDTO source,
            LhShiftConfigVO early, LhShiftConfigVO middle, List<LhShiftConfigVO> shifts,
            Map<String, List<Integer>> pairedTransfers) {
        Date start = early.getShiftStartDateTime();
        Date afternoon = middle.getShiftStartDateTime();
        String machine = source.getLhCode();
        int first = early.getShiftIndex();
        int second = middle.getShiftIndex();
        List<LhScheduleResult> occupants = context.getScheduleResultList().stream()
                .filter(row -> CleaningDispositionResolver.coversMachineSide(row.getLhMachineCode(), machine))
                .filter(row -> quantity(row, first) > 0 || quantity(row, second) > 0
                        || row.getMouldChangeStartTime() != null && !row.getMouldChangeStartTime().before(start)
                        && row.getMouldChangeStartTime().before(middle.getShiftEndDateTime()))
                .collect(Collectors.toList());
        // 两班没有生产时，只有已提交的同一来源结果确实跨越整个时段才有在机依据。
        if (occupants.isEmpty()) {
            LhScheduleResult held = context.getScheduleResultList().stream()
                    .filter(row -> machine.equals(row.getLhMachineCode())
                            && Objects.equals(source.getSourceMaterialCode(), row.getMaterialCode())
                            && Objects.equals(source.getSourceProductStatus(), row.getProductStatus()))
                    .filter(row -> ShiftFieldUtil.resolveFirstPlannedShiftIndex(row) > 0
                            && ShiftFieldUtil.resolveFirstPlannedShiftIndex(row) < first
                            && ShiftFieldUtil.resolveLastPlannedShiftIndex(row) > second)
                    .findFirst().orElse(null);
            return held == null ? null : () -> ShiftFieldUtil.appendShiftAnalysis(held, first,
                    CleaningTypeEnum.DRY_ICE.getDescription());
        }
        // 跨物料交接、残班开产或缺少实际在机证据时，保留已兑现的交替时间。
        if (occupants.size() != 1) {
            return null;
        }
        LhScheduleResult row = occupants.get(0);
        if (!machine.equals(row.getLhMachineCode()) || row.getLhTime() == null || row.getLhTime() <= 0
                || row.getSingleMouldShiftQty() == null || row.getMouldQty() == null || row.getMouldQty() <= 0
                || !start.equals(ShiftFieldUtil.getShiftStartTime(row, first))
                || !afternoon.equals(ShiftFieldUtil.getShiftStartTime(row, second))
                || row.getSpecEndTime() == null || row.getSpecEndTime().before(afternoon)
                || row.getMouldChangeStartTime() != null && !row.getMouldChangeStartTime().before(start)) {
            return null;
        }
        List<MachineCleaningWindowDTO> windows = new ArrayList<>(
                capacitySupport.resolveEffectiveCleaningWindowList(context, row,
                        capacitySupport.resolveFirstPlannedShiftStartTime(row)));
        if (!windows.removeIf(w -> source.getSourcePlanId().equals(w.getSourcePlanId()))) {
            return null;
        }
        windows.add(source);
        List<MachineMaintenanceWindowDTO> maintenance = capacitySupport.resolveMachineMaintenanceWindowList(context, machine);
        Map<Integer, Integer> limits = capacitySupport.calculateDailyStandardShiftCapacityMap(context, row, shifts,
                capacitySupport.resolveFirstPlannedShiftStartTime(row), row.getSingleMouldShiftQty(), row.getLhTime(),
                row.getMouldQty(), windows, maintenance, "干冰早班补位试排");
        int earlyLimit = capsuleService.resolveReplacementShiftCapacityUpperLimit(context, row, early,
                limits.getOrDefault(first, 0));
        int middleLimit = capsuleService.resolveReplacementShiftCapacityUpperLimit(context, row, middle,
                limits.getOrDefault(second, 0));
        int originalEarly = quantity(row, first);
        int multiple = quantityResolver.resolveAllocationMultiple(context, row, row.getMouldQty());
        int availableEarly = Math.min(originalEarly, earlyLimit);
        // 转移整模数量，同物料两班总量及已经消费的业务日账本维持一致。
        int earlyQty = availableEarly - availableEarly % multiple;
        int middleQty = quantity(row, second) + originalEarly - earlyQty;
        if (middleQty > middleLimit || middleQty <= 0
                || earlyQty == 0 && ShiftFieldUtil.resolveFirstPlannedShiftIndex(row) == first
                || middleQty != ChangeoverFirstShiftQuantityPolicy.capTotal(context, row, middle, middleQty)
                || earlyQty != originalEarly && (hasFixedEvent(context, row, early) || hasFixedEvent(context, row, middle))) {
            return null;
        }
        Date earlyEnd = trialEnd(context, row, early, windows, maintenance, earlyQty, earlyLimit);
        Date middleEnd = trialEnd(context, row, middle, windows, maintenance, middleQty, middleLimit);
        if (earlyQty > 0 && earlyEnd == null || middleEnd == null || ShiftFieldUtil.getShiftEndTime(row, first) == null
                || ShiftFieldUtil.getShiftEndTime(row, second) == null
                || earlyEnd != null && earlyEnd.after(ShiftFieldUtil.getShiftEndTime(row, first))
                || middleEnd.after(ShiftFieldUtil.getShiftEndTime(row, second)) || middleEnd.after(row.getSpecEndTime())
                || ShiftFieldUtil.resolveLastPlannedShiftIndex(row) == second
                && !middleEnd.equals(ShiftFieldUtil.getShiftEndTime(row, second))) {
            return null;
        }
        if (earlyQty != originalEarly && LhSingleControlMachineUtil.isSingleMouldMachine(machine)
                && LhSingleControlMachineUtil.isWholeMachineGranularityResult(context, row)) {
            String materialStatus = MonthPlanDateResolver.buildMaterialStatusKey(row.getMaterialCode(), row.getProductStatus());
            pairedTransfers.computeIfAbsent(materialStatus, ignored -> new ArrayList<>()).add(originalEarly - earlyQty);
        }
        return () -> {
            ShiftFieldUtil.setShiftPlanQty(row, first, earlyQty, earlyQty == 0 ? null : start, earlyEnd);
            ShiftFieldUtil.setShiftPlanQty(row, second, middleQty, afternoon, middleEnd);
            ShiftFieldUtil.appendShiftAnalysis(row, first, CleaningTypeEnum.DRY_ICE.getDescription());
            log.info("干冰提前至早班, 工厂={}, 批次={}, 机台={}, 物料={}, 状态={}, 来源={}, 早班量={}, 中班量={}",
                    context.getFactoryCode(), context.getBatchNo(), machine, row.getMaterialCode(),
                    row.getProductStatus(), source.getSourcePlanId(), earlyQty, middleQty);
        };
    }

    /**
     * 核对试排班次的有效生产时间与截止边界。
     *
     * @param context 本批上下文
     * @param row 当前生产结果
     * @param shift 试排班次
     * @param windows 调整后的清洗窗口
     * @param maintenance 有效维护及准备窗口
     * @param quantity 本班试排量
     * @param limit 本班实际容量
     * @return 本班完工时间；时间管控或维护组合冲突时为空
     */
    private Date trialEnd(LhScheduleContext context, LhScheduleResult row, LhShiftConfigVO shift,
            List<MachineCleaningWindowDTO> windows, List<MachineMaintenanceWindowDTO> maintenance,
            int quantity, int limit) {
        Date start = shift.getShiftStartDateTime();
        if (ShiftCapacityResolverUtil.findContinuationRecoveryWindow(maintenance, windows, row.getLhMachineCode(),
                shift, row.getScheduleType(), row.getNormalProductionStartTime()) != null) {
            return null;
        }
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(context, shift, start);
        if (!control.isCanSchedule() || !start.equals(control.getEffectiveStartTime())) {
            return null;
        }
        Date end = ShiftCapacityResolverUtil.resolveShiftPlanEndTime(context.getDevicePlanShutList(), windows,
                maintenance, row.getLhMachineCode(), start, control.getEffectiveEndTime(), quantity, limit,
                context, row, shift);
        return end != null && end.after(start) && !end.after(control.getEffectiveEndTime()) ? end : null;
    }

    /**
     * 判断本班是否含有不能随清洗一起搬动的定量或定时事件。
     *
     * @param context 已确认的首检及胶囊占用
     * @param row 参与搬量的实际物料
     * @param shift 受影响班次
     * @return 已绑定实际事件时为真
     */
    private boolean hasFixedEvent(LhScheduleContext context, LhScheduleResult row, LhShiftConfigVO shift) {
        return ChangeoverFirstShiftQuantityPolicy.isLimited(row, shift)
                || StructureSwitchFirstShiftQuantityPolicy.isLimited(context, row, shift)
                || ContinuationReplacementInspectionSupport.isReplacementInspectionShift(context, row, shift)
                || ShiftFieldUtil.hasShiftAnalysis(row, shift.getShiftIndex(),
                        CapsuleReplacementRuleService.CAPSULE_REPLACEMENT_ANALYSIS);
    }

    /**
     * 核对该运行侧是否仍为独立清洗。
     *
     * @param context 已提交结果
     * @param window 待裁决窗口
     * @return 实际独立执行时为真
     */
    private boolean independent(LhScheduleContext context, MachineCleaningWindowDTO window) {
        return CleaningDispositionResolver.resolve(context, window.getLhCode(), window).getDisposition()
                == CleaningDispositionResolver.Disposition.INDEPENDENT;
    }

    /**
     * 读取班次正量，空班按零计。
     *
     * @param row 生产结果
     * @param index 班次序号
     * @return 已排量
     */
    private int quantity(LhScheduleResult row, int index) {
        Integer qty = ShiftFieldUtil.getShiftPlanQty(row, index);
        return qty == null ? 0 : qty;
    }
}
