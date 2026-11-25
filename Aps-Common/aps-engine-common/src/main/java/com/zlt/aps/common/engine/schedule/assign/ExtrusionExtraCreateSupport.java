package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.engine.schedule.ScheduleCandidateEvaluationResult;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleExtraCreateCandidateEvaluation;
import com.zlt.aps.common.engine.schedule.engine.ScheduleExtraCreateSkipReason;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧备库新建行（ExtraCreate）公共支持工具。
 *
 * <p>封装备库试算中的拒绝结果构建、数量门禁瓶颈归因、机台过滤明细提取及逐机未建行过程日志格式化，
 * 通过参数化产品名称与国际化前缀保留 TM/TC 各自的日志与多语言口径。</p>
 */
public final class ExtrusionExtraCreateSupport {

    /**
     * 工具类禁止实例化。
     */
    private ExtrusionExtraCreateSupport() {
    }

    /**
     * 构造未通过试算的机台评估，只携带原因码和已算出的明细，不占用任何资源。
     *
     * @param source      候选来源任务
     * @param machineCode 机台编码
     * @param reasonCode  稳定拒绝码
     * @param detail      已算出的数量或标记明细
     * @param <T>         任务类型
     * @return 未通过门禁的评估
     */
    public static <T extends ScheduleTaskDraftModel> ScheduleExtraCreateCandidateEvaluation<T> rejectExtraCreate(
            T source, String machineCode, String reasonCode, String detail) {
        ScheduleExtraCreateCandidateEvaluation<T> rejected = new ScheduleExtraCreateCandidateEvaluation<>();
        rejected.setTask(source);
        rejected.setMachineCode(machineCode);
        rejected.setAllowedQty(BigDecimal.ZERO);
        rejected.setProofsReady(false);
        rejected.setRejectReasonCode(reasonCode);
        rejected.setRejectDetail(detail);
        return rejected;
    }

    /**
     * 判断纯备库允许量为 0 时具体卡在额度、产能还是工装。
     *
     * <p>拒绝原因取实际生效的最小维度：多个维度同时低于起排量时，最小者才是真正瓶颈。</p>
     *
     * @param task          当前候选
     * @param capacityLimit 剩余产能上限
     * @param toolLimit     工装可生产量上限
     * @param quotaLimit    当日成型总余量剩余额度；为空表示未启用额度
     * @return 稳定拒绝码
     */
    public static String resolveExtraCreateQuantityRejectCode(ScheduleTaskDraftModel task,
                                                             BigDecimal capacityLimit,
                                                             BigDecimal toolLimit,
                                                             BigDecimal quotaLimit) {
        BigDecimal minStartQty = nvl(task == null ? null : task.getMinStartQty());
        Map<String, BigDecimal> limitCodeMap = new LinkedHashMap<>();
        limitCodeMap.put("EXTRA_CREATE_QUOTA_BELOW_MINIMUM_START", quotaLimit);
        limitCodeMap.put("EXTRA_CREATE_CAPACITY_BELOW_MINIMUM_START", capacityLimit);
        limitCodeMap.put("EXTRA_CREATE_TOOL_BELOW_MINIMUM_START", toolLimit);
        return limitCodeMap.entrySet().stream()
                .filter(entry -> entry.getValue() != null && entry.getValue().compareTo(minStartQty) < 0)
                .min(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("EXTRA_CREATE_NO_FEASIBLE_MACHINE");
    }

    /**
     * 取机台被过滤的稳定原因，避免过程日志只写“filtered”而看不出具体过滤规则。
     *
     * @param evaluationResult 本次候选评估结果
     * @param machineCode      目标机台
     * @param <M>              候选机台类型
     * @return 过滤原因码及说明
     */
    public static <M extends ScheduleMachineCandidateModel> String resolveMachineFilterRejectDetail(
            ScheduleCandidateEvaluationResult<M> evaluationResult, String machineCode) {
        if (evaluationResult == null) {
            return "filtered";
        }
        return evaluationResult.getAllCandidates().stream()
                .filter(candidate -> candidate != null && Objects.equals(machineCode, candidate.getMachineCode()))
                .findFirst()
                .map(candidate -> "filtered:" + Objects.toString(candidate.getFilterReasonCode(), "-")
                        + "/" + Objects.toString(candidate.getFilterReasonDesc(), "-"))
                .orElse("filtered");
    }

    /**
     * 组装纯备库数量门禁的已算数值，供过程日志直接展示。
     *
     * @param minStartQty   起排量
     * @param capacityLimit 剩余产能上限
     * @param toolLimit     工装可生产量上限
     * @param quotaLimit    当日成型总余量剩余额度；为空表示未启用额度
     * @return 数量明细文本
     */
    public static String buildExtraCreateLimitDetail(BigDecimal minStartQty, BigDecimal capacityLimit,
                                                     BigDecimal toolLimit, BigDecimal quotaLimit) {
        return "minStart=" + displayExtraCreateLimit(minStartQty)
                + ",capacity=" + displayExtraCreateLimit(capacityLimit)
                + ",tool=" + displayExtraCreateLimit(toolLimit)
                + ",quota=" + displayExtraCreateLimit(quotaLimit);
    }

    /**
     * 展示纯备库试算数量，未提供时输出短横线，避免日志出现 null。
     *
     * @param value 数量
     * @return 去尾零文本
     */
    public static String displayExtraCreateLimit(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    /**
     * 输出本班纯备库逐机未建行原因，替代只有一句通用拒绝码的日志。
     *
     * @param context          当前上下文
     * @param skipped          逐机未建行证据
     * @param productCodeLabel 产品编码展示名（如“胎面编码”/“胎侧编码”）
     * @param i18nReasonPrefix 原因国际化键前缀
     */
    public static void appendExtraCreateSkipDetail(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                   List<ScheduleExtraCreateSkipReason> skipped,
                                                   String productCodeLabel,
                                                   String i18nReasonPrefix) {
        if (context == null || skipped == null || skipped.isEmpty()) {
            return;
        }
        Map<Integer, List<ScheduleExtraCreateSkipReason>> skipByShift = skipped.stream()
                .filter(Objects::nonNull)
                .filter(reason -> reason.getShiftOrder() != null)
                .collect(Collectors.groupingBy(ScheduleExtraCreateSkipReason::getShiftOrder,
                        TreeMap::new, Collectors.toList()));
        skipByShift.forEach((shiftOrder, shiftReasons) -> shiftReasons.stream()
                .collect(Collectors.groupingBy(reason -> Objects.toString(reason.getBusinessKey(), ""),
                        LinkedHashMap::new, Collectors.toList()))
                .forEach((businessKey, taskReasons) -> context.appendDeferredShiftProcessLog(shiftOrder, "{0}",
                        "备库建行未通过：" + productCodeLabel + "=" + resolveExtraCreateProcessCode(businessKey)
                                + "，班次=" + shiftOrder
                                + "，逐机原因=" + taskReasons.stream()
                                .map(reason -> (reason.getMachineCode() == null ? "-" : reason.getMachineCode())
                                        + "=" + I18nUtil.getMessage(i18nReasonPrefix + reason.getReasonCode())
                                        + (StrUtil.isBlank(reason.getDetail()) ? "" : "（" + reason.getDetail() + "）"))
                                .distinct().collect(Collectors.joining("；"))
                                + "。")));
    }

    /**
     * 组装备库新建行的中文过程日志明细。
     *
     * @param productCodeLabel 产品编码展示名（如“胎面代码”/“胎侧编码”）
     * @param task             备库新建任务
     * @param allowed          允许量
     * @param machineCode      选中机台编码
     * @return 备库新建行过程日志文本
     */
    public static String buildExtraCreateProcessLog(String productCodeLabel,
                                                    ScheduleTaskDraftModel task,
                                                    BigDecimal allowed,
                                                    String machineCode) {
        return "备库新建行：" + productCodeLabel + "=" + task.getProcessCode()
                + "，班次=" + task.getShiftOrder()
                + "，基础请求=" + displayExtraCreateLimit(task.getBaseRequestQty()) + "米"
                + "，备库净需求=" + displayExtraCreateLimit(task.getTargetRequestQty()) + "米"
                + "，起排补量=" + displayExtraCreateLimit(task.getMinStartAdjustQty()) + "米"
                + "，整卷补量=" + displayExtraCreateLimit(task.getTailRoundAdjustQty()) + "米"
                + "，允许量=" + displayExtraCreateLimit(allowed) + "米"
                + "，机台=" + machineCode + "。";
    }

    /**
     * 从任务业务键中取出产品编码，业务键首段为产品编码。
     *
     * @param businessKey 任务业务键
     * @return 产品编码
     */
    public static String resolveExtraCreateProcessCode(String businessKey) {
        if (StrUtil.isBlank(businessKey)) {
            return "-";
        }
        int separatorIndex = businessKey.indexOf('|');
        return separatorIndex > 0 ? businessKey.substring(0, separatorIndex) : businessKey;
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
