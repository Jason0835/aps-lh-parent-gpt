package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.api.enums.ConstructionStageEnum;
import com.zlt.aps.lh.api.enums.UnscheduledReasonEnum;
import com.zlt.aps.lh.component.LightweightLogisticsMatchService;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.IMachineMatchStrategy;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * S4.5 新增排产 Machine-SKU 动态竞争选择器。
 *
 * <p>本选择器只读取当前日期候选池和排程运行态。标准动态竞争按普通提案和目标日跨日
 * 准备提案分桶保留各自最佳结果，不缓存完整 Machine×SKU 矩阵；固定指令和共享顺序
 * 入口继续使用原单提案兼容出口。跨机台阶段先保证普通提案优先于跨日准备提案，再按
 * 历史来源班次、完整适配指标、尺寸组物料同分规则、收尾时间和机台编码选出本轮唯一提案。正式
 * 资源扣减和结果写入仍由现有提交链完成。</p>
 *
 * @author APS
 */
@Component
@Slf4j
public class NewSpecMachineSkuCompetitionService {

    /** 单台机台硬匹配失败，仅代表当前机台不可用 */
    private static final int HARD_MATCH_FAILURE_PRIORITY = 10;
    /** 已通过硬匹配后的只读业务门禁失败 */
    private static final int READ_ONLY_ELIGIBILITY_FAILURE_PRIORITY = 20;
    /** 结构机台上限失败，属于正式时间轴前的最终共享业务门禁 */
    private static final int STRUCTURE_ADMISSION_FAILURE_PRIORITY = 30;

    /** 单个 Machine×SKU 的完整只读准入和真实时间轴预演入口。 */
    @Resource
    private NewSpecCandidateAttemptService candidateAttemptService;
    /** 仅登记已经执行的候选失败证据，不参与Machine-SKU竞争。 */
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;

    /**
     * 按原 SKU 业务顺序为当前机台查找最佳可排 SKU。
     *
     * <p>每个候选必须先通过反向硬匹配、结构准入和真实时间轴，之后先比较历史来源班次，
     * 来源相同再比较完整适配指标；全部同分后55组先比余量再比物料名次，非55组直接比名次。
     * 标准S4.5必须扫描完整日期池；固定指令和辅助入口
     * 仍可在形成可提交的“同胎胚”提案后提前结束。</p>
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @return 当前机台最佳可提交提案；无可排 SKU 时返回 null
     */
    public NewSpecScheduleProposal findBestSkuForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache) {
        return this.findProposalBucketsForMachine(
                context, dayContext, shift, machineResource, orderedPoolDates,
                candidatePoolMap, machineMatch, failedAssignmentKeySet,
                availabilityResolver, actualAvailableTimeMode, pendingSkuIdentitySet,
                candidateScope, roundCache, true).resolvePreferredProposal();
    }

    /**
     * 按指定竞争口径为当前机台查找最佳可排 SKU。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @param standardDynamicCompetition true-标准S4.5完整适配竞争；false-辅助入口保持原竞争口径
     * @return 当前机台最佳可提交提案；无可排 SKU 时返回 null
     */
    public NewSpecScheduleProposal findBestSkuForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition) {
        return this.findBestSkuForMachine(context, dayContext, shift, machineResource, orderedPoolDates,
                candidatePoolMap, machineMatch, failedAssignmentKeySet, availabilityResolver, actualAvailableTimeMode,
                pendingSkuIdentitySet, candidateScope, roundCache, standardDynamicCompetition, false);
    }

    /**
     * 按指定竞争口径为当前机台查找最佳可排 SKU。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @param standardDynamicCompetition true-标准S4.5完整适配竞争；false-辅助入口保持原竞争口径
     * @param logisticsCompetition 是否允许当前作用域的完整提案参加轻量化物流竞争
     * @return 当前机台最佳可提交提案；无可排 SKU 时返回 null
     */
    public NewSpecScheduleProposal findBestSkuForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition,
            boolean logisticsCompetition) {
        if (standardDynamicCompetition) {
            return this.findProposalBucketsForMachine(
                    context, dayContext, shift, machineResource, orderedPoolDates,
                    candidatePoolMap, machineMatch, failedAssignmentKeySet,
                    availabilityResolver, actualAvailableTimeMode, pendingSkuIdentitySet,
                    candidateScope, roundCache, true, logisticsCompetition).resolvePreferredProposal();
        }
        return this.findLegacyBestProposalForMachine(
                context, dayContext, shift, machineResource, orderedPoolDates,
                candidatePoolMap, machineMatch, failedAssignmentKeySet,
                availabilityResolver, actualAvailableTimeMode, pendingSkuIdentitySet,
                candidateScope, roundCache, false);
    }

    /**
     * 按普通/跨日准备双桶扫描当前机台的日期池和候选SKU。
     *
     * <p>普通提案和目标日跨日准备提案分别保留最早合法日期池中的最佳结果。较早日期池
     * 只有跨日提案时，仍会继续扫描后续日期池中的普通提案；普通提案桶内和跨日提案桶内
     * 分别沿用历史来源、完整适配指标等既有比较规则。本方法只保存两个桶的最佳
     * 提案，不保留 Machine×SKU 矩阵。</p>
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @param standardDynamicCompetition true-标准S4.5双桶扫描；false-共享顺序入口双桶诊断
     * @return 普通和跨日准备双桶；无可排 SKU 时两个桶均为空
     */
    public NewSpecMachineProposalBuckets findProposalBucketsForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition) {
        return this.findProposalBucketsForMachine(context, dayContext, shift, machineResource, orderedPoolDates,
                candidatePoolMap, machineMatch, failedAssignmentKeySet, availabilityResolver, actualAvailableTimeMode,
                pendingSkuIdentitySet, candidateScope, roundCache, standardDynamicCompetition, false);
    }

    /**
     * 按普通/跨日准备双桶扫描当前机台的日期池和候选SKU。
     *
     * <p>普通提案和目标日跨日准备提案分别保留最早合法日期池中的最佳结果。较早日期池
     * 只有跨日提案时，仍会继续扫描后续日期池中的普通提案；普通提案桶内和跨日提案桶内
     * 分别沿用历史来源、完整适配指标等既有比较规则。本方法只保存两个桶的最佳
     * 提案，不保留 Machine×SKU 矩阵。</p>
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @param standardDynamicCompetition true-标准S4.5双桶扫描；false-共享顺序入口双桶诊断
     * @param logisticsCompetition 是否允许当前作用域的完整提案参加轻量化物流竞争
     * @return 普通和跨日准备双桶；无可排 SKU 时两个桶均为空
     */
    public NewSpecMachineProposalBuckets findProposalBucketsForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition,
            boolean logisticsCompetition) {
        if (Objects.isNull(context) || Objects.isNull(dayContext) || Objects.isNull(shift)
                || Objects.isNull(machineResource) || CollectionUtils.isEmpty(orderedPoolDates)
                || CollectionUtils.isEmpty(candidatePoolMap) || Objects.isNull(machineMatch)
                || Objects.isNull(availabilityResolver) || Objects.isNull(roundCache)) {
            return NewSpecMachineProposalBuckets.empty();
        }
        Predicate<DailyNewSpecCandidate> effectiveScope = Objects.isNull(candidateScope)
                ? candidate -> true : candidateScope;
        Set<String> normalizedFailureSet = Objects.isNull(failedAssignmentKeySet)
                ? Collections.<String>emptySet() : failedAssignmentKeySet;
        Map<String, NewSpecScheduleProposal> switchExpansionProposals = new LinkedHashMap<>(4);
        // 独立切换已留下S0运行态，并不代表普通新增候选池仍有切换候选。
        // 只按当前池检查，避免历史运行态关闭普通双桶收敛，导致无关SKU重复扫描后续日期池。
        boolean hasSwitchCandidates = StructureSwitchSchedulingPolicy.isEnabled(context)
                && !context.getStructureSwitchRuntimeMap().isEmpty()
                && candidatePoolMap.values().stream().filter(Objects::nonNull).flatMap(List::stream)
                .filter(Objects::nonNull).map(DailyNewSpecCandidate::getSku).filter(Objects::nonNull)
                .anyMatch(sku -> context.getStructureSwitchRuntimeMap().containsKey(sku.getStructureName())
                        && Objects.nonNull(StructureSwitchSchedulingPolicy.resolveSource(context, sku)));
        // 关闭物流时不建立额外容器。启用时每个实际时间层只保留一条物流提案。
        List<NewSpecScheduleProposal> matchedProposals = logisticsCompetition ? new ArrayList<>() : null;
        NewSpecScheduleProposal bestOrdinaryProposal = null;
        NewSpecScheduleProposal bestCrossDayProposal = null;
        for (LocalDate poolDate : orderedPoolDates) {
            List<DailyNewSpecCandidate> poolCandidates = candidatePoolMap.get(poolDate);
            if (CollectionUtils.isEmpty(poolCandidates)) {
                continue;
            }
            NewSpecScheduleProposal ordinaryProposalOfDate = null;
            NewSpecScheduleProposal crossDayProposalOfDate = null;
            for (DailyNewSpecCandidate candidate : poolCandidates) {
                if (!effectiveScope.test(candidate)) {
                    continue;
                }
                String executableFailure = this.resolveExecutableFailure(
                        candidate, pendingSkuIdentitySet);
                if (StringUtils.isNotEmpty(executableFailure)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "CANDIDATE_STATE", executableFailure);
                    continue;
                }
                if (this.rejectCachedReadOnlyEligibility(context, dayContext, shift,
                        machineResource, poolDate, candidate, roundCache)) {
                    continue;
                }
                roundCache.recordEvaluatedPair();
                MachineSkuMatchResult matchResult = machineMatch.matchSkuOnMachine(
                        context, machineResource.getMachine(), candidate.getSku());
                if (!matchResult.isMatched()) {
                    String failureReason = StringUtils.defaultIfEmpty(
                            matchResult.getFailureReason(), "机台与SKU硬匹配失败");
                    this.recordCandidateFailureIfAbsent(candidate, failureReason);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "HARD_MATCH", failureReason);
                    continue;
                }
                if (!this.isDeclaredMachineScopeAllowed(context, matchResult)) {
                    String failureReason = "单控整机声明包含班次8未释放机台";
                    this.recordCandidateFailureIfAbsent(candidate, failureReason);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "MACHINE_SCOPE", failureReason);
                    continue;
                }
                String assignmentKey = NewSpecMachineAssignmentPlan.buildAssignmentKey(
                        matchResult, candidate.getSku(), shift.getShiftIndex());
                if (normalizedFailureSet.contains(assignmentKey)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "FAILED_ASSIGNMENT_CACHE",
                            "当前运行态下该机台、SKU和班次已提交失败");
                    continue;
                }
                String eligibilityFailureReason = candidateAttemptService
                        .resolveReadOnlyEligibilityFailure(context, candidate, matchResult);
                if (StringUtils.isNotEmpty(eligibilityFailureReason)) {
                    roundCache.putReadOnlyFailure(candidate, machineResource.getMachine().getMachineCode(),
                            poolDate, shift.getShiftIndex(), eligibilityFailureReason);
                    roundCache.recordEligibilityRejected();
                    this.recordCandidateBusinessGateFailure(
                            candidate, eligibilityFailureReason,
                            READ_ONLY_ELIGIBILITY_FAILURE_PRIORITY);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "READ_ONLY_ELIGIBILITY",
                            eligibilityFailureReason);
                    continue;
                }
                NewSpecMachineAvailabilityPlan availabilityPlan = availabilityResolver.resolve(
                        context, dayContext, candidate, matchResult.getMachine());
                // 仅复制正式解析结果，不能用无供胚等待探针重新计算审计时间轴。
                StructureSwitchShiftAudit.recordPlan(context, dayContext, shift, candidate,
                        machineResource.getMachine().getMachineCode(), availabilityPlan);
                // 只淘汰当前机台的当前SKU，不改候选池、匹配排序或提交失败缓存。
                if (!this.canMachineSelectSkuByEmbryoAvailableTime(
                        context, dayContext, shift, machineResource, poolDate,
                        candidate, availabilityPlan, roundCache)) {
                    continue;
                }
                if (this.hasRejectedStructureOccupation(
                        availabilityPlan, matchResult, candidate, normalizedFailureSet)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "STRUCTURE_ASSIGNMENT_CACHE",
                            "当前运行态下该机台、SKU的首检或正式生产班次已被结构准入拒绝");
                    continue;
                }
                StructureMachineLimitDecision structureLimitDecision = candidateAttemptService
                        .resolveStructureMachineLimitDecision(
                                context, dayContext, candidate, matchResult,
                                availabilityPlan, poolDate, roundCache);
                if (Objects.nonNull(structureLimitDecision)
                        && structureLimitDecision.isApplicable()
                        && !structureLimitDecision.isAllowed()) {
                    roundCache.recordEligibilityRejected();
                    this.recordCandidateBusinessGateFailure(
                            candidate, structureLimitDecision.getReason(),
                            STRUCTURE_ADMISSION_FAILURE_PRIORITY);
                    if (Objects.nonNull(failedAssignmentKeySet)) {
                        failedAssignmentKeySet.add(NewSpecMachineAssignmentPlan.buildStructureLimitAssignmentKey(
                                matchResult, candidate.getSku(), structureLimitDecision.getFormalTargetShiftIndex()));
                    }
                    candidateAttemptService.logStructureMachineLimitDecision(
                            "PREVIEW_REJECT", structureLimitDecision, candidate);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "STRUCTURE_ADMISSION",
                            structureLimitDecision.getReason());
                    continue;
                }
                NewSpecScheduleProposal proposal = candidateAttemptService.previewWithPlan(
                        context, dayContext, shift, machineResource, poolDate, candidate,
                        matchResult, availabilityPlan, actualAvailableTimeMode,
                        structureLimitDecision);
                if (Objects.isNull(proposal)) {
                    roundCache.recordTimelineRejected();
                    String timelineFailure = this.resolveTimelineFailureReason(
                            shift, candidate, availabilityPlan);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "TIMELINE", timelineFailure);
                    continue;
                }
                if (logisticsCompetition && standardDynamicCompetition && !context.isIsolatedNextShiftPlan()) {
                    LightweightLogisticsMatchService.Match match = LightweightLogisticsMatchService.match(
                            context, machineResource.getPhysicalMachineCode(), candidate.getSku());
                    proposal = proposal.withLogisticsMatch(match);
                }
                this.traceMachineSkuDecision(
                        context, dayContext, shift, machineResource,
                        poolDate, candidate, "PROPOSAL_GENERATED", "已形成完整可执行提案");
                if (this.collectSwitchExpansionProposal(context, proposal, switchExpansionProposals,
                        standardDynamicCompetition)) {
                    continue;
                }
                boolean crossDayPreparation = Objects.nonNull(proposal.getAvailabilityPlan())
                        && proposal.getAvailabilityPlan().isSourceDayCrossDayPreparation();
                if (crossDayPreparation) {
                    if (bestCrossDayProposal == null) {
                        this.retainMachineLogisticsProposal(context, matchedProposals, proposal);
                    }
                    if (crossDayProposalOfDate == null || this.compareCandidateProposal(
                            context, proposal, crossDayProposalOfDate, standardDynamicCompetition) < 0) {
                        crossDayProposalOfDate = proposal;
                    }
                } else {
                    if (bestOrdinaryProposal == null) {
                        this.retainMachineLogisticsProposal(context, matchedProposals, proposal);
                    }
                    if (ordinaryProposalOfDate == null || this.compareCandidateProposal(
                            context, proposal, ordinaryProposalOfDate, standardDynamicCompetition) < 0) {
                        ordinaryProposalOfDate = proposal;
                    }
                }
            }
            // 每个桶分别保留最早存在合法提案的日期池；跨日提案不能阻断普通提案继续扫描。
            if (Objects.isNull(bestOrdinaryProposal)
                    && Objects.nonNull(ordinaryProposalOfDate)) {
                bestOrdinaryProposal = ordinaryProposalOfDate;
            }
            if (Objects.isNull(bestCrossDayProposal)
                    && Objects.nonNull(crossDayProposalOfDate)) {
                bestCrossDayProposal = crossDayProposalOfDate;
            }
            if (switchExpansionProposals.isEmpty()
                    && !hasSwitchCandidates
                    && Objects.nonNull(bestOrdinaryProposal)
                    && Objects.nonNull(bestCrossDayProposal)) {
                break;
            }
        }
        // 组内先选同SKU/同胎胚，组间继续使用原日期池和适配顺序。
        for (NewSpecScheduleProposal proposal : switchExpansionProposals.values()) {
            this.retainMachineLogisticsProposal(context, matchedProposals, proposal);
            if (proposal.getAvailabilityPlan().isSourceDayCrossDayPreparation()) {
                bestCrossDayProposal = this.selectMachineSkuProposal(
                        context, bestCrossDayProposal, proposal, standardDynamicCompetition);
            } else {
                bestOrdinaryProposal = this.selectMachineSkuProposal(
                        context, bestOrdinaryProposal, proposal, standardDynamicCompetition);
            }
        }
        return NewSpecMachineProposalBuckets.of(
                this.preferMachineLogisticsProposal(bestOrdinaryProposal, matchedProposals),
                this.preferMachineLogisticsProposal(bestCrossDayProposal, matchedProposals));
    }

    /**
     * 在已通过硬约束的同次切换S1提案内选择优先SKU，其他提案仍走原流程。
     * @param context 排程上下文
     * @param proposal 合格提案
     * @param proposals 本机当前轮次的切换分组
     * @param standardDynamicCompetition 原排序模式
     * @return 是否由切换组接管
     */
    private boolean collectSwitchExpansionProposal(LhScheduleContext context, NewSpecScheduleProposal proposal,
            Map<String, NewSpecScheduleProposal> proposals, boolean standardDynamicCompetition) {
        return StructureSwitchSchedulingPolicy.collectExpansionProposal(context, proposal, proposals,
                (left, right) -> this.compareCandidateProposal(context, left, right, standardDynamicCompetition));
    }

    /**
     * 固定指令和共享顺序入口使用的原单提案扫描口径。
     *
     * <p>保留日期池首次命中和同胎胚提前返回语义，避免辅助入口及固定指令在本次
     * 普通/跨日双桶改造中被无意改变。</p>
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前机台资源竞争班次
     * @param machineResource 当前机台资源
     * @param orderedPoolDates 有序日期池
     * @param candidatePoolMap 日期候选池
     * @param machineMatch 反向硬匹配策略
     * @param failedAssignmentKeySet 当前运行态下已提交失败组合
     * @param availabilityResolver 真实时间轴解析器
     * @param actualAvailableTimeMode 是否按真实可开产时间归班
     * @param pendingSkuIdentitySet 当前仍待排 SKU 对象身份集合
     * @param candidateScope 当前扫描作用域
     * @param roundCache 当前阶段轻量统计缓存
     * @param standardDynamicCompetition 固定值false；保留参数便于与原入口签名一致
     * @return 当前机台最佳可提交提案；无可排 SKU 时返回 null
     */
    private NewSpecScheduleProposal findLegacyBestProposalForMachine(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            List<LocalDate> orderedPoolDates,
            Map<LocalDate, List<DailyNewSpecCandidate>> candidatePoolMap,
            IMachineMatchStrategy machineMatch,
            Set<String> failedAssignmentKeySet,
            NewSpecMachineAvailabilityResolver availabilityResolver,
            boolean actualAvailableTimeMode,
            Set<SkuScheduleDTO> pendingSkuIdentitySet,
            Predicate<DailyNewSpecCandidate> candidateScope,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition) {
        if (Objects.isNull(context) || Objects.isNull(dayContext) || Objects.isNull(shift)
                || Objects.isNull(machineResource) || CollectionUtils.isEmpty(orderedPoolDates)
                || CollectionUtils.isEmpty(candidatePoolMap) || Objects.isNull(machineMatch)
                || Objects.isNull(availabilityResolver) || Objects.isNull(roundCache)) {
            return null;
        }
        Predicate<DailyNewSpecCandidate> effectiveScope = Objects.isNull(candidateScope)
                ? candidate -> true : candidateScope;
        Set<String> normalizedFailureSet = Objects.isNull(failedAssignmentKeySet)
                ? Collections.<String>emptySet() : failedAssignmentKeySet;
        for (LocalDate poolDate : orderedPoolDates) {
            List<DailyNewSpecCandidate> poolCandidates = candidatePoolMap.get(poolDate);
            if (CollectionUtils.isEmpty(poolCandidates)) {
                continue;
            }
            NewSpecScheduleProposal bestProposal = null;
            Map<String, NewSpecScheduleProposal> expansionProposals = new LinkedHashMap<>(4);
            for (DailyNewSpecCandidate candidate : poolCandidates) {
                if (!effectiveScope.test(candidate)) {
                    continue;
                }
                String executableFailure = this.resolveExecutableFailure(
                        candidate, pendingSkuIdentitySet);
                if (StringUtils.isNotEmpty(executableFailure)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "CANDIDATE_STATE", executableFailure);
                    continue;
                }
                if (this.rejectCachedReadOnlyEligibility(context, dayContext, shift,
                        machineResource, poolDate, candidate, roundCache)) {
                    continue;
                }
                roundCache.recordEvaluatedPair();
                MachineSkuMatchResult matchResult = machineMatch.matchSkuOnMachine(
                        context, machineResource.getMachine(), candidate.getSku());
                if (!matchResult.isMatched()) {
                    String failureReason = StringUtils.defaultIfEmpty(
                            matchResult.getFailureReason(), "机台与SKU硬匹配失败");
                    this.recordCandidateFailureIfAbsent(candidate, failureReason);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "HARD_MATCH", failureReason);
                    continue;
                }
                if (!this.isDeclaredMachineScopeAllowed(context, matchResult)) {
                    String failureReason = "单控整机声明包含班次8未释放机台";
                    this.recordCandidateFailureIfAbsent(candidate, failureReason);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "MACHINE_SCOPE", failureReason);
                    continue;
                }
                String assignmentKey = NewSpecMachineAssignmentPlan.buildAssignmentKey(
                        matchResult, candidate.getSku(), shift.getShiftIndex());
                if (normalizedFailureSet.contains(assignmentKey)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "FAILED_ASSIGNMENT_CACHE",
                            "当前运行态下该机台、SKU和班次已提交失败");
                    continue;
                }
                String eligibilityFailureReason = candidateAttemptService
                        .resolveReadOnlyEligibilityFailure(context, candidate, matchResult);
                if (StringUtils.isNotEmpty(eligibilityFailureReason)) {
                    roundCache.putReadOnlyFailure(candidate, machineResource.getMachine().getMachineCode(),
                            poolDate, shift.getShiftIndex(), eligibilityFailureReason);
                    roundCache.recordEligibilityRejected();
                    this.recordCandidateBusinessGateFailure(
                            candidate, eligibilityFailureReason,
                            READ_ONLY_ELIGIBILITY_FAILURE_PRIORITY);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "READ_ONLY_ELIGIBILITY",
                            eligibilityFailureReason);
                    continue;
                }
                NewSpecMachineAvailabilityPlan availabilityPlan = availabilityResolver.resolve(
                        context, dayContext, candidate, matchResult.getMachine());
                // 兼容原机台顺序入口，复用相同审计口径和已完成的时间轴。
                StructureSwitchShiftAudit.recordPlan(context, dayContext, shift, candidate,
                        machineResource.getMachine().getMachineCode(), availabilityPlan);
                // 只淘汰当前机台的当前SKU，不改候选池、匹配排序或提交失败缓存。
                if (!this.canMachineSelectSkuByEmbryoAvailableTime(
                        context, dayContext, shift, machineResource, poolDate,
                        candidate, availabilityPlan, roundCache)) {
                    continue;
                }
                if (this.hasRejectedStructureOccupation(
                        availabilityPlan, matchResult, candidate, normalizedFailureSet)) {
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "STRUCTURE_ASSIGNMENT_CACHE",
                            "当前运行态下该机台、SKU的首检或正式生产班次已被结构准入拒绝");
                    continue;
                }
                StructureMachineLimitDecision structureLimitDecision = candidateAttemptService
                        .resolveStructureMachineLimitDecision(
                                context, dayContext, candidate, matchResult,
                                availabilityPlan, poolDate, roundCache);
                if (Objects.nonNull(structureLimitDecision)
                        && structureLimitDecision.isApplicable()
                        && !structureLimitDecision.isAllowed()) {
                    roundCache.recordEligibilityRejected();
                    this.recordCandidateBusinessGateFailure(
                            candidate, structureLimitDecision.getReason(),
                            STRUCTURE_ADMISSION_FAILURE_PRIORITY);
                    if (Objects.nonNull(failedAssignmentKeySet)) {
                        failedAssignmentKeySet.add(NewSpecMachineAssignmentPlan.buildStructureLimitAssignmentKey(
                                matchResult, candidate.getSku(), structureLimitDecision.getFormalTargetShiftIndex()));
                    }
                    candidateAttemptService.logStructureMachineLimitDecision(
                            "PREVIEW_REJECT", structureLimitDecision, candidate);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "STRUCTURE_ADMISSION",
                            structureLimitDecision.getReason());
                    continue;
                }
                NewSpecScheduleProposal proposal = candidateAttemptService.previewWithPlan(
                        context, dayContext, shift, machineResource, poolDate, candidate,
                        matchResult, availabilityPlan, actualAvailableTimeMode,
                        structureLimitDecision);
                if (Objects.isNull(proposal)) {
                    roundCache.recordTimelineRejected();
                    String timelineFailure = this.resolveTimelineFailureReason(
                            shift, candidate, availabilityPlan);
                    this.traceMachineSkuDecision(
                            context, dayContext, shift, machineResource,
                            poolDate, candidate, "TIMELINE", timelineFailure);
                    continue;
                }
                this.traceMachineSkuDecision(
                        context, dayContext, shift, machineResource,
                        poolDate, candidate, "PROPOSAL_GENERATED", "已形成完整可执行提案");
                if (this.collectSwitchExpansionProposal(context, proposal, expansionProposals, standardDynamicCompetition)) {
                    continue;
                }
                if (Objects.isNull(bestProposal)
                        || this.compareCandidateProposal(
                        context, proposal, bestProposal, standardDynamicCompetition) < 0) {
                    bestProposal = proposal;
                }
                if (MachineSkuMatchLevel.SAME_EMBRYO
                        == proposal.getMatchResult().getMatchLevel()
                        && !standardDynamicCompetition) {
                    return proposal;
                }
            }
            for (NewSpecScheduleProposal proposal : expansionProposals.values()) {
                if (Objects.isNull(bestProposal)
                        || this.compareCandidateProposal(context, proposal, bestProposal, standardDynamicCompetition) < 0) {
                    bestProposal = proposal;
                }
            }
            if (Objects.nonNull(bestProposal)) {
                // 只有当前更早日期池不存在可排提案时，才允许进入后续日期池。
                return bestProposal;
            }
        }
        return null;
    }

    /**
     * 从每台机台的最佳提案中选出当前轮唯一胜出组合。
     *
     * <p>先按声明范围合并重复物理机台，仅在纯单控组存在合法试制/量试提案时保留组内候选优先；
     * 标准作用域内先让普通提案优先于目标日跨日准备提案，再比较历史来源班次和完整适配指标；
     * 全部同分后55组先比余量再比物料名次，非55组直接比名次，最后沿用收尾时间、机台编码。</p>
     *
     * @param context 排程上下文
     * @param machineBestProposalList 每台机台当前最佳提案
     * @param roundCache 当前阶段轻量统计缓存
     * @return 当前轮唯一胜出提案；无提案时返回 null
     */
    public NewSpecScheduleProposal selectRoundWinner(
            LhScheduleContext context,
            List<NewSpecScheduleProposal> machineBestProposalList,
            NewSpecProposalRoundCache roundCache) {
        return this.selectRoundWinner(
                context, machineBestProposalList, roundCache, true);
    }

    /**
     * 从每台机台最佳提案中按指定竞争口径选择当前轮唯一组合。
     *
     * @param context 排程上下文
     * @param machineBestProposalList 每台机台当前最佳提案
     * @param roundCache 当前阶段轻量缓存
     * @param standardDynamicCompetition true-标准S4.5完整适配竞争；false-固定指令保持原口径
     * @return 当前轮唯一胜出提案；无提案时返回 null
     */
    public NewSpecScheduleProposal selectRoundWinner(
            LhScheduleContext context,
            List<NewSpecScheduleProposal> machineBestProposalList,
            NewSpecProposalRoundCache roundCache,
            boolean standardDynamicCompetition) {
        if (CollectionUtils.isEmpty(machineBestProposalList)) {
            return null;
        }
        List<NewSpecScheduleProposal> resourceProposalList =
                this.retainBestProposalPerMachineResource(
                        context, StructureSwitchSchedulingPolicy.retainExpansionPriority(context, machineBestProposalList),
                        standardDynamicCompetition);
        if (Objects.nonNull(roundCache)) {
            roundCache.recordRetainedBestProposalCount(resourceProposalList.size());
        }
        // 仅保留单控组内部的试制/量试候选优先，禁止旧筛选规则从混合提案中剔除普通机台。
        boolean singleControlGroup = resourceProposalList.stream()
                .allMatch(proposal -> LhSingleControlMachineUtil.isConfiguredSingleControlMachine(
                        context, proposal.getMatchResult().getMachine().getMachineCode()));
        boolean hasSingleControlTrialProposal = singleControlGroup && resourceProposalList.stream()
                .anyMatch(proposal -> this.isSingleControlTrialOrMassTrialProposal(
                        context, proposal));
        List<NewSpecScheduleProposal> competitionProposalList = hasSingleControlTrialProposal
                ? new ArrayList<NewSpecScheduleProposal>(resourceProposalList.size())
                : resourceProposalList;
        if (hasSingleControlTrialProposal) {
            for (NewSpecScheduleProposal proposal : resourceProposalList) {
                if (this.isSingleControlTrialOrMassTrialProposal(context, proposal)) {
                    competitionProposalList.add(proposal);
                }
            }
        }
        Map<SkuScheduleDTO, NewSpecScheduleProposal> skuWinnerMap =
                new IdentityHashMap<SkuScheduleDTO, NewSpecScheduleProposal>(
                        Math.max(4, competitionProposalList.size() * 2));
        for (NewSpecScheduleProposal proposal : competitionProposalList) {
            SkuScheduleDTO sku = proposal.getCandidate().getSku();
            NewSpecScheduleProposal currentWinner = skuWinnerMap.get(sku);
            if (Objects.isNull(currentWinner)
                    || this.compareProposal(
                    context, proposal, currentWinner, standardDynamicCompetition) < 0) {
                skuWinnerMap.put(sku, proposal);
            }
        }
        return skuWinnerMap.values().stream()
                .min((left, right) -> this.compareProposal(
                        context, left, right, standardDynamicCompetition))
                .orElse(null);
    }

    /**
     * 在本组原胜者的来源日期、班次、开产桶和历史优先层内优先物流名次。
     *
     * @param context 标准新增排产上下文
     * @param proposals 当前同一机台组内通过完整预演的提案
     * @param roundCache 本轮竞争统计
     * @return 唯一胜者，无可行提案时返回空
     */
    public NewSpecScheduleProposal selectLogisticsRoundWinner(LhScheduleContext context,
            List<NewSpecScheduleProposal> proposals, NewSpecProposalRoundCache roundCache) {
        if (CollectionUtils.isEmpty(proposals)
                || proposals.stream().noneMatch(proposal -> proposal.getLogisticsMatch() != null)) {
            return this.selectRoundWinner(context, proposals, roundCache);
        }
        List<NewSpecScheduleProposal> originalProposals = new ArrayList<>(proposals.size());
        for (NewSpecScheduleProposal proposal : proposals) {
            originalProposals.add(proposal.getOriginalProposal());
        }
        NewSpecScheduleProposal anchor = this.selectRoundWinner(context, originalProposals, roundCache);
        return anchor == null ? null
                : this.selectLogisticsWithinScope(context, anchor, proposals, false, proposal -> true);
    }

    /**
     * 在首组原胜者的业务层内选择当前尺寸组物流名次最高的提案。
     *
     * @param context 标准新增排产上下文
     * @param winner 同组原胜者或先前尺寸组的当前胜者
     * @param proposals 当前尺寸组完整可行的机台提案
     * @param requireBetterRank 跨尺寸替换时要求名次严格优于当前胜者
     * @param machineScope 允许竞争的机台范围，跨尺寸时继续保护原专供层
     * @return 满足优先条件的物流胜者，无改善时沿用当前结果
     */
    NewSpecScheduleProposal selectLogisticsWithinScope(LhScheduleContext context, NewSpecScheduleProposal winner,
            List<NewSpecScheduleProposal> proposals, boolean requireBetterRank,
            Predicate<NewSpecScheduleProposal> machineScope) {
        NewSpecScheduleProposal anchor = winner.getOriginalProposal();
        List<NewSpecScheduleProposal> priorityProposals = new ArrayList<>();
        int incumbentRank = winner.getLogisticsRank();
        int bestRank = incumbentRank;
        boolean protectTrial = this.isSingleControlTrialOrMassTrialProposal(context, anchor);
        // 先保留切换S1业务等级，再锁定原胜者的所有时间层，避免引入非传递的条件比较器。
        List<NewSpecScheduleProposal> expansionScope = proposals;
        if (!context.getStructureSwitchRuntimeMap().isEmpty()) {
            // 后组的低级S1候选不能替换先前组的同结构高级候选；原候选也要进入等级判断。
            expansionScope = new ArrayList<>(proposals);
            expansionScope.add(anchor);
            for (NewSpecScheduleProposal proposal : proposals) {
                if (proposal.getOriginalProposal() != proposal) {
                    expansionScope.add(proposal.getOriginalProposal());
                }
            }
            expansionScope = StructureSwitchSchedulingPolicy.retainExpansionPriority(context, expansionScope);
        }
        for (NewSpecScheduleProposal proposal : expansionScope) {
            int rank = proposal.getLogisticsRank();
            if (rank == Integer.MAX_VALUE || rank > bestRank || (requireBetterRank && rank >= incumbentRank)
                    || !machineScope.test(proposal) || !this.isSameLogisticsScope(anchor, proposal)
                    || (protectTrial && !this.isSingleControlTrialOrMassTrialProposal(context, proposal))) {
                continue;
            }
            if (rank < bestRank) {
                priorityProposals.clear();
                bestRank = rank;
            }
            priorityProposals.add(proposal);
        }
        // 同一名次继续原有物理资源去重、SKU身份竞争和收尾决胜；跨尺寸时同名次不抢占先到的组。
        return priorityProposals.isEmpty() ? winner
                : this.selectRoundWinner(context, priorityProposals, null).withOriginalProposal(anchor);
    }

    /**
     * 每个物理机台资源只保留一个最佳提案，避免正规单控 L/R 重复形成整机提案。
     *
     * @param context 排程上下文
     * @param proposalList 原始机台最佳提案
     * @param standardDynamicCompetition 是否启用标准尺寸组完整适配竞争
     * @return 物理资源去重后的提案
     */
    private List<NewSpecScheduleProposal> retainBestProposalPerMachineResource(
            LhScheduleContext context,
            List<NewSpecScheduleProposal> proposalList,
            boolean standardDynamicCompetition) {
        Map<String, NewSpecScheduleProposal> resourceProposalMap =
                new LinkedHashMap<String, NewSpecScheduleProposal>(
                        Math.max(4, proposalList.size() * 2));
        for (NewSpecScheduleProposal proposal : proposalList) {
            if (Objects.isNull(proposal) || Objects.isNull(proposal.getMatchResult())
                    || Objects.isNull(proposal.getMatchResult().getMachine())) {
                continue;
            }
            String resourceKey = this.resolveMachineResourceKey(proposal.getMatchResult());
            NewSpecScheduleProposal currentProposal = resourceProposalMap.get(resourceKey);
            if (Objects.isNull(currentProposal)
                    || this.compareProposal(
                    context, proposal, currentProposal,
                    standardDynamicCompetition) < 0) {
                resourceProposalMap.put(resourceKey, proposal);
            }
        }
        return new ArrayList<NewSpecScheduleProposal>(resourceProposalMap.values());
    }

    /**
     * 解析提案占用的机台资源键。
     *
     * @param matchResult 反向匹配结果
     * @return 单边运行态编码或 L/R 整机物理编码
     */
    private String resolveMachineResourceKey(MachineSkuMatchResult matchResult) {
        MachineScheduleDTO machine = matchResult.getMachine();
        if (matchResult.getDeclaredMachineCodes().size() > 1) {
            return StringUtils.defaultString(
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                            machine.getMachineCode()));
        }
        return StringUtils.defaultString(machine.getMachineCode());
    }

    /**
     * 判断提案是否命中“单控机台 + 试制/量试 SKU”优先作用域。
     *
     * @param context 排程上下文
     * @param proposal 当前机台最佳提案
     * @return true-命中单控试制/量试优先；false-未命中
     */
    private boolean isSingleControlTrialOrMassTrialProposal(
            LhScheduleContext context,
            NewSpecScheduleProposal proposal) {
        if (Objects.isNull(proposal) || Objects.isNull(proposal.getCandidate())
                || Objects.isNull(proposal.getCandidate().getSku())
                || Objects.isNull(proposal.getMatchResult())
                || Objects.isNull(proposal.getMatchResult().getMachine())) {
            return false;
        }
        SkuScheduleDTO sku = proposal.getCandidate().getSku();
        boolean trialOrMassTrial = StringUtils.equals(
                ConstructionStageEnum.TRIAL.getCode(), sku.getConstructionStage())
                || StringUtils.equals(
                ConstructionStageEnum.MASS_TRIAL.getCode(), sku.getConstructionStage());
        return trialOrMassTrial && LhSingleControlMachineUtil.isConfiguredSingleControlMachine(
                context, proposal.getMatchResult().getMachine().getMachineCode());
    }

    /**
     * 比较两个可提交提案的跨机台优先级。
     *
     * @param context 排程上下文
     * @param left 左提案
     * @param right 右提案
     * @param standardDynamicCompetition 是否启用标准动态竞争；固定指令保持原规则
     * @return 负数表示左提案优先，正数表示右提案优先
     */
    private int compareProposal(LhScheduleContext context,
                                NewSpecScheduleProposal left,
                                NewSpecScheduleProposal right,
                                boolean standardDynamicCompetition) {
        // 组内最终决胜复用机台内完整比较链，避免两层规则再次产生差异。
        int compareResult = this.compareCandidateProposal(
                context, left, right, standardDynamicCompetition);
        if (compareResult != 0) {
            return compareResult;
        }
        Date leftEndingTime = this.resolveCompetitionEndingTime(
                context, left.getMatchResult());
        Date rightEndingTime = this.resolveCompetitionEndingTime(
                context, right.getMatchResult());
        compareResult = Comparator.nullsLast(Date::compareTo)
                .compare(leftEndingTime, rightEndingTime);
        if (compareResult != 0) {
            return compareResult;
        }
        return Comparator.nullsLast(String::compareTo).compare(
                left.getMatchResult().getMachine().getMachineCode(),
                right.getMatchResult().getMachine().getMachineCode());
    }

    /**
     * 将已完成切换组内筛选的候选按最早日期与原软匹配顺序并回桶内。
     *
     * @param context 排程上下文
     * @param previous 原桶内胜者
     * @param candidate 已通过组内筛选的候选
     * @param standardDynamicCompetition 是否使用标准动态比较链
     * @return 原规则胜者
     */
    private NewSpecScheduleProposal selectMachineSkuProposal(LhScheduleContext context,
            NewSpecScheduleProposal previous, NewSpecScheduleProposal candidate, boolean standardDynamicCompetition) {
        if (previous == null) {
            return candidate;
        }
        int dateComparison = candidate.getPoolDate().compareTo(previous.getPoolDate());
        if (dateComparison != 0) {
            return dateComparison < 0 ? candidate : previous;
        }
        return this.compareCandidateProposal(context, candidate, previous, standardDynamicCompetition) < 0
                ? candidate : previous;
    }

    /**
     * 保留每个实际开产时间层的最佳物流候选，避免原胜者随扫描改变班次时漏掉已试排的候选。
     *
     * @param context 排程上下文
     * @param matches 本机本轮的物流提案，关闭规则时为空
     * @param proposal 完成全部硬约束和结构切换分组筛选的提案
     */
    private void retainMachineLogisticsProposal(LhScheduleContext context, List<NewSpecScheduleProposal> matches,
            NewSpecScheduleProposal proposal) {
        if (matches == null || proposal.getLogisticsMatch() == null) {
            return;
        }
        for (int index = 0; index < matches.size(); index++) {
            NewSpecScheduleProposal previous = matches.get(index);
            if (this.isSameLogisticsScope(previous, proposal)) {
                // 同台设备的物流名次相同，其余指标继续沿用该机原软匹配链。
                if (this.compareCandidateProposal(context, proposal, previous, true) < 0) {
                    matches.set(index, proposal);
                }
                return;
            }
        }
        matches.add(proposal);
    }

    /**
     * 按原胜者的实际时间层取得本机物流优选，并向跨机比较传递原胜者。
     *
     * @param anchor 本机原规则选出的桶内胜者
     * @param matches 各时间层已保留的物流提案
     * @return 最终同层提案，无命中时返回原胜者
     */
    private NewSpecScheduleProposal preferMachineLogisticsProposal(NewSpecScheduleProposal anchor,
            List<NewSpecScheduleProposal> matches) {
        if (anchor != null && matches != null) {
            for (NewSpecScheduleProposal proposal : matches) {
                if (this.isSameLogisticsScope(anchor, proposal)) {
                    return proposal.withOriginalProposal(anchor);
                }
            }
        }
        return anchor;
    }

    /**
     * 检查来源日期池、资源班次、实际生产占用与开产班次、开产桶和历史优先层是否相同。
     *
     * @param anchor 当前竞争作用域的原顺序胜者
     * @param candidate 拟优先选择的同层物流提案
     * @return 已有业务层级全部相同时返回真
     */
    private boolean isSameLogisticsScope(NewSpecScheduleProposal anchor, NewSpecScheduleProposal candidate) {
        return Objects.equals(anchor.getPoolDate(), candidate.getPoolDate())
                && Objects.equals(anchor.getAssignmentPlan().getTargetShiftIndex(),
                        candidate.getAssignmentPlan().getTargetShiftIndex())
                && Objects.equals(this.shiftIndex(anchor.getAvailabilityPlan().getProductionOccupationShift()),
                        this.shiftIndex(candidate.getAvailabilityPlan().getProductionOccupationShift()))
                && Objects.equals(this.shiftIndex(anchor.getAvailabilityPlan().getFormalTargetShift()),
                        this.shiftIndex(candidate.getAvailabilityPlan().getFormalTargetShift()))
                && this.compareSourceDayCrossDayPreparation(anchor, candidate, true) == 0
                && this.compareHistoricalSourceShift(anchor, candidate) == 0;
    }

    /**
     * 读取真实时间轴班次的窗口索引。
     *
     * @param shift 已冻结的占用或正式开产班次
     * @return 窗口班次索引，缺少该班次时为空
     */
    private Integer shiftIndex(LhShiftConfigVO shift) {
        return shift == null ? null : shift.getShiftIndex();
    }

    /**
     * 比较同一机台上的两个可排 SKU 提案。
     *
     * <p>标准S4.5先让普通提案优先于目标日跨日准备提案，再比较历史来源班次和
     * 完整适配指标。全部同分时55组先比本轮硫化余量再比物料名次，非55组直接比物料名次。</p>
     *
     * @param context 排程上下文，用于记录并列决胜证据
     * @param left 左提案
     * @param right 右提案
     * @param standardDynamicCompetition 是否启用标准动态竞争；固定指令保持原规则
     * @return 负数表示左提案优先，正数表示右提案优先
     */
    private int compareCandidateProposal(LhScheduleContext context,
                                         NewSpecScheduleProposal left,
                                         NewSpecScheduleProposal right,
                                         boolean standardDynamicCompetition) {
        int crossDayCompareResult = this.compareSourceDayCrossDayPreparation(
                left, right, standardDynamicCompetition);
        if (crossDayCompareResult != 0) {
            return crossDayCompareResult;
        }
        int historySourceCompareResult = this.compareHistoricalSourceShift(left, right);
        if (historySourceCompareResult != 0) {
            return historySourceCompareResult;
        }
        int isolatedGapCompare = this.compareIsolatedNextShiftGap(
                context, left, right, standardDynamicCompetition);
        if (isolatedGapCompare != 0) {
            return isolatedGapCompare;
        }
        int matchCompareResult = this.compareMatch(
                context, left.getMatchResult(), right.getMatchResult(), standardDynamicCompetition);
        if (matchCompareResult != 0) {
            return matchCompareResult;
        }
        // 完整适配优先于余量和名次；全部指标相同后才进入尺寸组同分规则。
        return this.compareSkuTie(context, left, right, standardDynamicCompetition);
    }

    /**
     * 完整适配相同时，55组先比硫化余量再比物料名次，非55组直接比物料名次。
     *
     * @param context 排程上下文，用于记录本轮并列决胜证据
     * @param left 左提案
     * @param right 右提案
     * @param standardDynamicCompetition 是否为标准动态竞争；固定指令和共享顺序入口不改序
     * @return 负数表示左侧优先；全部相同或不适用时返回0，由调用方继续原兜底规则
     */
    private int compareSkuTie(LhScheduleContext context,
                              NewSpecScheduleProposal left,
                              NewSpecScheduleProposal right,
                              boolean standardDynamicCompetition) {
        if (!standardDynamicCompetition || context.isIsolatedNextShiftPlan()) {
            return 0;
        }
        // 调用者已按尺寸分组；只有当前55组允许用余量决胜，其他组直接比较物料名次。
        int compareResult = 0;
        boolean fiftyFiveGroup = left.isFiftyFiveDimension() && right.isFiftyFiveDimension();
        if (fiftyFiveGroup) {
            compareResult = Integer.compare(
                    right.getCompetitionSurplusQty(), left.getCompetitionSurplusQty());
        }
        String decisionReason = "硫化余量降序";
        if (compareResult == 0) {
            int leftRank = left.getCompetitionSortRank();
            int rightRank = right.getCompetitionSortRank();
            // 与日期池既有全局顺序一致：正数名次优先，均未排名时保持原相对顺序。
            compareResult = leftRank > 0 && rightRank > 0
                    ? Integer.compare(leftRank, rightRank)
                    : Boolean.compare(rightRank > 0, leftRank > 0);
            decisionReason = "既有SKU排序优先级";
        }
        if (compareResult != 0 && log.isDebugEnabled()) {
            log.debug("尺寸组完整适配并列决胜, batchNo: {}, poolDate: {}, fiftyFiveGroup: {}, "
                            + "leftMachine: {}, leftSku: {}, leftSurplusQty: {}, leftSortRank: {}, "
                            + "rightMachine: {}, rightSku: {}, rightSurplusQty: {}, rightSortRank: {}, "
                            + "decisionReason: {}, winnerSku: {}",
                    context.getBatchNo(), left.getPoolDate(), fiftyFiveGroup,
                    left.getMatchResult().getMachine().getMachineCode(),
                    left.getCandidate().getSkuKey(), left.getCompetitionSurplusQty(),
                    left.getCompetitionSortRank(),
                    right.getMatchResult().getMachine().getMachineCode(),
                    right.getCandidate().getSkuKey(), right.getCompetitionSurplusQty(),
                    right.getCompetitionSortRank(), decisionReason,
                    compareResult < 0 ? left.getCandidate().getSkuKey() : right.getCandidate().getSkuKey());
        }
        return compareResult;
    }

    /**
     * 比较普通提案和目标日跨日准备提案。
     *
     * <p>标准动态竞争和单控试制/量试优先必须让当前业务日普通可开产提案优先；
     * 跨日准备只是资源空闲优化，不能抢占普通提案。固定指令保持原独立语义，不参与本层改序。</p>
     *
     * @param left 左提案
     * @param right 右提案
     * @param standardDynamicCompetition 是否启用标准动态/单控优先口径
     * @return 负数表示左提案优先，正数表示右提案优先，0表示该层不区分
     */
    private int compareSourceDayCrossDayPreparation(NewSpecScheduleProposal left,
                                                    NewSpecScheduleProposal right,
                                                    boolean standardDynamicCompetition) {
        if (!standardDynamicCompetition) {
            return 0;
        }
        boolean leftNormalProposal = Objects.isNull(left.getAvailabilityPlan())
                || !left.getAvailabilityPlan().isSourceDayCrossDayPreparation();
        boolean rightNormalProposal = Objects.isNull(right.getAvailabilityPlan())
                || !right.getAvailabilityPlan().isSourceDayCrossDayPreparation();
        return Boolean.compare(rightNormalProposal, leftNormalProposal);
    }

    /**
     * 比较标准S4.5提案的历史来源班次。
     *
     * <p>历史机台整体优先于当前资源班次原有机台；两台历史机台按来源班次绝对开始时间
     * 升序比较。来源相同后返回相等，继续执行完整适配指标和收尾时间等既有规则。</p>
     *
     * @param left 左提案
     * @param right 右提案
     * @return 负数表示左提案来源更早，正数表示右提案来源更早，0表示来源层级相同
     */
    private int compareHistoricalSourceShift(NewSpecScheduleProposal left,
                                             NewSpecScheduleProposal right) {
        return HistoricalResidualCapacityInfo.compareSourcePriority(
                this.resolveHistoricalResidualCapacityInfo(left), this.resolveHistoricalResidualCapacityInfo(right));
    }

    /**
     * 读取提案冻结的历史剩余产能画像。
     *
     * @param proposal 待比较提案
     * @return 历史剩余产能画像；当前班次原有机台返回null
     */
    private HistoricalResidualCapacityInfo resolveHistoricalResidualCapacityInfo(
            NewSpecScheduleProposal proposal) {
        if (Objects.isNull(proposal) || Objects.isNull(proposal.getAvailabilityPlan())) {
            return null;
        }
        return proposal.getAvailabilityPlan().getHistoricalResidualCapacityInfo();
    }

    /**
     * 保留独立班次9的原缺口排序，标准八班尺寸组不参与此比较。
     *
     * @param context 排程上下文，用于识别独立后置计划
     * @param left 左侧完整提案
     * @param right 右侧完整提案
     * @param standardDynamicCompetition 是否为动态竞争，固定指令始终保持原规则
     * @return 仅班次9动态竞争按缺口降序，其余入口返回0
     */
    private int compareIsolatedNextShiftGap(LhScheduleContext context,
                                            NewSpecScheduleProposal left,
                                            NewSpecScheduleProposal right,
                                            boolean standardDynamicCompetition) {
        if (!standardDynamicCompetition || !context.isIsolatedNextShiftPlan()) {
            return 0;
        }
        return Integer.compare(Math.max(0, right.getCandidate().getRemainingMachineCount()),
                Math.max(0, left.getCandidate().getRemainingMachineCount()));
    }

    /**
     * 获取机台竞争使用的真实收尾时间。
     *
     * <p>普通机台和单控单边读取代表机台收尾时间；正规单控整机声明 L/R 两侧时，
     * 必须取两侧较晚时间，避免较早释放侧代表整机提前抢占 SKU。</p>
     *
     * @param context 排程上下文
     * @param matchResult 反向匹配结果
     * @return 当前物理资源竞争收尾时间
     */
    public Date resolveCompetitionEndingTime(LhScheduleContext context,
                                             MachineSkuMatchResult matchResult) {
        if (Objects.isNull(matchResult) || Objects.isNull(matchResult.getMachine())) {
            return null;
        }
        if (matchResult.getDeclaredMachineCodes().size() <= 1
                || Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return matchResult.getMachine().getEstimatedEndTime();
        }
        Date latestEndingTime = null;
        for (String machineCode : matchResult.getDeclaredMachineCodes()) {
            MachineScheduleDTO declaredMachine = context.getMachineScheduleMap().get(machineCode);
            Date endingTime = Objects.isNull(declaredMachine)
                    ? null : declaredMachine.getEstimatedEndTime();
            if (Objects.nonNull(endingTime)
                    && (Objects.isNull(latestEndingTime)
                    || endingTime.after(latestEndingTime))) {
                latestEndingTime = endingTime;
            }
        }
        return Objects.nonNull(latestEndingTime)
                ? latestEndingTime : matchResult.getMachine().getEstimatedEndTime();
    }

    /**
     * 标准尺寸组比较完整适配；固定及辅助入口保留最高匹配等级口径。
     *
     * @param context 排程上下文，仅用于关联调试日志
     * @param left 左匹配结果，标准入口由真实匹配链携带完整快照
     * @param right 右匹配结果，标准入口由真实匹配链携带完整快照
     * @param standardDynamicCompetition 是否为标准动态竞争
     * @return 负数表示左侧更适配
     */
    private int compareMatch(LhScheduleContext context,
                             MachineSkuMatchResult left, MachineSkuMatchResult right,
                             boolean standardDynamicCompetition) {
        if (standardDynamicCompetition && !context.isIsolatedNextShiftPlan()) {
            // 只消费本轮冻结快照，不重新预分配模具或读取变化中的运行态。
            MachinePriorityMetricSnapshot leftMetric = left.getPriorityMetricSnapshot();
            MachinePriorityMetricSnapshot rightMetric = right.getPriorityMetricSnapshot();
            int comparison = MachinePriorityMetricSnapshot.compareSoftMatch(leftMetric, rightMetric);
            // 热路径默认不构造字符串、装箱参数和日志数组，避免大候选池产生额外分配压力。
            if (log.isDebugEnabled()) {
                log.debug("尺寸组完整适配比较, batchNo: {}, leftMachine: {}, leftSku: {}, leftStatus: {}, "
                                + "leftMetrics: {}, rightMachine: {}, rightSku: {}, rightStatus: {}, "
                                + "rightMetrics: {}, decisionDimension: {}, comparison: {}, gapUsedForRanking: false",
                        context.getBatchNo(), left.getMachine().getMachineCode(),
                        left.getSku().getMaterialCode(), left.getSku().getProductStatus(), leftMetric.describeSoftMatch(),
                        right.getMachine().getMachineCode(), right.getSku().getMaterialCode(),
                        right.getSku().getProductStatus(), rightMetric.describeSoftMatch(),
                        leftMetric.resolveSoftMatchDecisionDimension(rightMetric), comparison);
            }
            return comparison;
        }
        return this.compareMatchLevel(left, right);
    }

    /**
     * 比较两个 Machine-SKU 组合的匹配等级。
     *
     * @param left 左匹配结果
     * @param right 右匹配结果
     * @return 负数表示左侧匹配等级更高，正数表示右侧更高
     */
    private int compareMatchLevel(MachineSkuMatchResult left,
                                  MachineSkuMatchResult right) {
        int leftPriority = Objects.isNull(left.getMatchLevel())
                ? Integer.MAX_VALUE : left.getMatchLevel().getPriority();
        int rightPriority = Objects.isNull(right.getMatchLevel())
                ? Integer.MAX_VALUE : right.getMatchLevel().getPriority();
        return Integer.compare(leftPriority, rightPriority);
    }

    /**
     * 校验单控整机声明的全部运行态机台均位于本次资源作用域。
     * <p>原S4.5作用域为空时保持现有全部机台语义；班次9独立上下文仅允许班次8真实释放机台，
     * 防止代表侧已释放、配对侧仍在产时把整机提前纳入。</p>
     *
     * @param context 排程上下文
     * @param matchResult 反向机台匹配结果
     * @return true-声明范围允许；false-至少一台不在当前作用域
     */
    private boolean isDeclaredMachineScopeAllowed(
            LhScheduleContext context,
            MachineSkuMatchResult matchResult) {
        if (Objects.isNull(context) || Objects.isNull(matchResult)
                || CollectionUtils.isEmpty(context.getNewSpecMachineResourceScopeCodeSet())) {
            return true;
        }
        return context.getNewSpecMachineResourceScopeCodeSet()
                .containsAll(matchResult.getDeclaredMachineCodes());
    }

    /**
     * 复用同一资源版本的只读拒绝原因，避免其他组合失败回滚后再次硬匹配同一已拒绝候选。
     *
     * @param context 当前排程上下文
     * @param dayContext 当前业务日阶段
     * @param shift 当前资源竞争班次
     * @param machineResource 被扫描的机台资源
     * @param poolDate 当前日期池
     * @param candidate 当前候选对象
     * @param roundCache 成功提交或设备版本变化时失效的阶段缓存
     * @return 已有确定拒绝原因时返回true，未命中时继续原匹配链
     */
    private boolean rejectCachedReadOnlyEligibility(LhScheduleContext context, DayScheduleContext dayContext,
            LhShiftConfigVO shift, MachineResource machineResource, LocalDate poolDate,
            DailyNewSpecCandidate candidate, NewSpecProposalRoundCache roundCache) {
        String reason = roundCache.getReadOnlyFailure(candidate, machineResource.getMachine().getMachineCode(),
                poolDate, shift.getShiftIndex());
        if (StringUtils.isEmpty(reason)) {
            return false;
        }
        roundCache.recordReadOnlyFailureCacheHit();
        this.recordCandidateBusinessGateFailure(candidate, reason, READ_ONLY_ELIGIBILITY_FAILURE_PRIORITY);
        this.traceMachineSkuDecision(context, dayContext, shift, machineResource, poolDate,
                candidate, "READ_ONLY_ELIGIBILITY_CACHE", reason);
        return true;
    }

    /**
     * 判断候选是否仍有资格进入当前机台扫描。
     *
     * @param candidate 当前日期池候选
     * @param pendingSkuIdentitySet 当前仍待排SKU对象身份集合
     * @return 拒绝原因；仍可进入扫描时为空
     */
    private String resolveExecutableFailure(
            DailyNewSpecCandidate candidate,
            Set<SkuScheduleDTO> pendingSkuIdentitySet) {
        if (Objects.isNull(candidate) || Objects.isNull(candidate.getSku())) {
            return "候选或SKU为空";
        }
        if (candidate.isMachineCompetitionBlocked()) {
            return StringUtils.defaultIfEmpty(
                    candidate.getLastFailure(), "候选被机台无关业务门禁阻断");
        }
        if (candidate.getRemainingMachineCount() <= 0) {
            return candidate.getScheduledMachineCount() >= candidate.getTargetMachineCount()
                    ? "正常需求已满足，剩余机台数为0"
                    : "候选剩余机台数为0";
        }
        if (CollectionUtils.isEmpty(pendingSkuIdentitySet)
                || !pendingSkuIdentitySet.contains(candidate.getSku())) {
            return "SKU已不在当前待排队列";
        }
        return null;
    }

    /**
     * 按真实结构占用班次复用当前运行态的失败记录，预演和提交使用同一失败键。
     *
     * @param availabilityPlan 冻结候选时间轴
     * @param matchResult 当前机台匹配结果
     * @param candidate 当前SKU候选
     * @param failedAssignmentKeys 当前运行态已失败的组合
     * @return 首检或首个正式生产班次已有结构拒绝记录时返回true
     */
    private boolean hasRejectedStructureOccupation(
            NewSpecMachineAvailabilityPlan availabilityPlan,
            MachineSkuMatchResult matchResult,
            DailyNewSpecCandidate candidate,
            Set<String> failedAssignmentKeys) {
        return Objects.nonNull(availabilityPlan)
                && availabilityPlan.getStructureOccupationShifts().stream()
                .map(shift -> NewSpecMachineAssignmentPlan.buildStructureLimitAssignmentKey(
                        matchResult, candidate.getSku(), shift.getShiftIndex()))
                .anyMatch(failedAssignmentKeys::contains);
    }

    /**
     * 解析真实时间轴未形成提案的准确原因。
     *
     * @param shift 当前资源班次
     * @param candidate 当前候选
     * @param availabilityPlan 真实时间轴计划
     * @return 时间轴失败原因
     */
    private String resolveTimelineFailureReason(
            LhShiftConfigVO shift,
            DailyNewSpecCandidate candidate,
            NewSpecMachineAvailabilityPlan availabilityPlan) {
        if (Objects.isNull(availabilityPlan)) {
            return "未形成真实可开产时间计划";
        }
        if (StringUtils.isNotEmpty(availabilityPlan.getUnavailableReason())) {
            return availabilityPlan.getUnavailableReason();
        }
        LhShiftConfigVO competitionTargetShift =
                availabilityPlan.getCompetitionTargetShift();
        if (Objects.nonNull(shift) && Objects.nonNull(shift.getShiftIndex())
                && Objects.nonNull(competitionTargetShift)
                && Objects.nonNull(competitionTargetShift.getShiftIndex())
                && !Objects.equals(
                shift.getShiftIndex(), competitionTargetShift.getShiftIndex())) {
            return new StringBuilder(160)
                    .append("真实可开产班次与当前资源班次不一致，currentShift=")
                    .append(shift.getShiftIndex())
                    .append(", competitionTargetShift=")
                    .append(competitionTargetShift.getShiftIndex())
                    .append(", formalTargetShift=")
                    .append(Objects.isNull(availabilityPlan.getFormalTargetShift())
                            ? null : availabilityPlan.getFormalTargetShift().getShiftIndex())
                    .append(", formalAvailableTime=")
                    .append(availabilityPlan.getFormalAvailableProductionTime())
                    .toString();
        }
        if (Objects.nonNull(candidate)
                && StringUtils.isNotEmpty(candidate.getLastFailure())) {
            return candidate.getLastFailure();
        }
        return "真实时间轴未形成当前资源班次可执行提案";
    }

    /**
     * 只登记候选当前运行态的首个失败原因，后续机台试算不得覆盖。
     *
     * @param candidate 当前候选
     * @param failureReason 准确失败原因
     */
    private void recordCandidateFailureIfAbsent(
            DailyNewSpecCandidate candidate,
            String failureReason) {
        if (Objects.nonNull(candidate)
                && StringUtils.isEmpty(candidate.getLastFailure())
                && StringUtils.isNotEmpty(failureReason)) {
            candidate.recordFailure(failureReason, HARD_MATCH_FAILURE_PRIORITY);
        }
    }

    /**
     * 独立执行机台选SKU胎胚时间门禁，并沿用既有轨迹和未排原因收集。
     *
     * @param context 排程上下文
     * @param dayContext 当前业务日
     * @param shift 当前竞争班次
     * @param machineResource 当前机台资源
     * @param poolDate 原候选日期池
     * @param candidate 当前SKU候选
     * @param availabilityPlan 原实际时间轴及独立选料首检起点
     * @param roundCache 当轮统计
     * @return true继续原流程；false仅跳过当前SKU
     */
    private boolean canMachineSelectSkuByEmbryoAvailableTime(
            LhScheduleContext context, DayScheduleContext dayContext, LhShiftConfigVO shift,
            MachineResource machineResource, LocalDate poolDate, DailyNewSpecCandidate candidate,
            NewSpecMachineAvailabilityPlan availabilityPlan, NewSpecProposalRoundCache roundCache) {
        // 无合法实际时间轴的候选保留原失败原因，不用新规则覆盖原约束。
        if (Objects.isNull(availabilityPlan) || !availabilityPlan.isAvailable()) {
            return true;
        }
        String failureReason = NewSpecEmbryoAvailableTimeResolver.resolveMachineSelectionTimeFailure(
                context, candidate.getSku(), availabilityPlan.getSkuSelectionStartTime(),
                availabilityPlan.getMachine().getMachineCode());
        if (StringUtils.isEmpty(failureReason)) {
            return true;
        }
        roundCache.recordEligibilityRejected();
        this.recordCandidateBusinessGateFailure(
                candidate, failureReason, READ_ONLY_ELIGIBILITY_FAILURE_PRIORITY);
        Date earliestTime = NewSpecEmbryoAvailableTimeResolver.resolveEarliestAvailableTime(
                context, candidate.getSku());
        String detail = new StringBuilder(256).append(failureReason)
                .append(", factoryCode=").append(context.getFactoryCode())
                .append(", structureName=").append(candidate.getSku().getStructureName())
                .append(", selectionInspectionStart=").append(availabilityPlan.getSkuSelectionStartTime())
                .append(", embryoAvailableTime=").append(earliestTime)
                .append(", gapMillis=").append(
                        earliestTime.getTime() - availabilityPlan.getSkuSelectionStartTime().getTime())
                .toString();
        this.traceMachineSkuDecision(context, dayContext, shift, machineResource, poolDate, candidate,
                NewSpecEmbryoAvailableTimeResolver.MACHINE_SELECTION_TIME_GAP_STAGE, detail);
        return false;
    }

    /**
     * 登记已通过机台硬匹配后的业务门禁失败原因。
     *
     * <p>寸口、模套等硬匹配失败只代表单台机台不可用；候选已经在其他机台进入结构、模具等
     * 更深层业务门禁后，应使用真实阻断原因替换早期局部失败，避免日终未排原因误导排查。</p>
     *
     * @param candidate 当前候选
     * @param failureReason 业务门禁失败原因
     * @param failurePriority 业务门禁阶段优先级
     */
    private void recordCandidateBusinessGateFailure(
            DailyNewSpecCandidate candidate,
            String failureReason,
            int failurePriority) {
        if (Objects.nonNull(candidate) && StringUtils.isNotEmpty(failureReason)) {
            candidate.recordFailure(failureReason, failurePriority);
        }
    }

    /**
     * 记录Machine×SKU×阶段×日期池×班次的首次决策轨迹。
     *
     * <p>同一组合可能被多个班次和多轮重复试算，运行态只接受首次原因，避免后续机台判断
     * 覆盖首个淘汰点。日志仅读取已计算状态，不重新匹配、预分配模具或查询数据库。</p>
     */
    private void traceMachineSkuDecision(
            LhScheduleContext context,
            DayScheduleContext dayContext,
            LhShiftConfigVO shift,
            MachineResource machineResource,
            LocalDate poolDate,
            DailyNewSpecCandidate candidate,
            String decisionStage,
            String reason) {
        if (Objects.isNull(candidate) || Objects.isNull(candidate.getSku())
                || Objects.isNull(machineResource)
                || Objects.isNull(machineResource.getMachine())) {
            return;
        }
        MachineScheduleDTO machine = machineResource.getMachine();
        // 审计记录独立于应用日志去重和DEBUG开关，保留每个组合最近一次真实决策。
        StructureSwitchShiftAudit.recordDecision(context, dayContext, shift, candidate,
                machine.getMachineCode(), decisionStage, reason);
        String traceKey = new StringBuilder(128)
                .append(machine.getMachineCode()).append('|')
                .append(Objects.isNull(dayContext) ? null : dayContext.getCurrentPhase()).append('|')
                .append(poolDate).append('|')
                .append(Objects.isNull(shift) ? null : shift.getShiftIndex())
                .toString();
        String traceValue = new StringBuilder(96)
                .append(decisionStage).append(": ").append(reason)
                .toString();
        if (!candidate.recordFirstDecisionTrace(traceKey, traceValue)) {
            return;
        }
        if (!StringUtils.equals("PROPOSAL_GENERATED", decisionStage)
                && Objects.nonNull(unscheduledResultCollector)) {
            UnscheduledReasonEnum reasonCode = this.resolveAttemptReasonCode(
                    decisionStage, reason);
            String detail = new StringBuilder(256)
                    .append("decisionStage=").append(decisionStage)
                    .append(", businessDate=")
                    .append(Objects.isNull(dayContext) ? null : dayContext.getScheduleDate())
                    .append(", shift=").append(Objects.isNull(shift) ? null : shift.getShiftIndex())
                    .append(", machineCode=").append(machine.getMachineCode())
                    .append(", poolDate=").append(poolDate)
                    .append(", reason=").append(reason)
                    .toString();
            unscheduledResultCollector.recordAttempt(
                    context, candidate.getSku(), reasonCode, detail);
        }
        // 首次轨迹登记保留原语义；DEBUG关闭时不再构造可行提案日志的装箱参数数组。
        if (StringUtils.equals("PROPOSAL_GENERATED", decisionStage) && !log.isDebugEnabled()) {
            return;
        }
        String logTemplate = "新增排产Machine-SKU决策轨迹, batchNo: {}, phase: {}, businessDate: {}, "
                        + "workDate: {}, shift: {}, machineCode: {}, machineEndTime: {}, "
                        + "materialCode: {}, productStatus: {}, targetPlanDate: {}, poolDate: {}, "
                        + "runtimeOriginalPoolDate: {}, originalDayPlanQty: {}, dailyQuotaRemaining: {}, "
                        + "futureOnlyEarlyProductionCandidate: {}, alreadyScheduled: {}, bound: {}, "
                        + "targetMachineCount: {}, scheduledMachineCount: {}, remainingMachineCount: {}, "
                        + "decisionStage: {}, reason: {}";
        Object[] logArguments = new Object[]{
                Objects.isNull(context) ? null : context.getBatchNo(),
                Objects.isNull(dayContext) ? null : dayContext.getCurrentPhase(),
                Objects.isNull(dayContext) ? null : dayContext.getScheduleDate(),
                Objects.isNull(shift) ? null : shift.getWorkDate(),
                Objects.isNull(shift) ? null : shift.getShiftIndex(),
                machine.getMachineCode(), machine.getEstimatedEndTime(),
                candidate.getSku().getMaterialCode(), candidate.getSku().getProductStatus(),
                candidate.getTargetPlanDate(), poolDate, candidate.getPoolDate(),
                candidate.getOriginalDayPlanQty(), candidate.getRealtimeDayPlanRemainingQty(),
                candidate.isFutureOnlyEarlyProductionCandidate(),
                candidate.getScheduledMachineCount() > 0, candidate.isBoundOnMachine(),
                candidate.getTargetMachineCount(), candidate.getScheduledMachineCount(),
                candidate.getRemainingMachineCount(), decisionStage, reason};
        if (StringUtils.equals("PROPOSAL_GENERATED", decisionStage)) {
            // 可执行提案数量远多于最终淘汰点，默认仅调试输出，避免正常排程产生海量INFO日志。
            log.debug(logTemplate, logArguments);
        } else {
            log.info(logTemplate, logArguments);
        }
    }

    /**
     * 将候选生命周期阶段转换为统一诊断原因，不改变原候选优先级。
     *
     * @param decisionStage 候选决策阶段
     * @param reason 原分支原因
     * @return 统一未排原因
     */
    private UnscheduledReasonEnum resolveAttemptReasonCode(
            String decisionStage,
            String reason) {
        if (StringUtils.equals(NewSpecEmbryoAvailableTimeResolver.MACHINE_SELECTION_TIME_GAP_STAGE,
                decisionStage)) {
            return UnscheduledReasonEnum.EMBRYO_AVAILABLE_TIME_GAP;
        }
        if (StringUtils.equals("HARD_MATCH", decisionStage)) {
            return UnscheduledReasonEnum.NO_HARD_MATCH_MACHINE;
        }
        if (StringUtils.contains(decisionStage, "STRUCTURE")) {
            return UnscheduledReasonEnum.STRUCTURE_MACHINE_LIMIT;
        }
        if (StringUtils.equals("TIMELINE", decisionStage)) {
            return UnscheduledReasonEnum.CAPACITY_INSUFFICIENT;
        }
        if (StringUtils.equals("MACHINE_SCOPE", decisionStage)
                || StringUtils.equals("CANDIDATE_STATE", decisionStage)) {
            return UnscheduledReasonEnum.NO_REMAINING_MATCHED_MACHINE;
        }
        return unscheduledResultCollector.resolveReasonCode(reason);
    }
}
