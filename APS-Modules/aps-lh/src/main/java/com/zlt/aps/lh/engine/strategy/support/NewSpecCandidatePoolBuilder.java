package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.component.EarlyProductionQuantityCalculator;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.ISkuPriorityStrategy;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * S4.5 新增排产日期候选池构建器。
 *
 * <p>日期池只保存 SKU 引用、原始归属日期和剩余物理机台机会，不复制 dayN、
 * 胎胚、模具或目标量账本。池内排序唯一复用 {@link ISkuPriorityStrategy#sortNewSpecByPriority}。</p>
 *
 * @author APS
 */
@Component
@Slf4j
public class NewSpecCandidatePoolBuilder {

    /** SKU 日期池内排序唯一入口 */
    @Resource
    private ISkuPriorityStrategy skuPriorityStrategy;
    /** 当前业务日目标机台数唯一入口 */
    @Resource
    private ILhDailyMouldCalcService lhDailyMouldCalcService;

    /**
     * 构建并排序当前阶段的日期候选池。
     *
     * @param context 排程上下文
     * @param windowStartDate T 日
     * @param currentDate 当前竞争业务日
     * @param phase 当前阶段
     * @param candidateList 当前阶段已通过业务准入的候选
     * @return 日期升序的候选池
     */
    public Map<LocalDate, List<DailyNewSpecCandidate>> buildOrderedPools(
            LhScheduleContext context,
            LocalDate windowStartDate,
            LocalDate currentDate,
            DailySchedulePhase phase,
            List<DailyNewSpecCandidate> candidateList) {
        if (Objects.isNull(context) || Objects.isNull(windowStartDate)
                || Objects.isNull(currentDate) || CollectionUtils.isEmpty(candidateList)) {
            return Collections.emptyMap();
        }
        List<SkuScheduleDTO> skuList = new ArrayList<SkuScheduleDTO>(candidateList.size());
        for (DailyNewSpecCandidate candidate : candidateList) {
            if (Objects.nonNull(candidate) && Objects.nonNull(candidate.getSku())) {
                skuList.add(candidate.getSku());
            }
        }
        boolean requiresSpecialSkuClassification = candidateList.stream()
                .filter(Objects::nonNull)
                .anyMatch(candidate -> !candidate.isSpecialSkuClassified());
        Set<SkuScheduleDTO> specialSkuSet = requiresSpecialSkuClassification
                ? skuPriorityStrategy.resolveSpecialNewSpecSkus(context, skuList)
                : Collections.<SkuScheduleDTO>emptySet();
        Map<LocalDate, List<DailyNewSpecCandidate>> poolMap =
                new TreeMap<LocalDate, List<DailyNewSpecCandidate>>();
        for (DailyNewSpecCandidate candidate : candidateList) {
            if (Objects.isNull(candidate) || Objects.isNull(candidate.getSku())) {
                continue;
            }
            // 先完整保留现有日期池语义，再叠加胎胚最早可供业务日下限。
            LocalDate basePoolDate = this.resolvePoolDate(
                    windowStartDate, phase, candidate);
            // 历史下机候选不能早于实际释放班次归池，精确时刻继续由正式时间轴约束。
            Date releaseTime = context.getPreviousAlternateCandidateAvailableTimeMap().get(candidate.getSku());
            LocalDate releasePoolDate = this.resolveEarliestLhPoolDate(context, releaseTime);
            if (Objects.nonNull(releasePoolDate) && releasePoolDate.isAfter(basePoolDate)) {
                basePoolDate = releasePoolDate;
            }
            candidate.setPoolDate(basePoolDate);
            Date earliestLhTime = NewSpecEmbryoAvailableTimeResolver
                    .resolveEffectiveEarliestAvailableTime(context, candidate.getSku());
            LocalDate earliestLhPoolDate = this.resolveEarliestLhPoolDate(
                    context, earliestLhTime);
            LocalDate effectivePoolDate = this.resolveEffectivePoolDate(
                    basePoolDate, earliestLhPoolDate);
            if (context.isIsolatedNextShiftPlan()) {
                // 班次9沿用前置最终归属，班次8准备槽不得把T+2池重新解释为T+3池。
                effectivePoolDate = context.getNextShiftNewPlanPoolDateMap().get(candidate.getSkuKey());
                if (Objects.isNull(effectivePoolDate)) {
                    continue;
                }
            } else {
                // 只采集最终归属和身份，前置排序、数量及资源消费保持不变。
                context.registerNextShiftNewPlanPool(candidate.getSku(), effectivePoolDate);
            }
            boolean poolDateAdjusted = !Objects.equals(basePoolDate, effectivePoolDate);
            if (!candidate.isSpecialSkuClassified()) {
                candidate.setSpecialSku(specialSkuSet.contains(candidate.getSku()));
            }
            this.refreshRemainingMachineCount(context, currentDate, candidate);
            poolMap.computeIfAbsent(effectivePoolDate,
                    key -> new ArrayList<DailyNewSpecCandidate>(4)).add(candidate);
            log.info("新增排产候选归池, batchNo: {}, phase: {}, businessDate: {}, "
                            + "materialCode: {}, productStatus: {}, targetPlanDate: {}, originalPoolDate: {}, "
                            + "basePoolDate: {}, earliestLhTime: {}, earliestLhPoolDate: {}, "
                            + "effectivePoolDate: {}, poolDateAdjusted: {}, originalDayPlanQty: {}, "
                            + "dailyQuotaRemaining: {}, "
                            + "futureOnlyEarlyProductionCandidate: {}, bound: {}, targetMachineCount: {}, "
                            + "scheduledMachineCount: {}, remainingMachineCount: {}, enteredCandidatePool: true",
                    context.getBatchNo(), phase, currentDate,
                    candidate.getSku().getMaterialCode(), candidate.getSku().getProductStatus(),
                    candidate.getTargetPlanDate(), candidate.getPoolDate(), basePoolDate,
                    earliestLhTime, earliestLhPoolDate, effectivePoolDate, poolDateAdjusted,
                    candidate.getOriginalDayPlanQty(), candidate.getRealtimeDayPlanRemainingQty(),
                    candidate.isFutureOnlyEarlyProductionCandidate(), candidate.isBoundOnMachine(),
                    candidate.getTargetMachineCount(), candidate.getScheduledMachineCount(),
                    candidate.getRemainingMachineCount());
        }
        for (List<DailyNewSpecCandidate> poolCandidates : poolMap.values()) {
            this.sortPoolCandidates(context, poolCandidates);
        }
        return new LinkedHashMap<LocalDate, List<DailyNewSpecCandidate>>(poolMap);
    }

    /**
     * 按当前正式结果及有效前置绑定刷新候选剩余物理机台机会。
     *
     * @param context 排程上下文
     * @param currentDate 当前竞争业务日
     * @param candidate 日期池候选
     */
    public void refreshRemainingMachineCount(LhScheduleContext context,
                                             LocalDate currentDate,
                                             DailyNewSpecCandidate candidate) {
        if (Objects.isNull(context) || Objects.isNull(currentDate)
                || Objects.isNull(candidate) || Objects.isNull(candidate.getSku())) {
            return;
        }
        SkuScheduleDTO sku = candidate.getSku();
        LocalDate requiredMachineCountDate =
                EarlyProductionQuantityCalculator.resolveRequiredMachineCountDate(
                        context, sku, candidate.getEarlyProductionPreview(), currentDate);
        int requiredMachineCount = lhDailyMouldCalcService.getRequiredMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(),
                requiredMachineCountDate);
        boolean typeBlockScheduled = DailyMachineExpansionPlanner.hasTypeBlockScheduledResult(context, sku);
        if (!typeBlockScheduled && sku.getContinuationShortageMachineCount() > 0) {
            requiredMachineCount = Math.max(
                    requiredMachineCount,
                    sku.getContinuationActiveMachineCount()
                            + sku.getContinuationShortageMachineCount());
        }
        // 新开机台按已落实需求计数，包含尚未在当前日生产的有效前置绑定，且排除仅喷砂已释放机台。
        int scheduledMachineCount = DailyMachineExpansionPlanner.countCommittedMachineDemand(
                context, sku, currentDate);
        if (!typeBlockScheduled && requiredMachineCount <= 0
                && candidate.isStrictEndingClearance()
                && sku.getRemainingScheduleQty() > 0) {
            /*
             * 严格收尾已由新增主链确认按真实余量清量。仅当统一Map没有正数dayN
             * 目标机台数时，才按已排机台数保留下一台真实尝试机会；存在明确目标时
             * 必须保持统一Map上限，禁止为了清完余量持续放大物理机台数。
             */
            requiredMachineCount = Math.max(
                    requiredMachineCount, scheduledMachineCount + 1);
        }
        if (!typeBlockScheduled && requiredMachineCount <= 0) {
            // 收尾、固定指令等既有合法场景没有 dayN 理论台数时，仍保留一次真实尝试机会。
            requiredMachineCount = 1;
        }
        requiredMachineCount = SkuEndingDeferredExpansionPolicy.resolveTargetMachineCount(
                context, sku, currentDate, requiredMachineCount);
        // 未来需求、续作补偿和严格收尾可以提供候选，但提前开新机必须还有当日月计划名额。
        Integer actualDayCap = EarlyProductionChecker.resolveReservedContinuationMachineCap(context, sku, currentDate);
        if (actualDayCap != null && requiredMachineCount > actualDayCap) {
            log.debug("续作提前增机按实际开产日限台, 工厂={}, 批次={}, 物料={}, 状态={}, 业务日={}, "
                            + "需求日={}, 原目标={}, 当日目标={}, 当日已落实={}",
                    context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                    currentDate, sku.getFirstAddMachineProductionDate(), requiredMachineCount, actualDayCap,
                    scheduledMachineCount);
            requiredMachineCount = actualDayCap;
        }
        candidate.setTargetMachineCount(requiredMachineCount);
        candidate.setScheduledMachineCount(scheduledMachineCount);
        candidate.reconcileRemainingMachineCount(
                requiredMachineCount, scheduledMachineCount, currentDate);
    }

    private LocalDate resolvePoolDate(LocalDate windowStartDate,
                                      DailySchedulePhase phase,
                                      DailyNewSpecCandidate candidate) {
        if (Objects.nonNull(candidate.getTargetPlanDate())) {
            /*
             * targetPlanDate 是本次候选的权威归属日期。运行态可能先被未来提前候选写入，
             * 当原始日计划或增机日期变化为更早业务日时必须向前纠正，不能继续滞留未来池。
             * 延期任务传入 deferredFromDate，因此向前取最早日期仍能保留历史池语义。
             */
            LocalDate originalPoolDate = candidate.getPoolDate();
            if (Objects.isNull(originalPoolDate)
                    || candidate.getTargetPlanDate().isBefore(originalPoolDate)) {
                return candidate.getTargetPlanDate();
            }
            return originalPoolDate;
        }
        if (Objects.nonNull(candidate.getPoolDate())) {
            // 没有新的权威目标日期时，部分成功和跨日在机继续保留已登记来源池。
            return candidate.getPoolDate();
        }
        Integer delayDays = candidate.getSku().getDelayDays();
        int normalizedDelayDays = Objects.isNull(delayDays) ? 0 : Math.max(0, delayDays);
        return windowStartDate.plusDays(normalizedDelayDays);
    }

    /**
     * 将窗口内实际生效的胎胚最早可供时间转换为对应班次业务日期。
     *
     * <p>班次定位使用左闭右开时间区间，日期归属严格读取班次 workDate，确保跨零点晚班
     * 仍归入下一业务日。窗口外时间不在此处调整日期池，继续复用现有超窗拦截规则。</p>
     *
     * @param context 排程上下文
     * @param earliestLhTime 当前实际生效的胎胚最早可供硫化时间
     * @return 窗口内命中班次的业务日期；未命中或时间未生效时返回 null
     */
    private LocalDate resolveEarliestLhPoolDate(LhScheduleContext context,
                                                Date earliestLhTime) {
        if (Objects.isNull(context) || Objects.isNull(earliestLhTime)) {
            return null;
        }
        LhShiftConfigVO earliestLhShift = NewSpecEmbryoAvailableTimeResolver
                .resolveProductionShift(context.getScheduleWindowShifts(), earliestLhTime);
        if (Objects.isNull(earliestLhShift) || Objects.isNull(earliestLhShift.getWorkDate())) {
            return null;
        }
        return earliestLhShift.getWorkDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 在现有候选池日期上叠加胎胚最早可供业务日下限。
     *
     * @param basePoolDate 现有规则计算出的候选池日期
     * @param earliestLhPoolDate 胎胚最早可供时间对应业务日期
     * @return 本轮实际写入日期池 Map 的日期，只允许相对现有日期向后推迟
     */
    private LocalDate resolveEffectivePoolDate(LocalDate basePoolDate,
                                               LocalDate earliestLhPoolDate) {
        if (Objects.nonNull(earliestLhPoolDate)
                && earliestLhPoolDate.isAfter(basePoolDate)) {
            return earliestLhPoolDate;
        }
        return basePoolDate;
    }

    private void sortPoolCandidates(LhScheduleContext context,
                                    List<DailyNewSpecCandidate> poolCandidates) {
        if (CollectionUtils.isEmpty(poolCandidates)) {
            return;
        }
        List<SkuScheduleDTO> orderedSkuList = new ArrayList<SkuScheduleDTO>(poolCandidates.size());
        Map<SkuScheduleDTO, DailyNewSpecCandidate> candidateMap =
                new IdentityHashMap<SkuScheduleDTO, DailyNewSpecCandidate>(poolCandidates.size());
        for (DailyNewSpecCandidate candidate : poolCandidates) {
            orderedSkuList.add(candidate.getSku());
            candidateMap.put(candidate.getSku(), candidate);
        }
        skuPriorityStrategy.sortNewSpecPoolByPriority(context, orderedSkuList);
        poolCandidates.clear();
        for (SkuScheduleDTO sku : orderedSkuList) {
            DailyNewSpecCandidate candidate = candidateMap.get(sku);
            if (Objects.nonNull(candidate)) {
                poolCandidates.add(candidate);
            }
        }
    }
}
