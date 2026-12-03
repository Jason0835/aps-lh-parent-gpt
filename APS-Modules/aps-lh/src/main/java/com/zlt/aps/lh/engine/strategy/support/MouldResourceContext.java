package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastRecoveryService;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.HistoricalMouldCleaningTransferSupport;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.MouldStatusUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmModelInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmSkuMouldRel;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 新增链路模具资源运行态上下文。
 *
 * <p>增机台不能只判断机台是否可用，还必须按候选机台模数扣减SKU可用模具。
 * 前置指定组合与S4.5新增链路共用此运行态，不反向裁剪既有续作结果。</p>
 *
 * @author APS
 */
@Slf4j
public class MouldResourceContext {

    /** 只读取已提交的跨阶段模具释放记录；查询时刻必须由调用方明确传入。 */
    private final LhScheduleContext scheduleContext;

    /** SKU可用模具号列表，key=materialCode */
    private final Map<String, List<String>> skuAvailableMouldCodeMap;
    /** SKU台账缺失或禁用模具号列表，key=materialCode */
    private final Map<String, List<String>> skuUnavailableMouldCodeMap;
    /** SKU模具关系中存在台账缺失或禁用的标识，key=materialCode */
    private final Map<String, Boolean> skuUnavailableModelInfoMap;
    /** 机台模数，key=machineCode */
    private final Map<String, Integer> machineMouldQtyMap;
    /** 机台当前绑定的实际模具号，key=machineCode */
    private final Map<String, LinkedHashSet<String>> machineBoundMouldCodeMap;
    /** 本次排程已被SKU实际占用的模具号集合 */
    private final LinkedHashSet<String> occupiedMouldCodeSet;

    /**
     * 当前资源日期版本的台账诊断缓存，首次拒绝时按SKU创建，刷新可用性后清空。
     */
    private final Map<String, Set<MouldResourceDiagnosticCause>> skuDiagnosticCauseMap = new HashMap<>();

    private MouldResourceContext(LhScheduleContext scheduleContext,
                                 Map<String, List<String>> skuAvailableMouldCodeMap,
                                 Map<String, List<String>> skuUnavailableMouldCodeMap,
                                 Map<String, Boolean> skuUnavailableModelInfoMap,
                                 Map<String, Integer> machineMouldQtyMap,
                                 Map<String, LinkedHashSet<String>> machineBoundMouldCodeMap,
                                 LinkedHashSet<String> occupiedMouldCodeSet) {
        /*
         * 三个可用性视图会随日驱动编排的 currentScheduleDate 刷新，因此必须复制为可变 Map。
         * 机台已绑定模具和全局占用集合则保持同一运行态，刷新日期时绝不能重新构建它们。
         */
        this.scheduleContext = scheduleContext;
        this.skuAvailableMouldCodeMap =
                new LinkedHashMap<String, List<String>>(skuAvailableMouldCodeMap);
        this.skuUnavailableMouldCodeMap =
                new LinkedHashMap<String, List<String>>(skuUnavailableMouldCodeMap);
        this.skuUnavailableModelInfoMap =
                new LinkedHashMap<String, Boolean>(skuUnavailableModelInfoMap);
        this.machineMouldQtyMap = machineMouldQtyMap;
        this.machineBoundMouldCodeMap = machineBoundMouldCodeMap;
        this.occupiedMouldCodeSet = occupiedMouldCodeSet;
    }

    /**
     * 从排程上下文构建模具资源上下文。
     *
     * @param context 排程上下文
     * @return 模具资源上下文
     */
    public static MouldResourceContext from(LhScheduleContext context) {
        Map<String, Integer> mouldSharedSkuCountMap = buildMouldSharedSkuCountMap(context);
        Map<String, List<String>> skuAvailableMouldCodeMap =
                buildSkuAvailableMouldCodeMap(context, mouldSharedSkuCountMap);
        Map<String, List<String>> skuUnavailableMouldCodeMap = buildSkuUnavailableMouldCodeMap(context);
        Map<String, Boolean> skuUnavailableModelInfoMap = buildSkuUnavailableModelInfoMap(context);
        Map<String, Integer> machineMouldQtyMap = buildMachineMouldQtyMap(context);
        Map<String, LinkedHashSet<String>> machineBoundMouldCodeMap = buildMachineBoundMouldCodeMap(context);
        LinkedHashSet<String> occupiedMouldCodeSet = buildOccupiedMouldCodeSet(machineBoundMouldCodeMap);
        return new MouldResourceContext(context, skuAvailableMouldCodeMap, skuUnavailableMouldCodeMap,
                skuUnavailableModelInfoMap, machineMouldQtyMap, machineBoundMouldCodeMap, occupiedMouldCodeSet);
    }

    /**
     * 按当前业务日刷新模具到货可用性。
     *
     * <p>无台账模具是否可用依赖 {@link LhScheduleContext#getCurrentScheduleDate()} 与到货日期比较。
     * 日驱动排产从 T 推进到 T+1、T+2 时，已到货模具必须进入候选集合；但刷新只能更新静态
     * 可用性视图，不能重建 {@code occupiedMouldCodeSet} 或 {@code machineBoundMouldCodeMap}，否则
     * 已经成功上机的模具会被错误释放并允许重复分配。</p>
     *
     * @param context 排程上下文，当前业务日必须已写入 currentScheduleDate
     */
    public synchronized void refreshAvailability(LhScheduleContext context) {
        if (Objects.isNull(context)) {
            return;
        }
        Map<String, Integer> mouldSharedSkuCountMap = buildMouldSharedSkuCountMap(context);
        Map<String, List<String>> refreshedAvailableMap =
                buildSkuAvailableMouldCodeMap(context, mouldSharedSkuCountMap);
        Map<String, List<String>> refreshedUnavailableMap =
                buildSkuUnavailableMouldCodeMap(context);
        Map<String, Boolean> refreshedUnavailableModelInfoMap =
                buildSkuUnavailableModelInfoMap(context);
        skuAvailableMouldCodeMap.clear();
        skuAvailableMouldCodeMap.putAll(refreshedAvailableMap);
        skuUnavailableMouldCodeMap.clear();
        skuUnavailableMouldCodeMap.putAll(refreshedUnavailableMap);
        skuUnavailableModelInfoMap.clear();
        skuUnavailableModelInfoMap.putAll(refreshedUnavailableModelInfoMap);
        skuDiagnosticCauseMap.clear();
        log.debug("模具资源可用性按业务日刷新, scheduleDate: {}, availableSkuCount: {}, "
                        + "occupiedMouldQty: {}, boundMachineCount: {}",
                context.getCurrentScheduleDate(), skuAvailableMouldCodeMap.size(),
                occupiedMouldCodeSet.size(), machineBoundMouldCodeMap.size());
    }

    /**
     * 尝试为SKU新增候选机台分配模具。
     *
     * @param materialCode SKU编码
     * @param machineCode 机台编码
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 分配结果
     */
    public synchronized MouldResourceAllocationResult tryAllocate(String materialCode, String machineCode, Date resourceReferenceTime) {
        MouldResourceAllocationResult allocationResult = resolveAllocation(materialCode, machineCode, resourceReferenceTime);
        if (!allocationResult.isAllowed()) {
            return allocationResult;
        }
        // 正式候选成功时才改变运行态：先释放当前机台旧模具，再绑定新 SKU 模具。
        if (!CollectionUtils.isEmpty(allocationResult.getReleasedMouldCodeList())) {
            occupiedMouldCodeSet.removeAll(allocationResult.getReleasedMouldCodeList());
        }
        occupiedMouldCodeSet.addAll(allocationResult.getAllocatedMouldCodeList());
        machineBoundMouldCodeMap.put(machineCode,
                new LinkedHashSet<String>(allocationResult.getAllocatedMouldCodeList()));
        log.info("模具运行态绑定更新, materialCode: {}, machineCode: {}, releasedMouldCodes: {}, "
                        + "allocatedMouldCodes: {}",
                materialCode, machineCode, allocationResult.getReleasedMouldCodeList(),
                allocationResult.getAllocatedMouldCodeList());
        return allocationResult;
    }

    /**
     * 无副作用预检 SKU 在候选机台上的模具分配结果。
     * <p>预检和正式分配共用同一套当前绑定、可释放旧模具、全局占用和机台模数计算，
     * 但不修改已占用模具或机台绑定，确保候选失败不会产生脏状态。</p>
     *
     * @param materialCode SKU 编码
     * @param machineCode 候选机台编码
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 与正式分配同口径的模具资源结果
     */
    public synchronized MouldResourceAllocationResult previewAllocate(String materialCode, String machineCode, Date resourceReferenceTime) {
        return resolveAllocation(materialCode, machineCode, resourceReferenceTime);
    }

    /**
     * 在当前模具不足时，按已登记的原模喷砂完成节点寻找最早可分配时刻。
     * 已有其他可用模具时保留原时刻，不预占模具、不绑定接收机台，也不改变候选顺序。
     *
     * @param materialCode 待排物料
     * @param machineCode 当前竞争机台
     * @param referenceTime 原准备或模具预检时刻
     * @return 最早可分配的喷砂完成节点；无合法节点时保留原时刻，由原分配校验拒绝
     */
    public synchronized Date resolveSandBlastAvailableTime(String materialCode, String machineCode,
                                                          Date referenceTime) {
        if (Objects.isNull(referenceTime)
                || CollectionUtils.isEmpty(scheduleContext.getOnlySandBlastContinuationReleaseWindowMap())
                || this.resolveAllocation(materialCode, machineCode, referenceTime).isAllowed()) {
            return referenceTime;
        }
        List<String> availableMoulds = skuAvailableMouldCodeMap.get(materialCode);
        if (CollectionUtils.isEmpty(availableMoulds)) {
            return referenceTime;
        }
        List<Date> cleanEndTimes = scheduleContext.getOnlySandBlastContinuationReleaseWindowMap().values().stream()
                .filter(Objects::nonNull)
                .filter(MachineCleaningWindowDTO::isOffMachineCleaning)
                .filter(event -> StringUtils.isEmpty(event.getReplacementMouldCode()))
                .filter(event -> LhMouldCodeUtil.splitMouldCode(event.getMouldCode()).stream()
                        .anyMatch(availableMoulds::contains))
                .map(MachineCleaningWindowDTO::getCleanEndTime)
                .filter(Objects::nonNull)
                .filter(referenceTime::before)
                .distinct()
                .sorted()
                .collect(Collectors.toList());
        return cleanEndTimes.stream()
                .filter(time -> this.resolveAllocation(materialCode, machineCode, time).isAllowed())
                .findFirst()
                .orElse(referenceTime);
    }

    /**
     * 无副作用读取 SKU 当前日期下的有效空闲模具。
     *
     * <p>返回结果只包含已经通过现有启用状态、台账及到货日期校验，且当前未被任何机台占用或
     * 预占的模具。调用方可继续传入本次需要排除的转交模具，确保 B 的剩余模具不会包含
     * 已转给 A 的整套共用模具。</p>
     *
     * @param materialCode SKU 编码
     * @param excludedMouldCodeSet 本次额外排除的模具号
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 有效且空闲的模具号，返回副本
     */
    public synchronized List<String> resolveFreeValidMouldCodes(
            String materialCode,
            Set<String> excludedMouldCodeSet, Date resourceReferenceTime) {
        Objects.requireNonNull(resourceReferenceTime, "空闲模具查询必须提供明确的资源时刻");
        List<String> availableMouldCodeList = skuAvailableMouldCodeMap.get(materialCode);
        if (CollectionUtils.isEmpty(availableMouldCodeList)) {
            return new ArrayList<String>(0);
        }
        List<String> resultList = new ArrayList<String>(availableMouldCodeList.size());
        for (String mouldCode : availableMouldCodeList) {
            if (occupiedMouldCodeSet.contains(mouldCode)
                    || this.isUnavailableAtResourceTime(mouldCode, resourceReferenceTime, null)
                    || (!CollectionUtils.isEmpty(excludedMouldCodeSet)
                    && excludedMouldCodeSet.contains(mouldCode))) {
                continue;
            }
            resultList.add(mouldCode);
        }
        return resultList;
    }

    /**
     * 读取机台当前实际绑定模具号。
     *
     * @param machineCode 运行态机台编码
     * @return 当前绑定模具号副本；无实际绑定时返回空集合
     */
    public synchronized LinkedHashSet<String> resolveMachineBoundMouldCodes(String machineCode) {
        Set<String> mouldCodeSet = machineBoundMouldCodeMap.get(machineCode);
        return CollectionUtils.isEmpty(mouldCodeSet)
                ? new LinkedHashSet<String>(0) : new LinkedHashSet<String>(mouldCodeSet);
    }

    /**
     * 在实际空闲组中排除历史指定承接的预留，供各喷砂替换入口共用。
     * 历史承接仍按原资源内核领取模具，预留不改变其动作顺序或提前提交真实占用。
     *
     * @param materialCode 喷砂来源物料
     * @param excludedMouldCodes 应排除的原模具
     * @param resourceTime 实际置换时刻
     * @return 扣除历史预留后的有效空闲模具副本
     */
    public synchronized List<String> resolveSandBlastReplacementMouldCodes(String materialCode,
            Set<String> excludedMouldCodes, Date resourceTime) {
        Set<String> excluded = new LinkedHashSet<>(excludedMouldCodes);
        scheduleContext.getCleaningPlanRuntimeState().getHistoricalMouldReservationMap()
                .values().forEach(excluded::addAll);
        return this.resolveFreeValidMouldCodes(materialCode, excluded, resourceTime);
    }

    /**
     * 判断给定模具是否全部属于 SKU 当前日期下的有效模具关系。
     *
     * @param materialCode SKU 编码
     * @param mouldCodeSet 待校验模具号
     * @return true-全部有效；false-至少一个模具无有效关系或状态不可用
     */
    public synchronized boolean areAllMouldCodesValidForSku(
            String materialCode,
            Set<String> mouldCodeSet) {
        List<String> availableMouldCodeList = skuAvailableMouldCodeMap.get(materialCode);
        return !CollectionUtils.isEmpty(mouldCodeSet)
                && !CollectionUtils.isEmpty(availableMouldCodeList)
                && availableMouldCodeList.containsAll(mouldCodeSet);
    }

    /**
     * 按预演确认的精确模具号正式更新机台绑定。
     *
     * <p>A 接管时，强制模具就是当前机台可释放的原在机模具；B 正式迁移时，强制模具来自
     * 预演成功结果。该入口仍校验机台模数、SKU 有效关系和实时占用，防止预演到提交之间
     * 出现同一模具被两个机台重复占用。</p>
     *
     * @param materialCode SKU 编码
     * @param machineCode 目标机台编码
     * @param forcedMouldCodeList 预演确认的精确模具号
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 正式分配结果
     */
    public synchronized MouldResourceAllocationResult tryAllocateExact(
            String materialCode,
            String machineCode,
            List<String> forcedMouldCodeList, Date resourceReferenceTime) {
        MouldResourceAllocationResult allocationResult = resolveExactAllocation(
                materialCode, machineCode, forcedMouldCodeList, resourceReferenceTime);
        if (!allocationResult.isAllowed()) {
            return allocationResult;
        }
        if (!CollectionUtils.isEmpty(allocationResult.getReleasedMouldCodeList())) {
            occupiedMouldCodeSet.removeAll(allocationResult.getReleasedMouldCodeList());
        }
        occupiedMouldCodeSet.addAll(allocationResult.getAllocatedMouldCodeList());
        machineBoundMouldCodeMap.put(machineCode,
                new LinkedHashSet<String>(allocationResult.getAllocatedMouldCodeList()));
        log.info("模具运行态按置换预演精确绑定, materialCode: {}, machineCode: {}, "
                        + "releasedMouldCodes: {}, allocatedMouldCodes: {}",
                materialCode, machineCode, allocationResult.getReleasedMouldCodeList(),
                allocationResult.getAllocatedMouldCodeList());
        return allocationResult;
    }

    /**
     * B 迁移预演时仅从协调器确认的空闲剩余模具中分配。
     *
     * <p>与普通分配不同，本入口不会把候选新机台当前绑定模具视为 B 的可用模具；这些模具在
     * 预演开始时属于已占用资源，不满足“B 必须携带除转交模具外的剩余可用模具”条件。</p>
     *
     * @param materialCode B 物料编码
     * @param machineCode 候选新机台
     * @param allowedMouldCodeList 已完成全部排除的空闲剩余模具
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 正式分配结果
     */
    public synchronized MouldResourceAllocationResult tryAllocateFromAllowed(
            String materialCode,
            String machineCode,
            List<String> allowedMouldCodeList, Date resourceReferenceTime) {
        Objects.requireNonNull(resourceReferenceTime, "限定模具分配必须提供明确的资源时刻");
        int requiredMouldQty = resolveRequiredMouldQty(machineCode);
        List<String> availableMouldCodeList = skuAvailableMouldCodeMap.get(materialCode);
        List<String> allocatedMouldCodeList = new ArrayList<String>(requiredMouldQty);
        if (!CollectionUtils.isEmpty(allowedMouldCodeList)
                && !CollectionUtils.isEmpty(availableMouldCodeList)) {
            for (String mouldCode : allowedMouldCodeList) {
                if (!availableMouldCodeList.contains(mouldCode)
                        || occupiedMouldCodeSet.contains(mouldCode)
                        || this.isUnavailableAtResourceTime(mouldCode, resourceReferenceTime, machineCode)
                        || allocatedMouldCodeList.contains(mouldCode)) {
                    continue;
                }
                allocatedMouldCodeList.add(mouldCode);
                if (allocatedMouldCodeList.size() >= requiredMouldQty) {
                    break;
                }
            }
        }
        if (allocatedMouldCodeList.size() < requiredMouldQty) {
            MouldResourceAllocationResult rejectedResult = MouldResourceAllocationResult.rejected(
                    requiredMouldQty,
                    CollectionUtils.isEmpty(availableMouldCodeList) ? 0 : availableMouldCodeList.size(),
                    0, allocatedMouldCodeList.size(),
                    Collections.<String>emptyList(),
                    skuUnavailableMouldCodeMap.get(materialCode),
                    resolveInsufficientReason(materialCode));
            rejectedResult.setMachineCode(machineCode);
            this.attachRejectionDiagnostic(rejectedResult, materialCode, resourceReferenceTime,
                    rejectedResult.getAvailableMouldQty(), true, false);
            return rejectedResult;
        }
        Set<String> releasableMouldCodeSet = machineBoundMouldCodeMap.get(machineCode);
        List<String> releasedMouldCodeList = CollectionUtils.isEmpty(releasableMouldCodeSet)
                ? Collections.<String>emptyList()
                : new ArrayList<String>(releasableMouldCodeSet);
        MouldResourceAllocationResult allowedResult = MouldResourceAllocationResult.allowed(
                requiredMouldQty,
                availableMouldCodeList.size(),
                0,
                Math.max(0, allowedMouldCodeList.size() - allocatedMouldCodeList.size()),
                allocatedMouldCodeList,
                releasedMouldCodeList);
        allowedResult.setMachineCode(machineCode);
        if (!CollectionUtils.isEmpty(releasedMouldCodeList)) {
            occupiedMouldCodeSet.removeAll(releasedMouldCodeList);
        }
        occupiedMouldCodeSet.addAll(allocatedMouldCodeList);
        machineBoundMouldCodeMap.put(
                machineCode, new LinkedHashSet<String>(allocatedMouldCodeList));
        log.info("B 迁移预演仅从空闲剩余模具分配, materialCode: {}, machineCode: {}, "
                        + "releasedMouldCodes: {}, allocatedMouldCodes: {}",
                materialCode, machineCode, releasedMouldCodeList, allocatedMouldCodeList);
        return allowedResult;
    }

    /**
     * 计算指定机台使用精确模具号的分配结果。
     *
     * @param materialCode SKU 编码
     * @param machineCode 目标机台编码
     * @param forcedMouldCodeList 指定模具号
     * @param resourceReferenceTime 明确的资源查询或正式切换时刻
     * @return 无副作用分配结果
     */
    private MouldResourceAllocationResult resolveExactAllocation(
            String materialCode,
            String machineCode,
            List<String> forcedMouldCodeList, Date resourceReferenceTime) {
        Objects.requireNonNull(resourceReferenceTime, "精确模具分配必须提供明确的资源时刻");
        int requiredMouldQty = resolveRequiredMouldQty(machineCode);
        List<String> availableMouldCodeList = skuAvailableMouldCodeMap.get(materialCode);
        LinkedHashSet<String> forcedMouldCodeSet = CollectionUtils.isEmpty(forcedMouldCodeList)
                ? new LinkedHashSet<String>(0)
                : new LinkedHashSet<String>(forcedMouldCodeList);
        LinkedHashSet<String> releasableMouldCodeSet = machineBoundMouldCodeMap.get(machineCode);
        List<String> occupiedForcedMouldCodeList = resolveOccupiedSkuMouldCodeList(
                new ArrayList<String>(forcedMouldCodeSet), releasableMouldCodeSet, resourceReferenceTime, machineCode);
        int availableMouldQty = CollectionUtils.isEmpty(availableMouldCodeList)
                ? 0 : availableMouldCodeList.size();
        if (forcedMouldCodeSet.size() != requiredMouldQty
                || CollectionUtils.isEmpty(availableMouldCodeList)
                || !availableMouldCodeList.containsAll(forcedMouldCodeSet)
                || !CollectionUtils.isEmpty(occupiedForcedMouldCodeList)) {
            MouldResourceAllocationResult rejectedResult = MouldResourceAllocationResult.rejected(
                    requiredMouldQty, availableMouldQty, occupiedForcedMouldCodeList.size(),
                    resolveFreeValidMouldCodes(materialCode, Collections.<String>emptySet(), resourceReferenceTime).size(),
                    occupiedForcedMouldCodeList, skuUnavailableMouldCodeMap.get(materialCode),
                    resolveInsufficientReason(materialCode));
            rejectedResult.setMachineCode(machineCode);
            List<MdmSkuMouldRel> relations = CollectionUtils.isEmpty(scheduleContext.getSkuMouldRelMap())
                    ? null : scheduleContext.getSkuMouldRelMap().get(materialCode);
            Set<String> definedCodes = CollectionUtils.isEmpty(relations) ? Collections.emptySet() : relations.stream()
                    .filter(Objects::nonNull).map(MdmSkuMouldRel::getMouldCode).filter(StringUtils::isNotBlank)
                    .map(String::trim).collect(java.util.stream.Collectors.toSet());
            this.attachRejectionDiagnostic(rejectedResult, materialCode, resourceReferenceTime, forcedMouldCodeSet.size(),
                    forcedMouldCodeSet.size() != requiredMouldQty
                            || (!CollectionUtils.isEmpty(availableMouldCodeList)
                            && !availableMouldCodeList.containsAll(forcedMouldCodeSet)),
                    !definedCodes.containsAll(forcedMouldCodeSet));
            return rejectedResult;
        }
        List<String> releasedMouldCodeList = CollectionUtils.isEmpty(releasableMouldCodeSet)
                ? Collections.<String>emptyList() : new ArrayList<String>(releasableMouldCodeSet);
        MouldResourceAllocationResult allowedResult = MouldResourceAllocationResult.allowed(
                requiredMouldQty, availableMouldQty, 0,
                Math.max(0, availableMouldQty - forcedMouldCodeSet.size()),
                new ArrayList<String>(forcedMouldCodeSet), releasedMouldCodeList);
        allowedResult.setMachineCode(machineCode);
        return allowedResult;
    }

    /**
     * 原异料换活字块模具不可用时，按本SKU既有模具序选择完整非原组，冻结正规换模候选。
     * 仅设置候选执行决定，不占用模具；后续精确分配仍校验实际资源时刻和完整时间轴。
     *
     * @param event 本次有效历史任务
     * @param resourceTime 机台与模具资源查询时刻
     * @return 本次原组或替代组的实时资源校验结果
     */
    public synchronized MouldResourceAllocationResult previewHistoricalAllocation(PreviousAlternatePlanReleaseEvent event, Date resourceTime) {
        if (scheduleContext.getCleaningPlanRuntimeState().getCrossMachineTransferTargets().containsKey(event.getMachineCode())
                || event.getExecutionPlan() != null
                || StringUtils.equals(event.getPlan().getBeforeMaterialCode(), event.getPlan().getAfterMaterialCode())
                || event.resolveProductionRole() == PreviousAlternatePlanReleaseEvent.ProductionRole.SAME_MATERIAL_ACTION) {
            return this.resolveAllocation(event.getPlan().getAfterMaterialCode(), event.getMachineCode(), resourceTime);
        }
        PreviousAlternateActionPlan original = PreviousAlternateActionPlan.resolve(scheduleContext, event);
        if (!MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(original.getChangeMouldType())) {
            return this.resolveAllocation(event.getPlan().getAfterMaterialCode(), event.getMachineCode(), resourceTime);
        }
        String materialCode = event.getPlan().getAfterMaterialCode();
        MouldResourceAllocationResult originalAllocation = this.resolveExactAllocation(materialCode,
                event.getMachineCode(), new ArrayList<>(original.getOriginalMouldCodes()), resourceTime);
        if (originalAllocation.isAllowed()) {
            return originalAllocation;
        }
        // 直接消费日级有效模具索引及占用集合；不全量扫描机台或枚举模具组合。
        int requiredQty = this.resolveRequiredMouldQty(event.getMachineCode());
        List<String> alternatives = this.resolveFreeValidMouldCodes(
                materialCode, original.getOriginalMouldCodes(), resourceTime);
        if (alternatives.size() < requiredQty) {
            return originalAllocation;
        }
        List<String> selected = new ArrayList<>(alternatives.subList(0, requiredQty));
        MouldResourceAllocationResult replacement = this.resolveExactAllocation(
                materialCode, event.getMachineCode(), selected, resourceTime);
        if (!replacement.isAllowed()) {
            return replacement;
        }
        String reason = "原完整模具组不可用，按正规换模评估完整替代组：" + originalAllocation.getSkipReason();
        event.setExecutionPlan(new PreviousAlternateExecutionPlan(
                original.withRegularReplacement(reason), selected, resourceTime.getTime()));
        log.info("历史指定替代模具候选, 工厂={}, 批次={}, 计划ID={}, 机台={}, 后料={}, 状态={}, "
                        + "原动作=02, 本次动作=01, 原模具={}, 替代模具={}, 资源时刻={}, 原组拒绝={}, 阶段={}",
                scheduleContext.getFactoryCode(), scheduleContext.getBatchNo(), event.getPlan().getId(),
                event.getMachineCode(), materialCode, event.getPlan().getProductStatus(),
                original.getOriginalMouldCodes(), selected, resourceTime, originalAllocation.getSkipReason(),
                scheduleContext.isPreviousAlternateGroupPreview() ? "关联预演" : "正式候选");
        return replacement;
    }

    /**
     * 使用候选真实月计划及历史身份预检首选完整组，供历史等待和预留复用。
     * 没有合法组合时保留原分配器的资源诊断，不改变已经冻结的精确重放。
     *
     * @param sku 历史后料及月计划来源
     * @param machine 目标机台
     * @param resourceTime 实际资源时刻
     * @return 首选完整组的资源结果或原有失败诊断
     */
    public synchronized MouldResourceAllocationResult previewPreferredAllocation(SkuScheduleDTO sku,
            MachineScheduleDTO machine, Date resourceTime) {
        List<MouldSelectionDecision> choices = this.previewSelectionCandidates(sku, machine, resourceTime, Collections.emptySet());
        return choices.isEmpty() ? this.resolveAllocation(sku.getMaterialCode(), machine.getMachineCode(), resourceTime)
                : this.resolveExactAllocation(sku.getMaterialCode(), machine.getMachineCode(), choices.get(0).getMouldCodes(), resourceTime);
    }

    /**
     * 按本次物料、历史身份及场景构造有限的合法完整组合，不修改资源账本。
     * 每个来源最多构造一组，另保留原组的合法动作；不枚举模具组合。
     *
     * @param sku 当前物料状态及月计划来源
     * @param machine 当前运行侧
     * @param resourceTime 明确资源时刻
     * @param excluded 本次成对候选已经选用的模具
     * @return 按指定优先级及动作偏好排序的完整组合
     */
    public synchronized List<MouldSelectionDecision> previewSelectionCandidates(SkuScheduleDTO sku,
            MachineScheduleDTO machine, Date resourceTime, Set<String> excluded) {
        if (sku == null || machine == null || resourceTime == null) {
            return Collections.emptyList();
        }
        String machineCode = machine.getMachineCode();
        String materialCode = sku.getMaterialCode();
        MouldSelectionDecision frozen = scheduleContext.getActiveMouldSelections().get(machineCode);
        if (frozen != null && frozen.matches(sku, machineCode)) {
            return this.resolveExactAllocation(materialCode, machineCode, frozen.getMouldCodes(), resourceTime).isAllowed()
                    ? Collections.singletonList(frozen) : Collections.emptyList();
        }
        MouldSelectionPolicy.Preference preference = MouldSelectionPolicy.preference(scheduleContext, sku, machineCode);
        Set<String> original = MouldSelectionPolicy.actualMoulds(scheduleContext, machineCode);
        PreviousAlternatePlanReleaseEvent event = scheduleContext.getActivePreviousAlternateEvent();
        if (event != null && (!StringUtils.equals(event.getMachineCode(), machineCode)
                || !scheduleContext.matchesPreviousAlternateAfterMaterial(event.getPlan(), materialCode, sku.getProductStatus()))) {
            event = null;
        }
        // 配对侧只借本侧指令确认原模前料；精确重放、资源领取仍由当前主侧事件控制。
        PreviousAlternatePlanReleaseEvent relationEvent = event;
        if (relationEvent == null && !excluded.isEmpty() && preference.getPlanId() != null) {
            relationEvent = this.resolvePairedPreparationEvent(sku, machineCode, preference.getPlanId(), original);
        }
        List<String> replayMoulds = scheduleContext.getPreviousAlternatePlannedMouldMap().get(machineCode);
        boolean fixed = HistoricalMouldCleaningTransferSupport.resolveCrossMachineSource(scheduleContext, machineCode) != null
                || !CollectionUtils.isEmpty(replayMoulds) || StringUtils.isNotBlank(scheduleContext.getCleaningPlanRuntimeState().getActiveRecoverySourceMachineCode())
                || !CollectionUtils.isEmpty(scheduleContext.resolveOnlySandBlastRequeueEvents(sku))
                || scheduleContext.isScheduleSubstitutionSku(sku)
                || event != null && (HistoricalMouldCleaningTransferSupport.resolveReceivingSource(
                        scheduleContext, event.getPlan()) != null
                        || scheduleContext.getPreviousAlternatePlannedMouldMap().containsKey(machineCode));
        if (fixed) {
            MouldResourceAllocationResult allocation = CollectionUtils.isEmpty(replayMoulds)
                    ? this.resolveAllocation(materialCode, machineCode, resourceTime)
                    : this.resolveExactAllocation(materialCode, machineCode, replayMoulds, resourceTime);
            if (!allocation.isAllowed() || !Collections.disjoint(excluded, allocation.getAllocatedMouldCodeList())) {
                return Collections.emptyList();
            }
            String action = this.canRetainTypeBlock(sku, machine, original, allocation.getAllocatedMouldCodeList(), relationEvent)
                    ? MouldChangeTypeEnum.TYPE_BLOCK.getCode() : MouldChangeTypeEnum.REGULAR.getCode();
            if (event != null && event.getExecutionPlan() != null) {
                action = event.getExecutionPlan().getAction().getChangeMouldType();
            }
            if (StringUtils.isNotBlank(scheduleContext.getCleaningPlanRuntimeState().getActiveRecoverySourceMachineCode())) {
                action = MouldChangeTypeEnum.REGULAR.getCode();
            }
            MouldSelectionDecision fixedDecision = this.selectionDecision(sku, machineCode, original,
                    allocation.getAllocatedMouldCodeList(), action, preference, resourceTime, "精确来源组合保持原资源边界");
            if (!CollectionUtils.isEmpty(replayMoulds) && event == null
                    && MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(action)) {
                // 配对侧也只能重放原组；主侧的已确认动作决定整机按01还是02执行。
                return java.util.Arrays.asList(fixedDecision, this.selectionDecision(sku, machineCode, original,
                        allocation.getAllocatedMouldCodeList(), MouldChangeTypeEnum.REGULAR.getCode(), preference,
                        resourceTime, "配对侧原组精确重放正规动作"));
            }
            return Collections.singletonList(fixedDecision);
        }
        int required = this.resolveRequiredMouldQty(machineCode);
        Set<String> releasable = machineBoundMouldCodeMap.get(machineCode);
        List<String> available = skuAvailableMouldCodeMap.getOrDefault(materialCode, Collections.emptyList());
        List<String> legal = available.stream()
                .filter(code -> !excluded.contains(code) && !this.isUnavailableAtResourceTime(code, resourceTime, machineCode))
                .filter(code -> !occupiedMouldCodeSet.contains(code) || releasable != null && releasable.contains(code))
                .collect(Collectors.toList());
        boolean sameMaterialAction = event != null && event.resolveProductionRole()
                == PreviousAlternatePlanReleaseEvent.ProductionRole.SAME_MATERIAL_ACTION;
        boolean singleReplacement = sameMaterialAction && event.isSingleMouldReplacement();
        Set<String> retained = singleReplacement ? event.getRetainedMouldCodes() : Collections.emptySet();
        List<String> replacementPool = sameMaterialAction
                ? legal.stream().filter(code -> !original.contains(code)).collect(Collectors.toList()) : legal;
        List<MouldSelectionDecision> candidates = new ArrayList<>();
        Set<Set<String>> seen = new LinkedHashSet<>();
        for (int tier = 0; tier < 3; tier++) {
            List<String> ordered = preference.order(replacementPool, tier);
            if (singleReplacement && (original.size() != required || retained.size() != required - 1)) {
                continue;
            }
            int needed = required - retained.size();
            if (ordered.size() < needed) {
                continue;
            }
            List<String> selected = new ArrayList<>(retained);
            selected.addAll(ordered.subList(0, needed));
            if (!seen.add(new LinkedHashSet<>(selected)) || !this.resolveExactAllocation(materialCode, machineCode, selected, resourceTime).isAllowed()) {
                continue;
            }
            String action = this.canRetainTypeBlock(sku, machine, original, selected, relationEvent)
                    ? MouldChangeTypeEnum.TYPE_BLOCK.getCode() : MouldChangeTypeEnum.REGULAR.getCode();
            candidates.add(this.selectionDecision(sku, machineCode, original, selected, action,
                    preference, resourceTime, "来源层级=" + tier + "；不可用指定模具已按资源及完整组约束排除"));
            if (MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(action)) {
                candidates.add(this.selectionDecision(sku, machineCode, original, selected,
                        MouldChangeTypeEnum.REGULAR.getCode(), preference, resourceTime, "完整原组可按正规换模重装，供历史类型优先及整机配对回退"));
            }
        }
        // 同料整组禁止新旧混搭；只有没有完整替代组时才允许原整组。单副换模不得回装原组兜底。
        if (!singleReplacement && (!sameMaterialAction || candidates.isEmpty()
                || MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(preference.getActionType()))
                && original.size() == required && Collections.disjoint(original, excluded)
                && this.resolveExactAllocation(materialCode, machineCode, new ArrayList<>(original), resourceTime).isAllowed()) {
            String action = this.canRetainTypeBlock(sku, machine, original, new ArrayList<>(original), relationEvent)
                    ? MouldChangeTypeEnum.TYPE_BLOCK.getCode() : MouldChangeTypeEnum.REGULAR.getCode();
            MouldSelectionDecision originalDecision = this.selectionDecision(sku, machineCode, original,
                    new ArrayList<>(original), action, preference, resourceTime, "完整原组合法回退");
            if (candidates.stream().noneMatch(candidate -> new LinkedHashSet<>(candidate.getMouldCodes()).equals(original)
                    && candidate.getActionType().equals(originalDecision.getActionType()))) {
                candidates.add(originalDecision);
            }
            if (MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(action)) {
                candidates.add(this.selectionDecision(sku, machineCode, original, new ArrayList<>(original),
                        MouldChangeTypeEnum.REGULAR.getCode(), preference, resourceTime, "完整原组可按正规换模重装，供历史类型优先及整机配对回退"));
            }
        }
        candidates.sort(preference::compare);
        return candidates;
    }

    /**
     * 按已匹配且未消费的本侧计划，确认同班整机承接的真实前料或后料待准备身份。
     *
     * @param sku 指定后物料及状态
     * @param machineCode 配对侧运行机台
     * @param planId 配对侧模具偏好已核对的历史计划编号
     * @param original 本侧实际完整装机组
     * @return 本侧仍保留历史原模的准备事件，条件不符时返回空
     */
    private PreviousAlternatePlanReleaseEvent resolvePairedPreparationEvent(SkuScheduleDTO sku, String machineCode,
            Long planId, Set<String> original) {
        PreviousAlternatePlanReleaseEvent primary = scheduleContext.getActivePreviousAlternateEvent();
        if (primary == null || primary.getPlannedShiftStartTime() == null
                || !scheduleContext.isPreviousAlternateAction(sku, primary.getMachineCode())
                || !machineCode.equals(LhSingleControlMachineUtil.resolvePairMachineCode(primary.getMachineCode()))) {
            return null;
        }
        PreviousAlternatePlanReleaseEvent pair = scheduleContext.getPreviousAlternateReleaseEventMap().get(machineCode);
        if (pair == null || pair.getPlan() == null || !planId.equals(pair.getPlan().getId())
                || !primary.getPlannedShiftStartTime().equals(pair.getPlannedShiftStartTime())
                || pair.isOriginalMouldsTransferred() || !original.equals(pair.getOriginalMouldCodes())) {
            return null;
        }
        PreviousAlternatePlanReleaseEvent.ProductionRole role = pair.resolveProductionRole();
        if (role != PreviousAlternatePlanReleaseEvent.ProductionRole.AFTER_MATERIAL_PREPARATION
                && role != PreviousAlternatePlanReleaseEvent.ProductionRole.BEFORE_MATERIAL_PRODUCTION) {
            return null;
        }
        // 普通整机提交只在配对结果上登记前料展示来源，也代表本侧已执行过该指令。
        for (LhScheduleResult assigned : scheduleContext.getMachineAssignmentMap()
                .getOrDefault(machineCode, Collections.emptyList())) {
            if (scheduleContext.getPreviousAlternateBeforeMaterialSourceMap().get(assigned) == pair.getPlan()) {
                return null;
            }
        }
        return pair;
    }

    /**
     * 核对换块必须保留真实完整组；历史后料快照不能冒充前料共模事实。
     *
     * @param sku 后物料
     * @param machine 实际机台
     * @param original 原组
     * @param selected 目标组
     * @param event 当前精确历史事件，可为空
     * @return 是否可执行换活字块
     */
    private boolean canRetainTypeBlock(SkuScheduleDTO sku, MachineScheduleDTO machine, Set<String> original,
            List<String> selected, PreviousAlternatePlanReleaseEvent event) {
        if (original.size() != this.resolveRequiredMouldQty(machine.getMachineCode())
                || !original.equals(new LinkedHashSet<>(selected))
                || !this.areAllMouldCodesValidForSku(sku.getMaterialCode(), original)
                || ContinuationSandBlastRecoveryService.isRecoveryCandidate(sku)) {
            return false;
        }
        if (event != null) {
            if (event.resolveProductionRole() == PreviousAlternatePlanReleaseEvent.ProductionRole.SAME_MATERIAL_ACTION) {
                return MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(event.getPlan().getChangeMouldType());
            }
            String before = event.resolveProductionRole() == PreviousAlternatePlanReleaseEvent.ProductionRole.AFTER_MATERIAL_PREPARATION
                    ? event.getPlan().getBeforeMaterialCode() : event.getMaterialCode();
            Set<String> beforeMoulds = scheduleContext.getSkuMouldRelMap().getOrDefault(before, Collections.emptyList())
                    .stream().filter(Objects::nonNull).map(MdmSkuMouldRel::getMouldCode).collect(Collectors.toSet());
            return StringUtils.isNotBlank(before) && beforeMoulds.containsAll(original);
        }
        return StringUtils.isNotBlank(machine.getCurrentMaterialCode())
                && !StringUtils.equals(machine.getCurrentMaterialCode(), sku.getMaterialCode())
                && scheduleContext.getSkuMouldRelMap().getOrDefault(machine.getCurrentMaterialCode(), Collections.emptyList())
                .stream().filter(Objects::nonNull).map(MdmSkuMouldRel::getMouldCode).collect(Collectors.toSet()).containsAll(original);
    }

    /**
     * 将资源核验成功的组转换为可追溯决定。
     *
     * @param sku 后物料状态
     * @param machineCode 运行侧
     * @param original 原组
     * @param selected 完整目标组
     * @param action 实际动作
     * @param preference 偏好来源
     * @param resourceTime 资源时刻
     * @param reason 决策原因
     * @return 不可变模具决定
     */
    private MouldSelectionDecision selectionDecision(SkuScheduleDTO sku, String machineCode, Set<String> original,
            List<String> selected, String action, MouldSelectionPolicy.Preference preference, Date resourceTime, String reason) {
        Set<String> available = new java.util.HashSet<>(skuAvailableMouldCodeMap.getOrDefault(
                sku.getMaterialCode(), Collections.emptyList()));
        Set<String> selectedSet = new java.util.HashSet<>(selected);
        Set<String> bound = machineBoundMouldCodeMap.getOrDefault(machineCode, new LinkedHashSet<>());
        Map<String, String> skipped = new LinkedHashMap<>();
        preference.getRanks().keySet().stream().filter(code -> !selectedSet.contains(code)).forEach(code -> {
            String skipReason;
            if (!available.contains(code)) {
                skipReason = "不适配后料或台账/到货不可用";
            } else if (this.isUnavailableAtResourceTime(code, resourceTime, machineCode)) {
                skipReason = "未到真实释放/清洗完成时刻或恢复预留";
            } else if (occupiedMouldCodeSet.contains(code) && !bound.contains(code)) {
                skipReason = "其他机台占用";
            } else {
                skipReason = "完整组约束、数量已满足或前序方案回退";
            }
            skipped.put(code, skipReason);
        });
        return new MouldSelectionDecision(machineCode, sku.getMaterialCode(), sku.getProductStatus(), action,
                original, selected, preference.sources(selected), preference.getPlanId(), resourceTime.getTime(),
                reason + "；历史类型=" + preference.getActionType() + "；未选指定=" + skipped);
    }

    /**
     * 从当前SKU的有效模具索引提取窗口内释放时刻，避免历史重试扫描全工厂释放集合。
     *
     * @param materialCode 指定后物料
     * @param afterTime 当前已尝试的资源时刻
     * @param deadline 本次允许准备截止
     * @return 去重且按时间升序排列的后续资源时刻
     */
    public synchronized List<Date> resolveMouldReleaseTimes(String materialCode, Date afterTime, Date deadline) {
        return skuAvailableMouldCodeMap.getOrDefault(materialCode, Collections.emptyList()).stream()
                .map(code -> HistoricalMouldCleaningTransferSupport.resolveMouldReleaseTime(scheduleContext, code))
                .filter(Objects::nonNull)
                .filter(time -> time.after(afterTime) && time.before(deadline))
                .distinct().sorted().collect(java.util.stream.Collectors.toList());
    }

    /**
     * 判断 SKU 是否存在需要进入模具运行态预检的模具关系定义。
     * <p>没有任何模具关系的 SKU 保持原候选筛选语义，由后续正式分配链路暴露基础数据问题；
     * 只要存在关系（包括台账缺失或禁用关系），候选筛选就必须执行实时模具预检。</p>
     *
     * @param materialCode SKU 编码
     * @return true-存在模具关系定义，false-完全没有模具关系
     */
    public boolean hasMouldResourceDefinition(String materialCode) {
        return skuAvailableMouldCodeMap.containsKey(materialCode)
                || skuUnavailableMouldCodeMap.containsKey(materialCode);
    }

    /**
     * 按当前来源作用域只读计算候选机台的模具分配结果。
     * 喷砂来源精确领取冻结原模或备用组，其他来源沿用各自资源规则。
     *
     * @param materialCode 待排物料编码
     * @param machineCode 目标运行侧
     * @param resourceReferenceTime 本次明确的资源时刻
     * @return 当前资源时刻的完整模具分配决定
     */
    private MouldResourceAllocationResult resolveAllocation(String materialCode, String machineCode, Date resourceReferenceTime) {
        Objects.requireNonNull(resourceReferenceTime, "模具分配必须提供明确的资源时刻");
        MouldSelectionDecision decision = scheduleContext.getActiveMouldSelections().get(machineCode);
        if (decision != null && decision.matches(materialCode, machineCode)) {
            return this.resolveExactAllocation(materialCode, machineCode, decision.getMouldCodes(), resourceReferenceTime);
        }

        MachineCleaningWindowDTO transferSource = HistoricalMouldCleaningTransferSupport
                .resolveCrossMachineSource(scheduleContext, machineCode);
        if (transferSource != null && StringUtils.equals(materialCode, transferSource.getSourceMaterialCode())) {
            return this.resolveExactAllocation(materialCode, machineCode,
                    new ArrayList<>(LhMouldCodeUtil.splitMouldCode(transferSource.getMouldCode())), resourceReferenceTime);
        }
        int requiredMouldQty = resolveRequiredMouldQty(machineCode);
        String recoverySource = scheduleContext.getCleaningPlanRuntimeState().getActiveRecoverySourceMachineCode();
        if (StringUtils.isNotBlank(recoverySource)) {
            return this.resolveExactAllocation(materialCode, machineCode,
                    ContinuationSandBlastRecoveryService.resolveRecoveryMouldCodes(
                            scheduleContext, recoverySource, machineCode), resourceReferenceTime);
        }
        PreviousAlternatePlanReleaseEvent event = scheduleContext.getActivePreviousAlternateEvent();
        if (Objects.nonNull(event) && StringUtils.equals(machineCode, event.getMachineCode())
                && StringUtils.equals(materialCode, event.getPlan().getAfterMaterialCode())) {
            MachineCleaningWindowDTO cleaningSource =
                    HistoricalMouldCleaningTransferSupport.resolveReceivingSource(scheduleContext, event.getPlan());
            if (cleaningSource != null) {
                // 指定旧模必须整组等待清洗；不能因其他备模空闲改用另一组。
                return this.resolveExactAllocation(materialCode, machineCode,
                        new ArrayList<>(LhMouldCodeUtil.splitMouldCode(cleaningSource.getMouldCode())),
                        resourceReferenceTime);
            }
            if (event.getExecutionPlan() != null) {
                return this.resolveExactAllocation(materialCode, machineCode,
                        event.getExecutionPlan().getMouldCodes(), resourceReferenceTime);
            }
            List<String> plannedMoulds = scheduleContext.getPreviousAlternatePlannedMouldMap().get(machineCode);
            if (!CollectionUtils.isEmpty(plannedMoulds)) {
                return this.resolveExactAllocation(materialCode, machineCode, plannedMoulds, resourceReferenceTime);
            }
            PreviousAlternateActionPlan action = PreviousAlternateActionPlan.resolve(scheduleContext, event);
            if (MouldChangeTypeEnum.TYPE_BLOCK.getCode().equals(action.getChangeMouldType())) {
                // 实际换活字块使用冻结的原完整模具组，关系判定不豁免真实时刻与占用校验。
                return this.resolveExactAllocation(materialCode, machineCode,
                        new ArrayList<String>(action.getOriginalMouldCodes()), resourceReferenceTime);
            }
            if (StringUtils.equals(event.getMaterialCode(), materialCode)) {
                // 同料L/R仅替换一副；LR仍执行整组优先级，两者均校验完整装机模具。
                List<String> alternatives = this.resolveFreeValidMouldCodes(
                        materialCode, event.getOriginalMouldCodes(), resourceReferenceTime);
                List<String> selectedMouldCodes = event.isSingleMouldReplacement()
                        ? this.resolveSingleMouldReplacement(event, alternatives, requiredMouldQty)
                        : this.resolveSameMaterialAlternateMouldCodes(
                                materialCode, machineCode, alternatives, event.getOriginalMouldCodes(), requiredMouldQty);
                return this.resolveExactAllocation(
                        materialCode, machineCode, selectedMouldCodes, resourceReferenceTime);
            }
        }
        List<String> availableMouldCodeList = skuAvailableMouldCodeMap.get(materialCode);
        int availableMouldQty = CollectionUtils.isEmpty(availableMouldCodeList) ? 0 : availableMouldCodeList.size();
        LinkedHashSet<String> releasableMouldCodeSet = machineBoundMouldCodeMap.get(machineCode);
        List<String> occupiedSkuMouldCodeList = resolveOccupiedSkuMouldCodeList(availableMouldCodeList, releasableMouldCodeSet, resourceReferenceTime, machineCode);
        int occupiedMouldQty = occupiedSkuMouldCodeList.size();
        int remainingAvailableMouldQty = Math.max(0, availableMouldQty - occupiedMouldQty);
        if (CollectionUtils.isEmpty(availableMouldCodeList)) {
            MouldResourceAllocationResult rejectedResult = MouldResourceAllocationResult.rejected(
                    requiredMouldQty, availableMouldQty, occupiedMouldQty, remainingAvailableMouldQty,
                    occupiedSkuMouldCodeList, skuUnavailableMouldCodeMap.get(materialCode),
                    resolveNoAvailableReason(materialCode));
            rejectedResult.setMachineCode(machineCode);
            this.attachRejectionDiagnostic(rejectedResult, materialCode, resourceReferenceTime, availableMouldQty, false, false);
            return rejectedResult;
        }
        if (remainingAvailableMouldQty < requiredMouldQty) {
            MouldResourceAllocationResult rejectedResult = MouldResourceAllocationResult.rejected(
                    requiredMouldQty, availableMouldQty, occupiedMouldQty, remainingAvailableMouldQty,
                    occupiedSkuMouldCodeList, skuUnavailableMouldCodeMap.get(materialCode),
                    resolveInsufficientReason(materialCode));
            rejectedResult.setMachineCode(machineCode);
            this.attachRejectionDiagnostic(rejectedResult, materialCode, resourceReferenceTime, availableMouldQty, false, false);
            return rejectedResult;
        }
        List<String> allocatedMouldCodeList = new ArrayList<String>(requiredMouldQty);
        for (String mouldCode : availableMouldCodeList) {
            if (this.isUnavailableAtResourceTime(mouldCode, resourceReferenceTime, machineCode)
                    || (occupiedMouldCodeSet.contains(mouldCode)
                    && (CollectionUtils.isEmpty(releasableMouldCodeSet) || !releasableMouldCodeSet.contains(mouldCode)))) {
                continue;
            }
            allocatedMouldCodeList.add(mouldCode);
            if (allocatedMouldCodeList.size() >= requiredMouldQty) {
                break;
            }
        }
        if (allocatedMouldCodeList.size() < requiredMouldQty) {
            MouldResourceAllocationResult rejectedResult = MouldResourceAllocationResult.rejected(
                    requiredMouldQty, availableMouldQty, occupiedMouldQty, remainingAvailableMouldQty,
                    occupiedSkuMouldCodeList, skuUnavailableMouldCodeMap.get(materialCode),
                    resolveInsufficientReason(materialCode));
            rejectedResult.setMachineCode(machineCode);
            this.attachRejectionDiagnostic(rejectedResult, materialCode, resourceReferenceTime, availableMouldQty, false, false);
            return rejectedResult;
        }
        List<String> releasedMouldCodeList = CollectionUtils.isEmpty(releasableMouldCodeSet)
                ? Collections.<String>emptyList() : new ArrayList<String>(releasableMouldCodeSet);
        MouldResourceAllocationResult allowedResult = MouldResourceAllocationResult.allowed(
                requiredMouldQty,
                availableMouldQty,
                occupiedMouldQty,
                Math.max(0, availableMouldQty - occupiedMouldQty - allocatedMouldCodeList.size()),
                allocatedMouldCodeList,
                releasedMouldCodeList);
        allowedResult.setMachineCode(machineCode);
        return allowedResult;
    }

    /**
     * 释放本次候选机台预占模具。
     *
     * @param materialCode SKU编码
     * @param allocationResult 分配结果
     */
    public synchronized void release(String materialCode, MouldResourceAllocationResult allocationResult) {
        if (StringUtils.isEmpty(materialCode)
                || Objects.isNull(allocationResult)
                || !allocationResult.isAllowed()
                || CollectionUtils.isEmpty(allocationResult.getAllocatedMouldCodeList())) {
            return;
        }
        occupiedMouldCodeSet.removeAll(allocationResult.getAllocatedMouldCodeList());
        if (!CollectionUtils.isEmpty(allocationResult.getReleasedMouldCodeList())) {
            occupiedMouldCodeSet.addAll(allocationResult.getReleasedMouldCodeList());
            machineBoundMouldCodeMap.put(allocationResult.getMachineCode(),
                    new LinkedHashSet<String>(allocationResult.getReleasedMouldCodeList()));
        } else if (StringUtils.isNotEmpty(allocationResult.getMachineCode())) {
            machineBoundMouldCodeMap.remove(allocationResult.getMachineCode());
        }
    }

    /**
     * 组合单副置换后的完整装机模具，替换模具按共用性升序选择。
     *
     * @param event 含保留模具的历史事件
     * @param alternatives 已排除原模具的空闲有效替换模具
     * @param requiredMouldQty 机台完整装机模数，不能按单副动作降为一模产能
     * @return 完整装机组合；原模具不完整或无替换资源时返回空，由精确分配拒绝
     */
    private List<String> resolveSingleMouldReplacement(PreviousAlternatePlanReleaseEvent event,
            List<String> alternatives, int requiredMouldQty) {
        int retainedMouldQty = requiredMouldQty - PreviousAlternatePlanReleaseEvent.SINGLE_REPLACEMENT_MOULD_QTY;
        if (event.getOriginalMouldCodes().size() != requiredMouldQty
                || event.getRetainedMouldCodes().size() != retainedMouldQty
                || CollectionUtils.isEmpty(alternatives)) {
            return Collections.emptyList();
        }
        // 复用中心共用性统计与排序，预演、正式提交和普通资源查询使用同一口径。
        sortMouldCodesBySharedSkuCount(alternatives, LhMouldCodeUtil.buildMouldSharedSkuCountMap(scheduleContext));
        List<String> selectedMouldCodes = new ArrayList<String>(requiredMouldQty);
        selectedMouldCodes.addAll(event.getRetainedMouldCodes());
        selectedMouldCodes.add(alternatives.get(0));
        log.info("前日交替同料单副换模, batchNo: {}, planId: {}, machineCode: {}, materialCode: {}, "
                        + "leftRightMould: {}, offlineTime: {}, originalMoulds: {}, retainedMoulds: {}, selectedMoulds: {}",
                scheduleContext.getBatchNo(), event.getPlan().getId(), event.getMachineCode(), event.getMaterialCode(),
                event.getPlan().getLeftRightMould(), event.getOfflineTime(), event.getOriginalMouldCodes(),
                event.getRetainedMouldCodes(), selectedMouldCodes);
        return selectedMouldCodes;
    }

    /**
     * 解析同料整组01交替的模具组：优先完整非共用替代组，不足时允许完整共用替代组，
     * 所有替代模具均不足时才保留原整组，禁止新旧混搭。
     *
     * @param materialCode 当前续排物料
     * @param machineCode 强制交替机台
     * @param alternativeMouldCodes 已排除原模具的空闲有效模具
     * @param originalMouldCodes 下机前原整组模具
     * @param requiredMouldQty 机台需要的模具数量
     * @return 用于精确分配的完整模具组
     */
    private List<String> resolveSameMaterialAlternateMouldCodes(
            String materialCode,
            String machineCode,
            List<String> alternativeMouldCodes,
            Set<String> originalMouldCodes,
            int requiredMouldQty) {
        Map<String, Integer> sharedSkuCountMap = LhMouldCodeUtil.buildMouldSharedSkuCountMap(scheduleContext);
        List<String> nonSharedMouldCodes = alternativeMouldCodes.stream()
                .filter(mouldCode -> sharedSkuCountMap.getOrDefault(mouldCode, 1) <= 1)
                .collect(java.util.stream.Collectors.toList());
        if (nonSharedMouldCodes.size() >= requiredMouldQty) {
            List<String> selectedMouldCodes = new ArrayList<String>(
                    nonSharedMouldCodes.subList(0, requiredMouldQty));
            log.info("前日交替同料换模选择非共用替代模具, materialCode: {}, machineCode: {}, mouldCodes: {}",
                    materialCode, machineCode, selectedMouldCodes);
            return selectedMouldCodes;
        }
        if (alternativeMouldCodes.size() >= requiredMouldQty) {
            List<String> selectedMouldCodes = new ArrayList<String>(
                    alternativeMouldCodes.subList(0, requiredMouldQty));
            log.info("前日交替同料换模无完整非共用替代组，选择可用共用替代模具, materialCode: {}, "
                            + "machineCode: {}, mouldCodes: {}",
                    materialCode, machineCode, selectedMouldCodes);
            return selectedMouldCodes;
        }
        List<String> selectedMouldCodes = new ArrayList<String>(originalMouldCodes);
        log.info("前日交替同料换模无完整替代组，重新使用原模具, materialCode: {}, machineCode: {}, "
                        + "mouldCodes: {}",
                materialCode, machineCode, selectedMouldCodes);
        return selectedMouldCodes;
    }

    /**
     * 从本次已有拒绝及资源事实补充子因，不重做分配、不写占用账本。
     * 有效模具本身足量而被占用时，即使另有异常台账也保留明确的数量短缺证据。
     * 精确分配只使用限定组的数量，组外模具不能抵消已选组的占用或未释放事实。
     *
     * @param result 原拒绝结果
     * @param materialCode 目标物料
     * @param referenceTime 原资源请求时刻
     * @param diagnosticMouldQty 本次分配范围内的模具数，普通分配为有效总数，精确分配为限定组数
     * @param exactMismatch 指定数量或限定组合不符
     * @param invalidExactCodes 指定模具不在有效关系集合
     */
    private void attachRejectionDiagnostic(MouldResourceAllocationResult result, String materialCode,
            Date referenceTime, int diagnosticMouldQty, boolean exactMismatch, boolean invalidExactCodes) {
        Set<MouldResourceDiagnosticCause> causes = EnumSet.noneOf(MouldResourceDiagnosticCause.class);
        result.setResourceReferenceTime(new Date(referenceTime.getTime()));
        if (exactMismatch) {
            causes.add(MouldResourceDiagnosticCause.EXACT_COMBINATION_MISMATCH);
        }
        if (invalidExactCodes) {
            causes.add(MouldResourceDiagnosticCause.RELATION_MISMATCH);
        }
        for (String mouldCode : result.getOccupiedMouldCodeList()) {
            Date releaseTime =
                    HistoricalMouldCleaningTransferSupport.resolveMouldReleaseTime(scheduleContext, mouldCode);
            // 已清洗完成但保留给待恢复来源的原模属于预占，不能解释为仍未到释放时刻。
            boolean releaseNotReached = Objects.nonNull(releaseTime) && referenceTime.before(releaseTime);
            causes.add(releaseNotReached
                    ? MouldResourceDiagnosticCause.RELEASE_NOT_REACHED : MouldResourceDiagnosticCause.OCCUPIED);
        }
        causes.addAll(skuDiagnosticCauseMap.computeIfAbsent(materialCode, this::resolveUnavailableDiagnosticCauses));
        boolean validStockBlocked = diagnosticMouldQty >= result.getRequiredMouldQty()
                && diagnosticMouldQty - result.getOccupiedMouldQty() < result.getRequiredMouldQty();
        boolean unexplainedByData = !causes.contains(MouldResourceDiagnosticCause.MODEL_INFO_MISSING)
                && !causes.contains(MouldResourceDiagnosticCause.DISABLED)
                && !causes.contains(MouldResourceDiagnosticCause.RELATION_MISMATCH);
        boolean shortage = !exactMismatch && !invalidExactCodes && (validStockBlocked || unexplainedByData);
        if (shortage) {
            causes.add(MouldResourceDiagnosticCause.QUANTITY_SHORTAGE);
        }
        result.setQuantityShortage(shortage);
        if (shortage) {
            List<Date> unreleasedTimes = result.getOccupiedMouldCodeList().stream()
                    .map(code -> HistoricalMouldCleaningTransferSupport.resolveMouldReleaseTime(scheduleContext, code))
                    .filter(Objects::nonNull).filter(time -> time.after(referenceTime))
                    .collect(java.util.stream.Collectors.toList());
            // 即便其他占用全部立即释放，这些已提交的未来释放仍足以阻断所需数量时才跨班。
            if (diagnosticMouldQty - unreleasedTimes.size() < result.getRequiredMouldQty()
                    && !unreleasedTimes.isEmpty()) {
                result.setShortageBlockedUntil(unreleasedTimes.stream().min(Date::compareTo)
                        .map(time -> new Date(time.getTime())).orElse(null));
            }
        }
        result.setDiagnosticCauses(Collections.unmodifiableSet(causes));
    }

    /**
     * 仅在当前资源版本首次拒绝该SKU时区分缺失、禁用和未到货，候选重复扫描复用缓存。
     *
     * @param materialCode 目标物料
     * @return 只读台账及关系子因
     */
    private Set<MouldResourceDiagnosticCause> resolveUnavailableDiagnosticCauses(String materialCode) {
        Set<MouldResourceDiagnosticCause> causes = EnumSet.noneOf(MouldResourceDiagnosticCause.class);
        List<MdmSkuMouldRel> relations = CollectionUtils.isEmpty(scheduleContext.getSkuMouldRelMap())
                    ? null : scheduleContext.getSkuMouldRelMap().get(materialCode);
        boolean hasDefinedMould = false;
        if (!CollectionUtils.isEmpty(relations)) {
            for (MdmSkuMouldRel relation : relations) {
                if (relation == null || StringUtils.isBlank(relation.getMouldCode())) {
                    continue;
                }
                hasDefinedMould = true;
                String mouldCode = relation.getMouldCode().trim();
                MdmModelInfo model = scheduleContext.getModelInfoMap() == null
                        ? null : scheduleContext.getModelInfoMap().get(mouldCode);
                if (model != null && !MouldStatusUtil.isEnabled(model.getMouldStatus())) {
                    causes.add(MouldResourceDiagnosticCause.DISABLED);
                } else if (model == null && relation.getBoardingDate() != null
                        && (scheduleContext.getCurrentScheduleDate() == null
                        || relation.getBoardingDate().after(scheduleContext.getCurrentScheduleDate()))) {
                    causes.add(MouldResourceDiagnosticCause.NOT_ARRIVED);
                } else if (model == null && relation.getBoardingDate() == null) {
                    causes.add(MouldResourceDiagnosticCause.MODEL_INFO_MISSING);
                }
            }
        }
        if (!hasDefinedMould) {
            causes.add(MouldResourceDiagnosticCause.RELATION_MISMATCH);
        }
        return Collections.unmodifiableSet(causes);
    }

    private int resolveRequiredMouldQty(String machineCode) {
        Integer machineMouldQty = machineMouldQtyMap.get(machineCode);
        return ShiftCapacityResolverUtil.resolveMachineMouldQty(machineMouldQty == null ? 0 : machineMouldQty);
    }

    private MouldResourceSkipReason resolveNoAvailableReason(String materialCode) {
        return Boolean.TRUE.equals(skuUnavailableModelInfoMap.get(materialCode))
                ? MouldResourceSkipReason.MODEL_INFO_UNAVAILABLE
                : MouldResourceSkipReason.NO_AVAILABLE_MOULD;
    }

    private MouldResourceSkipReason resolveInsufficientReason(String materialCode) {
        return Boolean.TRUE.equals(skuUnavailableModelInfoMap.get(materialCode))
                ? MouldResourceSkipReason.MODEL_INFO_UNAVAILABLE
                : MouldResourceSkipReason.MOULD_QTY_NOT_ENOUGH;
    }

    /**
     * 归集当前不可领取的模具，统一包含实际占用、释放时间和待恢复来源预留。
     *
     * @param availableMouldCodeList 物料有效关系模具
     * @param releasableMouldCodeSet 当前机台可交接的模具
     * @param resourceReferenceTime 本次资源时刻
     * @param machineCode 本次实际领取机台
     * @return 本次不可分配的模具编码列表
     */
    private List<String> resolveOccupiedSkuMouldCodeList(List<String> availableMouldCodeList,
                                                         Set<String> releasableMouldCodeSet, Date resourceReferenceTime, String machineCode) {
        if (CollectionUtils.isEmpty(availableMouldCodeList)) {
            return Collections.emptyList();
        }
        List<String> resultList = new ArrayList<String>(availableMouldCodeList.size());
        for (String mouldCode : availableMouldCodeList) {
            if (this.isUnavailableAtResourceTime(mouldCode, resourceReferenceTime, machineCode)
                    || (occupiedMouldCodeSet.contains(mouldCode)
                    && (CollectionUtils.isEmpty(releasableMouldCodeSet) || !releasableMouldCodeSet.contains(mouldCode)))) {
                resultList.add(mouldCode);
            }
        }
        return resultList;
    }

    /**
     * 校验已提交释放时刻及待恢复原模归属，预演与正式分配使用同一边界。
     * <p>不读取currentScheduleDate，不推导机台日期，窗口预检和实际排产共用同一释放边界。</p>
     *
     * @param mouldCode 模具编码
     * @param resourceReferenceTime 调用方明确的资源可用时刻
     * @param machineCode 实际领取机台；普通空闲资源查询为空
     * @return 模具尚未释放或归属于其他待恢复来源时返回true
     */
    private boolean isUnavailableAtResourceTime(String mouldCode, Date resourceReferenceTime, String machineCode) {
        SprayMouldCrossMachineTransfer transfer = scheduleContext.getCleaningPlanRuntimeState()
                .getCrossMachineTransferMoulds().get(mouldCode);
        if (transfer != null) {
            PreviousAlternatePlanReleaseEvent active = scheduleContext.getActivePreviousAlternateEvent();
            if (!transfer.matchesActivePlan(active)
                    || machineCode != null && !transfer.getTargetMoulds()
                    .getOrDefault(machineCode, Collections.emptySet()).contains(mouldCode)) {
                return true;
            }
        }
        Date releaseTime = HistoricalMouldCleaningTransferSupport.resolveMouldReleaseTime(scheduleContext, mouldCode);
        return ContinuationSandBlastRecoveryService.isReservedMould(scheduleContext, mouldCode)
                || (Objects.nonNull(releaseTime) && resourceReferenceTime.before(releaseTime));
    }

    private static Map<String, List<String>> buildSkuAvailableMouldCodeMap(LhScheduleContext context,
                                                                            Map<String, Integer> mouldSharedSkuCountMap) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getSkuMouldRelMap())) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> resultMap = new LinkedHashMap<String, List<String>>(context.getSkuMouldRelMap().size());
        Map<String, MdmModelInfo> modelInfoMap = context.getModelInfoMap();
        for (Map.Entry<String, List<MdmSkuMouldRel>> entry : context.getSkuMouldRelMap().entrySet()) {
            LinkedHashSet<String> mouldCodeSet = new LinkedHashSet<String>(4);
            for (MdmSkuMouldRel rel : entry.getValue()) {
                String mouldCode = Objects.isNull(rel) ? null : StringUtils.trim(rel.getMouldCode());
                if (StringUtils.isEmpty(mouldCode) || mouldCodeSet.contains(mouldCode)) {
                    continue;
                }
                MdmModelInfo modelInfo = CollectionUtils.isEmpty(modelInfoMap) ? null : modelInfoMap.get(mouldCode);
                if (Objects.nonNull(modelInfo) && MouldStatusUtil.isEnabled(modelInfo.getMouldStatus())) {
                    mouldCodeSet.add(mouldCode);
                }
                // 无台账模具仅在到货日期不晚于当前业务日时可分配，避免未来到货模具提前占用。
                if (modelInfo == null && rel.getBoardingDate() != null && context.getCurrentScheduleDate() != null &&
                        rel.getBoardingDate().compareTo(context.getCurrentScheduleDate()) <= 0) {
                    mouldCodeSet.add(mouldCode);
                }
            }
            List<String> mouldCodeList = new ArrayList<String>(mouldCodeSet);
            sortMouldCodesBySharedSkuCount(mouldCodeList, mouldSharedSkuCountMap);
            resultMap.put(entry.getKey(), mouldCodeList);
        }
        return resultMap;
    }

    private static Map<String, List<String>> buildSkuUnavailableMouldCodeMap(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getSkuMouldRelMap())) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> resultMap = new HashMap<String, List<String>>(context.getSkuMouldRelMap().size());
        Map<String, MdmModelInfo> modelInfoMap = context.getModelInfoMap();
        for (Map.Entry<String, List<MdmSkuMouldRel>> entry : context.getSkuMouldRelMap().entrySet()) {
            Set<String> checkedMouldCodeSet = new LinkedHashSet<String>(4);
            List<String> unavailableMouldCodeList = new ArrayList<String>(4);
            for (MdmSkuMouldRel rel : entry.getValue()) {
                String mouldCode = Objects.isNull(rel) ? null : StringUtils.trim(rel.getMouldCode());
                if (StringUtils.isEmpty(mouldCode) || !checkedMouldCodeSet.add(mouldCode)) {
                    continue;
                }
                MdmModelInfo modelInfo = CollectionUtils.isEmpty(modelInfoMap) ? null : modelInfoMap.get(mouldCode);
                // 无台账模具到货后不属于基础资料缺失，不能继续计入不可用模具明细。
                if (Objects.isNull(modelInfo) && rel.getBoardingDate() != null && context.getCurrentScheduleDate() != null &&
                        rel.getBoardingDate().compareTo(context.getCurrentScheduleDate()) <= 0) {
                    continue;
                }
                if (Objects.isNull(modelInfo) || !MouldStatusUtil.isEnabled(modelInfo.getMouldStatus())) {
                    unavailableMouldCodeList.add(mouldCode);
                }
            }
            resultMap.put(entry.getKey(), unavailableMouldCodeList);
        }
        return resultMap;
    }

    private static Map<String, Boolean> buildSkuUnavailableModelInfoMap(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getSkuMouldRelMap())) {
            return Collections.emptyMap();
        }
        Map<String, Boolean> resultMap = new HashMap<String, Boolean>(context.getSkuMouldRelMap().size());
        Map<String, MdmModelInfo> modelInfoMap = context.getModelInfoMap();
        for (Map.Entry<String, List<MdmSkuMouldRel>> entry : context.getSkuMouldRelMap().entrySet()) {
            boolean hasUnavailableModelInfo = false;
            Set<String> checkedMouldCodeSet = new LinkedHashSet<String>(4);
            for (MdmSkuMouldRel rel : entry.getValue()) {
                String mouldCode = Objects.isNull(rel) ? null : StringUtils.trim(rel.getMouldCode());
                if (StringUtils.isEmpty(mouldCode) || !checkedMouldCodeSet.add(mouldCode)) {
                    continue;
                }
                MdmModelInfo modelInfo = CollectionUtils.isEmpty(modelInfoMap) ? null : modelInfoMap.get(mouldCode);
                // 无台账模具到货后不应触发“模具基础资料不可用”的硬性失败原因。
                if (Objects.isNull(modelInfo) && rel.getBoardingDate() != null && context.getCurrentScheduleDate() != null &&
                        rel.getBoardingDate().compareTo(context.getCurrentScheduleDate()) <= 0) {
                    continue;
                }
                if (Objects.isNull(modelInfo) || !MouldStatusUtil.isEnabled(modelInfo.getMouldStatus())) {
                    hasUnavailableModelInfo = true;
                    break;
                }
            }
            resultMap.put(entry.getKey(), hasUnavailableModelInfo);
        }
        return resultMap;
    }

    private static Map<String, Integer> buildMachineMouldQtyMap(LhScheduleContext context) {
        if (Objects.isNull(context) || CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return Collections.emptyMap();
        }
        Map<String, Integer> machineMouldQtyMap = new HashMap<String, Integer>(context.getMachineScheduleMap().size());
        for (Map.Entry<String, MachineScheduleDTO> entry : context.getMachineScheduleMap().entrySet()) {
            MachineScheduleDTO machine = entry.getValue();
            if (Objects.isNull(machine) || StringUtils.isEmpty(machine.getMachineCode())) {
                continue;
            }
            machineMouldQtyMap.put(machine.getMachineCode(), ShiftCapacityResolverUtil.resolveMachineMouldQty(machine));
        }
        return machineMouldQtyMap;
    }

    private static Map<String, Integer> buildMouldSharedSkuCountMap(LhScheduleContext context) {
        return LhMouldCodeUtil.buildMouldSharedSkuCountMap(context);
    }

    private static void sortMouldCodesBySharedSkuCount(List<String> mouldCodeList,
                                                        Map<String, Integer> mouldSharedSkuCountMap) {
        if (CollectionUtils.isEmpty(mouldCodeList)) {
            return;
        }
        mouldCodeList.sort(Comparator
                .comparing((String mouldCode) -> mouldSharedSkuCountMap.getOrDefault(mouldCode, 1))
                .thenComparing(Comparator.naturalOrder()));
    }

    /**
     * 从当前机台及结果重建实际模具占用，正常调试仅输出计数，逐机明细按TRACE按需开启。
     *
     * @param context 当前真实或已恢复的排程上下文
     * @return 运行态机台与实际绑定模具集合
     */
    private static Map<String, LinkedHashSet<String>> buildMachineBoundMouldCodeMap(LhScheduleContext context) {
        Map<String, LinkedHashSet<String>> resultMap = new HashMap<String, LinkedHashSet<String>>(16);
        if (Objects.isNull(context)) {
            return resultMap;
        }
        // 普通时间下机没有历史事件，也必须消费已发布的逐模具物理释放事实。
        // 一次构建机台索引，后续MES及结果遍历均常数时间查询，避免逐机扫描整批时间决策。
        Map<String, Date> releasedMachines = new HashMap<>(context.getPreviousAlternateReleasedMachineTimeMap());
        context.getTimedMachineOffDecisionMap().forEach((result, decision) -> {
            Date release = decision.getOccupancyEndTime();
            Set<String> actualMoulds = LhMouldCodeUtil.splitMouldCode(result.getMouldCode());
            boolean published = decision.getOffMachineTime() != null && release != null && !actualMoulds.isEmpty()
                    && actualMoulds.stream().allMatch(code -> {
                        Date mouldRelease = context.getPreScheduledMouldReleaseTimeMap().get(code);
                        return mouldRelease != null && !mouldRelease.before(release);
                    });
            if (published) {
                releasedMachines.merge(result.getLhMachineCode(), release,
                        (previous, current) -> previous.after(current) ? previous : current);
            }
        });
        appendMachineBoundMouldCodeFromCurrentMaterial(resultMap, context, releasedMachines);
        appendMachineBoundMouldCodeFromResults(resultMap, context, context.getScheduleResultList(), releasedMachines);
        if (!CollectionUtils.isEmpty(context.getMachineAssignmentMap())) {
            for (List<LhScheduleResult> resultList : context.getMachineAssignmentMap().values()) {
                appendMachineBoundMouldCodeFromResults(resultMap, context, resultList, releasedMachines);
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("模具资源在机绑定汇总, factoryCode: {}, batchNo: {}, machineCount: {}, mouldCount: {}",
                    context.getFactoryCode(), context.getBatchNo(), resultMap.size(),
                    resultMap.values().stream().mapToInt(Set::size).sum());
        }
        return resultMap;
    }

    /**
     * 登记MES及当前释放事实确认的在机模具，不因减少日志改变真实占用或释放边界。
     *
     * @param resultMap 本次重建的机台模具集合
     * @param context 当前排程上下文
     * @param releasedMachines 历史或已发布时间下机的物理释放索引
     */
    private static void appendMachineBoundMouldCodeFromCurrentMaterial(
            Map<String, LinkedHashSet<String>> resultMap,
            LhScheduleContext context, Map<String, Date> releasedMachines) {
        if (CollectionUtils.isEmpty(context.getMachineScheduleMap())) {
            return;
        }
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            if (Objects.isNull(machine)
                    || StringUtils.isEmpty(machine.getMachineCode())) {
                continue;
            }
            if (releasedMachines.containsKey(machine.getMachineCode())) {
                // 原续作已退出，但单副换模保留的一侧不能被其他关联计划借走；正式结果随后覆盖此绑定。
                PreviousAlternatePlanReleaseEvent event = context.getPreviousAlternateReleaseEventMap()
                        .get(machine.getMachineCode());
                if (event != null && context.getCleaningPlanRuntimeState().getRetainedTypeBlockSandBlasts()
                        .containsKey(machine.getMachineCode())) {
                    // 前料下机后，指定换活字块仍在原侧使用完整装机组，其他机台不能据释放时间借走。
                    resultMap.put(machine.getMachineCode(), new LinkedHashSet<>(event.getOriginalMouldCodes()));
                } else if (Objects.nonNull(event) && !CollectionUtils.isEmpty(event.getRetainedMouldCodes())) {
                    resultMap.put(machine.getMachineCode(), new LinkedHashSet<String>(event.getRetainedMouldCodes()));
                }
                // 已下模具释放前仍由模具释放时间门禁阻断，不再据MES占回原整组。
                continue;
            }
            MachineCleaningWindowDTO replacement = context.getContinuationSandBlastWindowMap().get(machine.getMachineCode());
            if (Objects.nonNull(replacement) && StringUtils.isNotEmpty(replacement.getReplacementMouldCode())
                    && CleaningDispositionResolver.resolve(context, machine.getMachineCode(), replacement).getDisposition()
                    == CleaningDispositionResolver.Disposition.INDEPENDENT) {
                resultMap.put(machine.getMachineCode(), LhMouldCodeUtil.splitMouldCode(replacement.getReplacementMouldCode()));
                continue;
            }
            if (context.getOnlySandBlastContinuationReleaseWindowMap()
                    .containsKey(machine.getMachineCode())) {
                // MES在机信息是排程前快照；仅喷砂已经在本批明确下机时，禁止继续据此占用旧模具。
                continue;
            }
            LinkedHashSet<String> inMachineMouldCodeSet = LhMouldCodeUtil.resolveInMachineMouldCodeSet(
                    context, machine.getMachineCode());
            if (!CollectionUtils.isEmpty(inMachineMouldCodeSet)) {
                // 续作在机模具号是机台真实占用，必须优先进入已使用模具列表，避免后续新增重复分配。
                resultMap.put(machine.getMachineCode(), inMachineMouldCodeSet);
                if (log.isTraceEnabled()) {
                    log.trace("模具资源初始化占用在机模具号, machineCode: {}, currentMaterialCode: {}, mouldCodes: {}",
                            machine.getMachineCode(), machine.getCurrentMaterialCode(), inMachineMouldCodeSet);
                }
                continue;
            }
            if (StringUtils.isEmpty(machine.getCurrentMaterialCode())) {
                continue;
            }
            // 在机模具缺失时只能暴露基础数据问题，不能用SKU模具关系猜测实际占用模具。
            log.info("模具资源初始化未找到在机实际模具号，跳过猜测占用, batchNo: {}, machineCode: {}, "
                            + "currentMaterialCode: {}, requiredMouldQty: {}",
                    context.getBatchNo(), machine.getMachineCode(), machine.getCurrentMaterialCode(),
                    ShiftCapacityResolverUtil.resolveMachineMouldQty(machine));
        }
    }

    /**
     * 用真实后续结果恢复模具绑定，已释放前料结果只保留生产事实，不再占回旧模具。
     *
     * @param resultMap 当前机台绑定
     * @param context 本批占用及清洗状态
     * @param resultList 已提交结果
     * @param releasedMachines 已发布的物理释放索引
     */
    private static void appendMachineBoundMouldCodeFromResults(Map<String, LinkedHashSet<String>> resultMap,
            LhScheduleContext context, List<LhScheduleResult> resultList, Map<String, Date> releasedMachines) {
        if (CollectionUtils.isEmpty(resultList)) {
            return;
        }
        for (LhScheduleResult result : resultList) {
            if (Objects.isNull(result) || StringUtils.isEmpty(result.getLhMachineCode())) {
                continue;
            }
            Date alternateRelease = releasedMachines.get(result.getLhMachineCode());
            if (Objects.nonNull(alternateRelease)
                    && Objects.nonNull(resolveResultProductionEndTime(result))
                    && !resolveResultProductionEndTime(result).after(alternateRelease)) {
                continue;
            }
            if (isReleasedByOnlySandBlast(context, result)) {
                // 喷砂开始前的旧SKU结果只保留生产事实，不再代表排程结束时的模具占用关系。
                continue;
            }
            LinkedHashSet<String> mouldCodeSet = LhMouldCodeUtil.splitMouldCode(result.getMouldCode());
            MachineCleaningWindowDTO replacement = context.getContinuationSandBlastWindowMap()
                    .get(result.getLhMachineCode());
            if (Objects.nonNull(replacement) && StringUtils.isNotEmpty(replacement.getReplacementMouldCode())
                    && CleaningDispositionResolver.resolve(context, result.getLhMachineCode(), replacement).getDisposition()
                    == CleaningDispositionResolver.Disposition.INDEPENDENT
                    && StringUtils.equals(replacement.getContinuationMaterialCode(), result.getMaterialCode())
                    && StringUtils.equals(replacement.getContinuationProductStatus(), result.getProductStatus())
                    && StringUtils.equals(ScheduleTypeEnum.CONTINUOUS.getCode(), result.getScheduleType())
                    && Objects.nonNull(resolveResultProductionEndTime(result))
                    && resolveResultProductionEndTime(result).after(replacement.getCleanStartTime())) {
                // 续作结果保留原模具生产事实，当前资源绑定必须使用交接后的替换模具。
                mouldCodeSet = LhMouldCodeUtil.splitMouldCode(replacement.getReplacementMouldCode());
            }
            if (!CollectionUtils.isEmpty(mouldCodeSet)) {
                resultMap.put(result.getLhMachineCode(), mouldCodeSet);
            }
        }
    }

    /**
     * 判断结果是否属于仅喷砂释放时间及之前的旧SKU生产结果。
     *
     * @param context 排程上下文
     * @param result 待判断结果
     * @return true-结果对应模具已经释放；false-仍代表当前机台模具占用
     */
    private static boolean isReleasedByOnlySandBlast(LhScheduleContext context,
                                                     LhScheduleResult result) {
        if (Objects.isNull(context) || Objects.isNull(result)
                || StringUtils.isEmpty(result.getLhMachineCode())
                || CollectionUtils.isEmpty(context.getOnlySandBlastContinuationReleaseWindowMap())) {
            return false;
        }
        MachineCleaningWindowDTO releaseWindow = context
                .getOnlySandBlastContinuationReleaseWindowMap()
                .get(result.getLhMachineCode());
        if (Objects.isNull(releaseWindow) || Objects.isNull(releaseWindow.getCleanStartTime())) {
            return false;
        }
        Date resultEndTime = resolveResultProductionEndTime(result);
        return Objects.nonNull(resultEndTime)
                && !resultEndTime.after(releaseWindow.getCleanStartTime());
    }

    /**
     * 解析结果最后一段真实生产结束时间。
     *
     * @param result 排程结果
     * @return 最后生产结束时间；无法解析时返回规格结束时间
     */
    private static Date resolveResultProductionEndTime(LhScheduleResult result) {
        Date latestEndTime = null;
        for (int shiftIndex = 1;
             shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT;
             shiftIndex++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
            Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(result, shiftIndex);
            if (Objects.nonNull(planQty) && planQty > 0 && Objects.nonNull(shiftEndTime)
                    && (Objects.isNull(latestEndTime) || shiftEndTime.after(latestEndTime))) {
                latestEndTime = shiftEndTime;
            }
        }
        return Objects.nonNull(latestEndTime) ? latestEndTime : result.getSpecEndTime();
    }

    private static LinkedHashSet<String> buildOccupiedMouldCodeSet(
            Map<String, LinkedHashSet<String>> machineBoundMouldCodeMap) {
        LinkedHashSet<String> occupiedMouldCodeSet = new LinkedHashSet<String>(16);
        if (CollectionUtils.isEmpty(machineBoundMouldCodeMap)) {
            return occupiedMouldCodeSet;
        }
        for (Set<String> mouldCodeSet : machineBoundMouldCodeMap.values()) {
            if (!CollectionUtils.isEmpty(mouldCodeSet)) {
                occupiedMouldCodeSet.addAll(mouldCodeSet);
            }
        }
        return occupiedMouldCodeSet;
    }

}
