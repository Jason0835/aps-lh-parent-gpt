package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.dto.SkuDailyPlanQuotaDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.SkuTagEnum;
import com.zlt.aps.lh.component.EarlyProductionQuantityCalculator;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.ShortageMachineDemandCalculator;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.handler.SkuMonthPlanCalculator;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService;
import com.zlt.aps.lh.service.impl.LhDailyMouldCalcServiceImpl;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.SkuDailyPlanQuotaUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 日计划欠产增机台公共协作器。
 * <p>只负责欠产账本准备和是否继续增机台的公共判断，不直接生成排产结果。</p>
 *
 * @author APS
 */
@Slf4j
public final class DailyMachineExpansionPlanner {

    /**
     * 仅用于兼容未注入Spring容器的历史聚焦测试；生产调用必须显式传入统一查询Service。
     * 该实现只读取上下文已初始化Map，不会触发数据库查询或重复计算。
     */
    private static final ILhDailyMouldCalcService TEST_COMPATIBLE_REQUIRED_MACHINE_READER =
            new LhDailyMouldCalcServiceImpl();

    /** 历史交替关系的空产品状态沿用正规状态口径。 */
    private static final String FORMAL_PRODUCT_STATUS = "S";

    private DailyMachineExpansionPlanner() {
    }

    /**
     * 判断物料及产品状态是否已有有效换活字块结果，限定跨阶段补机规则的适用范围。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @return 是否存在已提交的正量换活字块结果
     */
    public static boolean hasTypeBlockScheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return false;
        }
        return context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .anyMatch(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(sku.getProductStatus(), result.getProductStatus())
                        && StringUtils.equals(ScheduleTypeEnum.TYPE_BLOCK.getCode(), result.getScheduleType())
                        && ShiftFieldUtil.resolveScheduledQty(result) > 0);
    }

    /**
     * 按业务日读取已提交机台索引，合并 L/R，避免全窗口机台数覆盖某日真实缺口。
     *
     * @param context 排程上下文
     * @param sku 当前 SKU
     * @param productionDate 机台实际执行的业务日期
     * @return 当日已排物理机台数
     */
    public static int countScheduledPhysicalMachines(LhScheduleContext context,
                                                      SkuScheduleDTO sku,
                                                      LocalDate productionDate) {
        // 与普通候选、提前生产和结果展示共用读取口径，同时沿用空产品状态归一化。
        return context.getSkuScheduledMachineCount(
                productionDate, sku.getMaterialCode(), sku.getProductStatus());
    }

    /**
     * 汇总当前业务日已失效的物理机台，供指定承接、新增及换活字块共用。
     * 历史交替释放按生效日排除，同料重新上机仍由上下文识别为有效承载。
     *
     * @param context 排程上下文
     * @param sku 当前物料及产品状态
     * @param productionDate 当前需求业务日
     * @return 不再承接当前需求的物理机台集合
     */
    public static Set<String> resolveReleasedDemandMachines(LhScheduleContext context,
                                                            SkuScheduleDTO sku,
                                                            LocalDate productionDate) {
        Set<String> machines = new LinkedHashSet<String>(
                context.resolveForcedReleasedPhysicalMachineCodes(sku, productionDate));
        if (Objects.nonNull(productionDate)) {
            machines.addAll(context.resolvePreviousAlternateReleasedMachines(sku, productionDate));
        }
        return machines;
    }

    /**
     * 计算新开机台判断使用的已落实需求份数，不改写逐日生产机台索引。
     * <p>当日已排机台与同一需求的有效前置绑定取物理机台并集；强制释放机台仍予排除。</p>
     * @param context 排程上下文
     * @param sku 物料及产品状态
     * @param productionDate 当前竞争业务日
     * @return 已落实物理机台数
     */
    public static int countCommittedMachineDemand(LhScheduleContext context,
                                                  SkuScheduleDTO sku,
                                                  LocalDate productionDate) {
        Set<String> committedMachines = resolvePreScheduledDemandMachines(context, sku, productionDate);
        Set<String> excludedMachines = new LinkedHashSet<String>(committedMachines);
        excludedMachines.addAll(resolveReleasedDemandMachines(context, sku, productionDate));
        // 已排集合排除绑定后再相加，避免同一天或左右侧已登记时重复占用需求。
        return committedMachines.size() + context.getSkuScheduledMachineCountExcluding(
                productionDate, sku.getMaterialCode(), sku.getProductStatus(), excludedMachines);
    }

    /**
     * 将前置需求接入已有数量分配上限；没有相关绑定的SKU保持原有效机台口径。
     * @param context 排程上下文
     * @param sku 当前SKU
     * @param productionDate 当前竞争业务日
     * @param existingMachineCount 原数量策略统计的有效机台数
     * @return 合并前置需求后的有效机台数
     */
    public static int countCommittedMachineDemand(LhScheduleContext context, SkuScheduleDTO sku,
                                                  LocalDate productionDate, int existingMachineCount) {
        boolean hasPreScheduledDemand = context.getPreScheduledMachineBindingList().stream()
                .filter(Objects::nonNull)
                .map(ActiveMachineBinding::getScheduleResult)
                .filter(Objects::nonNull)
                .anyMatch(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(StringUtils.defaultIfEmpty(sku.getProductStatus(), FORMAL_PRODUCT_STATUS),
                                StringUtils.defaultIfEmpty(result.getProductStatus(), FORMAL_PRODUCT_STATUS)));
        // 有前置记录时由统一有效性规则重新计算；失效或尚未生效的绑定不能被旧全窗口统计重新带回。
        // 历史释放也必须刷新需求，不能将旧全窗口正量带回新增或换活字块的上限判断。
        return hasPreScheduledDemand || !resolveEndingTypeBlockDemandMachines(context, sku, productionDate).isEmpty()
                || !CollectionUtils.isEmpty(
                resolveReleasedDemandMachines(context, sku, productionDate))
                ? countCommittedMachineDemand(context, sku, productionDate) : existingMachineCount;
    }

    /**
     * 前置复用满足目标时停止普通增机；收尾延期补偿统一复核首个可排日及剩余产能缺口。
     * 正式时间决定后的精确历史动作使用已登记且生效的指定目标，时间负荷预演及普通候选沿用原目标。
     *
     * @param service 统一目标机台查询服务
     * @param context 排程上下文
     * @param sku 当前候选
     * @param productionDate 当前业务日
     * @return 是否应停止新开机台；没有有效前置绑定时沿用原准入
     */
    public static boolean isPreScheduledMachineDemandSatisfied(ILhDailyMouldCalcService service,
                                                               LhScheduleContext context,
                                                               SkuScheduleDTO sku,
                                                               LocalDate productionDate) {
        if (sku != null && sku.isEndingDeferredExpansion()) {
            return !SkuEndingDeferredExpansionPolicy.allowsExpansion(context, sku, productionDate);
        }

        // 精确历史补侧只使用已落实物理机的另一侧；与指定复用共用完成状态，不被名额复核再次拦截。
        if (PreviousAlternateTrialSideAdmissionPolicy.canCompleteSpecifiedSide(context, sku)) {
            return false;
        }
        Set<String> committedMachines = resolvePreScheduledDemandMachines(context, sku, productionDate);
        if (CollectionUtils.isEmpty(committedMachines)) {
            return false;
        }
        LocalDate requiredDate = EarlyProductionChecker.hasEndingTypeBlockDirective(context, sku, productionDate, null)
                ? sku.getFirstAddMachineProductionDate()
                : EarlyProductionQuantityCalculator.resolveRequiredMachineCountDate(context, sku, null, productionDate);
        int ordinaryTargetCount = service.getRequiredMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(), requiredDate);
        int targetCount = ordinaryTargetCount;
        // 时间负荷预演保持原扩机口径，新增指定后料不能反向改变既有时间下机决定。
        // 额外份数留到正式时间决定后的承接阶段消费，仍按实际生产日判断生效及复核资源配额。
        if (!context.isTimedMachineOffLoadPreview()) {
            targetCount = context.resolvePreviousAlternateMachineCount(sku, productionDate, ordinaryTargetCount);
        }
        int committedCount = countCommittedMachineDemand(context, sku, productionDate);
        boolean satisfied = targetCount > 0 && committedCount >= targetCount;
        if (satisfied) {
            log.info("前置复用已落实目标机台需求，停止新开机台, factoryCode: {}, batchNo: {}, "
                            + "businessDate: {}, requiredDate: {}, materialCode: {}, productStatus: {}, "
                            + "timedLoadPreview: {}, ordinaryTargetMachineCount: {}, targetMachineCount: {}, "
                            + "dailyScheduledCount: {}, committedMachines: {}, "
                            + "committedMachineCount: {}, remainingMachineCount: 0",
                    context.getFactoryCode(), context.getBatchNo(), productionDate, requiredDate,
                    sku.getMaterialCode(), sku.getProductStatus(), context.isTimedMachineOffLoadPreview(),
                    ordinaryTargetCount, targetCount,
                    countScheduledPhysicalMachines(context, sku, productionDate), committedMachines, committedCount);
        }
        return satisfied;
    }

    /**
     * 读取当前需求已被前置成功提交的机台，不将其他未来需求或已失效绑定计入。
     * @param context 排程上下文
     * @param sku 当前候选
     * @param productionDate 当前竞争业务日
     * @return 按物理机台去重的有效绑定集合
     */
    private static Set<String> resolvePreScheduledDemandMachines(LhScheduleContext context,
                                                                SkuScheduleDTO sku,
                                                                LocalDate productionDate) {
        Set<String> machines = resolveEndingTypeBlockDemandMachines(context, sku, productionDate);
        if (Objects.isNull(productionDate)) {
            return machines;
        }
        Set<String> releasedMachines = resolveReleasedDemandMachines(context, sku, productionDate);
        machines.removeAll(releasedMachines);
        for (ActiveMachineBinding binding : context.getPreScheduledMachineBindingList()) {
            if (Objects.isNull(binding) || Objects.isNull(binding.getMachineDemandStartDate())
                    || productionDate.isBefore(binding.getMachineDemandStartDate())
                    || !isDemandBindingResultValid(context, sku, binding.getScheduleResult(), productionDate)) {
                continue;
            }
            // 双模绑定必须整组仍有效，不能只剩单侧时继续占用完整机台份数。
            if (binding.hasPairMachine()
                    && !isDemandBindingResultValid(context, sku, binding.getPairScheduleResult(), productionDate)) {
                continue;
            }
            String physicalMachine = LhSingleControlMachineUtil.resolvePhysicalMachineCode(binding.getMachineCode());
            if (!releasedMachines.contains(physicalMachine)) {
                machines.add(physicalMachine);
            }
        }
        return machines;
    }

    /**
     * 读取占用指定需求日的有效收尾换块结果，只将已提交正量且仍承接后料的物理机计入。
     *
     * @param context 当前批次结果与机台状态
     * @param sku 目标物料及产品状态
     * @param demandDate 未来增机需求日
     * @return 兑现该日需求的物理机台
     */
    private static Set<String> resolveEndingTypeBlockDemandMachines(LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate demandDate) {
        Set<String> machines = new LinkedHashSet<>();
        if (context.isIsolatedNextShiftPlan() && context.getWindowEndDate() != null
                && SkuMonthPlanCalculator.getDate(context.getWindowEndDate()).equals(demandDate)) {
            String key = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(),
                    StringUtils.defaultIfEmpty(sku.getProductStatus(), FORMAL_PRODUCT_STATUS));
            machines.addAll(context.getNextShiftEndingTypeBlockBaseline().getOrDefault(key, Collections.emptySet()));
        }
        context.getEndingTypeBlockDemandDates().forEach((result, date) -> {
            if (date.equals(demandDate) && isCurrentDemandResult(context, sku, result)
                    && ShiftFieldUtil.resolveScheduledQty(result) > 0) {
                machines.add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()));
            }
        });
        return machines;
    }

    /**
     * 合并实际日与未来首次增机日已落实的物理机台，判断原机收尾交接还可兑现几份需求。
     *
     * @param context 当轮统一目标、实际生产与前置绑定
     * @param sku 续作增机候选
     * @param actualDate 实际开产业务日
     * @return 未来基础目标尚缺的物理机台数
     */
    public static int remainingEndingTypeBlockDemand(LhScheduleContext context, SkuScheduleDTO sku,
            LocalDate actualDate) {
        LocalDate demandDate = sku.getFirstAddMachineProductionDate();
        int target = ShortageMachineDemandCalculator.resolveBaseMachineCount(context, sku.getMaterialCode(),
                sku.getProductStatus(), demandDate);
        Set<String> committed = committedPhysicalMachines(context, sku, actualDate, demandDate);
        return Math.max(0, target - committed.size());
    }

    /**
     * 冻结独立班次开始前已兑现该需求的原机及收尾接替机，只复制物理机编码。
     *
     * @param context 原八班最终结果
     * @param sku 独立班次候选
     * @param lastDate 八班末日
     * @param demandDate 独立班次目标日
     * @return 存在有效提前承接时需要带入的已落实机台
     */
    public static Set<String> endingTypeBlockBaseline(LhScheduleContext context, SkuScheduleDTO sku,
            LocalDate lastDate, LocalDate demandDate) {
        if (resolveEndingTypeBlockDemandMachines(context, sku, demandDate).isEmpty()) {
            return Collections.emptySet();
        }
        return committedPhysicalMachines(context, sku, lastDate, demandDate);
    }

    /**
     * 合并两个业务日的正量结果、有效绑定和已兑现的收尾换块，整机只计一次。
     *
     * @param context 当前排程上下文
     * @param sku 后物料及状态
     * @param actualDate 原机实际生产日
     * @param demandDate 未来增机需求日
     * @return 已落实物理机台编码
     */
    private static Set<String> committedPhysicalMachines(LhScheduleContext context, SkuScheduleDTO sku,
            LocalDate actualDate, LocalDate demandDate) {
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(),
                StringUtils.defaultIfEmpty(sku.getProductStatus(), FORMAL_PRODUCT_STATUS));
        Set<String> committed = new LinkedHashSet<>();
        for (LocalDate date : Arrays.asList(actualDate, demandDate)) {
            Set<String> machines = resolvePreScheduledDemandMachines(context, sku, date);
            context.getSkuScheduledMachineCodeMap().getOrDefault(date, Collections.emptyMap())
                    .getOrDefault(skuKey, Collections.emptySet()).stream().filter(StringUtils::isNotEmpty)
                    .map(LhSingleControlMachineUtil::resolvePhysicalMachineCode).forEach(machines::add);
            machines.removeAll(resolveReleasedDemandMachines(context, sku, date));
            committed.addAll(machines);
        }
        committed.removeAll(resolveReleasedDemandMachines(context, sku, demandDate));
        return committed;
    }

    /**
     * 校验需求记录仍关联本批正式结果及当前运行侧的同一后料。
     *
     * @param context 正式排程结果及机台状态
     * @param sku 待复核物料及状态
     * @param result 已登记的结果对象
     * @return 结果是否仍承载此需求
     */
    private static boolean isCurrentDemandResult(LhScheduleContext context, SkuScheduleDTO sku, LhScheduleResult result) {
        if (Objects.isNull(result) || StringUtils.isEmpty(result.getLhMachineCode())
                || !StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                || !StringUtils.equals(StringUtils.defaultIfEmpty(sku.getProductStatus(), FORMAL_PRODUCT_STATUS),
                        StringUtils.defaultIfEmpty(result.getProductStatus(), FORMAL_PRODUCT_STATUS))
                || context.getScheduleResultList().stream().noneMatch(current -> current == result)) {
            return false;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        return machine != null && StringUtils.equals(machine.getCurrentMaterialCode(), sku.getMaterialCode());
    }

    /**
     * 核实绑定结果仍在本批、物料状态一致、机台未切走且当前日或后续仍有正量生产。
     * @param context 排程上下文
     * @param sku 当前候选
     * @param result 绑定对应结果
     * @param productionDate 当前竞争业务日
     * @return 该结果是否仍承接本次需求
     */
    private static boolean isDemandBindingResultValid(LhScheduleContext context, SkuScheduleDTO sku,
                                                       LhScheduleResult result, LocalDate productionDate) {
        if (!isCurrentDemandResult(context, sku, result)) {
            return false;
        }
        return context.getScheduleWindowShifts().stream()
                .filter(Objects::nonNull)
                .filter(shift -> Objects.nonNull(shift.getWorkDate()) && Objects.nonNull(shift.getShiftIndex()))
                .filter(shift -> !SkuMonthPlanCalculator.getDate(shift.getWorkDate()).isBefore(productionDate))
                .map(shift -> ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()))
                .filter(Objects::nonNull)
                .anyMatch(quantity -> quantity > 0);
    }

    /**
     * 普通换活字块与续作增机补偿共用的窗口内首次补机日期。
     * 已排及消费账本保持原样；普通来源比较统一Map，收尾延期补偿返回首日确认前的尝试日期或已确认首日。
     *
     * @param service 统一目标机台查询服务
     * @param context 排程上下文
     * @param sku 已换活字块的 SKU
     * @return 首次缺口业务日；余量耗尽或窗口内无缺口时返回 null
     */
    public static LocalDate resolveTypeBlockAddMachineDate(ILhDailyMouldCalcService service,
                                                            LhScheduleContext context,
                                                            SkuScheduleDTO sku) {
        return resolveTypeBlockAddMachineDate(service, context, sku, null);
    }

    /**
     * 按已批准的提前生产视图解析补机实际日期，不新增提前生产准入。
     *
     * @param service 统一目标机台查询服务
     * @param context 排程上下文
     * @param sku 已换活字块的 SKU
     * @param previewPlan 当前候选已获准的提前生产预览；普通排产为空
     * @return 窗口内首次仍有机台缺口的实际业务日期
     */
    public static LocalDate resolveTypeBlockAddMachineDate(ILhDailyMouldCalcService service,
                                                            LhScheduleContext context,
                                                            SkuScheduleDTO sku,
                                                            EarlyProductionRuntimePlan previewPlan) {
        if (sku != null && sku.isEndingDeferredExpansion()) {
            return SkuEndingDeferredExpansionPolicy.resolveAttemptDate(context, sku, null);
        }
        if (!hasTypeBlockScheduledResult(context, sku) || sku.getRemainingScheduleQty() <= 0
                || Objects.isNull(context.getScheduleDate()) || Objects.isNull(context.getWindowEndDate())) {
            return null;
        }
        LocalDate startDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate endDate = context.getWindowEndDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        EarlyProductionRuntimePlan runtimePlan = context.getEarlyProductionRuntimePlan(sku);
        boolean projected = Objects.nonNull(previewPlan)
                || (Objects.nonNull(runtimePlan) && runtimePlan.isActive());
        for (LocalDate productionDate = startDate; !productionDate.isAfter(endDate);
             productionDate = productionDate.plusDays(1)) {
            // 提前生产只投影目标来源日；额外占用仅来自同一需求的有效前置绑定，不作为今日生产量。
            LocalDate requiredDate = projected
                    ? EarlyProductionQuantityCalculator.resolveRequiredMachineCountDate(
                            context, sku, previewPlan, productionDate) : productionDate;
            // Map 缺失继续由统一查询入口记录，不以余量或产能推算目标台数。
            int targetCount = service.getRequiredMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), requiredDate);
            int committedMachineCount = countCommittedMachineDemand(context, sku, productionDate);
            if (targetCount > committedMachineCount
                    && isNextDayMachineDemandUnmet(service, context, sku, requiredDate,
                    committedMachineCount, previewPlan)) {
                return productionDate;
            }
        }
        return null;
    }

    /**
     * 准备本月历史欠产账本。
     * <p>只补充本月前日累计欠产差额，已入账部分不重复追加；窗口无计划时同步识别收尾清量或仅补欠产。</p>
     *
     * <p>业务口径：</p>
     * <ul>
     *   <li>仅处理当前排程月份内 T 日之前的正向欠产，超产不抵扣后续日计划；</li>
     *   <li>历史欠产只追加到首日日计划账本一次，共享同一账本的续作/新增/补偿 SKU 不重复入账；</li>
     *   <li>窗口无计划但月底仍有计划时，只补本月欠产并保持非收尾，避免盲目满班超排；</li>
     *   <li>窗口和月底均无计划时，按收尾清量处理，允许结合余量/胎胚库存严格收口。</li>
     * </ul>
     *
     * <p>副作用：可能更新 SKU 的 {@code windowPlanQty}、{@code windowRemainingPlanQty}、
     * {@code targetScheduleQty}、{@code strictNewSpecShortageOnly} 和共享日计划账本。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param sceneName 场景名称
     * @return 欠产账本准备结果
     */
    public static DailyMachineShortageQuotaPlan prepareShortageQuota(LhScheduleContext context,
                                                                      SkuScheduleDTO sku,
                                                                      String sceneName) {
        DailyMachineShortageQuotaPlan plan = new DailyMachineShortageQuotaPlan();
        plan.setShortageAddMachineThreshold(resolveShortageAddMachineThreshold(context));
        if (Objects.isNull(context) || Objects.isNull(sku)) {
            return plan;
        }
        sku.setStrictNewSpecShortageOnly(false);
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap =
                resolveEffectiveQuotaMap(context, sku);
        int windowDayPlanQty = sumDayPlanQty(quotaMap);
        int historyShortageQty = Math.max(0, sku.getMonthlyHistoryShortageQty());
        int effectiveCarryForwardQty = Math.max(0, sku.getEffectiveCarryForwardQty());
        // additionalShortageQty 表示“本月历史欠产尚未追加到账本的差额”，用于避免同账本多 SKU 重复追补。
        int additionalShortageQty = Math.max(0, historyShortageQty - effectiveCarryForwardQty);
        if (additionalShortageQty > 0) {
            int actualAppendShortageQty = appendShortageToFirstQuota(
                    sku, quotaMap, additionalShortageQty, sceneName);
            if (actualAppendShortageQty > 0) {
                sku.setEffectiveCarryForwardQty(effectiveCarryForwardQty + actualAppendShortageQty);
            }
            syncSharedQuotaEffectiveCarryForwardQty(context, sku, sku.getEffectiveCarryForwardQty());
        }
        boolean noWindowPlan = !CollectionUtils.isEmpty(quotaMap) && windowDayPlanQty <= 0;
        // quotaRemainingQty 是账本维度剩余额度，已包含继承扣减、历史欠产追加和滚动借用后的结果。
        int quotaRemainingQty = SkuDailyPlanQuotaUtil.sumRemainingQty(quotaMap);
        plan.setNoWindowPlan(noWindowPlan);
        plan.setWindowDayPlanQty(windowDayPlanQty);
        plan.setHistoryShortageQty(historyShortageQty);
        plan.setAdditionalShortageQty(additionalShortageQty);
        plan.setQuotaRemainingQty(quotaRemainingQty);
        plan.setFutureMonthPlanQtyAfterWindow(Math.max(0, sku.getFutureMonthPlanQtyAfterWindow()));
        if (historyShortageQty <= 0) {
            return plan;
        }
        if (noWindowPlan) {
            /*
             * 窗口无日计划时必须继续看 T+3 到月底计划：
             * 1. 月底仍有计划，说明当前窗口只是临时无 dayN，不能把后续计划提前消耗；
             *    本轮只允许补本月 T 日前已真实发生的历史欠产，目标量必须严格等于 historyShortageQty。
             * 2. 月底也无计划，说明本月后续没有日计划承接，可以交给已有收尾目标量口径清量。
             * “月底仍有计划”按业务口径只统计当前自然月窗口结束后到月末，不得把下月计划视为月底计划，
             * 避免下月计划提前消耗或把本月收尾清量误判为仅补欠产。
             */
            int strictTargetQty = historyShortageQty;
            plan.setStrictTargetQty(strictTargetQty);
            int currentMonthPlanQtyAfterWindow = resolveCurrentMonthPlanQtyAfterWindow(context, sku);
            if (currentMonthPlanQtyAfterWindow > 0) {
                sku.setStrictNewSpecShortageOnly(true);
                sku.setTargetScheduleQty(strictTargetQty);
                sku.setWindowPlanQty(strictTargetQty);
                // 仅补欠产不能沿用已被放大的账本剩余额度，否则会提前消耗 T+3 到月底后续计划。
                capDailyQuotaRemainingToTarget(sku, quotaMap, strictTargetQty);
                sku.setWindowRemainingPlanQty(strictTargetQty);
                log.info("{}窗口无日计划但本月月底仍有计划，仅补本月欠产, materialCode: {}, "
                                + "historyShortageQty: {}, currentMonthPlanQtyAfterWindow: {}, "
                                + "futurePlanQtyAfterWindow: {}, strictTargetQty: {}",
                        sceneName, sku.getMaterialCode(), historyShortageQty,
                        currentMonthPlanQtyAfterWindow, sku.getFutureMonthPlanQtyAfterWindow(), strictTargetQty);
                return plan;
            }
            plan.setForceEndingByNoFuturePlan(true);
            log.info("{}窗口及本月月底均无日计划，按收尾清量处理, materialCode: {}, "
                            + "historyShortageQty: {}, currentMonthPlanQtyAfterWindow: {}, "
                            + "futurePlanQtyAfterWindow: {}, targetQty: {}",
                    sceneName, sku.getMaterialCode(), historyShortageQty, currentMonthPlanQtyAfterWindow,
                    sku.getFutureMonthPlanQtyAfterWindow(), sku.resolveTargetScheduleQty());
            return plan;
        }
        boolean strictEnding = sku.isStrictTargetQty()
                && SkuTagEnum.ENDING.getCode().equals(sku.getSkuTag());
        int strictTargetQty = strictEnding ? Math.max(0, sku.resolveTargetScheduleQty()) : 0;
        int syntheticWindowPlanQty = Math.max(0, windowDayPlanQty) + historyShortageQty;
        sku.setWindowPlanQty(syntheticWindowPlanQty);
        sku.setWindowRemainingPlanQty(quotaRemainingQty > 0 ? quotaRemainingQty : syntheticWindowPlanQty);
        if (!strictEnding) {
            sku.setTargetScheduleQty(Math.max(sku.resolveTargetScheduleQty(), sku.getWindowRemainingPlanQty()));
        } else {
            // 收尾目标已经按硫化余量/胎胚库存收口，欠产账本只用于追溯，不能再次抬高严格排产上限。
            sku.setTargetScheduleQty(strictTargetQty);
            log.info("{}严格目标保护命中，欠产账本不抬高收尾目标, materialCode: {}, "
                            + "strictTargetQty: {}, historyShortageQty: {}, windowRemainingQty: {}",
                    sceneName, sku.getMaterialCode(), strictTargetQty, historyShortageQty,
                    sku.getWindowRemainingPlanQty());
        }
        log.info("{}欠产增机台判断准备完成, materialCode: {}, scheduleDate: {}, "
                        + "historyShortageQty: {}, threshold: {}, scheduleDayFinishQty: {}, "
                        + "windowPlanQty: {}, windowRemainingQty: {}, futurePlanQtyAfterWindow: {}",
                sceneName, sku.getMaterialCode(), LhScheduleTimeUtil.formatDate(context.getScheduleDate()),
                historyShortageQty, plan.getShortageAddMachineThreshold(), sku.getScheduleDayFinishQty(),
                sku.getWindowPlanQty(), sku.getWindowRemainingPlanQty(), sku.getFutureMonthPlanQtyAfterWindow());
        return plan;
    }

    /**
     * 只读判断新增SKU是否因“窗口和本月月底均无计划”需要按收尾清量处理。
     *
     * <p>机台驱动竞争前不能先执行欠产账本入账，否则正式提交阶段重复调用
     * {@link #prepareShortageQuota} 时可能污染目标量、窗口余量或共享日计划账本。
     * 本方法只复用正式准备的判断输入，不修改任何SKU和账本状态。</p>
     *
     * @param context 排程上下文
     * @param sku 新增排产SKU
     * @return true-窗口与本月月底均无计划且存在本月历史欠产，需要按收尾清量处理；false-不命中
     */
    public static boolean isForceEndingByNoFuturePlan(LhScheduleContext context,
                                                      SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || Math.max(0, sku.getMonthlyHistoryShortageQty()) <= 0) {
            return false;
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap =
                resolveEffectiveQuotaMap(context, sku);
        boolean noWindowPlan = !CollectionUtils.isEmpty(quotaMap)
                && sumDayPlanQty(quotaMap) <= 0;
        return noWindowPlan && resolveCurrentMonthPlanQtyAfterWindow(context, sku) <= 0;
    }

    /**
     * 汇总当前排程窗口结束后到本月末的原始定稿月计划量。
     * <p>“月底仍有计划”的业务口径仅指当前自然月 T+3～月末，不得把下月计划视为月底计划：
     * 若把下月计划计入，窗口无计划的续作/新增 SKU 会误判为“仅补本月欠产”，
     * 导致本月已无日计划承接的硫化余量不能按收尾清量排产。</p>
     *
     * @param context 排程上下文
     * @param sku 待判断 SKU
     * @return 当前月窗口结束次日到月末的原始日计划量汇总；无计划或无法解析时返回 0
     */
    private static int resolveCurrentMonthPlanQtyAfterWindow(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || Objects.isNull(context.getWindowEndDate())
                || StringUtils.isEmpty(sku.getMaterialCode())) {
            return 0;
        }
        LocalDate windowEndDate = context.getWindowEndDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate cursor = windowEndDate.plusDays(1);
        LocalDate monthEndDate = windowEndDate.withDayOfMonth(windowEndDate.lengthOfMonth());
        int planQty = 0;
        while (!cursor.isAfter(monthEndDate)) {
            planQty += MonthPlanDateResolver.resolveDayQty(
                    context, sku.getMaterialCode(), sku.getProductStatus(), cursor);
            cursor = cursor.plusDays(1);
        }
        return Math.max(0, planQty);
    }

    /**
     * 判断SKU是否需要继续尝试下一台机台。
     * <p>小额历史欠产未超阈值时，如果后续日计划已满足，则不再为了首日历史欠产余额扩机台。</p>
     *
     * <p>该方法只回答“是否继续加机台”，不代表当前 SKU 是否还有月计划剩余；
     * 月计划剩余可能继续留到后续窗口滚动处理。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-需要继续增机台；false-当前机台已满足规则
     */
    public static boolean needMoreMachine(LhScheduleContext context, SkuScheduleDTO sku) {
        if (sku != null && sku.isEndingDeferredExpansion()) {
            EndingDeferredExpansionDecision decision = SkuEndingDeferredExpansionPolicy.evaluate(context, sku);
            // 尚未确认首日时这里只判断需求未清，不用T日容量截断后续日候选；日期门禁统一做实际日评估。
            return SkuEndingDeferredExpansionPolicy.resolveFirstProductionDate(context, sku) == null
                    ? decision.isApplicable() && decision.getRemainingQty() > 0 : decision.needsExpansion();
        }

        if (isSmallShortageRollingSatisfied(context, sku)) {
            // 欠产未超过阈值且后续日计划已被当前产能覆盖时，停止继续追加机台。
            return false;
        }
        if (Objects.nonNull(sku) && sku.getRemainingScheduleQty() > 0) {
            return true;
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap =
                resolveEffectiveQuotaMap(context, sku);
        if (CollectionUtils.isEmpty(quotaMap)) {
            return false;
        }
        for (SkuDailyPlanQuotaDTO quota : quotaMap.values()) {
            if (Objects.nonNull(quota) && quota.getRemainingQty() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断小额历史欠产是否已满足后续日计划支撑要求。
     * <p>用于“不要仅因小额欠产盲目加机台”的公共口径：首日历史欠产可以滚动，
     * 但后续 dayN 计划不能被当前机台产能拖垮。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-后续日计划已满足，不继续增机台
     */
    public static boolean isSmallShortageRollingSatisfied(LhScheduleContext context, SkuScheduleDTO sku) {
        return shouldAllowSmallShortageRolling(context, sku)
                && isFutureQuotaSatisfied(context, sku);
    }

    /**
     * 判断是否属于欠产未超阈值的小欠产滚动场景。
     * <p>历史欠产为 0 时，仅在“本轮目标量高于窗口计划量、且后续日计划仍需承接”的 spillover 场景下沿用该口径，
     * 避免退回窗口需消化量强制补机，同时不影响正式新增的正常扩机。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-小欠产后看；false-按普通缺口处理
     */
    public static boolean shouldAllowSmallShortageRolling(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || sku.isStrictNewSpecShortageOnly()
                || Math.max(0, sku.getWindowPlanQty()) <= 0) {
            return false;
        }
        int historyShortageQty = Math.max(0, sku.getMonthlyHistoryShortageQty());
        if (historyShortageQty > 0) {
            return historyShortageQty <= resolveShortageAddMachineThreshold(context);
        }
        return isZeroHistoryWindowSpilloverScenario(sku);
    }

    /**
     * 判断除首日以外的后续日计划额度是否已经满足。
     * <p>首日通常承接历史欠产，不能单独作为是否继续扩机台的决定项；
     * 这里从第二个业务日开始检查，确认后续 dayN 已无剩余额度。</p>
     *
     * @param sku SKU
     * @return true-后续日期无剩余额度；false-仍有后续日计划未满足
     */
    public static boolean isFutureQuotaSatisfied(SkuScheduleDTO sku) {
        return isFutureQuotaSatisfied(null, sku);
    }

    /**
     * 判断除首日外的后续日计划额度是否已经满足，并优先读取提前生产临时运行视图。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-后续日期无剩余额度；false-仍有后续日计划未满足
     */
    public static boolean isFutureQuotaSatisfied(LhScheduleContext context, SkuScheduleDTO sku) {
        Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap =
                resolveEffectiveQuotaMap(context, sku);
        if (Objects.isNull(sku) || CollectionUtils.isEmpty(quotaMap)) {
            return false;
        }
        /*
         * 新增排产 T+2 后看 T+3 时，T+3 不进入 T~T+2 扣账账本；
         * 如果这里仍只看窗口内账本，会在第一台机台排满后误判“后续日计划已满足”，
         * 导致满足 T+3 所需的第二台机台无法继续尝试。
         */
        if (Math.max(0, sku.getNextDayPlanQtyAfterWindow()) > 0) {
            return false;
        }
        boolean first = true;
        for (SkuDailyPlanQuotaDTO quota : quotaMap.values()) {
            if (Objects.isNull(quota)) {
                continue;
            }
            if (first) {
                first = false;
                continue;
            }
            if (Math.max(0, quota.getRemainingQty()) > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断当前机台数是否已满足排程窗口及T+3的统一目标机台数。
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @return true-当前机台数已满足；false-存在需要增机的自然日
     */
    public static boolean isDailyLookAheadCapacitySatisfied(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType) {
        return Objects.isNull(resolveFirstDailyLookAheadAddMachineDate(
                dailyMouldCalcService, context, sku, activeMachineCount, scheduleType, null));
    }

    /**
     * 兼容历史测试的旧签名，生产代码不得使用。
     */
    @Deprecated
    public static boolean isDailyLookAheadCapacitySatisfied(LhScheduleContext context,
                                                            SkuScheduleDTO sku,
                                                            int activeMachineCount,
                                                            String scheduleType) {
        return isDailyLookAheadCapacitySatisfied(
                TEST_COMPATIBLE_REQUIRED_MACHINE_READER,
                context, sku, activeMachineCount, scheduleType);
    }

    /**
     * 从统一目标机台数Map解析首次需要增加机台的自然日。
     * <p>窗口内已有机台只有当天与次日均存在目标台数缺口时才允许增机，避免补回MES已提前减少的机台。
     * 保留原T+3及窗口外提前生产来源判断，目标总机台数仍只读取初始化阶段快照，
     * 不根据日计划量、日标准产能、历史欠产或窗口剩余目标量重复推算。</p>
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @return 首次需要加机台的自然日；没有缺口时返回null
     */
    public static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType) {
        return resolveFirstDailyLookAheadAddMachineDate(
                dailyMouldCalcService, context, sku, activeMachineCount, scheduleType, null);
    }

    /**
     * 兼容历史测试的旧签名，生产代码不得使用。
     */
    @Deprecated
    public static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType) {
        return resolveFirstDailyLookAheadAddMachineDate(
                TEST_COMPATIBLE_REQUIRED_MACHINE_READER,
                context, sku, activeMachineCount, scheduleType, null);
    }

    /**
     * 从统一目标机台数Map解析首次需要增加机台的自然日（支持指定起始日）。
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @param startDate 最早参与判断的自然日；为空时从T日开始
     * @return 首次需要加机台的自然日；没有缺口时返回null
     */
    public static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType,
            LocalDate startDate) {
        return resolveFirstDailyLookAheadAddMachineDate(
                dailyMouldCalcService, context, sku, activeMachineCount,
                scheduleType, startDate, null);
    }

    /**
     * 从统一目标机台数Map解析首次需要增加机台的自然日（支持指定扫描截止日）。
     *
     * <p>收尾延期补偿先由独立公共策略判断首个可排日缺口；其他来源按当天及次日统一Map判断。
     * 普通新增保留窗口结束后一天的扫描范围；续作增机提前由调用方显式传入固定提前生产截止日，
     * 窗口外需求来源继续使用原提前生产准入，不扩大本次普通增机规则的作用范围。</p>
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @param startDate 最早参与判断的自然日；为空时从T日开始
     * @param specifiedScanEndDate 指定扫描截止日；为空时沿用窗口结束后一天
     * @return 首次需要加机台的自然日；没有缺口时返回null
     */
    public static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType,
            LocalDate startDate,
            LocalDate specifiedScanEndDate) {
        return resolveFirstDailyLookAheadAddMachineDate(dailyMouldCalcService, context, sku,
                activeMachineCount, scheduleType, startDate, specifiedScanEndDate, true);
    }

    /**
     * 按原始dayN冻结结构收尾专用流程准入，欠产追补不反向触发该流程的原机截短。
     *
     * @param service 统一目标维度查询服务
     * @param context 排程上下文
     * @param sku 原续作来源
     * @param activeMachineCount 截短前原机台数
     * @param scanEndDate 原有扫描截止日
     * @return 原始月计划首次增机日，无缺口时为空
     */
    public static LocalDate resolveFirstBasePlanAddMachineDate(ILhDailyMouldCalcService service,
            LhScheduleContext context, SkuScheduleDTO sku, int activeMachineCount, LocalDate scanEndDate) {
        return resolveFirstDailyLookAheadAddMachineDate(service, context, sku, activeMachineCount,
                ScheduleTypeEnum.CONTINUOUS.getCode(), null, scanEndDate, false);
    }

    /**
     * 在同一日期扫描及维度校验下解析有效目标或原始准入目标，避免维护两套后看算法。
     *
     * @param dailyMouldCalcService 目标查询服务
     * @param context 排程上下文
     * @param sku 当前来源
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志
     * @param startDate 最早参与日期
     * @param specifiedScanEndDate 指定扫描截止日
     * @param includeShortageDemand 是否包含追补，仅原dayN专用准入为false
     * @return 首次存在合法缺口的日期，无缺口时为空
     */
    private static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService, LhScheduleContext context, SkuScheduleDTO sku,
            int activeMachineCount, String scheduleType, LocalDate startDate,
            LocalDate specifiedScanEndDate, boolean includeShortageDemand) {
        if (sku != null && sku.isEndingDeferredExpansion()) {
            return SkuEndingDeferredExpansionPolicy.resolveAttemptDate(context, sku, startDate);
        }
        if (Objects.isNull(dailyMouldCalcService) || Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getMaterialCode()) || StringUtils.isEmpty(sku.getProductStatus())
                || Math.max(0, activeMachineCount) <= 0 || Objects.isNull(context.getScheduleDate())
                || Objects.isNull(context.getWindowEndDate())) {
            return null;
        }
        LocalDate scheduleStartDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate scanStartDate = Objects.nonNull(startDate) && startDate.isAfter(scheduleStartDate)
                ? startDate : scheduleStartDate;
        LocalDate defaultScanEndDate = context.getWindowEndDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1);
        LocalDate scanEndDate = Objects.nonNull(specifiedScanEndDate)
                && specifiedScanEndDate.isAfter(defaultScanEndDate)
                ? specifiedScanEndDate : defaultScanEndDate;
        for (LocalDate productionDate = scanStartDate;
             !productionDate.isAfter(scanEndDate);
             productionDate = productionDate.plusDays(1)) {
            if (!dailyMouldCalcService.hasRequiredMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate)) {
                // 扩张型动作遇到缺失维度时不新增，同时调用统一入口输出可对账警告。
                dailyMouldCalcService.getRequiredMachineCount(
                        context, sku.getMaterialCode(), sku.getProductStatus(), productionDate);
                continue;
            }
            int targetMachineCount = includeShortageDemand
                    ? dailyMouldCalcService.getRequiredMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate)
                    : ShortageMachineDemandCalculator.resolveBaseMachineCount(
                    context, sku.getMaterialCode(), sku.getProductStatus(), productionDate);
            boolean addMachine = targetMachineCount > Math.max(0, activeMachineCount)
                    && isNextDayMachineDemandUnmet(dailyMouldCalcService, context, sku,
                    productionDate, activeMachineCount, null, includeShortageDemand);
            log.info("统一Map增机台逐日判断, factoryCode: {}, batchNo: {}, materialCode: {}, productStatus: {}, "
                            + "scheduleType: {}, productionDate: {}, targetMachineCount: {}, "
                            + "currentEffectiveMachineCount: {}, addMachine: {}, includeShortageDemand: {}",
                    context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                    scheduleType, productionDate, targetMachineCount, activeMachineCount, addMachine,
                    includeShortageDemand);
            if (addMachine) {
                return productionDate;
            }
        }
        return null;
    }

    /**
     * 按基础月计划核对正式窗口增机所需的次日需求，供原机限量前判断准入。
     *
     * @param service 目标机台数查询服务
     * @param context 排程上下文
     * @param sku 续作来源
     * @param date 正式窗口业务日
     * @param activeCount 当天保留的物理机台数
     * @return 满足普通增机次日条件时返回真
     */
    public static boolean hasBasePlanNextDayDemand(ILhDailyMouldCalcService service, LhScheduleContext context,
            SkuScheduleDTO sku, LocalDate date, int activeCount) {
        return isNextDayMachineDemandUnmet(service, context, sku, date, activeCount, null, false);
    }

    /**
     * 核对窗口内普通增机的次日需求，防止仅凭当天目标差额恢复MES已提前减少的机台。
     * 累计净欠产的独立后置增机不参与普通次日后看。
     * 首台、已批准的提前生产和窗口外计划来源仍由原准入处理；次日Map缺失时不授予普通增机资格。
     *
     * @param service 统一目标机台数查询服务
     * @param context 排程上下文
     * @param sku 当前物料及产品状态
     * @param productionDate 目标需求业务日
     * @param activeMachineCount 当前已落实的有效物理机台数
     * @param previewPlan 当前已批准的提前生产预览，普通增机时为空
     * @return 次日仍缺机或本次不属于窗口内普通增机时返回true
     */
    private static boolean isNextDayMachineDemandUnmet(ILhDailyMouldCalcService service,
                                                       LhScheduleContext context,
                                                       SkuScheduleDTO sku,
                                                       LocalDate productionDate,
                                                       int activeMachineCount,
                                                       EarlyProductionRuntimePlan previewPlan) {
        return isNextDayMachineDemandUnmet(service, context, sku, productionDate,
                activeMachineCount, previewPlan, true);
    }

    /**
     * 按调用方的目标视图执行次日门禁，原dayN准入不消费追补身份。
     *
     * @param service 目标维度及有效目标查询服务
     * @param context 排程上下文
     * @param sku 当前来源
     * @param productionDate 需求业务日
     * @param activeMachineCount 有效物理机台数
     * @param previewPlan 已批准的提前生产预览
     * @param includeShortageDemand 是否允许读取追补目标
     * @return 次日仍缺机或已有允许当前日增机的独立依据时为true
     */
    private static boolean isNextDayMachineDemandUnmet(ILhDailyMouldCalcService service,
            LhScheduleContext context, SkuScheduleDTO sku, LocalDate productionDate,
            int activeMachineCount, EarlyProductionRuntimePlan previewPlan, boolean includeShortageDemand) {
        EarlyProductionRuntimePlan runtimePlan = context.getEarlyProductionRuntimePlan(sku);
        if (Objects.nonNull(previewPlan) || (Objects.nonNull(runtimePlan) && runtimePlan.isActive())) {
            // 已批准的提前生产按冻结来源日及投影执行，不能重新按窗口内普通需求推迟或撤销。
            return true;
        }
        LocalDate windowEndDate = context.getWindowEndDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        if (activeMachineCount <= 0 || productionDate.isAfter(windowEndDate)) {
            return true;
        }
        LocalDate nextDate = productionDate.plusDays(1);
        if (!service.hasRequiredMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(), nextDate)) {
            // 缺失维度不是零需求，沿统一入口记录警告，不能凭当天差额自行补机。
            service.getRequiredMachineCount(context, sku.getMaterialCode(), sku.getProductStatus(), nextDate);
            return false;
        }
        int nextTargetMachineCount = includeShortageDemand
                ? service.getRequiredMachineCount(context, sku.getMaterialCode(), sku.getProductStatus(), nextDate)
                : ShortageMachineDemandCalculator.resolveBaseMachineCount(
                context, sku.getMaterialCode(), sku.getProductStatus(), nextDate);
        boolean unmet = nextTargetMachineCount > activeMachineCount;
        if (!unmet && log.isInfoEnabled()) {
            log.info("普通增机次日需求已满足，保留已有机台, factoryCode: {}, batchNo: {}, materialCode: {}, "
                            + "productStatus: {}, productionDate: {}, nextDate: {}, "
                            + "nextTargetMachineCount: {}, currentEffectiveMachineCount: {}, addMachine: false",
                    context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(),
                    productionDate, nextDate, nextTargetMachineCount, activeMachineCount);
        }
        return unmet;
    }

    /**
     * 兼容历史测试的旧签名，生产代码不得使用。
     */
    @Deprecated
    public static LocalDate resolveFirstDailyLookAheadAddMachineDate(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType,
            LocalDate startDate) {
        return resolveFirstDailyLookAheadAddMachineDate(
                TEST_COMPATIBLE_REQUIRED_MACHINE_READER,
                context, sku, activeMachineCount, scheduleType, startDate);
    }

    /**
     * 兼容原“原始dayN首次增机日”调用入口，实际统一委托目标机台数Map。
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @return 首次需要加机台的自然日；没有缺口时返回null
     */
    public static LocalDate resolveFirstOriginalDayPlanAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType) {
        return resolveFirstDailyLookAheadAddMachineDate(
                dailyMouldCalcService, context, sku, activeMachineCount, scheduleType, null);
    }

    /**
     * 兼容历史测试的旧签名，生产代码不得使用。
     */
    @Deprecated
    public static LocalDate resolveFirstOriginalDayPlanAddMachineDate(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType) {
        return resolveFirstOriginalDayPlanAddMachineDate(
                TEST_COMPATIBLE_REQUIRED_MACHINE_READER,
                context, sku, activeMachineCount, scheduleType, null);
    }

    /**
     * 兼容原“原始dayN首次增机日”指定起始日调用入口，实际统一委托目标机台数Map。
     *
     * @param dailyMouldCalcService 目标机台数统一查询服务
     * @param context 排程上下文
     * @param sku SKU
     * @param activeMachineCount 当前有效机台数
     * @param scheduleType 排程类型，仅用于日志区分
     * @param startDate 最早参与判断的自然日
     * @return 首次需要加机台的自然日；没有缺口时返回null
     */
    public static LocalDate resolveFirstOriginalDayPlanAddMachineDate(
            ILhDailyMouldCalcService dailyMouldCalcService,
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType,
            LocalDate startDate) {
        return resolveFirstDailyLookAheadAddMachineDate(
                dailyMouldCalcService, context, sku, activeMachineCount, scheduleType, startDate);
    }

    /**
     * 兼容历史测试的旧签名，生产代码不得使用。
     */
    @Deprecated
    public static LocalDate resolveFirstOriginalDayPlanAddMachineDate(
            LhScheduleContext context,
            SkuScheduleDTO sku,
            int activeMachineCount,
            String scheduleType,
            LocalDate startDate) {
        return resolveFirstOriginalDayPlanAddMachineDate(
                TEST_COMPATIBLE_REQUIRED_MACHINE_READER,
                context, sku, activeMachineCount, scheduleType, startDate);
    }

    private static LocalDate resolveNextProductionDate(Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
                                                       LocalDate productionDate) {
        if (CollectionUtils.isEmpty(quotaMap) || Objects.isNull(productionDate)) {
            return null;
        }
        for (LocalDate nextProductionDate : quotaMap.keySet()) {
            if (Objects.nonNull(nextProductionDate) && nextProductionDate.isAfter(productionDate)) {
                return nextProductionDate;
            }
        }
        return null;
    }

    private static boolean isZeroHistoryWindowSpilloverScenario(SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return false;
        }
        int windowPlanQty = Math.max(0, sku.getWindowPlanQty());
        int currentTargetQty = Math.max(0, sku.resolveTargetScheduleQty());
        int shiftFillOverQty = Math.max(0, sku.getShiftFillOverQty());
        // 新增主循环会临时把 targetScheduleQty 改成本机台计划量，不能据此丢失“窗口计划外补满尾量”的场景标识。
        if (currentTargetQty <= windowPlanQty && shiftFillOverQty <= 0) {
            return false;
        }
        boolean first = true;
        for (SkuDailyPlanQuotaDTO quota : sku.getDailyPlanQuotaMap().values()) {
            if (Objects.isNull(quota)) {
                continue;
            }
            if (first) {
                first = false;
                continue;
            }
            if (Math.max(0, quota.getDayPlanQty()) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 构建 dayN 节奏模拟账本快照。
     * <p>dayN 只用于判断排产节奏、资源和增机台日期，不得被本轮剩余目标量截断。</p>
     *
     * @param quotaMap 原日计划账本
     * @param remainingTargetQty 本轮剩余目标量，仅保留兼容签名，不参与 dayN 节奏截断
     * @return 模拟账本
     */
    public static Map<LocalDate, SkuDailyPlanQuotaDTO> buildSimulationQuotaMap(
            Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
            int remainingTargetQty) {
        return buildDailyRhythmSimulationQuotaMap(quotaMap);
    }

    /**
     * 构建严格扣账试算账本快照。
     * <p>仅用于实际班次扣账前的额度预演，允许按目标量截断；新增排产 dayN 扩机台模拟不得调用该方法。</p>
     *
     * @param quotaMap 原日计划账本
     * @param remainingTargetQty 本轮剩余目标量
     * @return 目标截断后的模拟账本
     */
    public static Map<LocalDate, SkuDailyPlanQuotaDTO> buildTargetCappedSimulationQuotaMap(
            Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
            int remainingTargetQty) {
        if (CollectionUtils.isEmpty(quotaMap)) {
            return new LinkedHashMap<LocalDate, SkuDailyPlanQuotaDTO>(0);
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> simulationQuotaMap =
                new LinkedHashMap<LocalDate, SkuDailyPlanQuotaDTO>(Math.max(4, quotaMap.size() * 2));
        int remainingLimitQty = Math.max(0, remainingTargetQty);
        boolean hasTargetLimit = remainingTargetQty > 0;
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : quotaMap.entrySet()) {
            SkuDailyPlanQuotaDTO sourceQuota = entry.getValue();
            if (Objects.isNull(sourceQuota)) {
                continue;
            }
            SkuDailyPlanQuotaDTO quota = new SkuDailyPlanQuotaDTO();
            quota.setMaterialCode(sourceQuota.getMaterialCode());
            quota.setProductionDate(sourceQuota.getProductionDate());
            int remainingQty = Math.max(0, sourceQuota.getRemainingQty());
            int dayPlanQty = Math.max(0, sourceQuota.getDayPlanQty());
            if (hasTargetLimit) {
                remainingQty = Math.min(remainingQty, remainingLimitQty);
                dayPlanQty = Math.min(dayPlanQty, remainingQty);
                remainingLimitQty -= remainingQty;
            }
            quota.setDayPlanQty(dayPlanQty);
            quota.setRemainingQty(remainingQty);
            simulationQuotaMap.put(entry.getKey(), quota);
        }
        return simulationQuotaMap;
    }

    /**
     * 构建不按业务目标截断的 dayN 节奏账本。
     *
     * @param quotaMap 原日计划账本
     * @return 完整 dayN 节奏账本
     */
    private static Map<LocalDate, SkuDailyPlanQuotaDTO> buildDailyRhythmSimulationQuotaMap(
            Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap) {
        if (CollectionUtils.isEmpty(quotaMap)) {
            return new LinkedHashMap<LocalDate, SkuDailyPlanQuotaDTO>(0);
        }
        Map<LocalDate, SkuDailyPlanQuotaDTO> simulationQuotaMap =
                new LinkedHashMap<LocalDate, SkuDailyPlanQuotaDTO>(Math.max(4, quotaMap.size() * 2));
        for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : quotaMap.entrySet()) {
            SkuDailyPlanQuotaDTO sourceQuota = entry.getValue();
            if (Objects.isNull(sourceQuota)) {
                continue;
            }
            SkuDailyPlanQuotaDTO quota = new SkuDailyPlanQuotaDTO();
            quota.setMaterialCode(sourceQuota.getMaterialCode());
            quota.setProductionDate(sourceQuota.getProductionDate());
            quota.setDayPlanQty(Math.max(0, sourceQuota.getDayPlanQty()));
            quota.setRemainingQty(Math.max(0, sourceQuota.getRemainingQty()));
            simulationQuotaMap.put(entry.getKey(), quota);
        }
        return simulationQuotaMap;
    }

    /**
     * 获取新增排产欠产增机台阈值。
     *
     * @param context 排程上下文
     * @return 欠产阈值
     */
    public static int resolveShortageAddMachineThreshold(LhScheduleContext context) {
        LhScheduleConfig scheduleConfig = context == null ? null : context.getScheduleConfig();
        if (scheduleConfig == null) {
            return LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD;
        }
        return scheduleConfig.getNewSpecShortageAddMachineThreshold();
    }

    /**
     * 将本月历史欠产差额追加到首日日计划账本。
     *
     * @param sku SKU
     * @param shortageQty 欠产差额
     * @param sceneName 场景名称
     */
    private static int appendShortageToFirstQuota(SkuScheduleDTO sku,
                                                  Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
                                                  int shortageQty,
                                                  String sceneName) {
        if (Objects.isNull(sku) || shortageQty <= 0 || CollectionUtils.isEmpty(quotaMap)) {
            return 0;
        }
        SkuDailyPlanQuotaDTO firstQuota = quotaMap.values().iterator().next();
        if (Objects.isNull(firstQuota)) {
            return 0;
        }
        firstQuota.setRemainingQty(Math.max(0, firstQuota.getRemainingQty()) + shortageQty);
        SkuDailyPlanQuotaUtil.refreshRollingFields(quotaMap);
        log.info("{}本月历史欠产差额追加到首日账本, materialCode: {}, shortageQty: {}, firstDate: {}, "
                        + "windowRemainingQty: {}",
                sceneName, sku.getMaterialCode(), shortageQty, firstQuota.getProductionDate(),
                SkuDailyPlanQuotaUtil.sumRemainingQty(quotaMap));
        return shortageQty;
    }

    /**
     * 同步共享日计划账本的历史欠产入账状态。
     *
     * @param context 排程上下文
     * @param sourceSku 当前SKU
     * @param effectiveCarryForwardQty 已入账历史欠产量
     */
    public static void syncSharedQuotaEffectiveCarryForwardQty(LhScheduleContext context,
                                                               SkuScheduleDTO sourceSku,
                                                               int effectiveCarryForwardQty) {
        if (Objects.isNull(sourceSku) || CollectionUtils.isEmpty(sourceSku.getDailyPlanQuotaMap())) {
            return;
        }
        sourceSku.setEffectiveCarryForwardQty(Math.max(0, effectiveCarryForwardQty));
        if (Objects.isNull(context)) {
            return;
        }
        Set<SkuScheduleDTO> visitedSkuSet = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(8));
        syncSharedQuotaEffectiveCarryForwardQty(context.getNewSpecSkuList(), sourceSku,
                effectiveCarryForwardQty, visitedSkuSet);
        syncSharedQuotaEffectiveCarryForwardQty(context.getContinuousSkuList(), sourceSku,
                effectiveCarryForwardQty, visitedSkuSet);
        if (!CollectionUtils.isEmpty(context.getStructureSkuMap())) {
            for (List<SkuScheduleDTO> skuList : context.getStructureSkuMap().values()) {
                syncSharedQuotaEffectiveCarryForwardQty(skuList, sourceSku,
                        effectiveCarryForwardQty, visitedSkuSet);
            }
        }
    }

    /**
     * 同步同账本SKU的历史欠产入账状态。
     *
     * @param skuList 待检查SKU集合
     * @param sourceSku 当前SKU
     * @param effectiveCarryForwardQty 已入账历史欠产量
     * @param visitedSkuSet 已处理SKU集合
     */
    private static void syncSharedQuotaEffectiveCarryForwardQty(List<SkuScheduleDTO> skuList,
                                                                SkuScheduleDTO sourceSku,
                                                                int effectiveCarryForwardQty,
                                                                Set<SkuScheduleDTO> visitedSkuSet) {
        if (CollectionUtils.isEmpty(skuList) || Objects.isNull(sourceSku) || Objects.isNull(visitedSkuSet)) {
            return;
        }
        for (SkuScheduleDTO sku : skuList) {
            if (Objects.isNull(sku) || visitedSkuSet.contains(sku)
                    || sku.getDailyPlanQuotaMap() != sourceSku.getDailyPlanQuotaMap()) {
                continue;
            }
            visitedSkuSet.add(sku);
            sku.setEffectiveCarryForwardQty(Math.max(0, effectiveCarryForwardQty));
        }
    }

    /**
     * 将窗口日计划账本剩余额度收敛到本月历史欠产目标量。
     * <p>窗口无日计划但月底仍有计划时，账本中只允许保留本月 T 日前欠产；
     * 如果共享账本或历史兼容数据已经带入更大剩余额度，必须在这里按目标量截断，
     * 避免 S4.5 后续扣账时提前消耗 T+3 到月底的未来日计划。</p>
     *
     * @param sku SKU
     * @param targetQty 本月历史欠产补排目标量
     */
    private static void capDailyQuotaRemainingToTarget(SkuScheduleDTO sku,
                                                       Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap,
                                                       int targetQty) {
        if (Objects.isNull(sku) || CollectionUtils.isEmpty(quotaMap)) {
            return;
        }
        int remainingLimitQty = Math.max(0, targetQty);
        for (SkuDailyPlanQuotaDTO quota : quotaMap.values()) {
            if (Objects.isNull(quota)) {
                continue;
            }
            int cappedRemainingQty = Math.min(Math.max(0, quota.getRemainingQty()), remainingLimitQty);
            quota.setRemainingQty(cappedRemainingQty);
            remainingLimitQty -= cappedRemainingQty;
        }
        SkuDailyPlanQuotaUtil.refreshRollingFields(quotaMap);
    }

    /**
     * 汇总窗口日计划量。
     *
     * @param quotaMap 当前生效的日计划账本
     * @return 日计划量合计
     */
    private static int sumDayPlanQty(Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap) {
        if (CollectionUtils.isEmpty(quotaMap)) {
            return 0;
        }
        int totalQty = 0;
        for (SkuDailyPlanQuotaDTO quota : quotaMap.values()) {
            if (Objects.isNull(quota)) {
                continue;
            }
            totalQty += Math.max(0, quota.getDayPlanQty());
        }
        return Math.max(0, totalQty);
    }

    /**
     * 解析当前排产阶段统一使用的日计划账本。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return 提前生产临时账本或 SKU 原始账本
     */
    private static Map<LocalDate, SkuDailyPlanQuotaDTO> resolveEffectiveQuotaMap(
            LhScheduleContext context,
            SkuScheduleDTO sku) {
        if (Objects.nonNull(context)) {
            return context.resolveEffectiveDailyPlanQuotaMap(sku);
        }
        return Objects.isNull(sku) ? null : sku.getDailyPlanQuotaMap();
    }

}
