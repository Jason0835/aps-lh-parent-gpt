package com.zlt.aps.lh.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.component.StructureEndingAlignmentService;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.impl.NewSpecProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.ActiveMachineBinding;
import com.zlt.aps.lh.engine.strategy.support.DailySchedulePhase;
import com.zlt.aps.lh.engine.strategy.support.DayScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionRuntimePlan;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.SkuEndingDeferredExpansionPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureMachineLimitAdmissionService;
import com.zlt.aps.lh.engine.strategy.support.StructureMachineLimitDecision;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchEarlyMachineReservation;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchPlan;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchSchedulingPolicy;
import com.zlt.aps.lh.engine.strategy.support.ShortageEndingExpansionPolicy;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;
import javax.annotation.Resource;

/**
 * S4.5 新增排产提案一次性提交服务。
 *
 * <p>现有新增内核包含模具、换模、首检、胶囊、班次结果、日计划、胎胚和机台运行态等成熟逻辑。
 * 本服务在调用该内核前复用置换链已经验证的完整内存快照：形成有效结果或终局未排时保留提交，
 * 普通Machine×SKU失败或异常时一次性恢复全部共享状态，禁止依赖分散rollback保证一致性。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class NewSpecScheduleCommitService {

    /**
     * 延迟取得原绑定续排内核，仅在提前占机与后续正常计划可能冲突时试算。
     */
    @Lazy
    @Resource
    private NewSpecProductionStrategy newSpecProductionStrategy;

    /** 失败恢复后重建结构×班次物理机台索引 */
    @Resource
    private StructureEndingAlignmentService structureEndingAlignmentService;

    /**
     * 末班仅首检占用与后续新增共用的结构机台准入服务。
     */
    @Resource
    private StructureMachineLimitAdmissionService structureMachineLimitAdmissionService;

    /**
     * 原子执行单个Machine×SKU提案。
     *
     * @param context 排程上下文
     * @param selectedSku 当前提案SKU
     * @param commitAction 提前生产激活及正式提交动作
     * @return 明确区分有效结果、终局状态和完整回滚的提交结果
     */
    public NewSpecScheduleCommitResult commit(LhScheduleContext context,
                                              SkuScheduleDTO selectedSku,
                                              IntSupplier commitAction) {
        Objects.requireNonNull(context, "排程上下文不能为空");
        Objects.requireNonNull(selectedSku, "新增排产提案SKU不能为空");
        Objects.requireNonNull(commitAction, "新增排产提交动作不能为空");
        ScheduleSubstitutionAttemptSnapshot snapshot =
                ScheduleSubstitutionAttemptSnapshot.capture(
                        context, new ArrayList<SkuScheduleDTO>(context.getNewSpecSkuList()));
        int beforeResultCount = context.getScheduleResultList().size();
        int beforeUnscheduledCount = context.getUnscheduledResultList().size();
        boolean selectedSkuPendingBefore = this.containsByIdentity(
                context, selectedSku);
        try {
            int scheduledCount = commitAction.getAsInt();
            String switchFailure = StructureSwitchSchedulingPolicy.validateCommittedResults(context, beforeResultCount);
            if (StringUtils.isEmpty(switchFailure)) {
                switchFailure = this.validateEarlyReservations(context, beforeResultCount);
            }
            if (StringUtils.isEmpty(switchFailure)) {
                switchFailure = this.validateInspectionOnlyStructureReservation(context, beforeResultCount);
            }
            if (StringUtils.isNotEmpty(switchFailure) || !StructureEndingContinuationPolicy.withinDeadlines(context)) {
                snapshot.restore(context);
                this.rebuildStructureInMachineIndex(context);
                log.info("结构切换实际提交校验失败，完整回滚, batchNo={}, reason={}", context.getBatchNo(), switchFailure);
                return NewSpecScheduleCommitResult.rolledBack(switchFailure);
            }
            boolean terminalStateCommitted = context.getScheduleResultList().size() > beforeResultCount
                    || context.getUnscheduledResultList().size() > beforeUnscheduledCount
                    || (selectedSkuPendingBefore && !this.containsByIdentity(context, selectedSku));
            if (scheduledCount > 0) {
                if (!SkuEndingDeferredExpansionPolicy.confirmCommittedFirstDates(context, selectedSku, beforeResultCount)) {
                    snapshot.restore(context);
                    this.rebuildStructureInMachineIndex(context);
                    log.info("SKU收尾延期增机首日不一致，完整回滚, batchNo: {}, materialCode: {}",
                            context.getBatchNo(), selectedSku.getMaterialCode());
                    return NewSpecScheduleCommitResult.rolledBack();
                }
                StructureEndingContinuationPolicy.recordCommittedMachines(context, beforeResultCount);
                return NewSpecScheduleCommitResult.resultCommitted(scheduledCount);
            }
            if (terminalStateCommitted) {
                return NewSpecScheduleCommitResult.terminalStateCommitted();
            }
            snapshot.restore(context);
            this.rebuildStructureInMachineIndex(context);
            log.info("新增排产提案未形成有效结果，完整运行态已恢复, batchNo: {}, materialCode: {}, productStatus: {}",
                    context.getBatchNo(), selectedSku.getMaterialCode(), selectedSku.getProductStatus());
            return NewSpecScheduleCommitResult.rolledBack();
        } catch (RuntimeException exception) {
            snapshot.restore(context);
            this.rebuildStructureInMachineIndex(context);
            log.error("新增排产提案提交异常，完整运行态已恢复, batchNo: {}, materialCode: {}, productStatus: {}",
                    context.getBatchNo(), selectedSku.getMaterialCode(),
                    selectedSku.getProductStatus(), exception);
            throw exception;
        }
    }

    /**
     * 执行指定组合，未形成正量结果时恢复全部资源及待排身份。
     *
     * <p>固定组合失败不代表物料整体不可排；普通提交仍保持原终局未排处理语义。</p>
     *
     * @param context 排程上下文
     * @param attemptAction 共用排产动作
     * @return 有效结果提交数或完整回滚；异常恢复后继续传播
     */
    public NewSpecScheduleCommitResult commitResultOnly(LhScheduleContext context, IntSupplier attemptAction) {
        int beforeResultCount = context.getScheduleResultList().size();
        // 前置阶段持有机台对象引用，失败恢复时同步原对象，避免下一组合使用试排后的状态。
        Map<String, MachineScheduleDTO> originalMachines =
                new LinkedHashMap<String, MachineScheduleDTO>(context.getMachineScheduleMap());
        ScheduleSubstitutionAttemptSnapshot snapshot = ScheduleSubstitutionAttemptSnapshot.capture(
                context, new ArrayList<SkuScheduleDTO>(context.getNewSpecSkuList()));
        boolean success = false;
        try {
            int scheduledCount = attemptAction.getAsInt();
            String switchFailure = StructureSwitchSchedulingPolicy.validateCommittedResults(context, beforeResultCount);
            if (StringUtils.isEmpty(switchFailure)) {
                switchFailure = this.validateEarlyReservations(context, beforeResultCount);
            }
            if (StringUtils.isEmpty(switchFailure)) {
                switchFailure = this.validateInspectionOnlyStructureReservation(context, beforeResultCount);
            }
            if (StringUtils.isEmpty(switchFailure) && context.getShortageEndingAttemptQty() > 0) {
                switchFailure = ShortageEndingExpansionPolicy.validateCommit(context, beforeResultCount);
            }
            success = scheduledCount > 0 && StringUtils.isEmpty(switchFailure)
                    && StructureEndingContinuationPolicy.withinDeadlines(context)
                    && SkuEndingDeferredExpansionPolicy.confirmCommittedFirstDates(context, null, beforeResultCount);
            if (StringUtils.isNotEmpty(switchFailure)) {
                log.info("结构切换指定组合提交拒绝, batchNo={}, reason={}", context.getBatchNo(), switchFailure);
            }
            if (success) {
                StructureEndingContinuationPolicy.recordCommittedMachines(context, beforeResultCount);
            }
            return success ? NewSpecScheduleCommitResult.resultCommitted(scheduledCount)
                    : NewSpecScheduleCommitResult.rolledBack(switchFailure);
        } finally {
            if (!success) {
                snapshot.restore(context);
                originalMachines.forEach((machineCode, originalMachine) -> {
                    BeanUtil.copyProperties(context.getMachineScheduleMap().get(machineCode), originalMachine);
                    context.getMachineScheduleMap().put(machineCode, originalMachine);
                });
                this.rebuildStructureInMachineIndex(context);
            }
        }
    }

    /**
     * 对本次提前新增结果逐班复核。尚未落量的未来班次先检查是否存在争用，
     * 只有存在争用且绑定会继续时才按原续排内核试算其真实占用。
     *
     * @param context 本次提交后的运行态
     * @param beforeCount 提交前的结果数量
     * @return 首个实际冲突的原因，通过时为空
     */
    private String validateEarlyReservations(LhScheduleContext context, int beforeCount) {
        for (int index = beforeCount; index < context.getScheduleResultList().size(); index++) {
            LhScheduleResult row = context.getScheduleResultList().get(index);
            StructureSwitchPlan plan = context.getStructureSwitchResultPlanMap().get(row);
            SkuScheduleDTO sku = context.getScheduleResultSourceSkuMap().get(row);
            if (plan == null || sku == null || !"1".equals(row.getIsEarlyProduction())
                    || context.getPreviousAlternateResultPlanMap().containsKey(row)) {
                continue;
            }
            EarlyProductionRuntimePlan runtime = context.getEarlyProductionRuntimePlan(sku);
            if (runtime == null || !runtime.isActive()) {
                continue;
            }
            List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
            StructureMachineLimitDecision risk = StructureSwitchEarlyMachineReservation.evaluate(
                    context, plan, sku, row.getLhMachineCode(), runtime.getFuturePlanDate(), shifts);
            if (risk == null) {
                continue;
            }
            List<LhShiftConfigVO> occupied = shifts.stream().filter(shift ->
                    FirstInspectionQtyUtil.hasProductionOccupation(context, row, shift.getShiftIndex()))
                    .collect(Collectors.toList());
            StructureMachineLimitDecision actual = StructureSwitchEarlyMachineReservation.evaluate(
                    context, plan, sku, row.getLhMachineCode(), runtime.getFuturePlanDate(), occupied);
            if (actual != null) {
                return actual.getReason();
            }
            List<ActiveMachineBinding> bindings = context.getPreScheduledMachineBindingList().stream()
                    .filter(binding -> binding.isStructureSwitchBinding()
                            && sku.getStructureName().equals(binding.getSku().getStructureName()))
                    .collect(Collectors.toList());
            if (!occupied.isEmpty() && bindings.stream().anyMatch(binding -> binding.getScheduleResult() == row
                    || binding.getPairScheduleResult() == row)) {
                String reason = this.previewEarlyContinuation(context, bindings, sku, row, plan,
                        runtime.getFuturePlanDate(), occupied.get(occupied.size() - 1));
                if (reason != null) {
                    return reason;
                }
            }
        }
        return null;
    }

    /**
     * 在提交快照内临时推进同结构原机绑定。仅实际续排有量的班次占用正常计划名额，
     * 数量耗尽或受资源阻断时允许较早班独立完成，退出后恢复所有试算消耗。
     *
     * @param context 暂存当前候选的上下文
     * @param bindings 本结构已有续排绑定，顺序与正式续排相同
     * @param sku 提前生产物料
     * @param row 待复核的提前结果
     * @param plan 冻结切换提案
     * @param futureDate 原始计划首日
     * @param lastOccupied 已实际提交的最后占用班次
     * @return 首个后续正量班次的冲突原因，通过时为空
     */
    private String previewEarlyContinuation(LhScheduleContext context, List<ActiveMachineBinding> bindings,
            SkuScheduleDTO sku, LhScheduleResult row, StructureSwitchPlan plan, LocalDate futureDate,
            LhShiftConfigVO lastOccupied) {
        TimedMachineOffPreviewSnapshot snapshot = new TimedMachineOffPreviewSnapshot(context,
                bindings.stream().map(ActiveMachineBinding::getSku).collect(Collectors.toList()));
        Map<String, MachineScheduleDTO> machines = new LinkedHashMap<>(context.getMachineScheduleMap());
        Map<LocalDate, List<LhShiftConfigVO>> days = LhScheduleTimeUtil.groupByWorkDate(context.getScheduleWindowShifts());
        LocalDate firstDate = days.keySet().iterator().next();
        List<LhShiftConfigVO> window = context.getScheduleWindowShifts();
        LocalDate lastDate = window.get(window.size() - 1).getWorkDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        try {
            for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : days.entrySet()) {
                LocalDate date = entry.getKey();
                if (!date.isBefore(futureDate)) {
                    break;
                }
                DayScheduleContext day = new DayScheduleContext(date, entry.getValue(),
                        date.equals(firstDate), date.equals(lastDate));
                context.setCurrentScheduleDate(entry.getValue().get(0).getWorkDate());
                for (LhShiftConfigVO shift : entry.getValue()) {
                    if (shift.getShiftIndex() <= lastOccupied.getShiftIndex()) {
                        continue;
                    }
                    newSpecProductionStrategy.continueStructureSwitchShift(context, day, shift, bindings);
                    if (FirstInspectionQtyUtil.hasProductionOccupation(context, row, shift.getShiftIndex())) {
                        StructureMachineLimitDecision decision = StructureSwitchEarlyMachineReservation.evaluate(
                                context, plan, sku, row.getLhMachineCode(), futureDate, Collections.singletonList(shift));
                        if (decision != null) {
                            return decision.getReason();
                        }
                    }
                }
            }
            return null;
        } finally {
            snapshot.restore(context);
            // 上层选机持有原机台对象，回滚后保持该对象与上下文的身份一致。
            machines.forEach((code, original) -> {
                BeanUtil.copyProperties(context.getMachineScheduleMap().get(code), original);
                context.getMachineScheduleMap().put(code, original);
            });
        }
    }

    /**
     * 防止较早开产的新增结果在末班延续时挤占已落地换活字块首检的结构名额。
     *
     * <p>只复核本次新增结果实际占用的末班，且该结构在尝试前已有末端仅首检结果。
     * 原有试制、成型收尾及历史指定等豁免仍由公共准入判断；失败交外层快照完整回滚。</p>
     *
     * @param context 本轮排程上下文
     * @param beforeResultCount 尝试前结果条数
     * @return 空串表示名额未冲突；非空为真实拒绝原因
     */
    private String validateInspectionOnlyStructureReservation(
            LhScheduleContext context, int beforeResultCount) {
        if (context.getScheduleWindowShifts().isEmpty()
                || context.getScheduleResultList().size() <= beforeResultCount) {
            return StringUtils.EMPTY;
        }
        LhShiftConfigVO lastShift = context.getScheduleWindowShifts()
                .get(context.getScheduleWindowShifts().size() - 1);
        Set<String> reservedStructures = new LinkedHashSet<>();
        for (int resultIndex = 0; resultIndex < beforeResultCount; resultIndex++) {
            LhScheduleResult existing = context.getScheduleResultList().get(resultIndex);
            FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(existing);
            if (ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(existing.getScheduleType())
                    && inspection != null && inspection.isValid()
                    && Objects.equals(lastShift.getShiftEndDateTime(), inspection.getInspectionEndTime())
                    && inspection.hasPositiveQuantityInShifts(context.getScheduleWindowShifts())) {
                reservedStructures.add(existing.getStructureName());
            }
        }
        if (reservedStructures.isEmpty()) {
            return StringUtils.EMPTY;
        }
        // 提交内核的首班校验不足以覆盖后续班次，使用最终结果重建真实物理机台集合。
        this.rebuildStructureInMachineIndex(context);
        for (int resultIndex = beforeResultCount;
                resultIndex < context.getScheduleResultList().size(); resultIndex++) {
            LhScheduleResult result = context.getScheduleResultList().get(resultIndex);
            Integer lastShiftQty = ShiftFieldUtil.getShiftPlanQty(result, lastShift.getShiftIndex());
            if (!reservedStructures.contains(result.getStructureName())
                    || lastShiftQty == null || lastShiftQty <= 0) {
                continue;
            }
            SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
            if (sourceSku == null) {
                return "末班仅首检结构复核缺少结果来源SKU，机台=" + result.getLhMachineCode();
            }
            StructureMachineLimitDecision decision = structureMachineLimitAdmissionService.evaluate(
                    context, DailySchedulePhase.NORMAL_RESOURCE_COMPETITION, sourceSku, null,
                    lastShift, result.getLhMachineCode(), null, null);
            if (decision.isApplicable() && !decision.isAllowed()) {
                structureMachineLimitAdmissionService.logDecision(
                        "INSPECTION_ONLY_RESERVATION_COMMIT", decision, null, false);
                return decision.getReason();
            }
        }
        return StringUtils.EMPTY;
    }

    private boolean containsByIdentity(LhScheduleContext context,
                                       SkuScheduleDTO selectedSku) {
        for (SkuScheduleDTO pendingSku : context.getNewSpecSkuList()) {
            if (pendingSku == selectedSku) {
                return true;
            }
        }
        return false;
    }

    private void rebuildStructureInMachineIndex(LhScheduleContext context) {
        structureEndingAlignmentService.prepareStructureEndingAlignmentIndex(context);
    }

}
