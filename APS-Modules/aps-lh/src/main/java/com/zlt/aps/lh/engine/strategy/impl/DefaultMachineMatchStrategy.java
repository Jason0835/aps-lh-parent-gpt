/**
 * Copyright (c) 2008, 智立通（厦门）科技有限公司 All rights reserved。
 */
package com.zlt.aps.lh.engine.strategy.impl;

import com.zlt.aps.lh.engine.strategy.support.MouldSelectionPolicy;
import com.zlt.aps.lh.engine.strategy.support.MouldSelectionDecision;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;

import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;

import com.ruoyi.common.i18n.utils.I18nUtil;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SpecialMaterialMatchResult;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ConstructionStageEnum;
import com.zlt.aps.lh.api.enums.LhSpecialMaterialCategoryEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.SkuTagEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.component.LhMachineSupplyStructureRule;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastRecoveryService;
import com.zlt.aps.lh.engine.strategy.IMachineMatchStrategy;
import com.zlt.aps.lh.engine.strategy.support.MachinePriorityMetricSnapshot;
import com.zlt.aps.lh.engine.strategy.support.K21K22EmbryoMatchPolicy;
import com.zlt.aps.lh.engine.strategy.support.MachinePriorityTraceSnapshot;
import com.zlt.aps.lh.engine.strategy.support.MachineSkuMatchLevel;
import com.zlt.aps.lh.engine.strategy.support.MachineSkuMatchResult;
import com.zlt.aps.lh.engine.strategy.support.MouldResourceAllocationResult;
import com.zlt.aps.lh.engine.strategy.support.MouldResourceContext;
import com.zlt.aps.lh.engine.strategy.support.NewSpecEmbryoAvailableTimeResolver;
import com.zlt.aps.lh.engine.strategy.support.SpecifiedMachineMatchResult;
import com.zlt.aps.lh.service.impl.LhMaintenanceScheduleService;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.LhMachineHardMatchUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhSpecialMaterialUtil;
import com.zlt.aps.lh.util.LhSpecifyMachineUtil;
import com.zlt.aps.lh.util.MachineStatusUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftProductionControlUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.SkuConstructionRefResolverUtil;
import com.zlt.aps.lh.util.TypeBlockRelationUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import com.zlt.aps.mdm.api.domain.entity.MdmMaterialInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmModelInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuMouldRel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 默认机台匹配策略实现。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>为新增排产、局部搜索和目标量评估提供候选硫化机台；</li>
 *   <li>先执行硬性过滤：定点不可作业、机台状态、寸口、特殊材料能力、模具占用和停机窗口；</li>
 *   <li>再执行单控/普通机台类型约束，区分试制、量试、小批量和正规 SKU；</li>
 *   <li>最后只执行八层软排序：同胎胚、同模壳、同规格、胶囊共用、同英寸、相近英寸、
 *   收尾时间、机台编码；真实可开产时间和逐班次筛选由新增排产主链统一完成。</li>
 * </ul>
 *
 * <p>注意：该策略不直接分配班次排量，只返回候选和排序；真正的换模、首检和产能落地在新增策略中执行。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class DefaultMachineMatchStrategy implements IMachineMatchStrategy {

    /** 精度计划时间轴服务，用于在候选分层前取得机台真实可接续时间。 */
    @Resource
    private LhMaintenanceScheduleService maintenanceScheduleService =
            new LhMaintenanceScheduleService();

    /** 硫化机专供结构硬约束，统一限制所有机台视角选SKU入口。 */
    @Resource
    private LhMachineSupplyStructureRule machineSupplyStructureRule =
            new LhMachineSupplyStructureRule();

    /** 每小时毫秒数 */
    private static final long MILLIS_PER_HOUR = 60L * 60L * 1000L;
    /** 每分钟毫秒数，用于将毫秒级时间差按业务要求向上折算为整分钟 */
    private static final long MILLIS_PER_MINUTE = 60L * 1000L;
    /** 无法计算候选机台时间距离时的分钟标记 */
    private static final long INVALID_DISTANCE_MINUTES = -1L;
    /** 试制SKU单控机台优先得分 */
    private static final int SINGLE_CONTROL_TRIAL_SCORE = 0;
    /** 量试SKU单控机台优先得分 */
    private static final int SINGLE_CONTROL_MASS_TRIAL_SCORE = 1;
    /** 小批量SKU单控机台优先得分 */
    private static final int SINGLE_CONTROL_SMALL_BATCH_SCORE = 2;
    /** 普通机台默认得分 */
    private static final int SINGLE_CONTROL_NORMAL_MACHINE_SCORE = 3;
    /** 正规SKU选择单控机台时的既有排序靠后得分；不参与单模/双模判定 */
    private static final int SINGLE_CONTROL_FORMAL_SCORE = 4;
    /** 正规SKU普通机台资源保护档 */
    private static final int FORMAL_NORMAL_MACHINE_RESOURCE_LEVEL = 0;
    /** 正规SKU单控整机资源保护档 */
    private static final int FORMAL_SINGLE_CONTROL_RESOURCE_LEVEL = 1;

    /**
     * 判断冻结时 SKU 是否至少存在一个满足静态准入的单控侧。
     * <p>这里复用正式选机的定点、机台状态、寸口、模套、特殊物料和模具硬约束，
     * 但不调用尚未生成的单模/双模快照，也不应用本轮后续动态预留。</p>
     *
     * @param context 排程上下文
     * @param sku 待冻结模式的SKU
     * @return true-至少一个单控侧可在本次窗口参与排产
     */
    @Override
    public boolean hasEligibleSingleControlSide(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return false;
        }
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (Objects.nonNull(machine)
                    && isEligibleSingleControlSide(context, sku, machine.getMachineCode())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验指定单控侧是否满足冻结统计或双模配对的静态硬约束。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machineCode 单控侧机台编码
     * @return true-满足约束且在本次窗口内存在可接续时间
     */
    @Override
    public boolean isEligibleSingleControlSide(LhScheduleContext context,
                                               SkuScheduleDTO sku,
                                               String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(machineCode)) {
            return false;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        if (Objects.isNull(machine) || !isSingleControlMachine(context, machineCode)) {
            return false;
        }
        Set<String> notAllowedMachineCodes = LhSpecifyMachineUtil.resolveNotAllowedMachineCodes(
                context, sku.getMaterialCode());
        MouldResourceContext mouldResourceContext = resolveMouldResourceContext(context);
        BigDecimal skuInch = parseInch(sku.getProSize());
        SpecialMaterialMatchResult matchResult = LhSpecialMaterialUtil.resolveMatchResult(context, sku);
        Date windowEndTime = resolveScheduleWindowEndTime(context);
        if (isNotAllowedMachine(notAllowedMachineCodes, machine)) {
            return false;
        }
        MachineAvailabilityReason availabilityReason = resolveMachineAvailabilityReason(
                context, sku, mouldResourceContext, skuInch, matchResult, machine);
        Date referenceTime = resolveAlignedCandidateReferenceTime(context, sku, machine);
        return MachineAvailabilityReason.AVAILABLE == availabilityReason
                && (Objects.isNull(windowEndTime) || Objects.isNull(referenceTime)
                || referenceTime.before(windowEndTime));
    }

    /**
     * 解析当前排程窗口的最终结束时间。
     *
     * @param context 排程上下文
     * @return 最后一个有效班次的结束时间
     */
    private Date resolveScheduleWindowEndTime(LhScheduleContext context) {
        Date windowEndTime = null;
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.nonNull(shift) && Objects.nonNull(shift.getShiftEndDateTime())
                    && (Objects.isNull(windowEndTime) || shift.getShiftEndDateTime().after(windowEndTime))) {
                windowEndTime = shift.getShiftEndDateTime();
            }
        }
        return windowEndTime;
    }

    /**
     * 按当前设备约束筛选候选机台并执行八层软排序。
     *
     * @param context 排程上下文
     * @param sku 待排物料
     * @return 按选机优先级排列的可用机台
     */
    @Override
    public List<MachineScheduleDTO> matchMachines(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!context.isPriorityTraceMuted()) {
            log.debug("匹配可用硫化机台, SKU: {}", sku.getMaterialCode());
        }

        // 1. 从硫化定点机台获取限制作业优先机台和不可作业机台。
        Set<String> limitSpecifyMachineCodes = LhSpecifyMachineUtil.resolveLimitSpecifyMachineCodes(
                context, sku.getMaterialCode());
        Set<String> notAllowedMachineCodes = LhSpecifyMachineUtil.resolveNotAllowedMachineCodes(
                context, sku.getMaterialCode());

        // 2. 候选预检与正式分配共用同一份模具运行态，换下的共用模具不再被历史结果永久占用。
        MouldResourceContext mouldResourceContext = resolveMouldResourceContext(context);
        // 4. 过滤候选机台：状态启用 + 硬性指标匹配 + 模具未被占用。
        // 模套型号匹配作为硬过滤（到货模具不降级），同模壳仍参与同一目标班次内的八层软排序。
        // 这里只保留业务上可承接的机台，不在这里提前决定最终排产量。
        BigDecimal skuInch = parseInch(sku.getProSize());
        SpecialMaterialMatchResult specialMaterialMatchResult =
                LhSpecialMaterialUtil.resolveMatchResult(context, sku);
        if (!context.isPriorityTraceMuted()) {
            log.debug("SKU特殊物料判定, materialCode: {}, special: {}, matchSource: {}, category: {}",
                    sku.getMaterialCode(), specialMaterialMatchResult.isSpecial(),
                    specialMaterialMatchResult.getMatchSource(), specialMaterialMatchResult.getCategoryDisplayText());
        }
        List<MachineScheduleDTO> candidates = new ArrayList<>();
        List<MachineScheduleDTO> stopTimeoutCandidates = new ArrayList<>();
        MachineFilterTrace trace = new MachineFilterTrace(context.getMachineScheduleMap().size());
        // 同一次选机内设备约束固定。只有存在超过阈值的计划时才需按机台和盘点层级核对。
        List<MdmDevicePlanShut> stopPlans = context.getDevicePlanShutList();
        long timeoutMillis = this.resolveStopTimeoutMillis(context);
        boolean hasLongStop = !CollectionUtils.isEmpty(stopPlans) && stopPlans.stream()
                .anyMatch(plan -> this.exceedsStopDuration(plan, timeoutMillis));

        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (machine != null && !StructureEndingContinuationPolicy.allowsNewMachine(context, sku, machine
                    .getMachineCode())) {
                trace.recordFilteredMachine(machine, com.zlt.aps.lh.api.enums.UnscheduledReasonEnum
                        .NO_AVAILABLE_MACHINE.getDescription());
                continue;
            }
            if (Objects.nonNull(machine) && StructureSwitchCandidateScope.isHistoricalMachineReservedForOtherSku(
                    context, sku, machine.getMachineCode())) {
                trace.recordFilteredMachine(machine, I18nUtil.getMessage(
                        "ui.lh.schedule.previousAlternate.structureSwitchMachineReserved"));
                continue;
            }
            if (isNotAllowedMachine(notAllowedMachineCodes, machine)) {
                trace.notAllowedMachineFilteredCount++;
                trace.recordFilteredMachine(machine, "定点机台不可作业");
                continue;
            }
            if (Objects.nonNull(machine)
                    && context.isTemporaryFaultOriginalMachine(sku, machine.getMachineCode())) {
                trace.temporaryFaultOriginalMachineFilteredCount++;
                trace.recordFilteredMachine(machine, "临时故障SKU禁止选回原机台");
                continue;
            }
            if (ContinuationSandBlastRecoveryService.isReplacementMachineReserved(context, sku, machine.getMachineCode())) {
                trace.recordFilteredMachine(machine, "仅喷砂原机等待同料模具置换");
                continue;
            }
            if (ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku)
                    && !ContinuationSandBlastRecoveryService.allowsMachine(context, sku, machine.getMachineCode())) {
                trace.recordFilteredMachine(machine, "仅喷砂恢复只允许原机原模");
                continue;
            }
            // 原机恢复仍须通过完整时间轴、原模清洗结束和资源约束。
            MachineAvailabilityReason availabilityReason = resolveMachineAvailabilityReason(
                    context, sku, mouldResourceContext, skuInch,
                    specialMaterialMatchResult, machine);
            if (MachineAvailabilityReason.AVAILABLE != availabilityReason) {
                String sharedEmbryoRejection = machineSupplyStructureRule.getSharedEmbryoSupplyRejectionReason(
                        context, machine.getMachineCode(), sku);
                if (StringUtils.isNotEmpty(sharedEmbryoRejection)) {
                    trace.recordFilteredMachine(machine, sharedEmbryoRejection);
                } else {
                    trace.recordAvailabilityReason(machine, availabilityReason);
                }
                continue;
            }
            // 长时间停机只在存在其他可用机台时才触发换机，避免唯一候选机台被提前误排除。
            if (hasLongStop && this.hasPlanStopExceededTimeout(context, sku, machine, stopPlans, timeoutMillis)) {
                stopTimeoutCandidates.add(machine);
                continue;
            }
            candidates.add(machine);
        }
        if (CollectionUtils.isEmpty(candidates) && !CollectionUtils.isEmpty(stopTimeoutCandidates)) {
            candidates.addAll(stopTimeoutCandidates);
        } else {
            for (MachineScheduleDTO machine : stopTimeoutCandidates) {
                trace.recordAvailabilityReason(machine, MachineAvailabilityReason.STOP_TIMEOUT);
            }
        }

        // 单控/普通机台约束是类型规则：试制单模强约束单控单边，试制双模单控必须L/R整组，
        // 量试/小批量保留合法单控与普通机台，正规单控按冻结模式收敛粒度。
        // 该规则只处理候选集合，不在此消费机台；最终是否占用仍由 S4.5 换模、首检和产能结果决定。
        candidates = applySingleControlReservationRule(context, sku, candidates, trace);

        /*
         * 5. 硬过滤后只执行业务确认的八层软排序。真实可开产时间与目标班次由新增主链
         * 使用完整设备时间轴统一计算；本策略不再构造近似生产窗口或班次距离档。
         */
        this.sortCandidates(context, candidates, sku);
        this.traceMachineCandidatesByEightLevels(
                context, sku, specialMaterialMatchResult, candidates, trace);

        if (CollectionUtils.isEmpty(candidates) && !context.isPriorityTraceMuted()) {
            log.warn("SKU候选机台为空, materialCode: {}, SKU类型: {}, 规格: {}, 寸口: {}, 特殊分类: {}, 机台总数: {}, 不可作业过滤: {}, 禁用过滤: {}, 超时停机过滤: {}, 寸口过滤: {}, 模套过滤: {}, 特殊支持过滤: {}, 模具过滤: {}, 单控规则过滤: {}, 限制作业优先机台: {}",
                    sku.getMaterialCode(), resolveSkuTypeDesc(sku), sku.getSpecCode(), sku.getProSize(),
                    specialMaterialMatchResult.getCategoryDisplayText(), trace.totalMachineCount,
                    trace.notAllowedMachineFilteredCount,
                    trace.disabledCount, trace.stopTimeoutCount, trace.inchMismatchCount,
                    trace.mouldSetMismatchCount, trace.resolveSpecialSupportFilteredCount(),
                    trace.mouldConflictCount, trace.singleControlRuleFilteredCount, limitSpecifyMachineCodes);
        }
        if (!context.isPriorityTraceMuted()) {
            log.info("SKU可用机台匹配完成, materialCode: {}, special: {}, category: {}, 候选机台数: {}",
                    sku.getMaterialCode(), specialMaterialMatchResult.isSpecial(),
                    specialMaterialMatchResult.getCategoryDisplayText(), candidates.size());
        }
        return candidates;
    }

    /**
     * 反向校验指定机台是否可以承接当前 SKU。
     *
     * <p>普通机台只校验自身；正规单控整机只额外校验同一物理机台的配对侧。
     * 本方法不会为了单控判断再次扫描 {@code machineScheduleMap}，正向和反向入口共同复用
     * {@link #resolveMachineAvailabilityReason} 以及相同的定点和占用约束。</p>
     *
     * @param context 排程上下文
     * @param machine 指定机台
     * @param sku 待校验 SKU
     * @return 无副作用反向匹配结果
     */
    @Override
    public MachineSkuMatchResult matchSkuOnMachine(LhScheduleContext context,
                                                   MachineScheduleDTO machine,
                                                   SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(machine) || Objects.isNull(sku)
                || StringUtils.isEmpty(machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, "排程上下文、机台或SKU为空");
        }
        if (!StructureEndingContinuationPolicy.allowsNewMachine(context, sku, machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, com.zlt.aps.lh.api.enums.UnscheduledReasonEnum
                    .NO_AVAILABLE_MACHINE.getDescription());
        }
        // 指定后料尚未承接时保护其原机台，其他 SKU 不能借普通竞争覆盖该关系。
        if (StructureSwitchCandidateScope.isHistoricalMachineReservedForOtherSku(
                context, sku, machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, I18nUtil.getMessage(
                    "ui.lh.schedule.previousAlternate.structureSwitchMachineReserved"));
        }
        // 先校验结构去向与专供机允许结构，拒绝发生在任何资源扣减前。
        MachineSkuMatchResult supplyStructureMatch = this.matchSupplyStructureConstraint(
                context, machine, sku);
        if (!supplyStructureMatch.isMatched()) {
            return supplyStructureMatch;
        }
        Set<String> notAllowedMachineCodes = LhSpecifyMachineUtil.resolveNotAllowedMachineCodes(
                context, sku.getMaterialCode());
        MachineSkuMatchResult primaryMatch = this.matchSingleMachineHardConstraints(
                context, sku, machine, notAllowedMachineCodes);
        if (!primaryMatch.isMatched()) {
            return primaryMatch;
        }
        boolean singleControlMachine = isSingleControlMachine(context, machine.getMachineCode());
        boolean wholeMachineGranularity = singleControlMachine
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku);
        if (isTrialConstructionStage(sku)
                && LhSingleControlMachineUtil.isSingleSideGranularitySku(context, sku)
                && !singleControlMachine) {
            return MachineSkuMatchResult.failed(machine, sku, "试制SKU单模只能使用单控单边");
        }

        MachineScheduleDTO effectiveMachine = machine;
        List<String> declaredMachineCodes = new ArrayList<String>(wholeMachineGranularity ? 2 : 1);
        if (wholeMachineGranularity) {
            String leftMachineCode = LhSingleControlMachineUtil.resolveLeftMachineCode(
                    machine.getMachineCode());
            String rightMachineCode = LhSingleControlMachineUtil.resolveRightMachineCode(
                    machine.getMachineCode());
            MachineScheduleDTO leftMachine = context.getMachineScheduleMap().get(leftMachineCode);
            MachineScheduleDTO rightMachine = context.getMachineScheduleMap().get(rightMachineCode);
            if (Objects.isNull(leftMachine) || Objects.isNull(rightMachine)) {
                return MachineSkuMatchResult.failed(machine, sku, "单控整机L/R运行态不完整");
            }
            MachineSkuMatchResult leftMatch = this.matchSingleMachineHardConstraints(
                    context, sku, leftMachine, notAllowedMachineCodes);
            MachineSkuMatchResult rightMatch = this.matchSingleMachineHardConstraints(
                    context, sku, rightMachine, notAllowedMachineCodes);
            if (!leftMatch.isMatched() || !rightMatch.isMatched()) {
                String failureReason = !leftMatch.isMatched()
                        ? "单控整机左侧未通过硬约束：" + leftMatch.getFailureReason()
                        : "单控整机右侧未通过硬约束：" + rightMatch.getFailureReason();
                return MachineSkuMatchResult.failed(machine, sku, failureReason);
            }
            if (hasUnfinishedOtherSkuAssignment(context, sku, leftMachineCode)
                    || hasUnfinishedOtherSkuAssignment(context, sku, rightMachineCode)) {
                return MachineSkuMatchResult.failed(machine, sku, "单控整机L/R存在未结束的其他SKU占用");
            }
            effectiveMachine = leftMachine;
            declaredMachineCodes.add(leftMachineCode);
            declaredMachineCodes.add(rightMachineCode);
        } else {
            declaredMachineCodes.add(machine.getMachineCode());
        }

        Map<String, MachinePriorityMetricSnapshot> metricSnapshotMap =
                this.captureMachinePriorityMetricSnapshots(
                        context, sku, Collections.singletonList(effectiveMachine));
        MachinePriorityMetricSnapshot metricSnapshot =
                metricSnapshotMap.get(effectiveMachine.getMachineCode());
        MachineSkuMatchLevel matchLevel = this.resolveMachineSkuMatchLevel(metricSnapshot);
        return MachineSkuMatchResult.matched(
                effectiveMachine, sku, declaredMachineCodes, matchLevel, metricSnapshot);
    }

    /**
     * 校验结构去向、专供机承接范围和共用胎胚原在机范围，输出真实拒绝原因。
     *
     * @param context 排程上下文
     * @param machine 当前候选硫化机
     * @param sku 当前候选SKU
     * @return 匹配结果；未命中专供限制时返回通过，仅不合格Machine-SKU组合返回失败
     */
    private MachineSkuMatchResult matchSupplyStructureConstraint(
            LhScheduleContext context, MachineScheduleDTO machine, SkuScheduleDTO sku) {
        if (machineSupplyStructureRule.canMachineSelectStructure(
                context, machine.getMachineCode(), sku)) {
            return MachineSkuMatchResult.matched(
                    machine, sku, Collections.emptyList(), null, null);
        }
        Set<String> formingMachines = machineSupplyStructureRule.getFormingMachines(
                context, sku);
        Set<String> suppliedFormingMachines = machineSupplyStructureRule.getSuppliedFormingMachines(
                context, machine.getMachineCode());
        String failureReason = new StringBuilder(192)
                .append("结构与专供硫化机双向准入不匹配，结构=")
                .append(sku.getStructureName())
                .append("，成型机=").append(formingMachines)
                .append("，允许专供硫化机=").append(machineSupplyStructureRule.getPreferredLhMachines(context, sku))
                .append("，机台专供成型机=").append(suppliedFormingMachines)
                .append("，机台允许结构=").append(machineSupplyStructureRule
                        .getAllowedStructuresForMachine(context, machine.getMachineCode(), sku))
                .toString();
        String sharedEmbryoRejection = machineSupplyStructureRule.getSharedEmbryoSupplyRejectionReason(
                context, machine.getMachineCode(), sku);
        if (StringUtils.isNotEmpty(sharedEmbryoRejection)) {
            // 结构允许但胎胚范围拒绝时保留真实原因，避免未排详情误报为结构不匹配。
            failureReason = sharedEmbryoRejection;
        }
        if (!context.isPriorityTraceMuted()) {
            log.info("[专供结构约束] 过滤SKU, factoryCode: {}, batchNo: {}, scheduleDate: {}, "
                            + "machineCode: {}, materialCode: {}, productStatus: {}, skuStructure: {}, "
                            + "formingMachines: {}, suppliedFormingMachines: {}, reason: {}",
                    context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(),
                    machine.getMachineCode(), sku.getMaterialCode(), sku.getProductStatus(), sku.getStructureName(),
                    formingMachines, suppliedFormingMachines, failureReason);
        }
        return MachineSkuMatchResult.failed(machine, sku, failureReason);
    }

    /**
     * 校验一台运行态机台的公共硬约束。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 指定机台
     * @param notAllowedMachineCodes 当前 SKU 不可作业机台
     * @return 仅表示单台硬约束的匹配结果
     */
    private MachineSkuMatchResult matchSingleMachineHardConstraints(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Set<String> notAllowedMachineCodes) {
        if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, "指定机台不存在");
        }
        if (isNotAllowedMachine(notAllowedMachineCodes, machine)) {
            return MachineSkuMatchResult.failed(machine, sku, "指定机台命中SKU定点不可作业限制");
        }
        if (context.isTemporaryFaultOriginalMachine(sku, machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, "临时故障SKU禁止选回原故障机台");
        }
        if (ContinuationSandBlastRecoveryService.isReplacementMachineReserved(context, sku, machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, "仅喷砂原机等待同料模具置换");
        }
        if (ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku)
                && !ContinuationSandBlastRecoveryService.allowsMachine(context, sku, machine.getMachineCode())) {
            return MachineSkuMatchResult.failed(machine, sku, "仅喷砂恢复只允许原机原模");
        }
        // 同料原机回装仍须等待来源原模清洗完成并通过全部资源约束。
        MouldResourceContext mouldResourceContext = resolveMouldResourceContext(context);
        BigDecimal skuInch = parseInch(sku.getProSize());
        SpecialMaterialMatchResult specialMaterialMatchResult =
                LhSpecialMaterialUtil.resolveMatchResult(context, sku);
        MachineAvailabilityReason availabilityReason = resolveMachineAvailabilityReason(
                context, sku, mouldResourceContext, skuInch,
                specialMaterialMatchResult, machine);
        if (MachineAvailabilityReason.AVAILABLE != availabilityReason) {
            return MachineSkuMatchResult.failed(
                    machine, sku, resolveSpecifiedMachineFailureReason(availabilityReason));
        }
        if (hasPlanStopExceededTimeout(context, sku, machine)
                && hasOtherHardAvailableMachineWithoutStopTimeout(
                context, sku, machine, notAllowedMachineCodes,
                mouldResourceContext, skuInch, specialMaterialMatchResult)) {
            return MachineSkuMatchResult.failed(machine, sku, "计划停机超过自动换机阈值");
        }
        return MachineSkuMatchResult.matched(
                machine, sku, Collections.singletonList(machine.getMachineCode()),
                MachineSkuMatchLevel.NEAR_INCH, null);
    }

    /**
     * 判断当前超时停机机台以外是否还存在可承接SKU的常规候选。
     *
     * <p>正向 {@code matchMachines} 只有在全部候选均因超时停机被暂存时才回落；
     * 反向指定机台校验复用同一边界，存在其它常规候选时不得选择超时停机机台。
     * 单控L/R属于同一物理机台组，判断其它候选时整体排除，避免配对侧被误认为其它候选。</p>
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param targetMachine 当前反向校验机台
     * @param notAllowedMachineCodes 当前SKU不可作业机台
     * @param mouldResourceContext 模具运行态
     * @param skuInch SKU寸口
     * @param specialMaterialMatchResult 特殊物料匹配结果
     * @return true-存在其它未超时停机候选；false-当前机台可按唯一候选回落
     */
    private boolean hasOtherHardAvailableMachineWithoutStopTimeout(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO targetMachine,
            Set<String> notAllowedMachineCodes,
            MouldResourceContext mouldResourceContext,
            BigDecimal skuInch,
            SpecialMaterialMatchResult specialMaterialMatchResult) {
        String targetPhysicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                targetMachine.getMachineCode());
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
                continue;
            }
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                    machine.getMachineCode());
            if (StringUtils.equals(targetPhysicalMachineCode, physicalMachineCode)) {
                continue;
            }
            if (isNotAllowedMachine(notAllowedMachineCodes, machine)
                    || hasPlanStopExceededTimeout(context, sku, machine)) {
                continue;
            }
            MachineAvailabilityReason availabilityReason = resolveMachineAvailabilityReason(
                    context, sku, mouldResourceContext, skuInch,
                    specialMaterialMatchResult, machine);
            if (MachineAvailabilityReason.AVAILABLE == availabilityReason) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把正向选机已使用的软指标快照归一为反向六层匹配。
     *
     * @param metricSnapshot 单台软指标快照
     * @return 最高命中的通用匹配层级
     */
    private MachineSkuMatchLevel resolveMachineSkuMatchLevel(
            MachinePriorityMetricSnapshot metricSnapshot) {
        if (Objects.isNull(metricSnapshot)) {
            return MachineSkuMatchLevel.NEAR_INCH;
        }
        if (metricSnapshot.getEmbryoMatchScore() == 0) {
            return MachineSkuMatchLevel.SAME_EMBRYO;
        }
        if (metricSnapshot.getMouldShellMatchScore() == 0) {
            return MachineSkuMatchLevel.SAME_MOULD_SHELL;
        }
        if (metricSnapshot.getSpecMatchScore() == 0) {
            return MachineSkuMatchLevel.SAME_SPEC;
        }
        if (metricSnapshot.getCapsuleScore() == 0) {
            return MachineSkuMatchLevel.SAME_CAPSULE_GROUP;
        }
        if (metricSnapshot.getProSizeMatchScore() == 0) {
            return MachineSkuMatchLevel.SAME_INCH;
        }
        return MachineSkuMatchLevel.NEAR_INCH;
    }

    /**
     * 校验调用方指定的机台，供置换等已有固定组合入口复用。
     *
     * <p>本方法只跳过普通选机的八层软排序和新增主链逐班筛选，定点不可作业、
     * 机台状态、寸口、模套、特殊材料、模具占用以及单控整机/单边规则仍与普通新增选机一致。
     * 正规双模SKU指定单控右侧时，单控规则以左侧作为物理整机代表返回，后续排产仍会同步占用
     * L/R两侧，因此没有改变历史指定的物理机台关系。</p>
     *
     * @param context 排程上下文
     * @param sku 待排产SKU
     * @param machineCode 历史计划指定机台编码
     * @return 指定机台硬约束匹配结果
     */
    @Override
    public SpecifiedMachineMatchResult matchSpecifiedMachine(LhScheduleContext context,
                                                             SkuScheduleDTO sku,
                                                             String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(machineCode)) {
            return SpecifiedMachineMatchResult.failed("排程上下文、SKU或指定机台编码为空");
        }
        MachineScheduleDTO specifiedMachine = context.getMachineScheduleMap().get(machineCode);
        if (Objects.isNull(specifiedMachine)) {
            return SpecifiedMachineMatchResult.failed("本批次不存在历史指定机台");
        }
        /*
         * 历史指定机台与机台驱动反向匹配共用同一个单机硬约束入口。
         * 正规单控整机只额外读取 L/R 配对侧，禁止再次全量扫描机台。
         */
        MachineSkuMatchResult reverseMatch = this.matchSkuOnMachine(
                context, specifiedMachine, sku);
        if (!reverseMatch.isMatched()) {
            return SpecifiedMachineMatchResult.failed(reverseMatch.getFailureReason());
        }
        return SpecifiedMachineMatchResult.success(reverseMatch.getMachine());
    }

    /**
     * 从单控规则过滤结果中解析指定机台。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param specifiedMachineCode 历史指定机台编码
     * @param candidates 单控规则过滤后的候选
     * @return 实际交给排产主链的候选机台
     */
    private MachineScheduleDTO resolveSpecifiedMachineFromFilteredCandidates(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            String specifiedMachineCode,
            List<MachineScheduleDTO> candidates) {
        if (CollectionUtils.isEmpty(candidates)) {
            return null;
        }
        for (MachineScheduleDTO candidate : candidates) {
            if (Objects.nonNull(candidate)
                    && StringUtils.equals(specifiedMachineCode, candidate.getMachineCode())) {
                return candidate;
            }
        }
        if (!LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)) {
            return null;
        }
        String specifiedPhysicalMachine =
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(specifiedMachineCode);
        for (MachineScheduleDTO candidate : candidates) {
            if (Objects.nonNull(candidate)
                    && StringUtils.equals(specifiedPhysicalMachine,
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(candidate.getMachineCode()))) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 将机台硬过滤枚举转换为可对账的中文失败原因。
     *
     * @param reason 机台不可用原因
     * @return 中文失败原因
     */
    private String resolveSpecifiedMachineFailureReason(MachineAvailabilityReason reason) {
        if (MachineAvailabilityReason.SUPPLY_STRUCTURE_MISMATCH == reason) {
            return "结构与专供硫化机双向准入不匹配";
        }
        if (MachineAvailabilityReason.DISABLED == reason) {
            return "历史指定机台已禁用";
        }
        if (MachineAvailabilityReason.INCH_MISMATCH == reason) {
            return "SKU寸口超出历史指定机台范围";
        }
        if (MachineAvailabilityReason.MOULD_SET_MISMATCH == reason) {
            return "SKU模壳型号与历史指定机台模套不兼容";
        }
        if (MachineAvailabilityReason.SPECIAL_195_UNSUPPORTED == reason
                || MachineAvailabilityReason.SPECIAL_225_UNSUPPORTED == reason
                || MachineAvailabilityReason.SPECIAL_CHIP_UNSUPPORTED == reason
                || MachineAvailabilityReason.SPECIAL_CATEGORY_UNSUPPORTED == reason) {
            return "历史指定机台不支持SKU特殊材料分类";
        }
        if (MachineAvailabilityReason.CONTINUOUS_STOP_HOLD == reason) {
            return "历史指定机台被续作停产保机计划占用";
        }
        if (MachineAvailabilityReason.MOULD_CONFLICT == reason) {
            return "目标SKU可用模具已被占用";
        }
        if (MachineAvailabilityReason.STOP_TIMEOUT == reason) {
            return "历史指定机台停机时间超过可排阈值";
        }
        return "历史指定机台未通过现有硬约束";
    }

    /**
     * 对单控拆分机台执行SKU类型约束。
     * <p>试制单模只保留单边单控候选；试制双模保留L/R整组与普通机台；
     * 量试/小批量保留合法单控与普通候选；正规单控候选按冻结模式收敛为单边或L/R整机。
     * 这里仅形成合法候选，不决定最终顺序；正式优先级由真实可开产时间确定目标班次后，
     * 在该班候选内执行统一八层软排序。</p>
     *
     * <p>业务边界：这里不做新增排序重排，不让后续试制/量试反向抢占当前 SKU 的全局顺序；
     * 只在当前 SKU 已轮到选机时，按类型决定单控和普通候选是否保留。</p>
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param candidates 原候选机台
     * @param trace 过滤跟踪
     * @return 处理后的候选机台
     */
    private List<MachineScheduleDTO> applySingleControlReservationRule(LhScheduleContext context,
                                                                       SkuScheduleDTO sku,
                                                                       List<MachineScheduleDTO> candidates,
                                                                       MachineFilterTrace trace) {
        if (CollectionUtils.isEmpty(candidates) || Objects.isNull(sku)) {
            return candidates;
        }
        List<MachineScheduleDTO> singleControlCandidates = new ArrayList<>(2);
        List<MachineScheduleDTO> normalCandidates = new ArrayList<>(candidates.size());
        for (MachineScheduleDTO candidate : candidates) {
            if (Objects.isNull(candidate)) {
                continue;
            }
            if (isSingleControlMachine(context, candidate.getMachineCode())) {
                // 单控基准机台已拆成 L/R 运行态机台，候选侧别和班产在后续产能阶段继续按运行态口径处理。
                singleControlCandidates.add(candidate);
                continue;
            }
            normalCandidates.add(candidate);
        }
        // 没有单控候选时无需读取模式快照，普通机台选机链保持原有行为。
        List<MachineScheduleDTO> effectiveSingleControlCandidates =
                !CollectionUtils.isEmpty(singleControlCandidates)
                        && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                ? resolveWholeSingleControlCandidates(context, sku, singleControlCandidates)
                : singleControlCandidates;
        List<MachineScheduleDTO> filteredCandidates = resolveCandidatesBySkuType(
                context, sku, effectiveSingleControlCandidates, normalCandidates);
        markTypeRuleBlocked(context, sku, candidates, filteredCandidates, trace);
        recordSingleControlRuleTrace(trace, candidates, filteredCandidates, context, sku);
        logSingleControlCandidateDecision(context, sku, candidates, filteredCandidates, trace);
        if (filteredCandidates.size() != candidates.size()) {
            log.info("SKU选机台单控约束过滤, materialCode: {}, SKU类型: {}, 初始候选: {}, 过滤后候选: {}, "
                            + "待排试制SKU: {}, 待排量试SKU: {}, 待排小批量SKU: {}, 待排正规SKU: {}",
                    sku.getMaterialCode(), resolveSkuTypeDesc(sku),
                    candidates.size(), filteredCandidates.size(),
                    context.getPendingTrialNewSpecSkuCount(),
                    context.getPendingMassTrialNewSpecSkuCount(),
                    context.getPendingSmallBatchNewSpecSkuCount(),
                    context.getPendingFormalNewSpecSkuCount());
        }
        return filteredCandidates;
    }

    /**
     * 将正规 SKU 的单控 L/R 候选收敛成物理整机候选。
     * <p>正规 SKU 不能单边上机，因此只有左右两侧都已经通过前置硬过滤、且当前排程运行态没有被其它 SKU
     * 占用时，才保留一个左侧代表候选。代表候选只用于排序和后续入口传递，真正结果写入仍需同步生成 L/R 两条。</p>
     *
     * @param context 排程上下文
     * @param sku 待排正规 SKU
     * @param singleControlCandidates 单边候选集合
     * @return 整机候选集合，每个物理单控机台最多返回一个左侧代表
     */
    private List<MachineScheduleDTO> resolveWholeSingleControlCandidates(LhScheduleContext context,
                                                                         SkuScheduleDTO sku,
                                                                         List<MachineScheduleDTO> singleControlCandidates) {
        return this.resolveWholeSingleControlCandidates(
                context, sku, singleControlCandidates, false);
    }

    /**
     * 将单控 L/R 候选收敛为物理整机代表。
     *
     * <p>正式选机传 {@code ignoreOtherSkuOccupation=false}，完整保留原有其它 SKU 未释放占用过滤；
     * 日志诊断传 {@code true} 时只跳过这一项占用条件，其余 L/R 硬约束、SKU 单控粒度和
     * 后续无副作用产能试算仍全部生效。该参数只服务日志快照，不得用于正式候选。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待排 SKU
     * @param singleControlCandidates 已通过单边硬约束的候选
     * @param ignoreOtherSkuOccupation 是否仅在日志诊断中忽略其它 SKU 占用
     * @return 每个物理单控机台最多一个左侧代表
     */
    private List<MachineScheduleDTO> resolveWholeSingleControlCandidates(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> singleControlCandidates,
            boolean ignoreOtherSkuOccupation) {
        if (CollectionUtils.isEmpty(singleControlCandidates)) {
            return singleControlCandidates;
        }
        Map<String, MachineScheduleDTO> candidateMap = new HashMap<>(singleControlCandidates.size());
        for (MachineScheduleDTO candidate : singleControlCandidates) {
            if (Objects.nonNull(candidate) && StringUtils.isNotEmpty(candidate.getMachineCode())) {
                candidateMap.put(candidate.getMachineCode(), candidate);
            }
        }
        List<MachineScheduleDTO> wholeMachineCandidates = new ArrayList<>(singleControlCandidates.size());
        Set<String> processedPhysicalMachineSet = new HashSet<>(singleControlCandidates.size());
        for (MachineScheduleDTO candidate : singleControlCandidates) {
            if (Objects.isNull(candidate) || StringUtils.isEmpty(candidate.getMachineCode())) {
                continue;
            }
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(candidate.getMachineCode());
            if (StringUtils.isEmpty(physicalMachineCode) || processedPhysicalMachineSet.contains(physicalMachineCode)) {
                continue;
            }
            processedPhysicalMachineSet.add(physicalMachineCode);
            String leftMachineCode = LhSingleControlMachineUtil.resolveLeftMachineCode(candidate.getMachineCode());
            String rightMachineCode = LhSingleControlMachineUtil.resolveRightMachineCode(candidate.getMachineCode());
            MachineScheduleDTO leftMachine = candidateMap.get(leftMachineCode);
            MachineScheduleDTO rightMachine = candidateMap.get(rightMachineCode);
            if (Objects.isNull(leftMachine) || Objects.isNull(rightMachine)) {
                log.debug("双模SKU单控整机候选过滤, materialCode: {}, physicalMachine: {}, leftExists: {}, rightExists: {}, reason: {}",
                        sku.getMaterialCode(), physicalMachineCode, Objects.nonNull(leftMachine), Objects.nonNull(rightMachine),
                        "L/R两侧未同时通过硬性机台约束");
                continue;
            }
            // 双模候选检查：L/R任一侧存在未结束的其它SKU占用时才过滤。
            // 如果已登记结果有specEndTime，说明机台有明确释放时间，
            // 下游resolveMachineOccupationEndTime会取L/R两侧较晚的specEndTime作为新SKU开工基准。
            if (!ignoreOtherSkuOccupation
                    && (hasUnfinishedOtherSkuAssignment(context, sku, leftMachineCode)
                    || hasUnfinishedOtherSkuAssignment(context, sku, rightMachineCode))) {
                log.info("双模SKU单控整机候选过滤, materialCode: {}, physicalMachine: {}, leftMachine: {}, rightMachine: {}, reason: {}",
                        sku.getMaterialCode(), physicalMachineCode, leftMachineCode, rightMachineCode,
                        "L/R任一侧存在未结束的其它SKU占用");
                continue;
            }
            wholeMachineCandidates.add(leftMachine);
        }
        return wholeMachineCandidates;
    }

    /**
     * 判断单控某一侧是否已被其它 SKU 的当前排程结果占用。
     * <p>正规 SKU 整机候选要求左右两侧同进同出；若任一侧已登记其它物料结果，
     * 当前物理单控机台不能再作为正规 SKU 候选，避免左右模混排。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待排 SKU
     * @param machineCode 机台编码
     * @return true-已被其它 SKU 占用
     */
    private boolean hasOtherSkuAssignment(LhScheduleContext context, SkuScheduleDTO sku, String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return false;
        }
        List<LhScheduleResult> assignedResults = context.getMachineAssignmentMap().get(machineCode);
        if (CollectionUtils.isEmpty(assignedResults)) {
            return false;
        }
        for (LhScheduleResult assignedResult : assignedResults) {
            if (shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)) {
                continue;
            }
            if (Objects.isNull(assignedResult) || StringUtils.isEmpty(assignedResult.getMaterialCode())) {
                return true;
            }
            if (!StringUtils.equals(sku.getMaterialCode(), assignedResult.getMaterialCode())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单控某一侧是否存在未结束的其它SKU排产结果占用。
     * <p>双模 SKU 整机候选要求左右两侧同步使用。如果某一侧已有其它 SKU 的排产结果
     * 但该结果已设置 specEndTime（表示机台在该时间后释放），则不视为占用——
     * 下游 resolveMachineOccupationEndTime 会取 L/R 两侧较晚的 specEndTime
     * 作为新 SKU 的最早开工时间。只有当结果未设置 specEndTime（异常占位或仍在生产中）
     * 时才阻止候选。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待排 SKU
     * @param machineCode 机台编码
     * @return true-存在未结束的其它SKU占用；false-机台已释放或无其它SKU占用
     */
    private boolean hasUnfinishedOtherSkuAssignment(LhScheduleContext context, SkuScheduleDTO sku, String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return false;
        }
        List<LhScheduleResult> assignedResults = context.getMachineAssignmentMap().get(machineCode);
        if (CollectionUtils.isEmpty(assignedResults)) {
            return false;
        }
        for (LhScheduleResult assignedResult : assignedResults) {
            if (shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)) {
                continue;
            }
            if (Objects.isNull(assignedResult) || StringUtils.isEmpty(assignedResult.getMaterialCode())) {
                return true;
            }
            if (!StringUtils.equals(sku.getMaterialCode(), assignedResult.getMaterialCode())) {
                // 不同SKU的结果：如果specEndTime已设置，说明机台有明确释放时间，
                // 下游会基于该时间计算新SKU的开工时间（含换模），不视为未结束占用。
                if (Objects.nonNull(assignedResult.getSpecEndTime())) {
                    continue;
                }
                // specEndTime未设置，说明结果异常或仍在生产中，阻止候选。
                return true;
            }
        }
        return false;
    }

    /**
     * 记录本次无候选是否由SKU类型机台约束触发。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param originalCandidates 原始候选
     * @param filteredCandidates 过滤后候选
     * @param trace 过滤跟踪
     */
    private void markTypeRuleBlocked(LhScheduleContext context,
                                     SkuScheduleDTO sku,
                                     List<MachineScheduleDTO> originalCandidates,
                                     List<MachineScheduleDTO> filteredCandidates,
                                     MachineFilterTrace trace) {
        if (context == null || sku == null) {
            return;
        }
        boolean blocked = !CollectionUtils.isEmpty(originalCandidates)
                && CollectionUtils.isEmpty(filteredCandidates);
        context.getNewSpecTypeRuleBlockedMap().put(sku, blocked);
    }

    /**
     * 根据SKU类型过滤候选机台。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param singleControlCandidates 单控候选
     * @param normalCandidates 普通候选
     * @return 过滤后的候选
     */
    private List<MachineScheduleDTO> resolveCandidatesBySkuType(LhScheduleContext context,
                                                                SkuScheduleDTO sku,
                                                                List<MachineScheduleDTO> singleControlCandidates,
                                                                List<MachineScheduleDTO> normalCandidates) {
        if (isTrialConstructionStage(sku)) {
            if (!LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)) {
                // 试制单模只能使用单控单边；快照缺失时保持原有从严口径，不允许误落普通机台。
                return singleControlCandidates;
            }
            // 试制双模保留已收敛的L/R整组和普通机台，后续统一按目标班次及八层软排序选机。
            List<MachineScheduleDTO> retainedCandidates = new ArrayList<>(
                    singleControlCandidates.size() + normalCandidates.size());
            retainedCandidates.addAll(singleControlCandidates);
            retainedCandidates.addAll(normalCandidates);
            return retainedCandidates;
        }
        if (isMassTrialSku(sku) || isSmallBatchSku(sku)) {
            // 量试/小批量同时保留合法单控和普通机台，不再附加机台类型软优先级。
            List<MachineScheduleDTO> retainedCandidates = new ArrayList<>(
                    singleControlCandidates.size() + normalCandidates.size());
            retainedCandidates.addAll(singleControlCandidates);
            retainedCandidates.addAll(normalCandidates);
            return retainedCandidates;
        }
        if (!CollectionUtils.isEmpty(normalCandidates)) {
            // 正规SKU同时保留普通和合法单控候选；机台类型只做硬准入，不参与后续软排序。
            return mergeMachineTypeCandidates(singleControlCandidates, normalCandidates);
        }
        // 正规SKU仅剩单控候选时，也只能使用已经成组的单控整机候选。
        return singleControlCandidates;
    }

    /**
     * 合并普通机台与合法单控机台候选。
     * <p>本方法只恢复候选全集，不表达机台类型优先级；调用方随后执行完整八层软排序，
     * 最终顺序由业务指标、统一参考收尾时间和机台编码决定。</p>
     *
     * @param singleControlCandidates 单控候选
     * @param normalCandidates 普通候选
     * @return 合并后的合法候选列表
     */
    private List<MachineScheduleDTO> mergeMachineTypeCandidates(List<MachineScheduleDTO> singleControlCandidates,
                                                                List<MachineScheduleDTO> normalCandidates) {
        List<MachineScheduleDTO> retainedCandidates = new ArrayList<>(
                singleControlCandidates.size() + normalCandidates.size());
        retainedCandidates.addAll(normalCandidates);
        retainedCandidates.addAll(singleControlCandidates);
        return retainedCandidates;
    }

    /**
     * 记录单控/普通机台类型约束过滤明细。
     *
     * @param trace 过滤跟踪
     * @param originalCandidates 原候选
     * @param filteredCandidates 过滤后候选
     * @param sku 待排SKU
     */
    private void recordSingleControlRuleTrace(MachineFilterTrace trace,
                                              List<MachineScheduleDTO> originalCandidates,
                                              List<MachineScheduleDTO> filteredCandidates,
                                              LhScheduleContext context,
                                              SkuScheduleDTO sku) {
        if (trace == null || CollectionUtils.isEmpty(originalCandidates)) {
            return;
        }
        Set<String> retainedMachineCodes = filteredCandidates.stream()
                .filter(Objects::nonNull)
                .map(MachineScheduleDTO::getMachineCode)
                .collect(Collectors.toSet());
        for (MachineScheduleDTO candidate : originalCandidates) {
            if (candidate == null || retainedMachineCodes.contains(candidate.getMachineCode())) {
                continue;
            }
            trace.singleControlRuleFilteredCount++;
            trace.recordFilteredMachine(candidate, resolveSingleControlFilteredReason(context, sku, candidate));
        }
    }

    /**
     * 解析单控约束过滤原因。
     *
     * @param sku SKU
     * @param machine 机台
     * @return 过滤原因
     */
    private String resolveSingleControlFilteredReason(LhScheduleContext context,
                                                      SkuScheduleDTO sku,
                                                      MachineScheduleDTO machine) {
        boolean singleControlMachine = machine != null
                && LhSingleControlMachineUtil.isSingleMouldMachine(machine.getMachineCode());
        if (isTrialConstructionStage(sku)
                && LhSingleControlMachineUtil.isSingleSideGranularitySku(context, sku)
                && !singleControlMachine) {
            return "试制SKU单模禁止使用普通机台";
        }
        if (isTrialConstructionStage(sku)
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                && singleControlMachine) {
            return "试制SKU双模使用单控机台时必须L/R整组通过";
        }
        if (isMassTrialSku(sku) && !singleControlMachine) {
            return "量试SKU保留普通和合法单控候选，机台类型不参与软排序";
        }
        if (isSmallBatchSku(sku) && !singleControlMachine) {
            return "小批量SKU保留普通和合法单控候选，机台类型不参与软排序";
        }
        if (isFormalSku(sku) && singleControlMachine) {
            return "正规SKU使用单控机台必须L/R整机同步，单边候选已过滤";
        }
        return "SKU类型机台约束";
    }

    /**
     * 输出单控机台候选诊断日志，便于排查不同类型SKU的单控/普通机台回落链路。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param originalCandidates 原候选
     * @param filteredCandidates 过滤后候选
     * @param trace 过滤跟踪
     */
    private void logSingleControlCandidateDecision(LhScheduleContext context,
                                                   SkuScheduleDTO sku,
                                                   List<MachineScheduleDTO> originalCandidates,
                                                   List<MachineScheduleDTO> filteredCandidates,
                                                   MachineFilterTrace trace) {
        if (sku == null || CollectionUtils.isEmpty(originalCandidates)) {
            return;
        }
        boolean needLog = sku.isSmallBatchValidation()
                || isMassTrialSku(sku)
                || isTrialConstructionStage(sku)
                || containsTrackedSingleControlMachine(context, originalCandidates)
                || containsTrackedSingleControlMachine(context, filteredCandidates);
        if (!needLog) {
            return;
        }
        log.info("SKU单控候选诊断, materialCode: {}, skuType: {}, surplusQty: {}, smallBatchTotalQtyThreshold: {}, isSmallBatch: {}, "
                        + "待排小批量SKU数: {}, 原候选: {}, 过滤后候选: {}, K1501L入候选: {}, K1501R入候选: {}, K1501L保留: {}, K1501R保留: {}, 过滤明细: {}",
                sku.getMaterialCode(), resolveSkuTypeDesc(sku), sku.getSurplusQty(),
                resolveSmallBatchThreshold(context), sku.isSmallBatchValidation(),
                context == null ? 0 : context.getPendingSmallBatchNewSpecSkuCount(),
                joinMachineCodes(originalCandidates), joinMachineCodes(filteredCandidates),
                containsMachineCode(originalCandidates, "K1501L"),
                containsMachineCode(originalCandidates, "K1501R"),
                containsMachineCode(filteredCandidates, "K1501L"),
                containsMachineCode(filteredCandidates, "K1501R"),
                CollectionUtils.isEmpty(trace.filteredMachineMessages)
                        ? "-" : String.join("; ", trace.filteredMachineMessages));
    }

    private boolean containsTrackedSingleControlMachine(LhScheduleContext context,
                                                        List<MachineScheduleDTO> candidates) {
        return containsMachineCode(candidates, "K1501L")
                || containsMachineCode(candidates, "K1501R")
                || containsSingleControlMachine(context, candidates);
    }

    private boolean containsSingleControlMachine(LhScheduleContext context,
                                                 List<MachineScheduleDTO> candidates) {
        if (CollectionUtils.isEmpty(candidates)) {
            return false;
        }
        for (MachineScheduleDTO candidate : candidates) {
            if (candidate != null && isSingleControlMachine(context, candidate.getMachineCode())) {
                return true;
            }
        }
        return false;
    }

    private boolean containsMachineCode(List<MachineScheduleDTO> candidates, String machineCode) {
        if (CollectionUtils.isEmpty(candidates) || StringUtils.isEmpty(machineCode)) {
            return false;
        }
        for (MachineScheduleDTO candidate : candidates) {
            if (candidate != null && StringUtils.equalsIgnoreCase(machineCode, candidate.getMachineCode())) {
                return true;
            }
        }
        return false;
    }

    private String joinMachineCodes(List<MachineScheduleDTO> candidates) {
        if (CollectionUtils.isEmpty(candidates)) {
            return "-";
        }
        return candidates.stream()
                .filter(Objects::nonNull)
                .map(MachineScheduleDTO::getMachineCode)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.joining(","));
    }

    private int resolveSmallBatchThreshold(LhScheduleContext context) {
        return LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD;
    }

    /**
     * 判断当前 SKU 是否需要保留单控机台候选。
     *
     * @param sku 待排SKU
     * @return true-试制保留
     */
    private boolean shouldReserveSingleControlForTrialSku(SkuScheduleDTO sku) {
        if (sku == null) {
            return false;
        }
        if (sku.isSmallBatchValidation()) {
            return true;
        }
        return StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), sku.getConstructionStage())
                || StringUtils.equals(ConstructionStageEnum.MASS_TRIAL.getCode(), sku.getConstructionStage());
    }

    /**
     * 判断是否为试制施工阶段。
     *
     * @param sku 待排SKU
     * @return true-试制阶段
     */
    private boolean isTrialConstructionStage(SkuScheduleDTO sku) {
        return sku != null && StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), sku.getConstructionStage());
    }

    /**
     * 判断是否为量试或小批量SKU。
     * <p>isTrial 仅作为试制/量试总标识兼容，不作为试制强约束。</p>
     *
     * @param sku 待排SKU
     * @return true-量试或小批量
     */
    private boolean isMassTrialOrSmallBatchSku(SkuScheduleDTO sku) {
        return isMassTrialSku(sku) || isSmallBatchSku(sku);
    }

    /**
     * 判断是否为量试SKU。
     * <p>isTrial 仅作为试制/量试总标识兼容，不作为试制强约束。</p>
     *
     * @param sku 待排SKU
     * @return true-量试
     */
    private boolean isMassTrialSku(SkuScheduleDTO sku) {
        if (sku == null) {
            return false;
        }
        return StringUtils.equals(ConstructionStageEnum.MASS_TRIAL.getCode(), sku.getConstructionStage());
    }

    /**
     * 判断是否为小批量SKU。
     *
     * @param sku 待排SKU
     * @return true-小批量
     */
    private boolean isSmallBatchSku(SkuScheduleDTO sku) {
        return sku != null && sku.isSmallBatchValidation();
    }

    /**
     * 判断是否为正规SKU。
     *
     * @param sku 待排SKU
     * @return true-正规SKU
     */
    private boolean isFormalSku(SkuScheduleDTO sku) {
        return sku != null && !isTrialConstructionStage(sku) && !isMassTrialOrSmallBatchSku(sku);
    }

    /**
     * 判断是否为当前工厂配置出的单控拆分运行态机台。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @return true-单控机台
     */
    private boolean isSingleControlMachine(LhScheduleContext context, String machineCode) {
        return LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, machineCode);
    }

    /**
     * 解析SKU类型描述。
     *
     * @param sku 待排SKU
     * @return 类型描述
     */
    private String resolveSkuTypeDesc(SkuScheduleDTO sku) {
        if (isTrialConstructionStage(sku)) {
            return "试制";
        }
        if (sku != null && sku.isSmallBatchValidation()) {
            return "小批量";
        }
        if (sku != null && StringUtils.equals(ConstructionStageEnum.MASS_TRIAL.getCode(), sku.getConstructionStage())) {
            return "量试";
        }
        return "正规";
    }

    @Override
    public MachineScheduleDTO selectBestMachine(LhScheduleContext context,
                                                SkuScheduleDTO sku,
                                                List<MachineScheduleDTO> candidates,
                                                Set<String> excludedMachineCodes) {
        if (CollectionUtils.isEmpty(candidates)) {
            return null;
        }
        for (MachineScheduleDTO candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            String machineCode = candidate.getMachineCode();
            if (CollectionUtils.isEmpty(excludedMachineCodes) || StringUtils.isEmpty(machineCode)
                    || !excludedMachineCodes.contains(machineCode)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 构建当前选机时点的日志观察快照。
     *
     * <p>调用处传入的正式候选及首选机台保持原顺序。本方法只从当前
     * {@link LhScheduleContext#getMachineAssignmentMap()} 读取实时占用，补充同时满足以下条件的机台：</p>
     * <ul>
     *   <li>当前窗口存在其它“物料编码 + 产品状态”的有效排程占用；</li>
     *   <li>定点、状态、寸口、模套、特殊材料、模具、停产保机和单控规则全部满足；</li>
     *   <li>机台物理成员（单控整机为 L/R 两侧）均存在于本批次机台运行态中。</li>
     * </ul>
     *
     * <p>占用机台只做轻量成员校验，不再对每台占用机台执行全窗口产能试算；
     * 快照和排序均不修改正式候选、机台时间、模具资源或排程结果，
     * 因此日志观察范围扩大不会改变第一台实际试排机台。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param actualOrderedCandidates 正式选机主链本轮有序候选
     * @param actualSelectedMachine 正式选机主链本轮首选机台
     * @param currentDayEndTime 当前业务日结束时间
     * @param targetScheduleQtyResolver 保留接口签名兼容的产能计算组件；本实现不再执行产能试算，
     *                                 仅用于空值保护（传 null 时退回仅包装正式候选的兼容快照）
     * @return 独立的只读日志快照
     */
    @Override
    public MachinePriorityTraceSnapshot buildMachinePriorityTraceSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            Date currentDayEndTime,
            TargetScheduleQtyResolver targetScheduleQtyResolver) {
        return this.buildMachinePriorityTraceSnapshot(
                context, sku, actualOrderedCandidates, actualSelectedMachine,
                currentDayEndTime, targetScheduleQtyResolver,
                Collections.<String, MachinePriorityMetricSnapshot>emptyMap());
    }

    /**
     * 构建包含正式模具分配前软排序指标的完整选机日志快照。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param actualOrderedCandidates 正式选机主链本轮有序候选
     * @param actualSelectedMachine 正式选机主链本轮首选机台
     * @param currentDayEndTime 当前业务日结束时间
     * @param targetScheduleQtyResolver 产能计算组件
     * @param priorityMetricSnapshotMap 正式模具分配前冻结的软排序指标
     * @return 独立的只读日志快照
     */
    @Override
    public MachinePriorityTraceSnapshot buildMachinePriorityTraceSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            Date currentDayEndTime,
            TargetScheduleQtyResolver targetScheduleQtyResolver,
            Map<String, MachinePriorityMetricSnapshot> priorityMetricSnapshotMap) {
        return this.buildMachinePriorityTraceSnapshot(
                context, sku, actualOrderedCandidates, actualSelectedMachine,
                currentDayEndTime, targetScheduleQtyResolver,
                priorityMetricSnapshotMap,
                Collections.<String, Date>emptyMap(),
                Collections.<String, Date>emptyMap());
    }

    /**
     * 构建同时携带换模/换活字块完成时间与正式可开产时间的完整选机日志快照。
     *
     * <p>两个时间均由新增排产日驱动主链在逐班筛选时计算，并作为只读映射传入。
     * 映射只冻结选机时点时间，不参与正式候选过滤、排序或机台状态修改。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param actualOrderedCandidates 正式选机主链本轮有序候选
     * @param actualSelectedMachine 正式选机主链本轮首选机台
     * @param currentDayEndTime 当前业务日结束时间
     * @param targetScheduleQtyResolver 产能计算组件
     * @param priorityMetricSnapshotMap 正式模具分配前冻结的软排序指标
     * @param traceChangeoverEndTimeMap 机台编码到换模或换活字块完成时间的映射
     * @param realAvailableProductionTimeMap 机台编码到正式可开产时间的映射
     * @return 独立的只读日志快照
     */
    @Override
    public MachinePriorityTraceSnapshot buildMachinePriorityTraceSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            Date currentDayEndTime,
            TargetScheduleQtyResolver targetScheduleQtyResolver,
            Map<String, MachinePriorityMetricSnapshot> priorityMetricSnapshotMap,
            Map<String, Date> traceChangeoverEndTimeMap,
            Map<String, Date> realAvailableProductionTimeMap) {
        return this.buildMachinePriorityTraceSnapshot(
                context, sku, actualOrderedCandidates, actualSelectedMachine,
                currentDayEndTime, targetScheduleQtyResolver, priorityMetricSnapshotMap,
                traceChangeoverEndTimeMap, Collections.<String, Date>emptyMap(),
                realAvailableProductionTimeMap);
    }

    /**
     * 构建携带准备完成时间和正式候选生产时间的完整选机日志快照。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param actualOrderedCandidates 正式选机主链本轮有序候选
     * @param actualSelectedMachine 正式选机主链确定的本轮首选机台
     * @param currentDayEndTime 当前业务日结束时间
     * @param targetScheduleQtyResolver 产能计算组件
     * @param priorityMetricSnapshotMap 正式模具分配前冻结的软排序指标
     * @param traceChangeoverEndTimeMap 粗略换模完成时间
     * @param preparationAvailableTimeMap 准备完成时间
     * @param realAvailableProductionTimeMap 正式候选生产时间
     * @return 当前选机时点的只读日志快照
     */
    @Override
    public MachinePriorityTraceSnapshot buildMachinePriorityTraceSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            Date currentDayEndTime,
            TargetScheduleQtyResolver targetScheduleQtyResolver,
            Map<String, MachinePriorityMetricSnapshot> priorityMetricSnapshotMap,
            Map<String, Date> traceChangeoverEndTimeMap,
            Map<String, Date> preparationAvailableTimeMap,
            Map<String, Date> realAvailableProductionTimeMap) {
        return this.buildMachinePriorityTraceSnapshot(
                context, sku, actualOrderedCandidates, actualSelectedMachine,
                currentDayEndTime, targetScheduleQtyResolver,
                priorityMetricSnapshotMap, traceChangeoverEndTimeMap,
                preparationAvailableTimeMap, realAvailableProductionTimeMap,
                Collections.<MachineScheduleDTO>emptyList(),
                Collections.<MachineScheduleDTO>emptyList());
    }

    /**
     * 构建按真实选机时点分段的完整日志快照。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param actualOrderedCandidates 正式选机主链本轮有序候选
     * @param actualSelectedMachine 正式选机主链确定的本轮首选机台
     * @param currentDayEndTime 当前业务日结束时间
     * @param targetScheduleQtyResolver 产能计算组件
     * @param priorityMetricSnapshotMap 正式模具分配前冻结的软排序指标
     * @param traceChangeoverEndTimeMap 换模或换活字块完成时间
     * @param preparationAvailableTimeMap 准备完成时间
     * @param realAvailableProductionTimeMap 正式可开产时间
     * @param historicalResidualCapacityCandidates 实际历史剩余产能候选池
     * @param currentCandidates 实际当日本班次候选池
     * @return 当前选机时点的只读日志快照
     */
    @Override
    public MachinePriorityTraceSnapshot buildMachinePriorityTraceSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            Date currentDayEndTime,
            TargetScheduleQtyResolver targetScheduleQtyResolver,
            Map<String, MachinePriorityMetricSnapshot> priorityMetricSnapshotMap,
            Map<String, Date> traceChangeoverEndTimeMap,
            Map<String, Date> preparationAvailableTimeMap,
            Map<String, Date> realAvailableProductionTimeMap,
            List<MachineScheduleDTO> historicalResidualCapacityCandidates,
            List<MachineScheduleDTO> currentCandidates) {
        MachinePriorityTraceSnapshot actualOnlySnapshot =
                MachinePriorityTraceSnapshot.fromActualCandidates(
                        actualOrderedCandidates, actualSelectedMachine)
                        .withCandidateSections(
                                historicalResidualCapacityCandidates, currentCandidates)
                        .withCandidateSectionDates(
                                Objects.isNull(context) ? null : context.getScheduleDate(),
                                Objects.isNull(context) ? null : context.getScheduleTargetDate());
        if (!PriorityTraceLogHelper.isEnabled(context) || Objects.isNull(context)
                || Objects.isNull(sku) || Objects.isNull(targetScheduleQtyResolver)) {
            return actualOnlySnapshot;
        }

        Set<String> actualMachineCodes = resolveActualTraceMachineCodes(actualOrderedCandidates);
        Map<String, String> displayMachineCodeMap =
                new LinkedHashMap<String, String>(Math.max(8, actualMachineCodes.size() * 2));
        Map<String, List<String>> memberMachineCodeMap =
                new LinkedHashMap<String, List<String>>(Math.max(8, actualMachineCodes.size() * 2));
        registerTraceMachineDisplayMetadata(
                context, sku, actualOrderedCandidates,
                displayMachineCodeMap, memberMachineCodeMap);
        registerTraceMachineDisplayMetadata(
                context, sku, historicalResidualCapacityCandidates,
                displayMachineCodeMap, memberMachineCodeMap);
        registerTraceMachineDisplayMetadata(
                context, sku, currentCandidates,
                displayMachineCodeMap, memberMachineCodeMap);

        /*
         * 日志候选范围由新增排产主链在 SKU 真正轮到选机时确定，已经包含本轮实际参与的
         * 历史剩余产能候选池和当日本班次候选池。这里禁止再扫描全厂运行态补入“仅日志展示”
         * 机台，否则会把提前预计算但未进入本轮候选池的机台误写成 SKU 当时的选机现场。
         */
        List<MachineScheduleDTO> mergedCandidates = this.mergeTraceCandidatesForDisplay(
                actualOrderedCandidates,
                historicalResidualCapacityCandidates,
                currentCandidates);
        /*
         * 完整候选确定后立即冻结每台机台的占用明细。日志会等到实际命中或窗口最终未命中后才写入，
         * 禁止届时重新读取 machineAssignmentMap，以免把本轮刚提交的当前 SKU 误记成前序占用。
         */
        Map<String, String> occupationTextMap =
                captureMachineOccupationText(
                        context, mergedCandidates, memberMachineCodeMap);
        /*
         * 收尾时间同样必须在选机时点冻结。实际命中后 updateMachineState 会把 estimatedEndTime
         * 推进到本轮新增结果完工时间；若延迟写日志时重新解析，会把“选机前释放时间”误写为
         * “本轮排完时间”，造成 K1613 这类续作释放机台的日志与真实排序依据不一致。
         */
        Map<String, Date> priorityTraceEndingTimeMap =
                capturePriorityTraceEndingTime(
                        context, sku, mergedCandidates, occupationTextMap);
        /*
         * 兼容入口未携带冻结指标时，按同一真实候选池补齐指标；新增排产主链必须使用调用方
         * 在正式模具分配前冻结的值覆盖，避免已选机台绑定目标模具后被误判为同模壳。
         */
        Map<String, MachinePriorityMetricSnapshot> mergedPriorityMetricSnapshotMap =
                this.captureMachinePriorityMetricSnapshots(context, sku, mergedCandidates);
        if (!CollectionUtils.isEmpty(priorityMetricSnapshotMap)) {
            mergedPriorityMetricSnapshotMap.putAll(priorityMetricSnapshotMap);
        }
        Set<String> priorityTraceMachineCodes =
                this.resolveTraceCandidateMachineCodes(
                        historicalResidualCapacityCandidates, currentCandidates);
        return new MachinePriorityTraceSnapshot(
                CollectionUtils.isEmpty(actualOrderedCandidates)
                        ? Collections.<MachineScheduleDTO>emptyList()
                        : new ArrayList<MachineScheduleDTO>(actualOrderedCandidates),
                actualMachineCodes,
                priorityTraceMachineCodes,
                Objects.isNull(actualSelectedMachine)
                        ? null : actualSelectedMachine.getMachineCode(),
                displayMachineCodeMap,
                memberMachineCodeMap,
                occupationTextMap,
                priorityTraceEndingTimeMap,
                mergedPriorityMetricSnapshotMap,
                traceChangeoverEndTimeMap,
                preparationAvailableTimeMap,
                realAvailableProductionTimeMap,
                historicalResidualCapacityCandidates,
                currentCandidates)
                .withCandidateSectionDates(
                        context.getScheduleDate(), context.getScheduleTargetDate())
                .withTraceSnapshotContext(context.getCurrentScheduleDate(), sku.getSortRank());
    }

    /**
     * 冻结本次选机时点每台日志候选的实时占用明细。
     *
     * <p>单控整机按代表侧编码保存，内容聚合 L/R 两侧；普通机台按自身编码保存。
     * 占用 SKU 去重、区间聚合和稳定排序继续复用现有格式化方法，不维护第二套口径。</p>
     *
     * @param context 排程上下文
     * @param traceCandidates 完整日志候选
     * @param memberMachineCodeMap 代表机台到物理成员编码映射
     * @return 代表机台到选机时点占用文本的稳定映射
     */
    private Map<String, String> captureMachineOccupationText(
            LhScheduleContext context,
            List<MachineScheduleDTO> traceCandidates,
            Map<String, List<String>> memberMachineCodeMap) {
        Map<String, String> occupationTextMap = new LinkedHashMap<String, String>(
                Math.max(8, PriorityTraceLogHelper.sizeOf(traceCandidates) * 2));
        if (CollectionUtils.isEmpty(traceCandidates)) {
            return occupationTextMap;
        }
        for (MachineScheduleDTO traceCandidate : traceCandidates) {
            if (Objects.isNull(traceCandidate)
                    || StringUtils.isEmpty(traceCandidate.getMachineCode())) {
                continue;
            }
            String representativeMachineCode = traceCandidate.getMachineCode();
            List<String> memberMachineCodes =
                    memberMachineCodeMap.get(representativeMachineCode);
            if (CollectionUtils.isEmpty(memberMachineCodes)) {
                memberMachineCodes =
                        Collections.singletonList(representativeMachineCode);
            }
            occupationTextMap.put(
                    representativeMachineCode,
                    this.resolveMachineOccupationText(context, memberMachineCodes));
        }
        return occupationTextMap;
    }

    /**
     * 合并正式有序候选、历史候选段和本次候选段，供一次性冻结机台明细。
     *
     * <p>该列表只服务日志快照，不参与正式选机；按来源顺序追加并按代表机台编码去重。</p>
     *
     * @param actualOrderedCandidates 正式选机有序候选
     * @param historicalResidualCapacityCandidates 历史剩余产能候选池
     * @param currentCandidates 当日本班次候选池
     * @return 日志冻结使用的候选并集
     */
    private List<MachineScheduleDTO> mergeTraceCandidatesForDisplay(
            List<MachineScheduleDTO> actualOrderedCandidates,
            List<MachineScheduleDTO> historicalResidualCapacityCandidates,
            List<MachineScheduleDTO> currentCandidates) {
        int expectedSize = PriorityTraceLogHelper.sizeOf(actualOrderedCandidates)
                + PriorityTraceLogHelper.sizeOf(historicalResidualCapacityCandidates)
                + PriorityTraceLogHelper.sizeOf(currentCandidates);
        List<MachineScheduleDTO> mergedCandidates =
                new ArrayList<MachineScheduleDTO>(Math.max(4, expectedSize));
        Set<String> addedMachineCodes =
                new LinkedHashSet<String>(Math.max(8, expectedSize * 2));
        this.appendTraceCandidatesForDisplay(
                actualOrderedCandidates, addedMachineCodes, mergedCandidates);
        this.appendTraceCandidatesForDisplay(
                historicalResidualCapacityCandidates, addedMachineCodes, mergedCandidates);
        this.appendTraceCandidatesForDisplay(
                currentCandidates, addedMachineCodes, mergedCandidates);
        return mergedCandidates;
    }

    /**
     * 提取两段真实候选池的机台编码。
     *
     * @param historicalResidualCapacityCandidates 历史剩余产能候选池
     * @param currentCandidates 当日本班次候选池
     * @return 保持来源顺序的机台编码集合
     */
    private Set<String> resolveTraceCandidateMachineCodes(
            List<MachineScheduleDTO> historicalResidualCapacityCandidates,
            List<MachineScheduleDTO> currentCandidates) {
        Set<String> machineCodes = new LinkedHashSet<String>(
                Math.max(8,
                        (PriorityTraceLogHelper.sizeOf(historicalResidualCapacityCandidates)
                                + PriorityTraceLogHelper.sizeOf(currentCandidates)) * 2));
        this.appendTraceMachineCodes(
                historicalResidualCapacityCandidates, machineCodes);
        this.appendTraceMachineCodes(currentCandidates, machineCodes);
        return machineCodes;
    }

    /**
     * 向日志候选并集追加未重复机台。
     *
     * @param candidates 候选机台
     * @param addedMachineCodes 已追加机台编码
     * @param mergedCandidates 日志候选并集
     */
    private void appendTraceCandidatesForDisplay(
            List<MachineScheduleDTO> candidates,
            Set<String> addedMachineCodes,
            List<MachineScheduleDTO> mergedCandidates) {
        if (CollectionUtils.isEmpty(candidates)) {
            return;
        }
        for (MachineScheduleDTO candidate : candidates) {
            if (Objects.nonNull(candidate)
                    && StringUtils.isNotEmpty(candidate.getMachineCode())
                    && addedMachineCodes.add(candidate.getMachineCode())) {
                mergedCandidates.add(candidate);
            }
        }
    }

    /**
     * 向机台编码集合追加候选编码。
     *
     * @param candidates 候选机台
     * @param machineCodes 机台编码集合
     */
    private void appendTraceMachineCodes(
            List<MachineScheduleDTO> candidates,
            Set<String> machineCodes) {
        if (CollectionUtils.isEmpty(candidates)) {
            return;
        }
        candidates.stream()
                .filter(Objects::nonNull)
                .map(MachineScheduleDTO::getMachineCode)
                .filter(StringUtils::isNotEmpty)
                .forEach(machineCodes::add);
    }

    /**
     * 冻结本次选机时点每台日志候选使用的收尾时间。
     *
     * <p>本方法只解析机台真实收尾参考时间，并继续沿用现有“无有效占用时展示窗口首班开始时间”
     * 规则，不再构造生产窗口组或班次距离档。最终展示时间只复制进快照，不会修改候选列表、
     * 机台状态或排序结果。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param traceCandidates 完整日志候选
     * @param occupationTextMap 已冻结的选机时点占用明细
     * @return 代表机台编码到选机时点日志收尾时间的映射
     */
    private Map<String, Date> capturePriorityTraceEndingTime(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> traceCandidates,
            Map<String, String> occupationTextMap) {
        Map<String, Date> priorityTraceEndingTimeMap =
                new LinkedHashMap<String, Date>(
                        Math.max(8, PriorityTraceLogHelper.sizeOf(traceCandidates) * 2));
        if (CollectionUtils.isEmpty(traceCandidates)) {
            return priorityTraceEndingTimeMap;
        }
        for (MachineScheduleDTO traceCandidate : traceCandidates) {
            if (Objects.isNull(traceCandidate)
                    || StringUtils.isEmpty(traceCandidate.getMachineCode())) {
                continue;
            }
            String representativeMachineCode = traceCandidate.getMachineCode();
            /*
             * 选机日志只需要展示机台在选机时点的真实收尾参考时间，不得再构造旧的
             * 生产窗口组、班次距离档等近似画像。真实可开产时间由新增日驱动主链另行记录。
             */
            Date referenceTime = this.resolveAlignedCandidateReferenceTime(
                    context, sku, traceCandidate);
            String occupationText =
                    occupationTextMap.getOrDefault(
                            representativeMachineCode, "无");
            Date traceEndingTime =
                    this.resolvePriorityTraceEndingTime(
                            context, referenceTime, occupationText);
            priorityTraceEndingTimeMap.put(
                    representativeMachineCode,
                    Objects.isNull(traceEndingTime)
                            ? null : new Date(traceEndingTime.getTime()));
        }
        return priorityTraceEndingTimeMap;
    }

    /**
     * 提取正式可选机台编码。
     *
     * @param actualOrderedCandidates 正式候选
     * @return 保持正式候选顺序的机台编码集合
     */
    private Set<String> resolveActualTraceMachineCodes(
            List<MachineScheduleDTO> actualOrderedCandidates) {
        Set<String> machineCodes = new LinkedHashSet<String>(
                Math.max(8, PriorityTraceLogHelper.sizeOf(actualOrderedCandidates) * 2));
        if (CollectionUtils.isEmpty(actualOrderedCandidates)) {
            return machineCodes;
        }
        for (MachineScheduleDTO candidate : actualOrderedCandidates) {
            if (Objects.nonNull(candidate) && StringUtils.isNotEmpty(candidate.getMachineCode())) {
                machineCodes.add(candidate.getMachineCode());
            }
        }
        return machineCodes;
    }

    /**
     * 注册普通、单控单边和单控整机的日志展示元数据。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param candidates 候选机台
     * @param displayMachineCodeMap 展示编码输出映射
     * @param memberMachineCodeMap 物理成员输出映射
     */
    private void registerTraceMachineDisplayMetadata(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> candidates,
            Map<String, String> displayMachineCodeMap,
            Map<String, List<String>> memberMachineCodeMap) {
        if (CollectionUtils.isEmpty(candidates)) {
            return;
        }
        boolean wholeMachineGranularity =
                LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku);
        for (MachineScheduleDTO candidate : candidates) {
            if (Objects.isNull(candidate) || StringUtils.isEmpty(candidate.getMachineCode())) {
                continue;
            }
            String representativeMachineCode = candidate.getMachineCode();
            if (!wholeMachineGranularity
                    || !isSingleControlMachine(context, representativeMachineCode)) {
                displayMachineCodeMap.put(representativeMachineCode, representativeMachineCode);
                memberMachineCodeMap.put(
                        representativeMachineCode,
                        Collections.singletonList(representativeMachineCode));
                continue;
            }
            String leftMachineCode =
                    LhSingleControlMachineUtil.resolveLeftMachineCode(representativeMachineCode);
            String rightMachineCode =
                    LhSingleControlMachineUtil.resolveRightMachineCode(representativeMachineCode);
            List<String> memberMachineCodes = new ArrayList<String>(2);
            memberMachineCodes.add(leftMachineCode);
            memberMachineCodes.add(rightMachineCode);
            displayMachineCodeMap.put(
                    representativeMachineCode,
                    leftMachineCode + "/" + rightMachineCode);
            memberMachineCodeMap.put(representativeMachineCode, memberMachineCodes);
        }
    }

    /**
     * 筛选仅因其它 SKU 占用而暂不可选的日志候选。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param actualMachineCodes 正式可选机台编码
     * @param currentDayEndTime 当前业务日结束时间
     * @param displayMachineCodeMap 展示编码输出映射
     * @param memberMachineCodeMap 物理成员输出映射
     * @return 已通过全部其它硬约束的占用机台
     */
    private List<MachineScheduleDTO> resolveOccupiedOnlyTraceCandidates(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            Set<String> actualMachineCodes,
            Date currentDayEndTime,
            Map<String, String> displayMachineCodeMap,
            Map<String, List<String>> memberMachineCodeMap) {
        Set<String> occupiedMachineCodes = resolveOtherSkuOccupiedMachineCodes(context, sku);
        if (CollectionUtils.isEmpty(occupiedMachineCodes)) {
            return Collections.emptyList();
        }
        Set<String> notAllowedMachineCodes = LhSpecifyMachineUtil.resolveNotAllowedMachineCodes(
                context, sku.getMaterialCode());
        MouldResourceContext mouldResourceContext = resolveMouldResourceContext(context);
        BigDecimal skuInch = parseInch(sku.getProSize());
        SpecialMaterialMatchResult matchResult = LhSpecialMaterialUtil.resolveMatchResult(context, sku);

        List<MachineScheduleDTO> hardMatchedCandidates =
                new ArrayList<MachineScheduleDTO>(occupiedMachineCodes.size() + 2);
        List<MachineScheduleDTO> stopTimeoutCandidates =
                new ArrayList<MachineScheduleDTO>(occupiedMachineCodes.size());
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (!shouldInspectOccupiedTraceMachine(
                    context, sku, machine, occupiedMachineCodes)) {
                continue;
            }
            if (isNotAllowedMachine(notAllowedMachineCodes, machine)) {
                continue;
            }
            MachineAvailabilityReason availabilityReason =
                    resolveMachineAvailabilityReason(
                            context, sku, mouldResourceContext, skuInch, matchResult, machine);
            if (MachineAvailabilityReason.AVAILABLE != availabilityReason) {
                continue;
            }
            if (hasPlanStopExceededTimeout(context, sku, machine)) {
                stopTimeoutCandidates.add(machine);
            } else {
                hardMatchedCandidates.add(machine);
            }
        }
        // 完整复用正式选机“只有超时停机候选时才回落”的既有边界，日志不额外放宽停机约束。
        if (CollectionUtils.isEmpty(hardMatchedCandidates)) {
            hardMatchedCandidates.addAll(stopTimeoutCandidates);
        }
        List<MachineScheduleDTO> typeMatchedCandidates =
                applyTraceSingleControlRule(context, sku, hardMatchedCandidates);
        if (CollectionUtils.isEmpty(typeMatchedCandidates)) {
            return Collections.emptyList();
        }

        List<MachineScheduleDTO> occupiedOnlyCandidates =
                new ArrayList<MachineScheduleDTO>(typeMatchedCandidates.size());
        Set<String> addedRepresentativeCodes =
                new LinkedHashSet<String>(Math.max(8, typeMatchedCandidates.size() * 2));
        for (MachineScheduleDTO candidate : typeMatchedCandidates) {
            if (Objects.isNull(candidate) || StringUtils.isEmpty(candidate.getMachineCode())
                    || actualMachineCodes.contains(candidate.getMachineCode())
                    || !addedRepresentativeCodes.add(candidate.getMachineCode())) {
                continue;
            }
            registerTraceMachineDisplayMetadata(
                    context, sku, Collections.singletonList(candidate),
                    displayMachineCodeMap, memberMachineCodeMap);
            List<String> memberMachineCodes =
                    memberMachineCodeMap.get(candidate.getMachineCode());
            if (!containsAnyMachineCode(memberMachineCodes, occupiedMachineCodes)
                    || !isTraceMemberMachineBasicEligible(context, memberMachineCodes)) {
                continue;
            }
            occupiedOnlyCandidates.add(candidate);
        }
        occupiedOnlyCandidates.sort(this.buildDiagnosticMachineComparator(
                context, sku, occupiedOnlyCandidates));
        return occupiedOnlyCandidates;
    }

    /**
     * 判断机台是否属于本次占用日志检查范围。
     *
     * <p>普通机台只检查自身是否被其它 SKU 占用；单控整机粒度下，只要 L/R 任一侧被占用，
     * 两侧都必须进入硬约束校验，保证整机候选不会因只检查已占用侧而放宽配对侧。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 当前机台
     * @param occupiedMachineCodes 被其它 SKU 占用的机台编码
     * @return true-需要参与日志硬约束检查
     */
    private boolean shouldInspectOccupiedTraceMachine(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Set<String> occupiedMachineCodes) {
        if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
            return false;
        }
        if (occupiedMachineCodes.contains(machine.getMachineCode())) {
            return true;
        }
        if (!isSingleControlMachine(context, machine.getMachineCode())
                || !LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)) {
            return false;
        }
        String leftMachineCode =
                LhSingleControlMachineUtil.resolveLeftMachineCode(machine.getMachineCode());
        String rightMachineCode =
                LhSingleControlMachineUtil.resolveRightMachineCode(machine.getMachineCode());
        return occupiedMachineCodes.contains(leftMachineCode)
                || occupiedMachineCodes.contains(rightMachineCode);
    }

    /**
     * 对日志诊断候选复用现有 SKU 类型和单控粒度规则。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param hardMatchedCandidates 已通过其它硬约束的候选
     * @return 符合现有单控规则的候选
     */
    private List<MachineScheduleDTO> applyTraceSingleControlRule(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> hardMatchedCandidates) {
        List<MachineScheduleDTO> singleControlCandidates =
                new ArrayList<MachineScheduleDTO>(hardMatchedCandidates.size());
        List<MachineScheduleDTO> normalCandidates =
                new ArrayList<MachineScheduleDTO>(hardMatchedCandidates.size());
        for (MachineScheduleDTO candidate : hardMatchedCandidates) {
            if (Objects.isNull(candidate)) {
                continue;
            }
            if (isSingleControlMachine(context, candidate.getMachineCode())) {
                singleControlCandidates.add(candidate);
            } else {
                normalCandidates.add(candidate);
            }
        }
        List<MachineScheduleDTO> effectiveSingleControlCandidates =
                !CollectionUtils.isEmpty(singleControlCandidates)
                        && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                ? resolveWholeSingleControlCandidates(
                context, sku, singleControlCandidates, true)
                : singleControlCandidates;
        return resolveCandidatesBySkuType(
                context, sku, effectiveSingleControlCandidates, normalCandidates);
    }

    /**
     * 解析当前窗口内被其它 SKU 实际占用的机台编码。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @return 被其它物料或其它产品状态占用的机台编码
     */
    private Set<String> resolveOtherSkuOccupiedMachineCodes(
            LhScheduleContext context,
            SkuScheduleDTO sku) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return Collections.emptySet();
        }
        Set<String> occupiedMachineCodes = new LinkedHashSet<String>(
                Math.max(8, context.getMachineAssignmentMap().size() * 2));
        for (Map.Entry<String, List<LhScheduleResult>> entry
                : context.getMachineAssignmentMap().entrySet()) {
            if (StringUtils.isEmpty(entry.getKey())
                    || CollectionUtils.isEmpty(entry.getValue())) {
                continue;
            }
            for (LhScheduleResult result : entry.getValue()) {
                if (isValidOtherSkuOccupation(context, sku, result)) {
                    occupiedMachineCodes.add(entry.getKey());
                    break;
                }
            }
        }
        return occupiedMachineCodes;
    }

    /**
     * 判断排程结果是否是当前窗口内有效的其它 SKU 占用。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param result 已分配结果
     * @return true-物料或产品状态不同，且至少一个有量班次与窗口相交
     */
    private boolean isValidOtherSkuOccupation(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            LhScheduleResult result) {
        if (shouldIgnoreReleasedContinuousPlaceholder(context, result)
                || Objects.isNull(result)
                || StringUtils.isEmpty(normalizeToken(result.getMaterialCode()))
                || isSameMaterialAndProductStatus(sku, result)
                || CollectionUtils.isEmpty(resolveOccupationIntervals(context, result))) {
            return false;
        }
        return true;
    }

    /**
     * 按“物料编码 + 产品状态”判断是否属于当前 SKU。
     *
     * @param sku 当前 SKU
     * @param result 已分配结果
     * @return true-物料和产品状态都相同
     */
    private boolean isSameMaterialAndProductStatus(
            SkuScheduleDTO sku,
            LhScheduleResult result) {
        return Objects.nonNull(sku) && Objects.nonNull(result)
                && StringUtils.equals(
                normalizeToken(sku.getMaterialCode()),
                normalizeToken(result.getMaterialCode()))
                && StringUtils.equals(
                normalizeToken(sku.getProductStatus()),
                normalizeToken(result.getProductStatus()));
    }

    /**
     * 解析一条排程结果在当前完整八班窗口内的有效占用区间。
     *
     * <p>只有计划量大于零且时间区间与本次排程窗口相交的班次才构成占用。
     * 班次起止时间优先取结果行的实际生产时间；历史结果缺少明细时间时，
     * 使用同一 {@code shiftIndex} 的窗口班次时间补齐，避免把只有空字段的结果误判为占用。</p>
     *
     * @param context 排程上下文
     * @param result 当前机台上的排程结果
     * @return 按开始时间稳定排序的有效占用区间
     */
    private List<MachineOccupationInterval> resolveOccupationIntervals(
            LhScheduleContext context,
            LhScheduleResult result) {
        if (Objects.isNull(context) || Objects.isNull(result)
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return Collections.emptyList();
        }
        Date windowStartTime = this.resolveScheduleWindowStartTime(context);
        Date windowEndTime = this.resolveScheduleWindowEndTime(context);
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime)
                || !windowStartTime.before(windowEndTime)) {
            return Collections.emptyList();
        }

        List<MachineOccupationInterval> occupationIntervals =
                new ArrayList<MachineOccupationInterval>(LhScheduleConstant.MAX_SHIFT_SLOT_COUNT);
        for (int shiftIndex = 1;
                shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
                shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            if (Objects.isNull(planQty) || planQty <= 0) {
                continue;
            }
            LhShiftConfigVO windowShift = this.resolveWindowShift(context, shiftIndex);
            Date occupationStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date occupationEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.isNull(occupationStartTime) && Objects.nonNull(windowShift)) {
                occupationStartTime = windowShift.getShiftStartDateTime();
            }
            if (Objects.isNull(occupationEndTime) && Objects.nonNull(windowShift)) {
                occupationEndTime = windowShift.getShiftEndDateTime();
            }
            if (Objects.isNull(occupationStartTime) || Objects.isNull(occupationEndTime)
                    || !occupationStartTime.before(occupationEndTime)
                    || !occupationStartTime.before(windowEndTime)
                    || !occupationEndTime.after(windowStartTime)) {
                continue;
            }

            // 区间裁剪到本次八班窗口，确保日志不混入窗口外历史排程。
            Date effectiveStartTime = occupationStartTime.before(windowStartTime)
                    ? windowStartTime : occupationStartTime;
            Date effectiveEndTime = occupationEndTime.after(windowEndTime)
                    ? windowEndTime : occupationEndTime;
            if (!effectiveStartTime.before(effectiveEndTime)) {
                continue;
            }
            String shiftName = Objects.nonNull(windowShift)
                    ? windowShift.getShiftName() : null;
            occupationIntervals.add(new MachineOccupationInterval(
                    shiftIndex,
                    StringUtils.isEmpty(shiftName) ? "未知班次" : shiftName,
                    effectiveStartTime,
                    effectiveEndTime));
        }
        occupationIntervals.sort(
                Comparator.comparing(
                        MachineOccupationInterval::getStartTime,
                        Comparator.nullsLast(Date::compareTo))
                        .thenComparing(
                                MachineOccupationInterval::getEndTime,
                                Comparator.nullsLast(Date::compareTo))
                        .thenComparingInt(MachineOccupationInterval::getShiftIndex));
        return occupationIntervals;
    }

    /**
     * 解析排程窗口最早开始时间。
     *
     * @param context 排程上下文
     * @return 第一个有效班次的开始时间
     */
    private Date resolveScheduleWindowStartTime(LhScheduleContext context) {
        Date windowStartTime = null;
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.nonNull(shift) && Objects.nonNull(shift.getShiftStartDateTime())
                    && (Objects.isNull(windowStartTime)
                    || shift.getShiftStartDateTime().before(windowStartTime))) {
                windowStartTime = shift.getShiftStartDateTime();
            }
        }
        return windowStartTime;
    }

    /**
     * 按班次槽位索引读取当前八班窗口配置。
     *
     * @param context 排程上下文
     * @param shiftIndex 班次槽位索引
     * @return 对应窗口班次，未配置时返回 null
     */
    private LhShiftConfigVO resolveWindowShift(
            LhScheduleContext context,
            int shiftIndex) {
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.nonNull(shift) && Objects.nonNull(shift.getShiftIndex())
                    && shift.getShiftIndex() == shiftIndex) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 汇总普通机台自身或单控整机 L/R 两侧的全部实时占用 SKU。
     *
     * <p>占用按“物料编码 + 产品状态 + 排程阶段”去重，同一 SKU 在同一阶段的全部班次和时间段都会保留。
     * 分组先按最早占用时间，再按物料编码、产品状态、排程阶段稳定排序；同一输入下日志顺序固定。
     * 单控整机两侧出现相同 SKU、相同阶段、相同时间段时只展示一次。</p>
     *
     * @param context 排程上下文
     * @param memberMachineCodes 普通机台自身编码或单控 L/R 两侧编码
     * @return 全部占用 SKU 的稳定展示文本，无占用时返回“无”
     */
    private String resolveMachineOccupationText(
            LhScheduleContext context,
            List<String> memberMachineCodes) {
        List<MachineOccupationGroup> occupationGroups =
                this.resolveMachineOccupationGroups(context, memberMachineCodes);
        if (CollectionUtils.isEmpty(occupationGroups)) {
            return "无";
        }
        return occupationGroups.stream()
                .map(this::formatMachineOccupationGroup)
                .collect(Collectors.joining("、"));
    }

    /**
     * 汇总普通机台或单控整机成员在排程窗口内的实时占用分组。
     *
     * <p>选机日志占用详情和结果排查字段共用该方法，保证窗口裁剪、空班排除、SKU 分组与
     * 稳定排序完全一致。</p>
     *
     * @param context 排程上下文
     * @param memberMachineCodes 普通机台自身或单控 L/R 成员编码
     * @return 按最早占用时间稳定排序的占用分组
     */
    private List<MachineOccupationGroup> resolveMachineOccupationGroups(
            LhScheduleContext context,
            List<String> memberMachineCodes) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(memberMachineCodes)
                || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return Collections.emptyList();
        }
        Map<String, MachineOccupationGroup> groupMap =
                new LinkedHashMap<String, MachineOccupationGroup>(8);
        for (String machineCode : memberMachineCodes) {
            if (StringUtils.isEmpty(machineCode)) {
                continue;
            }
            List<LhScheduleResult> assignedResults =
                    context.getMachineAssignmentMap().get(machineCode);
            if (CollectionUtils.isEmpty(assignedResults)) {
                continue;
            }
            for (LhScheduleResult assignedResult : assignedResults) {
                if (this.shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)
                        || Objects.isNull(assignedResult)
                        || StringUtils.isEmpty(
                        this.normalizeToken(assignedResult.getMaterialCode()))) {
                    continue;
                }
                List<MachineOccupationInterval> occupationIntervals =
                        this.resolveOccupationIntervals(context, assignedResult);
                if (CollectionUtils.isEmpty(occupationIntervals)) {
                    continue;
                }
                String materialCode =
                        this.normalizeToken(assignedResult.getMaterialCode());
                String productStatus =
                        this.normalizeToken(assignedResult.getProductStatus());
                String scheduleType =
                        this.normalizeToken(assignedResult.getScheduleType());
                String groupKey = materialCode + '\u0001'
                        + (StringUtils.isEmpty(productStatus) ? "" : productStatus)
                        + '\u0001'
                        + (StringUtils.isEmpty(scheduleType) ? "" : scheduleType);
                MachineOccupationGroup occupationGroup = groupMap.get(groupKey);
                if (Objects.isNull(occupationGroup)) {
                    occupationGroup =
                            new MachineOccupationGroup(
                                    materialCode, productStatus, scheduleType);
                    groupMap.put(groupKey, occupationGroup);
                }
                occupationGroup.addIntervals(occupationIntervals);
            }
        }
        if (CollectionUtils.isEmpty(groupMap)) {
            return Collections.emptyList();
        }

        List<MachineOccupationGroup> occupationGroups =
                new ArrayList<MachineOccupationGroup>(groupMap.values());
        occupationGroups.sort(
                Comparator.comparing(
                        MachineOccupationGroup::getEarliestStartTime,
                        Comparator.nullsLast(Date::compareTo))
                        .thenComparing(
                                MachineOccupationGroup::getMaterialCode,
                                Comparator.nullsLast(String::compareTo))
                        .thenComparing(
                                MachineOccupationGroup::getProductStatus,
                                Comparator.nullsLast(String::compareTo))
                        .thenComparingInt(group ->
                                this.resolveOccupationStageSortOrder(
                                        group.getScheduleType()))
                        .thenComparing(
                                MachineOccupationGroup::getScheduleType,
                                Comparator.nullsLast(String::compareTo)));
        return occupationGroups;
    }

    /**
     * 获取实际命中机台在当前选机时点的前序 SKU 收尾明细。
     *
     * <p>有多个前序 SKU 时按各自最后占用结束时间升序输出；没有任何窗口内占用时，
     * 使用排程窗口首班开始时间作为默认释放时间。该方法只读取实时分配结果，不修改选机排序。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param machineCode 实际命中机台编码
     * @return 前序 SKU 收尾文本
     */
    @Override
    public String resolveRealtimeMachineEndingText(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(machineCode)) {
            return null;
        }
        List<String> memberMachineCodes;
        if (LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                && isSingleControlMachine(context, machineCode)) {
            memberMachineCodes = Arrays.asList(
                    LhSingleControlMachineUtil.resolveLeftMachineCode(machineCode),
                    LhSingleControlMachineUtil.resolveRightMachineCode(machineCode));
        } else {
            memberMachineCodes = Collections.singletonList(machineCode);
        }
        List<MachineOccupationGroup> occupationGroups =
                this.resolveMachineOccupationGroups(context, memberMachineCodes);
        if (CollectionUtils.isEmpty(occupationGroups)) {
            return "默认=" + PriorityTraceLogHelper.formatDateTime(
                    this.resolveScheduleWindowStartTime(context));
        }
        return occupationGroups.stream()
                .map(group -> new AbstractMap.SimpleImmutableEntry<MachineOccupationGroup, Date>(
                        group, this.resolveOccupationGroupEndingTime(group)))
                .sorted(Map.Entry.<MachineOccupationGroup, Date>comparingByValue(
                                Comparator.nullsLast(Date::compareTo))
                        .thenComparing(entry -> entry.getKey().getMaterialCode(),
                                Comparator.nullsLast(String::compareTo)))
                .map(entry -> entry.getKey().getMaterialCode()
                        + "=" + PriorityTraceLogHelper.formatDateTime(entry.getValue()))
                .collect(Collectors.joining(","));
    }

    /**
     * 获取一个前序 SKU 占用分组在窗口内的最后结束时间。
     *
     * @param occupationGroup 前序 SKU 占用分组
     * @return 最晚占用结束时间
     */
    private Date resolveOccupationGroupEndingTime(MachineOccupationGroup occupationGroup) {
        if (Objects.isNull(occupationGroup)) {
            return null;
        }
        return occupationGroup.getIntervals().stream()
                .map(MachineOccupationInterval::getEndTime)
                .filter(Objects::nonNull)
                .max(Date::compareTo)
                .orElse(null);
    }

    /**
     * 格式化一个占用 SKU 及其全部时间区间。
     *
     * @param occupationGroup 已聚合的占用 SKU
     * @return “物料（状态，占用阶段，班次 时间范围）”格式文本
     */
    private String formatMachineOccupationGroup(
            MachineOccupationGroup occupationGroup) {
        String statusText =
                this.resolveOccupationProductStatusText(
                        occupationGroup.getProductStatus());
        String intervalsText = occupationGroup.getIntervals().stream()
                .map(interval -> interval.getShiftName()
                        + " "
                        + PriorityTraceLogHelper.formatDateTime(interval.getStartTime())
                        + "至"
                        + PriorityTraceLogHelper.formatDateTime(interval.getEndTime()))
                .collect(Collectors.joining("；"));
        StringBuilder groupBuilder = new StringBuilder(96);
        groupBuilder.append(occupationGroup.getMaterialCode()).append('（');
        if (StringUtils.isNotEmpty(statusText)) {
            groupBuilder.append(statusText).append("，");
        }
        groupBuilder.append("占用阶段：")
                .append(this.resolveOccupationStageText(
                        occupationGroup.getScheduleType()))
                .append("，");
        groupBuilder.append(intervalsText).append('）');
        return groupBuilder.toString();
    }

    /**
     * 解析占用结果所属排程阶段。
     *
     * <p>阶段直接取占用结果的 {@code SCHEDULE_TYPE}，不根据时间或物料状态推断：
     * 01 对应续作阶段，03 对应换活字块阶段，02 对应新增选机后的换模排产阶段。</p>
     *
     * @param scheduleType 排程类型编码
     * @return 日志使用的占用阶段说明
     */
    private String resolveOccupationStageText(String scheduleType) {
        if (StringUtils.equals(
                ScheduleTypeEnum.CONTINUOUS.getCode(), scheduleType)) {
            return "续作阶段";
        }
        if (StringUtils.equals(
                ScheduleTypeEnum.TYPE_BLOCK.getCode(), scheduleType)) {
            return "换活字块阶段";
        }
        if (StringUtils.equals(
                ScheduleTypeEnum.NEW_SPEC.getCode(), scheduleType)) {
            return "新增换模阶段";
        }
        return StringUtils.isEmpty(scheduleType)
                ? "未知阶段" : "未知阶段（" + scheduleType + "）";
    }

    /**
     * 解析占用阶段的稳定排序值。
     *
     * <p>排序按实际排程阶段顺序：续作、换活字块、新增换模、未知阶段。
     * 该排序只用于同一最早占用时间下稳定输出日志，不参与机台选择。</p>
     *
     * @param scheduleType 排程类型编码
     * @return 阶段稳定排序值
     */
    private int resolveOccupationStageSortOrder(String scheduleType) {
        if (StringUtils.equals(
                ScheduleTypeEnum.CONTINUOUS.getCode(), scheduleType)) {
            return 1;
        }
        if (StringUtils.equals(
                ScheduleTypeEnum.TYPE_BLOCK.getCode(), scheduleType)) {
            return 2;
        }
        if (StringUtils.equals(
                ScheduleTypeEnum.NEW_SPEC.getCode(), scheduleType)) {
            return 3;
        }
        return 4;
    }

    /**
     * 解析占用结果的产品状态展示值。
     *
     * <p>已知状态展示“编码-描述”；未知状态保留原值；空值不补默认状态，
     * 防止历史脏数据被错误解释为正规 SKU。</p>
     *
     * @param productStatus 产品状态编码
     * @return 状态展示文本
     */
    private String resolveOccupationProductStatusText(String productStatus) {
        if (StringUtils.isEmpty(productStatus)) {
            return "";
        }
        TrialStatusEnum trialStatus = TrialStatusEnum.getByCode(productStatus);
        return Objects.isNull(trialStatus)
                ? productStatus
                : trialStatus.getCode() + "-" + trialStatus.getDescription();
    }

    /**
     * 判断单控整机成员中是否至少一侧命中占用集合。
     *
     * @param memberMachineCodes 物理成员机台编码
     * @param occupiedMachineCodes 占用机台编码
     * @return true-至少一侧命中
     */
    private boolean containsAnyMachineCode(
            List<String> memberMachineCodes,
            Set<String> occupiedMachineCodes) {
        if (CollectionUtils.isEmpty(memberMachineCodes)
                || CollectionUtils.isEmpty(occupiedMachineCodes)) {
            return false;
        }
        for (String machineCode : memberMachineCodes) {
            if (occupiedMachineCodes.contains(machineCode)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 轻量校验日志候选机台成员是否具备基础可上机条件。
     *
     * <p>只要求代表机台的物理成员（单控整机为 L/R 两侧）都存在于本批次机台运行态中，
     * 不再对每台占用机台执行全窗口产能试算。占用机台只用于选机日志的诊断展示，正式选机
     * 与排程结果仍由主链按真实产能执行；模具、停机、特殊材料等硬约束继续由
     * {@link #resolveMachineAvailabilityReason} 在占用候选主循环中统一校验。</p>
     *
     * @param context 排程上下文
     * @param memberMachineCodes 物理成员机台编码（普通机台为自身，单控整机为 L/R 两侧）
     * @return true-成员机台均存在，满足基础展示条件
     */
    private boolean isTraceMemberMachineBasicEligible(
            LhScheduleContext context,
            List<String> memberMachineCodes) {
        if (CollectionUtils.isEmpty(memberMachineCodes)) {
            return false;
        }
        for (String machineCode : memberMachineCodes) {
            MachineScheduleDTO memberMachine = Objects.isNull(context)
                    ? null : context.getMachineScheduleMap().get(machineCode);
            if (Objects.isNull(memberMachine)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 构建占用日志候选比较器。
     *
     * <p>完整复用正式选机八层软排序。该比较器只排序并插入新增日志候选，
     * 不交换正式可选机台之间的相对顺序。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param candidates 当前诊断排序的完整候选范围
     * @return 日志候选比较器
     */
    private Comparator<MachineScheduleDTO> buildDiagnosticMachineComparator(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> candidates) {
        return this.buildMachineComparator(context, sku);
    }

    /**
     * 将占用日志候选稳定插入正式候选顺序。
     *
     * <p>正式候选之间绝不交换相对位置；实际首选存在时固定保留为第一台。
     * 其它位置按诊断比较器插入，使新增占用机台尽量贴近现有业务排序。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param actualOrderedCandidates 正式候选顺序
     * @param actualSelectedMachine 实际首选机台
     * @param occupiedOnlyCandidates 仅日志展示候选
     * @return 合并后的日志顺序
     */
    private List<MachineScheduleDTO> mergeTraceCandidatesKeepingActualOrder(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> actualOrderedCandidates,
            MachineScheduleDTO actualSelectedMachine,
            List<MachineScheduleDTO> occupiedOnlyCandidates) {
        List<MachineScheduleDTO> mergedCandidates =
                new ArrayList<MachineScheduleDTO>(
                        PriorityTraceLogHelper.sizeOf(actualOrderedCandidates)
                                + PriorityTraceLogHelper.sizeOf(occupiedOnlyCandidates));
        if (!CollectionUtils.isEmpty(actualOrderedCandidates)) {
            mergedCandidates.addAll(actualOrderedCandidates);
        }
        if (CollectionUtils.isEmpty(occupiedOnlyCandidates)) {
            return mergedCandidates;
        }
        /*
         * 同班次优先规则是否启用必须由“正式候选 + 仅日志候选”的完整范围一次性决定。
         * 这里只额外复制候选引用，不复制机台或班次明细，空间复杂度仍为 O(候选数)。
         */
        List<MachineScheduleDTO> diagnosticCandidates =
                new ArrayList<MachineScheduleDTO>(
                        mergedCandidates.size() + occupiedOnlyCandidates.size());
        diagnosticCandidates.addAll(mergedCandidates);
        diagnosticCandidates.addAll(occupiedOnlyCandidates);
        Comparator<MachineScheduleDTO> comparator =
                this.buildDiagnosticMachineComparator(
                        context, sku, diagnosticCandidates);
        int minimumInsertIndex = Objects.isNull(actualSelectedMachine) ? 0 : 1;
        for (MachineScheduleDTO occupiedCandidate : occupiedOnlyCandidates) {
            int insertIndex = Math.min(minimumInsertIndex, mergedCandidates.size());
            while (insertIndex < mergedCandidates.size()
                    && comparator.compare(
                    occupiedCandidate, mergedCandidates.get(insertIndex)) >= 0) {
                insertIndex++;
            }
            mergedCandidates.add(insertIndex, occupiedCandidate);
        }
        return mergedCandidates;
    }

    /**
     * 记录当前新增 SKU 实际使用的候选机台优先级顺序。
     * <p>候选列表由新增排产主链完成动态过滤和选机顺序调整。本方法禁止重新执行业务候选
     * 过滤或正式选机排序，只允许在独立日志列表上按收尾时间调整展示顺序。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param orderedCandidates 本次实际选机使用的有序候选列表
     */
    @Override
    public void traceMachinePriorityOrder(LhScheduleContext context,
                                          SkuScheduleDTO sku,
                                          List<MachineScheduleDTO> orderedCandidates) {
        // 兼容直接调用旧入口的测试和非主链调用；完整主链通过快照重载输出占用观察范围。
        MachineScheduleDTO legacySelectedMachine =
                CollectionUtils.isEmpty(orderedCandidates)
                        ? null : orderedCandidates.get(0);
        MachinePriorityTraceSnapshot legacySnapshot =
                MachinePriorityTraceSnapshot.fromActualCandidates(
                        orderedCandidates, legacySelectedMachine);
        /*
         * 旧入口没有“候选后续是否真正提交”的结果参数，只能保持原调用语义：
         * 非空列表视为调用方已经确认首台命中，空列表视为最终无候选。
         * 新增排产主链必须调用带结果的快照入口，不再使用该兼容推断。
         */
        legacySnapshot = Objects.isNull(legacySelectedMachine)
                ? legacySnapshot.withNoHit("无日志候选机台")
                : legacySnapshot.withActualHit(legacySelectedMachine.getMachineCode());
        this.traceMachinePriorityOrder(context, sku, legacySnapshot);
    }

    /**
     * 输出当前选机时点的完整优先级日志。
     *
     * <p>快照已由调用处按真实选机候选池确定。本方法只复制日志候选并按冻结收尾时间
     * 调整展示顺序，然后格式化并写入过程日志，不修改快照或正式选机顺序。
     * 候选机台状态、前序占用、收尾时间、正式可开产时间和软排序指标全部读取冻结快照，
     * 禁止在延迟写日志时重新读取已经被后续排产推进的运行态。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param traceSnapshot 当前选机时点日志快照
     */
    @Override
    public void traceMachinePriorityOrder(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachinePriorityTraceSnapshot traceSnapshot) {
        if (!PriorityTraceLogHelper.isEnabled(context) || Objects.isNull(sku)
                || Objects.isNull(traceSnapshot)) {
            return;
        }
        if (!traceSnapshot.isSelectionOutcomeResolved()) {
            /*
             * 候选选择时点的快照只用于保留实时占用和排序信息。结果尚未确认时禁止落库，
             * 否则 dayN 停止扩机、换模失败、首检顺延等中间尝试会再次产生重复日志。
             */
            log.debug("选机优先级快照尚未确认结果，暂不写入过程日志, materialCode: {}, productStatus: {}",
                    sku.getMaterialCode(), sku.getProductStatus());
            return;
        }
        // 只有真正写入选机顺序日志时才累加，局部搜索静默分支不会消耗序号。
        int selectionCount = context.nextNewSpecMachineSelectionCount(sku);
        String title = "【" + resolvePriorityTraceTitleValue(sku.getMaterialCode())
                + "】【" + resolvePriorityTraceTitleValue(sku.getProductStatus())
                + "】选机优先级顺序【" + selectionCount + "】";
        List<MachineScheduleDTO> orderedCandidates = Objects.isNull(traceSnapshot)
                ? Collections.<MachineScheduleDTO>emptyList()
                : traceSnapshot.getOrderedCandidates();
        String selectedDisplayMachineCode =
                resolveSelectedDisplayMachineCode(traceSnapshot);
        String actualHitDisplayMachineCode =
                resolveActualHitDisplayMachineCode(traceSnapshot);
        String traceHeader = this.buildMachinePriorityTraceHeader(
                context, sku, traceSnapshot, selectedDisplayMachineCode, actualHitDisplayMachineCode);
        Map<String, Date> referenceTimeCache =
                new HashMap<String, Date>(Math.max(4, orderedCandidates.size() * 2));
        String logDetail;
        if (traceSnapshot.hasCandidateSections()) {
            String historicalSection = this.buildMachinePriorityTraceSectionDetail(
                    context, sku, traceSnapshot,
                    this.buildCandidateSectionTitle("[历史剩余产能机台]"),
                    traceSnapshot.getHistoricalResidualCapacityCandidates(),
                    traceHeader, referenceTimeCache);
            String currentSection = this.buildMachinePriorityTraceSectionDetail(
                    context, sku, traceSnapshot,
                    this.buildCandidateSectionTitle("[本次候选机台]"),
                    traceSnapshot.getCurrentCandidates(),
                    traceHeader, referenceTimeCache);
            logDetail = historicalSection + "\n\n" + currentSection;
        } else {
            logDetail = this.buildMachinePriorityTraceSectionDetail(
                    context, sku, traceSnapshot, StringUtils.EMPTY,
                    orderedCandidates, traceHeader, referenceTimeCache);
        }
        PriorityTraceLogHelper.logSortSummary(log, context, title, logDetail);
    }

    /**
     * 构建单个候选分段的日志明细。
     *
     * <p>分段只改变候选来源和记录范围；日志头、机台字段、字段顺序及展示排序全部复用
     * 原有逻辑。空候选段保留标题和日志头，并输出固定“无日志候选机台”。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param traceSnapshot 选机时点冻结快照
     * @param sectionTitle 分段标题；兼容旧日志时为空
     * @param candidates 当前分段候选
     * @param traceHeader 原日志头
     * @param referenceTimeCache 冻结收尾时间缓存
     * @return 当前分段完整日志明细
     */
    private String buildMachinePriorityTraceSectionDetail(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachinePriorityTraceSnapshot traceSnapshot,
            String sectionTitle,
            List<MachineScheduleDTO> candidates,
            String traceHeader,
            Map<String, Date> referenceTimeCache) {
        int candidateSize = PriorityTraceLogHelper.sizeOf(candidates);
        StringBuilder detailBuilder =
                new StringBuilder(Math.max(512, candidateSize * 360));
        if (StringUtils.isNotEmpty(sectionTitle)) {
            detailBuilder.append(sectionTitle).append('\n');
        }
        detailBuilder.append(traceHeader).append('\n');
        if (CollectionUtils.isEmpty(candidates)) {
            return detailBuilder.append("无日志候选机台").toString();
        }
        /*
         * 日志展示使用独立列表按冻结收尾时间稳定排序，收尾时间相同保持快照原顺序，空时间放最后。
         * 禁止修改快照中的正式候选顺序，首选候选和实际命中仍以主链已经确认的结果为准。
         */
        List<MachineScheduleDTO> displayCandidates =
                this.sortPriorityTraceDisplayCandidates(
                        context, sku, traceSnapshot, candidates, referenceTimeCache);
        for (int i = 0; i < displayCandidates.size(); i++) {
            MachineScheduleDTO machine = displayCandidates.get(i);
            /*
             * 主链优先读取正式模具分配前冻结的全部软排序指标。仅旧入口未携带指标时才按当前
             * 画像补算，保证新主链的正式排序、具体目标模具和延迟日志始终使用同一份数据。
             */
            MachinePriorityMetricSnapshot metricSnapshot =
                    traceSnapshot.resolvePriorityMetricSnapshot(machine.getMachineCode());
            if (Objects.isNull(metricSnapshot)) {
                metricSnapshot = this.resolveMachinePriorityMetricSnapshot(context, sku, machine);
            }
            int embryoMatchScore = metricSnapshot.getEmbryoMatchScore();
            int mouldShellMatchScore = metricSnapshot.getMouldShellMatchScore();
            int specMatchScore = metricSnapshot.getSpecMatchScore();
            int capsuleScore = metricSnapshot.getCapsuleScore();
            int proSizeMatchScore = metricSnapshot.getProSizeMatchScore();
            double inchDistance = metricSnapshot.getInchDistance();
            boolean mouldSetHardCompatible = metricSnapshot.isMouldSetHardCompatible();
            String embryoMatchedValue = metricSnapshot.getEmbryoMatchedValue();
            String mouldShellMatchedValue = metricSnapshot.getMouldShellMatchedValue();
            String specMatchedValue = metricSnapshot.getSpecMatchedValue();
            String proSizeMatchedValue = metricSnapshot.getProSizeMatchedValue();
            boolean singleControlMachine = metricSnapshot.isSingleControlMachine();
            boolean actualSelectable =
                    traceSnapshot.isPriorityTraceSelectable(machine.getMachineCode());
            boolean actualSelected =
                    traceSnapshot.isActualSelected(machine.getMachineCode());
            boolean actualHit =
                    traceSnapshot.isActualHit(machine.getMachineCode());
            String displayMachineCode =
                    traceSnapshot.resolveDisplayMachineCode(machine.getMachineCode());
            /*
             * 占用明细取候选构建时已经冻结的快照，不能在延迟写入时读取刚被本轮结果更新的运行态。
             */
            String occupationText =
                    traceSnapshot.resolveOccupationText(machine.getMachineCode());

            /*
             * 正式新增主链优先读取选机时点冻结的收尾时间，避免结果提交后机台 estimatedEndTime
             * 已被推进而污染延迟日志。旧日志入口未携带冻结值时，继续回落到原有实时解析逻辑，
             * 保持非默认策略和历史测试替身兼容。
             */
            Date traceEndingTime = this.resolvePriorityTraceDisplayEndingTime(
                    context, sku, traceSnapshot, machine, referenceTimeCache);
            /*
             * 换模/换活字块完成时间与真实可开产时间都取选机时点冻结的计划，避免排产提交后
             * 机台运行态被推进而误显示本轮实际开工时间。未参与逐班筛选的机台保持“无（未知班次）”。
             */
            Date traceChangeoverEndTime =
                    traceSnapshot.resolveTraceChangeoverEndTime(machine.getMachineCode());
            Date preparationAvailableTime =
                    traceSnapshot.resolvePreparationAvailableTime(machine.getMachineCode());
            Date realAvailableProductionTime =
                    traceSnapshot.resolveRealAvailableProductionTime(machine.getMachineCode());
            detailBuilder.append(i + 1).append(". ")
                    .append(resolvePriorityTraceTitleValue(displayMachineCode))
                    .append("｜机台类型：")
                    .append(singleControlMachine ? "单控机台" : "普通机台")
                    .append("｜状态：").append(actualSelectable ? "可用" : "已被占用")
                    .append("｜实际范围：").append(actualSelectable ? "实际可选" : "仅日志展示")
                    .append("｜本轮首选候选：").append(resolveYesNo(actualSelected))
                    .append("｜实际命中：").append(resolveYesNo(actualHit))
                    .append("｜收尾时间：")
                    .append(resolveTimeShiftText(context, traceEndingTime))
                    .append("｜可开产时间（换模/换活字块完成时间）：")
                    .append(resolveTimeShiftText(context, traceChangeoverEndTime))
                    .append("｜准备完成时间：")
                    .append(resolveTimeShiftText(context, preparationAvailableTime))
                    .append("｜正式可开产时间：")
                    .append(resolveTimeShiftText(context, realAvailableProductionTime))
                    .append("｜占用SKU：").append(occupationText)
                    .append("｜单控硬规则：")
                    .append(singleControlMachine ? "满足" : "不适用")
                    .append("｜同胎胚：").append(resolveMatchedValueText(embryoMatchScore == 0, embryoMatchedValue))
                    .append("｜模套硬兼容：").append(resolveYesNo(mouldSetHardCompatible))
                    .append("｜候选目标模具：")
                    .append(MachinePriorityMetricSnapshot.resolveTraceText(
                            metricSnapshot.getTargetMouldCodes()))
                    .append("｜候选目标模壳：")
                    .append(MachinePriorityMetricSnapshot.resolveTraceText(
                            metricSnapshot.getTargetMouldShellStandards()))
                    .append("｜选机前在机模具：")
                    .append(MachinePriorityMetricSnapshot.resolveTraceText(
                            metricSnapshot.getMachineBoundMouldCodes()))
                    .append("｜选机前在机模壳：")
                    .append(MachinePriorityMetricSnapshot.resolveTraceText(
                            metricSnapshot.getMachineBoundMouldShellStandards()))
                    .append("｜同模壳：").append(resolveMatchedValueText(mouldShellMatchScore == 0, mouldShellMatchedValue))
                    .append("｜同规格：").append(resolveMatchedValueText(specMatchScore == 0, specMatchedValue))
                    .append("｜胶囊共用性：").append(capsuleScore)
                    .append("（").append(resolveYesNo(capsuleScore == 0)).append("）")
                    .append("｜同英寸：").append(resolveMatchedValueText(proSizeMatchScore == 0, proSizeMatchedValue))
                    .append("｜相近英寸：").append(resolvePriorityInchDistance(inchDistance));
            if (i < displayCandidates.size() - 1) {
                detailBuilder.append('\n');
            }
        }
        return detailBuilder.toString();
    }

    /**
     * 构建候选分段标题。
     *
     * @param sectionName 固定分段名称
     * @return 不携带日期的候选分段标题
     */
    private String buildCandidateSectionTitle(String sectionName) {
        return sectionName;
    }

    /**
     * 构建选机日志顶部的结果摘要。
     *
     * @param sku 当前待选机 SKU
     * @param traceSnapshot 已确认命中或未命中的日志快照
     * @param selectedDisplayMachineCode 首选候选展示编码
     * @param actualHitDisplayMachineCode 实际命中展示编码
     * @return 包含首选候选、实际命中、结果及终止原因的多行摘要
     */
    private String buildMachinePriorityTraceHeader(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachinePriorityTraceSnapshot traceSnapshot,
            String selectedDisplayMachineCode,
            String actualHitDisplayMachineCode) {
        StringBuilder headerBuilder = new StringBuilder(256);
        headerBuilder.append("物料： ")
                .append(sku.getMaterialCode())
                .append("  产品状态： ")
                .append(SkuConstructionRefResolverUtil.resolveProductStatusDesc(
                        sku.getProductStatus()))
                .append("  结构名称： ")
                .append(resolvePriorityTraceTitleValue(sku.getStructureName()))
                .append("  类型： ")
                .append(resolvePriorityTraceTitleValue(traceSnapshot.getTraceSkuType()))
                .append("  计划日期： ")
                .append(this.resolvePlanDateText(traceSnapshot.getTraceScheduleDate()))
                .append("  本轮排序： ")
                .append(traceSnapshot.getTraceSortRank())
                .append("  月计划dayN： ")
                .append(this.buildMonthPlanDayNText(context, sku))
                .append("  班产： ")
                .append(sku.getShiftCapacity())
                .append("  最早胎胚可供硫化时间： ")
                .append(this.resolveEmbryoAvailableTimeText(context, sku))
                .append('\n')
                .append("本轮首选候选机台：")
                .append(StringUtils.isEmpty(selectedDisplayMachineCode)
                        ? "无" : selectedDisplayMachineCode)
                .append('\n')
                .append("本轮实际命中机台：")
                .append(StringUtils.isEmpty(actualHitDisplayMachineCode)
                        ? "无" : actualHitDisplayMachineCode)
                .append('\n')
                .append("本轮选机结果：")
                .append(traceSnapshot.isSelectionSucceeded() ? "命中" : "未命中");
        if (!traceSnapshot.isSelectionSucceeded()
                && StringUtils.isNotEmpty(traceSnapshot.getNoHitReason())) {
            headerBuilder.append('\n')
                    .append("终止原因：")
                    .append(traceSnapshot.getNoHitReason());
        }
        return headerBuilder.toString();
    }

    /**
     * 解析选机日志中的计划日期文本。
     *
     * <p>计划日期取选机快照冻结的业务日期（traceScheduleDate），
     * 仅用于日志展示，不参与选机或排产计算。</p>
     *
     * @param planDate 选机时点冻结的业务日期
     * @return yyyy-MM-dd 格式计划日期；日期缺失时返回“未知”
     */
    private String resolvePlanDateText(Date planDate) {
        return resolvePriorityTraceTitleValue(
                LhScheduleTimeUtil.formatDate(planDate));
    }

    /**
     * 解析选机日志中的最早胎胚可供硫化时间文本。
     *
     * <p>胎胚时间按 SKU 结构名称读取配置表，只用于日志展示，不参与选机或排产计算。</p>
     *
     * @param context 排程上下文
     * @param sku 当前选机 SKU
     * @return yyyy-MM-dd HH:mm:ss 格式胎胚可供时间；未命中配置时返回“无”
     */
    private String resolveEmbryoAvailableTimeText(LhScheduleContext context, SkuScheduleDTO sku) {
        Date availableTime =
                NewSpecEmbryoAvailableTimeResolver.resolveEarliestAvailableTime(context, sku);
        return Objects.isNull(availableTime)
                ? "无"
                : LhScheduleTimeUtil.formatDateTime(availableTime);
    }

    /**
     * 构建月计划 T~T+2 日计划量（dayN）逗号分隔文本。
     *
     * <p>复用 {@link MonthPlanDateResolver#resolveDayQty} 按业务日期读取月计划 dayN，
     * 与排程结果落库 dayNRange 同口径；仅用于日志展示，不影响新增排产和选机。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @return 逗号分隔的 dayN 计划量，如 "48,48,80"；窗口起点缺失时返回“未知”
     */
    private String buildMonthPlanDayNText(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleDate()) || Objects.isNull(sku)) {
            return "未知";
        }
        LocalDate windowStartDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        StringBuilder dayNBuilder = new StringBuilder(16);
        for (int offset = 0; offset < 3; offset++) {
            if (offset > 0) {
                dayNBuilder.append(",");
            }
            LocalDate productionDate = windowStartDate.plusDays(offset);
            dayNBuilder.append(MonthPlanDateResolver.resolveDayQty(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate));
        }
        return dayNBuilder.toString();
    }

    /**
     * 按日志实际展示的收尾时间生成独立候选顺序。
     *
     * <p>本方法只复制并排序日志列表，不修改快照保存的正式选机顺序。排序采用稳定排序，
     * 收尾时间相同继续保持快照原顺序，收尾时间为空的机台统一放在最后。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param traceSnapshot 选机时点日志快照
     * @param orderedCandidates 快照中的原始日志候选顺序
     * @param profileCache 候选时间画像缓存
     * @return 仅供日志展示的收尾时间升序列表
     */
    private List<MachineScheduleDTO> sortPriorityTraceDisplayCandidates(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachinePriorityTraceSnapshot traceSnapshot,
            List<MachineScheduleDTO> orderedCandidates,
            Map<String, Date> referenceTimeCache) {
        List<MachineScheduleDTO> displayCandidates = orderedCandidates.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        displayCandidates.sort(Comparator.comparing(
                (MachineScheduleDTO machine) ->
                        this.resolvePriorityTraceDisplayEndingTime(
                                context, sku, traceSnapshot, machine, referenceTimeCache),
                Comparator.nullsLast(Comparator.naturalOrder())));
        return displayCandidates;
    }

    /**
     * 获取机台在选机日志中实际展示并用于展示排序的收尾时间。
     *
     * <p>正式新增排产优先读取选机时点冻结值，避免排产提交后机台时间被推进；
     * 兼容旧入口时只解析机台真实收尾参考时间，不再计算已废弃的生产窗口组和班次距离档；
     * 无占用机台仍沿用窗口起点展示口径。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param traceSnapshot 选机时点日志快照
     * @param machine 日志候选机台
     * @param referenceTimeCache 候选机台收尾参考时间缓存
     * @return 日志展示收尾时间，无法确定时返回 null
     */
    private Date resolvePriorityTraceDisplayEndingTime(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachinePriorityTraceSnapshot traceSnapshot,
            MachineScheduleDTO machine,
            Map<String, Date> referenceTimeCache) {
        if (Objects.isNull(machine)) {
            return null;
        }
        if (traceSnapshot.hasPriorityTraceEndingTime(machine.getMachineCode())) {
            return traceSnapshot.resolvePriorityTraceEndingTime(machine.getMachineCode());
        }
        Date referenceTime = referenceTimeCache.get(machine.getMachineCode());
        if (!referenceTimeCache.containsKey(machine.getMachineCode())) {
            referenceTime = this.resolveAlignedCandidateReferenceTime(
                    context, sku, machine);
            referenceTimeCache.put(machine.getMachineCode(), referenceTime);
        }
        return this.resolvePriorityTraceEndingTime(
                context, referenceTime,
                traceSnapshot.resolveOccupationText(machine.getMachineCode()));
    }

    /**
     * 解析日志顶部的实际首选展示编码。
     *
     * @param traceSnapshot 日志快照
     * @return 普通机台编码、单控整机组合编码或 null
     */
    private String resolveSelectedDisplayMachineCode(
            MachinePriorityTraceSnapshot traceSnapshot) {
        if (Objects.isNull(traceSnapshot)
                || StringUtils.isEmpty(traceSnapshot.getActualSelectedMachineCode())) {
            return null;
        }
        return traceSnapshot.resolveDisplayMachineCode(
                traceSnapshot.getActualSelectedMachineCode());
    }

    /**
     * 解析日志顶部的实际命中展示编码。
     *
     * @param traceSnapshot 已确认结果的日志快照
     * @return 普通机台编码、单控整机组合编码或 null
     */
    private String resolveActualHitDisplayMachineCode(
            MachinePriorityTraceSnapshot traceSnapshot) {
        if (Objects.isNull(traceSnapshot)
                || StringUtils.isEmpty(traceSnapshot.getActualHitMachineCode())) {
            return null;
        }
        return traceSnapshot.resolveDisplayMachineCode(
                traceSnapshot.getActualHitMachineCode());
    }

    /**
     * 格式化选机匹配项及其实际命中值。
     *
     * @param matched 是否命中
     * @param matchedValue 本次排序判断实际使用的命中值
     * @return 未命中返回“否”，命中返回“是（实际值）”
     */
    private String resolveMatchedValueText(boolean matched, String matchedValue) {
        if (!matched) {
            return "否";
        }
        return StringUtils.isEmpty(matchedValue) ? "是" : "是（" + matchedValue + "）";
    }

    /**
     * 解析选机优先级日志标题字段。
     *
     * @param value 原始字段值
     * @return 非空字段值，缺失时返回“未知”
     */
    private String resolvePriorityTraceTitleValue(String value) {
        return StringUtils.isEmpty(value) ? "未知" : value;
    }

    /**
     * 解析时间及其所在班次，统一输出“时间（班次）”格式文本。
     *
     * @param context 排程上下文
     * @param referenceTime 待格式化的时间
     * @return “时间（班次）”格式文本
     */
    private String resolveTimeShiftText(LhScheduleContext context, Date referenceTime) {
        if (Objects.isNull(referenceTime)) {
            return "无（未知班次）";
        }
        if (Objects.isNull(context.getScheduleDate())) {
            return PriorityTraceLogHelper.formatDateTime(referenceTime) + "（未知班次）";
        }
        int shiftIndex = LhScheduleTimeUtil.getShiftIndex(context, context.getScheduleDate(), referenceTime);
        LhShiftConfigVO shift = shiftIndex < 0
                ? null : LhScheduleTimeUtil.getShiftByIndex(context, context.getScheduleDate(), shiftIndex);
        String shiftName = Objects.nonNull(shift) && StringUtils.isNotEmpty(shift.getShiftName())
                ? shift.getShiftName() : "未知班次";
        return PriorityTraceLogHelper.formatDateTime(referenceTime) + "（" + shiftName + "）";
    }

    /**
     * 解析选机优先级日志展示的收尾时间。
     *
     * <p>日志占用快照为“无”时，说明该机台在本次选机时点没有有效生产占用，
     * 收尾时间按本次八班窗口首班开始时间展示；其余机台继续使用实际候选画像参考时间。
     * 本方法只影响日志文本，不修改机台运行态、候选排序或正式产能计算。</p>
     *
     * @param context 排程上下文
     * @param candidateReferenceTime 实际候选画像参考时间
     * @param occupationText 选机时点冻结的占用明细
     * @return 日志展示收尾时间
     */
    private Date resolvePriorityTraceEndingTime(
            LhScheduleContext context,
            Date candidateReferenceTime,
            String occupationText) {
        if (!StringUtils.equals("无", occupationText)) {
            return candidateReferenceTime;
        }
        Date windowStartTime = Objects.isNull(context)
                ? null : this.resolveScheduleWindowStartTime(context);
        return Objects.nonNull(windowStartTime)
                ? windowStartTime : candidateReferenceTime;
    }

    /**
     * 将布尔排序结果转换为统一中文文本。
     *
     * @param matched 是否命中
     * @return 是/否
     */
    private String resolveYesNo(boolean matched) {
        return matched ? "是" : "否";
    }

    /**
     * 格式化相近英寸排序指标。
     *
     * @param inchDistance 当前排序使用的英寸差值
     * @return 英寸差值；无法计算时返回“未知”
     */
    private String resolvePriorityInchDistance(double inchDistance) {
        return inchDistance >= Double.MAX_VALUE ? "未知" : String.format("%.1f", inchDistance);
    }

    /**
     * 获取本批次共享的模具运行态。
     *
     * @param context 排程上下文
     * @return 模具运行态上下文
     */
    private MouldResourceContext resolveMouldResourceContext(LhScheduleContext context) {
        if (Objects.isNull(context.getMouldResourceContext())) {
            context.setMouldResourceContext(MouldResourceContext.from(context));
        }
        return context.getMouldResourceContext();
    }

    /**
     * 判断机台是否为当前SKU的不可作业机台。
     *
     * @param notAllowedMachineCodes 不可作业机台编码集合
     * @param machine 候选机台
     * @return true-不可作业，false-允许继续校验
     */
    private boolean isNotAllowedMachine(Set<String> notAllowedMachineCodes, MachineScheduleDTO machine) {
        return !CollectionUtils.isEmpty(notAllowedMachineCodes)
                && machine != null
                && notAllowedMachineCodes.contains(machine.getMachineCode());
    }

    /**
     * 判断机台是否满足当前排程可用条件。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param mouldResourceContext 本批次模具运行态
     * @param skuInch SKU英寸
     * @param machine 候选机台
     * @return true-可用，false-不可用
     */
    private MachineAvailabilityReason resolveMachineAvailabilityReason(LhScheduleContext context, SkuScheduleDTO sku,
                                                                      MouldResourceContext mouldResourceContext,
                                                                      BigDecimal skuInch,
                                                                      SpecialMaterialMatchResult matchResult,
                                                                      MachineScheduleDTO machine) {
        // 正向、反向和指定机台入口共同执行结构与专供机双向硬约束。
        if (!machineSupplyStructureRule.canMachineSelectStructure(
                context, machine.getMachineCode(), sku)) {
            return MachineAvailabilityReason.SUPPLY_STRUCTURE_MISMATCH;
        }
        // 停产保机机台仍由原续作SKU和在机模具占用，属于硬排除资源，不能进入任何新增选机排序。
        if (context.isContinuousStopHoldMachine(machine.getMachineCode())) {
            return MachineAvailabilityReason.CONTINUOUS_STOP_HOLD;
        }
        if (!MachineStatusUtil.isEnabled(machine.getStatus())) {
            return MachineAvailabilityReason.DISABLED;
        }
        if (!LhMachineHardMatchUtil.isInchInRange(
                skuInch, machine.getDimensionMinimum(), machine.getDimensionMaximum())) {
            return MachineAvailabilityReason.INCH_MISMATCH;
        }
        // 模套硬兼容只负责候选准入；实际同模壳由候选机台当前绑定模具与目标SKU模具台账独立判断。
        if (!LhMachineHardMatchUtil.isMouldSetHardCompatible(context, sku, machine)) {
            return MachineAvailabilityReason.MOULD_SET_MISMATCH;
        }
        MachineAvailabilityReason specialSupportReason =
                resolveSpecialSupportAvailabilityReason(matchResult, machine);
        if (MachineAvailabilityReason.AVAILABLE != specialSupportReason) {
            return specialSupportReason;
        }
        return this.isMouldCompatible(context, sku, machine, mouldResourceContext)
                ? MachineAvailabilityReason.AVAILABLE
                : MachineAvailabilityReason.MOULD_CONFLICT;
    }

    /**
     * 解析特殊物料支持能力校验结果。
     *
     * @param matchResult 特殊物料命中结果
     * @param machine 候选机台
     * @return 机台可用原因
     */
    private MachineAvailabilityReason resolveSpecialSupportAvailabilityReason(
            SpecialMaterialMatchResult matchResult, MachineScheduleDTO machine) {
        if (Objects.isNull(matchResult) || !matchResult.isSpecial()) {
            return MachineAvailabilityReason.AVAILABLE;
        }
        for (String category : matchResult.getCategories()) {
            LhSpecialMaterialCategoryEnum categoryEnum =
                    LhSpecialMaterialCategoryEnum.getByCode(category);
            if (LhSpecialMaterialCategoryEnum.WIDE_BASE_195 == categoryEnum
                    && !LhMachineHardMatchUtil.isCategorySupported(categoryEnum, machine)) {
                return MachineAvailabilityReason.SPECIAL_195_UNSUPPORTED;
            }
            if (LhSpecialMaterialCategoryEnum.WIDE_BASE_225 == categoryEnum
                    && !LhMachineHardMatchUtil.isCategorySupported(categoryEnum, machine)) {
                return MachineAvailabilityReason.SPECIAL_225_UNSUPPORTED;
            }
            if (LhSpecialMaterialCategoryEnum.CHIP_TIRE == categoryEnum
                    && !LhMachineHardMatchUtil.isCategorySupported(categoryEnum, machine)) {
                return MachineAvailabilityReason.SPECIAL_CHIP_UNSUPPORTED;
            }
            if (Objects.isNull(categoryEnum)) {
                return MachineAvailabilityReason.SPECIAL_CATEGORY_UNSUPPORTED;
            }
        }
        return MachineAvailabilityReason.AVAILABLE;
    }

    /**
     * 判断机台计划停机是否超过自动换机阈值。
     *
     * @param context 排程上下文
     * @param sku 当前候选物料，用于解析对齐后的候选时间窗
     * @param machine 候选机台
     * @return true-超过阈值，false-未超过阈值
     */
    private boolean hasPlanStopExceededTimeout(LhScheduleContext context,
                                               SkuScheduleDTO sku,
                                               MachineScheduleDTO machine) {
        return this.hasPlanStopExceededTimeout(context, sku, machine, context.getDevicePlanShutList(),
                this.resolveStopTimeoutMillis(context));
    }

    /**
     * 读取本轮自动换机停机时长阈值。
     *
     * @param context 当前排程上下文
     * @return 允许的停机毫秒数
     */
    private long resolveStopTimeoutMillis(LhScheduleContext context) {
        return context.getParamIntValue(LhScheduleParamConstant.MACHINE_STOP_TIMEOUT_HOURS,
                LhScheduleConstant.MACHINE_STOP_TIMEOUT_HOURS) * MILLIS_PER_HOUR;
    }

    /**
     * 校验有效停机区间是否严格超过配置时长。
     *
     * @param plan 停机计划
     * @param timeoutMillis 停机阈值毫秒数
     * @return 有效区间超过阈值时返回 true
     */
    private boolean exceedsStopDuration(MdmDevicePlanShut plan, long timeoutMillis) {
        return plan != null && plan.getBeginDate() != null && plan.getEndDate() != null
                && plan.getEndDate().after(plan.getBeginDate())
                && plan.getEndDate().getTime() - plan.getBeginDate().getTime() > timeoutMillis;
    }

    /**
     * 在当前停机视图中按原盘点优先级筛选，再判断超长计划与机台候选窗口的交集。
     *
     * @param context 排程上下文
     * @param sku 当前物料
     * @param machine 候选机台
     * @param stopPlans 本次匹配的完整设备停机视图
     * @param timeoutMillis 停机阈值毫秒数
     * @return 存在与候选时间相交的超长计划时返回 true
     */
    private boolean hasPlanStopExceededTimeout(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine, List<MdmDevicePlanShut> stopPlans, long timeoutMillis) {
        for (MdmDevicePlanShut plan : LhInventoryPlanMatcher.matchStopPlans(stopPlans, machine.getMachineCode())) {
            if (this.exceedsStopDuration(plan, timeoutMillis)) {
                Date referenceTime = this.resolveAlignedCandidateReferenceTime(context, sku, machine);
                if (this.isPlanStopOverlapCandidateWindow(plan, referenceTime,
                        this.resolveCandidateWindowEndTime(context, referenceTime))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 解析候选机台的待排起点。
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 待排起点
     */
    private Date resolveCandidateReferenceTime(LhScheduleContext context, MachineScheduleDTO machine) {
        Date releasedMachineReferenceTime = resolveReleasedContinuousMachineReferenceTime(context, machine);
        Date candidateReferenceTime = releasedMachineReferenceTime;
        if (Objects.isNull(candidateReferenceTime)) {
            candidateReferenceTime = resolveMachineOccupiedEndTime(context, machine);
        }
        if (Objects.isNull(candidateReferenceTime)) {
            candidateReferenceTime = Objects.nonNull(context.getScheduleDate())
                    ? context.getScheduleDate() : context.getScheduleTargetDate();
        }
        return candidateReferenceTime;
    }

    /**
     * 解析机台已占用结束时间。
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 已占用结束时间
     */
    private Date resolveMachineOccupiedEndTime(LhScheduleContext context, MachineScheduleDTO machine) {
        Date machineEndTime = Objects.nonNull(machine) ? machine.getEstimatedEndTime() : null;
        Date assignedEndTime = Objects.nonNull(machine)
                ? resolveLatestAssignedEndTime(context, machine.getMachineCode()) : null;
        if (Objects.isNull(machineEndTime)) {
            return assignedEndTime;
        }
        if (Objects.isNull(assignedEndTime)) {
            return machineEndTime;
        }
        return machineEndTime.after(assignedEndTime) ? machineEndTime : assignedEndTime;
    }

    /**
     * 获取同一机台已登记有效结果的最新结束时间。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @return 最新有效结果结束时间
     */
    private Date resolveLatestAssignedEndTime(LhScheduleContext context, String machineCode) {
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)) {
            return null;
        }
        List<LhScheduleResult> assignedResults = context.getMachineAssignmentMap().get(machineCode);
        if (CollectionUtils.isEmpty(assignedResults)) {
            return null;
        }
        return assignedResults.stream()
                .filter(result -> Objects.nonNull(result)
                        && Objects.nonNull(result.getDailyPlanQty())
                        && result.getDailyPlanQty() > 0
                        && Objects.nonNull(result.getSpecEndTime()))
                .map(LhScheduleResult::getSpecEndTime)
                .max(Date::compareTo)
                .orElse(null);
    }

    /**
     * 新增选机画像只允许从当前排程窗口首班开始评估换模，不提前借用窗口外空档。
     *
     * @param context 排程上下文
     * @param referenceTime 机台参考结束时间
     * @return 与排程窗口首班对齐后的参考时间
     */
    private Date alignCandidateReferenceTimeToWindowStart(LhScheduleContext context, Date referenceTime) {
        if (referenceTime == null || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return referenceTime;
        }
        Date windowStartTime = context.getScheduleWindowShifts().get(0).getShiftStartDateTime();
        if (windowStartTime != null && referenceTime.before(windowStartTime)) {
            return windowStartTime;
        }
        return referenceTime;
    }

    /**
     * 解析新增选机场景的对齐后参考时间。
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 与排程窗口首班对齐后的参考时间
     */
    private Date resolveAlignedCandidateReferenceTime(LhScheduleContext context, MachineScheduleDTO machine) {
        return alignCandidateReferenceTimeToWindowStart(context, resolveCandidateReferenceTime(context, machine));
    }

    /**
     * 解析指定SKU新增选机场景的对齐后参考时间。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 与排程窗口及来源原模清洗完成时刻对齐后的参考时间
     */
    private Date resolveAlignedCandidateReferenceTime(LhScheduleContext context,
                                                      SkuScheduleDTO sku,
                                                      MachineScheduleDTO machine) {
        // 普通机台不消费单控模式快照，只有实际进入单控候选时才校验单模/双模。
        if (machine != null
                && isSingleControlMachine(context, machine.getMachineCode())
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)) {
            MachineScheduleDTO pairMachine = LhSingleControlMachineUtil.resolvePairMachine(context, machine.getMachineCode());
            Date currentSideReferenceTime = resolveAlignedCandidateReferenceTime(
                    context, machine);
            Date pairSideReferenceTime = resolveAlignedCandidateReferenceTime(
                    context, pairMachine);
            // 正规SKU按整机占用单控机台，最早换模起点必须等L/R两边都释放。
            return this.resolveLaterTime(this.resolveLaterTime(currentSideReferenceTime, pairSideReferenceTime),
                    context.resolveOnlySandBlastRequeueNotBeforeTime(sku));
        }
        return this.resolveLaterTime(this.resolveAlignedCandidateReferenceTime(context, machine),
                context.resolveOnlySandBlastRequeueNotBeforeTime(sku));
    }

    /**
     * 获取两个时间中较晚的一个。
     *
     * @param first 第一个时间
     * @param second 第二个时间
     * @return 较晚时间
     */
    private Date resolveLaterTime(Date first, Date second) {
        if (Objects.isNull(first)) {
            return second;
        }
        if (Objects.isNull(second)) {
            return first;
        }
        return first.after(second) ? first : second;
    }

    /**
     * 解析候选机台可排窗口结束时间。
     *
     * @param context 排程上下文
     * @param referenceTime 待排起点
     * @return 可排窗口结束时间
     */
    private Date resolveCandidateWindowEndTime(LhScheduleContext context, Date referenceTime) {
        Date windowEndTime = null;
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (shift == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            if (windowEndTime == null || shift.getShiftEndDateTime().after(windowEndTime)) {
                windowEndTime = shift.getShiftEndDateTime();
            }
        }
        if (windowEndTime != null && (referenceTime == null || windowEndTime.after(referenceTime))) {
            return windowEndTime;
        }
        return referenceTime;
    }

    /**
     * 判断长停机是否与机台待排窗口重叠。
     *
     * @param planShut 停机计划
     * @param referenceTime 待排起点
     * @param windowEndTime 待排窗口结束
     * @return true-重叠；false-不重叠
     */
    private boolean isPlanStopOverlapCandidateWindow(MdmDevicePlanShut planShut, Date referenceTime, Date windowEndTime) {
        if (referenceTime == null) {
            return false;
        }
        if (windowEndTime == null || !windowEndTime.after(referenceTime)) {
            return !referenceTime.before(planShut.getBeginDate()) && referenceTime.before(planShut.getEndDate());
        }
        return planShut.getBeginDate().before(windowEndTime) && planShut.getEndDate().after(referenceTime);
    }

    /**
     * 选择调用方当前所处的查询范围：日循环外排序是窗口预检，日循环内使用实际业务日。
     * <p>仅喷砂来源及需要清洗原模的普通候选等待模具可用节点，避免日首预检永久排除合法接收。
     * 不回写currentScheduleDate或机台释放时间；正式准备仍须执行完整时间轴校验。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待排SKU，按来源事件确定原模清洗下限
     * @param machine 当前候选机台
     * @return 当前模具可用或原模喷砂完成后的明确预检时刻，不预留接收机台
     */
    private Date resolveMouldReferenceTime(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        Date businessDate = context.getCurrentScheduleDate();
        Date resourceTime = Objects.isNull(businessDate)
                ? LhScheduleTimeUtil.resolveWindowResourceReferenceTime(context, machine)
                : LhScheduleTimeUtil.resolveDayResourceReferenceTime(context, businessDate, machine);
        Date referenceTime = this.resolveLaterTime(resourceTime, context.resolveOnlySandBlastRequeueNotBeforeTime(sku));
        return this.resolveMouldResourceContext(context).resolveSandBlastAvailableTime(
                sku.getMaterialCode(), machine.getMachineCode(), referenceTime);
    }

    /**
     * 检查SKU模具是否与已占用模具兼容。
     *
     * <p>候选预检与正式分配共用当前绑定、可释放旧模具、已占用模具和机台模数口径。
     * 历史结果仅用于初始化机台最新绑定，不再将已换下的模具持续判定为占用。</p>
     *
     * @param context 当前窗口或业务日上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @param mouldResourceContext 本批次模具运行态
     * @return true-按机台模数可分配，false-模具资源不足
     */
    private boolean isMouldCompatible(LhScheduleContext context, SkuScheduleDTO sku,
                                      MachineScheduleDTO machine,
                                      MouldResourceContext mouldResourceContext) {
        if (!mouldResourceContext.hasMouldResourceDefinition(sku.getMaterialCode())) {
            // 保持既有数据校验边界：无任何模具关系时不在候选初筛提前改变结果，由正式分配链路记录基础数据问题。
            return true;
        }
        MouldResourceAllocationResult previewResult = mouldResourceContext.previewPreferredAllocation(
                sku, machine, this.resolveMouldReferenceTime(context, sku, machine));
        context.getShiftRemarkRuntime().recordMould(context, sku, previewResult, "MACHINE_MATCH_MOULD_PRECHECK");
        return previewResult.isAllowed();
    }

    /**
     * 判断英寸值是否在机台寸口范围内
     *
     * @param skuInch SKU英寸
     * @param minInch 机台最小寸口
     * @param maxInch 机台最大寸口
     * @return true-命中范围，false-未命中
     */
    /**
     * 从规格寸口字符串中提取英寸数值
     * <p>如 "225/65R17" 提取17.0，"17.5" 直接解析为17.5</p>
     */
    private BigDecimal parseInch(String proSize) {
        return LhMachineHardMatchUtil.parseInch(proSize);
    }

    /**
     * 对候选机台进行多维度排序。
     *
     * @param context 排程上下文
     * @param candidates 候选机台
     * @param sku 待排SKU
     */
    private void sortCandidates(LhScheduleContext context,
                                List<MachineScheduleDTO> candidates,
                                SkuScheduleDTO sku) {
        // 同胎胚→同模壳→同规格→胶囊共用→同英寸→相近英寸→收尾时间→机台编码。
        candidates.sort(this.buildMachineComparator(context, sku));
    }

    /**
     * 构建“需开产同班次优先组，或生产窗口组与距离档回退”的比较器。
     *
     * <p>只要至少一台窗口内合法候选的 {@code productionStartTime} 与物料需开产时间
     * 位于同一班次，就先把所有此类候选收敛为优先组。优先组内部不再比较生产窗口组和
     * 时间距离档，直接按 SKU 资源保护档及既有单控、胎胚、模壳、规格等软规则选择最优机台。</p>
     *
     * <p>只有同班次候选数量为0时，全部候选才完整沿用既有顺序：生产窗口组、SKU资源
     * 保护档、班次距离档、现有业务软规则。即使存在同班次候选，也不删除其它窗口内合法
     * 候选；同班次优先组正式分配失败后，仍可由现有新增主链继续尝试后续候选。</p>
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @param profileCache 候选时间画像缓存
     * @param productionGateTime 当前 SKU 生产门禁
     * @param preferRequiredProductionShift 是否存在需开产同班次候选并启用优先组
     * @return 生产窗口分组比较器
     */
    private Comparator<MachineScheduleDTO> buildProductionWindowComparator(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            Map<String, CandidateWindowProfile> profileCache,
            Date productionGateTime,
            boolean preferRequiredProductionShift) {
        Comparator<MachineScheduleDTO> businessComparator =
                this.buildMachineComparator(context, sku);
        return (left, right) -> this.compareProductionWindowCandidate(
                context, sku, left, right, profileCache,
                productionGateTime, preferRequiredProductionShift,
                businessComparator);
    }

    /**
     * 按正式新增选机的完整排序层级比较两台候选机台。
     *
     * <p>该方法同时供正式候选排序和占用候选诊断排序复用，防止日志展示仍按旧的
     * “生产窗口组后直接比较单控”口径，造成日志首选与正式候选顺序不一致。</p>
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @param left 左候选机台
     * @param right 右候选机台
     * @param profileCache 当前一次比较复用的候选时间画像
     * @param productionGateTime 当前 SKU 统一生产门禁
     * @param preferRequiredProductionShift 是否启用需开产同班次优先组
     * @param businessComparator 现有单控、胎胚、模壳等软排序比较器
     * @return 小于0表示左候选优先，大于0表示右候选优先
     */
    private int compareProductionWindowCandidate(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO left,
            MachineScheduleDTO right,
            Map<String, CandidateWindowProfile> profileCache,
            Date productionGateTime,
            boolean preferRequiredProductionShift,
            Comparator<MachineScheduleDTO> businessComparator) {
        CandidateWindowProfile leftProfile = this.resolveCandidateWindowProfile(
                context, sku, left, profileCache, productionGateTime);
        CandidateWindowProfile rightProfile = this.resolveCandidateWindowProfile(
                context, sku, right, profileCache, productionGateTime);

        /*
         * 第一层：同需开产班次优先组属于本次最新业务口径。该层仅改变候选顺序，不做硬过滤，
         * 因此正式分配失败时仍能继续尝试后面的生产窗口和距离档候选。
         */
        int compareResult = Integer.compare(
                this.resolveRequiredProductionShiftSortLevel(
                        leftProfile, preferRequiredProductionShift),
                this.resolveRequiredProductionShiftSortLevel(
                        rightProfile, preferRequiredProductionShift));
        if (compareResult != 0) {
            return compareResult;
        }

        if (preferRequiredProductionShift
                && leftProfile.isProductionStartInRequiredShift()) {
            /*
             * 两台机台都已命中同一需开产班次时，业务要求不再用分钟或距离档打破同班次组，
             * 先保留正规 SKU 普通机台资源，再完整复用既有业务软排序。
             */
            compareResult = Integer.compare(
                    this.resolveSkuResourceProtectionLevel(context, sku, left),
                    this.resolveSkuResourceProtectionLevel(context, sku, right));
            if (compareResult != 0) {
                return compareResult;
            }
            return businessComparator.compare(left, right);
        }

        // 同班次优先组为空，或当前比较的是保留的后续候选：完整执行原生产窗口回退规则。
        compareResult = Integer.compare(
                leftProfile.getProductionWindowGroupIndex(),
                rightProfile.getProductionWindowGroupIndex());
        if (compareResult != 0) {
            return compareResult;
        }

        /*
         * 第二层：正规 SKU 先保护普通机台资源；试制单模的单控限制已由硬过滤完成，
         * 其它 SKU 不在这里区分单控和普通机台，使其可以先比较衔接距离档。
         */
        compareResult = Integer.compare(
                this.resolveSkuResourceProtectionLevel(context, sku, left),
                this.resolveSkuResourceProtectionLevel(context, sku, right));
        if (compareResult != 0) {
            return compareResult;
        }

        /*
         * 第三层：第0组比较“释放至有效开产”的班次距离档；后续组比较门禁延迟容差档。
         * 这里仅改变顺序，不删除任何候选，后档仍可被新增主链自然重试。
         */
        compareResult = Integer.compare(
                leftProfile.getProductionProximitySortLevel(),
                rightProfile.getProductionProximitySortLevel());
        if (compareResult != 0) {
            return compareResult;
        }

        // 第四层：距离同档后完整复用现有业务软排序，不改变任何既有资源偏好细节。
        return businessComparator.compare(left, right);
    }

    /**
     * 解析“最早可开产时间与物料需开产时间同班次”的排序层级。
     *
     * <p>只有当前候选集合至少存在一台同班次机台时才启用该层：命中候选为0，未命中为1。
     * 同班次候选为空时所有机台均返回0，使后续比较器无条件保持原生产窗口和距离档语义。</p>
     *
     * @param profile 候选机台时间画像
     * @param preferRequiredProductionShift 是否启用同需开产班次优先组
     * @return 0-优先组或未启用，1-启用优先组后的其它合法候选
     */
    private int resolveRequiredProductionShiftSortLevel(
            CandidateWindowProfile profile,
            boolean preferRequiredProductionShift) {
        if (!preferRequiredProductionShift) {
            return 0;
        }
        return Objects.nonNull(profile)
                && profile.isProductionStartInRequiredShift() ? 0 : 1;
    }

    /**
     * 构建机台优先级比较器。
     * <p>硬性过滤由本策略前置完成，真实可开产时间和目标班次由新增主链完成；本比较器只保留
     * 业务确认的八层软排序，不读取生产窗口、班次距离或单控资源保护分值。</p>
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @return 比较器
     */
    private Comparator<MachineScheduleDTO> buildMachineComparator(LhScheduleContext context,
                                                                  SkuScheduleDTO sku) {
        /*
         * 同一次排序内每台候选只计算一次指标。模壳指标包含无副作用模具预分配，缓存既避免
         * 比较器重复扫描模具运行态，也确保正式排序各层读取同一时点的候选画像。
         */
        Map<String, MachinePriorityMetricSnapshot> metricSnapshotCache =
                new HashMap<String, MachinePriorityMetricSnapshot>(16);
        Map<String, Date> endingTimeCache = new HashMap<String, Date>(16);
        return (left, right) -> {
            MachinePriorityMetricSnapshot leftMetric = this.resolveMachinePriorityMetricSnapshot(
                    context, sku, left, metricSnapshotCache);
            MachinePriorityMetricSnapshot rightMetric = this.resolveMachinePriorityMetricSnapshot(
                    context, sku, right, metricSnapshotCache);
            // 正向选机与标准反向竞争共用完整软指标，后续机台决胜口径保持不变。
            int compareResult = MachinePriorityMetricSnapshot.compareSoftMatch(leftMetric, rightMetric);
            if (compareResult != 0) {
                return compareResult;
            }

            /*
             * 只有既有软排序指标全部相同时才比较收尾时间。这里复用新增选机统一参考时间，
             * 保证续作释放、已登记结果、窗口首班对齐及正规单控L/R整机均使用同一口径。
             * 收尾时间必须严格升序，不能套用带容差的历史比较方法，否则会让机台编码越过
             * 实际更早的收尾时间。空时间统一排在有时间机台之后。
             */
            Date leftEndingTime = this.resolveCachedAlignedCandidateReferenceTime(
                    context, sku, left, endingTimeCache);
            Date rightEndingTime = this.resolveCachedAlignedCandidateReferenceTime(
                    context, sku, right, endingTimeCache);
            compareResult = Comparator.nullsLast(Date::compareTo)
                    .compare(leftEndingTime, rightEndingTime);
            if (compareResult != 0) {
                return compareResult;
            }

            return Comparator.nullsLast(String::compareTo).compare(left.getMachineCode(), right.getMachineCode());
        };
    }

    /**
     * 获取本轮排序冻结的统一参考收尾时间。
     *
     * <p>缓存仅在单次 Comparator 生命周期内使用，避免排序比较过程中重复解析机台占用，
     * 同时保证同一台机台在本轮排序中始终读取同一时点的收尾时间。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机SKU
     * @param machine 候选机台
     * @param endingTimeCache 本轮机台收尾时间缓存
     * @return 与新增选机窗口首班对齐后的统一参考收尾时间
     */
    private Date resolveCachedAlignedCandidateReferenceTime(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Map<String, Date> endingTimeCache) {
        if (Objects.isNull(machine)) {
            return null;
        }
        String machineCode = machine.getMachineCode();
        if (StringUtils.isEmpty(machineCode)) {
            return this.resolveAlignedCandidateReferenceTime(context, sku, machine);
        }
        if (endingTimeCache.containsKey(machineCode)) {
            return endingTimeCache.get(machineCode);
        }
        Date endingTime = this.resolveAlignedCandidateReferenceTime(context, sku, machine);
        endingTimeCache.put(machineCode, endingTime);
        return endingTime;
    }

    /**
     * 在正式模具分配前冻结当前候选集合的软排序指标。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param orderedCandidates 本轮正式有序候选
     * @return 机台编码到软排序指标快照的稳定映射
     */
    @Override
    public Map<String, MachinePriorityMetricSnapshot> captureMachinePriorityMetricSnapshots(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<MachineScheduleDTO> orderedCandidates) {
        Map<String, MachinePriorityMetricSnapshot> metricSnapshotMap =
                new LinkedHashMap<String, MachinePriorityMetricSnapshot>(
                        Math.max(4, PriorityTraceLogHelper.sizeOf(orderedCandidates) * 2));
        if (Objects.isNull(context) || Objects.isNull(sku)
                || CollectionUtils.isEmpty(orderedCandidates)) {
            return metricSnapshotMap;
        }
        for (MachineScheduleDTO machine : orderedCandidates) {
            if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
                continue;
            }
            metricSnapshotMap.put(
                    machine.getMachineCode(),
                    this.resolveMachinePriorityMetricSnapshot(context, sku, machine));
        }
        return metricSnapshotMap;
    }

    /**
     * 从当前排序缓存读取候选指标，不存在时按统一口径计算并缓存。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param machine 候选机台
     * @param metricSnapshotCache 当前一次排序的指标缓存
     * @return 候选机台软排序指标
     */
    private MachinePriorityMetricSnapshot resolveMachinePriorityMetricSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Map<String, MachinePriorityMetricSnapshot> metricSnapshotCache) {
        String machineCode = Objects.isNull(machine) ? null : machine.getMachineCode();
        MachinePriorityMetricSnapshot metricSnapshot = StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(metricSnapshotCache)
                ? null : metricSnapshotCache.get(machineCode);
        if (Objects.nonNull(metricSnapshot)) {
            return metricSnapshot;
        }
        metricSnapshot = this.resolveMachinePriorityMetricSnapshot(context, sku, machine);
        if (StringUtils.isNotEmpty(machineCode) && Objects.nonNull(metricSnapshotCache)) {
            metricSnapshotCache.put(machineCode, metricSnapshot);
        }
        return metricSnapshot;
    }

    /**
     * 按正式选机统一口径计算单台候选的全部可变软排序指标。
     *
     * <p>模壳比较不再使用 SKU 全部关联模具的模壳并集，而是先无副作用预分配当前候选
     * 实际会使用的具体目标模具，再与机台切换前实际生产模具比较。这样同一 SKU 关联的
     * 其它模具即使恰好与机台同模壳，也不能把当前候选误判为同模壳。</p>
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param machine 候选机台
     * @return 候选机台软排序指标
     */
    private MachinePriorityMetricSnapshot resolveMachinePriorityMetricSnapshot(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine) {
        Set<String> targetMouldCodeSet = this.resolveCandidateTargetMouldCodeSet(
                context, sku, machine);
        Set<String> previousMouldCodes = context == null || machine == null || StringUtils.isEmpty(machine.getMachineCode())
                ? Collections.emptySet() : MouldSelectionPolicy.actualMoulds(context, machine.getMachineCode());
        return this.evaluateMouldMatch(context, sku, machine, targetMouldCodeSet, previousMouldCodes);
    }

    /**
     * 按同一前料和具体模具计算候选的完整适配指标，供新增和置换共用。
     *
     * @param context 本轮资源
     * @param sku 候选物料
     * @param machine 记录切换前物料和规格的机台
     * @param targetMouldCodeSet 候选目标模具
     * @param machineBoundMouldCodeSet 切换前实际生产的模具
     * @return 冻结的完整适配指标
     */
    @Override
    public MachinePriorityMetricSnapshot evaluateMouldMatch(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine, Set<String> targetMouldCodeSet, Set<String> machineBoundMouldCodeSet) {
        Set<String> targetMouldShellStandardSet =
                this.resolveMouldShellStandardSet(context, targetMouldCodeSet);
        Set<String> machineBoundMouldShellStandardSet =
                this.resolveMouldShellStandardSet(context, machineBoundMouldCodeSet);
        Set<String> matchedMouldShellStandardSet =
                new TreeSet<String>(targetMouldShellStandardSet);
        matchedMouldShellStandardSet.retainAll(machineBoundMouldShellStandardSet);
        String mouldShellMatchedValue = CollectionUtils.isEmpty(matchedMouldShellStandardSet)
                ? null : StringUtils.join(matchedMouldShellStandardSet, ",");
        String embryoMatchedValue = resolveEmbryoMatchedValue(context, sku, machine);
        String specMatchedValue = resolveSpecMatchedValue(sku, machine);
        String proSizeMatchedValue = resolveProSizeMatchedValue(sku, machine);
        boolean singleControlMachine = Objects.nonNull(machine)
                && isSingleControlMachine(context, machine.getMachineCode());
        return new MachinePriorityMetricSnapshot(
                resolveSingleControlScore(context, sku, machine),
                singleControlMachine,
                StringUtils.isNotEmpty(embryoMatchedValue) ? 0 : 1,
                embryoMatchedValue,
                StringUtils.isNotEmpty(mouldShellMatchedValue) ? 0 : 1,
                mouldShellMatchedValue,
                StringUtils.join(targetMouldCodeSet, ","),
                StringUtils.join(targetMouldShellStandardSet, ","),
                StringUtils.join(new TreeSet<String>(machineBoundMouldCodeSet), ","),
                StringUtils.join(machineBoundMouldShellStandardSet, ","),
                StringUtils.isNotEmpty(specMatchedValue) ? 0 : 1,
                specMatchedValue,
                resolveCapsuleAffinityScore(context, sku, machine),
                StringUtils.isNotEmpty(proSizeMatchedValue) ? 0 : 1,
                proSizeMatchedValue,
                resolveInchDistance(sku, machine),
                LhMachineHardMatchUtil.isMouldSetHardCompatible(context, sku, machine));
    }

    /**
     * 无副作用解析当前候选实际会分配到的具体目标模具。
     *
     * @param context 排程上下文
     * @param sku 当前待选机 SKU
     * @param machine 候选机台
     * @return 按正式分配顺序保存的具体目标模具号
     */
    private Set<String> resolveCandidateTargetMouldCodeSet(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine) {
        Set<String> targetMouldCodeSet = new LinkedHashSet<String>(2);
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)
                || StringUtils.isEmpty(sku.getMaterialCode())
                || StringUtils.isEmpty(machine.getMachineCode())) {
            return targetMouldCodeSet;
        }
        MouldResourceContext mouldResourceContext = resolveMouldResourceContext(context);
        if (!mouldResourceContext.hasMouldResourceDefinition(sku.getMaterialCode())) {
            return targetMouldCodeSet;
        }
        MouldResourceAllocationResult previewResult = mouldResourceContext.previewPreferredAllocation(
                sku, machine, this.resolveMouldReferenceTime(context, sku, machine));
        if (previewResult.isAllowed()
                && !CollectionUtils.isEmpty(previewResult.getAllocatedMouldCodeList())) {
            targetMouldCodeSet.addAll(previewResult.getAllocatedMouldCodeList());
        }
        return targetMouldCodeSet;
    }

    /**
     * 按指定模具号解析模具台账中的模壳型号。
     *
     * @param context 排程上下文
     * @param mouldCodeSet 模具号集合
     * @return 去重并稳定排序后的模壳型号集合
     */
    private Set<String> resolveMouldShellStandardSet(
            LhScheduleContext context,
            Set<String> mouldCodeSet) {
        Set<String> shellStandardSet = new TreeSet<String>();
        if (Objects.isNull(context) || CollectionUtils.isEmpty(mouldCodeSet)
                || CollectionUtils.isEmpty(context.getModelInfoMap())) {
            return shellStandardSet;
        }
        for (String mouldCode : mouldCodeSet) {
            if (StringUtils.isEmpty(mouldCode)) {
                continue;
            }
            MdmModelInfo modelInfo = context.getModelInfoMap().get(mouldCode.trim());
            String shellStandard = normalizeToken(
                    Objects.isNull(modelInfo) ? null : modelInfo.getShellStandard());
            if (StringUtils.isNotEmpty(shellStandard)) {
                shellStandardSet.add(shellStandard);
            }
        }
        return shellStandardSet;
    }

    /**
     * 按最早合法生产窗口对候选机台分组，并移除排程窗口内完全无法开产的候选。
     *
     * <p>该方法不再按 endingWindowReferenceTime 的单一班次删除候选。每台机台先计算：
     * 有效收尾/释放时间 → 合法换模开始 → 实际切换耗时后的理论开产时间；再与统一生产门禁
     * 比较得到生产窗口组，同时统计理论开产与物料需开产时间同班次的候选数。第0组表示可在
     * 门禁前完成准备，后续组按门禁后的班次顺序排列。</p>
     *
     * <p>只有最早可开产时间已经落到八班窗口之外的机台才会在此删除。其余后续组全部保留，
     * 首组因模具、首检、停机或实时占用失败时，新增主链可自然尝试下一组，不需要新增恢复分支。
     * 单次只维护候选列表和画像缓存，不构造“班次 × 机台 × SKU”的全量矩阵。</p>
     *
     * @param context 排程上下文
     * @param candidates 硬过滤后的候选机台
     * @param sku 待排 SKU
     * @param profileCache 候选机台窗口画像缓存
     * @param productionGateTime 当前 SKU 正式生产门禁
     * @return 生产窗口分组上下文
     */
    private ProductionWindowContext groupByProductionWindow(
            LhScheduleContext context,
            List<MachineScheduleDTO> candidates,
            SkuScheduleDTO sku,
            Map<String, CandidateWindowProfile> profileCache,
            Date productionGateTime) {
        int originalCount = PriorityTraceLogHelper.sizeOf(candidates);
        if (CollectionUtils.isEmpty(candidates)) {
            return ProductionWindowContext.empty(originalCount, productionGateTime);
        }
        List<MachineScheduleDTO> inWindowCandidates =
                new ArrayList<MachineScheduleDTO>(candidates.size());
        int primaryGroupCount = 0;
        int requiredProductionShiftCandidateCount = 0;
        for (MachineScheduleDTO candidate : candidates) {
            CandidateWindowProfile profile = this.resolveCandidateWindowProfile(
                    context, sku, candidate, profileCache, productionGateTime);
            if (profile.getProductionWindowGroupIndex()
                    > LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
                continue;
            }
            inWindowCandidates.add(candidate);
            if (profile.getProductionWindowGroupIndex() == 0) {
                primaryGroupCount++;
            }
            if (profile.isProductionStartInRequiredShift()) {
                requiredProductionShiftCandidateCount++;
            }
        }
        candidates.clear();
        candidates.addAll(inWindowCandidates);
        int windowFilteredCount = Math.max(0, originalCount - inWindowCandidates.size());
        if (windowFilteredCount > 0 && CollectionUtils.isEmpty(inWindowCandidates)) {
            // 所有候选都已越过本次八班排程窗口时必须保留明确日志，避免后续仅看到“候选为空”却无法区分硬过滤与越窗过滤。
            log.warn("生产窗口分组后无窗口内候选, materialCode: {}, 生产门禁: {}, 分组前候选: {}, 窗口外过滤: {}",
                    Objects.isNull(sku) ? null : sku.getMaterialCode(),
                    PriorityTraceLogHelper.formatDateTime(productionGateTime),
                    originalCount, windowFilteredCount);
        } else if (windowFilteredCount > 0 && PriorityTraceLogHelper.isEnabled(context)) {
            // 部分越窗属于正常收敛，仅在优先级追踪开启时记录，避免全量排程产生高频无效日志。
            log.info("生产窗口分组过滤窗口外候选, materialCode: {}, 生产门禁: {}, 分组前候选: {}, 窗口外过滤: {}",
                    Objects.isNull(sku) ? null : sku.getMaterialCode(),
                    PriorityTraceLogHelper.formatDateTime(productionGateTime),
                    originalCount, windowFilteredCount);
        }
        LhShiftConfigVO gateShift = this.resolveShiftByTime(context, productionGateTime);
        return new ProductionWindowContext(
                productionGateTime,
                Objects.isNull(gateShift) ? null : gateShift.getShiftStartDateTime(),
                Objects.isNull(gateShift) ? null : gateShift.getShiftEndDateTime(),
                Objects.isNull(gateShift) || Objects.isNull(gateShift.getShiftIndex())
                        ? LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1 : gateShift.getShiftIndex(),
                originalCount,
                windowFilteredCount,
                primaryGroupCount,
                requiredProductionShiftCandidateCount,
                profileCache);
    }

    /**
     * 根据时间定位其所在班次，返回该班次配置。
     * <p>班次命中区间为半开区间 [班次开始, 班次结束)，与 resolveShiftIndex 判定保持一致。</p>
     *
     * @param context 排程上下文
     * @param baseTime 待定位时间
     * @return 班次配置；未命中任何班次时返回 null
     */
    private LhShiftConfigVO resolveShiftByTime(LhScheduleContext context, Date baseTime) {
        if (Objects.isNull(context) || Objects.isNull(baseTime)
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return null;
        }
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())
                    || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            // 半开区间 [start, end)，与 resolveShiftIndex 判定保持一致
            if (!baseTime.before(shift.getShiftStartDateTime())
                    && baseTime.before(shift.getShiftEndDateTime())) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 比较非特殊SKU普通机台优先级。
     *
     * @param matchResult 特殊物料命中结果
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareNormalMachinePriority(SpecialMaterialMatchResult matchResult,
                                             MachineScheduleDTO left,
                                             MachineScheduleDTO right) {
        if (Objects.nonNull(matchResult) && matchResult.isSpecial()) {
            return 0;
        }
        return Integer.compare(LhMachineHardMatchUtil.resolveNormalMachinePriority(left),
                LhMachineHardMatchUtil.resolveNormalMachinePriority(right));
    }

    /**
     * 比较特殊支持能力数量，能力越少越优先。
     *
     * @param matchResult 特殊物料命中结果
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareSpecialSupportCapabilityCount(SpecialMaterialMatchResult matchResult,
                                                     MachineScheduleDTO left,
                                                     MachineScheduleDTO right) {
        if (Objects.nonNull(matchResult) && matchResult.isSpecial()) {
            return 0;
        }
        return Integer.compare(resolveSpecialSupportCapabilityCount(left),
                resolveSpecialSupportCapabilityCount(right));
    }

    /**
     * 比较限制作业定点机台优先级。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareLimitSpecifyPriority(LhScheduleContext context, SkuScheduleDTO sku,
                                            MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveLimitSpecifyScore(context, sku, left),
                resolveLimitSpecifyScore(context, sku, right));
    }

    /**
     * 解析限制作业定点机台得分。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 0-定点机台，1-普通机台
     */
    private int resolveLimitSpecifyScore(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        if (sku == null || machine == null) {
            return 1;
        }
        return LhSpecifyMachineUtil.isLimitSpecifyMachine(context, machine.getMachineCode(), sku.getMaterialCode())
                ? 0 : 1;
    }

    /**
     * 比较单控拆分机台优先级。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareSingleControlPriority(LhScheduleContext context, SkuScheduleDTO sku,
                                             MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveSingleControlScore(context, sku, left),
                resolveSingleControlScore(context, sku, right));
    }

    /**
     * 解析 SKU 资源保护档。
     *
     * <p>正规 SKU 的普通机台属于第0资源档，单控整机属于第1资源档，确保距离档只在
     * 相同资源类型内部优化，不会让较近的单控机台越过任意合法普通机台。试制单模已在
     * 候选硬过滤阶段限定为单控单边；试制双模、量试及小批量需要在普通和单控候选之间
     * 先比较衔接距离，因此统一返回第0资源档，距离同档后再由现有单控软偏好决策。</p>
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @param machine 候选机台
     * @return 资源保护档，数值越小越优先
     */
    private int resolveSkuResourceProtectionLevel(LhScheduleContext context,
                                                  SkuScheduleDTO sku,
                                                  MachineScheduleDTO machine) {
        if (!this.isFormalSku(sku)) {
            return FORMAL_NORMAL_MACHINE_RESOURCE_LEVEL;
        }
        return this.isSingleControlMachine(
                context, Objects.isNull(machine) ? null : machine.getMachineCode())
                ? FORMAL_SINGLE_CONTROL_RESOURCE_LEVEL
                : FORMAL_NORMAL_MACHINE_RESOURCE_LEVEL;
    }

    /**
     * 解析单控拆分机台得分。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 当前SKU对单控/普通机台的偏好分，分值越小越优先
     */
    private int resolveSingleControlScore(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        if (Objects.isNull(machine)
                || !isSingleControlMachine(context, machine.getMachineCode())) {
            return SINGLE_CONTROL_NORMAL_MACHINE_SCORE;
        }
        if (isTrialConstructionStage(sku)) {
            return SINGLE_CONTROL_TRIAL_SCORE;
        }
        if (isMassTrialSku(sku)) {
            return SINGLE_CONTROL_MASS_TRIAL_SCORE;
        }
        if (isSmallBatchSku(sku)) {
            return SINGLE_CONTROL_SMALL_BATCH_SCORE;
        }
        return SINGLE_CONTROL_FORMAL_SCORE;
    }

    /**
     * 比较收尾时间优先级。
     *
     * @param context 排程上下文
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareEndingTime(LhScheduleContext context,
                                  CandidateWindowProfile leftProfile,
                                  CandidateWindowProfile rightProfile) {
        Date leftEndTime = leftProfile == null ? null : leftProfile.getReferenceTime();
        Date rightEndTime = rightProfile == null ? null : rightProfile.getReferenceTime();
        return compareEndingTimeValue(context, leftEndTime, rightEndTime);
    }

    /**
     * 比较两个收尾时间：升序，null 排最后，带容差。
     *
     * @param context 排程上下文
     * @param leftEndTime 左收尾时间
     * @param rightEndTime 右收尾时间
     * @return 比较结果
     */
    private int compareEndingTimeValue(LhScheduleContext context, Date leftEndTime, Date rightEndTime) {
        if (leftEndTime == null && rightEndTime == null) {
            return 0;
        }
        if (leftEndTime == null) {
            return 1;
        }
        if (rightEndTime == null) {
            return -1;
        }

        int toleranceMinutes = LhScheduleTimeUtil.getEndingToleranceMinutes(context);
        if (LhScheduleTimeUtil.withinTolerance(leftEndTime, rightEndTime, toleranceMinutes)) {
            return 0;
        }
        return leftEndTime.compareTo(rightEndTime);
    }

    /**
     * 比较同胎胚优先级。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareEmbryoExactMatch(LhScheduleContext context, SkuScheduleDTO sku,
                                        MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveEmbryoMatchScore(context, sku, left),
                resolveEmbryoMatchScore(context, sku, right));
    }

    /**
     * 比较规格完全一致优先级。
     *
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareSpecExactMatch(SkuScheduleDTO sku, MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveSpecMatchScore(sku, left), resolveSpecMatchScore(sku, right));
    }

    /**
     * 比较模壳匹配优先级。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareMouldShellMatch(LhScheduleContext context, SkuScheduleDTO sku,
                                       MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveMouldShellMatchScore(context, sku, left),
                resolveMouldShellMatchScore(context, sku, right));
    }

    /**
     * 比较英寸完全一致优先级。
     *
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareProSizeExactMatch(SkuScheduleDTO sku, MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveProSizeMatchScore(sku, left), resolveProSizeMatchScore(sku, right));
    }

    /**
     * 比较英寸接近度优先级。
     *
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareInchDistance(SkuScheduleDTO sku, MachineScheduleDTO left, MachineScheduleDTO right) {
        return Double.compare(resolveInchDistance(sku, left), resolveInchDistance(sku, right));
    }

    /**
     * 比较胶囊共用性优先级。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareCapsuleAffinity(LhScheduleContext context, SkuScheduleDTO sku,
                                       MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveCapsuleAffinityScore(context, sku, left),
                resolveCapsuleAffinityScore(context, sku, right));
    }

    /**
     * 比较胎胚共用数量优先级。
     *
     * @param context 排程上下文
     * @param left 左机台
     * @param right 右机台
     * @return 比较结果
     */
    private int compareEmbryoShareCount(LhScheduleContext context, MachineScheduleDTO left, MachineScheduleDTO right) {
        return Integer.compare(resolveEmbryoShareCount(context, right), resolveEmbryoShareCount(context, left));
    }

    /**
     * 优先选择非续作释放机台；释放机台仍保留候选，只在新增选机排序中靠后。
     */
    private int compareReleasedContinuousMachinePriority(CandidateWindowProfile leftProfile,
                                                         CandidateWindowProfile rightProfile) {
        return Integer.compare(leftProfile.getReleasedContinuousMachineScore(),
                rightProfile.getReleasedContinuousMachineScore());
    }

    /**
     * 优先选择未被其他SKU占用的机台。
     */
    private int compareOtherSkuOccupancy(CandidateWindowProfile leftProfile, CandidateWindowProfile rightProfile) {
        return Integer.compare(leftProfile.getOtherSkuOccupiedScore(), rightProfile.getOtherSkuOccupiedScore());
    }

    /**
     * 优先选择更早进入可开产班次的机台。
     */
    private int compareEarliestProductionShift(CandidateWindowProfile leftProfile, CandidateWindowProfile rightProfile) {
        return Integer.compare(leftProfile.getFirstProductionShiftIndex(), rightProfile.getFirstProductionShiftIndex());
    }

    /**
     * 优先选择连续可生产班次数更多的机台。
     */
    private int compareContinuousSchedulableShifts(CandidateWindowProfile leftProfile,
                                                   CandidateWindowProfile rightProfile) {
        return Integer.compare(rightProfile.getContinuousSchedulableShiftCount(),
                leftProfile.getContinuousSchedulableShiftCount());
    }

    /**
     * 优先选择窗口内总可生产班次数更多的机台。
     */
    private int compareTotalSchedulableShifts(CandidateWindowProfile leftProfile,
                                              CandidateWindowProfile rightProfile) {
        return Integer.compare(rightProfile.getTotalSchedulableShiftCount(),
                leftProfile.getTotalSchedulableShiftCount());
    }

    /**
     * 优先选择不是尾部零散产能的机台。
     */
    private int compareTailFragmentPriority(CandidateWindowProfile leftProfile,
                                            CandidateWindowProfile rightProfile) {
        return Integer.compare(leftProfile.getTailFragmentScore(), rightProfile.getTailFragmentScore());
    }

    /**
     * 解析规格完全一致得分。
     *
     * @param sku 待排SKU
     * @param machine 机台
     * @return 0-一致，1-不一致
     */
    private int resolveSpecMatchScore(SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return StringUtils.isNotEmpty(resolveSpecMatchedValue(sku, machine)) ? 0 : 1;
    }

    /**
     * 解析规格完全一致时实际参与比较的规格值。
     *
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 实际命中的规格，未命中返回null
     */
    private String resolveSpecMatchedValue(SkuScheduleDTO sku, MachineScheduleDTO machine) {
        if (Objects.isNull(sku) || Objects.isNull(machine)) {
            return null;
        }
        String skuSpec = normalizeToken(sku.getSpecCode());
        String machineSpec = normalizeToken(machine.getPreviousSpecCode());
        return StringUtils.isNotEmpty(skuSpec) && StringUtils.equals(skuSpec, machineSpec)
                ? skuSpec : null;
    }

    /**
     * 解析同胎胚得分。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 0-同胎胚，1-不同胎胚
     */
    private int resolveEmbryoMatchScore(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return StringUtils.isNotEmpty(resolveEmbryoMatchedValue(context, sku, machine)) ? 0 : 1;
    }

    /**
     * 解析同胎胚实际命中值。
     * <p>K21/K22普通新增按初始化原胎胚编码生成软优先级；其它场景优先按运行态前料
     * 胎胚编码匹配，编码未命中时沿用胎胚描述口径，并在日志中明确标识描述来源。</p>
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 胎胚编码或“胎胚描述：实际值”，未命中返回null
     */
    private String resolveEmbryoMatchedValue(LhScheduleContext context,
                                             SkuScheduleDTO sku,
                                             MachineScheduleDTO machine) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)) {
            return null;
        }
        if (K21K22EmbryoMatchPolicy.isEnabled(context)
                && K21K22EmbryoMatchPolicy.isTargetMachine(machine.getMachineCode())) {
            K21K22EmbryoMatchPolicy policy = context.resolveK21K22EmbryoMatchPolicy();
            String originalEmbryo = policy.getOriginalEmbryo(machine.getMachineCode());
            String pairMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(machine.getMachineCode());
            String pairOriginalEmbryo = this.isSingleControlMachine(context, machine.getMachineCode())
                    && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                    ? policy.getOriginalEmbryo(pairMachineCode) : null;
            if (originalEmbryo != null || pairOriginalEmbryo != null) {
                // 整机只有全部已知原胎胚侧均命中才取得同胎胚优先，未命中继续比较其它软指标。
                boolean matched = (originalEmbryo == null
                        || policy.matchesOriginalEmbryo(machine.getMachineCode(), sku))
                        && (pairOriginalEmbryo == null || policy.matchesOriginalEmbryo(pairMachineCode, sku));
                return matched ? StringUtils.trimToNull(sku.getEmbryoCode()) : null;
            }
        }
        if (StringUtils.isEmpty(machine.getPreviousMaterialCode())) {
            return null;
        }
        MdmMaterialInfo machineMaterialInfo = context.getMaterialInfoMap().get(machine.getPreviousMaterialCode());
        String skuEmbryoCode = normalizeToken(sku.getEmbryoCode());
        String machineEmbryoCode = normalizeToken(Objects.isNull(machineMaterialInfo)
                ? null : machineMaterialInfo.getEmbryoCode());
        if (StringUtils.isNotEmpty(skuEmbryoCode) && StringUtils.equals(skuEmbryoCode, machineEmbryoCode)) {
            return skuEmbryoCode;
        }
        String skuEmbryoDesc = normalizeToken(sku.getMainMaterialDesc());
        String machineEmbryoDesc = normalizeToken(Objects.isNull(machineMaterialInfo)
                ? null : machineMaterialInfo.getEmbryoDesc());
        return StringUtils.isNotEmpty(skuEmbryoDesc) && StringUtils.equals(skuEmbryoDesc, machineEmbryoDesc)
                ? "胎胚描述：" + skuEmbryoDesc : null;
    }

    /**
     * 解析模壳匹配得分。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 0-目标SKU与候选机台当前绑定模具存在相同模壳，1-不同模壳或缺少实际绑定数据
     */
    private int resolveMouldShellMatchScore(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return StringUtils.isNotEmpty(resolveMouldShellMatchedValue(context, sku, machine)) ? 0 : 1;
    }

    /**
     * 解析当前候选具体目标模具与机台当前在机模具的实际同模壳命中值。
     * <p>目标侧先复用正式模具分配器无副作用预分配，得到当前候选实际会使用的具体模具，
     * 再按“具体目标模具 -> 模具台账 -> 模壳型号”解析；候选机台侧严格按
     * “切换前实际生产模具号 -> 模具台账 -> 模壳型号”解析。SKU 其它关联模具和机台模套
     * 均不得作为同模壳依据。</p>
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 双方实际命中的模壳型号集合，未命中或缺少绑定模具返回null
     */
    private String resolveMouldShellMatchedValue(LhScheduleContext context,
                                                 SkuScheduleDTO sku,
                                                 MachineScheduleDTO machine) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)
                || StringUtils.isEmpty(machine.getMachineCode())) {
            return null;
        }
        Set<String> targetMouldCodeSet = this.resolveCandidateTargetMouldCodeSet(
                context, sku, machine);
        Set<String> targetMouldShellStandardSet =
                this.resolveMouldShellStandardSet(context, targetMouldCodeSet);
        Set<String> machineBoundMouldCodeSet = MouldSelectionPolicy.actualMoulds(context, machine.getMachineCode());
        Set<String> machineBoundMouldShellStandardSet =
                this.resolveMouldShellStandardSet(context, machineBoundMouldCodeSet);
        if (CollectionUtils.isEmpty(targetMouldShellStandardSet)
                || CollectionUtils.isEmpty(machineBoundMouldShellStandardSet)) {
            return null;
        }
        Set<String> matchedShellStandardSet = new TreeSet<String>(targetMouldShellStandardSet);
        matchedShellStandardSet.retainAll(machineBoundMouldShellStandardSet);
        return CollectionUtils.isEmpty(matchedShellStandardSet)
                ? null : StringUtils.join(matchedShellStandardSet, ",");
    }

    /**
     * 解析目标SKU关联模具在模具台账中的模壳型号集合。
     *
     * @param context 排程上下文
     * @param sku 目标SKU
     * @return 去重并稳定排序后的模壳型号集合
     */
    private Set<String> resolveSkuMouldShellStandardSet(LhScheduleContext context, SkuScheduleDTO sku) {
        Set<String> shellStandardSet = new TreeSet<String>();
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getMaterialCode())
                || CollectionUtils.isEmpty(context.getSkuMouldRelMap())
                || CollectionUtils.isEmpty(context.getModelInfoMap())) {
            return shellStandardSet;
        }
        List<MdmSkuMouldRel> mouldRelList = context.getSkuMouldRelMap().get(sku.getMaterialCode());
        if (CollectionUtils.isEmpty(mouldRelList)) {
            return shellStandardSet;
        }
        for (MdmSkuMouldRel mouldRel : mouldRelList) {
            if (Objects.isNull(mouldRel) || StringUtils.isEmpty(mouldRel.getMouldCode())) {
                continue;
            }
            MdmModelInfo modelInfo = context.getModelInfoMap().get(mouldRel.getMouldCode().trim());
            String shellStandard = normalizeToken(Objects.isNull(modelInfo) ? null : modelInfo.getShellStandard());
            if (StringUtils.isNotEmpty(shellStandard)) {
                shellStandardSet.add(shellStandard);
            }
        }
        return shellStandardSet;
    }

    /**
     * 解析英寸完全一致得分。
     *
     * @param sku 待排SKU
     * @param machine 机台
     * @return 0-一致，1-不一致
     */
    private int resolveProSizeMatchScore(SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return StringUtils.isNotEmpty(resolveProSizeMatchedValue(sku, machine)) ? 0 : 1;
    }

    /**
     * 解析英寸完全一致时实际参与比较的英寸值。
     *
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 归一化后的英寸值，未命中返回null
     */
    private String resolveProSizeMatchedValue(SkuScheduleDTO sku, MachineScheduleDTO machine) {
        if (Objects.isNull(sku) || Objects.isNull(machine)) {
            return null;
        }
        BigDecimal skuInch = parseInch(sku.getProSize());
        BigDecimal machineInch = parseInch(machine.getPreviousProSize());
        if (!isSameInch(skuInch, machineInch) || Objects.isNull(skuInch)) {
            return null;
        }
        return skuInch.stripTrailingZeros().toPlainString();
    }

    /**
     * 解析英寸接近度。
     *
     * @param sku 待排SKU
     * @param machine 机台
     * @return 差值，越小越优先
     */
    private double resolveInchDistance(SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return calcInchDistance(parseInch(sku.getProSize()), parseInch(machine.getPreviousProSize()));
    }

    /**
     * 解析胶囊共用性得分。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 机台
     * @return 0-共用性好，1-无优势
     */
    private int resolveCapsuleAffinityScore(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        return hasCapsuleAffinity(context, sku, machine) ? 0 : 1;
    }

    /**
     * 判断机台与SKU是否存在胶囊共用性。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return true-共用性好，false-无优势
     */
    private boolean hasCapsuleAffinity(LhScheduleContext context, SkuScheduleDTO sku, MachineScheduleDTO machine) {
        String skuSpec = normalizeToken(sku.getSpecCode());
        String machineSpec = normalizeToken(machine.getPreviousSpecCode());
        if (StringUtils.isNotEmpty(skuSpec) && StringUtils.isNotEmpty(machineSpec)
                && isSameCapsuleGroup(context.getCapsuleSpecPeerMap(), skuSpec, machineSpec)) {
            return true;
        }

        String skuProSize = normalizeToken(sku.getProSize());
        String machineProSize = normalizeToken(machine.getPreviousProSize());
        return StringUtils.isNotEmpty(skuProSize)
                && StringUtils.isNotEmpty(machineProSize)
                && isSameCapsuleGroup(context.getCapsuleProSizePeerMap(), skuProSize, machineProSize);
    }

    /**
     * 判断两个值是否属于同一胶囊分组。
     *
     * @param capsuleGroupMap 胶囊分组Map
     * @param leftValue 左值
     * @param rightValue 右值
     * @return true-同组，false-不同组
     */
    private boolean isSameCapsuleGroup(Map<String, String> capsuleGroupMap, String leftValue, String rightValue) {
        if (CollectionUtils.isEmpty(capsuleGroupMap)) {
            return false;
        }
        String leftGroup = capsuleGroupMap.get(leftValue);
        String rightGroup = capsuleGroupMap.get(rightValue);
        return StringUtils.isNotEmpty(leftGroup) && StringUtils.equals(leftGroup, rightGroup);
    }

    /**
     * 解析胎胚共用数量。
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 共用数量
     */
    private int resolveEmbryoShareCount(LhScheduleContext context, MachineScheduleDTO machine) {
        if (StringUtils.isEmpty(machine.getPreviousMaterialCode())) {
            return 0;
        }
        MdmMaterialInfo materialInfo = context.getMaterialInfoMap().get(machine.getPreviousMaterialCode());
        if (materialInfo == null || StringUtils.isEmpty(materialInfo.getEmbryoDesc())) {
            return 0;
        }
        String embryoDesc = normalizeToken(materialInfo.getEmbryoDesc());
        if (StringUtils.isEmpty(embryoDesc)) {
            return 0;
        }
        return context.getEmbryoDescMaterialCountMap().getOrDefault(embryoDesc, 0);
    }

    /**
     * 解析候选机台的真实生产窗口画像，用于多机台扩机排序与日志。
     */
    private CandidateWindowProfile resolveCandidateWindowProfile(LhScheduleContext context,
                                                                 SkuScheduleDTO sku,
                                                                 MachineScheduleDTO machine,
                                                                 Map<String, CandidateWindowProfile> profileCache) {
        Date productionGateTime = NewSpecEmbryoAvailableTimeResolver
                .resolveProductionNotBeforeTime(
                        context, sku, context.getScheduleWindowShifts());
        return this.resolveCandidateWindowProfile(
                context, sku, machine, profileCache, productionGateTime);
    }

    /**
     * 解析候选机台生产窗口画像，并复用调用方已计算的统一生产门禁。
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @param machine 候选机台
     * @param profileCache 当前一次选机的短生命周期画像缓存
     * @param productionGateTime 当前 SKU 正式生产门禁
     * @return 候选机台时间画像
     */
    private CandidateWindowProfile resolveCandidateWindowProfile(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            Map<String, CandidateWindowProfile> profileCache,
            Date productionGateTime) {
        if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
            return CandidateWindowProfile.empty();
        }
        CandidateWindowProfile cachedProfile = profileCache.get(machine.getMachineCode());
        if (Objects.nonNull(cachedProfile)) {
            return cachedProfile;
        }
        CandidateWindowProfile profile = new CandidateWindowProfile();
        Date referenceTime = this.resolveAlignedCandidateReferenceTime(context, sku, machine);
        profile.setReferenceTime(referenceTime);
        /*
         * 生产窗口分组必须与正式排产使用同一精度就绪口径。尚未使用的前置插排窗口保留原始
         * 参考时间，继续进入06:00前完整测算；其余精度机台按保养及预热完成时间参与准备时间轴。
         */
        Date endingWindowReferenceTime = this.resolvePrecisionAwareEndingWindowReferenceTime(
                context, machine, referenceTime);
        profile.setEndingWindowReferenceTime(endingWindowReferenceTime);
        boolean hitNoMouldChange = endingWindowReferenceTime != null
                && LhScheduleTimeUtil.isNoMouldChangeTime(context, endingWindowReferenceTime);
        profile.setHitNoMouldChange(hitNoMouldChange);
        Date switchStartTime = this.resolveCandidateSwitchStartTime(
                context, sku, endingWindowReferenceTime);
        profile.setSwitchStartTime(switchStartTime);
        profile.setFirstSwitchShiftIndex(this.resolveShiftIndex(context, switchStartTime));
        int switchDurationHours = this.resolveCandidateSwitchDurationHours(
                context, sku, machine);
        profile.setSwitchDurationHours(switchDurationHours);
        Date theoreticalProductionStartTime = this.resolveCandidateProductionStartTime(
                switchStartTime, switchDurationHours);
        profile.setProductionStartTime(theoreticalProductionStartTime);
        profile.setProductionGateTime(productionGateTime);
        profile.setProductionStartInRequiredShift(
                this.isProductionStartInRequiredShift(
                        context, theoreticalProductionStartTime,
                        productionGateTime));
        Date effectiveProductionStartTime = NewSpecEmbryoAvailableTimeResolver
                .resolveActualProductionStartTime(
                        theoreticalProductionStartTime, productionGateTime);
        profile.setEffectiveProductionStartTime(effectiveProductionStartTime);
        profile.setProductionWindowGroupIndex(this.resolveProductionWindowGroupIndex(
                context, theoreticalProductionStartTime,
                effectiveProductionStartTime, productionGateTime));
        /*
         * 时间画像完成后一次性计算班次距离档和后续窗口延迟档。比较器只读取两个 int，
         * 避免排序 O(n log n) 过程中反复扫描班次或创建 Duration 等临时对象。
         */
        this.fillProductionDistanceMetrics(context, profile);
        profile.setReleasedContinuousMachineScore(this.resolveReleasedContinuousMachineScore(
                context, sku, machine, referenceTime));
        profile.setOtherSkuOccupiedScore(this.resolveOtherSkuOccupiedScore(context, sku, machine));
        this.fillSchedulableShiftMetrics(context, sku, profile);
        // 当天空闲只保留为真实状态诊断，不参与中心比较器，也不受任何排序参数控制。
        profile.setTodayIdleScore(this.resolveTodayIdleScore(context, machine, profile));
        profileCache.put(machine.getMachineCode(), profile);
        return profile;
    }

    /**
     * 解析精度计划约束下用于候选分层的有效参考时间。
     * <p>本方法只修正选机窗口画像，不提前扣减计划量、模具、首检或胎胚资源。正式排产仍由新增
     * 主链完成全时间轴测算和最终校验；这里仅保证已被精度顺延的机台不会错误过滤其他候选。</p>
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @param referenceTime 机台原始参考收尾时间
     * @return 精度时间轴调整后的候选分层参考时间
     */
    private Date resolvePrecisionAwareEndingWindowReferenceTime(LhScheduleContext context,
                                                                MachineScheduleDTO machine,
                                                                Date referenceTime) {
        if (Objects.isNull(referenceTime) || Objects.isNull(machine)
                || !machine.isHasMaintenancePlan()) {
            return referenceTime;
        }
        // 精度前插排机会尚未使用时不能提前推迟候选，否则符合阈值的小余量SKU永远无法进入完整测算。
        if (maintenanceScheduleService.hasOpenPrecisionPreInsertWindow(machine)) {
            return referenceTime;
        }
        return maintenanceScheduleService.resolveMaintenanceResumeProductionTime(
                context, machine, referenceTime);
    }

    /**
     * 解析续作释放机台降级得分。
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 0-普通候选，1-续作释放候选
     */
    private int resolveReleasedContinuousMachineScore(LhScheduleContext context,
                                                      SkuScheduleDTO sku,
                                                      MachineScheduleDTO machine,
                                                      Date referenceTime) {
        if (context == null || machine == null || StringUtils.isEmpty(machine.getMachineCode())
                || CollectionUtils.isEmpty(context.getReleasedContinuousMachineCodeSet())) {
            return 0;
        }
        if (!context.getReleasedContinuousMachineCodeSet().contains(machine.getMachineCode())) {
            return 0;
        }
        // T日释放机台优先承接该业务日有正日计划且单段模数明确的SKU，避免其它SKU提前抢占释放窗口。
        return hasPositivePlanOnReferenceDate(sku, referenceTime)
                && StringUtils.isNotEmpty(resolveSingleMouldChangeSegment(sku.getMouldChangeInfo())) ? 0 : 1;
    }

    /**
     * 判断SKU在候选释放机台参考业务日是否存在正日计划。
     *
     * @param sku 待排SKU
     * @param referenceTime 候选机台参考时间
     * @return true-参考日有正日计划
     */
    private boolean hasPositivePlanOnReferenceDate(SkuScheduleDTO sku, Date referenceTime) {
        if (sku == null || referenceTime == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return false;
        }
        LocalDate productionDate = referenceTime.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        SkuDailyPlanQuotaDTO quota = sku.getDailyPlanQuotaMap().get(productionDate);
        return quota != null && quota.getDayPlanQty() > 0;
    }

    /**
     * 解析单段模具变化信息。
     *
     * @param mouldChangeInfo 模具变化信息
     * @return 单段模数，多段或空值返回空
     */
    private String resolveSingleMouldChangeSegment(String mouldChangeInfo) {
        if (StringUtils.isEmpty(mouldChangeInfo)) {
            return null;
        }
        String[] segments = mouldChangeInfo.split("-");
        if (segments.length != 1) {
            return null;
        }
        return StringUtils.trim(segments[0]);
    }

    /**
     * 解析候选机台可发起换模的最早时间。
     */
    private Date resolveCandidateSwitchStartTime(LhScheduleContext context,
                                                 SkuScheduleDTO sku,
                                                 Date referenceTime) {
        if (Objects.isNull(referenceTime)) {
            return null;
        }
        /*
         * 先复用正式排产的开产模式/试制早班切换规则，再处理晚班禁换模。
         * endingWindowReferenceTime 只表示机台有效释放，不能直接当成实际允许切换的时间。
         */
        Date controlledSwitchStartTime = ShiftProductionControlUtil
                .resolveEarliestSwitchStartTime(context, referenceTime, sku);
        if (LhScheduleTimeUtil.isNoMouldChangeTime(context, controlledSwitchStartTime)) {
            return LhScheduleTimeUtil.resolveNextMorningAfterNoMouldChangeWindow(
                    context, controlledSwitchStartTime);
        }
        return controlledSwitchStartTime;
    }

    /**
     * 解析候选机台本次准备动作的实际标准耗时。
     *
     * <p>同模具使用换活字块总时长，其余候选使用换模总时长。该口径与新增正式
     * 排产主链保持一致，避免候选画像一律按8小时估算而把可提前完成的换活字块机台分错组。</p>
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @param machine 候选机台
     * @return 合法方案的最短准备耗时，仅用于粗筛，单位小时
     */
    private int resolveCandidateSwitchDurationHours(LhScheduleContext context,
                                                    SkuScheduleDTO sku,
                                                    MachineScheduleDTO machine) {
        Date resourceDate = context.getCurrentScheduleDate() == null ? context.getScheduleDate() : context.getCurrentScheduleDate();
        if (resourceDate == null) {
            return LhScheduleTimeUtil.getMouldChangeTotalHours(context);
        }
        Date resourceTime = LhScheduleTimeUtil.resolveDayResourceReferenceTime(context, resourceDate, machine);
        List<MouldSelectionDecision> decisions = MouldSelectionPolicy.candidates(context, sku, machine, resourceTime);
        // 粗筛采用合法方案的最短准备耗时，避免指定01超窗时提前淘汰仍可02承接的机台。
        // 正式候选仍按指定优先级逐完整时间轴评估，不用这个乐观值提交或扣账。
        return decisions.stream().mapToInt(decision -> MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(decision.getActionType())
                        ? LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context) : LhScheduleTimeUtil.getMouldChangeTotalHours(context))
                .min().orElse(LhScheduleTimeUtil.getMouldChangeTotalHours(context));
    }

    /**
     * 解析候选机台完成准备后的理论最早开产时间。
     *
     * @param switchStartTime 合法切换开始时间
     * @param switchDurationHours 本次切换标准耗时
     * @return 理论开产时间；切换开始时间为空时返回 null
     */
    private Date resolveCandidateProductionStartTime(Date switchStartTime,
                                                     int switchDurationHours) {
        if (Objects.isNull(switchStartTime)) {
            return null;
        }
        return LhScheduleTimeUtil.addHours(
                switchStartTime, Math.max(0, switchDurationHours));
    }

    /**
     * 解析候选机台所属的生产窗口组。
     *
     * <p>理论开产时间不晚于统一门禁时属于第0组；晚于门禁但仍在同一班次时属于第1组，
     * 再按后续班次顺序递增。有效开产时间已超出八班窗口时返回窗口外标记并在分组阶段过滤。</p>
     *
     * @param context 排程上下文
     * @param theoreticalProductionStartTime 完成准备后的理论开产时间
     * @param effectiveProductionStartTime 与统一门禁取较晚值后的有效开产时间
     * @param productionGateTime 当前 SKU 生产门禁
     * @return 生产窗口组号；0为门禁前完成准备，窗口外返回最大班次数加1
     */
    private int resolveProductionWindowGroupIndex(
            LhScheduleContext context,
            Date theoreticalProductionStartTime,
            Date effectiveProductionStartTime,
            Date productionGateTime) {
        int effectiveShiftPosition = this.resolveShiftPosition(
                context, effectiveProductionStartTime);
        if (effectiveShiftPosition < 0) {
            return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        }
        if (Objects.isNull(productionGateTime)
                || Objects.isNull(theoreticalProductionStartTime)
                || !theoreticalProductionStartTime.after(productionGateTime)) {
            return 0;
        }
        int gateShiftPosition = this.resolveShiftPosition(context, productionGateTime);
        if (gateShiftPosition < 0) {
            return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        }
        return Math.max(1, effectiveShiftPosition - gateShiftPosition + 1);
    }

    /**
     * 填充候选机台的生产门禁距离指标。
     *
     * <p>第0生产窗口组按“有效开产时间 - 精度/维保修正后的机台有效释放时间”计算
     * 非生产衔接时长，再以生产门禁所在班次的真实时长向上取整形成班次距离档。
     * 例如门禁班次为8小时，则8小时整属于第1档，8小时1分钟属于第2档。</p>
     *
     * <p>后续生产窗口组已经按开产班次完成粗分组，因此组内只需比较“有效开产时间 -
     * 生产门禁”的延迟时长。延迟时长按现有机台收尾容差参数形成稳定容差档，避免相差
     * 几秒或几分钟就覆盖单控、胎胚、模壳等业务软排序。</p>
     *
     * @param context 排程上下文
     * @param profile 候选机台时间画像
     */
    private void fillProductionDistanceMetrics(LhScheduleContext context,
                                               CandidateWindowProfile profile) {
        if (Objects.isNull(profile)) {
            return;
        }
        long gateShiftDurationMinutes = this.resolveGateShiftDurationMinutes(
                context, profile.getProductionGateTime());
        profile.setGateShiftDurationMinutes(gateShiftDurationMinutes);
        if (profile.getProductionWindowGroupIndex() == 0) {
            long connectionMinutes = this.resolveCeilingDurationMinutes(
                    profile.getEffectiveProductionStartTime(),
                    profile.getEndingWindowReferenceTime());
            profile.setProductionConnectionMinutes(connectionMinutes);
            profile.setProductionDistanceLevel(this.resolveProductionDistanceLevel(
                    connectionMinutes, gateShiftDurationMinutes));
            return;
        }
        if (profile.getProductionWindowGroupIndex()
                > LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
            return;
        }
        long productionDelayMinutes = this.resolveCeilingDurationMinutes(
                profile.getEffectiveProductionStartTime(),
                profile.getProductionGateTime());
        profile.setProductionDelayMinutes(productionDelayMinutes);
        int toleranceMinutes = LhScheduleTimeUtil.getEndingToleranceMinutes(context);
        profile.setProductionDelayLevel(this.resolveProductionDistanceLevel(
                productionDelayMinutes, Math.max(1, toleranceMinutes)));
    }

    /**
     * 解析生产门禁所在班次的实际时长。
     *
     * <p>禁止固定使用8小时：不同工厂、节假日或临时班次可能配置不同起止时间。
     * 若门禁未落入有效班次，则返回无效标记，距离档比较自然排到有效画像之后，
     * 不凭空构造默认班次时长。</p>
     *
     * @param context 排程上下文
     * @param productionGateTime 当前 SKU 生产门禁
     * @return 向上取整后的班次分钟数；无法解析时返回-1
     */
    private long resolveGateShiftDurationMinutes(LhScheduleContext context,
                                                 Date productionGateTime) {
        LhShiftConfigVO gateShift = this.resolveShiftByTime(context, productionGateTime);
        if (Objects.isNull(gateShift)) {
            return INVALID_DISTANCE_MINUTES;
        }
        return this.resolveCeilingDurationMinutes(
                gateShift.getShiftEndDateTime(), gateShift.getShiftStartDateTime());
    }

    /**
     * 将两个时间之间的非负时长按分钟向上取整。
     *
     * <p>使用整数运算避免浮点精度误差：8小时整得到480分钟，8小时零1秒得到481分钟，
     * 从而满足距离档边界“整档归当前档，超过边界即进入下一档”的业务要求。</p>
     *
     * @param endTime 结束时间
     * @param startTime 开始时间
     * @return 向上取整分钟数；时间缺失或结束早于开始时返回-1
     */
    private long resolveCeilingDurationMinutes(Date endTime, Date startTime) {
        if (Objects.isNull(endTime) || Objects.isNull(startTime)
                || endTime.before(startTime)) {
            return INVALID_DISTANCE_MINUTES;
        }
        long durationMillis = endTime.getTime() - startTime.getTime();
        long fullMinutes = durationMillis / MILLIS_PER_MINUTE;
        return durationMillis % MILLIS_PER_MINUTE == 0L
                ? fullMinutes : fullMinutes + 1L;
    }

    /**
     * 按指定时间单位计算稳定距离档。
     *
     * <p>档位采用向上取整，且0分钟也归入第1档，保证无换模接管或释放即开产场景
     * 与一个完整班次以内的候选共同属于最优档。方法只执行常数级整数运算，不创建集合。</p>
     *
     * @param distanceMinutes 待分档时间，单位分钟
     * @param unitMinutes 一个档位的时间长度，单位分钟
     * @return 从1开始的距离档；参数无效时返回Integer最大值
     */
    private int resolveProductionDistanceLevel(long distanceMinutes,
                                               long unitMinutes) {
        if (distanceMinutes < 0L || unitMinutes <= 0L) {
            return Integer.MAX_VALUE;
        }
        long level = distanceMinutes / unitMinutes;
        if (distanceMinutes % unitMinutes != 0L) {
            level++;
        }
        level = Math.max(1L, level);
        return level >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) level;
    }

    /**
     * 按班次列表顺序解析时间所在的位置，避免依赖 shiftIndex 必须连续的隐含条件。
     *
     * @param context 排程上下文
     * @param date 待定位时间
     * @return 从0开始的班次位置；未命中返回-1
     */
    private int resolveShiftPosition(LhScheduleContext context, Date date) {
        if (Objects.isNull(context) || Objects.isNull(date)
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return -1;
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            if (!date.before(shift.getShiftStartDateTime())
                    && date.before(shift.getShiftEndDateTime())) {
                return position;
            }
        }
        return -1;
    }

    /**
     * 判断候选机台理论最早开产时间是否与物料需开产时间位于同一排程班次。
     *
     * <p>比较对象必须是完成实际换模或换活字块后的 {@code productionStartTime}，不能使用
     * 原始释放时间、最早换模时间或与门禁取较晚值后的有效开产时间。若使用有效开产时间，
     * 所有提前准备完成的候选都会被门禁抬到同一时刻，无法识别真正临近需开产班次的机台。</p>
     *
     * <p>班次采用排程窗口配置的半开区间 [开始, 结束)，时间等于班次结束时归下一班。
     * 任一时间未落入本次排程窗口时返回false，继续由现有窗口外过滤和回退逻辑处理。</p>
     *
     * @param context 排程上下文
     * @param productionStartTime 候选机台完成准备后的理论最早开产时间
     * @param requiredProductionTime 当前物料需开产时间，即统一生产门禁
     * @return true-两个时间位于同一排程班次，false-不在同一班次或时间无效
     */
    private boolean isProductionStartInRequiredShift(
            LhScheduleContext context,
            Date productionStartTime,
            Date requiredProductionTime) {
        int productionStartShiftPosition = this.resolveShiftPosition(
                context, productionStartTime);
        if (productionStartShiftPosition < 0) {
            return false;
        }
        int requiredProductionShiftPosition = this.resolveShiftPosition(
                context, requiredProductionTime);
        return requiredProductionShiftPosition >= 0
                && productionStartShiftPosition == requiredProductionShiftPosition;
    }

    /**
     * 计算候选机台的可生产班次画像。
     */
    private void fillSchedulableShiftMetrics(LhScheduleContext context,
                                             SkuScheduleDTO sku,
                                             CandidateWindowProfile profile) {
        if (context == null || profile == null || profile.getEffectiveProductionStartTime() == null
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            profile.setFirstProductionShiftIndex(LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1);
            return;
        }
        int firstShiftIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        int continuousShiftCount = 0;
        int totalShiftCount = 0;
        Integer previousShiftIndex = null;
        boolean continuousBroken = false;
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (shift == null || shift.getShiftIndex() == null
                    || shift.getShiftEndDateTime() == null
                    || !profile.getEffectiveProductionStartTime().before(shift.getShiftEndDateTime())) {
                continue;
            }
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                    context, shift, profile.getEffectiveProductionStartTime());
            if (control == null || !control.isCanSchedule()) {
                if (previousShiftIndex != null) {
                    continuousBroken = true;
                }
                continue;
            }
            totalShiftCount++;
            if (firstShiftIndex > LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
                firstShiftIndex = shift.getShiftIndex();
                continuousShiftCount = 1;
                previousShiftIndex = shift.getShiftIndex();
                continue;
            }
            if (!continuousBroken && previousShiftIndex != null
                    && shift.getShiftIndex() == previousShiftIndex + 1) {
                continuousShiftCount++;
                previousShiftIndex = shift.getShiftIndex();
                continue;
            }
            continuousBroken = true;
            previousShiftIndex = shift.getShiftIndex();
        }
        profile.setFirstProductionShiftIndex(firstShiftIndex);
        profile.setContinuousSchedulableShiftCount(continuousShiftCount);
        profile.setTotalSchedulableShiftCount(totalShiftCount);
        int shiftCapacity = sku != null && sku.getShiftCapacity() > 0 ? sku.getShiftCapacity() : 1;
        profile.setAvailableCapacityQty(totalShiftCount * shiftCapacity);
        profile.setTailFragmentScore(this.isTailFragmentProfile(profile) ? 1 : 0);
    }

    /**
     * 判断候选机台是否只剩尾部零散产能。
     */
    private boolean isTailFragmentProfile(CandidateWindowProfile profile) {
        if (profile == null || profile.getTotalSchedulableShiftCount() <= 0) {
            return true;
        }
        return profile.getTotalSchedulableShiftCount() <= 2
                || profile.getFirstProductionShiftIndex() >= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT - 2;
    }

    /**
     * 解析机台是否已经被其他SKU占用。
     */
    private int resolveOtherSkuOccupiedScore(LhScheduleContext context,
                                             SkuScheduleDTO sku,
                                             MachineScheduleDTO machine) {
        if (context == null || machine == null || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return 0;
        }
        List<LhScheduleResult> assignedResults = CollectionUtils.isEmpty(context.getMachineAssignmentMap())
                ? null : context.getMachineAssignmentMap().get(machine.getMachineCode());
        if (CollectionUtils.isEmpty(assignedResults)) {
            return 0;
        }
        for (LhScheduleResult assignedResult : assignedResults) {
            if (shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)) {
                continue;
            }
            if (assignedResult == null) {
                return 1;
            }
            if (sku == null || StringUtils.isEmpty(sku.getMaterialCode())) {
                return 1;
            }
            if (!StringUtils.equals(sku.getMaterialCode(), assignedResult.getMaterialCode())) {
                return 1;
            }
        }
        return 0;
    }

    /**
     * 解析候选机台当天空闲诊断值。
     * <p>当天无有效占用且参考收尾时间不晚于窗口首班开始时记为空闲。该值只供日志诊断，
     * 与SKU首日需求和选机参数解耦，禁止重新进入普通新增选机排序。</p>
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @param profile 候选机台窗口画像
     * @return 0-当天空闲且可首班承接，1-非当天空闲
     */
    private int resolveTodayIdleScore(LhScheduleContext context,
                                      MachineScheduleDTO machine,
                                      CandidateWindowProfile profile) {
        if (context == null || machine == null || profile == null
                || StringUtils.isEmpty(machine.getMachineCode())) {
            return 1;
        }
        List<LhScheduleResult> assignedResults = CollectionUtils.isEmpty(context.getMachineAssignmentMap())
                ? null : context.getMachineAssignmentMap().get(machine.getMachineCode());
        if (!CollectionUtils.isEmpty(assignedResults)) {
            for (LhScheduleResult assignedResult : assignedResults) {
                if (!shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)) {
                    return 1;
                }
            }
        }
        Date referenceTime = profile.getReferenceTime();
        if (referenceTime == null || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return 1;
        }
        Date windowStartTime = context.getScheduleWindowShifts().get(0).getShiftStartDateTime();
        if (windowStartTime == null || referenceTime.after(windowStartTime)) {
            return 1;
        }
        return 0;
    }

    /**
     * 判断 SKU 是否需要在窗口首日排产。
     *
     * @param context 排程上下文
     * @param sku 待排 SKU
     * @return true-首日需要排产
     */
    private boolean isSkuNeedScheduleOnFirstDay(LhScheduleContext context, SkuScheduleDTO sku) {
        if (context == null || sku == null) {
            return false;
        }
        LocalDate firstShiftDate = resolveFirstShiftDate(context);
        if (firstShiftDate != null && !CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            SkuDailyPlanQuotaDTO quota = sku.getDailyPlanQuotaMap().get(firstShiftDate);
            if (quota != null && (quota.getDayPlanQty() > 0 || quota.getRemainingQty() > 0)) {
                return true;
            }
        }
        if (sku.getDailyPlanQty() > 0) {
            return true;
        }
        if (sku.isContinuousCompensationSku()
                && Boolean.TRUE.equals(context.getNewSpecEarlyProductionAllowedMap().get(sku))) {
            // 续作补偿提前生产准入通过时，选机画像按窗口首日排产处理，但不改变SKU队列顺序。
            return true;
        }
        if (sku.getEffectiveCarryForwardQty() > 0 || sku.getMonthlyHistoryShortageQty() > 0) {
            return true;
        }
        int targetQty = sku.getRemainingScheduleQty() > 0
                ? sku.getRemainingScheduleQty() : sku.resolveTargetScheduleQty();
        return targetQty > 0 && StringUtils.equals(SkuTagEnum.ENDING.getCode(), sku.getSkuTag());
    }

    /**
     * 解析排程窗口首班业务日期。
     *
     * @param context 排程上下文
     * @return 首班业务日期
     */
    private LocalDate resolveFirstShiftDate(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return null;
        }
        LhShiftConfigVO firstShift = context.getScheduleWindowShifts().get(0);
        if (firstShift == null || firstShift.getWorkDate() == null) {
            return null;
        }
        return firstShift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 解析指定时间命中的班次序号。
     *
     * @param context 排程上下文
     * @param date 时间
     * @return 班次序号，未命中时返回窗口外默认值
     */
    private int resolveShiftIndex(LhScheduleContext context, Date date) {
        if (context == null || date == null || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        }
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (shift == null || shift.getShiftIndex() == null
                    || shift.getShiftStartDateTime() == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            if (!date.before(shift.getShiftStartDateTime()) && date.before(shift.getShiftEndDateTime())) {
                return shift.getShiftIndex();
            }
        }
        return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
    }

    /**
     * 解析续作释放机台在新增选机画像中的参考时间。
     * <p>首日无计划但后续仍有计划的续作结果会保留在结果集中做账，
     * 新增选机时必须回退到机台初始就绪时刻，避免被这条占位结果误判成已被续作占满。</p>
     *
     * @param context 排程上下文
     * @param machine 候选机台
     * @return 释放机台的初始参考时间；非此场景返回 null
     */
    private Date resolveReleasedContinuousMachineReferenceTime(LhScheduleContext context, MachineScheduleDTO machine) {
        if (context == null || machine == null || StringUtils.isEmpty(machine.getMachineCode())) {
            return null;
        }
        List<LhScheduleResult> assignedResults = context.getMachineAssignmentMap().get(machine.getMachineCode());
        if (CollectionUtils.isEmpty(assignedResults)) {
            return null;
        }
        for (LhScheduleResult assignedResult : assignedResults) {
            if (!shouldIgnoreReleasedContinuousPlaceholder(context, assignedResult)) {
                continue;
            }
            MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machine.getMachineCode());
            if (initialMachine != null && initialMachine.getEstimatedEndTime() != null) {
                return initialMachine.getEstimatedEndTime();
            }
            return context.getScheduleDate() != null ? context.getScheduleDate() : context.getScheduleTargetDate();
        }
        return null;
    }

    /**
     * 判断已分配结果是否属于“首日无计划、后续有计划”的释放续作占位结果。
     *
     * @param context 排程上下文
     * @param result 已分配结果
     * @return true-应在新增选机阶段忽略
     */
    private boolean shouldIgnoreReleasedContinuousPlaceholder(LhScheduleContext context, LhScheduleResult result) {
        if (context == null || result == null || StringUtils.isEmpty(result.getLhMachineCode())
                || !"01".equals(result.getScheduleType())
                || CollectionUtils.isEmpty(context.getFirstDayNoPlanReleasedContinuousMachineCodeSet())) {
            return false;
        }
        return context.getFirstDayNoPlanReleasedContinuousMachineCodeSet().contains(result.getLhMachineCode());
    }

    /**
     * 统一清洗文本字段，兼容空格和脏数据。
     *
     * @param value 原始值
     * @return 归一化结果
     */
    private String normalizeToken(String value) {
        if (StringUtils.isEmpty(value)) {
            return null;
        }
        String normalizedValue = value.trim();
        return StringUtils.isEmpty(normalizedValue) ? null : normalizedValue;
    }

    private boolean isSameInch(BigDecimal skuInch, BigDecimal machineInch) {
        if (skuInch == null || machineInch == null) {
            return false;
        }
        return skuInch.compareTo(machineInch) == 0;
    }

    private double calcInchDistance(BigDecimal skuInch, BigDecimal machineInch) {
        if (skuInch == null || machineInch == null) {
            return Double.MAX_VALUE;
        }
        return skuInch.subtract(machineInch).abs().doubleValue();
    }

    /**
     * 格式化英寸差值，MAX_VALUE 时输出 "-" 避免刷屏。
     */
    private static String formatInchDistance(double inchDistance) {
        if (inchDistance >= Double.MAX_VALUE) {
            return "-";
        }
        return String.format("%.1f", inchDistance);
    }

    /**
     * 将英寸差值转为安全的整数得分（用于 HitLevel 比较），MAX_VALUE 时使用 0。
     */
    private static int safeInchDistanceScore(double inchDistance) {
        if (inchDistance >= Double.MAX_VALUE || inchDistance >= Integer.MAX_VALUE / 10.0) {
            return 0;
        }
        return (int) (inchDistance * 10);
    }

    /**
     * 格式化候选机台时间距离分钟数。
     *
     * @param distanceMinutes 时间距离，负数表示未计算
     * @return 可读分钟数，未计算时返回“-”
     */
    private static String formatDistanceMinutes(long distanceMinutes) {
        return distanceMinutes < 0L ? "-" : String.valueOf(distanceMinutes);
    }

    /**
     * 格式化候选机台距离档。
     *
     * @param distanceLevel 距离档
     * @return 可读档位，无法计算时返回“-”
     */
    private static String formatDistanceLevel(int distanceLevel) {
        return distanceLevel == Integer.MAX_VALUE
                ? "-" : String.valueOf(distanceLevel);
    }

    /**
     * 输出新增选机硬过滤及八层软排序日志。
     *
     * <p>真实可开产时间和逐班筛选由新增主链另行记录；本日志只还原本策略实际执行的
     * 硬约束与八层软排序，不再输出已废弃的时间近似分组概念。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param matchResult 特殊物料匹配结果
     * @param candidates 硬过滤后按八层规则排序的候选
     * @param trace 硬过滤统计
     */
    private void traceMachineCandidatesByEightLevels(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            SpecialMaterialMatchResult matchResult,
            List<MachineScheduleDTO> candidates,
            MachineFilterTrace trace) {
        if (!PriorityTraceLogHelper.isEnabled(context)) {
            return;
        }
        String title = "机台排序优先级汇总【新增排产硬过滤与八层软排序】";
        StringBuilder detailBuilder = new StringBuilder(1024);
        PriorityTraceLogHelper.appendTitleHeader(detailBuilder, title);
        int filteredCount = trace.notAllowedMachineFilteredCount + trace.disabledCount
                + trace.stopTimeoutCount + trace.inchMismatchCount + trace.mouldSetMismatchCount
                + trace.resolveSpecialSupportFilteredCount() + trace.mouldConflictCount
                + trace.singleControlRuleFilteredCount + trace.continuousStopHoldCount;
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("排程日期", PriorityTraceLogHelper.formatDateTime(context.getScheduleDate()))
                        + ", " + PriorityTraceLogHelper.kv("SKU", sku.getMaterialCode())
                        + ", " + PriorityTraceLogHelper.kv("SKU类型", resolveSkuTypeDesc(sku))
                        + ", " + PriorityTraceLogHelper.kv("规格", sku.getSpecCode())
                        + ", " + PriorityTraceLogHelper.kv("寸口", sku.getProSize())
                        + ", " + PriorityTraceLogHelper.kv("特殊分类", matchResult.getCategoryDisplayText()));
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("机台总数", trace.totalMachineCount)
                        + ", " + PriorityTraceLogHelper.kv("硬过滤后候选数", candidates.size())
                        + ", " + PriorityTraceLogHelper.kv("过滤机台数", filteredCount)
                        + ", 过滤统计: 不可作业=" + trace.notAllowedMachineFilteredCount
                        + ", 禁用=" + trace.disabledCount
                        + ", 超时停机=" + trace.stopTimeoutCount
                        + ", 寸口不符=" + trace.inchMismatchCount
                        + ", 模套不符=" + trace.mouldSetMismatchCount
                        + ", 特殊不支持=" + trace.resolveSpecialSupportFilteredCount()
                        + ", 模具占用=" + trace.mouldConflictCount
                        + ", 单控硬规则=" + trace.singleControlRuleFilteredCount
                        + ", 续作停产保机=" + trace.continuousStopHoldCount);
        if (!CollectionUtils.isEmpty(trace.filteredMachineMessages)) {
            PriorityTraceLogHelper.appendLine(
                    detailBuilder, "过滤明细: " + String.join("; ", trace.filteredMachineMessages));
        }
        List<String> levelNames = java.util.Arrays.asList(
                "L1_同胎胚", "L2_同模壳", "L3_同规格", "L4_胶囊共用",
                "L5_同英寸", "L6_相近英寸", "L7_收尾时间", "L8_机台编码");
        int topCount = Math.min(
                LhScheduleConstant.MACHINE_SORT_TRACE_TOP_N, candidates.size());
        PriorityTraceLogHelper.appendLine(detailBuilder, "TOP" + topCount + "候选八层软排序:");
        Map<String, Date> endingTimeCache = new HashMap<String, Date>(Math.max(4, topCount * 2));
        for (int index = 0; index < topCount; index++) {
            MachineScheduleDTO machine = candidates.get(index);
            MachinePriorityMetricSnapshot metric = this.resolveMachinePriorityMetricSnapshot(
                    context, sku, machine);
            Date endingTime = this.resolveCachedAlignedCandidateReferenceTime(
                    context, sku, machine, endingTimeCache);
            List<String> sortKeyLevels = java.util.Arrays.asList(
                    "L1_同胎胚=" + metric.getEmbryoMatchScore(),
                    "L2_同模壳=" + metric.getMouldShellMatchScore(),
                    "L3_同规格=" + metric.getSpecMatchScore(),
                    "L4_胶囊共用=" + metric.getCapsuleScore(),
                    "L5_同英寸=" + metric.getProSizeMatchScore(),
                    "L6_相近英寸=" + formatInchDistance(metric.getInchDistance()),
                    "L7_收尾时间=" + PriorityTraceLogHelper.formatDateTime(endingTime),
                    "L8_机台编码=" + machine.getMachineCode());
            List<Integer> scores = java.util.Arrays.asList(
                    metric.getEmbryoMatchScore(), metric.getMouldShellMatchScore(),
                    metric.getSpecMatchScore(), metric.getCapsuleScore(),
                    metric.getProSizeMatchScore(), safeInchDistanceScore(metric.getInchDistance()),
                    0, StringUtils.isEmpty(machine.getMachineCode()) ? 1 : 0);
            List<Integer> defaultScores = java.util.Arrays.asList(1, 1, 1, 1, 1, 0, 0, 0);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    (index + 1) + ". " + PriorityTraceLogHelper.kv("机台", machine.getMachineCode())
                            + ", " + PriorityTraceLogHelper.kv("当前在机", machine.getPreviousMaterialCode())
                            + ", " + PriorityTraceLogHelper.kv(
                            "同胎胚", PriorityTraceLogHelper.oneZero(metric.getEmbryoMatchScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv(
                            "同模壳", PriorityTraceLogHelper.oneZero(metric.getMouldShellMatchScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv(
                            "同规格", PriorityTraceLogHelper.oneZero(metric.getSpecMatchScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv(
                            "胶囊共用", PriorityTraceLogHelper.oneZero(metric.getCapsuleScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv(
                            "同英寸", PriorityTraceLogHelper.oneZero(metric.getProSizeMatchScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv(
                            "英寸差", formatInchDistance(metric.getInchDistance()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "收尾时间", PriorityTraceLogHelper.formatDateTime(endingTime))
                            + ", " + PriorityTraceLogHelper.kv(
                            "SortKey", PriorityTraceLogHelper.formatSortKey(sortKeyLevels))
                            + ", " + PriorityTraceLogHelper.kv(
                            "HitLevel", PriorityTraceLogHelper.resolveHitLevel(
                                    levelNames, scores, defaultScores)));
        }
        if (!CollectionUtils.isEmpty(candidates)) {
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "八层软排序首选机台: " + candidates.get(0).getMachineCode()
                            + "；最终命中仍以逐班真实可开产时间筛选结果为准");
        }
        PriorityTraceLogHelper.appendTitleFooter(detailBuilder);
        PriorityTraceLogHelper.logSortSummary(
                log, context, title, detailBuilder.toString().trim());
    }

    /**
     * 已废弃的近似时间画像日志实现，仅保留源码用于本次最小改动回溯，正式入口不再调用。
     */
    private void traceMachineCandidates(LhScheduleContext context,
                                        SkuScheduleDTO sku,
                                        SpecialMaterialMatchResult matchResult,
                                        List<MachineScheduleDTO> candidates,
                                        MachineFilterTrace trace,
                                        ProductionWindowContext productionWindowContext) {
        if (!PriorityTraceLogHelper.isEnabled(context)) {
            return;
        }
        /*
         * 候选排序日志只在当前 SKU 命中优先级跟踪开关时构建大文本。默认排程不分配
         * StringBuilder 和 TOP N 明细，避免全量 SKU 日志关闭时仍制造短命对象并抬高 GC 压力。
         */
        /*
         * 直接复用正式排序阶段已经构建的 O(候选数) 时间画像，避免开启优先级日志时再次遍历
         * 班次并创建第二份画像缓存。缓存生命周期仅限本次 matchMachines 调用，不跨 SKU 保留。
         */
        Map<String, CandidateWindowProfile> profileCache =
                productionWindowContext.getProfileCache();
        String title = "机台排序优先级汇总【新增排产选机台】";
        StringBuilder detailBuilder = new StringBuilder(1024);
        PriorityTraceLogHelper.appendTitleHeader(detailBuilder, title);
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("排程日期", PriorityTraceLogHelper.formatDateTime(context.getScheduleDate()))
                        + ", " + PriorityTraceLogHelper.kv("SKU", sku.getMaterialCode())
                        + ", " + PriorityTraceLogHelper.kv("SKU类型", resolveSkuTypeDesc(sku))
                        + ", " + PriorityTraceLogHelper.kv("规格", sku.getSpecCode())
                        + ", " + PriorityTraceLogHelper.kv("寸口", sku.getProSize())
                        + ", " + PriorityTraceLogHelper.kv("特殊物料", PriorityTraceLogHelper.oneZero(matchResult.isSpecial()))
                        + ", " + PriorityTraceLogHelper.kv("特殊分类", matchResult.getCategoryDisplayText()));
        // 过滤统计
        int filteredCount = trace.notAllowedMachineFilteredCount + trace.disabledCount
                + trace.stopTimeoutCount + trace.inchMismatchCount + trace.mouldSetMismatchCount
                + trace.resolveSpecialSupportFilteredCount() + trace.mouldConflictCount
                + trace.singleControlRuleFilteredCount + trace.continuousStopHoldCount;
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("候选机台总数", trace.totalMachineCount)
                        + ", " + PriorityTraceLogHelper.kv("有效候选数", PriorityTraceLogHelper.sizeOf(candidates))
                        + ", " + PriorityTraceLogHelper.kv("过滤机台数", filteredCount)
                        + ", 过滤原因统计: 不可作业=" + trace.notAllowedMachineFilteredCount
                        + ", 禁用=" + trace.disabledCount
                        + ", 超时停机=" + trace.stopTimeoutCount
                        + ", 寸口不符=" + trace.inchMismatchCount
                        + ", 模套不符=" + trace.mouldSetMismatchCount
                        + ", 特殊不支持=" + trace.resolveSpecialSupportFilteredCount()
                        + ", 模具占用=" + trace.mouldConflictCount
                        + ", 单控规则=" + trace.singleControlRuleFilteredCount
                        + ", 续作停产保机=" + trace.continuousStopHoldCount);
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("生产门禁", PriorityTraceLogHelper.formatDateTime(
                        productionWindowContext.getProductionGateTime()))
                        + ", " + PriorityTraceLogHelper.kv(
                        "门禁班次序号", productionWindowContext.getBaseShiftIndex())
                        + ", " + PriorityTraceLogHelper.kv(
                        "门禁班次开始", PriorityTraceLogHelper.formatDateTime(
                                productionWindowContext.getWindowStartTime()))
                        + ", " + PriorityTraceLogHelper.kv(
                        "门禁班次结束", PriorityTraceLogHelper.formatDateTime(
                                productionWindowContext.getWindowEndTime()))
                        + ", " + PriorityTraceLogHelper.kv(
                        "门禁班次时长(分钟)", this.resolveCeilingDurationMinutes(
                                productionWindowContext.getWindowEndTime(),
                                productionWindowContext.getWindowStartTime()))
                        + ", " + PriorityTraceLogHelper.kv(
                        "分组前候选数", productionWindowContext.getOriginalCount())
                        + ", " + PriorityTraceLogHelper.kv(
                        "第0组候选数", productionWindowContext.getPrimaryGroupCount())
                        + ", " + PriorityTraceLogHelper.kv(
                        "同需开产班次候选数",
                        productionWindowContext.getRequiredProductionShiftCandidateCount())
                        + ", " + PriorityTraceLogHelper.kv(
                        "中心排序模式",
                        productionWindowContext.hasRequiredProductionShiftCandidates()
                                ? "同需开产班次组内执行现有软排序"
                                : "无同班次候选，回退生产窗口组与距离档")
                        + ", " + PriorityTraceLogHelper.kv(
                        "窗口外过滤数", productionWindowContext.getFilteredCount()));
        if (!CollectionUtils.isEmpty(trace.filteredMachineMessages)) {
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "过滤明细: " + String.join("; ", trace.filteredMachineMessages));
        }
        if (!matchResult.isSpecial()) {
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "候选说明: 普通SKU允许使用特殊机台，特殊机台仅保留候选诊断，不作为新增选机排序层级");
        }
        if (!CollectionUtils.isEmpty(context.getReleasedContinuousMachineCodeSet())) {
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "候选说明: 续作释放机台保留候选诊断，不作为新增选机排序层级");
        }

        // TOP N 候选机台
        int topN = LhScheduleConstant.MACHINE_SORT_TRACE_TOP_N;
        int topCount = Math.min(topN, PriorityTraceLogHelper.sizeOf(candidates));
        PriorityTraceLogHelper.appendLine(detailBuilder, "TOP" + topCount + "候选排序:");
        List<String> levelNames = java.util.Arrays.asList(
                "L0_需开产同班次组", "L1_生产窗口组", "L2_SKU资源保护档",
                "L3_生产距离档", "L4_单控拆分", "L5_同胎胚", "L6_同模壳",
                "L7_同规格", "L8_胶囊共用", "L9_同英寸", "L10_相近英寸",
                "L11_机台编码");
        for (int i = 0; i < topCount; i++) {
            MachineScheduleDTO machine = candidates.get(i);
            CandidateWindowProfile profile = this.resolveCandidateWindowProfile(
                    context, sku, machine, profileCache,
                    productionWindowContext.getProductionGateTime());
            int resourceProtectionLevel = this.resolveSkuResourceProtectionLevel(
                    context, sku, machine);
            boolean requiredProductionShiftPriorityEnabled =
                    productionWindowContext.hasRequiredProductionShiftCandidates();
            boolean inRequiredProductionShiftGroup =
                    requiredProductionShiftPriorityEnabled
                            && profile.isProductionStartInRequiredShift();
            int requiredProductionShiftSortLevel =
                    this.resolveRequiredProductionShiftSortLevel(
                            profile, requiredProductionShiftPriorityEnabled);
            /*
             * 同需开产班次组内，生产窗口和距离档在正式比较器中被跳过；日志用固定0表示
             * 这两个层级不参与组内决策，确保 SortKey 与真实 Comparator 分支一致。
             */
            int productionWindowSortLevel = inRequiredProductionShiftGroup
                    ? 0 : profile.getProductionWindowGroupIndex();
            int productionProximityLevel = inRequiredProductionShiftGroup
                    ? 0 : profile.getProductionProximitySortLevel();
            int specifyScore = resolveLimitSpecifyScore(context, sku, machine);
            int singleCtrlScore = resolveSingleControlScore(context, sku, machine);
            int specialSupportCapabilityCount = resolveSpecialSupportCapabilityCount(machine);
            boolean inPrimaryProductionWindow =
                    profile.getProductionWindowGroupIndex() == 0;
            int embryoMatchScore = resolveEmbryoMatchScore(context, sku, machine);
            int specMatchScore = resolveSpecMatchScore(sku, machine);
            int mouldShellMatchScore = resolveMouldShellMatchScore(context, sku, machine);
            int proSizeMatchScore = resolveProSizeMatchScore(sku, machine);
            double inchDistance = resolveInchDistance(sku, machine);
            int capsuleScore = resolveCapsuleAffinityScore(context, sku, machine);
            int embryoShareCount = resolveEmbryoShareCount(context, machine);
            int machineCodeScore = StringUtils.isEmpty(machine.getMachineCode()) ? 1 : 0;
            boolean inchMatched = LhMachineHardMatchUtil.isInchInRange(
                    parseInch(sku.getProSize()), machine.getDimensionMinimum(), machine.getDimensionMaximum());
            boolean mouldSetHardCompatible =
                    LhMachineHardMatchUtil.isMouldSetHardCompatible(context, sku, machine);
            boolean specialMatched = LhMachineHardMatchUtil.isSpecialMaterialSupported(matchResult, machine);
            boolean specialSupportMachine = !LhMachineHardMatchUtil.isNormalMachine(machine);
            String skuShellStandard = resolveSkuShellStandardDisplay(context, sku);
            boolean skuNeedScheduleOnFirstDay = isSkuNeedScheduleOnFirstDay(context, sku);

            List<String> sortKeyLevels = java.util.Arrays.asList(
                    "L0_需开产同班次组=" + requiredProductionShiftSortLevel,
                    "L1_生产窗口组=" + (inRequiredProductionShiftGroup
                            ? "跳过" : String.valueOf(productionWindowSortLevel)),
                    "L2_SKU资源保护档=" + resourceProtectionLevel,
                    "L3_生产距离档=" + (inRequiredProductionShiftGroup
                            ? "跳过" : formatDistanceLevel(productionProximityLevel)),
                    "L4_单控拆分=" + singleCtrlScore,
                    "L5_同胎胚=" + embryoMatchScore,
                    "L6_同模壳=" + mouldShellMatchScore,
                    "L7_同规格=" + specMatchScore,
                    "L8_胶囊共用=" + capsuleScore,
                    "L9_同英寸=" + proSizeMatchScore,
                    "L10_相近英寸=" + formatInchDistance(inchDistance),
                    "L11_机台编码=" + machine.getMachineCode());
            List<Integer> scores = java.util.Arrays.asList(
                    requiredProductionShiftSortLevel,
                    productionWindowSortLevel,
                    resourceProtectionLevel,
                    productionProximityLevel,
                    singleCtrlScore,
                    embryoMatchScore,
                    mouldShellMatchScore,
                    specMatchScore,
                    capsuleScore,
                    proSizeMatchScore,
                    safeInchDistanceScore(inchDistance),
                    machineCodeScore);
            List<Integer> defaultScores = java.util.Arrays.asList(
                    0, 0, FORMAL_NORMAL_MACHINE_RESOURCE_LEVEL,
                    inRequiredProductionShiftGroup ? 0 : 1,
                    SINGLE_CONTROL_NORMAL_MACHINE_SCORE, 1, 1, 1, 1, 1, 0, 0);
            String sortKey = PriorityTraceLogHelper.formatSortKey(sortKeyLevels);
            String hitLevel = PriorityTraceLogHelper.resolveHitLevel(levelNames, scores, defaultScores);

            boolean isSingleCtrl = isSingleControlMachine(context, machine.getMachineCode());
            String machineTypeDesc = resolveMachineTypeDesc(machine);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    (i + 1)
                            + ". " + PriorityTraceLogHelper.kv("机台", machine.getMachineCode())
                            + ", " + PriorityTraceLogHelper.kv("名称", machine.getMachineName())
                            + ", " + PriorityTraceLogHelper.kv("机台类型", machineTypeDesc)
                            + ", " + PriorityTraceLogHelper.kv("状态", machine.getStatus())
                            + ", " + PriorityTraceLogHelper.kv("可用", PriorityTraceLogHelper.oneZero(MachineStatusUtil.isEnabled(machine.getStatus())))
                            + ", " + PriorityTraceLogHelper.kv("单控", PriorityTraceLogHelper.oneZero(isSingleCtrl))
                            + ", " + PriorityTraceLogHelper.kv("普通机台", PriorityTraceLogHelper.oneZero(LhMachineHardMatchUtil.isNormalMachine(machine)))
                            + ", " + PriorityTraceLogHelper.kv("特殊支持机台", PriorityTraceLogHelper.oneZero(specialSupportMachine))
                            + ", " + PriorityTraceLogHelper.kv("特殊支持能力数量", specialSupportCapabilityCount)
                            + ", " + PriorityTraceLogHelper.kv("机台偏好原因", resolveMachinePreferenceReason(context, sku, machine))
                            + ", " + PriorityTraceLogHelper.kv("定点", PriorityTraceLogHelper.oneZero(specifyScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("当天需排产", PriorityTraceLogHelper.oneZero(skuNeedScheduleOnFirstDay))
                            + ", " + PriorityTraceLogHelper.kv(
                            "进入门禁前完成组", PriorityTraceLogHelper.oneZero(inPrimaryProductionWindow))
                            + ", " + PriorityTraceLogHelper.kv(
                            "理论开产与需开产同班次",
                            PriorityTraceLogHelper.oneZero(
                                    profile.isProductionStartInRequiredShift()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "进入同需开产班次优先组",
                            PriorityTraceLogHelper.oneZero(
                                    inRequiredProductionShiftGroup))
                            + ", " + PriorityTraceLogHelper.kv("当天空闲", PriorityTraceLogHelper.oneZero(profile.getTodayIdleScore() == 0))
                            + ", " + PriorityTraceLogHelper.kv("续作释放机台", PriorityTraceLogHelper.oneZero(profile.getReleasedContinuousMachineScore() > 0))
                            + ", " + PriorityTraceLogHelper.kv("支持SKU", PriorityTraceLogHelper.oneZero(true))
                            + ", " + PriorityTraceLogHelper.kv("英寸匹配", PriorityTraceLogHelper.oneZero(inchMatched))
                            + ", " + PriorityTraceLogHelper.kv("SKU英寸", sku.getProSize())
                            + ", " + PriorityTraceLogHelper.kv("机台英寸下限", machine.getDimensionMinimum())
                            + ", " + PriorityTraceLogHelper.kv("机台英寸上限", machine.getDimensionMaximum())
                            + ", " + PriorityTraceLogHelper.kv("模套硬兼容", PriorityTraceLogHelper.oneZero(mouldSetHardCompatible))
                            + ", " + PriorityTraceLogHelper.kv("SKU模壳型号", skuShellStandard)
                            + ", " + PriorityTraceLogHelper.kv("机台适用模套型号", machine.getShellStandard())
                            + ", " + PriorityTraceLogHelper.kv("特殊材料匹配", PriorityTraceLogHelper.oneZero(specialMatched))
                            + ", " + PriorityTraceLogHelper.kv("当前在机", machine.getPreviousMaterialCode())
                            + ", " + PriorityTraceLogHelper.kv("精度调整后窗口参考时间",
                            PriorityTraceLogHelper.formatDateTime(profile.getEndingWindowReferenceTime()))
                            + ", " + PriorityTraceLogHelper.kv("最早换模时间", PriorityTraceLogHelper.formatDateTime(profile.getSwitchStartTime()))
                            + ", " + PriorityTraceLogHelper.kv("最早可换模班次", profile.getFirstSwitchShiftIndex())
                            + ", " + PriorityTraceLogHelper.kv("切换耗时(小时)", profile.getSwitchDurationHours())
                            + ", " + PriorityTraceLogHelper.kv("理论可开产时间", PriorityTraceLogHelper.formatDateTime(profile.getProductionStartTime()))
                            + ", " + PriorityTraceLogHelper.kv("生产门禁时间", PriorityTraceLogHelper.formatDateTime(profile.getProductionGateTime()))
                            + ", " + PriorityTraceLogHelper.kv("有效可开产时间", PriorityTraceLogHelper.formatDateTime(profile.getEffectiveProductionStartTime()))
                            + ", " + PriorityTraceLogHelper.kv("生产窗口组", profile.getProductionWindowGroupIndex())
                            + ", " + PriorityTraceLogHelper.kv("SKU资源保护档", resourceProtectionLevel)
                            + ", " + PriorityTraceLogHelper.kv(
                            "门禁班次时长(分钟)", formatDistanceMinutes(profile.getGateShiftDurationMinutes()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "释放至开产衔接(分钟)", formatDistanceMinutes(profile.getProductionConnectionMinutes()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "班次距离档", formatDistanceLevel(profile.getProductionDistanceLevel()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "门禁延迟(分钟)", formatDistanceMinutes(profile.getProductionDelayMinutes()))
                            + ", " + PriorityTraceLogHelper.kv(
                            "延迟容差档", formatDistanceLevel(profile.getProductionDelayLevel()))
                            + ", " + PriorityTraceLogHelper.kv("最早可开产班次", profile.getFirstProductionShiftIndex())
                            + ", " + PriorityTraceLogHelper.kv("连续可生产班次数", profile.getContinuousSchedulableShiftCount())
                            + ", " + PriorityTraceLogHelper.kv("可用总产能", profile.getAvailableCapacityQty())
                            + ", " + PriorityTraceLogHelper.kv("被其他SKU占用", PriorityTraceLogHelper.oneZero(profile.getOtherSkuOccupiedScore() > 0))
                            + ", " + PriorityTraceLogHelper.kv("尾部零散产能", PriorityTraceLogHelper.oneZero(profile.getTailFragmentScore() > 0))
                            + ", " + PriorityTraceLogHelper.kv("需要换模", "1")
                            + ", " + PriorityTraceLogHelper.kv("命中晚班不能换模", PriorityTraceLogHelper.oneZero(profile.isHitNoMouldChange()))
                            + ", " + PriorityTraceLogHelper.kv("收尾时间", PriorityTraceLogHelper.formatDateTime(machine.getEstimatedEndTime()))
                            + ", " + PriorityTraceLogHelper.kv("同胎胚", PriorityTraceLogHelper.oneZero(embryoMatchScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("同规格", PriorityTraceLogHelper.oneZero(specMatchScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("同模壳", PriorityTraceLogHelper.oneZero(mouldShellMatchScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("同英寸", PriorityTraceLogHelper.oneZero(proSizeMatchScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("英寸差", formatInchDistance(inchDistance))
                            + ", " + PriorityTraceLogHelper.kv("胶囊共用", PriorityTraceLogHelper.oneZero(capsuleScore == 0))
                            + ", " + PriorityTraceLogHelper.kv("胎胚共用数", embryoShareCount)
                            + ", " + PriorityTraceLogHelper.kv("机台顺序", machine.getMachineOrder())
                            + ", " + PriorityTraceLogHelper.kv("SortKey", sortKey)
                            + ", " + PriorityTraceLogHelper.kv("HitLevel", hitLevel));
        }
        if (PriorityTraceLogHelper.sizeOf(candidates) > topN) {
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "... 共" + PriorityTraceLogHelper.sizeOf(candidates) + "台，仅展示前" + topN + "台");
        }
        // 最终选中机台
        if (!CollectionUtils.isEmpty(candidates)) {
            MachineScheduleDTO best = candidates.get(0);
            CandidateWindowProfile bestProfile = this.resolveCandidateWindowProfile(
                    context, sku, best, profileCache,
                    productionWindowContext.getProductionGateTime());
            boolean bestInRequiredProductionShiftGroup =
                    productionWindowContext.hasRequiredProductionShiftCandidates()
                            && bestProfile.isProductionStartInRequiredShift();
            String proximityReason;
            if (bestInRequiredProductionShiftGroup) {
                proximityReason = "命中物料需开产同班次候选组，组内跳过生产窗口与距离档";
            } else if (bestProfile.getProductionWindowGroupIndex() == 0) {
                proximityReason = "无同班次候选时回退生产衔接第"
                        + formatDistanceLevel(
                        bestProfile.getProductionDistanceLevel()) + "档";
            } else {
                proximityReason = "无同班次候选时回退门禁延迟第"
                        + formatDistanceLevel(
                        bestProfile.getProductionDelayLevel()) + "档";
            }
            String selectReason = resolveMachineSelectReason(context, sku, best);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "最终选中机台: " + best.getMachineCode()
                            + ", 选中原因: " + proximityReason + "，" + selectReason);
        }
        PriorityTraceLogHelper.appendTitleFooter(detailBuilder);
        String detail = detailBuilder.toString().trim();
        PriorityTraceLogHelper.logSortSummary(log, context, title, detail);
    }

    /**
     * 输出续作排产后全量启用机台排序日志（不依赖具体SKU）。
     * <p>排除续作排满机台（续作机台且非收尾且未释放），保留续作收尾机台、续作释放机台和非续作机台；
     * 排序规则：L1非单控优先 -> L2收尾时间(升序,null末位) -> L3普通机台优先 -> L4特殊支持能力数(升序)。</p>
     *
     * @param context 排程上下文
     */
    @Override
    public void traceEnabledMachineSort(LhScheduleContext context) {
        if (!PriorityTraceLogHelper.isEnabled(context)) {
            return;
        }
        Map<String, MachineScheduleDTO> machineScheduleMap = context.getMachineScheduleMap();
        if (CollectionUtils.isEmpty(machineScheduleMap)) {
            return;
        }
        // 续作机台集合：按续作SKU的续作机台编码构建，用于识别续作排满/收尾机台。
        Set<String> continuousMachineCodeSet = resolveContinuousMachineCodeSet(context);
        // 已释放续作机台集合：窗口无计划/收尾小余量释放后视为可用机台，不计入续作排满。
        Set<String> releasedMachineCodeSet = resolveReleasedContinuousMachineCodeSet(context);

        int enabledCount = 0;
        int excludedFullContinuousCount = 0;
        List<MachineScheduleDTO> sortMachines = new ArrayList<>(machineScheduleMap.size());
        for (MachineScheduleDTO machine : machineScheduleMap.values()) {
            if (machine == null || !MachineStatusUtil.isEnabled(machine.getStatus())) {
                continue;
            }
            enabledCount++;
            // 续作排满：续作机台且非收尾且未释放，窗口已被续作占满，排除出排序。
            if (continuousMachineCodeSet.contains(machine.getMachineCode())
                    && !machine.isEnding()
                    && !releasedMachineCodeSet.contains(machine.getMachineCode())) {
                excludedFullContinuousCount++;
                continue;
            }
            sortMachines.add(machine);
        }
        sortMachines.sort(buildStandaloneMachineComparator(context));

        String title = "机台排序优先级汇总【续作后全量启用机台】";
        StringBuilder detailBuilder = new StringBuilder(1024);
        PriorityTraceLogHelper.appendTitleHeader(detailBuilder, title);
        PriorityTraceLogHelper.appendLine(detailBuilder,
                PriorityTraceLogHelper.kv("排程日期", PriorityTraceLogHelper.formatDateTime(context.getScheduleDate()))
                        + ", " + PriorityTraceLogHelper.kv("工厂", context.getFactoryCode())
                        + ", " + PriorityTraceLogHelper.kv("启用机台总数", enabledCount)
                        + ", " + PriorityTraceLogHelper.kv("排除续作排满数", excludedFullContinuousCount)
                        + ", " + PriorityTraceLogHelper.kv("参与排序数", sortMachines.size()));
        PriorityTraceLogHelper.appendLine(detailBuilder,
                "排序规则: L1非单控优先 -> L2收尾时间(升序,null末位) -> L3普通机台优先 -> L4特殊支持能力数(升序)");
        List<String> levelNames = java.util.Arrays.asList(
                "L1_非单控优先", "L2_收尾时间", "L3_普通机台优先", "L4_特殊支持能力数量");
        for (int i = 0; i < sortMachines.size(); i++) {
            MachineScheduleDTO machine = sortMachines.get(i);
            boolean isSingleCtrl = isSingleControlMachine(context, machine.getMachineCode());
            int normalMachinePriority = LhMachineHardMatchUtil.resolveNormalMachinePriority(machine);
            int specialSupportCapabilityCount = resolveSpecialSupportCapabilityCount(machine);
            List<String> sortKeyLevels = java.util.Arrays.asList(
                    "L1_非单控优先=" + (isSingleCtrl ? 0 : 1),
                    "L2_收尾时间=" + PriorityTraceLogHelper.formatDateTime(machine.getEstimatedEndTime()),
                    "L3_普通机台优先=" + (normalMachinePriority == 0 ? 1 : 0),
                    "L4_特殊支持能力数量=" + specialSupportCapabilityCount);
            List<Integer> scores = java.util.Arrays.asList(
                    isSingleCtrl ? 1 : 0,
                    resolveEndingTimeScore(machine),
                    normalMachinePriority,
                    specialSupportCapabilityCount);
            List<Integer> defaultScores = java.util.Arrays.asList(1, 0, 0, 0);
            String sortKey = PriorityTraceLogHelper.formatSortKey(sortKeyLevels);
            String hitLevel = PriorityTraceLogHelper.resolveHitLevel(levelNames, scores, defaultScores);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    (i + 1)
                            + ". " + PriorityTraceLogHelper.kv("机台", machine.getMachineCode())
                            + ", " + PriorityTraceLogHelper.kv("名称", machine.getMachineName())
                            + ", " + PriorityTraceLogHelper.kv("单控", PriorityTraceLogHelper.oneZero(isSingleCtrl))
                            + ", " + PriorityTraceLogHelper.kv("普通机台", PriorityTraceLogHelper.oneZero(normalMachinePriority == 0))
                            + ", " + PriorityTraceLogHelper.kv("特殊支持能力数量", specialSupportCapabilityCount)
                            + ", " + PriorityTraceLogHelper.kv("收尾时间", PriorityTraceLogHelper.formatDateTime(machine.getEstimatedEndTime()))
                            + ", " + PriorityTraceLogHelper.kv("续作状态", resolveContinuousStateDesc(machine, continuousMachineCodeSet, releasedMachineCodeSet))
                            + ", " + PriorityTraceLogHelper.kv("机台顺序", machine.getMachineOrder())
                            + ", " + PriorityTraceLogHelper.kv("SortKey", sortKey)
                            + ", " + PriorityTraceLogHelper.kv("HitLevel", hitLevel));
        }
        PriorityTraceLogHelper.appendTitleFooter(detailBuilder);
        String detail = detailBuilder.toString().trim();
        PriorityTraceLogHelper.logSortSummary(log, context, title, detail);
    }

    /**
     * 构建全量启用机台排序比较器（不依赖SKU）。
     *
     * @param context 排程上下文
     * @return 机台比较器
     */
    private Comparator<MachineScheduleDTO> buildStandaloneMachineComparator(LhScheduleContext context) {
        return (left, right) -> {
            // L1 非单控优先：单控机台统一排在末组
            int compareResult = Integer.compare(resolveStandaloneSingleControlScore(context, left),
                    resolveStandaloneSingleControlScore(context, right));
            if (compareResult != 0) {
                return compareResult;
            }
            // L2 收尾时间升序，null排最后
            compareResult = compareEndingTimeValue(context, left.getEstimatedEndTime(), right.getEstimatedEndTime());
            if (compareResult != 0) {
                return compareResult;
            }
            // L3 普通机台优先：普通=0，特殊支持=1
            compareResult = Integer.compare(LhMachineHardMatchUtil.resolveNormalMachinePriority(left),
                    LhMachineHardMatchUtil.resolveNormalMachinePriority(right));
            if (compareResult != 0) {
                return compareResult;
            }
            // L4 特殊支持能力数升序（越少越优先）
            compareResult = Integer.compare(resolveSpecialSupportCapabilityCount(left),
                    resolveSpecialSupportCapabilityCount(right));
            if (compareResult != 0) {
                return compareResult;
            }
            // 兜底：机台顺序 -> 机台编码
            compareResult = Integer.compare(left.getMachineOrder(), right.getMachineOrder());
            if (compareResult != 0) {
                return compareResult;
            }
            return Comparator.nullsLast(String::compareTo).compare(left.getMachineCode(), right.getMachineCode());
        };
    }

    /**
     * 解析全量排序场景下单控机台得分：普通=0，单控=1。
     *
     * @param context 排程上下文
     * @param machine 机台
     * @return 单控得分
     */
    private int resolveStandaloneSingleControlScore(LhScheduleContext context, MachineScheduleDTO machine) {
        return isSingleControlMachine(context, machine.getMachineCode()) ? 1 : 0;
    }

    /**
     * 构建续作机台编码集合。
     *
     * @param context 排程上下文
     * @return 续作机台编码集合
     */
    private Set<String> resolveContinuousMachineCodeSet(LhScheduleContext context) {
        List<SkuScheduleDTO> continuousSkuList = context.getContinuousSkuList();
        if (CollectionUtils.isEmpty(continuousSkuList)) {
            return java.util.Collections.emptySet();
        }
        Set<String> machineCodeSet = new HashSet<>(continuousSkuList.size());
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (sku != null && StringUtils.isNotEmpty(sku.getContinuousMachineCode())) {
                machineCodeSet.add(sku.getContinuousMachineCode());
            }
        }
        return machineCodeSet;
    }

    /**
     * 构建已释放续作机台编码集合（窗口无计划/首日无计划/换活字块释放）。
     *
     * @param context 排程上下文
     * @return 已释放续作机台编码集合
     */
    private Set<String> resolveReleasedContinuousMachineCodeSet(LhScheduleContext context) {
        Set<String> releasedSet = new HashSet<>(16);
        if (!CollectionUtils.isEmpty(context.getReleasedContinuousMachineCodeSet())) {
            releasedSet.addAll(context.getReleasedContinuousMachineCodeSet());
        }
        if (!CollectionUtils.isEmpty(context.getFirstDayNoPlanReleasedContinuousMachineCodeSet())) {
            releasedSet.addAll(context.getFirstDayNoPlanReleasedContinuousMachineCodeSet());
        }
        if (!CollectionUtils.isEmpty(context.getTypeBlockReleasedContinuousMachineCodeSet())) {
            releasedSet.addAll(context.getTypeBlockReleasedContinuousMachineCodeSet());
        }
        return releasedSet;
    }

    /**
     * 解析机台续作状态描述，供日志展示。
     *
     * @param machine 机台
     * @param continuousMachineCodeSet 续作机台编码集合
     * @param releasedMachineCodeSet 已释放续作机台编码集合
     * @return 续作状态描述
     */
    private String resolveContinuousStateDesc(MachineScheduleDTO machine, Set<String> continuousMachineCodeSet,
                                              Set<String> releasedMachineCodeSet) {
        if (!continuousMachineCodeSet.contains(machine.getMachineCode())) {
            return "非续作";
        }
        if (releasedMachineCodeSet.contains(machine.getMachineCode())) {
            return "续作释放";
        }
        // 续作排满机台已在筛选阶段剔除，此处保留的续作机台即续作收尾。
        return machine.isEnding() ? "续作收尾" : "续作在产";
    }

    /**
     * 解析机台选中原因。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 选中机台
     * @return 选中原因
     */
    private String resolveMachineSelectReason(LhScheduleContext context, SkuScheduleDTO sku,
                                              MachineScheduleDTO machine) {
        List<String> reasons = new ArrayList<>(4);
        if (resolveSingleControlScore(context, sku, machine) < SINGLE_CONTROL_NORMAL_MACHINE_SCORE) {
            reasons.add("单控拆分优先");
        }
        if (resolveEmbryoMatchScore(context, sku, machine) == 0) {
            reasons.add("同胎胚");
        }
        if (resolveMouldShellMatchScore(context, sku, machine) == 0) {
            reasons.add("同模壳");
        }
        if (resolveSpecMatchScore(sku, machine) == 0) {
            reasons.add("同规格");
        }
        if (resolveCapsuleAffinityScore(context, sku, machine) == 0) {
            reasons.add("胶囊共用");
        }
        if (resolveProSizeMatchScore(sku, machine) == 0) {
            reasons.add("同英寸");
        } else if (resolveInchDistance(sku, machine) < Double.MAX_VALUE) {
            reasons.add("相近英寸");
        }
        if (reasons.isEmpty()) {
            reasons.add("机台编码兜底");
        }
        return String.join("，", reasons);
    }

    /**
     * 解析当前SKU对候选机台类型的偏好原因。
     *
     * @param context 排程上下文
     * @param sku 待排SKU
     * @param machine 候选机台
     * @return 偏好原因
     */
    private String resolveMachinePreferenceReason(LhScheduleContext context, SkuScheduleDTO sku,
                                                  MachineScheduleDTO machine) {
        boolean singleControlMachine = isSingleControlMachine(context, machine.getMachineCode());
        if (isTrialConstructionStage(sku)) {
            if (LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)) {
                return singleControlMachine
                        ? "试制SKU双模在同需开产班次组或回退距离同档时优先使用单控L/R整组"
                        : "试制SKU双模先比较同需开产班次组，无同班次候选时回退生产窗口与距离档";
            }
            return singleControlMachine
                    ? "试制SKU单模只能使用单控机台单边"
                    : "试制SKU单模禁止使用普通机台";
        }
        if (isMassTrialSku(sku)) {
            return singleControlMachine
                    ? "量试SKU在同需开产班次组或回退距离同档时优先使用单控机台"
                    : "量试SKU先比较同需开产班次组，无同班次候选时回退生产窗口与距离档";
        }
        if (isSmallBatchSku(sku)) {
            return singleControlMachine
                    ? "小批量SKU在同需开产班次组或回退距离同档时优先使用单控机台"
                    : "小批量SKU先比较同需开产班次组，无同班次候选时回退生产窗口与距离档";
        }
        return singleControlMachine
                ? "正规SKU同需开产班次组或回退生产窗口组内无更优普通机台时使用单控机台"
                : "正规SKU同需开产班次组或回退生产窗口组内优先使用普通机台";
    }

    /**
     * 统计机台特殊支持能力数量。
     *
     * @param machine 机台
     * @return 能力数量
     */
    private int resolveSpecialSupportCapabilityCount(MachineScheduleDTO machine) {
        int capabilityCount = 0;
        if (LhMachineHardMatchUtil.isSupport195WideBase(machine)) {
            capabilityCount++;
        }
        if (LhMachineHardMatchUtil.isSupport225WideBase(machine)) {
            capabilityCount++;
        }
        if (LhMachineHardMatchUtil.isSupportChipTire(machine)) {
            capabilityCount++;
        }
        return capabilityCount;
    }

    /**
     * 解析机台类型描述。
     *
     * @param machine 机台
     * @return 普通机台/特殊机台
     */
    private String resolveMachineTypeDesc(MachineScheduleDTO machine) {
        return LhMachineHardMatchUtil.isNormalMachine(machine) ? "普通机台" : "特殊机台";
    }

    /**
     * 汇总SKU关联模具的模壳型号，供硬兼容和实际同模壳日志输出。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 模壳型号文本
     */
    private String resolveSkuShellStandardDisplay(LhScheduleContext context, SkuScheduleDTO sku) {
        Set<String> shellStandardSet = resolveSkuMouldShellStandardSet(context, sku);
        return CollectionUtils.isEmpty(shellStandardSet) ? null : StringUtils.join(shellStandardSet, ",");
    }

    /**
     * 解析收尾时间得分，用于 HitLevel 比较（0=无收尾时间靠后，1=有收尾时间优先）。
     */
    private static int resolveEndingTimeScore(MachineScheduleDTO machine) {
        return machine != null && machine.getEstimatedEndTime() != null ? 1 : 0;
    }

    /**
     * 新增选机生产窗口分组上下文。
     *
     * <p>窗口区间是生产门禁命中的班次半开区间，候选可以来自多个不同收尾班次；
     * primaryGroupCount 表示其中能在门禁前完成准备、共同进入第0组的机台数量，
     * requiredProductionShiftCandidateCount 表示 productionStartTime 与物料需开产时间
     * 位于同一班次、需要优先执行既有软排序的候选数量。</p>
     */
    private static class ProductionWindowContext {
        /** SKU 正式生产门禁时间 */
        private final Date productionGateTime;
        /** 生产门禁命中的班次序号 */
        private final int baseShiftIndex;
        /** 生产门禁班次开始时间 */
        private final Date windowStartTime;
        /** 生产门禁班次结束时间 */
        private final Date windowEndTime;
        /** 生产窗口分组前候选数 */
        private final int originalCount;
        /** 最早可开产时间落到排程窗口外的过滤数 */
        private final int filteredCount;
        /** 能在生产门禁前完成准备的第0组候选数 */
        private final int primaryGroupCount;
        /** 理论最早开产时间与物料需开产时间同班次的候选数 */
        private final int requiredProductionShiftCandidateCount;
        /** 正式排序已构建的短生命周期候选画像，供同一次选机日志复用 */
        private final Map<String, CandidateWindowProfile> profileCache;

        private ProductionWindowContext(Date productionGateTime,
                                        Date windowStartTime,
                                        Date windowEndTime,
                                        int baseShiftIndex,
                                        int originalCount,
                                        int filteredCount,
                                        int primaryGroupCount,
                                        int requiredProductionShiftCandidateCount,
                                        Map<String, CandidateWindowProfile> profileCache) {
            this.productionGateTime = productionGateTime;
            this.windowStartTime = windowStartTime;
            this.windowEndTime = windowEndTime;
            this.baseShiftIndex = baseShiftIndex;
            this.originalCount = originalCount;
            this.filteredCount = filteredCount;
            this.primaryGroupCount = primaryGroupCount;
            this.requiredProductionShiftCandidateCount =
                    requiredProductionShiftCandidateCount;
            this.profileCache = Objects.isNull(profileCache)
                    ? Collections.<String, CandidateWindowProfile>emptyMap() : profileCache;
        }

        private static ProductionWindowContext empty(int originalCount,
                                                     Date productionGateTime) {
            return new ProductionWindowContext(
                    productionGateTime, null, null,
                    LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1,
                    originalCount, 0, 0, 0,
                    Collections.<String, CandidateWindowProfile>emptyMap());
        }

        private Date getProductionGateTime() {
            return productionGateTime;
        }

        private int getBaseShiftIndex() {
            return baseShiftIndex;
        }

        private Date getWindowStartTime() {
            return windowStartTime;
        }

        private Date getWindowEndTime() {
            return windowEndTime;
        }

        private int getOriginalCount() {
            return originalCount;
        }

        private int getFilteredCount() {
            return filteredCount;
        }

        private int getPrimaryGroupCount() {
            return primaryGroupCount;
        }

        private int getRequiredProductionShiftCandidateCount() {
            return requiredProductionShiftCandidateCount;
        }

        private boolean hasRequiredProductionShiftCandidates() {
            return requiredProductionShiftCandidateCount > 0;
        }

        private Map<String, CandidateWindowProfile> getProfileCache() {
            return profileCache;
        }
    }

    /**
     * 候选机台生产窗口画像。
     */
    private static class CandidateWindowProfile {
        /** 参考收尾时间 */
        private Date referenceTime;
        /** 精度及胶囊预热约束调整后，用于生产准备时间轴的有效释放参考时间 */
        private Date endingWindowReferenceTime;
        /** 最早可换模时间 */
        private Date switchStartTime;
        /** 最早可换模班次 */
        private int firstSwitchShiftIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        /** 本次换模或换活字块标准耗时，单位小时 */
        private int switchDurationHours;
        /** 完成准备后的理论最早可开产时间 */
        private Date productionStartTime;
        /** SKU 类型门禁与胎胚可供时间共同形成的生产下限 */
        private Date productionGateTime;
        /** 理论最早开产时间是否与物料需开产时间位于同一排程班次 */
        private boolean productionStartInRequiredShift;
        /** 理论开产时间与生产门禁取较晚值后的有效开产时间 */
        private Date effectiveProductionStartTime;
        /** 生产窗口组号；0表示可在门禁前完成准备 */
        private int productionWindowGroupIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        /** 生产门禁所在班次的真实时长，单位分钟 */
        private long gateShiftDurationMinutes = INVALID_DISTANCE_MINUTES;
        /** 第0组有效释放至有效开产的衔接时长，单位分钟 */
        private long productionConnectionMinutes = INVALID_DISTANCE_MINUTES;
        /** 第0组按门禁班次实际时长计算的距离档，从1开始 */
        private int productionDistanceLevel = Integer.MAX_VALUE;
        /** 后续组有效开产相对生产门禁的延迟时长，单位分钟 */
        private long productionDelayMinutes = INVALID_DISTANCE_MINUTES;
        /** 后续组按现有收尾时间容差计算的延迟档，从1开始 */
        private int productionDelayLevel = Integer.MAX_VALUE;
        /** 最早可开产班次 */
        private int firstProductionShiftIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        /** 连续可生产班次数 */
        private int continuousSchedulableShiftCount;
        /** 总可生产班次数 */
        private int totalSchedulableShiftCount;
        /** 可用总产能 */
        private int availableCapacityQty;
        /** 续作释放机台得分，0=普通候选，1=续作释放候选 */
        private int releasedContinuousMachineScore;
        /** 被其他SKU占用得分，0=未占用，1=已占用 */
        private int otherSkuOccupiedScore;
        /** 当天空闲且可首班承接得分，0=当天空闲可首班承接，1=非当天空闲机台 */
        private int todayIdleScore = 1;
        /** 尾部零散产能得分，0=否，1=是 */
        private int tailFragmentScore;
        /** 是否命中晚班不能换模 */
        private boolean hitNoMouldChange;

        private static CandidateWindowProfile empty() {
            return new CandidateWindowProfile();
        }

        private Date getReferenceTime() {
            return referenceTime;
        }

        private void setReferenceTime(Date referenceTime) {
            this.referenceTime = referenceTime;
        }

        private Date getEndingWindowReferenceTime() {
            return endingWindowReferenceTime;
        }

        private void setEndingWindowReferenceTime(Date endingWindowReferenceTime) {
            this.endingWindowReferenceTime = endingWindowReferenceTime;
        }

        private Date getSwitchStartTime() {
            return switchStartTime;
        }

        private void setSwitchStartTime(Date switchStartTime) {
            this.switchStartTime = switchStartTime;
        }

        private int getFirstSwitchShiftIndex() {
            return firstSwitchShiftIndex;
        }

        private void setFirstSwitchShiftIndex(int firstSwitchShiftIndex) {
            this.firstSwitchShiftIndex = firstSwitchShiftIndex;
        }

        private int getSwitchDurationHours() {
            return switchDurationHours;
        }

        private void setSwitchDurationHours(int switchDurationHours) {
            this.switchDurationHours = switchDurationHours;
        }

        private Date getProductionStartTime() {
            return productionStartTime;
        }

        private void setProductionStartTime(Date productionStartTime) {
            this.productionStartTime = productionStartTime;
        }

        private Date getProductionGateTime() {
            return productionGateTime;
        }

        private void setProductionGateTime(Date productionGateTime) {
            this.productionGateTime = productionGateTime;
        }

        private boolean isProductionStartInRequiredShift() {
            return productionStartInRequiredShift;
        }

        private void setProductionStartInRequiredShift(
                boolean productionStartInRequiredShift) {
            this.productionStartInRequiredShift =
                    productionStartInRequiredShift;
        }

        private Date getEffectiveProductionStartTime() {
            return effectiveProductionStartTime;
        }

        private void setEffectiveProductionStartTime(Date effectiveProductionStartTime) {
            this.effectiveProductionStartTime = effectiveProductionStartTime;
        }

        private int getProductionWindowGroupIndex() {
            return productionWindowGroupIndex;
        }

        private void setProductionWindowGroupIndex(int productionWindowGroupIndex) {
            this.productionWindowGroupIndex = productionWindowGroupIndex;
        }

        private long getGateShiftDurationMinutes() {
            return gateShiftDurationMinutes;
        }

        private void setGateShiftDurationMinutes(long gateShiftDurationMinutes) {
            this.gateShiftDurationMinutes = gateShiftDurationMinutes;
        }

        private long getProductionConnectionMinutes() {
            return productionConnectionMinutes;
        }

        private void setProductionConnectionMinutes(long productionConnectionMinutes) {
            this.productionConnectionMinutes = productionConnectionMinutes;
        }

        private int getProductionDistanceLevel() {
            return productionDistanceLevel;
        }

        private void setProductionDistanceLevel(int productionDistanceLevel) {
            this.productionDistanceLevel = productionDistanceLevel;
        }

        private long getProductionDelayMinutes() {
            return productionDelayMinutes;
        }

        private void setProductionDelayMinutes(long productionDelayMinutes) {
            this.productionDelayMinutes = productionDelayMinutes;
        }

        private int getProductionDelayLevel() {
            return productionDelayLevel;
        }

        private void setProductionDelayLevel(int productionDelayLevel) {
            this.productionDelayLevel = productionDelayLevel;
        }

        /**
         * 获取当前生产窗口组真正参与排序的距离层级。
         *
         * @return 第0组返回班次距离档，后续组返回门禁延迟容差档
         */
        private int getProductionProximitySortLevel() {
            return productionWindowGroupIndex == 0
                    ? productionDistanceLevel : productionDelayLevel;
        }

        private int getFirstProductionShiftIndex() {
            return firstProductionShiftIndex;
        }

        private void setFirstProductionShiftIndex(int firstProductionShiftIndex) {
            this.firstProductionShiftIndex = firstProductionShiftIndex;
        }

        private int getContinuousSchedulableShiftCount() {
            return continuousSchedulableShiftCount;
        }

        private void setContinuousSchedulableShiftCount(int continuousSchedulableShiftCount) {
            this.continuousSchedulableShiftCount = continuousSchedulableShiftCount;
        }

        private int getTotalSchedulableShiftCount() {
            return totalSchedulableShiftCount;
        }

        private void setTotalSchedulableShiftCount(int totalSchedulableShiftCount) {
            this.totalSchedulableShiftCount = totalSchedulableShiftCount;
        }

        private int getAvailableCapacityQty() {
            return availableCapacityQty;
        }

        private void setAvailableCapacityQty(int availableCapacityQty) {
            this.availableCapacityQty = availableCapacityQty;
        }

        private int getReleasedContinuousMachineScore() {
            return releasedContinuousMachineScore;
        }

        private void setReleasedContinuousMachineScore(int releasedContinuousMachineScore) {
            this.releasedContinuousMachineScore = releasedContinuousMachineScore;
        }

        private int getOtherSkuOccupiedScore() {
            return otherSkuOccupiedScore;
        }

        private void setOtherSkuOccupiedScore(int otherSkuOccupiedScore) {
            this.otherSkuOccupiedScore = otherSkuOccupiedScore;
        }

        private int getTodayIdleScore() {
            return todayIdleScore;
        }

        private void setTodayIdleScore(int todayIdleScore) {
            this.todayIdleScore = todayIdleScore;
        }

        private int getTailFragmentScore() {
            return tailFragmentScore;
        }

        private void setTailFragmentScore(int tailFragmentScore) {
            this.tailFragmentScore = tailFragmentScore;
        }

        private boolean isHitNoMouldChange() {
            return hitNoMouldChange;
        }

        private void setHitNoMouldChange(boolean hitNoMouldChange) {
            this.hitNoMouldChange = hitNoMouldChange;
        }
    }

    /**
     * 单个有量班次在当前排程窗口内形成的机台占用区间。
     */
    private static class MachineOccupationInterval {
        /** 班次槽位索引。 */
        private final int shiftIndex;
        /** 当前窗口的业务班次名称。 */
        private final String shiftName;
        /** 裁剪到当前八班窗口后的占用开始时间。 */
        private final Date startTime;
        /** 裁剪到当前八班窗口后的占用结束时间。 */
        private final Date endTime;

        /**
         * 创建机台占用区间。
         *
         * @param shiftIndex 班次槽位索引
         * @param shiftName 业务班次名称
         * @param startTime 占用开始时间
         * @param endTime 占用结束时间
         */
        private MachineOccupationInterval(
                int shiftIndex,
                String shiftName,
                Date startTime,
                Date endTime) {
            this.shiftIndex = shiftIndex;
            this.shiftName = shiftName;
            this.startTime = startTime;
            this.endTime = endTime;
        }

        private int getShiftIndex() {
            return shiftIndex;
        }

        private String getShiftName() {
            return shiftName;
        }

        private Date getStartTime() {
            return startTime;
        }

        private Date getEndTime() {
            return endTime;
        }

        /**
         * 构建占用区间去重键。
         *
         * @return 班次、开始时间、结束时间组成的稳定键
         */
        private String resolveUniqueKey() {
            return shiftIndex + "\u0001" + startTime.getTime()
                    + "\u0001" + endTime.getTime();
        }
    }

    /**
     * 同一“物料编码 + 产品状态 + 排程阶段”的机台占用聚合。
     */
    private static class MachineOccupationGroup {
        /** 占用物料编码。 */
        private final String materialCode;
        /** 占用产品状态；允许为空。 */
        private final String productStatus;
        /** 占用结果排程类型，用于区分续作、换活字块和新增换模阶段。 */
        private final String scheduleType;
        /** 使用稳定键去重后的全部占用区间。 */
        private final Map<String, MachineOccupationInterval> intervalMap =
                new LinkedHashMap<String, MachineOccupationInterval>(8);

        /**
         * 创建占用 SKU 聚合。
         *
         * @param materialCode 物料编码
         * @param productStatus 产品状态
         * @param scheduleType 排程类型
         */
        private MachineOccupationGroup(
                String materialCode,
                String productStatus,
                String scheduleType) {
            this.materialCode = materialCode;
            this.productStatus = productStatus;
            this.scheduleType = scheduleType;
        }

        /**
         * 合并并去重占用区间。
         *
         * @param occupationIntervals 待合并区间
         */
        private void addIntervals(
                List<MachineOccupationInterval> occupationIntervals) {
            for (MachineOccupationInterval interval : occupationIntervals) {
                intervalMap.putIfAbsent(interval.resolveUniqueKey(), interval);
            }
        }

        private String getMaterialCode() {
            return materialCode;
        }

        private String getProductStatus() {
            return productStatus;
        }

        private String getScheduleType() {
            return scheduleType;
        }

        private Date getEarliestStartTime() {
            return intervalMap.values().stream()
                    .map(MachineOccupationInterval::getStartTime)
                    .min(Date::compareTo)
                    .orElse(null);
        }

        /**
         * 获取稳定排序后的全部占用区间。
         *
         * @return 开始时间、结束时间、班次索引有序区间
         */
        private List<MachineOccupationInterval> getIntervals() {
            List<MachineOccupationInterval> intervals =
                    new ArrayList<MachineOccupationInterval>(intervalMap.values());
            intervals.sort(
                    Comparator.comparing(
                            MachineOccupationInterval::getStartTime,
                            Comparator.nullsLast(Date::compareTo))
                            .thenComparing(
                                    MachineOccupationInterval::getEndTime,
                                    Comparator.nullsLast(Date::compareTo))
                            .thenComparingInt(
                                    MachineOccupationInterval::getShiftIndex));
            return intervals;
        }
    }

    /**
     * 机台不可用原因枚举。
     */
    private enum MachineAvailabilityReason {
        AVAILABLE,
        SUPPLY_STRUCTURE_MISMATCH,
        DISABLED,
        STOP_TIMEOUT,
        INCH_MISMATCH,
        MOULD_SET_MISMATCH,
        SPECIAL_195_UNSUPPORTED,
        SPECIAL_225_UNSUPPORTED,
        SPECIAL_CHIP_UNSUPPORTED,
        SPECIAL_CATEGORY_UNSUPPORTED,
        CONTINUOUS_STOP_HOLD,
        MOULD_CONFLICT
    }

    /**
     * 候选机台过滤统计。
     */
    private static class MachineFilterTrace {
        /** 机台总数 */
        private final int totalMachineCount;
        /** 不可作业过滤数 */
        private int notAllowedMachineFilteredCount;
        /** 临时故障SKU原机台过滤数 */
        private int temporaryFaultOriginalMachineFilteredCount;
        /** 禁用过滤数 */
        private int disabledCount;
        /** 超时停机过滤数 */
        private int stopTimeoutCount;
        /** 寸口不符过滤数 */
        private int inchMismatchCount;
        /** 模套型号不符过滤数 */
        private int mouldSetMismatchCount;
        /** 不支持19.5寸宽基过滤数 */
        private int special195UnsupportedCount;
        /** 不支持22.5寸宽基过滤数 */
        private int special225UnsupportedCount;
        /** 不支持芯片胎过滤数 */
        private int specialChipUnsupportedCount;
        /** 特殊分类异常过滤数 */
        private int specialCategoryUnsupportedCount;
        /** 模具冲突过滤数 */
        private int mouldConflictCount;
        /** 续作停产保机过滤数 */
        private int continuousStopHoldCount;
        /** 单控/普通机台类型约束过滤数 */
        private int singleControlRuleFilteredCount;
        /** 过滤明细 */
        private final List<String> filteredMachineMessages = new ArrayList<>(8);

        private MachineFilterTrace(int totalMachineCount) {
            this.totalMachineCount = totalMachineCount;
        }

        private void recordFilteredMachine(MachineScheduleDTO machine, String reason) {
            filteredMachineMessages.add(buildMachineMessage(machine, reason));
        }

        private void recordAvailabilityReason(MachineScheduleDTO machine, MachineAvailabilityReason reason) {
            if (MachineAvailabilityReason.DISABLED == reason) {
                disabledCount++;
                recordFilteredMachine(machine, "机台禁用");
            } else if (MachineAvailabilityReason.STOP_TIMEOUT == reason) {
                stopTimeoutCount++;
                recordFilteredMachine(machine, "停机超过阈值");
            } else if (MachineAvailabilityReason.INCH_MISMATCH == reason) {
                inchMismatchCount++;
                recordFilteredMachine(machine, "寸口不匹配");
            } else if (MachineAvailabilityReason.MOULD_SET_MISMATCH == reason) {
                mouldSetMismatchCount++;
                recordFilteredMachine(machine, "模套型号不匹配");
            } else if (MachineAvailabilityReason.SPECIAL_195_UNSUPPORTED == reason) {
                special195UnsupportedCount++;
                recordFilteredMachine(machine, "不支持19.5寸宽基");
            } else if (MachineAvailabilityReason.SPECIAL_225_UNSUPPORTED == reason) {
                special225UnsupportedCount++;
                recordFilteredMachine(machine, "不支持22.5寸宽基");
            } else if (MachineAvailabilityReason.SPECIAL_CHIP_UNSUPPORTED == reason) {
                specialChipUnsupportedCount++;
                recordFilteredMachine(machine, "不支持芯片胎");
            } else if (MachineAvailabilityReason.SPECIAL_CATEGORY_UNSUPPORTED == reason) {
                specialCategoryUnsupportedCount++;
                recordFilteredMachine(machine, "特殊分类不支持");
            } else if (MachineAvailabilityReason.CONTINUOUS_STOP_HOLD == reason) {
                continuousStopHoldCount++;
                recordFilteredMachine(machine, "续作停产保机占用");
            } else if (MachineAvailabilityReason.MOULD_CONFLICT == reason) {
                mouldConflictCount++;
                recordFilteredMachine(machine, "模具占用");
            }
        }

        private int resolveSpecialSupportFilteredCount() {
            return special195UnsupportedCount
                    + special225UnsupportedCount
                    + specialChipUnsupportedCount
                    + specialCategoryUnsupportedCount;
        }

        private String buildMachineMessage(MachineScheduleDTO machine, String reason) {
            StringBuilder builder = new StringBuilder(64);
            builder.append(PriorityTraceLogHelper.safeText(machine.getMachineCode()))
                    .append('[').append(reason).append(']');
            return builder.toString();
        }
    }
}
