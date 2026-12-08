package com.zlt.aps.lh.context;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.enums.ScheduleTargetModeEnum;
import com.zlt.aps.lh.component.LightweightLogisticsMatchService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.math.BigDecimal;
import java.util.*;

/**
 * 硫化排程配置快照
 * <p>统一承载本次排程已解析的配置值，优先级：LhParams > 常量默认值</p>
 *
 * @author APS
 */
@Slf4j
public class LhScheduleConfig {

    /**
     * 中班首件限制缺省关闭，由工厂明确配置后启用。
     */
    public static final int UNLIMITED_AFTERNOON_FIRST_INSPECTION = -1;

    /**
     * 本批次已解析的中班首件限制。
     */
    private final int afternoonFirstInspectionLimit;

    /**
     * 普通新增及直接换块共用的最小余量，随工厂快照解析一次。
     */
    private final int formalNewMinSurplusQty;

    /**
     * 收尾与新增小余量共用的继续排产百分比。
     */
    private final int smallEndingSurplusKeepRatioPercent;

    /** 已解析的参数快照（值均为字符串，按需转换） */
    private final Map<String, String> resolvedParamMap;

    /**
     * 本批次换模或换活字块首班计划量上限，-1表示关闭新限制。
     */
    private final int firstShiftPlanQtyLimit;

    /** 按日标准量排产结构集合；构造配置快照时一次解析，排产过程中只做精确匹配 */
    private final Set<String> dailyStandardCapacityStructureSet;

    /** 优先续作硫化机台前缀集合；构造配置快照时一次解析，降模排序过程中只做前缀匹配 */
    private final Set<String> priorityContinuationMachinePrefixSet;

    /**
     * 本批次已解析的物流配置和结构匹配缓存，供同一排程的选料及预演使用。
     */
    private final LightweightLogisticsMatchService lightweightLogistics;

    /**
     * 构造配置快照
     *
     * @param resolvedParamMap 已解析参数
     */
    public LhScheduleConfig(Map<String, String> resolvedParamMap) {
        this.resolvedParamMap = new HashMap<>(resolvedParamMap);
        String fixedPlanKey = LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED;
        String fixedPlanValue = this.resolvedParamMap.get(fixedPlanKey);
        this.resolvedParamMap.put(fixedPlanKey, "1".equals(fixedPlanValue) ? "1" : "0");
        this.afternoonFirstInspectionLimit = Math.max(UNLIMITED_AFTERNOON_FIRST_INSPECTION,
                this.getParamIntValue(LhScheduleParamConstant.AFTERNOON_FIRST_INSPECTION_LIMIT,
                        UNLIMITED_AFTERNOON_FIRST_INSPECTION));
        this.lightweightLogistics = LightweightLogisticsMatchService.parse(this.resolvedParamMap.getOrDefault(
                LhScheduleParamConstant.LIGHTWEIGHT_LOGISTICS_CONFIG, LhScheduleConstant.LIGHTWEIGHT_LOGISTICS_CONFIG));
        this.formalNewMinSurplusQty = this.resolveNonNegativeThreshold(LhScheduleParamConstant.FORMAL_NEW_MIN_SURPLUS_QTY,
                LhScheduleConstant.FORMAL_NEW_MIN_SURPLUS_QTY);
        this.smallEndingSurplusKeepRatioPercent = this.resolveNonNegativeThreshold(
                LhScheduleParamConstant.SMALL_ENDING_SURPLUS_KEEP_RATIO_PERCENT,
                LhScheduleConstant.SMALL_ENDING_SURPLUS_KEEP_RATIO_PERCENT);
        this.firstShiftPlanQtyLimit = this.parseFirstShiftPlanQtyLimit();
        this.dailyStandardCapacityStructureSet = parseDailyStandardCapacityStructureSet(
                this.resolvedParamMap.get(LhScheduleParamConstant.DAILY_STANDARD_CAPACITY_STRUCTURE_LIST));
        Set<String> configuredPrefixSet = parseCommaSeparatedValueSet(
                this.resolvedParamMap.get(LhScheduleParamConstant.PRIORITY_CONTINUATION_MACHINE_PREFIXES));
        this.priorityContinuationMachinePrefixSet = configuredPrefixSet.isEmpty()
                ? parseCommaSeparatedValueSet(LhScheduleConstant.PRIORITY_CONTINUATION_MACHINE_PREFIXES)
                : configuredPrefixSet;
    }

    /**
     * 判断本批是否禁止原定未来的历史新增交替提前至T日。
     *
     * @return 工厂参数值为 1 时返回 true
     */
    public boolean isTDayChangeoverPlanFixed() {
        return "1".equals(resolvedParamMap.get(LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED));
    }

    /**
     * 获取已解析参数快照
     *
     * @return 参数快照
     */
    public Map<String, String> getResolvedParamMap() {
        return Collections.unmodifiableMap(resolvedParamMap);
    }

    /**
     * 取得已按本批配置初始化的轻量化物流匹配服务。
     *
     * @return 本批次匹配服务
     */
    public LightweightLogisticsMatchService getLightweightLogistics() {
        return this.lightweightLogistics;
    }

    /**
     * 获取字符串参数值
     *
     * @param paramCode    参数编码
     * @param defaultValue 默认值
     * @return 参数值
     */
    public String getParamValue(String paramCode, String defaultValue) {
        String value = resolvedParamMap.get(paramCode);
        return StringUtils.isEmpty(value) ? defaultValue : value;
    }

    /**
     * 获取整数参数值
     *
     * @param paramCode    参数编码
     * @param defaultValue 默认值
     * @return 参数值
     */
    public int getParamIntValue(String paramCode, int defaultValue) {
        String value = resolvedParamMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 读取换模或换活字块首班计划量上限，明确空值及-1关闭限制，缺失参数记录使用默认10条。
     *
     * @return 非负数量上限；关闭限制时返回-1
     */
    public int getFirstShiftPlanQtyLimit() {
        return this.firstShiftPlanQtyLimit;
    }

    /**
     * 获取当前工厂本批次的中班首件限制。
     *
     * @return 非负次数上限，或表示不限的 -1
     */
    public int getAfternoonFirstInspectionLimit() {
        return this.afternoonFirstInspectionLimit;
    }

    /**
     * 构建配置快照时解析一次首班上限，非法配置记录原因并关闭新限制。
     *
     * @return 非负数量上限，空值、-1或非法值返回-1
     */
    private int parseFirstShiftPlanQtyLimit() {
        String paramCode = LhScheduleParamConstant.FIRST_SHIFT_PLAN_QTY_LIMIT;
        if (!this.resolvedParamMap.containsKey(paramCode)) {
            return LhScheduleConstant.FIRST_SHIFT_PLAN_QTY_LIMIT;
        }
        String value = this.resolvedParamMap.get(paramCode);
        if (StringUtils.isBlank(value)) {
            return -1;
        }
        try {
            int limit = Integer.parseInt(value.trim());
            if (limit >= -1) {
                return limit;
            }
        } catch (NumberFormatException exception) {
            log.warn("首班计划量上限不是有效整数，关闭新限制, paramCode={}, value={}", paramCode, value);
            return -1;
        }
        log.warn("首班计划量上限小于-1，关闭新限制, paramCode={}, value={}", paramCode, value);
        return -1;
    }

    /**
     * 获取浮点参数值
     *
     * @param paramCode    参数编码
     * @param defaultValue 默认值
     * @return 参数值
     */
    public double getParamDoubleValue(String paramCode, double defaultValue) {
        String value = resolvedParamMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 获取高精度小数参数值。
     *
     * @param paramCode 参数编码
     * @param defaultValue 默认值
     * @return 参数值
     */
    public BigDecimal getParamBigDecimalValue(String paramCode, BigDecimal defaultValue) {
        String value = resolvedParamMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            return defaultValue;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 以下为常用业务参数的强类型快捷读取，避免调用方重复传参数编码与默认值。
     */
    public int getScheduleDays() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.SCHEDULE_DAYS, LhScheduleConstant.SCHEDULE_DAYS));
    }

    public boolean isFullCapacitySchedulingEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_FULL_CAPACITY_SCHEDULING,
                LhScheduleConstant.ENABLE_FULL_CAPACITY_SCHEDULING) == 1;
    }

    public boolean isEndingBySurplusInFullModeEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_ENDING_BY_SURPLUS_IN_FULL_MODE,
                LhScheduleConstant.ENABLE_ENDING_BY_SURPLUS_IN_FULL_MODE) == 1;
    }

    /**
     * 判断试制、量试是否允许参与新增排产。
     * <p>该参数只控制新增排产：关闭时试制、量试不得通过普通换活字块和普通新增上机；有效前日指定交替由资格服务定向豁免，
     * 统一在S4.5新增排产入口拦截并写未排；续作排产、同物料多状态续作切换和续作加机台补偿
     * 均不受该参数影响。</p>
     *
     * @return true-新增排产允许试制量试按日计划准入参与排产；false-新增排产拦截试制量试（默认）
     */
    public boolean isTrialMassTrialSchedulingEnabled() {
        return getParamIntValue(LhScheduleParamConstant.TRIAL_MASS_TRIAL_SCHEDULING_ENABLED,
                LhScheduleConstant.TRIAL_MASS_TRIAL_SCHEDULING_ENABLED) == 1;
    }

    public ScheduleTargetModeEnum getScheduleTargetMode() {
        return isFullCapacitySchedulingEnabled()
                ? ScheduleTargetModeEnum.CAPACITY_FULL
                : ScheduleTargetModeEnum.DEMAND_DRIVEN;
    }

    public int getNightStartHour() {
        return getParamIntValue(LhScheduleParamConstant.NIGHT_START_HOUR, LhScheduleConstant.NIGHT_SHIFT_START_HOUR);
    }

    public int getMorningStartHour() {
        return getParamIntValue(LhScheduleParamConstant.MORNING_START_HOUR, LhScheduleConstant.MORNING_SHIFT_START_HOUR);
    }

    public int getAfternoonStartHour() {
        return getParamIntValue(LhScheduleParamConstant.AFTERNOON_START_HOUR, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR);
    }

    public int getShiftDurationHours() {
        return getParamIntValue(LhScheduleParamConstant.SHIFT_DURATION_HOURS, LhScheduleConstant.SHIFT_DURATION_HOURS);
    }

    public int getNoMouldChangeStartHour() {
        return getParamIntValue(LhScheduleParamConstant.NO_MOULD_CHANGE_START_HOUR, LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR);
    }

    public int getNoMouldChangeEndHour() {
        return getParamIntValue(LhScheduleParamConstant.NO_MOULD_CHANGE_END_HOUR, LhScheduleConstant.NO_MOULD_CHANGE_END_HOUR);
    }

    public int getDailyMouldChangeLimit() {
        return getParamIntValue(LhScheduleParamConstant.DAILY_MOULD_CHANGE_LIMIT, LhScheduleConstant.DEFAULT_DAILY_MOULD_CHANGE_LIMIT);
    }

    public int getMorningMouldChangeLimit() {
        return getParamIntValue(LhScheduleParamConstant.MORNING_MOULD_CHANGE_LIMIT, LhScheduleConstant.DEFAULT_MORNING_MOULD_CHANGE_LIMIT);
    }

    public int getAfternoonMouldChangeLimit() {
        return getParamIntValue(LhScheduleParamConstant.AFTERNOON_MOULD_CHANGE_LIMIT, LhScheduleConstant.DEFAULT_AFTERNOON_MOULD_CHANGE_LIMIT);
    }

    public int getMouldChangePreheatHours() {
        return getParamIntValue(LhScheduleParamConstant.MOULD_CHANGE_PREHEAT_HOURS, LhScheduleConstant.MOULD_CHANGE_PREHEAT_HOURS);
    }

    public int getMouldChangeOtherHours() {
        return getParamIntValue(LhScheduleParamConstant.MOULD_CHANGE_OTHER_HOURS, LhScheduleConstant.MOULD_CHANGE_OTHER_HOURS);
    }

    public int getMouldChangeTotalHours() {
        return getParamIntValue(LhScheduleParamConstant.MOULD_CHANGE_TOTAL_HOURS, LhScheduleConstant.MOULD_CHANGE_TOTAL_HOURS);
    }

    public int getTypeBlockChangeTotalHours() {
        return getParamIntValue(LhScheduleParamConstant.TYPE_BLOCK_CHANGE_TOTAL_HOURS, LhScheduleConstant.TYPE_BLOCK_CHANGE_TOTAL_HOURS);
    }

    public int getFirstInspectionHours() {
        return getParamIntValue(LhScheduleParamConstant.FIRST_INSPECTION_HOURS, LhScheduleConstant.FIRST_INSPECTION_HOURS);
    }

    public int getMaxFirstInspectionPerShift() {
        return getParamIntValue(LhScheduleParamConstant.MAX_FIRST_INSPECTION_PER_SHIFT, LhScheduleConstant.MAX_FIRST_INSPECTION_PER_SHIFT);
    }

    public int getFirstTwoFirstInspectionQty() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.FIRST_TWO_FIRST_INSPECTION_QTY,
                LhScheduleConstant.FIRST_TWO_FIRST_INSPECTION_QTY));
    }

    public int getFirstInspectionQty() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.FIRST_INSPECTION_QTY,
                LhScheduleConstant.FIRST_INSPECTION_QTY));
    }

    /**
     * 获取胶囊使用次数上限。
     *
     * <p>本批初值取左右模次数最大值，后续按物理机台实际总产量累计。只有本批尚未处理阈值，
     * 且“当前机台次数 + 候选物理总产量”严格大于该值时才首次扣量；刚好达到上限不触发。</p>
     *
     * @return 胶囊使用次数上限，最小为1；本批按机台总量累计并仅首次严格跨限触发
     */
    public int getCapsuleUsageUpperLimit() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.CAPSULE_FORCE_DOWN_COUNT,
                LhScheduleConstant.CAPSULE_FORCE_DOWN_COUNT));
    }

    /**
     * 获取换胶囊班次满产时的固定扣减量。
     *
     * <p>仅当触发换胶囊的班次已经达到实际可用班产时使用该数量扣减；班次未满产时
     * 改由 {@link #getCapsuleReplacementDurationHours()} 形成时间占用，禁止两种方式叠加。</p>
     *
     * @return 本批首次严格跨限且班次满产时的扣减量，最小为0
     */
    public int getCapsuleChangeLossQty() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.CAPSULE_CHANGE_LOSS_QTY,
                LhScheduleConstant.CAPSULE_CHANGE_LOSS_QTY));
    }

    /**
     * 获取换胶囊时长。
     *
     * <p>仅当触发换胶囊的班次未满产时使用。参数无效时由配置解析器回退默认值，
     * 这里仍保留最小1小时保护，避免运行态生成零时长窗口。</p>
     *
     * @return 换胶囊占用时长（小时）
     */
    public int getCapsuleReplacementDurationHours() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.CAPSULE_REPLACEMENT_DURATION_HOURS,
                LhScheduleConstant.CAPSULE_REPLACEMENT_DURATION_HOURS));
    }

    /**
     * 获取同班次总计划量上限。
     * <p>该参数只由新增排产入口消费，配置为0或负数时由策略入口按不限制处理。</p>
     *
     * @return 同班次总计划量上限
     */
    public int getClassTotalQtyUpLimit() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.CLASS_TOTAL_QTY_UP_LIMIT,
                LhScheduleConstant.CLASS_TOTAL_QTY_UP_LIMIT));
    }

    /**
     * 获取SKU收尾延期评估的正整数业务日天数。
     *
     * @return 已解析延期天数，未配置时为1
     */
    public int getSkuEndingDeferredExpansionDays() {
        return getParamIntValue(LhScheduleParamConstant.SKU_ENDING_DEFERRED_EXPANSION_DAYS,
                LhScheduleConstant.DEFAULT_SKU_ENDING_DEFERRED_EXPANSION_DAYS);
    }

    public int getEndingDetectDays() {
        return getParamIntValue(LhScheduleParamConstant.ENDING_DETECT_DAYS, LhScheduleConstant.DEFAULT_ENDING_DAYS);
    }

    public int getStructureEndingDays() {
        return getParamIntValue(LhScheduleParamConstant.STRUCTURE_ENDING_DAYS, LhScheduleConstant.DEFAULT_STRUCTURE_ENDING_DAYS);
    }

    public int getEndingTimeToleranceMinutes() {
        return getParamIntValue(LhScheduleParamConstant.ENDING_TIME_TOLERANCE_MINUTES,
                LhScheduleConstant.DEFAULT_ENDING_TIME_TOLERANCE_MINUTES);
    }

    public int getDryIceDurationHours() {
        return getParamIntValue(LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
    }

    public int getDryIceWarningDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.DRY_ICE_WARNING_DAYS,
                LhScheduleConstant.DRY_ICE_WARNING_DAYS));
    }

    public int getDryIceAdvanceDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.DRY_ICE_ADVANCE_DAYS,
                LhScheduleConstant.DRY_ICE_ADVANCE_DAYS));
    }

    public int getDryIceDailyLimit() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.DRY_ICE_DAILY_LIMIT,
                LhScheduleConstant.DRY_ICE_DAILY_LIMIT));
    }

    public int getDryIceMorningShiftLimit() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.DRY_ICE_MORNING_SHIFT_LIMIT,
                LhScheduleConstant.DRY_ICE_MORNING_SHIFT_LIMIT));
    }

    public int getDryIceAfternoonShiftLimit() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.DRY_ICE_AFTERNOON_SHIFT_LIMIT,
                LhScheduleConstant.DRY_ICE_AFTERNOON_SHIFT_LIMIT));
    }

    public String getDryIceWorkStartTime() {
        return getParamValue(LhScheduleParamConstant.DRY_ICE_WORK_START_TIME, LhScheduleConstant.DRY_ICE_WORK_START_TIME);
    }

    public String getDryIceWorkEndTime() {
        return getParamValue(LhScheduleParamConstant.DRY_ICE_WORK_END_TIME, LhScheduleConstant.DRY_ICE_WORK_END_TIME);
    }

    public int getSandBlastDurationHours() {
        return this.getParamIntValue(LhScheduleParamConstant.SAND_BLAST_DURATION_HOURS,
                LhScheduleConstant.SAND_BLAST_DURATION_HOURS);
    }

    public int getSandBlastWarningDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.SAND_BLAST_WARNING_DAYS,
                LhScheduleConstant.SAND_BLAST_WARNING_DAYS));
    }

    public int getSandBlastAdvanceDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.SAND_BLAST_ADVANCE_DAYS,
                LhScheduleConstant.SAND_BLAST_ADVANCE_DAYS));
    }

    public int getSandBlastWithInspectionHours() {
        // 总占用时间只由两个独立时长推导，旧总时长参数不再参与排程。
        return this.getSandBlastDurationHours() + this.getSandBlastFirstInspectionHours();
    }

    /** @return 喷砂首检时长，单位小时 */
    public int getSandBlastFirstInspectionHours() {
        return this.getParamIntValue(LhScheduleParamConstant.SAND_BLAST_FIRST_INSPECTION_HOURS,
                LhScheduleConstant.SAND_BLAST_FIRST_INSPECTION_HOURS);
    }

    /** @return 一次物理喷砂事件的首检总条数 */
    public int getSandBlastFirstInspectionQty() {
        return this.getParamIntValue(LhScheduleParamConstant.SAND_BLAST_FIRST_INSPECTION_QTY,
                LhScheduleConstant.SAND_BLAST_FIRST_INSPECTION_QTY);
    }

    public int getSandBlastDailyLimit() {
        return Math.min(LhScheduleConstant.SAND_BLAST_MAX_DAILY_LIMIT,
                Math.max(1, this.getParamIntValue(LhScheduleParamConstant.SAND_BLAST_DAILY_LIMIT,
                        LhScheduleConstant.SAND_BLAST_DAILY_LIMIT)));
    }

    public boolean isSandBlastSkipSundayEnabled() {
        return getParamIntValue(LhScheduleParamConstant.SAND_BLAST_SKIP_SUNDAY_ENABLED,
                LhScheduleConstant.SAND_BLAST_SKIP_SUNDAY_ENABLED) == 1;
    }

    public boolean isSandBlastSkipHolidayEnabled() {
        return getParamIntValue(LhScheduleParamConstant.SAND_BLAST_SKIP_HOLIDAY_ENABLED,
                LhScheduleConstant.SAND_BLAST_SKIP_HOLIDAY_ENABLED) == 1;
    }

    public String getSandBlastMaintenanceDates() {
        return getParamValue(LhScheduleParamConstant.SAND_BLAST_MAINTENANCE_DATES,
                LhScheduleConstant.SAND_BLAST_MAINTENANCE_DATES);
    }

    public boolean isSandBlastOnMaintenanceDateAllowed() {
        return getParamIntValue(LhScheduleParamConstant.SAND_BLAST_ALLOW_ON_MAINTENANCE_DATE,
                LhScheduleConstant.SAND_BLAST_ALLOW_ON_MAINTENANCE_DATE) == 1;
    }

    public boolean isSandBlastSundayManualAllowed() {
        return getParamIntValue(LhScheduleParamConstant.SAND_BLAST_ALLOW_SUNDAY_MANUAL_ENABLED,
                LhScheduleConstant.SAND_BLAST_ALLOW_SUNDAY_MANUAL_ENABLED) == 1;
    }

    public int getSandBlastSundayMinAlternatePlanCount() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.SAND_BLAST_SUNDAY_MIN_ALTERNATE_PLAN_COUNT,
                LhScheduleConstant.SAND_BLAST_SUNDAY_MIN_ALTERNATE_PLAN_COUNT));
    }

    public int getMaintenanceDurationHours() {
        return getParamIntValue(LhScheduleParamConstant.MAINTENANCE_DURATION_HOURS, LhScheduleConstant.MAINTENANCE_DURATION_HOURS);
    }

    public int getMaintenanceStartHour() {
        return getParamIntValue(LhScheduleParamConstant.MAINTENANCE_START_HOUR, LhScheduleConstant.MAINTENANCE_START_HOUR);
    }

    public int getMaintenanceWarningDays() {
        return getParamIntValue(LhScheduleParamConstant.MAINTENANCE_WARNING_DAYS, LhScheduleConstant.MAINTENANCE_WARNING_DAYS);
    }

    public int getMaintenanceDailyLimit() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.MAINTENANCE_DAILY_LIMIT,
                LhScheduleConstant.MAINTENANCE_DAILY_LIMIT));
    }

    public boolean isMaintenanceOnSundayAllowed() {
        return getParamIntValue(LhScheduleParamConstant.ALLOW_MAINTENANCE_ON_SUNDAY,
                LhScheduleConstant.ALLOW_MAINTENANCE_ON_SUNDAY) == 1;
    }

    public int getMaintenanceHolidayBlockDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.MAINTENANCE_HOLIDAY_BLOCK_DAYS,
                LhScheduleConstant.MAINTENANCE_HOLIDAY_BLOCK_DAYS));
    }

    public int getMaintenanceForceCheckDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.MAINTENANCE_FORCE_CHECK_DAYS,
                LhScheduleConstant.MAINTENANCE_FORCE_CHECK_DAYS));
    }

    public boolean isMaintenanceOnInventoryDayAllowed() {
        return getParamIntValue(LhScheduleParamConstant.ALLOW_MAINTENANCE_ON_INVENTORY_DAY,
                LhScheduleConstant.ALLOW_MAINTENANCE_ON_INVENTORY_DAY) == 1;
    }

    public double getCapsulePreheatHours() {
        return getParamDoubleValue(LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS,
                LhScheduleConstant.CAPSULE_PREHEAT_HOURS.doubleValue());
    }

    public int getMaintenanceOverlapSwitchHours() {
        return getParamIntValue(LhScheduleParamConstant.MAINTENANCE_OVERLAP_SWITCH_HOURS,
                LhScheduleConstant.MAINTENANCE_OVERLAP_SWITCH_HOURS);
    }

    /**
     * 获取精度计划执行日前允许插排的SKU最大完整待排量。
     *
     * @return 最大完整待排量；配置缺失、非法或非正数时返回默认50条
     */
    public int getPrecisionPreInsertMaxQty() {
        int configuredValue = getParamIntValue(
                LhScheduleParamConstant.PRECISION_PRE_INSERT_MAX_QTY,
                LhScheduleConstant.PRECISION_PRE_INSERT_MAX_QTY);
        return configuredValue > 0
                ? configuredValue : LhScheduleConstant.PRECISION_PRE_INSERT_MAX_QTY;
    }

    public int getMachineStopTimeoutHours() {
        return getParamIntValue(LhScheduleParamConstant.MACHINE_STOP_TIMEOUT_HOURS, LhScheduleConstant.MACHINE_STOP_TIMEOUT_HOURS);
    }

    /**
     * 判断是否启用硫化定点机台规则。
     *
     * @return true-启用；false-关闭
     */
    public boolean isSpecifyMachineRuleEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_SPECIFY_MACHINE_RULE,
                LhScheduleConstant.ENABLE_SPECIFY_MACHINE_RULE) == 1;
    }

    public int getMouldCleaningAdvanceDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.MOULD_CLEANING_ADVANCE_DAYS,
                LhScheduleConstant.MOULD_CLEANING_ADVANCE_DAYS));
    }

    /**
     * 获取清洗跳过近收尾天数阈值。
     * <p>机台当前物料剩余排产天数 <= 该阈值时跳过干冰/喷砂清洗，设为 0 关闭此特性。</p>
     *
     * @return 阈值天数（最小 0）
     */
    public int getCleaningSkipEndingDayThreshold() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.CLEANING_SKIP_ENDING_DAY_THRESHOLD,
                LhScheduleConstant.CLEANING_SKIP_ENDING_DAY_THRESHOLD));
    }

    public int getShutdownDayMinus3Rate() {
        return getParamIntValue(LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_3_RATE, LhScheduleConstant.SHUTDOWN_DAY_MINUS_3_RATE);
    }

    public int getShutdownDayMinus2Rate() {
        return getParamIntValue(LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_2_RATE, LhScheduleConstant.SHUTDOWN_DAY_MINUS_2_RATE);
    }

    public int getShutdownDayMinus1Rate() {
        return getParamIntValue(LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_1_RATE, LhScheduleConstant.SHUTDOWN_DAY_MINUS_1_RATE);
    }

    public int getStartupFirstDayRate() {
        return getParamIntValue(LhScheduleParamConstant.STARTUP_FIRST_DAY_RATE, LhScheduleConstant.STARTUP_FIRST_DAY_RATE);
    }

    public boolean isOpenStopProductionControlEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_OPEN_STOP_PRODUCTION_CONTROL,
                LhScheduleConstant.ENABLE_OPEN_STOP_PRODUCTION_CONTROL) == 1;
    }

    public String getCuringOpenMoldTime() {
        return getParamValue(LhScheduleParamConstant.CURING_OPEN_MOLD_TIME, LhScheduleConstant.CURING_OPEN_MOLD_TIME);
    }

    public String getCuringStopPotTime() {
        return getParamValue(LhScheduleParamConstant.CURING_STOP_POT_TIME, LhScheduleConstant.CURING_STOP_POT_TIME);
    }

    public BigDecimal getOpenProductionShortageThresholdRate() {
        return getParamBigDecimalValue(LhScheduleParamConstant.OPEN_PRODUCTION_SHORTAGE_THRESHOLD_RATE,
                LhScheduleConstant.OPEN_PRODUCTION_SHORTAGE_THRESHOLD_RATE);
    }

    public String getOpenProductionWinterTireKeywords() {
        return getParamValue(LhScheduleParamConstant.OPEN_PRODUCTION_WINTER_TIRE_KEYWORDS,
                LhScheduleConstant.OPEN_PRODUCTION_WINTER_TIRE_KEYWORDS);
    }

    public int getTrialDailyLimit() {
        return getParamIntValue(LhScheduleParamConstant.TRIAL_DAILY_LIMIT, LhScheduleConstant.TRIAL_DAILY_LIMIT);
    }

    /**
     * @deprecated 单控基准机台已废弃，机台已在 T_LH_MACHINE_INFO 表中直接拆分为 L/R 后缀编码。
     *             该方法不再被生产代码使用，仅保留以兼容旧参数配置。
     */
    @Deprecated
    public String getSingleControlMachineCodes() {
        return getParamValue(LhScheduleParamConstant.SINGLE_CONTROL_MACHINE_CODES,
                LhScheduleConstant.SINGLE_CONTROL_MACHINE_CODES);
    }

    public int getSmallBatchSkuThreshold() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.SMALL_BATCH_SKU_THRESHOLD,
                LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD));
    }

    public boolean isLocalSearchEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_LOCAL_SEARCH, LhScheduleConstant.ENABLE_LOCAL_SEARCH) == 1;
    }

    public int getLocalSearchMachineThreshold() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.LOCAL_SEARCH_MACHINE_THRESHOLD,
                LhScheduleConstant.LOCAL_SEARCH_MACHINE_THRESHOLD));
    }

    public int getLocalSearchDepth() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.LOCAL_SEARCH_DEPTH,
                LhScheduleConstant.LOCAL_SEARCH_DEPTH));
    }

    public int getLocalSearchTimeBudgetMs() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.LOCAL_SEARCH_TIME_BUDGET_MS,
                LhScheduleConstant.LOCAL_SEARCH_TIME_BUDGET_MS));
    }

    public boolean isPriorityTraceLogEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_PRIORITY_TRACE_LOG,
                LhScheduleConstant.ENABLE_PRIORITY_TRACE_LOG) == 1;
    }

    /**
     * 全量SKU排序日志月计划起产日(beginDay)筛选阈值，仅输出月计划beginDay<=该值的SKU。
     *
     * @return 起产日阈值（日序号，缺失时取默认值）
     */
    public int getFullSkuSortLogBeginDayThreshold() {
        return getParamIntValue(LhScheduleParamConstant.FULL_SKU_SORT_LOG_BEGIN_DAY_THRESHOLD,
                LhScheduleConstant.DEFAULT_FULL_SKU_SORT_LOG_BEGIN_DAY);
    }

    public int getNewSpecShortageLookAheadDays() {
        return Math.max(1, getParamIntValue(LhScheduleParamConstant.NEW_SPEC_SHORTAGE_LOOK_AHEAD_DAYS,
                LhScheduleConstant.NEW_SPEC_SHORTAGE_LOOK_AHEAD_DAYS));
    }

    public int getNewSpecShortageAddMachineThreshold() {
        String value = resolvedParamMap.get(LhScheduleParamConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD);
        if (StringUtils.isEmpty(value)) {
            log.warn("新增排产/续作补偿欠产增机台阈值缺失, paramCode: {}, 使用默认值: {}",
                    LhScheduleParamConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD,
                    LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD);
            return LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD;
        }
        try {
            int threshold = Integer.parseInt(value.trim());
            if (threshold > 0) {
                return threshold;
            }
            log.warn("新增排产/续作补偿欠产增机台阈值配置异常, paramCode: {}, value: {}, 使用默认值: {}",
                    LhScheduleParamConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD, value,
                    LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD);
            return LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD;
        } catch (NumberFormatException e) {
            log.warn("新增排产/续作补偿欠产增机台阈值解析失败, paramCode: {}, value: {}, 使用默认值: {}",
                    LhScheduleParamConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD, value,
                    LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD);
            return LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD;
        }
    }

    /**
     * 获取SKU提前生产窗口外额外拉取天数。
     * <p>该值从排程窗口结束日起向后扩展候选范围，实际排程窗口仍保持T～T+2。</p>
     *
     * @return 窗口外额外拉取天数，范围1～31
     */
    public int getEarlyProductionDaysThreshold() {
        String rawValue =
                resolvedParamMap.get(LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD);
        if (StringUtils.isEmpty(rawValue)) {
            log.warn("SKU提前生产窗口外额外拉取天数缺失或为空，使用默认值, paramCode: {}, defaultValue: {}",
                    LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD,
                    LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD);
            return LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        final int threshold;
        try {
            threshold = Integer.parseInt(rawValue.trim());
        } catch (NumberFormatException exception) {
            log.warn("SKU提前生产窗口外额外拉取天数非法，使用默认值, paramCode: {}, rawValue: {}, defaultValue: {}",
                    LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD, rawValue,
                    LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD);
            return LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        if (threshold <= 0) {
            log.warn("SKU提前生产窗口外额外拉取天数小于等于0，使用默认值, paramCode: {}, rawValue: {}, defaultValue: {}",
                    LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD, rawValue,
                    LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD);
            return LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        if (threshold > LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD) {
            log.warn("SKU提前生产窗口外额外拉取天数超过允许上限，按上限使用, paramCode: {}, rawValue: {}, maxValue: {}",
                    LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD, rawValue,
                    LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD);
            return LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        return threshold;
    }

    /**
     * 获取收尾小余量允许欠产偏差值。
     *
     * <p>该参数用于 S4.4 续作和 S4.5 新增的收尾小余量场景，
     * 未配置、负数或非数字时按默认值处理。</p>
     *
     * @return 允许不排产的最大收尾余量
     */
    public int getContinuousEndingSurplusToleranceQty() {
        String value = resolvedParamMap.get(LhScheduleParamConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY);
        if (StringUtils.isEmpty(value)) {
            return LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY;
        }
        try {
            int toleranceQty = Integer.parseInt(value.trim());
            if (toleranceQty >= 0) {
                return toleranceQty;
            }
            log.warn("收尾小余量允许欠产偏差值配置异常, paramCode: {}, value: {}, 使用默认值: {}",
                    LhScheduleParamConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY, value,
                    LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY);
            return LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY;
        } catch (NumberFormatException e) {
            log.warn("收尾小余量允许欠产偏差值解析失败, paramCode: {}, value: {}, 使用默认值: {}",
                    LhScheduleParamConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY, value,
                    LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY);
            return LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY;
        }
    }

    /**
     * 获取本批次完全新增和直接换活字块所需的最小硫化余量。
     *
     * @return 非负条数，零允许任意余量通过本规则
     */
    public int getFormalNewMinSurplusQty() {
        return formalNewMinSurplusQty;
    }

    /**
     * 获取收尾小余量不忽略比例阈值。
     *
     * <p>参数按百分比整数解释，未配置、负数或非数字时使用默认100；大于100的配置保持原值，
     * 用于支持余量因有效欠产超过当月原始计划总量的场景。</p>
     *
     * @return 收尾小余量继续排产的最低比例阈值
     */
    public int getSmallEndingSurplusKeepRatioPercent() {
        return smallEndingSurplusKeepRatioPercent;
    }

    /**
     * 构造快照时解析非负整数门槛，负值及非法文本按参数默认值处理。
     *
     * @param paramCode 工厂参数编码
     * @param defaultValue 缺省阈值
     * @return 本批次生效的非负阈值
     */
    private int resolveNonNegativeThreshold(String paramCode, int defaultValue) {
        int value = this.getParamIntValue(paramCode, defaultValue);
        return value >= 0 ? value : defaultValue;
    }

    /**
     * 判断机台是否命中优先续作前缀。
     *
     * @param machineCode 硫化机台编码
     * @return true-优先保留；false-按原续作降模优先级排序
     */
    public boolean isPriorityContinuationMachine(String machineCode) {
        if (StringUtils.isEmpty(machineCode) || priorityContinuationMachinePrefixSet.isEmpty()) {
            return false;
        }
        return priorityContinuationMachinePrefixSet.stream().anyMatch(machineCode::startsWith);
    }

    /**
     * 获取优先续作硫化机台前缀快照。
     *
     * @return 不可变机台前缀集合
     */
    public Set<String> getPriorityContinuationMachinePrefixSet() {
        return priorityContinuationMachinePrefixSet;
    }

    /**
     * 判断是否允许收尾场景自动补量。
     * <p>该开关只控制主销/常规SKU收尾补满和共用胎胚SKU收尾错峰后延，</p>
     * <p>不影响普通排产、续作降模补满夜班、奇数余量修正和其他允许超量规则。</p>
     *
     * @return true-允许自动补量；false-不允许自动补量
     */
    public boolean isEndingAutoFillEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENDING_AUTO_FILL_ENABLED,
                LhScheduleConstant.ENDING_AUTO_FILL_ENABLED) == 1;
    }

    /**
     * 获取在机模具下机时前后计划校验天数。
     * <p>配置快照入口已完成1～3范围校验；直接构造配置对象的测试场景仍在此保留相同保护。</p>
     *
     * @return 前后校验自然日数量，范围1～3
     */
    public int getContinuousMouldOfflineCheckDays() {
        int days = getParamIntValue(LhScheduleParamConstant.CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS,
                LhScheduleConstant.CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS);
        if (days < LhScheduleConstant.MIN_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS
                || days > LhScheduleConstant.MAX_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS) {
            return LhScheduleConstant.CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS;
        }
        return days;
    }

    /**
     * 获取续作月计划降模停产保机的胎胚可供硫化时长豁免阈值。
     *
     * @return 阈值（小时）；小于0表示不启用豁免
     */
    public BigDecimal getContinuousStopHoldEmbryoAvailableHoursThreshold() {
        return getParamBigDecimalValue(
                LhScheduleParamConstant.CONTINUOUS_STOP_HOLD_EMBRYO_AVAILABLE_HOURS_THRESHOLD,
                LhScheduleConstant.CONTINUOUS_STOP_HOLD_EMBRYO_AVAILABLE_HOURS_THRESHOLD);
    }

    /**
     * 获取机台选SKU时从首检开始到胎胚可供时间的最大允许差值。
     *
     * @return 非负小时阈值，默认4小时
     */
    public BigDecimal getMachineSkuEmbryoMaxWaitHours() {
        return this.getParamBigDecimalValue(LhScheduleParamConstant.MACHINE_SKU_EMBRYO_MAX_WAIT_HOURS,
                LhScheduleConstant.MACHINE_SKU_EMBRYO_MAX_WAIT_HOURS);
    }

    /**
     * 判断本批次是否执行清洗计划与实际在机模具的一致性校验。
     *
     * @return 仅合法值1开启校验，缺省、空白或非法值均关闭
     */
    public boolean isCleaningOnlineMouldCheckEnabled() {
        String value = this.getParamValue(LhScheduleParamConstant.CLEANING_ONLINE_MOULD_CHECK_ENABLED,
                String.valueOf(LhScheduleConstant.CLEANING_ONLINE_MOULD_CHECK_ENABLED));
        return StringUtils.equals("1", StringUtils.trim(value));
    }

    /**
     * 获取本批次结构切换特殊排程总开关；只有合法0关闭，缺省按1开启。
     * @return 是否执行分班上机、扩机优先级及大换英寸P0规则
     */
    public boolean isStructureSwitchSchedulingEnabled() {
        String value = this.getParamValue(LhScheduleParamConstant.STRUCTURE_SWITCH_SCHEDULING_ENABLED,
                String.valueOf(LhScheduleConstant.STRUCTURE_SWITCH_SCHEDULING_ENABLED));
        return !StringUtils.equals("0", StringUtils.trim(value));
    }

    /**
     * 获取大换英寸首个批量生产班的延迟小时数。
     * @return 非负小时数，默认1小时
     */
    public int getLargeInchFirstBatchDelayHours() {
        return this.getParamIntValue(LhScheduleParamConstant.LARGE_INCH_FIRST_BATCH_DELAY_HOURS,
                LhScheduleConstant.LARGE_INCH_FIRST_BATCH_DELAY_HOURS);
    }

    /**
     * 获取奇数班产计划量加一班别配置。
     * <p>空值表示不启用；合法性由产能计算入口按 1/2/3 判断，非法值保持原班产口径。</p>
     *
     * @return 班别配置值
     */
    public String getOddShiftCapacityPlusShiftType() {
        return getParamValue(LhScheduleParamConstant.ODD_SHIFT_CAPACITY_PLUS_SHIFT_TYPE,
                LhScheduleConstant.ODD_SHIFT_CAPACITY_PLUS_SHIFT_TYPE);
    }

    /**
     * 获取日标准产量剩余班次配置。
     * <p>合法值：1-晚班，2-早班，3-中班；未配置或非法时默认中班。</p>
     *
     * @return 剩余班次配置值
     */
    public String getDailyStandardCapacityRemainShiftType() {
        int shiftType = getParamIntValue(LhScheduleParamConstant.DAILY_STANDARD_CAPACITY_REMAIN_SHIFT_TYPE,
                LhScheduleConstant.DAILY_STANDARD_CAPACITY_REMAIN_SHIFT_TYPE);
        if (shiftType == 1 || shiftType == 2 || shiftType == 3) {
            return String.valueOf(shiftType);
        }
        return String.valueOf(LhScheduleConstant.DAILY_STANDARD_CAPACITY_REMAIN_SHIFT_TYPE);
    }

    /**
     * 判断SKU结构是否配置为按日标准量排产。
     * <p>参数项在配置快照构造阶段已完成去除前后空格、过滤空项和去重；
     * 此处保留SKU结构名称原值进行大小写敏感的精确匹配，不对主数据做隐式修正。</p>
     *
     * @param structureName SKU结构名称
     * @return true-命中按日标准量排产结构清单；false-未命中或参数未配置
     */
    public boolean isDailyStandardCapacityStructureMatched(String structureName) {
        return StringUtils.isNotEmpty(structureName)
                && dailyStandardCapacityStructureSet.contains(structureName);
    }

    /**
     * 判断新增排产机台资源是否按实际可开产时间归属班次。
     * <p>实际可开产时间包含机台收尾、换模/换活字块、首检、胎胚门禁、设备计划和生产门禁；
     * 配置为0时只改变机台资源首次进入竞争的班次，正式排产仍执行完整时间轴校验。</p>
     *
     * @return true-按实际可开产时间归班；false-按机台收尾时间归班
     */
    public boolean isNewSpecMachineResourceUseActualAvailableTime() {
        int mode = getParamIntValue(
                LhScheduleParamConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_MODE,
                LhScheduleConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_MODE);
        return mode != LhScheduleConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_BY_ENDING_TIME;
    }

    /**
     * 判断新增排产是否启用换模均衡。
     *
     * @return true-启用；false-关闭
     */
    public boolean isChangeoverBalanceEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_CHANGEOVER_BALANCE,
                LhScheduleConstant.ENABLE_CHANGEOVER_BALANCE) == 1;
    }

    public int getContinuousShortageLookAheadDays() {
        return Math.max(0, getParamIntValue(LhScheduleParamConstant.CONTINUOUS_SHORTAGE_LOOK_AHEAD_DAYS,
                LhScheduleConstant.CONTINUOUS_SHORTAGE_LOOK_AHEAD_DAYS));
    }

    /**
     * 判断是否将本月历史欠产追加到当前排程窗口。
     *
     * @return true-追加；false-不追加
     */
    public boolean isCarryForwardQtyEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_CARRY_FORWARD_QTY,
                LhScheduleConstant.ENABLE_CARRY_FORWARD_QTY) == 1;
    }

    /**
     * 判断是否启用硫化示方历史保护。
     *
     * @return true-启用；false-关闭
     */
    public boolean isCureFormulaHistoryProtectEnabled() {
        return getParamIntValue(LhScheduleParamConstant.ENABLE_CURE_FORMULA_HISTORY_PROTECT,
                LhScheduleConstant.ENABLE_CURE_FORMULA_HISTORY_PROTECT) == 1;
    }

    /**
     * 获取计划性维修固定计划量（条）。
     * <p>该参数用于 05-计划性维修场景，在维修计划开始时间所在班次额外扣除的固定损失量。
     * 未配置或负数时按默认值 2 处理。</p>
     *
     * @return 计划性维修固定计划量
     */
    public int getPlannedRepairFixedQty() {
        int qty = getParamIntValue(LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY,
                LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY);
        return Math.max(0, qty);
    }

    /**
     * 获取Sku最大间隔天数
     * 20261031+ ZLT
     *
     * @return
     */
    public Integer getSkuMaxDiscontinueDays(){
        String value = resolvedParamMap.get(LhScheduleParamConstant.SKU_MAX_DISCONTINUE_DAYS);
        if (StringUtils.isEmpty(value)) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
    /**
     * 解析按日标准量排产结构清单。
     * <p>仅按英文逗号拆分参数值，逐项去除前后空格并过滤空字符串；
     * 使用集合去重后保存为不可变快照，避免续作、换活字块和新增排产重复解析参数。</p>
     *
     * @param structureListValue 结构清单参数原值
     * @return 不可变结构名称集合
     */
    private Set<String> parseDailyStandardCapacityStructureSet(String structureListValue) {
        return parseCommaSeparatedValueSet(structureListValue);
    }

    /**
     * 解析英文逗号分隔配置值。
     *
     * @param configValue 配置原值
     * @return 去空格、去空项、去重后的不可变集合
     */
    private Set<String> parseCommaSeparatedValueSet(String configValue) {
        if (StringUtils.isEmpty(configValue)) {
            return Collections.emptySet();
        }
        String[] configValueArray = StringUtils.split(configValue, ',');
        if (configValueArray == null || configValueArray.length == 0) {
            return Collections.emptySet();
        }
        Set<String> configValueSet = new LinkedHashSet<String>(configValueArray.length);
        for (String itemValue : configValueArray) {
            String trimmedItemValue = StringUtils.trim(itemValue);
            if (StringUtils.isNotEmpty(trimmedItemValue)) {
                configValueSet.add(trimmedItemValue);
            }
        }
        if (configValueSet.isEmpty()) {
            return Collections.emptySet();
        }
        return Collections.unmodifiableSet(configValueSet);
    }

    /**
     * 获取非等结果结构切换首班上限，直接构造快照时也保证正整数边界。
     *
     * @return 首班物理机台数上限，缺省或非法值为2
     */
    public int getStructureSwitchNoWaitFirstShiftMachineLimit() {
        int value = this.getParamIntValue(LhScheduleParamConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT,
                LhScheduleConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT);
        return value > 0 ? value : LhScheduleConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT;
    }
    /**
     * 读取“精度计划与维修计划1天只能1台”参数，默认是，仅显式零关闭。
     *
     * @return 是否禁止维修日安排精度
     */
    public boolean isPrecisionRepairDailyExclusive() {
        return !"0".equals(StringUtils.trim(getParamValue(LhScheduleParamConstant.PRECISION_REPAIR_DAILY_EXCLUSIVE, "1")));
    }
}
