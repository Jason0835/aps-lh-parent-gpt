package com.zlt.aps.lh.service.impl;

import com.zlt.aps.cx.entity.config.CxEmbryoLhTime;
import com.zlt.aps.enums.YesOrNoEnum;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.MachineFaultWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineCleaningWindowDTO;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.CleaningTypeEnum;
import com.zlt.aps.lh.api.enums.ScheduleTypeEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.strategy.support.LhShiftDelayEvidence;
import com.zlt.aps.lh.engine.strategy.support.LhShiftDelayReason;
import com.zlt.aps.lh.engine.strategy.support.LhShiftRemarkRuntime;
import com.zlt.aps.lh.engine.strategy.support.StructureMachineLimitAdmissionService;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchPlan;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchRuntimeState;
import com.zlt.aps.lh.engine.strategy.support.StructureSwitchSchedulingPolicy;
import com.zlt.aps.lh.engine.strategy.support.StructureTransferExemptionPolicy;
import com.zlt.aps.lh.util.LhInventoryPlanMatcher;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.lh.util.CleaningDispositionResolver;
import com.zlt.aps.lh.util.MachineCleaningOverlapUtil;
import com.zlt.aps.mdm.api.domain.entity.MdmDevicePlanShut;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 最终班次备注投影，读取已确认的延后证据、历史来源、结构名额及最终生产和设备占用事实。
 * 一次建立机台班次占用索引，不重新调用约束、模具分配或数据库查询。
 *
 * @author APS
 * @date 2026/10/23
 */
@Service
public class LhShiftAnalysisRemarkService {

    /**
     * 正式历史指令的固定备注项。
     */
    private static final String SPECIFIED_MACHINE_ANALYSIS = "指定上机";
    /**
     * 等结果结构指定机台首班名额受限时的实际空班说明。
     */
    private static final String STRUCTURE_SWITCH_WAIT_AVAILABLE_ANALYSIS = "结构切换等结果最早可供硫化时间受限";
    /**
     * 故障与班次有实际交集时展示的固定备注项。
     */
    private static final String TEMPORARY_FAULT_ANALYSIS = "临时性故障维修";
    /**
     * 盘点与班次有实际交集时展示的固定备注项。
     */
    private static final String TAKE_STOCK_ANALYSIS = "盘点";
    /**
     * 恢复后生产行承载的独立喷砂占用，不代表后料在该班已经生产。
     */
    private static final String SAND_BLAST_CLEANING_ANALYSIS = "喷砂清洗";
    /**
     * 用于固定备注项的完整项识别，不改写旧文本分隔符。
     */
    private static final Pattern ANALYSIS_DELIMITERS = Pattern.compile("[,，;；]");
    /**
     * 沿用硫化正规产品状态的空值口径。
     */
    private static final String FORMAL_PRODUCT_STATUS = "S";

    /**
     * 在全部最终数量及设备摘要确定后追加备注，不创建或删除结果。
     *
     * @param context 本轮最终结果上下文
     */
    public void appendFinalRemarks(LhScheduleContext context) {
        List<LhShiftConfigVO> shifts = context.getScheduleWindowShifts().stream()
                .filter(Objects::nonNull)
                .filter(shift -> shift.getShiftIndex() != null && shift.getShiftIndex() > 0
                        && shift.getShiftIndex() <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT)
                .sorted(Comparator.comparing(LhShiftConfigVO::getShiftStartDateTime))
                .collect(Collectors.toList());
        Map<String, BitSet> occupied = new HashMap<>();
        Map<String, BitSet> endingShifts = new HashMap<>();
        Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts = new IdentityHashMap<>();
        for (LhScheduleResult result : context.getScheduleResultList()) {
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode());
            int lastPositive = 0;
            for (LhShiftConfigVO shift : shifts) {
                int shiftIndex = shift.getShiftIndex();
                if (this.quantity(result, shiftIndex) > 0) {
                    occupied.computeIfAbsent(result.getLhMachineCode(), key -> new BitSet())
                            .set(shiftIndex);
                    occupied.computeIfAbsent(physicalMachineCode, key -> new BitSet()).set(shiftIndex);
                    firstPositiveShifts.putIfAbsent(result, shift);
                    lastPositive = shiftIndex;
                }
            }
            if (lastPositive > 0 && YesOrNoEnum.YES.getCode().equals(result.getIsEnd())) {
                endingShifts.computeIfAbsent(physicalMachineCode, key -> new BitSet()).set(lastPositive);
            }
        }
        firstPositiveShifts.forEach((result, shift) -> {
            if (context.getDedicatedSupplyTransferResults().contains(result)) {
                ShiftFieldUtil.appendShiftAnalysis(result, shift.getShiftIndex(),
                        DedicatedSupplyTransferService.TRANSFER_ANALYSIS);
            }
        });
        Set<String> written = new HashSet<>();
        Map<LhScheduleResult, List<LhShiftDelayEvidence>> confirmedEvidence =
                context.getShiftRemarkRuntime().getResultEvidence();
        // 使用最终列表顺序保证多段结果的备注唯一归属，不遍历已撤销的身份映射。
        for (LhScheduleResult result : context.getScheduleResultList()) {
            LhShiftConfigVO firstPositive = firstPositiveShifts.get(result);
            List<LhShiftDelayEvidence> evidenceList = LhShiftRemarkRuntime.merge(
                    confirmedEvidence.get(result),
                    context.getShiftRemarkRuntime().getHistoricalEvidence(context.getPreviousAlternateResultPlanMap().get(result)));
            if (firstPositive == null || evidenceList.isEmpty()) {
                continue;
            }
            for (LhShiftDelayEvidence evidence : evidenceList) {
                if (!this.matches(result, evidence)) {
                    continue;
                }
                String occupiedMachine = evidence.getReason() == LhShiftDelayReason.STRUCTURE_SWITCH_SUPPLY_TIME
                        || evidence.getReason() == LhShiftDelayReason.STRUCTURE_MACHINE_QUOTA
                        ? LhSingleControlMachineUtil.resolvePhysicalMachineCode(evidence.getMachineCode())
                        : evidence.getMachineCode();
                BitSet machineOccupied = occupied.get(occupiedMachine);
                for (LhShiftConfigVO shift : shifts) {
                    int shiftIndex = shift.getShiftIndex();
                    // 供胚落在班次内部时仍会造成等待；有量班由下方整机占用索引统一排除。
                    if (shift.getShiftStartDateTime().getTime() >= evidence.getBlockedUntil()
                            || shift.getShiftEndDateTime().getTime() <= evidence.getBlockedFrom()
                            || !shift.getShiftStartDateTime().before(firstPositive.getShiftStartDateTime())
                            || this.quantity(result, shiftIndex) > 0
                            || (machineOccupied != null && machineOccupied.get(shiftIndex))) {
                        continue;
                    }
                    this.appendDelayItem(result, shiftIndex, evidence.getReason(), written);
                }
            }
        }
        this.appendFinalStructureQuotaRemarks(context, shifts, firstPositiveShifts, occupied, endingShifts, written);
        this.appendSpecifiedMachine(context, firstPositiveShifts, shifts, occupied);
        this.appendTemporaryFaultRemarks(context, shifts, firstPositiveShifts);
        this.appendTakeStockRemarks(context, shifts, firstPositiveShifts);
        this.appendIndependentSandBlastRemarks(context, shifts, firstPositiveShifts);
    }

    /**
     * 在前料收尾与普通新增后料之间补充整机全空班的结构配额说明。
     *
     * @param context 本轮最终结果及结构名额
     * @param shifts 按时间排序的窗口班次
     * @param firstPositiveShifts 后料结果的首个有量班次索引
     * @param occupied 运行侧和物理机台的最终正量索引
     * @param endingShifts 物理机台在前料结果上的最后有量收尾班次
     * @param written 已展示的同机台侧、班次和原因
     */
    private void appendFinalStructureQuotaRemarks(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts, Map<String, BitSet> occupied,
            Map<String, BitSet> endingShifts, Set<String> written) {
        if (endingShifts.isEmpty() || context.getStructureShiftInMachineIndex() == null) {
            return;
        }
        for (LhScheduleResult result : context.getScheduleResultList()) {
            LhShiftConfigVO firstPositive = firstPositiveShifts.get(result);
            if (firstPositive == null || !ScheduleTypeEnum.NEW_SPEC.getCode().equals(result.getScheduleType())
                    || !FORMAL_PRODUCT_STATUS.equals(
                            StringUtils.defaultIfBlank(result.getProductStatus(), FORMAL_PRODUCT_STATUS))
                    || YesOrNoEnum.YES.getCode().equals(result.getIsEarlyProduction())
                    || context.getPreviousAlternateResultPlanMap().containsKey(result)
                    || context.getStructureSwitchResultPlanMap().containsKey(result)
                    || context.getDedicatedSupplyTransferResults().contains(result)) {
                continue;
            }
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode());
            BitSet machineEndingShifts = endingShifts.get(physicalMachineCode);
            if (machineEndingShifts == null) {
                continue;
            }
            int firstPositiveIndex = firstPositive.getShiftIndex();
            int previousEndingIndex = machineEndingShifts.previousSetBit(firstPositiveIndex - 1);
            if (previousEndingIndex < 0) {
                continue;
            }
            SkuScheduleDTO sku = context.getScheduleResultSourceSkuMap().get(result);
            BitSet machineOccupied = occupied.get(physicalMachineCode);
            // 左右模和其他物料的正量只排除实际有量的班次，换模本身不计为排产量。
            for (LhShiftConfigVO shift : shifts) {
                int shiftIndex = shift.getShiftIndex();
                if (shiftIndex > previousEndingIndex && shiftIndex < firstPositiveIndex
                        && !machineOccupied.get(shiftIndex)
                        && StructureMachineLimitAdmissionService.exceedsFinalEmptyShiftLimit(
                                context, sku, shift, physicalMachineCode)) {
                    this.appendDelayItem(result, shiftIndex, LhShiftDelayReason.STRUCTURE_MACHINE_QUOTA, written);
                }
            }
        }
    }

    /**
     * 在同一运行侧与同一班次复用已有延后备注，多个来源只写入一次。
     *
     * @param result 承载备注的最终结果
     * @param shiftIndex 实际班次字段槽位
     * @param reason 已确认或补充的展示原因
     * @param written 已展示的同机台侧、班次和原因
     */
    private void appendDelayItem(LhScheduleResult result, int shiftIndex,
            LhShiftDelayReason reason, Set<String> written) {
        String key = result.getLhMachineCode() + "|" + shiftIndex + "|" + reason;
        if (written.add(key)) {
            this.appendItem(result, shiftIndex, reason.getAnalysis());
        }
    }

    /**
     * 将有效盘点投影到相交班次，在同一承载行补记与该段盘点实际重叠的独立干冰。
     *
     * @param context 含盘点来源计划的最终上下文
     * @param shifts 本轮实际班次
     * @param firstPositiveShifts 最终有效结果的首个正量班次
     */
    private void appendTakeStockRemarks(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts) {
        Map<String, List<LhScheduleResult>> resultsByMachine = context.getScheduleResultList().stream()
                .filter(firstPositiveShifts::containsKey)
                .sorted(Comparator.comparing(result -> firstPositiveShifts.get(result).getShiftIndex()))
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        for (Map.Entry<String, List<LhScheduleResult>> entry : resultsByMachine.entrySet()) {
            // 与容量共用线级优先规则；机台级配置继续保留精确的左右侧范围。
            List<MdmDevicePlanShut> stops = LhInventoryPlanMatcher.matchInventoryPlans(
                    context.getDevicePlanShutList(), entry.getKey());
            if (stops.isEmpty()) {
                continue;
            }
            List<MachineCleaningWindowDTO> dryIceWindows = context.getShiftRemarkRuntime()
                    .getIndependentDryIceWindows().getOrDefault(entry.getKey(), Collections.emptyList());
            for (MdmDevicePlanShut stop : stops) {
                for (LhShiftConfigVO shift : shifts) {
                    long start = Math.max(stop.getBeginDate().getTime(), shift.getShiftStartDateTime().getTime());
                    long end = Math.min(stop.getEndDate().getTime(), shift.getShiftEndDateTime().getTime());
                    if (start >= end) {
                        continue;
                    }
                    LhScheduleResult carrier = this.resolveStopRemarkCarrier(
                            entry.getValue(), firstPositiveShifts, shift.getShiftIndex());
                    this.appendItem(carrier, shift.getShiftIndex(), TAKE_STOCK_ANALYSIS);
                    // 只比较清洗本体与本班盘点的交集，释放等待时间不计入清洗。
                    if (dryIceWindows.stream().anyMatch(window -> window.getCleanStartTime().getTime() < end
                            && window.getCleanEndTime().getTime() > start)) {
                        this.appendItem(carrier, shift.getShiftIndex(), CleaningTypeEnum.DRY_ICE.getDescription());
                    }
                }
            }
        }
    }

    /**
     * 将缺少来源行备注的独立喷砂占用补到同侧恢复后生产行，兼容同料重新开产。
     * 只补备注，不生成喷砂首检产量，也不把已取消或离机清洗展示为原机占用。
     *
     * @param context 最终清洗处置及结果
     * @param shifts 本次固定班次窗口
     * @param firstPositiveShifts 最终有效结果的首个有量班次
     */
    private void appendIndependentSandBlastRemarks(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts) {
        Map<String, List<LhScheduleResult>> resultsBySide = context.getScheduleResultList().stream()
                .filter(firstPositiveShifts::containsKey)
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        for (MachineScheduleDTO machine : context.getMachineScheduleMap().values()) {
            List<LhScheduleResult> results = resultsBySide.get(machine.getMachineCode());
            if (Objects.isNull(results)) {
                continue;
            }
            for (MachineCleaningWindowDTO window : machine.getCleaningWindowList()) {
                if (window.isOffMachineCleaning() || !MachineCleaningOverlapUtil.isSandBlastCleaning(window)
                        || StringUtils.isBlank(window.getSourceMaterialCode())
                        || Objects.isNull(window.getCleanStartTime()) || Objects.isNull(window.getReadyTime())
                        || CleaningDispositionResolver.resolve(context, machine.getMachineCode(), window).getDisposition()
                        != CleaningDispositionResolver.Disposition.INDEPENDENT) {
                    continue;
                }
                LhScheduleResult carrier = this.resolveSandBlastRemarkCarrier(results, firstPositiveShifts, window);
                if (carrier == null) {
                    continue;
                }
                int lastShift = MachineCleaningOverlapUtil.resolveLastOverlapShiftIndex(
                        shifts, window.getCleanStartTime(), window.getReadyTime());
                if (lastShift > 0 && !this.hasReportedSandBlast(machine, window, results, shifts, lastShift)) {
                    this.appendItem(carrier, lastShift, SAND_BLAST_CLEANING_ANALYSIS);
                }
            }
        }
    }

    /**
     * 查找同料同状态在喷砂释放后的首条生产行；来源行全部消失时，沿用同侧后料承载。
     *
     * @param results 当前运行侧的正量结果
     * @param firstPositiveShifts 每条结果的首个正量班次
     * @param window 当前独立喷砂窗口
     * @return 已释放后的首条生产结果，无法确定承载行时返回 null
     */
    private LhScheduleResult resolveSandBlastRemarkCarrier(List<LhScheduleResult> results,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts, MachineCleaningWindowDTO window) {
        LhScheduleResult carrier = null;
        Date earliestStart = null;
        String sourceStatus = StringUtils.defaultIfBlank(window.getSourceProductStatus(), FORMAL_PRODUCT_STATUS);
        List<LhScheduleResult> sourceRows = results.stream()
                .filter(result -> StringUtils.equals(window.getSourceMaterialCode(), result.getMaterialCode())
                        && sourceStatus.equals(StringUtils.defaultIfBlank(result.getProductStatus(), FORMAL_PRODUCT_STATUS)))
                .collect(Collectors.toList());
        List<LhScheduleResult> candidates = sourceRows.isEmpty() ? results : sourceRows;
        for (LhScheduleResult result : candidates) {
            Date start = ShiftFieldUtil.getShiftStartTime(result, firstPositiveShifts.get(result).getShiftIndex());
            if (start == null || start.before(window.getReadyTime())) {
                if (!sourceRows.isEmpty()) {
                    // 时间缺失时保留原归属；已在本次喷砂之前结束的更早生产段不阻断后续承载。
                    int lastShift = ShiftFieldUtil.resolveLastPlannedShiftIndex(result);
                    Date end = ShiftFieldUtil.getShiftEndTime(result, lastShift);
                    if (start == null || end == null || !end.before(window.getCleanStartTime())) {
                        return null;
                    }
                }
                continue;
            }
            if (earliestStart == null || start.before(earliestStart)) {
                carrier = result;
                earliestStart = start;
            }
        }
        return carrier;
    }

    /**
     * 核对同侧已有清洗原因；较早班次同时涉及其他喷砂时，其通用文字不能单独证明本次已展示。
     *
     * @param machine 当前运行侧及清洗窗口
     * @param window 待投影的独立喷砂
     * @param results 同侧最终正量结果
     * @param shifts 本轮班次
     * @param lastShift 当前窗口的最后重叠班次
     * @return 已有可归属的喷砂清洗说明时为 true
     */
    private boolean hasReportedSandBlast(MachineScheduleDTO machine, MachineCleaningWindowDTO window,
            List<LhScheduleResult> results, List<LhShiftConfigVO> shifts, int lastShift) {
        for (LhShiftConfigVO shift : shifts) {
            Date start = shift.getShiftStartDateTime();
            Date end = shift.getShiftEndDateTime();
            if (!MachineCleaningOverlapUtil.isOverlap(window, start, end)
                    || results.stream().noneMatch(result -> this.hasSandBlastRemark(result, shift.getShiftIndex()))) {
                continue;
            }
            if (shift.getShiftIndex() == lastShift || machine.getCleaningWindowList().stream()
                    .noneMatch(other -> other != window && MachineCleaningOverlapUtil.isSandBlastCleaning(other)
                            && !other.isOffMachineCleaning() && MachineCleaningOverlapUtil.isOverlap(other, start, end))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 识别独立喷砂或含喷砂清洗动作的既有组合原因，首检条数备注独立处理。
     *
     * @param result 当前运行侧的结果
     * @param shiftIndex 与喷砂占用相交的班次
     * @return 该班已有喷砂清洗动作说明时为 true
     */
    private boolean hasSandBlastRemark(LhScheduleResult result, int shiftIndex) {
        String analysis = ShiftFieldUtil.getShiftAnalysis(result, shiftIndex);
        return StringUtils.isNotBlank(analysis) && Arrays.stream(ANALYSIS_DELIMITERS.split(analysis))
                .map(String::trim).anyMatch(item -> item.equals(SAND_BLAST_CLEANING_ANALYSIS)
                        || item.startsWith(SAND_BLAST_CLEANING_ANALYSIS + "+"));
    }

    /**
     * 将独立故障事实投影到最终结果的相交班次，空班及部分停机班均保留说明。
     *
     * @param context 含原始故障事实的最终上下文
     * @param shifts 本轮实际班次
     * @param firstPositiveShifts 最终结果的首个正量班次
     */
    private void appendTemporaryFaultRemarks(LhScheduleContext context, List<LhShiftConfigVO> shifts,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts) {
        if (context.getTemporaryFaultWindowMap().isEmpty()) {
            return;
        }
        Map<String, List<LhScheduleResult>> resultsBySide = context.getScheduleResultList().stream()
                .filter(firstPositiveShifts::containsKey)
                .sorted(Comparator.comparing(result -> firstPositiveShifts.get(result).getShiftIndex()))
                .collect(Collectors.groupingBy(LhScheduleResult::getLhMachineCode));
        for (Map.Entry<String, List<LhScheduleResult>> entry : resultsBySide.entrySet()) {
            String physicalMachineCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(entry.getKey());
            List<MachineFaultWindowDTO> faults = context.getTemporaryFaultWindowMap().values().stream()
                    .filter(fault -> Objects.equals(physicalMachineCode,
                            LhSingleControlMachineUtil.resolvePhysicalMachineCode(fault.getMachineCode())))
                    .collect(Collectors.toList());
            for (LhShiftConfigVO shift : shifts) {
                boolean affected = faults.stream().anyMatch(fault ->
                        fault.getStartTime().before(shift.getShiftEndDateTime())
                                && fault.getEndTime().after(shift.getShiftStartDateTime()));
                if (!affected) {
                    continue;
                }
                // 同侧同班仅选一条承载结果；原续作行被裁空移除后仍可由后续物料展示机台故障。
                LhScheduleResult carrier = this.resolveStopRemarkCarrier(
                        entry.getValue(), firstPositiveShifts, shift.getShiftIndex());
                this.appendItem(carrier, shift.getShiftIndex(), TEMPORARY_FAULT_ANALYSIS);
            }
        }
    }

    /**
     * 为同一运行侧的停机备注选择承载行：当班有量优先，其次后续首行，最后前序末行。
     *
     * @param results 按首个正量班次升序排列的同侧有效结果，至少一条
     * @param firstPositiveShifts 最终结果的首个正量班次
     * @param shiftIndex 停机相交班次
     * @return 唯一承载结果，不新增零产量行
     */
    private LhScheduleResult resolveStopRemarkCarrier(List<LhScheduleResult> results,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts, int shiftIndex) {
        LhScheduleResult producing = results.stream()
                .filter(result -> this.quantity(result, shiftIndex) > 0).findFirst().orElse(null);
        if (Objects.nonNull(producing)) {
            return producing;
        }
        return results.stream()
                .filter(result -> firstPositiveShifts.get(result).getShiftIndex() > shiftIndex)
                .findFirst().orElse(results.get(results.size() - 1));
    }

    /**
     * 核对最终结果的物料状态与实际作用侧，整机指令才允许关联两侧。
     *
     * @param result 最终有效结果
     * @param evidence 已确认的拒绝附件
     * @return 身份及作用范围是否仍一致
     */
    private boolean matches(LhScheduleResult result, LhShiftDelayEvidence evidence) {
        String scope = evidence.getMachineCode();
        return Objects.equals(evidence.getMaterialCode(), result.getMaterialCode())
                && StringUtils.equals(StringUtils.defaultIfBlank(evidence.getProductStatus(), FORMAL_PRODUCT_STATUS),
                StringUtils.defaultIfBlank(result.getProductStatus(), FORMAL_PRODUCT_STATUS))
                && (Objects.equals(scope, result.getLhMachineCode())
                || (Objects.equals(scope, LhSingleControlMachineUtil.resolvePhysicalMachineCode(scope))
                && Objects.equals(scope, LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode()))));
    }

    /**
     * 按正式历史指令或同次提交冻结的配对侧本侧指令标记首次正量，正式来源另核对结构切换等待。
     *
     * @param context 正式历史来源映射
     * @param firstPositiveShifts 最终有效结果的首个正量班次索引
     * @param shifts 按时间排序的窗口班次
     * @param occupied 最终结果的运行侧和物理机台正量索引
     */
    private void appendSpecifiedMachine(LhScheduleContext context,
            Map<LhScheduleResult, LhShiftConfigVO> firstPositiveShifts, List<LhShiftConfigVO> shifts,
            Map<String, BitSet> occupied) {
        Map<LhMouldChangePlan, Map<String, LhScheduleResult>> earliestByPlan = new IdentityHashMap<>();
        for (LhScheduleResult result : context.getScheduleResultList()) {
            LhMouldChangePlan plan = context.getPreviousAlternateResultPlanMap().get(result);
            if (plan == null) {
                // 此映射在成对提交成功时按结果身份冻结，仅消费精确本侧的指令用于备注。
                plan = context.getPreviousAlternateBeforeMaterialSourceMap().get(result);
                if (plan == null || LhSingleControlMachineUtil.resolveSplitSide(plan.getLhMachineCode()) == null) {
                    continue;
                }
            }
            LhShiftConfigVO shift = firstPositiveShifts.get(result);
            if (shift == null || !context.matchesPreviousAlternateAfterMaterial(
                    plan, result.getMaterialCode(), result.getProductStatus())) {
                continue;
            }
            String scope = plan.getLhMachineCode();
            if (!Objects.equals(scope, result.getLhMachineCode())
                    && !(Objects.equals(scope, LhSingleControlMachineUtil.resolvePhysicalMachineCode(scope))
                    && Objects.equals(scope, LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode())))) {
                continue;
            }
            Map<String, LhScheduleResult> bySide = earliestByPlan.computeIfAbsent(plan, key -> new HashMap<>());
            String sideKey = result.getLhMachineCode() + "|" + result.getMaterialCode() + "|"
                    + StringUtils.defaultIfBlank(result.getProductStatus(), FORMAL_PRODUCT_STATUS);
            LhScheduleResult previous = bySide.get(sideKey);
            if (previous == null || shift.getShiftStartDateTime().before(
                    firstPositiveShifts.get(previous).getShiftStartDateTime())) {
                bySide.put(sideKey, result);
            }
        }
        earliestByPlan.values().forEach(bySide -> bySide.values().forEach(result -> {
            LhShiftConfigVO firstPositive = firstPositiveShifts.get(result);
            this.appendItem(result, firstPositive.getShiftIndex(), SPECIFIED_MACHINE_ANALYSIS);
            if (context.getPreviousAlternateResultPlanMap().containsKey(result)) {
                this.appendStructureSwitchEmptyShift(context, result, firstPositive, shifts, occupied);
            }
        }));
    }

    /**
     * 为等结果结构指定上机补充规则首班名额的实际空班说明，供胚等待由候选证据投影。
     * 同物理机已有其他生产时不展示空班说明。
     *
     * @param context 最终结构切换来源和共享规则首班
     * @param result 已核对正式历史来源和侧位的首个有效结果
     * @param firstPositive 本结果首次正量班次
     * @param shifts 按时间排序的窗口班次
     * @param occupied 最终结果的运行侧和物理机台正量索引
     */
    private void appendStructureSwitchEmptyShift(LhScheduleContext context, LhScheduleResult result,
            LhShiftConfigVO firstPositive, List<LhShiftConfigVO> shifts, Map<String, BitSet> occupied) {
        StructureSwitchPlan plan = context.getStructureSwitchResultPlanMap().get(result);
        if (!StructureSwitchSchedulingPolicy.isEnabled(context) || plan == null
                || StructureTransferExemptionPolicy.isTransferStructure(context, result.getStructureName())) {
            return;
        }
        CxEmbryoLhTime source = plan.getSource();
        StructureSwitchRuntimeState state = context.getStructureSwitchRuntimeMap().get(result.getStructureName());
        if (source == null || source.getId() == null || state == null
                || !Objects.equals(source.getId(), state.getSourceId())
                || !StringUtils.equals(source.getNextStructureName(), result.getStructureName())
                || !Objects.equals(1, source.getIsWaitNotify()) || source.getEarliestLhTime() == null) {
            return;
        }
        LhShiftConfigVO firstShift = shifts.stream()
                .filter(shift -> Objects.equals(shift.getShiftStartDateTime(), state.getFirstShiftStart()))
                .findFirst().orElse(null);
        if (firstShift == null || source.getEarliestLhTime().before(firstShift.getShiftStartDateTime())
                || !source.getEarliestLhTime().before(firstShift.getShiftEndDateTime())) {
            return;
        }
        String physicalMachine = LhSingleControlMachineUtil.resolvePhysicalMachineCode(result.getLhMachineCode());
        BitSet machineOccupied = occupied.get(physicalMachine);
        // 供胚所在规则首班仍沿用原第二班指定开机条件，不能把全部延后原因归为供胚。
        if (state.getSecondShift() == null
                || !Objects.equals(firstPositive.getShiftStartDateTime(),
                state.getSecondShift().getShiftStartDateTime())) {
            return;
        }
        if (machineOccupied != null && machineOccupied.get(firstShift.getShiftIndex())) {
            return;
        }
        // 只按最终正量核对首班已由其他物理机占满，不生成拒绝附件或重新执行准入。
        boolean firstShiftOccupied = context.getScheduleResultList().stream()
                .filter(item -> StringUtils.equals(result.getStructureName(), item.getStructureName()))
                .anyMatch(item -> this.quantity(item, firstShift.getShiftIndex()) > 0
                        && !Objects.equals(physicalMachine,
                        LhSingleControlMachineUtil.resolvePhysicalMachineCode(item.getLhMachineCode())));
        if (firstShiftOccupied) {
            this.appendItem(result, firstShift.getShiftIndex(), STRUCTURE_SWITCH_WAIT_AVAILABLE_ANALYSIS);
        }
    }

    /**
     * 读取动态班次的最终计划量。
     *
     * @param result 最终结果
     * @param shiftIndex 实际字段槽位
     * @return 空值按零处理的计划量
     */
    private int quantity(LhScheduleResult result, int shiftIndex) {
        Integer quantity = ShiftFieldUtil.getShiftPlanQty(result, shiftIndex);
        return quantity == null ? 0 : quantity;
    }

    /**
     * 对固定新增备注执行完整项去重，再复用既有追加工具保留旧文本。
     *
     * @param result 承载结果
     * @param shiftIndex 班次字段槽位
     * @param item 本次固定备注项
     */
    private void appendItem(LhScheduleResult result, int shiftIndex, String item) {
        String current = ShiftFieldUtil.getShiftAnalysis(result, shiftIndex);
        if (StringUtils.isNotBlank(current) && Arrays.stream(ANALYSIS_DELIMITERS.split(current))
                .map(String::trim).anyMatch(item::equals)) {
            return;
        }
        ShiftFieldUtil.appendShiftAnalysis(result, shiftIndex, item);
    }
}
