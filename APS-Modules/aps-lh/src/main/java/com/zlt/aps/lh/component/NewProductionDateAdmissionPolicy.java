package com.zlt.aps.lh.component;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.PreviousAlternateStructureLimitExemptionPolicy;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;

/**
 * 新增排产日期准入，仅解析业务日和准备下限，不修改候选或资源账本。
 *
 * @author APS
 * @since 2026/11/12
 */
public final class NewProductionDateAdmissionPolicy {

    /**
     * 禁止实例化无状态日期策略。
     */
    private NewProductionDateAdmissionPolicy() {
    }

    /**
     * 判断业务日是否在窗口 T 日之后，供普通新增和历史日期比较共用。
     *
     * @param context 已初始化窗口日期的上下文
     * @param businessDate 按班次workDate解析的业务日
     * @return T日之后允许新增，T日及更早日期不允许
     */
    public static boolean isAllowed(LhScheduleContext context, LocalDate businessDate) {
        LocalDate firstDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        return businessDate.isAfter(firstDate);
    }

    /**
     * 判断当前窗口是否固定T日交替计划，未加载工厂配置时默认关闭。
     *
     * @param context 排程上下文
     * @return 开启时为真
     */
    public static boolean isHistoricalPlanFixed(LhScheduleContext context) {
        return context.getScheduleConfig() != null && context.getScheduleConfig().isTDayChangeoverPlanFixed();
    }

    /**
     * 判断当前开关是否要求该历史动作等到 T 日之后。
     *
     * @param context 排程窗口及配置快照
     * @param plan 精确匹配的有效源计划
     * @return 固定开启且源计划原定在 T 日之后时为真
     */
    public static boolean requiresHistoricalDateFloor(LhScheduleContext context, LhMouldChangePlan plan) {
        return isHistoricalPlanFixed(context) && isAllowed(context, context.originalAlternateDate(plan));
    }

    /**
     * 判断当前准备日是否需要按源指令筛选历史候选。
     *
     * @param context 排程窗口及配置快照
     * @param businessDate 准备班次所属业务日
     * @return 固定开启且尚未进入 T 日之后的业务日时为真
     */
    public static boolean restrictsHistoricalCandidates(LhScheduleContext context, LocalDate businessDate) {
        return isHistoricalPlanFixed(context) && !isAllowed(context, businessDate);
    }

    /**
     * 判断当前准备业务日能否尝试该历史交替。
     *
     * @param context 排程窗口及配置快照
     * @param plan 精确匹配的有效源计划
     * @param businessDate 准备班次所属业务日
     * @return 可以参与当前日资源竞争时为真
     */
    public static boolean isHistoricalDateAllowed(LhScheduleContext context, LhMouldChangePlan plan,
            LocalDate businessDate) {
        return !restrictsHistoricalCandidates(context, businessDate)
                || !isAllowed(context, context.originalAlternateDate(plan));
    }

    /**
     * 只为原定未来的历史动作抬高准备下限，保留更晚的资源就绪时刻。
     *
     * @param context 当前配置和班次窗口
     * @param plan 精确匹配的有效源计划
     * @param readyTime 机台及模具的实际就绪时刻
     * @return 当前开关下的可用起点
     */
    public static Date alignHistoricalStart(LhScheduleContext context, LhMouldChangePlan plan, Date readyTime) {
        return requiresHistoricalDateFloor(context, plan) ? alignStart(context, readyTime) : readyTime;
    }

    /**
     * 解析本次提案的精确历史来源，包括没有释放事件的独立指定组合。
     *
     * @param context 当前候选的局部历史作用域
     * @param sku 候选后料及状态
     * @param machineCode 候选运行侧机台
     * @return 精确命中的源计划，普通候选为空
     */
    public static LhMouldChangePlan resolveHistoricalPlan(LhScheduleContext context, SkuScheduleDTO sku,
            String machineCode) {
        if (context.getActivePreviousAlternateStructureLimitScope() == null
                && context.isPreviousAlternateAction(sku, machineCode)) {
            return context.getActivePreviousAlternateEvent().getPlan();
        }
        return PreviousAlternateStructureLimitExemptionPolicy.resolvePlan(context, sku, machineCode);
    }

    /**
     * 读取T+1首班真实起点，窗口外沿用原喷砂恢复的次日日期供未排收口。
     *
     * @param context 已初始化的业务日及班次窗口
     * @return 新增准备不得早于的时间，夜班仍由原禁换模规则约束
     */
    public static Date resolveNotBeforeTime(LhScheduleContext context) {
        LocalDate nextDate = context.getScheduleDate().toInstant()
                .atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1);
        return context.getScheduleWindowShifts().stream()
                .filter(shift -> Objects.nonNull(shift.getWorkDate())
                        && nextDate.equals(shift.getWorkDate().toInstant()
                        .atZone(ZoneId.systemDefault()).toLocalDate()))
                .map(LhShiftConfigVO::getShiftStartDateTime)
                .filter(Objects::nonNull)
                .min(Date::compareTo)
                .orElse(Date.from(nextDate.atStartOfDay(ZoneId.systemDefault()).toInstant()));
    }

    /**
     * 抬高新增准备起点，保留原业务计算得到的更晚时点及无可用时间结果。
     *
     * @param context 已初始化的排程窗口
     * @param readyTime 原规则计算的就绪时间，允许为空
     * @return 与日期下限的较晚时刻；原时间为空时仍为空
     */
    public static Date alignStart(LhScheduleContext context, Date readyTime) {
        if (Objects.isNull(readyTime)) {
            return null;
        }
        Date notBefore = resolveNotBeforeTime(context);
        return readyTime.before(notBefore) ? notBefore : readyTime;
    }
}
