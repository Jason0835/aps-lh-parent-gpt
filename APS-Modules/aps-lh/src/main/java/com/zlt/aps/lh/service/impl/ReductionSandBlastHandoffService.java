package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.OffMachineDecision;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.TimedMachineOffRequest;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 在既有续作、历史及共模排产顺序内验证喷砂降模交接，只有同侧原模异料正量才确认。
 *
 * @author APS
 * @date 2026/11/29
 */
@Slf4j
@Service
public class ReductionSandBlastHandoffService {

    /**
     * 从续作前保存可恢复的基线。每轮只淘汰未兑现的物理机台，保留其他组合重新竞争的资格。
     *
     * @param context 续作输入及资源账本
     * @param stage 从续作到普通换活字块结束的原排产阶段，接收允许尝试的物理机台
     */
    public void execute(LhScheduleContext context, Consumer<Set<String>> stage) {
        Set<String> machines = context.getMachineScheduleMap().values().stream()
                .filter(machine -> machine.getCleaningWindowList().stream().anyMatch(MachineCleaningOverlapUtil::isSandBlastCleaning))
                .map(machine -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (machines.isEmpty()) {
            stage.accept(Collections.emptySet());
            return;
        }
        SprayMouldTransferStageSnapshot snapshot = new SprayMouldTransferStageSnapshot(context);
        while (true) {
            Set<String> rejected = new LinkedHashSet<>();
            try {
                stage.accept(machines);
                context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows().forEach((side, window) -> {
                    if (!this.hasCommittedHandoff(context, side, window)) {
                        rejected.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(side));
                    }
                });
                if (rejected.isEmpty()) {
                    // 保留已兑现来源供保存前重算同一物理交接节点。
                    return;
                }
            } catch (RuntimeException | Error failure) {
                snapshot.restore(context);
                throw failure;
            }
            snapshot.restore(context);
            machines.removeAll(rejected);
            String detail = "工厂=" + context.getFactoryCode() + "，批次=" + context.getBatchNo()
                    + "，机台=" + rejected + "，未在喷砂节点形成完整原模异料正量换活字块，恢复前料及资源";
            log.info("降模喷砂联合交接回滚，{}", detail);
            PriorityTraceLogHelper.appendProcessLog(context, "降模喷砂联合交接回滚", detail);
        }
    }

    /**
     * 为普通降模或指定交接请求登记喷砂来源。历史指定换块只共享本轮已保留的同侧原模喷砂。
     *
     * @param context 已完成降模选机、尚未统一扣账的批次
     * @param allowed 本轮仍可尝试的物理机台
     */
    public void prepare(LhScheduleContext context, Set<String> allowed) {
        context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows().clear();
        for (TimedMachineOffRequest request : context.getTimedMachineOffRequests()) {
            request.getDeferredSandBlastWindows().clear();
            request.getHistoricalSandBlastWindows().clear();
            request.setProductionDeadline(null);
            if (request.getDesignatedHandoffShift() != null && !request.hasMonthlyHandoffAllocation()) {
                this.prepareDesignatedHandoff(context, request);
                continue;
            }
            // 月量接管历史交接后，仍按实际提前生产日登记同侧喷砂的硬截止。
            if (request.isReleasedOnCompletion()
                    || request.getSourceSku().isStrictTargetQty()
                    || request.getProfile().getOriginals().stream().map(LhScheduleResult::getLhMachineCode)
                    .map(context.getMachineScheduleMap()::get).filter(Objects::nonNull)
                    .noneMatch(machine -> !machine.getCleaningWindowList().isEmpty())
                    || request.getProfile().getOriginals().stream().anyMatch(row ->
                    context.getContinuationSurplusEndingAllocatedResults().contains(row)
                    || context.getContinuationRemainderFinishGroups().stream()
                    .anyMatch(group -> group.getParticipatingResults().contains(row)))) {
                continue;
            }
            boolean hasHistory = request.getProfile().getOriginals().stream().anyMatch(row ->
                    context.getPreviousAlternateReleaseEventMap().containsKey(row.getLhMachineCode()));
            for (LhScheduleResult row : request.getProfile().getOriginals()) {
                String side = row.getLhMachineCode();
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(side);
                if (machine == null || machine.getCleaningWindowList().isEmpty()
                        || context.getContinuationSandBlastWindowMap().containsKey(side)
                        || context.isContinuousStopHoldMachine(side)) {
                    continue;
                }
                PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(side);
                if (hasHistory && (event == null || event.isBeforeMaterialNotScheduled()
                        || event.isRemainderFinishDeferred() || event.isSingleMouldReplacement()
                        || !Objects.equals(event.getMaterialCode(), row.getMaterialCode())
                        || !Objects.equals(event.getProductStatus(), row.getProductStatus()))) {
                    continue;
                }
                if (!hasHistory && !context.getReducedContinuationMachineBeforeSkuMap()
                        .getOrDefault(side, Collections.emptyMap()).containsKey(row.getMaterialCode())) {
                    continue;
                }
                boolean ordinaryCandidate = !hasHistory
                        && allowed.contains(LhSingleControlMachineUtil.resolvePhysicalMachineCode(side));
                for (MachineCleaningWindowDTO window : machine.getCleaningWindowList()) {
                    if (MachineCleaningOverlapUtil.isInPlaceSandBlast(window)) {
                        this.registerHandoffWindow(context, request, side, window, event, ordinaryCandidate);
                    }
                }
            }
        }
    }

    /**
     * 为固定交接班初登记可与换块共用的喷砂来源。已分配的前料数量仍由原机组控制。
     *
     * @param context 已保留历史换块所用原模及喷砂来源的上下文
     * @param request 已确定指定交接班次的时间下机请求
     */
    private void prepareDesignatedHandoff(LhScheduleContext context, TimedMachineOffRequest request) {
        Date handoff = request.getDesignatedHandoffShift().getShiftStartDateTime();
        for (LhScheduleResult row : request.getProfile().getOriginals()) {
            String side = row.getLhMachineCode();
            MachineCleaningWindowDTO window = context.getCleaningPlanRuntimeState()
                    .getRetainedTypeBlockSandBlasts().get(side);
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(side);
            if (event != null && MachineCleaningOverlapUtil.isInPlaceSandBlast(window)
                    && window.getCleanStartTime().equals(handoff) && handoff.equals(event.getPlannedShiftStartTime())
                    && Objects.equals(event.getMaterialCode(), row.getMaterialCode())
                    && Objects.equals(event.getProductStatus(), row.getProductStatus())
                    && CleaningDispositionResolver.resolve(context, side, window).getDisposition()
                    == CleaningDispositionResolver.Disposition.INDEPENDENT) {
                request.getHistoricalSandBlastWindows().put(side, window);
                log.info("指定交机登记并行喷砂候选, 工厂={}, 批次={}, 机台={}, 历史计划={}, 停机计划={}, 指定班初={}",
                        context.getFactoryCode(), context.getBatchNo(), side, event.getPlan().getId(),
                        window.getSourcePlanId(), LhScheduleTimeUtil.formatDateTime(handoff));
            }
        }
    }

    /**
     * 登记需求日的优先喷砂节点，或保存次日可在正常选班时使用的喷砂班初。
     *
     * @param context 当前排程窗口和清洗处置
     * @param request 已选降模请求
     * @param side 在机模具所在运行侧
     * @param window 同侧在机喷砂来源
     * @param event 有效历史前后料指令，普通降模时为空
     * @param ordinaryCandidate 本机能否参与普通降模的联合尝试
     */
    private void registerHandoffWindow(LhScheduleContext context, TimedMachineOffRequest request,
            String side, MachineCleaningWindowDTO window, PreviousAlternatePlanReleaseEvent event, boolean ordinaryCandidate) {
        Date start = window.getCleanStartTime();
        LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(), start);
        if (shift == null) {
            return;
        }
        LocalDate workDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate releaseDate = request.hasMonthlyHandoffAllocation()
                ? request.getEarlyProductionDate() : request.getStartDate();
        boolean sameDay = releaseDate.equals(workDate);
        if (!sameDay && !(releaseDate.plusDays(1).equals(workDate)
                && start.equals(shift.getShiftStartDateTime()))) {
            return;
        }
        if (CleaningDispositionResolver.resolve(context, side, window).getDisposition()
                != CleaningDispositionResolver.Disposition.INDEPENDENT) {
            return;
        }
        if (sameDay) {
            Date deadline = start;
            if (event != null && event.getPlannedShiftStartTime() != null && event.getPlannedShiftStartTime().before(start)
                    && workDate.equals(event.getPlannedShiftStartTime().toInstant().atZone(ZoneId.systemDefault()).toLocalDate())) {
                deadline = event.getPlannedShiftStartTime();
            }
            request.setProductionDeadline(request.limitProductionTime(deadline));
        }
        if (!shift.isAllowMouldChange() || !(shift.isMorningShift() || shift.isAfternoonShift())) {
            return;
        }
        if (event != null) {
            // 历史路径只共享阶段已预留的同侧来源。后料未兑现时，外层快照恢复并重新登记。
            MachineCleaningWindowDTO retained = context.getCleaningPlanRuntimeState().getRetainedTypeBlockSandBlasts().get(side);
            if (retained != null && window.getSourcePlanId().equals(retained.getSourcePlanId())
                    && start.equals(retained.getCleanStartTime())) {
                request.getHistoricalSandBlastWindows().put(side, window);
            }
            return;
        }
        if (!ordinaryCandidate || MachineCleaningOverlapUtil.hasOtherDowntimeOverlap(context, side, window)) {
            return;
        }
        if (sameDay) {
            context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows().merge(side, window,
                    (first, next) -> first.getCleanStartTime().after(next.getCleanStartTime()) ? next : first);
        } else {
            // 候选仅随本次请求读取，原日已有合法交接时无需重跑整个续作阶段。
            request.getDeferredSandBlastWindows().computeIfAbsent(start, key -> new LinkedHashMap<>())
                    .putIfAbsent(side, window);
        }
    }

    /**
     * 按前料实际释放、真实动作时刻及模具全集确认正量承接。
     *
     * @param context 已完成正常换活字块的批次
     * @param side 候选运行侧
     * @param window 本轮保留在机的喷砂来源
     * @return 是否形成可提交的组合
     */
    private boolean hasCommittedHandoff(LhScheduleContext context, String side, MachineCleaningWindowDTO window) {
        Date start = window.getCleanStartTime();
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(side);
        if (machine == null || machine.getCleaningWindowList().stream().noneMatch(current ->
                MachineCleaningOverlapUtil.isInPlaceSandBlast(current) && window.getSourcePlanId().equals(current.getSourcePlanId())
                        && start.equals(current.getCleanStartTime()))) {
            return false;
        }
        for (Map.Entry<LhScheduleResult, OffMachineDecision> entry : context.getTimedMachineOffDecisionMap().entrySet()) {
            LhScheduleResult before = entry.getKey();
            if (!side.equals(before.getLhMachineCode()) || !start.equals(entry.getValue().getRuleOffMachineTime())
                    || !start.equals(entry.getValue().getOccupancyEndTime())) {
                continue;
            }
            // 最终扣账可能裁掉预演中的前料。次日联合动作必须有本侧真实生产完工依据。
            if (ShiftFieldUtil.resolveScheduledQty(before) <= 0 && context.getTimedMachineOffRequests().stream()
                    .anyMatch(request -> request.getDeferredSandBlastWindows()
                            .getOrDefault(start, Collections.emptyMap()).containsKey(side))) {
                return false;
            }
            LhScheduleResult matched = context.getScheduleResultList().stream().filter(after -> side.equals(after.getLhMachineCode())
                    && !Objects.equals(before.getMaterialCode(), after.getMaterialCode())
                    && "1".equals(after.getIsChangeMould()) && "1".equals(after.getIsTypeBlock())
                    && start.equals(after.getMouldChangeStartTime())
                    && LhMouldCodeUtil.isSameMouldCodeSet(before.getMouldCode(), after.getMouldCode())
                    && ShiftFieldUtil.resolveScheduledQty(after) > 0).findFirst().orElse(null);
            if (matched == null || CleaningDispositionResolver.resolve(context, side, window).getDisposition()
                    != CleaningDispositionResolver.Disposition.INDEPENDENT) {
                return false;
            }
            String detail = "工厂=" + context.getFactoryCode() + "，批次=" + context.getBatchNo()
                    + "，机台=" + side + "，喷砂来源=" + window.getSourcePlanId() + "，交接="
                    + LhScheduleTimeUtil.formatDateTime(start) + "，前料=" + before.getMaterialCode()
                    + "，后料=" + matched.getMaterialCode() + "，状态=" + matched.getProductStatus()
                    + "，后料数量=" + ShiftFieldUtil.resolveScheduledQty(matched);
            PriorityTraceLogHelper.appendProcessLog(context, "降模喷砂原模换活字块", detail);
            return true;
        }
        return false;
    }
}
