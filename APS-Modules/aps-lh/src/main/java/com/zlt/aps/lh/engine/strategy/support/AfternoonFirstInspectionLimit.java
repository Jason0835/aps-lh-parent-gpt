package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.context.MouldChangeQuotaLimits;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 早班换模且中班首检的全厂日额度和顺延边界。
 *
 * @author APS
 * @date 2026/11/25
 */
@Slf4j
public final class AfternoonFirstInspectionLimit {

    /**
     * 当天中班首检满额后的最早换模小时。
     */
    private static final int DEFERRED_CHANGEOVER_HOUR = 15;

    /**
     * 阻止创建无状态规则实例。
     */
    private AfternoonFirstInspectionLimit() {
    }

    /**
     * 判断工厂是否启用中班首件限制，供热路径直接跳过旧配置。
     *
     * @param context 本轮排程上下文
     * @return 已配置非负次数上限时返回 true
     */
    public static boolean enabled(LhScheduleContext context) {
        return limit(context) >= 0;
    }

    /**
     * 读取本轮冻结的中班首件次数上限。
     *
     * @param context 本轮排程上下文
     * @return 负值表示不限
     */
    public static int limit(LhScheduleContext context) {
        LhScheduleConfig config = context.getScheduleConfig();
        return config == null ? LhScheduleConfig.UNLIMITED_AFTERNOON_FIRST_INSPECTION
                : config.getAfternoonFirstInspectionLimit();
    }

    /**
     * 判断实际换模起点和已解析的首检资源班次是否共同满足计数条件。
     *
     * @param context 本轮排程上下文
     * @param changeStart 实际换模开始
     * @param inspectionTime 现有排程链确定的首检资源归属时刻
     * @return 当日 06:00 后、14:00 前切换并归同日中班首检时返回 true
     */
    public static boolean counts(LhScheduleContext context, Date changeStart, Date inspectionTime) {
        if (changeStart == null || inspectionTime == null) {
            return false;
        }
        LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(), inspectionTime);
        if (shift == null || !shift.isAfternoonShift() || shift.getWorkDate() == null) {
            return false;
        }
        return isMorningStart(changeStart, shift.getWorkDate());
    }

    /**
     * 判断动作是否可能触发顺延，避免额度充足时为换活字块建立试排快照。
     *
     * @param context 本轮排程上下文
     * @param start 实际开始时刻
     * @return 具有受限开始时刻且该日额度已满时返回 true
     */
    public static boolean couldDefer(LhScheduleContext context, Date start) {
        int upperLimit = limit(context);
        return upperLimit >= 0 && start != null && isMorningStart(start, start) && used(context, start) >= upperLimit;
    }

    /**
     * 判断换模开始是否位于指定日期的受限开区间。
     *
     * @param changeStart 换模开始时刻
     * @param day 要核验的业务日
     * @return 落在当日 06:00 与 14:00 之间时返回 true
     */
    private static boolean isMorningStart(Date changeStart, Date day) {
        Date morning = LhScheduleTimeUtil.buildTime(day, LhScheduleConstant.MORNING_SHIFT_START_HOUR, 0, 0);
        Date afternoon = LhScheduleTimeUtil.buildTime(day, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR, 0, 0);
        return changeStart.after(morning) && changeStart.before(afternoon);
    }

    /**
     * 统计实际生效的物理切换事件和当前已预占的固定喷砂置换。
     * 同一次整机的主副侧复用代表结果。结果被剔除后由当前结果列表自然释放额度。
     *
     * @param context 本轮排程上下文
     * @param day 当日任意时刻
     * @return 已用的中班首件次数
     */
    public static int used(LhScheduleContext context, Date day) {
        String dateKey = LhScheduleTimeUtil.formatDate(day);
        Map<LhScheduleResult, LhScheduleResult> events = context.getAfternoonFirstInspectionEventMap();
        Set<LhScheduleResult> counted = Collections.newSetFromMap(new IdentityHashMap<>());
        if (!events.isEmpty()) {
            Date from = LhScheduleTimeUtil.clearTime(day);
            Date until = LhScheduleTimeUtil.addDays(from, 1);
            for (LhScheduleResult result : context.getScheduleResultList()) {
                LhScheduleResult event = events.get(result);
                Date start = result.getMouldChangeStartTime();
                if (event != null && result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0
                        && start != null && !start.before(from) && start.before(until)) {
                    counted.add(event);
                }
            }
        }
        if (context.isIsolatedNextShiftPlan()) {
            return counted.size() + context.getAfternoonFirstInspectionBaseline().getOrDefault(dateKey, 0);
        }
        int fixed = 0;
        for (Date start : context.getCleaningPlanRuntimeState().getReplacementQuotaReservationMap().values()) {
            if (dateKey.equals(LhScheduleTimeUtil.formatDate(start))) {
                Date end = LhScheduleTimeUtil.addHours(start, LhScheduleTimeUtil.getMouldChangeTotalHours(context));
                // 固定置换首检资源取换模完成前一刻，沿用其现有首检归属。
                if (counts(context, start, new Date(end.getTime() - 1L))) {
                    fixed++;
                }
            }
        }
        return counted.size() + fixed;
    }

    /**
     * 判断当前候选是否会突破当日中班首件限制。
     *
     * @param context 本轮排程上下文
     * @param changeStart 实际换模开始
     * @param inspectionTime 经班次规则确定的首检资源时刻
     * @return 需要重排时返回记录原时间轴的顺延决定，否则为空
     */
    public static Deferral defer(LhScheduleContext context, Date changeStart, Date inspectionTime) {
        return defer(context, changeStart, inspectionTime, 0);
    }

    /**
     * 合并同组已预占时段，判断一次尚未提交的候选是否需要顺延。
     *
     * @param context 本轮排程上下文
     * @param changeStart 实际换模开始
     * @param inspectionTime 经规则解析的首检资源时刻
     * @param previewUsed 同一模拟分支在该自然日已预占的次数
     * @return 需要顺延时返回原因，否则为空
     */
    private static Deferral defer(LhScheduleContext context, Date changeStart, Date inspectionTime, int previewUsed) {
        int upperLimit = limit(context);
        if (upperLimit < 0 || !counts(context, changeStart, inspectionTime)) {
            return null;
        }
        int used = used(context, changeStart) + previewUsed;
        return used >= upperLimit ? new Deferral(changeStart, inspectionTime, used, upperLimit) : null;
    }

    /**
     * 记录已成功提交的实际切换事件，试排与失败路径不直接占用本规则额度。
     *
     * @param context 本轮排程上下文
     * @param result 主结果，尚未加入本轮有效结果列表
     * @param pairResult 同一次物理切换的配对侧，无配对时为空
     * @param inspectionTime 正式首检资源时间
     * @param evidence 本次实际采用的约束证据
     */
    public static void recordCommitted(LhScheduleContext context, LhScheduleResult result,
            LhScheduleResult pairResult, Date inspectionTime, List<LhShiftDelayEvidence> evidence) {
        Date changeStart = result.getMouldChangeStartTime();
        if (!enabled(context) || changeStart == null) {
            return;
        }
        if (counts(context, changeStart, inspectionTime)) {
            int total = used(context, changeStart) + 1;
            context.getAfternoonFirstInspectionEventMap().put(result, result);
            if (pairResult != null) {
                context.getAfternoonFirstInspectionEventMap().put(pairResult, result);
            }
            if (log.isInfoEnabled()) {
                log.info("中班首件额度登记, 工厂={}, 批次={}, 机台={}, 物料={}, 状态={}, 换模开始={}, 首检时刻={}, 首检班次=中班, 已用={}, 上限={}",
                        context.getFactoryCode(), context.getBatchNo(), result.getLhMachineCode(), result.getMaterialCode(),
                        result.getProductStatus(), LhScheduleTimeUtil.formatDateTime(changeStart),
                        LhScheduleTimeUtil.formatDateTime(inspectionTime), total, limit(context));
            }
        }
        if (log.isInfoEnabled()) {
            for (LhShiftDelayEvidence delay : evidence) {
                if (delay.getReason() == LhShiftDelayReason.AFTERNOON_FIRST_INSPECTION_QUOTA) {
                    LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(
                            context.getScheduleWindowShifts(), inspectionTime);
                    ShiftEnum shiftType = shift == null ? null : shift.resolveShiftTypeEnum();
                    log.info("中班首件满额换模顺延, 工厂={}, 批次={}, 机台={}, 物料={}, 状态={}, 原换模开始={}, "
                                    + "{}, 实际换模开始={}, 实际首检时刻={}, 实际首检班次={}",
                            context.getFactoryCode(), context.getBatchNo(), result.getLhMachineCode(),
                            result.getMaterialCode(), result.getProductStatus(),
                            LhScheduleTimeUtil.formatDateTime(new Date(delay.getBlockedFrom())), delay.getFacts(),
                            LhScheduleTimeUtil.formatDateTime(changeStart), LhScheduleTimeUtil.formatDateTime(inspectionTime),
                            shiftType == null ? null : shiftType.getDescription());
                }
            }
        }
    }

    /**
     * 从现有首检时间轴读取真实首检资源时刻，固定时长和试制沿用其既有归属。
     *
     * @param plan 已经通过预演或正式校验的首检计划
     * @return 首检所用时间，缺少合法首检时为空
     */
    public static Date inspectionTime(FirstInspectionAllocationPlan plan) {
        return plan != null && plan.isValid() ? plan.getInspectionStartTime() : null;
    }

    /**
     * 计算当天无法顺延时可交回原分配器的次日早班下限。
     *
     * @param context 本轮排程上下文
     * @param time 当前日期的参考时刻
     * @return 次日早班开始
     */
    public static Date nextMorning(LhScheduleContext context, Date time) {
        return LhScheduleTimeUtil.getMorningMouldChangeStart(context, LhScheduleTimeUtil.addDays(time, 1));
    }

    /**
     * 校验新规则产生的落点仍有当日及开始班次的普通换模额度。
     *
     * @param context 本轮排程上下文
     * @param start 待分配的实际换模开始时刻
     * @return 两项额度均可承接时返回 true
     */
    public static boolean hasChangeoverCapacity(LhScheduleContext context, Date start) {
        if (start == null || LhScheduleTimeUtil.isNoMouldChangeTime(context, start)) {
            return false;
        }
        String dateKey = LhScheduleTimeUtil.resolveMouldChangeQuotaDateKey(context, start);
        int[] counts = context.getDailyMouldChangeCountMap().get(dateKey);
        int morning = counts == null ? 0 : counts[0];
        int afternoon = counts == null ? 0 : counts[1];
        if (context.getScheduleConfig() != null && !context.getScheduleConfig().isChangeoverBalanceEnabled()) {
            // 基础换模入口原来不登记常规配额。只在超额顺延时用已提交动作补足这部分占用。
            int[] committed = committedChangeovers(context, start);
            morning = Math.max(morning, committed[0]);
            afternoon = Math.max(afternoon, committed[1]);
        }
        MouldChangeQuotaLimits quotas = LhScheduleTimeUtil.resolveMouldChangeQuota(context, dateKey);
        if (morning + afternoon >= quotas.getDailyLimit()) {
            return false;
        }
        ShiftEnum shift = LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, start);
        if (shift == ShiftEnum.MORNING_SHIFT) {
            return morning < quotas.getMorningLimit();
        }
        return shift == ShiftEnum.AFTERNOON_SHIFT
                && afternoon < quotas.getAfternoonLimit();
    }

    /**
     * 统计均衡关闭时未完整进入普通账本的真实换模事件。
     *
     * @param context 本轮排程上下文
     * @param day 候选实际换模日期
     * @return 该日的早班及中班已用次数
     */
    private static int[] committedChangeovers(LhScheduleContext context, Date day) {
        Date from = LhScheduleTimeUtil.clearTime(day);
        Date until = LhScheduleTimeUtil.addDays(from, 1);
        Map<LhScheduleResult, LhScheduleResult> pairs = context.getCommittedWholeSingleControlPairMap();
        Set<LhScheduleResult> counted = Collections.newSetFromMap(new IdentityHashMap<>());
        int[] totals = new int[2];
        for (LhScheduleResult result : context.getScheduleResultList()) {
            Date changeStart = result.getMouldChangeStartTime();
            if (changeStart != null && !changeStart.before(from) && changeStart.before(until)
                    && result.getDailyPlanQty() != null && result.getDailyPlanQty() > 0
                    && counted.add(pairs.getOrDefault(result, result))) {
                totals[LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, changeStart) == ShiftEnum.MORNING_SHIFT
                        ? 0 : 1]++;
            }
        }
        for (Date replacement : context.getCleaningPlanRuntimeState().getReplacementQuotaReservationMap().values()) {
            if (!replacement.before(from) && replacement.before(until)) {
                totals[LhScheduleTimeUtil.resolveMouldChangeQuotaShift(context, replacement) == ShiftEnum.MORNING_SHIFT
                        ? 0 : 1]++;
            }
        }
        return totals;
    }

    /**
     * 同一次候选在完整换模和首检计算之间传递的顺延状态。
     *
     * @author APS
     * @date 2026/11/25
     */
    public static final class Retry {

        /**
         * 第一次触发顺延的原因，供正式结果日志使用。
         */
        private Deferral firstDeferral;

        /**
         * 当前受限日期，跨日重试时重新判定。
         */
        private Deferral activeDeferral;

        /**
         * 最近一次拒绝后用于重新分配的时间下限。
         */
        @Getter
        private Date nextStart;

        /**
         * 以实际切换和首检时间轴判定当前候选能否落地。
         *
         * @param context 本轮排程上下文
         * @param start 当前算出的实际换模开始
         * @param inspection 当前算出的实际首检资源时间
         * @return 允许使用这份时间轴时返回 true
         */
        public boolean accepts(LhScheduleContext context, Date start, Date inspection) {
            return this.accepts(context, start, inspection, 0);
        }

        /**
         * 用同组已试排的次数复核当前候选，供需要回溯的组级预演使用。
         *
         * @param context 本轮排程上下文
         * @param start 当前换模开始
         * @param inspection 当前首检资源时刻
         * @param previewUsed 当前模拟分支当日已预占次数
         * @return 允许使用本候选时返回 true
         */
        public boolean accepts(LhScheduleContext context, Date start, Date inspection, int previewUsed) {
            this.nextStart = this.activeDeferral == null ? null : this.activeDeferral.nextRetry(context, start, inspection);
            if (this.nextStart != null) {
                return false;
            }
            this.activeDeferral = defer(context, start, inspection, previewUsed);
            if (this.activeDeferral == null) {
                return true;
            }
            if (this.firstDeferral == null) {
                this.firstDeferral = this.activeDeferral;
            }
            this.nextStart = this.activeDeferral.firstRetry();
            return false;
        }

        /**
         * 附加发生过的中班首件顺延证据。
         *
         * @param context 本轮排程上下文
         * @param sku 当前物料状态
         * @param machineCode 当前机台
         * @param start 最终换模开始时刻
         */
        public void recordDelay(LhScheduleContext context, SkuScheduleDTO sku, String machineCode, Date start) {
            if (this.firstDeferral != null) {
                this.firstDeferral.recordDelay(context, sku, machineCode, start);
            }
        }

        /**
         * 获取本次提交的配额顺延附件，供使用实际结果输出日志。
         *
         * @param result 已完成的换模结果
         * @param start 实际换模开始
         * @return 有顺延时返回一条记录，否则为空列表
         */
        public List<LhShiftDelayEvidence> evidence(LhScheduleResult result, Date start) {
            return this.firstDeferral == null ? Collections.emptyList()
                    : Collections.singletonList(this.firstDeferral.evidence(result, start));
        }
    }

    /**
     * 单个候选已命中的中班首件顺延，携带原额度和首检证据。
     *
     * @author APS
     * @date 2026/11/25
     */
    public static final class Deferral {

        /**
         * 原换模实际开始时刻。
         */
        private final Date changeStart;

        /**
         * 原中班首检归属时刻。
         */
        private final Date inspectionTime;

        /**
         * 决策前日期内已用次数。
         */
        private final int used;

        /**
         * 当前工厂的次数上限。
         */
        private final int limit;

        /**
         * 保存一笔超额候选的原时间和额度。
         *
         * @param changeStart 原实际换模开始
         * @param inspectionTime 原中班首检归属时刻
         * @param used 当日已用次数
         * @param limit 当日上限
         */
        private Deferral(Date changeStart, Date inspectionTime, int used, int limit) {
            this.changeStart = changeStart;
            this.inspectionTime = inspectionTime;
            this.used = used;
            this.limit = limit;
        }

        /**
         * 得到当天中班重新搜索的下限。
         *
         * @return 原换模日 15:00
         */
        public Date firstRetry() {
            return LhScheduleTimeUtil.buildTime(changeStart, DEFERRED_CHANGEOVER_HOUR, 0, 0);
        }

        /**
         * 校验重新分配后的首检是否落在原换模日接续的夜班。
         *
         * @param context 本轮排程上下文
         * @param start 重新计算的换模开始时刻
         * @param inspection 重新计算的首检资源时刻
         * @return 时段合法时为空，否则为新搜索下限或次日早班
         */
        public Date nextRetry(LhScheduleContext context, Date start, Date inspection) {
            if (start == null) {
                return nextMorning(context, changeStart);
            }
            if (!LhScheduleTimeUtil.formatDate(changeStart).equals(LhScheduleTimeUtil.formatDate(start))) {
                return null;
            }
            Date night = LhScheduleTimeUtil.getNightShiftStart(context, changeStart);
            Date morning = nextMorning(context, changeStart);
            if (inspection == null || !inspection.before(morning)) {
                return morning;
            }
            if (!inspection.before(night)) {
                LhShiftConfigVO shift = LhScheduleTimeUtil.resolveShiftByTime(context.getScheduleWindowShifts(), inspection);
                return shift != null && shift.isNightShift() ? null : morning;
            }
            Date retry = new Date(start.getTime() + night.getTime() - inspection.getTime());
            return LhScheduleTimeUtil.isNoMouldChangeTime(context, retry) ? morning : retry;
        }

        /**
         * 附加本次实际采用的候选顺延证据。
         *
         * @param context 本轮排程上下文
         * @param sku 当前物料状态
         * @param machineCode 当前机台
         * @param start 重算后的换模开始时刻
         */
        public void recordDelay(LhScheduleContext context, SkuScheduleDTO sku,
                String machineCode, Date start) {
            context.getShiftRemarkRuntime().record(LhShiftDelayReason.AFTERNOON_FIRST_INSPECTION_QUOTA,
                    "SYS0303009", machineCode, sku, changeStart, start, this.facts());
        }

        /**
         * 获取正式结果日志所需的原始决策证据。
         *
         * @param result 已完成的换模结果
         * @param start 实际换模开始
         * @return 原始拒绝时段和已用次数
         */
        public LhShiftDelayEvidence evidence(LhScheduleResult result, Date start) {
            return new LhShiftDelayEvidence(0L, LhShiftDelayReason.AFTERNOON_FIRST_INSPECTION_QUOTA,
                    "SYS0303009", result.getLhMachineCode(), result.getMaterialCode(), result.getProductStatus(),
                    this.changeStart.getTime(), start.getTime(), this.facts());
        }

        /**
         * 格式化本次拒绝时已知的首检和额度信息。
         *
         * @return 原首检时刻、班次及配额
         */
        private String facts() {
            return "原首检时刻=" + LhScheduleTimeUtil.formatDateTime(inspectionTime)
                    + "，原首检班次=中班，原日期已用=" + used + "，上限=" + limit;
        }
    }
}
