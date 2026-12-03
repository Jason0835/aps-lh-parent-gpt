package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.component.StructureEarlyProductionAdmission;
import com.zlt.aps.lh.component.EmbryoEndingStructureMachineExemptionPolicy;
import com.zlt.aps.lh.component.StructureMinMachineRetentionService;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 新增结构物理机台上限统一准入计算器。
 *
 * <p>普通新增、续作加机台和普通结构提前生产统一按生产占用班次所属业务日读取结构机台上限，
 * 普通结构提前生产按实际在机数判断，其他候选沿用有效配额。精确历史交替后料、试制和量试豁免普通结构上限，
 * 仍按真实占用计入在机统计；豁免不改变资源、首检及结构切换专用名额。结构切换在提前生产和后续正常资源
 * 竞争阶段由切换策略在首两班执行专用名额、后续班复核实际日结构上限；结构收尾提前生产沿用专用准入。计算过程只读，不修改结构索引、排程结果、候选运行态或资源账本。</p>
 *
 * <p>预演阶段仅按“结构+正式目标班次”缓存统计快照，禁止缓存Machine×SKU时间计划；
 * 正式提交使用无缓存复核，兼顾候选扫描性能和提交时点业务正确性。</p>
 *
 * @author APS
 * @date 2026/10/14
 */
@Slf4j
@Component
public class StructureMachineLimitAdmissionService {

    /** 班次边界收尾和物理机台去重统一入口 */
    @Resource
    private StructureMinMachineRetentionService structureMinMachineRetentionService;

    /**
     * 按最终有效结构配额判断全空班新增一台物理机是否会超限，供班次展示使用。
     *
     * @param context 最终排程上下文及结构在机索引
     * @param sku 实际普通新增后料
     * @param shift 待展示的全空班次
     * @param physicalMachineCode 后料所在的物理机台编码
     * @return 该机台需要新增名额且会超过当班有效上限时返回 true
     */
    public static boolean exceedsFinalEmptyShiftLimit(LhScheduleContext context, SkuScheduleDTO sku,
            LhShiftConfigVO shift, String physicalMachineCode) {
        if (context.getStructureShiftInMachineIndex() == null || shift.getWorkDate() == null
                || sku == null || StringUtils.isBlank(sku.getStructureName())
                || PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)
                || StructureSwitchSchedulingPolicy.shouldSkipNormalStructureShiftLimit(
                        context, sku, DailySchedulePhase.NORMAL_RESOURCE_COMPETITION, null)
                || isEmbryoEndingExempt(context, sku, shift)) {
            return false;
        }
        LocalDate businessDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        int limit = context.getStructurePlanMachineCount(businessDate, sku.getStructureName());
        if (limit <= 0) {
            return false;
        }
        Set<String> effectiveMachines = context.getStructureShiftInMachineIndex()
                .resolveInMachinePhysicalCodes(sku.getStructureName(), shift.getShiftIndex());
        return !effectiveMachines.contains(physicalMachineCode) && effectiveMachines.size() >= limit;
    }

    /**
     * 计算当前Machine×SKU生产占用班次的结构机台上限准入结果。
     *
     * @param context 排程上下文
     * @param phase 当前排程阶段
     * @param sku 当前SKU
     * @param earlyProductionDecision 当前提前生产准入结论；非提前生产阶段传null
     * @param formalTargetShift 生产占用班次；计件首检存在时为首检开始班次
     * @param machineCode 候选机台编码
     * @param originalPoolDate SKU原始候选池日期
     * @param roundCache 当前运行态版本轻量缓存；正式提交传null
     * @return 只读结构准入结果
     */
    public StructureMachineLimitDecision evaluate(
            LhScheduleContext context,
            DailySchedulePhase phase,
            SkuScheduleDTO sku,
            EarlyProductionDecision earlyProductionDecision,
            LhShiftConfigVO formalTargetShift,
            String machineCode,
            LocalDate originalPoolDate,
            NewSpecProposalRoundCache roundCache) {
        return this.evaluate(
                context, phase, sku, earlyProductionDecision,
                formalTargetShift, null, machineCode,
                originalPoolDate, roundCache);
    }

    /**
     * 按首检或正式生产实际占用时刻计算结构机台上限准入结果。
     * 精确历史交替后料、试制量试和成型收尾后的匹配SKU按各自规则豁免数量上限，
     * 普通结构内提前生产按实际物理机台去重，成型收尾机台仍计入其他候选的占用数。
     * 历史交替只免数量比较，必要班次、机台及统计索引仍须完整。
     *
     * @param context 排程上下文
     * @param phase 当前排程阶段
     * @param sku 当前SKU
     * @param earlyProductionDecision 当前提前生产准入结论
     * @param formalTargetShift 生产占用班次
     * @param productionOccupationStartTime 首检或正式生产实际占用开始时刻
     * @param machineCode 候选机台编码
     * @param originalPoolDate SKU原始候选池日期
     * @param roundCache 当前运行态版本轻量缓存
     * @return 只读结构准入结果
     */
    public StructureMachineLimitDecision evaluate(
            LhScheduleContext context,
            DailySchedulePhase phase,
            SkuScheduleDTO sku,
            EarlyProductionDecision earlyProductionDecision,
            LhShiftConfigVO formalTargetShift,
            Date productionOccupationStartTime,
            String machineCode,
            LocalDate originalPoolDate,
            NewSpecProposalRoundCache roundCache) {
        if (Objects.isNull(sku) || StringUtils.isEmpty(sku.getStructureName())) {
            return this.buildDecision(
                    false, true, phase, null, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, 0, "SKU无结构信息，不执行结构机台上限约束");
        }
        if (StructureSwitchSchedulingPolicy.shouldSkipNormalStructureShiftLimit(
                context, sku, phase, earlyProductionDecision)) {
            return this.buildDecision(
                    false, true, phase, null, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, 0,
                    "结构切换专用逐班名额或结构收尾提前生产不执行普通结构班次机台数门禁");
        }
        if (Objects.isNull(context) || Objects.isNull(formalTargetShift)
                || Objects.isNull(formalTargetShift.getShiftIndex())
                || Objects.isNull(formalTargetShift.getWorkDate())
                || StringUtils.isEmpty(machineCode)) {
            return this.buildDecision(
                    true, false, phase, null, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, 0,
                    "正式开产班次、班次业务日期或候选机台缺失", StructureLimitRejectionCode.MISSING_SHIFT);
        }
        LocalDate businessDate = formalTargetShift.getWorkDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate();
        int structureMachineLimit = context.getStructurePlanMachineCount(
                businessDate, sku.getStructureName());
        if (PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)) {
            // 与原机台续作一致，试制量试不等待普通结构名额，但提交后仍登记真实在机占用。
            if (log.isInfoEnabled()) {
                log.info("试制量试结构机台上限豁免, factoryCode: {}, batchNo: {}, businessDate: {}, "
                                + "materialCode: {}, productStatus: {}, constructionStage: {}, structureName: {}, "
                                + "machineCode: {}, physicalMachineCode: {}, shiftIndex: {}, "
                                + "structureMachineLimit: {}, actualMachineCount: {}",
                        context.getFactoryCode(), context.getBatchNo(), businessDate,
                        sku.getMaterialCode(), sku.getProductStatus(), sku.getConstructionStage(),
                        sku.getStructureName(), machineCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                        formalTargetShift.getShiftIndex(), structureMachineLimit,
                        Objects.isNull(context.getStructureShiftInMachineIndex()) ? null
                                : context.getStructureShiftInMachineIndex().resolveRawInMachinePhysicalCodes(
                                        sku.getStructureName(), formalTargetShift.getShiftIndex()).size());
            }
            return this.buildDecision(
                    false, true, phase, businessDate, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, structureMachineLimit,
                    "试制量试豁免普通结构硫化机台数上限，仍计入实际在机统计");
        }
        if (isEmbryoEndingExempt(context, sku, formalTargetShift)) {
            StructureEarlyProductionAdmission exemptStatistics = structureMinMachineRetentionService
                    .resolveEffectiveStructureMachineStatistics(context, sku.getStructureName(), formalTargetShift);
            if (log.isInfoEnabled()) {
                log.info("成型收尾SKU结构配额准入豁免, factoryCode: {}, batchNo: {}, businessDate: {}, shiftIndex: {}, "
                                + "structureName: {}, productStatus: {}, embryoCode: {}, materialCode: {}, "
                                + "machineCode: {}, endingShifts: {}",
                        context.getFactoryCode(), context.getBatchNo(), businessDate, formalTargetShift.getShiftIndex(),
                        sku.getStructureName(), sku.getProductStatus(),
                        sku.getEmbryoCode(), sku.getMaterialCode(), machineCode,
                        EmbryoEndingStructureMachineExemptionPolicy.resolveEndingShifts(
                                context, sku.getEmbryoCode()));
            }
            // 只豁免数量门禁，既有结构资格、实际资源、首检和生产时间轴仍由原链路校验。
            return this.buildDecision(true, true, phase, businessDate, formalTargetShift, machineCode,
                    sku, originalPoolDate, exemptStatistics, structureMachineLimit, "成型胎胚收尾后同胎胚同结构不占机台配额");
        }
        LhMouldChangePlan previousAlternatePlan = PreviousAlternateStructureLimitExemptionPolicy
                .resolvePlan(context, sku, machineCode);
        if (structureMachineLimit <= 0 && Objects.isNull(previousAlternatePlan)) {
            return this.buildDecision(
                    true, false, phase, businessDate, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, structureMachineLimit,
                    "正式开产业务日无有效结构计划硫化机台数", StructureLimitRejectionCode.NO_STRUCTURE_PLAN);
        }
        if (Objects.isNull(context.getStructureShiftInMachineIndex())) {
            return this.buildDecision(
                    true, false, phase, businessDate, formalTargetShift, machineCode,
                    sku, originalPoolDate, null, structureMachineLimit,
                    "结构班次在机索引未初始化", StructureLimitRejectionCode.MISSING_INDEX);
        }
        String statisticsKey = this.buildStatisticsKey(
                sku.getStructureName(), formalTargetShift.getShiftIndex());
        StructureEarlyProductionAdmission statistics = Objects.isNull(roundCache)
                ? null : roundCache.getStructureMachineStatistics(statisticsKey);
        if (Objects.isNull(statistics)) {
            statistics = structureMinMachineRetentionService
                    .resolveEffectiveStructureMachineStatistics(
                            context, sku.getStructureName(), formalTargetShift);
            if (Objects.nonNull(roundCache)) {
                roundCache.putStructureMachineStatistics(statisticsKey, statistics);
            }
        }
        Set<String> rawMachines = statistics.getRawScheduledPhysicalMachineCodes();
        Set<String> effectiveMachines = statistics.getScheduledPhysicalMachineCodes();
        // 成型收尾只豁免候选自身，普通提前生产按目标班实际占用核对新增整机。
        boolean normalEarlyProduction = phase == DailySchedulePhase.EARLY_PRODUCTION
                && (earlyProductionDecision == null
                || EarlyProductionDecision.SCENE_NORMAL.equals(earlyProductionDecision.getSceneType()));
        Set<String> countedMachines = normalEarlyProduction ? rawMachines : effectiveMachines;
        String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        int newMachineDelta = countedMachines.contains(physicalMachineCode) ? 0 : 1;
        int machineCount = countedMachines.size();
        // 历史交替仅跳过本次上限比较，真实集合和新增增量继续供提交累计及后续普通候选使用。
        boolean previousAlternateExempt = Objects.nonNull(previousAlternatePlan);
        boolean allowed = previousAlternateExempt
                || machineCount + newMachineDelta <= structureMachineLimit;
        String reason;
        if (previousAlternateExempt) {
            reason = "前日交替计划后物料豁免普通结构机台上限，仍按原规则累计在机数";
        } else if (allowed) {
            reason = normalEarlyProduction ? "普通提前生产实际在机数与候选增量未超过上限"
                    : "结构有效在机数与候选新增增量未超过实际开产日上限";
        } else {
            reason = new StringBuilder(normalEarlyProduction
                    ? "普通提前生产目标班次实际在机数加候选增量超过上限，"
                    : "目标班次结构有效物理机台数加候选增量超过实际开产日上限，")
                    .append(machineCount).append("+")
                    .append(newMachineDelta).append(">")
                    .append(structureMachineLimit).toString();
        }
        if (previousAlternateExempt) {
            log.info("历史交替后料结构机台上限豁免, factoryCode: {}, batchNo: {}, sourceBatchNo: {}, planId: {}, "
                            + "businessDate: {}, shiftIndex: {}, materialCode: {}, productStatus: {}, "
                            + "structureName: {}, machineCode: {}, physicalMachineCode: {}, rawMachineCount: {}, "
                            + "effectiveMachineCount: {}, newMachineDelta: {}, structureMachineLimit: {}, proposalPreview: {}, "
                            + "groupPreview: {}, timedMachineOffPreview: {}",
                    context.getFactoryCode(), context.getBatchNo(), previousAlternatePlan.getLhResultBatchNo(),
                    previousAlternatePlan.getId(), businessDate, formalTargetShift.getShiftIndex(),
                    sku.getMaterialCode(), sku.getProductStatus(), sku.getStructureName(), machineCode,
                    physicalMachineCode, rawMachines.size(),
                    effectiveMachines.size(), newMachineDelta, structureMachineLimit,
                    context.isNewSpecProposalPreview(), context.isPreviousAlternateGroupPreview(),
                    Objects.nonNull(context.getTimedMachineOffActionPreviewCapture()));
        }
        if (!allowed) {
            Date rejectedStart = productionOccupationStartTime != null
                    && productionOccupationStartTime.after(formalTargetShift.getShiftStartDateTime())
                    ? productionOccupationStartTime : formalTargetShift.getShiftStartDateTime();
            context.getShiftRemarkRuntime().record(LhShiftDelayReason.STRUCTURE_MACHINE_QUOTA,
                    "NORMAL_STRUCTURE_MACHINE_QUOTA", machineCode, sku, rejectedStart,
                    formalTargetShift.getShiftEndDateTime(), "count=" + machineCount
                            + ",delta=" + newMachineDelta + ",limit=" + structureMachineLimit);
        }
        return new StructureMachineLimitDecision(
                true, allowed, phase, businessDate,
                formalTargetShift.getShiftIndex(),
                formalTargetShift.getShiftStartDateTime(),
                formalTargetShift.getShiftEndDateTime(),
                machineCode, physicalMachineCode, sku.getMaterialCode(),
                sku.getStructureName(), originalPoolDate,
                rawMachines, effectiveMachines, newMachineDelta,
                structureMachineLimit, reason, allowed ? StructureLimitRejectionCode.NONE
                        : StructureLimitRejectionCode.MACHINE_COUNT_LIMIT);
    }

    /**
     * 统一判断后料在目标班次是否因成型胎胚收尾而豁免普通结构配额。
     *
     * @param context 含成型收尾班次的排程上下文
     * @param sku 待核对的后料
     * @param shift 待核对的班次
     * @return 同胎胚同结构在匹配收尾班之后时返回 true
     */
    private static boolean isEmbryoEndingExempt(LhScheduleContext context, SkuScheduleDTO sku, LhShiftConfigVO shift) {
        return EmbryoEndingStructureMachineExemptionPolicy.isExempt(context, sku.getStructureName(),
                sku.getEmbryoCode(), sku.getStructureName(), shift);
    }

    /**
     * 从完整排程窗口中的真实占用班次开始解析最早满足结构机台上限的开产时刻。
     * 精确历史交替后料、试制和量试不因普通结构名额后移首检或生产，结构切换专用名额仍继续生效。
     *
     * <p>首检计入在线硫化机。结构机台数按整个班次统计，当前班次已满时不得因班内某台
     * 收尾而提前释放名额；历史首检班次有名额时保留原时刻，只有真实超限才继续扫描
     * 后续班次。每班按自身业务日期读取上限，不改变机台、SKU、模具或日计划。</p>
     *
     * @param context 排程上下文
     * @param phase 当前排程阶段
     * @param sku 当前SKU
     * @param earlyProductionDecision 当前提前生产准入结论
     * @param machineCode 候选机台编码
     * @param requestedStartTime 当前时间轴给出的首检或生产占用开始时刻
     * @param scheduleShifts 按时间升序排列的完整排程窗口班次
     * @param roundCache 当前运行态版本轻量缓存
     * @return 最早合法占用时刻；窗口内没有结构名额时返回null
     */
    public Date resolveEarliestAllowedProductionOccupationTime(
            LhScheduleContext context,
            DailySchedulePhase phase,
            SkuScheduleDTO sku,
            EarlyProductionDecision earlyProductionDecision,
            String machineCode,
            Date requestedStartTime,
            List<LhShiftConfigVO> scheduleShifts,
            NewSpecProposalRoundCache roundCache) {
        if (Objects.isNull(context) || Objects.isNull(sku)
                || StringUtils.isEmpty(sku.getStructureName())
                || StringUtils.isEmpty(machineCode)
                || Objects.isNull(requestedStartTime)
                || CollectionUtils.isEmpty(scheduleShifts)) {
            return null;
        }
        if (PendingSkuUnscheduledRule.isTrialOrMassTrialSku(sku)
                || StructureSwitchSchedulingPolicy.shouldSkipNormalStructureShiftLimit(
                context, sku, phase, earlyProductionDecision)) {
            // 试制量试和结构切换均跳过普通结构名额，实际首检和生产仍须满足S0/S1约束。
            return StructureSwitchSchedulingPolicy.resolveEarliestOccupationTime(
                    context, sku, machineCode, requestedStartTime);
        }
        for (LhShiftConfigVO shift : scheduleShifts) {
            Date allowedTime = this.resolveAllowedTimeWithinShift(
                    context, phase, sku, earlyProductionDecision,
                    machineCode, requestedStartTime, shift, roundCache);
            if (Objects.nonNull(allowedTime)) {
                // 同时满足普通结构上限和结构切换分班上限，不能在两个门禁之间来回丢失限制。
                Date switchAllowedTime = StructureSwitchSchedulingPolicy.resolveEarliestOccupationTime(
                        context, sku, machineCode, allowedTime);
                if (Objects.nonNull(switchAllowedTime) && switchAllowedTime.before(shift.getShiftEndDateTime())) {
                    return switchAllowedTime;
                }
            }
        }
        return null;
    }

    /**
     * 在单个班次内按统一班次机台数口径查找合法占用时刻。
     *
     * @param context 排程上下文
     * @param phase 当前排程阶段
     * @param sku 当前SKU
     * @param earlyProductionDecision 当前提前生产准入结论
     * @param machineCode 候选机台编码
     * @param requestedStartTime 当前请求时刻
     * @param shift 待扫描班次
     * @param roundCache 当前运行态版本轻量缓存
     * @return 本班最早合法时刻；没有可用结构名额时返回null
     */
    private Date resolveAllowedTimeWithinShift(
            LhScheduleContext context,
            DailySchedulePhase phase,
            SkuScheduleDTO sku,
            EarlyProductionDecision earlyProductionDecision,
            String machineCode,
            Date requestedStartTime,
            LhShiftConfigVO shift,
            NewSpecProposalRoundCache roundCache) {
        if (Objects.isNull(shift) || Objects.isNull(shift.getShiftStartDateTime())
                || Objects.isNull(shift.getShiftEndDateTime())
                || !requestedStartTime.before(shift.getShiftEndDateTime())) {
            return null;
        }
        Date shiftRequestedTime = requestedStartTime.after(
                shift.getShiftStartDateTime())
                ? requestedStartTime : shift.getShiftStartDateTime();
        StructureMachineLimitDecision decision = this.evaluate(
                context, phase, sku, earlyProductionDecision,
                shift, shiftRequestedTime, machineCode, null, roundCache);
        return Objects.nonNull(decision) && decision.isAllowed()
                ? shiftRequestedTime : null;
    }

    /**
     * 输出结构机台上限准入日志。
     *
     * @param checkStage 预演拒绝或提交复核阶段
     * @param decision 结构准入结果
     * @param remainingMachineCount 拒绝后剩余机台机会
     * @param machineCompetitionBlocked 是否全局阻断机台竞争
     */
    public void logDecision(
            String checkStage,
            StructureMachineLimitDecision decision,
            Integer remainingMachineCount,
            Boolean machineCompetitionBlocked) {
        if (Objects.isNull(decision) || !decision.isApplicable()) {
            return;
        }
        log.info("结构机台上限准入, checkStage: {}, phase: {}, businessDate: {}, "
                        + "productionOccupationShift: class{}, shiftStartTime: {}, shiftEndTime: {}, "
                        + "machineCode: {}, physicalMachineCode: {}, materialCode: {}, "
                        + "structureName: {}, originalPoolDate: {}, rawMachineCount: {}, "
                        + "effectiveMachineCount: {}, exemptMachineCount: {}, "
                        + "newMachineDelta: {}, structureMachineLimit: {}, allowed: {}, reason: {}, "
                        + "remainingMachineCount: {}, machineCompetitionBlocked: {}",
                checkStage, decision.getPhase(), decision.getBusinessDate(),
                decision.getFormalTargetShiftIndex(), decision.getShiftStartTime(),
                decision.getShiftEndTime(), decision.getMachineCode(),
                decision.getPhysicalMachineCode(), decision.getMaterialCode(),
                decision.getStructureName(), decision.getOriginalPoolDate(),
                decision.getRawMachineCount(),
                decision.getEffectiveMachineCount(), decision.getRawMachineCount() - decision.getEffectiveMachineCount(),
                decision.getNewMachineDelta(),
                decision.getStructureMachineLimit(), decision.isAllowed(),
                decision.getReason(), remainingMachineCount,
                machineCompetitionBlocked);
    }

    /**
     * 构建不涉及数量超限的兼容准入结果。
     *
     * @param applicable 是否适用结构上限
     * @param allowed 是否允许开产
     * @param phase 当前排程阶段
     * @param businessDate 实际开产业务日
     * @param formalTargetShift 实际占用班次
     * @param machineCode 实际机台或运行侧
     * @param sku 当前物料状态
     * @param originalPoolDate 原候选池日期
     * @param statistics 原结构统计快照
     * @param structureMachineLimit 当前班次有效机台上限
     * @param reason 原准入原因
     * @return 原准入结果及稳定分类
     */
    private StructureMachineLimitDecision buildDecision(
            boolean applicable,
            boolean allowed,
            DailySchedulePhase phase,
            LocalDate businessDate,
            LhShiftConfigVO formalTargetShift,
            String machineCode,
            SkuScheduleDTO sku,
            LocalDate originalPoolDate,
            StructureEarlyProductionAdmission statistics,
            int structureMachineLimit,
            String reason) {
        return this.buildDecision(applicable, allowed, phase, businessDate, formalTargetShift, machineCode, sku,
                originalPoolDate, statistics, structureMachineLimit, reason,
                allowed ? StructureLimitRejectionCode.NONE : StructureLimitRejectionCode.OTHER_GATE);
    }

    /**
     * 构建包含明确数据门禁分类的准入结果。
     *
     * @param applicable 是否适用结构上限
     * @param allowed 是否允许开产
     * @param phase 当前排程阶段
     * @param businessDate 实际开产业务日
     * @param formalTargetShift 实际占用班次
     * @param machineCode 实际机台或运行侧
     * @param sku 当前物料状态
     * @param originalPoolDate 原候选池日期
     * @param statistics 原结构统计快照
     * @param structureMachineLimit 当前班次有效机台上限
     * @param reason 原准入原因
     * @param rejectionCode 稳定拒绝分类
     * @return 原准入结果及分类
     */
    private StructureMachineLimitDecision buildDecision(
            boolean applicable,
            boolean allowed,
            DailySchedulePhase phase,
            LocalDate businessDate,
            LhShiftConfigVO formalTargetShift,
            String machineCode,
            SkuScheduleDTO sku,
            LocalDate originalPoolDate,
            StructureEarlyProductionAdmission statistics,
            int structureMachineLimit,
            String reason,
            StructureLimitRejectionCode rejectionCode) {
        Set<String> rawMachineCodes = Objects.isNull(statistics)
                ? Collections.<String>emptySet()
                : statistics.getRawScheduledPhysicalMachineCodes();
        Set<String> effectiveMachineCodes = Objects.isNull(statistics)
                ? Collections.<String>emptySet()
                : statistics.getScheduledPhysicalMachineCodes();
        return new StructureMachineLimitDecision(
                applicable, allowed, phase, businessDate,
                Objects.isNull(formalTargetShift)
                        ? null : formalTargetShift.getShiftIndex(),
                Objects.isNull(formalTargetShift)
                        ? null : formalTargetShift.getShiftStartDateTime(),
                Objects.isNull(formalTargetShift)
                        ? null : formalTargetShift.getShiftEndDateTime(),
                machineCode,
                LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                Objects.isNull(sku) ? null : sku.getMaterialCode(),
                Objects.isNull(sku) ? null : sku.getStructureName(),
                originalPoolDate, rawMachineCodes,
                effectiveMachineCodes, 0, structureMachineLimit, reason, rejectionCode);
    }

    private String buildStatisticsKey(String structureName,
                                      Integer shiftIndex) {
        return new StringBuilder(StringUtils.defaultString(structureName))
                .append("|class")
                .append(Objects.isNull(shiftIndex) ? 0 : shiftIndex)
                .toString();
    }

}
