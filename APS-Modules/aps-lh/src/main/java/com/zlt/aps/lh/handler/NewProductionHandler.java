package com.zlt.aps.lh.handler;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.entity.LhUnscheduledResult;
import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.NewSpecDelayDaysResolver;
import com.zlt.aps.lh.component.StructureEndingAlignmentService;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.component.UnscheduledResultCollector;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.impl.LhEquipmentPlanScheduleService;
import com.zlt.aps.lh.engine.factory.ScheduleStrategyFactory;
import com.zlt.aps.lh.engine.strategy.ICapacityCalculateStrategy;
import com.zlt.aps.lh.engine.strategy.IFirstInspectionBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.IMachineMatchStrategy;
import com.zlt.aps.lh.engine.strategy.IMouldChangeBalanceStrategy;
import com.zlt.aps.lh.engine.strategy.IProductionStrategy;
import com.zlt.aps.lh.engine.strategy.ISkuPriorityStrategy;
import com.zlt.aps.lh.engine.strategy.support.PendingSkuUnscheduledRule;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * S4.5 新增规格排产处理器。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>处理 S4.4 未消费的新增 SKU，按排序结果逐个尝试上机；</li>
     *   <li>串联 SKU 排序、机台匹配、基础换模时间分配、可选换模均衡、首检均衡、开产时间计算和新增策略落地；</li>
 *   <li>新增排产会同时写入排程结果、机台运行态、未排原因、日计划账本和同胎胚换模占用。</li>
 * </ul>
 *
 * <p>注意：试制、量试、小批量、正规 SKU 的差异主要在排序 tie-break、单控机台约束、
 * 严格目标量和班次补满策略中体现，不应在本 Handler 中新增并行业务分支；
 * 有正硫化余量的试制量试退出普通新增竞争，续作链和前日指定实机先承接，虚拟阶段按最终结果补量。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class NewProductionHandler extends AbsScheduleStepHandler {

    @Resource
    private ScheduleStrategyFactory strategyFactory;
    /** 后置裁量后的真实收尾进入公共设备计划复评。 */
    @Resource
    private LhEquipmentPlanScheduleService equipmentPlanScheduleService;
    @Resource
    private StructureEndingAlignmentService structureEndingAlignmentService;
    @Resource
    private NewSpecDelayDaysResolver newSpecDelayDaysResolver;
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;

    @Override
    protected void doHandle(LhScheduleContext context) {
        log.info("新增规格排产处理开始, 工厂: {}, 目标日: {}, 待排新增SKU: {}, 当前结果数: {}, 未排产数: {}",
                context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                context.getNewSpecSkuList().size(), context.getScheduleResultList().size(),
                context.getUnscheduledResultList().size());

        this.prepareCandidateSnapshots(context);
        this.excludeTrialMassTrialNewSpecSkus(context);
        this.captureShortageEndingSources(context);

        try {
            // 获取 S4.5 新增排产策略；特殊材料置换由本 Handler 完成后的独立 S4.5.1 步骤执行。
            IProductionStrategy strategy = strategyFactory.getProductionStrategy(
                    ScheduleTypeEnum.NEW_SPEC.getCode());

            /*
             * S4.5.2 排序字段准备：必须在 S4.4 全部完成后、最终新增 SKU 排序前统一重算延误天数。
             * 此时续作因 dayN 加机台进入新增排产的补偿 SKU 已生成，首次增机日期也已固化；普通新增
             * SKU 则只读取 S4.2 已加载月计划和完成量。解析器仅改写 delayDays，不改动待排量、日计划
             * 账本、SKU分组、比较器层级和排序方向，确保影响范围严格限制在新增排产排序字段。
             */
            newSpecDelayDaysResolver.refreshDelayDays(context);

            /*
             * S4.5.2 SKU优先级排序：S4.4已消费的SKU会同步移出structureSkuMap，本次排序继续
             * 对当前仍参与新增排产的结构按最大END_DAY计算一次距离，并统一标记同结构全部候选。
             * 排序标记只读取独立的structurePriorityMaxEndingDateMap，不读取也不修改后续结构收尾
             * 对齐使用的固定三天快照，确保本次变更只影响SKU排序标记。
             */
            ISkuPriorityStrategy priorityStrategy = strategyFactory.getSkuPriorityStrategy();
            priorityStrategy.sortByPriority(context);
            log.debug("新增规格SKU优先级排序完成, 待排新增SKU: {}", context.getNewSpecSkuList().size());

            /*
             * S4.5.3 结构收尾对齐在机统计缓存构建：
             * 结构转产表最大收尾日期已在S4.2月计划完成后的依赖任务中加载，本调用不再查询数据库。
             * 基于续作+换活字块排产完成后的实时排程结果构建【结构×班次】在机统计，
             * 后续每次新增选机先用S4.2日期快照校验[T,T+2]门禁；通过后才读取该动态缓存执行
             * 原结构对齐规则，并按结果提交增量更新，避免反复全表扫描且保证前后数据时序正确。
             */
            structureEndingAlignmentService.prepareStructureEndingAlignmentIndex(context);

            // S4.5.4 遍历新增SKU, 匹配机台
            IMachineMatchStrategy machineMatchStrategy = strategyFactory.getMachineMatchStrategy();

            // S4.5.5 换模时间分配（开关开启时附带换模均衡）
            IMouldChangeBalanceStrategy mouldChangeStrategy = strategyFactory.getMouldChangeBalanceStrategy();

            // S4.5.6 首检均衡分配
            IFirstInspectionBalanceStrategy inspectionStrategy = strategyFactory.getFirstInspectionBalanceStrategy();

            // S4.5.7 计算开产时间
            ICapacityCalculateStrategy capacityStrategy = strategyFactory.getCapacityCalculateStrategy();

            /*
             * S4.5.8 新增排产按业务日编排：
             * 1. 保持上方已生成的SKU业务顺序，不在日循环内重算业务排序权重；
             * 2. 将class1～class8按workDate拆为T日2班、T+1/T+2各3班；
             * 3. 每日依次执行“在机延续、当天计划/锁定、加机台、提前生产、日终结转”；
             * 4. 每台机台按原业务顺序扫描候选，匹配等级优先、同等级以业务顺序兜底；
             * 5. 单个胜出候选仍复用现有选机、换模、首检、目标量、单控和排满内核；
             * 6. 临时资源失败只登记延期，T+2 的提前生产阶段完成后再统一写最终未排；
             * 7. 三天全部完成后，才执行下方窗口级胎胚调整和后续特殊材料置换。
             *
             * 该调用仍使用IProductionStrategy原接口，数据库字段、Mapper和保存链路均不改变。
             */
            strategy.scheduleNewSpecs(context, machineMatchStrategy,
                    mouldChangeStrategy, inspectionStrategy, capacityStrategy);
            log.info("新增规格选机排产完成, 排程结果数: {}, 剩余新增SKU: {}, 未排产数: {}",
                    context.getScheduleResultList().size(), context.getNewSpecSkuList().size(),
                    context.getUnscheduledResultList().size());
            strategy.allocateShiftPlanQty(context);
            strategy.adjustEmbryoStock(context);
            equipmentPlanScheduleService.reviewConfirmedEndings(context);
            log.info("新增规格胎胚库存调整完成, 排程结果数: {}, 剩余新增SKU: {}, 未排产数: {}",
                    context.getScheduleResultList().size(), context.getNewSpecSkuList().size(),
                    context.getUnscheduledResultList().size());
            strategy.scheduleReduceMould(context);
            log.info("新增规格排产处理完成, 排程结果数: {}, 未排产数: {}",
                    context.getScheduleResultList().size(), context.getUnscheduledResultList().size());
        } finally {
            /*
             * 提前生产中心视图不仅服务 scheduleNewSpecs，还要支撑后续班次分配、胎胚回裁和
             * isEnd 最终复核。必须等整个 S4.5 完成后再清理；异常退出时同样清理，避免临时
             * 前移日计划或中心目标泄漏到后续特殊材料置换及其他排程步骤。
             */
            // 只冻结尚未激活的需求基数；提前资格和前移账本仍按原边界清理。
            context.freezeInactiveFutureDemand();
            context.clearEarlyProductionRuntimePlans();
        }
    }

    /**
     * 新增侧首次消费前冻结后置候选；结构切换与普通新增共用，避免后者覆盖前者消费前的身份。
     *
     * @param context 前置阶段最终上下文
     */
    public void prepareCandidateSnapshots(LhScheduleContext context) {
        if (context.isNewProductionSnapshotsPrepared()) {
            return;
        }
        context.getNewSpecSkuList().stream().filter(Objects::nonNull)
                .forEach(context::registerNextShiftNewPlanCandidate);
        this.captureTrialVirtualMachineCandidates(context);
        this.captureSubstitutionContinuationSnapshot(context);
        context.setNewProductionSnapshotsPrepared(true);
    }

    /**
     * 普通新增出队前保存候选身份。只按硫化余量作为收尾目标的来源允许后置处理。
     *
     * @param context 已完成续作及专项阶段的上下文
     */
    private void captureShortageEndingSources(LhScheduleContext context) {
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getNewSpecSkuList());
        for (SkuScheduleDTO sku : sources) {
            if (sku != null && sku.getSurplusQty() > 0 && !sku.isStrictNewSpecShortageOnly()
                    && !context.isFutureOnlyEarlyProductionCandidate(sku)
                    && !targetScheduleQtyResolver.isEmbryoStockEnding(context, sku)
                    && (sku.getSurplusQty() >= sku.getEmbryoStock() || targetScheduleQtyResolver.isSharedEmbryoInWindow(context, sku))
                    && strategyFactory.getEndingJudgmentStrategy().isCurrentWindowEnding(context, sku)) {
                sku.setCuringSurplusEnding(true);
            }
        }
        context.setShortageExpansionSources(sources);
    }

    /**
     * 移出不能参与普通实机新增的试制量试候选。已登记虚拟候选保留硫化余量，
     * 指定交替保留原机绑定，续作增机补偿仍由续作规则承接。
     *
     * @param context 排程上下文
     */
    private void excludeTrialMassTrialNewSpecSkus(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            return;
        }
        // 指定链已执行完整窗口，仅退出普通新增竞争；续作补偿继续沿用已有独立豁免。
        this.detachPreviousAlternateTrialSkus(context);
        List<SkuScheduleDTO> blockedSkuList = new ArrayList<>(context.getNewSpecSkuList().size());
        List<LhUnscheduledResult> blockedResultList =
                new ArrayList<>(context.getNewSpecSkuList().size());
        for (SkuScheduleDTO sku : context.getNewSpecSkuList()) {
            if (StructureSwitchCandidateScope.owns(context, sku)) {
                // 已在独立步骤按普通/指定组合分别核验，不能在此清零真实余量或覆盖原失败原因。
                continue;
            }
            LhUnscheduledResult unscheduledResult =
                    PendingSkuUnscheduledRule.evaluateNewSpecTrialExclusion(context, sku);
            if (Objects.isNull(unscheduledResult)) {
                continue;
            }
            blockedSkuList.add(sku);
            blockedResultList.add(unscheduledResult);
        }
        if (CollectionUtils.isEmpty(blockedSkuList)) {
            return;
        }
        // 按对象身份移除，与同物料多状态切换链的消费口径保持一致。
        Set<SkuScheduleDTO> blockedSkuIdentitySet = Collections.newSetFromMap(
                new IdentityHashMap<SkuScheduleDTO, Boolean>(blockedSkuList.size() * 2));
        blockedSkuIdentitySet.addAll(blockedSkuList);
        context.getNewSpecSkuList().removeIf(blockedSkuIdentitySet::contains);
        for (int index = 0; index < blockedSkuList.size(); index++) {
            this.appendOrReplaceUnscheduledResult(
                    context, blockedSkuList.get(index), blockedResultList.get(index));
            this.cleanupExcludedTrialSku(context, blockedSkuList.get(index),
                    blockedResultList.get(index).getUnscheduledReason());
        }
        log.info("试制量试退出普通实机新增完成, factoryCode: {}, batchNo: {}, blockedCount: {}, "
                        + "remainingNewSpecCount: {}",
                context.getFactoryCode(), context.getBatchNo(), blockedSkuList.size(),
                context.getNewSpecSkuList().size());
    }

    /**
     * 结束指定试制量试的普通新增竞争，保留原机跨日绑定共用的数量和索引。
     * @param context 已完成前日指定承接的上下文
     */
    private void detachPreviousAlternateTrialSkus(LhScheduleContext context) {
        List<SkuScheduleDTO> specifiedSkus = context.getNewSpecSkuList().stream()
                .filter(context::hasPreviousAlternateTrialPlan)
                .filter(sku -> PendingSkuUnscheduledRule.blocksOrdinaryTrialProduction(context, sku))
                .collect(Collectors.toList());
        specifiedSkus.forEach(context::removePendingSkuFromStructureMap);
        context.getNewSpecSkuList().removeIf(sku -> context.hasPreviousAlternateTrialPlan(sku)
                && PendingSkuUnscheduledRule.blocksOrdinaryTrialProduction(context, sku));
        if (!CollectionUtils.isEmpty(specifiedSkus)) {
            log.info("前日指定交替试制量试退出普通新增竞争, factoryCode: {}, batchNo: {}, skuCount: {}, "
                            + "保留原机绑定和数量账本，最终按真实结果收口未排",
                    context.getFactoryCode(), context.getBatchNo(), specifiedSkus.size());
        }
    }

    /**
     * 冻结本次新增排产归集形成的试制/量试候选。
     * 在退出普通实机竞争前保留候选，指定交替已排数量由虚拟阶段统一扣除。
     *
     * @param context 排程上下文
     */
    private void captureTrialVirtualMachineCandidates(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            return;
        }
        context.getNewSpecSkuList().stream()
                .filter(Objects::nonNull)
                .filter(PendingSkuUnscheduledRule::isTrialOrMassTrialSku)
                .filter(sku -> sku.getSurplusQty() > 0)
                .forEach(context::registerTrialVirtualMachineCandidate);
        log.info("试制量试虚拟机台候选快照完成, factoryCode: {}, batchNo: {}, candidateCount: {}",
                context.getFactoryCode(), context.getBatchNo(),
                context.getTrialVirtualMachineCandidateList().size());
    }

    /**
     * 清理退出普通新增的试制量试实机运行态。
     *
     * <p>清理语义与S4.3新增准入拦截（cleanupBlockedSku）保持一致：目标量清零、
     * 移出结构待排池、全量SKU复合索引和活跃胎胚清单，保证后续换活字块、
     * 特殊材料置换等阶段不再找回该SKU。</p>
     *
     * @param context 排程上下文
     * @param sku 退出普通新增的试制量试来源
     * @param reason 本次普通实机退出原因
     */
    private void cleanupExcludedTrialSku(LhScheduleContext context, SkuScheduleDTO sku, String reason) {
        sku.setTargetScheduleQty(0);
        sku.setRemainingScheduleQty(0);
        context.removePendingSkuFromStructureMap(sku);
        context.getAllSkuScheduleDtoMap().remove(MonthPlanDateResolver.buildMaterialStatusKey(
                sku.getMaterialCode(), sku.getProductStatus()));
        targetScheduleQtyResolver.removeActiveEmbryoSku(context, sku, reason);
    }

    /**
     * 按物料和产品状态写入或替换未排结果。
     *
     * <p>同一“物料+产品状态”可能因多副本SKU重复命中参数拦截，或S4.4同物料切换失败链
     * 已写入同键未排；本方法保持列表位置并替换为本次参数拦截结果，避免同一SKU重复落库。</p>
     *
     * @param context 排程上下文
     * @param sku 退出普通新增的需求来源
     * @param unscheduledResult 实机准入生成的未排结果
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
     * 冻结全部后置置换允许使用的续作在机结果。
     *
     * <p>同时满足以下条件才进入快照：结果属于续作、机台存在初始在机快照、结果物料与初始在机物料一致。
     * 换活字块结果以及 S4.5 后续新增结果不会进入该集合，从数据来源上保证置换不影响新增排产。</p>
     *
     * @param context 排程上下文
     */
    private void captureSubstitutionContinuationSnapshot(LhScheduleContext context) {
        context.getSpecialMaterialContinuationResultSnapshot().clear();
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result)
                    || !ScheduleTypeEnum.CONTINUOUS.getCode().equals(result.getScheduleType())
                    || StringUtils.isEmpty(result.getLhMachineCode())
                    || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            MachineScheduleDTO initialMachine =
                    context.getInitialMachineScheduleMap().get(result.getLhMachineCode());
            if (Objects.isNull(initialMachine)
                    || !StringUtils.equals(initialMachine.getCurrentMaterialCode(), result.getMaterialCode())) {
                continue;
            }
            context.getSpecialMaterialContinuationResultSnapshot().add(result);
        }
        log.info("后置置换续作在机快照完成, 工厂: {}, 批次: {}, 续作结果数: {}",
                context.getFactoryCode(), context.getBatchNo(),
                context.getSpecialMaterialContinuationResultSnapshot().size());
    }

    @Override
    protected String getStepName() {
        return ScheduleStepEnum.S4_5_NEW_PRODUCTION.getDescription();
    }
}
