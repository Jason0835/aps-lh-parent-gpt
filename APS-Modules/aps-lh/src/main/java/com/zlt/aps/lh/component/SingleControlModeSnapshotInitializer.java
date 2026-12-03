package com.zlt.aps.lh.component;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.enums.SingleControlMachineModeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 单控机台模式快照初始化器。
 *
 * <p>在 S4.3 完成续作/新增分类后执行一次，冻结 SKU 进入本次排程时的目标量和单模/双模模式。
 * 后续排产会持续修改待排量、目标量和待排列表，因此所有策略只能读取该快照，不能重新统计。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class SingleControlModeSnapshotInitializer {

    /** 通用单模最大初始目标量 */
    private static final int SINGLE_SIDE_MAX_TARGET_QTY = 4;

    /**
     * 初始化本次排程的单控模式快照。
     *
     * @param context 排程上下文
     */
    public void initialize(LhScheduleContext context) {
        if (Objects.isNull(context) || context.isSingleControlModeSnapshotInitialized()) {
            return;
        }
        List<SkuScheduleDTO> scheduleSkuList = collectScheduleSkus(context);
        Map<String, SkuScheduleDTO> uniqueSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(scheduleSkuList.size());
        Map<String, Integer> initialTargetQtyMap = context.getSingleControlInitialTargetQtyMap();
        for (SkuScheduleDTO sku : scheduleSkuList) {
            if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
                continue;
            }
            String skuKey = LhSingleControlMachineUtil.buildSkuModeKey(sku);
            uniqueSkuMap.putIfAbsent(skuKey, sku);
            // 满排模式下 targetScheduleQty 可能是窗口理论产能，并不等于本轮真实可消费量。
            // 单控模式必须冻结 SKU 进入排产链路时已经初始化的实际消费账本；只有严格目标量、
            // 停产收尾这类明确业务目标才继续采用 targetScheduleQty，避免 3 条正规 SKU 被理论产能误判为双模。
            initialTargetQtyMap.putIfAbsent(skuKey, resolveInitialTargetQty(context, sku));
        }

        for (Map.Entry<String, SkuScheduleDTO> entry : uniqueSkuMap.entrySet()) {
            SkuScheduleDTO sku = entry.getValue();
            int initialTargetQty = initialTargetQtyMap.getOrDefault(entry.getKey(), 0);
            // 单控粒度只由排程开始时冻结的真实待排量决定，所有施工阶段使用同一4条边界。
            // 多个试制SKU同时待排只参与SKU竞争，不得把大余量SKU重新降为单边模式。
            SingleControlMachineModeEnum mode = modeForTargetQty(initialTargetQty);
            context.getSingleControlModeSnapshotMap().put(entry.getKey(), mode);
            log.info("单控机台模式冻结, factoryCode: {}, batchNo: {}, materialCode: {}, constructionStage: {}, "
                            + "initialTargetQty: {}, mode: {}, rule: {}",
                    context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getConstructionStage(),
                    initialTargetQty, mode.getDescription(), "初始待排量4条边界");
        }
        context.setSingleControlModeSnapshotInitialized(true);
        log.info("单控机台模式快照初始化完成, factoryCode: {}, batchNo: {}, skuCount: {}",
                context.getFactoryCode(), context.getBatchNo(), uniqueSkuMap.size());
    }

    /**
     * 在续作分类阶段预判运行侧是否必须整机配对，沿用正式冻结的初始数量口径。
     *
     * @param context 当前批次的数量账本及冻结快照
     * @param sku 待补入首班的续作来源
     * @return 本次排程的单控数量粒度
     */
    public static SingleControlMachineModeEnum previewMode(LhScheduleContext context, SkuScheduleDTO sku) {
        SingleControlMachineModeEnum frozen = LhSingleControlMachineUtil.resolveFrozenMode(context, sku);
        if (frozen != null) {
            return frozen;
        }
        Integer initial = context.getSingleControlInitialTargetQtyMap()
                .get(LhSingleControlMachineUtil.buildSkuModeKey(sku));
        return modeForTargetQty(initial == null ? resolveInitialTargetQty(context, sku) : initial);
    }

    /**
     * 将本轮初始待排量映射为单控数量粒度。
     *
     * @param initialTargetQty 首次分班前的实际待排量
     * @return 单边或整机模式
     */
    private static SingleControlMachineModeEnum modeForTargetQty(int initialTargetQty) {
        return initialTargetQty <= SINGLE_SIDE_MAX_TARGET_QTY
                ? SingleControlMachineModeEnum.SINGLE_SIDE : SingleControlMachineModeEnum.WHOLE_PAIR;
    }

    /**
     * 汇总续作、普通新增和历史指定独立需求，保持原列表顺序并共享同一物料状态模式键。
     *
     * @param context 排程上下文
     * @return 本次排程待处理SKU列表
     */
    private List<SkuScheduleDTO> collectScheduleSkus(LhScheduleContext context) {
        int initialCapacity = context.getContinuousSkuList().size() + context.getNewSpecSkuList().size()
                + context.getPreviousAlternateTrialDemandList().size();
        List<SkuScheduleDTO> result = new ArrayList<SkuScheduleDTO>(Math.max(initialCapacity, 4));
        if (!CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            result.addAll(context.getContinuousSkuList());
        }
        if (!CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            result.addAll(context.getNewSpecSkuList());
        }
        // 无窗口日计划的历史指定需求不在普通新增池中，但同样必须在首次扣账前冻结真实数量粒度。
        result.addAll(context.getPreviousAlternateTrialDemandList());
        return result;
    }

    /**
     * 解析单控模式冻结使用的本轮初始待排量。
     * <p>优先使用进入排产链路时的实际硫化余量（surplusQty），不使用代表窗口理论产能的
     * targetScheduleQty。试制 SKU 的 strictTargetQty=true 会使实际消费账本被初始化为
     * targetScheduleQty（理论窗口产能），但模式冻结只关心实际待排量，不关心满排理论产能。
     * 只有在 surplusQty 为 0 的特殊场景（停产收尾、胎胚库存收尾等）才回退到严格目标量。</p>
     *
     * @param context 排程上下文
     * @param sku 待冻结SKU
     * @return 实际硫化余量、特殊场景下的严格业务目标量；账本缺失等异常场景返回 0
     */
    private static int resolveInitialTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        // 优先使用实际硫化余量，避免满排模式下理论窗口产能覆盖实际待排量
        int surplusQty = Math.max(0, sku.getSurplusQty());
        if (surplusQty > 0) {
            return surplusQty;
        }
        // surplusQty 为 0 时，可能是停产收尾或胎胚库存收尾等特殊场景，
        // 此时 targetScheduleQty 已经被上游设置为明确业务目标量，可以使用。
        if (sku.isStrictTargetQty() || context.isStopProductionMode()) {
            return Math.max(0, sku.resolveTargetScheduleQty());
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus());
        Integer productionRemainingQty = context.getSkuProductionRemainingQtyMap().get(skuKey);
        if (Objects.nonNull(productionRemainingQty)) {
            return Math.max(0, productionRemainingQty);
        }
        // 账本缺失属于异常场景：此时实际待排量按 0 处理，冻结为单边模式，不再阻断整批排程。
        // 本方法只关心实际待排量，不采用代表窗口理论产能的 targetScheduleQty，故此处不回退到理论目标量。
        log.warn("单控模式冻结账本缺失，按实际待排量0冻结单边模式, factoryCode: {}, batchNo: {}, materialCode: {}, productStatus: {}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus());
        return 0;
    }
}
