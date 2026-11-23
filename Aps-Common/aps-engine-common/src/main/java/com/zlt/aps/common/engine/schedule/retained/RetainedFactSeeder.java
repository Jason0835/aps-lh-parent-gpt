package com.zlt.aps.common.engine.schedule.retained;

import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.core.utils.BigDecimalUtils;
import com.zlt.aps.common.engine.schedule.ScheduleTaskLinkedList;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleRecalcScope;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;
import lombok.Getter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 公共保留事实注入器。
 *
 * <p>在滚动重算进入引擎前执行：① 将 {@code 1..K-1} 冻结班正计划行按班序与顺位挂入机台链，
 * 供前驱链尾回扫主胶/基部胶/口型并写入小胶种绑定；② 按 {@code 1..K-1} 班序逐班还原递进产品机台绑定历史
 * （同冻结班历史拆单取正量最大、编码升序机台），使 {@code K} 班通过 {@code floorEntry(K)} 继承最近前置有量机台；
 * ③ 将 {@code K} 班 {@code FINISH_QTY > 0} 的行生成链首保底节点（{@code ceil(FINISH_QTY)}），并将该物料在
 * {@code K} 班的绑定机台锁定为报工机台。</p>
 */
public final class RetainedFactSeeder {

    /**
     * 将存量排程结果注入滚动重算上下文。
     *
     * @param context         领域排程上下文（须已设置 ROLLING 模式的 RecalcScope）
     * @param existingRows    当前主侧批次存量结果行列表
     * @param accessor        存量行字段读取器
     * @param taskFactory     领域保留事实任务工厂
     * @param shiftCodePrefix 班次编码前缀（如 {@code "CLASS"}）
     * @param <C>             上下文类型
     * @param <T>             任务草稿类型
     * @param <R>             存量结果行实体类型
     * @return 注入结果汇总
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>,
            T extends ScheduleTaskDraftModel, R> SeedResult<T> seed(
            C context,
            List<R> existingRows,
            RetainedFactRowAccessor<R> accessor,
            RetainedFactTaskFactory<C, T> taskFactory,
            String shiftCodePrefix) {
        if (context == null || existingRows == null || existingRows.isEmpty()) {
            return SeedResult.empty();
        }
        ScheduleRecalcScope recalcScope = context.getRecalcScope();
        if (!recalcScope.isRolling()) {
            return SeedResult.empty();
        }
        int startShiftOrder = recalcScope.getStartShiftOrder();
        List<T> frozenTasks = new ArrayList<>();
        List<T> floorTasks = new ArrayList<>();
        Map<String, BigDecimal> frozenPlanQtyByProcess = new LinkedHashMap<>();
        Map<Integer, Map<String, BigDecimal>> frozenFinishQtyByShift = new LinkedHashMap<>();

        // 1. 按 1..K-1 班序注入冻结班正计划量保留事实与递进绑定历史，并独立汇总全部正完成量供轻量关账使用。
        for (int shiftOrder = 1; shiftOrder < startShiftOrder; shiftOrder++) {
            Map<String, BigDecimal> shiftFinishMap = this.collectFrozenShiftFinishQty(
                    existingRows, accessor, shiftOrder);
            if (!shiftFinishMap.isEmpty()) {
                frozenFinishQtyByShift.put(shiftOrder, shiftFinishMap);
            }
            List<ScheduleRetainedFact> shiftFacts = this.extractFrozenShiftFacts(existingRows, accessor, shiftOrder);
            if (shiftFacts.isEmpty()) {
                continue;
            }
            // 按机台分组并按顺位与行号稳定排序后挂链。
            for (ScheduleRetainedFact fact : this.orderFactsByMachine(shiftFacts)) {
                T task = this.appendFactNode(context, fact, taskFactory, shiftCodePrefix);
                frozenTasks.add(task);
                frozenPlanQtyByProcess.merge(fact.getProcessCode(), fact.getPlanQty(), BigDecimal::add);
                this.bindSmallGlueIfNeeded(context, fact);
            }
            // 按该班各物料在各机台的正计划量汇总，取最大正量（相同时机台编码升序）写入该班绑定历史。
            this.recordShiftBindingsByMaxQty(context, shiftOrder, shiftFacts, false);
        }

        // 2. 提取 K 班已报工保底事实（FINISH_QTY > 0），生成链首保底节点并锁定 K 班报工机台。
        List<ScheduleRetainedFact> floorFacts = this.extractStartShiftFloorFacts(existingRows, accessor, startShiftOrder);
        if (!floorFacts.isEmpty()) {
            for (ScheduleRetainedFact fact : this.orderFactsByMachine(floorFacts)) {
                T task = this.appendFactNode(context, fact, taskFactory, shiftCodePrefix);
                floorTasks.add(task);
                this.bindSmallGlueIfNeeded(context, fact);
            }
            this.recordShiftBindingsByMaxQty(context, startShiftOrder, floorFacts, true);
        }

        return new SeedResult<>(frozenTasks, floorTasks, frozenPlanQtyByProcess, frozenFinishQtyByShift);
    }

    /**
     * 按机台保序分组并在同机台内按顺位与行号稳定排序，展开为待挂链列表。
     *
     * @param facts 原始保留事实列表
     * @return 按机台分组且组内有序的保留事实列表
     */
    private List<ScheduleRetainedFact> orderFactsByMachine(List<ScheduleRetainedFact> facts) {
        Map<String, List<ScheduleRetainedFact>> factsByMachine = facts.stream()
                .collect(Collectors.groupingBy(ScheduleRetainedFact::getMachineCode,
                        LinkedHashMap::new, Collectors.toList()));
        List<ScheduleRetainedFact> ordered = new ArrayList<>(facts.size());
        for (List<ScheduleRetainedFact> machineFacts : factsByMachine.values()) {
            machineFacts.sort(this.factOrderComparator());
            ordered.addAll(machineFacts);
        }
        return ordered;
    }

    /**
     * 汇总单个冻结班次全部正完成量（独立于计划量是否为正，避免计划置零但存在 MES 报工的行被漏计）。
     *
     * @param existingRows 存量结果行列表
     * @param accessor     字段读取器
     * @param shiftOrder   冻结班次序号
     * @param <R>          存量结果行类型
     * @return 按物料编码汇总的冻结班正完成量映射
     */
    private <R> Map<String, BigDecimal> collectFrozenShiftFinishQty(List<R> existingRows,
                                                                    RetainedFactRowAccessor<R> accessor,
                                                                    int shiftOrder) {
        Map<String, BigDecimal> shiftFinishMap = new LinkedHashMap<>();
        for (R row : existingRows) {
            if (row == null) {
                continue;
            }
            String processCode = StrUtil.trim(accessor.getProcessCode(row));
            if (StrUtil.isBlank(processCode)) {
                continue;
            }
            BigDecimal finishQty = BigDecimalUtils.valueOf(accessor.getShiftFinishQty(row, shiftOrder));
            if (finishQty.signum() > 0) {
                shiftFinishMap.merge(processCode, finishQty, BigDecimal::add);
            }
        }
        return shiftFinishMap;
    }

    /**
     * 提取单个冻结班次中计划量大于 0 的保留事实。
     *
     * @param existingRows 存量结果行列表
     * @param accessor     字段读取器
     * @param shiftOrder   冻结班次序号
     * @param <R>          存量结果行类型
     * @return 标准保留事实列表
     */
    private <R> List<ScheduleRetainedFact> extractFrozenShiftFacts(List<R> existingRows,
                                                                   RetainedFactRowAccessor<R> accessor,
                                                                   int shiftOrder) {
        List<ScheduleRetainedFact> result = new ArrayList<>();
        for (R row : existingRows) {
            if (row == null) {
                continue;
            }
            String machineCode = StrUtil.trim(accessor.getMachineCode(row));
            String processCode = StrUtil.trim(accessor.getProcessCode(row));
            if (StrUtil.isBlank(machineCode) || StrUtil.isBlank(processCode)) {
                continue;
            }
            BigDecimal planQty = BigDecimalUtils.valueOf(accessor.getShiftPlanQty(row, shiftOrder));
            BigDecimal finishQty = BigDecimalUtils.valueOf(accessor.getShiftFinishQty(row, shiftOrder));
            if (planQty.signum() <= 0) {
                continue;
            }
            result.add(this.buildFact(row, accessor, machineCode, processCode, shiftOrder, planQty, finishQty, false));
        }
        return result;
    }

    /**
     * 提取起始重算班次 K 中已报工（{@code FINISH_QTY > 0}）的保底保留事实。
     *
     * @param existingRows    存量结果行列表
     * @param accessor        字段读取器
     * @param startShiftOrder 起始重算班次 K
     * @param <R>             存量结果行类型
     * @return 保底保留事实列表
     */
    private <R> List<ScheduleRetainedFact> extractStartShiftFloorFacts(List<R> existingRows,
                                                                       RetainedFactRowAccessor<R> accessor,
                                                                       int startShiftOrder) {
        List<ScheduleRetainedFact> result = new ArrayList<>();
        for (R row : existingRows) {
            if (row == null) {
                continue;
            }
            String machineCode = StrUtil.trim(accessor.getMachineCode(row));
            String processCode = StrUtil.trim(accessor.getProcessCode(row));
            if (StrUtil.isBlank(machineCode) || StrUtil.isBlank(processCode)) {
                continue;
            }
            BigDecimal finishQty = BigDecimalUtils.valueOf(accessor.getShiftFinishQty(row, startShiftOrder));
            if (finishQty.signum() <= 0) {
                continue;
            }
            BigDecimal floorPlanQty = finishQty.setScale(0, RoundingMode.CEILING);
            result.add(this.buildFact(
                    row, accessor, machineCode, processCode, startShiftOrder, floorPlanQty, finishQty, true));
        }
        return result;
    }

    /**
     * 组装单条标准保留事实对象。
     */
    private <R> ScheduleRetainedFact buildFact(R row,
                                               RetainedFactRowAccessor<R> accessor,
                                               String machineCode,
                                               String processCode,
                                               int shiftOrder,
                                               BigDecimal planQty,
                                               BigDecimal finishQty,
                                               boolean floorNode) {
        ScheduleRetainedFact fact = new ScheduleRetainedFact();
        fact.setRowId(accessor.getRowId(row));
        fact.setOrderNo(StrUtil.trim(accessor.getOrderNo(row)));
        fact.setMachineCode(machineCode);
        fact.setProcessCode(processCode);
        fact.setConstructionVersion(StrUtil.trim(accessor.getConstructionVersion(row)));
        fact.setMainGlueCode(StrUtil.trim(accessor.getMainGlueCode(row)));
        fact.setBaseGlueCode(StrUtil.trim(accessor.getBaseGlueCode(row)));
        fact.setMouthPlateCode(StrUtil.trim(accessor.getMouthPlateCode(row)));
        fact.setShiftOrder(shiftOrder);
        fact.setPlanQty(planQty);
        fact.setFinishQty(finishQty);
        fact.setSequence(accessor.getShiftSequence(row, shiftOrder));
        fact.setStartTime(accessor.getShiftStartTime(row, shiftOrder));
        fact.setEndTime(accessor.getShiftEndTime(row, shiftOrder));
        fact.setFloorNode(floorNode);
        return fact;
    }

    /**
     * 构造保留事实任务节点并挂入机台班次链与节点索引。
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, ?>,
            T extends ScheduleTaskDraftModel> T appendFactNode(
            C context,
            ScheduleRetainedFact fact,
            RetainedFactTaskFactory<C, T> taskFactory,
            String shiftCodePrefix) {
        T task = taskFactory.createRetainedTask(context, fact);
        String shiftCode = (StrUtil.isBlank(shiftCodePrefix) ? "CLASS" : shiftCodePrefix) + fact.getShiftOrder();
        ScheduleTaskLinkedList<T> chain = context.getTaskChainGroup().getOrCreate(
                fact.getMachineCode(), context.getScheduleDate(), fact.getShiftOrder());
        ScheduleTaskNode<T> node = new ScheduleTaskNode<>(
                task.getBusinessKey(), task, fact.getMachineCode(),
                context.getScheduleDate(), shiftCode, fact.getShiftOrder(), fact.getPlanQty());
        node.setStartTime(fact.getStartTime());
        node.setEndTime(fact.getEndTime());
        // 使用静默追加避免重排整链序号，防止同机台同班多条保留事实相互覆盖原顺位。
        chain.appendSilently(node);
        if (fact.getSequence() != null && fact.getSequence() > 0) {
            node.setSequence(fact.getSequence());
        }
        context.registerTaskNode(node.getTaskId(), node);
        context.getTaskDraftList().add(task);
        return task;
    }

    /**
     * 按班次内各机台数量合计（冻结班按计划量，K 班保底按报工量）选出最大机台写入绑定历史。
     */
    private void recordShiftBindingsByMaxQty(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                             int shiftOrder,
                                             List<ScheduleRetainedFact> facts,
                                             boolean useFinishQty) {
        Map<String, Map<String, BigDecimal>> qtyByProcessAndMachine = new LinkedHashMap<>();
        for (ScheduleRetainedFact fact : facts) {
            BigDecimal weight = useFinishQty
                    ? BigDecimalUtils.valueOf(fact.getFinishQty())
                    : BigDecimalUtils.valueOf(fact.getPlanQty());
            if (weight.signum() <= 0) {
                continue;
            }
            qtyByProcessAndMachine
                    .computeIfAbsent(fact.getProcessCode(), key -> new LinkedHashMap<>())
                    .merge(fact.getMachineCode(), weight, BigDecimal::add);
        }
        for (Map.Entry<String, Map<String, BigDecimal>> entry : qtyByProcessAndMachine.entrySet()) {
            String processCode = entry.getKey();
            String selectedMachine = entry.getValue().entrySet().stream()
                    .sorted(Comparator.<Map.Entry<String, BigDecimal>, BigDecimal>comparing(
                                    Map.Entry::getValue, Comparator.reverseOrder())
                            .thenComparing(Map.Entry::getKey))
                    .map(Map.Entry::getKey)
                    .findFirst()
                    .orElse(null);
            if (StrUtil.isNotBlank(selectedMachine)) {
                // 冻结班/保底事实直接按班序忠实还原历史绑定（保留前序已发生的停机换机或历史报工机台）。
                context.getProductMachineBindingHistoryMap()
                        .computeIfAbsent(processCode, key -> new TreeMap<>())
                        .put(shiftOrder, selectedMachine);
            }
        }
    }

    /**
     * 若保留事实的主胶或基部胶属于小胶种，写入小胶种机台绑定。
     */
    private void bindSmallGlueIfNeeded(ScheduleContextModel<?, ?, ?, ?, ?> context, ScheduleRetainedFact fact) {
        Set<String> smallGlueCodeSet = context.getSmallGlueCodeSet();
        if (smallGlueCodeSet == null || smallGlueCodeSet.isEmpty()) {
            return;
        }
        if (StrUtil.isNotBlank(fact.getMainGlueCode()) && smallGlueCodeSet.contains(fact.getMainGlueCode())) {
            context.getSmallGlueMachineMap().putIfAbsent(fact.getMainGlueCode(), fact.getMachineCode());
        }
        if (StrUtil.isNotBlank(fact.getBaseGlueCode()) && smallGlueCodeSet.contains(fact.getBaseGlueCode())) {
            context.getSmallGlueMachineMap().putIfAbsent(fact.getBaseGlueCode(), fact.getMachineCode());
        }
    }

    /**
     * 班内保留事实稳定排序器：按顺位升序（空顺位靠后），再按结果行 ID 升序。
     */
    private Comparator<ScheduleRetainedFact> factOrderComparator() {
        return Comparator.comparing(ScheduleRetainedFact::getSequence,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ScheduleRetainedFact::getRowId,
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /**
     * 注入保留事实的统计与产物汇总。
     *
     * @param <T> 领域任务草稿类型
     */
    @Getter
    public static final class SeedResult<T extends ScheduleTaskDraftModel> {

        /**
         * 冻结班（1..K-1）注入的保留事实任务列表。
         */
        private final List<T> frozenTasks;

        /**
         * K 班已报工注入的保底节点任务列表。
         */
        private final List<T> floorTasks;

        /**
         * 各物料在冻结班（1..K-1）的保留计划量合计，供 K 班前单点扣减成型余量额度台账。
         */
        private final Map<String, BigDecimal> frozenPlanQtyByProcess;

        /**
         * 各班次各物料冻结班 MES 完成量合计，供冻结班轻量关账使用。
         */
        private final Map<Integer, Map<String, BigDecimal>> frozenFinishQtyByShift;

        /**
         * 构造注入结果汇总。
         *
         * @param frozenTasks            冻结班保留事实任务列表
         * @param floorTasks             K 班保底任务列表
         * @param frozenPlanQtyByProcess 冻结班各物料计划量合计
         * @param frozenFinishQtyByShift 冻结班各班次各物料完成量合计
         */
        public SeedResult(List<T> frozenTasks,
                          List<T> floorTasks,
                          Map<String, BigDecimal> frozenPlanQtyByProcess,
                          Map<Integer, Map<String, BigDecimal>> frozenFinishQtyByShift) {
            this.frozenTasks = Collections.unmodifiableList(frozenTasks);
            this.floorTasks = Collections.unmodifiableList(floorTasks);
            this.frozenPlanQtyByProcess = Collections.unmodifiableMap(frozenPlanQtyByProcess);
            this.frozenFinishQtyByShift = Collections.unmodifiableMap(frozenFinishQtyByShift);
        }

        /**
         * 返回空注入结果。
         *
         * @param <T> 领域任务草稿类型
         * @return 空注入结果
         */
        public static <T extends ScheduleTaskDraftModel> SeedResult<T> empty() {
            return new SeedResult<>(Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyMap());
        }
    }
}
