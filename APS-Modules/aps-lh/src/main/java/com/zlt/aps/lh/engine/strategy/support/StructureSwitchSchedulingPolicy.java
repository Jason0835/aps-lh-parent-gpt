package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.cx.entity.config.CxEmbryoLhTime;
import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftProductionControlUtil;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.enums.LhScheduleSceneTypeEnum;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.component.EmbryoEndingStructureMachineExemptionPolicy;
import com.zlt.aps.lh.util.FirstInspectionQtyUtil;
import com.zlt.aps.lh.util.FirstInspectionAllocationUtil;
import com.zlt.aps.lh.util.FirstInspectionTimingMode;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 结构切换公共策略：只读试算、分班准入、局部扩机排序和提交后的首班登记。
 * 现有结构资格、设备、模具和数量账本仍由原服务管理；本类不建立平行资源计数。
 */
@Slf4j
public final class StructureSwitchSchedulingPolicy {
    /**
     * 已通过机台匹配但被结构切换班次名额拒绝的公共原因前缀。
     */
    public static final String SHIFT_LIMIT_REJECTION_PREFIX = "结构切换分班机台上限拒绝";
    /** 明确标识为1才启用；历史空值按0处理。 */
    private static final int YES = 1;
    /** 首个上机班上限。 */
    private static final int FIRST_SHIFT_LIMIT = 1;
    /** 等结果第二班上限。 */
    private static final int SECOND_SHIFT_LIMIT = 2;
    /** 批量计划量必须为偶数。 */
    private static final int EVEN_UNIT = 2;

    private StructureSwitchSchedulingPolicy() {
    }

    /**
     * 统一读取本批次开关；缺少参数快照的既有调用按默认开启，空上下文不执行策略。
     * @param context 排程上下文
     * @return 是否启用本次结构切换规则
     */
    public static boolean isEnabled(LhScheduleContext context) {
        return Objects.nonNull(context) && (Objects.isNull(context.getScheduleConfig())
                || context.getScheduleConfig().isStructureSwitchSchedulingEnabled());
    }

    /**
     * 识别本窗口有效供胚切换来源，已落地切换可跨日继续执行递进限制。
     *
     * @param context 本次排程上下文
     * @param sku 候选SKU
     * @return 同一有效来源记录；非适用场景返回null
     */
    public static CxEmbryoLhTime resolveSource(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context)) {
            return null;
        }
        Date businessDate = Objects.nonNull(context.getCurrentScheduleDate())
                ? context.getCurrentScheduleDate() : context.getScheduleDate();
        return resolveSource(context, sku, Objects.isNull(businessDate) ? null
                : businessDate.toInstant().atZone(ZoneId.systemDefault()).toLocalDate());
    }

    /**
     * 按有效来源只读识别主窗口结构切换，供独立步骤冻结身份。
     * 供胚班在本窗口判定范围内时，不以普通续作正量或当天结构计划机台数阻断切换。
     * 窗口外来源及独立下一班继续使用原识别边界，普通提前生产资格由原入口独立判断。
     *
     * @param context 排程上下文
     * @param sku 候选SKU
     * @param currentDate 窗口外来源及独立下一班沿原规则核对的业务日
     * @return 有效的同一供胚来源；未满足对应场景资格时为空
     */
    public static CxEmbryoLhTime resolveSource(LhScheduleContext context, SkuScheduleDTO sku, LocalDate currentDate) {
        if (!isEnabled(context) || StructureTransferExemptionPolicy.shouldBypassStructureSwitch(context, sku)
                || context.isStructureSwitchSelectionProbe()
                || Objects.isNull(sku) || StringUtils.isEmpty(sku.getStructureName())) {
            return null;
        }
        if (!context.isIsolatedNextShiftPlan()) {
            CxEmbryoLhTime frozen = context.getStructureSwitchCandidateSourceMap()
                    .get(StructureSwitchCandidateScope.skuKey(sku));
            if (Objects.nonNull(frozen)) {
                return frozen;
            }
        }
        CxEmbryoLhTime source = context.getStructureSwitchSourceMap().get(sku.getStructureName());
        if (Objects.isNull(source) || Objects.isNull(source.getEarliestLhTime())) {
            return null;
        }
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(sku.getStructureName());
        if (Objects.nonNull(state) && Objects.equals(source.getId(), state.getSourceId())) {
            return source;
        }
        // 主窗口切换身份与提前生产资格分离；续作只参与后续分班计数，不取消切换来源。
        if (!context.isIsolatedNextShiftPlan() && Objects.nonNull(LhScheduleTimeUtil.resolveShiftByTime(
                StructureSwitchFirstShiftPolicy.decisionShifts(context), source.getEarliestLhTime()))) {
            return source;
        }
        // 本次未扩展窗口外来源和隔离下一班的准入，保留它们原有的识别条件。
        if (NewSpecEmbryoAvailableTimeResolver.isStructureScheduledInCurrentContinuation(context, sku)) {
            return null;
        }
        if (Objects.isNull(currentDate)) {
            return null;
        }
        LocalDate futureDate = EarlyProductionChecker.resolveFirstFuturePlanDate(context, sku, currentDate);
        if (EarlyProductionChecker.isStructureSwitchEarlyProduction(context, sku, currentDate, futureDate)) {
            return source;
        }
        // 时间轴顺延到有计划日后，仍使用本窗口此前的原始结构切换资格；只定位场景，不登记S0。
        if (Objects.isNull(context.getScheduleDate())) {
            return null;
        }
        LocalDate sourceDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        while (sourceDate.isBefore(currentDate)) {
            LocalDate sourceFutureDate = EarlyProductionChecker.resolveFirstFuturePlanDate(context, sku, sourceDate);
            if (EarlyProductionChecker.isStructureSwitchEarlyProduction(context, sku, sourceDate, sourceFutureDate)) {
                return source;
            }
            sourceDate = sourceDate.plusDays(1);
        }
        return null;
    }

    /**
     * 判断当前候选是否应跳过普通结构班次机台数门禁。
     *
     * <p>结构切换一旦取得有效来源，即使时间轴已从提前生产推进到正常资源竞争，仍由
     * 切换策略按规则班序接管，首两班执行专用名额，后续班校验实际日结构上限。结构收尾提前生产
     * 继续沿用既有专用准入，其他普通新增和普通提前生产保持原门禁不变。</p>
     *
     * @param context 排程上下文
     * @param sku 当前候选SKU
     * @param phase 当前排程阶段
     * @param earlyProductionDecision 当前提前生产准入结论
     * @return true-跳过普通结构班次门禁；false-继续执行普通结构班次门禁
     */
    public static boolean shouldSkipNormalStructureShiftLimit(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            DailySchedulePhase phase,
            EarlyProductionDecision earlyProductionDecision) {
        if (Objects.nonNull(resolveSource(context, sku))) {
            return true;
        }
        if (phase != DailySchedulePhase.EARLY_PRODUCTION
                || Objects.isNull(earlyProductionDecision)
                || !earlyProductionDecision.isEarlyProduction()
                || !earlyProductionDecision.isAllowed()) {
            return false;
        }
        return (StringUtils.equals(
                EarlyProductionDecision.SCENE_STRUCTURE_SWITCH,
                earlyProductionDecision.getSceneType())
                && !StructureTransferExemptionPolicy.shouldBypassStructureSwitch(context, sku))
                || StringUtils.equals(
                EarlyProductionDecision.SCENE_STRUCTURE_ENDING,
                earlyProductionDecision.getSceneType());
    }

    /**
     * 判断记录是否明确标记大换英寸。
     * @param source 有效供胚记录
     * @return 是否启用大换英寸规则
     */
    public static boolean isLargeInch(CxEmbryoLhTime source) {
        return Objects.nonNull(source) && Objects.equals(YES, source.getIsBigInchChange());
    }

    /**
     * 大换英寸候选统一按含首检的真实可开产时间计算；每台只在首次上机时叠加延迟。
     * @param context 排程上下文
     * @param sku 候选SKU
     * @param readyTime 原机台就绪时刻
     * @return 是否需要结构切换首次开产时间轴
     */
    public static boolean requiresLargeTimeline(LhScheduleContext context, SkuScheduleDTO sku, Date readyTime) {
        return Objects.nonNull(readyTime) && isLargeInch(resolveSource(context, sku));
    }

    /**
     * 按真实起止时间取得连续班次，跨日不按班别重新计数。
     * @param context 排程上下文
     * @return 按时间升序的完整窗口班次
     */
    public static List<LhShiftConfigVO> orderedShifts(LhScheduleContext context) {
        return context.getScheduleWindowShifts().stream().filter(Objects::nonNull)
                .sorted(Comparator.comparing(LhShiftConfigVO::getShiftStartDateTime))
                .collect(Collectors.toList());
    }

    /**
     * 在完整窗口内解析规则首班及分班名额允许的最早首检或生产时间，准备动作不随名额后移。
     * 未进入独立切换的普通入口继续执行有效供胚来源的新增名额，不授予普通准入豁免。
     *
     * @param context 排程上下文
     * @param sku 候选SKU
     * @param machineCode 候选物理机台或运行侧
     * @param requestedStart 首检或生产请求起点
     * @return 最早允许占用时间；非结构切换保持原值，窗口内无名额返回null
     */
    public static Date resolveEarliestOccupationTime(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode, Date requestedStart) {
        CxEmbryoLhTime source = resolveSource(context, sku);
        if (Objects.isNull(source) || Objects.isNull(requestedStart)) {
            // 普通入口仍须执行供胚新增名额，但不因此取得独立切换或普通结构名额豁免。
            return EmbryoSupplyNewMachineLimitPolicy.resolveEarliestOccupationTime(
                    context, sku, machineCode, requestedStart);
        }
        StructureSwitchFirstShiftDecision firstDecision =
                StructureSwitchFirstShiftPolicy.resolve(context, source, sku, machineCode);
        if (Objects.nonNull(firstDecision) && Objects.isNull(firstDecision.getFirstShift())) {
            return null;
        }
        Date notBefore = later(requestedStart, source.getEarliestLhTime());
        if (Objects.nonNull(firstDecision)) {
            notBefore = later(notBefore, firstDecision.getFirstShift().getShiftStartDateTime());
        }
        for (LhShiftConfigVO shift : orderedShifts(context)) {
            if (!notBefore.before(shift.getShiftEndDateTime())) {
                continue;
            }
            Date allowedStart = later(notBefore, shift.getShiftStartDateTime());
            StructureSwitchPlan candidate = createPlan(context, source, null, shift, requestedStart, allowedStart)
                    .withFirstShiftDecision(firstDecision);
            // 复用预演和提交的同一计数规则，首班一台、等结果第二班两台；单控按物理机台去重。
            StructureMachineLimitDecision decision = evaluate(context, candidate, sku, machineCode, null);
            if (Objects.isNull(decision)) {
                return allowedStart;
            }
        }
        return null;
    }

    /**
     * 复用候选的真实机台就绪时间形成供胚等待附件，正式接纳和回滚沿用备注生命周期。
     * 供胚与准备等约束可同时作用于空班，跨日尝试不以当前日首检探针截断前日等待。
     * 只读取已计算时间，不增加试排、结果遍历或资源查询。
     *
     * @param context 当前候选上下文
     * @param sku 当前物料状态
     * @param source 本轮有效结构切换来源
     * @param availability 含真实机台就绪及正式占用时刻的有效候选计划
     * @return 携带实际供胚等待证据的计划，无有效等待时复用原计划
     */
    public static NewSpecMachineAvailabilityPlan attachSupplyDelayEvidence(LhScheduleContext context,
            SkuScheduleDTO sku, CxEmbryoLhTime source, NewSpecMachineAvailabilityPlan availability) {
        if (source == null || source.getEarliestLhTime() == null || availability == null
                || !availability.isAvailable() || context.isStructureSwitchSelectionProbe()) {
            return availability;
        }
        Date machineReadyTime = availability.getMachineReadyTime();
        Date supplyTime = source.getEarliestLhTime();
        Date actualStart = availability.getProductionOccupationStartTime();
        if (machineReadyTime == null || !machineReadyTime.before(supplyTime)
                || actualStart == null || actualStart.before(supplyTime)) {
            return availability;
        }
        String machineCode = availability.getMachine().getMachineCode();
        // 局部域只附着到本候选；未选中、提交失败或快照回滚均不会发布到最终结果。
        try (LhShiftRemarkRuntime.Scope scope = context.getShiftRemarkRuntime().openScope(sku, machineCode)) {
            context.getShiftRemarkRuntime().record(LhShiftDelayReason.STRUCTURE_SWITCH_SUPPLY_TIME,
                    "STRUCTURE_SWITCH_SUPPLY_TIME", machineCode, sku, machineReadyTime, supplyTime,
                    "sourceId=" + source.getId() + ",structure=" + source.getNextStructureName());
            return availability.withDelayEvidence(scope.freeze());
        }
    }

    /**
     * 构建冻结提案，普通结构切换不修改原首检和生产时刻。
     * @param context 排程上下文
     * @param source 已匹配记录
     * @param inspection 首检计划
     * @param formalShift 正式生产班次
     * @param baseStart 未叠加延迟的起点
     * @param productionStart 正式生产起点
     * @return 切换计划；无正量落点时返回null
     */
    public static StructureSwitchPlan createPlan(LhScheduleContext context, CxEmbryoLhTime source,
            FirstInspectionAllocationPlan inspection, LhShiftConfigVO formalShift,
            Date baseStart, Date productionStart) {
        if (!isEnabled(context) || (source != null
                && StructureTransferExemptionPolicy.isTransferStructure(context, source.getNextStructureName()))) {
            return null;
        }
        LhShiftConfigVO first = formalShift;
        if (Objects.nonNull(inspection) && inspection.isValid() && inspection.getInspectionQty() > 0) {
            first = inspection.getShiftAllocations().stream().filter(item -> item.getQuantity() > 0)
                    .map(FirstInspectionShiftAllocation::getShift)
                    .min(Comparator.comparing(LhShiftConfigVO::getShiftStartDateTime)).orElse(formalShift);
        }
        if (Objects.isNull(source) || Objects.isNull(first)) {
            return null;
        }
        // 实际首产班保护跨班首检；规则S0/S1由独立判定附加，P0仍按本候选正式生产定位。
        LhShiftConfigVO bulk = null;
        if (isLargeInch(source)) {
            bulk = Objects.nonNull(formalShift) ? formalShift : first;
        }
        return new StructureSwitchPlan(source, first, bulk, baseStart, productionStart, inspection, false);
    }

    /**
     * 在原首检生产计划上附加规则首班，实际首产班和P0保持各自含义。
     *
     * @param context 本批上下文
     * @param source 供胚来源
     * @param inspection 首检分摊
     * @param formalShift 正式生产班
     * @param baseStart 原始基准起点
     * @param productionStart 正式生产起点
     * @param sku 当前候选SKU
     * @param machineCode 运行态机台编码
     * @return 含首班判定的计划，无实际量落点时为空
     */
    public static StructureSwitchPlan createPlan(LhScheduleContext context, CxEmbryoLhTime source,
            FirstInspectionAllocationPlan inspection, LhShiftConfigVO formalShift, Date baseStart,
            Date productionStart, SkuScheduleDTO sku, String machineCode) {
        StructureSwitchPlan plan = createPlan(context, source, inspection, formalShift, baseStart, productionStart);
        return Objects.isNull(plan) ? null : plan.withFirstShiftDecision(
                StructureSwitchFirstShiftPolicy.resolve(context, source, sku, machineCode));
    }

    /**
     * 读取已提交的共享规则首班，未提交时使用候选判定，适用范围外沿用实际首产班。
     *
     * @param context 本批运行态
     * @param plan 候选冻结提案
     * @return 规则首班，无法合法认定时为空
     */
    public static LhShiftConfigVO resolveFirstShift(LhScheduleContext context, StructureSwitchPlan plan) {
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap()
                .get(plan.getSource().getNextStructureName());
        StructureSwitchFirstShiftDecision decision = Objects.nonNull(state)
                && Objects.equals(state.getSourceId(), plan.getSource().getId())
                && Objects.nonNull(state.getFirstShiftDecision())
                ? state.getFirstShiftDecision() : plan.getFirstShiftDecision();
        return Objects.isNull(decision) ? plan.getFirstQuantityShift() : decision.getFirstShift();
    }

    /**
     * 获取S0后紧邻的班次，不跳过零产能班次。
     * @param context 排程上下文
     * @param firstShiftStart S0开始时间
     * @return 紧邻班次，超出窗口返回null
     */
    public static LhShiftConfigVO nextShift(LhScheduleContext context, Date firstShiftStart) {
        return orderedShifts(context).stream().filter(shift -> shift.getShiftStartDateTime().after(firstShiftStart))
                .findFirst().orElse(null);
    }

    /**
     * 生成大换英寸含首检的首次开产时间轴；首检仍使用现有数量、时长和设备产能校验。
     * @param context 排程上下文
     * @param sku 候选SKU
     * @param machineCode 机台编码
     * @param readyTime 设备及准备完成时间
     * @param changeStart 换模开始
     * @param changeEnd 换模总时长结束（包含首检）
     * @param capacity 运行态班产
     * @param remaining 当前可消费量
     * @param scheduleType 原排程类型
     * @param capacityResolver 现有首检设备容量校验器
     * @return 合法冻结时间轴；首检不能完整落入窗口或设备容量不足时返回null
     */
    public static FirstInspectionTimelinePlan buildLargeTimeline(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode, Date readyTime, Date changeStart, Date changeEnd, int capacity,
            int remaining, String scheduleType,
            Function<FirstInspectionAllocationPlan, Map<Integer, Integer>> capacityResolver) {
        return buildLargeTimeline(context, sku, machineCode, readyTime, changeStart, changeEnd, capacity,
                remaining, scheduleType, null, capacityResolver);
    }

    /**
     * 在现有硬性开产门禁之后构建大换英寸时间轴。
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param machineCode 机台
     * @param readyTime 设备就绪
     * @param changeStart 换模开始
     * @param changeEnd 换模完成
     * @param capacity 班产
     * @param remaining 可消费量
     * @param scheduleType 排程类型
     * @param inspectionNotBeforeTime 现有SKU、结构占用及释放门禁
     * @param capacityResolver 原设备产能校验
     * @return 合法冻结时间轴，不可落地返回null
     */
    public static FirstInspectionTimelinePlan buildLargeTimeline(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode, Date readyTime, Date changeStart, Date changeEnd, int capacity,
            int remaining, String scheduleType,
            Date inspectionNotBeforeTime, Function<FirstInspectionAllocationPlan, Map<Integer, Integer>> capacityResolver) {
        CxEmbryoLhTime source = resolveSource(context, sku);
        if (!isLargeInch(source)) {
            return null;
        }
        List<LhShiftConfigVO> shifts = orderedShifts(context);
        // 按真实班次有限枚举，使倒推时长与最终首检归属自洽，避免4条倒推后按2条执行。
        FirstInspectionAllocationPlan inspection = resolveLargeInspectionPlan(context, sku, machineCode,
                readyTime, changeStart, changeEnd, capacity, remaining, scheduleType, inspectionNotBeforeTime);
        if (Objects.isNull(inspection)) {
            return null;
        }
        Date inspectionStart = inspection.getInspectionStartTime();
        Date machineStart = resolveLargeMachineStart(readyTime, changeStart, changeEnd,
                inspection.getInspectionDurationSeconds());
        Date baseStart = later(machineStart, source.getEarliestLhTime());
        Date formulaStart = later(resolveLargeFormulaStart(context, machineStart), source.getEarliestLhTime());
        inspection = FirstInspectionAllocationUtil.buildPlan(context, sku, shifts, changeEnd,
                inspectionStart, capacity, remaining, scheduleType, machineCode, capacityResolver.apply(inspection),
                FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY);
        if (!inspection.isValid() || inspection.getInspectionQty() <= 0) {
            return null;
        }
        Date formalStart = later(changeEnd, inspection.getInspectionEndTime());
        LhShiftConfigVO formalShift = FirstInspectionQtyUtil.resolveAttributionShift(shifts, formalStart);
        LhShiftConfigVO occupationShift = FirstInspectionQtyUtil.resolveAttributionShift(shifts, inspectionStart);
        StructureSwitchPlan preliminary = createPlan(context, source, inspection, formalShift, baseStart, formalStart,
                sku, machineCode);
        LhShiftConfigVO firstShift = preliminary.getFirstQuantityShift();
        StructureSwitchPlan plan = new StructureSwitchPlan(source, firstShift, preliminary.getFirstBatchShift(),
                baseStart, formalStart, inspection, true, preliminary.getFirstShiftDecision());
        log.info("结构切换含首检时间轴, sourceId={}, structure={}, sku={}, machine={}, changeStart={}, changeEnd={}, "
                        + "machineStart={}, embryoTime={}, formulaStart={}, inspectionStart={}, formalStart={}, firstShift={}",
                source.getId(), source.getNextStructureName(), sku.getMaterialCode(), machineCode, changeStart, changeEnd,
                machineStart, source.getEarliestLhTime(), formulaStart, inspectionStart, formalStart, firstShift.getShiftIndex());
        return FirstInspectionTimelinePlan.of(inspection, FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY,
                "设备首检起点加延迟后与供胚取晚，名额只后移生产，首检包含在班次总量内",
                changeStart, changeEnd, inspectionStart, formalStart, formalShift, occupationShift).withStructureSwitchPlan(plan);
    }

    /**
     * 解析数量、计数班次和公式起点一致的最早首检计划；每个真实班次至多试算一次。
     * @param context 排程上下文
     * @param sku 结构切换SKU
     * @param machineCode 候选机台
     * @param readyTime 额外设备准备下限
     * @param changeStart 已校验的切换开始时间
     * @param changeEnd 已校验的切换完成时间
     * @param capacity 运行态班产
     * @param remaining 当前可消费量
     * @param scheduleType 原排产类型
     * @param notBefore 首检或生产的既有门禁
     * @return 自洽且完整落在窗口内的计划；不存在合法班次时返回null
     */
    private static FirstInspectionAllocationPlan resolveLargeInspectionPlan(LhScheduleContext context,
            SkuScheduleDTO sku, String machineCode, Date readyTime, Date changeStart, Date changeEnd,
            int capacity, int remaining, String scheduleType, Date notBefore) {
        List<LhShiftConfigVO> shifts = orderedShifts(context);
        Date embryoTime = resolveSource(context, sku).getEarliestLhTime();
        for (LhShiftConfigVO shift : shifts) {
            if (!changeStart.before(shift.getShiftEndDateTime())
                    || FirstInspectionQtyUtil.isTrialTimeBasedFirstInspection(context, sku, shift, scheduleType)) {
                continue;
            }
            int sequence = FirstInspectionQtyUtil.resolveNextFirstInspectionSequence(context, shift);
            int inspectionQty = Math.min(Math.max(0, remaining), Math.max(0,
                    FirstInspectionQtyUtil.resolveAdjustedFirstInspectionQty(context, sequence, machineCode, false)));
            long duration = FirstInspectionAllocationUtil.resolveInspectionDurationSeconds(inspectionQty,
                    ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift), capacity);
            if (duration <= 0L) {
                continue;
            }
            Date machineStart = resolveLargeMachineStart(readyTime, changeStart, changeEnd, duration);
            Date formulaStart = later(resolveLargeFormulaStart(context, machineStart), embryoTime);
            // 名额和计数班次都只抬高起点，不能在顺延后的班次重新追加一小时。
            Date requestedStart = later(later(formulaStart, notBefore), shift.getShiftStartDateTime());
            if (!requestedStart.before(shift.getShiftEndDateTime())) {
                continue;
            }
            Date allowedStart = resolveEarliestOccupationTime(context, sku, machineCode, requestedStart);
            if (Objects.isNull(allowedStart) || !allowedStart.before(shift.getShiftEndDateTime())) {
                continue;
            }
            FirstInspectionAllocationPlan inspection = FirstInspectionAllocationUtil.buildPlan(context, sku,
                    shifts, changeEnd, allowedStart, capacity, remaining, scheduleType, machineCode, null,
                    FirstInspectionTimingMode.START_AT_OCCUPATION_BOUNDARY);
            if (inspection.isValid() && inspection.getInspectionDurationSeconds() == duration
                    && Objects.equals(shift.getShiftIndex(), inspection.getCountingShift().getShiftIndex())) {
                return inspection;
            }
        }
        return null;
    }

    /**
     * 从切换总时长倒推实际首检可开始时间，同时保留晚于切换的设备准备约束。
     * @param readyTime 额外设备准备时间
     * @param changeStart 切换开始时间
     * @param changeEnd 包含首检的切换完成时间
     * @param durationSeconds 最终计数班次对应的首检时长
     * @return 机台真实可开始首检的下限
     */
    private static Date resolveLargeMachineStart(Date readyTime, Date changeStart, Date changeEnd, long durationSeconds) {
        Date machineStart = later(changeStart,
                new Date(changeEnd.getTime() - TimeUnit.SECONDS.toMillis(durationSeconds)));
        return Objects.nonNull(readyTime) && readyTime.after(changeEnd) ? later(machineStart, readyTime) : machineStart;
    }

    /**
     * 仅在设备首检下限上应用一次大换英寸延迟；调用方再与供胚时间取晚。
     * @param context 参数快照
     * @param baseStart 设备可开始首检的起点
     * @return 含首检的公式起点
     */
    private static Date resolveLargeFormulaStart(LhScheduleContext context, Date baseStart) {
        int delay = Objects.isNull(context.getScheduleConfig()) ? LhScheduleConstant.LARGE_INCH_FIRST_BATCH_DELAY_HOURS
                : context.getScheduleConfig().getLargeInchFirstBatchDelayHours();
        return new Date(baseStart.getTime() + TimeUnit.HOURS.toMillis(delay));
    }

    /**
     * 给普通结构切换计划附加状态，不改变任何原时间轴。
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param availability 原可用性计划
     * @return 携带切换元数据的计划或原非适用计划
     */
    public static NewSpecMachineAvailabilityPlan attachPlan(LhScheduleContext context, SkuScheduleDTO sku,
            NewSpecMachineAvailabilityPlan availability) {
        if (!isEnabled(context)) {
            return availability;
        }
        CxEmbryoLhTime source = resolveSource(context, sku);
        if (Objects.isNull(source) || Objects.isNull(availability) || !availability.isAvailable()
                || Objects.nonNull(availability.getStructureSwitchPlan())) {
            return availability;
        }
        StructureSwitchPlan plan = createPlan(context, source, availability.getFirstInspectionPlan(),
                availability.getFormalTargetShift(), availability.getMachineReadyTime(),
                availability.getFormalAvailableProductionTime());
        if (Objects.isNull(plan)) {
            return availability;
        }
        plan = plan.withFirstShiftDecision(StructureSwitchFirstShiftPolicy.resolve(context, source, sku,
                availability.getMachine().getMachineCode()));
        FirstInspectionTimelinePlan timeline = availability.getFirstInspectionTimelinePlan();
        if (Objects.isNull(timeline)) {
            timeline = FirstInspectionTimelinePlan.of(availability.getFirstInspectionPlan(),
                    FirstInspectionTimingMode.INCLUDED_IN_CHANGEOVER, "沿用普通结构切换时间轴",
                    availability.getChangeoverStartTime(), availability.getChangeoverEndTime(),
                    availability.getMachineReadyTime(), availability.getFormalAvailableProductionTime(),
                    availability.getFormalTargetShift(), availability.getProductionOccupationShift());
        }
        return availability.withFirstInspectionTimelinePlan(timeline.withStructureSwitchPlan(plan));
    }

    /**
     * 获取结构切换首班上限，仅明确非等结果使用本批配置，其他标识保持原规则。
     *
     * @param context 本批次配置上下文
     * @param waitNotify 同一来源的等结果标识
     * @return 规则首班物理机台数上限
     */
    public static int resolveFirstShiftMachineLimit(LhScheduleContext context, Integer waitNotify) {
        if (!Objects.equals(0, waitNotify)) {
            return FIRST_SHIFT_LIMIT;
        }
        return Objects.isNull(context.getScheduleConfig())
                ? LhScheduleConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT
                : context.getScheduleConfig().getStructureSwitchNoWaitFirstShiftMachineLimit();
    }

    /**
     * 读取结构切换专用分班上限，普通供胚入口继续使用无上下文的原规则。
     *
     * @param context 本批次配置上下文
     * @param waitNotify 同一来源的等结果标识
     * @param shiftOffset 相对规则首班的连续班次偏移
     * @return 当前班专用上限，最大整数表示不附加限制
     */
    public static int shiftLimit(LhScheduleContext context, Integer waitNotify, int shiftOffset) {
        return shiftOffset == 0 ? resolveFirstShiftMachineLimit(context, waitNotify)
                : shiftLimit(waitNotify, shiftOffset);
    }

    /**
     * 返回临时分班上限，恢复正常使用最大值表示不增加限制。
     * @param waitNotify 等结果标识，空按不等结果
     * @param shiftOffset 距离S0的连续班次偏移
     * @return 附加上限
     */
    public static int shiftLimit(Integer waitNotify, int shiftOffset) {
        if (shiftOffset == 0) {
            return FIRST_SHIFT_LIMIT;
        }
        return shiftOffset == 1 && Objects.equals(YES, waitNotify) ? SECOND_SHIFT_LIMIT : Integer.MAX_VALUE;
    }

    /**
     * 按共享规则首班校验完整计划覆盖的受限班次，适用范围外沿用历史实际首产规则。
     *
     * @param context 排程上下文
     * @param plan 冻结切换计划
     * @param machineCode 候选机台
     * @param actualQuantities 实际数量；预演为空时核验首检和正式开始覆盖的受限班次
     * @return 拒绝原因；空值表示通过
     */
    public static String validate(LhScheduleContext context, StructureSwitchPlan plan, String machineCode,
            Map<Integer, Integer> actualQuantities) {
        return validate(context, plan, null, machineCode, actualQuantities);
    }

    /**
     * 按完整SKU身份校验结构切换分班数量，供换活字块和正式结果复核共用。
     *
     * @param context 排程上下文
     * @param plan 冻结切换计划
     * @param sku 当前候选或实际结果的SKU身份
     * @param machineCode 候选机台编码
     * @param actualQuantities 实际数量；预演传null
     * @return 拒绝原因；通过返回null
     */
    public static String validate(LhScheduleContext context, StructureSwitchPlan plan, SkuScheduleDTO sku,
            String machineCode, Map<Integer, Integer> actualQuantities) {
        StructureMachineLimitDecision decision = evaluate(context, plan, sku, machineCode, actualQuantities);
        return Objects.isNull(decision) ? null : decision.getReason();
    }

    /**
     * 返回真实拒绝班次的准入决策，供现有候选失败键及日志复用。
     * 只检查本提案实际占用的受限班次，既有续作超限不阻断无本班增量的后续生产。
     *
     * @param context 排程上下文
     * @param plan 冻结切换计划
     * @param sku 当前SKU
     * @param machineCode 物理机台或运行侧
     * @param actualQuantities 实际数量，预演为空
     * @return 拒绝决策；通过返回null
     */
    public static StructureMachineLimitDecision evaluate(LhScheduleContext context, StructureSwitchPlan plan,
            SkuScheduleDTO sku, String machineCode, Map<Integer, Integer> actualQuantities) {
        return evaluate(context, plan, sku, machineCode, actualQuantities, true);
    }

    /**
     * 核对专用班次及当前动作的后续班次上限。回看历史行时只核对专用名额，
     * 避免后提交的豁免机台反向否决已成功的普通动作。
     *
     * @param context 当前排程上下文
     * @param plan 冻结提案
     * @param sku 候选物料身份
     * @param machineCode 机台编号
     * @param actualQuantities 当前动作实际占用班量，预演时为空
     * @param checkDailyLimit 是否复核本次动作的普通日上限
     * @return 拒绝明细，通过时为空
     */
    private static StructureMachineLimitDecision evaluate(LhScheduleContext context, StructureSwitchPlan plan,
            SkuScheduleDTO sku, String machineCode, Map<Integer, Integer> actualQuantities, boolean checkDailyLimit) {
        if (!isEnabled(context)) {
            return null;
        }
        if (Objects.isNull(plan)) {
            return null;
        }
        String structure = plan.getSource().getNextStructureName();
        if (StructureTransferExemptionPolicy.isTransferStructure(context, structure)) {
            return null;
        }
        LhShiftConfigVO ruleFirst = resolveFirstShift(context, plan);
        if (Objects.isNull(ruleFirst)) {
            return rejectedFirstShift(context, plan, sku, machineCode, plan.getFirstShiftDecision().getReason());
        }
        Date anchor = ruleFirst.getShiftStartDateTime();
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(structure);
        if (Objects.nonNull(state) && Objects.equals(state.getSourceId(), plan.getSource().getId())
                && Objects.isNull(plan.getFirstShiftDecision())
                && (Objects.nonNull(actualQuantities) || state.getFirstShiftStart().before(anchor))) {
            anchor = state.getFirstShiftStart();
        }
        LhShiftConfigVO secondShift = Objects.nonNull(state) && Objects.equals(anchor, state.getFirstShiftStart())
                ? state.getSecondShift() : nextShift(context, anchor);
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        boolean hasActualQuantity = Objects.nonNull(actualQuantities)
                && actualQuantities.values().stream().anyMatch(quantity -> quantity > 0);
        FirstInspectionAllocationPlan inspection = plan.getInspectionPlan();
        List<LhShiftConfigVO> shifts = orderedShifts(context);
        LhShiftConfigVO formalShift = LhScheduleTimeUtil.resolveShiftByTime(shifts, plan.getProductionStart());
        for (LhShiftConfigVO shift : shifts) {
            boolean occupies = Objects.nonNull(actualQuantities)
                    ? actualQuantities.getOrDefault(shift.getShiftIndex(), 0) > 0
                    || (hasActualQuantity && Objects.nonNull(inspection) && inspection.isSingleShiftQuantity()
                    && inspection.hasActualOccupation(shift.getShiftIndex()))
                    : occupies(plan, shift);
            if (Objects.nonNull(plan.getFirstShiftDecision()) && occupies
                    && shift.getShiftStartDateTime().before(anchor)) {
                return rejectedFirstShift(context, plan, sku, machineCode, "首检或生产早于规则首班");
            }
            int offset = SECOND_SHIFT_LIMIT;
            if (Objects.equals(shift.getShiftStartDateTime(), anchor)) {
                offset = 0;
            } else if (Objects.nonNull(secondShift)
                    && Objects.equals(shift.getShiftStartDateTime(), secondShift.getShiftStartDateTime())) {
                offset = FIRST_SHIFT_LIMIT;
            }
            int limit = shiftLimit(context, plan.getSource().getIsWaitNotify(), offset);
            if (!occupies) {
                continue;
            }
            boolean ordinaryLimit = limit == Integer.MAX_VALUE;
            if (ordinaryLimit) {
                // 预演只核对首检和开产实际占用，续排和提交以本次正量补核后续班。
                if (!checkDailyLimit || context.isIsolatedNextShiftPlan() || sku == null
                        || (actualQuantities == null && !Objects.equals(shift, formalShift)
                        && (inspection == null || !inspection.hasActualOccupation(shift.getShiftIndex())))
                        || PreviousAlternateStructureLimitExemptionPolicy.resolvePlan(context, sku, machineCode) != null
                        || PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)) {
                    continue;
                }
                LocalDate date = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
                limit = context.getStructurePlanMachineCount(date, structure);
                if (limit <= 0) {
                    EarlyProductionRuntimePlan runtime = context.getEarlyProductionRuntimePlan(sku);
                    LocalDate sourceDate = runtime != null ? runtime.getFuturePlanDate()
                            : EarlyProductionChecker.resolveFirstFuturePlanDate(context, sku, date);
                    limit = EarlyProductionChecker.resolveEffectiveStructurePlanMachineCount(context, sku, date, sourceDate);
                    if (limit <= 0) {
                        return new StructureMachineLimitDecision(true, false, DailySchedulePhase.NORMAL_RESOURCE_COMPETITION,
                                date, shift.getShiftIndex(), shift.getShiftStartDateTime(), shift.getShiftEndDateTime(),
                                machineCode, physical, sku.getMaterialCode(), structure, sourceDate,
                                java.util.Collections.emptySet(), java.util.Collections.emptySet(), 0, limit,
                                "结构切换后续班无有效结构计划机台数", StructureLimitRejectionCode.NO_STRUCTURE_PLAN);
                    }
                }
            }
            Set<String> machines = resolveOccupiedPhysicalMachines(context, structure, shift);
            int scheduledCount = machines.size();
            boolean candidateExempt = Objects.nonNull(sku)
                    && EmbryoEndingStructureMachineExemptionPolicy.isExempt(context, structure,
                    sku.getEmbryoCode(), sku.getStructureName(), shift);
            if (!candidateExempt) {
                machines.add(physical);
            }
            // 成型收尾豁免仅作用于数量，不改变上方规则首班及首检/生产不得提前的约束。
            boolean allowed = candidateExempt || machines.size() <= limit;
            log.info("结构切换分班准入, sourceId={}, structure={}, machine={}, waitNotify={}, largeInch={}, "
                            + "S0={}, P0={}, targetShift={}, scheduledCount={}, limit={}, allowed={}, "
                            + "embryoCode={}, candidateExempt={}",
                    plan.getSource().getId(), structure, machineCode,
                    Objects.equals(YES, plan.getSource().getIsWaitNotify()) ? YES : 0,
                    isLargeInch(plan.getSource()) ? YES : 0, anchor,
                    Objects.isNull(plan.getFirstBatchShift()) ? null : plan.getFirstBatchShift().getShiftStartDateTime(),
                    shift.getShiftIndex(), scheduledCount, limit, allowed,
                    Objects.isNull(sku) ? null : sku.getEmbryoCode(), candidateExempt);
            if (!allowed) {
                if (Objects.nonNull(sku)) {
                    Date occupationStart = plan.getProductionStart();
                    if (inspection != null && inspection.getInspectionQty() > 0) {
                        occupationStart = inspection.getInspectionStartTime();
                    }
                    Date rejectedStart = later(occupationStart, shift.getShiftStartDateTime());
                    context.getShiftRemarkRuntime().record(
                            ordinaryLimit ? LhShiftDelayReason.STRUCTURE_MACHINE_QUOTA
                                    : LhShiftDelayReason.forStructureSwitch(plan.getSource().getIsWaitNotify()),
                            ordinaryLimit ? "NORMAL_STRUCTURE_MACHINE_QUOTA" : "STRUCTURE_SWITCH_MACHINE_QUOTA", machineCode, sku, rejectedStart,
                            shift.getShiftEndDateTime(), "count=" + machines.size() + ",limit=" + limit);
                }
                String reason = new StringBuilder(SHIFT_LIMIT_REJECTION_PREFIX).append("，结构=").append(structure)
                        .append("，班次=").append(shift.getShiftIndex()).append("，已排=").append(scheduledCount)
                        .append("，合计=").append(machines.size()).append("，上限=").append(limit).toString();
                return new StructureMachineLimitDecision(true, false, DailySchedulePhase.EARLY_PRODUCTION,
                        shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate(),
                        shift.getShiftIndex(), shift.getShiftStartDateTime(), shift.getShiftEndDateTime(),
                        machineCode, physical, Objects.isNull(sku) ? null : sku.getMaterialCode(), structure,
                        null, machines, machines, machines.size() - scheduledCount, limit, reason,
                        StructureLimitRejectionCode.MACHINE_COUNT_LIMIT);
            }
        }
        return null;
    }

    /**
     * 汇总切换受限班次的物理机台，续作与新增共用名额，保留原成型收尾豁免。
     * 正式提交尚未刷新索引时合并真实正量，返回独立集合供准入及备注归因只读试算。
     *
     * @param context 当前索引和真实结果
     * @param structure 后结构名称
     * @param shift 受限班次
     * @return 已占用的物理机台集合，L/R及跨SKU按物理机去重
     */
    public static Set<String> resolveOccupiedPhysicalMachines(LhScheduleContext context, String structure,
            LhShiftConfigVO shift) {
        Set<String> machines = new LinkedHashSet<>(8);
        if (Objects.nonNull(context.getStructureShiftInMachineIndex())) {
            machines.addAll(context.getStructureShiftInMachineIndex()
                    .resolveInMachinePhysicalCodes(structure, shift.getShiftIndex()));
        }
        context.getScheduleResultList().stream()
                .filter(result -> StringUtils.equals(structure, result.getStructureName()))
                .filter(result -> FirstInspectionQtyUtil.hasProductionOccupation(context, result, shift.getShiftIndex()))
                .filter(result -> !EmbryoEndingStructureMachineExemptionPolicy.isExempt(context, structure,
                        result.getEmbryoCode(), result.getStructureName(), shift))
                .map(result -> LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))
                .forEach(machines::add);
        return machines;
    }

    /**
     * 生成首班无合法落点或提案提前的拒绝，沿用当前组合失败及完整回滚流程。
     *
     * @param context 本批上下文
     * @param plan 冻结提案
     * @param sku 当前候选，提交校验时可为空
     * @param machineCode 运行态机台
     * @param reason 拒绝依据
     * @return 当前组合的拒绝决策
     */
    private static StructureMachineLimitDecision rejectedFirstShift(LhScheduleContext context,
            StructureSwitchPlan plan, SkuScheduleDTO sku, String machineCode, String reason) {
        LhShiftConfigVO shift = plan.getFirstQuantityShift();
        Set<String> machines = java.util.Collections.emptySet();
        return new StructureMachineLimitDecision(true, false, DailySchedulePhase.EARLY_PRODUCTION,
                shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate(),
                shift.getShiftIndex(), shift.getShiftStartDateTime(), shift.getShiftEndDateTime(), machineCode,
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                Objects.isNull(sku) ? null : sku.getMaterialCode(), plan.getSource().getNextStructureName(),
                null, machines, machines, 0, 0, "结构切换首班判定拒绝，" + reason,
                StructureLimitRejectionCode.FIRST_SHIFT_UNAVAILABLE);
    }

    /**
     * 判断预演在受限班次是否上机；纯准备不计数。
     * @param plan 冻结计划
     * @param shift 目标班次
     * @return 是否有首检或批量计划
     */
    private static boolean occupies(StructureSwitchPlan plan, LhShiftConfigVO shift) {
        FirstInspectionAllocationPlan inspection = plan.getInspectionPlan();
        if (inspection != null && ((inspection.isSingleShiftQuantity() && inspection.getInspectionQty() > 0
                && inspection.hasActualOccupation(shift.getShiftIndex()))
                || inspection.getShiftAllocations().stream().anyMatch(item -> item.getQuantity() > 0
                && Objects.equals(item.getShift().getShiftIndex(), shift.getShiftIndex())))) {
            return true;
        }
        return Objects.nonNull(plan.getProductionStart())
                && plan.getProductionStart().before(shift.getShiftEndDateTime());
    }

    /**
     * 从当前有效结果重建实际首产状态，规则首班保留首个成功组合的冻结判定。
     * 全部正量被移除时清理本窗状态；失败提交由既有快照恢复原状态。
     *
     * @param context 本批上下文
     */
    public static void rebuildCommittedState(LhScheduleContext context) {
        if (!isEnabled(context)) {
            return;
        }
        Map<String, StructureSwitchRuntimeState> states = new LinkedHashMap<>(context.getStructureSwitchBaselineRuntimeMap());
        Map<LhScheduleResult, StructureSwitchPlan> resultPlans = context.getStructureSwitchResultPlanMap();
        List<LhScheduleResult> results = context.getScheduleResultList().stream()
                .filter(result -> resultPlans.containsKey(result))
                .collect(Collectors.toList());
        // 规则首班按成功提交顺序冻结；扩机参照SKU继续使用原最早真实开产时间排序。
        Map<String, StructureSwitchFirstShiftDecision> firstDecisions = new LinkedHashMap<>(16);
        for (LhScheduleResult result : results) {
            StructureSwitchPlan plan = resultPlans.get(result);
            if (Objects.isNull(plan) || orderedShifts(context).stream()
                    .noneMatch(shift -> FirstInspectionQtyUtil.hasProductionOccupation(
                            context, result, shift.getShiftIndex()))) {
                continue;
            }
            String structure = plan.getSource().getNextStructureName();
            StructureSwitchRuntimeState previous = context.getStructureSwitchRuntimeMap().get(structure);
            StructureSwitchFirstShiftDecision decision = Objects.nonNull(previous)
                    && Objects.equals(previous.getSourceId(), plan.getSource().getId())
                    && Objects.nonNull(previous.getFirstShiftDecision())
                    ? previous.getFirstShiftDecision() : plan.getFirstShiftDecision();
            if (Objects.nonNull(decision)) {
                firstDecisions.putIfAbsent(structure, decision);
            }
        }
        results.sort(Comparator.comparing(result -> firstActualTime(context, result)));
        for (LhScheduleResult result : results) {
            StructureSwitchPlan plan = resultPlans.get(result);
            if (Objects.isNull(plan)) {
                continue;
            }
            LhShiftConfigVO actualFirst = orderedShifts(context).stream()
                    .filter(shift -> FirstInspectionQtyUtil.hasProductionOccupation(
                            context, result, shift.getShiftIndex()))
                    .findFirst().orElse(null);
            if (Objects.isNull(actualFirst)) {
                continue;
            }
            String structure = plan.getSource().getNextStructureName();
            StructureSwitchRuntimeState existing = states.get(structure);
            StructureSwitchRuntimeState previous = context.getStructureSwitchRuntimeMap().get(structure);
            StructureSwitchFirstShiftDecision decision = firstDecisions.get(structure);
            if (Objects.nonNull(decision) && Objects.isNull(decision.getFirstShift())) {
                continue;
            }
            Date actualStart = actualFirst.getShiftStartDateTime();
            boolean earlier = Objects.isNull(existing) || actualStart.before(existing.getActualFirstShiftStart());
            if (Objects.isNull(existing) || (earlier && Objects.isNull(decision))) {
                Date anchor = Objects.isNull(decision) ? actualStart : decision.getFirstShift().getShiftStartDateTime();
                LhShiftConfigVO second = Objects.nonNull(previous)
                        && Objects.equals(anchor, previous.getFirstShiftStart())
                        ? previous.getSecondShift() : nextShift(context, anchor);
                states.put(structure, new StructureSwitchRuntimeState(plan.getSource().getId(), anchor, second,
                        result.getMaterialCode(), result.getProductStatus(), result.getEmbryoCode(),
                        decision, actualStart));
            } else if (earlier) {
                states.put(structure, new StructureSwitchRuntimeState(existing.getSourceId(),
                        existing.getFirstShiftStart(),
                        existing.getSecondShift(), existing.getMaterialCode(), existing.getProductStatus(),
                        existing.getEmbryoCode(), existing.getFirstShiftDecision(), actualStart));
            }
        }
        context.setStructureSwitchRuntimeMap(states);
    }

    /**
     * 独立下一班已取得真实相邻班次时，补齐原窗口末班S0的S1身份。
     * @param state 原窗口已提交首班
     * @param endingShift 原窗口末班
     * @param adjacentShift 已由班次服务解析的紧邻下一班
     * @return 原状态或补齐相邻班次的新状态，不修改原窗口
     */
    public static StructureSwitchRuntimeState withAdjacentShift(StructureSwitchRuntimeState state,
            LhShiftConfigVO endingShift, LhShiftConfigVO adjacentShift) {
        if (Objects.nonNull(state.getSecondShift())
                || !Objects.equals(state.getFirstShiftStart(), endingShift.getShiftStartDateTime())) {
            return state;
        }
        return new StructureSwitchRuntimeState(state.getSourceId(), state.getFirstShiftStart(), adjacentShift,
                state.getMaterialCode(), state.getProductStatus(), state.getEmbryoCode(),
                state.getFirstShiftDecision(), state.getActualFirstShiftStart());
    }

    /**
     * 获取首个正量的真实起点，用于首班SKU参照的稳定选择。
     * @param context 排程上下文
     * @param result 已提交结果
     * @return 首个生产时间；无正量排在最后
     */
    private static Date firstActualTime(LhScheduleContext context, LhScheduleResult result) {
        FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
        if (Objects.nonNull(inspection) && inspection.isValid() && inspection.getInspectionQty() > 0
                && ShiftFieldUtil.resolveScheduledQty(result) > 0) {
            return inspection.getInspectionStartTime();
        }
        for (LhShiftConfigVO shift : orderedShifts(context)) {
            if (FirstInspectionQtyUtil.hasProductionOccupation(
                            context, result, shift.getShiftIndex())) {
                Date start = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
                return Objects.nonNull(start) ? start : shift.getShiftStartDateTime();
            }
        }
        return new Date(Long.MAX_VALUE);
    }

    /**
     * 大换英寸保留本候选首检及普通生产所涉及的提交班次，仍只取完整排程窗口内班次。
     * @param context 排程上下文
     * @param availability 冻结计划
     * @param original 原业务日窗口
     * @return 原窗口或扩展到P0的窗口
     */
    public static List<LhShiftConfigVO> resolveCommitShifts(LhScheduleContext context,
            NewSpecMachineAvailabilityPlan availability, List<LhShiftConfigVO> original) {
        if (!isEnabled(context)) {
            return original;
        }
        StructureSwitchPlan plan = Objects.isNull(availability) ? null : availability.getStructureSwitchPlan();
        if (Objects.isNull(plan) || !plan.isLargeTimeline() || Objects.isNull(plan.getFirstBatchShift())) {
            return original;
        }
        Set<Integer> indices = original.stream().map(LhShiftConfigVO::getShiftIndex).collect(Collectors.toSet());
        indices.add(plan.getFirstQuantityShift().getShiftIndex());
        indices.add(plan.getFirstBatchShift().getShiftIndex());
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(plan.getSource().getNextStructureName());
        LhShiftConfigVO ruleFirst = resolveFirstShift(context, plan);
        if (Objects.nonNull(ruleFirst) && (Objects.isNull(state)
                || Objects.equals(state.getFirstShiftStart(), ruleFirst.getShiftStartDateTime()))) {
            // 首台同时提交规则第二班的连续生产，扩机时计入首台的真实占用。
            LhShiftConfigVO second = nextShift(context, ruleFirst.getShiftStartDateTime());
            if (Objects.nonNull(second)) {
                indices.add(second.getShiftIndex());
            }
        }
        plan.getInspectionPlan().getQuantityAllocations().stream()
                .map(item -> item.getShift().getShiftIndex()).forEach(indices::add);
        if (Objects.nonNull(availability.getFormalTargetShift())) {
            indices.add(availability.getFormalTargetShift().getShiftIndex());
        }
        return orderedShifts(context).stream().filter(shift -> indices.contains(shift.getShiftIndex()))
                .collect(Collectors.toList());
    }

    /**
     * 独立步骤每轮只提交竞争班次及完整首检、大换英寸P0/S1必需的切片，不扩成整日整窗。
     *
     * @param context 完整窗口
     * @param availability 冻结时间轴
     * @param shift 本轮竞争班次
     * @return 原数量内核允许写入的班次
     */
    public static List<LhShiftConfigVO> resolveSingleRoundCommitShifts(LhScheduleContext context,
            NewSpecMachineAvailabilityPlan availability, LhShiftConfigVO shift) {
        Set<Integer> indices = resolveCommitShifts(context, availability, java.util.Collections.singletonList(shift))
                .stream().map(LhShiftConfigVO::getShiftIndex).collect(Collectors.toSet());
        if (Objects.nonNull(availability.getFirstInspectionPlan())) {
            availability.getFirstInspectionPlan().getQuantityAllocations().stream()
                    .filter(allocation -> allocation.getQuantity() > 0)
                    .map(allocation -> allocation.getShift().getShiftIndex()).forEach(indices::add);
        }
        return orderedShifts(context).stream().filter(item -> indices.contains(item.getShiftIndex()))
                .collect(Collectors.toList());
    }

    /**
     * 实际提交复用大换英寸冻结批量起点。
     * @param context 本批次开关快照
     * @param availability 冻结计划
     * @param original 原计算结果
     * @return 大换英寸冻结起点，普通场景保持原值
     */
    public static Date resolveFormalStart(LhScheduleContext context, NewSpecMachineAvailabilityPlan availability, Date original) {
        StructureSwitchPlan plan = Objects.isNull(availability) ? null : availability.getStructureSwitchPlan();
        return isEnabled(context) && Objects.nonNull(plan) && plan.isLargeTimeline()
                ? availability.getFormalAvailableProductionTime() : original;
    }

    /**
     * 在正式分量作用域获取已冻结计划，不通过动态场景重新识别。
     * @param context 排程上下文
     * @param machineCode 运行侧机台
     * @return 冻结计划，非适用为空
     */
    public static StructureSwitchPlan attemptPlan(LhScheduleContext context, String machineCode) {
        if (!isEnabled(context)) {
            return null;
        }
        return context.getStructureSwitchAttemptPlanMap().get(machineCode);
    }

    /**
     * 正式分量时绑定结果与实际提案并记录结构场景，首班状态仍在提交成功后登记。
     *
     * @param context 排程上下文
     * @param result 本次结果
     * @return 切换计划，非适用为空
     */
    public static StructureSwitchPlan bindResult(LhScheduleContext context, LhScheduleResult result) {
        StructureSwitchPlan plan = attemptPlan(context, result.getLhMachineCode());
        if (Objects.nonNull(plan)) {
            context.getStructureSwitchResultPlanMap().put(result, plan);
            ScheduleResultSceneTypeSupport.assign(result, LhScheduleSceneTypeEnum.STRUCTURE_SWITCH);
        }
        return Objects.nonNull(plan) ? plan : context.getStructureSwitchResultPlanMap().get(result);
    }

    /**
     * 判断当前班次是否为该次切换的特殊P0。
     * @param context 本批次开关快照
     * @param plan 冻结计划
     * @param shift 当前班次
     * @return 是否应用P0数量限制
     */
    public static boolean isFirstBatch(LhScheduleContext context, StructureSwitchPlan plan, LhShiftConfigVO shift) {
        return isEnabled(context) && Objects.nonNull(plan) && isLargeInch(plan.getSource()) && Objects.nonNull(plan.getFirstBatchShift())
                && Objects.equals(plan.getFirstBatchShift().getShiftStartDateTime(), shift.getShiftStartDateTime());
    }

    /**
     * 正式P0不得由班次管控重新提前到晚班起点；P0之后不重复叠加延迟。
     * @param context 本批次开关快照
     * @param plan 冻结提案
     * @param shift 当前班次
     * @param original 原有效起点
     * @return 本班真实起点
     */
    public static Date effectiveStart(LhScheduleContext context, StructureSwitchPlan plan, LhShiftConfigVO shift, Date original) {
        return isFirstBatch(context, plan, shift) ? later(original, plan.getProductionStart()) : original;
    }

    /**
     * 兼容原调用入口，供胚首班及P0沿用停机约束，关闭向上补模并按完整班长折算。
     * @param context 排程上下文
     * @param plan 冻结提案
     * @param shift 当前班次
     * @param control 班次管控
     * @param machineCode 机台
     * @param capacity 班产
     * @param cycleSeconds 硫化周期
     * @param mouldQty 模数
     * @param cleaning 清洗窗口
     * @param maintenance 保养窗口
     * @param original 原算法上限
     * @param scheduleType 排程类型
     * @return 供胚首班及P0未向上补齐的上限，其他班次保持原值
     */
    public static int capCapacity(LhScheduleContext context, StructureSwitchPlan plan, LhShiftConfigVO shift,
            ShiftProductionControlDTO control, String machineCode, int capacity, int cycleSeconds, int mouldQty,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            int original, String scheduleType) {
        return capCapacity(context, null, Objects.isNull(control) ? null : control.getEffectiveStartTime(),
                plan, shift, control,
                machineCode, capacity, cycleSeconds, mouldQty, cleaning, maintenance, original, scheduleType);
    }

    /**
     * 供胚首班及大换英寸P0使用未向上补模的净产能，预演和落班共用实际起点。
     *
     * @param context 排程上下文
     * @param sku 当前物料
     * @param productionStart 本次实际计量起点
     * @param plan 已冻结切换计划
     * @param shift 当前班次
     * @param control 班次管控
     * @param machineCode 机台编码
     * @param capacity 完整班产
     * @param cycleSeconds 硫化周期秒数
     * @param mouldQty 模数
     * @param cleaning 清洗窗口
     * @param maintenance 维护窗口
     * @param original 原计算上限
     * @param scheduleType 排程类型
     * @return 受真实时长约束的数量上限
     */
    public static int capCapacity(LhScheduleContext context, SkuScheduleDTO sku, Date productionStart,
            StructureSwitchPlan plan, LhShiftConfigVO shift,
            ShiftProductionControlDTO control, String machineCode, int capacity, int cycleSeconds, int mouldQty,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            int original, String scheduleType) {
        CxEmbryoLhTime source = Objects.nonNull(plan) ? plan.getSource() : resolveSource(context, sku);
        boolean supplyFirstShift = StructureSwitchFirstShiftQuantityPolicy.isSupplyFirstShift(context, source, shift);
        if (!isFirstBatch(context, plan, shift) && !supplyFirstShift) {
            return original;
        }
        Date start = effectiveStart(context, plan, shift, later(control.getEffectiveStartTime(), productionStart));
        if (supplyFirstShift) {
            start = later(start, source.getEarliestLhTime());
        }
        int actualCapacity = ShiftCapacityResolverUtil.resolveActualShiftPlanQty(capacity, shift,
                ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context), scheduleType);
        int rawCapacity = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(context.getDevicePlanShutList(),
                cleaning, maintenance, machineCode, start, control.getEffectiveEndTime(), actualCapacity, cycleSeconds,
                mouldQty, ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS),
                context.getParamIntValue(LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY), true);
        // 管控比例仍沿用原口径，最后一步取偶前不能先按模数向上补量。
        rawCapacity = ShiftProductionControlUtil.deductCapacityByControl(control, rawCapacity, 1);
        return Math.min(original, rawCapacity);
    }

    /**
     * 在原结构数量约束之后统一限制实际换模首班增量，单控整机沿用物理组计量口径。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param result 当前结果
     * @param shift 当前班次
     * @param proposed 原分配数量
     * @param capacity 未向上补量的产能
     * @param remaining 当前真实剩余量
     * @return 同时满足原规则及换模首班上限的实际增量
     */
    public static int capQuantity(LhScheduleContext context, SkuScheduleDTO sku, LhScheduleResult result,
            LhShiftConfigVO shift, int proposed, int capacity, int remaining) {
        int quantity = capStructureQuantity(context, sku, result, shift, proposed, capacity, remaining);
        return ChangeoverFirstShiftQuantityPolicy.capIncrement(context, result, shift, quantity);
    }

    /**
     * 继续执行原结构切换数量约束，再由公共切换首班策略收紧总量。
     *
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param result 当前结果
     * @param shift 当前班次
     * @param proposed 原候选生产增量
     * @param capacity 原产能上限
     * @param remaining 当前真实剩余量
     * @return 原结构切换规则允许的生产增量
     */
    private static int capStructureQuantity(LhScheduleContext context, SkuScheduleDTO sku, LhScheduleResult result,
            LhShiftConfigVO shift, int proposed, int capacity, int remaining) {
        StructureSwitchPlan plan = context.getStructureSwitchResultPlanMap().get(result);
        if (!isFirstBatch(context, plan, shift)) {
            // 供胚首班上限也适用于非大换英寸，不能被P0判断跳过。
            return StructureSwitchFirstShiftQuantityPolicy.capIncrement(context, sku, result, shift, proposed);
        }
        int sides = LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, result.getLhMachineCode())
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(context, sku) ? EVEN_UNIT : 1;
        int quantity = Math.max(0, Math.min(proposed, Math.min(capacity, remaining)));
        NewSpecShiftTotalQtyConstraint constraint = new NewSpecShiftTotalQtyConstraint();
        int limit = constraint.resolveShiftLimit(context);
        if (limit > 0) {
            int existing = constraint.resolveCurrentShiftQty(context, shift.getShiftIndex());
            quantity = Math.min(quantity, Math.max(0, limit - existing) / sides);
        }
        // 命中供胚首班配置时只对最终含首检总量归整，避免普通量先取偶造成重复损失。
        if (StructureSwitchFirstShiftQuantityPolicy.isLimited(context, result, shift)) {
            return StructureSwitchFirstShiftQuantityPolicy.capIncrement(context, sku, result, shift, quantity);
        }
        // 首检已按真实时间独立分摊，只有本次普通生产量按物理整机取偶，不能混入首检尾数。
        int finalQty = floorEven(BigDecimalUtils.valueOf((long) quantity * sides)) / sides;
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(result.getStructureName());
        LhShiftConfigVO ruleFirst = resolveFirstShift(context, plan);
        Date firstShiftStart = Objects.isNull(ruleFirst) ? null : ruleFirst.getShiftStartDateTime();
        if (Objects.nonNull(state)) {
            firstShiftStart = state.getFirstShiftStart();
        }
        log.info("大换英寸P0分量, structure={}, sku={}, machine={}, waitNotify={}, largeInch=1, S0={}, P0={}, "
                        + "targetShift={}, baseStart={}, productionStart={}, capacity={}, remaining={}, finalQty={}",
                result.getStructureName(), result.getMaterialCode(), result.getLhMachineCode(),
                Objects.equals(YES, plan.getSource().getIsWaitNotify()) ? YES : 0,
                firstShiftStart, plan.getFirstBatchShift().getShiftStartDateTime(),
                shift.getShiftIndex(), plan.getBaseStart(), plan.getProductionStart(), capacity, remaining, finalQty);
        // 首检已写入当前结果，最终按含首检总量限制共享额度并归整。
        return StructureSwitchFirstShiftQuantityPolicy.capIncrement(context, sku, result, shift, finalQty);
    }

    /**
     * 验证实际结果覆盖的每个受限班次，再统一登记S0；准备或终局未排不产生首班。
     * @param context 排程上下文
     * @return 失败原因；通过为空
     */
    public static String validateCommittedResults(LhScheduleContext context) {
        return validateCommittedResults(context, 0);
    }

    /**
     * 提交阶段按结构去重复核，仅为本次新结果打印提交明细，避免重复打印历史结果。
     * 普通入口未绑定独立切换计划的结果仍须通过供胚新增名额复核。
     *
     * @param context 排程上下文
     * @param firstNewResultIndex 本次提交前的结果数量
     * @return 拒绝原因；通过为空
     */
    public static String validateCommittedResults(LhScheduleContext context, int firstNewResultIndex) {
        if (!isEnabled(context)) {
            return null;
        }
        // 普通新增及换活字块不一定绑定切换计划，先按最终正量复核新增物理机台名额。
        String supplyMachineFailure = EmbryoSupplyNewMachineLimitPolicy.validateResults(context);
        if (StringUtils.isNotEmpty(supplyMachineFailure)) {
            return supplyMachineFailure;
        }
        // 在已提交结果上复核供胚首班共享额度，失败交回原提交快照完整回滚。
        String quantityFailure = StructureSwitchFirstShiftQuantityPolicy.validateResults(context);
        if (StringUtils.isNotEmpty(quantityFailure)) {
            log.warn("结构胎胚首班提交校验未通过，当前提案回滚, batchNo={}, detail={}",
                    context.getBatchNo(), quantityFailure);
            return quantityFailure;
        }
        // 回裁更新实际首产状态；规则S0/S1继续使用首个成功组合冻结的续作标识及供胚班判定。
        rebuildCommittedState(context);
        Set<String> validatedStructures = new LinkedHashSet<>(16);
        int resultIndex = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            boolean newResult = resultIndex++ >= firstNewResultIndex;
            StructureSwitchPlan plan = context.getStructureSwitchResultPlanMap().get(result);
            if (Objects.isNull(plan)) {
                continue;
            }
            Map<Integer, Integer> quantities = new LinkedHashMap<>(9);
            for (LhShiftConfigVO shift : orderedShifts(context)) {
                quantities.put(shift.getShiftIndex(), quantity(result, shift.getShiftIndex()));
            }
            if (quantities.values().stream().noneMatch(value -> value > 0)) {
                // 纯准备或已回裁为零的结果不产生切换首班，也不占用新的结构名额。
                continue;
            }
            String timelineFailure = validateLargeTimelineResult(context, plan, result);
            if (StringUtils.isNotEmpty(timelineFailure)) {
                log.info("结构切换结果时间轴拒绝, sku={}, machine={}, reason={}",
                        result.getMaterialCode(), result.getLhMachineCode(), timelineFailure);
                return timelineFailure;
            }
            boolean firstStructureResult = validatedStructures.add(plan.getSource().getNextStructureName());
            // 每行独立核对规则首班下限，不能因同结构已校验过另一行而漏掉回裁后的提前量。
            SkuScheduleDTO resultSku = context.getScheduleResultSourceSkuMap().get(result);
            if (resultSku == null) {
                resultSku = new SkuScheduleDTO();
                resultSku.setMaterialCode(result.getMaterialCode());
                resultSku.setProductStatus(result.getProductStatus());
                resultSku.setEmbryoCode(result.getEmbryoCode());
                resultSku.setStructureName(result.getStructureName());
                resultSku.setConstructionStage(result.getConstructionStage());
            }
            if (plan.getFirstShiftDecision() != null || firstStructureResult || newResult) {
                StructureMachineLimitDecision denied = evaluate(context, plan, resultSku, result.getLhMachineCode(),
                        quantities, newResult && !context.getPreviousAlternateResultPlanMap().containsKey(result));
                if (denied != null) {
                    return denied.getReason();
                }
            }
            if (!newResult) {
                continue;
            }
            StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(result.getStructureName());
            if (Objects.nonNull(state) && Objects.nonNull(state.getFirstShiftDecision())) {
                log.info("结构切换规则首班提交, factoryCode={}, batchNo={}, structure={}, sku={}, machine={}, "
                                + "decision={}, actualFirstShiftStart={}",
                        context.getFactoryCode(), context.getBatchNo(),
                        result.getStructureName(), result.getMaterialCode(), result.getLhMachineCode(),
                        state.getFirstShiftDecision(), state.getActualFirstShiftStart());
            }
            log.info("结构切换实际提交, structure={}, sku={}, machine={}, waitNotify={}, largeInch={}, "
                            + "S0={}, P0={}, baseStart={}, productionStart={}, finalShiftQuantities={}",
                    result.getStructureName(), result.getMaterialCode(), result.getLhMachineCode(),
                    Objects.equals(YES, plan.getSource().getIsWaitNotify()) ? YES : 0,
                    isLargeInch(plan.getSource()) ? YES : 0, Objects.isNull(state) ? null : state.getFirstShiftStart(),
                    Objects.isNull(plan.getFirstBatchShift()) ? null : plan.getFirstBatchShift().getShiftStartDateTime(),
                    plan.getBaseStart(), plan.getProductionStart(), quantities);
        }
        return null;
    }

    /**
     * 校验首检和普通生产合并后的结果没有提前到冻结的公式及结构名额起点之前。
     * @param context 排程上下文
     * @param plan 冻结计划
     * @param result 实际结果
     * @return 不一致原因；通过为空
     */
    private static String validateLargeTimelineResult(LhScheduleContext context, StructureSwitchPlan plan,
            LhScheduleResult result) {
        if (!plan.isLargeTimeline()) {
            return null;
        }
        FirstInspectionAllocationPlan inspection = plan.getInspectionPlan();
        Map<Integer, Integer> inspectionQuantities = FirstInspectionAllocationUtil.toShiftQtyMap(inspection);
        for (LhShiftConfigVO shift : orderedShifts(context)) {
            int plannedQty = quantity(result, shift.getShiftIndex());
            if (plannedQty <= 0) {
                continue;
            }
            // 首检跨班时，普通生产尚未开始的前一班只能保留真实首检分摊，不能提前补普通量。
            if (!plan.getProductionStart().before(shift.getShiftEndDateTime())
                    && plannedQty > inspectionQuantities.getOrDefault(shift.getShiftIndex(), 0)) {
                return "结构切换普通生产起点之前只允许冻结的首检数量";
            }
            Date actualStart = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
            Date allowedStart = later(shift.getShiftStartDateTime(), inspection.getInspectionStartTime());
            if (Objects.isNull(actualStart) || actualStart.before(allowedStart)) {
                return "结构切换实际起点早于含首检公式或结构名额允许时间";
            }
        }
        return null;
    }

    /**
     * 等结果S1的局部扩机优先级；非适用返回同等级，不改变原排序。
     * @param context 排程上下文
     * @param sku 当前候选
     * @param plan 冻结提案
     * @return 同SKU为0、同胎胚为1、同结构为2；不适用为-1
     */
    public static int expansionRank(LhScheduleContext context, SkuScheduleDTO sku, StructureSwitchPlan plan) {
        return Objects.isNull(plan) ? -1 : expansionRank(context, sku, plan.getFirstQuantityShift(), plan.getSource());
    }

    /**
     * 在扫描机台前按当前真实班次排序S1候选，避免为排序先构造完整SKU×机台提案矩阵。
     *
     * @param context 已提交首班状态
     * @param sku 当前候选
     * @param shift 本轮竞争班次
     * @param source 已冻结来源
     * @return 同SKU、同胎胚、同结构分别为0、1、2，非S1为-1
     */
    public static int expansionRank(LhScheduleContext context, SkuScheduleDTO sku,
            LhShiftConfigVO shift, CxEmbryoLhTime source) {
        if (!isEnabled(context) || Objects.isNull(source) || !Objects.equals(YES, source.getIsWaitNotify())) {
            return -1;
        }
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(sku.getStructureName());
        if (Objects.isNull(state)) {
            return -1;
        }
        LhShiftConfigVO second = state.getSecondShift();
        if (Objects.isNull(second) || !Objects.equals(second.getShiftStartDateTime(), shift.getShiftStartDateTime())) {
            return -1;
        }
        return skuRelationRank(state, sku);
    }

    /**
     * 收集同一切换S1的最优合格提案，业务等级优先，同等级复用调用方原排序。
     * @param context 排程上下文
     * @param proposal 已通过硬约束的提案
     * @param selected 当前机台的切换组
     * @param originalComparator 原有同层级比较器
     * @return 是否被切换组接管
     */
    public static boolean collectExpansionProposal(LhScheduleContext context, NewSpecScheduleProposal proposal,
            Map<String, NewSpecScheduleProposal> selected, Comparator<NewSpecScheduleProposal> originalComparator) {
        StructureSwitchPlan plan = proposal.getAvailabilityPlan().getStructureSwitchPlan();
        int rank = expansionRank(context, proposal.getCandidate().getSku(), plan);
        if (rank < 0) {
            return false;
        }
        String structure = plan.getSource().getNextStructureName();
        NewSpecScheduleProposal previous = selected.get(structure);
        int previousRank = Objects.isNull(previous) ? Integer.MAX_VALUE
                : expansionRank(context, previous.getCandidate().getSku(), previous.getAvailabilityPlan().getStructureSwitchPlan());
        if (rank < previousRank || (rank == previousRank && originalComparator.compare(proposal, previous) < 0)) {
            selected.put(structure, proposal);
        }
        return true;
    }

    /**
     * 多机台提案同时竞争时，同一次切换只保留最高业务等级，不改变其它结构提案顺序。
     * @param context 排程上下文
     * @param proposals 已通过硬约束的提案
     * @return 局部分级后的原顺序列表
     */
    public static List<NewSpecScheduleProposal> retainExpansionPriority(LhScheduleContext context,
            List<NewSpecScheduleProposal> proposals) {
        if (!isEnabled(context)) {
            return proposals;
        }
        Map<String, Integer> bestRanks = new LinkedHashMap<>(4);
        for (NewSpecScheduleProposal proposal : proposals) {
            int rank = expansionRank(context, proposal.getCandidate().getSku(), proposal.getAvailabilityPlan().getStructureSwitchPlan());
            if (rank >= 0) {
                bestRanks.merge(proposal.getCandidate().getSku().getStructureName(), rank, Math::min);
            }
        }
        return proposals.stream().filter(proposal -> {
            int rank = expansionRank(context, proposal.getCandidate().getSku(), proposal.getAvailabilityPlan().getStructureSwitchPlan());
            return rank < 0 || rank == bestRanks.get(proposal.getCandidate().getSku().getStructureName());
        }).collect(Collectors.toList());
    }

    /**
     * 实际余量回裁时P0再次向下取偶，防止尾量被通用模数规则补回。
     * @param context 排程上下文
     * @param result 正常结果或整机合计结果
     * @param shift 当前班次
     * @param original 原回裁数量
     * @param remaining 当前真实未消费余量
     * @return P0按物理整机取偶后的保留量，单控每侧允许奇数，其他班次保持原口径
     */
    public static int capRetainedQuantity(LhScheduleContext context, LhScheduleResult result,
            LhShiftConfigVO shift, int original, int remaining) {
        // 供胚首班由调用方合并首检后统一归整，普通生产不能提前取偶丢失可排量。
        if (StructureSwitchFirstShiftQuantityPolicy.isLimited(context, result, shift)) {
            return Math.min(original, Math.max(0, remaining));
        }
        if (!isFirstBatch(context, context.getStructureSwitchResultPlanMap().get(result), shift)) {
            return original;
        }
        int sides = LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, result.getLhMachineCode())
                ? EVEN_UNIT : 1;
        return floorEven(BigDecimalUtils.valueOf((long) Math.min(original, Math.max(0, remaining)) * sides)) / sides;
    }

    /**
     * 批量数量在全部硬约束之后向下取偶。
     * @param availableQty 未向上补齐的可排量
     * @return 非负偶数计划量
     */
    public static int floorEven(BigDecimal availableQty) {
        return availableQty.max(BigDecimal.ZERO).divide(BigDecimalUtils.valueOf(EVEN_UNIT), 0, RoundingMode.DOWN)
                .multiply(BigDecimalUtils.valueOf(EVEN_UNIT)).intValue();
    }

    /**
     * 读取班次非负正计划量。
     * @param result 排程结果
     * @param shiftIndex 班次索引
     * @return 非负数量
     */
    public static int quantity(LhScheduleResult result, int shiftIndex) {
        Integer qty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
        return Objects.isNull(qty) ? 0 : Math.max(0, qty);
    }

    /**
     * 取两个已有时间的较晚值。
     * @param first 时间一
     * @param second 时间二
     * @return 较晚时间
     */
    public static Date later(Date first, Date second) {
        if (Objects.isNull(first)) {
            return second;
        }
        return Objects.isNull(second) || first.after(second) ? first : second;
    }

    /**
     * 在非等结果规则首班按已提交参照稳定排序，保留所有候选供硬约束失败后继续尝试。
     *
     * @param context 当前成功提交状态
     * @param source 本结构冻结的供胚来源
     * @param shift 当前竞争班次
     * @param candidates 原业务顺序候选
     * @return 首班局部排序副本；不适用时返回原列表
     */
    public static List<SkuScheduleDTO> prioritizeNoWaitFirstShift(LhScheduleContext context,
            CxEmbryoLhTime source, LhShiftConfigVO shift, List<SkuScheduleDTO> candidates) {
        if (!isEnabled(context) || !context.isStructureSwitchScheduling() || Objects.isNull(source)
                || !Objects.equals(0, source.getIsWaitNotify())) {
            return candidates;
        }
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(source.getNextStructureName());
        if (Objects.isNull(state) || !Objects.equals(source.getId(), state.getSourceId())
                || !Objects.equals(state.getFirstShiftStart(), shift.getShiftStartDateTime())
                || StringUtils.isBlank(state.getEmbryoCode())) {
            return candidates;
        }
        return candidates.stream().sorted(Comparator.comparingInt(sku -> skuRelationRank(state, sku)))
                .collect(Collectors.toList());
    }

    /**
     * 比较候选与已提交参照的SKU及胎胚关系，供扩机、等结果第二班及非等结果首班共用。
     *
     * @param state 已提交的首台参照
     * @param sku 当前候选
     * @return 同SKU为0、同胎胚为1、其他为2
     */
    static int skuRelationRank(StructureSwitchRuntimeState state, SkuScheduleDTO sku) {
        if (StringUtils.equals(state.getMaterialCode(), sku.getMaterialCode())
                && StringUtils.equals(state.getProductStatus(), sku.getProductStatus())) {
            return 0;
        }
        return StringUtils.equals(state.getEmbryoCode(), sku.getEmbryoCode()) ? 1 : 2;
    }
}
