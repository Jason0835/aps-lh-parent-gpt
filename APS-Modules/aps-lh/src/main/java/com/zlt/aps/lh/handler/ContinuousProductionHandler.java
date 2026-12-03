package com.zlt.aps.lh.handler;

import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.component.DayPlanAdjustRequireAssembler;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.engine.chain.validators.ContinuationOnlineMouldValidator;
import com.zlt.aps.lh.engine.factory.ScheduleStrategyFactory;
import com.zlt.aps.lh.engine.strategy.IProductionStrategy;
import com.zlt.aps.lh.engine.strategy.ISkuPriorityStrategy;
import com.zlt.aps.lh.engine.strategy.ITypeBlockProductionStrategy;
import com.zlt.aps.lh.engine.strategy.impl.NewSpecProductionStrategy;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchCandidateScope;
import com.zlt.aps.lh.service.impl.LhEquipmentPlanScheduleService;
import com.zlt.aps.lh.service.impl.PreviousAlternatePlanReuseService;
import com.zlt.aps.lh.service.impl.ReductionSandBlastHandoffService;
import com.zlt.aps.lh.service.impl.SprayMouldCrossMachineTransferService;
import com.zlt.aps.lh.service.impl.TimedMachineOffShiftService;
import com.zlt.aps.lh.service.impl.TimedMachineOffLoadPreviewService;
import com.zlt.aps.lh.service.impl.TimedMachineOffCleaningHandoffService;
import com.zlt.aps.lh.service.impl.PreviousAlternateMachineOrderService;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Set;

/**
 * S4.4 续作规格排产处理器。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>承接 S4.3 分类出的续作 SKU，优先处理 MES 在机规格；</li>
 *   <li>组织续作收尾、换活字块衔接、班次计划量分配、胎胚库存调整和降模排产；</li>
 *   <li>执行顺序早于 S4.5 新增排产，避免新增规格抢占本应续作收尾的机台窗口。</li>
 * </ul>
 *
 * <p>该 Handler 只负责步骤编排，具体续作目标量、换活字块匹配、同 SKU 多机台降模等规则
 * 分别下沉到 {@code ContinuousProductionStrategy} 和 {@code TypeBlockProductionStrategy}，
 * 胎胚与余量收尾在现有分组阶段确定类型，并复用同一节点计算流程。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class ContinuousProductionHandler extends AbsScheduleStepHandler {

    /**
     * 按原续作准入来源恢复受历史模具预留影响的旧装机。
     */
    @Resource
    private ScheduleAdjustHandler scheduleAdjustHandler;

    @Resource
    private ScheduleStrategyFactory strategyFactory;

    /**
     * 确认普通降模与在机喷砂的异料正量交接。
     */
    @Resource
    private ReductionSandBlastHandoffService reductionSandBlastHandoffService;

    /**
     * 在备用模具准备前建立原模转移的联合回滚边界。
     */
    @Resource
    private SprayMouldCrossMachineTransferService sprayMouldCrossMachineTransferService;

    /**
     * 在所有实机来源和历史关系就绪后统一冻结胎胚库存份额。
     */
    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;

    /** 提前提供指定后料来源，不改变独立调整的普通后置排产顺序。 */
    @Resource
    private DayPlanAdjustRequireAssembler dayPlanAdjustRequireAssembler;
    @Resource
    private ITypeBlockProductionStrategy typeBlockProductionStrategy;
    @Resource
    private LhEquipmentPlanScheduleService equipmentPlanScheduleService;
    /** 续作真实释放时间确定后，先消费可复用交替关系的一份机台需求。 */
    @Resource
    private PreviousAlternatePlanReuseService previousAlternatePlanReuseService;
    /**
     * 在所有续作释放决策前初始化本批历史机台优先级。
     */
    @Resource
    private PreviousAlternateMachineOrderService previousAlternateMachineOrderService;
    /** 余量收尾之后独立确定按时间下机边界，必须早于正式扣账和后料提交。 */
    @Resource
    private TimedMachineOffShiftService timedMachineOffShiftService;
    @Resource
    private TimedMachineOffLoadPreviewService timedMachineOffLoadPreviewService;
    /**
     * 历史正规换模覆盖喷砂时联合确认后料，失败恢复后沿用原时间下机规则。
     */
    @Resource
    private TimedMachineOffCleaningHandoffService timedMachineOffCleaningHandoffService;
    /**
     * 历史承接确认后优先恢复喷砂原料，并发布后续阶段可见的完整窗口占用。
     */
    @Resource
    private NewSpecProductionStrategy newSpecProductionStrategy;
    /** S4.4 续作排产前校验 MES 实际在机模具与续作 SKU 模具关系。 */
    @Resource
    private ContinuationOnlineMouldValidator continuationOnlineMouldValidator;

    /**
     * 按原续作顺序完成数量与资源计算，喷砂重叠的精确历史换模由联合尝试确认。
     *
     * @param context 当前批次的续作、历史交替及资源上下文
     */
    @Override
    protected void doHandle(LhScheduleContext context) {
        log.info("续作排产处理开始, 工厂: {}, 目标日: {}, 续作SKU: {}, 新增SKU: {}, 当前结果数: {}",
                context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                context.getContinuousSkuList().size(), context.getNewSpecSkuList().size(),
                context.getScheduleResultList().size());
        this.prepareInputs(context);
        reductionSandBlastHandoffService.execute(context, allowed -> this.scheduleThroughTypeBlock(context, allowed));

        // 换活字块可能移出或回写待新增SKU，需重新构建结构视图供 S4.5 新增排序使用。
        context.rebuildStructureSkuMapFromPending(context.getNewSpecSkuList());
        log.info("换活字块衔接排产完成, 排程结果数: {}, 待新增SKU: {}",
                context.getScheduleResultList().size(), context.getNewSpecSkuList().size());

        // S4.4.6 续作后全量启用机台排序日志：排序逻辑不变，只展示均衡和换活字块后的真实机台状态。
        strategyFactory.getMachineMatchStrategy().traceEnabledMachineSort(context);
    }

    /**
     * 按原优先级执行跨机转移、指定历史承接、原模恢复和普通换活字块。
     *
     * @param context 本批续作上下文
     * @param allowed 可尝试喷砂降模交接的物理机台
     */
    private void scheduleThroughTypeBlock(LhScheduleContext context, Set<String> allowed) {
        sprayMouldCrossMachineTransferService.execute(context, () -> this.scheduleContinuousAndReuse(context, allowed));

        // 历史联合承接确认或回滚结束后再恢复，避免换活字块和结构切换先占用原机。
        newSpecProductionStrategy.schedulePrioritySandBlastRecoveries(context,
                strategyFactory.getMachineMatchStrategy(), strategyFactory.getMouldChangeBalanceStrategy(),
                strategyFactory.getFirstInspectionBalanceStrategy(), strategyFactory.getCapacityCalculateStrategy());

        // S4.4.5 先按最终释放时间尝试共模换活字块（含结构候选），再将真实剩余需求交给结构切换。
        typeBlockProductionStrategy.scheduleTypeBlockChange(context);
    }

    /**
     * 在阶段快照之前一次性确认在机、独立调整、历史关系及胎胚份额。
     *
     * @param context 已归集需求的批次上下文
     */
    public void prepareInputs(LhScheduleContext context) {
        if (context.isContinuationInputsPrepared()) {
            return;
        }
        // S4.4正式排产前校验真实在机模具，失败时不进入续作、换活字块及新增排产链路。
        continuationOnlineMouldValidator.validate(context);
        // 历史资格、释放排序与正式承接必须看到同一份独立调整需求。
        dayPlanAdjustRequireAssembler.prepare(context);
        // 冻结历史交替时刻，续作识别保持原样，排量及所有后置调整共同遵守下机边界。
        previousAlternatePlanReuseService.prepareReleaseEvents(context);
        targetScheduleQtyResolver.initializeRealMachineEmbryoAllocations(context);
        previousAlternateMachineOrderService.initializePreviousAlternateMachineOrder(context);
        context.setContinuationInputsPrepared(true);
    }

    /**
     * 完成备用模具准备、续作计算和历史承接，供跨机转移整体提交或恢复。
     *
     * @param context 本批共享排程状态
     * @param allowed 可尝试喷砂降模交接的物理机台
     */
    private void scheduleContinuousAndReuse(LhScheduleContext context, Set<String> allowed) {
        // 指定后料先保护空闲模具，后续喷砂置换只能使用未预留的完整组。
        previousAlternatePlanReuseService.prepareSandBlastMouldReservations(context);
        if (!context.getCleaningPlanRuntimeState().getHistoricalMouldReservationMap().isEmpty()
                && scheduleAdjustHandler.restoreReservedSandBlastContinuations(context)) {
            continuationOnlineMouldValidator.validate(context);
        }
        ISkuPriorityStrategy priorityStrategy = strategyFactory.getSkuPriorityStrategy();
        /*
         * S4.4排序调用：排序策略从S4.2独立的结构排序日期快照读取最大END_DAY，按结构只计算一次
         * 与T日的包含首尾距离；严格小于SYS0304002时统一标记当前同结构候选SKU。这里只消费
         * 排序结果，不查询结构转产表，也不调用或改变S4.5结构收尾对齐选机规则。
         */
        priorityStrategy.sortByPriority(context);
        log.debug("续作排产优先级排序完成, 续作SKU: {}, 新增SKU: {}",
                context.getContinuousSkuList().size(), context.getNewSpecSkuList().size());

        IProductionStrategy strategy = strategyFactory.getProductionStrategy(
                ScheduleTypeEnum.CONTINUOUS.getCode());

        // S4.4.1 MES在机原物料延续生产与续作收尾：先处理原机台可持续生产的规格。
        strategy.scheduleContinuousEnding(context);
        log.info("续作收尾排产完成, 排程结果数: {}, 待新增SKU: {}",
                context.getScheduleResultList().size(), context.getNewSpecSkuList().size());

        // S4.4.2 班次计划量分配：续作策略中部分结果已携带班次量，此处保留统一策略入口。
        strategy.allocateShiftPlanQty(context);
        log.debug("续作班次计划量分配完成, 排程结果数: {}", context.getScheduleResultList().size());

        // S4.4.3 胎胚库存调整：按 SKU 维度库存裁剪，避免同胎胚多个 SKU 共享库存导致超排。
        strategy.adjustEmbryoStock(context);
        log.info("续作胎胚库存调整完成, 排程结果数: {}, 未排产数: {}",
                context.getScheduleResultList().size(), context.getUnscheduledResultList().size());

        // 同一位置优先登记胎胚类型，再登记余量类型，保护原机并保留后续固定状态链。
        // 续作降模/停产保机
        strategy.scheduleReduceMould(context);

        // 历史交替正式排产前计算真实收尾，禁止后料提交后再搬动前料。
        // 两类收尾按各自预算共用原单机、多机及跨日节点算法。
        strategy.calculateContinuationRemainderFinish(context);

        reductionSandBlastHandoffService.prepare(context, allowed);
        timedMachineOffCleaningHandoffService.execute(context,
                () -> this.finalizeAndReuseContinuousProduction(context, strategy));

        // 联合尝试确认后再释放预留，失败历史留下的空闲组交还受影响喷砂来源。
        previousAlternatePlanReuseService.completeSandBlastMouldReservations(context);

    }

    @Override
    protected String getStepName() {
        return ScheduleStepEnum.S4_4_CONTINUOUS_PRODUCTION.getDescription();
    }

    /**
     * 按原顺序完成时间下机、数量扣账、设备复评及历史指定承接。
     * 联合尝试失败时由调用方整体恢复本阶段，禁止留下已消费数量或提前释放的资源。
     *
     * @param context 本批续作上下文
     * @param strategy 原续作排产策略
     */
    private void finalizeAndReuseContinuousProduction(LhScheduleContext context, IProductionStrategy strategy) {
        // 不依赖余量收尾组是否存在，独立处理已选机台的时间下机需求。
        // 按时间下机联合决策
        timedMachineOffShiftService.resolveAndApply(context, timedMachineOffLoadPreviewService.preview(context));

        // 数量稳定后只消费一次账本，同时发布机台、模具和待排余量。
        // 统一扣账及发布释放机台
        strategy.finalizeContinuousProduction(context);

        // 普通精度只在真实收尾稳定后集中判断；若复评产生新强制约束，先按消费记录恢复并重算受影响续作。
        equipmentPlanScheduleService.reviewConfirmedEndings(context);

        // 冻结身份保留供胚及结构约束；历史承接、前置共模换活字块后，剩余需求进入独立步骤。
        // 确定结构切换候选及来源
        StructureSwitchCandidateScope.freeze(context);

        // 独立复用阶段覆盖全部剩余产能机台，完成后换活字块只处理实时剩余资源与需求。
        // 复用历史交替计划指定后物料
        previousAlternatePlanReuseService.reuse(context);
    }
}
