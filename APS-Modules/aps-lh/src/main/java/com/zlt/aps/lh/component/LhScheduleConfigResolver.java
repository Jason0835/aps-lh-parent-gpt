package com.zlt.aps.lh.component;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.entity.LhParams;
import com.zlt.aps.lh.api.enums.DeleteFlagEnum;
import com.zlt.aps.lh.context.LhScheduleConfig;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.mapper.LhParamsMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 硫化排程配置解析器
 * <p>统一将 LhParams 与常量默认值解析为排程配置快照</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class LhScheduleConfigResolver {

    /**
     * 参数 Map 预估容量，减少扩容开销
     */
    private static final int DEFAULT_PARAM_CAPACITY = 64;

    @Resource
    private LhParamsMapper lhParamsMapper;

    /**
     * 解析并挂载排程配置
     *
     * @param context 排程上下文
     */
    public void resolveAndAttach(LhScheduleContext context) {
        Map<String, String> lhParamsMap = loadLhParams(context.getFactoryCode());
        context.setLhParamsMap(new HashMap<>(lhParamsMap));
        context.setScheduleConfig(buildConfig(lhParamsMap));
    }

    /**
     * 按工厂加载原始硫化参数
     *
     * @param factoryCode 工厂编码
     * @return 原始参数 Map
     */
    private Map<String, String> loadLhParams(String factoryCode) {
        Map<String, String> lhParamsMap = new HashMap<>(DEFAULT_PARAM_CAPACITY);
        List<LhParams> paramsList = lhParamsMapper.selectList(
                new LambdaQueryWrapper<LhParams>()
                        .eq(LhParams::getFactoryCode, factoryCode)
                        .eq(LhParams::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        if (paramsList != null) {
            for (LhParams param : paramsList) {
                // 这些参数区分缺行和显式空值，加载时保留空记录。
                if (StringUtils.isNotEmpty(param.getParamCode())
                        && (StringUtils.isNotEmpty(param.getParamValue())
                        || LhScheduleParamConstant.FIRST_SHIFT_PLAN_QTY_LIMIT.equals(param.getParamCode())
                        || LhScheduleParamConstant.LIGHTWEIGHT_LOGISTICS_CONFIG.equals(param.getParamCode())
                        || LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED.equals(param.getParamCode()))) {
                    lhParamsMap.put(param.getParamCode(), param.getParamValue());
                }
            }
        }
        log.info("硫化参数加载完成, 工厂: {}, 参数数量: {}", factoryCode, lhParamsMap.size());
        return lhParamsMap;
    }

    /**
     * 生成“已解析配置快照”
     * <p>每个参数都按“LhParams -> 常量默认值”落地为最终可用值</p>
     *
     * @param lhParamsMap 原始参数
     * @return 已解析配置
     */
    private LhScheduleConfig buildConfig(Map<String, String> lhParamsMap) {
        Map<String, String> resolvedParamMap = new HashMap<>(DEFAULT_PARAM_CAPACITY);

        // 只传递本批已加载值，不使用通用空值回退；其他参数继续沿用原解析规则。
        if (lhParamsMap.containsKey(LhScheduleParamConstant.FIRST_SHIFT_PLAN_QTY_LIMIT)) {
            resolvedParamMap.put(LhScheduleParamConstant.FIRST_SHIFT_PLAN_QTY_LIMIT,
                    lhParamsMap.get(LhScheduleParamConstant.FIRST_SHIFT_PLAN_QTY_LIMIT));
        }
        resolvedParamMap.put(LhScheduleParamConstant.LIGHTWEIGHT_LOGISTICS_CONFIG,
                lhParamsMap.getOrDefault(LhScheduleParamConstant.LIGHTWEIGHT_LOGISTICS_CONFIG,
                        LhScheduleConstant.LIGHTWEIGHT_LOGISTICS_CONFIG));

        if (lhParamsMap.containsKey(LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED)) {
            resolvedParamMap.put(LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED,
                    lhParamsMap.get(LhScheduleParamConstant.T_DAY_CHANGEOVER_PLAN_FIXED));
        }

        // 班次与时间窗口参数
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.NIGHT_START_HOUR, LhScheduleConstant.NIGHT_SHIFT_START_HOUR);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MORNING_START_HOUR, LhScheduleConstant.MORNING_SHIFT_START_HOUR);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.AFTERNOON_START_HOUR, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SHIFT_DURATION_HOURS, LhScheduleConstant.SHIFT_DURATION_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.NO_MOULD_CHANGE_START_HOUR,
                LhScheduleConstant.NO_MOULD_CHANGE_START_HOUR);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.NO_MOULD_CHANGE_END_HOUR,
                LhScheduleConstant.NO_MOULD_CHANGE_END_HOUR);

        // 本批次只读同一开关快照，独立下一班窗口也继承该值。
        this.putStructureSwitchSchedulingEnabled(resolvedParamMap, lhParamsMap);
        this.putPositiveIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT,
                LhScheduleConstant.STRUCTURE_SWITCH_NO_WAIT_FIRST_SHIFT_MACHINE_LIMIT);
        // 大换英寸延迟只作用于该次切换的首个批量生产班。
        this.putNonNegativeIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.LARGE_INCH_FIRST_BATCH_DELAY_HOURS,
                LhScheduleConstant.LARGE_INCH_FIRST_BATCH_DELAY_HOURS);

        // 换模与首检参数
        this.putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.AFTERNOON_FIRST_INSPECTION_LIMIT,
                LhScheduleConfig.UNLIMITED_AFTERNOON_FIRST_INSPECTION,
                LhScheduleConfig.UNLIMITED_AFTERNOON_FIRST_INSPECTION);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DAILY_MOULD_CHANGE_LIMIT,
                LhScheduleConstant.DEFAULT_DAILY_MOULD_CHANGE_LIMIT);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MORNING_MOULD_CHANGE_LIMIT,
                LhScheduleConstant.DEFAULT_MORNING_MOULD_CHANGE_LIMIT);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.AFTERNOON_MOULD_CHANGE_LIMIT,
                LhScheduleConstant.DEFAULT_AFTERNOON_MOULD_CHANGE_LIMIT);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MOULD_CHANGE_PREHEAT_HOURS,
                LhScheduleConstant.MOULD_CHANGE_PREHEAT_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MOULD_CHANGE_OTHER_HOURS,
                LhScheduleConstant.MOULD_CHANGE_OTHER_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MOULD_CHANGE_TOTAL_HOURS,
                LhScheduleConstant.MOULD_CHANGE_TOTAL_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.TYPE_BLOCK_CHANGE_TOTAL_HOURS,
                LhScheduleConstant.TYPE_BLOCK_CHANGE_TOTAL_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.FIRST_INSPECTION_HOURS,
                LhScheduleConstant.FIRST_INSPECTION_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.FIRST_TWO_FIRST_INSPECTION_QTY,
                LhScheduleConstant.FIRST_TWO_FIRST_INSPECTION_QTY, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAX_FIRST_INSPECTION_PER_SHIFT,
                LhScheduleConstant.MAX_FIRST_INSPECTION_PER_SHIFT);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.FIRST_INSPECTION_QTY,
                LhScheduleConstant.FIRST_INSPECTION_QTY, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CLASS_TOTAL_QTY_UP_LIMIT,
                LhScheduleConstant.CLASS_TOTAL_QTY_UP_LIMIT, 0);

        // 收尾判定参数
        this.putPositiveIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.SKU_ENDING_DEFERRED_EXPANSION_DAYS,
                LhScheduleConstant.DEFAULT_SKU_ENDING_DEFERRED_EXPANSION_DAYS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENDING_DETECT_DAYS, LhScheduleConstant.DEFAULT_ENDING_DAYS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.STRUCTURE_ENDING_DAYS,
                LhScheduleConstant.DEFAULT_STRUCTURE_ENDING_DAYS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENDING_TIME_TOLERANCE_MINUTES,
                LhScheduleConstant.DEFAULT_ENDING_TIME_TOLERANCE_MINUTES);

        // 清洗与保养参数
        this.putCleaningOnlineMouldCheckEnabled(resolvedParamMap, lhParamsMap);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_WARNING_DAYS,
                LhScheduleConstant.DRY_ICE_WARNING_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_ADVANCE_DAYS,
                LhScheduleConstant.DRY_ICE_ADVANCE_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_DURATION_HOURS, LhScheduleConstant.DRY_ICE_DURATION_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_DAILY_LIMIT,
                LhScheduleConstant.DRY_ICE_DAILY_LIMIT, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_MORNING_SHIFT_LIMIT,
                LhScheduleConstant.DRY_ICE_MORNING_SHIFT_LIMIT, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_AFTERNOON_SHIFT_LIMIT,
                LhScheduleConstant.DRY_ICE_AFTERNOON_SHIFT_LIMIT, 0);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_WORK_START_TIME,
                LhScheduleConstant.DRY_ICE_WORK_START_TIME);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DRY_ICE_WORK_END_TIME,
                LhScheduleConstant.DRY_ICE_WORK_END_TIME);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_DURATION_HOURS,
                LhScheduleConstant.SAND_BLAST_DURATION_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_FIRST_INSPECTION_HOURS,
                LhScheduleConstant.SAND_BLAST_FIRST_INSPECTION_HOURS, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_FIRST_INSPECTION_QTY,
                LhScheduleConstant.SAND_BLAST_FIRST_INSPECTION_QTY, 1);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_FIRST_START_TIME,
                LhScheduleConstant.SAND_BLAST_FIRST_START_TIME);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_SECOND_START_TIME,
                LhScheduleConstant.SAND_BLAST_SECOND_START_TIME);
        // 兼容读取总时长的消费者，但唯一计算依据是清洗、首检两个独立参数。
        resolvedParamMap.put(LhScheduleParamConstant.SAND_BLAST_WITH_INSPECTION_HOURS,
                String.valueOf(Integer.parseInt(resolvedParamMap.get(LhScheduleParamConstant.SAND_BLAST_DURATION_HOURS))
                        + Integer.parseInt(resolvedParamMap.get(LhScheduleParamConstant.SAND_BLAST_FIRST_INSPECTION_HOURS))));
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_DAILY_LIMIT,
                LhScheduleConstant.SAND_BLAST_DAILY_LIMIT, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_WARNING_DAYS,
                LhScheduleConstant.SAND_BLAST_WARNING_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_ADVANCE_DAYS,
                LhScheduleConstant.SAND_BLAST_ADVANCE_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_SKIP_SUNDAY_ENABLED,
                LhScheduleConstant.SAND_BLAST_SKIP_SUNDAY_ENABLED);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_SKIP_HOLIDAY_ENABLED,
                LhScheduleConstant.SAND_BLAST_SKIP_HOLIDAY_ENABLED);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_MAINTENANCE_DATES,
                LhScheduleConstant.SAND_BLAST_MAINTENANCE_DATES);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_ALLOW_ON_MAINTENANCE_DATE,
                LhScheduleConstant.SAND_BLAST_ALLOW_ON_MAINTENANCE_DATE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_ALLOW_SUNDAY_MANUAL_ENABLED,
                LhScheduleConstant.SAND_BLAST_ALLOW_SUNDAY_MANUAL_ENABLED);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SAND_BLAST_SUNDAY_MIN_ALTERNATE_PLAN_COUNT,
                LhScheduleConstant.SAND_BLAST_SUNDAY_MIN_ALTERNATE_PLAN_COUNT, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_DURATION_HOURS,
                LhScheduleConstant.MAINTENANCE_DURATION_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_START_HOUR,
                LhScheduleConstant.MAINTENANCE_START_HOUR);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_WARNING_DAYS,
                LhScheduleConstant.MAINTENANCE_WARNING_DAYS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_DAILY_LIMIT,
                LhScheduleConstant.MAINTENANCE_DAILY_LIMIT, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ALLOW_MAINTENANCE_ON_SUNDAY,
                LhScheduleConstant.ALLOW_MAINTENANCE_ON_SUNDAY);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_HOLIDAY_BLOCK_DAYS,
                LhScheduleConstant.MAINTENANCE_HOLIDAY_BLOCK_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_FORCE_CHECK_DAYS,
                LhScheduleConstant.MAINTENANCE_FORCE_CHECK_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ALLOW_MAINTENANCE_ON_INVENTORY_DAY,
                LhScheduleConstant.ALLOW_MAINTENANCE_ON_INVENTORY_DAY);
        putDoubleValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CAPSULE_PREHEAT_HOURS,
                LhScheduleConstant.CAPSULE_PREHEAT_HOURS.doubleValue());
        // 胶囊参数统一在配置快照入口校验，非法值回到业务默认值，禁止把负数静默修正成其他业务含义。
        putCapsuleReplacementParams(resolvedParamMap, lhParamsMap);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MAINTENANCE_OVERLAP_SWITCH_HOURS,
                LhScheduleConstant.MAINTENANCE_OVERLAP_SWITCH_HOURS);
        putPositiveIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.PRECISION_PRE_INSERT_MAX_QTY,
                LhScheduleConstant.PRECISION_PRE_INSERT_MAX_QTY);

        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.PRECISION_PLAN_FIXED_QTY,
                LhScheduleConstant.PRECISION_PLAN_FIXED_QTY, 0);

        // 精度计划与维修计划1天只能1台：默认是，沿用硫化参数统一加载机制。
        putStringValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.PRECISION_REPAIR_DAILY_EXCLUSIVE, "1");

        // 排程窗口与设备约束参数
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SCHEDULE_DAYS, LhScheduleConstant.SCHEDULE_DAYS, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_FULL_CAPACITY_SCHEDULING,
                LhScheduleConstant.ENABLE_FULL_CAPACITY_SCHEDULING);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_ENDING_BY_SURPLUS_IN_FULL_MODE,
                LhScheduleConstant.ENABLE_ENDING_BY_SURPLUS_IN_FULL_MODE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MACHINE_ONLINE_LOOKBACK_DAYS,
                LhScheduleConstant.MACHINE_ONLINE_LOOKBACK_DAYS, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MACHINE_STOP_TIMEOUT_HOURS,
                LhScheduleConstant.MACHINE_STOP_TIMEOUT_HOURS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_SPECIFY_MACHINE_RULE,
                LhScheduleConstant.ENABLE_SPECIFY_MACHINE_RULE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.MOULD_CLEANING_ADVANCE_DAYS,
                LhScheduleConstant.MOULD_CLEANING_ADVANCE_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CLEANING_SKIP_ENDING_DAY_THRESHOLD,
                LhScheduleConstant.CLEANING_SKIP_ENDING_DAY_THRESHOLD, 2);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY,
                LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_LOCAL_SEARCH,
                LhScheduleConstant.ENABLE_LOCAL_SEARCH);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.LOCAL_SEARCH_MACHINE_THRESHOLD,
                LhScheduleConstant.LOCAL_SEARCH_MACHINE_THRESHOLD, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.LOCAL_SEARCH_DEPTH,
                LhScheduleConstant.LOCAL_SEARCH_DEPTH, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.LOCAL_SEARCH_TIME_BUDGET_MS,
                LhScheduleConstant.LOCAL_SEARCH_TIME_BUDGET_MS, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_PRIORITY_TRACE_LOG,
                LhScheduleConstant.ENABLE_PRIORITY_TRACE_LOG);
        // 全量SKU排序日志月计划起产日筛选阈值，缺失时取默认值（默认不过滤）
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.FULL_SKU_SORT_LOG_BEGIN_DAY_THRESHOLD,
                LhScheduleConstant.DEFAULT_FULL_SKU_SORT_LOG_BEGIN_DAY);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.NEW_SPEC_SHORTAGE_LOOK_AHEAD_DAYS,
                LhScheduleConstant.NEW_SPEC_SHORTAGE_LOOK_AHEAD_DAYS, 1);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD,
                LhScheduleConstant.NEW_SPEC_SHORTAGE_ADD_MACHINE_THRESHOLD, 0);
        this.putNonNegativeIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.FORMAL_NEW_MIN_SURPLUS_QTY, LhScheduleConstant.FORMAL_NEW_MIN_SURPLUS_QTY);
        // 收尾小余量两个阈值必须进入同一批次配置快照，避免数据库配置只写入原始参数Map而未实际生效。
        putNonNegativeIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY,
                LhScheduleConstant.CONTINUOUS_ENDING_SURPLUS_TOLERANCE_QTY);
        putNonNegativeIntValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.SMALL_ENDING_SURPLUS_KEEP_RATIO_PERCENT,
                LhScheduleConstant.SMALL_ENDING_SURPLUS_KEEP_RATIO_PERCENT);
        putStringValue(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.PRIORITY_CONTINUATION_MACHINE_PREFIXES,
                LhScheduleConstant.PRIORITY_CONTINUATION_MACHINE_PREFIXES);
        putEarlyProductionDaysThreshold(resolvedParamMap, lhParamsMap);
        // 收尾自动补量只允许0/1，在配置快照入口统一校验，避免两条补量链各自解析。
        putEndingAutoFillEnabled(resolvedParamMap, lhParamsMap);
        // 续作停产保机前后观察天数只允许1～3，非法配置统一回退默认值2。
        putContinuousMouldOfflineCheckDays(resolvedParamMap, lhParamsMap);
        // 胎胚可供硫化时长阈值仅接受非负小数；异常值关闭豁免，保持原停产保机流程。
        this.putNonNegativeBigDecimalOrDisabled(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.CONTINUOUS_STOP_HOLD_EMBRYO_AVAILABLE_HOURS_THRESHOLD,
                LhScheduleConstant.CONTINUOUS_STOP_HOLD_EMBRYO_AVAILABLE_HOURS_THRESHOLD);
        // 选料等待阈值按非负小数小时进入批次快照，不复用停产保机的负数关闭语义。
        this.putMachineSkuEmbryoMaxWaitHours(resolvedParamMap, lhParamsMap);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ODD_SHIFT_CAPACITY_PLUS_SHIFT_TYPE,
                LhScheduleConstant.ODD_SHIFT_CAPACITY_PLUS_SHIFT_TYPE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DAILY_STANDARD_CAPACITY_REMAIN_SHIFT_TYPE,
                LhScheduleConstant.DAILY_STANDARD_CAPACITY_REMAIN_SHIFT_TYPE);
        // 结构清单按字符串原值进入配置快照，由配置对象统一完成逗号拆分、去空格和精确匹配。
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.DAILY_STANDARD_CAPACITY_STRUCTURE_LIST,
                LhScheduleConstant.DAILY_STANDARD_CAPACITY_STRUCTURE_LIST);
        // 机台资源归班口径只允许0/1，默认按包含换模、首检、胎胚和设备计划的实际可开产时间归班。
        putNewSpecMachineResourceShiftMode(resolvedParamMap, lhParamsMap);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_CHANGEOVER_BALANCE,
                LhScheduleConstant.ENABLE_CHANGEOVER_BALANCE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CONTINUOUS_SHORTAGE_LOOK_AHEAD_DAYS,
                LhScheduleConstant.CONTINUOUS_SHORTAGE_LOOK_AHEAD_DAYS, 0);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_CARRY_FORWARD_QTY,
                LhScheduleConstant.ENABLE_CARRY_FORWARD_QTY);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_CURE_FORMULA_HISTORY_PROTECT,
                LhScheduleConstant.ENABLE_CURE_FORMULA_HISTORY_PROTECT);

        // 开停产与试制策略参数
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_3_RATE,
                LhScheduleConstant.SHUTDOWN_DAY_MINUS_3_RATE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_2_RATE,
                LhScheduleConstant.SHUTDOWN_DAY_MINUS_2_RATE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SHUTDOWN_DAY_MINUS_1_RATE,
                LhScheduleConstant.SHUTDOWN_DAY_MINUS_1_RATE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.STARTUP_FIRST_DAY_RATE,
                LhScheduleConstant.STARTUP_FIRST_DAY_RATE);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.ENABLE_OPEN_STOP_PRODUCTION_CONTROL,
                LhScheduleConstant.ENABLE_OPEN_STOP_PRODUCTION_CONTROL);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CURING_OPEN_MOLD_TIME,
                LhScheduleConstant.CURING_OPEN_MOLD_TIME);
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.CURING_STOP_POT_TIME,
                LhScheduleConstant.CURING_STOP_POT_TIME);
        putDoubleValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.OPEN_PRODUCTION_SHORTAGE_THRESHOLD_RATE,
                LhScheduleConstant.OPEN_PRODUCTION_SHORTAGE_THRESHOLD_RATE.doubleValue());
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.OPEN_PRODUCTION_WINTER_TIRE_KEYWORDS,
                LhScheduleConstant.OPEN_PRODUCTION_WINTER_TIRE_KEYWORDS);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.TRIAL_DAILY_LIMIT, LhScheduleConstant.TRIAL_DAILY_LIMIT);
        // @deprecated 单控基准机台已废弃，机台已在 T_LH_MACHINE_INFO 表中直接拆分为 L/R 后缀编码
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SINGLE_CONTROL_MACHINE_CODES,
                LhScheduleConstant.SINGLE_CONTROL_MACHINE_CODES);
        putIntValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SMALL_BATCH_SKU_THRESHOLD,
                LhScheduleConstant.SMALL_BATCH_SKU_THRESHOLD, 1);
        // 试制量试参与新增排产开关只允许0/1，非法配置统一回到默认（新增排产不参与，续作不受影响）。
        putTrialMassTrialSchedulingEnabled(resolvedParamMap, lhParamsMap);
        //20261031+ ZLT 连续生产最大间隔天数
        putStringValue(resolvedParamMap, lhParamsMap, LhScheduleParamConstant.SKU_MAX_DISCONTINUE_DAYS, null);
        return new LhScheduleConfig(resolvedParamMap);
    }

    /**
     * 将清洗模具校验开关解析为本批次固定快照，缺省或非法值使用默认关闭。
     *
     * @param resolvedParamMap 已解析参数快照
     * @param lhParamsMap      当前工厂的原始硫化参数
     */
    private void putCleaningOnlineMouldCheckEnabled(Map<String, String> resolvedParamMap,
                                                    Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.CLEANING_ONLINE_MOULD_CHECK_ENABLED;
        String value = StringUtils.trim(lhParamsMap.get(paramCode));
        if (!StringUtils.equals("0", value) && !StringUtils.equals("1", value)) {
            if (StringUtils.isNotBlank(value)) {
                log.warn("清洗在机模具一致性校验开关非法，使用默认关闭, paramCode={}, value={}", paramCode, value);
            }
            value = String.valueOf(LhScheduleConstant.CLEANING_ONLINE_MOULD_CHECK_ENABLED);
        }
        resolvedParamMap.put(paramCode, value);
        log.info("清洗在机模具一致性校验开关快照, paramCode={}, enabled={}", paramCode, value);
    }

    /**
     * 按现有0/1开关口径解析结构切换总开关；缺省及非法值使用已明确的默认1。
     *
     * @param resolvedParamMap 已解析快照
     * @param lhParamsMap      工厂参数
     */
    private void putStructureSwitchSchedulingEnabled(Map<String, String> resolvedParamMap,
                                                     Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.STRUCTURE_SWITCH_SCHEDULING_ENABLED;
        String value = StringUtils.trim(lhParamsMap.get(paramCode));
        if (!StringUtils.equals("0", value) && !StringUtils.equals("1", value)) {
            log.warn("结构切换特殊排程开关未配置或非法，使用默认值, paramCode={}, value={}, defaultValue={}",
                    paramCode, value, LhScheduleConstant.STRUCTURE_SWITCH_SCHEDULING_ENABLED);
            value = String.valueOf(LhScheduleConstant.STRUCTURE_SWITCH_SCHEDULING_ENABLED);
        }
        resolvedParamMap.put(paramCode, value);
        log.info("结构切换特殊排程开关快照, paramCode={}, enabled={}", paramCode, value);
    }

    /**
     * 解析试制量试参与新增排产开关。
     * <p>只有0和1是合法值；未配置、空值或非法值均按默认0生效，即新增排产默认拦截试制量试；
     * 续作排产不受该参数影响，试制量试月计划始终完整进入排程源数据。</p>
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始硫化参数
     */
    private void putTrialMassTrialSchedulingEnabled(Map<String, String> resolvedParamMap,
                                                    Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.TRIAL_MASS_TRIAL_SCHEDULING_ENABLED;
        int defaultValue = LhScheduleConstant.TRIAL_MASS_TRIAL_SCHEDULING_ENABLED;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            log.warn("试制量试参与新增排产开关未配置或为空，使用默认值, paramCode={}, defaultValue={}",
                    paramCode, defaultValue);
            resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
            return;
        }
        String trimmedValue = value.trim();
        if (StringUtils.equals("0", trimmedValue) || StringUtils.equals("1", trimmedValue)) {
            resolvedParamMap.put(paramCode, trimmedValue);
            return;
        }
        log.warn("试制量试参与新增排产开关配置非法，使用默认值, paramCode={}, value={}, defaultValue={}",
                paramCode, value, defaultValue);
        resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
    }

    /**
     * 解析并写入整型参数
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     默认值
     */
    private void putIntValue(Map<String, String> resolvedParamMap, Map<String, String> lhParamsMap, String paramCode, int defaultValue) {
        putIntValue(resolvedParamMap, lhParamsMap, paramCode, defaultValue, null);
    }

    /**
     * 解析并写入整型参数（可选最小值保护）
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     默认值
     * @param minValue         最小值（null 表示不限制）
     */
    private void putIntValue(Map<String, String> resolvedParamMap, Map<String, String> lhParamsMap,
                             String paramCode, int defaultValue, Integer minValue) {
        int resolvedValue = defaultValue;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isNotEmpty(value)) {
            try {
                resolvedValue = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                log.warn("硫化参数解析失败, paramCode={}, value={}, 使用默认值: {}", paramCode, value, defaultValue);
                resolvedValue = defaultValue;
            }
        }
        if (minValue != null && resolvedValue < minValue) {
            resolvedValue = minValue;
        }
        resolvedParamMap.put(paramCode, String.valueOf(resolvedValue));
    }

    /**
     * 解析必须大于零的整数参数，非法值统一回到业务默认值。
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     业务默认值
     */
    private void putPositiveIntValue(Map<String, String> resolvedParamMap,
                                     Map<String, String> lhParamsMap,
                                     String paramCode,
                                     int defaultValue) {
        String value = lhParamsMap.get(paramCode);
        int resolvedValue = defaultValue;
        if (StringUtils.isNotEmpty(value)) {
            try {
                int parsedValue = Integer.parseInt(value.trim());
                if (parsedValue > 0) {
                    resolvedValue = parsedValue;
                } else {
                    log.warn("硫化正整数参数配置越界，使用默认值, paramCode={}, value={}, defaultValue={}",
                            paramCode, value, defaultValue);
                }
            } catch (NumberFormatException e) {
                log.warn("硫化正整数参数解析失败，使用默认值, paramCode={}, value={}, defaultValue={}",
                        paramCode, value, defaultValue);
            }
        }
        resolvedParamMap.put(paramCode, String.valueOf(resolvedValue));
    }

    /**
     * 解析非负整数参数，空值、非数字或负数统一使用业务默认值。
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     业务默认值
     */
    private void putNonNegativeIntValue(Map<String, String> resolvedParamMap,
                                        Map<String, String> lhParamsMap,
                                        String paramCode,
                                        int defaultValue) {
        String value = lhParamsMap.get(paramCode);
        int resolvedValue = defaultValue;
        if (StringUtils.isNotEmpty(value)) {
            try {
                int parsedValue = Integer.parseInt(value.trim());
                if (parsedValue >= 0) {
                    resolvedValue = parsedValue;
                } else {
                    log.warn("硫化非负整数参数配置越界，使用默认值, paramCode={}, value={}, defaultValue={}",
                            paramCode, value, defaultValue);
                }
            } catch (NumberFormatException e) {
                log.warn("硫化非负整数参数解析失败，使用默认值, paramCode={}, value={}, defaultValue={}",
                        paramCode, value, defaultValue);
            }
        }
        resolvedParamMap.put(paramCode, String.valueOf(resolvedValue));
    }

    /**
     * 解析换胶囊参数。
     *
     * <p>使用次数上限和换胶囊时长必须大于0，班次满产扣减量必须大于等于0。空值、非数字或
     * 越界值均使用常量默认值，避免上限被修正为1、时长被修正为0或扣减量被修正为0后改变业务语义。</p>
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     */
    private void putCapsuleReplacementParams(Map<String, String> resolvedParamMap,
                                             Map<String, String> lhParamsMap) {
        putCapsuleReplacementParam(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.CAPSULE_FORCE_DOWN_COUNT,
                LhScheduleConstant.CAPSULE_FORCE_DOWN_COUNT, false);
        putCapsuleReplacementParam(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.CAPSULE_CHANGE_LOSS_QTY,
                LhScheduleConstant.CAPSULE_CHANGE_LOSS_QTY, true);
        putCapsuleReplacementParam(resolvedParamMap, lhParamsMap,
                LhScheduleParamConstant.CAPSULE_REPLACEMENT_DURATION_HOURS,
                LhScheduleConstant.CAPSULE_REPLACEMENT_DURATION_HOURS, false);
    }

    /**
     * 解析单个换胶囊整数参数。
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     默认值
     * @param allowZero        是否允许配置为0
     */
    private void putCapsuleReplacementParam(Map<String, String> resolvedParamMap,
                                            Map<String, String> lhParamsMap,
                                            String paramCode,
                                            int defaultValue,
                                            boolean allowZero) {
        String value = lhParamsMap.get(paramCode);
        int resolvedValue = defaultValue;
        if (StringUtils.isNotEmpty(value)) {
            try {
                int parsedValue = Integer.parseInt(value.trim());
                if (parsedValue > 0 || allowZero && parsedValue == 0) {
                    resolvedValue = parsedValue;
                } else {
                    log.warn("换胶囊参数配置越界，使用默认值, paramCode={}, value={}, defaultValue={}",
                            paramCode, value, defaultValue);
                }
            } catch (NumberFormatException e) {
                log.warn("换胶囊参数解析失败，使用默认值, paramCode={}, value={}, defaultValue={}",
                        paramCode, value, defaultValue);
            }
        }
        resolvedParamMap.put(paramCode, String.valueOf(resolvedValue));
    }

    /**
     * 解析SKU提前生产窗口外额外拉取天数。
     * <p>从排程窗口结束日最多允许额外向后拉取31个自然日，非法、缺失或小于等于0时
     * 统一回退默认值2。</p>
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     */
    private void putEarlyProductionDaysThreshold(Map<String, String> resolvedParamMap, Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.EARLY_PRODUCTION_DAYS_THRESHOLD;
        int defaultValue = LhScheduleConstant.DEFAULT_EARLY_PRODUCTION_DAYS_THRESHOLD;
        int resolvedValue = defaultValue;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            log.warn("SKU提前生产窗口外额外拉取天数未配置或为空，使用默认值, paramCode={}, defaultValue={}",
                    paramCode, defaultValue);
        } else {
            try {
                resolvedValue = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                log.warn("硫化参数解析失败, paramCode={}, value={}, 使用默认值: {}", paramCode, value, defaultValue);
                resolvedValue = defaultValue;
            }
        }
        if (resolvedValue <= 0) {
            log.warn("SKU提前生产窗口外额外拉取天数配置无效，使用默认值, paramCode={}, value={}, defaultValue={}",
                    paramCode, value, defaultValue);
            resolvedValue = defaultValue;
        }
        if (resolvedValue > LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD) {
            log.warn("SKU提前生产窗口外额外拉取天数超过最大上限，按31天生效, paramCode={}, value={}, maxValue={}",
                    paramCode, value, LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD);
            resolvedValue = LhScheduleConstant.MAX_EARLY_PRODUCTION_DAYS_THRESHOLD;
        }
        resolvedParamMap.put(paramCode, String.valueOf(resolvedValue));
    }

    /**
     * 解析收尾自动补量开关。
     * <p>只有0和1是合法值；未配置、空值或非法值均按默认1生效，保持现有排程行为兼容。</p>
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     */
    private void putEndingAutoFillEnabled(Map<String, String> resolvedParamMap,
                                          Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.ENDING_AUTO_FILL_ENABLED;
        int defaultValue = LhScheduleConstant.ENDING_AUTO_FILL_ENABLED;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            log.warn("收尾自动补量开关未配置或为空，使用默认值, paramCode={}, defaultValue={}",
                    paramCode, defaultValue);
            resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
            return;
        }
        String trimmedValue = value.trim();
        if (StringUtils.equals(String.valueOf(
                LhScheduleConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_BY_ENDING_TIME), trimmedValue)
                || StringUtils.equals(String.valueOf(
                        LhScheduleConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_BY_ACTUAL_AVAILABLE_TIME),
                trimmedValue)) {
            resolvedParamMap.put(paramCode, trimmedValue);
            return;
        }
        log.warn("收尾自动补量开关配置非法，使用默认值, paramCode={}, value={}, defaultValue={}",
                paramCode, value, defaultValue);
        resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
    }

    /**
     * 解析新增排产机台资源归属班次口径。
     * <p>1表示使用候选SKU完整时间轴计算出的实际可开产时间；0表示仅使用机台收尾时间。
     * 未配置、空值或非法值均回落默认1，避免配置异常把资源提前归入错误班次。</p>
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始硫化参数
     */
    private void putNewSpecMachineResourceShiftMode(
            Map<String, String> resolvedParamMap,
            Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_MODE;
        int defaultValue = LhScheduleConstant.NEW_SPEC_MACHINE_RESOURCE_SHIFT_MODE;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            log.warn("新增排产机台资源归属班次口径未配置或为空，使用默认值, paramCode={}, defaultValue={}",
                    paramCode, defaultValue);
            resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
            return;
        }
        String trimmedValue = value.trim();
        if (StringUtils.equals("0", trimmedValue) || StringUtils.equals("1", trimmedValue)) {
            resolvedParamMap.put(paramCode, trimmedValue);
            return;
        }
        log.warn("新增排产机台资源归属班次口径配置非法，使用默认值, paramCode={}, value={}, defaultValue={}",
                paramCode, value, defaultValue);
        resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
    }

    /**
     * 解析在机模具下机时前后计划校验天数。
     * <p>业务允许范围为1～3天，空值、非数字和越界值均使用默认值2，避免无效配置扩大月计划读取范围。</p>
     *
     * @param resolvedParamMap 解析后的参数快照
     * @param lhParamsMap      原始硫化参数
     */
    private void putContinuousMouldOfflineCheckDays(Map<String, String> resolvedParamMap,
                                                    Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS;
        int defaultValue = LhScheduleConstant.CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            log.warn("在机模具下机校验天数未配置或为空, paramCode={}, 使用默认值: {}",
                    paramCode, defaultValue);
            resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
            return;
        }
        try {
            int days = Integer.parseInt(value.trim());
            if (days >= LhScheduleConstant.MIN_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS
                    && days <= LhScheduleConstant.MAX_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS) {
                resolvedParamMap.put(paramCode, String.valueOf(days));
                return;
            }
            log.warn("在机模具下机校验天数配置越界, paramCode={}, value={}, 合法范围={}～{}, 使用默认值: {}",
                    paramCode, value, LhScheduleConstant.MIN_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS,
                    LhScheduleConstant.MAX_CONTINUOUS_MOULD_OFFLINE_CHECK_DAYS, defaultValue);
        } catch (NumberFormatException e) {
            log.warn("在机模具下机校验天数解析失败, paramCode={}, value={}, 使用默认值: {}",
                    paramCode, value, defaultValue);
        }
        resolvedParamMap.put(paramCode, String.valueOf(defaultValue));
    }

    /**
     * 解析非负高精度阈值；未配置、非数字或负数均关闭对应功能。
     *
     * @param resolvedParamMap 解析后的参数快照
     * @param lhParamsMap      原始硫化参数
     * @param paramCode        参数编码
     * @param disabledValue    关闭功能的默认值
     */
    private void putNonNegativeBigDecimalOrDisabled(Map<String, String> resolvedParamMap,
                                                    Map<String, String> lhParamsMap,
                                                    String paramCode,
                                                    BigDecimal disabledValue) {
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isEmpty(value)) {
            resolvedParamMap.put(paramCode, disabledValue.toPlainString());
            return;
        }
        try {
            BigDecimal parsedValue = new BigDecimal(value.trim());
            if (parsedValue.signum() >= 0) {
                resolvedParamMap.put(paramCode, parsedValue.stripTrailingZeros().toPlainString());
                return;
            }
        } catch (NumberFormatException exception) {
            log.warn("硫化参数解析失败，关闭胎胚可供硫化时长豁免, paramCode={}, value={}", paramCode, value);
            resolvedParamMap.put(paramCode, disabledValue.toPlainString());
            return;
        }
        log.warn("硫化参数必须为非负数，关闭胎胚可供硫化时长豁免, paramCode={}, value={}", paramCode, value);
        resolvedParamMap.put(paramCode, disabledValue.toPlainString());
    }

    /**
     * 解析机台选SKU胎胚等待阈值，缺省或非法配置沿用业务默认4小时。
     *
     * @param resolvedParamMap 已解析参数快照
     * @param lhParamsMap      工厂原始参数
     */
    private void putMachineSkuEmbryoMaxWaitHours(Map<String, String> resolvedParamMap,
                                                 Map<String, String> lhParamsMap) {
        String paramCode = LhScheduleParamConstant.MACHINE_SKU_EMBRYO_MAX_WAIT_HOURS;
        String value = lhParamsMap.get(paramCode);
        BigDecimal hours = LhScheduleConstant.MACHINE_SKU_EMBRYO_MAX_WAIT_HOURS;
        if (StringUtils.isNotEmpty(value)) {
            try {
                BigDecimal configuredHours = new BigDecimal(value.trim());
                if (configuredHours.signum() >= 0) {
                    hours = configuredHours;
                } else {
                    log.warn("机台选SKU胎胚等待阈值不能为负数，使用默认值, paramCode={}, value={}, defaultHours={}",
                            paramCode, value, hours);
                }
            } catch (NumberFormatException exception) {
                log.warn("机台选SKU胎胚等待阈值解析失败，使用默认值, paramCode={}, value={}, defaultHours={}",
                        paramCode, value, hours);
            }
        }
        resolvedParamMap.put(paramCode, hours.stripTrailingZeros().toPlainString());
    }

    /**
     * 解析并写入浮点参数
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     默认值
     */
    private void putDoubleValue(Map<String, String> resolvedParamMap, Map<String, String> lhParamsMap,
                                String paramCode, double defaultValue) {
        double resolvedValue = defaultValue;
        String value = lhParamsMap.get(paramCode);
        if (StringUtils.isNotEmpty(value)) {
            try {
                resolvedValue = Double.parseDouble(value.trim());
            } catch (NumberFormatException e) {
                log.warn("硫化参数解析失败, paramCode={}, value={}, 使用默认值: {}", paramCode, value, defaultValue);
                resolvedValue = defaultValue;
            }
        }
        resolvedParamMap.put(paramCode, BigDecimal.valueOf(resolvedValue).stripTrailingZeros().toPlainString());
    }

    /**
     * 解析并写入字符串参数。
     *
     * @param resolvedParamMap 解析后参数
     * @param lhParamsMap      原始参数
     * @param paramCode        参数编码
     * @param defaultValue     默认值
     */
    private void putStringValue(Map<String, String> resolvedParamMap, Map<String, String> lhParamsMap,
                                String paramCode, String defaultValue) {
        String value = lhParamsMap.get(paramCode);
        resolvedParamMap.put(paramCode, StringUtils.isNotEmpty(value) ? value.trim() : defaultValue);
    }
}
