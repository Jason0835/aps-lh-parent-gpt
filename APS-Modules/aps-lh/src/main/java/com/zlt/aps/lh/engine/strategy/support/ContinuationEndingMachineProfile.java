package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.service.impl.LhInventoryOverlapResolver;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.constant.LhScheduleParamConstant;
import com.zlt.aps.lh.api.domain.dto.CapsuleReplacementTimeWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineMaintenanceWindowDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.List;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Collections;
import java.util.Date;
import java.util.stream.Collectors;

/**
 * 单台物理机台的只读收尾产能时间轴。单控整机持有两侧，普通机台持有一条结果。
 * <p>缓存本组的班产、有效起止和停机窗口，候选只传总量，不重复复制结果或全量上下文。</p>
 */
public final class ContinuationEndingMachineProfile {
    /** 当前排程上下文，只读取设备停机和停产保机约束。 */
    private final LhScheduleContext context;
    /** 真实班次顺序。 */
    private final List<LhShiftConfigVO> shifts;
    /** 原结果，提交前不修改。 */
    private final List<LhScheduleResult> originals;
    /** 各侧原始有效容量与窗口，用于按既有时间内核反算尾量。 */
    private final List<LhScheduleResult> rawProfiles;
    /** 各侧已解析的清洗窗口，避免在候选循环内重复解析。 */
    private final List<List<MachineCleaningWindowDTO>> cleaningWindows;
    /** 各侧已解析的维修窗口。 */
    private final List<List<MachineMaintenanceWindowDTO>> maintenanceWindows;
    /** 应用已有释放和后续占用上限后的物理机台合计容量。 */
    private final int[] capacities;
    /** 残班数量归整单位；普通双模为2，单控整机同时包含两侧配对约束。 */
    private final int multiple;
    /** 当前物理机台的设备停机，避免候选反复扫描全工厂停机列表。 */
    private List<MdmDevicePlanShut> deviceStops;
    /** 当前物理机台已登记的胶囊时间窗口，候选期只读。 */
    private final List<CapsuleReplacementTimeWindowDTO> capsuleWindows;
    /** 原机台的实际交接硬截止；纠偏只校验，不改变该物理约束。 */
    private Date releaseDeadline;
    /**
     * 提前下机额度落入禁换模时段时，前料保留机台至对应夜班末。
     */
    private Date earlyNightHandoffTime;

    /**
     * 构造只读时间轴，各侧容量必须已经过真实资源约束校验。
     * @param context 排程上下文
     * @param shifts 真实班次
     * @param originals 原结果
     * @param rawProfiles 各侧未截短时间比例基数
     * @param cleaningWindows 各侧清洗窗口
     * @param maintenanceWindows 各侧维修窗口
     * @param capacities 合计有效容量
     * @param multiple 残班归整单位
     */
    public ContinuationEndingMachineProfile(LhScheduleContext context, List<LhShiftConfigVO> shifts,
                                            List<LhScheduleResult> originals, List<LhScheduleResult> rawProfiles,
                                            List<List<MachineCleaningWindowDTO>> cleaningWindows,
                                            List<List<MachineMaintenanceWindowDTO>> maintenanceWindows,
                                            int[] capacities, int multiple) {
        this.context = context;
        this.shifts = shifts;
        this.originals = originals;
        this.rawProfiles = rawProfiles;
        this.cleaningWindows = cleaningWindows;
        this.maintenanceWindows = maintenanceWindows;
        this.capacities = capacities;
        this.multiple = multiple;
        String physical = LhSingleControlMachineUtil.resolvePhysicalMachineCode(originals.get(0).getLhMachineCode());
        this.deviceStops = CollectionUtils.isEmpty(context.getDevicePlanShutList()) ? Collections.emptyList()
                : context.getDevicePlanShutList().stream().filter(Objects::nonNull)
                .filter(stop -> StringUtils.equals(physical, LhSingleControlMachineUtil.resolvePhysicalMachineCode(stop.getMachineCode())))
                .collect(Collectors.toList());
        this.capsuleWindows = context.getCapsuleReplacementTimeWindowMap().values().stream().filter(Objects::nonNull)
                .filter(window -> StringUtils.equals(physical, window.getPhysicalMachineCode())).collect(Collectors.toList());
    }

    /**
     * 为提前下机回写建立独立画像，按运行侧选全机台级和硫化线级盘点。
     *
     * @return 带有完整盘点来源的物理机画像
     */
    public ContinuationEndingMachineProfile copyForEarlyProduction() {
        ContinuationEndingMachineProfile copy = this.copyForCalculation();
        copy.deviceStops = originals.stream().flatMap(side -> LhInventoryPlanMatcher.matchStopPlans(
                context.getDevicePlanShutList(), side.getLhMachineCode()).stream()).distinct().collect(Collectors.toList());
        return copy;
    }

    /**
     * 按物理机各侧的正常班产先确定班量，再按该段内可实际完成的数量回写。
     * 预算按正常班量递减。收尾落入禁换模时段时，按真实产能补至夜班末。
     *
     * @param dayShifts 目标业务日的有序班次
     * @param target 正常生产额度
     * @return 从目标日首班起的逐班实排量，可含紧邻的跨日夜班；正常窗口不足时返回空引用
     */
    public int[] planEarlyProduction(List<LhShiftConfigVO> dayShifts, int target) {
        int remaining = target;
        int first = shifts.indexOf(dayShifts.get(0));
        int[] quantities = new int[dayShifts.size()];
        earlyNightHandoffTime = null;
        for (int offset = 0; offset < dayShifts.size() && remaining > 0; offset++) {
            LhShiftConfigVO shift = dayShifts.get(offset);
            int normalCapacity = Integer.MAX_VALUE;
            for (LhScheduleResult side : originals) {
                int base = Objects.nonNull(side.getSingleMouldShiftQty()) ? side.getSingleMouldShiftQty() : 0;
                if (base <= 0) {
                    return null;
                }
                int normal = ShiftCapacityResolverUtil.resolveActualShiftPlanQty(base, shift,
                        ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context), side.getScheduleType());
                normalCapacity = Math.min(normalCapacity, normal);
            }
            normalCapacity = Math.multiplyExact(normalCapacity, originals.size());
            int planned = Math.min(remaining, normalCapacity);
            if (planned <= 0) {
                continue;
            }
            remaining -= planned;
            Date deadline = ShiftCapacityResolverUtil.resolveShiftPlanEndTime(Collections.emptyList(),
                    Collections.emptyList(), Collections.emptyList(), originals.get(0).getLhMachineCode(),
                    shift.getShiftStartDateTime(), shift.getShiftEndDateTime(), planned, normalCapacity);
            if (remaining == 0 && (LhScheduleTimeUtil.isNoMouldChangeTime(context, deadline)
                    || (shift.isNightShift() && shift.getShiftEndDateTime().equals(deadline)))) {
                return this.fillEarlyProductionThroughNight(first, offset, quantities);
            }
            quantities[offset] = this.quantityBeforeDeadline(first + offset, planned, deadline, null);
        }
        return remaining == 0 ? quantities : null;
    }

    /**
     * 按原机画像填满收尾所在的夜间生产时段，并冻结窗口内的最早交接时刻。
     *
     * @param first 目标业务日首班的位置
     * @param offset 正常预算耗尽的班次相对位置
     * @param quantities 已分配的前序班量
     * @return 补满夜间实际可用产能后的分配
     */
    private int[] fillEarlyProductionThroughNight(int first, int offset, int[] quantities) {
        int last = first + offset;
        LhShiftConfigVO tail = shifts.get(last);
        // 中班后段达到禁换模起点时，覆盖紧接的跨日夜班；窗口外不生成生产量。
        if (!tail.isNightShift() && last + 1 < shifts.size()) {
            LhShiftConfigVO next = shifts.get(last + 1);
            if (next.isNightShift() && tail.getShiftEndDateTime().equals(next.getShiftStartDateTime())) {
                last++;
            }
        }
        if (last - first >= quantities.length) {
            quantities = Arrays.copyOf(quantities, last - first + 1);
        }
        for (int position = first + offset; position <= last; position++) {
            quantities[position - first] = this.quantityBeforeDeadline(position, capacities[position],
                    shifts.get(position).getShiftEndDateTime(), null);
        }
        Date shiftEnd = shifts.get(last).getShiftEndDateTime();
        earlyNightHandoffTime = releaseDeadline != null && releaseDeadline.before(shiftEnd) ? releaseDeadline : shiftEnd;
        return quantities;
    }

    /**
     * 取得提前下机夜间补满后的交接边界。
     *
     * @return 夜间交接时刻，正常按量下机时为空
     */
    public Date getEarlyNightHandoffTime() {
        return earlyNightHandoffTime;
    }

    /** @return 原始结果列表，单控整机包含L/R两侧 */
    public List<LhScheduleResult> getOriginals() {
        return originals;
    }

    /** @return 物理机台有效班产，仅供当前试算读取 */
    public int[] getCapacities() {
        return capacities;
    }

    /** @return 残班归整单位 */
    public int getMultiple() {
        return multiple;
    }

    /** @return 已冻结的物理交接硬截止；无后续强制动作时为空 */
    public Date getReleaseDeadline() {
        return releaseDeadline;
    }

    /**
     * 读取各运行侧共同绑定的维修收尾节点。
     *
     * @return 实际维修开始点，普通收尾时为空
     */
    public Date getPlannedRepairEndingTime() {
        return rawProfiles.get(0).getPlannedRepairEndingTime();
    }

    /**
     * 判断节点是否为本物理机台正在联合复核的喷砂起点。
     *
     * @param node 候选交接时刻
     * @param historicalWindows 当前降模请求的历史同侧来源
     * @return 有运行侧登记此喷砂起点时为真
     */
    private boolean isReductionSandBlastStart(Date node, Map<String, MachineCleaningWindowDTO> historicalWindows) {
        return originals.stream().map(LhScheduleResult::getLhMachineCode)
                .map(code -> historicalWindows.getOrDefault(code,
                        context.getCleaningPlanRuntimeState().getReductionTypeBlockWindows().get(code)))
                .filter(Objects::nonNull)
                .anyMatch(window -> window.getCleanStartTime().equals(node));
    }

    /**
     * 复制计算中会收紧的容量数组，供释放角色预览使用。
     * 原结果、停机与资源窗口只读共享，预览不能收紧正式计算画像。
     *
     * @return 独立容量及硬截止的同机台画像
     */
    public ContinuationEndingMachineProfile copyForCalculation() {
        ContinuationEndingMachineProfile copy = new ContinuationEndingMachineProfile(context, shifts,
                originals, rawProfiles, cleaningWindows, maintenanceWindows, capacities.clone(), multiple);
        copy.releaseDeadline = releaseDeadline;
        return copy;
    }

    /**
     * 校验数量是否能由连续满班前缀与一个合法归整尾班组成。
     * @param quantity 物理机台合计量
     * @return 是否属于真实容量时间轴的合法连续数量
     */
    public boolean isLegalQuantity(int quantity) {
        int remaining = quantity;
        if (remaining < 0) {
            return false;
        }
        for (int capacity : capacities) {
            if (remaining < capacity) {
                return remaining % multiple == 0;
            }
            remaining -= capacity;
        }
        return remaining == 0;
    }

    /**
     * 初始化时把已有后续占用截止转换为合法连续数量上限，同时考虑生产结束后的物理占用。
     * <p>只收紧本时间轴的缓存容量，不修改原结果或上下文。候选搜索开始后不再调用。</p>
     * @param deadline 已提交后料的最早占用时间
     */
    public void restrictToReleaseDeadline(Date deadline) {
        if (Objects.isNull(deadline)) {
            return;
        }
        this.releaseDeadline = deadline;
        long total = 0;
        for (int capacity : capacities) {
            total += capacity;
        }
        int low = 0;
        int high = (int) Math.min(Integer.MAX_VALUE, total);
        while (low < high) {
            int middle = low + (int) (((long) high - low + 1) / 2);
            int quantity = this.floorQuantity(middle);
            Date ready = quantity > 0 ? this.switchReadyTime(quantity) : null;
            if (quantity == 0 || (Objects.nonNull(ready) && !ready.after(deadline))) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        int remaining = this.floorQuantity(low);
        for (int position = 0; position < capacities.length; position++) {
            capacities[position] = Math.min(capacities[position], remaining);
            remaining -= capacities[position];
        }
    }

    /** @param limit 连续数量上限 @return 原时间轴内不超过上限的合法量 */
    public int floorQuantity(int limit) {
        int quantity = 0;
        for (int capacity : capacities) {
            int remaining = limit - quantity;
            if (remaining < capacity) {
                return quantity + remaining / multiple * multiple;
            }
            quantity += capacity;
        }
        return quantity;
    }

    /**
     * 反算指定绝对时刻之前的最大合法连续量，沿用既有节拍、停机和单控时间轴。
     * @param deadline 包含端点的生产截止
     * @return 不晚于截止的合法累计产量
     */
    public int quantityUntil(Date deadline) {
        int low = 0;
        int high = (int) Math.min(Integer.MAX_VALUE, java.util.Arrays.stream(capacities).asLongStream().sum());
        while (low < high) {
            int middle = low + (int) (((long) high - low + 1) / 2);
            int quantity = this.floorQuantity(middle);
            Date completed = quantity > 0 ? this.completionTime(quantity) : null;
            if (quantity == 0 || (Objects.nonNull(completed) && !completed.after(deadline))) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return this.floorQuantity(low);
    }

    /**
     * 限定指定班次在节点前的合法产量，保留后续夜班容量和原始时间换算基数。
     * 仅由阶段式余量收尾使用，使19:00后的中班余量转到后续夜班，不改原结果和硬边界。
     * @param shiftIndex 需要截短的真实班次序号
     * @param deadline 包含端点的生产截止
     */
    public void restrictShiftToDeadline(int shiftIndex, Date deadline) {
        int prefixQty = 0;
        for (int position = 0; position < shifts.size(); position++) {
            if (shifts.get(position).getShiftIndex() == shiftIndex) {
                capacities[position] = Math.min(capacities[position],
                        Math.max(0, this.quantityUntil(deadline) - prefixQty));
                return;
            }
            prefixQty += capacities[position];
        }
        throw new IllegalArgumentException("续作收尾限制班次不在排程窗口内");
    }

    /**
     * 按连续生产总量计算真实生产完成时间，单控取较晚一侧。
     * @param quantity 物理机台合计排量
     * @return 完成时间，无生产返回null
     */
    public Date completionTime(int quantity) {
        int remaining = quantity;
        for (int position = 0; position < capacities.length; position++) {
            if (capacities[position] <= 0) {
                continue;
            }
            if (remaining > capacities[position]) {
                remaining -= capacities[position];
                continue;
            }
            if (remaining <= 0 || remaining % originals.size() != 0) {
                return null;
            }
            Date completion = null;
            for (int side = 0; side < originals.size(); side++) {
                Date sideEnd = this.sideEndTime(side, position, remaining / originals.size());
                if (Objects.isNull(sideEnd)) {
                    return null;
                }
                if (Objects.isNull(completion) || sideEnd.after(completion)) {
                    completion = sideEnd;
                }
            }
            return completion;
        }
        return null;
    }

    /**
     * 按最后有量的槽位确定生产收尾班次，整班结束点不归入下一班。
     * @param quantity 物理机台连续总量
     * @return 最后有量班次；无生产或超出容量时返回窗口外序号
     */
    public int productionEndingShift(int quantity) {
        if (quantity <= 0) {
            return shifts.size() + 1;
        }
        int remaining = quantity;
        for (int position = 0; position < capacities.length; position++) {
            if (remaining > 0 && capacities[position] > 0 && remaining <= capacities[position]) {
                return shifts.get(position).getShiftIndex();
            }
            remaining -= capacities[position];
        }
        return shifts.size() + 1;
    }

    /**
     * 判断前日交替的实际收尾时间是否允许当天交接，中班必须严格早于禁换模起点。
     * @param context 排程参数快照
     * @param shift 最后有量班次
     * @param completed 真实生产结束时间，单控整机取较晚侧
     * @return 时间完整且中班收尾早于禁换模起点；其他生产班次不限制
     */
    public static boolean isEndingBeforeAfternoonCutoff(LhScheduleContext context,
            LhShiftConfigVO shift, Date completed) {
        if (Objects.isNull(completed)) {
            return false;
        }
        // 沿用调用方的交替准入条件，20:00整不满足“20:00之前”。
        Date cutoff = LhScheduleTimeUtil.buildTime(LhScheduleTimeUtil.clearTime(shift.getShiftStartDateTime()),
                LhScheduleTimeUtil.getNoMouldChangeStartHour(context), 0, 0);
        return !shift.isAfternoonShift() || completed.before(cutoff);
    }

    /**
     * 可交接时间必须保留停产保机占用，不能仅比较最后生产班次。
     * @param quantity 连续生产总量
     * @return 物理释放时间
     */
    public Date switchReadyTime(int quantity) {
        Date readyTime = this.completionTime(quantity);
        for (LhScheduleResult result : originals) {
            if (context.isContinuousStopHoldMachine(result.getLhMachineCode())) {
                return shifts.get(shifts.size() - 1).getShiftEndDateTime();
            }
        }
        if (quantity == 0) {
            readyTime = shifts.get(0).getShiftStartDateTime();
            for (LhScheduleResult result : originals) {
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(result.getLhMachineCode());
                Date sideReady = MachineCleaningOverlapUtil.resolveEarliestAvailableTime(readyTime,
                        Objects.nonNull(machine) ? machine.getCleaningWindowList() : null,
                        Objects.nonNull(machine) ? machine.getPlanStopStartTime() : null,
                        LhInventoryOverlapResolver.resolvePreparationStopEnd(machine));
                if (sideReady.after(readyTime)) {
                    readyTime = sideReady;
                }
            }
        }
        if (Objects.isNull(readyTime)) {
            return null;
        }
        for (CapsuleReplacementTimeWindowDTO window : capsuleWindows) {
            if (Objects.nonNull(window.getReplacementStartTime()) && Objects.nonNull(window.getReplacementEndTime())
                    && !window.getReplacementStartTime().after(readyTime) && window.getReplacementEndTime().after(readyTime)) {
                readyTime = window.getReplacementEndTime();
            }
        }
        return readyTime;
    }

    /**
     * 从精确释放时刻正向计算单侧剩余班产，避免累计数量相减把跨释放点的半个节拍计为整条。
     * 这里只刷新资源缓存，后料按自己的节拍、换模和首检再次计算正式产能。
     *
     * @param side 单侧原结果位置
     * @param position 窗口班次位置
     * @param releaseTime 实际物理释放时刻
     * @return 原画像有效窗口内从释放后重新起算的单侧容量
     */
    public int remainingCapacityAfter(int side, int position, Date releaseTime) {
        LhScheduleResult raw = rawProfiles.get(side);
        LhShiftConfigVO shift = shifts.get(position);
        Date start = ShiftFieldUtil.getShiftStartTime(raw, shift.getShiftIndex());
        Date end = ShiftFieldUtil.getShiftEndTime(raw, shift.getShiftIndex());
        if (Objects.isNull(start) || Objects.isNull(end) || !releaseTime.before(end)) {
            return 0;
        }
        Date available = releaseTime.after(start) ? releaseTime : start;
        int capacity = ShiftCapacityResolverUtil.resolveShiftCapacityWithDowntime(deviceStops,
                cleaningWindows.get(side), maintenanceWindows.get(side), raw.getLhMachineCode(), available, end,
                Objects.nonNull(raw.getSingleMouldShiftQty()) ? raw.getSingleMouldShiftQty() : 0,
                Objects.nonNull(raw.getLhTime()) ? raw.getLhTime() : 0,
                Objects.nonNull(raw.getMouldQty()) ? raw.getMouldQty() : 0,
                ShiftCapacityResolverUtil.resolveShiftDurationSeconds(shift),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_LOSS_QTY, LhScheduleConstant.DRY_ICE_LOSS_QTY),
                context.getParamIntValue(LhScheduleParamConstant.DRY_ICE_DURATION_HOURS,
                        LhScheduleConstant.DRY_ICE_DURATION_HOURS), shift,
                ShiftCapacityResolverUtil.resolveOddShiftCapacityPlusShiftType(context), raw.getScheduleType(),
                context.getParamIntValue(LhScheduleParamConstant.PLANNED_REPAIR_FIXED_QTY,
                        LhScheduleConstant.PLANNED_REPAIR_FIXED_QTY));
        return Math.max(0, Math.min(capacity, capacities[position] / originals.size()));
    }

    /**
     * 从已落定的生产结束时刻检查真实物理占用，不叠加换模额度或禁换模时段。
     * 零量调用方必须传入已知的需求日可用起点，不能以画像窗口起点推断提前释放。
     *
     * @param completedOrAvailable 已有生产完成时刻或零量请求的已知可用起点
     * @return 清洗、维护、停机和胶囊占用均结束后的交接时刻
     * @throws IllegalArgumentException 未提供生产完成或零量可用起点时抛出
     */
    public Date physicalReadyTime(Date completedOrAvailable) {
        return this.physicalReadyTime(completedOrAvailable, null);
    }

    /**
     * 在历史联合尝试的精确正规换模节点检查物理交接，结合冻结画像与当前维护安排推进就绪时刻。
     *
     * @param completedOrAvailable 实际生产完成或零量需求日起点
     * @param changeStart 候选正规换模节点；为空时只认可已提交取消事实
     * @return 剩余物理占用结束后的可交接时刻
     * @throws IllegalArgumentException 未提供完成或可用时刻时抛出
     */
    public Date physicalReadyTime(Date completedOrAvailable, Date changeStart) {
        return this.physicalReadyTime(completedOrAvailable, changeStart, Collections.emptyMap());
    }

    /**
     * 按运行侧区分可共享的历史喷砂准备与仍阻挡交机的真实占用。
     *
     * @param completedOrAvailable 前料实际完成或已知可用时刻
     * @param changeStart 本次候选交机时刻
     * @param historicalWindows 本降模请求冻结的同侧历史换块喷砂来源
     * @return 各侧真实占用均允许交机的最早时刻
     */
    public Date physicalReadyTime(Date completedOrAvailable, Date changeStart,
            Map<String, MachineCleaningWindowDTO> historicalWindows) {
        if (Objects.isNull(completedOrAvailable)) {
            throw new IllegalArgumentException("时间下机缺少真实完成或零量可用起点");
        }
        Date available = completedOrAvailable;
        // 前料提前完工时，仍以精确喷砂起点校验交接，保留其他停机、胶囊与维护的硬约束。
        if (changeStart != null && available.before(changeStart)
                && this.isReductionSandBlastStart(changeStart, historicalWindows)) {
            available = changeStart;
        }
        if (originals.stream().anyMatch(result -> context.isContinuousStopHoldMachine(result.getLhMachineCode()))) {
            return shifts.get(shifts.size() - 1).getShiftEndDateTime();
        }
        Date previous;
        do {
            previous = available;
            for (int side = 0; side < originals.size(); side++) {
                String code = originals.get(side).getLhMachineCode();
                MachineScheduleDTO machine = context.getMachineScheduleMap().get(code);
                // 其他占用已将交接推过节点时，同侧喷砂必须重新作为真实占用参与复算。
                MachineCleaningWindowDTO historical = changeStart != null && !available.after(changeStart)
                        ? historicalWindows.get(code) : null;
                // 其他占用推过指定节点时，恢复该旧模的喷砂等待，后料只能在原节点确认离机。
                Date handoffStart = changeStart;
                if (changeStart != null && available.after(changeStart)
                        && context.getDesignatedHandoffCleaningSources().containsKey(code)) {
                    handoffStart = null;
                }
                available = MachineCleaningOverlapUtil.resolveEarliestAvailableTime(available,
                        CleaningDispositionResolver.resolvePhysicalReleaseWindows(context,
                                code, cleaningWindows.get(side), handoffStart, historical),
                        Objects.nonNull(machine) ? machine.getPlanStopStartTime() : null,
                        LhInventoryOverlapResolver.resolvePreparationStopEnd(machine));
                if (Objects.nonNull(machine)) {
                    available = MachineCleaningOverlapUtil.resolveEarliestAvailableTime(available,
                            CleaningDispositionResolver.resolvePhysicalReleaseWindows(context,
                                    code, machine.getCleaningWindowList(), handoffStart, historical),
                            machine.getPlanStopStartTime(), LhInventoryOverlapResolver.resolvePreparationStopEnd(machine));
                    // 最终设备复评可能晚于画像冻结，交接必须同时遵守当前正式维护安排。
                    for (MachineMaintenanceWindowDTO window : machine.getMaintenanceWindowList()) {
                        available = this.afterOccupiedWindow(available,
                                window.getMaintenanceStartTime(), window.getMaintenanceEndTime());
                    }
                }
                for (MachineMaintenanceWindowDTO window : maintenanceWindows.get(side)) {
                    available = this.afterOccupiedWindow(available,
                            window.getMaintenanceStartTime(), window.getMaintenanceEndTime());
                }
            }
            for (MdmDevicePlanShut stop : deviceStops) {
                if (!LhInventoryOverlapResolver.isInventory(stop)) {
                    available = this.afterOccupiedWindow(available, stop.getBeginDate(), stop.getEndDate());
                }
            }
            for (CapsuleReplacementTimeWindowDTO window : capsuleWindows) {
                available = this.afterOccupiedWindow(available,
                        window.getReplacementStartTime(), window.getReplacementEndTime());
            }
        } while (available.after(previous));
        return available;
    }

    /**
     * 读取既定总量在本机真实时间轴上形成的逐班量，供收尾计划对调校验。
     *
     * @param quantity 已通过合法性校验的物理机台总量
     * @return 与窗口班次顺序一致的数量数组
     */
    public int[] shiftQuantities(int quantity) {
        int[] allocated = new int[capacities.length];
        int remaining = quantity;
        for (int position = 0; position < capacities.length; position++) {
            allocated[position] = Math.min(remaining, capacities[position]);
            remaining -= allocated[position];
        }
        return allocated;
    }

    /**
     * 解析收尾后最早可发起交替的物理时间，不预占后料、首检或换模名额。
     * 夜间顺延后重新检查设备窗口，防止跳到早班时又落入维护或清洗占用。
     *
     * @param quantity 本机拟承接的合法总量
     * @return 物理占用与禁换模窗口均已结束的时间；无法计算时为空
     */
    public Date earliestChangeoverTime(int quantity) {
        Date available = this.switchReadyTime(quantity);
        if (Objects.isNull(available)) {
            return null;
        }
        Date previous;
        do {
            previous = available;
            if (LhScheduleTimeUtil.isNoMouldChangeTime(context, available)) {
                available = LhScheduleTimeUtil.resolveNextMorningAfterNoMouldChangeWindow(context, available);
            }
            for (int side = 0; side < originals.size(); side++) {
                MachineScheduleDTO machine = context.getMachineScheduleMap()
                        .get(originals.get(side).getLhMachineCode());
                available = MachineCleaningOverlapUtil.resolveEarliestAvailableTime(
                        available, cleaningWindows.get(side),
                        Objects.nonNull(machine) ? machine.getPlanStopStartTime() : null,
                        LhInventoryOverlapResolver.resolvePreparationStopEnd(machine));
                for (MachineMaintenanceWindowDTO window : maintenanceWindows.get(side)) {
                    available = this.afterOccupiedWindow(available,
                            window.getMaintenanceStartTime(), window.getMaintenanceEndTime());
                }
            }
            for (MdmDevicePlanShut stop : deviceStops) {
                if (!LhInventoryOverlapResolver.isInventory(stop)) {
                    available = this.afterOccupiedWindow(available, stop.getBeginDate(), stop.getEndDate());
                }
            }
            for (CapsuleReplacementTimeWindowDTO window : capsuleWindows) {
                available = this.afterOccupiedWindow(available,
                        window.getReplacementStartTime(), window.getReplacementEndTime());
            }
        } while (available.after(previous));
        return available;
    }

    /**
     * 将落入半开占用区间的时刻推至区间结束，端点相接允许立即交接。
     *
     * @param time 待判断时刻
     * @param start 占用开始
     * @param end 占用结束
     * @return 原时刻或占用结束时刻
     */
    private Date afterOccupiedWindow(Date time, Date start, Date end) {
        return Objects.nonNull(start) && Objects.nonNull(end) && !start.after(time) && end.after(time)
                ? end : time;
    }

    /**
     * 将已校验数量写入结果副本，并将置换首检班次起点对齐到真实首检开始。
     * 原结果由调用方统一提交，普通未命中置换的画像保持原写入规则。
     *
     * @param proposed 各侧结果副本
     * @param quantity 物理机台合计排量
     */
    public void writePlan(List<LhScheduleResult> proposed, int quantity) {
        if (quantity > 0 && this.getPlannedRepairEndingTime() != null) {
            proposed.forEach(result -> result.setPlannedRepairEndingTime(this.getPlannedRepairEndingTime()));
        }
        int remaining = quantity;
        for (int position = 0; position < capacities.length; position++) {
            int allocated = Math.min(remaining, capacities[position]);
            this.writeShiftPlan(proposed, position, allocated);
            remaining -= allocated;
        }
    }

    /**
     * 在统一扣账前裁掉已分配到喷砂截止以后的前料，逐侧保留此前已排的班量。
     *
     * @param deadline 此次下机前料可生产到的最晚时刻
     */
    public void limitAllocatedProduction(Date deadline) {
        for (int position = 0; position < shifts.size(); position++) {
            LhShiftConfigVO shift = shifts.get(position);
            if (!shift.getShiftEndDateTime().after(deadline)) {
                continue;
            }
            int index = shift.getShiftIndex();
            int capacity = this.quantityBeforeDeadline(position, capacities[position], deadline, null) / originals.size();
            for (int side = 0; side < originals.size(); side++) {
                LhScheduleResult row = originals.get(side);
                Integer quantity = ShiftFieldUtil.getShiftPlanQty(row, index);
                Date plannedEnd = ShiftFieldUtil.getShiftEndTime(row, index);
                if (quantity != null && quantity > capacity && (plannedEnd == null || plannedEnd.after(deadline))) {
                    Date start = capacity == 0 ? null : ShiftFieldUtil.getShiftStartTime(row, index);
                    Date end = capacity == 0 ? null : this.sideEndTime(side, position, capacity);
                    ShiftFieldUtil.setShiftPlanQty(row, index, capacity, start, end);
                }
            }
        }
    }

    /**
     * 在单个空班中试算截至正式下机仍可交机的物理台合计量，保留整班容量及残班归整口径。
     *
     * @param position 真实班次位置
     * @param budget 物料状态组尚未分配的数量
     * @param node 正式下机节点
     * @return 该班允许增加的数量
     */
    public int waitingShiftQuantity(int position, int budget, Date node) {
        return this.waitingShiftQuantity(position, budget, node, Collections.emptyMap());
    }

    /**
     * 计算班内补量，生产截止早于正式交机时只核对生产完成时间。
     *
     * @param position 真实班次位置
     * @param budget 剩余生产预算
     * @param node 正式下机节点
     * @param historicalWindows 同时校验物理交接时传入本请求的历史来源，仅限制生产时传空引用
     * @return 允许增加的生产量
     */
    public int waitingShiftQuantity(int position, int budget, Date node,
            Map<String, MachineCleaningWindowDTO> historicalWindows) {
        return this.quantityBeforeDeadline(position, budget, node, historicalWindows);
    }

    /**
     * 以实际完成时间限制单班数量。等待换模时还须在节点前完成物理交接。
     *
     * @param position 窗口班次位置
     * @param budget 本班生产上限
     * @param node 本班截止时间
     * @param historicalWindows 需校验交接时的同侧历史来源，仅测算生产能力时为空引用
     * @return 本班可完成的合法数量
     */
    private int quantityBeforeDeadline(int position, int budget, Date node,
            Map<String, MachineCleaningWindowDTO> historicalWindows) {
        int capacity = capacities[position];
        Date deadline = releaseDeadline != null && releaseDeadline.before(node) ? releaseDeadline : node;
        if (budget <= 0 || capacity <= 0 || !shifts.get(position).getShiftStartDateTime().before(deadline)) {
            return 0;
        }
        if (budget >= capacity && this.canFinishWaitingShift(position, capacity, deadline, historicalWindows)) {
            return capacity;
        }
        int low = 0;
        int high = Math.min(budget, capacity) / multiple;
        while (low < high) {
            int units = low + (int) (((long) high - low + 1) / 2);
            if (this.canFinishWaitingShift(position, units * multiple, deadline, historicalWindows)) {
                low = units;
            } else {
                high = units - 1;
            }
        }
        return low * multiple;
    }

    /**
     * 按两侧最晚完工和设备占用核对候选量的交接时刻。
     *
     * @param position 班次位置
     * @param quantity 物理台合计排量
     * @param deadline 生产及物理交接的最晚时刻
     * @param historicalWindows 需核对交机时的同侧来源，纯生产能力测算传空引用
     * @return 各侧均可在本班完工并按时交机时为真
     */
    private boolean canFinishWaitingShift(int position, int quantity, Date deadline,
            Map<String, MachineCleaningWindowDTO> historicalWindows) {
        Date latest = null;
        for (int side = 0; side < originals.size(); side++) {
            Date end = this.sideEndTime(side, position, quantity / originals.size());
            if (end == null || end.after(shifts.get(position).getShiftEndDateTime()) || end.after(deadline)) {
                return false;
            }
            if (latest == null || end.after(latest)) {
                latest = end;
            }
        }
        return historicalWindows == null || !this.physicalReadyTime(latest, deadline, historicalWindows).after(deadline);
    }

    /**
     * 将指定班次的物理机台合计量写入各侧结果，统一使用实际节拍及设备窗口反算完成时刻。
     *
     * @param proposed 与原机侧顺序一致的结果
     * @param position 班次在窗口中的位置
     * @param allocated 已按物理单位分配的班次数量
     */
    public void writeShiftPlan(List<LhScheduleResult> proposed, int position, int allocated) {
        int sideQty = allocated / originals.size();
        int shiftIndex = shifts.get(position).getShiftIndex();
        for (int side = 0; side < originals.size(); side++) {
            Date start = sideQty > 0 ? ShiftFieldUtil.getShiftStartTime(rawProfiles.get(side), shiftIndex) : null;
            Date end = sideQty > 0 ? this.sideEndTime(side, position, sideQty) : null;
            if (sideQty > 0 && cleaningWindows.get(side).stream()
                    .anyMatch(MachineCleaningWindowDTO::isOffMachineCleaning)) {
                start = ShiftCapacityResolverUtil.resolveSandBlastShiftPlanStartTime(deviceStops,
                        cleaningWindows.get(side), maintenanceWindows.get(side),
                        rawProfiles.get(side).getLhMachineCode(), start,
                        shifts.get(position).getShiftEndDateTime(), end);
            }
            ShiftFieldUtil.setShiftPlanQty(proposed.get(side), shiftIndex, sideQty, start, end);
        }
    }

    /**
     * 使用原始有效容量反算各侧完成时间，截断容量不得作为新的时间比例分母。
     * @param side 侧序号
     * @param position 班次位置
     * @param quantity 单侧数量
     * @return 真实完成时间
     */
    private Date sideEndTime(int side, int position, int quantity) {
        LhScheduleResult profile = rawProfiles.get(side);
        int shiftIndex = shifts.get(position).getShiftIndex();
        return ShiftCapacityResolverUtil.resolveShiftPlanEndTime(deviceStops,
                cleaningWindows.get(side), maintenanceWindows.get(side), profile.getLhMachineCode(),
                ShiftFieldUtil.getShiftStartTime(profile, shiftIndex),
                ShiftFieldUtil.getShiftEndTime(profile, shiftIndex), quantity,
                ShiftFieldUtil.getShiftPlanQty(profile, shiftIndex), context, profile, shifts.get(position));
    }
}
