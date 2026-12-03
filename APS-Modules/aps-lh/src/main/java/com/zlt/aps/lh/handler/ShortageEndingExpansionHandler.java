package com.zlt.aps.lh.handler;

import com.zlt.aps.lh.engine.strategy.support.FormalNewSurplusRule;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.domain.entity.LhUnscheduledResult;
import com.zlt.aps.lh.api.enums.UnscheduledReasonEnum;
import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.NewProductionDateAdmissionPolicy;
import com.zlt.aps.lh.component.ShortageMachineDemandCalculator;
import com.zlt.aps.lh.component.StructureEndingAlignmentService;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.factory.ScheduleStrategyFactory;
import com.zlt.aps.lh.engine.strategy.impl.NewSpecProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.ContinuationRemainderFinishGroup;
import com.zlt.aps.lh.engine.strategy.support.DailyCandidateReason;
import com.zlt.aps.lh.engine.strategy.support.DailyNewSpecCandidate;
import com.zlt.aps.lh.engine.strategy.support.DailySchedulePhase;
import com.zlt.aps.lh.engine.strategy.support.DayScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.NewSpecMachineAssignmentPlan;
import com.zlt.aps.lh.engine.strategy.support.NewSpecProposalRoundCache;
import com.zlt.aps.lh.engine.strategy.support.ShortageEndingExpansionPolicy;
import com.zlt.aps.lh.service.impl.NewSpecMaterialEligibilityService;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 置换完成后，仅用真实机台剩余产能为累计净欠产超限的硫化余量收尾需求增产。
 */
@Slf4j
@Component
public class ShortageEndingExpansionHandler extends AbsScheduleStepHandler {
    /**
     * 实机组合预演及原子提交内核。
     */
    @Resource
    private NewSpecProductionStrategy production;
    /**
     * 普通机料排序、换模及首检策略。
     */
    @Resource
    private ScheduleStrategyFactory strategies;
    /**
     * 实际生产消费账本。
     */
    @Resource
    private TargetScheduleQtyResolver quantities;
    /**
     * 按实际生产日期检查普通物料资格。
     */
    @Resource
    private NewSpecMaterialEligibilityService eligibility;
    /**
     * 置换后重建实际在机集合。
     */
    @Resource
    private StructureEndingAlignmentService alignment;
    /**
     * 同源需求的未排结果维护。
     */
    @Resource
    private UnscheduledResultCollector unscheduled;

    /**
     * 逐物料消费余量，保留前置排产的队列及时间上下文。
     *
     * @param context 置换后的排程上下文
     */
    @Override
    protected void doHandle(LhScheduleContext context) {
        if (context.isShortageEndingExpansionCompleted()) {
            return;
        }
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getShortageExpansionSources());
        sources.addAll(context.getContinuousSkuList());
        Set<SkuScheduleDTO> surplusGroups = Collections.newSetFromMap(new IdentityHashMap<>());
        context.getContinuationRemainderFinishGroups().stream()
                .filter(group -> group.getEndingType() == ContinuationRemainderFinishGroup.EndingType.SURPLUS)
                .map(ContinuationRemainderFinishGroup::getSourceSku).forEach(surplusGroups::add);
        sources.addAll(surplusGroups);
        Set<SkuScheduleDTO> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        sources.removeIf(sku -> sku == null || !seen.add(sku));
        if (sources.isEmpty()) {
            return;
        }
        strategies.getSkuPriorityStrategy().sortNewSpecPoolByPriority(context, sources);
        int threshold = context.getScheduleConfig().getNewSpecShortageAddMachineThreshold();
        Set<String> processed = new HashSet<>();
        Date previousDate = context.getCurrentScheduleDate();
        alignment.prepareStructureEndingAlignmentIndex(context);
        context.rebuildScheduledMachineCountMaps(context.getScheduleWindowShifts());
        try {
            for (SkuScheduleDTO sku : sources) {
                String key = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
                if (processed.contains(key) || FormalNewSurplusRule.blockedSurplus(context, sku) != null) {
                    continue;
                }
                int shortage = ShortageMachineDemandCalculator.resolveNetShortage(context, sku.getMaterialCode(), sku.getProductStatus());
                boolean ending = (sku.isCuringSurplusEnding() || surplusGroups.contains(sku))
                        && !sku.isStrictNewSpecShortageOnly()
                        && !quantities.isEmbryoStockEnding(context, sku);
                if (!ending || shortage <= threshold) {
                    log.info("欠产余量增机跳过, 批次={}, 物料={}, 状态={}, 净欠产={}, 阈值={}, 余量收尾={}, 增机=0, 排量=0, 原因={}",
                            context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), shortage, threshold, ending,
                            ending ? "净欠产未超阈值" : "未确认硫化余量收尾");
                    continue;
                }
                if (this.expand(context, sku, shortage, threshold)) {
                    processed.add(key);
                }
            }
            context.setShortageEndingExpansionCompleted(true);
        } finally {
            context.setCurrentScheduleDate(previousDate);
            context.setShortageEndingAttemptQty(0);
        }
    }

    /**
     * 按日和班次尝试真实机料组合，成功后重新读取库存、机台与额度。
     *
     * @param context 共享排程状态
     * @param sku 已确认余量收尾需求
     * @param shortage 本月累计净欠产
     * @param threshold 参数有效值
     * @return 该来源是否已提交正量
     */
    private boolean expand(LhScheduleContext context, SkuScheduleDTO sku, int shortage, int threshold) {
        int before = this.actualQty(context, sku);
        String key = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
        int surplus = context.getCleaningInitialSurplusQtyMap().getOrDefault(key, sku.getSurplusQty());
        int remaining = Math.min(Math.max(0, surplus - before), quantities.previewEffectiveProductionRemainingQty(context, sku));
        Set<String> machines = new LinkedHashSet<>();
        Set<String> committedSides = new HashSet<>();
        String reason = "无可用实机或合法班次";
        Map<LocalDate, List<LhShiftConfigVO>> days = LhScheduleTimeUtil.groupByWorkDate(context.getScheduleWindowShifts());
        int index = 0;
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : days.entrySet()) {
            index++;
            if (remaining <= 0 || !NewProductionDateAdmissionPolicy.isAllowed(context, entry.getKey())) {
                continue;
            }
            DayScheduleContext day = new DayScheduleContext(entry.getKey(), entry.getValue(), index == 1, index == days.size());
            day.setCurrentPhase(DailySchedulePhase.NORMAL_RESOURCE_COMPETITION);
            context.setCurrentScheduleDate(LhScheduleTimeUtil.clearTime(entry.getValue().get(0).getWorkDate()));
            for (LhShiftConfigVO shift : entry.getValue()) {
                if (remaining <= 0) {
                    break;
                }
                int previousSideCount;
                do {
                    previousSideCount = committedSides.size();
                    if (context.getMouldResourceContext() != null) {
                        context.getMouldResourceContext().refreshAvailability(context);
                    }
                    context.setShortageEndingAttemptQty(remaining);
                    DailyNewSpecCandidate candidate = eligibility.resolveCandidate(context, sku, entry.getKey());
                    if (candidate.getReasons().isEmpty() || candidate.hasReason(DailyCandidateReason.EARLY_PRODUCTION)) {
                        reason = Objects.toString(candidate.getLastFailure(), "当前业务日无普通实机准入资格");
                        break;
                    }
                    // 同一班次和余量下逐机预演，共用候选的窗口收尾判断。
                    NewSpecProposalRoundCache roundCache = new NewSpecProposalRoundCache(1);
                    for (MachineScheduleDTO machine : strategies.getMachineMatchStrategy().matchMachines(context, sku)) {
                        String code = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode());
                        if (committedSides.contains(machine.getMachineCode())) {
                            continue;
                        }
                        NewSpecMachineAssignmentPlan plan = this.tryAssignment(context, day, shift, candidate,
                                machine, roundCache);
                        if (plan == null) {
                            reason = Objects.toString(candidate.getLastFailure(), "实机组合未形成可提交产能");
                            continue;
                        }
                        machines.add(code);
                        committedSides.addAll(plan.getMatchResult().getDeclaredMachineCodes());
                        remaining = Math.min(Math.max(0, surplus - this.actualQty(context, sku)),
                                quantities.previewEffectiveProductionRemainingQty(context, sku));
                        break;
                    }
                } while (remaining > 0 && committedSides.size() > previousSideCount);
            }
        }
        context.setShortageEndingAttemptQty(0);
        int actual = this.actualQty(context, sku);
        int produced = actual - before;
        int outstanding = Math.max(0, surplus - actual);
        if (produced > 0) {
            if (outstanding == 0) {
                unscheduled.remove(context, sku);
            } else {
                LhUnscheduledResult existing = unscheduled.find(context, sku);
                if (existing == null) {
                    existing = unscheduled.buildResult(context, sku, outstanding, UnscheduledReasonEnum.CAPACITY_INSUFFICIENT,
                            "欠产余量收尾实机产能受限", reason);
                }
                existing.setUnscheduledQty(outstanding);
                unscheduled.addOrReplace(context, sku, existing);
                if (before == 0) {
                    // 原虚拟兜底清单中已有的需求，实机部分成功后仍需按最终实排量补差。
                    context.getTrialVirtualFallbackSources().stream()
                            .filter(source -> Objects.equals(key, MonthPlanDateResolver.buildMaterialStatusKey(
                                    source.getMaterialCode(), source.getProductStatus())))
                            .findFirst().ifPresent(context::registerTrialVirtualMachineCandidate);
                }
            }
        }
        log.info("欠产余量增机完成, 工厂={}, 批次={}, 物料={}, 状态={}, 净欠产={}, 阈值={}, 余量收尾=true, 增机={}, 实机={}, 排量={}, 硫化余量={}, 可排余额={}, 原因={}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), shortage,
                threshold, machines.size(), machines, produced, outstanding, remaining, remaining == 0 ? "可排余量耗尽" : reason);
        return produced > 0;
    }

    /**
     * 只在真实结构名额和资源时间轴允许时提交一组机台，失败后由调用方继续尝试。
     *
     * @param context 置换后的共享资源
     * @param day 当前业务日
     * @param shift 待考察的首检或生产班次
     * @param candidate 已通过当日资格的候选
     * @param machine 硬匹配筛选后的机台
     * @param roundCache 当前候选本轮选机的只读缓存
     * @return 成功提交的组合，不能排产时为空
     */
    private NewSpecMachineAssignmentPlan tryAssignment(LhScheduleContext context, DayScheduleContext day,
            LhShiftConfigVO shift, DailyNewSpecCandidate candidate, MachineScheduleDTO machine,
            NewSpecProposalRoundCache roundCache) {
        SkuScheduleDTO sku = candidate.getSku();
        if (context.getStructureShiftInMachineIndex() == null) {
            candidate.setLastFailure("缺少结构班次在机索引");
            return null;
        }
        if (!ShortageEndingExpansionPolicy.allows(context, sku, shift, machine.getMachineCode())) {
            candidate.setLastFailure("结构班次无新增名额或无计划");
            log.info("欠产收尾增机结构拒绝, 批次={}, 物料={}, 状态={}, 机台={}, 结构={}, 业务日={}, 班次={}, 已占={}, 上限={}",
                    context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), machine.getMachineCode(),
                    sku.getStructureName(), day.getScheduleDate(), shift.getShiftIndex(),
                    context.getStructureShiftInMachineIndex().resolveRawInMachinePhysicalCodes(
                            sku.getStructureName(), shift.getShiftIndex()),
                    context.getStructurePlanMachineCount(day.getScheduleDate(), sku.getStructureName()));
            return null;
        }
        NewSpecMachineAssignmentPlan plan = production.previewMachineAssignment(context, day, candidate, machine,
                strategies.getMachineMatchStrategy(), strategies.getMouldChangeBalanceStrategy(),
                strategies.getFirstInspectionBalanceStrategy(), strategies.getCapacityCalculateStrategy(),
                shift.getShiftStartDateTime(), false, roundCache);
        if (plan == null) {
            return null;
        }
        if (!ShortageEndingExpansionPolicy.hasFreeTimeline(context, plan)) {
            candidate.setLastFailure("候选时段已有实机排产占用");
            return null;
        }
        // 正式提交可能回滚并继续试下一台，此后须按恢复后的资源重新判断收尾。
        roundCache.clearAfterStateChanged();
        boolean committed = production.executeIsolatedMachineAssignment(context, day, plan.forPostProcessing(),
                strategies.getMachineMatchStrategy(), strategies.getMouldChangeBalanceStrategy(),
                strategies.getFirstInspectionBalanceStrategy(), strategies.getCapacityCalculateStrategy());
        return committed ? plan : null;
    }

    /**
     * 汇总同物料状态的实机正量，以置换后的结果为准。
     *
     * @param context 共享结果
     * @param sku 目标物料及状态
     * @return 实机排量
     */
    private int actualQty(LhScheduleContext context, SkuScheduleDTO sku) {
        return context.getScheduleResultList().stream()
                .filter(row -> Objects.equals(row.getMaterialCode(), sku.getMaterialCode())
                        && Objects.equals(row.getProductStatus(), sku.getProductStatus())
                        && !LhSingleControlMachineUtil.isVirtualMachineCode(row.getLhMachineCode()))
                .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
    }

    /**
     * 返回本阶段日志名称。
     *
     * @return 步骤描述
     */
    @Override
    protected String getStepName() {
        return ScheduleStepEnum.S4_5_5_SHORTAGE_ENDING_EXPANSION.getDescription();
    }
}
