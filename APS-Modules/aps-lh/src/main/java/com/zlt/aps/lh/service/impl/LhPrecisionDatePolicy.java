package com.zlt.aps.lh.service.impl;

import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.entity.LhPrecisionPlan;
import com.zlt.aps.lh.api.enums.MachineStopTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.common.core.enums.DeviceShutMachineTypeEnums;
import com.zlt.aps.lh.util.PriorityTraceLogHelper;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 精度与计划性维修的自然日准入规则，独立于产量、选机和额度分配。
 *
 * @author APS
 * @date 2026/11/18
 */
@Slf4j
public final class LhPrecisionDatePolicy {
    /**
     * 禁止构造无状态日期策略。
     */
    private LhPrecisionDatePolicy() {
    }

    /**
     * 读取同日互斥开关；只有显式零关闭，缺失和非法值使用默认开启。
     *
     * @param context 当前排程上下文
     * @return 是否启用互斥
     */
    public static boolean isEnabled(LhScheduleContext context) {
        return !"0".equals(StringUtils.trim(context.getParamValue(
                LhScheduleParamConstant.PRECISION_REPAIR_DAILY_EXCLUSIVE, "1")));
    }

    /**
     * 在来源加载屏障后构建窗口日期索引，每个来源仅解析一次，候选按日期常数时间查询。
     * 原始维修即使被收尾规则取消执行，仍按来源计划占用自然日；不包含预热。
     *
     * @param context 已完成基础数据加载的排程上下文
     */
    public static void rebuildIndex(LhScheduleContext context) {
        Map<String, List<Long>> index = context.getRepairPlanRuntimeState().getPrecisionBlockedDates();
        index.clear();
        String configured = StringUtils.trim(context.getParamValue(LhScheduleParamConstant.PRECISION_REPAIR_DAILY_EXCLUSIVE, "1"));
        if (!"0".equals(configured) && !"1".equals(configured)) {
            log.warn("精度维修互斥参数非法，使用默认开启，工厂={}，配置={}", context.getFactoryCode(), configured);
        }
        if (!isEnabled(context)) {
            return;
        }
        Date start = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        Date end = LhScheduleTimeUtil.addDays(start, 3);
        for (MdmDevicePlanShut source : context.getRepairPlanRuntimeState().getPrecisionRepairSources().values()) {
            if (!MachineStopTypeEnum.PLANNED_REPAIR.getCode().equals(source.getMachineStopType())
                    || !Objects.equals(context.getFactoryCode(), source.getFactoryCode())
                    || !DeviceShutMachineTypeEnums.LH.getCode().equals(source.getMachineType())
                    || StringUtils.isBlank(source.getMachineCode()) || source.getId() == null
                    || source.getBeginDate() == null || source.getEndDate() == null
                    || !source.getEndDate().after(source.getBeginDate())) {
                continue;
            }
            MdmDevicePlanShut actual = LhPlannedRepairResolver.buildActualRepairPlan(context, source);
            if (actual == null) {
                continue;
            }
            Date cursor = LhScheduleTimeUtil.clearTime(actual.getBeginDate());
            if (cursor.before(start)) {
                cursor = start;
            }
            while (cursor.before(end) && cursor.before(actual.getEndDate())) {
                index.computeIfAbsent(LhScheduleTimeUtil.formatDate(cursor), date -> new ArrayList<>()).add(source.getId());
                cursor = LhScheduleTimeUtil.addDays(cursor, 1);
            }
        }
        log.info("精度维修互斥日期索引，工厂={}，批次={}，维修来源={}", context.getFactoryCode(), context.getBatchNo(), index);
    }

    /**
     * 判断指定自然日是否通过维修互斥，不查询数据库、不占额度、不修改状态。
     *
     * @param context 当前排程上下文
     * @param executionDate 精度候选执行日
     * @return 当天允许进入原精度规则时返回真
     */
    public static boolean isPrecisionAllowedOnDate(LhScheduleContext context, Date executionDate) {
        return !isEnabled(context) || !context.getRepairPlanRuntimeState().getPrecisionBlockedDates()
                .containsKey(LhScheduleTimeUtil.formatDate(executionDate));
    }

    /**
     * 登记通过原触发、日历及额度检查后的维修阻断诊断，日志随结果事务写入。
     * 本记录仅用于排查及日志去重，不参与精度加载、资格或日期搜索。
     *
     * @param context 当前排程上下文，预演使用独立维修状态副本
     * @param plan 被阻断的精度计划
     * @param date 实际阻断日期
     */
    public static void recordDeferred(LhScheduleContext context, LhPrecisionPlan plan, Date date) {
        if (plan.getId() == null || isPrecisionAllowedOnDate(context, date)) {
            return;
        }
        if (context.getRepairPlanRuntimeState().getPrecisionDeferredDates().putIfAbsent(
                plan.getId(), LhScheduleTimeUtil.clearTime(date)) == null) {
            PriorityTraceLogHelper.appendProcessLog(context, "精度因计划性维修延期",
                    "工厂=" + context.getFactoryCode() + "，计划主键=" + plan.getId()
                    + "，机台=" + plan.getMachineCode() + "，日期=" + LhScheduleTimeUtil.formatDate(date)
                    + "，维修来源=" + context.getRepairPlanRuntimeState().getPrecisionBlockedDates()
                    .get(LhScheduleTimeUtil.formatDate(date)));
        }
    }
}
