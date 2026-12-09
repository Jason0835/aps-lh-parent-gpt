package com.zlt.aps.lh.component;

import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationState;

import com.zlt.aps.lh.engine.strategy.support.RepairPlanResult;
import com.zlt.aps.lh.service.impl.LhRepairPlanScheduleService;
import com.zlt.aps.lh.service.impl.LhPlannedRepairResolver;
import com.zlt.aps.lh.util.FirstInspectionTimingMode;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ConstructionStageEnum;
import com.zlt.aps.lh.api.enums.ScheduleTargetModeEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.SkuScheduleSourceTypeEnum;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.api.enums.SkuTagEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.context.EmbryoStockConsumeLedger;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.impl.LhCleaningOverlapResolver;
import com.zlt.aps.lh.service.impl.LhCleaningRepairOverlapPolicy;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionRuntimePlan;
import com.zlt.aps.lh.engine.strategy.IMachineMatchStrategy;
import com.zlt.aps.lh.engine.strategy.IMouldChangeBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.support.NewSpecEmbryoAvailableTimeResolver;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanOverlapResult;
import com.zlt.aps.lh.engine.strategy.support.EquipmentPlanTimeline;
import com.zlt.aps.lh.service.impl.LhEquipmentPlanTimelineResolver;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchSchedulingPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchFirstShiftQuantityPolicy;
import com.zlt.aps.lh.engine.strategy.support.ChangeoverFirstShiftQuantityPolicy;
import com.zlt.aps.lh.util.CleaningScheduleRuleUtil;
import com.zlt.aps.lh.util.FirstInspectionAllocationUtil;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.MachineStatusUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.ShiftProductionControlUtil;
import com.zlt.aps.lh.util.SkuDailyPlanQuotaUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuLhCapacity;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;

import javax.annotation.Resource;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 排产目标量解析器。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>统一承载“按需求排产”和“按产能满排”的目标量口径；</li>
 *   <li>根据 SKU 待排量、日计划账本、严格目标量、窗口理论产能和机台实际可用窗口收敛目标量；</li>
 *   <li>为结构五天内收尾、单机台满排、收尾上调和多机台产能评估提供同一套容量计算入口。</li>
 * </ul>
 *
 * <p>注意：该组件只计算目标量或产能上限，不直接修改排程结果；调用方负责把目标量写回 SKU 并消费账本。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class TargetScheduleQtyResolver {

    /**
     * 回裁时间计算复用置换容量解析器，无实例运行态。
     */
    private final LhCleaningOverlapResolver cleaningOverlapResolver = new LhCleaningOverlapResolver();

    /** 目标量预演与正式切换共用精度重叠时间解析，不登记维护或生产资源。 */
    @Resource
    private LhEquipmentPlanTimelineResolver equipmentPlanTimelineResolver = new LhEquipmentPlanTimelineResolver();

    /** 普通双模的数量归整单位。 */
    private static final int DOUBLE_MOULD_QTY = 2;

    /** 胎胚库存账本key分隔符 */
    private static final String EMBRYO_STOCK_LEDGER_KEY_SEPARATOR = "_";
    /** 未命中胎胚库存账本时的无限制标记 */
    private static final int NO_EMBRYO_STOCK_LEDGER_LIMIT = -1;

    /**
     * 独立份额准入与首次冻结，实际消费仍由本解析器统一处理。
     */
    private final SharedEmbryoEndingQuotaPolicy sharedEmbryoEndingQuotaPolicy;

    /**
     * 保留既有直接构造入口，不通过容器查找失败推断业务默认值。
     */
    public TargetScheduleQtyResolver() {
        this(new SharedEmbryoEndingQuotaPolicy());
    }

    /**
     * 生产环境由容器注入同一份额规则组件。
     *
     * @param sharedEmbryoEndingQuotaPolicy 独立份额规则
     */
    @Autowired
    public TargetScheduleQtyResolver(SharedEmbryoEndingQuotaPolicy sharedEmbryoEndingQuotaPolicy) {
        this.sharedEmbryoEndingQuotaPolicy = sharedEmbryoEndingQuotaPolicy;
    }

    @Resource
    private IMachineMatchStrategy machineMatchStrategy;

    /**
     * 只读复核已加载的减量索引，覆盖S4.3普通候选池之外的独立实机来源。
     */
    @Lazy
    @Resource
    private SkuDecrementChecker skuDecrementChecker;

    @Resource
    private IMouldChangeBalanceStrategy mouldChangeBalanceStrategy;

    /**
     * 解析 SKU 的初始目标排产量。
     * <p>非满排模式（按需求排产）：目标量 = 待排量；窗口总量封顶交由日计划账本消费链路约束。</p>
     * <p>满排模式（按产能满排）：目标量 = min(待排量, 理论窗口产能上限)。</p>
     * <p>后半段无计划的单胎胚或非共用胎胚正库存收尾先保留库存需求，实际份额延后统一冻结。
     * 胎胚收尾或交班已停产且无本轮可用胎胚时，所有实机来源均无生产目标。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 初始目标排产量
     */
    public int resolveInitialTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || PendingSkuUnscheduledRule.isEndingWithoutStock(context, sku)) {
            return 0;
        }
        // 此时份额尚未冻结，仅保留库存需求；实机准入后仍按同胎胚份额统一覆盖。
        if (EmbryoEndingStockAdmissionPolicy.isEligible(context, sku)) {
            return context.getEmbryoRealtimeStockMap().get(sku.getEmbryoCode());
        }
        int pendingQty = Math.max(0, sku.getPendingQty());
        if (pendingQty <= 0) {
            return 0;
        }
        int upperLimitQty;
        // 试制/收尾等严格目标量 SKU 按 dayN 与余量控制，不允许为了补满班次突破目标量。
        if (sku.isStrictTargetQty()) {
            int windowRemainingPlanQty = Math.max(0, sku.getWindowRemainingPlanQty());
            if (windowRemainingPlanQty > 0) {
                int surplusQty = Math.max(0, sku.getSurplusQty());
                upperLimitQty = Math.min(windowRemainingPlanQty, surplusQty);
            } else {
                upperLimitQty = pendingQty;
            }
        } else if (isFullCapacityMode(context)) {
            // 正式/量试SKU允许超出dayN补满班次，按理论窗口产能封顶。
            upperLimitQty = resolveTheoreticalWindowCapacity(context, sku);
            // 满排模式下目标量直接取窗口理论满产产能，不因 dayN 计划量较小而被钳制
            return Math.max(0, upperLimitQty);
        } else {
            // 按需求排产只保留“需求口径”，不在此阶段按窗口额度压缩目标量。
            // 欠产滚动、未来预占、窗口总量封顶统一交由日计划账本消费链路处理，
            // 避免 DTO 初始化后再次把需求量压回 dayN 额度。
            upperLimitQty = pendingQty;
        }
        return Math.max(0, Math.min(pendingQty, upperLimitQty));
    }

    /**
     * 初始化 SKU 实际排产剩余账本。
     * <p>dayN 只用于节奏判断，非收尾 SKU 的实际消费账本优先取硫化余量；严格目标量场景取业务目标量。
     * 胎胚收尾或交班已停产且无本轮可用胎胚时初始化为0，不使用原始硫化余量。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param targetQty 当前业务目标量
     * @param reason 初始化原因
     * @return 初始化后的剩余量
     */
    public int initializeProductionRemainingQty(LhScheduleContext context,
                                                SkuScheduleDTO sku,
                                                int targetQty,
                                                String reason) {
        int initialQty = PendingSkuUnscheduledRule.isEndingWithoutStock(context, sku)
                ? 0 : this.resolveInitialProductionRemainingQty(sku, targetQty);
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return initialQty;
        }
        if (EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            // 重复初始化时也清理旧正余额，副本不得绕过零库存禁排。
            return this.syncProductionRemainingQtyToTarget(context, sku, 0, reason);
        }
        Map<String, Integer> ledgerMap = context.getSkuProductionRemainingQtyMap();
        String skuKey = buildSkuKey(sku);
        context.getSkuProductionTargetQtyMap().putIfAbsent(skuKey, initialQty);
        Integer oldQty = ledgerMap.get(skuKey);
        if (Objects.nonNull(oldQty)) {
            return Math.max(0, oldQty);
        }
        ledgerMap.put(skuKey, initialQty);
        log.info("SKU实际消费账本初始化, materialCode: {}, productStatus: {}, reason: {}, surplusQty: {}, "
                        + "targetQty: {}, strictTargetQty: {}, ledgerBasis: {}, ledgerQty: {}",
                sku.getMaterialCode(), sku.getProductStatus(), reason,
                Math.max(0, sku.getSurplusQty()), Math.max(0, targetQty),
                sku.isStrictTargetQty(), shouldUseTargetQtyAsProductionLedger(sku) ? "业务目标量" : "硫化余量优先",
                initialQty);
        return initialQty;
    }

    /**
     * 解析SKU实际排产剩余量，零库存收尾不授予生产余额。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 当前 SKU 实际排产剩余量
     */
    public int resolveProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || PendingSkuUnscheduledRule.isEndingWithoutStock(context, sku)) {
            return 0;
        }
        if (Objects.isNull(context) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return resolveInitialProductionRemainingQty(sku, sku.resolveTargetScheduleQty());
        }
        Map<String, Integer> ledgerMap = context.getSkuProductionRemainingQtyMap();
        Integer remainingQty = ledgerMap.get(buildSkuKey(sku));
        if (Objects.isNull(remainingQty)) {
            return initializeProductionRemainingQty(context, sku, sku.resolveTargetScheduleQty(), "懒加载初始化");
        }
        return Math.max(0, remainingQty);
    }

    /**
     * 只读预演实际消费余量，零库存收尾返回0，不懒加载写入中心账本。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return 当前可消费余量
     */
    public int previewProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || PendingSkuUnscheduledRule.isEndingWithoutStock(context, sku)) {
            return 0;
        }
        Integer remaining = Objects.nonNull(context) && StringUtils.isNotEmpty(sku.getMaterialCode())
                ? context.getSkuProductionRemainingQtyMap().get(this.buildSkuKey(sku)) : null;
        return Objects.nonNull(remaining) ? Math.max(0, remaining)
                : this.resolveInitialProductionRemainingQty(sku, sku.resolveTargetScheduleQty());
    }

    /**
     * 只读取得正式消费之后的可追加量，同时受SKU余额和胎胚组级余额限制。
     * 不再按结果行扣减已消费量，供新增已提交后的原机后缀使用。
     *
     * @param context 已完成前序正式消费的上下文
     * @param sku 原共享需求
     * @return 仍可消费的真实余额
     */
    public int previewEffectiveProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        int remaining = this.previewProductionRemainingQty(context, sku);
        int embryoRemaining = this.resolveEmbryoStockLedgerRemainingQty(context, sku);
        return embryoRemaining < 0 ? remaining : Math.min(remaining, embryoRemaining);
    }

    /**
     * 只读解析候选生命周期、窗口收口及班次9需要保留的真实需求余量。
     * <p>未激活未来候选的零生产账本表示路由隔离，并非已排完；读取冻结的未来月余量，
     * 扣除同物料同状态实际结果。其余需求仍使用实际消费账本，不重复扣已消费量。</p>
     * @param context 排程上下文
     * @param sku 原需求对象
     * @return 未完成需求量；不授予排产资格
     */
    public int previewUnfulfilledProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        Integer inactiveFutureDemandQty = Objects.isNull(context)
                ? null : context.resolveInactiveFutureDemandQty(sku);
        if (Objects.nonNull(inactiveFutureDemandQty)) {
            int scheduledQty = context.getScheduleResultList().stream()
                    .filter(Objects::nonNull)
                    .filter(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                            && StringUtils.equals(sku.getProductStatus(), result.getProductStatus()))
                    .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
            return Math.max(0, inactiveFutureDemandQty - scheduledQty);
        }
        return this.previewProductionRemainingQty(context, sku);
    }

    /**
     * 将 SKU 实际消费账本同步到指定目标量。
     * <p>目标量调整只改变账本总目标，必须保留同一“物料+产品状态”已经消费的数量。
     * 续作、新增、换活字块会在不同阶段重复进入收尾目标量解析，禁止后进入阶段把
     * 前一阶段已扣减的数量重新加回；胎胚收尾零库存时禁止任何正目标恢复。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param targetQty 目标量
     * @param reason 同步原因
     * @return 同步后的剩余量
     */
    public int syncProductionRemainingQtyToTarget(LhScheduleContext context,
                                                  SkuScheduleDTO sku,
                                                  int targetQty,
                                                  String reason) {
        if (EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            // 历史前料、普通余量归整和副本恢复都不能重新授予零库存生产余额。
            String skuKey = this.buildSkuKey(sku);
            context.getSkuProductionTargetQtyMap().put(skuKey, 0);
            context.getSkuProductionRemainingQtyMap().put(skuKey, 0);
            sku.setStrictTargetQty(true);
            sku.setTargetScheduleQty(0);
            sku.setRemainingScheduleQty(0);
            return 0;
        }
        StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy.state(context, sku);
        int resolvedTargetQty = structureEnding != null && structureEnding.getLegalTargetQty() != null
                ? structureEnding.getLegalTargetQty() : Math.max(0, targetQty);
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return resolvedTargetQty;
        }
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            // 通用数量收敛不得覆盖分摊额度；已消费量由独立实际消费账本保留。
            return this.syncEmbryoStockEndingProductionRemainingQty(context, sku,
                    this.resolveEmbryoStockSkuQuotaLimit(context, sku));
        }
        String skuKey = buildSkuKey(sku);
        Map<String, Integer> remainingQtyMap = context.getSkuProductionRemainingQtyMap();
        Map<String, Integer> targetQtyMap = context.getSkuProductionTargetQtyMap();
        Integer oldRemainingQtyValue = remainingQtyMap.get(skuKey);
        Integer oldTargetQtyValue = targetQtyMap.get(skuKey);
        int consumedQty = this.resolveOrdinaryConsumedQty(sku, resolvedTargetQty, oldRemainingQtyValue, oldTargetQtyValue);
        int synchronizedRemainingQty = Math.max(0, resolvedTargetQty - consumedQty);
        targetQtyMap.put(skuKey, resolvedTargetQty);
        remainingQtyMap.put(skuKey, synchronizedRemainingQty);
        log.info("SKU实际消费账本同步, materialCode: {}, productStatus: {}, reason: {}, "
                        + "原账本目标: {}, 原账本剩余: {}, 已消费: {}, 新账本目标: {}, 同步后剩余: {}",
                sku.getMaterialCode(), sku.getProductStatus(), reason, oldTargetQtyValue,
                oldRemainingQtyValue, consumedQty, resolvedTargetQty, synchronizedRemainingQty);
        return synchronizedRemainingQty;
    }

    /**
     * 预估普通原机组切换为严格目标后的可消费余额，与正式同步共用已消费量口径。
     *
     * @param context 尚未提交本组结果的排程上下文
     * @param sku 普通硫化余量来源
     * @param targetQty 按真实原机数量单位归整的目标
     * @return 扣除历史实际消费后的可分配余额
     */
    public int previewOrdinaryRemainingAtTarget(LhScheduleContext context, SkuScheduleDTO sku, int targetQty) {
        String key = this.buildSkuKey(sku);
        int consumed = this.resolveOrdinaryConsumedQty(sku, targetQty, context.getSkuProductionRemainingQtyMap().get(key),
                context.getSkuProductionTargetQtyMap().get(key));
        return Math.max(0, targetQty - consumed);
    }

    /**
     * 按调整前的账本计算已消费量，尚未建立旧目标时没有历史消费。
     *
     * @param sku 来源物料
     * @param targetQty 拟同步目标
     * @param oldRemaining 旧账本余额
     * @param oldTarget 旧账本总目标
     * @return 已实际消费的数量
     */
    private int resolveOrdinaryConsumedQty(SkuScheduleDTO sku, int targetQty, Integer oldRemaining, Integer oldTarget) {
        if (oldTarget == null) {
            return 0;
        }
        int remaining = oldRemaining == null ? this.resolveInitialProductionRemainingQty(sku, targetQty) : oldRemaining;
        return Math.max(0, oldTarget - Math.max(0, remaining));
    }

    /**
     * 统一应用 SKU 目标量并同步实际消费账本。
     * <p>排产策略重新计算目标量时，必须同时更新 DTO 目标量、DTO 剩余量和上下文消费账本，
     * 避免后续结果收敛仍按旧账本把有效计划裁剪为0。账本同步会保留同一物料和产品状态已经
     * 消费的数量，因此重复进入续作、收尾或新增阶段时不会把已排数量重新加回。</p>
     * <p>{@code pendingQty} 属于各排产场景的待排队列口径，由调用方按业务语义单独维护，
     * 本方法不修改该字段。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param targetQty 新目标量
     * @param reason 同步原因
     * @return 保留已消费量后的实际剩余量
     */
    public int applyProductionTargetState(LhScheduleContext context,
                                          SkuScheduleDTO sku,
                                          int targetQty,
                                          String reason) {
        StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy.state(context, sku);
        int resolvedTargetQty = structureEnding != null && structureEnding.getLegalTargetQty() != null
                ? structureEnding.getLegalTargetQty() : Math.max(0, targetQty);
        if (Objects.isNull(sku)) {
            return resolvedTargetQty;
        }
        sku.setTargetScheduleQty(resolvedTargetQty);
        int synchronizedRemainingQty = this.syncProductionRemainingQtyToTarget(
                context, sku, resolvedTargetQty, reason);
        sku.setRemainingScheduleQty(synchronizedRemainingQty);
        return synchronizedRemainingQty;
    }

    /**
     * 抬高续作窗口目标下限，同时保留非严格场景独立的真实消费预算。
     * 窗口产能只决定本轮目标，不得把更大的硫化余量账本压低；重复调用保留已经消费的数量。
     * 严格目标、试制和严格欠产仍使用既有业务目标口径。
     *
     * @param context 本批真实消费账本
     * @param sku 当前续作物料及状态
     * @param floorTargetQty 已计算的窗口目标下限
     * @param reason 同步原因
     * @return 保留已消费量后的真实剩余量
     */
    public int applyContinuationTargetFloor(LhScheduleContext context, SkuScheduleDTO sku,
            int floorTargetQty, String reason) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())
                || this.shouldUseTargetQtyAsProductionLedger(sku)) {
            return this.applyProductionTargetState(context, sku, floorTargetQty, reason);
        }
        this.initializeProductionRemainingQty(context, sku, sku.resolveTargetScheduleQty(), reason);
        int ledgerTargetQty = Math.max(context.getSkuProductionTargetQtyMap().get(this.buildSkuKey(sku)),
                this.resolveInitialProductionRemainingQty(sku, floorTargetQty));
        sku.setTargetScheduleQty(Math.max(0, floorTargetQty));
        int remainingQty = this.syncProductionRemainingQtyToTarget(context, sku, ledgerTargetQty, reason);
        sku.setRemainingScheduleQty(remainingQty);
        return remainingQty;
    }

    /**
     * 将 SKU 实际消费账本收敛到指定剩余量。
     * <p>该方法用于前置补满规则曾放大目标、但真实物理收尾块必须回到严格硫化余量的场景。
     * 参数是“尚可排数量”而不是“总目标量”，因此需要用已消费量反推新的账本总目标；禁止复用
     * {@link #syncProductionRemainingQtyToTarget(LhScheduleContext, SkuScheduleDTO, int, String)}，
     * 否则跨日续排会把剩余量再次扣除历史消费量并错误归零。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param remainingQty 尚可排数量
     * @param reason 同步原因
     * @return 同步后的剩余量
     */
    public int syncProductionRemainingQtyToRemaining(LhScheduleContext context,
                                                     SkuScheduleDTO sku,
                                                     int remainingQty,
                                                     String reason) {
        if (EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            return this.syncProductionRemainingQtyToTarget(context, sku, 0, reason);
        }
        StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy.state(context, sku);
        if (structureEnding != null && structureEnding.getLegalTargetQty() != null) {
            // 派生候选只同步同一余额，禁止把已消费前缀再次当作新的待排需求。
            return this.syncProductionRemainingQtyToTarget(context, sku, structureEnding.getLegalTargetQty(), reason);
        }
        int resolvedRemainingQty = Math.max(0, remainingQty);
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return resolvedRemainingQty;
        }
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            // 通用数量收敛不得覆盖分摊额度；已消费量由独立实际消费账本保留。
            return this.syncEmbryoStockEndingProductionRemainingQty(context, sku,
                    this.resolveEmbryoStockSkuQuotaLimit(context, sku));
        }
        String skuKey = buildSkuKey(sku);
        Map<String, Integer> remainingQtyMap = context.getSkuProductionRemainingQtyMap();
        Map<String, Integer> targetQtyMap = context.getSkuProductionTargetQtyMap();
        int oldRemainingQty = Math.max(0, remainingQtyMap.getOrDefault(skuKey, resolvedRemainingQty));
        int oldTargetQty = Math.max(oldRemainingQty, targetQtyMap.getOrDefault(skuKey, oldRemainingQty));
        int consumedQty = Math.max(0, oldTargetQty - oldRemainingQty);
        int synchronizedTargetQty = consumedQty + resolvedRemainingQty;
        targetQtyMap.put(skuKey, synchronizedTargetQty);
        remainingQtyMap.put(skuKey, resolvedRemainingQty);
        log.info("SKU实际消费账本按剩余量收敛, materialCode: {}, productStatus: {}, reason: {}, "
                        + "原账本目标: {}, 原账本剩余: {}, 已消费: {}, 新账本目标: {}, 同步后剩余: {}",
                sku.getMaterialCode(), sku.getProductStatus(), reason, oldTargetQty,
                oldRemainingQty, consumedQty, synchronizedTargetQty, resolvedRemainingQty);
        return resolvedRemainingQty;
    }

    /**
     * 胎胚收尾同组跨物料互转后，把互转量在SKU内部额度之间重新分配。
     * <p>本轮已冻结独立收尾身份时拒绝互转；其他既有硬目标对象的互转只是同组胎胚库存的再分配，组级总量不变：转出方SKU额度、实际消费账本和日计划
     * 剩余同步减少，接收方同步增加，保证后续严格收口、账本裁剪和组级胎胚账本扣减都按
     * 互转后的真实归属执行，避免接收方结果被回裁或组级库存少扣。</p>
     *
     * @param context 排程上下文
     * @param donorSku 转出方SKU
     * @param receiverSku 接收方SKU
     * @param transferQty 互转数量（组级口径，单控整机需传入L/R两侧合计）
     * @param scene 调用场景
     * @return true-重分配成功；false-SKU不在胎胚库存硬目标集合或互转量不合法
     */
    public boolean reallocateEmbryoStockSkuQuota(LhScheduleContext context,
                                                 SkuScheduleDTO donorSku,
                                                 SkuScheduleDTO receiverSku,
                                                 int transferQty,
                                                 String scene) {
        if (transferQty <= 0 || Objects.isNull(context) || Objects.isNull(donorSku)
                || Objects.isNull(receiverSku) || StringUtils.isEmpty(donorSku.getMaterialCode())
                || StringUtils.isEmpty(receiverSku.getMaterialCode())) {
            return false;
        }
        if (this.isSharedEmbryoStockEnding(context, donorSku)
                || this.isSharedEmbryoStockEnding(context, receiverSku)) {
            return false;
        }
        String donorKey = buildSkuKey(donorSku);
        String receiverKey = buildSkuKey(receiverSku);
        // 只有双方都命中胎胚库存硬目标时，互转才允许改变SKU内部额度归属。
        if (!context.getEmbryoStockHardTargetMaterialSet().contains(donorKey)
                || !context.getEmbryoStockHardTargetMaterialSet().contains(receiverKey)) {
            log.warn("胎胚收尾跨物料互转额度重分配跳过, scene: {}, 转出物料: {}, 接收物料: {}, 互转量: {}, "
                            + "原因: 存在未命中胎胚库存硬目标的SKU",
                    scene, donorSku.getMaterialCode(), receiverSku.getMaterialCode(), transferQty);
            return false;
        }
        Map<String, Integer> quotaMap = context.getEmbryoStockSkuQuotaMap();
        int donorQuota = Math.max(0, Objects.isNull(quotaMap.get(donorKey)) ? 0 : quotaMap.get(donorKey));
        int receiverQuota = Math.max(0, Objects.isNull(quotaMap.get(receiverKey)) ? 0 : quotaMap.get(receiverKey));
        Map<String, Integer> remainingMap = context.getSkuProductionRemainingQtyMap();
        int donorRemaining = Math.max(0, Objects.isNull(remainingMap.get(donorKey))
                ? donorQuota : remainingMap.get(donorKey));
        int receiverRemaining = Math.max(0, Objects.isNull(remainingMap.get(receiverKey))
                ? receiverQuota : remainingMap.get(receiverKey));
        Set<SkuScheduleDTO> donorAliasSet = collectSkuAliases(context, donorSku, donorKey);
        Set<SkuScheduleDTO> receiverAliasSet = collectSkuAliases(context, receiverSku, receiverKey);
        int donorDailyRemaining = resolveMinimumDailyRemainingQty(donorAliasSet);
        long receiverQuotaAfterTransfer = (long) receiverQuota + transferQty;
        long receiverRemainingAfterTransfer = (long) receiverRemaining + transferQty;
        // 先完整校验所有中心账本和运行态副本，再一次性落账；禁止部分转移后返回成功或中途失败留下脏数据。
        if (transferQty > donorQuota || transferQty > donorRemaining
                || (donorDailyRemaining >= 0 && transferQty > donorDailyRemaining)
                || receiverQuotaAfterTransfer > Integer.MAX_VALUE
                || receiverRemainingAfterTransfer > Integer.MAX_VALUE) {
            log.warn("胎胚收尾跨物料互转额度重分配跳过, scene: {}, 转出物料: {}, 接收物料: {}, "
                            + "互转量: {}, 转出额度: {}, 转出账本剩余: {}, 转出日计划最小剩余: {}, "
                            + "原因: 中心账本或运行态日计划不足以完成整笔互转",
                    scene, donorSku.getMaterialCode(), receiverSku.getMaterialCode(), transferQty,
                    donorQuota, donorRemaining, donorDailyRemaining);
            return false;
        }
        int newDonorQuota = donorQuota - transferQty;
        int newReceiverQuota = (int) receiverQuotaAfterTransfer;
        int newDonorRemaining = donorRemaining - transferQty;
        int newReceiverRemaining = (int) receiverRemainingAfterTransfer;
        quotaMap.put(donorKey, newDonorQuota);
        quotaMap.put(receiverKey, newReceiverQuota);
        remainingMap.put(donorKey, newDonorRemaining);
        remainingMap.put(receiverKey, newReceiverRemaining);
        context.getSkuProductionTargetQtyMap().put(donorKey, newDonorQuota);
        context.getSkuProductionTargetQtyMap().put(receiverKey, newReceiverQuota);
        // 同一物料多机台会持有独立SKU副本；日计划Map可能共享也可能独立，按对象身份去重后同步一次。
        adjustEndingDailyQuotaDelta(donorAliasSet, -transferQty);
        adjustEndingDailyQuotaDelta(receiverAliasSet, transferQty);
        int donorLedgerRemaining = resolveEmbryoStockLedgerRemainingQty(context, donorSku);
        int receiverLedgerRemaining = resolveEmbryoStockLedgerRemainingQty(context, receiverSku);
        syncSkuAliases(donorAliasSet, newDonorQuota, newDonorRemaining, donorLedgerRemaining);
        syncSkuAliases(receiverAliasSet, newReceiverQuota, newReceiverRemaining, receiverLedgerRemaining);
        log.info("胎胚收尾跨物料互转额度重分配完成, scene: {}, 互转量: {}, 转出物料: {}, "
                        + "转出额度: {}->{}, 转出账本剩余: {}->{}, 接收物料: {}, 接收额度: {}->{}, "
                        + "接收账本剩余: {}->{}",
                scene, transferQty, donorSku.getMaterialCode(), donorQuota, newDonorQuota,
                donorRemaining, newDonorRemaining, receiverSku.getMaterialCode(), receiverQuota,
                newReceiverQuota, receiverRemaining, newReceiverRemaining);
        return true;
    }

    /**
     * 收集同一物料状态在排程上下文中的全部运行态SKU副本。
     * <p>续作多机台会复制SKU对象，严格收口、结果校验和日计划消费可能读取不同副本，
     * 因此跨物料互转不能只修改当前结果关联的一个对象。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前结果来源SKU
     * @param skuKey 物料状态键
     * @return 按对象身份去重的SKU副本集合
     */
    private Set<SkuScheduleDTO> collectSkuAliases(LhScheduleContext context,
                                                  SkuScheduleDTO sourceSku,
                                                  String skuKey) {
        Set<SkuScheduleDTO> aliasSet = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(8));
        addSkuAlias(aliasSet, sourceSku, skuKey);
        if (!CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            context.getContinuousSkuList().forEach(sku -> addSkuAlias(aliasSet, sku, skuKey));
        }
        if (!CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            context.getNewSpecSkuList().forEach(sku -> addSkuAlias(aliasSet, sku, skuKey));
        }
        if (!CollectionUtils.isEmpty(context.getAllSkuScheduleDtoMap())) {
            context.getAllSkuScheduleDtoMap().values()
                    .forEach(sku -> addSkuAlias(aliasSet, sku, skuKey));
        }
        if (!CollectionUtils.isEmpty(context.getScheduleResultSourceSkuMap())) {
            context.getScheduleResultSourceSkuMap().values()
                    .forEach(sku -> addSkuAlias(aliasSet, sku, skuKey));
        }
        if (!CollectionUtils.isEmpty(context.getStructureSkuMap())) {
            context.getStructureSkuMap().values().stream()
                    .filter(list -> !CollectionUtils.isEmpty(list))
                    .flatMap(List::stream)
                    .forEach(sku -> addSkuAlias(aliasSet, sku, skuKey));
        }
        return aliasSet;
    }

    /**
     * 当前SKU与目标物料状态一致时加入副本集合。
     *
     * @param aliasSet 副本集合
     * @param sku 待检查SKU
     * @param skuKey 目标物料状态键
     */
    private void addSkuAlias(Set<SkuScheduleDTO> aliasSet, SkuScheduleDTO sku, String skuKey) {
        if (Objects.nonNull(sku) && StringUtils.equals(skuKey, buildSkuKey(sku))) {
            aliasSet.add(sku);
        }
    }

    /**
     * 解析全部非空日计划副本中的最小剩余额度，用于整笔互转预校验。
     *
     * @param aliasSet SKU运行态副本集合
     * @return 最小剩余额度；全部副本都没有日计划账本时返回-1
     */
    private int resolveMinimumDailyRemainingQty(Set<SkuScheduleDTO> aliasSet) {
        Set<Map<LocalDate, SkuDailyPlanQuotaDTO>> quotaMapSet = Collections.newSetFromMap(
                new IdentityHashMap<Map<LocalDate, SkuDailyPlanQuotaDTO>, Boolean>(4));
        int minimumRemainingQty = Integer.MAX_VALUE;
        for (SkuScheduleDTO alias : aliasSet) {
            if (Objects.nonNull(alias) && !CollectionUtils.isEmpty(alias.getDailyPlanQuotaMap())
                    && quotaMapSet.add(alias.getDailyPlanQuotaMap())) {
                minimumRemainingQty = Math.min(minimumRemainingQty,
                        SkuDailyPlanQuotaUtil.sumRemainingQty(alias.getDailyPlanQuotaMap()));
            }
        }
        return minimumRemainingQty == Integer.MAX_VALUE ? -1 : minimumRemainingQty;
    }

    /**
     * 按互转量调整全部SKU副本的日计划运行态剩余额度。
     * <p>接收方增加互转量，转出方减少互转量；减少时从首个仍有剩余额度的日计划条目开始扣减，
     * 避免单个条目出现负数。共享同一个日计划Map的多机台副本只调整一次。</p>
     *
     * @param aliasSet SKU运行态副本集合
     * @param deltaQty 互转调整量（正数增加、负数减少）
     */
    private void adjustEndingDailyQuotaDelta(Set<SkuScheduleDTO> aliasSet, int deltaQty) {
        if (CollectionUtils.isEmpty(aliasSet) || deltaQty == 0) {
            return;
        }
        Set<Map<LocalDate, SkuDailyPlanQuotaDTO>> adjustedMapSet = Collections.newSetFromMap(
                new IdentityHashMap<Map<LocalDate, SkuDailyPlanQuotaDTO>, Boolean>(4));
        for (SkuScheduleDTO alias : aliasSet) {
            Map<LocalDate, SkuDailyPlanQuotaDTO> dailyQuotaMap = Objects.isNull(alias)
                    ? null : alias.getDailyPlanQuotaMap();
            if (CollectionUtils.isEmpty(dailyQuotaMap) || !adjustedMapSet.add(dailyQuotaMap)) {
                continue;
            }
            int remainingDelta = deltaQty;
            for (SkuDailyPlanQuotaDTO quota : dailyQuotaMap.values()) {
                if (Objects.isNull(quota) || remainingDelta == 0) {
                    continue;
                }
                int currentRemaining = Math.max(0, quota.getRemainingQty());
                if (remainingDelta > 0) {
                    quota.setRemainingQty(currentRemaining + remainingDelta);
                    remainingDelta = 0;
                } else {
                    int reducedQty = Math.min(currentRemaining, -remainingDelta);
                    quota.setRemainingQty(currentRemaining - reducedQty);
                    remainingDelta += reducedQty;
                }
                quota.setCompleted(false);
            }
            SkuDailyPlanQuotaUtil.refreshRollingFields(dailyQuotaMap);
        }
    }

    /**
     * 同步全部运行态SKU副本的目标量、实际剩余量和窗口日计划剩余量。
     *
     * @param aliasSet SKU运行态副本集合
     * @param targetQty 互转后的SKU目标量
     * @param productionRemainingQty 互转后的实际消费账本剩余量
     * @param embryoLedgerRemainingQty 组级胎胚库存账本剩余量；-1表示不限制
     */
    private void syncSkuAliases(Set<SkuScheduleDTO> aliasSet,
                                int targetQty,
                                int productionRemainingQty,
                                int embryoLedgerRemainingQty) {
        int resolvedRemainingQty = embryoLedgerRemainingQty < 0
                ? productionRemainingQty : Math.min(productionRemainingQty, embryoLedgerRemainingQty);
        for (SkuScheduleDTO alias : aliasSet) {
            if (Objects.isNull(alias)) {
                continue;
            }
            alias.setTargetScheduleQty(targetQty);
            alias.setRemainingScheduleQty(resolvedRemainingQty);
            if (!CollectionUtils.isEmpty(alias.getDailyPlanQuotaMap())) {
                alias.setWindowRemainingPlanQty(
                        SkuDailyPlanQuotaUtil.sumRemainingQty(alias.getDailyPlanQuotaMap()));
            }
        }
    }

    /**
     * 判断当前物料状态是否已经取得本轮共用胎胚收尾身份。
     *
     * @param context 本轮冻结身份和数量账本
     * @param sku 当前来源或补偿副本
     * @return 已成立且胎胚代码相符时返回true
     */
    public boolean isSharedEmbryoStockEnding(LhScheduleContext context, SkuScheduleDTO sku) {
        return sharedEmbryoEndingQuotaPolicy.isSharedEmbryoStockEnding(context, sku);
    }

    /**
     * 解析公共收尾本次可分配的实机库存预算，不改写原始硫化余量或首次冻结份额。
     * 已正式消费的结果不再计入固定量，待替换试算量不占用第二份预算。
     *
     * @param context 冻结份额、实际消费和有效结果上下文
     * @param sku 本组物料及产品状态来源
     * @param recalculatingResults 本次将整体替换的未消费原机结果
     * @return 扣除正式消费及集合外未消费固定量后的预算
     * @throws IllegalStateException 非胎胚收尾身份、缺少份额或已占用量超过份额
     */
    public int resolveSharedEmbryoEndingBudget(LhScheduleContext context, SkuScheduleDTO sku,
            Collection<LhScheduleResult> recalculatingResults) {
        String skuKey = this.buildSkuKey(sku);
        Integer quota = context.getSharedEmbryoStockEndingInitialQuotaMap().get(skuKey);
        if (!this.isSharedEmbryoStockEnding(context, sku) || Objects.isNull(quota)) {
            throw new IllegalStateException("公共胎胚收尾缺少已冻结份额：" + skuKey);
        }
        Set<LhScheduleResult> replacing = Collections.newSetFromMap(new IdentityHashMap<>());
        replacing.addAll(recalculatingResults);
        long consumed = context.getSharedEmbryoStockEndingConsumedQtyMap().getOrDefault(skuKey, 0);
        long fixed = context.getScheduleResultList().stream().filter(Objects::nonNull)
                .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                .filter(result -> StringUtils.equals(skuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus())))
                .filter(result -> !replacing.contains(result)
                        && !context.getContinuousProductionConsumptionMap().containsKey(result))
                .mapToLong(ShiftFieldUtil::resolveScheduledQty).sum();
        if (consumed < 0 || fixed < 0 || consumed + fixed > quota) {
            throw new IllegalStateException("胎胚收尾已占用量超过冻结份额：" + skuKey
                    + "，份额=" + quota + "，已消费=" + consumed + "，未消费固定量=" + fixed);
        }
        return (int) (quota - consumed - fixed);
    }

    /**
     * 按原始分摊缺口分配最终未消化库存，避免候选清零或月余量覆盖胎胚收尾未排量。
     * 同组按冻结顺序归属缺口，每条库存只登记一次，最终产量以八班正量为准。
     *
     * @param context 最终结果及原始分摊身份
     * @param skuKey 物料及产品状态复合键
     * @return 本需求应保留的胎胚未排量
     */
    public int resolveSharedEmbryoEndingUnscheduledQty(LhScheduleContext context, String skuKey) {
        String embryoCode = context.getSharedEmbryoStockEndingIdentityMap().get(skuKey);
        Map<String, Integer> scheduledBySku = new LinkedHashMap<>();
        int scheduledTotal = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.nonNull(result)
                    && !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode())
                    && StringUtils.equals(embryoCode, result.getEmbryoCode())) {
                int quantity = Math.max(0, ShiftFieldUtil.resolveScheduledQty(result));
                scheduledTotal += quantity;
                scheduledBySku.merge(MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus()), quantity, Integer::sum);
            }
        }
        int remaining = Math.max(0, context.getEmbryoRealtimeStockMap().getOrDefault(embryoCode, 0) - scheduledTotal);
        for (Map.Entry<String, String> identity : context.getSharedEmbryoStockEndingIdentityMap().entrySet()) {
            if (!StringUtils.equals(embryoCode, identity.getValue())) {
                continue;
            }
            int deficit = Math.max(0, context.getSharedEmbryoStockEndingInitialQuotaMap()
                    .getOrDefault(identity.getKey(), 0) - scheduledBySku.getOrDefault(identity.getKey(), 0));
            int assigned = Math.min(remaining, deficit);
            if (StringUtils.equals(skuKey, identity.getKey())) {
                return assigned;
            }
            remaining -= assigned;
        }
        return 0;
    }

    /**
     * 判断当前SKU是否命中成型胎胚库存收尾。
     * <p>单胎胚（非共用胎胚）：胎胚收尾标记为1且SKU为收尾SKU，不强制要求T日收尾；
     * 后半段无计划的正库存例外不再额外要求SKU收尾标签。</p>
     * <p>共用胎胚只要求胎胚收尾标识为1，独立分摊不再依赖SKU标签及T日同日收尾。</p>
     * <p>胎胚收尾缺失或非正库存时统一禁排，不因SKU标签、共用关系或分摊暂缓回退硫化余量。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-按胎胚库存严格排产；false-沿用现有目标量逻辑
     */
    public boolean isEmbryoStockEnding(LhScheduleContext context, SkuScheduleDTO sku) {
        // 零库存胎胚收尾优先于暂缓分摊及实机成员资格，避免缺记录回退普通余量。
        if (EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            return true;
        }
        if (Objects.nonNull(context) && context.isEmbryoStockAllocationDeferred()) {
            return false;
        }
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            return true;
        }
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return false;
        }
        if (!this.isEmbryoStockEndingFlagYes(context, sku.getEmbryoCode())) {
            return false;
        }
        if (this.isExcludedFromRealMachineEmbryoAllocation(context, sku)) {
            // 未取得实机库存身份不等于需求已完成，保留原硫化需求供未排和虚拟补量对账。
            return false;
        }
        // 交班收尾同步：成型本批已停产收尾（与成型 filterHandoverStoppedEndings 同源），
        // 本批无成型供给，按胎胚库存严格排产（只消耗库存，不再按硫化余量放大）
        if (context.getCxHandoverStoppedEndingEmbryoSet().contains(sku.getEmbryoCode())) {
            return true;
        }
        // 确保胎胚有效SKU集合已初始化，用于判断单胎胚/共用胎胚
        ensureActiveEmbryoSkuMap(context, sku);
        if (!isSharedEmbryoInWindow(context, sku)) {
            // 单胎胚沿用SKU收尾标签；本次后半段正库存例外直接按库存收尾，不伪造SKU标签。
            return this.isEndingSku(sku) || EmbryoEndingStockAdmissionPolicy.isEligible(context, sku);
        }
        // 胎胚已收尾时，共用组不再依赖SKU标签、收尾天数或同日条件。
        return true;
    }

    /**
     * 判断SKU是否按非共用胎胚库存收尾；本轮已成立的共用胎胚身份不随候选退出改变。
     * @param context 排程上下文
     * @param sku 当前SKU
     * @return 是否适用单胎胚硬目标收尾
     */
    public boolean isNonSharedEmbryoStockEnding(LhScheduleContext context, SkuScheduleDTO sku) {
        return !this.isSharedEmbryoStockEnding(context, sku)
                && this.isEmbryoStockEnding(context, sku) && !this.isSharedEmbryoInWindow(context, sku);
    }

    /**
     * 判断当前排程结果是否命中成型胎胚库存收尾。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return true-结果按胎胚库存严格数量落地；false-沿用现有模台数量口径
     */
    public boolean isEmbryoStockEnding(LhScheduleContext context, LhScheduleResult result) {
        if (Objects.isNull(context) || Objects.isNull(result)
                || StringUtils.isEmpty(result.getMaterialCode())
                || LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode())) {
            return false;
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                result.getMaterialCode(), result.getProductStatus());
        return context.getEmbryoStockHardTargetMaterialSet().contains(skuKey);
    }

    /**
     * 命中成型胎胚库存收尾时，直接按胎胚库存内部额度设置排产目标量。
     * <p>单胎胚额度等于原始胎胚库存；共用胎胚额度来自同胎胚组SKU级分摊和可行性修正。</p>
     * <p>该规则不取MAX，不做模台数/奇偶修正；最终排产仍由SKU额度和组级胎胚库存账本共同硬控。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scene 调用场景
     * @return true-已应用成型胎胚库存收尾规则；false-未命中
     */
    public boolean applyEmbryoStockEndingTargetQtyIfNecessary(LhScheduleContext context,
                                                              SkuScheduleDTO sku,
                                                              String scene) {
        if (!isEmbryoStockEnding(context, sku)) {
            return false;
        }
        int currentTargetQty = Math.max(0, sku.resolveTargetScheduleQty());
        int originalEmbryoStock = resolveOriginalEmbryoStock(context, sku);
        EmbryoStockConsumeLedger ledger = getOrCreateEmbryoStockLedger(context, sku.getEmbryoCode(), originalEmbryoStock);
        int targetQty = resolveEmbryoStockSkuQuota(context, sku, originalEmbryoStock, scene);
        int surplusQty = Math.max(0, sku.getSurplusQty());
        int windowRemainingPlanQty = Math.max(0, sku.getWindowRemainingPlanQty());
        sku.setEmbryoStock(originalEmbryoStock);
        sku.setStrictTargetQty(true);
        sku.setTargetScheduleQty(targetQty);
        int remainingQty = syncEmbryoStockEndingProductionRemainingQty(context, sku, targetQty);
        this.syncEmbryoEndingDailyQuota(context, sku, targetQty, remainingQty, windowRemainingPlanQty);
        int ledgerRemainQty = Objects.isNull(ledger) ? NO_EMBRYO_STOCK_LEDGER_LIMIT : Math.max(0, ledger.getRemainQty());
        sku.setRemainingScheduleQty(ledgerRemainQty < 0 ? remainingQty : Math.min(remainingQty, ledgerRemainQty));
        String direction = targetQty > currentTargetQty ? "上调" : targetQty < currentTargetQty ? "下调" : "保持";
        log.info("成型胎胚库存收尾目标量{}, scene: {}, materialCode: {}, 胎胚编码: {}, 原目标量: {}, "
                        + "原始胎胚库存: {}, SKU内部额度: {}, 当前可排剩余: {}, 组级账本剩余: {}, "
                        + "月计划余量: {}, 窗口日计划剩余: {}, rule: 胎胚库存账本硬控且不做奇偶修正",
                direction, scene, sku.getMaterialCode(), sku.getEmbryoCode(), currentTargetQty,
                originalEmbryoStock, targetQty, sku.getRemainingScheduleQty(), ledgerRemainQty,
                surplusQty, windowRemainingPlanQty);
        return true;
    }

    /**
     * 同步成型胎胚库存收尾的SKU实际消费账本。
     * <p>共用胎胚按当前额度减实际消费量同步；其他胎胚保留已扣减账本，避免跨入口重复放大。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param quotaQty SKU内部分摊额度
     * @return 当前实际可排剩余量
     */
    private int syncEmbryoStockEndingProductionRemainingQty(LhScheduleContext context,
                                                            SkuScheduleDTO sku,
                                                            int quotaQty) {
        int targetQty = EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)
                ? 0 : Math.max(0, quotaQty);
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return targetQty;
        }
        Map<String, Integer> remainingQtyMap = context.getSkuProductionRemainingQtyMap();
        String skuKey = buildSkuKey(sku);
        Integer oldQty = remainingQtyMap.get(skuKey);
        EmbryoStockConsumeLedger ledger = resolveEmbryoStockLedgerByEmbryoCode(context, sku.getEmbryoCode());
        boolean ledgerConsumed = Objects.nonNull(ledger)
                && Objects.nonNull(ledger.getConsumedQty()) && ledger.getConsumedQty() > 0;
        int remainingQty;
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            // 实际消费独立于可变额度；新额度27减已消费18才是待排9，不能沿用旧剩余0。
            remainingQty = Math.max(0, targetQty
                    - context.getSharedEmbryoStockEndingConsumedQtyMap().getOrDefault(skuKey, 0));
        } else {
            remainingQty = Objects.isNull(oldQty) || !ledgerConsumed
                    ? targetQty : Math.min(Math.max(0, oldQty), targetQty);
        }
        remainingQtyMap.put(skuKey, remainingQty);
        context.getSkuProductionTargetQtyMap().put(skuKey, targetQty);
        context.getEmbryoStockHardTargetMaterialSet().add(skuKey);
        context.getEmbryoStockSkuQuotaMap().put(skuKey, targetQty);
        log.info("成型胎胚库存收尾SKU实际消费账本同步, materialCode: {}, productStatus: {}, SKU内部额度: {}, 原账本剩余: {}, "
                        + "组级账本已消费: {}, 同步后剩余: {}",
                sku.getMaterialCode(), sku.getProductStatus(), targetQty, oldQty, ledgerConsumed, remainingQty);
        return remainingQty;
    }

    /**
     * 判断胎胚是否配置为胎胚库存收尾。
     * <p>供收尾目标量门控与共用胎胚零余量预剔除生产者候选判定复用。</p>
     *
     * @param context 排程上下文
     * @param embryoCode 胎胚代码
     * @return true-胎胚库存收尾；false-普通胎胚
     */
    public boolean isEmbryoStockEndingFlagYes(LhScheduleContext context, String embryoCode) {
        return sharedEmbryoEndingQuotaPolicy.isEmbryoStockEndingFlagYes(context, embryoCode);
    }

    /**
     * 根据本批原始库存和最终实机八班排量判断收尾胎胚是否已整组耗尽。
     * <p>共用胎胚按胎胚编码汇总全部物料和产品状态的实机结果，虚拟计划不计入耗尽。
     * 动态候选刷新会改写单SKU额度，消费账本也可能经过回滚，因此两者均不作为最终耗尽依据。
     * 缺少原始库存、库存不大于零或没有最终正量时，不证明本批已耗尽。</p>
     *
     * @param context 排程上下文，包含本批库存输入快照和最终结果
     * @param embryoCode 胎胚编码
     * @return 胎胚标记收尾且最终排量已消耗全部正库存时返回true
     */
    public boolean isFinalEmbryoStockExhausted(LhScheduleContext context, String embryoCode) {
        if (!this.isEmbryoStockEndingFlagYes(context, embryoCode)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return false;
        }
        Integer originalStockQty = context.getEmbryoRealtimeStockMap().get(embryoCode);
        if (Objects.isNull(originalStockQty) || originalStockQty <= 0) {
            return false;
        }
        long finalScheduledQty = context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                .filter(result -> StringUtils.equals(embryoCode, result.getEmbryoCode()))
                .mapToLong(result -> Math.max(0, ShiftFieldUtil.resolveScheduledQty(result)))
                .sum();
        boolean exhausted = finalScheduledQty >= originalStockQty;
        log.info("胎胚最终库存耗尽判定, factoryCode: {}, batchNo: {}, embryoCode: {}, "
                        + "originalStockQty: {}, finalScheduledQty: {}, exhausted: {}",
                context.getFactoryCode(), context.getBatchNo(), embryoCode,
                originalStockQty, finalScheduledQty, exhausted);
        return exhausted;
    }

    /**
     * 判断SKU是否为收尾SKU（按硫化余量判断为收尾）。
     * <p>仅判断skuTag是否为收尾标记，不校验T日收尾天数。</p>
     *
     * @param sku SKU
     * @return true-收尾SKU；false-非收尾SKU
     */
    private boolean isEndingSku(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return false;
        }
        return StringUtils.equals(SkuTagEnum.ENDING.getCode(), sku.getSkuTag());
    }

    /**
     * 解析原始胎胚库存。
     * <p>优先取上下文实时库存；胎胚收尾或交班已停产且无本轮可用库存时返回0，禁止旧DTO补足。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 原始胎胚库存
     */
    private int resolveOriginalEmbryoStock(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            return 0;
        }
        if (Objects.nonNull(context) && StringUtils.isNotEmpty(sku.getEmbryoCode())
                && !CollectionUtils.isEmpty(context.getEmbryoRealtimeStockMap())
                && context.getEmbryoRealtimeStockMap().containsKey(sku.getEmbryoCode())) {
            Integer stockQty = context.getEmbryoRealtimeStockMap().get(sku.getEmbryoCode());
            return Math.max(0, Objects.isNull(stockQty) ? 0 : stockQty);
        }
        if (Objects.nonNull(context)
                && context.getCxHandoverStoppedEndingEmbryoSet().contains(sku.getEmbryoCode())) {
            return 0;
        }
        return Math.max(0, sku.getEmbryoStock());
    }

    /**
     * 解析T日业务日期。
     *
     * @param context 排程上下文
     * @return T日业务日期
     */
    private LocalDate resolveScheduleLocalDate(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleDate())) {
            return null;
        }
        return toLocalDate(context.getScheduleDate());
    }

    /**
     * 创建胎胚库存账本key。
     *
     * @param embryoCode 胎胚代码
     * @param scheduleDate T日业务日期
     * @return 账本key
     */
    private String buildEmbryoStockLedgerKey(String embryoCode, LocalDate scheduleDate) {
        return embryoCode + EMBRYO_STOCK_LEDGER_KEY_SEPARATOR + scheduleDate;
    }

    /**
     * 获取或创建胎胚库存消费账本。
     *
     * @param context 排程上下文
     * @param embryoCode 胎胚代码
     * @param originalStockQty 原始胎胚库存
     * @return 胎胚库存消费账本
     */
    private EmbryoStockConsumeLedger getOrCreateEmbryoStockLedger(LhScheduleContext context,
                                                                  String embryoCode,
                                                                  int originalStockQty) {
        if (Objects.isNull(context) || StringUtils.isEmpty(embryoCode)) {
            return null;
        }
        LocalDate scheduleDate = resolveScheduleLocalDate(context);
        if (Objects.isNull(scheduleDate)) {
            return null;
        }
        String ledgerKey = buildEmbryoStockLedgerKey(embryoCode, scheduleDate);
        EmbryoStockConsumeLedger oldLedger = context.getEmbryoStockConsumeLedgerMap().get(ledgerKey);
        if (Objects.nonNull(oldLedger)) {
            return oldLedger;
        }
        int targetQty = Math.max(0, originalStockQty);
        EmbryoStockConsumeLedger ledger = new EmbryoStockConsumeLedger();
        ledger.setEmbryoCode(embryoCode);
        ledger.setScheduleDate(scheduleDate);
        ledger.setOriginalStockQty(targetQty);
        ledger.setTargetQty(targetQty);
        ledger.setConsumedQty(0);
        ledger.setRemainQty(targetQty);
        context.getEmbryoStockConsumeLedgerMap().put(ledgerKey, ledger);
        log.info("胎胚库存消费账本创建, ledgerKey: {}, embryoCode: {}, scheduleDate: {}, 原始库存: {}, 目标量: {}",
                ledgerKey, embryoCode, scheduleDate, targetQty, targetQty);
        return ledger;
    }

    /**
     * 解析当前SKU在胎胚库存账本中的内部额度。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param originalEmbryoStock 原始胎胚库存
     * @param scene 调用场景
     * @return SKU内部额度
     */
    private int resolveEmbryoStockSkuQuota(LhScheduleContext context,
                                           SkuScheduleDTO sku,
                                           int originalEmbryoStock,
                                           String scene) {
        if (EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)) {
            return 0;
        }
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return Math.max(0, originalEmbryoStock);
        }
        if (Objects.nonNull(context.getEmbryoStockRealMachineSkuKeys())
                && !context.getEmbryoStockRealMachineSkuKeys().contains(this.buildSkuKey(sku))) {
            return 0;
        }
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            return context.getSharedEmbryoStockEndingInitialQuotaMap().get(this.buildSkuKey(sku));
        }
        ensureActiveEmbryoSkuMap(context, sku);
        if (isSharedEmbryoInWindow(context, sku)) {
            this.refreshSharedEmbryoStockAllocation(context, sku.getEmbryoCode(), scene);
            return Math.max(0, context.getEmbryoStockSkuQuotaMap().getOrDefault(this.buildSkuKey(sku), 0));
        }
        Integer existingQuota = context.getEmbryoStockSkuQuotaMap().get(this.buildSkuKey(sku));
        if (Objects.nonNull(existingQuota)) {
            return Math.max(0, existingQuota);
        }
        applyEmbryoStockSkuQuota(context, sku, originalEmbryoStock, originalEmbryoStock, "单胎胚胎胚收尾");
        return Math.max(0, originalEmbryoStock);
    }

    /**
     * 应用胎胚库存SKU内部额度。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param originalEmbryoStock 原始胎胚库存
     * @param quotaQty SKU内部额度
     * @param reason 应用原因
     */
    private void applyEmbryoStockSkuQuota(LhScheduleContext context,
                                          SkuScheduleDTO sku,
                                          int originalEmbryoStock,
                                          int quotaQty,
                                          String reason) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        int resolvedOriginalStock = Math.max(0, originalEmbryoStock);
        int resolvedQuotaQty = EmbryoEndingStockAdmissionPolicy.isEmbryoEndingWithoutStock(context, sku)
                ? 0 : Math.max(0, quotaQty);
        getOrCreateEmbryoStockLedger(context, sku.getEmbryoCode(), resolvedOriginalStock);
        sku.setEmbryoStock(resolvedOriginalStock);
        sku.setStrictTargetQty(true);
        sku.setTargetScheduleQty(resolvedQuotaQty);
        int remainingQty = syncEmbryoStockEndingProductionRemainingQty(context, sku, resolvedQuotaQty);
        this.syncEmbryoEndingDailyQuota(context, sku, resolvedQuotaQty, remainingQty,
                Math.max(0, sku.getWindowRemainingPlanQty()));
        int ledgerRemainQty = resolveEmbryoStockLedgerRemainingQty(context, sku);
        sku.setRemainingScheduleQty(ledgerRemainQty < 0 ? remainingQty : Math.min(remainingQty, ledgerRemainQty));
        log.info("胎胚库存SKU内部额度应用, materialCode: {}, embryoCode: {}, 原始胎胚库存: {}, SKU额度: {}, "
                        + "SKU剩余额度: {}, 胎胚账本剩余: {}, reason: {}",
                sku.getMaterialCode(), sku.getEmbryoCode(), resolvedOriginalStock, resolvedQuotaQty,
                sku.getRemainingScheduleQty(), ledgerRemainQty, reason);
    }

    /**
     * 共用胎胚日计划只同步尚未消费的额度，重复刷新和回滚不得把已排量再次补入。
     *
     * @param context 本轮有效日计划及生产账本
     * @param sku 当前来源或补偿副本
     * @param targetQty 当前总额度
     * @param remainingQty 当前未消费额度
     * @param originalWindowRemainingQty 同步前窗口剩余
     */
    private void syncEmbryoEndingDailyQuota(LhScheduleContext context, SkuScheduleDTO sku,
            int targetQty, int remainingQty, int originalWindowRemainingQty) {
        if (!this.isSharedEmbryoStockEnding(context, sku)) {
            this.syncEndingDailyQuotaToTargetQty(context, sku, targetQty, originalWindowRemainingQty);
            return;
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap = context.resolveEffectiveDailyPlanQuotaMap(sku);
        if (!CollectionUtils.isEmpty(quotaMap)) {
            int excess = Math.max(0, SkuDailyPlanQuotaUtil.sumRemainingQty(quotaMap) - remainingQty);
            List<SkuDailyPlanQuotaDTO> quotas = new ArrayList<>(quotaMap.values());
            Collections.reverse(quotas);
            for (SkuDailyPlanQuotaDTO quota : quotas) {
                if (Objects.isNull(quota) || excess <= 0) {
                    continue;
                }
                int removed = Math.min(excess, Math.max(0, quota.getRemainingQty()));
                quota.setRemainingQty(Math.max(0, quota.getRemainingQty()) - removed);
                excess -= removed;
            }
            SkuDailyPlanQuotaUtil.refreshRollingFields(quotaMap);
        }
        this.syncEndingDailyQuotaToTargetQty(context, sku, remainingQty, originalWindowRemainingQty);
        // 此处仅同步运行态目标及剩余，原始月计划dayN保持来源值。
        sku.setWindowPlanQty(targetQty);
        sku.setWindowRemainingPlanQty(remainingQty);
    }

    /**
     * 清理非T日同日收尾场景残留的胎胚库存SKU额度。
     *
     * @param context 排程上下文
     * @param skuList SKU列表
     */
    private void clearEmbryoStockSkuQuota(LhScheduleContext context, List<SkuScheduleDTO> skuList) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(skuList)) {
            return;
        }
        for (SkuScheduleDTO sku : skuList) {
            if (Objects.nonNull(sku) && StringUtils.isNotEmpty(sku.getMaterialCode())) {
                String skuKey = buildSkuKey(sku);
                if (!this.isSharedEmbryoStockEnding(context, sku)) {
                    context.getEmbryoStockSkuQuotaMap().remove(skuKey);
                    context.getEmbryoStockHardTargetMaterialSet().remove(skuKey);
                }
            }
        }
    }

    /**
     * 解析SKU有效排产剩余额度。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return SKU账本与胎胚组级账本共同约束后的剩余额度
     */
    private int resolveEffectiveProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        int skuRemainingQty = resolveProductionRemainingQty(context, sku);
        int ledgerRemainingQty = resolveEmbryoStockLedgerRemainingQty(context, sku);
        return ledgerRemainingQty < 0 ? skuRemainingQty : Math.min(skuRemainingQty, ledgerRemainingQty);
    }

    /**
     * 解析胎胚库存组级账本剩余量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 剩余量；-1表示当前SKU不受胎胚库存组级账本约束
     */
    private int resolveEmbryoStockLedgerRemainingQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (this.isExcludedFromRealMachineEmbryoAllocation(context, sku)) {
            return 0;
        }
        EmbryoStockConsumeLedger ledger = resolveEmbryoStockLedger(context, sku);
        if (Objects.isNull(ledger)) {
            return NO_EMBRYO_STOCK_LEDGER_LIMIT;
        }
        return Math.max(0, ledger.getRemainQty() == null ? 0 : ledger.getRemainQty());
    }

    /**
     * 判断参与本轮库存分配的收尾胎胚SKU是否已被有效实机成员确认排除。
     * 收尾胎胚均受库存硬控，缺记录也不能凭余量恢复实机资格。
     *
     * @param context 本轮已确认的库存实机成员
     * @param sku 待消费来源
     * @return 已完成确认且当前SKU不属于实机库存成员时返回true
     */
    private boolean isExcludedFromRealMachineEmbryoAllocation(LhScheduleContext context, SkuScheduleDTO sku) {
        return Objects.nonNull(context) && Objects.nonNull(sku)
                && Objects.nonNull(context.getEmbryoStockRealMachineSkuKeys())
                && this.hasEmbryoStockAllocationBasis(context, sku)
                && !context.getEmbryoStockRealMachineSkuKeys().contains(this.buildSkuKey(sku));
    }

    /**
     * 统一库存成员确认、库存收尾身份及实际消费的适用范围。
     * 胎胚收尾即具有库存约束依据，缺记录不再放行，不读取其他日期补足。
     *
     * @param context 本轮胎胚收尾及原始库存快照
     * @param sku 待判断的物料状态来源
     * @return 胎胚标记收尾时返回true
     */
    private boolean hasEmbryoStockAllocationBasis(LhScheduleContext context, SkuScheduleDTO sku) {
        return Objects.nonNull(context) && Objects.nonNull(sku)
                && this.isEmbryoStockEndingFlagYes(context, sku.getEmbryoCode());
    }

    /**
     * 解析SKU级胎胚库存分摊额度。
     * <p>仅当该 SKU 命中胎胚库存收尾硬控（{@code embryoStockHardTargetMaterialSet}）时返回额度，
     * 否则返回 -1 表示该 SKU 不受胎胚库存额度约束。额度读取与写入口径（{@code buildSkuKey}）
     * 完全一致，供排产硬控与保存前下机方式（END_TYPE）判定共同复用，保证"额度是否排满"的口径唯一。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return SKU额度上限；-1表示当前SKU未命中胎胚库存收尾
     */
    public int resolveEmbryoStockSkuQuotaLimit(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())
                || !context.getEmbryoStockHardTargetMaterialSet().contains(buildSkuKey(sku))) {
            return NO_EMBRYO_STOCK_LEDGER_LIMIT;
        }
        Integer quotaQty = context.getEmbryoStockSkuQuotaMap().get(buildSkuKey(sku));
        return Math.max(0, Objects.isNull(quotaQty) ? 0 : quotaQty);
    }

    /**
     * 解析胎胚库存组级账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 胎胚库存消费账本
     */
    private EmbryoStockConsumeLedger resolveEmbryoStockLedger(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())
                || StringUtils.isEmpty(sku.getMaterialCode())
                || !context.getEmbryoStockHardTargetMaterialSet().contains(buildSkuKey(sku))) {
            return null;
        }
        return resolveEmbryoStockLedgerByEmbryoCode(context, sku.getEmbryoCode());
    }

    /**
     * 按胎胚代码解析T日胎胚库存组级账本。
     *
     * @param context 排程上下文
     * @param embryoCode 胎胚代码
     * @return 胎胚库存消费账本
     */
    private EmbryoStockConsumeLedger resolveEmbryoStockLedgerByEmbryoCode(LhScheduleContext context,
                                                                          String embryoCode) {
        if (Objects.isNull(context) || StringUtils.isEmpty(embryoCode)) {
            return null;
        }
        LocalDate scheduleDate = resolveScheduleLocalDate(context);
        if (Objects.isNull(scheduleDate)) {
            return null;
        }
        return context.getEmbryoStockConsumeLedgerMap().get(
                buildEmbryoStockLedgerKey(embryoCode, scheduleDate));
    }

    /**
     * 扣减胎胚库存组级账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param deductedQty 扣减量
     * @param scene 排产场景
     * @param machineCode 机台编码
     */
    private void deductEmbryoStockLedger(LhScheduleContext context,
                                         SkuScheduleDTO sku,
                                         int deductedQty,
                                         String scene,
                                         String machineCode) {
        if (deductedQty <= 0) {
            return;
        }
        EmbryoStockConsumeLedger ledger = resolveEmbryoStockLedger(context, sku);
        if (Objects.isNull(ledger)) {
            return;
        }
        int beforeRemainQty = Math.max(0, ledger.getRemainQty() == null ? 0 : ledger.getRemainQty());
        int actualDeductedQty = ledger.consume(deductedQty);
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            context.getSharedEmbryoStockEndingConsumedQtyMap()
                    .merge(this.buildSkuKey(sku), actualDeductedQty, Integer::sum);
        }
        log.info("胎胚库存组级账本扣减, scene: {}, materialCode: {}, machineCode: {}, embryoCode: {}, "
                        + "本次计划量: {}, 扣减前剩余: {}, 实际扣减: {}, 扣减后剩余: {}, 已消费: {}",
                scene, sku.getMaterialCode(), machineCode, sku.getEmbryoCode(), deductedQty,
                beforeRemainQty, actualDeductedQty, ledger.getRemainQty(), ledger.getConsumedQty());
    }

    /**
     * 恢复胎胚库存组级账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param restoredQty 恢复量
     * @param reason 恢复原因
     * @param machineCode 机台编码
     */
    private void restoreEmbryoStockLedger(LhScheduleContext context,
                                          SkuScheduleDTO sku,
                                          int restoredQty,
                                          String reason,
                                          String machineCode) {
        if (restoredQty <= 0) {
            return;
        }
        EmbryoStockConsumeLedger ledger = resolveEmbryoStockLedger(context, sku);
        if (Objects.isNull(ledger)) {
            return;
        }
        int beforeRemainQty = Math.max(0, ledger.getRemainQty() == null ? 0 : ledger.getRemainQty());
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            String skuKey = this.buildSkuKey(sku);
            int consumedQty = context.getSharedEmbryoStockEndingConsumedQtyMap().getOrDefault(skuKey, 0);
            restoredQty = Math.min(restoredQty, consumedQty);
            context.getSharedEmbryoStockEndingConsumedQtyMap().put(skuKey, consumedQty - restoredQty);
        }
        int afterRemainQty = ledger.restore(restoredQty);
        log.info("胎胚库存组级账本恢复, materialCode: {}, machineCode: {}, embryoCode: {}, reason: {}, "
                        + "恢复量: {}, 恢复前剩余: {}, 恢复后剩余: {}, 已消费: {}",
                sku.getMaterialCode(), machineCode, sku.getEmbryoCode(), reason,
                restoredQty, beforeRemainQty, afterRemainQty, ledger.getConsumedQty());
    }

    /**
     * 扣减 SKU 实际排产剩余账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scheduledQty 本次实际排产量
     * @param scene 排产场景
     * @param machineCode 机台编码
     * @return 实际扣减量
     */
    public int deductProductionRemainingQty(LhScheduleContext context,
                                            SkuScheduleDTO sku,
                                            int scheduledQty,
                                            String scene,
                                            String machineCode) {
        return this.deductProductionRemainingQty(
                context, sku, scheduledQty, scene, machineCode, true);
    }

    /**
     * 扣减试制/量试虚拟机台使用的硫化余量账本。
     * <p>虚拟机台是正常实际机台排产失败后的最终兜底，只按硫化余量排产，不消费或限制
     * 真实胎胚库存账本；调用前须初始化独立虚拟余额，不改写实机SKU目标和实际消费。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scheduledQty 本班计划量
     * @param scene 排产场景
     * @param machineCode 虚拟机台编码
     * @return 实际扣减量
     */
    public int deductVirtualMachineCuringRemainingQty(LhScheduleContext context,
                                                       SkuScheduleDTO sku,
                                                       int scheduledQty,
                                                       String scene,
                                                       String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || scheduledQty <= 0) {
            return 0;
        }
        String skuKey = this.buildSkuKey(sku);
        int remainingQty = context.getVirtualMachineCuringRemainingQtyMap().getOrDefault(skuKey, 0);
        int deductedQty = Math.min(Math.max(0, remainingQty), scheduledQty);
        context.getVirtualMachineCuringRemainingQtyMap().put(skuKey, remainingQty - deductedQty);
        log.info("虚拟机台独立硫化余量扣减, 工厂={}, 排程日期={}, 批次={}, 物料={}, 状态={}, "
                        + "机台={}, 场景={}, 扣减前={}, 本次={}, 剩余={}",
                context.getFactoryCode(), context.getScheduleTargetDate(), context.getBatchNo(),
                sku.getMaterialCode(), sku.getProductStatus(), machineCode, scene,
                remainingQty, deductedQty, remainingQty - deductedQty);
        return deductedQty;
    }

    /**
     * 按最终实机及既有虚拟结果核对后的未完成硫化需求初始化虚拟余额，不改实机账本。
     *
     * @param context 本批独立虚拟消费状态
     * @param sku 试制或量试SKU
     * @param remainingQty 调用方按实际结果核对的待补量
     */
    public void initializeVirtualMachineCuringRemainingQty(LhScheduleContext context,
            SkuScheduleDTO sku, int remainingQty) {
        String skuKey = this.buildSkuKey(sku);
        int resolvedQty = Math.max(0, remainingQty);
        context.getVirtualMachineCuringRemainingQtyMap().merge(skuKey, resolvedQty, Math::min);
    }

    /**
     * 扣减 SKU 实际排产剩余账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scheduledQty 本次实际排产量
     * @param scene 排产场景
     * @param machineCode 机台编码
     * @param limitByEmbryoStock 是否同时受胎胚库存账本限制并消费胎胚库存
     * @return 实际扣减量
     */
    private int deductProductionRemainingQty(LhScheduleContext context,
                                              SkuScheduleDTO sku,
                                              int scheduledQty,
                                              String scene,
                                              String machineCode,
                                              boolean limitByEmbryoStock) {
        if (scheduledQty <= 0 || Objects.isNull(sku)) {
            return 0;
        }
        if (!hasProductionLedgerBasis(context, sku)) {
            return 0;
        }
        int currentRemainingQty = resolveProductionRemainingQty(context, sku);
        int ledgerRemainingQty = limitByEmbryoStock
                ? resolveEmbryoStockLedgerRemainingQty(context, sku) : -1;
        int effectiveRemainingQty = !limitByEmbryoStock || ledgerRemainingQty < 0
                ? currentRemainingQty : Math.min(currentRemainingQty, ledgerRemainingQty);
        int deductedQty = Math.min(effectiveRemainingQty, scheduledQty);
        if (Objects.nonNull(context) && StringUtils.isNotEmpty(sku.getMaterialCode())) {
            context.getSkuProductionRemainingQtyMap().put(
                    buildSkuKey(sku), Math.max(0, currentRemainingQty - deductedQty));
        }
        if (limitByEmbryoStock) {
            deductEmbryoStockLedger(context, sku, deductedQty, scene, machineCode);
        }
        log.info("SKU实际消费账本扣减, scene: {}, materialCode: {}, machineCode: {}, 本次排产量: {}, "
                        + "SKU扣减前剩余: {}, 胎胚账本剩余: {}, 是否受胎胚限制: {}, 实际扣减: {}, SKU扣减后剩余: {}",
                scene, sku.getMaterialCode(), machineCode, scheduledQty,
                currentRemainingQty, ledgerRemainingQty, limitByEmbryoStock,
                deductedQty, Math.max(0, currentRemainingQty - deductedQty));
        return deductedQty;
    }

    /**
     * 按 SKU 实际消费账本裁剪结果行计划量。
     * <p>dayN 只做节奏判断，最终落地数量仍不能突破同 SKU 共享的实际排产剩余量。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param result 排程结果
     * @param shifts 班次列表
     * @param scene 排产场景
     * @return 裁剪后的结果计划量
     */
    public int capResultByProductionRemainingQty(LhScheduleContext context,
                                                 SkuScheduleDTO sku,
                                                 LhScheduleResult result,
                                                 List<LhShiftConfigVO> shifts,
                                                 String scene) {
        return this.capResultByProductionRemainingQty(context, sku, result, shifts, scene, null, 1);
    }

    /**
     * 按真实余量裁量，逐班首检单独保留，只有其后的正式生产量参与模数及P0归整。
     * @param context 本次数量及结构账本
     * @param sku 当前物料
     * @param result 待提交结果
     * @param shifts 包含全部首检分摊的扣账班次
     * @param scene 排产场景
     * @param inspectionPlan 已冻结的单侧首检计划，无首检时为空
     * @param inspectionMultiplier 普通结果为1，L/R整机合计为2
     * @return 实际保留量；真实余量不足以容纳完整首检时返回0，由调用方回滚
     */
    public int capResultByProductionRemainingQty(LhScheduleContext context, SkuScheduleDTO sku,
            LhScheduleResult result, List<LhShiftConfigVO> shifts, String scene,
            FirstInspectionAllocationPlan inspectionPlan, int inspectionMultiplier) {
        int resultQty = ShiftFieldUtil.resolveScheduledQty(result);
        if (resultQty <= 0 || Objects.isNull(sku)) {
            return 0;
        }
        if (!hasProductionLedgerBasis(context, sku)) {
            return resultQty;
        }
        int remainingQty = resolveEffectiveProductionRemainingQty(context, sku);
        int allowedOverQty = resolveEndingAllowedOverQty(context, result);
        int retainedLimitQty = remainingQty + allowedOverQty;
        Map<Integer, Integer> inspectionQuantities = FirstInspectionAllocationUtil.toShiftQtyMap(inspectionPlan);
        int remainingInspectionQty = inspectionQuantities.values().stream()
                .mapToInt(quantity -> quantity * inspectionMultiplier).sum();
        if (remainingInspectionQty > remainingQty
                || !FirstInspectionQtyUtil.isFirstInspectionAllocationRetained(result, inspectionPlan, inspectionMultiplier)) {
            log.warn("真实余量或结果不足以保留完整首检，拒绝裁量, 批次={}, 物料={}, 机台={}, 余量={}, 首检量={}",
                    context.getBatchNo(), sku.getMaterialCode(), result.getLhMachineCode(), remainingQty, remainingInspectionQty);
            return 0;
        }
        boolean hasSwitchPlan = !CollectionUtils.isEmpty(shifts) && shifts.stream().anyMatch(shift ->
                (StructureSwitchSchedulingPolicy.isFirstBatch(context, context.getStructureSwitchResultPlanMap().get(result), shift)
                        || StructureSwitchFirstShiftQuantityPolicy.isLimited(context, result, shift))
                        && StructureSwitchSchedulingPolicy.quantity(result, shift.getShiftIndex()) > 0);
        boolean hasChangeoverExcess = !CollectionUtils.isEmpty(shifts) && shifts.stream().anyMatch(shift ->
                ChangeoverFirstShiftQuantityPolicy.isLimited(result, shift)
                        && StructureSwitchSchedulingPolicy.quantity(result, shift.getShiftIndex())
                        > result.getChangeoverFirstShiftQtyLimit());
        if (resultQty <= retainedLimitQty && !hasSwitchPlan && !hasChangeoverExcess) {
            return resultQty;
        }
        if (CollectionUtils.isEmpty(shifts)) {
            log.warn("SKU实际消费账本裁剪缺少班次窗口，跳过结果裁剪, scene: {}, materialCode: {}, machineCode: {}, "
                            + "结果量: {}, 账本剩余: {}, 收尾规则允许超量: {}",
                    scene, sku.getMaterialCode(), result.getLhMachineCode(), resultQty, remainingQty, allowedOverQty);
            return resultQty;
        }
        int retainedQty = Math.max(0, retainedLimitQty);
        int remainingRetainQty = retainedQty;
        int actualRetainedQty = 0;
        int mouldQty = Objects.nonNull(result.getMouldQty()) ? result.getMouldQty() : 0;
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())) {
                continue;
            }
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (Objects.isNull(planQty) || planQty <= 0) {
                continue;
            }
            int inspectionQty = inspectionQuantities.getOrDefault(shift.getShiftIndex(), 0) * inspectionMultiplier;
            remainingInspectionQty -= inspectionQty;
            // 先预留后续班次首检，再分配当前正式产量，不能让前班用尽后班首检的真实余量。
            int normalLimit = Math.max(0, remainingRetainQty - remainingInspectionQty - inspectionQty);
            int normalQty = Math.min(Math.max(0, planQty - inspectionQty), normalLimit);
            // 供胚首班统一归整含首检总量，其余场景保留已有普通生产模数口径。
            if (!StructureSwitchFirstShiftQuantityPolicy.isLimited(context, result, shift)) {
                normalQty = this.resolveRetainedShiftQty(context, sku, normalQty, mouldQty, result, shift);
            }
            normalQty = StructureSwitchSchedulingPolicy.capRetainedQuantity(context, result, shift,
                    normalQty, Math.max(0, remainingQty - actualRetainedQty - remainingInspectionQty - inspectionQty));
            // 同组共享首班额度按含首检总量回裁，实际消费账本继续使用最终保留量。
            int currentShiftQty = StructureSwitchFirstShiftQuantityPolicy.capRetainedTotal(
                    context, result, shift, inspectionQty + normalQty);
            currentShiftQty = ChangeoverFirstShiftQuantityPolicy.capTotal(context, result, shift, currentShiftQty);
            if (currentShiftQty < inspectionQty) {
                log.warn("结构胎胚首班额度不足保留完整首检，当前候选不提交, batchNo={}, sku={}, machine={}, shift={}",
                        context.getBatchNo(), result.getMaterialCode(), result.getLhMachineCode(), shift.getShiftIndex());
                return 0;
            }
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
            Date originalShiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shift.getShiftIndex());
            if (currentShiftQty <= 0) {
                ShiftFieldUtil.setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                // 账本裁剪把班次清零后，必须同步清理“换胶囊”备注，保证备注只落在真实正量换胶囊班次上。
                ShiftFieldUtil.removeShiftAnalysis(
                        result, shift.getShiftIndex(), CapsuleReplacementRuleService.CAPSULE_REPLACEMENT_ANALYSIS);
            } else {
                Date retainedShiftEndTime = currentShiftQty == planQty
                        ? originalShiftEndTime
                        : resolveRetainedShiftEndTime(
                                context, result, shift, shiftStartTime, originalShiftEndTime,
                                currentShiftQty, planQty);
                ShiftFieldUtil.setShiftPlanQty(
                        result, shift.getShiftIndex(), currentShiftQty,
                        shiftStartTime, retainedShiftEndTime);
            }
            if (inspectionQty > 0 && currentShiftQty == inspectionQty) {
                // 只剩首检时恢复真实重叠区间，不能继续保留整班的生产结束时间。
                FirstInspectionQtyUtil.trimShiftPlanQtyPreservingInspection(result, shift.getShiftIndex(),
                        currentShiftQty, inspectionPlan, inspectionMultiplier);
            }
            remainingRetainQty -= currentShiftQty;
            actualRetainedQty += currentShiftQty;
        }
        ShiftFieldUtil.syncDailyPlanQty(result);
        log.info("SKU实际消费账本裁剪结果, scene: {}, materialCode: {}, machineCode: {}, 原结果量: {}, "
                        + "有效账本剩余: {}, 收尾规则允许超量: {}, 裁剪后结果量: {}",
                scene, sku.getMaterialCode(), result.getLhMachineCode(), resultQty, remainingQty,
                allowedOverQty, actualRetainedQty);
        return actualRetainedQty;
    }

    /**
     * 结果按实际余量裁剪后，重新计算当前班次的真实结束时间。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shift 当前班次
     * @param shiftStartTime 当前班次实际开始时间
     * @param originalShiftEndTime 裁剪前实际结束时间
     * @param retainedQty 裁剪后保留量
     * @param originalQty 裁剪前计划量
     * @return 裁剪后班次实际结束时间
     */
    private Date resolveRetainedShiftEndTime(LhScheduleContext context,
                                             LhScheduleResult result,
                                             LhShiftConfigVO shift,
                                             Date shiftStartTime,
                                             Date originalShiftEndTime,
                                             int retainedQty,
                                             int originalQty) {
        if (Objects.isNull(context) || Objects.isNull(result) || Objects.isNull(shift)
                || Objects.isNull(shiftStartTime) || retainedQty <= 0 || originalQty <= 0) {
            return originalShiftEndTime;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        List<MachineCleaningWindowDTO> cleaningWindowList =
                Objects.isNull(machine) || CollectionUtils.isEmpty(machine.getCleaningWindowList())
                        ? new ArrayList<MachineCleaningWindowDTO>(0) : machine.getCleaningWindowList();
        List<MachineMaintenanceWindowDTO> maintenanceWindowList =
                Objects.isNull(machine) ? Collections.emptyList() : machine.getMaintenanceWindowList();
        boolean hasActualSwitch = Objects.nonNull(result.getMouldChangeStartTime())
                && ("1".equals(result.getIsChangeMould()) || "1".equals(result.getIsTypeBlock()));
        if (!hasActualSwitch) {
            // 回裁结束时间与续作正式排量共用投影，原06点清洗不能再次吞掉维修前固定量。
            cleaningWindowList = cleaningWindowList.stream()
                    .map(window -> LhCleaningRepairOverlapPolicy.projectContinuationWindow(context, window))
                    .collect(Collectors.toList());
        }
        if (!CollectionUtils.isEmpty(maintenanceWindowList) || hasActualSwitch
                || ShiftCapacityResolverUtil.findSameShiftContinuationRepair(
                        LhPlannedRepairResolver.resolveCapacityWindows(context, context.getDevicePlanShutList(),
                                result.getLhMachineCode()), result.getLhMachineCode(), shift, result.getScheduleType(),
                        result.getNormalProductionStartTime()) != null) {
            // 同班续作和真实切换即使没有精度窗口，回裁仍需加载实际维修预热。
            maintenanceWindowList = ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                    context, context.getDevicePlanShutList(), result.getLhMachineCode(), maintenanceWindowList);
        }
        maintenanceWindowList = LhRepairPlanScheduleService.adaptCapacityWindowsForResult(
                context, result, maintenanceWindowList);
        cleaningWindowList = cleaningOverlapResolver.appendReplacementCapacityWindow(context,
                result.getLhMachineCode(), result.getMaterialCode(), result.getProductStatus(), cleaningWindowList);
        Date calculationEndTime = Objects.nonNull(originalShiftEndTime)
                ? originalShiftEndTime : shift.getShiftEndDateTime();
        return ShiftCapacityResolverUtil.resolveShiftPlanEndTime(
                context.getDevicePlanShutList(), cleaningWindowList, maintenanceWindowList,
                result.getLhMachineCode(), shiftStartTime, calculationEndTime,
                retainedQty, originalQty, context, result, shift);
    }

    /**
     * 解析收尾规则允许超量。
     * <p>共用胎胚错峰后延和主销/常规收尾补满都有明确业务标记，不能被 SKU 实际消费账本当作普通超排回裁。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return 允许保留的收尾规则补量
     */
    private int resolveEndingAllowedOverQty(LhScheduleContext context, LhScheduleResult result) {
        if (Objects.isNull(context) || Objects.isNull(result)) {
            return 0;
        }
        int allowedOverQty = 0;
        if (!CollectionUtils.isEmpty(context.getSharedEmbryoEndingStaggerAllowedOverQtyMap())) {
            Integer staggerQty = context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().get(result);
            if (Objects.nonNull(staggerQty) && staggerQty > 0) {
                allowedOverQty += staggerQty;
            }
        }
        if (!CollectionUtils.isEmpty(context.getEndingFillAllowedOverQtyMap())) {
            Integer endingFillQty = context.getEndingFillAllowedOverQtyMap().get(result);
            if (Objects.nonNull(endingFillQty) && endingFillQty > 0) {
                allowedOverQty += endingFillQty;
            }
        }
        return allowedOverQty;
    }

    /**
     * 恢复 SKU 实际排产剩余账本。
     * <p>用于已生成结果被回滚或占位结果被抢占后，把对应排产量加回 SKU 实际消费账本。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param restoredQty 恢复量
     * @param reason 恢复原因
     * @param machineCode 机台编码
     * @return 恢复后的剩余量
     */
    public int restoreProductionRemainingQty(LhScheduleContext context,
                                             SkuScheduleDTO sku,
                                             int restoredQty,
                                             String reason,
                                             String machineCode) {
        if (restoredQty <= 0 || Objects.isNull(sku)) {
            return resolveProductionRemainingQty(context, sku);
        }
        int currentRemainingQty = resolveProductionRemainingQty(context, sku);
        int restoredRemainingQty = currentRemainingQty + restoredQty;
        int quotaLimitQty = resolveEmbryoStockSkuQuotaLimit(context, sku);
        if (quotaLimitQty >= 0) {
            restoredRemainingQty = Math.min(restoredRemainingQty, quotaLimitQty);
        }
        if (Objects.nonNull(context)) {
            Integer productionTargetQty = context.getSkuProductionTargetQtyMap().get(buildSkuKey(sku));
            if (Objects.nonNull(productionTargetQty)) {
                restoredRemainingQty = Math.min(restoredRemainingQty, Math.max(0, productionTargetQty));
            }
        }
        if (Objects.nonNull(context) && StringUtils.isNotEmpty(sku.getMaterialCode())) {
            context.getSkuProductionRemainingQtyMap().put(buildSkuKey(sku), restoredRemainingQty);
        }
        restoreEmbryoStockLedger(context, sku, restoredQty, reason, machineCode);
        log.info("SKU实际消费账本恢复, materialCode: {}, machineCode: {}, reason: {}, 恢复量: {}, "
                        + "恢复前剩余: {}, SKU额度上限: {}, 恢复后剩余: {}",
                sku.getMaterialCode(), machineCode, reason, restoredQty, currentRemainingQty,
                quotaLimitQty, restoredRemainingQty);
        return restoredRemainingQty;
    }

    private int resolveInitialProductionRemainingQty(SkuScheduleDTO sku, int targetQty) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        if (shouldUseTargetQtyAsProductionLedger(sku)) {
            return Math.max(0, targetQty);
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        return surplusQty > 0 ? surplusQty : Math.max(0, targetQty);
    }

    private boolean hasProductionLedgerBasis(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return false;
        }
        if (Objects.nonNull(context)
                && context.getSkuProductionRemainingQtyMap().containsKey(buildSkuKey(sku))) {
            return true;
        }
        return sku.getSurplusQty() > 0 || sku.resolveTargetScheduleQty() > 0 || sku.getPendingQty() > 0;
    }

    private boolean shouldUseTargetQtyAsProductionLedger(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return false;
        }
        /*
         * skuTag=ENDING 是S4.3预期收尾及排序标签，不代表当前真实机台窗口已经能够完成收尾。
         * 只有明确进入严格目标场景时才按业务目标量初始化账本；真实收尾会先设置严格标识，
         * 再通过 applyProductionTargetState 统一同步目标和剩余额度。
         */
        return sku.isStrictTargetQty()
                || StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), sku.getConstructionStage())
                || sku.isStrictNewSpecShortageOnly();
    }

    /**
     * 解析结果的数量归整单位，历史前料身份不改变普通双模的数量约束。
     * 胎胚库存硬目标、单模及配置单控保留原数量单位，严格目标本身不是奇数豁免。
     *
     * @param context 排程上下文
     * @param result 当前机台结果
     * @param mouldQty 实际使用模数
     * @return 单模、单控及胎胚库存硬目标为1，其余使用实际模数
     */
    public int resolveAllocationMultiple(LhScheduleContext context, LhScheduleResult result, int mouldQty) {
        return this.resolveAllocationMultiple(context,
                Objects.nonNull(result) ? result.getLhMachineCode() : null,
                mouldQty, this.isEmbryoStockEnding(context, result));
    }

    /**
     * 按实际机台和胎胚硬目标解析数量单位，供目标、班次分配及结果校验共用。
     *
     * @param context 排程上下文
     * @param machineCode 已确定的运行侧机台编码，尚未选机时为空
     * @param mouldQty 实际使用模数
     * @param embryoEnding 是否命中胎胚库存硬目标
     * @return 本运行侧可分配的最小数量单位
     */
    private int resolveAllocationMultiple(LhScheduleContext context, String machineCode,
            int mouldQty, boolean embryoEnding) {
        if (mouldQty <= 1 || embryoEnding
                || LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, machineCode)) {
            return 1;
        }
        return mouldQty;
    }

    /**
     * 校验已分配结果的逐班数量；提交和保存共用规则，不能只检查SKU合计量。
     * @param context 排程上下文
     * @param result 待校验结果
     * @return 所有正量班次均符合数量归整单位时返回true
     */
    public boolean isAllocatedShiftQtyValid(LhScheduleContext context, LhScheduleResult result) {
        int multiple = this.resolveAllocationMultiple(context, result,
                ShiftCapacityResolverUtil.resolveMachineMouldQty(result.getMouldQty()));
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            if (Objects.nonNull(quantity) && quantity > 0 && quantity % multiple != 0) {
                log.error("班次数量不符合模数约束, batchNo: {}, materialCode: {}, productStatus: {}, "
                                + "machineCode: {}, shiftIndex: {}, planQty: {}, multiple: {}",
                        context.getBatchNo(), result.getMaterialCode(), result.getProductStatus(),
                        result.getLhMachineCode(), shiftIndex, quantity, multiple);
                return false;
            }
        }
        return true;
    }

    /**
     * 解析班次分配量。
     * <p>历史前料与普通续作共用模数规则，只有胎胚硬目标、单模和配置单控保留精确尾量。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param allocationQty 原始分配量
     * @param shiftMaxQty 班次最大可排量
     * @param mouldQty 模台数
     * @return 实际班次分配量
     */
    public int resolveAllocatedShiftQty(LhScheduleContext context,
                                        SkuScheduleDTO sku,
                                        int allocationQty,
                                        int shiftMaxQty,
                                        int mouldQty) {
        int multiple = this.resolveAllocationMultiple(context,
                Objects.nonNull(sku) ? sku.getContinuousMachineCode() : null,
                mouldQty, this.isEmbryoStockEnding(context, sku));
        if (multiple == 1) {
            return Math.max(0, allocationQty);
        }
        return ShiftCapacityResolverUtil.normalizeAllocatedShiftQty(allocationQty, shiftMaxQty, multiple);
    }

    /**
     * 按续作实机数量单位归整硫化余量，历史前料只保留生产身份，不另设数量例外。
     * 胎胚库存硬目标应由调用方优先进入专用目标链，本方法不将库存改写为硫化余量。
     *
     * @param context 已加载机台的排程上下文
     * @param sku 当前续作物料及产品状态
     * @return 未消费前的合法余量总目标，不修改原始余量及任何账本
     */
    public int resolveContinuationSurplusTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        MachineScheduleDTO machine = Objects.nonNull(context)
                ? context.getMachineScheduleMap().get(sku.getContinuousMachineCode()) : null;
        int multiple = this.resolveAllocationMultiple(context, sku.getContinuousMachineCode(),
                this.resolveEndingMouldQty(context, sku, machine), this.isEmbryoStockEnding(context, sku));
        return ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(Math.max(0, sku.getSurplusQty()), multiple);
    }

    /**
     * 按实际参与机台共同数量单位建立整组余量目标，L/R整机仍需两侧同量。
     * 同组有合法独立单模时保留其承接奇数的能力，历史前料不能将双模降为单位1。
     *
     * @param context 已确认来源及机台模式的排程上下文
     * @param sku 整组余量来源
     * @param results 已准入的续作结果，包含同一物理机台的L/R侧
     * @return 可由整组实际数量单位表达的总目标，不写账本
     * @throws IllegalStateException 没有实际参与机台时抛出
     */
    public int resolveContinuationSurplusTargetQty(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhScheduleResult> results) {
        Map<String, List<LhScheduleResult>> physicalGroups = results.stream().collect(Collectors.groupingBy(
                result -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())));
        BigInteger commonMultiple = physicalGroups.values().stream().map(sides -> {
            LhScheduleResult first = sides.get(0);
            int sideMultiple = this.resolveAllocationMultiple(context, first, first.getMouldQty());
            return BigInteger.valueOf((long) sideMultiple * sides.size());
        }).reduce(BigInteger::gcd).orElseThrow(() -> new IllegalStateException("余量收尾缺少实际参与机台"));
        return ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(
                Math.max(0, sku.getSurplusQty()), commonMultiple.intValueExact());
    }

    /**
     * 解析排程结果班次分配量。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param allocationQty 原始分配量
     * @param shiftMaxQty 班次最大可排量
     * @param mouldQty 模台数
     * @return 实际班次分配量
     */
    public int resolveAllocatedShiftQty(LhScheduleContext context,
                                        LhScheduleResult result,
                                        int allocationQty,
                                        int shiftMaxQty,
                                        int mouldQty) {
        // 结果已有实际机台身份，统一识别单控与胎胚收尾例外。
        int multiple = this.resolveAllocationMultiple(context, result, mouldQty);
        if (multiple == 1) {
            return Math.max(0, allocationQty);
        }
        return ShiftCapacityResolverUtil.normalizeAllocatedShiftQty(allocationQty, shiftMaxQty, multiple);
    }

    /**
     * 分配含喷砂首检的班次量，首检不参与正常生产模数归整。
     * @param context 排程上下文
     * @param sku SKU
     * @param allocationQty 目标分配量
     * @param shiftMaxQty 班次上限
     * @param mouldQty 模数
     * @param windows 生效清洗窗口
     * @param startTime 分配窗口开始
     * @param endTime 分配窗口结束
     * @return 不超过班次上限的实际数量
     */
    public int resolveAllocatedShiftQty(LhScheduleContext context, SkuScheduleDTO sku,
            int allocationQty, int shiftMaxQty, int mouldQty,
            List<MachineCleaningWindowDTO> windows, Date startTime, Date endTime) {
        List<MachineCleaningWindowDTO> inspections = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                windows, startTime, endTime);
        if (CollectionUtils.isEmpty(inspections)) {
            return this.resolveAllocatedShiftQty(context, sku, allocationQty, shiftMaxQty, mouldQty);
        }
        int inspectionQty = inspections.stream().mapToInt(window -> ShiftCapacityResolverUtil.resolveSandBlastInspectionQty(context, window)).sum();
        return this.resolveSandBlastAllocatedQty(allocationQty, shiftMaxQty, mouldQty,
                inspectionQty, this.isEmbryoStockEnding(context, sku));
    }

    /**
     * 结果回裁及续作使用与SKU分配相同的喷砂口径。
     * @param context 排程上下文
     * @param result 排程结果
     * @param allocationQty 目标分配量
     * @param shiftMaxQty 班次上限
     * @param mouldQty 模数
     * @param windows 生效清洗窗口
     * @param startTime 分配窗口开始
     * @param endTime 分配窗口结束
     * @return 实际数量
     */
    public int resolveAllocatedShiftQty(LhScheduleContext context, LhScheduleResult result,
            int allocationQty, int shiftMaxQty, int mouldQty,
            List<MachineCleaningWindowDTO> windows, Date startTime, Date endTime) {
        List<MachineCleaningWindowDTO> inspections = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                windows, startTime, endTime);
        if (CollectionUtils.isEmpty(inspections)) {
            return this.resolveAllocatedShiftQty(context, result, allocationQty, shiftMaxQty, mouldQty);
        }
        int inspectionQty = inspections.stream().mapToInt(window -> ShiftCapacityResolverUtil.resolveSandBlastInspectionQty(context, window)).sum();
        return this.resolveSandBlastAllocatedQty(allocationQty, shiftMaxQty, mouldQty,
                inspectionQty, this.isEmbryoStockEnding(context, result));
    }

    /**
     * 首检量优先占用真实目标，只有正常生产量沿用原模数规则，最后受班产上限约束。
     * @param allocationQty 原目标
     * @param shiftMaxQty 班次上限
     * @param mouldQty 模数
     * @param configuredInspectionQty 当前班次的首检总量
     * @param exactEnding 是否按胎胚库存精确收尾
     * @return 分配总量
     */
    private int resolveSandBlastAllocatedQty(int allocationQty, int shiftMaxQty, int mouldQty,
            int configuredInspectionQty, boolean exactEnding) {
        int boundedQty = Math.max(0, Math.min(allocationQty, shiftMaxQty));
        if (exactEnding) {
            return boundedQty;
        }
        int inspectionQty = Math.min(boundedQty, configuredInspectionQty);
        int normalQty = ShiftCapacityResolverUtil.normalizeAllocatedShiftQty(
                boundedQty - inspectionQty, shiftMaxQty - inspectionQty, mouldQty);
        return Math.min(shiftMaxQty, inspectionQty + normalQty);
    }

    /**
     * 解析最终收尾判断使用的严格目标量。
     * <p>成型胎胚库存收尾属于精确硬目标，直接使用已经完成单胎胚库存赋值或共用胎胚分摊后的SKU目标量，
     * 不再按模台数向上归整；普通收尾继续沿用共用胎胚仅取硫化余量、单胎胚取MAX(余量,库存)并按模台数归整的口径。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 最终收尾比较目标量
     */
    public int resolveFinalEndingTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        return resolveFinalEndingTargetQty(context, sku, false);
    }

    /**
     * 按胎胚静态关系解析排后最终收尾目标量。
     * <p>排产阶段共用胎胚用运行态活跃生产单元判断；排后最终复核必须用胎胚静态关系判断，
     * 避免运行态集合在排产过程中被消耗/移除后把共用胎胚误判成单胎胚。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 最终收尾比较目标量
     */
    public int resolveFinalEndingTargetQtyByStaticRelation(LhScheduleContext context, SkuScheduleDTO sku) {
        return resolveFinalEndingTargetQty(context, sku, true);
    }

    /**
     * 解析结果行 isEnd 最终判定使用的余量收尾比较目标量。
     * <p>{@code isEnd} 只标识硫化余量是否排完，不标识胎胚库存是否清空。因此本方法
     * 使用硫化余量；已明确按奇数加一建立严格总目标时使用该归整目标，不读取胎胚库存，与排产控量使用的
     * {@link #resolveFinalEndingTargetQty(LhScheduleContext, SkuScheduleDTO)} 完全分离，
     * 避免“胎胚库存排完但余量仍有剩余”被误标为收尾。</p>
     * <p>典型场景：硫化余量 100、胎胚库存 30 且命中胎胚收尾时，胎胚库存排完只代表
     * 本批胎胚用尽，余量仍需下批胎胚继续排，此时结果行不得标识收尾。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 共用胎胚返回已分摊额度，普通余量收尾返回已建立的精确比较目标
     */
    public int resolveSurplusEndingTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            return Math.max(0, context.getEmbryoStockSkuQuotaMap().getOrDefault(this.buildSkuKey(sku), 0));
        }
        if (Objects.isNull(sku)) {
            return 0;
        }
        /*
         * 提前生产 SKU 当月 TOTAL_QTY 为 0、硫化余量同样为 0，
         * 其收尾需求由中心运行视图建立的唯一总目标承载，必须先读取该目标，
         * 否则 isEnd 会恒定落入“无余量”分支而误判为已收尾。
         */
        Integer earlyProductionTargetQty =
                EarlyProductionQuantityCalculator.resolveActiveFutureOnlyEndingTargetQty(context, sku);
        if (Objects.nonNull(earlyProductionTargetQty)) {
            return Math.max(0, earlyProductionTargetQty);
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        int roundedQty = ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(surplusQty,
                this.resolveEndingMouldQty(context, sku, null));
        Integer ledgerTarget = Objects.nonNull(context)
                ? context.getSkuProductionTargetQtyMap().get(this.buildSkuKey(sku)) : null;
        // 补偿副本的DTO可能仅承载剩余量，仍按共享账本的唯一总目标判断是否真正排完。
        boolean roundedTargetEstablished = sku.resolveTargetScheduleQty() == roundedQty
                || Objects.equals(ledgerTarget, roundedQty);
        if ((sku.isStrictTargetQty() || Objects.equals(ledgerTarget, roundedQty))
                && !sku.isStrictNewSpecShortageOnly()
                && !this.isEmbryoStockEnding(context, sku) && roundedTargetEstablished) {
            return roundedQty;
        }
        return surplusQty;
    }

    /**
     * 解析最终收尾比较目标，共用胎胚身份优先读取中心分摊额度。
     *
     * @param context 排程上下文
     * @param sku 待校验SKU
     * @param useStaticEmbryoRelation 是否使用原始胎胚关系
     * @return 最终精确比较目标
     */
    private int resolveFinalEndingTargetQty(LhScheduleContext context, SkuScheduleDTO sku,
                                           boolean useStaticEmbryoRelation) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        if (this.isSharedEmbryoStockEnding(context, sku)) {
            return Math.max(0, context.getEmbryoStockSkuQuotaMap().getOrDefault(this.buildSkuKey(sku), 0));
        }
        int originalTargetQty = Math.max(0, sku.resolveTargetScheduleQty());
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(sku.getMouldQty());
        if (isEmbryoStockEnding(context, sku)) {
            log.info("最终收尾目标量解析, materialCode: {}, 胎胚编码: {}, 原始目标量: {}, "
                            + "精确硬目标: {}, 模台数: {}, 最终比较目标: {}, rule: 胎胚库存硬目标不做模台数归整",
                    sku.getMaterialCode(), sku.getEmbryoCode(), originalTargetQty,
                    originalTargetQty, mouldQty, originalTargetQty);
            return originalTargetQty;
        }
        if (sku.isStrictTargetQty()) {
            int roundedSurplusTarget = this.resolveSurplusEndingTargetQty(context, sku);
            Integer ledgerTarget = Objects.nonNull(context)
                    ? context.getSkuProductionTargetQtyMap().get(this.buildSkuKey(sku)) : null;
            if (!sku.isStrictNewSpecShortageOnly() && roundedSurplusTarget > sku.getSurplusQty()
                    && Objects.equals(ledgerTarget, roundedSurplusTarget)
                    && context.resolveSubstitutionExactScheduleQty(sku) <= 0) {
                return roundedSurplusTarget;
            }
            log.info("最终收尾目标量解析, materialCode: {}, 胎胚编码: {}, 原始目标量: {}, "
                            + "精确硬目标: {}, 模台数: {}, 最终比较目标: {}, rule: 严格目标不做模台数归整",
                    sku.getMaterialCode(), sku.getEmbryoCode(), originalTargetQty,
                    originalTargetQty, mouldQty, originalTargetQty);
            return originalTargetQty;
        }
        /*
         * 当前月 TOTAL_QTY=0 的提前生产 SKU 已由中心运行视图建立唯一总目标。调用处必须在
         * 通用余量和胎胚库存收尾计算之前读取该目标，避免排前收尾判断与排后 isEnd 判断再次
         * 回落到 surplusQty=0 或局部胎胚库存口径。成型胎胚库存硬目标已在上方优先处理。
         */
        Integer earlyProductionTargetQty =
                EarlyProductionQuantityCalculator.resolveActiveFutureOnlyEndingTargetQty(context, sku);
        if (Objects.nonNull(earlyProductionTargetQty)) {
            return earlyProductionTargetQty;
        }

        int surplusQty = Math.max(0, sku.getSurplusQty());
        int embryoStock = Math.max(0, sku.getEmbryoStock());
        boolean sharedEmbryo = useStaticEmbryoRelation
                ? countOriginalSkusSharingEmbryo(context, sku) > 1
                : isSharedEmbryoInWindow(context, sku);
        int baseTargetQty = sharedEmbryo ? surplusQty : Math.max(surplusQty, embryoStock);
        int finalTargetQty = ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(baseTargetQty, mouldQty);
        if (sharedEmbryo && embryoStock > surplusQty) {
            log.debug("共用胎胚收尾判定比较量下调, materialCode: {}, 胎胚编码: {}, "
                            + "原口径MAX(余量,库存): {}, 新口径仅余量: {}, 下调幅度: {}",
                    sku.getMaterialCode(), sku.getEmbryoCode(),
                    Math.max(surplusQty, embryoStock), surplusQty,
                    Math.max(surplusQty, embryoStock) - surplusQty);
        }
        log.debug("最终收尾目标量解析, materialCode: {}, 胎胚编码: {}, 原始目标量: {}, "
                        + "精确硬目标: 无, 共用胎胚: {}, 胎胚关系口径: {}, 基础比较量: {}, 模台数: {}, 最终比较目标: {}",
                sku.getMaterialCode(), sku.getEmbryoCode(), originalTargetQty,
                sharedEmbryo, useStaticEmbryoRelation ? "静态关系" : "运行态活跃",
                baseTargetQty, mouldQty, finalTargetQty);
        return finalTargetQty;
    }

    /**
     * 解析账本裁剪后的班次保留量。
     * <p>成型胎胚库存收尾必须严格保留剩余胎胚库存数量，不按模台数向下裁成偶数。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param retainedQty 原始保留量
     * @param mouldQty 模台数
     * @return 实际保留量
     */
    private int resolveRetainedShiftQty(LhScheduleContext context,
                                        SkuScheduleDTO sku,
                                        int retainedQty,
                                        int mouldQty) {
        if (isEmbryoStockEnding(context, sku)) {
            return Math.max(0, retainedQty);
        }
        return normalizeRetainedShiftQty(retainedQty, mouldQty);
    }

    /**
     * 喷砂班次回裁时保留独立首检量，正常生产部分继续按原收尾模数规则向下规整。
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param retainedQty 账本允许保留量
     * @param mouldQty 模数
     * @param result 当前结果
     * @param shift 回裁班次
     * @return 实际保留量
     */
    private int resolveRetainedShiftQty(LhScheduleContext context, SkuScheduleDTO sku,
            int retainedQty, int mouldQty, LhScheduleResult result, LhShiftConfigVO shift) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        if (Objects.isNull(machine) || CleaningScheduleRuleUtil.shouldSkipCleaningByResultEnding(result)
                || this.isEmbryoStockEnding(context, sku)) {
            return this.resolveRetainedShiftQty(context, sku, retainedQty, mouldQty);
        }
        int inspectionQty = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                machine.getCleaningWindowList(), ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex()),
                shift.getShiftEndDateTime()).stream()
                .mapToInt(window -> ShiftCapacityResolverUtil.resolveSandBlastInspectionQty(context, window)).sum();
        if (inspectionQty <= 0) {
            return this.resolveRetainedShiftQty(context, sku, retainedQty, mouldQty);
        }
        int retainedInspectionQty = Math.min(Math.max(0, retainedQty), inspectionQty);
        return retainedInspectionQty + this.normalizeRetainedShiftQty(retainedQty - retainedInspectionQty, mouldQty);
    }

    /**
     * 按模台数向下规整实际保留量。
     * <p>本方法只收敛正式生产部分；调用方独立保护首检真实分摊，不将其尾数一并裁掉。</p>
     *
     * @param retainedQty 当前保留量
     * @param mouldQty 模台数
     * @return 规整后的保留量
     */
    private int normalizeRetainedShiftQty(int retainedQty, int mouldQty) {
        if (retainedQty <= 0) {
            return 0;
        }
        int resolvedMouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(mouldQty);
        if (resolvedMouldQty <= 1) {
            return retainedQty;
        }
        return retainedQty / resolvedMouldQty * resolvedMouldQty;
    }

    /**
     * 按机台实际开产时间收敛目标排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @return 收敛后的目标排产量
     */
    public int refineTargetQtyByMachineCapacity(LhScheduleContext context,
                                                SkuScheduleDTO sku,
                                                MachineScheduleDTO machine,
                                                Date switchStartTime,
                                                Date productionStartTime,
                                                List<LhShiftConfigVO> shifts) {
        return refineTargetQtyByMachineCapacity(context, sku, machine, switchStartTime,
                productionStartTime, shifts, null);
    }

    /**
     * 按机台实际开产时间收敛目标排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param switchStartTime 切换开始时间
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @param scheduleType 排程类型
     * @return 收敛后的目标排产量
     */
    public int refineTargetQtyByMachineCapacity(LhScheduleContext context,
                                                SkuScheduleDTO sku,
                                                MachineScheduleDTO machine,
                                                Date switchStartTime,
                                                Date productionStartTime,
                                                List<LhShiftConfigVO> shifts,
                                                String scheduleType) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        int currentTargetQty = sku.resolveTargetScheduleQty();
        // 试制/收尾SKU严格限制目标量，不允许为了凑满班次而超排。
        // 满排模式下的正式/量试SKU才会根据真实机台窗口再次收敛目标量。
        if (currentTargetQty <= 0 || !isFullCapacityMode(context) || sku.isStrictTargetQty()) {
            return Math.max(currentTargetQty, 0);
        }
        int actualCapacityQty = resolveActualWindowCapacity(
                context, sku, machine, switchStartTime, productionStartTime, shifts, scheduleType);
        if (actualCapacityQty <= 0) {
            return 0;
        }
        return Math.min(currentTargetQty, actualCapacityQty);
    }

    /**
     * 判断当前是否为按产能满排模式。
     *
     * @param context 排程上下文
     * @return true-按产能满排，false-按需求排产
     */
    public boolean isFullCapacityMode(LhScheduleContext context) {
        LhScheduleConfig scheduleConfig = context != null ? context.getScheduleConfig() : null;
        if (Objects.isNull(scheduleConfig)) {
            return LhScheduleConstant.ENABLE_FULL_CAPACITY_SCHEDULING == 1;
        }
        return scheduleConfig.getScheduleTargetMode() == ScheduleTargetModeEnum.CAPACITY_FULL;
    }

    /**
     * 解析理论窗口产能上限。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 理论窗口产能上限
     */
    private int resolveTheoreticalWindowCapacity(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || sku.getShiftCapacity() <= 0) {
            return Math.max(0, sku != null ? sku.getPendingQty() : 0);
        }
        List<LhShiftConfigVO> shifts = this.resolveScheduleShifts(context);
        if (CollectionUtils.isEmpty(shifts)) {
            return Math.max(0, sku.getPendingQty());
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(sku.getMouldQty());
        int totalCapacity = 0;
        for (LhShiftConfigVO shift : shifts) {
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                    context, shift, shift.getShiftStartDateTime());
            if (Objects.isNull(control) || !control.isCanSchedule()) {
                continue;
            }
            long availableSeconds = (control.getEffectiveEndTime().getTime() - control.getEffectiveStartTime().getTime()) / 1000L;
            int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacity(
                    sku.getShiftCapacity(),
                    sku.getLhTimeSeconds(),
                    mouldQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                    availableSeconds);
            totalCapacity += ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
        }
        return Math.max(0, totalCapacity);
    }

    /**
     * 解析机台在剩余窗口内的实际可排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @return 实际可排产量
     */
    private int resolveActualWindowCapacity(LhScheduleContext context,
                                            SkuScheduleDTO sku,
                                            MachineScheduleDTO machine,
                                            Date switchStartTime,
                                            Date productionStartTime,
                                            List<LhShiftConfigVO> shifts) {
        return resolveActualWindowCapacity(context, sku, machine, switchStartTime,
                productionStartTime, shifts, null);
    }

    /**
     * 解析机台在剩余窗口内的实际可排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param switchStartTime 切换开始时间
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @param scheduleType 排程类型
     * @return 实际可排产量
     */
    private int resolveActualWindowCapacity(LhScheduleContext context,
                                            SkuScheduleDTO sku,
                                            MachineScheduleDTO machine,
                                            Date switchStartTime,
                                            Date productionStartTime,
                                            List<LhShiftConfigVO> shifts,
                                            String scheduleType) {
        if (Objects.isNull(context)
                || Objects.isNull(sku)
                || Objects.isNull(machine)
                || Objects.isNull(productionStartTime)
                || CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        int shiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                context, machine, sku.getShiftCapacity());
        int lhTimeSeconds = sku.getLhTimeSeconds();
        if (shiftCapacity <= 0 && lhTimeSeconds <= 0) {
            return 0;
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
        Date mouldChangeCompleteTime = resolveMouldChangeCompleteTime(context, switchStartTime, scheduleType);
        EquipmentPlanOverlapResult precisionOverlap = equipmentPlanTimelineResolver.resolveChangeoverOverlap(
                context, machine, sku, switchStartTime, mouldChangeCompleteTime, scheduleType);
        if (precisionOverlap.isUnsupported()) {
            return 0;
        }
        if (precisionOverlap.isSupported() && productionStartTime.before(precisionOverlap.getTimeline().getProductionResumeTime())) {
            productionStartTime = precisionOverlap.getTimeline().getProductionResumeTime();
        }
        RepairPlanResult repairPlanResult = LhRepairPlanScheduleService.resolveForScheduling(
                context, machine.getMachineCode(), sku, "目标量预演", machine.getEstimatedEndTime(),
                switchStartTime, mouldChangeCompleteTime);
        boolean plannedRepairAffectingSwitch = repairPlanResult.isPlannedRepairAffectingSwitch();
        Date firstInspectionBaseTime = plannedRepairAffectingSwitch
                ? repairPlanResult.getProductionNotBefore()
                : mouldChangeCompleteTime;
        /*
         * 目标量预演与最终排产共用维修后预热完成时刻：正规、小批量不会在
         * 试制/量试中班门禁方法内主动抬高开产点，因此这里先显式取现有开产点与维修恢复点的较晚值，
         * 避免预演仍从维修或预热区间开始累计产能。
         */
        Date repairAdjustedProductionStartTime = plannedRepairAffectingSwitch
                && productionStartTime.before(firstInspectionBaseTime)
                ? firstInspectionBaseTime : productionStartTime;
        productionStartTime = FirstInspectionQtyUtil.resolveTrialProductionStartTime(
                context, sku, shifts, firstInspectionBaseTime, repairAdjustedProductionStartTime, scheduleType);
        if (Objects.isNull(productionStartTime)) {
            return 0;
        }
        Date firstProductionStartTime = ShiftProductionControlUtil.resolveFirstSchedulableStartIgnoringCleaning(
                context,
                machine.getMachineCode(),
                productionStartTime,
                shifts,
                shiftCapacity,
                lhTimeSeconds,
                mouldQty);
        boolean precisionTypeBlockInspectionOnly = Objects.isNull(firstProductionStartTime)
                && precisionOverlap.isSupported() && ScheduleTypeEnum.TYPE_BLOCK.getCode().equals(scheduleType)
                && Objects.equals(productionStartTime, shifts.get(shifts.size() - 1).getShiftEndDateTime());
        if (firstProductionStartTime == null && !precisionTypeBlockInspectionOnly) {
            return 0;
        }
        if (precisionTypeBlockInspectionOnly) {
            // 正常生产恰在窗口末端时，继续核对切换内首检能否完整落在可写班次。
            firstProductionStartTime = productionStartTime;
        }
        // 收尾SKU若3天内可完成，不再把清洗作为产能约束参与目标量估算。
        List<MachineCleaningWindowDTO> cleaningWindowList = resolveEffectiveCleaningWindowList(
                context, machine, sku, switchStartTime, firstProductionStartTime);
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);

        List<MachineMaintenanceWindowDTO> maintenanceWindowList =
                LhRepairPlanScheduleService.adaptCapacityWindowsForSwitch(
                        ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                                context, context.getDevicePlanShutList(), machine.getMachineCode(),
                                machine.getMaintenanceWindowList()), switchStartTime, mouldChangeCompleteTime);
        Date cursorStartTime = firstProductionStartTime;
        int totalQty = 0;
        LhShiftConfigVO firstInspectionShift = FirstInspectionQtyUtil.resolveFirstInspectionAttributionShift(
                context, sku, shifts, firstInspectionBaseTime, scheduleType);
        int firstInspectionShiftIndex = Objects.isNull(firstInspectionShift)
                || Objects.isNull(firstInspectionShift.getShiftIndex()) ? -1 : firstInspectionShift.getShiftIndex();
        List<LhShiftConfigVO> inspectionShifts = CollectionUtils.isEmpty(context.getScheduleWindowShifts())
                ? shifts : context.getScheduleWindowShifts();
        EquipmentPlanTimeline parallelTimeline = precisionOverlap.getTimeline();
        FirstInspectionAllocationPlan firstInspectionAllocationPlan = precisionOverlap.isSupported()
                ? FirstInspectionAllocationUtil.buildPrecisionQuantityPlan(context, sku, inspectionShifts,
                        parallelTimeline.getInspectionStartTime(), mouldChangeCompleteTime,
                        shiftCapacity, Math.max(sku.resolveTargetScheduleQty(), shiftCapacity), scheduleType, machine.getMachineCode(), null, parallelTimeline.getPrecisionPlanId())
                : FirstInspectionAllocationUtil.buildPlan(
                        context, sku, inspectionShifts, mouldChangeCompleteTime,
                        productionStartTime,
                        shiftCapacity, Math.max(sku.resolveTargetScheduleQty(), shiftCapacity),
                        scheduleType, machine.getMachineCode(), null);
        Date combinedInspectionReady = precisionOverlap.isSupported() ? null
                : LhRepairPlanScheduleService.resolveForwardInspectionReady(
                        context, machine.getMachineCode(), scheduleType, switchStartTime, mouldChangeCompleteTime);
        Date includedRepairReady = precisionOverlap.isSupported() ? null
                : LhRepairPlanScheduleService.resolveIncludedInspectionReady(
                        context, sku, machine.getMachineCode(), scheduleType, switchStartTime, mouldChangeCompleteTime);
        if (combinedInspectionReady != null) {
            // 正常生产从换模完成开始不代表首检必须等到该点；较晚的真实生产门禁仍然保留。
            Date inspectionReadyTime = includedRepairReady != null ? includedRepairReady : combinedInspectionReady;
            if (includedRepairReady == null || firstProductionStartTime.after(mouldChangeCompleteTime)) {
                inspectionReadyTime = firstProductionStartTime.after(inspectionReadyTime)
                        ? firstProductionStartTime : inspectionReadyTime;
            }
            firstInspectionAllocationPlan = FirstInspectionAllocationUtil.buildPlan(
                    context, sku, inspectionShifts, mouldChangeCompleteTime, inspectionReadyTime,
                    shiftCapacity, Math.max(sku.resolveTargetScheduleQty(), shiftCapacity),
                    scheduleType, machine.getMachineCode(), null, includedRepairReady != null
                            ? FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER_AFTER_REPAIR
                            : FirstInspectionTimingMode.START_AT_PRODUCTION_READY);
        }
        if ((precisionOverlap.isSupported() || combinedInspectionReady != null)
                && !firstInspectionAllocationPlan.isValid()) {
            return 0;
        }
        if (precisionTypeBlockInspectionOnly && !firstInspectionAllocationPlan.hasPositiveQuantityInShifts(shifts)) {
            return 0;
        }
        if (precisionOverlap.isSupported() && StringUtils.isNotBlank(equipmentPlanTimelineResolver.resolveInspectionOverlapReason(
                context, firstInspectionAllocationPlan, switchStartTime))) {
            return 0;
        }
        Map<Integer, Integer> firstInspectionQtyMap =
                FirstInspectionAllocationUtil.toShiftQtyMap(firstInspectionAllocationPlan);
        boolean crossShiftInspection = firstInspectionAllocationPlan.hasQuantityTimeline();
        cursorStartTime = FirstInspectionQtyUtil.resolveProductionStartAfterFirstInspection(
                sku, scheduleType, cursorStartTime, firstInspectionAllocationPlan);
        Date normalProductionStart = cursorStartTime;
        int firstInspectionQty = crossShiftInspection
                ? firstInspectionAllocationPlan.getInspectionQty()
                : FirstInspectionQtyUtil.resolvePreviewFirstInspectionQty(
                        context, sku, firstInspectionShift, shiftCapacity,
                        Math.max(sku.resolveTargetScheduleQty(), shiftCapacity),
                        scheduleType, machine.getMachineCode());
        boolean started = false;
        for (LhShiftConfigVO shift : shifts) {
            if (!started) {
                if (cursorStartTime.before(shift.getShiftEndDateTime())) {
                    started = true;
                } else {
                    continue;
                }
            }
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(context, shift, cursorStartTime);
            if (Objects.isNull(control) || !control.isCanSchedule()) {
                continue;
            }
            Date effectiveStartTime = control.getEffectiveStartTime();
            Date effectiveEndTime = control.getEffectiveEndTime();
            int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                    context.getDevicePlanShutList(),
                    cleaningWindowList,
                    maintenanceWindowList,
                    machine.getMachineCode(),
                    effectiveStartTime,
                    effectiveEndTime,
                    shiftCapacity,
                    lhTimeSeconds,
                    mouldQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                    dryIceLossQty,
                    dryIceDurationHours,
                    shift,
                    configPlusShiftType,
                    scheduleType,
                    plannedRepairFixedQty, normalProductionStart);
            shiftMaxQty = ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
            int currentShiftInspectionQty = crossShiftInspection
                    ? Math.max(0, firstInspectionQtyMap.getOrDefault(shift.getShiftIndex(), 0)) : 0;
            int effectiveFirstInspectionShiftIndex = crossShiftInspection
                    ? (currentShiftInspectionQty > 0 ? shift.getShiftIndex() : -1)
                    : firstInspectionShiftIndex;
            int effectiveFirstInspectionQty = crossShiftInspection
                    ? currentShiftInspectionQty : firstInspectionQty;
            shiftMaxQty = FirstInspectionQtyUtil.resolveNormalCapacityAfterFirstInspection(
                    context, sku, shift, shiftMaxQty, effectiveFirstInspectionShiftIndex,
                    effectiveFirstInspectionQty, shiftCapacity, scheduleType, machine.getMachineCode());
            if (shiftMaxQty <= 0) {
                continue;
            }
            totalQty += shiftMaxQty;
            cursorStartTime = effectiveEndTime;
        }
        if (crossShiftInspection) {
            totalQty += firstInspectionQty;
        } else {
            totalQty += resolveFirstInspectionCapacityOutsideProductionWindow(
                    context, sku, shifts, firstInspectionShift, firstProductionStartTime,
                    shiftCapacity, totalQty, scheduleType, machine.getMachineCode());
        }
        return Math.max(totalQty, 0);
    }

    private Date resolveMouldChangeCompleteTime(LhScheduleContext context, Date switchStartTime, String scheduleType) {
        if (Objects.isNull(switchStartTime)) {
            return null;
        }
        if (StringUtils.equals(ScheduleTypeEnum.NEW_SPEC.getCode(), scheduleType)) {
            return LhScheduleTimeUtil.addHours(switchStartTime, LhScheduleTimeUtil.getMouldChangeTotalHours(context));
        }
        if (StringUtils.equals(ScheduleTypeEnum.TYPE_BLOCK.getCode(), scheduleType)) {
            return LhScheduleTimeUtil.addHours(switchStartTime, LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context));
        }
        return null;
    }

    private int resolveFirstInspectionCapacityOutsideProductionWindow(LhScheduleContext context,
                                                                       SkuScheduleDTO sku,
                                                                       List<LhShiftConfigVO> shifts,
                                                                       LhShiftConfigVO attributionShift,
                                                                       Date firstProductionStartTime,
                                                                       int shiftCapacity,
                                                                       int remainingQty,
                                                                       String scheduleType,
                                                                       String machineCode) {
        if (Objects.isNull(attributionShift) || Objects.isNull(firstProductionStartTime)
                || firstProductionStartTime.before(attributionShift.getShiftEndDateTime())) {
            return 0;
        }
        Map<Integer, Integer> firstInspectionCapacityMap = FirstInspectionQtyUtil.applyFirstInspectionQtyToCapacityMap(
                context, sku, shifts, attributionShift, new LinkedHashMap<Integer, Integer>(0),
                shiftCapacity, Math.max(remainingQty, shiftCapacity),
                scheduleType, machineCode);
        Integer firstInspectionQty = firstInspectionCapacityMap.get(attributionShift.getShiftIndex());
        return Math.max(0, Objects.isNull(firstInspectionQty) ? 0 : firstInspectionQty);
    }

    /**
     * 解析用于排产估算的清洗窗口。
     *
     * @param context 排程上下文
     * @param machine 机台
     * @param sku SKU 排程数据
     * @param switchStartTime 切换开始时间
     * @param firstProductionStartTime 首个可排产开始时间
     * @return 有效清洗窗口列表
     */
    private List<MachineCleaningWindowDTO> resolveEffectiveCleaningWindowList(LhScheduleContext context,
                                                                              MachineScheduleDTO machine,
                                                                              SkuScheduleDTO sku,
                                                                              Date switchStartTime,
                                                                              Date firstProductionStartTime) {
        if (Objects.isNull(machine)) {
            return new ArrayList<>(0);
        }
        List<MachineCleaningWindowDTO> windows = new ArrayList<>(0);
        if (!CollectionUtils.isEmpty(machine.getCleaningWindowList())
                && !CleaningScheduleRuleUtil.shouldSkipCleaningBySkuEnding(context, sku)) {
            List<MachineCleaningWindowDTO> actualWindows = switchStartTime == null
                    ? machine.getCleaningWindowList().stream()
                    .map(window -> LhCleaningRepairOverlapPolicy.projectContinuationWindow(context, window))
                    .collect(Collectors.toList()) : machine.getCleaningWindowList();
            windows.addAll(MachineCleaningOverlapUtil.excludeOverlapWindows(
                    actualWindows, switchStartTime, firstProductionStartTime));
        }
        return cleaningOverlapResolver.appendReplacementCapacityWindow(context, machine.getMachineCode(),
                sku.getMaterialCode(), sku.getProductStatus(), windows);
    }

    /**
     * 获取排程窗口班次。
     *
     * @param context 排程上下文
     * @return 班次列表
     */
    private List<LhShiftConfigVO> resolveScheduleShifts(LhScheduleContext context) {
        if (Objects.isNull(context)) {
            return new ArrayList<>(0);
        }
        if (!CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return context.getScheduleWindowShifts();
        }
        if (Objects.isNull(context.getScheduleDate())) {
            return new ArrayList<>(0);
        }
        return LhScheduleTimeUtil.buildDefaultScheduleShifts(context, context.getScheduleDate());
    }

    /**
     * 计算 SKU 在当前排程窗口内所有可用机台的合计产能。
     * <p>用于收尾判断规则2和多机台排产目标量封顶。</p>
     * <p>对每台候选机台，按机台预计可用时间起算窗口内各班次可排量并汇总。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 多台可用机台在窗口内的合计可排产量
     */
    public int calcSkuTotalAvailableCapacityInWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return 0;
        }
        IMachineMatchStrategy matchStrategy = getMachineMatchStrategy();
        if (Objects.isNull(matchStrategy)) {
            log.warn("机台匹配策略未注入，无法计算多机台合计产能, materialCode: {}", sku.getMaterialCode());
            return 0;
        }
        /*
         * 收尾产能计算会反复调用正向选机，但该调用只消费候选集合与排序结果，不属于最终选机决策。
         * 静默优先级明细日志，避免 Machine×SKU 试算把完整候选排序文本重复写入应用日志。
         */
        context.enterPriorityTraceMuteScope();
        List<MachineScheduleDTO> candidates;
        try {
            candidates = matchStrategy.matchMachines(context, sku);
        } finally {
            context.exitPriorityTraceMuteScope();
        }
        if (CollectionUtils.isEmpty(candidates)) {
            log.debug("SKU无候选机台，多机台合计产能为0, materialCode: {}", sku.getMaterialCode());
            return 0;
        }
        List<LhShiftConfigVO> shifts = resolveScheduleShifts(context);
        if (CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        int totalCapacity = 0;
        for (MachineScheduleDTO machine : candidates) {
            int machineCapacity = calculateMachineAvailableCapacityInWindow(context, sku, machine, shifts);
            totalCapacity += machineCapacity;
        }
        if (!context.isNewSpecProposalPreview()) {
            log.debug("SKU多机台合计产能计算完成, materialCode: {}, 候选机台数: {}, 合计产能: {}",
                    sku.getMaterialCode(), candidates.size(), totalCapacity);
        }
        return totalCapacity;
    }

    /**
     * 计算 SKU 收尾判定使用的窗口可用产能。
     * <p>续作在机 SKU 按续作机台自身窗口产能计算；新增 SKU 按候选机台合计产能计算。
     * 续作机台通常不参与新增选机，直接走新增选机口径会低估窗口产能，导致仍有硫化余量
     * 且可在窗口内排完的续作 SKU 被漏判为收尾。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 窗口可用产能
     */
    public int calcSkuEndingAvailableCapacityInWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return 0;
        }
        // 续作在机 SKU 已绑定续作机台，按续作机台自身窗口产能判断能否排完硫化余量。
        String continuousMachineCode = sku.getContinuousMachineCode();
        if (StringUtils.isNotEmpty(continuousMachineCode)) {
            MachineScheduleDTO machine = Objects.nonNull(context.getMachineScheduleMap())
                    ? context.getMachineScheduleMap().get(continuousMachineCode) : null;
            if (Objects.nonNull(machine)) {
                List<LhShiftConfigVO> shifts = resolveScheduleShifts(context);
                if (!CollectionUtils.isEmpty(shifts)) {
                    // 续作仍有硫化余量时从T日首个可排班次起排，据此估算续作机台窗口产能。
                    Date startTime = shifts.get(0).getShiftStartDateTime();
                    return calcMachineAvailableCapacityByStartTime(
                            context, sku, machine, null, startTime, shifts,
                            ScheduleTypeEnum.CONTINUOUS.getCode());
                }
            }
        }
        return calcSkuTotalAvailableCapacityInWindow(context, sku);
    }

    /**
     * 判断 SKU 硫化余量是否可在当前排程窗口内完成。
     * <p>该口径复用候选机台真实窗口产能，产能计算已按班次控制、换模时间和设备停机时段扣减。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-窗口真实产能可覆盖硫化余量；false-无法覆盖或无有效余量
     */
    public boolean canFinishSurplusInActualWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return false;
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        if (surplusQty <= 0) {
            return false;
        }
        int totalAvailableCapacity = calcSkuTotalAvailableCapacityInWindow(context, sku);
        boolean canFinish = totalAvailableCapacity >= surplusQty;
        log.info("SKU硫化余量窗口完成能力判断, materialCode: {}, surplusQty: {}, actualWindowCapacity: {}, canFinish: {}",
                sku.getMaterialCode(), surplusQty, totalAvailableCapacity, canFinish);
        return canFinish;
    }

    /**
     * 按候选机台真实窗口产能计算结构排序使用的收尾天数。
     * <p>逐日汇总所有候选机台的实际可排量，目标量首次被覆盖的当天即为最晚收尾日。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 收尾天数；0-无目标量；-1-窗口内无法收敛
     */
    public int calcSkuActualEndingDaysInWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return -1;
        }
        int targetScheduleQty = Math.max(0, sku.resolveTargetScheduleQty());
        if (targetScheduleQty <= 0) {
            return 0;
        }
        IMachineMatchStrategy matchStrategy = getMachineMatchStrategy();
        if (Objects.isNull(matchStrategy)) {
            log.warn("机台匹配策略未注入，无法计算真实收尾天数, materialCode: {}", sku.getMaterialCode());
            return -1;
        }
        List<MachineScheduleDTO> candidates = matchStrategy.matchMachines(context, sku);
        if (CollectionUtils.isEmpty(candidates)) {
            return -1;
        }
        List<LhShiftConfigVO> shifts = resolveScheduleShifts(context);
        if (CollectionUtils.isEmpty(shifts)) {
            return -1;
        }
        LinkedHashMap<LocalDate, Integer> totalCapacityByDate = initCapacityByDate(shifts);
        for (MachineScheduleDTO machine : candidates) {
            Map<LocalDate, Integer> machineCapacityByDate = calculateMachineAvailableCapacityByDateInWindow(
                    context, sku, machine, shifts);
            for (Map.Entry<LocalDate, Integer> entry : machineCapacityByDate.entrySet()) {
                totalCapacityByDate.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }
        int cumulativeCapacity = 0;
        int endingDays = 0;
        for (Integer capacityQty : totalCapacityByDate.values()) {
            endingDays++;
            cumulativeCapacity += Math.max(0, capacityQty == null ? 0 : capacityQty);
            if (cumulativeCapacity >= targetScheduleQty) {
                return endingDays;
            }
        }
        return -1;
    }

    /**
     * 评估结构收尾排序专用的未来 N 天有效产能。
     * <p>口径固定为“未来结构收尾判定天数内，首选机台在真实换模/续作条件下的有效产能是否覆盖硫化余量”。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 结构收尾评估快照
     */
    public StructureEndingCapacitySnapshot evaluateStructureEndingCapacity(LhScheduleContext context, SkuScheduleDTO sku) {
        int structureEndingDays = resolveStructureEndingDays(context);
        StructureEndingCapacitySnapshot emptySnapshot = StructureEndingCapacitySnapshot.empty(structureEndingDays);
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return emptySnapshot;
        }
        IMachineMatchStrategy matchStrategy = getMachineMatchStrategy();
        if (Objects.isNull(matchStrategy)) {
            log.warn("机台匹配策略未注入，无法评估结构收尾有效产能, materialCode: {}", sku.getMaterialCode());
            return emptySnapshot;
        }
        List<MachineScheduleDTO> candidates = matchStrategy.matchMachines(context, sku);
        if (CollectionUtils.isEmpty(candidates) || Objects.isNull(candidates.get(0))) {
            log.info("结构收尾有效产能评估跳过, materialCode: {}, reason: 无候选机台", sku.getMaterialCode());
            return emptySnapshot;
        }
        MachineScheduleDTO machine = candidates.get(0);
        List<LhShiftConfigVO> structureShifts = resolveStructurePriorityShifts(context, structureEndingDays);
        if (CollectionUtils.isEmpty(structureShifts)) {
            log.info("结构收尾有效产能评估跳过, materialCode: {}, reason: 无结构收尾班次窗口", sku.getMaterialCode());
            return emptySnapshot;
        }
        LinkedHashMap<Integer, Integer> theoreticalShiftCapacityMap = calculateMachineAvailableCapacityByShiftInWindow(
                context, sku, machine, structureShifts, false);
        LinkedHashMap<Integer, Integer> effectiveShiftCapacityMap = calculateMachineAvailableCapacityByShiftInWindow(
                context, sku, machine, structureShifts, true);
        int demandQty = resolveStructureEndingDemandQty(sku);
        int theoreticalShiftCount = countEffectiveShiftCount(theoreticalShiftCapacityMap);
        int effectiveShiftCount = countEffectiveShiftCount(effectiveShiftCapacityMap);
        int deductedChangeoverShiftCount = Math.max(0, theoreticalShiftCount - effectiveShiftCount);
        int effectiveCapacityQty = sumShiftCapacity(effectiveShiftCapacityMap);
        boolean hitStructureEnding = demandQty > 0 && effectiveCapacityQty >= demandQty;
        int endingDaysWithinStructureWindow = resolveStructureEndingDaysWithinWindow(
                structureShifts, effectiveShiftCapacityMap, demandQty, structureEndingDays);
        StructureEndingCapacitySnapshot snapshot = new StructureEndingCapacitySnapshot(
                sku.getMaterialCode(),
                machine.getMachineCode(),
                structureEndingDays,
                demandQty,
                Math.max(0, sku.getShiftCapacity()),
                theoreticalShiftCount,
                deductedChangeoverShiftCount,
                effectiveShiftCount,
                effectiveCapacityQty,
                endingDaysWithinStructureWindow,
                hitStructureEnding);
        log.info("结构五天内收尾评估, materialCode: {}, machineCode: {}, surplusQty: {}, shiftCapacity: {}, "
                        + "theoreticalShiftCount: {}, deductedChangeoverShiftCount: {}, effectiveShiftCount: {}, "
                        + "effectiveCapacityQty: {}, hitStructureEnding: {}",
                snapshot.getMaterialCode(), snapshot.getMachineCode(), snapshot.getDemandQty(),
                snapshot.getShiftCapacity(), snapshot.getTheoreticalShiftCount(),
                snapshot.getDeductedChangeoverShiftCount(), snapshot.getEffectiveShiftCount(),
                snapshot.getEffectiveCapacityQty(), snapshot.isHitStructureEnding());
        return snapshot;
    }

    /**
     * 计算单台机台在排程窗口内的可用产能。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @return 机台窗口可排量
     */
    public int calcMachineAvailableCapacityInWindow(LhScheduleContext context,
                                                    SkuScheduleDTO sku,
                                                    MachineScheduleDTO machine) {
        return calcMachineAvailableCapacityInWindow(context, sku, machine, null);
    }

    /**
     * 按指定生产时间下限计算单台机台在剩余窗口内的可排产能。
     *
     * <p>该重载供 S4.5 统一生产门禁试算调用；时间下限可来自正规当前日首班、X/T 首次
     * 正计划中班或胎胚最早可供时间，只裁剪生产产能，换模耗时仍按现有候选机台时间轴
     * 先行扣减。传 null 时保持原有行为。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param productionNotBeforeTime 正式生产不得早于的时间
     * @return 机台窗口可排量
     */
    public int calcMachineAvailableCapacityInWindow(LhScheduleContext context,
                                                    SkuScheduleDTO sku,
                                                    MachineScheduleDTO machine,
                                                    Date productionNotBeforeTime) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)) {
            return 0;
        }
        List<LhShiftConfigVO> shifts = this.resolveScheduleShifts(context);
        if (CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        /*
         * 结构胎胚时间保持“实际生效时才使用精确首检试算”的语义；新增的正规/X/T 类型
         * 门禁只有在真实推迟候选理论开产时才启用精确裁剪，避免扩大正规 SKU 影响范围。
         */
        boolean productionGateConstrained = Objects.nonNull(productionNotBeforeTime)
                && (NewSpecEmbryoAvailableTimeResolver.isEffectiveConstrained(context, sku)
                || this.isCandidateProductionGateConstrained(
                        context, sku, machine, shifts, productionNotBeforeTime));
        if (productionGateConstrained) {
            /*
             * 生产门禁试算不仅裁剪门禁前产能，还要使用与正式落班一致的首检占用口径。
             * 首个仍有物理产能的班次即为候选首检班次；普通SKU首检计入该班总产能，
             * 试制SKU继续扣除固定2小时。
             */
            LinkedHashMap<Integer, Integer> capacityByShift =
                    this.calculateMachineAvailableCapacityByShiftInWindow(
                            context, sku, machine, shifts, true, productionNotBeforeTime);
            int runtimeShiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                    context, machine, sku.getShiftCapacity());
            Map<Integer, Integer> adjustedCapacityMap = this.resolveProductionGateCapacityMap(
                    context, sku, shifts, capacityByShift, runtimeShiftCapacity,
                    sku.resolveTargetScheduleQty(), machine.getMachineCode());
            return this.sumShiftCapacity(adjustedCapacityMap);
        }
        /*
         * 正规 SKU 的门禁通常就是当前业务日首班。如果机台完成切换的理论时间已经不早于
         * 该门禁，门禁没有改变任何生产时间，此时必须继续走原窗口产能口径，避免仅因传入了
         * 一个非空 Date 就额外执行部分班次首检收口，造成正规 SKU 候选产能被无关缩小。
         */
        return this.calculateMachineAvailableCapacityInWindow(
                context, sku, machine, shifts, null);
    }

    /**
     * 判断统一生产门禁是否真实推迟当前候选机台的理论开产时间。
     *
     * <p>本判断严格复用候选产能试算已有的轻量时间口径：窗口起点与机台预计释放时间取较晚值，
     * 物料变化时再追加一次现有换模总时长。只有门禁晚于该理论时点，才需要裁剪门禁前产能并
     * 使用部分班次首检规则。方法只进行常数次时间比较，不额外构造班次产能图。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param shifts 完整排程窗口班次
     * @param productionNotBeforeTime 统一生产门禁
     * @return true-门禁真实推迟理论开产；false-门禁未改变现有时间轴
     */
    private boolean isCandidateProductionGateConstrained(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            List<LhShiftConfigVO> shifts,
            Date productionNotBeforeTime) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)
                || Objects.isNull(productionNotBeforeTime) || CollectionUtils.isEmpty(shifts)
                || Objects.isNull(shifts.get(0))
                || Objects.isNull(shifts.get(0).getShiftStartDateTime())) {
            return false;
        }
        Date windowStartTime = shifts.get(0).getShiftStartDateTime();
        Date machineAvailableTime = machine.getEstimatedEndTime();
        Date theoreticalProductionStartTime = Objects.nonNull(machineAvailableTime)
                && machineAvailableTime.after(windowStartTime)
                ? machineAvailableTime : windowStartTime;
        if (!StringUtils.equals(machine.getPreviousMaterialCode(), sku.getMaterialCode())) {
            int mouldChangeHours = LhScheduleTimeUtil.getMouldChangeTotalHours(context);
            if (mouldChangeHours > 0) {
                theoreticalProductionStartTime = LhScheduleTimeUtil.addHours(
                        theoreticalProductionStartTime, mouldChangeHours);
            }
        }
        return Objects.nonNull(theoreticalProductionStartTime)
                && productionNotBeforeTime.after(theoreticalProductionStartTime);
    }

    /**
     * 按统一生产门禁和强制首检规则收口候选班次产能图。
     *
     * <p>首个部分班次不足完整首检时，该班及其之前班次不能保留常规生产量，必须把首检
     * 与生产整体顺延到后续可完整承载的班次；否则候选试算会比最终落班虚高。</p>
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param shifts 排程班次
     * @param physicalCapacityMap 已按统一生产门禁裁剪的物理产能图
     * @param runtimeShiftCapacity 运行态完整班产
     * @param remainingQty 候选目标量
     * @param machineCode 候选机台编码
     * @return 首检和正常生产共同收口后的候选产能图
     */
    private Map<Integer, Integer> resolveProductionGateCapacityMap(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts,
            Map<Integer, Integer> physicalCapacityMap,
            int runtimeShiftCapacity,
            int remainingQty,
            String machineCode) {
        Map<Integer, Integer> candidateCapacityMap = new LinkedHashMap<Integer, Integer>(
                CollectionUtils.isEmpty(physicalCapacityMap) ? 0 : physicalCapacityMap.size());
        if (!CollectionUtils.isEmpty(physicalCapacityMap)) {
            candidateCapacityMap.putAll(physicalCapacityMap);
        }
        if (CollectionUtils.isEmpty(shifts)) {
            return candidateCapacityMap;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())
                    || candidateCapacityMap.getOrDefault(shift.getShiftIndex(), 0) <= 0) {
                continue;
            }
            Map<Integer, Integer> adjustedCapacityMap =
                    FirstInspectionQtyUtil.applyEmbryoAvailableFirstInspectionCapacity(
                            context, sku, shifts, shift, candidateCapacityMap,
                            runtimeShiftCapacity, remainingQty,
                            ScheduleTypeEnum.NEW_SPEC.getCode(), machineCode);
            if (adjustedCapacityMap.getOrDefault(shift.getShiftIndex(), 0) > 0) {
                return adjustedCapacityMap;
            }
            /*
             * 当前班次无法完整容纳首检时，首检前不能排正常生产；将本班归零后继续用
             * 下一可用班次重新预演，保持候选容量和最终落班的一致性。
             */
            candidateCapacityMap.put(shift.getShiftIndex(), 0);
        }
        return candidateCapacityMap;
    }

    /**
     * 按指定开产时刻计算机台在剩余窗口内的实际可排产量。
     * <p>供 S4.4 单机台续作 / 换活字块场景复用，保证与结果构建阶段产能口径一致。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param switchStartTime 切换开始时间
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @return 机台在剩余窗口内的实际可排产量
     */
    public int calcMachineAvailableCapacityByStartTime(LhScheduleContext context,
                                                       SkuScheduleDTO sku,
                                                       MachineScheduleDTO machine,
                                                       Date switchStartTime,
                                                       Date productionStartTime,
                                                       List<LhShiftConfigVO> shifts) {
        return resolveActualWindowCapacity(context, sku, machine, switchStartTime, productionStartTime, shifts);
    }

    /**
     * 按指定开产时刻计算机台在剩余窗口内的实际可排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param switchStartTime 切换开始时间
     * @param productionStartTime 实际开产时间
     * @param shifts 排程窗口班次
     * @param scheduleType 排程类型
     * @return 机台在剩余窗口内的实际可排产量
     */
    public int calcMachineAvailableCapacityByStartTime(LhScheduleContext context,
                                                       SkuScheduleDTO sku,
                                                       MachineScheduleDTO machine,
                                                       Date switchStartTime,
                                                       Date productionStartTime,
                                                       List<LhShiftConfigVO> shifts,
                                                       String scheduleType) {
        return resolveActualWindowCapacity(context, sku, machine, switchStartTime,
                productionStartTime, shifts, scheduleType);
    }

    /**
     * 无副作用预测续作 SKU 按当前目标量自然收尾的准确时间。
     * <p>预测复用正式排产使用的逐班次产能、班次管控、设备停机、清洗、精度保养、模台数和奇数班产口径；
     * 只读取上下文和运行态，不修改月计划、日计划、胎胚库存、机台分配及排程结果。
     * 当目标量无法在当前排程窗口内完成，或关键产能数据缺失时返回 null，由长期在机规则按
     * “无法证明可在保养前自然收尾”处理。</p>
     *
     * @param context 排程上下文
     * @param sku 当前续作 SKU
     * @param machine 当前运行态机台
     * @param productionStartTime 当前续作最早开产时间
     * @param shifts 排程窗口班次
     * @return 预测自然收尾时间；窗口内无法完成时返回 null
     */
    public Date predictContinuousNaturalEndingTime(LhScheduleContext context,
                                                   SkuScheduleDTO sku,
                                                   MachineScheduleDTO machine,
                                                   Date productionStartTime,
                                                   List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(machine)
                || Objects.isNull(productionStartTime) || CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        int remainingQty = Math.max(0, sku.resolveTargetScheduleQty());
        if (remainingQty <= 0) {
            return productionStartTime;
        }
        int shiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                context, machine, sku.getShiftCapacity());
        int lhTimeSeconds = sku.getLhTimeSeconds();
        if (shiftCapacity <= 0 && lhTimeSeconds <= 0) {
            return null;
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
        Date firstProductionStartTime = ShiftProductionControlUtil.resolveFirstSchedulableStartIgnoringCleaning(
                context, machine.getMachineCode(), productionStartTime, shifts,
                shiftCapacity, lhTimeSeconds, mouldQty);
        if (Objects.isNull(firstProductionStartTime)) {
            return null;
        }
        List<MachineCleaningWindowDTO> cleaningWindowList = resolveEffectiveCleaningWindowList(
                context, machine, sku, null, firstProductionStartTime);
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        String plusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        Date cursorStartTime = firstProductionStartTime;
        boolean started = false;
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            if (!started) {
                if (cursorStartTime.before(shift.getShiftEndDateTime())) {
                    started = true;
                } else {
                    continue;
                }
            }
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                    context, shift, cursorStartTime);
            if (Objects.isNull(control) || !control.isCanSchedule()) {
                continue;
            }
            Date effectiveStartTime = control.getEffectiveStartTime();
            Date effectiveEndTime = control.getEffectiveEndTime();
            List<MachineMaintenanceWindowDTO> maintenanceWindows = ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                    context, context.getDevicePlanShutList(), machine.getMachineCode(), machine.getMaintenanceWindowList());
            int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                    context.getDevicePlanShutList(), cleaningWindowList,
                    maintenanceWindows,
                    machine.getMachineCode(), effectiveStartTime, effectiveEndTime,
                    shiftCapacity, lhTimeSeconds, mouldQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                    dryIceLossQty, dryIceDurationHours, shift, plusShiftType,
                    ScheduleTypeEnum.CONTINUOUS.getCode(), plannedRepairFixedQty);
            shiftMaxQty = ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
            if (shiftMaxQty <= 0) {
                continue;
            }
            if (remainingQty <= shiftMaxQty) {
                int actualCapacity = ShiftCapacityResolverUtil.resolveActualShiftPlanQty(shiftCapacity, shift,
                        plusShiftType, ScheduleTypeEnum.CONTINUOUS.getCode());
                long duration = ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift);
                MachineMaintenanceWindowDTO repair = ShiftCapacityResolverUtil.findContinuationRecoveryWindow(
                        maintenanceWindows, cleaningWindowList, machine.getMachineCode(), shift, ScheduleTypeEnum.CONTINUOUS.getCode());
                Date predictedEndingTime = repair == null ? ShiftCapacityResolverUtil.resolveShiftPlanEndTime(
                        context.getDevicePlanShutList(), cleaningWindowList, maintenanceWindows, machine.getMachineCode(),
                        effectiveStartTime, effectiveEndTime, remainingQty, shiftMaxQty, actualCapacity, lhTimeSeconds,
                        mouldQty, duration) : ShiftCapacityResolverUtil.resolveRepairProduction(
                        context.getDevicePlanShutList(), cleaningWindowList, maintenanceWindows, repair,
                        machine.getMachineCode(), effectiveStartTime, effectiveEndTime, actualCapacity,
                        lhTimeSeconds, mouldQty, duration, plannedRepairFixedQty, remainingQty).getEnd();
                log.info("长期在机自然收尾时间预测完成, materialCode: {}, machineCode: {}, targetQty: {}, "
                                + "predictedEndingTime: {}",
                        sku.getMaterialCode(), machine.getMachineCode(), sku.resolveTargetScheduleQty(),
                        LhScheduleTimeUtil.formatDateTime(predictedEndingTime));
                return predictedEndingTime;
            }
            remainingQty -= shiftMaxQty;
            cursorStartTime = effectiveEndTime;
        }
        log.info("长期在机自然收尾时间预测未在窗口内完成, materialCode: {}, machineCode: {}, targetQty: {}, "
                        + "remainingQty: {}",
                sku.getMaterialCode(), machine.getMachineCode(), sku.resolveTargetScheduleQty(), remainingQty);
        return null;
    }

    /**
     * 计算单台机台在排程窗口内的可用产能。
     * <p>从机台预计可用时间起，逐班次累加该机台可排量。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @param machine 机台
     * @param shifts 排程窗口班次
     * @return 该机台在窗口内的可排产量
     */
    private int calculateMachineAvailableCapacityInWindow(LhScheduleContext context,
                                                          SkuScheduleDTO sku,
                                                          MachineScheduleDTO machine,
                                                          List<LhShiftConfigVO> shifts) {
        return calculateMachineAvailableCapacityInWindow(context, sku, machine, shifts, null);
    }

    /**
     * 按生产时间下限计算单台机台窗口产能。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param shifts 排程班次
     * @param productionNotBeforeTime 正式生产不得早于的时间
     * @return 窗口内可排产量
     */
    private int calculateMachineAvailableCapacityInWindow(LhScheduleContext context,
                                                          SkuScheduleDTO sku,
                                                          MachineScheduleDTO machine,
                                                          List<LhShiftConfigVO> shifts,
                                                          Date productionNotBeforeTime) {
        return sumMachineCapacityByDate(calculateMachineAvailableCapacityByDateInWindow(
                context, sku, machine, shifts, productionNotBeforeTime));
    }

    /**
     * 计算单台机台在窗口内按业务日拆分的可排产量。
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @param machine 机台
     * @param shifts 排程窗口班次
     * @return key=业务日，value=当日可排量
     */
    private LinkedHashMap<LocalDate, Integer> calculateMachineAvailableCapacityByDateInWindow(LhScheduleContext context,
                                                                                               SkuScheduleDTO sku,
                                                                                               MachineScheduleDTO machine,
                                                                                               List<LhShiftConfigVO> shifts) {
        return calculateMachineAvailableCapacityByDateInWindow(context, sku, machine, shifts, null);
    }

    /**
     * 按生产时间下限拆分单台机台各业务日产能。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param shifts 排程班次
     * @param productionNotBeforeTime 正式生产不得早于的时间
     * @return 按业务日汇总的可排量
     */
    private LinkedHashMap<LocalDate, Integer> calculateMachineAvailableCapacityByDateInWindow(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            List<LhShiftConfigVO> shifts,
            Date productionNotBeforeTime) {
        LinkedHashMap<LocalDate, Integer> capacityByDate = initCapacityByDate(shifts);
        LinkedHashMap<Integer, Integer> capacityByShift = calculateMachineAvailableCapacityByShiftInWindow(
                context, sku, machine, shifts, true, productionNotBeforeTime);
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftIndex() == null) {
                continue;
            }
            Integer shiftMaxQty = capacityByShift.get(shift.getShiftIndex());
            if (shiftMaxQty == null || shiftMaxQty <= 0) {
                continue;
            }
            LocalDate workDate = toLocalDate(shift.getWorkDate());
            if (workDate != null) {
                capacityByDate.merge(workDate, shiftMaxQty, Integer::sum);
            }
        }
        return capacityByDate;
    }

    /**
     * 计算单台机台在窗口内按班次拆分的可排产量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param shifts 班次窗口
     * @param deductChangeover 是否扣减首次换模/换活字块时间
     * @return key=班次索引，value=班次可排量
     */
    private LinkedHashMap<Integer, Integer> calculateMachineAvailableCapacityByShiftInWindow(LhScheduleContext context,
                                                                                              SkuScheduleDTO sku,
                                                                                              MachineScheduleDTO machine,
                                                                                              List<LhShiftConfigVO> shifts,
                                                                                              boolean deductChangeover) {
        return calculateMachineAvailableCapacityByShiftInWindow(
                context, sku, machine, shifts, deductChangeover, null);
    }

    /**
     * 按指定生产时间下限计算各班次可排产能。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param machine 候选机台
     * @param shifts 排程班次
     * @param deductChangeover 是否扣减首次切换耗时
     * @param productionNotBeforeTime 正式生产不得早于的时间
     * @return 按班次索引拆分的产能
     */
    private LinkedHashMap<Integer, Integer> calculateMachineAvailableCapacityByShiftInWindow(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            MachineScheduleDTO machine,
            List<LhShiftConfigVO> shifts,
            boolean deductChangeover,
            Date productionNotBeforeTime) {
        LinkedHashMap<Integer, Integer> capacityByShift = new LinkedHashMap<>(Math.max(16, shifts.size()));
        if (Objects.isNull(machine) || Objects.isNull(sku) || CollectionUtils.isEmpty(shifts)) {
            return capacityByShift;
        }
        int shiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                context, machine, sku.getShiftCapacity());
        int lhTimeSeconds = sku.getLhTimeSeconds();
        if (shiftCapacity <= 0 && lhTimeSeconds <= 0) {
            return capacityByShift;
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
        Date machineAvailableTime = machine.getEstimatedEndTime();
        Date windowStartTime = shifts.get(0).getShiftStartDateTime();
        Date cursorStartTime = machineAvailableTime != null && machineAvailableTime.after(windowStartTime)
                ? machineAvailableTime : windowStartTime;
        boolean sameMaterial = StringUtils.equals(machine.getPreviousMaterialCode(), sku.getMaterialCode());
        if (deductChangeover && !sameMaterial) {
            int mouldChangeHours = LhScheduleTimeUtil.getMouldChangeTotalHours(context);
            if (mouldChangeHours > 0) {
                cursorStartTime = LhScheduleTimeUtil.addHours(cursorStartTime, mouldChangeHours);
            }
        }
        if (Objects.nonNull(productionNotBeforeTime)
                && productionNotBeforeTime.after(cursorStartTime)) {
            // 胎胚时间只抬高正式生产起点，前面的换模耗时仍按现有时间轴独立计算。
            cursorStartTime = productionNotBeforeTime;
        }
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        List<MachineCleaningWindowDTO> cleaningWindows = deductChangeover ? machine.getCleaningWindowList()
                : machine.getCleaningWindowList().stream()
                .map(window -> LhCleaningRepairOverlapPolicy.projectContinuationWindow(context, window))
                .collect(Collectors.toList());
        // 本机八班共用同一设备视图，逐班只计算真实生产时段与约束的交集。
        List<MdmDevicePlanShut> allStops = context.getDevicePlanShutList();
        List<MdmDevicePlanShut> machineStops = LhInventoryPlanMatcher.matchCapacityStopPlans(
                allStops, machine.getMachineCode());
        List<MachineMaintenanceWindowDTO> windows = ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                context, allStops, machine.getMachineCode(), machine.getMaintenanceWindowList());
        boolean started = false;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftIndex() == null) {
                continue;
            }
            if (!started) {
                if (cursorStartTime.before(shift.getShiftEndDateTime())) {
                    started = true;
                } else {
                    continue;
                }
            }
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                    context, shift, cursorStartTime);
            if (Objects.isNull(control) || !control.isCanSchedule()) {
                continue;
            }
            Date effectiveStartTime = control.getEffectiveStartTime();
            Date effectiveEndTime = control.getEffectiveEndTime();
            long shiftDurationSeconds = ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift);
            if (Objects.nonNull(productionNotBeforeTime)) {
                /*
                 * 胎胚约束只允许从实际生产起点之后折算首班产能。班次管控窗口可能仍从
                 * 班次开始时刻生效，若直接使用其开始时间会把胎胚可供前的完整班产错误计入
                 * 候选产能，导致候选排序和最终实际落班口径不一致。
                 */
                effectiveStartTime = NewSpecEmbryoAvailableTimeResolver.resolveEffectiveProductionWindowStart(
                        effectiveStartTime, effectiveEndTime, cursorStartTime);
                if (Objects.isNull(effectiveStartTime)) {
                    continue;
                }
                shiftDurationSeconds = NewSpecEmbryoAvailableTimeResolver.resolveProductionWindowSeconds(
                        effectiveStartTime, effectiveEndTime);
            }

            MachineMaintenanceWindowDTO repair = sameMaterial && StringUtils.isNotEmpty(sku.getMaterialCode())
                    ? ShiftCapacityResolverUtil.findContinuationRecoveryWindow(windows, cleaningWindows, machine.getMachineCode(),
                            shift, ScheduleTypeEnum.CONTINUOUS.getCode()) : null;
            int shiftMaxQty;
            if (repair != null) {
                shiftMaxQty = ShiftCapacityResolverUtil.resolveRepairProduction(machineStops,
                        cleaningWindows, windows, repair, machine.getMachineCode(), effectiveStartTime, effectiveEndTime,
                        shiftCapacity, lhTimeSeconds, mouldQty, ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                        plannedRepairFixedQty, Integer.MAX_VALUE).getQuantity();
            } else {
                shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(machineStops,
                        cleaningWindows, windows, machine.getMachineCode(), effectiveStartTime, effectiveEndTime,
                        shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds, dryIceLossQty,
                        dryIceDurationHours, plannedRepairFixedQty);
            }
            shiftMaxQty = ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
            if (shiftMaxQty <= 0) {
                continue;
            }
            capacityByShift.put(shift.getShiftIndex(), shiftMaxQty);
            cursorStartTime = effectiveEndTime;
        }
        return capacityByShift;
    }

    /**
     * 收尾场景下调整目标排产量。
     * <p>仅在收尾判定完成后调用，非收尾SKU不应调用此方法。</p>
     * <p>单胎胚/非共用胎胚：endingTargetQty = max(embryoStock, surplusQty)。</p>
     * <p>共用胎胚：endingTargetQty = surplusQty，不按胎胚库存抬高排产目标，
     * 避免共用胎胚库存被单一SKU过量消耗。</p>
     * <p>收尾SKU的目标量不再受窗口 dayN 总量限制，也不被窗口产能压低；
     * 产能不足时由排产结果和未排结果体现剩余缺口。</p>
     *
     * @param context 排程上下文
     * @param sku SKU排程DTO
     * @return 调整后的目标排产量
     */
    public int upsizeEndingTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        return this.upsizeEndingTargetQty(context, sku, null);
    }

    /**
     * 按已选真实机台归整收尾目标，单控和胎胚收尾保持精确数量。
     * 普通双模奇数归整同时同步已激活的提前生产目标，跨日消费不得重新退回未归整余量。
     *
     * @param context 当前排程上下文
     * @param sku 当前收尾需求
     * @param machine 已选机台，尚未选机时沿用已提交结果或原SKU模数
     * @return 同步生产及日计划账本后的总目标
     */
    public int upsizeEndingTargetQty(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        if (applyEmbryoStockEndingTargetQtyIfNecessary(context, sku, "收尾目标量")) {
            return sku.resolveTargetScheduleQty();
        }
        if (this.isExcludedFromRealMachineEmbryoAllocation(context, sku)) {
            // 原硫化需求用于未排及虚拟兜底，不借普通收尾的MAX口径重新取得实机库存目标。
            return sku.resolveTargetScheduleQty();
        }
        /*
         * future-only 提前生产中心目标不能被普通收尾的 MAX(余量,胎胚库存) 或共用胎胚
         * 零余量口径覆盖。这里只恢复并保留中心总目标，同时保留已经扣减的实际消费账本；
         * 禁止调用 syncProductionRemainingQtyToTarget，否则跨业务日会把已排数量重新加回。
         */
        Integer earlyProductionTargetQty =
                EarlyProductionQuantityCalculator.resolveActiveFutureOnlyEndingTargetQty(context, sku);
        if (Objects.nonNull(earlyProductionTargetQty)) {
            int runtimeRemainingQty = resolveProductionRemainingQty(context, sku);
            sku.setStrictTargetQty(true);
            sku.setTargetScheduleQty(earlyProductionTargetQty);
            sku.setRemainingScheduleQty(runtimeRemainingQty);
            /*
             * future-only 场景同样必须让严格收尾目标与提前生产有效账本一致；这里只补齐
             * dayN 运行账本，不重置已经扣减的 SKU 实际消费账本。
             */
            syncEndingDailyQuotaToTargetQty(
                    context, sku, runtimeRemainingQty,
                    Math.max(0, sku.getWindowRemainingPlanQty()));
            log.info("提前生产中心目标保留完成, materialCode: {}, productStatus: {}, "
                            + "effectiveTargetQty: {}, runtimeRemainingQty: {}, genericSurplusQty: {}, "
                            + "embryoStock: {}, rule: 普通收尾不得覆盖中心目标",
                    sku.getMaterialCode(), sku.getProductStatus(), earlyProductionTargetQty,
                    runtimeRemainingQty, Math.max(0, sku.getSurplusQty()),
                    Math.max(0, sku.getEmbryoStock()));
            return earlyProductionTargetQty;
        }
        // 收尾场景下严格限制目标量，禁止补满班次超排
        sku.setStrictTargetQty(true);

        ensureActiveEmbryoSkuMap(context, sku);
        int currentTargetQty = Math.max(0, sku.resolveTargetScheduleQty());
        int embryoStock = Math.max(0, sku.getEmbryoStock());
        int surplusQty = Math.max(0, sku.getSurplusQty());
        int windowPlanQty = Math.max(0, sku.getWindowPlanQty());

        // 共用胎胚（多SKU共用同胎胚 或 同物料多机台）只按硫化余量排；单胎胚按 MAX(余量, 胎胚库存)
        int originalSkuCount = countOriginalSkusSharingEmbryo(context, sku);
        int activeSkuCount = countActiveSkusSharingEmbryo(context, sku);
        boolean sharedEmbryo = activeSkuCount > 1;
        int endingBaseQty;
        String qtySource;
        String unscheduledReason = "";
        if (sku.isMountedSurplusContinuationOnly()) {
            // 原机余量续作的准入依据是硫化需求，普通胎胚库存不能扩大这份需求。
            endingBaseQty = surplusQty;
            qtySource = "原机续作-仅按硫化余量";
        } else if (sharedEmbryo) {
            endingBaseQty = surplusQty;
            qtySource = "共用胎胚-仅按硫化余量";
            if (surplusQty <= 0) {
                unscheduledReason = "共用胎胚且硫化余量为0";
            }
        } else {
            endingBaseQty = Math.max(embryoStock, surplusQty);
            qtySource = embryoStock > surplusQty ? "单胎胚-取胎胚库存" : "单胎胚-取硫化余量";
        }
        int endingMouldQty = this.resolveEndingMouldQty(context, sku, machine);
        if (Objects.nonNull(machine)) {
            // 当前提案机台已确定，后续同次严格余量判断必须立即使用相同数量单位。
            sku.setMouldQty(endingMouldQty);
        }
        sku.setCuringSurplusEnding(endingBaseQty == surplusQty && surplusQty > 0);
        int endingTargetQty = ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(endingBaseQty, endingMouldQty);
        String direction = endingTargetQty > currentTargetQty ? "上调"
                : endingTargetQty < currentTargetQty ? "下调" : "保持";
        int windowRemainingPlanQty = Math.max(0, sku.getWindowRemainingPlanQty());
        log.info("收尾SKU目标量{}, materialCode: {}, 胎胚编码: {}, 原始生产单元数: {}, "
                        + "有效生产单元数: {}, 是否共用胎胚: {}, 目标量取值来源: {}, "
                        + "原目标量: {}, 基础目标量: {}, 模台数: {}, 调整后: {}, 窗口日计划总量: {}, 窗口日计划剩余: {}, "
                        + "胎胚库存: {}, 月计划余量: {}, 未排原因: {}",
                direction, sku.getMaterialCode(), sku.getEmbryoCode(), originalSkuCount,
                activeSkuCount, sharedEmbryo, qtySource,
                currentTargetQty, endingBaseQty, endingMouldQty, endingTargetQty,
                windowPlanQty, windowRemainingPlanQty, embryoStock, surplusQty, unscheduledReason);
        this.applyProductionTargetState(context, sku, endingTargetQty, "收尾目标量同步");
        this.syncRoundedEndingEarlyProductionTarget(context, sku, endingBaseQty, endingTargetQty, endingMouldQty);
        // 奇数余量归整后，跨日只补足真实剩余额度；其余收尾保持原同步口径。
        boolean roundedSurplus = endingBaseQty == surplusQty && endingTargetQty > surplusQty;
        this.syncEndingDailyQuotaToTargetQty(context, sku,
                roundedSurplus ? this.resolveProductionRemainingQty(context, sku) : endingTargetQty,
                windowRemainingPlanQty);
        if (endingTargetQty <= 0) {
            removeActiveEmbryoSku(context, sku, unscheduledReason);
        }
        return endingTargetQty;
    }

    /**
     * 将已正式建立的普通双模奇数收尾目标同步到提前生产运行视图。
     * 仅同步与原硫化余量同源的正规目标，防止跨日扣账把132重新收敛为131；
     * 库存及future-only由前置专用分支处理，其他精确目标不在此扩大。
     *
     * @param context 本轮目标账本及提前生产视图
     * @param sku 已完成普通收尾归整的来源
     * @param baseQty 归整前的需求基数
     * @param targetQty 已写入消费账本的合法总目标
     * @param mouldQty 当前真实生产单元的归整模数
     */
    private void syncRoundedEndingEarlyProductionTarget(LhScheduleContext context, SkuScheduleDTO sku,
            int baseQty, int targetQty, int mouldQty) {
        if (Objects.isNull(context) || mouldQty != DOUBLE_MOULD_QTY || baseQty != sku.getSurplusQty()
                || targetQty <= baseQty || !StringUtils.equals(TrialStatusEnum.FORMAL.getCode(), sku.getProductStatus())
                || sku.isStrictNewSpecShortageOnly() || context.resolveSubstitutionExactScheduleQty(sku) > 0
                || !Objects.equals(context.getSkuProductionTargetQtyMap().get(this.buildSkuKey(sku)), targetQty)) {
            return;
        }
        EarlyProductionRuntimePlan runtimePlan = context.getEarlyProductionRuntimePlan(sku);
        if (Objects.isNull(runtimePlan) || !runtimePlan.isActive() || runtimePlan.isFutureOnlyCandidate()
                || Objects.isNull(runtimePlan.getDecision()) || !runtimePlan.getDecision().isAllowed()
                || runtimePlan.getEffectiveTargetQty() != baseQty) {
            return;
        }
        // 这里只同步总目标；实际消费量及临时dayN由同一归整入口统一维护，不能再补一份数量。
        runtimePlan.setEffectiveTargetQty(targetQty);
        log.info("提前生产普通双模收尾目标同步, factoryCode: {}, batchNo: {}, materialCode: {}, "
                        + "productStatus: {}, originalTargetQty: {}, roundedTargetQty: {}, remainingQty: {}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                baseQty, targetQty, this.resolveProductionRemainingQty(context, sku));
    }

    /**
     * 预演普通双模奇数收尾可消费量，不写DTO或账本；正式提交才建立归整目标。
     * @param context 排程上下文
     * @param sku 候选SKU
     * @param machine 已明确的候选机台
     * @param remainingQty 原规则允许的剩余量
     * @return 加入尚未登记的奇数归整差额后的预演余量
     */
    public int previewMachineEndingRemainingQty(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine, int remainingQty) {
        if (remainingQty <= 0 || sku.isStrictNewSpecShortageOnly()
                || this.isEmbryoStockEnding(context, sku)
                || context.resolveSubstitutionExactScheduleQty(sku) > 0
                || this.resolveEndingMouldQty(context, sku, machine) != DOUBLE_MOULD_QTY) {
            return remainingQty;
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        int roundedQty = ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(surplusQty, DOUBLE_MOULD_QTY);
        Integer ledgerTarget = context.getSkuProductionTargetQtyMap().get(this.buildSkuKey(sku));
        int currentTarget = Objects.nonNull(ledgerTarget) ? ledgerTarget : surplusQty;
        return remainingQty + Math.max(0, roundedQty - Math.max(surplusQty, currentTarget));
    }

    /**
     * 使用真实机台的数量单位；跨日副本复用本SKU已提交的普通双模结果，避免回到选机前模数1。
     * @param context 本批资源和结果
     * @param sku 当前物料及产品状态
     * @param machine 本次已选机台
     * @return 普通双模为2，单模及单控保持对应精确单位
     */
    private int resolveEndingMouldQty(LhScheduleContext context, SkuScheduleDTO sku,
            MachineScheduleDTO machine) {
        if (Objects.nonNull(machine)) {
            return LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, machine.getMachineCode())
                    ? 1 : ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
        }
        if (Objects.nonNull(context)) {
            boolean ordinaryDoubleMould = context.getScheduleResultList().stream().filter(Objects::nonNull)
                    .filter(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                            && StringUtils.equals(sku.getProductStatus(), result.getProductStatus()))
                    .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .anyMatch(result -> this.resolveAllocationMultiple(context, result,
                            ShiftCapacityResolverUtil.resolveMachineMouldQty(result.getMouldQty())) == DOUBLE_MOULD_QTY);
            if (ordinaryDoubleMould) {
                return DOUBLE_MOULD_QTY;
            }
        }
        return ShiftCapacityResolverUtil.resolveMachineMouldQty(sku.getMouldQty());
    }

    /**
     * 将收尾目标量同步到运行态日计划账本。
     * <p>收尾 SKU 的业务目标不受窗口 dayN 限制；若只上调 targetScheduleQty，
     * 后续新增排产或换活字块按账本消费时仍会被原 dayN 剩余额度回裁。</p>
     *
     * @param context 排程上下文
     * @param sku 当前收尾 SKU
     * @param endingTargetQty 收尾目标量
     * @param originalWindowRemainingQty 原窗口剩余额度
     */
    private void syncEndingDailyQuotaToTargetQty(LhScheduleContext context,
                                                 SkuScheduleDTO sku,
                                                 int endingTargetQty,
                                                 int originalWindowRemainingQty) {
        if (Objects.isNull(sku) || endingTargetQty <= 0) {
            return;
        }
        sku.setWindowPlanQty(Math.max(Math.max(0, sku.getWindowPlanQty()), endingTargetQty));
        sku.setWindowRemainingPlanQty(Math.max(Math.max(0, sku.getWindowRemainingPlanQty()), endingTargetQty));
        /*
         * 提前生产激活后，选机、模拟和实际扣账统一读取临时前移账本。收尾清量也必须同步
         * 同一份有效账本；若仍只修改 SKU 原始账本，严格收尾会被未来 dayN 小额额度回裁，
         * 出现“硫化余量尚未排完但当前机台提前下机”的账本分裂。
         */
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap = Objects.isNull(context)
                ? sku.getDailyPlanQuotaMap() : context.resolveEffectiveDailyPlanQuotaMap(sku);
        if (CollectionUtils.isEmpty(quotaMap)) {
            return;
        }
        int currentRemainingQty = SkuDailyPlanQuotaUtil.sumRemainingQty(quotaMap);
        int appendQty = endingTargetQty - currentRemainingQty;
        if (appendQty <= 0) {
            return;
        }
        Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> firstEntry = null;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : quotaMap.entrySet()) {
            if (Objects.nonNull(entry) && Objects.nonNull(entry.getValue())) {
                firstEntry = entry;
                break;
            }
        }
        if (Objects.isNull(firstEntry)) {
            return;
        }
        SkuDailyPlanQuotaDTO quota = firstEntry.getValue();
        quota.setProductionDate(firstEntry.getKey());
        // 收尾清量允许突破原 dayN，把差额补入首日运行态账本，后续统一由账本消费链路扣减。
        // 注意：只补入 remainingQty（运行态账本剩余额度），不修改 dayPlanQty（月计划日产量节奏）。
        // dayPlanQty 仅用于 dayN 增机台逐日后看判断，被收尾目标量放大后会误判当前日不满足，
        // 导致不该增机台的收尾 SKU 错误触发增机台。
        quota.setRemainingQty(Math.max(0, quota.getRemainingQty()) + appendQty);
        quota.setCompleted(false);
        SkuDailyPlanQuotaUtil.refreshRollingFields(quotaMap);
        String quotaSource = quotaMap == sku.getDailyPlanQuotaMap()
                ? "SKU原始运行账本" : "提前生产有效运行账本";
        log.info("收尾SKU日计划账本同步, materialCode: {}, targetQty: {}, 原窗口剩余: {}, "
                        + "原账本剩余: {}, 补齐量: {}, 同步日期: {}, 账本来源: {}",
                sku.getMaterialCode(), endingTargetQty, originalWindowRemainingQty,
                currentRemainingQty, appendQty, firstEntry.getKey(), quotaSource);
    }

    /**
     * 动态判断当前SKU的胎胚在排程窗口内是否仍被多个未完成SKU共用。
     * <p>已收尾完成的SKU不参与共用胎胚判断，只统计当前仍在排程列表中的活跃SKU。</p>
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @return true-共用胎胚（活跃SKU数 > 1）；false-单胎胚
     */
    public boolean isSharedEmbryoInWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        return countActiveSkusSharingEmbryo(context, sku) > 1;
    }

    /**
     * 判断当前收尾SKU是否命中共用胎胚零余量未排规则。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @return true-共用胎胚收尾且硫化余量小于等于0；false-不命中
     */
    public boolean isSharedEmbryoZeroSurplusEnding(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || sku.getSurplusQty() > 0) {
            return false;
        }
        /*
         * 激活态 future-only SKU 的通用 surplusQty 按要求保持为0，但其中心运行视图已经
         * 持有可消费目标量。该场景不能命中“共用胎胚且硫化余量为0”未排规则，否则会在
         * 正常资源校验之前错误终止提前生产；普通 SKU 仍继续执行下方原有判断。
         */
        if (EarlyProductionQuantityCalculator.isActiveFutureOnlyRuntimeView(context, sku)) {
            log.info("提前生产中心运行视图忽略共用胎胚零余量未排判断, materialCode: {}, "
                            + "productStatus: {}, genericSurplusQty: {}, runtimeTargetQty: {}",
                    sku.getMaterialCode(), sku.getProductStatus(), Math.max(0, sku.getSurplusQty()),
                    EarlyProductionQuantityCalculator.resolveActiveFutureOnlyEndingTargetQty(context, sku));
            return false;
        }
        ensureActiveEmbryoSkuMap(context, sku);
        return isSharedEmbryoInWindow(context, sku);
    }

    /**
     * 刷新胎胚有效待排SKU集合。
     * <p>动态共用胎胚必须以本次排程仍有效参与排产的SKU为准，不再只依赖静态SKU-胎胚关系。</p>
     *
     * @param context 排程上下文
     */
    public void refreshActiveEmbryoSkuMap(LhScheduleContext context) {
        refreshActiveEmbryoSkuMap(context, null);
    }

    /**
     * 在准入和历史来源就绪后统一确认有效实机成员，再冻结同胎胚SKU份额。
     * 每个物料状态只作一次候选预检；同SKU多台原机任一可排即可进入，不预占资源。
     *
     * @param context 本轮已完成S4.3准入、独立调整和历史关系准备的上下文
     */
    public void initializeRealMachineEmbryoAllocations(LhScheduleContext context) {
        if (Objects.nonNull(context.getEmbryoStockRealMachineSkuKeys())) {
            return;
        }
        // 指定试验合法总目标独立于随后冻结的实机库存份额，虚拟补量仍须保留原数量上限。
        List<SkuScheduleDTO> trialSources = this.collectRealMachineCandidates(context);
        trialSources.addAll(context.getTrialVirtualMachineCandidateList());
        trialSources.addAll(context.getPreviousAlternateTrialSkuMap().values());
        trialSources.stream().filter(Objects::nonNull).filter(context::hasPreviousAlternateTrialPlan)
                .forEach(sku -> {
                    String skuKey = this.buildSkuKey(sku);
                    Integer target = context.getSkuProductionTargetQtyMap().get(skuKey);
                    if (Objects.nonNull(target)) {
                        context.getVirtualMachineCuringTargetQtyMap().putIfAbsent(skuKey, Math.max(0, target));
                    }
                });
        Map<String, List<SkuScheduleDTO>> candidatesBySku = this.collectRealMachineCandidates(context).stream()
                .filter(Objects::nonNull)
                .filter(sku -> this.hasEmbryoStockAllocationBasis(context, sku))
                .collect(Collectors.groupingBy(this::buildSkuKey, LinkedHashMap::new, Collectors.toList()));
        Set<String> admittedSkuKeys = new LinkedHashSet<>();
        context.enterPriorityTraceMuteScope();
        try {
            candidatesBySku.forEach((skuKey, aliases) -> {
                if (aliases.stream().anyMatch(sku -> this.hasRealMachineEmbryoCapacity(context, sku))) {
                    admittedSkuKeys.add(skuKey);
                }
                SkuScheduleDTO sourceSku = aliases.get(0);
                String detail = String.format("工厂=%s, 排程日期=%s, 批次=%s, 胎胚=%s, SKU=%s, 有效实机成员=%s, 原因=%s",
                        context.getFactoryCode(), context.getScheduleTargetDate(), context.getBatchNo(),
                        sourceSku.getEmbryoCode(), skuKey,
                        admittedSkuKeys.contains(skuKey), admittedSkuKeys.contains(skuKey)
                                ? "通过准入且存在真实机台窗口产能" : "无有效实机窗口或尚无本轮有效需求");
                PriorityTraceLogHelper.appendProcessLog(context, "胎胚库存实机成员确认", detail);
                log.info("胎胚库存实机成员确认, {}", detail);
            });
        } finally {
            context.exitPriorityTraceMuteScope();
        }
        context.setEmbryoStockRealMachineSkuKeys(admittedSkuKeys);
        context.setEmbryoStockAllocationDeferred(false);
        this.refreshActiveEmbryoSkuMap(context);
        this.refreshAllSharedEmbryoStockAllocations(context, "实机准入完成后统一分摊");
    }

    /**
     * 复用现有实机硬约束与窗口产能，排除虚拟、无需求及无窗口的来源。
     * 续作原机已由前置在机模具校验确认；新增及独立来源仍执行正式选机的候选硬过滤。
     *
     * @param context 当前实机与班次上下文
     * @param sku 已通过业务准入的来源或原机副本
     * @return 至少存在一台可承接当前来源的有效实机时返回true
     */
    private boolean hasRealMachineEmbryoCapacity(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!context.getSkuDecrementKeySet().isEmpty() && skuDecrementChecker.isDecrementHit(context, sku)) {
            return false;
        }
        if (context.isFutureOnlyEarlyProductionCandidate(sku)
                || (sku.resolveTargetScheduleQty() <= 0
                && !context.getDynamicSingleEmbryoEndingMaterialSet().contains(sku.getMaterialCode()))) {
            return false;
        }
        if (StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), sku.getScheduleType())) {
            return this.hasContinuationWindowCapacity(context, sku, sku.getContinuousMachineCode());
        }
        boolean specifiedOnly = PendingSkuUnscheduledRule.blocksOrdinaryTrialProduction(context, sku)
                || StringUtils.equals(SkuScheduleSourceTypeEnum.PREVIOUS_ALTERNATE_TRIAL.getCode(), sku.getSourceType());
        if (specifiedOnly && this.hasSameMaterialTrialCarrier(context, sku)) {
            return true;
        }
        if (specifiedOnly && !context.hasPreviousAlternateTrialPlan(sku)) {
            return false;
        }
        IMachineMatchStrategy matchStrategy = this.getMachineMatchStrategy();
        List<MachineScheduleDTO> machines = matchStrategy.matchMachines(context, sku);
        return !CollectionUtils.isEmpty(machines) && machines.stream()
                .filter(Objects::nonNull)
                .filter(machine -> MachineStatusUtil.isEnabled(machine.getStatus()))
                .filter(machine -> !LhSingleControlMachineUtil.isVirtualMachineCode(machine.getMachineCode()))
                .filter(machine -> !specifiedOnly || context.getEligiblePreviousAlternatePlans().stream()
                        .anyMatch(plan -> context.isEligiblePreviousAlternateCombination(
                                sku, plan, machine.getMachineCode())))
                .anyMatch(machine -> this.calcMachineAvailableCapacityInWindow(context, sku, machine) > 0);
    }

    /**
     * 在冻结胎胚份额前核对多状态切换的原机承载能力，状态链仍按最终正规续作结果提交。
     *
     * @param context 已完成续作和新增分类的批次
     * @param sku 可能参加同物料状态切换的试制量试来源
     * @return 正规续作原机具备该状态的窗口产能时返回 true
     */
    private boolean hasSameMaterialTrialCarrier(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!TrialStatusEnum.isTrialStatus(sku.getProductStatus())
                || context.getNewSpecSkuList().stream().noneMatch(candidate -> candidate == sku)) {
            return false;
        }
        return context.getContinuousSkuList().stream().filter(Objects::nonNull)
                .filter(source -> StringUtils.equals(source.getMaterialCode(), sku.getMaterialCode()))
                .filter(source -> TrialStatusEnum.FORMAL.getCode().equals(StringUtils.defaultIfBlank(
                        source.getProductStatus(), TrialStatusEnum.FORMAL.getCode())))
                .filter(source -> source.resolveTargetScheduleQty() > 0)
                .map(SkuScheduleDTO::getContinuousMachineCode)
                .filter(code -> StringUtils.isEmpty(sku.getPreferredContinuousMachineCode())
                        || StringUtils.equals(code, sku.getPreferredContinuousMachineCode()))
                .anyMatch(code -> this.hasContinuationWindowCapacity(context, sku, code));
    }

    /**
     * 按续作口径确认原实机在本窗口有正产能。
     *
     * @param context 当前实机与班次上下文
     * @param sku 原机匹配的物料
     * @param machineCode 原机运行侧编码
     * @return 原实机启用且窗口可排正数量时返回true
     */
    public boolean hasContinuationWindowCapacity(LhScheduleContext context, SkuScheduleDTO sku, String machineCode) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        List<LhShiftConfigVO> shifts = this.resolveScheduleShifts(context);
        if (Objects.isNull(machine) || CollectionUtils.isEmpty(shifts)
                || !MachineStatusUtil.isEnabled(machine.getStatus())
                || LhSingleControlMachineUtil.isVirtualMachineCode(machine.getMachineCode())) {
            return false;
        }
        // 原机预计释放时间属于本SKU自身，续作按窗口起点测算。
        Date startTime = shifts.get(0).getShiftStartDateTime();
        return this.calcMachineAvailableCapacityByStartTime(context, sku, machine,
                startTime, startTime, shifts, ScheduleTypeEnum.CONTINUOUS.getCode()) > 0;
    }

    private void refreshActiveEmbryoSkuMap(LhScheduleContext context, SkuScheduleDTO currentSku) {
        if (Objects.isNull(context)) {
            return;
        }
        Map<String, List<String>> activeEmbryoSkuMap = new LinkedHashMap<>(8);
        List<SkuScheduleDTO> candidateSkuList = collectCandidateSkus(context);
        Set<String> unscheduledMaterialSet = collectUnscheduledMaterialSet(context);
        Set<String> completedEndingMaterialSet = collectCompletedEndingMaterialSet(context);
        for (SkuScheduleDTO candidateSku : candidateSkuList) {
            if (!this.isActiveEmbryoSku(context, candidateSku, currentSku,
                    unscheduledMaterialSet, completedEndingMaterialSet)) {
                continue;
            }
            List<String> activeSkuList = activeEmbryoSkuMap.computeIfAbsent(
                    candidateSku.getEmbryoCode(), key -> new ArrayList<String>(4));
            String skuKey = buildSkuKey(candidateSku);
            if (!activeSkuList.contains(skuKey)) {
                activeSkuList.add(skuKey);
            }
        }
        context.setActiveEmbryoSkuMap(activeEmbryoSkuMap);
    }

    /**
     * 确保胎胚有效SKU集合可用。
     * <p>运行过程中 activeEmbryoSkuMap 会按未排、目标量满足等动作增量维护；
     * 因此收尾目标量计算前只在集合为空时重建，避免把当前仍需按初始有效集合判断的共用关系提前刷掉。</p>
     *
     * @param context 排程上下文
     * @param currentSku 当前SKU
     */
    private void ensureActiveEmbryoSkuMap(LhScheduleContext context, SkuScheduleDTO currentSku) {
        if (Objects.isNull(context) || !CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            return;
        }
        refreshActiveEmbryoSkuMap(context, currentSku);
    }

    /**
     * 统计当前排程窗口内与指定SKU共用同一胎胚的未完成SKU数量。
     * <p>从续作列表和新增列表中收集同胎胚编码的SKU，已收尾完成的SKU不会被计入。</p>
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @return 共用该胎胚的未完成SKU数（含自身）
     */
    private int countActiveSkusSharingEmbryo(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())) {
            return 0;
        }
        if (CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            refreshActiveEmbryoSkuMap(context);
        }
        /*
         * 活跃集合按物料+产品状态去重维护，但共用胎胚判断必须按“生产单元（SKU × 机台）”计数，
         * 否则同一物料多机台会被误判成单胎胚。此处回查候选列表，把同胎胚活跃 SKU 拆成生产单元再计数。
         */
        Set<String> activeSkuKeySet = new HashSet<String>(
                context.getActiveEmbryoSkuMap().getOrDefault(sku.getEmbryoCode(), Collections.emptyList()));
        Set<String> productionUnitKeySet = new HashSet<String>(8);
        for (SkuScheduleDTO candidateSku : collectCandidateSkus(context)) {
            if (candidateSku != null && StringUtils.equals(sku.getEmbryoCode(), candidateSku.getEmbryoCode())
                    && activeSkuKeySet.contains(buildSkuKey(candidateSku))) {
                productionUnitKeySet.add(buildEmbryoProductionUnitKey(candidateSku));
            }
        }
        return productionUnitKeySet.size();
    }

    /**
     * 统计同胎胚原始生产单元数。
     * <p>静态关系下的共用数量按“生产单元（SKU × 机台）”计数，排后最终复核使用该静态口径。</p>
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @return 原始同胎胚生产单元数
     */
    private int countOriginalSkusSharingEmbryo(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())) {
            return 0;
        }
        Set<String> productionUnitKeySet = new HashSet<>(8);
        for (SkuScheduleDTO candidateSku : collectCandidateSkus(context)) {
            if (candidateSku != null && StringUtils.equals(sku.getEmbryoCode(), candidateSku.getEmbryoCode())
                    && StringUtils.isNotEmpty(candidateSku.getMaterialCode())) {
                productionUnitKeySet.add(buildEmbryoProductionUnitKey(candidateSku));
            }
        }
        return productionUnitKeySet.size();
    }

    /**
     * 从胎胚有效集合中移除当前SKU。
     * <p>退出候选不撤销独立身份和固定份额，未消费量保留在原SKU下。</p>
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param reason 移除原因
     */
    public void removeActiveEmbryoSku(LhScheduleContext context, SkuScheduleDTO sku, String reason) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getEmbryoCode()) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        if (CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            refreshActiveEmbryoSkuMap(context);
        }
        List<String> activeSkuList = context.getActiveEmbryoSkuMap().get(sku.getEmbryoCode());
        if (CollectionUtils.isEmpty(activeSkuList)) {
            return;
        }
        // 只移除候选；独立分摊份额及消费事实始终保留，禁止跨SKU回流。
        String skuKey = buildSkuKey(sku);
        if (!this.isSharedEmbryoStockEnding(context, sku)) {
            context.getEmbryoStockSkuQuotaMap().remove(skuKey);
            context.getEmbryoStockHardTargetMaterialSet().remove(skuKey);
        }
        activeSkuList.remove(skuKey);
        if (activeSkuList.isEmpty()) {
            context.getActiveEmbryoSkuMap().remove(sku.getEmbryoCode());
        }
        log.info("刷新胎胚有效SKU集合, materialCode: {}, embryoCode: {}, 剩余有效SKU数: {}, 原因: {}",
                sku.getMaterialCode(), sku.getEmbryoCode(),
                CollectionUtils.isEmpty(activeSkuList) ? 0 : activeSkuList.size(), reason);
        refreshSharedEmbryoStockAllocation(context, sku.getEmbryoCode(), reason);
    }

    /**
     * 刷新全部活跃共用胎胚库存内部分摊。
     * <p>共用且胎胚收尾时按余量占比冻结份额，后续刷新不改变SKU归属。</p>
     *
     * @param context 排程上下文
     * @param reason 刷新原因
     */
    public void refreshAllSharedEmbryoStockAllocations(LhScheduleContext context, String reason) {
        if (Objects.isNull(context)) {
            return;
        }
        if (CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            refreshActiveEmbryoSkuMap(context);
        }
        if (CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            return;
        }
        Set<String> embryoCodeSet = new HashSet<String>(context.getActiveEmbryoSkuMap().keySet());
        for (String embryoCode : embryoCodeSet) {
            refreshSharedEmbryoStockAllocation(context, embryoCode, reason);
        }
    }

    /**
     * 按当前活跃SKU集合刷新单个胎胚库存内部分摊，收尾胎胚缺库存按零额度处理。
     *
     * @param context 排程上下文
     * @param embryoCode 胎胚编码
     * @param reason 刷新原因
     */
    private void refreshSharedEmbryoStockAllocation(LhScheduleContext context, String embryoCode, String reason) {
        if (Objects.isNull(context) || context.isEmbryoStockAllocationDeferred() || StringUtils.isEmpty(embryoCode)
                || (!context.getEmbryoRealtimeStockMap().containsKey(embryoCode)
                && !this.isEmbryoStockEndingFlagYes(context, embryoCode)
                && !context.getCxHandoverStoppedEndingEmbryoSet().contains(embryoCode))) {
            return;
        }
        Integer rawEmbryoStock = context.getEmbryoRealtimeStockMap().getOrDefault(embryoCode, 0);
        if (this.isEmbryoStockEndingFlagYes(context, embryoCode)) {
            rawEmbryoStock = Objects.isNull(rawEmbryoStock) ? 0 : Math.max(0, rawEmbryoStock);
        } else if (Objects.isNull(rawEmbryoStock)) {
            return;
        }
        if (sharedEmbryoEndingQuotaPolicy.hasFrozenGroup(context, embryoCode)) {
            this.applyFrozenSharedEmbryoQuotas(context, embryoCode, rawEmbryoStock, reason);
            return;
        }
        List<SkuScheduleDTO> activeSkuList = this.collectActiveSkusByEmbryo(context, embryoCode);
        if (CollectionUtils.isEmpty(activeSkuList)) {
            return;
        }
        SkuScheduleDTO firstSku = activeSkuList.get(0);
        // 过滤后只剩一个正余量收尾成员也冻结唯一份额，后续普通下机不能再次改写库存目标。
        boolean independentEndingGroup = activeSkuList.size() > 1 || this.isSharedEmbryoInWindow(context, firstSku)
                || (Objects.nonNull(context.getEmbryoStockRealMachineSkuKeys())
                && this.isEndingSku(firstSku) && firstSku.getSurplusQty() > 0);
        if (sharedEmbryoEndingQuotaPolicy.isEligible(context, embryoCode, independentEndingGroup)) {
            sharedEmbryoEndingQuotaPolicy.freeze(context, embryoCode, rawEmbryoStock, activeSkuList, reason);
            this.applyFrozenSharedEmbryoQuotas(context, embryoCode, rawEmbryoStock, reason);
            return;
        }
        if (activeSkuList.size() == 1 && this.isEmbryoStockEnding(context, activeSkuList.get(0))) {
            this.applyEmbryoStockSkuQuota(context, activeSkuList.get(0), rawEmbryoStock, rawEmbryoStock, "单胎胚收尾");
            return;
        }
        this.resetFullEmbryoStock(activeSkuList, rawEmbryoStock);
        this.clearEmbryoStockSkuQuota(context, activeSkuList);
    }

    /**
     * 按物料及产品状态去重收集有效SKU，避免同SKU多机台重复分摊。
     *
     * @param context 当前有效候选及来源集合
     * @param embryoCode 待分摊胎胚代码
     * @return 当前有效且去重的SKU列表
     */
    private List<SkuScheduleDTO> collectActiveSkusByEmbryo(LhScheduleContext context, String embryoCode) {
        return sharedEmbryoEndingQuotaPolicy.collectActiveSkusByEmbryo(context, embryoCode, this.collectCandidateSkus(context));
    }

    /**
     * 同步所有SKU副本的冻结额度，重复刷新只恢复剩余视图，不重新分摊或清零已消费量。
     *
     * @param context 本轮身份及固定额度
     * @param embryoCode 胎胚编码
     * @param rawEmbryoStock 原始库存
     * @param reason 同步原因
     */
    private void applyFrozenSharedEmbryoQuotas(LhScheduleContext context, String embryoCode,
            int rawEmbryoStock, String reason) {
        Set<SkuScheduleDTO> synchronizedAliases = Collections.newSetFromMap(new IdentityHashMap<>());
        for (SkuScheduleDTO alias : this.collectCandidateSkus(context)) {
            if (this.isSharedEmbryoStockEnding(context, alias)
                    && StringUtils.equals(embryoCode, alias.getEmbryoCode()) && synchronizedAliases.add(alias)) {
                int quota = sharedEmbryoEndingQuotaPolicy.frozenQuota(context, alias);
                this.applyEmbryoStockSkuQuota(context, alias, rawEmbryoStock, quota, reason);
            }
        }
    }

    private void resetFullEmbryoStock(List<SkuScheduleDTO> skuList, int rawEmbryoStock) {
        for (SkuScheduleDTO sku : skuList) {
            if (Objects.nonNull(sku)) {
                sku.setEmbryoStock(rawEmbryoStock);
            }
        }
    }

    /**
     * 统一读取续作及各类真实新增来源，虚拟兜底快照不属于实机候选。
     *
     * @param context 本轮续作、普通新增、独立调整和历史指定来源
     * @return 保留来源顺序的SKU副本列表
     */
    private List<SkuScheduleDTO> collectCandidateSkus(LhScheduleContext context) {
        List<SkuScheduleDTO> candidateSkuList = this.collectRealMachineCandidates(context);
        if (candidateSkuList.isEmpty() && Objects.isNull(context.getEmbryoStockRealMachineSkuKeys())
                && !CollectionUtils.isEmpty(context.getStructureSkuMap())) {
            for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
                if (!CollectionUtils.isEmpty(skuList)) {
                    candidateSkuList.addAll(skuList);
                }
            }
        }
        return candidateSkuList;
    }

    /**
     * 读取已完成实机路由准入的来源，不从分类前结构池或虚拟候选回补成员。
     *
     * @param context 续作及各实机新增来源
     * @return 保持各来源对象和既有顺序的实机候选列表
     */
    private List<SkuScheduleDTO> collectRealMachineCandidates(LhScheduleContext context) {
        List<SkuScheduleDTO> candidates = new ArrayList<>(context.getContinuousSkuList());
        candidates.addAll(context.getPreviousAlternateNewSpecCandidates());
        return candidates;
    }

    /**
     * 按已确认的实机成员及当前未完成状态判断SKU是否参与胎胚活跃集合。
     *
     * @param context 本轮实机库存成员
     * @param sku 待核对来源
     * @param currentSku 当前解析来源；允许保留其自身尚未同步的目标量
     * @param unscheduledMaterialSet 已退出排产的物料状态键
     * @param completedEndingMaterialSet 已完成收尾的物料状态键
     * @return 来源有效且尚未退出或完成时返回true
     */
    private boolean isActiveEmbryoSku(LhScheduleContext context, SkuScheduleDTO sku,
                                      SkuScheduleDTO currentSku,
                                      Set<String> unscheduledMaterialSet,
                                      Set<String> completedEndingMaterialSet) {
        if (sku == null || StringUtils.isEmpty(sku.getMaterialCode())
                || StringUtils.isEmpty(sku.getEmbryoCode())) {
            return false;
        }
        if (this.isExcludedFromRealMachineEmbryoAllocation(context, sku)) {
            return false;
        }
        if (Objects.nonNull(currentSku) && sku != currentSku && sku.resolveTargetScheduleQty() <= 0) {
            return false;
        }
        String skuKey = buildSkuKey(sku);
        if (unscheduledMaterialSet.contains(skuKey)) {
            return false;
        }
        return !completedEndingMaterialSet.contains(skuKey);
    }

    private Set<String> collectUnscheduledMaterialSet(LhScheduleContext context) {
        Set<String> materialSet = new HashSet<>(8);
        if (CollectionUtils.isEmpty(context.getUnscheduledResultList())) {
            return materialSet;
        }
        context.getUnscheduledResultList().forEach(result -> {
            if (result != null && StringUtils.isNotEmpty(result.getMaterialCode())) {
                materialSet.add(MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus()));
            }
        });
        return materialSet;
    }

    private Set<String> collectCompletedEndingMaterialSet(LhScheduleContext context) {
        Set<String> materialSet = new HashSet<>(8);
        if (CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return materialSet;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result != null && "1".equals(result.getIsEnd())
                    && StringUtils.isNotEmpty(result.getMaterialCode())) {
                materialSet.add(MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus()));
            }
        }
        return materialSet;
    }

    /**
     * 构建SKU运行态复合键。
     *
     * @param sku SKU排程信息
     * @return 物料编码与产品状态复合键
     */
    private String buildSkuKey(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return null;
        }
        return MonthPlanDateResolver.buildMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus());
    }

    /**
     * 构建胎胚生产单元键（SKU × 机台）。
     * <p>同物料多机台会因续作机台不同拆成多个生产单元，与多 SKU 共用同一胎胚一样都算共用胎胚；
     * 新增 SKU 尚未绑定机台，统一按空机台处理。</p>
     *
     * @param sku SKU排程信息
     * @return 生产单元键
     */
    private String buildEmbryoProductionUnitKey(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return null;
        }
        String skuKey = buildSkuKey(sku);
        String machineCode = StringUtils.defaultString(sku.getContinuousMachineCode());
        return skuKey + "#" + machineCode;
    }

    /**
     * 获取机台匹配策略（带空安全回退）。
     *
     * @return 机台匹配策略
     */
    private IMachineMatchStrategy getMachineMatchStrategy() {
        return machineMatchStrategy;
    }

    private LinkedHashMap<LocalDate, Integer> initCapacityByDate(List<LhShiftConfigVO> shifts) {
        LinkedHashMap<LocalDate, Integer> capacityByDate = new LinkedHashMap<LocalDate, Integer>(8);
        if (CollectionUtils.isEmpty(shifts)) {
            return capacityByDate;
        }
        for (LhShiftConfigVO shift : shifts) {
            LocalDate workDate = toLocalDate(shift.getWorkDate());
            if (workDate != null && !capacityByDate.containsKey(workDate)) {
                capacityByDate.put(workDate, 0);
            }
        }
        return capacityByDate;
    }

    private int sumMachineCapacityByDate(Map<LocalDate, Integer> capacityByDate) {
        int totalQty = 0;
        if (capacityByDate == null || capacityByDate.isEmpty()) {
            return totalQty;
        }
        for (Integer capacityQty : capacityByDate.values()) {
            totalQty += Math.max(0, capacityQty == null ? 0 : capacityQty);
        }
        return Math.max(totalQty, 0);
    }

    private int sumShiftCapacity(Map<Integer, Integer> capacityByShift) {
        int totalQty = 0;
        if (capacityByShift == null || capacityByShift.isEmpty()) {
            return totalQty;
        }
        for (Integer capacityQty : capacityByShift.values()) {
            totalQty += Math.max(0, capacityQty == null ? 0 : capacityQty);
        }
        return Math.max(totalQty, 0);
    }

    private int countEffectiveShiftCount(Map<Integer, Integer> capacityByShift) {
        int shiftCount = 0;
        if (capacityByShift == null || capacityByShift.isEmpty()) {
            return shiftCount;
        }
        for (Integer capacityQty : capacityByShift.values()) {
            if (capacityQty != null && capacityQty > 0) {
                shiftCount++;
            }
        }
        return shiftCount;
    }

    private int resolveStructureEndingDays(LhScheduleContext context) {
        if (context == null || context.getScheduleConfig() == null) {
            return LhScheduleConstant.DEFAULT_STRUCTURE_ENDING_DAYS;
        }
        return Math.max(1, context.getScheduleConfig().getStructureEndingDays());
    }

    private int resolveStructureEndingDemandQty(SkuScheduleDTO sku) {
        if (sku == null) {
            return 0;
        }
        return Math.max(0, sku.getSurplusQty());
    }

    private List<LhShiftConfigVO> resolveStructurePriorityShifts(LhScheduleContext context, int structureEndingDays) {
        List<LhShiftConfigVO> baseShifts = resolveScheduleShifts(context);
        if (CollectionUtils.isEmpty(baseShifts)) {
            return new ArrayList<>(0);
        }
        int targetDays = Math.max(1, structureEndingDays);
        int currentDays = resolveCoveredDays(baseShifts);
        if (currentDays >= targetDays) {
            return new ArrayList<>(baseShifts);
        }
        List<LhShiftConfigVO> extendedShifts = new ArrayList<>(baseShifts.size() + (targetDays - currentDays) * 3);
        extendedShifts.addAll(baseShifts);
        List<LhShiftConfigVO> templateDayShifts = collectShiftsByOffset(baseShifts, currentDays - 1);
        if (CollectionUtils.isEmpty(templateDayShifts)) {
            return extendedShifts;
        }
        int nextShiftIndex = baseShifts.get(baseShifts.size() - 1).getShiftIndex() == null
                ? baseShifts.size() + 1 : baseShifts.get(baseShifts.size() - 1).getShiftIndex() + 1;
        for (int offset = currentDays; offset < targetDays; offset++) {
            for (LhShiftConfigVO templateShift : templateDayShifts) {
                extendedShifts.add(cloneShiftForOffset(templateShift, offset, nextShiftIndex++));
            }
        }
        return extendedShifts;
    }

    private int resolveCoveredDays(List<LhShiftConfigVO> shifts) {
        int maxOffset = -1;
        for (LhShiftConfigVO shift : shifts) {
            if (shift != null && shift.getDateOffset() != null) {
                maxOffset = Math.max(maxOffset, shift.getDateOffset());
            }
        }
        return maxOffset + 1;
    }

    private List<LhShiftConfigVO> collectShiftsByOffset(List<LhShiftConfigVO> shifts, int dateOffset) {
        List<LhShiftConfigVO> templateDayShifts = new ArrayList<>(4);
        for (LhShiftConfigVO shift : shifts) {
            if (shift != null && shift.getDateOffset() != null && shift.getDateOffset() == dateOffset) {
                templateDayShifts.add(shift);
            }
        }
        return templateDayShifts;
    }

    private LhShiftConfigVO cloneShiftForOffset(LhShiftConfigVO templateShift, int dateOffset, int shiftIndex) {
        LhShiftConfigVO clonedShift = new LhShiftConfigVO();
        clonedShift.setScheduleBaseDate(templateShift.getScheduleBaseDate());
        clonedShift.setShiftType(templateShift.getShiftType());
        clonedShift.setShiftCode(templateShift.getShiftCode());
        clonedShift.setStartTime(templateShift.getStartTime());
        clonedShift.setEndTime(templateShift.getEndTime());
        clonedShift.setShiftDuration(templateShift.getShiftDuration());
        clonedShift.setDateOffset(dateOffset);
        clonedShift.setShiftIndex(shiftIndex);
        ShiftEnum shiftType = templateShift.resolveShiftTypeEnum();
        if (shiftType != null) {
            clonedShift.setShiftName(buildStructureShiftName(dateOffset, shiftType));
        } else {
            clonedShift.setShiftName(templateShift.getShiftName());
        }
        return clonedShift;
    }

    private String buildStructureShiftName(int dateOffset, ShiftEnum shiftType) {
        String prefix = dateOffset == 0 ? "T日" : "T+" + dateOffset + "日";
        return prefix + shiftType.getDescription();
    }

    private int resolveStructureEndingDaysWithinWindow(List<LhShiftConfigVO> shifts,
                                                       Map<Integer, Integer> effectiveShiftCapacityMap,
                                                       int demandQty,
                                                       int structureEndingDays) {
        if (demandQty <= 0) {
            return 0;
        }
        LinkedHashMap<LocalDate, Integer> capacityByDate = new LinkedHashMap<>(16);
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftIndex() == null) {
                continue;
            }
            Integer shiftQty = effectiveShiftCapacityMap.get(shift.getShiftIndex());
            if (shiftQty == null || shiftQty <= 0) {
                continue;
            }
            LocalDate workDate = toLocalDate(shift.getWorkDate());
            if (workDate != null) {
                capacityByDate.merge(workDate, shiftQty, Integer::sum);
            }
        }
        int cumulativeCapacity = 0;
        int endingDays = 0;
        for (Integer dayQty : capacityByDate.values()) {
            endingDays++;
            cumulativeCapacity += Math.max(0, dayQty == null ? 0 : dayQty);
            if (cumulativeCapacity >= demandQty) {
                return endingDays;
            }
        }
        return Math.max(1, structureEndingDays) + 1;
    }

    private LocalDate toLocalDate(Date workDate) {
        if (workDate == null) {
            return null;
        }
        return workDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 结构收尾有效产能评估快照。
     */
    public static final class StructureEndingCapacitySnapshot {

        private final String materialCode;
        private final String machineCode;
        private final int structureEndingDays;
        private final int demandQty;
        private final int shiftCapacity;
        private final int theoreticalShiftCount;
        private final int deductedChangeoverShiftCount;
        private final int effectiveShiftCount;
        private final int effectiveCapacityQty;
        private final int endingDaysWithinStructureWindow;
        private final boolean hitStructureEnding;

        private StructureEndingCapacitySnapshot(String materialCode,
                                               String machineCode,
                                               int structureEndingDays,
                                               int demandQty,
                                               int shiftCapacity,
                                               int theoreticalShiftCount,
                                               int deductedChangeoverShiftCount,
                                               int effectiveShiftCount,
                                               int effectiveCapacityQty,
                                               int endingDaysWithinStructureWindow,
                                               boolean hitStructureEnding) {
            this.materialCode = materialCode;
            this.machineCode = machineCode;
            this.structureEndingDays = structureEndingDays;
            this.demandQty = demandQty;
            this.shiftCapacity = shiftCapacity;
            this.theoreticalShiftCount = theoreticalShiftCount;
            this.deductedChangeoverShiftCount = deductedChangeoverShiftCount;
            this.effectiveShiftCount = effectiveShiftCount;
            this.effectiveCapacityQty = effectiveCapacityQty;
            this.endingDaysWithinStructureWindow = endingDaysWithinStructureWindow;
            this.hitStructureEnding = hitStructureEnding;
        }

        public static StructureEndingCapacitySnapshot empty(int structureEndingDays) {
            return new StructureEndingCapacitySnapshot(
                    null, null, structureEndingDays, 0, 0, 0, 0, 0, 0, structureEndingDays + 1, false);
        }

        public String getMaterialCode() {
            return materialCode;
        }

        public String getMachineCode() {
            return machineCode;
        }

        public int getStructureEndingDays() {
            return structureEndingDays;
        }

        public int getDemandQty() {
            return demandQty;
        }

        public int getShiftCapacity() {
            return shiftCapacity;
        }

        public int getTheoreticalShiftCount() {
            return theoreticalShiftCount;
        }

        public int getDeductedChangeoverShiftCount() {
            return deductedChangeoverShiftCount;
        }

        public int getEffectiveShiftCount() {
            return effectiveShiftCount;
        }

        public int getEffectiveCapacityQty() {
            return effectiveCapacityQty;
        }

        public int getEndingDaysWithinStructureWindow() {
            return endingDaysWithinStructureWindow;
        }

        public boolean isHitStructureEnding() {
            return hitStructureEnding;
        }
    }
}
