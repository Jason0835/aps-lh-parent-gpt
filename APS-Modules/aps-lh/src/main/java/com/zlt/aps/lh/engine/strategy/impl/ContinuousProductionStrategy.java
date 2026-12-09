/**
 * Copyright (c) 2008, 智立通（厦门）科技有限公司 All rights reserved。
 */
package com.zlt.aps.lh.engine.strategy.impl;

import com.zlt.aps.lh.service.impl.LhInventoryOverlapResolver;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy.ContinuationEndingDecision;
import com.zlt.aps.lh.engine.strategy.support.HistoricalBeforeRemainderPolicy;
import com.zlt.aps.lh.engine.strategy.support.OffMachineDecision;
import com.zlt.aps.lh.engine.strategy.support.ContinuationEndingQuantityReachability;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationState;
import com.zlt.aps.lh.engine.strategy.support.StructureEndingResourceIndex;
import com.zlt.aps.lh.service.impl.StructureEndingContinuationAdmissionService;

import com.zlt.aps.lh.engine.strategy.support.SkuEndingDeferredExpansionPolicy;
import com.zlt.aps.lh.engine.strategy.support.EndingDeferredExpansionDecision;
import com.zlt.aps.lh.service.impl.LhRepairEndingDeferralPolicy;

import com.zlt.aps.lh.engine.strategy.support.RepairPlanResult;
import com.zlt.aps.lh.engine.strategy.support.ScheduleResultSceneTypeSupport;
import cn.hutool.core.bean.BeanUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.CapsuleReplacementTimeWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftRuntimeState;
import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMachineOnlineInfo;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.entity.LhUnscheduledResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.MachineStopTypeEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.LhScheduleSceneTypeEnum;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.api.enums.SkuScheduleSourceTypeEnum;
import com.zlt.aps.lh.api.enums.SkuTagEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.api.enums.UnscheduledReasonEnum;
import com.zlt.aps.lh.component.CapsuleReplacementRuleService;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.ShortageMachineDemandCalculator;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import com.zlt.aps.lh.component.OrderNoGenerator;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateForcedReleaseSupport;
import com.zlt.aps.lh.engine.strategy.support.ContinuationSurplusCompletionSupport;
import com.zlt.aps.lh.service.impl.LhCleaningScheduleService;
import com.zlt.aps.lh.util.CleaningScheduleRuleUtil;
import com.zlt.aps.lh.component.LhMachineSupplyStructureRule;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastDispositionService;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastRecoveryService;
import com.zlt.aps.lh.engine.strategy.ICapacityCalculateStrategy;
import com.zlt.aps.lh.engine.strategy.IEmbryoEndingBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.IEndingJudgmentStrategy;
import com.zlt.aps.lh.engine.strategy.IFirstInspectionBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.support.ChangeoverFirstShiftQuantityPolicy;
import com.zlt.aps.lh.engine.strategy.IMachineMatchStrategy;
import com.zlt.aps.lh.engine.strategy.IMouldChangeBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.IProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.DailyMachineExpansionPlanner;
import com.zlt.aps.lh.engine.strategy.support.ActiveMachineBinding;
import com.zlt.aps.lh.engine.strategy.support.ContinuationRemainderFinishGroup;
import com.zlt.aps.lh.engine.strategy.support.TimedMachineOffRequest;
import com.zlt.aps.lh.engine.strategy.support.ContinuationFinishScheduleResult;
import com.zlt.aps.lh.engine.strategy.support.ContinuationFinishPlanMatcher;
import com.zlt.aps.lh.engine.strategy.support.ContinuationMachineFinishPlan;
import com.zlt.aps.lh.engine.strategy.support.ContinuationNightFinishConstraint;
import com.zlt.aps.lh.service.impl.ContinuationRemainderFinishScheduleService;
import com.zlt.aps.lh.service.impl.ContinuationHistoryFinishMatchService;
import com.zlt.aps.lh.service.impl.TimedMachineOffShiftService;
import com.zlt.aps.lh.engine.strategy.support.ContinuationEndingAllocationSnapshot;
import com.zlt.aps.lh.engine.strategy.support.ContinuationEndingMachineProfile;
import com.zlt.aps.lh.engine.strategy.support.ContinuationTemporaryFaultTransferEvent;
import com.zlt.aps.lh.engine.strategy.support.DailyMachineShortageQuotaPlan;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionChecker;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.engine.strategy.support.ProductionQuantityPolicy;
import com.zlt.aps.lh.engine.strategy.support.SmallEndingSurplusSkipRule;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import com.zlt.aps.lh.service.impl.LhMaintenanceScheduleService;
import com.zlt.aps.lh.service.impl.LhEquipmentPlanScheduleService;
import com.zlt.aps.lh.engine.strategy.support.ContinuousProductionConsumption;
import com.zlt.aps.lh.service.impl.LhRepairPlanScheduleService;
import com.zlt.aps.lh.engine.strategy.support.ContinuationMachineReducer;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.engine.strategy.support.ReductionResult;
import com.zlt.aps.lh.engine.strategy.support.MachineReductionDecision;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.LeftRightMouldUtil;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhMultiMachineDistributionUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhSpecialMaterialUtil;
import com.zlt.aps.lh.util.LhSpecifyMachineUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ResultShiftTimeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.ShiftProductionControlUtil;
import com.zlt.aps.lh.util.SingleMouldShiftQtyUtil;
import com.zlt.aps.lh.util.SkuDailyPlanQuotaUtil;
import com.zlt.aps.mdm.api.domain.entity.LhMachineInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import com.zlt.aps.mdm.api.domain.entity.MdmMaterialInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuConstructionRef;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import com.zlt.aps.lh.engine.strategy.support.ContinuationResultSupport;
import com.zlt.aps.lh.engine.strategy.support.ContinuationMachineCapacitySupport;
import com.zlt.aps.lh.service.impl.SharedEmbryoEndingScheduleService;
import org.springframework.beans.factory.annotation.Autowired;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.MessageFormat;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 续作排产策略实现。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>处理 S4.4 中 MES 在机形成的续作 SKU；</li>
 *   <li>负责续作收尾判断、单机台目标量调整、班次分配、胎胚库存裁剪、日计划账本同步和多机台降模；</li>
 *   <li>在非收尾场景下可触发定点机台挤量，为后续 S4.5 新增换模预留窗口；</li>
 *   <li>生成的结果会进入 S4.6 统一校验、换模计划和持久化流程。</li>
 * </ul>
 *
 * <p>注意：续作路径与换活字块、新增路径共享 {@code LhScheduleContext} 的机台状态和日计划账本。
 * 维护本类时需要同步确认 {@code TypeBlockProductionStrategy}、{@code NewSpecProductionStrategy}
 * 和后置校验的 sourceSku 口径。</p>
 *
 * @author APS
 */
@Slf4j
@Component("continuousProductionStrategy")
public class ContinuousProductionStrategy implements IProductionStrategy {

    /**
     * 清洗公共编排，原策略只应用窗口和时间结果。
     */
    @Resource
    private LhCleaningScheduleService cleaningScheduleService = new LhCleaningScheduleService();

    /**
     * 胎胚收尾公共事实的释放消费入口，逐机数量统一在本策略的节点流程计算。
     */
    private final SharedEmbryoEndingScheduleService sharedEmbryoEndingScheduleService;
    /**
     * 续作基础产能支持，普通规则和独立规则复用同一实现。
     */
    private final ContinuationMachineCapacitySupport capacitySupport;
    /**
     * 续作结果、来源及资源状态共用支持。
     */
    private final ContinuationResultSupport resultSupport;

    /**
     * 保留既有直接构造入口，使用明确的无状态组件组合。
     */
    public ContinuousProductionStrategy() {
        this(new SharedEmbryoEndingScheduleService(), new ContinuationMachineCapacitySupport(), new ContinuationResultSupport());
    }

    /**
     * 由容器注入独立业务流程和共用基础支持。
     *
     * @param sharedEmbryoEndingScheduleService 独立胎胚收尾服务
     * @param capacitySupport 基础产能支持
     * @param resultSupport 结果状态支持
     */
    @Autowired
    public ContinuousProductionStrategy(SharedEmbryoEndingScheduleService sharedEmbryoEndingScheduleService,
            ContinuationMachineCapacitySupport capacitySupport, ContinuationResultSupport resultSupport) {
        this.sharedEmbryoEndingScheduleService = sharedEmbryoEndingScheduleService;
        this.capacitySupport = capacitySupport;
        this.resultSupport = resultSupport;
    }

    /** 余量收尾唯一计算入口，禁止在历史交替正式排产后再次调用。 */
    @Resource
    private ContinuationRemainderFinishScheduleService continuationRemainderFinishScheduleService;

    /**
     * 正式时间决定之后隔离复核余量收尾对调的历史后料资源，不参与时间下机负荷选班。
     */
    @Resource
    private ContinuationHistoryFinishMatchService continuationHistoryFinishMatchService;

    /** 无跨批次状态，仅在统一扣账完成后发布已确定的按时间下机事实。 */
    private final TimedMachineOffShiftService timedMachineOffShiftService = new TimedMachineOffShiftService();

    /**
     * 统一准备续作临时故障迁移事件，保持原执行阶段。
     */
    @Resource
    private LhRepairPlanScheduleService repairPlanScheduleService;

    /**
     * 截短原机前共用历史指定的无副作用资格判断。
     */
    @Resource
    private StructureEndingContinuationAdmissionService structureEndingAdmissionService;

    private static final String CONTINUOUS_SCHEDULE_TYPE = "01";
    private static final String AUTO_DATA_SOURCE = "0";
    private static final String ZERO_PLAN_UNSCHEDULED_REASON = "续作结果裁剪为0";
    private static final String SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON =
            "共用胎胚且硫化余量为0";
    private static final String WINDOW_NO_PLAN_UNSCHEDULED_REASON =
            "当前排程窗口内无日计划量，等待后续滚动窗口排产";
    private static final String WINDOW_AND_EARLY_RANGE_NO_PLAN_UNSCHEDULED_REASON =
            "当前排程窗口及提前生产范围内无日计划量，等待后续滚动窗口排产";
    private static final String ZERO_SURPLUS_AND_EMBRYO_UNSCHEDULED_REASON =
            "硫化余量和胎胚库存均为0，本次不排产";
    private static final String SMALL_ENDING_SURPLUS_UNSCHEDULED_REASON =
            SmallEndingSurplusSkipRule.UNSCHEDULED_REASON;
    /** 续作结果因目标量被下调为0（如胎胚库存为0）而无保留计划量的未排原因 */
    private static final String NO_RETAINED_PLAN_ZERO_TARGET_UNSCHEDULED_REASON =
            "续作目标量被下调为0（如胎胚库存为0），本次不排产";
    /** 续作结果因精度计划到期强制下机而无保留计划量的未排原因 */
    private static final String NO_RETAINED_PLAN_PRECISION_UNSCHEDULED_REASON =
            "续作SKU因精度计划到期强制下机后无可保留计划量，本次不排产";
    /** 续作未形成有效结果时释放机台的登记原因 */
    private static final String RELEASE_NO_EFFECTIVE_RESULT_REASON =
            "续作未形成有效结果，释放机台";
    private static final String SINGLE_MACHINE_REDUCED_CONTINUATION_KEY_SUFFIX = "#SINGLE_MACHINE_REDUCED";
    private static final int TYPE_BLOCK_SWITCH_MAX_ATTEMPTS = 16;
    private static final String MAIN_SALE_PRODUCTION_TYPE = "01";
    private static final String REGULAR_PRODUCTION_TYPE = "02";
    private static final int EMBRYO_ON_MACHINE_ENDING_FLAG = 0;
    private static final LocalTime ENDING_FILL_THRESHOLD_TIME = LocalTime.of(20, 0);
    /** 收尾补满班次原因分析备注，标识该班次因收尾补满规则新增计划量。 */
    private static final String ENDING_FILL_ANALYSIS = "补量";
    private static final String WHOLE_SINGLE_CONTROL_CONTINUATION_UNSCHEDULED_REASON =
            "双模SKU单控机台L/R整机续作条件不满足，禁止单边续作";
    private static final String SAME_MATERIAL_STATUS_CONTINUATION_REASON =
            "同物料多状态续作跨窗口延续，锁定原机台";
    /** 续作降模统一Map决策过程日志标题，独立落库便于按批次直接检索核对。 */
    private static final String CONTINUATION_REDUCE_MAP_LOG_TITLE = "续作降模Map判断";

    /** 中班收尾未严格早于禁换模起点的物理机台数。 */
    private static final int ENDING_LATE_AFTERNOONS = 7;
    private static final int ENDING_MEASUREMENT_SIZE = 8;
    /** 胎胚可供硫化时长计算统一保留小数位数，避免整数除法截断改变停产保机边界。 */
    private static final int EMBRYO_AVAILABLE_HOURS_SCALE = 8;
    /** 单模日产量换算可供小时数时使用的每日小时数。 */
    private static final BigDecimal HOURS_PER_DAY = BigDecimalUtils.valueOf(24);
    @Resource
    private OrderNoGenerator orderNoGenerator;

    /** 未排需求身份传递与最终归并入口。 */
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;

    @Resource
    private IEndingJudgmentStrategy endingJudgmentStrategy;
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;
    @Resource
    private LhMaintenanceScheduleService maintenanceScheduleService;

    /** 设备计划集中判定；策略只执行截量、消费和释放。 */
    @Resource
    private LhEquipmentPlanScheduleService equipmentPlanScheduleService = new LhEquipmentPlanScheduleService();
    /** 胶囊次数累计与换胶囊班次扣减统一入口 */
    @Resource
    private CapsuleReplacementRuleService capsuleReplacementRuleService = new CapsuleReplacementRuleService();

    /**
     * 定点物料新增换模预判沿用默认策略 Bean，保证与主流程口径一致。
     */
    @Resource
    private IMouldChangeBalanceStrategy mouldChangeBalanceStrategy;

    /**
     * 共用胎胚/同SKU多机台收尾均衡策略，在续作降模收口后、日计划账本扣减前执行。
     */
    @Resource
    private IEmbryoEndingBalanceStrategy embryoEndingBalanceStrategy;

    @Resource
    private IFirstInspectionBalanceStrategy firstInspectionBalanceStrategy;

    @Resource
    private ICapacityCalculateStrategy capacityCalculateStrategy;

    /** 物料+产品状态+自然日目标总机台数唯一查询入口。 */
    @Resource
    private ILhDailyMouldCalcService lhDailyMouldCalcService;
    /** 无状态只读选机服务；计划量和资源提交仍由本策略负责。 */
    private final ContinuationMachineReducer continuationMachineReducer = new ContinuationMachineReducer();

    @Override
    public String getStrategyType() {
        return ScheduleTypeEnum.CONTINUOUS.getCode();
    }

    @Override
    public String getStrategyName() {
        return "continuousProductionStrategy";
    }

    /**
     * 生成原机合法续作生产段，待执行历史动作的后料保留原来源与账本交由指定承接。
     *
     * @param context 已冻结历史动作身份及实际在机信息的排程上下文
     */
    @Override
    public void scheduleContinuousEnding(LhScheduleContext context) {
        // 存量续作只审计专供冲突，不迁移、不删除已在机生产任务。
        LhMachineSupplyStructureRule supplyRule = new LhMachineSupplyStructureRule();
        context.getContinuousSkuList().stream()
                .filter(sku -> !supplyRule.canMachineSelectStructure(context,
                        sku.getContinuousMachineCode(), sku))
                .forEach(sku -> log.warn("续作专供结构冲突，保留既有续作, batchNo: {}, machineCode: {}, materialCode: {}, structure: {}",
                        context.getBatchNo(), sku.getContinuousMachineCode(), sku.getMaterialCode(), sku.getStructureName()));
        log.info("续作排产 - 续作收尾判定, 续作SKU数: {}", context.getContinuousSkuList().size());

        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        // 续作产能计算前冻结故障事件；普通短时故障仍只走原有时间产能扣减。
        repairPlanScheduleService.prepareContinuationEvents(context);
        // 班次产能计算前优先落实同 SKU 模具置换，避免把离机清洗继续作为机台停机扣量。
        cleaningScheduleService.prepareBeforeContinuous(context);
        // 强制精度资格只依赖冻结的机台历史和到期日；先发布停产窗口，再计算续作容量和账本。
        this.equipmentPlanScheduleService.prepareBeforeContinuousCommit(context);
        // continuationGroupMachineCountMap 用于区分同一物料/账本是否多机台续作，决定单机满排还是交给降模分摊。
        List<SkuScheduleDTO> continuousCandidates = this.resolveContinuousProductionCandidates(context);
        Map<String, Integer> continuationGroupMachineCountMap = this.buildContinuationGroupMachineCountMap(
                continuousCandidates);
        // 待准备后料不能先按普通续作预释放；真实前料仍沿原准入、收尾和时间下机链路。
        this.preRegisterReleasedContinuousMachines(context, shifts, continuousCandidates);

        for (SkuScheduleDTO sku : continuousCandidates) {
            String machineCode = sku.getContinuousMachineCode();
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
            if (machine == null) {
                log.warn("续作SKU未匹配到机台状态，跳过续作排产, materialCode: {}, 续作机台: {}, 目标量: {}",
                        sku.getMaterialCode(), machineCode, sku.resolveTargetScheduleQty());
                continue;
            }
            if (shouldSkipInvalidWholeSingleControlContinuation(context, sku, machineCode)) {
                appendInvalidWholeSingleControlContinuationUnscheduledResult(context, sku, machineCode);
                PriorityTraceLogHelper.appendProcessLog(context, "双模SKU单控续作阻断",
                        "双模SKU单控续作必须L/R两侧同物料同步续作，当前机台不满足整机续作条件, materialCode: "
                                + sku.getMaterialCode() + ", machineCode: " + machineCode);
                log.warn("双模SKU单控续作整机条件不满足，跳过单边续作, materialCode: {}, machineCode: {}",
                        sku.getMaterialCode(), machineCode);
                continue;
            }
            // 动态收尾目标量需要先按真实机台模数归整，保证目标量、运行态账本和最终落库口径一致。
            int machineMouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
            sku.setMouldQty(machineMouldQty);
            DailyMachineShortageQuotaPlan shortageQuotaPlan =
                    DailyMachineExpansionPlanner.prepareShortageQuota(context, sku, "续作排产");
            boolean embryoStockEnding = getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sku);
            if (shouldReleaseContinuousSkuBeforeScheduling(context, sku, shortageQuotaPlan)) {
                // 无有效生产目标或未来计划超出提前生产范围时，释放机台给换活字块/新增链路。
                UnscheduledReasonEnum releaseReasonCode = resolveContinuousAdmissionUnscheduledReason(
                        context, sku, shortageQuotaPlan);
                String releaseReason = resolveContinuousAdmissionReleaseReason(releaseReasonCode);
                appendContinuousAdmissionUnscheduledResult(
                        context, sku, releaseReasonCode, releaseReason);
                registerReleasedContinuousMachine(context, machineCode, sku.getMaterialCode(), releaseReason);
                context.removePendingSkuFromStructureMap(sku);
                getTargetScheduleQtyResolver().removeActiveEmbryoSku(context, sku, releaseReason);
                log.info("续作SKU准入不通过，释放续作机台给换模/新增排产, materialCode: {}, "
                                + "machineCode: {}, targetQty: {}, surplusQty: {}, embryoStock: {}, "
                                + "futurePlanQtyAfterWindow: {}, releaseReason: {}",
                        sku.getMaterialCode(), machineCode, sku.resolveTargetScheduleQty(),
                        Math.max(0, sku.getSurplusQty()),
                        Math.max(0, sku.getEmbryoStock()),
                        Math.max(0, shortageQuotaPlan.getFutureMonthPlanQtyAfterWindow()), releaseReason);
                continue;
            }
            if (!embryoStockEnding && shouldReleaseFirstDayNoPlanContinuousSku(context, sku, shifts, shortageQuotaPlan)) {
                registerReleasedFirstDayNoPlanContinuousMachine(context, machineCode, sku.getMaterialCode());
                log.info("续作SKU当前day1日计划为0，跳过day1续作并释放机台给换活字块/新增排产, "
                                + "materialCode: {}, machineCode: {}, windowPlanQty: {}, quotaRemainingQty: {}, dayPlanSummary: {}",
                        sku.getMaterialCode(), machineCode, sumDailyPlanQty(sku.getDailyPlanQuotaMap()),
                        SkuDailyPlanQuotaUtil.sumRemainingQty(sku.getDailyPlanQuotaMap()),
                        formatDailyPlanQuotaSummary(sku));
                continue;
            }

            // 窗口无计划但仍有续作余量时必须先排完，再沿用既有收尾机台释放链。
            boolean finishWindowNoPlanSurplus =
                    shouldFinishWindowNoPlanContinuousSurplus(context, sku, shortageQuotaPlan);
            if (finishWindowNoPlanSurplus && !embryoStockEnding) {
                applyContinuousWindowNoPlanSurplusStrictTarget(context, sku, shortageQuotaPlan);
            }
            // SKU收尾判定决定是否严格控量：收尾必须按目标量停，非收尾才允许后续补满可用班次。
            boolean sharedEmbryoStockEnding = this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku);
            boolean isEnding = sharedEmbryoStockEnding || finishWindowNoPlanSurplus
                    || endingJudgmentStrategy.isCurrentWindowEnding(context, sku);
            if (shortageQuotaPlan.isForceEndingByNoFuturePlan()) {
                isEnding = true;
                if (!embryoStockEnding) {
                    this.applyContinuousNoFutureEndingStrictTarget(context, sku, shortageQuotaPlan);
                }
            } else if (sku.isStrictNewSpecShortageOnly() && !sharedEmbryoStockEnding) {
                isEnding = false;
            }
            if (shouldSkipSmallEndingSurplusContinuousConsideringEmbryoEnding(context, sku, isEnding)) {
                // 收尾小余量未命中比例豁免且前次首班至T+1夜班累计计划已覆盖前次余量：释放原续作机台给换活字块/新增链路。
                appendSmallEndingSurplusUnscheduledResult(context, sku);
                registerReleasedContinuousMachine(context, machineCode, sku.getMaterialCode(),
                        "收尾小余量且前次首班至T+1夜班累计计划已覆盖前次余量不排产");
                registerTypeBlockReleasedContinuousMachine(context, machineCode, sku.getMaterialCode(),
                        "收尾小余量且前次首班至T+1夜班累计计划已覆盖前次余量不排产");
                context.removePendingSkuFromStructureMap(sku);
                getTargetScheduleQtyResolver().removeActiveEmbryoSku(
                        context, sku, SMALL_ENDING_SURPLUS_UNSCHEDULED_REASON);
                traceSmallEndingSurplusSkip(context, sku, machineCode,
                        resolveContinuousEndingSurplusToleranceQty(context));
                continue;
            }
            sku.setStrictTargetQty(ProductionQuantityPolicy.from(sku, isEnding).isStrictUpperLimit());
            boolean isSingleMachine = continuationGroupMachineCountMap
                    .getOrDefault(buildContinuationGroupKey(sku), 0) == 1;

            // 续作仍有硫化余量时从T日首个可排班次起排，dayN不阻塞；若机台已被占用，则沿用机台真实可用时间。
            Date startTime = resolveContinuousStartTime(context, sku, machine, shifts, isEnding);
            applySingleMachineContinuousTargetRule(context, sku, machine, startTime, shifts,
                    isEnding, isSingleMachine, shortageQuotaPlan);
            // 非收尾续作可以为定点新增物料挤出后续换模窗口；收尾场景不走挤量预留。
            Date specifySwitchStartTime = !isEnding
                    ? tryReserveSpecifySqueezeSwitchStartTime(context, machine, sku, shifts) : null;
            List<LhShiftConfigVO> effectiveShifts = specifySwitchStartTime == null
                    ? shifts : filterShiftsBeforeSwitchStart(shifts, specifySwitchStartTime);
            // 若当前窗口需要为定点新增物料挤出换模时间，只使用切换前的有效班次构造结果。
            LhScheduleResult result = buildScheduleResult(
                    context, machine, sku, startTime, null, effectiveShifts, machineMouldQty, isEnding);
            if (result != null) {
                // 已生效硬约束仅截待提交结果，生产余量和dayN在最终收口按保留量扣除。
                int precisionForceRemovedQty = applyPrecisionForceDownIfNecessary(
                        context, machine, sku, result, shifts);
                if (Objects.nonNull(result.getDailyPlanQty()) && result.getDailyPlanQty() <= 0
                        && !this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku)) {
                    // 强制截断为零后不落入结果集，避免留下“零量但仍占机”的脏结果。
                    // 目标量被下调为0（如胎胚库存为0）或精度强制下机导致无保留计划量时，
                    // 必须补未排原因，禁止“有需求但静默消失”；机台统一由 S4.4 收口释放。
                    this.appendNoRetainedPlanQtyUnscheduledResult(
                            context, sku, precisionForceRemovedQty > 0);
                    if (precisionForceRemovedQty > 0) {
                        log.info("续作SKU因精度计划到期强制下机后无可保留计划量, materialCode: {}, "
                                        + "machineCode: {}, removedQty: {}",
                                sku.getMaterialCode(), machineCode, precisionForceRemovedQty);
                    } else {
                        log.info("续作SKU目标量被下调为0（如胎胚库存为0），无可保留计划量, materialCode: {}, "
                                        + "machineCode: {}, targetQty: {}",
                                sku.getMaterialCode(), machineCode, sku.resolveTargetScheduleQty());
                    }
                    continue;
                }
                result.setScheduleType("01");
                result.setIsChangeMould("0");
                result.setIsTypeBlock("0");
                result.setIsEnd(isEnding ? "1" : "0");
                registerResultSourceSku(context, result, sku);
                context.getScheduleResultList().add(result);
                registerMachineAssignment(context, machineCode, result);
                // 续作已完成当日排产，不应继续参与后续结构优先级判断。
                context.removePendingSkuFromStructureMap(sku);

                // 如果是收尾，更新机台收尾信息；换活字块策略会基于该时间寻找后续衔接SKU。
                if (isEnding && result.getSpecEndTime() != null) {
                    Date actualCompletionTime = resolveActualCompletionTime(context, result);
                    machine.setEnding(true);
                    machine.setEstimatedEndTime(actualCompletionTime);
                    traceContinuousEndingUpdate(context, machine, sku, result, actualCompletionTime);
                } else if (specifySwitchStartTime != null && result.getDailyPlanQty() != null
                        && result.getDailyPlanQty() > 0) {
                    // 非收尾续作让出指定切换起点，后续换活字块/新增按该时刻识别机台已经可切换。
                    machine.setEnding(true);
                    machine.setEstimatedEndTime(specifySwitchStartTime);
                    context.getSpecifyMachineReservedSwitchStartTimeMap().put(machineCode, specifySwitchStartTime);
                    log.info("触发定点机台挤量, machineCode: {}, currentMaterialCode: {}, reservedMaterialCode: {}, switchStartTime: {}",
                            machineCode, sku.getMaterialCode(),
                            context.getSpecifyMachineReservedMaterialMap().get(machineCode),
                            LhScheduleTimeUtil.formatDateTime(specifySwitchStartTime));
                }
                log.debug("续作SKU排产完成, materialCode: {}, 机台: {}, 开始时间: {}, 日计划量: {}, 是否收尾: {}",
                        sku.getMaterialCode(), machineCode,
                        LhScheduleTimeUtil.formatDateTime(startTime), result.getDailyPlanQty(), isEnding);
            } else {
                log.warn("续作SKU未生成有效排程结果, materialCode: {}, 机台: {}, 开始时间: {}, 目标量: {}",
                        sku.getMaterialCode(), machineCode,
                        LhScheduleTimeUtil.formatDateTime(startTime), sku.resolveTargetScheduleQty());
            }
        }
        log.info("续作收尾判定结束, 续作SKU: {}, 当前排程结果数: {}, 待新增SKU: {}",
                context.getContinuousSkuList().size(), context.getScheduleResultList().size(),
                context.getNewSpecSkuList().size());
    }

    /**
     * 单机台续作目标量决策。
     *
     * <p>规则说明：</p>
     * <ul>
     *   <li>单机台收尾：按收尾上调规则处理，确保尾量和胎胚库存口径一致；</li>
     *   <li>单机台非收尾且满排模式：按当前机台真实窗口产能作为目标量；</li>
     *   <li>多机台：保持原多机台分摊/降模规则，不在此处改写目标量；</li>
     *   <li>按需求模式：沿用 S4.3 计算出的需求目标量。</li>
     * </ul>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param machine 机台
     * @param startTime 开产时间
     * @param shifts 排程窗口班次
     * @param isEnding 是否收尾
     * @param isSingleMachine 是否单机台
     * @param shortageQuotaPlan 欠产账本准备结果
     */
    private void applySingleMachineContinuousTargetRule(LhScheduleContext context,
                                                        SkuScheduleDTO sku,
                                                        MachineScheduleDTO machine,
                                                        Date startTime,
                                                        List<LhShiftConfigVO> shifts,
                                                        boolean isEnding,
                                                        boolean isSingleMachine,
                                                        DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (sku == null || machine == null) {
            return;
        }
        int originalTargetQty = sku.resolveTargetScheduleQty();
        int windowCapacityQty = startTime == null ? 0
                : getTargetScheduleQtyResolver().calcMachineAvailableCapacityByStartTime(
                context, sku, machine, null, startTime, shifts, ScheduleTypeEnum.CONTINUOUS.getCode());
        String appliedRule = "沿用原规则";
        boolean embryoStockEndingTargetApplied = getTargetScheduleQtyResolver()
                .applyEmbryoStockEndingTargetQtyIfNecessary(context, sku, "续作目标量决策");
        if (embryoStockEndingTargetApplied) {
            appliedRule = "成型胎胚库存收尾-直接按胎胚库存";
        } else if (context.isHistoricalBeforeMaterialContinuation(sku)) {
            this.applySurplusEndingStrictTarget(context, sku, "历史前料按实机数量单位优先收尾");
            appliedRule = "历史前料余量按实机单位归整收尾";
        } else if (isSingleMachine && isEnding
                && shortageQuotaPlan != null && shortageQuotaPlan.isForceEndingByNoFuturePlan()) {
            appliedRule = "窗口及月底无计划收尾严格控量";
        } else if (isSingleMachine && isEnding
                && this.isPreviousAlternateSourceSku(context, sku)) {
            this.applySurplusEndingStrictTarget(context, sku, "前日交替余量归整后严格目标");
            appliedRule = "前日交替余量归整后严格控量";
        } else if (isSingleMachine && isEnding) {
            getTargetScheduleQtyResolver().upsizeEndingTargetQty(context, sku);
            appliedRule = getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku)
                    ? "单机台收尾共用胎胚仅按余量" : "单机台收尾MAX(余量,胎胚库存)";
        } else if (isSingleMachine && sku.isStrictNewSpecShortageOnly()) {
            appliedRule = "窗口无计划仅补本月欠产";
        } else if (isSingleMachine && getTargetScheduleQtyResolver().isFullCapacityMode(context)) {
            // 单机窗口产能仅决定本机目标，不能压低同SKU历史承接及其他机台共享的真实余量预算。
            // 下限入口同时恢复跨月清零账本，严格目标仍沿原控量规则处理。
            this.getTargetScheduleQtyResolver().applyContinuationTargetFloor(
                    context, sku, windowCapacityQty, "续作单机台满排窗口目标");
            appliedRule = "单机台非收尾满排窗口";
        } else if (!isSingleMachine) {
            appliedRule = "多机台沿用原规则";
        } else if (!getTargetScheduleQtyResolver().isFullCapacityMode(context)) {
            appliedRule = "按需求模式沿用原规则";
        }
        log.info("S4.4续作目标量决策, scene: continuous, materialCode: {}, machineCode: {}, isSingleMachine: {}, "
                        + "isEnding: {}, surplusQty: {}, embryoStock: {}, originalTargetQty: {}, windowCapacityQty: {}, "
                        + "adoptedTargetQty: {}, rule: {}",
                sku.getMaterialCode(), machine.getMachineCode(), isSingleMachine, isEnding,
                Math.max(0, sku.getSurplusQty()), Math.max(0, sku.getEmbryoStock()), originalTargetQty,
                windowCapacityQty, sku.resolveTargetScheduleQty(), appliedRule);
    }

     /**
     * 解析续作起排时间。
     * <p>续作仍有硫化余量时从T日首个可排班次起排，dayN不阻塞；
     * 沿用原有强制重排口径，不受机台前批次预计结束时间推迟。</p>
     */
    private Date resolveContinuousStartTime(LhScheduleContext context,
                                            SkuScheduleDTO sku,
                                            MachineScheduleDTO machine,
                                            List<LhShiftConfigVO> shifts,
                                            boolean isEnding) {
        return resolveFirstPositiveDailyPlanStartTime(context, sku, shifts, isEnding);
    }

    /**
     * 按运行态机台编码查找续作 SKU。
     *
     * @param context 排程上下文
     * @param machineCode 运行态机台编码
     * @return 对应续作 SKU；不存在时返回 null
     */
    private SkuScheduleDTO resolveContinuousSkuByMachineCode(LhScheduleContext context, String machineCode) {
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            return null;
        }
        for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
            if (Objects.nonNull(sku) && StringUtils.equals(machineCode, sku.getContinuousMachineCode())) {
                return sku;
            }
        }
        return null;
    }

    /**
     * 解析续作起排班次。
     * <p>续作不需要换模/换活字块；只要仍有硫化余量，从T日第一个可排班次开始排产，
     * 月计划dayN不作为续作是否可在T日继续生产的限制。</p>
     * <p>dayN仍用于加机台、降模减机台、节奏判断、提前生产判断、新增排产最早上机判断等逻辑，
     * 但不阻塞续作机台继续生产。排产量由硫化余量控制，不能用运行态剩余额度扣完后的结果跳过T日班次。</p>
     * <p>续作排产仍需扣除清洗、停机、维修、精度、换活字块等不可生产时段，
     * 并遵守收尾目标量、班产、日标准产量修正等现有规则。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shifts 排程窗口班次
     * @param isEnding 是否收尾
     * @return T日首个可排班次开始时间；硫化余量为0时回退到首个有原始日计划的班次
     */
    private Date resolveFirstPositiveDailyPlanStartTime(LhScheduleContext context,
                                                        SkuScheduleDTO sku,
                                                        List<LhShiftConfigVO> shifts,
                                                        boolean isEnding) {
        Date defaultStartTime = CollectionUtils.isEmpty(shifts) ? new Date() : shifts.get(0).getShiftStartDateTime();
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap()) || CollectionUtils.isEmpty(shifts)) {
            return defaultStartTime;
        }
        // 续作SKU只要仍有硫化余量，从T日第一个可排班次开始排产，dayN不阻塞续作机台继续生产。
        // dayN仍可用于加机台、降模减机台、节奏判断等逻辑，但不限制续作起排日期。
        if (Math.max(0, sku.getSurplusQty()) > 0) {
            log.info("续作仍有硫化余量，从T日首个可排班次开始排产, materialCode: {}, machineCode: {}, "
                            + "surplusQty: {}, isEnding: {}, dayN: {}",
                    sku.getMaterialCode(), sku.getContinuousMachineCode(),
                    Math.max(0, sku.getSurplusQty()), isEnding, formatDailyPlanQuotaSummary(sku));
            return defaultStartTime;
        }
        if (hasFirstWindowDateDailyPlan(context, sku, shifts)) {
            return defaultStartTime;
        }
        Set<LocalDate> positivePlanDateSet = resolvePositiveDailyPlanDateSet(context, sku);
        for (LhShiftConfigVO shift : shifts) {
            LocalDate workDate = resolveShiftWorkDate(shift);
            if (workDate != null && positivePlanDateSet.contains(workDate)) {
                log.info("续作按原始dayN定位起排班次, materialCode: {}, machineCode: {}, isEnding: {}, "
                                + "startWorkDate: {}, startTime: {}, dayN: {}",
                        sku.getMaterialCode(), sku.getContinuousMachineCode(), isEnding, workDate,
                        LhScheduleTimeUtil.formatDateTime(shift.getShiftStartDateTime()),
                        formatDailyPlanQuotaSummary(sku));
                return shift.getShiftStartDateTime();
            }
        }
        return defaultStartTime;
    }

    /**
     * 判断窗口首日是否配置了日计划。
     *
     * @param sku 续作SKU
     * @param shifts 排程窗口班次
     * @return true-首日有日计划
     */
    private boolean hasFirstWindowDateDailyPlan(LhScheduleContext context,
                                                SkuScheduleDTO sku,
                                                List<LhShiftConfigVO> shifts) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap()) || CollectionUtils.isEmpty(shifts)) {
            return false;
        }
        LocalDate firstWindowDate = resolveShiftWorkDate(shifts.get(0));
        if (firstWindowDate == null) {
            return false;
        }
        return resolveContinuationDayPlanQtyByDate(context, sku, firstWindowDate) > 0;
    }

    /**
     * 判断续作首个有计划日是否晚于排程窗口首日。
     *
     * @param sku 续作SKU
     * @param shifts 排程窗口班次
     * @return true-首日无计划，后续日期才有计划
     */
    private boolean isFirstPositiveDailyPlanLaterThanWindowFirstDate(LhScheduleContext context,
                                                                     SkuScheduleDTO sku,
                                                                     List<LhShiftConfigVO> shifts) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap()) || CollectionUtils.isEmpty(shifts)) {
            return false;
        }
        LocalDate firstWindowDate = resolveShiftWorkDate(shifts.get(0));
        if (firstWindowDate == null) {
            return false;
        }
        Set<LocalDate> positivePlanDateSet = resolvePositiveDailyPlanDateSet(context, sku);
        for (LhShiftConfigVO shift : shifts) {
            LocalDate workDate = resolveShiftWorkDate(shift);
            if (workDate != null && positivePlanDateSet.contains(workDate)) {
                return workDate.isAfter(firstWindowDate);
            }
        }
        return false;
    }

    /**
     * 判断首日无计划但后续仍有计划的续作SKU是否应释放原机台。
     * <p>续作SKU只要仍有硫化余量，就从T日第一个可排班次开始排产，始终保留续作身份，
     * 不因day1日计划为0而释放原续作机台或等待后续有计划量的日期再起排。</p>
     * <p>dayN仍用于加机台、降模减机台、节奏判断等逻辑，但不阻塞续作机台继续生产。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shifts 排程窗口班次
     * @param shortageQuotaPlan 欠产账本准备结果
     * @return 始终返回false，续作仍有硫化余量时保留续作身份
     */
    private boolean shouldReleaseFirstDayNoPlanContinuousSku(LhScheduleContext context,
                                                             SkuScheduleDTO sku,
                                                             List<LhShiftConfigVO> shifts,
                                                             DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (sku == null || CollectionUtils.isEmpty(shifts)
                || Math.max(0, shortageQuotaPlan == null ? sku.getMonthlyHistoryShortageQty()
                : shortageQuotaPlan.getHistoryShortageQty()) > 0) {
            return false;
        }
        if (isFirstWindowDateNoDailyPlan(context, sku, shifts)
                && isFirstPositiveDailyPlanLaterThanWindowFirstDate(context, sku, shifts)) {
            log.info("续作首日无计划但后续仍有正日计划，保留续作身份, materialCode: {}, continuousMachineCode: {}, dayN: {}",
                    sku.getMaterialCode(), sku.getContinuousMachineCode(), formatDailyPlanQuotaSummary(sku));
            return false;
        }
        return false;
    }

    /**
     * 续作窗口及月底均无日计划时，按硫化余量严格控制收尾目标。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     */
    private void applyContinuousNoFutureEndingStrictTarget(LhScheduleContext context,
                                                           SkuScheduleDTO sku,
                                                           DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (sku == null || shortageQuotaPlan == null || !shortageQuotaPlan.isForceEndingByNoFuturePlan()) {
            return;
        }
        // 窗口及月底均无计划时已明确进入收尾清量，统一收尾标签必须同步到后续日计划扣账链路。
        String originalSkuTag = sku.getSkuTag();
        sku.setSkuTag(SkuTagEnum.ENDING.getCode());
        if (sku.getEndingDaysRemaining() <= 0) {
            sku.setEndingDaysRemaining(1);
        }
        int strictTargetQty = this.applySurplusEndingStrictTarget(
                context, sku, "续作窗口及月底无计划严格收尾目标");
        log.info("续作窗口及月底均无日计划，按硫化余量严格控量并同步收尾状态, materialCode: {}, "
                        + "surplusQty: {}, historyShortageQty: {}, originalSkuTag: {}, endingSkuTag: {}, "
                        + "endingDaysRemaining: {}, strictTargetQty: {}",
                sku.getMaterialCode(), Math.max(0, sku.getSurplusQty()),
                Math.max(0, shortageQuotaPlan.getHistoryShortageQty()), originalSkuTag, sku.getSkuTag(),
                sku.getEndingDaysRemaining(), strictTargetQty);
    }

    /**
     * 将余量按既有模数规则归整后，统一设置严格目标、生产账本和窗口额度。
     * 历史前料与普通续作共用数量入口，普通双模奇数余量只在总目标处加一。
     *
     * @param context 排程上下文
     * @param sku 当前续作SKU
     * @param reason 目标量收敛原因
     * @return 归整后的严格目标量
     */
    private int applySurplusEndingStrictTarget(LhScheduleContext context,
                                               SkuScheduleDTO sku,
                                               String reason) {
        int strictTargetQty = this.getTargetScheduleQtyResolver().resolveContinuationSurplusTargetQty(context, sku);
        return this.applySurplusEndingStrictTarget(context, sku, strictTargetQty, reason);
    }

    /**
     * 将整组已归整目标同步到来源副本、生产账本和窗口额度。
     *
     * @param context 排程上下文
     * @param sku 当前续作来源
     * @param strictTargetQty 按实际物理分配单位确定的整组目标
     * @param reason 目标量收敛原因
     * @return 同步后的严格目标量
     */
    private int applySurplusEndingStrictTarget(LhScheduleContext context, SkuScheduleDTO sku,
            int strictTargetQty, String reason) {
        sku.setCuringSurplusEnding(true);
        sku.setStrictTargetQty(true);
        int remainingQty = this.getTargetScheduleQtyResolver().applyProductionTargetState(
                context, sku, strictTargetQty, reason);
        sku.setWindowPlanQty(strictTargetQty);
        // 跨日和来源副本重复同步时只能继承真实剩余，不能把已经消费的数量补回窗口额度。
        sku.setWindowRemainingPlanQty(remainingQty);
        return strictTargetQty;
    }

    /**
     * 判断当前续作是否为前日交替的原物料。
     *
     * @param context 排程上下文
     * @param sku 当前续作SKU
     * @return 命中当前机台、物料和状态的前日交替事件时返回true
     */
    private boolean isPreviousAlternateSourceSku(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getContinuousMachineCode())) {
            return false;
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                .get(sku.getContinuousMachineCode());
        return Objects.nonNull(event)
                && StringUtils.equals(event.getMaterialCode(), sku.getMaterialCode())
                && StringUtils.equals(event.getProductStatus(), sku.getProductStatus());
    }

    /**
     * 判断排程窗口首个业务日是否无原始日计划。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shifts 排程窗口班次
     * @return true-首日无原始日计划
     */
    private boolean isFirstWindowDateNoDailyPlan(LhScheduleContext context,
                                                 SkuScheduleDTO sku,
                                                 List<LhShiftConfigVO> shifts) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap()) || CollectionUtils.isEmpty(shifts)) {
            return false;
        }
        LocalDate firstWindowDate = resolveShiftWorkDate(shifts.get(0));
        if (firstWindowDate == null) {
            return false;
        }
        return resolveContinuationDayPlanQtyByDate(context, sku, firstWindowDate) <= 0;
    }

    /**
     * 解析续作SKU窗口内仍有原始日计划的业务日期集合。
     * <p>优先读取月计划原始 dayN，运行态账本只作为缺省回退，避免 T 日完成量扣减后误跳起排日。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @return 有原始日计划的业务日期集合
     */
    private Set<LocalDate> resolvePositiveDailyPlanDateSet(LhScheduleContext context, SkuScheduleDTO sku) {
        Set<LocalDate> positivePlanDateSet = new LinkedHashSet<LocalDate>(4);
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return positivePlanDateSet;
        }
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sku.getDailyPlanQuotaMap().entrySet()) {
            if (resolveContinuationDayPlanQtyByDate(context, sku, entry.getKey()) > 0) {
                positivePlanDateSet.add(entry.getKey());
            }
        }
        return positivePlanDateSet;
    }

    /**
     * 解析班次业务日期。
     *
     * @param shift 班次配置
     * @return 业务日期；班次为空时返回null
     */
    private LocalDate resolveShiftWorkDate(LhShiftConfigVO shift) {
        return capacitySupport.resolveShiftWorkDate(shift);
    }

    @Override
    public void allocateShiftPlanQty(LhScheduleContext context) {
        log.info("续作排产 - 班次计划量分配");

        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());

        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!CONTINUOUS_SCHEDULE_TYPE.equals(result.getScheduleType())
                    && !"1".equals(result.getIsTypeBlock())) {
                continue;
            }
            if (context.getSharedEmbryoStockEndingMachineQuotaMap().containsKey(result)
                    || context.getContinuationSurplusEndingAllocatedResults().contains(result)) {
                // 最终守恒分摊已接管本组；任何再次进入通用分摊入口的调用只能保留已提交时间轴。
                continue;
            }
            int beforeRedistributeQty = ShiftFieldUtil.resolveScheduledQty(result);
            // 重新按班次分配（夜->早->中顺序按可用量分配）
            redistributeShiftQty(context, result, shifts);
            syncTypeBlockProductionLedgerAfterRedistribute(context, result, beforeRedistributeQty);
        }
    }

    @Override
    public void adjustEmbryoStock(LhScheduleContext context) {
        log.info("续作排产 - 胎胚库存调整");
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());

        // 按来源SKU汇总多机台排产量，再统一做库存裁剪，避免同物料多条SKU互相串量。
        Map<SkuScheduleDTO, Integer> skuTotalPlanMap = new IdentityHashMap<SkuScheduleDTO, Integer>(16);
        Map<SkuScheduleDTO, List<LhScheduleResult>> skuResultMap = new IdentityHashMap<SkuScheduleDTO, List<LhScheduleResult>>(16);
        List<SkuScheduleDTO> skuOrder = new ArrayList<>(16);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            if (result.getEmbryoCode() == null) {
                continue;
            }
            SkuScheduleDTO sku = resolveResultSourceSku(context, result);
            if (sku == null || sku.getEmbryoStock() < 0) {
                continue;
            }
            int planQty = ShiftFieldUtil.resolveScheduledQty(result);
            if (!skuResultMap.containsKey(sku)) {
                skuResultMap.put(sku, new ArrayList<LhScheduleResult>());
                skuOrder.add(sku);
            }
            skuTotalPlanMap.merge(sku, planQty, Integer::sum);
            skuResultMap.get(sku).add(result);
        }
        // 按汇总计划量统一裁剪同来源SKU的所有结果
        for (SkuScheduleDTO sku : skuOrder) {
            int totalPlan = skuTotalPlanMap.getOrDefault(sku, 0);
            if (totalPlan <= 0 || totalPlan <= sku.getEmbryoStock()) {
                continue;
            }
            List<LhScheduleResult> skuResults = skuResultMap.get(sku);
            if (shouldKeepFormalContinuousFullCapacity(sku, skuResults)) {
                log.info("正式续作跳过胎胚库存后置裁减, materialCode: {}, totalPlan: {}, embryoStock: {}",
                        sku.getMaterialCode(), totalPlan, sku.getEmbryoStock());
                continue;
            }
            // 库存不足时按来源SKU整体裁剪，避免逐条逐班取整导致总量丢失。
            ShiftFieldUtil.scaleGroupedShiftPlanQty(skuResults, shifts, sku.getEmbryoStock());
            for (LhScheduleResult result : skuResults) {
                refreshResultSummary(context, result, shifts);
            }
        }
        refreshContinuousEndingFlagByResult(context);
    }

    /**
     * 正式续作在非试制场景下保留满班补齐结果，不做胎胚库存后置裁减。
     *
     * @param sku 来源SKU
     * @param skuResults 该SKU对应的续作结果
     * @return true-保留满班结果，不做库存裁减
     */
    private boolean shouldKeepFormalContinuousFullCapacity(SkuScheduleDTO sku, List<LhScheduleResult> skuResults) {
        if (sku == null || CollectionUtils.isEmpty(skuResults)) {
            return false;
        }
        boolean endingResult = skuResults.stream().anyMatch(result -> result != null && "1".equals(result.getIsEnd()));
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sku, endingResult);
        if (policy.isStrictUpperLimit() && !policy.isEnding()) {
            return false;
        }
        return true;
    }

    /**
     * 在现有降模阶段优先登记胎胚收尾，再处理普通余量及非收尾降模，保留固定状态链顺序。
     *
     * @param context 本批份额、原机结果及资源上下文
     */
    @Override
    public void scheduleReduceMould(LhScheduleContext context) {
        log.info("续作排产 - 前置降模决策");
        context.getContinuationRemainderFinishGroups().clear();
        context.getContinuationTimedReductionSkus().clear();
        context.getTimedMachineOffRequests().clear();
        context.getTimedMachineOffDecisionMap().clear();
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());

        // 按来源SKU分组找出同SKU多机台情况，避免同物料多条SKU共享目标量。
        Map<String, List<LhScheduleResult>> skuResultMap = new LinkedHashMap<String, List<LhScheduleResult>>(16);
        Map<String, SkuScheduleDTO> sourceSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(16);
        List<String> skuOrder = new ArrayList<>(16);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            SkuScheduleDTO sourceSku = resolveResultSourceSku(context, result);
            if (sourceSku == null) {
                continue;
            }
            String groupKey = this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sourceSku)
                    ? MonthPlanDateResolver.buildMaterialStatusKey(sourceSku.getMaterialCode(), sourceSku.getProductStatus())
                    : this.buildReduceMouldGroupKey(result, sourceSku);
            if (!skuResultMap.containsKey(groupKey)) {
                skuResultMap.put(groupKey, new ArrayList<LhScheduleResult>());
                sourceSkuMap.put(groupKey, sourceSku);
                skuOrder.add(groupKey);
            }
            skuResultMap.get(groupKey).add(result);
        }

        // 必须在任何收尾分组改写目标或原机排量之前，按原需求和原机基线冻结资格。
        this.freezeStructureEndingContinuations(context, shifts);
        Set<String> structureEndingGroups = new HashSet<>();
        // 已按历史交接完成逐日降模的组，只复核该组已有的指定机请求。
        Map<String, Boolean> designatedOnlyByGroup = new LinkedHashMap<>();
        for (String groupKey : skuOrder) {
            SkuScheduleDTO sourceSku = sourceSkuMap.get(groupKey);
            List<LhScheduleResult> skuResults = skuResultMap.get(groupKey);
            StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy
                    .state(context, sourceSku);
            if (structureEnding != null) {
                String key = MonthPlanDateResolver.buildMaterialStatusKey(
                        sourceSku.getMaterialCode(), sourceSku.getProductStatus());
                if (structureEndingGroups.add(key)) {
                    this.prepareStructureEndingContinuationGroup(context, structureEnding);
                }
                continue;
            }
            // 依据冻结身份优先登记胎胚类型，零份额或本窗不足也不回退普通余量及月计划降模。
            if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sourceSku)) {
                this.prepareEmbryoFinishGroup(context, sourceSku, skuResults);
                continue;
            }
            boolean alternateBefore = this.hasOnlineAlternateBeforeRemainder(context, sourceSku, skuResults);
            if (alternateBefore && this.prepareRemainderFinishGroup(context, sourceSku, skuResults, shifts, true)) {
                if (context.getContinuationTimedReductionSkus().contains(sourceSku)
                        && this.isOrdinaryTimedReleaseGroup(context, sourceSku)) {
                    designatedOnlyByGroup.put(groupKey, true);
                }
                continue;
            }
            // 初排整组可清量不代表按逐日机台节奏仍可清量，先冻结受约束的降模选择。
            Map<LocalDate, ContinuationDayReduction> timedReductionPlan =
                    alternateBefore ? this.buildMonthlyReductionPlan(context, sourceSku, skuResults, shifts,
                            this.groupShiftsByWorkDate(shifts), true)
                            : this.resolveTimedReductionBeforeEnding(context, sourceSku, skuResults, shifts);
            // 单机及受约束容量足够的组继续沿用原余量节点，已冻结时间下机的组不得重新进入。
            if (this.isContinuationRemainderFinish(context, sourceSku, skuResults)) {
                this.prepareRemainderFinishGroup(context, sourceSku, skuResults, shifts);
                continue;
            }
            if (this.isOrdinaryTimedReleaseGroup(context, sourceSku)) {
                designatedOnlyByGroup.put(groupKey, false);
            }
            if (skuResults.size() <= 1 && timedReductionPlan.isEmpty()) {
                continue;
            }

            applyMultiMachineEndingTargetRule(context, sourceSku, skuResults);
            log.info("续作同SKU多机台识别, materialCode: {}, 机台列表: {}, 是否多机台: {}",
                    sourceSku.getMaterialCode(), joinMachineCodes(skuResults), true);
            // 多机台续作必须先抬高SKU目标量下限：满排模式下S4.3可能把目标量初始化为单台机台窗口产能，
            // 多机台共用该目标量会在账本裁剪阶段把应保留的机台误裁为0（如 3302000467/3302001761/3302001508）。
            // 收尾SKU（共用胎胚）按下限口径仅取硫化余量，非收尾按窗口剩余日计划与保留机台合计产能取大。
            raiseMultiMachineContinuationTargetFloor(context, sourceSku, skuResults, shifts);
            // 降模排序规则只在当前续作 SKU 分组内生效，提前记录启用条件和清洗候选，便于对账最终下机顺序。
            logContinuationReduceSortRule(context, sourceSku, skuResults);
            // 目标机台数由初始化统一Map提供；仅T-1与T目标持平时保留T日MES原续作机台，不改写Map。
            // 收尾单机快捷分支只在统一Map明确目标不超过1台时命中，实际产能仍负责校验该机台能排多少量。
            if (timedReductionPlan.isEmpty()
                    && reduceEndingContinuationToSingleMachineWhenCovered(context, sourceSku, skuResults, shifts)) {
                continue;
            }
            this.reduceContinuationMachinesByWorkDate(context, sourceSku, skuResults, shifts, timedReductionPlan);
            capStrictEndingContinuationGroupToTarget(context, sourceSku, skuResults, shifts);
        }
        // 降模、补满等后置处理可能再次改变中班计划量，最终扣账前统一按续作日标准公式收敛。
        applyDailyStandardPlanQtyToContinuousResults(context, shifts);
        // 日标准产量公式可能把收尾残班向上补足，扣账前必须复用严格收尾目标再次收口。
        capStrictEndingContinuationGroupsToTarget(
                context, sourceSkuMap, skuResultMap, skuOrder, shifts);
        // 日标准和严格收口可能触碰零量保机班次，保机判断前再次恢复停产保机零量和降模释放边界。
        enforceContinuousStopHoldAndReleaseBoundaries(context, shifts);
        // 普通续作的日标准与严格目标先稳定，后续同物料多状态专用链才作为保机判断前的最后数量修改器。
        this.applyDailyStandardPlanQtyToContinuousResults(context, shifts);
        this.capStrictEndingContinuationGroupsToTarget(
                context, sourceSkuMap, skuResultMap, skuOrder, shifts);
        this.finalizeZeroPlanContinuousResults(context);
        /*
         * 同物料正规切试制/量试是续作结果的最终数量修改器。命中后不再执行任何会改变
         * 班次量的普通后处理，避免正规4条、X/T连续时间轴和恢复班次被二次补量或回裁。
         */
        Set<String> sameMaterialStatusFormalSkuKeySet = new LinkedHashSet<String>(4);
        this.applySameMaterialMultiStatusContinuationSwitch(
                context, shifts, sameMaterialStatusFormalSkuKeySet);
        /*
         * 同物料切换是续作最后一个普通数量修改器。正式扣账前按首次换胶囊记录的精确上限
         * 再做一次幂等收口，只撤销后置逻辑补回的损失量，不执行新的换胶囊判断或二次扣量。
         */
        this.enforceRecordedCapsuleReplacementCapacityLimits(context, shifts);
        /*
         * 共用胎胚多机台收尾均衡：
         * 1. 已独立分配的共用胎胚收尾及SKU余量收尾全部排除；其余候选保持旧均衡边界，
         *    后续独立节点服务是本次余量收尾唯一数量计算入口；
         * 2. 跨物料互转通过 TargetScheduleQtyResolver.reallocateEmbryoStockSkuQuota 把互转量
         *    重新归属到接收方SKU内部额度，组级胎胚库存账本仍按互转后的结果全量扣减；
         * 3. 按时间下机后延补量登记到 sharedEmbryoEndingStaggerAllowedOverQtyMap，供严格收口
         *    和账本裁剪放行，避免补量被SKU普通额度回裁；
         * 4. 同物料多机台优先于共用胎胚组，共用胎胚组按机台数降序、胎胚编码升序；
         * 5. 续作停产保机机台仍参与均衡，续作停产保机占用边界由既有主链统一维护；
         * 6. 只做模拟换模计数和过程日志，不预占真实换模次数，后续换活字块和新增排产仍通过主链登记。
         */
        this.embryoEndingBalanceStrategy.balanceSharedEmbryoEnding(context, shifts);
        // 均衡后按“严格目标量+允许超量”口径做最终收口，只回裁真实超量，不回裁均衡豁免量。
        this.capStrictEndingContinuationGroupsToTarget(
                context, sourceSkuMap, skuResultMap, skuOrder, shifts);
        /*
         * 前置登记仅喷砂的强制下机事实；新余量计算将该边界转换为硬产能上限，
         * 最终统一扣账只消费边界内的真实生产量。
         */
        cleaningScheduleService.cancelUnreachedReplacements(context);
        this.applyOnlySandBlastContinuationRelease(context, shifts);
        // 达到连续两班禁产阈值的故障续作必须先退出旧机台，再由后续历史复用和正常候选池承接。
        this.applyTemporaryFaultContinuationRelease(context, shifts);
        Map<LhScheduleResult, TimedMachineOffRequest> requests = new IdentityHashMap<>();
        for (TimedMachineOffRequest request : context.getTimedMachineOffRequests()) {
            request.getProfile().getOriginals().forEach(row -> requests.put(row, request));
        }
        for (Map.Entry<String, Boolean> group : designatedOnlyByGroup.entrySet()) {
            SkuScheduleDTO sku = sourceSkuMap.get(group.getKey());
            if (!sameMaterialStatusFormalSkuKeySet.contains(this.buildNormalizedMaterialStatusKey(sku))) {
                this.prepareEarlyTimedRelease(context, sku, skuResultMap.get(group.getKey()), shifts,
                        requests, group.getValue());
            }
        }
        // 既有降模、收尾及强制处置沿用原释放；无安排的普通续作仅登记补充事件，正式时间决策后执行。
        this.applyPreviousAlternateRelease(context, shifts);
        context.setContinuationFinishLockedFormalSkuKeys(sameMaterialStatusFormalSkuKeySet);
    }

    /**
     * 两类收尾计算完成后统一扣账、复核公共事实并发布释放，供维护及历史交替正式消费。
     *
     * @param context 排程上下文
     */
    @Override
    public void finalizeContinuousProduction(LhScheduleContext context) {
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        // 两类下机决定完成后沿原规则补充释放；联合承接预演只修改隔离状态，退出后恢复全部数量和资源。
        this.applySupplementalPreviousAlternateRelease(context, shifts);
        // 全部续作准备、裁量及按时间下机已经完成；先确定强制精度再进入唯一扣账入口。
        this.equipmentPlanScheduleService.prepareBeforeContinuousCommit(context);
        this.enforcePrecisionBeforeCommit(context, shifts);
        // 时间负荷预演保持原分配；正式时间决定已冻结后才允许历史机台之间做守恒匹配。
        this.matchRemainderFinishHistory(context, shifts);
        // 最终账本同步是本阶段唯一一次扣账；其内部若按中心账本回裁，后续只重新汇总元数据，不再改班次量。
        this.syncContinuousDailyPlanQuota(context, shifts);
        sharedEmbryoEndingScheduleService.refreshCommonFinishFacts(context);
        /*
         * 最终账本同步仍可能把原本有量的续作结果完整回裁为0，并由汇总逻辑清空specEndTime。
         * 必须在该最后数量修改器之后再次复用统一零结果收口：停产保机结果继续保留资源占用，
         * 其他零量续作结果移除并回写未排，避免零量结果进入S4.6触发完工时间缺失校验。
         */
        this.finalizeZeroPlanContinuousResults(context);
        removeCoveredZeroPlanContinuousUnscheduledResults(context);
        // 结果数量已经稳定，后续只允许同步标记、展示库存和机台状态，不得再改班次量。
        refreshContinuousEndingFlagByResult(context);
        // 最终扣账汇总会按最后生产时刻重算SPEC_END_TIME；仅喷砂结果必须恢复为实际下机时刻。
        this.restoreOnlySandBlastResultReleaseBoundary(context);
        this.restoreTemporaryFaultResultReleaseBoundary(context);
        cleaningScheduleService.cancelUnreachedReplacements(context);
        retainMultiMachineEmbryoStock(context);
        syncMachineStateAfterContinuousAdjust(context);
        // 冻结零份额且最终无生产的历史前料，按真实占用确认退出后再统一发布，避免被公共未完成状态锁空。
        sharedEmbryoEndingScheduleService.confirmZeroQuotaHistoricalReleases(context);
        this.publishSharedEmbryoEndingMachineRelease(context);
        // 零量生产行已清理，但06:00释放事件必须继续交给历史复用。
        this.publishZeroQuantityRemainderReleases(context);
        // 最后统一回写，防止零结果归零及初始MES快照覆盖历史交替释放时刻。
        this.restorePreviousAlternateReleasedState(context);
        // 按时间下机事实最后发布，零量清理和机台初始化快照不能将其恢复成旧释放时间。
        this.timedMachineOffShiftService.publishReleasedState(context);
        this.publishPrecisionForceReleases(context);
        sharedEmbryoEndingScheduleService.refreshCommonFinishFacts(context);
        this.publishSharedEmbryoEndingMachineRelease(context);
        this.appendContinuousCompensationSkuList(context, context.getContinuationFinishLockedFormalSkuKeys());
        // 续作阶段全部处理完成后，再按剩余新增待排SKU统一收口结构视图，供S4.5排序使用。
        context.rebuildStructureSkuMapFromPending(context.getNewSpecSkuList());
    }

    /**
     * 在正式时间下机决定冻结之后匹配历史收尾机台，负荷预演及已扣账阶段保持原结果。
     *
     * @param context 尚未消费续作账本的正式上下文
     * @param shifts 真实窗口班次
     */
    private void matchRemainderFinishHistory(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context.isTimedMachineOffLoadPreview() || context.isTimedMachineOffHandoffPreview()
                || context.isPreviousAlternateGroupPreview()
                || context.isContinuousDailyQuotaSynced()) {
            return;
        }
        Map<String, LhMouldChangePlan> confirmedHistories = new LinkedHashMap<>();
        for (ContinuationRemainderFinishGroup group : context.getContinuationRemainderFinishGroups()) {
            if (this.canMatchRemainderFinishHistory(context, group)) {
                this.matchRemainderFinishHistoryGroup(context, group, shifts, confirmedHistories);
            }
        }
    }

    /**
     * 排除时间下机请求、已确认决定以及设备最终化已改变数量的组，禁止覆盖这些既定事实。
     *
     * @param context 正式续作状态
     * @param group 节点计算完毕的收尾组
     * @return 当前结果仍完整对应原节点方案时返回 true
     */
    private boolean canMatchRemainderFinishHistory(LhScheduleContext context, ContinuationRemainderFinishGroup group) {
        if (StructureEndingContinuationPolicy.state(context, group.getSourceSku()) != null
                || CollectionUtils.isEmpty(group.getMachineProfiles()) || Objects.isNull(group
                        .getOriginalMachineFinishPlan())
                || group.getOriginalMachineFinishPlan().getRemainingQty() > 0) {
            return false;
        }
        return group.getOriginalResults().stream().allMatch(result -> {
            ContinuationEndingAllocationSnapshot snapshot =
                    context.getContinuationSurplusEndingSnapshotMap().get(result);
            return !context.hasTimedMachineOffRequest(result)
                    && !context.getTimedMachineOffDecisionMap().containsKey(result)
                    && context.getScheduleResultList().contains(result)
                    && Objects.nonNull(snapshot)
                    && java.util.Arrays.equals(snapshot.getShiftQuantities(), context.getScheduleWindowShifts().stream()
                    .mapToInt(shift -> this.resolveShiftPlanQty(result, shift.getShiftIndex())).toArray());
        });
    }

    /**
     * 以原节点方案生成完整匹配，隔离复核前料守恒及设备事实后提交；后料按最终释放正式承接。
     *
     * @param context 时间下机已完成的正式上下文
     * @param group 已计算数量及真实容量画像的组
     * @param shifts 真实窗口班次
     * @param confirmedHistories 本轮已通过的其他组关系，仅用于前料匹配诊断
     */
    private void matchRemainderFinishHistoryGroup(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts,
            Map<String, LhMouldChangePlan> confirmedHistories) {
        ContinuationFinishScheduleResult candidate = BeanUtil.copyProperties(
                group.getOriginalMachineFinishPlan(), ContinuationFinishScheduleResult.class);
        new ContinuationFinishPlanMatcher().match(context, group.getSourceSku(), group.getMachineProfiles(),
                shifts, group.getStopHoldResults(), candidate);
        Map<String, LhMouldChangePlan> changedHistories = new LinkedHashMap<>();
        for (int machine = 0; machine < group.getMachineProfiles().size(); machine++) {
            if (candidate.getMachinePlans().get(machine).getPlanQty()
                    != group.getOriginalMachineFinishPlan().getMachinePlans().get(machine).getPlanQty()) {
                group.getMachineProfiles().get(machine).getOriginals().forEach(result -> changedHistories.put(
                        result.getLhMachineCode(), context.getPreviousAlternateMachineOrder()
                                .uniquePlan(result.getLhMachineCode(), group.getSourceSku().getMaterialCode())));
            }
        }
        if (changedHistories.isEmpty()) {
            return;
        }
        int[] quantities = candidate.getMachinePlans().stream().mapToInt(ContinuationMachineFinishPlan::getPlanQty)
                .toArray();
        Map<String, LhMouldChangePlan> requiredHistories = new LinkedHashMap<>(confirmedHistories);
        requiredHistories.putAll(changedHistories);
        boolean accepted = continuationHistoryFinishMatchService.validate(context, requiredHistories,
                () -> this.commitRemainderFinishHistoryCandidate(context, group, shifts, candidate, quantities),
                () -> {
                    this.finalizeContinuousProduction(context);
                    equipmentPlanScheduleService.reviewConfirmedEndings(context);
                    StructureSwitchCandidateScope.freeze(context);
                    // 最终化若因设备约束或账本回裁改变候选，不能将不再守恒的方案交给后料验证。
                    return this.canMatchRemainderFinishHistory(context, group);
                });
        if (accepted && !this.commitRemainderFinishHistoryCandidate(context, group, shifts, candidate, quantities)) {
            throw new IllegalStateException("余量收尾历史匹配正式提交与隔离复核不一致");
        }
        if (accepted) {
            confirmedHistories.putAll(changedHistories);
        }
    }

    /**
     * 统一提交候选数量及释放快照，使隔离承接与正式后料读取相同物理边界。
     *
     * @param context 待提交的隔离或正式上下文
     * @param group 原收尾组及容量画像
     * @param shifts 完整班次
     * @param candidate 已完成匹配的候选方案
     * @param quantities 与物理画像一一对应的数量
     * @return 整组数量和时间校验通过时返回 true
     */
    private boolean commitRemainderFinishHistoryCandidate(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts,
            ContinuationFinishScheduleResult candidate, int[] quantities) {
        if (!this.commitSurplusEndingAllocation(context, group.getSourceSku(), group.getOriginalResults(),
                group.getMachineProfiles(), quantities, shifts, group.getNextActions(),
                group.getStopHoldResults(), candidate)) {
            return false;
        }
        this.recordRemainderFinishSnapshots(context, group.getSourceSku(),
                group.getMachineProfiles(), shifts, candidate);
        group.setOriginalMachineFinishPlan(candidate);
        return true;
    }

    /**
     * 最终扣账前按统一窗口截量；只修改结果与容量，不返还未消费的生产量和dayN。
     * @param context 排程上下文
     * @param shifts 当前班次
     */
    private void enforcePrecisionBeforeCommit(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context.isContinuousDailyQuotaSynced()) {
            this.reconcileEquipmentPlanConstraints(context);
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result)) {
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            if (Objects.nonNull(machine) && Objects.nonNull(sourceSku)) {
                this.applyPrecisionForceDownIfNecessary(context, machine, sourceSku, result, shifts);
            }
        }
    }

    /**
     * 晚阶段确认事实改变时仅恢复、重算受强制精度影响的续作结果。
     * 每条结果先撤销实际消费记录，再截量并重新消费；不重新排整批，也不重置全局扣账标记。
     *
     * @param context 已完成续作扣账的上下文
     */
    @Override
    public void reconcileEquipmentPlanConstraints(LhScheduleContext context) {
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        boolean changed = false;
        for (LhScheduleResult result : new ArrayList<>(context.getScheduleResultList())) {
            if (!this.isPureContinuousResult(result)) {
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
            Date cutoff = this.getMaintenanceScheduleService().resolveForceDownCutoffTime(machine);
            Date lastProductionEnd = ShiftFieldUtil.getShiftEndTime(result, ShiftFieldUtil.resolveLastPlannedShiftIndex(result));
            Date firstProductionStart = ShiftFieldUtil.getShiftStartTime(result, ShiftFieldUtil.resolveFirstPlannedShiftIndex(result));
            if (Objects.isNull(cutoff) || Objects.isNull(lastProductionEnd) || !lastProductionEnd.after(cutoff)
                    || Objects.isNull(firstProductionStart) || (!firstProductionStart.before(cutoff)
                    && !context.getContinuousProductionConsumptionMap().containsKey(result))) {
                continue;
            }
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            ContinuousProductionConsumption consumption = context.getContinuousProductionConsumptionMap().remove(result);
            if (Objects.isNull(sourceSku) || Objects.isNull(consumption)) {
                throw new IllegalStateException("晚阶段精度重算缺少原始续作消费记录，禁止直接修改已扣账数量");
            }
            this.getTargetScheduleQtyResolver().restoreProductionRemainingQty(context, sourceSku,
                    consumption.getProductionQty(), "精度复评撤销原续作消费", result.getLhMachineCode());
            consumption.restoreDailyQuota(context, sourceSku);
            this.applyPrecisionForceDownIfNecessary(context, machine, sourceSku, result, shifts);
            this.applyContinuousBlockToDailyQuota(context, sourceSku, result, shifts);
            changed = true;
        }
        if (changed) {
            this.publishPrecisionForceReleases(context);
            sharedEmbryoEndingScheduleService.refreshCommonFinishFacts(context);
            this.finalizeZeroPlanContinuousResults(context);
            this.refreshContinuousEndingFlagByResult(context);
            this.syncMachineStateAfterContinuousAdjust(context);
            this.publishSharedEmbryoEndingMachineRelease(context);
            this.publishPrecisionForceReleases(context);
            this.appendContinuousCompensationSkuList(context, context.getContinuationFinishLockedFormalSkuKeys());
            context.rebuildStructureSkuMapFromPending(context.getNewSpecSkuList());
        }
    }

    /**
     * 将强制维护开始作为原生产的物理释放事实，防止最终机台汇总覆盖硬截止。
     * @param context 已完成数量收口的上下文
     */
    private void publishPrecisionForceReleases(LhScheduleContext context) {
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            Date cutoff = this.getMaintenanceScheduleService().resolveForceDownCutoffTime(machine);
            if (Objects.isNull(cutoff)) {
                continue;
            }
            boolean hasPostMaintenanceProduction = context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(machine.getMachineCode(), result.getLhMachineCode()))
                    .anyMatch(result -> {
                        Date firstStart = ShiftFieldUtil.getShiftStartTime(result,
                                ShiftFieldUtil.resolveFirstPlannedShiftIndex(result));
                        return Objects.nonNull(firstStart) && firstStart.after(cutoff)
                                && !context.getContinuousProductionConsumptionMap().containsKey(result);
                    });
            if (hasPostMaintenanceProduction) {
                continue;
            }
            Date releaseTime = machine.isEnding() && Objects.nonNull(machine.getEstimatedEndTime())
                    && machine.getEstimatedEndTime().before(cutoff) ? machine.getEstimatedEndTime() : cutoff;
            machine.setEnding(true);
            machine.setEstimatedEndTime(releaseTime);
            context.getReleasedContinuousMachineCodeSet().add(machine.getMachineCode());
            context.markContinuousStopHoldMachineReleased(machine.getMachineCode());
            PreviousAlternatePlanReleaseEvent previousEvent = context.getPreviousAlternateReleaseEventMap().get(machine.getMachineCode());
            if (Objects.nonNull(previousEvent)) {
                previousEvent.setOfflineTime(releaseTime);
                context.getPreviousAlternateReleasedMachineTimeMap().put(machine.getMachineCode(), releaseTime);
            }
            context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(machine.getMachineCode(), result.getLhMachineCode()))
                    .filter(context.getContinuousProductionConsumptionMap()::containsKey)
                    .forEach(result -> {
                        Date productionEnd = ShiftFieldUtil.getShiftEndTime(result, ShiftFieldUtil.resolveLastPlannedShiftIndex(result));
                        // 旧按时间下机发布可能回写更晚的SPEC_END_TIME，此时仅按最终生产字段收口元数据。
                        if (Objects.nonNull(result.getSpecEndTime()) && result.getSpecEndTime().after(cutoff)) {
                            result.setSpecEndTime(productionEnd);
                            result.setTdaySpecEndTime(productionEnd);
                        }
                    });
            LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machine.getMachineCode()).forEach(mould ->
                    context.getPreScheduledMouldReleaseTimeMap().merge(mould, releaseTime,
                            (previous, precision) -> previous.before(precision) ? previous : precision));
            context.getContinuationSurplusEndingSnapshotMap().forEach((result, snapshot) -> {
                if (StringUtils.equals(machine.getMachineCode(), result.getLhMachineCode())) {
                    if (snapshot.getFinishState() != ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED
                            || Objects.isNull(snapshot.getReleaseTime()) || snapshot.getReleaseTime().after(cutoff)) {
                        snapshot.setFinishState(ContinuationMachineFinishPlan.FinishState.FORCED_RELEASE);
                    }
                    snapshot.setReleaseTime(releaseTime);
                    snapshot.setProductionEndTime(ShiftFieldUtil.getShiftEndTime(result,
                            ShiftFieldUtil.resolveLastPlannedShiftIndex(result)));
                    snapshot.setShiftQuantities(java.util.stream.IntStream.rangeClosed(1,
                            LhScheduleConstant.MAX_SHIFT_SLOT_COUNT).map(index -> {
                                Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, index);
                                return Objects.isNull(quantity) ? 0 : quantity;
                            }).toArray());
                }
            });
        }
    }

    /**
     * 发布普通余量的零量释放；胎胚零量由其公共事实消费者按冻结模式统一发布。
     *
     * @param context 已完成最终续作扣账和状态同步的上下文
     */
    private void publishZeroQuantityRemainderReleases(LhScheduleContext context) {
        for (Map.Entry<LhScheduleResult, ContinuationEndingAllocationSnapshot> entry
                : context.getContinuationSurplusEndingSnapshotMap().entrySet()) {
            LhScheduleResult original = entry.getKey();
            if (context.getSharedEmbryoStockEndingMachineQuotaMap().containsKey(original)
                    || java.util.Arrays.stream(entry.getValue().getShiftQuantities()).sum() != 0
                    || entry.getValue().getFinishState() == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED
                    || context.isContinuousStopHoldMachine(original.getLhMachineCode())) {
                continue;
            }
            boolean hasOtherProduction = context.getScheduleResultList().stream()
                    .anyMatch(result -> StringUtils.equals(original.getLhMachineCode(), result.getLhMachineCode())
                            && ShiftFieldUtil.resolveScheduledQty(result) > 0);
            if (hasOtherProduction) {
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(original.getLhMachineCode());
            Date available = entry.getValue().getReleaseTime();
            machine.setEstimatedEndTime(available);
            machine.setCurrentMaterialCode(original.getMaterialCode());
            machine.setCurrentMaterialDesc(original.getMaterialDesc());
            machine.setEnding(true);
            entry.getValue().setReleaseTime(available);
            LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, original.getLhMachineCode())
                    .forEach(mould -> context.getPreScheduledMouldReleaseTimeMap().putIfAbsent(mould, available));
        }
    }

    /**
     * 按首次换胶囊时记录的精确班次上限收敛续作最终结果。
     *
     * <p>日标准、降模重分配、尾量归集和同物料状态切换均可能再次写班次量。本方法位于
     * 续作最终账本扣减之前，只把超过“首次扣减后上限”的部分恢复到SKU未消费账本，
     * 不重新判断是否换胶囊，也不处理没有精确上限记录的历史结果。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void enforceRecordedCapsuleReplacementCapacityLimits(LhScheduleContext context,
                                                                  List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(shifts)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result) && !"1".equals(result.getIsTypeBlock())) {
                continue;
            }
            boolean changed = false;
            for (LhShiftConfigVO shift : shifts) {
                int beforeQty = resolveShiftPlanQty(result, shift.getShiftIndex());
                int afterQty = capsuleReplacementRuleService.limitByRecordedReplacementCapacity(
                        context, result, shift, beforeQty);
                if (afterQty >= beforeQty) {
                    continue;
                }
                trimShiftPlanQty(result, shift.getShiftIndex(), afterQty);
                changed = true;
                log.info("换胶囊班次后置补量撤销, batchNo: {}, scheduleDate: {}, materialCode: {}, "
                                + "machineCode: {}, shiftIndex: {}, 收口前计划量: {}, 首次扣减后上限: {}, "
                                + "收口后计划量: {}",
                        context.getBatchNo(), context.getScheduleDate(), result.getMaterialCode(),
                        result.getLhMachineCode(), shift.getShiftIndex(), beforeQty, afterQty, afterQty);
            }
            if (changed) {
                refreshResultSummary(context, result, shifts);
            }
        }
    }

    /**
     * 在普通续作结果最终收口后，插入同物料正规切试制/量试的专用时间轴。
     *
     * <p>先承接在机X/T完成后的同物料正规需求，再处理正规机台插入待排X/T的状态链。
     * 两种入口都沿用原机台模具、真实完工游标和最终统一扣账，不生成准备计划。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param managedFormalSkuKeySet 已被专用时间轴接管的正规SKU复合键
     */
    private void applySameMaterialMultiStatusContinuationSwitch(
            LhScheduleContext context,
            List<LhShiftConfigVO> shifts,
            Set<String> managedFormalSkuKeySet) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(shifts)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        // 在机量试/试制不在新增列表中，必须独立识别原机完工后的正规承接。
        this.restoreFormalAfterOnlineSpecialStatus(context, shifts, managedFormalSkuKeySet);
        Map<String, List<LhScheduleResult>> formalResultMap =
                this.buildSameMaterialFormalContinuationResultMap(context);
        if (CollectionUtils.isEmpty(formalResultMap)) {
            return;
        }
        Map<String, List<SkuScheduleDTO>> specialSkuMap =
                this.buildSameMaterialSpecialSkuMap(context, formalResultMap.keySet());
        if (CollectionUtils.isEmpty(specialSkuMap)) {
            return;
        }
        Set<SkuScheduleDTO> managedSpecialSkuSet = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(specialSkuMap.size() * 2));
        for (Map.Entry<String, List<SkuScheduleDTO>> entry : specialSkuMap.entrySet()) {
            List<LhScheduleResult> formalResults = formalResultMap.get(entry.getKey());
            SkuScheduleDTO formalSku = this.resolveSameMaterialFormalSourceSku(context, formalResults);
            List<SkuScheduleDTO> orderedSpecialSkuList =
                    this.sortSameMaterialSpecialSkuList(entry.getValue());
            LhScheduleResult carrierResult = this.selectSameMaterialStatusCarrier(
                    context, formalSku, formalResults, shifts, orderedSpecialSkuList);
            if (Objects.isNull(formalSku)) {
                continue;
            }
            if (Objects.isNull(carrierResult)) {
                boolean lockedAcrossWindow = orderedSpecialSkuList.stream()
                        .anyMatch(sku -> StringUtils.isNotEmpty(
                                sku.getPreferredContinuousMachineCode()));
                if (lockedAcrossWindow) {
                    managedSpecialSkuSet.addAll(orderedSpecialSkuList);
                    managedFormalSkuKeySet.add(this.buildNormalizedMaterialStatusKey(formalSku));
                    for (SkuScheduleDTO specialSku : orderedSpecialSkuList) {
                        this.appendSameMaterialStatusContinuationUnscheduledResult(
                                context, specialSku,
                                this.resolveSameMaterialSpecialPendingQty(specialSku));
                    }
                }
                continue;
            }
            MachineScheduleDTO carrierMachine =
                    context.getMachineScheduleMap().get(carrierResult.getLhMachineCode());
            if (Objects.isNull(carrierMachine)) {
                continue;
            }
            managedSpecialSkuSet.addAll(orderedSpecialSkuList);
            this.allocateSameMaterialSpecialStatusChain(
                    context, shifts, formalSku, carrierResult, carrierMachine,
                    orderedSpecialSkuList);
            // 只要已经锁定承接机台，就必须阻断正规SKU转入S4.5重新选机；是否本窗口有产能不改变锁机关系。
            managedFormalSkuKeySet.add(this.buildNormalizedMaterialStatusKey(formalSku));
        }
        if (!CollectionUtils.isEmpty(managedSpecialSkuSet)) {
            context.getNewSpecSkuList().removeIf(managedSpecialSkuSet::contains);
            for (SkuScheduleDTO specialSku : managedSpecialSkuSet) {
                context.removePendingSkuFromStructureMap(specialSku);
            }
        }
    }

    /**
     * 在机试制/量试真实排完后，原机原模具直接承接同物料正规需求。
     * @param context 排程上下文
     * @param shifts 窗口班次
     * @param managedFormalSkuKeySet 已承接正规需求的复合键
     */
    private void restoreFormalAfterOnlineSpecialStatus(LhScheduleContext context,
            List<LhShiftConfigVO> shifts, Set<String> managedFormalSkuKeySet) {
        List<LhScheduleResult> onlineResults = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> !StringUtils.equals("1", result.getIsChangeMould()))
                .filter(result -> this.isTrialOrMassTrialStatus(result.getProductStatus()))
                .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                .collect(Collectors.toList());
        for (LhScheduleResult specialResult : onlineResults) {
            SkuScheduleDTO specialSku = this.resolveResultSourceSku(context, specialResult);
            if (Objects.isNull(specialSku) || Objects.isNull(specialResult.getSpecEndTime())
                    || context.getReleasedContinuousMachineCodeSet().contains(specialResult.getLhMachineCode())
                    || !StringUtils.equals("1", specialResult.getIsEnd())) {
                continue;
            }
            // 收尾标记本身不能证明需求完成，必须核对该状态组最终已排量与实际消费目标。
            int specialPlannedQty = this.resolveSameMaterialStatusPlannedQty(context, specialSku);
            if (specialPlannedQty < this.getTargetScheduleQtyResolver()
                    .previewProductionRemainingQty(context, specialSku)) {
                continue;
            }
            SkuScheduleDTO formalSku = Stream.concat(
                    context.getContinuousSkuList().stream(), context.getNewSpecSkuList().stream())
                    .filter(Objects::nonNull)
                    .filter(sku -> StringUtils.equals(specialResult.getMaterialCode(), sku.getMaterialCode()))
                    .filter(sku -> StringUtils.equals(TrialStatusEnum.FORMAL.getCode(),
                            this.normalizeProductStatus(sku.getProductStatus())))
                    .findFirst().orElse(null);
            if (Objects.isNull(formalSku)) {
                continue;
            }
            int allocatedQty = this.allocateSameMaterialFormalRecovery(context, shifts, formalSku,
                    specialResult, specialResult.getSpecEndTime(), 0, shifts.size() - 1);
            if (allocatedQty <= 0) {
                continue;
            }
            // 已形成状态链后保护前序X/T尾量，避免收尾均衡改变已经确定的交接时间。
            for (LhShiftConfigVO shift : shifts) {
                Integer quantity = ShiftFieldUtil.getShiftPlanQty(specialResult, shift.getShiftIndex());
                if (Objects.nonNull(quantity) && quantity > 0) {
                    ShiftFieldUtil.appendShiftAnalysis(specialResult, shift.getShiftIndex(),
                            LhScheduleConstant.SAME_MATERIAL_STATUS_CONTINUATION_ANALYSIS);
                }
            }
            managedFormalSkuKeySet.add(this.buildNormalizedMaterialStatusKey(formalSku));
            // 新增列表中的正规需求一旦被原模具承接，转由续作统一扣账与未排收口管理。
            if (!context.getContinuousSkuList().contains(formalSku)) {
                formalSku.setContinuousMachineCode(specialResult.getLhMachineCode());
                formalSku.setScheduleType(CONTINUOUS_SCHEDULE_TYPE);
                context.getContinuousSkuList().add(formalSku);
                context.getNewSpecSkuList().remove(formalSku);
                context.removePendingSkuFromStructureMap(formalSku);
            }
        }
    }

    /**
     * 汇总同物料同状态已排量，预览阶段不扣减共享账本。
     * @param context 排程上下文
     * @param sku 状态来源SKU
     * @return 全部机台已排量
     */
    private int resolveSameMaterialStatusPlannedQty(LhScheduleContext context, SkuScheduleDTO sku) {
        String skuKey = this.buildNormalizedMaterialStatusKey(sku);
        return context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> StringUtils.equals(skuKey, this.buildNormalizedMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus())))
                .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
    }

    /**
     * 从状态真实完工游标分配正规恢复段，两个状态切换入口共用此方法。
     * @param context 排程上下文
     * @param shifts 窗口班次
     * @param formalSku 正规来源SKU
     * @param carrier 原机原模具结果
     * @param cursorStartTime 前状态真实完工时间
     * @param firstPosition 允许恢复的首班位置
     * @param lastPosition 允许恢复的末班位置
     * @return 正规新增排产量
     */
    private int allocateSameMaterialFormalRecovery(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            SkuScheduleDTO formalSku, LhScheduleResult carrier, Date cursorStartTime,
            int firstPosition, int lastPosition) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(carrier.getLhMachineCode());
        if (Objects.isNull(machine)
                || this.shouldSkipInvalidWholeSingleControlContinuation(
                        context, formalSku, carrier.getLhMachineCode())) {
            return 0;
        }
        int plannedQty = this.resolveSameMaterialStatusPlannedQty(context, formalSku);
        int remainingQty = Math.max(0, this.getTargetScheduleQtyResolver()
                .previewProductionRemainingQty(context, formalSku) - plannedQty);
        // 既有结果可能已预留未来班次，窗口总额度也要先扣除，禁止恢复段挤占已排计划。
        remainingQty = Math.min(remainingQty, Math.max(0,
                SkuDailyPlanQuotaUtil.sumRemainingQty(formalSku.getDailyPlanQuotaMap()) - plannedQty));
        String formalKey = this.buildNormalizedMaterialStatusKey(formalSku);
        if (context.getEmbryoStockHardTargetMaterialSet().contains(formalKey)) {
            Integer skuQuota = context.getEmbryoStockSkuQuotaMap().get(formalKey);
            if (Objects.nonNull(skuQuota)) {
                remainingQty = Math.min(remainingQty, Math.max(0, skuQuota - plannedQty));
            }
            Integer embryoQty = this.buildSameMaterialSpecialEmbryoAvailableQtyMap(context)
                    .get(formalSku.getEmbryoCode());
            if (Objects.nonNull(embryoQty)) {
                remainingQty = Math.min(remainingQty, embryoQty);
            }
        }
        if (remainingQty <= 0) {
            return 0;
        }
        // 正规承接结果已经存在时直接回写原行；在机X/T转正规时才创建目标状态结果。
        boolean reuseFormalResult = StringUtils.equals(TrialStatusEnum.FORMAL.getCode(),
                this.normalizeProductStatus(carrier.getProductStatus()));
        LhScheduleResult recovery = reuseFormalResult ? carrier : this.buildSameMaterialStatusContinuationResult(
                context, machine, carrier, formalSku, cursorStartTime);
        List<MachineCleaningWindowDTO> cleaning = CleaningScheduleRuleUtil.excludeCompletedWindows(
                cleaningScheduleService.resolveSameMaterialStatusWindows(context, recovery), cursorStartTime);
        int allocatedQty = 0;
        for (int position = firstPosition; position <= lastPosition && remainingQty > 0; position++) {
            LhShiftConfigVO shift = shifts.get(position);
            // 状态转换新增正规生产机台时，仍受正规当日统一Map目标约束。
            if (!this.canRecoverFormalWithinMachineTarget(context, formalSku, recovery, shift, shifts)) {
                continue;
            }
            int capacity = this.resolveSameMaterialFormalRecoveryCapacity(
                    context, recovery, shift, cursorStartTime, shifts, cleaning);
            int quotaQty = this.resolveSameMaterialFormalRecoveryQuota(context, formalSku, shifts, shift);
            int quantity = Math.min(remainingQty, Math.min(capacity, quotaQty));
            Date startTime = this.resolveSameMaterialStatusEffectiveStartTime(context, shift, cursorStartTime);
            if (quantity <= 0 || Objects.isNull(startTime)) {
                continue;
            }
            quantity = capsuleReplacementRuleService.resolveActualPlanQty(context, recovery, shift,
                    quantity, capacity, startTime, "同物料状态完成后正规续作");
            // 换胶囊登记可能改变剩余产能，按登记后的时间轴推导完工点。
            int timelineCapacity = this.resolveSameMaterialStatusShiftCapacity(
                    context, recovery, shift, cursorStartTime, cleaning);
            Date endTime = this.resolveSameMaterialStatusPlanEndTime(
                    context, recovery, shift, startTime, quantity, timelineCapacity, cleaning);
            if (quantity <= 0 || Objects.isNull(endTime)) {
                continue;
            }
            this.setShiftPlanQty(recovery, shift.getShiftIndex(), quantity, startTime, endTime);
            ShiftFieldUtil.appendShiftAnalysis(recovery, shift.getShiftIndex(),
                    LhScheduleConstant.SAME_MATERIAL_STATUS_CONTINUATION_ANALYSIS);
            if (allocatedQty == 0 && !reuseFormalResult) {
                // 立即登记结果供下一班和下一台承接预览扣除，正式扣账仍只在最终同步执行。
                context.getScheduleResultList().add(recovery);
                this.registerResultSourceSku(context, recovery, formalSku);
                this.registerMachineAssignment(context, carrier.getLhMachineCode(), recovery);
            }
            allocatedQty += quantity;
            remainingQty -= quantity;
            log.info("同物料状态完成后正规续作, factoryCode: {}, batchNo: {}, materialCode: {}, "
                            + "machineCode: {}, shiftIndex: {}, startTime: {}, endTime: {}, quantity: {}, "
                            + "mouldChange: false, typeBlockChange: false",
                    context.getFactoryCode(), context.getBatchNo(), formalSku.getMaterialCode(),
                    carrier.getLhMachineCode(), shift.getShiftIndex(), startTime, endTime, quantity);
        }
        if (allocatedQty > 0) {
            this.refreshResultSummary(context, recovery, shifts);
            String detail = "物料=" + formalSku.getMaterialCode() + ", 状态=S, 机台="
                    + recovery.getLhMachineCode() + ", 前状态完工=" + cursorStartTime
                    + ", 正规恢复量=" + allocatedQty + ", 正规结束=" + recovery.getSpecEndTime()
                    + ", 原模具=" + recovery.getMouldCode() + ", 换模=0, 换活字块=0";
            PriorityTraceLogHelper.appendProcessLog(context, "同物料状态完成后正规续作", detail);
        }
        return allocatedQty;
    }

    /**
     * 按物理机台去重核对正规当日机台目标，已有正规机台的班内恢复不重复计数。
     * @param context 排程上下文
     * @param sku 正规SKU
     * @param recovery 待恢复结果
     * @param currentShift 当前班次
     * @param shifts 窗口班次
     * @return 是否允许在原机增加正规生产段
     */
    private boolean canRecoverFormalWithinMachineTarget(LhScheduleContext context, SkuScheduleDTO sku,
            LhScheduleResult recovery, LhShiftConfigVO currentShift, List<LhShiftConfigVO> shifts) {
        LocalDate productionDate = this.resolveShiftWorkDate(currentShift);
        Set<String> machines = new LinkedHashSet<String>(4);
        String skuKey = this.buildNormalizedMaterialStatusKey(sku);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!StringUtils.equals(skuKey, this.buildNormalizedMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus()))) {
                continue;
            }
            boolean planned = shifts.stream()
                    .filter(shift -> productionDate.equals(this.resolveShiftWorkDate(shift)))
                    .anyMatch(shift -> Objects.nonNull(ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()))
                            && ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()) > 0);
            if (planned) {
                machines.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()));
            }
        }
        if (machines.contains(LhSingleControlMachineUtil.resolvePhysicalMachineCode(recovery.getLhMachineCode()))) {
            return true;
        }
        return this.lhDailyMouldCalcService.hasRequiredMachineCount(
                context, sku.getMaterialCode(), this.normalizeProductStatus(sku.getProductStatus()), productionDate)
                && machines.size() < this.lhDailyMouldCalcService.getRequiredMachineCount(
                context, sku.getMaterialCode(), this.normalizeProductStatus(sku.getProductStatus()), productionDate);
    }

    /**
     * 正规承接仅使用截至当前业务日的剩余计划，扣除全部机台已保留的正规量。
     * @param context 排程上下文
     * @param sku 正规来源SKU
     * @param shifts 窗口班次
     * @param currentShift 当前班次
     * @return 当前日期可追加量
     */
    private int resolveSameMaterialFormalRecoveryQuota(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhShiftConfigVO> shifts, LhShiftConfigVO currentShift) {
        LocalDate productionDate = this.resolveShiftWorkDate(currentShift);
        if (CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return 0;
        }
        int availableQty = sku.getDailyPlanQuotaMap().entrySet().stream()
                .filter(entry -> !entry.getKey().isAfter(productionDate))
                .map(Map.Entry::getValue).filter(Objects::nonNull)
                .mapToInt(quota -> Math.max(0, quota.getRemainingQty())).sum();
        String skuKey = this.buildNormalizedMaterialStatusKey(sku);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result) || !StringUtils.equals(skuKey,
                    this.buildNormalizedMaterialStatusKey(result.getMaterialCode(), result.getProductStatus()))) {
                continue;
            }
            for (LhShiftConfigVO shift : shifts) {
                if (!this.resolveShiftWorkDate(shift).isAfter(productionDate)) {
                    Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                    availableQty -= Objects.nonNull(quantity) ? Math.max(0, quantity) : 0;
                }
            }
        }
        return Math.max(0, availableQty);
    }

    /**
     * 承接产能沿用续作日标准、停机及强制下机边界，并避让已经存在的班内生产段。
     *
     * @param context 排程上下文
     * @param recovery 正规恢复结果
     * @param shift 当前班次
     * @param cursor 前状态完工时间
     * @param shifts 窗口班次
     * @param cleaning 当前游标后仍生效的清洗窗口
     * @return 班内可追加正规量
     */
    private int resolveSameMaterialFormalRecoveryCapacity(LhScheduleContext context, LhScheduleResult recovery,
            LhShiftConfigVO shift, Date cursor, List<LhShiftConfigVO> shifts, List<MachineCleaningWindowDTO> cleaning) {
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(context, shift, cursor);
        if (Objects.isNull(control) || !control.isCanSchedule()) {
            return 0;
        }
        int capacity = this.resolveSameMaterialStatusShiftCapacity(context, recovery, shift, cursor, cleaning);
        Date cutoff = this.getMaintenanceScheduleService().resolveForceDownCutoffTime(
                context.getMachineScheduleMap().get(recovery.getLhMachineCode()));
        int occupiedQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!StringUtils.equals(result.getLhMachineCode(), recovery.getLhMachineCode())) {
                continue;
            }
            Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (Objects.isNull(quantity) || quantity <= 0) {
                continue;
            }
            occupiedQty += quantity;
            Date start = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
            Date end = ShiftFieldUtil.getShiftEndTime(result, shift.getShiftIndex());
            if (Objects.isNull(start) || Objects.isNull(end)) {
                return 0;
            }
            if (end.after(control.getEffectiveStartTime())) {
                if (!start.after(control.getEffectiveStartTime())) {
                    return 0;
                }
                if (Objects.isNull(cutoff) || start.before(cutoff)) {
                    cutoff = start;
                }
            }
        }
        List<MachineMaintenanceWindowDTO> maintenance =
                this.resolveMachineMaintenanceWindowList(context, recovery.getLhMachineCode());
        Map<Integer, Integer> standardCapacities = this.calculateDailyStandardShiftCapacityMap(context,
                recovery, shifts, shifts.get(0).getShiftStartDateTime(), recovery.getSingleMouldShiftQty(),
                recovery.getLhTime(), recovery.getMouldQty(), cleaning, maintenance, "同物料正规承接");
        int cutoffCapacity = this.limitSurplusEndingCapacity(context, recovery, shift, control, capacity, cutoff,
                cleaning, maintenance, ShiftCapacityResolverUtil.resolveMachineMouldQty(recovery.getMouldQty()),
                false, shifts);
        return Math.min(cutoffCapacity, Math.max(0,
                standardCapacities.getOrDefault(shift.getShiftIndex(), 0) - occupiedQty));
    }

    /**
     * 按物料归集当前仍有有效排产量的正规续作结果。
     *
     * @param context 排程上下文
     * @return 物料编码到正规续作结果列表的映射
     */
    private Map<String, List<LhScheduleResult>> buildSameMaterialFormalContinuationResultMap(
            LhScheduleContext context) {
        Map<String, List<LhScheduleResult>> formalResultMap =
                new LinkedHashMap<String, List<LhScheduleResult>>(8);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result)
                    || ShiftFieldUtil.resolveScheduledQty(result) <= 0
                    || this.containsSameMaterialStatusContinuationAnalysis(result)
                    || StringUtils.isEmpty(result.getMaterialCode())
                    || !StringUtils.equals(TrialStatusEnum.FORMAL.getCode(),
                    this.normalizeProductStatus(result.getProductStatus()))) {
                continue;
            }
            formalResultMap.computeIfAbsent(
                    result.getMaterialCode(), key -> new ArrayList<LhScheduleResult>(2)).add(result);
        }
        return formalResultMap;
    }

    /**
     * 从现有已排序新增SKU列表中，按物料归集需要临时占用正规续作机台的X/T。
     *
     * <p>只使用传入列表的既有顺序，不重新计算SKU优先级；后续仅稳定调整产品状态组顺序，
     * 从而实现“X组优先、T组随后，组内保持项目原排序”。</p>
     *
     * @param context 排程上下文
     * @param formalMaterialCodeSet 存在正规续作结果的物料集合
     * @return 物料编码到X/T列表的映射
     */
    private Map<String, List<SkuScheduleDTO>> buildSameMaterialSpecialSkuMap(
            LhScheduleContext context,
            Set<String> formalMaterialCodeSet) {
        Map<String, List<SkuScheduleDTO>> specialSkuMap =
                new LinkedHashMap<String, List<SkuScheduleDTO>>(8);
        for (SkuScheduleDTO sku : context.getNewSpecSkuList()) {
            if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())
                    || !formalMaterialCodeSet.contains(sku.getMaterialCode())
                    || !this.isTrialOrMassTrialStatus(sku.getProductStatus())
                    || this.resolveSameMaterialSpecialPendingQty(sku) <= 0) {
                continue;
            }
            specialSkuMap.computeIfAbsent(
                    sku.getMaterialCode(), key -> new ArrayList<SkuScheduleDTO>(2)).add(sku);
        }
        return specialSkuMap;
    }

    /**
     * 解析同物料正规续作结果对应的来源SKU。
     *
     * @param context 排程上下文
     * @param formalResults 正规续作结果列表
     * @return 正规来源SKU；无法解析时返回null
     */
    private SkuScheduleDTO resolveSameMaterialFormalSourceSku(
            LhScheduleContext context,
            List<LhScheduleResult> formalResults) {
        if (CollectionUtils.isEmpty(formalResults)) {
            return null;
        }
        for (LhScheduleResult formalResult : formalResults) {
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, formalResult);
            if (Objects.nonNull(sourceSku)
                    && StringUtils.equals(TrialStatusEnum.FORMAL.getCode(),
                    this.normalizeProductStatus(sourceSku.getProductStatus()))) {
                return sourceSku;
            }
        }
        return null;
    }

    /**
     * 选择一台排完X/T后仍能恢复正规续作的机台承接状态链。
     *
     * <p>多台正规机台时，先选择准入班之后正规原计划延续最远的机台，保证X/T收尾后有可恢复的正规班次；
     * 恢复范围相同时再复用普通续作降模下机顺序。其他正规续作机台的班次结果完全保持不变。</p>
     *
     * @param context 排程上下文
     * @param formalSku 正规来源SKU
     * @param formalResults 正规续作结果列表
     * @param shifts 排程窗口班次
     * @param specialSkuList 已按X组、T组排序的特殊状态SKU
     * @return 承接结果；无有效候选时返回null
     */
    private LhScheduleResult selectSameMaterialStatusCarrier(
            LhScheduleContext context,
            SkuScheduleDTO formalSku,
            List<LhScheduleResult> formalResults,
            List<LhShiftConfigVO> shifts,
            List<SkuScheduleDTO> specialSkuList) {
        if (Objects.isNull(formalSku) || CollectionUtils.isEmpty(formalResults)) {
            return null;
        }
        List<LhScheduleResult> candidates = formalResults.stream()
                .filter(Objects::nonNull)
                .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                .filter(result -> !context.getReleasedContinuousMachineCodeSet()
                        .contains(result.getLhMachineCode()))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(candidates)) {
            return null;
        }
        String lockedMachineCode = specialSkuList.stream()
                .map(SkuScheduleDTO::getPreferredContinuousMachineCode)
                .filter(StringUtils::isNotEmpty)
                .findFirst().orElse(null);
        if (StringUtils.isNotEmpty(lockedMachineCode)) {
            LhScheduleResult lockedCarrier = candidates.stream()
                    .filter(result -> StringUtils.equals(
                            lockedMachineCode, result.getLhMachineCode()))
                    .findFirst().orElse(null);
            if (Objects.nonNull(lockedCarrier)) {
                log.info("同物料多状态续作沿用跨窗口锁定机台, factoryCode: {}, batchNo: {}, "
                                + "materialCode: {}, carrierMachineCode: {}",
                        context.getFactoryCode(), context.getBatchNo(),
                        formalSku.getMaterialCode(), lockedMachineCode);
                return lockedCarrier;
            }
            log.warn("同物料多状态续作锁定机台当前不可承接, factoryCode: {}, batchNo: {}, "
                            + "materialCode: {}, carrierMachineCode: {}, reason: 锁定机台不在有效正规续作候选中",
                    context.getFactoryCode(), context.getBatchNo(),
                    formalSku.getMaterialCode(), lockedMachineCode);
            return null;
        }
        // 同物料状态专用承接优先级高于普通降模后的历史后料复用，载体选择保持原降模排序层级。
        candidates.sort(this.buildContinuationReduceRemoveComparator(context, formalSku));
        int eligibilityPosition = this.resolveSameMaterialFirstEligibilityPosition(
                context, shifts, specialSkuList);
        if (eligibilityPosition >= 0) {
            List<LhScheduleResult> capacityCandidates = candidates.stream()
                    .filter(result -> this.hasSameMaterialStatusCapacityFrom(
                            context, result, shifts, eligibilityPosition))
                    .collect(Collectors.toList());
            if (!CollectionUtils.isEmpty(capacityCandidates)) {
                int lastRecoveryPosition = capacityCandidates.stream()
                        .mapToInt(result -> this.resolveSameMaterialFormalLastPlannedPosition(
                                result, shifts, eligibilityPosition))
                        .max().orElse(-1);
                LhScheduleResult selected = capacityCandidates.stream()
                        .filter(result -> this.resolveSameMaterialFormalLastPlannedPosition(
                                result, shifts, eligibilityPosition) == lastRecoveryPosition)
                        .findFirst().orElse(capacityCandidates.get(0));
                Integer lastRecoveryShiftIndex = lastRecoveryPosition >= 0
                        ? shifts.get(lastRecoveryPosition).getShiftIndex() : null;
                log.info("同物料多状态续作承接机台选择, factoryCode: {}, batchNo: {}, "
                                + "materialCode: {}, carrierMachineCode: {}, lastFormalRecoveryShiftIndex: {}, "
                                + "rule: 先保证X/T后正规恢复范围，再复用降模下机顺序",
                        context.getFactoryCode(), context.getBatchNo(), formalSku.getMaterialCode(),
                        selected.getLhMachineCode(), lastRecoveryShiftIndex);
                return selected;
            }
            /*
             * 所有正规候选在本窗口均无真实产能时，仍保留降模顺序首位作为锁定关系，
             * 后续只生成跨窗口未排，不把X/T退回普通新增换模链路。
             */
        }
        return candidates.get(0);
    }

    /**
     * 解析X/T准入班之后，当前正规结果最后一个已排班次的列表下标。
     *
     * <p>专用切换不自行扩大正规SKU目标量，只在普通降模已经形成的正规时间轴中选择
     * 恢复范围最远的机台，避免选中即将降下且后续全部为0的机台。</p>
     *
     * @param result 正规续作结果
     * @param shifts 排程窗口班次
     * @param eligibilityPosition X/T准入班列表下标
     * @return 最后已排班次下标；准入班后无正规计划时返回-1
     */
    private int resolveSameMaterialFormalLastPlannedPosition(
            LhScheduleResult result,
            List<LhShiftConfigVO> shifts,
            int eligibilityPosition) {
        if (Objects.isNull(result) || CollectionUtils.isEmpty(shifts)) {
            return -1;
        }
        int lastPlannedPosition = -1;
        for (int position = Math.max(0, eligibilityPosition + 1);
             position < shifts.size();
             position++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(
                    result, shifts.get(position).getShiftIndex());
            if (Objects.nonNull(planQty) && planQty > 0) {
                lastPlannedPosition = position;
            }
        }
        return lastPlannedPosition;
    }

    /**
     * 解析状态链第一个SKU在当前窗口的准入班次位置。
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param specialSkuList 已排序特殊状态SKU
     * @return 班次列表下标；当前窗口无准入班次时返回-1
     */
    private int resolveSameMaterialFirstEligibilityPosition(
            LhScheduleContext context,
            List<LhShiftConfigVO> shifts,
            List<SkuScheduleDTO> specialSkuList) {
        if (CollectionUtils.isEmpty(specialSkuList)) {
            return -1;
        }
        LocalDate firstPlanDate = this.resolveSameMaterialSpecialFirstPlanDate(
                context, specialSkuList.get(0));
        return this.findSameMaterialSpecialEligibilityShiftPosition(shifts, firstPlanDate);
    }

    /**
     * 判断正规候选从准入班次起是否至少存在一个真实可排班次。
     *
     * @param context 排程上下文
     * @param result 正规候选结果
     * @param shifts 排程窗口班次
     * @param eligibilityPosition 准入班次列表下标
     * @return true-窗口内仍有产能；false-窗口内无产能
     */
    private boolean hasSameMaterialStatusCapacityFrom(
            LhScheduleContext context,
            LhScheduleResult result,
            List<LhShiftConfigVO> shifts,
            int eligibilityPosition) {
        if (CollectionUtils.isEmpty(shifts) || eligibilityPosition < 0) {
            return false;
        }
        List<MachineCleaningWindowDTO> windows = cleaningScheduleService.resolveSameMaterialStatusWindows(
                context, result);
        for (int position = eligibilityPosition; position < shifts.size(); position++) {
            if (this.resolveSameMaterialStatusShiftCapacity(
                    context, result, shifts.get(position), null, windows) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按X组、T组稳定排序，同组继续沿用新增SKU列表已经形成的项目排序。
     *
     * @param specialSkuList 同物料X/T列表
     * @return 排序后的副本
     */
    private List<SkuScheduleDTO> sortSameMaterialSpecialSkuList(
            List<SkuScheduleDTO> specialSkuList) {
        List<SkuScheduleDTO> orderedSkuList =
                new ArrayList<SkuScheduleDTO>(specialSkuList);
        orderedSkuList.sort(Comparator.comparingInt(sku ->
                StringUtils.equals(TrialStatusEnum.TRIAL.getCode(),
                        this.normalizeProductStatus(sku.getProductStatus())) ? 0 : 1));
        return orderedSkuList;
    }

    /**
     * 在单台正规续作机台上依次分配X组、T组，并保留后续正规恢复班次。
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param formalSku 正规来源SKU
     * @param carrierResult 承接机台正规结果
     * @param carrierMachine 承接机台
     * @param specialSkuList 已按X组、T组排序的待排SKU
     * @return true-至少分配过一条X/T；false-本窗口没有实际切换
     */
    private boolean allocateSameMaterialSpecialStatusChain(
            LhScheduleContext context,
            List<LhShiftConfigVO> shifts,
            SkuScheduleDTO formalSku,
            LhScheduleResult carrierResult,
            MachineScheduleDTO carrierMachine,
            List<SkuScheduleDTO> specialSkuList) {
        int cursorPosition = 0;
        Date cursorStartTime = null;
        int lastSpecialShiftPosition = -1;
        boolean switched = false;
        Map<SkuScheduleDTO, Integer> targetQtyMap = this.prepareSameMaterialSpecialTargets(
                context, specialSkuList);
        for (SkuScheduleDTO specialSku : specialSkuList) {
            LocalDate firstPlanDate = this.resolveSameMaterialSpecialFirstPlanDate(context, specialSku);
            /*
             * 同一产品状态已经在前一滚动窗口启动时，当前窗口必须从第一个可排班次无缝续排；
             * 尚未启动的后续状态仍严格等待自身首次正日计划中班，不能被前一状态的历史标记提前。
             */
            boolean currentStatusContinued = this.hasHistoricalSameMaterialSpecialSwitch(
                    context, carrierResult.getMaterialCode(), carrierResult.getLhMachineCode(),
                    specialSku.getProductStatus());
            int eligibilityPosition = currentStatusContinued
                    ? 0 : this.findSameMaterialSpecialEligibilityShiftPosition(shifts, firstPlanDate);
            if (eligibilityPosition < 0) {
                this.appendSameMaterialStatusContinuationUnscheduledResult(
                        context, specialSku, targetQtyMap.getOrDefault(specialSku, 0));
                // X组/T组及组内SKU必须严格串行，前序SKU未到准入日期时后序状态不得越过抢排。
                cursorPosition = shifts.size();
                cursorStartTime = null;
                continue;
            }
            if (cursorPosition < eligibilityPosition) {
                cursorPosition = eligibilityPosition;
                cursorStartTime = null;
            }
            int remainingQty = targetQtyMap.getOrDefault(specialSku, 0);
            if (remainingQty <= 0) {
                continue;
            }
            if (cursorPosition >= shifts.size()) {
                /*
                 * 前一个特殊状态已经占满窗口时，后续X/T仍属于同一状态链。
                 * 只登记跨窗口未排量，禁止回到S4.5重新选机。
                 */
                this.appendSameMaterialStatusContinuationUnscheduledResult(
                        context, specialSku, remainingQty);
                continue;
            }
            LhScheduleResult specialResult = this.buildSameMaterialStatusContinuationResult(
                    context, carrierMachine, carrierResult, specialSku,
                    shifts.get(cursorPosition).getShiftStartDateTime());
            // 同一状态只解析一次机台清洗处置，班内交接再按实际游标排除已完成的首检。
            List<MachineCleaningWindowDTO> windows = cleaningScheduleService.resolveSameMaterialStatusWindows(
                    context, specialResult);
            int allocatedQty = 0;
            while (remainingQty > 0 && cursorPosition < shifts.size()) {
                LhShiftConfigVO shift = shifts.get(cursorPosition);
                List<MachineCleaningWindowDTO> cleaning = CleaningScheduleRuleUtil.excludeCompletedWindows(
                        windows, cursorStartTime);
                int shiftCapacity = this.resolveSameMaterialStatusShiftCapacity(
                        context, specialResult, shift, cursorStartTime, cleaning);
                if (shiftCapacity <= 0) {
                    cursorPosition++;
                    cursorStartTime = null;
                    continue;
                }
                int shiftQty = this.resolveSameMaterialSpecialShiftQty(
                        context, specialSku, remainingQty, shiftCapacity,
                        specialResult.getMouldQty());
                Date effectiveStartTime = this.resolveSameMaterialStatusEffectiveStartTime(
                        context, shift, cursorStartTime);
                // 同物料多状态属于真实落班增量，必须在扣减余量前统一执行换胶囊判断。
                shiftQty = capsuleReplacementRuleService.resolveActualPlanQty(
                        context, specialResult, shift, shiftQty, shiftCapacity, effectiveStartTime,
                        "同物料多状态续作");
                if (shiftQty <= 0) {
                    cursorPosition++;
                    cursorStartTime = null;
                    continue;
                }
                Date shiftPlanEndTime = this.resolveSameMaterialStatusPlanEndTime(
                        context, specialResult, shift, effectiveStartTime, shiftQty, shiftCapacity, cleaning);
                if (Objects.isNull(effectiveStartTime) || Objects.isNull(shiftPlanEndTime)) {
                    cursorPosition++;
                    cursorStartTime = null;
                    continue;
                }
                // 切换班先排X/T，清除原正规预排量，待特殊状态完成后在原行恢复正规。
                this.setShiftPlanQty(carrierResult, shift.getShiftIndex(), 0, null, null);
                this.setShiftPlanQty(specialResult, shift.getShiftIndex(),
                        shiftQty, effectiveStartTime, shiftPlanEndTime);
                remainingQty -= shiftQty;
                allocatedQty += shiftQty;
                switched = true;
                lastSpecialShiftPosition = cursorPosition;
                log.info("同物料多状态续作班次分配, factoryCode: {}, batchNo: {}, scheduleDate: {}, "
                                + "materialCode: {}, productStatus: {}, carrierMachineCode: {}, firstPlanDate: {}, "
                                + "shiftIndex: {}, shiftCapacity: {}, formalReservedQty: {}, allocatedQty: {}, "
                                + "remainingQty: {}, noMouldChangeReason: 同物料不同产品状态临时切换",
                        context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(),
                        specialSku.getMaterialCode(), this.normalizeProductStatus(specialSku.getProductStatus()),
                        carrierResult.getLhMachineCode(), firstPlanDate, shift.getShiftIndex(), shiftCapacity,
                        ShiftFieldUtil.getShiftPlanQty(carrierResult, shift.getShiftIndex()),
                        shiftQty, remainingQty);
                if (remainingQty > 0) {
                    cursorPosition++;
                    cursorStartTime = null;
                } else {
                    cursorStartTime = shiftPlanEndTime;
                }
            }
            this.finishSameMaterialSpecialResult(
                    context, shifts, carrierResult, specialSku, specialResult,
                    allocatedQty, remainingQty);
        }
        if (switched) {
            // 特殊状态完成后从真实完工时刻在原正规行接续，班产上限扣除本班X/T数量。
            if (cursorPosition < shifts.size() && Objects.nonNull(cursorStartTime)) {
                this.allocateSameMaterialFormalRecovery(context, shifts, formalSku, carrierResult,
                        cursorStartTime, cursorPosition, cursorPosition);
            }
            this.refreshResultSummary(context, carrierResult, shifts);
            if (ShiftFieldUtil.resolveScheduledQty(carrierResult) <= 0) {
                /*
                 * 跨窗口延续时X/T可能占满本窗口全部可排班次。此时正规空结果只移除结果行，
                 * 机台仍由同物料X/T占用，禁止登记为降模释放机台。
                 */
                context.getScheduleResultList().remove(carrierResult);
                this.removeResultsFromMachineAssignments(
                        context, Collections.singletonList(carrierResult));
            }
            int recoveryPosition = this.resolveSameMaterialFormalRecoveryPosition(
                    context, carrierResult, shifts, lastSpecialShiftPosition);
            Integer recoveryShiftIndex = recoveryPosition >= 0 && recoveryPosition < shifts.size()
                    ? shifts.get(recoveryPosition).getShiftIndex() : null;
            log.info("同物料多状态续作状态链完成, factoryCode: {}, batchNo: {}, scheduleDate: {}, "
                            + "materialCode: {}, formalProductStatus: {}, carrierMachineCode: {}, "
                            + "regularRecoveryShiftIndex: {}, recoveryInCurrentWindow: {}, machineReleased: false, "
                            + "mouldChange: false, typeBlockChange: false",
                    context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(),
                    formalSku.getMaterialCode(), this.normalizeProductStatus(formalSku.getProductStatus()),
                    carrierResult.getLhMachineCode(), recoveryShiftIndex,
                    Objects.nonNull(recoveryShiftIndex));
        }
        return switched;
    }

    /**
     * 查找X/T收尾后正规SKU在同一机台的首个实际恢复班次。
     *
     * @param context 排程上下文
     * @param formalResult 正规续作结果
     * @param shifts 排程窗口班次
     * @param lastSpecialShiftPosition 最后一个X/T班次的列表下标
     * @return 首个正规恢复班次下标；本窗口未恢复时返回-1
     */
    private int resolveSameMaterialFormalRecoveryPosition(
            LhScheduleContext context,
            LhScheduleResult formalResult,
            List<LhShiftConfigVO> shifts,
            int lastSpecialShiftPosition) {
        if (Objects.isNull(formalResult) || CollectionUtils.isEmpty(shifts)) {
            return -1;
        }
        for (int position = Math.max(0, lastSpecialShiftPosition); position < shifts.size(); position++) {
            Integer shiftIndex = shifts.get(position).getShiftIndex();
            boolean restored = context.getScheduleResultList().stream()
                    .filter(result -> StringUtils.equals(formalResult.getLhMachineCode(), result.getLhMachineCode()))
                    .filter(result -> StringUtils.equals(formalResult.getMaterialCode(), result.getMaterialCode()))
                    .filter(result -> StringUtils.equals(TrialStatusEnum.FORMAL.getCode(),
                            this.normalizeProductStatus(result.getProductStatus())))
                    .anyMatch(result -> Objects.nonNull(ShiftFieldUtil.getShiftPlanQty(result, shiftIndex))
                            && ShiftFieldUtil.getShiftPlanQty(result, shiftIndex) > 0);
            if (restored) {
                return position;
            }
        }
        return -1;
    }

    /**
     * 构造不换模、不换活字块的同物料状态续作结果空壳。
     *
     * @param context 排程上下文
     * @param machine 承接机台
     * @param formalResult 原机原模具承接结果
     * @param specialSku 目标状态来源SKU
     * @param startTime 当前允许起排时刻
     * @return 尚未写入班次量的续作结果
     */
    private LhScheduleResult buildSameMaterialStatusContinuationResult(
            LhScheduleContext context,
            MachineScheduleDTO machine,
            LhScheduleResult formalResult,
            SkuScheduleDTO specialSku,
            Date startTime) {
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                Objects.nonNull(formalResult.getMouldQty()) ? formalResult.getMouldQty() : 0);
        LhScheduleResult result = this.buildScheduleResult(
                context, machine, specialSku, startTime, null,
                Collections.<LhShiftConfigVO>emptyList(), mouldQty, true);
        result.setScheduleType(CONTINUOUS_SCHEDULE_TYPE);
        result.setIsChangeMould("0");
        result.setIsTypeBlock("0");
        result.setMouldChangeStartTime(null);
        result.setMouldCode(formalResult.getMouldCode());
        result.setIsEnd("0");
        return result;
    }

    /**
     * 完成单个X/T结果登记，并在窗口未排完时记录锁定原机台的未排量。
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param carrierResult 正规承接结果
     * @param specialSku X/T来源SKU
     * @param specialResult X/T结果
     * @param allocatedQty 本窗口已排量
     * @param remainingQty 本窗口未排量
     */
    private void finishSameMaterialSpecialResult(
            LhScheduleContext context,
            List<LhShiftConfigVO> shifts,
            LhScheduleResult carrierResult,
            SkuScheduleDTO specialSku,
            LhScheduleResult specialResult,
            int allocatedQty,
            int remainingQty) {
        if (allocatedQty > 0) {
            specialResult.setIsEnd(remainingQty <= 0 ? "1" : "0");
            this.refreshResultSummary(context, specialResult, shifts);
            // 每个有效班次都写入持久化链标记，上一批次结果只覆盖部分班次时仍能还原原正规承接机台。
            for (LhShiftConfigVO shift : shifts) {
                Integer shiftPlanQty = Objects.nonNull(shift)
                        ? ShiftFieldUtil.getShiftPlanQty(
                        specialResult, shift.getShiftIndex()) : null;
                if (Objects.nonNull(shiftPlanQty) && shiftPlanQty > 0) {
                    ShiftFieldUtil.appendShiftAnalysis(
                            specialResult, shift.getShiftIndex(),
                            LhScheduleConstant.SAME_MATERIAL_STATUS_CONTINUATION_ANALYSIS);
                }
            }
            this.ensureSameMaterialSpecialDailyQuota(specialSku, allocatedQty);
            context.getScheduleResultList().add(specialResult);
            this.registerResultSourceSku(context, specialResult, specialSku);
            this.registerMachineAssignment(context, carrierResult.getLhMachineCode(), specialResult);
        }
        if (remainingQty > 0) {
            this.appendSameMaterialStatusContinuationUnscheduledResult(
                    context, specialSku, remainingQty);
        }
    }

    /**
     * 按“物料编码+产品状态”汇总同状态多个计划SKU的待排量，并按项目排序回分到每个SKU。
     *
     * <p>同状态多个SKU共享中心实际消费账本时，只同步一次组级总量，避免后一个SKU覆盖前一个SKU。</p>
     *
     * @param context 排程上下文
     * @param specialSkuList 已按X组、T组排序的特殊状态SKU
     * @return SKU对象身份到本轮严格目标量的映射
     */
    private Map<SkuScheduleDTO, Integer> prepareSameMaterialSpecialTargets(
            LhScheduleContext context,
            List<SkuScheduleDTO> specialSkuList) {
        Map<SkuScheduleDTO, Integer> targetQtyMap =
                new IdentityHashMap<SkuScheduleDTO, Integer>(specialSkuList.size() * 2);
        Map<String, List<SkuScheduleDTO>> statusSkuMap =
                new LinkedHashMap<String, List<SkuScheduleDTO>>(2);
        for (SkuScheduleDTO specialSku : specialSkuList) {
            statusSkuMap.computeIfAbsent(
                    this.buildNormalizedMaterialStatusKey(specialSku),
                    key -> new ArrayList<SkuScheduleDTO>(2)).add(specialSku);
        }
        Map<String, Integer> embryoAvailableQtyMap =
                this.buildSameMaterialSpecialEmbryoAvailableQtyMap(context);
        for (Map.Entry<String, List<SkuScheduleDTO>> entry : statusSkuMap.entrySet()) {
            List<SkuScheduleDTO> statusSkuList = entry.getValue();
            SkuScheduleDTO ledgerSku = statusSkuList.get(0);
            int groupDemandQty = statusSkuList.stream()
                    .mapToInt(this::resolveSameMaterialSpecialPendingQty)
                    .sum();
            int groupTargetQty = this.resolveSameMaterialSpecialGroupTargetQty(
                    context, ledgerSku, groupDemandQty, embryoAvailableQtyMap);
            this.getTargetScheduleQtyResolver().syncProductionRemainingQtyToTarget(
                    context, ledgerSku, groupTargetQty, "同物料多状态续作组级实际余量");
            int remainingGroupTargetQty = groupTargetQty;
            for (SkuScheduleDTO specialSku : statusSkuList) {
                int originalPendingQty = this.resolveSameMaterialSpecialPendingQty(specialSku);
                int skuTargetQty = Math.min(
                        originalPendingQty,
                        remainingGroupTargetQty);
                specialSku.setScheduleType(CONTINUOUS_SCHEDULE_TYPE);
                // 同状态多个 DTO 已在组级账本统一同步，这里只拆分对象内目标，禁止逐对象重置共享消费账本。
                specialSku.setTargetScheduleQty(skuTargetQty);
                specialSku.setPendingQty(skuTargetQty);
                specialSku.setRemainingScheduleQty(skuTargetQty);
                specialSku.setStrictTargetQty(true);
                targetQtyMap.put(specialSku, skuTargetQty);
                remainingGroupTargetQty -= skuTargetQty;
                if (originalPendingQty > skuTargetQty) {
                    this.appendSameMaterialStatusContinuationUnscheduledResult(
                            context, specialSku, originalPendingQty - skuTargetQty);
                }
            }
        }
        return targetQtyMap;
    }

    /**
     * 解析特殊状态SKU的本轮待排量。
     *
     * @param sku 特殊状态SKU
     * @return 本轮待排量
     */
    private int resolveSameMaterialSpecialPendingQty(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        int pendingQty = Math.max(0, sku.resolveTargetScheduleQty());
        int surplusQty = Math.max(0, sku.getSurplusQty());
        return surplusQty > 0 ? Math.min(pendingQty, surplusQty) : pendingQty;
    }

    /**
     * 结合SKU级胎胚额度和组级胎胚账本，收敛特殊状态组目标量。
     *
     * @param context 排程上下文
     * @param ledgerSku 状态组账本SKU
     * @param groupDemandQty 状态组待排总量
     * @param embryoAvailableQtyMap 胎胚代码到当前可用量的预览账本
     * @return 状态组最终目标量
     */
    private int resolveSameMaterialSpecialGroupTargetQty(
            LhScheduleContext context,
            SkuScheduleDTO ledgerSku,
            int groupDemandQty,
            Map<String, Integer> embryoAvailableQtyMap) {
        int targetQty = Math.max(0, groupDemandQty);
        if (Objects.isNull(context) || Objects.isNull(ledgerSku)
                || !context.getEmbryoStockHardTargetMaterialSet().contains(
                this.buildNormalizedMaterialStatusKey(ledgerSku))) {
            return targetQty;
        }
        Integer skuQuotaQty = context.getEmbryoStockSkuQuotaMap().get(
                this.buildNormalizedMaterialStatusKey(ledgerSku));
        if (Objects.nonNull(skuQuotaQty)) {
            targetQty = Math.min(targetQty, Math.max(0, skuQuotaQty));
        }
        if (StringUtils.isNotEmpty(ledgerSku.getEmbryoCode())) {
            Integer embryoAvailableQty = embryoAvailableQtyMap.get(ledgerSku.getEmbryoCode());
            if (Objects.nonNull(embryoAvailableQty)) {
                targetQty = Math.min(targetQty, Math.max(0, embryoAvailableQty));
                embryoAvailableQtyMap.put(
                        ledgerSku.getEmbryoCode(),
                        Math.max(0, embryoAvailableQty - targetQty));
            }
        }
        return targetQty;
    }

    /**
     * 预览最终账本同步前各胎胚仍可供X/T使用的数量。
     *
     * <p>同一胎胚的正规续作结果会先于新建X/T结果扣账，因此先从组级账本余量中扣除
     * 当前已存在且命中胎胚硬目标的结果量，防止专用状态链绕过既有胎胚库存约束。</p>
     *
     * @param context 排程上下文
     * @return 胎胚代码到专用状态链可用量的映射
     */
    private Map<String, Integer> buildSameMaterialSpecialEmbryoAvailableQtyMap(
            LhScheduleContext context) {
        Map<String, Integer> availableQtyMap = new LinkedHashMap<String, Integer>(4);
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getEmbryoStockConsumeLedgerMap())) {
            return availableQtyMap;
        }
        context.getEmbryoStockConsumeLedgerMap().values().stream()
                .filter(Objects::nonNull)
                .filter(ledger -> StringUtils.isNotEmpty(ledger.getEmbryoCode()))
                .forEach(ledger -> availableQtyMap.put(
                        ledger.getEmbryoCode(),
                        Math.max(0, Objects.nonNull(ledger.getRemainQty())
                                ? ledger.getRemainQty() : 0)));
        for (LhScheduleResult result : context.getScheduleResultList()) {
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            if (!this.isPureContinuousResult(result) || Objects.isNull(sourceSku)
                    || StringUtils.isEmpty(sourceSku.getEmbryoCode())
                    || !context.getEmbryoStockHardTargetMaterialSet().contains(
                    this.buildNormalizedMaterialStatusKey(sourceSku))
                    || !availableQtyMap.containsKey(sourceSku.getEmbryoCode())) {
                continue;
            }
            availableQtyMap.computeIfPresent(
                    sourceSku.getEmbryoCode(),
                    (key, availableQty) -> Math.max(
                            0, availableQty - ShiftFieldUtil.resolveScheduledQty(result)));
        }
        return availableQtyMap;
    }

    /**
     * 解析X/T的首次正日计划日期。
     *
     * <p>只读取原始dayPlanQty，不读取会在排程过程中持续扣减的remainingQty。
     * 当前窗口账本未覆盖未来正计划日时，复用项目提前生产日期解析器继续查找。</p>
     *
     * @param context 排程上下文
     * @param sku X/T来源SKU
     * @return 首次正计划日期；未找到返回null
     */
    private LocalDate resolveSameMaterialSpecialFirstPlanDate(
            LhScheduleContext context,
            SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return null;
        }
        LocalDate firstPlanDate = null;
        if (!CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry
                    : sku.getDailyPlanQuotaMap().entrySet()) {
                if (Objects.nonNull(entry.getKey()) && Objects.nonNull(entry.getValue())
                        && entry.getValue().getDayPlanQty() > 0) {
                    if (Objects.isNull(firstPlanDate) || entry.getKey().isBefore(firstPlanDate)) {
                        firstPlanDate = entry.getKey();
                    }
                }
            }
        }
        if (Objects.nonNull(firstPlanDate)) {
            return firstPlanDate;
        }
        LocalDate scheduleDate = Objects.nonNull(context) && Objects.nonNull(context.getScheduleDate())
                ? context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate() : null;
        /*
         * 当前月历史欠产大于0说明首次正计划日已经到达，但窗口账本只覆盖T日至T+2，
         * 无法再看到更早dayN。此时以T日作为补排准入日，仍从T日中班执行首次切换。
         */
        if (Objects.nonNull(scheduleDate) && Math.max(0, sku.getMonthlyHistoryShortageQty()) > 0) {
            return scheduleDate;
        }
        return EarlyProductionChecker.resolveFirstFuturePlanDate(context, sku, scheduleDate);
    }

    /**
     * 查找首次正计划日期对应的中班位置。
     *
     * @param shifts 排程窗口班次
     * @param firstPlanDate 首次正计划日期
     * @return 列表下标；窗口内不存在时返回-1
     */
    private int findSameMaterialSpecialEligibilityShiftPosition(
            List<LhShiftConfigVO> shifts,
            LocalDate firstPlanDate) {
        if (CollectionUtils.isEmpty(shifts) || Objects.isNull(firstPlanDate)) {
            return -1;
        }
        LhShiftConfigVO firstShift = shifts.get(0);
        if (Objects.nonNull(firstShift) && Objects.nonNull(firstShift.getWorkDate())) {
            LocalDate windowStartDate = firstShift.getWorkDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            if (firstPlanDate.isBefore(windowStartDate)) {
                return 0;
            }
        }
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            if (Objects.isNull(shift) || !shift.isAfternoonShift()
                    || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            LocalDate workDate = shift.getWorkDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            if (!workDate.isBefore(firstPlanDate)) {
                return position;
            }
        }
        return -1;
    }

    /**
     * 解析同物料状态链指定结果在班次剩余时间内的真实可用产能。
     *
     * @param context 排程上下文
     * @param result 当前正规或X/T结果
     * @param shift 当前班次
     * @param cursorStartTime 班内游标；为空表示从班次可排起点开始
     * @param cleaningWindowList 当前游标后仍生效的清洗窗口
     * @return 扣除停机、清洗、保养和班次管控后的产能
     */
    private int resolveSameMaterialStatusShiftCapacity(
            LhScheduleContext context,
            LhScheduleResult result,
            LhShiftConfigVO shift,
            Date cursorStartTime,
            List<MachineCleaningWindowDTO> cleaningWindowList) {
        if (Objects.isNull(context) || Objects.isNull(result) || Objects.isNull(shift)
                || Objects.isNull(result.getLhTime()) || result.getLhTime() <= 0) {
            return 0;
        }
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                context, shift, cursorStartTime);
        if (Objects.isNull(control) || !control.isCanSchedule()) {
            return 0;
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                Objects.nonNull(result.getMouldQty()) ? result.getMouldQty() : 0);
        int shiftCapacity = Objects.nonNull(result.getSingleMouldShiftQty())
                ? Math.max(0, result.getSingleMouldShiftQty()) : 0;
        if (shiftCapacity <= 0) {
            return 0;
        }
        List<MachineMaintenanceWindowDTO> maintenanceWindowList =
                this.resolveMachineMaintenanceWindowList(context, result.getLhMachineCode());
        int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                context.getDevicePlanShutList(), cleaningWindowList, maintenanceWindowList,
                result.getLhMachineCode(), control.getEffectiveStartTime(), control.getEffectiveEndTime(),
                shiftCapacity, result.getLhTime(), mouldQty,
                ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_LOSS_QTY,
                        LhScheduleConstant.DRY_ICE_LOSS_QTY),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_DURATION_HOURS,
                        LhScheduleConstant.DRY_ICE_DURATION_HOURS),
                shift, ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context),
                ScheduleTypeEnum.CONTINUOUS.getCode(),
                context.getParamIntValue(LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY,
                        LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY));
        int capacityBeforeCapsuleReplacement = ShiftProductionControlUtil.deductCapacityByControl(
                control, shiftMaxQty, mouldQty);
        // 后置补量只能使用扣除换胶囊损失后的产能，避免把正式落班时已扣的固定2条重新补回。
        return capsuleReplacementRuleService.resolveReplacementShiftCapacityUpperLimit(
                context, result, shift, capacityBeforeCapsuleReplacement);
    }

    /**
     * 解析班内真实可排起点。
     *
     * @param context 排程上下文
     * @param shift 当前班次
     * @param cursorStartTime 班内游标
     * @return 可排起点；当前班不可排时返回null
     */
    private Date resolveSameMaterialStatusEffectiveStartTime(
            LhScheduleContext context,
            LhShiftConfigVO shift,
            Date cursorStartTime) {
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                context, shift, cursorStartTime);
        return Objects.nonNull(control) && control.isCanSchedule()
                ? control.getEffectiveStartTime() : null;
    }

    /**
     * 按停机、清洗、保养窗口推导班次内真实完工时刻。
     *
     * @param context 排程上下文
     * @param result 当前结果
     * @param shift 当前班次
     * @param effectiveStartTime 实际起排时刻
     * @param allocationQty 本次分配量
     * @param shiftCapacity 当前剩余时间可排产能
     * @param cleaningWindowList 与本段产能计算相同的清洗窗口
     * @return 实际完工时刻
     */
    private Date resolveSameMaterialStatusPlanEndTime(
            LhScheduleContext context,
            LhScheduleResult result,
            LhShiftConfigVO shift,
            Date effectiveStartTime,
            int allocationQty,
            int shiftCapacity,
            List<MachineCleaningWindowDTO> cleaningWindowList) {
        if (Objects.isNull(effectiveStartTime) || Objects.isNull(shift)
                || allocationQty <= 0 || shiftCapacity <= 0) {
            return null;
        }
        List<MachineMaintenanceWindowDTO> maintenanceWindowList =
                this.resolveMachineMaintenanceWindowList(context, result.getLhMachineCode());
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                context, shift, effectiveStartTime);
        if (Objects.isNull(control) || !control.isCanSchedule()) {
            return null;
        }
        return ShiftCapacityResolverUtil.resolveShiftPlanEndTime(
                context.getDevicePlanShutList(), cleaningWindowList, maintenanceWindowList,
                result.getLhMachineCode(), effectiveStartTime, control.getEffectiveEndTime(),
                allocationQty, shiftCapacity, context, result, shift);
    }

    /**
     * 按既有模数规则收敛X/T班次量，同时保证最后一个班次严格排完真实剩余量。
     *
     * @param context 排程上下文
     * @param specialSku X/T来源SKU
     * @param remainingQty 真实剩余量
     * @param shiftCapacity 当前班次剩余产能
     * @param mouldQty 使用模数
     * @return 本班分配量
     */
    private int resolveSameMaterialSpecialShiftQty(
            LhScheduleContext context,
            SkuScheduleDTO specialSku,
            int remainingQty,
            int shiftCapacity,
            Integer mouldQty) {
        int allocationQty = Math.min(Math.max(0, remainingQty), Math.max(0, shiftCapacity));
        int normalizedQty = this.getTargetScheduleQtyResolver().resolveAllocatedShiftQty(
                context, specialSku, allocationQty, shiftCapacity,
                Objects.nonNull(mouldQty) ? mouldQty : 0);
        /*
         * 普通排产按模数规整；本规则明确要求收尾班次严格按剩余量排产，不能因向上取整
         * 会突破余量就整班跳过。仅在中心方法返回量超过真实余量时，回落到精确余量。
         */
        return normalizedQty <= 0 || normalizedQty > allocationQty
                ? allocationQty : normalizedQty;
    }

    /**
     * 确保日计划账本可记录本状态链已经落地的实际X/T数量。
     *
     * <p>首次正计划日只负责准入；开始后必须连续消费实际余量，不能因后续dayN为0被截断。
     * 因此只扩充运行态remainingQty，不修改原始dayPlanQty。</p>
     *
     * @param sku X/T来源SKU
     * @param allocatedQty 本窗口实际分配量
     */
    private void ensureSameMaterialSpecialDailyQuota(
            SkuScheduleDTO sku,
            int allocatedQty) {
        if (Objects.isNull(sku) || allocatedQty <= 0
                || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return;
        }
        int shortageQty = allocatedQty
                - SkuDailyPlanQuotaUtil.sumRemainingQty(sku.getDailyPlanQuotaMap());
        if (shortageQty <= 0) {
            return;
        }
        LocalDate firstPlanDate = this.resolveSameMaterialSpecialFirstPlanDate(null, sku);
        SkuDailyPlanQuotaDTO quota = sku.getDailyPlanQuotaMap().get(firstPlanDate);
        if (Objects.isNull(quota)) {
            quota = sku.getDailyPlanQuotaMap().values().stream()
                    .filter(Objects::nonNull)
                    .findFirst().orElse(null);
        }
        if (Objects.nonNull(quota)) {
            quota.setRemainingQty(Math.max(0, quota.getRemainingQty()) + shortageQty);
            SkuDailyPlanQuotaUtil.refreshRollingFields(sku.getDailyPlanQuotaMap());
        }
    }

    /**
     * 判断前一滚动窗口是否已在同机台执行过同物料X/T切换。
     *
     * <p>只有历史结果带有专用状态链标记时才视为本规则的跨窗口延续；普通X/T续作结果
     * 不能作为依据，避免首次切换错误跳过正规4条。</p>
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param machineCode 承接机台编码
     * @return true-历史已切换；false-本窗口首次切换
     */
    private boolean hasHistoricalSameMaterialSpecialSwitch(
            LhScheduleContext context,
            String materialCode,
            String machineCode) {
        return this.hasHistoricalSameMaterialSpecialSwitch(
                context, materialCode, machineCode, null);
    }

    /**
     * 判断前一滚动窗口是否已在同机台启动指定产品状态的专用切换。
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param machineCode 承接机台编码
     * @param productStatus 指定产品状态；为空时匹配任一X/T状态
     * @return true-历史已切换；false-本窗口首次切换
     */
    private boolean hasHistoricalSameMaterialSpecialSwitch(
            LhScheduleContext context,
            String materialCode,
            String machineCode,
            String productStatus) {
        if (Objects.isNull(context)) {
            return false;
        }
        return this.containsSameMaterialSpecialResult(
                context.getPreviousScheduleResultList(), materialCode, machineCode, productStatus);
    }

    /**
     * 判断结果列表是否存在指定物料、机台的专用状态链X/T排产。
     *
     * @param results 待检查结果
     * @param materialCode 物料编码
     * @param machineCode 机台编码
     * @param productStatus 指定产品状态；为空时匹配任一X/T状态
     * @return true-存在有效X/T结果
     */
    private boolean containsSameMaterialSpecialResult(
            List<LhScheduleResult> results,
            String materialCode,
            String machineCode,
            String productStatus) {
        if (CollectionUtils.isEmpty(results)) {
            return false;
        }
        return results.stream().anyMatch(result -> Objects.nonNull(result)
                && StringUtils.equals(materialCode, result.getMaterialCode())
                && StringUtils.equals(machineCode, result.getLhMachineCode())
                && this.isTrialOrMassTrialStatus(result.getProductStatus())
                && (StringUtils.isEmpty(productStatus)
                || StringUtils.equals(this.normalizeProductStatus(productStatus),
                this.normalizeProductStatus(result.getProductStatus())))
                && this.isPureContinuousResult(result)
                && this.containsSameMaterialStatusContinuationAnalysis(result)
                && ShiftFieldUtil.resolveScheduledQty(result) > 0);
    }

    /**
     * 判断结果任一有效班次是否带有同物料多状态续作链标记。
     *
     * @param result 排程结果
     * @return true-带有专用状态链标记；false-普通结果
     */
    private boolean containsSameMaterialStatusContinuationAnalysis(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return false;
        }
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            String analysis = ShiftFieldUtil.getShiftAnalysis(result, shiftIndex);
            if (StringUtils.contains(
                    analysis,
                    LhScheduleConstant.SAME_MATERIAL_STATUS_CONTINUATION_ANALYSIS)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 写入或更新“跨窗口延续并锁定原机台”的未排结果。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @param remainingQty 跨窗口未排量
     */
    private void appendSameMaterialStatusContinuationUnscheduledResult(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int remainingQty) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getMaterialCode()) || remainingQty <= 0) {
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (Objects.nonNull(existing)) {
            int oldUnscheduledQty = Objects.nonNull(existing.getUnscheduledQty())
                    ? Math.max(0, existing.getUnscheduledQty()) : 0;
            // 同一原始需求的多机台副本共享组级剩余量，禁止按机台重复累计。
            existing.setUnscheduledQty(Math.max(oldUnscheduledQty, remainingQty));
            unscheduledResultCollector.updateReason(
                    context, sku, existing,
                    UnscheduledReasonEnum.CONTINUATION_LOCKED_REMAINING,
                    SAME_MATERIAL_STATUS_CONTINUATION_REASON,
                    "remainingQty=" + remainingQty);
            return;
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMonthPlanVersion(sku.getMonthPlanVersion());
        unscheduled.setProductionVersion(sku.getProductionVersion());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setSpecDesc(sku.getSpecDesc());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduled.setUnscheduledQty(remainingQty);
        unscheduled.setUnscheduledReason(SAME_MATERIAL_STATUS_CONTINUATION_REASON);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 判断产品状态是否为试制X或量试T。
     *
     * @param productStatus 产品状态
     * @return true-X/T；false-其他状态
     */
    private boolean isTrialOrMassTrialStatus(String productStatus) {
        String normalizedStatus = this.normalizeProductStatus(productStatus);
        return StringUtils.equals(TrialStatusEnum.TRIAL.getCode(), normalizedStatus)
                || StringUtils.equals(TrialStatusEnum.MASS_TRIAL.getCode(), normalizedStatus);
    }

    /**
     * 归一化产品状态，空状态继续按项目既有口径视为正规S。
     *
     * @param productStatus 原产品状态
     * @return 归一化产品状态
     */
    private String normalizeProductStatus(String productStatus) {
        String trimmedStatus = StringUtils.trimToEmpty(productStatus);
        return StringUtils.isEmpty(trimmedStatus)
                ? TrialStatusEnum.FORMAL.getCode() : trimmedStatus;
    }

    /**
     * 构建来源SKU的“物料编码+归一化产品状态”复合键。
     *
     * @param sku 来源SKU
     * @return 复合键；SKU为空时返回空串
     */
    private String buildNormalizedMaterialStatusKey(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return "";
        }
        return this.buildNormalizedMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus());
    }

    /**
     * 构建“物料编码+归一化产品状态”复合键。
     *
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @return 复合键
     */
    private String buildNormalizedMaterialStatusKey(
            String materialCode,
            String productStatus) {
        return MonthPlanDateResolver.buildMaterialStatusKey(
                materialCode, this.normalizeProductStatus(productStatus));
    }

    @Override
    public void scheduleNewSpecs(LhScheduleContext context,
                                 IMachineMatchStrategy machineMatch,
                                 IMouldChangeBalanceStrategy mouldChangeBalance,
                                 IFirstInspectionBalanceStrategy inspectionBalance,
                                 ICapacityCalculateStrategy capacityCalculate) {
        // 续作策略不处理新增规格排产，空实现
    }

    /**
     * 识别单机或多物理机台硫化余量收尾，优先遵循前置降模冻结身份。
     * 不扩大到胎胚硬目标、仅补欠产或同物料多状态专用链。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param results 同SKU续作结果
     * @return 是否适用整窗守恒分摊
     */
    private boolean isContinuationRemainderFinish(LhScheduleContext context, SkuScheduleDTO sourceSku,
                                                List<LhScheduleResult> results) {
        // 降模节奏下无法清量的来源身份在前置决策冻结，时间下机补量不得反向取消降模。
        if (context.getContinuationTimedReductionSkus().contains(sourceSku)) {
            return false;
        }
        // 月计划已进入终末需求时，无降模需求的原机仍保留原终末清量路径。
        boolean terminalDemand = Objects.nonNull(sourceSku) && sourceSku.getOriginalWindowPlanQty() > 0
                && Objects.nonNull(context.getWindowEndDate())
                && Objects.isNull(EarlyProductionChecker.resolveFirstFutureOriginalPlanDate(
                        context, sourceSku, context.getWindowEndDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate()));
        // 既有收尾事实和终末余量共用守恒清量；强制资源边界仍由真实容量画像限制。
        return Objects.nonNull(sourceSku)
                && !sourceSku.isStrictNewSpecShortageOnly() && sourceSku.getSurplusQty() > 0
                && (this.hasEndingResult(results) || terminalDemand) && !CollectionUtils.isEmpty(results)
                && !this.hasSurplusEndingStatusSwitchDemand(context, sourceSku)
                && results.stream().noneMatch(result ->
                this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result));
    }

    /**
     * 在旧收尾及降模改变数量前，按前后结构存在性、转产及前结构正式窗口证据冻结原机、真实需求和既有增机资格。
     * 该专用流程仅使用原dayN资格，新增净欠产追补不反向授予原机截短身份。
     *
     * @param context 尚未执行本规则限量的上下文
     * @param shifts 本轮正式班次
     */
    private void freezeStructureEndingContinuations(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        Map<String, List<LhScheduleResult>> groups = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                .collect(Collectors.groupingBy(result -> MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus()), LinkedHashMap::new, Collectors.toList()));
        Map<String, ContinuationEndingDecision> decisionsByStructure = new HashMap<>();
        for (Map.Entry<String, List<LhScheduleResult>> entry : groups.entrySet()) {
            if (context.getStructureEndingContinuationStates().containsKey(entry.getKey())
                    || context.getUnfulfilledStructureEndingSkuKeys().contains(entry.getKey())) {
                continue;
            }
            SkuScheduleDTO source = this.resolveResultSourceSku(context, entry.getValue().get(0));
            if (source == null || source.isMountedSurplusContinuationOnly()
                    || this.hasSurplusEndingStatusSwitchDemand(context, source)) {
                continue;
            }
            String structureName = source.getStructureName();
            ContinuationEndingDecision decision = decisionsByStructure.computeIfAbsent(structureName,
                    name -> StructureEndingContinuationPolicy.evaluateContinuationEnding(context, name));
            if (decision.getSkipReason() != null) {
                PriorityTraceLogHelper.appendProcessLog(context, "结构非收尾，跳过续作增机回补",
                        String.format("工厂=%s，日期=%s，批次=%s，物料=%s，状态=%s，结构=%s，关联前结构=%s，ENDING_TIME=%s，原因=%s",
                                context.getFactoryCode(), context.getScheduleDate(), context.getBatchNo(),
                                source.getMaterialCode(), source.getProductStatus(), structureName,
                                context.getStructureContinuationPreviousStructureMap().get(structureName),
                                decision.getEndingTime(), decision.getSkipReason()));
                continue;
            }
            if (this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, source) <= 0) {
                continue;
            }
            StructureEndingContinuationState state = new StructureEndingContinuationState();
            state.setSourceSku(source);
            state.setEndingTime(decision.getEndingTime());
            state.setFirstDeadline(StructureEndingContinuationPolicy.firstDeadline(decision.getEndingShift()));
            state.setFinalDeadline(LhScheduleTimeUtil.addDays(state.getFirstDeadline(), 1));
            List<LhScheduleResult> originals = new ArrayList<>(entry.getValue());
            originals.sort(this.buildContinuationReduceRemoveComparator(context, source));
            state.setOriginalResults(originals);
            state.setOriginalRemainderEnding(this.isContinuationRemainderFinish(context, source, originals));
            state.setOriginalPhysicalMachines(originals.stream().map(result ->
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                    .collect(Collectors.toCollection(LinkedHashSet::new)));
            state.setOriginalMachineCount(state.getOriginalPhysicalMachines().size());
            int originalPlanned = originals.stream().mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
            int originalBudget = this.shouldUseActualSurplusForDayNCompensation(source)
                    ? source.getSurplusQty() : this.getTargetScheduleQtyResolver()
                            .previewProductionRemainingQty(context, source);
            if (originalBudget > originalPlanned) {
                this.freezeWindowExpansion(context, state, shifts);
            }
            structureEndingAdmissionService.freezeHistoricalEligibility(context, state);
            if (state.getOrdinaryAdditionalMachines() <= 0 && state.getHistoricalPlanIds().isEmpty()) {
                PriorityTraceLogHelper.appendProcessLog(context, "结构收尾续作保留原机",
                        String.format("工厂=%s，批次=%s，物料=%s，状态=%s，原机=%s，原排量=%s，原因=窗口内无有效增机需求",
                                context.getFactoryCode(), context.getBatchNo(), source.getMaterialCode(),
                                source.getProductStatus(), state.getOriginalPhysicalMachines(), originalPlanned));
                continue;
            }
            state.setOriginalSeeds(originals.stream().map(result -> BeanUtil.copyProperties(result,
                    LhScheduleResult.class))
                    .collect(Collectors.toList()));
            context.getStructureEndingContinuationStates().put(entry.getKey(), state);
            String detail = String.format("工厂=%s，日期=%s，批次=%s，物料=%s，状态=%s，结构=%s，前结构=%s，ENDING_TIME=%s，"
                            + "第一截止=%s，最终截止=%s，原机=%s，原排量=%s，原预算=%s，普通增机数=%s，生效日=%s，历史计划=%s",
                    context.getFactoryCode(), context.getScheduleDate(), context.getBatchNo(), source.getMaterialCode(),
                    source.getProductStatus(), source.getStructureName(),
                    context.getStructureContinuationPreviousStructureMap().get(source.getStructureName()),
                    state.getEndingTime(), state.getFirstDeadline(),
                    state.getFinalDeadline(), state.getOriginalPhysicalMachines(), originalPlanned, originalBudget,
                    state.getOrdinaryAdditionalMachines(), state.getFirstExpansionDate(), state.getHistoricalPlanIds());
            PriorityTraceLogHelper.appendProcessLog(context, "结构收尾续作资格冻结", detail);
            log.info("结构收尾续作资格冻结, {}", detail);
        }
        StructureEndingContinuationPolicy.rebuildHistoricalIndex(context);
    }

    /**
     * 在原机截短前按正式业务日冻结增机缺口。普通续作已释放的机台退出后续判断，停产保机仍占一份。
     *
     * @param context 普通续作已生成原机结果的上下文
     * @param state 尚未登记的物料状态及原物理机台
     * @param shifts 正式窗口班次
     */
    private void freezeWindowExpansion(LhScheduleContext context, StructureEndingContinuationState state,
            List<LhShiftConfigVO> shifts) {
        SkuScheduleDTO source = state.getSourceSku();
        EndingDeferredExpansionDecision deferred = SkuEndingDeferredExpansionPolicy.evaluate(context, source);
        if (deferred.isApplicable() && !deferred.needsExpansion()) {
            return;
        }
        List<LhScheduleResult> active = new ArrayList<>(state.getOriginalResults());
        List<LhScheduleResult> previousKept = Collections.emptyList();
        List<LhScheduleResult> previousHeld = Collections.emptyList();
        boolean strict = ProductionQuantityPolicy.from(source, false).isStrictUpperLimit();
        int remaining = source.resolveTargetScheduleQty();
        LocalDate lastDate = this.resolveShiftWorkDate(shifts.get(shifts.size() - 1));
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> day : this.groupShiftsByWorkDate(shifts).entrySet()) {
            LocalDate date = day.getKey();
            Set<String> released = DailyMachineExpansionPlanner.resolveReleasedDemandMachines(context, source, date);
            active.removeIf(result -> released.contains(
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())));
            int activeCount = this.countDistinctPhysicalMachineCount(active);
            int target = ShortageMachineDemandCalculator.resolveBaseMachineCount(
                    context, source.getMaterialCode(), source.getProductStatus(), date);
            int gap = target - activeCount;
            if (gap > 0 && (deferred.isApplicable() || DailyMachineExpansionPlanner.hasBasePlanNextDayDemand(
                    this.lhDailyMouldCalcService, context, source, date, activeCount))) {
                if (state.getFirstExpansionDate() == null) {
                    state.setFirstExpansionDate(date);
                    state.setOriginalMachineCount(activeCount);
                }
                int allowed = deferred.isApplicable() ? 1 : gap;
                state.getOrdinaryAdditionalByDate().put(date, allowed);
                state.setOrdinaryAdditionalMachines(Math.max(state.getOrdinaryAdditionalMachines(), allowed));
                state.setDeferredExpansion(deferred.isApplicable());
            }
            // 末日已经完成缺口判断，后续原机基线无需再推演。
            if (date.equals(lastDate)) {
                break;
            }
            // 原机足以全部保留时无需选机；只有当日实际需要减机才试算保留和保机集合。
            if (activeCount > this.resolveContinuationDayMinimumMachineCount(context, source, date, active)) {
                ContinuationDayReduction decision = this.selectContinuationDayReduction(context, source, active,
                        date, remaining, strict, previousKept, previousHeld);
                previousKept = decision.keptResults;
                previousHeld = decision.stopHoldResults;
                active = this.mergeContinuationOccupiedResults(active, previousKept, previousHeld);
            } else {
                previousKept = active;
                previousHeld = Collections.emptyList();
            }
            remaining = Math.max(0, remaining - this.sumScheduledQtyByShifts(active, day.getValue()));
        }
    }

    /**
     * 登记新规则的原机组，胎胚保留冻结份额，普通增机沿原真实余量口径准备同一账本。
     *
     * @param context 原机限量前的正式上下文
     * @param state 已确认增机资格及原机身份
     */
    private void prepareStructureEndingContinuationGroup(LhScheduleContext context,
            StructureEndingContinuationState state) {
        SkuScheduleDTO source = state.getSourceSku();
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, source)) {
            this.prepareEmbryoFinishGroup(context, source, state.getOriginalResults());
            return;
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (state.isOriginalRemainderEnding()) {
            // 保留原余量收尾的合法归整目标与副本身份，只替换之后的错班分量算法。
            this.prepareRemainderFinishGroup(context, source, state.getOriginalResults(), shifts);
            return;
        }
        if (state.getOriginalResults().size() > 1
                && !state.isOriginalRemainderEnding()) {
            // 本规则只替换余量错班，原dayN降模选机和时间下机请求仍在原数量基线下产生。
            this.applyMultiMachineEndingTargetRule(context, source, state.getOriginalResults());
            this.raiseMultiMachineContinuationTargetFloor(context, source, state.getOriginalResults(), shifts);
            if (!this.reduceEndingContinuationToSingleMachineWhenCovered(context, source, state
                    .getOriginalResults(), shifts)) {
                this.reduceContinuationMachinesByWorkDate(context, source, state.getOriginalResults(), shifts);
            }
            state.getOriginalResults().forEach(result -> {
                Integer boundary = context.getContinuousReducedMachineReleaseBoundaryShiftIndex(result
                        .getLhMachineCode());
                if (boundary != null) {
                    state.getOriginalReleaseShiftBounds().put(result.getLhMachineCode(), boundary);
                }
            });
        }
        if (this.shouldUseActualSurplusForDayNCompensation(source)) {
            this.getTargetScheduleQtyResolver().applyProductionTargetState(
                    context, source, source.getSurplusQty(), "结构收尾续作沿用既有增机真实需求");
        }
        ContinuationRemainderFinishGroup group = new ContinuationRemainderFinishGroup();
        group.setSourceSku(source);
        group.setOriginalResults(new ArrayList<>(state.getOriginalResults()));
        group.setParticipatingResults(new ArrayList<>(state.getOriginalResults()));
        group.setStopHoldResults(Collections.emptyList());
        context.getContinuationRemainderFinishGroups().add(group);
        // 在日标准、均衡及原错班之前建立保护；后续统一计算真实产能并扣账。
        context.getContinuationSurplusEndingAllocatedResults().addAll(state.getOriginalResults());
    }

    /**
     * 由晚下机原机优先承接合法数量，第一步不执行旧余量节点错班。
     *
     * @param profiles 按原下机优先级排列且已受硬截止约束的真实容量
     * @param budget 本SKU合法预算
     * @param deadline 本阶段生产上限
     * @return 与原机顺序一致的独立数量和释放事实
     */
    private ContinuationFinishScheduleResult allocateStructureEndingOriginals(
            List<ContinuationEndingMachineProfile> profiles, int budget, Date deadline) {
        int[] quantities = this.allocateStructureEndingQuantities(profiles, budget);
        int remaining = budget - java.util.Arrays.stream(quantities).sum();
        List<ContinuationMachineFinishPlan> plans = new ArrayList<>(profiles.size());
        for (int position = 0; position < profiles.size(); position++) {
            ContinuationEndingMachineProfile profile = profiles.get(position);
            int quantity = quantities[position];
            ContinuationMachineFinishPlan plan = new ContinuationMachineFinishPlan();
            plan.setPlanQty(quantity);
            plan.setFinishShiftIndex(quantity > 0 ? profile.productionEndingShift(quantity) : null);
            plan.setFinishTime(quantity > 0 ? profile.completionTime(quantity) : null);
            plan.setOfflineTime(profile.switchReadyTime(quantity));
            plan.setFinishDeadline(deadline);
            plan.setFinishRule("结构收尾续作阶段限量");
            plan.setFinishState(remaining == 0 ? ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED
                    : ContinuationMachineFinishPlan.FinishState.FORCED_RELEASE);
            plans.add(plan);
        }
        ContinuationFinishScheduleResult result = new ContinuationFinishScheduleResult();
        result.setMachinePlans(plans);
        result.setRemainingQty(remaining);
        result.setDiagnostic("原下机优先级反向承接，真实容量和数量单位约束，不执行旧错班");
        return result;
    }

    /**
     * 复用精确可达性求最大合法总量，优先下机原机取最小可行份额，避免异质模数留下可排尾量。
     *
     * @param profiles 按下机优先级从高到低排列的真实时间轴
     * @param budget 本次未消费预算
     * @return 与时间轴一致的分量向量
     * @throws IllegalStateException 原有精确搜索未完成时抛出，不能把未完成伪装成无产能
     */
    private int[] allocateStructureEndingQuantities(List<ContinuationEndingMachineProfile> profiles, int budget) {
        return this.allocateOriginalQuantities(profiles, budget, new int[profiles.size()]);
    }

    /**
     * 按各物理机优先量求合法分配，同时保证最大可排总量。
     *
     * @param profiles 已按优先顺序排列的容量画像
     * @param budget 同组可分配量
     * @param preferred 各原机优先承接量
     * @return 对应每个物理机台的合法分配量
     * @throws IllegalStateException 数量可达性计算未完成时抛出
     */
    private int[] allocateOriginalQuantities(List<ContinuationEndingMachineProfile> profiles, int budget,
            int[] preferred) {
        if (profiles.isEmpty()) {
            return new int[0];
        }
        int[][] capacities = profiles.stream().map(ContinuationEndingMachineProfile::getCapacities)
                .toArray(int[][]::new);
        int[] multiples = profiles.stream().mapToInt(ContinuationEndingMachineProfile::getMultiple).toArray();
        int[] maximum = profiles.stream().mapToInt(profile -> profile.floorQuantity(Math.max(0, budget))).toArray();
        ContinuationEndingQuantityReachability reachability = new
                ContinuationEndingQuantityReachability(capacities, multiples);
        int[] allocated = reachability.allocate(Math.max(0, budget), new int[profiles.size()], maximum, preferred);
        if (allocated == null) {
            throw new IllegalStateException("原机续作数量分配未完成：" + reachability.getDiagnostic());
        }
        return allocated;
    }

    /**
     * 已接管需求仅生成一份共享账本补偿副本，保留冻结增机台数及日期供独立步骤使用。
     *
     * @param context 第一步正式扣账后的上下文
     * @param source 原续作需求
     */
    private void appendStructureEndingCompensation(LhScheduleContext context, SkuScheduleDTO source) {
        StructureEndingContinuationState state = StructureEndingContinuationPolicy.state(context, source);
        if (this.hasContinuousCompensationSku(context, source)) {
            return;
        }
        int remaining = this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, source);
        if (remaining <= 0) {
            return;
        }
        LocalDate firstDate = state.getFirstExpansionDate();
        int firstDayGap = state.getOrdinaryAdditionalByDate().getOrDefault(firstDate, 0);
        SkuScheduleDTO candidate = this.copyContinuousCompensationSku(context, source, remaining,
                firstDayGap, firstDate, state.getOriginalMachineCount(),
                state.getOriginalMachineCount() + firstDayGap, firstDayGap,
                this.resolveContinuationDayPlanQtyByDate(context, source, firstDate), null);
        if (state.getLegalTargetQty() != null) {
            candidate.setTargetScheduleQty(state.getLegalTargetQty());
        }
        candidate.setEndingDeferredExpansion(state.isDeferredExpansion());
        context.getNewSpecSkuList().add(candidate);
    }

    /**
     * 复核全部冻结原机后统一计算后缀分量，原前缀不参与重排，调用方用完整快照原子提交。
     *
     * @param context 全部新增尝试结束后的实时上下文
     * @param skuKey 冻结物料状态键
     * @return 实际回补增量；没有合法后缀或提交未通过时为零
     */
    public int appendStructureEndingOriginalMachines(LhScheduleContext context, String skuKey) {
        StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(skuKey);
        if (state == null || state.isCompleted()) {
            return 0;
        }
        boolean whole = LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, state.getSourceSku());
        Map<String, List<LhScheduleResult>> originals = state.getOriginalResults().stream().collect(Collectors
                .groupingBy(
                result -> whole ? LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())
                        : result.getLhMachineCode(), LinkedHashMap::new, Collectors.toList()));
        StructureEndingResourceIndex resources = new StructureEndingResourceIndex(context);
        Map<String, LhScheduleResult> frozenSeeds = state.getOriginalSeeds().stream().collect(Collectors.toMap(
                LhScheduleResult::getLhMachineCode, seed -> seed, (first, duplicate) -> first, LinkedHashMap::new));
        List<StructureEndingBackfillUnit> units = new ArrayList<>();
        for (List<LhScheduleResult> sides : originals.values()) {
            StructureEndingBackfillUnit unit = this.buildStructureEndingBackfillUnit(context, state, sides,
                    frozenSeeds, resources);
            if (unit != null) {
                units.add(unit);
            }
        }
        // 前两步均已正式扣账，不能再把新增结果当作“未消费固定量”重复扣除胎胚预算。
        int budget = this.getTargetScheduleQtyResolver().previewEffectiveProductionRemainingQty(context, state
                .getSourceSku());
        List<ContinuationEndingMachineProfile> profiles = units.stream().map(unit -> unit.profile)
                .collect(Collectors.toList());
        int[] quantities = this.allocateStructureEndingQuantities(profiles, budget);
        int total = java.util.Arrays.stream(quantities).sum();
        // 已排前缀是不可改变的常数；后缀按相同下机顺序最小化高优先级原机份额。
        // 精确可达性同时考虑所有原机模数，避免逐机贪心留下本可由其他原机承接的尾量。
        for (int position = units.size() - 1; position >= 0; position--) {
            if (quantities[position] > 0 && !this.commitStructureEndingBackfillUnit(
                    context, state, units.get(position), quantities[position])) {
                return 0;
            }
        }
        this.refreshStructureEndingContinuationFacts(context, skuKey);
        context.rebuildScheduledMachineCountMaps(context.getScheduleWindowShifts());
        context.setMouldResourceContext(null);
        PriorityTraceLogHelper.appendProcessLog(context, "结构收尾原机增量回补",
                String.format("工厂=%s，日期=%s，批次=%s，物料=%s，状态=%s，可回补原机=%s，"
                                + "追加起点=%s，截止=%s，增量=%s，累计=%s，剩余=%s",
                        context.getFactoryCode(), context.getScheduleDate(), context.getBatchNo(),
                        state.getSourceSku().getMaterialCode(), state.getSourceSku().getProductStatus(),
                        units.stream().map(unit -> this.joinMachineCodes(unit.originals)).collect(Collectors.toList()),
                        units.stream().map(unit -> unit.start).collect(Collectors.toList()), state.getFinalDeadline(),
                        java.util.Arrays.toString(quantities), state.getOriginalCommittedQuantities(),
                        this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, state
                                .getSourceSku())));
        return total;
    }

    /**
     * 用冻结模具和节拍构造原机后缀产能，只忽略第一步技术释放投影。
     *
     * @param context 当前真实资源和前缀
     * @param state 原机与截止身份
     * @param originals 同一单控生产单位的原结果
     * @param frozenSeeds 按运行机台预建的只读原始产能索引
     * @param resources 本组统一资源版本索引
     * @return 合法后缀单元；不能承接时为空
     */
    private StructureEndingBackfillUnit buildStructureEndingBackfillUnit(LhScheduleContext context,
            StructureEndingContinuationState state, List<LhScheduleResult> originals,
            Map<String, LhScheduleResult> frozenSeeds, StructureEndingResourceIndex resources) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        boolean paired = LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context,
                originals.get(0).getLhMachineCode())
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, state.getSourceSku());
        if ((paired && originals.size() != 2)
                || originals.stream().map(LhScheduleResult::getLhMachineCode).distinct().count() != originals.size()) {
            return null;
        }
        Map<String, Date> cutoffs = new LinkedHashMap<>();
        List<LhScheduleResult> seeds = new ArrayList<>(originals.size());
        Date unitStart = shifts.get(0).getShiftStartDateTime();
        for (LhScheduleResult original : originals) {
            LhScheduleResult frozen = frozenSeeds.get(original.getLhMachineCode());
            if (frozen == null) {
                return null;
            }
            Date start = resources.isLive(original)
                    ? this.resolveLastPositiveProductionEndTime(original) : null;
            Date originalStart = capacitySupport.resolveRedistributeStartTime(frozen, shifts);
            if (start == null || start.before(originalStart)) {
                start = originalStart;
            }
            unitStart = start.after(unitStart) ? start : unitStart;
            Date cutoff = this.resolveStructureEndingBackfillCutoff(context, state, original, originals, resources);
            if (cutoff == null) {
                return null;
            }
            cutoffs.put(original.getLhMachineCode(), cutoff);
            seeds.add(BeanUtil.copyProperties(frozen, LhScheduleResult.class));
        }
        final Date start = unitStart;
        if (!start.before(state.getFinalDeadline()) || cutoffs.values().stream().anyMatch(cutoff -> !start
                .before(cutoff))) {
            return null;
        }
        List<LhScheduleResult> fullSeeds = seeds.stream()
                .map(seed -> BeanUtil.copyProperties(seed, LhScheduleResult.class)).collect(Collectors.toList());
        for (LhScheduleResult seed : seeds) {
            this.clearShiftPlanQty(seed, shifts);
            // 产能内核读取首个开始字段作为真实起点；零量种子不进入正式结果或消费账本。
            ShiftFieldUtil.setShiftPlanQty(seed, shifts.get(0).getShiftIndex(), 0, start, null);
        }
        ContinuationEndingMachineProfile profile = capacitySupport.buildMachineProfile(context, seeds, shifts,
                cutoffs, Collections.emptySet(), true, null, true);
        ContinuationEndingMachineProfile fullProfile = capacitySupport.buildMachineProfile(context, fullSeeds, shifts,
                cutoffs, Collections.emptySet(), true, null, true);
        if (profile == null || fullProfile == null) {
            return null;
        }
        // 后缀不能重新领取一份日标准班产，累计班次量仍以原起点的完整产能为上限。
        for (int position = 0; position < shifts.size(); position++) {
            final int shiftIndex = shifts.get(position).getShiftIndex();
            int prefix = originals.stream().filter(resources::isLive).mapToInt(original -> this
                    .resolveShiftPlanQty(original, shiftIndex)).sum();
            int available = Math.max(0, fullProfile.getCapacities()[position] - prefix);
            profile.getCapacities()[position] = Math.min(profile.getCapacities()[position],
                    available / profile.getMultiple() * profile.getMultiple());
        }
        for (LhScheduleResult original : originals) {
            Date occupied = this.resolveStructureEndingNextOccupation(context, original, originals, resources);
            if (occupied != null) {
                profile.restrictToReleaseDeadline(occupied);
            }
        }
        return new StructureEndingBackfillUnit(originals, seeds, profile, start);
    }

    /**
     * 逐侧只消费新增量，并把新增凭证并入原结果；失败由整组快照恢复。
     *
     * @param context 原子提交内的上下文
     * @param state 冻结需求
     * @param unit 已复核的后缀单元
     * @param quantity 该物理生产单位的合法新增量
     * @return 实际消费和计划量严格一致时为真
     */
    private boolean commitStructureEndingBackfillUnit(LhScheduleContext context,
            StructureEndingContinuationState state, StructureEndingBackfillUnit unit, int quantity) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        List<LhScheduleResult> originals = unit.originals;
        List<LhScheduleResult> seeds = unit.seeds;
        ContinuationEndingMachineProfile profile = unit.profile;
        profile.writePlan(seeds, quantity);
        int sideQuantity = quantity / originals.size();
        for (int side = 0; side < originals.size(); side++) {
            LhScheduleResult original = originals.get(side);
            LhScheduleResult delta = seeds.get(side);
            SkuScheduleDTO source = this.resolveResultSourceSku(context, original);
            if (source == null) {
                source = state.getSourceSku();
            }
            ContinuousProductionConsumption.Before before = ContinuousProductionConsumption.captureBefore(source,
                    this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, source));
            context.getContinuationSurplusEndingAllocatedResults().add(delta);
            context.getScheduleResultSourceSkuMap().put(delta, source);
            try {
                this.consumeContinuousBlockToDailyQuota(context, source, delta, shifts);
            } finally {
                context.getContinuationSurplusEndingAllocatedResults().remove(delta);
                context.getScheduleResultSourceSkuMap().remove(delta);
            }
            ContinuousProductionConsumption added = before.complete(source,
                    this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, source));
            if (ShiftFieldUtil.resolveScheduledQty(delta) != sideQuantity || added.getProductionQty() != sideQuantity) {
                return false;
            }
            this.mergeStructureEndingDelta(context, state, original, delta, source, added);
        }
        return true;
    }

    /**
     * 一次原机后缀试算的局部输入，只有整个分量方案验证后才提交。
     */
    private static final class StructureEndingBackfillUnit {
        /**
         * 不可重排的原结果身份。
         */
        private final List<LhScheduleResult> originals;
        /**
         * 只写入本次新增量的临时结果。
         */
        private final List<LhScheduleResult> seeds;
        /**
         * 已核对设备、机台及模具的后缀容量。
         */
        private final ContinuationEndingMachineProfile profile;
        /**
         * 不早于原已排前缀结束的起点。
         */
        private final Date start;

        /**
         * 保存同一次资源复核的局部计算输入。
         *
         * @param originals 原结果
         * @param seeds 增量副本
         * @param profile 后缀容量
         * @param start 后缀起点
         */
        private StructureEndingBackfillUnit(List<LhScheduleResult> originals, List<LhScheduleResult> seeds,
                ContinuationEndingMachineProfile profile, Date start) {
            this.originals = originals;
            this.seeds = seeds;
            this.profile = profile;
            this.start = start;
        }
    }

    /**
     * 解析原机回补的硬生产截止，零量清理或阶段一释放投影不作为业务退出依据。
     *
     * @param context 当前结果、设备及时间下机决定
     * @param state 原机身份与最终生产上限
     * @param original 待回补的原侧结果
     * @param own 当前生产单位的原结果
     * @param resources 本次资源索引
     * @return 最早硬截止；资源身份无法证明仍合法时为空
     */
    private Date resolveStructureEndingBackfillCutoff(LhScheduleContext context,
            StructureEndingContinuationState state, LhScheduleResult original, List<LhScheduleResult> own,
            StructureEndingResourceIndex resources) {
        String code = original.getLhMachineCode();
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(code);
        if (machine == null || context.isContinuousStopHoldMachine(code)) {
            return null;
        }
        Date occupied = this.resolveStructureEndingNextOccupation(context, original, own, resources);
        if (StringUtils.isNotBlank(machine.getCurrentMaterialCode())
                && !StringUtils.equals(original.getMaterialCode(), machine.getCurrentMaterialCode()) &&
                        occupied == null) {
            return null;
        }
        Date cutoff = capacitySupport.earlier(state.getFinalDeadline(), occupied);
        cutoff = capacitySupport.earlier(cutoff, this.getMaintenanceScheduleService()
                .resolveForceDownCutoffTime(machine));
        OffMachineDecision timed = context.getTimedMachineOffDecisionMap().get(original);
        if (timed != null) {
            cutoff = capacitySupport.earlier(cutoff, timed.getOccupancyEndTime());
        } else if (state.getOriginalReleaseShiftBounds().containsKey(code)) {
            int boundary = state.getOriginalReleaseShiftBounds().get(code);
            Date release = context.getScheduleWindowShifts().stream()
                    .filter(shift -> shift.getShiftIndex() == boundary).map(LhShiftConfigVO::getShiftEndDateTime)
                    .findFirst().orElse(context.getScheduleWindowShifts().get(0).getShiftStartDateTime());
            cutoff = capacitySupport.earlier(cutoff, release);
        }
        MachineCleaningWindowDTO sandBlast = context.getOnlySandBlastContinuationReleaseWindowMap().get(code);
        if (sandBlast != null) {
            cutoff = capacitySupport.earlier(cutoff, sandBlast.getCleanStartTime());
        }
        ContinuationTemporaryFaultTransferEvent fault = context
                .getContinuationTemporaryFaultTransferEventMap().get(code);
        if (fault != null) {
            cutoff = capacitySupport.earlier(cutoff, fault.getFaultStartTime());
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(code);
        if (event != null) {
            if (event.isFixedHistoricalCutover()) {
                cutoff = capacitySupport.earlier(cutoff, event.getPlannedShiftStartTime());
            }
            cutoff = capacitySupport.earlier(cutoff, event.getForcedHandoffReleaseTime());
        }
        return cutoff;
    }

    /**
     * 使用本次资源索引查询同机或同模具的最早其他占用，保持原单控粒度。
     *
     * @param context 原机SKU的冻结模式
     * @param original 原结果
     * @param own 允许追加的原生产单位
     * @param resources 当前结果及分配的只读索引
     * @return 最早正式后续占用；没有相关占用时为空
     */
    private Date resolveStructureEndingNextOccupation(LhScheduleContext context,
            LhScheduleResult original, List<LhScheduleResult> own, StructureEndingResourceIndex resources) {
        StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(
                MonthPlanDateResolver.buildMaterialStatusKey(original.getMaterialCode(), original.getProductStatus()));
        boolean whole = state != null && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context,
                state.getSourceSku());
        return resources.nextOccupation(original, own, whole);
    }

    /**
     * 合并已经单独扣账的后缀，保留原前缀字段、来源身份及原消费凭证。
     *
     * @param context 原子提交中的上下文
     * @param state 冻结原机状态
     * @param original 原结果，可能此前因零量清理移出列表
     * @param delta 本次已扣账后缀
     * @param source 与原账本绑定的来源
     * @param consumption 本次实际消费凭证
     */
    private void mergeStructureEndingDelta(LhScheduleContext context, StructureEndingContinuationState state,
            LhScheduleResult original, LhScheduleResult delta, SkuScheduleDTO source,
            ContinuousProductionConsumption consumption) {
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            int index = shift.getShiftIndex();
            Integer increment = ShiftFieldUtil.getShiftPlanQty(delta, index);
            if (increment == null || increment <= 0) {
                continue;
            }
            Integer previous = ShiftFieldUtil.getShiftPlanQty(original, index);
            int prefix = previous == null ? 0 : previous;
            Date start = prefix > 0 ? ShiftFieldUtil.getShiftStartTime(original, index)
                    : ShiftFieldUtil.getShiftStartTime(delta, index);
            ShiftFieldUtil.setShiftPlanQty(original, index, Math.addExact(prefix, increment),
                    start, ShiftFieldUtil.getShiftEndTime(delta, index));
        }
        context.getContinuousProductionConsumptionMap().merge(original, consumption,
                ContinuousProductionConsumption::append);
        context.getContinuationSurplusEndingAllocatedResults().add(original);
        context.getScheduleResultSourceSkuMap().put(original, source);
        if (context.getScheduleResultList().stream().noneMatch(result -> result == original)) {
            context.getScheduleResultList().add(original);
        }
        List<LhScheduleResult> assignments = new ArrayList<>(context.getMachineAssignmentMap()
                .getOrDefault(original.getLhMachineCode(), Collections.emptyList()));
        if (assignments.stream().noneMatch(result -> result == original)) {
            assignments.add(original);
            context.getMachineAssignmentMap().put(original.getLhMachineCode(), assignments);
        }
        this.refreshResultSummary(context, original, context.getScheduleWindowShifts());
        context.registerContinuousReducedMachineReleaseBoundary(original.getLhMachineCode(),
                this.resolveLastPlannedShiftIndex(original));
        state.getOriginalCommittedQuantities().merge(
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(original.getLhMachineCode()),
                consumption.getProductionQty(), Integer::sum);
    }

    /**
     * 以累计实排量更新原机快照与最终缺口，技术释放不推导SKU已经完成。
     *
     * @param context 已提交增机或原机后缀的上下文
     * @param skuKey 冻结物料状态键
     */
    public void refreshStructureEndingContinuationFacts(LhScheduleContext context, String skuKey) {
        StructureEndingContinuationState state = context.getStructureEndingContinuationStates().get(skuKey);
        if (state == null) {
            return;
        }
        int remaining = this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, state
                .getSourceSku());
        Map<String, Integer> cumulative = new LinkedHashMap<>();
        StructureEndingResourceIndex resources = new StructureEndingResourceIndex(context);
        for (LhScheduleResult original : state.getOriginalResults()) {
            boolean live = resources.isLive(original);
            int quantity = live ? ShiftFieldUtil.resolveScheduledQty(original) : 0;
            cumulative.merge(LhSingleControlMachineUtil.resolvePhysicalMachineCode(original.getLhMachineCode()),
                    quantity, Integer::sum);
            ContinuationEndingAllocationSnapshot snapshot = context.getContinuationSurplusEndingSnapshotMap()
                    .get(original);
            if (snapshot == null && quantity == 0) {
                continue;
            }
            if (snapshot == null) {
                snapshot = new ContinuationEndingAllocationSnapshot();
                snapshot.setGroupKey(this.buildReduceMouldGroupKey(original, state.getSourceSku()));
            } else {
                snapshot = BeanUtil.copyProperties(snapshot, ContinuationEndingAllocationSnapshot.class);
            }
            snapshot.setShiftQuantities(context.getScheduleWindowShifts().stream()
                    .mapToInt(shift -> live ? this.resolveShiftPlanQty(original, shift.getShiftIndex()) : 0).toArray());
            snapshot.setProductionStartTime(quantity > 0 ? this.resolveFirstPlannedShiftStartTime(original) : null);
            Date end = quantity > 0 ? this.resolveLastPositiveProductionEndTime(original) : null;
            snapshot.setProductionEndTime(end);
            snapshot.setFinishDeadline(state.getFinalDeadline());
            snapshot.setFinishRule("结构收尾续作累计分量");
            snapshot.setFinishState(remaining == 0 ? ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED
                    : ContinuationMachineFinishPlan.FinishState.FORCED_RELEASE);
            if (end != null) {
                Date ready = ShiftCapacityResolverUtil.resolveCapsuleReplacementReadyTime(context,
                        original.getLhMachineCode(), end);
                OffMachineDecision timed = context.getTimedMachineOffDecisionMap().get(original);
                if (timed != null && timed.getOccupancyEndTime() != null) {
                    ready = timed.getOccupancyEndTime();
                }
                snapshot.setReleaseTime(ready);
                original.setIsEnd(remaining == 0 ? "1" : "0");
                original.setSpecEndTime(ready);
                original.setTdaySpecEndTime(ready);
                // 后料已正式占用时只更新原结果，不覆盖后料的在机终态或模具释放。
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(original.getLhMachineCode());
                if (machine != null && this.resolveStructureEndingNextOccupation(
                        context, original, state.getOriginalResults(), resources) == null) {
                    this.applyMachineStateFromResult(context, machine, original, null);
                    machine.setEstimatedEndTime(ready);
                    machine.setEnding(remaining == 0);
                    Date releaseTime = ready;
                    LhMouldCodeUtil.splitMouldCode(original.getMouldCode()).forEach(mould ->
                            context.getPreScheduledMouldReleaseTimeMap().put(mould, releaseTime));
                }
            }
            context.getContinuationSurplusEndingSnapshotMap().put(original, snapshot);
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                    .get(original.getLhMachineCode());
            if (event != null && event.isRemainderFinishDeferred()
                    && this.resolveStructureEndingNextOccupation(context, original, state
                            .getOriginalResults(), resources) == null) {
                this.syncRemainderFinishPreviousAlternateRelease(context, event);
            }
            if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, state.getSourceSku())) {
                context.getSharedEmbryoStockEndingMachineQuotaMap().put(original, quantity);
                context.getSharedEmbryoStockEndingMachineReleaseMap().put(original, snapshot.getReleaseTime());
            }
        }
        state.setOriginalCommittedQuantities(cumulative);
        context.getContinuationRemainderFinishGroups().stream()
                .filter(group -> StringUtils.equals(skuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                        group.getSourceSku().getMaterialCode(), group.getSourceSku().getProductStatus())))
                .filter(group -> group.getOriginalMachineFinishPlan() != null)
                .forEach(group -> group.getOriginalMachineFinishPlan().setRemainingQty(remaining));
    }

    /**
     * 同物料正规切X/T属于锁机恢复专用链，不把其待衔接量作为可自由转移的收尾余量。
     * @param context 上下文
     * @param sourceSku 来源SKU
     * @return 是否存在当前物料的状态切换任务
     */
    private boolean hasSurplusEndingStatusSwitchDemand(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        return StringUtils.equals(TrialStatusEnum.FORMAL.getCode(), this.normalizeProductStatus(sourceSku.getProductStatus()))
                && !CollectionUtils.isEmpty(context.getNewSpecSkuList())
                && context.getNewSpecSkuList().stream().anyMatch(sku -> Objects.nonNull(sku)
                && StringUtils.equals(sku.getMaterialCode(), sourceSku.getMaterialCode())
                && this.isTrialOrMassTrialStatus(sku.getProductStatus())
                && this.resolveSameMaterialSpecialPendingQty(sku) > 0);
    }

    /**
     * 余量收尾保留已准入的实际续作机台，不再按月计划目标台数降模或新增停产保机身份。
     * 已有维护、停产保机及强制交替边界仍由后续真实容量画像约束。
     *
     * @param context 上下文
     * @param sourceSku 来源SKU
     * @param results 原始结果
     * @param shifts 真实班次
     */
    private void prepareRemainderFinishGroup(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results, List<LhShiftConfigVO> shifts) {
        this.prepareRemainderFinishGroup(context, sourceSku, results, shifts, false);
    }

    /**
     * 构造原机组，历史前料须在严格目标和参与集合写入上下文前证明本窗可完成。
     *
     * @param context 当前窗口和真实设备视图
     * @param sourceSku 共享消费账本的来源
     * @param results 原机结果
     * @param shifts 正式窗口班次
     * @param requireWindowFinish 是否以本窗清量作为保机条件
     * @return 已登记正式收尾组或指定机时间下机请求时返回真
     */
    private boolean prepareRemainderFinishGroup(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results, List<LhShiftConfigVO> shifts, boolean requireWindowFinish) {
        List<LhScheduleResult> participatingResults = new ArrayList<>(results);
        if (requireWindowFinish) {
            // 同组可能含按历史身份恢复的前料，只用原始MES确认的生产侧证明窗口能力。
            Set<String> wholeSides = this.resolveWholeSingleControlMachineCodes(context, results);
            participatingResults.removeIf(result -> !this.matchesOnlineBefore(context, sourceSku, result.getLhMachineCode())
                    || (wholeSides.contains(result.getLhMachineCode()) && !this.matchesOnlineBefore(context, sourceSku,
                    LhSingleControlMachineUtil.resolvePairMachineCode(result.getLhMachineCode()))));
            if (participatingResults.isEmpty()) {
                log.info("前日交替前料按月计划降模，MES无完整生产单元, 工厂={}, 批次={}, 物料={}, 状态={}, 原机={}",
                        context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                        sourceSku.getProductStatus(), this.joinMachineCodes(results));
                return false;
            }
        }
        int strictTargetQty = this.resolveRemainderFinishTargetQty(context, sourceSku, participatingResults);
        participatingResults.sort(this.buildContinuationReduceRemoveComparator(context, sourceSku));
        ContinuationRemainderFinishGroup group = new ContinuationRemainderFinishGroup();
        group.setSourceSku(sourceSku);
        group.setOriginalResults(new ArrayList<>(results));
        group.setParticipatingResults(participatingResults);
        group.setStopHoldResults(Collections.emptyList());
        if (requireWindowFinish) {
            int remaining = this.getTargetScheduleQtyResolver().previewOrdinaryRemainingAtTarget(
                    context, sourceSku, strictTargetQty);
            int budget = this.resolveOriginalFinishBudget(context, sourceSku, results, remaining);
            group.setFinalTargetQty(remaining);
            Map<LocalDate, List<LhShiftConfigVO>> days = this.groupShiftsByWorkDate(shifts);
            int physicalCount = this.countDistinctPhysicalMachineCount(participatingResults);
            boolean retainOriginals = this.shouldRetainOriginalsBeforeHandoff(context, sourceSku, participatingResults,
                    this.resolveShiftWorkDate(shifts.get(0)), days.keySet(), physicalCount);
            // 已准入且月计划要求留机时，先按真实设备边界错开；后料通过正式释放链承接。
            if (!retainOriginals && this.tryDesignatedTimedHandoff(context, group, shifts,
                    strictTargetQty, budget, false)) {
                return true;
            }
            boolean positiveReduction = !retainOriginals && physicalCount > 1 && days.keySet().stream().anyMatch(day ->
                    this.hasPositiveReductionTarget(context, sourceSku, day, physicalCount));
            if (positiveReduction) {
                Map<LocalDate, ContinuationDayReduction> monthly = this.buildMonthlyReductionPlan(
                        context, sourceSku, results, shifts, days, false);
                if (!monthly.isEmpty()) {
                    this.reduceContinuationMachinesByWorkDate(context, sourceSku, results, shifts, monthly);
                    return true;
                }
            }
            int shortfall;
            Map<String, Date> repairEndings = this.resolveRemainderRepairEndings(context, group, shifts);
            try (LhRepairEndingDeferralPolicy.Scope scope = LhRepairEndingDeferralPolicy.openContinuationScope(
                    context, group, repairEndings)) {
                shortfall = this.calculateRepairCheckedFinishPlan(context, group, shifts, budget, false, scope, repairEndings)
                        .plan.getRemainingQty();
                String route = "原机错开收尾";
                if (shortfall > 0) {
                    route = retainOriginals ? "复核指定机可用前缀" : "月计划逐日降模";
                }
                String decision = String.format("工厂=%s, 批次=%s, T日=%s, 物料=%s, 状态=%s, 原机=%s, "
                                + "待排=%s, 试排=%s, 缺口=%s, 分流=%s", context.getFactoryCode(), context.getBatchNo(),
                        this.resolveShiftWorkDate(shifts.get(0)), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                        this.joinMachineCodes(participatingResults), budget, budget - shortfall, shortfall, route);
                PriorityTraceLogHelper.appendProcessLog(context, "前日交替前料窗口试排", decision);
                log.info("前日交替前料窗口试排, {}", decision);
            }
            if (shortfall > 0) {
                return retainOriginals && this.tryDesignatedTimedHandoff(context, group, shifts,
                        strictTargetQty, budget, true);
            }
        }
        this.applyOriginalGroupTarget(context, sourceSku, results, strictTargetQty, "续作余量归整后节点收尾严格上限");
        context.getContinuationRemainderFinishGroups().add(group);
        // 提前屏蔽日标准和旧胎胚均衡，不能等新结果提交后才标记。
        context.getContinuationSurplusEndingAllocatedResults().addAll(results);
        String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, T日=%s, 实际物理机台数=%s, "
                        + "参与机台=%s, 原始余量=%s, 合法总目标=%s, 数量规则=实际模数及单控配对，历史身份不豁免, "
                        + "规则=余量收尾不按月计划目标台数降模",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                this.resolveShiftWorkDate(shifts.get(0)), this.countDistinctPhysicalMachineCount(participatingResults),
                this.joinMachineCodes(participatingResults), sourceSku.getSurplusQty(), strictTargetQty);
        PriorityTraceLogHelper.appendProcessLog(context, "续作余量收尾参与机台", detail);
        log.info("续作余量收尾参与机台, {}", detail);
        return true;
    }

    /**
     * 判断月计划是否要求多台余量收尾原机从窗口首日继续生产。
     *
     * @param context 当前批次月计划及机台数快照
     * @param sku 历史交替前料
     * @param participants 已按实际在机身份核实的结果
     * @param firstDay 窗口首个业务日
     * @param productionDates 窗口业务日集合
     * @param physicalCount 已去重的原机数量
     * @return 首日要求保留全部原机且窗口内没有真实减机时返回真
     */
    private boolean shouldRetainOriginalsBeforeHandoff(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhScheduleResult> participants, LocalDate firstDay, Set<LocalDate> productionDates, int physicalCount) {
        String material = sku.getMaterialCode();
        String status = sku.getProductStatus();
        return physicalCount > 1 && MonthPlanDateResolver.resolveDayQty(context, material, status, firstDay) > 0
                && this.lhDailyMouldCalcService.hasRequiredMachineCount(context, material, status, firstDay)
                && this.lhDailyMouldCalcService.getRequiredMachineCount(context, material, status, firstDay) >= physicalCount
                && this.isContinuationRemainderFinish(context, sku, participants)
                && !this.hasContinuationReductionBeforePlanEnd(context, sku, productionDates, physicalCount);
    }

    /**
     * 判断已配置的当日目标是否要求减机并保留生产机。
     *
     * @param context 本批原始月计划机台数快照
     * @param sku 续作物料状态
     * @param day 对应业务日
     * @param physicalCount 实际参与的物理机台数
     * @return 目标要求部分退出时返回真
     */
    private boolean hasPositiveReductionTarget(LhScheduleContext context, SkuScheduleDTO sku,
            LocalDate day, int physicalCount) {
        if (!this.lhDailyMouldCalcService.hasRequiredMachineCount(context, sku.getMaterialCode(),
                sku.getProductStatus(), day)) {
            return false;
        }
        int target = this.lhDailyMouldCalcService.getRequiredMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(), day);
        return target > 0 && target < physicalCount;
    }

    /**
     * 同步原机各来源副本到同一合法目标，已消费量沿用统一账本。
     *
     * @param context 排程上下文
     * @param sourceSku 原机组来源
     * @param results 原机结果
     * @param strictTargetQty 整组归整后的目标
     * @param reason 账本变更原因
     */
    private void applyOriginalGroupTarget(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results, int strictTargetQty, String reason) {
        // 同组结果可能引用不同SKU副本，必须同步控量身份，防止后处理按旧副本再次补量。
        Set<SkuScheduleDTO> sourceSkus = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(results.size() + 1));
        sourceSkus.add(sourceSku);
        results.stream().map(result -> this.resolveResultSourceSku(context, result))
                .filter(Objects::nonNull).forEach(sourceSkus::add);
        for (SkuScheduleDTO alias : sourceSkus) {
            this.applySurplusEndingStrictTarget(context, alias, strictTargetQty, reason);
        }
    }

    /**
     * 按交接顺序保留前料前缀，由交接后实际续排的物理机承接共享余量。
     *
     * @param context 历史动作及本批统一账本
     * @param group 已按实际在机身份筛选的原机组
     * @param shifts 真实班次
     * @param target 整组合法目标
     * @param budget 扣除已消费与组外固定量后的净预算
     * @param retainOriginals 月计划留机且普通错开试排仍有缺口时，承接机也受自身指定节点限制
     * @return 已登记指定机时间下机请求时返回真
     */
    private boolean tryDesignatedTimedHandoff(LhScheduleContext context, ContinuationRemainderFinishGroup group,
            List<LhShiftConfigVO> shifts, int target, int budget, boolean retainOriginals) {
        List<LhScheduleResult> participants = group.getParticipatingResults();
        if (budget <= 0 || participants.size() < 2) {
            return false;
        }
        SkuScheduleDTO sku = group.getSourceSku();
        Map<String, LhShiftConfigVO> boundaries = this.resolveDesignatedHandoffShifts(context, sku,
                group.getOriginalResults(), participants, shifts);
        if (boundaries.isEmpty()) {
            return false;
        }
        Map<String, Date> nextActions = new HashMap<>();
        List<ContinuationEndingMachineProfile> profiles = this.buildOriginalFinishProfiles(context, group, shifts,
                false, this.resolveSurplusEndingOccupiedCutoffs(context, group.getOriginalResults(), shifts, nextActions),
                Collections.emptySet(), Collections.emptyMap());
        List<ContinuationEndingMachineProfile> carriers = new ArrayList<>();
        List<TimedMachineOffRequest> requests = new ArrayList<>(boundaries.size());
        Map<TimedMachineOffRequest, ContinuationEndingMachineProfile> prefixProfiles = new IdentityHashMap<>();
        for (ContinuationEndingMachineProfile profile : profiles) {
            String code = profile.getOriginals().get(0).getLhMachineCode();
            LhShiftConfigVO shift = boundaries.get(LhSingleControlMachineUtil.resolvePhysicalMachineCode(code));
            if (shift == null) {
                carriers.add(profile);
                continue;
            }
            TimedMachineOffRequest request = new TimedMachineOffRequest();
            request.setProfile(profile);
            request.setSourceSku(sku);
            request.setStartDate(this.resolveShiftWorkDate(shift));
            request.setDesignatedHandoffShift(shift);
            request.setReductionProductionAllocated(true);
            if (timedMachineOffShiftService.hasFixedRelease(context, request)) {
                return false;
            }
            ContinuationEndingMachineProfile prefix = profile.copyForCalculation();
            prefix.restrictToReleaseDeadline(shift.getShiftStartDateTime());
            prefixProfiles.put(request, prefix);
            requests.add(request);
        }
        if (requests.isEmpty()) {
            return false;
        }
        // 同班申请同时判断。若最后一批退出后无人续排，保留该批作末台，再核对前面的交接。
        requests.sort(Comparator.comparingInt(request -> request.getDesignatedHandoffShift().getShiftIndex()));
        Map<LocalDate, List<LhShiftConfigVO>> days = this.groupShiftsByWorkDate(shifts);
        boolean monthlyReduction = !retainOriginals && this.hasContinuationReductionBeforePlanEnd(
                context, sku, days.keySet(), this.countDistinctPhysicalMachineCount(participants));
        while (!requests.isEmpty()) {
            int lastShift = requests.get(requests.size() - 1).getDesignatedHandoffShift().getShiftIndex();
            if (!carriers.isEmpty()) {
                List<ContinuationEndingMachineProfile> ordered = new ArrayList<>(profiles.size());
                requests.stream().map(prefixProfiles::get).forEach(ordered::add);
                ordered.addAll(carriers);
                if (monthlyReduction) {
                    Map<LocalDate, ContinuationDayReduction> plan = this.planMonthlyReduction(context, sku,
                            participants, shifts, days, false, requests, ordered, target, budget);
                    if (!plan.isEmpty()) {
                        // 历史身份恢复的占位行没有实际在机产能，避免初排量残留并消费同一预算。
                        for (LhScheduleResult row : group.getOriginalResults()) {
                            if (!participants.contains(row)) {
                                this.clearShiftPlanQty(row, shifts);
                                this.refreshResultSummary(context, row, shifts);
                            }
                        }
                        this.reduceContinuationMachinesByWorkDate(context, sku, participants, shifts, plan);
                        return true;
                    }
                } else if (this.allocateDesignatedHandoff(context, group, shifts, target, budget,
                        nextActions, requests, ordered, lastShift)) {
                    return true;
                }
            }
            while (!requests.isEmpty()
                    && requests.get(requests.size() - 1).getDesignatedHandoffShift().getShiftIndex() == lastShift) {
                TimedMachineOffRequest last = requests.remove(requests.size() - 1);
                // 留机试排仍有缺口时，不能借用下游将被交替截掉的产能。
                carriers.add(retainOriginals ? prefixProfiles.get(last) : last.getProfile());
            }
        }
        return false;
    }

    /**
     * 按指定班初裁量，确认最后一次交接后仍有实际正量，再提交整组及释放请求。
     *
     * @param context 本批排程上下文
     * @param group 同物料状态的续作原机组
     * @param shifts 窗口实际班次
     * @param target 前料合法目标
     * @param budget 扣除固定计划和已消费量后的净预算
     * @param nextActions 既定动作时刻
     * @param requests 按班次排列的指定机请求
     * @param ordered 指定机前缀画像及其余物理机完整画像
     * @param lastShift 本轮最晚交接班次
     * @return 已提交机台交接时返回真
     */
    private boolean allocateDesignatedHandoff(LhScheduleContext context, ContinuationRemainderFinishGroup group,
            List<LhShiftConfigVO> shifts, int target, int budget, Map<String, Date> nextActions,
            List<TimedMachineOffRequest> requests, List<ContinuationEndingMachineProfile> ordered, int lastShift) {
        int[] preferred = new int[ordered.size()];
        for (int index = 0; index < requests.size(); index++) {
            preferred[index] = ordered.get(index).floorQuantity(budget);
        }
        int[] quantities = this.allocateOriginalQuantities(ordered, budget, preferred);
        boolean continues = false;
        for (int index = requests.size(); index < ordered.size(); index++) {
            if (quantities[index] > 0 && ordered.get(index).productionEndingShift(quantities[index]) >= lastShift) {
                continues = true;
                break;
            }
        }
        if (!continues) {
            return false;
        }
        SkuScheduleDTO sku = group.getSourceSku();
        this.applyOriginalGroupTarget(context, sku, group.getOriginalResults(), target, "历史指定时间下机共享余量");
        if (!this.commitSurplusEndingAllocation(context, sku, group.getOriginalResults(), ordered,
                quantities, shifts, nextActions, Collections.emptyList(), null)) {
            throw new IllegalStateException("历史指定时间下机分配未通过整组数量或时间校验");
        }
        context.getTimedMachineOffRequests().addAll(requests);
        String groupKey = this.buildReducedContinuationKey(sku);
        context.getReducedContinuationGroupKeySet().add(groupKey);
        context.registerReducedContinuationGroupLastReleaseDate(groupKey,
                requests.get(requests.size() - 1).getStartDate());
        int remaining = budget - java.util.Arrays.stream(quantities).sum();
        String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 预算=%s, 指定机数=%s, 原机顺序=%s, 分配=%s, 剩余=%s",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), budget,
                requests.size(), ordered.stream().map(unit -> this.joinMachineCodes(unit.getOriginals()))
                        .collect(Collectors.toList()), java.util.Arrays.toString(quantities), remaining);
        PriorityTraceLogHelper.appendProcessLog(context, "其他原机续排，指定机按班次下机", detail);
        log.info("其他原机续排，指定机按班次下机, {}", detail);
        return true;
    }

    /**
     * 按物理机台归集有效异料交接班次，同台两侧以首个交接节点限制共同生产。
     *
     * @param context 本批历史事件和禁换时段
     * @param sku 前料身份
     * @param originals 全部原机行
     * @param participants 经实际在机及完整配对校验的行
     * @param shifts 当前窗口的合法业务班次
     * @return 指定机与交接班次；存在不适用的指定动作时为空
     */
    private Map<String, LhShiftConfigVO> resolveDesignatedHandoffShifts(LhScheduleContext context,
            SkuScheduleDTO sku, List<LhScheduleResult> originals, List<LhScheduleResult> participants,
            List<LhShiftConfigVO> shifts) {
        Map<String, LhShiftConfigVO> boundaries = new LinkedHashMap<>();
        for (LhScheduleResult side : originals) {
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                    .get(side.getLhMachineCode());
            if (event == null) {
                continue;
            }
            // 已有其他用途的指定侧不得按自由原机参与试排。
            if (!participants.contains(side) || !this.matchesAlternateBeforeEvent(sku, event)
                    || StringUtils.isBlank(event.getPlan().getAfterMaterialCode())
                    || StringUtils.equals(sku.getMaterialCode(), event.getPlan().getAfterMaterialCode())) {
                return Collections.emptyMap();
            }
            LhShiftConfigVO shift = shifts.stream().filter(item -> item.isAllowMouldChange()
                    && item.getShiftStartDateTime().equals(event.getPlannedShiftStartTime())
                    && !LhScheduleTimeUtil.isNoMouldChangeTime(context, item.getShiftStartDateTime()))
                    .findFirst().orElse(null);
            if (shift == null) {
                return Collections.emptyMap();
            }
            String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(side.getLhMachineCode());
            boundaries.merge(physical, shift, BinaryOperator.minBy(Comparator.comparing(LhShiftConfigVO::getShiftIndex)));
        }
        return boundaries;
    }

    /**
     * 在现有分组点登记胎胚收尾身份，保护原机占位，最终状态链完成后再解析可调整结果。
     *
     * @param context 冻结库存与现有原机结果
     * @param sourceSku 同物料状态唯一份额来源
     * @param results 当前实际续作原机，包含零量占位
     */
    private void prepareEmbryoFinishGroup(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results) {
        ContinuationRemainderFinishGroup group = new ContinuationRemainderFinishGroup();
        group.setEndingType(ContinuationRemainderFinishGroup.EndingType.EMBRYO_STOCK);
        group.setSourceSku(sourceSku);
        group.setFinalTargetQty(context.getSharedEmbryoStockEndingInitialQuotaMap().get(
                MonthPlanDateResolver.buildMaterialStatusKey(sourceSku.getMaterialCode(), sourceSku.getProductStatus())));
        group.setOriginalResults(new ArrayList<>(results));
        List<LhScheduleResult> participating = new ArrayList<>(results);
        participating.sort(this.buildContinuationReduceRemoveComparator(context, sourceSku));
        group.setParticipatingResults(participating);
        group.setStopHoldResults(Collections.emptyList());
        context.getContinuationRemainderFinishGroups().add(group);
        context.getContinuationSurplusEndingAllocatedResults().addAll(results);
    }

    /**
     * 重新确认胎胚收尾可调整的原机；状态链固定单元及已消费结果仅占用预算，不被整行覆盖。
     *
     * @param context 专用状态链已经完成的真实上下文
     * @param group 前置登记的胎胚类型及原机身份
     */
    private void refreshEmbryoFinishParticipants(LhScheduleContext context, ContinuationRemainderFinishGroup group) {
        boolean whole = LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, group.getSourceSku());
        Set<String> fixedUnits = context.getScheduleResultList().stream()
                .filter(this::containsSameMaterialStatusContinuationAnalysis)
                .map(result -> whole ? LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())
                        : result.getLhMachineCode())
                .collect(Collectors.toSet());
        Set<LhScheduleResult> live = Collections.newSetFromMap(new IdentityHashMap<>());
        live.addAll(context.getScheduleResultList());
        List<LhScheduleResult> adjustable = group.getParticipatingResults().stream()
                .filter(live::contains)
                .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                .filter(result -> !context.getContinuousProductionConsumptionMap().containsKey(result))
                .filter(result -> !fixedUnits.contains(whole
                        ? LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()) : result.getLhMachineCode()))
                .collect(Collectors.toList());
        group.setOriginalResults(new ArrayList<>(adjustable));
        group.setParticipatingResults(adjustable);
    }

    /**
     * 按实际物理机台的共同数量单位归整收尾总目标，避免奇数目标与双侧同量分配冲突。
     * 同组有独立单模承载时允许其消费奇数尾量；胎胚硬目标不进入本收尾链。
     *
     * @param context 本批机台、模数及来源快照
     * @param sourceSku 整组余量来源
     * @param results 已准入的原机续作结果
     * @return 可由整组数量单位表达的收尾总目标
     */
    private int resolveRemainderFinishTargetQty(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results) {
        return this.getTargetScheduleQtyResolver().resolveContinuationSurplusTargetQty(context, sourceSku, results);
    }

    /**
     * 按前置类型及冻结目标逐组计算公共收尾，已提交胎胚组保持幂等，禁止正式扣账后重算。
     *
     * @param context 排程上下文
     */
    @Override
    public void calculateContinuationRemainderFinish(LhScheduleContext context) {
        if (context.isContinuousDailyQuotaSynced()) {
            throw new IllegalStateException("续作账本已消费，禁止再次计算余量收尾");
        }
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        for (ContinuationRemainderFinishGroup group : context.getContinuationRemainderFinishGroups()) {
            // 已提交胎胚节点保持幂等；晚阶段设备变化沿消费记录恢复链处理，不重新分配整组。
            if (group.getEndingType() == ContinuationRemainderFinishGroup.EndingType.EMBRYO_STOCK
                    && Objects.nonNull(group.getOriginalMachineFinishPlan())) {
                continue;
            }
            this.calculateRemainderFinishGroup(context, group, shifts);
        }
    }

    /**
     * 在正式扣账前按类型解析预算，保护固定链后复用原节点计算并提交公共事实。
     *
     * @param context 排程上下文
     * @param group 已确定的续作机台集合及合法目标
     * @param shifts 真实窗口班次
     */
    private void calculateRemainderFinishGroup(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts) {
        SkuScheduleDTO sourceSku = group.getSourceSku();
        boolean embryoEnding = group.getEndingType() == ContinuationRemainderFinishGroup.EndingType.EMBRYO_STOCK;
        if (embryoEnding) {
            this.refreshEmbryoFinishParticipants(context, group);
        }
        int finalTargetQty = embryoEnding ? group.getFinalTargetQty()
                : Math.min(sourceSku.resolveTargetScheduleQty(),
                        this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, sourceSku));
        StructureEndingContinuationState endingState = StructureEndingContinuationPolicy.state(context, sourceSku);
        if (endingState != null) {
            if (endingState.getLegalTargetQty() == null) {
                endingState.setLegalTargetQty(finalTargetQty);
            }
            finalTargetQty = endingState.getLegalTargetQty();
        }
        int targetQty;
        if (embryoEnding) {
            targetQty = this.getTargetScheduleQtyResolver().resolveSharedEmbryoEndingBudget(
                    context, sourceSku, group.getOriginalResults());
        } else {
            targetQty = this.resolveOriginalFinishBudget(context, sourceSku, group.getOriginalResults(), finalTargetQty);
        }
        group.setFinalTargetQty(finalTargetQty);
        group.setAllocationBudgetQty(targetQty);
        if (group.getOriginalResults().isEmpty()) {
            // 全部原机已由专用链锁定或移除，只保留固定量与缺口，禁止重建旧引用覆盖恢复段。
            ContinuationFinishScheduleResult fixedPlan = new ContinuationFinishScheduleResult();
            fixedPlan.setMachinePlans(Collections.emptyList());
            fixedPlan.setRemainingQty(targetQty);
            group.setOriginalMachineFinishPlan(fixedPlan);
            group.setMachineProfiles(Collections.emptyList());
            group.setNextActions(Collections.emptyMap());
            PriorityTraceLogHelper.appendProcessLog(context, "胎胚收尾固定生产段核对",
                    String.format("工厂=%s, 日期=%s, 批次=%s, 物料=%s, 状态=%s, 总份额=%s, 待排预算=%s, 可调整原机=0",
                            context.getFactoryCode(), context.getScheduleDate(), context.getBatchNo(),
                            sourceSku.getMaterialCode(), sourceSku.getProductStatus(), finalTargetQty, targetQty));
            return;
        }
        boolean previousAlternateSegmentFinish = this.hasDeferredPreviousAlternateRelease(context, group);
        Map<String, Date> repairEndings = this.resolveRemainderRepairEndings(context, group, shifts);
        try (LhRepairEndingDeferralPolicy.Scope repairScope = LhRepairEndingDeferralPolicy.openContinuationScope(
                context, group, repairEndings)) {
            RemainderFinishCalculation calculation = this.calculateRepairCheckedFinishPlan(
                    context, group, shifts, targetQty, embryoEnding, repairScope, repairEndings);
            List<ContinuationEndingMachineProfile> profiles = calculation.profiles;
            ContinuationFinishScheduleResult calculated = calculation.plan;
            Map<String, Date> nextActions = calculation.nextActions;
            int dateOffset = calculation.dateOffset;
            int[] quantities = calculated.getMachinePlans().stream().mapToInt(ContinuationMachineFinishPlan::getPlanQty).toArray();
            if (!this.commitSurplusEndingAllocation(context, sourceSku, group.getOriginalResults(), profiles,
                    quantities, shifts, nextActions, group.getStopHoldResults(), calculated)) {
                throw new IllegalStateException("续作余量收尾结果未通过整组数量和时间校验");
            }
            // 冻结本轮合法总目标，后续补排或回裁只改变实际排量，不得改变最终缺口的比较基准。
            group.setFinalTargetQty(finalTargetQty);
            group.setOriginalMachineFinishPlan(calculated);
            group.setMachineProfiles(profiles);
            group.setNextActions(new HashMap<>(nextActions));
            // 只发布正式分配前已经证明的08:00维修豁免，失败或异常退出不生成执行事实。
            repairScope.commitAdmissionProofs();
            StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy
                    .state(context, sourceSku);
            if (structureEnding != null) {
                structureEnding.setFirstAllocated(true);
            }
            if (previousAlternateSegmentFinish) {
                String capacityDetail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 窗口截止=%s, "
                                + "原机待排目标=%s, 原机已分配=%s, 真实缺口=%s, 原机可完成=%s",
                        context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                        LhScheduleTimeUtil.formatDateTime(shifts.get(shifts.size() - 1).getShiftEndDateTime()), targetQty,
                        java.util.Arrays.stream(quantities).sum(), calculated.getRemainingQty(), calculated.getRemainingQty() == 0);
                PriorityTraceLogHelper.appendProcessLog(context, "历史交替续作原机完成能力", capacityDetail);
                log.info("历史交替续作原机完成能力, {}", capacityDetail);
            }
            this.recordRemainderFinishSnapshots(context, sourceSku, profiles, shifts, calculated);
            String detail = String.format("类型=%s, 总目标=%s, 物料=%s, 状态=%s, 日期偏移=%s, 预算=%s, 角色机台顺序=%s, 分配=%s, 数量归整单位=%s, 剩余=%s, 诊断=%s, "
                            + "规则口径=收尾日标准班产且保留此前前缀，历史交替不改变初始节点，兼容对调后消费真实释放",
                    group.getEndingType(), finalTargetQty, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), dateOffset, targetQty,
                    profiles.stream().map(profile -> this.joinMachineCodes(profile.getOriginals())).collect(Collectors.toList()),
                    java.util.Arrays.toString(quantities),
                    profiles.stream().map(ContinuationEndingMachineProfile::getMultiple).collect(Collectors.toList()),
                    calculated.getRemainingQty(), calculated.getDiagnostic());
            PriorityTraceLogHelper.appendProcessLog(context, "续作余量节点收尾", detail);
            log.info("续作余量节点收尾, {}", detail);
        }
    }

    /**
     * 从可消费余额中扣除同物料状态组外已经固定的排量。
     *
     * @param context 排程结果视图
     * @param sku 来源物料
     * @param originals 当前组可重新分配的结果
     * @param remaining 严格目标对应的未消费量
     * @return 原机可分配的净预算
     */
    private int resolveOriginalFinishBudget(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhScheduleResult> originals, int remaining) {
        int fixed = context.getScheduleResultList().stream()
                .filter(row -> StringUtils.equals(sku.getMaterialCode(), row.getMaterialCode())
                        && StringUtils.equals(sku.getProductStatus(), row.getProductStatus()))
                .filter(row -> !originals.contains(row)).mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
        return Math.max(0, remaining - fixed);
    }

    /**
     * 使用相同节点和维修延期证明计算原机方案，调用方决定是否提交。
     *
     * @param context 批次上下文
     * @param group 原机组
     * @param shifts 窗口班次
     * @param budget 组内待排量
     * @param embryoEnding 是否为胎胚份额收尾
     * @param scope 临时维修视图
     * @param repairEndings 已冻结的物理机台维修下机点
     * @return 满足维修约束的独立计算结果
     */
    private RemainderFinishCalculation calculateRepairCheckedFinishPlan(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts, int budget, boolean embryoEnding,
            LhRepairEndingDeferralPolicy.Scope scope, Map<String, Date> repairEndings) {
        RemainderFinishCalculation calculation;
        do {
            calculation = this.calculateRemainderFinishPlan(context, group, shifts, budget, embryoEnding, repairEndings);
        } while (scope.restoreUnprovenRepairs(calculation.profiles, calculation.plan));
        return calculation;
    }

    /**
     * 一次读取组内各物理机在窗口内的首个计划性维修。
     *
     * @param context 已装载实际设备计划的上下文
     * @param group 收尾参与机台及类型
     * @param shifts 有效排程窗口
     * @return 普通多机台余量收尾的维修下机点
     */
    private Map<String, Date> resolveRemainderRepairEndings(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts) {
        List<MdmDevicePlanShut> stops = context.readActualDevicePlanShuts();
        if (stops.isEmpty() || group.getEndingType() != ContinuationRemainderFinishGroup.EndingType.SURPLUS
                || group.getParticipatingResults().size() < 2
                || StructureEndingContinuationPolicy.state(context, group.getSourceSku()) != null) {
            return Collections.emptyMap();
        }
        Set<String> machines = group.getParticipatingResults().stream().map(LhScheduleResult::getLhMachineCode)
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode).collect(Collectors.toSet());
        if (machines.size() < 2) {
            return Collections.emptyMap();
        }
        Date start = shifts.get(0).getShiftStartDateTime();
        Date end = shifts.get(shifts.size() - 1).getShiftEndDateTime();
        Map<String, Date> repairEndings = new HashMap<>();
        for (MdmDevicePlanShut plan : stops) {
            if (plan == null || !MachineStopTypeEnum.PLANNED_REPAIR.getCode().equals(plan.getMachineStopType())
                    || plan.getBeginDate() == null || plan.getEndDate() == null
                    || !plan.getBeginDate().before(plan.getEndDate())
                    || plan.getBeginDate().before(start) || !plan.getBeginDate().before(end)) {
                continue;
            }
            String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(plan.getMachineCode());
            if (machines.contains(physical)) {
                repairEndings.merge(physical, plan.getBeginDate(), capacitySupport::earlier);
            }
        }
        return repairEndings;
    }

    /**
     * 按当前设备视图生成收尾计划，试算阶段只构造容量画像，不提交数量或资源。
     *
     * @param context 当前设备视图及资源状态
     * @param group 已冻结的原机收尾集合
     * @param shifts 合法窗口班次
     * @param targetQty 本组可分配预算
     * @param embryoEnding 是否使用胎胚份额收尾
     * @param repairEndings 按物理机台冻结的维修下机点
     * @return 与当前维修视图一致的独立计算结果
     */
    private RemainderFinishCalculation calculateRemainderFinishPlan(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts, int targetQty, boolean embryoEnding,
            Map<String, Date> repairEndings) {
        SkuScheduleDTO sourceSku = group.getSourceSku();
        int finalTargetQty = group.getFinalTargetQty();
        Map<String, Date> nextActions = new HashMap<>(group.getOriginalResults().size());
        Map<String, Date> cutoffs = this.resolveSurplusEndingOccupiedCutoffs(
                context, group.getOriginalResults(), shifts, nextActions);
        Set<LhScheduleResult> held = Collections.newSetFromMap(new IdentityHashMap<LhScheduleResult, Boolean>());
        held.addAll(group.getStopHoldResults());
        List<ContinuationEndingMachineProfile> profiles = this.buildOriginalFinishProfiles(
                context, group, shifts, embryoEnding, cutoffs, held, repairEndings);
        StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy.state(context, sourceSku);
        int dateOffset = this.resolveRemainderFinishDateOffset(profiles, shifts, targetQty);
        if (structureEnding != null) {
            return new RemainderFinishCalculation(profiles,
                    this.allocateStructureEndingOriginals(profiles, targetQty, structureEnding.getFirstDeadline()),
                    nextActions, dateOffset);
        }
        boolean canFinishInWindow = profiles.stream()
                .mapToLong(profile -> java.util.Arrays.stream(profile.getCapacities()).asLongStream().sum())
                .sum() >= targetQty;
        // 未完成组的窗口末日不等于收尾日；确认可收尾后仅恢复当日班产，不能重算前日已排数量。
        if (canFinishInWindow) {
            this.applyRemainderFinishDayCapacity(context, profiles, shifts, cutoffs, held, dateOffset);
        }
        // 按场景确定节点角色，不按月计划目标机台数裁减收尾参与集合。
        this.sortRemainderFinishProfiles(context, sourceSku, profiles, shifts, dateOffset, targetQty);
        // 节点计算独立确定数量及时间；历史绑定调整仅在正式时间下机决定完成后隔离复核。
        ContinuationFinishScheduleResult calculated = repairEndings.isEmpty()
                ? continuationRemainderFinishScheduleService.calculate(
                        profiles, shifts, targetQty, sourceSku.getShiftCapacity(), dateOffset)
                : continuationRemainderFinishScheduleService.calculateWithPlannedRepairEndings(
                        profiles, shifts, targetQty, sourceSku.getShiftCapacity(), dateOffset);
        if (embryoEnding && finalTargetQty == 0) {
            // 零库存份额本身不能证明机台已空闲，保留窗口占用，真实强制退出仍沿原边界。
            calculated.getMachinePlans().stream()
                    .filter(plan -> plan.getFinishState() != ContinuationMachineFinishPlan.FinishState.FORCED_RELEASE)
                    .forEach(plan -> {
                        plan.setFinishState(ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED);
                        plan.setOfflineTime(shifts.get(shifts.size() - 1).getShiftEndDateTime());
                    });
        }
        return new RemainderFinishCalculation(profiles, calculated, nextActions, dateOffset);
    }

    /**
     * 按真实在机单元建立原机容量画像，供余量节点和历史指定交接共同使用。
     *
     * @param context 本批资源及已提交生产
     * @param group 原机及允许参与生产的结果
     * @param shifts 实际窗口班次
     * @param embryoEnding 是否按胎胚份额收尾
     * @param cutoffs 已提交的占用边界，按本次设备状态补充硬截止
     * @param held 已冻结的停产保机结果
     * @param repairEndings 组内各物理机台的维修下机点
     * @return 原机顺序对应的物理容量画像
     * @throws IllegalStateException 设备占用或配对侧时间轴不完整时抛出
     */
    private List<ContinuationEndingMachineProfile> buildOriginalFinishProfiles(LhScheduleContext context,
            ContinuationRemainderFinishGroup group, List<LhShiftConfigVO> shifts, boolean embryoEnding,
            Map<String, Date> cutoffs, Set<LhScheduleResult> held, Map<String, Date> repairEndings) {
        if (Objects.isNull(cutoffs)) {
            throw new IllegalStateException("续作收尾已有占用缺少真实时间，不能计算可生产窗口");
        }
        StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy.state(
                context, group.getSourceSku());
        for (LhScheduleResult result : group.getParticipatingResults()) {
            if (structureEnding != null) {
                cutoffs.merge(result.getLhMachineCode(), structureEnding.getFirstDeadline(), capacitySupport::earlier);
            }
            if (embryoEnding) {
                Date equipmentCutoff = this.getMaintenanceScheduleService().resolveForceDownCutoffTime(
                        context.getMachineScheduleMap().get(result.getLhMachineCode()));
                if (Objects.nonNull(equipmentCutoff)) {
                    cutoffs.merge(result.getLhMachineCode(), equipmentCutoff, capacitySupport::earlier);
                }
            }
            MachineCleaningWindowDTO sandBlast = context.getOnlySandBlastContinuationReleaseWindowMap().get(result.getLhMachineCode());
            if (sandBlast == null) {
                // 降模资格试排早于正式喷砂下机登记，读取已确定且无替代模具的喷砂起点。
                MachineCleaningWindowDTO pending = context.getContinuationSandBlastWindowMap().get(result.getLhMachineCode());
                if (pending != null && StringUtils.isEmpty(pending.getReplacementMouldCode())) {
                    sandBlast = pending;
                }
            }
            if (Objects.nonNull(sandBlast)) {
                cutoffs.merge(result.getLhMachineCode(), sandBlast.getCleanStartTime(),
                        (first, second) -> first.before(second) ? first : second);
            }
            ContinuationTemporaryFaultTransferEvent fault =
                    context.getContinuationTemporaryFaultTransferEventMap().get(result.getLhMachineCode());
            if (Objects.nonNull(fault)) {
                cutoffs.merge(result.getLhMachineCode(), fault.getFaultStartTime(),
                        (first, second) -> first.before(second) ? first : second);
            }
        }
        Map<String, List<LhScheduleResult>> physicalGroups = new LinkedHashMap<>(group.getParticipatingResults().size());
        Set<String> wholeSingleControlCodes = this.resolveWholeSingleControlMachineCodes(context, group.getParticipatingResults());
        for (LhScheduleResult result : group.getParticipatingResults()) {
            String unitCode = !embryoEnding || wholeSingleControlCodes.contains(result.getLhMachineCode())
                    ? LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()) : result.getLhMachineCode();
            physicalGroups.computeIfAbsent(unitCode, machine -> new ArrayList<LhScheduleResult>(2)).add(result);
        }
        List<ContinuationEndingMachineProfile> profiles = new ArrayList<>(physicalGroups.size());
        for (List<LhScheduleResult> sides : physicalGroups.values()) {
            boolean paired = sides.stream().anyMatch(side -> wholeSingleControlCodes.contains(side.getLhMachineCode()));
            if (sides.size() > 2 || sides.stream().map(LhScheduleResult::getLhMachineCode).distinct().count() != sides.size()
                    || (paired && sides.size() != 2)) {
                throw new IllegalStateException("续作收尾单控整机侧数据不完整");
            }
            // 余量收尾使用统一数量单位，实际模具数量仍提供给产能和时间内核。
            String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(sides.get(0).getLhMachineCode());
            Date repairEnding = repairEndings.get(physical);
            Date releaseDeadline = sides.stream().map(side -> cutoffs.get(side.getLhMachineCode()))
                    .filter(Objects::nonNull).min(Date::compareTo).orElse(null);
            if (repairEnding != null) {
                for (LhScheduleResult side : sides) {
                    MachineScheduleDTO machine = context.getMachineScheduleMap().get(side.getLhMachineCode());
                    if (machine != null) {
                        releaseDeadline = capacitySupport.earlier(releaseDeadline,
                                this.getMaintenanceScheduleService().resolveForceDownCutoffTime(machine));
                    }
                }
                // 既有更早的强制下机或保机约束仍有效。
                if ((releaseDeadline != null && releaseDeadline.before(repairEnding))
                        || sides.stream().anyMatch(side -> held.contains(side)
                                || context.isContinuousStopHoldMachine(side.getLhMachineCode()))) {
                    repairEnding = null;
                }
            }
            ContinuationEndingMachineProfile profile = capacitySupport.buildMachineProfile(context, sides, shifts,
                    cutoffs, held, true, null, false, repairEnding);
            if (Objects.isNull(profile)) {
                throw new IllegalStateException("续作收尾真实产能或单控时间轴不完整");
            }
            // 同时约束生产和胶囊等物理占用。
            releaseDeadline = capacitySupport.earlier(releaseDeadline, repairEnding);
            profile.restrictToReleaseDeadline(releaseDeadline);
            profiles.add(profile);
        }
        return profiles;
    }

    /**
     * 本轮收尾无副作用计算的数量、物理容量及交接边界。
     *
     * @author Codex
     * @date 2026/10/27
     */
    private static final class RemainderFinishCalculation {
        /**
         * 与分配顺序一致的物理容量画像。
         */
        private final List<ContinuationEndingMachineProfile> profiles;
        /**
         * 尚未扣账的分配结果。
         */
        private final ContinuationFinishScheduleResult plan;
        /**
         * 已有后续动作硬截止。
         */
        private final Map<String, Date> nextActions;
        /**
         * 已确定的收尾日偏移。
         */
        private final int dateOffset;

        /**
         * 保存同一设备视图下计算的完整结果。
         *
         * @param profiles 物理容量画像
         * @param plan 分配结果
         * @param nextActions 已有交接截止
         * @param dateOffset 收尾日偏移
         */
        private RemainderFinishCalculation(List<ContinuationEndingMachineProfile> profiles,
                ContinuationFinishScheduleResult plan, Map<String, Date> nextActions, int dateOffset) {
            this.profiles = profiles;
            this.plan = plan;
            this.nextActions = nextActions;
            this.dateOffset = dateOffset;
        }
    }

    /**
     * 消费续作收口时已经确认的历史等待状态，不再按未来月计划是否连续反向裁减真实余量。
     * @param context 本次排程上下文
     * @param group 已冻结的余量收尾组
     * @return 是否由本组实际分配决定历史交替释放
     */
    private boolean hasDeferredPreviousAlternateRelease(LhScheduleContext context,
            ContinuationRemainderFinishGroup group) {
        return group.getParticipatingResults().stream()
                .map(result -> context.getPreviousAlternateReleaseEventMap().get(result.getLhMachineCode()))
                .filter(Objects::nonNull)
                .anyMatch(PreviousAlternatePlanReleaseEvent::isRemainderFinishDeferred);
    }

    /**
     * T日双机2.2按下机优先级确定19点角色，其余场景沿用原排序，保持物理机台及L/R配对。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param profiles 已受真实硬边界约束的物理机台画像
     * @param shifts 真实班次，用于扣除收尾目标日前的已分配前缀
     * @param dateOffset 真实收尾日偏移
     * @param targetQty 本组实际待分配余量
     */
    private void sortRemainderFinishProfiles(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<ContinuationEndingMachineProfile> profiles, List<LhShiftConfigVO> shifts,
            int dateOffset, int targetQty) {
        LhShiftConfigVO first = shifts.stream().filter(shift -> Objects.equals(shift.getDateOffset(), dateOffset))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("续作收尾目标日不在排程窗口内"));
        long prefixQty = profiles.stream().mapToLong(profile -> profile.quantityUntil(first.getShiftStartDateTime())).sum();
        boolean stagedNightFinish = dateOffset > 0 && profiles.size() > 2
                && targetQty - prefixQty >= (long) profiles.size() * sourceSku.getShiftCapacity();
        boolean twoMachineNightFinish = dateOffset > 0 && profiles.size() == 2
                && ContinuationNightFinishConstraint.isLargeRemainder(
                        (int) Math.max(0L, targetQty - prefixQty), sourceSku.getShiftCapacity());
        if (!stagedNightFinish && !twoMachineNightFinish
                && (dateOffset != 0 || targetQty <= sourceSku.getShiftCapacity())) {
            return;
        }
        boolean tDayPairFinish = dateOffset == 0 && profiles.size() == 2
                && targetQty > sourceSku.getShiftCapacity();
        // 2.2先让应下机的整台承担19点节点；跨日3.2及既有多机大余量仍按保留优先级。
        Comparator<LhScheduleResult> roleOrder = tDayPairFinish
                ? this.buildContinuationReduceRemoveComparator(context, sourceSku)
                : this.buildContinuationReduceKeepComparator(context, sourceSku);
        profiles.sort(Comparator.comparing(
                (ContinuationEndingMachineProfile profile) -> profile.getOriginals().stream().min(roleOrder).get(), roleOrder));
    }

    /**
     * 发布已提交机台的收尾事实、节点日志及分配前业务约束，不执行二次分摊。
     *
     * @param context 上下文
     * @param sourceSku 来源SKU
     * @param profiles 固定机台画像
     * @param shifts 真实班次
     * @param calculated 已校验结果
     */
    private void recordRemainderFinishSnapshots(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<ContinuationEndingMachineProfile> profiles, List<LhShiftConfigVO> shifts,
            ContinuationFinishScheduleResult calculated) {
        // 快照只用于后续验证，不再预测或评分后料以反向修改续作数量。
        for (int machine = 0; machine < profiles.size(); machine++) {
            ContinuationMachineFinishPlan plan = calculated.getMachinePlans().get(machine);
            String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 机台=%s, 计划量=%s, 收尾班次=%s, 收尾=%s, 下机=%s, 截止=%s, 维修下机节点=%s, 完成状态=%s, 本组未完成=%s",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                    this.joinMachineCodes(profiles.get(machine).getOriginals()), plan.getPlanQty(), plan.getFinishShiftIndex(),
                    LhScheduleTimeUtil.formatDateTime(plan.getFinishTime()), LhScheduleTimeUtil.formatDateTime(plan.getOfflineTime()),
                    LhScheduleTimeUtil.formatDateTime(plan.getFinishDeadline()),
                    LhScheduleTimeUtil.formatDateTime(profiles.get(machine).getPlannedRepairEndingTime()),
                    plan.getFinishState(), calculated.getRemainingQty());
            PriorityTraceLogHelper.appendProcessLog(context, "续作余量节点机台收尾", detail);
            log.info("续作余量节点机台收尾, {}", detail);
            for (LhScheduleResult result : profiles.get(machine).getOriginals()) {
                ContinuationEndingAllocationSnapshot snapshot = new ContinuationEndingAllocationSnapshot();
                snapshot.setGroupKey(this.buildReduceMouldGroupKey(result, sourceSku));
                snapshot.setShiftQuantities(shifts.stream().mapToInt(shift -> this.resolveShiftPlanQty(result, shift.getShiftIndex())).toArray());
                snapshot.setProductionStartTime(this.resolveFirstPlannedShiftStartTime(result));
                snapshot.setProductionEndTime(this.resolveActualCompletionTime(context, result));
                snapshot.setReleaseTime(plan.getOfflineTime());
                snapshot.setFinishState(plan.getFinishState());
                snapshot.setFinishDeadline(plan.getFinishDeadline());
                snapshot.setHistoricalFinishPlanId(plan.getHistoricalFinishPlanId());
                snapshot.setFinishRoleMachineCode(plan.getFinishRoleMachineCode());
                snapshot.setFinishRule(plan.getFinishRule());
                snapshot.setTDayFinishConstraint(plan.getTDayFinishConstraint());
                snapshot.setNightFinishConstraint(plan.getNightFinishConstraint());
                context.getContinuationSurplusEndingSnapshotMap().put(result, snapshot);
                if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sourceSku)) {
                    context.getSharedEmbryoStockEndingMachineQuotaMap().put(result, ShiftFieldUtil.resolveScheduledQty(result));
                    context.getSharedEmbryoStockEndingMachineReleaseMap().put(result, plan.getOfflineTime());
                }
            }
        }
    }

    /** @param profiles 固定机台画像 @param shifts 班次 @param targetQty 预算 @return 按真实累计容量确定的收尾业务日偏移 */
    private int resolveRemainderFinishDateOffset(List<ContinuationEndingMachineProfile> profiles,
            List<LhShiftConfigVO> shifts, int targetQty) {
        long capacity = 0;
        for (int position = 0; position < shifts.size(); position++) {
            for (ContinuationEndingMachineProfile profile : profiles) {
                capacity += profile.getCapacities()[position];
            }
            if (capacity >= targetQty) {
                return shifts.get(position).getDateOffset();
            }
        }
        return shifts.get(shifts.size() - 1).getDateOffset();
    }

    /**
     * 仅在已冻结的收尾日使用标准班产重建时间轴，保留前日计划和全部真实资源约束。
     *
     * @param context 本批排程上下文
     * @param profiles 按日标准量确定收尾日的原机画像，按原位置替换
     * @param shifts 完整窗口班次
     * @param cutoffs 已提交实际占用及设备强制退出截止
     * @param held 不可生产的停产保机结果
     * @param dateOffset 冻结的收尾业务日偏移
     */
    private void applyRemainderFinishDayCapacity(LhScheduleContext context,
            List<ContinuationEndingMachineProfile> profiles, List<LhShiftConfigVO> shifts,
            Map<String, Date> cutoffs, Set<LhScheduleResult> held, int dateOffset) {
        for (int position = 0; position < profiles.size(); position++) {
            ContinuationEndingMachineProfile original = profiles.get(position);
            boolean dailyStandardMatched = original.getOriginals().stream().anyMatch(result ->
                    ShiftCapacityResolverUtil.isDailyStandardCapacityStructureMatched(context, result.getStructureName()));
            if (!dailyStandardMatched) {
                continue;
            }
            ContinuationEndingMachineProfile updated = capacitySupport.buildMachineProfile(
                    context, original.getOriginals(), shifts, cutoffs, held, true, dateOffset, false,
                    original.getPlannedRepairEndingTime());
            if (Objects.isNull(updated)) {
                throw new IllegalStateException("续作收尾日标准班产时间轴不完整");
            }
            updated.restrictToReleaseDeadline(original.getReleaseDeadline());
            profiles.set(position, updated);
        }
    }

    /**
     * 构造一台物理机台的缓存容量，单控按两侧共同合法容量同步生产。
     *
     * @param context 上下文
     * @param sides 物理机台结果（L/R作为整组）
     * @param shifts 班次
     * @param cutoffs 已提交后续资源的最早占用时间
     * @param pendingStopHoldResults 尚未提交的停产保机结果
     * @param remainderFinish 是否为余量收尾；按时间下机保留原模数归整口径
     * @return 只读容量时间轴，缺少必要数据返回null而不是虚构0产能
     */
    private ContinuationEndingMachineProfile buildSurplusEndingMachineProfile(
            LhScheduleContext context, List<LhScheduleResult> sides, List<LhShiftConfigVO> shifts,
            Map<String, Date> cutoffs, Set<LhScheduleResult> pendingStopHoldResults, boolean remainderFinish) {
        return capacitySupport.buildMachineProfile(context, sides, shifts, cutoffs, pendingStopHoldResults, remainderFinish);
    }

    /**
     * 构造原机真实容量画像，指定收尾日跳过日标准量修正，其余班次保持既有口径。
     *
     * @param context 排程上下文
     * @param sides 普通机台结果或同一单控整机左右侧
     * @param shifts 完整窗口班次
     * @param cutoffs 实际占用及强制退出截止
     * @param pendingStopHoldResults 已确认的停产保机结果
     * @param remainderFinish 是否执行余量收尾数量归整
     * @param finishDateOffset 使用标准班产的收尾日偏移，空值表示沿用日标准量
     * @return 原机容量与时间轴，输入不完整时返回空
     */
    private ContinuationEndingMachineProfile buildSurplusEndingMachineProfile(
            LhScheduleContext context, List<LhScheduleResult> sides, List<LhShiftConfigVO> shifts,
            Map<String, Date> cutoffs, Set<LhScheduleResult> pendingStopHoldResults,
            boolean remainderFinish, Integer finishDateOffset) {
        return capacitySupport.buildMachineProfile(context, sides, shifts, cutoffs, pendingStopHoldResults, remainderFinish, finishDateOffset);
    }

    /**
     * 在不改变真实时间比例的前提下反算占用截止前可排量。
     *
     * @param context 上下文
     * @param result 原结果
     * @param shift 班次
     * @param control 生产控制窗口
     * @param capacity 原有效班产
     * @param cutoff 后续占用或强制下机截止
     * @param cleaning 清洗窗口
     * @param maintenance 维修窗口
     * @param multiple 数量归整单位，普通双模为2，单模、单控和胎胚收尾按业务例外解析
     * @param pendingStopHold 当前结果是否为尚未提交的停产保机候选
     * @param shifts 整窗班次，用于确定首个保机早班
     * @return 实际允许容量
     */
    private int limitSurplusEndingCapacity(LhScheduleContext context, LhScheduleResult result,
                                            LhShiftConfigVO shift, ShiftProductionControlDTO control, int capacity,
                                            Date cutoff, List<MachineCleaningWindowDTO> cleaning,
                                            List<MachineMaintenanceWindowDTO> maintenance, int multiple,
                                            boolean pendingStopHold, List<LhShiftConfigVO> shifts) {
        return capacitySupport.limitSurplusEndingCapacity(context, result, shift, control, capacity, cutoff, cleaning, maintenance, multiple, pendingStopHold, shifts);
    }

    /**
     * 判断尚未提交的停产保机候选在目标班次是否应停产。
     * <p>首个连续保机业务日从早班开始，首日前置夜班仍保留原续作产能；后续业务日整日停产。</p>
     *
     * @param context 排程上下文
     * @param result 停产保机候选结果
     * @param shift 目标班次
     * @param shifts 本次试算窗口班次
     * @return true-目标班次应停产；false-目标班次仍可按原续作规则生产
     */
    private boolean isPendingContinuousStopHoldShift(LhScheduleContext context,
                                                     LhScheduleResult result,
                                                     LhShiftConfigVO shift,
                                                     List<LhShiftConfigVO> shifts) {
        return capacitySupport.isPendingContinuousStopHoldShift(context, result, shift, shifts);
    }

    /**
     * 一次扫描已提交结果，缓存后续动作边界；候选循环不扫描全量排程结果。
     * @param context 上下文
     * @param results 当前组，使用身份集合排除自身
     * @param shifts 班次窗口
     * @param nextActions 返回已存在换模/换活字块的真实开始时间
     * @return 各结果机台的最早其他占用时间
     */
    private Map<String, Date> resolveSurplusEndingOccupiedCutoffs(LhScheduleContext context,
            List<LhScheduleResult> results, List<LhShiftConfigVO> shifts, Map<String, Date> nextActions) {
        Set<LhScheduleResult> own = Collections.newSetFromMap(new IdentityHashMap<LhScheduleResult, Boolean>(results.size()));
        own.addAll(results);
        Set<String> codes = results.stream().map(LhScheduleResult::getLhMachineCode).collect(Collectors.toSet());
        Map<String, Date> cutoffs = new HashMap<>(codes.size());
        if (!this.collectSurplusEndingOccupiedCutoffs(context.getScheduleResultList(), own, codes, shifts, cutoffs, nextActions)) {
            return null;
        }
        for (String code : codes) {
            if (!this.collectSurplusEndingOccupiedCutoffs(context.getMachineAssignmentMap().get(code), own, codes,
                    shifts, cutoffs, nextActions)) {
                return null;
            }
        }
        return cutoffs;
    }

    /**
     * 合并一份既有机台占用视图，重复记录只取最早时间。
     *
     * @param assigned 已提交结果
     * @param own 当前组
     * @param codes 当前组机台编码
     * @param shifts 班次
     * @param cutoffs 返回最早占用
     * @param nextActions 返回已有交替开始时间
     * @return 已有正量是否具备真实时间，缺失时不能推断为空闲
     */
    private boolean collectSurplusEndingOccupiedCutoffs(List<LhScheduleResult> assigned, Set<LhScheduleResult> own,
            Set<String> codes, List<LhShiftConfigVO> shifts, Map<String, Date> cutoffs, Map<String, Date> nextActions) {
        return capacitySupport.collectOccupiedCutoffs(assigned, own, codes, shifts, cutoffs, nextActions);
    }

    /**
     * 先构造全组结果副本并核对守恒，随后一次提交班次和释放状态；日账本仍由原最终入口扣减。
     * @param context 上下文
     * @param sku 来源SKU
     * @param originals 全组原结果
     * @param profiles 参与机台
     * @param quantities 通过校验的连续排量
     * @param shifts 班次
     * @param nextActions 已提交的后料交替，基线同样不能越过其物理释放边界
     * @param stopHoldResults 试算前已确定且未获胎胚时长豁免的停产保机结果
     * @param calculated 已计算的逐机收尾槽位；按历史节点完整清量时为空
     * @return true为整组提交，false为校验未通过且原结果保持不变
     */
    private boolean commitSurplusEndingAllocation(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhScheduleResult> originals, List<ContinuationEndingMachineProfile> profiles,
            int[] quantities, List<LhShiftConfigVO> shifts, Map<String, Date> nextActions,
            List<LhScheduleResult> stopHoldResults, ContinuationFinishScheduleResult calculated) {
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku)
                && java.util.Arrays.stream(quantities).asLongStream().sum()
                > this.getTargetScheduleQtyResolver().resolveSharedEmbryoEndingBudget(context, sku, originals)) {
            return false;
        }
        Map<LhScheduleResult, LhScheduleResult> proposed = new IdentityHashMap<>(originals.size());
        Set<LhScheduleResult> unfinishedResults = Collections.newSetFromMap(new IdentityHashMap<LhScheduleResult, Boolean>());
        for (LhScheduleResult original : originals) {
            LhScheduleResult copy = BeanUtil.copyProperties(original, LhScheduleResult.class);
            this.clearShiftPlanQty(copy, shifts);
            proposed.put(original, copy);
        }
        for (int machine = 0; machine < profiles.size(); machine++) {
            ContinuationEndingMachineProfile profile = profiles.get(machine);
            if (!profile.isLegalQuantity(quantities[machine])) {
                return false;
            }
            Date ready = profile.switchReadyTime(quantities[machine]);
            for (LhScheduleResult side : profile.getOriginals()) {
                Date fixedAction = nextActions.get(side.getLhMachineCode());
                if (Objects.nonNull(fixedAction) && Objects.nonNull(ready) && ready.after(fixedAction)) {
                    log.warn("续作余量收尾候选未提交，物理占用越过已有交替, machineCode: {}, release: {}, fixedAction: {}",
                            side.getLhMachineCode(), ready, fixedAction);
                    return false;
                }
            }
            List<LhScheduleResult> sides = profile.getOriginals().stream().map(proposed::get).collect(Collectors.toList());
            profile.writePlan(sides, quantities[machine]);
            if (calculated != null && calculated.getMachinePlans().get(machine).getFinishState()
                    == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED) {
                unfinishedResults.addAll(profile.getOriginals());
            }
        }
        if (!this.validateSurplusEndingPlan(context, sku, proposed, quantities, shifts)) {
            return false;
        }
        // 提交试算前已确定的停产保机身份；首日从早班开始，后续日登记完整班次范围。
        for (LhScheduleResult held : stopHoldResults) {
            for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : this.groupShiftsByWorkDate(shifts).entrySet()) {
                List<LhShiftConfigVO> stopHoldShifts = this.registerContinuousStopHoldShifts(
                        context, held, entry.getKey(), entry.getValue());
                this.logContinuousStopHoldShiftRange(
                        context, sku, held, entry.getKey(), entry.getValue(), stopHoldShifts);
            }
        }
        Set<LocalDate> productionDates = this.groupShiftsByWorkDate(shifts).keySet();
        for (LhScheduleResult original : originals) {
            // 释放角色在计算前已绑定真实机台，原对象身份与来源、模具、索引始终一致。
            BeanUtil.copyProperties(proposed.get(original), original);
            context.getContinuationSurplusEndingAllocatedResults().add(original);
            context.getEndingFillAllowedOverQtyMap().remove(original);
            context.getEndingFillBeforeQtyMap().remove(original);
            context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().remove(original);
            if (stopHoldResults.contains(original)) {
                this.enforceContinuousStopHoldAndReleaseBoundary(
                        context, original, shifts, this.buildResultShiftPlanQtyMap(original, shifts));
            }
            // 跨日搬量同步已排机台统计；正式消费仍在syncContinuousDailyPlanQuota中一次完成。
            for (LocalDate date : productionDates) {
                if (this.isMachineStillScheduledOnWorkDate(context, shifts, original, date)) {
                    context.recordScheduledMachine(date, original.getStructureName(), original.getMaterialCode(),
                            original.getProductStatus(), original.getLhMachineCode());
                } else {
                    context.removeScheduledMachine(date, original.getStructureName(), original.getMaterialCode(),
                            original.getProductStatus(), original.getLhMachineCode());
                }
            }
            if (!context.isContinuousStopHoldMachine(original.getLhMachineCode())
                    && !unfinishedResults.contains(original)
                    && this.resolveLastPlannedShiftIndex(original) < LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
                this.registerReducedContinuationMachineBeforeSku(context, sku, Collections.singletonList(original));
                context.registerContinuousReducedMachineReleaseBoundary(original.getLhMachineCode(),
                        Math.max(0, this.resolveLastPlannedShiftIndex(original)));
            }
        }
        return true;
    }

    /**
     * 只验证结果副本的守恒、摘要及真实时间，校验失败不触碰任何真实结果或消费账本。
     *
     * @param context 上下文
     * @param sku 来源SKU
     * @param proposed 整组结果副本
     * @param quantities 各物理机台分配量
     * @param shifts 真实班次窗口
     * @return 是否通过整体硬校验
     */
    private boolean validateSurplusEndingPlan(LhScheduleContext context, SkuScheduleDTO sku,
            Map<LhScheduleResult, LhScheduleResult> proposed, int[] quantities, List<LhShiftConfigVO> shifts) {
        return resultSupport.validatePlan(context, sku, proposed, quantities, shifts);
    }

    /**
     * 核对运行侧的原始MES在机身份，避免历史推定的前料增加试排产能。
     *
     * @param context 当前批次的在机快照
     * @param sku 普通续作前料
     * @param machineCode 待核对的机台或运行侧
     * @return 物料及产品状态是否与MES一致
     */
    private boolean matchesOnlineBefore(LhScheduleContext context, SkuScheduleDTO sku, String machineCode) {
        LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(machineCode);
        return online != null && StringUtils.equals(sku.getMaterialCode(), online.getMaterialCode())
                && StringUtils.equals(sku.getProductStatus(), online.getProductStatus());
    }

    /**
     * 判断普通续作组是否仍需用原机排完前日交替指定前料。
     *
     * @param context 已冻结交替事件和原始在机快照的上下文
     * @param sourceSku 组内共享余量的来源物料
     * @param results 本组各原机的续作结果
     * @return 指定前料与实际在机身份一致且仍有可排余量时返回真
     */
    private boolean hasOnlineAlternateBeforeRemainder(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results) {
        if (context.getPreviousAlternateReleaseEventMap().isEmpty() || sourceSku.getSurplusQty() <= 0
                || sourceSku.isStrictNewSpecShortageOnly()) {
            return false;
        }
        for (LhScheduleResult result : results) {
            String machineCode = result.getLhMachineCode();
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(machineCode);
            // 历史推定的前料不能代替真正的MES在机快照；历史计划状态属于后料，不参与前料匹配。
            if (this.matchesAlternateBeforeEvent(sourceSku, event)
                    && this.matchesOnlineBefore(context, sourceSku, machineCode)) {
                return this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, sourceSku) > 0
                        && !this.hasSurplusEndingStatusSwitchDemand(context, sourceSku)
                        && results.stream().noneMatch(original ->
                        this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, original));
            }
        }
        return false;
    }

    /**
     * 核对普通续作前料与有效历史在机身份，排除模具已经转移的动作。
     *
     * @param sku 来源物料及状态
     * @param event 当前运行侧的历史交接事件
     * @return 两种前料身份均匹配时返回真
     */
    private boolean matchesAlternateBeforeEvent(SkuScheduleDTO sku, PreviousAlternatePlanReleaseEvent event) {
        return event != null && event.getPlan() != null && !event.isBeforeMaterialNotScheduled()
                && !event.isOriginalMouldsTransferred()
                && StringUtils.equals(sku.getMaterialCode(), event.getPlan().getBeforeMaterialCode())
                && StringUtils.equals(sku.getMaterialCode(), event.getMaterialCode())
                && StringUtils.equals(sku.getProductStatus(), event.getProductStatus());
    }

    /**
     * 在余量收尾准入前按真实逐日降模节奏试算容量，无法清量时冻结普通时间下机身份。
     * 生产段结束后的尾部零目标由余量节点处理，真实减机仍进入完整逐日试算。
     * 选机及容量试算不提交生产或资源；分流成立后仅校正来源身份及原余量账本。
     *
     * @param context 当前批次上下文
     * @param sourceSku 原续作来源
     * @param results 同业务组原机结果
     * @param shifts 完整窗口班次
     * @return 需要转入时间下机时的逐日选择；其他场景返回空集合
     * @throws IllegalStateException 原机容量画像或已提交占用时间不完整时抛出
     */
    private Map<LocalDate, ContinuationDayReduction> resolveTimedReductionBeforeEnding(
            LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> results, List<LhShiftConfigVO> shifts) {
        int physicalMachineCount = this.countDistinctPhysicalMachineCount(results);
        if (physicalMachineCount <= 1 || !this.isContinuationRemainderFinish(context, sourceSku, results)) {
            return Collections.emptyMap();
        }
        Map<LocalDate, List<LhShiftConfigVO>> days = this.groupShiftsByWorkDate(shifts);
        if (!this.hasContinuationReductionBeforePlanEnd(context, sourceSku, days.keySet(), physicalMachineCount)) {
            return Collections.emptyMap();
        }
        return this.buildMonthlyReductionPlan(context, sourceSku, results, shifts, days, false);
    }

    /**
     * 按月计划逐日选择原机并分配同一份合法预算。
     *
     * @param context 当前排程上下文
     * @param sourceSku 来源物料
     * @param results 原机续作行
     * @param shifts 排程窗口
     * @param days 按业务日期分组的窗口班次
     * @param windowUnfinished 原机错开试排已证实本窗有缺口
     * @return 逐日保留、保机及下机方案
     */
    private Map<LocalDate, ContinuationDayReduction> buildMonthlyReductionPlan(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> results, List<LhShiftConfigVO> shifts,
            Map<LocalDate, List<LhShiftConfigVO>> days, boolean windowUnfinished) {
        Map<String, Date> cutoffs = this.resolveSurplusEndingOccupiedCutoffs(
                context, results, shifts, new HashMap<>());
        if (cutoffs == null) {
            throw new IllegalStateException("降模收尾资格判断缺少已提交占用的真实时间");
        }
        Map<String, List<LhScheduleResult>> physicalGroups = results.stream().collect(Collectors.groupingBy(
                result -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()),
                LinkedHashMap::new, Collectors.toList()));
        List<ContinuationEndingMachineProfile> profiles = physicalGroups.values().stream()
                .map(sides -> this.buildSurplusEndingMachineProfile(
                        context, sides, shifts, cutoffs, Collections.emptySet(), false))
                .collect(Collectors.toList());
        if (profiles.stream().anyMatch(Objects::isNull)) {
            throw new IllegalStateException("降模收尾资格判断的原机真实产能画像不完整");
        }
        int targetQty = this.resolveRemainderFinishTargetQty(context, sourceSku, results);
        int budget = this.resolveOriginalFinishBudget(context, sourceSku, results,
                this.getTargetScheduleQtyResolver().previewOrdinaryRemainingAtTarget(context, sourceSku, targetQty));
        return this.planMonthlyReduction(context, sourceSku, results, shifts, days, windowUnfinished,
                Collections.emptyList(), profiles, targetQty, budget);
    }

    /**
     * 按日合并指定交接与月计划退出角色，班量在隔离副本中生成并验证后再冻结。
     *
     * @param context 本批排程上下文
     * @param sourceSku 续作前料
     * @param results 参与计算的原机行
     * @param shifts 完整窗口班次
     * @param days 按业务日分组的班次
     * @param windowUnfinished 整组试排已确认无法清量
     * @param requests 待核对的指定机交接
     * @param profiles 物理机实际产能画像
     * @param targetQty 整组合法余量
     * @param budget 扣除已消费量和组外固定量后的预算
     * @return 已冻结的逐日降模计划，缺少释放条件时为空
     */
    private Map<LocalDate, ContinuationDayReduction> planMonthlyReduction(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> results, List<LhShiftConfigVO> shifts,
            Map<LocalDate, List<LhShiftConfigVO>> days, boolean windowUnfinished, List<TimedMachineOffRequest> requests,
            List<ContinuationEndingMachineProfile> profiles, int targetQty, int budget) {
        Map<LocalDate, ContinuationDayReduction> plan = new LinkedHashMap<>(days.size());
        List<LhScheduleResult> activeResults = new ArrayList<>(results);
        List<LhScheduleResult> previousProductionResults = new ArrayList<>();
        List<LhScheduleResult> previousHeldResults = new ArrayList<>();
        boolean strictUpperLimit = ProductionQuantityPolicy.from(sourceSku, false).isStrictUpperLimit();
        int constrainedCapacity = 0;
        boolean hasRelease = false;
        LocalDate firstDate = days.keySet().iterator().next();
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : days.entrySet()) {
            LocalDate productionDate = entry.getKey();
            Map<LhScheduleResult, TimedMachineOffRequest> handoffs = new LinkedHashMap<>();
            for (TimedMachineOffRequest request : requests) {
                if (productionDate.equals(request.getStartDate())) {
                    // 更早的月计划可能已释放这台机，不能按原历史班次重复占用。
                    if (activeResults.containsAll(request.getProfile().getOriginals())) {
                        request.getProfile().getOriginals().forEach(side -> handoffs.put(side, request));
                    }
                }
            }
            List<LhScheduleResult> candidates = activeResults;
            if (!handoffs.isEmpty()) {
                candidates = new ArrayList<>(activeResults);
                candidates.removeAll(handoffs.keySet());
            }
            ContinuationDayReduction selection = this.selectContinuationDayReduction(context, sourceSku,
                    candidates, productionDate, Math.max(0, targetQty - constrainedCapacity), strictUpperLimit,
                    previousProductionResults, previousHeldResults);
            selection.handoffs = handoffs;
            plan.put(productionDate, selection);
            List<LhScheduleResult> occupiedResults = this.mergeContinuationOccupiedResults(
                    activeResults, selection.keptResults, selection.stopHoldResults);
            hasRelease |= activeResults.stream().anyMatch(result -> !occupiedResults.contains(result));
            List<LhScheduleResult> positiveResults = new ArrayList<>();
            for (ContinuationEndingMachineProfile profile : profiles) {
                List<LhScheduleResult> sides = profile.getOriginals();
                if (!activeResults.containsAll(sides)) {
                    continue;
                }
                boolean producing = selection.keptResults.containsAll(sides);
                boolean firstHoldDay = selection.stopHoldResults.containsAll(sides)
                        && Collections.disjoint(previousHeldResults, sides)
                        && sides.stream().noneMatch(result -> context.isContinuousStopHoldDate(
                                result.getLhMachineCode(), productionDate.minusDays(1)));
                int dayCapacity = 0;
                for (LhShiftConfigVO shift : entry.getValue()) {
                    // 业务日从所属首班开始，待减机台没有当日生产容量；独立保机仍保留首个边界夜班。
                    boolean retainedNight = shift.isNightShift() && !productionDate.equals(firstDate)
                            && firstHoldDay;
                    if (producing || retainedNight) {
                        dayCapacity += profile.getCapacities()[shifts.indexOf(shift)];
                    }
                }
                constrainedCapacity += dayCapacity;
                if (producing && dayCapacity > 0) {
                    positiveResults.addAll(sides);
                }
            }
            previousProductionResults = positiveResults;
            previousHeldResults = selection.stopHoldResults;
            activeResults = occupiedResults;
        }
        // 全部为无下降或保机时沿用原出口，不为普通收尾执行额外的班量分配。
        if (!hasRelease && !windowUnfinished) {
            return Collections.emptyMap();
        }
        this.allocateReductionShifts(context, plan, profiles, shifts, budget);
        boolean continuedAfterRelease = false;
        for (Map.Entry<LocalDate, ContinuationDayReduction> day : plan.entrySet()) {
            ContinuationDayReduction selection = day.getValue();
            int lastKeptShift = selection.keptResults.stream().map(selection.productionPlan::get)
                    .mapToInt(this::resolveLastPlannedShiftIndex).max().orElse(0);
            if (selection.handoffs.values().stream().anyMatch(request ->
                    request.getDesignatedHandoffShift().getShiftIndex() > lastKeptShift)) {
                return Collections.emptyMap();
            }
            boolean removed = !continuedAfterRelease && selection.reduction.getResults().stream().anyMatch(side ->
                    !selection.keptResults.contains(side) && !selection.stopHoldResults.contains(side));
            if (removed && days.get(day.getKey()).stream().anyMatch(shift ->
                    shift.isAllowMouldChange() && shift.getShiftIndex() <= lastKeptShift)) {
                continuedAfterRelease = true;
            }
        }
        boolean timedReduction = hasRelease && (constrainedCapacity < targetQty || continuedAfterRelease
                || !requests.isEmpty());
        String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 合法余量=%s, "
                        + "逐日保留及保机容量=%s, 存在释放需求=%s, 转按时间下机=%s",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                sourceSku.getProductStatus(), targetQty, constrainedCapacity, hasRelease, timedReduction);
        log.info("续作降模后收尾资格, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "续作降模后收尾资格", detail);
        if (!timedReduction && !windowUnfinished) {
            return Collections.emptyMap();
        }
        // 同组来源副本共用冻结结论，防止时间下机请求及后处理读取未校正的初排收尾标记。
        Set<SkuScheduleDTO> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
        aliases.add(sourceSku);
        results.stream().map(result -> this.resolveResultSourceSku(context, result)).filter(Objects::nonNull)
                .forEach(aliases::add);
        context.getContinuationTimedReductionSkus().addAll(aliases);
        for (SkuScheduleDTO alias : aliases) {
            if (alias.isStrictTargetQty() && !ProductionQuantityPolicy.from(alias, false).isStrictUpperLimit()) {
                // 撤销预计收尾带来的严格目标身份，防止普通满产下限把真实余量账本抬高到整窗产能。
                alias.setStrictTargetQty(false);
            }
            this.getTargetScheduleQtyResolver().applyProductionTargetState(context, alias, targetQty,
                    "日末降模按整组合法余量分配");
        }
        results.forEach(result -> result.setIsEnd("0"));
        return plan;
    }

    /**
     * 按日末角色和班次时间分配同一份余量。边界夜班先给待减机台，最后保留的机台承接尾量。
     * 只写独立试算结果，正式逐日降模应用同一份班量，预演和正式扣账不重复分配。
     *
     * @param context 排程窗口及禁换模配置
     * @param plan 已冻结的逐日保留、保机及释放角色
     * @param profiles 每台物理机台包含硬占用及两侧共同容量的画像
     * @param shifts 按时间排列的窗口班次
     * @param budget 扣除固定计划后的合法可分配余量
     */
    private void allocateReductionShifts(LhScheduleContext context, Map<LocalDate, ContinuationDayReduction> plan,
            List<ContinuationEndingMachineProfile> profiles, List<LhShiftConfigVO> shifts, int budget) {
        Map<LhScheduleResult, LhScheduleResult> projected = new IdentityHashMap<>();
        Map<LhScheduleResult, ContinuationEndingMachineProfile> bySide = new IdentityHashMap<>();
        for (ContinuationEndingMachineProfile profile : profiles) {
            for (LhScheduleResult side : profile.getOriginals()) {
                projected.put(side, new LhScheduleResult());
                bySide.put(side, profile);
            }
        }
        int remaining = budget;
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> day : this.groupShiftsByWorkDate(shifts).entrySet()) {
            ContinuationDayReduction selection = plan.get(day.getKey());
            selection.productionPlan = projected;
            // 释放排序已经按物理机台冻结，最后一台接完尾量即可在日内自然下机。
            List<ContinuationEndingMachineProfile> removed = selection.releaseCandidates().stream()
                    .filter(side -> !selection.keptResults.contains(side) && !selection.stopHoldResults.contains(side))
                    .map(bySide::get).distinct().collect(Collectors.toList());
            ContinuationEndingMachineProfile lastCarrier = selection.requiredMachineCount == 0
                    && selection.keptResults.isEmpty() && selection.stopHoldResults.isEmpty() && !removed.isEmpty()
                    ? removed.get(removed.size() - 1) : null;
            List<ContinuationEndingMachineProfile> ordered = new ArrayList<>(removed);
            selection.keptResults.stream().map(bySide::get).distinct().forEach(ordered::add);
            selection.stopHoldResults.stream().map(bySide::get).distinct().forEach(ordered::add);
            ContinuationDayReduction yesterday = plan.get(day.getKey().minusDays(1));
            for (LhShiftConfigVO shift : day.getValue()) {
                int position = shifts.indexOf(shift);
                LhShiftConfigVO previous = position > 0 ? shifts.get(position - 1) : null;
                for (ContinuationEndingMachineProfile profile : ordered) {
                    LhScheduleResult side = profile.getOriginals().get(0);
                    List<LhScheduleResult> sides = profile.getOriginals().stream()
                            .map(projected::get).collect(Collectors.toList());
                    TimedMachineOffRequest handoff = selection.handoffs.get(side);
                    if (handoff != null) {
                        if (shift.getShiftIndex() >= handoff.getDesignatedHandoffShift().getShiftIndex()) {
                            continue;
                        }
                    } else if (!selection.keptResults.contains(side) && profile != lastCarrier) {
                        boolean held = selection.stopHoldResults.contains(side);
                        boolean canProduce = held
                                ? shift.isNightShift() && yesterday != null && !yesterday.stopHoldResults.contains(side)
                                && !context.isContinuousStopHoldDate(side.getLhMachineCode(), day.getKey().minusDays(1))
                                : this.canContinueIntoReductionNight(context, previous, shift, sides);
                        if (!canProduce) {
                            continue;
                        }
                    }
                    int capacity = profile.getCapacities()[position];
                    int quantity = Math.min(remaining, capacity);
                    if (quantity < capacity) {
                        quantity -= quantity % profile.getMultiple();
                    }
                    profile.writeShiftPlan(sides, position, quantity);
                    remaining -= quantity;
                    if (profile == lastCarrier && remaining == 0 && quantity > 0) {
                        selection.completedCarrier.addAll(profile.getOriginals());
                    }
                }
            }
        }
    }

    /**
     * 依据上一中班的实际完成时间判断待减物理机台能否续作紧邻的禁换夜班。
     *
     * @param context 排程批次的禁换时段配置
     * @param previous 前一实际班次，窗口首班时为空
     * @param shift 待分配班次
     * @param sides 已按时间顺序试算的运行侧
     * @return 前料实际完工在禁换时段且紧邻夜班时为真
     */
    private boolean canContinueIntoReductionNight(LhScheduleContext context, LhShiftConfigVO previous,
            LhShiftConfigVO shift, List<LhScheduleResult> sides) {
        if (!this.isAfternoonToNoMouldChangeNightShift(context, previous, shift)
                || !Objects.equals(previous.getShiftEndDateTime(), shift.getShiftStartDateTime())) {
            return false;
        }
        Date completed = sides.stream().map(side -> ShiftFieldUtil.getShiftEndTime(side, previous.getShiftIndex()))
                .filter(Objects::nonNull).max(Date::compareTo).orElse(null);
        return completed != null && LhScheduleTimeUtil.isNoMouldChangeTime(context, completed);
    }

    /**
     * 复制本业务日已分配的班量及真实起止，保留降模日前已经提交的结果。
     *
     * @param context 当前排程上下文
     * @param result 正式续作结果
     * @param shifts 本业务日班次
     * @param selection 本日冻结的同组分配
     */
    private void applyReductionShiftPlan(LhScheduleContext context, LhScheduleResult result,
            List<LhShiftConfigVO> shifts, ContinuationDayReduction selection) {
        LhScheduleResult planned = selection.productionPlan.get(result);
        for (LhShiftConfigVO shift : shifts) {
            int index = shift.getShiftIndex();
            this.setShiftPlanQty(result, index, this.resolveShiftPlanQty(planned, index),
                    ShiftFieldUtil.getShiftStartTime(planned, index), ShiftFieldUtil.getShiftEndTime(planned, index));
        }
        this.refreshResultSummary(context, result, shifts);
    }

    /**
     * 判断窗口内是否存在需先试算的真实减机目标，识别生产段结束后的尾部零目标。
     * 按原始月计划目标识别降模，累计净欠产留待置换后的余量收尾增机阶段判断。独立后续生产段不改变本窗口余量收尾身份；窗口内低谷继续原保机判断。
     *
     * @param context 已加载原始月计划及逐日目标的上下文
     * @param sourceSku 已具备余量收尾资格的续作来源
     * @param productionDates 按实际班次归组的窗口业务日
     * @param physicalMachineCount 当前参与的物理机台数
     * @return 存在正目标减机、窗口内低谷或缺少生产段结束证据的较低目标时返回true
     */
    private boolean hasContinuationReductionBeforePlanEnd(LhScheduleContext context, SkuScheduleDTO sourceSku,
            Set<LocalDate> productionDates, int physicalMachineCount) {
        LocalDate lastPlannedDate = productionDates.stream()
                .filter(productionDate -> MonthPlanDateResolver.resolveDayQty(context,
                        sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate) > 0)
                .max(LocalDate::compareTo).orElse(null);
        List<LocalDate> planEndingDates = new ArrayList<>();
        for (LocalDate productionDate : productionDates) {
            if (!this.lhDailyMouldCalcService.hasRequiredMachineCount(context,
                    sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate)) {
                continue;
            }
            int targetMachineCount = this.lhDailyMouldCalcService.getRequiredMachineCount(context,
                    sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate);
            if (targetMachineCount >= physicalMachineCount) {
                continue;
            }
            // 零目标落在最后正计划日之后时，原机承担已准入的余量；其他下降仍按原降模节奏评估。
            if (targetMachineCount == 0 && lastPlannedDate != null && productionDate.isAfter(lastPlannedDate)) {
                planEndingDates.add(productionDate);
                continue;
            }
            return true;
        }
        if (!planEndingDates.isEmpty()) {
            String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 窗口最后正计划日=%s, "
                            + "尾部零目标日期=%s, 原物理机台数=%s, 硫化余量=%s, 决策=保留原机进入余量错班分配",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                    sourceSku.getProductStatus(), lastPlannedDate, planEndingDates,
                    physicalMachineCount, sourceSku.getSurplusQty());
            PriorityTraceLogHelper.appendProcessLog(context, "续作生产段结束保留余量收尾", detail);
            if (log.isInfoEnabled()) {
                log.info("续作生产段结束保留余量收尾, {}", detail);
            }
        }
        return false;
    }

    /**
     * 统一选择一个业务日的生产、停产保机和待减机台，试算与正式降模共用相同排序。
     *
     * @param context 排程上下文
     * @param sourceSku 来源物料及状态
     * @param activeResults 本日仍有效的原机结果
     * @param productionDate 本日业务日期
     * @param remainingTargetQty 剩余目标量
     * @param strictUpperLimit 是否严格数量限制
     * @param previousProductionResults 试算前日正量生产集合，正式入口为空
     * @param previousHeldResults 试算前日保机集合，正式入口为空
     * @return 本日生产及降模选择
     */
    private ContinuationDayReduction selectContinuationDayReduction(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> activeResults, LocalDate productionDate,
            int remainingTargetQty, boolean strictUpperLimit, List<LhScheduleResult> previousProductionResults,
            List<LhScheduleResult> previousHeldResults) {
        boolean evaluatingReduction = previousHeldResults != null;
        List<LhScheduleResult> keptResults = this.resolveStableTargetContinuationResults(context, sourceSku,
                activeResults, productionDate, strictUpperLimit, evaluatingReduction, previousProductionResults);
        int requiredMachineCount;
        if (evaluatingReduction) {
            int mapCount = this.resolveContinuationDayMinimumMachineCount(context, sourceSku, productionDate, activeResults);
            requiredMachineCount = this.shouldProtectStrictTargetFromFullRelease(mapCount, remainingTargetQty,
                    strictUpperLimit, this.countDistinctPhysicalMachineCount(activeResults))
                    ? 1 : Math.max(mapCount, this.countDistinctPhysicalMachineCount(keptResults));
        } else {
            requiredMachineCount = this.resolveContinuousProductionMachineCount(context, sourceSku,
                    activeResults, productionDate, remainingTargetQty, strictUpperLimit);
        }
        List<LhScheduleResult> candidates = new ArrayList<>(activeResults);
        candidates.removeAll(keptResults);
        ReductionResult reduction = this.selectContinuationReduction(context, sourceSku, candidates,
                Math.max(0, requiredMachineCount - this.countDistinctPhysicalMachineCount(keptResults)));
        keptResults.addAll(this.resolveProductionResultsAfterReduction(context, sourceSku, candidates, reduction));
        List<LhScheduleResult> stopHoldResults = this.selectContinuousStopHoldCandidates(context, sourceSku,
                activeResults, keptResults, productionDate, reduction.getResults(),
                evaluatingReduction ? previousHeldResults : Collections.emptyList());
        keptResults = this.resolveContinuationProductionResults(context, sourceSku,
                activeResults, keptResults, stopHoldResults, productionDate);
        List<LhScheduleResult> exemptedResults = stopHoldResults.stream().filter(keptResults::contains)
                .collect(Collectors.toList());
        stopHoldResults.removeAll(keptResults);
        return new ContinuationDayReduction(requiredMachineCount, reduction,
                keptResults, stopHoldResults, exemptedResults);
    }

    /**
     * 同一次降模选择的日级结果，仅在本次前置分流及紧接的正式降模之间传递。
     *
     * @author APS
     * @date 2026/11/05
     */
    private static final class ContinuationDayReduction {
        /**
         * 本日应生产的物理机台数。
         */
        private final int requiredMachineCount;
        /**
         * 按日末角色共用的逐班计划，仅在分流到时间下机时生成。
         */
        private Map<LhScheduleResult, LhScheduleResult> productionPlan;
        /**
         * 同日由历史指定班次释放的原机侧，已抵扣月计划退出名额。
         */
        private Map<LhScheduleResult, TimedMachineOffRequest> handoffs = Collections.emptyMap();

        /**
         * 合并两种来源的退出候选，保机与继续生产身份由调用处过滤。
         *
         * @return 按本日指定交接、普通减机顺序排列的原机行
         */
        private List<LhScheduleResult> releaseCandidates() {
            List<LhScheduleResult> selected = reduction.getResults();
            if (handoffs.isEmpty()) {
                return selected;
            }
            List<LhScheduleResult> combined = new ArrayList<>(handoffs.keySet());
            combined.addAll(selected);
            return combined;
        }

        /**
         * 在本日承接最后余量并实际完成的运行侧。
         */
        private final Set<LhScheduleResult> completedCarrier = Collections.newSetFromMap(new IdentityHashMap<>());
        /**
         * 既有降模排序选出的候选及决策原因。
         */
        private final ReductionResult reduction;
        /**
         * 本日生产保留结果。
         */
        private final List<LhScheduleResult> keptResults;
        /**
         * 本日停产保机结果。
         */
        private final List<LhScheduleResult> stopHoldResults;
        /**
         * 胎胚时长豁免后恢复正常生产的原保机候选。
         */
        private final List<LhScheduleResult> exemptedResults;

        /**
         * 保存同一轮选机的完整结果，避免分流和正式降模分别选机。
         *
         * @param requiredMachineCount 应生产物理台数
         * @param reduction 原降模选择
         * @param keptResults 生产保留结果
         * @param stopHoldResults 停产保机结果
         * @param exemptedResults 豁免保机结果
         */
        private ContinuationDayReduction(int requiredMachineCount, ReductionResult reduction,
                List<LhScheduleResult> keptResults, List<LhScheduleResult> stopHoldResults,
                List<LhScheduleResult> exemptedResults) {
            this.requiredMachineCount = requiredMachineCount;
            this.reduction = reduction;
            this.keptResults = keptResults;
            this.stopHoldResults = stopHoldResults;
            this.exemptedResults = exemptedResults;
        }
    }

    /**
     * 原逐日降模入口：非多机台硫化余量收尾继续按日目标机台与既有额度决策。
     * 胎胚时长豁免候选在当日排量确定后追加班次原因，避免将正常保留机台标为豁免。
     *
     * @param context 上下文
     * @param sourceSku 来源SKU
     * @param skuResults 续作结果
     * @param shifts 班次窗口
     */
    private void reduceContinuationMachinesByWorkDate(LhScheduleContext context,
                                                      SkuScheduleDTO sourceSku,
                                                      List<LhScheduleResult> skuResults,
                                                      List<LhShiftConfigVO> shifts) {
        this.reduceContinuationMachinesByWorkDate(context, sourceSku, skuResults, shifts, Collections.emptyMap());
    }

    /**
     * 按逐日选择执行降模；收尾分流已冻结的选择直接复用，不重新更换参与机台。
     *
     * @param context 排程上下文
     * @param sourceSku 来源物料及状态
     * @param skuResults 原续作结果
     * @param shifts 完整真实班次
     * @param frozenPlan 分流时冻结的逐日选择，普通入口为空
     */
    private void reduceContinuationMachinesByWorkDate(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> skuResults, List<LhShiftConfigVO> shifts,
            Map<LocalDate, ContinuationDayReduction> frozenPlan) {
        Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate = groupShiftsByWorkDate(shifts);
        List<LhScheduleResult> activeResults = new ArrayList<LhScheduleResult>(skuResults);
        int remainingTargetQty = Math.max(0, sourceSku.resolveTargetScheduleQty());
        int shortageLookAheadDays = resolveContinuationShortageLookAheadDays(context);
        int rollingDiffQty = 0;
        boolean ending = hasEndingResult(skuResults);
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, ending);
        // 仅余量收尾使用窗口统一额度；胎胚库存硬目标继续保留原分摊口径。
        boolean windowEndingAllocation = ending && skuResults.stream()
                .noneMatch(result -> getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result));
        LocalDate firstProductionDate = shiftMapByDate.keySet().iterator().next();
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : shiftMapByDate.entrySet()) {
            if (CollectionUtils.isEmpty(activeResults)) {
                break;
            }
            LocalDate productionDate = entry.getKey();
            List<LhShiftConfigVO> dayShifts = entry.getValue();
            int dayPlanQty = resolveContinuationDayPlanQtyByDate(sourceSku, productionDate);
            int demandQty = ending
                    ? resolveContinuationDayDemandQtyByDate(sourceSku, productionDate)
                    : resolveContinuationReductionDemandQtyByDate(
                            sourceSku, productionDate, firstProductionDate);
            int todayRequiredQty = rollingDiffQty + demandQty;
            int effectiveDemandQty = policy.isStrictUpperLimit()
                    ? Math.min(Math.max(0, todayRequiredQty), remainingTargetQty)
                    : Math.max(0, demandQty);
            Map<LhScheduleResult, Integer> capacityMap =
                    calculateMachineDailyCapacityMapByDate(context, sourceSku, activeResults, dayShifts);
            int totalCapacity = capacityMap.values().stream().mapToInt(Integer::intValue).sum();
            int totalPlanQty = sumScheduledQtyByShifts(activeResults, dayShifts);
            ContinuationDayReduction selection = frozenPlan.get(productionDate);
            if (selection == null) {
                selection = this.selectContinuationDayReduction(context, sourceSku, activeResults,
                        productionDate, remainingTargetQty, policy.isStrictUpperLimit(), null, null);
            }
            int requiredMachineCount = selection.requiredMachineCount;
            ReductionResult reduction = selection.reduction;
            List<LhScheduleResult> keptResults = selection.keptResults;
            List<LhScheduleResult> stopHoldResults = selection.stopHoldResults;
            List<LhScheduleResult> exemptedStopHoldResults = selection.exemptedResults;
            boolean hasWholeDayUnavailableMachine = capacityMap.values().stream()
                    .anyMatch(capacity -> Objects.isNull(capacity) || capacity <= 0);
            this.logContinuationReduction(context, sourceSku, productionDate, reduction);
            List<LhScheduleResult> occupiedResults = mergeContinuationOccupiedResults(
                    activeResults, keptResults, stopHoldResults);
            if (windowEndingAllocation) {
                // 月计划Map只决定生产机台数量，实际收尾量由窗口剩余目标和日标准有效产能共同控制。
                for (LhScheduleResult result : keptResults) {
                    capacityMap.put(result, this.resolveEndingWindowShiftCapacities(context, result, dayShifts)
                            .values().stream().mapToInt(Integer::intValue).sum());
                }
                this.limitEndingReleaseMachineDayCapacity(context, sourceSku, occupiedResults,
                        keptResults, productionDate, shifts, remainingTargetQty, capacityMap);
                effectiveDemandQty = Math.min(remainingTargetQty, this.sumCapacityForResults(capacityMap, keptResults));
            }
            int keptTodayCapacity = sumCapacityForResults(capacityMap, keptResults);
            boolean recoverable = canContinuationMachinesMeetLookAhead(
                    context, sourceSku, keptResults, shiftMapByDate, productionDate,
                    rollingDiffQty, remainingTargetQty, shortageLookAheadDays, policy);
            log.info("续作多机台按天降模判断, materialCode: {}, 日期: {}, shortageLookAheadDays: {}, dayN计划量: {}, "
                            + "dayN剩余额度: {}, 前日排后差额: {}, 当日需求量: {}, 剩余窗口目标量: {}, 当日生效目标量: {}, 当前在机最大日产能: {}, "
                            + "保留机台当日产能: {}, 当前排产量: {}, 本日生产保留机台数: {}, 是否存在整日不可用机台: {}, "
                            + "是否按统一Map机台数决策: {}, "
                            + "是否满足dayN欠产追补约束: {}",
                    sourceSku.getMaterialCode(), productionDate, shortageLookAheadDays, dayPlanQty,
                    demandQty, rollingDiffQty, todayRequiredQty, remainingTargetQty, effectiveDemandQty, totalCapacity,
                    keptTodayCapacity, totalPlanQty, requiredMachineCount, hasWholeDayUnavailableMachine,
                    true, recoverable);
            applyContinuationDayAllocation(context, sourceSku, activeResults, keptResults, capacityMap,
                    demandQty, effectiveDemandQty, remainingTargetQty, productionDate, dayShifts, shifts,
                    recoverable, false, true,
                    stopHoldResults, selection.releaseCandidates(), selection);
            this.appendContinuousStopHoldExemptionAnalysis(context, exemptedStopHoldResults, dayShifts);
            int actualTodayQty = sumScheduledQtyByShifts(activeResults, dayShifts);
            rollingDiffQty = effectiveDemandQty - actualTodayQty;
            remainingTargetQty = Math.max(0, remainingTargetQty - sumScheduledQtyByShifts(activeResults, dayShifts));
            // 停产保机机台虽然当日排量为0，但仍属于原SKU有效占用，后续业务日必须继续参与独立判断。
            activeResults = occupiedResults;
            log.info("续作多机台每日排后差额, materialCode: {}, 日期: {}, actualTodayQty: {}, rollingDiffQty: {}, nextActiveMachines: {}",
                    sourceSku.getMaterialCode(), productionDate, actualTodayQty, rollingDiffQty, joinMachineCodes(activeResults));
        }
    }

    /**
     * 从现有待下机排序结果中选择当日停产保机候选，不决定候选最终是否继续生产。
     * <p>前后N天峰值相等且高于当日目标是共同条件；新段还需前日目标下降，昨日已保机的机台允许延续。
     * 从独立选机结果尾部挑选保机机台，优先真正释放第一阶段历史命中及正常排序中更应下机的机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param activeResults 当前有效续作机台结果
     * @param keptResults 现有规则选出的生产机台结果
     * @param productionDate 当前业务日
     * @param reductionResults 本轮已经选定的待减机台，保持选择顺序
     * @return 当日原本应停产保机的候选列表，保持首个待保机候选及L/R整组顺序
     */
    private List<LhScheduleResult> selectContinuousStopHoldCandidates(LhScheduleContext context,
                                                                   SkuScheduleDTO sourceSku,
                                                                   List<LhScheduleResult> activeResults,
                                                                   List<LhScheduleResult> keptResults,
                                                                   LocalDate productionDate,
                                                                   List<LhScheduleResult> reductionResults) {
        return this.selectContinuousStopHoldCandidates(context, sourceSku, activeResults, keptResults,
                productionDate, reductionResults, Collections.emptyList());
    }

    /**
     * 复用停产保机选择，分流试算通过前日集合延续保机，不写入正式占用状态。
     *
     * @param context 排程上下文
     * @param sourceSku 来源物料及状态
     * @param activeResults 当前有效结果
     * @param keptResults 本日生产机台
     * @param productionDate 本日业务日期
     * @param reductionResults 原降模排序结果
     * @param previousHeldResults 试算前日保机结果，正式决策为空
     * @return 本日停产保机候选
     */
    private List<LhScheduleResult> selectContinuousStopHoldCandidates(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> activeResults, List<LhScheduleResult> keptResults,
            LocalDate productionDate, List<LhScheduleResult> reductionResults,
            List<LhScheduleResult> previousHeldResults) {
        List<LhScheduleResult> stopHoldResults = new ArrayList<LhScheduleResult>(4);
        int activeMachineCount = this.countDistinctPhysicalMachineCount(activeResults);
        int keptMachineCount = this.countDistinctPhysicalMachineCount(keptResults);
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(productionDate)
                || CollectionUtils.isEmpty(activeResults) || activeMachineCount <= keptMachineCount) {
            return stopHoldResults;
        }
        int checkDays = context.getScheduleConfig().getContinuousMouldOfflineCheckDays();
        // 停产保机比较的是月计划原始DAY_n，不能使用已经扣减或合入欠产的运行态日额度。
        int currentRequiredMachineCount = resolveContinuationDayMinimumMachineCount(
                context, sourceSku, productionDate, activeResults);
        int previousMaxMachineCount = resolveContinuationAroundMaxMachineCount(
                context, sourceSku, activeResults, productionDate, checkDays, false);
        int futureMaxMachineCount = resolveContinuationAroundMaxMachineCount(
                context, sourceSku, activeResults, productionDate, checkDays, true);
        if (!isContinuousStopHoldScenario(activeMachineCount, currentRequiredMachineCount,
                previousMaxMachineCount, futureMaxMachineCount)) {
            log.info("续作停产保机二次校验未命中, factoryCode: {}, batchNo: {}, materialCode: {}, "
                            + "productStatus: {}, 日期: {}, checkDays: {}, 当前理论机台数: {}, "
                            + "前N天最大机台数: {}, 后N天最大机台数: {}, 现有生产机台: {}, 当前有效机台: {}",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                    sourceSku.getProductStatus(), productionDate, checkDays, currentRequiredMachineCount,
                    previousMaxMachineCount, futureMaxMachineCount, joinMachineCodes(keptResults),
                    joinMachineCodes(activeResults));
            return stopHoldResults;
        }
        int targetOccupiedMachineCount = Math.min(activeMachineCount, previousMaxMachineCount);
        int stopHoldMachineCount = Math.max(0, targetOccupiedMachineCount - keptMachineCount);
        if (stopHoldMachineCount <= 0) {
            return stopHoldResults;
        }
        int previousRequiredMachineCount = this.resolveContinuationDayMinimumMachineCount(
                context, sourceSku, productionDate.minusDays(1), activeResults);
        boolean newHoldTriggered = previousRequiredMachineCount > currentRequiredMachineCount;
        // 无新的下降时，只允许昨日已保机的机台延续，不能把其他候选新开为保机段。
        List<LhScheduleResult> removedResults = reductionResults.stream()
                .filter(result -> !keptResults.contains(result))
                .filter(result -> newHoldTriggered || previousHeldResults.contains(result) || context.isContinuousStopHoldDate(
                        result.getLhMachineCode(), productionDate.minusDays(1)))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(removedResults)) {
            log.info("续作停产保机趋势未命中, materialCode: {}, productStatus: {}, 日期: {}, 前日目标机台数: {}, 今日目标机台数: {}, 原因: 无新的下降且没有昨日保机候选",
                    sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate,
                    previousRequiredMachineCount, currentRequiredMachineCount);
            return stopHoldResults;
        }
        Set<String> wholeSingleControlMachineCodes = resolveWholeSingleControlMachineCodes(context, removedResults);
        Map<String, LhScheduleResult> machineCodeResultMap = buildMachineCodeResultMap(removedResults);
        Set<String> stopHoldPhysicalMachineCodeSet = new LinkedHashSet<String>(stopHoldMachineCount);
        for (int index = removedResults.size() - 1;
             index >= 0 && stopHoldPhysicalMachineCodeSet.size() < stopHoldMachineCount; index--) {
            LhScheduleResult result = removedResults.get(index);
            if (stopHoldResults.contains(result)) {
                continue;
            }
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                    result.getLhMachineCode());
            if (stopHoldPhysicalMachineCodeSet.contains(physicalMachineCode)) {
                continue;
            }
            // 正规SKU单控机台必须L/R整组停产保机，不能一侧保机、另一侧释放。
            LhScheduleResult pairResult = resolvePairSingleControlResultInList(
                    result, wholeSingleControlMachineCodes, machineCodeResultMap);
            stopHoldResults.add(result);
            if (Objects.nonNull(pairResult) && !stopHoldResults.contains(pairResult)) {
                stopHoldResults.add(pairResult);
            }
            stopHoldPhysicalMachineCodeSet.add(physicalMachineCode);
        }
        return stopHoldResults;
    }

    /**
     * 在排量分配前确定原停产保机候选是否继续续作原物料，不修改输入集合或资源状态。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param activeResults 当前有效续作机台结果
     * @param keptResults 原规则选出的生产机台
     * @param stopHoldCandidates 原排序选出的停产保机候选
     * @param productionDate 当前业务日
     * @return 最终生产机台；仅命中阈值时加入原停产保机候选，正常下机机台不加入
     */
    private List<LhScheduleResult> resolveContinuationProductionResults(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> activeResults,
            List<LhScheduleResult> keptResults, List<LhScheduleResult> stopHoldCandidates,
            LocalDate productionDate) {
        if (CollectionUtils.isEmpty(stopHoldCandidates)) {
            return keptResults;
        }
        // 首个候选仍是原待下机排序尾部机台，沿用既有整组豁免计算口径。
        boolean continueProduction = this.shouldSkipContinuousStopHoldByEmbryoAvailableHours(
                context, sourceSku, stopHoldCandidates.get(0), productionDate);
        List<LhScheduleResult> productionResults = keptResults;
        if (continueProduction) {
            // 恢复生产资格后仍沿用原续作保留优先级，避免原结果列表顺序改变分量顺序。
            productionResults = this.mergeContinuationOccupiedResults(activeResults, keptResults, stopHoldCandidates);
            productionResults.sort(this.buildContinuationReduceKeepComparator(context, sourceSku));
        }
        String title = continueProduction ? "续作停产保机豁免继续原物料" : "续作停产保机";
        String detail = String.format(
                "factoryCode=%s, batchNo=%s, materialCode=%s, productStatus=%s, 日期=%s, "
                        + "原生产机台=%s, 停产保机候选=%s, 继续原物料=%s, 最终生产机台=%s",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                sourceSku.getProductStatus(), productionDate, this.joinMachineCodes(keptResults),
                this.joinMachineCodes(stopHoldCandidates), continueProduction, this.joinMachineCodes(productionResults));
        log.info("{}, {}", title, detail);
        PriorityTraceLogHelper.appendProcessLog(context, title, detail);
        return productionResults;
    }

    /**
     * 将已命中的胎胚时长豁免原因追加到候选机台当日实际生产班次。
     *
     * @param context 包含当轮阈值参数的排程上下文
     * @param exemptedResults 已恢复原物料生产资格的停产保机候选
     * @param dayShifts 按业务日归属分组的班次，包含前一自然日开始的夜班
     */
    private void appendContinuousStopHoldExemptionAnalysis(LhScheduleContext context,
            List<LhScheduleResult> exemptedResults, List<LhShiftConfigVO> dayShifts) {
        if (CollectionUtils.isEmpty(exemptedResults)) {
            return;
        }
        String thresholdHours = context.getScheduleConfig().getContinuousStopHoldEmbryoAvailableHoursThreshold()
                .stripTrailingZeros().toPlainString();
        String analysis = MessageFormat.format(
                I18nUtil.getMessage("ui.lh.schedule.stopHoldEmbryoHoursExemption"), thresholdHours);
        // 豁免只恢复生产资格；维修、清洗或目标裁量后无量的班次不标为实际豁免生产。
        for (LhScheduleResult result : exemptedResults) {
            dayShifts.stream()
                    .filter(shift -> ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()) > 0)
                    .forEach(shift -> ShiftFieldUtil.appendShiftAnalysis(result, shift.getShiftIndex(), analysis));
        }
    }

    /**
     * 判断胎胚库存是否足以豁免本次月计划降模停产保机。
     * <p>只读取已完成原月计划峰值校验和下机排序后的首个待保机机台。命中后由调用方在排量
     * 分配前保留候选继续生产原物料，不因本规则置零或释放；实际排量仍遵循原续作与收尾约束。
     * 可供时长按业务日期所属月计划的单模日硫化量计算；参数、胎胚库存、日产量或模数无效时
     * 返回false，继续原逻辑，不用硫化秒数或班产反推日产量。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param stopHoldCandidate 本次原本首个待保机结果
     * @param productionDate 当前业务日
     * @return true-原停产保机候选继续续作原物料；false-继续原停产保机逻辑
     */
    private boolean shouldSkipContinuousStopHoldByEmbryoAvailableHours(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            LhScheduleResult stopHoldCandidate,
            LocalDate productionDate) {
        BigDecimal threshold = context.getScheduleConfig()
                .getContinuousStopHoldEmbryoAvailableHoursThreshold();
        Integer embryoStockQty = Objects.nonNull(sourceSku) ? sourceSku.getEmbryoStock() : null;
        // 复用物料、产品状态和业务年月索引，跨月时读取对应月计划的单模日产量。
        FactoryMonthPlanProductionFinalResult monthPlan = Objects.nonNull(sourceSku)
                ? MonthPlanDateResolver.resolvePlan(context, sourceSku.getMaterialCode(),
                        sourceSku.getProductStatus(), productionDate) : null;
        Integer singleMouldDailyQty = Objects.nonNull(monthPlan) ? monthPlan.getDayVulcanizationQty() : null;
        Integer mouldQty = Objects.nonNull(stopHoldCandidate) ? stopHoldCandidate.getMouldQty() : null;
        BigDecimal availableHours = null;
        boolean validThreshold = Objects.nonNull(threshold) && threshold.signum() >= 0;
        boolean validCalculationData = Objects.nonNull(embryoStockQty) && embryoStockQty >= 0
                && Objects.nonNull(singleMouldDailyQty) && singleMouldDailyQty > 0
                && Objects.nonNull(mouldQty) && mouldQty > 0;
        if (validThreshold && validCalculationData) {
            // 库存÷单模日产量÷模数×24；合并分母并只舍入一次，避免中间精度影响阈值比较。
            availableHours = BigDecimalUtils.valueOf(embryoStockQty).multiply(HOURS_PER_DAY)
                    .divide(BigDecimalUtils.valueOf(singleMouldDailyQty).multiply(BigDecimalUtils.valueOf(mouldQty)),
                            EMBRYO_AVAILABLE_HOURS_SCALE, RoundingMode.HALF_UP);
        }
        boolean skipStopHold = Objects.nonNull(availableHours)
                && availableHours.compareTo(threshold) > 0;
        log.info("续作月计划降模停产保机胎胚时长判断, factoryCode: {}, batchNo: {}, 日期: {}, machineCode: {}, "
                        + "materialCode: {}, embryoStockQty: {}, singleMouldDailyQty: {}, mouldQty: {}, "
                        + "availableHours: {}, thresholdHours: {}, "
                        + "validThreshold: {}, validCalculationData: {}, skipStopHold: {}",
                context.getFactoryCode(), context.getBatchNo(), productionDate,
                Objects.nonNull(stopHoldCandidate) ? stopHoldCandidate.getLhMachineCode() : null,
                Objects.nonNull(sourceSku) ? sourceSku.getMaterialCode() : null, embryoStockQty,
                singleMouldDailyQty, mouldQty, availableHours, threshold,
                validThreshold, validCalculationData, skipStopHold);
        return skipStopHold;
    }

    /**
     * 按物理机台口径统计结果列表中的有效机台数，单控L/R合并为一台。
     *
     * @param resultList 排程结果列表
     * @return 去重后的物理机台数
     */
    private int countDistinctPhysicalMachineCount(List<LhScheduleResult> resultList) {
        if (CollectionUtils.isEmpty(resultList)) {
            return 0;
        }
        return (int) resultList.stream()
                .filter(Objects::nonNull)
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotEmpty)
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode)
                .filter(StringUtils::isNotEmpty)
                .distinct()
                .count();
    }

    /**
     * 按物理机台口径拼接机台编码，单控L/R合并并按编码升序输出。
     *
     * @param resultList 排程结果列表
     * @return 物理机台编码文本；无机台时返回“-”
     */
    private String joinPhysicalMachineCodes(List<LhScheduleResult> resultList) {
        if (CollectionUtils.isEmpty(resultList)) {
            return "-";
        }
        String machineCodes = resultList.stream()
                .filter(Objects::nonNull)
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotEmpty)
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode)
                .filter(StringUtils::isNotEmpty)
                .distinct()
                .sorted()
                .collect(Collectors.joining(","));
        return StringUtils.isEmpty(machineCodes) ? "-" : machineCodes;
    }

    /**
     * 计算当前业务日前或后的N天最大理论续作机台数。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param activeResults 当前有效续作机台结果
     * @param productionDate 当前业务日
     * @param checkDays 前后校验自然日数量
     * @param future true-计算后N天；false-计算前N天
     * @return 指定方向N天内最大理论机台数
     */
    private int resolveContinuationAroundMaxMachineCount(LhScheduleContext context,
                                                         SkuScheduleDTO sourceSku,
                                                         List<LhScheduleResult> activeResults,
                                                         LocalDate productionDate,
                                                         int checkDays,
                                                         boolean future) {
        int maxMachineCount = 0;
        for (int dayOffset = 1; dayOffset <= checkDays; dayOffset++) {
            LocalDate checkDate = future
                    ? productionDate.plusDays(dayOffset) : productionDate.minusDays(dayOffset);
            // 前后自然日统一读取原始月计划，跨月数据由基础数据初始化阶段提前装入上下文。
            int requiredMachineCount = resolveContinuationDayMinimumMachineCount(
                    context, sourceSku, checkDate, activeResults);
            maxMachineCount = Math.max(maxMachineCount, requiredMachineCount);
        }
        return maxMachineCount;
    }

    /**
     * 合并生产机台和停产保机机台，保持原有效机台顺序。
     *
     * @param activeResults 当前有效续作结果
     * @param keptResults 生产机台结果
     * @param stopHoldResults 停产保机结果
     * @return 下一业务日继续参与判断的占用结果
     */
    private List<LhScheduleResult> mergeContinuationOccupiedResults(List<LhScheduleResult> activeResults,
                                                                    List<LhScheduleResult> keptResults,
                                                                    List<LhScheduleResult> stopHoldResults) {
        List<LhScheduleResult> occupiedResults = new ArrayList<LhScheduleResult>(activeResults.size());
        for (LhScheduleResult result : activeResults) {
            if (keptResults.contains(result) || stopHoldResults.contains(result)) {
                occupiedResults.add(result);
            }
        }
        return occupiedResults;
    }

    /**
     * 解析非收尾续作降模使用的当日需求量。
     * <p>降模减机台只按当日日计划判断在机数量；首日先扣除排程日晚班已完成量，
     * 历史欠产继续交由既有欠产阈值与续作补偿链路处理，不能阻止冗余续作机台释放。</p>
     *
     * @param sourceSku 来源SKU
     * @param productionDate 当前业务日
     * @param firstProductionDate 窗口首个业务日
     * @return 降模使用的当日需求量
     */
    private int resolveContinuationReductionDemandQtyByDate(SkuScheduleDTO sourceSku,
                                                              LocalDate productionDate,
                                                              LocalDate firstProductionDate) {
        int dayPlanQty = resolveContinuationDayPlanQtyByDate(sourceSku, productionDate);
        int remainingQty = resolveContinuationDayDemandQtyByDate(sourceSku, productionDate);
        int dailyDemandQty = Math.min(dayPlanQty, remainingQty);
        if (productionDate != null && productionDate.equals(firstProductionDate)) {
            dailyDemandQty = Math.min(dailyDemandQty,
                    Math.max(0, dayPlanQty - Math.max(0, sourceSku.getScheduleDayFinishQty())));
        }
        log.debug("续作多机台降模当日需求解析, materialCode: {}, 日期: {}, dayN: {}, 账本剩余: {}, "
                        + "排程日晚班完成量: {}, 降模需求量: {}",
                sourceSku.getMaterialCode(), productionDate, dayPlanQty, remainingQty,
                sourceSku.getScheduleDayFinishQty(), dailyDemandQty);
        return Math.max(0, dailyDemandQty);
    }

    /**
     * 从统一Map获取指定自然日所需的续作目标总机台数。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param productionDate 当前自然日
     * @return 目标总机台数
     */
    private int resolveContinuationDayMinimumMachineCount(LhScheduleContext context,
                                                          SkuScheduleDTO sourceSku,
                                                          LocalDate productionDate) {
        return this.resolveContinuationDayMinimumMachineCount(
                context, sourceSku, productionDate, null);
    }

    /**
     * 从统一Map获取指定自然日所需的续作目标总机台数，并对缺失结果执行释放型安全保护。
     * <p>目标总数已经由日模具计算统一确定，单控L/R只影响当前有效机台数统计和整组保留，
     * 不允许在续作阶段再次按日标准产能折算目标台数。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param productionDate 当前自然日
     * @param machineResults 当前续作机台结果列表；结果缺失时保留其当前有效数量
     * @return 目标总机台数
     */
    private int resolveContinuationDayMinimumMachineCount(LhScheduleContext context,
                                                          SkuScheduleDTO sourceSku,
                                                          LocalDate productionDate,
                                                          List<LhScheduleResult> machineResults) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(productionDate)
                || StringUtils.isEmpty(sourceSku.getMaterialCode())
                || StringUtils.isEmpty(sourceSku.getProductStatus())) {
            return 0;
        }
        if (!this.lhDailyMouldCalcService.hasRequiredMachineCount(
                context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate)) {
            int safeRetainedMachineCount = this.countDistinctPhysicalMachineCount(machineResults);
            log.warn("续作目标机台数Map结果缺失，保持当前机台避免误降模, factoryCode: {}, batchNo: {}, "
                            + "materialCode: {}, productStatus: {}, productionDate: {}, currentMachineCount: {}",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                    sourceSku.getProductStatus(), productionDate, safeRetainedMachineCount);
            return safeRetainedMachineCount;
        }
        return this.lhDailyMouldCalcService.getRequiredMachineCount(
                context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate);
    }

    /**
     * 解析当前业务日最终生产机台数。
     * <p>生产机台数依据当前自然日的月计划目标，累计净欠产不增加原机保留台数；T-1与T目标持平时，T日保留MES已在机的
     * 非收尾、非严格限量续作机台，承接提前增机。前后N日仍只参与停产保机物理占用判断。
     * 严格目标仍有剩余且Map目标为0时，
     * 暂留一台现有物理机台继续清量，避免整组释放后出现“余量未排完却收尾下机”。该保护不改写Map，
     * 也不按日计划、班产或余量重新推算目标机台数。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param activeResults 当前有效续作机台
     * @param productionDate 当前业务日
     * @param remainingTargetQty 当前严格目标剩余量
     * @param strictUpperLimit 是否按严格目标量控制
     * @return 当前业务日最终生产机台数
     */
    private int resolveContinuousProductionMachineCount(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            List<LhScheduleResult> activeResults,
            LocalDate productionDate,
            int remainingTargetQty,
            boolean strictUpperLimit) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(productionDate)
                || CollectionUtils.isEmpty(activeResults)) {
            return 0;
        }
        int currentRequiredMachineCount = resolveContinuationDayMinimumMachineCount(
                context, sourceSku, productionDate, activeResults);
        int currentPhysicalMachineCount = this.countDistinctPhysicalMachineCount(activeResults);
        boolean strictTargetReleaseProtected = this.shouldProtectStrictTargetFromFullRelease(
                currentRequiredMachineCount, remainingTargetQty,
                strictUpperLimit, currentPhysicalMachineCount);
        // 只调整续作本日保留数量，不回写统一Map，也不恢复已因其他业务规则退出的机台。
        int stableTargetContinuationMachineCount = this.countDistinctPhysicalMachineCount(
                this.resolveStableTargetContinuationResults(
                        context, sourceSku, activeResults, productionDate, strictUpperLimit));
        int effectiveProductionMachineCount = strictTargetReleaseProtected
                ? 1 : Math.max(currentRequiredMachineCount, stableTargetContinuationMachineCount);
        log.info("续作统一Map当前日生产机台数, factoryCode: {}, batchNo: {}, materialCode: {}, "
                        + "productStatus: {}, 日期: {}, Map目标总机台数: {}, 当前有效物理机台数: {}, "
                        + "严格目标剩余量: {}, 严格目标控制: {}, 释放保护: {}, 实际生产机台数: {}",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                sourceSku.getProductStatus(), productionDate, currentRequiredMachineCount,
                currentPhysicalMachineCount, Math.max(0, remainingTargetQty), strictUpperLimit,
                strictTargetReleaseProtected, effectiveProductionMachineCount);
        return effectiveProductionMachineCount;
    }

    /**
     * 相邻日月计划目标机台数持平时，识别当日不应降模的有效续作机台。
     * <p>只承接已通过续作准入的当前有效结果，沿用MES初始化快照及空状态按正规的既有口径；
     * 首日使用MES身份，后续日使用前日实际生产结果；不复活已下机结果，不豁免收尾和严格限量。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源物料及产品状态
     * @param activeResults 当前有效续作结果
     * @param productionDate 当前业务日
     * @param strictUpperLimit 是否受严格数量上限控制
     * @return 应保留的有效续作结果，后续仍按真实可用窗口分配班次量
     */
    private List<LhScheduleResult> resolveStableTargetContinuationResults(
            LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> activeResults, LocalDate productionDate,
            boolean strictUpperLimit) {
        return this.resolveStableTargetContinuationResults(context, sourceSku, activeResults, productionDate,
                strictUpperLimit, false, null);
    }

    /**
     * 按非收尾逐日节奏试算持平保护，前日生产集合来自同一次试算而非未降模初排。
     *
     * @param context 排程上下文
     * @param sourceSku 来源物料及状态
     * @param activeResults 当前有效结果
     * @param productionDate 本日业务日期
     * @param strictUpperLimit 是否严格数量限制
     * @param evaluatingReduction 是否忽略尚未校正的初排收尾标记
     * @param previousProductionResults 试算前日正量生产结果，正式决策为空
     * @return 本日持平保护结果
     */
    private List<LhScheduleResult> resolveStableTargetContinuationResults(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> activeResults, LocalDate productionDate,
            boolean strictUpperLimit, boolean evaluatingReduction,
            List<LhScheduleResult> previousProductionResults) {
        if (Objects.isNull(context.getScheduleDate()) || strictUpperLimit
                || CollectionUtils.isEmpty(activeResults)
                || (!evaluatingReduction && this.hasEndingResult(activeResults))) {
            return new ArrayList<LhScheduleResult>(0);
        }
        LocalDate previousDate = productionDate.minusDays(1);
        String materialCode = sourceSku.getMaterialCode();
        String productStatus = sourceSku.getProductStatus();
        // 两日维度必须真实存在，禁止将缺失的Map结果当成0判断持平。
        if (!this.lhDailyMouldCalcService.hasRequiredMachineCount(context, materialCode, productStatus, previousDate)
                || !this.lhDailyMouldCalcService.hasRequiredMachineCount(context, materialCode, productStatus, productionDate)
                || this.lhDailyMouldCalcService.getRequiredMachineCount(context, materialCode, productStatus, previousDate)
                != this.lhDailyMouldCalcService.getRequiredMachineCount(context, materialCode, productStatus, productionDate)) {
            return new ArrayList<LhScheduleResult>(0);
        }
        LocalDate firstProductionDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        if (productionDate.isAfter(firstProductionDate)) {
            if (previousProductionResults != null) {
                return activeResults.stream().filter(previousProductionResults::contains)
                        .collect(Collectors.toList());
            }
            // activeResults已排除普通降模退出机台；只承接前日有排量且非停产保机的生产结果。
            List<LhShiftConfigVO> previousShifts = this.groupShiftsByWorkDate(context.getScheduleWindowShifts())
                    .get(previousDate);
            return activeResults.stream()
                    .filter(this::isPureContinuousResult)
                    .filter(result -> !context.isContinuousStopHoldDate(result.getLhMachineCode(), previousDate))
                    .filter(result -> this.sumScheduledQtyByShifts(Collections.singletonList(result), previousShifts) > 0)
                    .collect(Collectors.toCollection(() -> new ArrayList<LhScheduleResult>(activeResults.size())));
        }
        if (!productionDate.equals(firstProductionDate)) {
            return new ArrayList<LhScheduleResult>(0);
        }
        return activeResults.stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> {
                    LhMachineOnlineInfo onlineInfo = context.resolveContinuationOnlineInfo(result.getLhMachineCode());
                    if (Objects.isNull(onlineInfo)) {
                        return false;
                    }
                    String onlineStatus = StringUtils.trim(onlineInfo.getProductStatus());
                    // 与续作身份识别共用业务口径：MES未填产品状态表示正规产品。
                    if (StringUtils.isEmpty(onlineStatus)) {
                        onlineStatus = TrialStatusEnum.FORMAL.getCode();
                    }
                    return StringUtils.equals(materialCode, StringUtils.trim(onlineInfo.getMaterialCode()))
                            && StringUtils.equals(productStatus, onlineStatus);
                })
                .collect(Collectors.toCollection(() -> new ArrayList<LhScheduleResult>(activeResults.size())));
    }

    /**
     * 判断严格目标是否需要阻止统一Map把续作物理机台整组释放。
     *
     * <p>Map目标仍是机台数唯一数据源，本方法不计算新的目标机台数，只在Map明确为0、
     * 严格目标仍有剩余时保留一台现有物理机台完成清量。目标完成后下一业务日继续按Map=0释放。</p>
     *
     * @param mapTargetMachineCount 统一Map目标总机台数
     * @param remainingTargetQty 当前严格目标剩余量
     * @param strictUpperLimit 是否按严格目标量控制
     * @param currentPhysicalMachineCount 当前有效物理机台数
     * @return true-阻止整组释放并暂留一台；false-完全按Map执行
     */
    private boolean shouldProtectStrictTargetFromFullRelease(
            int mapTargetMachineCount,
            int remainingTargetQty,
            boolean strictUpperLimit,
            int currentPhysicalMachineCount) {
        return strictUpperLimit
                && remainingTargetQty > 0
                && mapTargetMachineCount <= 0
                && currentPhysicalMachineCount > 0;
    }

    /**
     * 判断当前业务日是否满足停产保机形态。
     *
     * @param activeMachineCount 当前有效续作机台数
     * @param currentRequiredMachineCount 当日理论生产机台数
     * @param previousMaxMachineCount 前N天最大理论机台数
     * @param futureMaxMachineCount 后N天最大理论机台数
     * @return true-应按当日理论机台数生产并保留额外机台；false-沿用普通后看决策
     */
    private boolean isContinuousStopHoldScenario(int activeMachineCount,
                                                 int currentRequiredMachineCount,
                                                 int previousMaxMachineCount,
                                                 int futureMaxMachineCount) {
        return activeMachineCount > currentRequiredMachineCount
                && previousMaxMachineCount == futureMaxMachineCount
                && previousMaxMachineCount > currentRequiredMachineCount;
    }

    /**
     * 判断续作机台结果列表是否全部为单控机台。
     * <p>全部为单控机台时，硫化日标准量需要折半计算最小机台数，
     * 避免误判单台单控机台即可覆盖日计划量。</p>
     *
     * @param context 排程上下文
     * @param machineResults 续作机台结果列表
     * @return true-全部为单控机台；false-包含非单控机台或列表为空
     */
    private boolean isAllSingleControlMachines(LhScheduleContext context,
                                               List<LhScheduleResult> machineResults) {
        if (context == null || CollectionUtils.isEmpty(machineResults)) {
            return false;
        }
        for (LhScheduleResult result : machineResults) {
            if (result == null || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            if (!LhSingleControlMachineUtil.isConfiguredSingleControlMachine(
                    context, result.getLhMachineCode())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 解析来源SKU对应的续作机台结果列表。
     * <p>用于在不直接持有skuResults的场景（如增机台判断）中，
     * 从排程上下文获取当前续作机台，以判断是否为单控机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return 续作机台结果列表
     */
    private List<LhScheduleResult> resolveContinuousMachineResults(LhScheduleContext context,
                                                                   SkuScheduleDTO sourceSku) {
        return resultSupport.resolveContinuousMachineResults(context, sourceSku);
    }

    /**
     * 解析续作降模使用的 SKU 日标准产量。
     * <p>优先使用硫化日标准产量主数据；无主数据时回退 SKU 日产能，再回退三班班产。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return SKU日标准产量
     */
    private int resolveContinuationDailyStandardQty(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (sourceSku == null) {
            return 0;
        }
        int dailyStandardQty = 0;
        if (context != null && StringUtils.isNotEmpty(sourceSku.getMaterialCode())) {
            dailyStandardQty = ShiftCapacityResolverUtil.resolveDailyStandardQty(
                    context, sourceSku.getMaterialCode());
        }
        if (dailyStandardQty <= 0) {
            dailyStandardQty = Math.max(0, sourceSku.getDailyCapacity());
        }
        if (dailyStandardQty <= 0) {
            dailyStandardQty = Math.max(0, sourceSku.getShiftCapacity())
                    * LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY;
        }
        return dailyStandardQty;
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 构建续作多机台分组键。
     * <p>同物料且共享同一份日计划账本的续作副本，才视为同一个业务SKU多机台集合。</p>
     *
     * @param sourceSku 来源SKU
     * @return 分组键
     */
    private String buildContinuationGroupKey(SkuScheduleDTO sourceSku) {
        if (sourceSku == null) {
            return "";
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap = sourceSku.getDailyPlanQuotaMap();
        String quotaIdentity = quotaMap != null
                ? String.valueOf(System.identityHashCode(quotaMap))
                : "SKU-" + System.identityHashCode(sourceSku);
        return MonthPlanDateResolver.buildMaterialStatusKey(
                sourceSku.getMaterialCode(), sourceSku.getProductStatus())
                + "#" + quotaIdentity;
    }

    /**
     * 构建续作降模分组键。
     * <p>普通续作仍按共享日计划账本分组；收尾严格控量需要按物料统一收口，
     * 避免单控左右侧因运行态对象不同被拆成两组后各自满排。</p>
     *
     * @param result 续作结果
     * @param sourceSku 来源SKU
     * @return 降模分组键
     */
    private String buildReduceMouldGroupKey(LhScheduleResult result, SkuScheduleDTO sourceSku) {
        if (sourceSku == null) {
            return "";
        }
        boolean ending = result != null && "1".equals(result.getIsEnd());
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, ending);
        if (ending && policy.isStrictUpperLimit()) {
            return MonthPlanDateResolver.buildMaterialStatusKey(
                    sourceSku.getMaterialCode(), sourceSku.getProductStatus())
                    + "#STRICT_ENDING";
        }
        return buildContinuationGroupKey(sourceSku);
    }

    /**
     * 多机台续作收尾目标量决策。
     * <p>同一收尾 SKU 同时在多台机台续作时，该物料属于共用胎胚，必须先统一按
     * “仅取硫化余量”口径收口，再进入降模释放机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     */
    private void applyMultiMachineEndingTargetRule(LhScheduleContext context,
                                                   SkuScheduleDTO sourceSku,
                                                   List<LhScheduleResult> skuResults) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(skuResults)
                || !hasEndingResult(skuResults)) {
            return;
        }
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, true);
        if (!policy.isStrictUpperLimit()) {
            return;
        }
        int originalTargetQty = sourceSku.resolveTargetScheduleQty();
        int endingTargetQty;
        String ruleName;
        boolean embryoStockEndingTargetApplied = getTargetScheduleQtyResolver()
                .applyEmbryoStockEndingTargetQtyIfNecessary(context, sourceSku, "续作多机台收尾");
        if (embryoStockEndingTargetApplied) {
            endingTargetQty = sourceSku.resolveTargetScheduleQty();
            ruleName = "成型胎胚库存收尾-直接按胎胚库存";
        } else {
            endingTargetQty = resolveMultiMachineEndingTargetQty(context, sourceSku, skuResults);
            if (originalTargetQty != endingTargetQty) {
                endingTargetQty = getTargetScheduleQtyResolver().upsizeEndingTargetQty(context, sourceSku);
            }
            ruleName = "多机台收尾共用胎胚仅取硫化余量";
        }
        log.info("续作多机台收尾目标量决策, materialCode: {}, 机台列表: {}, 原目标量: {}, "
                        + "收尾目标量: {}, surplusQty: {}, embryoStock: {}, rule: {}",
                sourceSku.getMaterialCode(), joinMachineCodes(skuResults), originalTargetQty,
                endingTargetQty, Math.max(0, sourceSku.getSurplusQty()),
                Math.max(0, sourceSku.getEmbryoStock()), ruleName);
    }

    /**
     * 解析多机台续作收尾目标量。
     * <p>同物料多机台属于共用胎胚，只取硫化余量；单胎胚仍取 MAX(硫化余量, 胎胚库存)。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     * @return 收尾目标量
     */
    private int resolveMultiMachineEndingTargetQty(LhScheduleContext context,
                                                   SkuScheduleDTO sourceSku,
                                                   List<LhScheduleResult> skuResults) {
        int endingDemandQty;
        if (!CollectionUtils.isEmpty(skuResults)) {
            endingDemandQty = resolveEndingDemandQty(context, skuResults.get(0));
        } else {
            // 兜底：同物料多机台属于共用胎胚只取硫化余量；单胎胚才取 MAX。
            int surplusQty = Math.max(0, sourceSku.getSurplusQty());
            int embryoStock = Math.max(0, sourceSku.getEmbryoStock());
            endingDemandQty = SkuTagEnum.ENDING.getCode().equals(sourceSku.getSkuTag())
                    && getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sourceSku)
                    ? surplusQty : Math.max(surplusQty, embryoStock);
        }
        return ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(endingDemandQty, sourceSku.getMouldQty());
    }

    /**
     * 抬高续作多机台 SKU 目标量下限，防止满排模式单台机台窗口产能被误当成整组 SKU 目标量。
     * <p>满排模式下 S4.3 的 {@code resolveInitialTargetQty} 会把目标量初始化为单台机台
     * 理论窗口产能（如 128/144）。同一 SKU 由多台机台续作时，该目标量作为整组共享账本会
     * 在扣账阶段把应保留的机台按结果列表顺序裁剪为 0，导致“该续作没有续作/该降模没降模/
     * 减机台班次不对”等反复出现的问题。</p>
     * <p>本方法在降模决策前统一收口：</p>
     * <ul>
     *   <li>收尾（严格上限）SKU：同物料多机台属于共用胎胚，目标量按“仅取硫化余量”口径抬高；</li>
     *   <li>非收尾多机台：目标量取“窗口剩余日计划”和“保留机台合计窗口产能”的较大值，
     *   保证 dayN 计划可以排完、保留机台不会被账本提前清零。</li>
     * </ul>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param skuResults 同SKU续作机台结果
     * @param shifts 排程窗口班次
     */
    private void raiseMultiMachineContinuationTargetFloor(LhScheduleContext context,
                                                          SkuScheduleDTO sourceSku,
                                                          List<LhScheduleResult> skuResults,
                                                          List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || CollectionUtils.isEmpty(skuResults)) {
            return;
        }
        int currentTargetQty = Math.max(0, sourceSku.resolveTargetScheduleQty());
        int floorTargetQty = currentTargetQty;
        String ruleName;
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, hasEndingResult(skuResults));
        if (policy.isStrictUpperLimit()) {
            // 收尾多机台目标量必须以“共用胎胚仅取硫化余量”为准，不能停留在满排模式单机台产能。
            floorTargetQty = Math.max(floorTargetQty,
                    resolveMultiMachineEndingTargetQty(context, sourceSku, skuResults));
            ruleName = "收尾多机台共用胎胚仅取硫化余量";
        } else {
            // 非收尾多机台：窗口剩余日计划决定本轮要排完的量，保留机台合计窗口产能决定满排上限，
            // 两者取大后作为账本下限，保证按 dayN 保留的生产机台不会被后续裁剪清成 0。
            int windowRemainingPlanQty = SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap());
            int machineWindowCapacitySum = 0;
            for (LhScheduleResult result : skuResults) {
                machineWindowCapacitySum += calculateMachineWindowCapacity(context, result, shifts);
            }
            floorTargetQty = Math.max(floorTargetQty, Math.max(windowRemainingPlanQty, machineWindowCapacitySum));
            ruleName = "非收尾多机台满排窗口产能";
        }
        if (floorTargetQty > currentTargetQty) {
            // 严格收尾沿用目标预算；非严格续作只抬高窗口目标，保留独立的真实余量账本。
            if (policy.isStrictUpperLimit()) {
                this.getTargetScheduleQtyResolver().applyProductionTargetState(
                        context, sourceSku, floorTargetQty, "续作多机台目标量下限");
            } else {
                this.getTargetScheduleQtyResolver().applyContinuationTargetFloor(
                        context, sourceSku, floorTargetQty, "续作多机台目标量下限");
            }
        }
        log.info("续作多机台目标量下限同步, materialCode: {}, productStatus: {}, 原目标量: {}, 下限目标量: {}, "
                        + "窗口剩余日计划: {}, 机台数: {}, rule: {}",
                sourceSku.getMaterialCode(), sourceSku.getProductStatus(), currentTargetQty, floorTargetQty,
                SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap()),
                skuResults.size(), ruleName);
    }

    /**
     * 统计续作业务分组对应的机台数。
     *
     * @param continuousSkuList 续作SKU列表
     * @return 分组机台数
     */
    private Map<String, Integer> buildContinuationGroupMachineCountMap(List<SkuScheduleDTO> continuousSkuList) {
        Map<String, Integer> groupMachineCountMap = new LinkedHashMap<String, Integer>(16);
        if (CollectionUtils.isEmpty(continuousSkuList)) {
            return groupMachineCountMap;
        }
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (sku == null) {
                continue;
            }
            String groupKey = buildContinuationGroupKey(sku);
            groupMachineCountMap.merge(groupKey, 1, Integer::sum);
        }
        return groupMachineCountMap;
    }

    /**
     * 判断续作SKU在当前排程窗口内是否完全没有日计划量。
     *
     * @param sku 续作SKU
     * @return true-当前窗口无日计划量
     */
    private boolean isContinuousWindowNoDailyPlan(SkuScheduleDTO sku) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return false;
        }
        for (SkuDailyPlanQuotaDTO quota : sku.getDailyPlanQuotaMap().values()) {
            if (quota != null && quota.getDayPlanQty() > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断续作SKU是否应在正式排产前释放机台。
     * <p>统一处理两类无有效续作需求场景：</p>
     * <ol>
     *   <li>硫化余量和胎胚库存均为0，不允许残留dayN把零目标重新放大为满窗口产能；</li>
     *   <li>窗口无计划且无历史欠产，后续虽有月计划但全部超出提前生产范围，不允许提前消费远期计划。</li>
     * </ol>
     * <p>真实在机且余量超过阈值的窗口无计划来源继续原机续作。
     * 胎胚库存收尾保留既有严格库存目标；精确历史前料旧余量不受远期计划释放规则影响，
     * 与窗口及月底均无计划的续作一起进入严格硫化余量清尾。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     * @return true-释放机台；false-继续进入续作目标判断
     */
    private boolean shouldReleaseContinuousSkuBeforeScheduling(
            LhScheduleContext context, SkuScheduleDTO sku,
            DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(shortageQuotaPlan)) {
            return false;
        }
        if (isZeroSurplusAndEmbryoStock(sku)
                && Math.max(0, shortageQuotaPlan.getHistoryShortageQty()) <= 0) {
            return true;
        }
        if (!shortageQuotaPlan.isNoWindowPlan()
                || Math.max(0, shortageQuotaPlan.getHistoryShortageQty()) > 0
                || getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sku)) {
            return false;
        }
        if (Math.max(0, sku.getSurplusQty()) <= 0) {
            return true;
        }
        // 精确历史前料的旧余量必须先在原机严格收尾，未来计划只约束新增需求。
        if (sku.isMountedSurplusContinuationOnly()
                || HistoricalBeforeRemainderPolicy.hasOriginalRemainder(context, sku)) {
            return false;
        }
        return this.isFuturePlanOutsideEarlyProductionRange(context, sku, shortageQuotaPlan);
    }

    /**
     * 判断窗口无计划续作SKU是否仍需按硫化余量继续排产。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     * @return true-仍有硫化余量，继续续作并按收尾释放机台；false-沿用原规则
     */
    private boolean shouldFinishWindowNoPlanContinuousSurplus(
            LhScheduleContext context, SkuScheduleDTO sku,
            DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (sku == null || shortageQuotaPlan == null || shortageQuotaPlan.getHistoryShortageQty() > 0
                || sku.getSurplusQty() <= 0) {
            return false;
        }
        if (sku.isMountedSurplusContinuationOnly()) {
            return true;
        }
        return shortageQuotaPlan.isNoWindowPlan()
                && (HistoricalBeforeRemainderPolicy.hasOriginalRemainder(context, sku)
                || !this.isFuturePlanOutsideEarlyProductionRange(context, sku, shortageQuotaPlan));
    }

    /**
     * 判断窗口后月计划是否全部超出提前生产允许范围。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     * @return true-存在窗口后计划，但提前生产截止日前没有正计划；false-无远期计划或范围内已有计划
     */
    private boolean isFuturePlanOutsideEarlyProductionRange(
            LhScheduleContext context, SkuScheduleDTO sku,
            DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (Objects.isNull(context) || Objects.isNull(sku) || Objects.isNull(shortageQuotaPlan)
                || shortageQuotaPlan.getFutureMonthPlanQtyAfterWindow() <= 0
                || Objects.isNull(context.getWindowEndDate())) {
            return false;
        }
        LocalDate windowEndDate = context.getWindowEndDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate earlyProductionMaxDate = EarlyProductionChecker.resolveEarlyProductionMaxDate(
                context, windowEndDate);
        LocalDate firstFuturePlanDate = EarlyProductionChecker.resolveFirstFuturePlanDate(
                context, sku, windowEndDate, earlyProductionMaxDate);
        return Objects.isNull(firstFuturePlanDate);
    }

    /**
     * 判断SKU是否已经没有可消费的硫化余量和胎胚库存。
     *
     * @param sku 续作SKU
     * @return true-余量和胎胚库存均为0；false-仍有有效生产目标
     */
    private boolean isZeroSurplusAndEmbryoStock(SkuScheduleDTO sku) {
        return Objects.nonNull(sku)
                && Math.max(0, sku.getSurplusQty()) <= 0
                && Math.max(0, sku.getEmbryoStock()) <= 0;
    }

    /**
     * 将窗口无计划但仍有余量的续作SKU同步为严格收尾目标。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     */
    private void applyContinuousWindowNoPlanSurplusStrictTarget(
            LhScheduleContext context, SkuScheduleDTO sku,
            DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        sku.setSkuTag(SkuTagEnum.ENDING.getCode());
        if (sku.getEndingDaysRemaining() <= 0) {
            sku.setEndingDaysRemaining(1);
        }
        // 复用统一收尾目标量和账本同步，避免窗口dayN为0时结果被回裁。
        int strictTargetQty = getTargetScheduleQtyResolver().upsizeEndingTargetQty(context, sku);
        if (log.isInfoEnabled()) {
            log.info("续作窗口无日计划但仍有硫化余量，继续按余量严格排产, 工厂: {}, 批次: {}, 排程日期: {}, "
                            + "物料: {}, 状态: {}, 机台: {}, 硫化余量: {}, 窗口后计划量: {}, "
                            + "本月历史欠产: {}, 严格目标量: {}, 是否仅限原机续作: {}",
                    context.getFactoryCode(), context.getBatchNo(),
                    LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                    sku.getMaterialCode(), sku.getProductStatus(), sku.getContinuousMachineCode(),
                    sku.getSurplusQty(), sku.getFutureMonthPlanQtyAfterWindow(),
                    shortageQuotaPlan.getHistoryShortageQty(), strictTargetQty,
                    sku.isMountedSurplusContinuationOnly());
        }
    }

    /**
     * 判断续作收尾小余量是否允许本次不排产。
     *
     * <p>这是“收尾小余量 + 比例未豁免 + 前次同物料同状态累计计划已覆盖前次余量”的特殊不排产规则；
     * 仍有硫化余量的试制、量试续作必须排产，不适用本规则。非收尾SKU、余量大于参数值、
     * 余量占原始TOTAL_QTY达到比例阈值或前次累计计划尚未覆盖历史余量时，
     * 继续沿用原收尾排产规则。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param isEnding 是否收尾
     * @return true-本次不排产并释放续作机台；false-继续按原规则排产
     */
    private boolean shouldSkipSmallEndingSurplusContinuous(LhScheduleContext context,
                                                           SkuScheduleDTO sku,
                                                           boolean isEnding) {
        if (!isEnding || sku == null) {
            return false;
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        if (surplusQty > 0 && PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)) {
            log.info("续作试制量试SKU有硫化余量，跳过收尾小余量不排产规则, materialCode: {}, "
                            + "productStatus: {}, constructionStage: {}, machineCode: {}, surplusQty: {}",
                    sku.getMaterialCode(), sku.getProductStatus(), sku.getConstructionStage(),
                    sku.getContinuousMachineCode(), surplusQty);
            return false;
        }
        int toleranceQty = SmallEndingSurplusSkipRule.resolveToleranceQty(context);
        long previousPlannedQty = SmallEndingSurplusSkipRule.resolvePreviousPlannedQty(
                context, sku);
        boolean previousPlanCompleted = SmallEndingSurplusSkipRule.isPreviousPlanCompleted(context, sku);
        boolean skip = SmallEndingSurplusSkipRule.shouldSkip(context, sku, isEnding);
        log.info("续作收尾小余量前次累计计划覆盖余量判断, materialCode: {}, machineCode: {}, isEnding: {}, surplusQty: {}, "
                        + "toleranceQty: {}, previousPlannedQty: {}, previousSurplusQty: {}, previousPlanCompleted: {}, "
                        + "skipSchedule: {}",
                sku.getMaterialCode(), sku.getContinuousMachineCode(), isEnding, surplusQty, toleranceQty,
                previousPlannedQty, SmallEndingSurplusSkipRule.resolvePreviousSurplusQty(context, sku),
                previousPlanCompleted, skip);
        return skip;
    }

    /**
     * 判断续作收尾小余量是否允许本次不排产。
     * <p>成型胎胚库存收尾优先于SKU收尾小余量规则，命中时必须继续按胎胚库存目标量排产。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param isEnding 是否SKU收尾
     * @return true-本次不排产并释放续作机台；false-继续排产
     */
    private boolean shouldSkipSmallEndingSurplusContinuousConsideringEmbryoEnding(LhScheduleContext context,
                                                                                  SkuScheduleDTO sku,
                                                                                  boolean isEnding) {
        if (getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sku)) {
            return false;
        }
        return shouldSkipSmallEndingSurplusContinuous(context, sku, isEnding);
    }

    /**
     * 获取收尾小余量允许欠产偏差值。
     *
     * @param context 排程上下文
     * @return 允许不排产的最大收尾余量
     */
    private int resolveContinuousEndingSurplusToleranceQty(LhScheduleContext context) {
        return SmallEndingSurplusSkipRule.resolveToleranceQty(context);
    }

    /**
     * 判断冻结为双模的 SKU 单控续作是否因缺少配对侧而必须跳过。
     * <p>双模 SKU 在 K1501L/R、K1502L/R 上续作时，必须左右两侧同物料同步续作；
     * 如果当前续作队列中不存在配对侧，或配对侧物料不同，继续生成单边结果会破坏整机占用规则。</p>
     *
     * @param context 排程上下文
     * @param sku 当前续作SKU
     * @param machineCode 当前续作机台
     * @return true-整机条件不满足，需要跳过
     */
    private boolean shouldSkipInvalidWholeSingleControlContinuation(LhScheduleContext context,
                                                                   SkuScheduleDTO sku,
                                                                   String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(machineCode)
                || !LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku)
                || !LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, machineCode)) {
            return false;
        }
        String pairMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(machineCode);
        if (StringUtils.isEmpty(pairMachineCode)) {
            return true;
        }
        for (SkuScheduleDTO candidate : context.getContinuousSkuList()) {
            if (Objects.isNull(candidate) || StringUtils.isEmpty(candidate.getContinuousMachineCode())) {
                continue;
            }
            if (StringUtils.equals(pairMachineCode, candidate.getContinuousMachineCode())
                    && StringUtils.equals(sku.getMaterialCode(), candidate.getMaterialCode())
                    && StringUtils.equals(StringUtils.trimToEmpty(sku.getProductStatus()),
                    StringUtils.trimToEmpty(candidate.getProductStatus()))
                    && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, candidate)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 写入双模 SKU 单控整机续作条件不满足的未排结果。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param machineCode 当前续作机台
     */
    private void appendInvalidWholeSingleControlContinuationUnscheduledResult(LhScheduleContext context,
                                                                             SkuScheduleDTO sku,
                                                                             String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (Objects.nonNull(existing)) {
            existing.setUnscheduledQty(Math.max(0, sku.getSurplusQty()));
            unscheduledResultCollector.updateReason(
                    context, sku, existing,
                    UnscheduledReasonEnum.SINGLE_CONTROL_CONTINUATION_BLOCKED,
                    WHOLE_SINGLE_CONTROL_CONTINUATION_UNSCHEDULED_REASON,
                    "machineCode=" + machineCode + ", surplusQty=" + sku.getSurplusQty());
            return;
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduled.setUnscheduledQty(Math.max(0, sku.getSurplusQty()));
        unscheduled.setUnscheduledReason(WHOLE_SINGLE_CONTROL_CONTINUATION_UNSCHEDULED_REASON);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sku, unscheduled);
        log.info("双模SKU单控整机续作未排, materialCode: {}, machineCode: {}, reason: {}",
                sku.getMaterialCode(), machineCode, WHOLE_SINGLE_CONTROL_CONTINUATION_UNSCHEDULED_REASON);
    }

    /**
     * 写入续作收尾小余量未排结果。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     */
    private void appendSmallEndingSurplusUnscheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        if (context == null || sku == null || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (existing != null) {
            existing.setUnscheduledQty(Math.max(0, sku.getSurplusQty()));
            unscheduledResultCollector.updateReason(
                    context, sku, existing,
                    UnscheduledReasonEnum.SMALL_ENDING_SURPLUS,
                    SMALL_ENDING_SURPLUS_UNSCHEDULED_REASON,
                    "surplusQty=" + sku.getSurplusQty());
            return;
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduled.setUnscheduledQty(Math.max(0, sku.getSurplusQty()));
        unscheduled.setUnscheduledReason(SMALL_ENDING_SURPLUS_UNSCHEDULED_REASON);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 输出续作收尾小余量不排产的应用日志和过程日志。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param machineCode 释放机台编码
     * @param toleranceQty 允许欠产偏差值
     */
    private void traceSmallEndingSurplusSkip(LhScheduleContext context,
                                             SkuScheduleDTO sku,
                                             String machineCode,
                                             int toleranceQty) {
        if (sku == null) {
            return;
        }
        StringBuilder detail = new StringBuilder(160);
        detail.append("续作收尾小余量且前次首班至T+1夜班累计计划已覆盖前次余量不排产, materialCode: ")
                .append(sku.getMaterialCode())
                .append(", machineCode: ")
                .append(machineCode)
                .append(", surplusQty: ")
                .append(Math.max(0, sku.getSurplusQty()))
                .append(", toleranceQty: ")
                .append(toleranceQty)
                .append(", previousPlannedQty: ")
                .append(SmallEndingSurplusSkipRule.resolvePreviousPlannedQty(context, sku))
                .append(", previousSurplusQty: ")
                .append(SmallEndingSurplusSkipRule.resolvePreviousSurplusQty(context, sku))
                .append(", unscheduledReason: ")
                .append(SMALL_ENDING_SURPLUS_UNSCHEDULED_REASON)
                .append(", flow: 释放机台优先进入换活字块，不满足后进入S4.5换模新增");
        log.info(detail.toString());
        PriorityTraceLogHelper.appendProcessLog(context, "续作收尾小余量不排产", detail.toString());
    }

    /**
     * 写入续作准入未通过的未排结果。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param reasonCode 未排原因编码
     * @param reason 未排原因
     */
    private void appendContinuousAdmissionUnscheduledResult(
            LhScheduleContext context, SkuScheduleDTO sku,
            UnscheduledReasonEnum reasonCode, String reason) {
        if (context == null || sku == null || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (existing != null) {
            unscheduledResultCollector.updateReason(
                    context, sku, existing, reasonCode, reason, reason);
            return;
        }
        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, 0, reasonCode, reason, reason);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 解析续作准入未通过的未排原因编码。
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     * @return 未排原因编码
     */
    private UnscheduledReasonEnum resolveContinuousAdmissionUnscheduledReason(
            LhScheduleContext context, SkuScheduleDTO sku,
            DailyMachineShortageQuotaPlan shortageQuotaPlan) {
        if (isZeroSurplusAndEmbryoStock(sku)) {
            return UnscheduledReasonEnum.ZERO_SURPLUS_AND_EMBRYO;
        }
        if (isFuturePlanOutsideEarlyProductionRange(context, sku, shortageQuotaPlan)) {
            return UnscheduledReasonEnum.NO_DAILY_PLAN_IN_FULL_RANGE;
        }
        return UnscheduledReasonEnum.NO_DAILY_PLAN_IN_WINDOW;
    }

    /**
     * 解析续作准入未通过时的机台释放及未排原因。
     *
     * @param reasonCode 未排原因编码
     * @return 可追溯的中文原因
     */
    private String resolveContinuousAdmissionReleaseReason(UnscheduledReasonEnum reasonCode) {
        if (UnscheduledReasonEnum.ZERO_SURPLUS_AND_EMBRYO.equals(reasonCode)) {
            return ZERO_SURPLUS_AND_EMBRYO_UNSCHEDULED_REASON;
        }
        if (UnscheduledReasonEnum.NO_DAILY_PLAN_IN_FULL_RANGE.equals(reasonCode)) {
            return WINDOW_AND_EARLY_RANGE_NO_PLAN_UNSCHEDULED_REASON;
        }
        return WINDOW_NO_PLAN_UNSCHEDULED_REASON;
    }

    /**
     * 写入续作结果无保留计划量的未排原因。
     *
     * <p>续作目标量被胎胚库存硬控为0、被精度计划强制下机等情况不会生成有效续作结果，
     * 若只 continue 会形成“有需求但静默消失”。本方法按物料+产品状态补一条未排记录，
     * 已有更具体未排原因时不覆盖。未排量按硫化余量统计。</p>
     *
     * @param context 排程上下文
     * @param sku 续作SKU
     * @param precisionRemoved true-精度计划强制下机导致无保留计划量；false-目标量被下调为0
     */
    private void appendNoRetainedPlanQtyUnscheduledResult(LhScheduleContext context,
                                                          SkuScheduleDTO sku,
                                                          boolean precisionRemoved) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (Objects.nonNull(existing)) {
            // 已有更具体原因（如收尾小余量、共用胎胚零余量），保持原原因不覆盖。
            return;
        }
        String unscheduledReason = precisionRemoved
                ? NO_RETAINED_PLAN_PRECISION_UNSCHEDULED_REASON
                : NO_RETAINED_PLAN_ZERO_TARGET_UNSCHEDULED_REASON;
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduled.setUnscheduledQty(Math.max(0, sku.getSurplusQty()));
        unscheduled.setUnscheduledReason(unscheduledReason);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 解析续作阶段结果所属的业务分组键。
     * <p>续作共享账本分组必须依赖来源SKU映射，缺失时直接报错，避免静默按物料编码串组。</p>
     *
     * @param context 排程上下文
     * @param result 续作阶段结果
     * @return 业务分组键
     */
    private String resolveContinuationGroupKey(LhScheduleContext context, LhScheduleResult result) {
        if (result == null) {
            return "";
        }
        return buildContinuationGroupKey(requireContinuousPhaseSourceSku(context, result));
    }

    /**
     * 拼接续作结果机台编码。
     *
     * @param results 续作结果
     * @return 机台编码列表
     */
    private String joinMachineCodes(List<LhScheduleResult> results) {
        if (CollectionUtils.isEmpty(results)) {
            return "";
        }
        StringBuilder builder = new StringBuilder(results.size() * 8);
        for (LhScheduleResult result : results) {
            if (Objects.isNull(result)) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(",");
            }
            builder.append(result.getLhMachineCode());
        }
        return builder.toString();
    }

    /**
     * 格式化续作多机台明细，便于定位保留/下机原因。
     *
     * @param context 排程上下文
     * @param results 续作结果
     * @param capacityMap 机台日产能
     * @return 机台明细字符串
     */
    private String formatContinuationMachineDetails(LhScheduleContext context,
                                                    List<LhScheduleResult> results,
                                                    Map<LhScheduleResult, Integer> capacityMap) {
        return formatContinuationMachineDetails(context, null, results, capacityMap);
    }

    /**
     * 格式化续作降模机台排序明细。
     * <p>传入来源 SKU 时追加有效清洗计划标识；未传入时保持既有日志格式，供非降模后处理沿用。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU；为空时不追加清洗计划标识
     * @param results 续作结果
     * @param capacityMap 机台日产能
     * @return 机台排序明细字符串
     */
    private String formatContinuationMachineDetails(LhScheduleContext context,
                                                    SkuScheduleDTO sourceSku,
                                                    List<LhScheduleResult> results,
                                                    Map<LhScheduleResult, Integer> capacityMap) {
        if (CollectionUtils.isEmpty(results)) {
            return "";
        }
        Map<String, Integer> mouldSharedSkuCountMap = Objects.nonNull(sourceSku)
                ? buildFuturePlanMouldSharedSkuCountMap(context, sourceSku)
                : LhMouldCodeUtil.buildMouldSharedSkuCountMap(context);
        StringBuilder builder = new StringBuilder(results.size() * 64);
        for (LhScheduleResult result : results) {
            if (Objects.isNull(result)) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(";");
            }
            String machineCode = StringUtils.defaultString(result.getLhMachineCode());
            builder.append(machineCode)
                    .append("(在机模具=")
                    .append(StringUtils.defaultString(
                            LhMouldCodeUtil.resolveInMachineMouldCode(context, machineCode)));
            if (Objects.nonNull(sourceSku)) {
                builder.append(",优先续作前缀=")
                        .append(isPriorityContinuationMachine(context, result));
            }
            builder.append(",模具共用性=")
                    .append(resolveMachineMouldSharedSkuCount(context, result, mouldSharedSkuCountMap));
            if (Objects.nonNull(sourceSku)) {
                builder.append(",机台尺寸=")
                        .append(this.resolveMachineDimensionSize(context, result))
                        .append(",有效清洗计划=")
                        .append(hasValidCleaningPlanForMachine(context, result));
            }
            builder.append(",胶囊最大使用次数=")
                    .append(resolveCapsuleUsageCount(context, result))
                    .append(",日产能=")
                    .append(Math.max(0, capacityMap.getOrDefault(result, 0)))
                    .append(")");
        }
        return builder.toString();
    }

    /**
     * 按业务日聚合排程窗口班次。
     *
     * @param shifts 全窗口班次
     * @return 业务日到班次的映射
     */
    private Map<LocalDate, List<LhShiftConfigVO>> groupShiftsByWorkDate(List<LhShiftConfigVO> shifts) {
        return resultSupport.groupShiftsByWorkDate(shifts);
    }

    /**
     * 解析续作多机台指定业务日的原始 dayN 计划量。
     *
     * @param sourceSku 来源SKU
     * @param productionDate 业务日
     * @return dayN计划量
     */
    private int resolveContinuationDayPlanQtyByDate(SkuScheduleDTO sourceSku, LocalDate productionDate) {
        if (sourceSku == null || productionDate == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return 0;
        }
        SkuDailyPlanQuotaDTO quota = sourceSku.getDailyPlanQuotaMap().get(productionDate);
        if (quota == null) {
            return 0;
        }
        int dayPlanQty = Math.max(0, quota.getDayPlanQty());
        log.debug("续作多机台dayN计划量解析, materialCode: {}, 日期: {}, dayN: {}, 剩余额度: {}",
                sourceSku.getMaterialCode(), productionDate, dayPlanQty, quota.getRemainingQty());
        return dayPlanQty;
    }

    /**
     * 解析续作降模保护使用的原始 dayN 计划量。
     * <p>优先使用月计划原始日计划量，运行态 dayN 账本只作为缺省回退，避免首日完成量或已排扣减
     * 把 dayN 最小机台数下限压低。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param productionDate 业务日
     * @return 原始dayN计划量
     */
    private int resolveContinuationDayPlanQtyByDate(LhScheduleContext context,
                                                    SkuScheduleDTO sourceSku,
                                                    LocalDate productionDate) {
        int originalDayPlanQty = resolveOriginalMonthPlanDayQty(context, sourceSku, productionDate);
        if (originalDayPlanQty > 0) {
            return originalDayPlanQty;
        }
        return resolveContinuationDayPlanQtyByDate(sourceSku, productionDate);
    }

    /**
     * 解析续作多机台指定业务日的实际剩余需求。
     *
     * @param sourceSku 来源SKU
     * @param productionDate 业务日
     * @return dayN剩余额度
     */
    private int resolveContinuationDayDemandQtyByDate(SkuScheduleDTO sourceSku, LocalDate productionDate) {
        if (sourceSku == null || productionDate == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return 0;
        }
        SkuDailyPlanQuotaDTO quota = sourceSku.getDailyPlanQuotaMap().get(productionDate);
        if (quota == null) {
            return 0;
        }
        return Math.max(0, quota.getRemainingQty());
    }

    /**
     * 判断当前业务日前后是否存在正日计划下降。
     * <p>降模只服务于计划下降后的减机台；窗口尾部无计划的0量日期不作为降模触发依据。</p>
     *
     * @param sourceSku 来源SKU
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @return true-存在正计划下降
     */
    private boolean hasPositiveDayPlanDropAroundDate(SkuScheduleDTO sourceSku,
                                                     Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                     LocalDate productionDate) {
        if (sourceSku == null || CollectionUtils.isEmpty(shiftMapByDate) || productionDate == null) {
            return false;
        }
        int currentDayPlanQty = resolveContinuationDayPlanQtyByDate(sourceSku, productionDate);
        if (currentDayPlanQty <= 0) {
            return false;
        }
        int previousPositiveDayPlanQty = 0;
        for (LocalDate date : shiftMapByDate.keySet()) {
            if (date.isBefore(productionDate)) {
                int dayPlanQty = resolveContinuationDayPlanQtyByDate(sourceSku, date);
                if (dayPlanQty > 0) {
                    previousPositiveDayPlanQty = dayPlanQty;
                }
                continue;
            }
            if (date.equals(productionDate) && previousPositiveDayPlanQty > currentDayPlanQty) {
                return true;
            }
            if (!date.isAfter(productionDate)) {
                continue;
            }
            int futureDayPlanQty = resolveContinuationDayPlanQtyByDate(sourceSku, date);
            if (futureDayPlanQty > 0 && futureDayPlanQty < currentDayPlanQty) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析续作降模欠产追补观察天数。
     *
     * @param context 排程上下文
     * @return 欠产追补观察天数
     */
    private int resolveContinuationShortageLookAheadDays(LhScheduleContext context) {
        if (context == null || context.getScheduleConfig() == null) {
            return LhScheduleConstant.CONTINUOUS_SHORTAGE_LOOK_AHEAD_DAYS;
        }
        return context.getScheduleConfig().getContinuousShortageLookAheadDays();
    }

    /**
     * 解析续作降模首日初始欠产。
     * <p>日计划滚动账本会把历史允许追补量并入首日 remainingQty，这里只取 remaining-dayN 的差额，避免重复计入。</p>
     *
     * @param sourceSku 来源SKU
     * @param shiftMapByDate 窗口业务日班次
     * @return 初始欠产量
     */
    private int resolveContinuationInitialCarryShortage(SkuScheduleDTO sourceSku,
                                                        Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate) {
        if (sourceSku == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())
                || CollectionUtils.isEmpty(shiftMapByDate)) {
            return 0;
        }
        LocalDate firstDate = shiftMapByDate.keySet().iterator().next();
        SkuDailyPlanQuotaDTO quota = sourceSku.getDailyPlanQuotaMap().get(firstDate);
        if (quota == null) {
            return 0;
        }
        int carryShortage = Math.max(0, quota.getRemainingQty() - quota.getDayPlanQty());
        if (carryShortage > 0) {
            log.info("续作多机台历史允许追补欠产进入首日carryShortage, materialCode: {}, 日期: {}, dayN: {}, 剩余额度: {}, carryShortage: {}",
                    sourceSku.getMaterialCode(), firstDate, quota.getDayPlanQty(), quota.getRemainingQty(), carryShortage);
        }
        return carryShortage;
    }

    /**
     * 判断续作多机台降模是否应以业务目标量而非dayN日计划量作为收口依据。
     * <p>月计划日计划量只决定当前窗口是否允许排产和是否需要增机台，不限制已有续作清尾量。</p>
     *
     * @param sourceSku 来源SKU
     * @return true-按目标量收口，false-沿用日计划降模
     */
    private boolean shouldUseTargetQtyForContinuationReduction(SkuScheduleDTO sourceSku) {
        if (sourceSku == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return false;
        }
        int targetQty = Math.max(0, sourceSku.resolveTargetScheduleQty());
        if (targetQty <= 0) {
            return false;
        }
        return targetQty > sumDailyPlanQty(sourceSku.getDailyPlanQuotaMap());
    }

    /**
     * 收尾续作多机台降模时，判断是否只需保留一台机台。
     * <p>月计划日计划量只参与是否需要保留额外机台的判断：若胶囊使用次数最高的机台完整窗口产能已覆盖
     * 窗口计划量，且硫化余量足够这台机排满，则按降模规则释放其他机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     * @param shifts 班次列表
     * @return true-已按单机降模处理；false-继续原降模链路
     */
    private boolean reduceEndingContinuationToSingleMachineWhenCovered(LhScheduleContext context,
                                                                       SkuScheduleDTO sourceSku,
                                                                       List<LhScheduleResult> skuResults,
                                                                       List<LhShiftConfigVO> shifts) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(skuResults)
                || CollectionUtils.isEmpty(shifts) || skuResults.size() <= 1) {
            return false;
        }
        if (CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return false;
        }
        // 双模SKU单控整机降模必须L/R同步，不进入只保留一侧的单机降模链路。
        if (!resolveWholeSingleControlMachineCodes(context, skuResults).isEmpty()) {
            log.info("双模SKU单控整机跳过单机降模, materialCode: {}, 机台: {}, 原因: L/R必须同步保留或释放",
                    sourceSku.getMaterialCode(), joinMachineCodes(skuResults));
            return false;
        }
        if (!this.isSingleMachineReductionEndingCandidate(sourceSku, skuResults)) {
            return false;
        }
        int historyShortageQty = Math.max(0, sourceSku.getMonthlyHistoryShortageQty());
        int threshold = Math.max(0, DailyMachineExpansionPlanner.resolveShortageAddMachineThreshold(context));
        if (historyShortageQty > threshold) {
            return false;
        }
        int firstDayPlanQty = resolveFirstScheduleDayPlanQty(context, sourceSku, shifts);
        if (firstDayPlanQty <= 0) {
            return false;
        }
        LocalDate firstProductionDate = resolveFirstProductionDate(skuResults, shifts);
        // 与逐日降模共用实际收尾数量策略和持平保留规则，不能只按Map目标提前释放MES在机。
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, this.hasEndingResult(skuResults));
        int firstDayProductionMachineCount = this.resolveContinuousProductionMachineCount(
                context, sourceSku, skuResults, firstProductionDate,
                Math.max(0, sourceSku.resolveTargetScheduleQty()), policy.isStrictUpperLimit());
        if (firstDayProductionMachineCount > 1) {
            log.info("续作收尾单机降模跳过, materialCode: {}, historyShortageQty: {}, threshold: {}, "
                            + "firstDayPlanQty: {}, SKU日标准产量: {}, 首日生产保留机台数: {}, 原始机台: {}, "
                            + "原因: 首日有效生产机台数需要保留多台续作机台",
                    sourceSku.getMaterialCode(), historyShortageQty, threshold, firstDayPlanQty,
                    resolveContinuationDailyStandardQty(context, sourceSku), firstDayProductionMachineCount,
                    joinMachineCodes(skuResults));
            return false;
        }
        ReductionResult reduction = this.selectContinuationReduction(context, sourceSku, skuResults, 1);
        List<LhScheduleResult> selectedResults = this.resolveProductionResultsAfterReduction(
                context, sourceSku, skuResults, reduction);
        // 短期下降恢复必须先走停产保机及胎胚时长判断，不能由单机快捷分支提前清零、释放。
        List<LhScheduleResult> stopHoldCandidates = this.selectContinuousStopHoldCandidates(
                context, sourceSku, skuResults, selectedResults, firstProductionDate, reduction.getResults());
        if (!CollectionUtils.isEmpty(stopHoldCandidates)) {
            log.info("续作收尾单机降模转逐日判断, factoryCode: {}, batchNo: {}, materialCode: {}, "
                            + "productStatus: {}, 日期: {}, 停产保机候选: {}, 原因: 统一执行停产保机及胎胚时长豁免",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                    sourceSku.getProductStatus(), firstProductionDate, this.joinMachineCodes(stopHoldCandidates));
            return false;
        }
        LhScheduleResult keptResult = selectedResults.get(0);
        int keptMachineCapacity = calculateMachineWindowCapacity(context, keptResult, shifts);
        int materialAvailableQty = Math.max(0, resolveEndingDemandQty(context, keptResult));
        if (keptMachineCapacity <= 0 || keptMachineCapacity < firstDayPlanQty
                || materialAvailableQty < keptMachineCapacity) {
            log.info("续作收尾单机降模跳过, materialCode: {}, 首选机台: {}, historyShortageQty: {}, "
                            + "threshold: {}, firstDayPlanQty: {}, keptMachineCapacity: {}, materialAvailableQty: {}, "
                            + "原因: 单机窗口产能不足以满足T日计划量或物理余量不足",
                    sourceSku.getMaterialCode(), keptResult.getLhMachineCode(), historyShortageQty, threshold,
                    firstDayPlanQty, keptMachineCapacity, materialAvailableQty);
            return false;
        }

        redistributeShiftQty(context, keptResult, shifts, keptMachineCapacity);
        List<LhScheduleResult> keptResults = Collections.singletonList(keptResult);
        List<LhScheduleResult> removedResults = reduction.getResults();
        this.logContinuationReduction(context, sourceSku, firstProductionDate, reduction);
        int remainingTargetQtyAfterSingleMachine = Math.max(0,
                sourceSku.resolveTargetScheduleQty() - skuResults.stream()
                        .filter(Objects::nonNull)
                        .mapToInt(ShiftFieldUtil::resolveScheduledQty)
                        .sum());
        // 收尾单机降模不进入普通逐日分配入口，需要在此单独落库同一标题的Map释放决策。
        this.appendContinuationReduceMapDecisionProcessLog(
                context, sourceSku, firstProductionDate, skuResults, keptResults,
                Collections.emptyList(), Collections.emptyList(), removedResults,
                remainingTargetQtyAfterSingleMachine, policy.isStrictUpperLimit());
        // 清零前冻结真实产能，时间决策统一延后到独立服务；不改变已选下机集合。
        this.prepareTimedMachineOffRequests(context, sourceSku, skuResults, removedResults, shifts,
                this.resolveShiftWorkDate(shifts.get(0)));
        // 登记真实续作降模机台及前物料 SKU，供 S4.6 使用最终运行态余量判断是否按时间下机。
        registerReducedContinuationMachineBeforeSku(context, sourceSku, removedResults);
        for (LhScheduleResult result : removedResults) {
            int firstPositiveShiftIndex = resolveFirstPlannedShiftIndex(result);
            int lastPositiveShiftIndex = resolveLastPlannedShiftIndex(result);
            redistributeShiftQty(context, result, shifts, 0);
            /*
             * 收尾单机降模已经明确由保留机台承载SKU余量，当前全零机台先按续作原规则登记释放。
             * 结构是否需要重新保留，将在全部续作和换活字块结果稳定后由阶段级服务统一判断。
             */
            completeContinuousMachineOfflineDecision(context, sourceSku, result,
                    firstPositiveShiftIndex, lastPositiveShiftIndex, "续作收尾单机降模");
        }
        context.getSingleMachineReducedContinuationGroupKeySet().add(
                buildSingleMachineReducedContinuationKey(sourceSku));
        log.info("续作收尾单机降模完成, materialCode: {}, 保留机台: {}, 下机机台: {}, historyShortageQty: {}, "
                        + "threshold: {}, firstDayPlanQty: {}, keptMachineCapacity: {}, materialAvailableQty: {}, "
                        + "保留规则: 优先续作机台前缀优先，再按模具共用性、未来5天无计划时机台尺寸、"
                        + "清洗计划、胶囊最大使用次数和机台编码排序",
                sourceSku.getMaterialCode(), keptResult.getLhMachineCode(), joinMachineCodes(removedResults),
                historyShortageQty, threshold, firstDayPlanQty, keptMachineCapacity, materialAvailableQty);
        return true;
    }

    /**
     * 判断是否为单机降模场景下的收尾候选。
     * <p>与逐日降模共用实际结果及数量策略。初始化预计收尾标签不作为本分支的实际收尾依据，
     * 避免实际非收尾续作被提前释放；新增欠产专用目标仍不进入该快捷分支。</p>
     *
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     * @return true-单机降模收尾候选
     */
    private boolean isSingleMachineReductionEndingCandidate(SkuScheduleDTO sourceSku,
                                                            List<LhScheduleResult> skuResults) {
        boolean ending = this.hasEndingResult(skuResults);
        if (!ending && (Objects.isNull(sourceSku) || sourceSku.isStrictNewSpecShortageOnly())) {
            return false;
        }
        // 复用正式降模的实际数量策略，不读取预计收尾标签或遗留的严格目标标记。
        return ProductionQuantityPolicy.from(sourceSku, ending).isStrictUpperLimit();
    }

    /**
     * 判断续作分组是否已按降模规则只保留单台机台。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return true-已单机降模
     */
    private boolean isSingleMachineReducedContinuationGroup(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        return context != null
                && sourceSku != null
                && context.getSingleMachineReducedContinuationGroupKeySet()
                .contains(buildSingleMachineReducedContinuationKey(sourceSku));
    }

    /**
     * 判断续作分组是否已经发生降模释放。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return true-已降模释放
     */
    private boolean isReducedContinuationGroup(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        return context != null
                && sourceSku != null
                && context.getReducedContinuationGroupKeySet().contains(buildReducedContinuationKey(sourceSku));
    }

    /**
     * 构建续作降模释放运行态标记。
     * <p>补偿新增与降模释放均按物料与产品状态隔离，
     * 避免一个状态的降模标记阻断另一状态的合法补偿。</p>
     *
     * @param sourceSku 来源SKU
     * @return 降模释放标记
     */
    private String buildReducedContinuationKey(SkuScheduleDTO sourceSku) {
        if (sourceSku == null || StringUtils.isEmpty(sourceSku.getMaterialCode())) {
            return "";
        }
        return MonthPlanDateResolver.buildMaterialStatusKey(
                sourceSku.getMaterialCode(), sourceSku.getProductStatus());
    }

    /**
     * 构建单机降模运行态标记。
     * <p>同物料同状态多台续作可能拆成多个运行态副本，
     * 单机降模必须按物料与产品状态阻断后置补偿。</p>
     *
     * @param sourceSku 来源SKU
     * @return 单机降模标记
     */
    private String buildSingleMachineReducedContinuationKey(SkuScheduleDTO sourceSku) {
        if (sourceSku == null || StringUtils.isEmpty(sourceSku.getMaterialCode())) {
            return "";
        }
        return MonthPlanDateResolver.buildMaterialStatusKey(
                sourceSku.getMaterialCode(), sourceSku.getProductStatus())
                + SINGLE_MACHINE_REDUCED_CONTINUATION_KEY_SUFFIX;
    }

    /**
     * 解析续作降模判断使用的T日计划量。
     *
     * @param sourceSku 来源SKU
     * @param shifts 排程窗口班次
     * @return T日计划量
     */
    private int resolveFirstScheduleDayPlanQty(LhScheduleContext context,
                                               SkuScheduleDTO sourceSku,
                                               List<LhShiftConfigVO> shifts) {
        Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate = groupShiftsByWorkDate(shifts);
        if (CollectionUtils.isEmpty(shiftMapByDate)) {
            return 0;
        }
        LocalDate firstProductionDate = shiftMapByDate.keySet().iterator().next();
        int originalMonthPlanQty = resolveOriginalMonthPlanDayQty(context, sourceSku, firstProductionDate);
        if (originalMonthPlanQty > 0) {
            return originalMonthPlanQty;
        }
        return resolveContinuationDayPlanQtyByDate(sourceSku, firstProductionDate);
    }

    /**
     * 解析月计划原始T日计划量。
     * <p>续作降模判断只用原始月计划判断是否需要保留额外机台，不能使用已合入欠产追补的运行态账本。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param productionDate 生产日期
     * @return 月计划原始日计划量
     */
    private int resolveOriginalMonthPlanDayQty(LhScheduleContext context,
                                               SkuScheduleDTO sourceSku,
                                               LocalDate productionDate) {
        if (context == null || sourceSku == null || productionDate == null
                || StringUtils.isEmpty(sourceSku.getMaterialCode())) {
            return 0;
        }
        int dayPlanQty = MonthPlanDateResolver.resolveDayQty(
                context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate);
        log.debug("续作单机降模月计划T日量解析, materialCode: {}, productStatus: {}, 日期: {}, monthPlanDayQty: {}",
                sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate, dayPlanQty);
        return dayPlanQty;
    }

    /**
     * 计算单台续作机台在当前排程窗口内的完整可用产能。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shifts 班次列表
     * @return 窗口可用产能
     */
    private int calculateMachineWindowCapacity(LhScheduleContext context,
                                               LhScheduleResult result,
                                               List<LhShiftConfigVO> shifts) {
        if (context == null || result == null || CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        Date firstPlannedStartTime = resolveRedistributeStartTime(result, shifts);
        int totalCapacity = 0;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            if (firstPlannedStartTime != null && !shift.getShiftEndDateTime().after(firstPlannedStartTime)) {
                continue;
            }
            totalCapacity += calculateResultShiftCapacity(context, result, shift);
        }
        return totalCapacity;
    }

    /**
     * 判断续作结果组是否存在收尾结果。
     *
     * @param skuResults 同SKU续作结果
     * @return true-存在收尾结果
     */
    private boolean hasEndingResult(List<LhScheduleResult> skuResults) {
        if (CollectionUtils.isEmpty(skuResults)) {
            return false;
        }
        for (LhScheduleResult result : skuResults) {
            if (result != null && "1".equals(result.getIsEnd())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析续作结果组的首个生产日期。
     *
     * @param skuResults 同SKU续作结果
     * @param shifts 班次列表
     * @return 首个生产日期
     */
    private LocalDate resolveFirstProductionDate(List<LhScheduleResult> skuResults, List<LhShiftConfigVO> shifts) {
        if (CollectionUtils.isEmpty(skuResults) || CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        Date firstStartTime = null;
        LhShiftConfigVO firstShift = null;
        for (LhScheduleResult result : skuResults) {
            for (LhShiftConfigVO shift : shifts) {
                Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
                if (planQty == null || planQty <= 0 || shiftStartTime == null || shift.getWorkDate() == null) {
                    continue;
                }
                if (firstStartTime == null || shiftStartTime.before(firstStartTime)) {
                    firstStartTime = shiftStartTime;
                    firstShift = shift;
                }
            }
        }
        if (firstShift == null || firstShift.getWorkDate() == null) {
            firstShift = shifts.get(0);
        }
        return firstShift.getWorkDate() == null ? null
                : firstShift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 计算续作多机台组内每台机当天可用产能。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作 SKU，用于记录本次降模实际采用的未来计划模具共用性
     * @param skuResults 同SKU续作结果
     * @param shifts 班次列表
     * @return 结果到日产能的映射
     */
    private Map<LhScheduleResult, Integer> calculateMachineDailyCapacityMap(LhScheduleContext context,
                                                                            SkuScheduleDTO sourceSku,
                                                                            List<LhScheduleResult> skuResults,
                                                                            List<LhShiftConfigVO> shifts) {
        Map<LhScheduleResult, Integer> capacityMap = new IdentityHashMap<LhScheduleResult, Integer>(16);
        Map<String, Integer> mouldSharedSkuCountMap = buildFuturePlanMouldSharedSkuCountMap(context, sourceSku);
        for (LhScheduleResult result : skuResults) {
            int capacity = calculateMachineDailyCapacity(context, result, shifts);
            capacityMap.put(result, capacity);
            log.info("续作多机台机台产能排序基础, machineCode: {}, futurePlanMouldSharedSkuCount: {}, "
                            + "capsuleMaxUsedCount: {}, dailyCapacity: {}",
                    result.getLhMachineCode(),
                    resolveMachineMouldSharedSkuCount(context, result, mouldSharedSkuCountMap),
                    resolveCapsuleUsageCount(context, result), capacity);
        }
        return capacityMap;
    }

    /**
     * 计算续作多机台组在指定业务日内每台机台的可用产能。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作 SKU，用于记录本次降模实际采用的未来计划模具共用性
     * @param skuResults 同SKU续作结果
     * @param dayShifts 当日班次
     * @return 结果到日产能的映射
     */
    private Map<LhScheduleResult, Integer> calculateMachineDailyCapacityMapByDate(LhScheduleContext context,
                                                                                  SkuScheduleDTO sourceSku,
                                                                                  List<LhScheduleResult> skuResults,
                                                                                  List<LhShiftConfigVO> dayShifts) {
        Map<LhScheduleResult, Integer> capacityMap = new IdentityHashMap<LhScheduleResult, Integer>(16);
        Map<String, Integer> mouldSharedSkuCountMap = buildFuturePlanMouldSharedSkuCountMap(context, sourceSku);
        for (LhScheduleResult result : skuResults) {
            int capacity = calculateMachineDailyCapacityByDate(context, result, dayShifts);
            capacityMap.put(result, capacity);
            log.info("续作多机台机台产能排序基础, machineCode: {}, futurePlanMouldSharedSkuCount: {}, "
                            + "capsuleMaxUsedCount: {}, dailyCapacity: {}",
                    result.getLhMachineCode(),
                    resolveMachineMouldSharedSkuCount(context, result, mouldSharedSkuCountMap),
                    resolveCapsuleUsageCount(context, result), capacity);
        }
        return capacityMap;
    }

    /**
     * 计算单台续作机台当天可用产能。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shifts 班次列表
     * @return 当天可用产能
     */
    private int calculateMachineDailyCapacity(LhScheduleContext context,
                                              LhScheduleResult result,
                                              List<LhShiftConfigVO> shifts) {
        if (result == null || CollectionUtils.isEmpty(shifts)) {
            return result != null ? ShiftFieldUtil.resolveScheduledQty(result) : 0;
        }
        Date firstPlannedStartTime = resolveFirstPlannedShiftStartTime(result);
        if (firstPlannedStartTime == null) {
            return ShiftFieldUtil.resolveScheduledQty(result);
        }
        LocalDate productionDate = firstPlannedStartTime.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        int totalCapacity = 0;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftStartDateTime() == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            LocalDate shiftStartDate = shift.getShiftStartDateTime().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            if (!productionDate.equals(shiftStartDate) || !shift.getShiftEndDateTime().after(firstPlannedStartTime)) {
                continue;
            }
            totalCapacity += calculateResultShiftCapacity(context, result, shift);
        }
        return totalCapacity > 0 ? totalCapacity : ShiftFieldUtil.resolveScheduledQty(result);
    }

    /**
     * 计算单台续作机台在指定业务日的可用产能。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param dayShifts 当日班次
     * @return 当日可用产能
     */
    private int calculateMachineDailyCapacityByDate(LhScheduleContext context,
                                                    LhScheduleResult result,
                                                    List<LhShiftConfigVO> dayShifts) {
        if (result == null || CollectionUtils.isEmpty(dayShifts)) {
            return result != null ? ShiftFieldUtil.resolveScheduledQty(result) : 0;
        }
        Date firstPlannedStartTime = resolveRedistributeStartTime(result, dayShifts);
        if (firstPlannedStartTime == null) {
            firstPlannedStartTime = dayShifts.get(0).getShiftStartDateTime();
        }
        int totalCapacity = 0;
        for (LhShiftConfigVO shift : dayShifts) {
            if (shift == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            if (!shift.getShiftEndDateTime().after(firstPlannedStartTime)) {
                continue;
            }
            totalCapacity += calculateResultShiftCapacity(context, result, shift);
        }
        return totalCapacity > 0 ? totalCapacity : sumScheduledQtyByShifts(Collections.singletonList(result), dayShifts);
    }

    /**
     * 计算结果在指定班次的可排产能。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shift 班次
     * @return 班次可排产能
     */
    private int calculateResultShiftCapacity(LhScheduleContext context,
                                             LhScheduleResult result,
                                             LhShiftConfigVO shift) {
        if (context == null || result == null || shift == null
                || result.getLhTime() == null || result.getLhTime() <= 0) {
            return 0;
        }
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                result.getMouldQty() != null ? result.getMouldQty() : 0);
        int shiftCapacity = result.getSingleMouldShiftQty() != null ? result.getSingleMouldShiftQty() : 0;
        if (mouldQty <= 0 || shiftCapacity <= 0) {
            return 0;
        }
        ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(
                context, shift, shift.getShiftStartDateTime());
        if (control == null || !control.isCanSchedule()) {
            return 0;
        }
        List<MachineCleaningWindowDTO> cleaningWindowList = resolveEffectiveCleaningWindowList(
                context, result, resolveFirstPlannedShiftStartTime(result));
        List<MachineMaintenanceWindowDTO> maintenanceWindowList = resolveMachineMaintenanceWindowList(
                context, result.getLhMachineCode());
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        int actualShiftPlanQty = ShiftCapacityResolverUtil.resolveActualShiftPlanQty(
                shiftCapacity, shift, configPlusShiftType, ScheduleTypeEnum.CONTINUOUS.getCode());
        boolean oddShiftAdjustEnabled = ShiftCapacityResolverUtil.isOddShiftCapacityAdjustEnabled(
                shiftCapacity, shift, configPlusShiftType, ScheduleTypeEnum.CONTINUOUS.getCode());
        log.debug("奇数班产修正检查, 当前流程: 续作排产, materialCode: {}, machineCode: {}, 参数是否配置: {}, "
                        + "参数值: {}, 配置值是否合法: {}, 是否启用: {}, 未启用原因: {}, 原始班产: {}, "
                        + "班次序号: {}, 当前班别: {}, 当前班次修正后的计划量: {}, 班产落库字段值: {}",
                result.getMaterialCode(), result.getLhMachineCode(), StringUtils.isNotEmpty(configPlusShiftType),
                configPlusShiftType,
                ShiftCapacityResolverUtil.isOddShiftCapacityPlusShiftTypeValid(configPlusShiftType),
                oddShiftAdjustEnabled,
                ShiftCapacityResolverUtil.resolveOddShiftCapacityDisabledReason(
                        shiftCapacity, shift, configPlusShiftType, ScheduleTypeEnum.CONTINUOUS.getCode()),
                shiftCapacity, shift.getShiftIndex(), shift.resolveShiftTypeEnum(), actualShiftPlanQty,
                shiftCapacity);
        int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                context.getDevicePlanShutList(),
                cleaningWindowList,
                maintenanceWindowList,
                result.getLhMachineCode(),
                control.getEffectiveStartTime(),
                control.getEffectiveEndTime(),
                shiftCapacity,
                result.getLhTime(),
                mouldQty,
                ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                dryIceLossQty,
                dryIceDurationHours,
                shift,
                configPlusShiftType,
                result.getScheduleType(),
                plannedRepairFixedQty);
        if (oddShiftAdjustEnabled) {
            log.info("奇数班产修正命中, 当前流程: 续作排产, materialCode: {}, machineCode: {}, 参数值: {}, "
                            + "原始班产: {}, 班次序号: {}, 当前班别: {}, 修正后班次计划量: {}, 班产落库字段值: {}",
                    result.getMaterialCode(), result.getLhMachineCode(), configPlusShiftType, shiftCapacity,
                    shift.getShiftIndex(), shift.resolveShiftTypeEnum(), actualShiftPlanQty, shiftCapacity);
        }
        return ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
    }

    /**
     * 选择续作降模后需要保留的机台。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU，用于排除当前 SKU 并过滤未来有计划的其他关联 SKU
     * @param skuResults 同SKU续作结果
     * @param capacityMap 机台日产能
     * @param demandQty 当日需保障量
     * @return 保留结果列表
     */
    private List<LhScheduleResult> selectMachinesToKeepForContinuation(LhScheduleContext context,
                                                                       SkuScheduleDTO sourceSku,
                                                                       List<LhScheduleResult> skuResults,
                                                                       Map<LhScheduleResult, Integer> capacityMap,
                                                                       int demandQty) {
        List<LhScheduleResult> sortedResults = new ArrayList<LhScheduleResult>(skuResults);
        sortedResults.sort(buildContinuationReduceKeepComparator(context, sourceSku));
        // 冻结为双模的SKU在降模时必须同步保留L/R，先识别物理机台并构建机台到结果的索引
        Set<String> wholeSingleControlMachineCodes = resolveWholeSingleControlMachineCodes(context, sortedResults);
        Map<String, LhScheduleResult> machineCodeResultMap = buildMachineCodeResultMap(sortedResults);
        List<LhScheduleResult> keptResults = new ArrayList<LhScheduleResult>(sortedResults.size());
        int accumulatedCapacity = 0;
        for (LhScheduleResult result : sortedResults) {
            if (accumulatedCapacity >= demandQty) {
                break;
            }
            if (keptResults.contains(result)) {
                continue;
            }
            keptResults.add(result);
            accumulatedCapacity += Math.max(0, capacityMap.getOrDefault(result, 0));
            // 双模降模必须把配对侧作为同一组保留，避免只保留L或R单边
            LhScheduleResult pairResult = resolvePairSingleControlResultInList(
                    result, wholeSingleControlMachineCodes, machineCodeResultMap);
            if (pairResult != null && !keptResults.contains(pairResult)) {
                keptResults.add(pairResult);
                accumulatedCapacity += Math.max(0, capacityMap.getOrDefault(pairResult, 0));
            }
        }
        List<LhScheduleResult> removedResults = selectMachinesToRemoveForContinuation(
                context, sourceSku, skuResults, keptResults);
        log.info("续作多机台降模排序, 保留排序: {}, 下机排序: {}, 保留排序明细: {}, 下机排序明细: {}",
                joinMachineCodes(sortedResults), joinMachineCodes(removedResults),
                formatContinuationMachineDetails(context, sourceSku, sortedResults, capacityMap),
                formatContinuationMachineDetails(context, sourceSku, removedResults, capacityMap));
        return keptResults;
    }

    /**
     * 数量决策已完成后调用独立选机服务；不修改统一Map、数量或资源状态。
     * @param context 排程上下文
     * @param sourceSku 当前SKU
     * @param candidates 当前可选择的续作结果
     * @param requiredMachineCount 原规则确定的保留台数
     * @return 本轮下机选择结果
     */
    private ReductionResult selectContinuationReduction(LhScheduleContext context, SkuScheduleDTO sourceSku,
                                                         List<LhScheduleResult> candidates, int requiredMachineCount) {
        int reduceCount = Math.max(0, this.countDistinctPhysicalMachineCount(candidates) - Math.max(0, requiredMachineCount));
        return this.continuationMachineReducer.select(context, sourceSku, candidates, reduceCount, Collections.emptySet());
    }

    /**
     * 从固定选择结果反推生产保留集合；只按正常顺序安排保留结果，不再更换成员。
     * @param context 排程上下文
     * @param sourceSku 当前SKU
     * @param candidates 当前候选结果
     * @param reduction 本轮选择结果
     * @return 生产保留结果
     */
    private List<LhScheduleResult> resolveProductionResultsAfterReduction(LhScheduleContext context,
            SkuScheduleDTO sourceSku, List<LhScheduleResult> candidates, ReductionResult reduction) {
        if (CollectionUtils.isEmpty(candidates)) {
            return new ArrayList<LhScheduleResult>(0);
        }
        Set<String> removedCodes = reduction.getMachineCodes();
        return candidates.stream().filter(Objects::nonNull)
                .filter(result -> !removedCodes.contains(LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))
                .sorted(this.buildContinuationReduceKeepComparator(context, sourceSku)).collect(Collectors.toList());
    }

    /**
     * 在真实决策入口记录只读选择结果，模拟选机不落日志、不占用资源。
     * @param context 排程上下文
     * @param sourceSku 当前SKU
     * @param productionDate 决策业务日
     * @param reduction 本轮选择结果
     */
    private void logContinuationReduction(LhScheduleContext context, SkuScheduleDTO sourceSku,
                                           LocalDate productionDate, ReductionResult reduction) {
        for (MachineReductionDecision decision : reduction.getMachines()) {
            String detail = String.format("factoryCode=%s, batchNo=%s, 日期=%s, materialCode=%s, productStatus=%s, "
                            + "machineCode=%s, priority=%s, reason=%s, reasonDetail=%s",
                    context.getFactoryCode(), context.getBatchNo(), productionDate, sourceSku.getMaterialCode(),
                    sourceSku.getProductStatus(), decision.getMachineCode(), decision.getPriority(),
                    decision.getReason(), decision.getReasonDetail());
            log.info("续作降模选机决策, {}", detail);
            PriorityTraceLogHelper.appendProcessLog(context, "续作降模选机决策", detail);
        }
    }

    /**
     * 按日标准机台数选择普通续作保留机台。
     * <p>复用续作降模统一排序；正规 SKU 单控机台继续按 L/R 整组保留，不改变机台数量口径。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU，用于排除当前 SKU 并过滤未来有计划的其他关联 SKU
     * @param activeResults 当前在机结果
     * @param requiredMachineCount 日标准量决策出的所需机台数
     * @return 按现有排序选出的保留结果
     */
    private List<LhScheduleResult> selectMachinesToKeepForContinuationByDailyStandardCount(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            List<LhScheduleResult> activeResults,
            int requiredMachineCount) {
        ReductionResult reduction = this.selectContinuationReduction(context, sourceSku, activeResults, requiredMachineCount);
        return this.resolveProductionResultsAfterReduction(context, sourceSku, activeResults, reduction);
    }

    /**
     * 判断保留机台是否满足当前日到追补结束日的累计需求。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param keptResults 保留机台结果
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param carryShortageQty 前序欠产量
     * @param remainingTargetQty 剩余窗口目标量
     * @param shortageLookAheadDays 欠产追补观察天数
     * @param policy 排产量策略
     * @return true-满足追补约束
     */
    private boolean canContinuationMachinesMeetLookAhead(LhScheduleContext context,
                                                         SkuScheduleDTO sourceSku,
                                                         List<LhScheduleResult> keptResults,
                                                         Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                         LocalDate productionDate,
                                                         int carryShortageQty,
                                                         int remainingTargetQty,
                                                         int shortageLookAheadDays,
                                                         ProductionQuantityPolicy policy) {
        int cumulativeRequired = calculateContinuationFutureRequired(
                sourceSku, shiftMapByDate, productionDate, carryShortageQty, remainingTargetQty,
                shortageLookAheadDays, policy);
        int cumulativeCapacity = calculateContinuationFutureCapacity(
                context, keptResults, shiftMapByDate, productionDate, shortageLookAheadDays);
        return cumulativeCapacity >= cumulativeRequired;
    }

    /**
     * 计算当前日之后追补窗口内的续作累计需求。
     * <p>当前日不足由下机机台只补当天，保留机台只承担后续日期续作能力判断。</p>
     *
     * @param sourceSku 来源SKU
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param rollingDiffQty 前日排后差额
     * @param remainingTargetQty 剩余窗口目标量
     * @param shortageLookAheadDays 欠产追补观察天数
     * @param policy 排产量策略
     * @return 后续追补需求量
     */
    private int calculateContinuationFutureRequired(SkuScheduleDTO sourceSku,
                                                    Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                    LocalDate productionDate,
                                                    int rollingDiffQty,
                                                    int remainingTargetQty,
                                                    int shortageLookAheadDays,
                                                    ProductionQuantityPolicy policy) {
        if (sourceSku == null || CollectionUtils.isEmpty(shiftMapByDate) || productionDate == null) {
            return 0;
        }
        int cumulativeRequired = 0;
        LocalDate lookAheadEndDate = resolveLookAheadEndDate(shiftMapByDate, productionDate, shortageLookAheadDays);
        for (LocalDate date : shiftMapByDate.keySet()) {
            if (!date.isAfter(productionDate) || date.isAfter(lookAheadEndDate)) {
                continue;
            }
            cumulativeRequired += resolveContinuationDayDemandQtyByDate(sourceSku, date);
        }
        if (policy != null && policy.isStrictUpperLimit()) {
            int currentDayDemandQty = resolveContinuationDayDemandQtyByDate(sourceSku, productionDate);
            int currentEffectiveDemandQty = Math.min(Math.max(0, rollingDiffQty + currentDayDemandQty),
                    Math.max(0, remainingTargetQty));
            cumulativeRequired = Math.min(cumulativeRequired,
                    Math.max(0, remainingTargetQty - currentEffectiveDemandQty));
        }
        return Math.max(0, cumulativeRequired);
    }

    /**
     * 计算当前日之后追补窗口内的续作保留机台累计产能。
     *
     * @param context 排程上下文
     * @param keptResults 保留机台结果
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param shortageLookAheadDays 欠产追补观察天数
     * @return 后续追补产能
     */
    private int calculateContinuationFutureCapacity(LhScheduleContext context,
                                                    List<LhScheduleResult> keptResults,
                                                    Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                    LocalDate productionDate,
                                                    int shortageLookAheadDays) {
        if (CollectionUtils.isEmpty(keptResults) || CollectionUtils.isEmpty(shiftMapByDate) || productionDate == null) {
            return 0;
        }
        int cumulativeCapacity = 0;
        LocalDate lookAheadEndDate = resolveLookAheadEndDate(shiftMapByDate, productionDate, shortageLookAheadDays);
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : shiftMapByDate.entrySet()) {
            LocalDate date = entry.getKey();
            if (!date.isAfter(productionDate) || date.isAfter(lookAheadEndDate)) {
                continue;
            }
            for (LhScheduleResult result : keptResults) {
                cumulativeCapacity += calculateMachineDailyCapacityByDate(context, result, entry.getValue());
            }
        }
        return Math.max(0, cumulativeCapacity);
    }

    /**
     * 计算当前日到追补结束日的续作累计需求。
     *
     * @param sourceSku 来源SKU
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param carryShortageQty 前序欠产量
     * @param remainingTargetQty 剩余窗口目标量
     * @param shortageLookAheadDays 欠产追补观察天数
     * @param policy 排产量策略
     * @return 累计需求量
     */
    private int calculateContinuationLookAheadRequired(SkuScheduleDTO sourceSku,
                                                       Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                       LocalDate productionDate,
                                                       int carryShortageQty,
                                                       int remainingTargetQty,
                                                       int shortageLookAheadDays,
                                                       ProductionQuantityPolicy policy) {
        int cumulativeRequired = Math.max(0, carryShortageQty);
        LocalDate lookAheadEndDate = resolveLookAheadEndDate(shiftMapByDate, productionDate, shortageLookAheadDays);
        for (LocalDate date : shiftMapByDate.keySet()) {
            if (date.isBefore(productionDate) || date.isAfter(lookAheadEndDate)) {
                continue;
            }
            cumulativeRequired += resolveContinuationDayPlanQtyByDate(sourceSku, date);
        }
        if (policy != null && policy.isStrictUpperLimit()) {
            cumulativeRequired = Math.min(cumulativeRequired, Math.max(0, remainingTargetQty));
        }
        return Math.max(0, cumulativeRequired);
    }

    /**
     * 计算当前日到追补结束日的续作保留机台累计产能。
     *
     * @param context 排程上下文
     * @param keptResults 保留机台结果
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param shortageLookAheadDays 欠产追补观察天数
     * @return 累计产能
     */
    private int calculateContinuationLookAheadCapacity(LhScheduleContext context,
                                                       List<LhScheduleResult> keptResults,
                                                       Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                                       LocalDate productionDate,
                                                       int shortageLookAheadDays) {
        if (CollectionUtils.isEmpty(keptResults) || CollectionUtils.isEmpty(shiftMapByDate) || productionDate == null) {
            return 0;
        }
        int cumulativeCapacity = 0;
        LocalDate lookAheadEndDate = resolveLookAheadEndDate(shiftMapByDate, productionDate, shortageLookAheadDays);
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : shiftMapByDate.entrySet()) {
            LocalDate date = entry.getKey();
            if (date.isBefore(productionDate) || date.isAfter(lookAheadEndDate)) {
                continue;
            }
            for (LhScheduleResult result : keptResults) {
                cumulativeCapacity += calculateMachineDailyCapacityByDate(context, result, entry.getValue());
            }
        }
        return Math.max(0, cumulativeCapacity);
    }

    /**
     * 解析当前业务日的追补结束日。
     *
     * @param shiftMapByDate 业务日班次
     * @param productionDate 当前业务日
     * @param shortageLookAheadDays 欠产追补观察天数
     * @return 追补结束日
     */
    private LocalDate resolveLookAheadEndDate(Map<LocalDate, List<LhShiftConfigVO>> shiftMapByDate,
                                              LocalDate productionDate,
                                              int shortageLookAheadDays) {
        LocalDate lookAheadEndDate = productionDate.plusDays(Math.max(0, shortageLookAheadDays));
        LocalDate windowLastDate = productionDate;
        for (LocalDate date : shiftMapByDate.keySet()) {
            windowLastDate = date;
        }
        return lookAheadEndDate.isAfter(windowLastDate) ? windowLastDate : lookAheadEndDate;
    }

    /**
     * 汇总指定结果在当日产能映射中的产能。
     *
     * @param capacityMap 当日产能映射
     * @param results 结果列表
     * @return 产能合计
     */
    private int sumCapacityForResults(Map<LhScheduleResult, Integer> capacityMap, List<LhScheduleResult> results) {
        if (CollectionUtils.isEmpty(capacityMap) || CollectionUtils.isEmpty(results)) {
            return 0;
        }
        int totalCapacity = 0;
        for (LhScheduleResult result : results) {
            totalCapacity += Math.max(0, capacityMap.getOrDefault(result, 0));
        }
        return totalCapacity;
    }

    /**
     * 选择续作降模下机机台。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU，用于排除当前 SKU 并过滤未来有计划的其他关联 SKU
     * @param skuResults 同SKU续作结果
     * @param keptResults 保留结果
     * @return 下机结果
     */
    private List<LhScheduleResult> selectMachinesToRemoveForContinuation(LhScheduleContext context,
                                                                         SkuScheduleDTO sourceSku,
                                                                         List<LhScheduleResult> skuResults,
                                                                         List<LhScheduleResult> keptResults) {
        List<LhScheduleResult> removedResults = new ArrayList<LhScheduleResult>(skuResults.size());
        for (LhScheduleResult result : skuResults) {
            if (!keptResults.contains(result)) {
                removedResults.add(result);
            }
        }
        removedResults.sort(buildContinuationReduceRemoveComparator(context, sourceSku));
        return removedResults;
    }

    /**
     * 登记续作降模下机机台对应的前物料来源 SKU。
     * <p>续作降模的各条实际释放入口在统一选出下机结果后调用本方法；只做排序预判的入口不得调用，
     * 窗口无计划、首日无计划和收尾小余量阈值跳过等其他释放场景也不会进入该快照。这里保留来源
     * SKU，而不是冻结降模时的初始余量，是为了让 S4.6 能按“物料+产品状态”读取本次排程所有入口
     * 扣减完成后的实际剩余账本，准确区分本次可收尾和本次不能收尾。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 发生降模的续作前物料
     * @param removedResults 本次降模选出的下机结果
     */
    private void registerReducedContinuationMachineBeforeSku(LhScheduleContext context,
                                                              SkuScheduleDTO sourceSku,
                                                              List<LhScheduleResult> removedResults) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || StringUtils.isEmpty(sourceSku.getMaterialCode())
                || CollectionUtils.isEmpty(removedResults)) {
            return;
        }
        List<String> registeredMachineCodeList = new ArrayList<String>(removedResults.size());
        for (LhScheduleResult result : removedResults) {
            if (Objects.isNull(result) || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            Map<String, SkuScheduleDTO> beforeSkuMap = context
                    .getReducedContinuationMachineBeforeSkuMap()
                    .computeIfAbsent(result.getLhMachineCode(), key -> new LinkedHashMap<String, SkuScheduleDTO>(2));
            if (!beforeSkuMap.containsKey(sourceSku.getMaterialCode())) {
                registeredMachineCodeList.add(result.getLhMachineCode());
            }
            beforeSkuMap.put(sourceSku.getMaterialCode(), sourceSku);
        }
        if (!CollectionUtils.isEmpty(registeredMachineCodeList)) {
            log.info("登记续作降模下机END_TYPE判定前物料, materialCode: {}, productStatus: {}, "
                            + "initialSurplusQty: {}, machineCodes: {}",
                    sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                    Math.max(0, sourceSku.getSurplusQty()), String.join(",", registeredMachineCodeList));
        }
    }

    /**
     * 在分流时核对普通续作的控量与胎胚收尾资格。
     *
     * @param context 当前排程上下文
     * @param sku 续作来源物料
     * @return 允许按原始月计划计算提前下机额度时返回真
     */
    private boolean isOrdinaryTimedReleaseGroup(LhScheduleContext context, SkuScheduleDTO sku) {
        return !ProductionQuantityPolicy.from(sku, false).isStrictUpperLimit()
                && !this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sku);
    }

    /**
     * 在原降模分流完成后为普通续作冻结提前下机的日预算；不提前扣账。
     *
     * @param context 本批次排程上下文
     * @param sku 共享日计划账本的来源物料
     * @param rows 本组原机各侧结果
     * @param shifts 真实窗口班次
     * @param requests 按原机各侧索引的本轮下机请求
     * @param designatedOnly 是否仅复核历史分支已经选定的交接机台
     */
    private void prepareEarlyTimedRelease(LhScheduleContext context, SkuScheduleDTO sku,
            List<LhScheduleResult> rows, List<LhShiftConfigVO> shifts, Map<LhScheduleResult, TimedMachineOffRequest> requests,
            boolean designatedOnly) {
        if (designatedOnly && rows.stream().map(requests::get).filter(Objects::nonNull)
                .noneMatch(request -> request.getDesignatedHandoffShift() != null)) {
            return;
        }
        String material = sku.getMaterialCode();
        String status = sku.getProductStatus();
        Set<String> online = context.getMachineOnlineInfoMap().entrySet().stream()
                .filter(entry -> entry.getValue() != null && material.equals(entry.getValue().getMaterialCode())
                        && status.equals(StringUtils.defaultIfBlank(entry.getValue().getProductStatus(),
                                TrialStatusEnum.FORMAL.getCode())))
                .map(entry -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(entry.getKey()))
                .collect(Collectors.toSet());
        Set<String> group = rows.stream().map(row -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                row.getLhMachineCode())).collect(Collectors.toSet());
        if (online.isEmpty() || !online.equals(group) || sku.getSurplusQty() <= 0) {
            return;
        }
        Map<LocalDate, List<LhShiftConfigVO>> days = this.groupShiftsByWorkDate(shifts);
        // 历史分配已经占用部分共享预算，只有选中指定机需要调整时才读取剩余额度。
        Integer unallocatedQty = null;
        Map<LocalDate, LhScheduleContext> projections = new HashMap<>();
        List<LhScheduleResult> available = new ArrayList<>(rows);
        for (LocalDate day : days.keySet()) {
            // 原流程已经选定在前一业务日退出的机台，不再作为今天仍在续作的机台。
            if (available.stream().map(requests::get).filter(Objects::nonNull)
                    .anyMatch(request -> request.getStartDate().isBefore(day))) {
                break;
            }
            if (this.countDistinctPhysicalMachineCount(available) != online.size()
                    || !lhDailyMouldCalcService.hasRequiredMachineCount(context, material, status, day)
                    || lhDailyMouldCalcService.getRequiredMachineCount(context, material, status, day) != online.size()) {
                continue;
            }
            FactoryMonthPlanProductionFinalResult plan = MonthPlanDateResolver.resolvePlan(context, material, status, day);
            Integer demand = plan == null ? null : plan.getDayQty(day.getDayOfMonth());
            if (demand == null || demand < 0 || plan.getDayLhQty() <= 0) {
                continue;
            }
            int daily = plan.getDayLhQty();
            long difference = (long) daily * online.size() - demand;
            if (difference <= 0) {
                continue;
            }
            ReductionResult ranked = this.continuationMachineReducer.select(context, sku, available,
                    (int) ((difference + daily - 1) / daily), Collections.emptySet());
            for (MachineReductionDecision candidate : ranked.getMachines()) {
                List<LhScheduleResult> sides = candidate.getResults();
                TimedMachineOffRequest request = requests.get(sides.get(0));
                int reduction = (int) Math.min(difference, daily);
                boolean designated = request != null && request.getDesignatedHandoffShift() != null;
                if (designatedOnly && !designated) {
                    // 差额按物理机排序归属，历史分支不能挪用其他候选的份额。
                    difference -= reduction;
                    continue;
                }
                if (request != null && !request.getStartDate().isAfter(day)
                        && !(designatedOnly && day.equals(request.getStartDate()))) {
                    // 已在该日或更早退出的原机不能在其他机台上再减一次相同的额度。
                    difference -= reduction;
                    continue;
                }
                List<LhScheduleResult> retained = new ArrayList<>(available);
                retained.removeAll(sides);
                if (!this.canAdvanceTimedRelease(context, sku, retained, days, day, request, projections)
                        || sides.stream().anyMatch(row -> !context.getScheduleResultList().contains(row))) {
                    break;
                }
                if (request == null) {
                    Map<String, Date> cutoffs = this.resolveSurplusEndingOccupiedCutoffs(
                            context, sides, shifts, new HashMap<>());
                    if (cutoffs == null) {
                        break;
                    }
                    ContinuationEndingMachineProfile profile = this.buildSurplusEndingMachineProfile(
                            context, sides, shifts, cutoffs, Collections.emptySet(), false);
                    if (profile == null) {
                        break;
                    }
                    request = new TimedMachineOffRequest();
                    request.setStartDate(day);
                    request.setSourceSku(sku);
                    request.setProfile(profile);
                    request.setEarlyReleaseOnly(true);
                }
                if ((!designatedOnly && designated) || request.isReleasedOnCompletion()
                        || this.timedMachineOffShiftService.hasFixedRelease(context, request)) {
                    break;
                }
                ContinuationEndingMachineProfile profile = request.getProfile().copyForEarlyProduction();
                int normalQty = daily - reduction;
                int[] quantities = profile.planEarlyProduction(days.get(day), normalQty);
                if (quantities == null) {
                    break;
                }
                if (designatedOnly && unallocatedQty == null) {
                    int remaining = this.getTargetScheduleQtyResolver().previewProductionRemainingQty(context, sku);
                    unallocatedQty = this.resolveOriginalFinishBudget(context, sku, Collections.emptyList(), remaining);
                    // 已由冻结班量清完共享预算的组仍按原收尾交接。
                    if (unallocatedQty == 0) {
                        return;
                    }
                }
                LocalDate nextDay = day.plusDays(1);
                if (!this.preserveCrossDayHandoff(context, request, candidate, days.get(nextDay), profile, normalQty)) {
                    if (designatedOnly) {
                        int firstShift = shifts.indexOf(days.get(day).get(0));
                        int replacedQty = this.sumScheduledQtyByShifts(sides, shifts.subList(firstShift, shifts.size()));
                        int increase = java.util.Arrays.stream(quantities).sum() - replacedQty;
                        if (increase > unallocatedQty) {
                            break;
                        }
                        unallocatedQty -= increase;
                    }
                    request.setProfile(profile);
                    request.setEarlyShiftQuantities(quantities);
                    request.setEarlyProductionDate(day);
                    request.setEarlyProductionQty(normalQty);
                }
                if (request.isEarlyReleaseOnly()) {
                    context.getTimedMachineOffRequests().add(request);
                    for (LhScheduleResult side : sides) {
                        requests.put(side, request);
                    }
                    this.registerReducedContinuationMachineBeforeSku(context, sku, sides);
                    context.getReducedContinuationGroupKeySet().add(this.buildReducedContinuationKey(sku));
                }
                available = retained;
                difference -= reduction;
            }
        }
    }

    /**
     * 普通额度会使前料跨班提前退出时，保留指定交替前的生产段，并以各侧历史班初作为后料准备下限。
     *
     * @param context 本批已冻结的历史事件和设备运行态
     * @param request 当前物理机台的下机请求
     * @param candidate 已按降模顺位选定的原机及其运行侧
     * @param nextShifts 下一业务日在窗口内的班次
     * @param profile 已计算正常额度及夜间补满边界的产能画像
     * @param normalQty 当前业务日按月计划分得的正常额度
     * @return 已保留跨日指定交接时返回真
     */
    private boolean preserveCrossDayHandoff(LhScheduleContext context, TimedMachineOffRequest request,
            MachineReductionDecision candidate, List<LhShiftConfigVO> nextShifts,
            ContinuationEndingMachineProfile profile, int normalQty) {
        if (CollectionUtils.isEmpty(nextShifts) || context.getPreviousAlternateReleaseEventMap().isEmpty()) {
            return false;
        }
        List<LhScheduleResult> sides = candidate.getResults();
        if (sides.stream().noneMatch(row -> context.getPreviousAlternateReleaseEventMap().containsKey(row.getLhMachineCode()))) {
            return false;
        }
        SkuScheduleDTO sku = request.getSourceSku();
        LhShiftConfigVO shift = this.resolveDesignatedHandoffShifts(context, sku, sides, sides, nextShifts)
                .get(candidate.getMachineCode());
        if (shift == null || (profile.getReleaseDeadline() != null
                && profile.getReleaseDeadline().before(shift.getShiftStartDateTime()))
                || (profile.getEarlyNightHandoffTime() != null
                && !profile.getEarlyNightHandoffTime().before(shift.getShiftStartDateTime()))) {
            return false;
        }
        // 只保留原先在容量和共享余量内已分配的班量，两侧共用最早截止。
        request.setStartDate(shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate());
        request.setCrossDayHandoffShift(shift);
        for (LhScheduleResult side : sides) {
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(side.getLhMachineCode());
            if (event != null) {
                event.setCrossDayPreparationStart(event.getPlannedShiftStartTime());
            }
        }
        log.info("续作提前下机保留跨日交接, 工厂={}, 批次={}, 物料={}, 状态={}, 机台={}, 正常额度={}, 前料截止={}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                candidate.getMachineCode(), normalQty, shift.getShiftStartDateTime());
        return true;
    }

    /**
     * 核对提前退出新增的缺机时段；原定退出之后继续沿用既有降模决定。
     *
     * @param context 月计划和目标台数快照
     * @param sku 续作物料
     * @param retained 本次及更高顺位候选退出后剩余机台
     * @param days 业务日及对应窗口班次
     * @param day 提前下机日
     * @param original 原时间下机请求，新增候选为空
     * @param projections 本组已解析的窗口外日期与设备、日历视图
     * @return 后续需求能否由保留机承接
     */
    private boolean canAdvanceTimedRelease(LhScheduleContext context, SkuScheduleDTO sku, List<LhScheduleResult> retained,
            Map<LocalDate, List<LhShiftConfigVO>> days, LocalDate day, TimedMachineOffRequest original,
            Map<LocalDate, LhScheduleContext> projections) {
        LocalDate last = original == null ? Collections.max(days.keySet()).plusDays(1) : original.getStartDate();
        if (original == null && context.getEarlyProductionMaxDate() != null) {
            LocalDate horizon = context.getEarlyProductionMaxDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            last = last.isAfter(horizon) ? last : horizon;
        }
        int count = this.countDistinctPhysicalMachineCount(retained);
        for (LocalDate date = day.plusDays(1); !date.isAfter(last); date = date.plusDays(1)) {
            String material = sku.getMaterialCode();
            String status = sku.getProductStatus();
            FactoryMonthPlanProductionFinalResult plan = MonthPlanDateResolver.resolvePlan(context, material, status, date);
            if (plan == null || plan.getDayQty(date.getDayOfMonth()) == null
                    || !lhDailyMouldCalcService.hasRequiredMachineCount(context, material, status, date)
                    || lhDailyMouldCalcService.getRequiredMachineCount(context, material, status, date) > count) {
                return false;
            }
            int futureDemand = plan.getDayQty(date.getDayOfMonth());
            if (futureDemand <= 0) {
                continue;
            }
            long capacity;
            if (days.containsKey(date)) {
                capacity = this.sumScheduledQtyByShifts(retained, days.get(date));
            } else {
                LhScheduleContext projection = projections.computeIfAbsent(date,
                        key -> this.projectEarlyReleaseDay(context, days, key));
                capacity = retained.stream().filter(row -> !context.hasTimedMachineOffRequest(row)
                                && !context.isContinuousStopHoldMachine(row.getLhMachineCode()))
                        .mapToLong(row -> this.capacitySupport.resolveEndingWindowShiftCapacities(projection, row,
                                projection.getScheduleWindowShifts()).values().stream().mapToLong(Integer::longValue).sum())
                        .sum();
            }
            if (capacity < futureDemand) {
                return false;
            }
        }
        return true;
    }

    /**
     * 将窗口末日实际班别投影到后看日期，独立应用工作日历和开停产控制。
     *
     * @param context 正式批次，只读取设备和排程参数
     * @param days 窗口内各业务日的实际班次
     * @param date 窗口外待核对的业务日
     * @return 仅供计算保留机真实产能的日期视图
     */
    private LhScheduleContext projectEarlyReleaseDay(LhScheduleContext context,
            Map<LocalDate, List<LhShiftConfigVO>> days, LocalDate date) {
        LocalDate last = Collections.max(days.keySet());
        int offset = Math.toIntExact(date.toEpochDay() - last.toEpochDay());
        List<LhShiftConfigVO> shifts = new ArrayList<>();
        for (LhShiftConfigVO template : days.get(last)) {
            LhShiftConfigVO future = BeanUtil.copyProperties(template, LhShiftConfigVO.class);
            future.setDateOffset(template.getDateOffset() + offset);
            shifts.add(future);
        }
        LhScheduleContext projection = BeanUtil.copyProperties(context, LhScheduleContext.class);
        // 结果的 CLASS 槽位只属于原窗口；后看日期复用班别，不能复用原槽位备注。
        projection.setWindowEndDate(days.get(last).get(0).getWorkDate());
        projection.setScheduleWindowShifts(shifts);
        projection.setShiftProductionControlMap(new DefaultProductionShutdownStrategy().buildShiftControlMap(projection));
        return projection;
    }

    /**
     * 冻结已选按时间下机机台的清零前真实产能，不重新选择机台、不消费数量账本。
     * @param context 上下文
     * @param sourceSku 来源 SKU
     * @param groupResults 原业务机台组
     * @param removedResults 已确定顺序的下机结果
     * @param shifts 完整窗口
     * @param startDate 原需求业务日
     */
    private void prepareTimedMachineOffRequests(LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> groupResults, List<LhScheduleResult> removedResults,
            List<LhShiftConfigVO> shifts, LocalDate startDate) {
        if (CollectionUtils.isEmpty(removedResults) || sourceSku.getSurplusQty() <= 0
                || this.isContinuationRemainderFinish(context, sourceSku, groupResults)
                || this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sourceSku)) {
            return;
        }
        // 从原结果识别同SKU多物理机台，逐日降模到最后一台时仍保留最初的多机台身份。
        long machineCount = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> StringUtils.equals(sourceSku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(sourceSku.getProductStatus(), result.getProductStatus()))
                .map(result -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                .distinct().count();
        if (machineCount <= 1) {
            return;
        }
        Map<String, List<LhScheduleResult>> physicalGroups = new LinkedHashMap<>(removedResults.size());
        for (LhScheduleResult result : removedResults) {
            if (!context.hasTimedMachineOffRequest(result)) {
                physicalGroups.computeIfAbsent(LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                        result.getLhMachineCode()), key -> new ArrayList<>(2)).add(result);
            }
        }
        for (List<LhScheduleResult> sides : physicalGroups.values()) {
            Map<String, Date> cutoffs = this.resolveSurplusEndingOccupiedCutoffs(
                    context, sides, shifts, new HashMap<String, Date>(sides.size()));
            if (Objects.isNull(cutoffs)) {
                throw new IllegalStateException("按时间下机已有资源占用缺少真实时间");
            }
            ContinuationEndingMachineProfile profile = this.buildSurplusEndingMachineProfile(
                    context, sides, shifts, cutoffs, Collections.emptySet(), false);
            if (Objects.isNull(profile)) {
                throw new IllegalStateException("按时间下机真实产能画像不完整");
            }
            StructureEndingContinuationState structureEnding = StructureEndingContinuationPolicy
                    .state(context, sourceSku);
            if (structureEnding != null) {
                profile.restrictToReleaseDeadline(structureEnding.getFirstDeadline());
            }
            TimedMachineOffRequest request = new TimedMachineOffRequest();
            request.setSourceSku(sourceSku);
            request.setStartDate(startDate);
            request.setReductionProductionAllocated(context.getContinuationTimedReductionSkus().contains(sourceSku));
            request.setProfile(profile);
            context.getTimedMachineOffRequests().add(request);
        }
    }

    /**
     * 识别续作结果列表中属于双模SKU单控整机的机台编码集合。
     * <p>双模SKU降模时L/R必须同步保留或释放；该方法按结果来源SKU的冻结模式识别整机组。</p>
     *
     * @param context 排程上下文
     * @param skuResults 同组续作结果列表
     * @return 双模SKU单控整机机台编码集合
     */
    private Set<String> resolveWholeSingleControlMachineCodes(LhScheduleContext context,
                                                              List<LhScheduleResult> skuResults) {
        return resultSupport.resolveWholeSingleControlMachineCodes(context, skuResults);
    }

    /**
     * 构建机台编码到续作结果的索引,用于快速查找配对侧结果。
     *
     * @param skuResults 续作结果列表
     * @return 机台编码->结果映射
     */
    private Map<String, LhScheduleResult> buildMachineCodeResultMap(List<LhScheduleResult> skuResults) {
        Map<String, LhScheduleResult> map = new HashMap<String, LhScheduleResult>(
                skuResults == null ? 4 : skuResults.size());
        if (CollectionUtils.isEmpty(skuResults)) {
            return map;
        }
        for (LhScheduleResult result : skuResults) {
            if (result != null && StringUtils.isNotEmpty(result.getLhMachineCode())) {
                map.put(result.getLhMachineCode(), result);
            }
        }
        return map;
    }

    /**
     * 在续作结果列表中查找双模SKU单控机台的配对侧结果。
     * <p>只有来源SKU冻结为双模时才绑定配对侧；冻结为单模的SKU保持单边独立降模。</p>
     *
     * @param result 当前结果
     * @param wholeSingleControlMachineCodes 双模SKU单控整机机台编码集合
     * @param machineCodeResultMap 机台编码->结果索引
     * @return 配对侧结果;不存在或不适用时返回null
     */
    private LhScheduleResult resolvePairSingleControlResultInList(LhScheduleResult result,
                                                                  Set<String> wholeSingleControlMachineCodes,
                                                                  Map<String, LhScheduleResult> machineCodeResultMap) {
        if (result == null || StringUtils.isEmpty(result.getLhMachineCode())
                || CollectionUtils.isEmpty(wholeSingleControlMachineCodes)
                || !wholeSingleControlMachineCodes.contains(result.getLhMachineCode())) {
            return null;
        }
        String pairMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(result.getLhMachineCode());
        if (StringUtils.isEmpty(pairMachineCode)) {
            return null;
        }
        LhScheduleResult pairResult = machineCodeResultMap.get(pairMachineCode);
        if (pairResult == null
                || !StringUtils.equals(result.getMaterialCode(), pairResult.getMaterialCode())
                || !StringUtils.equals(StringUtils.trimToEmpty(result.getProductStatus()),
                StringUtils.trimToEmpty(pairResult.getProductStatus()))) {
            return null;
        }
        return pairResult;
    }

    /**
     * 构建续作非降模后处理使用的既有保留排序。
     * <p>同班次尾量归集继续沿用原“模具共用性、胶囊次数、机台编码”顺序，避免本次降模规则
     * 扩散到非降模链路。</p>
     *
     * @param context 排程上下文
     * @return 保留排序比较器
     */
    private Comparator<LhScheduleResult> buildContinuationKeepComparator(LhScheduleContext context) {
        Map<String, Integer> mouldSharedSkuCountMap = LhMouldCodeUtil.buildMouldSharedSkuCountMap(context);
        return Comparator
                .comparingInt((LhScheduleResult result) ->
                        resolveMachineMouldSharedSkuCount(context, result, mouldSharedSkuCountMap))
                .thenComparingInt(result -> -resolveCapsuleUsageCount(context, result))
                .thenComparing(result -> StringUtils.defaultString(result.getLhMachineCode()));
    }

    /**
     * 构建续作降模专用保留排序。
     * <p>历史交替由独立选机服务第一阶段处理，本比较器只决定正常保留顺序：
     * 先保留命中优先续作前缀的机台，再保留“关联且未来有计划的其他 SKU”较少的模具所在机台；
     * 当前SKU未来5天无计划时再保留尺寸较小的机台，随后保留无有效清洗计划、胶囊使用次数较多、
     * 机台编码较小的机台。当前续作 SKU 本身不计入共用性；所有候选均没有可计数的关联 SKU 时，
     * 共用性比较自然相等，继续比较尺寸或后续层级。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @return 降模保留排序比较器
     */
    private Comparator<LhScheduleResult> buildContinuationReduceKeepComparator(LhScheduleContext context,
                                                                                SkuScheduleDTO sourceSku) {
        return this.continuationMachineReducer.buildKeepComparator(context, sourceSku);
    }

    /**
     * 构建续作降模专用下机排序。
     * <p>只有上一层级完全相同时才比较下一层级：未命中优先续作前缀的机台优先、
     * 关联且未来有计划的其他 SKU 数量降序；历史交替由独立服务先行筛选，不进入比较器。
     * 当前SKU未来5天无计划时机台尺寸降序，随后有清洗计划优先、胶囊最大使用次数升序、
     * 机台编码降序。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @return 降模下机排序比较器
     */
    private Comparator<LhScheduleResult> buildContinuationReduceRemoveComparator(LhScheduleContext context,
                                                                                  SkuScheduleDTO sourceSku) {
        return this.continuationMachineReducer.buildRemoveComparator(context, sourceSku);
    }

    /**
     * 解析存在T/T+1前日交替计划、应在第一阶段优先选择的物理机台。
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作 SKU
     * @return 应优先释放的物理机台编码
     */
    private Set<String> resolvePreviousAlternateReleaseMachineCodeSet(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        return this.continuationMachineReducer.resolvePreviousAlternatePlans(context).keySet();
    }

    /**
     * 将有效历史交替机台收窄到当前续作候选，避免日志混入同物料其他非在机关系。
     *
     * @param machineCodeSet 有效历史交替物理机台集合
     * @param results 当前续作候选结果
     * @return 当前候选中命中的物理机台编码
     */
    private Set<String> retainCurrentPreviousAlternateReleaseMachineCodes(
            Set<String> machineCodeSet,
            List<LhScheduleResult> results) {
        if (CollectionUtils.isEmpty(machineCodeSet) || CollectionUtils.isEmpty(results)) {
            return Collections.emptySet();
        }
        return results.stream()
                .filter(Objects::nonNull)
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotEmpty)
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode)
                .filter(machineCodeSet::contains)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 判断是否启用续作降模大尺寸机台优先下机。
     * <p>仅检查排程窗口结束日后的 5 个自然日，即标准三天窗口下的 T+3～T+7；
     * 使用专用月计划索引，任意一天存在正计划量都保持原下机排序。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @return true-未来5天无正计划，启用尺寸排序；false-保持原排序
     */
    private boolean shouldEnableContinuationReduceDimensionPriority(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        return this.continuationMachineReducer.shouldEnableContinuationReduceDimensionPriority(context, sourceSku);
    }

    /**
     * 解析续作降模尺寸排序未来计划开始日。
     *
     * @param context 排程上下文
     * @return 排程窗口结束日的下一天，即T+3
     */
    private LocalDate resolveContinuationReduceDimensionFuturePlanStartDate(LhScheduleContext context) {
        return this.continuationMachineReducer.resolveContinuationReduceDimensionFuturePlanStartDate(context);
    }

    /**
     * 汇总续作降模尺寸排序专用未来日计划量。
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @param futurePlanStartDate 未来计划开始日T+3
     * @param futurePlanEndDate 未来计划结束日T+7
     * @return T+3～T+7原始日计划量合计
     */
    private int resolveContinuationReduceDimensionFuturePlanQty(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            LocalDate futurePlanStartDate,
            LocalDate futurePlanEndDate) {
        return this.continuationMachineReducer.resolveContinuationReduceDimensionFuturePlanQty(context, sourceSku, futurePlanStartDate, futurePlanEndDate);
    }

    /**
     * 解析续作结果对应硫化机台的数值尺寸。
     * <p>优先按结果机台编码读取，单控L/R未命中时再按物理机台编码读取；当前有效机台主数据
     * DIMENSION_SIZE 使用纯数字，统一转为BigDecimal后参与排序，避免字符串字典序错误。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @return 数值尺寸；机台或尺寸数据缺失时返回null并排在尺寸比较末尾
     */
    private BigDecimal resolveMachineDimensionSize(LhScheduleContext context, LhScheduleResult result) {
        return this.continuationMachineReducer.resolveMachineDimensionSize(context, result);
    }

    /**
     * 判断续作机台是否命中优先保留前缀。
     *
     * @param context 排程上下文
     * @param result 续作排程结果
     * @return true-命中参数配置前缀；false-按原降模优先级排序
     */
    private boolean isPriorityContinuationMachine(LhScheduleContext context, LhScheduleResult result) {
        return this.continuationMachineReducer.isPriorityContinuationMachine(context, result);
    }

    /**
     * 构建续作降模使用的未来计划模具共用性映射。
     *
     * <p>逐个检查模具关系中的其他关联 SKU，只要该 SKU 从排程日期 T 日至当月月底的原始定稿
     * 日计划合计大于 0，才允许纳入模具共用性。当前续作 SKU 本身无论是否有未来计划均不计数，
     * 因为本排序要衡量的是释放模具后可承接其他 SKU 的复用价值。该方法只读取上下文已经加载的
     * 月计划，不重复查询数据库，也不读取已扣减日额度或实际排产量。T 日为月末时开始、结束日期
     * 相同，因此只检查 T 日当天。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @return 模具号到“未来有计划的其他关联 SKU 数量”的映射
     */
    private Map<String, Integer> buildFuturePlanMouldSharedSkuCountMap(LhScheduleContext context,
                                                                       SkuScheduleDTO sourceSku) {
        return this.continuationMachineReducer.buildFuturePlanMouldSharedSkuCountMap(context, sourceSku);
    }

    /**
     * 解析从 T 日至月底仍有正计划量的其他关联 SKU。
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作 SKU；该 SKU 本身必须从结果中排除
     * @param scheduleDate 排程日期 T 日
     * @param monthEndDate T 日所在月的最后一天
     * @return 按模具关系上下文顺序去重后的未来计划关联 SKU 集合
     */
    private Set<String> resolveFuturePlanRelatedMaterialCodeSet(LhScheduleContext context,
                                                                SkuScheduleDTO sourceSku,
                                                                LocalDate scheduleDate,
                                                                LocalDate monthEndDate) {
        return this.continuationMachineReducer.resolveFuturePlanRelatedMaterialCodeSet(context, sourceSku, scheduleDate, monthEndDate);
    }

    /**
     * 判断续作候选机台是否命中本次已加载的有效清洗计划。
     * <p>只读取初始化阶段保存的原始清洗候选快照，不重复查询数据库，也不依赖候选最终是否因每日上限、
     * 班次或三天内收尾规则生成实际清洗窗口。单控机台复用物理机台编码匹配，保证 K1501 与
     * K1501L/K1501R 按既有左右侧联动口径一致命中。</p>
     *
     * @param context 排程上下文
     * @param result 续作机台结果
     * @return true-存在计划开始时间不早于T日的清洗候选；false-不存在
     */
    private boolean hasValidCleaningPlanForMachine(LhScheduleContext context, LhScheduleResult result) {
        return this.continuationMachineReducer.hasValidCleaningPlanForMachine(context, result);
    }

    /**
     * 记录当前续作 SKU 的未来计划关联 SKU 和有效清洗机台。
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作SKU
     * @param skuResults 当前续作机台结果
     */
    private void logContinuationReduceSortRule(LhScheduleContext context,
                                               SkuScheduleDTO sourceSku,
                                               List<LhScheduleResult> skuResults) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleDate()) || Objects.isNull(sourceSku)) {
            return;
        }
        LocalDate scheduleDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate monthEndDate = scheduleDate.withDayOfMonth(scheduleDate.lengthOfMonth());
        LocalDate dimensionFuturePlanStartDate =
                this.resolveContinuationReduceDimensionFuturePlanStartDate(context);
        LocalDate dimensionFuturePlanEndDate = dimensionFuturePlanStartDate.plusDays(
                LhScheduleConstant.CONTINUATION_REDUCE_DIMENSION_FUTURE_PLAN_DAYS - 1L);
        int dimensionFuturePlanQty = this.resolveContinuationReduceDimensionFuturePlanQty(
                context, sourceSku, dimensionFuturePlanStartDate, dimensionFuturePlanEndDate);
        Set<String> futurePlanRelatedMaterialCodeSet = resolveFuturePlanRelatedMaterialCodeSet(
                context, sourceSku, scheduleDate, monthEndDate);
        Set<String> previousAlternateReleaseMachineCodeSet =
                this.retainCurrentPreviousAlternateReleaseMachineCodes(
                        this.resolvePreviousAlternateReleaseMachineCodeSet(context, sourceSku), skuResults);
        List<LhScheduleResult> cleaningResults = new ArrayList<LhScheduleResult>(
                CollectionUtils.isEmpty(skuResults) ? 0 : skuResults.size());
        if (!CollectionUtils.isEmpty(skuResults)) {
            for (LhScheduleResult result : skuResults) {
                if (hasValidCleaningPlanForMachine(context, result)) {
                    cleaningResults.add(result);
                }
            }
        }
        log.info("续作降模下机排序条件, materialCode: {}, productStatus: {}, T日: {}, 月末: {}, "
                        + "优先续作机台前缀: {}, 有效前日交替优先释放机台: {}, "
                        + "未来有计划的其他关联SKU: {}, 关联SKU数量: {}, "
                        + "尺寸排序未来计划范围: {}~{}, 未来计划量: {}, 是否启用大尺寸优先下机: {}, "
                        + "有效清洗机台: {}, 排序规则: T/T+1前日交替计划->优先续作机台前缀"
                        + "->未来计划关联SKU模具共用性"
                        + "->未来5天无计划时机台尺寸->清洗计划->胶囊最大使用次数->机台编码",
                sourceSku.getMaterialCode(), sourceSku.getProductStatus(), scheduleDate, monthEndDate,
                Objects.nonNull(context.getScheduleConfig())
                        ? StringUtils.join(context.getScheduleConfig()
                        .getPriorityContinuationMachinePrefixSet(), ",") : "",
                StringUtils.join(previousAlternateReleaseMachineCodeSet, ","),
                StringUtils.join(futurePlanRelatedMaterialCodeSet, ","), futurePlanRelatedMaterialCodeSet.size(),
                dimensionFuturePlanStartDate, dimensionFuturePlanEndDate, dimensionFuturePlanQty,
                dimensionFuturePlanQty <= 0,
                joinMachineCodes(cleaningResults));
    }

    /**
     * 解析结果机台在机模具共用性数量。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param mouldSharedSkuCountMap 模具号到关联 SKU 数量的映射
     * @return 在机模具共用性数量
     */
    private int resolveMachineMouldSharedSkuCount(LhScheduleContext context,
                                                  LhScheduleResult result,
                                                  Map<String, Integer> mouldSharedSkuCountMap) {
        return this.continuationMachineReducer.resolveMachineMouldSharedSkuCount(context, result, mouldSharedSkuCountMap);
    }

    /**
     * 解析结果机台胶囊最大使用次数。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @return 胶囊最大使用次数
     */
    private int resolveCapsuleUsageCount(LhScheduleContext context, LhScheduleResult result) {
        return this.continuationMachineReducer.resolveCapsuleRecordUsageCount(context, result);
    }

    /**
     * 按保留机台和目标规则重分配续作计划量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     * @param keptResults 保留结果
     * @param capacityMap 机台日产能
     * @param demandQty 当日需保障量
     * @param shifts 班次列表
     */
    private void allocateContinuationQtyForKeptMachines(LhScheduleContext context,
                                                        SkuScheduleDTO sourceSku,
                                                        List<LhScheduleResult> skuResults,
                                                        List<LhScheduleResult> keptResults,
                                                        Map<LhScheduleResult, Integer> capacityMap,
                                                        int demandQty,
                                                        List<LhShiftConfigVO> shifts) {
        boolean ending = hasEndingResult(skuResults);
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, ending);
        boolean fillKeptMachineCapacity = !ending
                && !policy.isStrictUpperLimit()
                && !CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap());
        int remainingDemandQty = Math.max(0, demandQty);
        for (int resultIndex = 0; resultIndex < keptResults.size(); resultIndex++) {
            LhScheduleResult result = keptResults.get(resultIndex);
            int machineCapacity = Math.max(0, capacityMap.getOrDefault(result, ShiftFieldUtil.resolveScheduledQty(result)));
            // 整窗入口与逐日入口统一复用保留机台分配规则，避免dayN剩余额度再次截断非收尾实际排量。
            // 收尾/严格目标多保留机台时按保留机台分摊目标量，避免小余量全部落在首台
            // 导致其余 dayN 保留机台零排量、被下游当成已释放机台提前换模。
            boolean spreadEndingTargetAcrossKeptMachines = !fillKeptMachineCapacity
                    && keptResults.size() > 1;
            int allocation = resolveKeptContinuationAllocation(
                    fillKeptMachineCapacity, false, demandQty, remainingDemandQty,
                    machineCapacity, keptResults.size() - resultIndex,
                    spreadEndingTargetAcrossKeptMachines);
            redistributeShiftQty(context, result, shifts, allocation);
            if (ending && policy.isStrictUpperLimit()) {
                capResultShiftQtyToTarget(context, result, shifts, allocation);
            }
            remainingDemandQty = Math.max(0, remainingDemandQty - allocation);
            log.info("续作多机台保留机台排量, scheduleDate: {}, materialCode: {}, machineCode: {}, "
                            + "dayN需求量: {}, 当前剩余需求量: {}, machineCapacity: {}, allocation: {}, "
                            + "是否补满班产: {}, 是否收尾: {}",
                    context.getScheduleDate(), sourceSku.getMaterialCode(), result.getLhMachineCode(),
                    demandQty, remainingDemandQty, machineCapacity, allocation,
                    fillKeptMachineCapacity, ending);
        }
        List<LhScheduleResult> removedResults = selectMachinesToRemoveForContinuation(
                context, sourceSku, skuResults, keptResults);
        // 整窗下机同样只登记需求，实际时间统一在余量收尾之后确定。
        this.prepareTimedMachineOffRequests(context, sourceSku, skuResults, removedResults, shifts,
                this.resolveShiftWorkDate(shifts.get(0)));
        // 登记真实续作降模机台及前物料 SKU，供 S4.6 使用最终运行态余量判断是否按时间下机。
        registerReducedContinuationMachineBeforeSku(context, sourceSku, removedResults);
        for (LhScheduleResult result : removedResults) {
            int firstPositiveShiftIndex = resolveFirstPlannedShiftIndex(result);
            int lastPositiveShiftIndex = resolveLastPlannedShiftIndex(result);
            boolean nightShiftProtected = applyNoMouldChangeNightFillBeforeRelease(
                    context, sourceSku, result, shifts, ending);
            if (!nightShiftProtected) {
                redistributeShiftQty(context, result, shifts, 0);
                /*
                 * 整窗降模清零后立即登记续作释放边界。原“续作完成后结构收尾停产保机”已废弃，
                 * 此处不再等待阶段级结构判断回退释放状态；不可换模晚班仍有正量时不进入本分支。
                 */
                completeContinuousMachineOfflineDecision(context, sourceSku, result,
                        firstPositiveShiftIndex, lastPositiveShiftIndex, "续作整窗降模");
            }
        }
        log.info("续作多机台降模结果, materialCode: {}, 原始机台: {}, 保留机台: {}, 下机机台: {}, 原始机台明细: {}, "
                        + "保留机台明细: {}, 下机机台明细: {}, 原因: dayN保障量={}，按优先续作机台前缀、"
                        + "未来计划关联SKU模具共用性、未来5天无计划时机台尺寸、清洗计划、"
                        + "胶囊最大使用次数和机台编码排序",
                sourceSku.getMaterialCode(), joinMachineCodes(skuResults), joinMachineCodes(keptResults),
                joinMachineCodes(removedResults), formatContinuationMachineDetails(context, sourceSku, skuResults, capacityMap),
                formatContinuationMachineDetails(context, sourceSku, keptResults, capacityMap),
                formatContinuationMachineDetails(context, sourceSku, removedResults, capacityMap), demandQty);
    }

    /**
     * 解析续作生产保留机台的实际分配量。
     * <p>dayN 只参与续作增机台、降模和停产保机决策。机台已经被判定为生产保留机台后，
     * 非收尾、非严格目标 SKU 应按清洗、停机、保养等损失扣减后的真实有效产能排产，
     * 不能再被当日 dayN 剩余量截断。严格目标场景继续按当日有效目标量控制，避免超排。</p>
     *
     * @param fillKeptMachineCapacity true-非收尾生产保留机台按有效产能排满
     * @param keepAllActiveMachinesForCurrentDay true-T 日全部在线机台保护场景需均衡分配严格目标
     * @param effectiveDemandQty 当日生效目标量
     * @param remainingDemandQty 当前尚未分配的目标量
     * @param machineCapacity 当前机台真实有效产能
     * @param remainingMachineCount 当前机台及后续待分配机台数量
     * @param spreadEndingTargetAcrossKeptMachines true-收尾目标量按保留机台数量均摊，
     *                                            避免首台吃完全部目标导致其余保留机台零排量
     * @return 当前机台实际分配量
     */
    private int resolveKeptContinuationAllocation(boolean fillKeptMachineCapacity,
                                                   boolean keepAllActiveMachinesForCurrentDay,
                                                   int effectiveDemandQty,
                                                   int remainingDemandQty,
                                                   int machineCapacity,
                                                   int remainingMachineCount,
                                                   boolean spreadEndingTargetAcrossKeptMachines) {
        int safeMachineCapacity = Math.max(0, machineCapacity);
        if (fillKeptMachineCapacity) {
            // 非收尾保留机台以硫化余量和真实有效产能为实际消费口径，dayN 不再截断排量。
            return safeMachineCapacity;
        }
        if (effectiveDemandQty <= 0) {
            return 0;
        }
        int safeRemainingDemandQty = Math.max(0, remainingDemandQty);
        if ((keepAllActiveMachinesForCurrentDay || spreadEndingTargetAcrossKeptMachines)
                && remainingMachineCount > 0) {
            // 严格目标场景在全部受保护/保留机台间均衡分配，避免后序机台被分配为零。
            int averageAllocation = (safeRemainingDemandQty + remainingMachineCount - 1)
                    / remainingMachineCount;
            return Math.min(safeRemainingDemandQty, Math.min(safeMachineCapacity, averageAllocation));
        }
        return Math.min(safeRemainingDemandQty, safeMachineCapacity);
    }

    /**
     * 解析余量收尾使用的真实班次产能，统一纳入日标准、停机清洗和换胶囊上限。
     *
     * @param context 上下文
     * @param result 续作结果
     * @param shifts 待计算班次
     * @return 班次有效产能
     */
    private Map<Integer, Integer> resolveEndingWindowShiftCapacities(
            LhScheduleContext context, LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        return capacitySupport.resolveEndingWindowShiftCapacities(context, result, shifts);
    }

    /**
     * 保留正常生产前缀，仅将冻结收尾日替换为标准班产并统一应用胶囊容量上限。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shifts 完整窗口班次
     * @param finishDateOffset 收尾日偏移，空值表示整窗沿用日标准量
     * @return 各班次最终可分配容量
     */
    private Map<Integer, Integer> resolveEndingWindowShiftCapacities(LhScheduleContext context,
            LhScheduleResult result, List<LhShiftConfigVO> shifts, Integer finishDateOffset) {
        return capacitySupport.resolveEndingWindowShiftCapacities(context, result, shifts, finishDateOffset);
    }

    /**
     * 在后续保留机台可完成窗口目标时，待释放机台优先完成首个有效整班再释放。
     * <p>只收敛当前分配容量，不登记未来资源状态；夜班整班结束后才允许交替。
     * 后续产能不足时保持原容量，避免为了提前下机造成目标缺口。</p>
     * @param context 上下文
     * @param sourceSku 来源SKU
     * @param occupiedResults 当前生产及停产保机结果
     * @param keptResults 当前生产结果
     * @param productionDate 当前业务日
     * @param allShifts 全窗口班次
     * @param remainingTargetQty 剩余收尾目标
     * @param capacityMap 当前分配容量
     */
    private void limitEndingReleaseMachineDayCapacity(
            LhScheduleContext context, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> occupiedResults, List<LhScheduleResult> keptResults,
            LocalDate productionDate, List<LhShiftConfigVO> allShifts, int remainingTargetQty,
            Map<LhScheduleResult, Integer> capacityMap) {
        Map<LocalDate, List<LhShiftConfigVO>> dates = this.groupShiftsByWorkDate(allShifts);
        LocalDate nextDate = dates.keySet().stream().filter(date -> date.isAfter(productionDate))
                .min(LocalDate::compareTo).orElse(null);
        if (Objects.isNull(nextDate) || this.countDistinctPhysicalMachineCount(keptResults) <= 1) {
            return;
        }
        int nextCount = this.resolveContinuousProductionMachineCount(
                context, sourceSku, occupiedResults, nextDate, remainingTargetQty, true);
        List<LhScheduleResult> nextKept = this.selectMachinesToKeepForContinuationByDailyStandardCount(
                context, sourceSku, occupiedResults, nextCount);
        int checkDays = context.getScheduleConfig().getContinuousMouldOfflineCheckDays();
        int previousCount = this.resolveContinuationDayMinimumMachineCount(
                context, sourceSku, nextDate.minusDays(1), occupiedResults);
        boolean holdCanStartOrContinue = previousCount > nextCount || occupiedResults.stream()
                .anyMatch(result -> context.isContinuousStopHoldDate(result.getLhMachineCode(), nextDate.minusDays(1)));
        if (holdCanStartOrContinue && this.isContinuousStopHoldScenario(this.countDistinctPhysicalMachineCount(occupiedResults), nextCount,
                this.resolveContinuationAroundMaxMachineCount(context, sourceSku, occupiedResults, nextDate, checkDays, false),
                this.resolveContinuationAroundMaxMachineCount(context, sourceSku, occupiedResults, nextDate, checkDays, true))) {
            return;
        }
        Map<LhScheduleResult, Integer> candidate = new IdentityHashMap<>(keptResults.size());
        candidate.putAll(capacityMap);
        int futureCapacity = 0;
        List<LhScheduleResult> futureActive = new ArrayList<>(nextKept);
        for (Map.Entry<LocalDate, List<LhShiftConfigVO>> entry : dates.entrySet()) {
            if (!entry.getKey().isAfter(productionDate)) {
                continue;
            }
            int count = this.resolveContinuousProductionMachineCount(
                    context, sourceSku, futureActive, entry.getKey(), remainingTargetQty, true);
            futureActive = this.selectMachinesToKeepForContinuationByDailyStandardCount(context, sourceSku, futureActive, count);
            for (LhScheduleResult result : futureActive) {
                futureCapacity += this.resolveEndingWindowShiftCapacities(context, result, entry.getValue())
                        .values().stream().mapToInt(Integer::intValue).sum();
            }
        }
        for (LhScheduleResult result : keptResults) {
            if (nextKept.contains(result)) {
                continue;
            }
            Map<Integer, Integer> dayCapacities = this.resolveEndingWindowShiftCapacities(
                    context, result, dates.get(productionDate));
            // 按真实班次顺序取首个有效整班，结束点仍交由既有禁换模和释放边界规则核验。
            int firstShiftCapacity = dates.get(productionDate).stream()
                    .mapToInt(shift -> dayCapacities.getOrDefault(shift.getShiftIndex(), 0))
                    .filter(capacity -> capacity > 0).findFirst().orElse(0);
            candidate.put(result, Math.min(capacityMap.get(result), firstShiftCapacity));
        }
        if (this.sumCapacityForResults(candidate, keptResults) + futureCapacity >= remainingTargetQty) {
            capacityMap.putAll(candidate);
            log.info("续作余量收尾整班释放分配, factoryCode: {}, batchNo: {}, materialCode: {}, productStatus: {}, "
                            + "日期: {}, 后续保留机台: {}, 剩余目标: {}, 当前分配容量: {}, 后续产能: {}",
                    context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                    productionDate, this.joinMachineCodes(nextKept), remainingTargetQty,
                    this.sumCapacityForResults(candidate, keptResults), futureCapacity);
        }
    }

    /**
     * 严格目标量场景按末班回裁计划量。
     * <p>通用分配会按模数归整，收尾/仅补欠产不能因此超出业务目标量。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 班次列表
     * @param targetQty 目标量
     */
    private void capResultShiftQtyToTarget(LhScheduleContext context,
                                           LhScheduleResult result,
                                           List<LhShiftConfigVO> shifts,
                                           int targetQty) {
        int overQty = ShiftFieldUtil.resolveScheduledQty(result) - Math.max(0, targetQty);
        if (overQty <= 0 || CollectionUtils.isEmpty(shifts)) {
            return;
        }
        for (int index = shifts.size() - 1; index >= 0 && overQty > 0; index--) {
            LhShiftConfigVO shift = shifts.get(index);
            Integer shiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (shiftPlanQty == null || shiftPlanQty <= 0) {
                continue;
            }
            int trimQty = Math.min(overQty, shiftPlanQty);
            trimShiftPlanQty(result, shift.getShiftIndex(), shiftPlanQty - trimQty);
            overQty -= trimQty;
        }
        refreshResultSummary(context, result, shifts);
    }

    /**
     * 严格收尾多机台结果最终总量复核。
     * <p>按天降模过程中可能因下机机台补当前班导致结果仍超过收尾目标，
     * 此处从下机优先级最低的机台开始回裁，保证落库前同组总量不突破业务目标。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果
     * @param shifts 全窗口班次
     */
    private void capStrictEndingContinuationGroupToTarget(LhScheduleContext context,
                                                          SkuScheduleDTO sourceSku,
                                                          List<LhScheduleResult> skuResults,
                                                          List<LhShiftConfigVO> shifts) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(skuResults)
                || CollectionUtils.isEmpty(shifts) || !hasEndingResult(skuResults)) {
            return;
        }
        // 独立节点服务按真实余量一次分配；旧按机台末班回裁不得破坏已经确定的阶段排量。
        if (skuResults.stream().allMatch(context.getContinuationSurplusEndingAllocatedResults()::contains)) {
            return;
        }
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sourceSku)) {
            return;
        }
        // 先按当前最终量重算收尾补满允许超量，避免多机台补满新增量漏记或置零后残留登记影响收口
        this.recomputeEndingFillAllowedOverQty(context, sourceSku, skuResults);
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, true);
        if (!policy.isStrictUpperLimit()) {
            return;
        }
        int allowedOverQty = resolveEndingAllowedOverQty(context, skuResults);
        int targetQty = Math.max(0, sourceSku.resolveTargetScheduleQty()) + allowedOverQty;
        int totalPlanQty = skuResults.stream().mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
        int overQty = totalPlanQty - targetQty;
        if (overQty <= 0) {
            return;
        }
        List<LhScheduleResult> trimOrder = selectMachinesToRemoveForContinuation(
                context, sourceSku, skuResults, Collections.<LhScheduleResult>emptyList());
        for (LhScheduleResult result : trimOrder) {
            if (overQty <= 0) {
                break;
            }
            int currentQty = ShiftFieldUtil.resolveScheduledQty(result);
            if (currentQty <= 0) {
                continue;
            }
            int nextQty = Math.max(0, currentQty - overQty);
            capResultShiftQtyToTarget(context, result, shifts, nextQty);
            overQty -= currentQty - ShiftFieldUtil.resolveScheduledQty(result);
        }
        // 回裁后再次重算，确保允许超量与最终落库量一致
        this.recomputeEndingFillAllowedOverQty(context, sourceSku, skuResults);
        allowedOverQty = resolveEndingAllowedOverQty(context, skuResults);
        log.info("续作严格收尾最终收口, materialCode: {}, 目标量: {}, 收尾规则允许超量: {}, 原总量: {}, "
                        + "收口后总量: {}, 机台列表: {}",
                sourceSku.getMaterialCode(), targetQty, allowedOverQty, totalPlanQty,
                skuResults.stream().mapToInt(ShiftFieldUtil::resolveScheduledQty).sum(),
                joinMachineCodes(skuResults));
    }

    /**
     * 汇总同组结果的收尾规则允许超量。
     *
     * @param context 排程上下文
     * @param skuResults 同SKU续作结果
     * @return 允许超目标量
     */
    private int resolveEndingAllowedOverQty(LhScheduleContext context, List<LhScheduleResult> skuResults) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(skuResults)) {
            return 0;
        }
        int allowedOverQty = 0;
        for (LhScheduleResult result : skuResults) {
            allowedOverQty += resolveEndingAllowedOverQty(context, result);
        }
        return allowedOverQty;
    }

    /**
     * 解析单条结果的收尾规则允许超量。
     * <p>允许超量统一承接共用胎胚错峰后延和主销/常规收尾补满，后续严格收口与账本扣减共用同一口径。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return 允许超目标量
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
     * 对全部续作业务分组执行严格收尾目标复核。
     * <p>日标准产量修正既可能回裁，也可能补足剩余班次；收尾结果在每次修正后都必须重新收口，
     * 防止单机和多机场景突破按模数归整后的收尾目标。</p>
     *
     * @param context 排程上下文
     * @param sourceSkuMap 分组来源SKU
     * @param skuResultMap 分组续作结果
     * @param skuOrder 分组顺序
     * @param shifts 全窗口班次
     */
    private void capStrictEndingContinuationGroupsToTarget(
            LhScheduleContext context,
            Map<String, SkuScheduleDTO> sourceSkuMap,
            Map<String, List<LhScheduleResult>> skuResultMap,
            List<String> skuOrder,
            List<LhShiftConfigVO> shifts) {
        if (CollectionUtils.isEmpty(skuOrder)) {
            return;
        }
        for (String groupKey : skuOrder) {
            SkuScheduleDTO sourceSku = sourceSkuMap.get(groupKey);
            this.capStrictEndingContinuationGroupToTarget(
                    context, sourceSku, skuResultMap.get(groupKey), shifts);
        }
    }

    /**
     * 应用指定业务日的续作多机台降模结果。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param activeResults 当前仍在机结果
     * @param keptResults 当日保留结果
     * @param capacityMap 当日产能
     * @param demandQty 当日保障量
     * @param productionDate 业务日
     * @param dayShifts 当日班次
     * @param allShifts 全窗口班次
     * @param recoverable 保留机台是否满足后续追补需求
     * @param keepAllActiveMachinesForCurrentDay true-当前 T 日需维持全部在线续作机台
     * @param dailyStandardMachineCountDecision true-普通续作已按日标准量确定最终机台数
     * @param stopHoldResults 当日停产保机结果
     * @param reductionResults 本轮选机快照，只按生产和保机处置过滤，不重新选择
     * @param selection 本日角色及可选的整组余量分配
     */
    private void applyContinuationDayAllocation(LhScheduleContext context,
                                                SkuScheduleDTO sourceSku,
                                                List<LhScheduleResult> activeResults,
                                                List<LhScheduleResult> keptResults,
                                                Map<LhScheduleResult, Integer> capacityMap,
                                                int demandQty,
                                                int effectiveDemandQty,
                                                int remainingTargetQty,
                                                LocalDate productionDate,
                                                List<LhShiftConfigVO> dayShifts,
                                                List<LhShiftConfigVO> allShifts,
                                                boolean recoverable,
                                                boolean keepAllActiveMachinesForCurrentDay,
                                                boolean dailyStandardMachineCountDecision,
                                                List<LhScheduleResult> stopHoldResults,
                                                List<LhScheduleResult> reductionResults,
                                                ContinuationDayReduction selection) {
        boolean ending = hasEndingResult(activeResults);
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, ending);
        boolean fillKeptMachineCapacity = !ending
                && !policy.isStrictUpperLimit()
                && !CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap());
        // 先沿用既有分配得到当日额度，再在同SKU、同日内按后续保留/释放角色安排尾量。
        Map<LhScheduleResult, Integer> dayAllocationMap = new IdentityHashMap<>(keptResults.size());
        int unallocatedQty = Math.max(0, effectiveDemandQty);
        for (int resultIndex = 0; resultIndex < keptResults.size(); resultIndex++) {
            LhScheduleResult result = keptResults.get(resultIndex);
            int laterCapacity = keptResults.subList(resultIndex + 1, keptResults.size()).stream()
                    .mapToInt(later -> Math.max(0, capacityMap.getOrDefault(later, 0))).sum();
            int allocation = this.resolveKeptContinuationAllocation(
                    fillKeptMachineCapacity, keepAllActiveMachinesForCurrentDay,
                    effectiveDemandQty, unallocatedQty, capacityMap.getOrDefault(result, 0),
                    keptResults.size() - resultIndex, !fillKeptMachineCapacity && keptResults.size() > 1);
            // 不让均摊把后序机台装不下的额度留空，仍不超过当前机台真实产能。
            allocation = Math.max(allocation, Math.min(Math.max(0, capacityMap.getOrDefault(result, 0)),
                    Math.max(0, unallocatedQty - laterCapacity)));
            dayAllocationMap.put(result, allocation);
            unallocatedQty = Math.max(0, unallocatedQty - allocation);
        }
        int remainingDemandQty = Math.max(0, effectiveDemandQty);
        for (int resultIndex = 0; resultIndex < keptResults.size(); resultIndex++) {
            LhScheduleResult result = keptResults.get(resultIndex);
            // 前一日保机、当前日计划恢复时先解除保机硬占用，再按原续作机台直接恢复班次排产。
            context.markContinuousStopHoldMachineProductionResumed(result.getLhMachineCode());
            int machineCapacity = Math.max(0, capacityMap.getOrDefault(result, 0));
            // 班次量、胶囊上限和起止时间仍由现有重分配入口统一计算。
            int allocation = dayAllocationMap.get(result);
            if (selection.productionPlan != null) {
                this.applyReductionShiftPlan(context, result, dayShifts, selection);
                allocation = this.sumScheduledQtyByShifts(Collections.singletonList(result), dayShifts);
            } else {
                redistributeShiftQty(context, result, dayShifts, allocation);
            }
            remainingDemandQty = Math.max(0, remainingDemandQty - allocation);
            if (fillKeptMachineCapacity && effectiveDemandQty <= 0 && allocation > 0) {
                log.info("续作非收尾零dayN保留机台继续满产, 日期: {}, materialCode: {}, machineCode: {}, "
                                + "dayN需求量: {}, 当日生效目标量: {}, 机台真实有效产能: {}, 实际分配量: {}, "
                                + "硫化余量: {}, 是否收尾: {}, 原因: dayN只参与机台节奏决策，不截断非收尾实际排量",
                        productionDate, sourceSku.getMaterialCode(), result.getLhMachineCode(), demandQty,
                        effectiveDemandQty, machineCapacity, allocation, Math.max(0, sourceSku.getSurplusQty()),
                        ending);
            }
            log.info("续作多机台保留机台排量, materialCode: {}, 日期: {}, machineCode: {}, allocation: {}, "
                            + "machineCapacity: {}, 是否补满班产: {}, 是否T日全机台保护分配: {}, 当日生效目标量: {}, "
                            + "剩余窗口目标量: {}, 是否收尾: {}",
                    sourceSku.getMaterialCode(), productionDate, result.getLhMachineCode(), allocation,
                    machineCapacity, fillKeptMachineCapacity, keepAllActiveMachinesForCurrentDay,
                    effectiveDemandQty, remainingTargetQty, ending);
        }
        // 停产保机首日从早班开始，保留前置夜班原续作量；连续保机后续日清空夜、早、中三班。
        for (LhScheduleResult result : stopHoldResults) {
            if (selection.productionPlan != null) {
                this.applyReductionShiftPlan(context, result, dayShifts, selection);
            }
            List<LhShiftConfigVO> stopHoldShifts = this.registerContinuousStopHoldShifts(
                    context, result, productionDate, dayShifts);
            redistributeShiftQty(context, result, stopHoldShifts, 0);
            for (LhShiftConfigVO shift : stopHoldShifts) {
                ShiftFieldUtil.appendShiftAnalysis(
                        result, shift.getShiftIndex(),
                        ShiftFieldUtil.CONTINUOUS_STOP_HOLD_ANALYSIS);
            }
            this.logContinuousStopHoldShiftRange(
                    context, sourceSku, result, productionDate, dayShifts, stopHoldShifts);
            extendContinuousStopHoldOccupancyToWindowEnd(context, result, allShifts);
        }
        List<LhScheduleResult> occupiedResults = mergeContinuationOccupiedResults(
                activeResults, keptResults, stopHoldResults);
        // 日标准机台数已经满足时，实际班产或部分清洗形成的差额必须进入欠产账本，不能再用释放机台补量占机。
        List<LhScheduleResult> supplementResults = dailyStandardMachineCountDecision
                || (policy.isStrictUpperLimit() && remainingDemandQty <= 0)
                ? new ArrayList<LhScheduleResult>(0)
                : selectDaySupplementMachines(context, sourceSku, activeResults, occupiedResults);
        // 消费本日冻结的选机结果，豁免生产和保机只改变后续处置，不重新选机。
        List<LhScheduleResult> removedResults = reductionResults.stream()
                .filter(result -> !occupiedResults.contains(result)).collect(Collectors.toList());
        // 独立落库本次续作降模的Map目标、当前物理机台数和释放决策，避免只能从应用日志反推。
        this.appendContinuationReduceMapDecisionProcessLog(
                context, sourceSku, productionDate, activeResults, keptResults,
                stopHoldResults, supplementResults, removedResults,
                remainingTargetQty, policy.isStrictUpperLimit());
        // 真正释放候选已确定，保存清零前画像供余量收尾后的独立时间服务使用。
        // 先登记固定节点，普通降模入口按原机行去重，不再为同一机台建立第二个下机请求。
        selection.handoffs.values().stream().distinct().forEach(context.getTimedMachineOffRequests()::add);
        this.prepareTimedMachineOffRequests(context, sourceSku, activeResults, removedResults,
                allShifts, productionDate);
        if (!selection.completedCarrier.isEmpty()) {
            context.getTimedMachineOffRequests().stream()
                    .filter(request -> selection.completedCarrier.contains(request.getProfile().getOriginals().get(0)))
                    .forEach(request -> request.setReleasedOnCompletion(true));
        }
        Map<LhScheduleResult, Integer> firstPositiveShiftBeforeOfflineMap =
                new IdentityHashMap<LhScheduleResult, Integer>(removedResults.size());
        Map<LhScheduleResult, Integer> lastPositiveShiftBeforeOfflineMap =
                new IdentityHashMap<LhScheduleResult, Integer>(removedResults.size());
        for (LhScheduleResult result : removedResults) {
            firstPositiveShiftBeforeOfflineMap.put(result, resolveFirstPlannedShiftIndex(result));
            lastPositiveShiftBeforeOfflineMap.put(result, resolveLastPlannedShiftIndex(result));
        }
        // 登记真实续作降模机台及前物料 SKU，供 S4.6 使用最终运行态余量判断是否按时间下机。
        registerReducedContinuationMachineBeforeSku(context, sourceSku, removedResults);
        if (!CollectionUtils.isEmpty(removedResults)) {
            // 已按 dayN 节奏完成续作降模释放，后续补偿链路不能再把同物料释放机台补回。
            String reducedGroupKey = buildReducedContinuationKey(sourceSku);
            context.getReducedContinuationGroupKeySet().add(reducedGroupKey);
            // 记录该分组最后释放机台的业务日，补偿增机判断从该日起重新评估 dayN 节奏。
            context.registerReducedContinuationGroupLastReleaseDate(reducedGroupKey, productionDate);
            log.info("登记续作降模释放分组, materialCode: {}, 日期: {}, 下机机台: {}",
                    sourceSku.getMaterialCode(), productionDate, joinMachineCodes(removedResults));
        }
        for (LhScheduleResult result : supplementResults) {
            int machineCapacity = Math.max(0, capacityMap.getOrDefault(result, 0));
            int allocation = Math.min(remainingDemandQty, machineCapacity);
            redistributeShiftQty(context, result, dayShifts, allocation);
            if (allocation > 0) {
                clearContinuationShiftsAfterDate(context, result, allShifts, productionDate, false);
                LocalDate releaseWorkDate = resolveLastPlannedShiftWorkDate(result, allShifts);
                boolean nightFilled = applyNoMouldChangeNightFillBeforeRelease(
                        context, sourceSku, result, allShifts, false);
                if (nightFilled && Objects.nonNull(releaseWorkDate)) {
                    clearContinuationShiftsAfterDate(context, result, allShifts, releaseWorkDate, true);
                }
            } else {
                // 当日无需补量但释放点后紧接不可换模晚班时，非收尾且余量充足仍需补满晚班再释放。
                clearContinuationShiftsFromDate(context, result, allShifts, productionDate);
                LocalDate releaseWorkDate = resolveLastPlannedShiftWorkDate(result, allShifts);
                boolean nightFilled = applyNoMouldChangeNightFillBeforeRelease(
                        context, sourceSku, result, allShifts, false);
                if (nightFilled && Objects.nonNull(releaseWorkDate)) {
                    clearContinuationShiftsAfterDate(context, result, allShifts, releaseWorkDate, true);
                }
            }
            remainingDemandQty = Math.max(0, remainingDemandQty - allocation);
            log.info("续作多机台当日补量下机机台排量, materialCode: {}, 日期: {}, machineCode: {}, allocation: {}, "
                            + "machineCapacity: {}, 当日剩余需求: {}",
                    sourceSku.getMaterialCode(), productionDate, result.getLhMachineCode(), allocation,
                    machineCapacity, remainingDemandQty);
        }
        for (LhScheduleResult result : removedResults) {
            if (occupiedResults.contains(result) || supplementResults.contains(result)) {
                continue;
            }
            if (selection.productionPlan != null) {
                // 释放后续班次，恢复本日已按同组合法预算确定的边界夜班或末台生产段。
                this.clearContinuationShiftsFromDate(context, result, allShifts, productionDate);
                this.applyReductionShiftPlan(context, result, dayShifts, selection);
                log.info("续作日末降模前料分配, 批次={}, 物料={}, 状态={}, 机台={}, 业务日={}, 当日排量={}, 末台清量={}",
                        context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                        result.getLhMachineCode(), productionDate,
                        this.sumScheduledQtyByShifts(Collections.singletonList(result), dayShifts),
                        selection.completedCarrier.contains(result));
            } else if (dailyStandardMachineCountDecision) {
                // 先清空当前业务日及后续班次，再仅恢复中班后紧接的不可换模边界晚班；早班、中班必须真实释放。
                clearContinuationShiftsFromDate(context, result, allShifts, productionDate);
                LocalDate releaseWorkDate = resolveLastPlannedShiftWorkDate(result, allShifts);
                boolean nightFilled = applyNoMouldChangeNightFillBeforeRelease(
                        context, sourceSku, result, allShifts, false);
                if (nightFilled && Objects.nonNull(releaseWorkDate)) {
                    clearContinuationShiftsAfterDate(context, result, allShifts, releaseWorkDate, true);
                }
                log.info("续作日标准机台数释放, materialCode: {}, 日期: {}, machineCode: {}, "
                                + "是否保留不可换模边界晚班: {}, 原因: 实际产能差额进入既有欠产账本，不使用释放机台补回",
                        sourceSku.getMaterialCode(), productionDate, result.getLhMachineCode(), nightFilled);
            } else {
                redistributeShiftQty(context, result, dayShifts, 0);
                clearContinuationShiftsAfterDate(
                        context, result, allShifts, productionDate, !recoverable);
            }
            // 当前机台完成逐日降模后立即登记真实释放边界；后续仅保留独立的续作停机占机与 S4.5 对齐规则。
            completeContinuousMachineOfflineDecision(
                    context, sourceSku, result,
                    firstPositiveShiftBeforeOfflineMap.getOrDefault(result, -1),
                    lastPositiveShiftBeforeOfflineMap.getOrDefault(result, -1),
                    "续作逐日降模");
        }
        log.info("续作多机台降模结果, materialCode: {}, 日期: {}, 原始机台: {}, 保留机台: {}, 当日补量下机机台: {}, 下机机台: {}, 原始机台明细: {}, "
                        + "保留机台明细: {}, 下机机台明细: {}, 原因: dayN保障量={}，当日生效目标量={}，剩余窗口目标量={}，"
                        + "是否按日标准机台数决策={}，按优先续作机台前缀、未来计划关联SKU模具共用性、"
                        + "清洗计划、胶囊最大使用次数和机台编码排序",
                sourceSku.getMaterialCode(), productionDate, joinMachineCodes(activeResults), joinMachineCodes(keptResults),
                joinMachineCodes(supplementResults), joinMachineCodes(removedResults),
                formatContinuationMachineDetails(context, sourceSku, activeResults, capacityMap),
                formatContinuationMachineDetails(context, sourceSku, keptResults, capacityMap),
                formatContinuationMachineDetails(context, sourceSku, removedResults, capacityMap),
                demandQty, effectiveDemandQty, remainingTargetQty, dailyStandardMachineCountDecision);
    }

    /**
     * 按连续保机段登记当前业务日的实际停产班次。
     * <p>当前业务日前一日未保机时，本日是新保机段首日，仅登记早班、中班；
     * 前一日已保机时登记本日全部班次。</p>
     *
     * @param context 排程上下文
     * @param result 停产保机结果
     * @param productionDate 当前业务日
     * @param dayShifts 当前业务日班次
     * @return 本日实际停产保机班次
     */
    private List<LhShiftConfigVO> registerContinuousStopHoldShifts(LhScheduleContext context,
                                                                   LhScheduleResult result,
                                                                   LocalDate productionDate,
                                                                   List<LhShiftConfigVO> dayShifts) {
        if (Objects.isNull(context) || Objects.isNull(result) || Objects.isNull(productionDate)
                || CollectionUtils.isEmpty(dayShifts)) {
            return Collections.emptyList();
        }
        boolean consecutiveHold = context.isContinuousStopHoldDate(
                result.getLhMachineCode(), productionDate.minusDays(1));
        List<LhShiftConfigVO> stopHoldShifts = dayShifts.stream()
                .filter(Objects::nonNull)
                .filter(shift -> consecutiveHold || !shift.isNightShift())
                .collect(Collectors.toList());
        context.registerContinuousStopHoldShifts(
                result.getLhMachineCode(), productionDate,
                stopHoldShifts.stream().map(LhShiftConfigVO::getShiftIndex).collect(Collectors.toList()));
        return stopHoldShifts;
    }

    /**
     * 记录停产保机真实班次和时间范围，供结果、资源占用及首夜产量对账。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param result 停产保机结果
     * @param productionDate 当前业务日
     * @param dayShifts 当前业务日全部班次
     * @param stopHoldShifts 实际停产保机班次
     */
    private void logContinuousStopHoldShiftRange(LhScheduleContext context,
                                                 SkuScheduleDTO sourceSku,
                                                 LhScheduleResult result,
                                                 LocalDate productionDate,
                                                 List<LhShiftConfigVO> dayShifts,
                                                 List<LhShiftConfigVO> stopHoldShifts) {
        if (CollectionUtils.isEmpty(stopHoldShifts)) {
            return;
        }
        int previousNightQty = dayShifts.stream()
                .filter(Objects::nonNull)
                .filter(LhShiftConfigVO::isNightShift)
                .filter(shift -> !stopHoldShifts.contains(shift))
                .mapToInt(shift -> {
                    Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                    return Objects.isNull(planQty) ? 0 : Math.max(0, planQty);
                })
                .sum();
        LhShiftConfigVO firstShift = stopHoldShifts.get(0);
        LhShiftConfigVO lastShift = stopHoldShifts.get(stopHoldShifts.size() - 1);
        String detail = String.format("factoryCode=%s, batchNo=%s, materialCode=%s, productStatus=%s, "
                        + "machineCode=%s, productionDate=%s, 停产首班=%s, 停产末班=%s, "
                        + "停产开始=%s, 停产结束=%s, 前置夜班计划量=%s",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                sourceSku.getProductStatus(), result.getLhMachineCode(), productionDate,
                firstShift.getShiftIndex(), lastShift.getShiftIndex(), firstShift.getShiftStartDateTime(),
                lastShift.getShiftEndDateTime(), previousNightQty);
        log.info("续作停产保机班次范围, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "续作停产保机班次范围", detail);
    }

    /**
     * 落库续作降模统一Map判断过程日志。
     * <p>机台数和机台编码均按物理机台口径统计，单控L/R合并为一台。Map结果缺失时目标数记录为“-”
     * 并明确标识“保持当前”，不得把缺失误当成目标0。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param productionDate 当前判断自然日
     * @param activeResults 判断前当前有效续作机台
     * @param keptResults 本日生产保留机台
     * @param stopHoldResults 本日停产保机机台
     * @param supplementResults 本日补量后下机机台
     * @param removedResults 本次选中的释放机台
     * @param remainingTargetQty 当前严格目标剩余量
     * @param strictUpperLimit 是否按严格目标量控制
     */
    private void appendContinuationReduceMapDecisionProcessLog(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            LocalDate productionDate,
            List<LhScheduleResult> activeResults,
            List<LhScheduleResult> keptResults,
            List<LhScheduleResult> stopHoldResults,
            List<LhScheduleResult> supplementResults,
            List<LhScheduleResult> removedResults,
            int remainingTargetQty,
            boolean strictUpperLimit) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(productionDate)) {
            return;
        }
        int currentPhysicalMachineCount = this.countDistinctPhysicalMachineCount(activeResults);
        boolean mapResultPresent = this.lhDailyMouldCalcService.hasRequiredMachineCount(
                context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate);
        Integer targetTotalMachineCount = mapResultPresent
                ? this.lhDailyMouldCalcService.getRequiredMachineCount(
                        context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), productionDate)
                : null;
        int requiredReleaseMachineCount = mapResultPresent
                ? Math.max(0, currentPhysicalMachineCount - Math.max(0, targetTotalMachineCount))
                : 0;
        int selectedReleaseMachineCount = this.countDistinctPhysicalMachineCount(removedResults);
        boolean strictTargetReleaseProtected = mapResultPresent
                && this.shouldProtectStrictTargetFromFullRelease(
                Math.max(0, targetTotalMachineCount), remainingTargetQty,
                strictUpperLimit, currentPhysicalMachineCount);
        List<LhScheduleResult> stableTargetContinuationResults = this.resolveStableTargetContinuationResults(
                context, sourceSku, activeResults, productionDate, strictUpperLimit);
        int stableTargetContinuationMachineCount = this.countDistinctPhysicalMachineCount(stableTargetContinuationResults);
        String releaseDecision = this.resolveContinuationReduceMapReleaseDecision(
                mapResultPresent, requiredReleaseMachineCount, selectedReleaseMachineCount);
        if (stableTargetContinuationMachineCount > 0) {
            requiredReleaseMachineCount = Math.max(0, currentPhysicalMachineCount
                    - Math.max(targetTotalMachineCount, stableTargetContinuationMachineCount));
            LocalDate firstProductionDate = context.getScheduleDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            releaseDecision = productionDate.equals(firstProductionDate)
                    ? "T-1与T月计划机台数持平，保留MES原续作机台"
                    : "相邻日月计划机台数持平，承接前日有效生产续作机台";
        }
        Set<String> previousAlternateReleaseMachineCodeSet =
                this.retainCurrentPreviousAlternateReleaseMachineCodes(
                        this.resolvePreviousAlternateReleaseMachineCodeSet(context, sourceSku), activeResults);

        LocalDate previousDate = productionDate.minusDays(1);
        Integer previousTargetMachineCount = this.lhDailyMouldCalcService.hasRequiredMachineCount(
                context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), previousDate)
                ? this.lhDailyMouldCalcService.getRequiredMachineCount(
                        context, sourceSku.getMaterialCode(), sourceSku.getProductStatus(), previousDate) : null;
        String detail = new StringBuilder(512)
                .append("factoryCode=").append(context.getFactoryCode())
                .append(", batchNo=").append(context.getBatchNo())
                .append(", materialCode=").append(sourceSku.getMaterialCode())
                .append(", productStatus=").append(sourceSku.getProductStatus())
                .append(", productionDate=").append(productionDate)
                .append(", mapResultPresent=").append(mapResultPresent)
                .append(", targetTotalMachineCount=")
                .append(PriorityTraceLogHelper.safeText(targetTotalMachineCount))
                .append(", currentPhysicalMachineCount=").append(currentPhysicalMachineCount)
                .append(", requiredReleaseMachineCount=").append(requiredReleaseMachineCount)
                .append(", keptPhysicalMachines=").append(this.joinPhysicalMachineCodes(keptResults))
                .append(", stopHoldPhysicalMachines=").append(this.joinPhysicalMachineCodes(stopHoldResults))
                .append(", supplementPhysicalMachines=").append(this.joinPhysicalMachineCodes(supplementResults))
                .append(", previousAlternateReleasePhysicalMachines=")
                .append(CollectionUtils.isEmpty(previousAlternateReleaseMachineCodeSet)
                        ? "-" : StringUtils.join(previousAlternateReleaseMachineCodeSet, ","))
                .append(", selectedReleaseMachineCount=").append(selectedReleaseMachineCount)
                .append(", selectedReleasePhysicalMachines=").append(this.joinPhysicalMachineCodes(removedResults))
                .append(", strictTargetRemainingQty=").append(Math.max(0, remainingTargetQty))
                .append(", strictUpperLimit=").append(strictUpperLimit)
                .append(", strictTargetReleaseProtected=").append(strictTargetReleaseProtected)
                .append(", previousTargetMachineCount=").append(PriorityTraceLogHelper.safeText(previousTargetMachineCount))
                .append(", stableTargetContinuationMachineCount=").append(stableTargetContinuationMachineCount)
                .append(", stableTargetContinuationMachines=").append(this.joinPhysicalMachineCodes(stableTargetContinuationResults))
                .append(", releaseDecision=").append(releaseDecision)
                .toString();
        log.info("{}, {}", CONTINUATION_REDUCE_MAP_LOG_TITLE, detail);
        PriorityTraceLogHelper.appendProcessLog(context, CONTINUATION_REDUCE_MAP_LOG_TITLE, detail);
    }

    /**
     * 解析续作降模Map释放决策文本。
     *
     * @param mapResultPresent Map完整维度是否存在
     * @param requiredReleaseMachineCount 按Map目标需要释放的物理机台数
     * @param selectedReleaseMachineCount 本次实际选中的释放物理机台数
     * @return 释放决策文本
     */
    private String resolveContinuationReduceMapReleaseDecision(boolean mapResultPresent,
                                                               int requiredReleaseMachineCount,
                                                               int selectedReleaseMachineCount) {
        if (!mapResultPresent) {
            return "Map结果缺失，保持当前物理机台";
        }
        if (requiredReleaseMachineCount <= 0) {
            return "当前物理机台未超过Map目标，无需释放";
        }
        if (selectedReleaseMachineCount <= 0) {
            return "Map目标要求释放，但受现有业务约束暂不释放";
        }
        if (selectedReleaseMachineCount < requiredReleaseMachineCount) {
            return "按Map目标部分释放";
        }
        return "按Map目标释放";
    }

    /**
     * 选择当天补量后下机的机台。
     * <p>补量机台按续作保留优先级选择保留机台之后的下一批，确保当天补量仍优先使用胶囊次数更高的机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU，用于排除当前 SKU 并过滤未来有计划的其他关联 SKU
     * @param activeResults 当前仍在机结果
     * @param keptResults 后续保留结果
     * @return 当天补量下机机台
     */
    private List<LhScheduleResult> selectDaySupplementMachines(LhScheduleContext context,
                                                               SkuScheduleDTO sourceSku,
                                                               List<LhScheduleResult> activeResults,
                                                               List<LhScheduleResult> keptResults) {
        List<LhScheduleResult> supplementResults = new ArrayList<LhScheduleResult>(activeResults.size());
        List<LhScheduleResult> sortedResults = new ArrayList<LhScheduleResult>(activeResults);
        sortedResults.sort(buildContinuationReduceKeepComparator(context, sourceSku));
        for (LhScheduleResult result : sortedResults) {
            if (!keptResults.contains(result)) {
                supplementResults.add(result);
            }
        }
        return supplementResults;
    }

    /**
     * 清空结果从指定业务日起后的全部班次计划量。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 全窗口班次
     * @param productionDate 起始业务日
     */
    private void clearContinuationShiftsFromDate(LhScheduleContext context,
                                                 LhScheduleResult result,
                                                 List<LhShiftConfigVO> shifts,
                                                 LocalDate productionDate) {
        List<LhShiftConfigVO> shiftsToClear = new ArrayList<LhShiftConfigVO>(4);
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            LocalDate shiftDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            if (!shiftDate.isBefore(productionDate)) {
                shiftsToClear.add(shift);
            }
        }
        clearShiftPlanQty(result, shiftsToClear);
        refreshResultSummary(context, result, shifts);
    }

    /**
     * 清空结果在指定业务日之后的全部班次计划量。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 全窗口班次
     * @param productionDate 当前业务日
     * @param keepBoundaryNightShift 是否保留当前中班后的不可换模晚班
     */
    private void clearContinuationShiftsAfterDate(LhScheduleContext context,
                                                  LhScheduleResult result,
                                                  List<LhShiftConfigVO> shifts,
                                                  LocalDate productionDate,
                                                  boolean keepBoundaryNightShift) {
        List<LhShiftConfigVO> shiftsToClear = new ArrayList<LhShiftConfigVO>(4);
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            LocalDate shiftDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            if (shiftDate.isAfter(productionDate)) {
                if (keepBoundaryNightShift
                        && isBoundaryNoMouldChangeNightShiftToKeep(
                                context, result, shifts, shift, productionDate)) {
                    continue;
                }
                shiftsToClear.add(shift);
            }
        }
        clearShiftPlanQty(result, shiftsToClear);
        refreshResultSummary(context, result, shifts);
    }

    /**
     * 判断跨业务日夜班是否为当前业务日中班后需要保留的不可换模续作班。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 全窗口班次
     * @param shift 待清理班次
     * @param productionDate 当前业务日
     * @return true-需要保留；false-可按后续业务日清理
     */
    private boolean isBoundaryNoMouldChangeNightShiftToKeep(LhScheduleContext context,
                                                            LhScheduleResult result,
                                                            List<LhShiftConfigVO> shifts,
                                                            LhShiftConfigVO shift,
                                                            LocalDate productionDate) {
        if (Objects.isNull(context) || Objects.isNull(result) || CollectionUtils.isEmpty(shifts)
                || Objects.isNull(shift) || Objects.isNull(shift.getShiftStartDateTime())
                || Objects.isNull(shift.getShiftIndex())
                || !shift.isNightShift()
                || !LhScheduleTimeUtil.isNoMouldChangeTime(context, shift.getShiftStartDateTime())
                || resolveShiftPlanQty(result, shift.getShiftIndex()) <= 0) {
            return false;
        }
        LhShiftConfigVO previousShift = findShiftByIndex(shifts, shift.getShiftIndex() - 1);
        if (Objects.isNull(previousShift) || Objects.isNull(previousShift.getWorkDate())
                || !StringUtils.equals(ShiftEnum.AFTERNOON_SHIFT.getCode(), previousShift.getShiftType())) {
            return false;
        }
        LocalDate previousShiftDate = previousShift.getWorkDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        return previousShiftDate.isEqual(productionDate);
    }

    /**
     * 续作机台准备下机前，处理中班结束后紧接不可换模晚班的补班。
     * <p>中班结束后如果直接释放机台，后续SKU在晚班无法换模开产，当前SKU已在机可继续无换模生产；
     * 收尾场景仍优先遵守目标量上限，只允许在剩余收尾目标量范围内补晚班。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param result 准备释放的续作结果
     * @param shifts 全窗口班次
     * @param strictEnding 是否严格收尾
     * @return true-已保留或补充晚班；false-未命中规则
     */
    private boolean applyNoMouldChangeNightFillBeforeRelease(LhScheduleContext context,
                                                             SkuScheduleDTO sourceSku,
                                                             LhScheduleResult result,
                                                             List<LhShiftConfigVO> shifts,
                                                             boolean strictEnding) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(result)
                || CollectionUtils.isEmpty(shifts)) {
            return false;
        }
        int lastShiftIndex = resolveLastPlannedShiftIndex(result);
        if (lastShiftIndex <= 0) {
            return false;
        }
        LhShiftConfigVO currentShift = findShiftByIndex(shifts, lastShiftIndex);
        LhShiftConfigVO nextShift = findShiftByIndex(shifts, lastShiftIndex + 1);
        if (!isAfternoonToNoMouldChangeNightShift(context, currentShift, nextShift)) {
            return false;
        }
        if (isMachineShiftOccupiedByOtherSku(context, sourceSku, result, nextShift)) {
            log.info("续作中班下机晚班补满跳过, materialCode: {}, machineCode: {}, nightShift: {}, 原因: 下一晚班已被其他SKU占用",
                    sourceSku.getMaterialCode(), result.getLhMachineCode(), nextShift.getShiftIndex());
            return false;
        }
        int currentShiftBeforeQty = resolveShiftPlanQty(result, currentShift.getShiftIndex());
        int currentShiftAvailableQty = Math.max(0,
                calculateResultShiftCapacity(context, result, currentShift) - currentShiftBeforeQty);
        int nightShiftBeforeQty = resolveShiftPlanQty(result, nextShift.getShiftIndex());
        int nightShiftAvailableQty = Math.max(0,
                calculateResultShiftCapacity(context, result, nextShift) - nightShiftBeforeQty);
        int fillLimitQty = strictEnding
                ? resolveRemainingEndingQtyForContinuationGroup(context, sourceSku)
                : Math.min(currentShiftAvailableQty + nightShiftAvailableQty,
                        resolveRemainingSurplusQtyForContinuationGroup(context, sourceSku));
        int remainingFillLimitQty = Math.max(0, fillLimitQty);
        // 晚班不可换模释放前，当前中班仍可生产的产能先补满，再保留下一晚班续作。
        int currentShiftFillQty = Math.min(currentShiftAvailableQty, remainingFillLimitQty);
        if (currentShiftFillQty > 0) {
            // 当前班补量属于正式新增产量，换胶囊扣减后的差额继续留在补量池供下一晚班承接。
            currentShiftFillQty = capsuleReplacementRuleService.resolveActualPlanQty(
                    context, result, currentShift, currentShiftFillQty,
                    currentShiftBeforeQty + currentShiftAvailableQty,
                    currentShift.getShiftStartDateTime(),
                    "续作中班下机前补量");
            Date currentShiftStartTime = ShiftFieldUtil.getShiftStartTime(result, currentShift.getShiftIndex());
            setShiftPlanQty(result, currentShift.getShiftIndex(), currentShiftBeforeQty + currentShiftFillQty,
                    Objects.isNull(currentShiftStartTime) ? currentShift.getShiftStartDateTime() : currentShiftStartTime,
                    currentShift.getShiftEndDateTime());
            remainingFillLimitQty = Math.max(0, remainingFillLimitQty - currentShiftFillQty);
        }
        int fillQty = Math.min(nightShiftAvailableQty, remainingFillLimitQty);
        if (fillQty <= 0 && currentShiftFillQty <= 0) {
            return nightShiftBeforeQty > 0 || currentShiftBeforeQty > 0;
        }
        if (fillQty > 0) {
            // 下一晚班补量在写结果和扣减补量池之前统一执行换胶囊规则，避免损失量被直接消费。
            fillQty = capsuleReplacementRuleService.resolveActualPlanQty(
                    context, result, nextShift, fillQty,
                    nightShiftBeforeQty + nightShiftAvailableQty,
                    nextShift.getShiftStartDateTime(),
                    "续作不可换模晚班补量");
            Date nightShiftEndTime = nightShiftBeforeQty + fillQty >= calculateResultShiftCapacity(context, result, nextShift)
                    ? nextShift.getShiftEndDateTime() : null;
            setShiftPlanQty(result, nextShift.getShiftIndex(), nightShiftBeforeQty + fillQty,
                    nextShift.getShiftStartDateTime(), nightShiftEndTime);
        }
        refreshResultSummary(context, result, shifts);
        syncMachineEstimatedEndTime(context, result);
        log.info("续作中班下机晚班补满命中, materialCode: {}, machineCode: {}, 当前班次: {}, 晚班班次: {}, "
                        + "当前班次补前: {}, 当前班次补后: {}, 晚班补前: {}, 晚班补后: {}, "
                        + "补满数量: {}, 是否严格收尾: {}, 原因: 晚班不可换模且当前SKU可无换模续作",
                sourceSku.getMaterialCode(), result.getLhMachineCode(), lastShiftIndex, nextShift.getShiftIndex(),
                currentShiftBeforeQty, currentShiftBeforeQty + currentShiftFillQty,
                nightShiftBeforeQty, nightShiftBeforeQty + fillQty, currentShiftFillQty + fillQty, strictEnding);
        return true;
    }

    /**
     * 解析结果当前最后有量班次所属业务日。
     *
     * @param result 排程结果
     * @param shifts 全窗口班次
     * @return 最后有量班次业务日，无法解析时返回 null
     */
    private LocalDate resolveLastPlannedShiftWorkDate(LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        int lastShiftIndex = resolveLastPlannedShiftIndex(result);
        LhShiftConfigVO lastShift = findShiftByIndex(shifts, lastShiftIndex);
        if (Objects.isNull(lastShift) || Objects.isNull(lastShift.getWorkDate())) {
            return null;
        }
        return lastShift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 判断当前班次是否为中班且下一班次为不可换模晚班。
     *
     * @param context 排程上下文
     * @param currentShift 当前最后有量班次
     * @param nextShift 下一班次
     * @return true-中班后紧接不可换模晚班
     */
    private boolean isAfternoonToNoMouldChangeNightShift(LhScheduleContext context,
                                                         LhShiftConfigVO currentShift,
                                                         LhShiftConfigVO nextShift) {
        return context != null
                && currentShift != null
                && nextShift != null
                && nextShift.getShiftStartDateTime() != null
                && StringUtils.equals(ShiftEnum.AFTERNOON_SHIFT.getCode(), currentShift.getShiftType())
                && nextShift.isNightShift()
                && !nextShift.isAllowMouldChange()
                && LhScheduleTimeUtil.isNoMouldChangeTime(context, nextShift.getShiftStartDateTime());
    }

    /**
     * 计算续作共享账本组剩余收尾目标量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return 剩余可补量
     */
    private int resolveRemainingEndingQtyForContinuationGroup(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        // 共用胎胚收尾只按硫化余量，不按胎胚库存
        int endingDemandQty;
        if (getTargetScheduleQtyResolver().isEmbryoStockEnding(context, sourceSku)) {
            endingDemandQty = Math.max(0, sourceSku.getEmbryoStock());
        } else if (getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sourceSku)) {
            endingDemandQty = Math.max(0, sourceSku.getSurplusQty());
        } else {
            endingDemandQty = Math.max(Math.max(0, sourceSku.getSurplusQty()), Math.max(0, sourceSku.getEmbryoStock()));
        }
        int scheduledQty = resolveEffectiveContinuousPhaseScheduledQty(context, buildContinuationGroupKey(sourceSku));
        return Math.max(0, endingDemandQty - scheduledQty);
    }

    /**
     * 计算非收尾续作晚班补满可用硫化余量。
     * <p>降模下机晚班补满只延后释放机台，不允许突破当前 SKU 硫化余量。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return 剩余可补量
     */
    private int resolveRemainingSurplusQtyForContinuationGroup(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)) {
            return 0;
        }
        int surplusQty = Math.max(0, sourceSku.getSurplusQty());
        int scheduledQty = resolveEffectiveContinuousPhaseScheduledQty(context, buildContinuationGroupKey(sourceSku));
        return Math.max(0, surplusQty - scheduledQty);
    }

    /**
     * 将续作补满后的完工时间同步到运行态机台。
     *
     * @param context 排程上下文
     * @param result 排程结果
     */
    private void syncMachineEstimatedEndTime(LhScheduleContext context, LhScheduleResult result) {
        if (Objects.isNull(context) || Objects.isNull(result) || StringUtils.isEmpty(result.getLhMachineCode())
                || CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        if (Objects.isNull(machine)) {
            return;
        }
        // 同步最终机台占用与相关班次缓存，不释放已经由后料接管的模具。
        ResultShiftTimeUtil.refreshMachine(context, result);
    }

    /**
     * 判断准备补晚班的机台班次是否已被其他SKU占用。
     *
     * @param context 排程上下文
     * @param sourceSku 当前SKU
     * @param currentResult 当前结果
     * @param targetShift 目标晚班
     * @return true-其他SKU已占用
     */
    private boolean isMachineShiftOccupiedByOtherSku(LhScheduleContext context,
                                                     SkuScheduleDTO sourceSku,
                                                     LhScheduleResult currentResult,
                                                     LhShiftConfigVO targetShift) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(currentResult)
                || Objects.isNull(targetShift)
                || StringUtils.isEmpty(currentResult.getLhMachineCode())
                || Objects.isNull(targetShift.getShiftIndex())) {
            return false;
        }
        // machineAssignmentMap 是机台维度的实时占用视图，续作降模、错峰后延和换活字块都会基于它判断机台是否可用。
        if (!CollectionUtils.isEmpty(context.getMachineAssignmentMap())
                && isMachineResultListShiftOccupiedByOtherSku(
                context.getMachineAssignmentMap().get(currentResult.getLhMachineCode()),
                sourceSku, currentResult, targetShift)) {
            return true;
        }
        // scheduleResultList 仍作为全局结果视图兜住未同步到机台视图的本轮结果，避免同班次重复占用。
        return isMachineResultListShiftOccupiedByOtherSku(
                context.getScheduleResultList(), sourceSku, currentResult, targetShift);
    }

    /**
     * 判断结果集合内目标班次是否已有其他SKU占用当前机台。
     *
     * @param resultList 结果集合
     * @param sourceSku 当前SKU
     * @param currentResult 当前结果
     * @param targetShift 目标班次
     * @return true-其他SKU已占用
     */
    private boolean isMachineResultListShiftOccupiedByOtherSku(List<LhScheduleResult> resultList,
                                                               SkuScheduleDTO sourceSku,
                                                               LhScheduleResult currentResult,
                                                               LhShiftConfigVO targetShift) {
        if (CollectionUtils.isEmpty(resultList)) {
            return false;
        }
        for (LhScheduleResult result : resultList) {
            if (Objects.isNull(result) || result == currentResult
                    || !StringUtils.equals(currentResult.getLhMachineCode(), result.getLhMachineCode())) {
                continue;
            }
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, targetShift.getShiftIndex());
            if (Objects.isNull(planQty) || planQty <= 0) {
                continue;
            }
            if (!StringUtils.equals(sourceSku.getMaterialCode(), result.getMaterialCode())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 汇总指定班次集合内的计划量。
     *
     * @param results 结果列表
     * @param shifts 班次列表
     * @return 班次计划量合计
     */
    private int sumScheduledQtyByShifts(List<LhScheduleResult> results, List<LhShiftConfigVO> shifts) {
        if (CollectionUtils.isEmpty(results) || CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        int totalQty = 0;
        for (LhScheduleResult result : results) {
            for (LhShiftConfigVO shift : shifts) {
                Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                if (planQty != null && planQty > 0) {
                    totalQty += planQty;
                }
            }
        }
        return totalQty;
    }

    /**
     * 尝试归集续作同SKU同班次尾量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param shifts 班次列表
     * @param endingShiftIndex 收尾班次索引
     * @param results 同班次收尾结果
     * @return true-已归集
     */
    private boolean tryAggregateContinuousSameShiftEnding(LhScheduleContext context,
                                                          SkuScheduleDTO sourceSku,
                                                          List<LhShiftConfigVO> shifts,
                                                          int endingShiftIndex,
                                                          List<LhScheduleResult> results) {
        LhShiftConfigVO endingShift = findShiftByIndex(shifts, endingShiftIndex);
        if (endingShift == null) {
            return false;
        }
        List<LhScheduleResult> sortedResults = new ArrayList<LhScheduleResult>(results);
        sortedResults.sort(buildContinuationKeepComparator(context));
        int totalShiftQty = sumScheduledQtyByShifts(results, Collections.singletonList(endingShift));
        if (totalShiftQty <= 0) {
            return false;
        }
        log.info("续作同SKU同班次尾量归集判断, materialCode: {}, 收尾班次: {}, 归集排序: {}, 同班次总量: {}",
                sourceSku != null ? sourceSku.getMaterialCode() : null,
                endingShiftIndex, joinMachineCodes(sortedResults), totalShiftQty);

        int remainingQty = totalShiftQty;
        boolean changed = false;
        for (int index = 0; index < sortedResults.size(); index++) {
            LhScheduleResult result = sortedResults.get(index);
            int existingQty = resolveShiftPlanQty(result, endingShiftIndex);
            int allocatableQty = resolveSameShiftEndingAllocatableQty(context, result, endingShift);
            int targetQty;
            if (index == sortedResults.size() - 1) {
                targetQty = remainingQty;
            } else {
                targetQty = Math.min(remainingQty, allocatableQty);
            }
            if (targetQty != existingQty) {
                changed = true;
            }
            if (targetQty > 0) {
                setShiftPlanQty(result, endingShiftIndex, targetQty,
                        endingShift.getShiftStartDateTime(), endingShift.getShiftEndDateTime());
            } else {
                setShiftPlanQty(result, endingShiftIndex, 0, null, null);
            }
            refreshResultSummary(context, result, shifts);
            remainingQty -= targetQty;
        }
        log.info("续作同SKU同班次尾量归集完成, materialCode: {}, 收尾班次: {}, 归集结果: {}, 同班次总量: {}",
                sourceSku != null ? sourceSku.getMaterialCode() : null,
                endingShiftIndex, joinMachineCodes(sortedResults), totalShiftQty);
        return changed;
    }

    /**
     * 按班次序号查找排程窗口班次。
     *
     * @param shifts 班次列表
     * @param shiftIndex 班次序号
     * @return 班次配置，未找到返回null
     */
    private LhShiftConfigVO findShiftByIndex(List<LhShiftConfigVO> shifts, int shiftIndex) {
        if (CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (shift != null && shift.getShiftIndex() == shiftIndex) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 解析结果行最后一个有计划量的班次序号。
     *
     * @param result 排程结果
     * @return 最后有量班次序号，未找到返回-1
     */
    private int resolveLastPlannedShiftIndex(LhScheduleResult result) {
        if (result == null) {
            return -1;
        }
        for (int shiftIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex >= 1; shiftIndex--) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            if (planQty != null && planQty > 0) {
                return shiftIndex;
            }
        }
        return -1;
    }

    /**
     * 解析结果在指定班次的当前计划量。
     *
     * @param result 排程结果
     * @param shiftIndex 班次序号
     * @return 当前计划量
     */
    private int resolveShiftPlanQty(LhScheduleResult result, int shiftIndex) {
        Integer shiftQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
        return shiftQty != null ? shiftQty : 0;
    }

    /**
     * 解析同班次尾量归集时单台机台可承接的最大计划量。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shift 收尾班次
     * @return 可承接计划量
     */
    private int resolveSameShiftEndingAllocatableQty(LhScheduleContext context,
                                                     LhScheduleResult result,
                                                     LhShiftConfigVO shift) {
        int existingQty = resolveShiftPlanQty(result, shift.getShiftIndex());
        int shiftCapacity = calculateResultShiftCapacity(context, result, shift);
        return Math.max(existingQty, shiftCapacity);
    }

    /**
     * 从同优先级候选SKU中选择首个SKU。
     * <p>续作候选顺序已在上游按月度计划和结构优先级排好，此处不因收尾状态插队。</p>
     *
     * @param context 排程上下文
     * @param candidates 候选SKU
     * @return 首选SKU；候选为空时返回 null
     */
    private SkuScheduleDTO selectPreferredSkuFromCandidates(LhScheduleContext context,
                                                            List<SkuScheduleDTO> candidates) {
        if (CollectionUtils.isEmpty(candidates)) {
            return null;
        }
        return candidates.get(0);
    }

    /**
     * 解析定点机台挤量的切换开始时间。
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param currentSku 当前续作SKU
     * @param shifts 排程窗口班次
     * @return 切换开始时间，未触发挤量返回null
     */
    private Date tryReserveSpecifySqueezeSwitchStartTime(LhScheduleContext context,
                                                         MachineScheduleDTO machine,
                                                         SkuScheduleDTO currentSku,
                                                         List<LhShiftConfigVO> shifts) {
        if (context == null || machine == null || currentSku == null || CollectionUtils.isEmpty(shifts)
                || StringUtils.isEmpty(machine.getMachineCode())
                || StringUtils.isEmpty(currentSku.getMaterialCode())) {
            return null;
        }
        String machineCode = machine.getMachineCode();
        if (LhSpecifyMachineUtil.isLimitSpecifyMachine(context, machineCode, currentSku.getMaterialCode())) {
            return null;
        }
        SkuScheduleDTO specifySku = selectLimitSpecifySkuByMachine(context, machine);
        if (specifySku == null) {
            return null;
        }
        Date firstLastWorkDayShiftStartTime = resolveFirstLastWorkDayShiftStartTime(shifts);
        if (firstLastWorkDayShiftStartTime == null) {
            log.debug("定点机台挤量跳过, machineCode: {}, materialCode: {}, 原因: 最后业务日无可排班次",
                    machineCode, specifySku.getMaterialCode());
            return null;
        }
        int switchHours = isTypeBlockCandidate(context, machine, specifySku)
                ? LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context)
                : LhScheduleTimeUtil.getMouldChangeTotalHours(context);
        Date switchStartTime = LhScheduleTimeUtil.addHours(firstLastWorkDayShiftStartTime, -switchHours);
        switchStartTime = resolveLatestAllowedSwitchStartTime(context, switchStartTime);
        List<LhShiftConfigVO> retainedShifts = filterShiftsBeforeSwitchStart(shifts, switchStartTime);
        if (CollectionUtils.isEmpty(retainedShifts)) {
            log.debug("定点机台挤量跳过, machineCode: {}, materialCode: {}, 原因: 当前SKU无可保留班次",
                    machineCode, specifySku.getMaterialCode());
            return null;
        }
        if (!canScheduleSpecifySkuOnMachine(context, machine, specifySku, shifts, switchStartTime)) {
            log.info("定点机台挤量跳过, machineCode: {}, materialCode: {}, 原因: 定点物料无法在预留机台正常排产",
                    machineCode, specifySku.getMaterialCode());
            return null;
        }
        reserveSpecifySqueeze(context, machineCode, specifySku.getMaterialCode(), switchStartTime);
        return switchStartTime;
    }

    /**
     * 回写定点机台挤量预留信息。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param materialCode 预留物料编码
     * @param switchStartTime 预留切换开始时间
     */
    private void reserveSpecifySqueeze(LhScheduleContext context,
                                       String machineCode,
                                       String materialCode,
                                       Date switchStartTime) {
        if (context == null || StringUtils.isEmpty(machineCode)
                || StringUtils.isEmpty(materialCode) || switchStartTime == null) {
            return;
        }
        context.getSpecifyMachineReservedMaterialMap().put(machineCode, materialCode);
        context.getSpecifyMachineReservedSwitchStartTimeMap().put(machineCode, switchStartTime);
    }

    /**
     * 过滤切换开始时间之前完整可用的班次。
     *
     * @param shifts 原排程窗口班次
     * @param switchStartTime 切换开始时间
     * @return 保留班次
     */
    private List<LhShiftConfigVO> filterShiftsBeforeSwitchStart(List<LhShiftConfigVO> shifts, Date switchStartTime) {
        if (CollectionUtils.isEmpty(shifts) || switchStartTime == null) {
            return new ArrayList<>(0);
        }
        List<LhShiftConfigVO> retainedShifts = new ArrayList<>(shifts.size());
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getShiftEndDateTime() == null) {
                continue;
            }
            if (!shift.getShiftEndDateTime().after(switchStartTime)) {
                retainedShifts.add(shift);
            }
        }
        return retainedShifts;
    }

    /**
     * 选择当前机台配置的限制作业定点SKU。
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @return 定点SKU，未命中返回null
     */
    private SkuScheduleDTO selectLimitSpecifySkuByMachine(LhScheduleContext context, MachineScheduleDTO machine) {
        if (context == null || machine == null || StringUtils.isEmpty(machine.getMachineCode())
                || CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            return null;
        }
        String machineCode = machine.getMachineCode();
        for (SkuScheduleDTO sku : context.getNewSpecSkuList()) {
            if (sku == null || StringUtils.isEmpty(sku.getMaterialCode()) || sku.resolveTargetScheduleQty() <= 0) {
                continue;
            }
            if (LhSpecifyMachineUtil.isLimitSpecifyMachine(context, machineCode, sku.getMaterialCode())) {
                return sku;
            }
        }
        return null;
    }

    /**
     * 解析排程窗口最后业务日的首个班次开始时间。
     *
     * @param shifts 排程窗口班次
     * @return 首个班次开始时间
     */
    private Date resolveFirstLastWorkDayShiftStartTime(List<LhShiftConfigVO> shifts) {
        Date lastWorkDate = null;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getWorkDate() == null) {
                continue;
            }
            Date workDate = LhScheduleTimeUtil.clearTime(shift.getWorkDate());
            if (lastWorkDate == null || workDate.after(lastWorkDate)) {
                lastWorkDate = workDate;
            }
        }
        if (lastWorkDate == null) {
            return null;
        }
        Date firstShiftStartTime = null;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getWorkDate() == null || shift.getShiftStartDateTime() == null) {
                continue;
            }
            Date workDate = LhScheduleTimeUtil.clearTime(shift.getWorkDate());
            if (!lastWorkDate.equals(workDate)) {
                continue;
            }
            Date shiftStartTime = shift.getShiftStartDateTime();
            if (firstShiftStartTime == null || shiftStartTime.before(firstShiftStartTime)) {
                firstShiftStartTime = shiftStartTime;
            }
        }
        return firstShiftStartTime;
    }

    /**
     * 反推不晚于候选时间的最晚合法切换开始时间。
     *
     * @param context 排程上下文
     * @param candidateStartTime 候选切换开始时间
     * @return 合法切换开始时间
     */
    private Date resolveLatestAllowedSwitchStartTime(LhScheduleContext context, Date candidateStartTime) {
        if (candidateStartTime == null || !LhScheduleTimeUtil.isNoMouldChangeTime(context, candidateStartTime)) {
            return candidateStartTime;
        }
        java.util.Calendar calendar = java.util.Calendar.getInstance();
        calendar.setTime(candidateStartTime);
        int hour = calendar.get(java.util.Calendar.HOUR_OF_DAY);
        Date baseDate = LhScheduleTimeUtil.clearTime(candidateStartTime);
        if (hour < LhScheduleTimeUtil.getMorningStartHour(context)) {
            baseDate = LhScheduleTimeUtil.addDays(baseDate, -1);
        }
        return LhScheduleTimeUtil.buildTime(baseDate, LhScheduleTimeUtil.getNoMouldChangeStartHour(context), 0, 0);
    }

    /**
     * 判断SKU是否满足换活字块条件：同胎胚、同规格、不同花纹。
     */
    private boolean isTypeBlockCandidate(LhScheduleContext context,
                                         MachineScheduleDTO machine,
                                         SkuScheduleDTO sku) {
        if (sku == null) {
            return false;
        }
        if (!isSameEmbryo(context, machine, sku)) {
            return false;
        }
        String machineSpecCode = resolveMachineSpecCode(context, machine);
        String machinePatternKey = resolveMachinePatternKey(context, machine);
        String skuPatternKey = resolvePatternKey(sku.getMainPattern(), sku.getPattern());
        if (StringUtils.isEmpty(machineSpecCode)
                || StringUtils.isEmpty(machinePatternKey)
                || StringUtils.isEmpty(sku.getSpecCode())
                || StringUtils.isEmpty(skuPatternKey)) {
            return false;
        }
        return StringUtils.equals(machineSpecCode, sku.getSpecCode())
                && !StringUtils.equals(machinePatternKey, skuPatternKey);
    }

    /**
     * 判断机台当前物料与候选SKU是否为相同胎胚。
     */
    private boolean isSameEmbryo(LhScheduleContext context, MachineScheduleDTO machine, SkuScheduleDTO sku) {
        String machineEmbryoCode = resolveMachineEmbryoCode(context, machine);
        return StringUtils.isNotEmpty(machineEmbryoCode)
                && StringUtils.isNotEmpty(sku.getEmbryoCode())
                && StringUtils.equals(machineEmbryoCode, sku.getEmbryoCode());
    }

    /**
     * 基于指定收尾时间计算换活字块开产时间。
     */
    private Date calcTypeBlockStartTime(LhScheduleContext context,
                                        MachineScheduleDTO machine,
                                        Date estimatedEndTime) {
        if (machine == null || estimatedEndTime == null) {
            return null;
        }
        Date switchStartTime = calcTypeBlockSwitchStartTime(context, machine, estimatedEndTime);
        return resolveTypeBlockProductionStartTime(context, machine, estimatedEndTime, switchStartTime);
    }

    /**
     * 基于指定收尾时间计算换活字块开始时间。
     */
    private Date calcTypeBlockSwitchStartTime(LhScheduleContext context,
                                              MachineScheduleDTO machine,
                                              Date estimatedEndTime) {
        if (machine == null || estimatedEndTime == null) {
            return null;
        }
        Date preparationReady = LhInventoryOverlapResolver.resolveSwitchReadyTime(context, machine, estimatedEndTime);
        Date switchStartTime = resolveAllowedSwitchStartTime(
                context, machine.getMachineCode(), preparationReady);
        switchStartTime = getMaintenanceScheduleService().delaySwitchStartByMaintenance(
                machine, switchStartTime, LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context));
        return switchStartTime;
    }

    /**
     * 基于换活字块开始时间计算开产时间。
     */
    private Date resolveTypeBlockProductionStartTime(LhScheduleContext context,
                                                     MachineScheduleDTO machine,
                                                     Date estimatedEndTime,
                                                     Date switchStartTime) {
        if (switchStartTime == null) {
            return null;
        }
        int switchDurationHours = LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context);
        Date switchCompleteTime = LhScheduleTimeUtil.addHours(switchStartTime, switchDurationHours);
        RepairPlanResult repairPlanResult = LhRepairPlanScheduleService.resolveForScheduling(
                context, machine.getMachineCode(), estimatedEndTime,
                switchStartTime, switchCompleteTime);
        boolean plannedRepairAffectingSwitch = repairPlanResult.isPlannedRepairAffectingSwitch();
        if (plannedRepairAffectingSwitch) {
            // 换活字块命中05后，预热完成即可首检/生产，不再叠加精度保养分支的1小时等待。
            return repairPlanResult.getProductionNotBefore();
        }
        return switchCompleteTime;
    }

    /**
     * 解析允许发起切换（换模/换活字块）的开始时间。
     * <p>全局统一使用 {@code 切换开始时间 < 20:00}。因此20:00:00整已不允许
     * 发起切换，必须顺延到次日06:00；06:00整可以立即开始。具体边界由
     * {@link LhScheduleTimeUtil#isNoMouldChangeTime(LhScheduleContext, Date)}
     * 按 {@code [20:00, 次日06:00)} 集中判定，本调用处不得自行放宽。</p>
     */
    private Date resolveAllowedSwitchStartTime(LhScheduleContext context,
                                               String machineCode,
                                               Date endingTime) {
        if (endingTime == null) {
            return null;
        }
        Date adjustedTime = endingTime;
        for (int attempt = 0; attempt < TYPE_BLOCK_SWITCH_MAX_ATTEMPTS; attempt++) {
            Date downtimeAdjustedTime = resolveDowntimeAdjustedSwitchStartTime(
                    context, machineCode, adjustedTime);
            if (downtimeAdjustedTime.after(adjustedTime)) {
                adjustedTime = downtimeAdjustedTime;
                continue;
            }
            if (!LhScheduleTimeUtil.isNoMouldChangeTime(context, adjustedTime)) {
                return adjustedTime;
            }
            adjustedTime = LhScheduleTimeUtil.resolveNextMorningAfterNoMouldChangeWindow(context, adjustedTime);
        }
        log.warn("换活字块切换起点达到最大尝试次数, 机台: {}, 原始时间: {}",
                machineCode, LhScheduleTimeUtil.formatDateTime(endingTime));
        return adjustedTime;
    }

    /**
     * 根据停机窗口顺延换活字块切换起点。
     * <p>05允许并行并由统一时间轴追加预热；09盘点允许并行，其他停机仍顺延到重叠停机结束时刻。</p>
     */
    private Date resolveDowntimeAdjustedSwitchStartTime(LhScheduleContext context,
                                                        String machineCode,
                                                        Date candidateStartTime) {
        if (context == null
                || StringUtils.isEmpty(machineCode)
                || candidateStartTime == null) {
            return candidateStartTime;
        }
        Date candidateEndTime = LhScheduleTimeUtil.addHours(
                candidateStartTime, LhScheduleTimeUtil.getTypeBlockChangeTotalHours(context));
        Date latestOverlapEndTime = null;
        if (!CollectionUtils.isEmpty(context.getDevicePlanShutList())) {
            for (MdmDevicePlanShut planShut : context.getDevicePlanShutList()) {
                if (planShut == null
                        || LhInventoryOverlapResolver.isInventory(planShut)
                        || !StringUtils.equals(machineCode, planShut.getMachineCode())
                        || StringUtils.equals(MachineStopTypeEnum.PLANNED_REPAIR.getCode(),
                        planShut.getMachineStopType())
                        || planShut.getBeginDate() == null
                        || planShut.getEndDate() == null
                        || !planShut.getBeginDate().before(planShut.getEndDate())) {
                    continue;
                }
                if (!candidateStartTime.before(planShut.getEndDate())
                        || !planShut.getBeginDate().before(candidateEndTime)) {
                    continue;
                }
                if (latestOverlapEndTime == null || planShut.getEndDate().after(latestOverlapEndTime)) {
                    latestOverlapEndTime = planShut.getEndDate();
                }
            }
        }
        return latestOverlapEndTime != null ? latestOverlapEndTime : candidateStartTime;
    }

    /**
     * 判断定点物料在当前机台和窗口内是否可排。
     * <p>这里仅做预判，不落正式结果，也不改变主流程状态。</p>
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param specifySku 定点物料
     * @param shifts 排程窗口班次
     * @param endingTime 机台切换起点
     * @return true-可排，false-不可排
     */
    private boolean canScheduleSpecifySkuOnMachine(LhScheduleContext context,
                                                   MachineScheduleDTO machine,
                                                   SkuScheduleDTO specifySku,
                                                   List<LhShiftConfigVO> shifts,
                                                   Date endingTime) {
        if (context == null
                || machine == null
                || specifySku == null
                || endingTime == null
                || CollectionUtils.isEmpty(shifts)
                || StringUtils.isEmpty(machine.getMachineCode())) {
            return false;
        }
        if (isTypeBlockCandidate(context, machine, specifySku)) {
            Date typeBlockSwitchStartTime = calcTypeBlockSwitchStartTime(context, machine, endingTime);
            Date typeBlockStartTime = resolveTypeBlockProductionStartTime(
                    context, machine, endingTime, typeBlockSwitchStartTime);
            if (typeBlockStartTime == null || typeBlockSwitchStartTime == null) {
                return false;
            }
            int refinedTargetQty = getTargetScheduleQtyResolver().refineTargetQtyByMachineCapacity(
                    context,
                    specifySku,
                    machine,
                    typeBlockSwitchStartTime,
                    typeBlockStartTime,
                    shifts,
                    ScheduleTypeEnum.TYPE_BLOCK.getCode());
            if (refinedTargetQty <= 0) {
                log.debug("定点物料换活字块预判不可排, machineCode: {}, materialCode: {}, startTime: {}",
                        machine.getMachineCode(), specifySku.getMaterialCode(),
                        LhScheduleTimeUtil.formatDateTime(typeBlockStartTime));
                return false;
            }
            return true;
        }
        return canScheduleSpecifySkuByNewSpecPath(context, machine, specifySku, shifts, endingTime);
    }

    /**
     * 按新增换模链路预判定点物料是否可排。
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param specifySku 定点物料
     * @param shifts 排程窗口班次
     * @param endingTime 机台切换起点
     * @return true-可排，false-不可排
     */
    private boolean canScheduleSpecifySkuByNewSpecPath(LhScheduleContext context,
                                                       MachineScheduleDTO machine,
                                                       SkuScheduleDTO specifySku,
                                                       List<LhShiftConfigVO> shifts,
                                                       Date endingTime) {
        Date machineReadyTime = getCapacityCalculateStrategy().calculateStartTime(
                context, machine.getMachineCode(), endingTime);
        int switchDurationHours = LhScheduleTimeUtil.getMouldChangeTotalHours(context);
        // 精度计划与换模禁止并行，试制和正规SKU统一从精度及预热结束后的真实机台就绪时间开始。
        Date switchReadyTime = machineReadyTime;
        switchReadyTime = ShiftProductionControlUtil.resolveEarliestSwitchStartTime(context, switchReadyTime);
        // 定点物料预演继续携带真实切换时长、SKU和动作类型，保留换模均衡、试制及次数限制语义；
        // 默认实现内部仅对05维修放开并行，其他停机仍按原规则顺延。
        Date mouldChangeStartTime = getMouldChangeBalanceStrategy().allocateMouldChange(
                context,
                machine.getMachineCode(),
                switchReadyTime,
                switchDurationHours,
                specifySku,
                IMouldChangeBalanceStrategy.ACTION_NEW_SPEC_MOULD_CHANGE);
        if (mouldChangeStartTime == null) {
            log.debug("定点物料新增换模预判不可排, machineCode: {}, materialCode: {}, 原因: 无可用换模窗口",
                    machine.getMachineCode(), specifySku.getMaterialCode());
            return false;
        }
        Date inspectionTime = null;
        try {
            Date mouldChangeCompleteTime = LhScheduleTimeUtil.addHours(mouldChangeStartTime, switchDurationHours);
            Date maintenanceReadyTime = mouldChangeCompleteTime;
            RepairPlanResult repairPlanResult = LhRepairPlanScheduleService.resolveForScheduling(
                    context, machine.getMachineCode(), specifySku, "续作定点预演", endingTime,
                    mouldChangeStartTime, mouldChangeCompleteTime);
            boolean plannedRepairAffectingSwitch = repairPlanResult.isPlannedRepairAffectingSwitch();
            Date plannedRepairReadyTime = repairPlanResult.getProductionNotBefore();
            Date firstInspectionBaseTime = maintenanceReadyTime;
            if (plannedRepairAffectingSwitch && Objects.nonNull(plannedRepairReadyTime)
                    && plannedRepairReadyTime.after(firstInspectionBaseTime)) {
                firstInspectionBaseTime = plannedRepairReadyTime;
            }
            inspectionTime = getFirstInspectionBalanceStrategy().allocateInspection(
                    context, machine.getMachineCode(), firstInspectionBaseTime);
            if (inspectionTime == null) {
                log.debug("定点物料新增换模预判不可排, machineCode: {}, materialCode: {}, 原因: 首检窗口分配失败",
                        machine.getMachineCode(), specifySku.getMaterialCode());
                return false;
            }
            Date productionStartTime = plannedRepairAffectingSwitch
                    ? firstInspectionBaseTime : inspectionTime;
            int machineMouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
            int runtimeShiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                    context, machine, specifySku.getShiftCapacity());
            Date firstProductionStartTime = ShiftProductionControlUtil.resolveFirstSchedulableStartIgnoringCleaning(
                    context,
                    machine.getMachineCode(),
                    productionStartTime,
                    shifts,
                    runtimeShiftCapacity,
                    specifySku.getLhTimeSeconds(),
                    machineMouldQty);
            if (firstProductionStartTime == null) {
                log.debug("定点物料新增换模预判不可排, machineCode: {}, materialCode: {}, 原因: 窗口内无可开产时间",
                        machine.getMachineCode(), specifySku.getMaterialCode());
                return false;
            }
            int refinedTargetQty = getTargetScheduleQtyResolver().refineTargetQtyByMachineCapacity(
                    context, specifySku, machine, mouldChangeStartTime, firstProductionStartTime,
                    shifts, ScheduleTypeEnum.NEW_SPEC.getCode());
            if (refinedTargetQty <= 0) {
                log.debug("定点物料新增换模预判不可排, machineCode: {}, materialCode: {}, 原因: 收敛后目标量为0",
                        machine.getMachineCode(), specifySku.getMaterialCode());
                return false;
            }
            return true;
        } finally {
            if (inspectionTime != null) {
                getFirstInspectionBalanceStrategy().rollbackInspection(context, inspectionTime);
            }
            getMouldChangeBalanceStrategy().rollbackMouldChange(context, mouldChangeStartTime);
        }
    }

    /**
     * 输出续作收尾时间回写日志。
     *
     * @param context 排程上下文
     * @param machine 机台
     * @param sku 续作SKU
     * @param result 排产结果
     * @param actualCompletionTime 实际完工时间
     */
    private void traceContinuousEndingUpdate(LhScheduleContext context, MachineScheduleDTO machine,
                                             SkuScheduleDTO sku, LhScheduleResult result,
                                             Date actualCompletionTime) {
        if (!PriorityTraceLogHelper.isEnabled(context)) {
            return;
        }
        String title = "续作收尾真实时间回写";
        StringBuilder detailBuilder = new StringBuilder(256);
        PriorityTraceLogHelper.appendLine(detailBuilder,
                "机台=" + PriorityTraceLogHelper.safeText(machine.getMachineCode())
                        + ", SKU=" + PriorityTraceLogHelper.safeText(sku.getMaterialCode())
                        + ", 是否收尾=" + PriorityTraceLogHelper.oneZero(machine.isEnding()));
        PriorityTraceLogHelper.appendLine(detailBuilder,
                "结果specEndTime=" + PriorityTraceLogHelper.formatDateTime(result.getSpecEndTime())
                        + ", 回写estimatedEndTime=" + PriorityTraceLogHelper.formatDateTime(actualCompletionTime));
        String detail = detailBuilder.toString().trim();
        log.info("{}\n{}", title, detail);
        PriorityTraceLogHelper.appendProcessLog(context, title, detail);
    }

    /**
     * 构建续作来源结果并分配各班次计划量，场景只记录当前续作入口。
     *
     * @param context 当前排程上下文
     * @param machine 实际续作机台
     * @param sku 实际续作候选
     * @param startTime 本次续作开始时间
     * @param switchStartTime 同状态切换等实际动作开始时间
     * @param shifts 允许分配的班次窗口
     * @param mouldQty 实际使用模数
     * @param isEnding 是否采用收尾口径
     * @return 已分配班次数量的续作结果
     */
    private LhScheduleResult buildScheduleResult(LhScheduleContext context,
                                                  MachineScheduleDTO machine,
                                                  SkuScheduleDTO sku,
                                                  Date startTime,
                                                  Date switchStartTime,
                                                  List<LhShiftConfigVO> shifts,
                                                  int mouldQty,
                                                  boolean isEnding) {
        LhScheduleResult result = new LhScheduleResult();
        result.setFactoryCode(context.getFactoryCode());
        result.setBatchNo(context.getBatchNo());
        result.setLhMachineCode(machine.getMachineCode());
        result.setLhMachineName(machine.getMachineName());
        result.setLeftRightMould(LeftRightMouldUtil.resolveLeftRightMould(result.getLeftRightMould(), machine.getMachineCode()));
        result.setMaterialCode(sku.getMaterialCode());
        result.setMaterialDesc(sku.getMaterialDesc());
        result.setSpecCode(sku.getSpecCode());
        result.setSpecDesc(sku.getSpecDesc());
        result.setEmbryoCode(sku.getEmbryoCode());
        // 落库口径：库存未知(-1)按0落库，但排程过程仍保留-1语义用于跳过库存裁剪。
        result.setEmbryoStock(Math.max(sku.getEmbryoStock(), 0));
        result.setMainMaterialDesc(sku.getMainMaterialDesc());
        result.setStructureName(sku.getStructureName());
        result.setScheduleDate(context.getScheduleTargetDate());
        result.setLhTime(sku.getLhTimeSeconds());
        result.setMouldQty(mouldQty);
        result.setMouldCode(resolveContinuousActualMouldCode(context, machine, sku));
        int runtimeShiftCapacity = ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(
                context, machine, sku.getShiftCapacity());
        result.setSingleMouldShiftQty(SingleMouldShiftQtyUtil.resolveSingleMouldShiftQty(
                context, sku, machine, mouldQty));
        result.setDailyPlanQty(0);
        result.setTotalDailyPlanQty(sku.getMonthPlanQty());
        result.setMouldSurplusQty(sku.getSurplusQty());
        result.setMonthPlanSumTotal(sku.getMonthPlanSumTotal());
        result.setTotalFinishQty(sku.getFinishedQty());
        // 日标准产量：复用上下文 SKU 日硫化产能主数据，无主数据则为 0
        result.setStandardCapacity(ShiftCapacityResolverUtil.resolveDailyStandardQty(
                context, sku.getMaterialCode()));
        // 续作结果不参与提前生产判定，标识固定为 0
        result.setIsEarlyProduction("0");
        result.setIsEnd(isEnding ? "1" : "0");
        result.setIsDelivery(sku.isDeliveryLocked() ? "1" : "0");
        result.setIsRelease("0");
        result.setDataSource("0");
        result.setIsDelete(0);
        result.setScheduleType(sku.getScheduleType() != null ? sku.getScheduleType() : "01");
        ScheduleResultSceneTypeSupport.assign(result, LhScheduleSceneTypeEnum.CONTINUOUS);
        result.setIsTypeBlock("0");
        result.setConstructionStage(sku.getConstructionStage());
        // 产品状态从月计划获取
        result.setProductStatus(sku.getProductStatus());

        // 通过物料编码+产品状态查询SKU与示方书关系获取文字/硫化示方书号
        String textNo = null;
        String lhNo = null;
        String lhType = null;
        MdmSkuConstructionRef constructionRef = context.findSkuConstructionRef(
                sku.getMaterialCode(), sku.getProductStatus());
        if (constructionRef != null) {
            textNo = constructionRef.getTextNo();
            lhNo = constructionRef.getLhNo();
            lhType = constructionRef.getLhType();
        }
        // 设置1-8班硫化示方书号和硫化示方书类型
        result.setClass1LhNo(lhNo);
        result.setClass1LhType(lhType);
        result.setClass2LhNo(lhNo);
        result.setClass2LhType(lhType);
        result.setClass3LhNo(lhNo);
        result.setClass3LhType(lhType);
        result.setClass4LhNo(lhNo);
        result.setClass4LhType(lhType);
        result.setClass5LhNo(lhNo);
        result.setClass5LhType(lhType);
        result.setClass6LhNo(lhNo);
        result.setClass6LhType(lhType);
        result.setClass7LhNo(lhNo);
        result.setClass7LhType(lhType);
        result.setClass8LhNo(lhNo);
        result.setClass8LhType(lhType);
        // 文字/硫化示方书号回写：关系查不到时置空，以关系值为准
        result.setLhNo(lhNo);
        result.setChangedTrialStatus(lhType);
        result.setEmbryoNo(context.resolveManufacturingNo(sku));
        result.setTextNo(textNo);
        result.setMonthPlanVersion(sku.getMonthPlanVersion());
        result.setProductionVersion(sku.getProductionVersion());
        result.setIsTrial(sku.isTrial() ? "1" : "0");
        result.setMachineOrder(machine.getMachineOrder());
        result.setHasSpecialMaterial(LhSpecialMaterialUtil.resolveHasSpecialMaterial(context, sku));

        // 生成工单号
        String orderNo = generateOrderNo(context);
        result.setOrderNo(orderNo);

        int refinedTargetQty = getTargetScheduleQtyResolver().refineTargetQtyByMachineCapacity(
                context, sku, machine, switchStartTime, startTime, shifts,
                ScheduleTypeEnum.CONTINUOUS.getCode());
        List<MachineCleaningWindowDTO> cleaningWindowList = new ArrayList<>(MachineCleaningOverlapUtil.excludeOverlapWindows(
                this.resolveMachineCleaningWindowList(context, machine.getMachineCode()), switchStartTime, startTime));
        List<MachineMaintenanceWindowDTO> maintenanceWindowList = resolveMachineMaintenanceWindowList(
                context, machine.getMachineCode());

        // 按班次分配计划量
        int remaining = refinedTargetQty;
        distributeToShifts(context, result, shifts, startTime,
                runtimeShiftCapacity, sku.getLhTimeSeconds(), mouldQty, remaining, cleaningWindowList,
                maintenanceWindowList);

        refreshResultSummary(context, result, shifts);
        // 清洗与收尾重叠原因必须在班次分配完成后判断，此时结果已具备真实排产起止时间。
        applyDryIceCleaningEndingAnalysis(result, shifts, this.resolveMachineCleaningWindowList(context, machine.getMachineCode()), isEnding);
        result.setRealScheduleDate(context.getScheduleDate());
        result.setProductionStatus("0");

        return result;
    }

    /**
     * 干冰清洗与续作收尾重叠时，写入最后一个重叠班次原因。
     *
     * @param result 续作排程结果
     * @param shifts 排程窗口班次
     * @param cleaningWindowList 机台清洗窗口
     * @param isEnding 是否收尾
     */
    private void applyDryIceCleaningEndingAnalysis(LhScheduleResult result,
                                                   List<LhShiftConfigVO> shifts,
                                                   List<MachineCleaningWindowDTO> cleaningWindowList,
                                                   boolean isEnding) {
        cleaningScheduleService.applyDryIceCleaningEndingAnalysis(
                result, shifts, cleaningWindowList, isEnding);
    }

    /**
     * 取两个时间中的较晚值。
     *
     * @param left 左侧时间
     * @param right 右侧时间
     * @return 较晚时间
     */
    private Date later(Date left, Date right) {
        if (Objects.isNull(left)) {
            return right;
        }
        if (Objects.isNull(right)) {
            return left;
        }
        return left.after(right) ? left : right;
    }

    /**
     * 取两个时间中的较早值。
     *
     * @param left 左侧时间
     * @param right 右侧时间
     * @return 较早时间
     */
    private Date earlier(Date left, Date right) {
        return capacitySupport.earlier(left, right);
    }

    /**
     * 解析续作结果实际使用的在机模具号。
     *
     * <p>续作不是重新分配模具，结果必须保存硫化在机信息中的当前机台实际模具号，
     * 不能写入 SKU 关联的全部模具号。</p>
     *
     * @param context 排程上下文
     * @param machine 当前续作机台
     * @param sku 当前续作SKU
     * @return 实际在机模具号，多个英文逗号分隔
     */
    private String resolveContinuousActualMouldCode(LhScheduleContext context,
                                                    MachineScheduleDTO machine,
                                                    SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(machine)) {
            return null;
        }
        int requiredMouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(machine);
        LinkedHashSet<String> mouldCodeSet = LhMouldCodeUtil.resolveInMachineMouldCodeSet(
                context, machine.getMachineCode());
        if (CollectionUtils.isEmpty(mouldCodeSet)) {
            log.info("续作结果在机实际模具号为空, batchNo: {}, machineCode: {}, materialCode: {}, requiredMouldQty: {}",
                    context.getBatchNo(), machine.getMachineCode(),
                    Objects.isNull(sku) ? null : sku.getMaterialCode(), requiredMouldQty);
            return null;
        }
        if (mouldCodeSet.size() < requiredMouldQty) {
            log.info("续作结果在机实际模具数量不足, batchNo: {}, machineCode: {}, materialCode: {}, "
                            + "requiredMouldQty: {}, actualMouldCodes: {}",
                    context.getBatchNo(), machine.getMachineCode(),
                    Objects.isNull(sku) ? null : sku.getMaterialCode(), requiredMouldQty, mouldCodeSet);
        }
        String actualMouldCode = LhMouldCodeUtil.joinMouldCode(mouldCodeSet);
        log.debug("续作结果写入在机实际模具号, batchNo: {}, machineCode: {}, materialCode: {}, "
                        + "requiredMouldQty: {}, actualMouldCode: {}",
                context.getBatchNo(), machine.getMachineCode(),
                Objects.isNull(sku) ? null : sku.getMaterialCode(), requiredMouldQty, actualMouldCode);
        return actualMouldCode;
    }

    /**
     * 向各班次分配计划量（从startTime所在班次开始，按夜->早->中次序填满）
     *
     * @return 未能排产的剩余量
     */
    private int distributeToShifts(LhScheduleContext context,
                                   LhScheduleResult result,
                                   List<LhShiftConfigVO> shifts,
                                   Date startTime,
                                   int shiftCapacity,
                                   int lhTimeSeconds,
                                   int mouldQty,
                                   int remaining,
                                   List<MachineCleaningWindowDTO> cleaningWindowList,
                                   List<MachineMaintenanceWindowDTO> maintenanceWindowList) {
        if (lhTimeSeconds <= 0 || mouldQty <= 0 || remaining <= 0) {
            return remaining;
        }
        Map<Integer, ShiftRuntimeState> stateMap = context.getShiftRuntimeStateMap();
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        // 续作首次分配同时执行结构准入和日标准量修正，未命中结构只保留原班产及既有扣减。
        Map<Integer, Integer> dailyStandardShiftCapacityMap = calculateDailyStandardShiftCapacityMap(
                context, result, shifts, startTime, shiftCapacity, lhTimeSeconds, mouldQty,
                cleaningWindowList, maintenanceWindowList, "续作排产");

        boolean started = false;
        for (LhShiftConfigVO shift : shifts) {
            if (remaining <= 0) {
                break;
            }
            if (!started) {
                if (startTime != null && !startTime.before(shift.getShiftEndDateTime()) && shift != shifts.get(shifts.size() - 1)) {
                    continue;
                }
                started = true;
            }

            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(context, shift, startTime);
            if (control == null || !control.isCanSchedule()) {
                logContinuousShiftSkip(result, shift, remaining, shiftCapacity, 0,
                        0, "班次管控不可排");
                continue;
            }
            Date effectiveStart = control.getEffectiveStartTime();
            Date effectiveEnd = control.getEffectiveEndTime();

            int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                    context.getDevicePlanShutList(),
                    cleaningWindowList,
                    maintenanceWindowList,
                    result.getLhMachineCode(),
                    effectiveStart,
                    effectiveEnd,
                    shiftCapacity,
                    lhTimeSeconds,
                    mouldQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                    dryIceLossQty,
                    dryIceDurationHours,
                    shift,
                    configPlusShiftType,
                    result.getScheduleType(),
                    plannedRepairFixedQty);
            shiftMaxQty = ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
            int physicalShiftMaxQty = shiftMaxQty;
            // 日标准量只能继续收紧当前物理产能，不能覆盖换胶囊时间窗口等后续新增不可生产时间。
            shiftMaxQty = Math.min(shiftMaxQty,
                    dailyStandardShiftCapacityMap.getOrDefault(shift.getShiftIndex(), shiftMaxQty));
            if (shiftMaxQty <= 0) {
                String skipReason = physicalShiftMaxQty <= 0
                        ? "停机/清洗/保养/班次管控扣减后无可用产能"
                        : "日标准产量修正后无可用产能";
                logContinuousShiftSkip(result, shift, remaining, shiftCapacity,
                        physicalShiftMaxQty, shiftMaxQty, skipReason);
                continue;
            }
            int shiftQty = getTargetScheduleQtyResolver().resolveAllocatedShiftQty(
                    context, result, Math.min(remaining, shiftMaxQty), shiftMaxQty, mouldQty,
                    cleaningWindowList, effectiveStart, effectiveEnd);
            // 必须在写班次量和扣减SKU余量之前执行；返回值才是本班真实生产并累计胶囊次数的数量。
            shiftQty = capsuleReplacementRuleService.resolveActualPlanQty(
                    context, result, shift, shiftQty, shiftMaxQty, effectiveStart, "续作排产");
            // 未满产换胶囊可能刚登记时间窗口，后续班次必须立即读取最新窗口重新计算产能。
            maintenanceWindowList = this.resolveMachineMaintenanceWindowList(context, result.getLhMachineCode());
            if (shiftQty <= 0) {
                logContinuousShiftSkip(result, shift, remaining, shiftCapacity,
                        physicalShiftMaxQty, shiftMaxQty, "目标量/硫化余量或换胶囊扣减后为0");
                continue;
            }

            shiftQty = writeContinuousShiftPlan(context, result, shift, cleaningWindowList, maintenanceWindowList,
                    effectiveStart, effectiveEnd, shiftQty, shiftMaxQty);
            remaining -= shiftQty;
            startTime = null;

            if (!CollectionUtils.isEmpty(stateMap)) {
                ShiftRuntimeState st = stateMap.get(shift.getShiftIndex());
                if (st != null) {
                    st.setRemainingCapacity(Math.max(0, shiftMaxQty - shiftQty));
                }
            }
        }
        return remaining;
    }

    /**
     * 记录续作班次跳过原因，便于核对已在机 SKU 中间空班是否存在硬约束。
     *
     * @param result 续作排程结果
     * @param shift 当前班次
     * @param remaining 当前剩余目标量
     * @param shiftCapacity 原始班产
     * @param physicalShiftMaxQty 停机/清洗/保养/班次管控扣减后的物理可用产能
     * @param finalShiftMaxQty 日标准修正后的最终可排产能
     * @param skipReason 跳过原因
     */
    private void logContinuousShiftSkip(LhScheduleResult result,
                                        LhShiftConfigVO shift,
                                        int remaining,
                                        int shiftCapacity,
                                        int physicalShiftMaxQty,
                                        int finalShiftMaxQty,
                                        String skipReason) {
        if (Objects.isNull(result) || Objects.isNull(shift)) {
            return;
        }
        log.info("连续排产班次跳过诊断, 当前流程: 续作排产, materialCode: {}, machineCode: {}, 班次: {}, "
                        + "剩余余量: {}, 原始班产: {}, 班次物理可用产能: {}, 最终班次可用产能: {}, "
                        + "是否跳过: {}, 跳过原因: {}",
                result.getMaterialCode(), result.getLhMachineCode(), shift.getShiftIndex(), remaining,
                shiftCapacity, physicalShiftMaxQty, finalShiftMaxQty, true, skipReason);
    }

    /**
     * 按SKU日标准产量修正续作班次最大计划量。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shifts 班次列表
     * @param startTime 首个可排开始时间
     * @param shiftCapacity 运行态班产
     * @param lhTimeSeconds 硫化时长
     * @param mouldQty 模台数
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 保养窗口
     * @param processName 当前流程
     * @return 修正后的班次最大计划量
     */
    private Map<Integer, Integer> calculateDailyStandardShiftCapacityMap(LhScheduleContext context,
                                                                         LhScheduleResult result,
                                                                         List<LhShiftConfigVO> shifts,
                                                                         Date startTime,
                                                                         int shiftCapacity,
                                                                         int lhTimeSeconds,
                                                                         int mouldQty,
                                                                         List<MachineCleaningWindowDTO> cleaningWindowList,
                                                                         List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                                         String processName) {
        return capacitySupport.calculateDailyStandardShiftCapacityMap(context, result, shifts, startTime, shiftCapacity, lhTimeSeconds, mouldQty, cleaningWindowList, maintenanceWindowList, processName);
    }

    /**
     * 计算续作真实可用班产，并按调用场景决定是否叠加日标准量修正。
     *
     * @param context 排程上下文
     * @param result 续作结果及物料、机台身份
     * @param shifts 待计算班次
     * @param startTime 首个可排开始时间
     * @param shiftCapacity 标准班产
     * @param lhTimeSeconds 硫化时长秒数
     * @param mouldQty 实际模数
     * @param cleaningWindowList 清洗占用窗口
     * @param maintenanceWindowList 维修占用窗口
     * @param processName 日志中的业务场景
     * @param applyDailyStandard 是否按日标准量修正，余量收尾当日传入否
     * @return 扣除真实约束后的班次产能
     */
    private Map<Integer, Integer> calculateContinuousShiftCapacityMap(LhScheduleContext context,
            LhScheduleResult result, List<LhShiftConfigVO> shifts, Date startTime, int shiftCapacity,
            int lhTimeSeconds, int mouldQty, List<MachineCleaningWindowDTO> cleaningWindowList,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList, String processName,
            boolean applyDailyStandard) {
        return capacitySupport.calculateContinuousShiftCapacityMap(context, result, shifts, startTime, shiftCapacity, lhTimeSeconds, mouldQty, cleaningWindowList, maintenanceWindowList, processName, applyDailyStandard);
    }

    /**
     * 按本次分配量写入续作班次的起止时间，保留维修前后首末有量段。
     *
     * @param context 排程上下文
     * @param result 当前续作结果
     * @param shift 班次配置
     * @param cleaning 生效清洗窗口
     * @param maintenance 生效维护窗口
     * @param start 有效开班时间
     * @param end 有效班末
     * @param quantity 实际分配量
     * @param capacity 班次可分配上限
     * @return 实际写入班次的数量
     */
    private int writeContinuousShiftPlan(LhScheduleContext context, LhScheduleResult result, LhShiftConfigVO shift,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            Date start, Date end, int quantity, int capacity) {
        String machineCode = result.getLhMachineCode();
        MachineMaintenanceWindowDTO recoveryWindow = ShiftCapacityResolverUtil.findContinuationRecoveryWindow(
                maintenance, cleaning, machineCode, shift, result.getScheduleType());
        if (recoveryWindow != null) {
            ShiftCapacityResolverUtil.RepairShiftProduction plan = ShiftCapacityResolverUtil.resolveRepairProductionForResult(
                    context.getDevicePlanShutList(), cleaning, maintenance, recoveryWindow, machineCode,
                    start, end, quantity, context, result, shift);
            setShiftPlanQty(result, shift.getShiftIndex(), plan.getQuantity(), plan.getStart(),
                    plan.getQuantity() > 0 ? plan.getEnd() : null);
            if (recoveryWindow.getPrecisionPlanFixedQty() != null) {
                log.info("精度恢复班续作分配, factoryCode: {}, batchNo: {}, machineCode: {}, materialCode: {}, "
                                + "productStatus: {}, shiftIndex: {}, 整机固定计划量: {}, 恢复时间: {}, 周期秒数: {}, 实排量: {}",
                        context.getFactoryCode(), context.getBatchNo(), machineCode, result.getMaterialCode(),
                        result.getProductStatus(), shift.getShiftIndex(), recoveryWindow.getPrecisionPlanFixedQty(),
                        recoveryWindow.getProductionResumeTime(), result.getLhTime(), plan.getQuantity());
            }
            return plan.getQuantity();
        }
        Date actualEnd = ShiftCapacityResolverUtil.resolveShiftPlanEndTime(context.getDevicePlanShutList(),
                cleaning, maintenance, machineCode, start, end, quantity, capacity, context, result, shift);
        Date actualStart = ShiftCapacityResolverUtil.resolveSandBlastShiftPlanStartTime(context.getDevicePlanShutList(),
                cleaning, maintenance, machineCode, start, end, actualEnd);
        setShiftPlanQty(result, shift.getShiftIndex(), quantity, actualStart, actualEnd);
        return quantity;
    }

    /**
     * 按班次索引设置计划量和开始/结束时间（Hutool BeanUtil）
     */
    private void setShiftPlanQty(LhScheduleResult result, int shiftIndex, int qty, Date startTime, Date endTime) {
        ShiftFieldUtil.setShiftPlanQty(result, shiftIndex, qty, startTime, endTime);
    }

    /**
     * 对续作最终结果再次应用日标准产量规则。
     * <p>续作剩余班次按日标准产量公式取值，统一处理后置补满造成的超量和分配过程形成的残班。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void applyDailyStandardPlanQtyToContinuousResults(LhScheduleContext context,
                                                               List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(shifts)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            // 新场景的日标准有效产能已在整窗试算中计入，禁止后处理再次补量或重新分摊。
            if (context.getSharedEmbryoStockEndingMachineQuotaMap().containsKey(result)
                    || context.getContinuationSurplusEndingAllocatedResults().contains(result)
                    || context.getContinuationTimedReductionSkus().contains(this.resolveResultSourceSku(context, result))) {
                continue;
            }
            int shiftCapacity = Objects.isNull(result.getSingleMouldShiftQty())
                    ? 0 : Math.max(0, result.getSingleMouldShiftQty());
            if (shiftCapacity <= 0) {
                continue;
            }
            Map<Integer, Integer> rawPlanQtyMap = buildResultShiftPlanQtyMap(result, shifts);
            boolean dailyStandardStructureMatched =
                    ShiftCapacityResolverUtil.isDailyStandardCapacityStructureMatched(
                            context, result.getStructureName());
            int dailyStandardQty = ShiftCapacityResolverUtil.resolveDailyStandardQty(
                    context, result.getMaterialCode());
            String remainShiftType = ShiftCapacityResolverUtil.resolveDailyStandardCapacityRemainShiftType(context);
            int remainShiftCapacityUpperLimit =
                    ShiftCapacityResolverUtil.resolveDailyStandardRemainShiftCapacityUpperLimit(
                            context, result.getMaterialCode(), shiftCapacity);
            boolean singleControlMachine = LhSingleControlMachineUtil.isConfiguredSingleControlMachine(
                    context, result.getLhMachineCode());
            int lhTimeSeconds = Objects.isNull(result.getLhTime()) ? 0 : Math.max(0, result.getLhTime());
            int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                    Objects.isNull(result.getMouldQty()) ? 0 : result.getMouldQty());
            List<MachineCleaningWindowDTO> cleaningWindowList = resolveEffectiveCleaningWindowList(
                    context, result, resolveFirstPlannedShiftStartTime(result));
            List<MachineMaintenanceWindowDTO> maintenanceWindowList = resolveMachineMaintenanceWindowList(
                    context, result.getLhMachineCode());
            // 未命中结构时无需重算剩余班次真实可排产能，避免停机、清洗、保养等扣减的冗余计算；
            // 命中结构时残班量不是物理上限，需重算剩余班次真实可排产能后再执行向上修正。
            Map<Integer, Integer> remainShiftCapacityMap = dailyStandardStructureMatched
                    ? calculateDailyStandardShiftCapacityMap(
                            context, result, shifts, resolveFirstPlannedShiftStartTime(result), shiftCapacity,
                            lhTimeSeconds, mouldQty, cleaningWindowList, maintenanceWindowList, "续作结果收敛")
                    : Collections.emptyMap();
            // 未命中结构时必须保留后置补满和停产释放链，只跳过日标准量结果收敛，不能提前结束当前结果处理。
            Map<Integer, Integer> adjustedPlanQtyMap = dailyStandardStructureMatched
                    ? ShiftCapacityResolverUtil.adjustShiftPlanQtyMapByDailyStandard(
                            shifts, rawPlanQtyMap, remainShiftCapacityMap, dailyStandardQty, shiftCapacity,
                            remainShiftCapacityUpperLimit, remainShiftType,
                            singleControlMachine, ScheduleTypeEnum.CONTINUOUS.getCode())
                    : rawPlanQtyMap;
            SkuScheduleDTO sourceSku = resolveResultSourceSku(context, result);
            // 日标准是有效产能口径，余量收尾最后一个已分配班次不能被公式补量，
            // 否则会把已归集的末班尾量补回，再由组级回裁错误扣到提前释放机台。
            if (Objects.nonNull(sourceSku) && sourceSku.isStrictTargetQty()
                    && "1".equals(result.getIsEnd())) {
                int lastShiftIndex = this.resolveLastPlannedShiftIndex(result);
                if (adjustedPlanQtyMap.containsKey(lastShiftIndex)) {
                    adjustedPlanQtyMap.put(lastShiftIndex, Math.min(adjustedPlanQtyMap.get(lastShiftIndex),
                            rawPlanQtyMap.getOrDefault(lastShiftIndex, 0)));
                }
            }
            if (Objects.equals(rawPlanQtyMap, adjustedPlanQtyMap)) {
                applyEndingFillIfNecessary(context, result, sourceSku, shifts);
                enforceContinuousStopHoldAndReleaseBoundary(context, result, shifts, rawPlanQtyMap);
                continue;
            }
            applyDailyStandardShiftPlanQty(
                    context, result, shifts, rawPlanQtyMap, adjustedPlanQtyMap, remainShiftCapacityMap);
            refreshResultSummary(context, result, shifts);
            applyEndingFillIfNecessary(context, result, sourceSku, shifts);
            enforceContinuousStopHoldAndReleaseBoundary(context, result, shifts, rawPlanQtyMap);
            log.info("日标准产量结果计划量收敛, 当前流程: 续作排产, materialCode: {}, structureName: {}, "
                            + "结构是否命中参数: {}, machineCode: {}, SKU日标准产量: {}, "
                            + "班产: {}, 剩余班次理论上限: {}, "
                            + "日标准产量剩余班次参数值: {}, "
                            + "修正前班次计划量: {}, 修正后班次计划量: {}",
                    result.getMaterialCode(), result.getStructureName(), dailyStandardStructureMatched,
                    result.getLhMachineCode(), dailyStandardQty, shiftCapacity, remainShiftCapacityUpperLimit,
                    remainShiftType, rawPlanQtyMap, adjustedPlanQtyMap);
        }
    }

    /**
     * 批量恢复续作停产保机零产量和真正降模释放边界。
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void enforceContinuousStopHoldAndReleaseBoundaries(LhScheduleContext context,
                                                               List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(shifts)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            enforceContinuousStopHoldAndReleaseBoundary(
                    context, result, shifts, buildResultShiftPlanQtyMap(result, shifts));
        }
    }

    /**
     * 恢复单条续作结果的停产保机零产量和真正降模释放边界。
     * <p>日标准收敛、收尾补量和尾量归集均不得重新填充停产保机日期；真正降模结果默认只能保留
     * 原释放前已有正计划班次，不能在最后正计划班次之后补活。
     * 但同物料多机台收尾场景下，主销/常规 SKU 的收尾补满夜班（带“补量”备注）按 spec 保留，
     * 不受降模释放边界回收。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param shifts 排程窗口班次
     * @param decisionPlanQtyMap 本轮后置调整前的真实决策班次量
     */
    private void enforceContinuousStopHoldAndReleaseBoundary(LhScheduleContext context,
                                                             LhScheduleResult result,
                                                             List<LhShiftConfigVO> shifts,
                                                             Map<Integer, Integer> decisionPlanQtyMap) {
        boolean reducedMachine = !CollectionUtils.isEmpty(context.getReducedContinuationMachineBeforeSkuMap())
                && context.getReducedContinuationMachineBeforeSkuMap().containsKey(result.getLhMachineCode());
        Integer releaseBoundaryShiftIndex =
                context.getContinuousReducedMachineReleaseBoundaryShiftIndex(result.getLhMachineCode());
        int lastPositivePosition = -1;
        if (reducedMachine && Objects.isNull(releaseBoundaryShiftIndex)) {
            for (int position = 0; position < shifts.size(); position++) {
                Integer qty = decisionPlanQtyMap.get(shifts.get(position).getShiftIndex());
                if (Objects.nonNull(qty) && qty > 0) {
                    lastPositivePosition = position;
                }
            }
        }
        boolean adjusted = false;
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            LocalDate workDate = resolveShiftWorkDate(shift);
            boolean stopHold = context.isContinuousStopHoldShift(
                    result.getLhMachineCode(), workDate, shift.getShiftIndex());
            // 优先使用真实降模决策登记的班次边界；兼容旧入口未登记边界时才使用本轮调整前计划量推导。
            boolean afterReleaseBoundary = reducedMachine
                    && (Objects.nonNull(releaseBoundaryShiftIndex)
                    ? shift.getShiftIndex() > releaseBoundaryShiftIndex : position > lastPositivePosition);
            // 同物料多机台收尾：下机机台的收尾补满夜班按 spec 保留，降模释放边界不得回收补满夜班；
            // 停产保机日期仍优先于补满，补满夜班不得穿透维护停产。
            if (afterReleaseBoundary && !stopHold
                    && isEndingFillAnalysisShift(result, shift.getShiftIndex())) {
                log.info("同物料多机台收尾下机机台补满夜班保留, materialCode: {}, machineCode: {}, "
                                + "shiftIndex: {}, 原因: 主销/常规收尾补满夜班按spec保留，释放边界不回收",
                        result.getMaterialCode(), result.getLhMachineCode(), shift.getShiftIndex());
                continue;
            }
            if (!stopHold && !afterReleaseBoundary) {
                continue;
            }
            setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
            // 停产保机/释放边界置零后，清理此前收尾补满写入的“补量”备注，只保留保机原因。
            ShiftFieldUtil.removeShiftAnalysis(result, shift.getShiftIndex(), ENDING_FILL_ANALYSIS);
            // 错峰后延写入的“错峰后延补量”备注同样在置零时清理，避免残留对账信息。
            // 班次被降模/释放置零后，“换胶囊”备注已不代表真实换胶囊班次，必须一并清理，
            // 避免出现“零量班次仍备注换胶囊”的虚假记录（如 3302001761/K2016 class7）。
            ShiftFieldUtil.removeShiftAnalysis(
                    result, shift.getShiftIndex(), CapsuleReplacementRuleService.CAPSULE_REPLACEMENT_ANALYSIS);
            if (stopHold) {
                ShiftFieldUtil.appendShiftAnalysis(
                        result, shift.getShiftIndex(),
                        ShiftFieldUtil.CONTINUOUS_STOP_HOLD_ANALYSIS);
            }
            adjusted = true;
            // 该业务日结果已无正计划班次时，回滚补满登记的机台统计，避免后续收尾补满被结构机台数误拦
            if (!isMachineStillScheduledOnWorkDate(context, shifts, result, workDate)) {
                context.removeScheduledMachine(workDate, result.getStructureName(), result.getMaterialCode(),
                        result.getProductStatus(), result.getLhMachineCode());
            }
        }
        if (adjusted) {
            // 置零后先移除残留的收尾补满允许超量登记，最终由组级重算按最终量统一恢复
            context.getEndingFillAllowedOverQtyMap().remove(result);
            refreshResultSummary(context, result, shifts);
        }
        if (context.isContinuousStopHoldMachine(result.getLhMachineCode())) {
            extendContinuousStopHoldOccupancyToWindowEnd(context, result, shifts);
        }
    }

    /**
     * 判断指定班次是否带有收尾补满“补量”备注。
     *
     * @param result 排程结果
     * @param shiftIndex 班次序号
     * @return true-该班次由收尾补满规则新增计划量
     */
    private boolean isEndingFillAnalysisShift(LhScheduleResult result, int shiftIndex) {
        if (Objects.isNull(result)) {
            return false;
        }
        String analysis = ShiftFieldUtil.getShiftAnalysis(result, shiftIndex);
        return StringUtils.contains(analysis, ENDING_FILL_ANALYSIS);
    }

    /**
     * 判断指定机台在该业务日是否仍存在正计划班次。
     * <p>用于停产保机/释放边界置零后判断是否回滚已排机台统计，
     * 同机台同结构的其他结果仍有量时不允许回滚，避免机台数统计漏计。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param zeroedResult 被置零的续作结果
     * @param workDate 业务日期
     * @return true-该机台该业务日仍有正计划班次；false-已无正计划班次
     */
    private boolean isMachineStillScheduledOnWorkDate(LhScheduleContext context,
                                                      List<LhShiftConfigVO> shifts,
                                                      LhScheduleResult zeroedResult,
                                                      LocalDate workDate) {
        return resultSupport.isMachineStillScheduledOnWorkDate(context, shifts, zeroedResult, workDate);
    }

    /**
     * 将当前仍在停产保机的机台资源占用延续到窗口末班。
     * <p>有历史产量的结果保留原班次量，只延长机台/模具占用结束时间；整窗零量结果同时补齐零量续作状态。</p>
     *
     * @param context 排程上下文
     * @param result 停产保机结果
     * @param shifts 排程窗口班次
     */
    private void extendContinuousStopHoldOccupancyToWindowEnd(LhScheduleContext context,
                                                              LhScheduleResult result,
                                                              List<LhShiftConfigVO> shifts) {
        resultSupport.extendContinuousStopHoldOccupancyToWindowEnd(context, result, shifts);
    }

    /**
     * 保留整个窗口均为零产量的停产保机续作结果。
     *
     * @param context 排程上下文
     * @param result 停产保机结果
     * @param shifts 排程窗口班次
     */
    private void retainContinuousStopHoldZeroResult(LhScheduleContext context,
                                                    LhScheduleResult result,
                                                    List<LhShiftConfigVO> shifts) {
        resultSupport.retainContinuousStopHoldZeroResult(context, result, shifts);
    }

    /**
     * SKU收尾特殊补满。
     * <p>仅当SKU为收尾、月计划排产类型为主销或常规、运行态共用胎胚、胎胚收尾标识为0、
     * 机台真实收尾时间晚于业务日20:00，且结构已排机台数未达到月计划结构机台数时，
     * 才允许补满当天中班和下一个晚班。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param sku 来源SKU
     * @param shifts 排程窗口班次
     */
    private void applyEndingFillIfNecessary(LhScheduleContext context,
                                            LhScheduleResult result,
                                            SkuScheduleDTO sku,
                                            List<LhShiftConfigVO> shifts) {
        if (this.isContinuationRemainderFinish(context, sku, Collections.singletonList(result))) {
            return;
        }
        if (!isEndingFillCandidate(context, result, sku, shifts)) {
            return;
        }
        // 收尾标签只表示预计可在窗口内完成；补量前必须按物料+产品状态确认真实硫化余量已经排完。
        if (!this.isActualSurplusEndingForFill(context, sku)) {
            return;
        }
        // 只在确认属于主销/常规收尾补满候选后检查开关，关闭时不修改班次量、结构机台统计和允许超量。
        if (!isEndingAutoFillEnabled(context)) {
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, productionType: {}, "
                            + "embryoCode: {}, 原因: 收尾自动补量开关已关闭",
                    sku.getMaterialCode(), result.getLhMachineCode(), sku.getProductionType(), sku.getEmbryoCode());
            return;
        }
        // 收尾补满只允许运行态共用胎胚触发，单胎胚或动态剔除后转单胎胚的SKU继续严格按收尾目标量控制。
        if (!isRuntimeSharedEmbryoForEndingFill(context, sku)) {
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, productionType: {}, embryoCode: {}, "
                            + "activeSkuList: {}, 原因: 非运行态共用胎胚",
                    sku.getMaterialCode(), result.getLhMachineCode(), sku.getProductionType(), sku.getEmbryoCode(),
                    resolveActiveEmbryoSkuList(context, sku));
            return;
        }
        // 胎胚收尾标识来自基础数据上下文，缺失或非0均视为胎胚不在机，避免收尾补满误超排。
        if (!isEmbryoOnMachineForEndingFill(context, sku)) {
            Integer embryoEndingFlag = resolveEmbryoEndingFlag(context, sku);
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, productionType: {}, embryoCode: {}, "
                            + "embryoEndingFlag: {}, 原因: 胎胚未判定为在机",
                    sku.getMaterialCode(), result.getLhMachineCode(), sku.getProductionType(), sku.getEmbryoCode(),
                    embryoEndingFlag);
            return;
        }
        int lastShiftIndex = resolveLastPlannedShiftIndex(result);
        LhShiftConfigVO endingShift = findShiftByIndex(shifts, lastShiftIndex);
        LhShiftConfigVO nextShift = findShiftByIndex(shifts, lastShiftIndex + 1);
        // 补满目标班次：前一中班（可空）+ 夜班；夜班可能是下一班次，也可能是收尾本身所在班次。
        LhShiftConfigVO fillAfternoonShift = null;
        LhShiftConfigVO fillNightShift = null;
        Date endingTime = null;
        if (isAfternoonToNightShift(endingShift, nextShift)) {
            // 场景一：最后有量班次为中班，且下一班为夜班；收尾时间需严格晚于20:00，补满中班与下一夜班。
            fillAfternoonShift = endingShift;
            fillNightShift = nextShift;
            endingTime = result.getSpecEndTime();
            if (Objects.isNull(endingTime)) {
                endingTime = ShiftFieldUtil.getShiftEndTime(result, fillAfternoonShift.getShiftIndex());
            }
            if (!isAfterEndingFillThreshold(endingTime)) {
                return;
            }
        } else if (Objects.nonNull(endingShift) && endingShift.isNightShift()) {
            // 场景二：收尾已落在夜班内（夜班为最后有量班次且未满）。
            // 夜班期间本身就处于“中班20:00之后至晚班期间”，无需再按具体结束时刻判断；
            // 补满前一中班（若未满）与当前夜班，使收尾在当晚夜班内拉满。
            fillNightShift = endingShift;
            LhShiftConfigVO previousShift = findShiftByIndex(shifts, lastShiftIndex - 1);
            if (Objects.nonNull(previousShift)
                    && StringUtils.equals(ShiftEnum.AFTERNOON_SHIFT.getCode(), previousShift.getShiftType())) {
                fillAfternoonShift = previousShift;
            }
            endingTime = result.getSpecEndTime();
            if (Objects.isNull(endingTime)) {
                endingTime = ShiftFieldUtil.getShiftEndTime(result, endingShift.getShiftIndex());
            }
        } else {
            return;
        }
        // 结构机台数按补满动作的中班业务日统计；无中班可补时按夜班业务日统计。
        LocalDate businessDate = resolveShiftWorkDate(
                Objects.nonNull(fillAfternoonShift) ? fillAfternoonShift : fillNightShift);
        int planMachineCount = context.getStructurePlanMachineCount(businessDate, sku.getStructureName());
        int scheduledMachineCount = context.getEffectiveStructureScheduledMachineCount(
                businessDate, sku.getStructureName());
        if (planMachineCount <= 0 || scheduledMachineCount >= planMachineCount) {
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, businessDate: {}, structureName: {}, "
                            + "planMachineCount: {}, scheduledMachineCount: {}, endingTime: {}",
                    result.getMaterialCode(), result.getLhMachineCode(), businessDate, sku.getStructureName(),
                    planMachineCount, scheduledMachineCount, LhScheduleTimeUtil.formatDateTime(endingTime));
            return;
        }
        if (Objects.nonNull(fillAfternoonShift)
                && isMachineShiftOccupiedByOtherSku(context, sku, result, fillAfternoonShift)) {
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, businessDate: {}, afternoonShift: {}, "
                            + "原因: 中班已被其他SKU占用",
                    result.getMaterialCode(), result.getLhMachineCode(), businessDate,
                    fillAfternoonShift.getShiftIndex());
            return;
        }
        if (isMachineShiftOccupiedByOtherSku(context, sku, result, fillNightShift)) {
            log.info("SKU收尾补满跳过, materialCode: {}, machineCode: {}, businessDate: {}, nightShift: {}, "
                            + "原因: 夜班已被其他SKU占用",
                    result.getMaterialCode(), result.getLhMachineCode(), businessDate,
                    fillNightShift.getShiftIndex());
            return;
        }
        // 记录补满前该机台结果量（同一结果只保留首次基准），供多机台组级允许超量重算识别本次补满新增量
        context.getEndingFillBeforeQtyMap().putIfAbsent(result, ShiftFieldUtil.resolveScheduledQty(result));
        context.getEndingFillAllowedOverQtyMap().remove(result);
        int filledQty = fillEndingShifts(context, result, fillAfternoonShift, fillNightShift);
        context.recordScheduledMachine(businessDate, sku.getStructureName(), sku.getMaterialCode(),
                sku.getProductStatus(),
                result.getLhMachineCode());
        refreshResultSummary(context, result, shifts);
        // 补满后同步机台收尾时间，避免后续错峰后延、换模预演和换活字块开产判断读到未后延的旧收尾时间
        syncMachineEstimatedEndTime(context, result);
        int allowedOverQty = recordEndingFillAllowedOverQty(context, result, filledQty);
        if (filledQty <= 0 && allowedOverQty <= 0) {
            return;
        }
        log.info("SKU收尾补满完成, materialCode: {}, machineCode: {}, productionType: {}, embryoCode: {}, "
                        + "businessDate: {}, structureName: {}, "
                        + "planMachineCount: {}, scheduledMachineCountBefore: {}, scheduledMachineCountAfter: {}, "
                        + "endingTime: {}, 本次补量: {}, 允许超量: {}",
                result.getMaterialCode(), result.getLhMachineCode(), sku.getProductionType(), sku.getEmbryoCode(),
                businessDate, sku.getStructureName(), planMachineCount, scheduledMachineCount,
                context.getEffectiveStructureScheduledMachineCount(businessDate, sku.getStructureName()),
                LhScheduleTimeUtil.formatDateTime(endingTime), filledQty, allowedOverQty);
    }

    /**
     * 登记SKU收尾补满允许超目标量。
     * <p>先按本次实际补满新增量登记，后续由组级重算统一收敛：多机台同SKU场景下
     * 单条机台结果量通常小于SKU总目标量，不能再按“结果量-目标量”登记，否则补满新增量会漏记；
     * 同一结果重复收敛时旧值先被清理，避免账本少扣或重复累加。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param filledQty 本次实际补满新增量
     * @return 本次登记的允许超目标量
     */
    private int recordEndingFillAllowedOverQty(LhScheduleContext context,
                                               LhScheduleResult result,
                                               int filledQty) {
        if (Objects.isNull(context) || Objects.isNull(result)) {
            return 0;
        }
        if (filledQty <= 0) {
            context.getEndingFillAllowedOverQtyMap().remove(result);
            return 0;
        }
        context.getEndingFillAllowedOverQtyMap().put(result, filledQty);
        return filledQty;
    }

    /**
     * 按同SKU结果组重算主销/常规SKU收尾补满允许超量。
     * <p>收尾补满允许超量必须与组级最终量口径一致：先汇总各机台本次实际保留的补满新增量，
     * 再与“组最终总量-收尾目标量-共用胎胚错峰后延已豁免量”取小。
     * 这样既能避免多机台场景补满新增量漏记，也能避免目标内补量或错峰后延额度已覆盖时重复豁免账本。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @param skuResults 同SKU续作结果集合
     */
    private void recomputeEndingFillAllowedOverQty(LhScheduleContext context,
                                                   SkuScheduleDTO sourceSku,
                                                   List<LhScheduleResult> skuResults) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || CollectionUtils.isEmpty(skuResults)) {
            return;
        }
        Map<LhScheduleResult, Integer> beforeQtyMap = context.getEndingFillBeforeQtyMap();
        Map<LhScheduleResult, Integer> staggerAllowedOverQtyMap =
                context.getSharedEmbryoEndingStaggerAllowedOverQtyMap();
        int totalFinalQty = 0;
        int totalFillDelta = 0;
        int totalStaggerAllowedQty = 0;
        Map<LhScheduleResult, Integer> fillDeltaMap =
                new IdentityHashMap<LhScheduleResult, Integer>(skuResults.size());
        for (LhScheduleResult result : skuResults) {
            if (Objects.isNull(result)) {
                continue;
            }
            int finalQty = ShiftFieldUtil.resolveScheduledQty(result);
            // 无补满基准量的机台按最终量处理，补满新增量为0
            int beforeQty = Objects.isNull(beforeQtyMap) ? finalQty : beforeQtyMap.getOrDefault(result, finalQty);
            int fillDelta = Math.max(0, finalQty - beforeQty);
            totalFinalQty += finalQty;
            totalFillDelta += fillDelta;
            fillDeltaMap.put(result, fillDelta);
            if (!CollectionUtils.isEmpty(staggerAllowedOverQtyMap)) {
                Integer staggerAllowedQty = staggerAllowedOverQtyMap.get(result);
                if (Objects.nonNull(staggerAllowedQty) && staggerAllowedQty > 0) {
                    totalStaggerAllowedQty += staggerAllowedQty;
                }
            }
        }
        if (totalFillDelta <= 0) {
            clearEndingFillAllowedOverQty(context, skuResults);
            return;
        }
        int targetQty = Math.max(0, sourceSku.resolveTargetScheduleQty());
        // 允许超量=min(本次补满新增量, 组最终总量-收尾目标量-错峰后延已豁免量)
        int allowedOverQty = Math.min(totalFillDelta,
                Math.max(0, totalFinalQty - targetQty - totalStaggerAllowedQty));
        if (allowedOverQty <= 0) {
            clearEndingFillAllowedOverQty(context, skuResults);
            return;
        }
        // 按各机台本次补满新增量占比分摊组级允许超量，余数按顺序补齐，保证总额与组级口径一致
        Map<LhScheduleResult, Integer> shareMap =
                new IdentityHashMap<LhScheduleResult, Integer>(skuResults.size());
        int shareSum = 0;
        for (Map.Entry<LhScheduleResult, Integer> entry : fillDeltaMap.entrySet()) {
            int fillDelta = entry.getValue();
            if (fillDelta <= 0) {
                continue;
            }
            int share = (int) ((long) allowedOverQty * fillDelta / totalFillDelta);
            shareMap.put(entry.getKey(), share);
            shareSum += share;
        }
        int remainder = allowedOverQty - shareSum;
        for (Map.Entry<LhScheduleResult, Integer> entry : fillDeltaMap.entrySet()) {
            if (remainder <= 0) {
                break;
            }
            if (entry.getValue() <= 0) {
                continue;
            }
            shareMap.put(entry.getKey(), shareMap.get(entry.getKey()) + 1);
            remainder--;
        }
        for (LhScheduleResult result : skuResults) {
            Integer share = shareMap.get(result);
            if (Objects.isNull(share) || share <= 0) {
                context.getEndingFillAllowedOverQtyMap().remove(result);
            } else {
                context.getEndingFillAllowedOverQtyMap().put(result, share);
            }
        }
        log.info("SKU收尾补满允许超量组级重算, materialCode: {}, 目标量: {}, 组最终总量: {}, "
                        + "本次补满新增量: {}, 错峰后延已豁免量: {}, 重算后允许超量: {}",
                sourceSku.getMaterialCode(), targetQty, totalFinalQty, totalFillDelta,
                totalStaggerAllowedQty, allowedOverQty);
    }

    /**
     * 清理同SKU结果组的收尾补满允许超量登记。
     *
     * @param context 排程上下文
     * @param skuResults 同SKU续作结果集合
     */
    private void clearEndingFillAllowedOverQty(LhScheduleContext context,
                                               List<LhScheduleResult> skuResults) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(skuResults)) {
            return;
        }
        for (LhScheduleResult result : skuResults) {
            if (Objects.nonNull(result)) {
                context.getEndingFillAllowedOverQtyMap().remove(result);
            }
        }
    }

    /**
     * 判断续作结果是否进入SKU收尾补满候选。
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param sku 来源SKU
     * @param shifts 排程窗口班次
     * @return true-候选；false-不处理
     */
    private boolean isEndingFillCandidate(LhScheduleContext context,
                                          LhScheduleResult result,
                                          SkuScheduleDTO sku,
                                          List<LhShiftConfigVO> shifts) {
        return Objects.nonNull(context)
                && Objects.nonNull(result)
                && Objects.nonNull(sku)
                && !CollectionUtils.isEmpty(shifts)
                && isEndingFillProductionType(sku.getProductionType())
                && StringUtils.equals(SkuTagEnum.ENDING.getCode(), sku.getSkuTag())
                && StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), result.getScheduleType())
                && StringUtils.isNotEmpty(sku.getStructureName())
                && StringUtils.isNotEmpty(result.getLhMachineCode());
    }

    /**
     * 判断当前物料和产品状态是否已经形成真实余量收尾，允许进入收尾补满。
     *
     * <p>预计收尾标签可能在排产前生成，但续作降模、换胶囊和日标准收敛后，同组实际计划量仍可能
     * 小于最终收尾目标。只有当前批次同物料、同产品状态全部结果量已经达到最终收尾目标，才允许
     * 追加“补量”和允许超量，避免未排完余量时提前补量并触发下机。</p>
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return true-真实余量已经排完；false-仍有严格目标剩余量
     */
    private boolean isActualSurplusEndingForFill(LhScheduleContext context,
                                                  SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return false;
        }
        int finalEndingTargetQty = this.getTargetScheduleQtyResolver()
                .resolveFinalEndingTargetQtyByStaticRelation(context, sku);
        int actualScheduledQty = this.resolveScheduledQtyByMaterialStatus(context, sku);
        boolean actualSurplusEnding = finalEndingTargetQty > 0
                && actualScheduledQty >= finalEndingTargetQty;
        if (!actualSurplusEnding) {
            log.info("SKU收尾补满跳过, batchNo: {}, scheduleDate: {}, materialCode: {}, productStatus: {}, "
                            + "actualScheduledQty: {}, finalEndingTargetQty: {}, remainingTargetQty: {}, "
                            + "原因: 同物料同产品状态真实硫化余量尚未排完",
                    context.getBatchNo(), context.getScheduleDate(), sku.getMaterialCode(),
                    sku.getProductStatus(), actualScheduledQty, finalEndingTargetQty,
                    Math.max(0, finalEndingTargetQty - actualScheduledQty));
        }
        return actualSurplusEnding;
    }

    /**
     * 判断月计划排产类型是否允许进入SKU收尾补满。
     *
     * @param productionType 月计划排产类型
     * @return true-主销或常规产品；false-其他产品类型
     */
    private boolean isEndingFillProductionType(String productionType) {
        return StringUtils.equals(MAIN_SALE_PRODUCTION_TYPE, productionType)
                || StringUtils.equals(REGULAR_PRODUCTION_TYPE, productionType);
    }

    /**
     * 统一判断收尾自动补量开关。
     * <p>生产入口优先使用已经严格校验的配置快照；单元测试等未挂载快照的上下文，</p>
     * <p>则复用上下文参数读取并按默认1处理，保持原有行为。</p>
     *
     * @param context 排程上下文
     * @return true-允许自动补量；false-不允许自动补量
     */
    private boolean isEndingAutoFillEnabled(LhScheduleContext context) {
        if (Objects.isNull(context)) {
            return LhScheduleConstant.ENDING_AUTO_FILL_ENABLED == 1;
        }
        if (Objects.nonNull(context.getScheduleConfig())) {
            return context.getScheduleConfig().isEndingAutoFillEnabled();
        }
        return context.getParamIntValue(LhScheduleParamConstant.ENDING_AUTO_FILL_ENABLED,
                LhScheduleConstant.ENDING_AUTO_FILL_ENABLED) != 0;
    }

    /**
     * 判断SKU是否满足收尾补满的运行态共用胎胚条件。
     *
     * <p>共用胎胚必须以本轮排程仍有效参与排产的SKU集合为准，不能只看月计划静态关系；
     * 当共用胎胚组内其他SKU已收尾、未排或被动态剔除后，当前SKU应回到普通收尾严格目标量控制。</p>
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return true-当前胎胚仍存在多个有效SKU；false-单胎胚或无法识别为运行态共用胎胚
     */
    private boolean isRuntimeSharedEmbryoForEndingFill(LhScheduleContext context, SkuScheduleDTO sku) {
        return getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku);
    }

    /**
     * 判断胎胚是否满足收尾补满的在机条件。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return true-胎胚收尾标识为0；false-标识缺失或非0
     */
    private boolean isEmbryoOnMachineForEndingFill(LhScheduleContext context, SkuScheduleDTO sku) {
        Integer embryoEndingFlag = resolveEmbryoEndingFlag(context, sku);
        return Integer.valueOf(EMBRYO_ON_MACHINE_ENDING_FLAG).equals(embryoEndingFlag);
    }

    /**
     * 从排程上下文解析胎胚收尾标识。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return 胎胚收尾标识；缺失时返回null
     */
    private Integer resolveEmbryoEndingFlag(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getEmbryoCode())
                || CollectionUtils.isEmpty(context.getEmbryoEndingFlagMap())) {
            return null;
        }
        return context.getEmbryoEndingFlagMap().get(sku.getEmbryoCode());
    }

    /**
     * 获取当前胎胚的运行态有效SKU集合。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return 当前胎胚有效SKU集合；缺失时返回空集合
     */
    private List<String> resolveActiveEmbryoSkuList(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getEmbryoCode())
                || CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            return Collections.emptyList();
        }
        List<String> activeSkuList = context.getActiveEmbryoSkuMap().get(sku.getEmbryoCode());
        return CollectionUtils.isEmpty(activeSkuList) ? Collections.emptyList() : activeSkuList;
    }

    /**
     * 判断SKU收尾时间是否严格晚于20:00。
     *
     * @param endingTime 收尾时间
     * @return true-晚于20:00；false-不满足
     */
    private boolean isAfterEndingFillThreshold(Date endingTime) {
        if (Objects.isNull(endingTime)) {
            return false;
        }
        LocalTime endingLocalTime = endingTime.toInstant()
                .atZone(ZoneId.systemDefault()).toLocalTime();
        return endingLocalTime.isAfter(ENDING_FILL_THRESHOLD_TIME);
    }

    /**
     * 判断是否为中班后紧接晚班。
     *
     * @param currentShift 当前最后有量班次
     * @param nextShift 下一班次
     * @return true-中班后接晚班；false-不满足
     */
    private boolean isAfternoonToNightShift(LhShiftConfigVO currentShift, LhShiftConfigVO nextShift) {
        return Objects.nonNull(currentShift)
                && Objects.nonNull(nextShift)
                && StringUtils.equals(ShiftEnum.AFTERNOON_SHIFT.getCode(), currentShift.getShiftType())
                && nextShift.isNightShift();
    }

    /**
     * 补满SKU收尾当前中班和下一晚班。
     * <p>中班可空：收尾已落在夜班内时只补当前夜班（无前一中班或前一班非中班）。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param currentShift 前一中班，可空
     * @param nextShift 夜班（收尾所在班次或下一班次）
     * @return 本次补满新增计划量；0-无可补产能
     */
    private int fillEndingShifts(LhScheduleContext context,
                                 LhScheduleResult result,
                                 LhShiftConfigVO currentShift,
                                 LhShiftConfigVO nextShift) {
        int currentBeforeQty = Objects.isNull(currentShift)
                ? 0 : resolveShiftPlanQty(result, currentShift.getShiftIndex());
        int currentShiftCapacity = Objects.isNull(currentShift)
                ? 0 : calculateResultShiftCapacity(context, result, currentShift);
        int nextBeforeQty = resolveShiftPlanQty(result, nextShift.getShiftIndex());
        int nextShiftCapacity = calculateResultShiftCapacity(context, result, nextShift);
        int filledQty = 0;
        if (Objects.nonNull(currentShift) && currentShiftCapacity > currentBeforeQty) {
            int currentFillQty = capsuleReplacementRuleService.resolveActualPlanQty(
                    context, result, currentShift, currentShiftCapacity - currentBeforeQty,
                    currentShiftCapacity, currentShift.getShiftStartDateTime(),
                    "续作收尾当前班补满");
            Date currentStartTime = ShiftFieldUtil.getShiftStartTime(result, currentShift.getShiftIndex());
            setShiftPlanQty(result, currentShift.getShiftIndex(), currentBeforeQty + currentFillQty,
                    Objects.isNull(currentStartTime) ? currentShift.getShiftStartDateTime() : currentStartTime,
                    currentShift.getShiftEndDateTime());
            if (currentFillQty > 0) {
                // 中班实际补量成功后，班次原因分析追加“补量”，便于结果对账。
                ShiftFieldUtil.appendShiftAnalysis(
                        result, currentShift.getShiftIndex(), ENDING_FILL_ANALYSIS);
            }
            filledQty += currentFillQty;
        }
        if (nextShiftCapacity > nextBeforeQty) {
            int nextFillQty = capsuleReplacementRuleService.resolveActualPlanQty(
                    context, result, nextShift, nextShiftCapacity - nextBeforeQty,
                    nextShiftCapacity, nextShift.getShiftStartDateTime(),
                    "续作收尾下一班补满");
            setShiftPlanQty(result, nextShift.getShiftIndex(), nextBeforeQty + nextFillQty,
                    nextShift.getShiftStartDateTime(), nextShift.getShiftEndDateTime());
            if (nextFillQty > 0) {
                // 夜班实际补量成功后，班次原因分析追加“补量”，便于结果对账。
                ShiftFieldUtil.appendShiftAnalysis(
                        result, nextShift.getShiftIndex(), ENDING_FILL_ANALYSIS);
            }
            filledQty += nextFillQty;
        }
        log.info("SKU收尾补满判断, materialCode: {}, machineCode: {}, currentShift: {}, nextShift: {}, "
                        + "currentBeforeQty: {}, currentCapacity: {}, nextBeforeQty: {}, nextCapacity: {}, 本次补量: {}",
                result.getMaterialCode(), result.getLhMachineCode(),
                Objects.isNull(currentShift) ? null : currentShift.getShiftIndex(),
                nextShift.getShiftIndex(), currentBeforeQty, currentShiftCapacity, nextBeforeQty,
                nextShiftCapacity, filledQty);
        return filledQty;
    }

    /**
     * 构建结果班次计划量映射。
     *
     * @param result 排程结果
     * @param shifts 排程窗口班次
     * @return 班次计划量映射
     */
    private Map<Integer, Integer> buildResultShiftPlanQtyMap(LhScheduleResult result,
                                                              List<LhShiftConfigVO> shifts) {
        Map<Integer, Integer> planQtyMap = new LinkedHashMap<Integer, Integer>(shifts.size());
        for (LhShiftConfigVO shift : shifts) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            planQtyMap.put(shift.getShiftIndex(), Objects.isNull(planQty) ? 0 : Math.max(0, planQty));
        }
        return planQtyMap;
    }

    /**
     * 将日标准产量公式结果应用到续作结果。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 排程窗口班次
     * @param rawPlanQtyMap 修正前计划量
     * @param adjustedPlanQtyMap 修正后计划量
     * @param capacityBeforeReplacementMap 未扣除换胶囊损失的班次理论产能
     */
    private void applyDailyStandardShiftPlanQty(LhScheduleContext context,
                                                LhScheduleResult result,
                                                List<LhShiftConfigVO> shifts,
                                                Map<Integer, Integer> rawPlanQtyMap,
                                                Map<Integer, Integer> adjustedPlanQtyMap,
                                                Map<Integer, Integer> capacityBeforeReplacementMap) {
        int lhTimeSeconds = Objects.isNull(result.getLhTime()) ? 0 : Math.max(0, result.getLhTime());
        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                Objects.isNull(result.getMouldQty()) ? 0 : result.getMouldQty());
        for (LhShiftConfigVO shift : shifts) {
            int shiftIndex = shift.getShiftIndex();
            int beforeQty = rawPlanQtyMap.getOrDefault(shiftIndex, 0);
            int calculatedQty = adjustedPlanQtyMap.getOrDefault(shiftIndex, beforeQty);
            /*
             * 日标准公式可能保留当前实际量，也可能向理论产能补满。必须使用未含换胶囊损失的
             * 物理产能计算上限，再与公式量取小，避免对已经是14条的实际量再次扣成12条。
             */
            int capacityBeforeReplacement = capacityBeforeReplacementMap.getOrDefault(
                    shiftIndex, Math.max(0, calculatedQty));
            int capacityUpperLimit = capsuleReplacementRuleService.resolveReplacementShiftCapacityUpperLimit(
                    context, result, shift, capacityBeforeReplacement);
            int afterQty = Math.min(Math.max(0, calculatedQty), capacityUpperLimit);
            if (beforeQty == afterQty) {
                continue;
            }
            Date startTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            if (Objects.isNull(startTime)) {
                startTime = shift.getShiftStartDateTime();
            }
            Date endTime = null;
            if (afterQty > 0 && lhTimeSeconds > 0) {
                // 数量回裁后的结束时间沿用正式班产口径，首检独占区间仍由原分支保留。
                endTime = this.resolveResultShiftEndTime(context, result, shift, startTime, afterQty);
            }
            setShiftPlanQty(result, shiftIndex, afterQty, afterQty > 0 ? startTime : null, endTime);
        }
    }

    /**
     * 计算规格收尾时间（最后一个有计划量班次中，完成剩余量所需的时间点）
     *
     * @param context 排程上下文及已有资源状态
     * @param result 当前排程结果
     * @param shifts 本次完整班次窗口
     * @param lhTimeSeconds 硫化周期秒数
     * @param mouldQty 实际模具数量
     * @param isEnding 是否使用当前收尾上下文
     * @return 按当前物料及资源口径解析的结果
     */
    private Date calcSpecEndTime(LhScheduleContext context,
                                 LhScheduleResult result,
                                 List<LhShiftConfigVO> shifts,
                                 int lhTimeSeconds,
                                 int mouldQty,
                                 boolean isEnding) {
        return resultSupport.calcSpecEndTime(context, result, shifts, lhTimeSeconds, mouldQty, isEnding);
    }

    private int calcTotalPlanQty(LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        int total = 0;
        for (LhShiftConfigVO s : shifts) {
            Integer qty = ShiftFieldUtil.getShiftPlanQty(result, s.getShiftIndex());
            total += (qty != null ? qty : 0);
        }
        return total;
    }

    /**
     * 重新在班次间均衡分配计划量（用于allocateShiftPlanQty后续调整）
     */
    private void redistributeShiftQty(LhScheduleContext context, LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        redistributeShiftQty(context, result, shifts, ShiftFieldUtil.resolveScheduledQty(result));
    }

    /**
     * 按指定目标量重新在班次间均衡分配计划量。
     *
     * @param result 排程结果
     * @param shifts 班次列表
     * @param targetQty 目标计划量
     */
    private void redistributeShiftQty(LhScheduleContext context, LhScheduleResult result, List<LhShiftConfigVO> shifts, int targetQty) {
        if (CollectionUtils.isEmpty(shifts)) {
            return;
        }

        if (targetQty <= 0) {
            clearShiftPlanQty(result, shifts);
            refreshResultSummary(context, result, shifts);
            return;
        }

        if (result.getLhTime() == null || result.getLhTime() <= 0) {
            return;
        }

        int mouldQty = ShiftCapacityResolverUtil.resolveMachineMouldQty(
                result.getMouldQty() != null ? result.getMouldQty() : 0);
        int shiftCapacity = result.getSingleMouldShiftQty() != null ? result.getSingleMouldShiftQty() : 0;
        int remaining = targetQty;
        Date cursorStartTime = resolveRedistributeStartTime(result, shifts);
        List<MachineCleaningWindowDTO> cleaningWindowList = resolveEffectiveCleaningWindowList(
                context, result, resolveFirstPlannedShiftStartTime(result));
        List<MachineMaintenanceWindowDTO> maintenanceWindowList = resolveMachineMaintenanceWindowList(
                context, result.getLhMachineCode());
        int dryIceLossQty = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY);
        int dryIceDurationHours = context.getParamIntValue(
                LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        int plannedRepairFixedQty = context.getParamIntValue(
                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        // 续作跨日追加继续复用同一结构门控，防止后续业务日重新启用未配置结构的理论上限。
        Map<Integer, Integer> dailyStandardShiftCapacityMap = calculateDailyStandardShiftCapacityMap(
                context, result, shifts, cursorStartTime, shiftCapacity, result.getLhTime(), mouldQty,
                cleaningWindowList, maintenanceWindowList, "续作排产");

        for (LhShiftConfigVO shift : shifts) {
            if (remaining <= 0) {
                setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                continue;
            }
            if (cursorStartTime != null
                    && !cursorStartTime.before(shift.getShiftEndDateTime())
                    && shift != shifts.get(shifts.size() - 1)) {
                setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                continue;
            }
            ShiftProductionControlDTO control = ShiftProductionControlUtil.resolveEffectiveControl(context, shift, cursorStartTime);
            if (control == null || !control.isCanSchedule()) {
                setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                continue;
            }
            Date effectiveStartTime = control.getEffectiveStartTime();
            Date effectiveEndTime = control.getEffectiveEndTime();
            int shiftMaxQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                    context.getDevicePlanShutList(),
                    cleaningWindowList,
                    maintenanceWindowList,
                    result.getLhMachineCode(),
                    effectiveStartTime,
                    effectiveEndTime,
                    shiftCapacity,
                    result.getLhTime(),
                    mouldQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                    dryIceLossQty,
                    dryIceDurationHours,
                    shift,
                    configPlusShiftType,
                    result.getScheduleType(),
                    plannedRepairFixedQty);
            shiftMaxQty = ShiftProductionControlUtil.deductCapacityByControl(control, shiftMaxQty, mouldQty);
            shiftMaxQty = dailyStandardShiftCapacityMap.getOrDefault(shift.getShiftIndex(), shiftMaxQty);
            // 班次重分配不得突破正式落班时已经扣除换胶囊损失后的产能上限。
            shiftMaxQty = capsuleReplacementRuleService.resolveReplacementShiftCapacityUpperLimit(
                    context, result, shift, shiftMaxQty);
            if (shiftMaxQty <= 0) {
                setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                continue;
            }
            // 二次班次重分配必须复用统一目标量入口，胎胚库存精确硬目标允许奇数尾量落在最早可排班次。
            int shiftQty = getTargetScheduleQtyResolver().resolveAllocatedShiftQty(
                    context, result, Math.min(remaining, shiftMaxQty), shiftMaxQty, mouldQty,
                    cleaningWindowList, effectiveStartTime, effectiveEndTime);
            // 续作阶段也会重分配已换活字块结果，必须保留该次切换冻结的首班上限。
            shiftQty = ChangeoverFirstShiftQuantityPolicy.capTotal(context, result, shift, shiftQty);
            if (shiftQty <= 0) {
                setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
                continue;
            }
            shiftQty = writeContinuousShiftPlan(context, result, shift, cleaningWindowList, maintenanceWindowList,
                    effectiveStartTime, effectiveEndTime, shiftQty, shiftMaxQty);
            remaining -= shiftQty;
            cursorStartTime = effectiveEndTime;
        }
        refreshResultSummary(context, result, shifts);
        if (getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result)) {
            log.info("胎胚库存硬目标班次重分配完成, materialCode: {}, machineCode: {}, 原始目标量: {}, "
                            + "精确硬目标: {}, 模台数: {}, 最终排产量: {}, 班次分布: "
                            + "[class1={}, class2={}, class3={}, class4={}, class5={}, class6={}, class7={}, class8={}]",
                    result.getMaterialCode(), result.getLhMachineCode(), targetQty,
                    targetQty, mouldQty, ShiftFieldUtil.resolveScheduledQty(result),
                    ShiftFieldUtil.getShiftPlanQty(result, 1), ShiftFieldUtil.getShiftPlanQty(result, 2),
                    ShiftFieldUtil.getShiftPlanQty(result, 3), ShiftFieldUtil.getShiftPlanQty(result, 4),
                    ShiftFieldUtil.getShiftPlanQty(result, 5), ShiftFieldUtil.getShiftPlanQty(result, 6),
                    ShiftFieldUtil.getShiftPlanQty(result, 7), ShiftFieldUtil.getShiftPlanQty(result, 8));
        }
    }

    /**
     * 换活字块结果经过续作班次重分配后，同步SKU实际消费账本差额。
     * <p>换活字块在自身策略内已按初始结果扣减实际账本，后置班次重分配可能因日标准产量、
     * 清洗或维护窗口重新收敛最终量；这里仅把账本调整到最终有效结果量，避免影响dayN节奏账本。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param beforeRedistributeQty 重分配前结果量
     */
    private void syncTypeBlockProductionLedgerAfterRedistribute(LhScheduleContext context,
                                                                LhScheduleResult result,
                                                                int beforeRedistributeQty) {
        if (context == null || result == null || !"1".equals(result.getIsTypeBlock())) {
            return;
        }
        int afterRedistributeQty = ShiftFieldUtil.resolveScheduledQty(result);
        int diffQty = afterRedistributeQty - beforeRedistributeQty;
        if (diffQty == 0) {
            return;
        }
        SkuScheduleDTO sourceSku = requireContinuousPhaseSourceSku(context, result);
        if (diffQty > 0) {
            getTargetScheduleQtyResolver().deductProductionRemainingQty(
                    context, sourceSku, diffQty, "换活字块后置班次重分配", result.getLhMachineCode());
        } else {
            getTargetScheduleQtyResolver().restoreProductionRemainingQty(
                    context, sourceSku, Math.abs(diffQty), "换活字块后置班次重分配", result.getLhMachineCode());
        }
        log.info("换活字块后置班次重分配同步实际账本, materialCode: {}, machineCode: {}, 重分配前量: {}, "
                        + "重分配后量: {}, 差额: {}",
                result.getMaterialCode(), result.getLhMachineCode(), beforeRedistributeQty,
                afterRedistributeQty, diffQty);
    }

    /**
     * 获取结果当前的首个开产时间，供续作班次重分配时保留残班起点。
     *
     * @param result 排程结果
     * @param shifts 班次列表
     * @return 首个有效开产时间
     */
    private Date resolveRedistributeStartTime(LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        return capacitySupport.resolveRedistributeStartTime(result, shifts);
    }

    /**
     * 基于最终计划量复核续作结果收尾标记。
     * <p>口径：当日计划量 >= max(硫化余量, 胎胚库存)时记为收尾，否则记为正常。</p>
     *
     * @param context 排程上下文
     */
    /**
     * 基于最终计划量复核续作结果的运行态收尾标识（按物料编码汇总多机台排产量后统一判断）。
     * <p>该标识只写入结果行供排产过程中读取 isEnd 的既有逻辑使用，沿用胎胚库存硬目标口径；
     * 不落库，排产结束后由结果校验统一按硫化余量口径覆写。</p>
     *
     * @param context 排程上下文
     */
    private void refreshContinuousEndingFlagByResult(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        // 按续作业务分组统一复核，避免同物料但不同共享账本组互相串量。
        Map<String, Integer> groupTotalPlanQtyMap = new LinkedHashMap<>(16);
        Map<String, SkuScheduleDTO> groupSourceSkuMap = new LinkedHashMap<>(16);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isContinuousPhaseResult(result) || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            String groupKey = resolveContinuationGroupKey(context, result);
            int planQty = ShiftFieldUtil.resolveScheduledQty(result);
            groupTotalPlanQtyMap.merge(groupKey, planQty, Integer::sum);
            if (!groupSourceSkuMap.containsKey(groupKey)) {
                groupSourceSkuMap.put(groupKey, resolveResultSourceSku(context, result));
            }
        }
        // 基于分组汇总计划量统一设置同组结果的运行态收尾标识。
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isContinuousPhaseResult(result) || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            String groupKey = resolveContinuationGroupKey(context, result);
            int totalPlanQty = groupTotalPlanQtyMap.getOrDefault(groupKey, 0);
            SkuScheduleDTO sourceSku = groupSourceSkuMap.get(groupKey);
            // 已按节奏冻结时间下机的组保持分流身份；最终落库收尾仍由持久化按真实余量判断。
            boolean runtimeEnding = !context.getContinuationTimedReductionSkus().contains(sourceSku)
                    && endingJudgmentStrategy.isRuntimeEnding(context, sourceSku, totalPlanQty);
            result.setIsEnd(runtimeEnding ? "1" : "0");
        }
    }

    /**
     * 计算结果行收尾比较量（从SKU DTO取全量值，避免多机台分摊后偏小）。
     * <p>该比较量供同SKU多机台收尾错峰、降模保留等排产动作使用，不参与结果行 isEnd 判定；
     * isEnd 统一由 {@code IEndingJudgmentStrategy.isFinalEnding} 只按硫化余量判定。</p>
     * <p>仅收尾SKU才按共用胎胚规则（仅取硫化余量）；非收尾SKU继续按 MAX(余量, 胎胚库存)。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return 收尾比较量
     */
    private int resolveEndingDemandQty(LhScheduleContext context, LhScheduleResult result) {
        SkuScheduleDTO sku = resolveResultSourceSku(context, result);
        int surplusQty = sku != null ? Math.max(0, sku.getSurplusQty()) : 0;
        int embryoStock = sku != null ? Math.max(0, sku.getEmbryoStock()) : 0;
        // 仅收尾SKU才按共用胎胚规则（仅取硫化余量），非收尾SKU保持原口径
        if (sku != null
                && SkuTagEnum.ENDING.getCode().equals(sku.getSkuTag())
                && getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku)) {
            return surplusQty;
        }
        return Math.max(surplusQty, embryoStock);
    }

    /**
     * 清空结果行的班次计划量。
     *
     * @param result 排程结果
     * @param shifts 班次列表
     */
    private void clearShiftPlanQty(LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        for (LhShiftConfigVO shift : shifts) {
            setShiftPlanQty(result, shift.getShiftIndex(), 0, null, null);
        }
    }

    /**
     * 刷新结果行的汇总计划量和收尾时间。
     * <p>停产保机结果的结束时间表示机台和模具物理占用边界，不等同于最后正计划班次的生产完成时间。
     * 因此每次汇总后都必须恢复保机占用，避免最终日计划账本同步覆盖窗口末班边界。</p>
     *
     * @param result 排程结果
     * @param shifts 班次列表
     *
     * @param context 排程上下文及已有资源状态
     */
    private void refreshResultSummary(LhScheduleContext context, LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        resultSupport.refreshResultSummary(context, result, shifts);
    }

    /**
     * 补齐续作后置裁剪后缺失的班次结束时间。
     *
     * <p>账本回裁、日标准收敛和目标量收口都会写班次计划量。只要留下正量与开始时间，
     * 结束时间必须同步保留；这里按当前最终数量重新推导，避免有量无完工边界的数据进入S4.6。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param shifts 排程窗口班次
     * @param lhTimeSeconds 硫化周期秒数
     * @param mouldQty 机台模台数
     */
    private void synchronizeMissingShiftEndTimes(LhScheduleContext context,
                                                 LhScheduleResult result,
                                                 List<LhShiftConfigVO> shifts,
                                                 int lhTimeSeconds,
                                                 int mouldQty) {
        resultSupport.synchronizeMissingShiftEndTimes(context, result, shifts, lhTimeSeconds, mouldQty);
    }

    /**
     * 统一处理续作阶段零计划结果：
     * 1) 已登记停产保机的零量结果保留，并把资源占用结束时间延续到窗口末班；
     * 2) 其他零量结果清空完工时刻并从排程结果列表移除；
     * 3) 对真正移除的零量结果按物料去重写入/合并未排结果。
     *
     * @param context 排程上下文
     */
    private void finalizeZeroPlanContinuousResults(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        Map<String, Integer> zeroPlanQtyMap = new LinkedHashMap<>(8);
        Map<String, SkuScheduleDTO> zeroPlanSkuMap = new LinkedHashMap<>(8);
        List<LhScheduleResult> zeroPlanResults = new ArrayList<>(8);
        Set<String> processedGroupKeySet = new LinkedHashSet<String>(8);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            // 尚未执行新收尾计算时保留输入身份，最终扣账之后仍按原规则移除零量行。
            if (!context.isContinuousDailyQuotaSynced()
                    && (context.getSharedEmbryoStockEndingMachineQuotaMap().containsKey(result)
                    || context.getContinuationSurplusEndingAllocatedResults().contains(result)
                    || context.hasTimedMachineOffRequest(result))) {
                continue;
            }

            if (!isContinuousPhaseResult(result)) {
                continue;
            }
            if (result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0) {
                continue;
            }
            if (context.isContinuousStopHoldMachine(result.getLhMachineCode())) {
                retainContinuousStopHoldZeroResult(context, result, context.getScheduleWindowShifts());
                continue;
            }
            SkuScheduleDTO sourceSku = requireContinuousPhaseSourceSku(context, result);
            int firstOccupiedShiftIndex = resolveFirstOccupiedShiftIndex(result);
            int lastOccupiedShiftIndex = resolveLastOccupiedShiftIndex(result);
            ContinuationEndingAllocationSnapshot finish = context.getContinuationSurplusEndingSnapshotMap().get(result);
            boolean unfinished = (context.getSharedEmbryoStockEndingMachineQuotaMap().containsKey(result)
                    && Objects.nonNull(finish)
                    && finish.getFinishState() == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED)
                    || ContinuationSurplusCompletionSupport.isUnfinishedContinuation(context, result);
            // 公共未完成事实继续保留物理占用；删除零量生产行不等于发布空闲机台。
            if (!unfinished) {
                this.completeContinuousMachineOfflineDecision(
                        context, sourceSku, result, firstOccupiedShiftIndex,
                        lastOccupiedShiftIndex, "续作零结果收口");
                this.registerReleasedContinuousMachine(context, result.getLhMachineCode(), sourceSku.getMaterialCode(),
                        "零计划续作结果移除");
            }
            result.setSpecEndTime(null);
            result.setTdaySpecEndTime(null);
            zeroPlanResults.add(result);
            String groupKey = resolveContinuationGroupKey(context, result);
            if (sourceSku == null || StringUtils.isEmpty(groupKey) || !processedGroupKeySet.add(groupKey)) {
                continue;
            }
            int unscheduledQty = resolveRemainingUnscheduledQty(context, groupKey, sourceSku);
            if (unscheduledQty > 0) {
                String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                        sourceSku.getMaterialCode(), sourceSku.getProductStatus());
                zeroPlanQtyMap.merge(skuKey, unscheduledQty, Integer::sum);
                zeroPlanSkuMap.putIfAbsent(skuKey, sourceSku);
            } else {
                // 共用胎胚余量为0导致收尾目标量为0时，也写入未排记录
                appendSharedEmbryoZeroSurplusUnscheduledIfNecessary(context, sourceSku);
            }
        }
        for (Map.Entry<String, Integer> entry : zeroPlanQtyMap.entrySet()) {
            mergeUnscheduledResultBySku(context, zeroPlanSkuMap.get(entry.getKey()), entry.getValue());
        }
        if (!CollectionUtils.isEmpty(zeroPlanResults)) {
            context.getScheduleResultList().removeAll(zeroPlanResults);
            removeResultsFromMachineAssignments(context, zeroPlanResults);
        }
        normalizeUnscheduledResultsBySku(context);
    }

    /**
     * 回写多机台续作结果的SKU完整胎胚库存。
     * <p>同SKU多机台仅拆分排产量，不进入共用胎胚库存分摊。</p>
     *
     * @param context 排程上下文
     */
    private void retainMultiMachineEmbryoStock(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        // 按续作业务分组汇总结果，避免共享账本副本各自保留一份完整库存。
        Map<String, List<LhScheduleResult>> groupResultsMap = new LinkedHashMap<String, List<LhScheduleResult>>(16);
        Map<String, SkuScheduleDTO> groupSourceSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(16);
        List<String> groupOrder = new ArrayList<>(16);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isContinuousPhaseResult(result) || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            if (result.getDailyPlanQty() == null || result.getDailyPlanQty() <= 0) {
                continue;
            }
            SkuScheduleDTO sourceSku = requireContinuousPhaseSourceSku(context, result);
            if (sourceSku == null) {
                continue;
            }
            String groupKey = resolveContinuationGroupKey(context, result);
            if (!groupResultsMap.containsKey(groupKey)) {
                groupResultsMap.put(groupKey, new ArrayList<LhScheduleResult>());
                groupSourceSkuMap.put(groupKey, sourceSku);
                groupOrder.add(groupKey);
            }
            groupResultsMap.get(groupKey).add(result);
        }
        // 同一业务SKU的每条机台结果统一保留SKU级胎胚库存。
        for (String groupKey : groupOrder) {
            SkuScheduleDTO sourceSku = groupSourceSkuMap.get(groupKey);
            List<LhScheduleResult> materialResults = groupResultsMap.get(groupKey);
            if (materialResults.size() <= 1) {
                continue;
            }
            int totalEmbryoStock = Math.max(0, sourceSku.getEmbryoStock());
            // 同SKU多机台只拆分排产量，每条结果都保留SKU已分配的完整胎胚库存。
            LhMultiMachineDistributionUtil.retainFullEmbryoStockForSingleMaterial(
                    materialResults, totalEmbryoStock);
            log.debug("多机台续作胎胚库存完整回写完成, materialCode: {}, 机台数: {}, SKU胎胚库存: {}",
                    sourceSku.getMaterialCode(), materialResults.size(), totalEmbryoStock);
        }
    }

    /**
     * S4.4 结束后按最终有效续作结果二次回写机台状态。
     *
     * @param context 排程上下文
     */
    private void syncMachineStateAfterContinuousAdjust(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return;
        }
        Map<String, List<LhScheduleResult>> machineResultMap = context.getScheduleResultList().stream()
                .filter(result -> isEffectiveContinuousResult(context, result))
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        /*
         * 收集所有登记过续作身份的机台编码。续作 SKU 即使目标量被胎胚库存硬控为0、
         * 被精度强制下机或未生成有效结果，机台也必须统一释放，不能继续沿用初始收尾时间
         * 占用窗口；这里与 resetIdleMachineEndingTimeToWindowStart 同属一个释放判定骨架，
         * 不新增平行逻辑。
         */
        Set<String> continuousMachineCodeSet = new HashSet<String>(8);
        if (!CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
                if (Objects.nonNull(sku) && StringUtils.isNotEmpty(sku.getContinuousMachineCode())) {
                    continuousMachineCodeSet.add(sku.getContinuousMachineCode());
                }
            }
        }
        for (Map.Entry<String, MachineScheduleDTO> entry : context.getMachineScheduleMap().entrySet()) {
            String machineCode = entry.getKey();
            MachineScheduleDTO machine = entry.getValue();
            MachineCleaningWindowDTO onlySandBlastReleaseWindow = context
                    .getOnlySandBlastContinuationReleaseWindowMap().get(machineCode);
            if (Objects.nonNull(onlySandBlastReleaseWindow)) {
                this.applyOnlySandBlastReleasedMachineState(
                        context, machineCode, machine, onlySandBlastReleaseWindow);
                continue;
            }
            ContinuationTemporaryFaultTransferEvent faultTransferEvent = context
                    .getContinuationTemporaryFaultTransferEventMap().get(machineCode);
            if (Objects.nonNull(faultTransferEvent)) {
                this.applyTemporaryFaultReleasedMachineState(
                        context, machineCode, machine, faultTransferEvent);
                continue;
            }
            List<LhScheduleResult> machineResults = machineResultMap.get(machineCode);
            if (!CollectionUtils.isEmpty(machineResults)) {
                LhScheduleResult latestResult = machineResults.stream()
                        .max(Comparator.comparing(LhScheduleResult::getSpecEndTime))
                        .orElse(null);
                if (latestResult != null) {
                    LhScheduleResult previousResult = resolvePreviousMachineResult(machineResults, latestResult);
                    applyMachineStateFromResult(context, machine, latestResult, previousResult);
                    ContinuationEndingAllocationSnapshot endingSnapshot = context.getContinuationSurplusEndingSnapshotMap().get(latestResult);
                    if (Objects.nonNull(endingSnapshot) && Objects.nonNull(endingSnapshot.getReleaseTime())
                            && (Objects.isNull(machine.getEstimatedEndTime())
                            || endingSnapshot.getReleaseTime().after(machine.getEstimatedEndTime()))) {
                        // 真实生产结束与物理可交接分开保存，胶囊/单控/保机占用必须传给后续正式交替。
                        machine.setEstimatedEndTime(endingSnapshot.getReleaseTime());
                    }
                    if (Objects.nonNull(endingSnapshot)
                            && endingSnapshot.getFinishState() == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED) {
                        machine.setEnding(false);
                    }
                    continue;
                }
            }
            if (continuousMachineCodeSet.contains(machineCode)) {
                SkuScheduleDTO machineSku = this.resolveContinuationMachineSku(context, machineCode);
                if (Objects.nonNull(machineSku)
                        && this.shouldSkipInvalidWholeSingleControlContinuation(
                        context, machineSku, machineCode)) {
                    // 双模SKU单控整机因缺少配对侧被阻断时，机台仍保持原占用状态，禁止释放给其他SKU。
                    log.info("双模SKU单控整机续作条件不满足，跳过无结果机台释放, materialCode: {}, machineCode: {}",
                            machineSku.getMaterialCode(), machineCode);
                } else {
                    // 续作未形成有效结果：登记释放并回退到窗口首班，后续换活字块/新增按释放时间选机。
                    String materialCode = Objects.nonNull(machineSku) ? machineSku.getMaterialCode() : null;
                    this.registerReleasedContinuousMachine(
                            context, machineCode, materialCode, RELEASE_NO_EFFECTIVE_RESULT_REASON);
                }
            }
            this.restoreMachineStateFromInitial(context, machineCode, machine);
        }
    }

    /**
     * 回写仅喷砂主动下机后的机台运行态。
     * <p>旧SKU在cleanStartTime退出在机状态；离机模具的清洗不再占用机台，其他SKU可从该时刻
     * 参与选择，真实开产仍受原有换模、首检等硬约束限制。原物料保留为previousMaterial，供后续日志和交替计划追溯。</p>
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param machine 当前机台运行态
     * @param releaseWindow 仅喷砂释放窗口
     */
    private void applyOnlySandBlastReleasedMachineState(
            LhScheduleContext context,
            String machineCode,
            MachineScheduleDTO machine,
            MachineCleaningWindowDTO releaseWindow) {
        if (Objects.isNull(context) || Objects.isNull(machine)
                || Objects.isNull(releaseWindow)) {
            return;
        }
        MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machineCode);
        String releasedMaterialCode = Objects.nonNull(initialMachine)
                ? initialMachine.getCurrentMaterialCode() : machine.getCurrentMaterialCode();
        String releasedMaterialDesc = Objects.nonNull(initialMachine)
                ? initialMachine.getCurrentMaterialDesc() : machine.getCurrentMaterialDesc();
        machine.setPreviousMaterialCode(releasedMaterialCode);
        machine.setPreviousMaterialDesc(releasedMaterialDesc);
        machine.setCurrentMaterialCode(null);
        machine.setCurrentMaterialDesc(null);
        machine.setEstimatedEndTime(releaseWindow.getCleanStartTime());
        machine.setEnding(false);
        log.info("续作仅喷砂机台状态回写完成, machineCode: {}, releasedMaterialCode: {}, "
                        + "offlineTime: {}, machineReadyTime: {}, currentMaterialCleared: true",
                machineCode, releasedMaterialCode,
                LhScheduleTimeUtil.formatDateTime(releaseWindow.getCleanStartTime()),
                LhScheduleTimeUtil.formatDateTime(machine.getEstimatedEndTime()));
    }

    /**
     * 回写临时故障下机后的机台运行态。
     *
     * <p>旧物料和模具在故障开始时退出占用，机台从故障结束后的首个早班重新参与新增，
     * 原始故障窗口继续参与所有时间轴硬约束。</p>
     *
     * @param context 排程上下文
     * @param machineCode 原续作机台
     * @param machine 当前机台运行态
     * @param event 故障迁移事件
     */
    private void applyTemporaryFaultReleasedMachineState(
            LhScheduleContext context, String machineCode, MachineScheduleDTO machine,
            ContinuationTemporaryFaultTransferEvent event) {
        if (Objects.isNull(machine) || Objects.isNull(event)) {
            return;
        }
        MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machineCode);
        String releasedMaterialCode = Objects.nonNull(initialMachine)
                ? initialMachine.getCurrentMaterialCode() : machine.getCurrentMaterialCode();
        String releasedMaterialDesc = Objects.nonNull(initialMachine)
                ? initialMachine.getCurrentMaterialDesc() : machine.getCurrentMaterialDesc();
        machine.setPreviousMaterialCode(releasedMaterialCode);
        machine.setPreviousMaterialDesc(releasedMaterialDesc);
        machine.setCurrentMaterialCode(null);
        machine.setCurrentMaterialDesc(null);
        // 下机时刻用于释放原模具；机台恢复新增的时刻必须独立，夜班故障结束不能提前接料。
        Date machineReadyTime = LhScheduleTimeUtil.getMorningShiftStart(context, event.getFaultEndTime());
        if (machineReadyTime.before(event.getFaultEndTime())) {
            machineReadyTime = LhScheduleTimeUtil.addDays(machineReadyTime, 1);
        }
        machine.setEstimatedEndTime(machineReadyTime);
        machine.setEnding(false);
        log.info("续作临时故障机台状态回写完成, machineCode: {}, releasedMaterialCode: {}, "
                        + "offlineTime: {}, faultEndTime: {}, machineReadyTime: {}, currentMaterialCleared: true",
                machineCode, releasedMaterialCode,
                LhScheduleTimeUtil.formatDateTime(event.getFaultStartTime()),
                LhScheduleTimeUtil.formatDateTime(event.getFaultEndTime()),
                LhScheduleTimeUtil.formatDateTime(machineReadyTime));
    }

    /**
     * 根据续作机台编码反查该机台对应的续作SKU。
     *
     * @param context 排程上下文
     * @param machineCode 续作机台编码
     * @return 续作SKU；未匹配时返回 null
     */
    private SkuScheduleDTO resolveContinuationMachineSku(LhScheduleContext context, String machineCode) {
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            return null;
        }
        for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
            if (Objects.nonNull(sku)
                    && StringUtils.equals(machineCode, sku.getContinuousMachineCode())) {
                return sku;
            }
        }
        return null;
    }

    /**
     * 按最终续作结果同步日计划额度账本。
     * <p>续作结果会经历班次重分配、库存裁剪和降模处理，必须在收口后按最终班次量一次性扣账。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void syncContinuousDailyPlanQuota(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context == null || context.isContinuousDailyQuotaSynced()
                || CollectionUtils.isEmpty(context.getScheduleResultList())
                || CollectionUtils.isEmpty(shifts)) {
            return;
        }
        // 多机台续作扣账必须按“保留机台优先”的顺序处理：共享账本不足时，先让降模规则选中的
        // 保留机台（模具共用性/未来5天无计划时机台尺寸/清洗/胶囊/机台编码排序靠前）拿到剩余量，
        // 再裁剪应下机机台，
        // 避免按结果列表原始顺序裁剪导致应保留机台被清零、应下机机台反而满载（如 3302001761）。
        List<LhScheduleResult> orderedResults = buildContinuousQuotaDeductOrder(context);
        for (LhScheduleResult result : orderedResults) {
            if (!isPureContinuousResult(result) || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            SkuScheduleDTO sku = resolveResultSourceSku(context, result);
            if (sku == null) {
                continue;
            }
            applyContinuousBlockToDailyQuota(context, sku, result, shifts);
        }
        context.setContinuousDailyQuotaSynced(true);
    }

    /**
     * 构建续作日计划账本扣减顺序：同SKU多机台组内按保留排序优先，组间保持原结果顺序。
     *
     * @param context 排程上下文
     * @return 按扣账顺序排列的续作结果列表
     */
    private List<LhScheduleResult> buildContinuousQuotaDeductOrder(LhScheduleContext context) {
        List<LhScheduleResult> orderedResults = new ArrayList<LhScheduleResult>(
                context.getScheduleResultList().size());
        // 先按原结果顺序收集同SKU多机台分组，保证SKU间处理顺序不变。
        Map<String, List<LhScheduleResult>> groupResultMap = new LinkedHashMap<String, List<LhScheduleResult>>(8);
        Map<String, SkuScheduleDTO> groupSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(8);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result) || StringUtils.isEmpty(result.getMaterialCode())) {
                orderedResults.add(result);
                continue;
            }
            SkuScheduleDTO sku = resolveResultSourceSku(context, result);
            if (sku == null) {
                orderedResults.add(result);
                continue;
            }
            String groupKey = buildReduceMouldGroupKey(result, sku);
            groupResultMap.computeIfAbsent(groupKey, key -> new ArrayList<LhScheduleResult>(4)).add(result);
            groupSkuMap.putIfAbsent(groupKey, sku);
        }
        for (Map.Entry<String, List<LhScheduleResult>> entry : groupResultMap.entrySet()) {
            List<LhScheduleResult> groupResults = entry.getValue();
            SkuScheduleDTO sku = groupSkuMap.get(entry.getKey());
            if (groupResults.size() > 1 && Objects.nonNull(sku)) {
                // 多机台组内复用最终降模保留排序，保证账本不足时先扣保留机台，
                // 避免后置扣账把已按前日交替关系释放的机台重新保留。
                groupResults.sort(buildContinuationReduceKeepComparator(context, sku));
            }
            orderedResults.addAll(groupResults);
        }
        return orderedResults;
    }

    /**
     * 续作机台无法满足窗口目标量时，生成新增规格补偿SKU交给S4.5继续换模补量。
     *
     * <p>补偿只处理同一日计划账本仍有剩余额度的 SKU。它不是新增业务需求，
     * 而是原续作机台产能不足或被释放后，转入 S4.5 重新选机/换模的补量入口。</p>
     *
     * <p>副作用：可能向 {@code context.newSpecSkuList} 追加补偿 SKU，并共享来源续作 SKU 的日计划账本。</p>
     *
     * @param context 排程上下文
     * @param lockedFormalSkuKeySet 同物料多状态续作已锁定原机台的正规SKU复合键
     */
    private void appendContinuousCompensationSkuList(LhScheduleContext context,
                                                      Set<String> lockedFormalSkuKeySet) {
        if (context == null) {
            return;
        }
        // 旧装机可能没有普通续作身份，先从明确喷砂来源关联已有需求，覆盖续作列表为空的场景。
        this.appendIdleSandBlastRecoveryCandidates(context);
        Set<SkuScheduleDTO> processedSkuSet = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(8));
        Set<String> processedLockedFormalSkuKeySet = new HashSet<String>(4);
        for (SkuScheduleDTO sourceSku : context.getContinuousSkuList()) {
            if (sourceSku == null || !processedSkuSet.add(sourceSku)) {
                continue;
            }
            if (sourceSku.isMountedSurplusContinuationOnly()) {
                this.appendOnlySandBlastCompensationSkuIfNecessary(context, sourceSku);
                continue;
            }
            LhUnscheduledResult skipped = unscheduledResultCollector.find(context, sourceSku);
            if (Objects.nonNull(skipped) && StringUtils.equals(
                    UnscheduledReasonEnum.SMALL_ENDING_SURPLUS.getCode(), skipped.getUnscheduledReasonCode())) {
                // 小余量已作出本轮不排决定，历史释放及普通增机均不能再次按归整目标生成补偿。
                log.info("续作小余量已列未排，跳过新增补偿, factoryCode: {}, batchNo: {}, materialCode: {}, "
                                + "productStatus: {}, unscheduledQty: {}",
                        context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                        sourceSku.getProductStatus(), skipped.getUnscheduledQty());
                continue;
            }
            if (StructureEndingContinuationPolicy.state(context, sourceSku) != null) {
                this.appendStructureEndingCompensation(context, sourceSku);
                continue;
            }
            if (context.isOriginalContinuationFinishSatisfied(sourceSku)) {
                log.info("续作原机已完成合法余量，跳过新增补偿, batchNo: {}, materialCode: {}, productStatus: {}",
                        context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus());
                continue;
            }
            if (this.appendPreviousAlternateCompensation(context, sourceSku)) {
                continue;
            }
            if (this.appendTemporaryFaultCompensationSkuIfNecessary(context, sourceSku)) {
                // 故障释放后剩余量必须优先进入历史目标机台尝试，失败后继续留在普通候选池。
                continue;
            }
            if (this.appendOnlySandBlastCompensationSkuIfNecessary(context, sourceSku)) {
                // 仅喷砂属于强制退出原机台，已独立按真实剩余量处理，禁止再受普通dayN增机门槛阻断或重复补偿。
                continue;
            }
            /*
             * 同物料试制/量试只是临时占用正规SKU当前续作机台，机台归属没有释放。
             * 因临时让量形成的正规剩余额度必须留到下一滚动窗口继续在原机台续作，
             * 禁止把它误当成普通续作产能不足并送入S4.5重新选机/换模。
             */
            String normalizedSkuKey = this.buildNormalizedMaterialStatusKey(sourceSku);
            if (!CollectionUtils.isEmpty(lockedFormalSkuKeySet)
                    && lockedFormalSkuKeySet.contains(normalizedSkuKey)) {
                /*
                 * 同物料多机台续作会为各机台保留独立SKU对象，但日计划剩余仍是
                 * “物料+产品状态”组级账本。锁机未排量只能按复合键写入一次，禁止按机台副本重复累加。
                 */
                if (!processedLockedFormalSkuKeySet.add(normalizedSkuKey)) {
                    continue;
                }
                int remainingQty = SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap());
                if (remainingQty > 0) {
                    this.appendSameMaterialStatusContinuationUnscheduledResult(
                            context, sourceSku, remainingQty);
                }
                log.info("同物料多状态续作跳过新增机台补偿, factoryCode: {}, batchNo: {}, scheduleDate: {}, "
                                + "materialCode: {}, productStatus: {}, lockedMachineCode: {}, remainingQty: {}, reason: {}",
                        context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(),
                        sourceSku.getMaterialCode(), this.normalizeProductStatus(sourceSku.getProductStatus()),
                        sourceSku.getContinuousMachineCode(), remainingQty,
                        SAME_MATERIAL_STATUS_CONTINUATION_REASON);
                continue;
            }
            if (this.appendEndingDeferredCompensation(context, sourceSku)) {
                continue;
            }
            DailyMachineShortageQuotaPlan shortageQuotaPlan =
                    DailyMachineExpansionPlanner.prepareShortageQuota(context, sourceSku, "续作排产补偿");
            // 已发生逐日降模的分组，其最后释放日之前的高计划日由更多机台覆盖，
            // 补偿增机判断必须从最后释放日起重新评估，避免“先降模释放、再补偿加回”的机台回流重叠。
            LocalDate reducedGroupReleaseDate = resolveReducedGroupLastReleaseDate(context, sourceSku);
            // 已按完整当日目标确定减机，盘点损失不能在同一天触发补偿增机。
            final LocalDate releaseDay = reducedGroupReleaseDate;
            if (releaseDay != null && context.getTimedMachineOffRequests().stream().anyMatch(request ->
                    releaseDay.equals(request.getEarlyProductionDate())
                            && this.buildContinuationGroupKey(sourceSku).equals(this.buildContinuationGroupKey(request.getSourceSku()))
                            && request.getProfile().getOriginals().stream().map(context.getTimedMachineOffDecisionMap()::get)
                            .anyMatch(decision -> decision != null && decision.getEarlyReleaseStart() != null))) {
                reducedGroupReleaseDate = releaseDay.plusDays(1);
            }
            LocalDate firstAddMachineProductionDate =
                    resolveContinuationAddMachineProductionDate(context, sourceSku, reducedGroupReleaseDate);
            int activeMachineCount = resolveContinuousMachineCount(context, sourceSku);
            if (Objects.nonNull(reducedGroupReleaseDate)
                    && isReducedGroupDayNSatisfiedFromReleaseDate(
                    context, sourceSku, reducedGroupReleaseDate, activeMachineCount)) {
                log.info("续作降模后保留机台已满足释放日起dayN节奏，剩余余量留给后续滚动窗口, materialCode: {}, "
                                + "释放起始日: {}, 当前续作机台数: {}, 剩余目标量: {}, 剩余日计划: {}, reason: 降模与补偿不重叠",
                        sourceSku.getMaterialCode(), reducedGroupReleaseDate, activeMachineCount,
                        Math.max(0, sourceSku.getRemainingScheduleQty()),
                        SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap()));
                continue;
            }
            int addMachineDayPlanQty = resolveContinuationDayPlanQtyByDate(
                    context, sourceSku, firstAddMachineProductionDate);
            List<LhScheduleResult> continuousMachineResults = resolveContinuousMachineResults(context, sourceSku);
            int requiredMachineCount = resolveContinuationDayMinimumMachineCount(
                    context, sourceSku, firstAddMachineProductionDate, continuousMachineResults);
            int shortageMachineCount = Math.max(0, requiredMachineCount - activeMachineCount);
            // 普通补偿只补月计划缺口，欠产额外开机延后到置换结束。
            // 历史欠产不能在补偿阶段再次扩大台数或数量账本，零目标仍沿用原有收尾规则。
            if (isContinuationDayMachineCountSatisfied(
                    context, sourceSku, activeMachineCount, requiredMachineCount)) {
                log.info("续作加机台需求跳过，已有续作机台满足统一Map目标总机台数, materialCode: {}, "
                                + "当前续作机台数: {}, Map目标总机台数: {}, 缺口机台数: {}, 首次增机日: {}",
                        sourceSku.getMaterialCode(), activeMachineCount, requiredMachineCount,
                        shortageMachineCount, firstAddMachineProductionDate);
                continue;
            }
            int dayNShortageCompensationQty = resolveContinuationAddMachineCompensationQty(
                    context, sourceSku, firstAddMachineProductionDate, activeMachineCount);
            // 统一Map已明确存在机台缺口时必须进入新增链路；实际生产量仍由后续真实余量账本决定。
            // shortageMachineCount仅作为正向触发值，不写入计划量，也不改变日计划/目标量扣账语义。
            int expansionTriggerQty = this.resolveContinuousCompensationQty(
                    Math.max(dayNShortageCompensationQty, shortageMachineCount));
            logContinuousExpansionDecision(context, sourceSku, shortageQuotaPlan, expansionTriggerQty);
            if (expansionTriggerQty <= 0 || hasContinuousCompensationSku(context, sourceSku)) {
                continue;
            }
            int productionRemainingQty = this.resolveContinuousCompensationProductionQty(
                    context, sourceSku, expansionTriggerQty);
            if (productionRemainingQty <= 0) {
                log.info("续作加机台需求跳过，物料实际生产账本已无余量, materialCode: {}, "
                                + "首次增机日: {}, 增机触发差额: {}, 实际可生产余量: {}",
                        sourceSku.getMaterialCode(), firstAddMachineProductionDate,
                        expansionTriggerQty, productionRemainingQty);
                continue;
            }
            String preferredReleasedMachineCode =
                    this.resolvePreferredReleasedContinuousMachineCode(
                            context, sourceSku);
            SkuScheduleDTO compensationSku = copyContinuousCompensationSku(
                    context, sourceSku, productionRemainingQty, expansionTriggerQty,
                    firstAddMachineProductionDate, activeMachineCount,
                    requiredMachineCount, shortageMachineCount, addMachineDayPlanQty,
                    preferredReleasedMachineCode);
            /*
             * dayN 产能缺口只负责触发新增机台和限制新增台数，不能收敛“物料+产品状态”实际消费账本：
             * 否则 56-54=2 会被误当成整台机台的生产上限，新增机台只排2条首检便提前下机。
             * 窗口外首次增机日没有窗口内dayN补偿量，仍按数量策略解析真实剩余量；
             * 严格场景继续使用中心账本，不改变业务目标。
             */
            if (dayNShortageCompensationQty <= 0
                    || this.shouldUseActualSurplusForDayNCompensation(sourceSku)) {
                this.getTargetScheduleQtyResolver().syncProductionRemainingQtyToRemaining(
                        context, sourceSku, productionRemainingQty,
                        dayNShortageCompensationQty > 0
                                ? "续作dayN非严格补偿真实余量同步"
                                : "续作加机台补偿账本合并");
            } else {
                log.info("续作dayN加机台保留实际生产账本, materialCode: {}, productStatus: {}, "
                                + "首次增机日: {}, 增机触发差额: {}, 缺口机台数: {}, 实际可生产余量: {}",
                        sourceSku.getMaterialCode(), this.normalizeProductStatus(sourceSku.getProductStatus()),
                        firstAddMachineProductionDate, expansionTriggerQty,
                        shortageMachineCount, productionRemainingQty);
            }
            // 续作加机台候选保留同一日计划账本，S4.5 排到后会继续消费剩余额度，避免重复扩大日计划。
            context.getNewSpecSkuList().add(compensationSku);
            log.info("续作加机台需求生成，转新增规格链路统一竞争, materialCode: {}, 原续作机台: {}, "
                            + "首次增机日: {}, 当前续作机台数: {}, Map目标总机台数: {}, 缺口机台数: {}, "
                            + "增机日计划量: {}, 已排: {}, 增机触发差额: {}, 实际可生产余量: {}, "
                            + "窗口日计划剩余: {}, sourceType: {}, dayPlanSummary: {}",
                    sourceSku.getMaterialCode(), sourceSku.getContinuousMachineCode(),
                    firstAddMachineProductionDate, activeMachineCount, requiredMachineCount, shortageMachineCount,
                    addMachineDayPlanQty,
                    resolveScheduledQtyBySourceSku(context, sourceSku), expansionTriggerQty,
                    productionRemainingQty,
                    SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap()),
                    compensationSku.getSourceType(),
                    formatDailyPlanQuotaSummary(sourceSku));
        }
    }

    /**
     * 已收尾结构的普通续作按延期产能接管增机条件，并复用原补偿副本及共享消费账本。
     *
     * @param context 正式扣账后的排程上下文
     * @param sourceSku 已通过原特殊来源和锁机规则的续作SKU
     * @return 命中本规则时返回true；其他场景继续原dayN条件
     */
    private boolean appendEndingDeferredCompensation(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        EndingDeferredExpansionDecision decision =
                SkuEndingDeferredExpansionPolicy.evaluate(context, sourceSku);
        if (!decision.isApplicable()) {
            return false;
        }
        SkuEndingDeferredExpansionPolicy.trace(context, sourceSku, decision);
        if (!decision.needsExpansion() || this.hasContinuousCompensationSku(context, sourceSku)) {
            return true;
        }
        // 需求从窗口起点开始逐日尝试；实际首日由正量提交确认，不能将尝试下限当作锁定日期。
        LocalDate attemptStartDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        int activeMachines = decision.getCommittedMachineCount();
        SkuScheduleDTO compensation = this.copyContinuousCompensationSku(context, sourceSku,
                decision.getRemainingQty(), decision.getShortageQty(), attemptStartDate,
                activeMachines, activeMachines + 1, 1,
                this.resolveContinuationDayPlanQtyByDate(context, sourceSku, attemptStartDate),
                this.resolvePreferredReleasedContinuousMachineCode(context, sourceSku));
        compensation.setEndingDeferredExpansion(true);
        // 延期缺口只授予下一台机会，实际生产仍消费原物料状态的合法余量，不能把缺口条数写成目标。
        if (this.shouldUseActualSurplusForDayNCompensation(sourceSku)) {
            this.getTargetScheduleQtyResolver().syncProductionRemainingQtyToRemaining(
                    context, sourceSku, decision.getRemainingQty(), "SKU收尾延期增机复用真实余量");
        }
        context.getNewSpecSkuList().add(compensation);
        return true;
    }

    /**
     * 按历史计划截断原续作并登记三项资源退出，数量仍由随后统一扣账。
     * @param context 排程上下文
     * @param shifts 本次班次
     */
    private void applyPreviousAlternateRelease(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        this.reconcilePreviousAlternateReleaseEvents(context, shifts);
        for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
            if (event.isRemainderFinishDeferred() || event.isSupplementalReleasePending()
                    || this.isWaitingForTimedMachineOff(context, event)) {
                continue;
            }
            this.applyPreviousAlternateEventRelease(context, event, shifts);
        }
    }

    /**
     * 判断本机已有时间下机请求是否尚未发布正式或当前模拟释放，历史动作不得提前截断该请求。
     *
     * @param context 原时间请求与决定
     * @param event 精确运行机台及前料事件
     * @return 存在尚未确定释放的本机时间请求时返回true
     */
    private boolean isWaitingForTimedMachineOff(LhScheduleContext context, PreviousAlternatePlanReleaseEvent event) {
        return Objects.isNull(context.getTimedMachineOffBoundary(event.getMachineCode()))
                && context.getTimedMachineOffRequests().stream().flatMap(request ->
                        request.getProfile().getOriginals().stream())
                .anyMatch(result -> StringUtils.equals(result.getLhMachineCode(), event.getMachineCode()));
    }

    /**
     * 统一执行单个已确认历史下机事件，截断结果并发布机台及实际下模资源，账本随后统一消费。
     *
     * @param context 续作数量尚未统一扣账的上下文
     * @param event 已确定原料身份和合法释放边界的事件
     * @param shifts 本次班次窗口
     */
    private void applyPreviousAlternateEventRelease(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, List<LhShiftConfigVO> shifts) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
        Date offlineTime = this.resolvePreviousAlternateOfflineTime(context, event, shifts);
        if (event.isSharedEmbryoEndingPending()) {
            return;
        }
        int removedQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result)
                    || !StringUtils.equals(event.getMachineCode(), result.getLhMachineCode())) {
                continue;
            }
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            if (Objects.nonNull(sourceSku)) {
                removedQty += this.truncateContinuousResultAtTime(context, machine, sourceSku, result,
                        shifts, offlineTime, null);
                this.completePreviousAlternateResultRelease(context, result, offlineTime);
            }
        }
        context.getPreviousAlternateReleasedMachineTimeMap().put(event.getMachineCode(), offlineTime);
        context.getPreviousAlternateReleasedSkuKeyMap().put(event.getMachineCode(),
                MonthPlanDateResolver.buildMaterialStatusKey(event.getMaterialCode(), event.getProductStatus()));
        context.getReleasedContinuousMachineCodeSet().add(event.getMachineCode());
        context.markContinuousStopHoldMachineReleased(event.getMachineCode());
        // 单副换模只登记实际下机模具的释放时刻，保留模具继续由原机占用。
        event.getOriginalMouldCodes().stream()
                .filter(mould -> !event.getRetainedMouldCodes().contains(mould))
                .forEach(mould -> context.getPreScheduledMouldReleaseTimeMap()
                        .put(mould, offlineTime));
        log.info("前日交替强制下机, batchNo: {}, planId: {}, machineCode: {}, materialCode: {}, offlineTime: {}, removedQty: {}, retainedMoulds: {}",
                context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(), event.getMaterialCode(),
                LhScheduleTimeUtil.formatDateTime(offlineTime), removedQty, event.getRetainedMouldCodes());
        PriorityTraceLogHelper.appendProcessLog(context, "前日交替强制下机",
                String.format("批次=%s, 计划ID=%s, 机台=%s, 原物料=%s, 后物料=%s, 下机=%s, 原模具=%s, 截断量=%s, 保留模具=%s",
                        context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                        event.getMaterialCode(), event.getPlan().getAfterMaterialCode(),
                        LhScheduleTimeUtil.formatDateTime(offlineTime), event.getOriginalMouldCodes(), removedQty,
                        event.getRetainedMouldCodes()));
    }

    /**
     * 时间决策之后补充无既有下机安排的历史强制释放，联合承接预演仅在完整快照内模拟同一规则。
     *
     * @param context 已完成原有余量及时间下机、尚未统一扣账的上下文
     * @param shifts 本次班次窗口
     */
    private void applySupplementalPreviousAlternateRelease(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context.isTimedMachineOffLoadPreview() && !context.isTimedMachineOffHandoffPreview()) {
            return;
        }
        for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
            if (!event.isSupplementalReleasePending()) {
                continue;
            }
            event.setSupplementalReleasePending(false);
            this.applyPreviousAlternateEventRelease(context, event, shifts);
        }
    }

    /**
     * 将历史计划关系收口为本轮可以执行的释放事件，供截断、状态恢复、补偿及正式承接统一消费。
     * 结果与收尾组按机台仅索引一次，避免每个事件重复扫描全量结果、月计划或重新试排。
     * 余量收尾保留原组快照；无既有下机安排的普通续作只登记补充事件，不改变时间预演输入。
     *
     * @param context 已完成普通降模及强制处置的上下文
     * @param shifts 本次真实班次窗口
     */
    private void reconcilePreviousAlternateReleaseEvents(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context.getPreviousAlternateReleaseEventMap().isEmpty()) {
            return;
        }
        Map<String, List<LhScheduleResult>> resultsByMachine = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        Map<String, ContinuationRemainderFinishGroup> finishGroupsByMachine = new HashMap<>();
        context.getContinuationRemainderFinishGroups().stream()
                .filter(group -> {
                    StructureEndingContinuationState state = StructureEndingContinuationPolicy.state(context,
                            group.getSourceSku());
                    return state == null || state.isOriginalRemainderEnding()
                            || group.getEndingType() == ContinuationRemainderFinishGroup.EndingType.EMBRYO_STOCK;
                })
                .forEach(group -> group.getParticipatingResults().forEach(result ->
                        finishGroupsByMachine.put(result.getLhMachineCode(), group)));
        context.getPreviousAlternateReleaseEventMap().values().forEach(event -> {
            String machineCode = event.getMachineCode();
            ContinuationRemainderFinishGroup group = finishGroupsByMachine.get(machineCode);
            if (Objects.nonNull(group)
                    && StringUtils.equals(group.getSourceSku().getMaterialCode(), event.getMaterialCode())
                    && StringUtils.equals(this.normalizeProductStatus(group.getSourceSku().getProductStatus()),
                    this.normalizeProductStatus(event.getProductStatus()))) {
                // 历史关系只在错开和合法对调完成后消费真实释放，不再把历史起点作为前料截止。
                event.setFixedHistoricalCutover(false);
                event.setRemainderFinishWindowEndTime(shifts.get(shifts.size() - 1).getShiftEndDateTime());
                this.logPreviousAlternateReleaseDecision(context, event,
                        "等待余量错开及合法历史对调后的真实释放，后料次数不足在本窗口顺延");
                return;
            }
            // 未进入余量收尾组的同料换模、前料无需生产及停产保机处置保持原边界。
            if (event.isBeforeMaterialNotScheduled()
                    || event.resolveProductionRole()
                    != PreviousAlternatePlanReleaseEvent.ProductionRole.BEFORE_MATERIAL_PRODUCTION
                    || context.isContinuousStopHoldMachine(machineCode)) {
                return;
            }
            List<LhScheduleResult> ownResults = resultsByMachine.getOrDefault(machineCode, Collections.emptyList());
            boolean stillProducing = ownResults.stream()
                    .filter(result -> StringUtils.equals(event.getMaterialCode(), result.getMaterialCode())
                            && StringUtils.equals(this.normalizeProductStatus(event.getProductStatus()),
                            this.normalizeProductStatus(result.getProductStatus())))
                    .anyMatch(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0
                            && !ProductionQuantityPolicy.from(this.resolveResultSourceSku(context, result),
                            "1".equals(result.getIsEnd())).isStrictUpperLimit());
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
            boolean forcedMaintenance = Objects.nonNull(machine) && Objects.nonNull(
                    this.getMaintenanceScheduleService().resolveForceDownCutoffTime(machine));
            // 喷砂与有效历史正规换模重叠时沿用历史释放，交给关联预演和正式提交落实动作。
            // 此处不撤销清洗；只有后续实际换模提交后，统一清洗处置才取消该窗口。
            if (CleaningDispositionResolver.isHistoricalRegularChangeOverlappingSandBlast(context, event)) {
                this.logPreviousAlternateReleaseDecision(context, event, "历史正规换模与喷砂重叠，保留关联交替释放");
                return;
            }
            if (stillProducing && !forcedMaintenance
                    && Objects.isNull(context.getContinuousReducedMachineReleaseBoundaryShiftIndex(machineCode))
                    && !context.getOnlySandBlastContinuationReleaseWindowMap().containsKey(machineCode)
                    && !context.getContinuationTemporaryFaultTransferEventMap().containsKey(machineCode)) {
                boolean timedRequest = ownResults.stream().anyMatch(context::hasTimedMachineOffRequest);
                if (!timedRequest) {
                    event.setSupplementalReleasePending(true);
                    this.logPreviousAlternateReleaseDecision(context, event,
                            "窗口内普通续作无既有下机安排，待正式时间决策后按历史班次补充强制下机");
                }
            }
        });
    }

    /**
     * 记录本轮历史前料释放决定，保持既有应用及过程日志口径。
     *
     * @param context 本批上下文
     * @param event 历史关系
     * @param decision 本轮实际释放决定
     */
    private void logPreviousAlternateReleaseDecision(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, String decision) {
        resultSupport.logPreviousAlternateReleaseDecision(context, event, decision);
    }

    /**
     * 解析前日交替的实际下机时刻。
     *
     * <p>异料严格余量已全部排完，且物理释放早于历史指定班次结束时，先保留原机收尾量，
     * 再按真实释放时刻交替；后料换模开始仍须落在历史允许班次内，完成和首检可跨班。
     * 共用胎胚分摊独立按已分配额度和真实完成量释放，不消费普通余量或时间下机决定。
     * 非共用胎胚硬目标已完成时保留真实生产，后料在本次窗口内按真实释放时间继续指定承接。
     * 未完成严格收尾的前料和同料交替仍按原边界下机，降模及禁换模约束继续由原链路校验。</p>
     *
     * @param context 排程上下文
     * @param event 前日交替事件
     * @param shifts 本次班次窗口
     * @return 本次实际下机时刻
     */
    private Date resolvePreviousAlternateOfflineTime(LhScheduleContext context,
                                                     PreviousAlternatePlanReleaseEvent event,
                                                     List<LhShiftConfigVO> shifts) {
        Date originalOfflineTime = event.getOfflineTime();
        if (Objects.isNull(originalOfflineTime)) {
            return null;
        }
        // 同料动作保留原班次起点，停产保机保留真实占用；异料严格收尾可在指定班次内完成。
        if (StringUtils.equals(event.resolveBeforeMaterialCode(), event.getPlan().getAfterMaterialCode())
                || context.isContinuousStopHoldMachine(event.getMachineCode())) {
            return originalOfflineTime;
        }
        List<LhScheduleResult> sourceResults = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> StringUtils.equals(event.getMachineCode(), result.getLhMachineCode()))
                .filter(result -> StringUtils.equals(event.getMaterialCode(), result.getMaterialCode()))
                .filter(result -> StringUtils.equals(event.getProductStatus(), result.getProductStatus()))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(sourceResults)) {
            List<LhScheduleResult> allocatedSources = context.getSharedEmbryoStockEndingMachineQuotaMap().keySet().stream()
                    .filter(result -> StringUtils.equals(event.getMachineCode(), result.getLhMachineCode()))
                    .filter(result -> StringUtils.equals(event.getMaterialCode(), result.getMaterialCode())
                            && StringUtils.equals(event.getProductStatus(), result.getProductStatus()))
                    .collect(Collectors.toList());
            if (!allocatedSources.isEmpty()) {
                return this.resolveSharedEmbryoEndingReleaseTime(context, event,
                        this.resolveResultSourceSku(context, allocatedSources.get(0)), allocatedSources, shifts);
            }
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    event.getMaterialCode(), event.getProductStatus());
            event.setSharedEmbryoEndingPending(context.getSharedEmbryoStockEndingIdentityMap().containsKey(skuKey));
            return originalOfflineTime;
        }
        SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, sourceResults.get(0));
        if (Objects.isNull(sourceSku)) {
            return originalOfflineTime;
        }
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sourceSku)) {
            return this.resolveSharedEmbryoEndingReleaseTime(context, event, sourceSku, sourceResults, shifts);
        }
        int strictTargetQty = Math.max(0, sourceSku.resolveTargetScheduleQty());
        // 严格目标属于共享账本；多机分摊后的单台数量不能与整个SKU目标比较。
        int scheduledQty = this.resolveContinuousMachineResults(context, sourceSku).stream()
                .filter(result -> StringUtils.equals(event.getMaterialCode(), result.getMaterialCode()))
                .filter(result -> StringUtils.equals(event.getProductStatus(), result.getProductStatus()))
                .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
        boolean strictFinished = sourceSku.isStrictTargetQty() && strictTargetQty > 0
                && scheduledQty == strictTargetQty;
        Integer releaseShiftIndex = context.getContinuousReducedMachineReleaseBoundaryShiftIndex(event.getMachineCode());
        if (!strictFinished && Objects.isNull(releaseShiftIndex)) {
            return originalOfflineTime;
        }
        Date actualEndTime = sourceResults.stream().map(this::resolveLastPositiveProductionEndTime)
                .filter(Objects::nonNull).max(Date::compareTo).orElse(null);
        if (Objects.isNull(actualEndTime)) {
            return originalOfflineTime;
        }
        // 降模释放不能早于已确认的最后保留班次；严格收尾则采用该班实际生产结束。
        if (!strictFinished) {
            Date reductionBoundary = shifts.stream()
                    .filter(shift -> Objects.equals(shift.getShiftIndex(), releaseShiftIndex))
                    .map(LhShiftConfigVO::getShiftEndDateTime).filter(Objects::nonNull)
                    .findFirst().orElse(null);
            if (Objects.isNull(reductionBoundary)) {
                return originalOfflineTime;
            }
            actualEndTime = this.later(actualEndTime, reductionBoundary);
        }
        // 生产已结束仍可能有胶囊或已提交的时间下机占用，不能提前释放物理资源。
        actualEndTime = ShiftCapacityResolverUtil.resolveCapsuleReplacementReadyTime(
                context, event.getMachineCode(), actualEndTime);
        actualEndTime = this.later(actualEndTime, context.getTimedMachineOffBoundary(event.getMachineCode()));
        boolean completedNonSharedEmbryoEnding = strictFinished
                && this.getTargetScheduleQtyResolver().isNonSharedEmbryoStockEnding(context, sourceSku);
        // 历史早/中班要求约束换模开始所在班次，不能把班次起点当作已完成严格尾量的强制截断时刻。
        // 普通严格收尾要求物理释放早于班末且处于允许交替时段；单胎胚硬目标另按生产事实保留。
        boolean strictEndingWithinPlannedShift = strictFinished
                && Objects.nonNull(event.getPlannedShiftEndTime())
                && actualEndTime.before(event.getPlannedShiftEndTime())
                && !LhScheduleTimeUtil.isNoMouldChangeTime(context, actualEndTime);
        // 胎胚硬目标完整完成是前料生产事实，即使恰好班末也不能倒退到班初裁掉已排量。
        // 已完成的单胎胚收尾允许后料顺延；不借用整组余量标记，避免跳过本机真实释放登记。
        if (Objects.isNull(releaseShiftIndex) && !completedNonSharedEmbryoEnding
                && !actualEndTime.before(originalOfflineTime) && !strictEndingWithinPlannedShift) {
            return originalOfflineTime;
        }
        event.setOfflineTime(actualEndTime);
        if (strictFinished) {
            // 只登记整组完成且本机可交接的事实，不改变需求目标或历史准备截止。
            event.setCompletedStrictEndingReleaseTime(actualEndTime);
        }
        if (completedNonSharedEmbryoEnding) {
            event.setCompletedEmbryoEndingWindowEndTime(shifts.get(shifts.size() - 1).getShiftEndDateTime());
            this.logPreviousAlternateReleaseDecision(context, event,
                    "单胎胚硬目标已完整完成，指定后料按真实释放顺延；真实下机="
                            + LhScheduleTimeUtil.formatDateTime(actualEndTime)
                            + "，承接窗口截止="
                            + LhScheduleTimeUtil.formatDateTime(event.getCompletedEmbryoEndingWindowEndTime()));
        }
        log.info("前日交替收尾或降模真实下机, batchNo: {}, planId: {}, machineCode: {}, materialCode: {}, "
                        + "strictFinished: {}, nonSharedEmbryoEnding: {}, releaseShiftIndex: {}, strictTargetQty: {}, scheduledQty: {}, "
                        + "originalOfflineTime: {}, plannedShiftEndTime: {}, actualOfflineTime: {}",
                context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(), event.getMaterialCode(),
                strictFinished, completedNonSharedEmbryoEnding, releaseShiftIndex, strictTargetQty, scheduledQty, LhScheduleTimeUtil.formatDateTime(originalOfflineTime),
                LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftEndTime()), LhScheduleTimeUtil.formatDateTime(actualEndTime));
        PriorityTraceLogHelper.appendProcessLog(context, "前日交替收尾真实下机",
                String.format("批次=%s, 计划ID=%s, 机台=%s, 原物料=%s, 严格收尾完成=%s, 降模末班=%s, "
                                + "目标量=%s, 已排量=%s, 原下机=%s, 历史班次截止=%s, 实际下机=%s",
                        context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(), event.getMaterialCode(),
                        strictFinished, releaseShiftIndex, strictTargetQty, scheduledQty, LhScheduleTimeUtil.formatDateTime(originalOfflineTime),
                        LhScheduleTimeUtil.formatDateTime(event.getPlannedShiftEndTime()), LhScheduleTimeUtil.formatDateTime(actualEndTime)));
        return actualEndTime;
    }

    /**
     * 共用胎胚前料按分摊额度和真实生产完成时刻发布独立释放，历史班初不得截断其产量。
     *
     * @param context 已成立分摊身份及本轮结果
     * @param event 历史指定前后料关系
     * @param sourceSku 前料来源SKU
     * @param sourceResults 本机前料结果
     * @param shifts 实际班次窗口
     * @return 已完成时的物理释放；未完成时保留原事件时间但禁止发布释放
     */
    private Date resolveSharedEmbryoEndingReleaseTime(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, SkuScheduleDTO sourceSku,
            List<LhScheduleResult> sourceResults, List<LhShiftConfigVO> shifts) {
        return sharedEmbryoEndingScheduleService.resolveSharedEmbryoEndingReleaseTime(context, event, sourceSku, sourceResults, shifts);
    }

    /**
     * 发布已完成的独立机台任务及真实资源释放，零量原机也保留其物理就绪时刻。
     *
     * @param context 最终扣账后的独立任务及机台状态
     */
    private void publishSharedEmbryoEndingMachineRelease(LhScheduleContext context) {
        sharedEmbryoEndingScheduleService.publishSharedEmbryoEndingMachineRelease(context);
    }

    /**
     * 恢复强制退出元数据，旧结果只表示历史生产，不再占用释放后的资源。
     * @param context 排程上下文
     */
    private void restorePreviousAlternateReleasedState(LhScheduleContext context) {
        for (PreviousAlternatePlanReleaseEvent event : context.getPreviousAlternateReleaseEventMap().values()) {
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(event.getMaterialCode(), event.getProductStatus());
            if (context.getSharedEmbryoStockEndingIdentityMap().containsKey(skuKey)) {
                SkuScheduleDTO source = context.getContinuationRemainderFinishGroups().stream()
                        .map(ContinuationRemainderFinishGroup::getSourceSku)
                        .filter(sku -> StringUtils.equals(skuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                                sku.getMaterialCode(), sku.getProductStatus())))
                        .findFirst().orElse(null);
                if (Objects.isNull(source)) {
                    event.setSharedEmbryoEndingPending(true);
                } else {
                    this.resolveSharedEmbryoEndingReleaseTime(context, event, source,
                            Collections.emptyList(), context.getScheduleWindowShifts());
                }
            }
            if (event.isSharedEmbryoEndingPending() || event.isSupplementalReleasePending()
                    || this.isWaitingForTimedMachineOff(context, event)) {
                continue;
            }
            // 延后历史交替必须消费整组快照，零量机台也不能被旧历史班次重新覆盖。
            if (event.isRemainderFinishDeferred() || !this.syncZeroProductionPreviousAlternateRelease(context, event)) {
                this.syncRemainderFinishPreviousAlternateRelease(context, event);
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
            boolean unfinished = event.isRemainderFinishDeferred()
                    && context.getContinuationSurplusEndingSnapshotMap().entrySet().stream()
                    .anyMatch(entry -> StringUtils.equals(event.getMachineCode(), entry.getKey().getLhMachineCode())
                            && entry.getValue().getFinishState() == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED);
            if (unfinished) {
                // 窗口容量不足仍保留原料身份和占用，后料不能凭历史计划抢占尚未完成的机台。
                machine.setEstimatedEndTime(event.getOfflineTime());
                machine.setEnding(false);
                continue;
            }
            machine.setPreviousMaterialCode(event.getMaterialCode());
            machine.setPreviousMaterialDesc(machine.getCurrentMaterialDesc());
            machine.setCurrentMaterialCode(null);
            machine.setCurrentMaterialDesc(null);
            machine.setEstimatedEndTime(event.getOfflineTime());
            machine.setEnding(false);
            context.getScheduleResultList().stream()
                    .filter(this::isPureContinuousResult)
                    .filter(result -> StringUtils.equals(event.getMachineCode(), result.getLhMachineCode()))
                    .forEach(result -> this.completePreviousAlternateResultRelease(context, result, event.getOfflineTime()));
        }
        context.rebuildScheduledMachineCountMaps(context.getScheduleWindowShifts());
        context.setMouldResourceContext(null);
    }

    /**
     * 按本机最终实际前料产量识别未排场景，保留清洗、设备和时间下机的真实就绪边界。
     *
     * @param context 已完成最终扣账和零结果清理的上下文
     * @param event 本机历史交替事件
     * @return 是否已按最终零产量同步释放
     */
    private boolean syncZeroProductionPreviousAlternateRelease(
            LhScheduleContext context, PreviousAlternatePlanReleaseEvent event) {
        if (Objects.nonNull(event.getForcedHandoffReleaseTime())
                || event.resolveProductionRole()
                != PreviousAlternatePlanReleaseEvent.ProductionRole.BEFORE_MATERIAL_PRODUCTION
                || context.isContinuousStopHoldMachine(event.getMachineCode())) {
            return false;
        }
        boolean hasProduction = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> StringUtils.equals(event.getMachineCode(), result.getLhMachineCode())
                        && StringUtils.equals(event.getMaterialCode(), result.getMaterialCode()))
                // 前料任一状态仍有本机正量，都不能把该物理占用误判为完全未排。
                .anyMatch(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0);
        if (hasProduction) {
            return false;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
        Date resourceReadyTime = LhScheduleTimeUtil.resolveWindowResourceReferenceTime(context, machine);
        Date releaseTime = this.later(event.getNoProductionStartTime(), resourceReadyTime);
        // 零生产不等于设备无占用，胶囊和已确认的时间下机边界仍须保留。
        releaseTime = ShiftCapacityResolverUtil.resolveCapsuleReplacementReadyTime(
                context, event.getMachineCode(), releaseTime);
        releaseTime = this.later(releaseTime, context.getTimedMachineOffBoundary(event.getMachineCode()));
        Date originalTime = event.getOfflineTime();
        event.setBeforeMaterialNotScheduled(true);
        this.publishPreviousAlternateReleaseTime(context, event, releaseTime);
        String detail = String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 前物料=%s, 状态=%s, 后物料=%s, "
                        + "历史班次=%s, 最终前料量=0, 原下机=%s, 实际释放=%s, 默认零量起点=%s, "
                        + "窗口及机台就绪=%s, 已确认时间下机=%s",
                context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                event.getMaterialCode(), event.getProductStatus(), event.getPlan().getAfterMaterialCode(),
                event.getPlan().getClassIndex(), LhScheduleTimeUtil.formatDateTime(originalTime),
                LhScheduleTimeUtil.formatDateTime(releaseTime),
                LhScheduleTimeUtil.formatDateTime(event.getNoProductionStartTime()),
                LhScheduleTimeUtil.formatDateTime(resourceReadyTime),
                LhScheduleTimeUtil.formatDateTime(context.getTimedMachineOffBoundary(event.getMachineCode())));
        PriorityTraceLogHelper.appendProcessLog(context, "前日交替最终零产量释放", detail);
        log.info("前日交替最终零产量释放, {}", detail);
        return true;
    }

    /**
     * 同步历史事件、机台释放账本和实际下机模具的时间，不重复扣减任何生产数量。
     * @param context 本次排程资源账本
     * @param event 已确定实际前物料的历史事件
     * @param releaseTime 经过设备占用校验的物理释放时间
     */
    private void publishPreviousAlternateReleaseTime(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, Date releaseTime) {
        event.setOfflineTime(releaseTime);
        context.getPreviousAlternateReleasedMachineTimeMap().put(event.getMachineCode(), releaseTime);
        context.getPreviousAlternateReleasedSkuKeyMap().put(event.getMachineCode(),
                MonthPlanDateResolver.buildMaterialStatusKey(event.getMaterialCode(), event.getProductStatus()));
        event.getOriginalMouldCodes().stream()
                .filter(mould -> !event.getRetainedMouldCodes().contains(mould))
                .forEach(mould -> context.getPreScheduledMouldReleaseTimeMap().put(mould, releaseTime));
    }

    /**
     * 从最后正量班次读取真实生产结束，不将历史交替截止冒充生产时间。
     *
     * @param result 原续作结果
     * @return 最后正量班次结束；无正量时为空
     */
    private Date resolveLastPositiveProductionEndTime(LhScheduleResult result) {
        return resultSupport.resolveLastPositiveProductionEndTime(result);
    }

    /**
     * 历史交替保留生产结束摘要，资源释放仍由事件及机台、模具账本单独承载。
     * @param context 排程上下文
     * @param result 已按交替截止截断的前料结果
     * @param offlineTime 已确认的物理释放时刻
     */
    private void completePreviousAlternateResultRelease(LhScheduleContext context,
            LhScheduleResult result, Date offlineTime) {
        // 复用原清理与班次汇总，随后恢复有量班次的实际生产结束时间。
        this.completeTemporaryFaultResultRelease(context, result, offlineTime);
        Date productionEnd = this.resolveLastPositiveProductionEndTime(result);
        result.setSpecEndTime(productionEnd);
        result.setTdaySpecEndTime(productionEnd);
    }

    /**
     * 将已提交余量收尾的物理释放事实同步到后置历史交替事件及模具释放账本。
     * 多机分摊后单台不必覆盖整个SKU余量；仅采用已通过整组校验的逐机快照，不再次选机或扣账。
     * 整组快照及最终实排均确认完成时，同步指定后料连续承接所需的完成事实，零量释放机台同样适用。
     * 最终回裁导致缺口时撤销旧完成资格，后料不得继续使用已失效的自然收尾事实。
     *
     * @param context 排程上下文，包含正式扣账后的收尾快照
     * @param event 待恢复状态的历史交替事件
     */
    private void syncRemainderFinishPreviousAlternateRelease(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event) {
        if (Objects.nonNull(event.getForcedHandoffReleaseTime())) {
            this.publishPreviousAlternateReleaseTime(context, event, event.getForcedHandoffReleaseTime());
            return;
        }
        // 已等待余量分配的同料动作也使用真实释放；非收尾同料计划和停产保机保持既有边界。
        if ((!event.isRemainderFinishDeferred()
                && StringUtils.equals(event.resolveBeforeMaterialCode(), event.getPlan().getAfterMaterialCode()))
                || context.isContinuousStopHoldMachine(event.getMachineCode())) {
            return;
        }
        List<ContinuationEndingAllocationSnapshot> machineSnapshots = context
                .getContinuationSurplusEndingSnapshotMap().entrySet().stream()
                .filter(entry -> StringUtils.equals(event.getMachineCode(), entry.getKey().getLhMachineCode())
                        && StringUtils.equals(event.getMaterialCode(), entry.getKey().getMaterialCode())
                        && StringUtils.equals(this.normalizeProductStatus(event.getProductStatus()),
                        this.normalizeProductStatus(entry.getKey().getProductStatus())))
                .map(Map.Entry::getValue).collect(Collectors.toList());
        Date releaseTime = machineSnapshots.stream()
                .map(ContinuationEndingAllocationSnapshot::getReleaseTime)
                .filter(Objects::nonNull).max(Date::compareTo).orElse(null);
        Date originalTime = event.getOfflineTime();
        if (event.isRemainderFinishDeferred() && Objects.isNull(releaseTime)) {
            throw new IllegalStateException("终末余量历史交替缺少已提交释放快照，机台=" + event.getMachineCode());
        }
        if (Objects.isNull(releaseTime) || Objects.isNull(originalTime)
                || (!event.isRemainderFinishDeferred() && !releaseTime.before(originalTime))) {
            return;
        }
        // 使用物理释放时刻而非班次生产结束，保留胶囊、维修及L/R配对对交接的限制。
        this.publishPreviousAlternateReleaseTime(context, event, releaseTime);
        Set<String> groupKeys = machineSnapshots.stream()
                .map(ContinuationEndingAllocationSnapshot::getGroupKey)
                .filter(StringUtils::isNotEmpty).collect(Collectors.toSet());
        boolean groupCompleted = !groupKeys.isEmpty() && context.getContinuationSurplusEndingSnapshotMap().entrySet().stream()
                .filter(entry -> groupKeys.contains(entry.getValue().getGroupKey()))
                .allMatch(entry -> entry.getValue().getFinishState() == ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED
                        && !ContinuationSurplusCompletionSupport.hasIncompleteGroup(context, entry.getKey()));
        // 回裁后的未完成组必须撤销旧资格；合法零量成员仍可消费整组已经完成的真实释放。
        event.setCompletedStrictEndingReleaseTime(groupCompleted ? releaseTime : null);
        if (event.isRemainderFinishDeferred()) {
            context.getReleasedContinuousMachineCodeSet().add(event.getMachineCode());
        }
        String detail = String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 前物料=%s, 状态=%s, "
                        + "后物料=%s, 原下机=%s, 真实下机=%s, 整组完成=%s",
                context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(), event.getMachineCode(),
                event.getMaterialCode(), event.getProductStatus(), event.getPlan().getAfterMaterialCode(),
                LhScheduleTimeUtil.formatDateTime(originalTime), LhScheduleTimeUtil.formatDateTime(releaseTime),
                groupCompleted);
        PriorityTraceLogHelper.appendProcessLog(context, "余量收尾同步历史交替释放", detail);
        log.info("余量收尾同步历史交替释放, {}", detail);
    }

    /**
     * 为附加历史交接适配原续作截量和消费入口，调用者负责整次承接快照及失败恢复。
     * 先撤销本机消费并截量，再在同一恢复边界内修复因整组未完成而失效的其他原机收尾。
     * 不重置全局扣账状态，不重选按时间下机，也不重新分配胎胚份额。
     *
     * @param context 已扣续作账本的隔离尝试上下文
     * @param event 尚未兑现的精确历史事件
     * @param cutoff 本次允许的交接时刻
     * @return 前料真实截量及资源释放成功时为真
     */
    public boolean releaseForHistoricalHandoff(LhScheduleContext context,
            PreviousAlternatePlanReleaseEvent event, Date cutoff) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(event.getMachineCode());
        List<LhScheduleResult> results = context.getScheduleResultList().stream()
                .filter(this::isPureContinuousResult)
                .filter(result -> StringUtils.equals(event.getMachineCode(), result.getLhMachineCode()))
                .collect(Collectors.toList());
        if (Objects.isNull(machine) || results.isEmpty() || context.isContinuousStopHoldMachine(event.getMachineCode())
                || results.stream().anyMatch(result -> context.hasTimedMachineOffRequest(result)
                || context.getTimedMachineOffDecisionMap().containsKey(result)
                || (result.getPlannedRepairEndingTime() != null && cutoff.before(result.getPlannedRepairEndingTime()))
                || !context.getContinuousProductionConsumptionMap().containsKey(result)
                || this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result))) {
            return false;
        }
        Date ready = ShiftCapacityResolverUtil.resolveCapsuleReplacementReadyTime(context, event.getMachineCode(), cutoff);
        if (ready.after(cutoff)) {
            return false;
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        SkuScheduleDTO source = this.resolveResultSourceSku(context, results.get(0));
        for (LhScheduleResult result : results) {
            Date productionEnd = this.resolveLastPositiveProductionEndTime(result);
            if (Objects.isNull(productionEnd) || !productionEnd.after(cutoff)) {
                // 额度顺延后前料可能已自然完成，不能重扣未变化的生产或清除其合法补量事实。
                continue;
            }
            SkuScheduleDTO sku = this.resolveResultSourceSku(context, result);
            ContinuousProductionConsumption consumption = context.getContinuousProductionConsumptionMap().remove(result);
            this.getTargetScheduleQtyResolver().restoreProductionRemainingQty(context, sku,
                    consumption.getProductionQty(), "历史指定强制交接撤销原消费", event.getMachineCode());
            consumption.restoreDailyQuota(context, sku);
            this.truncateContinuousResultAtTime(context, machine, sku, result, shifts, cutoff, null);
            // 旧末尾补量许可随截断失效，必须在重扣之前清除，避免少扣前料真实保留量。
            this.completePreviousAlternateResultRelease(context, result, cutoff);
            this.applyContinuousBlockToDailyQuota(context, sku, result, shifts);
            PreviousAlternateForcedReleaseSupport.updateSnapshot(context, event, result, cutoff);
        }
        event.setForcedHandoffReleaseTime(cutoff);
        event.setCompletedStrictEndingReleaseTime(null);
        this.publishPreviousAlternateReleaseTime(context, event, cutoff);
        context.getReleasedContinuousMachineCodeSet().add(event.getMachineCode());
        machine.setPreviousMaterialCode(event.getMaterialCode());
        machine.setCurrentMaterialCode(null);
        machine.setCurrentMaterialDesc(null);
        machine.setEstimatedEndTime(cutoff);
        machine.setEnding(false);
        this.finalizeZeroPlanContinuousResults(context);
        this.refreshContinuousEndingFlagByResult(context);
        context.rebuildScheduledMachineCountMaps(shifts);
        context.setMouldResourceContext(null);
        if (!this.reconcileSurplusAfterHistoricalHandoff(context, results, shifts)) {
            return false;
        }
        this.appendForcedHistoricalCompensation(context, source, event);
        return true;
    }

    /**
     * 历史截量后仅恢复同组失效的普通余量节点，失败由调用方的完整交接快照恢复。
     * 胎胚组、时间下机及独立设备退出继续保留原决定，未受影响的收尾组不进入本入口。
     *
     * @param context 已完成本机截量的尝试上下文
     * @param released 历史交接截量的原续作结果
     * @param shifts 真实窗口班次
     * @return 受影响原机已完整恢复或无需恢复时返回真；已有后续资源消费时返回假
     */
    private boolean reconcileSurplusAfterHistoricalHandoff(LhScheduleContext context,
            List<LhScheduleResult> released, List<LhShiftConfigVO> shifts) {
        for (ContinuationRemainderFinishGroup group : context.getContinuationRemainderFinishGroups()) {
            if (StructureEndingContinuationPolicy.state(context, group.getSourceSku()) != null
                    || group.getEndingType() != ContinuationRemainderFinishGroup.EndingType.SURPLUS
                    || group.getOriginalResults().stream().noneMatch(released::contains)
                    || ContinuationSurplusCompletionSupport.remainingQty(context, group) == 0
                    || CollectionUtils.isEmpty(group.getMachineProfiles())) {
                continue;
            }
            List<LhScheduleResult> recovering = group.getMachineProfiles().stream()
                    .filter(profile -> profile.getOriginals().stream()
                            .allMatch(result -> this.canRecoverHistoricalSurplusResult(context, result)))
                    .flatMap(profile -> profile.getOriginals().stream()).collect(Collectors.toList());
            if (recovering.isEmpty()) {
                continue;
            }
            Set<String> codes = recovering.stream().map(LhScheduleResult::getLhMachineCode).collect(Collectors.toSet());
            if (this.hasCommittedSurplusRecoveryConsumer(context, recovering)
                    || !equipmentPlanScheduleService.revokeNaturalPrecisionForContinuation(context, codes)) {
                PriorityTraceLogHelper.appendProcessLog(context, "历史交接续作恢复拒绝",
                        "批次=" + context.getBatchNo() + "，物料=" + group.getSourceSku().getMaterialCode()
                                + "，机台=" + codes + "，原因=旧收尾资源已被后续正式结果或精度首检消费，恢复原交接尝试");
                return false;
            }
            if (!this.recoverHistoricalSurplusGroup(context, group, recovering, shifts)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 仅选择原收尾节点失效且仍有消费凭证的续作，不改动任何独立下机或胎胚硬目标。
     *
     * @param context 当前实际退出及消费
     * @param result 原机续作结果
     * @return 是否允许在历史尝试内恢复本行普通余量容量
     */
    private boolean canRecoverHistoricalSurplusResult(LhScheduleContext context, LhScheduleResult result) {
        ContinuationEndingAllocationSnapshot snapshot = context.getContinuationSurplusEndingSnapshotMap().get(result);
        String code = result.getLhMachineCode();
        return context.getScheduleResultList().contains(result) && this.isPureContinuousResult(result)
                && Objects.nonNull(snapshot)
                && snapshot.getFinishState() == ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED
                && result.getPlannedRepairEndingTime() == null
                && !context.hasTimedMachineOffRequest(result)
                && !context.getTimedMachineOffDecisionMap().containsKey(result)
                && !context.isContinuousStopHoldMachine(code)
                && !context.getOnlySandBlastContinuationReleaseWindowMap().containsKey(code)
                && !context.getContinuationTemporaryFaultTransferEventMap().containsKey(code)
                && Objects.isNull(this.getMaintenanceScheduleService().resolveForceDownCutoffTime(
                        context.getMachineScheduleMap().get(code)))
                && !this.getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result);
    }

    /**
     * 已正式占用原机或原模的后续结果不能被局部恢复覆盖，交接提案须回到原完整快照。
     *
     * @param context 当前正式结果
     * @param recovering 待恢复的物理机台完整侧别
     * @return 是否存在不可在本次局部恢复中撤销的后续消费者
     */
    private boolean hasCommittedSurplusRecoveryConsumer(LhScheduleContext context,
            List<LhScheduleResult> recovering) {
        Set<String> physicalCodes = recovering.stream().map(LhScheduleResult::getLhMachineCode)
                .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode).collect(Collectors.toSet());
        Set<String> moulds = recovering.stream().map(LhScheduleResult::getMouldCode)
                .flatMap(value -> LhMouldCodeUtil.splitMouldCode(value).stream()).collect(Collectors.toSet());
        return context.getScheduleResultList().stream().filter(result -> !recovering.contains(result))
                .filter(result -> ShiftFieldUtil.resolveScheduledQty(result) > 0)
                .anyMatch(result -> physicalCodes.contains(
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                        || LhMouldCodeUtil.splitMouldCode(result.getMouldCode()).stream().anyMatch(moulds::contains));
    }

    /**
     * 按消费凭证恢复受影响原机，以真实容量重算局部预算；可完成时继续使用原错开收尾算法。
     *
     * @param context 历史交接隔离状态
     * @param group 原普通余量组
     * @param recovering 可调整的原机完整侧别
     * @param shifts 真实窗口班次
     * @return 新分配及消费均通过校验时返回真
     * @throws IllegalStateException 缺少实际消费凭证，不能倒推或重复恢复数量
     */
    private boolean recoverHistoricalSurplusGroup(LhScheduleContext context, ContinuationRemainderFinishGroup group,
            List<LhScheduleResult> recovering, List<LhShiftConfigVO> shifts) {
        int remainingBefore = ContinuationSurplusCompletionSupport.remainingQty(context, group);
        int budget = remainingBefore + recovering.stream().mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
        Map<LhScheduleResult, String> groupKeys = new IdentityHashMap<>();
        for (LhScheduleResult result : recovering) {
            ContinuousProductionConsumption consumption = context.getContinuousProductionConsumptionMap()
                    .remove(result);
            if (Objects.isNull(consumption)) {
                throw new IllegalStateException("历史交接恢复普通续作缺少原机消费凭证：" + result.getLhMachineCode());
            }
            SkuScheduleDTO source = this.resolveResultSourceSku(context, result);
            this.getTargetScheduleQtyResolver().restoreProductionRemainingQty(context, source,
                    consumption.getProductionQty(), "历史交接恢复原机续作", result.getLhMachineCode());
            consumption.restoreDailyQuota(context, source);
            groupKeys.put(result, context.getContinuationSurplusEndingSnapshotMap().get(result).getGroupKey());
            this.clearInvalidSurplusRelease(context, result);
        }
        ContinuationRemainderFinishGroup local = new ContinuationRemainderFinishGroup();
        local.setSourceSku(group.getSourceSku());
        local.setFinalTargetQty(group.getFinalTargetQty());
        local.setOriginalResults(recovering);
        local.setParticipatingResults(recovering);
        local.setStopHoldResults(Collections.emptyList());
        RemainderFinishCalculation calculation = this.calculateRemainderFinishPlan(
                context, local, shifts, budget, false, Collections.emptyMap());
        int[] quantities = calculation.plan.getMachinePlans().stream()
                .mapToInt(ContinuationMachineFinishPlan::getPlanQty).toArray();
        if (!this.commitSurplusEndingAllocation(context, group.getSourceSku(), recovering, calculation.profiles,
                quantities, shifts, calculation.nextActions, Collections.emptyList(), calculation.plan)) {
            return false;
        }
        for (LhScheduleResult result : recovering) {
            this.applyContinuousBlockToDailyQuota(
                    context, this.resolveResultSourceSku(context, result), result, shifts);
        }
        for (int position = 0; position < calculation.profiles.size(); position++) {
            if (calculation.profiles.get(position).getOriginals().stream()
                    .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum() != quantities[position]) {
                return false;
            }
        }
        this.recordRemainderFinishSnapshots(
                context, group.getSourceSku(), calculation.profiles, shifts, calculation.plan);
        groupKeys.forEach((result, key) -> context.getContinuationSurplusEndingSnapshotMap()
                .get(result).setGroupKey(key));
        this.updateRecoveredSurplusGroup(context, group, calculation);
        this.refreshContinuousEndingFlagByResult(context);
        this.publishRecoveredSurplusMachines(context, recovering);
        context.rebuildScheduledMachineCountMaps(shifts);
        context.setMouldResourceContext(null);
        PriorityTraceLogHelper.appendProcessLog(context, "历史交接后原机续作恢复",
                String.format("工厂=%s，批次=%s，物料=%s，状态=%s，机台=%s，恢复前缺口=%s，局部预算=%s，恢复后缺口=%s",
                        context.getFactoryCode(), context.getBatchNo(), group.getSourceSku().getMaterialCode(),
                        group.getSourceSku().getProductStatus(), this.joinMachineCodes(recovering), remainingBefore,
                        budget, group.getOriginalMachineFinishPlan().getRemainingQty()));
        return true;
    }

    /**
     * 清除只由旧余量节点发布的释放投影，独立下机已在恢复资格检查中排除。
     *
     * @param context 本次历史交接快照内的资源状态
     * @param result 需要继续生产的原机结果
     */
    private void clearInvalidSurplusRelease(LhScheduleContext context, LhScheduleResult result) {
        String code = result.getLhMachineCode();
        context.getContinuousReducedMachineReleaseBoundaryShiftIndexMap().remove(code);
        context.getReleasedContinuousMachineCodeSet().remove(code);
        Map<String, SkuScheduleDTO> before = context.getReducedContinuationMachineBeforeSkuMap().get(code);
        if (Objects.nonNull(before)) {
            before.remove(result.getMaterialCode());
            if (before.isEmpty()) {
                context.getReducedContinuationMachineBeforeSkuMap().remove(code);
            }
        }
        context.getPreviousAlternateReleasedMachineTimeMap().remove(code);
        context.getPreviousAlternateReleasedSkuKeyMap().remove(code);
        LhMouldCodeUtil.splitMouldCode(result.getMouldCode()).forEach(
                context.getPreScheduledMouldReleaseTimeMap()::remove);
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(code);
        if (Objects.nonNull(event) && event.isRemainderFinishDeferred()) {
            event.setCompletedStrictEndingReleaseTime(null);
        }
    }

    /**
     * 写时复制原组的逐机结果，仅替换恢复机台，保留强制交接及其他硬退出的原事实。
     *
     * @param context 当前最终有效数量
     * @param group 原普通余量组
     * @param calculation 本次局部计算
     */
    private void updateRecoveredSurplusGroup(LhScheduleContext context, ContinuationRemainderFinishGroup group,
            RemainderFinishCalculation calculation) {
        ContinuationFinishScheduleResult updated = BeanUtil.copyProperties(
                group.getOriginalMachineFinishPlan(), ContinuationFinishScheduleResult.class);
        List<ContinuationMachineFinishPlan> plans = new ArrayList<>(updated.getMachinePlans());
        List<ContinuationEndingMachineProfile> profiles = new ArrayList<>(group.getMachineProfiles());
        for (int position = 0; position < profiles.size(); position++) {
            LhScheduleResult original = profiles.get(position).getOriginals().get(0);
            for (int recovered = 0; recovered < calculation.profiles.size(); recovered++) {
                if (calculation.profiles.get(recovered).getOriginals().contains(original)) {
                    plans.set(position, calculation.plan.getMachinePlans().get(recovered));
                    profiles.set(position, calculation.profiles.get(recovered));
                    break;
                }
            }
        }
        updated.setMachinePlans(plans);
        updated.setRemainingQty(ContinuationSurplusCompletionSupport.remainingQty(context, group));
        group.setOriginalMachineFinishPlan(updated);
        group.setMachineProfiles(profiles);
    }

    /**
     * 将局部恢复后的生产和释放同步到原机、历史事件及实际模具，未完成时保持原料在机。
     *
     * @param context 已完成局部重扣的上下文
     * @param recovering 本次恢复结果
     */
    private void publishRecoveredSurplusMachines(LhScheduleContext context, List<LhScheduleResult> recovering) {
        for (LhScheduleResult result : recovering) {
            ContinuationEndingAllocationSnapshot snapshot = context.getContinuationSurplusEndingSnapshotMap()
                    .get(result);
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
            this.applyMachineStateFromResult(context, machine, result, null);
            machine.setEstimatedEndTime(snapshot.getReleaseTime());
            machine.setEnding(snapshot.getFinishState() == ContinuationMachineFinishPlan.FinishState.SURPLUS_COMPLETED);
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                    .get(result.getLhMachineCode());
            if (Objects.nonNull(event) && event.isRemainderFinishDeferred()) {
                this.syncRemainderFinishPreviousAlternateRelease(context, event);
            }
            if (snapshot.getFinishState() == ContinuationMachineFinishPlan.FinishState.WINDOW_UNFINISHED) {
                context.getReleasedContinuousMachineCodeSet().remove(result.getLhMachineCode());
                context.getPreviousAlternateReleasedMachineTimeMap().remove(result.getLhMachineCode());
                context.getPreviousAlternateReleasedSkuKeyMap().remove(result.getLhMachineCode());
            }
            LhMouldCodeUtil.splitMouldCode(result.getMouldCode()).forEach(mould ->
                    context.getPreScheduledMouldReleaseTimeMap().put(mould, snapshot.getReleaseTime()));
        }
    }

    /**
     * 强制交接后以原账本的真实余额补齐待排候选及缺口，不重复创建同源需求。
     *
     * @param context 已撤销旧消费并完成截量的上下文
     * @param source 原续作共享来源
     * @param event 已确认的强制交接事实
     */
    private void appendForcedHistoricalCompensation(LhScheduleContext context, SkuScheduleDTO source,
            PreviousAlternatePlanReleaseEvent event) {
        if (source.isMountedSurplusContinuationOnly()) {
            return;
        }
        int remaining = this.getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, source);
        if (remaining <= 0) {
            return;
        }
        LocalDate date = event.getForcedHandoffReleaseTime().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        int active = DailyMachineExpansionPlanner.countCommittedMachineDemand(context, source, date);
        SkuScheduleDTO candidate = this.findPendingSameLedgerSku(context, source);
        if (Objects.isNull(candidate)) {
            candidate = this.copyContinuousCompensationSku(context, source, remaining, 1,
                    date, active, active + 1, 1, this.resolveContinuationDayPlanQtyByDate(context, source, date), null);
            context.getNewSpecSkuList().add(candidate);
        } else {
            candidate.setPendingQty(remaining);
            candidate.setRemainingScheduleQty(remaining);
            candidate.setFirstAddMachineProductionDate(date);
            candidate.setContinuationShortageMachineCount(Math.max(1, candidate.getContinuationShortageMachineCount()));
        }
        context.getPreviousAlternateCandidateAvailableTimeMap().put(candidate, event.getForcedHandoffReleaseTime());
    }

    /**
     * 历史强制退出后的余量按释放日回流，共享原账本且不抬高目标台数。
     * @param context 排程上下文
     * @param sourceSku 原续作物料
     * @return 是否已经按历史释放规则处理
     */
    private boolean appendPreviousAlternateCompensation(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                .get(sourceSku.getContinuousMachineCode());
        if (Objects.isNull(event)) {
            return false;
        }
        int remainingQty = getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, sourceSku);
        if (remainingQty <= 0 || Objects.nonNull(this.findPendingSameLedgerSku(context, sourceSku))) {
            return true;
        }
        LocalDate date = event.getOfflineTime().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        int required = this.resolveContinuationDayMinimumMachineCount(context, sourceSku, date,
                this.resolveContinuousMachineResults(context, sourceSku));
        int active = DailyMachineExpansionPlanner.countCommittedMachineDemand(context, sourceSku, date);
        int shortage = Math.max(0, required - active);
        SkuScheduleDTO candidate = this.copyContinuousCompensationSku(context, sourceSku, remainingQty,
                shortage, date, active, required, shortage,
                this.resolveContinuationDayPlanQtyByDate(context, sourceSku, date), null);
        context.getPreviousAlternateCandidateAvailableTimeMap().put(candidate, event.getOfflineTime());
        context.getNewSpecSkuList().add(candidate);
        return true;
    }

    /**
     * 将两班临时故障下机后的续作余量放回后续候选池。
     *
     * @param context 排程上下文
     * @param sourceSku 原续作SKU
     * @return true-属于故障迁移场景并已处理；false-继续普通补偿判断
     */
    private boolean appendTemporaryFaultCompensationSkuIfNecessary(
            LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || StringUtils.isEmpty(sourceSku.getContinuousMachineCode())) {
            return false;
        }
        ContinuationTemporaryFaultTransferEvent event = context
                .getContinuationTemporaryFaultTransferEventMap()
                .get(sourceSku.getContinuousMachineCode());
        if (Objects.isNull(event) || Objects.isNull(event.getFaultStartTime())) {
            return false;
        }
        int productionRemainingQty = getTargetScheduleQtyResolver()
                .resolveProductionRemainingQty(context, sourceSku);
        sourceSku.getTemporaryFaultSourceMachineCodeSet().add(
                event.getOriginalPhysicalMachineCode());
        SkuScheduleDTO existingPendingSku = this.findPendingSameLedgerSku(context, sourceSku);
        boolean requeued = productionRemainingQty > 0;
        if (productionRemainingQty > 0 && Objects.nonNull(existingPendingSku)) {
            existingPendingSku.setPreferredContinuousMachineCode(null);
            existingPendingSku.getTemporaryFaultSourceMachineCodeSet()
                    .add(event.getOriginalPhysicalMachineCode());
            int releasedPhysicalMachineCount = this.resolveTemporaryFaultReleasedPhysicalMachineCount(
                    context, sourceSku);
            existingPendingSku.setContinuationShortageMachineCount(Math.max(
                    existingPendingSku.getContinuationShortageMachineCount(),
                    releasedPhysicalMachineCount));
        } else if (productionRemainingQty > 0) {
            LocalDate firstProductionDate = event.getFaultStartTime().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            LocalDate windowStartDate = context.getScheduleDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            // 跨窗口故障的回流需求从本轮首日计算，不能读取窗口前一天的日计划额度。
            if (firstProductionDate.isBefore(windowStartDate)) {
                firstProductionDate = windowStartDate;
            }
            int activeMachineCount = this.resolveContinuousMachineCount(context, sourceSku);
            List<LhScheduleResult> continuousMachineResults =
                    this.resolveContinuousMachineResults(context, sourceSku);
            int requiredMachineCount = Math.max(activeMachineCount + 1,
                    this.resolveContinuationDayMinimumMachineCount(
                            context, sourceSku, firstProductionDate, continuousMachineResults));
            int shortageMachineCount = Math.max(
                    this.resolveTemporaryFaultReleasedPhysicalMachineCount(context, sourceSku),
                    Math.max(1, requiredMachineCount - activeMachineCount));
            int addMachineDayPlanQty = this.resolveContinuationDayPlanQtyByDate(
                    context, sourceSku, firstProductionDate);
            SkuScheduleDTO compensationSku = this.copyContinuousCompensationSku(
                    context, sourceSku, productionRemainingQty, shortageMachineCount,
                    firstProductionDate, activeMachineCount, requiredMachineCount,
                    shortageMachineCount, addMachineDayPlanQty, null);
            compensationSku.getTemporaryFaultSourceMachineCodeSet().add(
                    event.getOriginalPhysicalMachineCode());
            context.getNewSpecSkuList().add(compensationSku);
        }
        String detail = "originalMachine=" + event.getOriginalMachineCode()
                + ", materialCode=" + sourceSku.getMaterialCode()
                + ", productStatus=" + sourceSku.getProductStatus()
                + ", faultStart=" + LhScheduleTimeUtil.formatDateTime(event.getFaultStartTime())
                + ", faultEnd=" + LhScheduleTimeUtil.formatDateTime(event.getFaultEndTime())
                + ", affectedShifts=" + event.getAffectedShiftIndexList()
                + ", originalMould=" + event.getOriginalMouldCode()
                + ", remainingQty=" + productionRemainingQty
                + ", requeued=" + requeued;
        PriorityTraceLogHelper.appendProcessLog(context, "续作临时故障下机回流", detail);
        log.info("续作临时故障下机回流, {}", detail);
        return true;
    }

    /**
     * 统计同物料同状态已因两班故障释放的物理机台数。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 按物理机台去重的释放数量
     */
    private int resolveTemporaryFaultReleasedPhysicalMachineCount(
            LhScheduleContext context, SkuScheduleDTO sourceSku) {
        return (int) context.getContinuationTemporaryFaultTransferEventMap().values().stream()
                .filter(Objects::nonNull)
                .filter(event -> StringUtils.equals(sourceSku.getMaterialCode(), event.getMaterialCode()))
                .filter(event -> StringUtils.equals(StringUtils.trimToEmpty(sourceSku.getProductStatus()),
                        StringUtils.trimToEmpty(event.getProductStatus())))
                .map(ContinuationTemporaryFaultTransferEvent::getOriginalPhysicalMachineCode)
                .filter(StringUtils::isNotEmpty).distinct().count();
    }

    /**
     * 登记仅喷砂且无空闲模具下机后的专用恢复候选。
     * 原机已因喷砂事件退出，恢复候选复用原数量账本，仅由新增恢复阶段消费原机原模机会。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return true-属于仅喷砂释放场景并已完成处理；false-继续普通续作补偿判断
     */
    private boolean appendOnlySandBlastCompensationSkuIfNecessary(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || StringUtils.isEmpty(sourceSku.getContinuousMachineCode())) {
            return false;
        }
        return this.appendOnlySandBlastRecoveryCandidate(context, sourceSku, sourceSku.getContinuousMachineCode());
    }

    /**
     * 为旧装机原模恢复或备用模具置换关联已有物料状态需求。
     * 来源事件独立保存原机身份，派生候选继续共享实际余量和日计划账本。
     *
     * @param context 已完成续作扣账的排程上下文
     */
    private void appendIdleSandBlastRecoveryCandidates(LhScheduleContext context) {
        for (Map.Entry<String, MachineCleaningWindowDTO> entry
                : context.getOnlySandBlastContinuationReleaseWindowMap().entrySet()) {
            MachineCleaningWindowDTO event = entry.getValue();
            if (Objects.isNull(event) || (!event.isIdleSandBlastRecoveryRequired()
                    && StringUtils.isBlank(event.getDeferredReplacementMouldCode()))) {
                continue;
            }
            SkuScheduleDTO source = Stream.concat(context.getContinuousSkuList().stream(),
                            context.getNewSpecSkuList().stream())
                    .filter(Objects::nonNull)
                    .filter(sku -> !ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku))
                    .filter(sku -> !sku.isMountedSurplusContinuationOnly()
                            || entry.getKey().equals(sku.getContinuousMachineCode()))
                    .filter(sku -> StringUtils.equals(sku.getMaterialCode(), event.getContinuationMaterialCode())
                            && StringUtils.equals(this.normalizeProductStatus(sku.getProductStatus()),
                            this.normalizeProductStatus(event.getContinuationProductStatus())))
                    .findFirst().orElse(null);
            if (Objects.nonNull(source)) {
                this.appendOnlySandBlastRecoveryCandidate(context, source, entry.getKey());
            } else {
                context.getCleaningPlanRuntimeState().getPendingRecoveryMachineCodes().remove(entry.getKey());
            }
        }
    }

    /**
     * 按实际喷砂来源幂等生成原机原模恢复候选，复用来源需求的共享账本。
     * 已预留跨机转移时跳过原机恢复，由普通共享需求及历史指定后料承接剩余量。
     *
     * @param context 喷砂释放事件及数量账本
     * @param sourceSku 已存在的同物料状态需求
     * @param releasedMachineCode 喷砂来源运行侧机台
     * @return 存在有效喷砂来源且已处理时返回true
     */
    private boolean appendOnlySandBlastRecoveryCandidate(LhScheduleContext context,
            SkuScheduleDTO sourceSku, String releasedMachineCode) {
        MachineCleaningWindowDTO releaseWindow = context
                .getOnlySandBlastContinuationReleaseWindowMap()
                .get(releasedMachineCode);
        if (Objects.isNull(releaseWindow) || Objects.isNull(releaseWindow.getCleanStartTime())) {
            return false;
        }
        if (context.getCleaningPlanRuntimeState().getCrossMachineTransferSources().containsKey(releasedMachineCode)) {
            // 剩余量继续由历史后料共享账本承接，不能再建立抢回原模的原机恢复任务。
            context.getCleaningPlanRuntimeState().getPendingRecoveryMachineCodes().remove(releasedMachineCode);
            return false;
        }
        int productionRemainingQty = getTargetScheduleQtyResolver()
                .resolveProductionRemainingQty(context, sourceSku);
        context.getOnlySandBlastContinuationRemainingQtyMap().put(
                releasedMachineCode, productionRemainingQty);
        List<String> releasedMouldCodeList = new ArrayList<String>(
                LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, releasedMachineCode));
        if (productionRemainingQty <= 0) {
            context.getCleaningPlanRuntimeState().getPendingRecoveryMachineCodes().remove(releasedMachineCode);
            this.logOnlySandBlastContinuationRelease(
                    releasedMachineCode, sourceSku, releaseWindow,
                    releasedMouldCodeList, 0, false);
            return true;
        }
        // 待排副本和已提交绑定共同去重，晚阶段重算不能再次登记已恢复来源。
        boolean existingRequeueCandidate = Stream.concat(context.getNewSpecSkuList().stream(),
                        context.getPreScheduledMachineBindingList().stream().map(ActiveMachineBinding::getSku))
                .filter(Objects::nonNull)
                .anyMatch(candidate -> StringUtils.equals(releasedMachineCode,
                        candidate.getOnlySandBlastRequeueSourceMachineCode())
                        && StringUtils.equals(sourceSku.getMaterialCode(), candidate.getMaterialCode())
                        && StringUtils.equals(StringUtils.trimToEmpty(sourceSku.getProductStatus()),
                                StringUtils.trimToEmpty(candidate.getProductStatus()))
                        && candidate.getDailyPlanQuotaMap() == sourceSku.getDailyPlanQuotaMap());
        if (existingRequeueCandidate) {
            this.logOnlySandBlastContinuationRelease(
                    releasedMachineCode, sourceSku, releaseWindow,
                    releasedMouldCodeList, productionRemainingQty, true);
            return true;
        }
        ContinuationSandBlastRecoveryService recoveryService = new ContinuationSandBlastRecoveryService();
        LocalDate firstAddMachineProductionDate = recoveryService.resolveEarliestDate(context, releaseWindow);
        int activeMachineCount = this.resolveContinuousMachineCount(context, sourceSku);
        List<LhScheduleResult> continuousMachineResults = this.resolveContinuousMachineResults(context, sourceSku);
        int requiredMachineCount = Math.max(activeMachineCount + 1,
                this.resolveContinuationDayMinimumMachineCount(
                        context, sourceSku, firstAddMachineProductionDate, continuousMachineResults));
        int shortageMachineCount = Math.max(1, requiredMachineCount - activeMachineCount);
        int addMachineDayPlanQty = this.resolveContinuationDayPlanQtyByDate(
                context, sourceSku, firstAddMachineProductionDate);
        SkuScheduleDTO compensationSku = this.copyContinuousCompensationSku(
                context, sourceSku, productionRemainingQty, shortageMachineCount,
                firstAddMachineProductionDate, activeMachineCount, requiredMachineCount,
                shortageMachineCount, addMachineDayPlanQty, null);
        compensationSku.setOnlySandBlastRequeueSourceMachineCode(releasedMachineCode);
        recoveryService.register(context, compensationSku);
        context.getNewSpecSkuList().add(compensationSku);
        log.info("仅喷砂转机候选来源绑定, factoryCode: {}, batchNo: {}, materialCode: {}, productStatus: {}, "
                        + "sourceMachineCode: {}, sourcePlanId: {}, cleanEndTime: {}, mouldCodes: {}",
                context.getFactoryCode(), context.getBatchNo(), sourceSku.getMaterialCode(),
                sourceSku.getProductStatus(), releasedMachineCode, releaseWindow.getSourcePlanId(),
                releaseWindow.getCleanEndTime(), releaseWindow.getMouldCode());
        this.logOnlySandBlastContinuationRelease(
                releasedMachineCode, sourceSku, releaseWindow,
                releasedMouldCodeList, productionRemainingQty, true);
        return true;
    }

    /**
     * 输出仅喷砂主动下机及重新入池的完整对账日志。
     *
     * @param machineCode 原续作机台编码
     * @param sourceSku 来源续作SKU
     * @param releaseWindow 喷砂释放窗口
     * @param releasedMouldCodeList 释放模具号
     * @param remainingQty 下机后真实剩余量
     * @param requeued 是否重新进入后续候选池
     */
    private void logOnlySandBlastContinuationRelease(
            String machineCode,
            SkuScheduleDTO sourceSku,
            MachineCleaningWindowDTO releaseWindow,
            List<String> releasedMouldCodeList,
            int remainingQty,
            boolean requeued) {
        log.info("仅喷砂续作下机处理完成, machineCode: {}, materialCode: {}, sandBlastStartTime: {}, "
                        + "onlySandblast: true, hasOverlappingStop: false, offlineTime: {}, "
                        + "releasedMouldCodes: {}, remainingQty: {}, requeued: {}",
                machineCode, sourceSku.getMaterialCode(),
                LhScheduleTimeUtil.formatDateTime(releaseWindow.getCleanStartTime()),
                LhScheduleTimeUtil.formatDateTime(releaseWindow.getCleanStartTime()),
                releasedMouldCodeList, remainingQty, requeued);
    }

    /**
     * 查找与来源续作SKU共享业务账本的普通待排SKU，排除绑定具体喷砂迁移事件的候选。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 已存在的待排SKU；不存在时返回null
     */
    private SkuScheduleDTO findPendingSameLedgerSku(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            return null;
        }
        return context.getNewSpecSkuList().stream()
                .filter(Objects::nonNull)
                .filter(candidate -> StringUtils.isEmpty(candidate.getOnlySandBlastRequeueSourceMachineCode()))
                .filter(candidate -> StringUtils.equals(
                        candidate.getMaterialCode(), sourceSku.getMaterialCode()))
                .filter(candidate -> StringUtils.equals(
                        StringUtils.trimToEmpty(candidate.getProductStatus()),
                        StringUtils.trimToEmpty(sourceSku.getProductStatus())))
                .filter(candidate -> candidate.getDailyPlanQuotaMap() == sourceSku.getDailyPlanQuotaMap())
                .findFirst()
                .orElse(null);
    }

    /**
     * 判断已有续作机台是否已满足统一Map目标总机台数（所有模式生效）。
     * <p>是否存在日计划、是否收尾以及历史欠产只影响排产量账本，均不得在目标总机台数之外
     * 重新触发增机；Map目标为0时同样表示无需新增机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作 SKU
     * @param activeMachineCount 当前续作机台数
     * @param requiredMachineCount Map中的目标总机台数
     * @return true-已有续作机台满足且不得生成新增补偿；false-继续原补偿判断
     */
    private boolean isContinuationDayMachineCountSatisfied(LhScheduleContext context,
                                                           SkuScheduleDTO sourceSku,
                                                           int activeMachineCount,
                                                           int requiredMachineCount) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)) {
            return false;
        }
        return Math.max(0, requiredMachineCount) <= Math.max(0, activeMachineCount);
    }

    /**
     * 计算续作转新增补偿量。
     *
     * @param unifiedMapExpansionTriggerQty Map目标总机台数缺口对应的补偿触发量
     * @return 补偿量
     */
    private int resolveContinuousCompensationQty(int unifiedMapExpansionTriggerQty) {
        // Map不存在机台缺口时必须返回0；不得再根据余量、欠产或理论产能重新打开新增机台。
        return Math.max(0, unifiedMapExpansionTriggerQty);
    }

    /**
     * 解析统一Map已确认机台缺口的续作补偿实际可生产余量。
     * <p>窗口外首次增机日不在窗口日计划账本内，日计划补偿量可能为0；
     * 机台缺口仅用于触发候选，不能作为条数写入目标或收窄共享账本。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param expansionTriggerQty 增机触发值，仅用于决策日志
     * @return 非严格场景的真实硫化余量，或严格场景的中心账本剩余量
     */
    private int resolveContinuousCompensationProductionQty(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            int expansionTriggerQty) {
        // 复用既有数量策略，非严格续作按同物料同状态全部已排结果扣除真实余量。
        if (this.shouldUseActualSurplusForDayNCompensation(sourceSku)) {
            int scheduledQty = this.resolveScheduledQtyByMaterialStatus(context, sourceSku);
            int actualSurplusRemainingQty = Math.max(
                    0, Math.max(0, sourceSku.getSurplusQty()) - scheduledQty);
            log.info("续作Map增机非严格补偿使用真实硫化余量, materialCode: {}, productStatus: {}, "
                            + "surplusQty: {}, 已排: {}, 真实可生产余量: {}, 增机触发值: {}",
                    sourceSku.getMaterialCode(), this.normalizeProductStatus(sourceSku.getProductStatus()),
                    Math.max(0, sourceSku.getSurplusQty()), scheduledQty,
                    actualSurplusRemainingQty, expansionTriggerQty);
            return actualSurplusRemainingQty;
        }
        // 试制、真实收尾和严格欠产沿用中心账本，禁止把缺口台数转换成生产条数。
        return this.getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, sourceSku);
    }

    /**
     * 判断 dayN 续作补偿是否应按真实硫化余量扩展中心账本。
     *
     * <p>预计收尾标签可能让续作阶段先按窗口目标初始化账本，但只要当前物理窗口尚未建立
     * 严格目标，dayN 仍只负责增机日期和台数，实际新增排产必须继续使用硫化余量。
     * 试制、真实收尾和仅补欠产等严格场景保持原目标账本，不得放大。</p>
     *
     * @param sourceSku 来源续作SKU
     * @return true-使用真实硫化余量并同步中心账本；false-保持原严格目标账本
     */
    private boolean shouldUseActualSurplusForDayNCompensation(SkuScheduleDTO sourceSku) {
        if (Objects.isNull(sourceSku) || sourceSku.getSurplusQty() <= 0) {
            return false;
        }
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(
                sourceSku, sourceSku.isStrictTargetQty());
        return !policy.isStrictUpperLimit();
    }

    /**
     * 汇总当前批次同物料、同产品状态已经落地的全部排产量。
     *
     * <p>同物料多机台续作会持有不同SKU副本，dayN补偿扩展真实硫化余量时不能只扣当前
     * 来源副本，否则会重复开放其他续作机台已经消费的数量。续作、换活字块和新增结果
     * 统一按最终落地班次数量汇总。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 当前批次同物料、同产品状态已排量
     */
    private int resolveScheduledQtyByMaterialStatus(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        return Math.max(0, context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> StringUtils.equals(
                        sourceSku.getMaterialCode(), result.getMaterialCode()))
                .filter(result -> StringUtils.equals(
                        this.normalizeProductStatus(sourceSku.getProductStatus()),
                        this.normalizeProductStatus(result.getProductStatus())))
                .mapToInt(ShiftFieldUtil::resolveScheduledQty)
                .sum());
    }

    /**
     * 解析续作补偿首次需要新增机台的业务日期。
     * <p>这里只识别需求，不直接选机台；真正排序、换模和选机由 S4.5 新增排产统一处理。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 首次增机业务日期；无增机需求时返回 null
     */
    private LocalDate resolveContinuationAddMachineProductionDate(LhScheduleContext context,
                                                                  SkuScheduleDTO sourceSku) {
        return resolveContinuationAddMachineProductionDate(context, sourceSku, null);
    }

    /**
     * 解析续作补偿首次需要新增机台的业务日期（支持从指定业务日起判断）。
     * <p>续作降模释放后的补偿只评估最后释放日之后的原始 dayN，释放日前的高计划日
     * 已由释放前的更多机台覆盖，不能再用最终机台数回溯判断。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param startDate 最早参与增机判断的业务日；为 null 时从窗口首日判断
     * @return 首次增机业务日期；无增机需求时返回 null
     */
    private LocalDate resolveContinuationAddMachineProductionDate(LhScheduleContext context,
                                                                  SkuScheduleDTO sourceSku,
                                                                  LocalDate startDate) {
        int activeMachineCount = resolveContinuousMachineCount(context, sourceSku);
        LocalDate earlyProductionMaxDate = EarlyProductionChecker.resolveEarlyProductionMaxDate(
                context, null);
        LocalDate firstAddMachineDate = DailyMachineExpansionPlanner.resolveFirstDailyLookAheadAddMachineDate(
                this.lhDailyMouldCalcService, context, sourceSku, activeMachineCount,
                ScheduleTypeEnum.CONTINUOUS.getCode(), startDate, earlyProductionMaxDate);
        return firstAddMachineDate;
    }

    /**
     * 解析续作降模分组最后释放机台的业务日。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 最后一次逐日降模释放机台的业务日；未发生逐日降模时返回 null
     */
    private LocalDate resolveReducedGroupLastReleaseDate(LhScheduleContext context,
                                                         SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || StringUtils.isEmpty(sourceSku.getMaterialCode())) {
            return null;
        }
        return context.getReducedContinuationGroupLastReleaseDate(
                buildReducedContinuationKey(sourceSku));
    }

    /**
     * 判断续作降模释放后，保留机台是否已满足最后释放日起的原始 dayN 机台数节奏。
     * <p>只统计最后释放日及之后的原始日计划量；任一业务日所需最小机台数超过当前保留机台数
     * 即视为不满足，允许继续走既有补偿增机判断。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param releaseDate 最后释放机台的业务日
     * @param activeMachineCount 当前保留续作机台数
     * @return true-释放日及后续 dayN 已满足，剩余余量留给后续滚动窗口；false-仍可能产生补偿
     */
    private boolean isReducedGroupDayNSatisfiedFromReleaseDate(LhScheduleContext context,
                                                               SkuScheduleDTO sourceSku,
                                                               LocalDate releaseDate,
                                                               int activeMachineCount) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku) || Objects.isNull(releaseDate)
                || activeMachineCount <= 0
                || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return false;
        }
        List<LhScheduleResult> continuousMachineResults = resolveContinuousMachineResults(context, sourceSku);
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sourceSku.getDailyPlanQuotaMap().entrySet()) {
            if (entry == null || entry.getKey() == null || entry.getKey().isBefore(releaseDate)) {
                continue;
            }
            int requiredMachineCount = resolveContinuationDayMinimumMachineCount(
                    context, sourceSku, entry.getKey(), continuousMachineResults);
            if (requiredMachineCount > activeMachineCount) {
                return false;
            }
        }
        return true;
    }

    /**
     * 计算续作 dayN 最小机台数缺口需要转入新增排产的补偿量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param firstAddMachineProductionDate 首次增机业务日期
     * @param activeMachineCount 当前续作机台数
     * @return 需要交给新增排产统一竞争的补偿量
     */
    private int resolveContinuationAddMachineCompensationQty(LhScheduleContext context,
                                                             SkuScheduleDTO sourceSku,
                                                             LocalDate firstAddMachineProductionDate,
                                                             int activeMachineCount) {
        if (context == null || sourceSku == null || firstAddMachineProductionDate == null
                || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return 0;
        }
        int dailyStandardQty = resolveContinuationDailyStandardQty(context, sourceSku);
        if (dailyStandardQty <= 0) {
            dailyStandardQty = Math.max(0, sourceSku.getShiftCapacity()) * LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY;
        }
        if (dailyStandardQty <= 0 || activeMachineCount <= 0) {
            return 0;
        }
        int compensationQty = 0;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sourceSku.getDailyPlanQuotaMap().entrySet()) {
            if (entry == null || entry.getKey() == null || entry.getKey().isBefore(firstAddMachineProductionDate)) {
                continue;
            }
            int dayPlanQty = resolveContinuationDayPlanQtyByDate(context, sourceSku, entry.getKey());
            int currentMachineCapacityQty = activeMachineCount * dailyStandardQty;
            compensationQty += Math.max(0, dayPlanQty - currentMachineCapacityQty);
        }
        if (compensationQty > 0) {
            log.info("续作dayN最小机台数缺口生成新增补偿需求, scheduleDate: {}, materialCode: {}, "
                            + "firstAddMachineDate: {}, activeMachineCount: {}, dailyStandardQty: {}, "
                            + "compensationQty: {}, dayPlanSummary: {}",
                    LhScheduleTimeUtil.formatDate(context.getScheduleDate()), sourceSku.getMaterialCode(),
                    firstAddMachineProductionDate, activeMachineCount, dailyStandardQty, compensationQty,
                    formatDailyPlanQuotaSummary(sourceSku));
        }
        return compensationQty;
    }

    /**
     * 判断已有纯续作机台数是否满足原始 dayN 最小机台数。
     * <p>该判断只服务非严格目标量的续作补偿新增：原有续作机台已经覆盖 dayN 节奏时，
     * 不再因硫化余量、业务目标剩余或欠产未清零回流 S4.5 新增加机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return true-已有续作机台满足原始dayN节奏
     */
    private boolean isExistingContinuousMachinesSatisfyOriginalDayMinimum(LhScheduleContext context,
                                                                          SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return false;
        }
        int activeMachineCount = resolveContinuousMachineCount(context, sourceSku);
        if (activeMachineCount <= 0) {
            return false;
        }
        int maxRequiredMachineCount = 0;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sourceSku.getDailyPlanQuotaMap().entrySet()) {
            if (entry == null || entry.getKey() == null) {
                continue;
            }
            int requiredMachineCount = resolveContinuationDayMinimumMachineCount(
                    context, sourceSku, entry.getKey(), resolveContinuousMachineResults(context, sourceSku));
            maxRequiredMachineCount = Math.max(maxRequiredMachineCount, requiredMachineCount);
            if (requiredMachineCount > activeMachineCount) {
                log.info("续作补偿新增判断，已有续作机台不满足统一Map目标总机台数, materialCode: {}, 日期: {}, "
                                + "目标总机台数: {}, 已有续作机台数: {}, "
                                + "continuousMachines: {}",
                        sourceSku.getMaterialCode(), entry.getKey(), requiredMachineCount,
                        activeMachineCount, resolveContinuousMachineCodes(context, sourceSku));
                return false;
            }
        }
        if (maxRequiredMachineCount <= 0) {
            return false;
        }
        log.info("续作补偿新增跳过，已有纯续作机台满足原始dayN最小机台数, materialCode: {}, "
                        + "SKU日标准产量: {}, 最大最小机台数: {}, 已有续作机台数: {}, continuousMachines: {}",
                sourceSku.getMaterialCode(), resolveContinuationDailyStandardQty(context, sourceSku),
                maxRequiredMachineCount, activeMachineCount, resolveContinuousMachineCodes(context, sourceSku));
        return true;
    }

    /**
     * 判断续作最终机台是否已经满足本次增机台理论规则。
     * <p>续作补偿进入 S4.5 前先按同一套 8班窗口总产能、当前日3班、后一天3班和滚动阈值判断，
     * 避免续作机台已足够时仅因真实窗口剩余缺口继续补机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return true-当前续作机台已满足，不需要生成补偿SKU；false-仍需进入S4.5补偿
     */
    private boolean isContinuousDailyCapacitySatisfied(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())
                || sourceSku.getShiftCapacity() <= 0) {
            return false;
        }
        int activeMachineCount = resolveContinuousMachineCount(context, sourceSku);
        if (activeMachineCount <= 0) {
            return false;
        }
        if (isContinuousTheoreticalCapacityCoverControlTarget(context, sourceSku, activeMachineCount)) {
            return true;
        }
        if (hasPureContinuousResultReachWindowEnd(context, sourceSku)
                && DailyMachineExpansionPlanner.isDailyLookAheadCapacitySatisfied(
                this.lhDailyMouldCalcService, context, sourceSku, activeMachineCount,
                ScheduleTypeEnum.CONTINUOUS.getCode())) {
            return true;
        }
        int windowPlanQty = sumDailyPlanQty(sourceSku.getDailyPlanQuotaMap());
        int pureContinuousScheduledQty = resolvePureContinuousScheduledWindowQty(context, sourceSku);
        if (isForcedShortageWindowSatisfied(context, sourceSku, windowPlanQty, pureContinuousScheduledQty)) {
            return true;
        }
        if (pureContinuousScheduledQty < windowPlanQty) {
            return false;
        }
        List<LhShiftConfigVO> windowShifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        String configPlusShiftType = ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context);
        int singleMachineWindowCapacityQty = ShiftCapacityResolverUtil.sumActualShiftPlanQty(
                windowShifts, Math.max(0, sourceSku.getShiftCapacity()), configPlusShiftType,
                ScheduleTypeEnum.CONTINUOUS.getCode());
        Map<LocalDate, Integer> singleMachineDailyCapacityMap =
                ShiftCapacityResolverUtil.sumActualShiftPlanQtyByWorkDate(
                        windowShifts, Math.max(0, sourceSku.getShiftCapacity()), configPlusShiftType,
                        ScheduleTypeEnum.CONTINUOUS.getCode());
        int eightShiftCapacityQty = activeMachineCount * (singleMachineWindowCapacityQty > 0
                ? singleMachineWindowCapacityQty : sourceSku.getShiftCapacity() * 8);
        if (eightShiftCapacityQty >= windowPlanQty) {
            return true;
        }
        int threshold = Math.max(0, DailyMachineExpansionPlanner.resolveShortageAddMachineThreshold(context));
        int carryShortageQty = 0;
        boolean first = true;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sourceSku.getDailyPlanQuotaMap().entrySet()) {
            if (entry == null || entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            int currentShortageQty = first
                    ? Math.max(carryShortageQty, Math.max(0, sourceSku.getMonthlyHistoryShortageQty()))
                    : carryShortageQty;
            if (threshold <= 0 || currentShortageQty > threshold) {
                return false;
            }
            int todayPlanQty = Math.max(0, entry.getValue().getDayPlanQty());
            int todayScheduledQty = resolveContinuousScheduledQtyByProductionDate(context, sourceSku, entry.getKey());
            int threeShiftCapacityQty = activeMachineCount * singleMachineDailyCapacityMap.getOrDefault(
                    entry.getKey(), sourceSku.getShiftCapacity() * 3);
            if (todayPlanQty > threeShiftCapacityQty && todayScheduledQty < todayPlanQty) {
                return false;
            }
            LocalDate nextProductionDate = resolveNextProductionDate(sourceSku.getDailyPlanQuotaMap(), entry.getKey());
            if (nextProductionDate != null) {
                SkuDailyPlanQuotaDTO nextQuota = sourceSku.getDailyPlanQuotaMap().get(nextProductionDate);
                int nextDayPlanQty = nextQuota == null ? 0 : Math.max(0, nextQuota.getDayPlanQty());
                int nextDayThreeShiftCapacityQty = activeMachineCount * singleMachineDailyCapacityMap.getOrDefault(
                        nextProductionDate, sourceSku.getShiftCapacity() * 3);
                if (nextDayPlanQty > nextDayThreeShiftCapacityQty) {
                    return false;
                }
            }
            carryShortageQty = Math.max(0, carryShortageQty + todayPlanQty - todayScheduledQty);
            first = false;
        }
        return true;
    }

    /**
     * 判断当前续作机台理论窗口产能是否已覆盖控量目标。
     * <p>控量目标优先取硫化余量；收尾或仅补欠产场景取严格目标量。
     * 若一台在机机台按 dayN 三班理论产能已足够覆盖目标，不应仅因真实残班缺口再转 S4.5 加机台。</p>
     *
     * @param sourceSku 来源续作SKU
     * @param activeMachineCount 当前续作机台数
     * @return true-当前机台理论产能已覆盖目标
     */
    private boolean isContinuousTheoreticalCapacityCoverControlTarget(LhScheduleContext context,
                                                                      SkuScheduleDTO sourceSku,
                                                                      int activeMachineCount) {
        if (sourceSku == null
                || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())
                || activeMachineCount <= 0
                || sourceSku.getShiftCapacity() <= 0) {
            return false;
        }
        int controlTargetQty = resolveContinuousControlTargetQty(sourceSku);
        if (controlTargetQty <= 0) {
            return false;
        }
        List<LhShiftConfigVO> windowShifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        int singleMachineWindowCapacityQty = ShiftCapacityResolverUtil.sumActualShiftPlanQty(
                windowShifts, Math.max(0, sourceSku.getShiftCapacity()),
                ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context),
                ScheduleTypeEnum.CONTINUOUS.getCode());
        int theoreticalWindowCapacity = activeMachineCount * (singleMachineWindowCapacityQty > 0
                ? singleMachineWindowCapacityQty
                : Math.max(0, sourceSku.getShiftCapacity())
                        * sourceSku.getDailyPlanQuotaMap().size()
                        * LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY);
        boolean covered = theoreticalWindowCapacity >= controlTargetQty;
        if (covered) {
            log.info("续作补偿增机台跳过，当前续作机台理论窗口产能已覆盖控量目标, materialCode: {}, "
                            + "activeMachineCount: {}, shiftCapacity: {}, dayCount: {}, theoreticalWindowCapacity: {}, "
                            + "controlTargetQty: {}, surplusQty: {}, strictTargetQty: {}",
                    sourceSku.getMaterialCode(), activeMachineCount, sourceSku.getShiftCapacity(),
                    sourceSku.getDailyPlanQuotaMap().size(), theoreticalWindowCapacity, controlTargetQty,
                    sourceSku.getSurplusQty(), sourceSku.resolveTargetScheduleQty());
        }
        return covered;
    }

    /**
     * 解析续作补偿前的控量目标。
     *
     * @param sourceSku 来源续作SKU
     * @return 控量目标
     */
    private int resolveContinuousControlTargetQty(SkuScheduleDTO sourceSku) {
        if (sourceSku == null) {
            return 0;
        }
        if (sourceSku.isStrictTargetQty() || sourceSku.isStrictNewSpecShortageOnly()) {
            return Math.max(0, sourceSku.resolveTargetScheduleQty());
        }
        int surplusQty = Math.max(0, sourceSku.getSurplusQty());
        if (surplusQty > 0) {
            return surplusQty;
        }
        return 0;
    }

    /**
     * 判断续作机台是否已让窗口后剩余欠产回到阈值以内。
     * <p>本月前日累计欠产超过阈值时，阈值只表示进入强制增机台判断；
     * 是否继续补机台要按“历史欠产 + T~T+2月计划 - T日晚班完成 - 当前续作窗口有效产能”重新计算。
     * 若剩余欠产已小于等于阈值，说明当前续作机台已足够，不能因为仍有欠产就盲目生成补偿SKU。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param windowPlanQty T~T+2窗口月计划量
     * @param pureContinuousScheduledQty 当前纯续作结果在窗口内的有效排产量
     * @return true-已满足阈值回落要求；false-仍需按原补偿链路判断
     */
    private boolean isForcedShortageWindowSatisfied(LhScheduleContext context,
                                                    SkuScheduleDTO sourceSku,
                                                    int windowPlanQty,
                                                    int pureContinuousScheduledQty) {
        int threshold = Math.max(0, DailyMachineExpansionPlanner.resolveShortageAddMachineThreshold(context));
        int historyShortageQty = sourceSku == null ? 0 : Math.max(0, sourceSku.getMonthlyHistoryShortageQty());
        if (threshold <= 0 || historyShortageQty <= threshold) {
            return false;
        }
        int scheduleDayFinishQty = Math.max(0, sourceSku.getScheduleDayFinishQty());
        int demandQty = Math.max(0, historyShortageQty + Math.max(0, windowPlanQty) - scheduleDayFinishQty);
        int windowRemainingShortageQty = Math.max(0, demandQty - Math.max(0, pureContinuousScheduledQty));
        log.info("续作欠产阈值窗口回落判断, materialCode: {}, historyShortageQty: {}, threshold: {}, "
                        + "windowPlanQty: {}, scheduleDayFinishQty: {}, pureContinuousScheduledQty: {}, "
                        + "windowRemainingShortageQty: {}",
                sourceSku.getMaterialCode(), historyShortageQty, threshold, windowPlanQty,
                scheduleDayFinishQty, pureContinuousScheduledQty, windowRemainingShortageQty);
        return windowRemainingShortageQty <= threshold;
    }

    /**
     * 判断纯续作结果是否已在当前窗口末班排产。
     * <p>逐日后看只允许处理“续作机台已吃满窗口、仅剩残班尾量”的场景；
     * 如果续作只排了首日或后续日期只被换活字块覆盖，仍需按原补偿规则转 S4.5。
     * 这里按末班排产量判断，不按 {@code specEndTime} 判断，避免末班未排满到班次结束时误判。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return true-纯续作结果已在窗口末班排产；false-仍存在续作窗口未覆盖风险
     */
    private boolean hasPureContinuousResultReachWindowEnd(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return false;
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (CollectionUtils.isEmpty(shifts)) {
            shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        }
        if (CollectionUtils.isEmpty(shifts)) {
            return false;
        }
        Integer lastShiftIndex = shifts.get(shifts.size() - 1).getShiftIndex();
        if (lastShiftIndex == null) {
            return false;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            SkuScheduleDTO resultSourceSku = resolveResultSourceSku(context, result);
            if (resultSourceSku == null || resultSourceSku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()) {
                continue;
            }
            Integer lastShiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, lastShiftIndex);
            if (lastShiftPlanQty != null && lastShiftPlanQty > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 汇总同一共享账本纯续作结果在窗口内的已排产量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 纯续作窗口已排量
     */
    private int resolvePureContinuousScheduledWindowQty(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        int scheduledQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            SkuScheduleDTO resultSourceSku = resolveResultSourceSku(context, result);
            if (resultSourceSku == null || resultSourceSku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()) {
                continue;
            }
            scheduledQty += ShiftFieldUtil.resolveScheduledQty(result);
        }
        return Math.max(0, scheduledQty);
    }

    /**
     * 汇总窗口日计划量。
     *
     * @param quotaMap 日计划账本
     * @return 日计划总量
     */
    private int sumDailyPlanQty(Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap) {
        if (CollectionUtils.isEmpty(quotaMap)) {
            return 0;
        }
        int totalQty = 0;
        for (SkuDailyPlanQuotaDTO quota : quotaMap.values()) {
            if (quota == null) {
                continue;
            }
            totalQty += Math.max(0, quota.getDayPlanQty());
        }
        return totalQty;
    }

    /**
     * 格式化窗口日计划账本摘要。
     *
     * @param sku 续作SKU
     * @return 日计划摘要
     */
    private String formatDailyPlanQuotaSummary(SkuScheduleDTO sku) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return "";
        }
        StringBuilder builder = new StringBuilder(sku.getDailyPlanQuotaMap().size() * 24);
        int dayIndex = 1;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sku.getDailyPlanQuotaMap().entrySet()) {
            if (entry == null || entry.getValue() == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(",");
            }
            SkuDailyPlanQuotaDTO quota = entry.getValue();
            builder.append("day")
                    .append(dayIndex)
                    .append("=")
                    .append(Math.max(0, quota.getDayPlanQty()))
                    .append("/")
                    .append(Math.max(0, quota.getRemainingQty()));
            dayIndex++;
        }
        return builder.toString();
    }

    /**
     * 统计当前来源SKU的续作结果机台数。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 续作机台数
     */
    private int resolveContinuousMachineCount(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        Set<String> machineCodeSet = new LinkedHashSet<String>(4);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            SkuScheduleDTO resultSourceSku = resolveResultSourceSku(context, result);
            if (resultSourceSku == null || resultSourceSku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()) {
                continue;
            }
            if (StringUtils.isNotEmpty(result.getLhMachineCode())) {
                if (context.resolveForcedReleasedPhysicalMachineCodes(sourceSku).contains(
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))) {
                    // 已被强制释放的机台不再计入后续补偿的活跃续作机台数。
                    continue;
                }
                machineCodeSet.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                        result.getLhMachineCode()));
            }
        }
        return machineCodeSet.size();
    }

    /**
     * 解析当前业务日后的下一业务日。
     *
     * @param quotaMap 日计划账本
     * @param productionDate 当前业务日
     * @return 下一业务日
     */
    private LocalDate resolveNextProductionDate(Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
                                                LocalDate productionDate) {
        if (CollectionUtils.isEmpty(quotaMap) || productionDate == null) {
            return null;
        }
        for (LocalDate date : quotaMap.keySet()) {
            if (date != null && date.isAfter(productionDate)) {
                return date;
            }
        }
        return null;
    }

    /**
     * 判断小额历史欠产场景下，续作最终结果是否已经覆盖后续日计划。
     * <p>滚动账本会优先消费首日历史欠产，不能仅凭后续日期 remainingQty 判断是否需要增机台。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return true-后续日计划已由当前续作机台覆盖；false-仍需按缺口补偿
     */
    private boolean isSmallShortageFuturePlanCoveredByContinuousResults(LhScheduleContext context,
                                                                        SkuScheduleDTO sourceSku) {
        if (!DailyMachineExpansionPlanner.shouldAllowSmallShortageRolling(context, sourceSku)
                || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return false;
        }
        boolean first = true;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sourceSku.getDailyPlanQuotaMap().entrySet()) {
            if (first) {
                first = false;
                continue;
            }
            SkuDailyPlanQuotaDTO quota = entry.getValue();
            int dayPlanQty = quota == null ? 0 : Math.max(0, quota.getDayPlanQty());
            if (dayPlanQty <= 0) {
                continue;
            }
            int scheduledQty = resolveContinuousScheduledQtyByProductionDate(context, sourceSku, entry.getKey());
            if (scheduledQty < dayPlanQty) {
                return false;
            }
        }
        return true;
    }

    /**
     * 汇总同一共享账本续作阶段在指定业务日的已排产量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param productionDate 业务日
     * @return 已排产量
     */
    private int resolveContinuousScheduledQtyByProductionDate(LhScheduleContext context,
                                                              SkuScheduleDTO sourceSku,
                                                              LocalDate productionDate) {
        if (context == null || sourceSku == null || productionDate == null
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (CollectionUtils.isEmpty(shifts)) {
            shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        }
        int scheduledQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isPureContinuousResult(result)) {
                continue;
            }
            SkuScheduleDTO resultSourceSku = resolveResultSourceSku(context, result);
            if (resultSourceSku == null || resultSourceSku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()) {
                continue;
            }
            scheduledQty += resolveResultScheduledQtyByProductionDate(result, shifts, productionDate);
        }
        return Math.max(0, scheduledQty);
    }

    /**
     * 汇总单条结果在指定业务日的班次排产量。
     *
     * @param result 排程结果
     * @param shifts 排程窗口班次
     * @param productionDate 业务日
     * @return 已排产量
     */
    private int resolveResultScheduledQtyByProductionDate(LhScheduleResult result,
                                                          List<LhShiftConfigVO> shifts,
                                                          LocalDate productionDate) {
        if (result == null || CollectionUtils.isEmpty(shifts) || productionDate == null) {
            return 0;
        }
        int scheduledQty = 0;
        for (LhShiftConfigVO shift : shifts) {
            if (shift == null || shift.getWorkDate() == null || shift.getShiftIndex() == null) {
                continue;
            }
            LocalDate shiftWorkDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            if (!productionDate.equals(shiftWorkDate)) {
                continue;
            }
            Integer shiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            scheduledQty += shiftPlanQty == null ? 0 : Math.max(0, shiftPlanQty);
        }
        return Math.max(0, scheduledQty);
    }

    /**
     * 输出续作增机台补偿决策日志。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @param shortageQuotaPlan 欠产账本准备结果
     * @param compensationQty 补偿量
     */
    private void logContinuousExpansionDecision(LhScheduleContext context,
                                                SkuScheduleDTO sourceSku,
                                                DailyMachineShortageQuotaPlan shortageQuotaPlan,
                                                int compensationQty) {
        if (context == null || sourceSku == null || shortageQuotaPlan == null) {
            return;
        }
        int scheduledQty = resolveScheduledQtyBySourceSku(context, sourceSku);
        int quotaRemainingQty = SkuDailyPlanQuotaUtil.sumRemainingQty(sourceSku.getDailyPlanQuotaMap());
        // remainingDemandExists 仅表示业务目标或日计划账本仍有余量；是否真正增加机台以补偿量为准。
        boolean remainingDemandExists = DailyMachineExpansionPlanner.needMoreMachine(context, sourceSku);
        boolean addMachineDecision = compensationQty > 0;
        log.info("续作增机台补偿判断, scheduleDate: {}, materialCode: {}, skuType: {}, continuousMachines: {}, "
                        + "noWindowPlan: {}, forceEndingByNoFuturePlan: {}, strictShortageOnly: {}, "
                        + "historyShortageQty: {}, threshold: {}, windowDayPlanQty: {}, "
                        + "futurePlanQtyAfterWindow: {}, scheduledQty: {}, quotaRemainingQty: {}, "
                        + "remainingDemandExists: {}, addMachineDecision: {}, compensationQty: {}, "
                        + "strictTargetQty: {}, allowFullShift: {}",
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()), sourceSku.getMaterialCode(),
                sourceSku.getConstructionStage(), resolveContinuousMachineCodes(context, sourceSku),
                shortageQuotaPlan.isNoWindowPlan(), shortageQuotaPlan.isForceEndingByNoFuturePlan(),
                sourceSku.isStrictNewSpecShortageOnly(), shortageQuotaPlan.getHistoryShortageQty(),
                shortageQuotaPlan.getShortageAddMachineThreshold(), shortageQuotaPlan.getWindowDayPlanQty(),
                shortageQuotaPlan.getFutureMonthPlanQtyAfterWindow(), scheduledQty, quotaRemainingQty,
                remainingDemandExists, addMachineDecision, compensationQty, sourceSku.isStrictTargetQty(),
                ProductionQuantityPolicy.from(sourceSku, sourceSku.isStrictTargetQty()).isAllowFillStartedShift());
    }

    /**
     * 汇总当前来源SKU的续作机台列表。
     *
     * @param context 排程上下文
     * @param sourceSku 来源续作SKU
     * @return 机台列表
     */
    private String resolveContinuousMachineCodes(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            return "";
        }
        List<String> machineCodeList = new ArrayList<String>(4);
        for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
            if (sku == null || sku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()
                    || StringUtils.isEmpty(sku.getContinuousMachineCode())) {
                continue;
            }
            machineCodeList.add(sku.getContinuousMachineCode());
        }
        return String.join(",", machineCodeList);
    }

    /**
     * 判断是否允许按日计划账本剩余额度生成续作补偿SKU。
     *
     * @param sourceSku 来源续作SKU
     * @return true-允许补偿剩余日计划额度，false-不允许
     */
    private boolean shouldCompensateRemainingDailyQuota(SkuScheduleDTO sourceSku) {
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku,
                sourceSku != null && sourceSku.isStrictTargetQty());
        return policy.isAllowFillStartedShift() && !policy.isStrictUpperLimit();
    }

    /**
     * 汇总指定来源SKU已生成的续作阶段排产量。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return 已排量
     */
    private int resolveScheduledQtyBySourceSku(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        int scheduledQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!isContinuousPhaseResult(result)) {
                continue;
            }
            if (resolveResultSourceSku(context, result) != sourceSku) {
                continue;
            }
            scheduledQty += ShiftFieldUtil.resolveScheduledQty(result);
        }
        return Math.max(0, scheduledQty);
    }

    /**
     * 判断是否已存在当前续作SKU的普通补偿副本，原机喷砂恢复保留独立机会。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return true-已存在，false-不存在
     */
    private boolean hasContinuousCompensationSku(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (CollectionUtils.isEmpty(context.getNewSpecSkuList()) || sourceSku == null) {
            return false;
        }
        for (SkuScheduleDTO newSpecSku : context.getNewSpecSkuList()) {
            if (newSpecSku == null || ContinuationSandBlastRecoveryService.isRecoveryCandidate(newSpecSku)) {
                continue;
            }
            if (StringUtils.equals(newSpecSku.getMaterialCode(), sourceSku.getMaterialCode())
                    && StringUtils.equals(StringUtils.trimToEmpty(newSpecSku.getProductStatus()),
                    StringUtils.trimToEmpty(sourceSku.getProductStatus()))
                    && newSpecSku.getDailyPlanQuotaMap() == sourceSku.getDailyPlanQuotaMap()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 复制续作SKU为新增补偿SKU。
     *
     * @param context 共享数量账本及派生需求归属的排程上下文
     * @param sourceSku 来源续作SKU
     * @param productionRemainingQty 实际可生产余量
     * @param addMachineTriggerQty dayN 增机触发差额
     * @param firstAddMachineProductionDate 首次允许新增机台的业务日期
     * @param activeMachineCount 当前有效续作机台数
     * @param requiredMachineCount dayN要求的最小机台数
     * @param shortageMachineCount 当前缺少的机台数
     * @param addMachineDayPlanQty 首次增机日的原始日计划量
     * @param preferredReleasedMachineCode 同物料同状态分组中已经真实释放的原续作机台
     * @return 新增补偿SKU
     */
    private SkuScheduleDTO copyContinuousCompensationSku(LhScheduleContext context,
                                                         SkuScheduleDTO sourceSku,
                                                         int productionRemainingQty,
                                                         int addMachineTriggerQty,
                                                         LocalDate firstAddMachineProductionDate,
                                                         int activeMachineCount,
                                                         int requiredMachineCount,
                                                         int shortageMachineCount,
                                                         int addMachineDayPlanQty,
                                                         String preferredReleasedMachineCode) {
        SkuScheduleDTO compensationSku = new SkuScheduleDTO();
        BeanUtil.copyProperties(sourceSku, compensationSku);
        // 通用补机副本不携带喷砂迁移身份，由具体喷砂回流入口单独绑定来源事件。
        compensationSku.setOnlySandBlastRequeueSourceMachineCode(null);
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sourceSku, sourceSku.isStrictTargetQty());
        compensationSku.setScheduleType(ScheduleTypeEnum.NEW_SPEC.getCode());
        compensationSku.setSourceType(SkuScheduleSourceTypeEnum.CONTINUATION_ADD_MACHINE.getCode());
        compensationSku.setContinuousMachineCode(null);
        /*
         * 只保留同物料同状态分组中已真实释放的原续作机台，作为“轮到当前SKU时
         * 的优先候选”，不在S4.4提前锁机：
         * S4.5仍先执行统一SKU排序、硬过滤和真实可开产班次筛选，只有原机台仍在
         * 当轮候选集中时才优先尝试；原机台已被占用或不满足约束时，继续回落普通候选顺序。
         */
        compensationSku.setPreferredContinuousMachineCode(preferredReleasedMachineCode);
        compensationSku.setContinuousCompensationSku(true);
        // 补偿副本与来源续作共享同一物料状态账本，只初始化候选视图，禁止重新同步并放大已消费额度。
        compensationSku.setTargetScheduleQty(productionRemainingQty);
        compensationSku.setPendingQty(productionRemainingQty);
        compensationSku.setRemainingScheduleQty(productionRemainingQty);
        compensationSku.setStrictTargetQty(policy.isStrictUpperLimit());
        compensationSku.setFirstAddMachineProductionDate(firstAddMachineProductionDate);
        compensationSku.setContinuationActiveMachineCount(Math.max(0, activeMachineCount));
        compensationSku.setContinuationRequiredMachineCount(Math.max(0, requiredMachineCount));
        compensationSku.setContinuationShortageMachineCount(Math.max(0, shortageMachineCount));
        compensationSku.setContinuationAddMachineDayPlanQty(Math.max(0, addMachineDayPlanQty));
        compensationSku.setContinuationAddMachineTriggerQty(Math.max(0, addMachineTriggerQty));
        // 复用同一份日计划账本，作为续作补偿SKU与来源续作SKU的共享归属锚点。
        compensationSku.setDailyPlanQuotaMap(sourceSku.getDailyPlanQuotaMap());
        // 显式传递窗口后下一日（T+3）与后续月计划量，确保补偿SKU进入新增链路后仍能按 dayN 节奏
        // 后看 T+3 判断是否需要增机台，避免 BeanUtil 未复制导致 T+3=0 误判已满足。
        compensationSku.setNextDayPlanQtyAfterWindow(sourceSku.getNextDayPlanQtyAfterWindow());
        compensationSku.setFutureMonthPlanQtyAfterWindow(sourceSku.getFutureMonthPlanQtyAfterWindow());
        // 续作加机副本继承原始需求身份和正常开产日期，不使用受限后的实际日期重新分类。
        unscheduledResultCollector.bindDerivedDemand(
                context, sourceSku, compensationSku);
        return compensationSku;
    }

    /**
     * 解析续作加机台候选可在S4.5当轮优先尝试的真实释放机台。
     *
     * <p>当前仍在生产的原续作机台不能作为“重新启用”目标，否则会提前关闭历史候选分层并
     * 误导新增选机。这里只从同物料、同产品状态的续作副本中查找已经被S4.4真实登记释放的
     * 机台；找到后仅把编码传给S4.5，是否仍在当轮候选、模具是否完全一致继续由S4.5判断。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 当前续作加机台来源SKU
     * @return 可优先尝试的真实释放机台；不存在时返回null
     */
    private String resolvePreferredReleasedContinuousMachineCode(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku) {
        if (Objects.isNull(context) || Objects.isNull(sourceSku)
                || CollectionUtils.isEmpty(context.getContinuousSkuList())
                || CollectionUtils.isEmpty(context.getReleasedContinuousMachineCodeSet())) {
            return null;
        }
        for (SkuScheduleDTO continuousSku : context.getContinuousSkuList()) {
            if (Objects.isNull(continuousSku)
                    || !StringUtils.equals(
                    continuousSku.getMaterialCode(), sourceSku.getMaterialCode())
                    || !StringUtils.equals(
                    StringUtils.trimToEmpty(continuousSku.getProductStatus()),
                    StringUtils.trimToEmpty(sourceSku.getProductStatus()))
                    || StringUtils.isEmpty(continuousSku.getContinuousMachineCode())
                    || !context.getReleasedContinuousMachineCodeSet().contains(
                    continuousSku.getContinuousMachineCode())
                    || context.getOnlySandBlastContinuationReleaseWindowMap()
                    .containsKey(continuousSku.getContinuousMachineCode())) {
                continue;
            }
            return continuousSku.getContinuousMachineCode();
        }
        return null;
    }

    /**
     * 扣减单条续作结果占用的日计划额度，普通余量组也保存可受控恢复的实际消费凭证。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param result 续作结果
     * @param shifts 排程窗口班次
     */
    private void applyContinuousBlockToDailyQuota(LhScheduleContext context,
                                                  SkuScheduleDTO sku,
                                                  LhScheduleResult result,
                                                  List<LhShiftConfigVO> shifts) {
        // 胎胚公共预算必须识别已正式消费的具体结果，不能在无精度计划时丢失消费来源。
        PreviousAlternatePlanReleaseEvent historicalEvent = context.getPreviousAlternateReleaseEventMap()
                .get(result.getLhMachineCode());
        boolean historicalEnding = Objects.nonNull(historicalEvent) && historicalEvent.isRemainderFinishDeferred();
        if (context.getMaintenancePlanMap().isEmpty() && !historicalEnding
                && !context.getContinuationSurplusEndingAllocatedResults().contains(result)
                && !this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku)) {
            this.consumeContinuousBlockToDailyQuota(context, sku, result, shifts);
            return;
        }
        ContinuousProductionConsumption.Before before = ContinuousProductionConsumption.captureBefore(
                sku, this.getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, sku));
        this.consumeContinuousBlockToDailyQuota(context, sku, result, shifts);
        context.getContinuousProductionConsumptionMap().put(result,
                before.complete(sku, this.getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, sku)));
    }

    /**
     * 执行单条续作实际扣账，外层记录每个dayN的消费来源以支持精度受控重算。
     * @param context 排程上下文
     * @param sku 来源SKU
     * @param result 待提交结果
     * @param shifts 完整班次
     */
    private void consumeContinuousBlockToDailyQuota(LhScheduleContext context, SkuScheduleDTO sku,
                                                    LhScheduleResult result, List<LhShiftConfigVO> shifts) {
        int cappedQty = getTargetScheduleQtyResolver().capResultByProductionRemainingQty(
                context, sku, result, shifts, "续作排产");
        if (cappedQty <= 0) {
            refreshResultSummary(context, result, shifts);
            return;
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap = sku.getDailyPlanQuotaMap();
        if (CollectionUtils.isEmpty(quotaMap)) {
            refreshResultSummary(context, result, shifts);
            int actualQty = result.getDailyPlanQty() != null ? result.getDailyPlanQty() : 0;
            int ledgerDeductQty = resolveContinuousLedgerDeductQtyForEndingAllowedOverQty(
                    context, result, actualQty);
            getTargetScheduleQtyResolver().deductProductionRemainingQty(
                    context, sku, ledgerDeductQty, "续作排产", result.getLhMachineCode());
            return;
        }
        int totalShiftFillOverQty = 0;
        for (LhShiftConfigVO shift : shifts) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (planQty == null || planQty <= 0 || shift.getWorkDate() == null) {
                continue;
            }
            LocalDate productionDate = shift.getWorkDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            SkuDailyPlanQuotaDTO quota = quotaMap.get(productionDate);
            if (quota == null) {
                continue;
            }
            int consumedQty = SkuDailyPlanQuotaUtil.consumeRollingQuota(quotaMap, productionDate, planQty);
            int overQty = planQty - consumedQty;
            if (overQty <= 0) {
                continue;
            }
            // 通过 SKU 标记判断收尾，不受 refreshContinuousEndingFlagByResult 翻转 isEnd 影响
            boolean endingSku = sku != null && StringUtils.equals(SkuTagEnum.ENDING.getCode(), sku.getSkuTag());
            if (endingSku || context.getContinuationSurplusEndingAllocatedResults().contains(result)) {
                // 收尾SKU的结果保留完整计划量不截断，超排部分记入 shiftFillOverQty 保持账本可追溯
                if (overQty > 0) {
                    quota.setShiftFillOverQty(quota.getShiftFillOverQty() + overQty);
                    totalShiftFillOverQty += overQty;
                }
                continue;
            }
            // 续作清尾余量不能被 dayN 回裁；仅补历史欠产和普通严格目标仍保留目标上限。
            if (sku != null && sku.isStrictTargetQty() && !shouldKeepContinuousSurplusOverDailyQuota(sku)) {
                trimShiftPlanQty(result, shift.getShiftIndex(), consumedQty);
            }
            quota.setShiftFillOverQty(quota.getShiftFillOverQty() + overQty);
            totalShiftFillOverQty += overQty;
            log.debug("续作班次满班补齐超排, materialCode: {}, 日期: {}, 班次: {}, 排产量: {}, 超排: {}",
                    sku.getMaterialCode(), productionDate, shift.getShiftIndex(), planQty, overQty);
        }
        if (totalShiftFillOverQty > 0) {
            sku.setShiftFillOverQty(sku.getShiftFillOverQty() + totalShiftFillOverQty);
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    sku.getMaterialCode(), sku.getProductStatus());
            context.getSkuShiftFillOverQtyMap().merge(skuKey, totalShiftFillOverQty, Integer::sum);
        }
        refreshResultSummary(context, result, shifts);
        int actualQty = result.getDailyPlanQty() != null ? result.getDailyPlanQty() : 0;
        int ledgerDeductQty = resolveContinuousLedgerDeductQtyForEndingAllowedOverQty(
                context, result, actualQty);
        getTargetScheduleQtyResolver().deductProductionRemainingQty(
                context, sku, ledgerDeductQty, "续作排产", result.getLhMachineCode());
    }

    /**
     * 解析续作结果实际消费账本扣减量。
     * <p>共用胎胚错峰后延和主销/常规收尾补满都属于收尾规则例外，补量不能继续消耗SKU普通目标量账本。</p>
     * <p>因此账本只扣除“结果总量 - 收尾规则允许超量”，严格收口和结果校验仍可通过允许超量识别该部分不是普通超排。</p>
     *
     * @param context 排程上下文
     * @param result 续作结果
     * @param actualQty 结果当前排产量
     * @return 实际消费账本扣减量
     */
    private int resolveContinuousLedgerDeductQtyForEndingAllowedOverQty(LhScheduleContext context,
                                                                        LhScheduleResult result,
                                                                        int actualQty) {
        if (actualQty <= 0 || Objects.isNull(context) || Objects.isNull(result)) {
            return Math.max(0, actualQty);
        }
        int allowedOverQty = resolveEndingAllowedOverQty(context, result);
        if (allowedOverQty <= 0) {
            return Math.max(0, actualQty);
        }
        return Math.max(0, actualQty - allowedOverQty);
    }

    /**
     * 回裁单个续作班次计划量，并清空失效的结束时刻，交给收口阶段重新推导真实完工时刻。
     *
     * @param result 排程结果
     * @param shiftIndex 班次索引
     * @param trimmedQty 回裁后的计划量
     */
    private void trimShiftPlanQty(LhScheduleResult result, int shiftIndex, int trimmedQty) {
        Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
        if (trimmedQty <= 0) {
            setShiftPlanQty(result, shiftIndex, 0, null, null);
            return;
        }
        setShiftPlanQty(result, shiftIndex, trimmedQty, shiftStartTime, null);
    }

    /**
     * 判断续作清尾余量是否应保留超出窗口日计划账本的排产结果。
     *
     * @param sku 续作SKU
     * @return true-保留结果计划量，false-按严格目标回裁
     */
    private boolean shouldKeepContinuousSurplusOverDailyQuota(SkuScheduleDTO sku) {
        if (sku == null || sku.isStrictNewSpecShortageOnly()) {
            return false;
        }
        int surplusQty = Math.max(0, sku.getSurplusQty());
        if (surplusQty <= 0 || Math.max(0, sku.getFutureMonthPlanQtyAfterWindow()) > 0) {
            return false;
        }
        return surplusQty > sumDailyPlanQty(sku.getDailyPlanQuotaMap());
    }

    /**
     * 在最终保留结果集中推导上一条有效结果。
     *
     * @param machineResults 机台有效结果列表
     * @param latestResult 最新结果
     * @return 上一条有效结果
     */
    private LhScheduleResult resolvePreviousMachineResult(List<LhScheduleResult> machineResults, LhScheduleResult latestResult) {
        if (CollectionUtils.isEmpty(machineResults) || latestResult == null) {
            return null;
        }
        return machineResults.stream()
                .filter(result -> result != null
                        && result != latestResult
                        && result.getSpecEndTime() != null)
                .max(Comparator.comparing(LhScheduleResult::getSpecEndTime))
                .orElse(null);
    }

    /**
     * 判断结果是否属于可驱动机台终态的有效结果。
     * <p>除续作结果外，S4.4 产生的换活字块结果也需要参与机台终态回写，
     * 否则会在 S4.5 选机时丢失真实收尾时间。</p>
     *
     * @param result 排程结果
     * @return true-有效结果；false-非有效结果
     */
    private boolean isEffectiveContinuousResult(LhScheduleContext context, LhScheduleResult result) {
        return isContinuousPhaseResult(result)
                && ((result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0)
                || context.isContinuousStopHoldMachine(result.getLhMachineCode()))
                && result.getSpecEndTime() != null
                && !isReleasedFirstDayNoPlanPlaceholderResult(context, result)
                && StringUtils.isNotEmpty(result.getLhMachineCode());
    }

    /**
     * 判断结果是否属于“首日无计划但后续有计划”的释放续作占位结果。
     * <p>这类结果仍需保留在续作结果集里参与账本扣减和后续补偿判断，
     * 但不能在 S4.4 收口后继续把机台运行态锁定在原续作机台上。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return true-释放续作占位结果
     */
    private boolean isReleasedFirstDayNoPlanPlaceholderResult(LhScheduleContext context, LhScheduleResult result) {
        if (context == null || result == null || !isPureContinuousResult(result)
                || StringUtils.isEmpty(result.getLhMachineCode())
                || CollectionUtils.isEmpty(context.getFirstDayNoPlanReleasedContinuousMachineCodeSet())) {
            return false;
        }
        return context.getFirstDayNoPlanReleasedContinuousMachineCodeSet().contains(result.getLhMachineCode());
    }

    /**
     * 判断结果是否属于续作阶段结果（含换活字块）。
     *
     * @param result 排程结果
     * @return true-续作阶段结果；false-非续作阶段结果
     */
    private boolean isContinuousPhaseResult(LhScheduleResult result) {
        if (result == null) {
            return false;
        }
        return CONTINUOUS_SCHEDULE_TYPE.equals(result.getScheduleType())
                || "1".equals(result.getIsTypeBlock());
    }

    /**
     * 判断结果是否为纯续作结果。
     * <p>续作多机台降模只处理原在机SKU，不能把换活字块结果混入同SKU多机台降模。</p>
     *
     * @param result 排程结果
     * @return true-纯续作结果
     */
    private boolean isPureContinuousResult(LhScheduleResult result) {
        return resultSupport.isPureContinuousResult(result);
    }

    /**
     * 根据最终有效结果回写机台状态。
     *
     * @param context 排程上下文
     * @param machine 机台
     * @param result 最终有效续作结果
     */
    private void applyMachineStateFromResult(LhScheduleContext context,
                                             MachineScheduleDTO machine,
                                             LhScheduleResult result,
                                             LhScheduleResult previousResult) {
        String previousMaterialCode = null;
        String previousMaterialDesc = null;
        if (previousResult != null) {
            previousMaterialCode = previousResult.getMaterialCode();
            previousMaterialDesc = previousResult.getMaterialDesc();
        } else if (machine != null && StringUtils.isNotEmpty(machine.getMachineCode())) {
            MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machine.getMachineCode());
            if (initialMachine != null) {
                previousMaterialCode = initialMachine.getCurrentMaterialCode();
                previousMaterialDesc = initialMachine.getCurrentMaterialDesc();
            }
        }
        machine.setCurrentMaterialCode(result.getMaterialCode());
        machine.setCurrentMaterialDesc(result.getMaterialDesc());
        machine.setPreviousMaterialCode(previousMaterialCode);
        machine.setPreviousMaterialDesc(previousMaterialDesc);
        machine.setPreviousSpecCode(result.getSpecCode());
        machine.setPreviousProSize(resolveMaterialProSize(context, result.getMaterialCode()));
        machine.setEstimatedEndTime(result.getSpecEndTime());
        machine.setEnding("1".equals(result.getIsEnd()) && result.getSpecEndTime() != null);
    }

    /**
     * 回退机台状态到初始化快照，避免沿用失效衔接状态。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param machine 当前机台对象
     */
    private void restoreMachineStateFromInitial(LhScheduleContext context, String machineCode, MachineScheduleDTO machine) {
        if (context == null || machine == null || StringUtils.isEmpty(machineCode)) {
            return;
        }
        MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machineCode);
        if (initialMachine == null) {
            return;
        }
        machine.setCurrentMaterialCode(initialMachine.getCurrentMaterialCode());
        machine.setCurrentMaterialDesc(initialMachine.getCurrentMaterialDesc());
        machine.setPreviousMaterialCode(initialMachine.getPreviousMaterialCode());
        machine.setPreviousMaterialDesc(initialMachine.getPreviousMaterialDesc());
        machine.setPreviousSpecCode(initialMachine.getPreviousSpecCode());
        machine.setPreviousProSize(initialMachine.getPreviousProSize());
        machine.setEstimatedEndTime(initialMachine.getEstimatedEndTime());
        machine.setEnding(initialMachine.isEnding());
        if (context.getReleasedContinuousMachineCodeSet().contains(machineCode)) {
            Date releaseTime = this.resolveReleasedContinuousMachineAvailableTime(context, machine);
            // 续作降模或零计划移除后，机台已释放给换活字块/新增链路，不能继续沿用前批次收尾时间占用窗口。
            machine.setEstimatedEndTime(releaseTime);
            machine.setEnding(false);
            log.info("续作释放机台状态回写完成, machineCode: {}, initialEndTime: {}, releaseTime: {}, "
                            + "effect: S4.4/S4.5按释放后时间重新选机",
                    machineCode, LhScheduleTimeUtil.formatDateTime(initialMachine.getEstimatedEndTime()),
                    LhScheduleTimeUtil.formatDateTime(releaseTime));
        }
    }

    /**
     * 解析续作释放机台可重新参与排产的时间。
     *
     * @param context 排程上下文
     * @param machine 待释放机台
     * @return 释放后可用时间；窗口首班及窗口起点已开始的清洗/停机约束共同决定
     */
    private Date resolveReleasedContinuousMachineAvailableTime(LhScheduleContext context,
                                                               MachineScheduleDTO machine) {
        if (Objects.isNull(context)) {
            return null;
        }
        if (!CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            LhShiftConfigVO firstShift = context.getScheduleWindowShifts().get(0);
            if (Objects.nonNull(firstShift) && Objects.nonNull(firstShift.getShiftStartDateTime())) {
                return MachineCleaningOverlapUtil.resolveEarliestAvailableTime(
                        firstShift.getShiftStartDateTime(),
                        Objects.nonNull(machine) ? this.resolveMachineCleaningWindowList(context, machine.getMachineCode()) : null,
                        Objects.nonNull(machine) ? machine.getPlanStopStartTime() : null,
                        Objects.nonNull(machine) ? machine.getPlanStopEndTime() : null);
            }
        }
        return context.getScheduleDate();
    }

    /**
     * 解析物料规格英寸，用于机台前规格回写。
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @return 规格英寸
     */
    private String resolveMaterialProSize(LhScheduleContext context, String materialCode) {
        if (context == null || StringUtils.isEmpty(materialCode)) {
            return null;
        }
        MdmMaterialInfo materialInfo = context.getMaterialInfoMap().get(materialCode);
        if (materialInfo != null && StringUtils.isNotEmpty(materialInfo.getProSize())) {
            return materialInfo.getProSize();
        }
        SkuScheduleDTO sku = findSkuDto(context, materialCode);
        return sku != null ? sku.getProSize() : null;
    }

    /**
     * 计算来源SKU剩余待排数量（续作零计划未排口径）。
     *
     * @param context 排程上下文
     * @param continuationGroupKey 来源续作共享账本分组键
     * @param sku 来源SKU
     * @return 剩余待排数量
     */
    private int resolveRemainingUnscheduledQty(LhScheduleContext context,
                                               String continuationGroupKey,
                                               SkuScheduleDTO sku) {
        if (sku == null || StringUtils.isEmpty(continuationGroupKey)) {
            return 0;
        }
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku)) {
            return this.getTargetScheduleQtyResolver().resolveSharedEmbryoEndingUnscheduledQty(context,
                    MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus()));
        }
        if (isSingleMachineReducedContinuationGroup(context, sku)) {
            // 单机降模释放的零结果不代表本轮未排，剩余余量继续由后续排程承接。
            return 0;
        }
        if (isReducedContinuationGroup(context, sku)
                && resolveEffectiveContinuousPhaseScheduledQty(context, continuationGroupKey) > 0) {
            // 逐日降模释放的零结果机台不代表本轮未排：同组保留机台仍在产，
            // 剩余收尾余量由保留机台顺延到下一滚动窗口承接，不写“裁剪为0”未排记录。
            return 0;
        }
        int targetScheduleQty = this.resolveZeroPlanControlTargetQty(context, sku);
        int retainedQty = resolveEffectiveContinuousPhaseScheduledQty(context, continuationGroupKey);
        if (shouldUseTargetQtyForContinuationReduction(sku)) {
            // 同物料多机台清尾可能来自多个运行态SKU副本，零结果未排需按物料最终有效排量对账。
            retainedQty = Math.max(retainedQty,
                    resolveEffectiveScheduledQty(
                            context, sku.getMaterialCode(), sku.getProductStatus(), CONTINUOUS_SCHEDULE_TYPE));
        }
        return Math.max(targetScheduleQty - retainedQty, 0);
    }

    /**
     * 统计同续作业务分组在续作阶段最终保留的有效计划量（含换活字块）。
     *
     * @param context 排程上下文
     * @param continuationGroupKey 续作业务分组键
     * @return 有效计划量
     */
    private int resolveEffectiveContinuousPhaseScheduledQty(LhScheduleContext context, String continuationGroupKey) {
        if (context == null || StringUtils.isEmpty(continuationGroupKey)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        int totalQty = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result == null
                    || !isContinuousPhaseResult(result)
                    || result.getDailyPlanQty() == null
                    || result.getDailyPlanQty() <= 0) {
                continue;
            }
            if (!StringUtils.equals(resolveContinuationGroupKey(context, result), continuationGroupKey)) {
                continue;
            }
            totalQty += result.getDailyPlanQty();
        }
        return totalQty;
    }

    /**
     * 统计同物料最终仍保留在结果列表中的有效计划量。
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @param scheduleType 排产类型
     * @return 有效计划量
     */
    private int resolveEffectiveScheduledQty(LhScheduleContext context,
                                             String materialCode,
                                             String productStatus,
                                             String scheduleType) {
        if (context == null || StringUtils.isEmpty(materialCode) || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        int totalQty = 0;
        boolean embryoEnding = context.getSharedEmbryoStockEndingIdentityMap().containsKey(
                MonthPlanDateResolver.buildMaterialStatusKey(materialCode, productStatus));
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result == null
                    || (embryoEnding && LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                    || !StringUtils.equals(materialCode, result.getMaterialCode())
                    || !StringUtils.equals(StringUtils.trimToEmpty(productStatus),
                    StringUtils.trimToEmpty(result.getProductStatus()))
                    || !StringUtils.equals(scheduleType, result.getScheduleType())
                    || result.getDailyPlanQty() == null
                    || result.getDailyPlanQty() <= 0) {
                continue;
            }
            totalQty += result.getDailyPlanQty();
        }
        return totalQty;
    }

    /**
     * 按物料维度写入/合并未排结果，保证同物料仅一条记录。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @param unscheduledQty 未排数量
     */
    private void mergeUnscheduledResultBySku(LhScheduleContext context, SkuScheduleDTO sku, int unscheduledQty) {
        if (context == null || sku == null || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        if (isZeroPlanUnscheduledCoveredBySkuResult(context, sku)) {
            LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
            if (existing != null && StringUtils.equals(ZERO_PLAN_UNSCHEDULED_REASON, existing.getUnscheduledReason())) {
                unscheduledResultCollector.discard(context, existing);
            }
            log.info("续作零结果未排跳过, materialCode: {}, 原未排量: {}, 原因: 同物料续作有效排量已覆盖清尾目标",
                    sku.getMaterialCode(), Math.max(unscheduledQty, 0));
            return;
        }
        LhUnscheduledResult existing = unscheduledResultCollector.find(context, sku);
        if (existing != null) {
            int existingQty = existing.getUnscheduledQty() != null ? existing.getUnscheduledQty() : 0;
            existing.setUnscheduledQty(existingQty + Math.max(unscheduledQty, 0));
            if (StringUtils.isEmpty(existing.getUnscheduledReason())) {
                existing.setUnscheduledReason(ZERO_PLAN_UNSCHEDULED_REASON);
            }
            return;
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setUnscheduledQty(Math.max(unscheduledQty, 0));
        unscheduled.setUnscheduledReason(ZERO_PLAN_UNSCHEDULED_REASON);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 移除已被同物料续作有效结果覆盖的零结果未排误报。
     *
     * @param context 排程上下文
     */
    private void removeCoveredZeroPlanContinuousUnscheduledResults(LhScheduleContext context) {
        if (context == null || CollectionUtils.isEmpty(context.getUnscheduledResultList())) {
            return;
        }
        Iterator<LhUnscheduledResult> iterator = context.getUnscheduledResultList().iterator();
        while (iterator.hasNext()) {
            LhUnscheduledResult unscheduled = iterator.next();
            if (unscheduled == null
                    || StringUtils.isEmpty(unscheduled.getMaterialCode())) {
                continue;
            }
            String unscheduledReason = unscheduled.getUnscheduledReason();
            boolean legacyZeroPlan = StringUtils.equals(ZERO_PLAN_UNSCHEDULED_REASON, unscheduledReason);
            boolean retainedPlanZero =
                    StringUtils.equals(NO_RETAINED_PLAN_ZERO_TARGET_UNSCHEDULED_REASON, unscheduledReason);
            boolean retainedPlanPrecision =
                    StringUtils.equals(NO_RETAINED_PLAN_PRECISION_UNSCHEDULED_REASON, unscheduledReason);
            if (!legacyZeroPlan && !retainedPlanZero && !retainedPlanPrecision) {
                continue;
            }
            SkuScheduleDTO sku = findSkuDto(
                    context, unscheduled.getMaterialCode(), unscheduled.getProductStatus());
            if (isZeroPlanUnscheduledCoveredBySkuResult(context, sku)) {
                iterator.remove();
                log.info("续作零结果未排最终清理, materialCode: {}, unscheduledQty: {}, 原因: 同物料续作有效排量已覆盖清尾目标",
                        unscheduled.getMaterialCode(), unscheduled.getUnscheduledQty());
                continue;
            }
            if (retainedPlanZero || retainedPlanPrecision
                    || Objects.nonNull(this.resolveRemainderFinishSourceSku(context, sku))) {
                if (Objects.isNull(sku)) {
                    continue;
                }
                int controlTargetQty = this.resolveZeroPlanControlTargetQty(context, sku);
                int retainedQty = resolveEffectiveScheduledQty(
                        context, unscheduled.getMaterialCode(), unscheduled.getProductStatus(),
                        CONTINUOUS_SCHEDULE_TYPE);
                int remainingQty = Math.max(0, controlTargetQty - retainedQty);
                int currentQty = unscheduled.getUnscheduledQty() != null ? unscheduled.getUnscheduledQty() : 0;
                if (remainingQty <= 0) {
                    iterator.remove();
                    log.info("续作无保留计划量未排最终清理, materialCode: {}, unscheduledQty: {}, "
                                    + "原因: 同物料续作有效排量已覆盖或无剩余需求",
                            unscheduled.getMaterialCode(), currentQty);
                    continue;
                }
                if (currentQty > remainingQty) {
                    unscheduled.setUnscheduledQty(remainingQty);
                    log.info("续作无保留计划量未排数量按有效排量修正, materialCode: {}, 原未排量: {}, 修正后: {}, "
                                    + "controlTargetQty: {}, retainedQty: {}",
                            unscheduled.getMaterialCode(), currentQty, remainingQty,
                            controlTargetQty, retainedQty);
                }
            } else {
                int controlTargetQty = this.resolveZeroPlanControlTargetQty(context, sku);
                int retainedQty = resolveEffectiveScheduledQty(
                        context, unscheduled.getMaterialCode(), unscheduled.getProductStatus(),
                        CONTINUOUS_SCHEDULE_TYPE);
                log.info("续作零结果未排保留, materialCode: {}, unscheduledQty: {}, controlTargetQty: {}, retainedQty: {}, "
                                + "targetScheduleQty: {}, surplusQty: {}, embryoStock: {}",
                        unscheduled.getMaterialCode(), unscheduled.getUnscheduledQty(), controlTargetQty, retainedQty,
                        sku != null ? sku.resolveTargetScheduleQty() : null,
                        sku != null ? sku.getSurplusQty() : null,
                        sku != null ? sku.getEmbryoStock() : null);
            }
        }
    }

    /**
     * 判断同物料续作有效结果是否已经覆盖零结果未排量。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @return true-已覆盖，不需要写入裁剪未排
     */
    private boolean isZeroPlanUnscheduledCoveredBySkuResult(LhScheduleContext context, SkuScheduleDTO sku) {
        if (sku == null) {
            return false;
        }
        int controlTargetQty = this.resolveZeroPlanControlTargetQty(context, sku);
        if (controlTargetQty <= 0) {
            return false;
        }
        int retainedQty = resolveEffectiveScheduledQty(
                context, sku.getMaterialCode(), sku.getProductStatus(), CONTINUOUS_SCHEDULE_TYPE);
        return retainedQty >= controlTargetQty;
    }

    /**
     * 按类型解析零结果未排目标；胎胚使用冻结份额，普通余量保持原有控制目标。
     *
     * @param context 排程上下文
     * @param sku 待核对SKU，可能为同物料状态的其他运行态副本
     * @return 当前收尾组的合法目标；其他场景沿用原清尾口径
     */
    private int resolveZeroPlanControlTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, sku)) {
            return context.getSharedEmbryoStockEndingInitialQuotaMap().get(
                    MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus()));
        }
        SkuScheduleDTO endingSku = this.resolveRemainderFinishSourceSku(context, sku);
        if (Objects.nonNull(endingSku)) {
            return Math.max(0, Math.min(endingSku.getSurplusQty(), endingSku.resolveTargetScheduleQty()));
        }
        return this.resolveZeroPlanControlTargetQty(sku);
    }

    /**
     * 按物料和产品状态关联本批已冻结的余量收尾组，避免多个SKU副本使用不同目标。
     * @param context 排程上下文
     * @param sku 待核对SKU
     * @return 本批余量收尾的来源SKU；不属于该场景时返回null
     */
    private SkuScheduleDTO resolveRemainderFinishSourceSku(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return null;
        }
        return context.getContinuationRemainderFinishGroups().stream()
                .map(ContinuationRemainderFinishGroup::getSourceSku)
                .filter(source -> StringUtils.equals(source.getMaterialCode(), sku.getMaterialCode())
                        && StringUtils.equals(this.normalizeProductStatus(source.getProductStatus()),
                        this.normalizeProductStatus(sku.getProductStatus())))
                .findFirst().orElse(null);
    }

    /**
     * 解析续作零结果未排的清尾控制量。
     *
     * @param sku SKU
     * @return 清尾控制量
     */
    private int resolveZeroPlanControlTargetQty(SkuScheduleDTO sku) {
        if (sku == null) {
            return 0;
        }
        int targetScheduleQty = Math.max(0, sku.resolveTargetScheduleQty());
        int materialAvailableTargetQty = Math.max(Math.max(0, sku.getSurplusQty()), Math.max(0, sku.getEmbryoStock()));
        if (shouldUseTargetQtyForContinuationReduction(sku)
                && materialAvailableTargetQty > 0
                && targetScheduleQty > materialAvailableTargetQty) {
            // 零结果未排只反映清尾未完成量，不能把窗口日计划目标量当成硫化余量之外的未排缺口。
            return materialAvailableTargetQty;
        }
        return Math.max(targetScheduleQty, materialAvailableTargetQty);
    }

    /**
     * 共用胎胚余量为0导致收尾目标量为0时，写入未排记录。
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     */
    private void appendSharedEmbryoZeroSurplusUnscheduledIfNecessary(LhScheduleContext context,
                                                                     SkuScheduleDTO sourceSku) {
        if (sourceSku == null || StringUtils.isEmpty(sourceSku.getMaterialCode())) {
            return;
        }
        if (sourceSku.getSurplusQty() > 0 || sourceSku.getEmbryoStock() <= 0) {
            return;
        }
        Boolean sharedEmbryo = context.getMaterialSharedEmbryoMap() != null
                ? context.getMaterialSharedEmbryoMap().get(sourceSku.getMaterialCode()) : null;
        if (!Boolean.TRUE.equals(sharedEmbryo)) {
            return;
        }
        if (Objects.nonNull(unscheduledResultCollector.find(context, sourceSku))) {
            return;
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMaterialCode(sourceSku.getMaterialCode());
        unscheduled.setProductStatus(sourceSku.getProductStatus());
        unscheduled.setMaterialDesc(sourceSku.getMaterialDesc());
        unscheduled.setStructureName(sourceSku.getStructureName());
        unscheduled.setMainMaterialDesc(sourceSku.getMainMaterialDesc());
        unscheduled.setSpecCode(sourceSku.getSpecCode());
        unscheduled.setEmbryoCode(sourceSku.getEmbryoCode());
        unscheduled.setMouldQty(sourceSku.getMouldQty());
        unscheduled.setUnscheduledQty(0);
        unscheduled.setUnscheduledReason(SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sourceSku, unscheduled);
        getTargetScheduleQtyResolver().removeActiveEmbryoSku(
                context, sourceSku, SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON);
        log.info("共用胎胚余量为0写入未排记录, materialCode: {}, embryoCode: {}, surplusQty: {}, embryoStock: {}",
                sourceSku.getMaterialCode(), sourceSku.getEmbryoCode(),
                sourceSku.getSurplusQty(), sourceSku.getEmbryoStock());
    }

    /**
     * 按物料编码与产品状态归并未排结果，不同状态必须保留独立记录。
     *
     * @param context 排程上下文
     */
    private void normalizeUnscheduledResultsBySku(LhScheduleContext context) {
        // 续作多机台副本按原始需求收口，独立产品状态和独立需求保持分账。
        unscheduledResultCollector.finalizeResults(context);
    }

    /**
     * 从机台已分配结果中移除零计划续作结果，避免占用后续选机上下文。
     *
     * @param context 排程上下文
     * @param resultsToRemove 待移除结果列表
     */
    private void removeResultsFromMachineAssignments(LhScheduleContext context, List<LhScheduleResult> resultsToRemove) {
        if (context == null
                || CollectionUtils.isEmpty(resultsToRemove)
                || CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            return;
        }
        Iterator<Map.Entry<String, List<LhScheduleResult>>> iterator =
                context.getMachineAssignmentMap().entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, List<LhScheduleResult>> entry = iterator.next();
            List<LhScheduleResult> assignedResults = entry.getValue();
            if (CollectionUtils.isEmpty(assignedResults)) {
                iterator.remove();
                continue;
            }
            assignedResults.removeAll(resultsToRemove);
            if (assignedResults.isEmpty()) {
                iterator.remove();
            }
        }
    }

    /**
     * 对续作阶段命中“仅喷砂清洗”的机台执行主动下机。
     * <p>本方法位于续作所有数量修改器之后、最终账本扣减之前：旧SKU最多保留到喷砂实际开始时刻，
     * 机台从该时刻释放；模具清洗完成后才能重新参与资源匹配。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void applyOnlySandBlastContinuationRelease(
            LhScheduleContext context,
            List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getContinuousSkuList())
                || CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return;
        }
        Set<String> processedMachineCodeSet = new LinkedHashSet<String>(8);
        boolean resultChanged = false;
        for (SkuScheduleDTO sourceSku : context.getContinuousSkuList()) {
            if (Objects.isNull(sourceSku) || StringUtils.isEmpty(sourceSku.getContinuousMachineCode())
                    || !processedMachineCodeSet.add(sourceSku.getContinuousMachineCode())) {
                continue;
            }
            String machineCode = sourceSku.getContinuousMachineCode();
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
            if (Objects.isNull(machine)) {
                continue;
            }
            MachineCleaningWindowDTO releaseWindow = context.getContinuationSandBlastWindowMap().get(machineCode);
            if (Objects.nonNull(releaseWindow) && StringUtils.isNotEmpty(releaseWindow.getReplacementMouldCode())) {
                // 同 SKU 模具置换保持续作，不能进入下机、收尾和补偿入池链。
                continue;
            }
            if (Objects.isNull(releaseWindow)) {
                continue;
            }
            Date offlineTime = releaseWindow.getCleanStartTime();
            List<LhScheduleResult> sourceResultList = this.resolveContinuousMachineResults(
                    context, sourceSku).stream()
                    .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode()))
                    .collect(Collectors.toList());
            int removedTotalQty = 0;
            for (LhScheduleResult result : sourceResultList) {
                int removedQty = this.truncateContinuousResultAtTime(
                        context, machine, sourceSku, result, shifts, offlineTime, null);
                removedTotalQty += removedQty;
                resultChanged = resultChanged || removedQty > 0;
                this.completeOnlySandBlastResultRelease(context, result, offlineTime);
            }
            context.getOnlySandBlastContinuationReleaseWindowMap().put(machineCode, releaseWindow);
            // 原模具离机后清洗，机台立即释放；模具到清洗完成才重新可用。
            releaseWindow.setContinuationMaterialCode(sourceSku.getMaterialCode());
            releaseWindow.setContinuationProductStatus(sourceSku.getProductStatus());
            releaseWindow.setContinuationMaterialDesc(sourceSku.getMaterialDesc());
            releaseWindow.setMouldCode(LhMouldCodeUtil.joinMouldCode(
                    LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machineCode)));
            cleaningScheduleService.detach(context, machine, releaseWindow, releaseWindow);
            context.getContinuationSandBlastWindowMap().put(machineCode, releaseWindow);
            this.registerReleasedContinuousMachine(
                    context, machineCode, sourceSku.getMaterialCode(), "续作机台仅命中喷砂清洗");
            context.markContinuousStopHoldMachineReleased(machineCode);
            log.info("续作仅喷砂主动下机已登记, machineCode: {}, materialCode: {}, sandBlastStartTime: {}, "
                            + "onlySandblast: true, hasOverlappingStop: false, offlineTime: {}, "
                            + "machineReadyTime: {}, removedQty: {}",
                    machineCode, sourceSku.getMaterialCode(),
                    LhScheduleTimeUtil.formatDateTime(offlineTime),
                    LhScheduleTimeUtil.formatDateTime(offlineTime),
                    LhScheduleTimeUtil.formatDateTime(
                            releaseWindow.getCleanStartTime()),
                    removedTotalQty);
        }
        if (resultChanged) {
            // 后置截断可能清除已经登记的换胶囊班次，统一按最终结果重建运行态，禁止残留虚假占用。
            capsuleReplacementRuleService.rebuildRuntimeState(context, null);
        }
    }

    /**
     * 对达到连续两班禁产阈值的续作临时故障执行下机和资源释放。
     *
     * <p>本方法位于续作全部数量修改器之后、统一扣账之前。故障前已完成产量保留，故障开始后的
     * 原机产量清零；旧机台、原模具和剩余需求分别交给停机时间轴、模具资源和后续候选链处理。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     */
    private void applyTemporaryFaultContinuationRelease(
            LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getContinuationTemporaryFaultTransferEventMap())) {
            return;
        }
        boolean resultChanged = false;
        for (Map.Entry<String, ContinuationTemporaryFaultTransferEvent> entry
                : context.getContinuationTemporaryFaultTransferEventMap().entrySet()) {
            String machineCode = entry.getKey();
            ContinuationTemporaryFaultTransferEvent event = entry.getValue();
            SkuScheduleDTO sourceSku = this.resolveContinuationMachineSku(context, machineCode);
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
            if (Objects.isNull(event) || Objects.isNull(sourceSku) || Objects.isNull(machine)
                    || Objects.isNull(event.getFaultStartTime())) {
                continue;
            }
            int removedTotalQty = 0;
            List<LhScheduleResult> sourceResultList = this.resolveContinuousMachineResults(
                    context, sourceSku).stream()
                    .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode()))
                    .collect(Collectors.toList());
            for (LhScheduleResult result : sourceResultList) {
                int removedQty = this.truncateContinuousResultAtTime(
                        context, machine, sourceSku, result, shifts,
                        event.getFaultStartTime(), null);
                removedTotalQty += removedQty;
                resultChanged = resultChanged || removedQty > 0;
                this.completeTemporaryFaultResultRelease(
                        context, result, event.getFaultStartTime());
            }
            this.registerTemporaryFaultMouldRelease(
                    context, machineCode, event.getFaultStartTime());
            this.registerReleasedContinuousMachine(
                    context, machineCode, sourceSku.getMaterialCode(),
                    "续作机台临时故障连续两班无法生产");
            context.markContinuousStopHoldMachineReleased(machineCode);
            log.info("续作临时故障下机已登记, machineCode: {}, materialCode: {}, faultStartTime: {}, "
                            + "faultEndTime: {}, affectedShifts: {}, originalMould: {}, removedQty: {}",
                    machineCode, sourceSku.getMaterialCode(),
                    LhScheduleTimeUtil.formatDateTime(event.getFaultStartTime()),
                    LhScheduleTimeUtil.formatDateTime(event.getFaultEndTime()),
                    event.getAffectedShiftIndexList(), event.getOriginalMouldCode(), removedTotalQty);
        }
        if (resultChanged) {
            capsuleReplacementRuleService.rebuildRuntimeState(context, null);
        }
    }

    /**
     * 收口故障截断后的续作结果元数据。
     *
     * @param context 排程上下文
     * @param result 被截断的续作结果
     * @param offlineTime 故障开始暨旧SKU下机时间
     */
    private void completeTemporaryFaultResultRelease(
            LhScheduleContext context, LhScheduleResult result, Date offlineTime) {
        if (Objects.isNull(result) || Objects.isNull(offlineTime)) {
            return;
        }
        ShiftFieldUtil.syncDailyPlanQty(result);
        ShiftFieldUtil.clearUnplannedShiftCureFormulaFields(result);
        ShiftFieldUtil.applyLastPlannedShiftEndMark(result, false);
        result.setSpecEndTime(offlineTime);
        result.setTdaySpecEndTime(offlineTime);
        result.setIsEnd("0");
        context.getEndingFillAllowedOverQtyMap().remove(result);
        context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().remove(result);
    }

    /**
     * 登记故障下机释放的实际在机模具。
     *
     * @param context 排程上下文
     * @param machineCode 原续作机台
     * @param releaseTime 故障开始暨模具下机时间
     */
    private void registerTemporaryFaultMouldRelease(
            LhScheduleContext context, String machineCode, Date releaseTime) {
        for (String mouldCode : LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, machineCode)) {
            context.getPreScheduledMouldReleaseTimeMap().put(mouldCode, releaseTime);
        }
        if (Objects.nonNull(context.getMouldResourceContext())) {
            context.getMouldResourceContext().refreshAvailability(context);
        }
    }

    /**
     * 收口仅喷砂截断后的续作结果元数据。
     *
     * @param context 排程上下文
     * @param result 被截断的续作结果
     * @param offlineTime 喷砂实际开始暨旧SKU下机时间
     */
    private void completeOnlySandBlastResultRelease(
            LhScheduleContext context,
            LhScheduleResult result,
            Date offlineTime) {
        if (Objects.isNull(result) || Objects.isNull(offlineTime)) {
            return;
        }
        ShiftFieldUtil.syncDailyPlanQty(result);
        ShiftFieldUtil.clearUnplannedShiftCureFormulaFields(result);
        ShiftFieldUtil.applyLastPlannedShiftEndMark(result, false);
        // SPEC_END_TIME表达旧SKU实际下机边界；班次结束时间仍保留真实生产完成时刻。
        result.setSpecEndTime(offlineTime);
        result.setTdaySpecEndTime(offlineTime);
        result.setIsEnd("0");
        context.getEndingFillAllowedOverQtyMap().remove(result);
        context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().remove(result);
    }

    /**
     * 在最终账本扣减和结果汇总后恢复仅喷砂旧SKU的真实下机边界。
     *
     * @param context 排程上下文
     */
    private void restoreOnlySandBlastResultReleaseBoundary(LhScheduleContext context) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getOnlySandBlastContinuationReleaseWindowMap())
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result)
                    || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            MachineCleaningWindowDTO releaseWindow = context
                    .getOnlySandBlastContinuationReleaseWindowMap()
                    .get(result.getLhMachineCode());
            if (Objects.isNull(releaseWindow) || Objects.isNull(releaseWindow.getCleanStartTime())) {
                continue;
            }
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            result.setSpecEndTime(releaseWindow.getCleanStartTime());
            result.setTdaySpecEndTime(releaseWindow.getCleanStartTime());
            if (Objects.nonNull(sourceSku) && getTargetScheduleQtyResolver()
                    .resolveProductionRemainingQty(context, sourceSku) > 0) {
                // 仅喷砂下机后仍有真实余量时，禁止被分组最终收尾标识覆盖。
                result.setIsEnd("0");
            }
        }
    }

    /**
     * 在最终账本汇总后恢复临时故障旧SKU的真实下机边界。
     *
     * @param context 排程上下文
     */
    private void restoreTemporaryFaultResultReleaseBoundary(LhScheduleContext context) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getContinuationTemporaryFaultTransferEventMap())
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!this.isPureContinuousResult(result)
                    || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            ContinuationTemporaryFaultTransferEvent event = context
                    .getContinuationTemporaryFaultTransferEventMap()
                    .get(result.getLhMachineCode());
            if (Objects.isNull(event) || Objects.isNull(event.getFaultStartTime())) {
                continue;
            }
            result.setSpecEndTime(event.getFaultStartTime());
            result.setTdaySpecEndTime(event.getFaultStartTime());
            SkuScheduleDTO sourceSku = this.resolveResultSourceSku(context, result);
            if (Objects.nonNull(sourceSku) && getTargetScheduleQtyResolver()
                    .resolveProductionRemainingQty(context, sourceSku) > 0) {
                result.setIsEnd("0");
            }
        }
    }

    /**
     * 对3天内精度计划执行真实强制下机。
     *
     * <p>按判定返回的维护开始截断待提交续作结果，跨班使用完整班产基准与实际可生产时长。
     * 本方法不恢复生产余量或dayN：提交前尚未消费，提交后须先撤销原消费再重算。</p>
     *
     * @param context 排程上下文
     * @param machine 当前机台
     * @param sku 当前续作SKU
     * @param result 待截断结果
     * @param shifts 排程窗口班次
     * @return 被截断总量
     */
    private int applyPrecisionForceDownIfNecessary(LhScheduleContext context,
                                                   MachineScheduleDTO machine,
                                                   SkuScheduleDTO sku,
                                                   LhScheduleResult result,
                                                   List<LhShiftConfigVO> shifts) {
        Date cutoffTime = getMaintenanceScheduleService().resolveForceDownCutoffTime(machine);
        if (Objects.isNull(cutoffTime) || Objects.isNull(result)) {
            return 0;
        }
        if (context.getContinuousProductionConsumptionMap().containsKey(result)) {
            throw new IllegalStateException("精度截量前必须先撤销本条续作原消费记录");
        }
        int firstShiftBefore = ShiftFieldUtil.resolveFirstPlannedShiftIndex(result);
        int lastShiftBefore = ShiftFieldUtil.resolveLastPlannedShiftIndex(result);
        int removedTotalQty = this.truncateContinuousResultAtTime(
                context, machine, sku, result, shifts, cutoffTime, null, true);
        if (removedTotalQty <= 0) {
            return 0;
        }
        ShiftFieldUtil.syncDailyPlanQty(result);
        ShiftFieldUtil.clearUnplannedShiftCureFormulaFields(result);
        int lastShiftIndex = ShiftFieldUtil.applyLastPlannedShiftEndMark(result, false);
        Date lastEndTime = lastShiftIndex > 0
                ? ShiftFieldUtil.getShiftEndTime(result, lastShiftIndex) : null;
        result.setSpecEndTime(lastEndTime);
        result.setTdaySpecEndTime(lastEndTime);
        result.setIsEnd("0");
        // MOULD_SURPLUS_QTY是来源硫化余量快照，不能在未消费阶段把移除量再加一次。
        // 本入口只处理未消费结果。已扣账结果必须先由reconcileEquipmentPlanConstraints撤销原消费。
        int removedEndingOver = Math.min(removedTotalQty, context.getEndingFillAllowedOverQtyMap().getOrDefault(result, 0));
        context.getEndingFillAllowedOverQtyMap().computeIfPresent(result,
                (key, quantity) -> Math.max(0, quantity - removedEndingOver));
        context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().computeIfPresent(result,
                (key, quantity) -> Math.max(0, quantity - (removedTotalQty - removedEndingOver)));
        addPrecisionForceDownUnscheduledResult(
                context, sku, machine.getMachineCode(), removedTotalQty);
        machine.setEnding(true);
        machine.setEstimatedEndTime(cutoffTime);
        this.completeContinuousMachineOfflineDecision(context, sku, result, firstShiftBefore, lastShiftBefore,
                LhMaintenanceScheduleService.TRIGGER_REASON_FORCE_DOWN);
        log.warn("精度计划到期触发强制下机, 机台: {}, SKU: {}, 截止时间: {}, 截断量: {}, "
                        + "保留量: {}, 未排原因: {}",
                machine.getMachineCode(), sku.getMaterialCode(),
                LhScheduleTimeUtil.formatDateTime(cutoffTime), removedTotalQty,
                Objects.isNull(result.getDailyPlanQty()) ? 0 : result.getDailyPlanQty(),
                LhMaintenanceScheduleService.TRIGGER_REASON_FORCE_DOWN);
        return removedTotalQty;
    }

    /**
     * 按指定时刻截断续作结果班次，并释放被移除计划量占用的机台产能。
     * <p>精度强制下机与仅喷砂下机共用同一班次截断口径；本方法只修改班次量和容量，
     * 生产账本、日计划账本、收尾状态及未排结果由各业务入口按自身执行阶段继续处理。</p>
     *
     * @param context 排程上下文
     * @param machine 当前续作机台
     * @param sku 当前续作SKU
     * @param result 待截断结果
     * @param shifts 排程窗口班次
     * @param cutoffTime 下机截止时间
     * @param removedQtyByDate 各业务日被移除数量
     * @return 被截断的总计划量
     */
    private int truncateContinuousResultAtTime(LhScheduleContext context,
                                               MachineScheduleDTO machine,
                                               SkuScheduleDTO sku,
                                               LhScheduleResult result,
                                               List<LhShiftConfigVO> shifts,
                                               Date cutoffTime,
                                               Map<LocalDate, Integer> removedQtyByDate) {
        return this.truncateContinuousResultAtTime(context, machine, sku, result, shifts,
                cutoffTime, removedQtyByDate, false);
    }

    /**
     * 精度截量沿用实际容量窗口并保留整班分母，其他既有截量入口保持原口径。
     * @param context 上下文
     * @param machine 机台
     * @param sku 来源SKU
     * @param result 待截量结果
     * @param shifts 完整班次
     * @param cutoffTime 截止边界
     * @param removedQtyByDate 分日移除量
     * @param precisionConstraint 是否使用新精度完整班产及维护容量口径
     * @return 移除数量
     */
    private int truncateContinuousResultAtTime(LhScheduleContext context,
            MachineScheduleDTO machine, SkuScheduleDTO sku, LhScheduleResult result,
            List<LhShiftConfigVO> shifts, Date cutoffTime, Map<LocalDate, Integer> removedQtyByDate,
            boolean precisionConstraint) {
        if (Objects.isNull(context) || Objects.isNull(machine) || Objects.isNull(sku)
                || Objects.isNull(result) || Objects.isNull(cutoffTime)) {
            return 0;
        }
        int removedTotalQty = 0;
        List<MachineMaintenanceWindowDTO> machineWindows = this.resolveMachineMaintenanceWindowList(
                context, machine.getMachineCode());
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            Integer originalQtyValue = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            int originalQty = Objects.isNull(originalQtyValue) ? 0 : Math.max(0, originalQtyValue);
            if (originalQty <= 0) {
                continue;
            }
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.isNull(shiftStartTime) || Objects.isNull(shiftEndTime)
                    || !shiftEndTime.after(cutoffTime)) {
                continue;
            }
            LhShiftConfigVO shift = LhScheduleTimeUtil.getShiftByIndex(context, context.getScheduleDate(), shiftIndex);
            MachineMaintenanceWindowDTO repair = ShiftCapacityResolverUtil.findContinuationRecoveryWindow(
                    machineWindows, resolveEffectiveCleaningWindowList(context, result, shiftStartTime),
                    machine.getMachineCode(), shift, result.getScheduleType());
            int retainedQty;
            Date retainedEndTime;
            if (repair != null) {
                ShiftCapacityResolverUtil.RepairShiftProduction retained = ShiftCapacityResolverUtil.resolveRepairProductionForResult(
                        context.getDevicePlanShutList(), resolveEffectiveCleaningWindowList(context, result, shiftStartTime),
                        machineWindows, repair, machine.getMachineCode(), shiftStartTime, cutoffTime, originalQty,
                        context, result, shift);
                retainedQty = retained.getQuantity();
                retainedEndTime = retained.getEnd();
            } else {
                List<MachineMaintenanceWindowDTO> capacityWindows = precisionConstraint ? machineWindows : Collections.emptyList();
                retainedQty = resolveContinuousRetainedQtyBeforeCutoff(context, machine, sku, result, shiftStartTime,
                        shiftEndTime, cutoffTime, originalQty, precisionConstraint ? shift : null, capacityWindows);
                retainedEndTime = retainedQty > 0 && retainedQty < originalQty
                        ? ShiftCapacityResolverUtil.resolveShiftPlanEndTime(context.getDevicePlanShutList(),
                                resolveMachineCleaningWindowList(context, machine.getMachineCode()), capacityWindows,
                                machine.getMachineCode(), shiftStartTime, cutoffTime, retainedQty, originalQty,
                                context, result, shift) : null;
            }
            int removedQty = originalQty - retainedQty;
            if (removedQty <= 0) {
                continue;
            }
            ShiftFieldUtil.setShiftPlanQty(result, shiftIndex, retainedQty,
                    retainedQty > 0 ? shiftStartTime : null, retainedEndTime);
            removedTotalQty += removedQty;
            LocalDate productionDate = this.resolveShiftBusinessDate(shifts, shiftIndex);
            if (Objects.nonNull(productionDate) && Objects.nonNull(removedQtyByDate)) {
                removedQtyByDate.merge(productionDate, removedQty, Integer::sum);
            }
            this.releaseContinuousTruncatedCapacity(context, machine, shiftIndex, removedQty);
        }
        return removedTotalQty;
    }

    /**
     * 计算跨越下机时刻的班次在截止前能够真实保留的计划量。
     *
     * @param context 排程上下文
     * @param machine 当前续作机台
     * @param sku 当前续作SKU
     * @param result 当前续作结果
     * @param shiftStartTime 班次实际开始时间
     * @param shiftEndTime 班次原实际结束时间
     * @param cutoffTime 下机截止时间
     * @param originalQty 班次原计划量
     * @return 截止前可保留计划量
     */
    private int resolveContinuousRetainedQtyBeforeCutoff(
            LhScheduleContext context,
            MachineScheduleDTO machine,
            SkuScheduleDTO sku,
            LhScheduleResult result,
            Date shiftStartTime,
            Date shiftEndTime,
            Date cutoffTime,
            int originalQty,
            LhShiftConfigVO capacityBasisShift,
            List<MachineMaintenanceWindowDTO> capacityWindows) {
        if (!shiftStartTime.before(cutoffTime)) {
            return 0;
        }
        long shiftDurationSeconds = Objects.nonNull(capacityBasisShift)
                ? ShiftCapacityResolverUtil.resolveShiftDurationSeconds(capacityBasisShift)
                : Math.max(1L, (shiftEndTime.getTime() - shiftStartTime.getTime()) / 1000L);
        int fullShiftCapacity = Objects.nonNull(capacityBasisShift)
                ? ShiftCapacityResolverUtil.resolveRuntimeShiftCapacity(context, machine, sku.getShiftCapacity())
                : sku.getShiftCapacity();
        int retainedQty = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(
                context.getDevicePlanShutList(), this.resolveMachineCleaningWindowList(context, machine.getMachineCode()),
                capacityWindows,
                machine.getMachineCode(), shiftStartTime, cutoffTime,
                Math.max(originalQty, fullShiftCapacity), sku.getLhTimeSeconds(),
                ShiftCapacityResolverUtil.resolveMachineMouldQty(result.getMouldQty()),
                shiftDurationSeconds, 0, 0, 0);
        return Math.min(originalQty, Math.max(0, retainedQty));
    }

    /**
     * 解析班次所属业务日期。
     *
     * @param shifts 排程班次
     * @param shiftIndex 班次索引
     * @return 业务日期
     */
    private LocalDate resolveShiftBusinessDate(List<LhShiftConfigVO> shifts, int shiftIndex) {
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.nonNull(shift) && Objects.nonNull(shift.getShiftIndex())
                    && shift.getShiftIndex() == shiftIndex && Objects.nonNull(shift.getWorkDate())) {
                return shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            }
        }
        return null;
    }

    /**
     * 释放强制下机截断后的机台班次产能。
     */
    private void releaseContinuousTruncatedCapacity(LhScheduleContext context,
                                                    MachineScheduleDTO machine,
                                                    int shiftIndex,
                                                    int removedQty) {
        int[] machineCapacity = machine.getShiftRemainingCapacity();
        int[] contextCapacity = context.getMachineShiftCapacityMap().get(machine.getMachineCode());
        if (Objects.nonNull(machineCapacity) && shiftIndex < machineCapacity.length) {
            machineCapacity[shiftIndex] += removedQty;
        }
        if (Objects.nonNull(contextCapacity) && contextCapacity != machineCapacity
                && shiftIndex < contextCapacity.length) {
            contextCapacity[shiftIndex] += removedQty;
        }
    }

    /**
     * 写入或合并精度计划强制下机未排记录。
     */
    private void addPrecisionForceDownUnscheduledResult(LhScheduleContext context,
                                                        SkuScheduleDTO sku,
                                                        String machineCode,
                                                        int removedQty) {
        String reason = LhMaintenanceScheduleService.TRIGGER_REASON_FORCE_DOWN
                + "，机台 " + machineCode;
        for (LhUnscheduledResult existing : context.getUnscheduledResultList()) {
            if (StringUtils.equals(sku.getMaterialCode(), existing.getMaterialCode())
                    && StringUtils.equals(sku.getProductStatus(), existing.getProductStatus())
                    && StringUtils.equals(reason, existing.getUnscheduledReason())) {
                existing.setUnscheduledQty((Objects.isNull(existing.getUnscheduledQty())
                        ? 0 : existing.getUnscheduledQty()) + removedQty);
                return;
            }
        }
        LhUnscheduledResult unscheduled = new LhUnscheduledResult();
        unscheduled.setFactoryCode(context.getFactoryCode());
        unscheduled.setBatchNo(context.getBatchNo());
        unscheduled.setScheduleDate(context.getScheduleTargetDate());
        unscheduled.setMonthPlanVersion(sku.getMonthPlanVersion());
        unscheduled.setProductionVersion(sku.getProductionVersion());
        unscheduled.setMaterialCode(sku.getMaterialCode());
        unscheduled.setProductStatus(sku.getProductStatus());
        unscheduled.setMaterialDesc(sku.getMaterialDesc());
        unscheduled.setStructureName(sku.getStructureName());
        unscheduled.setMainMaterialDesc(sku.getMainMaterialDesc());
        unscheduled.setSpecCode(sku.getSpecCode());
        unscheduled.setSpecDesc(sku.getSpecDesc());
        unscheduled.setEmbryoCode(sku.getEmbryoCode());
        unscheduled.setMouldQty(sku.getMouldQty());
        unscheduled.setUnscheduledQty(removedQty);
        unscheduled.setUnscheduledReason(reason);
        unscheduled.setDataSource(AUTO_DATA_SOURCE);
        unscheduled.setIsDelete(0);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 按原续作约定解析当前资源与结果状态。
     *
     * @param context 排程上下文及已有资源状态
     * @param result 当前排程结果
     * @return 按当前物料及资源口径解析的结果
     */
    private Date resolveActualCompletionTime(LhScheduleContext context, LhScheduleResult result) {
        return resultSupport.resolveActualCompletionTime(context, result);
    }

    /**
     * 获取首个有排产量的班次索引。
     *
     * @param result 排程结果
     * @return 班次索引；未找到返回 -1
     */
    private int resolveFirstPlannedShiftIndex(LhScheduleResult result) {
        return capacitySupport.resolveFirstPlannedShiftIndex(result);
    }

    /**
     * 统一完成续作机台的正常释放状态登记。
     *
     * <p>原“续作排产完成后进行结构收尾停产保机”规则已整体废弃。本方法只维护续作原有
     * 降模释放边界和独立续作停产保机解除状态，不再判断结构最低机台、不再写结构保机标识，
     * 也不产生结构占机衍生状态；S4.5结构收尾对齐由新增选机链独立实时判断。</p>
     *
     * <p>若机台已经登记的释放边界不晚于本次最新边界，说明前序下机状态已经生效，不再重复判断；
     * 若旧边界晚于本次最新边界，则必须重新判断并向前刷新边界。该处理用于逐日降模连续收口，
     * 防止后续机台继续读取尚未刷新的旧边界，导致同结构在机数重复使用同一快照。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 续作来源SKU
     * @param result 准备下机的现有结果行
     * @param firstPositiveShiftBeforeOffline 清零前首个有量或占用班次
     * @param lastPositiveShiftBeforeOffline 清零前最后有量或占用班次
     * @param offlineReason 下机原因
     */
    private void completeContinuousMachineOfflineDecision(
            LhScheduleContext context,
            SkuScheduleDTO sourceSku,
            LhScheduleResult result,
            int firstPositiveShiftBeforeOffline,
            int lastPositiveShiftBeforeOffline,
            String offlineReason) {
        if (Objects.isNull(context) || Objects.isNull(result)
                || firstPositiveShiftBeforeOffline < 1 || lastPositiveShiftBeforeOffline < 1) {
            return;
        }
        int currentLastPositiveShiftIndex = resolveLastPlannedShiftIndex(result);
        Integer registeredReleaseBoundary = context.getContinuousReducedMachineReleaseBoundaryShiftIndex(
                result.getLhMachineCode());
        if (Objects.nonNull(registeredReleaseBoundary)
                && registeredReleaseBoundary <= currentLastPositiveShiftIndex) {
            // 已登记边界与最新排程状态一致或更早，说明机台已经完成真实释放，避免最终收口重复判断。
            return;
        }
        if (currentLastPositiveShiftIndex >= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
            // 当前机台仍生产到窗口末班，本窗口内没有实际下机动作，不得提前登记释放状态。
            return;
        }

        // 正常放行后立即登记最后允许生产班次；全窗为零时登记0，明确本批首班前已释放。
        int releaseBoundaryShiftIndex = Math.max(0, currentLastPositiveShiftIndex);
        context.registerContinuousReducedMachineReleaseBoundary(
                result.getLhMachineCode(), releaseBoundaryShiftIndex);
        // 每日独立判断可能使前一日停产保机机台在本日真正下机，此处同步解除后续资源硬占用。
        context.markContinuousStopHoldMachineReleased(result.getLhMachineCode());
        log.info("续作机台正常释放状态登记, scheduleDate: {}, materialCode: {}, productStatus: {}, "
                        + "offlineMachine: {}, offlineReason: {}, previousReleaseBoundaryShift: {}, "
                        + "releaseBoundaryShift: {}",
                context.getScheduleDate(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                result.getLhMachineCode(), StringUtils.defaultString(offlineReason),
                registeredReleaseBoundary, releaseBoundaryShiftIndex);
    }

    /**
     * 解析结果中首个仍保留班次字段的占用班次，供全零结果下机判断恢复裁剪前边界。
     *
     * @param result 排程结果
     * @return 首个计划量字段非空班次；不存在返回-1
     */
    private int resolveFirstOccupiedShiftIndex(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return -1;
        }
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            if (Objects.nonNull(ShiftFieldUtil.getShiftPlanQty(result, shiftIndex))) {
                return shiftIndex;
            }
        }
        return -1;
    }

    /**
     * 解析结果中最后一个仍保留班次字段的占用班次，供全零结果下机判断恢复裁剪前边界。
     *
     * @param result 排程结果
     * @return 最后一个计划量字段非空班次；不存在返回-1
     */
    private int resolveLastOccupiedShiftIndex(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return -1;
        }
        for (int shiftIndex = LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex >= 1; shiftIndex--) {
            if (Objects.nonNull(ShiftFieldUtil.getShiftPlanQty(result, shiftIndex))) {
                return shiftIndex;
            }
        }
        return -1;
    }

    /**
     * 获取首个有排产量班次的开始时间。
     *
     * @param result 排程结果
     * @return 班次开始时间
     */
    private Date resolveFirstPlannedShiftStartTime(LhScheduleResult result) {
        return capacitySupport.resolveFirstPlannedShiftStartTime(result);
    }

    /**
     * 约束班次真实完工时刻不晚于该班次结束时刻，避免跨班时刻反向污染收尾判断。
     *
     * @param completionTime 计算出的完工时刻
     * @param shiftEndTime 班次结束时刻
     * @return 约束后的完工时刻
     */
    private Date constrainCompletionWithinShift(Date completionTime, Date shiftEndTime) {
        if (completionTime == null) {
            return shiftEndTime;
        }
        if (shiftEndTime == null) {
            return completionTime;
        }
        return completionTime.after(shiftEndTime) ? shiftEndTime : completionTime;
    }

    /**
     * 解析尚须执行的机台清洗窗口，共用收尾和已提交正规换模取消结论。
     *
     * @param context 当前批次上下文
     * @param machineCode 当前运行侧机台
     * @return 仍参与产能和摘要计算的清洗窗口
     */
    private List<MachineCleaningWindowDTO> resolveMachineCleaningWindowList(LhScheduleContext context, String machineCode) {
        return capacitySupport.resolveMachineCleaningWindowList(context, machineCode);
    }

    /**
     * 按原续作约定解析机台有效维修窗口。
     *
     * @param context 排程上下文及已有资源状态
     * @param machineCode 运行机台编码
     * @return 按当前物料及资源口径解析的结果
     */
    private List<MachineMaintenanceWindowDTO> resolveMachineMaintenanceWindowList(LhScheduleContext context, String machineCode) {
        return capacitySupport.resolveMachineMaintenanceWindowList(context, machineCode);
    }

    /**
     * 获取机台真实精度保养窗口，仅供停机摘要使用。
     *
     * @param context 排程上下文
     * @param machineCode 机台编号
     * @return 真实精度保养窗口，不包含容量计算专用的计划性维修窗口
     */
    private List<MachineMaintenanceWindowDTO> resolveActualMachineMaintenanceWindowList(
            LhScheduleContext context, String machineCode) {
        return resultSupport.resolveActualMachineMaintenanceWindowList(context, machineCode);
    }

    /**
     * 按原续作约定解析当前资源与结果状态。
     *
     * @param context 排程上下文及已有资源状态
     * @param machineCode 运行机台编码
     * @return 按当前物料及资源口径解析的结果
     */
    private List<MdmDevicePlanShut> resolveMachineShutdownWindowList(LhScheduleContext context, String machineCode) {
        return resultSupport.resolveMachineShutdownWindowList(context, machineCode);
    }

    /**
     * 按原续作约定解析当前资源与结果状态。
     *
     * @param context 排程上下文及已有资源状态
     * @param result 当前排程结果
     */
    private void syncResultDowntimeSummary(LhScheduleContext context, LhScheduleResult result) {
        resultSupport.syncResultDowntimeSummary(context, result);
    }

    /**
     * 解析续作/换活字块结果在排产阶段需要生效的清洗窗口。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param firstProductionStartTime 首个有排产量班次开始时间
     * @return 有效清洗窗口列表
     */
    private List<MachineCleaningWindowDTO> resolveEffectiveCleaningWindowList(LhScheduleContext context,
                                                                              LhScheduleResult result,
                                                                              Date firstProductionStartTime) {
        return capacitySupport.resolveEffectiveCleaningWindowList(context, result, firstProductionStartTime);
    }

    private String resolveMachineEmbryoCode(LhScheduleContext context, MachineScheduleDTO machine) {
        MdmMaterialInfo materialInfo = resolveMachineMaterialInfo(context, machine);
        if (materialInfo != null && StringUtils.isNotEmpty(materialInfo.getEmbryoCode())) {
            return materialInfo.getEmbryoCode();
        }
        SkuScheduleDTO currentSku = findSkuByMaterialCode(context.getContinuousSkuList(), machine.getCurrentMaterialCode());
        return currentSku != null ? currentSku.getEmbryoCode() : null;
    }

    private String resolveMachineSpecCode(LhScheduleContext context, MachineScheduleDTO machine) {
        if (StringUtils.isNotEmpty(machine.getPreviousSpecCode())) {
            return machine.getPreviousSpecCode();
        }
        MdmMaterialInfo materialInfo = resolveMachineMaterialInfo(context, machine);
        if (materialInfo != null && StringUtils.isNotEmpty(materialInfo.getSpecifications())) {
            return materialInfo.getSpecifications();
        }
        SkuScheduleDTO currentSku = findSkuByMaterialCode(context.getContinuousSkuList(), machine.getCurrentMaterialCode());
        return currentSku != null ? currentSku.getSpecCode() : null;
    }

    private String resolveMachinePatternKey(LhScheduleContext context, MachineScheduleDTO machine) {
        MdmMaterialInfo materialInfo = resolveMachineMaterialInfo(context, machine);
        if (materialInfo != null) {
            return resolvePatternKey(materialInfo.getMainPattern(), materialInfo.getPattern());
        }
        SkuScheduleDTO currentSku = findSkuByMaterialCode(context.getContinuousSkuList(), machine.getCurrentMaterialCode());
        if (currentSku == null) {
            return null;
        }
        return resolvePatternKey(currentSku.getMainPattern(), currentSku.getPattern());
    }

    private MdmMaterialInfo resolveMachineMaterialInfo(LhScheduleContext context, MachineScheduleDTO machine) {
        if (context == null || machine == null || StringUtils.isEmpty(machine.getCurrentMaterialCode())) {
            return null;
        }
        return context.getMaterialInfoMap().get(machine.getCurrentMaterialCode());
    }

    private SkuScheduleDTO findSkuByMaterialCode(List<SkuScheduleDTO> skuList, String materialCode) {
        if (CollectionUtils.isEmpty(skuList) || StringUtils.isEmpty(materialCode)) {
            return null;
        }
        for (SkuScheduleDTO sku : skuList) {
            if (StringUtils.equals(materialCode, sku.getMaterialCode())) {
                return sku;
            }
        }
        return null;
    }

    private String resolvePatternKey(String mainPattern, String pattern) {
        if (StringUtils.isNotEmpty(mainPattern)) {
            return mainPattern;
        }
        return StringUtils.isNotEmpty(pattern) ? pattern : null;
    }

    /**
     * 注册机台排程分配记录
     */
    private void registerMachineAssignment(LhScheduleContext context, String machineCode, LhScheduleResult result) {
        context.getMachineAssignmentMap()
                .computeIfAbsent(machineCode, k -> new ArrayList<>())
                .add(result);
    }

    /**
     * 仅从本次续作生产候选排除尚待历史动作的精确后料，不删除MES来源或改变共享数量账本。
     * 在结果、余量收尾组及时间下机请求形成前识别，避免事后撤销真实收尾或提前截断。
     *
     * @param context 已冻结有效历史动作及物料状态的上下文
     * @return 可直接生成续作生产段的来源列表，原列表及来源对象保持不变
     */
    private List<SkuScheduleDTO> resolveContinuousProductionCandidates(LhScheduleContext context) {
        return context.getContinuousSkuList().stream().filter(sku -> {
            PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                    .get(sku.getContinuousMachineCode());
            boolean preparingAfterMaterial = Objects.nonNull(event)
                    && event.resolveProductionRole()
                    == PreviousAlternatePlanReleaseEvent.ProductionRole.AFTER_MATERIAL_PREPARATION
                    && StringUtils.equals(event.getMachineCode(), sku.getContinuousMachineCode())
                    && StringUtils.equals(event.getPlan().getLhMachineCode(), sku.getContinuousMachineCode())
                    && context.matchesPreviousAlternateAfterMaterial(
                            event.getPlan(), sku.getMaterialCode(), sku.getProductStatus());
            if (preparingAfterMaterial) {
                String detail = String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 历史前料=%s, "
                                + "后料=%s, 状态=%s, 准备起点=%s, 生产段身份=后料待准备, 处理=保留来源及账本，动作和首检前不生成续作",
                        context.getFactoryCode(), context.getBatchNo(), event.getPlan().getId(),
                        sku.getContinuousMachineCode(), event.getPlan().getBeforeMaterialCode(),
                        sku.getMaterialCode(), sku.getProductStatus(),
                        LhScheduleTimeUtil.formatDateTime(event.getOfflineTime()));
                PriorityTraceLogHelper.appendProcessLog(context, "历史后料动作前续作准入", detail);
                log.info("历史后料动作前续作准入, {}", detail);
            }
            return !preparingAfterMaterial;
        }).collect(Collectors.toList());
    }

    /**
     * 预登记续作释放机台。
     * <p>S4.4 续作主循环中可能先为其他 SKU 做新增换模预判选机，释放机台必须在这些预判前完成降级标记。</p>
     *
     * @param context 排程上下文
     * @param shifts 排程窗口班次
     * @param continuousCandidates 已通过动作前生产段身份判断的续作来源
     */
    private void preRegisterReleasedContinuousMachines(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            List<SkuScheduleDTO> continuousCandidates) {
        if (context == null || CollectionUtils.isEmpty(continuousCandidates)
                || CollectionUtils.isEmpty(shifts)) {
            return;
        }
        for (SkuScheduleDTO sku : continuousCandidates) {
            if (sku == null || StringUtils.isEmpty(sku.getContinuousMachineCode())) {
                continue;
            }
            DailyMachineShortageQuotaPlan shortageQuotaPlan = buildContinuousAdmissionSnapshot(sku);
            if (shouldReleaseContinuousSkuBeforeScheduling(context, sku, shortageQuotaPlan)) {
                UnscheduledReasonEnum releaseReasonCode = resolveContinuousAdmissionUnscheduledReason(
                        context, sku, shortageQuotaPlan);
                String releaseReason = resolveContinuousAdmissionReleaseReason(releaseReasonCode);
                registerReleasedContinuousMachine(context, sku.getContinuousMachineCode(),
                        sku.getMaterialCode(), releaseReason);
                context.removePendingSkuFromStructureMap(sku);
                getTargetScheduleQtyResolver().removeActiveEmbryoSku(context, sku, releaseReason);
                continue;
            }
            if (shouldReleaseFirstDayNoPlanContinuousSku(context, sku, shifts, null)) {
                registerReleasedFirstDayNoPlanContinuousMachine(context,
                        sku.getContinuousMachineCode(), sku.getMaterialCode());
            }
        }
    }

    /**
     * 构建无副作用的续作准入快照，供正式排产前的机台预释放判断使用。
     *
     * @param sku 续作SKU
     * @return 续作准入判断所需的只读快照
     */
    private DailyMachineShortageQuotaPlan buildContinuousAdmissionSnapshot(SkuScheduleDTO sku) {
        DailyMachineShortageQuotaPlan shortageQuotaPlan = new DailyMachineShortageQuotaPlan();
        if (Objects.isNull(sku)) {
            return shortageQuotaPlan;
        }
        shortageQuotaPlan.setNoWindowPlan(isContinuousWindowNoDailyPlan(sku));
        shortageQuotaPlan.setHistoryShortageQty(Math.max(0, sku.getMonthlyHistoryShortageQty()));
        shortageQuotaPlan.setFutureMonthPlanQtyAfterWindow(
                Math.max(0, sku.getFutureMonthPlanQtyAfterWindow()));
        return shortageQuotaPlan;
    }

    /**
     * 登记续作阶段释放的机台，供S4.4换活字块识别和S4.5新增选机降低优先级使用。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param materialCode 续作SKU物料编码
     * @param reason 释放原因
     */
    private void registerReleasedContinuousMachine(LhScheduleContext context, String machineCode,
                                                   String materialCode, String reason) {
        resultSupport.registerReleasedContinuousMachine(context, machineCode, materialCode, reason);
    }

    /**
     * 双模SKU单控整机释放时同步释放配对侧。
     * <p>是否同步只读取冻结模式；单模独立释放，双模确保L/R同进同出。</p>
     *
     * @param context 排程上下文
     * @param machineCode 当前释放机台编码
     * @param materialCode 续作SKU物料编码
     * @param reason 释放原因
     */
    private void registerWholeSingleControlPairReleaseIfNeeded(LhScheduleContext context,
                                                               String machineCode,
                                                               String materialCode,
                                                               String reason) {
        resultSupport.registerWholeSingleControlPairReleaseIfNeeded(context, machineCode, materialCode, reason);
    }

    /**
     * 判断指定物料是否冻结为双模整机粒度。
     * <p>从续作和新增列表查找对应SKU并读取本次排程快照，不再按SKU类型判断。</p>
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @return true-双模整机粒度
     */
    private boolean isMaterialWholeSingleControlSku(LhScheduleContext context, String materialCode) {
        return resultSupport.isMaterialWholeSingleControlSku(context, materialCode);
    }

    /**
     * 登记可优先进入换活字块匹配的续作释放机台。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param materialCode 续作SKU物料编码
     * @param reason 释放原因
     */
    private void registerTypeBlockReleasedContinuousMachine(LhScheduleContext context,
                                                            String machineCode,
                                                            String materialCode,
                                                            String reason) {
        if (context == null || StringUtils.isEmpty(machineCode)) {
            return;
        }
        boolean added = context.getTypeBlockReleasedContinuousMachineCodeSet().add(machineCode);
        if (added) {
            log.info("登记续作释放机台优先进入换活字块, materialCode: {}, machineCode: {}, reason: {}",
                    materialCode, machineCode, reason);
        }
    }

    /**
     * 登记首日无计划但后续仍有计划的续作释放机台。
     * <p>该标记属于初始化阶段业务事实，后续识别占位结果时不能再依赖会被账本扣减改写的 remainingQty。</p>
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param materialCode 续作SKU物料编码
     */
    private void registerReleasedFirstDayNoPlanContinuousMachine(LhScheduleContext context,
                                                                 String machineCode,
                                                                 String materialCode) {
        registerReleasedContinuousMachine(context, machineCode, materialCode, "续作首日无计划");
        if (context == null || StringUtils.isEmpty(machineCode)) {
            return;
        }
        context.getFirstDayNoPlanReleasedContinuousMachineCodeSet().add(machineCode);
    }

    /**
     * 注册结果与来源SKU的运行态映射。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param sku 来源SKU
     */
    private void registerResultSourceSku(LhScheduleContext context, LhScheduleResult result, SkuScheduleDTO sku) {
        if (context == null || result == null || sku == null) {
            return;
        }
        context.getScheduleResultSourceSkuMap().put(result, sku);
    }

    /**
     * 解析排程结果对应的来源SKU。
     * <p>优先命中运行态映射；未注册时回退到物料编码查找，兼容旧测试夹具。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return 来源SKU
     */
    private SkuScheduleDTO resolveResultSourceSku(LhScheduleContext context, LhScheduleResult result) {
        return resultSupport.resolveResultSourceSku(context, result);
    }

    /**
     * 解析续作阶段结果对应的来源SKU映射。
     * <p>共享账本分组链路必须依赖运行态映射，缺失时直接报错，避免静默按物料编码串组。</p>
     *
     * @param context 排程上下文
     * @param result 续作阶段结果
     * @return 来源SKU
     */
    private SkuScheduleDTO requireContinuousPhaseSourceSku(LhScheduleContext context, LhScheduleResult result) {
        if (context == null || result == null) {
            throw new IllegalStateException("续作阶段结果缺少sourceSku映射: context或result为空");
        }
        SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
        if (sourceSku != null) {
            return sourceSku;
        }
        throw new IllegalStateException(String.format(
                "续作阶段结果缺少sourceSku映射: scheduleType=%s, machineCode=%s, materialCode=%s",
                result.getScheduleType(), result.getLhMachineCode(), result.getMaterialCode()));
    }

    /**
     * 在所有SKU列表中查找指定materialCode的SKU
     *
     * @param context 排程上下文及已有资源状态
     * @param materialCode 物料编码
     * @return 按当前物料及资源口径解析的结果
     */
    private SkuScheduleDTO findSkuDto(LhScheduleContext context, String materialCode) {
        return resultSupport.findSkuDto(context, materialCode);
    }

    /**
     * 按物料编码与产品状态精确查找续作来源SKU。
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @return 精确匹配的SKU，未找到返回null
     */
    private SkuScheduleDTO findSkuDto(LhScheduleContext context,
                                      String materialCode,
                                      String productStatus) {
        return resultSupport.findSkuDto(context, materialCode, productStatus);
    }

    /**
     * 判断物料和产品状态是否同时一致。
     *
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @param sku 待比较SKU
     * @return true-同一业务SKU
     */
    private boolean isSameSku(String materialCode, String productStatus, SkuScheduleDTO sku) {
        return resultSupport.isSameSku(materialCode, productStatus, sku);
    }

    /**
     * 生成工单号（使用线程安全的OrderNoGenerator）
     */
    private String generateOrderNo(LhScheduleContext context) {
        return orderNoGenerator.generateOrderNo(context.getScheduleTargetDate());
    }

    /**
     * 获取目标排产量解析器。
     *
     * @return 目标排产量解析器
     */
    private TargetScheduleQtyResolver getTargetScheduleQtyResolver() {
        return targetScheduleQtyResolver != null
                ? targetScheduleQtyResolver
                : new TargetScheduleQtyResolver();
    }

    private IMouldChangeBalanceStrategy getMouldChangeBalanceStrategy() {
        return mouldChangeBalanceStrategy;
    }

    private IFirstInspectionBalanceStrategy getFirstInspectionBalanceStrategy() {
        return firstInspectionBalanceStrategy;
    }

    private ICapacityCalculateStrategy getCapacityCalculateStrategy() {
        return capacityCalculateStrategy;
    }

    private LhMaintenanceScheduleService getMaintenanceScheduleService() {
        return maintenanceScheduleService != null
                ? maintenanceScheduleService
                : new LhMaintenanceScheduleService();
    }

    /**
     * 数量修改后的完成时间统一沿用本策略的有效清洗、维修和胶囊窗口。
     *
     * @param context 排程上下文
     * @param result 当前结果
     * @param shift 真实班次
     * @param startTime 实际开始时间
     * @param planQty 当前最终数量
     * @return 相同班产口径的完成时间
     */
    private Date resolveResultShiftEndTime(LhScheduleContext context, LhScheduleResult result,
                                            LhShiftConfigVO shift, Date startTime, int planQty) {
        return resultSupport.resolveResultShiftEndTime(context, result, shift, startTime, planQty);
    }
}
