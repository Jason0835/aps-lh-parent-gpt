package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.common.engine.schedule.ScheduleOperationContext;
import com.zlt.aps.common.engine.schedule.ScheduleTaskLinkedList;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import com.zlt.aps.common.engine.schedule.engine.*;
import lombok.Getter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.*;

/**
 * 胎面/胎侧共用单班班内顺序优化器（单层主胶归集 + 同主胶内基部胶聚拢）。
 *
 * <p>在单班分配与备库建行完成后、关账前对当班机台链表执行受控重排，固定头部 {@code RETAINED_FACT}
 * 冻结前缀与跨班续作首节点，其余节点按单层主胶归集（衔接上班主胶优先、同主胶内两班基础需求在前
 * 备库在后、段内按极急护栏与基部胶聚拢后再按口型聚拢），门控校验换型资源不增加与本班产能适配，
 * 主指标按主胶切换、基部胶切换、基部胶换胶种数与口型切换严格改善，否则原地回滚并恢复换型字段。</p>
 */
public class ExtrusionShiftChainSequenceOptimizer {

    /**
     * 严苛足额判定的浮点精度容差，仅用于吸收 BigDecimal 除法/换算舍入误差，不放宽任何业务量差。
     */
    public static final BigDecimal FULL_CAPACITY_EPSILON = new BigDecimal("0.0001");

    private static final int LEVEL_NORMAL = 0;
    private static final int LEVEL_URGENT = 1;
    private static final int LEVEL_EXTREME_URGENT = 2;
    private static final long MILLIS_PER_HOUR = 3600_000L;

    /**
     * 是否启用同主胶段内极急护栏（D4）；生产默认启用，包级构造仅用于单测开关对比。
     */
    private final boolean enableExtremeUrgentGuard;

    /**
     * 创建默认班内顺序优化器（启用同主胶段内极急护栏）。
     */
    public ExtrusionShiftChainSequenceOptimizer() {
        this(true);
    }

    /**
     * 按指定极急护栏开关创建班内顺序优化器（包级可见，供测试对比）。
     *
     * @param enableExtremeUrgentGuard 是否启用同主胶段内极急护栏
     */
    ExtrusionShiftChainSequenceOptimizer(boolean enableExtremeUrgentGuard) {
        this.enableExtremeUrgentGuard = enableExtremeUrgentGuard;
    }

    /**
     * 对指定机台班次链表执行班内顺序优化。
     *
     * @param context                 排程上下文
     * @param chain                   机台班次链表
     * @param machineCode             机台编码
     * @param shiftOrder              班次顺序
     * @param candidateCapacityHelper 候选产能辅助器
     * @param capacityConfig          领域产能配置
     * @param chainPort               任务链端口
     * @param threshold               供料小时阈值配置
     * @param <C>                     上下文类型
     * @param <T>                     任务类型
     * @param <M>                     候选机台类型
     * @return 优化执行结果（含是否评估、是否应用、回滚原因与指标对比）
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> OptimizeResult optimize(
            C context,
            ScheduleTaskLinkedList<T> chain,
            String machineCode,
            Integer shiftOrder,
            ExtrusionCandidateCapacityHelper candidateCapacityHelper,
            ExtrusionCandidateCapacityHelper.CandidateCapacityConfig capacityConfig,
            ExtrusionChainPort<C, T> chainPort,
            ExtrusionShiftSequenceSupplyThreshold threshold) {
        if (context == null || chain == null || chain.getSize() < 2) {
            return OptimizeResult.skipped("节点数不足");
        }
        List<ScheduleTaskNode<T>> originalNodes = new ArrayList<>(chain.toList());
        ScheduleTaskPredecessorModel previousShiftPredecessor = candidateCapacityHelper
                .resolvePreviousShiftPredecessor(context, machineCode, shiftOrder, capacityConfig);

        int fixedCount = resolveFixedPrefixCount(originalNodes, shiftOrder, previousShiftPredecessor);
        if (fixedCount < 0) {
            return OptimizeResult.skipped("链中部存在RETAINED_FACT");
        }
        List<ScheduleTaskNode<T>> fixedNodes = new ArrayList<>(originalNodes.subList(0, fixedCount));
        List<ScheduleTaskNode<T>> reordableNodes = new ArrayList<>(originalNodes.subList(fixedCount, originalNodes.size()));
        AnchorInfo anchor = resolveAnchorInfo(fixedNodes, previousShiftPredecessor);
        if (reordableNodes.size() < 2 || (!anchor.hasAnchor && reordableNodes.size() <= 2)) {
            return OptimizeResult.skipped("可重排节点数不足");
        }

        List<ScheduleTaskNode<T>> reorderedSegment = buildReorderedSegment(
                reordableNodes, anchor, shiftOrder, threshold);
        if (isSameTaskOrder(reordableNodes, reorderedSegment)) {
            return OptimizeResult.skipped("顺序未变化");
        }

        List<ScheduleTaskNode<T>> candidateOrder = new ArrayList<>(originalNodes.size());
        candidateOrder.addAll(fixedNodes);
        candidateOrder.addAll(reorderedSegment);

        BigDecimal fixedReferenceSpeed = resolveFixedReferenceSpeed(context, originalNodes, machineCode);
        ChainMetrics beforeMetrics = evaluateMetrics(
                context, originalNodes, fixedCount, anchor, machineCode, shiftOrder, threshold, fixedReferenceSpeed);

        ScheduleOperationContext opContext = new ScheduleOperationContext(
                "SYSTEM", "班内顺序优化", context.getBatchNo());
        chain.reorderNodes(candidateOrder, opContext);
        chainPort.maintainChainSwitchResources(context, chain, machineCode, shiftOrder);

        ChainMetrics afterMetrics = evaluateMetrics(
                context, candidateOrder, fixedCount, anchor, machineCode, shiftOrder, threshold, fixedReferenceSpeed);

        String rejectReason = checkGateAndImprovement(beforeMetrics, afterMetrics);
        if (rejectReason == null) {
            if (!context.isChainTimeDeferred()) {
                chainPort.recalculateChainTimes(context, chain, machineCode, shiftOrder);
            }
            return OptimizeResult.applied(machineCode, shiftOrder, originalNodes.size(), beforeMetrics, afterMetrics);
        }

        chain.reorderNodes(originalNodes, opContext);
        chainPort.maintainChainSwitchResources(context, chain, machineCode, shiftOrder);
        return OptimizeResult.rolledBack(machineCode, shiftOrder, originalNodes.size(),
                beforeMetrics, afterMetrics, rejectReason);
    }

    /**
     * 识别固定前缀节点数（头部连续 RETAINED_FACT + 紧随其后的跨班同产品续作首节点）。
     * 若在冻结前缀之后出现 RETAINED_FACT，返回 -1 表示保守跳过整链。
     */
    private <T extends ScheduleTaskDraftModel> int resolveFixedPrefixCount(
            List<ScheduleTaskNode<T>> nodes,
            int shiftOrder,
            ScheduleTaskPredecessorModel previousShiftPredecessor) {
        int frozenEnd = 0;
        while (frozenEnd < nodes.size() && isRetainedFact(nodes.get(frozenEnd))) {
            frozenEnd++;
        }
        for (int i = frozenEnd; i < nodes.size(); i++) {
            if (isRetainedFact(nodes.get(i))) {
                return -1;
            }
        }
        if (frozenEnd < nodes.size() && previousShiftPredecessor != null
                && StrUtil.isNotBlank(previousShiftPredecessor.getProcessCode())) {
            T firstAfterFrozen = nodes.get(frozenEnd).getTask();
            if (firstAfterFrozen != null
                    && firstAfterFrozen.getSourceShiftOrder() != null
                    && firstAfterFrozen.getSourceShiftOrder() < shiftOrder
                    && Objects.equals(firstAfterFrozen.getProcessCode(), previousShiftPredecessor.getProcessCode())) {
                return frozenEnd + 1;
            }
        }
        return frozenEnd;
    }

    private <T extends ScheduleTaskDraftModel> boolean isRetainedFact(ScheduleTaskNode<T> node) {
        T task = node == null ? null : node.getTask();
        return task != null && task.getSettlementMode() == ScheduleSettlementMode.RETAINED_FACT;
    }

    private <T extends ScheduleTaskDraftModel> AnchorInfo resolveAnchorInfo(
            List<ScheduleTaskNode<T>> fixedNodes,
            ScheduleTaskPredecessorModel previousShiftPredecessor) {
        Set<String> prevBaseGlues = previousShiftPredecessor == null
                ? Collections.emptySet()
                : ExtrusionBaseGlueCodeUtils.parseCodeSet(previousShiftPredecessor.getBaseGlueCode());
        if (!fixedNodes.isEmpty()) {
            T lastFixedTask = fixedNodes.get(fixedNodes.size() - 1).getTask();
            if (lastFixedTask != null) {
                return new AnchorInfo(
                        lastFixedTask.getGlueCode(),
                        resolveLatestNonEmptyBaseGlues(fixedNodes, prevBaseGlues),
                        lastFixedTask.getMouthPlateCode(),
                        true);
            }
        }
        if (previousShiftPredecessor != null) {
            return new AnchorInfo(
                    previousShiftPredecessor.getGlueCode(),
                    prevBaseGlues,
                    previousShiftPredecessor.getMouthPlateCode(),
                    true);
        }
        return new AnchorInfo(null, Collections.emptySet(), null, false);
    }

    private <T extends ScheduleTaskDraftModel> List<ScheduleTaskNode<T>> buildReorderedSegment(
            List<ScheduleTaskNode<T>> reordableNodes,
            AnchorInfo anchor,
            int shiftOrder,
            ExtrusionShiftSequenceSupplyThreshold threshold) {
        Map<String, List<IndexedNode<T>>> glueGroupsMap = new LinkedHashMap<>();
        for (int i = 0; i < reordableNodes.size(); i++) {
            ScheduleTaskNode<T> node = reordableNodes.get(i);
            T task = node.getTask();
            String glueKey = task == null || StrUtil.isBlank(task.getGlueCode()) ? "" : task.getGlueCode().trim();
            glueGroupsMap.computeIfAbsent(glueKey, k -> new ArrayList<>())
                    .add(new IndexedNode<>(node, i, resolveSupplyLevel(task, threshold),
                            isNoStockNewSpec(task), isSecondaryShiftNode(task, shiftOrder)));
        }

        List<GlueGroup<T>> remainingGroups = new ArrayList<>(glueGroupsMap.size());
        for (Map.Entry<String, List<IndexedNode<T>>> entry : glueGroupsMap.entrySet()) {
            remainingGroups.add(new GlueGroup<>(entry.getKey(), entry.getValue()));
        }

        GlueGroup<T> firstGroup = selectFirstGroup(remainingGroups, anchor);
        remainingGroups.remove(firstGroup);

        List<ScheduleTaskNode<T>> result = new ArrayList<>(reordableNodes.size());
        AnchorInfo currentAnchor = anchor;
        currentAnchor = appendGroupAndAdvanceAnchor(firstGroup, currentAnchor, result);

        while (!remainingGroups.isEmpty()) {
            GlueGroup<T> nextGroup = selectNextGroup(remainingGroups, currentAnchor.baseGlues);
            remainingGroups.remove(nextGroup);
            currentAnchor = appendGroupAndAdvanceAnchor(nextGroup, currentAnchor, result);
        }
        return result;
    }

    private <T extends ScheduleTaskDraftModel> AnchorInfo appendGroupAndAdvanceAnchor(
            GlueGroup<T> group,
            AnchorInfo currentAnchor,
            List<ScheduleTaskNode<T>> result) {
        List<ScheduleTaskNode<T>> ordered = orderNodesWithinGroup(
                group.nodes, currentAnchor.baseGlues, currentAnchor.mouthPlateCode);
        result.addAll(ordered);
        if (ordered.isEmpty()) {
            return currentAnchor;
        }
        T tailTask = ordered.get(ordered.size() - 1).getTask();
        if (tailTask == null) {
            return currentAnchor;
        }
        Set<String> nextBaseGlues = resolveLatestNonEmptyBaseGlues(ordered, currentAnchor.baseGlues);
        return new AnchorInfo(
                tailTask.getGlueCode(),
                nextBaseGlues,
                tailTask.getMouthPlateCode(),
                currentAnchor.hasAnchor);
    }

    private <T extends ScheduleTaskDraftModel> GlueGroup<T> selectFirstGroup(
            List<GlueGroup<T>> groups,
            AnchorInfo anchor) {
        Comparator<GlueGroup<T>> comparator = Comparator
                .comparing((GlueGroup<T> g) -> isSameNonBlank(g.glueCode, anchor.glueCode), Comparator.reverseOrder())
                .thenComparing(g -> g.allSecondaryShiftNodes)
                .thenComparing(g -> ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(g.baseGlues, anchor.baseGlues),
                        Comparator.reverseOrder())
                .thenComparing((GlueGroup<T> g) -> g.maxLevel, Comparator.reverseOrder())
                .thenComparing(g -> g.hasNoStockNewSpec, Comparator.reverseOrder())
                .thenComparing(g -> g.minSupplyHours, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(g -> g.minOriginalSeq);
        return Collections.min(groups, comparator);
    }

    private <T extends ScheduleTaskDraftModel> GlueGroup<T> selectNextGroup(
            List<GlueGroup<T>> remainingGroups,
            Set<String> prevBaseGlues) {
        Comparator<GlueGroup<T>> comparator = Comparator
                .comparing((GlueGroup<T> g) -> g.allSecondaryShiftNodes)
                .thenComparing(g -> ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(g.baseGlues, prevBaseGlues),
                        Comparator.reverseOrder())
                .thenComparing((GlueGroup<T> g) -> g.maxLevel, Comparator.reverseOrder())
                .thenComparing(g -> g.hasNoStockNewSpec, Comparator.reverseOrder())
                .thenComparing(g -> g.minSupplyHours, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(g -> g.minOriginalSeq);
        return Collections.min(remainingGroups, comparator);
    }

    private <T extends ScheduleTaskDraftModel> List<ScheduleTaskNode<T>> orderNodesWithinGroup(
            List<IndexedNode<T>> groupNodes,
            Set<String> prevBaseGlues,
            String prevMouthPlate) {
        List<IndexedNode<T>> primaryNodes = new ArrayList<>();
        List<IndexedNode<T>> secondaryNodes = new ArrayList<>();
        for (IndexedNode<T> item : groupNodes) {
            if (item.secondaryShiftNode) {
                secondaryNodes.add(item);
            } else {
                primaryNodes.add(item);
            }
        }
        List<ScheduleTaskNode<T>> ordered = new ArrayList<>(groupNodes.size());
        Set<String> nextBaseGlues = prevBaseGlues == null ? Collections.emptySet() : prevBaseGlues;
        String nextMouthPlate = prevMouthPlate;
        if (!primaryNodes.isEmpty()) {
            List<ScheduleTaskNode<T>> orderedPrimary = orderSegmentByBaseGlueAndMouthPlate(
                    primaryNodes, nextBaseGlues, nextMouthPlate);
            ordered.addAll(orderedPrimary);
            nextBaseGlues = resolveLatestNonEmptyBaseGlues(orderedPrimary, nextBaseGlues);
            T lastPrimaryTask = orderedPrimary.get(orderedPrimary.size() - 1).getTask();
            if (lastPrimaryTask != null) {
                nextMouthPlate = lastPrimaryTask.getMouthPlateCode();
            }
        }
        if (!secondaryNodes.isEmpty()) {
            ordered.addAll(orderSegmentByBaseGlueAndMouthPlate(secondaryNodes, nextBaseGlues, nextMouthPlate));
        }
        return ordered;
    }

    /**
     * 在同主胶单段（两班基础需求段或备库段）内按基部胶聚拢后，再在各基部胶子组内按口型聚拢。
     *
     * @param segmentNodes   段内待排序节点
     * @param prevBaseGlues  段前最近非空基部胶集合
     * @param prevMouthPlate 段前口型板编码
     * @param <T>            任务类型
     * @return 段内重排后的节点顺序
     */
    private <T extends ScheduleTaskDraftModel> List<ScheduleTaskNode<T>> orderSegmentByBaseGlueAndMouthPlate(
            List<IndexedNode<T>> segmentNodes,
            Set<String> prevBaseGlues,
            String prevMouthPlate) {
        Map<String, List<IndexedNode<T>>> byBaseGlue = new LinkedHashMap<>();
        for (IndexedNode<T> item : segmentNodes) {
            T task = item.node.getTask();
            String baseGlueKey = StrUtil.nullToEmpty(
                    ExtrusionBaseGlueCodeUtils.normalizeBaseGlueKey(task == null ? null : task.getBaseGlueCode()));
            byBaseGlue.computeIfAbsent(baseGlueKey, key -> new ArrayList<>()).add(item);
        }
        List<BaseGlueSubGroup<T>> remainingSubGroups = new ArrayList<>(byBaseGlue.size());
        for (Map.Entry<String, List<IndexedNode<T>>> entry : byBaseGlue.entrySet()) {
            remainingSubGroups.add(new BaseGlueSubGroup<>(entry.getKey(), entry.getValue()));
        }

        List<ScheduleTaskNode<T>> ordered = new ArrayList<>(segmentNodes.size());
        Set<String> currentBaseGlues = prevBaseGlues == null ? Collections.emptySet() : prevBaseGlues;
        String currentMouthPlate = prevMouthPlate;
        while (!remainingSubGroups.isEmpty()) {
            BaseGlueSubGroup<T> chosen = selectNextBaseGlueSubGroup(
                    remainingSubGroups, currentBaseGlues, currentMouthPlate);
            remainingSubGroups.remove(chosen);
            List<ScheduleTaskNode<T>> subOrdered = orderSegmentByMouthPlate(chosen.nodes, currentMouthPlate);
            ordered.addAll(subOrdered);
            // 仅选出非空基部胶子组时推进在机基部胶状态，避免空基部胶子组清空前序状态
            if (!chosen.baseGlues.isEmpty()) {
                currentBaseGlues = chosen.baseGlues;
            }
            if (!subOrdered.isEmpty()) {
                T tailTask = subOrdered.get(subOrdered.size() - 1).getTask();
                if (tailTask != null) {
                    currentMouthPlate = tailTask.getMouthPlateCode();
                }
            }
        }
        return ordered;
    }

    /**
     * 按 9 级优先级从剩余基部胶子组中选择下一个最优子组。
     *
     * <p>优先级依次为：极急护栏（D4）→ 完全同基部胶 → 基部胶交集数降序 → 交集非零时对称差升序 →
     * 首排层口型衔接 → 最高紧急度 → 无库存新规格 → 最早供应时长 → 最小原始序号。</p>
     *
     * @param candidates        剩余候选基部胶子组
     * @param currentBaseGlues  当前在机最近非空基部胶集合
     * @param currentMouthPlate 当前在机口型板编码
     * @param <T>               任务类型
     * @return 最优基部胶子组
     */
    private <T extends ScheduleTaskDraftModel> BaseGlueSubGroup<T> selectNextBaseGlueSubGroup(
            List<BaseGlueSubGroup<T>> candidates,
            Set<String> currentBaseGlues,
            String currentMouthPlate) {
        boolean hasCurrentBaseGlue = currentBaseGlues != null && !currentBaseGlues.isEmpty();
        String trimmedCurrentMouth = StrUtil.trimToNull(currentMouthPlate);
        Comparator<BaseGlueSubGroup<T>> comparator = (left, right) -> {
            if (enableExtremeUrgentGuard && left.hasExtremeUrgent != right.hasExtremeUrgent) {
                return left.hasExtremeUrgent ? -1 : 1;
            }
            if (hasCurrentBaseGlue) {
                boolean leftExact = !left.baseGlues.isEmpty() && left.baseGlues.equals(currentBaseGlues);
                boolean rightExact = !right.baseGlues.isEmpty() && right.baseGlues.equals(currentBaseGlues);
                if (leftExact != rightExact) {
                    return leftExact ? -1 : 1;
                }
                int leftInter = ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(left.baseGlues, currentBaseGlues);
                int rightInter = ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(right.baseGlues, currentBaseGlues);
                if (leftInter != rightInter) {
                    return Integer.compare(rightInter, leftInter);
                }
                // 仅两候选与当前基部胶均存在交集时比较对称差，防止空基部胶子组凭更小对称差插队到异胶紧急子组之前
                if (leftInter > 0) {
                    int leftDiff = ExtrusionBaseGlueCodeUtils.calculateSymmetricDiffCount(
                            left.baseGlues, currentBaseGlues);
                    int rightDiff = ExtrusionBaseGlueCodeUtils.calculateSymmetricDiffCount(
                            right.baseGlues, currentBaseGlues);
                    if (leftDiff != rightDiff) {
                        return Integer.compare(leftDiff, rightDiff);
                    }
                }
            }
            boolean leftMouthMatched = left.canLeadWithMouthPlate(trimmedCurrentMouth, enableExtremeUrgentGuard);
            boolean rightMouthMatched = right.canLeadWithMouthPlate(trimmedCurrentMouth, enableExtremeUrgentGuard);
            if (leftMouthMatched != rightMouthMatched) {
                return leftMouthMatched ? -1 : 1;
            }
            if (left.maxLevel != right.maxLevel) {
                return Integer.compare(right.maxLevel, left.maxLevel);
            }
            if (left.hasNoStockNewSpec != right.hasNoStockNewSpec) {
                return left.hasNoStockNewSpec ? -1 : 1;
            }
            int supplyCmp = Comparator.nullsLast(BigDecimal::compareTo)
                    .compare(left.minSupplyHours, right.minSupplyHours);
            if (supplyCmp != 0) {
                return supplyCmp;
            }
            return Integer.compare(left.minOriginalSeq, right.minOriginalSeq);
        };
        return Collections.min(candidates, comparator);
    }

    /**
     * 逆序扫描节点列表获取最近非空基部胶集合，全部为空时回退至入参兜底集合。
     *
     * @param orderedNodes      已有顺序节点列表
     * @param fallbackBaseGlues 兜底基部胶集合
     * @param <T>               任务类型
     * @return 最近非空基部胶集合
     */
    private <T extends ScheduleTaskDraftModel> Set<String> resolveLatestNonEmptyBaseGlues(
            List<ScheduleTaskNode<T>> orderedNodes,
            Set<String> fallbackBaseGlues) {
        for (int i = orderedNodes.size() - 1; i >= 0; i--) {
            T task = orderedNodes.get(i).getTask();
            if (task == null) {
                continue;
            }
            Set<String> parsed = ExtrusionBaseGlueCodeUtils.parseCodeSet(task.getBaseGlueCode());
            if (!parsed.isEmpty()) {
                return parsed;
            }
        }
        return fallbackBaseGlues == null ? Collections.emptySet() : fallbackBaseGlues;
    }

    private <T extends ScheduleTaskDraftModel> List<ScheduleTaskNode<T>> orderSegmentByMouthPlate(
            List<IndexedNode<T>> segmentNodes,
            String prevMouthPlate) {
        Map<String, List<IndexedNode<T>>> byMouthPlate = new LinkedHashMap<>();
        Set<String> extremeMouthPlates = new HashSet<>();
        for (IndexedNode<T> item : segmentNodes) {
            T task = item.node.getTask();
            String mouth = task == null || StrUtil.isBlank(task.getMouthPlateCode()) ? "" : task.getMouthPlateCode().trim();
            byMouthPlate.computeIfAbsent(mouth, key -> new ArrayList<>()).add(item);
            if (item.supplyLevel == LEVEL_EXTREME_URGENT) {
                extremeMouthPlates.add(mouth);
            }
        }
        List<Map.Entry<String, List<IndexedNode<T>>>> mouthEntries = new ArrayList<>(byMouthPlate.entrySet());
        mouthEntries.sort((left, right) -> {
            boolean leftExtreme = enableExtremeUrgentGuard && extremeMouthPlates.contains(left.getKey());
            boolean rightExtreme = enableExtremeUrgentGuard && extremeMouthPlates.contains(right.getKey());
            if (leftExtreme != rightExtreme) {
                return leftExtreme ? -1 : 1;
            }
            // 仅紧邻入口 prevMouthPlate 的首层参与口型衔接；极急层前置后，非极急层不再按已失效的入口口型抢序
            boolean applyPrevMouthMatch = !enableExtremeUrgentGuard || extremeMouthPlates.isEmpty() || leftExtreme;
            if (applyPrevMouthMatch) {
                boolean leftMatched = isSameNonBlank(left.getKey(), prevMouthPlate);
                boolean rightMatched = isSameNonBlank(right.getKey(), prevMouthPlate);
                if (leftMatched != rightMatched) {
                    return leftMatched ? -1 : 1;
                }
            }
            return Integer.compare(left.getValue().get(0).originalSeq, right.getValue().get(0).originalSeq);
        });
        List<ScheduleTaskNode<T>> ordered = new ArrayList<>(segmentNodes.size());
        for (Map.Entry<String, List<IndexedNode<T>>> entry : mouthEntries) {
            for (IndexedNode<T> item : entry.getValue()) {
                ordered.add(item.node);
            }
        }
        return ordered;
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> ChainMetrics evaluateMetrics(
            C context,
            List<ScheduleTaskNode<T>> nodes,
            int fixedCount,
            AnchorInfo anchor,
            String machineCode,
            int shiftOrder,
            ExtrusionShiftSequenceSupplyThreshold threshold,
            BigDecimal fixedReferenceSpeed) {
        BigDecimal totalPlanQty = BigDecimal.ZERO;
        BigDecimal totalSwitchCapDeduct = BigDecimal.ZERO;
        BigDecimal segmentSwitchCapDeduct = BigDecimal.ZERO;
        BigDecimal segmentSwitchHours = BigDecimal.ZERO;

        for (int i = 0; i < nodes.size(); i++) {
            T task = nodes.get(i).getTask();
            if (task == null) {
                continue;
            }
            totalPlanQty = totalPlanQty.add(nvl(task.getPlanQty()));
            BigDecimal glueDeduct = nvl(task.getPreviousGlueSwitchCapacityDeduct());
            totalSwitchCapDeduct = totalSwitchCapDeduct.add(glueDeduct);
            if (i >= fixedCount) {
                segmentSwitchCapDeduct = segmentSwitchCapDeduct.add(glueDeduct);
                segmentSwitchHours = segmentSwitchHours
                        .add(nvl(task.getPreviousSpecSwitchHours()))
                        .add(nvl(task.getPreviousGlueSwitchHours()));
            }
        }

        ScheduleShiftTimeWindowModel shiftWindow = context.getShiftTimeWindowMap() == null
                ? null : context.getShiftTimeWindowMap().get(shiftOrder);
        Date[] physicalShiftWindow = resolvePhysicalShiftWindow(context, shiftOrder, shiftWindow);
        long estimateCursorMs = resolveEstimateStartMillis(context, nodes, fixedCount, physicalShiftWindow);

        int shortageViolationCount = 0;
        int urgentLeadViolation = 0;
        int seenNonExtreme = 0;
        int mainGlueSwitches = 0;
        int baseGlueSwitches = 0;
        int baseGlueDiffCount = 0;
        int mouthPlateSwitches = 0;

        String prevGlue = anchor.glueCode;
        String prevMouth = anchor.mouthPlateCode;
        Set<String> lastNonEmptyBaseGlues = (anchor.hasAnchor && !anchor.baseGlues.isEmpty())
                ? anchor.baseGlues : Collections.emptySet();

        for (int i = fixedCount; i < nodes.size(); i++) {
            T task = nodes.get(i).getTask();
            if (task == null) {
                continue;
            }
            String curGlue = StrUtil.trimToNull(task.getGlueCode());
            String curMouth = StrUtil.trimToNull(task.getMouthPlateCode());
            if (!Objects.equals(prevGlue, curGlue)) {
                mainGlueSwitches++;
            }
            if (!Objects.equals(prevMouth, curMouth)) {
                mouthPlateSwitches++;
            }
            prevGlue = curGlue;
            prevMouth = curMouth;

            Set<String> curBaseGlues = ExtrusionBaseGlueCodeUtils.parseCodeSet(task.getBaseGlueCode());
            if (!curBaseGlues.isEmpty()) {
                if (!lastNonEmptyBaseGlues.isEmpty() && !lastNonEmptyBaseGlues.equals(curBaseGlues)) {
                    baseGlueSwitches++;
                    baseGlueDiffCount += ExtrusionBaseGlueCodeUtils.calculateSymmetricDiffCount(
                            lastNonEmptyBaseGlues, curBaseGlues);
                }
                lastNonEmptyBaseGlues = curBaseGlues;
            }

            int level = resolveSupplyLevel(task, threshold);
            if (level == LEVEL_EXTREME_URGENT) {
                urgentLeadViolation += seenNonExtreme;
            } else {
                seenNonExtreme++;
            }

            BigDecimal nodeSwitchHours = nvl(task.getPreviousSpecSwitchHours()).add(nvl(task.getPreviousGlueSwitchHours()));
            if (estimateCursorMs > 0L) {
                estimateCursorMs += hoursToMillis(nodeSwitchHours);
                if (task.getStockShortageTime() != null && estimateCursorMs > task.getStockShortageTime().getTime()) {
                    shortageViolationCount++;
                }
                BigDecimal speed = task.getMachineSpeed();
                if (speed != null && speed.signum() > 0 && nvl(task.getPlanQty()).signum() > 0) {
                    BigDecimal prodHours = nvl(task.getPlanQty()).divide(speed, 6, RoundingMode.HALF_UP);
                    estimateCursorMs += hoursToMillis(prodHours);
                }
            }
        }

        boolean shiftCapacityFit = evaluateShiftCapacityFit(
                context, machineCode, shiftOrder, totalPlanQty, totalSwitchCapDeduct,
                physicalShiftWindow, estimateCursorMs, fixedReferenceSpeed);

        return new ChainMetrics(segmentSwitchCapDeduct, segmentSwitchHours, shiftCapacityFit,
                shortageViolationCount, urgentLeadViolation, mainGlueSwitches,
                baseGlueSwitches, baseGlueDiffCount, mouthPlateSwitches);
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> long resolveEstimateStartMillis(
            C context,
            List<ScheduleTaskNode<T>> nodes,
            int fixedCount,
            Date[] physicalShiftWindow) {
        long shiftStartMs = physicalShiftWindow != null && physicalShiftWindow[0] != null
                ? physicalShiftWindow[0].getTime() : 0L;
        ScheduleRecalcScope recalcScope = context.getRecalcScope();
        if (recalcScope != null && recalcScope.getRecalcStartTime() != null) {
            shiftStartMs = Math.max(shiftStartMs, recalcScope.getRecalcStartTime().getTime());
        }
        if (fixedCount <= 0) {
            return shiftStartMs;
        }
        long cursor = shiftStartMs;
        for (int i = 0; i < fixedCount; i++) {
            ScheduleTaskNode<T> fixedNode = nodes.get(i);
            if (fixedNode.getEndTime() != null) {
                cursor = fixedNode.getEndTime().getTime();
            } else if (cursor > 0L && fixedNode.getTask() != null) {
                T task = fixedNode.getTask();
                BigDecimal switchHours = nvl(task.getPreviousSpecSwitchHours()).add(nvl(task.getPreviousGlueSwitchHours()));
                cursor += hoursToMillis(switchHours);
                if (task.getMachineSpeed() != null && task.getMachineSpeed().signum() > 0
                        && nvl(task.getPlanQty()).signum() > 0) {
                    cursor += hoursToMillis(nvl(task.getPlanQty()).divide(task.getMachineSpeed(), 6, RoundingMode.HALF_UP));
                }
            }
        }
        return cursor;
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> boolean evaluateShiftCapacityFit(
            C context,
            String machineCode,
            int shiftOrder,
            BigDecimal totalPlanQty,
            BigDecimal totalSwitchCapDeduct,
            Date[] physicalShiftWindow,
            long estimateEndMs,
            BigDecimal fixedReferenceSpeed) {
        if (physicalShiftWindow != null && physicalShiftWindow[1] != null && estimateEndMs > 0L
                && estimateEndMs > physicalShiftWindow[1].getTime()) {
            return false;
        }
        M candidate = findCandidate(context.getMachineCandidateList(), machineCode);
        if (candidate == null || candidate.getMaxCapacity() == null || candidate.getMaxCapacity().signum() <= 0) {
            return true;
        }
        BigDecimal maxCapacity = candidate.getMaxCapacity();
        BigDecimal maintenanceHours = candidate.getMaintenanceHoursByShift() != null
                && candidate.getMaintenanceHoursByShift().containsKey(shiftOrder)
                ? nvl(candidate.getMaintenanceHoursByShift().get(shiftOrder))
                : nvl(candidate.getMaintenanceHours());
        BigDecimal refSpeed = nvl(fixedReferenceSpeed);
        BigDecimal availableCapacity = maxCapacity.subtract(maintenanceHours.multiply(refSpeed)).max(BigDecimal.ZERO);
        return totalPlanQty.add(totalSwitchCapDeduct).compareTo(availableCapacity.add(FULL_CAPACITY_EPSILON)) <= 0;
    }

    /**
     * 基于重排前完整链计算固定维保参考机速，供优化前后两次产能适配门控复用，避免首节点变化引起扣减漂移。
     *
     * @param context       排程上下文
     * @param originalNodes 重排前完整节点列表（含固定前缀）
     * @param machineCode   机台编码
     * @param <C>           上下文类型
     * @param <T>           任务类型
     * @param <M>           机台候选类型
     * @return 固定维保参考机速
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> BigDecimal resolveFixedReferenceSpeed(
            C context, List<ScheduleTaskNode<T>> originalNodes, String machineCode) {
        M candidate = findCandidate(context.getMachineCandidateList(), machineCode);
        return resolveReferenceSpeed(candidate, originalNodes);
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, M>,
            T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> Date[] resolvePhysicalShiftWindow(
            C context,
            int shiftOrder,
            ScheduleShiftTimeWindowModel shiftWindow) {
        if (context == null || context.getScheduleDate() == null || shiftWindow == null
                || StrUtil.isBlank(shiftWindow.getPlanStartTime())
                || StrUtil.isBlank(shiftWindow.getPlanEndTime())) {
            return null;
        }
        int dateStartOffset = resolveDateStartOffset(context.getParamMap());
        ZoneId zoneId = resolveFactoryZoneId(context.getParamMap());
        try {
            return SchedulePhysicalShiftTimeUtils.resolveShiftWindow(
                    context.getScheduleDate(),
                    dateStartOffset,
                    shiftOrder,
                    shiftWindow.getPlanStartTime(),
                    shiftWindow.getPlanEndTime(),
                    shiftWindow.getCrossDayFlag(),
                    zoneId);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private int resolveDateStartOffset(Map<String, ScheduleParamValueModel> paramMap) {
        if (paramMap == null) {
            return -1;
        }
        ScheduleParamValueModel param = paramMap.get("SYS0801009");
        if (param == null) {
            param = paramMap.get("SYS0901009");
        }
        if (param == null || StrUtil.isBlank(param.getEffectiveValue())) {
            return -1;
        }
        try {
            return Integer.parseInt(param.getEffectiveValue().trim());
        } catch (NumberFormatException exception) {
            return -1;
        }
    }

    private ZoneId resolveFactoryZoneId(Map<String, ScheduleParamValueModel> paramMap) {
        if (paramMap != null) {
            ScheduleParamValueModel zoneParam = paramMap.get("FACTORY_ZONE_ID");
            if (zoneParam != null && StrUtil.isNotBlank(zoneParam.getEffectiveValue())) {
                try {
                    return ZoneId.of(zoneParam.getEffectiveValue().trim());
                } catch (RuntimeException ignored) {
                    // 非法时区配置回退默认工厂时区
                }
            }
        }
        return ZoneId.of(SchedulePhysicalShiftTimeUtils.DEFAULT_FACTORY_ZONE_ID);
    }

    private <T extends ScheduleTaskDraftModel, M extends ScheduleMachineCandidateModel> BigDecimal resolveReferenceSpeed(
            M candidate, List<ScheduleTaskNode<T>> nodes) {
        for (ScheduleTaskNode<T> node : nodes) {
            if (node.getTask() != null && node.getTask().getMachineSpeed() != null
                    && node.getTask().getMachineSpeed().signum() > 0) {
                return node.getTask().getMachineSpeed();
            }
        }
        return candidate == null ? BigDecimal.ZERO : nvl(candidate.getMachineSpeed());
    }

    private <M extends ScheduleMachineCandidateModel> M findCandidate(List<M> candidates, String machineCode) {
        if (CollUtil.isEmpty(candidates) || StrUtil.isBlank(machineCode)) {
            return null;
        }
        for (M candidate : candidates) {
            if (candidate != null && Objects.equals(machineCode, candidate.getMachineCode())) {
                return candidate;
            }
        }
        return null;
    }

    private String checkGateAndImprovement(ChainMetrics before, ChainMetrics after) {
        if (after.switchCapacityDeduct.compareTo(before.switchCapacityDeduct) > 0
                || after.switchHours.compareTo(before.switchHours) > 0) {
            return "换型资源增加";
        }
        if (before.shiftCapacityFit && !after.shiftCapacityFit) {
            return "超出本班产能或班末时间";
        }
        int primaryCompare = comparePrimaryIndicators(after, before);
        if (primaryCompare >= 0) {
            return "主指标未改善";
        }
        return null;
    }

    private int comparePrimaryIndicators(ChainMetrics left, ChainMetrics right) {
        int cmp = Integer.compare(left.mainGlueSwitches, right.mainGlueSwitches);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(left.baseGlueSwitches, right.baseGlueSwitches);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(left.baseGlueDiffCount, right.baseGlueDiffCount);
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(left.mouthPlateSwitches, right.mouthPlateSwitches);
    }

    private <T extends ScheduleTaskDraftModel> int resolveSupplyLevel(
            T task, ExtrusionShiftSequenceSupplyThreshold threshold) {
        if (task == null) {
            return LEVEL_NORMAL;
        }
        if (isNoStockNewSpec(task)) {
            return LEVEL_EXTREME_URGENT;
        }
        BigDecimal supplyHours = task.getSupplyHours();
        if (supplyHours == null || threshold == null) {
            return LEVEL_NORMAL;
        }
        if (threshold.getExtremeUrgentSupplyHours().signum() > 0
                && supplyHours.compareTo(threshold.getExtremeUrgentSupplyHours()) < 0) {
            return LEVEL_EXTREME_URGENT;
        }
        if (threshold.getUrgentSupplyHours().signum() > 0
                && supplyHours.compareTo(threshold.getUrgentSupplyHours()) < 0) {
            return LEVEL_URGENT;
        }
        return LEVEL_NORMAL;
    }

    private <T extends ScheduleTaskDraftModel> boolean isNoStockNewSpec(T task) {
        if (task == null) {
            return false;
        }
        ScheduleNewSpecInfoModel newSpecInfo = task.getNewSpecInfo();
        if (newSpecInfo == null || !newSpecInfo.isNewSpecHit()) {
            return false;
        }
        return task.getRollingStockQty() == null || task.getRollingStockQty().signum() <= 0;
    }

    private <T extends ScheduleTaskDraftModel> boolean isSecondaryShiftNode(T task, int shiftOrder) {
        if (task == null) {
            return false;
        }
        if (Boolean.TRUE.equals(task.getExtraCreateTask())) {
            return true;
        }
        if (BigDecimalUtils.valueOf(task.getCurrentShiftDemandQty()).signum() <= 0) {
            return true;
        }
        return task.getSourceShiftOrder() != null && task.getSourceShiftOrder() > shiftOrder;
    }

    private <T extends ScheduleTaskDraftModel> boolean isSameTaskOrder(
            List<ScheduleTaskNode<T>> left, List<ScheduleTaskNode<T>> right) {
        if (left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!Objects.equals(left.get(i).getTaskId(), right.get(i).getTaskId())) {
                return false;
            }
        }
        return true;
    }

    private boolean isSameNonBlank(String left, String right) {
        return StrUtil.isNotBlank(left) && StrUtil.isNotBlank(right)
                && Objects.equals(left.trim(), right.trim());
    }

    private long hoursToMillis(BigDecimal hours) {
        if (hours == null || hours.signum() <= 0) {
            return 0L;
        }
        return hours.multiply(BigDecimal.valueOf(MILLIS_PER_HOUR)).longValue();
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static final class AnchorInfo {
        private final String glueCode;
        private final Set<String> baseGlues;
        private final String mouthPlateCode;
        private final boolean hasAnchor;

        private AnchorInfo(String glueCode, Set<String> baseGlues, String mouthPlateCode, boolean hasAnchor) {
            this.glueCode = StrUtil.trimToNull(glueCode);
            this.baseGlues = baseGlues == null ? Collections.emptySet() : baseGlues;
            this.mouthPlateCode = StrUtil.trimToNull(mouthPlateCode);
            this.hasAnchor = hasAnchor
                    && (this.glueCode != null || !this.baseGlues.isEmpty() || this.mouthPlateCode != null);
        }
    }

    private static final class IndexedNode<T extends ScheduleTaskDraftModel> {
        private final ScheduleTaskNode<T> node;
        private final int originalSeq;
        private final int supplyLevel;
        private final boolean noStockNewSpec;
        private final boolean secondaryShiftNode;

        private IndexedNode(ScheduleTaskNode<T> node, int originalSeq, int supplyLevel,
                            boolean noStockNewSpec, boolean secondaryShiftNode) {
            this.node = node;
            this.originalSeq = originalSeq;
            this.supplyLevel = supplyLevel;
            this.noStockNewSpec = noStockNewSpec;
            this.secondaryShiftNode = secondaryShiftNode;
        }
    }

    @Getter
    public static final class ChainMetrics {
        private final BigDecimal switchCapacityDeduct;
        private final BigDecimal switchHours;
        private final boolean shiftCapacityFit;
        private final int shortageViolationCount;
        private final int urgentLeadViolation;
        private final int mainGlueSwitches;
        private final int baseGlueSwitches;
        private final int baseGlueDiffCount;
        private final int mouthPlateSwitches;

        public ChainMetrics(BigDecimal switchCapacityDeduct, BigDecimal switchHours, boolean shiftCapacityFit,
                            int shortageViolationCount, int urgentLeadViolation,
                            int mainGlueSwitches, int baseGlueSwitches, int baseGlueDiffCount,
                            int mouthPlateSwitches) {
            this.switchCapacityDeduct = switchCapacityDeduct;
            this.switchHours = switchHours;
            this.shiftCapacityFit = shiftCapacityFit;
            this.shortageViolationCount = shortageViolationCount;
            this.urgentLeadViolation = urgentLeadViolation;
            this.mainGlueSwitches = mainGlueSwitches;
            this.baseGlueSwitches = baseGlueSwitches;
            this.baseGlueDiffCount = baseGlueDiffCount;
            this.mouthPlateSwitches = mouthPlateSwitches;
        }
    }

    @Getter
    public static final class OptimizeResult {
        private final boolean evaluated;
        private final boolean applied;
        private final String machineCode;
        private final Integer shiftOrder;
        private final int taskCount;
        private final ChainMetrics beforeMetrics;
        private final ChainMetrics afterMetrics;
        private final String reason;

        private OptimizeResult(boolean evaluated, boolean applied, String machineCode, Integer shiftOrder,
                               int taskCount, ChainMetrics beforeMetrics, ChainMetrics afterMetrics, String reason) {
            this.evaluated = evaluated;
            this.applied = applied;
            this.machineCode = machineCode;
            this.shiftOrder = shiftOrder;
            this.taskCount = taskCount;
            this.beforeMetrics = beforeMetrics;
            this.afterMetrics = afterMetrics;
            this.reason = reason;
        }

        private static OptimizeResult skipped(String reason) {
            return new OptimizeResult(false, false, null, null, 0, null, null, reason);
        }

        private static OptimizeResult applied(String machineCode, Integer shiftOrder, int taskCount,
                                              ChainMetrics before, ChainMetrics after) {
            return new OptimizeResult(true, true, machineCode, shiftOrder, taskCount, before, after, null);
        }

        private static OptimizeResult rolledBack(String machineCode, Integer shiftOrder, int taskCount,
                                                 ChainMetrics before, ChainMetrics after, String reason) {
            return new OptimizeResult(true, false, machineCode, shiftOrder, taskCount, before, after, reason);
        }

        public String toProcessLogText() {
            String resultLabel = applied ? "应用" : "回滚(" + reason + ")";
            return String.format(
                    "班内顺序优化：机台=%s，班次=%s，任务数=%d，主胶切换=%d->%d，基部胶切换=%d->%d，基部胶换胶种数=%d->%d，口型切换=%d->%d，换型工时=%s->%s，极急前置违例=%d->%d，预计缺料节点=%d->%d，结果=%s",
                    machineCode,
                    shiftOrder,
                    taskCount,
                    beforeMetrics.getMainGlueSwitches(),
                    afterMetrics.getMainGlueSwitches(),
                    beforeMetrics.getBaseGlueSwitches(),
                    afterMetrics.getBaseGlueSwitches(),
                    beforeMetrics.getBaseGlueDiffCount(),
                    afterMetrics.getBaseGlueDiffCount(),
                    beforeMetrics.getMouthPlateSwitches(),
                    afterMetrics.getMouthPlateSwitches(),
                    beforeMetrics.getSwitchHours().stripTrailingZeros().toPlainString(),
                    afterMetrics.getSwitchHours().stripTrailingZeros().toPlainString(),
                    beforeMetrics.getUrgentLeadViolation(),
                    afterMetrics.getUrgentLeadViolation(),
                    beforeMetrics.getShortageViolationCount(),
                    afterMetrics.getShortageViolationCount(),
                    resultLabel);
        }
    }

    /**
     * 同主胶单段内按归一化基部胶键归集的子组快照。
     *
     * @param <T> 任务类型
     */
    private static final class BaseGlueSubGroup<T extends ScheduleTaskDraftModel> {
        private final Set<String> baseGlues;
        private final List<IndexedNode<T>> nodes;
        private final boolean hasExtremeUrgent;
        private final int maxLevel;
        private final boolean hasNoStockNewSpec;
        private final BigDecimal minSupplyHours;
        private final int minOriginalSeq;
        private final Set<String> mouthPlates;
        private final Set<String> extremeMouthPlates;

        private BaseGlueSubGroup(String baseGlueKey, List<IndexedNode<T>> nodes) {
            this.baseGlues = ExtrusionBaseGlueCodeUtils.parseCodeSet(baseGlueKey);
            this.nodes = nodes;
            boolean extreme = false;
            int level = LEVEL_NORMAL;
            boolean noStock = false;
            BigDecimal minSupply = null;
            int minSeq = Integer.MAX_VALUE;
            Set<String> mouths = new HashSet<>();
            Set<String> extremeMouths = new HashSet<>();
            for (IndexedNode<T> item : nodes) {
                boolean itemExtreme = item.supplyLevel == LEVEL_EXTREME_URGENT;
                if (itemExtreme) {
                    extreme = true;
                }
                level = Math.max(level, item.supplyLevel);
                noStock = noStock || item.noStockNewSpec;
                minSeq = Math.min(minSeq, item.originalSeq);
                T task = item.node.getTask();
                if (task != null) {
                    if (task.getSupplyHours() != null) {
                        minSupply = minSupply == null ? task.getSupplyHours() : minSupply.min(task.getSupplyHours());
                    }
                    String mouth = StrUtil.trimToNull(task.getMouthPlateCode());
                    if (mouth != null) {
                        mouths.add(mouth);
                        if (itemExtreme) {
                            extremeMouths.add(mouth);
                        }
                    }
                }
            }
            this.hasExtremeUrgent = extreme;
            this.maxLevel = level;
            this.hasNoStockNewSpec = noStock;
            this.minSupplyHours = minSupply;
            this.minOriginalSeq = minSeq;
            this.mouthPlates = mouths;
            this.extremeMouthPlates = extremeMouths;
        }

        /**
         * 判断子组首排层是否可直接衔接指定口型板。
         *
         * @param trimmedMouthPlate        已去空白的目标口型板编码
         * @param enableExtremeUrgentGuard 是否启用极急护栏
         * @return 启用极急护栏且子组含极急任务时，仅当极急口型集合包含目标口型返回 true；否则全量口型集合包含即返回 true
         */
        private boolean canLeadWithMouthPlate(String trimmedMouthPlate, boolean enableExtremeUrgentGuard) {
            if (trimmedMouthPlate == null) {
                return false;
            }
            if (enableExtremeUrgentGuard && hasExtremeUrgent) {
                return extremeMouthPlates.contains(trimmedMouthPlate);
            }
            return mouthPlates.contains(trimmedMouthPlate);
        }
    }

    private final class GlueGroup<T extends ScheduleTaskDraftModel> {
        private final String glueCode;
        private final List<IndexedNode<T>> nodes;
        private final int maxLevel;
        private final boolean hasNoStockNewSpec;
        private final BigDecimal minSupplyHours;
        private final Set<String> baseGlues;
        private final boolean allSecondaryShiftNodes;
        private final int minOriginalSeq;

        private GlueGroup(String glueCode, List<IndexedNode<T>> nodes) {
            this.glueCode = glueCode;
            this.nodes = nodes;
            int level = LEVEL_NORMAL;
            boolean noStock = false;
            BigDecimal minSupply = null;
            Set<String> glues = new LinkedHashSet<>();
            boolean allSecondary = true;
            int minSeq = Integer.MAX_VALUE;
            for (IndexedNode<T> item : nodes) {
                level = Math.max(level, item.supplyLevel);
                noStock = noStock || item.noStockNewSpec;
                allSecondary = allSecondary && item.secondaryShiftNode;
                minSeq = Math.min(minSeq, item.originalSeq);
                T task = item.node.getTask();
                if (task != null) {
                    if (task.getSupplyHours() != null) {
                        minSupply = minSupply == null ? task.getSupplyHours() : minSupply.min(task.getSupplyHours());
                    }
                    glues.addAll(ExtrusionBaseGlueCodeUtils.parseCodeSet(task.getBaseGlueCode()));
                }
            }
            this.maxLevel = level;
            this.hasNoStockNewSpec = noStock;
            this.minSupplyHours = minSupply;
            this.baseGlues = glues;
            this.allSecondaryShiftNodes = allSecondary;
            this.minOriginalSeq = minSeq;
        }
    }
}
