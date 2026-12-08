package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.engine.strategy.support.StructureEndingContinuationPolicy;

import cn.hutool.core.bean.BeanUtil;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.K21K22EmbryoMatchPolicy;
import com.zlt.aps.lh.engine.strategy.support.ContinuousProductionConsumption;
import com.zlt.aps.lh.component.TargetScheduleQtyResolver;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.engine.strategy.support.OffMachineDecision;
import com.zlt.aps.lh.engine.strategy.support.TimedMachineOffReleaseResolver;
import com.zlt.aps.lh.engine.strategy.support.TimedMachineOffRequest;
import com.zlt.aps.lh.engine.strategy.support.TimedMachineOffLoadPreview;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternatePlanReleaseEvent;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateMachineOrder;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.lh.util.ResultShiftTimeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 按时间下机的独立班次决策与提交服务。
 * 在已选集合内确定规则节点，并根据最终生产完成发布真实释放，不选择后料或预占正式换模次数。
 * 所有状态存于批次上下文；本服务不保存跨批次可变状态。
 */
@Slf4j
@Service
public class TimedMachineOffShiftService {
    /**
     * 次数账本早班槽位，沿用正式换模统计口径。
     */
    private static final int MORNING_INDEX = 0;
    /**
     * 次数账本中班槽位。
     */
    private static final int AFTERNOON_INDEX = 1;
    /**
     * 时间下机次数快照固定覆盖 T、T+1、T+2 三个业务日。
     */
    private static final int TIMED_OFF_WINDOW_DAYS = 3;
    /**
     * 结果分析中统一标明独立时间边界。
     */
    private static final String TIMED_OFF_ANALYSIS = "按时间下机边界调整";
    /**
     * 仅调用无副作用余量预览，正式扣账仍由原续作入口完成。
     */
    private final TargetScheduleQtyResolver quantityResolver = new TargetScheduleQtyResolver();
    /**
     * 根据最终生产事实计算释放，预演与正式提交共用。
     */
    private final TimedMachineOffReleaseResolver releaseResolver = new TimedMachineOffReleaseResolver();

    /**
     * 从需求日逐日读取正式次数，选择窗口内合法的早班或中班，并应用有效历史交替的最晚边界。
     *
     * @param context 本批上下文，包含参数、真实班次和正式次数账本
     * @param startDate 前置选机确定的需求日期
     * @param machineCode 已选定的精确机台，用于历史事件匹配和日志
     * @param sku 已选定机台的前料身份，用于历史边界准入和日志
     * @return 下机决策；无时间规则节点及可用历史边界时占用保持到窗口末端
     */
    public OffMachineDecision resolveOffMachineTime(LhScheduleContext context, LocalDate startDate,
            String machineCode, SkuScheduleDTO sku) {
        return this.resolveOffMachineTime(context, startDate, machineCode, sku, null, null);
    }

    /**
     * 正式计算复用同一日期循环，额外校验真实画像的物理交接边界。
     *
     * @param context 上下文
     * @param startDate 下机需求日
     * @param machineCode 已选机台
     * @param sku 来源SKU
     * @param request 已冻结画像；纯班次规则预览时为空
     * @param preview 独立预演次数账本
     * @return 日期、班次、实际下机或窗口占用决策
     */
    private OffMachineDecision resolveOffMachineTime(LhScheduleContext context, LocalDate startDate,
            String machineCode, SkuScheduleDTO sku, TimedMachineOffRequest request,
            TimedMachineOffLoadPreview preview) {
        return this.resolveOffMachineTime(context, startDate, machineCode, sku, request, preview, false);
    }

    /**
     * 在真实班次、配额及前序历史机台释放边界内选班，再以本机历史交替起点限制最晚下机。
     * 历史边界只约束前料，后料仍独立校验正式换模次数及准备窗口。
     *
     * @param context 上下文
     * @param startDate 最早日期
     * @param machineCode 机台编码
     * @param sku 来源SKU
     * @param request 冻结画像，纯班次预览时为空
     * @param preview 独立事件账本
     * @param preferStructureHandoff 是否复核已验证的结构接替
     * @return 合法下机决策或窗口末端占用决策
     */
    private OffMachineDecision resolveOffMachineTime(LhScheduleContext context, LocalDate startDate,
            String machineCode, SkuScheduleDTO sku, TimedMachineOffRequest request,
            TimedMachineOffLoadPreview preview, boolean preferStructureHandoff) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        if (Objects.isNull(startDate) || CollectionUtils.isEmpty(shifts)) {
            throw new IllegalArgumentException("按时间下机缺少需求日期或排程班次");
        }
        LhShiftConfigVO fixedShift = request == null ? null : request.resolveFixedHandoffShift();
        if (fixedShift != null) {
            // 已确认交接后仍有其他实机续排，历史指定时刻决定前料交机，后料在承接时校验换模与首检资源。
            Date boundary = fixedShift.getShiftStartDateTime();
            OffMachineDecision decision = new OffMachineDecision();
            decision.setPlanDate(startDate);
            decision.setShift(fixedShift.getShiftType());
            decision.setRuleOffMachineTime(boundary);
            decision.setOffMachineTime(boundary);
            decision.setOccupancyEndTime(boundary);
            decision.setReason("其他原机继续生产，指定机按历史班次交接");
            List<String> codes = request.getProfile().getOriginals().stream().map(LhScheduleResult::getLhMachineCode)
                    .collect(Collectors.toList());
            decision.setTimedOffMouldChangeCount(this.captureTimedOffMouldChangeCount(context, preview, codes,
                    startDate, this.readMouldChangeCounts(context, preview, codes, startDate)));
            return decision;
        }
        LocalDate lastDate = shifts.stream().map(shift -> this.toLocalDate(shift.getWorkDate()))
                .max(LocalDate::compareTo).get();
        Date orderBoundary = Objects.isNull(request) ? null : this.resolvePreviousReleaseBoundary(context, request);
        List<String> machineCodes = Objects.isNull(request) ? Collections.emptyList()
                : request.getProfile().getOriginals().stream().map(LhScheduleResult::getLhMachineCode)
                        .collect(Collectors.toList());
        Date sandBlastStart = machineCodes.stream()
                .map(code -> request.getHistoricalSandBlastWindows().getOrDefault(code,
                        context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows().get(code)))
                .filter(Objects::nonNull).map(MachineCleaningWindowDTO::getCleanStartTime)
                .min(Date::compareTo).orElse(null);
        LhShiftConfigVO sandBlastShift = LhScheduleTimeUtil.resolveShiftByTime(shifts, sandBlastStart);
        String countSnapshot = null;
        for (LocalDate date = startDate; !date.isAfter(lastDate); date = date.plusDays(1)) {
            // 逐日重新读取限额及其中位阈值，不沿用顺延前日期的历史上限。
            int morningMax = LhScheduleTimeUtil.getMorningMouldChangeLimit(context, date.toString());
            int middleMax = LhScheduleTimeUtil.getAfternoonMouldChangeLimit(context, date.toString());
            int dailyMax = LhScheduleTimeUtil.getDailyMouldChangeLimit(context, date.toString());

            int[] counts = this.readMouldChangeCounts(context, preview, machineCodes, date);
            if (Objects.isNull(countSnapshot)) {
                // 在事件迁移及实际释放计算前冻结一次；复用本日实际判断值，其他日期读取同一账本。
                countSnapshot = this.captureTimedOffMouldChangeCount(context, preview, machineCodes, date, counts);
            }
            int morning = Objects.nonNull(counts) ? counts[MORNING_INDEX] : 0;
            int middle = Objects.nonNull(counts) ? counts[AFTERNOON_INDEX] : 0;
            // 日额度独立于班次额度；用长整数避免求和或中位比较溢出。
            if ((long) morning + middle >= dailyMax || (morning >= morningMax && middle >= middleMax)) {
                this.logDecision(context, sku, machineCode, date, morning, middle, morningMax,
                        middleMax, dailyMax, null, "6.1.7 当日换模额度已满，下一日早班优先");
                continue;
            }
            boolean deferredDay = date.isAfter(startDate);
            boolean afternoon = !deferredDay && (morning >= morningMax
                    || (2L * morning > morningMax && 2L * middle <= morningMax));
            String reason = deferredDay ? "6.1.7 顺延日优先早班，逐班检查硬约束"
                    : this.resolveRuleReason(morning, middle, morningMax);
            String handoffReason = preferStructureHandoff && Objects.nonNull(preview)
                    ? preview.structureHandoffCandidateReason(machineCodes, date) : null;
            if (preferStructureHandoff && (Objects.isNull(handoffReason) || morning >= morningMax)) {
                continue;
            }
            if (Objects.nonNull(handoffReason)) {
                afternoon = false;
                reason = "同结构合法接替优先于中位均衡，" + handoffReason;
            }
            boolean trySandBlast = !preferStructureHandoff && sandBlastShift != null
                    && date.equals(this.toLocalDate(sandBlastShift.getWorkDate()));
            if (trySandBlast) {
                afternoon = sandBlastShift.isAfternoonShift();
                reason = "降模与原机喷砂同日，尝试原模换活字块并行交接";
            }
            // 首选失败后只向后检查当天剩余班次；顺延日重新从早班开始，不再套中位偏好。
            int firstSlot = afternoon ? AFTERNOON_INDEX : MORNING_INDEX;
            int lastSlot = preferStructureHandoff ? MORNING_INDEX : AFTERNOON_INDEX;
            for (int slot = firstSlot; slot <= lastSlot; slot++) {
                String shiftType = slot == MORNING_INDEX
                        ? ShiftEnum.MORNING_SHIFT.getCode() : ShiftEnum.AFTERNOON_SHIFT.getCode();
                LhShiftConfigVO candidate = this.findShift(shifts, date, shiftType);
                Date node = candidate == null ? null : candidate.getShiftStartDateTime();
                if (trySandBlast && slot == firstSlot) {
                    node = sandBlastStart;
                }
                if ((slot == MORNING_INDEX ? morning >= morningMax : middle >= middleMax)
                        || candidate == null || !candidate.isAllowMouldChange()
                        || LhScheduleTimeUtil.isNoMouldChangeTime(context, node)) {
                    this.logDecision(context, sku, machineCode, date, morning, middle, morningMax,
                            middleMax, dailyMax, null, "候选班次=" + shiftType + "，额度或换模窗口不合法，尝试下一候选");
                    continue;
                }
                if (Objects.nonNull(orderBoundary) && node.before(orderBoundary)) {
                    this.logDecision(context, sku, machineCode, date, morning, middle, morningMax,
                            middleMax, dailyMax, null, "候选班次=" + shiftType + "，早于同SKU前序规则边界，尝试下一候选");
                    continue;
                }
                OffMachineDecision decision = new OffMachineDecision();
                decision.setPlanDate(date);
                decision.setShift(shiftType);
                decision.setRuleOffMachineTime(node);
                decision.setOffMachineTime(node);
                decision.setOccupancyEndTime(node);
                decision.setReason(slot == firstSlot ? reason : reason + "；首选不合法，改用当天中班");
                decision.setTimedOffMouldChangeCount(countSnapshot);
                if (Objects.nonNull(request) && !this.checkCandidateRelease(context, request, decision,
                        deferredDay && !preferStructureHandoff)) {
                    this.logDecision(context, sku, machineCode, date, morning, middle, morningMax,
                            middleMax, dailyMax, null, "候选班次=" + shiftType + "，早于真实物理交接时间，尝试下一候选");
                    continue;
                }
                this.logDecision(context, sku, machineCode, date, morning, middle, morningMax,
                        middleMax, dailyMax, decision, decision.getReason());
                return this.constrainByHistoricalShift(context, startDate, machineCode, sku, request, decision);
            }
        }
        OffMachineDecision decision = new OffMachineDecision();
        decision.setTimedOffMouldChangeCount(countSnapshot);
        decision.setOccupancyEndTime(shifts.stream().map(LhShiftConfigVO::getShiftEndDateTime)
                .max(Date::compareTo).get());
        decision.setReason("排程窗口内无合法规则节点，先计算窗口内生产量，再按实际完成时间释放");
        String detail = String.format("SKU=%s, 机台=%s, 最终下机时间=无, 占用截止=%s, 原因=%s",
                sku.getMaterialCode(), machineCode, LhScheduleTimeUtil.formatDateTime(decision.getOccupancyEndTime()),
                decision.getReason());
        log.info("按时间下机窗口未安排, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "按时间下机窗口未安排", detail);
        return this.constrainByHistoricalShift(context, startDate, machineCode, sku, request, decision);
    }

    /**
     * 用当前普通时间下机前料的有效历史班次限制最晚规则节点，预演和正式选班共用。
     * 不回裁需求日前已冻结的生产前缀，不改变严格收尾及固定动作；设备占用仍优先校验。
     *
     * @param context 本批历史事件及真实班次
     * @param startDate 时间下机需求日
     * @param machineCode 无画像预览时的精确机台
     * @param sku 本次普通时间下机前料
     * @param request 冻结物理机画像，纯班次预览时为空
     * @param decision 原时间均衡决定
     * @return 受历史班次约束的独立决定，未命中或不可物理释放时保持原决定
     */
    private OffMachineDecision constrainByHistoricalShift(LhScheduleContext context, LocalDate startDate,
            String machineCode, SkuScheduleDTO sku, TimedMachineOffRequest request, OffMachineDecision decision) {
        if (sku.isStrictTargetQty()) {
            return decision;
        }
        List<String> machineCodes = Objects.isNull(request) ? Collections.singletonList(machineCode)
                : request.getProfile().getOriginals().stream().map(LhScheduleResult::getLhMachineCode)
                        .collect(Collectors.toList());
        PreviousAlternatePlanReleaseEvent historical = machineCodes.stream()
                .map(context.getPreviousAlternateReleaseEventMap()::get).filter(Objects::nonNull)
                .filter(event -> !event.isRemainderFinishDeferred() && !event.isSingleMouldReplacement()
                        && !event.isBeforeMaterialNotScheduled())
                .filter(event -> StringUtils.equals(event.getMaterialCode(), sku.getMaterialCode())
                        && StringUtils.equals(StringUtils.defaultIfBlank(event.getProductStatus(), "S"),
                        StringUtils.defaultIfBlank(sku.getProductStatus(), "S")))
                .filter(event -> !StringUtils.equals(event.getPlan().getBeforeMaterialCode(),
                        event.getPlan().getAfterMaterialCode()))
                .filter(event -> Objects.nonNull(event.getPlannedShiftStartTime()))
                .filter(event -> context.getScheduleWindowShifts().stream().anyMatch(shift ->
                        event.getPlannedShiftStartTime().equals(shift.getShiftStartDateTime())
                                && !this.toLocalDate(shift.getWorkDate()).isBefore(startDate)
                                && shift.isAllowMouldChange()
                                && !LhScheduleTimeUtil.isNoMouldChangeTime(context, shift.getShiftStartDateTime())))
                .min(Comparator.comparing(PreviousAlternatePlanReleaseEvent::getPlannedShiftStartTime)).orElse(null);
        if (historical == null) {
            return decision;
        }
        Date boundary = historical.getPlannedShiftStartTime();
        if (request != null) {
            for (MachineCleaningWindowDTO window : request.getHistoricalSandBlastWindows().values()) {
                Date start = window.getCleanStartTime();
                if (start.before(boundary) && !this.toLocalDate(start).isBefore(startDate)) {
                    boundary = start;
                }
            }
        }
        if (!boundary.before(decision.getOccupancyEndTime())) {
            return decision;
        }
        LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(), boundary);
        if (shift == null || !shift.isAllowMouldChange() || LhScheduleTimeUtil.isNoMouldChangeTime(context, boundary)) {
            return decision;
        }
        OffMachineDecision constrained = BeanUtil.copyProperties(decision, OffMachineDecision.class);
        constrained.setPlanDate(this.toLocalDate(shift.getWorkDate()));
        constrained.setShift(shift.getShiftType());
        constrained.setRuleOffMachineTime(boundary);
        constrained.setOffMachineTime(boundary);
        constrained.setOccupancyEndTime(boundary);
        constrained.setReason("历史交替班次优先，计划ID=" + historical.getPlan().getId()
                + "；原时间规则=" + decision.getReason());
        boolean feasible = Objects.isNull(request) || this.isPhysicalReleaseFeasible(context, request, constrained, false);
        String detail = String.format("工厂=%s, 批次=%s, 计划ID=%s, 机台=%s, 前料=%s, 状态=%s, "
                        + "原规则节点=%s, 历史最晚节点=%s, 物理可释放=%s, 处理=%s",
                context.getFactoryCode(), context.getBatchNo(), historical.getPlan().getId(),
                historical.getMachineCode(), sku.getMaterialCode(), sku.getProductStatus(),
                LhScheduleTimeUtil.formatDateTime(decision.getRuleOffMachineTime()),
                LhScheduleTimeUtil.formatDateTime(boundary), feasible,
                feasible ? "采用历史班次，后料独立校验" : "保留真实物理占用，不提前释放");
        log.info("按时间下机历史班次约束, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "按时间下机历史班次约束", detail);
        return feasible ? constrained : decision;
    }

    /**
     * 读取现有错班判断使用的次数，预演时继续排除当前物理机台自身首次动作。
     *
     * @param context 正式次数所在上下文
     * @param preview 当前决策使用的独立预演账本，空值表示读取正式次数
     * @param machineCodes 当前物理机台的各侧运行态编码
     * @param date 判断业务日
     * @return 早班和中班次数，正式账本未登记该日时为空；调用方不得修改返回数组
     */
    private int[] readMouldChangeCounts(LhScheduleContext context, TimedMachineOffLoadPreview preview,
            List<String> machineCodes, LocalDate date) {
        return Objects.isNull(preview) ? context.getDailyMouldChangeCountMap().get(date.toString())
                : preview.countsFor(date, machineCodes);
    }

    /**
     * 在首次实际计数判断时冻结三日字符串，不持有可变账本或数组，也不登记任何次数。
     *
     * @param context 包含窗口起点 T 的当前上下文
     * @param preview 本次判断采用的独立预演账本
     * @param machineCodes 本次物理机台的运行态编码
     * @param evaluatedDate 已读取判断次数的业务日
     * @param evaluatedCounts 已读取的当日实际次数，空值沿用现有零次口径
     * @return 固定格式的 T、T+1、T+2 早班、中班及全天次数快照
     */
    private String captureTimedOffMouldChangeCount(LhScheduleContext context, TimedMachineOffLoadPreview preview,
            List<String> machineCodes, LocalDate evaluatedDate, int[] evaluatedCounts) {
        LocalDate firstDate = this.toLocalDate(context.getScheduleDate());
        return IntStream.range(0, TIMED_OFF_WINDOW_DAYS).mapToObj(offset -> {
            LocalDate date = firstDate.plusDays(offset);
            int[] counts = date.equals(evaluatedDate) ? evaluatedCounts
                    : this.readMouldChangeCounts(context, preview, machineCodes, date);
            int morning = Objects.nonNull(counts) ? counts[MORNING_INDEX] : 0;
            int middle = Objects.nonNull(counts) ? counts[AFTERNOON_INDEX] : 0;
            String label = offset == 0 ? "T" : "T+" + offset;
            return label + "=" + morning + "," + middle + "," + ((long) morning + middle);
        }).collect(Collectors.joining(" "));
    }

    /**
     * 余量收尾后、统一扣账前执行，在既定集合内消费前置历史机台顺序。
     *
     * @param context 本批上下文
     */
    public void resolveAndApply(LhScheduleContext context) {
        this.resolveAndApply(context, null);
    }

    /**
     * 按统一历史顺序完成两轮联合决策，预演与正式计算复用同一释放约束。
     *
     * @param context 本批上下文
     * @param preview 一次性有界负荷预演，空值只读取已提交次数
     */
    public void resolveAndApply(LhScheduleContext context, TimedMachineOffLoadPreview preview) {
        if (CollectionUtils.isEmpty(context.getTimedMachineOffRequests())) {
            return;
        }
        if (context.isContinuousDailyQuotaSynced() || !CollectionUtils.isEmpty(context.getTimedMachineOffDecisionMap())) {
            throw new IllegalStateException("按时间下机必须在统一扣账前执行且不可重复提交");
        }
        TimedMachineOffLoadPreview ledger = Objects.isNull(preview) ? null : preview.copyForDecision();
        // 仅在同SKU的既定候选位置内排序，不改变SKU之间的竞争顺序和已选集合。
        List<TimedMachineOffRequest> orderedRequests = this.orderRequests(context);
        // 首轮逐请求迁移自己的成功交接事件，后续请求读取更新后的负荷和前序释放边界。
        for (TimedMachineOffRequest request : orderedRequests) {
            if (this.hasFixedRelease(context, request)) {
                PriorityTraceLogHelper.appendProcessLog(context, "按时间下机硬边界保留",
                        "SKU=" + request.getSourceSku().getMaterialCode() + ", 机台="
                                + request.getProfile().getOriginals().get(0).getLhMachineCode()
                                + ", 原因=已有强制交替、故障、喷砂、精度或后续占用，不搬动既定边界");
                continue;
            }
            if (request.getProductionDeadline() != null && request.isReductionProductionAllocated()) {
                request.getProfile().limitAllocatedProduction(request.getProductionDeadline());
            }
            OffMachineDecision decision = this.resolveOffMachineTime(context, request.getStartDate(),
                    request.getProfile().getOriginals().get(0).getLhMachineCode(), request.getSourceSku(), request, ledger);
            decision = this.applyProductionBoundary(context, request, decision);
            this.movePreviewActions(context, ledger, request, decision);
        }
        if (Objects.isNull(ledger)) {
            this.fillReductionWaitingShifts(context, orderedRequests);
            return;
        }
        // 第二轮只允许结构接替请求向前收敛，绝不再次搬回其他请求，避免早中班来回振荡。
        // 最多两次线性请求扫描，不再次调用候选选机、历史承接或整批排程。
        int adjustedCount = 0;
        for (TimedMachineOffRequest request : orderedRequests) {
            LhScheduleResult original = request.getProfile().getOriginals().get(0);
            OffMachineDecision current = context.getTimedMachineOffDecisionMap().get(original);
            if (Objects.isNull(current) || current.getEarlyReleaseStart() != null || request.getDesignatedHandoffShift() != null
                    || this.hasFixedRelease(context, request)) {
                continue;
            }
            List<String> machineCodes = request.getProfile().getOriginals().stream()
                    .map(LhScheduleResult::getLhMachineCode).collect(Collectors.toList());
            if (!ledger.hasStructureHandoffCandidate(machineCodes)) {
                continue;
            }
            TimedMachineOffLoadPreview accepted = this.tryStructureHandoff(context, request, current, ledger, machineCodes);
            if (Objects.nonNull(accepted)) {
                ledger = accepted;
                adjustedCount++;
            }
        }
        this.fillReductionWaitingShifts(context, orderedRequests);
        String detail = "批次=" + context.getBatchNo() + ", 请求数=" + context.getTimedMachineOffRequests().size()
                + ", 请求扫描轮数=2, 结构接替提前释放数=" + adjustedCount + ", 整批负荷预演=沿用一次结果, 额外选机次数=0, 固定后料复核=按事件执行, 正式次数账本=未修改";
        log.info("按时间下机联合决策完成, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "按时间下机联合决策完成", detail);
    }

    /**
     * 正式节点稳定后，用尚未分配的真实余量填补减机需求日到交机前的空班。
     * 按物料状态一次汇总未扣账结果，同组后续机台只消费前一台剩下的预算。
     *
     * @param context 统一扣账前的结果和设备视图
     * @param requests 已按既有优先级排序的下机请求
     */
    private void fillReductionWaitingShifts(LhScheduleContext context, List<TimedMachineOffRequest> requests) {
        List<TimedMachineOffRequest> waiting = new ArrayList<>();
        Map<String, Integer> budgets = new LinkedHashMap<>();
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        for (TimedMachineOffRequest request : requests) {
            LhScheduleResult first = request.getProfile().getOriginals().get(0);
            OffMachineDecision decision = context.getTimedMachineOffDecisionMap().get(first);
            if (!request.isReductionProductionAllocated() || request.getDesignatedHandoffShift() != null
                    || request.isReleasedOnCompletion() || decision == null || decision.getEarlyReleaseStart() != null
                    || decision.getOffMachineTime() == null || decision.getRuleOffMachineTime() == null
                    || !decision.getRuleOffMachineTime().equals(decision.getOccupancyEndTime())
                    || (decision.getProductionEndTime() != null
                    && !decision.getProductionEndTime().before(decision.getRuleOffMachineTime()))) {
                continue;
            }
            Date firstStart = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                    shifts, request.getStartDate()).getShiftStartDateTime();
            if (!firstStart.before(decision.getRuleOffMachineTime())) {
                continue;
            }
            SkuScheduleDTO sku = request.getSourceSku();
            waiting.add(request);
            budgets.computeIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(),
                    sku.getProductStatus()), key -> quantityResolver.previewEffectiveProductionRemainingQty(context, sku));
        }
        if (waiting.isEmpty()) {
            return;
        }
        for (LhScheduleResult row : context.getScheduleResultList()) {
            String key = MonthPlanDateResolver.buildMaterialStatusKey(row.getMaterialCode(), row.getProductStatus());
            Integer remaining = budgets.get(key);
            if (remaining != null && remaining > 0) {
                ContinuousProductionConsumption consumed = context.getContinuousProductionConsumptionMap().get(row);
                int reserved = Math.max(0, ShiftFieldUtil.resolveScheduledQty(row)
                        - (consumed == null ? 0 : consumed.getProductionQty()));
                budgets.put(key, Math.max(0, remaining - reserved));
            }
        }
        for (TimedMachineOffRequest request : waiting) {
            SkuScheduleDTO sku = request.getSourceSku();
            String key = MonthPlanDateResolver.buildMaterialStatusKey(sku.getMaterialCode(), sku.getProductStatus());
            int available = budgets.get(key);
            if (available > 0) {
                budgets.put(key, this.fillMachineWaitingShifts(context, request, shifts, available));
            }
        }
    }

    /**
     * 按顺序填充本机最后有量班次之后的空班；已冻结的前缀、规则节点和后料资源均沿用原事实。
     *
     * @param context 统一扣账前的上下文
     * @param request 当前物理机台的减机请求
     * @param shifts 本次窗口班次
     * @param budget 当前组未分配的预算
     * @return 供同组后续机台使用的剩余预算
     */
    private int fillMachineWaitingShifts(LhScheduleContext context, TimedMachineOffRequest request,
            List<LhShiftConfigVO> shifts, int budget) {
        List<LhScheduleResult> sides = request.getProfile().getOriginals();
        OffMachineDecision decision = context.getTimedMachineOffDecisionMap().get(sides.get(0));
        Date node = request.limitProductionTime(decision.getRuleOffMachineTime());
        // 喷砂先于后料可用节点时，末模只需在喷砂前完成，后料仍等待已确认的物理释放。
        Map<String, MachineCleaningWindowDTO> handoffWindows = node.equals(decision.getRuleOffMachineTime())
                ? request.getHistoricalSandBlastWindows() : null;
        Date firstStart = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                shifts, request.getStartDate()).getShiftStartDateTime();
        Date earliest = decision.getProductionEndTime() != null && decision.getProductionEndTime().after(firstStart)
                ? decision.getProductionEndTime() : firstStart;
        int remaining = budget;
        for (int position = 0; position < shifts.size() && remaining > 0; position++) {
            LhShiftConfigVO shift = shifts.get(position);
            if (!shift.getShiftStartDateTime().before(node)) {
                break;
            }
            if (shift.getShiftStartDateTime().before(earliest)) {
                continue;
            }
            int quantity = request.getProfile().waitingShiftQuantity(position, remaining, node, handoffWindows);
            if (quantity > 0) {
                request.getProfile().writeShiftPlan(sides, position, quantity);
                remaining -= quantity;
                sides.forEach(side -> ShiftFieldUtil.appendShiftAnalysis(side, shift.getShiftIndex(), TIMED_OFF_ANALYSIS));
            }
        }
        if (remaining < budget) {
            OffMachineDecision actual = releaseResolver.resolve(request, decision, shifts, firstStart);
            for (LhScheduleResult side : sides) {
                context.getTimedMachineOffDecisionMap().put(side, actual);
                ResultShiftTimeUtil.refreshSummary(context, side);
            }
            String detail = String.format("工厂=%s, 批次=%s, 物料=%s, 状态=%s, 机台=%s, 补量=%s, 剩余预算=%s, 正式节点=%s",
                    context.getFactoryCode(), context.getBatchNo(), request.getSourceSku().getMaterialCode(),
                    request.getSourceSku().getProductStatus(), sides.get(0).getLhMachineCode(), budget - remaining,
                    remaining, LhScheduleTimeUtil.formatDateTime(node));
            PriorityTraceLogHelper.appendProcessLog(context, "降模前料补排空班", detail);
            log.info("降模前料补排空班, {}", detail);
        }
        return remaining;
    }

    /**
     * 在隔离候选状态提前释放当前普通降模机台，完整固定重放通过后才保留决定。
     * 主预演证据仅用于形成试算节点，失败不能清零前料或搬动余量收尾。
     *
     * @param context 当前正式时间决定及冻结余量收尾结果
     * @param request 当前可调整的普通时间下机请求
     * @param current 已确认的首轮释放决定
     * @param ledger 当前独立模拟负荷
     * @param machineCodes 当前物理机台的运行态编码
     * @return 完整复核通过的模拟账本，候选不成立时为空
     */
    private TimedMachineOffLoadPreview tryStructureHandoff(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision current, TimedMachineOffLoadPreview ledger, List<String> machineCodes) {
        List<SkuScheduleDTO> sources = new ArrayList<>(context.getContinuousSkuList());
        sources.addAll(context.getNewSpecSkuList());
        sources.addAll(context.getPreviousAlternateNewSpecCandidates());
        sources.addAll(context.getScheduleResultSourceSkuMap().values());
        sources.add(request.getSourceSku());
        TimedMachineOffPreviewSnapshot snapshot = new TimedMachineOffPreviewSnapshot(context, sources);
        boolean accepted = false;
        boolean attempted = false;
        try {
            OffMachineDecision candidate = this.resolveOffMachineTime(context, request.getStartDate(),
                    request.getProfile().getOriginals().get(0).getLhMachineCode(),
                    request.getSourceSku(), request, ledger, true);
            if (Objects.isNull(candidate.getOffMachineTime())
                    || !candidate.getOffMachineTime().before(current.getOccupancyEndTime())) {
                return null;
            }
            attempted = true;
            log.info("按时间下机结构接替隔离试算, 工厂={}, 批次={}, 机台={}, 首轮释放={}, 候选规则节点={}",
                    context.getFactoryCode(), context.getBatchNo(), String.join(",", machineCodes),
                    LhScheduleTimeUtil.formatDateTime(current.getOccupancyEndTime()),
                    LhScheduleTimeUtil.formatDateTime(candidate.getRuleOffMachineTime()));
            candidate = this.applyProductionBoundary(context, request, candidate);
            TimedMachineOffLoadPreview candidateLedger = ledger.copyForDecision();
            this.movePreviewActions(context, candidateLedger, request, candidate);
            String movements = candidateLedger.refreshStructureHandoffs(context);
            LocalDate date = candidate.getPlanDate();
            int[] counts = candidateLedger.countsFor(date, machineCodes);
            if (Objects.isNull(candidateLedger.structureHandoffReason(machineCodes, date))
                    || counts[MORNING_INDEX] >= LhScheduleTimeUtil.getMorningMouldChangeLimit(context, date.toString())
                    || (long) counts[MORNING_INDEX] + counts[AFTERNOON_INDEX]
                    >= LhScheduleTimeUtil.getDailyMouldChangeLimit(context, date.toString())) {
                return null;
            }
            String detail = "批次=" + context.getBatchNo() + ", 机台=" + String.join(",", machineCodes)
                    + ", 事件=" + movements + ", 结构接替证据=已随固定动作重验，正式次数账本=未修改";
            log.info("按时间下机结构接替负荷复核, {}", detail);
            PriorityTraceLogHelper.appendProcessLog(context, "按时间下机结构接替负荷复核", detail);
            accepted = true;
            return candidateLedger;
        } finally {
            if (!accepted) {
                snapshot.restore(context);
                if (attempted) {
                    String detail = "工厂=" + context.getFactoryCode() + ", 批次=" + context.getBatchNo()
                            + ", 机台=" + String.join(",", machineCodes) + ", 恢复释放="
                            + LhScheduleTimeUtil.formatDateTime(current.getOccupancyEndTime())
                            + ", 结论=隔离试算未提交，前料数量和首次下机决定已恢复";
                    log.info("按时间下机结构接替未采用, {}", detail);
                    PriorityTraceLogHelper.appendProcessLog(context, "按时间下机结构接替未采用", detail);
                }
            }
        }
    }

    /**
     * 在同物料同状态的可调整请求位置内，先按历史排名，再将K21/K22同胎胚机台按编号降序排列。
     * 预演和正式两轮共用同一入口，固定边界机台与其他SKU保留原位置。
     *
     * @param context 本批已选请求及固定历史顺序
     * @return 独立有序列表，不修改上下文请求集合
     */
    private List<TimedMachineOffRequest> orderRequests(LhScheduleContext context) {
        List<TimedMachineOffRequest> ordered = new ArrayList<>(context.getTimedMachineOffRequests());
        Map<String, List<Integer>> positions = new LinkedHashMap<>();
        for (int position = 0; position < ordered.size(); position++) {
            TimedMachineOffRequest request = ordered.get(position);
            if (!this.hasFixedRelease(context, request)) {
                SkuScheduleDTO sku = request.getSourceSku();
                positions.computeIfAbsent(sku.getMaterialCode() + "|" + sku.getProductStatus(),
                        key -> new ArrayList<>()).add(position);
            }
        }
        positions.forEach((skuKey, slots) -> {
            List<TimedMachineOffRequest> candidates = slots.stream().map(ordered::get).collect(Collectors.toList());
            candidates.sort(Comparator.comparingInt(request -> this.requestRank(context, request)));
            K21K22EmbryoMatchPolicy.orderRemoval(candidates,
                    request -> request.getProfile().getOriginals().get(0).getLhMachineCode(),
                    request -> request.getSourceSku().getEmbryoCode(), request -> this.requestRank(context, request));
            for (int position = 0; position < slots.size(); position++) {
                ordered.set(slots.get(position), candidates.get(position));
            }
            if (candidates.stream().anyMatch(request -> this.requestRank(context, request) < PreviousAlternateMachineOrder.UNMATCHED)) {
                String detail = "批次=" + context.getBatchNo() + ", SKU=" + skuKey
                        + ", 预演=" + context.isTimedMachineOffLoadPreview() + ", 机台顺序="
                        + candidates.stream().map(request -> request.getProfile().getOriginals().get(0).getLhMachineCode()
                        + ":" + this.requestRank(context, request)).collect(Collectors.joining(","));
                PriorityTraceLogHelper.appendProcessLog(context, "按时间下机历史机台顺序", detail);
                log.info("按时间下机历史机台顺序, {}", detail);
            }
        });
        return ordered;
    }

    /**
     * 读取物理机台请求的统一历史排名。
     *
     * @param context 已初始化排名的上下文
     * @param request 固定物理机台请求
     * @return 历史排名，未命中时为 UNMATCHED
     */
    private int requestRank(LhScheduleContext context, TimedMachineOffRequest request) {
        return context.getPreviousAlternateMachineOrder()
                .rank(request.getProfile().getOriginals().get(0).getLhMachineCode());
    }

    /**
     * 读取同SKU中更高历史优先级请求已经确认的合法释放时间。
     * 固定边界或尚无合法规则节点的机台不阻塞其他机台；实际量尽释放不受此排序延长。
     *
     * @param context 本批请求及已确认时间决策
     * @param request 当前待决策请求
     * @return 当前机台不得早于的时间；没有可比较前序时为空
     */
    private Date resolvePreviousReleaseBoundary(LhScheduleContext context, TimedMachineOffRequest request) {
        int rank = this.requestRank(context, request);
        return context.getTimedMachineOffRequests().stream()
                .filter(previous -> previous != request
                        && StringUtils.equals(previous.getSourceSku().getMaterialCode(), request.getSourceSku().getMaterialCode())
                        && StringUtils.equals(previous.getSourceSku().getProductStatus(), request.getSourceSku().getProductStatus()))
                .filter(previous -> this.requestRank(context, previous) < rank && !this.hasFixedRelease(context, previous))
                .map(previous -> context.getTimedMachineOffDecisionMap().get(previous.getProfile().getOriginals().get(0)))
                .filter(Objects::nonNull).map(OffMachineDecision::getRuleOffMachineTime).filter(Objects::nonNull)
                .max(Date::compareTo).orElse(null);
    }

    /**
     * 仅重验当前物理机首次后料动作，并更新独立模拟次数。
     *
     * @param context 上下文
     * @param ledger 模拟事件账本
     * @param request 请求
     * @param decision 新的合法下机边界
     */
    private void movePreviewActions(LhScheduleContext context, TimedMachineOffLoadPreview ledger,
            TimedMachineOffRequest request, OffMachineDecision decision) {
        if (Objects.isNull(ledger)) {
            return;
        }
        String movements = ledger.moveOwnActions(context, request.getProfile().getOriginals().stream()
                .map(LhScheduleResult::getLhMachineCode).collect(Collectors.toList()), decision);
        if (!movements.isEmpty()) {
            String detail = "批次=" + context.getBatchNo() + ", 事件=" + movements
                    + ", 槽位0=早班/1=中班, 仅迁移模拟次数，正式后料仍须重验时间轴";
            log.info("按时间下机模拟事件迁移, {}", detail);
            PriorityTraceLogHelper.appendProcessLog(context, "按时间下机模拟事件迁移", detail);
        }
    }

    /**
     * 先按正常班次和额度选到精确节点，再为顺延机台尝试原模喷砂并行。
     *
     * @param context 本批清洗与物理释放状态
     * @param request 已冻结运行侧和次日喷砂来源的降模请求
     * @param decision 已通过额度及前序校验的节点
     * @param deferred 是否正在普通顺延选班
     * @return 该节点满足全部物理交接条件时为真
     */
    private boolean checkCandidateRelease(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision, boolean deferred) {
        Map<String, MachineCleaningWindowDTO> candidates = deferred
                ? request.getDeferredSandBlastWindows().get(decision.getRuleOffMachineTime()) : null;
        if (candidates == null) {
            return this.isPhysicalReleaseFeasible(context, request, decision, false);
        }
        Map<String, MachineCleaningWindowDTO> active = context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows();
        Map<String, MachineCleaningWindowDTO> previous = new LinkedHashMap<>();
        candidates.forEach((side, window) -> previous.put(side, active.put(side, window)));
        if (this.isPhysicalReleaseFeasible(context, request, decision, true)) {
            decision.setReason("降模顺延至次日原机喷砂起点，尝试原模换活字块并行交接");
            return true;
        }
        // 同一物理机可能包含多个运行侧；其他占用阻断时一并恢复各侧原来的联合候选。
        previous.forEach((side, window) -> active.compute(side, (key, current) -> window));
        return false;
    }

    /**
     * 检查候选节点能否完成物理交接；复用画像内的胶囊、停机、单控释放约束。
     *
     * @param context 上下文
     * @param request 清零前画像
     * @param decision 待检查的下机节点
     * @param requireProductionEnd 次日喷砂交接是否必须有前料完工依据
     * @return 实际物理可释放时间不晚于候选节点
     */
    private boolean isPhysicalReleaseFeasible(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision, boolean requireProductionEnd) {
        LhShiftConfigVO productionStart = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                context.getScheduleWindowShifts(), request.getStartDate());
        if (request.isReductionProductionAllocated()) {
            OffMachineDecision stopped = this.releaseResolver.resolve(request, decision,
                    context.getScheduleWindowShifts(), productionStart.getShiftStartDateTime());
            return (!requireProductionEnd || stopped.getProductionEndTime() != null)
                    && !stopped.getOccupancyEndTime().after(decision.getOffMachineTime());
        }
        int quantity = this.resolveProfileQuantity(context, request, productionStart, decision);
        Date completed = request.getProfile().completionTime(quantity);
        if (requireProductionEnd && completed == null) {
            return false;
        }
        Date physicalReady = request.getProfile().physicalReadyTime(
                Objects.nonNull(completed) ? completed : productionStart.getShiftStartDateTime(),
                decision.getRuleOffMachineTime(), request.getHistoricalSandBlastWindows());
        return Objects.nonNull(physicalReady) && !physicalReady.after(decision.getOffMachineTime());
    }

    /**
     * 按前料生产截止决定是否补量，再统一发布实际完工和交接时刻。
     *
     * @param context 上下文
     * @param request 已选物理机台及清零前画像
     * @param decision 日期循环计算出的规则边界
     * @return 按最终生产量计算的独立物理释放决策
     */
    private OffMachineDecision applyProductionBoundary(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        LhShiftConfigVO productionStart = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                shifts, request.getStartDate());
        if (request.getCrossDayHandoffShift() != null) {
            Date deadline = request.limitProductionTime(request.getCrossDayHandoffShift().getShiftStartDateTime());
            request.getProfile().limitAllocatedProduction(deadline);
            decision.setEarlyReleaseStart(deadline);
        } else if (request.getEarlyProductionDate() != null) {
            this.applyEarlyProduction(context, request, decision);
            if (request.getProductionDeadline() != null) {
                request.getProfile().limitAllocatedProduction(request.getProductionDeadline());
            }
        }
        // 日末降模保留既定前缀与末台尾量，等联合决策完成再按最终节点补空班。
        if (decision.getEarlyReleaseStart() == null && !request.isReductionProductionAllocated()) {
            this.allocateWaitingProduction(context, request, decision, shifts, productionStart);
        }
        OffMachineDecision actual = this.releaseResolver.resolve(request, decision, shifts,
                productionStart.getShiftStartDateTime());
        this.registerReleaseDecision(context, request, actual);
        return actual;
    }

    /**
     * 按冻结的逐班分配提交实排量，夜间补满后在班末或更早的硬截止交机。
     *
     * @param context 本批排程窗口
     * @param request 已确定的原机和逐班额度
     * @param decision 原下机决定
     */
    private void applyEarlyProduction(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision) {
        int offset = 0;
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        int[] quantities = request.getEarlyShiftQuantities();
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            LocalDate date = this.toLocalDate(shift.getWorkDate());
            if (date.isBefore(request.getEarlyProductionDate())) {
                continue;
            }
            if (offset == 0) {
                decision.setEarlyReleaseStart(request.resolveEarlyHandoffStart(
                        shift.getShiftStartDateTime(), decision.getRuleOffMachineTime()));
            }
            int quantity = offset < quantities.length ? quantities[offset] : 0;
            if (request.limitsEarlyProductionAtRuleTime() && decision.getRuleOffMachineTime() != null && quantity > 0
                    && decision.getRuleOffMachineTime().before(shift.getShiftEndDateTime())) {
                quantity = request.getProfile().waitingShiftQuantity(position, quantity, decision.getRuleOffMachineTime(),
                        request.getHistoricalSandBlastWindows());
            }
            request.getProfile().writeShiftPlan(request.getProfile().getOriginals(), position, quantity);
            offset++;
        }
        decision.setReason("续作按月计划正常班产分配后提前下机");
        log.info("续作按月计划提前下机, 批次={}, 物料={}, 状态={}, 机台={}, 业务日={}, 正常额度={}, 冻结班量={}, 最早交接={}",
                context.getBatchNo(), request.getSourceSku().getMaterialCode(), request.getSourceSku().getProductStatus(),
                request.getProfile().getOriginals().get(0).getLhMachineCode(), request.getEarlyProductionDate(),
                request.getEarlyProductionQty(), java.util.Arrays.toString(quantities), decision.getEarlyReleaseStart());
    }

    /**
     * 按原机真实产能和共享余量回写允许等待生产的班次。
     *
     * @param context 当前批次上下文
     * @param request 已冻结的前料及原机画像
     * @param decision 候选交接节点
     * @param shifts 完整排程窗口
     * @param productionStart 可回写的首个班次
     */
    private void allocateWaitingProduction(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision, List<LhShiftConfigVO> shifts, LhShiftConfigVO productionStart) {
        List<LhScheduleResult> originals = request.getProfile().getOriginals();
        List<LhScheduleResult> proposed = originals.stream()
                .map(result -> BeanUtil.copyProperties(result, LhScheduleResult.class)).collect(Collectors.toList());
        // 原画像提供真实产能，SKU共享余量限制实际补量；不得挤占其他已保留机台或虚增尾量。
        int quantity = this.resolveProfileQuantity(context, request, productionStart, decision);
        request.getProfile().writePlan(proposed, quantity);
        for (int side = 0; side < originals.size(); side++) {
            LhScheduleResult result = originals.get(side);
            LhScheduleResult proposal = proposed.get(side);
            for (LhShiftConfigVO shift : shifts) {
                if (shift.getShiftStartDateTime().before(productionStart.getShiftStartDateTime())) {
                    continue;
                }
                int index = shift.getShiftIndex();
                ShiftFieldUtil.setShiftPlanQty(result, index, ShiftFieldUtil.getShiftPlanQty(proposal, index),
                        ShiftFieldUtil.getShiftStartTime(proposal, index), ShiftFieldUtil.getShiftEndTime(proposal, index));
                ShiftFieldUtil.appendShiftAnalysis(result, index, TIMED_OFF_ANALYSIS);
            }
            // 原对象身份保留，来源 SKU 与机台分配索引继续引用同一份结果。
            context.getEndingFillAllowedOverQtyMap().remove(result);
            context.getEndingFillBeforeQtyMap().remove(result);
            context.getSharedEmbryoEndingStaggerAllowedOverQtyMap().remove(result);
        }
    }

    /**
     * 将同一物理释放事实回写各侧，保留原结果身份及预演快照中的旧决策对象。
     *
     * @param context 本批上下文
     * @param request 已冻结的物理机台请求
     * @param decision 新生成的最终释放决策
     */
    private void registerReleaseDecision(LhScheduleContext context, TimedMachineOffRequest request,
            OffMachineDecision decision) {
        request.getProfile().getOriginals().forEach(result ->
                context.getTimedMachineOffDecisionMap().put(result, decision));
        for (LhScheduleResult result : request.getProfile().getOriginals()) {
            ResultShiftTimeUtil.refreshSummary(context, result);
            this.updateReleaseBoundary(context, result, decision);
        }
        String detail = String.format("工厂=%s, 批次=%s, SKU=%s, 状态=%s, 机台=%s, 规则节点=%s, "
                        + "前料总量=%s, 实际完成=%s, 物理释放=%s, 后料动作=需独立校验",
                context.getFactoryCode(), context.getBatchNo(), request.getSourceSku().getMaterialCode(),
                request.getSourceSku().getProductStatus(),
                request.getProfile().getOriginals().get(0).getLhMachineCode(),
                LhScheduleTimeUtil.formatDateTime(decision.getRuleOffMachineTime()), decision.getScheduledQty(),
                LhScheduleTimeUtil.formatDateTime(decision.getProductionEndTime()),
                LhScheduleTimeUtil.formatDateTime(decision.getOccupancyEndTime()));
        PriorityTraceLogHelper.appendProcessLog(context, "按时间下机实际释放", detail);
        log.info("按时间下机实际释放, {}", detail);
    }

    /**
     * 保留需求日前实际前缀，仅用同SKU未分配余量补足等待下机的生产，双侧按画像统一归整。
     *
     * @param context 上下文
     * @param request 当前物理机台请求
     * @param productionStart 需求日首个配置的早班或中班
     * @param decision 决策边界
     * @return 用于原画像写入的累计数量，不改变正式账本
     */
    private int resolveProfileQuantity(LhScheduleContext context, TimedMachineOffRequest request,
            LhShiftConfigVO productionStart, OffMachineDecision decision) {
        List<LhScheduleResult> own = request.getProfile().getOriginals();
        SkuScheduleDTO sku = request.getSourceSku();
        long otherQty = context.getScheduleResultList().stream().filter(result -> !own.contains(result))
                .filter(result -> StringUtils.equals(sku.getMaterialCode(), result.getMaterialCode())
                        && StringUtils.equals(sku.getProductStatus(), result.getProductStatus()))
                .mapToLong(ShiftFieldUtil::resolveScheduledQty).sum();
        long prefixQty = own.stream().mapToLong(result -> context.getScheduleWindowShifts().stream()
                .filter(shift -> shift.getShiftStartDateTime().before(productionStart.getShiftStartDateTime()))
                .mapToLong(shift -> {
                    Integer qty = ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex());
                    return Objects.nonNull(qty) ? qty : 0;
                }).sum()).sum();
        long tailBudget = Math.max(0L, this.quantityResolver.previewProductionRemainingQty(context, sku)
                - otherQty - prefixQty);
        long profileLimit = request.getProfile().quantityUntil(productionStart.getShiftStartDateTime()) + tailBudget;
        return request.getProfile().floorQuantity((int) Math.min(profileLimit,
                request.getProfile().quantityUntil(request.limitProductionTime(decision.getOccupancyEndTime()))));
    }

    /**
     * 保留强制下机、已提交其他物料及同物料多状态专用链的原有时间语义。
     *
     * @param context 上下文
     * @param request 已选物理机台
     * @return 是否有不能搬动的既定时间边界
     */
    public boolean hasFixedRelease(LhScheduleContext context, TimedMachineOffRequest request) {
        List<LhScheduleResult> own = request.getProfile().getOriginals();
        for (LhScheduleResult result : own) {
            String code = result.getLhMachineCode();
            MachineScheduleDTO machine = context.getMachineScheduleMap().get(code);
            if ((context.getPreviousAlternateReleaseEventMap().containsKey(code)
                    && !this.isAdjustablePreviousAlternate(context, request, code))
                    || context.getOnlySandBlastContinuationReleaseWindowMap().containsKey(code)
                    || context.getContinuationTemporaryFaultTransferEventMap().containsKey(code)
                    || context.isContinuousStopHoldMachine(code)
                    || (context.getContinuationSurplusEndingAllocatedResults().contains(result)
                    && request.getDesignatedHandoffShift() == null
                    && StructureEndingContinuationPolicy.state(context, request.getSourceSku()) == null)
                    || (Objects.nonNull(machine) && !CollectionUtils.isEmpty(machine.getMaintenanceWindowList())
                    && machine.getMaintenanceWindowList().stream().anyMatch(window -> window.isForceDown()))) {
                return true;
            }
            if (context.getScheduleResultList().stream().anyMatch(other -> !own.contains(other)
                    && StringUtils.equals(code, other.getLhMachineCode())
                    && (ShiftFieldUtil.resolveScheduledQty(other) > 0 || Objects.nonNull(other.getMouldChangeStartTime())))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断普通异料历史交替是否允许随时间下机同步释放。
     *
     * @param context 本批上下文
     * @param request 普通降模请求
     * @param code 运行态机台编码
     * @return 普通异料历史交替可参与动态下机
     */
    private boolean isAdjustablePreviousAlternate(LhScheduleContext context, TimedMachineOffRequest request, String code) {
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(code);
        return Objects.nonNull(event) && !event.isRemainderFinishDeferred() && !event.isSingleMouldReplacement()
                && !event.isBeforeMaterialNotScheduled()
                && (request.getDesignatedHandoffShift() != null || !request.getSourceSku().isStrictTargetQty())
                && StringUtils.equals(event.getMaterialCode(), request.getSourceSku().getMaterialCode())
                && !StringUtils.equals(event.getPlan().getBeforeMaterialCode(), event.getPlan().getAfterMaterialCode());
    }

    /**
     * 统一扣账及机台状态汇总后发布事实，避免零量清理或末班反算覆盖真实交接时间。
     *
     * @param context 已完成统一续作扣账的上下文
     */
    public void publishReleasedState(LhScheduleContext context) {
        for (TimedMachineOffRequest request : context.getTimedMachineOffRequests()) {
            OffMachineDecision previous = context.getTimedMachineOffDecisionMap()
                    .get(request.getProfile().getOriginals().get(0));
            if (Objects.isNull(previous)) {
                continue;
            }
            LhShiftConfigVO productionStart = TimedMachineOffReleaseResolver.resolveProductionStartShift(
                    context.getScheduleWindowShifts(), request.getStartDate());
            OffMachineDecision decision = this.releaseResolver.resolve(request, previous,
                    context.getScheduleWindowShifts(), productionStart.getShiftStartDateTime());
            this.registerReleaseDecision(context, request, decision);
            for (LhScheduleResult result : request.getProfile().getOriginals()) {
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
                machine.setEstimatedEndTime(decision.getOccupancyEndTime());
                machine.setCurrentMaterialCode(result.getMaterialCode());
                machine.setCurrentMaterialDesc(result.getMaterialDesc());
                machine.setEnding(Objects.nonNull(decision.getOffMachineTime()));
                LhMouldCodeUtil.resolveInMachineMouldCodeSet(context, result.getLhMachineCode()).forEach(mould ->
                        context.getPreScheduledMouldReleaseTimeMap().put(mould, decision.getOccupancyEndTime()));
                this.refreshCapacityAndIndex(context, request, result, decision);
                if (ShiftFieldUtil.resolveScheduledQty(result) > 0) {
                    result.setSpecEndTime(decision.getOccupancyEndTime());
                    result.setTdaySpecEndTime(decision.getOccupancyEndTime());
                }
            }
        }
    }

    /**
     * 同步实际有量末班、历史交替退出的前料身份及分组释放日期，保留释放前的生产量。
     *
     * @param context 上下文
     * @param result 原机台结果
     * @param decision 最终决策
     */
    private void updateReleaseBoundary(LhScheduleContext context, LhScheduleResult result, OffMachineDecision decision) {
        int lastProductionShift = context.getScheduleWindowShifts().stream()
                .filter(shift -> !shift.getShiftEndDateTime().after(decision.getOccupancyEndTime())
                        || (Objects.nonNull(ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()))
                        && ShiftFieldUtil.getShiftPlanQty(result, shift.getShiftIndex()) > 0))
                .mapToInt(LhShiftConfigVO::getShiftIndex).max().orElse(0);
        context.registerContinuousReducedMachineReleaseBoundary(result.getLhMachineCode(), lastProductionShift);
        String groupKey = MonthPlanDateResolver.buildMaterialStatusKey(result.getMaterialCode(), result.getProductStatus());
        PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap().get(result.getLhMachineCode());
        if (Objects.nonNull(event)) {
            // 历史承接按释放时刻和前料身份排除已下机的机台，当天已生产的前料仍计入产量。
            event.setOfflineTime(decision.getOccupancyEndTime());
            context.getPreviousAlternateReleasedMachineTimeMap().put(result.getLhMachineCode(), decision.getOccupancyEndTime());
            context.getPreviousAlternateReleasedSkuKeyMap().put(result.getLhMachineCode(), groupKey);
        }
        context.markContinuousStopHoldMachineReleased(result.getLhMachineCode());
        // 该键与既有降模分组一致，正式补偿阶段从新的释放业务日评估需求。
        LocalDate releaseDate = context.getTimedMachineOffDecisionMap().entrySet().stream()
                .filter(entry -> StringUtils.equals(result.getMaterialCode(), entry.getKey().getMaterialCode())
                        && StringUtils.equals(result.getProductStatus(), entry.getKey().getProductStatus()))
                .map(entry -> TimedMachineOffReleaseResolver.resolveReleaseBusinessDate(
                        context.getScheduleWindowShifts(), entry.getValue().getOccupancyEndTime()))
                .max(LocalDate::compareTo).orElse(TimedMachineOffReleaseResolver.resolveReleaseBusinessDate(
                        context.getScheduleWindowShifts(), decision.getOccupancyEndTime()));
        // 未参与本次调整的既定降模机台仍贡献分组末次释放日；旧模拟节点不再单向累积。
        for (LhScheduleResult other : context.getScheduleResultList()) {
            if (context.getTimedMachineOffDecisionMap().containsKey(other)
                    || !StringUtils.equals(result.getMaterialCode(), other.getMaterialCode())
                    || !StringUtils.equals(result.getProductStatus(), other.getProductStatus())) {
                continue;
            }
            Integer boundary = context.getContinuousReducedMachineReleaseBoundaryShiftIndex(other.getLhMachineCode());
            if (Objects.nonNull(boundary) && Objects.nonNull(other.getSpecEndTime())) {
                LocalDate otherDate = TimedMachineOffReleaseResolver.resolveReleaseBusinessDate(
                        context.getScheduleWindowShifts(), other.getSpecEndTime());
                if (otherDate.isAfter(releaseDate)) {
                    releaseDate = otherDate;
                }
            }
        }
        // 零量行可能已经移除，仍从降模来源身份和独立机台释放事实保留其他机台的晚释放。
        for (Map.Entry<String, Map<String, SkuScheduleDTO>> entry
                : context.getReducedContinuationMachineBeforeSkuMap().entrySet()) {
            boolean timedMachine = context.getTimedMachineOffDecisionMap().keySet().stream()
                    .anyMatch(original -> StringUtils.equals(
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(entry.getKey()),
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(original.getLhMachineCode())));
            boolean sameGroup = entry.getValue().values().stream().anyMatch(sku ->
                    StringUtils.equals(result.getMaterialCode(), sku.getMaterialCode())
                            && StringUtils.equals(result.getProductStatus(), sku.getProductStatus()));
            if (timedMachine || !sameGroup) {
                continue;
            }
            Date released = context.getPreviousAlternateReleasedMachineTimeMap().get(entry.getKey());
            MachineScheduleDTO otherMachine = context.getMachineScheduleMap().get(entry.getKey());
            if (Objects.isNull(released) && Objects.nonNull(otherMachine)) {
                released = otherMachine.getEstimatedEndTime();
            }
            if (Objects.nonNull(released)) {
                LocalDate otherDate = TimedMachineOffReleaseResolver.resolveReleaseBusinessDate(
                        context.getScheduleWindowShifts(), released);
                if (otherDate.isAfter(releaseDate)) {
                    releaseDate = otherDate;
                }
            }
        }
        context.registerReducedContinuationGroupLastReleaseDate(groupKey, releaseDate);
    }

    /**
     * 从精确物理释放时刻刷新班内剩余容量；后料仍按自身节拍、换模和首检重新计算。
     *
     * @param context 上下文
     * @param request 原物理产能画像
     * @param result 当前侧结果
     * @param decision 实际占用边界
     */
    private void refreshCapacityAndIndex(LhScheduleContext context, TimedMachineOffRequest request,
            LhScheduleResult result, OffMachineDecision decision) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
        int[] machineCapacity = machine.getShiftRemainingCapacity();
        int[] contextCapacity = context.getMachineShiftCapacityMap().get(result.getLhMachineCode());
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts();
        int side = request.getProfile().getOriginals().indexOf(result);
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            int remaining = request.getProfile().remainingCapacityAfter(side, position, decision.getOccupancyEndTime());
            int index = shift.getShiftIndex();
            if (Objects.nonNull(machineCapacity) && index < machineCapacity.length) {
                machineCapacity[index] = remaining;
            }
            if (Objects.nonNull(contextCapacity) && index < contextCapacity.length) {
                contextCapacity[index] = remaining;
            }
            LocalDate date = this.toLocalDate(shift.getWorkDate());
            boolean occupied = shifts.stream().filter(candidate -> Objects.equals(candidate.getWorkDate(), shift.getWorkDate()))
                    .map(candidate -> ShiftFieldUtil.getShiftPlanQty(result, candidate.getShiftIndex()))
                    .filter(Objects::nonNull).anyMatch(quantity -> quantity > 0);
            if (occupied) {
                context.recordScheduledMachine(date, result.getStructureName(), result.getMaterialCode(),
                        result.getProductStatus(), result.getLhMachineCode());
            } else {
                context.removeScheduledMachine(date, result.getStructureName(), result.getMaterialCode(),
                        result.getProductStatus(), result.getLhMachineCode());
            }
        }
        ResultShiftTimeUtil.refreshMachine(context, result);
        // 零量行已被清理时，通用汇总不能推翻独立释放事实。
        machine.setEstimatedEndTime(decision.getOccupancyEndTime());
    }

    /**
     * 按满额优先于中位偏好的顺序解释命中的业务规则。
     *
     * @param morning 早班占用
     * @param middle 中班占用
     * @param morningMax 早班上限
     * @return 与优先级一致的命中原因
     */
    private String resolveRuleReason(int morning, int middle, int morningMax) {
        if (morning >= morningMax) {
            return "6.1.5 早班已满，中班未满，优先中班";
        }
        if (2L * morning <= morningMax) {
            return "6.1.2 早班不超过中位值";
        }
        if (2L * middle <= morningMax) {
            return "6.1.3 早班超过中位值，中班不超过中位值";
        }
        return "6.1.4 早中班均超过中位值，早班未满";
    }

    /**
     * 查找指定业务日与班别对应的真实窗口班次。
     *
     * @param shifts 实际班次
     * @param date 业务日
     * @param type 班次类型
     * @return 对应班次，窗口不存在则为空
     */
    private LhShiftConfigVO findShift(List<LhShiftConfigVO> shifts, LocalDate date, String type) {
        return shifts.stream().filter(shift -> date.equals(this.toLocalDate(shift.getWorkDate()))
                && StringUtils.equals(type, shift.getShiftType())).findFirst().orElse(null);
    }

    /**
     * 将排程时间转换为运行环境的业务日期。
     *
     * @param time 业务时间
     * @return 所属本地日期
     */
    private LocalDate toLocalDate(Date time) {
        return time.toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /** @param context 上下文 @param sku 来源SKU @param machine 机台 @param date 判断日 @param morning 早班占用
     * @param middle 中班占用 @param morningMax 早班上限 @param middleMax 中班上限 @param dailyMax 每日上限
     * @param decision 最终决策，顺延时为空 @param reason 命中规则 */
    private void logDecision(LhScheduleContext context, SkuScheduleDTO sku, String machine, LocalDate date,
            int morning, int middle, int morningMax, int middleMax, int dailyMax,
            OffMachineDecision decision, String reason) {
        String detail = String.format("工厂=%s, 批次=%s, SKU=%s, 状态=%s, 机台=%s, 判断日期=%s, "
                        + "早班=%s/%s, 中班=%s/%s, 每日上限=%s, 中位阈值=%s, 最终班次=%s, 最终下机时间=%s, 规则=%s",
                context.getFactoryCode(), context.getBatchNo(), sku.getMaterialCode(), sku.getProductStatus(), machine,
                date, morning, morningMax, middle, middleMax, dailyMax, morningMax / 2.0,
                Objects.nonNull(decision) ? decision.getShift() : null,
                Objects.nonNull(decision) ? LhScheduleTimeUtil.formatDateTime(decision.getOffMachineTime()) : null, reason);
        log.info("按时间下机班次决策, {}", detail);
        PriorityTraceLogHelper.appendProcessLog(context, "按时间下机班次决策", detail);
    }
}
