package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.engine.schedule.ScheduleProcessTraceEvent;
import com.zlt.aps.common.engine.schedule.ScheduleScoreResult;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleTailQuotaLedger;
import com.zlt.aps.common.engine.schedule.engine.MachineAssignmentEngine;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleNewSpecInfoModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleRuleTrace;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;
import org.slf4j.Logger;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧机台分配规则轨迹与结构化日志公共支持工具。
 *
 * <p>所有日志均通过调用方传入的 {@link Logger} 输出，确保日志名、appender 断言与
 * TM/TC 各自既有行为完全一致。</p>
 */
public final class ExtrusionAssignTraceSupport {

    private static final DateTimeFormatter SCHEDULE_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /**
     * 工具类禁止实例化。
     */
    private ExtrusionAssignTraceSupport() {
    }

    /**
     * 获取或创建任务对应的规则轨迹对象。
     *
     * @param context       排程上下文
     * @param task          任务草稿
     * @param traceSupplier 轨迹工厂
     * @param <R>           轨迹类型
     * @return 规则轨迹对象
     */
    @SuppressWarnings("unchecked")
    public static <R extends ScheduleRuleTrace> R traceOf(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            Supplier<R> traceSupplier) {
        return context.getRuleTraceMap().computeIfAbsent(task.getBusinessKey(), key -> traceSupplier.get());
    }

    /**
     * 写入机台过滤证据。
     *
     * @param context       排程上下文
     * @param task          任务草稿
     * @param candidate     候选机台
     * @param resultCode    结果编码（PASS/REJECT）
     * @param reasonCode    原因编码
     * @param reasonDesc    原因描述
     * @param traceSupplier 轨迹工厂
     * @param <R>           轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addFilterTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            ScheduleMachineCandidateModel candidate,
            String resultCode,
            String reasonCode,
            String reasonDesc,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("machineCode", candidate.getMachineCode());
        evidence.put("remainCapacity", candidate.getRemainCapacity());
        evidence.put("reasonCode", reasonCode);
        evidence.put("reasonDesc", reasonDesc);
        traceOf(context, task, traceSupplier).addRuleHit("MACHINE_FILTER", resultCode, evidence);
    }

    /**
     * 写入机台评分证据。
     *
     * @param context       排程上下文
     * @param task          任务草稿
     * @param candidate     候选机台
     * @param scoreResult   评分结果
     * @param traceSupplier 轨迹工厂
     * @param <R>           轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addScoreTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            ScheduleMachineCandidateModel candidate,
            ScheduleScoreResult scoreResult,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("machineCode", candidate.getMachineCode());
        evidence.put("strategyCode", scoreResult == null ? null : scoreResult.getStrategyCode());
        evidence.put("score", scoreResult == null ? null : scoreResult.getTotalScore());
        evidence.put("scoreItems", scoreResult == null ? null : scoreResult.getScoreItems());
        evidence.put("description", scoreResult == null ? null : scoreResult.getDescription());
        evidence.put("remainCapacity", candidate.getRemainCapacity());
        evidence.put("machineSpeed", candidate.getMachineSpeed());
        traceOf(context, task, traceSupplier).addRuleHit("MACHINE_SCORE", "PASS", evidence);
    }

    /**
     * 写入机台分配最终结果证据。
     *
     * @param context             排程上下文
     * @param task                任务草稿
     * @param resultCode          分配结果编码
     * @param selectedMachineCode 选中机台编码
     * @param reasonCode          原因编码
     * @param reasonDesc          原因描述
     * @param traceSupplier       轨迹工厂
     * @param <R>                 轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addAssignTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            String resultCode,
            String selectedMachineCode,
            String reasonCode,
            String reasonDesc,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("selectedMachineCode", selectedMachineCode);
        evidence.put("reasonCode", reasonCode);
        evidence.put("reasonDesc", reasonDesc);
        traceOf(context, task, traceSupplier).addRuleHit("MACHINE_ASSIGN", resultCode, evidence);
    }

    /**
     * 写入小料/小胶种连续生产规则轨迹。
     *
     * @param context             排程上下文
     * @param task                任务草稿
     * @param paramCode           小胶种参数编码
     * @param originalMachineCode 原绑定机台编码
     * @param selectedMachineCode 当前选中机台编码
     * @param switched            是否发生切换
     * @param switchReason        切换原因
     * @param traceSupplier       轨迹工厂
     * @param <R>                 轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addSmallGlueContinuousTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            String paramCode,
            String originalMachineCode,
            String selectedMachineCode,
            boolean switched,
            String switchReason,
            Supplier<R> traceSupplier) {
        if (task == null || !Boolean.TRUE.equals(task.getSmallGlueFlag()) || StrUtil.isBlank(task.getGlueCode())) {
            return;
        }
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("paramCode", paramCode);
        evidence.put("glueCode", task.getGlueCode());
        evidence.put("originalMachineCode", originalMachineCode);
        evidence.put("selectedMachineCode", selectedMachineCode);
        evidence.put("firstBind", StrUtil.isBlank(originalMachineCode) && StrUtil.isNotBlank(selectedMachineCode));
        evidence.put("switched", switched);
        evidence.put("switchReason", switchReason);
        traceOf(context, task, traceSupplier).addRuleHit("SMALL_GLUE_CONTINUOUS",
                selectedMachineCode == null ? "REJECT" : "PASS", evidence);
    }

    /**
     * 保存来源班次候选机台失败和顺延判定证据，供解释表还原顺延原因。
     *
     * @param context             排程上下文
     * @param sourceTask          来源任务
     * @param candidates          来源班次候选机台
     * @param carryoverSourceType 顺延来源类型
     * @param carryoverQty        待顺延计划量
     * @param traceSupplier       轨迹工厂
     * @param <R>                 轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addSourceCarryoverFailureTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel sourceTask,
            List<? extends ScheduleMachineCandidateModel> candidates,
            String carryoverSourceType,
            BigDecimal carryoverQty,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("sourceTask", sourceTask == null ? null : sourceTask.getBusinessKey());
        evidence.put("sourceShiftOrder", sourceTask == null ? null : sourceTask.getShiftOrder());
        evidence.put("sourcePlanQty", sourceTask == null ? null : sourceTask.getPlanQty());
        evidence.put("planCalcOrderIndex", sourceTask == null ? null : sourceTask.getPlanCalcOrderIndex());
        evidence.put("baseSortIndex", sourceTask == null ? null : sourceTask.getBaseSortIndex());
        evidence.put("machineAssignmentSequence", sourceTask == null
                ? null : sourceTask.getMachineAssignmentSequence());
        evidence.put("carryoverQty", carryoverQty);
        evidence.put("sourceType", carryoverSourceType);
        evidence.put("sourceReasonCode", carryoverSourceType);
        evidence.put("sourceReasonDesc", resolveCarryoverReasonDesc(carryoverSourceType));
        evidence.put("candidateCount", candidates == null ? 0 : candidates.size());
        evidence.put("passedCandidateCount", 0);
        evidence.put("rejectReasonSummary", summarizeRejectReasons(candidates));
        evidence.put("candidateDetails", buildCarryoverCandidateDetails(candidates));
        evidence.put("nextStep", "从来源班次下一班开始重新过滤、评分并尝试承接");
        String ruleCode = "MACHINE_SHIFT_BLOCKED_CARRYOVER".equals(carryoverSourceType)
                ? "MACHINE_SHIFT_BLOCKED_CARRYOVER"
                : "CAPACITY_BLOCKED_CARRYOVER";
        traceOf(context, sourceTask, traceSupplier).addRuleHit(ruleCode, "REJECT", evidence);
    }

    /**
     * 写入顺延承接证据，并在跨任务顺延时同步在来源任务记录目标承接摘要。
     *
     * @param context            排程上下文
     * @param targetTask         目标任务
     * @param sourceTask         来源任务
     * @param sourceType         顺延来源类型
     * @param carryoverQty       顺延量
     * @param sourceShiftOrder   来源班次
     * @param targetShiftOrder   目标班次
     * @param targetMachineCode  目标机台
     * @param beforeMergeQty     合并前计划量
     * @param afterMergeQty      合并后计划量
     * @param merged             是否合并到既有任务
     * @param capacityLimitedQty 原始产能受限量
     * @param capacityRoundedQty 产能补整卷后的承接量
     * @param actualAssignedQty  实际承接量
     * @param remainingQty       剩余未排量
     * @param curlLengthResolver 卷曲长度解析器
     * @param traceSupplier      轨迹工厂
     * @param <T>                任务类型
     * @param <R>                轨迹类型
     */
    public static <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void addCarryoverTrace(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            T targetTask,
            T sourceTask,
            String sourceType,
            BigDecimal carryoverQty,
            Integer sourceShiftOrder,
            Integer targetShiftOrder,
            String targetMachineCode,
            BigDecimal beforeMergeQty,
            BigDecimal afterMergeQty,
            boolean merged,
            BigDecimal capacityLimitedQty,
            BigDecimal capacityRoundedQty,
            BigDecimal actualAssignedQty,
            BigDecimal remainingQty,
            Function<T, BigDecimal> curlLengthResolver,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("sourceType", sourceType);
        evidence.put("sourceShiftOrder", sourceShiftOrder);
        evidence.put("sourceTask", sourceTask == null ? null : sourceTask.getBusinessKey());
        evidence.put("carryoverQty", carryoverQty);
        evidence.put("targetShiftOrder", targetShiftOrder);
        evidence.put("targetMachineCode", targetMachineCode);
        evidence.put("planCalcOrderIndex", targetTask == null ? null : targetTask.getPlanCalcOrderIndex());
        evidence.put("baseSortIndex", targetTask == null ? null : targetTask.getBaseSortIndex());
        evidence.put("machineAssignmentSequence", targetTask == null
                ? null : targetTask.getMachineAssignmentSequence());
        evidence.put("merged", merged);
        evidence.put("beforeMergePlanQty", beforeMergeQty);
        evidence.put("afterMergePlanQty", afterMergeQty);
        BigDecimal normalizedCapacityLimitedQty = nvl(capacityLimitedQty);
        BigDecimal normalizedCapacityRoundedQty = nvl(capacityRoundedQty);
        BigDecimal normalizedActualAssignedQty = nvl(actualAssignedQty);
        evidence.put("capacityLimitedQty", normalizedCapacityLimitedQty);
        evidence.put("capacityRoundedQty", normalizedCapacityRoundedQty);
        evidence.put("capacityAssignedQty", normalizedCapacityRoundedQty);
        evidence.put("capacityRoundAdjustQty", normalizedCapacityRoundedQty
                .subtract(normalizedCapacityLimitedQty).max(BigDecimal.ZERO));
        evidence.put("curlRollLength", targetTask == null ? BigDecimal.ZERO : curlLengthResolver.apply(targetTask));
        evidence.put("actualAssignedQty", normalizedActualAssignedQty);
        evidence.put("actualResourceConsumptionQty", normalizedActualAssignedQty);
        evidence.put("remainingQty", nvl(remainingQty).max(BigDecimal.ZERO));
        String ruleCode = "CAPACITY_BLOCKED_CARRYOVER".equals(sourceType)
                ? "CAPACITY_BLOCKED_CARRYOVER" : "PLAN_QTY_CARRYOVER";
        traceOf(context, targetTask, traceSupplier).addRuleHit(ruleCode, "PASS", evidence);
        if (sourceTask != null && sourceTask != targetTask) {
            Map<String, Object> sourceEvidence = new LinkedHashMap<>(evidence);
            sourceEvidence.put("sourceEvidenceType", "CARRYOVER_TARGET_ASSIGNMENT");
            traceOf(context, sourceTask, traceSupplier).addRuleHit(ruleCode, "PASS", sourceEvidence);
        }
    }

    /**
     * 在任务进入机台任务链后记录实际产能扣减，并延后到机台评分日志之后渲染。
     *
     * @param context            排程上下文
     * @param task               已承接任务
     * @param candidate          承接机台运行态
     * @param beforeAssignQty    分配前待承接量
     * @param capacityLimitedQty 原始产能受限量
     * @param capacityRoundedQty 产能补整卷后的承接量
     * @param assignedQty        本次实际承接量
     * @param overflowQty        本次未承接的溢出量
     * @param splitDesc          承接或拆分说明
     * @param productLabel       产品代码标签（如“胎面代码”/“胎侧代码”）
     * @param engine             公共机台分配引擎
     * @param curlLengthResolver 卷曲长度解析器
     * @param <T>                任务类型
     */
    public static <T extends ScheduleTaskDraftModel> void appendCapacityDeductProcessLog(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            T task,
            ScheduleMachineCandidateModel candidate,
            BigDecimal beforeAssignQty,
            BigDecimal capacityLimitedQty,
            BigDecimal capacityRoundedQty,
            BigDecimal assignedQty,
            BigDecimal overflowQty,
            String splitDesc,
            String productLabel,
            MachineAssignmentEngine<?, T, ?> engine,
            Function<T, BigDecimal> curlLengthResolver) {
        Map<String, Object> evidence = candidate == null || candidate.getEvidence() == null
                ? Collections.emptyMap() : candidate.getEvidence();
        BigDecimal beforeRemainCapacity = candidate == null ? BigDecimal.ZERO : nvl(candidate.getRemainCapacity());
        BigDecimal afterRemainCapacity = beforeRemainCapacity.subtract(nvl(assignedQty)).max(BigDecimal.ZERO);
        BigDecimal normalizedCapacityLimitedQty = nvl(capacityLimitedQty);
        BigDecimal normalizedCapacityRoundedQty = nvl(capacityRoundedQty);
        BigDecimal capacityRoundAdjustQty = normalizedCapacityRoundedQty
                .subtract(normalizedCapacityLimitedQty).max(BigDecimal.ZERO);
        BigDecimal capacityOveruseQty = nvl(assignedQty).subtract(beforeRemainCapacity).max(BigDecimal.ZERO);
        BigDecimal currentSpecSwitchDeduct = nvl(task.getPreviousSpecSwitchHours())
                .multiply(nvl(task.getMachineSpeed()));
        BigDecimal currentGlueSwitchDeduct = nvl(task.getPreviousGlueSwitchCapacityDeduct());
        BigDecimal curlLength = curlLengthResolver.apply(task);
        context.appendDeferredTaskProcessLog(task.getBusinessKey(), task.getShiftOrder(),
                "产能扣减：" + productLabel + "={0}，机台={1}，班次={2}，最大产能={3}，检修扣减={4}，已排计划量扣减={5}，已发生切换扣减={6}，本次规格切换扣减={7}，本次胶料切换扣减={8}，分配前待承接量={9}，分配前剩余产能={10}，本次分配量={11}，分配后剩余产能={12}，溢出量={13}，拆分原因={14}；原始产能受限量={15}米，有效卷曲长度={16}米，产能数量规则调整后量={17}米，产能补量={18}米，实际资源消耗量={19}米，产能超用量={20}米",
                task.getProcessCode(), candidate == null ? "未提供" : candidate.getMachineCode(), task.getShiftOrder(),
                engine.getCandidateEvidenceDecimal(evidence, "maxCapacity"),
                engine.getCandidateEvidenceDecimal(evidence, "maintenanceCapacityDeduct"),
                engine.getCandidateEvidenceDecimal(evidence, "assignedPlanQty"),
                engine.getCandidateEvidenceDecimal(evidence, "existingSwitchCapacityDeduct"),
                currentSpecSwitchDeduct, currentGlueSwitchDeduct, nvl(beforeAssignQty), beforeRemainCapacity,
                nvl(assignedQty), afterRemainCapacity, nvl(overflowQty), splitDesc,
                normalizedCapacityLimitedQty, curlLength, normalizedCapacityRoundedQty,
                capacityRoundAdjustQty, nvl(assignedQty), capacityOveruseQty);
        context.appendDeferredTaskFullProcessTrace(task.getBusinessKey(), task.getShiftOrder(), new ScheduleProcessTraceEvent(
                "机台分配", task.getBusinessKey(), "机台产能即时扣减与拆分",
                "选中机台的班次容量账本、检修计划、已排任务和切换扣减。",
                "机台=" + (candidate == null ? "未提供" : candidate.getMachineCode()) + "，班次="
                        + task.getShiftOrder() + "，分配前待承接量=" + nvl(beforeAssignQty)
                        + "米（本轮之前该任务尚未被机台承接的余量），分配前剩余产能=" + beforeRemainCapacity + "米。",
                "分配前待承接量不是机台产能，而是本轮分配前该任务尚未被任何机台承接的计划量；首次承接取当前任务计划量，拆分、合并或顺延后取上一次分配后的剩余量。"
                        + "先按待承接量与本轮可用产能计算原始受限量，再按当前任务数量规则结算；工装结算后以实际承接量进入任务链。",
                "本轮待承接量=" + nvl(beforeAssignQty) + "米；本次分配量=" + nvl(assignedQty)
                        + "米；溢出量=max(" + nvl(beforeAssignQty) + "-" + nvl(assignedQty)
                        + ",0)=" + nvl(overflowQty) + "米；规格切换扣减=" + currentSpecSwitchDeduct
                        + "米，胶料切换扣减=" + currentGlueSwitchDeduct + "米；原始产能受限量="
                        + normalizedCapacityLimitedQty + "米，有效卷曲长度=" + curlLength
                        + "米，产能数量规则调整后量=" + normalizedCapacityRoundedQty + "米，产能补量="
                        + capacityRoundAdjustQty + "米；实际资源消耗量=" + nvl(assignedQty) + "米；"
                        + "产能超用量=" + capacityOveruseQty + "米；"
                        + splitDesc + "。",
                "本次分配=" + nvl(assignedQty) + "米，分配后剩余产能=" + afterRemainCapacity
                        + "米，溢出=" + nvl(overflowQty) + "米。",
                nvl(overflowQty).compareTo(BigDecimal.ZERO) > 0
                        ? "已分配片段进入机台任务链，溢出量进入同班其他机台或后续班次。"
                        : "已分配数量进入机台任务链并参与最终落库。"
        ));
    }

    /**
     * 写入产能拆分证据，并在命中新规格提前排产时追加提前排产结果轨迹。
     *
     * @param context             排程上下文
     * @param task                当前任务
     * @param beforeAssignQty     拆分前待排量
     * @param capacityLimitedQty  原始产能受限量
     * @param capacityAssignedQty 产能数量规则调整后的承接量
     * @param assignedQty         本班实际分配量
     * @param overflowQty         顺延量
     * @param remainCapacity      本班分配前剩余产能
     * @param machineCode         选中机台编码
     * @param sameShift           是否同班接力拆分
     * @param sameShiftSplitType  同班拆分类型常量
     * @param nextShiftSplitType  跨班拆分类型常量
     * @param curlLengthResolver  卷曲长度解析器
     * @param traceSupplier       轨迹工厂
     * @param <T>                 任务类型
     * @param <R>                 轨迹类型
     */
    public static <T extends ScheduleTaskDraftModel, R extends ScheduleRuleTrace> void addCapacitySplitTrace(
            ScheduleContextModel<T, ?, R, ?, ?> context,
            T task,
            BigDecimal beforeAssignQty,
            BigDecimal capacityLimitedQty,
            BigDecimal capacityAssignedQty,
            BigDecimal assignedQty,
            BigDecimal overflowQty,
            BigDecimal remainCapacity,
            String machineCode,
            boolean sameShift,
            String sameShiftSplitType,
            String nextShiftSplitType,
            Function<T, BigDecimal> curlLengthResolver,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("shiftOrder", task.getShiftOrder());
        evidence.put("machineCode", machineCode);
        evidence.put("splitType", sameShift ? sameShiftSplitType : nextShiftSplitType);
        evidence.put("beforeAssignQty", beforeAssignQty);
        evidence.put("assignedQty", assignedQty);
        evidence.put("overflowQty", overflowQty);
        evidence.put("remainingQty", overflowQty);
        evidence.put("remainCapacity", remainCapacity);
        BigDecimal normalizedCapacityLimitedQty = nvl(capacityLimitedQty);
        BigDecimal normalizedCapacityAssignedQty = nvl(capacityAssignedQty);
        BigDecimal capacityRoundAdjustQty = normalizedCapacityAssignedQty
                .subtract(normalizedCapacityLimitedQty).max(BigDecimal.ZERO);
        evidence.put("capacityLimitedQty", normalizedCapacityLimitedQty);
        evidence.put("capacityAssignedQty", normalizedCapacityAssignedQty);
        evidence.put("capacityRoundedQty", normalizedCapacityAssignedQty);
        evidence.put("curlRollLength", curlLengthResolver.apply(task));
        evidence.put("capacityRoundAdjustQty", capacityRoundAdjustQty);
        evidence.put("rollRoundingAdjustQty", capacityRoundAdjustQty);
        evidence.put("actualResourceConsumptionQty", assignedQty);
        traceOf(context, task, traceSupplier).addRuleHit("CAPACITY_OVERFLOW_SPLIT",
                overflowQty.compareTo(BigDecimal.ZERO) > 0 ? "SPLIT" : "PASS", evidence);
        addNewSpecAdvanceResultTrace(context, task, assignedQty, overflowQty, machineCode, traceSupplier);
    }

    /**
     * 写入新规格提前排产后的机台分配结果证据。
     *
     * @param context       排程上下文
     * @param task          当前任务
     * @param assignedQty   本班实际分配量
     * @param overflowQty   顺延量
     * @param machineCode   选中机台编码
     * @param traceSupplier 轨迹工厂
     * @param <R>           轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addNewSpecAdvanceResultTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal assignedQty,
            BigDecimal overflowQty,
            String machineCode,
            Supplier<R> traceSupplier) {
        ScheduleNewSpecInfoModel newSpecInfo = task.getNewSpecInfo();
        if (newSpecInfo == null || !newSpecInfo.isNewSpecHit()) {
            return;
        }
        List<Integer> adjustedTargetWindow = newSpecInfo.getAdjustedTargetWindow();
        boolean advancedWindowHit = adjustedTargetWindow != null && adjustedTargetWindow.contains(task.getShiftOrder());
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("shiftOrder", task.getShiftOrder());
        evidence.put("machineCode", machineCode);
        evidence.put("normalTargetShift", newSpecInfo.getNormalTargetShift());
        evidence.put("adjustedTargetShift", newSpecInfo.getAdjustedTargetShift());
        evidence.put("adjustedTargetWindow", adjustedTargetWindow);
        evidence.put("advancedWindowHit", advancedWindowHit);
        evidence.put("assignedQty", assignedQty);
        evidence.put("overflowQty", overflowQty);
        traceOf(context, task, traceSupplier).addRuleHit("NEW_SPEC_ADVANCE_RESULT",
                advancedWindowHit ? "PASS" : "ROLLING", evidence);
    }

    /**
     * 写入超过六班仍无法排完的未排证据。
     *
     * @param context       排程上下文
     * @param task          未排任务
     * @param remainingQty  六班后剩余未排量
     * @param reasonCode    未排原因编码
     * @param reasonDesc    未排原因描述
     * @param traceSupplier 轨迹工厂
     * @param <R>           轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addCapacityUnplannedTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal remainingQty,
            String reasonCode,
            String reasonDesc,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("remainingQty", remainingQty);
        evidence.put("reasonCode", reasonCode);
        evidence.put("reasonDesc", reasonDesc);
        traceOf(context, task, traceSupplier).addRuleHit("CAPACITY_OVERFLOW_UNPLANNED", "REJECT", evidence);
    }

    /**
     * 写入顺延量被当日成型总余量额度截断的未排证据。
     *
     * @param context          排程上下文
     * @param task             当前未排任务
     * @param remainingQty     未能承接的剩余量
     * @param sourceShiftOrder 来源班次
     * @param availableQty     可用成型余量额度
     * @param ledger           额度台账
     * @param reasonCode       未排原因编码
     * @param reasonDesc       未排原因描述
     * @param traceSupplier    轨迹工厂
     * @param <R>              轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addCarryoverQuotaUnplannedTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal remainingQty,
            Integer sourceShiftOrder,
            BigDecimal availableQty,
            ScheduleTailQuotaLedger ledger,
            String reasonCode,
            String reasonDesc,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("reasonCode", reasonCode);
        evidence.put("reasonDesc", reasonDesc);
        evidence.put("sourceShiftOrder", sourceShiftOrder);
        evidence.put("remainingQty", remainingQty);
        evidence.put("tailQuotaAvailableQty", availableQty);
        evidence.put("tailQuotaBucketKey", ledger == null ? null : ledger.getBucketKey());
        evidence.put("tailQuotaTotalQty", ledger == null ? null : ledger.getTotalQuota());
        evidence.put("tailQuotaAssignedQty", ledger == null ? null : ledger.assigned());
        traceOf(context, task, traceSupplier).addRuleHit("FORMING_QUOTA_CAP", "REJECT", evidence);
    }

    /**
     * 写入工装限制压零未排证据。
     *
     * @param context          排程上下文
     * @param task             当前未排任务
     * @param toolOverflowQty  工装溢出顺延量
     * @param sourceShiftOrder 来源班次
     * @param sourceType       顺延来源类型
     * @param reasonCode       未排原因编码
     * @param reasonDesc       未排原因描述
     * @param traceSupplier    轨迹工厂
     * @param <R>              轨迹类型
     */
    public static <R extends ScheduleRuleTrace> void addToolLimitUnplannedTrace(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            BigDecimal toolOverflowQty,
            Integer sourceShiftOrder,
            String sourceType,
            String reasonCode,
            String reasonDesc,
            Supplier<R> traceSupplier) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("reasonCode", reasonCode);
        evidence.put("reasonDesc", reasonDesc);
        evidence.put("sourceType", sourceType);
        evidence.put("sourceShiftOrder", sourceShiftOrder);
        evidence.put("toolOverflowQty", toolOverflowQty);
        evidence.put("availableToolQty", task.getAvailableToolQty());
        evidence.put("planQtyBeforeToolLimit", task.getPlanQtyBeforeToolLimit());
        evidence.put("carryoverTargetShiftFrom", sourceShiftOrder == null ? null : sourceShiftOrder + 1);
        traceOf(context, task, traceSupplier).addRuleHit("TOOL_LIMIT_UNPLANNED", "REJECT", evidence);
    }

    /**
     * 输出单次机台过滤与评分候选摘要日志。
     *
     * @param logger            领域服务日志实例
     * @param domainTag         日志前缀（TM/TC）
     * @param productFieldName  产品字段名（treadCode/sidewallCode）
     * @param context           排程上下文
     * @param task              当前任务
     * @param candidates        全部候选
     * @param passedCandidates  通过候选
     * @param selectedCandidate 选中候选
     * @param resultCode        结果编码
     * @param reasonCode        未排原因编码
     * @param reasonDesc        未排原因描述
     */
    public static void logMachineAssignSummary(Logger logger,
                                               String domainTag,
                                               String productFieldName,
                                               ScheduleContextModel<?, ?, ?, ?, ?> context,
                                               ScheduleTaskDraftModel task,
                                               List<? extends ScheduleMachineCandidateModel> candidates,
                                               List<? extends ScheduleMachineCandidateModel> passedCandidates,
                                               ScheduleMachineCandidateModel selectedCandidate,
                                               String resultCode,
                                               String reasonCode,
                                               String reasonDesc) {
        BigDecimal planQty = task == null ? BigDecimal.ZERO : nvl(task.getPlanQty());
        BigDecimal remainCapacity = selectedCandidate == null ? null : nvl(selectedCandidate.getRemainCapacity());
        String phase = selectedCandidate != null && "PASS".equals(resultCode)
                ? "CANDIDATE_SELECTED" : "CANDIDATE_REJECTED";
        Object scoreItems = selectedCandidate == null || selectedCandidate.getScoreResult() == null
                ? null : selectedCandidate.getScoreResult().getScoreItems();
        logger.info("[" + domainTag + "_MACHINE_ASSIGN_SUMMARY] batchNo={}, traceId={}, factoryCode={}, scheduleDate={}, businessKey={}, "
                        + productFieldName + "={}, shiftOrder={}, result={}, phase={}, candidateCount={}, passedCount={}, rejectedCount={}, rejectReasonSummary={}, selectedMachineCode={}, selectedScore={}, scoreItems={}, planQty={}, remainCapacity={}, assignedQty={}, overflowQty={}, reasonCode={}, reasonDesc={}",
                context == null ? null : context.getBatchNo(), context == null ? null : context.getTraceId(),
                context == null ? null : context.getFactoryCode(), formatScheduleDate(context),
                task == null ? null : task.getBusinessKey(), task == null ? null : task.getProcessCode(),
                task == null ? null : task.getShiftOrder(), resultCode, phase,
                candidates == null ? 0 : candidates.size(), passedCandidates == null ? 0 : passedCandidates.size(),
                candidates == null || passedCandidates == null ? 0 : candidates.size() - passedCandidates.size(),
                summarizeRejectReasons(candidates), selectedCandidate == null ? null : selectedCandidate.getMachineCode(),
                selectedCandidate == null ? null : selectedCandidate.getScore(), scoreItems, planQty, remainCapacity,
                null, null, reasonCode, reasonDesc);
    }

    /**
     * 输出本次机台实际承接和资源结算后的最终摘要日志。
     *
     * @param logger              领域服务日志实例
     * @param domainTag           日志前缀（TM/TC）
     * @param productFieldName    产品字段名（treadCode/sidewallCode）
     * @param context             排程上下文
     * @param task                当前任务
     * @param selectedMachineCode 实际承接机台编码
     * @param requestQty          入口请求承接量
     * @param capacityLimitedQty  原始产能受限量
     * @param capacityRoundedQty  产能规则调整后承接量
     * @param actualAssignedQty   工装结算后实际承接量
     * @param remainingQty        本次承接后剩余待排量
     * @param toolOverflowQty     工装限制溢出量
     * @param shiftOrder          实际承接班次
     * @param phase               最终摘要阶段
     * @param assignedStatusCode  已分配状态码
     * @param unplannedStatusCode 未排状态码
     */
    public static void logMachineAssignFinal(Logger logger,
                                             String domainTag,
                                             String productFieldName,
                                             ScheduleContextModel<?, ?, ?, ?, ?> context,
                                             ScheduleTaskDraftModel task,
                                             String selectedMachineCode,
                                             BigDecimal requestQty,
                                             BigDecimal capacityLimitedQty,
                                             BigDecimal capacityRoundedQty,
                                             BigDecimal actualAssignedQty,
                                             BigDecimal remainingQty,
                                             BigDecimal toolOverflowQty,
                                             Integer shiftOrder,
                                             String phase,
                                             String assignedStatusCode,
                                             String unplannedStatusCode) {
        BigDecimal normalizedCapacityLimitedQty = nvl(capacityLimitedQty);
        BigDecimal normalizedCapacityRoundedQty = nvl(capacityRoundedQty);
        BigDecimal normalizedActualAssignedQty = nvl(actualAssignedQty);
        BigDecimal capacityRoundAdjustQty = normalizedCapacityRoundedQty
                .subtract(normalizedCapacityLimitedQty).max(BigDecimal.ZERO);
        logger.info("[" + domainTag + "_MACHINE_ASSIGN_FINAL] batchNo={}, traceId={}, factoryCode={}, scheduleDate={}, businessKey={}, "
                        + productFieldName + "={}, shiftOrder={}, selectedMachineCode={}, phase={}, requestQty={}, capacityLimitedQty={}, capacityRoundedQty={}, capacityRoundAdjustQty={}, actualAssignedQty={}, remainingQty={}, actualResourceConsumptionQty={}, planQtyBeforeToolLimit={}, finalPlanQty={}, toolLimitAdjustQty={}, toolOverflowQty={}, availableToolQty={}, remainingToolQty={}, assignStatus={}",
                context == null ? null : context.getBatchNo(), context == null ? null : context.getTraceId(),
                context == null ? null : context.getFactoryCode(), formatScheduleDate(context),
                task == null ? null : task.getBusinessKey(), task == null ? null : task.getProcessCode(),
                shiftOrder, selectedMachineCode, phase, requestQty, normalizedCapacityLimitedQty,
                normalizedCapacityRoundedQty, capacityRoundAdjustQty, normalizedActualAssignedQty,
                nvl(remainingQty).max(BigDecimal.ZERO), normalizedActualAssignedQty,
                requestQty, normalizedActualAssignedQty, task == null ? null : task.getToolLimitAdjustQty(),
                toolOverflowQty, task == null ? null : task.getAvailableToolQty(),
                task == null ? null : task.getRemainingToolQty(),
                normalizedActualAssignedQty.compareTo(BigDecimal.ZERO) > 0
                        ? assignedStatusCode : unplannedStatusCode);
    }

    /**
     * 打印顺延、合并和六班后未排摘要，便于还原计划量跨班承接轨迹。
     *
     * @param logger              领域服务日志实例
     * @param domainTag           日志前缀（TM/TC）
     * @param context             排程上下文
     * @param targetTask          目标任务
     * @param sourceTask          来源任务
     * @param sourceType          顺延来源类型
     * @param carryoverQty        本次承接或未排数量
     * @param capacityOverflowQty 产能溢出量
     * @param toolOverflowQty     工装溢出量
     * @param sourceShiftOrder    来源班次
     * @param targetShiftOrder    目标班次
     * @param targetMachineCode   目标机台
     * @param beforeMergeQty      合并前计划量
     * @param afterMergeQty       合并后计划量
     * @param remainingQty        本轮处理前剩余量
     * @param merged              是否合并到既有任务
     */
    public static void logCarryoverSummary(Logger logger,
                                           String domainTag,
                                           ScheduleContextModel<?, ?, ?, ?, ?> context,
                                           ScheduleTaskDraftModel targetTask,
                                           ScheduleTaskDraftModel sourceTask,
                                           String sourceType,
                                           BigDecimal carryoverQty,
                                           BigDecimal capacityOverflowQty,
                                           BigDecimal toolOverflowQty,
                                           Integer sourceShiftOrder,
                                           Integer targetShiftOrder,
                                           String targetMachineCode,
                                           BigDecimal beforeMergeQty,
                                           BigDecimal afterMergeQty,
                                           BigDecimal remainingQty,
                                           boolean merged) {
        logger.info("[" + domainTag + "_CARRYOVER_SUMMARY] batchNo={}, traceId={}, sourceBusinessKey={}, targetBusinessKey={}, sourceType={}, sourceShiftOrder={}, targetShiftOrder={}, targetMachineCode={}, merged={}, carryoverQty={}, capacityOverflowQty={}, toolOverflowQty={}, beforeMergeQty={}, afterMergeQty={}, remainingQty={}",
                context == null ? null : context.getBatchNo(), context == null ? null : context.getTraceId(),
                sourceTask == null ? null : sourceTask.getBusinessKey(),
                targetTask == null ? null : targetTask.getBusinessKey(),
                sourceType, sourceShiftOrder, targetShiftOrder, targetMachineCode, merged, carryoverQty,
                capacityOverflowQty, toolOverflowQty, beforeMergeQty, afterMergeQty, remainingQty);
    }

    /**
     * 汇总候选机台被过滤的原因分布。
     *
     * @param candidates 候选机台列表
     * @return 原因编码计数映射
     */
    public static Map<String, Long> summarizeRejectReasons(List<? extends ScheduleMachineCandidateModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyMap();
        }
        return candidates.stream()
                .filter(candidate -> Boolean.TRUE.equals(candidate.isFiltered()))
                .collect(Collectors.groupingBy(
                        candidate -> Objects.toString(candidate.getFilterReasonCode(), "UNKNOWN"),
                        LinkedHashMap::new, Collectors.counting()));
    }

    /**
     * 格式化排程日期，兼容本地日期和时间戳。
     *
     * @param context 排程上下文
     * @return 日期文本
     */
    public static String formatScheduleDate(ScheduleContextModel<?, ?, ?, ?, ?> context) {
        if (context == null || context.getScheduleDate() == null) {
            return null;
        }
        return context.getScheduleDate().format(SCHEDULE_DATE_FORMATTER);
    }

    /**
     * 构建候选机台失败明细，避免只保存原因汇总而丢失单机台证据。
     *
     * @param candidates 候选机台列表
     * @return 候选机台结构化失败明细
     */
    private static List<Map<String, Object>> buildCarryoverCandidateDetails(
            List<? extends ScheduleMachineCandidateModel> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        return candidates.stream().map(candidate -> {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("machineCode", candidate.getMachineCode());
            detail.put("filtered", candidate.isFiltered());
            detail.put("reasonCode", candidate.getFilterReasonCode());
            detail.put("reasonDesc", candidate.getFilterReasonDesc());
            detail.put("remainCapacity", candidate.getRemainCapacity());
            return detail;
        }).collect(Collectors.toList());
    }

    /**
     * 解析顺延来源原因说明。
     *
     * @param carryoverSourceType 顺延来源类型
     * @return 中文说明
     */
    private static String resolveCarryoverReasonDesc(String carryoverSourceType) {
        if ("MACHINE_SHIFT_BLOCKED_CARRYOVER".equals(carryoverSourceType)) {
            return "当前班次停产或全部候选机台未开班，顺延至后续开班班次";
        }
        if ("TOOL_LIMIT_CARRYOVER".equals(carryoverSourceType)) {
            return "当前班次可用工装不足，未承接部分顺延至后续班次";
        }
        return "当前班次候选机台无剩余产能，顺延至后续班次";
    }

    /**
     * 空值转零。
     *
     * @param value 原始数值
     * @return 非空数值
     */
    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
