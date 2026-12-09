package com.zlt.aps.lh.handler;

import com.google.common.collect.Lists;
import com.zlt.aps.common.engine.domain.*;
import com.zlt.aps.common.engine.utils.LhSkuSurplusCalculator;
import com.zlt.aps.common.engine.utils.MonthPlanSurplusCalculator;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.CuringMonthPlanTotalResult;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMachineOnlineInfo;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.entity.LhUnscheduledResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.domain.vo.LhSkuSurplusVO;
import com.zlt.aps.lh.api.enums.*;
import com.zlt.aps.lh.component.*;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.IEndingJudgmentStrategy;
import com.zlt.aps.lh.engine.strategy.support.ContinuationSkuMatcher;
import com.zlt.aps.lh.engine.strategy.support.MouldResourceContext;
import com.zlt.aps.lh.engine.strategy.support.DailyMachineExpansionPlanner;
import com.zlt.aps.lh.engine.strategy.support.EarlyProductionChecker;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.engine.strategy.support.SmallEndingSurplusSkipRule;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import com.zlt.aps.lh.service.impl.HistoricalBeforeMaterialContinuationService;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastDispositionService;
import com.zlt.aps.lh.service.impl.PreviousAlternateTrialDemandService;
import com.zlt.aps.lh.util.*;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuLhCapacity;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import com.zlt.aps.utils.BeanCopyUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

/**
 * S4.3 排程调整与SKU归集处理器。
 *
 * <p>主要职责：</p>
 * <ul>
 *   <li>初始化排程数量视图；历史欠产/收尾遗留阶段下线后，不再向本窗口传导历史欠产；</li>
 *   <li>从月计划结果构建 {@link SkuScheduleDTO}，映射物料、结构、胎胚、dayN、余量、库存和产能；</li>
 *   <li>按产品结构归集 SKU，标记 SKU 收尾、结构收尾、续作和新增；</li>
 *   <li>初始化日计划额度账本，供后续 S4.4/S4.5 按班次消费。</li>
 * </ul>
 *
 * <p>该步骤会修改上下文中的 SKU 列表、结构分组、数量视图和未排结果列表，
 * 但不直接生成正常排程结果。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class ScheduleAdjustHandler extends AbsScheduleStepHandler {

    /**
     * 日计划清理前保留历史指定试制量试的独立需求。
     */
    @Resource
    private PreviousAlternateTrialDemandService previousAlternateTrialDemandService;

    /**
     * 在续作与新增分类前核对前段欠产的MES下机证据。
     */
    @Resource
    private OverdueSurplusAdmissionPolicy overdueSurplusAdmissionPolicy;

    /**
     * 无排产目标量未排产提示
     */
    private static final String NO_PLAN_QTY_REASON_TEMPLATE = "物料：%s 没有排产目标量，不进行排产";
    /**
     * 余量与胎胚库存均为0时的未排产提示
     */
    private static final String ZERO_SURPLUS_AND_EMBRYO_REASON_TEMPLATE =
            "物料：%s 余量为0且胎胚库存为0，不需要排产";
    /**
     * 无窗口计划量但存在余量/正向结转目标量提示
     */
    private static final String TARGET_QTY_ONLY_WARN_TEMPLATE =
            "物料：%s 当前排程窗口没有计划量，但存在月计划余量/正向结转目标量[%d]，继续排产";
    /**
     * 开产管控缺口未排提示
     */
    private static final String OPEN_PRODUCTION_SHORTAGE_REASON_TEMPLATE =
            "物料：%s 开产管控导致排产目标量低于待排量，待排量[%d]，目标量[%d]，缺口[%d]，缺口比例[%s]，阈值[%s]";
    /**
     * 满排模式下无窗口计划量仍继续排产提示
     */
    private static final String FULL_CAPACITY_WARN_TEMPLATE =
            "物料：%s 当前排程窗口没有计划量，但按产能满排模式生成排产目标量[%d]，继续排产";
    /**
     * 共用胎胚余量为0未排提示
     */
    private static final String SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON =
            "共用胎胚且硫化余量为0";
    /**
     * 主销产品排产分类
     */
    private static final String MAIN_SALE_PRODUCTION_TYPE = "01";
    /**
     * 常规产品排产分类
     */
    private static final String REGULAR_PRODUCTION_TYPE = "02";
    /**
     * 窗口无日计划且无本月历史欠产的新增SKU未排提示
     */
    private static final String WINDOW_NO_PLAN_NO_SHORTAGE_UNSCHEDULED_REASON =
            "当前排程窗口无日计划，后续远期有计划，禁止提前消耗未来计划";
    /**
     * 上月超欠产有效标识
     */
    private static final String LAST_MONTH_OVERDUE_VALID_FLAG = "1";
    /**
     * 自动排程数据来源
     */
    private static final String DATA_SOURCE_AUTO = "0";
    /**
     * 正常删除标识
     */
    private static final int DELETE_FLAG_NORMAL = 0;
    /**
     * 比例展示小数位
     */
    private static final int RATE_DISPLAY_SCALE = 4;
    /**
     * 月计划最小自然日
     */
    private static final int MIN_DAY_OF_MONTH = 1;
    /**
     * 月计划最大自然日
     */
    private static final int MAX_DAY_OF_MONTH = 31;
    /**
     * 同物料跨状态续作按目标机台数补足过程日志标题。
     */
    private static final String SAME_MATERIAL_STATUS_TARGET_CONTINUATION_LOG_TITLE =
            "同物料跨状态续作目标机台补足";
    /**
     * MES精确在机SKU保留续作准入的过程日志标题。
     */
    private static final String MES_EXACT_ONLINE_CONTINUATION_LOG_TITLE =
            "MES精确在机SKU保留续作准入";

    @Resource
    private IEndingJudgmentStrategy endingJudgmentStrategy;
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;
    @Resource
    private SingleControlModeSnapshotInitializer singleControlModeSnapshotInitializer;
    @Resource
    private SkuDecrementChecker skuDecrementChecker;
    /**
     * 未排需求快照和最终结果统一管理入口。
     */
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;
    @Resource
    private StructureMinMachineRetentionService structureMinMachineRetentionService;
    @Resource
    private ILhDailyMouldCalcService lhDailyMouldCalcService;
    @Resource
    private DayPlanAdjustRequireAssembler dayPlanAdjustRequireAssembler;

    /**
     * 在准入过滤前保留T日历史前料身份，数量与资源仍由续作主链统一处理。
     */
    @Resource
    private HistoricalBeforeMaterialContinuationService historicalBeforeMaterialContinuationService;

    /**
     * 归集需求并完成续作、新增准入，库存份额延后至实机与历史来源就绪后统一冻结。
     *
     * @param context 当前批次原始月计划及运行态需求
     */
    @Override
    protected void doHandle(LhScheduleContext context) {
        // 准入过滤前的结构池包含仅虚拟兜底及稍后退出的SKU，此时不得冻结库存份额。
        context.setEmbryoStockAllocationDeferred(true);
        log.info("排程调整与SKU归集开始, 工厂: {}, 目标日: {}, T日: {}, 月计划记录数: {}, 前批次结果数: {}",
                context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()),
                context.getMonthPlanList().size(), context.getPreviousScheduleResultList().size());
        /*
         * 历史欠产/收尾遗留阶段已下线。本轮明确清空历史欠产传导与动态欠产缓存，
         * 后续正常排产和提前生产只能消费原始月计划及其既有运行态余量，禁止历史量
         * 继续写入首日日计划账本、提前生产目标量或强制放行条件。
         */
        context.setCarryForwardQtyMap(new LinkedHashMap<String, Integer>(0));
        context.setMonthlyHistoryShortageQtyMap(
                new LinkedHashMap<LocalDate, Map<String, Integer>>(0));

        /*
         * S4.3 每次重新归集前先清理上一次运行视图。候选态将在本步骤按当前月 TOTAL_QTY
         * 和未来原始日计划重新建立，并由 S4.5 持续使用至整个三天窗口结束。
         */
        context.clearEarlyProductionRuntimePlans();
        context.getTrialVirtualFallbackSources().clear();
        context.setInactiveFutureDemandQtySnapshotMap(Collections.emptyMap());

        // S4.3.2 按产品结构归集SKU，计算硫化余量
        historicalBeforeMaterialContinuationService.prepareCandidates(context);
        Map<String, String> offlineEvidence = this.gatherSkuByStructure(context);

        // S4.3.3 标注收尾SKU（3天内可收尾）
        markEndingSkus(context);
        this.filterOfflineSmallEndingSkus(context, offlineEvidence);
        /*
         * S4.3.4 区分续作SKU和新增SKU。完成MES在机续作识别后，分类方法统一执行共用胎胚
         * 混合余量门禁，覆盖续作与新增零余量SKU；全零余量组继续复用续作库存承接规则。
         */
        this.classifyContinuousAndNewSkus(context);

        // 单控模式必须在续作、新增和换活字块开始前一次性冻结，后续待排量递减不得改变本轮模式。
        singleControlModeSnapshotInitializer.initialize(context);

        log.info("排程调整与SKU归集完成, 续作SKU: {}个, 新增SKU: {}个",
                context.getContinuousSkuList().size(), context.getNewSpecSkuList().size());
    }

    /**
     * 归集当前排程月份的历史欠产。
     * <p>
     * 只统计当前排程月份内、且日期早于 T 日的日欠产：
     * 欠产 = max(日计划量 - 日完成量, 0)<br/>
     * 上月欠产不参与当前月追补；本月超产只记日志，不允许抵扣后续计划。
     * </p>
     *
     * @param context 排程上下文
     */
    private void adjustPreviousSchedule(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getMonthPlanList()) || Objects.isNull(context.getScheduleDate())) {
            log.warn("月计划或排程日期为空，跳过本月历史欠产归集, 工厂: {}, T日: {}",
                    context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleDate()));
            return;
        }
        Map<String, Integer> carryForwardQtyMap = new LinkedHashMap<>();
        LocalDate scheduleDate = toLocalDate(context.getScheduleDate());
        LocalDate historyEndDate = scheduleDate.minusDays(1);
        LocalDate monthStartDate = scheduleDate.withDayOfMonth(MIN_DAY_OF_MONTH);
        logIgnoredPreviousMonthCarryForward(context, monthStartDate);
        if (historyEndDate.isBefore(monthStartDate)) {
            context.setCarryForwardQtyMap(carryForwardQtyMap);
            log.info("本月历史欠产归集完成, 当前为月初首日, factoryCode: {}, scheduleDate: {}, historyShortageSkuCount: 0",
                    context.getFactoryCode(), scheduleDate);
            return;
        }
        for (FactoryMonthPlanProductionFinalResult plan : context.getMonthPlanList()) {
            if (Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())) {
                continue;
            }
            MonthlyShortageSummary shortageSummary = calculateCurrentMonthShortageSummary(
                    context, plan, monthStartDate, historyEndDate);
            if (shortageSummary.getShortageQty() > 0) {
                String materialStatusKey = MonthPlanDateResolver.buildMaterialStatusKey(
                        plan.getMaterialCode(), plan.getProductStatus());
                // 本月历史欠产按物料+产品状态分账，避免同物料不同示方状态互相覆盖。
                carryForwardQtyMap.put(materialStatusKey, shortageSummary.getShortageQty());
            }
        }
        context.setCarryForwardQtyMap(carryForwardQtyMap);
        log.info("本月历史欠产归集完成, factoryCode: {}, scheduleDate: {}, historyRange: {}~{}, historyShortageSkuCount: {}",
                context.getFactoryCode(), scheduleDate, monthStartDate, historyEndDate, carryForwardQtyMap.size());
    }

    /**
     * 从月度计划获取T日SKU数据，按产品结构归集，计算硫化余量
     * <p>
     * 硫化余量 = Max(月度计划总量 - 已完成量 - 有效上月超欠产量, 0)
     * 其中有效上月超欠产量可正可负（写侧口径=完成量-计划量）：正值=超产（扣减余量），负值=欠产（增加余量）
     * </p>
     *
     * @param context 排程上下文
     * @return 截至本轮 T 日的物料下机证据，供收尾准入复用
     */
    private Map<String, String> gatherSkuByStructure(LhScheduleContext context) {
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = context.getMonthPlanList();
        if (monthPlanList == null || monthPlanList.isEmpty()) {
            log.warn("月生产计划为空，无法归集SKU");
            return Collections.emptyMap();
        }

        // 按结构归集SKU（key=结构名称，value=该结构下的SKU排程DTO列表）
        Map<String, List<SkuScheduleDTO>> structureSkuMap = new LinkedHashMap<>();
        List<SkuScheduleDTO> validScheduleSkuList = new ArrayList<>(monthPlanList.size());
        Set<String> onlineSkuKeys = new HashSet<>();
        context.getMachineOnlineInfoMap().forEach((machineCode, online) -> {
            if (online != null && context.getMachineScheduleMap().containsKey(machineCode)
                    && StringUtils.isNotBlank(online.getMaterialCode())) {
                onlineSkuKeys.add(ContinuationSkuMatcher.buildOnlineSkuKey(online));
            }
        });
        Set<String> historicalBeforeSkuKeys = context.getHistoricalBeforeMaterialCandidateMap().values().stream()
                .map(online -> MonthPlanDateResolver.buildMaterialStatusKey(online.getMaterialCode(),
                        online.getProductStatus()))
                .collect(java.util.stream.Collectors.toSet());
        int toleranceQty = SmallEndingSurplusSkipRule.resolveToleranceQty(context);

        for (FactoryMonthPlanProductionFinalResult plan : monthPlanList) {
            // 计算硫化余量：统一使用月计划、已完成量与有效上月超欠产量（含超产负值），不读取月余量表作为兜底。
            SurplusCalculation surplus = calculateLhSurplusQty(context, plan);
            SkuScheduleDTO dto = buildSkuScheduleDTO(context, plan, surplus);

            // 产品结构为空，跳过
            if (StringUtils.isEmpty(plan.getStructureName())) {
                log.warn("月计划产品结构为空，跳过SKU归集, materialCode: {}, 计划量: {}, 月计划版本: {}",
                        plan.getMaterialCode(), plan.getTotalQty(), plan.getMonthPlanVersion());
                continue;
            }

            // 在续作及历史前料分类前拦截，保留MES与装机模具事实供后料执行真实准备动作。
            LhUnscheduledResult endingWithoutStock =
                    PendingSkuUnscheduledRule.evaluateEndingWithoutStock(context, dto);
            if (Objects.nonNull(endingWithoutStock)) {
                // 实机零库存目标不限制试制量试虚拟需求，退出结构池前保留独立候选和硫化目标。
                this.preserveNoStockTrialVirtualCandidate(context, dto);
                unscheduledResultCollector.add(context, dto, endingWithoutStock);
                continue;
            }
            int targetScheduleQty = dto.resolveTargetScheduleQty();
            LocalDate scheduleStartDate = toLocalDate(context.getScheduleDate());
            /*
             * MES精确在机是续作身份的源头。当前月TOTAL_QTY=0只应阻断新增和提前生产，
             * 通过统一无计划门禁的在机物料不能被此总量路由清零，仍需由续作中心判定。
             */
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(StringUtils.trim(dto.getMaterialCode()),
                    ContinuationSkuMatcher.normalizeStatus(dto.getProductStatus()));
            boolean exactOnline = onlineSkuKeys.contains(skuKey);
            boolean exactOnlineContinuation = exactOnline || historicalBeforeSkuKeys.contains(skuKey);
            /*
             * 目标量已经归零的纯历史欠产/收尾遗留SKU原本也不会进入续作或新增排产，
             * 退出前按公共顺序登记符合小余量或仅历史欠产规则的净余量，其余不生成“无目标量”未排记录。
             */
            if (!exactOnlineContinuation && targetScheduleQty <= 0
                    && PendingSkuUnscheduledRule.shouldExcludeLegacyOnlyNewSku(context, dto)) {
                this.recordNoPlanEndingDiscard(context, dto);
                log.info("历史欠产/收尾遗留零目标SKU不进入结构待排池, factoryCode: {}, batchNo: {}, "
                                + "materialCode: {}, productStatus: {}, reason: {}",
                        context.getFactoryCode(), context.getBatchNo(), dto.getMaterialCode(),
                        dto.getProductStatus(), PendingSkuUnscheduledRule.LEGACY_ONLY_EXCLUSION_REASON);
                continue;
            }
            /*
             * 原始月计划 TOTAL_QTY 为0但存在正向日计划调整量时，不生成普通月计划零目标未排，
             * 也不进入新增/提前生产主链。该独立需求由历史指定承接与 S4.5.2 共享调整余量严格排产，
             * 避免原始 TOTAL_QTY 门禁与日计划调整入口相互覆盖。
             */
            if (!exactOnlineContinuation
                    && dayPlanAdjustRequireAssembler.isDayPlanAdjustOnlyDemand(context, plan)) {
                log.info("纯日计划调整需求交由独立来源准备，优先参与历史指定承接，剩余量延后至S4.5.2, factoryCode: {}, batchNo: {}, "
                                + "materialCode: {}, productStatus: {}, originalTotalQty: {}, surplusQty: {}",
                        context.getFactoryCode(), context.getBatchNo(), dto.getMaterialCode(),
                        dto.getProductStatus(), safeInt(plan.getTotalQty()), Math.max(0, dto.getSurplusQty()));
                continue;
            }
            // 只保留原需求引用。实机准入与历史指定索引不能从这份清单恢复被过滤的来源。
            if (PendingSkuUnscheduledRule.isTrialOrMassTrialSku(dto) && dto.getSurplusQty() > 0) {
                context.getTrialVirtualFallbackSources().add(dto);
            }
            if (!exactOnlineContinuation && EarlyProductionQuantityCalculator.applyCurrentMonthTotalRoute(
                    context, dto, scheduleStartDate, getTargetScheduleQtyResolver())) {
                /*
                 * 当前业务月 TOTAL_QTY=0 通常阻断正常排产；正库存胎胚收尾例外不进入此分支。
                 * 专用计算器已清零正常目标并尝试保留未来日计划候选；调用处只负责决定
                 * 是否继续加入结构待排视图，禁止未来月余量反灌正常主链。
                 */
                targetScheduleQty = 0;
                if (!context.isFutureOnlyEarlyProductionCandidate(dto)) {
                    addNoPlanUnscheduledResult(context, dto);
                    continue;
                }
            }

            // 非提前生产候选当前无排产目标量时，直接记未排产并跳过。
            if (!exactOnlineContinuation && targetScheduleQty <= 0
                    && !context.isFutureOnlyEarlyProductionCandidate(dto)) {
                addNoPlanUnscheduledResult(context, dto);
                continue;
            }

            /*
             * 窗口内无计划且无欠产余量时统一评估准入；固定提前范围内存在未来原始计划的
             * 正规新增SKU保留待排身份，只能由后续提前生产阶段竞争剩余资源。
             * 真实在机且余量超过阈值时，窗口无计划也可保留原机续作。历史前料仍使用原准入。
             * 命中未排时保留MES和装机模具事实；停产收尾模式沿用独立规则。
             */
            if (!context.isStopProductionMode() && exactOnline && dto.getSurplusQty() > toleranceQty
                    && PendingSkuUnscheduledRule.requiresNoOverdueSurplusAdmission(context, dto)) {
                dto.setMountedSurplusContinuationOnly(true);
            }
            if (!context.isStopProductionMode() && !dto.isMountedSurplusContinuationOnly()) {
                LhUnscheduledResult noOverdueSurplusResult =
                        PendingSkuUnscheduledRule.evaluateNoOverdueSurplusAdmission(
                                context, dto, exactOnlineContinuation);
                if (Objects.nonNull(noOverdueSurplusResult)) {
                    unscheduledResultCollector.add(context, dto, noOverdueSurplusResult);
                    continue;
                }
            }

            if (EmbryoEndingStockAdmissionPolicy.isEligible(context, dto)) {
                String detail = String.format("工厂=%s，排程日期=%s，批次=%s，物料=%s，状态=%s，胎胚=%s，"
                                + "窗口原始计划量=%d，欠产余量标识=%s，本轮库存=%d；保留库存收尾资格，实机准入后统一分摊",
                        context.getFactoryCode(), scheduleStartDate, context.getBatchNo(), dto.getMaterialCode(),
                        dto.getProductStatus(), dto.getEmbryoCode(), dto.getOriginalWindowPlanQty(),
                        dto.isOverdueSurplusFlag(), dto.getEmbryoStock());
                log.info("后半段无计划胎胚库存收尾放行, {}", detail);
                PriorityTraceLogHelper.appendProcessLog(context, "后半段无计划胎胚库存收尾放行", detail);
            }

            // 无计划准入通过后再记录续作保留，避免被拦截SKU产生相反的决策日志。
            if (exactOnlineContinuation && safeInt(plan.getTotalQty()) <= 0) {
                String detail = String.format("工厂: %s, 批次: %s, 排程日期: %s, 物料: %s, 产品状态: %s, "
                                + "当前月TOTAL_QTY: %d, 硫化余量: %d, 胎胚库存: %d, 决策: 保留续作身份，"
                                + "由S4.4续作中心规则继续判定",
                        context.getFactoryCode(), context.getBatchNo(), scheduleStartDate,
                        dto.getMaterialCode(), dto.getProductStatus(), safeInt(plan.getTotalQty()),
                        Math.max(0, dto.getSurplusQty()), Math.max(0, dto.getEmbryoStock()));
                log.info("MES精确在机SKU保留续作准入, {}", detail);
                PriorityTraceLogHelper.appendProcessLog(
                        context, MES_EXACT_ONLINE_CONTINUATION_LOG_TITLE, detail);
            }

            // 排程窗口没有计划量但存在余量/正向结转目标量时，允许继续排产，并给出明确告警。
            if (dto.getWindowPlanQty() <= 0
                    && !context.isFutureOnlyEarlyProductionCandidate(dto)) {
                if (getTargetScheduleQtyResolver().isFullCapacityMode(context)) {
                    log.warn(String.format(FULL_CAPACITY_WARN_TEMPLATE, dto.getMaterialCode(), targetScheduleQty));
                } else {
                    log.warn(String.format(TARGET_QTY_ONLY_WARN_TEMPLATE, dto.getMaterialCode(), targetScheduleQty));
                }
            }

            structureSkuMap.computeIfAbsent(plan.getStructureName(), k -> new ArrayList<>()).add(dto);
            validScheduleSkuList.add(dto);
        }

        // 胎胚活跃集合和历史前料激活之前统一出队，防止已结束前段借未来计划再次上机。
        Map<String, String> offlineEvidence =
                this.filterCompletedOverdueSurplusSkus(context, validScheduleSkuList, structureSkuMap);
        context.setMaterialSharedEmbryoMap(buildMaterialSharedEmbryoMap(validScheduleSkuList));
        context.setActiveEmbryoSkuMap(buildActiveEmbryoSkuMap(context, validScheduleSkuList));
        context.setStructureSkuMap(structureSkuMap);
        int totalSkuCount = structureSkuMap.values().stream().mapToInt(List::size).sum();
        log.info("SKU按结构归集完成, 结构数量: {}, SKU总数: {}", structureSkuMap.size(), totalSkuCount);
        return offlineEvidence;
    }

    /**
     * 批量剔除窗口无计划且全部原机台已更新的前段欠产候选。
     * 清理实机候选与提前生产视图，保留有硫化余量的试制量试来源供虚拟机补量。
     *
     * @param context       当前批次及运行态
     * @param validSkus     尚未建立共享胎胚分配的有效候选
     * @param structureSkus 本次归集的结构候选集合
     * @return 同次批量查询取得的原机台下机证据
     */
    private Map<String, String> filterCompletedOverdueSurplusSkus(
            LhScheduleContext context, List<SkuScheduleDTO> validSkus,
            Map<String, List<SkuScheduleDTO>> structureSkus) {
        Map<String, String> completedEvidence =
                overdueSurplusAdmissionPolicy.findCompletedStageEvidence(context, validSkus);
        if (completedEvidence.isEmpty()) {
            return completedEvidence;
        }
        Set<SkuScheduleDTO> blockedSkus = context.getCompletedOverdueSurplusSkus();
        for (SkuScheduleDTO sku : validSkus) {
            LhUnscheduledResult result = PendingSkuUnscheduledRule.evaluateCompletedOverdueSurplus(
                    context, sku, completedEvidence.get(sku.getMaterialCode()));
            if (Objects.isNull(result)) {
                continue;
            }
            // 先标记实机出队，防止虚拟候选登记或后续历史交替索引恢复其指定实机资格。
            blockedSkus.add(sku);
            this.preserveNoDailyPlanTrialVirtualCandidate(context, sku);
            unscheduledResultCollector.addOrReplace(context, sku, result);
            context.removeEarlyProductionRuntimePlan(sku);
            sku.setTargetScheduleQty(0);
            sku.setRemainingScheduleQty(0);
        }
        validSkus.removeIf(blockedSkus::contains);
        structureSkus.values().forEach(skus -> skus.removeIf(blockedSkus::contains));
        structureSkus.entrySet().removeIf(entry -> entry.getValue().isEmpty());
        return completedEvidence;
    }

    /**
     * 在历史前料激活和选机前剔除已经下机的普通收尾小余量，保留可原机续作的库存承接来源。
     *
     * @param context 已建立结构池和活跃胎胚关系的排程上下文
     * @param offlineEvidence 截至 T 日已确认全部原机台来源侧更新的物料证据
     */
    private void filterOfflineSmallEndingSkus(LhScheduleContext context, Map<String, String> offlineEvidence) {
        if (offlineEvidence.isEmpty()) {
            return;
        }
        List<SkuScheduleDTO> blocked = new ArrayList<>();
        Set<String> stockEndingEmbryos = new LinkedHashSet<>();
        Map<String, SkuScheduleDTO> originalContinuations = null;
        for (SkuScheduleDTO sku : this.collectStructureSkus(context)) {
            if (!offlineEvidence.containsKey(sku.getMaterialCode())
                    || !SmallEndingSurplusSkipRule.needsOfflineEvidence(context, sku)) {
                continue;
            }
            String embryoCode = sku.getEmbryoCode();
            boolean stockEnding = this.getTargetScheduleQtyResolver().isEmbryoStockEndingFlagYes(context, embryoCode);
            if (stockEnding) {
                // 仅在库存有真实原机承接来源时收窄胎胚收尾豁免，避免尚未分配的库存失去生产者。
                if (context.getEmbryoRealtimeStockMap().getOrDefault(embryoCode, 0) <= 0
                        || !this.getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku)) {
                    continue;
                }
                if (Objects.isNull(originalContinuations)) {
                    originalContinuations = ContinuationSkuMatcher.resolve(
                            context, context.getMachineOnlineInfoMap()::get);
                }
                if (!this.hasOnMachineStockConsumer(context, sku, offlineEvidence, originalContinuations)) {
                    continue;
                }
            }
            if (!endingJudgmentStrategy.isCurrentWindowEnding(context, sku)
                    && !DailyMachineExpansionPlanner.isForceEndingByNoFuturePlan(context, sku)) {
                continue;
            }
            blocked.add(sku);
            if (stockEnding) {
                stockEndingEmbryos.add(embryoCode);
            }
        }
        // 先使用同一份候选与胎胚关系判定全部物料，再一次清理，避免遍历顺序影响收尾判定。
        for (SkuScheduleDTO sku : blocked) {
            LhUnscheduledResult result = PendingSkuUnscheduledRule.buildOfflineSmallEndingResult(
                    context, sku, offlineEvidence.get(sku.getMaterialCode()));
            unscheduledResultCollector.addOrReplace(context, sku, result);
            context.removeEarlyProductionRuntimePlan(sku);
            this.cleanupBlockedSku(context, sku, result.getUnscheduledReason());
        }
        if (!blocked.isEmpty()) {
            List<SkuScheduleDTO> remainingSkus = this.collectStructureSkus(context);
            context.setMaterialSharedEmbryoMap(this.buildMaterialSharedEmbryoMap(remainingSkus));
            context.setActiveEmbryoSkuMap(this.buildActiveEmbryoSkuMap(context, remainingSkus));
            // 续作匹配会生成机台副本，先为唯一承接者建立库存目标，副本再继承同一份需求。
            this.normalizeDynamicSingleEmbryoEndingSkus(context, stockEndingEmbryos, remainingSkus);
        }
    }

    /**
     * 判断同胎胚是否存在可承接库存的原机续作来源。
     *
     * @param context 本轮归集后、库存分摊前的排程上下文
     * @param offlineSku 已有下机证据的小余量物料
     * @param offlineEvidence 截至T日的MES下机证据
     * @param originalContinuations 不含历史派生身份的原机匹配结果
     * @return 存在状态精确匹配且有实机窗口产能的同胎胚续作来源时返回true
     */
    private boolean hasOnMachineStockConsumer(LhScheduleContext context, SkuScheduleDTO offlineSku,
                                              Map<String, String> offlineEvidence,
                                              Map<String, SkuScheduleDTO> originalContinuations) {
        return originalContinuations.entrySet().stream().anyMatch(entry -> {
            SkuScheduleDTO candidate = entry.getValue();
            LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(entry.getKey());
            return StringUtils.equals(offlineSku.getEmbryoCode(), candidate.getEmbryoCode())
                    && !offlineEvidence.containsKey(candidate.getMaterialCode())
                    && StringUtils.equals(this.normalizeOnlineProductStatus(online.getProductStatus()),
                            candidate.getProductStatus())
                    && !context.isFutureOnlyEarlyProductionCandidate(candidate)
                    && !skuDecrementChecker.isDecrementHit(context, candidate)
                    && Objects.isNull(PendingSkuUnscheduledRule.evaluateContinuousTrialDailyPlanAdmission(context, candidate))
                    && this.getTargetScheduleQtyResolver().hasContinuationWindowCapacity(context, candidate, entry.getKey());
        });
    }

    /**
     * 构建本月待排物料胎胚共用关系。
     * <p>只统计已具备排产目标量且进入结构分组的SKU，避免无目标量或基础字段异常物料影响换模均衡判断。</p>
     *
     * @param skuList 有效待排SKU列表
     * @return 物料胎胚共用关系Map
     */
    private Map<String, Boolean> buildMaterialSharedEmbryoMap(List<SkuScheduleDTO> skuList) {
        Map<String, Set<String>> embryoMaterialSetMap = new LinkedHashMap<>();
        if (CollectionUtils.isEmpty(skuList)) {
            return new LinkedHashMap<>(0);
        }
        for (SkuScheduleDTO sku : skuList) {
            if (sku == null || StringUtils.isEmpty(sku.getMaterialCode())
                    || StringUtils.isEmpty(sku.getEmbryoCode())) {
                continue;
            }
            embryoMaterialSetMap.computeIfAbsent(sku.getEmbryoCode(), key -> new HashSet<String>(4))
                    .add(sku.getMaterialCode());
        }
        Map<String, Boolean> materialSharedEmbryoMap = new LinkedHashMap<>(skuList.size());
        for (SkuScheduleDTO sku : skuList) {
            if (sku == null || StringUtils.isEmpty(sku.getMaterialCode())) {
                continue;
            }
            Set<String> materialSet = embryoMaterialSetMap.get(sku.getEmbryoCode());
            materialSharedEmbryoMap.put(sku.getMaterialCode(),
                    !CollectionUtils.isEmpty(materialSet) && materialSet.size() > 1);
        }
        return materialSharedEmbryoMap;
    }

    /**
     * 构建当前有效参与排产的胎胚SKU集合。
     * <p>只记录已进入结构分组的有效SKU，后续收尾目标量计算会按运行态继续刷新。</p>
     *
     * @param context 排程上下文
     * @param skuList 有效待排SKU列表
     * @return 胎胚有效待排SKU集合
     */
    private Map<String, List<String>> buildActiveEmbryoSkuMap(
            LhScheduleContext context,
            List<SkuScheduleDTO> skuList) {
        Map<String, List<String>> activeEmbryoSkuMap = new LinkedHashMap<>();
        if (CollectionUtils.isEmpty(skuList)) {
            return activeEmbryoSkuMap;
        }
        for (SkuScheduleDTO sku : skuList) {
            if (sku == null || StringUtils.isEmpty(sku.getMaterialCode())
                    || StringUtils.isEmpty(sku.getEmbryoCode())
                    || context.isFutureOnlyEarlyProductionCandidate(sku)) {
                continue;
            }
            List<String> activeSkuList = activeEmbryoSkuMap.computeIfAbsent(
                    sku.getEmbryoCode(), key -> new ArrayList<String>(4));
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    sku.getMaterialCode(), sku.getProductStatus());
            if (!activeSkuList.contains(skuKey)) {
                activeSkuList.add(skuKey);
            }
        }
        return activeEmbryoSkuMap;
    }

    /**
     * 统一预剔除共用胎胚零余量SKU。
     * <p>混合余量组必须基于完整运行态胎胚集合判断，零余量SKU无论是续作还是新增，
     * 都不能在正余量SKU仍需消费胎胚时进入换模、换活字块或新增排产。全零余量组继续
     * 沿用现有续作库存承接规则，避免改变动态转单胎胚的既有业务语义。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 已识别的续作SKU列表
     * @return 需要在新增准入清理后重新归一化的胎胚集合
     */
    private Set<String> pruneSharedEmbryoZeroSurplusSkus(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList) {
        Set<String> normalizeEmbryoSet = new LinkedHashSet<String>(8);
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getStructureSkuMap())) {
            return normalizeEmbryoSet;
        }
        Set<String> pruneSkuKeySet = new LinkedHashSet<String>(8);
        // 混合余量组统一检查完整结构待排池，覆盖续作和普通新增SKU。
        pruneSkuKeySet.addAll(this.collectSharedEmbryoMixedZeroSurplusSkuKeys(context));
        // 全零余量组保留原有“续作物料唯一承接库存”规则。
        pruneSkuKeySet.addAll(this.collectSharedEmbryoZeroSurplusContinuousSkuKeys(
                context, continuousSkuList, normalizeEmbryoSet));
        if (CollectionUtils.isEmpty(pruneSkuKeySet)) {
            return normalizeEmbryoSet;
        }

        // 同物料多机台或续作/新增混合副本按物料+产品状态统一移除，未排结果只写一条。
        List<SkuScheduleDTO> blockedSkuList = this.collectStructureSkus(context).stream()
                .filter(Objects::nonNull)
                .filter(sku -> pruneSkuKeySet.contains(this.buildSkuKey(sku)))
                .collect(java.util.stream.Collectors.toList());
        Map<String, SkuScheduleDTO> pruneSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(pruneSkuKeySet.size());
        for (SkuScheduleDTO sku : blockedSkuList) {
            sku.setTargetScheduleQty(0);
            sku.setRemainingScheduleQty(0);
            pruneSkuMap.putIfAbsent(this.buildSkuKey(sku), sku);
        }
        if (!CollectionUtils.isEmpty(continuousSkuList)) {
            continuousSkuList.removeIf(sku -> pruneSkuKeySet.contains(this.buildSkuKey(sku)));
        }

        for (SkuScheduleDTO sku : pruneSkuMap.values()) {
            this.addSharedEmbryoZeroSurplusUnscheduledResult(context, sku);
            normalizeEmbryoSet.add(sku.getEmbryoCode());
        }
        for (SkuScheduleDTO sku : blockedSkuList) {
            this.cleanupBlockedSku(context, sku, SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON);
        }
        List<SkuScheduleDTO> remainingSkuList = this.collectStructureSkus(context);
        context.setMaterialSharedEmbryoMap(this.buildMaterialSharedEmbryoMap(remainingSkuList));
        context.setActiveEmbryoSkuMap(this.buildActiveEmbryoSkuMap(context, remainingSkuList));
        log.info("共用胎胚零余量SKU统一预剔除完成, factoryCode: {}, batchNo: {}, T日: {}, "
                        + "剔除物料数: {}, 剔除SKU副本数: {}, 需要动态归一化胎胚数: {}",
                context.getFactoryCode(), context.getBatchNo(),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()),
                pruneSkuMap.size(), blockedSkuList.size(), normalizeEmbryoSet.size());
        return normalizeEmbryoSet;
    }

    /**
     * 收集混合余量共用胎胚组中的全部零余量SKU。
     * <p>该方法在续作识别完成后、普通新增分类前执行，因此可以同时覆盖续作和新增SKU，
     * 但不改变全零余量组的既有库存承接规则。</p>
     *
     * @param context 排程上下文
     * @return 混合余量组中需要剔除的物料+产品状态复合键
     */
    private Set<String> collectSharedEmbryoMixedZeroSurplusSkuKeys(LhScheduleContext context) {
        Map<String, Map<String, SkuScheduleDTO>> zeroSurplusGroupMap = new LinkedHashMap<String, Map<String, SkuScheduleDTO>>(8);
        List<SkuScheduleDTO> allSkuList = this.collectStructureSkus(context);
        for (SkuScheduleDTO sku : allSkuList) {
            if (!this.isSharedEmbryoZeroSurplusCandidate(context, allSkuList, sku)) {
                continue;
            }
            zeroSurplusGroupMap.computeIfAbsent(
                            sku.getEmbryoCode(), key -> new LinkedHashMap<String, SkuScheduleDTO>(4))
                    .putIfAbsent(this.buildSkuKey(sku), sku);
        }
        Set<String> pruneSkuKeySet = new LinkedHashSet<String>(8);
        for (Map.Entry<String, Map<String, SkuScheduleDTO>> entry : zeroSurplusGroupMap.entrySet()) {
            List<SkuScheduleDTO> positiveSurplusSkuList = this.collectPositiveSurplusSkus(
                    context, allSkuList, entry.getKey());
            if (CollectionUtils.isEmpty(positiveSurplusSkuList)) {
                continue;
            }
            List<SkuScheduleDTO> zeroSurplusSkuList = new ArrayList<SkuScheduleDTO>(entry.getValue().values());
            pruneSkuKeySet.addAll(entry.getValue().keySet());
            this.traceMixedSurplusSharedEmbryoBlock(
                    context, entry.getKey(), zeroSurplusSkuList, positiveSurplusSkuList);
        }
        return pruneSkuKeySet;
    }

    /**
     * 判断SKU是否属于当前运行态的共用胎胚零余量候选。
     *
     * @param context    排程上下文
     * @param allSkuList 当前结构待排池中的完整SKU集合
     * @param sku        当前SKU
     * @return true-属于共用胎胚零余量候选；false-不属于
     */
    private boolean isSharedEmbryoZeroSurplusCandidate(
            LhScheduleContext context,
            List<SkuScheduleDTO> allSkuList,
            SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || context.isFutureOnlyEarlyProductionCandidate(sku)
                || sku.getSurplusQty() > 0
                || StringUtils.isEmpty(sku.getEmbryoCode())
                || StringUtils.isEmpty(sku.getMaterialCode())) {
            return false;
        }
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku)) {
            return true;
        }
        long sameEmbryoSkuCount = allSkuList.stream()
                .filter(Objects::nonNull)
                .filter(candidate -> !context.isFutureOnlyEarlyProductionCandidate(candidate))
                .filter(candidate -> StringUtils.equals(sku.getEmbryoCode(), candidate.getEmbryoCode()))
                .limit(2)
                .count();
        return sameEmbryoSkuCount > 1;
    }

    /**
     * 基于完整有效胎胚组收集需要剔除的零余量续作SKU复合键。
     * <p>正余量判断必须读取结构待排池中的完整胎胚组，不能只看零余量子集合；否则单个在机
     * 零余量SKU会被误选为库存承接者。返回复合键可同时覆盖同物料多机台续作副本。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 已识别的续作SKU列表
     * @param consumerEmbryoSet 全零余量组唯一承接物料对应的胎胚集合
     * @return 需要剔除的物料+产品状态复合键集合
     */
    private Set<String> collectSharedEmbryoZeroSurplusContinuousSkuKeys(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList,
            Set<String> consumerEmbryoSet) {
        if (CollectionUtils.isEmpty(continuousSkuList)) {
            return new LinkedHashSet<String>(0);
        }
        Map<String, Map<String, SkuScheduleDTO>> zeroSurplusGroupMap = new LinkedHashMap<>();
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (!this.isSharedEmbryoZeroSurplusSku(context, continuousSkuList, sku)) {
                continue;
            }
            zeroSurplusGroupMap.computeIfAbsent(
                            sku.getEmbryoCode(), key -> new LinkedHashMap<String, SkuScheduleDTO>(4))
                    .putIfAbsent(this.buildSkuKey(sku), sku);
        }
        Set<String> pruneSkuKeySet = new LinkedHashSet<String>(8);
        for (Map.Entry<String, Map<String, SkuScheduleDTO>> entry : zeroSurplusGroupMap.entrySet()) {
            String embryoCode = entry.getKey();
            List<SkuScheduleDTO> zeroSurplusSkuList = new ArrayList<SkuScheduleDTO>(entry.getValue().values());
            // 混合余量组已由 collectSharedEmbryoMixedZeroSurplusSkuKeys 统一处理。
            if (!CollectionUtils.isEmpty(this.collectPositiveSurplusSkus(context, embryoCode))) {
                continue;
            }
            SkuScheduleDTO consumerSku = this.selectSharedEmbryoZeroSurplusConsumer(zeroSurplusSkuList);
            if (Objects.nonNull(consumerSku)) {
                consumerEmbryoSet.add(embryoCode);
            }
            String consumerSkuKey = this.buildSkuKey(consumerSku);
            for (Map.Entry<String, SkuScheduleDTO> zeroEntry : entry.getValue().entrySet()) {
                // 全零组仅保留一个物料承接库存；库存为0时无承接者，全部写未排。
                if (!StringUtils.equals(zeroEntry.getKey(), consumerSkuKey)) {
                    pruneSkuKeySet.add(zeroEntry.getKey());
                }
            }
        }
        return pruneSkuKeySet;
    }

    /**
     * 在续作和新增准入清理完成后，统一收口共用胎胚零余量组。
     * <p>全零余量组的唯一续作承接物料可能在选择时仍与后续会出队的非续作物料共用胎胚，
     * 因此必须等新增准入清理结束后再刷新活跃集合并动态转单胎胚，确保该续作按剩余胎胚库存
     * 建立严格目标，不会被“窗口无日计划”规则释放。混合余量组也在此统一复核剩余关系。</p>
     *
     * @param context            排程上下文
     * @param normalizeEmbryoSet 需要重新归一化的胎胚集合
     */
    private void finalizeSharedEmbryoZeroSurplusGroups(
            LhScheduleContext context,
            Set<String> normalizeEmbryoSet) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(normalizeEmbryoSet)) {
            return;
        }
        List<SkuScheduleDTO> remainingSkuList = this.collectStructureSkus(context);
        context.setMaterialSharedEmbryoMap(this.buildMaterialSharedEmbryoMap(remainingSkuList));
        context.setActiveEmbryoSkuMap(this.buildActiveEmbryoSkuMap(context, remainingSkuList));
        this.normalizeDynamicSingleEmbryoEndingSkus(context, normalizeEmbryoSet, remainingSkuList);
        this.logNormalizedEmbryoGroups(context, normalizeEmbryoSet);
        log.info("共用胎胚零余量组最终归一化完成, factoryCode: {}, batchNo: {}, T日: {}, 胎胚集合: {}",
                context.getFactoryCode(), context.getBatchNo(),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()), normalizeEmbryoSet);
    }

    /**
     * 准入清理后，为已无有效生产者的收尾胎胚恢复唯一原机库存承接物料。
     * <p>只恢复本次零余量门禁剔除的MES续作；已冻结份额、已有实际产量或库存消费的组不得转量。
     * 同物料状态多原机全部回到续作列表，结构池只登记一个来源，数量由统一库存账本共享。</p>
     *
     * @param context                当前准入及库存上下文
     * @param originalContinuousSkus 零余量门禁前的续作来源快照
     * @param continuousSkuList      准入清理后的续作列表
     */
    private void restoreOrphanEmbryoStockContinuation(LhScheduleContext context,
                                                      List<SkuScheduleDTO> originalContinuousSkus, List<SkuScheduleDTO> continuousSkuList) {
        Map<String, List<SkuScheduleDTO>> candidatesByEmbryo = originalContinuousSkus.stream()
                .filter(sku -> this.isRestorableEmbryoStockContinuation(context, sku, continuousSkuList))
                .collect(java.util.stream.Collectors.groupingBy(SkuScheduleDTO::getEmbryoCode,
                        LinkedHashMap::new, java.util.stream.Collectors.toList()));
        for (Map.Entry<String, List<SkuScheduleDTO>> entry : candidatesByEmbryo.entrySet()) {
            String embryoCode = entry.getKey();
            boolean hasProducer = java.util.stream.Stream.concat(this.collectStructureSkus(context).stream(),
                            context.getPreviousAlternateTrialSkuMap().values().stream())
                    .anyMatch(sku -> StringUtils.equals(embryoCode, sku.getEmbryoCode()));
            // 实机成员或份额一旦确认，库存所有权不能因候选出队重新分配。
            if (hasProducer || Objects.nonNull(context.getEmbryoStockRealMachineSkuKeys())
                    || context.getSharedEmbryoStockEndingIdentityMap().containsValue(embryoCode)
                    || context.getEmbryoStockConsumeLedgerMap().values().stream()
                    .filter(Objects::nonNull)
                    .anyMatch(ledger -> StringUtils.equals(embryoCode, ledger.getEmbryoCode())
                            && Objects.nonNull(ledger.getConsumedQty()) && ledger.getConsumedQty() > 0)
                    || context.getScheduleResultList().stream().filter(Objects::nonNull)
                    .anyMatch(result -> StringUtils.equals(embryoCode, result.getEmbryoCode())
                            && ShiftFieldUtil.resolveScheduledQty(result) > 0)) {
                continue;
            }
            SkuScheduleDTO consumer = this.selectSharedEmbryoZeroSurplusConsumer(entry.getValue());
            String consumerKey = this.buildSkuKey(consumer);
            List<SkuScheduleDTO> restoredSkus = entry.getValue().stream()
                    .filter(sku -> StringUtils.equals(consumerKey, this.buildSkuKey(sku)))
                    .collect(java.util.stream.Collectors.toList());
            int stockQty = context.getEmbryoRealtimeStockMap().get(embryoCode);
            for (SkuScheduleDTO sku : restoredSkus) {
                sku.setEmbryoStock(stockQty);
                sku.setSkuTag(SkuTagEnum.ENDING.getCode());
                sku.setEndingDaysRemaining(1);
                sku.setStrictTargetQty(true);
                sku.setTargetScheduleQty(stockQty);
                sku.setRemainingScheduleQty(stockQty);
                continuousSkuList.add(sku);
            }
            context.getStructureSkuMap().computeIfAbsent(consumer.getStructureName(),
                    structure -> new ArrayList<>()).add(consumer);
            if (Objects.nonNull(structureMinMachineRetentionService)) {
                structureMinMachineRetentionService.includeRestoredContinuation(context, consumer);
            }
            // 仅撤销已失效的零余量诊断及其原因事件，其他来源的未排继续保留。
            List<LhUnscheduledResult> staleResults = context.getUnscheduledResultList().stream()
                    .filter(result -> unscheduledResultCollector.isSameDemand(context, consumer, result))
                    .filter(result -> StringUtils.equals(SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON,
                            result.getUnscheduledReason()))
                    .collect(java.util.stream.Collectors.toList());
            staleResults.forEach(result -> unscheduledResultCollector.discard(context, result));
            String detail = String.format("工厂=%s, 日期=%s, 批次=%s, 胎胚=%s, 物料=%s, 状态=%s, "
                            + "库存目标=%d, 原机=%s, 原因=其他有效生产者准入退出，恢复唯一MES续作承接库存",
                    context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleDate()),
                    context.getBatchNo(), embryoCode, consumer.getMaterialCode(), consumer.getProductStatus(),
                    stockQty, restoredSkus.stream().map(SkuScheduleDTO::getContinuousMachineCode)
                            .collect(java.util.stream.Collectors.toList()));
            PriorityTraceLogHelper.appendProcessLog(context, "收尾胎胚恢复原机库存承接者", detail);
            log.info("收尾胎胚恢复原机库存承接者, {}", detail);
        }
    }

    /**
     * 核对库存承接恢复来源，防止新增、历史替代身份及其他准入拒绝借此重新入队。
     *
     * @param context           当前MES及准入上下文
     * @param sku               门禁前的续作来源
     * @param continuousSkuList 当前仍有效的续作列表
     * @return 原MES精确匹配、正库存收尾且仅被零余量门禁剔除时返回true
     */
    private boolean isRestorableEmbryoStockContinuation(LhScheduleContext context, SkuScheduleDTO sku,
                                                        List<SkuScheduleDTO> continuousSkuList) {
        if (Objects.isNull(sku) || sku.getSurplusQty() > 0 || sku.getEmbryoStock() <= 0
                || StringUtils.isEmpty(sku.getEmbryoCode()) || StringUtils.isEmpty(sku.getStructureName())
                || !ScheduleTypeEnum.CONTINUOUS.getCode().equals(sku.getScheduleType())
                || !this.getTargetScheduleQtyResolver().isEmbryoStockEndingFlagYes(context, sku.getEmbryoCode())
                || context.getEmbryoRealtimeStockMap().getOrDefault(sku.getEmbryoCode(), 0) <= 0
                || context.isFutureOnlyEarlyProductionCandidate(sku)
                || continuousSkuList.stream().anyMatch(current -> StringUtils.equals(
                current.getContinuousMachineCode(), sku.getContinuousMachineCode()))) {
            return false;
        }
        LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(sku.getContinuousMachineCode());
        if (Objects.isNull(online) || !context.getMachineScheduleMap().containsKey(sku.getContinuousMachineCode())
                || !StringUtils.equals(StringUtils.trim(online.getMaterialCode()), sku.getMaterialCode())
                || !StringUtils.equals(this.normalizeOnlineProductStatus(online.getProductStatus()),
                sku.getProductStatus())
                || Objects.nonNull(PendingSkuUnscheduledRule.evaluateContinuousTrialDailyPlanAdmission(context, sku))) {
            return false;
        }
        LhUnscheduledResult blocked = unscheduledResultCollector.find(context, sku);
        return Objects.nonNull(blocked) && StringUtils.equals(SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON,
                blocked.getUnscheduledReason());
    }

    /**
     * 收集同胎胚完整有效集合中的正余量SKU。
     *
     * @param context    排程上下文
     * @param embryoCode 胎胚编码
     * @return 正余量SKU列表
     */
    private List<SkuScheduleDTO> collectPositiveSurplusSkus(LhScheduleContext context, String embryoCode) {
        return this.collectPositiveSurplusSkus(context, this.collectStructureSkus(context), embryoCode);
    }

    /**
     * 从指定运行态SKU集合中收集同胎胚正余量SKU。
     *
     * @param skuList    运行态SKU集合
     * @param embryoCode 胎胚编码
     * @return 正余量SKU列表
     */
    private List<SkuScheduleDTO> collectPositiveSurplusSkus(
            LhScheduleContext context,
            List<SkuScheduleDTO> skuList,
            String embryoCode) {
        Map<String, SkuScheduleDTO> positiveSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(4);
        if (CollectionUtils.isEmpty(skuList)) {
            return new ArrayList<SkuScheduleDTO>(0);
        }
        for (SkuScheduleDTO sku : skuList) {
            if (Objects.isNull(sku)
                    || StringUtils.isEmpty(sku.getEmbryoCode())
                    || !StringUtils.equals(embryoCode, sku.getEmbryoCode())
                    || sku.getSurplusQty() <= 0
                    || context.isFutureOnlyEarlyProductionCandidate(sku)) {
                continue;
            }
            positiveSkuMap.putIfAbsent(this.buildSkuKey(sku), sku);
        }
        return new ArrayList<SkuScheduleDTO>(positiveSkuMap.values());
    }

    /**
     * 记录混合余量共用胎胚组阻断零余量SKU的可对账日志。
     *
     * @param context                排程上下文
     * @param embryoCode             胎胚编码
     * @param zeroSurplusSkuList     零余量SKU列表
     * @param positiveSurplusSkuList 正余量SKU列表
     */
    private void traceMixedSurplusSharedEmbryoBlock(
            LhScheduleContext context,
            String embryoCode,
            List<SkuScheduleDTO> zeroSurplusSkuList,
            List<SkuScheduleDTO> positiveSurplusSkuList) {
        List<String> zeroMaterialList = zeroSurplusSkuList.stream()
                .filter(Objects::nonNull)
                .map(SkuScheduleDTO::getMaterialCode)
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        List<String> positiveMaterialList = positiveSurplusSkuList.stream()
                .filter(Objects::nonNull)
                .map(sku -> sku.getMaterialCode() + "(" + sku.getSurplusQty() + ")")
                .distinct()
                .collect(java.util.stream.Collectors.toList());
        String detail = String.format("工厂: %s, 批次: %s, T日: %s, 胎胚: %s, "
                        + "零余量物料: %s, 正余量物料: %s, 结论: 零余量SKU不排产并写入未排",
                context.getFactoryCode(), context.getBatchNo(),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()), embryoCode,
                zeroMaterialList, positiveMaterialList);
        PriorityTraceLogHelper.appendProcessLog(context, "共用胎胚零余量阻断", detail);
        log.info("共用胎胚混合余量组阻断零余量SKU, factoryCode: {}, batchNo: {}, T日: {}, "
                        + "embryoCode: {}, zeroSurplusMaterials: {}, positiveSurplusMaterials: {}",
                context.getFactoryCode(), context.getBatchNo(),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()), embryoCode,
                zeroMaterialList, positiveMaterialList);
    }

    /**
     * 构建物料+产品状态复合键。
     *
     * @param sku SKU排程DTO
     * @return 复合键；SKU为空时返回空字符串
     */
    private String buildSkuKey(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return StringUtils.EMPTY;
        }
        return MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
    }


    /**
     * 判断是否为共用胎胚零余量SKU。
     *
     * @param context           排程上下文
     * @param continuousSkuList 已识别的续作SKU列表
     * @param sku               SKU排程DTO
     * @return true-命中共用胎胚零余量；false-未命中
     */
    private boolean isSharedEmbryoZeroSurplusSku(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList,
            SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                /*
                 * 提前生产候选在激活前正常目标量固定为0，但未来月余量保存在中心运行视图。
                 * 此处不得按通用零余量提前删除，否则候选永远无法等到 futurePlanDate 进入阈值。
                 */
                || context.isFutureOnlyEarlyProductionCandidate(sku)
                || sku.getSurplusQty() > 0
                || StringUtils.isEmpty(sku.getEmbryoCode())
                || StringUtils.isEmpty(sku.getMaterialCode())
                || !this.isSharedEmbryoContinuationGroup(context, continuousSkuList, sku)) {
            return false;
        }
        return true;
    }

    /**
     * 判断续作SKU是否仍属于共用胎胚生产组。
     * <p>优先读取S4.3建立的运行态有效SKU集合；同物料多机台在活跃集合中只有一个复合键，
     * 因此还需按真实续作DTO数量识别多个生产单元。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 已识别的续作SKU列表
     * @param sku               当前续作SKU
     * @return true-共用胎胚；false-单胎胚或非共用胎胚
     */
    private boolean isSharedEmbryoContinuationGroup(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList,
            SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())) {
            return false;
        }
        List<String> activeSkuKeyList = context.getActiveEmbryoSkuMap().get(sku.getEmbryoCode());
        if (!CollectionUtils.isEmpty(activeSkuKeyList) && activeSkuKeyList.size() > 1) {
            return true;
        }
        if (CollectionUtils.isEmpty(continuousSkuList)) {
            return false;
        }
        long continuationUnitCount = continuousSkuList.stream()
                .filter(Objects::nonNull)
                /*
                 * 仅未来提前生产候选尚未进入当前续作窗口，不能作为第二个生产单元把当前零余量
                 * 续作误判为共用胎胚组；与本类其它活跃集合构建入口保持同一过滤口径。
                 */
                .filter(candidate -> !context.isFutureOnlyEarlyProductionCandidate(candidate))
                .filter(candidate -> StringUtils.equals(sku.getEmbryoCode(), candidate.getEmbryoCode()))
                .limit(2)
                .count();
        return continuationUnitCount > 1;
    }

    /**
     * 选择共用胎胚零余量场景下唯一承接胎胚库存的物料。
     * <p>优先级：主销产品(01) &gt; 常规产品(02) &gt; 非主销且非常规产品；
     * 同优先级按物料编码升序保证结果稳定。调用方只传入已经完成MES在机匹配的续作物料，
     * 因此不会把新增物料选为库存承接者。</p>
     *
     * @param skuList 同胎胚零余量SKU列表
     * @return 唯一承接物料；无候选时返回null
     */
    private SkuScheduleDTO selectSharedEmbryoZeroSurplusConsumer(List<SkuScheduleDTO> skuList) {
        if (CollectionUtils.isEmpty(skuList)) {
            return null;
        }
        SkuScheduleDTO consumerSku = null;
        int candidateCount = 0;
        for (SkuScheduleDTO sku : skuList) {
            if (Objects.isNull(sku) || sku.getEmbryoStock() <= 0) {
                continue;
            }
            candidateCount++;
            if (Objects.isNull(consumerSku)
                    || this.compareSharedEmbryoZeroSurplusConsumer(sku, consumerSku) < 0) {
                consumerSku = sku;
            }
        }
        if (Objects.nonNull(consumerSku)) {
            log.info("共用胎胚零余量选择唯一承接物料, embryoCode: {}, materialCode: {}, productStatus: {}, "
                            + "productionType: {}, 胎胚库存: {}, 候选续作物料数: {}",
                    consumerSku.getEmbryoCode(), consumerSku.getMaterialCode(), consumerSku.getProductStatus(),
                    consumerSku.getProductionType(), consumerSku.getEmbryoStock(), candidateCount);
        }
        return consumerSku;
    }

    /**
     * 比较两个共用胎胚零余量承接候选：先按排产分类优先级，再按物料编码升序。
     *
     * @param left  左候选
     * @param right 右候选
     * @return 负数表示left优先，正数表示right优先
     */
    private int compareSharedEmbryoZeroSurplusConsumer(SkuScheduleDTO left, SkuScheduleDTO right) {
        int leftPriority = this.resolveProductionTypePriority(left);
        int rightPriority = this.resolveProductionTypePriority(right);
        if (leftPriority != rightPriority) {
            return Integer.compare(leftPriority, rightPriority);
        }
        String leftCode = left == null ? null : left.getMaterialCode();
        String rightCode = right == null ? null : right.getMaterialCode();
        if (Objects.isNull(leftCode) && Objects.isNull(rightCode)) {
            return 0;
        }
        if (Objects.isNull(leftCode)) {
            return 1;
        }
        if (Objects.isNull(rightCode)) {
            return -1;
        }
        return leftCode.compareTo(rightCode);
    }

    /**
     * 解析排产分类承接优先级：主销(01)最高，常规(02)次之，其余最低。
     *
     * @param sku SKU排程DTO
     * @return 优先级序号，越小越优先
     */
    private int resolveProductionTypePriority(SkuScheduleDTO sku) {
        String productionType = Objects.isNull(sku) ? null : sku.getProductionType();
        if (StringUtils.equals(MAIN_SALE_PRODUCTION_TYPE, productionType)) {
            return 0;
        }
        if (StringUtils.equals(REGULAR_PRODUCTION_TYPE, productionType)) {
            return 1;
        }
        return 2;
    }

    /**
     * 写入共用胎胚零余量未排结果。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     */
    private void addSharedEmbryoZeroSurplusUnscheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        String detail = new StringBuilder(256)
                .append("materialCode=").append(sku.getMaterialCode())
                .append(", embryoCode=").append(sku.getEmbryoCode())
                .append(", originalSharedSkuCount=").append(resolveOriginalSharedEmbryoSkuCount(context, sku))
                .append(", activeSharedSkuCount=").append(resolveActiveEmbryoSkuCount(context, sku))
                .append(", surplusQty=").append(sku.getSurplusQty())
                .append(", embryoStock=").append(sku.getEmbryoStock())
                .toString();
        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, 0,
                UnscheduledReasonEnum.SHARED_EMBRYO_ALLOCATION_BLOCKED,
                SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON, detail);
        this.appendOrReplaceUnscheduledResult(context, sku, unscheduled);
        log.info("共用胎胚零余量SKU写入未排, materialCode: {}, embryoCode: {}, "
                        + "原始共用SKU数: {}, 有效共用SKU数: {}, 是否动态共用: {}, "
                        + "余量: {}, 胎胚库存: {}, 目标量: {}, 未排原因: {}",
                sku.getMaterialCode(), sku.getEmbryoCode(),
                resolveOriginalSharedEmbryoSkuCount(context, sku),
                resolveActiveEmbryoSkuCount(context, sku),
                getTargetScheduleQtyResolver().isSharedEmbryoInWindow(context, sku),
                sku.getSurplusQty(), sku.getEmbryoStock(), 0,
                SHARED_EMBRYO_ZERO_SURPLUS_UNSCHEDULED_REASON);
    }

    /**
     * 收集结构分组中仍可进入排产的SKU。
     *
     * @param context 排程上下文
     * @return 剩余SKU列表
     */
    private List<SkuScheduleDTO> collectStructureSkus(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getStructureSkuMap())) {
            return new ArrayList<>(0);
        }
        List<SkuScheduleDTO> remainingSkuList = new ArrayList<>(16);
        for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
            if (!CollectionUtils.isEmpty(skuList)) {
                remainingSkuList.addAll(skuList);
            }
        }
        return remainingSkuList;
    }

    /**
     * 记录共用胎胚剔除后的动态归一化结果。
     *
     * @param context           排程上下文
     * @param affectedEmbryoSet 发生剔除的胎胚集合
     */
    private void logNormalizedEmbryoGroups(LhScheduleContext context, Set<String> affectedEmbryoSet) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(affectedEmbryoSet)) {
            return;
        }
        for (String embryoCode : affectedEmbryoSet) {
            List<String> remainingSkuList = context.getActiveEmbryoSkuMap().get(embryoCode);
            int remainingCount = CollectionUtils.isEmpty(remainingSkuList) ? 0 : remainingSkuList.size();
            log.info("共用胎胚零余量剔除后动态归一化, embryoCode: {}, 剩余SKU: {}, 剩余SKU数: {}, 是否动态转单胎胚: {}",
                    embryoCode, CollectionUtils.isEmpty(remainingSkuList) ? new ArrayList<String>(0) : remainingSkuList,
                    remainingCount, remainingCount == 1);
        }
    }

    /**
     * 将共用胎胚剔除后只剩一个可排SKU的胎胚组动态转为单胎胚收尾。
     * <p>该场景必须复用单胎胚收尾目标量口径：MAX(硫化余量, 胎胚库存)，
     * 同时由目标量解析器同步日计划账本，避免后续 S4.4/S4.5 回裁为原窗口量。</p>
     *
     * @param context           排程上下文
     * @param affectedEmbryoSet 发生剔除的胎胚集合
     * @param remainingSkuList  剩余可排SKU
     */
    private void normalizeDynamicSingleEmbryoEndingSkus(LhScheduleContext context,
                                                        Set<String> affectedEmbryoSet,
                                                        List<SkuScheduleDTO> remainingSkuList) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(affectedEmbryoSet)
                || CollectionUtils.isEmpty(remainingSkuList)) {
            return;
        }
        Map<String, SkuScheduleDTO> remainingSkuMap = new LinkedHashMap<>(remainingSkuList.size());
        for (SkuScheduleDTO sku : remainingSkuList) {
            if (Objects.nonNull(sku) && StringUtils.isNotEmpty(sku.getMaterialCode())) {
                String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                        sku.getMaterialCode(), sku.getProductStatus());
                remainingSkuMap.put(skuKey, sku);
            }
        }
        for (String embryoCode : affectedEmbryoSet) {
            List<String> activeSkuList = context.getActiveEmbryoSkuMap().get(embryoCode);
            if (CollectionUtils.isEmpty(activeSkuList) || activeSkuList.size() != 1) {
                continue;
            }
            SkuScheduleDTO remainingSku = remainingSkuMap.get(activeSkuList.get(0));
            if (Objects.isNull(remainingSku)) {
                continue;
            }
            remainingSku.setSkuTag(SkuTagEnum.ENDING.getCode());
            remainingSku.setEndingDaysRemaining(1);
            context.getDynamicSingleEmbryoEndingMaterialSet().add(remainingSku.getMaterialCode());
            int beforeTargetQty = remainingSku.resolveTargetScheduleQty();
            int targetQty = getTargetScheduleQtyResolver().upsizeEndingTargetQty(context, remainingSku);
            log.info("共用胎胚剔除后动态转单胎胚收尾, materialCode: {}, embryoCode: {}, "
                            + "原目标量: {}, 动态目标量: {}, 余量: {}, 胎胚库存: {}",
                    remainingSku.getMaterialCode(), remainingSku.getEmbryoCode(),
                    beforeTargetQty, targetQty, remainingSku.getSurplusQty(), remainingSku.getEmbryoStock());
        }
    }

    /**
     * 统计同胎胚原始SKU数量。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     * @return 同胎胚SKU数量
     */
    private int resolveOriginalSharedEmbryoSkuCount(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())) {
            return 0;
        }
        Set<String> skuKeySet = new HashSet<>(8);
        for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
            if (CollectionUtils.isEmpty(skuList)) {
                continue;
            }
            for (SkuScheduleDTO candidateSku : skuList) {
                if (Objects.nonNull(candidateSku)
                        && StringUtils.equals(sku.getEmbryoCode(), candidateSku.getEmbryoCode())
                        && StringUtils.isNotEmpty(candidateSku.getMaterialCode())) {
                    skuKeySet.add(MonthPlanDateResolver.buildMaterialStatusKey(
                            candidateSku.getMaterialCode(), candidateSku.getProductStatus()));
                }
            }
        }
        return skuKeySet.size();
    }

    /**
     * 统计当前胎胚有效SKU数量。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     * @return 有效SKU数量
     */
    private int resolveActiveEmbryoSkuCount(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getEmbryoCode())
                || CollectionUtils.isEmpty(context.getActiveEmbryoSkuMap())) {
            return 0;
        }
        List<String> activeSkuList = context.getActiveEmbryoSkuMap().get(sku.getEmbryoCode());
        return CollectionUtils.isEmpty(activeSkuList) ? 0 : activeSkuList.size();
    }

    /**
     * 计算指定月计划记录的硫化余量（只读计算，不修改上下文）。
     * <p>供基础数据初始化阶段以胎胚维度合并余量使用，口径与排程阶段 {@link #calculateLhSurplusQty} 完全一致。</p>
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @return 硫化余量（Max(月度计划总量 - 已完成量 + 有效上月超欠产量, 0)）
     */
    public int calculatePlanSurplusQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        SurplusCalculation surplusCalculation = calculateLhSurplusQty(context, plan);
        if (null == surplusCalculation) {
            return BigDecimal.ZERO.intValue();
        }
        return surplusCalculation.getSurplusQty();
    }

    /**
     * 计算指定月计划记录的硫化余量与合格产量（只读计算，不修改上下文）。
     * <p>与排程阶段 {@link #calculateLhSurplusQty} 完全同一口径，供日排产进度报表等只读场景复用：
     * 余量=Max(月度计划总量-已完成量±有效上月超欠产,0)，合格产量=硫化余量计算使用的已完成量。</p>
     *
     * @param context 排程上下文（需已加载月计划、完成量、日计划调整等余量相关基础数据）
     * @param plan    月生产计划记录（应传「生产月」所在月份的定稿行，与排程落库口径一致）
     * @return 余量计算结果；计算异常返回null
     */
    public LhSkuSurplusVO resolveSurplusAndFinishedQty(LhScheduleContext context,
                                                       FactoryMonthPlanProductionFinalResult plan) {
        SurplusCalculation surplusCalculation = calculateLhSurplusQty(context, plan);
        if (null == surplusCalculation) {
            return null;
        }
        LhSkuSurplusVO surplusVO = new LhSkuSurplusVO();
        surplusVO.setSurplusQty(surplusCalculation.getSurplusQty());
        surplusVO.setFinishedQty(surplusCalculation.getActualFinishedQty());
        surplusVO.setMonthPlanTotal(surplusCalculation.getMonthPlanTotal());
        surplusVO.setOverdueSurplusFlag(surplusCalculation.isOverdueSurplusFlag());
        return surplusVO;
    }

    /**
     * 使用原余量数据计算四十天计划余量，并传入本轮匹配的窗口外首个正计划量日期。
     * <p>日期非空时沿用计算器已有的后段分支；无匹配保持原前后段判断。
     * 原计划范围、完成量和调整量均不因日期接入而改写。</p>
     *
     * @param context 已加载月计划、余量数据及提前日期索引的排程上下文
     * @param plan 当前物料与产品状态的月计划
     * @return 硫化余量、完成量及前后段标识
     */
    private SurplusCalculation calculateLhSurplusQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        List<Date> allProductionDate = Lists.newArrayList(context.getAllProductionDateInfo());
        LhSkuSurplusDataInfo lhSkuSurplusDataInfo = context.getLhSkuSurplusDataInfo();
        //20260829+ 排产周期中间间断间隔限制
        Integer extendDays = null;
        Integer skuMaxDiscontinueDays = null;
        LhScheduleConfig scheduleConfig = context.getScheduleConfig();
        if (null != scheduleConfig) {
            extendDays = scheduleConfig.getEarlyProductionDaysThreshold();
            skuMaxDiscontinueDays = scheduleConfig.getSkuMaxDiscontinueDays();
        }
        Integer actualFinishedQty = lhSkuSurplusDataInfo.getFinishQty(plan);
        Integer nightFinishQty = lhSkuSurplusDataInfo.getNightFinishQty(plan);
        LhSkuSurplusControlParam productionDateInfo = new LhSkuSurplusControlParam(lhSkuSurplusDataInfo.getPlanStartDate(), false, allProductionDate, extendDays, skuMaxDiscontinueDays);
        LocalDate firstPlanDate = context.getEarlyProductionFirstPlanDateMap().get(
                MonthPlanDateResolver.buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus()));
        Date firstDateByBefore = Objects.isNull(firstPlanDate)
                ? null : MonthPlanSurplusCalculator.getDate(firstPlanDate);
        // 命中窗口外正计划时沿用计算器已有的后段分支，不改写原余量计划、完成量或调整量。
        LhSurplusSkuInfo calculateSkuInfo = new LhSurplusSkuInfo(plan, firstDateByBefore,
                lhSkuSurplusDataInfo.getAllMonthPlanList(), Collections.emptyMap(), actualFinishedQty,
                lhSkuSurplusDataInfo.getAllLhDayPlanAdjustList());
        LhSurplusResultVo lhSurplusResult = LhSkuSurplusCalculator.getSurplusInfo(productionDateInfo, calculateSkuInfo);
        //月计划量 当前计划量 总计划量 余量
        int totalPlanQty = lhSurplusResult.getPlanQty();
        int monthPlanTotalQty = lhSurplusResult.getSumPlanQty();
        int remainingDemandQty = lhSurplusResult.getSurplusQty();
        log.info("40天月计划硫化余量计算完成, materialCode: {}, monthPlanQty: {}, monthFinishedAndScheDayQty: {}, "
                        + "scheDayFinishQty: {}, surplusQty: {}, "
                        + "monthPlanTotalQty: {}, 欠产余量标识: {}, productStatus: {}, firstDateByBefore: {}",
                plan.getMaterialCode(), totalPlanQty, actualFinishedQty, nightFinishQty,
                remainingDemandQty, monthPlanTotalQty, lhSurplusResult.isOverdueSurplusFlag(),
                plan.getProductStatus(), firstPlanDate);
        return new SurplusCalculation(remainingDemandQty, actualFinishedQty, BigDecimal.ZERO.intValue(),
                BigDecimal.ZERO.intValue(), totalPlanQty, monthPlanTotalQty, Collections.emptyMap(),
                lhSurplusResult.isOverdueSurplusFlag(), lhSurplusResult);
    }

    /**
     * 计算指定月计划记录的硫化余量及余量段（只读计算，不修改上下文）。
     *
     * <p>供基础数据阶段按胎胚维度做「断点合并」使用：{@link LhSurplusResultVo#getSegmentStart()} /
     * {@link LhSurplusResultVo#getSegmentEnd()} 与余量同源，表示该账户窗口后的连续需求段，
     * 段与段之间断开（如次月/更远的未来段）说明不是同一次连续生产。</p>
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @return 硫化余量结果（含余量段，可能为空）
     */
    public LhSurplusResultVo resolvePlanSurplusInfo(LhScheduleContext context,
                                                    FactoryMonthPlanProductionFinalResult plan) {
        SurplusCalculation surplusCalculation = this.calculateLhSurplusQty(context, plan);
        return null == surplusCalculation ? null : surplusCalculation.getSurplusInfo();
    }

    /**
     * 计算SKU的硫化余量
     * <p>
     * 硫化余量 = Max(月度计划总量 - 已完成量 - 有效上月超欠产量, 0)。
     * 不再将逐日超产量加回剩余需求，避免月累计完成量已超月计划时余量被虚增。
     * 有效上月超欠产量可正可负（写侧口径=完成量-计划量）：正值表示超产（扣减余量），
     * 负值表示欠产（增加余量）。
     * </p>
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @return 硫化余量计算结果
     */
    private SurplusCalculation calculateSurplusQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        YearMonth productionYearMonth = MonthPlanSurplusCalculator.getProductionYearAndMonth(context.getScheduleDate());
        FactoryMonthPlanProductionFinalResult findFinishedQtyInfo = BeanCopyUtils.copyBean(plan, FactoryMonthPlanProductionFinalResult.class);
        findFinishedQtyInfo.setYear(productionYearMonth.getYear());
        findFinishedQtyInfo.setMonth(productionYearMonth.getMonthValue());
        int actualFinishedQty = calculateFinishedQty(context, findFinishedQtyInfo);
        int scheDayFinishQty = resolveScheDayFinishQty(context, plan);
        //20260702+ 欠产都只看当月
        List<Date> allProductionDate = Lists.newArrayList(context.getAllProductionDateInfo());
        List<FactoryMonthPlanProductionFinalResult> allMonthPlanList = context.getLoadedMonthPlanList();
        Map<YearMonth, Integer> monthOverdueQtyMap = MonthPlanSurplusCalculator.getOverdueProduction(context.isNextMonthFinal(), allProductionDate, allMonthPlanList, plan);
        //20260830+ 余量计算新逻辑需考虑调整的库存抓取日
        LhMonthStartDayResult monthStartInfo = context.getMonthStartInfo();
        Integer startDay = monthStartInfo.getStartDay();
        //20260829+ 排产周期中间间断间隔限制
        Integer extendDays = null;
        Integer skuMaxDiscontinueDays = null;
        LhScheduleConfig scheduleConfig = context.getScheduleConfig();
        if (null != scheduleConfig) {
            extendDays = scheduleConfig.getEarlyProductionDaysThreshold();
            skuMaxDiscontinueDays = scheduleConfig.getSkuMaxDiscontinueDays();
        }
        List<LhDayPlanAdjustVo> allLhDayPlanAdjustList = context.getAllLhDayPlanAdjustList();
        LhSurplusProductionDayInfo productionDayInfo = new LhSurplusProductionDayInfo(productionYearMonth, startDay, monthStartInfo.isAddLastMonthOverdueQty(), allProductionDate, extendDays, skuMaxDiscontinueDays);
        LhSurplusSkuInfo lhSurplusSkuInfo = new LhSurplusSkuInfo(plan, null, allMonthPlanList, monthOverdueQtyMap, actualFinishedQty, allLhDayPlanAdjustList);
        LhSurplusResultVo lhSurplusResult = MonthPlanSurplusCalculator.getSurplusInfo(productionDayInfo, lhSurplusSkuInfo);
        boolean isCrossMonth = context.isCrossMonthByProductionDateInfo();
        //20260817+ 月计划量包含(硫化日计划调整量)
        int totalPlanQty = lhSurplusResult.getPlanQty();
        int remainingDemandQty = lhSurplusResult.getSurplusQty();
        remainingDemandQty = Math.max(BigDecimal.ZERO.intValue(), remainingDemandQty);
        // 保留逐日超产统计用于诊断日志，不参与余量计算
        int ignoredOverProductionQty = calculateIgnoredOverProductionQty(context, plan);
        //超欠产信息 由resolveEffectiveLastMonthOverdueQty(plan)改为直接获取
        int lastMonthOverdueQty = lhSurplusResult.getMonthOverdueQty();
        //月计划总量 20260817+ 月计划总量包含(硫化日计划调整量)
        int monthPlanTotalQty = lhSurplusResult.getSumPlanQty();
        log.info("硫化余量计算完成, materialCode: {}, monthPlanQty: {}, monthFinishedAndScheDayQty: {}, "
                        + "scheDayFinishQty: {}, lastMonthValidFlag: {}, lastMonthOverdueQty: {}, surplusQty: {}, "
                        + "crossMonth: {}, monthPlanTotalQty: {}, 欠产余量标识: {}",
                plan.getMaterialCode(), totalPlanQty, actualFinishedQty, scheDayFinishQty,
                plan.getLastMonthValidFlag(), lastMonthOverdueQty, remainingDemandQty,
                isCrossMonth, monthPlanTotalQty, lhSurplusResult.isOverdueSurplusFlag());
        return new SurplusCalculation(remainingDemandQty, actualFinishedQty, ignoredOverProductionQty,
                lastMonthOverdueQty, totalPlanQty, monthPlanTotalQty, monthOverdueQtyMap,
                lhSurplusResult.isOverdueSurplusFlag(), lhSurplusResult);
    }


    /**
     * 旧有的月计划总量计算
     *
     * @param context
     * @param plan
     * @param actualFinishedQty
     * @param lastMonthOverdueQty resolveEffectiveLastMonthOverdueQty(plan);
     * @return
     */
    private int getMonthPlanTotalQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan, int actualFinishedQty, int lastMonthOverdueQty) {
        CuringMonthPlanTotalResult monthPlanTotalResult = CuringMonthPlanTotalCalculator.calculate(
                context, plan, toLocalDate(context.getScheduleDate()), toLocalDate(context.getWindowEndDate()),
                actualFinishedQty, lastMonthOverdueQty);
        //月计划总量
        return monthPlanTotalResult.getMonthPlanTotal();
    }

    /**
     * 解析有效上月超欠产数量。
     * <p>有效上月超欠产量取自月计划原值（写侧口径=完成量-计划量）：
     * 正值表示超产（扣减余量），负值表示欠产（增加余量），仅在有效标识为1时生效。</p>
     *
     * @param plan 月生产计划记录
     * @return 有效上月超欠产数量（正=欠产，负=超产）
     */
    private int resolveEffectiveLastMonthOverdueQty(FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(plan) || !StringUtils.equals(LAST_MONTH_OVERDUE_VALID_FLAG,
                StringUtils.trimToEmpty(plan.getLastMonthValidFlag()))) {
            return 0;
        }
        return safeInt(plan.getLastMonthOverdueQty());
    }

    /**
     * 计算指定SKU的已完成量（月累计完成量 + T日晚班完成量）
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @return 已完成量
     */
    private int calculateFinishedQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        // 已完成量 = 月累计完成量（截至T-1日）+ T日排程晚班完成量（class1FinishQty）
        String materialCode = plan.getMaterialCode();
        String productStatus = plan.getProductStatus();
        if (StringUtils.isNotEmpty(materialCode)) {
            Integer monthFinishedQty = resolveMaterialMonthFinishedQty(context, plan);
            if (Objects.nonNull(monthFinishedQty)) {
                return Math.max(monthFinishedQty, 0) + resolveScheDayFinishQty(context, plan);
            }
            if (canFallbackToPreviousFinishedQty(context)) {
                Integer dayFinishedQty = context.getMaterialDayFinishedQtyMap().get(
                        buildMaterialDayKey(materialCode, productStatus, resolvePreviousScheduleDate(context)));
                if (Objects.nonNull(dayFinishedQty)) {
                    return Math.max(dayFinishedQty, 0);
                }

                int finishedQty = 0;
                for (LhScheduleResult result : context.getPreviousScheduleResultList()) {
                    if (materialCode.equals(result.getMaterialCode())
                            && StringUtils.equals(StringUtils.trimToEmpty(productStatus),
                            StringUtils.trimToEmpty(result.getProductStatus()))) {
                        finishedQty += resolveShiftFinishedQty(result, context);
                    }
                }
                return finishedQty;
            }
        }
        return 0;
    }

    /**
     * 按月计划所属年月解析月累计完成量。
     *
     * @param context 排程上下文
     * @param plan    月计划
     * @return 月累计完成量，未初始化时返回null
     */
    private Integer resolveMaterialMonthFinishedQty(LhScheduleContext context,
                                                    FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())) {
            return null;
        }
        String materialStatusKey = buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus());
        if (Objects.nonNull(plan.getYear()) && Objects.nonNull(plan.getMonth())
                && !CollectionUtils.isEmpty(context.getMaterialMonthFinishedQtyByMonthMap())) {
            String materialMonthKey = MonthPlanDateResolver.buildMaterialMonthKey(
                    materialStatusKey, plan.getYear(), plan.getMonth());
            Integer monthFinishedQty = context.getMaterialMonthFinishedQtyByMonthMap().get(materialMonthKey);
            if (Objects.nonNull(monthFinishedQty)) {
                return monthFinishedQty;
            }
        }
        return context.getMaterialMonthFinishedQtyMap().get(materialStatusKey);
    }

    /**
     * 统计本月已发生日期和 T 日晚班中的逐日超产量（仅用于诊断日志，不参与硫化余量计算）。
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @return 被忽略的超产量
     */
    private int calculateIgnoredOverProductionQty(LhScheduleContext context,
                                                  FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleDate()) || Objects.isNull(plan)) {
            return 0;
        }
        LocalDate scheduleDate = toLocalDate(context.getScheduleDate());
        LocalDate historyEndDate = scheduleDate.minusDays(1);
        LocalDate monthStartDate = scheduleDate.withDayOfMonth(MIN_DAY_OF_MONTH);
        int ignoredOverProductionQty = 0;
        if (!historyEndDate.isBefore(monthStartDate)) {
            MonthlyShortageSummary shortageSummary = calculateCurrentMonthShortageSummary(
                    context, plan, monthStartDate, historyEndDate);
            ignoredOverProductionQty += shortageSummary.getIgnoredOverProductionQty();
        }
        int currentDayPlanQty = MonthPlanDateResolver.resolveDayQty(
                context, plan.getMaterialCode(), plan.getProductStatus(), scheduleDate);
        int scheDayFinishQty = resolveScheDayFinishQty(context, plan);
        int currentDayIgnoredOverQty = Math.max(0, scheDayFinishQty - currentDayPlanQty);
        if (currentDayIgnoredOverQty > 0) {
            ignoredOverProductionQty += currentDayIgnoredOverQty;
            log.info("T日晚班超产忽略抵扣, materialCode: {}, productStatus: {}, scheduleDate: {}, dayPlanQty: {}, scheDayFinishQty: {}, ignoredOverQty: {}",
                    plan.getMaterialCode(), plan.getProductStatus(), scheduleDate, currentDayPlanQty,
                    scheDayFinishQty, currentDayIgnoredOverQty);
        }
        return ignoredOverProductionQty;
    }

    /**
     * 获取指定物料的T日排程班次完成量（class1FinishQty汇总值）。
     *
     * @param context 排程上下文
     * @param plan    计划信息
     * @return T日班次完成量，无记录时返回0
     * @
     */
    private int resolveScheDayFinishQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        String materialStatusKey = plan.getMaterialStatusKey();
        if (StringUtils.isEmpty(materialStatusKey)) {
            return 0;
        }
        Integer scheDayFinishQty = context.getMaterialScheDayFinishQtyMap().get(materialStatusKey);
        return Objects.nonNull(scheDayFinishQty) ? Math.max(scheDayFinishQty, 0) : 0;
    }

    /**
     * 仅当前一日基线与窗口T-1一致时，才允许回退使用前一日完成量/前一日排程结果。
     *
     * @param context 排程上下文
     * @return true-允许回退
     */
    private boolean canFallbackToPreviousFinishedQty(LhScheduleContext context) {
        if (Objects.isNull(context.getScheduleDate())) {
            return false;
        }
        Date previousScheduleDate = resolvePreviousScheduleDate(context);
        Date windowPreviousDate = LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(context.getScheduleDate(), -1));
        return Objects.nonNull(previousScheduleDate)
                && previousScheduleDate.equals(windowPreviousDate);
    }

    /**
     * 根据月生产计划构建SKU排程DTO
     *
     * @param context 排程上下文
     * @param plan    月生产计划记录
     * @param surplus 硫化余量
     * @return SKU排程DTO
     */
    private SkuScheduleDTO buildSkuScheduleDTO(LhScheduleContext context,
                                               FactoryMonthPlanProductionFinalResult plan,
                                               SurplusCalculation surplus) {
        FactoryMonthPlanProductionFinalResult targetMonthPlan = this.resolveTargetMonthPlan(context, plan);
        SkuScheduleDTO dto = new SkuScheduleDTO();
        dto.setMaterialCode(plan.getMaterialCode());
        dto.setMaterialDesc(plan.getMaterialDesc());
        dto.setStructureName(plan.getStructureName());
        dto.setStructureType(targetMonthPlan.getStructureType());
        dto.setEmbryoCode(plan.getEmbryoCode());
        dto.setMainMaterialDesc(plan.getMainMaterialDesc());
        dto.setSpecCode(plan.getSpecifications());
        dto.setProSize(plan.getProSize());
        dto.setPattern(plan.getPattern());
        dto.setMainPattern(plan.getMainPattern());
        dto.setBrand(plan.getBrand());

        // 计划量信息 20260713+ 含上月超欠产 surplus.getMonthPlanTotal()
        dto.setMonthPlanQty(surplus.getRealMonthPlanTotal());
        // 比例规则分母严格保留本轮目标月定稿表原始TOTAL_QTY，不叠加上月超欠产或运行态扣减。
        dto.setOriginalMonthPlanTotalQty(safeInt(targetMonthPlan.getTotalQty()));
        dto.setFinishedQty(surplus.getActualFinishedQty());
        String materialStatusKey = MonthPlanDateResolver.buildMaterialStatusKey(
                plan.getMaterialCode(), plan.getProductStatus());
        int rawCarryForwardQty = context.getCarryForwardQtyMap().getOrDefault(materialStatusKey, 0);
        int carryForwardQty = resolveEffectiveCarryForwardQty(context, plan.getMaterialCode(), rawCarryForwardQty);
        int scheDayFinishQty = resolveScheDayFinishQty(context, plan);
        int windowPlanQty = MonthPlanDateResolver.resolveWindowPlanQty(context, plan.getMaterialCode(),
                plan.getProductStatus(),
                toLocalDate(context.getScheduleDate()), toLocalDate(context.getWindowEndDate()));
        dto.setWindowPlanQty(windowPlanQty);
        // 固化排程窗口原始DAY_N汇总：收尾/胎胚库存目标量同步只抬高windowPlanQty，
        // 本字段保持月计划原始口径，供试制、量试日计划准入按原始DAY_N判断。
        dto.setOriginalWindowPlanQty(windowPlanQty);
        dto.setMonthlyHistoryShortageQty(Math.max(0, rawCarryForwardQty));
        dto.setEffectiveLastMonthOverdueQty(surplus.getLastMonthOverdueQty());
        dto.setEffectiveCarryForwardQty(Math.max(0, carryForwardQty));
        dto.setScheduleDayFinishQty(Math.max(0, scheDayFinishQty));
        dto.setFutureMonthPlanQtyAfterWindow(resolveFutureMonthPlanQtyAfterWindow(context, plan));
        dto.setNextDayPlanQtyAfterWindow(resolveNextDayPlanQtyAfterWindow(context, plan));

        // 初始化日计划额度账本：按排程窗口日期读取月计划 dayN。
        // day1/day2/day3 的业务日期由窗口 T日～目标日决定，不能按字段名固定绑定自然日。
        Map<LocalDate, SkuDailyPlanQuotaDTO> dailyPlanQuotaMap = buildDailyPlanQuotaMap(
                context, plan, dto.getMaterialCode());
        deductScheDayFinishFromDailyQuota(context, dailyPlanQuotaMap, plan);

        // 只把“本月历史欠产”叠加到首日日计划账本，不处理上月欠产和超产抵扣。
        applyCarryForwardToDailyQuota(dailyPlanQuotaMap, carryForwardQty, dto.getMaterialCode());
        dto.setDailyPlanQuotaMap(dailyPlanQuotaMap);

        // 窗口内日计划剩余量汇总（已叠加欠产传导）
        int windowRemainingPlanQty = SkuDailyPlanQuotaUtil.sumRemainingQty(dailyPlanQuotaMap);
        dto.setWindowRemainingPlanQty(windowRemainingPlanQty);

        dto.setSurplusQty(surplus.getSurplusQty());
        // 欠产余量标识：窗口内无计划量且余量来自上月欠产时为true，供未排准入规则消费
        dto.setOverdueSurplusFlag(surplus.isOverdueSurplusFlag());
        // 历史前料即使随后因零余量退出待排池，前日交替仍须读取本次初始化的原始余量。
        context.getInitialMaterialSurplusQtyMap().merge(dto.getMaterialCode(), dto.getSurplusQty(), Integer::sum);
        //20260713+ 含上月超欠产 surplus.getMonthPlanSumTotal()
        dto.setMonthPlanSumTotal(surplus.getRealMonthPlanSumTotal());
        dto.setEmbryoStock(resolveRawEmbryoStock(context, plan));
        // 待排量保持"需求口径"：使用月计划余量与胎胚库存取大。
        // 本月历史欠产已体现在首日日计划账本中，不能再次重复叠加。
        int basePendingQty = resolveBasePendingQty(surplus.getSurplusQty(), dto.getEmbryoStock());
        if (context.isStopProductionMode()) {
            // 停产收尾按"停产日含损耗计划量"和"胎胚库存"取大，优先把停锅前可收的量拉齐。
            basePendingQty = resolveStopProductionDemandQty(context, plan, dto.getEmbryoStock());
        }
        dto.setPendingQty(Math.max(0, basePendingQty));
        dto.setDailyPlanQty(targetMonthPlan.getDayVulcanizationQty() != null
                ? targetMonthPlan.getDayVulcanizationQty() : 0);

        /*
         * 目标量和实际消费账本使用“物料+产品状态”作为运行态唯一身份，并依赖施工阶段判断
         * 是否为严格目标。必须在初始化目标量与账本前完成这些字段，禁止先以空产品状态创建
         * 一份账本，再在后续排产阶段按正式状态懒加载出第二份账本。
         */
        dto.setProductStatus(targetMonthPlan.getProductStatus());
        // 零余量SKU随后可能退出待排池，历史前料下机类型仍需保留精确状态的原始数量。
        context.getInitialMaterialStatusSurplusQtyMap().merge(
                MonthPlanDateResolver.buildMaterialStatusKey(dto.getMaterialCode(), dto.getProductStatus()),
                dto.getSurplusQty(), Integer::sum);
        dto.setConstructionStage(targetMonthPlan.getConstructionStage());
        dto.setTrialDemandQty(safeInt(targetMonthPlan.getTrialQty()));
        dto.setTrial(isTrialStage(targetMonthPlan.getConstructionStage()));
        dto.setSkuTag(SkuTagEnum.NORMAL.getCode());
        // 试制与本次库存收尾在份额冻结前按严格业务目标初始化账本，避免补满班次或硫化余量反灌。
        if (StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), dto.getConstructionStage())
                || EmbryoEndingStockAdmissionPolicy.isEligible(context, dto)) {
            dto.setStrictTargetQty(true);
        }

        // 产能信息（从SKU日硫化产能Map获取）
        MdmSkuLhCapacity capacity = context.getSkuLhCapacityMap().get(plan.getMaterialCode());
        if (capacity != null) {
            // 硫化时间（秒），curingTime来自月计划，若无则用3600秒（1小时）作为默认
            int lhTimeSeconds = targetMonthPlan.getCuringTime() != null ? targetMonthPlan.getCuringTime() : 3600;
            dto.setLhTimeSeconds(lhTimeSeconds);
            dto.setShiftCapacity(capacity.getClassCapacity() != null ? capacity.getClassCapacity() : 0);
        } else {
            // 无产能数据时使用默认值
            log.warn("SKU硫化产能缺失，使用默认硫化时间继续计算, materialCode: {}, specCode: {}, structureName: {}",
                    plan.getMaterialCode(), plan.getSpecifications(), plan.getStructureName());
            dto.setLhTimeSeconds(3600);
        }

        // 填充日硫化产能
        fillDailyCapacity(dto, capacity);
        // 未排需求快照需要使用真实版本和年月，且必须早于目标量计算、清零和候选移除。
        dto.setMonthPlanVersion(targetMonthPlan.getMonthPlanVersion());
        dto.setProductionVersion(targetMonthPlan.getProductionVersion());
        dto.setMonthPlanYear(targetMonthPlan.getYear());
        dto.setMonthPlanMonth(targetMonthPlan.getMonth());
        if (StringUtils.isNotEmpty(dto.getStructureName())) {
            unscheduledResultCollector.registerMonthlyDemand(context, dto, plan);
        }
        dto.setTargetScheduleQty(getTargetScheduleQtyResolver().resolveInitialTargetQty(context, dto));
        getTargetScheduleQtyResolver().initializeProductionRemainingQty(
                context, dto, dto.resolveTargetScheduleQty(), "SKU初始化");
        appendOpenProductionShortageIfNecessary(context, dto);
        log.debug("SKU待排量计算完成, materialCode: {}, 结构: {}, 月计划: {}, 窗口计划: {}, 窗口剩余: {}, "
                        + "已完成: {}, 有效上月超欠产: {}, 忽略超产: {}, 余量: {}, 待排: {}, 目标量: {}, 班产: {}",
                dto.getMaterialCode(), dto.getStructureName(), dto.getMonthPlanQty(), dto.getWindowPlanQty(),
                dto.getWindowRemainingPlanQty(), dto.getFinishedQty(), surplus.getLastMonthOverdueQty(),
                surplus.getIgnoredOverProductionQty(), dto.getSurplusQty(), dto.getPendingQty(),
                dto.getTargetScheduleQty(), dto.getShiftCapacity());

        // 优先级信息
        dto.setSupplyChainPriority(targetMonthPlan.getProductionType());
        dto.setProductionType(targetMonthPlan.getProductionType());
        dto.setDeliveryLocked(isDeliveryLocked(context, targetMonthPlan));
        /*
         * S4.3 仍保留原有月计划首个正 dayN 的初始化口径，供 S4.4 续作 SKU 排序继续使用。
         * 仅当 SKU 最终进入 S4.5 新增排产时，NewSpecDelayDaysResolver 才会在新增最终排序前
         * 按新增排产业务场景覆盖 delayDays，避免本次需求反向改变续作分组、续作排序及其他排产规则。
         */
        dto.setDelayDays(resolveDelayDays(context, plan));
        dto.setHighPriorityPendingQty(safeInt(targetMonthPlan.getHeightProductionQty()));
        dto.setCycleProductionPendingQty(safeInt(targetMonthPlan.getCycleProductionQty()));
        dto.setMidPriorityPendingQty(safeInt(targetMonthPlan.getMidProductionQty()));
        dto.setConventionProductionPendingQty(safeInt(targetMonthPlan.getConventionProductionQty()));

        // 施工阶段已在账本初始化前写入；此处继续补齐排序和展示字段。
        dto.setBeginDay(targetMonthPlan.getBeginDay());
        // 月计划结构结束日，仅用于全量SKU排序日志展示，不参与排序与排产
        dto.setEndDay(targetMonthPlan.getEndDay());
        // 月计划模具变化信息只在 S4.5 窗口无日计划历史欠产补排时用于判断计划使用模数。
        dto.setMouldChangeInfo(targetMonthPlan.getMouldChangeInfo());
        // 正规SKU仍按月计划表原始 totalQty 标记小批量，仅供分类和排序；不得再决定单控单模/双模。
        // 这里不能再用运行态余量，否则大计划 SKU 会在后期余量变小后被误判成小批量。
        int monthPlanTotalQty = safeInt(targetMonthPlan.getTotalQty());
        boolean isSmallBatch = !dto.isTrial()
                && monthPlanTotalQty <= LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD;
        dto.setSmallBatchValidation(isSmallBatch);
        if (isSmallBatch) {
            log.info("小批量SKU判定命中, 物料编码: {}, 施工阶段: {}, 月计划totalQty: {}, 固定阈值: {}",
                    dto.getMaterialCode(), dto.getConstructionStage(),
                    monthPlanTotalQty, LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD);
        }

        // 示方书信息
        dto.setEmbryoNo(targetMonthPlan.getEmbryoNo());
        dto.setTextNo(targetMonthPlan.getTextNo());
        dto.setLhNo(targetMonthPlan.getLhNo());

        // 版本和月计划年月已在目标量计算前赋值并冻结到未排需求快照。
        // 月计划定稿表备注，供 S4.6 保存前为新增排产SKU结果追加"模具号"开头备注
        dto.setMonthPlanRemark(targetMonthPlan.getRemark());

        return dto;
    }

    /**
     * 解析结果行应使用的目标月月计划。
     * <p>SKU 归集基础计划可能来自窗口 T 日所在月，但结果行的版本、排产分类和产品状态
     * 需要对齐到 scheduleTargetDate 所属月份，避免跨月保存时串到基础计划月份。</p>
     *
     * @param context 排程上下文
     * @param plan    SKU归集基础月计划
     * @return 目标月月计划，缺失时回退基础计划
     */
    public FactoryMonthPlanProductionFinalResult resolveTargetMonthPlan(LhScheduleContext context,
                                                                        FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())
                || Objects.isNull(context.getScheduleTargetDate())) {
            return plan;
        }
        LocalDate targetDate = toLocalDate(context.getScheduleTargetDate());
        // 目标月份选择涉及提前生产 futurePlanDate，统一委托专用数量计算器保持跨月口径一致。
        return EarlyProductionQuantityCalculator.resolveTargetMonthPlan(
                context, plan, targetDate);
    }

    /**
     * 判断施工阶段是否为试制/量试。
     *
     * @param constructionStage 施工阶段
     * @return true-试制/量试
     */
    private boolean isTrialStage(String constructionStage) {
        return StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), constructionStage)
                || StringUtils.equals(ConstructionStageEnum.MASS_TRIAL.getCode(), constructionStage);
    }

    /**
     * 解析小批量验证SKU阈值。
     *
     * @param context 排程上下文
     * @return 阈值
     */
    private int resolveSmallBatchSkuThreshold(LhScheduleContext context) {
        if (Objects.nonNull(context.getScheduleConfig())) {
            return context.getScheduleConfig().getSmallBatchSkuThreshold();
        }
        return context.getParamIntValue(LhScheduleParamConstant.SMALL_BATCH_SKU_THRESHOLD,
                LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD);
    }

    /**
     * 解析SKU原始胎胚库存。
     * <p>共用胎胚是否分摊依赖收尾标注结果，不能在DTO构建阶段提前分摊。</p>
     *
     * @param context 排程上下文
     * @param plan    月计划
     * @return SKU原始胎胚库存，-1表示库存未知
     */
    private int resolveRawEmbryoStock(LhScheduleContext context,
                                      FactoryMonthPlanProductionFinalResult plan) {
        if (StringUtils.isEmpty(plan.getEmbryoCode())
                || !context.getEmbryoRealtimeStockMap().containsKey(plan.getEmbryoCode())) {
            return -1;
        }
        Integer embryoStock = context.getEmbryoRealtimeStockMap().get(plan.getEmbryoCode());
        if (Objects.isNull(embryoStock)) {
            return -1;
        }
        return embryoStock;
    }

    /**
     * 构建SKU在排程窗口内的日计划额度账本。
     * <p>按排程窗口覆盖的每个自然日，读取月计划对应 dayN 的日计划量，初始化每日额度。</p>
     * <p>依赖 {@link MonthPlanDateResolver#resolveDayQty} 按业务日期所属年月和产品状态读取 dayN 字段。</p>
     *
     * @param context      排程上下文
     * @param plan         月计划记录
     * @param materialCode 物料编码
     * @return 按日期排序的日计划额度Map，key=生产日期
     */
    private Map<LocalDate, SkuDailyPlanQuotaDTO> buildDailyPlanQuotaMap(LhScheduleContext context,
                                                                        FactoryMonthPlanProductionFinalResult plan,
                                                                        String materialCode) {
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap = new LinkedHashMap<>();
        if (Objects.isNull(context.getScheduleDate()) || Objects.isNull(context.getWindowEndDate())) {
            return quotaMap;
        }
        Date startDate = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        Date endDate = LhScheduleTimeUtil.clearTime(context.getWindowEndDate());
        if (startDate.after(endDate)) {
            return quotaMap;
        }
        // 按自然日顺序遍历窗口日期，读取月计划 DAY_n 初始化每日额度
        Calendar cursor = Calendar.getInstance();
        cursor.setTime(startDate);
        Calendar endCalendar = Calendar.getInstance();
        endCalendar.setTime(endDate);
        while (!cursor.after(endCalendar)) {
            LocalDate productionDate = cursor.getTime().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            int dayPlanQty = MonthPlanDateResolver.resolveDayQty(
                    context, materialCode, plan.getProductStatus(), productionDate);
            SkuDailyPlanQuotaDTO quota = new SkuDailyPlanQuotaDTO();
            quota.setMaterialCode(materialCode);
            quota.setProductionDate(productionDate);
            quota.setDayPlanQty(dayPlanQty);
            quota.setScheduledQty(0);
            quota.setRemainingQty(dayPlanQty);
            quota.setShiftFillOverQty(0);
            quota.setCarryLossQty(0);
            quota.setFutureBorrowQty(0);
            quota.setActualQty(0);
            quota.setCumulativeQty(0);
            quota.setFinalLossQty(0);
            quota.setCompleted(false);
            quotaMap.put(productionDate, quota);
            cursor.add(Calendar.DAY_OF_MONTH, 1);
        }
        SkuDailyPlanQuotaUtil.refreshRollingFields(quotaMap);
        log.debug("日计划额度账本初始化, materialCode: {}, 窗口日期数: {}, 总额度: {}",
                materialCode, quotaMap.size(),
                quotaMap.values().stream().mapToInt(SkuDailyPlanQuotaDTO::getDayPlanQty).sum());
        return quotaMap;
    }

    /**
     * 从日计划额度账本中扣减T日排程晚班完成量。
     * <p>T日晚班完成量已经计入月计划完成量，日计划账本也必须同步扣减，避免续作首日重复排产。</p>
     *
     * @param context           排程上下文
     * @param dailyPlanQuotaMap 日计划额度账本
     * @param plan              Sku信息
     */
    private void deductScheDayFinishFromDailyQuota(LhScheduleContext context,
                                                   Map<LocalDate, SkuDailyPlanQuotaDTO> dailyPlanQuotaMap,
                                                   FactoryMonthPlanProductionFinalResult plan) {
        String materialCode = plan.getMaterialCode();
        int scheDayFinishQty = resolveScheDayFinishQty(context, plan);
        if (scheDayFinishQty <= 0) {
            return;
        }
        int deductedQty = deductQuotaByDateOrder(dailyPlanQuotaMap, scheDayFinishQty);
        if (deductedQty > 0) {
            log.info("T日排程晚班完成量扣减日计划账本, materialCode: {}, finishQty: {}, deductedQty: {}, windowRemainingQty: {}",
                    materialCode, scheDayFinishQty, deductedQty, SkuDailyPlanQuotaUtil.sumRemainingQty(dailyPlanQuotaMap));
        }
        if (deductedQty < scheDayFinishQty) {
            log.debug("T日排程晚班完成量超出窗口日计划额度, materialCode: {}, finishQty: {}, deductedQty: {}, overflowQty: {}",
                    materialCode, scheDayFinishQty, deductedQty, scheDayFinishQty - deductedQty);
        }
    }

    /**
     * 将本月历史欠产写入首日日计划额度账本。
     * <p>只处理当前排程月份内、早于 T 日的历史欠产；上月欠产和超产都不参与当前窗口。</p>
     *
     * @param dailyPlanQuotaMap 日计划额度账本
     * @param carryForwardQty   本月历史欠产量
     * @param materialCode      物料编码
     */
    private void applyCarryForwardToDailyQuota(Map<LocalDate, SkuDailyPlanQuotaDTO> dailyPlanQuotaMap,
                                               int carryForwardQty,
                                               String materialCode) {
        if (carryForwardQty <= 0 || CollectionUtils.isEmpty(dailyPlanQuotaMap)) {
            return;
        }
        SkuDailyPlanQuotaDTO firstDayQuota = dailyPlanQuotaMap.values().iterator().next();
        firstDayQuota.setRemainingQty(firstDayQuota.getRemainingQty() + carryForwardQty);
        SkuDailyPlanQuotaUtil.refreshRollingFields(dailyPlanQuotaMap);
        log.info("本月历史欠产追加到首日日计划账本, materialCode: {}, historyShortageQty: {}, firstDate: {}, windowRemainingQty: {}",
                materialCode, carryForwardQty, firstDayQuota.getProductionDate(),
                SkuDailyPlanQuotaUtil.sumRemainingQty(dailyPlanQuotaMap));
    }

    /**
     * 解析当前窗口实际生效的本月历史欠产量。
     * <p>只允许正向欠产进入当前窗口；超产和上月欠产已经在归集阶段被过滤。</p>
     *
     * @param context            排程上下文
     * @param materialCode       物料编码
     * @param rawCarryForwardQty 原始本月历史欠产量
     * @return 生效净值
     */
    private int resolveEffectiveCarryForwardQty(LhScheduleContext context,
                                                String materialCode,
                                                int rawCarryForwardQty) {
        int positiveCarryForwardQty = Math.max(0, rawCarryForwardQty);
        if (positiveCarryForwardQty == 0 || isCarryForwardQtyEnabled(context)) {
            return positiveCarryForwardQty;
        }
        log.debug("本月历史欠产追加开关关闭，净值不进入当前窗口需求, materialCode: {}, carryForwardQty: {}",
                materialCode, positiveCarryForwardQty);
        return 0;
    }

    /**
     * 判断是否启用本月历史欠产追加。
     *
     * @param context 排程上下文
     * @return true-启用；false-关闭
     */
    private boolean isCarryForwardQtyEnabled(LhScheduleContext context) {
        if (Objects.nonNull(context) && Objects.nonNull(context.getScheduleConfig())) {
            return context.getScheduleConfig().isCarryForwardQtyEnabled();
        }
        return context.getParamIntValue(LhScheduleParamConstant.ENABLE_CARRY_FORWARD_QTY,
                LhScheduleConstant.ENABLE_CARRY_FORWARD_QTY) == 1;
    }

    /**
     * 按日期顺序扣减日计划额度。
     *
     * @param dailyPlanQuotaMap 日计划额度账本
     * @param qty               待扣减数量
     * @return 实际扣减数量
     */
    private int deductQuotaByDateOrder(Map<LocalDate, SkuDailyPlanQuotaDTO> dailyPlanQuotaMap, int qty) {
        if (qty <= 0 || CollectionUtils.isEmpty(dailyPlanQuotaMap)) {
            return 0;
        }
        int remainingToDeduct = qty;
        int deductedQty = 0;
        for (SkuDailyPlanQuotaDTO quota : dailyPlanQuotaMap.values()) {
            if (remainingToDeduct <= 0) {
                break;
            }
            if (Objects.isNull(quota)) {
                continue;
            }
            int deduction = Math.min(Math.max(0, quota.getRemainingQty()), remainingToDeduct);
            quota.setScheduledQty(quota.getScheduledQty() + deduction);
            quota.setRemainingQty(Math.max(0, quota.getRemainingQty() - deduction));
            deductedQty += deduction;
            remainingToDeduct -= deduction;
        }
        SkuDailyPlanQuotaUtil.refreshRollingFields(dailyPlanQuotaMap);
        return deductedQty;
    }

    /**
     * 解析停产收尾需求量。
     *
     * @param context     排程上下文
     * @param plan        月计划
     * @param embryoStock 胎胚库存
     * @return 停产收尾需求量
     */
    private int resolveStopProductionDemandQty(LhScheduleContext context,
                                               FactoryMonthPlanProductionFinalResult plan,
                                               int embryoStock) {
        int stopDayPlanQty = resolveStopDayPlanQty(context, plan);
        int lossIncludedStopDayPlanQty = resolveLossIncludedStopDayPlanQty(plan, stopDayPlanQty);
        int demandQty = Math.max(lossIncludedStopDayPlanQty, Math.max(0, embryoStock));
        log.info("停产收尾需求量计算完成, materialCode={}, stopDayPlanQty={}, lossIncludedStopDayPlanQty={}, embryoStock={}, demandQty={}",
                plan.getMaterialCode(), stopDayPlanQty, lossIncludedStopDayPlanQty, embryoStock, demandQty);
        return demandQty;
    }

    /**
     * 解析常规待排需求量。
     * <p>待排需求 = Max(月计划余量, 0) 与胎胚库存取大。</p>
     *
     * @param surplusQty  月计划余量
     * @param embryoStock 胎胚库存
     * @return 待排需求量
     */
    private int resolveBasePendingQty(int surplusQty,
                                      int embryoStock) {
        int surplusDemandQty = Math.max(0, surplusQty);
        int effectiveEmbryoStock = Math.max(0, embryoStock);
        return Math.max(surplusDemandQty, effectiveEmbryoStock);
    }

    /**
     * 解析停产日月计划量。
     *
     * @param context 排程上下文
     * @param plan    月计划
     * @return 停产日计划量
     */
    private int resolveStopDayPlanQty(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context.getCuringStopPotTime())) {
            return 0;
        }
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(context.getCuringStopPotTime());
        LocalDate stopDate = calendar.getTime().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        FactoryMonthPlanProductionFinalResult stopDatePlan =
                MonthPlanDateResolver.resolvePlan(context, plan.getMaterialCode(), plan.getProductStatus(), stopDate);
        if (Objects.nonNull(stopDatePlan)) {
            return Math.max(0, MonthPlanDayQtyUtil.resolveDayQty(stopDatePlan, stopDate.getDayOfMonth()));
        }
        return Math.max(0, MonthPlanDayQtyUtil.resolveDayQty(plan, stopDate.getDayOfMonth()));
    }

    /**
     * 汇总排程窗口结束后的后续月计划日量。
     * <p>仅扫描当前已加载月计划覆盖的自然月，避免把未加载月份误判为 0 计划。</p>
     * <p>仅用于 S4.5 新增排产区分“本月整体收尾”和“当前窗口仅补欠产”，不参与 S4.4 续作。</p>
     *
     * @param context 排程上下文
     * @param plan    月计划记录
     * @return 窗口结束后到已加载覆盖末日的后续日计划汇总
     */
    private int resolveFutureMonthPlanQtyAfterWindow(LhScheduleContext context,
                                                     FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(plan)
                || Objects.isNull(context.getScheduleDate()) || Objects.isNull(context.getWindowEndDate())) {
            return 0;
        }
        LocalDate targetDate = toLocalDate(context.getWindowEndDate());
        LocalDate cursor = targetDate.plusDays(1);
        LocalDate scanEndDate = resolveFuturePlanScanEndDate(context, plan.getMaterialCode(), plan.getProductStatus(),
                targetDate.plusMonths(1).withDayOfMonth(targetDate.plusMonths(1).lengthOfMonth()));
        if (cursor.isAfter(scanEndDate)) {
            return 0;
        }
        int futurePlanQty = 0;
        while (!cursor.isAfter(scanEndDate)) {
            futurePlanQty += MonthPlanDateResolver.resolveDayQty(
                    context, plan.getMaterialCode(), plan.getProductStatus(), cursor);
            cursor = cursor.plusDays(1);
        }
        return Math.max(0, futurePlanQty);
    }

    /**
     * 解析后续计划扫描上界。
     * <p>优先以当前已加载月计划的最晚自然月月末为上界，避免读取未加载月份时把真实未来计划误判为 0。</p>
     *
     * @param context        排程上下文
     * @param materialCode   物料编码
     * @param productStatus  产品状态
     * @param defaultEndDate 默认扫描上界
     * @return 实际扫描上界
     */
    private LocalDate resolveFuturePlanScanEndDate(LhScheduleContext context,
                                                   String materialCode,
                                                   String productStatus,
                                                   LocalDate defaultEndDate) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode) || Objects.isNull(defaultEndDate)) {
            return defaultEndDate;
        }
        List<FactoryMonthPlanProductionFinalResult> loadedPlanList = context.getLoadedMonthPlanList();
        if (CollectionUtils.isEmpty(loadedPlanList)) {
            loadedPlanList = context.getMonthPlanList();
        }
        String trimmedProductStatus = StringUtils.trimToEmpty(productStatus);
        LocalDate loadedCoverageEndDate = null;
        for (FactoryMonthPlanProductionFinalResult loadedPlan : loadedPlanList) {
            if (Objects.isNull(loadedPlan) || !StringUtils.equals(materialCode, loadedPlan.getMaterialCode())) {
                continue;
            }
            boolean productStatusMatched = StringUtils.isEmpty(trimmedProductStatus)
                    || StringUtils.equals(trimmedProductStatus, StringUtils.trimToEmpty(loadedPlan.getProductStatus()));
            if (!productStatusMatched
                    || Objects.isNull(loadedPlan.getYear())
                    || Objects.isNull(loadedPlan.getMonth())) {
                continue;
            }
            LocalDate monthStartDate = LocalDate.of(loadedPlan.getYear(), loadedPlan.getMonth(), 1);
            LocalDate monthEndDate = monthStartDate.withDayOfMonth(monthStartDate.lengthOfMonth());
            if (Objects.isNull(loadedCoverageEndDate) || monthEndDate.isAfter(loadedCoverageEndDate)) {
                loadedCoverageEndDate = monthEndDate;
            }
        }
        if (Objects.isNull(loadedCoverageEndDate)) {
            return defaultEndDate;
        }
        return loadedCoverageEndDate.isBefore(defaultEndDate) ? loadedCoverageEndDate : defaultEndDate;
    }

    /**
     * 解析排程窗口结束后第一天的月计划日量。
     * <p>用于新增排产欠产未超阈值时的 T+2 后看 T+3 判断；
     * 只作为增机台和窗口内满班保留依据，不写入 T～T+2 日计划扣账账本。</p>
     *
     * @param context 排程上下文
     * @param plan    月计划记录
     * @return 窗口后第一天日计划量
     */
    private int resolveNextDayPlanQtyAfterWindow(LhScheduleContext context,
                                                 FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(plan)
                || Objects.isNull(context.getScheduleDate()) || Objects.isNull(context.getWindowEndDate())) {
            return 0;
        }
        LocalDate targetDate = toLocalDate(context.getWindowEndDate());
        LocalDate nextDate = targetDate.plusDays(1);
        return MonthPlanDateResolver.resolveDayQty(
                context, plan.getMaterialCode(), plan.getProductStatus(), nextDate);
    }

    /**
     * 按月计划含损耗需求折算停产日计划量。
     *
     * @param plan           月计划
     * @param stopDayPlanQty 停产日计划量
     * @return 含损耗停产日计划量
     */
    private int resolveLossIncludedStopDayPlanQty(FactoryMonthPlanProductionFinalResult plan, int stopDayPlanQty) {
        if (stopDayPlanQty <= 0
                || Objects.isNull(plan.getFactProdReqQty())
                || Objects.isNull(plan.getTotalQty())
                || plan.getTotalQty() <= 0
                || plan.getFactProdReqQty() <= plan.getTotalQty()) {
            return Math.max(stopDayPlanQty, 0);
        }
        return BigDecimal.valueOf(stopDayPlanQty)
                .multiply(BigDecimal.valueOf(plan.getFactProdReqQty()))
                .divide(BigDecimal.valueOf(plan.getTotalQty()), 0, RoundingMode.UP)
                .intValue();
    }

    /**
     * 达到开产欠产阈值时写入现有未排结果链路。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     * @return void
     */
    private void appendOpenProductionShortageIfNecessary(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!context.isOpenProductionMode() || Objects.isNull(sku)) {
            return;
        }
        int pendingQty = Math.max(0, sku.getPendingQty());
        int targetQty = Math.max(0, sku.resolveTargetScheduleQty());
        int shortageQty = pendingQty - targetQty;
        if (pendingQty <= 0 || shortageQty <= 0) {
            return;
        }
        BigDecimal shortageRate = BigDecimal.valueOf(shortageQty)
                .divide(BigDecimal.valueOf(pendingQty), RATE_DISPLAY_SCALE, RoundingMode.HALF_UP);
        BigDecimal thresholdRate = Objects.nonNull(context.getOpenProductionShortageThresholdRate())
                ? context.getOpenProductionShortageThresholdRate() : LhScheduleConstant.OPEN_PRODUCTION_SHORTAGE_THRESHOLD_RATE;
        if (shortageRate.compareTo(thresholdRate) < 0) {
            return;
        }
        String reason = String.format(OPEN_PRODUCTION_SHORTAGE_REASON_TEMPLATE,
                sku.getMaterialCode(), pendingQty, targetQty, shortageQty,
                shortageRate.stripTrailingZeros().toPlainString(),
                thresholdRate.stripTrailingZeros().toPlainString());
        log.warn(reason);

        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, shortageQty,
                UnscheduledReasonEnum.OPEN_PRODUCTION_CONTROL_SHORTAGE,
                reason, reason);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 追加"无计划量不排产"的未排结果。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     */
    private void addNoPlanUnscheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        String reason = resolveNoPlanUnscheduledReason(sku);
        log.warn(reason);

        UnscheduledReasonEnum reasonCode = isZeroSurplusAndEmbryoStockSku(sku)
                ? UnscheduledReasonEnum.ZERO_SURPLUS_AND_EMBRYO
                : UnscheduledReasonEnum.NO_ORIGINAL_TARGET;
        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, 0, reasonCode, reason, reason);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 解析无目标量场景的未排原因。
     *
     * @param sku SKU排程DTO
     * @return 未排原因
     */
    private String resolveNoPlanUnscheduledReason(SkuScheduleDTO sku) {
        if (isZeroSurplusAndEmbryoStockSku(sku)) {
            return String.format(ZERO_SURPLUS_AND_EMBRYO_REASON_TEMPLATE, sku.getMaterialCode());
        }
        return String.format(NO_PLAN_QTY_REASON_TEMPLATE, sku.getMaterialCode());
    }

    /**
     * 判断是否命中“余量为0且胎胚库存为0”的免排场景。
     *
     * @param sku SKU排程DTO
     * @return true-命中，false-未命中
     */
    private boolean isZeroSurplusAndEmbryoStockSku(SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return false;
        }
        return sku.getSurplusQty() <= 0 && sku.getEmbryoStock() <= 0;
    }

    private int resolveShiftFinishedQty(LhScheduleResult result, LhScheduleContext context) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (CollectionUtils.isEmpty(shifts)) {
            shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        }
        int finishedQty = 0;
        for (LhShiftConfigVO shift : shifts) {
            finishedQty += safeInt(ShiftFieldUtil.getShiftFinishQty(result, shift.getShiftIndex()));
        }
        return finishedQty;
    }

    /**
     * 获取指定日期的物料日完成量（按"物料+产品状态+日期"聚合）。
     *
     * @param context    排程上下文
     * @param plan       月计划
     * @param finishDate 完成日期
     * @return 日完成量
     */
    private int resolveMaterialDayFinishedQty(LhScheduleContext context,
                                              FactoryMonthPlanProductionFinalResult plan,
                                              Date finishDate) {
        if (Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode()) || Objects.isNull(finishDate)) {
            return 0;
        }
        String key = buildMaterialDayKey(plan.getMaterialCode(), plan.getProductStatus(), finishDate);
        Integer dayFinishedQty = context.getMaterialDayFinishedQtyMap().get(key);
        return Objects.nonNull(dayFinishedQty) ? Math.max(dayFinishedQty, 0) : 0;
    }

    /**
     * 统计当前排程月份内、且早于 T 日的历史欠产摘要。
     *
     * @param context        排程上下文
     * @param plan           月计划
     * @param monthStartDate 当前排程月份起始日
     * @param historyEndDate 历史统计截止日（T-1）
     * @return 历史欠产摘要
     */
    private MonthlyShortageSummary calculateCurrentMonthShortageSummary(LhScheduleContext context,
                                                                        FactoryMonthPlanProductionFinalResult plan,
                                                                        LocalDate monthStartDate,
                                                                        LocalDate historyEndDate) {
        if (Objects.isNull(context) || Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())
                || Objects.isNull(monthStartDate) || Objects.isNull(historyEndDate)
                || historyEndDate.isBefore(monthStartDate)) {
            return MonthlyShortageSummary.empty();
        }
        int shortageQty = 0;
        int ignoredOverProductionQty = 0;
        StringBuilder detailBuilder = new StringBuilder(128);
        LocalDate cursor = monthStartDate;
        while (!cursor.isAfter(historyEndDate)) {
            int dayPlanQty = MonthPlanDateResolver.resolveDayQty(
                    context, plan.getMaterialCode(), plan.getProductStatus(), cursor);
            int finishedQty = resolveMonthDailyFinishedQty(context, plan, cursor);
            int dayShortageQty = Math.max(dayPlanQty - finishedQty, 0);
            int dayIgnoredOverQty = Math.max(finishedQty - dayPlanQty, 0);
            shortageQty += dayShortageQty;
            ignoredOverProductionQty += dayIgnoredOverQty;
            if (detailBuilder.length() > 0) {
                detailBuilder.append("; ");
            }
            detailBuilder.append(cursor)
                    .append("[计划=").append(dayPlanQty)
                    .append(", 完成=").append(finishedQty)
                    .append(", 欠产=").append(dayShortageQty)
                    .append(", 忽略超产=").append(dayIgnoredOverQty)
                    .append("]");
            cursor = cursor.plusDays(1);
        }
        log.info("本月历史欠产统计, materialCode: {}, productStatus: {}, scheduleMonth: {}, historyRange: {}~{}, shortageQty: {}, ignoredOverProductionQty: {}, detail: {}",
                plan.getMaterialCode(), plan.getProductStatus(), monthStartDate.getMonthValue(), monthStartDate, historyEndDate,
                shortageQty, ignoredOverProductionQty, detailBuilder.toString());
        return new MonthlyShortageSummary(shortageQty, ignoredOverProductionQty);
    }

    /**
     * 记录被忽略的上月欠产边界，便于核对月初不跨月追补。
     *
     * @param context        排程上下文
     * @param monthStartDate 当前排程月份起始日
     */
    private void logIgnoredPreviousMonthCarryForward(LhScheduleContext context, LocalDate monthStartDate) {
        Date previousScheduleDate = resolvePreviousScheduleDate(context);
        if (Objects.isNull(previousScheduleDate)) {
            return;
        }
        LocalDate previousDate = toLocalDate(previousScheduleDate);
        if (!previousDate.isBefore(monthStartDate)) {
            return;
        }
        log.info("上月欠产边界已忽略, factoryCode: {}, ignoredDate: {}, currentMonthStart: {}",
                context.getFactoryCode(), previousDate, monthStartDate);
    }

    /**
     * 获取当前排程月份内某个物料+产品状态在指定自然日的完成量。
     *
     * @param context        排程上下文
     * @param plan           月计划
     * @param productionDate 自然日
     * @return 日完成量
     */
    private int resolveMonthDailyFinishedQty(LhScheduleContext context,
                                             FactoryMonthPlanProductionFinalResult plan,
                                             LocalDate productionDate) {
        if (Objects.isNull(context) || Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())
                || Objects.isNull(productionDate)) {
            return 0;
        }
        Integer finishedQty = context.getMaterialMonthDailyFinishedQtyMap()
                .get(buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus()) + "_" + productionDate);
        return Objects.nonNull(finishedQty) ? Math.max(finishedQty, 0) : 0;
    }

    /**
     * 构建"物料+产品状态"聚合Key。
     *
     * @param materialCode  物料编码
     * @param productStatus 产品状态
     * @return 聚合Key
     */
    private String buildMaterialStatusKey(String materialCode, String productStatus) {
        String trimmedProductStatus = StringUtils.trimToEmpty(productStatus);
        if (StringUtils.isEmpty(trimmedProductStatus)) {
            return materialCode;
        }
        return materialCode + "_" + trimmedProductStatus;
    }

    /**
     * 构建"物料+产品状态+日期"聚合Key。
     *
     * @param materialCode  物料编码
     * @param productStatus 产品状态
     * @param date          日期
     * @return 聚合Key
     */
    private String buildMaterialDayKey(String materialCode, String productStatus, Date date) {
        return buildMaterialStatusKey(materialCode, productStatus) + "_"
                + LhScheduleTimeUtil.formatDate(LhScheduleTimeUtil.clearTime(date));
    }

    /**
     * Date 转 LocalDate。
     *
     * @param date 日期
     * @return LocalDate
     */
    private LocalDate toLocalDate(Date date) {
        return LhScheduleTimeUtil.clearTime(date).toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 解析前日排程日期。
     *
     * @param context 排程上下文
     * @return 前日日期
     */
    private Date resolvePreviousScheduleDate(LhScheduleContext context) {
        // 前日基线固定以窗口起点T日前一日为准。
        if (Objects.nonNull(context.getScheduleDate())) {
            return LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(context.getScheduleDate(), -1));
        }
        if (Objects.nonNull(context.getScheduleTargetDate())) {
            return LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(context.getScheduleTargetDate(), -1));
        }
        return LhScheduleTimeUtil.clearTime(context.getScheduleDate());
    }

    /**
     * 填充日硫化产能，供统一收尾判定策略（待排量与日产对比）使用
     *
     * @param dto      SKU排程DTO（需已设置 dailyPlanQty、shiftCapacity）
     * @param capacity SKU硫化产能主数据，可为null
     */
    private void fillDailyCapacity(SkuScheduleDTO dto, MdmSkuLhCapacity capacity) {
        int dailyCap = 0;
        if (capacity != null) {
            if (capacity.getApsCapacity() != null && capacity.getApsCapacity() > 0) {
                dailyCap = capacity.getApsCapacity();
            } else if (capacity.getStandardCapacity() != null && capacity.getStandardCapacity() > 0) {
                dailyCap = capacity.getStandardCapacity();
            }
        }
        if (dailyCap <= 0 && dto.getShiftCapacity() > 0) {
            dailyCap = dto.getShiftCapacity() * LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY;
        }
        if (dailyCap <= 0 && dto.getDailyPlanQty() > 0) {
            dailyCap = dto.getDailyPlanQty();
        }
        dto.setDailyCapacity(dailyCap);
    }

    /**
     * 判断SKU目标月是否有交期锁定。
     * <p>从月计划 IS_LOCK_SCHEDULE 字段取值：1-锁定，0-未锁定。</p>
     *
     * @param context 排程上下文
     * @param plan    目标月计划
     * @return true-有锁定交期
     */
    private boolean isDeliveryLocked(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        if (Objects.isNull(context) || Objects.isNull(plan)) {
            return false;
        }
        return StringUtils.equals("1", StringUtils.trimToEmpty(plan.getIsLockSchedule()));
    }

    /**
     * 基于月计划 day1～day31 中最早有计划量的日期计算延迟上机天数。
     * <p>
     * beginDay 取值口径：不再直接使用月计划的 beginDay 字段，而是遍历 day1～day31，
     * 取第一个计划量 > 0 的 dayN 作为 beginDay。
     * 若 day1～day31 全部为 0 或 null，则返回 null，不参与延期排序。
     * </p>
     * <p>
     * 计算公式：beginDate（year+month+beginDay构建完整日期）- T日（scheduleDate），
     * 负数表示已过开始日（延误），正数表示尚未到开始日（富余），null表示无法计算。
     * </p>
     *
     * @param context 排程上下文
     * @param plan    月生产计划
     * @return 延迟天数=最早有计划量日期距T日的天数差（beginDate - scheduleDate），无法计算时返回null
     */
    private Integer resolveDelayDays(LhScheduleContext context, FactoryMonthPlanProductionFinalResult plan) {
        if (context.getScheduleDate() == null) {
            return null;
        }
        if (plan == null) {
            return null;
        }
        // 从 day1～day31 中查找最早有计划量的日期，替代原 beginDay 字段
        int firstPlannedDay = MonthPlanDayQtyUtil.resolveFirstPlannedDay(plan);
        if (firstPlannedDay < MIN_DAY_OF_MONTH) {
            // day1～day31 全部为 0 或 null，无法确定起产日，不参与延期排序
            log.info("延期天数计算跳过, 物料: {}, 原因: day1~day31均无计划量",
                    plan.getMaterialCode());
            return null;
        }
        Integer year = plan.getYear();
        Integer month = plan.getMonth();
        if (year == null || month == null) {
            return null;
        }
        // 使用最早有计划量的日期构建起产日（清零时分秒毫秒）
        Calendar beginCal = Calendar.getInstance();
        beginCal.set(year, month - 1, firstPlannedDay, 0, 0, 0);
        beginCal.set(Calendar.MILLISECOND, 0);
        // 构建T日日期（清零时分秒毫秒）
        Calendar scheduleCal = Calendar.getInstance();
        scheduleCal.setTime(context.getScheduleDate());
        scheduleCal.set(Calendar.HOUR_OF_DAY, 0);
        scheduleCal.set(Calendar.MINUTE, 0);
        scheduleCal.set(Calendar.SECOND, 0);
        scheduleCal.set(Calendar.MILLISECOND, 0);
        // 计算天数差：beginDate - scheduleDate
        long diffMillis = beginCal.getTimeInMillis() - scheduleCal.getTimeInMillis();
        int delayDays = (int) (diffMillis / (24 * 60 * 60 * 1000));
        log.info("延期天数计算, 物料: {}, 原beginDay: {}, 最早有计划量dayN: {}, 延期天数: {}",
                plan.getMaterialCode(), plan.getBeginDay(), firstPlannedDay, delayDays);
        return delayDays;
    }

    /**
     * 标注收尾SKU
     * <p>委托收尾判定策略接口，与续作收尾判定、排序规则保持一致</p>
     *
     * @param context 排程上下文
     */
    private void markEndingSkus(LhScheduleContext context) {
        int endingCount = 0;
        for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
            for (SkuScheduleDTO sku : skuList) {
                /*
                 * 当前月 TOTAL_QTY=0 的提前生产候选尚未激活，通用余量不代表未来月余量。
                 * 此处不得据此改变候选 SKU 的收尾标签和既有排序优先级。
                 */
                if (context.isFutureOnlyEarlyProductionCandidate(sku)) {
                    continue;
                }
                if (endingJudgmentStrategy.isExpectedEnding(context, sku)) {
                    sku.setSkuTag(SkuTagEnum.ENDING.getCode());
                    int endingDays = endingJudgmentStrategy.calculateEndingDays(context, sku);
                    if (endingDays < 0) {
                        // 班产缺失无法折算班次数时，收尾日保守记为 1
                        sku.setEndingDaysRemaining(1);
                    } else {
                        sku.setEndingDaysRemaining(endingDays);
                    }
                    endingCount++;
                }
            }
        }
        log.info("收尾SKU标注完成, 收尾数量: {}", endingCount);
    }

    /**
     * 区分续作SKU和新增SKU
     * <p>
     * 续作SKU：MES在机信息显示当前正在生产的规格，直接延续<br/>
     * 新增SKU：月计划中需要上机但当前未在产的规格，需换模上机
     * </p>
     *
     * @param context 排程上下文
     */
    private void classifyContinuousAndNewSkus(LhScheduleContext context) {
        List<SkuScheduleDTO> continuousSkuList = new ArrayList<>();
        List<SkuScheduleDTO> newSpecSkuList = new ArrayList<>();
        List<SkuScheduleDTO> blockedDailyPlanSkuList = new ArrayList<SkuScheduleDTO>(8);
        List<SkuScheduleDTO> excludedLegacySkuList = new ArrayList<SkuScheduleDTO>(8);
        List<SkuScheduleDTO> blockedMountedSkuList = new ArrayList<>();
        historicalBeforeMaterialContinuationService.activate(context);
        this.assignContinuousSkus(context, continuousSkuList);
        // 保留原机来源引用，仅供准入结束后处理库存无人承接的混合余量组，不新增排产身份。
        List<SkuScheduleDTO> originalContinuousSkus = continuousSkuList.stream()
                .filter(sku -> sku.getSurplusQty() <= 0)
                .filter(sku -> !CollectionUtils.isEmpty(this.collectPositiveSurplusSkus(context, sku.getEmbryoCode())))
                .collect(java.util.stream.Collectors.toList());

        /*
         * 共用/非共用胎胚零余量门禁仅适用于续作阶段：必须使用上方已完成MES在机匹配的真实
         * 续作列表执行。剔除完成后再冻结结构最低机台数快照，保持原有“先清理无效SKU、再冻结”
         * 的调用语义，不让零余量续作污染结构机台保留规则。
         */
        Set<String> normalizeZeroSurplusEmbryoSet =
                this.pruneSharedEmbryoZeroSurplusSkus(context, continuousSkuList);
        if (Objects.nonNull(structureMinMachineRetentionService)) {
            structureMinMachineRetentionService.initializeStructureMinimumMachineConfigs(context);
        }

        /*
         * 续作识别完成后、进入S4.4续作排产前，先拦截完整判断范围无日计划量的
         * 试制、量试SKU。过滤后列表保持原顺序，后续续作机台、加减机台和数量账本不做额外分支。
         */
        filterContinuousTrialDailyPlanAdmission(context, continuousSkuList);
        /*
         * 试制/量试无计划过滤可能释放一台“同物料、不同产品状态”的MES在机机台。
         * 过滤完成后按T日统一目标机台数重新核对：目标状态存在唯一缺口、原在机状态
         * 整个窗口均无机台需求时，才允许该机台承接目标状态续作，避免转入S4.5虚假换模。
         */
        this.supplementSameMaterialStatusContinuousMachineByTarget(context, continuousSkuList);
        for (SkuScheduleDTO continuousSku : continuousSkuList) {
            /*
             * 提前生产只适用于新增排产。MES 在机匹配后最终属于续作的 SKU 即使当前月
             * TOTAL_QTY=0 且未来有计划，也必须删除候选视图，不能由新增阶段主动拉取。
             */
            context.removeEarlyProductionRuntimePlan(continuousSku);
        }
        for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
            for (SkuScheduleDTO sku : skuList) {
                if (StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), sku.getScheduleType())) {
                    continue;
                }
                // 归集只保留原机候选。正式匹配失败时恢复原未排口径，避免进入普通新增待排池。
                if (sku.isMountedSurplusContinuationOnly()) {
                    LhUnscheduledResult result =
                            PendingSkuUnscheduledRule.evaluateNoOverdueSurplusAdmission(context, sku, true);
                    unscheduledResultCollector.add(context, sku, result);
                    blockedMountedSkuList.add(sku);
                    continue;
                }
                /*
                 * 历史欠产/收尾遗留阶段下线后，正规新增SKU若窗口内及后续完整原始计划
                 * 都没有正计划量，应在进入S4.4换活字块和S4.5新增排产前直接移出待排池。
                 * 符合小余量或仅历史欠产规则的净余量按公共顺序登记舍弃，其余保持静默出队，不允许前日交替计划兜底放行。
                 */
                if (PendingSkuUnscheduledRule.shouldExcludeLegacyOnlyNewSku(context, sku)) {
                    this.recordNoPlanEndingDiscard(context, sku);
                    excludedLegacySkuList.add(sku);
                    continue;
                }
                // 无窗口日计划的历史指定试验余量单独承接，不进入普通新增或虚拟候选。
                if (previousAlternateTrialDemandService.preserve(context, sku)) {
                    continue;
                }
                /*
                 * 非续作SKU正式进入换活字块、历史交替反选和普通新增选机前，统一判断T～窗口结束日后N天
                 * 是否存在日计划量；完整范围无量时，再按后物料检查前日排程T+1交替承接关系。
                 * 该前置规则只决定是否进入后续主链，不改变当前遍历顺序、SKU排序或任何资源校验逻辑。
                 */
                LhUnscheduledResult dailyPlanUnscheduledResult =
                        PendingSkuUnscheduledRule.evaluateDailyPlanAdmission(context, sku);
                if (Objects.nonNull(dailyPlanUnscheduledResult)) {
                    /*
                     * 无日计划仍保持原逻辑，不进入续作、换活字块、真实机台新增或特殊置换。
                     * 命中SKU减量清单的SKU优先于无日计划兜底拦截：只写减量未排，
                     * 不保留S4.5.3虚拟机台候选，避免虚拟机台兜底绕过减量清单过滤。
                     * 仅试制/量试且硫化余量大于0时，额外保留对象给S4.5.3虚拟机台最终兜底；
                     * 正规SKU继续只写未排，不进入虚拟候选。
                     */
                    if (skuDecrementChecker.isDecrementHit(context, sku)) {
                        // 未排原因固定为减量清单文案，后续统一走blockedDailyPlanSkuList清理运行态
                        skuDecrementChecker.handleDecrementHit(context, sku);
                        blockedDailyPlanSkuList.add(sku);
                        log.info("SKU命中减量清单，无日计划源头拦截, 工厂: {}, 批次号: {}, 物料: {}, 产品状态: {}, "
                                        + "月计划年月: {}-{}, 未排数量: {}",
                                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(),
                                sku.getProductStatus(), sku.getMonthPlanYear(), sku.getMonthPlanMonth(),
                                Math.max(0, sku.getSurplusQty()));
                        continue;
                    }
                    if (!this.recordNoPlanEndingDiscard(context, sku)) {
                        this.preserveNoDailyPlanTrialVirtualCandidate(context, sku);
                        unscheduledResultCollector.add(context, sku, dailyPlanUnscheduledResult);
                    }
                    blockedDailyPlanSkuList.add(sku);
                    continue;
                }
                // 未命中MES在机记录的SKU按新增规格处理。
                sku.setScheduleType(ScheduleTypeEnum.NEW_SPEC.getCode());
                sku.setContinuousMachineCode(null);
                newSpecSkuList.add(sku);
            }
        }

        // 遍历完成后统一清理，避免修改正在遍历的结构SKU集合。
        for (SkuScheduleDTO blockedSku : blockedMountedSkuList) {
            cleanupBlockedSku(context, blockedSku, PendingSkuUnscheduledRule.NO_OVERDUE_SURPLUS_UNSCHEDULED_REASON);
        }
        for (SkuScheduleDTO blockedSku : blockedDailyPlanSkuList) {
            cleanupBlockedSku(context, blockedSku,
                    PendingSkuUnscheduledRule.DAILY_PLAN_ADMISSION_UNSCHEDULED_REASON);
        }
        for (SkuScheduleDTO excludedLegacySku : excludedLegacySkuList) {
            cleanupBlockedSku(context, excludedLegacySku,
                    PendingSkuUnscheduledRule.LEGACY_ONLY_EXCLUSION_REASON);
            log.info("历史欠产/收尾遗留SKU已移出新增待排池, factoryCode: {}, batchNo: {}, "
                            + "materialCode: {}, productStatus: {}, reason: {}",
                    context.getFactoryCode(), context.getBatchNo(), excludedLegacySku.getMaterialCode(),
                    excludedLegacySku.getProductStatus(),
                    PendingSkuUnscheduledRule.LEGACY_ONLY_EXCLUSION_REASON);
        }

        // 正余量来源可能全部在新增准入退出，先恢复唯一原机承接者，再统一建库存目标。
        this.restoreOrphanEmbryoStockContinuation(context, originalContinuousSkus, continuousSkuList);
        // 新增准入出队完成后再收口续作承接者，确保按胎胚库存严格排产而不是被零日计划释放。
        this.finalizeSharedEmbryoZeroSurplusGroups(context, normalizeZeroSurplusEmbryoSet);

        // 续作匹配完成后，在机物料本次不需要排程（余量为0/共用胎胚零余量/未排等）的机台，
        // 收尾时间重置为排程窗口首班开始时间，使该机台从窗口起点即可参与新增排产换模。
        resetIdleMachineEndingTimeToWindowStart(context, continuousSkuList);

        context.setContinuousSkuList(continuousSkuList);
        context.setNewSpecSkuList(newSpecSkuList);
        // 填充全量SKU排程信息复合索引，供S4.5.1置换等后置阶段精确找回产品状态对应SKU。
        for (SkuScheduleDTO sku : continuousSkuList) {
            registerAllSkuScheduleDto(context, sku);
        }
        for (SkuScheduleDTO sku : newSpecSkuList) {
            registerAllSkuScheduleDto(context, sku);
        }
        // SKU减量清单统一前置过滤：命中减量清单的SKU不进入任何排产入口，写未排并从排产集合移除
        skuDecrementChecker.filterDecrementSkus(context);
        log.info("续作/新增SKU区分完成, 续作: {}个, 新增: {}个", continuousSkuList.size(), newSpecSkuList.size());
    }

    /**
     * 实机因零库存禁排时保留试制量试虚拟候选及独立硫化需求。
     * 虚拟目标在实机零目标之外保存，历史指定来源后续冻结不得将其覆盖为0。
     *
     * @param context 本轮实机及虚拟需求上下文
     * @param sku     因无库存退出实机的来源
     */
    private void preserveNoStockTrialVirtualCandidate(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku) || sku.getSurplusQty() <= 0) {
            return;
        }
        context.registerTrialVirtualMachineCandidate(sku);
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
        context.getVirtualMachineCuringTargetQtyMap().putIfAbsent(skuKey, Math.max(0, sku.getSurplusQty()));
        log.info("零库存实机禁排保留试制量试虚拟需求, factoryCode: {}, batchNo: {}, materialCode: {}, "
                        + "productStatus: {}, surplusQty: {}, virtualTargetQty: {}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                sku.getSurplusQty(), context.getVirtualMachineCuringTargetQtyMap().get(skuKey));
    }

    /**
     * 保留无日计划但仍有硫化余量的试制/量试虚拟机台候选。
     * <p>该方法只登记S4.5.3专用快照，不修改新增列表、结构池、机台、模具、胎胚或日计划账本；
     * 调用后仍由原准入分支写未排并执行完整清理，确保其他排产阶段行为不变。</p>
     *
     * @param context 排程上下文
     * @param sku     无日计划SKU
     * @return void
     */
    private void preserveNoDailyPlanTrialVirtualCandidate(LhScheduleContext context,
                                                          SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || !PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)
                || sku.getSurplusQty() <= 0) {
            return;
        }
        context.registerTrialVirtualMachineCandidate(sku);
        log.info("无日计划试制量试保留虚拟机台兜底候选, factoryCode: {}, batchNo: {}, "
                        + "materialCode: {}, productStatus: {}, constructionStage: {}, surplusQty: {}",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(),
                sku.getProductStatus(), sku.getConstructionStage(), sku.getSurplusQty());
    }

    /**
     * 按T日统一目标机台数补足同物料、不同产品状态的续作机台。
     *
     * <p>该收口位于试制/量试无计划过滤之后，只处理仍保留有效续作需求的目标状态。
     * 同一物料存在多个状态同时缺机时保持原有后置资源竞争，不按列表顺序抢占机台。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 已完成无计划过滤的续作SKU列表
     */
    private void supplementSameMaterialStatusContinuousMachineByTarget(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList) {
        if (Objects.isNull(context) || Objects.isNull(lhDailyMouldCalcService)
                || CollectionUtils.isEmpty(continuousSkuList)
                || Objects.isNull(context.getScheduleDate())) {
            return;
        }
        LocalDate productionDate = toLocalDate(context.getScheduleDate());
        Map<String, List<SkuScheduleDTO>> retainedSkuMap = this.buildRetainedContinuousSkuMap(
                continuousSkuList);
        Set<String> assignedPhysicalMachineCodeSet = this.resolveAssignedPhysicalMachineCodeSet(
                continuousSkuList);
        Map<String, List<Map.Entry<String, LhMachineOnlineInfo>>> candidatePhysicalMachineMap =
                this.buildUnassignedOnlinePhysicalMachineMap(context, assignedPhysicalMachineCodeSet);
        for (Map.Entry<String, List<SkuScheduleDTO>> retainedEntry : retainedSkuMap.entrySet()) {
            List<SkuScheduleDTO> shortageSkuList = this.resolveUniqueTargetShortageSkuList(
                    context, continuousSkuList, retainedEntry.getValue(), productionDate);
            if (shortageSkuList.size() != 1) {
                this.logAmbiguousSameMaterialStatusTarget(
                        context, retainedEntry.getKey(), shortageSkuList, productionDate);
                continue;
            }
            SkuScheduleDTO targetSku = shortageSkuList.get(0);
            int targetMachineCount = lhDailyMouldCalcService.getRequiredMachineCount(
                    context, targetSku.getMaterialCode(), targetSku.getProductStatus(), productionDate);
            int currentMachineCount = this.countContinuousPhysicalMachine(
                    continuousSkuList, targetSku);
            int shortageMachineCount = Math.max(0, targetMachineCount - currentMachineCount);
            for (Map.Entry<String, List<Map.Entry<String, LhMachineOnlineInfo>>> candidateEntry
                    : candidatePhysicalMachineMap.entrySet()) {
                if (shortageMachineCount <= 0) {
                    break;
                }
                if (!this.isInactiveSameMaterialStatusCandidate(
                        context, targetSku, candidateEntry.getValue())) {
                    continue;
                }
                this.appendSameMaterialStatusContinuousCopies(
                        context, continuousSkuList, targetSku, candidateEntry.getValue());
                assignedPhysicalMachineCodeSet.add(candidateEntry.getKey());
                shortageMachineCount--;
                this.appendSameMaterialStatusTargetContinuationLog(
                        context, targetSku, candidateEntry.getValue(), productionDate,
                        targetMachineCount, currentMachineCount, shortageMachineCount);
                currentMachineCount++;
            }
        }
    }

    /**
     * 按物料归集仍保留的续作状态模板，同一状态只保留首个SKU对象。
     *
     * @param continuousSkuList 已过滤续作SKU列表
     * @return 物料到续作状态模板列表
     */
    private Map<String, List<SkuScheduleDTO>> buildRetainedContinuousSkuMap(
            List<SkuScheduleDTO> continuousSkuList) {
        Map<String, Map<String, SkuScheduleDTO>> retainedTemplateMap =
                new LinkedHashMap<String, Map<String, SkuScheduleDTO>>(16);
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())
                    || StringUtils.isEmpty(sku.getProductStatus())) {
                continue;
            }
            retainedTemplateMap.computeIfAbsent(
                            sku.getMaterialCode(), key -> new LinkedHashMap<String, SkuScheduleDTO>(4))
                    .putIfAbsent(StringUtils.trim(sku.getProductStatus()), sku);
        }
        Map<String, List<SkuScheduleDTO>> retainedSkuMap =
                new LinkedHashMap<String, List<SkuScheduleDTO>>(retainedTemplateMap.size());
        for (Map.Entry<String, Map<String, SkuScheduleDTO>> entry : retainedTemplateMap.entrySet()) {
            retainedSkuMap.put(entry.getKey(), new ArrayList<SkuScheduleDTO>(entry.getValue().values()));
        }
        return retainedSkuMap;
    }

    /**
     * 解析同物料在T日仍存在目标机台缺口的产品状态。
     *
     * @param context           排程上下文
     * @param continuousSkuList 当前续作SKU列表
     * @param retainedSkuList   同物料续作状态模板
     * @param productionDate    T日
     * @return 存在机台缺口的状态模板列表
     */
    private List<SkuScheduleDTO> resolveUniqueTargetShortageSkuList(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList,
            List<SkuScheduleDTO> retainedSkuList,
            LocalDate productionDate) {
        List<SkuScheduleDTO> shortageSkuList = new ArrayList<SkuScheduleDTO>(2);
        for (SkuScheduleDTO sku : retainedSkuList) {
            // 仅原机续作的模板不能作为同物料跨状态补位的目标。
            if (sku.isMountedSurplusContinuationOnly() || !lhDailyMouldCalcService.hasRequiredMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate)) {
                continue;
            }
            int targetMachineCount = lhDailyMouldCalcService.getRequiredMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate);
            if (targetMachineCount > this.countContinuousPhysicalMachine(continuousSkuList, sku)) {
                shortageSkuList.add(sku);
            }
        }
        return shortageSkuList;
    }

    /**
     * 统计指定物料和产品状态当前已识别的物理续作机台数。
     *
     * @param continuousSkuList 续作SKU列表
     * @param targetSku         目标SKU
     * @return 去重后的物理机台数
     */
    private int countContinuousPhysicalMachine(List<SkuScheduleDTO> continuousSkuList,
                                               SkuScheduleDTO targetSku) {
        Set<String> physicalMachineCodeSet = new LinkedHashSet<String>(4);
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getContinuousMachineCode())
                    || !StringUtils.equals(sku.getMaterialCode(), targetSku.getMaterialCode())
                    || !StringUtils.equals(StringUtils.trimToEmpty(sku.getProductStatus()),
                    StringUtils.trimToEmpty(targetSku.getProductStatus()))) {
                continue;
            }
            physicalMachineCodeSet.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                    sku.getContinuousMachineCode()));
        }
        return physicalMachineCodeSet.size();
    }

    /**
     * 收集尚未分配续作的MES在机物理机台。
     *
     * <p>单控L/R模式在本步骤之后才冻结，跨状态补位无法安全判断单边或整机口径，
     * 因此单控机台继续沿用既有后置选机链，不在本收口点提前接管。</p>
     *
     * @param context                        排程上下文
     * @param assignedPhysicalMachineCodeSet 已分配物理机台
     * @return 未分配物理机台到MES在机记录列表
     */
    private Map<String, List<Map.Entry<String, LhMachineOnlineInfo>>>
    buildUnassignedOnlinePhysicalMachineMap(
            LhScheduleContext context,
            Set<String> assignedPhysicalMachineCodeSet) {
        Map<String, List<Map.Entry<String, LhMachineOnlineInfo>>> candidateMap =
                new LinkedHashMap<String, List<Map.Entry<String, LhMachineOnlineInfo>>>(16);
        for (Map.Entry<String, LhMachineOnlineInfo> entry : context.getMachineOnlineInfoMap().entrySet()) {
            String machineCode = entry.getKey();
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
            if (StringUtils.isEmpty(machineCode) || LhSingleControlMachineUtil.isSingleMouldMachine(machineCode)
                    || !context.getMachineScheduleMap().containsKey(machineCode)
                    || assignedPhysicalMachineCodeSet.contains(physicalMachineCode)) {
                continue;
            }
            candidateMap.computeIfAbsent(
                    physicalMachineCode,
                    key -> new ArrayList<Map.Entry<String, LhMachineOnlineInfo>>(2)).add(entry);
        }
        return candidateMap;
    }

    /**
     * 判断未分配在机机台能否承接同物料其他状态续作。
     *
     * @param context         排程上下文
     * @param targetSku       目标续作SKU
     * @param onlineEntryList 同一物理机台的MES在机记录
     * @return true-同物料且原状态整个窗口无机台需求
     */
    private boolean isInactiveSameMaterialStatusCandidate(
            LhScheduleContext context,
            SkuScheduleDTO targetSku,
            List<Map.Entry<String, LhMachineOnlineInfo>> onlineEntryList) {
        if (Objects.isNull(targetSku) || CollectionUtils.isEmpty(onlineEntryList)) {
            return false;
        }
        for (Map.Entry<String, LhMachineOnlineInfo> entry : onlineEntryList) {
            LhMachineOnlineInfo onlineInfo = entry.getValue();
            String onlineProductStatus = Objects.isNull(onlineInfo)
                    ? null : normalizeOnlineProductStatus(onlineInfo.getProductStatus());
            if (Objects.isNull(onlineInfo)
                    || !StringUtils.equals(StringUtils.trim(targetSku.getMaterialCode()),
                    StringUtils.trim(onlineInfo.getMaterialCode()))
                    || StringUtils.equals(StringUtils.trimToEmpty(targetSku.getProductStatus()),
                    StringUtils.trimToEmpty(onlineProductStatus))
                    || this.hasEffectiveMachineTargetInWindow(
                    context, onlineInfo.getMaterialCode(), onlineProductStatus)) {
                return false;
            }
            // 跨状态补位同样遵守后续统一历史交替下机边界。
        }
        return true;
    }

    /**
     * 判断物料状态在当前排程窗口是否存在有效目标机台数。
     *
     * @param context       排程上下文
     * @param materialCode  物料编码
     * @param productStatus 产品状态
     * @return true-存在正目标或Map维度缺失；false-窗口内目标均为0
     */
    private boolean hasEffectiveMachineTargetInWindow(LhScheduleContext context,
                                                      String materialCode,
                                                      String productStatus) {
        if (Objects.isNull(context.getScheduleDate()) || Objects.isNull(context.getWindowEndDate())) {
            return true;
        }
        LocalDate startDate = toLocalDate(context.getScheduleDate());
        LocalDate endDate = toLocalDate(context.getWindowEndDate());
        for (LocalDate productionDate = startDate;
             !productionDate.isAfter(endDate);
             productionDate = productionDate.plusDays(1)) {
            if (!lhDailyMouldCalcService.hasRequiredMachineCount(
                    context, materialCode, productStatus, productionDate)
                    || lhDailyMouldCalcService.getRequiredMachineCount(
                    context, materialCode, productStatus, productionDate) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 为同物料跨状态补位机台创建目标状态续作副本。
     *
     * @param context           排程上下文
     * @param continuousSkuList 续作SKU列表
     * @param targetSku         目标状态模板
     * @param onlineEntryList   MES在机记录
     */
    private void appendSameMaterialStatusContinuousCopies(
            LhScheduleContext context,
            List<SkuScheduleDTO> continuousSkuList,
            SkuScheduleDTO targetSku,
            List<Map.Entry<String, LhMachineOnlineInfo>> onlineEntryList) {
        for (Map.Entry<String, LhMachineOnlineInfo> entry : onlineEntryList) {
            SkuScheduleDTO continuousCopy = this.copySkuForContinuousMachine(
                    context, targetSku, entry.getKey());
            continuousCopy.setScheduleType(ScheduleTypeEnum.CONTINUOUS.getCode());
            continuousSkuList.add(continuousCopy);
        }
    }

    /**
     * 记录同物料跨状态续作补位决策。
     *
     * @param context                排程上下文
     * @param targetSku              目标状态SKU
     * @param onlineEntryList        原MES在机记录
     * @param productionDate         T日
     * @param targetMachineCount     目标机台数
     * @param beforeMachineCount     补位前机台数
     * @param remainingShortageCount 补位后剩余缺口
     */
    private void appendSameMaterialStatusTargetContinuationLog(
            LhScheduleContext context,
            SkuScheduleDTO targetSku,
            List<Map.Entry<String, LhMachineOnlineInfo>> onlineEntryList,
            LocalDate productionDate,
            int targetMachineCount,
            int beforeMachineCount,
            int remainingShortageCount) {
        String machineCodes = onlineEntryList.stream()
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.joining(","));
        String onlineStatuses = onlineEntryList.stream()
                .map(entry -> normalizeOnlineProductStatus(entry.getValue().getProductStatus()))
                .distinct()
                .collect(java.util.stream.Collectors.joining(","));
        String detail = new StringBuilder(320)
                .append("factoryCode=").append(context.getFactoryCode())
                .append(", batchNo=").append(context.getBatchNo())
                .append(", productionDate=").append(productionDate)
                .append(", materialCode=").append(targetSku.getMaterialCode())
                .append(", targetProductStatus=").append(targetSku.getProductStatus())
                .append(", onlineProductStatus=").append(onlineStatuses)
                .append(", machineCodes=").append(machineCodes)
                .append(", targetMachineCount=").append(targetMachineCount)
                .append(", beforeMachineCount=").append(beforeMachineCount)
                .append(", afterMachineCount=").append(beforeMachineCount + 1)
                .append(", remainingShortageCount=").append(remainingShortageCount)
                .append(", decision=原在机状态窗口目标为0，按同物料承接目标状态续作")
                .toString();
        log.info("{}, {}", SAME_MATERIAL_STATUS_TARGET_CONTINUATION_LOG_TITLE, detail);
        PriorityTraceLogHelper.appendProcessLog(
                context, SAME_MATERIAL_STATUS_TARGET_CONTINUATION_LOG_TITLE, detail);
    }

    /**
     * 多个产品状态同时存在机台缺口时记录跳过原因，保持原有后置资源竞争。
     *
     * @param context         排程上下文
     * @param materialCode    物料编码
     * @param shortageSkuList 存在缺口的状态列表
     * @param productionDate  T日
     */
    private void logAmbiguousSameMaterialStatusTarget(
            LhScheduleContext context,
            String materialCode,
            List<SkuScheduleDTO> shortageSkuList,
            LocalDate productionDate) {
        if (CollectionUtils.isEmpty(shortageSkuList) || shortageSkuList.size() == 1) {
            return;
        }
        String shortageStatuses = shortageSkuList.stream()
                .map(SkuScheduleDTO::getProductStatus)
                .collect(java.util.stream.Collectors.joining(","));
        log.info("同物料跨状态续作目标机台补足跳过, factoryCode: {}, batchNo: {}, productionDate: {}, "
                        + "materialCode: {}, shortageProductStatuses: {}, reason: 多个产品状态同时缺机，保持后置资源竞争",
                context.getFactoryCode(), context.getBatchNo(), productionDate,
                materialCode, shortageStatuses);
    }

    /**
     * 解析已分配续作的物理机台编码集合。
     *
     * @param continuousSkuList 续作SKU列表
     * @return 物理机台编码集合
     */
    private Set<String> resolveAssignedPhysicalMachineCodeSet(List<SkuScheduleDTO> continuousSkuList) {
        Set<String> assignedMachineCodeSet = new LinkedHashSet<String>(16);
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getContinuousMachineCode())) {
                continue;
            }
            assignedMachineCodeSet.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                    sku.getContinuousMachineCode()));
        }
        return assignedMachineCodeSet;
    }

    /**
     * 在无计划SKU出队和目标量清零前，按小余量优先、历史欠产其次登记舍弃。
     * <p>正规SKU复用公共待排判断及相同收尾、胎胚硬目标和有效余量口径；试制量试及减量清单维持原退出原因。
     * 公共收集器冻结真实余量，后续清理目标量不会覆盖舍弃数量。</p>
     *
     * @param context 排程上下文
     * @param sku     已确定退出待排池的SKU
     * @return 已登记真实小余量或历史欠产未排时返回true，否则返回false
     */
    private boolean recordNoPlanEndingDiscard(LhScheduleContext context, SkuScheduleDTO sku) {
        if (!StringUtils.equals(ConstructionStageEnum.FORMAL.getCode(), sku.getConstructionStage())
                || sku.getSurplusQty() <= 0 || sku.isContinuousCompensationSku()
                || skuDecrementChecker.isDecrementHit(context, sku)) {
            return false;
        }
        LocalDate scheduleDate = this.toLocalDate(context.getScheduleDate());
        FactoryMonthPlanProductionFinalResult plan = MonthPlanDateResolver.resolvePlan(
                context, sku.getMaterialCode(), sku.getProductStatus(), scheduleDate);
        // 历史传导缓存已下线，出队记录独立核对原始计划与完成量，不恢复传导量或改写SKU目标。
        MonthlyShortageSummary history = this.calculateCurrentMonthShortageSummary(
                context, plan, scheduleDate.withDayOfMonth(MIN_DAY_OF_MONTH), scheduleDate.minusDays(1));
        TargetScheduleQtyResolver resolver = this.getTargetScheduleQtyResolver();
        boolean ending = endingJudgmentStrategy.isCurrentWindowEnding(context, sku)
                || DailyMachineExpansionPlanner.isForceEndingByNoFuturePlan(context, sku);
        boolean embryoEnding = resolver.isEmbryoStockEnding(context, sku);
        int ruleQty = EarlyProductionQuantityCalculator.resolveSmallEndingRuleQty(context, sku, resolver);
        LhUnscheduledResult result = PendingSkuUnscheduledRule.evaluate(
                context, sku, ending, embryoEnding, ruleQty, history.getShortageQty());
        if (Objects.isNull(result)) {
            return false;
        }
        unscheduledResultCollector.add(context, sku, result);
        return true;
    }

    /**
     * 清理已判定不进入新增排产的SKU运行态数据。
     * <p>该方法必须在结构SKU遍历完成后调用，避免遍历过程中修改结构集合。清理后SKU不会进入新增、
     * 换活字块、空闲产能补排或胎胚动态分配入口。无日计划但有硫化余量的试制/量试若已登记
     * S4.5.3专用快照，该快照独立保留，不恢复上述真实资源排产入口。</p>
     *
     * @param context 排程上下文
     * @param sku     被拦截的SKU
     * @param reason  未排原因，用于胎胚活跃集合清理日志
     */
    private void cleanupBlockedSku(LhScheduleContext context, SkuScheduleDTO sku, String reason) {
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return;
        }
        sku.setTargetScheduleQty(0);
        sku.setRemainingScheduleQty(0);
        context.removePendingSkuFromStructureMap(sku);
        context.getAllSkuScheduleDtoMap().remove(MonthPlanDateResolver.buildMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus()));
        getTargetScheduleQtyResolver().removeActiveEmbryoSku(context, sku, reason);
    }

    /**
     * 过滤完整准入范围无日计划量的续作试制、量试SKU。
     * <p>同一物料和产品状态可能因多台续作机台形成多个SKU副本，本方法只评估
     * 和写入一次未排，再按复合键移除全部副本，避免重复未排和残留续作入口。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 续作SKU列表
     */
    private void filterContinuousTrialDailyPlanAdmission(LhScheduleContext context,
                                                         List<SkuScheduleDTO> continuousSkuList) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(continuousSkuList)) {
            return;
        }
        Set<String> evaluatedSkuKeySet = new HashSet<String>(8);
        Map<String, SkuScheduleDTO> blockedSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(8);
        Map<String, LhUnscheduledResult> blockedResultMap =
                new LinkedHashMap<String, LhUnscheduledResult>(8);
        for (SkuScheduleDTO sku : continuousSkuList) {
            if (Objects.isNull(sku)) {
                continue;
            }
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    sku.getMaterialCode(), sku.getProductStatus());
            if (!evaluatedSkuKeySet.add(skuKey)) {
                continue;
            }
            LhUnscheduledResult unscheduledResult =
                    PendingSkuUnscheduledRule.evaluateContinuousTrialDailyPlanAdmission(context, sku);
            if (Objects.isNull(unscheduledResult)) {
                continue;
            }
            blockedSkuMap.put(skuKey, sku);
            blockedResultMap.put(skuKey, unscheduledResult);
        }
        if (CollectionUtils.isEmpty(blockedSkuMap)) {
            return;
        }

        // 先移除所有同键续作副本，确保S4.4及加减机台链路不再获取被拦截SKU。
        Iterator<SkuScheduleDTO> iterator = continuousSkuList.iterator();
        while (iterator.hasNext()) {
            SkuScheduleDTO sku = iterator.next();
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    sku.getMaterialCode(), sku.getProductStatus());
            if (!blockedSkuMap.containsKey(skuKey)) {
                continue;
            }
            sku.setTargetScheduleQty(0);
            sku.setRemainingScheduleQty(0);
            iterator.remove();
        }

        // 每个物料+产品状态只保留一条未排，并统一清理结构、胎胚和后置索引。
        for (Map.Entry<String, SkuScheduleDTO> entry : blockedSkuMap.entrySet()) {
            appendOrReplaceUnscheduledResult(
                    context, entry.getValue(), blockedResultMap.get(entry.getKey()));
            cleanupBlockedSku(context, entry.getValue(),
                    PendingSkuUnscheduledRule.CONTINUOUS_TRIAL_DAILY_PLAN_ADMISSION_UNSCHEDULED_REASON);
        }
    }

    /**
     * 按物料和产品状态写入或替换未排结果。
     * <p>准入拦截是当前SKU最终不进入排产主链的原因，若前置阶段已生成同键未排，
     * 则保持列表位置并替换为本次准入结果，避免同一SKU重复落库。</p>
     *
     * @param context           排程上下文
     * @param unscheduledResult 未排结果
     */
    private void appendOrReplaceUnscheduledResult(LhScheduleContext context,
                                                  SkuScheduleDTO sku,
                                                  LhUnscheduledResult unscheduledResult) {
        if (Objects.isNull(context) || Objects.isNull(unscheduledResult)) {
            return;
        }
        unscheduledResultCollector.addOrReplace(context, sku, unscheduledResult);
    }


    /**
     * 将只读身份匹配结果一次性登记为续作，保留首台原对象及后续机台共享账本副本。
     *
     * @param context           已确认历史前料身份的上下文
     * @param continuousSkuList 本次续作结果列表
     */
    private void assignContinuousSkus(LhScheduleContext context, List<SkuScheduleDTO> continuousSkuList) {
        context.getStructureSkuMap().values().stream().flatMap(List::stream).forEach(sku -> {
            sku.setScheduleType(null);
            sku.setContinuousMachineCode(null);
        });
        Set<String> staleMachines = ContinuationSkuMatcher.resolveSupersededMachines(context);
        Map<String, SkuScheduleDTO> matches = ContinuationSkuMatcher.resolve(
                context, context::resolveContinuationOnlineInfo, staleMachines);
        // 仅在正式分类时登记首日暂缓来源，逐日选机复用这次匹配的事实。
        staleMachines.removeAll(matches.keySet());
        context.getDeferredMountedMachineCodes().clear();
        context.getDeferredMountedMachineCodes().addAll(staleMachines);
        Set<SkuScheduleDTO> assignedTemplates = Collections.newSetFromMap(new IdentityHashMap<>());
        matches.forEach((machineCode, sourceSku) -> {
            SkuScheduleDTO matchedSku = assignedTemplates.add(sourceSku) ? sourceSku
                    : this.copySkuForContinuousMachine(context, sourceSku, machineCode);
            matchedSku.setScheduleType(ScheduleTypeEnum.CONTINUOUS.getCode());
            matchedSku.setContinuousMachineCode(machineCode);
            continuousSkuList.add(matchedSku);
            LhMachineOnlineInfo source = context.resolveContinuationOnlineInfo(machineCode);
            if (!StringUtils.equals(this.normalizeOnlineProductStatus(source.getProductStatus()),
                    StringUtils.trim(matchedSku.getProductStatus()))) {
                log.warn("续作SKU产品状态未精确匹配，降级按物料编码匹配, machineCode: {}, materialCode: {}, "
                                + "onlineProductStatus: {}, fallbackProductStatus: {}",
                        machineCode, matchedSku.getMaterialCode(), source.getProductStatus(), matchedSku.getProductStatus());
            }
        });
    }

    /**
     * 历史预留占用最后一组备用模具时，为旧装机恢复已获准的同料、同状态续作需求。
     *
     * @param context 已完成本次历史模具预留的上下文
     * @return 新增了需要校验实际在机模具的续作来源时返回 true
     */
    boolean restoreReservedSandBlastContinuations(LhScheduleContext context) {
        Set<String> assigned = new HashSet<>();
        Map<String, SkuScheduleDTO> templates = new LinkedHashMap<>();
        for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
            assigned.add(sku.getContinuousMachineCode());
            if (sku.resolveTargetScheduleQty() > 0) {
                templates.putIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(
                        sku.getMaterialCode(), sku.getProductStatus()), sku);
            }
        }
        ContinuationSandBlastDispositionService sandBlast = new ContinuationSandBlastDispositionService();
        Map<Date, MouldResourceContext> resources = new HashMap<>();
        boolean restored = false;
        for (String code : ContinuationSkuMatcher.resolveSupersededMachines(context)) {
            LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(code);
            if (assigned.contains(code) || context.resolveContinuationOnlineInfo(code) != online
                    || context.getCleaningPlanRuntimeState().getCrossMachineTransferSources().containsKey(code)
                    || context.getCleaningPlanRuntimeState().getTypeBlockSandBlastSourceIds().containsKey(code)) {
                continue;
            }
            SkuScheduleDTO source = templates.get(MonthPlanDateResolver.buildMaterialStatusKey(
                    online.getMaterialCode(), this.normalizeOnlineProductStatus(online.getProductStatus())));
            if (source == null || !sandBlast.requiresInPlaceContinuation(context, code, resources, true)) {
                continue;
            }
            SkuScheduleDTO copy = this.copySkuForContinuousMachine(context, source, code);
            copy.setScheduleType(ScheduleTypeEnum.CONTINUOUS.getCode());
            context.getContinuousSkuList().add(copy);
            // 分类时已将旧机释放到首班起点，恢复在机清洗的真实占用并同步回滚基线。
            Date start = context.getScheduleWindowShifts().get(0).getShiftStartDateTime();
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(code);
            Date ready = MachineCleaningOverlapUtil.resolveEarliestAvailableTime(start, machine.getCleaningWindowList(),
                    machine.getPlanStopStartTime(), machine.getPlanStopEndTime());
            for (MachineScheduleDTO state : Arrays.asList(machine, context.getInitialMachineScheduleMap().get(code))) {
                if (state != null && (state.getEstimatedEndTime() == null || ready.after(state.getEstimatedEndTime()))) {
                    state.setEstimatedEndTime(ready);
                }
            }
            log.info("历史预留后恢复原机喷砂续作, 工厂={}, 批次={}, T日={}, 机台={}, 物料={}, 状态={}, 首班可用时间={}",
                    context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(), code,
                    source.getMaterialCode(), source.getProductStatus(), ready);
            restored = true;
        }
        return restored;
    }

    /**
     * 将SKU登记到物料状态复合索引。
     *
     * @param context 排程上下文
     * @param sku     SKU排程信息
     */
    private void registerAllSkuScheduleDto(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku) || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus());
        context.getAllSkuScheduleDtoMap().putIfAbsent(skuKey, sku);
    }


    /**
     * 在机物料不需要排程的机台，收尾时间重置为排程窗口首班开始时间。
     * <p>续作SKU匹配完成后，如果机台在机物料本次不需要排产（余量为0、共用胎胚零余量、
     * 列入未排等），该机台不应被在机物料的规格结束时间锚定，而应从窗口首班开始
     * 即可参与新增排产选机和换模。</p>
     *
     * @param context           排程上下文
     * @param continuousSkuList 已匹配的续作SKU列表
     */
    private void resetIdleMachineEndingTimeToWindowStart(LhScheduleContext context,
                                                         List<SkuScheduleDTO> continuousSkuList) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getMachineScheduleMap())
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return;
        }
        // 收集已分配续作SKU的机台编码
        Set<String> continuousMachineCodeSet = new HashSet<String>(8);
        if (!CollectionUtils.isEmpty(continuousSkuList)) {
            for (SkuScheduleDTO sku : continuousSkuList) {
                if (Objects.nonNull(sku) && StringUtils.isNotEmpty(sku.getContinuousMachineCode())) {
                    continuousMachineCodeSet.add(sku.getContinuousMachineCode());
                }
            }
        }
        // 排程窗口首班开始时间
        Date windowStartTime = context.getScheduleWindowShifts().stream()
                .map(LhShiftConfigVO::getShiftStartDateTime)
                .filter(Objects::nonNull)
                .min(Date::compareTo)
                .orElse(null);
        if (Objects.isNull(windowStartTime)) {
            return;
        }
        for (Map.Entry<String, MachineScheduleDTO> entry : context.getMachineScheduleMap().entrySet()) {
            MachineScheduleDTO machine = entry.getValue();
            if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getCurrentMaterialCode())) {
                continue;
            }
            // 已分配续作SKU的机台保留在机物料的收尾时间
            if (continuousMachineCodeSet.contains(entry.getKey())) {
                continue;
            }
            // 在机物料不需要排程，收尾时间重置为窗口首班开始时间，
            // 使机台从窗口起点即可参与新增排产换模，不被在机物料的规格结束时间锚定。
            Date originalEndTime = machine.getEstimatedEndTime();
            machine.setEstimatedEndTime(windowStartTime);
            // 同步更新初始机台快照，避免续作策略 restoreMachineStateFromInitial 回退到旧收尾时间。
            MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(entry.getKey());
            if (Objects.nonNull(initialMachine)) {
                initialMachine.setEstimatedEndTime(windowStartTime);
            }
            log.info("在机物料不需要排程，机台收尾时间重置为窗口首班开始, 机台: {}, 在机物料: {}, "
                            + "原收尾时间: {}, 窗口首班: {}",
                    entry.getKey(), machine.getCurrentMaterialCode(),
                    LhScheduleTimeUtil.formatDateTime(originalEndTime),
                    LhScheduleTimeUtil.formatDateTime(windowStartTime));
        }
    }

    /**
     * 判断新增SKU是否仅存在排程窗口后的远期月计划，且当前没有本月历史欠产。
     * <p>有效上月超欠产已计入硫化余量，但不能作为提前消耗本月远期计划的依据。</p>
     * <p>结合SKU提前生产天数阈值（SYS0304028）判断：以窗口结束日为基准，向后查找阈值范围内是否有远期计划。
     * 若有，允许进入排程由提前生产准入判断器（EarlyProductionChecker）逐日决策；
     * 仅当远期计划超出提前生产天数阈值时，才禁止提前消耗未来计划。</p>
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     * @return true-本轮不排产，false-继续按新增SKU处理
     */
    private boolean shouldSkipWindowNoPlanNewSku(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)
                || sku.getWindowPlanQty() > 0
                || sku.getFutureMonthPlanQtyAfterWindow() <= 0
                || sku.getMonthlyHistoryShortageQty() > 0) {
            return false;
        }
        // 窗口无日计划、无本月历史欠产，但存在窗口后远期计划时，
        // 需结合SKU提前生产天数阈值判断：以窗口结束日为基准，向后查找阈值范围内是否有远期计划。
        // 若有，允许进入排程由提前生产准入判断器（EarlyProductionChecker）逐日决策；
        // 若无（远期计划超出阈值），才禁止提前消耗未来计划。
        LocalDate windowEndLocalDate = toLocalDate(context.getWindowEndDate());
        LocalDate firstFuturePlanDate = EarlyProductionChecker.resolveFirstFuturePlanDate(
                context, sku, windowEndLocalDate);
        return Objects.isNull(firstFuturePlanDate);
    }

    /**
     * 追加窗口无计划且无本月历史欠产的新增SKU未排结果和排程过程日志。
     *
     * @param context 排程上下文
     * @param sku     SKU排程DTO
     */
    private void appendWindowNoPlanNewSkuUnscheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, 0, UnscheduledReasonEnum.NO_DAILY_PLAN_IN_WINDOW,
                WINDOW_NO_PLAN_NO_SHORTAGE_UNSCHEDULED_REASON, null);
        unscheduledResultCollector.add(context, sku, unscheduled);

        String window = String.format("%s～%s",
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()),
                LhScheduleTimeUtil.formatDate(context.getWindowEndDate()));
        int earlyProductionDaysThreshold = context.getParamIntValue(
                LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD,
                LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD);
        String detail = String.format(
                "工厂: %s, 排程窗口: %s, 物料: %s, 窗口计划量: %d, 窗口后计划量: %d, "
                        + "本月历史欠产量: %d, 有效上月超欠产量: %d, 硫化余量: %d, "
                        + "提前生产天数阈值: %d, 原因: %s",
                context.getFactoryCode(), window, sku.getMaterialCode(), sku.getWindowPlanQty(),
                sku.getFutureMonthPlanQtyAfterWindow(), sku.getMonthlyHistoryShortageQty(),
                sku.getEffectiveLastMonthOverdueQty(), sku.getSurplusQty(),
                earlyProductionDaysThreshold, WINDOW_NO_PLAN_NO_SHORTAGE_UNSCHEDULED_REASON);
        log.info("新增SKU排产准入拦截, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "窗口无计划新增SKU不排产", detail);
    }

    /**
     * 统计每个物料在月计划归集后的原始SKU条数。
     *
     * @param skuByMaterialMap 物料编码 -> 待匹配SKU列表
     * @return 物料原始SKU数量
     */
    private Map<String, Integer> buildMaterialSkuCountMap(Map<String, List<SkuScheduleDTO>> skuByMaterialMap) {
        Map<String, Integer> materialSkuCountMap = new LinkedHashMap<>(skuByMaterialMap.size());
        for (Map.Entry<String, List<SkuScheduleDTO>> entry : skuByMaterialMap.entrySet()) {
            materialSkuCountMap.put(entry.getKey(), entry.getValue().size());
        }
        return materialSkuCountMap;
    }

    /**
     * 归一化MES在机产品状态。
     * <p>业务明确规定在机产品状态为空时属于正规SKU，因此空值统一转换为S。</p>
     *
     * @param productStatus 原始产品状态
     * @return 归一化后的产品状态
     */
    private String normalizeOnlineProductStatus(String productStatus) {
        String normalizedProductStatus = StringUtils.trim(productStatus);
        return StringUtils.isEmpty(normalizedProductStatus)
                ? TrialStatusEnum.FORMAL.getCode() : normalizedProductStatus;
    }

    /**
     * 为同物料多机台续作场景创建SKU副本。
     * <p>副本复制源SKU的核心计划量、产能、状态字段，并<b>共享</b> {@code dailyPlanQuotaMap}，
     * 确保多台机台排产时共用同一个日计划额度账本。</p>
     *
     * @param context     排程上下文
     * @param source      源SKU（模板）
     * @param machineCode 目标机台编码
     * @return 副本SKU，sharedDailyPlanQuotaMap 指向源SKU的同一实例
     */
    private SkuScheduleDTO copySkuForContinuousMachine(
            LhScheduleContext context,
            SkuScheduleDTO source,
            String machineCode) {
        SkuScheduleDTO copy = new SkuScheduleDTO();
        // 基本信息
        copy.setMaterialCode(source.getMaterialCode());
        copy.setMaterialDesc(source.getMaterialDesc());
        copy.setStructureName(source.getStructureName());
        copy.setEmbryoCode(source.getEmbryoCode());
        copy.setMainMaterialDesc(source.getMainMaterialDesc());
        copy.setSpecCode(source.getSpecCode());
        copy.setSpecDesc(source.getSpecDesc());
        copy.setProSize(source.getProSize());
        copy.setPattern(source.getPattern());
        copy.setMainPattern(source.getMainPattern());
        copy.setBrand(source.getBrand());
        // 计划量信息
        copy.setMonthPlanQty(source.getMonthPlanQty());
        copy.setOriginalMonthPlanTotalQty(source.getOriginalMonthPlanTotalQty());
        copy.setMonthPlanSumTotal(source.getMonthPlanSumTotal());
        copy.setFinishedQty(source.getFinishedQty());
        copy.setSurplusQty(source.getSurplusQty());
        // 续作副本沿用源SKU的欠产余量标识，确保续作试制准入按同一口径判定。
        copy.setOverdueSurplusFlag(source.isOverdueSurplusFlag());
        copy.setMountedSurplusContinuationOnly(source.isMountedSurplusContinuationOnly());
        copy.setWindowPlanQty(source.getWindowPlanQty());
        // 续作副本沿用S4.3固化的原始窗口DAY_N，确保试制、量试续作准入不受收尾目标量抬高影响。
        copy.setOriginalWindowPlanQty(source.getOriginalWindowPlanQty());
        copy.setDailyPlanQty(source.getDailyPlanQty());
        copy.setPendingQty(source.getPendingQty());
        copy.setTargetScheduleQty(source.getTargetScheduleQty());
        // 产能信息
        copy.setLhTimeSeconds(source.getLhTimeSeconds());
        copy.setShiftCapacity(source.getShiftCapacity());
        copy.setDailyCapacity(source.getDailyCapacity());
        copy.setMouldQty(source.getMouldQty());
        copy.setMouldChangeInfo(source.getMouldChangeInfo());
        // 状态标记
        copy.setSkuTag(source.getSkuTag());
        copy.setTrial(source.isTrial());
        copy.setConstructionStage(source.getConstructionStage());
        copy.setTrialDemandQty(source.getTrialDemandQty());
        copy.setSmallBatchValidation(source.isSmallBatchValidation());
        copy.setBeginDay(source.getBeginDay());
        // 优先级信息
        copy.setPriorityCode(source.getPriorityCode());
        copy.setScheduleOrder(source.getScheduleOrder());
        copy.setDeliveryLocked(source.isDeliveryLocked());
        copy.setDelayDays(source.getDelayDays());
        copy.setSupplyChainPriority(source.getSupplyChainPriority());
        copy.setProductionType(source.getProductionType());
        copy.setStructureType(source.getStructureType());
        copy.setHighPriorityPendingQty(source.getHighPriorityPendingQty());
        copy.setCycleProductionPendingQty(source.getCycleProductionPendingQty());
        copy.setMidPriorityPendingQty(source.getMidPriorityPendingQty());
        copy.setConventionProductionPendingQty(source.getConventionProductionPendingQty());
        // 胎胚信息
        copy.setEmbryoStock(source.getEmbryoStock());
        copy.setEmbryoSupplyHours(source.getEmbryoSupplyHours());
        // 目标量控制字段
        copy.setStrictTargetQty(source.isStrictTargetQty());
        // 多机台排产相关 —— 共享日计划额度账本
        copy.setRemainingScheduleQty(source.getRemainingScheduleQty());
        copy.setDailyPlanQuotaMap(source.getDailyPlanQuotaMap());
        copy.setWindowRemainingPlanQty(source.getWindowRemainingPlanQty());
        copy.setShiftFillOverQty(source.getShiftFillOverQty());
        copy.setMonthlyHistoryShortageQty(source.getMonthlyHistoryShortageQty());
        copy.setEffectiveLastMonthOverdueQty(source.getEffectiveLastMonthOverdueQty());
        copy.setEffectiveCarryForwardQty(source.getEffectiveCarryForwardQty());
        copy.setScheduleDayFinishQty(source.getScheduleDayFinishQty());
        copy.setFutureMonthPlanQtyAfterWindow(source.getFutureMonthPlanQtyAfterWindow());
        copy.setNextDayPlanQtyAfterWindow(source.getNextDayPlanQtyAfterWindow());
        // 收尾信息
        copy.setEndingDaysRemaining(source.getEndingDaysRemaining());
        // 新增排产目标量控制
        copy.setStrictNewSpecShortageOnly(source.isStrictNewSpecShortageOnly());
        // 版本信息
        copy.setMonthPlanVersion(source.getMonthPlanVersion());
        copy.setProductionVersion(source.getProductionVersion());
        copy.setEmbryoNo(source.getEmbryoNo());
        copy.setTextNo(source.getTextNo());
        copy.setLhNo(source.getLhNo());
        copy.setProductStatus(source.getProductStatus());
        // 月计划所属年月（减量清单匹配用），随续作副本同步复制
        copy.setMonthPlanYear(source.getMonthPlanYear());
        copy.setMonthPlanMonth(source.getMonthPlanMonth());
        // 机台信息 —— 指定目标机台
        copy.setContinuousMachineCode(machineCode);
        log.debug("同物料多机台续作副本已创建, materialCode: {}, targetMachine: {}",
                source.getMaterialCode(), machineCode);
        // 多机台续作副本必须共享同一原始需求身份，防止未排量按机台重复累计。
        unscheduledResultCollector.bindDerivedDemand(
                context, source, copy);
        return copy;
    }


    /**
     * 安全获取Integer值，null时返回0
     *
     * @param value Integer值
     * @return int值
     */
    private int safeInt(Integer value) {
        return Objects.nonNull(value) ? value : 0;
    }

    /**
     * 获取目标排产量解析器。
     *
     * @return 目标排产量解析器
     */
    private TargetScheduleQtyResolver getTargetScheduleQtyResolver() {
        return Objects.nonNull(targetScheduleQtyResolver)
                ? targetScheduleQtyResolver
                : new TargetScheduleQtyResolver();
    }

    /**
     * 余量计算结果。
     */
    private static class SurplusCalculation {

        private final int surplusQty;
        private final int actualFinishedQty;
        private final int ignoredOverProductionQty;
        private final int lastMonthOverdueQty;
        private final int monthPlanTotal;
        private final int monthPlanSumTotal;
        private final Map<YearMonth, Integer> monthOverdueQtyMap;
        /**
         * 欠产余量标识
         */
        private boolean overdueSurplusFlag;
        /**
         * 余量计算结果（含余量段，供胎胚维度断点合并使用）
         */
        private final LhSurplusResultVo surplusInfo;

        private SurplusCalculation(int surplusQty, int actualFinishedQty, int ignoredOverProductionQty,
                                   int lastMonthOverdueQty, int monthPlanTotal, int monthPlanSumTotal,
                                   Map<YearMonth, Integer> monthOverdueQtyMap, boolean overdueSurplusFlag,
                                   LhSurplusResultVo surplusInfo) {
            this.surplusQty = surplusQty;
            this.actualFinishedQty = Math.max(0, actualFinishedQty);
            this.ignoredOverProductionQty = Math.max(0, ignoredOverProductionQty);
            this.lastMonthOverdueQty = lastMonthOverdueQty;
            this.monthPlanTotal = Math.max(0, monthPlanTotal);
            this.monthPlanSumTotal = Math.max(BigDecimal.ZERO.intValue(), monthPlanSumTotal);
            this.monthOverdueQtyMap = monthOverdueQtyMap;
            this.overdueSurplusFlag = overdueSurplusFlag;
            this.surplusInfo = surplusInfo;
        }

        public LhSurplusResultVo getSurplusInfo() {
            return surplusInfo;
        }

        public int getSurplusQty() {
            return surplusQty;
        }

        public int getActualFinishedQty() {
            return actualFinishedQty;
        }

        public int getIgnoredOverProductionQty() {
            return ignoredOverProductionQty;
        }

        /**
         * 上月超欠产数量。
         * 正=欠产（增加余量），负=超产（扣减余量），0=无有效超欠产或标志无效。
         */
        public int getLastMonthOverdueQty() {
            return lastMonthOverdueQty;
        }

        /**
         * 硫化月计划总量。
         *
         * @return 月计划总量
         */
        public int getMonthPlanTotal() {
            return monthPlanTotal;
        }

        /**
         * 硫化月计划总量(断点)：+上个月超欠产
         *
         * @return
         */
        public int getRealMonthPlanTotal() {
            return Math.max(BigDecimal.ZERO.intValue(), monthPlanTotal - lastMonthOverdueQty);
        }

        public int getMonthPlanSumTotal() {
            return monthPlanSumTotal;
        }

        /**
         * 硫化月计划总量(非断点)：+上个月超欠产
         *
         * @return
         */
        public int getRealMonthPlanSumTotal() {
            return Math.max(BigDecimal.ZERO.intValue(), monthPlanSumTotal - lastMonthOverdueQty);
        }

        /**
         * 欠产余量标识
         */
        public boolean isOverdueSurplusFlag() {
            return overdueSurplusFlag;
        }
    }

    /**
     * 本月历史欠产摘要。
     */
    private static class MonthlyShortageSummary {

        private final int shortageQty;
        private final int ignoredOverProductionQty;

        MonthlyShortageSummary(int shortageQty, int ignoredOverProductionQty) {
            this.shortageQty = Math.max(0, shortageQty);
            this.ignoredOverProductionQty = Math.max(0, ignoredOverProductionQty);
        }

        private static MonthlyShortageSummary empty() {
            return new MonthlyShortageSummary(0, 0);
        }

        public int getShortageQty() {
            return shortageQty;
        }

        public int getIgnoredOverProductionQty() {
            return ignoredOverProductionQty;
        }
    }

    @Override
    protected String getStepName() {
        return ScheduleStepEnum.S4_3_ADJUST_AND_GATHER.getDescription();
    }
}
