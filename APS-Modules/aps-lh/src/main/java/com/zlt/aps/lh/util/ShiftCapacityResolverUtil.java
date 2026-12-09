package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.CapsuleReplacementTimeWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.CleaningTypeEnum;
import com.zlt.aps.lh.api.enums.MachineStopTypeEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.api.enums.ShiftEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.FirstInspectionShiftAllocation;
import com.zlt.aps.lh.service.impl.LhTemporaryFaultService;
import com.zlt.aps.lh.service.impl.LhPlannedRepairResolver;
import com.zlt.aps.lh.service.impl.LhRepairOverlapResolver;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuLhCapacity;
import lombok.Value;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 班次产能解析工具。
 * <p>统一处理机台模台数、整班/残班产能折算、停机清洗扣减，以及完工时间顺延等时间口径。</p>
 * <p>本类的核心职责是把“时间窗”换算成“可排量”或“完工时刻”，避免各策略类重复实现秒级计算。</p>
 *
 * @author APS
 */
public final class ShiftCapacityResolverUtil {

    /** 默认模台数。主数据缺失时按单模处理，避免直接算出 0 导致整条结果不可排。 */
    private static final int DEFAULT_MOULD_QTY = 1;
    /** 每分钟秒数 */
    private static final int SECONDS_PER_MINUTE = 60;
    /** 每小时秒数 */
    private static final int SECONDS_PER_HOUR = 3600;
    /** 单控拆分机台固定按左右两侧拆分班产 */
    private static final int SINGLE_CONTROL_SPLIT_SIDE_COUNT = 2;
    /** 晚班 +1 配置值 */
    private static final int NIGHT_PLUS_SHIFT_TYPE = 1;
    /** 早班 +1 配置值 */
    private static final int MORNING_PLUS_SHIFT_TYPE = 2;
    /** 中班 +1 配置值 */
    private static final int AFTERNOON_PLUS_SHIFT_TYPE = 3;
    /** 容量计算专用的换胶囊窗口类型；该窗口不参与精度保养摘要、额度或计划回填。 */
    private static final String CAPSULE_REPLACEMENT_CAPACITY_WINDOW_TYPE = "09_CAPSULE_REPLACEMENT";

    private ShiftCapacityResolverUtil() {
    }

    /**
     * 解析机台模台数。
     *
     * @param machine 机台
     * @return 模台数，缺失时返回默认值 1
     */
    public static int resolveMachineMouldQty(MachineScheduleDTO machine) {
        if (Objects.isNull(machine)) {
            return DEFAULT_MOULD_QTY;
        }
        return resolveMachineMouldQty(machine.getMaxMoldNum());
    }

    /**
     * 解析机台模台数。
     *
     * @param maxMoldNum 机台最大模台数
     * @return 模台数，缺失时返回默认值 1
     */
    public static int resolveMachineMouldQty(int maxMoldNum) {
        return maxMoldNum > 0 ? maxMoldNum : DEFAULT_MOULD_QTY;
    }

    /**
     * 解析运行态机台班产。
     * <p>单控基准机台会在运行态拆成左右两台单模机台，SKU主数据班产仍是整机口径，
     * 因此拆分侧别后需要按左右两侧均分，并向下取整。</p>
     *
     * @param context 排程上下文
     * @param machine 运行态机台
     * @param shiftCapacity 班产
     * @return 运行态可用班产
     */
    public static int resolveRuntimeShiftCapacity(LhScheduleContext context,
                                                  MachineScheduleDTO machine,
                                                  int shiftCapacity) {
        if (shiftCapacity <= 0
                || Objects.isNull(context)
                || Objects.isNull(machine)
                || StringUtils.isEmpty(machine.getMachineCode())
                || !LhSingleControlMachineUtil.isSingleMouldMachine(machine.getMachineCode())) {
            return shiftCapacity;
        }
        return shiftCapacity / SINGLE_CONTROL_SPLIT_SIDE_COUNT;
    }

    /**
     * 解析奇数班产修正后的当前班次计划量。
     * <p>仅新增、续作、换活字块显式传入排程类型时启用；参数未配置、非法、班产为偶数时保持原值。</p>
     *
     * @param baseCapacity 原始班产
     * @param shift 当前班次
     * @param configPlusShiftType 配置的加一班别，1-晚班，2-早班，3-中班
     * @param scheduleType 排程类型
     * @return 当前班次实际计划量
     */
    public static int resolveActualShiftPlanQty(int baseCapacity,
                                                LhShiftConfigVO shift,
                                                String configPlusShiftType,
                                                String scheduleType) {
        if (!isOddShiftCapacityAdjustEnabled(baseCapacity, shift, configPlusShiftType, scheduleType)) {
            return baseCapacity;
        }
        int plusShiftType = Integer.parseInt(configPlusShiftType.trim());
        Integer currentShiftType = resolveShiftTypeValue(shift.resolveShiftTypeEnum());
        if (Objects.isNull(currentShiftType)) {
            return baseCapacity;
        }
        return currentShiftType == plusShiftType ? baseCapacity + 1 : baseCapacity - 1;
    }

    /**
     * 按班次列表汇总修正后的单机窗口理论产能。
     *
     * @param shifts 班次列表
     * @param baseCapacity 原始班产
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @return 理论产能合计
     */
    public static int sumActualShiftPlanQty(List<LhShiftConfigVO> shifts,
                                            int baseCapacity,
                                            String configPlusShiftType,
                                            String scheduleType) {
        if (CollectionUtils.isEmpty(shifts)) {
            return 0;
        }
        int totalQty = 0;
        for (LhShiftConfigVO shift : shifts) {
            totalQty += Math.max(0, resolveActualShiftPlanQty(
                    baseCapacity, shift, configPlusShiftType, scheduleType));
        }
        return Math.max(0, totalQty);
    }

    /**
     * 按业务日汇总修正后的单机理论产能。
     *
     * @param shifts 班次列表
     * @param baseCapacity 原始班产
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @return key=业务日，value=当日理论产能
     */
    public static Map<LocalDate, Integer> sumActualShiftPlanQtyByWorkDate(List<LhShiftConfigVO> shifts,
                                                                          int baseCapacity,
                                                                          String configPlusShiftType,
                                                                          String scheduleType) {
        Map<LocalDate, Integer> capacityMap = new LinkedHashMap<LocalDate, Integer>(
                CollectionUtils.isEmpty(shifts) ? 0 : shifts.size());
        if (CollectionUtils.isEmpty(shifts)) {
            return capacityMap;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || Objects.isNull(shift.getWorkDate())) {
                continue;
            }
            LocalDate workDate = shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
            int shiftPlanQty = resolveActualShiftPlanQty(
                    baseCapacity, shift, configPlusShiftType, scheduleType);
            capacityMap.merge(workDate, Math.max(0, shiftPlanQty), Integer::sum);
        }
        return capacityMap;
    }

    /**
     * 按日标准产量修正当前班次计划量。
     * <p>仅普通机台的新增、续作、换活字块流程启用；单控机台保持原计划量不变。</p>
     *
     * @param dailyStandardQty SKU日标准产量
     * @param classCapacity 原始班产
     * @param currentShiftPlanQty 当前班次原计划量
     * @param currentShift 当前班次
     * @param remainShiftType 剩余班次配置，1-晚班，2-早班，3-中班
     * @param sameDayShiftPlanQtyMap 同一业务日班次计划量，key=班次序号，value=计划量
     * @param singleControlMachine 是否单控机台
     * @param scheduleType 排程类型
     * @return 修正后的当前班次计划量
     */
    public static int calculateShiftPlanQtyByDailyStandard(int dailyStandardQty,
                                                           int classCapacity,
                                                           int currentShiftPlanQty,
                                                           LhShiftConfigVO currentShift,
                                                           String remainShiftType,
                                                           Map<Integer, Integer> sameDayShiftPlanQtyMap,
                                                           boolean singleControlMachine,
                                                           String scheduleType) {
        return calculateShiftPlanQtyByDailyStandard(
                dailyStandardQty, classCapacity, classCapacity, currentShiftPlanQty, currentShift,
                remainShiftType, sameDayShiftPlanQtyMap, singleControlMachine, scheduleType);
    }

    /**
     * 按日标准产量修正当前班次计划量，并使用独立的剩余班次理论上限约束公式结果。
     * <p>日标准产量仍只取 {@link MdmSkuLhCapacity#getStandardCapacity()}；当日标准量高于
     * {@code 班产 × 3} 时，剩余班次可在 APS 日产折算的单班理论上限内补足差额，
     * 非剩余班次和班产落库字段继续保持原班产语义。</p>
     *
     * @param dailyStandardQty SKU日标准产量
     * @param classCapacity 原始班产
     * @param remainShiftCapacityUpperLimit 剩余班次理论上限
     * @param currentShiftPlanQty 当前班次原计划量
     * @param currentShift 当前班次
     * @param remainShiftType 剩余班次配置，1-晚班，2-早班，3-中班
     * @param sameDayShiftPlanQtyMap 同一业务日班次计划量，key=班次序号，value=计划量
     * @param singleControlMachine 是否单控机台
     * @param scheduleType 排程类型
     * @return 修正后的当前班次计划量
     */
    public static int calculateShiftPlanQtyByDailyStandard(int dailyStandardQty,
                                                           int classCapacity,
                                                           int remainShiftCapacityUpperLimit,
                                                           int currentShiftPlanQty,
                                                           LhShiftConfigVO currentShift,
                                                           String remainShiftType,
                                                           Map<Integer, Integer> sameDayShiftPlanQtyMap,
                                                           boolean singleControlMachine,
                                                           String scheduleType) {
        if (singleControlMachine || !isSupportedScheduleType(scheduleType)) {
            return currentShiftPlanQty;
        }
        if (classCapacity <= 0 || currentShiftPlanQty <= 0 || Objects.isNull(currentShift)
                || !isValidPlusShiftType(remainShiftType)) {
            return Math.max(0, Math.min(currentShiftPlanQty, classCapacity));
        }
        int currentPlanQty = Math.min(currentShiftPlanQty, classCapacity);
        Integer currentShiftType = resolveShiftTypeValue(currentShift.resolveShiftTypeEnum());
        if (Objects.isNull(currentShiftType) || currentShiftType != Integer.parseInt(remainShiftType.trim())) {
            return currentPlanQty;
        }
        if (dailyStandardQty <= 0) {
            return currentPlanQty;
        }
        boolean continuousSchedule = StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), scheduleType);
        int otherShiftPlanQty = sumOtherShiftPlanQty(
                currentShift, sameDayShiftPlanQtyMap, classCapacity, continuousSchedule);
        if (!continuousSchedule
                && !isOtherShiftPlanQtyFull(currentShift, sameDayShiftPlanQtyMap, classCapacity)) {
            return currentPlanQty;
        }
        int remainderQty = dailyStandardQty - otherShiftPlanQty;
        if (remainderQty <= 0) {
            /*
             * 日标准产量只修正剩余班次的计划量，不作为已上机 SKU 是否可继续生产的硬阻断。
             * 当其他班次计划量已经覆盖或超过日标准量时，当前班次仍有物理产能，不能被裁成 0 后形成中间空班。
             */
            return currentPlanQty;
        }
        int formulaUpperLimit = Math.max(classCapacity, remainShiftCapacityUpperLimit);
        if (remainderQty > formulaUpperLimit) {
            return currentPlanQty;
        }
        if (remainderQty > classCapacity) {
            // 日标准量高于“班产×3”时，仅剩余班次可在独立理论上限内补足差额。
            return remainderQty;
        }
        if (continuousSchedule) {
            // 续作剩余班次按日标准产量公式取值，既允许向下回裁，也允许补足原结果中的残班。
            return remainderQty;
        }
        return Math.min(remainderQty, currentPlanQty);
    }

    /**
     * 按日标准产量批量修正同一窗口内的班次计划量。
     *
     * @param shifts 班次列表
     * @param rawShiftPlanQtyMap 原班次计划量，key=班次序号
     * @param dailyStandardQty SKU日标准产量
     * @param classCapacity 原始班产
     * @param remainShiftType 剩余班次配置
     * @param singleControlMachine 是否单控机台
     * @param scheduleType 排程类型
     * @return 修正后的班次计划量
     */
    public static Map<Integer, Integer> adjustShiftPlanQtyMapByDailyStandard(List<LhShiftConfigVO> shifts,
                                                                             Map<Integer, Integer> rawShiftPlanQtyMap,
                                                                             int dailyStandardQty,
                                                                             int classCapacity,
                                                                             String remainShiftType,
                                                                             boolean singleControlMachine,
                                                                             String scheduleType) {
        return adjustShiftPlanQtyMapByDailyStandard(
                shifts, rawShiftPlanQtyMap, dailyStandardQty, classCapacity, classCapacity,
                remainShiftType, singleControlMachine, scheduleType);
    }

    /**
     * 按日标准产量批量修正同一窗口内的班次计划量，并独立约束剩余班次理论上限。
     *
     * @param shifts 班次列表
     * @param rawShiftPlanQtyMap 原班次计划量，key=班次序号
     * @param dailyStandardQty SKU日标准产量
     * @param classCapacity 原始班产
     * @param remainShiftCapacityUpperLimit 剩余班次理论上限
     * @param remainShiftType 剩余班次配置
     * @param singleControlMachine 是否单控机台
     * @param scheduleType 排程类型
     * @return 修正后的班次计划量
     */
    public static Map<Integer, Integer> adjustShiftPlanQtyMapByDailyStandard(List<LhShiftConfigVO> shifts,
                                                                             Map<Integer, Integer> rawShiftPlanQtyMap,
                                                                             int dailyStandardQty,
                                                                             int classCapacity,
                                                                             int remainShiftCapacityUpperLimit,
                                                                             String remainShiftType,
                                                                             boolean singleControlMachine,
                                                                             String scheduleType) {
        return adjustShiftPlanQtyMapByDailyStandard(
                shifts, rawShiftPlanQtyMap, null, dailyStandardQty, classCapacity,
                remainShiftCapacityUpperLimit, remainShiftType, singleControlMachine, scheduleType);
    }

    /**
     * 按日标准产量批量修正班次计划量，并使用独立的剩余班次可排产能图。
     * <p>最终结果收敛时，原结果量可能只是目标残量而不是物理上限；调用方应传入按停机、
     * 清洗、保养和班次管控重新计算的剩余班次可排产能，避免把真实受限班次误补满。</p>
     *
     * @param shifts 班次列表
     * @param rawShiftPlanQtyMap 原班次计划量，其他班次公式取值以此为准
     * @param remainShiftCapacityMap 剩余班次可排产能图
     * @param dailyStandardQty SKU日标准产量
     * @param classCapacity 原始班产
     * @param remainShiftCapacityUpperLimit 剩余班次理论上限
     * @param remainShiftType 剩余班次配置
     * @param singleControlMachine 是否单控机台
     * @param scheduleType 排程类型
     * @return 修正后的班次计划量
     */
    public static Map<Integer, Integer> adjustShiftPlanQtyMapByDailyStandard(
            List<LhShiftConfigVO> shifts,
            Map<Integer, Integer> rawShiftPlanQtyMap,
            Map<Integer, Integer> remainShiftCapacityMap,
            int dailyStandardQty,
            int classCapacity,
            int remainShiftCapacityUpperLimit,
            String remainShiftType,
            boolean singleControlMachine,
            String scheduleType) {
        Map<Integer, Integer> adjustedMap = new LinkedHashMap<Integer, Integer>(
                CollectionUtils.isEmpty(rawShiftPlanQtyMap) ? 0 : rawShiftPlanQtyMap.size());
        if (CollectionUtils.isEmpty(rawShiftPlanQtyMap)) {
            return adjustedMap;
        }
        if (CollectionUtils.isEmpty(shifts)) {
            adjustedMap.putAll(rawShiftPlanQtyMap);
            return adjustedMap;
        }
        Map<LocalDate, Map<Integer, Integer>> sameDayPlanQtyMap = buildSameDayShiftPlanQtyMap(shifts, rawShiftPlanQtyMap);
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || !rawShiftPlanQtyMap.containsKey(shift.getShiftIndex())) {
                continue;
            }
            LocalDate workDate = resolveWorkDate(shift);
            Map<Integer, Integer> currentDayPlanQtyMap = Objects.isNull(workDate)
                    ? rawShiftPlanQtyMap : sameDayPlanQtyMap.get(workDate);
            int currentPlanQty = rawShiftPlanQtyMap.get(shift.getShiftIndex()) == null
                    ? 0 : rawShiftPlanQtyMap.get(shift.getShiftIndex());
            boolean remainShift = isDailyStandardRemainShift(shift, remainShiftType);
            if (dailyStandardQty > 0 && remainShift
                    && !CollectionUtils.isEmpty(remainShiftCapacityMap)
                    && remainShiftCapacityMap.containsKey(shift.getShiftIndex())) {
                Integer remainShiftCapacity = remainShiftCapacityMap.get(shift.getShiftIndex());
                currentPlanQty = Objects.isNull(remainShiftCapacity)
                        ? currentPlanQty : Math.max(0, remainShiftCapacity);
            }
            int adjustedQty = calculateShiftPlanQtyByDailyStandard(
                    dailyStandardQty, classCapacity, remainShiftCapacityUpperLimit,
                    currentPlanQty, shift, remainShiftType,
                    currentDayPlanQtyMap, singleControlMachine, scheduleType);
            if (dailyStandardQty > 0 && remainShift
                    && !CollectionUtils.isEmpty(remainShiftCapacityMap)
                    && remainShiftCapacityMap.containsKey(shift.getShiftIndex())) {
                Integer remainShiftCapacity = remainShiftCapacityMap.get(shift.getShiftIndex());
                if (Objects.nonNull(remainShiftCapacity)) {
                    adjustedQty = Math.min(adjustedQty, Math.max(0, remainShiftCapacity));
                }
            }
            adjustedMap.put(shift.getShiftIndex(), adjustedQty);
        }
        return adjustedMap;
    }

    /**
     * 判断当前班次是否为日标准产量剩余班次。
     *
     * @param shift 当前班次
     * @param remainShiftType 剩余班次配置
     * @return true-当前班次承担日标准产量余量；false-否
     */
    public static boolean isDailyStandardRemainShift(LhShiftConfigVO shift, String remainShiftType) {
        if (Objects.isNull(shift) || !isValidPlusShiftType(remainShiftType)) {
            return false;
        }
        Integer currentShiftType = resolveShiftTypeValue(shift.resolveShiftTypeEnum());
        return Objects.nonNull(currentShiftType)
                && currentShiftType == Integer.parseInt(remainShiftType.trim());
    }

    /**
     * 解析SKU日标准产量。
     * <p>日标准产量修正规则只使用 SKU 日硫化产能主数据的 STANDARD_CAPACITY，不复用 APS 计算日产能。</p>
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @return SKU日标准产量
     */
    public static int resolveDailyStandardQty(LhScheduleContext context, String materialCode) {
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)) {
            return 0;
        }
        return resolveDailyStandardQty(context.getSkuLhCapacityMap().get(materialCode));
    }

    /**
     * 解析SKU日标准产量。
     *
     * @param capacity SKU日硫化产能主数据
     * @return SKU日标准产量
     */
    public static int resolveDailyStandardQty(MdmSkuLhCapacity capacity) {
        if (Objects.isNull(capacity) || Objects.isNull(capacity.getStandardCapacity())) {
            return 0;
        }
        return Math.max(0, capacity.getStandardCapacity());
    }

    /**
     * 解析日标准产量剩余班次的理论上限。
     * <p>日标准量负责确定业务日目标，APS 日产只用于约束剩余班次最多可补到多少，
     * 两者不得混用。主数据缺失或 APS 日产不足时保持原班产上限。</p>
     *
     * @param context 排程上下文
     * @param materialCode 物料编码
     * @param classCapacity 原始班产
     * @return 剩余班次理论上限
     */
    public static int resolveDailyStandardRemainShiftCapacityUpperLimit(LhScheduleContext context,
                                                                         String materialCode,
                                                                         int classCapacity) {
        int baseCapacity = Math.max(0, classCapacity);
        if (Objects.isNull(context) || StringUtils.isEmpty(materialCode)) {
            return baseCapacity;
        }
        MdmSkuLhCapacity capacity = context.getSkuLhCapacityMap().get(materialCode);
        if (Objects.isNull(capacity) || Objects.isNull(capacity.getApsCapacity())
                || capacity.getApsCapacity() <= 0) {
            return baseCapacity;
        }
        int apsShiftCapacity = capacity.getApsCapacity() / LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY;
        return Math.max(baseCapacity, apsShiftCapacity);
    }

    /**
     * 获取日标准产量剩余班次参数。
     *
     * @param context 排程上下文
     * @return 参数值，默认中班
     */
    public static String resolveDailyStandardCapacityRemainShiftType(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return String.valueOf(AFTERNOON_PLUS_SHIFT_TYPE);
        }
        return context.getScheduleConfig().getDailyStandardCapacityRemainShiftType();
    }

    /**
     * 判断SKU结构是否启用日标准量班次计划量规则。
     * <p>结构清单已由排程配置快照一次性解析，本方法只提供续作、换活字块和新增排产
     * 共用的空安全准入入口，避免各流程重复读取或拆分硫化参数。</p>
     *
     * @param context 排程上下文
     * @param structureName SKU结构名称
     * @return true-结构命中参数清单；false-参数为空、结构为空或未精确命中
     */
    public static boolean isDailyStandardCapacityStructureMatched(LhScheduleContext context,
                                                                  String structureName) {
        return Objects.nonNull(context)
                && Objects.nonNull(context.getScheduleConfig())
                && context.getScheduleConfig().isDailyStandardCapacityStructureMatched(structureName);
    }

    /**
     * 获取奇数班产修正参数。
     *
     * @param context 排程上下文
     * @return 参数值，未配置返回空字符串
     */
    public static String resolveOddShiftCapacityPlusShiftType(LhScheduleContext context) {
        if (Objects.isNull(context) || Objects.isNull(context.getScheduleConfig())) {
            return StringUtils.EMPTY;
        }
        return context.getScheduleConfig().getOddShiftCapacityPlusShiftType();
    }

    /**
     * 判断奇数班产修正是否启用。
     *
     * @param baseCapacity 原始班产
     * @param shift 当前班次
     * @param configPlusShiftType 配置值
     * @param scheduleType 排程类型
     * @return true-启用；false-不启用
     */
    public static boolean isOddShiftCapacityAdjustEnabled(int baseCapacity,
                                                          LhShiftConfigVO shift,
                                                          String configPlusShiftType,
                                                          String scheduleType) {
        return isOddShiftCapacityAdjustEnabledInternal(baseCapacity, shift, configPlusShiftType, scheduleType);
    }

    /**
     * 判断奇数班产加一班别配置是否合法。
     *
     * @param configPlusShiftType 配置值
     * @return true-合法
     */
    public static boolean isOddShiftCapacityPlusShiftTypeValid(String configPlusShiftType) {
        return isValidPlusShiftType(configPlusShiftType);
    }

    /**
     * 解析奇数班产修正未启用原因。
     *
     * @param baseCapacity 原始班产
     * @param shift 当前班次
     * @param configPlusShiftType 配置值
     * @param scheduleType 排程类型
     * @return 未启用原因，已启用时返回空字符串
     */
    public static String resolveOddShiftCapacityDisabledReason(int baseCapacity,
                                                               LhShiftConfigVO shift,
                                                               String configPlusShiftType,
                                                               String scheduleType) {
        if (isOddShiftCapacityAdjustEnabled(baseCapacity, shift, configPlusShiftType, scheduleType)) {
            return StringUtils.EMPTY;
        }
        if (!isSupportedScheduleType(scheduleType)) {
            return "流程不在范围";
        }
        if (StringUtils.isEmpty(configPlusShiftType)) {
            return "参数未配置";
        }
        if (!isValidPlusShiftType(configPlusShiftType)) {
            return "参数值非法";
        }
        if (baseCapacity <= 0) {
            return "原始班产小于等于0";
        }
        if (baseCapacity % 2 == 0) {
            return "原始班产为偶数";
        }
        if (Objects.isNull(shift)) {
            return "班次为空";
        }
        if (Objects.isNull(resolveShiftTypeValue(shift.resolveShiftTypeEnum()))) {
            return "班别无法识别";
        }
        return "未知原因";
    }

    /**
     * 按班次和实际开产时间解析班次产能。
     * <p>适用于“已知班次对象 + 已知残班起点”的场景：先算出该班次剩余秒数，再交给统一折算公式处理。</p>
     *
     * @param shift 班次
     * @param effectiveStartTime 实际开产时间
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @return 班次可排计划量
     */
    public static int resolveShiftCapacity(LhShiftConfigVO shift,
                                           Date effectiveStartTime,
                                           int shiftCapacity,
                                           int lhTimeSeconds,
                                           int mouldQty) {
        if (Objects.isNull(shift) || Objects.isNull(effectiveStartTime)) {
            return 0;
        }
        Date shiftEndTime = shift.getShiftEndDateTime();
        if (Objects.isNull(shiftEndTime) || !effectiveStartTime.before(shiftEndTime)) {
            return 0;
        }
        long availableSeconds = (shiftEndTime.getTime() - effectiveStartTime.getTime()) / 1000L;
        if (availableSeconds <= 0) {
            return 0;
        }
        long shiftDurationSeconds = resolveShiftDurationSeconds(shift);
        return resolveShiftCapacity(shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds, availableSeconds);
    }

    /**
     * 解析忽略清洗扣量时的首个可排产开始时间。
     * <p>这里故意只扣设备停机，不扣清洗。用途是先判断“机台从哪个班开始具备排产可能”，
     * 后续再单独把清洗窗口从可排量里扣掉，避免把“起排判断”和“扣量判断”混在一起。</p>
     *
     * @param devicePlanShutList 设备停机列表
     * @param machineCode 机台编号
     * @param productionStartTime 切换完成后的理论开产时间
     * @param shifts 排程班次窗口
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @return 首个可排产开始时间；不存在可排产班次时返回 null
     */
    public static Date resolveFirstSchedulableStartIgnoringCleaning(List<MdmDevicePlanShut> devicePlanShutList,
                                                                    String machineCode,
                                                                    Date productionStartTime,
                                                                    List<LhShiftConfigVO> shifts,
                                                                    int shiftCapacity,
                                                                    int lhTimeSeconds,
                                                                    int mouldQty) {
        if (Objects.isNull(productionStartTime) || CollectionUtils.isEmpty(shifts)) {
            return null;
        }
        Date cursorStartTime = productionStartTime;
        boolean started = false;
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift)
                    || Objects.isNull(shift.getShiftStartDateTime())
                    || Objects.isNull(shift.getShiftEndDateTime())) {
                continue;
            }
            if (!started) {
                if (cursorStartTime.before(shift.getShiftEndDateTime())) {
                    started = true;
                } else {
                    continue;
                }
            }
            Date effectiveStartTime = cursorStartTime.after(shift.getShiftStartDateTime())
                    ? cursorStartTime : shift.getShiftStartDateTime();
            if (!effectiveStartTime.before(shift.getShiftEndDateTime())) {
                cursorStartTime = shift.getShiftEndDateTime();
                continue;
            }
            long netAvailableSeconds = resolveNetAvailableSeconds(
                    devicePlanShutList, machineCode, effectiveStartTime, shift.getShiftEndDateTime());
            if (netAvailableSeconds <= 0) {
                cursorStartTime = shift.getShiftEndDateTime();
                continue;
            }
            int shiftMaxQty = resolveShiftCapacity(
                    shiftCapacity,
                    lhTimeSeconds,
                    mouldQty,
                    resolveShiftDurationSeconds(shift),
                    netAvailableSeconds);
            if (shiftMaxQty > 0) {
                return effectiveStartTime;
            }
            cursorStartTime = shift.getShiftEndDateTime();
        }
        return null;
    }

    /**
     * 判断当前班次是否启用奇数班产修正。
     *
     * @param baseCapacity 原始班产
     * @param shift 当前班次
     * @param configPlusShiftType 配置值
     * @param scheduleType 排程类型
     * @return true-启用；false-保持原逻辑
     */
    private static boolean isOddShiftCapacityAdjustEnabledInternal(int baseCapacity,
                                                                   LhShiftConfigVO shift,
                                                                   String configPlusShiftType,
                                                                   String scheduleType) {
        return baseCapacity > 0
                && baseCapacity % 2 != 0
                && Objects.nonNull(shift)
                && isSupportedScheduleType(scheduleType)
                && isValidPlusShiftType(configPlusShiftType);
    }

    /**
     * 判断排程类型是否属于本次规则范围。
     *
     * @param scheduleType 排程类型
     * @return true-新增、续作或换活字块
     */
    private static boolean isSupportedScheduleType(String scheduleType) {
        return StringUtils.equals(ScheduleTypeEnum.NEW_SPEC.getCode(), scheduleType)
                || StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), scheduleType)
                || StringUtils.equals(ScheduleTypeEnum.TYPE_BLOCK.getCode(), scheduleType);
    }

    /**
     * 判断配置的加一班别是否合法。
     *
     * @param configPlusShiftType 配置值
     * @return true-合法
     */
    private static boolean isValidPlusShiftType(String configPlusShiftType) {
        if (StringUtils.isEmpty(configPlusShiftType)) {
            return false;
        }
        try {
            int plusShiftType = Integer.parseInt(configPlusShiftType.trim());
            return plusShiftType == NIGHT_PLUS_SHIFT_TYPE
                    || plusShiftType == MORNING_PLUS_SHIFT_TYPE
                    || plusShiftType == AFTERNOON_PLUS_SHIFT_TYPE;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 解析班次枚举对应的参数配置值。
     *
     * @param shiftEnum 班次枚举
     * @return 1-晚班，2-早班，3-中班；无法识别返回 null
     */
    private static Integer resolveShiftTypeValue(ShiftEnum shiftEnum) {
        if (ShiftEnum.NIGHT_SHIFT == shiftEnum) {
            return NIGHT_PLUS_SHIFT_TYPE;
        }
        if (ShiftEnum.MORNING_SHIFT == shiftEnum) {
            return MORNING_PLUS_SHIFT_TYPE;
        }
        if (ShiftEnum.AFTERNOON_SHIFT == shiftEnum) {
            return AFTERNOON_PLUS_SHIFT_TYPE;
        }
        return null;
    }

    /**
     * 汇总同一业务日其他班次计划量。
     *
     * @param currentShift 当前班次
     * @param sameDayShiftPlanQtyMap 同一业务日班次计划量
     * <p>续作窗口首个业务日只有早班和中班，窗口外夜班无法出现在当前班次图中。
     * 续作按完整业务日应用余量公式时，缺失班次按一个完整班产计入；新增和换活字块保持原口径。</p>
     *
     * @param classCapacity 原始班产
     * @param fillMissingShiftCapacity 是否按班产补齐窗口边界缺失班次
     * @return 其他班次计划量合计
     */
    private static int sumOtherShiftPlanQty(LhShiftConfigVO currentShift,
                                            Map<Integer, Integer> sameDayShiftPlanQtyMap,
                                            int classCapacity,
                                            boolean fillMissingShiftCapacity) {
        if (Objects.isNull(currentShift) || CollectionUtils.isEmpty(sameDayShiftPlanQtyMap)) {
            return 0;
        }
        int totalQty = 0;
        int otherShiftCount = 0;
        for (Map.Entry<Integer, Integer> entry : sameDayShiftPlanQtyMap.entrySet()) {
            if (Objects.isNull(entry) || Objects.isNull(entry.getKey())
                    || entry.getKey().intValue() == currentShift.getShiftIndex()) {
                continue;
            }
            otherShiftCount++;
            totalQty += entry.getValue() == null ? 0 : Math.max(0, entry.getValue());
        }
        if (fillMissingShiftCapacity && classCapacity > 0) {
            int expectedOtherShiftCount = LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY - 1;
            int missingShiftCount = Math.max(0, expectedOtherShiftCount - otherShiftCount);
            totalQty += missingShiftCount * classCapacity;
        }
        return totalQty;
    }

    /**
     * 判断同一业务日其他班次是否都达到班产。
     *
     * @param currentShift 当前班次
     * @param sameDayShiftPlanQtyMap 同一业务日班次计划量
     * @param classCapacity 原始班产
     * @return true-其他班次都满足班产
     */
    private static boolean isOtherShiftPlanQtyFull(LhShiftConfigVO currentShift,
                                                   Map<Integer, Integer> sameDayShiftPlanQtyMap,
                                                   int classCapacity) {
        if (Objects.isNull(currentShift) || CollectionUtils.isEmpty(sameDayShiftPlanQtyMap)
                || classCapacity <= 0) {
            return false;
        }
        int otherShiftCount = 0;
        for (Map.Entry<Integer, Integer> entry : sameDayShiftPlanQtyMap.entrySet()) {
            if (Objects.isNull(entry) || Objects.isNull(entry.getKey())
                    || entry.getKey().intValue() == currentShift.getShiftIndex()) {
                continue;
            }
            otherShiftCount++;
            int planQty = entry.getValue() == null ? 0 : Math.max(0, entry.getValue());
            if (planQty < classCapacity) {
                return false;
            }
        }
        return otherShiftCount >= LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY - 1;
    }

    /**
     * 按业务日构建班次计划量映射。
     *
     * @param shifts 班次列表
     * @param rawShiftPlanQtyMap 原班次计划量
     * @return key=业务日，value=该日班次计划量
     */
    private static Map<LocalDate, Map<Integer, Integer>> buildSameDayShiftPlanQtyMap(
            List<LhShiftConfigVO> shifts,
            Map<Integer, Integer> rawShiftPlanQtyMap) {
        Map<LocalDate, Map<Integer, Integer>> sameDayPlanQtyMap = new LinkedHashMap<LocalDate, Map<Integer, Integer>>(
                CollectionUtils.isEmpty(shifts) ? 0 : shifts.size());
        if (CollectionUtils.isEmpty(shifts) || CollectionUtils.isEmpty(rawShiftPlanQtyMap)) {
            return sameDayPlanQtyMap;
        }
        for (LhShiftConfigVO shift : shifts) {
            if (Objects.isNull(shift) || !rawShiftPlanQtyMap.containsKey(shift.getShiftIndex())) {
                continue;
            }
            LocalDate workDate = resolveWorkDate(shift);
            if (Objects.isNull(workDate)) {
                continue;
            }
            Map<Integer, Integer> planQtyMap = sameDayPlanQtyMap.get(workDate);
            if (Objects.isNull(planQtyMap)) {
                planQtyMap = new LinkedHashMap<Integer, Integer>(LhScheduleConstant.DEFAULT_SHIFTS_PER_DAY);
                sameDayPlanQtyMap.put(workDate, planQtyMap);
            }
            planQtyMap.put(shift.getShiftIndex(), rawShiftPlanQtyMap.get(shift.getShiftIndex()));
        }
        return sameDayPlanQtyMap;
    }

    /**
     * 解析班次业务日。
     *
     * @param shift 班次
     * @return 业务日
     */
    private static LocalDate resolveWorkDate(LhShiftConfigVO shift) {
        if (Objects.isNull(shift) || Objects.isNull(shift.getWorkDate())) {
            return null;
        }
        return shift.getWorkDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    /**
     * 按统一业务口径解析班次产能。
     * <p>当前口径分两类：</p>
     * <p>1. 有班产主数据：按“整班班产 × 可用时间占比”折算，使用 {@link RoundingMode#DOWN} 向下取整；</p>
     * <p>2. 无班产主数据：按“可完成硫化周期数 × 模台数”回退计算。</p>
     *
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param availableSeconds 有效可生产时长（秒）
     * @return 班次可排计划量
     */
    public static int resolveShiftCapacity(int shiftCapacity,
                                           int lhTimeSeconds,
                                           int mouldQty,
                                           long shiftDurationSeconds,
                                           long availableSeconds) {
        return resolveShiftCapacity(shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds, availableSeconds, false);
    }

    /**
     * 共享产能折算，P0可选择保留未经模数向上补齐的数量。
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化周期
     * @param mouldQty 实际模数
     * @param shiftDurationSeconds 完整班长
     * @param availableSeconds 有效时长
     * @param retainRawQuantity 是否保留未经向上补模的数量
     * @return 有效时间可覆盖的数量
     */
    public static int resolveShiftCapacity(int shiftCapacity,
                                           int lhTimeSeconds,
                                           int mouldQty,
                                           long shiftDurationSeconds,
                                           long availableSeconds, boolean retainRawQuantity) {
        if (availableSeconds <= 0) {
            return 0;
        }

        long effectiveAvailableSeconds = availableSeconds;
        if (shiftDurationSeconds > 0) {
            effectiveAvailableSeconds = Math.min(availableSeconds, shiftDurationSeconds);
        }

        // 有班产主数据时，按整班班产基准做残班折算。
        // 这里向下取整，表示“只保留已被有效时间完全覆盖的计划量”，不把零头时间提前算成完整产出。
        if (shiftCapacity > 0) {
            if (shiftDurationSeconds <= 0) {
                return shiftCapacity;
            }
            int resolvedQty = BigDecimal.valueOf(shiftCapacity)
                    .multiply(BigDecimal.valueOf(effectiveAvailableSeconds))
                    .divide(BigDecimal.valueOf(shiftDurationSeconds), 0, RoundingMode.DOWN)
                    .intValue();
            return retainRawQuantity ? resolvedQty
                    : normalizeQtyToMouldMultiple(resolvedQty, mouldQty, effectiveAvailableSeconds < shiftDurationSeconds);
        }

        // 无班产主数据时，按完整硫化周期数回退计算，仍然只统计可完整完成的周期。
        int resolvedMouldQty = resolveMachineMouldQty(mouldQty);
        if (lhTimeSeconds <= 0 || resolvedMouldQty <= 0) {
            return 0;
        }
        return (int) (effectiveAvailableSeconds / lhTimeSeconds) * resolvedMouldQty;
    }

    /**
     * 按统一业务口径解析班次产能，并在指定排程流程内应用奇数班产班别修正。
     *
     * @param shift 当前班次
     * @param shiftCapacity 原始班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param availableSeconds 有效可生产时长（秒）
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @return 班次可排计划量
     */
    public static int resolveShiftCapacity(LhShiftConfigVO shift,
                                           int shiftCapacity,
                                           int lhTimeSeconds,
                                           int mouldQty,
                                           long shiftDurationSeconds,
                                           long availableSeconds,
                                           String configPlusShiftType,
                                           String scheduleType) {
        int actualShiftCapacity = resolveActualShiftPlanQty(
                shiftCapacity, shift, configPlusShiftType, scheduleType);
        return resolveShiftCapacity(actualShiftCapacity, lhTimeSeconds, mouldQty,
                shiftDurationSeconds, availableSeconds);
    }

    /**
     * 解析班次总时长（秒）。
     * <p>优先使用班次配置中的时长字段；缺失时再退回到开始/结束时间差，保持对历史配置兼容。</p>
     *
     * @param shift 班次
     * @return 班次总时长（秒）
     */
    public static long resolveShiftDurationSeconds(LhShiftConfigVO shift) {
        if (Objects.isNull(shift)) {
            return 0L;
        }
        if (shift.getDurationMinutes() > 0) {
            return (long) shift.getDurationMinutes() * SECONDS_PER_MINUTE;
        }
        Date shiftStartTime = shift.getShiftStartDateTime();
        Date shiftEndTime = shift.getShiftEndDateTime();
        if (Objects.isNull(shiftStartTime) || Objects.isNull(shiftEndTime)) {
            return 0L;
        }
        long durationSeconds = (shiftEndTime.getTime() - shiftStartTime.getTime()) / 1000L;
        return Math.max(durationSeconds, 0L);
    }

    /**
     * 计算机台在指定时间窗内被计划停机占用的总秒数。
     * <p>同一机台可能存在多条停机记录，本方法会先裁剪到目标时间窗，再做区间合并，避免重复扣秒。</p>
     * <p>所有非清洗类设备停机类型（含精度校验、润滑、巡检点检、预见性维护、预防性维护、
     * 计划性维修、临时性故障、盘点等）均通过本方法统一按时间重叠折算扣减，
     * 其中盘点只扣时间产能，不触发换模、换活字块、预热等逻辑。</p>
     *
     * @param devicePlanShutList 设备计划停机列表（已剥离清洗类停机）
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 停机重叠秒数
     */
    public static long resolvePlannedStopOverlapSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                        String machineCode,
                                                        Date windowStartTime,
                                                        Date windowEndTime) {
        if (CollectionUtils.isEmpty(devicePlanShutList)
                || StringUtils.isEmpty(machineCode)
                || Objects.isNull(windowStartTime)
                || Objects.isNull(windowEndTime)
                || !windowStartTime.before(windowEndTime)) {
            return 0L;
        }

        List<Date[]> overlapIntervals = new ArrayList<>();
        for (MdmDevicePlanShut planShut : LhInventoryPlanMatcher.matchStopPlans(devicePlanShutList, machineCode)) {
            if (Objects.isNull(planShut.getBeginDate())
                    || Objects.isNull(planShut.getEndDate())
                    || !planShut.getBeginDate().before(planShut.getEndDate())) {
                continue;
            }
            Date overlapStartTime = planShut.getBeginDate().after(windowStartTime) ? planShut.getBeginDate() : windowStartTime;
            Date overlapEndTime = planShut.getEndDate().before(windowEndTime) ? planShut.getEndDate() : windowEndTime;
            if (overlapStartTime.before(overlapEndTime)) {
                overlapIntervals.add(new Date[]{overlapStartTime, overlapEndTime});
            }
        }
        if (overlapIntervals.isEmpty()) {
            return 0L;
        }

        overlapIntervals.sort((left, right) -> {
            int startCmp = left[0].compareTo(right[0]);
            if (startCmp != 0) {
                return startCmp;
            }
            return left[1].compareTo(right[1]);
        });

        long overlapSeconds = 0L;
        Date mergedStart = overlapIntervals.get(0)[0];
        Date mergedEnd = overlapIntervals.get(0)[1];
        for (int i = 1; i < overlapIntervals.size(); i++) {
            Date currentStart = overlapIntervals.get(i)[0];
            Date currentEnd = overlapIntervals.get(i)[1];
            if (!currentStart.after(mergedEnd)) {
                if (currentEnd.after(mergedEnd)) {
                    mergedEnd = currentEnd;
                }
                continue;
            }
            overlapSeconds += (mergedEnd.getTime() - mergedStart.getTime()) / 1000L;
            mergedStart = currentStart;
            mergedEnd = currentEnd;
        }
        overlapSeconds += (mergedEnd.getTime() - mergedStart.getTime()) / 1000L;
        return Math.max(overlapSeconds, 0L);
    }

    /**
     * 计算机台在指定时间窗内扣减计划停机后的净可用秒数。
     * <p>这里的“可用”只排除设备停机，不排除清洗。常用于先判断某班是否具备基本开产条件。</p>
     *
     * @param devicePlanShutList 设备计划停机列表
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 净可用秒数
     */
    public static long resolveNetAvailableSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                  String machineCode,
                                                  Date windowStartTime,
                                                  Date windowEndTime) {
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime) || !windowStartTime.before(windowEndTime)) {
            return 0L;
        }
        long availableSeconds = (windowEndTime.getTime() - windowStartTime.getTime()) / 1000L;
        if (availableSeconds <= 0) {
            return 0L;
        }
        long overlapSeconds = resolvePlannedStopOverlapSeconds(devicePlanShutList, machineCode, windowStartTime, windowEndTime);
        return Math.max(availableSeconds - overlapSeconds, 0L);
    }

    /**
     * 计算机台在指定时间窗内扣减计划停机和清洗后的净生产秒数。
     * <p>与 {@link #resolveNetAvailableSeconds(List, String, Date, Date)} 的区别是：这里会把清洗窗口也一并视为不可生产时间。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 净生产秒数
     */
    public static long resolveNetProductiveSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                   List<MachineCleaningWindowDTO> cleaningWindowList,
                                                   String machineCode,
                                                   Date windowStartTime,
                                                   Date windowEndTime) {
        return resolveNetProductiveSeconds(devicePlanShutList, cleaningWindowList, null, machineCode,
                windowStartTime, windowEndTime);
    }

    /**
     * 计算机台在指定时间窗内扣减计划停机、清洗和保养后的净生产秒数。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 净生产秒数
     */
    public static long resolveNetProductiveSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                   List<MachineCleaningWindowDTO> cleaningWindowList,
                                                   List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                   String machineCode,
                                                   Date windowStartTime,
                                                   Date windowEndTime) {
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime) || !windowStartTime.before(windowEndTime)) {
            return 0L;
        }
        long availableSeconds = (windowEndTime.getTime() - windowStartTime.getTime()) / 1000L;
        if (availableSeconds <= 0) {
            return 0L;
        }
        long downtimeSeconds = resolveDowntimeOverlapSeconds(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList, machineCode, windowStartTime, windowEndTime);
        return Math.max(availableSeconds - downtimeSeconds, 0L);
    }

    /**
     * 解析指定窗口内首个能够完整生产一模的真实时刻。
     *
     * <p>净产能只回答“窗口内还有多少可生产秒数”，不能回答第一条轮胎实际从何时开始。
     * 当请求时刻正落在精度、维修、停机、清洗或预热窗口内时，本方法沿用现有不可生产
     * 区间并集，顺延到该区间结束；若前方空档不足一个完整硫化周期，则继续寻找下一段
     * 连续空档。区间统一使用 {@code [start, end)}，因此任务结束整点可以立即开产。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 精度、维修及预热容量窗口
     * @param machineCode 机台编码
     * @param windowStartTime 请求开产时间（含）
     * @param windowEndTime 当前班次有效结束时间（不含）
     * @param lhTimeSeconds 单次完整硫化周期秒数
     * @return 首个真实可开产时间；窗口内不存在完整生产周期时返回 null
     */
    public static Date resolveFirstContinuousProductiveTime(
            List<MdmDevicePlanShut> devicePlanShutList,
            List<MachineCleaningWindowDTO> cleaningWindowList,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            String machineCode,
            Date windowStartTime,
            Date windowEndTime,
            int lhTimeSeconds) {
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime)
                || !windowStartTime.before(windowEndTime) || lhTimeSeconds <= 0) {
            return null;
        }
        long requiredMillis = (long) lhTimeSeconds * 1000L;
        Date cursorTime = windowStartTime;
        List<Date[]> downtimeIntervals = collectMergedDowntimeIntervals(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime);
        for (Date[] downtimeInterval : downtimeIntervals) {
            if (Objects.isNull(downtimeInterval) || downtimeInterval.length < 2
                    || Objects.isNull(downtimeInterval[0])
                    || Objects.isNull(downtimeInterval[1])) {
                continue;
            }
            Date downtimeStartTime = downtimeInterval[0];
            Date downtimeEndTime = downtimeInterval[1];
            if (downtimeStartTime.after(cursorTime)
                    && downtimeStartTime.getTime() - cursorTime.getTime() >= requiredMillis) {
                return cursorTime;
            }
            if (downtimeEndTime.after(cursorTime)) {
                cursorTime = downtimeEndTime;
            }
        }
        return windowEndTime.getTime() - cursorTime.getTime() >= requiredMillis
                ? cursorTime : null;
    }

    /**
     * 计算扣减停机与清洗后的班次最大计划量。
     * <p>先按设备停机与干冰清洗扣出“剩余有效生产时间”，再减去喷砂清洗损失量。</p>
     * <p>之所以分两步，是因为当前业务口径不同：干冰按剩余有效时间折算班产，喷砂按清洗重叠时长折算扣量。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param dryIceDurationHours 干冰标准清洗时长（小时）
     * @return 扣减后的班次最大计划量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       int plannedRepairFixedQty) {
        return resolveShiftCapacityWithDowntime(devicePlanShutList, cleaningWindowList, null, machineCode,
                windowStartTime, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty);
    }

    /**
     * 计算扣减停机、清洗后的班次最大计划量，并按指定排程流程应用奇数班产班别修正。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @param shiftCapacity 原始班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param dryIceLossQty 干冰清洗损失数量
     * @param dryIceDurationHours 干冰标准清洗时长（小时）
     * @param shift 当前班次
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @return 扣减后的班次最大计划量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       LhShiftConfigVO shift,
                                                       String configPlusShiftType,
                                                       String scheduleType,
                                                       int plannedRepairFixedQty) {
        return resolveShiftCapacityWithDowntime(devicePlanShutList, cleaningWindowList, null, machineCode,
                windowStartTime, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                dryIceLossQty, dryIceDurationHours, shift, configPlusShiftType, scheduleType, plannedRepairFixedQty);
    }

    /**
     * 计算扣减停机、清洗与保养后的班次最大计划量。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param dryIceLossQty 干冰清洗损失数量
     * @param dryIceDurationHours 干冰标准清洗时长（小时）
     * @return 扣减后的班次最大计划量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       int plannedRepairFixedQty) {
        return resolveShiftCapacityWithDowntime(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty,
                shiftDurationSeconds, dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty, false);
    }

    /**
     * 核算停机、清洗及保养后的容量，并对实际精度执行日的固定时段应用整机上限。
     * P0关闭其他场景的中间模数向上补量，最终取偶仍交给结构切换策略。
     *
     * @param devicePlanShutList 设备停机
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 保养窗口
     * @param machineCode 机台
     * @param windowStartTime 起点
     * @param windowEndTime 终点
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 周期
     * @param mouldQty 模数
     * @param shiftDurationSeconds 完整班长
     * @param dryIceLossQty 干冰损失量
     * @param dryIceDurationHours 干冰时长
     * @param plannedRepairFixedQty 维修固定量
     * @param retainRawQuantity 是否关闭向上补模
     * @return 扣减后的可排量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       int plannedRepairFixedQty, boolean retainRawQuantity) {
        int capacity = resolveDowntimeCapacity(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty, retainRawQuantity);
        if (capacity <= 0 || CollectionUtils.isEmpty(maintenanceWindowList)) {
            return capacity;
        }
        for (MachineMaintenanceWindowDTO window : maintenanceWindowList) {
            Date[] fixedWindow = resolvePrecisionFixedWindow(window, machineCode, windowStartTime, windowEndTime);
            if (fixedWindow == null) {
                continue;
            }
            Date fixedStart = fixedWindow[0];
            Date fixedEnd = fixedWindow[1];
            // 只限制执行日06:00至08:00的合法产能；计划移时或班次被裁短时，保留区间外的原容量。
            int fixedQty = resolveSideFixedQty(machineCode, window.getPrecisionPlanFixedQty());
            int beforeFixedWindow = resolveDowntimeCapacity(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                    machineCode, windowStartTime, fixedStart, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                    dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty, retainRawQuantity);
            int afterFixedWindow = resolveDowntimeCapacity(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                    machineCode, fixedEnd, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                    dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty, retainRawQuantity);
            int availableInFixedWindow = resolveDowntimeCapacity(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                    machineCode, fixedStart, fixedEnd, shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds,
                    dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty, true);
            return Math.min(capacity, beforeFixedWindow + Math.min(availableInFixedWindow, fixedQty) + afterFixedWindow);
        }
        return capacity;
    }

    /**
     * 取实际生产窗口与本机精度执行日固定量时段的交集，供容量计算及保存前复核使用。
     *
     * @param window 已登记维护窗口
     * @param machineCode 运行侧机台
     * @param start 生产窗口起点
     * @param end 生产窗口终点
     * @return 固定量适用的起止时刻；无交集时为空
     */
    public static Date[] resolvePrecisionFixedWindow(MachineMaintenanceWindowDTO window, String machineCode,
                                                      Date start, Date end) {
        if (window == null || window.getPrecisionPlanFixedQty() == null || window.getMaintenanceStartTime() == null
                || !StringUtils.equals(window.getMachineCode(), machineCode) || start == null || end == null) {
            return null;
        }
        Date maintenanceStart = window.getMaintenanceStartTime();
        Date fixedStart = later(start, LhScheduleTimeUtil.buildTime(maintenanceStart,
                LhScheduleConstant.MORNING_SHIFT_START_HOUR, 0, 0));
        Date fixedEnd = earlier(earlier(maintenanceStart, end), LhScheduleTimeUtil.buildTime(maintenanceStart,
                LhScheduleConstant.MAINTENANCE_START_HOUR, 0, 0));
        return fixedStart.before(fixedEnd) ? new Date[]{fixedStart, fixedEnd} : null;
    }

    /**
     * 将物理机台的固定量换算为当前运行侧的上限。
     *
     * @param machineCode 运行机台
     * @param fixedQty 整机固定量
     * @return 当前侧可承接的固定量
     */
    private static int resolveSideFixedQty(String machineCode, int fixedQty) {
        return LhSingleControlMachineUtil.isSingleMouldMachine(machineCode)
                ? fixedQty / SINGLE_CONTROL_SPLIT_SIDE_COUNT : fixedQty;
    }

    /**
     * 计算停机、清洗及计划维修共同约束下的基础容量。
     * P0关闭其他场景的中间模数向上补量，最终取偶仍交给结构切换策略。
     *
     * @param devicePlanShutList 设备停机
     * @param cleaningWindowList 清洗窗口
     * @param maintenanceWindowList 保养窗口
     * @param machineCode 机台
     * @param windowStartTime 起点
     * @param windowEndTime 终点
     * @param shiftCapacity 班产
     * @param lhTimeSeconds 周期
     * @param mouldQty 模数
     * @param shiftDurationSeconds 完整班长
     * @param dryIceLossQty 干冰损失量
     * @param dryIceDurationHours 干冰时长
     * @param plannedRepairFixedQty 维修固定量
     * @param retainRawQuantity 是否关闭向上补模
     * @return 扣减后的可排量
     */
    private static int resolveDowntimeCapacity(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       int plannedRepairFixedQty, boolean retainRawQuantity) {
        if (Objects.isNull(windowStartTime) || Objects.isNull(windowEndTime) || !windowStartTime.before(windowEndTime)) {
            return 0;
        }
        // 05固定量归维修当天早班，且只允许在维修前的合法生产时间内产出；06禁产优先。
        Date repairStart = resolveFixedQtyRepairStart(devicePlanShutList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime);
        if (Objects.nonNull(repairStart)) {
            Date fixedQtyEnd = earlier(repairStart, windowEndTime);
            long productiveSeconds = resolveNetProductiveSeconds(devicePlanShutList, cleaningWindowList,
                    maintenanceWindowList, machineCode, windowStartTime, fixedQtyEnd);
            int availableQty = resolveShiftCapacity(shiftCapacity, lhTimeSeconds, mouldQty,
                    shiftDurationSeconds, productiveSeconds, retainRawQuantity);
            // 固定量按物理双模机配置，单控L/R各承接一半，不能让两侧分别领取整机固定量。
            int machineFixedQty = resolveSideFixedQty(machineCode, plannedRepairFixedQty);
            return Math.min(Math.max(0, machineFixedQty), availableQty);
        }
        boolean repairCapacityConstrained = isPlannedRepairAffectingCapacity(
                maintenanceWindowList, machineCode, windowStartTime, windowEndTime);
        // 05后的残班先保留按时间折算的原始量，禁止13条在中间步骤补成14条再回裁。
        boolean rawCapacity = retainRawQuantity || repairCapacityConstrained;
        // 喷砂首检是独立产出，正常生产仍按净可生产时长和原有模数规则折算。
        List<MachineCleaningWindowDTO> inspectionWindows = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                cleaningWindowList, windowStartTime, windowEndTime);
        if (!CollectionUtils.isEmpty(inspectionWindows)) {
            long productiveSeconds = resolveNetProductiveSeconds(devicePlanShutList, cleaningWindowList,
                    maintenanceWindowList, machineCode, windowStartTime, windowEndTime);
            int normalQty = resolveShiftCapacity(shiftCapacity, lhTimeSeconds, mouldQty,
                    shiftDurationSeconds, productiveSeconds, rawCapacity);
            int inspectionQty = inspectionWindows.stream()
                    .mapToInt(window -> resolveSandBlastInspectionQty(maintenanceWindowList, window)).sum();
            int fullShiftCapacity = resolveShiftCapacity(shiftCapacity, lhTimeSeconds, mouldQty,
                    shiftDurationSeconds, shiftDurationSeconds, rawCapacity);
            int capacity = Math.min(fullShiftCapacity, normalQty + inspectionQty);
            return repairCapacityConstrained ? normalizeRepairCapacityQty(capacity, mouldQty) : capacity;
        }
        long availableSeconds = Math.max(0L, (windowEndTime.getTime() - windowStartTime.getTime()) / 1000L);
        List<Date[]> stopIntervals = collectMergedPlannedStopIntervals(
                devicePlanShutList, machineCode, windowStartTime, windowEndTime);
        List<Date[]> baseDowntimeIntervals = new ArrayList<>(stopIntervals);
        // 保养/精度与维修类设备停机属于基础不可生产时间，先合并成并集，避免两类停机重叠时重复扣减。
        baseDowntimeIntervals.addAll(collectMergedMaintenanceIntervals(
                maintenanceWindowList, windowStartTime, windowEndTime));
        baseDowntimeIntervals = mergeIntervals(baseDowntimeIntervals);
        long baseAdjustedSeconds = Math.max(availableSeconds - resolveIntervalDurationSeconds(baseDowntimeIntervals), 0L);
        // 干冰清洗只扣基础停机并集之外的占用时间；若与保养/维修重叠，产能扣减自然按最大占用时间计算。
        long dryIceAdjustedSeconds = resolveDryIceAdjustedAvailableSeconds(
                cleaningWindowList, baseDowntimeIntervals, windowStartTime, windowEndTime, baseAdjustedSeconds);
        int stopAdjustedQty = resolveShiftCapacity(
                shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds, dryIceAdjustedSeconds, rawCapacity);
        if (stopAdjustedQty <= 0) {
            return 0;
        }
        List<Date[]> cleaningOccupiedIntervals = new ArrayList<>(baseDowntimeIntervals);
        cleaningOccupiedIntervals.addAll(collectMergedCleaningIntervals(
                cleaningWindowList, CleaningTypeEnum.DRY_ICE.getCode(), windowStartTime, windowEndTime));
        cleaningOccupiedIntervals = mergeIntervals(cleaningOccupiedIntervals);
        // 喷砂按剩余未覆盖时长折算损失量；与精度、维修、干冰清洗重叠时只扣未被前序区间覆盖的部分。
        int cleaningLossQty = resolveCleaningLossQty(
                cleaningWindowList, cleaningOccupiedIntervals, windowStartTime, windowEndTime,
                shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds);
        int finalQty = Math.max(stopAdjustedQty - cleaningLossQty, 0);
        if (repairCapacityConstrained) {
            return normalizeRepairCapacityQty(finalQty, mouldQty);
        }
        boolean shouldNormalizeResidual = (shiftDurationSeconds > 0 && dryIceAdjustedSeconds < shiftDurationSeconds)
                || cleaningLossQty > 0;
        return retainRawQuantity ? finalQty : normalizeQtyToMouldMultiple(finalQty, mouldQty, shouldNormalizeResidual);
    }

    /**
     * 计算扣减停机、清洗与保养后的班次最大计划量，并按指定排程流程应用奇数班产班别修正。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @param shiftCapacity 原始班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param dryIceLossQty 干冰清洗损失数量
     * @param dryIceDurationHours 干冰标准清洗时长（小时）
     * @param shift 当前班次
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @param plannedRepairFixedQty 物理机台维修前的固定量上限
     * @return 扣减后的班次最大计划量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
                                                       List<MachineCleaningWindowDTO> cleaningWindowList,
                                                       List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                       String machineCode,
                                                       Date windowStartTime,
                                                       Date windowEndTime,
                                                       int shiftCapacity,
                                                       int lhTimeSeconds,
                                                       int mouldQty,
                                                       long shiftDurationSeconds,
                                                       int dryIceLossQty,
                                                       int dryIceDurationHours,
                                                       LhShiftConfigVO shift,
                                                       String configPlusShiftType,
                                                       String scheduleType,
                                                       int plannedRepairFixedQty) {
        return resolveShiftCapacityWithDowntime(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime, shiftCapacity, lhTimeSeconds, mouldQty,
                shiftDurationSeconds, dryIceLossQty, dryIceDurationHours, shift, configPlusShiftType,
                scheduleType, plannedRepairFixedQty, null);
    }

    /**
     * 按正式生产起点核算班次容量，独立维修可分段复产。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @param shiftCapacity 原始班产
     * @param lhTimeSeconds 硫化时长（秒）
     * @param mouldQty 模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param dryIceLossQty 干冰清洗损失数量
     * @param dryIceDurationHours 干冰标准清洗时长（小时）
     * @param shift 当前班次
     * @param configPlusShiftType 配置的加一班别
     * @param scheduleType 排程类型
     * @param plannedRepairFixedQty 物理机台维修前的固定量上限
     * @param normalProductionStart 新增物料首次正常生产起点，首检或未知时为空
     * @return 扣减后的班次最大计划量
     */
    public static int resolveShiftCapacityWithDowntime(List<MdmDevicePlanShut> devicePlanShutList,
            List<MachineCleaningWindowDTO> cleaningWindowList, List<MachineMaintenanceWindowDTO> maintenanceWindowList,
            String machineCode, Date windowStartTime, Date windowEndTime, int shiftCapacity, int lhTimeSeconds,
            int mouldQty, long shiftDurationSeconds, int dryIceLossQty, int dryIceDurationHours, LhShiftConfigVO shift,
            String configPlusShiftType, String scheduleType, int plannedRepairFixedQty, Date normalProductionStart) {
        int actualShiftCapacity = resolveActualShiftPlanQty(
                shiftCapacity, shift, configPlusShiftType, scheduleType);
        // 喷砂后的正常生产按标准班长折算，不能把被门禁截短的窗口当成一个完整班次。
        long productionDurationSeconds = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                cleaningWindowList, windowStartTime, windowEndTime).isEmpty()
                ? shiftDurationSeconds : resolveShiftDurationSeconds(shift);
        MachineMaintenanceWindowDTO repair = findContinuationRecoveryWindow(maintenanceWindowList, cleaningWindowList,
                machineCode, shift, scheduleType, normalProductionStart);
        if (repair != null) {
            if (ScheduleTypeEnum.NEW_SPEC.getCode().equals(scheduleType)) {
                windowStartTime = later(windowStartTime, normalProductionStart);
            }
            return resolveRepairProduction(devicePlanShutList, cleaningWindowList, maintenanceWindowList, repair,
                    machineCode, windowStartTime, windowEndTime, actualShiftCapacity, lhTimeSeconds, mouldQty,
                    repair.getPrecisionPlanFixedQty() == null ? productionDurationSeconds : resolveShiftDurationSeconds(shift),
                    plannedRepairFixedQty, Integer.MAX_VALUE).quantity;
        }
        // 实际开产已抬到预热结束后时，仍按完整班次识别05约束，避免从15:30计算又向上补模。
        boolean repairCapacityConstrained = Objects.nonNull(shift) && isPlannedRepairAffectingCapacity(
                maintenanceWindowList, machineCode, shift.getShiftStartDateTime(), shift.getShiftEndDateTime())
                && Objects.isNull(resolveFixedQtyRepairStart(devicePlanShutList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime));
        int capacity = resolveShiftCapacityWithDowntime(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                machineCode, windowStartTime, windowEndTime, actualShiftCapacity, lhTimeSeconds, mouldQty,
                productionDurationSeconds, dryIceLossQty, dryIceDurationHours, plannedRepairFixedQty,
                repairCapacityConstrained);
        return repairCapacityConstrained ? normalizeRepairCapacityQty(capacity, mouldQty) : capacity;
    }

    /**
     * 查找普通续作恢复班内的精度或维修窗口，使试算、分配与回裁共用连续生产段。
     *
     * @param windows 当前机台的维护窗口
     * @param cleaning 清洗及已归属的计件首检窗口
     * @param machineCode 运行机台
     * @param shift 完整班次
     * @param scheduleType 排程类型
     * @return 需要分段核算的维护窗口，无需分段时为空
     */
    public static MachineMaintenanceWindowDTO findContinuationRecoveryWindow(List<MachineMaintenanceWindowDTO> windows,
            List<MachineCleaningWindowDTO> cleaning, String machineCode, LhShiftConfigVO shift, String scheduleType) {
        return findContinuationRecoveryWindow(windows, cleaning, machineCode, shift, scheduleType, null);
    }

    /**
     * 按维修前的正常生产身份识别同班复产，精度仍只适用于普通续作。
     *
     * @param windows 当前机台的维护窗口
     * @param cleaning 清洗及计件首检窗口
     * @param machineCode 运行侧机台
     * @param shift 实际班次
     * @param scheduleType 原结果类型
     * @param normalProductionStart 新增物料的正常生产起点，未知时为空
     * @return 需要分段核算的维护窗口，未命中时为空
     */
    public static MachineMaintenanceWindowDTO findContinuationRecoveryWindow(List<MachineMaintenanceWindowDTO> windows,
            List<MachineCleaningWindowDTO> cleaning, String machineCode, LhShiftConfigVO shift,
            String scheduleType, Date normalProductionStart) {
        MachineMaintenanceWindowDTO repair = findSameShiftContinuationRepair(windows, machineCode, shift,
                scheduleType, normalProductionStart);
        if (repair != null || !ScheduleTypeEnum.CONTINUOUS.getCode().equals(scheduleType) || shift == null
                || shift.getShiftStartDateTime() == null || shift.getShiftEndDateTime() == null
                || CollectionUtils.isEmpty(windows)) {
            return repair;
        }
        for (MachineMaintenanceWindowDTO window : windows) {
            if (window == null || window.getPrecisionPlanFixedQty() == null || window.getMaintenanceStartTime() == null
                    || !StringUtils.equals(machineCode, window.getMachineCode())) {
                continue;
            }
            Date resume = window.getProductionResumeTime();
            // 已分配的喷砂计件首检由原组合规则独立计数，不能当作普通硫化周期裁掉。
            if (resume != null && resume.after(shift.getShiftStartDateTime()) && resume.before(shift.getShiftEndDateTime())
                    && CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(cleaning,
                            shift.getShiftStartDateTime(), shift.getShiftEndDateTime()).isEmpty()) {
                return window;
            }
        }
        return null;
    }

    /**
     * 找出来源早班内完成预热且允许原料续作的独立维修。
     *
     * @param windows 已按机台和当前结果投影的维护窗口
     * @param machineCode 运行侧机台
     * @param shift 来源早班
     * @param scheduleType 排程类型
     * @return 同班可复产的维修窗口，未命中时为空
     */
    public static MachineMaintenanceWindowDTO findSameShiftContinuationRepair(
            List<MachineMaintenanceWindowDTO> windows, String machineCode, LhShiftConfigVO shift, String scheduleType) {
        return findSameShiftContinuationRepair(windows, machineCode, shift, scheduleType, null);
    }

    /**
     * 找出来源早班内完成预热且允许原料续作的独立维修。
     *
     * @param windows 已按机台和当前结果投影的维护窗口
     * @param machineCode 运行侧机台
     * @param shift 来源早班
     * @param scheduleType 排程类型
     * @param normalProductionStart 新增物料的正常生产起点，首检或未知时为空
     * @return 同班可复产的维修窗口，未命中时为空
     */
    public static MachineMaintenanceWindowDTO findSameShiftContinuationRepair(
            List<MachineMaintenanceWindowDTO> windows, String machineCode, LhShiftConfigVO shift,
            String scheduleType, Date normalProductionStart) {
        boolean continuous = ScheduleTypeEnum.CONTINUOUS.getCode().equals(scheduleType);
        boolean newProduction = ScheduleTypeEnum.NEW_SPEC.getCode().equals(scheduleType) && normalProductionStart != null;
        // 维修固定量只登记到来源早班，新增候选的其他班次可直接跳过窗口扫描。
        if (CollectionUtils.isEmpty(windows) || shift == null || (!continuous && !newProduction)
                || (newProduction && shift.resolveShiftTypeEnum() != ShiftEnum.MORNING_SHIFT)
                || shift.getShiftStartDateTime() == null || shift.getShiftEndDateTime() == null) {
            return null;
        }
        for (MachineMaintenanceWindowDTO window : windows) {
            if (window != null && LhPlannedRepairResolver.PLANNED_REPAIR_CAPACITY_WINDOW_TYPE.equals(window.getMaintenanceType())
                    && !window.isRepairCombinedWithSwitch() && window.getProductionResumeTime() != null
                    && window.getMaintenanceStartTime() != null
                    && (continuous || normalProductionStart.before(window.getMaintenanceStartTime()))
                    && window.getRepairFixedQtyShiftWindowMap().containsKey(shift.getShiftStartDateTime())
                    && window.getProductionResumeTime().after(shift.getShiftStartDateTime())
                    && window.getProductionResumeTime().before(shift.getShiftEndDateTime())
                    && StringUtils.equals(LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode),
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(window.getMachineCode()))) {
                return window;
            }
        }
        return null;
    }

    /**
     * 记录同班续作按实际可生产段承接的数量和起止时刻。
     */
    @Value
    public static class RepairShiftProduction {
        /**
         * 两段合计实际可承接数量。
         */
        int quantity;
        /**
         * 实际分配到维修前的数量。
         */
        int beforeQty;
        /**
         * 首个有量生产段的起点。
         */
        Date start;
        /**
         * 最后一段实际分配数量的完成点。
         */
        Date end;
    }

    /**
     * 先分配维护前允许的产量，再在恢复后的各连续可生产段内按完整周期分配；本方法只试算。
     *
     * @param stops 生效设备停机
     * @param cleaning 当前生产链的清洗窗口
     * @param maintenance 合并维修预热和其他维护的窗口
     * @param repair 限制本班续作的维修或精度窗口
     * @param machineCode 当前运行侧机台
     * @param start 班内可用起点
     * @param end 班内可用终点
     * @param capacity 未经需求回裁的班产
     * @param lhSeconds 实际硫化周期秒数
     * @param mouldQty 运行模数
     * @param durationSeconds 整班秒数
     * @param fixedQty 整机维修前上限
     * @param target 本次分配上限，试算容量时取最大整数
     * @return 当前需求对应的数量和首末生产时刻
     */
    public static RepairShiftProduction resolveRepairProduction(List<MdmDevicePlanShut> stops,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            MachineMaintenanceWindowDTO repair, String machineCode, Date start, Date end,
            int capacity, int lhSeconds, int mouldQty, long durationSeconds, int fixedQty, int target) {
        if (start == null || end == null || !start.before(end) || target <= 0) {
            return new RepairShiftProduction(0, 0, null, start);
        }
        Date beforeEnd = earlier(end, repair.getMaintenanceStartTime());
        int beforeCapacity = resolveShiftCapacityWithDowntime(stops, cleaning, maintenance, machineCode,
                start, beforeEnd, capacity, lhSeconds, mouldQty, durationSeconds, 0, 0, fixedQty);
        int beforeQty = Math.min(target, beforeCapacity);
        Date firstStart = beforeQty > 0 ? start : null;
        Date lastEnd = beforeQty > 0 ? resolveShiftPlanEndTime(stops, cleaning, maintenance, machineCode,
                start, beforeEnd, beforeQty, beforeCapacity) : start;
        RepairShiftProduction after = resolveWholeCycleProduction(stops, cleaning, maintenance, machineCode,
                later(start, repair.getProductionResumeTime()), end, capacity, lhSeconds, mouldQty,
                durationSeconds, target - beforeQty);
        return new RepairShiftProduction(beforeQty + after.quantity, beforeQty,
                beforeQty > 0 ? firstStart : after.start, after.quantity > 0 ? after.end : lastEnd);
    }

    /**
     * 按相互独立的可生产时段分配完整硫化周期。
     *
     * @param stops 实际停机
     * @param cleaning 清洗窗口
     * @param maintenance 维护窗口
     * @param machineCode 当前运行侧
     * @param start 最早生产时刻
     * @param end 最晚完成时刻
     * @param capacity 整班标准班产
     * @param lhSeconds 单模硫化周期
     * @param mouldQty 本侧实际模数
     * @param durationSeconds 整班时长
     * @param target 计划数量上限
     * @return 可完成数量及首末生产时间
     */
    private static RepairShiftProduction resolveWholeCycleProduction(List<MdmDevicePlanShut> stops,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            String machineCode, Date start, Date end, int capacity, int lhSeconds, int mouldQty,
            long durationSeconds, int target) {
        if (!start.before(end) || target <= 0 || lhSeconds <= 0 || mouldQty <= 0) {
            return new RepairShiftProduction(0, 0, null, start);
        }
        Date cursor = start;
        int quantity = 0;
        Date firstStart = null;
        Date lastEnd = start;
        // 一模必须在同一连续时段内硫化完成，其他停机前后的不足一模时间不能拼接。
        List<Date[]> downtime = collectMergedDowntimeIntervals(stops, cleaning, maintenance, machineCode, cursor, end);
        downtime.add(new Date[]{end, end});
        for (Date[] interval : downtime) {
            long seconds = (interval[0].getTime() - cursor.getTime()) / 1000L;
            int available = resolveShiftCapacity(capacity, lhSeconds, mouldQty, durationSeconds, seconds, true);
            long cycles = Math.min(seconds / lhSeconds, available / mouldQty);
            int allocated = (int) Math.min((long) target - quantity, cycles * mouldQty);
            if (allocated > 0) {
                long usedCycles = ((long) allocated + mouldQty - 1) / mouldQty;
                long usedSeconds = usedCycles * lhSeconds;
                if (capacity > 0 && durationSeconds > 0) {
                    usedSeconds = Math.max(usedSeconds,
                            (usedCycles * mouldQty * durationSeconds + capacity - 1) / capacity);
                }
                if (firstStart == null) {
                    firstStart = cursor;
                }
                lastEnd = new Date(cursor.getTime() + usedSeconds * 1000L);
                quantity += allocated;
                if (quantity == target) {
                    break;
                }
            }
            cursor = interval[1];
        }
        return new RepairShiftProduction(quantity, 0, firstStart, lastEnd);
    }

    /**
     * 计算绑定维修节点的原物料在该节点前可完成的完整周期。
     *
     * @param stops 生效停机窗口
     * @param cleaning 生效清洗窗口
     * @param maintenance 生效维护窗口
     * @param context 排程参数和班产配置
     * @param result 前料运行侧结果
     * @param shift 真实班次
     * @param start 最早生产时刻
     * @param end 最晚可生产时刻
     * @param target 待分配或已分配数量上限
     * @return 节点前可完成的真实数量及起止时间
     */
    public static RepairShiftProduction resolvePlannedRepairEndingProduction(List<MdmDevicePlanShut> stops,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            LhScheduleContext context, LhScheduleResult result, LhShiftConfigVO shift, Date start, Date end, int target) {
        int shiftCapacity = resolveActualShiftPlanQty(result.getSingleMouldShiftQty() == null ? 0 : result.getSingleMouldShiftQty(),
                shift, resolveOddShiftCapacityPlusShiftType(context), result.getScheduleType());
        RepairShiftProduction production = resolveWholeCycleProduction(stops, cleaning, maintenance, result.getLhMachineCode(),
                start, earlier(end, result.getPlannedRepairEndingTime()), shiftCapacity,
                Objects.isNull(result.getLhTime()) ? 0 : result.getLhTime(),
                Objects.isNull(result.getMouldQty()) ? 0 : result.getMouldQty(), resolveShiftDurationSeconds(shift), target);
        return new RepairShiftProduction(production.quantity, production.quantity, production.start, production.end);
    }

    /**
     * 判断指定容量区间是否受05维修或维修预热影响，其他维护及06故障保持原数量规则。
     *
     * @param windows 当前机台的公共容量窗口
     * @param machineCode 当前运行侧机台
     * @param startTime 容量区间开始
     * @param endTime 容量区间结束
     * @return 05不可生产区间与容量区间存在交集时为true
     */
    private static boolean isPlannedRepairAffectingCapacity(List<MachineMaintenanceWindowDTO> windows,
            String machineCode, Date startTime, Date endTime) {
        if (CollectionUtils.isEmpty(windows) || Objects.isNull(startTime) || Objects.isNull(endTime)) {
            return false;
        }
        String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        return windows.stream().filter(Objects::nonNull)
                .filter(window -> StringUtils.equals(LhPlannedRepairResolver.PLANNED_REPAIR_CAPACITY_WINDOW_TYPE,
                        window.getMaintenanceType()))
                .filter(window -> StringUtils.equals(physicalMachineCode,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(window.getMachineCode())))
                .anyMatch(window -> Objects.nonNull(window.getMaintenanceStartTime())
                        && Objects.nonNull(window.getProductionResumeTime())
                        && window.getMaintenanceStartTime().before(endTime)
                        && window.getProductionResumeTime().after(startTime));
    }

    /**
     * 将维修影响的实际容量向下归整到完整模数，禁止为凑整而突破净生产时间。
     *
     * @param capacity 按有效生产时间折算的容量
     * @param mouldQty 当前实际模数
     * @return 不超过原容量的完整模数产量
     */
    private static int normalizeRepairCapacityQty(int capacity, int mouldQty) {
        int resolvedMouldQty = resolveMachineMouldQty(mouldQty);
        return Math.max(0, capacity) / resolvedMouldQty * resolvedMouldQty;
    }

    /**
     * 解析维修当天早班的维修起点。现代容量窗口携带完整早班边界，残班也不能再次按普通班产排满。
     * @param stops 普通设备停机
     * @param windows 公共容量窗口
     * @param machineCode 当前机台
     * @param start 计算起点
     * @param end 计算终点
     * @return 当前窗口受05固定量限制时的维修开始，否则为空
     */
    private static Date resolveFixedQtyRepairStart(List<MdmDevicePlanShut> stops,
            List<MachineMaintenanceWindowDTO> windows, String machineCode, Date start, Date end) {
        return LhPlannedRepairResolver.resolveFixedQtyRepairStart(stops, windows, machineCode, start, end);
    }

    /**
     * 故障只扣原产出区间内的时间比例，不顺延首检、清洗或补偿到其他班次。
     * @param context 排程上下文
     * @param machineCode 运行态机台
     * @param start 原产出区间开始
     * @param end 原产出区间结束
     * @param quantity 原数量
     * @return 扣除故障覆盖时间后的数量
     */
    public static int resolveFaultAdjustedQty(LhScheduleContext context, String machineCode,
            Date start, Date end, int quantity) {
        return resolveFaultAdjustedQty(LhTemporaryFaultService.resolveCapacityWindows(context, machineCode),
                start, end, quantity);
    }

    /**
     * 用公共区间并集扣除故障时间，不对重叠的多个故障重复扣减。
     * @param windows 仅计算使用的容量窗口
     * @param start 原产出开始
     * @param end 原产出结束
     * @param quantity 原产量
     * @return 向下取整的合法产量，无故障时保持原值
     */
    private static int resolveFaultAdjustedQty(List<MachineMaintenanceWindowDTO> windows,
            Date start, Date end, int quantity) {
        if (quantity <= 0 || Objects.isNull(start) || Objects.isNull(end) || !start.before(end)) {
            return Math.max(0, quantity);
        }
        List<MachineMaintenanceWindowDTO> faults = new ArrayList<>(4);
        if (!CollectionUtils.isEmpty(windows)) {
            for (MachineMaintenanceWindowDTO window : windows) {
                if (Objects.nonNull(window) && StringUtils.equals(LhTemporaryFaultService.FAULT_CAPACITY_WINDOW_TYPE,
                        window.getMaintenanceType())) {
                    faults.add(window);
                }
            }
        }
        long unavailableMillis = 0L;
        for (Date[] interval : collectMergedMaintenanceIntervals(faults, start, end)) {
            unavailableMillis += interval[1].getTime() - interval[0].getTime();
        }
        long durationMillis = end.getTime() - start.getTime();
        return (int) ((long) quantity * (durationMillis - unavailableMillis) / durationMillis);
    }

    /**
     * 查询原生产区间中未被故障覆盖的秒数，仅用于最终禁产校验。
     * @param context 排程上下文
     * @param machineCode 机台
     * @param start 原区间开始
     * @param end 原区间结束
     * @return 可生产秒数，重叠故障仅扣一次
     */
    public static long resolveFaultFreeSeconds(LhScheduleContext context, String machineCode, Date start, Date end) {
        return resolveNetProductiveSeconds(java.util.Collections.emptyList(), java.util.Collections.emptyList(),
                LhTemporaryFaultService.resolveCapacityWindows(context, machineCode), machineCode, start, end);
    }

    /**
     * 喷砂首检的产量与容量、完工时间共用同一故障扣减口径，原清洗及首检窗口不变。
     * @param context 排程上下文
     * @param window 已安排的喷砂窗口
     * @return 故障扣减后的首检量
     */
    public static int resolveSandBlastInspectionQty(LhScheduleContext context, MachineCleaningWindowDTO window) {
        return resolveSandBlastInspectionQty(
                LhTemporaryFaultService.resolveCapacityWindows(context, window.getLhCode()), window);
    }

    /**
     * 按喷砂实际首检区间扣减故障影响，组合等待不占用首检时长。
     *
     * @param windows 当前场景容量窗口
     * @param window 已安排唯一首检的喷砂窗口
     * @return 故障扣减后的首检条数
     */
    private static int resolveSandBlastInspectionQty(List<MachineMaintenanceWindowDTO> windows,
            MachineCleaningWindowDTO window) {
        return resolveFaultAdjustedQty(windows,
                MachineCleaningOverlapUtil.resolveSandBlastInspectionStartTime(window), window.getReadyTime(),
                window.getSandBlastFirstInspectionQty());
    }

    /**
     * 构造包含计划性维修预热占用的容量计算窗口。
     * <p>真实精度保养窗口保持原列表不变；计划性维修窗口仅作为本次产能与时间推进的临时入参。
     * 相邻或重叠的 05 维修会先合并，再仅在最终维修结束后追加一次 SYS0307009 预热，避免重复扣减。</p>
     *
     * @param context 排程上下文，用于读取 SYS0307009 预热配置
     * @param devicePlanShutList 设备停机计划
     * @param machineCode 机台编号
     * @param maintenanceWindowList 机台已有精度保养窗口
     * @return 精度保养窗口与计划性维修容量窗口的新列表，不修改原列表
     */
    public static List<MachineMaintenanceWindowDTO> resolveCapacityMaintenanceWindowList(
            LhScheduleContext context,
            List<MdmDevicePlanShut> devicePlanShutList,
            String machineCode,
            List<MachineMaintenanceWindowDTO> maintenanceWindowList) {
        int sourceSize = CollectionUtils.isEmpty(maintenanceWindowList) ? 0 : maintenanceWindowList.size();
        List<MachineMaintenanceWindowDTO> capsuleReplacementWindowList =
                resolveCapsuleReplacementCapacityWindowList(context, machineCode);
        List<MachineMaintenanceWindowDTO> capacityWindowList = new ArrayList<>(
                sourceSize + capsuleReplacementWindowList.size() + 2);
        if (!CollectionUtils.isEmpty(maintenanceWindowList)) {
            // 容量预演使用独立窗口，禁止临时裁剪回写实际安排（尤其首检恢复边界）。
            maintenanceWindowList.stream().filter(Objects::nonNull)
                    .map(MachineMaintenanceWindowDTO::copy).forEach(capacityWindowList::add);
        }
        capacityWindowList.addAll(resolvePlannedRepairCapacityWindowList(
                context, devicePlanShutList, machineCode));
        // 换胶囊只作为产能和时间推进的运行态占用，不写入机台保养列表，避免污染精度业务。
        capacityWindowList.addAll(capsuleReplacementWindowList);
        // 06仅适配为计算区间，不写入机台精度列表、不抬高换模或清洗的就绪时间。
        capacityWindowList.addAll(LhTemporaryFaultService.resolveCapacityWindows(context, machineCode));
        return capacityWindowList;
    }

    /**
     * 校验明确归属的精度首检产能时，临时副本仍保留保养、上胶囊预热及首检前等待。
     * 首检本身由首检分摊计划占用；实际窗口与普通生产容量仍保留完整维护加首检区间。
     * @param context 上下文
     * @param machineCode 机台
     * @param maintenanceWindows 实际维护窗口
     * @param precisionPlanId 已归属本次首检的有效计划主键
     * @return 仅本次首检容量校验使用的独立窗口
     */
    public static List<MachineMaintenanceWindowDTO> resolvePrecisionInspectionCapacityWindows(
            LhScheduleContext context, String machineCode,
            List<MachineMaintenanceWindowDTO> maintenanceWindows, Long precisionPlanId) {
        List<MachineMaintenanceWindowDTO> windows = resolveCapacityMaintenanceWindowList(
                context, context.getDevicePlanShutList(), machineCode, maintenanceWindows);
        if (Objects.nonNull(precisionPlanId)) {
            windows.stream().filter(MachineMaintenanceWindowDTO::isEquipmentPlanManaged)
                    .filter(window -> Objects.equals(precisionPlanId, window.getPrecisionPlanId()))
                    .forEach(window -> window.setProductionResumeTime(window.getFirstInspectionStartTime()));
        }
        return windows;
    }

    /**
     * 将换胶囊运行态时间事件转换为容量计算窗口。
     *
     * <p>容量工具沿用既有“保养窗口不可生产区间”并集算法，因此仅在本方法临时适配为
     * {@link MachineMaintenanceWindowDTO}。该临时对象不会写回机台，也不会传入结果保养摘要链路。</p>
     *
     * @param context 排程上下文
     * @param machineCode 机台编号
     * @return 当前物理机台的换胶囊容量窗口
     */
    public static List<MachineMaintenanceWindowDTO> resolveCapsuleReplacementCapacityWindowList(
            LhScheduleContext context, String machineCode) {
        List<MachineMaintenanceWindowDTO> capacityWindowList = new ArrayList<MachineMaintenanceWindowDTO>();
        if (Objects.isNull(context) || StringUtils.isEmpty(machineCode)
                || CollectionUtils.isEmpty(context.getCapsuleReplacementTimeWindowMap())) {
            return capacityWindowList;
        }
        String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        for (CapsuleReplacementTimeWindowDTO replacementWindow
                : context.getCapsuleReplacementTimeWindowMap().values()) {
            if (Objects.isNull(replacementWindow)
                    || !StringUtils.equals(physicalMachineCode, replacementWindow.getPhysicalMachineCode())
                    || Objects.isNull(replacementWindow.getReplacementStartTime())
                    || Objects.isNull(replacementWindow.getReplacementEndTime())
                    || !replacementWindow.getReplacementStartTime().before(replacementWindow.getReplacementEndTime())) {
                continue;
            }
            MachineMaintenanceWindowDTO capacityWindow = new MachineMaintenanceWindowDTO();
            capacityWindow.setMachineCode(machineCode);
            capacityWindow.setMaintenanceType(CAPSULE_REPLACEMENT_CAPACITY_WINDOW_TYPE);
            capacityWindow.setMaintenanceStartTime(replacementWindow.getReplacementStartTime());
            capacityWindow.setMaintenanceEndTime(replacementWindow.getReplacementEndTime());
            capacityWindow.setProductionResumeTime(replacementWindow.getReplacementEndTime());
            capacityWindow.setTriggerReason("换胶囊时间占用");
            capacityWindowList.add(capacityWindow);
        }
        return capacityWindowList;
    }

    /**
     * 解析机台在换胶囊时间事件后的最早可用时间。
     *
     * <p>仅当当前机台就绪时间已经进入换胶囊窗口时后延到窗口结束；尚未到达窗口的切换时间
     * 仍由后续产能时间轴判断，避免提前阻断本可在换胶囊前完成的生产。</p>
     *
     * @param context 排程上下文
     * @param machineCode 机台编号
     * @param baseReadyTime 既有规则计算出的机台就绪时间
     * @return 合并换胶囊时间窗口后的机台最早可用时间
     */
    public static Date resolveCapsuleReplacementReadyTime(LhScheduleContext context,
                                                           String machineCode,
                                                           Date baseReadyTime) {
        if (Objects.isNull(baseReadyTime)) {
            return null;
        }
        Date resolvedReadyTime = baseReadyTime;
        for (MachineMaintenanceWindowDTO replacementWindow
                : resolveCapsuleReplacementCapacityWindowList(context, machineCode)) {
            Date replacementStartTime = replacementWindow.getMaintenanceStartTime();
            Date replacementEndTime = replacementWindow.getProductionResumeTime();
            if (Objects.nonNull(replacementStartTime) && Objects.nonNull(replacementEndTime)
                    && !resolvedReadyTime.before(replacementStartTime)
                    && resolvedReadyTime.before(replacementEndTime)) {
                resolvedReadyTime = replacementEndTime;
            }
        }
        return resolvedReadyTime;
    }

    /**
     * 构造指定机台的计划性维修容量窗口。
     * <p>窗口开始时间为真实维修开始，结束时间为真实维修结束，最早恢复时间为维修结束加
     * SYS0307009。调用方可将该列表用于班次产能扣减和最终结果时间对齐，但不得挂入机台
     * maintenanceWindowList，避免误生成精度保养摘要、额度与回填记录。</p>
     *
     * @param context 排程上下文，用于读取 SYS0307009 预热配置
     * @param devicePlanShutList 设备停机计划
     * @param machineCode 机台编号
     * @return 已按真实维修区间合并的容量计算窗口
     */
    public static List<MachineMaintenanceWindowDTO> resolvePlannedRepairCapacityWindowList(
            LhScheduleContext context,
            List<MdmDevicePlanShut> devicePlanShutList,
            String machineCode) {
        return LhPlannedRepairResolver.resolveCapacityWindows(context, devicePlanShutList, machineCode);
    }

    /**
     * 计算 SKU 切换命中计划性维修后的最早开产时间。
     * <p>只处理“上一段生产尚未跨过维修恢复点，且本次切换完成前已经命中维修”的窗口。
     * 切换与05真实重叠时，组合总时长覆盖预热和首检，取维修原始结束与切换完成的较晚值；
     * 非相交维修继续使用独立预热恢复边界，不额外增加首检等待小时。</p>
     *
     * @param context 排程上下文，用于读取 SYS0307009 预热配置
     * @param devicePlanShutList 设备停机计划
     * @param machineCode 机台编号
     * @param previousProductionEndTime 切换前机台上一段生产结束时间
     * @param switchStartTime 按现有规则分配的切换开始时间
     * @param switchEndTime 按现有换模或换活字块时长计算出的切换完成时间
     * @return 当前维修组合的准备完成时间；未命中时返回切换自身完成时间
     */
    public static Date resolvePlannedRepairProductionReadyTime(
            LhScheduleContext context,
            List<MdmDevicePlanShut> devicePlanShutList,
            String machineCode,
            Date previousProductionEndTime,
            Date switchStartTime,
            Date switchEndTime) {
        return LhRepairOverlapResolver.resolveSwitch(context, devicePlanShutList, machineCode,
                previousProductionEndTime, switchStartTime, switchEndTime).getProductionNotBefore();
    }

    /**
     * 判断当前 SKU 切换是否命中尚未消费的计划性维修窗口。
     * 与恢复时间兼容入口委托同一解析，零预热时也保留真实命中。
     *
     * @param context 排程上下文
     * @param devicePlanShutList 实际停机列表
     * @param machineCode 运行侧机台
     * @param previousProductionEndTime 前序生产结束时间
     * @param switchStartTime 当前切换开始
     * @param switchEndTime 当前切换自身完成
     * @return 当前切换是否真实命中维修
     */
    public static boolean isPlannedRepairAffectingSwitch(
            LhScheduleContext context,
            List<MdmDevicePlanShut> devicePlanShutList,
            String machineCode,
            Date previousProductionEndTime,
            Date switchStartTime,
            Date switchEndTime) {
        return LhRepairOverlapResolver.resolveSwitch(context, devicePlanShutList, machineCode,
                previousProductionEndTime, switchStartTime, switchEndTime).isPlannedRepairAffectingSwitch();
    }

    /**
     * 双模及多模残班统一向上收敛到模台数整数倍。
     *
     * @param qty 当前计划量
     * @param mouldQty 模台数
     * @param shouldNormalize 是否属于残班/扣量场景
     * @return 收敛后的计划量
     */
    public static int normalizeQtyToMouldMultiple(int qty, int mouldQty, boolean shouldNormalize) {
        if (!shouldNormalize || qty <= 0) {
            return qty;
        }
        int resolvedMouldQty = resolveMachineMouldQty(mouldQty);
        if (resolvedMouldQty <= 1) {
            return qty;
        }
        if (qty < resolvedMouldQty) {
            return 0;
        }
        return ((qty + resolvedMouldQty - 1) / resolvedMouldQty) * resolvedMouldQty;
    }

    /**
     * 按模台数向上收敛目标量。
     * <p>用于收尾目标量等业务目标口径，双模/多模即使尾量小于模台数也需要保留一模，不沿用残班归零语义。</p>
     *
     * @param qty 当前目标量
     * @param mouldQty 模台数
     * @return 向上收敛后的目标量
     */
    public static int roundUpQtyToMouldMultiple(int qty, int mouldQty) {
        if (qty <= 0) {
            return qty;
        }
        int resolvedMouldQty = resolveMachineMouldQty(mouldQty);
        if (resolvedMouldQty <= 1) {
            return qty;
        }
        return ((qty + resolvedMouldQty - 1) / resolvedMouldQty) * resolvedMouldQty;
    }

    /**
     * 统一收敛班次实际落点计划量，避免双模残班落成奇数；奇数向上收敛到模台数整数倍。
     *
     * @param allocationQty 当前拟分配计划量
     * @param shiftMaxQty 当前班次最大可排量
     * @param mouldQty 模台数
     * @return 收敛后的班次计划量
     */
    public static int normalizeAllocatedShiftQty(int allocationQty, int shiftMaxQty, int mouldQty) {
        return normalizeQtyToMouldMultiple(allocationQty, mouldQty, allocationQty < shiftMaxQty);
    }

    /**
     * 计算班次内当前计划量对应的实际结束时间。
     * <p>这里不是简单按“班次内占比”直接推时刻，而是先把计划量换算成所需净生产秒数，再把停机/清洗空档顺延进去。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param effectiveStartTime 班次实际开产时间
     * @param shiftEndTime 班次结束时间
     * @param allocationQty 当前班次分配量
     * @param shiftMaxQty 当前班次最大可排量
     * @return 实际结束时间
     */
    public static Date resolveShiftPlanEndTime(List<MdmDevicePlanShut> devicePlanShutList,
                                               List<MachineCleaningWindowDTO> cleaningWindowList,
                                               String machineCode,
                                               Date effectiveStartTime,
                                               Date shiftEndTime,
                                               int allocationQty,
                                               int shiftMaxQty) {
        return resolveShiftPlanEndTime(devicePlanShutList, cleaningWindowList, null, machineCode,
                effectiveStartTime, shiftEndTime, allocationQty, shiftMaxQty);
    }

    /**
     * 计算班次内当前计划量对应的实际结束时间。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param effectiveStartTime 班次实际开产时间
     * @param shiftEndTime 班次结束时间
     * @param allocationQty 当前班次分配量
     * @param shiftMaxQty 当前班次最大可排量
     * @return 实际结束时间
     */
    public static Date resolveShiftPlanEndTime(List<MdmDevicePlanShut> devicePlanShutList,
                                               List<MachineCleaningWindowDTO> cleaningWindowList,
                                               List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                               String machineCode,
                                               Date effectiveStartTime,
                                               Date shiftEndTime,
                                               int allocationQty,
                                               int shiftMaxQty) {
        if (Objects.isNull(effectiveStartTime) || Objects.isNull(shiftEndTime) || allocationQty <= 0 || shiftMaxQty <= 0) {
            return effectiveStartTime;
        }
        Date repairStartTime = resolveFixedQtyRepairStart(
                devicePlanShutList, maintenanceWindowList, machineCode, effectiveStartTime, shiftEndTime);
        Date productionLimit = Objects.nonNull(repairStartTime) ? earlier(repairStartTime, shiftEndTime) : shiftEndTime;
        long netProductiveSeconds = resolveNetProductiveSeconds(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList, machineCode, effectiveStartTime, productionLimit);
        if (netProductiveSeconds <= 0) {
            return effectiveStartTime;
        }
        long requiredProductiveSeconds = BigDecimal.valueOf(allocationQty)
                .multiply(BigDecimal.valueOf(netProductiveSeconds))
                .divide(BigDecimal.valueOf(shiftMaxQty), 0, RoundingMode.UP)
                .longValue();
        Date completionTime = resolveCompletionTimeWithDowntimes(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList, machineCode, effectiveStartTime,
                requiredProductiveSeconds);
        // 维修开始班次固定量不按净生产秒数折算；其结果结束时间最多只能落到维修开始时刻。
        // 该校正只影响时间字段，不改变已受真实余量、日计划和胎胚库存约束的最终排产量。
        return Objects.nonNull(repairStartTime) && completionTime.after(repairStartTime)
                ? repairStartTime : completionTime;
    }

    /**
     * 将首检承接班次的实际起点同步到喷砂首检开始，正常首检时间轴不参与。
     * @param deviceStops 普通停机
     * @param cleaningWindows 本结果清洗窗口
     * @param maintenanceWindows 维护窗口
     * @param machineCode 机台
     * @param originalStart 原计算起点
     * @param windowEnd 班次计算终点
     * @param actualEnd 已计算的实际完工时间
     * @return 有清洗前生产则保留原起点，否则返回本次首检起点
     */
    public static Date resolveSandBlastShiftPlanStartTime(List<MdmDevicePlanShut> deviceStops,
            List<MachineCleaningWindowDTO> cleaningWindows, List<MachineMaintenanceWindowDTO> maintenanceWindows,
            String machineCode, Date originalStart, Date windowEnd, Date actualEnd) {
        for (MachineCleaningWindowDTO inspection : CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                cleaningWindows, originalStart, windowEnd)) {
            if (Objects.isNull(actualEnd) || actualEnd.before(inspection.getReadyTime())) {
                continue;
            }
            long beforeSeconds = resolveNetProductiveSeconds(deviceStops, cleaningWindows, maintenanceWindows,
                    machineCode, originalStart,
                    MachineCleaningOverlapUtil.resolveSandBlastInspectionStartTime(inspection));
            if (beforeSeconds <= 0) {
                return MachineCleaningOverlapUtil.resolveSandBlastInspectionStartTime(inspection);
            }
        }
        return originalStart;
    }

    /**
     * 使用实际机台班产及班次配置推导完工时间，同班维修按前段优先分配。
     *
     * @param deviceStops 普通停机
     * @param cleaningWindows 当前结果清洗窗口
     * @param maintenanceWindows 当前结果维护窗口
     * @param machineCode 运行机台
     * @param startTime 计算开始
     * @param endTime 计算结束
     * @param quantity 实际总量
     * @param capacity 原分配上限
     * @param context 参数上下文
     * @param result 班产与硫化周期来源
     * @param shift 标准班次
     * @return 真实完成时间
     */
    public static Date resolveShiftPlanEndTime(List<MdmDevicePlanShut> deviceStops,
            List<MachineCleaningWindowDTO> cleaningWindows, List<MachineMaintenanceWindowDTO> maintenanceWindows,
            String machineCode, Date startTime, Date endTime, int quantity, int capacity,
            LhScheduleContext context, LhScheduleResult result, LhShiftConfigVO shift) {
        Date repairEnding = result == null ? null : result.getPlannedRepairEndingTime();
        if (repairEnding != null && shift != null && startTime != null && endTime != null
                && shift.getShiftStartDateTime().before(repairEnding) && !shift.getShiftEndDateTime().before(repairEnding)) {
            return resolvePlannedRepairEndingProduction(deviceStops, cleaningWindows, maintenanceWindows, context,
                    result, shift, startTime, endTime, quantity).end;
        }
        MachineMaintenanceWindowDTO repair = result == null ? null : findContinuationRecoveryWindow(
                maintenanceWindows, cleaningWindows, machineCode, shift, result.getScheduleType(),
                result.getNormalProductionStartTime());
        if (repair != null) {
            return resolveRepairProductionForResult(deviceStops, cleaningWindows, maintenanceWindows, repair,
                    machineCode, startTime, endTime, quantity, context, result, shift).end;
        }
        // 其余班次沿用原完工时间口径。
        if (CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(cleaningWindows, startTime, endTime).isEmpty()) {
            return resolveShiftPlanEndTime(deviceStops, cleaningWindows, maintenanceWindows,
                    machineCode, startTime, endTime, quantity, capacity);
        }
        int baseCapacity = Objects.isNull(result.getSingleMouldShiftQty()) ? 0 : result.getSingleMouldShiftQty();
        int actualCapacity = resolveActualShiftPlanQty(baseCapacity, shift,
                resolveOddShiftCapacityPlusShiftType(context), result.getScheduleType());
        return resolveShiftPlanEndTime(deviceStops, cleaningWindows, maintenanceWindows, machineCode,
                startTime, endTime, quantity, capacity, actualCapacity,
                Objects.isNull(result.getLhTime()) ? 0 : result.getLhTime(),
                Objects.isNull(result.getMouldQty()) ? 0 : result.getMouldQty(), resolveShiftDurationSeconds(shift));
    }

    /**
     * 按续作结果的实际模数、班产及参数计算维修班次分段结果。
     *
     * @param stops 生效停机
     * @param cleaning 生效清洗窗口
     * @param maintenance 生效维修及保养窗口
     * @param repair 同班复产的维修
     * @param machineCode 运行侧机台
     * @param start 起排时刻
     * @param end 可用截止时刻
     * @param quantity 实际分配量
     * @param context 排程上下文
     * @param result 续作结果
     * @param shift 班次配置
     * @return 同班续作分段结果
     */
    public static RepairShiftProduction resolveRepairProductionForResult(List<MdmDevicePlanShut> stops,
            List<MachineCleaningWindowDTO> cleaning, List<MachineMaintenanceWindowDTO> maintenance,
            MachineMaintenanceWindowDTO repair, String machineCode, Date start, Date end, int quantity,
            LhScheduleContext context, LhScheduleResult result, LhShiftConfigVO shift) {
        int capacity = resolveActualShiftPlanQty(result.getSingleMouldShiftQty() == null ? 0 : result.getSingleMouldShiftQty(),
                shift, resolveOddShiftCapacityPlusShiftType(context), result.getScheduleType());
        FirstInspectionShiftAllocation inspection = null;
        if (ScheduleTypeEnum.NEW_SPEC.getCode().equals(result.getScheduleType())) {
            start = later(start, result.getNormalProductionStartTime());
            inspection = FirstInspectionQtyUtil.findQuantityAllocation(
                    context.getFirstInspectionResultPlanMap().get(result), shift.getShiftIndex());
        }
        // 回裁和保存读取班次合计，首检按冻结区间独立计量，余量才占用正式生产周期。
        int inspectionQty = inspection == null ? 0 : Math.min(quantity, inspection.getQuantity());
        Date repairEnding = result.getPlannedRepairEndingTime();
        boolean endingAtRepair = repairEnding != null && repairEnding.equals(repair.getMaintenanceStartTime());
        RepairShiftProduction normal = endingAtRepair
                ? resolvePlannedRepairEndingProduction(stops, cleaning, maintenance,
                        context, result, shift, start, end, quantity - inspectionQty)
                : resolveRepairProduction(stops, cleaning, maintenance, repair, machineCode, start, end, capacity,
                        result.getLhTime() == null ? 0 : result.getLhTime(), result.getMouldQty() == null ? 0 : result.getMouldQty(),
                        resolveShiftDurationSeconds(shift), context.getParamIntValue(
                                LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY, LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY),
                        quantity - inspectionQty);
        if (inspectionQty == 0) {
            return normal;
        }
        Date firstStart = normal.quantity == 0 ? inspection.getOverlapStartTime()
                : earlier(normal.start, inspection.getOverlapStartTime());
        Date lastEnd = normal.quantity == 0 ? inspection.getOverlapEndTime()
                : later(normal.end, inspection.getOverlapEndTime());
        return new RepairShiftProduction(normal.quantity + inspectionQty, normal.beforeQty + inspectionQty,
                firstStart, lastEnd);
    }

    /**
     * 按真实班产计算含喷砂首检的完工时间，其余场景保持原时间折算。
     * <p>首检量在首检完成时产出，正常数量才占用净生产时长。班产封顶、日计划或
     * 余量回裁不能降低单位时间产能，因此单独传入未回裁的班产及标准班长。</p>
     * @param devicePlanShutList 普通设备停机
     * @param cleaningWindowList 当前结果生效的清洗窗口
     * @param maintenanceWindowList 保养及维修预热窗口
     * @param machineCode 运行机台
     * @param effectiveStartTime 当前计算起点
     * @param shiftEndTime 当前计算终点
     * @param allocationQty 实际分配总量，包含首检
     * @param shiftMaxQty 原流程计算的分配上限
     * @param baseShiftCapacity 未经需求回裁的实际机台班产
     * @param lhTimeSeconds 硫化周期秒数
     * @param mouldQty 运行模数
     * @param shiftDurationSeconds 标准班次秒数
     * @return 实际完成时间
     */
    public static Date resolveShiftPlanEndTime(List<MdmDevicePlanShut> devicePlanShutList,
                                               List<MachineCleaningWindowDTO> cleaningWindowList,
                                               List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                               String machineCode, Date effectiveStartTime, Date shiftEndTime,
                                               int allocationQty, int shiftMaxQty,
                                               int baseShiftCapacity, int lhTimeSeconds, int mouldQty,
                                               long shiftDurationSeconds) {
        List<MachineCleaningWindowDTO> inspections = CleaningScheduleRuleUtil.resolveSandBlastInspectionWindows(
                cleaningWindowList, effectiveStartTime, shiftEndTime);
        if (CollectionUtils.isEmpty(inspections) || allocationQty <= 0 || shiftMaxQty <= 0
                || Objects.nonNull(resolveFixedQtyRepairStart(devicePlanShutList, maintenanceWindowList,
                        machineCode, effectiveStartTime, shiftEndTime))) {
            return resolveShiftPlanEndTime(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                    machineCode, effectiveStartTime, shiftEndTime, allocationQty, shiftMaxQty);
        }
        Date cursor = effectiveStartTime;
        int remainingQty = allocationQty;
        for (MachineCleaningWindowDTO inspection : inspections) {
            // 先完成首检前确实可生产的数量；默认中班场景该段为零，不能把首检当成正常生产。
            Date inspectionStart = MachineCleaningOverlapUtil.resolveSandBlastInspectionStartTime(inspection);
            long beforeSeconds = cursor.before(inspectionStart)
                    ? resolveNetProductiveSeconds(devicePlanShutList, cleaningWindowList, maintenanceWindowList,
                            machineCode, cursor, inspectionStart) : 0L;
            int beforeQty = resolveShiftCapacity(baseShiftCapacity, lhTimeSeconds, mouldQty,
                    shiftDurationSeconds, beforeSeconds);
            if (remainingQty <= beforeQty) {
                return resolveNormalProductionCompletion(devicePlanShutList, cleaningWindowList,
                        maintenanceWindowList, machineCode, cursor, inspectionStart, remainingQty,
                        baseShiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds);
            }
            remainingQty -= beforeQty;
            remainingQty -= Math.min(remainingQty, resolveSandBlastInspectionQty(maintenanceWindowList, inspection));
            cursor = inspection.getReadyTime();
            if (remainingQty <= 0) {
                return cursor;
            }
        }
        return resolveNormalProductionCompletion(devicePlanShutList, cleaningWindowList,
                maintenanceWindowList, machineCode, cursor, shiftEndTime, remainingQty,
                baseShiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds);
    }

    /**
     * 复用正常生产的原有产能及时间比例折算，首检数量不进入此方法。
     * @param deviceStops 普通停机
     * @param cleaningWindows 生效清洗窗口
     * @param maintenanceWindows 生效保养窗口
     * @param machineCode 机台
     * @param startTime 正常生产起点
     * @param endTime 正常生产窗口终点
     * @param quantity 正常生产条数
     * @param capacity 原始机台班产
     * @param lhSeconds 硫化周期
     * @param mouldQty 模数
     * @param durationSeconds 标准班长
     * @return 正常生产完成时间
     */
    private static Date resolveNormalProductionCompletion(List<MdmDevicePlanShut> deviceStops,
            List<MachineCleaningWindowDTO> cleaningWindows, List<MachineMaintenanceWindowDTO> maintenanceWindows,
            String machineCode, Date startTime, Date endTime, int quantity, int capacity, int lhSeconds,
            int mouldQty, long durationSeconds) {
        long productiveSeconds = resolveNetProductiveSeconds(deviceStops, cleaningWindows, maintenanceWindows,
                machineCode, startTime, endTime);
        int normalCapacity = resolveShiftCapacity(capacity, lhSeconds, mouldQty, durationSeconds, productiveSeconds);
        // 分母取未经总量封顶/需求回裁的正常产能，保持原单位时间产能和取整口径。
        return resolveShiftPlanEndTime(deviceStops, cleaningWindows, maintenanceWindows,
                machineCode, startTime, endTime, quantity, normalCapacity);
    }

    /**
     * 推导考虑计划停机空档后的完工时间。
     * <p>语义：生产只能在非停机时间推进，遇到停机窗口自动顺延。</p>
     *
     * @param devicePlanShutList 设备计划停机列表
     * @param machineCode 机台编号
     * @param productionStartTime 生产开始时间
     * @param productionSeconds 纯生产所需秒数（不含停机空档）
     * @return 完工时间
     */
    public static Date resolveCompletionTimeWithPlannedStops(List<MdmDevicePlanShut> devicePlanShutList,
                                                             String machineCode,
                                                             Date productionStartTime,
                                                             long productionSeconds) {
        if (Objects.isNull(productionStartTime)) {
            return null;
        }
        if (productionSeconds <= 0) {
            return productionStartTime;
        }
        if (CollectionUtils.isEmpty(devicePlanShutList) || StringUtils.isEmpty(machineCode)) {
            return new Date(productionStartTime.getTime() + productionSeconds * 1000L);
        }

        List<MdmDevicePlanShut> machineStops = new ArrayList<>();
        for (MdmDevicePlanShut planShut : LhInventoryPlanMatcher.matchStopPlans(devicePlanShutList, machineCode)) {
            if (Objects.isNull(planShut.getBeginDate())
                    || Objects.isNull(planShut.getEndDate())
                    || !planShut.getBeginDate().before(planShut.getEndDate())
                    || !planShut.getEndDate().after(productionStartTime)) {
                continue;
            }
            machineStops.add(planShut);
        }
        if (machineStops.isEmpty()) {
            return new Date(productionStartTime.getTime() + productionSeconds * 1000L);
        }
        machineStops.sort(Comparator.comparing(MdmDevicePlanShut::getBeginDate)
                .thenComparing(MdmDevicePlanShut::getEndDate));

        long remainingSeconds = productionSeconds;
        Date cursor = productionStartTime;
        for (MdmDevicePlanShut stop : machineStops) {
            Date stopStartTime = stop.getBeginDate();
            Date stopEndTime = stop.getEndDate();

            if (!cursor.before(stopEndTime)) {
                continue;
            }

            if (stopStartTime.after(cursor)) {
                long productiveSeconds = (stopStartTime.getTime() - cursor.getTime()) / 1000L;
                if (productiveSeconds >= remainingSeconds) {
                    return new Date(cursor.getTime() + remainingSeconds * 1000L);
                }
                if (productiveSeconds > 0) {
                    remainingSeconds -= productiveSeconds;
                    cursor = stopStartTime;
                }
            }

            if (cursor.before(stopEndTime)) {
                cursor = stopEndTime;
            }
        }

        return new Date(cursor.getTime() + remainingSeconds * 1000L);
    }

    /**
     * 推导考虑停机与清洗空档后的完工时间。
     * <p>语义与 {@link #resolveCompletionTimeWithPlannedStops(List, String, Date, long)} 一致，
     * 只是把清洗窗口也当作不可生产时间一起顺延。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param productionStartTime 生产开始时间
     * @param productionSeconds 纯生产所需秒数
     * @return 完工时间
     */
    public static Date resolveCompletionTimeWithDowntimes(List<MdmDevicePlanShut> devicePlanShutList,
                                                          List<MachineCleaningWindowDTO> cleaningWindowList,
                                                          String machineCode,
                                                          Date productionStartTime,
                                                          long productionSeconds) {
        return resolveCompletionTimeWithDowntimes(devicePlanShutList, cleaningWindowList, null, machineCode,
                productionStartTime, productionSeconds);
    }

    /**
     * 推导考虑停机、清洗与保养空档后的完工时间。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param productionStartTime 生产开始时间
     * @param productionSeconds 纯生产所需秒数
     * @return 完工时间
     */
    public static Date resolveCompletionTimeWithDowntimes(List<MdmDevicePlanShut> devicePlanShutList,
                                                          List<MachineCleaningWindowDTO> cleaningWindowList,
                                                          List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                          String machineCode,
                                                          Date productionStartTime,
                                                          long productionSeconds) {
        if (Objects.isNull(productionStartTime)) {
            return null;
        }
        if (productionSeconds <= 0) {
            return productionStartTime;
        }
        List<Date[]> downtimeIntervals = collectMergedDowntimeIntervals(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList, machineCode, productionStartTime, null);
        if (downtimeIntervals.isEmpty()) {
            return new Date(productionStartTime.getTime() + productionSeconds * 1000L);
        }

        long remainingSeconds = productionSeconds;
        Date cursor = productionStartTime;
        for (Date[] downtimeInterval : downtimeIntervals) {
            Date downtimeStartTime = downtimeInterval[0];
            Date downtimeEndTime = downtimeInterval[1];

            if (!cursor.before(downtimeEndTime)) {
                continue;
            }
            if (downtimeStartTime.after(cursor)) {
                long productiveSeconds = (downtimeStartTime.getTime() - cursor.getTime()) / 1000L;
                if (productiveSeconds >= remainingSeconds) {
                    return new Date(cursor.getTime() + remainingSeconds * 1000L);
                }
                if (productiveSeconds > 0) {
                    remainingSeconds -= productiveSeconds;
                    cursor = downtimeStartTime;
                }
            }
            if (cursor.before(downtimeEndTime)) {
                cursor = downtimeEndTime;
            }
        }
        return new Date(cursor.getTime() + remainingSeconds * 1000L);
    }

    /**
     * 计算指定时间窗内的停机与清洗重叠秒数。
     * <p>返回的是“所有不可生产区间并集”的总秒数，不会因为停机与清洗重叠而重复累计。</p>
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 重叠秒数
     */
    public static long resolveDowntimeOverlapSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                     List<MachineCleaningWindowDTO> cleaningWindowList,
                                                     String machineCode,
                                                     Date windowStartTime,
                                                     Date windowEndTime) {
        return resolveDowntimeOverlapSeconds(devicePlanShutList, cleaningWindowList, null, machineCode,
                windowStartTime, windowEndTime);
    }

    /**
     * 计算指定时间窗内的停机、清洗与保养重叠秒数。
     *
     * @param devicePlanShutList 设备停机计划
     * @param cleaningWindowList 清洗时间窗口
     * @param maintenanceWindowList 保养时间窗口
     * @param machineCode 机台编号
     * @param windowStartTime 时间窗开始时间
     * @param windowEndTime 时间窗结束时间
     * @return 重叠秒数
     */
    public static long resolveDowntimeOverlapSeconds(List<MdmDevicePlanShut> devicePlanShutList,
                                                     List<MachineCleaningWindowDTO> cleaningWindowList,
                                                     List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                     String machineCode,
                                                     Date windowStartTime,
                                                     Date windowEndTime) {
        List<Date[]> downtimeIntervals = collectMergedDowntimeIntervals(
                devicePlanShutList, cleaningWindowList, maintenanceWindowList, machineCode, windowStartTime, windowEndTime);
        return resolveIntervalDurationSeconds(downtimeIntervals);
    }

    private static int resolveCleaningLossQty(List<MachineCleaningWindowDTO> cleaningWindowList,
                                              List<Date[]> stopIntervals,
                                              Date windowStartTime,
                                              Date windowEndTime,
                                              int shiftCapacity,
                                              int lhTimeSeconds,
                                              int mouldQty,
                                              long shiftDurationSeconds) {
        if (CollectionUtils.isEmpty(cleaningWindowList)
                || Objects.isNull(windowStartTime)
                || Objects.isNull(windowEndTime)
                || !windowStartTime.before(windowEndTime)) {
            return 0;
        }
        int cleaningLossQty = 0;
        cleaningLossQty += resolveSandBlastLossQty(
                cleaningWindowList, stopIntervals, windowStartTime, windowEndTime,
                shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds);
        return cleaningLossQty;
    }

    private static long resolveDryIceAdjustedAvailableSeconds(List<MachineCleaningWindowDTO> cleaningWindowList,
                                                              List<Date[]> stopIntervals,
                                                              Date windowStartTime,
                                                              Date windowEndTime,
                                                              long availableSeconds) {
        if (availableSeconds <= 0 || CollectionUtils.isEmpty(cleaningWindowList)) {
            return Math.max(availableSeconds, 0L);
        }
        long dryIceOverlapSeconds = 0L;
        List<Date[]> dryIceIntervals = collectMergedCleaningIntervals(
                cleaningWindowList, CleaningTypeEnum.DRY_ICE.getCode(), windowStartTime, windowEndTime);
        for (Date[] dryIceInterval : dryIceIntervals) {
            long effectiveOverlapSeconds = resolveEffectiveCleaningOverlapSeconds(
                    dryIceInterval, stopIntervals, windowStartTime, windowEndTime);
            dryIceOverlapSeconds += Math.max(effectiveOverlapSeconds, 0L);
        }
        return Math.max(availableSeconds - dryIceOverlapSeconds, 0L);
    }

    private static long resolveMaintenanceAdjustedAvailableSeconds(List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                                   List<Date[]> stopIntervals,
                                                                   Date windowStartTime,
                                                                   Date windowEndTime,
                                                                   long availableSeconds) {
        if (availableSeconds <= 0 || CollectionUtils.isEmpty(maintenanceWindowList)) {
            return Math.max(availableSeconds, 0L);
        }
        long maintenanceOverlapSeconds = 0L;
        List<Date[]> maintenanceIntervals = collectMergedMaintenanceIntervals(
                maintenanceWindowList, windowStartTime, windowEndTime);
        for (Date[] maintenanceInterval : maintenanceIntervals) {
            long effectiveOverlapSeconds = resolveEffectiveCleaningOverlapSeconds(
                    maintenanceInterval, stopIntervals, windowStartTime, windowEndTime);
            maintenanceOverlapSeconds += Math.max(effectiveOverlapSeconds, 0L);
        }
        return Math.max(availableSeconds - maintenanceOverlapSeconds, 0L);
    }

    private static int resolveSandBlastLossQty(List<MachineCleaningWindowDTO> cleaningWindowList,
                                               List<Date[]> stopIntervals,
                                               Date windowStartTime,
                                               Date windowEndTime,
                                               int shiftCapacity,
                                               int lhTimeSeconds,
                                               int mouldQty,
                                               long shiftDurationSeconds) {
        int totalLossQty = 0;
        // 喷砂按“清洗重叠时长对应能生产多少条”来扣减，因此直接复用统一班产折算公式。
        List<Date[]> sandBlastIntervals = collectMergedCleaningIntervals(
                cleaningWindowList, CleaningTypeEnum.SAND_BLAST.getCode(), windowStartTime, windowEndTime);
        for (Date[] sandBlastInterval : sandBlastIntervals) {
            long effectiveOverlapSeconds = resolveEffectiveCleaningOverlapSeconds(
                    sandBlastInterval, stopIntervals, windowStartTime, windowEndTime);
            if (effectiveOverlapSeconds <= 0) {
                continue;
            }
            totalLossQty += resolveShiftCapacity(
                    shiftCapacity, lhTimeSeconds, mouldQty, shiftDurationSeconds, effectiveOverlapSeconds);
        }
        return totalLossQty;
    }

    /**
     * 用向上取整算法计算喷砂清洗损失量。
     * <p>公式化简后：单模损耗 = 单模班产 - ceil(单模班产 * 可用时间 / 班次时长)</p>
     *
     * @param shiftCapacity        班产
     * @param lhTimeSeconds        硫化周期（秒）
     * @param mouldQty             模台数
     * @param shiftDurationSeconds 班次总时长（秒）
     * @param overlapSeconds       喷砂与班次重叠的秒数
     * @return 损失量
     */
    private static int resolveSandBlastLossWithCeil(int shiftCapacity, int lhTimeSeconds, int mouldQty,
                                                     long shiftDurationSeconds, long overlapSeconds) {
        int resolvedMouldQty = resolveMachineMouldQty(mouldQty);
        int singleMouldCapacity = resolvedMouldQty > 1
                ? shiftCapacity / resolvedMouldQty : shiftCapacity;
        if (shiftDurationSeconds <= 0 || singleMouldCapacity <= 0) {
            return 0;
        }

        long availableSeconds = shiftDurationSeconds - overlapSeconds;
        if (availableSeconds <= 0) {
            return shiftCapacity;
        }

        // 单模损耗 = 单模班产 - ceil(单模班产 * 可用时间 / 班次时长)
        // 等价于 floor((班次时长 - ceil条数/单模班产*班次时长) / 班次时长 * 单模班产)，一步到位避免分步误差
        BigDecimal rawItems = BigDecimal.valueOf(singleMouldCapacity)
                .multiply(BigDecimal.valueOf(availableSeconds))
                .divide(BigDecimal.valueOf(shiftDurationSeconds), 6, RoundingMode.UP);
        int ceilItems = rawItems.setScale(0, RoundingMode.CEILING).intValue();
        // 额外校验：若单模ceil出的条数所需生产时间超过可用时间（硫化周期不容切割），则退回floor取整
        if (lhTimeSeconds > 0 && (long) ceilItems * lhTimeSeconds > availableSeconds) {
            ceilItems = (int) Math.min(ceilItems, availableSeconds / lhTimeSeconds);
        }

        int singleLoss = singleMouldCapacity - ceilItems;

        return singleLoss * resolvedMouldQty;
    }

    private static long resolveEffectiveCleaningOverlapSeconds(Date[] cleaningInterval,
                                                               List<Date[]> stopIntervals,
                                                               Date windowStartTime,
                                                               Date windowEndTime) {
        List<Date[]> scopedCleaningIntervals = new ArrayList<>(1);
        Date overlapStartTime = later(cleaningInterval[0], windowStartTime);
        Date overlapEndTime = earlier(cleaningInterval[1], windowEndTime);
        if (!overlapStartTime.before(overlapEndTime)) {
            return 0L;
        }
        scopedCleaningIntervals.add(new Date[]{overlapStartTime, overlapEndTime});
        long cleaningOverlapSeconds = resolveIntervalDurationSeconds(scopedCleaningIntervals);
        // 清洗与停机重叠的时间已经在停机侧扣过，这里需要剔除，避免再次计入清洗损失。
        long duplicatedStopSeconds = resolveIntervalIntersectionSeconds(scopedCleaningIntervals, stopIntervals);
        return Math.max(cleaningOverlapSeconds - duplicatedStopSeconds, 0L);
    }

    /**
     * 收集并合并“停机 + 清洗”的所有不可生产区间。
     */
    private static List<Date[]> collectMergedDowntimeIntervals(List<MdmDevicePlanShut> devicePlanShutList,
                                                               List<MachineCleaningWindowDTO> cleaningWindowList,
                                                               String machineCode,
                                                               Date windowStartTime,
                                                               Date windowEndTime) {
        return collectMergedDowntimeIntervals(devicePlanShutList, cleaningWindowList, null, machineCode,
                windowStartTime, windowEndTime);
    }

    /**
     * 收集并合并“停机 + 清洗 + 保养”的所有不可生产区间。
     */
    private static List<Date[]> collectMergedDowntimeIntervals(List<MdmDevicePlanShut> devicePlanShutList,
                                                               List<MachineCleaningWindowDTO> cleaningWindowList,
                                                               List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                               String machineCode,
                                                               Date windowStartTime,
                                                               Date windowEndTime) {
        List<Date[]> downtimeIntervals = new ArrayList<>();
        downtimeIntervals.addAll(collectMergedPlannedStopIntervals(
                devicePlanShutList, machineCode, windowStartTime, windowEndTime));
        downtimeIntervals.addAll(collectMergedCleaningIntervals(
                cleaningWindowList, null, windowStartTime, windowEndTime));
        downtimeIntervals.addAll(collectMergedMaintenanceIntervals(
                maintenanceWindowList, windowStartTime, windowEndTime));
        return mergeIntervals(downtimeIntervals);
    }

    /**
     * 收集并合并指定时间窗内的停机区间。
     * <p>windowEndTime 允许为 null，表示一直统计到停机记录自身结束时刻。</p>
     * <p>本方法对所有非清洗类设备停机计划统一处理，包括精度校验、润滑、巡检点检、预见性维护、
     * 预防性维护、计划性维修、临时性故障、盘点等。所有停机类型均按 beginDate～endDate 与目标时间窗
     * 取交集后合并区间，统一折算扣减班次可生产秒数。</p>
     * <p>盘点（{@link MachineStopTypeEnum#TAKE_STOCK}）与其他停机类型一样
     * 只扣时间产能，不触发换模、换活字块、首检、预热等逻辑；盘点结束后机台可直接进入生产排产。</p>
     * 盘点来源由统一匹配器按硫化线优先选择，其他停机保持精确机台匹配。
     *
     * @param devicePlanShutList 原入口加载的设备停机计划
     * @param machineCode 当前运行侧机台编码
     * @param windowStartTime 统计窗口起点
     * @param windowEndTime 统计窗口终点，为空时统计至计划自身结束
     * @return 与目标窗口相交后合并的停机区间
     */
    private static List<Date[]> collectMergedPlannedStopIntervals(List<MdmDevicePlanShut> devicePlanShutList,
                                                                  String machineCode,
                                                                  Date windowStartTime,
                                                                  Date windowEndTime) {
        List<Date[]> stopIntervals = new ArrayList<>();
        if (CollectionUtils.isEmpty(devicePlanShutList)
                || StringUtils.isEmpty(machineCode)
                || Objects.isNull(windowStartTime)) {
            return stopIntervals;
        }
        for (MdmDevicePlanShut planShut : LhInventoryPlanMatcher.matchStopPlans(devicePlanShutList, machineCode)) {
            if (Objects.isNull(planShut.getBeginDate())
                    || Objects.isNull(planShut.getEndDate())
                    || !planShut.getBeginDate().before(planShut.getEndDate())) {
                continue;
            }
            Date overlapStartTime = later(planShut.getBeginDate(), windowStartTime);
            Date overlapEndTime = windowEndTime == null
                    ? planShut.getEndDate()
                    : earlier(planShut.getEndDate(), windowEndTime);
            if (overlapStartTime.before(overlapEndTime)) {
                stopIntervals.add(new Date[]{overlapStartTime, overlapEndTime});
            }
        }
        return mergeIntervals(stopIntervals);
    }

    /**
     * 收集并合并指定时间窗内的清洗区间。
     * <p>cleanType 为空时表示不过滤清洗类型，统一返回所有清洗窗口。</p>
     */
    private static List<Date[]> collectMergedCleaningIntervals(List<MachineCleaningWindowDTO> cleaningWindowList,
                                                               String cleanType,
                                                               Date windowStartTime,
                                                               Date windowEndTime) {
        List<Date[]> cleaningIntervals = new ArrayList<>();
        if (CollectionUtils.isEmpty(cleaningWindowList) || Objects.isNull(windowStartTime)) {
            return cleaningIntervals;
        }
        for (MachineCleaningWindowDTO cleaningWindow : cleaningWindowList) {
            Date cleaningOccupationEndTime = MachineCleaningOverlapUtil
                    .resolveEffectiveCleanEndTime(cleaningWindow);
            if (Objects.isNull(cleaningWindow)
                    || Objects.isNull(cleaningWindow.getCleanStartTime())
                    || Objects.isNull(cleaningOccupationEndTime)
                    || !cleaningWindow.getCleanStartTime().before(cleaningOccupationEndTime)) {
                continue;
            }
            if (StringUtils.isNotEmpty(cleanType)
                    && !StringUtils.equals(cleanType, cleaningWindow.getCleanType())) {
                continue;
            }
            Date overlapStartTime = later(cleaningWindow.getCleanStartTime(), windowStartTime);
            Date overlapEndTime = windowEndTime == null
                    ? cleaningOccupationEndTime
                    : earlier(cleaningOccupationEndTime, windowEndTime);
            if (overlapStartTime.before(overlapEndTime)) {
                cleaningIntervals.add(new Date[]{overlapStartTime, overlapEndTime});
            }
        }
        return mergeIntervals(cleaningIntervals);
    }

    /**
     * 收集并合并指定时间窗内的精度保养不可生产区间。
     * <p>区间起点为保养固定开始时间，区间终点优先使用胶囊预热完成时间；历史窗口未携带
     * productionResumeTime 时继续使用真实保养结束时间，兼容旧批次运行态数据。</p>
     */
    private static List<Date[]> collectMergedMaintenanceIntervals(List<MachineMaintenanceWindowDTO> maintenanceWindowList,
                                                                  Date windowStartTime,
                                                                  Date windowEndTime) {
        List<Date[]> maintenanceIntervals = new ArrayList<>();
        if (CollectionUtils.isEmpty(maintenanceWindowList) || Objects.isNull(windowStartTime)) {
            return maintenanceIntervals;
        }
        for (MachineMaintenanceWindowDTO maintenanceWindow : maintenanceWindowList) {
            Date maintenanceUnavailableEndTime = resolveMaintenanceUnavailableEndTime(maintenanceWindow);
            if (Objects.isNull(maintenanceWindow)
                    || Objects.isNull(maintenanceWindow.getMaintenanceStartTime())
                    || Objects.isNull(maintenanceUnavailableEndTime)
                    || !maintenanceWindow.getMaintenanceStartTime().before(maintenanceUnavailableEndTime)) {
                continue;
            }
            Date overlapStartTime = later(maintenanceWindow.getMaintenanceStartTime(), windowStartTime);
            Date overlapEndTime = windowEndTime == null
                    ? maintenanceUnavailableEndTime
                    : earlier(maintenanceUnavailableEndTime, windowEndTime);
            if (overlapStartTime.before(overlapEndTime)) {
                maintenanceIntervals.add(new Date[]{overlapStartTime, overlapEndTime});
            }
        }
        return mergeIntervals(maintenanceIntervals);
    }

    /**
     * 解析精度保养完整不可生产区间终点。
     *
     * @param maintenanceWindow 精度保养窗口
     * @return 胶囊预热完成时间；历史窗口缺失时返回保养结束时间
     */
    private static Date resolveMaintenanceUnavailableEndTime(MachineMaintenanceWindowDTO maintenanceWindow) {
        if (Objects.isNull(maintenanceWindow)) {
            return null;
        }
        Date productionResumeTime = maintenanceWindow.getProductionResumeTime();
        return Objects.nonNull(productionResumeTime)
                ? productionResumeTime : maintenanceWindow.getMaintenanceEndTime();
    }

    /**
     * 合并有交叉或首尾相接的区间，统一输出不重叠区间列表。
     */
    private static List<Date[]> mergeIntervals(List<Date[]> intervals) {
        List<Date[]> mergedIntervals = new ArrayList<>();
        if (CollectionUtils.isEmpty(intervals)) {
            return mergedIntervals;
        }
        intervals.sort((left, right) -> {
            int startCmp = left[0].compareTo(right[0]);
            if (startCmp != 0) {
                return startCmp;
            }
            return left[1].compareTo(right[1]);
        });
        Date mergedStartTime = intervals.get(0)[0];
        Date mergedEndTime = intervals.get(0)[1];
        for (int i = 1; i < intervals.size(); i++) {
            Date currentStartTime = intervals.get(i)[0];
            Date currentEndTime = intervals.get(i)[1];
            if (!currentStartTime.after(mergedEndTime)) {
                if (currentEndTime.after(mergedEndTime)) {
                    mergedEndTime = currentEndTime;
                }
                continue;
            }
            mergedIntervals.add(new Date[]{mergedStartTime, mergedEndTime});
            mergedStartTime = currentStartTime;
            mergedEndTime = currentEndTime;
        }
        mergedIntervals.add(new Date[]{mergedStartTime, mergedEndTime});
        return mergedIntervals;
    }

    /**
     * 统计区间列表总时长（秒）。
     */
    private static long resolveIntervalDurationSeconds(List<Date[]> intervals) {
        long totalSeconds = 0L;
        for (Date[] interval : intervals) {
            totalSeconds += intervalDurationSeconds(interval[0], interval[1]);
        }
        return Math.max(totalSeconds, 0L);
    }

    /**
     * 统计两组区间的交集总时长（秒）。
     * <p>用于识别“清洗已经被停机覆盖”的重叠部分，避免重复扣减。</p>
     */
    private static long resolveIntervalIntersectionSeconds(List<Date[]> leftIntervals, List<Date[]> rightIntervals) {
        if (CollectionUtils.isEmpty(leftIntervals) || CollectionUtils.isEmpty(rightIntervals)) {
            return 0L;
        }
        long overlapSeconds = 0L;
        int leftIndex = 0;
        int rightIndex = 0;
        while (leftIndex < leftIntervals.size() && rightIndex < rightIntervals.size()) {
            Date[] leftInterval = leftIntervals.get(leftIndex);
            Date[] rightInterval = rightIntervals.get(rightIndex);
            Date overlapStartTime = later(leftInterval[0], rightInterval[0]);
            Date overlapEndTime = earlier(leftInterval[1], rightInterval[1]);
            if (overlapStartTime.before(overlapEndTime)) {
                overlapSeconds += intervalDurationSeconds(overlapStartTime, overlapEndTime);
            }
            if (leftInterval[1].before(rightInterval[1])) {
                leftIndex++;
            } else {
                rightIndex++;
            }
        }
        return Math.max(overlapSeconds, 0L);
    }

    /**
     * 计算单个时间区间时长（秒）。
     */
    private static long intervalDurationSeconds(Date startTime, Date endTime) {
        if (Objects.isNull(startTime) || Objects.isNull(endTime) || !startTime.before(endTime)) {
            return 0L;
        }
        return (endTime.getTime() - startTime.getTime()) / 1000L;
    }

    /**
     * 取两个时间中的较晚值。
     */
    private static Date later(Date left, Date right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.after(right) ? left : right;
    }

    /**
     * 取两个时间中的较早值。
     */
    private static Date earlier(Date left, Date right) {
        if (left == null) {
            return right;
        }
        if (right == null) {
            return left;
        }
        return left.before(right) ? left : right;
    }
}
