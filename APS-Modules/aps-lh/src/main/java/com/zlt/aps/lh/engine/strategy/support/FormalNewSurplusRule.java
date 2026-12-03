package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.enums.ConstructionStageEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.LhScheduleSceneTypeEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastRecoveryService;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import org.apache.commons.lang3.StringUtils;

/**
 * 普通完全新增首次上机的硫化余量准入。
 *
 * @author APS
 * @date 2026/11/26
 */
public final class FormalNewSurplusRule {
    /**
     * 限制为静态规则入口。
     */
    private FormalNewSurplusRule() {
    }

    /**
     * 读取本批工厂参数，独立构造上下文时使用相同缺省值。
     *
     * @param context 当前排程上下文
     * @return 完全新增最小余量
     */
    public static int minimum(LhScheduleContext context) {
        return context.getScheduleConfig() == null ? LhScheduleConstant.FORMAL_NEW_MIN_SURPLUS_QTY
                : context.getScheduleConfig().getFormalNewMinSurplusQty();
    }

    /**
     * 在普通首次竞争入口判断原需求，后置复制候选须在改写余量前调用。
     *
     * @param context 当前批次的来源、结果和数量快照
     * @param sku 原始待排候选
     * @return 命中时返回用于登记未排的硫化余量，否则返回空
     */
    public static Integer blockedSurplus(LhScheduleContext context, SkuScheduleDTO sku) {
        if (sku == null || !TrialStatusEnum.FORMAL.getCode().equals(sku.getProductStatus())
                || sku.isTrial() || sku.isSmallBatchValidation()
                || ConstructionStageEnum.TRIAL.getCode().equals(sku.getConstructionStage())
                || ConstructionStageEnum.MASS_TRIAL.getCode().equals(sku.getConstructionStage())
                || (StringUtils.isNotEmpty(sku.getScheduleType())
                    && !ScheduleTypeEnum.NEW_SPEC.getCode().equals(sku.getScheduleType()))
                || ScheduleResultSceneTypeSupport.resolveNewSpecSource(context, sku) != LhScheduleSceneTypeEnum.NORMAL_NEW_SPEC) {
            return null;
        }
        EarlyProductionRuntimePlan plan = context.getEarlyProductionRuntimePlan(sku);
        int surplus = plan != null && plan.isFutureOnlyCandidate() ? plan.getFutureMonthSurplusQty()
                : context.getFutureNewSpecSurplusSnapshot().getOrDefault(sku, sku.getSurplusQty());
        if (surplus >= minimum(context) || context.isScheduleSubstitutionSku(sku)
                || context.isSpecialMaterialSpecifiedSku(sku)
                || StructureSwitchCandidateScope.owns(context, sku)
                || StructureEndingContinuationPolicy.state(context, sku) != null
                || ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku)) {
            return null;
        }
        // 同源的在机绑定或已提交正量说明该需求已经上机，后续余量不能重新触发首次门槛。
        String demandKey = context.getUnscheduledResultRuntime().getDemandKeyBySku().get(sku);
        boolean started = context.getPreScheduledMachineBindingList().stream().anyMatch(binding ->
                sameDemand(context, sku, demandKey, binding.getSku()) && binding.isCurrent(context))
                || context.getScheduleResultList().stream().anyMatch(result ->
                sameDemand(context, sku, demandKey, context.getScheduleResultSourceSkuMap().get(result))
                        && ShiftFieldUtil.resolveScheduledQty(result) > 0);
        return started ? null : surplus;
    }

    /**
     * 比较候选或派生副本所属原始需求。
     *
     * @param context 原需求身份映射
     * @param sku 首次选机候选
     * @param demandKey 已登记的原始需求标识
     * @param source 已上机结果来源
     * @return 两者来自同一需求时返回真
     */
    private static boolean sameDemand(LhScheduleContext context, SkuScheduleDTO sku, String demandKey,
                                      SkuScheduleDTO source) {
        return source == sku || (demandKey != null && demandKey.equals(
                context.getUnscheduledResultRuntime().getDemandKeyBySku().get(source)));
    }
}
