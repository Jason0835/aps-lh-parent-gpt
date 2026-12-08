package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.component.LhMachineOnlineDurationResolver;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.zlt.aps.common.core.constant.ApsConstant;
import com.zlt.aps.common.engine.domain.LhDayPlanAdjustVo;
import com.zlt.aps.common.engine.domain.LhMonthStartDayResult;
import com.zlt.aps.common.engine.domain.LhSurplusResultVo;
import com.zlt.aps.common.engine.domain.dto.MonthPlanFirstDateDTO;
import com.zlt.aps.common.engine.service.IMonthPlanEarlyProductionService;
import com.zlt.aps.common.engine.utils.EmbryoSurplusContinuityFilter;
import com.zlt.aps.cx.api.domain.entity.CxStructureTreadConfig;
import com.zlt.aps.cx.entity.CxStock;
import com.zlt.aps.cx.entity.config.CxEmbryoLhTime;
import com.zlt.aps.cx.entity.schedule.CxEmbryoEndingShift;
import com.zlt.aps.enums.YesOrNoEnum;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.entity.*;
import com.zlt.aps.lh.api.enums.*;
import com.zlt.aps.lh.component.EmbryoEndingStructureMachineExemptionPolicy;
import com.zlt.aps.lh.component.LhMachineSupplyStructureRule;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.SkuDecrementChecker;
import com.zlt.aps.lh.engine.strategy.support.SmallEndingSurplusSkipRule;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.exception.ScheduleDomainExceptionHelper;
import com.zlt.aps.lh.exception.ScheduleErrorCode;
import com.zlt.aps.lh.exception.ScheduleException;
import com.zlt.aps.lh.handler.LhSkuSurplusDataInfo;
import com.zlt.aps.lh.handler.LhSkuSurplusDataLoadHandler;
import com.zlt.aps.lh.handler.ScheduleAdjustHandler;
import com.zlt.aps.lh.handler.SkuMonthPlanCalculator;
import com.zlt.aps.lh.mapper.*;
import com.zlt.aps.lh.api.domain.vo.LhSkuSurplusVO;
import com.zlt.aps.lh.service.ILhBaseDataService;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import com.zlt.aps.lh.service.ILhDayPlanAdjustRequireService;
import com.zlt.aps.lh.service.ILhMonthStartService;
import com.zlt.aps.lh.util.*;
import com.zlt.aps.maindata.mapper.MpMouldDeliveryPlanEntityMapper;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import com.zlt.aps.mdm.api.domain.entity.MdmMaterialInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmModelInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuConstructionRef;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuLhCapacity;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuMouldRel;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuScheduleCategory;
import com.zlt.aps.mdm.api.domain.entity.MdmWorkCalendar;
import com.zlt.aps.mdm.api.domain.entity.*;
import com.zlt.aps.mp.api.domain.entity.MdmCapsuleChuck;
import com.zlt.aps.mp.api.domain.entity.MdmMonthSurplus;
import com.zlt.aps.mp.api.domain.entity.*;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

/**
 * 硫化排程基础数据服务实现
 * <p>负责加载排程所需的所有基础数据到上下文</p>
 *
 * @author APS
 */
@Slf4j
@Service
public class LhBaseDataServiceImpl implements ILhBaseDataService {

    @Resource
    private HistoricalMouldChangeQuotaService historicalMouldChangeQuotaService;

    /**
     * 排产版本已定稿（与 MpFactoryProductionVersion.isFinal 一致）
     */
    private static final String PRODUCTION_VERSION_IS_FINAL = "1";

    /**
     * 查询最新排产版本时返回前两条，用于判断是否存在多条数据
     */
    private static final String FINAL_PRODUCTION_VERSION_LIMIT_TWO = "LIMIT 2";

    /**
     * 主销产品排产类型（与 t_mdm_sku_schedule_category.SCHEDULE_TYPE='01' 一致）
     */
    private static final String MAIN_PRODUCT_SCHEDULE_TYPE = "01";

    /**
     * 结构转产配置的正常计划类型（T_MP_STRUCTURE_ALLOCATION.PLAN_TYPE）
     */
    private static final String STRUCTURE_ALLOCATION_NORMAL_PLAN_TYPE = "01";

    /**
     * 主销正规合并胎胚的收尾余量阈值：胎胚余量 &lt;= 该值视为收尾。
     */
    private static final int MAIN_PRODUCT_ENDING_THRESHOLD = 0;

    /**
     * 非主销正规合并胎胚的收尾余量阈值：胎胚余量 &lt;= 该值后再判 SYS0304033。
     * <p>有正规账户时试验/量试不进余量桶；纯试验/量试另走全量余量≤0；非主销达 keep 比例则不标收尾
     * （见 {@link #loadEmbryoEndingFlagMap}）。</p>
     */
    private static final int NON_MAIN_PRODUCT_ENDING_THRESHOLD = 2;

    /**
     * 胎胚收尾标识：收尾
     */
    private static final int EMBRYO_ENDING_FLAG_YES = 1;

    /**
     * 胎胚收尾标识：非收尾
     */
    private static final int EMBRYO_ENDING_FLAG_NO = 0;

    /**
     * 交班在机标识：仍在产（MES 6 点交班版本同步时置 '1'，与成型侧 CxMachineOnlineInfo.HANDOVER_ONLINE 同源）
     */
    private static final String HANDOVER_ONLINE_FLAG_ON = "1";

    /**
     * 交班收尾未完成的胎胚余量上限（条）：余量 &gt; 0 且 &lt;= 该值才判收尾未完成，
     * 超过该值按正常任务继续排（2026-11 由「一车」改为「2 条」，与成型侧同源）
     */
    private static final int HANDOVER_ENDING_REMAINDER_MAX = 2;

    /**
     * 前结构判定月份回溯上限（含排程日所在月）：
     * 月初的前结构通常在上月配置中；同一结构跨月连续时还需再往前回溯，故取 3 个月
     */
    private static final int PREV_STRUCTURE_MONTH_LOOKBACK = 3;

    /**
     * 设备停机时间转换与故障分流。
     */
    @Resource
    private LhDeviceStopPlanScheduleService deviceStopPlanScheduleService;

    @Resource
    private SkuDecrementChecker skuDecrementChecker;

    @Resource
    private FactoryMonthPlanProductionFinalResultMapper monthPlanMapper;

    @Resource
    private MpFactoryProductionVersionMapper mpFactoryProductionVersionMapper;

    @Resource
    private LhMpStructureAllocationMapper lhMpStructureAllocationMapper;

    @Resource
    private MpMonthPlanStatisticsMapper monthPlanStatisticsMapper;

    @Resource
    private MdmWorkCalendarMapper workCalendarMapper;

    @Resource
    private MdmSkuLhCapacityMapper skuLhCapacityMapper;

    @Resource
    private MdmDevicePlanShutMapper devicePlanShutMapper;

    @Resource
    private MdmSkuMouldRelMapper skuMouldRelMapper;

    @Resource
    private MpMouldDeliveryPlanEntityMapper mouldDeliveryPlanEntityMapper;

    @Resource
    private MdmModelInfoMapper mdmModelInfoMapper;

    @Resource
    private LhMachineInfoMapper lhMachineInfoMapper;

    @Resource
    private LhDayFinishQtyMapper lhDayFinishQtyMapper;

    @Resource
    private LhScheFinishQtyMapper lhScheFinishQtyMapper;

    @Resource
    private MdmMaterialInfoMapper mdmMaterialInfoMapper;

    @Resource
    private MdmCapsuleChuckMapper mdmCapsuleChuckMapper;

    @Resource
    private LhMachineOnlineInfoMapper lhMachineOnlineInfoMapper;

    @Resource
    private CxMachineOnlineInfoMapper cxMachineOnlineInfoMapper;

    @Resource
    private LhSpecifyMachineMapper lhSpecifyMachineMapper;

    @Resource
    private LhRepairCapsuleMapper lhRepairCapsuleMapper;

    @Resource
    private LhPrecisionPlanMapper lhPrecisionPlanMapper;

    @Resource
    private LhScheduleResultMapper lhScheduleResultMapper;

    @Resource
    private LhMouldChangePlanEntityMapper lhMouldChangePlanMapper;

    @Resource
    private CxStockMapper cxStockMapper;

    @Resource
    private CxEmbryoLhTimeMapper cxEmbryoLhTimeMapper;

    /**
     * 成型胎胚收尾班次批量读取入口。
     */
    @Resource
    private CxEmbryoEndingShiftMapper cxEmbryoEndingShiftMapper;

    @Resource
    private CxStructureTreadConfigMapper cxStructureTreadConfigMapper;

    @Resource
    private LhSpecialMaterialBomEntityMapper lhSpecialMaterialBomEntityMapper;

    @Resource
    private MdmSkuConstructionRefMapper skuConstructionRefMapper;

    @Resource
    private MdmSkuScheduleCategoryMapper skuScheduleCategoryMapper;

    @Resource
    private MdmMonthSurplusMapper monthSurplusMapper;

    @Resource
    private ILhDayPlanAdjustRequireService lhDayPlanAdjustRequireService;

    @Resource
    private ScheduleAdjustHandler scheduleAdjustHandler;

    @Resource
    private ILhDailyMouldCalcService lhDailyMouldCalcService;

    @Resource
    private ILhMonthStartService lhMonthStartService;

    /**
     * 硫化机专供结构基础数据加载及索引规则。
     */
    @Resource
    private LhMachineSupplyStructureRule machineSupplyStructureRule;

    @Resource(name = "lhDataInitExecutor")
    private Executor lhDataInitExecutor;

    @Resource
    private LhSkuSurplusDataLoadHandler lhSkuSurplusDataLoadHandler;

    /**
     * 月计划首个可提前日期公共能力，复用本轮定稿快照，不重复查询数据库。
     */
    @Resource
    private IMonthPlanEarlyProductionService monthPlanEarlyProductionService;

    /**
     * 按工厂及收尾班次归属日批量加载T至T+2的成型收尾输入，仅按胎胚代码建立索引，不区分产品状态。
     * 写入批次日期和硫化收尾标识均不参与筛选，排产循环只读不可变索引。
     *
     * @param context     排程上下文
     * @param factoryCode 工厂编码
     * @param startDate   当前窗口T日
     */
    private void loadCxEmbryoEndingShifts(LhScheduleContext context, String factoryCode, Date startDate) {
        Date endDateExclusive = LhScheduleTimeUtil.addDays(startDate, 3);
        List<CxEmbryoEndingShift> records = cxEmbryoEndingShiftMapper.selectList(
                new LambdaQueryWrapper<CxEmbryoEndingShift>()
                        .eq(CxEmbryoEndingShift::getFactoryCode, factoryCode)
                        .ge(CxEmbryoEndingShift::getShiftDate, startDate)
                        .lt(CxEmbryoEndingShift::getShiftDate, endDateExclusive)
                        .in(CxEmbryoEndingShift::getShiftIndex, Arrays.asList("01", "02", "03")));
        context.setCxEmbryoEndingShiftIndex(EmbryoEndingStructureMachineExemptionPolicy.buildIndex(
                factoryCode, startDate, endDateExclusive, records));
        if (log.isInfoEnabled()) {
            log.info("成型胎胚收尾班次加载, factoryCode: {}, batchNo: {}, startDate: {}, endDateExclusive: {}, "
                            + "recordCount: {}, embryoEndingShifts: {}",
                    factoryCode, context.getBatchNo(), startDate, endDateExclusive,
                    records.size(), context.getCxEmbryoEndingShiftIndex());
        }
    }

    /**
     * 加载交班收尾证据（与成型侧 {@code ScheduleServiceImpl#filterHandoverStoppedEndings} 的判定②③同源）。
     *
     * <p>判定②：上一批窗口 1-3 班存在 {@code SHIFT_SOURCE=1} 的已排程收尾行——
     * 即「D-2 早班(02)、D-2 中班(03)、D-1 夜班(01)」三个班次键任一命中；
     * 夜班归属日取结束日，与收尾班次表写入口径一致。</p>
     *
     * <p>判定③：交班在机标识 {@code HANDOVER_ONLINE='1'}（仍在产）的胎胚集合；
     * T/T-1 两天一起加载，任一命中即视为在产（与成型侧在机加载窗口一致）。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 工厂编码
     * @param targetDate  排程目标日（即业务口中的“排 11-01”，对应上下文 targetDate，不能用窗口起始日 scheduleDate）
     */
    private void loadCxHandoverStoppedEndingEvidence(LhScheduleContext context, String factoryCode,
                                                     Date targetDate) {
        // 注意：D 必须取排程目标日（targetDate），上下文里的 scheduleDate 是窗口起始日（targetDate 的前一天），
        // 用它推 D-2/D-1 会让整批窗口早一天，导致成型已收尾的胎胚在硫化侧漏判（如 215104676）。
        Date tDay = LhScheduleTimeUtil.clearTime(targetDate);
        Date yesterday = LhScheduleTimeUtil.addDays(tDay, -1);
        Date beforeYesterday = LhScheduleTimeUtil.addDays(tDay, -2);
        // 1. 判定②：上一批窗口 1-3 班（D-2 早、D-2 中、D-1 夜）的已排程收尾行，按胎胚归集
        //    （兼容历史「胎胚+产品状态」行：本判定只关心胎胚维度）
        List<CxEmbryoEndingShift> endingRows = cxEmbryoEndingShiftMapper.selectList(
                new LambdaQueryWrapper<CxEmbryoEndingShift>()
                        .eq(CxEmbryoEndingShift::getFactoryCode, factoryCode)
                        .eq(CxEmbryoEndingShift::getShiftSource, "1")
                        .in(CxEmbryoEndingShift::getShiftDate, beforeYesterday, yesterday)
                        .in(CxEmbryoEndingShift::getShiftIndex, Arrays.asList("01", "02", "03")));
        Set<String> endingEmbryoSet = endingRows.stream()
                .filter(row -> Objects.nonNull(row.getShiftDate()) && Objects.nonNull(row.getShiftIndex()))
                .filter(row -> isHandoverEndingShiftKey(row.getShiftDate(), row.getShiftIndex(),
                        beforeYesterday, yesterday))
                .map(CxEmbryoEndingShift::getEmbryoCode)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        context.setCxHandoverEndingEmbryoSet(endingEmbryoSet);
        // 2. 判定③：交班在机（HANDOVER_ONLINE='1'）的胎胚集合；在机表 MATERIAL_CODE 字段实际存胎胚号
        List<CxMachineOnlineInfo> onlineInfos = cxMachineOnlineInfoMapper.selectList(
                new LambdaQueryWrapper<CxMachineOnlineInfo>()
                        .eq(CxMachineOnlineInfo::getFactoryCode, factoryCode)
                        .in(CxMachineOnlineInfo::getOnlineDate, yesterday, tDay)
                        .eq(CxMachineOnlineInfo::getHandoverOnline, HANDOVER_ONLINE_FLAG_ON));
        Set<String> inProdEmbryoSet = onlineInfos.stream()
                .map(CxMachineOnlineInfo::getMaterialCode)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        context.setCxHandoverInProdEmbryoSet(inProdEmbryoSet);
        log.info("交班收尾证据加载, factoryCode: {}, targetDate: {}, 收尾行数: {}, 收尾行胎胚数: {}, 交班在产胎胚数: {}",
                factoryCode, LhScheduleTimeUtil.formatDate(tDay),
                endingRows.size(), endingEmbryoSet.size(), inProdEmbryoSet.size());
    }

    /**
     * 判断收尾行是否属于「上一批窗口 1-3 班」：D-2 早班(02)/中班(03)、D-1 夜班(01)。
     *
     * @param shiftDate       收尾班次归属日（夜班取结束日）
     * @param shiftIndex      班次类型编码（01-夜班、02-早班、03-中班）
     * @param beforeYesterday D-2 日
     * @param yesterday       D-1 日
     * @return true=命中上一批窗口 1-3 班
     */
    static boolean isHandoverEndingShiftKey(Date shiftDate, String shiftIndex,
                                            Date beforeYesterday, Date yesterday) {
        if (Objects.isNull(shiftDate) || StringUtils.isEmpty(shiftIndex)) {
            return false;
        }
        String shiftDateText = LhScheduleTimeUtil.formatDate(shiftDate);
        if (Objects.isNull(shiftDateText)) {
            return false;
        }
        if (shiftDateText.equals(LhScheduleTimeUtil.formatDate(beforeYesterday))) {
            return "02".equals(shiftIndex) || "03".equals(shiftIndex);
        }
        return shiftDateText.equals(LhScheduleTimeUtil.formatDate(yesterday)) && "01".equals(shiftIndex);
    }

    /**
     * 初始化本工厂排程基础数据，等待所有输入完成后再计算派生账本。
     * 成型收尾索引与原硫化收尾标识分别加载，后续排产只读冻结输入。
     *
     * @param context 当前工厂及排程窗口上下文
     */
    @Override
    public void loadAllBaseData(LhScheduleContext context) {
        long totalStartTime = System.currentTimeMillis();
        String factoryCode = context.getFactoryCode();
        Date scheduleDate = context.getScheduleDate();
        Date targetDate = context.getScheduleTargetDate();
        log.info("[DataInit] 开始全部初始化：factory={}, targetDate={}, scheduleDate={}, thread={}",
                factoryCode,
                LhScheduleTimeUtil.formatDate(targetDate),
                LhScheduleTimeUtil.formatDate(scheduleDate),
                Thread.currentThread().getName());

        // 加载排程时间范围：[startDate, endDate) 覆盖 T～T+(SCHEDULE_DAYS-1)，与连续排程窗口日历日一致
        Date startDate = LhScheduleTimeUtil.clearTime(scheduleDate);
        int scheduleDays = LhScheduleTimeUtil.getScheduleDays(context);
        Date endDate = LhScheduleTimeUtil.addDays(startDate, scheduleDays);
        // 月计划归集发生在班次窗口初始化之前，因此必须直接使用本方法已计算出的窗口末日，
        // 不能依赖此时尚未写入上下文的 windowEndDate。
        Date scheduleWindowEndDate = LhScheduleTimeUtil.addDays(endDate, -1);
        Map<String, LocalDate> continuationReduceDimensionMonthMap =
                this.resolveContinuationReduceDimensionMonthMap(scheduleWindowEndDate);
        int earlyProductionDaysThreshold = resolveEarlyProductionDaysThreshold(context);
        /*
         * SKU 提前生产固定从窗口结束日额外向后观察 N 个自然日。正式入口已在上下文中
         * 固化截止日；兼容独立测试构造的上下文时按同一公式计算，不再从当前业务日派生。
         */
        Date earlyProductionRangeEndDate = Objects.nonNull(context.getEarlyProductionMaxDate())
                ? LhScheduleTimeUtil.clearTime(context.getEarlyProductionMaxDate())
                : LhScheduleTimeUtil.addDays(scheduleWindowEndDate, earlyProductionDaysThreshold);
        // 月份和结构机台统计查询使用右开区间，固定截止日需要再加一天。
        Date earlyProductionLookupEndDate = LhScheduleTimeUtil.addDays(
                earlyProductionRangeEndDate, 1);
        Map<String, LocalDate> requiredMonthMap = resolveRequiredMonthMap(startDate, earlyProductionLookupEndDate);
        /*
         * 结构收尾对齐只观察固定三天窗口[T,T+2]。该月份集合必须与提前生产、续作前后看月份隔离，
         * 否则会额外查询窗口外月份并把远期END_DAY错误纳入最大收尾日期。
         */
        Date structureEndingWindowEndExclusive = LhScheduleTimeUtil.addDays(
                startDate, LhScheduleConstant.STRUCTURE_ENDING_ALIGNMENT_WINDOW_DAYS);
        Map<String, LocalDate> structureEndingWindowMonthMap =
                this.resolveRequiredMonthMap(startDate, structureEndingWindowEndExclusive);
        /*
         * SKU排序的“结构N天内收尾”使用严格小于SYS0304002的包含首尾距离：
         * 当参数为5时，可能命中的最大END_DAY为T+3，因此查询范围为[T,T+4)，共4个自然日。
         * 该月份集合与结构收尾对齐的固定三天集合分别维护，避免排序阈值扩大后改变S4.5选机门禁。
         */
        int structurePriorityEndingDays = Objects.nonNull(context.getScheduleConfig())
                ? context.getScheduleConfig().getStructureEndingDays()
                : context.getParamIntValue(LhScheduleParamConstant.STRUCTURE_ENDING_DAYS,
                LhScheduleConstant.DEFAULT_STRUCTURE_ENDING_DAYS);
        int structurePriorityCandidateDayCount = Math.max(0, structurePriorityEndingDays - 1);
        Date structurePriorityWindowEndExclusive = LhScheduleTimeUtil.addDays(
                startDate, structurePriorityCandidateDayCount);
        Map<String, LocalDate> structurePriorityWindowMonthMap =
                this.resolveRequiredMonthMap(startDate, structurePriorityWindowEndExclusive);
        int continuousMouldOfflineCheckDays = context.getScheduleConfig().getContinuousMouldOfflineCheckDays();
        int requiredMachineLookAheadDays = Math.max(
                continuousMouldOfflineCheckDays,
                LhScheduleConstant.REQUIRED_MACHINE_CROSS_WINDOW_EXTRA_DAYS);
        Date requiredMachineLookupEndDate =
                LhScheduleTimeUtil.addDays(endDate, requiredMachineLookAheadDays);
        Date monthPlanLookupEndDate = requiredMachineLookupEndDate.after(earlyProductionLookupEndDate)
                ? requiredMachineLookupEndDate : earlyProductionLookupEndDate;
        // 续作降模停产保机需读取窗口内每个业务日前后N天原始月计划；月初、月末及跨年时必须加载相邻月份。
        // 月计划额外覆盖续作前看范围；结构机台统计和月完成量至少覆盖排程窗口结束日+提前生产阈值。
        Map<String, LocalDate> monthPlanRequiredMonthMap =
                resolveMonthPlanRequiredMonthMap(startDate, monthPlanLookupEndDate,
                        continuousMouldOfflineCheckDays);
        /*
         * SYS0304002可配置，排序日期范围可能超过月计划或提前生产的常规加载范围。排产版本加载
         * 需要额外覆盖两份结构收尾快照涉及的月份，但月计划本身仍沿用原monthPlanRequiredMonthMap，
         * 避免仅因排序参数扩大而改变SKU归集、日计划或其他排产业务数据范围。
         */
        Map<String, LocalDate> productionVersionRequiredMonthMap =
                new LinkedHashMap<String, LocalDate>(monthPlanRequiredMonthMap);
        productionVersionRequiredMonthMap.putAll(structureEndingWindowMonthMap);
        productionVersionRequiredMonthMap.putAll(structurePriorityWindowMonthMap);
        // 设备停机沿用T-1覆盖范围；目标机台数Map需要覆盖停产保机前N日及窗口后N日，
        // 工作日历再向前多取一天，保证计算范围首日的“前一日停产→当日开产”能跨月准确识别。
        Date calendarControlStartDate = LhScheduleTimeUtil.addDays(startDate, -1);
        Date requiredMachineCalendarStartDate = LhScheduleTimeUtil.addDays(
                startDate, -continuousMouldOfflineCheckDays - 1);
        Date requiredMachineCalendarEndDate = LhScheduleTimeUtil.addDays(
                endDate, requiredMachineLookAheadDays);

        // 获取年月信息（按排程目标日取月计划所属年月）
        Calendar cal = Calendar.getInstance();
        cal.setTime(targetDate);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;

        // 1. 定稿排产版本是月计划、周程滚动调整等任务的前置条件，先单独同步完成。
        //    （若不先同步获取 productionVersion，后续月计划查询会因缺少版本号导致加载不准确。）
        waitForDataInitTasks(runDataInitTaskAsync("月生产计划版本",
                () -> loadFinalProductionVersions(context, factoryCode,
                        productionVersionRequiredMonthMap, year, month),
                () -> StringUtils.isNotEmpty(context.getProductionVersion()) ? 1 : 0));
        if (context.isInterrupted()) {
            log.warn("[DataInit] 基础数据初始化中断：totalCost={}ms, reason={}",
                    System.currentTimeMillis() - totalStartTime, context.getInterruptReason());
            return;
        }

        Date previousDataDate = resolvePreviousDataDate(context, targetDate);
        int machineOnlineLookbackDays = context.getParamIntValue(
                LhScheduleParamConstant.MACHINE_ONLINE_LOOKBACK_DAYS,
                LhScheduleConstant.MACHINE_ONLINE_LOOKBACK_DAYS);

        // 2. 创建异步任务并建立任务间的依赖关系：
        //    - 月生产计划（monthPlanFuture）是特殊物料清单和胎胚库存的前置依赖，后者通过 thenCompose 串联。
        //    - 干冰/喷砂清洗已统一并入设备停机计划，不再加载旧模具清洗表。
        //    - 机台信息与月计划无依赖关系，两者可并发加载。
        CompletableFuture<Void> monthPlanFuture = runDataInitTaskAsync("月生产计划",
                // 显式传入当前排程窗口和提前观察范围，保证基础数据初始化阶段跨月归集口径稳定。
                () -> loadMonthPlan(context, factoryCode, monthPlanRequiredMonthMap,
                        scheduleWindowEndDate, earlyProductionRangeEndDate),
                () -> sizeOf(context.getMonthPlanList()));
        /*
         * 续作降模尺寸排序只观察窗口后的 T+3～T+7。该任务使用专用月份范围和上下文索引，
         * 不合并到通用月计划列表，避免扩大新增、增机、停产保机及提前生产的取数范围。
         */
        CompletableFuture<Void> continuationReduceDimensionMonthPlanFuture = runDataInitTaskAsync(
                "续作降模尺寸排序未来月计划",
                () -> this.loadContinuationReduceDimensionFuturePlan(
                        context, factoryCode, continuationReduceDimensionMonthMap),
                () -> this.sizeOf(context.getContinuationReduceDimensionMonthPlanByMaterialMonthMap()));
        /*
         * 加载年-月的硫化日计划调整信息, 依赖monthPlanFuture设置lhMonthStartDayResult
         */
        CompletableFuture<Void> yearMonthLhDayAdjustFuture = runAfterDataInitTask(monthPlanFuture, "日计划调整",
                () -> loadLhDayPlanAdjust(context, factoryCode),
                () -> sizeOf(context.getAllLhDayPlanAdjustList()));
        //硫化余量数据加载
        CompletableFuture<Void> lhSurplusDataFuture = runDataInitTaskAsync("硫化余量数据加载",
                () -> loadLhSurplusDataInfo(context, factoryCode),
                () -> sizeOf(context.getLhSkuSurplusDataInfo().getAllMonthPlanList()));
        /*
         * 结构转产收尾配置的查询条件包含结构名称，因此必须等待月计划完成后再执行；排产版本已在
         * 上方同步任务中全部写入上下文。调用处同时传入结构收尾对齐固定三天月份和SKU排序
         * 动态阈值月份：加载方法复用相同查询结果，但分别生成两份快照，保证S4.4/S4.5排序与
         * S4.5结构收尾对齐互不改变。后续排序和候选机台循环都只读内存，不再访问数据库。
         */
        CompletableFuture<Void> structureEndingDateFuture = this.runAfterDataInitTask(
                monthPlanFuture, "结构转产收尾配置",
                () -> this.loadStructureEndingDates(
                        context, factoryCode, structureEndingWindowMonthMap,
                        structurePriorityWindowMonthMap),
                () -> this.sizeOf(context.getStructureMaxEndingDateMap())
                        + this.sizeOf(context.getStructurePriorityMaxEndingDateMap()));
        CompletableFuture<Void> monthPlanStatisticsFuture = runDataInitTaskAsync("月计划结构机台统计",
                () -> loadMonthPlanStatistics(context, factoryCode, requiredMonthMap, startDate,
                        earlyProductionLookupEndDate),
                () -> sizeOf(context.getStructurePlanMachineCountMap()));
        CompletableFuture<Void> specialMaterialBomFuture = runAfterDataInitTask(monthPlanFuture, "特殊物料清单",
                () -> loadSpecialMaterialBom(context, factoryCode),
                () -> sizeOf(context.getSpecialMaterialBomList()));
        CompletableFuture<Void> embryoStockFuture = runAfterDataInitTask(monthPlanFuture, "胎胚实时库存",
                () -> loadEmbryoRealtimeStock(context, factoryCode, startDate),
                () -> sizeOf(context.getEmbryoRealtimeStockMap()));
        /*
         * 胎胚最早可供时间只依赖工厂和排程窗口，与月计划胎胚编码无关，必须独立加载。
         * 这样即使当期月计划没有胎胚编码，也不会遗漏按结构配置的新增排产时间下限。
         */
        CompletableFuture<Void> embryoAvailableTimeFuture = runDataInitTaskAsync("胎胚最早可供硫化时间",
                () -> loadStructureEarliestLhTime(context, factoryCode, startDate, endDate),
                () -> sizeOf(context.getStructureEarliestLhTimeMap()));
        CompletableFuture<Void> monthFinishedQtyFuture = runAfterDataInitTask(monthPlanFuture, "月累计完成量",
                () -> loadMaterialMonthFinishedQty(context, factoryCode,
                        requiredMonthMap, LhScheduleTimeUtil.addDays(scheduleDate, -1), year, month),
                () -> sizeOf(context.getMaterialMonthFinishedQtyMap()));
        CompletableFuture<Void> skuMouldRelFuture = runAfterDataInitTask(monthPlanFuture, "SKU与模具关系",
                () -> loadSkuMouldRel(context, factoryCode),
                () -> sizeOf(context.getSkuMouldRelMap()));
        CompletableFuture<Void> modelInfoFuture = runAfterDataInitTask(skuMouldRelFuture, "模具台账",
                () -> loadModelInfo(context, factoryCode),
                () -> sizeOf(context.getModelInfoMap()));
        CompletableFuture<Void> machineInfoFuture = runDataInitTaskAsync("硫化机台信息",
                () -> loadMachineInfo(context, factoryCode),
                () -> sizeOf(context.getMachineInfoMap()));
        // 3. 等待所有无依赖的并行任务完成（含已通过 thenCompose 串联的依赖链）。
        //    使用 CompletableFuture.allOf().join() 实现屏障同步：
        //    - 任一任务抛出异常，join() 会透传 CompletionException，由 waitForDataInitTasks 统一解包。
        //    - 任务间的依赖通过 runAfterDataInitTask（thenCompose）保证执行顺序，
        //      因此此处只需等待顶层 Future 完成即可（底层依赖链会自动传递完成状态）。
        waitForDataInitTasks(
                monthPlanFuture,
                runAfterDataInitTask(monthPlanFuture, "喷砂共模未来计划",
                        () -> this.loadSandBlastFuturePlans(context, factoryCode, monthPlanRequiredMonthMap),
                        () -> sizeOf(context.getSandBlastFuturePlanList())),
                this.runDataInitTaskAsync("成型胎胚收尾班次",
                        () -> this.loadCxEmbryoEndingShifts(context, factoryCode, startDate),
                        () -> this.sizeOf(context.getCxEmbryoEndingShiftIndex())),
                this.runDataInitTaskAsync("交班收尾证据",
                        // D 取排程目标日：与成型侧 filterHandoverStoppedEndings 用 scheduleDate（=目标日）同口径；
                        // 上下文 scheduleDate 是窗口起始日（目标日的前一天），传它会让窗口整体早一天
                        () -> this.loadCxHandoverStoppedEndingEvidence(context, factoryCode, targetDate),
                        () -> context.getCxHandoverEndingEmbryoSet().size()),
                continuationReduceDimensionMonthPlanFuture,
                yearMonthLhDayAdjustFuture,
                lhSurplusDataFuture,
                structureEndingDateFuture,
                monthPlanStatisticsFuture,
                specialMaterialBomFuture,
                embryoStockFuture,
                embryoAvailableTimeFuture,
                runDataInitTaskAsync("结构胎胚首班限量",
                        () -> this.loadStructureTreadCount(context, factoryCode),
                        () -> sizeOf(context.getStructureTreadCountMap())),
                runDataInitTaskAsync("工作日历",
                        () -> loadWorkCalendar(context, factoryCode,
                                requiredMachineCalendarStartDate, requiredMachineCalendarEndDate),
                        () -> sizeOf(context.getWorkCalendarList())),
                runDataInitTaskAsync("SKU日硫化产能",
                        () -> loadSkuLhCapacity(context, factoryCode),
                        () -> sizeOf(context.getSkuLhCapacityMap())),
                runDataInitTaskAsync("设备停机计划",
                        () -> loadDevicePlanShut(context, factoryCode, calendarControlStartDate, endDate),
                        () -> sizeOf(context.getDevicePlanShutList())),
                skuMouldRelFuture,
                modelInfoFuture,
                machineInfoFuture,
                runAfterDataInitTask(CompletableFuture.allOf(machineInfoFuture, monthPlanFuture),
                        "硫化机专供结构",
                        () -> machineSupplyStructureRule.loadAndAttach(context, factoryCode),
                        () -> sizeOf(context.getStructureDedicatedMachineContextMap())),
                runDataInitTaskAsync("前日物料日完成量",
                        () -> loadDayFinishQty(context, factoryCode, previousDataDate),
                        () -> sizeOf(context.getMaterialDayFinishedQtyMap())),
                monthFinishedQtyFuture,
                runDataInitTaskAsync("T日排程班次完成量",
                        () -> loadScheDayFinishQty(context, factoryCode, scheduleDate),
                        () -> sizeOf(context.getMaterialScheDayFinishQtyMap())),
                runDataInitTaskAsync("物料信息",
                        () -> loadMaterialInfo(context, factoryCode),
                        () -> sizeOf(context.getMaterialInfoMap())),
                runDataInitTaskAsync("胶囊卡盘分组",
                        () -> loadCapsuleChuck(context, factoryCode),
                        () -> sizeOf(context.getCapsuleSpecPeerMap()) + sizeOf(context.getCapsuleProSizePeerMap())),
                runDataInitTaskAsync("MES硫化在机信息",
                        () -> loadMachineOnlineInfo(context, factoryCode, startDate, machineOnlineLookbackDays),
                        () -> sizeOf(context.getMachineOnlineInfoMap())),
                runDataInitTaskAsync("硫化定点机台",
                        () -> loadSpecifyMachine(context, factoryCode),
                        () -> sizeOf(context.getSpecifyMachineMap())),
                runDataInitTaskAsync("硫化机胶囊已使用次数",
                        () -> loadCapsuleUsage(context, factoryCode, scheduleDate),
                        () -> sizeOf(context.getCapsuleUsageMap())),
                runDataInitTaskAsync("设备保养计划",
                        () -> loadMaintenancePlan(context, factoryCode),
                        () -> sizeOf(context.getMaintenancePlanMap())),
                runDataInitTaskAsync("前日硫化排程结果",
                        () -> loadPreviousScheduleResults(context, factoryCode, targetDate),
                        () -> sizeOf(context.getPreviousScheduleResultList())),
                runDataInitTaskAsync("目标日前一日硫化排程结果",
                        () -> loadTargetPreviousScheduleResults(context, factoryCode, targetDate),
                        () -> sizeOf(context.getTargetPreviousScheduleResultList())),
                runDataInitTaskAsync("反选历史模具交替计划",
                        () -> loadHistoricalReverseMouldChangePlans(context, factoryCode, targetDate),
                        () -> sizeOf(context.getHistoricalReverseMouldChangePlanList())),
                runDataInitTaskAsync("SKU与示方书关系",
                        () -> loadSkuConstructionRef(context, factoryCode),
                        () -> sizeOf(context.getSkuConstructionRefMap())),
                runDataInitTaskAsync("硫化示方历史排程结果",
                        () -> loadHistoryCureFormulaResults(context, factoryCode, targetDate),
                        () -> sizeOf(context.getPreviousCureFormulaResultList())),
                // SKU减量清单：按工厂批量加载并构建四维索引，供S4.3归集后统一前置过滤命中SKU
                runDataInitTaskAsync("SKU减量清单",
                        () -> skuDecrementChecker.loadAndAttachDecrementIndex(context),
                        () -> sizeOf(context.getSkuDecrementKeySet()))
        );

        // 年度精准计划完整性只做告警：不自动生成计划、不阻断其他机台排程，
        // 但同时写应用日志和排程过程日志，便于 MES/设备主数据侧闭环补齐或去重。
        LhPrecisionDatePolicy.rebuildIndex(context);
        auditAnnualMaintenancePlan(context);

        // 4. 胎胚收尾标识：依赖月计划、胎胚库存、月累计完成量、T日班次完成量、前日排程结果等均已就绪，
        //    故在屏障同步之后计算；以胎胚维度合并硫化余量并按主销参与情况判定收尾。
        this.loadEmbryoEndingFlagMap(context);

        // 清洗初始化单独冻结物料状态余量，供正式窗口及延期副本读取。
        this.loadCleaningInitialSurplusQtyMap(context);

        // 5. 目标机台数统一Map预计算：依赖工作日历和月计划均已就绪，覆盖停产保机前N日、
        //    实际排程窗口、T+3增机及特殊材料窗口后两日判断；以物料+产品状态+自然日为完整维度，
        //    供续作降模、续作加机台、新增排产和特殊材料置换统一查询目标总机台数。
        this.lhDailyMouldCalcService.loadDailyMouldSummary(context);

        if (context.isInterrupted()) {
            log.warn("基础数据加载中断, 工厂: {}, 目标日: {}, T日: {}, 原因: {}",
                    factoryCode, LhScheduleTimeUtil.formatDate(targetDate),
                    LhScheduleTimeUtil.formatDate(scheduleDate), context.getInterruptReason());
            return;
        }
        // 基础数据屏障和中断检查完成后冻结一次上限，早于续作预演及分配；异常沿用加载失败机制。
        this.executeDataInitTask("历史换模限额快照",
                () -> historicalMouldChangeQuotaService.initializeSnapshot(context),
                () -> context.getMouldChangeQuotaSnapshot().getEffectiveLimits().size());
        log.info("基础数据加载完成, 工厂: {}, 目标日: {}, T日: {}",
                factoryCode, LhScheduleTimeUtil.formatDate(targetDate), LhScheduleTimeUtil.formatDate(scheduleDate));
        log.info("[DataInit] 全部初始化完成：totalCost={}ms", System.currentTimeMillis() - totalStartTime);
    }

    /**
     * 批量计算硫化日计划导出所需的前日物料余量，共用正式排程的计划选择、首计划日和计算方法。
     *
     * @param context 已按前日目标日期初始化的只读上下文
     * @param requestedSkus 待核对的物料及产品状态键
     * @return 按物料及产品状态索引的公共余量，缺少来源的键不返回
     */
    @Override
    public Map<String, Integer> loadExportSkuSurplus(LhScheduleContext context, Set<String> requestedSkus) {
        String factory = context.getFactoryCode();
        LocalDate target = toLocalDate(context.getScheduleTargetDate());
        Date earlyEnd = context.getEarlyProductionMaxDate();
        // 月初或月末的归集行可能属于相邻月份，按正式排程的月计划前后看范围加载。
        int lookAroundDays = context.getScheduleConfig().getContinuousMouldOfflineCheckDays();
        int lookAheadDays = Math.max(lookAroundDays, LhScheduleConstant.REQUIRED_MACHINE_CROSS_WINDOW_EXTRA_DAYS);
        Date lookupEnd = LhScheduleTimeUtil.addDays(context.getWindowEndDate(), lookAheadDays);
        Date lastPlanDay = lookupEnd.after(earlyEnd) ? lookupEnd : earlyEnd;
        Map<String, LocalDate> months = resolveMonthPlanRequiredMonthMap(context.getScheduleDate(),
                LhScheduleTimeUtil.addDays(lastPlanDay, 1), lookAroundDays);
        loadFinalProductionVersions(context, factory, months, target.getYear(), target.getMonthValue());
        if (context.isInterrupted()) {
            return Collections.emptyMap();
        }
        // 与正式排程共用定稿行选择及窗口外首计划日，只加载核对栏消费的基础数据。
        loadMonthPlan(context, factory, months, context.getWindowEndDate(), earlyEnd);
        loadLhSurplusDataInfo(context, factory);
        if (context.getLhSkuSurplusDataInfo() == null) {
            return Collections.emptyMap();
        }
        Map<String, Integer> quantities = new HashMap<>(requestedSkus.size());
        for (FactoryMonthPlanProductionFinalResult plan : context.getMonthPlanList()) {
            String key = MonthPlanDateResolver.buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus());
            if (requestedSkus.contains(key)) {
                LhSkuSurplusVO value = scheduleAdjustHandler.resolveSurplusAndFinishedQty(context, plan);
                if (value != null && value.getSurplusQty() != null) {
                    quantities.put(key, value.getSurplusQty());
                }
            }
        }
        return quantities;
    }

    /**
     * 仅加载硫化余量计算所需的基础数据（供成型侧 Feign 批量余量接口、日排产进度报表等只读场景复用，
     * 不执行完整排程初始化）。
     *
     * <p>与 {@link #loadAllBaseData(LhScheduleContext)} 中"月计划、日计划调整量、月累计完成量、
     * T日班次完成量"四类数据的加载口径保持一致，按依赖顺序串行执行：
     * 定稿排产版本（月计划与 planStartDate 的前置）→ 月计划（内部设置 planStartDate）→
     * 日计划调整量 → 月累计完成量 → T日班次完成量 → 前日物料日完成量 → 前日排程结果 → 工作日历。</p>
     *
     * <p>月份范围取「排程窗口与提前生产观察期」和调用方传入的报表末端的较大者。调用方必须先把
     * 报表末端按"可能需要覆盖的最远月份"传入（例如次月月末），加载完成后再按定稿版本判断是否裁剪；
     * 若先裁剪再调用，次月定稿版本永远不会进入加载月份范围。</p>
     *
     * <p>调用方需先构造好 context 的日期/参数字段（scheduleDate、scheduleTargetDate、
     * windowEndDate、scheduleConfig、earlyProductionMaxDate）。</p>
     *
     * @param context            排程上下文（日期/参数字段已就绪，仅缺余量相关数据）
     * @param reportRangeEndDate 报表日期末端（可为空，为空时只覆盖排程窗口与提前生产观察期）
     */
    @Override
    public void loadMonthSurplusData(LhScheduleContext context, Date reportRangeEndDate) {
        String factoryCode = context.getFactoryCode();
        Date scheduleDate = context.getScheduleDate();
        Date targetDate = context.getScheduleTargetDate();

        // 排程窗口 [T, T+(scheduleDays-1)]，与 loadAllBaseData 口径一致
        Date startDate = LhScheduleTimeUtil.clearTime(scheduleDate);
        int scheduleDays = LhScheduleTimeUtil.getScheduleDays(context);
        Date endDate = LhScheduleTimeUtil.addDays(startDate, scheduleDays);
        Date scheduleWindowEndDate = LhScheduleTimeUtil.addDays(endDate, -1);
        int earlyProductionDaysThreshold = resolveEarlyProductionDaysThreshold(context);
        Date earlyProductionRangeEndDate = Objects.nonNull(context.getEarlyProductionMaxDate())
                ? LhScheduleTimeUtil.clearTime(context.getEarlyProductionMaxDate())
                : LhScheduleTimeUtil.addDays(scheduleWindowEndDate, earlyProductionDaysThreshold);
        Date earlyProductionLookupEndDate = LhScheduleTimeUtil.addDays(earlyProductionRangeEndDate, 1);
        // 报表末端按右开区间参与比较：与提前生产观察期末端取较大者，
        // 保证次月定稿版本与次月定稿行都进入加载月份范围
        Date lookupEndDate = earlyProductionLookupEndDate;
        if (Objects.nonNull(reportRangeEndDate)) {
            Date reportLookupEndDate = LhScheduleTimeUtil.addDays(
                    LhScheduleTimeUtil.clearTime(reportRangeEndDate), 1);
            if (reportLookupEndDate.after(lookupEndDate)) {
                lookupEndDate = reportLookupEndDate;
            }
        }
        Map<String, LocalDate> requiredMonthMap = resolveRequiredMonthMap(startDate, lookupEndDate);

        // 主月（排程目标日所在月）
        Calendar cal = Calendar.getInstance();
        cal.setTime(targetDate);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;

        // ① 定稿排产版本：月计划加载与 planStartDate 的前置条件
        loadFinalProductionVersions(context, factoryCode, requiredMonthMap, year, month);
        if (context.isInterrupted()) {
            return;
        }
        // ② 月计划（内部会设置 planStartDate，即次月定稿口径）
        loadMonthPlan(context, factoryCode, requiredMonthMap, scheduleWindowEndDate, earlyProductionRangeEndDate);
        // ③ 硫化日计划调整量
        loadLhDayPlanAdjust(context, factoryCode);
        // ④ 月累计完成量（截止 T-1 日）
        loadMaterialMonthFinishedQty(context, factoryCode, requiredMonthMap,
                LhScheduleTimeUtil.addDays(scheduleDate, -1), year, month);
        // ⑤ T日排程班次完成量
        loadScheDayFinishQty(context, factoryCode, scheduleDate);
        // ⑥ 前日物料日完成量：月累计完成量维度缺失时的余量计算兜底分支
        loadDayFinishQty(context, factoryCode, resolvePreviousDataDate(context, targetDate));
        // ⑦ 前日排程结果：前日完成量兜底分支
        loadPreviousScheduleResults(context, factoryCode, targetDate);
        // ⑧ 工作日历：目标机台数计算依赖。起始日前一天用于月初“开产首日”跨月判断，末端按右开边界
        loadWorkCalendar(context, factoryCode, LhScheduleTimeUtil.addDays(startDate, -1), lookupEndDate);
    }

    /**
     * 异步执行基础数据初始化任务。
     * <p>使用 CompletableFuture.runAsync 将任务提交到 lhDataInitExecutor 线程池执行，
     * 实现多个数据源并行加载，缩短总初始化耗时。
     * 任务名 + 数据量统计 Supplier 用于日志监控，便于排查初始化瓶颈。</p>
     *
     * @param taskName      任务名称
     * @param task          初始化逻辑
     * @param countSupplier 数据量统计
     * @return 异步任务
     */
    private CompletableFuture<Void> runDataInitTaskAsync(String taskName, Runnable task, IntSupplier countSupplier) {
        return CompletableFuture.runAsync(() -> executeDataInitTask(taskName, task, countSupplier), lhDataInitExecutor);
    }

    /**
     * 在依赖任务完成后异步执行后续初始化任务。
     * <p>使用 thenCompose 实现异步任务的链式编排：当 dependency 正常完成后，
     * 自动提交后续 task 到同一线程池执行，保证 B 依赖 A 的执行顺序。
     * 注意：dependency 失败时后续任务不会执行，异常会沿 Future 链传播到 waitForDataInitTasks。</p>
     *
     * @param dependency    前置任务
     * @param taskName      任务名称
     * @param task          初始化逻辑
     * @param countSupplier 数据量统计
     * @return 异步任务
     */
    private CompletableFuture<Void> runAfterDataInitTask(CompletableFuture<Void> dependency, String taskName,
                                                         Runnable task, IntSupplier countSupplier) {
        return dependency.thenCompose(result -> runDataInitTaskAsync(taskName, task, countSupplier));
    }

    /**
     * 执行单个基础数据初始化任务并打印耗时。
     * <p>该方法在 lhDataInitExecutor 线程池的 worker 线程中执行（由 CompletableFuture.runAsync 调度），
     * 因此 Thread.currentThread().getName() 可用于监控线程池资源使用情况。
     * 任何运行时异常都会从 submit 的 Runnable 中透出，被 CompletableFuture 捕获并包装为 CompletionException，
     * 最终由 waitForDataInitTasks 统一处理。</p>
     *
     * @param taskName      任务名称
     * @param task          初始化逻辑
     * @param countSupplier 数据量统计
     */
    private void executeDataInitTask(String taskName, Runnable task, IntSupplier countSupplier) {
        long startTime = System.currentTimeMillis();
        String threadName = Thread.currentThread().getName();
        log.info("[DataInit] 开始初始化：task={}, thread={}", taskName, threadName);
        try {
            task.run();
            long cost = System.currentTimeMillis() - startTime;
            log.info("[DataInit] 完成初始化：task={}, count={}, cost={}ms, thread={}",
                    taskName, resolveDataInitTaskCount(taskName, countSupplier), cost, threadName);
        } catch (Throwable e) {
            long cost = System.currentTimeMillis() - startTime;
            log.error("[DataInit] 初始化失败：task={}, cost={}ms, thread={}, error={}",
                    taskName, cost, threadName, e.getMessage(), e);
            if (e instanceof RuntimeException) {
                throw (RuntimeException) e;
            }
            if (e instanceof Error) {
                throw (Error) e;
            }
            throw new IllegalStateException("基础数据初始化失败", e);
        }
    }

    /**
     * 等待基础数据初始化任务完成并透传真实异常。
     * <p>使用 CompletableFuture.allOf 聚合所有并行任务，join() 同步阻塞等待：
     * - 所有 Future 都正常完成则返回。
     * - 任一 Future 抛出异常，join() 抛出 CompletionException，通过 unwrapCompletionException 递归解包，
     * 透传业务异常（RuntimeException / Error），避免线程池包装异常被吞掉。
     * - 主线程在此阻塞，确保 loadAllBaseData 返回时所有基础数据已就绪。</p>
     *
     * @param futures 初始化任务集合
     */
    private void waitForDataInitTasks(CompletableFuture<?>... futures) {
        try {
            CompletableFuture.allOf(futures).join();
        } catch (CompletionException e) {
            Throwable cause = unwrapCompletionException(e);
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IllegalStateException("基础数据初始化失败", cause);
        }
    }

    /**
     * 获取任务数据量，避免统计日志影响初始化结果。
     *
     * @param taskName      任务名称
     * @param countSupplier 数据量统计
     * @return 数据量
     */
    private int resolveDataInitTaskCount(String taskName, IntSupplier countSupplier) {
        try {
            return countSupplier.getAsInt();
        } catch (RuntimeException e) {
            log.warn("[DataInit] 初始化数据量统计失败：task={}, error={}", taskName, e.getMessage());
            return 0;
        }
    }

    /**
     * 解包 CompletableFuture 包装异常。
     * <p>CompletableFuture.allOf().join() 抛出的 CompletionException 可能嵌套多层，
     * 需要递归解包直到找到真实的业务异常根因（如 SQLException、IllegalArgumentException 等），
     * 避免在日志中只看到 CompletionException 代理类而丢失原始错误信息。</p>
     *
     * @param throwable 异常
     * @return 根因异常
     */
    private Throwable unwrapCompletionException(Throwable throwable) {
        Throwable cause = throwable;
        while (cause instanceof CompletionException && Objects.nonNull(cause.getCause())) {
            cause = cause.getCause();
        }
        return cause;
    }

    /**
     * 统计集合大小。
     *
     * @param collection 集合
     * @return 数量
     */
    private int sizeOf(Collection<?> collection) {
        return CollectionUtils.isEmpty(collection) ? 0 : collection.size();
    }

    /**
     * 统计Map大小。
     *
     * @param map Map
     * @return 数量
     */
    private int sizeOf(Map<?, ?> map) {
        return CollectionUtils.isEmpty(map) ? 0 : map.size();
    }

    /**
     * 解析SKU提前生产天数阈值。
     *
     * @param context 排程上下文
     * @return 提前生产天数阈值，范围1～31
     */
    private int resolveEarlyProductionDaysThreshold(LhScheduleContext context) {
        int threshold;
        if (Objects.nonNull(context) && Objects.nonNull(context.getScheduleConfig())) {
            threshold = context.getScheduleConfig().getEarlyProductionDaysThreshold();
        } else if (Objects.nonNull(context)) {
            threshold = context.getParamIntValue(LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD,
                    LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD);
        } else {
            threshold = LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        if (threshold <= 0) {
            return LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        return Math.min(threshold, LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD);
    }

    /**
     * 解析本次排程需要访问的月计划月份集合。
     * <p>范围覆盖排程窗口和SKU提前生产向后观察日期，按自然月去重后用于批量加载月计划，避免策略层循环查库。</p>
     *
     * @param startDate        开始日期，包含当天
     * @param endDateExclusive 结束日期，不含当天
     * @return key=year_month，value=该月月初
     */
    private Map<String, LocalDate> resolveRequiredMonthMap(Date startDate, Date endDateExclusive) {
        Map<String, LocalDate> requiredMonthMap = new LinkedHashMap<String, LocalDate>(4);
        LocalDate startLocalDate = toLocalDate(startDate);
        LocalDate endExclusiveLocalDate = toLocalDate(endDateExclusive);
        if (Objects.isNull(startLocalDate) || Objects.isNull(endExclusiveLocalDate)
                || !startLocalDate.isBefore(endExclusiveLocalDate)) {
            return requiredMonthMap;
        }
        LocalDate cursor = startLocalDate;
        while (cursor.isBefore(endExclusiveLocalDate)) {
            LocalDate monthStartDate = cursor.withDayOfMonth(1);
            requiredMonthMap.putIfAbsent(MonthPlanDateResolver.buildYearMonthKey(
                    monthStartDate.getYear(), monthStartDate.getMonthValue()), monthStartDate);
            cursor = cursor.plusDays(1);
        }
        return requiredMonthMap;
    }

    /**
     * 加载结构转产表中的结构最大收尾自然日，并生成相互隔离的业务快照。
     *
     * <p>本方法作为月计划任务的后置基础数据任务执行：先从已加载月计划提取本次参与排产的
     * 结构名称，再分别按“结构收尾对齐固定三天窗口”和“SKU排序参数窗口”检查月份版本并构建
     * 快照。两个场景查询条件完全一致，同一自然月只查询一次；但各自只合并本场景月份内的数据，
     * 避免SKU排序的动态阈值扩大后改变结构收尾对齐选机门禁。</p>
     *
     * @param context                         排程上下文
     * @param factoryCode                     工厂编号
     * @param alignmentWindowMonthMap         结构收尾对齐固定三天窗口覆盖的年月
     * @param structurePriorityWindowMonthMap SKU排序严格小于参数阈值时可能命中的年月
     */
    private void loadStructureEndingDates(
            LhScheduleContext context,
            String factoryCode,
            Map<String, LocalDate> alignmentWindowMonthMap,
            Map<String, LocalDate> structurePriorityWindowMonthMap) {
        Map<String, LocalDate> alignmentMaxEndingDateMap =
                new LinkedHashMap<String, LocalDate>(16);
        Map<String, LocalDate> structurePriorityMaxEndingDateMap =
                new LinkedHashMap<String, LocalDate>(16);
        /*
         * 每次基础数据初始化先覆盖为空快照。某个场景月份为空、版本缺失、无配置或END_DAY全空时，
         * 该场景按“不命中”处理，且不会把上一批次或另一业务场景的数据带入本轮排程。
         */
        context.setStructureMaxEndingDateMap(alignmentMaxEndingDateMap);
        context.setStructurePriorityMaxEndingDateMap(structurePriorityMaxEndingDateMap);
        Set<String> structureNameSet = this.resolveStructureNamesForEndingConfiguration(context);
        if (CollectionUtils.isEmpty(structureNameSet)) {
            log.info("结构转产收尾配置跳过加载, factoryCode: {}, reason: 本次月计划结构为空",
                    factoryCode);
            return;
        }

        // 两个场景共用单次任务内的查询缓存，避免重叠月份重复访问结构转产表。
        Map<String, List<MpStructureAllocation>> allocationQueryCache =
                new LinkedHashMap<String, List<MpStructureAllocation>>(4);
        this.loadStructureEndingDateSnapshot(
                context, factoryCode, "结构收尾对齐", alignmentWindowMonthMap,
                structureNameSet, alignmentMaxEndingDateMap, allocationQueryCache);
        this.loadStructureEndingDateSnapshot(
                context, factoryCode, "SKU排序", structurePriorityWindowMonthMap,
                structureNameSet, structurePriorityMaxEndingDateMap, allocationQueryCache);
        log.info("结构转产收尾配置加载完成, factoryCode: {}, queryMonthCount: {}, "
                        + "alignmentStructureCount: {}, priorityStructureCount: {}",
                factoryCode, allocationQueryCache.size(), alignmentMaxEndingDateMap.size(),
                structurePriorityMaxEndingDateMap.size());
    }

    /**
     * 按单个业务场景的月份范围构建结构最大收尾日期快照。
     *
     * <p>跨月或跨年时必须为范围内每个自然月取得该月排产版本；任一版本缺失时仅清空当前
     * 场景快照，不影响另一场景。每条END_DAY与查询记录所属年月组合为完整LocalDate，同结构
     * 多条记录及跨月记录统一取最大自然日。</p>
     *
     * @param context              排程上下文
     * @param factoryCode          工厂编号
     * @param businessScene        业务场景，用于日志区分
     * @param windowMonthMap       当前场景覆盖的年月
     * @param structureNameSet     本次参与排产的结构名称集合
     * @param maxEndingDateMap     当前场景待写入的结构最大收尾日期快照
     * @param allocationQueryCache 本次基础数据任务内按年月复用的查询结果
     */
    private void loadStructureEndingDateSnapshot(
            LhScheduleContext context,
            String factoryCode,
            String businessScene,
            Map<String, LocalDate> windowMonthMap,
            Set<String> structureNameSet,
            Map<String, LocalDate> maxEndingDateMap,
            Map<String, List<MpStructureAllocation>> allocationQueryCache) {
        if (CollectionUtils.isEmpty(windowMonthMap)) {
            log.info("结构转产收尾配置跳过场景加载, factoryCode: {}, businessScene: {}, "
                            + "reason: 参数阈值下不存在可命中的自然日",
                    factoryCode, businessScene);
            return;
        }
        if (!this.hasCompleteStructureEndingProductionVersions(
                context, factoryCode, businessScene, windowMonthMap)) {
            return;
        }
        int queriedRowCount = 0;
        for (Map.Entry<String, LocalDate> monthEntry : windowMonthMap.entrySet()) {
            String monthKey = monthEntry.getKey();
            LocalDate monthStartDate = monthEntry.getValue();
            String productionVersion = this.resolveProductionVersion(
                    context, monthStartDate.getYear(), monthStartDate.getMonthValue());
            List<MpStructureAllocation> allocationList;
            if (allocationQueryCache.containsKey(monthKey)) {
                allocationList = allocationQueryCache.get(monthKey);
            } else {
                allocationList = this.queryStructureEndingAllocations(
                        factoryCode, monthStartDate, productionVersion, structureNameSet);
                allocationQueryCache.put(monthKey, CollectionUtils.isEmpty(allocationList)
                        ? Collections.<MpStructureAllocation>emptyList() : allocationList);
            }
            queriedRowCount += CollectionUtils.isEmpty(allocationList) ? 0 : allocationList.size();
            if (CollectionUtils.isEmpty(allocationList)) {
                log.info("结构转产收尾配置未查询到记录, factoryCode: {}, businessScene: {}, "
                                + "year: {}, month: {}, productionVersion: {}, planType: {}, "
                                + "structureCount: {}",
                        factoryCode, businessScene, monthStartDate.getYear(),
                        monthStartDate.getMonthValue(), productionVersion,
                        STRUCTURE_ALLOCATION_NORMAL_PLAN_TYPE, structureNameSet.size());
                continue;
            }
            allocationList.stream()
                    .filter(Objects::nonNull)
                    .forEach(allocation -> this.mergeStructureMaxEndingDate(
                            maxEndingDateMap, allocation, monthStartDate, factoryCode,
                            productionVersion));
        }
        log.info("结构转产收尾配置场景快照完成, factoryCode: {}, businessScene: {}, "
                        + "windowMonths: {}, queryStructureCount: {}, queriedRowCount: {}, "
                        + "validStructureCount: {}",
                factoryCode, businessScene, windowMonthMap.keySet(), structureNameSet.size(),
                queriedRowCount, maxEndingDateMap.size());
        log.debug("结构转产收尾配置最大日期快照, factoryCode: {}, businessScene: {}, config: {}",
                factoryCode, businessScene, maxEndingDateMap);
    }

    /**
     * 从已经完成加载的月计划中提取结构收尾配置查询所需的结构名称。
     *
     * @param context 排程上下文
     * @return 去重且保持月计划顺序的非空结构名称集合
     */
    private Set<String> resolveStructureNamesForEndingConfiguration(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMonthPlanList())) {
            return new LinkedHashSet<String>(0);
        }
        int initialCapacity = Math.max(16, context.getMonthPlanList().size());
        return context.getMonthPlanList().stream()
                .filter(Objects::nonNull)
                .map(FactoryMonthPlanProductionFinalResult::getStructureName)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(
                        () -> new LinkedHashSet<String>(initialCapacity)));
    }

    /**
     * 校验当前业务场景覆盖月份是否都已加载各自排产版本。
     *
     * @param context                排程上下文
     * @param factoryCode            工厂编号
     * @param businessScene          业务场景，用于日志区分
     * @param scheduleWindowMonthMap 当前场景覆盖的年月
     * @return true-所有月份版本完整；false-至少一个月份版本缺失
     */
    private boolean hasCompleteStructureEndingProductionVersions(
            LhScheduleContext context,
            String factoryCode,
            String businessScene,
            Map<String, LocalDate> scheduleWindowMonthMap) {
        for (LocalDate monthStartDate : scheduleWindowMonthMap.values()) {
            String productionVersion = this.resolveProductionVersion(
                    context, monthStartDate.getYear(), monthStartDate.getMonthValue());
            if (StringUtils.isEmpty(productionVersion)) {
                log.warn("结构转产收尾配置跳过场景加载, factoryCode: {}, businessScene: {}, "
                                + "year: {}, month: {}, reason: 排产版本为空，禁止跨月复用其他月份版本",
                        factoryCode, businessScene, monthStartDate.getYear(),
                        monthStartDate.getMonthValue());
                return false;
            }
        }
        return true;
    }

    /**
     * 按单个自然月和该月排产版本批量查询结构转产配置。
     *
     * @param factoryCode       工厂编号
     * @param monthStartDate    查询月份月初
     * @param productionVersion 该月排产版本
     * @param structureNameSet  本次月计划涉及的结构名称
     * @return 结构转产配置列表
     */
    private List<MpStructureAllocation> queryStructureEndingAllocations(
            String factoryCode,
            LocalDate monthStartDate,
            String productionVersion,
            Set<String> structureNameSet) {
        LambdaQueryWrapper<MpStructureAllocation> wrapper =
                new LambdaQueryWrapper<MpStructureAllocation>()
                        .select(MpStructureAllocation::getStructureName,
                                MpStructureAllocation::getEndDay)
                        .eq(MpStructureAllocation::getFactoryCode, factoryCode)
                        .eq(MpStructureAllocation::getYear, monthStartDate.getYear())
                        .eq(MpStructureAllocation::getMonth, monthStartDate.getMonthValue())
                        .eq(MpStructureAllocation::getProductionVersion, productionVersion)
                        .eq(MpStructureAllocation::getPlanType,
                                STRUCTURE_ALLOCATION_NORMAL_PLAN_TYPE)
                        .in(MpStructureAllocation::getStructureName, structureNameSet);
        return lhMpStructureAllocationMapper.selectList(wrapper);
    }

    /**
     * 将单条结构转产记录还原为完整自然日，并更新该结构的跨月最大收尾日期。
     *
     * @param maxEndingDateMap  结构最大收尾日期缓存
     * @param allocation        结构转产记录
     * @param monthStartDate    记录查询月份月初
     * @param factoryCode       工厂编号
     * @param productionVersion 排产版本
     */
    private void mergeStructureMaxEndingDate(
            Map<String, LocalDate> maxEndingDateMap,
            MpStructureAllocation allocation,
            LocalDate monthStartDate,
            String factoryCode,
            String productionVersion) {
        String structureName = allocation.getStructureName();
        Integer endDay = allocation.getEndDay();
        if (StringUtils.isEmpty(structureName) || Objects.isNull(endDay)) {
            log.info("结构转产收尾配置忽略空值记录, factoryCode: {}, year: {}, month: {}, "
                            + "productionVersion: {}, structureName: {}, endDay: {}",
                    factoryCode, monthStartDate.getYear(), monthStartDate.getMonthValue(),
                    productionVersion, structureName, endDay);
            return;
        }
        LocalDate endingDate;
        try {
            // END_DAY只保存月内日号，必须与查询记录所属年月组合后再参与跨月自然日比较。
            endingDate = monthStartDate.withDayOfMonth(endDay);
        } catch (DateTimeException e) {
            String message = new StringBuilder(192)
                    .append("结构转产收尾日期非法, factoryCode: ").append(factoryCode)
                    .append(", productionVersion: ").append(productionVersion)
                    .append(", structureName: ").append(structureName)
                    .append(", year: ").append(monthStartDate.getYear())
                    .append(", month: ").append(monthStartDate.getMonthValue())
                    .append(", endDay: ").append(endDay)
                    .toString();
            throw new ScheduleException(ScheduleStepEnum.S4_2_DATA_INIT,
                    ScheduleErrorCode.DATA_INCOMPLETE, message, e);
        }
        maxEndingDateMap.merge(structureName, endingDate,
                (existingDate, candidateDate) -> candidateDate.isAfter(existingDate)
                        ? candidateDate : existingDate);
    }

    /**
     * 解析月计划及定稿版本需要加载的月份集合。
     * <p>续作停产保机需要比较窗口内业务日前后N天原始月计划量，因此月计划链路从窗口起点前N天开始，
     * 并由调用方把结束时间扩展到窗口末日后N天；该范围不用于结构统计、完成量等其他基础数据，
     * 避免扩大无关业务口径。</p>
     *
     * @param scheduleStartDate               排程窗口开始日期 T
     * @param endDateExclusive                月计划后看结束日期，不含当天
     * @param continuousMouldOfflineCheckDays 停产保机前后校验自然日数量
     * @return key=year_month，value=该月月初
     */
    private Map<String, LocalDate> resolveMonthPlanRequiredMonthMap(Date scheduleStartDate,
                                                                    Date endDateExclusive,
                                                                    int continuousMouldOfflineCheckDays) {
        int lookAroundDays = Math.max(LhScheduleConstant.MIN_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS,
                Math.min(continuousMouldOfflineCheckDays,
                        LhScheduleConstant.MAX_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS));
        Date monthPlanStartDate = LhScheduleTimeUtil.addDays(scheduleStartDate, -lookAroundDays);
        return resolveRequiredMonthMap(monthPlanStartDate, endDateExclusive);
    }

    /**
     * 解析续作降模尺寸排序专用月计划月份。
     * <p>观察范围固定为排程窗口结束日后第 1～5 天，即标准三天窗口下的 T+3～T+7。</p>
     *
     * @param scheduleWindowEndDate 排程窗口结束日 T+2
     * @return key=year_month，value=对应月月初
     */
    private Map<String, LocalDate> resolveContinuationReduceDimensionMonthMap(Date scheduleWindowEndDate) {
        Date futurePlanStartDate = LhScheduleTimeUtil.addDays(scheduleWindowEndDate, 1);
        Date futurePlanEndDateExclusive = LhScheduleTimeUtil.addDays(
                futurePlanStartDate, LhScheduleConstant.CONTINUATION_REDUCE_DIMENSION_FUTURE_PLAN_DAYS);
        return this.resolveRequiredMonthMap(futurePlanStartDate, futurePlanEndDateExclusive);
    }

    /**
     * 加载月计划结构维度计划硫化机台数。
     * <p>提前生产需要同时读取当前业务日和 futurePlanDate 的 dayN.maxLhMachines，
     * 因此按“排程窗口开始日～窗口结束日+N”真实日期加载，并按 structureName 聚合 SUM 后缓存。</p>
     *
     * @param context          排程上下文
     * @param factoryCode      工厂编号
     * @param requiredMonthMap 年份计划
     * @param startDate        窗口开始日期
     * @param endDateExclusive 窗口结束日期，不含当天
     */
    private void loadMonthPlanStatistics(LhScheduleContext context,
                                         String factoryCode,
                                         Map<String, LocalDate> requiredMonthMap,
                                         Date startDate,
                                         Date endDateExclusive) {
        context.setStructurePlanMachineCountMap(new LinkedHashMap<LocalDate, Map<String, Integer>>(4));
        if (CollectionUtils.isEmpty(requiredMonthMap)) {
            return;
        }
        for (LocalDate monthStartDate : requiredMonthMap.values()) {
            loadMonthPlanStatistics(context, factoryCode, monthStartDate.getYear(), monthStartDate.getMonthValue(),
                    startDate, endDateExclusive);
        }
    }

    private void loadMonthPlanStatistics(LhScheduleContext context,
                                         String factoryCode,
                                         int year,
                                         int month,
                                         Date startDate,
                                         Date endDateExclusive) {
        String productionVersion = resolveProductionVersion(context, year, month);
        if (StringUtils.isEmpty(productionVersion)) {
            log.warn("月计划结构机台统计跳过加载，排产版本为空, factoryCode: {}, year: {}, month: {}",
                    factoryCode, year, month);
            return;
        }
        /*
         * 月计划滚动调整后，同一定稿排产版本内可能同时存在原始需求版本和调整需求版本。
         * 结构统计必须与月计划明细保持同一快照口径，只按排产版本加载，避免调整结构被漏掉后
         * 将真实计划机台数误判为0，进而阻断提前生产、普通新增和换活字块等共享门禁。
         */
        List<MpMonthPlanStatistics> statisticsList = monthPlanStatisticsMapper.selectList(
                new LambdaQueryWrapper<MpMonthPlanStatistics>()
                        .eq(MpMonthPlanStatistics::getFactoryCode, factoryCode)
                        .eq(MpMonthPlanStatistics::getYear, year)
                        .eq(MpMonthPlanStatistics::getMonth, month)
                        .eq(MpMonthPlanStatistics::getProductionVersion, productionVersion)
                        .and(wrapper -> wrapper.eq(MpMonthPlanStatistics::getTempFlag, "0")
                                .or().isNull(MpMonthPlanStatistics::getTempFlag)
                                .or().eq(MpMonthPlanStatistics::getTempFlag, "")));
        if (CollectionUtils.isEmpty(statisticsList)) {
            log.warn("月计划结构机台统计无数据，按空缓存继续排程, factoryCode: {}, year: {}, month: {}, "
                            + "productionVersion: {}",
                    factoryCode, year, month, productionVersion);
            return;
        }
        this.warnDuplicateMonthPlanStatistics(
                factoryCode, year, month, productionVersion, statisticsList);
        LocalDate startLocalDate = toLocalDate(startDate);
        LocalDate endLocalDate = toLocalDate(endDateExclusive);
        for (MpMonthPlanStatistics row : statisticsList) {
            if (Objects.isNull(row) || StringUtils.isEmpty(
                    StringUtils.trim(row.getStructureName()))) {
                continue;
            }
            for (LocalDate productionDate = startLocalDate; productionDate.isBefore(endLocalDate);
                 productionDate = productionDate.plusDays(1)) {
                if (productionDate.getYear() != year || productionDate.getMonthValue() != month) {
                    continue;
                }
                int maxLhMachines;
                try {
                    maxLhMachines = MonthPlanStatisticsDayUtil.resolveMaxLhMachines(row, productionDate);
                } catch (IllegalArgumentException e) {
                    /*
                     * dayN 非法 JSON 属于排程基础数据错误。静默按 0 会把结构计划误判为收尾，
                     * 进而错误放行提前生产，必须在 S4.2 立即中断并保留完整定位字段。
                     */
                    String message = new StringBuilder(192)
                            .append("月计划结构机台统计 dayN 非法, factoryCode: ").append(factoryCode)
                            .append(", productionVersion: ").append(productionVersion)
                            .append(", monthPlanVersion: ").append(row.getMonthPlanVersion())
                            .append(", structureName: ").append(row.getStructureName())
                            .append(", productionDate: ").append(productionDate)
                            .append(", reason: ").append(e.getMessage())
                            .toString();
                    throw new ScheduleException(ScheduleStepEnum.S4_2_DATA_INIT,
                            ScheduleErrorCode.DATA_INCOMPLETE, message, e);
                }
                context.addStructurePlanMachineCount(
                        productionDate, row.getStructureName(), maxLhMachines);
            }
        }
        if (CollectionUtils.isEmpty(context.getStructurePlanMachineCountMap())) {
            log.warn("月计划结构机台统计无有效结构数据，按空缓存继续排程, factoryCode: {}, year: {}, month: {}, "
                            + "productionVersion: {}, rowCount: {}",
                    factoryCode, year, month, productionVersion, statisticsList.size());
            return;
        }
        Set<String> demandVersionSet = statisticsList.stream()
                .map(MpMonthPlanStatistics::getMonthPlanVersion)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        log.info("月计划结构机台统计加载完成, factoryCode: {}, year: {}, month: {}, productionVersion: {}, "
                        + "计划机台数字段: maxLhMachines, 需求版本集合: {}, rowCount: {}, dateCount: {}",
                factoryCode, year, month, productionVersion, demandVersionSet, statisticsList.size(),
                context.getStructurePlanMachineCountMap().size());
    }

    /**
     * 检查同一排产版本下是否存在重复结构统计。
     *
     * <p>重复结构属于月计划快照数据质量问题，但按业务要求不能阻断硫化排程；这里只记录
     * 可对账告警，后续仍沿用现有 {@link LhScheduleContext#addStructurePlanMachineCount(LocalDate, String, int)}
     * 汇总口径继续处理。</p>
     *
     * @param factoryCode       工厂编码
     * @param year              年份
     * @param month             月份
     * @param productionVersion 排产版本
     * @param statisticsList    月计划结构统计列表
     */
    private void warnDuplicateMonthPlanStatistics(String factoryCode,
                                                  int year,
                                                  int month,
                                                  String productionVersion,
                                                  List<MpMonthPlanStatistics> statisticsList) {
        Map<String, List<String>> structureDemandVersionMap = statisticsList.stream()
                .filter(Objects::nonNull)
                .filter(row -> StringUtils.isNotEmpty(
                        StringUtils.trim(row.getStructureName())))
                .collect(Collectors.groupingBy(
                        MpMonthPlanStatistics::getStructureName,
                        LinkedHashMap::new,
                        Collectors.mapping(
                                row -> StringUtils.defaultString(row.getMonthPlanVersion()),
                                Collectors.toList())));
        Map<String, List<String>> duplicateStructureMap = structureDemandVersionMap.entrySet().stream()
                .filter(entry -> entry.getValue().size() > 1)
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue,
                        (left, right) -> left,
                        LinkedHashMap::new));
        if (CollectionUtils.isEmpty(duplicateStructureMap)) {
            return;
        }
        log.warn("月计划结构机台统计存在重复结构，按现有汇总口径继续排程, factoryCode: {}, year: {}, "
                        + "month: {}, productionVersion: {}, duplicateStructures: {}",
                factoryCode, year, month, productionVersion, duplicateStructureMap);
    }

    /**
     * 转换为本地日期。
     *
     * @param date 日期
     * @return 本地日期
     */
    private LocalDate toLocalDate(Date date) {
        if (Objects.isNull(date)) {
            return null;
        }
        return date.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 加载当前排程目标日的上一轮排程结果（用于硫化示方历史保护）。
     * 仅当 ENABLE_CURE_FORMULA_HISTORY_PROTECT = 1 时加载，结果放入
     * context.previousCureFormulaResultList，供 S4.6 保护逻辑使用。
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param targetDate  排程目标日
     */
    private void loadHistoryCureFormulaResults(LhScheduleContext context, String factoryCode, Date targetDate) {
        if (!context.getScheduleConfig().isCureFormulaHistoryProtectEnabled()) {
            return;
        }
        List<LhScheduleResult> list = lhScheduleResultMapper.selectList(new LambdaQueryWrapper<LhScheduleResult>()
                .eq(LhScheduleResult::getFactoryCode, factoryCode)
                .eq(LhScheduleResult::getScheduleDate, targetDate)
                .eq(LhScheduleResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        context.setPreviousCureFormulaResultList(list != null ? list : new ArrayList<>());
        log.info("硫化示方历史排程结果加载完成, 数量: {}, 日期: {}",
                context.getPreviousCureFormulaResultList().size(),
                LhScheduleTimeUtil.formatDate(targetDate));
    }

    /**
     * 加载前日硫化排程结果
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param targetDate  排程目标日
     * @return
     */
    private void loadPreviousScheduleResults(LhScheduleContext context, String factoryCode, Date targetDate) {
        Date previousDate = resolvePreviousDataDate(context, targetDate);
        List<LhScheduleResult> list = lhScheduleResultMapper.selectList(new LambdaQueryWrapper<LhScheduleResult>()
                .eq(LhScheduleResult::getFactoryCode, factoryCode)
                .eq(LhScheduleResult::getScheduleDate, previousDate)
                .eq(LhScheduleResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        if (list == null || list.isEmpty()) {
            log.info("未找到前日排程数据, 日期: {}", LhScheduleTimeUtil.formatDate(previousDate));
            context.setPreviousScheduleResultList(new ArrayList<>());
            return;
        }
        context.setPreviousScheduleResultList(list);
        log.info("前日排程基础数据加载完成, 数量: {}, 日期: {}", list.size(), LhScheduleTimeUtil.formatDate(previousDate));
    }

    /**
     * 加载业务目标日前一日硫化排程结果。
     * <p>{@code previousScheduleResultList} 固定按窗口起点T日前一日加载，
     * 新增历史欠产兜底判断需要按接口目标日前一日判断是否已排过，两者日期口径不能混用。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param targetDate  排程目标日
     */
    private void loadTargetPreviousScheduleResults(LhScheduleContext context, String factoryCode, Date targetDate) {
        Date targetPreviousDate = LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(targetDate, -1));
        List<LhScheduleResult> list = lhScheduleResultMapper.selectList(new LambdaQueryWrapper<LhScheduleResult>()
                .eq(LhScheduleResult::getFactoryCode, factoryCode)
                .eq(LhScheduleResult::getScheduleDate, targetPreviousDate)
                .eq(LhScheduleResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        context.setTargetPreviousScheduleResultList(list != null ? list : new ArrayList<>());
        log.info("目标日前一日排程结果加载完成, 数量: {}, 日期: {}",
                context.getTargetPreviousScheduleResultList().size(),
                LhScheduleTimeUtil.formatDate(targetPreviousDate));
    }

    /**
     * 加载前日交替计划机台反选使用的历史计划。
     *
     * <p>反选关系必须严格继承“业务目标日前一日”的换模、换活字块计划，因此这里直接使用
     * {@code targetDate - 1}，不得复用窗口起点前一日的前日日期解析。
     * 反选业务固定只认目标日前一日，两种口径必须隔离。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param targetDate  排程业务目标日
     */
    private void loadHistoricalReverseMouldChangePlans(LhScheduleContext context,
                                                       String factoryCode,
                                                       Date targetDate) {
        Date historicalScheduleDate =
                LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(targetDate, -1));
        List<LhMouldChangePlan> list = lhMouldChangePlanMapper.selectList(
                new LambdaQueryWrapper<LhMouldChangePlan>()
                        .eq(LhMouldChangePlan::getFactoryCode, factoryCode)
                        .eq(LhMouldChangePlan::getScheduleDate, historicalScheduleDate)
                        .eq(LhMouldChangePlan::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                        .in(LhMouldChangePlan::getChangeMouldType,
                                MouldChangeTypeEnum.REGULAR.getCode(),
                                MouldChangeTypeEnum.TYPE_BLOCK.getCode()));
        // 历史动作按工厂和前日有效记录识别，批次号为空或不同也须先归并互补侧，再建立资格与释放索引。
        context.setHistoricalReverseMouldChangePlanList(
                LhMouldChangePlanNormalizer.normalizeHistorical(
                        Objects.nonNull(list) ? list : new ArrayList<LhMouldChangePlan>(0)));
        log.info("反选历史模具交替计划加载完成, factoryCode: {}, scheduleTargetDate: {}, "
                        + "historicalScheduleDate: {}, 数量: {}",
                factoryCode, LhScheduleTimeUtil.formatDate(targetDate),
                LhScheduleTimeUtil.formatDate(historicalScheduleDate),
                context.getHistoricalReverseMouldChangePlanList().size());
    }

    /**
     * 解析前日基础数据日期。
     *
     * @param context    排程上下文
     * @param targetDate 排程目标日
     * @return 前日基础数据日期
     */
    private Date resolvePreviousDataDate(LhScheduleContext context, Date targetDate) {
        // 排程从窗口起点T日重新计算，前日排程结果基线固定取T日前一日。
        return LhScheduleTimeUtil.clearTime(LhScheduleTimeUtil.addDays(context.getScheduleDate(), -1));
    }

    /**
     * 加载定稿排产版本：工厂 + 年 + 月 + 已定稿且未删除；多条时取更新时间最新一条（再按主键降序）。
     * <p>主月（排程目标日所在月）未定稿时保持中断，无定稿月计划无法排产；
     * 跨月相邻月（如下月）未定稿时不中断，仅写入提示信息回传前端，本月排产正常继续。</p>
     *
     * @param context      排程上下文
     * @param factoryCode  分厂编号
     * @param primaryYear  年份
     * @param primaryMonth 月份（1-12）
     */
    private void loadFinalProductionVersions(LhScheduleContext context,
                                             String factoryCode,
                                             Map<String, LocalDate> requiredMonthMap,
                                             int primaryYear,
                                             int primaryMonth) {
        Map<String, String> productionVersionMap = new LinkedHashMap<String, String>(4);
        Map<String, String> monthPlanVersionMap = new LinkedHashMap<String, String>(4);
        if (CollectionUtils.isEmpty(requiredMonthMap)) {
            loadFinalProductionVersion(context, factoryCode, primaryYear, primaryMonth);
            productionVersionMap.put(MonthPlanDateResolver.buildYearMonthKey(primaryYear, primaryMonth),
                    context.getProductionVersion());
            monthPlanVersionMap.put(MonthPlanDateResolver.buildYearMonthKey(primaryYear, primaryMonth),
                    context.getMonthPlanVersion());
            context.setProductionVersionByYearMonthMap(productionVersionMap);
            context.setMonthPlanVersionByYearMonthMap(monthPlanVersionMap);
            return;
        }
        for (LocalDate monthStartDate : requiredMonthMap.values()) {
            MpFactoryProductionVersion versionRow = resolveFinalProductionVersionRow(context, factoryCode,
                    monthStartDate.getYear(), monthStartDate.getMonthValue());
            if (context.isInterrupted()) {
                return;
            }
            if (Objects.isNull(versionRow)) {
                // 主月未定稿：保持原有中断口径，无定稿月计划无法排产
                if (monthStartDate.getYear() == primaryYear && monthStartDate.getMonthValue() == primaryMonth) {
                    interruptByDataIncomplete(context, String.format("%s 未找到定稿排产版本数据",
                            formatFactoryYearMonth(context.getFactoryDisplayName(), primaryYear, primaryMonth)));
                    return;
                }
                // 跨月相邻月（如下月）未定稿：不阻断本月排产，仅记录提示信息回传前端
                log.warn("跨月相邻月未定稿，跳过该月定稿版本加载并提示前端, factoryCode: {}, year: {}, month: {}",
                        factoryCode, monthStartDate.getYear(), monthStartDate.getMonthValue());
                context.addWarningMessage(this.buildFinalVersionMissingMessage(
                        monthStartDate.getYear(), monthStartDate.getMonthValue()));
                continue;
            }
            String yearMonthKey = MonthPlanDateResolver.buildYearMonthKey(
                    monthStartDate.getYear(), monthStartDate.getMonthValue());
            productionVersionMap.put(yearMonthKey, versionRow.getProductionVersion());
            monthPlanVersionMap.put(yearMonthKey, versionRow.getMonthPlanVersion());
        }
        context.setProductionVersionByYearMonthMap(productionVersionMap);
        context.setMonthPlanVersionByYearMonthMap(monthPlanVersionMap);
        String primaryYearMonthKey = MonthPlanDateResolver.buildYearMonthKey(primaryYear, primaryMonth);
        String primaryProductionVersion = productionVersionMap.get(
                primaryYearMonthKey);
        if (StringUtils.isEmpty(primaryProductionVersion) && !productionVersionMap.isEmpty()) {
            primaryProductionVersion = productionVersionMap.values().iterator().next();
        }
        String primaryMonthPlanVersion = monthPlanVersionMap.get(primaryYearMonthKey);
        context.setProductionVersion(primaryProductionVersion);
        context.setMonthPlanVersion(primaryMonthPlanVersion);
        log.info("定稿排产版本加载完成, factoryCode: {}, requiredMonths: {}, primaryMonthPlanVersion: {}, "
                        + "primaryProductionVersion: {}",
                factoryCode, productionVersionMap.keySet(), primaryMonthPlanVersion, primaryProductionVersion);
    }

    /**
     * 加载主月定稿排产版本（兼容月份集合为空的旧链路）。
     * <p>本方法只处理主月，主月未定稿时保持原有中断口径。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param year        年份
     * @param month       月份（1-12）
     */
    private void loadFinalProductionVersion(LhScheduleContext context, String factoryCode, int year, int month) {
        MpFactoryProductionVersion versionRow = resolveFinalProductionVersionRow(context, factoryCode, year, month);
        if (context.isInterrupted()) {
            return;
        }
        if (Objects.isNull(versionRow)) {
            // 主月未定稿：保持原有中断口径，无定稿月计划无法排产
            interruptByDataIncomplete(context, String.format("%s 未找到定稿排产版本数据",
                    formatFactoryYearMonth(context.getFactoryDisplayName(), year, month)));
            return;
        }
        context.setProductionVersion(versionRow.getProductionVersion());
        context.setMonthPlanVersion(versionRow.getMonthPlanVersion());
    }

    /**
     * 解析指定年月定稿版本记录。
     * <p>无定稿数据时不再中断排程，返回 null 由调用方处理：
     * 主月缺失仍需中断，跨月相邻月（如下月）缺失仅提示前端，不影响本月排产。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 工厂编码
     * @param year        年份
     * @param month       月份
     * @return 定稿版本记录；无定稿数据时返回 null
     */
    private MpFactoryProductionVersion resolveFinalProductionVersionRow(LhScheduleContext context,
                                                                        String factoryCode,
                                                                        int year,
                                                                        int month) {
        // 仅查询前两条：第一条用于取值，第二条用于判断是否存在多条记录
        List<MpFactoryProductionVersion> list = mpFactoryProductionVersionMapper.selectList(
                wrapFinalProductionVersion(factoryCode, year, month)
                        .orderByDesc(MpFactoryProductionVersion::getUpdateTime)
                        .orderByDesc(MpFactoryProductionVersion::getId)
                        .last(FINAL_PRODUCTION_VERSION_LIMIT_TWO));
        String locationText = formatFactoryYearMonth(context.getFactoryDisplayName(), year, month);
        if (CollectionUtils.isEmpty(list)) {
            // 未定稿属于正常业务状态（如下月尚未定稿），不再中断排程，由调用方决定是否阻断
            log.warn("定稿排产版本无数据, 工厂: {}, 年: {}, 月: {}, 位置: {}", factoryCode, year, month, locationText);
            return null;
        }
        if (list.size() > 1) {
            log.warn("定稿排产版本存在多条，已按更新时间最新取值, 工厂: {}, 年: {}, 月: {}",
                    factoryCode, year, month);
        }
        MpFactoryProductionVersion row = list.get(0);
        String pv = row.getProductionVersion();
        if (StringUtils.isEmpty(pv)) {
            log.error("定稿排产版本号为空, 工厂: {}, 年: {}, 月: {}, id: {}",
                    factoryCode, year, month, row.getId());
            interruptByDataIncomplete(context, String.format("%s 的定稿排产版本号为空", locationText));
            return null;
        }
        String monthPlanVersion = row.getMonthPlanVersion();
        if (StringUtils.isEmpty(monthPlanVersion)) {
            log.error("定稿需求版本号为空, 工厂: {}, 年: {}, 月: {}, id: {}",
                    factoryCode, year, month, row.getId());
            interruptByDataIncomplete(context, String.format("%s 的定稿需求版本号为空", locationText));
            return null;
        }
        log.debug("定稿版本加载完成, monthPlanVersion: {}, productionVersion: {}", monthPlanVersion, pv);
        return row;
    }

    /**
     * 获取指定年月的定稿排产版本。
     *
     * @param context 排程上下文
     * @param year    年份
     * @param month   月份
     * @return 排产版本
     */
    private String resolveProductionVersion(LhScheduleContext context, int year, int month) {
        String yearMonthKey = MonthPlanDateResolver.buildYearMonthKey(year, month);
        if (!CollectionUtils.isEmpty(context.getProductionVersionByYearMonthMap())) {
            if (context.getProductionVersionByYearMonthMap().containsKey(yearMonthKey)) {
                return context.getProductionVersionByYearMonthMap().get(yearMonthKey);
            }
            return null;
        }
        return context.getProductionVersion();
    }

    /**
     * 获取指定年月的定稿需求版本。
     *
     * @param context 排程上下文
     * @param year    年份
     * @param month   月份
     * @return 需求版本
     */
    private String resolveMonthPlanVersion(LhScheduleContext context, int year, int month) {
        String yearMonthKey = MonthPlanDateResolver.buildYearMonthKey(year, month);
        if (!CollectionUtils.isEmpty(context.getMonthPlanVersionByYearMonthMap())) {
            if (context.getMonthPlanVersionByYearMonthMap().containsKey(yearMonthKey)) {
                return context.getMonthPlanVersionByYearMonthMap().get(yearMonthKey);
            }
            return null;
        }
        return context.getMonthPlanVersion();
    }

    /**
     * 中断排程并返回基础数据不完整错误
     *
     * @param context 排程上下文
     * @param message 异常消息
     * @return
     */
    private void interruptByDataIncomplete(LhScheduleContext context, String message) {
        ScheduleDomainExceptionHelper.interrupt(
                context,
                ScheduleStepEnum.S4_2_DATA_INIT,
                ScheduleErrorCode.DATA_INCOMPLETE,
                message
        );
    }

    /**
     * 统一格式化异常提示中的工厂与年月信息
     *
     * @param factoryName 分厂名称
     * @param year        年份
     * @param month       月份（1-12）
     * @return
     */
    private String formatFactoryYearMonth(String factoryName, int year, int month) {
        String yearMonthText = String.format("%04d-%02d", year, month);
        return String.format("工厂【%s】 计划月份【%s】", factoryName, yearMonthText);
    }

    /**
     * 判断指定年月是否为主月（排程目标日所在月）。
     * <p>无法确定排程目标日时按主月从严处理，保持原有中断口径。</p>
     *
     * @param context 排程上下文
     * @param year    年份
     * @param month   月份（1-12）
     * @return true-主月，false-非主月
     */
    private boolean isPrimaryPlanMonth(LhScheduleContext context, int year, int month) {
        Date targetDate = context.getScheduleTargetDate();
        if (Objects.isNull(targetDate)) {
            return true;
        }
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(targetDate);
        return calendar.get(Calendar.YEAR) == year && calendar.get(Calendar.MONTH) + 1 == month;
    }

    /**
     * 构建定稿数据缺失提示信息，输出如"没有2026年09月定稿数据，请提前定稿"。
     * <p>按业务要求提示文案固定为中文硬编码，不走国际化配置。</p>
     *
     * @param year  年份
     * @param month 月份（1-12）
     * @return 提示信息
     */
    private String buildFinalVersionMissingMessage(int year, int month) {
        // 月份按两位补零，保证输出"2026年09月"格式
        return String.format("没有%d年%02d月定稿数据，请提前定稿", year, month);
    }

    /**
     * 定稿排产版本：工厂 + 年月 + 已定稿 + 未删除
     */
    private LambdaQueryWrapper<MpFactoryProductionVersion> wrapFinalProductionVersion(
            String factoryCode, int year, int month) {
        return new LambdaQueryWrapper<MpFactoryProductionVersion>()
                .eq(MpFactoryProductionVersion::getFactoryCode, factoryCode)
                .eq(MpFactoryProductionVersion::getYear, year)
                .eq(MpFactoryProductionVersion::getMonth, month)
                .eq(MpFactoryProductionVersion::getIsFinal, PRODUCTION_VERSION_IS_FINAL)
                .eq(MpFactoryProductionVersion::getIsDelete, DeleteFlagEnum.NORMAL.getCode());
    }

    /**
     * 加载月生产计划
     *
     * @param context          排程上下文
     * @param factoryCode      分厂编号
     * @param requiredMonthMap 需要加载的年月
     * @param scheduleWindowEndDate 排程窗口结束自然日
     * @param earlyProductionRangeEndDate 已按提前阈值固化的范围截止日，包含当天
     */
    private void loadMonthPlan(LhScheduleContext context,
                               String factoryCode,
                               Map<String, LocalDate> requiredMonthMap,
                               Date scheduleWindowEndDate,
                               Date earlyProductionRangeEndDate) {

        //20260707+ 补充计划量起始计算日
        List<Date> allProductionDate = Lists.newArrayList(context.getAllProductionDateInfo());
        YearMonth productionYearMonth = SkuMonthPlanCalculator.getFirstYearMonth(allProductionDate);
        LhMonthStartDayResult lhMonthStartDayResult = lhMonthStartService.getMonthPlanStartDate(factoryCode, productionYearMonth);
        Date date = null;
        if (null != lhMonthStartDayResult) {
            date = lhMonthStartDayResult.getPlanStartDate();
        }
        if (date != null && (context.getScheduleDate().after(date) || context.getScheduleDate().equals(date))) {
            //如果排产计划在前，则置空
            lhMonthStartDayResult.resetEmptyPlanStartDate();
        }
        context.setLhMonthStartDayInfo(lhMonthStartDayResult);
        List<FactoryMonthPlanProductionFinalResult> loadedPlanList = new ArrayList<>(256);
        if (CollectionUtils.isEmpty(requiredMonthMap)) {
            Calendar cal = Calendar.getInstance();
            cal.setTime(context.getScheduleTargetDate());
            loadedPlanList.addAll(queryMonthPlan(context, factoryCode,
                    cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1));
        } else {
            for (LocalDate monthStartDate : requiredMonthMap.values()) {
                loadedPlanList.addAll(queryMonthPlan(context, factoryCode,
                        monthStartDate.getYear(), monthStartDate.getMonthValue()));
            }
        }
        /*
         * 试制量试月计划不在源头过滤：续作排产不受 SYS0311004 影响，参数=0 时试制、量试行
         * 必须保留在全量月计划、跨月索引和S4.3归集来源中，才能通过MES在机匹配参与续作排产
         * （含同物料多状态续作切换）。参数=0 对新增排产的拦截统一收口在S4.5新增排产入口。
         */
        context.setLoadedMonthPlanList(loadedPlanList);
        this.loadEarlyProductionFirstPlanDates(context, factoryCode,
                scheduleWindowEndDate, earlyProductionRangeEndDate);
        context.setMonthPlanByMaterialMonthMap(
                MonthPlanDateResolver.buildMaterialMonthPlanMap(loadedPlanList));
        context.setMonthPlanList(selectSchedulingMonthPlanList(
                context, loadedPlanList, scheduleWindowEndDate, earlyProductionRangeEndDate));
        log.info("月生产计划加载完成, sourceLoadedCount: {}, effectiveLoadedCount: {}, scheduleSkuCount: {}, "
                        + "requiredMonths: {}",
                loadedPlanList.size(), loadedPlanList.size(), context.getMonthPlanList().size(),
                CollectionUtils.isEmpty(requiredMonthMap) ? new ArrayList<String>(0) : requiredMonthMap.keySet());
    }

    /**
     * 加载对应年月的硫化日计划调整信息
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadLhDayPlanAdjust(LhScheduleContext context, String factoryCode) {
        //排产周期日
        List<Date> allProductionDate = Lists.newArrayList(context.getAllProductionDateInfo());
        Date scheduleDate = allProductionDate.get(BigDecimal.ZERO.intValue());
        Date nextMonthDate = context.getLhMonthStartDayInfo().getNextMonthDate();
        boolean isAddPreviousMonth = null == nextMonthDate ? true : scheduleDate.before(nextMonthDate);
        //是否跨月
        boolean isCrossMonth = SkuMonthPlanCalculator.isCrossMonthByProductionDateInfo(allProductionDate);
        List<String> factoryCodeList = Lists.newArrayList();
        factoryCodeList.add(factoryCode);
        //第一个月
        YearMonth firstYearMonth = SkuMonthPlanCalculator.getFirstYearMonth(allProductionDate);
        List<LhDayPlanAdjustVo> allYearMonthLhDayPlanAdjustList = Lists.newArrayList();
        //20261102+ 硫化日调整量取值变化 ：首个排产日与下个月定稿的抓取日，在之前则上月调整4+本月所有调整，否则 本月调整4 + 下个月所有调整
        if (isAddPreviousMonth) {
            //获取前一个月的硫化日调整4
            YearMonth previousMonth = firstYearMonth.minusMonths(BigDecimal.ONE.intValue());
            List<LhDayPlanAdjustVo> adjust4List = getYearMonthLhDayPlanAdjust4(previousMonth, factoryCodeList);
            if (!CollectionUtils.isEmpty(adjust4List)) {
                allYearMonthLhDayPlanAdjustList.addAll(adjust4List);
            }
            //获取当前月的硫化日调整
            List<LhDayPlanAdjustVo> firstYearMonthResult = lhDayPlanAdjustRequireService.getMonthPlanLhDayAdjustList(firstYearMonth, factoryCodeList, Lists.newArrayList());
            if (!CollectionUtils.isEmpty(firstYearMonthResult)) {
                allYearMonthLhDayPlanAdjustList.addAll(firstYearMonthResult);
            }
        } else {
            //当前月的硫化日调整4
            List<LhDayPlanAdjustVo> adjust4List = getYearMonthLhDayPlanAdjust4(firstYearMonth, factoryCodeList);
            if (!CollectionUtils.isEmpty(adjust4List)) {
                allYearMonthLhDayPlanAdjustList.addAll(adjust4List);
            }
            //下个月的硫化日调整
            YearMonth nextMonth = firstYearMonth.plusMonths(BigDecimal.ONE.intValue());
            List<LhDayPlanAdjustVo> lastYearMonthResult = lhDayPlanAdjustRequireService.getMonthPlanLhDayAdjustList(nextMonth, factoryCodeList, Lists.newArrayList());
            if (!CollectionUtils.isEmpty(lastYearMonthResult)) {
                allYearMonthLhDayPlanAdjustList.addAll(lastYearMonthResult);
            }
        }
        context.setAllLhDayPlanAdjustList(allYearMonthLhDayPlanAdjustList);
        context.setDayAdjustFinalFieldsMap(loadDayAdjustFinalFields(context, factoryCode, allYearMonthLhDayPlanAdjustList));
        log.info("硫化日计划加载完成, factoryCode: {}, batchNo: {}, 补查定稿属性数: {}",
                factoryCode, context.getBatchNo(), context.getDayAdjustFinalFieldsMap().size());
    }

    /**
     * 按调整年月批量加载常规月计划索引未覆盖的定稿属性。
     *
     * @param context 已加载常规月计划和定稿版本的排程上下文
     * @param factoryCode 当前排程工厂
     * @param adjustments 按抓取日选出的日调整记录
     * @return 按物料、产品状态和年月区分的日调整专用属性索引
     */
    private Map<String, FactoryMonthPlanProductionFinalResult> loadDayAdjustFinalFields(
            LhScheduleContext context, String factoryCode, List<LhDayPlanAdjustVo> adjustments) {
        Map<YearMonth, Set<String>> missingMaterials = new LinkedHashMap<>();
        for (LhDayPlanAdjustVo adjust : adjustments) {
            if (adjust == null || adjust.getYear() == null || adjust.getMonth() == null
                    || StringUtils.isBlank(adjust.getMaterialCode())) {
                continue;
            }
            String key = MonthPlanDateResolver.buildMaterialMonthKey(
                    MonthPlanDateResolver.buildMaterialStatusKey(adjust.getMaterialCode(), adjust.getProductStatus()),
                    adjust.getYear(), adjust.getMonth());
            if (!context.getMonthPlanByMaterialMonthMap().containsKey(key)) {
                missingMaterials.computeIfAbsent(adjust.getYearMonth(), month -> new LinkedHashSet<>())
                        .add(adjust.getMaterialCode());
            }
        }
        List<FactoryMonthPlanProductionFinalResult> fields = new ArrayList<>();
        for (Map.Entry<YearMonth, Set<String>> entry : missingMaterials.entrySet()) {
            int year = entry.getKey().getYear();
            int month = entry.getKey().getMonthValue();
            String version = context.getProductionVersionByYearMonthMap().get(
                    MonthPlanDateResolver.buildYearMonthKey(year, month));
            if (StringUtils.isBlank(version)) {
                version = resolveSupplementalProductionVersion(factoryCode, year, month, "日计划调整");
            }
            if (StringUtils.isNotBlank(version)) {
                // 同料不同状态在专用索引中分别匹配，仅投影身份与属性，日计划量不进入正式需求。
                fields.addAll(monthPlanMapper.selectList(monthPlanVersionQuery(factoryCode, year, month, version)
                        .in(FactoryMonthPlanProductionFinalResult::getMaterialCode, entry.getValue())
                        .select(FactoryMonthPlanProductionFinalResult::getYear,
                                FactoryMonthPlanProductionFinalResult::getMonth,
                                FactoryMonthPlanProductionFinalResult::getMaterialCode,
                                FactoryMonthPlanProductionFinalResult::getProductStatus,
                                FactoryMonthPlanProductionFinalResult::getConstructionStage,
                                FactoryMonthPlanProductionFinalResult::getMainMaterialDesc)
                        .orderByAsc(FactoryMonthPlanProductionFinalResult::getId)));
            }
        }
        return MonthPlanDateResolver.buildMaterialMonthPlanMap(fields);
    }

    /**
     * 20261103 加载硫化余量计算数据
     *
     * @param context
     * @param factoryCode
     */
    private void loadLhSurplusDataInfo(LhScheduleContext context, String factoryCode) {
        //排产周期日
        List<Date> allProductionDate = Lists.newArrayList(context.getAllProductionDateInfo());
        LhSkuSurplusDataInfo surplusDataInfo = lhSkuSurplusDataLoadHandler.loadData(factoryCode, allProductionDate);
        context.setLhSkuSurplusDataInfo(surplusDataInfo);
        log.info("40天月计划硫化余量计算需要数据加载完成....");
    }

    /**
     * 单独获取日硫化调整计划的调整4
     *
     * @param yearMonth
     * @param factoryCodeList
     * @return
     */
    private List<LhDayPlanAdjustVo> getYearMonthLhDayPlanAdjust4(YearMonth yearMonth, List<String> factoryCodeList) {
        if (null == yearMonth || CollectionUtils.isEmpty(factoryCodeList)) {
            return Collections.emptyList();
        }
        //获取年月的硫化日调整量
        List<LhDayPlanAdjustVo> yearMonthResult = lhDayPlanAdjustRequireService.getMonthPlanLhDayAdjustList(yearMonth, factoryCodeList, Lists.newArrayList());
        if (CollectionUtils.isEmpty(yearMonthResult)) {
            return Collections.emptyList();
        }
        List<LhDayPlanAdjustVo> findAdjust4List = yearMonthResult.stream().filter(singleAdjust -> LhScheduleConstant.ADJUST_4.equals(singleAdjust.getAdjustCount())).collect(Collectors.toList());
        if (CollectionUtils.isEmpty(findAdjust4List)) {
            return Collections.emptyList();
        }
        return findAdjust4List;
    }

    /**
     * 加载指定月份月计划，并同步窗口外首个正计划量日期索引。
     *
     * @param context 排程上下文
     * @param factoryCode 工厂编码
     * @param year 年份
     * @param month 月份
     */
    private void loadMonthPlan(LhScheduleContext context, String factoryCode, int year, int month) {
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = queryMonthPlan(context, factoryCode, year, month);
        /*
         * 试制量试月计划不在源头过滤：续作排产不受 SYS0311004 影响，参数=0 时试制、量试行
         * 必须保留在全量月计划、跨月索引和S4.3归集来源中，才能通过MES在机匹配参与续作排产
         * （含同物料多状态续作切换）。参数=0 对新增排产的拦截统一收口在S4.5新增排产入口。
         */
        context.setLoadedMonthPlanList(monthPlanList);
        Date windowEndDate = LhScheduleTimeUtil.addDays(context.getScheduleDate(),
                LhScheduleTimeUtil.getScheduleDays(context) - 1);
        Date earlyRangeEndDate = Objects.nonNull(context.getEarlyProductionMaxDate())
                ? context.getEarlyProductionMaxDate()
                : LhScheduleTimeUtil.addDays(windowEndDate, this.resolveEarlyProductionDaysThreshold(context));
        this.loadEarlyProductionFirstPlanDates(context, factoryCode, windowEndDate, earlyRangeEndDate);
        context.setMonthPlanByMaterialMonthMap(
                MonthPlanDateResolver.buildMaterialMonthPlanMap(monthPlanList));
        context.setMonthPlanList(monthPlanList);
        log.debug("月生产计划加载完成, 数量: {}", context.getMonthPlanList().size());
    }

    /**
     * 依据已固化的提前范围，从本轮定稿快照一次生成物料与产品状态日期索引。
     * <p>初始化时班次窗口可能尚未写回上下文，因此使用加载流程传入的窗口末日。
     * 每次替换完整索引，避免重载后保留已经无计划的旧日期。</p>
     *
     * @param context 排程上下文
     * @param factoryCode 工厂编码
     * @param windowEndDate 排程窗口结束自然日
     * @param earlyRangeEndDate 参数解析后固化的提前范围截止日，包含当天
     */
    private void loadEarlyProductionFirstPlanDates(LhScheduleContext context, String factoryCode,
                                                  Date windowEndDate, Date earlyRangeEndDate) {
        LocalDate windowEnd = this.toLocalDate(windowEndDate);
        LocalDate rangeEnd = this.toLocalDate(earlyRangeEndDate);
        int advanceDays = Math.toIntExact(java.time.temporal.ChronoUnit.DAYS.between(windowEnd, rangeEnd));
        List<MonthPlanFirstDateDTO> firstDates = monthPlanEarlyProductionService.calculateFirstPlanDates(
                factoryCode, windowEnd, advanceDays, context.getLoadedMonthPlanList());
        Map<String, LocalDate> firstDateMap = firstDates.stream().collect(Collectors.toMap(
                result -> MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus()),
                MonthPlanFirstDateDTO::getFirstPlanDate,
                (existingDate, candidateDate) -> existingDate.isBefore(candidateDate) ? existingDate : candidateDate,
                LinkedHashMap::new));
        context.setEarlyProductionFirstPlanDateMap(Collections.unmodifiableMap(firstDateMap));
        log.info("提前生产首个计划日期加载完成, factoryCode: {}, batchNo: {}, windowEndDate: {}, "
                        + "advanceDays: {}, rangeEndDate: {}, matchedSkuCount: {}",
                factoryCode, context.getBatchNo(), windowEnd, advanceDays, rangeEnd, firstDateMap.size());
    }

    /**
     * 加载喷砂置换保护的两个月原始证据，禁止扩大正式月计划和模具资源集合。
     * 仅采纳T所属自然月内的原始抓取日；缺失时观察至本月底，不借用上月日期。
     *
     * @param context 已完成通用月计划加载的批次上下文
     * @param factoryCode 当前工厂
     * @param loadedMonths 通用月计划已完整查询的月份
     */
    private void loadSandBlastFuturePlans(LhScheduleContext context, String factoryCode,
            Map<String, LocalDate> loadedMonths) {
        YearMonth currentMonth = YearMonth.from(this.toLocalDate(context.getScheduleDate()));
        List<FactoryMonthPlanProductionFinalResult> plans = new ArrayList<>();
        for (YearMonth month : Arrays.asList(currentMonth, currentMonth.plusMonths(1))) {
            String version = this.resolveProductionVersion(context, month.getYear(), month.getMonthValue());
            if (loadedMonths.containsKey(MonthPlanDateResolver.buildYearMonthKey(
                    month.getYear(), month.getMonthValue()))) {
                context.getLoadedMonthPlanList().stream().filter(Objects::nonNull)
                        .filter(plan -> Objects.equals(plan.getYear(), month.getYear())
                                && Objects.equals(plan.getMonth(), month.getMonthValue()))
                        .forEach(plans::add);
            } else {
                if (StringUtils.isBlank(version)) {
                    version = this.resolveSupplementalProductionVersion(
                            factoryCode, month.getYear(), month.getMonthValue(), "喷砂置换保护");
                }
                if (StringUtils.isNotBlank(version)) {
                    plans.addAll(this.queryMonthPlanByProductionVersion(
                            factoryCode, month.getYear(), month.getMonthValue(), version));
                }
            }
        }
        context.setSandBlastStockCaptureDate(plans.stream()
                .map(FactoryMonthPlanProductionFinalResult::getStockCaptureDate).filter(Objects::nonNull)
                .map(this::toLocalDate).filter(captureDate -> YearMonth.from(captureDate).equals(currentMonth))
                .max(LocalDate::compareTo).orElse(null));
        Set<String> materials = plans.stream().map(FactoryMonthPlanProductionFinalResult::getMaterialCode)
                .filter(StringUtils::isNotBlank).collect(Collectors.toSet());
        List<MdmSkuMouldRel> relations = materials.isEmpty() ? Collections.emptyList()
                : skuMouldRelMapper.selectList(new LambdaQueryWrapper<MdmSkuMouldRel>()
                        .eq(MdmSkuMouldRel::getFactoryCode, factoryCode)
                        .in(MdmSkuMouldRel::getMaterialCode, materials));
        Map<String, List<MdmSkuMouldRel>> relationMap = new LinkedHashMap<>();
        if (relations != null) {
            relations.stream().filter(Objects::nonNull).forEach(relation -> relationMap
                    .computeIfAbsent(relation.getMaterialCode(), key -> new ArrayList<>()).add(relation));
        }
        relationMap.replaceAll((material, values) -> Collections.unmodifiableList(values));
        context.setSandBlastFutureMouldRelMap(Collections.unmodifiableMap(relationMap));
        context.setSandBlastFuturePlanList(Collections.unmodifiableList(plans));
        log.info("喷砂共模观察数据加载, factoryCode: {}, batchNo: {}, T: {}, stockCaptureDate: {}, planCount: {}, relationCount: {}",
                factoryCode, context.getBatchNo(), context.getScheduleDate(), context.getSandBlastStockCaptureDate(),
                plans.size(), relationMap.size());
    }

    /**
     * 加载续作降模尺寸排序专用未来月计划。
     * <p>该数据只写入专用索引，不合并通用月计划列表、索引及版本Map。跨月所需版本优先复用
     * 已加载版本；专用范围新增月份则独立读取定稿版本，不扩大其他排程规则的数据范围。</p>
     *
     * @param context          排程上下文
     * @param factoryCode      工厂编码
     * @param requiredMonthMap T+3～T+7 涉及的月份
     */
    private void loadContinuationReduceDimensionFuturePlan(
            LhScheduleContext context,
            String factoryCode,
            Map<String, LocalDate> requiredMonthMap) {
        List<FactoryMonthPlanProductionFinalResult> futurePlanList =
                new ArrayList<FactoryMonthPlanProductionFinalResult>(256);
        if (!CollectionUtils.isEmpty(requiredMonthMap)) {
            for (LocalDate monthStartDate : requiredMonthMap.values()) {
                int year = monthStartDate.getYear();
                int month = monthStartDate.getMonthValue();
                String productionVersion = this.resolveProductionVersion(context, year, month);
                if (StringUtils.isEmpty(productionVersion)) {
                    productionVersion = this.resolveSupplementalProductionVersion(
                            factoryCode, year, month, "续作降模尺寸排序");
                }
                if (StringUtils.isEmpty(productionVersion)) {
                    continue;
                }
                futurePlanList.addAll(this.queryMonthPlanByProductionVersion(
                        factoryCode, year, month, productionVersion));
            }
        }
        context.setContinuationReduceDimensionMonthPlanByMaterialMonthMap(
                MonthPlanDateResolver.buildMaterialMonthPlanMap(futurePlanList));
        log.info("续作降模尺寸排序未来月计划加载完成, factoryCode: {}, requiredMonths: {}, planCount: {}",
                factoryCode,
                CollectionUtils.isEmpty(requiredMonthMap)
                        ? new ArrayList<String>(0) : requiredMonthMap.keySet(),
                futurePlanList.size());
    }

    /**
     * 解析专项加载月份的有效定稿排产版本。
     * <p>该观察范围不属于通用排程月计划加载范围，缺少有效定稿版本时仅表示该月无有效未来计划，
     * 不写入通用版本Map，也不得中断其他排程逻辑。</p>
     *
     * @param factoryCode 工厂编码
     * @param year        年份
     * @param month       月份
     * @param purpose 专项加载用途
     * @return 定稿排产版本；不存在有效版本时返回null
     */
    private String resolveSupplementalProductionVersion(
            String factoryCode, int year, int month, String purpose) {
        List<MpFactoryProductionVersion> versionList = mpFactoryProductionVersionMapper.selectList(
                this.wrapFinalProductionVersion(factoryCode, year, month)
                        .orderByDesc(MpFactoryProductionVersion::getUpdateTime)
                        .orderByDesc(MpFactoryProductionVersion::getId)
                        .last(FINAL_PRODUCTION_VERSION_LIMIT_TWO));
        if (CollectionUtils.isEmpty(versionList)) {
            log.warn("{}月计划跳过加载，定稿版本无数据, factoryCode: {}, year: {}, month: {}",
                    purpose, factoryCode, year, month);
            return null;
        }
        if (versionList.size() > 1) {
            log.warn("{}定稿版本存在多条，已按更新时间最新取值, factoryCode: {}, year: {}, month: {}",
                    purpose, factoryCode, year, month);
        }
        String productionVersion = versionList.get(0).getProductionVersion();
        if (StringUtils.isEmpty(productionVersion)) {
            log.warn("{}月计划跳过加载，定稿排产版本号为空, factoryCode: {}, year: {}, month: {}",
                    purpose, factoryCode, year, month);
            return null;
        }
        return productionVersion;
    }

    /**
     * 查询指定月份月生产计划。
     * <p>该月排产版本为空时：主月（排程目标日所在月）保持中断口径；
     * 跨月相邻月（如下月未定稿）跳过加载按无数据处理，不阻断本月排产。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 工厂编码
     * @param year        年份
     * @param month       月份
     * @return 月计划列表
     */
    private List<FactoryMonthPlanProductionFinalResult> queryMonthPlan(LhScheduleContext context,
                                                                       String factoryCode,
                                                                       int year,
                                                                       int month) {
        String locationText = formatFactoryYearMonth(context.getFactoryDisplayName(), year, month);
        String productionVersion = resolveProductionVersion(context, year, month);
        if (StringUtils.isEmpty(productionVersion)) {
            // 主月排产版本缺失必须中断，保持原有口径
            if (this.isPrimaryPlanMonth(context, year, month)) {
                log.error("月生产计划加载失败，排产版本为空, factoryCode: {}, year: {}, month: {}",
                        factoryCode, year, month);
                interruptByDataIncomplete(context, String.format("%s 的定稿排产版本为空", locationText));
                return new ArrayList<FactoryMonthPlanProductionFinalResult>(0);
            }
            // 跨月相邻月（如下月）未定稿：不阻断本月排产，该月月计划按无数据处理
            log.warn("月生产计划跳过加载，排产版本为空, factoryCode: {}, year: {}, month: {}",
                    factoryCode, year, month);
            return new ArrayList<FactoryMonthPlanProductionFinalResult>(0);
        }
        return this.queryMonthPlanByProductionVersion(factoryCode, year, month, productionVersion);
    }

    /**
     * 按指定定稿排产版本查询月生产计划。
     * <p>通用月计划和续作降模尺寸排序专用月计划共用相同查询口径，专用加载仅隔离月份范围和存储位置。</p>
     *
     * @param factoryCode       工厂编码
     * @param year              年份
     * @param month             月份
     * @param productionVersion 定稿排产版本
     * @return 月计划列表
     */
    private List<FactoryMonthPlanProductionFinalResult> queryMonthPlanByProductionVersion(
            String factoryCode,
            int year,
            int month,
            String productionVersion) {
        LambdaQueryWrapper<FactoryMonthPlanProductionFinalResult> wrapper =
                monthPlanVersionQuery(factoryCode, year, month, productionVersion);
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = monthPlanMapper.selectList(wrapper);
        List<FactoryMonthPlanProductionFinalResult> resultList = monthPlanList != null
                ? monthPlanList : new ArrayList<FactoryMonthPlanProductionFinalResult>(0);
        traceMonthPlanQuerySummary(factoryCode, year, month, productionVersion, resultList);
        return resultList;
    }

    /**
     * 构造同工厂同年月的定稿明细查询，常规计划和日调整属性共用版本口径。
     *
     * @param factoryCode 工厂编码
     * @param year 定稿年份
     * @param month 定稿月份
     * @param productionVersion 该月定稿排产版本
     * @return 约束到该排产版本的月计划查询
     */
    private LambdaQueryWrapper<FactoryMonthPlanProductionFinalResult> monthPlanVersionQuery(
            String factoryCode, int year, int month, String productionVersion) {
        // 同一排产版本下可能同时存在原始需求版本和调整需求版本，不能用 MONTH_PLAN_VERSION 过滤。
        return new LambdaQueryWrapper<FactoryMonthPlanProductionFinalResult>()
                .eq(FactoryMonthPlanProductionFinalResult::getFactoryCode, factoryCode)
                .eq(FactoryMonthPlanProductionFinalResult::getYear, year)
                .eq(FactoryMonthPlanProductionFinalResult::getMonth, month)
                .eq(FactoryMonthPlanProductionFinalResult::getProductionVersion, productionVersion)
                .eq(FactoryMonthPlanProductionFinalResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode());
    }

    /**
     * 输出月计划查询版本口径和施工阶段统计。
     *
     * @param factoryCode       工厂编码
     * @param year              年份
     * @param month             月份
     * @param productionVersion 排产版本
     * @param monthPlanList     月计划列表
     */
    private void traceMonthPlanQuerySummary(String factoryCode,
                                            int year,
                                            int month,
                                            String productionVersion,
                                            List<FactoryMonthPlanProductionFinalResult> monthPlanList) {
        int trialCount = 0;
        int massTrialCount = 0;
        int formalCount = 0;
        int otherCount = 0;
        Set<String> demandVersionSet = new LinkedHashSet<String>(4);
        if (!CollectionUtils.isEmpty(monthPlanList)) {
            for (FactoryMonthPlanProductionFinalResult plan : monthPlanList) {
                if (Objects.isNull(plan)) {
                    continue;
                }
                if (StringUtils.isNotEmpty(plan.getMonthPlanVersion())) {
                    demandVersionSet.add(plan.getMonthPlanVersion());
                }
                if (StringUtils.equals(ConstructionStageEnum.TRIAL.getCode(), plan.getConstructionStage())) {
                    trialCount++;
                    continue;
                }
                if (StringUtils.equals(ConstructionStageEnum.MASS_TRIAL.getCode(), plan.getConstructionStage())) {
                    massTrialCount++;
                    continue;
                }
                if (StringUtils.equals(ConstructionStageEnum.FORMAL.getCode(), plan.getConstructionStage())) {
                    formalCount++;
                    continue;
                }
                otherCount++;
            }
        }
        log.info("月生产计划按排产版本加载完成, factoryCode: {}, year: {}, month: {}, productionVersion: {}, "
                        + "需求版本集合: {}, loadedCount: {}, 试制行数: {}, 量试行数: {}, 正式行数: {}, 其他行数: {}",
                factoryCode, year, month, productionVersion, demandVersionSet,
                CollectionUtils.isEmpty(monthPlanList) ? 0 : monthPlanList.size(),
                trialCount, massTrialCount, formalCount, otherCount);
    }

    /**
     * 为 S4.3 SKU 归集选择每个物料唯一的基础月计划。
     * <p>跨月时同一物料可能同时存在两个月计划，归集只能生成一个 DTO；dayN 读取仍由 Resolver 按业务日期取对应月份。</p>
     *
     * @param context                     排程上下文
     * @param loadedPlanList              多月月计划
     * @param scheduleWindowEndDate       排程窗口结束日，闭区间
     * @param earlyProductionRangeEndDate 提前生产观察结束日，闭区间
     * @return 去重后的归集月计划
     */
    private List<FactoryMonthPlanProductionFinalResult> selectSchedulingMonthPlanList(
            LhScheduleContext context,
            List<FactoryMonthPlanProductionFinalResult> loadedPlanList,
            Date scheduleWindowEndDate,
            Date earlyProductionRangeEndDate) {
        Map<String, FactoryMonthPlanProductionFinalResult> selectedPlanMap =
                new LinkedHashMap<String, FactoryMonthPlanProductionFinalResult>(128);
        if (CollectionUtils.isEmpty(loadedPlanList)) {
            return new ArrayList<FactoryMonthPlanProductionFinalResult>(0);
        }
        for (FactoryMonthPlanProductionFinalResult plan : loadedPlanList) {
            if (Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())) {
                continue;
            }
            String materialStatusKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    plan.getMaterialCode(), plan.getProductStatus());
            FactoryMonthPlanProductionFinalResult selectedPlan = selectedPlanMap.get(materialStatusKey);
            if (Objects.isNull(selectedPlan)
                    || shouldReplaceSchedulingPlan(context, selectedPlan, plan,
                    scheduleWindowEndDate, earlyProductionRangeEndDate)) {
                selectedPlanMap.put(materialStatusKey, plan);
            }
        }
        return new ArrayList<FactoryMonthPlanProductionFinalResult>(selectedPlanMap.values());
    }

    /**
     * 判断候选月计划是否更适合作为本轮 SKU 归集基础计划。
     *
     * @param context                     排程上下文
     * @param selectedPlan                已选计划
     * @param candidatePlan               候选计划
     * @param scheduleWindowEndDate       排程窗口结束日，闭区间
     * @param earlyProductionRangeEndDate 提前生产观察结束日，闭区间
     * @return true-替换
     */
    private boolean shouldReplaceSchedulingPlan(LhScheduleContext context,
                                                FactoryMonthPlanProductionFinalResult selectedPlan,
                                                FactoryMonthPlanProductionFinalResult candidatePlan,
                                                Date scheduleWindowEndDate,
                                                Date earlyProductionRangeEndDate) {
        boolean selectedHasWindowPlan = hasWindowPlanQty(
                selectedPlan, context.getScheduleDate(), scheduleWindowEndDate);
        boolean candidateHasWindowPlan = hasWindowPlanQty(
                candidatePlan, context.getScheduleDate(), scheduleWindowEndDate);
        if (selectedHasWindowPlan != candidateHasWindowPlan) {
            return candidateHasWindowPlan;
        }
        LocalDate startDate = toLocalDate(context.getScheduleDate());
        LocalDate earlyRangeEndDate = toLocalDate(earlyProductionRangeEndDate);
        LocalDate selectedFuturePlanDate = findFirstPositivePlanDate(
                selectedPlan, startDate, earlyRangeEndDate);
        LocalDate candidateFuturePlanDate = findFirstPositivePlanDate(
                candidatePlan, startDate, earlyRangeEndDate);
        if (!Objects.equals(selectedFuturePlanDate, candidateFuturePlanDate)) {
            if (Objects.isNull(selectedFuturePlanDate)) {
                return Objects.nonNull(candidateFuturePlanDate);
            }
            if (Objects.isNull(candidateFuturePlanDate)) {
                return false;
            }
            return candidateFuturePlanDate.isBefore(selectedFuturePlanDate);
        }
        return !isPlanInScheduleMonth(selectedPlan, context.getScheduleDate())
                && isPlanInScheduleMonth(candidatePlan, context.getScheduleDate());
    }

    /**
     * 在指定范围内查找当前月计划记录最早的正日计划日期。
     *
     * <p>只读取传入记录真实所属年月的 DAY_N，避免跨月时把 July day32 或其他月记录
     * 误当成候选来源；该方法只参与同 SKU 多月基础记录选择，不执行数据库查询。</p>
     *
     * @param plan      单月月计划记录
     * @param startDate 查找起始日
     * @param endDate   查找结束日
     * @return 最早正计划日期；范围内无计划返回 null
     */
    private LocalDate findFirstPositivePlanDate(FactoryMonthPlanProductionFinalResult plan,
                                                LocalDate startDate,
                                                LocalDate endDate) {
        if (Objects.isNull(plan) || Objects.isNull(startDate) || Objects.isNull(endDate)
                || Objects.isNull(plan.getYear()) || Objects.isNull(plan.getMonth())) {
            return null;
        }
        for (LocalDate productionDate = startDate; !productionDate.isAfter(endDate);
             productionDate = productionDate.plusDays(1)) {
            if (productionDate.getYear() != plan.getYear()
                    || productionDate.getMonthValue() != plan.getMonth()) {
                continue;
            }
            if (MonthPlanDateResolver.hasPlanQty(
                    MonthPlanDayQtyUtil.resolveDayQty(plan, productionDate.getDayOfMonth()))) {
                return productionDate;
            }
        }
        return null;
    }

    /**
     * 判断月计划在排程窗口内是否有日计划量。
     *
     * @param plan      月计划
     * @param startDate 窗口开始日期
     * @param endDate   窗口结束日期
     * @return true-窗口内有计划
     */
    private boolean hasWindowPlanQty(FactoryMonthPlanProductionFinalResult plan, Date startDate, Date endDate) {
        if (Objects.isNull(plan) || Objects.isNull(startDate) || Objects.isNull(endDate)
                || Objects.isNull(plan.getYear()) || Objects.isNull(plan.getMonth())) {
            return false;
        }
        LocalDate startLocalDate = toLocalDate(startDate);
        LocalDate endLocalDate = toLocalDate(endDate);
        LocalDate cursor = startLocalDate;
        while (!cursor.isAfter(endLocalDate)) {
            if (cursor.getYear() == plan.getYear() && cursor.getMonthValue() == plan.getMonth()
                    && MonthPlanDateResolver.hasPlanQty(
                    MonthPlanDayQtyUtil.resolveDayQty(plan, cursor.getDayOfMonth()))) {
                return true;
            }
            cursor = cursor.plusDays(1);
        }
        return false;
    }

    /**
     * 判断月计划是否属于排程窗口 T 日所在月份。
     *
     * @param plan         月计划
     * @param scheduleDate T 日
     * @return true-属于 T 日月份
     */
    private boolean isPlanInScheduleMonth(FactoryMonthPlanProductionFinalResult plan, Date scheduleDate) {
        if (Objects.isNull(plan) || Objects.isNull(scheduleDate)
                || Objects.isNull(plan.getYear()) || Objects.isNull(plan.getMonth())) {
            return false;
        }
        LocalDate scheduleLocalDate = toLocalDate(scheduleDate);
        return scheduleLocalDate.getYear() == plan.getYear()
                && scheduleLocalDate.getMonthValue() == plan.getMonth();
    }

    /**
     * 加载工作日历
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param startDate   开始日期
     * @param endDate     结束日期
     */
    private void loadWorkCalendar(LhScheduleContext context, String factoryCode, Date startDate, Date endDate) {
        List<MdmWorkCalendar> workCalendarList = workCalendarMapper.selectList(
                new LambdaQueryWrapper<MdmWorkCalendar>()
                        .eq(MdmWorkCalendar::getFactoryCode, factoryCode)
                        .eq(MdmWorkCalendar::getProcCode, LhScheduleConstant.PROC_CODE_LH)
                        .ge(MdmWorkCalendar::getProductionDate, startDate)
                        .lt(MdmWorkCalendar::getProductionDate, endDate)
                        .eq(MdmWorkCalendar::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        context.setWorkCalendarList(workCalendarList != null ? workCalendarList : context.getWorkCalendarList());
        log.debug("工作日历加载完成, 数量: {}", context.getWorkCalendarList().size());
    }

    /**
     * 加载胎胚实时库存，按胎胚编码汇总库存数量。
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param stockDate   库存日期
     */
    private void loadEmbryoRealtimeStock(LhScheduleContext context, String factoryCode, Date stockDate) {
        List<String> embryoCodeList = context.getMonthPlanList().stream()
                .map(FactoryMonthPlanProductionFinalResult::getEmbryoCode)
                .filter(StringUtils::isNotEmpty)
                .distinct()
                .collect(Collectors.toList());
        Map<String, Integer> stockMap = new HashMap<>(Math.max(16, embryoCodeList.size()));
        if (CollectionUtils.isEmpty(embryoCodeList)) {
            context.setEmbryoRealtimeStockMap(stockMap);
            log.debug("胎胚实时库存加载完成, 数量: {}", stockMap.size());
            return;
        }
        List<CxStock> stockList = cxStockMapper.selectList(new LambdaQueryWrapper<CxStock>()
                .eq(CxStock::getFactoryCode, factoryCode)
                .eq(CxStock::getStockDate, stockDate)
                .in(CxStock::getEmbryoCode, embryoCodeList));
        if (stockList != null) {
            for (CxStock stock : stockList) {
                if (StringUtils.isNotEmpty(stock.getEmbryoCode())) {
                    stockMap.merge(stock.getEmbryoCode(), resolveStockNum(stock.getStockNum()), Integer::sum);
                }
            }
        }
        context.setEmbryoRealtimeStockMap(stockMap);
        log.debug("胎胚实时库存加载完成, 数量: {}", stockMap.size());
    }

    /**
     * 独立加载排程窗口内按结构配置的胎胚最早可供硫化时间。
     *
     * <p>按工厂读取成型批次快照，后结构名称保持大小写敏感的精确键；
     * 同结构取最早时间，同时刻按主键稳定选择来源，时间和标识不得跨记录拼接。</p>
     *
     * <p><b>批次合并口径</b>：成型每批产出「窗口 8 个班次 + 窗口外最多 4 个班次预测」，
     * 相邻两批（键=成型排程日）覆盖的班次有交集、并集更远。因此：</p>
     * <ul>
     *   <li>窗口第一天批次（= {@code T日}）：上一轮成型产出，历史口径，恒参与；</li>
     *   <li>窗口中间日批次（= 硫化目标日，即本次编排里今天刚跑完的成型批次）：
     *       仅当勾选「更新结构最早可供硫化时间」（{@link LhScheduleContext#isUpdateStructureLhTimeEnabled()}）时参与，
     *       其结构取值<b>覆盖</b>窗口第一天批次的同名结构（今天排的数据更新交集部分），
     *       窗口第一天批次独有的结构保留 —— 两批并集即给出更远的班次预测覆盖。</li>
     * </ul>
     *
     * @param context         排程上下文
     * @param factoryCode     分厂编号
     * @param windowStartTime 排程窗口开始时间（包含），即 T 日
     * @param windowEndTime   排程窗口结束时间（不包含）
     */
    private void loadStructureEarliestLhTime(LhScheduleContext context,
                                             String factoryCode,
                                             Date windowStartTime,
                                             Date windowEndTime) {
        // 1. 窗口第一天批次（T 日）：历史口径，恒加载
        StructureLhTimeBatch firstDayBatch = this.loadStructureLhTimeBatch(factoryCode, windowStartTime);
        Map<String, Date> earliestTimeMap = new LinkedHashMap<>(firstDayBatch.getEarliestTimeMap());
        Map<String, Date> continuationEndingTimes = new LinkedHashMap<>(firstDayBatch.endingTimeMap);
        Map<String, Set<String>> continuationPreviousStructures = new LinkedHashMap<>(firstDayBatch.previousStructureMap);
        Map<String, Boolean> transferMap = new LinkedHashMap<>(firstDayBatch.transferMap);
        Map<String, CxEmbryoLhTime> sourceMap = new LinkedHashMap<>(firstDayBatch.getSourceMap());

        // 2. 窗口中间日批次（= 硫化目标日，本次编排里今天刚排出的成型数据）：
        //    勾选更新开关时参与，重叠结构用新批覆盖老批；未勾选保持原口径（只认窗口第一天批次）。
        StructureLhTimeBatch targetDayBatch = null;
        Date targetDayBatchDate = Objects.nonNull(context.getScheduleTargetDate())
                ? LhScheduleTimeUtil.clearTime(context.getScheduleTargetDate()) : null;
        boolean mergeTargetDayBatch = context.isUpdateStructureLhTimeEnabled()
                && Objects.nonNull(targetDayBatchDate)
                && !Objects.equals(targetDayBatchDate, windowStartTime);
        if (mergeTargetDayBatch) {
            targetDayBatch = this.loadStructureLhTimeBatch(factoryCode, targetDayBatchDate);
            // 新批次按前结构整体覆盖，不能把旧批较晚时间和新批记录跨批聚合。
            continuationEndingTimes.putAll(targetDayBatch.endingTimeMap);
            // 前后结构关系独立于供胚时间；新批空前结构集合也要覆盖，防止沿用旧关系。
            continuationPreviousStructures.putAll(targetDayBatch.previousStructureMap);
            // 转产独立于最早时间；新批明确非转产时必须清除旧批身份，不能跨批做或运算。
            transferMap.putAll(targetDayBatch.transferMap);
            List<String> changedDetails = new ArrayList<>();
            for (Map.Entry<String, Date> entry : targetDayBatch.getEarliestTimeMap().entrySet()) {
                String structureName = entry.getKey();
                Date previousTime = earliestTimeMap.get(structureName);
                if (Objects.isNull(previousTime)) {
                    // 窗口第一天批次没有该结构 → 新增（并集扩大预测覆盖范围）
                    changedDetails.add(structureName + ": 新增 " + LhScheduleTimeUtil.formatDateTime(entry.getValue()));
                } else if (!Objects.equals(previousTime, entry.getValue())) {
                    // 交集结构：记录"老 -> 新"对比，便于现场核对今天排出的数据更新结果
                    changedDetails.add(structureName + ": " + LhScheduleTimeUtil.formatDateTime(previousTime)
                            + " -> " + LhScheduleTimeUtil.formatDateTime(entry.getValue()));
                }
                earliestTimeMap.put(structureName, entry.getValue());
                CxEmbryoLhTime targetSource = targetDayBatch.getSourceMap().get(structureName);
                if (Objects.nonNull(targetSource)) {
                    sourceMap.put(structureName, targetSource);
                }
            }
            context.setStructureLhTimeOverriddenDetail(String.join(", ", changedDetails));
        }

        context.setStructureContinuationEndingTimeMap(continuationEndingTimes);
        context.setStructureContinuationPreviousStructureMap(Collections.unmodifiableMap(continuationPreviousStructures));
        context.setStructureEarliestLhTimeMap(earliestTimeMap);
        context.setStructureTransferMap(Collections.unmodifiableMap(transferMap));
        log.info("结构转产快照, factoryCode={}, batchNo={}, firstBatchDate={}, targetBatchDate={}, mergeTarget={}, transfers={}",
                factoryCode, context.getBatchNo(), windowStartTime, targetDayBatchDate, mergeTargetDayBatch, transferMap);
        context.setStructureSwitchSourceMap(sourceMap);
        log.info("胎胚最早可供硫化时间加载完成, factoryCode: {}, 窗口第一天批次: {}, 窗口中间日批次: {}, "
                        + "启用中间日合并: {}, 批次条数: 第一天{}条/中间日{}条, 有效结构: 第一天{}个/中间日{}个/合并后{}个, "
                        + "中间日覆盖明细(新增或老->新): {}, 忽略条数: 第一天{}/中间日{}, "
                        + "批内同结构重复: 第一天{}/中间日{}, 窗口结束时间: {}, finalEarliestTimeMap: {}",
                factoryCode,
                LhScheduleTimeUtil.formatDateTime(windowStartTime),
                Objects.nonNull(targetDayBatch) ? LhScheduleTimeUtil.formatDateTime(targetDayBatchDate) : "未启用",
                mergeTargetDayBatch,
                firstDayBatch.getRowCount(),
                Objects.nonNull(targetDayBatch) ? targetDayBatch.getRowCount() : 0,
                firstDayBatch.getEarliestTimeMap().size(),
                Objects.nonNull(targetDayBatch) ? targetDayBatch.getEarliestTimeMap().size() : 0,
                earliestTimeMap.size(),
                context.getStructureLhTimeOverriddenDetail(),
                firstDayBatch.getIgnoredCount(),
                Objects.nonNull(targetDayBatch) ? targetDayBatch.getIgnoredCount() : 0,
                firstDayBatch.getDuplicateCount(),
                Objects.nonNull(targetDayBatch) ? targetDayBatch.getDuplicateCount() : 0,
                LhScheduleTimeUtil.formatDateTime(windowEndTime),
                earliestTimeMap);
    }

    /**
     * 加载单个成型批次的供胚来源、前结构收尾、前后结构关系及转产快照。
     *
     * <p>取数口径：工厂 + 成型排程日精确匹配（成型按「工厂 + 排程日」批次先删后插，一日期一快照），
     * 按主键升序保证同时刻稳定选择来源；逻辑删除由框架过滤。</p>
     * <p>聚合口径：键取后结构名称（{@code NEXT_STRUCTURE_NAME}，大小写敏感精确匹配），
     * 同结构取最早时间；命中更早时间时时间与来源记录成对覆盖，禁止跨记录拼接。</p>
     *
     * @param factoryCode 分厂编号
     * @param batchDate   成型批次日期（= 成型排程日）
     * @return 该批次的加载结果（无数据时为空映射，不为 null）
     */
    private StructureLhTimeBatch loadStructureLhTimeBatch(String factoryCode, Date batchDate) {
        List<CxEmbryoLhTime> configuredTimeList = cxEmbryoLhTimeMapper.selectList(
                new LambdaQueryWrapper<CxEmbryoLhTime>()
                        .eq(CxEmbryoLhTime::getFactoryCode, factoryCode)
                        .eq(CxEmbryoLhTime::getScheduleDate, batchDate)
                        // 同时刻按主键稳定选择来源；逻辑删除由框架过滤。
                        .orderByAsc(CxEmbryoLhTime::getId));
        Map<String, Date> earliestTimeMap = new LinkedHashMap<>(16);
        // 前结构快照必须在后结构供胚过滤之前建立，保留没有后结构的真实收尾记录。
        Map<String, Date> endingTimeMap = new LinkedHashMap<>(16);
        if (configuredTimeList != null) {
            configuredTimeList.stream().filter(Objects::nonNull)
                    .filter(record -> StringUtils.isNotEmpty(record.getStructureName()))
                    .forEach(record -> {
                        String structureName = record.getStructureName();
                        Date endingTime = record.getEndingTime();
                        // 空时间也保留结构键，使更新批次能清除该结构旧的收尾证据。
                        if (!endingTimeMap.containsKey(structureName)) {
                            endingTimeMap.put(structureName, endingTime);
                        } else if (endingTime != null && (endingTimeMap.get(structureName) == null
                                || endingTime.after(endingTimeMap.get(structureName)))) {
                            endingTimeMap.put(structureName, endingTime);
                        }
                    });
        }
        // 转产聚合不能依赖最早时间是否存在，也不能只读取最早时间命中的单条记录。
        Map<String, Boolean> transferMap = CollectionUtils.isEmpty(configuredTimeList)
                ? Collections.emptyMap() : configuredTimeList.stream().filter(Objects::nonNull)
                .filter(record -> StringUtils.isNotEmpty(record.getNextStructureName()))
                .filter(record -> record.getIsDelete() == null
                        || Objects.equals(DeleteFlagEnum.NORMAL.getCode(), record.getIsDelete()))
                .collect(Collectors.toMap(CxEmbryoLhTime::getNextStructureName,
                        record -> Objects.equals(1, record.getIsTransfer()),
                        (first, second) -> first || second, LinkedHashMap::new));
        Map<String, CxEmbryoLhTime> sourceMap = new LinkedHashMap<>(16);
        int ignoredCount = 0;
        int duplicateCount = 0;
        if (!CollectionUtils.isEmpty(configuredTimeList)) {
            for (CxEmbryoLhTime configuredTime : configuredTimeList) {
                if (Objects.isNull(configuredTime)
                        || StringUtils.isEmpty(configuredTime.getNextStructureName())
                        || Objects.isNull(configuredTime.getEarliestLhTime())
                        || (Objects.nonNull(configuredTime.getIsDelete())
                        && !Objects.equals(DeleteFlagEnum.NORMAL.getCode(), configuredTime.getIsDelete()))) {
                    ignoredCount++;
                    continue;
                }
                String structureName = configuredTime.getNextStructureName();
                Date currentEarliestTime = earliestTimeMap.get(structureName);
                if (Objects.nonNull(currentEarliestTime)) {
                    duplicateCount++;
                }
                if (Objects.isNull(currentEarliestTime)
                        || configuredTime.getEarliestLhTime().before(currentEarliestTime)) {
                    earliestTimeMap.put(structureName, configuredTime.getEarliestLhTime());
                    sourceMap.put(structureName, configuredTime);
                }
            }
        }
        return new StructureLhTimeBatch(CollectionUtils.isEmpty(configuredTimeList) ? 0 : configuredTimeList.size(),
                earliestTimeMap, sourceMap, endingTimeMap, this.buildContinuationPreviousStructureMap(configuredTimeList),
                transferMap, ignoredCount, duplicateCount);
    }

    /**
     * 从同批原始记录建立续作专用前后结构关系，不以最早供胚时间过滤真实收尾证据。
     *
     * @param records 已按工厂及成型排程日期查询、由框架过滤逻辑删除的记录
     * @return 后结构到前结构的只读集合映射，空集合用于新批清除旧关系
     */
    private Map<String, Set<String>> buildContinuationPreviousStructureMap(List<CxEmbryoLhTime> records) {
        if (CollectionUtils.isEmpty(records)) {
            return Collections.emptyMap();
        }
        return records.stream().filter(Objects::nonNull)
                .filter(record -> StringUtils.isNotEmpty(record.getNextStructureName()))
                .collect(Collectors.groupingBy(CxEmbryoLhTime::getNextStructureName, LinkedHashMap::new,
                        Collectors.collectingAndThen(Collectors.toList(), sources -> {
                            Set<String> previousStructures = sources.stream()
                                    .map(CxEmbryoLhTime::getStructureName)
                                    .filter(StringUtils::isNotEmpty)
                                    .collect(Collectors.toCollection(LinkedHashSet::new));
                            return Collections.unmodifiableSet(previousStructures);
                        })));
    }

    /**
     * 单个成型批次的供胚、收尾、前后结构关系及转产加载结果。
     */
    private static class StructureLhTimeBatch {

        /**
         * 该批次查询到的原始条数
         */
        private final int rowCount;

        /**
         * 后结构名称 -> 该批次内的最早可供硫化时间
         */
        private final Map<String, Date> earliestTimeMap;

        /**
         * 后结构名称 -> 命中的来源记录（与时间同源，保证不跨记录拼接）
         */
        private final Map<String, CxEmbryoLhTime> sourceMap;

        /**
         * 前结构名称到批内最晚收尾时间，空值用于表达新批次缺失时间。
         */
        private final Map<String, Date> endingTimeMap;

        /**
         * 后结构到前结构集合，独立于后结构最早供胚来源。
         */
        private final Map<String, Set<String>> previousStructureMap;

        /**
         * 后结构转产聚合，保留非转产键用于新批覆盖旧批身份。
         */
        private final Map<String, Boolean> transferMap;

        /**
         * 被忽略条数（后结构为空 / 最早时间为空 / 已逻辑删除）
         */
        private final int ignoredCount;

        /**
         * 批内同结构重复条数（用于日志核对，不影响取最早结果）
         */
        private final int duplicateCount;

        /**
         * 保存同一成型批次的供胚、收尾、前后结构关系及转产独立索引。
         *
         * @param rowCount             原始记录数量
         * @param earliestTimeMap      后结构最早供胚时间
         * @param sourceMap            后结构供胚来源
         * @param endingTimeMap        前结构最晚收尾时间
         * @param previousStructureMap 后结构到前结构集合
         * @param transferMap          后结构转产聚合结果
         * @param ignoredCount         后结构无效记录数量
         * @param duplicateCount       后结构重复记录数量
         */
        private StructureLhTimeBatch(int rowCount, Map<String, Date> earliestTimeMap,
                                     Map<String, CxEmbryoLhTime> sourceMap, Map<String, Date> endingTimeMap,
                                     Map<String, Set<String>> previousStructureMap,
                                     Map<String, Boolean> transferMap, int ignoredCount, int duplicateCount) {
            this.endingTimeMap = endingTimeMap;
            this.previousStructureMap = previousStructureMap;
            this.transferMap = transferMap;
            this.rowCount = rowCount;
            this.earliestTimeMap = earliestTimeMap;
            this.sourceMap = sourceMap;
            this.ignoredCount = ignoredCount;
            this.duplicateCount = duplicateCount;
        }

        private int getRowCount() {
            return rowCount;
        }

        private Map<String, Date> getEarliestTimeMap() {
            return earliestTimeMap;
        }

        private Map<String, CxEmbryoLhTime> getSourceMap() {
            return sourceMap;
        }

        private int getIgnoredCount() {
            return ignoredCount;
        }

        private int getDuplicateCount() {
            return duplicateCount;
        }
    }

    /**
     * 按工厂一次性加载结构胎胚首班限量，空配置沿用原数量规则，零值保留为零额度。
     *
     * @param context     当前批次上下文
     * @param factoryCode 工厂编码
     */
    private void loadStructureTreadCount(LhScheduleContext context, String factoryCode) {
        List<CxStructureTreadConfig> configs = cxStructureTreadConfigMapper.selectList(
                new LambdaQueryWrapper<CxStructureTreadConfig>()
                        .eq(CxStructureTreadConfig::getFactoryCode, factoryCode));
        Map<String, Map<String, Integer>> counts = new LinkedHashMap<>(16);
        Set<List<String>> invalidKeys = new HashSet<>(16);
        for (CxStructureTreadConfig config : configs) {
            if (StringUtils.isEmpty(config.getStructureCode()) || StringUtils.isEmpty(config.getEmbryoCode())
                    || Objects.isNull(config.getTreadCount())) {
                continue;
            }
            List<String> key = Arrays.asList(config.getStructureCode(), config.getEmbryoCode());
            Map<String, Integer> embryos = counts.computeIfAbsent(config.getStructureCode(),
                    structure -> new LinkedHashMap<>(4));
            // 异常配置仅告警，不中止排程；整个冲突键不参与限量，禁止任取一条覆盖。
            if (config.getTreadCount() < 0 || embryos.containsKey(config.getEmbryoCode()) || invalidKeys.contains(key)) {
                embryos.remove(config.getEmbryoCode());
                invalidKeys.add(key);
                log.warn("结构胎胚首班配置无效，本键不参与限量, factoryCode={}, batchNo={}, configId={}, "
                                + "structure={}, embryo={}, treadCount={}", factoryCode, context.getBatchNo(),
                        config.getId(), config.getStructureCode(), config.getEmbryoCode(), config.getTreadCount());
                continue;
            }
            embryos.put(config.getEmbryoCode(), config.getTreadCount());
        }
        counts.replaceAll((structure, embryos) -> Collections.unmodifiableMap(embryos));
        context.setStructureTreadCountMap(Collections.unmodifiableMap(counts));
        log.info("结构胎胚首班限量加载完成, factoryCode: {}, batchNo: {}, configCount: {}, structureCount: {}",
                factoryCode, context.getBatchNo(), configs.size(), counts.size());
    }

    /**
     * 为清洗初始化单独冻结物料及产品状态对应的真实硫化余量。
     * 复用公共计算入口，覆盖缺少胎胚号的月计划，空状态按正规S处理。
     * 同一身份只计算一次，正式窗口和延期副本均读取该批只读输入。
     *
     * @param context 已加载月计划、完成量和日计划调整等余量计算数据的上下文
     */
    private void loadCleaningInitialSurplusQtyMap(LhScheduleContext context) {
        Map<String, Integer> surplusQtyMap = new LinkedHashMap<>();
        for (FactoryMonthPlanProductionFinalResult plan : context.getMonthPlanList()) {
            String productStatus = StringUtils.defaultIfBlank(StringUtils.trimToEmpty(plan.getProductStatus()),
                    TrialStatusEnum.FORMAL.getCode());
            String materialStatusKey = MonthPlanDateResolver.buildMaterialStatusKey(plan.getMaterialCode(), productStatus);
            surplusQtyMap.computeIfAbsent(materialStatusKey,
                    key -> scheduleAdjustHandler.calculatePlanSurplusQty(context, plan));
        }
        context.setCleaningInitialSurplusQtyMap(Collections.unmodifiableMap(surplusQtyMap));
    }

    /**
     * 加载胎胚收尾标识Map。
     * <p>以胎胚维度合并硫化余量（口径与排程阶段 {@link ScheduleAdjustHandler#calculatePlanSurplusQty} 一致），
     * 合并前先按「余量段」做<b>断点过滤</b>（与成型 S5.1.R {@code resolveContinuousEmbryoSurplusKeys} 同源）：
     * 计划段与当前排产周期断开的账户（典型是次月或更远未来才生产的物料）不计入胎胚余量，
     * 否则胎胚余量会被未来段长期顶在阈值之上、永远判不了收尾。</p>
     * <p>结合胎胚实时库存计算胎胚余量，按主销正规参与情况判定收尾标识：
     * <ul>
     *   <li>合并余量中含主销正规：仅以主销正规账户余量合计 − 胎胚库存，&lt;= 0 标识收尾(1)</li>
     *   <li>无主销仅非主销正规：非主销正规余量 − 库存 ≤2 且未命中 SYS0304033 keep → 收尾</li>
     *   <li>纯试验 / 量试（无正规账户）：全量余量 − 库存 ≤0 → 收尾；与正规混排时试验账户仍不进正规余量桶</li>
     *   <li>结构切换完成（成型在机双结构判定，与成型侧 {@code buildMachineOnlineEmbryoMap} 同源）：
     *       前结构胎胚无论余量多少强制标识收尾(1)，优先级高于余量判定</li>
     *   <li>其余标识非收尾(0)</li>
     * </ul>
     * 胎胚全量余量（含试验/量试/非主销）仍用于交班收尾同步；key取月计划中所有胎胚代码全集，无库存记录默认0。
     * 同时把「结构切换完成」的那些机台的<b>后结构</b>（= 机台当前在产结构）集合写入
     * {@link LhScheduleContext#getSwitchedNextStructureNameSet()}，供硫化算法后续使用。</p>
     *
     * @param context 排程上下文
     */
    private void loadEmbryoEndingFlagMap(LhScheduleContext context) {
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = context.getMonthPlanList();
        Map<String, Integer> embryoEndingFlagMap = new LinkedHashMap<>();
        if (CollectionUtils.isEmpty(monthPlanList)) {
            context.setEmbryoEndingFlagMap(embryoEndingFlagMap);
            log.debug("月生产计划为空，胎胚收尾标识Map为空");
            return;
        }

        // 1. 查询主销产品物料集合（SCHEDULE_TYPE='01'），逻辑删除由框架自动过滤
        Set<String> mainProductCodes = skuScheduleCategoryMapper.selectList(
                        new LambdaQueryWrapper<MdmSkuScheduleCategory>()
                                .eq(MdmSkuScheduleCategory::getScheduleType, MAIN_PRODUCT_SCHEDULE_TYPE))
                .stream()
                .map(MdmSkuScheduleCategory::getMaterialCode)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toSet());

        // 1.5 结构切换判定（成型在机双结构，与成型侧 buildMachineOnlineEmbryoMap 同源）：
        //     同一台成型机的在机快照同时存在结构切换前后两个结构的胎胚行时，说明结构切换已经完成——
        //     命中的前结构胎胚强制标记收尾（优先级高于步骤 3 的余量判定）；
        //     但同一结构可能多机台并行生产，前结构仍有机台在产时只算"部分机台切走"，不判收尾（结构级豁免，
        //     见 detectStructureSwitch），交由余量判定兜底；
        //     同时留存这些机台切换后的「后结构」，供硫化算法后续使用
        StructureSwitchDetectionResult switchDetectionResult = this.detectStructureSwitch(context);
        Set<String> switchedStructureEmbryoSet = switchDetectionResult.getPrevStructureEmbryoCodeSet();

        // 1.6 前结构已结束判定（交班在机标识 + 月度结构配置时间线，含跨月回溯）：
        //     机台交班在产结构在配置时间线上已有后继 → 其前结构不再成型，前结构胎胚强制收尾。
        //     与在机双结构判定互补：双结构依赖切换当天的在机快照（跨天即消失），本判定跨天、跨月仍可判。
        //     本批 LH_TIME 后结构（structureEarliestLhTimeMap）不得判为已结束（跨月同名再入）。
        PrevStructureEndedResult prevStructureEndedResult = this.detectPrevStructureEndedStructures(context);

        // 2. 以胎胚维度合并硫化余量；余量收尾：主销正规≤0；非主销正规≤2 后再判 SYS0304033；
        //    纯试验/量试（无正规）全量余量≤0；与正规混排时试验账户仍不进正规余量桶。
        //    合并前先按「余量段」做断点过滤（EmbryoSurplusContinuityFilter，与成型 S5.1.R 同源）：
        //    计划段与当前排产周期断开的账户（典型是次月或更远未来才开始生产的物料）不计入胎胚余量，
        //    否则这类账户会把胎胚余量长期顶在阈值之上，胎胚永远判不了收尾。
        Map<String, Integer> embryoSurplusMap = new LinkedHashMap<>();
        Map<String, Integer> embryoMainFormalSurplusMap = new LinkedHashMap<>();
        Map<String, Integer> embryoNonMainFormalSurplusMap = new LinkedHashMap<>();
        Map<String, Integer> embryoNonMainFormalMonthTotalMap = new LinkedHashMap<>();
        Map<String, Boolean> embryoHasMainFormalMap = new LinkedHashMap<>();
        Map<String, Boolean> embryoHasNonMainFormalMap = new LinkedHashMap<>();
        long[] productionCycleRange = this.resolveProductionCycleRange(context);
        int skuMaxDiscontinueDays = this.resolveSkuMaxDiscontinueDays(context);
        // 账户键（物料|*|状态）→ 硫化余量、原始TOTAL、余量段、所属胎胚、账户类型
        Map<String, Integer> accountSurplusMap = new LinkedHashMap<>();
        Map<String, Integer> accountOriginalTotalMap = new LinkedHashMap<>();
        Map<String, long[]> accountSegmentMap = new LinkedHashMap<>();
        Map<String, String> accountEmbryoMap = new LinkedHashMap<>();
        Map<String, Boolean> accountMainFormalMap = new LinkedHashMap<>();
        Map<String, Boolean> accountNonMainFormalMap = new LinkedHashMap<>();
        for (FactoryMonthPlanProductionFinalResult plan : monthPlanList) {
            String embryoCode = plan.getEmbryoCode();
            if (StringUtils.isEmpty(embryoCode) || StringUtils.isEmpty(plan.getMaterialCode())) {
                continue;
            }
            // 复用排程阶段余量计算口径，保证基础数据与排程判定一致
            LhSurplusResultVo surplusInfo = scheduleAdjustHandler.resolvePlanSurplusInfo(context, plan);
            int rawSurplusQty = surplusInfo == null ? BigDecimal.ZERO.intValue() : surplusInfo.getSurplusQty();
            // 胎胚维度合并时，单个物料超产形成的负余量不能抵减同胎胚其它物料的欠产余量，
            // 否则会出现“一个物料超产、一个物料还欠，胎胚却被判收尾”的假收尾。
            int surplusQty = Math.max(0, rawSurplusQty);
            if (rawSurplusQty < 0) {
                log.info("胎胚收尾余量合并: 物料负数按0, 胎胚={}, 物料={}, 原始余量={}",
                        embryoCode, plan.getMaterialCode(), rawSurplusQty);
            }
            String accountKey = plan.getMaterialStatusKey();
            accountSurplusMap.put(accountKey, surplusQty);
            accountOriginalTotalMap.put(accountKey, plan.getTotalQty() == null ? 0 : Math.max(0, plan.getTotalQty()));
            accountEmbryoMap.put(accountKey, embryoCode);
            if (Objects.nonNull(surplusInfo) && Objects.nonNull(surplusInfo.getSegmentStart())
                    && Objects.nonNull(surplusInfo.getSegmentEnd())) {
                accountSegmentMap.put(accountKey, new long[]{
                        surplusInfo.getSegmentStart().toEpochDay(),
                        surplusInfo.getSegmentEnd().toEpochDay()});
            }
            // 空状态按正规；试验(X)/量试(T)不进主销/非主销正规桶（纯试验另走全量余量≤0）；
            // TOTAL<=0 的空正规行不计入主销/非主销正规账户（仍进 embryoSurplusMap 供交班同步），
            // 避免同料量试行被幽灵 S 拖进非主销小余量收尾
            String productStatus = StringUtils.defaultIfBlank(StringUtils.trimToEmpty(plan.getProductStatus()),
                    TrialStatusEnum.FORMAL.getCode());
            boolean trial = TrialStatusEnum.isTrialStatus(productStatus);
            int planTotalQty = plan.getTotalQty() == null ? 0 : Math.max(0, plan.getTotalQty());
            boolean countableFormal = !trial && planTotalQty > 0;
            boolean mainFormal = countableFormal && mainProductCodes.contains(plan.getMaterialCode());
            boolean nonMainFormal = countableFormal && !mainProductCodes.contains(plan.getMaterialCode());
            accountMainFormalMap.put(accountKey, mainFormal);
            accountNonMainFormalMap.put(accountKey, nonMainFormal);
            if (mainFormal) {
                embryoHasMainFormalMap.put(embryoCode, Boolean.TRUE);
            } else {
                embryoHasMainFormalMap.putIfAbsent(embryoCode, Boolean.FALSE);
            }
            if (nonMainFormal) {
                embryoHasNonMainFormalMap.put(embryoCode, Boolean.TRUE);
            } else {
                embryoHasNonMainFormalMap.putIfAbsent(embryoCode, Boolean.FALSE);
            }
        }

        // 2.1 胎胚维度断点合并：与排产周期连续的账户纳入，断开的账户剔除并留日志
        Map<String, List<String>> embryoAccountKeysMap = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : accountEmbryoMap.entrySet()) {
            embryoAccountKeysMap.computeIfAbsent(entry.getValue(), key -> new ArrayList<>()).add(entry.getKey());
        }
        for (Map.Entry<String, List<String>> entry : embryoAccountKeysMap.entrySet()) {
            String embryoCode = entry.getKey();
            List<String> accountKeys = entry.getValue();
            Set<String> includedKeys = filterContinuousAccountKeys(accountKeys, accountSegmentMap,
                    productionCycleRange, skuMaxDiscontinueDays);
            int mergedSurplusQty = includedKeys.stream()
                    .map(accountSurplusMap::get)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            int mainFormalSurplusQty = includedKeys.stream()
                    .filter(accountKey -> Boolean.TRUE.equals(accountMainFormalMap.get(accountKey)))
                    .map(accountSurplusMap::get)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            int nonMainFormalSurplusQty = includedKeys.stream()
                    .filter(accountKey -> Boolean.TRUE.equals(accountNonMainFormalMap.get(accountKey)))
                    .map(accountSurplusMap::get)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            int nonMainFormalMonthTotal = includedKeys.stream()
                    .filter(accountKey -> Boolean.TRUE.equals(accountNonMainFormalMap.get(accountKey)))
                    .map(accountOriginalTotalMap::get)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .sum();
            embryoSurplusMap.put(embryoCode, mergedSurplusQty);
            embryoMainFormalSurplusMap.put(embryoCode, mainFormalSurplusQty);
            embryoNonMainFormalSurplusMap.put(embryoCode, nonMainFormalSurplusQty);
            embryoNonMainFormalMonthTotalMap.put(embryoCode, nonMainFormalMonthTotal);
            if (includedKeys.size() < accountKeys.size()) {
                List<String> skippedKeys = accountKeys.stream()
                        .filter(accountKey -> !includedKeys.contains(accountKey))
                        .collect(Collectors.toList());
                log.info("【胎胚余量断开过滤】胎胚={} 已纳入={} 断点跳过={} 纳入余量合计={}",
                        embryoCode, formatAccountKeysWithRange(includedKeys, accountSegmentMap),
                        formatAccountKeysWithRange(skippedKeys, accountSegmentMap), mergedSurplusQty);
            }
        }

        // 2.5 交班收尾同步（与成型 filterHandoverStoppedEndings 判定同源）：
        //     ② 上一批窗口 1-3 班已排程收尾行、③ 交班不在产（已在基础数据阶段加载为证据集合），
        //     ① 胎胚余量 ∈ (0, 2 条]（余量 2 条以内，含正好 2 条；超过 2 条按正常任务继续排）。
        //     三条同时成立 → 强制胎胚收尾=1，并让硫化按胎胚库存严格排产（只消耗库存）。
        Map<String, Integer> embryoRemainMap = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : embryoSurplusMap.entrySet()) {
            int stockQty = context.getEmbryoRealtimeStockMap().getOrDefault(entry.getKey(), 0);
            embryoRemainMap.put(entry.getKey(), entry.getValue() - stockQty);
        }
        Set<String> handoverStoppedEndingEmbryoSet = resolveHandoverStoppedEndingEmbryos(
                embryoRemainMap,
                context.getCxHandoverEndingEmbryoSet(), context.getCxHandoverInProdEmbryoSet());
        context.setCxHandoverStoppedEndingEmbryoSet(handoverStoppedEndingEmbryoSet);
        log.info("【交班收尾同步】命中胎胚 {} 个: {}, 证据集合: 上一批收尾行胎胚={}, 交班在产胎胚={}",
                handoverStoppedEndingEmbryoSet.size(), handoverStoppedEndingEmbryoSet,
                context.getCxHandoverEndingEmbryoSet().size(), context.getCxHandoverInProdEmbryoSet().size());

        // 3. 判定收尾标识：交班收尾同步 > 结构切换完成 > 前结构已结束 > 余量阈值
        //    有主销正规：余量−库存 ≤0；无主销仅非主销正规：≤2 且未命中 SYS0304033 keep → 收尾；
        //    纯试验/量试（无正规账户）：全量余量−库存 ≤0 → 收尾
        int keepRatioPercent = Objects.nonNull(context.getScheduleConfig())
                ? context.getScheduleConfig().getSmallEndingSurplusKeepRatioPercent()
                : LhScheduleConstant.SMALL_ENDING_SURPLUS_KEEP_RATIO_PERCENT;
        Map<String, Integer> embryoStockMap = context.getEmbryoRealtimeStockMap();
        for (Map.Entry<String, Integer> entry : embryoSurplusMap.entrySet()) {
            String embryoCode = entry.getKey();
            int embryoStock = embryoStockMap.getOrDefault(embryoCode, 0);
            boolean hasMainFormal = embryoHasMainFormalMap.getOrDefault(embryoCode, Boolean.FALSE);
            boolean hasNonMainFormal = embryoHasNonMainFormalMap.getOrDefault(embryoCode, Boolean.FALSE);
            int mainFormalSurplusQty = embryoMainFormalSurplusMap.getOrDefault(embryoCode, 0);
            int nonMainFormalSurplusQty = embryoNonMainFormalSurplusMap.getOrDefault(embryoCode, 0);
            int nonMainFormalMonthTotal = embryoNonMainFormalMonthTotalMap.getOrDefault(embryoCode, 0);
            int totalEmbryoSurplusQty = entry.getValue() == null ? 0 : entry.getValue();
            boolean surplusEnding = resolveSurplusEndingByFormalAccounts(
                    hasMainFormal, hasNonMainFormal, mainFormalSurplusQty, nonMainFormalSurplusQty,
                    nonMainFormalMonthTotal, embryoStock, keepRatioPercent, totalEmbryoSurplusQty);
            if (!hasMainFormal && hasNonMainFormal) {
                int nonMainRemainQty = nonMainFormalSurplusQty - embryoStock;
                if (nonMainFormalMonthTotal <= 0 && nonMainFormalSurplusQty <= 0
                        || nonMainRemainQty <= NON_MAIN_PRODUCT_ENDING_THRESHOLD) {
                    log.info("非主销小余量收尾判定, embryoCode: {}, nonMainRemainQty: {}, monthTotal: {}, "
                                    + "nonMainSurplus: {}, keepRatioPercent: {}, surplusEnding: {}",
                            embryoCode, nonMainRemainQty, nonMainFormalMonthTotal, nonMainFormalSurplusQty,
                            keepRatioPercent, surplusEnding);
                }
            } else if (!hasMainFormal && !hasNonMainFormal) {
                log.info("纯试验/量试余量收尾判定, embryoCode: {}, totalSurplus: {}, stock: {}, surplusEnding: {}",
                        embryoCode, totalEmbryoSurplusQty, embryoStock, surplusEnding);
            }
            int endingFlag = resolveEmbryoEndingFlag(surplusEnding,
                    handoverStoppedEndingEmbryoSet.contains(embryoCode),
                    switchedStructureEmbryoSet.contains(embryoCode),
                    prevStructureEndedResult.getEndedEmbryoCodeSet().contains(embryoCode));
            embryoEndingFlagMap.put(embryoCode, endingFlag);
        }

        context.setEmbryoEndingFlagMap(embryoEndingFlagMap);
        // 结构切换完成的后结构集合落上下文：硫化算法后续按"这些结构已接手机台"处理，无需重复判定
        context.setSwitchedNextStructureNameSet(switchDetectionResult.getNextStructureNameSet());
        int endingCount = embryoEndingFlagMap.values().stream()
                .mapToInt(Integer::intValue)
                .filter(v -> v == EMBRYO_ENDING_FLAG_YES)
                .sum();
        log.info("胎胚收尾标识加载完成, 胎胚数量: {}, 主销产品数量: {}, 收尾胎胚数量: {}, 结构切换完成胎胚数量: {}, "
                        + "结构切换完成的后结构: {}, 前结构已结束: {}, 前结构已结束胎胚数量: {}, 交班收尾同步胎胚数量: {}",
                embryoSurplusMap.size(), mainProductCodes.size(), endingCount,
                switchedStructureEmbryoSet.size(), switchDetectionResult.getNextStructureNameSet(),
                prevStructureEndedResult.getEndedStructureSet(), prevStructureEndedResult.getEndedEmbryoCodeSet().size(),
                handoverStoppedEndingEmbryoSet.size());
    }

    /**
     * 解析当前排产周期区间（epochDay 起止）。
     *
     * <p>与硫化余量计算使用的 {@code realProductionCycleList} 同源，作为胎胚维度断点合并的锚：
     * 账户余量段与周期相接（含允许间隔）才算同一次连续生产。</p>
     *
     * @param context 排程上下文
     * @return [周期首日, 周期末日] 的 epochDay；无排产日返回 null
     */
    private long[] resolveProductionCycleRange(LhScheduleContext context) {
        Set<Date> productionDates = context.getAllProductionDateInfo();
        if (CollectionUtils.isEmpty(productionDates)) {
            return null;
        }
        long firstDay = Long.MAX_VALUE;
        long lastDay = Long.MIN_VALUE;
        for (Date productionDate : productionDates) {
            if (Objects.isNull(productionDate)) {
                continue;
            }
            long epochDay = productionDate.toInstant().atZone(ZoneId.systemDefault())
                    .toLocalDate().toEpochDay();
            firstDay = Math.min(firstDay, epochDay);
            lastDay = Math.max(lastDay, epochDay);
        }
        return firstDay == Long.MAX_VALUE ? null : new long[]{firstDay, lastDay};
    }

    /**
     * 解析 SKU 连续排产最大间隔天数（SYS0304038）。
     *
     * @param context 排程上下文
     * @return 允许断开的自然日数，空/非正按 0
     */
    private int resolveSkuMaxDiscontinueDays(LhScheduleContext context) {
        LhScheduleConfig scheduleConfig = context.getScheduleConfig();
        if (Objects.isNull(scheduleConfig)) {
            return 0;
        }
        Integer skuMaxDiscontinueDays = scheduleConfig.getSkuMaxDiscontinueDays();
        return Objects.isNull(skuMaxDiscontinueDays) || skuMaxDiscontinueDays <= 0 ? 0 : skuMaxDiscontinueDays;
    }

    /**
     * 胎胚维度断点合并：返回与当前排产周期连续的账户键。
     *
     * <p>委托 {@link EmbryoSurplusContinuityFilter}（与成型 {@code resolveContinuousEmbryoSurplusKeys} 同源）。</p>
     *
     * @param accountKeys           同一胎胚下的账户键列表
     * @param segmentMap            账户键 → 余量段 [起始日, 断点日]（epochDay）
     * @param anchorRange           排产周期区间 [首日, 末日]（epochDay），可空
     * @param skuMaxDiscontinueDays 允许断开的自然日数
     * @return 纳入胎胚余量的账户键
     */
    static Set<String> filterContinuousAccountKeys(List<String> accountKeys,
                                                   Map<String, long[]> segmentMap,
                                                   long[] anchorRange,
                                                   int skuMaxDiscontinueDays) {
        return EmbryoSurplusContinuityFilter.filterContinuousAccountKeys(
                accountKeys, segmentMap, anchorRange, skuMaxDiscontinueDays);
    }

    /**
     * 格式化「账户键[余量段]」串，用于断点合并日志定位。
     *
     * @param accountKeys 账户键集合
     * @param segmentMap  账户键 → 余量段（epochDay）
     * @return 格式化串；空集合返回“无”
     */
    private static String formatAccountKeysWithRange(Collection<String> accountKeys,
                                                     Map<String, long[]> segmentMap) {
        if (CollectionUtils.isEmpty(accountKeys)) {
            return "无";
        }
        return accountKeys.stream()
                .map(accountKey -> {
                    long[] range = Objects.isNull(segmentMap) ? null : segmentMap.get(accountKey);
                    if (Objects.isNull(range)) {
                        return accountKey + "[无段]";
                    }
                    return accountKey + "[" + LocalDate.ofEpochDay(range[0]) + "~"
                            + LocalDate.ofEpochDay(range[1]) + "]";
                })
                .collect(Collectors.joining(", "));
    }

    /**
     * 交班收尾命中判定（与成型侧 {@code ScheduleServiceImpl#filterHandoverStoppedEndings} 三条件同源）。
     *
     * <p>命中条件：胎胚余量 &gt; 0 且<b>不超过 2 条</b> + 上一批窗口 1-3 班有已排程收尾行 + 交班不在产。
     * 余量超过 2 条不判定：成型侧按正常任务继续排，硫化侧也不强制收尾。
     * 2026-11 客户口径由「一车」改为「2 条」，上限见 {@link #HANDOVER_ENDING_REMAINDER_MAX}。</p>
     *
     * @param embryoRemainMap 胎胚余量（Σ硫化余量 − 胎胚库存）
     * @param endingEmbryoSet 上一批已安排收尾的胎胚集合
     * @param inProdEmbryoSet 交班仍在产的胎胚集合
     * @return 命中强制收尾的胎胚集合
     */
    static Set<String> resolveHandoverStoppedEndingEmbryos(Map<String, Integer> embryoRemainMap,
                                                           Set<String> endingEmbryoSet,
                                                           Set<String> inProdEmbryoSet) {
        Set<String> handoverStoppedEndingEmbryos = new LinkedHashSet<>();
        if (CollectionUtils.isEmpty(embryoRemainMap) || CollectionUtils.isEmpty(endingEmbryoSet)) {
            return handoverStoppedEndingEmbryos;
        }
        Set<String> inProdEmbryos = Objects.isNull(inProdEmbryoSet)
                ? Collections.emptySet() : inProdEmbryoSet;
        for (Map.Entry<String, Integer> entry : embryoRemainMap.entrySet()) {
            String embryoCode = entry.getKey();
            Integer remainQty = entry.getValue();
            if (StringUtils.isEmpty(embryoCode) || Objects.isNull(remainQty) || remainQty <= 0) {
                continue;
            }
            if (remainQty <= HANDOVER_ENDING_REMAINDER_MAX && endingEmbryoSet.contains(embryoCode)
                    && !inProdEmbryos.contains(embryoCode)) {
                handoverStoppedEndingEmbryos.add(embryoCode);
            }
        }
        return handoverStoppedEndingEmbryos;
    }

    /**
     * 余量路径收尾判定：主销正规 / 非主销正规 / 纯试验量试。
     *
     * <p>调用方须保证 TOTAL&lt;=0 的空正规行未计入 hasMain/hasNonMain。非主销在 monthTotal 与硫余皆
     * &lt;=0 时直接不收尾，避免仅库存把 remain 打成负数误标（如同料幽灵 S + 量试 T）；
     * 无任何正规账户（纯试验/量试）时用胎胚全量余量 − 库存 ≤0 判收尾。</p>
     *
     * @param hasMainFormal            胎胚是否有可计入的主销正规账户
     * @param hasNonMainFormal         胎胚是否有可计入的非主销正规账户
     * @param mainFormalSurplusQty     主销正规硫余合计
     * @param nonMainFormalSurplusQty  非主销正规硫余合计
     * @param nonMainFormalMonthTotal  非主销正规月计划 TOTAL 合计
     * @param embryoStock              胎胚实时库存
     * @param keepRatioPercent         SYS0304033 继续排产比例
     * @param totalEmbryoSurplusQty    胎胚全量硫余（含试验/量试；仅无正规账户时使用）
     * @return true-余量路径判收尾
     */
    static boolean resolveSurplusEndingByFormalAccounts(boolean hasMainFormal,
                                                        boolean hasNonMainFormal,
                                                        int mainFormalSurplusQty,
                                                        int nonMainFormalSurplusQty,
                                                        int nonMainFormalMonthTotal,
                                                        int embryoStock,
                                                        int keepRatioPercent,
                                                        int totalEmbryoSurplusQty) {
        if (hasMainFormal) {
            return mainFormalSurplusQty - embryoStock <= MAIN_PRODUCT_ENDING_THRESHOLD;
        }
        if (hasNonMainFormal) {
            // 双保险：无有效非主销需求且硫余亦为 0 时，不因库存负 remain 误收尾
            if (nonMainFormalMonthTotal <= 0 && nonMainFormalSurplusQty <= 0) {
                return false;
            }
            int nonMainRemainQty = nonMainFormalSurplusQty - embryoStock;
            if (nonMainRemainQty > NON_MAIN_PRODUCT_ENDING_THRESHOLD) {
                return false;
            }
            boolean keepByRatio = SmallEndingSurplusSkipRule.isKeepScheduleBySurplusRatio(
                    Math.max(0, nonMainRemainQty), nonMainFormalMonthTotal, keepRatioPercent);
            return !keepByRatio;
        }
        // 纯试验/量试：全量余量耗尽即收尾（与正规混排时不会走到此分支）
        return totalEmbryoSurplusQty - embryoStock <= MAIN_PRODUCT_ENDING_THRESHOLD;
    }

    /**
     * 胎胚收尾标识判定（优先级：交班收尾同步 &gt; 结构切换完成 &gt; 前结构已结束 &gt; 余量路径）。
     *
     * <p>余量路径由调用方算好：主销正规 ≤0；非主销正规 ≤2 且未命中 SYS0304033 keep；
     * 纯试验/量试全量余量 ≤0；与正规混排时试验账户不进正规余量桶。</p>
     *
     * @param surplusEnding         余量路径是否判收尾
     * @param handoverStoppedEnding 交班收尾同步命中
     * @param switchedStructure     结构切换完成（在机双结构）
     * @param prevStructureEnded    前结构已结束
     * @return 1-收尾；0-非收尾
     */
    static int resolveEmbryoEndingFlag(boolean surplusEnding,
                                       boolean handoverStoppedEnding, boolean switchedStructure,
                                       boolean prevStructureEnded) {
        if (handoverStoppedEnding || switchedStructure || prevStructureEnded) {
            return EMBRYO_ENDING_FLAG_YES;
        }
        return surplusEnding ? EMBRYO_ENDING_FLAG_YES : EMBRYO_ENDING_FLAG_NO;
    }

    /**
     * 兼容旧签名：余量路径 = applySurplusEnding 且 remain ≤ threshold。
     *
     * @param embryoRemainQty       比较余量
     * @param threshold             余量阈值
     * @param applySurplusEnding    是否适用余量收尾
     * @param handoverStoppedEnding 交班收尾同步命中
     * @param switchedStructure     结构切换完成
     * @param prevStructureEnded    前结构已结束
     * @return 1-收尾；0-非收尾
     */
    static int resolveEmbryoEndingFlag(int embryoRemainQty, int threshold, boolean applySurplusEnding,
                                       boolean handoverStoppedEnding, boolean switchedStructure,
                                       boolean prevStructureEnded) {
        boolean surplusEnding = applySurplusEnding && embryoRemainQty <= threshold;
        return resolveEmbryoEndingFlag(surplusEnding, handoverStoppedEnding, switchedStructure, prevStructureEnded);
    }

    /**
     * 结构切换判定结果：前结构残留胎胚（强制收尾对象）+ 切换完成后接手机台的后结构。
     */
    static class StructureSwitchDetectionResult {

        /**
         * 前结构残留胎胚编码集合（结构切换已完成，需要强制标记胎胚收尾）
         */
        private final Set<String> prevStructureEmbryoCodeSet;

        /**
         * 切换完成后接手机台的**后结构**集合（= 发生切换机台的当前在产结构）
         */
        private final Set<String> nextStructureNameSet;

        StructureSwitchDetectionResult(Set<String> prevStructureEmbryoCodeSet, Set<String> nextStructureNameSet) {
            this.prevStructureEmbryoCodeSet = prevStructureEmbryoCodeSet;
            this.nextStructureNameSet = nextStructureNameSet;
        }

        Set<String> getPrevStructureEmbryoCodeSet() {
            return prevStructureEmbryoCodeSet;
        }

        Set<String> getNextStructureNameSet() {
            return nextStructureNameSet;
        }
    }

    /**
     * 检测「结构切换完成」（与成型侧 {@code buildMachineOnlineEmbryoMap} 同源判定）。
     *
     * <p><b>判定依据</b>：MES 成型在机快照中，同一台成型机可能同时残留结构切换前后两个结构的在机行
     * （切换班次旧结构残留上报）；一台成型机同一时刻只能生产一个结构，按「UPDATE_TIME 最新行的胎胚
     * 所属结构」确定为当前结构，其余非当前结构的胎胚行即为切换前残留（前结构）——说明该机台结构切换
     * 已经完成：前结构胎胚不再成型需要被标记为胎胚收尾，而这些机台的当前结构即为<b>后结构</b>。</p>
     *
     * <p><b>查询窗口与成型侧 {@code loadOnlineInfos} 同源</b>：T 日与 T-1 日两天
     * （兜住切换发生在前一天晚些时候、旧结构行只落在 T-1 的场景，避免只取一天漏判）。
     * 当前结构无法判定的机台整体不参与（保守不标记），结构未知的胎胚行保守不标记。</p>
     *
     * @param context 排程上下文（依赖物料主数据 {@code materialInfoMap} 反查胎胚所属结构）
     * @return 判定结果（前结构胎胚集合 + 后结构集合；无数据时均为空集，不为 null）
     */
    private StructureSwitchDetectionResult detectStructureSwitch(LhScheduleContext context) {
        // 1. 查询成型在机：工厂 + 窗口 [T-1, T]，按更新时间倒序（分组后首行即该机台最新行）
        Date tDay = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        Date yesterday = LhScheduleTimeUtil.addDays(tDay, -1);
        List<CxMachineOnlineInfo> onlineInfos = cxMachineOnlineInfoMapper.selectList(
                new LambdaQueryWrapper<CxMachineOnlineInfo>()
                        .eq(CxMachineOnlineInfo::getFactoryCode, context.getFactoryCode())
                        .in(CxMachineOnlineInfo::getOnlineDate, yesterday, tDay)
                        .orderByDesc(CxMachineOnlineInfo::getUpdateTime));
        if (CollectionUtils.isEmpty(onlineInfos)) {
            log.info("成型在机双结构判定跳过, 原因: 窗口 [{} ~ {}] 无成型在机数据",
                    LhScheduleTimeUtil.formatDate(yesterday), LhScheduleTimeUtil.formatDate(tDay));
            return new StructureSwitchDetectionResult(new LinkedHashSet<>(), new LinkedHashSet<>());
        }
        // 2. 胎胚编码 → 结构名称（物料主数据反查；在机表无结构字段，MATERIAL_CODE 实际存胎胚编号）
        Map<String, String> embryoStructureMap = this.buildEmbryoStructureMap(context);
        // 3. 双结构判定（纯函数，便于单测）
        StructureSwitchDetectionResult detectionResult = detectStructureSwitch(onlineInfos, embryoStructureMap);
        log.info("成型在机双结构判定完成, 窗口: [{} ~ {}], 在机行数: {}, 前结构胎胚数: {}, 切换完成的后结构: {}",
                LhScheduleTimeUtil.formatDate(yesterday), LhScheduleTimeUtil.formatDate(tDay),
                onlineInfos.size(), detectionResult.getPrevStructureEmbryoCodeSet().size(),
                detectionResult.getNextStructureNameSet());
        return detectionResult;
    }

    /**
     * 成型在机双结构判定（纯函数）：按机台取 UPDATE_TIME 最新在机行的胎胚结构为当前结构，
     * 其余结构不同的胎胚行判为切换前残留（前结构）；确有前结构残留的机台即"结构切换已完成"，
     * 其当前结构作为<b>后结构</b>输出。
     *
     * <p><b>结构级豁免</b>：同一结构可能由多台成型机同时生产，个别机台切走并不代表该结构已经结束。
     * 因此若前结构仍是<b>任意一台机台的当前结构</b>（说明只是部分机台切走、结构继续在别的机台生产），
     * 该前结构下的胎胚不判结构切换收尾，交由余量判定兜底——口径与
     * {@link #resolvePrevStructureEndedStructures(Map, Map)} 的"前结构配置机台必须全部不在产"保持一致，
     * 避免多机台结构被单台机的残留行误判为胎胚收尾。</p>
     *
     * @param onlineInfos        成型在机行（建议已按 UPDATE_TIME 倒序，分组后保持相遇顺序）
     * @param embryoStructureMap 胎胚编码 → 结构名称
     * @return 判定结果：前结构残留胎胚编码集合 + 切换完成的后结构集合
     */
    static StructureSwitchDetectionResult detectStructureSwitch(List<CxMachineOnlineInfo> onlineInfos,
                                                                Map<String, String> embryoStructureMap) {
        Set<String> switchedEmbryoSet = new LinkedHashSet<>();
        Set<String> nextStructureNameSet = new LinkedHashSet<>();
        if (CollectionUtils.isEmpty(onlineInfos) || CollectionUtils.isEmpty(embryoStructureMap)) {
            return new StructureSwitchDetectionResult(switchedEmbryoSet, nextStructureNameSet);
        }
        // 按成型机台分组（分组保持相遇顺序：入参按更新时间倒序时，首行即该机台最新行）
        Map<String, List<CxMachineOnlineInfo>> machineRowsMap = onlineInfos.stream()
                .filter(onlineInfo -> StringUtils.isNotEmpty(onlineInfo.getCxCode()))
                .collect(Collectors.groupingBy(CxMachineOnlineInfo::getCxCode));

        // 第一遍：逐机台取当前结构（UPDATE_TIME 最新行的胎胚所属结构），并汇总"仍有机台在产"的结构集合。
        // 该集合是结构级豁免的依据：结构仍在其它机台生产时，本机台的残留行不能作为"结构已结束"的证据。
        Map<String, String> machineCurrentStructureMap = new LinkedHashMap<>();
        Set<String> stillProducingStructureSet = new LinkedHashSet<>();
        for (Map.Entry<String, List<CxMachineOnlineInfo>> machineEntry : machineRowsMap.entrySet()) {
            String currentStructure = resolveMachineCurrentStructure(machineEntry.getValue(), embryoStructureMap);
            if (StringUtils.isEmpty(currentStructure)) {
                // 最新行结构无法判定 → 该机台整体不参与，保守不标记
                continue;
            }
            machineCurrentStructureMap.put(machineEntry.getKey(), currentStructure);
            stillProducingStructureSet.add(currentStructure);
        }

        // 第二遍：逐机台比对"当前结构"与残留行，判定切换前残留胎胚
        for (Map.Entry<String, String> machineEntry : machineCurrentStructureMap.entrySet()) {
            String machineCode = machineEntry.getKey();
            String currentStructure = machineEntry.getValue();
            List<CxMachineOnlineInfo> machineRows = machineRowsMap.get(machineCode);
            // 非当前结构的胎胚行为切换前残留；结构未知的行保守不标记
            Set<String> prevStructureEmbryos = machineRows.stream()
                    .map(CxMachineOnlineInfo::getMaterialCode)
                    .filter(StringUtils::isNotEmpty)
                    .filter(embryoCode -> StringUtils.isNotEmpty(embryoStructureMap.get(embryoCode))
                            && !embryoStructureMap.get(embryoCode).equals(currentStructure))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (prevStructureEmbryos.isEmpty()) {
                // 该机台在窗口内只有单一结构 → 未发生切换，不记前结构胎胚也不记后结构
                continue;
            }
            // 确有切换的机台才把当前结构记为「切换完成的后结构」（与豁免无关：机台本身确实已接新结构）
            nextStructureNameSet.add(currentStructure);

            // 结构级豁免：前结构仍有机台在产 → 其余机台只是部分切走，胎胚不判结构切换收尾
            Set<String> stillProducingPrevStructureEmbryos = prevStructureEmbryos.stream()
                    .filter(embryoCode -> stillProducingStructureSet.contains(embryoStructureMap.get(embryoCode)))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!stillProducingPrevStructureEmbryos.isEmpty()) {
                log.info("成型在机双结构判定豁免(前结构仍有机台在产), 机台={}, 当前结构={}, 豁免胎胚={}",
                        machineCode, currentStructure, stillProducingPrevStructureEmbryos);
                prevStructureEmbryos.removeAll(stillProducingPrevStructureEmbryos);
            }
            switchedEmbryoSet.addAll(prevStructureEmbryos);
        }
        return new StructureSwitchDetectionResult(switchedEmbryoSet, nextStructureNameSet);
    }

    /**
     * 取单台成型机的当前结构：UPDATE_TIME 最新在机行对应胎胚所属结构。
     *
     * @param machineRows        该机台的在机行（顺序无关，内部按更新时间取最新）
     * @param embryoStructureMap 胎胚编码 → 结构名称
     * @return 当前结构名称；无可用行或结构无法判定时返回 null
     */
    private static String resolveMachineCurrentStructure(List<CxMachineOnlineInfo> machineRows,
                                                         Map<String, String> embryoStructureMap) {
        CxMachineOnlineInfo latestRow = machineRows.stream()
                .filter(row -> Objects.nonNull(row.getUpdateTime()))
                .max(Comparator.comparing(CxMachineOnlineInfo::getUpdateTime))
                .orElse(null);
        if (Objects.isNull(latestRow)) {
            return null;
        }
        return embryoStructureMap.get(latestRow.getMaterialCode());
    }

    /**
     * 构建胎胚编码 → 结构名称映射（物料主数据反查，供成型在机双结构判定使用）。
     *
     * @param context 排程上下文（物料主数据 {@code materialInfoMap}，key=物料编码）
     * @return 胎胚编码 → 结构名称
     */
    private Map<String, String> buildEmbryoStructureMap(LhScheduleContext context) {
        Map<String, String> embryoStructureMap = new HashMap<>();
        if (CollectionUtils.isEmpty(context.getMaterialInfoMap())) {
            return embryoStructureMap;
        }
        for (MdmMaterialInfo materialInfo : context.getMaterialInfoMap().values()) {
            if (Objects.nonNull(materialInfo)
                    && StringUtils.isNotEmpty(materialInfo.getEmbryoCode())
                    && StringUtils.isNotEmpty(materialInfo.getStructureName())) {
                embryoStructureMap.putIfAbsent(materialInfo.getEmbryoCode(), materialInfo.getStructureName());
            }
        }
        return embryoStructureMap;
    }

    /**
     * 检测「前结构已结束」：MES 6 点交班在机标识（{@code HANDOVER_ONLINE='1'}）给出各机台当前在产结构，
     * 结合 {@code T_MP_STRUCTURE_ALLOCATION} 的机台结构配置时间线，定位当前结构之前最近的异结构段；
     * 该前结构在其全部配置机台上均已不再在产时判定为已结束，其下胎胚需要强制收尾。
     *
     * <p>与「在机双结构」判定互补：双结构判定要求 [T-1, T] 的在机快照同时存在前后两个结构，
     * 结构切换发生在更早的班次后该条件即失效；本判定以交班在产结构为事实锚点、配置时间线为推导线，
     * 跨天、跨月仍可判定。</p>
     *
     * <p>数据要求与兜底：</p>
     * <ul>
     *   <li>交班在机标识由 MES 6 点版本同步时置 '1'（成型侧 {@code CxMachineOnlineInfoServiceImpl#resolveHandoverOnline}），
     *       窗口内无该标识时本判定整体跳过，保持原有「在机双结构 + 余量」口径，不改变既有结果；</li>
     *   <li>同一机台交班在机存在多个结构（MES 残留）→ 该机台跳过并告警，宁可漏标不误杀；</li>
     *   <li>结构配置时间线缺失（当月/上月无配置或排产版本为空）→ 对应机台判不出前结构，跳过；</li>
     *   <li>前结构仍有配置机台无交班在机数据（停机/未上报）→ 无法确认已切走，本次不标；</li>
     *   <li>候选前结构若属于本批成型 LH_TIME 后结构（{@code structureEarliestLhTimeMap}）→ 不得判结束
     *       （跨月同名再入：历史段已切走不等于当前批次正在开产的后结构已结束）。</li>
     * </ul>
     *
     * @param context 排程上下文
     * @return 前结构已结束判定结果（已结束的前结构 + 需强制收尾的胎胚）；无法判定时返回空结果
     */
    private PrevStructureEndedResult detectPrevStructureEndedStructures(LhScheduleContext context) {
        Set<String> emptySet = new LinkedHashSet<>();
        PrevStructureEndedResult emptyResult = new PrevStructureEndedResult(emptySet, emptySet);
        if (Objects.isNull(context.getScheduleDate()) || StringUtils.isEmpty(context.getFactoryCode())) {
            log.warn("前结构已结束判定跳过, 原因: 排程日期或工厂编号为空");
            return emptyResult;
        }
        // 1. 读取交班在机快照（HANDOVER_ONLINE='1'）：T 日与 T-1 日一起查，取最近一个有标识的日期
        Date tDay = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        Date yesterday = LhScheduleTimeUtil.addDays(tDay, -1);
        List<CxMachineOnlineInfo> onlineInfos = cxMachineOnlineInfoMapper.selectList(
                new LambdaQueryWrapper<CxMachineOnlineInfo>()
                        .eq(CxMachineOnlineInfo::getFactoryCode, context.getFactoryCode())
                        .in(CxMachineOnlineInfo::getOnlineDate, yesterday, tDay)
                        .eq(CxMachineOnlineInfo::getHandoverOnline, HANDOVER_ONLINE_FLAG_ON)
                        .orderByDesc(CxMachineOnlineInfo::getUpdateTime));
        if (CollectionUtils.isEmpty(onlineInfos)) {
            log.warn("前结构已结束判定跳过, 原因: [{} ~ {}] 无交班在机标识(HANDOVER_ONLINE=1)数据",
                    LhScheduleTimeUtil.formatDate(yesterday), LhScheduleTimeUtil.formatDate(tDay));
            return emptyResult;
        }
        Date latestOnlineDate = onlineInfos.stream()
                .map(CxMachineOnlineInfo::getOnlineDate)
                .filter(Objects::nonNull)
                .max(Date::compareTo)
                .orElse(null);
        List<CxMachineOnlineInfo> latestOnlineInfos = onlineInfos.stream()
                .filter(info -> Objects.nonNull(info.getOnlineDate()) && info.getOnlineDate().equals(latestOnlineDate))
                .collect(Collectors.toList());
        // 2. 交班在机 -> 机台当前在产结构（物料主数据反查胎胚所属结构）
        Map<String, String> embryoStructureMap = this.buildEmbryoStructureMap(context);
        Map<String, Set<String>> machineStructureSetMap = new LinkedHashMap<>();
        for (CxMachineOnlineInfo onlineInfo : latestOnlineInfos) {
            if (StringUtils.isEmpty(onlineInfo.getCxCode()) || StringUtils.isEmpty(onlineInfo.getMaterialCode())) {
                continue;
            }
            String structureName = embryoStructureMap.get(onlineInfo.getMaterialCode());
            if (StringUtils.isEmpty(structureName)) {
                continue;
            }
            machineStructureSetMap.computeIfAbsent(onlineInfo.getCxCode(), key -> new LinkedHashSet<>())
                    .add(structureName);
        }
        Map<String, String> machineCurrentStructureMap = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : machineStructureSetMap.entrySet()) {
            if (entry.getValue().size() > 1) {
                log.warn("前结构已结束判定跳过机台, 原因: 交班在机同时存在多个结构, 机台={}, 结构={}",
                        entry.getKey(), entry.getValue());
                continue;
            }
            machineCurrentStructureMap.put(entry.getKey(), entry.getValue().iterator().next());
        }
        if (machineCurrentStructureMap.isEmpty()) {
            log.warn("前结构已结束判定跳过, 原因: 交班在机无法定位当前在产结构, 在机行数={}", latestOnlineInfos.size());
            return emptyResult;
        }
        // 3. 加载机台结构配置时间线（月度配置 + 逐月排产版本，最多回溯 PREV_STRUCTURE_MONTH_LOOKBACK 个月）
        Map<String, List<StructureSegment>> machineTimelineMap = this.loadMachineStructureTimeline(context);
        if (CollectionUtils.isEmpty(machineTimelineMap)) {
            log.warn("前结构已结束判定跳过, 原因: 结构配置时间线为空, 交班在机机台数={}",
                    machineCurrentStructureMap.size());
            return emptyResult;
        }
        // 4. 纯函数判定：机台当前结构 -> 前结构 -> 排除本批 LH_TIME 后结构 -> 结构级收敛
        Set<String> activeLhTimeNextStructures = CollectionUtils.isEmpty(context.getStructureEarliestLhTimeMap())
                ? Collections.emptySet()
                : context.getStructureEarliestLhTimeMap().keySet();
        Set<String> endedStructureSet = resolvePrevStructureEndedStructures(
                machineCurrentStructureMap, machineTimelineMap, activeLhTimeNextStructures);
        // 5. 前结构下的胎胚 = 强制收尾对象
        Set<String> endedEmbryoCodeSet = embryoStructureMap.entrySet().stream()
                .filter(entry -> endedStructureSet.contains(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        // 6. 判定明细日志：每台机的「当前结构 -> 前结构」，便于现场核对配置时间线取值
        String machineDetail = machineCurrentStructureMap.entrySet().stream()
                .map(entry -> {
                    List<StructureSegment> segments = machineTimelineMap.getOrDefault(
                            entry.getKey(), Collections.emptyList());
                    int currentIndex = indexOfStructure(segments, entry.getValue());
                    String prevStructure = currentIndex > 0
                            ? segments.get(currentIndex - 1).getStructureName() : "-";
                    return entry.getKey() + ": " + entry.getValue() + " -> " + prevStructure;
                })
                .collect(Collectors.joining(", "));
        log.info("前结构已结束判定完成, 交班在机日期={}, 在机行数={}, 可判定机台数={}, 机台明细=[{}], 前结构集合={}, 命中胎胚数={}",
                LhScheduleTimeUtil.formatDate(latestOnlineDate), latestOnlineInfos.size(),
                machineCurrentStructureMap.size(), machineDetail, endedStructureSet, endedEmbryoCodeSet.size());
        return new PrevStructureEndedResult(endedStructureSet, endedEmbryoCodeSet);
    }

    /**
     * 加载机台结构配置时间线（月度配置 + 逐月排产版本，最多回溯 {@link #PREV_STRUCTURE_MONTH_LOOKBACK} 个月）。
     *
     * <p>跨月要点：</p>
     * <ul>
     *   <li>月初的「前结构」通常在上月配置中，因此从排程日所在月往前逐月加载；</li>
     *   <li>同一结构跨月连续出现（如上月段 + 当月段）时合并为一段，避免把同一结构当成自己的前结构；</li>
     *   <li>某月排产版本为空 → 该月跳过并告警（不因缺月整体失败，缺失月份的机台判不出前结构）；</li>
     *   <li>段起点用「年*10000 + 月*100 + 开始日」复合键排序，跨年/跨月先后顺序天然正确。</li>
     * </ul>
     *
     * @param context 排程上下文
     * @return 机台 -> 结构段列表（按段起点升序、同结构相邻段已合并）；无配置时返回空 Map
     */
    private Map<String, List<StructureSegment>> loadMachineStructureTimeline(LhScheduleContext context) {
        Map<String, List<StructureSegment>> machineSegmentMap = new LinkedHashMap<>();
        LocalDate scheduleLocalDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        YearMonth startYearMonth = YearMonth.from(scheduleLocalDate);
        for (int i = 0; i < PREV_STRUCTURE_MONTH_LOOKBACK; i++) {
            YearMonth yearMonth = startYearMonth.minusMonths(i);
            String productionVersion = this.resolveProductionVersion(
                    context, yearMonth.getYear(), yearMonth.getMonthValue());
            if (StringUtils.isEmpty(productionVersion)) {
                log.warn("前结构时间线月份跳过, 原因: 排产版本为空, 月份={}", yearMonth);
                continue;
            }
            List<MpStructureAllocation> allocationList = lhMpStructureAllocationMapper.selectList(
                    new LambdaQueryWrapper<MpStructureAllocation>()
                            .select(MpStructureAllocation::getStructureName,
                                    MpStructureAllocation::getCxMachineCode,
                                    MpStructureAllocation::getBeginDay)
                            .eq(MpStructureAllocation::getFactoryCode, context.getFactoryCode())
                            .eq(MpStructureAllocation::getYear, yearMonth.getYear())
                            .eq(MpStructureAllocation::getMonth, yearMonth.getMonthValue())
                            .eq(MpStructureAllocation::getProductionVersion, productionVersion)
                            .eq(MpStructureAllocation::getPlanType, STRUCTURE_ALLOCATION_NORMAL_PLAN_TYPE));
            for (MpStructureAllocation allocation : allocationList) {
                if (StringUtils.isEmpty(allocation.getCxMachineCode())
                        || StringUtils.isEmpty(allocation.getStructureName())
                        || Objects.isNull(allocation.getBeginDay())) {
                    continue;
                }
                int beginComposite = yearMonth.getYear() * 10000 + yearMonth.getMonthValue() * 100
                        + allocation.getBeginDay();
                machineSegmentMap.computeIfAbsent(allocation.getCxMachineCode(), key -> new ArrayList<>())
                        .add(new StructureSegment(allocation.getStructureName(), beginComposite));
            }
        }
        // 排序 + 同结构相邻段合并（跨月连续段合并，保留最早起点）
        Map<String, List<StructureSegment>> mergedTimelineMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<StructureSegment>> entry : machineSegmentMap.entrySet()) {
            List<StructureSegment> sortedSegments = entry.getValue().stream()
                    .sorted(Comparator.comparingInt(StructureSegment::getBeginComposite))
                    .collect(Collectors.toList());
            List<StructureSegment> mergedSegments = new ArrayList<>();
            for (StructureSegment segment : sortedSegments) {
                if (!mergedSegments.isEmpty()
                        && mergedSegments.get(mergedSegments.size() - 1).getStructureName()
                        .equals(segment.getStructureName())) {
                    continue;
                }
                mergedSegments.add(segment);
            }
            mergedTimelineMap.put(entry.getKey(), mergedSegments);
        }
        return mergedTimelineMap;
    }

    /**
     * 前结构判定纯函数（便于单测）：机台当前在产结构 + 机台结构时间线 -> 已结束的前结构集合。
     *
     * <p>规则：</p>
     * <ul>
     *   <li>在机台时间线上定位当前结构（精确匹配优先，前缀互匹配兜底），取它起点之前最近的异结构段为前结构；</li>
     *   <li>当前结构是时间线第一段（无前段）→ 该机台无候选；</li>
     *   <li>候选前结构若属于本批成型 LH_TIME 后结构 → 不得判结束（跨月同名再入，正在开产）；</li>
     *   <li>结构级收敛：前结构的全部配置机台都必须有交班在机数据、且都不在产该前结构，才判定已结束
     *       （多机台同结构时防止某台已切走、另一台仍在产被误杀）。</li>
     * </ul>
     *
     * @param machineCurrentStructureMap 机台 -> 当前在产结构（来自交班在机标识）
     * @param machineTimelineMap         机台 -> 结构时间线
     * @return 已结束的前结构名称集合
     */
    static Set<String> resolvePrevStructureEndedStructures(
            Map<String, String> machineCurrentStructureMap,
            Map<String, List<StructureSegment>> machineTimelineMap) {
        return resolvePrevStructureEndedStructures(
                machineCurrentStructureMap, machineTimelineMap, Collections.emptySet());
    }

    /**
     * 前结构判定纯函数（含本批 LH_TIME 后结构排除）。
     *
     * @param machineCurrentStructureMap 机台 -> 当前在产结构（来自交班在机标识）
     * @param machineTimelineMap         机台 -> 结构时间线
     * @param activeLhTimeNextStructures 本批成型 LH_TIME 后结构名称集合；可空
     * @return 已结束的前结构名称集合
     */
    static Set<String> resolvePrevStructureEndedStructures(
            Map<String, String> machineCurrentStructureMap,
            Map<String, List<StructureSegment>> machineTimelineMap,
            Set<String> activeLhTimeNextStructures) {
        Set<String> endedStructureSet = new LinkedHashSet<>();
        if (CollectionUtils.isEmpty(machineCurrentStructureMap) || CollectionUtils.isEmpty(machineTimelineMap)) {
            return endedStructureSet;
        }
        Set<String> lhTimeNextStructures = CollectionUtils.isEmpty(activeLhTimeNextStructures)
                ? Collections.emptySet() : activeLhTimeNextStructures;
        // 结构 -> 配置机台集合（结构级收敛用）
        Map<String, Set<String>> structureMachineMap = new LinkedHashMap<>();
        for (Map.Entry<String, List<StructureSegment>> entry : machineTimelineMap.entrySet()) {
            for (StructureSegment segment : entry.getValue()) {
                structureMachineMap.computeIfAbsent(segment.getStructureName(), key -> new LinkedHashSet<>())
                        .add(entry.getKey());
            }
        }
        // 机台 -> 前结构候选
        Set<String> prevStructureCandidateSet = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : machineCurrentStructureMap.entrySet()) {
            List<StructureSegment> segments = machineTimelineMap.get(entry.getKey());
            int currentIndex = indexOfStructure(segments, entry.getValue());
            if (currentIndex <= 0) {
                continue;
            }
            String prevStructure = segments.get(currentIndex - 1).getStructureName();
            if (StringUtils.isNotEmpty(prevStructure) && !prevStructure.equals(entry.getValue())) {
                prevStructureCandidateSet.add(prevStructure);
            }
        }
        // 结构级收敛：前结构的配置机台必须全部有交班在机数据且都不在产该结构
        for (String prevStructure : prevStructureCandidateSet) {
            // 本批 LH_TIME 后结构正在开产：跨月时间线历史切走不能当成全局已结束
            if (lhTimeNextStructures.contains(prevStructure)) {
                log.info("前结构已结束跳过(本批LH_TIME后结构), 结构={}", prevStructure);
                continue;
            }
            Set<String> configuredMachines = structureMachineMap.get(prevStructure);
            if (CollectionUtils.isEmpty(configuredMachines)) {
                continue;
            }
            // 无交班在机数据的配置机台：停机或未上报，无法确认已切走 → 保守不标并告警
            Set<String> unknownMachines = configuredMachines.stream()
                    .filter(machineCode -> !machineCurrentStructureMap.containsKey(machineCode))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!unknownMachines.isEmpty()) {
                log.warn("前结构已结束判定跳过结构, 原因: 前结构配置机台无交班在机数据, 结构={}, 机台={}",
                        prevStructure, unknownMachines);
                continue;
            }
            // 仍有配置机台在产该结构：说明前结构只是部分机台切走 → 不判结束
            Set<String> stillProducingMachines = configuredMachines.stream()
                    .filter(machineCode -> prevStructure.equals(machineCurrentStructureMap.get(machineCode)))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!stillProducingMachines.isEmpty()) {
                log.info("前结构已结束判定跳过结构, 原因: 仍有配置机台在产该结构, 结构={}, 机台={}",
                        prevStructure, stillProducingMachines);
                continue;
            }
            endedStructureSet.add(prevStructure);
        }
        return endedStructureSet;
    }

    /**
     * 在机台结构时间线上定位当前结构所在段（精确匹配优先，前缀互匹配兜底）。
     *
     * @param segments         结构时间线（按段起点升序）
     * @param currentStructure 当前在产结构
     * @return 段索引（同一结构多次出现时取最后一次）；定位不到返回 -1
     */
    private static int indexOfStructure(List<StructureSegment> segments, String currentStructure) {
        if (CollectionUtils.isEmpty(segments) || StringUtils.isEmpty(currentStructure)) {
            return -1;
        }
        for (int i = segments.size() - 1; i >= 0; i--) {
            if (currentStructure.equals(segments.get(i).getStructureName())) {
                return i;
            }
        }
        // 前缀互匹配兜底：配置结构名可能带花纹后缀（如 275/70R22.5 与 275/70R22.5-12PR708F）
        for (int i = segments.size() - 1; i >= 0; i--) {
            String segmentStructure = segments.get(i).getStructureName();
            if (StringUtils.isNotEmpty(segmentStructure)
                    && (segmentStructure.startsWith(currentStructure)
                    || currentStructure.startsWith(segmentStructure))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 机台结构配置段（结构配置时间线元素）。
     */
    static class StructureSegment {

        /**
         * 结构名称（T_MP_STRUCTURE_ALLOCATION.STRUCTURE_NAME）
         */
        private final String structureName;

        /**
         * 段起点复合键：年*10000 + 月*100 + BEGIN_DAY，跨年跨月可直接比较先后
         */
        private final int beginComposite;

        StructureSegment(String structureName, int beginComposite) {
            this.structureName = structureName;
            this.beginComposite = beginComposite;
        }

        String getStructureName() {
            return structureName;
        }

        int getBeginComposite() {
            return beginComposite;
        }
    }

    /**
     * 前结构已结束判定结果：已结束的前结构 + 这些结构下需强制收尾的胎胚。
     */
    static class PrevStructureEndedResult {

        /**
         * 已结束的前结构名称集合
         */
        private final Set<String> endedStructureSet;

        /**
         * 已结束前结构下的胎胚编码集合（强制收尾对象）
         */
        private final Set<String> endedEmbryoCodeSet;

        PrevStructureEndedResult(Set<String> endedStructureSet, Set<String> endedEmbryoCodeSet) {
            this.endedStructureSet = endedStructureSet;
            this.endedEmbryoCodeSet = endedEmbryoCodeSet;
        }

        Set<String> getEndedStructureSet() {
            return endedStructureSet;
        }

        Set<String> getEndedEmbryoCodeSet() {
            return endedEmbryoCodeSet;
        }
    }


    /**
     * 加载特殊物料清单，并按当前月计划范围构建分类Map。
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadSpecialMaterialBom(LhScheduleContext context, String factoryCode) {
        Set<String> materialCodeSet = resolveMonthPlanMaterialCodeSet(context);
        Set<String> structureNameSet = resolveMonthPlanStructureNameSet(context);
        List<LhSpecialMaterialBom> specialMaterialBomList = new ArrayList<>();
        Map<String, Set<String>> categoryByMaterialCode = new HashMap<>(Math.max(16, materialCodeSet.size()));
        Map<String, Set<String>> categoryByStructureName = new HashMap<>(Math.max(16, structureNameSet.size()));
        if (CollectionUtils.isEmpty(materialCodeSet) && CollectionUtils.isEmpty(structureNameSet)) {
            attachSpecialMaterialConfig(context, specialMaterialBomList,
                    categoryByMaterialCode, categoryByStructureName);
            return;
        }

        LambdaQueryWrapper<LhSpecialMaterialBom> wrapper = new LambdaQueryWrapper<LhSpecialMaterialBom>()
                .eq(LhSpecialMaterialBom::getFactoryCode, factoryCode)
                .eq(LhSpecialMaterialBom::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                .orderByAsc(LhSpecialMaterialBom::getId);
        wrapper.and(condition -> {
            boolean hasMaterialCode = !CollectionUtils.isEmpty(materialCodeSet);
            boolean hasStructureName = !CollectionUtils.isEmpty(structureNameSet);
            if (hasMaterialCode) {
                condition.in(LhSpecialMaterialBom::getMaterialCode, materialCodeSet);
            }
            if (hasMaterialCode && hasStructureName) {
                condition.or();
            }
            if (hasStructureName) {
                condition.in(LhSpecialMaterialBom::getStructureName, structureNameSet);
            }
        });
        List<LhSpecialMaterialBom> queryList = lhSpecialMaterialBomEntityMapper.selectList(wrapper);
        if (!CollectionUtils.isEmpty(queryList)) {
            specialMaterialBomList.addAll(queryList);
            for (LhSpecialMaterialBom bom : queryList) {
                buildSpecialMaterialCategoryMap(bom, materialCodeSet, structureNameSet,
                        categoryByMaterialCode, categoryByStructureName);
            }
        }
        attachSpecialMaterialConfig(context, specialMaterialBomList,
                categoryByMaterialCode, categoryByStructureName);
    }

    /**
     * 解析月计划涉及的物料编码集合。
     *
     * @param context 排程上下文
     * @return 物料编码集合
     */
    private Set<String> resolveMonthPlanMaterialCodeSet(LhScheduleContext context) {
        return context.getMonthPlanList().stream()
                .map(FactoryMonthPlanProductionFinalResult::getMaterialCode)
                .map(this::normalizeText)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toSet());
    }

    /**
     * 解析月计划涉及的结构名称集合。
     *
     * @param context 排程上下文
     * @return 结构名称集合
     */
    private Set<String> resolveMonthPlanStructureNameSet(LhScheduleContext context) {
        return context.getMonthPlanList().stream()
                .map(FactoryMonthPlanProductionFinalResult::getStructureName)
                .map(this::normalizeText)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toSet());
    }

    /**
     * 构建特殊物料分类Map。
     *
     * @param bom                     特殊物料清单配置
     * @param materialCodeSet         当前月计划物料编码集合
     * @param structureNameSet        当前月计划结构名称集合
     * @param categoryByMaterialCode  物料编码分类Map
     * @param categoryByStructureName 结构名称分类Map
     */
    private void buildSpecialMaterialCategoryMap(LhSpecialMaterialBom bom,
                                                 Set<String> materialCodeSet,
                                                 Set<String> structureNameSet,
                                                 Map<String, Set<String>> categoryByMaterialCode,
                                                 Map<String, Set<String>> categoryByStructureName) {
        if (Objects.isNull(bom) || !LhSpecialMaterialCategoryEnum.isValid(bom.getCategory())) {
            return;
        }
        String materialCode = normalizeText(bom.getMaterialCode());
        String structureName = normalizeText(bom.getStructureName());
        // 物料编码配置优先进入物料维度Map。
        if (StringUtils.isNotEmpty(materialCode) && materialCodeSet.contains(materialCode)) {
            categoryByMaterialCode.computeIfAbsent(materialCode, key -> new LinkedHashSet<String>(4))
                    .add(bom.getCategory());
            return;
        }
        // 结构名称只处理未维护物料编码的配置。
        if (StringUtils.isEmpty(materialCode)
                && StringUtils.isNotEmpty(structureName)
                && structureNameSet.contains(structureName)) {
            categoryByStructureName.computeIfAbsent(structureName, key -> new LinkedHashSet<String>(4))
                    .add(bom.getCategory());
        }
    }

    /**
     * 写入特殊物料配置到排程上下文。
     *
     * @param context                 排程上下文
     * @param specialMaterialBomList  特殊物料配置列表
     * @param categoryByMaterialCode  物料编码分类Map
     * @param categoryByStructureName 结构名称分类Map
     */
    private void attachSpecialMaterialConfig(LhScheduleContext context,
                                             List<LhSpecialMaterialBom> specialMaterialBomList,
                                             Map<String, Set<String>> categoryByMaterialCode,
                                             Map<String, Set<String>> categoryByStructureName) {
        context.setSpecialMaterialBomList(specialMaterialBomList);
        context.setSpecialMaterialCategoryByMaterialCode(categoryByMaterialCode);
        context.setSpecialMaterialCategoryByStructureName(categoryByStructureName);
        log.info("特殊物料清单加载完成, 配置数: {}, 物料编码Map数: {}, 结构名称Map数: {}",
                specialMaterialBomList.size(), categoryByMaterialCode.size(), categoryByStructureName.size());
    }

    /**
     * 清洗配置匹配文本。
     *
     * @param value 原始值
     * @return 清洗后文本
     */
    private String normalizeText(String value) {
        if (StringUtils.isEmpty(value)) {
            return null;
        }
        String trimValue = value.trim();
        return StringUtils.isEmpty(trimValue) ? null : trimValue;
    }

    /**
     * 加载SKU日硫化产能，按物料编码建立Map
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadSkuLhCapacity(LhScheduleContext context, String factoryCode) {
        List<MdmSkuLhCapacity> skuCapacityList = skuLhCapacityMapper.selectList(
                new LambdaQueryWrapper<MdmSkuLhCapacity>()
                        .eq(MdmSkuLhCapacity::getFactoryCode, factoryCode)
                        .eq(MdmSkuLhCapacity::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, MdmSkuLhCapacity> skuLhCapacityMap = new HashMap<>(64);
        if (skuCapacityList != null) {
            for (MdmSkuLhCapacity capacity : skuCapacityList) {
                if (capacity.getMaterialCode() != null) {
                    skuLhCapacityMap.put(capacity.getMaterialCode(), capacity);
                }
            }
        }
        context.setSkuLhCapacityMap(skuLhCapacityMap);
        log.debug("SKU日硫化产能加载完成, 数量: {}", skuLhCapacityMap.size());
    }


    /**
     * 加载设备停机计划。
     * <p>05按来源计划日期加载，06按与窗口相交加载，均不排除已回填记录；05平移至配置时刻，06保留原始时间。
     * 干冰/喷砂清洗同样按计划日期单独加载、不排除已回填记录。保证上一轮回填过排程日期但计划日期仍与本次窗口相交/落在窗口内的
     * 维修、清洗计划能重新纳入。</p>
     * <p>09盘点按传入的普通停机窗口取交集加载，覆盖窗口前已开始且尚未结束的盘点；
     * 保留原始起止时间，交由公共产能算法扣减，不触发切换或预热。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param startDate   普通停机覆盖起点，含T-1前置窗口
     * @param endDate     普通停机覆盖终点，盘点查询不包含该时刻
     */
    private void loadDevicePlanShut(LhScheduleContext context, String factoryCode, Date startDate, Date endDate) {
        // 干冰/喷砂、计划性维修由下方专用查询按计划日期单独加载。
        Date cleaningCandidateStartDate = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        // 05保留来源日期口径；06必须覆盖窗口前已开始且尚未结束的故障，避免续作在故障中满产。
        List<MdmDevicePlanShut> normalStopPlanList = devicePlanShutMapper.selectList(
                new LambdaQueryWrapper<MdmDevicePlanShut>()
                        .eq(MdmDevicePlanShut::getFactoryCode, factoryCode)
                        .and(stopWrapper -> stopWrapper
                                .and(repairWrapper -> repairWrapper
                                        .eq(MdmDevicePlanShut::getMachineStopType,
                                                MachineStopTypeEnum.PLANNED_REPAIR.getCode())
                                        .ge(!LhPrecisionDatePolicy.isEnabled(context), MdmDevicePlanShut::getBeginDate, cleaningCandidateStartDate)
                                        .gt(LhPrecisionDatePolicy.isEnabled(context), MdmDevicePlanShut::getEndDate,
                                                LhScheduleTimeUtil.addDays(cleaningCandidateStartDate, -1)))
                                .or(faultWrapper -> faultWrapper
                                        .eq(MdmDevicePlanShut::getMachineStopType,
                                                MachineStopTypeEnum.TEMPORARY_FAULT.getCode())
                                        .gt(MdmDevicePlanShut::getEndDate, cleaningCandidateStartDate))
                                // 盘点独立使用T-1覆盖起点，不能沿用维修/清洗的T日开始日期门槛。
                                .or(inventoryWrapper -> inventoryWrapper
                                        .eq(MdmDevicePlanShut::getMachineStopType,
                                                MachineStopTypeEnum.TAKE_STOCK.getCode())
                                        .lt(MdmDevicePlanShut::getBeginDate, endDate)
                                        .gt(MdmDevicePlanShut::getEndDate, startDate)))
                        .le(MdmDevicePlanShut::getBeginDate, endDate));
        // 清洗候选按 T 日及之后的计划开始日期单独加载，不排除已回填排程日期的记录：
        // 清洗按计划日期重排，上一轮回填过排程日期但计划日期仍落在本次窗口内的清洗计划需重新纳入。
        // 注意：本方法入参 startDate 是普通停机使用的 T-1 覆盖起点，清洗候选必须回到 T 日口径。
        List<MdmDevicePlanShut> futureCleaningPlanList = devicePlanShutMapper.selectList(
                new LambdaQueryWrapper<MdmDevicePlanShut>()
                        .eq(MdmDevicePlanShut::getFactoryCode, factoryCode)
                        .ge(MdmDevicePlanShut::getBeginDate, cleaningCandidateStartDate)
                        .in(MdmDevicePlanShut::getMachineStopType, resolveCleaningStopTypeList())
                        .le(MdmDevicePlanShut::getBeginDate, endDate));
        // 保留本次已加载的原始清洗候选快照。后续清洗排程会从普通停机列表剥离 07/08 数据，
        // 续作降模仍需按“已加载且计划开始时间不早于 T 日”的业务口径判断机台是否有清洗计划。
        context.setLoadedCleaningPlanShutList(CollectionUtils.isEmpty(futureCleaningPlanList)
                ? new ArrayList<MdmDevicePlanShut>(0)
                : new ArrayList<MdmDevicePlanShut>(futureCleaningPlanList));
        List<MdmDevicePlanShut> devicePlanShutList = mergeDevicePlanShutList(
                normalStopPlanList, futureCleaningPlanList);
        // 05转换为实际维修时间，06独立登记，其他业务不读取故障窗口。
        context.setDevicePlanShutList(deviceStopPlanScheduleService.prepareStopPlans(context, devicePlanShutList));
        log.debug("设备停机计划加载完成（维修/清洗按计划日期保留重排）, 数量: {}", context.getDevicePlanShutList().size());
    }

    /**
     * 解析设备停机计划中的清洗停机类型集合。
     *
     * @return 干冰清洗、喷砂清洗停机类型
     */
    private List<String> resolveCleaningStopTypeList() {
        List<String> cleaningStopTypeList = new ArrayList<>(2);
        cleaningStopTypeList.add(MachineStopTypeEnum.DRY_ICE_CLEANING.getCode());
        cleaningStopTypeList.add(MachineStopTypeEnum.SANDBLASTING_CLEANING.getCode());
        return cleaningStopTypeList;
    }

    /**
     * 合并普通停机和未来清洗候选，避免窗口内清洗记录被重复加入上下文。
     *
     * @param normalDevicePlanShutList 普通窗口停机计划
     * @param futureCleaningPlanList   T 日及之后的清洗候选
     * @return 去重后的设备停机计划
     */
    private List<MdmDevicePlanShut> mergeDevicePlanShutList(List<MdmDevicePlanShut> normalDevicePlanShutList,
                                                            List<MdmDevicePlanShut> futureCleaningPlanList) {
        int normalSize = CollectionUtils.isEmpty(normalDevicePlanShutList) ? 0 : normalDevicePlanShutList.size();
        int cleaningSize = CollectionUtils.isEmpty(futureCleaningPlanList) ? 0 : futureCleaningPlanList.size();
        Map<String, MdmDevicePlanShut> mergedPlanMap = new LinkedHashMap<>(Math.max(16, normalSize + cleaningSize));
        appendDevicePlanShut(mergedPlanMap, normalDevicePlanShutList);
        appendDevicePlanShut(mergedPlanMap, futureCleaningPlanList);
        return new ArrayList<>(mergedPlanMap.values());
    }

    /**
     * 将设备停机计划按业务关键字段追加到去重 Map。
     *
     * @param mergedPlanMap      已合并的停机计划 Map
     * @param devicePlanShutList 待追加停机计划
     */
    private void appendDevicePlanShut(Map<String, MdmDevicePlanShut> mergedPlanMap,
                                      List<MdmDevicePlanShut> devicePlanShutList) {
        if (CollectionUtils.isEmpty(devicePlanShutList)) {
            return;
        }
        for (MdmDevicePlanShut planShut : devicePlanShutList) {
            if (Objects.isNull(planShut)) {
                continue;
            }
            mergedPlanMap.putIfAbsent(buildDevicePlanShutKey(planShut), planShut);
        }
    }

    /**
     * 构建设备停机计划去重键。
     *
     * @param planShut 设备停机计划
     * @return 去重键
     */
    private String buildDevicePlanShutKey(MdmDevicePlanShut planShut) {
        StringBuilder keyBuilder = new StringBuilder(96);
        keyBuilder.append(planShut.getMachineCode()).append('|')
                .append(planShut.getMachineStopType()).append('|')
                .append(Objects.nonNull(planShut.getBeginDate()) ? planShut.getBeginDate().getTime() : 0L).append('|')
                .append(Objects.nonNull(planShut.getEndDate()) ? planShut.getEndDate().getTime() : 0L);
        return keyBuilder.toString();
    }

    /**
     * 加载SKU与模具关系，按物料编码建立Map
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadSkuMouldRel(LhScheduleContext context, String factoryCode) {
        Set<String> materialCodeSet = collectMonthPlanMaterialCodes(context);
        if (CollectionUtils.isEmpty(materialCodeSet)) {
            context.setSkuMouldRelMap(new HashMap<>(0));
            log.debug("SKU与模具关系加载跳过, 本次月计划SKU为空");
            return;
        }
        List<MdmSkuMouldRel> skuMouldRelList = skuMouldRelMapper.selectList(
                new LambdaQueryWrapper<MdmSkuMouldRel>()
                        .eq(MdmSkuMouldRel::getFactoryCode, factoryCode)
                        .in(MdmSkuMouldRel::getMaterialCode, materialCodeSet)
                        .eq(MdmSkuMouldRel::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, List<MdmSkuMouldRel>> skuMouldRelMap = new HashMap<>(64);
        Set<String> mouldCodeSet = new HashSet<>(64);
        if (skuMouldRelList != null) {
            for (MdmSkuMouldRel rel : skuMouldRelList) {
                if (rel.getMaterialCode() != null && materialCodeSet.contains(rel.getMaterialCode())) {
                    skuMouldRelMap.computeIfAbsent(rel.getMaterialCode(), k -> new ArrayList<MdmSkuMouldRel>())
                            .add(rel);
                    mouldCodeSet.add(rel.getMouldCode());
                }
            }
        }

        //加载模具到货计划 到 SKU与模具关系表 sandy+20260701
        List<MpMouldDeliveryPlan> mouldDeliveryPlanList = mouldDeliveryPlanEntityMapper.selectList(
                new LambdaQueryWrapper<MpMouldDeliveryPlan>()
                        .eq(MpMouldDeliveryPlan::getFactoryCode, factoryCode)
                        .le(MpMouldDeliveryPlan::getBoardingDate, context.getWindowEndDate())
                        .in(MpMouldDeliveryPlan::getMaterialCode, materialCodeSet)
                        .eq(MpMouldDeliveryPlan::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        if (mouldDeliveryPlanList != null) {
            MdmSkuMouldRel skuMouldRel1;
            for (MpMouldDeliveryPlan mouldDelivery : mouldDeliveryPlanList) {
                if (mouldDelivery.getMaterialCode() != null && materialCodeSet.contains(mouldDelivery.getMaterialCode()) &&
                        !mouldCodeSet.contains(mouldDelivery.getMouldCode())) {
                    skuMouldRel1 = new MdmSkuMouldRel();
                    skuMouldRel1.setFactoryCode(mouldDelivery.getFactoryCode());
                    skuMouldRel1.setMouldCode(mouldDelivery.getMouldCode());
                    skuMouldRel1.setMaterialCode(mouldDelivery.getMaterialCode());
                    skuMouldRel1.setMaterialDesc(mouldDelivery.getMaterialDesc());
                    skuMouldRel1.setMainPattern(mouldDelivery.getMainPattern());
                    skuMouldRel1.setBoardingDate(mouldDelivery.getBoardingDate());
                    skuMouldRelMap.computeIfAbsent(mouldDelivery.getMaterialCode(), k -> new ArrayList<MdmSkuMouldRel>())
                            .add(skuMouldRel1);
                }
            }
        }
        context.setSkuMouldRelMap(skuMouldRelMap);
        log.debug("SKU与模具关系加载完成, SKU数量: {}", skuMouldRelMap.size());
    }

    /**
     * 加载模具台账，按模具号建立Map
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadModelInfo(LhScheduleContext context, String factoryCode) {
        Set<String> mouldCodeSet = collectSkuMouldCodes(context);
        if (CollectionUtils.isEmpty(mouldCodeSet)) {
            context.setModelInfoMap(new HashMap<String, MdmModelInfo>(0));
            log.debug("模具台账加载跳过, 本次SKU关联模具号为空");
            return;
        }
        List<MdmModelInfo> modelInfoList = mdmModelInfoMapper.selectList(
                new LambdaQueryWrapper<MdmModelInfo>()
                        .eq(MdmModelInfo::getFactoryCode, factoryCode)
                        .in(MdmModelInfo::getMouldCode, mouldCodeSet)
                        .eq(MdmModelInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, MdmModelInfo> modelInfoMap = new HashMap<>(128);
        if (!CollectionUtils.isEmpty(modelInfoList)) {
            for (MdmModelInfo modelInfo : modelInfoList) {
                if (StringUtils.isNotEmpty(modelInfo.getMouldCode())
                        && mouldCodeSet.contains(StringUtils.trim(modelInfo.getMouldCode()))) {
                    modelInfoMap.put(StringUtils.trim(modelInfo.getMouldCode()), modelInfo);
                }
            }
        }
        context.setModelInfoMap(modelInfoMap);
        log.debug("模具台账加载完成, 模具数量: {}", modelInfoMap.size());
    }

    /**
     * 收集本次月计划涉及的SKU编码。
     *
     * @param context 排程上下文
     * @return SKU编码集合
     */
    private Set<String> collectMonthPlanMaterialCodes(LhScheduleContext context) {
        Set<String> materialCodeSet = new LinkedHashSet<String>(64);
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMonthPlanList())) {
            return materialCodeSet;
        }
        for (FactoryMonthPlanProductionFinalResult monthPlan : context.getMonthPlanList()) {
            if (Objects.isNull(monthPlan) || StringUtils.isEmpty(monthPlan.getMaterialCode())) {
                continue;
            }
            materialCodeSet.add(StringUtils.trim(monthPlan.getMaterialCode()));
        }
        return materialCodeSet;
    }

    /**
     * 收集本次SKU关系中涉及的模具号。
     *
     * @param context 排程上下文
     * @return 模具号集合
     */
    private Set<String> collectSkuMouldCodes(LhScheduleContext context) {
        Set<String> mouldCodeSet = new LinkedHashSet<String>(128);
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getSkuMouldRelMap())) {
            return mouldCodeSet;
        }
        for (List<MdmSkuMouldRel> relList : context.getSkuMouldRelMap().values()) {
            if (CollectionUtils.isEmpty(relList)) {
                continue;
            }
            for (MdmSkuMouldRel rel : relList) {
                if (Objects.isNull(rel) || StringUtils.isEmpty(rel.getMouldCode())) {
                    continue;
                }
                mouldCodeSet.add(StringUtils.trim(rel.getMouldCode()));
            }
        }
        return mouldCodeSet;
    }

    /**
     * 加载硫化机台信息，按机台编号建立LinkedHashMap（保持顺序）
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadMachineInfo(LhScheduleContext context, String factoryCode) {
        List<LhMachineInfo> list = lhMachineInfoMapper.selectList(
                new LambdaQueryWrapper<LhMachineInfo>()
                        .eq(LhMachineInfo::getFactoryCode, factoryCode)
                        .eq(LhMachineInfo::getStatus, MachineStatusUtil.STATUS_ENABLED)
                        .eq(LhMachineInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                        .orderByAsc(LhMachineInfo::getMachineOrder));
        Map<String, LhMachineInfo> machineInfoMap = new LinkedHashMap<>(32);
        if (list != null) {
            for (LhMachineInfo info : list) {
                if (info.getMachineCode() != null) {
                    machineInfoMap.put(info.getMachineCode(), info);
                }
            }
        }
        context.setMachineInfoMap(machineInfoMap);
        log.debug("硫化机台信息加载完成, 数量: {}", machineInfoMap.size());
    }

    /**
     * 加载指定日期的物料日完成量，按"物料+示方类型+完成日期"建立Map。
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     * @param finishDate  完成日期
     */
    private void loadDayFinishQty(LhScheduleContext context, String factoryCode, Date finishDate) {
        Date dayStart = LhScheduleTimeUtil.clearTime(finishDate);
        Date nextDayStart = LhScheduleTimeUtil.addDays(dayStart, 1);
        List<LhDayFinishQty> dayFinishQtyList = lhDayFinishQtyMapper.selectList(
                new LambdaQueryWrapper<LhDayFinishQty>()
                        .eq(LhDayFinishQty::getFactoryCode, factoryCode)
                        .ge(LhDayFinishQty::getFinishDate, dayStart)
                        .lt(LhDayFinishQty::getFinishDate, nextDayStart)
                        .and(wrapper -> wrapper.eq(LhDayFinishQty::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                                .or()
                                .isNull(LhDayFinishQty::getIsDelete)));
        Map<String, Integer> materialDayFinishedQtyMap = new HashMap<>(64);
        if (!CollectionUtils.isEmpty(dayFinishQtyList)) {
            for (LhDayFinishQty finishQty : dayFinishQtyList) {
                if (StringUtils.isEmpty(finishQty.getMaterialCode())) {
                    continue;
                }
                String key = buildMaterialDayKey(finishQty.getMaterialCode(), finishQty.getLhType(), dayStart);
                materialDayFinishedQtyMap.merge(key, resolveDayFinishedQty(finishQty), Integer::sum);
            }
        }
        context.setMaterialDayFinishedQtyMap(materialDayFinishedQtyMap);
        log.debug("日完成量加载完成, 完成日期: {}, 记录数: {}",
                LhScheduleTimeUtil.formatDate(dayStart), materialDayFinishedQtyMap.size());
    }

    /**
     * 加载月累计完成量（截至排产T-1日（包含）），按物料编号+示方类型建立Map。
     *
     * @param context      排程上下文
     * @param factoryCode  分厂编号
     * @param primaryYear  月计划所属年份
     * @param primaryMonth 月计划所属月份
     * @param cutoffDate   截止日期（T-1日，含当天）
     */
    private void loadMaterialMonthFinishedQty(LhScheduleContext context,
                                              String factoryCode,
                                              Map<String, LocalDate> requiredMonthMap,
                                              Date cutoffDate,
                                              int primaryYear,
                                              int primaryMonth) {
        Map<String, Integer> primaryMonthFinishedQtyMap = new HashMap<>(64);
        Map<String, Integer> materialMonthFinishedQtyByMonthMap = new HashMap<>(128);
        Map<String, Integer> materialMonthDailyFinishedQtyMap = new HashMap<>(128);
        if (CollectionUtils.isEmpty(requiredMonthMap)) {
            mergeMaterialMonthFinishedQty(context, factoryCode, primaryYear, primaryMonth, context.getPlanStartDate(), cutoffDate,
                    primaryMonthFinishedQtyMap, materialMonthFinishedQtyByMonthMap, materialMonthDailyFinishedQtyMap);
        } else {
            for (LocalDate monthStartDate : requiredMonthMap.values()) {
                Map<String, Integer> monthFinishedQtyMap = new HashMap<>(64);
                mergeMaterialMonthFinishedQty(context, factoryCode, monthStartDate.getYear(),
                        monthStartDate.getMonthValue(), context.getPlanStartDate(), cutoffDate, monthFinishedQtyMap,
                        materialMonthFinishedQtyByMonthMap, materialMonthDailyFinishedQtyMap);
                if (monthStartDate.getYear() == primaryYear && monthStartDate.getMonthValue() == primaryMonth) {
                    primaryMonthFinishedQtyMap.putAll(monthFinishedQtyMap);
                }
            }
        }
        context.setMaterialMonthFinishedQtyMap(primaryMonthFinishedQtyMap);
        context.setMaterialMonthFinishedQtyByMonthMap(materialMonthFinishedQtyByMonthMap);
        context.setMaterialMonthDailyFinishedQtyMap(materialMonthDailyFinishedQtyMap);
        log.debug("月累计完成量加载完成, primaryCount: {}, monthKeyCount: {}, dailyCount: {}, requiredMonths: {}",
                primaryMonthFinishedQtyMap.size(), materialMonthFinishedQtyByMonthMap.size(),
                materialMonthDailyFinishedQtyMap.size(),
                CollectionUtils.isEmpty(requiredMonthMap) ? new ArrayList<String>(0) : requiredMonthMap.keySet());
    }

    /**
     * 合并指定月份的月累计完成量。
     * 按起始日~截止日算：下个月定稿后，起始日会有变化
     *
     * @param context                            排程上下文
     * @param factoryCode                        工厂编码
     * @param year                               年份
     * @param month                              月份
     * @param monthStartDate                     完成量起始日
     * @param cutoffDate                         截止日期
     * @param monthFinishedQtyMap                当前月份物料完成量
     * @param materialMonthFinishedQtyByMonthMap 跨月物料完成量
     * @param materialMonthDailyFinishedQtyMap   逐日完成量
     */
    private void mergeMaterialMonthFinishedQty(LhScheduleContext context,
                                               String factoryCode,
                                               int year,
                                               int month,
                                               Date monthStartDate,
                                               Date cutoffDate,
                                               Map<String, Integer> monthFinishedQtyMap,
                                               Map<String, Integer> materialMonthFinishedQtyByMonthMap,
                                               Map<String, Integer> materialMonthDailyFinishedQtyMap) {
        Date cutoffDay = LhScheduleTimeUtil.clearTime(cutoffDate);
        Calendar calendar = Calendar.getInstance();
        calendar.clear();
        calendar.set(Calendar.YEAR, year);
        calendar.set(Calendar.MONTH, month - 1);
        calendar.set(Calendar.DAY_OF_MONTH, 1);
        //20260707+ 需要考虑调整日期
        Date monthStart;
        if (null == monthStartDate) {
            monthStart = LhScheduleTimeUtil.clearTime(calendar.getTime());
        } else {
            monthStart = monthStartDate;
        }
        calendar.add(Calendar.MONTH, 1);
        Date nextMonthStart = LhScheduleTimeUtil.clearTime(calendar.getTime());

        Date queryEndDate = LhScheduleTimeUtil.addDays(cutoffDay, 1);
        if (queryEndDate.after(nextMonthStart)) {
            queryEndDate = nextMonthStart;
        }

        monthFinishedQtyMap.putAll(buildMonthPlanMaterialFinishedQtyMap(context, year, month));
        if (!queryEndDate.after(monthStart)) {
            appendMonthFinishedQtyByMonth(monthFinishedQtyMap, materialMonthFinishedQtyByMonthMap, year, month);
            log.debug("月累计完成量加载完成, 数量: {}, 月计划月份: {}-{}, 起始日: {}, 截止日: {}, 实际查询结束日: {}",
                    monthFinishedQtyMap.size(), year, month, LhScheduleTimeUtil.formatDate(monthStart),
                    LhScheduleTimeUtil.formatDate(cutoffDay), LhScheduleTimeUtil.formatDate(queryEndDate));
            return;
        }

        List<LhDayFinishQty> monthFinishList = lhDayFinishQtyMapper.selectList(
                new LambdaQueryWrapper<LhDayFinishQty>()
                        .eq(LhDayFinishQty::getFactoryCode, factoryCode)
                        .ge(LhDayFinishQty::getFinishDate, monthStart)
                        .lt(LhDayFinishQty::getFinishDate, queryEndDate)
                        .and(wrapper -> wrapper.eq(LhDayFinishQty::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                                .or()
                                .isNull(LhDayFinishQty::getIsDelete)));

        if (!CollectionUtils.isEmpty(monthFinishList)) {
            for (LhDayFinishQty finishQty : monthFinishList) {
                if (StringUtils.isEmpty(finishQty.getMaterialCode())) {
                    continue;
                }
                String materialStatusKey = buildMaterialStatusKey(finishQty.getMaterialCode(), finishQty.getLhType());
                monthFinishedQtyMap.merge(materialStatusKey, resolveDayFinishedQty(finishQty), Integer::sum);
                // 逐日Map仅保留完成量非空的日期；0是有效数据，供“最近一次完成量”判断停止回溯。
                if (Objects.nonNull(finishQty.getDayFinishQty())) {
                    materialMonthDailyFinishedQtyMap.merge(
                            buildMaterialDayKey(finishQty.getMaterialCode(), finishQty.getLhType(),
                                    LhScheduleTimeUtil.clearTime(finishQty.getFinishDate())),
                            resolveDayFinishedQty(finishQty),
                            Integer::sum);
                }
            }
        }

        appendMonthFinishedQtyByMonth(monthFinishedQtyMap, materialMonthFinishedQtyByMonthMap, year, month);
        log.debug("月累计完成量加载完成, 数量: {}, 月计划月份: {}-{}, 起始日: {}, 截止日: {}, 实际查询结束日: {}",
                monthFinishedQtyMap.size(),
                year, month, LhScheduleTimeUtil.formatDate(monthStart),
                LhScheduleTimeUtil.formatDate(cutoffDay), LhScheduleTimeUtil.formatDate(queryEndDate));
    }

    /**
     * 按月计划物料+产品状态初始化月累计完成量，确保目标月无完成记录时下游按0处理，不回退到上月完成量。
     *
     * @param context 排程上下文
     * @return 月计划物料完成量Map
     */
    private Map<String, Integer> buildMonthPlanMaterialFinishedQtyMap(LhScheduleContext context) {
        Map<String, Integer> materialMonthFinishedQtyMap = new HashMap<>(64);
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMonthPlanList())) {
            return materialMonthFinishedQtyMap;
        }
        for (FactoryMonthPlanProductionFinalResult plan : context.getMonthPlanList()) {
            if (Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())) {
                continue;
            }
            materialMonthFinishedQtyMap.putIfAbsent(
                    buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus()), 0);
        }
        return materialMonthFinishedQtyMap;
    }

    /**
     * 按指定年月的已加载月计划物料+产品状态初始化月累计完成量。
     *
     * @param context 排程上下文
     * @param year    年份
     * @param month   月份
     * @return 物料完成量Map
     */
    private Map<String, Integer> buildMonthPlanMaterialFinishedQtyMap(LhScheduleContext context, int year, int month) {
        Map<String, Integer> materialMonthFinishedQtyMap = new HashMap<>(64);
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getLoadedMonthPlanList())) {
            return materialMonthFinishedQtyMap;
        }
        for (FactoryMonthPlanProductionFinalResult plan : context.getLoadedMonthPlanList()) {
            if (Objects.isNull(plan) || StringUtils.isEmpty(plan.getMaterialCode())
                    || !isMonthPlanBelongToMonth(plan, year, month)) {
                continue;
            }
            materialMonthFinishedQtyMap.putIfAbsent(
                    buildMaterialStatusKey(plan.getMaterialCode(), plan.getProductStatus()), 0);
        }
        return materialMonthFinishedQtyMap;
    }

    /**
     * 判断月计划是否归属指定年月。
     * <p>历史测试和部分内存构造对象可能不带年月字段，按当前查询月初始化，避免目标月无完成记录时误触发历史回退。</p>
     *
     * @param plan  月计划
     * @param year  年份
     * @param month 月份
     * @return true-属于指定年月；false-不属于
     */
    private boolean isMonthPlanBelongToMonth(FactoryMonthPlanProductionFinalResult plan, int year, int month) {
        if (Objects.isNull(plan)) {
            return false;
        }
        if (Objects.isNull(plan.getYear()) && Objects.isNull(plan.getMonth())) {
            return true;
        }
        return Objects.equals(plan.getYear(), year) && Objects.equals(plan.getMonth(), month);
    }

    /**
     * 将单月物料+产品状态完成量写入物料+产品状态+年月维度Map。
     *
     * @param monthFinishedQtyMap                单月物料+产品状态完成量
     * @param materialMonthFinishedQtyByMonthMap 物料+产品状态+年月维度完成量
     * @param year                               年份
     * @param month                              月份
     */
    private void appendMonthFinishedQtyByMonth(Map<String, Integer> monthFinishedQtyMap,
                                               Map<String, Integer> materialMonthFinishedQtyByMonthMap,
                                               int year,
                                               int month) {
        if (CollectionUtils.isEmpty(monthFinishedQtyMap)) {
            return;
        }
        for (Map.Entry<String, Integer> entry : monthFinishedQtyMap.entrySet()) {
            if (StringUtils.isEmpty(entry.getKey())) {
                continue;
            }
            materialMonthFinishedQtyByMonthMap.put(
                    MonthPlanDateResolver.buildMaterialMonthKey(entry.getKey(), year, month),
                    Math.max(0, Objects.isNull(entry.getValue()) ? 0 : entry.getValue()));
        }
    }

    /**
     * 加载T日排程班次完成量（来自LhScheFinishQty表），按物料编码和一班产品状态汇总class1FinishQty。
     * <p>同一业务SKU在同一T日可能有多条机台记录，需要共享本状态完成量账本；
     * 同物料其他产品状态的完成量不得参与本状态月计划及日计划扣减。</p>
     *
     * @param context      排程上下文
     * @param factoryCode  分厂编号
     * @param scheduleDate 排程窗口起点T日
     */
    private void loadScheDayFinishQty(LhScheduleContext context, String factoryCode, Date scheduleDate) {
        Date tDay = LhScheduleTimeUtil.clearTime(scheduleDate);
        Date nextDay = LhScheduleTimeUtil.addDays(tDay, 1);

        List<LhScheFinishQty> scheFinishQtyList = lhScheFinishQtyMapper.selectList(
                new LambdaQueryWrapper<LhScheFinishQty>()
                        .eq(LhScheFinishQty::getFactoryCode, factoryCode)
                        .ge(LhScheFinishQty::getScheduleDate, tDay)
                        .lt(LhScheFinishQty::getScheduleDate, nextDay)
                        .and(wrapper -> wrapper.eq(LhScheFinishQty::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                                .or()
                                .isNull(LhScheFinishQty::getIsDelete)));

        Map<String, Integer> materialScheDayFinishQtyMap = new HashMap<>(64);
        if (!CollectionUtils.isEmpty(scheFinishQtyList)) {
            for (LhScheFinishQty scheFinishQty : scheFinishQtyList) {
                if (StringUtils.isEmpty(scheFinishQty.getMaterialCode())) {
                    continue;
                }
                //20260710+ T日夜班班次完成量Key-按产品状态
                String materialStatusKey = scheFinishQty.getMaterialStatusKey();
                materialScheDayFinishQtyMap.merge(
                        materialStatusKey,
                        resolveFinishQtyValue(scheFinishQty.getClass1FinishQty()),
                        Integer::sum);
            }
        }

        context.setMaterialScheDayFinishQtyMap(materialScheDayFinishQtyMap);
        log.debug("T日排程班次完成量加载完成, 数量: {}, T日: {}",
                materialScheDayFinishQtyMap.size(),
                LhScheduleTimeUtil.formatDate(tDay));
    }

    /**
     * 构建"物料+产品状态"聚合Key。
     *
     * @param materialCode  物料编码
     * @param productStatus 产品状态或示方类型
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
     * 生成"物料+产品状态+完成日期"聚合Key。
     *
     * @param materialCode  物料编码
     * @param productStatus 产品状态或示方类型
     * @param finishDate    完成日期
     * @return 聚合Key
     */
    private String buildMaterialDayKey(String materialCode, String productStatus, Date finishDate) {
        return buildMaterialStatusKey(materialCode, productStatus) + "_"
                + LhScheduleTimeUtil.formatDate(LhScheduleTimeUtil.clearTime(finishDate));
    }

    /**
     * 解析单条日完成记录的完成量。
     *
     * @param finishQty 日完成记录
     * @return 完成量
     */
    private int resolveDayFinishedQty(LhDayFinishQty finishQty) {
        if (Objects.isNull(finishQty)) {
            return 0;
        }
        return resolveFinishQtyValue(finishQty.getDayFinishQty());
    }

    /**
     * 将完成量安全转换为整数件数，供月累计完成量汇总使用。
     *
     * @param finishQty 完成量
     * @return 整数件数
     */
    private int resolveFinishQtyValue(BigDecimal finishQty) {
        return Objects.nonNull(finishQty) ? finishQty.intValue() : 0;
    }

    /**
     * 将胎胚库存数量安全转换为整数件数。
     *
     * @param stockNum 胎胚库存
     * @return 整数件数
     */
    private int resolveStockNum(Integer stockNum) {
        return Objects.nonNull(stockNum) ? stockNum : 0;
    }

    /**
     * 加载物料信息，按物料编码建立Map
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadMaterialInfo(LhScheduleContext context, String factoryCode) {
        List<MdmMaterialInfo> materialInfoList = mdmMaterialInfoMapper.selectList(
                new LambdaQueryWrapper<MdmMaterialInfo>()
                        .eq(MdmMaterialInfo::getFactoryCode, factoryCode)
                        .eq(MdmMaterialInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, MdmMaterialInfo> materialInfoMap = new HashMap<>(256);
        Map<String, Integer> embryoDescMaterialCountMap = new HashMap<>(128);
        if (materialInfoList != null) {
            for (MdmMaterialInfo materialInfo : materialInfoList) {
                if (materialInfo.getMaterialCode() != null) {
                    materialInfoMap.put(materialInfo.getMaterialCode(), materialInfo);
                }
                String embryoDesc = normalizeGroupToken(materialInfo.getEmbryoDesc());
                if (StringUtils.isNotEmpty(embryoDesc)) {
                    embryoDescMaterialCountMap.merge(embryoDesc, 1, Integer::sum);
                }
            }
        }
        context.setMaterialInfoMap(materialInfoMap);
        context.setEmbryoDescMaterialCountMap(embryoDescMaterialCountMap);
        log.debug("物料信息加载完成, 数量: {}", materialInfoMap.size());
    }

    /**
     * 加载胶囊卡盘分组，按规格和英寸分别建立快速判定Map。
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadCapsuleChuck(LhScheduleContext context, String factoryCode) {
        List<MdmCapsuleChuck> capsuleChuckList = mdmCapsuleChuckMapper.selectList(
                new LambdaQueryWrapper<MdmCapsuleChuck>()
                        .eq(MdmCapsuleChuck::getFactoryCode, factoryCode)
                        .eq(MdmCapsuleChuck::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));

        Map<String, String> capsuleSpecPeerMap = new HashMap<>(64);
        Map<String, String> capsuleProSizePeerMap = new HashMap<>(64);
        if (!CollectionUtils.isEmpty(capsuleChuckList)) {
            for (MdmCapsuleChuck capsuleChuck : capsuleChuckList) {
                registerCapsuleGroup(capsuleSpecPeerMap, capsuleChuck.getSpecifications());
                registerCapsuleGroup(capsuleProSizePeerMap, capsuleChuck.getProSize());
            }
        }
        context.setCapsuleSpecPeerMap(capsuleSpecPeerMap);
        context.setCapsuleProSizePeerMap(capsuleProSizePeerMap);
        log.debug("胶囊卡盘分组加载完成, 规格组: {}, 英寸组: {}",
                capsuleSpecPeerMap.size(), capsuleProSizePeerMap.size());
    }

    /**
     * 注册一条胶囊卡盘分组。
     *
     * @param capsuleGroupMap 分组Map
     * @param rawGroupValue   原始逗号分隔值
     */
    private void registerCapsuleGroup(Map<String, String> capsuleGroupMap, String rawGroupValue) {
        Set<String> normalizedTokens = splitGroupTokens(rawGroupValue);
        if (CollectionUtils.isEmpty(normalizedTokens)) {
            return;
        }
        String groupKey = String.join(",", normalizedTokens);
        for (String token : normalizedTokens) {
            capsuleGroupMap.putIfAbsent(token, groupKey);
        }
    }

    /**
     * 解析逗号分隔分组并做trim去重。
     *
     * @param rawGroupValue 原始分组值
     * @return 去重后的分组元素
     */
    private Set<String> splitGroupTokens(String rawGroupValue) {
        Set<String> normalizedTokens = new TreeSet<>();
        if (StringUtils.isEmpty(rawGroupValue)) {
            return normalizedTokens;
        }
        String[] tokenArray = rawGroupValue.split(",");
        for (String token : tokenArray) {
            String normalizedToken = normalizeGroupToken(token);
            if (StringUtils.isNotEmpty(normalizedToken)) {
                normalizedTokens.add(normalizedToken);
            }
        }
        return normalizedTokens;
    }

    /**
     * 统一分组字段格式，屏蔽前后空格和空串脏数据。
     *
     * @param token 原始值
     * @return 归一化结果
     */
    private String normalizeGroupToken(String token) {
        if (StringUtils.isEmpty(token)) {
            return null;
        }
        String normalizedToken = token.trim();
        return StringUtils.isEmpty(normalizedToken) ? null : normalizedToken;
    }

    /**
     * 加载全班次硫化在机历史用于精度计日，并按机台保留回溯窗口内最近的 MES 晚班快照。
     *
     * @param context      排程上下文
     * @param factoryCode  分厂编号
     * @param scheduleTDay 排程窗口起点 T 日
     * @param lookbackDays 往前追溯天数（最小 1）
     */
    private void loadMachineOnlineInfo(LhScheduleContext context, String factoryCode, Date scheduleTDay, int lookbackDays) {
        int safeLookbackDays = Math.max(1, lookbackDays);
        Date tDay = LhScheduleTimeUtil.clearTime(scheduleTDay);
        Date lookbackStartDay = LhScheduleTimeUtil.addDays(tDay, -safeLookbackDays);
        // 精度时长至少需要T-30至T的事实；最新在机身份仍遵守原配置回溯范围。
        Date durationStartDay = LhScheduleTimeUtil.addDays(tDay,
                -Math.max(safeLookbackDays, LhMachineOnlineDurationResolver.LONG_ONLINE_DAYS));

        // 精度计日需要各班次的有效在机事实，晚班限制仅用于下方当前快照。
        List<LhMachineOnlineInfo> machineOnlineInfoList = lhMachineOnlineInfoMapper.selectList(
                buildMachineOnlineBaseQuery(factoryCode)
                        .isNotNull(LhMachineOnlineInfo::getOnlineDate)
                        .ge(LhMachineOnlineInfo::getOnlineDate, durationStartDay)
                        .le(LhMachineOnlineInfo::getOnlineDate, tDay)
                        .orderByDesc(LhMachineOnlineInfo::getOnlineDate)
                        // ONLINE_DATE 为 date 类型；同日多条记录时按更新时间和MES版本号取最近同步版本。
                        .orderByDesc(LhMachineOnlineInfo::getUpdateTime)
                        .orderByDesc(LhMachineOnlineInfo::getDataVersion)
                        .orderByAsc(LhMachineOnlineInfo::getLhCode));
        context.setMachineContinuousOnlineDaysMap(new LhMachineOnlineDurationResolver()
                .resolveContinuousOnlineDays(machineOnlineInfoList, tDay));
        log.info("物理机台连续硫化在机天数加载完成, 工厂: {}, T日: {}, 已满天数: {}",
                factoryCode, LhScheduleTimeUtil.formatDate(tDay), context.getMachineContinuousOnlineDaysMap());
        machineOnlineInfoList = machineOnlineInfoList.stream()
                .filter(record -> ApsConstant.SHIFT_CODE_MES_NIGHT.equals(record.getShiftCode()))
                .filter(record -> !record.getOnlineDate().before(lookbackStartDay))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(machineOnlineInfoList)) {
            context.setMachineOnlineInfoMap(new HashMap<>(16));
            log.info("MES硫化在机信息未命中, 工厂: {}, 批次: {}, MES班次: {}, 回溯窗口: [{} ~ {}], 回溯天数: {}, 命中机台: 0",
                    factoryCode, context.getBatchNo(), ApsConstant.SHIFT_CODE_MES_NIGHT,
                    LhScheduleTimeUtil.formatDate(lookbackStartDay),
                    LhScheduleTimeUtil.formatDate(tDay),
                    safeLookbackDays);
            return;
        }

        Map<String, LhMachineOnlineInfo> machineOnlineInfoMap = new LinkedHashMap<>(32);
        for (LhMachineOnlineInfo onlineInfo : machineOnlineInfoList) {
            if (StringUtils.isEmpty(onlineInfo.getLhCode())) {
                continue;
            }
            // 首条晚班记录即该机台在追溯窗口内的最新晚班版本。
            machineOnlineInfoMap.putIfAbsent(onlineInfo.getLhCode(), onlineInfo);
        }
        /*
         * 调用统一模具归属解析，跨机台比较各自最近的 MES 记录。
         * 这是基础数据进入续作和共用模具置换前的唯一归属收口点：
         * 若模具已由更新记录转移到其他机台，旧机台不能继续携带该模具进入运行态。
         */
        Map<String, LhMachineOnlineInfo> originalOnlineSources = new LinkedHashMap<>(machineOnlineInfoMap);
        Map<String, List<String>> removedMouldCodeMap =
                LhMouldCodeUtil.normalizeLatestInMachineMouldOwnership(machineOnlineInfoMap);
        for (Map.Entry<String, List<String>> entry : removedMouldCodeMap.entrySet()) {
            log.warn("MES在机模具归属按最新记录收敛, 工厂: {}, 排程T日: {}, 旧机台: {}, "
                            + "移除模具: {}, 处理结果: {}",
                    factoryCode, LhScheduleTimeUtil.formatDate(tDay), entry.getKey(), entry.getValue(),
                    machineOnlineInfoMap.containsKey(entry.getKey())
                            ? "保留该机台其余最新模具" : "该机台无剩余有效在机模具");
        }
        // 仅记录整条被删除的旧来源；不能把已转移的模具重新注册到旧机台。
        Map<String, LhMachineOnlineInfo> transferredSources = new LinkedHashMap<>();
        removedMouldCodeMap.keySet().stream()
                .filter(machineCode -> !machineOnlineInfoMap.containsKey(machineCode))
                .forEach(machineCode -> transferredSources.put(machineCode, originalOnlineSources.get(machineCode)));
        context.setTransferredMouldOnlineSourceMap(transferredSources);
        context.setMachineOnlineInfoMap(machineOnlineInfoMap);
        log.info("MES硫化在机信息加载完成, 工厂: {}, 批次: {}, MES班次: {}, 回溯窗口: [{} ~ {}], 回溯天数: {}, 命中机台: {}",
                factoryCode, context.getBatchNo(), ApsConstant.SHIFT_CODE_MES_NIGHT,
                LhScheduleTimeUtil.formatDate(lookbackStartDay),
                LhScheduleTimeUtil.formatDate(tDay),
                safeLookbackDays,
                machineOnlineInfoMap.size());
    }

    /**
     * 构建 MES 在机信息基础查询条件
     *
     * @param factoryCode 分厂编号
     * @return 查询条件
     */
    private LambdaQueryWrapper<LhMachineOnlineInfo> buildMachineOnlineBaseQuery(String factoryCode) {
        return new LambdaQueryWrapper<LhMachineOnlineInfo>()
                .eq(LhMachineOnlineInfo::getFactoryCode, factoryCode)
                .and(w -> w.eq(LhMachineOnlineInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                        .or()
                        .isNull(LhMachineOnlineInfo::getIsDelete));
    }

    /**
     * 加载硫化定点机台，按物料编码建立Map。
     * <p>T_LH_SPECIFY_MACHINE.SPEC_CODE 实际维护物料编码。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadSpecifyMachine(LhScheduleContext context, String factoryCode) {
        List<LhSpecifyMachine> specifyMachineList = lhSpecifyMachineMapper.selectList(
                new LambdaQueryWrapper<LhSpecifyMachine>()
                        .eq(LhSpecifyMachine::getFactoryCode, factoryCode)
                        .eq(LhSpecifyMachine::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, List<LhSpecifyMachine>> specifyMachineMap = new HashMap<>(32);
        if (!CollectionUtils.isEmpty(specifyMachineList)) {
            for (LhSpecifyMachine specifyMachine : specifyMachineList) {
                if (StringUtils.isNotEmpty(specifyMachine.getSpecCode())) {
                    specifyMachineMap.computeIfAbsent(specifyMachine.getSpecCode(),
                            k -> new ArrayList<>()).add(specifyMachine);
                }
            }
        }
        context.setSpecifyMachineMap(specifyMachineMap);
        log.debug("硫化定点机台加载完成, 物料数量: {}", specifyMachineMap.size());
    }

    /**
     * 加载硫化机胶囊已使用次数，按机台编号建立Map。
     * <p>仅加载获取日期等于排程窗口起点T日（obtainTime = scheduleDate）的数据，
     * 避免历史多日快照叠加导致同机台记录被无序覆盖，保证初始化取到的是T日最新快照。</p>
     *
     * @param context      排程上下文
     * @param factoryCode  分厂编号
     * @param scheduleDate 排程窗口起点T日，用于过滤胶囊使用次数的获取日期
     */
    private void loadCapsuleUsage(LhScheduleContext context, String factoryCode, Date scheduleDate) {
        // T日零点与次日零点，用范围比较兼容OBTAIN_TIME为date或datetime的存储类型
        Date tDay = LhScheduleTimeUtil.clearTime(scheduleDate);
        Date nextDay = LhScheduleTimeUtil.addDays(tDay, 1);
        List<LhRepairCapsule> capsuleUsageList = lhRepairCapsuleMapper.selectList(
                new LambdaQueryWrapper<LhRepairCapsule>()
                        .eq(LhRepairCapsule::getFactoryCode, factoryCode)
                        .eq(LhRepairCapsule::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                        .ge(LhRepairCapsule::getObtainTime, tDay)
                        .lt(LhRepairCapsule::getObtainTime, nextDay));
        Map<String, LhRepairCapsule> capsuleUsageMap = new HashMap<>(32);
        if (capsuleUsageList != null) {
            for (LhRepairCapsule capsule : capsuleUsageList) {
                if (capsule.getLhCode() != null) {
                    capsuleUsageMap.put(capsule.getLhCode(), capsule);
                }
            }
        }
        context.setCapsuleUsageMap(capsuleUsageMap);
        log.debug("硫化机胶囊使用次数加载完成, 数量: {}, T日: {}",
                capsuleUsageMap.size(), LhScheduleTimeUtil.formatDate(tDay));
    }

    /**
     * 加载硫化精度保养计划，按机台编号建立Map。
     * <p>年度完整性审计读取全年原始计划；运行态仅加载原计划日不早于窗口T日、DAYS_TO_DUE进入
     * 预警范围、完成状态为未完成且实际执行日期为空的计划。精度允许在计划日前提前执行，但禁止把
     * 历史过期计划延后执行；延期日志不参与资格判断。
     * 已安排但设备侧未执行的计划不再按排程日期排除，允许在后续排程中基于最新数据重新评估。</p>
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadMaintenancePlan(LhScheduleContext context, String factoryCode) {
        int scheduleYear = resolveScheduleYear(context);
        // 精度计划T日与排程引擎窗口起点保持一致，统一使用context.scheduleDate。
        Date scheduleDate = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        int warningDays = context.getParamIntValue(LhScheduleParamConstant.MAINTENANCE_WARNING_DAYS,
                LhScheduleConstant.MAINTENANCE_WARNING_DAYS);

        // 年度完整性审计必须保留全年原始计划口径，不能因运行态过滤把已安排计划误报为年度缺失。
        List<LhPrecisionPlan> annualMaintenancePlanList = lhPrecisionPlanMapper.selectList(
                new LambdaQueryWrapper<LhPrecisionPlan>()
                        .eq(LhPrecisionPlan::getFactoryCode, factoryCode)
                        .eq(LhPrecisionPlan::getYear, BigDecimal.valueOf(scheduleYear))
                        .eq(LhPrecisionPlan::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));

        // 始终要求PLAN_DATE >= T，维修阻断不改变原日期准入；
        // DAYS_TO_DUE 用于预警加载及排序，长期在机强制日期按 PLAN_DATE 的最后三个自然日判断。
        List<LhPrecisionPlan> maintenancePlanList = lhPrecisionPlanMapper.selectList(
                new LambdaQueryWrapper<LhPrecisionPlan>()
                        .eq(LhPrecisionPlan::getFactoryCode, factoryCode)
                        .eq(LhPrecisionPlan::getYear, BigDecimal.valueOf(scheduleYear))
                        .isNotNull(LhPrecisionPlan::getPlanDate)
                        .ge(LhPrecisionPlan::getPlanDate, scheduleDate)
                        .isNotNull(LhPrecisionPlan::getDaysToDue)
                        .le(LhPrecisionPlan::getDaysToDue, warningDays)
                        .eq(LhPrecisionPlan::getCompletionStatus, "0")
                        .isNull(LhPrecisionPlan::getActualDate));
        Map<String, LhPrecisionPlan> maintenancePlanMap = new HashMap<>(32);
        Map<String, Integer> annualPlanCountMap = new HashMap<>(32);
        if (!CollectionUtils.isEmpty(annualMaintenancePlanList)) {
            for (LhPrecisionPlan plan : annualMaintenancePlanList) {
                if (StringUtils.isNotEmpty(plan.getMachineCode())) {
                    annualPlanCountMap.merge(plan.getMachineCode(), 1, Integer::sum);
                }
            }
        }
        if (!CollectionUtils.isEmpty(maintenancePlanList)) {
            // 先按业务优先级稳定排序，再建立兼容Map，避免数据库返回顺序影响每日精度名额归属。
            maintenancePlanList.sort(Comparator
                    .comparing(LhPrecisionPlan::getDaysToDue)
                    .thenComparing(LhPrecisionPlan::getPlanDate,
                            Comparator.nullsLast(Date::compareTo))
                    .thenComparing(plan -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                            plan.getMachineCode()), Comparator.nullsLast(String::compareTo)));
            for (LhPrecisionPlan plan : maintenancePlanList) {
                if (StringUtils.isEmpty(plan.getMachineCode())) {
                    continue;
                }
                // 同一运行态机台存在异常重复计划时只保留排序最靠前的一条供历史Map调用，
                // 完整列表仍保留全部记录，年度审计会继续输出重复计划告警。
                maintenancePlanMap.putIfAbsent(plan.getMachineCode(), plan);
            }
        }
        context.setMaintenancePlanMap(maintenancePlanMap);
        context.setOrderedMaintenancePlanList(new ArrayList<LhPrecisionPlan>(maintenancePlanList));
        context.setAnnualMaintenancePlanCountMap(annualPlanCountMap);
        log.info("硫化精度保养计划加载完成, 年度: {}, T日: {}, 预警天数: {}, 年度计划数: {}, "
                        + "T日起30天内未执行计划数: {}, 处理顺序: {}",
                scheduleYear, LhScheduleTimeUtil.formatDate(scheduleDate),
                warningDays,
                Objects.isNull(annualMaintenancePlanList) ? 0 : annualMaintenancePlanList.size(),
                maintenancePlanList.size(),
                maintenancePlanList.stream()
                        .map(plan -> plan.getMachineCode() + "(" + plan.getDaysToDue() + "天)")
                        .collect(Collectors.joining(",")));
    }

    /**
     * 审计启用机台年度精准计划完整性。
     * <p>业务要求每台启用硫化机每个自然年度一条计划。缺失或重复均只告警，不自动补计划且不阻断排程。</p>
     *
     * @param context 排程上下文
     */
    private void auditAnnualMaintenancePlan(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMachineInfoMap())) {
            return;
        }
        int scheduleYear = resolveScheduleYear(context);
        for (String machineCode : context.getMachineInfoMap().keySet()) {
            Integer planCount = context.getAnnualMaintenancePlanCountMap().get(machineCode);
            int actualCount = Objects.isNull(planCount) ? 0 : planCount;
            if (actualCount == 1) {
                continue;
            }
            String result = actualCount <= 0 ? "年度精准计划缺失" : "年度精准计划重复";
            log.warn("硫化机年度精准计划完整性告警, 工厂: {}, 年度: {}, 机台: {}, 计划条数: {}, 结果: {}",
                    context.getFactoryCode(), scheduleYear, machineCode, actualCount, result);
            StringBuilder detailBuilder = new StringBuilder(128);
            detailBuilder.append("工厂=").append(context.getFactoryCode())
                    .append("，年度=").append(scheduleYear)
                    .append("，机台=").append(machineCode)
                    .append("，计划条数=").append(actualCount)
                    .append("，处理结果=").append(result)
                    .append("，排程处理=仅告警不阻断");
            PriorityTraceLogHelper.appendProcessLog(context, "年度精准计划完整性检查", detailBuilder.toString());
        }
    }

    /**
     * 加载SKU与示方书关系
     *
     * @param context     排程上下文
     * @param factoryCode 分厂编号
     */
    private void loadSkuConstructionRef(LhScheduleContext context, String factoryCode) {
        List<MdmSkuConstructionRef> refList = skuConstructionRefMapper.selectList(
                new LambdaQueryWrapper<MdmSkuConstructionRef>()
                        .eq(MdmSkuConstructionRef::getFactoryCode, factoryCode)
                        .eq(MdmSkuConstructionRef::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        Map<String, MdmSkuConstructionRef> refMap = new HashMap<>(256);
        Map<String, MdmSkuConstructionRef> compositeKeyMap = new HashMap<>(256);
        if (refList != null) {
            for (MdmSkuConstructionRef ref : refList) {
                if (StringUtils.isNotEmpty(ref.getMaterialCode())) {
                    // 按物料编码（后者覆盖前者），供策略类使用
                    refMap.put(ref.getMaterialCode(), ref);
                    // 按物料编码 + 产品状态（复合key，完整保留所有记录），供校验器和策略类精确查找
                    compositeKeyMap.put(ref.getMaterialCode() + "::" + ref.getTrialStatus(), ref);
                }
            }
        }
        context.setSkuConstructionRefMap(refMap);
        context.setSkuConstructionRefCompositeKeyMap(compositeKeyMap);
        log.debug("SKU与示方书关系加载完成, 数量: {}, 复合Key数量: {}",
                refMap.size(), compositeKeyMap.size());
    }

    /**
     * 解析排程年度。
     *
     * @param context 排程上下文
     * @return 年度
     */
    private int resolveScheduleYear(LhScheduleContext context) {
        Date baseDate = context.getScheduleTargetDate() != null ? context.getScheduleTargetDate() : context.getScheduleDate();
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(baseDate != null ? baseDate : new Date());
        return calendar.get(Calendar.YEAR);
    }

    /**
     * 获取对应年月的排产统计日
     *
     * @param nextMonth
     * @return
     */
    private Map<YearMonth, Date> getStartDay(YearMonth nextMonth) {
        LambdaQueryWrapper<MpFactoryProductionVersion> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(MpFactoryProductionVersion::getYear, nextMonth.getYear())
                .eq(MpFactoryProductionVersion::getMonth, nextMonth.getMonthValue())
                .eq(MpFactoryProductionVersion::getIsFinal, "1")
                .eq(MpFactoryProductionVersion::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                .orderByDesc(MpFactoryProductionVersion::getUpdateTime)
                .orderByDesc(MpFactoryProductionVersion::getId)
                .last("LIMIT 1");
        MpFactoryProductionVersion finalVersion = mpFactoryProductionVersionMapper.selectOne(wrapper);
        if (null == finalVersion) {
            Collections.emptyMap();
        }
        Date surplusDate = getMonthSurplusDate(finalVersion);
        Map<YearMonth, Date> result = Maps.newHashMap();
        YearMonth previousMonth = nextMonth.plusMonths(-BigDecimal.ONE.longValue());
        result.put(previousMonth, surplusDate);
        return result;
    }

    /**
     * 获取定稿版本对应的库存抓取日
     *
     * @param finalVersion
     * @return
     */
    private Date getMonthSurplusDate(MpFactoryProductionVersion finalVersion) {
        if (null == finalVersion) {
            return null;
        }
        LambdaQueryWrapper<MdmMonthSurplus> query = new LambdaQueryWrapper<>();
        query.eq(MdmMonthSurplus::getFactoryCode, finalVersion.getFactoryCode());
        query.eq(MdmMonthSurplus::getRequireVersion, finalVersion.getMonthPlanVersion());
        query.eq(MdmMonthSurplus::getIsDelete, YesOrNoEnum.NO.getValue());
        List<MdmMonthSurplus> find = monthSurplusMapper.selectList(query);
        if (CollectionUtils.isEmpty(find)) {
            return null;
        }
        return find.get(BigDecimal.ZERO.intValue()).getStockCapTureDate();
    }
}
