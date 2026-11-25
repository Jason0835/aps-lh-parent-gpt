package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.engine.strategy.support.SkuEndingDeferredExpansionPolicy;
import org.apache.commons.lang3.StringUtils;

import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhUnscheduledResult;
import com.zlt.aps.lh.api.enums.SkuScheduleSourceTypeEnum;
import com.zlt.aps.lh.component.EarlyProductionQuantityCalculator;
import com.zlt.aps.lh.component.EmbryoEndingStockAdmissionPolicy;
import com.zlt.aps.lh.component.EarlyProductionRuntimePlanService;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.SkuDecrementChecker;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.IEndingJudgmentStrategy;
import com.zlt.aps.lh.engine.strategy.support.DailyCandidateReason;
import com.zlt.aps.lh.engine.strategy.support.DailyMachineExpansionPlanner;
import com.zlt.aps.lh.engine.strategy.support.DailyNewSpecCandidate;
import com.zlt.aps.lh.engine.strategy.support.DailySchedulePhase;
import com.zlt.aps.lh.engine.strategy.support.DeferredScheduleTask;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateTrialQuotaPolicy;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionChecker;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionRuntimePlan;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.util.Objects;

/**
 * 本次新增物料资格公共服务。
 * <p>只读取日计划、生产余量、产品状态和提前生产中心规则，不查询机台、不比较尺寸或排序。
 * 日驱动候选和前置指定组合共用这些规则，历史关系本身不授予排产资格。</p>
 */
@Slf4j
@Service
public class NewSpecMaterialEligibilityService {

    @Resource
    private EarlyProductionRuntimePlanService earlyProductionRuntimePlanService;
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;
    @Resource
    private IEndingJudgmentStrategy endingJudgmentStrategy;
    @Resource
    private SkuDecrementChecker skuDecrementChecker;
    /**
     * 查询当日统一物理机台目标。
     */
    @Resource
    private ILhDailyMouldCalcService lhDailyMouldCalcService;

    /**
     * 在实际业务日编排中处理未来需求到期和指定试验未消费额度迁移。
     *
     * @param context 排程上下文
     * @param sku 原需求对象
     * @param date 实际业务日期
     */
    public void prepareNormalPlanOnDueDate(LhScheduleContext context, SkuScheduleDTO sku, LocalDate date) {
        if (StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sku.getSourceType())) {
            PreviousAlternateTrialQuotaPolicy.prepareBusinessDate(context, sku, date);
            return;
        }
        earlyProductionRuntimePlanService.prepareNormalPlanOnDueDate(context, sku, date);
    }

    /**
     * 读取原始日计划，保持现有月计划与日账本取数口径。
     * @param context 排程上下文
     * @param sku 物料及产品状态
     * @param date 原始计划日期
     * @return 原始日计划量
     */
    public int resolveOriginalDayPlanQty(LhScheduleContext context, SkuScheduleDTO sku, LocalDate date) {
        int dayPlanQty = MonthPlanDateResolver.resolveDayQty(
                context, sku.getMaterialCode(), sku.getProductStatus(), date);
        if (dayPlanQty > 0 || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return dayPlanQty;
        }
        SkuDailyPlanQuotaDTO quota = sku.getDailyPlanQuotaMap().get(date);
        return Objects.isNull(quota) ? 0 : Math.max(0, quota.getDayPlanQty());
    }

    /**
     * 读取实时日计划余额，不重新初始化已被前序阶段消费的额度。
     * @param sku 物料
     * @param date 实际业务日
     * @return 当日剩余量
     */
    public int resolveDailyRemainingQty(SkuScheduleDTO sku, LocalDate date) {
        if (Objects.isNull(sku) || Objects.isNull(date)
                || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return 0;
        }
        SkuDailyPlanQuotaDTO quota = sku.getDailyPlanQuotaMap().get(date);
        return Objects.isNull(quota) ? 0 : Math.max(0, quota.getRemainingQty());
    }

    /**
     * 判断续作衍生的增机需求身份，避免补偿副本被当作普通首次新增。
     * @param sku 待排物料
     * @return 是否为续作增机候选
     */
    public boolean isContinuationAddMachineCandidate(SkuScheduleDTO sku) {
        return Objects.nonNull(sku) && sku.isContinuousCompensationSku()
                && SkuScheduleSourceTypeEnum.isContinuationAddMachine(sku.getSourceType());
    }

    /**
     * 复用提前生产中心的只读视图，不把历史日期作为提前生产来源日期。
     * @param context 排程上下文
     * @param sku 待排物料
     * @param date 实际业务日
     * @return 中心计算的提前生产视图
     */
    public EarlyProductionRuntimePlan previewEarlyProduction(
            LhScheduleContext context, SkuScheduleDTO sku, LocalDate date) {
        return earlyProductionRuntimePlanService.previewRuntimePlan(context, sku, date);
    }

    /**
     * 为已确定机台的排产构建物料资格；失败仅返回原因，不清理待排物料或写最终未排。
     *
     * @param context 排程上下文
     * @param sku 原始物料对象，补偿副本保持各自身份
     * @param date 本次实际业务日期
     * @return 带正常或提前生产来源的候选；无来源时 lastFailure 为拒绝原因
     */
    public DailyNewSpecCandidate resolveCandidate(
            LhScheduleContext context, SkuScheduleDTO sku, LocalDate date) {
        // 普通新增始终使用原开关，不因SKU曾命中过历史关系而获得全局豁免。
        return this.resolveCandidate(context, sku, date, null, null);
    }

    /**
     * 使用原正常延期来源重新核验固定组合，需求、减量及资源前置规则仍读取实时状态。
     *
     * @param context 隔离重放上下文
     * @param sku 原来源对象
     * @param date 本次尝试业务日
     * @param deferredTask 原候选携带的延期来源，不恢复旧数量
     * @return 重新准入的候选，拒绝时保留真实失败原因
     */
    public DailyNewSpecCandidate resolveDeferredCandidate(LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate date, DeferredScheduleTask deferredTask) {
        return this.resolveCandidate(context, sku, date, null, deferredTask);
    }

    /**
     * 为前日指定组合构建资格，仅豁免试制量试开关，其他需求及资源规则继续共用。
     *
     * @param context 排程上下文
     * @param sku 后物料及状态
     * @param date 实际业务日
     * @param plan 本批有效历史计划
     * @param machineCode 本次指定机台
     * @return 指定候选；关系不匹配时明确拒绝
     */
    public DailyNewSpecCandidate resolvePreviousAlternateCandidate(LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate date, LhMouldChangePlan plan, String machineCode) {
        if (!context.isEligiblePreviousAlternateCombination(sku, plan, machineCode)) {
            DailyNewSpecCandidate rejected = new DailyNewSpecCandidate(
                    MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus()), sku);
            rejected.setLastFailure("未匹配本批有效前日指定交替组合");
            return rejected;
        }
        // 登记原始身份用于最终对账；虚拟补余量统一留到真实机台阶段结束后执行。
        context.registerPreviousAlternateTrialSku(sku);
        boolean trial = PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku);
        if (trial && !PendingSkuUnscheduledRule.isTrialMassTrialSchedulingEnabled(context)) {
            String detail = String.format("工厂=%s, 批次=%s, 业务日=%s, 计划ID=%s, 机台=%s, 后料=%s, 状态=%s, "
                            + "SYS0311004=0，仅豁免指定组合开关，其他约束继续校验",
                    context.getFactoryCode(), context.getBatchNo(), date, plan.getId(), machineCode,
                    sku.getMaterialCode(), sku.getProductStatus());
            log.info("前日指定交替试制量试开关豁免, {}", detail);
            PriorityTraceLogHelper.appendProcessLog(context, "前日指定交替试制量试开关豁免", detail);
        }
        return this.resolveCandidate(context, sku, date, plan, null);
    }

    /**
     * 只读预判精确历史组合，不登记试制身份、写过程日志或应用目标量。
     *
     * @param context 尚未限量的续作上下文
     * @param sku 原需求
     * @param date 预判业务日
     * @param plan 本批有效历史指令
     * @param machineCode 指定机台
     * @return 与正式候选共用业务规则的独立资格对象
     */
    public DailyNewSpecCandidate previewPreviousAlternateCandidate(LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate date, LhMouldChangePlan plan, String machineCode) {
        if (!context.isEligiblePreviousAlternateCombination(sku, plan, machineCode)) {
            return new DailyNewSpecCandidate(
                    MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus()), sku);
        }
        return this.resolveCandidate(context, sku, date, plan, null);
    }

    /**
     * 共用日计划、减量清单、提前生产和真实余量判断，禁止指定关系绕过这些规则。
     *
     * @param context 排程上下文
     * @param sku 当前候选
     * @param date 实际业务日
     * @param specifiedPlan 已精确校验机台、后料及状态的历史指令，普通入口为空
     * @param deferredTask 普通固定重放的原延期来源，其他入口为空
     * @return 普通或指定组合的物料资格
     */
    private DailyNewSpecCandidate resolveCandidate(LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate date, LhMouldChangePlan specifiedPlan, DeferredScheduleTask deferredTask) {
        DailyNewSpecCandidate candidate = new DailyNewSpecCandidate(
                MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus()), sku);
        if (!SkuEndingDeferredExpansionPolicy.allowsExpansion(context, sku, date)) {
            candidate.setLastFailure("SKU收尾延期增机仅在首个实际可排日且仍有延期产能缺口时允许追加");
            return candidate;
        }
        if (StructureSwitchCandidateScope.shouldDefer(context, sku)) {
            candidate.setLastFailure("结构切换候选由独立结构切换步骤统一排产");
            return candidate;
        }
        boolean specifiedTrial = specifiedPlan != null && PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku);
        if (!specifiedTrial && StringUtils.equals(
                SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sku.getSourceType())) {
            candidate.setLastFailure("历史指定试制量试余量只允许原指定组合承接");
            return candidate;
        }
        LhUnscheduledResult trialExclusion = specifiedTrial ? null
                : PendingSkuUnscheduledRule.evaluateNewSpecTrialExclusion(context, sku);
        if (Objects.nonNull(trialExclusion) || skuDecrementChecker.isDecrementHit(context, sku)) {
            candidate.setLastFailure(Objects.nonNull(trialExclusion)
                    ? trialExclusion.getUnscheduledReason() : "物料命中减量清单");
            return candidate;
        }
        int originalQty = this.resolveOriginalDayPlanQty(context, sku, date);
        int remainingQty = this.resolveDailyRemainingQty(sku, date);
        candidate.setOriginalDayPlanQty(originalQty);
        candidate.setRealtimeDayPlanRemainingQty(remainingQty);
        boolean continuation = this.isContinuationAddMachineCandidate(sku);
        boolean continuationEarly = EarlyProductionChecker.isEligibleContinuationAddMachineEarlyProduction(
                context, sku, date);
        boolean continuationDue = !continuation || Objects.isNull(sku.getFirstAddMachineProductionDate())
                || !sku.getFirstAddMachineProductionDate().isAfter(date);
        // 常规来源已足以准入时跳过补机计数，日额度仍保持前序机台消费后的余额。
        boolean normalDemand = continuation ? continuationDue : originalQty > 0 && (remainingQty > 0
                || context.getShortageEndingAttemptQty() > 0
                || this.hasStructureSwitchExpansionDemand(context, sku, date, specifiedPlan));
        // 延期只补充正常来源；首次增机日期、提前生产及全部硬性前置门禁不能被跳过。
        boolean normalDeferred = Objects.nonNull(deferredTask) && deferredTask.getSku() == sku
                && deferredTask.getSourcePhase() == DailySchedulePhase.NORMAL_RESOURCE_COMPETITION
                && (Objects.isNull(deferredTask.getNextAttemptDate())
                || !deferredTask.getNextAttemptDate().isAfter(date))
                && continuationDue && !continuationEarly
                && !context.isFutureOnlyEarlyProductionCandidate(sku, date);
        // 正库存收尾不借用未来计划日期，仍服从续作补机日期与前置独立准入规则。
        if (EmbryoEndingStockAdmissionPolicy.isEligible(context, sku) && continuationDue) {
            candidate.addReason(DailyCandidateReason.HISTORY_SHORTAGE_OR_ENDING);
            candidate.setTargetPlanDate(date);
        } else if (!context.isFutureOnlyEarlyProductionCandidate(sku, date) && normalDemand && !continuationEarly) {
            candidate.addReason(continuation ? DailyCandidateReason.ADD_MACHINE_REQUIREMENT
                    : DailyCandidateReason.TODAY_PLAN);
            candidate.setTargetPlanDate(date);
        } else if (!normalDeferred
                && (originalQty <= 0 || continuationEarly || context.isFutureOnlyEarlyProductionCandidate(sku, date))) {
            EarlyProductionRuntimePlan plan = this.previewEarlyProduction(context, sku, date);
            candidate.setEarlyProductionPreview(plan);
            if (Objects.nonNull(plan) && Objects.nonNull(plan.getDecision())
                    && plan.getDecision().isEarlyProduction() && plan.getDecision().isAllowed()
                    && plan.getEffectiveTargetQty() > 0
                    && (plan.isActive() || !CollectionUtils.isEmpty(plan.getShiftedDailyPlanQuotaMap()))) {
                candidate.addReason(DailyCandidateReason.EARLY_PRODUCTION);
                candidate.setTargetPlanDate(plan.getDecision().getFuturePlanDate());
            }
        }
        if (normalDeferred) {
            candidate.addReason(DailyCandidateReason.DEFERRED_FROM_PREVIOUS_DAY);
            candidate.setTargetPlanDate(deferredTask.getDeferredFromDate());
            candidate.setDeferredTask(deferredTask);
        }
        if (candidate.getReasons().isEmpty()) {
            candidate.setLastFailure("物料未进入当前业务日正常需求或获准的提前生产范围");
            return candidate;
        }
        LhUnscheduledResult exclusion = this.evaluatePendingRule(context, candidate);
        int productionRemainingQty = Objects.nonNull(candidate.getEarlyProductionPreview())
                ? candidate.getEarlyProductionPreview().getEffectiveTargetQty()
                : targetScheduleQtyResolver.previewProductionRemainingQty(context, sku);
        if (Objects.nonNull(exclusion) || productionRemainingQty <= 0) {
            candidate = new DailyNewSpecCandidate(candidate.getSkuKey(), sku);
            candidate.setLastFailure(Objects.nonNull(exclusion)
                    ? exclusion.getUnscheduledReason() : "物料本次生产余量已耗尽");
        }
        return candidate;
    }

    /**
     * 判断首台用完日额度后，结构后料是否仍可参与当日补机。
     *
     * @param context 持有本批已落实机台和生产账本的上下文
     * @param sku 当前后物料及状态
     * @param date 原始计划为正且日额度已用尽的业务日
     * @param specifiedPlan 已精确匹配的历史指令，普通入口为空
     * @return 有资格进入后续机台及资源校验时为真
     */
    private boolean hasStructureSwitchExpansionDemand(LhScheduleContext context, SkuScheduleDTO sku,
            LocalDate date, LhMouldChangePlan specifiedPlan) {
        boolean structurePhase = context.isStructureSwitchScheduling();
        if ((!structurePhase && specifiedPlan == null) || !StructureSwitchCandidateScope.owns(context, sku)) {
            return false;
        }
        int committed = DailyMachineExpansionPlanner.countCommittedMachineDemand(context, sku, date);
        if (committed == 0 || targetScheduleQtyResolver.previewProductionRemainingQty(context, sku) <= 0) {
            return false;
        }
        if (structurePhase) {
            // 独立结构竞争继续由原机台份数及专用资格入口裁决。
            return true;
        }
        int target = lhDailyMouldCalcService.getRequiredMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(), date);
        log.debug("历史指定结构后料日额度用尽后核对补机, 工厂={}, 批次={}, 日期={}, 计划ID={}, 机台={}, "
                        + "物料={}, 状态={}, 已落实={}, 当日目标={}", context.getFactoryCode(), context.getBatchNo(),
                date, specifiedPlan.getId(), specifiedPlan.getLhMachineCode(), sku.getMaterialCode(),
                sku.getProductStatus(), committed, target);
        return committed < target;
    }

    /**
     * 共用机台无关的前置未排规则，计算过程不修改库存和目标量。
     * @param context 排程上下文
     * @param candidate 当前候选及已批准的提前生产预览
     * @return 既有规则拒绝结果；为空表示通过
     */
    public LhUnscheduledResult evaluatePendingRule(LhScheduleContext context, DailyNewSpecCandidate candidate) {
        SkuScheduleDTO sku = candidate.getSku();
        boolean ending = endingJudgmentStrategy.isCurrentWindowEnding(context, sku)
                || DailyMachineExpansionPlanner.isForceEndingByNoFuturePlan(context, sku);
        boolean embryoEnding = targetScheduleQtyResolver.isEmbryoStockEnding(context, sku);
        int ruleQty = Objects.nonNull(candidate.getEarlyProductionPreview())
                ? Math.max(0, candidate.getEarlyProductionPreview().getEffectiveTargetQty())
                : EarlyProductionQuantityCalculator.resolveSmallEndingRuleQty(context, sku, targetScheduleQtyResolver);
        return PendingSkuUnscheduledRule.evaluate(context, sku, ending, embryoEnding, ruleQty);
    }
}
