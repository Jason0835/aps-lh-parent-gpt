package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.component.StructureEndingAlignmentDecision;
import com.zlt.aps.lh.component.StructureEndingAlignmentService;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Collections;
import java.util.Objects;

/**
 * 新增排产单个Machine×SKU组合的无副作用试算服务。
 *
 * <p>服务只消费反向硬匹配结果和正式时间轴预演，不写任何共享运行态。参数为1时，普通候选
 * 必须在当前机台驱动班次真实可开产；目标日跨日准备候选按换模资源班次竞争，并保留紧邻
 * 下一夜班作为正式生产班次。参数为0时，当前班次只按机台收尾时间归属，但提案仍要求完整
 * 真实时间轴存在合法生产班次。</p>
 *
 * @author APS
 */
@Component
public class NewSpecCandidateAttemptService {

    /** 结构收尾对齐只读候选准入入口 */
    @Resource
    private StructureEndingAlignmentService structureEndingAlignmentService;
    /** 普通新增、续作加机和提前生产共用的结构机台上限准入入口 */
    @Resource
    private StructureMachineLimitAdmissionService structureMachineLimitAdmissionService;

    /**
     * 在完整时间轴试算和运行态快照前执行机台相关只读准入。
     *
     * <p>结构收尾对齐原本只在正式新增内核中执行，导致明确不同结构的Machine×SKU仍然
     * 捕获并恢复完整上下文。这里直接复用公共判断，并严格校验正式内核实际选择的代表机台；
     * 正式内核仍保留提交前复核，防止未来调用链绕过本入口。</p>
     *
     * @param context 排程上下文
     * @param candidate 当前SKU候选
     * @param matchResult 反向硬匹配结果
     * @return 空值表示准入通过；非空表示明确拒绝原因
     */
    public String resolveReadOnlyEligibilityFailure(
            LhScheduleContext context,
            DailyNewSpecCandidate candidate,
            MachineSkuMatchResult matchResult) {
        if (Objects.isNull(context) || Objects.isNull(candidate)
                || Objects.isNull(candidate.getSku()) || Objects.isNull(matchResult)
                || !matchResult.isMatched() || Objects.isNull(matchResult.getMachine())) {
            return "机台驱动只读准入缺少有效的上下文、SKU或机台匹配结果";
        }
        MachineScheduleDTO selectedMachine = context.getMachineScheduleMap().get(
                matchResult.getMachine().getMachineCode());
        if (Objects.isNull(selectedMachine)) {
            return new StringBuilder("机台驱动声明机台不存在，machineCode=")
                    .append(matchResult.getMachine().getMachineCode()).toString();
        }
        StructureEndingAlignmentDecision decision = structureEndingAlignmentService
                .evaluateCandidate(context, candidate.getSku(), selectedMachine, false);
        if (!decision.isAllowed()) {
            return new StringBuilder("结构收尾对齐只读准入拒绝，machineCode=")
                    .append(selectedMachine.getMachineCode())
                    .append(", reason=")
                    .append(StringUtils.defaultIfEmpty(
                            decision.getExcludedReason(), "候选机台不允许选择"))
                    .toString();
        }
        return null;
    }

    /**
     * 构建单个无副作用排产提案。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源归属班次
     * @param machineResource 当前机台资源
     * @param poolDate 候选原始日期池
     * @param candidate 当前SKU候选
     * @param matchResult 反向硬匹配结果
     * @param availabilityResolver 正式时间轴解析器
     * @param actualAvailableTimeMode 是否按实际可开产时间归班
     * @return 试算通过的不可变提案；当前班次不可执行时返回null
     */
    public NewSpecScheduleProposal preview(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            LocalDate poolDate,
            DailyNewSpecCandidate candidate,
            MachineSkuMatchResult matchResult,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode) {
        if (Objects.isNull(context) || Objects.isNull(dayContext) || Objects.isNull(shift)
                || Objects.isNull(shift.getShiftIndex()) || Objects.isNull(machineResource)
                || Objects.isNull(candidate) || Objects.isNull(matchResult)
                || !matchResult.isMatched() || Objects.isNull(availabilityResolver)) {
            return null;
        }
        NewSpecMachineAvailabilityPlan availabilityPlan = availabilityResolver.resolve(
                context, dayContext, candidate, matchResult.getMachine());
        return this.previewWithPlan(
                context, dayContext, shift, machineResource, poolDate,
                candidate, matchResult, availabilityPlan,
                actualAvailableTimeMode);
    }

    /**
     * 使用当前机台×候选池短生命周期缓存中的时间计划构建提案。
     */
    public NewSpecScheduleProposal previewWithPlan(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            LocalDate poolDate,
            DailyNewSpecCandidate candidate,
            MachineSkuMatchResult matchResult,
            NewSpecMachineAvailabilityPlan availabilityPlan,
            boolean actualAvailableTimeMode) {
        return this.previewWithPlan(
                context, dayContext, shift, machineResource, poolDate,
                candidate, matchResult, availabilityPlan,
                actualAvailableTimeMode, null);
    }

    /**
     * 使用已冻结结构准入结果构建提案，避免同一Machine×SKU重复统计结构机台。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源归属班次
     * @param machineResource 当前机台资源
     * @param poolDate 候选原始日期池
     * @param candidate 当前SKU候选
     * @param matchResult 反向匹配结果
     * @param availabilityPlan 冻结真实时间轴
     * @param actualAvailableTimeMode 是否按实际开产时间归班
     * @param structureLimitDecision 已冻结结构准入结果；为空时现场计算
     * @return 可提交提案；不满足结构或时间轴约束时返回null
     */
    public NewSpecScheduleProposal previewWithPlan(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            LocalDate poolDate,
            DailyNewSpecCandidate candidate,
            MachineSkuMatchResult matchResult,
            NewSpecMachineAvailabilityPlan availabilityPlan,
            boolean actualAvailableTimeMode,
            StructureMachineLimitDecision structureLimitDecision) {
        LhShiftConfigVO productionOccupationShift = Objects.isNull(availabilityPlan)
                ? null : availabilityPlan.getProductionOccupationShift();
        if (Objects.isNull(availabilityPlan) || !availabilityPlan.isAvailable()
                || Objects.isNull(productionOccupationShift)
                || Objects.isNull(productionOccupationShift.getShiftIndex())) {
            if (StringUtils.isEmpty(candidate.getLastFailure())) {
                candidate.setLastFailure(Objects.isNull(availabilityPlan)
                        ? "未形成真实可开产时间计划"
                        : StringUtils.defaultIfEmpty(
                        availabilityPlan.getUnavailableReason(), "完整时间轴无合法可开产班次"));
            }
            return null;
        }
        if (candidate.getSku().isEndingDeferredExpansion()) {
            LocalDate actualProductionDate = productionOccupationShift.getWorkDate() == null ? null
                    : productionOccupationShift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            if (!SkuEndingDeferredExpansionPolicy.allowsProposal(context, candidate.getSku(),
                    dayContext.getScheduleDate(), actualProductionDate)) {
                candidate.setLastFailure("收尾延期增机需在首个实际可排业务日参与竞争");
                return null;
            }
        }
        LhShiftConfigVO competitionTargetShift =
                availabilityPlan.getCompetitionTargetShift();
        if (actualAvailableTimeMode
                && (Objects.isNull(competitionTargetShift)
                || !Objects.equals(shift.getShiftIndex(),
                competitionTargetShift.getShiftIndex()))) {
            return null;
        }
        StructureMachineLimitDecision effectiveStructureLimitDecision =
                Objects.nonNull(structureLimitDecision)
                        ? structureLimitDecision
                        : this.resolveStructureMachineLimitDecision(
                        context, dayContext, candidate, matchResult,
                        availabilityPlan, poolDate, null);
        if (Objects.nonNull(effectiveStructureLimitDecision)
                && effectiveStructureLimitDecision.isApplicable()
                && !effectiveStructureLimitDecision.isAllowed()) {
            candidate.setLastFailure(effectiveStructureLimitDecision.getReason());
            this.logStructureMachineLimitDecision(
                    "PREVIEW_REJECT", effectiveStructureLimitDecision, candidate);
            return null;
        }
        // 复用标准S4.5已经解析的资源尺寸，辅助入口和独立班次9不启用55寸并列选择规则。
        boolean standardNewProduction = Objects.nonNull(context)
                && !context.isIsolatedNextShiftPlan() && StringUtils.equals(
                ScheduleStepEnum.S4_5_NEW_PRODUCTION.getCode(), context.getCurrentStep());
        return new NewSpecScheduleProposal(
                candidate, matchResult, shift.getShiftIndex(), poolDate,
                availabilityPlan, actualAvailableTimeMode,
                standardNewProduction ? machineResource.getDimensionSize() : null);
    }

    /**
     * 统一校验结构切换候选等待，以及首检和正式生产班次的结构机台上限。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param candidate 当前SKU候选
     * @param matchResult 反向匹配结果
     * @param availabilityPlan 冻结真实时间轴
     * @param poolDate SKU原始候选池日期
     * @param roundCache 当前运行态版本轻量缓存
     * @return 不适用时返回null；否则返回结构准入结果
     */
    public StructureMachineLimitDecision resolveStructureMachineLimitDecision(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            DailyNewSpecCandidate candidate,
            MachineSkuMatchResult matchResult,
            NewSpecMachineAvailabilityPlan availabilityPlan,
            LocalDate poolDate,
            NewSpecProposalRoundCache roundCache) {
        LhShiftConfigVO productionOccupationShift = Objects.isNull(availabilityPlan)
                ? null : availabilityPlan.getProductionOccupationShift();
        if (Objects.isNull(dayContext) || Objects.isNull(candidate)
                || Objects.isNull(candidate.getSku())
                || StringUtils.isEmpty(candidate.getSku().getStructureName())
                || Objects.isNull(matchResult) || Objects.isNull(matchResult.getMachine())
                || Objects.isNull(productionOccupationShift)
                || Objects.isNull(productionOccupationShift.getShiftIndex())) {
            return null;
        }
        // 历史指定、独立结构竞争及普通提案复核共用冻结的准备后最早首检时间。
        String selectionFailure = StructureSwitchSelectionTimePolicy.validate(
                context, candidate.getSku(), availabilityPlan, candidate.isIdleWaitReview());
        StructureLimitRejectionCode selectionCode = StructureLimitRejectionCode.WAITING_TIME;
        if (StringUtils.isEmpty(selectionFailure)) {
            // 普通新增也检查供胚新增名额，正式开产在中班不能掩盖早班首检正量。
            StructureGateDiagnostic diagnostic = EmbryoSupplyNewMachineLimitPolicy.validatePlanDiagnostic(
                    context, candidate.getSku(), matchResult.getMachine().getMachineCode(),
                    availabilityPlan.getFirstInspectionPlan(), availabilityPlan.getFormalAvailableProductionTime());
            if (diagnostic != null) {
                selectionFailure = diagnostic.getReason();
                selectionCode = diagnostic.getCode();
            }
        }
        if (StringUtils.isNotEmpty(selectionFailure)) {
            return new StructureMachineLimitDecision(true, false, dayContext.getCurrentPhase(),
                    dayContext.getScheduleDate(), productionOccupationShift.getShiftIndex(),
                    productionOccupationShift.getShiftStartDateTime(), productionOccupationShift.getShiftEndDateTime(),
                    matchResult.getMachine().getMachineCode(),
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(matchResult.getMachine().getMachineCode()),
                    candidate.getSku().getMaterialCode(), candidate.getSku().getStructureName(), poolDate,
                    Collections.emptySet(), Collections.emptySet(), 0, 0, selectionFailure, selectionCode);
        }
        // 新增分班限制叠加原准入，实际顺延后以冻结时间轴重新校验。
        StructureMachineLimitDecision switchDecision = StructureSwitchSchedulingPolicy.evaluate(context,
                availabilityPlan.getStructureSwitchPlan(), candidate.getSku(),
                matchResult.getMachine().getMachineCode(), null);
        if (Objects.nonNull(switchDecision)) {
            return switchDecision;
        }
        EarlyProductionRuntimePlan earlyProductionPlan =
                candidate.getEarlyProductionPreview();
        EarlyProductionDecision earlyProductionDecision =
                Objects.isNull(earlyProductionPlan)
                        ? null : earlyProductionPlan.getDecision();
        if (earlyProductionDecision != null && earlyProductionDecision.isAllowed()
                && earlyProductionDecision.isEarlyProduction()) {
            StructureMachineLimitDecision reservation = StructureSwitchEarlyMachineReservation.evaluate(context,
                    availabilityPlan.getStructureSwitchPlan(), candidate.getSku(), matchResult.getMachine().getMachineCode(),
                    earlyProductionDecision.getFuturePlanDate(), availabilityPlan.getStructureOccupationShifts());
            if (reservation != null) {
                return reservation;
            }
        }
        StructureMachineLimitDecision firstDecision = null;
        // 预演和提交均校验原首检班次，不能因为候选在下一业务日竞争而漏检历史名额。
        for (LhShiftConfigVO occupationShift : availabilityPlan.getStructureOccupationShifts()) {
            Date occupationStartTime = Objects.equals(occupationShift.getShiftIndex(),
                    productionOccupationShift.getShiftIndex())
                    ? availabilityPlan.getProductionOccupationStartTime() : occupationShift.getShiftStartDateTime();
            StructureMachineLimitDecision decision = structureMachineLimitAdmissionService.evaluate(
                    context, dayContext.getCurrentPhase(), candidate.getSku(), earlyProductionDecision,
                    occupationShift, occupationStartTime,
                    matchResult.getMachine().getMachineCode(), poolDate, roundCache);
            if (Objects.isNull(firstDecision)) {
                firstDecision = decision;
            }
            if (Objects.nonNull(decision) && decision.isApplicable() && !decision.isAllowed()) {
                return decision;
            }
        }
        return firstDecision;
    }

    /**
     * 输出包含候选生命周期状态的结构准入日志。
     *
     * @param checkStage 校验阶段
     * @param decision 结构准入结果
     * @param candidate 当前SKU候选
     */
    public void logStructureMachineLimitDecision(
            String checkStage,
            StructureMachineLimitDecision decision,
            DailyNewSpecCandidate candidate) {
        structureMachineLimitAdmissionService.logDecision(
                checkStage, decision,
                Objects.isNull(candidate)
                        ? null : candidate.getRemainingMachineCount(),
                Objects.isNull(candidate)
                        ? null : candidate.isMachineCompetitionBlocked());
    }
}
