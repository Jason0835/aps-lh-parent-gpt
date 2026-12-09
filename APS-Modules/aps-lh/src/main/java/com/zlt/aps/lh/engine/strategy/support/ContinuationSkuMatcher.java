package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhMachineOnlineInfo;
import com.zlt.aps.lh.api.enums.SingleControlMachineModeEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.SingleControlModeSnapshotInitializer;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.engine.chain.validators.ContinuationOnlineMouldValidator;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldResult;
import com.zlt.aps.lh.service.ILhDailyMouldCalcService.DailyMouldSummary;
import com.zlt.aps.lh.service.impl.ContinuationSandBlastDispositionService;
import com.zlt.aps.lh.util.LhMouldCodeUtil;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import com.zlt.aps.lh.util.ShiftCapacityResolverUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * 只读解析续作机台对应的SKU，原续作预览和正式分配共用精确优先、降级在后的规则。
 *
 * @author Codex
 * @date 2026/10/27
 */
@Slf4j
public final class ContinuationSkuMatcher {

    /**
     * 禁止实例化无状态匹配器。
     */
    private ContinuationSkuMatcher() {
    }

    /**
     * 在独立集合内匹配续作来源，保持MES顺序且不修改SKU、机台或数量账本。
     *
     * @param context 已归集SKU和可排机台的上下文
     * @param sourceResolver 按机台解析原MES或已确认历史前料身份
     * @return 按实际匹配顺序排列的机台与源SKU映射
     */
    public static Map<String, SkuScheduleDTO> resolve(LhScheduleContext context,
            Function<String, LhMachineOnlineInfo> sourceResolver) {
        return resolve(context, sourceResolver, resolveSupersededMachines(context));
    }

    /**
     * 使用已收集的旧机台集合匹配续作来源，正式登记时可共享这次 MES 扫描。
     *
     * @param context 本批待排来源及机台快照
     * @param sourceResolver 当前环节使用的在机身份
     * @param staleMachines 同料同状态已有 T 日证据的较早快照机台
     * @return 已匹配的机台与来源料
     */
    public static Map<String, SkuScheduleDTO> resolve(LhScheduleContext context,
            Function<String, LhMachineOnlineInfo> sourceResolver, Set<String> staleMachines) {
        Map<String, List<SkuScheduleDTO>> pending = new LinkedHashMap<>();
        context.getStructureSkuMap().values().stream().flatMap(List::stream)
                .filter(Objects::nonNull)
                .filter(sku -> StringUtils.isNotBlank(sku.getMaterialCode()))
                .forEach(sku -> pending.computeIfAbsent(StringUtils.trim(sku.getMaterialCode()),
                        key -> new ArrayList<>()).add(sku));
        Map<String, SkuScheduleDTO> templates = new LinkedHashMap<>();
        Map<String, SkuScheduleDTO> matches = new LinkedHashMap<>();
        resolvePass(context, sourceResolver, pending, templates, matches, staleMachines, false);
        resolvePass(context, sourceResolver, pending, templates, matches, staleMachines, true);
        if (!staleMachines.isEmpty() && !context.getDailyMouldResultMap().isEmpty()) {
            // 当日证据及历史派生身份先占用目标份数，其余精确状态模板可用于补足首班原机。
            staleMachines.stream().map(context.getMachineOnlineInfoMap()::get)
                    .map(online -> online.getMaterialCode().trim()).distinct().map(pending::get)
                    .filter(Objects::nonNull).flatMap(List::stream)
                    .forEach(sku -> templates.putIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(
                            sku.getMaterialCode().trim(), sku.getProductStatus()), sku));
            supplementMountedMachines(context, sourceResolver, staleMachines, templates, matches);
        }
        return matches;
    }

    /**
     * 收集同物料状态已有T日证据时的较早快照，供喷砂及首班原机缺口单独核实。
     * 仅返回旧机台集合，原MES及装机模具仍保留；没有T日证据时沿用既有回溯。
     *
     * @param context 原始MES快照及窗口T日
     * @return 被同SKU当日在机证据替代的机台集合
     */
    public static Set<String> resolveSupersededMachines(LhScheduleContext context) {
        Set<String> currentSkuKeys = new HashSet<>();
        Set<String> staleMachines = new LinkedHashSet<>();
        if (Objects.isNull(context.getScheduleDate())) {
            return staleMachines;
        }
        Date tDay = LhScheduleTimeUtil.clearTime(context.getScheduleDate());
        context.getMachineOnlineInfoMap().values().stream().filter(Objects::nonNull)
                .filter(online -> Objects.nonNull(online.getOnlineDate())
                        && Objects.equals(LhScheduleTimeUtil.clearTime(online.getOnlineDate()), tDay))
                .filter(online -> StringUtils.isNotBlank(online.getMaterialCode()))
                .forEach(online -> currentSkuKeys.add(MonthPlanDateResolver.buildMaterialStatusKey(
                        online.getMaterialCode().trim(), normalizeStatus(online.getProductStatus()))));
        context.getMachineOnlineInfoMap().forEach((machineCode, online) -> {
            if (Objects.nonNull(online) && Objects.nonNull(online.getOnlineDate())
                    && LhScheduleTimeUtil.clearTime(online.getOnlineDate()).before(tDay)
                    && StringUtils.isNotBlank(online.getMaterialCode())
                    && currentSkuKeys.contains(MonthPlanDateResolver.buildMaterialStatusKey(
                    online.getMaterialCode().trim(), normalizeStatus(online.getProductStatus())))) {
                staleMachines.add(machineCode);
            }
        });
        return staleMachines;
    }

    /**
     * 完成一轮身份匹配，所有精确来源先占模板，再允许未知状态沿用原物料降级。
     *
     * @param context 可排机台及MES顺序
     * @param sourceResolver 生产身份解析器
     * @param pending 尚未匹配的独立候选集合
     * @param templates 已命中SKU的源对象
     * @param matches 本次只读匹配结果
     * @param staleMachines 需要独立核实的旧MES机台
     * @param allowFallback 是否允许按物料降级
     */
    private static void resolvePass(LhScheduleContext context,
            Function<String, LhMachineOnlineInfo> sourceResolver,
            Map<String, List<SkuScheduleDTO>> pending, Map<String, SkuScheduleDTO> templates,
            Map<String, SkuScheduleDTO> matches, Set<String> staleMachines, boolean allowFallback) {
        Map<Date, MouldResourceContext> resourcesByDate = new LinkedHashMap<>();
        ContinuationSandBlastDispositionService sandBlast = new ContinuationSandBlastDispositionService();
        ContinuationOnlineMouldValidator validator = new ContinuationOnlineMouldValidator();
        for (String machineCode : context.getMachineOnlineInfoMap().keySet()) {
            if (StringUtils.isEmpty(machineCode) || !context.getMachineScheduleMap().containsKey(machineCode)
                    || matches.containsKey(machineCode)) {
                continue;
            }
            LhMachineOnlineInfo source = sourceResolver.apply(machineCode);
            if (Objects.isNull(source) || StringUtils.isBlank(source.getMaterialCode())) {
                continue;
            }
            String materialCode = StringUtils.trim(source.getMaterialCode());
            String status = normalizeStatus(source.getProductStatus());
            String exactKey = buildOnlineSkuKey(source);
            SkuScheduleDTO template = templates.get(exactKey);
            List<SkuScheduleDTO> candidates = pending.get(materialCode);
            boolean actualOnlineSource = source == context.getMachineOnlineInfoMap().get(machineCode);
            if (template != null && template.isMountedSurplusContinuationOnly() && !actualOnlineSource) {
                template = null;
            }
            SkuScheduleDTO matched = template;
            if (matched == null && candidates != null && !candidates.isEmpty()) {
                matched = candidates.stream()
                        .filter(sku -> StringUtils.equals(status, StringUtils.trim(sku.getProductStatus())))
                        .filter(sku -> actualOnlineSource || !sku.isMountedSurplusContinuationOnly())
                        .findFirst().orElse(null);
                if (matched == null && allowFallback) {
                    // 只有真实MES同状态匹配才能使用窗口无计划的原机余量。
                    matched = candidates.stream().filter(sku -> !sku.isMountedSurplusContinuationOnly())
                            .findFirst().orElse(null);
                }
            }
            if (staleMachines.contains(machineCode) && source == context.getMachineOnlineInfoMap().get(machineCode)) {
                // 旧装机仅以精确身份核实在机清洗；历史派生前料仍由原来源规则匹配。
                if (allowFallback) {
                    continue;
                }
                if (!matchInventorySandBlastGroup(context, machineCode, matched, sourceResolver, validator, matches,
                        sandBlast) && !sandBlast.requiresInPlaceContinuation(context, machineCode, resourcesByDate)) {
                    log.info("旧MES暂缓普通续作匹配, 工厂={}, 批次={}, T日={}, 机台={}, 物料={}, 状态={}, MES日期={}, "
                                    + "原因=同物料状态已有T日在机记录，待当日身份匹配后核实首班原机缺口",
                            context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(),
                            machineCode, source.getMaterialCode(), source.getProductStatus(), source.getOnlineDate());
                    continue;
                }
            }
            if (matched != null) {
                matches.put(machineCode, matched);
                if (template == null) {
                    candidates.remove(matched);
                    templates.putIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(
                            matched.getMaterialCode(), matched.getProductStatus()), matched);
                }
            }
        }
    }

    /**
     * 首日喷砂盘点原机按完整装模进入续作，整机模式同时确认配对侧。
     *
     * @param context 本批实际装机、设备计划及单控模式
     * @param machineCode 待匹配的旧装机运行侧
     * @param sku 按原料原状态精确匹配的需求来源
     * @param sourceResolver 当前预览或正式分配使用的生产身份
     * @param validator 装机模具与物料关系校验器
     * @param matches 已匹配的运行侧及需求来源，整机匹配成功时同步登记配对侧
     * @param sandBlast 在机喷砂来源与窗口核验服务
     * @return 原机具有首日续作候选资格时返回 true
     */
    private static boolean matchInventorySandBlastGroup(LhScheduleContext context, String machineCode,
            SkuScheduleDTO sku, Function<String, LhMachineOnlineInfo> sourceResolver,
            ContinuationOnlineMouldValidator validator, Map<String, SkuScheduleDTO> matches,
            ContinuationSandBlastDispositionService sandBlast) {
        if (sku == null || !sandBlast.hasFirstDayInventorySandBlast(context, machineCode)) {
            return false;
        }
        String material = sku.getMaterialCode().trim();
        String status = normalizeStatus(sku.getProductStatus());
        if (!hasMountedGroup(context, sourceResolver, validator, machineCode, material, status)) {
            return false;
        }
        if (requiresPair(context, machineCode, sku)) {
            String pair = LhSingleControlMachineUtil.resolvePairMachineCode(machineCode);
            if (!hasMountedGroup(context, sourceResolver, validator, pair, material, status)) {
                return false;
            }
            // 两侧合用同一需求，另一侧随后遍历时不能再占一份名额。
            matches.put(pair, sku);
        }
        log.info("首日喷砂盘点原机进入续作候选, 工厂={}, 批次={}, T日={}, 机台={}, 物料={}, 状态={}, 原模={}",
                context.getFactoryCode(), context.getBatchNo(), context.getScheduleDate(), machineCode,
                material, status, context.getMachineOnlineInfoMap().get(machineCode).getInMachineMouldCode());
        return true;
    }

    /**
     * 当日机台匹配后按物料状态及物理机核对缺口，在正式分班前登记原机原模续作。
     *
     * @param context 本批目标机台数及已收敛模具归属的在机快照
     * @param sourceResolver 本次预览或正式分配使用的生产身份
     * @param staleMachines 可核实的旧在机记录
     * @param templates 按物料状态精确索引的待排来源
     * @param matches 已匹配的运行侧及其共享数量账本来源
     */
    private static void supplementMountedMachines(LhScheduleContext context,
            Function<String, LhMachineOnlineInfo> sourceResolver, Set<String> staleMachines,
            Map<String, SkuScheduleDTO> templates, Map<String, SkuScheduleDTO> matches) {
        LocalDate firstDate = context.getScheduleDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
        Map<String, Set<String>> assigned = new LinkedHashMap<>();
        matches.forEach((code, sku) -> {
            if (!requiresPair(context, code, sku)
                    || matches.get(LhSingleControlMachineUtil.resolvePairMachineCode(code)) == sku) {
                assigned.computeIfAbsent(MonthPlanDateResolver.buildMaterialStatusKey(
                        sku.getMaterialCode().trim(), sku.getProductStatus()), key -> new HashSet<>())
                        .add(LhSingleControlMachineUtil.resolvePhysicalMachineCode(code));
            }
        });

        // 同一物理机的两侧一起核验，整机 SKU 不能用半组占掉最后一个缺口。
        Map<String, List<String>> sidesByPhysical = new LinkedHashMap<>();
        for (String code : staleMachines) {
            if (!matches.containsKey(code) && context.getMachineScheduleMap().containsKey(code)) {
                sidesByPhysical.computeIfAbsent(LhSingleControlMachineUtil.resolvePhysicalMachineCode(code),
                        key -> new ArrayList<>()).add(code);
            }
        }
        ContinuationOnlineMouldValidator validator = new ContinuationOnlineMouldValidator();
        sidesByPhysical.forEach((physical, sides) -> {
            Set<String> addedKeys = new HashSet<>();
            for (String code : sides) {
                LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(code);
                String material = online.getMaterialCode().trim();
                String status = normalizeStatus(online.getProductStatus());
                String key = MonthPlanDateResolver.buildMaterialStatusKey(material, status);
                SkuScheduleDTO sku = templates.get(key);
                DailyMouldSummary summary = context.getDailyMouldResultMap()
                        .get(DailyMouldResult.buildCacheKey(material, status));
                int target = summary == null ? 0 : summary.getDayMachineQty(firstDate);
                if (sku == null || target <= 0) {
                    continue;
                }
                Set<String> machines = assigned.computeIfAbsent(key, unused -> new HashSet<>());
                if (!addedKeys.contains(key) && (machines.contains(physical) || machines.size() >= target)) {
                    continue;
                }
                if (!hasMountedGroup(context, sourceResolver, validator, code, material, status)) {
                    continue;
                }
                if (requiresPair(context, code, sku)) {
                    String pair = LhSingleControlMachineUtil.resolvePairMachineCode(code);
                    if (matches.get(pair) != sku && (!sides.contains(pair)
                            || !hasMountedGroup(context, sourceResolver, validator, pair, material, status))) {
                        continue;
                    }
                }
                matches.put(code, sku);
                machines.add(physical);
                addedKeys.add(key);
                log.info("首班原机原模补足续作, 工厂={}, 批次={}, T日={}, 机台={}, 物料={}, 状态={}, "
                                + "MES日期={}, 整组模具={}, 目标机台数={}, 已匹配物理机台数={}",
                        context.getFactoryCode(), context.getBatchNo(), firstDate, code, material, status,
                        online.getOnlineDate(), online.getInMachineMouldCode(), target, machines.size());
            }
        });
    }

    /**
     * 核对本运行侧与物料在首班登记时的配对要求。
     *
     * @param context 单控机台配置及数量账本
     * @param code 运行侧编码
     * @param sku 原机续作来源
     * @return 必须同时具有左右两侧时返回 true
     */
    private static boolean requiresPair(LhScheduleContext context, String code, SkuScheduleDTO sku) {
        return LhSingleControlMachineUtil.isConfiguredSingleControlMachine(context, code)
                && SingleControlModeSnapshotInitializer.previewMode(context, sku)
                == SingleControlMachineModeEnum.WHOLE_PAIR;
    }

    /**
     * 按本轮已归一的最新装机证据校验同料、同状态、完整模组和实际生产身份。
     *
     * @param context 已加载设备、模具关系及运行侧装机事实的上下文
     * @param sourceResolver 当前匹配入口的生产身份解析器
     * @param validator 正式续作使用的模具关系校验器
     * @param machineCode 待核实的运行侧
     * @param material 续作物料
     * @param status 续作产品状态
     * @return 本运行侧仍能使用原料与整组在机模具时返回 true
     */
    private static boolean hasMountedGroup(LhScheduleContext context,
            Function<String, LhMachineOnlineInfo> sourceResolver, ContinuationOnlineMouldValidator validator,
            String machineCode, String material, String status) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(machineCode);
        LhMachineOnlineInfo online = context.getMachineOnlineInfoMap().get(machineCode);
        if (machine == null || online == null || sourceResolver.apply(machineCode) != online
                || !StringUtils.equals(StringUtils.trim(machine.getCurrentMaterialCode()), material)
                || !StringUtils.equals(StringUtils.trim(online.getMaterialCode()), material)
                || !status.equals(normalizeStatus(online.getProductStatus()))) {
            return false;
        }
        Set<String> moulds = LhMouldCodeUtil.splitMouldCode(online.getInMachineMouldCode());
        return moulds.size() == ShiftCapacityResolverUtil.resolveMachineMouldQty(machine)
                && validator.isMouldGroupAllowed(context, material, moulds);
    }

    /**
     * 构建 MES 在机物料与产品状态的精确匹配键。
     *
     * @param online MES 在机快照
     * @return 去除物料编码和状态空白后的复合键
     */
    public static String buildOnlineSkuKey(LhMachineOnlineInfo online) {
        return MonthPlanDateResolver.buildMaterialStatusKey(
                StringUtils.trim(online.getMaterialCode()), normalizeStatus(online.getProductStatus()));
    }

    /**
     * 将空MES产品状态按既有续作口径归一为正规状态。
     *
     * @param status 原产品状态
     * @return 去除空白的产品状态，空值返回S
     */
    public static String normalizeStatus(String status) {
        return StringUtils.isBlank(status) ? TrialStatusEnum.FORMAL.getCode() : status.trim();
    }
}
