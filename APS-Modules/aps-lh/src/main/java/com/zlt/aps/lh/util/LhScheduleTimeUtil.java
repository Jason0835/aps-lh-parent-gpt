package com.zlt.aps.lh.util;

import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.DateUtil;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.ShiftProductionControlDTO;
import com.zlt.aps.lh.api.domain.dto.ShiftRuntimeState;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.api.util.ShiftBoundaryUtil;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.context.MouldChangeQuotaLimits;
import com.zlt.aps.lh.context.MouldChangeQuotaSnapshot;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.CollectionUtils;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 硫化排程时间工具类
 * <p>提供班次时间计算、排程日期推算等通用时间处理方法</p>
 *
 * @author APS
 */
public final class LhScheduleTimeUtil {

    /** 时间参数解析日志 */
    private static final Logger LOG = LoggerFactory.getLogger(LhScheduleTimeUtil.class);

    private static final ZoneId DEFAULT_ZONE = ZoneId.systemDefault();

    private LhScheduleTimeUtil() {
    }

    /**
     * 窗口级资源预检使用窗口首班与机台真实释放时刻的较晚值，不依赖日循环状态。
     * @param context 已初始化班次的排程上下文
     * @param machine 指定机台；查询公共空闲资源时为空
     * @return 非空资源查询时刻
     */
    public static Date resolveWindowResourceReferenceTime(LhScheduleContext context, MachineScheduleDTO machine) {
        return resolveResourceReferenceTime(context, null, machine);
    }

    /**
     * 日级资源预检使用明确业务日首班与机台真实释放时刻的较晚值。
     * @param context 已初始化班次的排程上下文
     * @param businessDate 调用方明确的实际业务日，不能传历史计划日期
     * @param machine 指定机台；查询公共空闲资源时为空
     * @return 非空资源查询时刻
     */
    public static Date resolveDayResourceReferenceTime(
            LhScheduleContext context, Date businessDate, MachineScheduleDTO machine) {
        Objects.requireNonNull(businessDate, "日级资源查询必须指定业务日");
        return resolveResourceReferenceTime(context, businessDate, machine);
    }

    /**
     * 从调用方选择的窗口或业务日解析资源起点，缺少班次属于初始化错误，不能默默放行。
     * @param context 排程上下文
     * @param businessDate 为空表示调用方明确选择整个窗口，否则只取指定业务日
     * @param machine 当前资源机台
     * @return 班次起点和机台释放时刻的较晚值
     */
    private static Date resolveResourceReferenceTime(
            LhScheduleContext context, Date businessDate, MachineScheduleDTO machine) {
        Objects.requireNonNull(context, "资源查询必须提供排程上下文");
        Date referenceTime = getScheduleShifts(context, context.getScheduleDate()).stream()
                .filter(Objects::nonNull)
                .filter(shift -> Objects.isNull(businessDate) || (Objects.nonNull(shift.getWorkDate())
                        && isSameDay(shift.getWorkDate(), businessDate)))
                .map(LhShiftConfigVO::getShiftStartDateTime)
                .filter(Objects::nonNull).min(Date::compareTo)
                .orElseThrow(() -> new IllegalStateException("资源查询范围没有有效班次起点，业务日=" + businessDate));
        if (Objects.nonNull(machine) && Objects.nonNull(machine.getEstimatedEndTime())
                && machine.getEstimatedEndTime().after(referenceTime)) {
            return machine.getEstimatedEndTime();
        }
        return referenceTime;
    }

    /**
     * 获取排程天数（优先硫化参数 SCHEDULE_DAYS，默认 {@link LhScheduleConstant#SCHEDULE_DAYS}）
     *
     * @param context 排程上下文，可为 null（返回默认值）
     * @return 天数，至少为 1
     */
    public static int getScheduleDays(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return Math.max(1, LhScheduleConstant.SCHEDULE_DAYS);
        }
        return context.getScheduleConfig().getScheduleDays();
    }

    /**
     * 填充班次跨自然日/月/年标记（默认系统时区）
     *
     * @param start    开始时间
     * @param end      结束时间
     * @param outDay   长度 1，输出是否跨自然日
     * @param outMonth 长度 1，输出是否跨自然月
     * @param outYear  长度 1，输出是否跨自然年
     */
    public static void fillCrossFlagsForShift(Date start, Date end,
            boolean[] outDay, boolean[] outMonth, boolean[] outYear) {
        ShiftBoundaryUtil.fillCrossFlags(start, end, outDay, outMonth, outYear);
    }

    /**
     * 模具计划等业务使用的「首班开始时间」：优先当前窗口第一班，否则回退 class1/目标日
     *
     * @param context 排程上下文
     * @param result  排程结果
     * @return 计划日时间
     */
    public static Date resolveFirstShiftStartForPlan(LhScheduleContext context, LhScheduleResult result) {
        if (context != null && !CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            Date t = context.getScheduleWindowShifts().get(0).getShiftStartDateTime();
            if (t != null) {
                return t;
            }
        }
        if (result != null && result.getClass1StartTime() != null) {
            return result.getClass1StartTime();
        }
        return context != null ? context.getScheduleTargetDate() : null;
    }

    /**
     * 查找指定日期偏移下第一个早班的班次索引
     *
     * @param shifts     班次列表
     * @param dateOffset 相对 T 日偏移
     * @return 班次索引，未找到返回 null
     */
    public static Integer findFirstMorningShiftIndexWithOffset(List<LhShiftConfigVO> shifts, int dateOffset) {
        if (CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        for (LhShiftConfigVO s : shifts) {
            if (s.isMorningShift() && s.getDateOffset() != null && s.getDateOffset() == dateOffset) {
                return s.getShiftIndex();
            }
        }
        return null;
    }

    /**
     * 查找指定日期偏移下第一个夜班的班次索引
     *
     * @param shifts     班次列表
     * @param dateOffset 相对 T 日偏移（如现行模板下「T+1 日夜班」为 1）
     * @return 班次索引，未找到返回 null
     */
    public static Integer findFirstNightShiftIndexWithOffset(List<LhShiftConfigVO> shifts, int dateOffset) {
        if (CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        for (LhShiftConfigVO s : shifts) {
            if (s.isNightShift() && s.getDateOffset() != null && s.getDateOffset() == dateOffset) {
                return s.getShiftIndex();
            }
        }
        return null;
    }

    /**
     * 将绝对时刻格式化为 HH:mm:ss（{@link DateUtil#format}，与 JVM 默认时区一致）
     *
     * @param instant 时间
     * @return 字符串
     */
    private static String formatInstantToHms(Date instant) {
        return DateUtil.format(instant, DatePattern.NORM_TIME_PATTERN);
    }

    /**
     * 构建班次展示名称：T 日 / T+n 日 + 班次类型描述
     *
     * @param dateOffset 相对 T 日偏移
     * @param type       班次类型
     * @return 展示名称
     */
    private static String buildShiftName(int dateOffset, ShiftEnum type) {
        String prefix;
        if (dateOffset == 0) {
            prefix = "T日";
        } else {
            prefix = "T+" + dateOffset + "日";
        }
        return prefix + type.getDescription();
    }

    /**
     * 构造默认模板中的一条班次 VO（排程 T 日锚点 + 绝对时刻转 HH:mm:ss）
     *
     * @param context     排程上下文
     * @param scheduleT   排程 T 日
     * @param shiftIndex  班次索引
     * @param shiftType   班次类型
     * @param dateOffset  相对 T 日偏移
     * @param startTime   合成后的开始时刻
     * @param endTime     合成后的结束时刻
     * @return 班次 VO
     */
    private static LhShiftConfigVO buildDefaultShiftVo(LhScheduleContext context, Date scheduleT,
            int shiftIndex, ShiftEnum shiftType, int dateOffset, Date startTime, Date endTime) {
        LhShiftConfigVO vo = new LhShiftConfigVO();
        vo.setScheduleBaseDate(scheduleT);
        vo.setShiftIndex(shiftIndex);
        vo.setShiftType(shiftType.getCode());
        vo.setShiftCode(shiftType.getCode());
        vo.setDateOffset(dateOffset);
        vo.setStartTime(formatInstantToHms(startTime));
        vo.setEndTime(formatInstantToHms(endTime));
        vo.setShiftName(buildShiftName(dateOffset, shiftType));
        vo.setShiftDuration(getShiftDurationHours(context));
        return vo;
    }

    /**
     * 获取夜班开始小时（从参数或默认值）
     *
     * @param context 排程上下文
     * @return 夜班开始小时
     */
    public static int getNightStartHour(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.NIGHT_SHIFT_START_HOUR;
        }
        return context.getScheduleConfig().getNightStartHour();
    }

    /**
     * 获取早班开始小时（从参数或默认值）
     *
     * @param context 排程上下文
     * @return 早班开始小时
     */
    public static int getMorningStartHour(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.MORNING_SHIFT_START_HOUR;
        }
        return context.getScheduleConfig().getMorningStartHour();
    }

    /**
     * 获取中班开始小时（从参数或默认值）
     *
     * @param context 排程上下文
     * @return 中班开始小时
     */
    public static int getAfternoonStartHour(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR;
        }
        return context.getScheduleConfig().getAfternoonStartHour();
    }

    /**
     * 获取每班时长（从参数或默认值）
     *
     * @param context 排程上下文
     * @return 每班时长（小时）
     */
    public static int getShiftDurationHours(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.SHIFT_DURATION_HOURS;
        }
        return context.getScheduleConfig().getShiftDurationHours();
    }

    /**
     * 获取换模含预热总时长（小时）
     *
     * @param context 排程上下文
     * @return 换模总时长（小时）
     */
    public static int getMouldChangeTotalHours(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.MOULD_CHANGE_TOTAL_HOURS;
        }
        return context.getScheduleConfig().getMouldChangeTotalHours();
    }

    /**
     * 获取换活字块总耗时（小时）
     *
     * @param context 排程上下文
     * @return 换活字块总耗时（小时）
     */
    public static int getTypeBlockChangeTotalHours(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.TYPE_BLOCK_CHANGE_TOTAL_HOURS;
        }
        return context.getScheduleConfig().getTypeBlockChangeTotalHours();
    }

    /**
     * 获取首检时间（小时）
     *
     * @param context 排程上下文
     * @return 首检时间（小时）
     */
    public static int getFirstInspectionHours(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.FIRST_INSPECTION_HOURS;
        }
        return context.getScheduleConfig().getFirstInspectionHours();
    }

    /**
     * 获取同班次非前2台首检数量。
     *
     * @param context 排程上下文
     * @return 首检数量，默认2
     */
    public static int getFirstInspectionQty(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.FIRST_INSPECTION_QTY;
        }
        return context.getScheduleConfig().getFirstInspectionQty();
    }

    /**
     * 获取维保重叠时的切换耗时（小时）
     *
     * @param context 排程上下文
     * @return 切换耗时（小时）
     */
    public static int getMaintenanceOverlapSwitchHours(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.MAINTENANCE_OVERLAP_SWITCH_HOURS;
        }
        return context.getScheduleConfig().getMaintenanceOverlapSwitchHours();
    }

    /**
     * 获取胶囊预热时间（分钟）。
     * <p>SYS0307009 为精度保养和计划性维修共用参数，修改配置会同步影响两条时间轴。</p>
     *
     * @param context 排程上下文
     * @return 预热分钟数
     */
    public static int getCapsulePreheatMinutes(LhScheduleContext context) {
        double capsulePreheatHours = LhScheduleConstant.CAPSULE_PREHEAT_HOURS.doubleValue();
        if (Objects.nonNull(context)) {
            String paramValue = context.getParamValue(
                    LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS, null);
            if (StringUtils.isEmpty(paramValue)) {
                LOG.warn("胶囊预热参数为空，使用默认值, paramCode: {}, defaultValue: {}",
                        LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS,
                        LhScheduleConstant.CAPSULE_PREHEAT_HOURS);
                paramValue = LhScheduleConstant.CAPSULE_PREHEAT_HOURS.toPlainString();
            }
            try {
                capsulePreheatHours = Double.parseDouble(paramValue.trim());
            } catch (NumberFormatException e) {
                LOG.warn("胶囊预热参数格式非法，使用默认值, paramCode: {}, rawValue: {}, defaultValue: {}",
                        LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS, paramValue,
                        LhScheduleConstant.CAPSULE_PREHEAT_HOURS);
                capsulePreheatHours = LhScheduleConstant.CAPSULE_PREHEAT_HOURS.doubleValue();
            }
        }
        if (capsulePreheatHours < 0D) {
            LOG.warn("胶囊预热参数为负数，使用默认值, paramCode: {}, rawValue: {}, defaultValue: {}",
                    LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS, capsulePreheatHours,
                    LhScheduleConstant.CAPSULE_PREHEAT_HOURS);
            capsulePreheatHours = LhScheduleConstant.CAPSULE_PREHEAT_HOURS.doubleValue();
        }
        return (int) Math.round(capsulePreheatHours * 60D);
    }

    /**
     * 获取禁止换模开始小时
     *
     * @param context 排程上下文
     * @return 禁止换模开始小时（默认20点）
     */
    public static int getNoMouldChangeStartHour(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR;
        }
        return context.getScheduleConfig().getNoMouldChangeStartHour();
    }

    /**
     * 获取每日换模总上限
     *
     * @param context 排程上下文
     * @return 每日换模总上限（默认15台）
     */
    public static int getDailyMouldChangeLimit(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.DEFAULT_DAILY_MOULD_CHANGE_LIMIT;
        }
        return context.getScheduleConfig().getDailyMouldChangeLimit();
    }

    /**
     * 获取早班换模上限
     *
     * @param context 排程上下文
     * @return 早班换模上限（默认8台）
     */
    public static int getMorningMouldChangeLimit(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.DEFAULT_MORNING_MOULD_CHANGE_LIMIT;
        }
        return context.getScheduleConfig().getMorningMouldChangeLimit();
    }

    /**
     * 获取中班换模上限
     *
     * @param context 排程上下文
     * @return 中班换模上限（默认7台）
     */
    public static int getAfternoonMouldChangeLimit(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.DEFAULT_AFTERNOON_MOULD_CHANGE_LIMIT;
        }
        return context.getScheduleConfig().getAfternoonMouldChangeLimit();
    }

    /**
     * 按实际计数日期解析限额；原T锚点来自快照，不读取当前工作日期或派生窗口。
     * @param context 本次上下文
     * @param dateKey 与次数账本一致的yyyy-MM-dd日期键
     * @return 该日有效限额；非覆盖日期保持原参数入口语义
     */
    public static MouldChangeQuotaLimits resolveMouldChangeQuota(LhScheduleContext context, String dateKey) {
        LocalDate date = LocalDate.parse(dateKey);
        MouldChangeQuotaSnapshot snapshot = Objects.isNull(context) ? null : context.getMouldChangeQuotaSnapshot();
        if (Objects.nonNull(snapshot) && (date.equals(snapshot.getOriginalStartDate())
                || date.equals(snapshot.getOriginalStartDate().plusDays(1)))) {
            return snapshot.getEffectiveLimits().get(dateKey);
        }
        // 无历史快照的独立调用及原窗口之外的日期继续读取基础参数，不修改配置。
        return new MouldChangeQuotaLimits(getMorningMouldChangeLimit(context),
                getAfternoonMouldChangeLimit(context), getDailyMouldChangeLimit(context));
    }

    /** @param context 上下文 @param targetDate 实际候选日期 @return 该日早班上限 */
    public static int getMorningMouldChangeLimit(LhScheduleContext context, Date targetDate) {
        return getMorningMouldChangeLimit(context, formatDate(targetDate));
    }

    /** @param context 上下文 @param dateKey 实际账本日期键 @return 该日早班上限 */
    public static int getMorningMouldChangeLimit(LhScheduleContext context, String dateKey) {
        return resolveMouldChangeQuota(context, dateKey).getMorningLimit();
    }

    /** @param context 上下文 @param targetDate 实际候选日期 @return 该日中班上限 */
    public static int getAfternoonMouldChangeLimit(LhScheduleContext context, Date targetDate) {
        return getAfternoonMouldChangeLimit(context, formatDate(targetDate));
    }

    /** @param context 上下文 @param dateKey 实际账本日期键 @return 该日中班上限 */
    public static int getAfternoonMouldChangeLimit(LhScheduleContext context, String dateKey) {
        return resolveMouldChangeQuota(context, dateKey).getAfternoonLimit();
    }

    /** @param context 上下文 @param targetDate 实际候选日期 @return 该日每日上限 */
    public static int getDailyMouldChangeLimit(LhScheduleContext context, Date targetDate) {
        return getDailyMouldChangeLimit(context, formatDate(targetDate));
    }

    /** @param context 上下文 @param dateKey 实际账本日期键 @return 该日每日上限 */
    public static int getDailyMouldChangeLimit(LhScheduleContext context, String dateKey) {
        return resolveMouldChangeQuota(context, dateKey).getDailyLimit();
    }

    /**
     * 获取收尾判定天数（可配置，默认3天）
     *
     * @param context 排程上下文
     * @return 收尾判定天数
     */
    public static int getEndingDetectDays(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.DEFAULT_ENDING_DAYS;
        }
        return context.getScheduleConfig().getEndingDetectDays();
    }

    /**
     * 获取机台收尾时间容差（分钟）
     *
     * @param context 排程上下文
     * @return 收尾时间容差（分钟，默认20分钟）
     */
    public static int getEndingToleranceMinutes(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return LhScheduleConstant.DEFAULT_ENDING_TIME_TOLERANCE_MINUTES;
        }
        return context.getScheduleConfig().getEndingTimeToleranceMinutes();
    }

    /**
     * 根据排程日期（T日）获取排程班次信息列表
     * <p>
     * 若上下文已解析 {@link LhScheduleContext#getScheduleWindowShifts()} 则直接返回其副本；
     * 否则使用与现网一致的默认 8 班模板（三班两两 + 跨日夜班）。
     * </p>
     *
     * @param context      排程上下文
     * @param scheduleDate 排程日期（T日）
     * @return 班次列表（1～N，N≤8）
     */
    public static List<LhShiftConfigVO> getScheduleShifts(LhScheduleContext context, Date scheduleDate) {
        if (context != null && !CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return new ArrayList<>(context.getScheduleWindowShifts());
        }
        return buildDefaultScheduleShifts(context, scheduleDate);
    }

    /**
     * 按班次业务日对排程窗口进行稳定分组。
     *
     * <p>分组严格使用 {@link LhShiftConfigVO#getWorkDate()}，不能用班次自然开始日期代替。
     * T+1、T+2 的晚班从前一自然日 22:00 开始，但业务归属仍分别是 T+1、T+2；
     * 使用业务日分组后才能得到“T 日早/中，后续日晚/早/中”的正确日编排切片。</p>
     *
     * @param shifts 已按 class1～classN 排序的排程窗口班次
     * @return 按业务日期保持原班次顺序的分组；空输入返回空 Map
     */
    public static LinkedHashMap<LocalDate, List<LhShiftConfigVO>> groupByWorkDate(
            List<LhShiftConfigVO> shifts) {
        LinkedHashMap<LocalDate, List<LhShiftConfigVO>> dayShiftMap =
                new LinkedHashMap<LocalDate, List<LhShiftConfigVO>>();
        if (CollectionUtils.isEmpty(shifts)) {
            return dayShiftMap;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            LocalDate workDate = shift.getWorkDate().toInstant()
                    .atZone(DEFAULT_ZONE).toLocalDate();
            dayShiftMap.computeIfAbsent(
                    workDate, key -> new ArrayList<LhShiftConfigVO>(3)).add(shift);
        }
        return dayShiftMap;
    }

    /**
     * 构建默认 8 班模板（与历史硬编码逻辑一致，受硫化参数中小时与班时长影响）
     *
     * @param context      排程上下文
     * @param scheduleDate T 日
     * @return 8 个班次
     */
    public static List<LhShiftConfigVO> buildDefaultScheduleShifts(LhScheduleContext context, Date scheduleDate) {
        int morningHour = getMorningStartHour(context);
        int afternoonHour = getAfternoonStartHour(context);
        int nightHour = getNightStartHour(context);
        int shiftDuration = getShiftDurationHours(context);

        List<LhShiftConfigVO> shifts = new ArrayList<>(LhScheduleConstant.MAX_SHIFT_SLOT_COUNT);

        Date tPlus1Day = addDays(scheduleDate, 1);
        Date tPlus2Day = addDays(scheduleDate, 2);

        Date tDayMorningStart = buildTime(scheduleDate, morningHour, 0, 0);
        Date tDayMorningEnd = addHours(tDayMorningStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 1, ShiftEnum.MORNING_SHIFT, 0, tDayMorningStart, tDayMorningEnd));

        Date tDayAfternoonStart = buildTime(scheduleDate, afternoonHour, 0, 0);
        Date tDayAfternoonEnd = addHours(tDayAfternoonStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 2, ShiftEnum.AFTERNOON_SHIFT, 0, tDayAfternoonStart, tDayAfternoonEnd));

        Date tPlus1NightStart = buildTime(scheduleDate, nightHour, 0, 0);
        Date tPlus1NightEnd = buildTime(tPlus1Day, morningHour, 0, 0);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 3, ShiftEnum.NIGHT_SHIFT, 1, tPlus1NightStart, tPlus1NightEnd));

        Date tPlus1MorningStart = buildTime(tPlus1Day, morningHour, 0, 0);
        Date tPlus1MorningEnd = addHours(tPlus1MorningStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 4, ShiftEnum.MORNING_SHIFT, 1, tPlus1MorningStart, tPlus1MorningEnd));

        Date tPlus1AfternoonStart = buildTime(tPlus1Day, afternoonHour, 0, 0);
        Date tPlus1AfternoonEnd = addHours(tPlus1AfternoonStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 5, ShiftEnum.AFTERNOON_SHIFT, 1, tPlus1AfternoonStart, tPlus1AfternoonEnd));

        Date tPlus2NightStart = buildTime(tPlus1Day, nightHour, 0, 0);
        Date tPlus2NightEnd = buildTime(tPlus2Day, morningHour, 0, 0);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 6, ShiftEnum.NIGHT_SHIFT, 2, tPlus2NightStart, tPlus2NightEnd));

        Date tPlus2MorningStart = buildTime(tPlus2Day, morningHour, 0, 0);
        Date tPlus2MorningEnd = addHours(tPlus2MorningStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 7, ShiftEnum.MORNING_SHIFT, 2, tPlus2MorningStart, tPlus2MorningEnd));

        Date tPlus2AfternoonStart = buildTime(tPlus2Day, afternoonHour, 0, 0);
        Date tPlus2AfternoonEnd = addHours(tPlus2AfternoonStart, shiftDuration);
        shifts.add(buildDefaultShiftVo(context, scheduleDate, 8, ShiftEnum.AFTERNOON_SHIFT, 2, tPlus2AfternoonStart, tPlus2AfternoonEnd));

        return shifts;
    }

    /**
     * 按统一半开区间规则解析时间所属班次。
     *
     * <p>班次归属唯一使用 {@code [shiftStart, shiftEnd)}：开始时刻属于当前班次，
     * 结束时刻属于后一个班次。新增选机、首检计数与既有班次索引入口必须共同复用
     * 本方法，避免06:00、14:00、22:00在不同调用链出现不同归属。</p>
     *
     * @param shifts 待匹配的班次列表
     * @param time 目标时间
     * @return 命中的班次；参数为空、班次时间不完整或未命中时返回null
     */
    public static LhShiftConfigVO resolveShiftByTime(
            List<LhShiftConfigVO> shifts,
            Date time) {
        if (CollectionUtils.isEmpty(shifts) || Objects.isNull(time)) {
            return null;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift)
                    || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            if (!time.before(shift.getShiftStartDateTime())
                    && time.before(shift.getShiftEndDateTime())) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 根据时间点判断所在班次索引（1-8）
     *
     * @param context      排程上下文
     * @param scheduleDate 排程日期（T日）
     * @param time         时间点
     * @return 班次索引（1-8），若不在任意班次内返回-1
     */
    public static int getShiftIndex(LhScheduleContext context, Date scheduleDate, Date time) {
        List<LhShiftConfigVO> shifts = getScheduleShifts(context, scheduleDate);
        LhShiftConfigVO matchedShift = resolveShiftByTime(shifts, time);
        return Objects.isNull(matchedShift) || Objects.isNull(matchedShift.getShiftIndex())
                ? -1 : matchedShift.getShiftIndex();
    }

    /**
     * 根据班次索引获取班次信息
     *
     * @param context      排程上下文
     * @param scheduleDate 排程日期（T日）
     * @param shiftIndex   班次索引（1-8）
     * @return 班次信息，未找到返回null
     */
    public static LhShiftConfigVO getShiftByIndex(LhScheduleContext context, Date scheduleDate, int shiftIndex) {
        List<LhShiftConfigVO> shifts = getScheduleShifts(context, scheduleDate);
        for (LhShiftConfigVO shift : shifts) {
            if (shift.getShiftIndex() != null && shift.getShiftIndex() == shiftIndex) {
                return shift;
            }
        }
        return null;
    }

    /**
     * 解析指定时间命中的班次序号。
     *
     * <p>班次命中区间为半开区间[班次开始时间, 班次结束时间)，与新增选机候选画像
     * 的班次判定保持一致；未命中窗口内任何班次时返回窗口外默认值。</p>
     *
     * @param context 排程上下文
     * @param date 目标时间
     * @return 命中班次序号；上下文、时间为空或未命中时返回窗口外默认值
     */
    public static int resolveShiftIndexByTime(LhScheduleContext context, Date date) {
        if (Objects.isNull(context) || Objects.isNull(date)
                || CollectionUtils.isEmpty(context.getScheduleWindowShifts())) {
            return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
        }
        LhShiftConfigVO matchedShift = resolveShiftByTime(
                context.getScheduleWindowShifts(), date);
        return Objects.isNull(matchedShift) || Objects.isNull(matchedShift.getShiftIndex())
                ? LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1
                : matchedShift.getShiftIndex();
    }

    /**
     * 判断指定时间是否在禁止换模时段（20:00（含）- 次日6:00（不含））。
     *
     * <p>换模开始条件统一使用 {@code startTime < 20:00}。因此机台恰好在20:00
     * 才具备换模条件时也必须顺延；06:00是早班及可换模窗口起点，可以立即开始换模。
     * 该方法是新增、换活字块、续作和换模均衡共用入口，禁止调用方自行放宽临界点。</p>
     *
     * @param context 排程上下文
     * @param time    时间点
     * @return true-禁止换模，false-可以换模
     */
    public static boolean isNoMouldChangeTime(LhScheduleContext context, Date time) {
        if (Objects.isNull(time)) {
            return false;
        }
        int noChangeStart = resolveMouldChangeCutoffHour(context);
        int morningHour = resolveMouldChangeMorningHour(context);
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        // 20:00整已经进入禁止窗口；06:00整退出禁止窗口，临界点统一按左闭右开判断。
        return hour >= noChangeStart || hour < morningHour;
    }

    /**
     * 禁止换模时段结束后，第一个可发起换模/切换的早班开始时刻。
     * <p>与跨日夜班口径一致：晚间段（≥禁止换模起始小时，默认 20:00）顺延到<strong>次日</strong>早班；
     * 凌晨段（&lt;早班起始小时，默认 6:00）属于同一跨日夜班的后半段，顺延到<strong>当日</strong>早班。</p>
     *
     * @param context  排程上下文
     * @param baseTime 当前处于禁止换模时段内的时间点
     * @return 下一个早班开始时间；context 或 baseTime 为 null 时返回 null
     */
    public static Date resolveNextMorningAfterNoMouldChangeWindow(LhScheduleContext context, Date baseTime) {
        if (context == null || baseTime == null) {
            return null;
        }
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(baseTime);
        int hour = calendar.get(Calendar.HOUR_OF_DAY);
        Date morningBaseDate = clearTime(baseTime);
        if (hour >= resolveMouldChangeCutoffHour(context)) {
            morningBaseDate = addDays(morningBaseDate, 1);
        }
        return buildTime(morningBaseDate, resolveMouldChangeMorningHour(context), 0, 0);
    }

    /**
     * 解析禁止换模窗口开始前的最晚可开始换模时刻。
     *
     * <p>禁止换模时段为 {@code [禁止换模开始小时(默认20:00), 次日早班开始小时(默认06:00))}。
     * 若给定时间位于晚间段（大于等于禁止换模开始小时），最晚可开始点回退到当天
     * 禁止换模开始小时前一刻；若位于凌晨段（小于早班开始小时），则回退到前一天
     * 禁止换模开始小时前一刻。该时刻严格早于禁止窗口，供“换模尽量贴近真实开产”使用，
     * 不改变既有 {@link #isNoMouldChangeTime(LhScheduleContext, Date)} 的临界点语义。</p>
     *
     * @param context  排程上下文
     * @param baseTime 当前处于禁止换模时段内的时间点
     * @return 最晚可开始换模时间；context 或 baseTime 为 null 时返回 null
     */
    public static Date resolveLatestMouldChangeStartTime(LhScheduleContext context, Date baseTime) {
        if (context == null || baseTime == null) {
            return null;
        }
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(baseTime);
        int hour = calendar.get(Calendar.HOUR_OF_DAY);
        Date baseDate = clearTime(baseTime);
        // 凌晨段属于前一夜的禁止换模时段，最晚可开始点回退到前一天。
        if (hour < resolveMouldChangeMorningHour(context)) {
            baseDate = addDays(baseDate, -1);
        }
        // 禁止换模开始小时整点已进入禁止窗口，因此最晚合法开始点为前一分钟最后一秒。
        int noChangeStart = resolveMouldChangeCutoffHour(context);
        return buildTime(baseDate, noChangeStart - 1, 59, 59);
    }

    /**
     * 解析换模统计日，启用新规则时从前一自然日 20:00 开始归入该统计日。
     *
     * @param context 排程上下文
     * @param time 原换模开始或额度查询时刻
     * @return 与额度账本一致的日期键
     */
    public static String resolveMouldChangeQuotaDateKey(LhScheduleContext context, Date time) {
        return usesMouldChangeStatisticsWindow(context)
                && DateUtil.hour(time, true) >= LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR
                ? formatDate(addDays(time, 1)) : formatDate(time);
    }

    /**
     * 解析换模统计班次，生产班次仍由工作日历确定。
     *
     * @param context 排程上下文
     * @param time 换模开始时刻
     * @return 早班或中班统计班次，旧规则的非换模班次返回空
     */
    public static ShiftEnum resolveMouldChangeQuotaShift(LhScheduleContext context, Date time) {
        if (usesMouldChangeStatisticsWindow(context)) {
            int hour = DateUtil.hour(time, true);
            return hour >= LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR
                    && hour < LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR
                    ? ShiftEnum.AFTERNOON_SHIFT : ShiftEnum.MORNING_SHIFT;
        }
        if (isMorningShift(context, time)) {
            return ShiftEnum.MORNING_SHIFT;
        }
        return isAfternoonShift(context, time) ? ShiftEnum.AFTERNOON_SHIFT : null;
    }

    /**
     * 获取换模统计中班起点，供换模均衡跨班继续搜索。
     *
     * @param context 排程上下文
     * @param time 当日参考时刻
     * @return 当日的换模中班起点
     */
    public static Date getAfternoonMouldChangeStart(LhScheduleContext context, Date time) {
        return usesMouldChangeStatisticsWindow(context)
                ? buildTime(time, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR, 0, 0)
                : getAfternoonShiftStart(context, time);
    }

    /**
     * 获取指定自然日最早允许新开换模的时刻。
     *
     * @param context 排程上下文
     * @param time 要计算的自然日参考时间
     * @return 当日早班可开始换模时间
     */
    public static Date getMorningMouldChangeStart(LhScheduleContext context, Date time) {
        return buildTime(time, resolveMouldChangeMorningHour(context), 0, 0);
    }

    /**
     * 只对已启用中班首件限制的工厂应用新的换模统计窗口。
     *
     * @param context 排程上下文
     * @return 是否启用新统计窗口
     */
    private static boolean usesMouldChangeStatisticsWindow(LhScheduleContext context) {
        return context != null && context.getScheduleConfig() != null
                && context.getScheduleConfig().getAfternoonFirstInspectionLimit() >= 0;
    }

    /**
     * 解析实际开始禁换模的小时，原配置可以更严格。
     *
     * @param context 排程上下文
     * @return 当晚禁换模起始小时
     */
    private static int resolveMouldChangeCutoffHour(LhScheduleContext context) {
        int configured = getNoMouldChangeStartHour(context);
        return usesMouldChangeStatisticsWindow(context)
                ? Math.min(configured, LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR) : configured;
    }

    /**
     * 解析早班最早允许开始换模的小时，原配置可以更严格。
     *
     * @param context 排程上下文
     * @return 早班解除禁换模的小时
     */
    private static int resolveMouldChangeMorningHour(LhScheduleContext context) {
        int configured = getMorningStartHour(context);
        return usesMouldChangeStatisticsWindow(context)
                ? Math.max(configured, LhScheduleConstant.MORNING_SHIFT_START_HOUR) : configured;
    }

    /**
     * 解析指定时间之后的下一个早班开始时刻。
     * <p>试制SKU换模必须在早班完成，如果机台释放时间不在早班时段，
     * 需要顺延到下一个早班开始时间，确保换模在早班内完成、生产从中班开始。</p>
     *
     * @param context  排程上下文
     * @param baseTime 基准时间
     * @return 下一个早班开始时间；context 或 baseTime 为 null 时返回 null
     */
    public static Date resolveNextMorningStart(LhScheduleContext context, Date baseTime) {
        if (context == null || baseTime == null) {
            return null;
        }
        int morningHour = getMorningStartHour(context);
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(baseTime);
        int hour = calendar.get(Calendar.HOUR_OF_DAY);
        Date morningBaseDate = clearTime(baseTime);
        // 如果在早班开始时间之前，下一个早班是当天
        if (hour < morningHour) {
            return buildTime(morningBaseDate, morningHour, 0, 0);
        }
        // 否则下一个早班是次日
        return buildTime(addDays(morningBaseDate, 1), morningHour, 0, 0);
    }

    /**
     * 判断指定时间是否在早班时段
     *
     * @param context 排程上下文
     * @param time    时间点
     * @return true-早班时段
     */
    public static boolean isMorningShift(LhScheduleContext context, Date time) {
        int morningHour = getMorningStartHour(context);
        int afternoonHour = getAfternoonStartHour(context);
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= morningHour && hour < afternoonHour;
    }

    /**
     * 判断指定时间是否在中班时段
     *
     * @param context 排程上下文
     * @param time    时间点
     * @return true-中班时段
     */
    public static boolean isAfternoonShift(LhScheduleContext context, Date time) {
        int afternoonHour = getAfternoonStartHour(context);
        int nightHour = getNightStartHour(context);
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= afternoonHour && hour < nightHour;
    }

    /**
     * 判断指定时间是否在夜班时段
     *
     * @param context 排程上下文
     * @param time    时间点
     * @return true-夜班时段
     */
    public static boolean isNightShift(LhScheduleContext context, Date time) {
        int nightHour = getNightStartHour(context);
        int morningHour = getMorningStartHour(context);
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return hour >= nightHour || hour < morningHour;
    }

    /**
     * 获取某天早班开始时间
     *
     * @param context 排程上下文
     * @param date    日期
     * @return 早班开始时间
     */
    public static Date getMorningShiftStart(LhScheduleContext context, Date date) {
        return buildTime(date, getMorningStartHour(context), 0, 0);
    }

    /**
     * 获取某天中班开始时间
     *
     * @param context 排程上下文
     * @param date    日期
     * @return 中班开始时间
     */
    public static Date getAfternoonShiftStart(LhScheduleContext context, Date date) {
        return buildTime(date, getAfternoonStartHour(context), 0, 0);
    }

    /**
     * 获取某天夜班开始时间（当天22:00）
     *
     * @param context 排程上下文
     * @param date    日期
     * @return 夜班开始时间
     */
    public static Date getNightShiftStart(LhScheduleContext context, Date date) {
        return buildTime(date, getNightStartHour(context), 0, 0);
    }

    /**
     * 判断两个时间是否在同一天
     *
     * @param date1 日期1
     * @param date2 日期2
     * @return true-同一天
     */
    public static boolean isSameDay(Date date1, Date date2) {
        Calendar cal1 = Calendar.getInstance();
        cal1.setTime(date1);
        Calendar cal2 = Calendar.getInstance();
        cal2.setTime(date2);
        return cal1.get(Calendar.YEAR) == cal2.get(Calendar.YEAR)
                && cal1.get(Calendar.DAY_OF_YEAR) == cal2.get(Calendar.DAY_OF_YEAR);
    }

    /**
     * 清除时间中的时分秒，只保留日期部分
     *
     * @param date 日期时间
     * @return 仅日期（00:00:00）
     */
    public static Date clearTime(Date date) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(date);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTime();
    }

    /**
     * 获取指定日期的结束时间（23:59:59.999）
     *
     * @param date 日期时间
     * @return 当天结束时间（23:59:59.999）
     */
    public static Date getEndTime(Date date) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(date);
        cal.set(Calendar.HOUR_OF_DAY, 23);
        cal.set(Calendar.MINUTE, 59);
        cal.set(Calendar.SECOND, 59);
        cal.set(Calendar.MILLISECOND, 999);
        return cal.getTime();
    }

    /**
     * 在指定日期基础上加N天
     *
     * @param date 基础日期
     * @param days 天数
     * @return 加天后的日期
     */
    public static Date addDays(Date date, int days) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(date);
        cal.add(Calendar.DAY_OF_MONTH, days);
        return cal.getTime();
    }

    /**
     * 在指定时间基础上加N小时
     *
     * @param time  基础时间
     * @param hours 小时数
     * @return 加小时后的时间
     */
    public static Date addHours(Date time, int hours) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        cal.add(Calendar.HOUR_OF_DAY, hours);
        return cal.getTime();
    }

    /**
     * 在指定时间基础上加N分钟
     *
     * @param time    基础时间
     * @param minutes 分钟数
     * @return 加分钟后的时间
     */
    public static Date addMinutes(Date time, int minutes) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(time);
        cal.add(Calendar.MINUTE, minutes);
        return cal.getTime();
    }

    /**
     * 构建指定日期+时:分:秒的时间对象
     *
     * @param date   日期（年月日取此参数）
     * @param hour   小时
     * @param minute 分钟
     * @param second 秒
     * @return 组合后的时间
     */
    public static Date buildTime(Date date, int hour, int minute, int second) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(date);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, second);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTime();
    }

    /**
     * 按常见格式解析时间字符串。
     *
     * @param value 时间字符串
     * @return 解析结果，无法识别时返回 null
     */
    public static Date parseFlexibleDateTime(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String text = value.trim();
        String[] patterns = new String[]{
                "yyyy-MM-dd HH:mm:ss",
                "yyyy-MM-dd HH:mm",
                "yyyy-MM-dd"
        };
        for (String pattern : patterns) {
            try {
                // TODO 后续可统一替换为 Hutool 日期解析，当前保留多格式兼容行为。
                SimpleDateFormat format = new SimpleDateFormat(pattern);
                format.setLenient(false);
                return format.parse(text);
            } catch (ParseException ignored) {
                // 尝试下一个格式
            }
        }
        return null;
    }

    /**
     * 计算两个时间之间的秒数差
     *
     * @param start 开始时间
     * @param end   结束时间
     * @return 秒数差（可负）
     */
    public static long diffSeconds(Date start, Date end) {
        return (end.getTime() - start.getTime()) / 1000L;
    }

    /**
     * 计算两个时间之间的小时数差（向下取整）
     *
     * @param start 开始时间
     * @param end   结束时间
     * @return 小时数差（可负）
     */
    public static long diffHours(Date start, Date end) {
        return diffSeconds(start, end) / 3600L;
    }

    /**
     * 判断两个时间之差是否在指定分钟容差范围内（|time1 - time2| <= toleranceMinutes）
     *
     * @param time1             时间1
     * @param time2             时间2
     * @param toleranceMinutes  容差分钟数
     * @return true-在容差范围内
     */
    public static boolean withinTolerance(Date time1, Date time2, int toleranceMinutes) {
        long diffMs = Math.abs(time1.getTime() - time2.getTime());
        return diffMs <= (long) toleranceMinutes * 60 * 1000L;
    }

    /**
     * 获取日期字符串（yyyyMMdd格式）
     *
     * @param date 日期
     * @return 日期字符串，如"20260327"
     */
    public static String getDateStr(Date date) {
        Calendar cal = Calendar.getInstance();
        cal.setTime(date);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH) + 1;
        int day = cal.get(Calendar.DAY_OF_MONTH);
        return String.format("%04d%02d%02d", year, month, day);
    }

    /**
     * 格式化日期（yyyy-MM-dd）。
     *
     * @param date 日期
     * @return 格式化字符串，入参为null时返回null
     */
    public static String formatDate(Date date) {
        if (Objects.isNull(date)) {
            return null;
        }
        return DateUtil.format(date, DatePattern.NORM_DATE_PATTERN);
    }

    /**
     * 格式化日期时间（yyyy-MM-dd HH:mm:ss）。
     *
     * @param date 日期时间
     * @return 格式化字符串，入参为null时返回null
     */
    public static String formatDateTime(Date date) {
        if (Objects.isNull(date)) {
            return null;
        }
        return DateUtil.format(date, DatePattern.NORM_DATETIME_PATTERN);
    }

    /**
     * 按当前班次列表初始化上下文中的班次运行态 Map（key=班次索引，顺序与班次列表一致）
     *
     * @param context 排程上下文
     * @param shifts  班次列表（通常为 8 班）
     */
    public static void initShiftRuntimeStateMap(LhScheduleContext context, List<LhShiftConfigVO> shifts) {
        if (context == null || shifts == null) {
            return;
        }
        int cap = shifts.size();
        Map<Integer, ShiftRuntimeState> map = new LinkedHashMap<>(Math.max(1, cap));
        for (LhShiftConfigVO shift : shifts) {
            ShiftRuntimeState s = new ShiftRuntimeState();
            s.setShiftIndex(shift.getShiftIndex());
            s.setAvailable(true);
            s.setRemainingCapacity(0);
            s.setUnavailableReason(null);
            if (context.getShiftProductionControlMap() != null) {
                ShiftProductionControlDTO control = context.getShiftProductionControlMap().get(shift.getShiftIndex());
                if (control != null) {
                    s.setAvailable(control.isCanSchedule());
                    s.setUnavailableReason(control.getUnavailableReason());
                }
            }
            map.put(shift.getShiftIndex(), s);
        }
        context.setShiftRuntimeStateMap(map);
    }
}
