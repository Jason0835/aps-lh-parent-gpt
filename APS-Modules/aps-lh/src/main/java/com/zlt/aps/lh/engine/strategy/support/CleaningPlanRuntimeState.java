package com.zlt.aps.lh.engine.strategy.support;
import cn.hutool.core.bean.BeanUtil;
import com.zlt.aps.lh.api.domain.dto.CleaningScheduleDateFillItem;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import lombok.Getter;
import lombok.Setter;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
/**
 * 当前批次独立的清洗运行态，接管原清洗回填、喷砂交接和回流余量容器。
 * 上下文原有访问器委托本对象，不维护第二套清洗账本。
 *
 * @author APS
 * @since 2026/10/19
 */
@Getter
@Setter
public final class CleaningPlanRuntimeState {
    /**
     * 按原计划主键冻结的机台来源身份；值不可变，业务快照只复制索引容器。
     */
    private final Map<Long, DeviceStopMachineSource> machineSourceMap = new LinkedHashMap<>();
    /**
     * 清洗日期回填候选，成功安排及初始化收尾跳过分别保留实际清洗日或收尾业务日。
     * 配对侧不重复回填，最终由结果落库事务按来源主键去重；取消清洗不自动删除回填项。
     */
    private List<CleaningScheduleDateFillItem> scheduleDateFillList = new ArrayList<>();
    /**
     * 已通过来源和日期校验的归一清洗窗口，按运行侧索引；独立执行额度另行保存。
     * 初始化收尾跳过仍保留事实；候选只投影副本，不能将后料的切换时刻写回来源。
     */
    private final Map<String, List<MachineCleaningWindowDTO>> sourceWindowMap = new LinkedHashMap<>();
    /**
     * 独立清洗已取得名额的实际班次起点，键为来源主键和运行侧。
     * 正规换模仅覆盖来源、不生成独立清洗；换活字块保留清洗时必须使用本名额。
     */
    private final Map<String, Date> independentQuotaStartMap = new LinkedHashMap<>();
    /**
     * 已通过来源校验但因额度不足未安排的干冰候选，保持初始化的计划时间及机台顺序。
     * 仅在正式续作排量前参与当天补位，不作为机台产能窗口或最终交替计划输出。
     */
    private final List<MachineCleaningWindowDTO> pendingDryIceWindows = new ArrayList<>();
    /**
     * 仅喷砂实际释放机台后的来源事件，保存旧SKU及机台从清洗开始释放、原模具到清洗结束
     * 才可复用以及真实余量回流三项事实；喷砂与其他停机重叠时不登记该专用处置。
     */
    private Map<String, MachineCleaningWindowDTO> releaseWindowMap = new LinkedHashMap<>();
    /**
     * 喷砂置换或离机事件，保留被移出机台容量列表的清洗事实。
     */
    private Map<String, MachineCleaningWindowDTO> sandBlastWindowMap = new LinkedHashMap<>();
    /**
     * 同SKU置换已占用的统一换模额度，键包含物理机台、来源、实际开始时间及SKU状态。
     * 同源L/R共用一个键，取消时移除身份后只回退一次；与清洗事件一同进入候选快照。
     */
    private Map<String, Date> replacementQuotaReservationMap = new LinkedHashMap<>();
    /**
     * 已有正量结果承接的独立喷砂首检，按物理来源归并双侧，保存实际首检开始班次。
     */
    private final Map<String, LhShiftConfigVO> independentInspectionQuotaMap = new LinkedHashMap<>();
    /**
     * 纯喷砂置换已登记的首检班次起点，物理事件身份与换模额度一致。
     * 取消时只回退本事件一次首检计数，候选快照与公共计数器共同恢复。
     */
    private final Map<String, Date> replacementInspectionReservationMap = new LinkedHashMap<>();
    /**
     * 仅喷砂释放后的真实回流余量，数量仍由生产策略维护。
     */
    private Map<String, Integer> remainingQtyMap = new LinkedHashMap<>();
    /**
     * 已实际下机且仍待恢复的来源运行侧，成功恢复或需求归零时移除。
     * 来源事件继续保存在releaseWindowMap，供最终计划和原因追溯。
     */
    private final Set<String> pendingRecoveryMachineCodes = new LinkedHashSet<>();
    /**
     * 当前恢复预演或提交的来源运行侧，仅在独立恢复作用域内允许领取其原模。
     */
    private String activeRecoverySourceMachineCode;

    /**
     * 历史指定承接优先保护的空闲模具，按指定运行侧保存，喷砂置换不得提前领取。
     * 正式历史阶段结束后清除，实际已提交占用继续由共享模具账本维护。
     */
    private final Map<String, List<String>> historicalMouldReservationMap = new LinkedHashMap<>();

    /**
     * 因历史模具预留失去完整替换组的喷砂来源，历史阶段结束后按真实剩余资源复评。
     */
    private final Set<String> historicalReservationBlockedMachines = new LinkedHashSet<>();

    /**
     * 本轮允许优先保留原模的运行侧及喷砂来源主键，失败来源在阶段重试时剔除。
     */
    private final Map<String, Long> typeBlockSandBlastSourceIds = new LinkedHashMap<>();

    /**
     * 无可替换模具并实际选择保留在机的清洗窗口，供指定动作首检及阶段验收使用。
     */
    private final Map<String, MachineCleaningWindowDTO> retainedTypeBlockSandBlasts = new LinkedHashMap<>();

    /**
     * 普通降模联合尝试及已兑现的同侧在机喷砂来源，供物理交接重算，仍参与生产容量计算。
     */
    private final Map<String, MachineCleaningWindowDTO> reductionTypeBlockWindows = new LinkedHashMap<>();

    /**
     * 原模跨机转移按来源运行侧索引，无候选时为空。
     */
    private final Map<String, SprayMouldCrossMachineTransfer> crossMachineTransferSources = new LinkedHashMap<>();
    /**
     * 原模跨机转移按目标运行侧索引，历史身份必须一致才能领取。
     */
    private final Map<String, SprayMouldCrossMachineTransfer> crossMachineTransferTargets = new LinkedHashMap<>();
    /**
     * 原模跨机转移按模具编码索引，避免资源预检逐次扫描全部候选。
     */
    private final Map<String, SprayMouldCrossMachineTransfer> crossMachineTransferMoulds = new LinkedHashMap<>();

    /**
     * 已发布的各来源运行侧处置；只读候选不写入。
     */
    private final Map<String, CleaningPlanResult.Event> appliedEventMap = new LinkedHashMap<>();
    /**
     * 正式约束变更版本，供候选、容量及时间缓存识别。
     */
    private long constraintVersion;
    /**
     * 只在机台刚释放到喷砂节点时提供该次联合换块的首检来源。
     *
     * @param machine 选机与正式提交共用的运行侧
     * @return 本次动作可使用的喷砂来源，机台已推进或未登记时为空
     */
    public MachineCleaningWindowDTO reductionTypeBlockWindow(MachineScheduleDTO machine) {
        if (machine == null) {
            return null;
        }
        MachineCleaningWindowDTO window = reductionTypeBlockWindows.get(machine.getMachineCode());
        return window != null && window.getCleanStartTime().equals(machine.getEstimatedEndTime()) ? window : null;
    }

    /**
     * 判断指定业务日是否需要保护独立喷砂已经占用的全日换模额度。
     *
     * @param dateKey 换模统计日期
     * @return 当天存在实际独立喷砂首检时返回 true
     */
    public boolean hasIndependentInspectionOn(String dateKey) {
        return independentInspectionQuotaMap.values().stream()
                .anyMatch(shift -> dateKey.equals(LhScheduleTimeUtil.formatDate(shift.getWorkDate())));
    }

    /**
     * 发布实际事件结论；相同事实重复复核不递增版本。
     *
     * @param event 基于实际清洗事实和正式结果的结论
     * @return 事件资源或处置是否变化
     */
    public boolean apply(CleaningPlanResult.Event event) {
        CleaningPlanResult.Event previous = appliedEventMap.get(event.getEventKey());
        if (previous == event || previous != null
                && previous.matches(event.getWindow(), event.getStatus(), event.getReason())) {
            return false;
        }
        appliedEventMap.put(event.getEventKey(), event);
        constraintVersion++;
        return true;
    }
    /**
     * 复制清洗运行态，失败尝试和班次9副本均不能回写来源事件。
     *
     * @return 独立运行态副本
     */
    public CleaningPlanRuntimeState copy() {
        CleaningPlanRuntimeState target = new CleaningPlanRuntimeState();
        target.machineSourceMap.putAll(machineSourceMap);
        target.crossMachineTransferSources.putAll(crossMachineTransferSources);
        target.crossMachineTransferTargets.putAll(crossMachineTransferTargets);
        target.crossMachineTransferMoulds.putAll(crossMachineTransferMoulds);
        target.scheduleDateFillList = scheduleDateFillList.stream()
                .map(item -> BeanUtil.copyProperties(item, CleaningScheduleDateFillItem.class))
                .collect(Collectors.toCollection(ArrayList::new));
        target.scheduleDateFillList.forEach(item -> item.setScheduleDate(copyDate(item.getScheduleDate())));
        Map<MachineCleaningWindowDTO, MachineCleaningWindowDTO> copies = new IdentityHashMap<>();
        sourceWindowMap.forEach((machineCode, windows) ->
                target.sourceWindowMap.put(machineCode, copyWindows(windows)));
        independentQuotaStartMap.forEach((key, time) -> target.independentQuotaStartMap.put(key, copyDate(time)));
        target.pendingDryIceWindows.addAll(copyWindows(pendingDryIceWindows));
        sandBlastWindowMap.forEach((key, window) -> target.sandBlastWindowMap.put(key,
                copies.computeIfAbsent(window, CleaningPlanRuntimeState::copyWindow)));
        releaseWindowMap.forEach((key, window) -> target.releaseWindowMap.put(key,
                copies.computeIfAbsent(window, CleaningPlanRuntimeState::copyWindow)));
        replacementQuotaReservationMap.forEach((key, time) ->
                target.replacementQuotaReservationMap.put(key, copyDate(time)));
        replacementInspectionReservationMap.forEach((key, time) ->
                target.replacementInspectionReservationMap.put(key, copyDate(time)));
        target.independentInspectionQuotaMap.putAll(independentInspectionQuotaMap);
        target.remainingQtyMap.putAll(remainingQtyMap);
        target.pendingRecoveryMachineCodes.addAll(pendingRecoveryMachineCodes);
        target.activeRecoverySourceMachineCode = activeRecoverySourceMachineCode;
        historicalMouldReservationMap.forEach((machine, moulds) ->
                target.historicalMouldReservationMap.put(machine, new ArrayList<>(moulds)));
        target.typeBlockSandBlastSourceIds.putAll(typeBlockSandBlastSourceIds);
        retainedTypeBlockSandBlasts.forEach((side, window) ->
                target.retainedTypeBlockSandBlasts.put(side, copies.computeIfAbsent(window, CleaningPlanRuntimeState::copyWindow)));
        reductionTypeBlockWindows.forEach((side, window) -> target.reductionTypeBlockWindows.put(side,
                copies.computeIfAbsent(window, CleaningPlanRuntimeState::copyWindow)));
        target.historicalReservationBlockedMachines.addAll(historicalReservationBlockedMachines);
        target.appliedEventMap.putAll(appliedEventMap);
        target.constraintVersion = constraintVersion;
        return target;
    }
    /**
     * 复制窗口和其中可变日期、原模具释放快照。
     *
     * @param source 来源窗口
     * @return 独立窗口；来源为空时返回空
     */
    public static MachineCleaningWindowDTO copyWindow(MachineCleaningWindowDTO source) {
        if (source == null) {
            return null;
        }
        MachineCleaningWindowDTO target = BeanUtil.copyProperties(source, MachineCleaningWindowDTO.class);
        target.setCleanStartTime(copyDate(source.getCleanStartTime()));
        target.setCleanEndTime(copyDate(source.getCleanEndTime()));
        target.setReadyTime(copyDate(source.getReadyTime()));
        target.setSandBlastInspectionStartTime(copyDate(source.getSandBlastInspectionStartTime()));
        target.setReplacementInspectionStartTime(copyDate(source.getReplacementInspectionStartTime()));
        target.setReplacementReadyTime(copyDate(source.getReplacementReadyTime()));
        target.setReplacementInspectionShiftStartTime(copyDate(source.getReplacementInspectionShiftStartTime()));
        target.setSourcePlanStartTime(copyDate(source.getSourcePlanStartTime()));
        target.setSourcePlanEndTime(copyDate(source.getSourcePlanEndTime()));
        target.setSandBlastInspectionShiftStartTime(copyDate(source.getSandBlastInspectionShiftStartTime()));
        Map<String, Date> releases = new LinkedHashMap<>();
        if (source.getMouldReleaseTimeBeforeReplacement() != null) {
            source.getMouldReleaseTimeBeforeReplacement().forEach((key, time) -> releases.put(key, copyDate(time)));
        }
        target.setMouldReleaseTimeBeforeReplacement(releases);
        return target;
    }
    /**
     * 深复制机台窗口容器。
     *
     * @param windows 来源清洗窗口
     * @return 可独立变更的窗口集合
     */
    public static List<MachineCleaningWindowDTO> copyWindows(List<MachineCleaningWindowDTO> windows) {
        return windows == null ? new ArrayList<>() : windows.stream()
                .map(CleaningPlanRuntimeState::copyWindow).collect(Collectors.toCollection(ArrayList::new));
    }
    /**
     * 复制日期值并保留JDBC返回日期的实际类型，保持恢复后的原等值契约。
     *
     * @param time 来源日期
     * @return 日期副本
     */
    private static Date copyDate(Date time) {
        return time == null ? null : (Date) time.clone();
    }
}
