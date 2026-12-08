package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateActionPlan;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.HistoricalMouldCleaningTransferSupport;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 历史正规换模与喷砂重叠时的时间下机联合尝试，实际后料提交前不永久取消清洗。
 *
 * @author APS
 * @date 2026/10/18
 */
@Service
public class TimedMachineOffCleaningHandoffService {

    /**
     * 在原排产阶段内验证提前交接，未形成指定正规换模时整体恢复，再按原规则执行一次。
     * 仅在喷砂开始前或同刻接管机台，避免改变冻结画像中节点以前的真实生产量。
     *
     * @param context 数量尚未最终扣账的本批上下文
     * @param handoffPhase 原时间下机、数量扣账、设备复评和历史承接阶段
     */
    public void execute(LhScheduleContext context, Runnable handoffPhase) {
        Map<String, Long> designatedSources = new LinkedHashMap<>();
        Map<String, Date> candidates = this.resolveCandidates(context, designatedSources);
        if (candidates.isEmpty()) {
            handoffPhase.run();
            return;
        }
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getContinuousSkuList());
        sources.addAll(context.getNewSpecSkuList());
        sources.addAll(context.getPreviousAlternateNewSpecCandidates());
        sources.addAll(context.getScheduleResultSourceSkuMap().values());
        TimedMachineOffPreviewSnapshot snapshot = new TimedMachineOffPreviewSnapshot(context, sources);
        Map<String, Date> previousCandidates = context.getTimedMachineOffCleaningCandidateMap();
        Map<String, Long> previousSources = context.getDesignatedHandoffCleaningSources();
        Map<String, List<MachineCleaningWindowDTO>> coveredWindows = new LinkedHashMap<>();
        candidates.forEach((machineCode, changeStart) -> coveredWindows.put(machineCode,
                context.getMachineScheduleMap().get(machineCode).getCleaningWindowList().stream()
                        .filter(window -> CleaningDispositionResolver.isPendingSandBlastCovered(
                                context, window, changeStart))
                        .filter(window -> !designatedSources.containsKey(machineCode)
                                || designatedSources.get(machineCode).equals(window.getSourcePlanId()))
                        .collect(Collectors.toList())));
        boolean completed = false;
        List<String> unconfirmed = new ArrayList<>();
        context.setTimedMachineOffCleaningCandidateMap(candidates);
        context.setDesignatedHandoffCleaningSources(designatedSources);
        try {
            handoffPhase.run();
            candidates.forEach((machineCode, changeStart) -> {
                if (this.wasCandidateUsed(context, machineCode, changeStart)) {
                    if (this.isCommitted(context, machineCode, changeStart, coveredWindows.get(machineCode))) {
                        context.getTimedMachineOffCleaningConfirmedMap().put(machineCode, changeStart);
                    } else {
                        unconfirmed.add(machineCode);
                    }
                }
            });
            completed = true;
        } finally {
            context.setTimedMachineOffCleaningCandidateMap(previousCandidates);
            context.setDesignatedHandoffCleaningSources(previousSources);
            // 异常必须恢复并原样传播，不能把部分扣账或候选释放当作正式事实。
            if (!completed) {
                snapshot.restore(context);
            }
        }
        if (!unconfirmed.isEmpty()) {
            snapshot.restore(context);
            PriorityTraceLogHelper.appendProcessLog(context, "喷砂重叠换模联合尝试恢复",
                    "工厂=" + context.getFactoryCode() + ", 批次=" + context.getBatchNo()
                            + ", 机台=" + unconfirmed + ", 指定旧模喷砂来源=" + designatedSources
                            + ", 原因=指定换模或关联喷砂处置未兑现，已恢复阶段状态并沿原规则计算");
            handoffPhase.run();
            return;
        }
        PriorityTraceLogHelper.appendProcessLog(context, "喷砂重叠换模联合尝试确认",
                "工厂=" + context.getFactoryCode() + ", 批次=" + context.getBatchNo()
                        + ", 候选节点=" + candidates + ", 指定旧模喷砂来源=" + designatedSources
                        + ", 结论=实际使用的候选均已落实指定正规换模，清洗按正式结果统一处置");
    }

    /**
     * 从已选降模请求和合格历史事件取得精确候选，不新增机台或改变普通下机排序。
     *
     * @param context 降模请求及已冻结历史动作
     * @param designatedSources 记录指定班次试排仅可放行的停机计划
     * @return 允许联合尝试的运行侧机台与历史节点
     */
    private Map<String, Date> resolveCandidates(LhScheduleContext context, Map<String, Long> designatedSources) {
        Map<String, Date> candidates = new LinkedHashMap<>();
        context.getTimedMachineOffRequests().stream()
                .filter(request -> request.getDesignatedHandoffShift() != null
                        || !request.getSourceSku().isStrictTargetQty())
                .forEach(request -> request.getProfile().getOriginals().forEach(result -> {
                    String machineCode = result.getLhMachineCode();
                    PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
                    MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
                    // 普通降模仍用原准入。已控量的前料仅在明确指定班次、精确旧模来源时试排。
                    boolean allocated = request.getSourceSku().isStrictTargetQty()
                            || context.getContinuationSurplusEndingAllocatedResults().contains(result);
                    if ((allocated && request.getDesignatedHandoffShift() == null)
                            || machine == null || machine.getCleaningWindowList().isEmpty()
                            || context.getContinuationRemainderFinishGroups().stream()
                            .anyMatch(group -> group.getParticipatingResults().contains(result))
                            || Objects.isNull(event) || Objects.isNull(event.getOfflineTime())
                            || event.isRemainderFinishDeferred() || event.isSingleMouldReplacement()
                            || event.resolveProductionRole()
                            != PreviousAlternatePlanReleaseEvent.ProductionRole.BEFORE_MATERIAL_PRODUCTION
                            || !StringUtils.equals(event.getMaterialCode(), result.getMaterialCode())
                            || !StringUtils.equals(event.getProductStatus(), result.getProductStatus())
                            || !MouldChangeTypeEnum.REGULAR.getCode().equals(
                                    PreviousAlternateActionPlan.resolve(context, event).getChangeMouldType())) {
                        return;
                    }
                    Date changeStart = event.getOfflineTime();
                    if (allocated && !changeStart.equals(request.getDesignatedHandoffShift().getShiftStartDateTime())) {
                        return;
                    }
                    machine.getCleaningWindowList().stream()
                            .filter(window -> CleaningDispositionResolver.isPendingSandBlastCovered(
                                    context, window, changeStart))
                            .filter(window -> !allocated
                                    || this.matchesDesignatedSource(context, event, machine, window))
                            .filter(window -> CleaningDispositionResolver.resolve(context, machineCode, window)
                                    .getDisposition() == CleaningDispositionResolver.Disposition.INDEPENDENT)
                            .findFirst().ifPresent(window -> {
                                candidates.put(machineCode, changeStart);
                                if (allocated) {
                                    designatedSources.put(machineCode, window.getSourcePlanId());
                                }
                            });
                }));
        return candidates;
    }

    /**
     * 仅为历史换料对应的在机整组旧模尝试离机，保留其他清洗和收尾的物理约束。
     *
     * @param context 当前批次的在机与离机事实
     * @param event 已冻结的历史换料
     * @param machine 指定运行侧
     * @param window 与交接节点相交的喷砂来源
     * @return 来源主键、前料状态及完整原模一致且尚未离机时返回真
     */
    private boolean matchesDesignatedSource(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event,
            MachineScheduleDTO machine, MachineCleaningWindowDTO window) {
        return window.getSourcePlanId() != null && window.getHistoricalSourceChangePlanId() != null
                && window.getHistoricalSourceChangePlanId().equals(event.getPlan().getId())
                && StringUtils.equals(window.getSourceMaterialCode(), event.getMaterialCode())
                && StringUtils.equals(window.getSourceProductStatus(), event.getProductStatus())
                && event.getOriginalMouldCodes().size() == ShiftCapacityResolverUtil.resolveMachineMouldQty(machine)
                && event.getOriginalMouldCodes().equals(LhMouldCodeUtil.splitMouldCode(window.getMouldCode()))
                && !HistoricalMouldCleaningTransferSupport.isDetached(context, window);
    }

    /**
     * 判断正式时间决策是否实际使用联合尝试的精确节点。
     *
     * @param context 本轮阶段执行后的决策
     * @param machineCode 运行侧机台
     * @param changeStart 联合候选节点
     * @return 本机规则及物理释放均在该节点时为 true
     */
    private boolean wasCandidateUsed(LhScheduleContext context, String machineCode, Date changeStart) {
        return context.getTimedMachineOffDecisionMap().entrySet().stream()
                .filter(entry -> StringUtils.equals(machineCode, entry.getKey().getLhMachineCode()))
                .map(Map.Entry::getValue)
                .anyMatch(decision -> changeStart.equals(decision.getRuleOffMachineTime())
                        && changeStart.equals(decision.getOffMachineTime()));
    }

    /**
     * 核对指定正量换模及其喷砂处置，历史旧模离机时保留独立清洗。
     *
     * @param context 已提交的阶段结果
     * @param machineCode 运行侧机台
     * @param changeStart 精确候选节点
     * @param windows 本候选覆盖的原喷砂窗口
     * @return 普通喷砂已因换模取消，或指定旧模由本次实际换模卸下时返回真
     */
    private boolean isCommitted(LhScheduleContext context, String machineCode, Date changeStart,
            List<MachineCleaningWindowDTO> windows) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
        boolean designated = context.getDesignatedHandoffCleaningSources().containsKey(machineCode);
        boolean committed = Objects.nonNull(event) && context.getScheduleResultList().stream()
                .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode()))
                .filter(result -> context.matchesPreviousAlternateAfterMaterial(event.getPlan(),
                        result.getMaterialCode(), result.getProductStatus()))
                .anyMatch(result -> "1".equals(result.getIsChangeMould()) && !"1".equals(result.getIsTypeBlock())
                        && changeStart.equals(result.getMouldChangeStartTime())
                        && ShiftFieldUtil.resolveScheduledQty(result) > 0
                        && (!designated || this.isDesignatedMouldChange(context, event, result)));
        if (!committed) {
            return false;
        }
        if (designated) {
            return !windows.isEmpty() && windows.stream()
                    .allMatch(window -> HistoricalMouldCleaningTransferSupport.isDetached(context, window));
        }
        return windows.stream().allMatch(window -> CleaningDispositionResolver.resolve(context, machineCode, window)
                .getDisposition() == CleaningDispositionResolver.Disposition.MOULD_CHANGE_CANCELLED);
    }

    /**
     * 核对指定换模的完整新组、班内真实首检占用以及对应的已提交班量。
     *
     * @param context 正式承接的结果与计划关联
     * @param event 冻结了原组及班次的历史换料
     * @param result 同机、同料、同状态、同节点的正量正规换模结果
     * @return 本条指定换模已经用新组开始生产时返回真
     */
    private boolean isDesignatedMouldChange(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event,
            LhScheduleResult result) {
        LhMouldChangePlan plan = context.getPreviousAlternateResultPlanMap().get(result);
        if (plan == null || !Objects.equals(plan.getId(), event.getPlan().getId())) {
            return false;
        }
        Set<String> installed = LhMouldCodeUtil.splitMouldCode(result.getMouldCode());
        if (installed.size() != event.getOriginalMouldCodes().size()
                || !Collections.disjoint(installed, event.getOriginalMouldCodes())) {
            return false;
        }
        LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(
                context.getScheduleWindowShifts(), result.getMouldChangeStartTime());
        FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
        return shift != null && inspection != null && inspection.hasActualOccupation(shift.getShiftIndex())
                && inspection.hasPositiveQuantityInShifts(Collections.singletonList(shift))
                && FirstInspectionQtyUtil.isFirstInspectionAllocationRetained(result, inspection, 1);
    }
}
