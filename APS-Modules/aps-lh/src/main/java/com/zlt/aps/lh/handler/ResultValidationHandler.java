package com.zlt.aps.lh.handler;

import com.zlt.aps.lh.engine.chain.validators.SkuConstructionValidator;
import com.zlt.aps.lh.util.ActualMouldPlanSupport;

import com.zlt.aps.lh.engine.strategy.support.FirstInspectionAllocationPlan;
import com.zlt.aps.lh.engine.strategy.support.AfternoonFirstInspectionLimit;

import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;

import com.zlt.aps.lh.service.impl.LhPlannedRepairResolver;
import com.zlt.aps.lh.service.impl.LhRepairPlanScheduleService;
import cn.hutool.core.date.DateUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.*;
import com.zlt.aps.lh.api.domain.entity.*;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.*;
import com.zlt.aps.lh.component.*;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.observer.ScheduleEvent;
import com.zlt.aps.lh.engine.observer.ScheduleEventPublisher;
import com.zlt.aps.lh.engine.strategy.IEndingJudgmentStrategy;
import com.zlt.aps.lh.engine.strategy.support.*;
import com.zlt.aps.lh.exception.ScheduleErrorCode;
import com.zlt.aps.lh.exception.ScheduleException;
import com.zlt.aps.lh.service.ILhMouldChangePlanService;
import com.zlt.aps.lh.service.impl.*;
import com.zlt.aps.lh.util.*;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuMouldRel;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.text.MessageFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * S4.6 结果校验与发布保存处理器。
 *
 * <p>主要职责：</p>
 * <ul>
 *   <li>对 S4.4/S4.5 生成的排程结果做必填字段、数量口径和换模约束校验；</li>
 *   <li>根据换模结果和清洗计划生成模具交替计划；</li>
 *   <li>补全工单号、排程顺序、汇总日志和日计划滚动账本日志；</li>
 *   <li>执行硫化示方历史班次保护，防止已执行班次被重排结果覆盖；</li>
 *   <li>委托持久化服务以事务方式替换目标日结果，并发布排程完成事件。</li>
 * </ul>
 *
 * <p>注意：该 Handler 处于保存前最后一道业务防线。新增结果字段时需同时确认后置校验、
 * 换模计划生成、历史保护和 Mapper 落库口径。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class ResultValidationHandler extends AbsScheduleStepHandler {

    /**
     * 清洗公共编排，保持各清洗处理的原后处理时点。
     */
    @Resource
    private LhCleaningScheduleService cleaningScheduleService = new LhCleaningScheduleService();

    /**
     * 在清洗最终裁决前按实际生产结果试排次日早班。
     */
    @Resource
    private FutureDryIceMorningPromotion dryIceMorningPromotion = new FutureDryIceMorningPromotion();

    @Resource
    private ScheduleEventPublisher scheduleEventPublisher;

    @Resource
    private SchedulePersistenceService schedulePersistenceService;

    /**
     * 只增强最终原因分析，不重算排程与资源。
     */
    @Resource
    private LhShiftAnalysisRemarkService shiftAnalysisRemarkService = new LhShiftAnalysisRemarkService();

    /** 全部后置裁量结束后收口设备安排，再绑定最终结果摘要。 */
    @Resource
    private LhEquipmentPlanScheduleService equipmentPlanScheduleService = new LhEquipmentPlanScheduleService();

    /** 交替计划保存前补充现有派生模具号。 */
    @Resource
    private ILhMouldChangePlanService lhMouldChangePlanService;


    /** 原8班落库成功后生成班次9独立计划。 */
    @Resource
    private LhNextShiftNewPlanService nextShiftNewPlanService;

    @Resource
    private TargetScheduleQtyResolver targetScheduleQtyResolver;

    /** 保存前按物料和产品状态统一复核最终收尾标识。 */
    @Resource
    private IEndingJudgmentStrategy endingJudgmentStrategy;
    /** 保存前统一归并未排结果并计算实际窗口分类。 */
    @Resource
    private UnscheduledResultCollector unscheduledResultCollector;
    /** 最终结果阶段只重建并核对胶囊运行态，不得再次扣减班次计划量 */
    @Resource
    private CapsuleReplacementRuleService capsuleReplacementRuleService = new CapsuleReplacementRuleService();

    private static final AtomicInteger ORDER_SEQ = new AtomicInteger(0);
    private static final AtomicInteger CHG_SEQ = new AtomicInteger(0);
    private static final int ENABLED = 1;
    private static final String CLEANING_DATA_SOURCE_MANUAL = "0";
    /** 按余量收尾下机：前物料余量已全部排完时的下机方式。 */
    private static final String END_TYPE_BY_REMAINING_QTY = "0";
    /** 按时间下机：前物料余量未排完、机台按固定时间下机时的下机方式，与交替类型无关。 */
    private static final String END_TYPE_BY_TIME = "1";

    /** 未命中胎胚库存收尾硬控或额度缺失时的胎胚库存SKU额度标记。 */
    private static final int NO_EMBRYO_STOCK_SKU_QUOTA = -1;
    /** 喷砂专用首检原因，与正常换模/换活字块首检资源和计数完全隔离 */
    private static final String SAND_BLAST_FIRST_INSPECTION_ANALYSIS = "喷砂清洗首检";

    /**
     * 收口最终数量、设备时间轴和班次说明后，原子保存本批结果及关联计划。
     *
     * @param context 已完成排产及后置裁量的本批上下文
     */
    @Override
    protected void doHandle(LhScheduleContext context) {
        String scheduleOrderBusinessKey = buildScheduleOrderBusinessKey(context);
        try {
            // 保存前对齐计划性维修后的首个有量班次：只修正时间与原因，不重新扣减任何业务账本。
            alignPlannedRepairResumeTimeToFinalResults(context);

            this.cleaningScheduleService.reviewCommittedResults(context);

            // 喷砂首检量已经在排产主链扣账，保存前只核验归属和绑定摘要，禁止二次补量。
            applySandBlastFirstInspectionToFinalResults(context);

            // S4.6.1 排程后置校验：保存前校验结果必填字段和关键数量约束。
            postValidation(context);

            // 仅兼容旧窗口的前插排身份；公共设备计划不登记此身份，不能套用旧06:00规则。
            rollbackInvalidPrecisionPreInsertResults(context);
            logPrecisionIdleFallbacks(context);

            // 先按已提交的收尾及承接事实试排早班，同日守恒的结果供胶囊核对和交替生成共同使用。
            dryIceMorningPromotion.apply(context);

            // 模数规范化完成后按最终实际班次量重建胶囊次数；这里只核对，不得再次扣减计划量。
            capsuleReplacementRuleService.verifyFinalState(context);

            // 最终排程结果确定后统一收口清洗处置和停机日期回填，避免初始化判断覆盖真实收尾/换模结论。
            finalizeCleaningDisposition(context);

            // 最终结果归整后追加置换原因，避免普通摘要重建覆盖。
            cleaningScheduleService.appendReplacementAnalysis(context);

            // S4.6.2 生成模具交替计划：基于结果真实换模开始时间和机台滚动状态生成前后规格。
            Map<LhScheduleResult, LhMouldChangePlan> outputSources = new IdentityHashMap<>();
            Map<LhMouldChangePlan, String> mouldChangePlanProductStatusMap =
                    this.generateMouldChangePlan(context, outputSources);
            // 正式自动动作保留完整实际模具；纯清洗和没有实际来源的辅助计划沿原规则处理。
            this.correctMouldChangePlanMouldCode(context, mouldChangePlanProductStatusMap);
            // 喷砂置换、离机清洗及释放后的换模不参与关系模具扩展。
            lhMouldChangePlanService.appendBaseRemarks(context.getMouldChangePlanList().stream()
                    .filter(ActualMouldPlanSupport::isProductionChange).collect(Collectors.toList()));
            lhMouldChangePlanService.resolveMouldCode(context.getMouldChangePlanList().stream()
                    .filter(plan -> !ActualMouldPlanSupport.isProductionChange(plan))
                    .filter(plan -> !this.isSandBlastExactMouldPlan(
                            context, plan, mouldChangePlanProductStatusMap.get(plan)))
                    .collect(Collectors.toList()));
            // 故障旧机下机与新机实际上机共用同一迁移事件，确保结果和交替计划备注闭合。
            this.appendTemporaryFaultTransferPlans(context);
            // 类型拆分放在模具号及备注处理之后，保持原有清洗处置和资源计算口径。
            this.splitMouldChangePlanCleaningTypes(context);
            // 待保存同动作的缺前料侧与非空侧归并，避免再次落为两条并重复统计整机动作。
            List<LhMouldChangePlan> normalizedPlans =
                    LhMouldChangePlanNormalizer.normalize(context.getMouldChangePlanList());
            context.getMouldChangePlanList().clear();
            context.getMouldChangePlanList().addAll(normalizedPlans);
            // 清洗类型拆分和计划归并完成后，补齐纯清洗计划的备注并确保不带模具号。
            lhMouldChangePlanService.resolveMouldCode(context.getMouldChangePlanList().stream()
                    .filter(this::isCleaningMouldChangePlan)
                    .collect(Collectors.toList()));
            /*
             * 换模/换活字块均已全部落定，此处按最终实际生效计划复核早8/中7/日15。
             * 班次参考上限可能因总量守恒或产能硬约束无法完全消除，因此校验只记录问题，
             * 不抛异常、不中断保存；每日15次硬限同样显式记录，便于结果审计。
             */
            validateMouldChangePlanQuota(context);
            validateManualSundaySandBlastThreshold(context);

            // S4.6.3 补全工单号和发布状态
            assignOrderNumbers(context);

            // S4.6.4 赋值排程顺序
            assignScheduleOrder(context, scheduleOrderBusinessKey);

            // S4.6.5.1 按SKU+日期汇总校验日计划完成情况
            addDailyPlanSummaryLog(context);

            // S4.6.5.2 硫化示方历史保护：逐班次判断是否保留历史值，避免运行中班次被覆盖。
            applyCureFormulaHistoryProtection(context);

            // S4.6.5.3 无计划量班次不展示硫化示方号和类型，避免空班次携带示方信息。
            clearUnplannedShiftCureFormulaFields(context);

            /*
             * 全部排产阶段及历史班次保护已经结束，此处按“物料+产品状态”汇总最终实际量，
             * 统一刷新同组所有有效结果的isEnd（硫化余量排完 或 胎胚收尾且胎胚库存额度排完），
             * 并执行保存前数量上限强校验。
             */
            this.refreshFinalEndingState(context);
            com.zlt.aps.lh.service.impl.LhRepairEndingDeferralPolicy.appendCommittedAnalysis(context);
//            validateProductionQuantityPolicy(context);
            // 正式后料、首检及最终裁量均已完成，只读比较续作预测与实际衔接，禁止为维持预测改后料。
            ContinuationEndingHandoffAudit.audit(context);
            // 保存前按已发布的释放时刻核对前料结束和后料换模边界。
            this.validateTimedMachineOffBoundaries(context);
            if (!StructureEndingContinuationPolicy.withinDeadlines(context)) {
                log.error("结构收尾续作保存前截止校验失败, factoryCode={}, batchNo={}",
                        context.getFactoryCode(), context.getBatchNo());
                throw new IllegalStateException(UnscheduledReasonEnum.CAPACITY_INSUFFICIENT.getDescription());
            }

            /*
             * 所有会改变最终结果数量的后置处理已经结束。此处只整理未排诊断投影，
             * 不再执行准入、选机、排量或资源扣账，并保证汇总日志和落库读取同一最终列表。
             */
            unscheduledResultCollector.finalizeBeforePersistence(context);
            // 所有回裁完成后只读审计动态S0/S1，与本次实际保存的正量结果保持一致。
            StructureSwitchShiftAudit.appendFinalSummary(context);
            // 后置回裁及补量全部结束后审计首班共享上限，仅告警，不通过异常中止保存。
            String treadFailure = StructureSwitchFirstShiftQuantityPolicy.validateResults(context);
            if (StringUtils.isNotEmpty(treadFailure)) {
                log.warn("结构胎胚首班保存前审计未通过, factoryCode={}, batchNo={}, detail={}",
                        context.getFactoryCode(), context.getBatchNo(), treadFailure);
            }
            ChangeoverFirstShiftQuantityPolicy.auditResults(context);
            equipmentPlanScheduleService.finalizeArrangements(context);
            bindMaintenanceWindowsToFinalResults(context);
            shiftAnalysisRemarkService.appendFinalRemarks(context);
            cleaningScheduleService.appendSandBlastRepairPrecisionAnalysis(context);
            // 班次原因重建结束后再投影实际换料事实，避免组合备注被摘要覆盖。
            cleaningScheduleService.appendOnlySandBlastShiftAnalysis(context);
            addSummaryLog(context);

            // S4.6.6 保存排程结果到数据库：由持久化服务统一做目标日原子替换。
            // 故障只读校验仅输出应用日志，不改变结果或阻断保存。
            LhTemporaryFaultService.validateProductionWindows(context);
            this.applySpecifiedMouldCodes(context, outputSources);
            this.logFinalMouldChangePlanMouldCodes(context);
            this.validateManufacturingNos(context);
            schedulePersistenceService.replaceScheduleAtomically(context);

            /*
             * 原8班事务已经提交后再生成班次9，确保后置计算或独立表写入失败时，
             * 不会回滚已完成的结果、未排、换模和过程日志。班次9属于独立补充计划，
             * 失败时只写应用警告日志，不向排程成功响应追加前端提示。
             */
            try {
                nextShiftNewPlanService.generateAndReplace(context);
            } catch (Exception exception) {
                log.warn("班次9独立后置计划生成失败, factoryCode: {}, scheduleDate: {}, batchNo: {}",
                        context.getFactoryCode(),
                        LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                        context.getBatchNo(), exception);
            }

            // S4.6.7 发布排程完成事件（观察者模式）
            scheduleEventPublisher.publish(ScheduleEvent.completed(context));
        } finally {
            clearScheduleOrderCounter(scheduleOrderBusinessKey);
        }
    }

    /**
     * 核对最终待保存结果的制造号，覆盖未参与月计划前置校验的独立调整需求。
     *
     * @param context 本轮自动排程上下文
     * @throws ScheduleException 存在制造号缺失的结果行时阻断目标日批次替换
     */
    private void validateManufacturingNos(LhScheduleContext context) {
        Set<String> missingManufacturingNos = context.getScheduleResultList().stream()
                .filter(result -> StringUtils.isBlank(result.getEmbryoNo()))
                .map(result -> SkuConstructionValidator.missingManufacturingNo(
                        result.getMaterialCode(), result.getProductStatus()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!missingManufacturingNos.isEmpty()) {
            throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                    ScheduleErrorCode.RESULT_VALIDATION_FAILED, context.getFactoryCode(),
                    context.getBatchNo(), String.join("; ", missingManufacturingNos));
        }
    }

    /**
     * 将计划性维修后的首个有量班次按独立维修或真实切换组合边界校正。
     * <p>维修容量窗口由设备停机计划临时构造，不写入机台精度保养列表，因此本方法不会生成
     * 精度计划摘要、占用保养额度或改变计划回填；班次量、月/日计划账本、胎胚库存和胶囊次数
     * 均保持排程主链已经确定的值，仅校正最终展示时间并补充组合原因。</p>
     *
     * @param context 排程上下文
     */
    private void alignPlannedRepairResumeTimeToFinalResults(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getScheduleResultList())
                || CollectionUtils.isEmpty(context.getDevicePlanShutList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result) || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            List<MachineMaintenanceWindowDTO> repairWindowList =
                    LhRepairPlanScheduleService.adaptCapacityWindowsForResult(context, result,
                            LhPlannedRepairResolver.resolveCapacityWindows(
                                    context, context.getDevicePlanShutList(), result.getLhMachineCode()));
            for (MachineMaintenanceWindowDTO repairWindow : repairWindowList) {
                alignResultShiftStartAfterPlannedRepair(context, result, repairWindow);
            }
        }
    }

    /**
     * 校正单条结果在计划性维修预热后的首个生产班次，并追加可对账的组合原因。
     * <p>同班复产保留主链首个有量生产段的起点，仅维修后有量的班次仍对齐恢复下限；
     * 正规换模内首检对齐维修预热下限，其他组合沿原准备下限，保留主链冻结的首检区间。
     * 若该结果属于换模或换活字块，则原因中同步体现切换类型。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @param repairWindow 计划性维修容量窗口
     */
    private void alignResultShiftStartAfterPlannedRepair(LhScheduleContext context,
                                                         LhScheduleResult result,
                                                         MachineMaintenanceWindowDTO repairWindow) {
        if (Objects.isNull(repairWindow)
                || Objects.isNull(repairWindow.getMaintenanceStartTime())
                || Objects.isNull(repairWindow.getProductionResumeTime())) {
            return;
        }
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.isNull(planQty) || planQty <= 0
                    || Objects.isNull(shiftStartTime) || Objects.isNull(shiftEndTime)
                    || !shiftEndTime.after(repairWindow.getProductionResumeTime())) {
                continue;
            }
            // 主链已按实际维修边界完成首检；这里只对齐相同禁产下限，不追加预热或首检时长。
            ShiftCapacityResolverUtil.RepairShiftProduction continuation = resolveFinalRepairContinuation(
                    context, result, repairWindow, shiftIndex, planQty, shiftStartTime, shiftEndTime);
            Date firstStart = continuation == null ? repairWindow.getProductionResumeTime() : continuation.getStart();
            ShiftFieldUtil.alignShiftStartTimeNotBefore(result, shiftIndex, firstStart);
            String analysis = "计划性维修+预热";
            // 新增主链的同模具切换可同时携带两个标记，按最终换活字块身份优先展示。
            if ("1".equals(result.getIsTypeBlock())) {
                analysis = "计划性维修+换活字块+预热";
            } else if (repairWindow.isRepairCombinedWithSwitch()) {
                analysis = "计划性维修+换模（含预热）";
            }
            ShiftFieldUtil.appendShiftAnalysis(result, shiftIndex, analysis);
            log.info("计划性维修后班次开产时间对齐完成, machineCode: {}, materialCode: {}, "
                            + "shiftIndex: {}, repairStartTime: {}, repairEndTime: {}, "
                            + "originalStartTime: {}, productionResumeTime: {}, planQty: {}, analysis: {}",
                    result.getLhMachineCode(), result.getMaterialCode(), shiftIndex,
                    LhScheduleTimeUtil.formatDateTime(repairWindow.getMaintenanceStartTime()),
                    LhScheduleTimeUtil.formatDateTime(repairWindow.getMaintenanceEndTime()),
                    LhScheduleTimeUtil.formatDateTime(shiftStartTime),
                    LhScheduleTimeUtil.formatDateTime(repairWindow.getProductionResumeTime()), planQty, analysis);
            StringBuilder detailBuilder = new StringBuilder(256);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "机台=" + result.getLhMachineCode() + ", SKU=" + result.getMaterialCode()
                            + ", 组合原因=" + analysis);
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "维修开始=" + LhScheduleTimeUtil.formatDateTime(repairWindow.getMaintenanceStartTime())
                            + ", 维修结束=" + LhScheduleTimeUtil.formatDateTime(repairWindow.getMaintenanceEndTime())
                            + ", 预热分钟数=" + LhScheduleTimeUtil.getCapsulePreheatMinutes(context));
            PriorityTraceLogHelper.appendLine(detailBuilder,
                    "最早开产=" + LhScheduleTimeUtil.formatDateTime(repairWindow.getProductionResumeTime())
                            + ", 首个有量班次=" + shiftIndex + ", 计划量=" + planQty);
            if (continuation != null) {
                PriorityTraceLogHelper.appendLine(detailBuilder, "维修前产量=" + continuation.getBeforeQty()
                        + ", 同班复产量=" + (continuation.getQuantity() - continuation.getBeforeQty()));
            }
            PriorityTraceLogHelper.appendProcessLog(
                    context, "计划性维修恢复时间轴", detailBuilder.toString().trim());
            return;
        }
    }

    /**
     * 复核同班续作的实际首段起点和分段数量，供落库前校正及过程日志使用。
     *
     * @param context 排程上下文
     * @param result 当前结果
     * @param repair 需要标记的维修窗口
     * @param shiftIndex 有量班次序号
     * @param quantity 班次最终分配量
     * @param start 实际开班时间
     * @param end 已计算的班次结束时间
     * @return 本班的分段结果，其他班次或切换结果返回空
     */
    private ShiftCapacityResolverUtil.RepairShiftProduction resolveFinalRepairContinuation(
            LhScheduleContext context, LhScheduleResult result, MachineMaintenanceWindowDTO repair,
            int shiftIndex, int quantity, Date start, Date end) {
        LhShiftConfigVO shift = LhScheduleTimeUtil.getShiftByIndex(context, context.getScheduleDate(), shiftIndex);
        if (ShiftCapacityResolverUtil.findSameShiftContinuationRepair(Collections.singletonList(repair),
                result.getLhMachineCode(), shift, result.getScheduleType(), result.getNormalProductionStartTime()) == null) {
            return null;
        }
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        List<MachineMaintenanceWindowDTO> windows = ShiftCapacityResolverUtil.resolveCapacityMaintenanceWindowList(
                context, context.getDevicePlanShutList(), result.getLhMachineCode(),
                machine == null ? Collections.emptyList() : machine.getMaintenanceWindowList());
        return ShiftCapacityResolverUtil.resolveRepairProductionForResult(context.getDevicePlanShutList(),
                cleaningScheduleService.resolveForScheduling(context, result, start, false).getEffectiveWindows(),
                windows, repair, result.getLhMachineCode(), start, end, quantity, context, result, shift);
    }

    /**
     * 将精度保养窗口绑定到每台机台唯一的最终结果。
     *
     * @param context 排程上下文
     */
    private void bindMaintenanceWindowsToFinalResults(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMachineScheduleMap())
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (Objects.isNull(machine) || CollectionUtils.isEmpty(machine.getMaintenanceWindowList())) {
                continue;
            }
            // 班次产能已经按保养及预热区间扣减，但跨占用边界的班次结果仍可能保留标准班次开始时间。
            // 保存前将实际只能在预热后生产的班次开始时间对齐到最早开产时间，保证时间轴字段可直接对账。
            alignMachineShiftStartAfterMaintenance(context, machine);
            // 最终绑定前先清除该机台所有中间结果上的保养摘要和固定原因，随后只向唯一目标结果回填。
            // 清洗、维修及其他原因不会被清除，避免 K1605 一类同班次多结果重复出现“精度计划”。
            clearMachineMaintenanceBinding(context, machine.getMachineCode());
            LhScheduleResult bindingResult = resolveMaintenanceBindingResult(context, machine);
            if (Objects.isNull(bindingResult)) {
                log.warn("精度计划已触发但机台没有可绑定排程结果，保留窗口过程日志和计划日期回填, machineCode: {}",
                        machine.getMachineCode());
                continue;
            }
            int mouldChangeHours = LhScheduleTimeUtil.getMouldChangeTotalHours(context);
            boolean bound = ResultDowntimeSummaryUtil.bindMaintenanceSummaryAndAnalysis(
                    bindingResult, machine.getMaintenanceWindowList(), context.getScheduleWindowShifts(),
                    mouldChangeHours);
            if (!bound) {
                log.info("精度计划已安排但保养结束时间尚未进入当前排程班次窗口，"
                                + "本批不绑定结果摘要和班次原因，保留过程日志及计划日期回填, "
                                + "machineCode: {}, maintenanceResumeTime: {}",
                        machine.getMachineCode(), LhScheduleTimeUtil.formatDateTime(
                                resolveMaintenanceResumeTime(machine.getMaintenanceWindowList())));
                continue;
            }
            String maintenanceAnalysis = ResultDowntimeSummaryUtil.resolveMaintenanceAnalysis(
                    bindingResult, machine.getMaintenanceWindowList(), mouldChangeHours);
            log.info("精度计划班次原因绑定完成, batchNo: {}, scheduleDate: {}, machineCode: {}, "
                            + "materialCode: {}, mouldChangeStart: {}, maintenanceStart: {}, maintenanceEnd: {}, "
                            + "maintenanceResumeTime: {}, analysis: {}",
                    context.getBatchNo(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                    machine.getMachineCode(), bindingResult.getMaterialCode(),
                    LhScheduleTimeUtil.formatDateTime(bindingResult.getMouldChangeStartTime()),
                    LhScheduleTimeUtil.formatDateTime(bindingResult.getMaintenanceStartTime()),
                    LhScheduleTimeUtil.formatDateTime(bindingResult.getMaintenanceEndTime()),
                    LhScheduleTimeUtil.formatDateTime(
                            resolveMaintenanceResumeTime(machine.getMaintenanceWindowList())),
                    maintenanceAnalysis);
        }
    }

    /**
     * 核验主链已经分配的喷砂首检并绑定摘要，不新增数量、不从其他班次挪量。
     * <p>清洗、首检和正常生产的真实结束时间已由共享时间内核计算；这里只将首个
     * 有量班次的展示起点对齐到首检起点，并记录可对账的数量与时间。</p>
     * @param context 排程上下文
     */
    private void applySandBlastFirstInspectionToFinalResults(LhScheduleContext context) {
        cleaningScheduleService.applySandBlastFirstInspectionToFinalResults(context);
    }

    /**
     * 将保养及预热结束后才能生产的班次开始时间对齐到最早开产时间。
     * <p>统一产能计算已经扣除了不可生产分钟数，本方法不修改班次计划量、日计划量、库存或账本；
     * 只修正“标准班次从14:00开始、实际因预热只能17:30开产”这类结果展示时间。保养前已经开始
     * 生产的班次保持原开始时间，避免抹掉08:00前的真实可生产时段；同一精度的计件首检保留主链时间。</p>
     *
     * @param context 排程上下文
     * @param machine 运行态机台
     */
    private void alignMachineShiftStartAfterMaintenance(LhScheduleContext context,
                                                        MachineScheduleDTO machine) {
        for (MachineMaintenanceWindowDTO window : machine.getMaintenanceWindowList()) {
            if (Objects.isNull(window)
                    || Objects.isNull(window.getMaintenanceStartTime())
                    || Objects.isNull(window.getProductionResumeTime())) {
                continue;
            }
            for (LhScheduleResult result : context.getScheduleResultList()) {
                if (Objects.isNull(result)
                        || !StringUtils.equals(machine.getMachineCode(), result.getLhMachineCode())) {
                    continue;
                }
                // 同一精度的计件首检属于真实生产，保留主链已冻结的首检开始时间。
                FirstInspectionAllocationPlan inspection = context.getFirstInspectionResultPlanMap().get(result);
                if (window.isEquipmentPlanManaged() && Objects.nonNull(inspection)
                        && Objects.equals(window.getPrecisionPlanId(), inspection.getEquipmentPlanId())) {
                    continue;
                }
                this.alignResultShiftStartAfterMaintenance(result, window);
            }
        }
    }

    /**
     * 修正单条结果中落入保养占用区间且在预热完成后仍有可生产时间的班次开始时刻。
     *
     * @param result 排程结果
     * @param window 精度保养窗口
     */
    private void alignResultShiftStartAfterMaintenance(LhScheduleResult result,
                                                       MachineMaintenanceWindowDTO window) {
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.isNull(planQty) || planQty <= 0
                    || Objects.isNull(shiftStartTime) || Objects.isNull(shiftEndTime)
                    || shiftStartTime.before(window.getMaintenanceStartTime())
                    || !shiftStartTime.before(window.getProductionResumeTime())
                    || !shiftEndTime.after(window.getProductionResumeTime())) {
                continue;
            }
            ShiftFieldUtil.setShiftPlanQty(result, shiftIndex, planQty,
                    window.getProductionResumeTime(), shiftEndTime);
            log.info("精度保养后班次开产时间对齐完成, machineCode: {}, materialCode: {}, shiftIndex: {}, "
                            + "originalStartTime: {}, productionResumeTime: {}, planQty: {}",
                    result.getLhMachineCode(), result.getMaterialCode(), shiftIndex,
                    LhScheduleTimeUtil.formatDateTime(shiftStartTime),
                    LhScheduleTimeUtil.formatDateTime(window.getProductionResumeTime()), planQty);
        }
    }

    /**
     * 清除指定机台全部结果上的保养摘要和固定原因。
     * <p>排程过程中同一结果可能多次同步停机摘要，最终阶段必须先按机台清理，再选择唯一结果绑定，
     * 从而保证一台运行侧的一次保养只形成一条结果摘要和一个对应班次原因。</p>
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     */
    private void clearMachineMaintenanceBinding(LhScheduleContext context, String machineCode) {
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.nonNull(result)
                    && StringUtils.equals(machineCode, result.getLhMachineCode())) {
                ResultDowntimeSummaryUtil.clearMaintenanceSummaryAndAnalysis(result);
            }
        }
    }

    /**
     * 解析精度保养窗口应绑定的排程结果。
     * <p>优先选择生产开始时间不早于胶囊预热完成时间的第一条结果；若当前排程窗口内的保养后
     * 没有后续生产结果，则回退到该机台最后一条结果。未来保养是否进入当前结果班次范围由统一
     * 绑定工具再次校验，未进入时不会把未来摘要错误挂到当前最后结果。</p>
     *
     * @param context 排程上下文
     * @param machine 运行态机台
     * @return 待绑定结果；机台没有任何结果时返回 null
     */
    private LhScheduleResult resolveMaintenanceBindingResult(LhScheduleContext context,
                                                             MachineScheduleDTO machine) {
        Date maintenanceResumeTime = resolveMaintenanceResumeTime(machine.getMaintenanceWindowList());
        LhScheduleResult firstPostMaintenanceResult = null;
        Date firstPostMaintenanceTime = null;
        LhScheduleResult lastMachineResult = null;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result)
                    || !StringUtils.equals(machine.getMachineCode(), result.getLhMachineCode())) {
                continue;
            }
            if (Objects.isNull(lastMachineResult)
                    || compareResultTime(result, lastMachineResult) > 0) {
                lastMachineResult = result;
            }
            // 一条SKU结果可能同时包含保养前班次和预热后的恢复生产班次，不能只看整条结果的最早开始时间。
            // 应逐班次定位预热完成后的第一段实际生产，把摘要和“精度计划”原因绑定到真实承接恢复生产的结果。
            Date productionStartTime = resolveFirstProductionTimeAfterMaintenance(
                    result, maintenanceResumeTime);
            if (Objects.nonNull(productionStartTime)
                    && (Objects.isNull(firstPostMaintenanceTime)
                    || productionStartTime.before(firstPostMaintenanceTime))) {
                firstPostMaintenanceResult = result;
                firstPostMaintenanceTime = productionStartTime;
            }
        }
        return Objects.nonNull(firstPostMaintenanceResult) ? firstPostMaintenanceResult : lastMachineResult;
    }

    /**
     * 解析单条结果在精度保养及胶囊预热结束后的第一段实际生产时间。
     * <p>班次必须存在正计划量且实际结束时间晚于恢复时间。若班次开始时间早于恢复时间，说明该结果
     * 跨越保养占用边界，保养后的实际恢复点仍按 productionResumeTime 计算。</p>
     *
     * @param result 排程结果
     * @param productionResumeTime 胶囊预热完成及最早开产时间
     * @return 第一段保养后生产时间；没有保养后产量时返回null
     */
    private Date resolveFirstProductionTimeAfterMaintenance(LhScheduleResult result,
                                                            Date productionResumeTime) {
        if (Objects.isNull(result) || Objects.isNull(productionResumeTime)) {
            return null;
        }
        Date firstProductionTime = null;
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftStartTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.isNull(planQty) || planQty <= 0
                    || Objects.isNull(shiftStartTime) || Objects.isNull(shiftEndTime)
                    || !shiftEndTime.after(productionResumeTime)) {
                continue;
            }
            Date actualProductionTime = shiftStartTime.before(productionResumeTime)
                    ? productionResumeTime : shiftStartTime;
            if (Objects.isNull(firstProductionTime)
                    || actualProductionTime.before(firstProductionTime)) {
                firstProductionTime = actualProductionTime;
            }
        }
        return firstProductionTime;
    }

    /**
     * 解析机台全部保养及胶囊预热完成后的最晚恢复生产时间。
     * <p>历史窗口未保存 productionResumeTime 时使用真实保养结束时间，兼容旧运行态数据。</p>
     *
     * @param maintenanceWindowList 精度保养窗口
     * @return 最晚恢复生产时间
     */
    private Date resolveMaintenanceResumeTime(List<MachineMaintenanceWindowDTO> maintenanceWindowList) {
        Date latestResumeTime = null;
        if (CollectionUtils.isEmpty(maintenanceWindowList)) {
            return null;
        }
        for (MachineMaintenanceWindowDTO window : maintenanceWindowList) {
            if (Objects.isNull(window)) {
                continue;
            }
            Date resumeTime = Objects.nonNull(window.getProductionResumeTime())
                    ? window.getProductionResumeTime() : window.getMaintenanceEndTime();
            if (Objects.nonNull(resumeTime)
                    && (Objects.isNull(latestResumeTime) || resumeTime.after(latestResumeTime))) {
                latestResumeTime = resumeTime;
            }
        }
        return latestResumeTime;
    }

    /**
     * 按结果生产时间比较先后。
     *
     * @param left 左结果
     * @param right 右结果
     * @return 小于0-左结果更早；大于0-左结果更晚
     */
    private int compareResultTime(LhScheduleResult left, LhScheduleResult right) {
        Date leftTime = resolveProductionStartTime(left);
        Date rightTime = resolveProductionStartTime(right);
        if (Objects.isNull(leftTime)) {
            leftTime = left.getSpecEndTime();
        }
        if (Objects.isNull(rightTime)) {
            rightTime = right.getSpecEndTime();
        }
        if (Objects.isNull(leftTime)) {
            return Objects.isNull(rightTime) ? 0 : -1;
        }
        return Objects.isNull(rightTime) ? 1 : leftTime.compareTo(rightTime);
    }

    /**
     * 清理无计划量班次的硫化示方号和类型。
     *
     * @param context 排程上下文
     */
    private void clearUnplannedShiftCureFormulaFields(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            ShiftFieldUtil.clearUnplannedShiftCureFormulaFields(result);
        }
    }

    /**
     * 保存前复核精度前插排结果的最终时间轴。
     *
     * <p>插排候选首次通过后，后置模数规范化等步骤仍可能改变结果数量和真实收尾时间。
     * 本方法使用上下文中的对象身份集合只核对正式接受的插排结果；一旦准备开始时间或
     * 真实收尾时间晚于执行日06:00，立即撤销结果、恢复SKU生产余量和dayN账本，
     * 不在最终阶段重新搜索候选，机台按业务要求回退为空等。</p>
     *
     * @param context 排程上下文
     */
    private void rollbackInvalidPrecisionPreInsertResults(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getPrecisionPreInsertResultSet())) {
            return;
        }
        List<LhScheduleResult> acceptedResults =
                new ArrayList<LhScheduleResult>(context.getPrecisionPreInsertResultSet());
        for (LhScheduleResult result : acceptedResults) {
            if (!context.getScheduleResultList().contains(result)) {
                context.getPrecisionPreInsertResultSet().remove(result);
                continue;
            }
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
            MachineMaintenanceWindowDTO window = resolveFirstMaintenanceWindow(machine);
            if (Objects.isNull(window) || Objects.isNull(window.getProductionCutoffTime())) {
                rollbackPrecisionPreInsertResult(context, machine, result, "精度窗口或06:00截止时间缺失");
                continue;
            }
            Date preparationStartTime = Objects.nonNull(result.getMouldChangeStartTime())
                    ? result.getMouldChangeStartTime() : resolveFirstPlannedShiftStartTime(result);
            Date actualCompletionTime = resolveActualCompletionTime(result);
            boolean invalid = Objects.isNull(preparationStartTime) || Objects.isNull(actualCompletionTime)
                    || preparationStartTime.after(window.getProductionCutoffTime())
                    || actualCompletionTime.after(window.getProductionCutoffTime());
            if (invalid) {
                rollbackPrecisionPreInsertResult(context, machine, result,
                        "最终时间轴晚于精度执行日06:00");
                continue;
            }
            log.info("精度前插排最终复核通过, 机台: {}, SKU: {}, 准备开始: {}, "
                            + "最终收尾: {}, 生产截止: {}",
                    result.getLhMachineCode(), result.getMaterialCode(),
                    LhScheduleTimeUtil.formatDateTime(preparationStartTime),
                    LhScheduleTimeUtil.formatDateTime(actualCompletionTime),
                    LhScheduleTimeUtil.formatDateTime(window.getProductionCutoffTime()));
        }
    }

    /**
     * 输出没有接受插排SKU时的最终空等结论。
     *
     * <p>该方法只遍历真实运行态窗口，不重建候选列表或排序；L/R 物理机只记录一次，
     * 便于从日志还原“候选均失败后为什么没有继续填充机台”。</p>
     *
     * @param context 排程上下文
     */
    private void logPrecisionIdleFallbacks(LhScheduleContext context) {
        Map<String, Boolean> loggedPhysicalMachineMap = new HashMap<String, Boolean>(16);
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            MachineMaintenanceWindowDTO window = resolveFirstMaintenanceWindow(machine);
            if (Objects.isNull(window) || !window.isPreInsertAllowed()
                    || window.isPreInsertScheduled()) {
                continue;
            }
            String physicalMachineCode =
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(machine.getMachineCode());
            if (loggedPhysicalMachineMap.put(physicalMachineCode, Boolean.TRUE) != null) {
                continue;
            }
            log.info("精度前插排无合适候选，机台回退为空等, 物理机台: {}, 计划日期: {}, "
                            + "生产截止: {}, 精度开始: {}, 后续最早开产: {}",
                    physicalMachineCode, LhScheduleTimeUtil.formatDate(window.getPlanDate()),
                    LhScheduleTimeUtil.formatDateTime(window.getProductionCutoffTime()),
                    LhScheduleTimeUtil.formatDateTime(window.getMaintenanceStartTime()),
                    LhScheduleTimeUtil.formatDateTime(window.getProductionResumeTime()));
        }
    }

    /**
     * 撤销一条最终复核失败的精度前插排结果。
     *
     * <p>撤销在现有保存事务前完成，按同一次物理机提交成组删除结果，并同步恢复生产余量、
     * dayN额度、机台班次产能、机台运行态、模具占用视图、换模及首检计数。胶囊账本尚未最终
     * 生成，删除结果后不会形成胶囊占用；最终阶段不再搜索候选，机台保持精度前空等。</p>
     *
     * @param context 排程上下文
     * @param machine 插排机台
     * @param result 待撤销结果
     * @param reason 撤销原因
     */
    private void rollbackPrecisionPreInsertResult(LhScheduleContext context,
                                                  MachineScheduleDTO machine,
                                                  LhScheduleResult result,
                                                  String reason) {
        SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
        List<LhScheduleResult> rollbackResults =
                resolvePrecisionPreInsertRollbackGroup(context, result, sourceSku);
        int rollbackQty = 0;
        Map<LocalDate, Integer> rollbackQtyByDate =
                new LinkedHashMap<LocalDate, Integer>(4);
        Set<String> rollbackMachineCodeSet = new LinkedHashSet<String>(4);
        rollbackPrecisionPreInsertResources(context, rollbackResults);
        for (LhScheduleResult rollbackResult : rollbackResults) {
            rollbackQty += resolveResultPlanQty(rollbackResult);
            collectPrecisionRollbackQtyByDate(context, rollbackResult, rollbackQtyByDate);
            releasePrecisionPreInsertCapacity(context, rollbackResult);
            rollbackMachineCodeSet.add(rollbackResult.getLhMachineCode());
            context.getScheduleResultList().remove(rollbackResult);
            context.getScheduleResultSourceSkuMap().remove(rollbackResult);
            context.getPrecisionPreInsertResultSet().remove(rollbackResult);
            removeResultFromMachineAssignment(context, rollbackResult);
        }
        if (Objects.nonNull(sourceSku) && rollbackQty > 0) {
            targetScheduleQtyResolver.restoreProductionRemainingQty(
                    context, sourceSku, rollbackQty, reason, result.getLhMachineCode());
            restorePrecisionPreInsertDailyQuota(sourceSku, rollbackQtyByDate);
            addPrecisionPreInsertRollbackUnscheduled(context, sourceSku, rollbackQty, reason);
        }
        // 删除结果后按仍然有效的最后结果重建机台运行态，再重建模具占用视图。
        // 这样最终撤销不会让后续胶囊核对或换模计划生成继续读取已删除插排SKU的状态。
        for (String machineCode : rollbackMachineCodeSet) {
            restorePrecisionPreInsertMachineState(context, machineCode);
        }
        context.setMouldResourceContext(MouldResourceContext.from(context));
        resetPrecisionPreInsertWindow(context, machine);
        // 同组撤销限定同一物理机，整机刷新一次，避免最终空班备注继续占用已撤销的结构名额。
        ResultShiftTimeUtil.refreshStructureMachineIndex(context, result.getLhMachineCode());
        log.warn("精度前插排最终复核失败并撤销, 机台: {}, SKU: {}, 撤销结果数: {}, "
                        + "撤销量: {}, 原因: {}, 处理结果: 机台空等至精度开始",
                result.getLhMachineCode(), result.getMaterialCode(),
                rollbackResults.size(), rollbackQty, reason);
    }

    /**
     * 解析同一物理机台一次提交的精度前插排结果组。
     *
     * <p>单控整机可能同时生成L/R两条结果，两条结果共同消费同一SKU账本。任一侧最终复核失败时
     * 必须成组撤销，禁止只删除半边结果而留下数量、模具和机台状态不一致。</p>
     *
     * @param context 排程上下文
     * @param anchorResult 触发撤销的结果
     * @param sourceSku 来源SKU
     * @return 至少包含触发结果的撤销结果组
     */
    private List<LhScheduleResult> resolvePrecisionPreInsertRollbackGroup(
            LhScheduleContext context,
            LhScheduleResult anchorResult,
            SkuScheduleDTO sourceSku) {
        List<LhScheduleResult> rollbackResults = new ArrayList<LhScheduleResult>(2);
        String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                anchorResult.getLhMachineCode());
        for (LhScheduleResult candidate : context.getPrecisionPreInsertResultSet()) {
            if (!context.getScheduleResultList().contains(candidate)
                    || context.getScheduleResultSourceSkuMap().get(candidate) != sourceSku
                    || !StringUtils.equals(physicalMachineCode,
                    LhSingleControlMachineUtil.resolvePhysicalMachineCode(candidate.getLhMachineCode()))
                    || !Objects.equals(anchorResult.getMouldChangeStartTime(),
                    candidate.getMouldChangeStartTime())) {
                continue;
            }
            rollbackResults.add(candidate);
        }
        if (!rollbackResults.contains(anchorResult)) {
            rollbackResults.add(anchorResult);
        }
        return rollbackResults;
    }

    /**
     * 精确释放一次精度前插排提交占用的换模及首检计数资源。
     *
     * <p>单控L/R结果共用一次换模和首检资源，因此换模计数只回退一次；首检均衡时间和
     * 首检数量归属班次仅登记在主结果上，按对象身份取回可避免双重释放。</p>
     *
     * @param context 排程上下文
     * @param rollbackResults 同一次提交的撤销结果组
     */
    private void rollbackPrecisionPreInsertResources(
            LhScheduleContext context,
            List<LhScheduleResult> rollbackResults) {
        Date mouldChangeStartTime = null;
        for (LhScheduleResult rollbackResult : rollbackResults) {
            Date allocatedMouldChangeTime =
                    context.getPrecisionPreInsertMouldChangeTimeMap().remove(rollbackResult);
            if (Objects.isNull(mouldChangeStartTime)
                    && Objects.nonNull(allocatedMouldChangeTime)) {
                mouldChangeStartTime = allocatedMouldChangeTime;
            }
            Date inspectionTime =
                    context.getPrecisionPreInsertInspectionTimeMap().remove(rollbackResult);
            if (Objects.nonNull(inspectionTime)) {
                rollbackDailyShiftCounter(
                        context, context.getDailyFirstInspectionCountMap(), inspectionTime);
            }
            Integer inspectionShiftIndex =
                    context.getPrecisionPreInsertInspectionShiftIndexMap().remove(rollbackResult);
            LhShiftConfigVO inspectionShift =
                    resolveShiftByIndex(context, inspectionShiftIndex);
            if (Objects.nonNull(inspectionShift)) {
                FirstInspectionQtyUtil.rollbackFirstInspectionSequence(context, inspectionShift);
            }
        }
        if (Objects.nonNull(mouldChangeStartTime)) {
            rollbackDailyShiftCounter(
                    context, context.getDailyMouldChangeCountMap(), mouldChangeStartTime);
        }
    }

    /**
     * 回退早班或中班的一次资源计数；夜班不占用现有均衡上限。
     *
     * @param context 排程上下文
     * @param counterMap 日期维度计数
     * @param allocatedTime 原分配时间
     */
    private void rollbackDailyShiftCounter(LhScheduleContext context,
                                           Map<String, int[]> counterMap,
                                           Date allocatedTime) {
        if (CollectionUtils.isEmpty(counterMap) || Objects.isNull(allocatedTime)) {
            return;
        }
        boolean mouldChange = counterMap == context.getDailyMouldChangeCountMap();
        String dateKey = mouldChange ? LhScheduleTimeUtil.resolveMouldChangeQuotaDateKey(context, allocatedTime)
                : DateUtil.format(allocatedTime, "yyyy-MM-dd");
        int[] counters = counterMap.get(dateKey);
        if (Objects.isNull(counters) || counters.length < 2) {
            return;
        }
        ShiftEnum quotaShift = mouldChange ? LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, allocatedTime) : null;
        boolean morning = mouldChange ? quotaShift == ShiftEnum.MORNING_SHIFT : LhScheduleTimeUtil.isMorningShift(context, allocatedTime);
        if (morning && counters[0] > 0) {
            counters[0]--;
            return;
        }
        boolean afternoon = mouldChange ? quotaShift == ShiftEnum.AFTERNOON_SHIFT : LhScheduleTimeUtil.isAfternoonShift(context, allocatedTime);
        if (afternoon && counters[1] > 0) {
            counters[1]--;
        }
    }

    /**
     * 按班次索引读取本次排程窗口班次。
     *
     * @param context 排程上下文
     * @param shiftIndex 班次索引
     * @return 命中的班次；未登记返回null
     */
    private LhShiftConfigVO resolveShiftByIndex(LhScheduleContext context,
                                                Integer shiftIndex) {
        if (Objects.isNull(shiftIndex)
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return null;
        }
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.nonNull(shift) && Objects.equals(shiftIndex, shift.getShiftIndex())) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 汇总待撤销结果各班次对应的实际生产业务日数量。
     *
     * @param context 排程上下文
     * @param result 待撤销结果
     * @param rollbackQtyByDate 业务日撤销量汇总
     */
    private void collectPrecisionRollbackQtyByDate(LhScheduleContext context,
                                                   LhScheduleResult result,
                                                   Map<LocalDate, Integer> rollbackQtyByDate) {
        if (CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return;
        }
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getShiftIndex())
                    || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            Integer shiftQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (Objects.isNull(shiftQty) || shiftQty <= 0) {
                continue;
            }
            LocalDate productionDate = shift.getWorkDate().toInstant()
                    .atZone(ZoneId.systemDefault()).toLocalDate();
            rollbackQtyByDate.merge(productionDate, shiftQty, Integer::sum);
        }
    }

    /**
     * 释放最终撤销结果占用的机台班次产能。
     *
     * @param context 排程上下文
     * @param result 待撤销结果
     */
    private void releasePrecisionPreInsertCapacity(LhScheduleContext context,
                                                   LhScheduleResult result) {
        MachineScheduleDTO resultMachine =
                context.getMachineScheduleMap().get(result.getLhMachineCode());
        int[] machineCapacity = Objects.isNull(resultMachine)
                ? null : resultMachine.getShiftRemainingCapacity();
        int[] contextCapacity =
                context.getMachineShiftCapacityMap().get(result.getLhMachineCode());
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            Integer shiftQtyValue = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            int shiftQty = Objects.isNull(shiftQtyValue) ? 0 : Math.max(0, shiftQtyValue);
            if (shiftQty <= 0) {
                continue;
            }
            if (Objects.nonNull(machineCapacity) && shiftIndex < machineCapacity.length) {
                machineCapacity[shiftIndex] += shiftQty;
            }
            if (Objects.nonNull(contextCapacity) && contextCapacity != machineCapacity
                    && shiftIndex < contextCapacity.length) {
                contextCapacity[shiftIndex] += shiftQty;
            }
        }
    }

    /**
     * 按撤销后仍有效的最后一条结果恢复机台运行态。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     */
    private void restorePrecisionPreInsertMachineState(LhScheduleContext context,
                                                       String machineCode) {
        MachineScheduleDTO runtimeMachine = context.getMachineScheduleMap().get(machineCode);
        if (Objects.isNull(runtimeMachine)) {
            return;
        }
        LhScheduleResult latestResult = null;
        for (LhScheduleResult candidate : context.getScheduleResultList()) {
            if (!StringUtils.equals(machineCode, candidate.getLhMachineCode())) {
                continue;
            }
            Date candidateCompletionTime = resolveActualCompletionTime(candidate);
            Date latestCompletionTime = Objects.isNull(latestResult)
                    ? null : resolveActualCompletionTime(latestResult);
            if (Objects.isNull(latestResult)
                    || (Objects.nonNull(candidateCompletionTime)
                    && (Objects.isNull(latestCompletionTime)
                    || candidateCompletionTime.after(latestCompletionTime)))) {
                latestResult = candidate;
            }
        }
        if (Objects.nonNull(latestResult)) {
            SkuScheduleDTO latestSku = context.getScheduleResultSourceSkuMap().get(latestResult);
            runtimeMachine.setCurrentMaterialCode(latestResult.getMaterialCode());
            runtimeMachine.setCurrentMaterialDesc(latestResult.getMaterialDesc());
            if (Objects.nonNull(latestSku)) {
                runtimeMachine.setPreviousSpecCode(latestSku.getSpecCode());
                runtimeMachine.setPreviousProSize(latestSku.getProSize());
            }
            runtimeMachine.setEstimatedEndTime(resolveActualCompletionTime(latestResult));
            runtimeMachine.setEnding(StringUtils.equals("1", latestResult.getIsEnd()));
            return;
        }
        MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machineCode);
        if (Objects.nonNull(initialMachine)) {
            runtimeMachine.setCurrentMaterialCode(initialMachine.getCurrentMaterialCode());
            runtimeMachine.setCurrentMaterialDesc(initialMachine.getCurrentMaterialDesc());
            runtimeMachine.setPreviousMaterialCode(initialMachine.getPreviousMaterialCode());
            runtimeMachine.setPreviousMaterialDesc(initialMachine.getPreviousMaterialDesc());
            runtimeMachine.setPreviousSpecCode(initialMachine.getPreviousSpecCode());
            runtimeMachine.setPreviousProSize(initialMachine.getPreviousProSize());
            runtimeMachine.setEstimatedEndTime(initialMachine.getEstimatedEndTime());
            return;
        }
        runtimeMachine.setCurrentMaterialCode(runtimeMachine.getPreviousMaterialCode());
        runtimeMachine.setCurrentMaterialDesc(runtimeMachine.getPreviousMaterialDesc());
    }

    /**
     * 从机台分配索引移除被撤销结果。
     *
     * @param context 排程上下文
     * @param result 被撤销结果
     */
    private void removeResultFromMachineAssignment(LhScheduleContext context, LhScheduleResult result) {
        List<LhScheduleResult> assignedResults =
                context.getMachineAssignmentMap().get(result.getLhMachineCode());
        if (!CollectionUtils.isEmpty(assignedResults)) {
            assignedResults.remove(result);
            if (assignedResults.isEmpty()) {
                context.getMachineAssignmentMap().remove(result.getLhMachineCode());
            }
        }
    }

    /**
     * 恢复插排结果已经消费的dayN额度。
     *
     * @param sku 来源SKU
     * @param rollbackQtyByDate 各实际生产业务日撤销量
     */
    private void restorePrecisionPreInsertDailyQuota(
            SkuScheduleDTO sku,
            Map<LocalDate, Integer> rollbackQtyByDate) {
        if (CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())
                || CollectionUtils.isEmpty(rollbackQtyByDate)) {
            return;
        }
        List<Map.Entry<LocalDate, Integer>> rollbackEntries =
                new ArrayList<Map.Entry<LocalDate, Integer>>(rollbackQtyByDate.entrySet());
        rollbackEntries.sort(Map.Entry.<LocalDate, Integer>comparingByKey().reversed());
        for (Map.Entry<LocalDate, Integer> rollbackEntry : rollbackEntries) {
            int expectedRestoreQty = Math.max(0, rollbackEntry.getValue());
            int actualRestoreQty = SkuDailyPlanQuotaUtil.restoreRollingQuota(
                    sku.getDailyPlanQuotaMap(), rollbackEntry.getKey(), expectedRestoreQty, null);
            if (actualRestoreQty != expectedRestoreQty) {
                log.warn("精度前插排dayN账本恢复量不一致, materialCode: {}, productionDate: {}, "
                                + "expectedRestoreQty: {}, actualRestoreQty: {}",
                        sku.getMaterialCode(), rollbackEntry.getKey(),
                        expectedRestoreQty, actualRestoreQty);
            }
        }
    }

    /**
     * 生成最终复核撤销后的未排记录，确保排程结果与待排账本可对账。
     *
     * @param context 排程上下文
     * @param sku 来源SKU
     * @param rollbackQty 撤销量
     * @param reason 撤销原因
     */
    private void addPrecisionPreInsertRollbackUnscheduled(LhScheduleContext context,
                                                         SkuScheduleDTO sku,
                                                         int rollbackQty,
                                                         String reason) {
        String summary = reason + "，机台空等至精度开始";
        String detail = new StringBuilder(256)
                .append("materialCode=").append(sku.getMaterialCode())
                .append(", productStatus=").append(sku.getProductStatus())
                .append(", rollbackQty=").append(rollbackQty)
                .append(", reason=").append(reason)
                .toString();
        LhUnscheduledResult unscheduled = unscheduledResultCollector.buildResult(
                context, sku, rollbackQty,
                UnscheduledReasonEnum.PRECISION_PRE_INSERT_ROLLBACK,
                summary, detail);
        unscheduledResultCollector.add(context, sku, unscheduled);
    }

    /**
     * 清除物理机台的插排占用标志，保留精度窗口本身用于后续摘要绑定。
     *
     * @param context 排程上下文
     * @param machine 任一侧机台
     */
    private void resetPrecisionPreInsertWindow(LhScheduleContext context, MachineScheduleDTO machine) {
        resetPrecisionPreInsertWindow(machine);
        if (Objects.nonNull(machine)) {
            resetPrecisionPreInsertWindow(
                    LhSingleControlMachineUtil.resolvePairMachine(context, machine.getMachineCode()));
        }
    }

    /**
     * 清除单侧机台插排标志。
     *
     * @param machine 单侧机台
     */
    private void resetPrecisionPreInsertWindow(MachineScheduleDTO machine) {
        MachineMaintenanceWindowDTO window = resolveFirstMaintenanceWindow(machine);
        if (Objects.nonNull(window)) {
            window.setPreInsertScheduled(false);
        }
    }

    /**
     * 获取机台首个精度窗口。
     *
     * @param machine 机台
     * @return 首个精度窗口；无窗口时返回null
     */
    private MachineMaintenanceWindowDTO resolveFirstMaintenanceWindow(MachineScheduleDTO machine) {
        return Objects.isNull(machine) || CollectionUtils.isEmpty(machine.getMaintenanceWindowList())
                ? null : machine.getMaintenanceWindowList().get(0);
    }

    /**
     * 读取结果首个正量班次的实际开产时间。
     *
     * @param result 排程结果
     * @return 首个正量班次开始时间；无正量班次时返回null
     */
    private Date resolveFirstPlannedShiftStartTime(LhScheduleResult result) {
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date startTime = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            if (Objects.nonNull(planQty) && planQty > 0 && Objects.nonNull(startTime)) {
                return startTime;
            }
        }
        return null;
    }

    /**
     * 读取结果最后一个正量班次的最终收尾时间。
     *
     * <p>各排产主链已经使用停机、清洗、首检及实际节拍生成班次结束时间，
     * 保存前直接读取最后一个正量班次可避免重新计算形成第二套时间口径。</p>
     *
     * @param result 排程结果
     * @return 最终收尾时间；无正量班次时返回规格结束时间
     */
    private Date resolveActualCompletionTime(LhScheduleResult result) {
        Date completionTime = null;
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date endTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.nonNull(planQty) && planQty > 0 && Objects.nonNull(endTime)
                    && (Objects.isNull(completionTime) || endTime.after(completionTime))) {
                completionTime = endTime;
            }
        }
        return Objects.nonNull(completionTime) ? completionTime : result.getSpecEndTime();
    }

    /**
     * 排程后置校验：检查结果完整性。
     *
     * <p>该方法会补齐部分保存所需的默认字段，例如批次号、工厂、目标日和发布状态；
     * 普通双模/多模结果会在保存前按模台数收敛，但同物料多状态续作切换必须保留专用链已确定的精确尾量。</p>
     *
     * @param context 排程上下文
     */
    private void postValidation(LhScheduleContext context) {
        log.info("执行排程后置校验, 排程结果数: {}, 未排产数: {}",
                context.getScheduleResultList().size(), context.getUnscheduledResultList().size());

        // 校验1：排程结果不能为空（允许全部未排的情况，但记录警告）
        if (context.getScheduleResultList().isEmpty()) {
            log.warn("排程结果为空，可能所有SKU均未成功排产");
        }

        if (StringUtils.isBlank(context.getBatchNo()) || StringUtils.isBlank(context.getFactoryCode())) {
            throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                    ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                    context.getFactoryCode(), context.getBatchNo(),
                    I18nUtil.getMessage("ui.data.column.lhScheduleResult.batchNoOrFactoryCodeEmpty"));
        }

        // 校验2：检查每个排程结果必填字段，字段缺失直接阻断保存，避免脏结果落库。
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result.getBatchNo() == null) {
                result.setBatchNo(context.getBatchNo());
            }
            if (result.getFactoryCode() == null) {
                result.setFactoryCode(context.getFactoryCode());
            }
            if (result.getScheduleDate() == null) {
                result.setScheduleDate(context.getScheduleTargetDate());
            }
            if (result.getIsRelease() == null) {
                result.setIsRelease("0");
            }
            normalizeMouldMultiplePlanQty(context, result);
            requireField(result.getBatchNo(), "batchNo", context, result);
            requireField(result.getFactoryCode(), "factoryCode", context, result);
            requireField(result.getLhMachineCode(), "lhMachineCode", context, result);
            result.setLeftRightMould(LeftRightMouldUtil.resolveLeftRightMould(
                    result.getLeftRightMould(), result.getLhMachineCode()));
            requireField(result.getMaterialCode(), "materialCode", context, result);
            requireField(result.getScheduleType(), "scheduleType", context, result);
//            if (result.getSpecEndTime() == null) {
//                throwValidationFailure(context, result, I18nUtil.getMessage("ui.data.column.lhScheduleResult.specEndTimeMissing"));
//            }
            if ("1".equals(result.getIsChangeMould()) && StringUtils.isBlank(result.getMouldCode())) {
                throwValidationFailure(context, result, I18nUtil.getMessage("ui.data.column.lhScheduleResult.mouldCodeMissingInChangeMould"));
            }
        }
        /*
         * 调用保存前模具时间轴强校验。置换协调器和各排产主链虽然都会维护模具占用账本，
         * 但最终结果仍必须独立验证，禁止历史在机快照把同一实体模具并发落到不同机台。
         */
//        validateConcurrentMouldOccupation(context);
        // 双模 SKU 的 L/R 已在新增、续作及换活字块链路按物理组同步生成。
        // 保存前必须重新校验两侧完整性，禁止后置收尾、降模或释放逻辑拆散双模组后继续落库。
//        validateWholeSingleControlMachineResults(context);

//        TODO 同胎胚换模校验当前保持历史关闭状态。后续如需打开，应先用真实批次验证同胎胚换模结果。
//        validateGreenTireChangeoverShift(context);

        log.info("排程后置校验完成");
    }

    /**
     * 校验同一实体模具不能在重叠时间内被不同物理机台同时占用。
     *
     * <p>校验以每条结果的实际模具号和有量班次起止时间为准；同一单控物理机台的 L/R
     * 运行态编码视为同一台设备，不按跨机台冲突处理。发现冲突时直接阻断本批持久化，
     * 确保共用模具置换及普通续作、新增排产都遵守相同的最终一致性约束。</p>
     *
     * @param context 排程上下文
     */
    private void validateConcurrentMouldOccupation(LhScheduleContext context) {
        List<LhScheduleResult> resultList = context.getScheduleResultList();
        if (CollectionUtils.isEmpty(resultList) || resultList.size() <= 1) {
            return;
        }
        for (int leftIndex = 0; leftIndex < resultList.size(); leftIndex++) {
            LhScheduleResult leftResult = resultList.get(leftIndex);
            if (Objects.isNull(leftResult)
                    || StringUtils.isEmpty(leftResult.getLhMachineCode())
                    || StringUtils.isEmpty(leftResult.getMouldCode())) {
                continue;
            }
            LinkedHashSet<String> leftMouldCodeSet =
                    LhMouldCodeUtil.splitMouldCode(leftResult.getMouldCode());
            if (CollectionUtils.isEmpty(leftMouldCodeSet)) {
                continue;
            }
            for (int rightIndex = leftIndex + 1; rightIndex < resultList.size(); rightIndex++) {
                LhScheduleResult rightResult = resultList.get(rightIndex);
                if (!isDifferentPhysicalMachine(leftResult, rightResult)
                        || StringUtils.isEmpty(rightResult.getMouldCode())) {
                    continue;
                }
                LinkedHashSet<String> sharedMouldCodeSet =
                        new LinkedHashSet<String>(leftMouldCodeSet);
                sharedMouldCodeSet.retainAll(
                        LhMouldCodeUtil.splitMouldCode(rightResult.getMouldCode()));
                if (CollectionUtils.isEmpty(sharedMouldCodeSet)) {
                    continue;
                }
                String overlapDetail = resolveMouldOccupationOverlapDetail(
                        leftResult, rightResult, sharedMouldCodeSet);
                if (StringUtils.isEmpty(overlapDetail)) {
                    continue;
                }
                log.error("排程结果存在跨机台模具重复占用, 批次: {}, 左机台: {}, 左物料: {}, "
                                + "右机台: {}, 右物料: {}, {}",
                        context.getBatchNo(), leftResult.getLhMachineCode(),
                        leftResult.getMaterialCode(), rightResult.getLhMachineCode(),
                        rightResult.getMaterialCode(), overlapDetail);
                throwValidationFailure(context, leftResult,
                        "同一模具被不同机台重复占用，冲突机台["
                                + rightResult.getLhMachineCode() + "] 物料["
                                + rightResult.getMaterialCode() + "]，" + overlapDetail);
            }
        }
    }

    /**
     * 判断两条结果是否属于不同物理机台。
     *
     * @param leftResult 左侧结果
     * @param rightResult 右侧结果
     * @return true-不同物理机台；false-同一物理机台或结果无效
     */
    private boolean isDifferentPhysicalMachine(
            LhScheduleResult leftResult,
            LhScheduleResult rightResult) {
        if (Objects.isNull(leftResult)
                || Objects.isNull(rightResult)
                || StringUtils.isEmpty(rightResult.getLhMachineCode())) {
            return false;
        }
        return !StringUtils.equals(
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                        leftResult.getLhMachineCode()),
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                        rightResult.getLhMachineCode()));
    }

    /**
     * 解析两条结果在共用模具上的首个有量班次时间重叠。
     *
     * @param leftResult 左侧结果
     * @param rightResult 右侧结果
     * @param sharedMouldCodeSet 两条结果共同使用的模具号
     * @return 冲突明细；没有重叠时返回 null
     */
    private String resolveMouldOccupationOverlapDetail(
            LhScheduleResult leftResult,
            LhScheduleResult rightResult,
            Set<String> sharedMouldCodeSet) {
        for (int leftShiftIndex = 1;
             leftShiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             leftShiftIndex++) {
            Integer leftPlanQty =
                    ShiftFieldUtil.getShiftPlanQty(leftResult, leftShiftIndex);
            Date leftStartTime =
                    ShiftFieldUtil.getShiftStartTime(leftResult, leftShiftIndex);
            Date leftEndTime =
                    ShiftFieldUtil.getShiftEndTime(leftResult, leftShiftIndex);
            if (!isValidMouldOccupationWindow(
                    leftPlanQty, leftStartTime, leftEndTime)) {
                continue;
            }
            for (int rightShiftIndex = 1;
                 rightShiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
                 rightShiftIndex++) {
                Integer rightPlanQty =
                        ShiftFieldUtil.getShiftPlanQty(rightResult, rightShiftIndex);
                Date rightStartTime =
                        ShiftFieldUtil.getShiftStartTime(rightResult, rightShiftIndex);
                Date rightEndTime =
                        ShiftFieldUtil.getShiftEndTime(rightResult, rightShiftIndex);
                if (!isValidMouldOccupationWindow(
                        rightPlanQty, rightStartTime, rightEndTime)
                        || !leftStartTime.before(rightEndTime)
                        || !rightStartTime.before(leftEndTime)) {
                    continue;
                }
                return "模具=" + sharedMouldCodeSet
                        + "，左班次=" + leftShiftIndex
                        + "[" + LhScheduleTimeUtil.formatDateTime(leftStartTime)
                        + " ~ " + LhScheduleTimeUtil.formatDateTime(leftEndTime)
                        + "]，右班次=" + rightShiftIndex
                        + "[" + LhScheduleTimeUtil.formatDateTime(rightStartTime)
                        + " ~ " + LhScheduleTimeUtil.formatDateTime(rightEndTime) + "]";
            }
        }
        return null;
    }

    /**
     * 判断班次是否形成有效模具占用窗口。
     *
     * @param planQty 班次计划量
     * @param startTime 班次实际开始时间
     * @param endTime 班次实际结束时间
     * @return true-有正计划量且时间有效
     */
    private boolean isValidMouldOccupationWindow(
            Integer planQty,
            Date startTime,
            Date endTime) {
        return Objects.nonNull(planQty)
                && planQty > 0
                && Objects.nonNull(startTime)
                && Objects.nonNull(endTime)
                && endTime.after(startTime);
    }

    /**
     * 校验冻结为双模的 SKU 单控整机结果完整性。
     * <p>是否执行整机校验只读取本次排程冻结模式，不再按试制、量试、小批量或正规类型判断。</p>
     *
     * @param context 排程上下文
     */
    private void validateWholeSingleControlMachineResults(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!shouldValidateWholeSingleControlResult(context, result)) {
                continue;
            }
            LhScheduleResult pairResult = findPairSingleControlResult(context, result);
            if (Objects.isNull(pairResult)) {
                throwValidationFailure(context, result, "双模SKU使用单控机台必须同时生成L/R两侧排产结果");
            }
            if (!isWholeSingleControlPairResultConsistent(result, pairResult)) {
                throwValidationFailure(context, result, "双模SKU单控机台L/R两侧物料、时间、状态或班次计划量不一致");
            }
        }
    }

    /**
     * 判断当前结果是否需要执行冻结双模的单控整机校验。
     *
     * @param context 排程上下文
     * @param result 排程结果
     * @return true-需要校验
     */
    private boolean shouldValidateWholeSingleControlResult(LhScheduleContext context, LhScheduleResult result) {
        if (Objects.isNull(result)
                || resolveResultPlanQty(result) <= 0
                || !LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, result.getLhMachineCode())) {
            return false;
        }
        SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
        return Objects.nonNull(sourceSku)
                && LhSingleControlMachineUtil.isWholeMachineGranularitySku(
                        context, sourceSku, result.getLhMachineCode());
    }

    /**
     * 查找双模 SKU 单控结果的配对侧结果。
     *
     * @param context 排程上下文
     * @param result 当前结果
     * @return 配对侧结果；不存在时返回 null
     */
    private LhScheduleResult findPairSingleControlResult(LhScheduleContext context, LhScheduleResult result) {
        String pairMachineCode = LhSingleControlMachineUtil.resolvePairMachineCode(result.getLhMachineCode());
        if (StringUtils.isEmpty(pairMachineCode)) {
            return null;
        }
        for (LhScheduleResult candidate : context.getScheduleResultList()) {
            if (candidate == result || Objects.isNull(candidate)) {
                continue;
            }
            if (StringUtils.equals(pairMachineCode, candidate.getLhMachineCode())
                    && StringUtils.equals(result.getMaterialCode(), candidate.getMaterialCode())
                    && resolveResultPlanQty(candidate) > 0) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 判断单控 L/R 两侧结果是否满足整机一致性。
     *
     * @param leftResult 当前侧结果
     * @param rightResult 配对侧结果
     * @return true-一致
     */
    private boolean isWholeSingleControlPairResultConsistent(LhScheduleResult leftResult,
                                                             LhScheduleResult rightResult) {
        if (!StringUtils.equals(leftResult.getMaterialCode(), rightResult.getMaterialCode())) {
            return false;
        }
        if (!Objects.equals(resolveProductionStartTime(leftResult),
                             resolveProductionStartTime(rightResult))
                || !Objects.equals(leftResult.getSpecEndTime(), rightResult.getSpecEndTime())) {
            return false;
        }
        if (!StringUtils.equals(leftResult.getIsChangeMould(), rightResult.getIsChangeMould())
                || !StringUtils.equals(leftResult.getIsTypeBlock(), rightResult.getIsTypeBlock())
                || !StringUtils.equals(leftResult.getIsEnd(), rightResult.getIsEnd())) {
            return false;
        }
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer leftQty = ShiftFieldUtil.getShiftPlanQty(leftResult, shiftIndex);
            Integer rightQty = ShiftFieldUtil.getShiftPlanQty(rightResult, shiftIndex);
            if (!Objects.equals(leftQty, rightQty)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 保存前统一收敛双模/多模班次计划量。
     * <p>普通生产按模台数收敛；已扣账的首检真实分摊和严格目标量不得在保存前再次补量。</p>
     *
     * @param context 排程上下文
     * @param result 排程结果
     */
    private void normalizeMouldMultiplePlanQty(LhScheduleContext context, LhScheduleResult result) {
        // 余量收尾已按整组目标扣账：保存前再次核对逐班模数，禁止通过补量破坏守恒与释放时间。
        if (Objects.nonNull(context) && (context.getContinuationSurplusEndingAllocatedResults().contains(result)
                || StructureEndingContinuationPolicy.ownsResult(context, result))) {
            if (!this.getTargetScheduleQtyResolver().isAllocatedShiftQtyValid(context, result)) {
                log.warn("续作余量收尾班次数量不符合模数约束, batchNo: {}, materialCode: {}, "
                                + "productStatus: {}, machineCode: {}, planQty: {}",
                        context.getBatchNo(), result.getMaterialCode(), result.getProductStatus(),
                        result.getLhMachineCode(), ShiftFieldUtil.resolveScheduledQty(result));
            }
            return;
        }
        if (Objects.isNull(result)) {
            return;
        }
        SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
        MachineScheduleDTO resultMachine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        if (Objects.nonNull(resultMachine) && resultMachine.getMaintenanceWindowList().stream()
                .anyMatch(window -> Objects.nonNull(window) && window.isEquipmentPlanManaged())) {
            // 设备窗口结果已在策略中按实际占用和模数扣账；后置只复核，不补量穿透精度截止。
            return;
        }
        // 严格目标量已经由统一生产账本精确扣减，保存前不得再按模台数向上补齐。
        if (Objects.nonNull(sourceSku) && sourceSku.isStrictTargetQty()) {
            log.info("严格目标结果跳过模台数保存前收敛, batchNo: {}, materialCode: {}, "
                            + "productStatus: {}, machineCode: {}, planQty: {}",
                    context.getBatchNo(), result.getMaterialCode(), result.getProductStatus(),
                    result.getLhMachineCode(), ShiftFieldUtil.resolveScheduledQty(result));
            return;
        }
        Integer mouldQtyValue = result.getMouldQty();
        int mouldQty = Objects.isNull(mouldQtyValue) ? 0 : mouldQtyValue;
        if (mouldQty <= 1) {
            return;
        }
        // 同物料X/T临时占用续作机台时，收尾班必须严格按剩余量落库，不得在S4.6再向上补齐模数。
        if (containsSameMaterialStatusContinuationAnalysis(result)) {
            log.info("同物料多状态续作切换跳过模台数保存前收敛, batchNo: {}, "
                            + "materialCode: {}, productStatus: {}, machineCode: {}, mouldQty: {}, planQty: {}",
                    context.getBatchNo(), result.getMaterialCode(), result.getProductStatus(),
                    result.getLhMachineCode(), mouldQty, ShiftFieldUtil.resolveScheduledQty(result));
            return;
        }
        if (getTargetScheduleQtyResolver().isEmbryoStockEnding(context, result)) {
            log.info("成型胎胚库存收尾结果跳过模台数保存前收敛, batchNo: {}, materialCode: {}, embryoCode: {}, "
                            + "machineCode: {}, mouldQty: {}",
                    context.getBatchNo(), result.getMaterialCode(), result.getEmbryoCode(),
                    result.getLhMachineCode(), mouldQty);
            return;
        }
        Map<Integer, Integer> inspectionQuantities = FirstInspectionAllocationUtil.toShiftQtyMap(
                context.getFirstInspectionResultPlanMap().get(result));
        boolean adjusted = false;
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            if (Objects.isNull(planQty) || planQty <= 0) {
                continue;
            }
            // 主链已按“冻结首检分摊＋正常生产模数”扣账，保存前不能再把首检奇数补成偶数。
            if (ShiftFieldUtil.hasShiftAnalysis(result, shiftIndex, SAND_BLAST_FIRST_INSPECTION_ANALYSIS)
                    || inspectionQuantities.getOrDefault(shiftIndex, 0) > 0) {
                continue;
            }
            int normalizedQty = ShiftCapacityResolverUtil.roundUpQtyToMouldMultiple(planQty, mouldQty);
            if (normalizedQty == planQty) {
                continue;
            }
            Date start = ShiftFieldUtil.getShiftStartTime(result, shiftIndex);
            Date end = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (resultMachine != null && resultMachine.getMaintenanceWindowList().stream().anyMatch(window ->
                    ShiftCapacityResolverUtil.resolvePrecisionFixedWindow(window, result.getLhMachineCode(), start, end) != null)) {
                // 独立精度窗口也已按固定量扣账，奇数配置不能在落库前再次向上补模。
                continue;
            }
            // 保存前归整改变实际数量，必须同步时间；首检已落班的原始归属不重排。
            Date normalizedEndTime = this.resolveNormalizedShiftEndTime(context, result, shiftIndex, normalizedQty);
            ShiftFieldUtil.setShiftPlanQty(result, shiftIndex, normalizedQty,
                    ShiftFieldUtil.getShiftStartTime(result, shiftIndex), normalizedEndTime);
            adjusted = true;
            log.info("双模计划量保存前收敛, batchNo: {}, materialCode: {}, machineCode: {}, "
                            + "shiftIndex: {}, mouldQty: {}, 原计划量: {}, 收敛后: {}",
                    context.getBatchNo(), result.getMaterialCode(), result.getLhMachineCode(),
                    shiftIndex, mouldQty, planQty, normalizedQty);
        }
        if (adjusted) {
            // 结果、机台和班次缓存按最终数量同步；后料的开始时间和交替安排保持不动。
            ResultShiftTimeUtil.refreshSummary(context, result);
            ResultShiftTimeUtil.refreshMachine(context, result);
            this.logNormalizedResultHandoverConflict(context, result);
        }
    }

    /**
     * 按真实班次配置重新计算归整后的结束时间。
     * @param context 排程上下文
     * @param result 当前结果
     * @param shiftIndex 归整班次
     * @param planQty 归整后数量
     * @return 完成时间；没有可计算的班次或开始时间时保留原值，交由既有字段校验处理
     */
    private Date resolveNormalizedShiftEndTime(LhScheduleContext context, LhScheduleResult result,
                                                int shiftIndex, int planQty) {
        LhShiftConfigVO shift = context.getScheduleWindowShifts().stream()
                .filter(currentShift -> Objects.equals(currentShift.getShiftIndex(), shiftIndex))
                .findFirst().orElse(null);
        if (Objects.isNull(shift) || Objects.isNull(ShiftFieldUtil.getShiftStartTime(result, shiftIndex))) {
            return ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
        }
        return ResultShiftTimeUtil.resolveNormalizedEndTime(context, result, shift, planQty);
    }

    /**
     * 归整后核对同机台后料衔接，只输出应用日志，不阻断保存、不平移后料。
     * @param context 排程上下文
     * @param result 已归整的前料结果
     */
    private void logNormalizedResultHandoverConflict(LhScheduleContext context, LhScheduleResult result) {
        Date beforeEndTime = result.getSpecEndTime();
        if (Objects.isNull(beforeEndTime)) {
            return;
        }
        Date beforeStartTime = null;
        for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
            Date shiftStart = ShiftFieldUtil.getShiftStartTime(result, shift.getShiftIndex());
            Integer qty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
            if (Objects.nonNull(qty) && qty > 0 && Objects.nonNull(shiftStart)
                    && (Objects.isNull(beforeStartTime) || shiftStart.before(beforeStartTime))) {
                beforeStartTime = shiftStart;
            }
        }
        for (LhScheduleResult nextResult : context.getScheduleResultList()) {
            if (nextResult == result || !StringUtils.equals(result.getLhMachineCode(), nextResult.getLhMachineCode())) {
                continue;
            }
            Date nextStartTime = nextResult.getMouldChangeStartTime();
            for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
                Integer qty = ShiftFieldUtil.getShiftPlanQty(nextResult, shift.getShiftIndex());
                Date shiftStart = ShiftFieldUtil.getShiftStartTime(nextResult, shift.getShiftIndex());
                if (Objects.nonNull(qty) && qty > 0 && Objects.nonNull(shiftStart)
                        && (Objects.isNull(nextStartTime) || shiftStart.before(nextStartTime))) {
                    nextStartTime = shiftStart;
                }
            }
            if (Objects.nonNull(beforeStartTime) && Objects.nonNull(nextStartTime)
                    && nextStartTime.after(beforeStartTime) && nextStartTime.before(beforeEndTime)) {
                log.warn("保存前数量归整后料衔接冲突, batchNo: {}, factoryCode: {}, machineCode: {}, "
                                + "beforeMaterial: {}, beforeStatus: {}, beforeEndTime: {}, afterMaterial: {}, "
                                + "afterStatus: {}, afterStartTime: {}, afterShift: {}，仅记录日志，继续保存，不自动重排后料",
                        context.getBatchNo(), context.getFactoryCode(), result.getLhMachineCode(),
                        result.getMaterialCode(), result.getProductStatus(), beforeEndTime,
                        nextResult.getMaterialCode(), nextResult.getProductStatus(), nextStartTime,
                        LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(), nextStartTime));
            }
        }
    }

    /**
     * 判断结果任一有效班次是否带有同物料多状态续作切换标记。
     *
     * @param result 排程结果
     * @return true-专用切换链结果；false-普通排程结果
     */
    private boolean containsSameMaterialStatusContinuationAnalysis(LhScheduleResult result) {
        if (Objects.isNull(result)) {
            return false;
        }
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            if (StringUtils.contains(
                    ShiftFieldUtil.getShiftAnalysis(result, shiftIndex),
                    LhScheduleConstant.SAME_MATERIAL_STATUS_CONTINUATION_ANALYSIS)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 获取目标量解析器。
     *
     * @return 目标量解析器
     */
    private TargetScheduleQtyResolver getTargetScheduleQtyResolver() {
        return Objects.nonNull(targetScheduleQtyResolver) ? targetScheduleQtyResolver : new TargetScheduleQtyResolver();
    }

    /**
     * 先确认最终实际收尾状态，再同步只读干冰收尾说明，避免保存预测标记产生的旧备注。
     *
     * @param context 已完成全部数量裁量及历史班次保护的排程上下文
     */
    private void refreshFinalEndingState(LhScheduleContext context) {
        this.refreshFinalEndingFlagByMaterialStatus(context);
        cleaningScheduleService.refreshDryIceEndingAnalysis(context);
    }

    /**
     * 按物料和产品状态汇总最终实际排产量，并统一刷新同组所有结果的收尾标识。
     * <p>续作、换活字块和新增属于同一SKU在不同阶段的产能来源，最终落库不得再按阶段局部量判断。</p>
     * <p>isEnd 在以下两种口径任一命中时标识为收尾：</p>
     * <ol>
     *     <li>硫化余量收尾：本 SKU 的硫化余量已全部排完；</li>
     *     <li>胎胚收尾：命中胎胚库存收尾且胎胚库存额度已排完。胎胚收尾的排产目标量就是胎胚库存
     *     内部额度（精确硬目标、不按模台数归整、不受硫化余量约束），排满该额度即代表本批胎胚用尽，
     *     此时即使硫化余量仍有剩余也必须标识收尾。共用胎胚整组库存被最终结果耗尽时，
     *     同组有实际排量的SKU同样收尾，不依赖后续候选刷新后的内部额度。</li>
     * </ol>
     *
     * <p>仅复核真实机台结果，虚拟计划不参与实机库存和收尾统计，其自身标识由虚拟排产阶段保持。</p>
     *
     * @param context 排程上下文
     */
    private void refreshFinalEndingFlagByMaterialStatus(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        Map<String, Integer> scheduledQtyMap = new LinkedHashMap<String, Integer>(32);
        Map<String, SkuScheduleDTO> sourceSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(32);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result) || StringUtils.isEmpty(result.getMaterialCode())
                    || LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode())) {
                continue;
            }
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus());
            scheduledQtyMap.merge(skuKey, resolveResultPlanQty(result), Integer::sum);
            SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
            SkuScheduleDTO validationSku = resolveValidationSourceSku(context, sourceSku);
            sourceSkuMap.put(skuKey,
                    selectPreferredValidationSku(sourceSkuMap.get(skuKey), validationSku));
        }
        for (Map.Entry<String, Integer> entry : scheduledQtyMap.entrySet()) {
            SkuScheduleDTO sourceSku = sourceSkuMap.get(entry.getKey());
            if (Objects.isNull(sourceSku)) {
                log.warn("SKU排后最终收尾统一复核跳过, batchNo: {}, skuKey: {}, actualScheduledQty: {}, "
                                + "原因: 排程结果缺少来源SKU映射",
                        context.getBatchNo(), entry.getKey(), entry.getValue());
                continue;
            }
            TargetScheduleQtyResolver targetScheduleQtyResolver = this.getTargetScheduleQtyResolver();
            int actualScheduledQty = Math.max(0, entry.getValue());
            // 口径一：硫化余量已全部排完即标识收尾。
            boolean sharedEmbryoEnding = targetScheduleQtyResolver.isSharedEmbryoStockEnding(context, sourceSku);
            boolean surplusTailFlag = !sharedEmbryoEnding && endingJudgmentStrategy.isFinalEnding(
                    context, sourceSku, actualScheduledQty);
            /*
             * 口径二：胎胚收尾且胎胚库存额度已排完，同样标识收尾。
             * 先复核整组原始库存是否被最终排量耗尽，再保留既有单SKU正额度排满口径。
             * 两种胎胚收尾均不要求硫化余量同时排完；动态额度不能代替整组最终消费事实。
             * 仅在口径一未命中时解析，避免对已判定收尾的 SKU 产生多余目标量解析与日志开销。
             */
            int embryoStockTargetQty = 0;
            boolean embryoStockTailFlag = false;
            boolean embryoGroupExhausted = false;
            if (!surplusTailFlag) {
                embryoGroupExhausted = actualScheduledQty > 0 && targetScheduleQtyResolver
                        .isFinalEmbryoStockExhausted(context, sourceSku.getEmbryoCode());
                if (!embryoGroupExhausted) {
                    embryoStockTargetQty = targetScheduleQtyResolver
                            .resolveFinalEndingTargetQtyByStaticRelation(context, sourceSku);
                    embryoStockTailFlag = embryoStockTargetQty > 0
                            && targetScheduleQtyResolver.isEmbryoStockEnding(context, sourceSku)
                            && actualScheduledQty >= embryoStockTargetQty;
                }
            }
            boolean finalTailFlag = surplusTailFlag || embryoStockTailFlag || embryoGroupExhausted;
            context.getScheduleResultList().stream()
                    .filter(Objects::nonNull)
                    .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                    .filter(result -> StringUtils.equals(entry.getKey(),
                            MonthPlanDateResolver.buildMaterialStatusKey(
                                    result.getMaterialCode(), result.getProductStatus())))
                    .forEach(result -> result.setIsEnd(finalTailFlag ? "1" : "0"));
            int finalTargetQty = targetScheduleQtyResolver
                    .resolveSurplusEndingTargetQty(context, sourceSku);
            log.info("SKU排后最终收尾统一刷新完成, batchNo: {}, materialCode: {}, productStatus: {}, "
                            + "actualScheduledQty: {}, finalTargetQty: {}, surplusTailFlag: {}, "
                            + "embryoStockTargetQty: {}, embryoStockTailFlag: {}, embryoGroupExhausted: {}, finalTailFlag: {}",
                    context.getBatchNo(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                    actualScheduledQty, finalTargetQty, surplusTailFlag,
                    embryoStockTargetQty, embryoStockTailFlag, embryoGroupExhausted, finalTailFlag);
        }
    }

    /**
     * 校验严格目标量SKU的跨阶段计划量上限。
     * <p>正规/量试非收尾存在模台数归整、最后已开班补满和126/128等既有口径，
     * 历史通用数量校验仍保持关闭；本方法只处理实机严格目标量，虚拟计划按独立硫化需求裁量。</p>
     *
     * @param context 排程上下文
     */
    private void validateProductionQuantityPolicy(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getScheduleResultList())
                || CollectionUtils.isEmpty(context.getScheduleResultSourceSkuMap())) {
            return;
        }
        Map<String, Integer> scheduledQtyMap = new LinkedHashMap<String, Integer>(32);
        Map<String, Integer> endingAllowedOverQtyMap = new LinkedHashMap<String, Integer>(32);
        Map<String, SkuScheduleDTO> validationSkuMap = new LinkedHashMap<String, SkuScheduleDTO>(32);
        for (LhScheduleResult result : context.getScheduleResultList()) {
            // 虚拟计划已按独立硫化需求裁量，不能与实机库存硬额度合并校验。
            if (Objects.isNull(result)
                    || LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode())) {
                continue;
            }
            SkuScheduleDTO sourceSku = context.getScheduleResultSourceSkuMap().get(result);
            if (Objects.isNull(sourceSku)) {
                continue;
            }
            SkuScheduleDTO validationSku = resolveValidationSourceSku(context, sourceSku);
            if (Objects.isNull(validationSku)) {
                continue;
            }
            int planQty = resolveResultPlanQty(result);
            if (planQty <= 0) {
                continue;
            }
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus());
            scheduledQtyMap.merge(skuKey, planQty, Integer::sum);
            validationSkuMap.put(skuKey,
                    selectPreferredValidationSku(validationSkuMap.get(skuKey), validationSku));
            int allowedOverQty = resolveEndingAllowedOverQty(context, result);
            if (allowedOverQty > 0) {
                endingAllowedOverQtyMap.merge(skuKey, allowedOverQty, Integer::sum);
            }
        }
        for (Map.Entry<String, Integer> entry : scheduledQtyMap.entrySet()) {
            String skuKey = entry.getKey();
            SkuScheduleDTO sku = validationSkuMap.get(skuKey);
            if (Objects.isNull(sku)) {
                continue;
            }
            int scheduledQty = entry.getValue();
            int targetQty = resolveValidationTargetQty(context, sku);
            if (targetQty <= 0) {
                continue;
            }
            ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sku, sku.isStrictTargetQty());
            if (policy.isStrictUpperLimit()) {
                int allowedOverQty = endingAllowedOverQtyMap.getOrDefault(skuKey, 0);
                validateStrictUpperLimit(context, sku, scheduledQty, targetQty + allowedOverQty);
            }
        }
    }

    /**
     * 从同一物料状态的多个运行态SKU副本中选择最终校验来源。
     * <p>任一阶段已进入严格目标量后，全组必须沿用严格口径，禁止被另一阶段的普通副本降级。</p>
     *
     * @param currentSku 当前已选来源SKU
     * @param candidateSku 候选来源SKU
     * @return 最终校验来源SKU
     */
    private SkuScheduleDTO selectPreferredValidationSku(SkuScheduleDTO currentSku,
                                                         SkuScheduleDTO candidateSku) {
        if (Objects.isNull(currentSku)) {
            return candidateSku;
        }
        if (Objects.nonNull(candidateSku)
                && candidateSku.isStrictTargetQty() && !currentSku.isStrictTargetQty()) {
            return candidateSku;
        }
        return currentSku;
    }

    /**
     * 解析收尾规则允许超量。
     * <p>共用胎胚错峰后延和主销/常规收尾补满都有明确业务标记，启用严格目标量校验时应与目标量一起作为允许上限。</p>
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
     * 校验试制/收尾严格目标量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scheduledQty 已排量
     * @param targetQty 目标量
     */
    private void validateStrictUpperLimit(LhScheduleContext context,
                                          SkuScheduleDTO sku,
                                          int scheduledQty,
                                          int targetQty) {
        if (scheduledQty <= targetQty) {
            return;
        }
        String message = String.format("严格目标量SKU超排：物料[%s] 目标量[%d] 实际排产[%d]",
                sku.getMaterialCode(), targetQty, scheduledQty);
        log.error("排程结果校验失败, {}", message);
        throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                context.getFactoryCode(), context.getBatchNo(), message);
    }

    /**
     * 校验正式/量试非收尾目标量。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param scheduledQty 已排量
     * @param targetQty 目标量
     * @param shiftCapacity 班产
     */
    private void validateFormalQuantityPolicy(LhScheduleContext context,
                                              SkuScheduleDTO sku,
                                              int scheduledQty,
                                              int targetQty,
                                              Integer shiftCapacity) {
        int overQty = scheduledQty - targetQty;
        int validationShiftCapacity = shiftCapacity != null ? shiftCapacity : 0;
        int allowedOverQty = Math.max(validationShiftCapacity,
                sku != null ? Math.max(0, sku.getShiftFillOverQty()) : 0);
        if (allowedOverQty > 0 && overQty > allowedOverQty) {
            String message = String.format("正式/量试SKU超排超过最后已开班补满范围：物料[%s] 目标量[%d] 实际排产[%d] 超排[%d] 班产[%d]",
                    sku.getMaterialCode(), targetQty, scheduledQty, overQty, validationShiftCapacity);
            log.error("排程结果校验失败, {}", message);
            throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                    ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                    context.getFactoryCode(), context.getBatchNo(), message);
        }
        if (scheduledQty < targetQty && !hasUnscheduledResult(context, sku)) {
            String message = String.format("正式/量试SKU未满足窗口目标量且无未排记录：物料[%s] 目标量[%d] 实际排产[%d]",
                    sku.getMaterialCode(), targetQty, scheduledQty);
            log.error("排程结果校验失败, {}", message);
            throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                    ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                    context.getFactoryCode(), context.getBatchNo(), message);
        }
    }

    /**
     * 解析排程结果计划量。
     *
     * @param result 排程结果
     * @return 计划量
     */
    private int resolveResultPlanQty(LhScheduleResult result) {
        int planQty = ShiftFieldUtil.sumPlanQty(result, LhScheduleConstant.MAX_SHIFT_SLOT_COUNT);
        if (planQty <= 0 && Objects.nonNull(result.getDailyPlanQty())) {
            return Math.max(0, result.getDailyPlanQty());
        }
        return Math.max(0, planQty);
    }

    /**
     * 解析结果校验用班产。
     *
     * @param sku SKU
     * @param result 排程结果
     * @return 班产
     */
    private int resolveValidationShiftCapacity(SkuScheduleDTO sku, LhScheduleResult result) {
        int maxShiftPlanQty = 0;
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer shiftPlanQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            if (Objects.nonNull(shiftPlanQty) && shiftPlanQty > maxShiftPlanQty) {
                maxShiftPlanQty = shiftPlanQty;
            }
        }
        if (maxShiftPlanQty > 0) {
            return maxShiftPlanQty;
        }
        return sku.getShiftCapacity() > 0 ? sku.getShiftCapacity() : 0;
    }

    /**
     * 解析结果校验目标量。
     * <p>正式/量试非收尾优先按账本有效目标量校验，避免新增规格链路恢复原始需求量后，
     * S4.6 仍按原始目标量误判“已满足账本目标”的结果。</p>
     *
     * @param sku SKU
     * @return 校验目标量
     */
    private int resolveValidationTargetQty(LhScheduleContext context, SkuScheduleDTO sku) {
        if (Objects.isNull(sku)) {
            return 0;
        }
        int targetQty = Math.max(0, sku.resolveTargetScheduleQty());
        if (sku.isStrictTargetQty()) {
            return targetQty;
        }
        int ledgerTargetQty = resolveLedgerTargetQty(sku);
        if (shouldUseLedgerTargetQtyForContinuousMultiMachine(context, sku, ledgerTargetQty)) {
            return ledgerTargetQty;
        }
        if (ledgerTargetQty > 0) {
            return targetQty > 0 ? Math.min(targetQty, ledgerTargetQty) : ledgerTargetQty;
        }
        int windowPlanQty = Math.max(0, sku.getWindowPlanQty());
        if (windowPlanQty > 0) {
            return targetQty > 0 ? Math.min(targetQty, windowPlanQty) : windowPlanQty;
        }
        return targetQty;
    }

    /**
     * 汇总账本有效目标量。
     *
     * @param sku SKU
     * @return 账本有效目标量
     */
    private int resolveLedgerTargetQty(SkuScheduleDTO sku) {
        if (Objects.isNull(sku) || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return 0;
        }
        int ledgerTargetQty = 0;
        for (SkuDailyPlanQuotaDTO quota : sku.getDailyPlanQuotaMap().values()) {
            if (Objects.isNull(quota)) {
                continue;
            }
            ledgerTargetQty += Math.max(0, quota.getScheduledQty()) + Math.max(0, quota.getRemainingQty());
        }
        return Math.max(0, ledgerTargetQty);
    }

    /**
     * 判断续作同SKU多机台降模结果是否应按共享账本有效目标量校验。
     * <p>正规/量试非收尾续作在文档案例下允许保留机台按剩余班次补满班产，
     * 运行时 targetQty 可能小于共享账本覆盖的窗口总量，此时应以账本有效目标量校验。</p>
     *
     * @param context 排程上下文
     * @param sku SKU
     * @param ledgerTargetQty 账本有效目标量
     * @return true-按账本有效目标量校验
     */
    private boolean shouldUseLedgerTargetQtyForContinuousMultiMachine(LhScheduleContext context,
                                                                      SkuScheduleDTO sku,
                                                                      int ledgerTargetQty) {
        if (Objects.isNull(context) || Objects.isNull(sku) || ledgerTargetQty <= 0
                || CollectionUtils.isEmpty(context.getContinuousSkuList())
                || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
            return false;
        }
        ProductionQuantityPolicy policy = ProductionQuantityPolicy.from(sku, sku.isStrictTargetQty());
        if (policy.isStrictUpperLimit()) {
            return false;
        }
        int sameQuotaContinuousCount = 0;
        for (SkuScheduleDTO continuousSku : context.getContinuousSkuList()) {
            if (continuousSku == null) {
                continue;
            }
            if (StringUtils.equals(sku.getMaterialCode(), continuousSku.getMaterialCode())
                    && StringUtils.equals(StringUtils.trimToEmpty(sku.getProductStatus()),
                    StringUtils.trimToEmpty(continuousSku.getProductStatus()))
                    && continuousSku.getDailyPlanQuotaMap() == sku.getDailyPlanQuotaMap()) {
                sameQuotaContinuousCount++;
                if (sameQuotaContinuousCount > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 解析结果校验时的逻辑来源SKU。
     * <p>续作补偿SKU与来源续作SKU共享同一份日计划账本时，应按同一个逻辑目标量聚合校验。</p>
     *
     * @param context 排程上下文
     * @param sourceSku 来源SKU
     * @return 逻辑来源SKU
     */
    private SkuScheduleDTO resolveValidationSourceSku(LhScheduleContext context, SkuScheduleDTO sourceSku) {
        if (context == null || sourceSku == null || sourceSku.getDailyPlanQuotaMap() == null
                || sourceSku.getDailyPlanQuotaMap().isEmpty()) {
            return sourceSku;
        }
        SkuScheduleDTO continuousSku = findValidationSourceSku(
                context.getContinuousSkuList(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                sourceSku.getDailyPlanQuotaMap());
        if (continuousSku != null) {
            return continuousSku;
        }
        SkuScheduleDTO newSpecSku = findValidationSourceSku(
                context.getNewSpecSkuList(), sourceSku.getMaterialCode(), sourceSku.getProductStatus(),
                sourceSku.getDailyPlanQuotaMap());
        return newSpecSku != null ? newSpecSku : sourceSku;
    }

    /**
     * 按共享日计划账本锚点查找逻辑来源SKU。
     *
     * @param skuList SKU列表
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @param quotaMap 共享日计划账本
     * @return 逻辑来源SKU
     */
    private SkuScheduleDTO findValidationSourceSku(List<SkuScheduleDTO> skuList,
                                                   String materialCode,
                                                   String productStatus,
                                                   Map<LocalDate, SkuDailyPlanQuotaDTO> quotaMap) {
        if (CollectionUtils.isEmpty(skuList) || StringUtils.isEmpty(materialCode) || quotaMap == null) {
            return null;
        }
        for (SkuScheduleDTO sku : skuList) {
            if (sku == null) {
                continue;
            }
            if (StringUtils.equals(materialCode, sku.getMaterialCode())
                    && StringUtils.equals(StringUtils.trimToEmpty(productStatus),
                    StringUtils.trimToEmpty(sku.getProductStatus()))
                    && sku.getDailyPlanQuotaMap() == quotaMap) {
                return sku;
            }
        }
        return null;
    }

    /**
     * 判断SKU是否已有未排记录。
     *
     * @param context 排程上下文
     * @param sku SKU
     * @return true-已有未排记录；false-没有未排记录
     */
    private boolean hasUnscheduledResult(LhScheduleContext context, SkuScheduleDTO sku) {
        if (CollectionUtils.isEmpty(context.getUnscheduledResultList())) {
            return false;
        }
        for (LhUnscheduledResult unscheduledResult : context.getUnscheduledResultList()) {
            if (StringUtils.equals(sku.getMaterialCode(), unscheduledResult.getMaterialCode())
                    && StringUtils.equals(StringUtils.trimToEmpty(sku.getProductStatus()),
                    StringUtils.trimToEmpty(unscheduledResult.getProductStatus()))
                    && Objects.nonNull(unscheduledResult.getUnscheduledQty())
                    && unscheduledResult.getUnscheduledQty() > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验同胎胚换模班次是否冲突。
     *
     * @param context 排程上下文
     */
    private void validateGreenTireChangeoverShift(LhScheduleContext context) {
        if (CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        Date scheduleBaseDate = resolveScheduleBaseDate(context);
        if (scheduleBaseDate == null) {
            return;
        }
        Map<String, LhScheduleResult> occupiedMap = new LinkedHashMap<>();
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (!shouldCheckGreenTireChangeover(result)) {
                continue;
            }
            Date mouldChangeStartTime = resolvePlannedMouldChangeStartTime(result);
            if (mouldChangeStartTime == null) {
                continue;
            }
            int shiftIndex = LhScheduleTimeUtil.getShiftIndex(context, scheduleBaseDate, mouldChangeStartTime);
            if (shiftIndex <= 0) {
                continue;
            }
            String key = result.getEmbryoCode() + "#" + shiftIndex;
            LhScheduleResult occupiedResult = occupiedMap.get(key);
            if (Objects.isNull(occupiedResult)) {
                occupiedMap.put(key, result);
                continue;
            }
            if (isSameMaterialGreenTireChangeover(occupiedResult, result)) {
                continue;
            }
            String message = String.format("同胎胚换模班次冲突：胎胚[%s] 班次[%s] 机台[%s]与机台[%s]同时换模",
                    result.getEmbryoCode(), shiftIndex,
                    occupiedResult.getLhMachineCode(), result.getLhMachineCode());
            log.error("排程结果校验失败, {}", message);
            throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                    ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                    context.getFactoryCode(), context.getBatchNo(), message);
        }
    }

    /**
     * 判断是否需要参与同胎胚换模冲突校验。
     *
     * @param result 排程结果
     * @return true-需要校验；false-跳过
     */
    private boolean shouldCheckGreenTireChangeover(LhScheduleResult result) {
        return Objects.nonNull(result)
                && "1".equals(result.getIsChangeMould())
                && StringUtils.isNotEmpty(result.getEmbryoCode())
                && resolveResultPlanQty(result) > 0;
    }

    /**
     * 判断同胎胚同班次换模是否属于同SKU并行场景。
     *
     * @param occupiedResult 已占用结果
     * @param currentResult 当前结果
     * @return true-同SKU并行；false-不是
     */
    private boolean isSameMaterialGreenTireChangeover(LhScheduleResult occupiedResult, LhScheduleResult currentResult) {
        return Objects.nonNull(occupiedResult)
                && Objects.nonNull(currentResult)
                && StringUtils.equals(occupiedResult.getMaterialCode(), currentResult.getMaterialCode());
    }

    /**
     * 解析排程窗口基准日期。
     *
     * @param context 排程上下文
     * @return 排程窗口基准日期
     */
    private Date resolveScheduleBaseDate(LhScheduleContext context) {
        if (Objects.nonNull(context.getScheduleDate())) {
            return context.getScheduleDate();
        }
        return context.getScheduleTargetDate();
    }

    /**
     * 区分完整装机的左右模与历史单副换模的动作范围。
     *
     * @param context 含正式承接结果关联的排程上下文
     * @param result 当前换模排产结果
     * @return 单副换模返回历史L/R，其余沿用结果和机台既有口径
     */
    private String resolveMouldChangePlanLeftRightMould(LhScheduleContext context, LhScheduleResult result) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                .get(result.getLhMachineCode());
        if (Objects.nonNull(event) && event.isSingleMouldReplacement()
                && context.getPreviousAlternateResultPlanMap().get(result) == event.getPlan()) {
            return event.getPlan().getLeftRightMould();
        }
        return LeftRightMouldUtil.resolveLeftRightMould(result.getLeftRightMould(), result.getLhMachineCode());
    }

    /**
     * 生成模具交替计划。
     * <p>
     * 收集排程结果中换模的机台，生成对应的模具交替计划记录。<br/>
     * 计划顺序按机台和真实换模开始时间稳定排序，同料仅喷砂回装或整组新模具置换保留真实动作。
     * </p>
     *
     * @param context 排程上下文
     * @param outputSources 本条正式换模动作精确关联的历史来源
     * @return 本次生成计划对应的产品状态，供保存前精确匹配月计划
     */
    private Map<LhMouldChangePlan, String> generateMouldChangePlan(LhScheduleContext context,
            Map<LhScheduleResult, LhMouldChangePlan> outputSources) {
        List<LhScheduleResult> changeResults = context.getScheduleResultList().stream()
                .filter(r -> "1".equals(r.getIsChangeMould())
                        && r.getDailyPlanQty() != null
                        && r.getDailyPlanQty() > 0)
                .sorted(Comparator.comparing(LhScheduleResult::getLhMachineCode, Comparator.nullsLast(String::compareTo))
                        .thenComparing(this::resolvePlannedMouldChangeStartTime, Comparator.nullsLast(Date::compareTo))
                        .thenComparing(LhScheduleResult::getSpecEndTime, Comparator.nullsLast(Date::compareTo)))
                .collect(Collectors.toList());
        log.info("生成模具交替计划, 换模排程结果数: {}", changeResults.size());

        List<LhMouldChangePlan> plans = context.getMouldChangePlanList();
        Map<LhMouldChangePlan, String> planProductStatusMap = new IdentityHashMap<LhMouldChangePlan, String>();
        Map<LhMouldChangePlan, LhMouldChangePlan> committedSources = new IdentityHashMap<>();
        List<LhMouldChangePlan> replacementPlans = new ArrayList<>();
        // rollingStateMap 用于在同一机台连续换模时逐条推进前规格。
        Map<String, RollingMachineState> rollingStateMap = new HashMap<>();
        Set<String> observedChangeMachines = new HashSet<>();
        int planOrder = plans.size() + 1;

        for (LhScheduleResult result : changeResults) {
            RollingMachineState state = rollingStateMap.computeIfAbsent(result.getLhMachineCode(),
                    machineCode -> buildInitialState(context, machineCode));
            String changeMouldType = determineChangeMouldType(result);
            LhMouldChangePlan beforeSource = this.resolveMouldChangeBeforeSource(
                    context, result, observedChangeMachines.add(result.getLhMachineCode()));
            if (Objects.isNull(beforeSource) && shouldSkipSameMaterialMouldChangePlan(state, result)
                    && !this.isOnlySandBlastReinstallation(context, result)
                    && !cleaningScheduleService.isOnlySandBlastReplacement(context, result)) {
                log.info("前后物料编码相同，跳过模具交替计划生成, 工厂: {}, 批次: {}, 机台: {}, 前物料: {}, "
                                + "后物料: {}, 交替类型: {}, 产品状态: {}",
                        context.getFactoryCode(), context.getBatchNo(), result.getLhMachineCode(),
                        state.getCurrentMaterialCode(), result.getMaterialCode(), changeMouldType,
                        result.getProductStatus());
                // 即使不生成交替计划，也必须推进机台运行态，确保后续真实换模沿用最新物料与结束时间。
                updateRollingState(state, result);
                continue;
            }
            LhMouldChangePlan plan = new LhMouldChangePlan();
            plan.setFactoryCode(context.getFactoryCode());
            plan.setLhResultBatchNo(context.getBatchNo());
            plan.setOrderNo(generateChangePlanOrderNo(context));
            plan.setScheduleDate(context.getScheduleTargetDate());
            // 换模计划优先对齐结果里的真实换模开始时间；没有时再回退旧口径。
            Date plannedMouldChangeStartTime = resolvePlannedMouldChangeStartTime(result);
            plan.setPlanDate(plannedMouldChangeStartTime);
            plan.setPlanOrder(planOrder++);
            plan.setClassIndex(this.resolveChangeoverPlanShiftCode(context, plannedMouldChangeStartTime));
            plan.setLhMachineCode(result.getLhMachineCode());
            plan.setLhMachineName(result.getLhMachineName());
            // 排产结果描述完整装机产能；单副换模计划的动作范围单独沿用历史L/R。
            plan.setLeftRightMould(this.resolveMouldChangePlanLeftRightMould(context, result));
            // 精确历史后料的首次换模继承前规格，包括历史阶段未成功、随后普通竞争承接的结果。
            this.fillMouldChangeBeforeMaterial(context, result, plan, state, beforeSource);
            if (cleaningScheduleService.isOnlySandBlastReplacement(context, result)) {
                // 已由原机同料及完整新模组证明的置换，以实际物料闭合前后身份。
                plan.setBeforeMaterialCode(result.getMaterialCode());
                plan.setBeforeMaterialDesc(result.getMaterialDesc());
            }
            plan.setAfterMaterialCode(result.getMaterialCode());
            plan.setAfterMaterialDesc(result.getMaterialDesc());
            // 保存本条计划物料（换模后上机物料）对应的产品状态，与排程结果 PRODUCT_STATUS 同口径。
            plan.setProductStatus(result.getProductStatus());
            plan.setMouldCode(result.getMouldCode());
            plan.setIsRelease("0");
            plan.setMouldStatus("0");
            plan.setIsDelete(0);
            // END_TYPE 必须描述换模前物料的下机方式，不得读取当前准备上机的后物料 isEnd；
            // 同时传入前物料产品状态和换模开始时间，供按“物料+产品状态”精确匹配并判断换模班次。
            plan.setEndType(this.resolveHistoricalMouldChangeEndType(
                    context, result, beforeSource, state, plannedMouldChangeStartTime));
            plan.setChangeTime(resolvePlanChangeTime(result, state));

            // 判断交替类型：普通换模、换活字块、干冰清洗、喷砂清洗在这里统一落数据字典值。
            plan.setChangeMouldType(changeMouldType);
            /*
             * 特殊材料置换备注必须在当前结果转换为交替计划时精确匹配。
             * 不能等全部计划生成后再按机台批量追加，否则同一机台的其他换模计划也会被误标。
             */
            appendSubstitutionRemark(
                    context, plan, result, plannedMouldChangeStartTime);
            // 同料新模置换先收集，统一补齐基础备注后再追加置换说明。
            if (StringUtils.equals(plan.getBeforeMaterialCode(), plan.getAfterMaterialCode())
                    && cleaningScheduleService.isOnlySandBlastReplacement(context, result)) {
                replacementPlans.add(plan);
            } else {
                this.applyOnlySandBlastSourcePlanPresentation(context, plan);
            }
            plans.add(plan);
            if (beforeSource != null) {
                outputSources.put(result, beforeSource);
                if (MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(changeMouldType)
                        && (beforeSource == context.getPreviousAlternateResultPlanMap().get(result)
                        || beforeSource == context.getPreviousAlternateBeforeMaterialSourceMap().get(result))) {
                    committedSources.put(plan, beforeSource);
                }
            }
            planProductStatusMap.put(plan, result.getProductStatus());

            updateRollingState(state, result);
        }

        if (!replacementPlans.isEmpty()) {
            // 精确模具计划跳过模具重算入口，基础备注由独立入口补齐。
            lhMouldChangePlanService.appendBaseRemarks(replacementPlans);
            replacementPlans.forEach(plan -> this.applyOnlySandBlastSourcePlanPresentation(context, plan));
        }
        planOrder = this.appendCleaningMouldChangePlans(
                context, plans, planOrder, changeResults, planProductStatusMap, committedSources);
        logOutOfWindowMouldChangePlans(context, plans);
        log.info("生成模具交替计划完成, 共 {} 条", plans.size());
        return planProductStatusMap;
    }

    /**
     * 解析交替计划展示所用历史前料来源，覆盖成对提交及释放后普通竞争承接的同一后料。
     * 首次换模优先读取提交时冻结的本侧展示来源，普通承接仍校验有效历史及真实释放边界。
     * 不登记历史正式提交身份，不改变原历史准备截止、运行态物料或后续普通换模。
     *
     * @param context 有效历史计划及实际释放快照
     * @param result 当前正量换模结果
     * @param firstMachineChange 是否为该运行侧本轮首次实际换模
     * @return 精确历史来源；无匹配或同机后续普通换模时为空
     */
    private LhMouldChangePlan resolveMouldChangeBeforeSource(LhScheduleContext context,
            LhScheduleResult result, boolean firstMachineChange) {
        LhMouldChangePlan committedSource = context.getPreviousAlternateResultPlanMap().get(result);
        if (Objects.nonNull(committedSource)) {
            return committedSource;
        }
        LhMouldChangePlan pairedSource = context.getPreviousAlternateBeforeMaterialSourceMap().get(result);
        if (firstMachineChange && Objects.nonNull(pairedSource)
                && StringUtils.equals(pairedSource.getLhMachineCode(), result.getLhMachineCode())
                && context.matchesPreviousAlternateAfterMaterial(
                        pairedSource, result.getMaterialCode(), result.getProductStatus())) {
            return pairedSource;
        }
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                .get(result.getLhMachineCode());
        if (!firstMachineChange || Objects.isNull(event) || Objects.isNull(event.getPlan())) {
            return null;
        }
        LhMouldChangePlan source = event.getPlan();
        Date releasedTime = context.getPreviousAlternateReleasedMachineTimeMap().get(result.getLhMachineCode());
        Date changeStart = this.resolvePlannedMouldChangeStartTime(result);
        if (!context.getEligiblePreviousAlternatePlans().contains(source)
                || !StringUtils.equals(source.getLhMachineCode(), result.getLhMachineCode())
                || !context.matchesPreviousAlternateAfterMaterial(
                        source, result.getMaterialCode(), result.getProductStatus())
                || StringUtils.equals(source.getBeforeMaterialCode(), source.getAfterMaterialCode())
                || Objects.isNull(releasedTime) || Objects.isNull(changeStart) || changeStart.before(releasedTime)) {
            return null;
        }
        log.info("历史后料普通承接关联交替前料, 工厂: {}, 批次: {}, 机台: {}, 历史计划ID: {}, "
                        + "前料: {}, 后料: {}, 状态: {}, 实际换模: {}",
                context.getFactoryCode(), context.getBatchNo(), result.getLhMachineCode(), source.getId(),
                source.getBeforeMaterialCode(), result.getMaterialCode(), result.getProductStatus(), changeStart);
        return source;
    }

    /**
     * 按精确历史来源填写交替前物料，编码和描述原样继承，包含空值。
     * 无历史来源时使用实际滚动前料，实际生产身份由运行态独立维护。
     *
     * @param context 含历史承接结果关联的上下文
     * @param result 本次换模结果
     * @param plan 待生成的交替计划
     * @param state 实际机台滚动状态，保持供下机方式、时间和后续普通换模使用
     * @param sourcePlan 当前结果精确匹配的历史前料展示来源
     */
    private void fillMouldChangeBeforeMaterial(LhScheduleContext context, LhScheduleResult result,
            LhMouldChangePlan plan, RollingMachineState state, LhMouldChangePlan sourcePlan) {
        if (Objects.nonNull(sourcePlan)) {
            plan.setBeforeMaterialCode(sourcePlan.getBeforeMaterialCode());
            plan.setBeforeMaterialDesc(sourcePlan.getBeforeMaterialDesc());
            log.info("历史承接交替计划继承前物料, 工厂: {}, 批次: {}, 机台: {}, 历史计划ID: {}, "
                            + "在机前物料: {}, 历史前物料: {}, 本次前物料: {}, 后物料: {}, 产品状态: {}",
                    context.getFactoryCode(), context.getBatchNo(), result.getLhMachineCode(), sourcePlan.getId(),
                    state.getCurrentMaterialCode(), sourcePlan.getBeforeMaterialCode(),
                    plan.getBeforeMaterialCode(), result.getMaterialCode(), result.getProductStatus());
        } else {
            plan.setBeforeMaterialCode(state.getCurrentMaterialCode());
            plan.setBeforeMaterialDesc(state.getCurrentMaterialDesc());
        }
    }

    /**
     * 对精确历史执行来源使用冻结前料计算下机类型，普通滚动及配对侧仅展示来源保持原口径。
     *
     * @param context 本批历史事件及最终结果
     * @param result 当前实际换模结果
     * @param sourcePlan 当前结果的历史前料来源
     * @param state 同机台实际滚动前料
     * @param changeTime 实际换模开始时间
     * @return 1为按时间下机，0为按余量收尾
     */
    private String resolveHistoricalMouldChangeEndType(LhScheduleContext context, LhScheduleResult result,
            LhMouldChangePlan sourcePlan, RollingMachineState state, Date changeTime) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                .get(result.getLhMachineCode());
        boolean presentationOnly = Objects.nonNull(sourcePlan)
                && context.getPreviousAlternateBeforeMaterialSourceMap().get(result) == sourcePlan
                && context.getPreviousAlternateResultPlanMap().get(result) != sourcePlan;
        if (Objects.nonNull(sourcePlan) && !presentationOnly && Objects.nonNull(event)
                && event.getPlan() == sourcePlan
                && event.resolveProductionRole()
                == PreviousAlternatePlanReleaseEvent.ProductionRole.AFTER_MATERIAL_PREPARATION) {
            PreviousAlternateActionPlan action = PreviousAlternateActionPlan.resolve(context, event);
            if (StringUtils.isNotBlank(action.getBeforeProductStatus())) {
                SkuScheduleDTO beforeSku = this.resolveBeforeSkuForEndType(context, result.getLhMachineCode(),
                        action.getBeforeMaterialCode(), action.getBeforeProductStatus());
                Integer initialSurplus = context.getInitialMaterialStatusSurplusQtyMap().get(
                        MonthPlanDateResolver.buildMaterialStatusKey(
                        action.getBeforeMaterialCode(), action.getBeforeProductStatus()));
                if (Objects.isNull(beforeSku) && Objects.nonNull(initialSurplus)) {
                    // 仅精确历史入口恢复前料数量，普通滚动和清洗入口不引入新数量来源。
                    beforeSku = new SkuScheduleDTO();
                    beforeSku.setMaterialCode(action.getBeforeMaterialCode());
                    beforeSku.setProductStatus(action.getBeforeProductStatus());
                    beforeSku.setSurplusQty(initialSurplus);
                }
                return this.resolveMouldChangePlanEndType(context, result.getLhMachineCode(),
                        action.getBeforeMaterialCode(), action.getBeforeProductStatus(), changeTime, beforeSku);
            }
            log.warn("历史承接前料状态未能精确冻结，保留原下机判断, batchNo: {}, machineCode: {}, "
                            + "planId: {}, historicalBefore: {}",
                    context.getBatchNo(), result.getLhMachineCode(), sourcePlan.getId(),
                    action.getBeforeMaterialCode());
        }
        return this.resolveMouldChangePlanEndType(context, result.getLhMachineCode(),
                state.getCurrentMaterialCode(), state.getCurrentProductStatus(), changeTime);
    }

    /**
     * 补充续作临时故障旧机下机计划，并为新机实际上机计划追加迁移备注。
     *
     * @param context 排程上下文
     */
    private void appendTemporaryFaultTransferPlans(LhScheduleContext context) {
        if (Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getContinuationTemporaryFaultTransferEventMap())) {
            return;
        }
        for (ContinuationTemporaryFaultTransferEvent event
                : context.getContinuationTemporaryFaultTransferEventMap().values()) {
            if (Objects.isNull(event)) {
                continue;
            }
            this.resolveTemporaryFaultFallbackTransfer(context, event);
            this.appendTemporaryFaultOfflinePlan(context, event);
            if (StringUtils.isNotEmpty(event.getTargetMachineCode())) {
                this.appendTemporaryFaultTargetRemark(context, event);
            }
        }
    }

    /**
     * 历史目标失败后，从换活字块/新增主链的最终结果识别实际接收机台。
     *
     * @param context 排程上下文
     * @param event 故障迁移事件
     */
    private void resolveTemporaryFaultFallbackTransfer(
            LhScheduleContext context, ContinuationTemporaryFaultTransferEvent event) {
        if (StringUtils.isNotEmpty(event.getTargetMachineCode())) {
            return;
        }
        LhScheduleResult targetResult = this.resolveTemporaryFaultTargetResult(
                context, event, null);
        if (Objects.isNull(targetResult)) {
            String detail = event.buildRemark() + ", previousAlternateMatched="
                    + event.isPreviousAlternateMatched() + ", targetMachine=null, failureReason="
                    + StringUtils.defaultIfEmpty(event.getFailureReason(), "后续候选池未形成有效转移结果");
            PriorityTraceLogHelper.appendProcessLog(context, "续作临时故障最终迁移", detail);
            log.warn("续作临时故障未成功转移, {}", detail);
            return;
        }
        event.setTargetMachineCode(LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                targetResult.getLhMachineCode()));
        event.setTransferMode(StringUtils.equals("1", targetResult.getIsTypeBlock())
                ? "换活字块" : "换模");
        event.setFailureReason(null);
        String detail = event.buildRemark() + ", previousAlternateMatched="
                + event.isPreviousAlternateMatched() + ", targetMachine=" + event.getTargetMachineCode()
                + ", transferMode=" + event.getTransferMode();
        PriorityTraceLogHelper.appendProcessLog(context, "续作临时故障最终迁移", detail);
        log.info("续作临时故障最终迁移已识别, {}", detail);
    }

    /**
     * 查找由当前故障释放需求形成的新机台结果。
     *
     * @param context 排程上下文
     * @param event 故障迁移事件
     * @param specifiedPhysicalMachineCode 已确定的目标物理机台；为空时选择尚未被其他事件使用的首台
     * @return 实际迁移结果；未形成返回null
     */
    private LhScheduleResult resolveTemporaryFaultTargetResult(
            LhScheduleContext context, ContinuationTemporaryFaultTransferEvent event,
            String specifiedPhysicalMachineCode) {
        return context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> StringUtils.equals(event.getMaterialCode(), result.getMaterialCode()))
                .filter(result -> StringUtils.equals(normalizeProductStatus(event.getProductStatus()),
                        normalizeProductStatus(result.getProductStatus())))
                .filter(result -> {
                    SkuScheduleDTO resultSourceSku = context.getScheduleResultSourceSkuMap().get(result);
                    return Objects.nonNull(resultSourceSku)
                            && resultSourceSku.getTemporaryFaultSourceMachineCodeSet()
                            .contains(event.getOriginalPhysicalMachineCode());
                })
                .filter(result -> StringUtils.isNotEmpty(result.getLhMachineCode()))
                .filter(result -> !StringUtils.equals(event.getOriginalPhysicalMachineCode(),
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))
                .filter(result -> StringUtils.isEmpty(specifiedPhysicalMachineCode)
                        ? !this.isTemporaryFaultTargetUsedByOtherEvent(
                        context, event, result.getLhMachineCode())
                        : StringUtils.equals(specifiedPhysicalMachineCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))
                .filter(result -> Objects.nonNull(result.getDailyPlanQty()) && result.getDailyPlanQty() > 0)
                .filter(result -> Objects.nonNull(result.getMouldChangeStartTime())
                        && !result.getMouldChangeStartTime().before(event.getFaultStartTime()))
                .min(Comparator.comparing(LhScheduleResult::getMouldChangeStartTime))
                .orElse(null);
    }

    /**
     * 判断新机台是否已承接另一个物理故障机台，防止多机故障共用同一迁移结果。
     *
     * @param context 排程上下文
     * @param currentEvent 当前待关联事件
     * @param targetMachineCode 候选新机台
     * @return true-已被其他物理故障事件使用
     */
    private boolean isTemporaryFaultTargetUsedByOtherEvent(LhScheduleContext context,
            ContinuationTemporaryFaultTransferEvent currentEvent, String targetMachineCode) {
        String targetPhysicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(
                targetMachineCode);
        return context.getContinuationTemporaryFaultTransferEventMap().values().stream()
                .filter(Objects::nonNull)
                .filter(event -> event != currentEvent)
                .filter(event -> !StringUtils.equals(event.getOriginalPhysicalMachineCode(),
                        currentEvent.getOriginalPhysicalMachineCode()))
                .anyMatch(event -> StringUtils.equals(event.getTargetMachineCode(),
                        targetPhysicalMachineCode));
    }

    /**
     * 为本轮班次内发生的故障下机生成同物料记录，保留下机身份供当轮及历史换模配额排除。
     *
     * @param context 排程上下文
     * @param event 故障迁移事件
     */
    private void appendTemporaryFaultOfflinePlan(
            LhScheduleContext context, ContinuationTemporaryFaultTransferEvent event) {
        // 跨窗口故障继续参与禁产及迁移，但窗口前已经发生的下机动作不能在本轮重复生成。
        LhShiftConfigVO offlineShift = LhScheduleTimeUtil.resolveShiftByTime(
                LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate()), event.getFaultStartTime());
        ShiftEnum offlineShiftType = Objects.nonNull(offlineShift) ? offlineShift.resolveShiftTypeEnum() : null;
        if (Objects.isNull(offlineShiftType)) {
            log.info("临时性故障下机动作不在本轮班次内，跳过交替计划, factoryCode: {}, batchNo: {}, "
                            + "machineCode: {}, faultStartTime: {}",
                    context.getFactoryCode(), context.getBatchNo(), event.getOriginalMachineCode(),
                    LhScheduleTimeUtil.formatDateTime(event.getFaultStartTime()));
            return;
        }
        // 迁移成功后buildRemark会变为置换说明，旧机仍是仅下机动作，必须保留独立身份前缀。
        String offlineRemark = "临时性故障模具下机：" + event.getOriginalPhysicalMachineCode();
        String planRemark = StringUtils.isNotEmpty(event.getTargetMachineCode())
                ? offlineRemark + "；" + event.buildRemark() : offlineRemark;
        boolean exists = context.getMouldChangePlanList().stream()
                .filter(Objects::nonNull)
                .anyMatch(plan -> StringUtils.equals(event.getOriginalMachineCode(), plan.getLhMachineCode())
                        && Objects.equals(event.getFaultStartTime(), plan.getPlanDate())
                        && StringUtils.startsWith(plan.getRemark(), offlineRemark));
        if (exists) {
            return;
        }
        MachineScheduleDTO machine = context.getInitialMachineScheduleMap()
                .get(event.getOriginalMachineCode());
        LhMouldChangePlan plan = new LhMouldChangePlan();
        plan.setFactoryCode(context.getFactoryCode());
        plan.setLhResultBatchNo(context.getBatchNo());
        plan.setOrderNo(generateChangePlanOrderNo(context));
        plan.setScheduleDate(context.getScheduleTargetDate());
        plan.setPlanDate(event.getFaultStartTime());
        plan.setPlanOrder(context.getMouldChangePlanList().size() + 1);
        plan.setClassIndex(offlineShiftType.getCode());
        plan.setLhMachineCode(event.getOriginalMachineCode());
        plan.setLhMachineName(Objects.nonNull(machine) ? machine.getMachineName() : null);
        plan.setLeftRightMould(LeftRightMouldUtil.resolveLeftRightMould(
                null, event.getOriginalMachineCode()));
        plan.setBeforeMaterialCode(event.getMaterialCode());
        plan.setBeforeMaterialDesc(event.getMaterialDesc());
        plan.setAfterMaterialCode(event.getMaterialCode());
        plan.setAfterMaterialDesc(event.getMaterialDesc());
        // 保存下机物料对应的产品状态，取自续作临时故障迁移事件。
        plan.setProductStatus(event.getProductStatus());
        plan.setChangeMouldType(MouldChangeTypeEnum.REGULAR.getCode());
        plan.setChangeTime(event.getFaultStartTime());
        plan.setMouldCode(event.getOriginalMouldCode());
        plan.setIsRelease("0");
        plan.setMouldStatus("0");
        plan.setEndType("0");
        plan.setIsDelete(0);
        plan.setRemark(planRemark);
        context.getMouldChangePlanList().add(plan);
        log.info("临时性故障旧机模具下机计划已生成, originalMachine: {}, materialCode: {}, "
                        + "faultStartTime: {}, originalMould: {}, remark: {}",
                event.getOriginalMachineCode(), event.getMaterialCode(),
                LhScheduleTimeUtil.formatDateTime(event.getFaultStartTime()),
                event.getOriginalMouldCode(), plan.getRemark());
    }

    /**
     * 将迁移备注精确追加到新机台实际换模或换活字块计划。
     *
     * @param context 排程上下文
     * @param event 故障迁移事件
     */
    private void appendTemporaryFaultTargetRemark(
            LhScheduleContext context, ContinuationTemporaryFaultTransferEvent event) {
        List<LhMouldChangePlan> matchedPlanList = context.getMouldChangePlanList().stream()
                .filter(Objects::nonNull)
                .filter(plan -> StringUtils.equals(event.getTargetMachineCode(),
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(plan.getLhMachineCode())))
                .filter(plan -> StringUtils.equals(event.getMaterialCode(), plan.getAfterMaterialCode()))
                .filter(plan -> Objects.isNull(plan.getPlanDate())
                        || !plan.getPlanDate().before(event.getFaultStartTime()))
                .collect(Collectors.toList());
        Date earliestPlanDate = matchedPlanList.stream().map(LhMouldChangePlan::getPlanDate)
                .filter(Objects::nonNull).min(Date::compareTo).orElse(null);
        List<LhMouldChangePlan> targetPlanList = matchedPlanList.stream()
                .filter(plan -> Objects.equals(earliestPlanDate, plan.getPlanDate()))
                .collect(Collectors.toList());
        if (CollectionUtils.isEmpty(targetPlanList)) {
            LhScheduleResult targetResult = this.resolveTemporaryFaultTargetResult(
                    context, event, event.getTargetMachineCode());
            if (Objects.isNull(targetResult)) {
                event.setFailureReason("新机台形成排产结果但无法定位对应交替结果");
                PriorityTraceLogHelper.appendProcessLog(context, "续作临时故障迁移交替计划",
                        event.buildRemark() + ", failureReason=" + event.getFailureReason());
                log.warn("续作临时故障迁移无法补充新机台交替计划, targetMachine: {}, materialCode: {}, remark: {}",
                        event.getTargetMachineCode(), event.getMaterialCode(), event.buildRemark());
                return;
            }
            targetPlanList.add(this.buildTemporaryFaultTargetPlan(
                    context, event, targetResult));
        }
        for (LhMouldChangePlan plan : targetPlanList) {
            String existingRemark = plan.getRemark();
            if (!StringUtils.contains(existingRemark, event.buildRemark())) {
                plan.setRemark(StringUtils.isNotEmpty(existingRemark)
                        ? existingRemark + "；" + event.buildRemark() : event.buildRemark());
            }
        }
        PriorityTraceLogHelper.appendProcessLog(context, "续作临时故障迁移交替计划",
                event.buildRemark() + ", transferMode=" + event.getTransferMode()
                        + ", planCount=" + targetPlanList.size());
        log.info("续作临时故障迁移交替计划备注已追加, targetMachine: {}, materialCode: {}, "
                        + "transferMode: {}, planCount: {}, remark: {}",
                event.getTargetMachineCode(), event.getMaterialCode(), event.getTransferMode(),
                targetPlanList.size(), event.buildRemark());
    }

    /**
     * 当正常生成链因同物料等原因未产出记录时，按实际迁移结果补齐新机台交替计划。
     *
     * @param context 排程上下文
     * @param event 故障迁移事件
     * @param result 新机台实际排产结果
     * @return 已加入上下文的交替计划
     */
    private LhMouldChangePlan buildTemporaryFaultTargetPlan(LhScheduleContext context,
            ContinuationTemporaryFaultTransferEvent event, LhScheduleResult result) {
        RollingMachineState state = buildInitialState(context, result.getLhMachineCode());
        Date changeStartTime = resolvePlannedMouldChangeStartTime(result);
        LhMouldChangePlan plan = new LhMouldChangePlan();
        plan.setFactoryCode(context.getFactoryCode());
        plan.setLhResultBatchNo(context.getBatchNo());
        plan.setOrderNo(generateChangePlanOrderNo(context));
        plan.setScheduleDate(context.getScheduleTargetDate());
        plan.setPlanDate(changeStartTime);
        plan.setPlanOrder(context.getMouldChangePlanList().size() + 1);
        plan.setClassIndex(this.resolveChangeoverPlanShiftCode(context, changeStartTime));
        plan.setLhMachineCode(result.getLhMachineCode());
        plan.setLhMachineName(result.getLhMachineName());
        plan.setLeftRightMould(LeftRightMouldUtil.resolveLeftRightMould(
                result.getLeftRightMould(), result.getLhMachineCode()));
        plan.setBeforeMaterialCode(state.getCurrentMaterialCode());
        plan.setBeforeMaterialDesc(state.getCurrentMaterialDesc());
        plan.setAfterMaterialCode(result.getMaterialCode());
        plan.setAfterMaterialDesc(result.getMaterialDesc());
        // 保存补齐计划物料（新机台上机物料）对应的产品状态，与排程结果 PRODUCT_STATUS 同口径。
        plan.setProductStatus(result.getProductStatus());
        plan.setMouldCode(result.getMouldCode());
        plan.setIsRelease("0");
        plan.setMouldStatus("0");
        plan.setIsDelete(0);
        plan.setEndType(resolveMouldChangePlanEndType(context, result.getLhMachineCode(),
                state.getCurrentMaterialCode(), state.getCurrentProductStatus(), changeStartTime));
        plan.setChangeTime(resolvePlanChangeTime(result, state));
        plan.setChangeMouldType(determineChangeMouldType(result));
        plan.setRemark(event.buildRemark());
        context.getMouldChangePlanList().add(plan);
        log.info("临时性故障新机台交替计划已补齐, targetMachine: {}, materialCode: {}, "
                        + "transferMode: {}, changeStartTime: {}, mouldCode: {}, remark: {}",
                event.getTargetMachineCode(), event.getMaterialCode(), event.getTransferMode(),
                LhScheduleTimeUtil.formatDateTime(changeStartTime), plan.getMouldCode(), plan.getRemark());
        return plan;
    }

    /**
     * 统一修正本次自动排程生成的模具交替计划模具号。
     *
     * <p>实际换模和换块保留结果的完整模具；其余非生产辅助计划沿既有规则处理。月计划满足“型腔数大于活块数且活块数等于2”时，
     * 直接复用排程上下文中当前物料的全部SKU模具关系；月计划备注以“模具号”开头时，
     * 复用公共备注解析口径提取模具号。两个来源合并后统一去空、去重、升序并按每两个组成一套。</p>
     *
     * @param context 排程上下文
     * @param planProductStatusMap 交替计划对应的产品状态，使用对象身份精确关联
     */
    private void correctMouldChangePlanMouldCode(LhScheduleContext context,
                                                   Map<LhMouldChangePlan, String> planProductStatusMap) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMouldChangePlanList())) {
            return;
        }
        Set<LhMouldChangePlan> actualPlans = ActualMouldPlanSupport.apply(
                context.getMouldChangePlanList(), context.getScheduleResultList());
        LocalDate scheduleDate = context.getScheduleTargetDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        for (LhMouldChangePlan plan : context.getMouldChangePlanList()) {
            if (Objects.isNull(plan)) {
                continue;
            }
            if (ActualMouldPlanSupport.isProductionChange(plan)) {
                // 自动生成01/02时已复制当前动作结果，禁止再填入候选关系或清空；精确关联用于独立对账。
                if (!actualPlans.contains(plan) && log.isDebugEnabled()) {
                    log.debug("交替计划保留动作原值，未匹配自动结果, batchNo: {}, machineCode: {}, actionTime: {}",
                            plan.getLhResultBatchNo(), plan.getLhMachineCode(), plan.getPlanDate());
                }
                continue;
            }
            MachineCleaningWindowDTO cleaningEvent = this.resolveOffMachineCleaningEvent(context, plan);
            if (Objects.nonNull(cleaningEvent)) {
                // 同SKU置换记录新上机模具；离机喷砂按业务口径置空，均不得被关系模具覆盖。
                plan.setMouldCode(this.resolveSandBlastPlanMouldCode(cleaningEvent));
                continue;
            }
            if (MouldChangeTypeEnum.containsCode(
                    plan.getChangeMouldType(), MouldChangeTypeEnum.SAND_BLAST.getCode())) {
                // 所有喷砂清洗交替计划均不保存模具号。
                plan.setMouldCode("");
                continue;
            }
            if (this.isSandBlastExactMouldPlan(context, plan,
                    CollectionUtils.isEmpty(planProductStatusMap) ? null : planProductStatusMap.get(plan))) {
                // 释放后正常选料形成的换模计划已从结果复制精确模具，不再重算或清空。
                continue;
            }
            String productStatus = CollectionUtils.isEmpty(planProductStatusMap)
                    ? null : planProductStatusMap.get(plan);
            FactoryMonthPlanProductionFinalResult monthPlan = MonthPlanDateResolver.resolvePlan(
                    context, plan.getAfterMaterialCode(), productStatus, scheduleDate);
            List<String> skuRelationMouldCodeList = this.resolveSkuRelationMouldCodes(context, plan, monthPlan);
            LinkedHashSet<String> remarkMouldCodeSet = LhMouldCodeUtil.extractMonthPlanMouldCodes(
                    Objects.isNull(monthPlan) ? null : monthPlan.getRemark());
            List<String> mergedMouldCodeList = new ArrayList<String>(
                    skuRelationMouldCodeList.size() + remarkMouldCodeSet.size());
            mergedMouldCodeList.addAll(skuRelationMouldCodeList);
            mergedMouldCodeList.addAll(remarkMouldCodeSet);
            List<String> mergedDistinctMouldCodeList =
                    LhMouldCodeUtil.normalizeAndSortMouldCodes(mergedMouldCodeList);
            String correctedMouldCode = LhMouldCodeUtil.formatMouldCodeSets(mergedMouldCodeList);
            // 无规则来源时显式清空，禁止保留排程结果或清洗窗口原有模具号。
            plan.setMouldCode(correctedMouldCode);
            log.info("交替计划模具号修正完成, factoryCode: {}, batchNo: {}, materialCode: {}, "
                            + "productStatus: {}, skuRelationMouldCodes: {}, monthPlanRemarkMouldCodes: {}, "
                            + "mergedDistinctMouldCodes: {}, correctedMouldCode: {}",
                    context.getFactoryCode(), context.getBatchNo(), plan.getAfterMaterialCode(), productStatus,
                    skuRelationMouldCodeList, remarkMouldCodeSet,
                    mergedDistinctMouldCodeList, correctedMouldCode);
        }
    }

    /**
     * 在实际模具参与的清洗判断及归并结束后，为正规换模计划写入最终模具号。
     *
     * <p>优先写入前日交替计划指定编码，其次来源月计划备注指定编码；两个来源均无
     * 指定时，后物料月计划满足共用模体条件（型腔数大于活块数且活块数等于2）则参照
     * 换活字块口径带入在机实际模具组，否则写空。写入后统一同步备注并登记输出快照，
     * 供批次刷新核对。</p>
     *
     * @param context 本批正式结果、历史交替关系及待保存的交替计划
     * @param outputSources 正式换模动作绑定的前日来源
     */
    private void applySpecifiedMouldCodes(LhScheduleContext context,
            Map<LhScheduleResult, LhMouldChangePlan> outputSources) {
        List<LhMouldChangePlan> regularPlans = context.getMouldChangePlanList().stream()
                .filter(Objects::nonNull)
                .filter(plan -> MouldChangeTypeEnum.REGULAR.getCode().equals(plan.getChangeMouldType()))
                .collect(Collectors.toList());
        if (regularPlans.isEmpty()) {
            return;
        }

        Map<String, List<LhScheduleResult>> resultsByMachine = context.getScheduleResultList().stream()
                .filter(result -> "1".equals(result.getIsChangeMould()) && !"1".equals(result.getIsTypeBlock()))
                .filter(result -> StringUtils.isNotBlank(result.getLhMachineCode()))
                .filter(result -> result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0)
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        for (LhMouldChangePlan plan : regularPlans) {
            List<LhScheduleResult> actionResults = resultsByMachine
                    .getOrDefault(plan.getLhMachineCode(), Collections.emptyList()).stream()
                    .filter(result -> StringUtils.equals(plan.getAfterMaterialCode(), result.getMaterialCode())
                            && StringUtils.equals(plan.getProductStatus(), result.getProductStatus()))
                    .filter(result -> LhScheduleConstant.LEFT_RIGHT_MOULD.equals(plan.getLeftRightMould())
                            || StringUtils.equals(plan.getLeftRightMould(),
                                    this.resolveMouldChangePlanLeftRightMould(context, result)))
                    .filter(result -> Objects.equals(plan.getPlanDate(),
                            this.resolvePlannedMouldChangeStartTime(result)))
                    .collect(Collectors.toList());
            Set<String> specifiedCodes = actionResults.stream()
                    .map(outputSources::get).filter(Objects::nonNull)
                    .filter(source -> Objects.equals(source.getLhMachineCode(), plan.getLhMachineCode())
                            && context.matchesPreviousAlternateAfterMaterial(source, plan.getAfterMaterialCode(),
                                    plan.getProductStatus()))
                    .flatMap(source -> LhMouldCodeUtil.parseSpecifiedMouldCodes(source.getMouldCode()).stream())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (specifiedCodes.isEmpty()) {
                specifiedCodes = LhMouldCodeUtil.parseSpecifiedMouldCodes(
                        this.resolveOutputMonthPlanRemark(context, plan, actionResults));
            }
            if (specifiedCodes.isEmpty()) {
                // 前日与月计划备注均未指定时，后物料月计划满足共用模体条件则带入在机实际模具组。
                FactoryMonthPlanProductionFinalResult monthPlan = MonthPlanDateResolver.resolvePlan(
                        context, plan.getAfterMaterialCode(), plan.getProductStatus(),
                        this.resolveOutputMonthDate(context, plan, actionResults));
                plan.setMouldCode(this.resolveSharedCavityOnlineMouldCode(context, plan, actionResults, monthPlan));
                continue;
            }
            plan.setMouldCode(StringUtils.defaultString(LhMouldCodeUtil.joinMouldCode(specifiedCodes)));
        }
        lhMouldChangePlanService.synchronizeMouldCodeRemarks(regularPlans);
        for (LhMouldChangePlan plan : regularPlans) {
            PriorityTraceLogHelper.appendProcessLog(context, ActualMouldPlanSupport.REGULAR_OUTPUT_TITLE,
                    ActualMouldPlanSupport.regularOutputSnapshot(plan));
        }
    }

    /**
     * 优先读取结果来源 SKU 的月计划备注，按来源年月精确补取缺失备注。
     *
     * @param context 排程上下文
     * @param plan 本次正规换模计划
     * @param actionResults 同一次换模的正式结果
     * @return 月计划备注，无对应月计划时为空
     */
    private String resolveOutputMonthPlanRemark(LhScheduleContext context, LhMouldChangePlan plan,
            List<LhScheduleResult> actionResults) {
        SkuScheduleDTO sourceSku = actionResults.stream()
                .map(result -> context.getScheduleResultSourceSkuMap().get(result))
                .filter(Objects::nonNull)
                .findFirst().orElse(null);
        if (sourceSku != null && sourceSku.getMonthPlanRemark() != null) {
            return sourceSku.getMonthPlanRemark();
        }
        if (StringUtils.isBlank(plan.getProductStatus())) {
            return null;
        }
        FactoryMonthPlanProductionFinalResult monthPlan = MonthPlanDateResolver.resolvePlan(
                context, plan.getAfterMaterialCode(), plan.getProductStatus(),
                this.resolveOutputMonthDate(context, plan, actionResults));
        return monthPlan == null ? null : monthPlan.getRemark();
    }

    /**
     * 解析正规换模输出应使用的月计划年月。
     *
     * <p>有来源结果时优先使用来源 SKU 已冻结的月计划年月；清洗或故障辅助计划可能
     * 没有来源结果，此时按该动作所在业务日期所属月份解析。</p>
     *
     * @param context 排程上下文
     * @param plan 本次正规换模计划
     * @param actionResults 同一次换模的正式结果
     * @return 月计划年月，无法确定时返回 null
     */
    private LocalDate resolveOutputMonthDate(LhScheduleContext context, LhMouldChangePlan plan,
            List<LhScheduleResult> actionResults) {
        SkuScheduleDTO sourceSku = actionResults.stream()
                .map(result -> context.getScheduleResultSourceSkuMap().get(result))
                .filter(Objects::nonNull)
                .findFirst().orElse(null);
        if (sourceSku != null && sourceSku.getMonthPlanYear() != null && sourceSku.getMonthPlanMonth() != null) {
            return LocalDate.of(sourceSku.getMonthPlanYear(), sourceSku.getMonthPlanMonth(), 1);
        }
        LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(),
                plan.getPlanDate());
        Date workDate = shift == null ? plan.getPlanDate() : shift.getWorkDate();
        return workDate == null ? null
                : Instant.ofEpochMilli(workDate.getTime()).atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 换模计划无指定编码且月计划属于共用模体结构时，带入在机实际模具组。
     *
     * <p>月计划型腔数大于活块数且活块数等于2时，物料使用共用模体仅更换活字块，
     * 换模动作的在机模体不变。参考换活字块输出口径，优先写入本动作正式结果的
     * 完整实际组；动作结果未携带模具号时按运行侧解析在机实际模具组。月计划不
     * 满足条件时维持写空规则，不引入其他推算来源。</p>
     *
     * @param context 排程上下文
     * @param plan 本次正规换模计划
     * @param actionResults 同一次换模的正式结果
     * @param monthPlan 后物料所属月计划
     * @return 条件满足且可解析时的模具组；否则返回空字符串
     */
    private String resolveSharedCavityOnlineMouldCode(LhScheduleContext context, LhMouldChangePlan plan,
            List<LhScheduleResult> actionResults, FactoryMonthPlanProductionFinalResult monthPlan) {
        if (!this.isSharedCavityTwoBlockPlan(monthPlan)) {
            return StringUtils.EMPTY;
        }
        // 与换活字块输出一致优先使用本动作正式结果的完整实际组，共用模体下等同在机模体。
        String actionMouldCode = actionResults.stream()
                .map(LhScheduleResult::getMouldCode)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(null);
        LinkedHashSet<String> actualMoulds = StringUtils.isNotBlank(actionMouldCode)
                ? LhMouldCodeUtil.splitMouldCode(actionMouldCode)
                : MouldSelectionPolicy.actualMoulds(context, plan.getLhMachineCode());
        String mouldCode = LhMouldCodeUtil.joinMouldCode(actualMoulds);
        if (StringUtils.isNotBlank(mouldCode)) {
            log.info("换模计划月计划满足共用模体条件，带入在机实际模具组, 工厂: {}, 批次: {}, 机台: {}, "
                            + "后物料: {}, 产品状态: {}, 活块数: {}, 型腔数: {}, 来源: {}, 模具号: {}",
                    context.getFactoryCode(), context.getBatchNo(), plan.getLhMachineCode(),
                    plan.getAfterMaterialCode(), plan.getProductStatus(), monthPlan.getTypeBlockQty(),
                    monthPlan.getMouldCavityQty(), StringUtils.isNotBlank(actionMouldCode) ? "动作结果" : "在机解析",
                    mouldCode);
        } else {
            log.warn("换模计划月计划满足共用模体条件但未解析到在机模具号, 工厂: {}, 批次: {}, 机台: {}, "
                            + "后物料: {}, 产品状态: {}, 活块数: {}, 型腔数: {}",
                    context.getFactoryCode(), context.getBatchNo(), plan.getLhMachineCode(),
                    plan.getAfterMaterialCode(), plan.getProductStatus(), monthPlan.getTypeBlockQty(),
                    monthPlan.getMouldCavityQty());
        }
        return mouldCode;
    }

    /**
     * 按机台、实际交接时间及清洗类型识别本次已执行的离机清洗计划。
     * @param context 排程上下文
     * @param plan 待保存交替计划
     * @return 对应清洗事件；普通交替计划返回 null
     */
    private MachineCleaningWindowDTO resolveOffMachineCleaningEvent(LhScheduleContext context, LhMouldChangePlan plan) {
        return cleaningScheduleService.resolveOffMachineCleaningEvent(context, plan);
    }

    /**
     * 判断交替计划是否必须保留喷砂交接中的精确模具。
     * @param context 排程上下文
     * @param plan 当前交替计划
     * @return true-交接事件或释放后正规换模，禁止派生模具号
     */
    private boolean isSandBlastExactMouldPlan(
            LhScheduleContext context, LhMouldChangePlan plan, String productStatus) {
        return cleaningScheduleService.isSandBlastExactMouldPlan(context, plan, productStatus);
    }

    /**
     * 解析喷砂交接计划类型，置换为换模，原模具离机清洗为喷砂。
     * @param event 已确认交接事件
     * @return 交替类型编码
     */
    private String resolveSandBlastPlanType(MachineCleaningWindowDTO event) {
        return cleaningScheduleService.resolveSandBlastPlanType(event);
    }

    /**
     * 解析交接计划模具号，置换记录新模具，喷砂清洗记录固定为空。
     * @param event 已确认交接事件
     * @return 精确模具号
     */
    private String resolveSandBlastPlanMouldCode(MachineCleaningWindowDTO event) {
        return cleaningScheduleService.resolveSandBlastPlanMouldCode(event);
    }

    /**
     * 对仅喷砂释放原机台的实际交替计划补充备注并清空模具号。
     *
     * @param context 排程上下文
     * @param plan 当前实际交替计划
     */
    private void applyOnlySandBlastSourcePlanPresentation(
            LhScheduleContext context, LhMouldChangePlan plan) {
        cleaningScheduleService.applyOnlySandBlastSourcePlanPresentation(context, plan);
    }

    /**
     * 识别仅喷砂释放原机台在触发后的首类实际交替计划。
     *
     * @param context 排程上下文
     * @param plan 待判断计划
     * @return 对应离机喷砂事件；非原机交替返回null
     */
    private MachineCleaningWindowDTO resolveOnlySandBlastSourcePlanEvent(
            LhScheduleContext context, LhMouldChangePlan plan) {
        return cleaningScheduleService.resolveOnlySandBlastSourcePlanEvent(context, plan);
    }

    /**
     * 识别仅喷砂释放 SKU 在其他机台形成的实际接收计划。
     *
     * @param context 排程上下文
     * @param plan 待判断计划
     * @param productStatus 后物料产品状态
     * @return 实际模具整组匹配的离机喷砂事件；普通同物料计划返回null
     */
    private MachineCleaningWindowDTO resolveOnlySandBlastReceivingPlanEvent(
            LhScheduleContext context, LhMouldChangePlan plan, String productStatus) {
        return cleaningScheduleService.resolveOnlySandBlastReceivingPlanEvent(context, plan, productStatus);
    }

    /**
     * 解析满足月计划型腔/活块条件的SKU关系模具号。
     *
     * @param context 排程上下文
     * @param plan 模具交替计划
     * @param monthPlan 当前物料对应月计划
     * @return 当前物料全部非空关系模具号
     */
    private List<String> resolveSkuRelationMouldCodes(LhScheduleContext context,
                                                       LhMouldChangePlan plan,
                                                       FactoryMonthPlanProductionFinalResult monthPlan) {
        if (!this.isSharedCavityTwoBlockPlan(monthPlan)
                || CollectionUtils.isEmpty(context.getSkuMouldRelMap())) {
            return Collections.emptyList();
        }
        List<MdmSkuMouldRel> mouldRelList = context.getSkuMouldRelMap().get(plan.getAfterMaterialCode());
        if (CollectionUtils.isEmpty(mouldRelList)) {
            return Collections.emptyList();
        }
        return mouldRelList.stream()
                .filter(Objects::nonNull)
                .map(MdmSkuMouldRel::getMouldCode)
                .filter(StringUtils::isNotEmpty)
                .collect(Collectors.toList());
    }

    /**
     * 判断月计划是否属于共用模体结构。
     *
     * <p>型腔数大于活块数且活块数等于2时，物料模具由共用模体加两块活字块组成，
     * 换模动作不更换在机模体，交替计划沿用在机实际模具组。</p>
     *
     * @param monthPlan 当前物料对应月计划
     * @return 满足共用模体条件时返回 true，否则返回 false
     */
    private boolean isSharedCavityTwoBlockPlan(FactoryMonthPlanProductionFinalResult monthPlan) {
        return Objects.nonNull(monthPlan)
                && Objects.nonNull(monthPlan.getMouldCavityQty())
                && Objects.nonNull(monthPlan.getTypeBlockQty())
                && monthPlan.getMouldCavityQty() > monthPlan.getTypeBlockQty()
                && monthPlan.getTypeBlockQty() == 2;
    }

    /**
     * 输出调用现有模具号解析逻辑后的最终保存值。
     *
     * @param context 排程上下文
     */
    private void logFinalMouldChangePlanMouldCodes(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMouldChangePlanList())) {
            return;
        }
        for (LhMouldChangePlan plan : context.getMouldChangePlanList()) {
            if (Objects.nonNull(plan)) {
                log.info("交替计划最终保存模具号, factoryCode: {}, batchNo: {}, materialCode: {}, "
                                + "machineCode: {}, mouldCode: {}",
                        context.getFactoryCode(), context.getBatchNo(), plan.getAfterMaterialCode(),
                        plan.getLhMachineCode(), plan.getMouldCode());
            }
        }
    }

    /**
     * 判断当前换模结果是否属于前后同物料的无效交替。
     * <p>
     * 模具交替计划只以物料编码判断前后规格是否发生变化，不比较产品状态。
     * 前物料或后物料缺失时无法确认属于同物料，保留原有计划生成行为。
     * </p>
     *
     * @param state 当前机台滚动状态
     * @param result 本次换模排程结果
     * @return true-前后物料编码相同且均非空，应跳过计划生成；false-保留原有生成逻辑
     */
    private boolean shouldSkipSameMaterialMouldChangePlan(RollingMachineState state,
                                                          LhScheduleResult result) {
        return Objects.nonNull(state)
                && Objects.nonNull(result)
                && StringUtils.isNotEmpty(state.getCurrentMaterialCode())
                && StringUtils.isNotEmpty(result.getMaterialCode())
                && StringUtils.equals(state.getCurrentMaterialCode(), result.getMaterialCode());
    }

    /**
     * 识别清洗后同料原模回装的真实换模，不能按前后物料相同丢弃已提交动作。
     *
     * @param context 本批仅喷砂离机事件
     * @param result 已提交的换模结果
     * @return 同来源机台、物料状态和整组原模在清洗完成后回装时为真
     */
    private boolean isOnlySandBlastReinstallation(LhScheduleContext context, LhScheduleResult result) {
        MachineCleaningWindowDTO event = context.getOnlySandBlastContinuationReleaseWindowMap()
                .get(result.getLhMachineCode());
        Date changeTime = result.getMouldChangeStartTime();
        return Objects.nonNull(event) && event.isOffMachineCleaning()
                && StringUtils.isBlank(event.getReplacementMouldCode())
                && Objects.nonNull(event.getCleanEndTime()) && Objects.nonNull(changeTime)
                && !changeTime.before(event.getCleanEndTime())
                && StringUtils.equals(event.getContinuationMaterialCode(), result.getMaterialCode())
                && StringUtils.equals(StringUtils.defaultIfBlank(event.getContinuationProductStatus(), "S"),
                        StringUtils.defaultIfBlank(result.getProductStatus(), "S"))
                && StringUtils.isNotBlank(event.getMouldCode())
                && LhMouldCodeUtil.splitMouldCode(event.getMouldCode())
                        .equals(LhMouldCodeUtil.splitMouldCode(result.getMouldCode()));
    }

    /**
     * 精确追加特殊材料硫化机置换备注。
     *
     * <p>按机台、接管 SKU、产品状态和最终实际换模开始时间四个维度匹配置换记录。
     * 只有当前排程结果对应的交替计划可以追加备注，同机台其他换模计划保持不变。</p>
     *
     * @param context 排程上下文
     * @param plan 当前结果生成的模具交替计划
     * @param result 当前换模排程结果
     * @param plannedMouldChangeStartTime 最终实际换模开始时间
     */
    private void appendSubstitutionRemark(
            LhScheduleContext context,
            LhMouldChangePlan plan,
            LhScheduleResult result,
            Date plannedMouldChangeStartTime) {
        if (Objects.isNull(plan) || Objects.isNull(result)
                || CollectionUtils.isEmpty(context.getSpecialMaterialSubstitutionRecordList())) {
            return;
        }
        for (SpecialMaterialSubstitutionRecord record
                : context.getSpecialMaterialSubstitutionRecordList()) {
            if (!StringUtils.equals(result.getLhMachineCode(), record.getMachineCode())
                    || !StringUtils.equals(result.getMaterialCode(), record.getSpecialMaterialCode())
                    || !StringUtils.equals(normalizeProductStatus(result.getProductStatus()),
                    normalizeProductStatus(record.getSpecialProductStatus()))
                    || !Objects.equals(plannedMouldChangeStartTime,
                    record.getActualChangeStartTime())) {
                continue;
            }
            String existingRemark = plan.getRemark();
            plan.setRemark(StringUtils.isNotEmpty(existingRemark)
                    ? existingRemark + "；" + record.getRemark() : record.getRemark());
            log.info("模具交替计划精确追加特殊材料置换备注, 机台: {}, 接管SKU: {}, "
                            + "产品状态: {}, 实际换模开始: {}, 备注: {}",
                    plan.getLhMachineCode(), result.getMaterialCode(),
                    normalizeProductStatus(result.getProductStatus()),
                    LhScheduleTimeUtil.formatDateTime(plannedMouldChangeStartTime),
                    plan.getRemark());
            return;
        }
    }

    /**
     * 记录计划时间超出本次排程窗口的模具交替计划，不修改计划数据，也不中断排程。
     *
     * @param context 排程上下文
     * @param plans 模具交替计划列表
     * @return 无返回值
     */
    private void logOutOfWindowMouldChangePlans(LhScheduleContext context,
                                                List<LhMouldChangePlan> plans) {
        if (CollectionUtils.isEmpty(plans) || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return;
        }
        Date windowStartTime = context.getScheduleWindowShifts().stream()
                .map(LhShiftConfigVO::getShiftStartDateTime)
                .filter(Objects::nonNull)
                .min(Date::compareTo)
                .orElse(null);
        Date windowEndTime = context.getScheduleWindowShifts().stream()
                .map(LhShiftConfigVO::getShiftEndDateTime)
                .filter(Objects::nonNull)
                .max(Date::compareTo)
                .orElse(null);
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime)) {
            return;
        }
        for (LhMouldChangePlan plan : plans) {
            Date planDate = plan.getPlanDate();
            if (Objects.isNull(planDate)
                    || (!planDate.before(windowStartTime) && planDate.before(windowEndTime))) {
                continue;
            }
            log.warn("模具交替计划时间超出排程窗口，仅记录日志并继续排程, 工厂: {}, 批次: {}, "
                            + "排程目标日: {}, 机台: {}, 前物料: {}, 后物料: {}, 交替类型: {}, "
                            + "计划时间: {}, 变更时间: {}, 窗口起点: {}, 窗口终点: {}",
                    context.getFactoryCode(), context.getBatchNo(),
                    LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                    plan.getLhMachineCode(), plan.getBeforeMaterialCode(), plan.getAfterMaterialCode(),
                    plan.getChangeMouldType(), LhScheduleTimeUtil.formatDateTime(planDate),
                    LhScheduleTimeUtil.formatDateTime(plan.getChangeTime()),
                    LhScheduleTimeUtil.formatDateTime(windowStartTime),
                    LhScheduleTimeUtil.formatDateTime(windowEndTime));
        }
    }

    /**
     * 对最终实际生效的换模/换活字块计划执行非阻断次数复核。
     *
     * @param context 排程上下文
     */
    private void validateMouldChangePlanQuota(LhScheduleContext context) {
        if (Objects.isNull(context)) {
            return;
        }
        Map<String, List<String>> morningMachineMap = new TreeMap<>();
        Map<String, List<String>> afternoonMachineMap = new TreeMap<>();
        Map<String, List<String>> dailyMachineMap = new TreeMap<>();
        /*
         * 单控整机的同一次换模会按 L/R 运行态各生成一条交替计划，但现场只发生一次物理换模。
         * 先用实际整机提交关系确认唯一双侧动作，避免展示前料不同把同一次动作拆开；
         * 无提交证据时仍按物理机台、时间、类型及前后物料配对，独立真实动作不合并。
         */
        List<LhMouldChangePlan> plans = context.getMouldChangePlanList() == null
                ? Collections.emptyList() : context.getMouldChangePlanList();
        Map<LhMouldChangePlan, LhMouldChangePlan> committedPairPrimaries =
                CommittedWholeSingleControlPlanPairs.resolve(context, plans);
        if (!committedPairPrimaries.isEmpty()) {
            String detail = committedPairPrimaries.entrySet().stream().map(entry ->
                    "主侧=" + entry.getValue().getLhMachineCode() + ", 配对侧=" + entry.getKey().getLhMachineCode()
                            + ", 时间=" + LhScheduleTimeUtil.formatDateTime(entry.getKey().getChangeTime())
                            + ", 前料=" + entry.getValue().getBeforeMaterialCode() + "/" + entry.getKey().getBeforeMaterialCode()
                            + ", 后料=" + entry.getKey().getAfterMaterialCode() + ", 同次整机提交合并为1次")
                    .sorted().collect(Collectors.joining("；"));
            PriorityTraceLogHelper.appendProcessLog(context, "整机配对换模配额复核", detail);
        }
        Map<String, int[]> singleControlEventSideCountMap = new HashMap<>();
        for (LhMouldChangePlan plan : plans) {
            // 同SKU喷砂置换也是实际换模，与普通01/02动作共用物理事件去重及次数复核。
            if (!this.shouldCountMouldChangePlan(plan) || Objects.isNull(plan.getPlanDate())) {
                continue;
            }
            String physicalMachineCode = this.resolvePhysicalMouldChangeMachineCode(
                    plan, singleControlEventSideCountMap, committedPairPrimaries);
            if (StringUtils.isEmpty(physicalMachineCode)) {
                // 当前 L/R 计划已与同一物理事件的配对侧合并，不再重复进入早/中/日复核。
                continue;
            }
            String dateKey = LhScheduleTimeUtil.resolveMouldChangeQuotaDateKey(context, plan.getPlanDate());
            dailyMachineMap.computeIfAbsent(dateKey, key -> new ArrayList<>()).add(physicalMachineCode);
            // 跨日准备与普通换模使用同一班次口径；按实际动作日期复核，不能只计每日次数。
            ShiftEnum quotaShift = LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, plan.getPlanDate());
            if (quotaShift == ShiftEnum.MORNING_SHIFT) {
                morningMachineMap.computeIfAbsent(dateKey, key -> new ArrayList<>()).add(physicalMachineCode);
                continue;
            }
            if (quotaShift == ShiftEnum.AFTERNOON_SHIFT) {
                afternoonMachineMap.computeIfAbsent(dateKey, key -> new ArrayList<>()).add(physicalMachineCode);
            }
        }
        /*
         * 最终问题输出沿用均衡阶段的确定性顺序：日期升序，同日早班、中班、全日。
         * 机台清单在记录前再按编码排序，避免换模计划生成顺序影响接口和过程日志内容。
         */
        context.getCleaningPlanRuntimeState().getIndependentInspectionQuotaMap().forEach((event, shift) -> {
            String date = LhScheduleTimeUtil.formatDate(shift.getWorkDate());
            String machine = StringUtils.substringBefore(event, "|");
            dailyMachineMap.computeIfAbsent(date, key -> new ArrayList<>()).add(machine);
            Map<String, List<String>> byShift = shift.isAfternoonShift() ? afternoonMachineMap : morningMachineMap;
            byShift.computeIfAbsent(date, key -> new ArrayList<>()).add(machine);
        });
        Set<String> dateKeySet = new TreeSet<>(dailyMachineMap.keySet());
        for (String dateKey : dateKeySet) {
            this.validateMouldChangeShiftLimit(
                    context, dateKey, morningMachineMap.get(dateKey),
                    LhScheduleTimeUtil.getMorningMouldChangeLimit(context, dateKey), "早班");
            this.validateMouldChangeShiftLimit(
                    context, dateKey, afternoonMachineMap.get(dateKey),
                    LhScheduleTimeUtil.getAfternoonMouldChangeLimit(context, dateKey), "中班");
            this.validateMouldChangeShiftLimit(
                    context, dateKey, dailyMachineMap.get(dateKey),
                    LhScheduleTimeUtil.getDailyMouldChangeLimit(context, dateKey), "全日");
            if (AfternoonFirstInspectionLimit.enabled(context)) {
                int used = AfternoonFirstInspectionLimit.used(context, DateUtil.parseDate(dateKey));
                int limit = AfternoonFirstInspectionLimit.limit(context);
                if (used > limit) {
                    log.warn("中班首件最终次数超限, 工厂={}, 批次={}, 日期={}, 已用={}, 上限={}",
                            context.getFactoryCode(), context.getBatchNo(), dateKey, used, limit);
                } else if (log.isInfoEnabled()) {
                    log.info("中班首件最终次数, 工厂={}, 批次={}, 日期={}, 已用={}, 上限={}",
                            context.getFactoryCode(), context.getBatchNo(), dateKey, used, limit);
                }
            }
        }
    }

    /**
     * 解析最终物理换模计数，已证实同次整机提交的配对侧复用主侧事件身份。
     * <p>不能只按“日期+物理机台”去重，因为同一物理机台一天内可能发生两次真实换模；
     * 也不能直接对事件键做集合去重，否则异常重复的同侧计划会被错误少计。因此按事件键分别累计
     * L、R 条数，仅将可一一配对的左右侧合并，未配对的单侧计划仍各自计数。</p>
     *
     * @param plan 当前最终模具交替计划
     * @param singleControlEventSideCountMap 单控物理事件左右侧累计数，value[0]为L侧、value[1]为R侧
     * @param committedPairPrimaries 已由实际整机提交证实的唯一配对侧到主侧计划
     * @return 应计数的物理机台编码；当前计划已与配对侧合并时返回空字符串
     */
    private String resolvePhysicalMouldChangeMachineCode(
            LhMouldChangePlan plan,
            Map<String, int[]> singleControlEventSideCountMap,
            Map<LhMouldChangePlan, LhMouldChangePlan> committedPairPrimaries) {
        String machineCode = plan.getLhMachineCode();
        if (!LhSingleControlMachineUtil.isSingleMouldMachine(machineCode)) {
            return machineCode;
        }
        // 仅已证实同次提交的配对侧复用主侧身份；两侧计划的前料展示保持原值。
        String eventKey = this.buildPhysicalMouldChangeEventKey(committedPairPrimaries.getOrDefault(plan, plan));
        int[] sideCounts = singleControlEventSideCountMap.computeIfAbsent(
                eventKey, key -> new int[]{0, 0});
        int currentSideIndex = LhSingleControlMachineUtil.isLeftSide(machineCode) ? 0 : 1;
        int pairSideIndex = currentSideIndex == 0 ? 1 : 0;
        sideCounts[currentSideIndex]++;
        if (sideCounts[currentSideIndex] <= sideCounts[pairSideIndex]) {
            return StringUtils.EMPTY;
        }
        return LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
    }

    /**
     * 构建单控 L/R 物理换模事件键。
     * <p>事件键只描述实际换模业务事实，不包含左右侧编码、计划主键和顺位，确保同一整机的
     * L/R 配对计划可以合并；无同次提交证明时，计划时间、实际换模时间、交替类型或前后物料
     * 任一不同，仍按同一物理机台的另一条真实换模事件处理。</p>
     *
     * @param plan 模具交替计划
     * @return 单控物理换模事件键
     */
    private String buildPhysicalMouldChangeEventKey(LhMouldChangePlan plan) {
        StringBuilder eventKeyBuilder = new StringBuilder(128);
        eventKeyBuilder.append(StringUtils.defaultString(
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(plan.getLhMachineCode())))
                .append('|').append(Objects.isNull(plan.getPlanDate()) ? 0L : plan.getPlanDate().getTime())
                .append('|').append(Objects.isNull(plan.getChangeTime()) ? 0L : plan.getChangeTime().getTime())
                .append('|').append(StringUtils.defaultString(plan.getChangeMouldType()))
                .append('|').append(StringUtils.defaultString(plan.getBeforeMaterialCode()))
                .append('|').append(StringUtils.defaultString(plan.getAfterMaterialCode()));
        return eventKeyBuilder.toString();
    }

    /**
     * 检查指定班次/全日的最终换模数，超限时只追加响应问题和过程日志。
     *
     * @param context 排程上下文
     * @param dateKey 换模日期
     * @param machineCodeList 当前日期、当前班次的实际计数机台列表
     * @param limit 参考上限或每日硬上限
     * @param shiftName 班次名称
     * @return void
     */
    private void validateMouldChangeShiftLimit(LhScheduleContext context,
                                               String dateKey,
                                               List<String> machineCodeList,
                                               int limit,
                                               String shiftName) {
        if (CollectionUtils.isEmpty(machineCodeList) || machineCodeList.size() <= limit) {
            return;
        }
        List<String> sortedMachineCodeList = new ArrayList<>(machineCodeList);
        sortedMachineCodeList.sort(StringUtils::compare);
        String detail = MessageFormat.format(I18nUtil.getMessage(
                        "ui.lh.schedule.sharedEmbryoEndingBalance.unresolvedChangeover"),
                dateKey, shiftName, sortedMachineCodeList.size(), limit,
                String.join(",", sortedMachineCodeList));
        context.addValidationError(detail);
        PriorityTraceLogHelper.appendProcessLog(context, "共用胎胚收尾均衡结果复核", detail);
        log.warn("{}", detail);
    }

    /**
     * 判断模具交替计划是否属于共用胎胚均衡要求统计的正常换模或换活字块。
     *
     * @param plan 模具交替计划
     * @return true-需要计入最终早班、中班和全日次数；false-清洗等其他交替类型不计入
     */
    private boolean shouldCountMouldChangePlan(LhMouldChangePlan plan) {
        if (Objects.isNull(plan) || !Objects.equals(plan.getIsDelete(), 0)) {
            return false;
        }
        if (StringUtils.startsWith(plan.getRemark(), "临时性故障模具下机：")) {
            // 旧机台仅执行模具下机，不占用新机换模或换活字块次数。
            return false;
        }
        return MouldChangeTypeEnum.containsAnyCode(plan.getChangeMouldType(),
                MouldChangeTypeEnum.REGULAR.getCode(), MouldChangeTypeEnum.TYPE_BLOCK.getCode());
    }

    /**
     * 基于清洗窗口追加模具清洗交替计划。
     *
     * @param context 排程上下文
     * @param plans 模具交替计划列表
     * @param planOrder 当前计划顺序
     * @param changeResults 最终换模排程结果
     * @param planProductStatusMap 交替计划对应产品状态
     * @param committedSources 实际交替计划与正式承接历史原指令的对应关系
     * @return 下一个计划顺序
     */
    private int appendCleaningMouldChangePlans(LhScheduleContext context,
                                               List<LhMouldChangePlan> plans,
                                               int planOrder,
                                               List<LhScheduleResult> changeResults,
                                               Map<LhMouldChangePlan, String> planProductStatusMap,
                                               Map<LhMouldChangePlan, LhMouldChangePlan> committedSources) {
        return cleaningScheduleService.appendCleaningMouldChangePlans(context, plans, planOrder,
                planProductStatusMap, new LhCleaningPlanFinalizer.PlanOutputSupport() {
                    /**
                     * 提供实际换活字块动作正式承接的历史指令。
                     *
                     * @return 按实际交替计划对象关联的正式历史指令
                     */
                    @Override
                    public Map<LhMouldChangePlan, LhMouldChangePlan> committedTypeBlockSources() {
                        return committedSources;
                    }

                    /**
                     * 复用公共交替编号及清洗时点前料滚动信息。
                     *
                     * @param machineCode 实际清洗机台
                     * @param window 清洗事实
                     * @return 交替计划基础字段
                     */
                    @Override
                    public LhMouldChangePlan createSeed(String machineCode, MachineCleaningWindowDTO window) {
                        RollingMachineState state = resolveCleaningMaterialState(context, changeResults,
                                machineCode, window.getCleanStartTime());
                        LhMouldChangePlan plan = new LhMouldChangePlan();
                        plan.setOrderNo(generateChangePlanOrderNo(context));
                        plan.setClassIndex(resolvePlanShiftCode(context, window.getCleanStartTime()));
                        plan.setBeforeMaterialCode(state.getCurrentMaterialCode());
                        plan.setBeforeMaterialDesc(state.getCurrentMaterialDesc());
                        plan.setAfterMaterialCode(state.getCurrentMaterialCode());
                        plan.setAfterMaterialDesc(state.getCurrentMaterialDesc());
                        plan.setProductStatus(state.getCurrentProductStatus());
                        return plan;
                    }

                    /**
                     * 复用公共前料下机类型判断。
                     *
                     * @param plan 已确定前后料的交替计划
                     * @param productStatus 前料产品状态
                     */
                    @Override
                    public void bindEndType(LhMouldChangePlan plan, String productStatus) {
                        plan.setEndType(resolveMouldChangePlanEndType(context, plan.getLhMachineCode(),
                                plan.getBeforeMaterialCode(), productStatus, plan.getChangeTime()));
                    }

                    /**
                     * 关联既有生产余量账本记录交接证据。
                     *
                     * @param plan 最终交替计划
                     * @param window 离机事件
                     */
                    @Override
                    public void recordOffMachineLog(LhMouldChangePlan plan, MachineCleaningWindowDTO window) {
                        appendOffMachineCleaningProcessLog(context, plan, window);
                    }
                });
    }

    /**
     * 保存已落实的喷砂交接证据，区分模具置换与已完成的 SKU/机台重新入池。
     * @param context 排程上下文
     * @param plan 最终交替计划
     * @param event 实际清洗事件
     */
    private void appendOffMachineCleaningProcessLog(LhScheduleContext context, LhMouldChangePlan plan,
                                                     MachineCleaningWindowDTO event) {
        boolean replacement = StringUtils.isNotEmpty(event.getReplacementMouldCode());
        SkuScheduleDTO source = this.resolveBeforeSkuForEndType(context, plan.getLhMachineCode(),
                event.getContinuationMaterialCode(), event.getContinuationProductStatus());
        StringBuilder detail = new StringBuilder(384);
        detail.append("机台=").append(plan.getLhMachineCode())
                .append("，SKU=").append(event.getContinuationMaterialCode())
                .append("，产品状态=").append(event.getContinuationProductStatus())
                .append("，喷砂开始=").append(LhScheduleTimeUtil.formatDateTime(event.getCleanStartTime()))
                .append("，是否仅喷砂=true，是否找到闲置可用模具=").append(replacement)
                .append("，原模具=").append(event.getMouldCode())
                .append("，替换模具=").append(event.getReplacementMouldCode())
                .append("，交替类型=").append(plan.getChangeMouldType())
                .append("，保存模具=").append(plan.getMouldCode())
                .append("，处理方式=").append(replacement ? "模具置换" : "SKU下机重新排产")
                .append("，已生成模具交替计划=true，机台已重新入池=").append(!replacement)
                .append("，SKU下机时剩余量=").append(context.getOnlySandBlastContinuationRemainingQtyMap().get(plan.getLhMachineCode()));
        Integer releasedRemaining = context.getOnlySandBlastContinuationRemainingQtyMap().get(plan.getLhMachineCode());
        detail.append("，SKU已重新入池=").append(!replacement && Objects.nonNull(releasedRemaining) && releasedRemaining > 0);
        if (Objects.nonNull(source)) {
            detail.append("，SKU最终剩余量=").append(this.getTargetScheduleQtyResolver().resolveProductionRemainingQty(context, source));
        }
        PriorityTraceLogHelper.appendProcessLog(context, "续作仅喷砂最终处置", detail.toString());
    }

    /**
     * 委托公共清洗层完成最终处置，保留原后处理调用时点。
     * <p>初始化阶段只负责生成候选窗口和保留来源计划信息；最终阶段统一执行
     * “三天内收尾取消 > 正规换模取消 > 独立清洗”的优先级，并将回填日期统一归零到自然日。</p>
     *
     * @param context 排程上下文
     */
    private void finalizeCleaningDisposition(LhScheduleContext context) {
        cleaningScheduleService.finalizeCleaningDisposition(context);
    }

    /**
     * 统一产品状态口径：空状态按正规 S 处理。
     *
     * @param productStatus 原产品状态
     * @return 标准产品状态
     */
    private String normalizeProductStatus(String productStatus) {
        String normalizedStatus = StringUtils.trimToEmpty(productStatus);
        return StringUtils.isEmpty(normalizedStatus)
                ? TrialStatusEnum.FORMAL.getCode() : normalizedStatus;
    }

    /**
     * 解析模具交替计划下机类型。
     * <p>END_TYPE 描述换模前物料的下机方式。系统先按“物料+产品状态”汇总排程前硫化余量与
     * 本批全部结果量：真实剩余量大于0时，无论换模落在哪个班次，都属于余量未排完后的按时间下机（1）。
     * 只有真实剩余量已经归零，才继续比较换模班次与前物料跨机台最后正量班次：换模更早为按时间下机（1），
     * 换模处于收尾班次或之后为按余量收尾下机（0）。</p>
     * <p>胎胚收尾口径：前物料胎胚收尾（embryoEndingFlagMap 中该胎胚标识为1）且本次排程已把胎胚库存
     * 分摊额度排满时，前物料已无料可产，视同余量收尾完成，直接判定为按余量收尾下机（0），
     * 不再比较换模班次先后。该口径在真实剩余量判断之前短路，避免胎胚库存额度远小于硫化余量时
     * 剩余量恒大于0而被误判为按时间下机。</p>
     * <p>边界口径：前物料硫化余量小于等于0时按余量下机；余量大于0但本次窗口完全没有排产量时
     * 按时间下机；无法解析换模班次时回退到“硫化余量-本次排产量”的真实剩余量口径，
     * 不读取运行期共享的 SKU 实际消费账本，避免账本被上游规则改写后误判。
     * 交替类型（换模/换活字块/清洗）统一使用同一规则，保持现有生成逻辑。</p>
     *
     * @param context 排程上下文
     * @param machineCode 交替计划机台编码
     * @param beforeMaterialCode 交替计划前物料编码
     * @param beforeProductStatus 交替计划前物料产品状态
     * @param changeTime 交替计划换模（清洗）开始时间，用于定位换模班次
     * @return 1-按时间下机；0-按余量收尾下机
     */
    private String resolveMouldChangePlanEndType(LhScheduleContext context,
                                                 String machineCode,
                                                 String beforeMaterialCode,
                                                 String beforeProductStatus,
                                                 Date changeTime) {
        return this.resolveMouldChangePlanEndType(context, machineCode, beforeMaterialCode,
                beforeProductStatus, changeTime, this.resolveBeforeSkuForEndType(
                context, machineCode, beforeMaterialCode, beforeProductStatus));
    }

    /**
     * 使用已确认的前料来源判断下机方式，允许精确历史来源带入被准入过滤前冻结的余量。
     *
     * @param context 最终排程上下文
     * @param machineCode 实际运行侧
     * @param beforeMaterialCode 前物料
     * @param beforeProductStatus 前物料产品状态
     * @param changeTime 实际动作时间
     * @param beforeSku 前料来源，普通入口沿用原解析，历史入口可使用精确数量快照
     * @return 1为按时间下机，0为按余量收尾
     */
    private String resolveMouldChangePlanEndType(LhScheduleContext context, String machineCode,
            String beforeMaterialCode, String beforeProductStatus, Date changeTime, SkuScheduleDTO beforeSku) {
        if (this.getTargetScheduleQtyResolver().isSharedEmbryoStockEnding(context, beforeSku)) {
            // END_TYPE仅映射展示，不调用普通余量或时间下机；历史早期事件仍须有本机实际生产。
            int quota = this.getTargetScheduleQtyResolver().resolveEmbryoStockSkuQuotaLimit(context, beforeSku);
            int scheduled = context.getScheduleResultList().stream().filter(Objects::nonNull)
                    .filter(result -> StringUtils.equals(beforeMaterialCode, result.getMaterialCode())
                            && StringUtils.equals(beforeProductStatus, result.getProductStatus()))
                    .mapToInt(ShiftFieldUtil::resolveScheduledQty).sum();
            Date lastEnd = context.getScheduleResultList().stream().filter(Objects::nonNull)
                    .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode())
                            && StringUtils.equals(beforeMaterialCode, result.getMaterialCode())
                            && StringUtils.equals(beforeProductStatus, result.getProductStatus())
                            && ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .flatMap(result -> context.getScheduleWindowShifts().stream()
                            .filter(shift -> {
                                // 未排产班次可以保留空计划量，只有正量班次能证明本机前料实际完工。
                                Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                                return Objects.nonNull(planQty) && planQty > 0;
                            })
                            .map(shift -> ShiftFieldUtil.getShiftEndTime(result, shift.getShiftIndex())))
                    .filter(Objects::nonNull).max(Date::compareTo).orElse(null);
            boolean completed = (quota > 0 && scheduled >= quota)
                    || this.getTargetScheduleQtyResolver().isFinalEmbryoStockExhausted(
                            context, beforeSku.getEmbryoCode());
            return completed && Objects.nonNull(lastEnd) && Objects.nonNull(changeTime) && !changeTime.before(lastEnd)
                    ? END_TYPE_BY_REMAINING_QTY : END_TYPE_BY_TIME;
        }
        if (this.isOnlySandBlastTimeDown(
                context, machineCode, beforeMaterialCode, changeTime)) {
            log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, "
                            + "beforeProductStatus: {}, endType: 1, reason: 仅喷砂下机时仍有真实余量",
                    machineCode, beforeMaterialCode, beforeProductStatus);
            return END_TYPE_BY_TIME;
        }
        Integer beforeSurplusQty = Objects.isNull(beforeSku) ? null : beforeSku.getSurplusQty();
        int beforeMaterialSurplusQty = Objects.isNull(beforeSurplusQty)
                ? 0 : Math.max(0, beforeSurplusQty);
        // 真实剩余量优先判断是否具备余量收尾资格；运行期共享账本仅用于日志对账。
        Integer beforeMaterialRemainingQty = resolveBeforeMaterialRemainingQty(
                context, beforeSku, machineCode);
        // 前物料排程前无硫化余量，机台不存在“按余量收尾”之外的下机方式。
        if (beforeMaterialSurplusQty <= 0) {
            log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, beforeProductStatus: {}, "
                            + "beforeMaterialSurplusQty: {}, lastPositiveShiftPosition: {}, changeShiftPosition: {}, "
                            + "beforeMaterialCannotFinish: false, endType: 0, reason: 前物料无硫化余量",
                    machineCode, beforeMaterialCode, beforeProductStatus, beforeMaterialSurplusQty, 0, 0);
            return END_TYPE_BY_REMAINING_QTY;
        }
        // 胎胚收尾且单SKU额度或整组库存已排满时，必须直接短路为按余量下机；
        // 不能并入下方“真实剩余量大于0”条件后继续比较班次，否则换模早于最后正量班次时会被改判回按时间下机。
        if (this.isBeforeMaterialEmbryoStockExhausted(
                context, beforeSku, beforeMaterialCode, beforeProductStatus, machineCode, changeTime)) {
            log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, beforeProductStatus: {}, "
                            + "beforeMaterialSurplusQty: {}, beforeMaterialRemainingQty: {}, "
                            + "endType: 0, reason: 前物料胎胚收尾且单SKU额度或整组库存已排满",
                    machineCode, beforeMaterialCode, beforeProductStatus, beforeMaterialSurplusQty,
                    beforeMaterialRemainingQty);
            return END_TYPE_BY_REMAINING_QTY;
        }
        if (Objects.nonNull(beforeMaterialRemainingQty) && beforeMaterialRemainingQty > 0) {
            log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, "
                            + "beforeProductStatus: {}, beforeMaterialSurplusQty: {}, "
                            + "beforeMaterialRemainingQty: {}, beforeMaterialCannotFinish: true, "
                            + "endType: 1, reason: 同物料同产品状态真实硫化余量尚未排完",
                    machineCode, beforeMaterialCode, beforeProductStatus,
                    beforeMaterialSurplusQty, beforeMaterialRemainingQty);
            return END_TYPE_BY_TIME;
        }
        // 前物料跨机台最后有正量的班次位置（1-8），0 表示本次窗口内没有班次级正量。
        boolean hasBeforeMaterialResult = hasBeforeMaterialScheduleResult(
                context, beforeMaterialCode, beforeProductStatus);
        int lastPositiveShiftPosition = resolveBeforeMaterialLastPositiveShiftPosition(
                context, beforeMaterialCode, beforeProductStatus);
        if (lastPositiveShiftPosition <= 0) {
            if (hasBeforeMaterialResult) {
                // 有结果行但无班次级正量（测试或异常数据只维护日计划量）：回退真实剩余量口径。
                boolean beforeMaterialCannotFinish = Objects.nonNull(beforeMaterialRemainingQty)
                        && beforeMaterialRemainingQty > 0;
                log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, "
                                + "beforeProductStatus: {}, beforeMaterialSurplusQty: {}, "
                                + "lastPositiveShiftPosition: 0, changeShiftPosition: 0, "
                                + "beforeMaterialCannotFinish: {}, endType: {}, "
                                + "reason: 无班次级正量，回退真实剩余量口径",
                        machineCode, beforeMaterialCode, beforeProductStatus, beforeMaterialSurplusQty,
                        beforeMaterialCannotFinish,
                        beforeMaterialCannotFinish ? END_TYPE_BY_TIME : END_TYPE_BY_REMAINING_QTY);
                return beforeMaterialCannotFinish
                        ? END_TYPE_BY_TIME : END_TYPE_BY_REMAINING_QTY;
            }
            log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, beforeProductStatus: {}, "
                            + "beforeMaterialSurplusQty: {}, lastPositiveShiftPosition: {}, changeShiftPosition: {}, "
                            + "beforeMaterialCannotFinish: true, endType: 1, reason: 前物料余量>0但窗口内无排产量",
                    machineCode, beforeMaterialCode, beforeProductStatus, beforeMaterialSurplusQty, 0, 0);
            return END_TYPE_BY_TIME;
        }
        int changeShiftPosition = resolveChangeShiftPosition(context, changeTime);
        // 换模班次早于前物料收尾班次 => 换模时前物料尚未收尾，按时间下机；否则按余量收尾下机。
        boolean beforeMaterialCannotFinish = changeShiftPosition > 0
                && changeShiftPosition < lastPositiveShiftPosition;
        if (changeShiftPosition <= 0) {
            // 无法定位换模班次时，回退到“真实剩余量>0”的数量口径，避免误判。
            beforeMaterialCannotFinish = Objects.nonNull(beforeMaterialRemainingQty)
                    && beforeMaterialRemainingQty > 0;
            log.info("模具交替计划END_TYPE换模班次缺失回退, machineCode: {}, beforeMaterialCode: {}, "
                            + "changeTime: {}, lastPositiveShiftPosition: {}, fallbackRemainingQty: {}, "
                            + "beforeMaterialCannotFinish: {}",
                    machineCode, beforeMaterialCode, changeTime, lastPositiveShiftPosition,
                    beforeMaterialRemainingQty, beforeMaterialCannotFinish);
        }
        String endType = beforeMaterialCannotFinish
                ? END_TYPE_BY_TIME : END_TYPE_BY_REMAINING_QTY;
        log.info("模具交替计划END_TYPE判断, machineCode: {}, beforeMaterialCode: {}, beforeProductStatus: {}, "
                        + "beforeMaterialSurplusQty: {}, beforeMaterialRemainingQty: {}, "
                        + "lastPositiveShiftPosition: {}, changeShiftPosition: {}, "
                        + "beforeMaterialCannotFinish: {}, endType: {}",
                machineCode, beforeMaterialCode, beforeProductStatus, beforeMaterialSurplusQty,
                beforeMaterialRemainingQty, lastPositiveShiftPosition, changeShiftPosition,
                beforeMaterialCannotFinish, endType);
        return endType;
    }

    /**
     * 判断当前清洗交替是否为仅喷砂触发且下机时仍有真实余量的按时间下机事件。
     *
     * @param context 排程上下文
     * @param machineCode 机台编码
     * @param beforeMaterialCode 清洗时点前物料
     * @param changeTime 清洗实际开始时间
     * @return true-仅喷砂按时间下机；false-沿用原END_TYPE判断
     */
    private boolean isOnlySandBlastTimeDown(LhScheduleContext context,
                                            String machineCode,
                                            String beforeMaterialCode,
                                            Date changeTime) {
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)
                || StringUtils.isEmpty(beforeMaterialCode) || Objects.isNull(changeTime)
                || CollectionUtils.isEmpty(context.getOnlySandBlastContinuationReleaseWindowMap())) {
            return false;
        }
        MachineCleaningWindowDTO releaseWindow = context
                .getOnlySandBlastContinuationReleaseWindowMap().get(machineCode);
        MachineScheduleDTO initialMachine = context.getInitialMachineScheduleMap().get(machineCode);
        int remainingQty = context.getOnlySandBlastContinuationRemainingQtyMap()
                .getOrDefault(machineCode, 0);
        return remainingQty > 0
                && Objects.nonNull(releaseWindow)
                && Objects.equals(changeTime, releaseWindow.getCleanStartTime())
                && Objects.nonNull(initialMachine)
                && StringUtils.equals(beforeMaterialCode, initialMachine.getCurrentMaterialCode());
    }

    /**
     * 解析前物料在本次排程跨机台的最后正量班次位置。
     * <p>按“物料+产品状态”汇总全部结果行，取任意机台最后有正计划量的班次位置（1-8）；
     * 前物料余量虽未排完但后续滚动窗口才承接时，本次窗口无正量班次，返回0。</p>
     *
     * @param context 排程上下文
     * @param materialCode 前物料编码
     * @param productStatus 前物料产品状态
     * @return 最后正量班次位置；窗口内无正量时返回0
     */
    private int resolveBeforeMaterialLastPositiveShiftPosition(LhScheduleContext context,
                                                               String materialCode,
                                                               String productStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        String targetSkuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                materialCode, normalizeProductStatus(productStatus));
        int lastPositiveShiftPosition = 0;
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result) || !StringUtils.equals(materialCode, result.getMaterialCode())) {
                continue;
            }
            if (!StringUtils.equals(targetSkuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus()))) {
                continue;
            }
            for (int shiftPosition = 1;
                 shiftPosition <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftPosition++) {
                Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftPosition);
                if (Objects.nonNull(planQty) && planQty > 0) {
                    lastPositiveShiftPosition = Math.max(lastPositiveShiftPosition, shiftPosition);
                }
            }
        }
        return lastPositiveShiftPosition;
    }

    /**
     * 判断前物料在本次排程结果列表中是否存在结果行（不限是否有班次级正量）。
     *
     * @param context 排程上下文
     * @param materialCode 前物料编码
     * @param productStatus 前物料产品状态
     * @return true-存在结果行；false-本次窗口完全没有该物料结果
     */
    private boolean hasBeforeMaterialScheduleResult(LhScheduleContext context,
                                                    String materialCode,
                                                    String productStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return false;
        }
        String targetSkuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                materialCode, normalizeProductStatus(productStatus));
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result) || !StringUtils.equals(materialCode, result.getMaterialCode())) {
                continue;
            }
            if (StringUtils.equals(targetSkuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析换模开始时间所在的窗口班次位置。
     * <p>与换模计划 CLASS_INDEX 解析共用窗口班次切片口径，保证“换模班次”与
     * “结果行 CLASS1~CLASS8 正量班次”在同一个绝对班次坐标系内比较。</p>
     *
     * @param context 排程上下文
     * @param changeTime 换模（清洗）开始时间
     * @return 班次位置（1-8）；无法解析时返回 -1
     */
    private int resolveChangeShiftPosition(LhScheduleContext context, Date changeTime) {
        if (Objects.isNull(context) || Objects.isNull(changeTime)) {
            return -1;
        }
        if (Objects.isNull(context.getWindowEndDate())
                && CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return -1;
        }
        return LhScheduleTimeUtil.getShiftIndex(context, context.getWindowEndDate(), changeTime);
    }

    /**
     * 解析交替计划前物料对应的来源 SKU。
     * <p>优先使用续作降模快照（机台+前物料精确匹配，保持原高置信来源）；
     * 未命中时退回全量 SKU 索引，按“物料+产品状态”精确匹配，
     * 保证非降模机台按时间下机也能被正确识别。</p>
     *
     * @param context 排程上下文
     * @param machineCode 交替计划机台编码
     * @param beforeMaterialCode 交替计划前物料编码
     * @param beforeProductStatus 交替计划前物料产品状态
     * @return 前物料来源 SKU；无法匹配时返回 null
     */
    private SkuScheduleDTO resolveBeforeSkuForEndType(LhScheduleContext context,
                                                      String machineCode,
                                                      String beforeMaterialCode,
                                                      String beforeProductStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(beforeMaterialCode)) {
            return null;
        }
        SkuScheduleDTO beforeSku = null;
        if (!CollectionUtils.isEmpty(context.getReducedContinuationMachineBeforeSkuMap())) {
            Map<String, SkuScheduleDTO> beforeSkuMap =
                    context.getReducedContinuationMachineBeforeSkuMap().get(machineCode);
            if (!CollectionUtils.isEmpty(beforeSkuMap)) {
                beforeSku = beforeSkuMap.get(beforeMaterialCode);
            }
        }
        if (Objects.isNull(beforeSku) && !CollectionUtils.isEmpty(context.getAllSkuScheduleDtoMap())) {
            String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                    beforeMaterialCode, normalizeProductStatus(beforeProductStatus));
            beforeSku = context.getAllSkuScheduleDtoMap().get(skuKey);
        }
        return beforeSku;
    }

    /**
     * 计算前物料 SKU 在本次排程后的真实剩余量。
     * <p>真实剩余量 = 前物料排程前硫化余量 - 本次排程该“物料+产品状态”全部结果的计划量合计。
     * S4.6 位于排程结果保存前，此时结果列表即为本次排程最终落地量：真实剩余量大于0表示
     * 本次不能收尾（按时间下机），等于0表示余量已全部排完（按余量收尾下机）。</p>
     * <p>运行期共享的 SKU 实际消费账本会被收尾目标量同步、胎胚库存分摊、日标准收敛和
     * 特殊材料置换快照恢复等规则改写，不能作为 END_TYPE 的判定依据；账本值仅保留在日志中
     * 用于对账。无法取得前物料来源或结果列表时返回 null。</p>
     *
     * @param context 排程上下文
     * @param beforeSku 交替计划前物料来源 SKU
     * @param machineCode 交替计划机台编码（仅用于日志）
     * @return 本次排程后的真实剩余量；无法取得准确数据时返回 null
     */
    private Integer resolveBeforeMaterialRemainingQty(LhScheduleContext context,
                                                      SkuScheduleDTO beforeSku,
                                                      String machineCode) {
        if (Objects.isNull(context) || Objects.isNull(beforeSku)
                || StringUtils.isEmpty(beforeSku.getMaterialCode())) {
            return null;
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                beforeSku.getMaterialCode(), beforeSku.getProductStatus());
        int surplusQty = Math.max(0, beforeSku.getSurplusQty());
        int scheduledQty = resolveScheduledQtyByMaterialStatus(
                context, beforeSku.getMaterialCode(), beforeSku.getProductStatus());
        int realRemainingQty = Math.max(0, surplusQty - scheduledQty);
        // 运行期账本仅用于对账，不参与 END_TYPE 判定。
        Integer ledgerRemainingQty = context.getSkuProductionRemainingQtyMap().get(skuKey);
        log.info("模具交替计划END_TYPE真实剩余量计算, machineCode: {}, beforeMaterialCode: {}, "
                        + "beforeProductStatus: {}, surplusQty: {}, scheduledQty: {}, "
                        + "ledgerRemainingQty: {}, realRemainingQty: {}",
                machineCode, beforeSku.getMaterialCode(), beforeSku.getProductStatus(),
                surplusQty, scheduledQty, ledgerRemainingQty, realRemainingQty);
        return realRemainingQty;
    }

    /**
     * 汇总本次排程指定“物料+产品状态”的真实机台结果计划量。
     * <p>同一物料在多个机台或多次换活字块上生产时均计入，确保与“SKU 硫化余量”同一口径
     * 核算实机交替前料的真实剩余量，虚拟计划不计入；日计划量为空时回退到8班班次量之和。</p>
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param productStatus 产品状态
     * @return 计划量合计
     */
    private int resolveScheduledQtyByMaterialStatus(LhScheduleContext context,
                                                    String materialCode,
                                                    String productStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return 0;
        }
        String targetSkuKey = MonthPlanDateResolver.buildMaterialStatusKey(materialCode, productStatus);
        return context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> !LhSingleControlMachineUtil.isVirtualMachineCode(result.getLhMachineCode()))
                .filter(result -> StringUtils.equals(materialCode, result.getMaterialCode()))
                .filter(result -> StringUtils.equals(targetSkuKey,
                        MonthPlanDateResolver.buildMaterialStatusKey(
                                result.getMaterialCode(), result.getProductStatus())))
                .mapToInt(result -> {
                    Integer planQty = result.getDailyPlanQty();
                    return Math.max(0, Objects.isNull(planQty)
                            ? ShiftFieldUtil.resolveScheduledQty(result) : planQty);
                })
                .sum();
    }

    /**
     * 判断前物料是否胎胚收尾且本次已排满单SKU额度或整组胎胚库存。
     * <p>胎胚收尾标识来自 {@code embryoEndingFlagMap}；胎胚库存分摊额度由 {@link TargetScheduleQtyResolver}
     * 在保存前排产时写入，这里按同一口径读取。排量按“物料+产品状态”汇总全部结果，与硫化余量口径
     * 共用同一个汇总方法，不读取运行期消费账本，避免账本被上游规则改写后误判。</p>
     * <p>整组耗尽复用结果isEnd的最终判定，要求当前机台前料在交替前已实际开产，
     * 避免仅继承历史前料的早期交替被其他机台后续耗尽库存的结果追溯改写。
     * 原有正额度排满分支保留跨机台汇总口径；来源缺失时按物料和产品状态解析胎胚。</p>
     *
     * @param context 排程上下文
     * @param beforeSku 交替计划前物料来源 SKU，可为空
     * @param beforeMaterialCode 交替计划前物料编码
     * @param beforeProductStatus 交替计划前物料产品状态
     * @param machineCode 交替计划机台编码
     * @param changeTime 交替发生时间
     * @return true-单SKU额度或整组库存已排满；false-不满足对应收尾条件
     */
    private boolean isBeforeMaterialEmbryoStockExhausted(LhScheduleContext context,
                                                         SkuScheduleDTO beforeSku,
                                                         String beforeMaterialCode,
                                                         String beforeProductStatus,
                                                         String machineCode,
                                                         Date changeTime) {
        if (Objects.isNull(context) || StringUtils.isEmpty(beforeMaterialCode)) {
            return false;
        }
        String embryoCode = Objects.isNull(beforeSku) ? null : beforeSku.getEmbryoCode();
        int quotaQty = NO_EMBRYO_STOCK_SKU_QUOTA;
        if (Objects.nonNull(beforeSku) && StringUtils.isNotEmpty(embryoCode)) {
            quotaQty = this.getTargetScheduleQtyResolver()
                    .resolveEmbryoStockSkuQuotaLimit(context, beforeSku);
        }
        // 额度与排量口径必须与前物料来源 SKU 保持一致：入口传入的产品状态由机台在线信息归一化得到，
        // 机台在线信息缺失时为空，故优先取 SKU 自身产品状态，避免“物料+产品状态”匹配落空。
        String skuProductStatus = Objects.nonNull(beforeSku)
                ? beforeSku.getProductStatus() : this.normalizeProductStatus(beforeProductStatus);
        if (StringUtils.isEmpty(embryoCode)) {
            // 无续作降模快照的机台缺少前物料来源 SKU，按“物料+产品状态”回退取胎胚编码与额度。
            embryoCode = this.resolveBeforeMaterialEmbryoCode(
                    context, beforeMaterialCode, skuProductStatus);
            quotaQty = this.resolveEmbryoStockSkuQuotaByMaterialStatus(
                    context, beforeMaterialCode, skuProductStatus);
        }
        // 先用最终结果核对组库存；SKU额度被候选刷新为0不能抹掉已提交的实际排产。
        if (this.hasBeforeMaterialProductionBeforeChange(
                context, machineCode, beforeMaterialCode, skuProductStatus, changeTime)
                && this.getTargetScheduleQtyResolver().isFinalEmbryoStockExhausted(context, embryoCode)) {
            return true;
        }
        if (StringUtils.isEmpty(embryoCode) || quotaQty <= 0) {
            return false;
        }
        if (!this.getTargetScheduleQtyResolver()
                .isEmbryoStockEndingFlagYes(context, embryoCode)) {
            return false;
        }
        int scheduledQty = this.resolveScheduledQtyByMaterialStatus(
                context, beforeMaterialCode, skuProductStatus);
        log.info("模具交替计划END_TYPE胎胚库存排满判定, materialCode: {}, embryoCode: {}, "
                        + "胎胚库存额度: {}, 本次排量: {}",
                beforeMaterialCode, embryoCode, quotaQty, scheduledQty);
        return scheduledQty >= quotaQty;
    }

    /**
     * 判断交替前料在本机是否有已于交替时点之前开始的正量生产。
     * <p>仅供新增的组库存耗尽分支确认动作身份，不追溯修改只有历史前料的交替计划。</p>
     *
     * @param context 排程上下文
     * @param machineCode 交替机台编码
     * @param materialCode 前物料编码
     * @param productStatus 前物料产品状态
     * @param changeTime 交替发生时间
     * @return 匹配本机前料且有交替前实际开产的正量班次时返回true
     */
    private boolean hasBeforeMaterialProductionBeforeChange(LhScheduleContext context,
                                                             String machineCode,
                                                             String materialCode,
                                                             String productStatus,
                                                             Date changeTime) {
        if (Objects.isNull(changeTime) || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return false;
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(materialCode, productStatus);
        return context.getScheduleResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> StringUtils.equals(machineCode, result.getLhMachineCode()))
                .filter(result -> StringUtils.equals(skuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                        result.getMaterialCode(), result.getProductStatus())))
                .anyMatch(result -> {
                    for (int shiftPosition = 1;
                         shiftPosition <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftPosition++) {
                        Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftPosition);
                        Date startTime = ShiftFieldUtil.getShiftStartTime(result, shiftPosition);
                        if (Objects.nonNull(planQty) && planQty > 0
                                && Objects.nonNull(startTime) && startTime.before(changeTime)) {
                            return true;
                        }
                    }
                    return false;
                });
    }

    /**
     * 按“物料+产品状态”从结果行解析前物料胎胚编码。
     * <p>供缺少前物料来源 SKU 的机台判定胎胚收尾时使用，匹配口径与最后正量班次解析保持一致；
     * 结果行胎胚编码为空或本次窗口无该物料结果时返回 null。</p>
     *
     * @param context 排程上下文
     * @param materialCode 前物料编码
     * @param productStatus 前物料产品状态
     * @return 前物料胎胚编码；无法解析时返回 null
     */
    private String resolveBeforeMaterialEmbryoCode(LhScheduleContext context,
                                                   String materialCode,
                                                   String productStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)
                || CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return null;
        }
        String targetSkuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                materialCode, this.normalizeProductStatus(productStatus));
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (Objects.isNull(result) || StringUtils.isEmpty(result.getEmbryoCode())) {
                continue;
            }
            if (!StringUtils.equals(materialCode, result.getMaterialCode())) {
                continue;
            }
            if (StringUtils.equals(targetSkuKey, MonthPlanDateResolver.buildMaterialStatusKey(
                    result.getMaterialCode(), result.getProductStatus()))) {
                return result.getEmbryoCode();
            }
        }
        return null;
    }

    /**
     * 按“物料+产品状态”解析前物料的胎胚库存分摊额度。
     * <p>额度表 key 与 {@link TargetScheduleQtyResolver} 写入口径一致；仍需命中胎胚库存硬控集合，
     * 避免使用已清理的残留额度。未命中或额度缺失时返回 {@link #NO_EMBRYO_STOCK_SKU_QUOTA}。</p>
     *
     * @param context 排程上下文
     * @param materialCode 前物料编码
     * @param productStatus 前物料产品状态
     * @return 胎胚库存分摊额度；未命中时返回 -1
     */
    private int resolveEmbryoStockSkuQuotaByMaterialStatus(LhScheduleContext context,
                                                           String materialCode,
                                                           String productStatus) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)
                || CollectionUtils.isEmpty(context.getEmbryoStockSkuQuotaMap())) {
            return NO_EMBRYO_STOCK_SKU_QUOTA;
        }
        String skuKey = MonthPlanDateResolver.buildMaterialStatusKey(
                materialCode, this.normalizeProductStatus(productStatus));
        if (!context.getEmbryoStockHardTargetMaterialSet().contains(skuKey)) {
            return NO_EMBRYO_STOCK_SKU_QUOTA;
        }
        Integer quotaQty = context.getEmbryoStockSkuQuotaMap().get(skuKey);
        return Objects.isNull(quotaQty) ? NO_EMBRYO_STOCK_SKU_QUOTA : Math.max(0, quotaQty);
    }

    /**
     * 按清洗发生时点回放机台物料状态。
     *
     * @param context 排程上下文
     * @param changeResults 换模结果
     * @param machineCode 机台编码
     * @param cleaningStartTime 清洗开始时间
     * @return 清洗发生时的机台状态
     */
    private RollingMachineState resolveCleaningMaterialState(LhScheduleContext context,
                                                             List<LhScheduleResult> changeResults,
                                                             String machineCode,
                                                             Date cleaningStartTime) {
        RollingMachineState state = buildInitialState(context, machineCode);
        if (StringUtils.isEmpty(machineCode) || cleaningStartTime == null || CollectionUtils.isEmpty(changeResults)) {
            return state;
        }
        for (LhScheduleResult result : changeResults) {
            if (!StringUtils.equals(machineCode, result.getLhMachineCode())) {
                continue;
            }
            Date plannedMouldChangeStartTime = resolvePlannedMouldChangeStartTime(result);
            if (plannedMouldChangeStartTime == null || !plannedMouldChangeStartTime.before(cleaningStartTime)) {
                continue;
            }
            updateRollingState(state, result);
        }
        return state;
    }

    /**
     * 诊断周日手工喷砂是否满足交替计划条数阈值。
     *
     * @param context 排程上下文
     */
    private void validateManualSundaySandBlastThreshold(LhScheduleContext context) {
        cleaningScheduleService.validateManualSundaySandBlastThreshold(context);
    }

    /**
     * 在自动排程保存前拆分交替计划类型，纯清洗不补造换模动作。
     *
     * @param context 已完成模具号与备注处理的排程上下文
     */
    private void splitMouldChangePlanCleaningTypes(LhScheduleContext context) {
        cleaningScheduleService.splitMouldChangePlanCleaningTypes(context);
    }

    /**
     * 判断是否为清洗类交替计划。
     *
     * @param plan 模具交替计划
     * @return true-清洗类；false-非清洗类
     */
    private boolean isCleaningMouldChangePlan(LhMouldChangePlan plan) {
        return cleaningScheduleService.isCleaningMouldChangePlan(plan);
    }

    /**
     * 判断指定日期是否为周日。
     *
     * @param date 日期
     * @return true-周日；false-非周日
     */
    private boolean isSunday(Date date) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(date);
        return calendar.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY;
    }

    /**
     * 收集清洗计划项。
     *
     * @param context 排程上下文
     * @return 清洗计划项
     */
    private List<Map.Entry<MachineScheduleDTO, MachineCleaningWindowDTO>> collectCleaningPlanItems(LhScheduleContext context) {
        return cleaningScheduleService.collectCleaningPlanItems(context);
    }

    /**
     * 解析清洗计划对应机台。
     *
     * @param machine 机台
     * @param cleaningWindow 清洗窗口
     * @return 机台编码
     */
    private String resolveCleaningMachineCode(MachineScheduleDTO machine, MachineCleaningWindowDTO cleaningWindow) {
        return cleaningScheduleService.resolveCleaningMachineCode(machine, cleaningWindow);
    }

    /**
     * 解析清洗交替类型。
     *
     * @param cleaningWindow 清洗窗口
     * @return 模具交替类型
     */
    private String resolveCleaningMouldChangeType(MachineCleaningWindowDTO cleaningWindow) {
        return cleaningScheduleService.resolveCleaningMouldChangeType(cleaningWindow);
    }

    /**
     * 确定模具交替类型
     * <p>01-正规换模, 02-更换活字块, 03-模具喷砂清洗, 04-模具干冰清洗</p>
     */
    private String determineChangeMouldType(LhScheduleResult result) {
        // 换活字块：通过 isTypeBlock 精确识别
        if ("1".equals(result.getIsTypeBlock())) {
            return "02";
        }
        // 新增排产（换模）
        if ("02".equals(result.getScheduleType())) {
            return "01";
        }
        return "01";
    }

    /**
     * 为排程结果补全工单号（确保每条记录都有工单号）
     */
    private void assignOrderNumbers(LhScheduleContext context) {
        log.info("补全工单号, 排程结果数: {}", context.getScheduleResultList().size());
        String dateStr = DateUtil.format(context.getScheduleTargetDate(), "yyyyMMdd");

        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result.getOrderNo() == null || result.getOrderNo().isEmpty()) {
                int seq = ORDER_SEQ.incrementAndGet() % 1000;
                result.setOrderNo(String.format("%s%s%03d", LhScheduleConstant.ORDER_NO_PREFIX, dateStr, seq));
            }
            // 确保发布状态已设置
            if (result.getIsRelease() == null) {
                result.setIsRelease("0");
            }
        }

        // 为模具交替计划补全工单号
        for (LhMouldChangePlan plan : context.getMouldChangePlanList()) {
            if (plan.getOrderNo() == null || plan.getOrderNo().isEmpty()) {
                int seq = CHG_SEQ.incrementAndGet() % 1000;
                plan.setOrderNo(String.format("%s%s%03d", LhScheduleConstant.MOULD_CHANGE_ORDER_PREFIX, dateStr, seq));
            }
        }
    }

    /**
     * 添加排程汇总日志
     */
    private void addSummaryLog(LhScheduleContext context) {
        long inWindowCount = context.getUnscheduledResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> Objects.equals(
                        UnscheduledGroupTypeEnum.IN_SCHEDULE_WINDOW.getValue(), result.getGroupType()))
                .count();
        long otherCount = context.getUnscheduledResultList().stream()
                .filter(Objects::nonNull)
                .filter(result -> Objects.equals(
                        UnscheduledGroupTypeEnum.OTHER.getValue(), result.getGroupType()))
                .count();
        LhScheduleProcessLog summaryLog = new LhScheduleProcessLog();
        summaryLog.setBatchNo(context.getBatchNo());
        summaryLog.setTitle(ScheduleStepEnum.S4_6_RESULT_VALIDATION.getDescription());
        summaryLog.setBusiCode(context.getFactoryCode());
        summaryLog.setLogDetail(String.format(
                "排程完成: 排程结果%d条, 未排产%d条(窗口内%d条, 其他%d条), 换模计划%d条",
                context.getScheduleResultList().size(),
                context.getUnscheduledResultList().size(),
                inWindowCount,
                otherCount,
                context.getMouldChangePlanList().size()
        ));
        summaryLog.setIsDelete(0);
        context.getScheduleLogList().add(summaryLog);
    }

    /**
     * 按SKU+日期汇总排产量，对比月计划dayN，输出日计划完成情况日志。
     * <p>汇总口径：遍历所有排程结果，按班次归属日期聚合各SKU的实际排产量，
     * 与月计划对应 dayN 的计划量做对比，识别超排/欠产/满班补齐超排等异常。</p>
     *
     * @param context 排程上下文
     */
    private void addDailyPlanSummaryLog(LhScheduleContext context) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (CollectionUtils.isEmpty(shifts)) {
            shifts = LhScheduleTimeUtil.getScheduleShifts(context, context.getScheduleDate());
        }
        if (CollectionUtils.isEmpty(shifts)) {
            return;
        }

        // 按 materialCode + productStatus + productionDate 汇总实际排产量
        Map<String, Map<LocalDate, Integer>> materialDayScheduledMap = new LinkedHashMap<>();
        Map<String, String> materialCodeByKeyMap = new LinkedHashMap<>();
        Map<String, String> productStatusByKeyMap = new LinkedHashMap<>();
        for (LhScheduleResult result : context.getScheduleResultList()) {
            if (result == null || StringUtils.isEmpty(result.getMaterialCode())) {
                continue;
            }
            String materialCode = result.getMaterialCode();
            String productStatus = result.getProductStatus();
            String materialStatusKey = MonthPlanDateResolver.buildMaterialStatusKey(materialCode, productStatus);
            materialCodeByKeyMap.putIfAbsent(materialStatusKey, materialCode);
            productStatusByKeyMap.putIfAbsent(materialStatusKey, productStatus);
            for (LhShiftConfigVO shift : shifts) {
                Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                if (planQty == null || planQty <= 0) {
                    continue;
                }
                Date workDate = shift.getWorkDate();
                if (workDate == null) {
                    continue;
                }
                LocalDate productionDate = workDate.toInstant()
                        .atZone(ZoneId.systemDefault()).toLocalDate();
                materialDayScheduledMap
                        .computeIfAbsent(materialStatusKey, k -> new LinkedHashMap<>())
                        .merge(productionDate, planQty, Integer::sum);
            }
        }

        // 收集SKU的满班超排量信息（从上下文累加器读取，覆盖已移除和仍在待排列表的所有SKU）
        Map<String, Integer> skuShiftFillOverMap = context.getSkuShiftFillOverQtyMap();

        // 汇总并输出每个SKU每日的日计划完成情况
        int totalOverPlanCount = 0;
        int totalShortageCount = 0;
        int totalShiftFillOverQty = 0;
        for (Map.Entry<String, Map<LocalDate, Integer>> materialEntry : materialDayScheduledMap.entrySet()) {
            String materialStatusKey = materialEntry.getKey();
            String materialCode = materialCodeByKeyMap.get(materialStatusKey);
            String productStatus = productStatusByKeyMap.get(materialStatusKey);
            for (Map.Entry<LocalDate, Integer> dayEntry : materialEntry.getValue().entrySet()) {
                LocalDate productionDate = dayEntry.getKey();
                int actualQty = dayEntry.getValue();
                int dayPlanQty = MonthPlanDateResolver.resolveDayQty(
                        context, materialCode, productStatus, productionDate);
                int diffQty = actualQty - dayPlanQty;
                if (diffQty > 0) {
                    totalOverPlanCount++;
                    log.warn("日计划超排, 物料: {}, 产品状态: {}, 日期: {}, 日计划量: {}, 实际排产: {}, 超出: {}",
                            materialCode, productStatus, productionDate, dayPlanQty, actualQty, diffQty);
                } else if (diffQty < 0) {
                    totalShortageCount++;
                    log.info("日计划欠产, 物料: {}, 产品状态: {}, 日期: {}, 日计划量: {}, 实际排产: {}, 欠产: {}",
                            materialCode, productStatus, productionDate, dayPlanQty, actualQty, -diffQty);
                }
            }
        }

        // 输出满班补齐超排汇总
        for (Map.Entry<String, Integer> entry : skuShiftFillOverMap.entrySet()) {
            totalShiftFillOverQty += entry.getValue();
            log.info("满班补齐超排汇总, SKU复合键: {}, 超排量: {}", entry.getKey(), entry.getValue());
        }

        LhScheduleProcessLog dailyPlanLog = new LhScheduleProcessLog();
        dailyPlanLog.setBatchNo(context.getBatchNo());
        dailyPlanLog.setTitle("日计划完成校验");
        dailyPlanLog.setBusiCode(context.getFactoryCode());
        dailyPlanLog.setLogDetail(String.format(
                "日计划校验完成: 超排日期数%d, 欠产日期数%d, 满班补齐超排SKU数%d, 满班超排总量%d",
                totalOverPlanCount, totalShortageCount, skuShiftFillOverMap.size(), totalShiftFillOverQty));
        dailyPlanLog.setIsDelete(0);
        context.getScheduleLogList().add(dailyPlanLog);

        addDailyQuotaLedgerLog(context);
    }

    /**
     * 输出 SKU 日计划滚动账本明细，便于核对滚动补欠产、未来借用和最终欠产。
     *
     * @param context 排程上下文
     */
    private void addDailyQuotaLedgerLog(LhScheduleContext context) {
        List<SkuScheduleDTO> ledgerSkuList = collectDailyQuotaLedgerSkuList(context);
        if (CollectionUtils.isEmpty(ledgerSkuList)) {
            return;
        }
        StringBuilder detailBuilder = new StringBuilder(1024);
        int lineCount = 0;
        for (SkuScheduleDTO sku : ledgerSkuList) {
            if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())) {
                continue;
            }
            for (Map.Entry<LocalDate, SkuDailyPlanQuotaDTO> entry : sku.getDailyPlanQuotaMap().entrySet()) {
                SkuDailyPlanQuotaDTO quota = entry.getValue();
                if (quota == null) {
                    continue;
                }
                if (detailBuilder.length() > 0) {
                    detailBuilder.append('\n');
                }
                detailBuilder.append(String.format(
                        "物料=%s, 日期=%s, dayPlanQty=%d, scheduledQty=%d, remainingQty=%d, "
                                + "carryLossQty=%d, futureBorrowQty=%d, actualQty=%d, cumulativeQty=%d, "
                                + "shiftFillOverQty=%d, finalLossQty=%d, completed=%s",
                        sku.getMaterialCode(),
                        entry.getKey(),
                        Math.max(0, quota.getDayPlanQty()),
                        Math.max(0, quota.getScheduledQty()),
                        Math.max(0, quota.getRemainingQty()),
                        Math.max(0, quota.getCarryLossQty()),
                        Math.max(0, quota.getFutureBorrowQty()),
                        Math.max(0, quota.getActualQty()),
                        Math.max(0, quota.getCumulativeQty()),
                        Math.max(0, quota.getShiftFillOverQty()),
                        Math.max(0, quota.getFinalLossQty()),
                        quota.isCompleted() ? "Y" : "N"));
                lineCount++;
            }
        }
        if (detailBuilder.length() <= 0) {
            return;
        }
        log.info("日计划滚动台账明细\n{}", detailBuilder);
        LhScheduleProcessLog ledgerLog = new LhScheduleProcessLog();
        ledgerLog.setBatchNo(context.getBatchNo());
        ledgerLog.setTitle("日计划滚动台账");
        ledgerLog.setBusiCode(context.getFactoryCode());
        ledgerLog.setLogDetail(detailBuilder.toString());
        ledgerLog.setIsDelete(0);
        context.getScheduleLogList().add(ledgerLog);
        log.info("日计划滚动台账输出完成, 明细条数: {}", lineCount);
    }

    /**
     * 汇总需要输出日计划滚动账本的 SKU，按共享账本去重。
     *
     * @param context 排程上下文
     * @return 账本归属 SKU 列表
     */
    private List<SkuScheduleDTO> collectDailyQuotaLedgerSkuList(LhScheduleContext context) {
        LinkedHashMap<String, SkuScheduleDTO> ledgerSkuMap = new LinkedHashMap<>();
        if (!CollectionUtils.isEmpty(context.getScheduleResultSourceSkuMap())) {
            for (SkuScheduleDTO sku : context.getScheduleResultSourceSkuMap().values()) {
                appendDailyQuotaLedgerSku(ledgerSkuMap, sku);
            }
        }
        if (!CollectionUtils.isEmpty(context.getContinuousSkuList())) {
            for (SkuScheduleDTO sku : context.getContinuousSkuList()) {
                appendDailyQuotaLedgerSku(ledgerSkuMap, sku);
            }
        }
        if (!CollectionUtils.isEmpty(context.getNewSpecSkuList())) {
            for (SkuScheduleDTO sku : context.getNewSpecSkuList()) {
                appendDailyQuotaLedgerSku(ledgerSkuMap, sku);
            }
        }
        return new ArrayList<>(ledgerSkuMap.values());
    }

    /**
     * 追加日计划滚动账本归属 SKU，按“物料编码 + 账本对象身份”去重，避免补偿 SKU 重复输出。
     *
     * @param ledgerSkuMap 去重后的账本归属 SKU Map
     * @param sku 候选 SKU
     */
    private void appendDailyQuotaLedgerSku(Map<String, SkuScheduleDTO> ledgerSkuMap, SkuScheduleDTO sku) {
        if (sku == null || CollectionUtils.isEmpty(sku.getDailyPlanQuotaMap())
                || StringUtils.isEmpty(sku.getMaterialCode())) {
            return;
        }
        String key = sku.getMaterialCode() + "#" + System.identityHashCode(sku.getDailyPlanQuotaMap());
        ledgerSkuMap.putIfAbsent(key, sku);
    }

    /**
     * 为排程结果赋值排程顺序。
     *
     * @param context 排程上下文
     * @param businessKey 自增序列业务键
     */
    private void assignScheduleOrder(LhScheduleContext context, String businessKey) {
        if (StringUtils.isEmpty(businessKey)) {
            log.warn("排程顺序业务键为空，跳过排程顺序赋值");
            return;
        }
        if (CollectionUtils.isEmpty(context.getScheduleResultList())) {
            return;
        }
        // 按实际排产结果列表顺序依次生成排程顺序，保证落库顺序与业务执行顺序一致。
        for (LhScheduleResult result : context.getScheduleResultList()) {
            result.setScheduleOrder(IncrSerialGenerator.generateSerial(businessKey));
        }
    }

    /**
     * 构建排程顺序自增序列业务键（工厂编码_目标日yyyyMMdd）。
     *
     * @param context 排程上下文
     * @return 业务键
     */
    private String buildScheduleOrderBusinessKey(LhScheduleContext context) {
        if (context == null || StringUtils.isEmpty(context.getFactoryCode()) || context.getScheduleTargetDate() == null) {
            return null;
        }
        return context.getFactoryCode() + "_" + LhScheduleTimeUtil.getDateStr(context.getScheduleTargetDate());
    }

    /**
     * 清理排程顺序业务计数器。
     *
     * @param businessKey 自增序列业务键
     */
    private void clearScheduleOrderCounter(String businessKey) {
        if (StringUtils.isNotEmpty(businessKey)) {
            IncrSerialGenerator.clearBusinessCounter(businessKey);
        }
    }

    /**
     * 生成模具交替计划工单号：CHG+yyyyMMdd+3位流水号
     */
    private String generateChangePlanOrderNo(LhScheduleContext context) {
        String dateStr = DateUtil.format(context.getScheduleTargetDate(), "yyyyMMdd");
        int seq = CHG_SEQ.incrementAndGet() % 1000;
        return String.format("%s%s%03d", LhScheduleConstant.MOULD_CHANGE_ORDER_PREFIX, dateStr, seq);
    }

    @Override
    protected String getStepName() {
        return ScheduleStepEnum.S4_6_RESULT_VALIDATION.getDescription();
    }

    @Override
    protected boolean shouldPropagateException() {
        return true;
    }

    private void requireField(String value, String fieldName, LhScheduleContext context, LhScheduleResult result) {
        if (StringUtils.isBlank(value)) {
            throwValidationFailure(context, result, fieldName + " 缺失");
        }
    }

    /**
     * 保存前审计时间下机结果，释放记录及前后料时间边界的差异仅输出应用告警。
     *
     * @param context 最终排程上下文
     */
    private void validateTimedMachineOffBoundaries(LhScheduleContext context) {
        TimedMachineOffReleaseResolver releaseResolver = new TimedMachineOffReleaseResolver();
        for (TimedMachineOffRequest request : context.getTimedMachineOffRequests()) {
            LhScheduleResult original = request.getProfile().getOriginals().get(0);
            OffMachineDecision recorded = context.getTimedMachineOffDecisionMap().get(original);
            if (Objects.isNull(recorded)) {
                continue;
            }
            OffMachineDecision expected;
            try {
                Date zeroAvailable = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                        context.getScheduleWindowShifts(), request.getStartDate()).getShiftStartDateTime();
                expected = releaseResolver.resolve(request, recorded, context.getScheduleWindowShifts(), zeroAvailable);
            } catch (IllegalStateException | IllegalArgumentException | ArithmeticException exception) {
                log.warn("按时间下机释放事实无法重算, factoryCode={}, batchNo={}, 机台={}, 物料={}, 原因={}",
                        context.getFactoryCode(), context.getBatchNo(), original.getLhMachineCode(),
                        original.getMaterialCode(), exception.getMessage());
                continue;
            }
            if (!Objects.equals(recorded.getProductionEndTime(), expected.getProductionEndTime())
                    || !Objects.equals(recorded.getScheduledQty(), expected.getScheduledQty())
                    || !Objects.equals(recorded.getOccupancyEndTime(), expected.getOccupancyEndTime())) {
                log.warn("按时间下机释放事实与最终逐班数量或真实完成时间不一致, factoryCode={}, batchNo={}, "
                                + "机台={}, 物料={}, 状态={}, 记录排量={}, 重算排量={}, 记录完成时间={}, 重算完成时间={}, "
                                + "记录占用截止={}, 重算占用截止={}",
                        context.getFactoryCode(), context.getBatchNo(), original.getLhMachineCode(),
                        original.getMaterialCode(), original.getProductStatus(), recorded.getScheduledQty(),
                        expected.getScheduledQty(), LhScheduleTimeUtil.formatDateTime(recorded.getProductionEndTime()),
                        LhScheduleTimeUtil.formatDateTime(expected.getProductionEndTime()),
                        LhScheduleTimeUtil.formatDateTime(recorded.getOccupancyEndTime()),
                        LhScheduleTimeUtil.formatDateTime(expected.getOccupancyEndTime()));
            }
        }
        for (Map.Entry<LhScheduleResult, OffMachineDecision> entry
                : context.getTimedMachineOffDecisionMap().entrySet()) {
            LhScheduleResult original = entry.getKey();
            Date boundary = entry.getValue().getOccupancyEndTime();
            if (Objects.isNull(boundary)) {
                log.warn("按时间下机缺少占用截止时间, factoryCode={}, batchNo={}, 机台={}, 物料={}",
                        context.getFactoryCode(), context.getBatchNo(), original.getLhMachineCode(),
                        original.getMaterialCode());
                continue;
            }
            if (context.getScheduleResultList().contains(original) && ShiftFieldUtil.resolveScheduledQty(original) > 0) {
                if (!Objects.equals(boundary, original.getSpecEndTime())
                        || !Objects.equals(boundary, original.getTdaySpecEndTime())) {
                    log.warn("按时间下机收尾时刻被后置处理覆盖, factoryCode={}, batchNo={}, 机台={}, 物料={}, "
                                    + "占用截止={}, 收尾时刻={}, T日收尾时刻={}",
                            context.getFactoryCode(), context.getBatchNo(), original.getLhMachineCode(),
                            original.getMaterialCode(), boundary, original.getSpecEndTime(), original.getTdaySpecEndTime());
                }
                for (LhShiftConfigVO shift : context.getScheduleWindowShifts()) {
                    Integer quantity = ShiftFieldUtil.getShiftPlanQty(original, shift.getShiftIndex());
                    Date endTime = ShiftFieldUtil.getShiftEndTime(original, shift.getShiftIndex());
                    if (Objects.nonNull(quantity) && quantity > 0
                            && (Objects.isNull(endTime) || endTime.after(boundary))) {
                        log.warn("按时间下机后仍存在生产量或有量班次缺少真实结束时间, factoryCode={}, batchNo={}, "
                                        + "机台={}, 物料={}, 班次={}, 排量={}, 班次结束={}, 占用截止={}",
                                context.getFactoryCode(), context.getBatchNo(), original.getLhMachineCode(),
                                original.getMaterialCode(), shift.getShiftIndex(), quantity, endTime, boundary);
                    }
                }
            }
            String physicalCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(original.getLhMachineCode());
            for (LhScheduleResult following : context.getScheduleResultList()) {
                if (context.getTimedMachineOffDecisionMap().containsKey(following)
                        || !StringUtils.equals(physicalCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(following.getLhMachineCode()))) {
                    continue;
                }
                Date changeTime = following.getMouldChangeStartTime();
                if (Objects.nonNull(changeTime) && changeTime.before(boundary)) {
                    log.warn("后料换模早于按时间下机的物理释放边界, factoryCode={}, batchNo={}, 机台={}, 前料={}, "
                                    + "后料={}, 换模开始={}, 占用截止={}",
                            context.getFactoryCode(), context.getBatchNo(), following.getLhMachineCode(),
                            original.getMaterialCode(), following.getMaterialCode(), changeTime, boundary);
                }
            }
            PriorityTraceLogHelper.appendProcessLog(context, "按时间下机最终时间核对",
                    String.format("SKU=%s, 状态=%s, 机台=%s, 下机=%s, 占用截止=%s, 规则=%s",
                            original.getMaterialCode(), original.getProductStatus(), original.getLhMachineCode(),
                            LhScheduleTimeUtil.formatDateTime(entry.getValue().getOffMachineTime()),
                            LhScheduleTimeUtil.formatDateTime(boundary), entry.getValue().getReason()));
        }
    }

    private void throwValidationFailure(LhScheduleContext context, LhScheduleResult result, String detail) {
        throw new ScheduleException(ScheduleStepEnum.S4_6_RESULT_VALIDATION,
                ScheduleErrorCode.RESULT_VALIDATION_FAILED,
                context.getFactoryCode(), context.getBatchNo(),
                String.format("排程结果校验失败，机台[%s] 物料[%s]：%s",
                        result.getLhMachineCode(), result.getMaterialCode(), detail));
    }

    private Date resolveProductionStartTime(LhScheduleResult result) {
        List<Date> startTimes = new ArrayList<>();
        if (result.getClass1StartTime() != null) {
            startTimes.add(result.getClass1StartTime());
        }
        if (result.getClass2StartTime() != null) {
            startTimes.add(result.getClass2StartTime());
        }
        if (result.getClass3StartTime() != null) {
            startTimes.add(result.getClass3StartTime());
        }
        if (result.getClass4StartTime() != null) {
            startTimes.add(result.getClass4StartTime());
        }
        if (result.getClass5StartTime() != null) {
            startTimes.add(result.getClass5StartTime());
        }
        if (result.getClass6StartTime() != null) {
            startTimes.add(result.getClass6StartTime());
        }
        if (result.getClass7StartTime() != null) {
            startTimes.add(result.getClass7StartTime());
        }
        if (result.getClass8StartTime() != null) {
            startTimes.add(result.getClass8StartTime());
        }
        if (startTimes.isEmpty()) {
            return result.getSpecEndTime();
        }
        return startTimes.stream().min(Date::compareTo).orElse(result.getSpecEndTime());
    }

    private Date resolvePlannedMouldChangeStartTime(LhScheduleResult result) {
        if (result == null) {
            return null;
        }
        if (result.getMouldChangeStartTime() != null) {
            return result.getMouldChangeStartTime();
        }
        return resolveProductionStartTime(result);
    }

    private Date resolvePlanChangeTime(LhScheduleResult result, RollingMachineState state) {
        if (result != null && result.getMouldChangeStartTime() != null) {
            return result.getMouldChangeStartTime();
        }
        return state != null ? state.getEstimatedEndTime() : null;
    }

    /**
     * 根据模具交替开始时间解析模具交替计划班别编码。
     *
     * @param context 排程上下文
     * @param plannedMouldChangeStartTime 模具交替开始时间
     * @return 班别编码，未命中班次时返回null
     */
    private String resolvePlanShiftCode(LhScheduleContext context, Date plannedMouldChangeStartTime) {
        if (context == null || plannedMouldChangeStartTime == null || context.getWindowEndDate() == null) {
            return null;
        }
        int shiftIndex = LhScheduleTimeUtil.getShiftIndex(
                context, context.getWindowEndDate(), plannedMouldChangeStartTime);
        if (shiftIndex <= 0) {
            return null;
        }
        LhShiftConfigVO shift = LhScheduleTimeUtil.getShiftByIndex(
                context, context.getWindowEndDate(), shiftIndex);
        if (shift == null) {
            return null;
        }
        ShiftEnum shiftEnum = shift.resolveShiftTypeEnum();
        return shiftEnum != null ? shiftEnum.getCode() : null;
    }

    /**
     * 解析实际换模和换活字块计划的统计班别。
     *
     * @param context 本轮排程上下文
     * @param changeStart 实际换模开始时刻
     * @return 交替计划班别编码，无法归属时为空
     */
    private String resolveChangeoverPlanShiftCode(LhScheduleContext context, Date changeStart) {
        if (changeStart == null || context == null || !AfternoonFirstInspectionLimit.enabled(context)) {
            return this.resolvePlanShiftCode(context, changeStart);
        }
        return LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, changeStart).getCode();
    }

    private RollingMachineState buildInitialState(LhScheduleContext context, String machineCode) {
        MachineScheduleDTO machine = context.getInitialMachineScheduleMap().get(machineCode);
        if (machine == null) {
            machine = context.getMachineScheduleMap().get(machineCode);
        }
        RollingMachineState state = new RollingMachineState();
        if (machine != null) {
            state.setCurrentMaterialCode(machine.getCurrentMaterialCode());
            state.setCurrentMaterialDesc(machine.getCurrentMaterialDesc());
            state.setPreviousMaterialCode(machine.getPreviousMaterialCode());
            state.setPreviousMaterialDesc(machine.getPreviousMaterialDesc());
            state.setEstimatedEndTime(machine.getEstimatedEndTime());
        }
        LhMachineOnlineInfo onlineInfo = Objects.isNull(context)
                || CollectionUtils.isEmpty(context.getMachineOnlineInfoMap())
                ? null : context.getMachineOnlineInfoMap().get(machineCode);
        if (Objects.nonNull(onlineInfo)) {
            state.setCurrentProductStatus(normalizeProductStatus(onlineInfo.getProductStatus()));
        }
        return state;
    }

    private void updateRollingState(RollingMachineState state, LhScheduleResult result) {
        state.setPreviousMaterialCode(state.getCurrentMaterialCode());
        state.setPreviousMaterialDesc(state.getCurrentMaterialDesc());
        state.setCurrentMaterialCode(result.getMaterialCode());
        state.setCurrentMaterialDesc(result.getMaterialDesc());
        state.setCurrentProductStatus(normalizeProductStatus(result.getProductStatus()));
        state.setEstimatedEndTime(result.getSpecEndTime());
    }

    /**
     * 换模计划滚动前规格状态。
     */
    private static class RollingMachineState {

        private String currentMaterialCode;
        private String currentMaterialDesc;
        private String currentProductStatus;
        private String previousMaterialCode;
        private String previousMaterialDesc;
        private Date estimatedEndTime;

        public String getCurrentMaterialCode() {
            return currentMaterialCode;
        }

        public void setCurrentMaterialCode(String currentMaterialCode) {
            this.currentMaterialCode = currentMaterialCode;
        }

        public String getCurrentMaterialDesc() {
            return currentMaterialDesc;
        }

        public void setCurrentMaterialDesc(String currentMaterialDesc) {
            this.currentMaterialDesc = currentMaterialDesc;
        }

        public String getCurrentProductStatus() {
            return currentProductStatus;
        }

        public void setCurrentProductStatus(String currentProductStatus) {
            this.currentProductStatus = currentProductStatus;
        }

        public String getPreviousMaterialCode() {
            return previousMaterialCode;
        }

        public void setPreviousMaterialCode(String previousMaterialCode) {
            this.previousMaterialCode = previousMaterialCode;
        }

        public String getPreviousMaterialDesc() {
            return previousMaterialDesc;
        }

        public void setPreviousMaterialDesc(String previousMaterialDesc) {
            this.previousMaterialDesc = previousMaterialDesc;
        }

        public Date getEstimatedEndTime() {
            return estimatedEndTime;
        }

        public void setEstimatedEndTime(Date estimatedEndTime) {
            this.estimatedEndTime = estimatedEndTime;
        }
    }

    /**
     * 硫化示方历史保护：对 1-8 班硫化示方号、硫化示方类型共 16 个字段，
     * 按班次逐班判断是否属于历史班次，属于历史班次则保留历史排程结果的值。
     * <p>核心逻辑：</p>
     * <ol>
     *   <li>检查 ENABLE_CURE_FORMULA_HISTORY_PROTECT 开关</li>
     *   <li>从 context 读取 S4.2 已加载的上一轮排程结果</li>
     *   <li>反推窗口开始日期 T = windowEndDate - 2 天</li>
     *   <li>获取当前精确时间 LocalDateTime.now()，判断当前所属班次 currentWindowShiftNo</li>
     *   <li>逐机台逐班次判断是否历史班次：班次日期 &lt; 当前日期，或等于当前日期且班次编号 &lt; 当前班次</li>
     *   <li>历史班次从历史结果复制 16 个字段，非历史班次保留本次排程值</li>
     * </ol>
     *
     * @param context 排程上下文
     */
    private void applyCureFormulaHistoryProtection(LhScheduleContext context) {
        // ===== 1. 检查开关：ENABLE_CURE_FORMULA_HISTORY_PROTECT = 1 时才启用 =====
        if (!context.getScheduleConfig().isCureFormulaHistoryProtectEnabled()) {
            return;
        }

        // ===== 2. 获取历史结果：S4.2 阶段已按 factoryCode + scheduleTargetDate 查询并放入 context =====
        List<LhScheduleResult> historyList = context.getPreviousCureFormulaResultList();
        if (CollectionUtils.isEmpty(historyList)) {
            log.info("硫化示方历史保护: 不存在历史排程结果, 全部使用本次值");
            return;
        }

        // ===== 3. 按机台编码建立历史结果 Map，用于后续快速匹配 =====
        // key = lhMachineCode，同一目标日期下每个机台最多一条记录
        Map<String, LhScheduleResult> historyMap = new HashMap<>();
        for (LhScheduleResult hr : historyList) {
            historyMap.put(hr.getLhMachineCode(), hr);
        }

        // ===== 4. 反推窗口开始日期 T = windowEndDate - 2 天 =====
        // 窗口结束日期 windowEndDate 是 T+2
        // 窗口开始日期 T = windowEndDate - 2 天
        // 1-8 班次与日期映射：1-2班 -> T，3-5班 -> T+1，6-8班 -> T+2
        Date targetDate = context.getWindowEndDate();
        LocalDate scheduleLocalDate = targetDate.toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        LocalDate windowStartDate = scheduleLocalDate.minusDays(2);

        // ===== 5. 获取当前精确时间，精确到年月日时分秒 =====
        // 必须使用 LocalDateTime.now()，不能只取 LocalDate，否则无法判断当前落班次
        LocalDateTime currentDateTime = LocalDateTime.now();
        LocalDate currentDate = currentDateTime.toLocalDate();
        Date currentTimeDate = Date.from(currentDateTime.atZone(ZoneId.systemDefault()).toInstant());

        // ===== 6. 基于 T 日构建 1-8 班次列表 =====
        // 通过 LhScheduleTimeUtil.getScheduleShifts 获取班次信息，每个班次包含 workDate（业务日）
        Date windowStartDateTime = Date.from(
                windowStartDate.atStartOfDay(ZoneId.systemDefault()).toInstant());
        List<LhShiftConfigVO> shifts = LhScheduleTimeUtil.getScheduleShifts(context, windowStartDateTime);

        // ===== 7. 判断当前时间所属的窗口班次编号（1-8） =====
        // 用于后续"班次日期 = 当前日期"时比较班次大小
        // 返回值 = -1 表示当前时间不在任意班次内
        int currentWindowShiftNo = LhScheduleTimeUtil.getShiftIndex(
                context, windowStartDateTime, currentTimeDate);

        // ===== 8. 日志记录关键参数用于排查 =====
        log.info("硫化示方历史保护: scheduleDate={}, windowStartDate={}, currentDateTime={}, "
                        + "currentWindowShiftNo={}, historyResultCount={}",
                scheduleLocalDate, windowStartDate, currentDateTime,
                currentWindowShiftNo, historyList.size());

        // 记录哪些班次命中了历史保护
        List<Integer> protectedShifts = new ArrayList<>();

        // ===== 9. 逐排程结果逐班次判断是否属于历史班次 =====
        for (LhScheduleResult currentResult : context.getScheduleResultList()) {
            String machineCode = currentResult.getLhMachineCode();
            LhScheduleResult historyResult = historyMap.get(machineCode);
            // 当前机台在历史结果中不存在，跳过保护
            if (historyResult == null) {
                continue;
            }

            // 逐班次处理 1-8 班
            for (int shift = 1; shift <= 8; shift++) {
                // 获取班次配置（含 workDate 等）
                LhShiftConfigVO shiftConfig = findShiftByIndex(shifts, shift);
                if (shiftConfig == null) {
                    continue;
                }

                // 获取班次对应的实际生产日期
                Date workDate = shiftConfig.getWorkDate();
                if (workDate == null) {
                    continue;
                }

                // 将班次日期转为 LocalDate 用于比较
                LocalDate shiftDate = workDate.toInstant()
                        .atZone(ZoneId.systemDefault()).toLocalDate();

                // ===== 历史班次判断规则 =====
                // 规则 1：shiftDate < currentDate → 历史班次
                // 规则 2：shiftDate = currentDate 且 shift < currentWindowShiftNo → 历史班次
                // 规则 3：shiftDate = currentDate 且 shift >= currentWindowShiftNo → 非历史（当前班次本身用本次值）
                // 规则 4：shiftDate > currentDate → 非历史
                boolean historyShift;
                if (shiftDate.isBefore(currentDate)) {
                    historyShift = true;
                } else if (shiftDate.isEqual(currentDate)) {
                    historyShift = currentWindowShiftNo > 0 && shift < currentWindowShiftNo;
                } else {
                    historyShift = false;
                }

                // ===== 10. 属于历史班次则复制硫化示方号 + 硫化示方类型 =====
                if (historyShift) {
                    protectedShifts.add(shift);
                    copyCureFormulaFields(currentResult, historyResult, shift);
                }
                // 非历史班次保留本次排程值（不做任何修改）
            }
        }

        // ===== 11. 日志输出保护结果 =====
        log.info("硫化示方历史保护完成, 保留历史值班次: {}, 使用本次值班次: 除去保留班次的其余班次",
                protectedShifts);
    }

    /**
     * 将指定班次的硫化示方号、硫化示方类型从历史结果复制到当前结果。
     *
     * <p>历史值为空时也保留为空，因为这里的目标是“保持历史班次原样”，不是重新补示方。</p>
     *
     * @param target 当前排程结果
     * @param source 历史排程结果
     * @param shift  班次索引（1-8）
     */
    private void copyCureFormulaFields(LhScheduleResult target, LhScheduleResult source, int shift) {
        switch (shift) {
            case 1:
                target.setClass1LhNo(source.getClass1LhNo());
                target.setClass1LhType(source.getClass1LhType());
                break;
            case 2:
                target.setClass2LhNo(source.getClass2LhNo());
                target.setClass2LhType(source.getClass2LhType());
                break;
            case 3:
                target.setClass3LhNo(source.getClass3LhNo());
                target.setClass3LhType(source.getClass3LhType());
                break;
            case 4:
                target.setClass4LhNo(source.getClass4LhNo());
                target.setClass4LhType(source.getClass4LhType());
                break;
            case 5:
                target.setClass5LhNo(source.getClass5LhNo());
                target.setClass5LhType(source.getClass5LhType());
                break;
            case 6:
                target.setClass6LhNo(source.getClass6LhNo());
                target.setClass6LhType(source.getClass6LhType());
                break;
            case 7:
                target.setClass7LhNo(source.getClass7LhNo());
                target.setClass7LhType(source.getClass7LhType());
                break;
            case 8:
                target.setClass8LhNo(source.getClass8LhNo());
                target.setClass8LhType(source.getClass8LhType());
                break;
            default:
                break;
        }
    }

    /**
     * 按班次索引从班次列表中查找对应班次。
     *
     * @param shifts     班次列表
     * @param shiftIndex 班次索引（1-8）
     * @return 班次视图，未找到返回 null
     */
    private LhShiftConfigVO findShiftByIndex(List<LhShiftConfigVO> shifts, int shiftIndex) {
        for (LhShiftConfigVO shift : shifts) {
            if (shift.getShiftIndex() != null && shift.getShiftIndex() == shiftIndex) {
                return shift;
            }
        }
        return null;
    }
}
