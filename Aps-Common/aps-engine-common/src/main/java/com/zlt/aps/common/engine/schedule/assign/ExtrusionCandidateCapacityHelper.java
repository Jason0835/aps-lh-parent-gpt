package com.zlt.aps.common.engine.schedule.assign;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.zlt.aps.common.core.utils.MachineOpenShiftCodeUtil;
import com.zlt.aps.common.engine.schedule.ScheduleTaskLinkedList;
import com.zlt.aps.common.engine.schedule.ScheduleTaskNode;
import com.zlt.aps.common.engine.schedule.constraint.ScheduleConstraintCalculator;
import com.zlt.aps.common.engine.schedule.engine.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 胎面/胎侧候选机台准备、产能计算、链式评分、绑定换机与小胶种连续性协作器。
 *
 * <p>通过显式开关与回调保留 TM/TC 在产能适配分（⑤）、共享机台错班停机换机（⑦）及
 * 最大产能空值回退（⑪）上的真实业务差异。</p>
 */
public final class ExtrusionCandidateCapacityHelper {

    private static final BigDecimal MINUTES_PER_HOUR = new BigDecimal("60");

    private final ScheduleConstraintCalculator constraintCalculator = new ScheduleConstraintCalculator();

    /**
     * 按当前任务补齐候选机台运行态（口型板、胶料关系、生产速度、前序任务、切换时长及剩余产能）。
     *
     * @param task       当前任务
     * @param context    排程上下文
     * @param candidates 候选机台副本
     * @param config     领域参数配置
     * @param engine     公共机台分配引擎
     * @param <C>        上下文类型
     * @param <T>        任务类型
     * @param <M>        候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void prepareCandidatesForTask(
            T task,
            C context,
            List<M> candidates,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        this.prepareStaticCandidateFlags(task, context, candidates, engine);
        for (M candidate : candidates) {
            this.applyEffectivePredecessor(task, context, candidate, config);
            BigDecimal machineSpeed = this.resolveMachineSpeed(task, candidate, context, config);
            BigDecimal remainCapacity = this.resolveRemainCapacity(
                    task, context, candidate, machineSpeed, config, engine);
            candidate.setMachineSpeed(machineSpeed);
            candidate.setRemainCapacity(remainCapacity);
        }
    }

    /**
     * 仅按当前任务的静态工艺与定点约束填充候选机台匹配标记，不计算前序切换与剩余产能。
     *
     * @param task       当前任务
     * @param context    排程上下文
     * @param candidates 候选机台副本列表
     * @param engine     公共机台分配引擎
     * @param <C>        上下文类型
     * @param <T>        任务类型
     * @param <M>        候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void prepareStaticCandidateFlags(
            T task,
            C context,
            List<M> candidates,
            MachineAssignmentEngine<C, T, ?> engine) {
        boolean hasFixedAllowRule = this.hasConfiguredFixedAllowRule(task, candidates, engine);
        for (M candidate : candidates) {
            candidate.setMouthPlateMatched(this.isMouthPlateMatched(task, context, candidate, engine));
            candidate.setGlueMachineMatched(this.isGlueMachineMatched(task, context, candidate, engine));
            boolean fixedAllowMatched = engine.contains(candidate.getFixedAllowProcessCodes(), task.getProcessCode());
            candidate.setFixedMachineSelected(!hasFixedAllowRule || fixedAllowMatched);
            candidate.setFixedMachineMatched(fixedAllowMatched);
            candidate.setFixedMachineExcluded(
                    engine.contains(candidate.getFixedForbidProcessCodes(), task.getProcessCode()));
        }
    }

    /**
     * 判断当前物料是否在任意候选机台上配置了允许定点规则。
     *
     * @param task       当前任务
     * @param candidates 候选机台列表
     * @param engine     公共机台分配引擎
     * @param <M>        候选机台类型
     * @return 存在允许定点配置返回 true
     */
    <M extends ScheduleMachineCandidateModel> boolean hasConfiguredFixedAllowRule(
            ScheduleTaskDraftModel task,
            List<M> candidates,
            MachineAssignmentEngine<?, ?, ?> engine) {
        if (task == null || CollUtil.isEmpty(candidates) || engine == null) {
            return false;
        }
        return candidates.stream()
                .filter(Objects::nonNull)
                .anyMatch(candidate -> engine.contains(
                        candidate.getConfiguredFixedAllowProcessCodes(), task.getProcessCode()));
    }

    /**
     * 判断任务口型编码是否在上下文已配置口型限制集合中。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param engine  公共机台分配引擎
     * @return 命中口型限制配置返回 true
     */
    boolean isMouthPlateConfigured(ScheduleTaskDraftModel task,
                                   ScheduleContextModel<?, ?, ?, ?, ?> context,
                                   MachineAssignmentEngine<?, ?, ?> engine) {
        return task != null && context != null && engine != null
                && StrUtil.isNotBlank(task.getMouthPlateCode())
                && engine.contains(context.getConfiguredMouthPlateCodeSet(), task.getMouthPlateCode());
    }

    /**
     * 判断任务主胶料编码是否在上下文已配置胶料机台关系集合中。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @param engine  公共机台分配引擎
     * @return 命中胶料机台限制配置返回 true
     */
    boolean isGlueMachineConfigured(ScheduleTaskDraftModel task,
                                    ScheduleContextModel<?, ?, ?, ?, ?> context,
                                    MachineAssignmentEngine<?, ?, ?> engine) {
        return task != null && context != null && engine != null
                && StrUtil.isNotBlank(task.getGlueCode())
                && engine.contains(context.getConfiguredGlueCodeSet(), task.getGlueCode());
    }

    /**
     * 计算任务落入指定候选机台时的链式评分。
     *
     * @param task      当前任务
     * @param context   排程上下文
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @param <C>       上下文类型
     * @param <T>       任务类型
     * @param <M>       候选机台类型
     * @return 链式评分快照
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> ScheduleChainSortScoreModel calculateChainSortScore(
            T task,
            C context,
            M candidate,
            CandidateCapacityConfig config) {
        if (candidate == null || Boolean.FALSE.equals(candidate.getEnabled())) {
            return ScheduleChainSortScoreModel.ZERO;
        }
        String tailMainGlueCode = candidate.getTailMainGlueCode();
        String tailBaseGlueCode = candidate.getTailBaseGlueCode();
        String tailMouthPlateCode = candidate.getTailMouthPlateCode();
        BigDecimal remainCapacity = candidate.getRemainCapacity();
        BigDecimal remainCapWeight = this.resolveScoreWeight(context, config.getWeightRemainCapParam());
        BigDecimal mainGlueWeight = this.resolveScoreWeight(context, config.getWeightMainGlueParam());
        BigDecimal baseGlueWeight = this.resolveScoreWeight(context, config.getWeightBaseGlueParam());
        BigDecimal mouthPlateWeight = this.resolveScoreWeight(context, config.getWeightMouthPlateParam());
        BigDecimal switchCostWeight = this.resolveScoreWeight(context, config.getWeightSwitchCostParam());
        BigDecimal fixedWeight = this.resolveScoreWeight(context, config.getWeightFixedMachineParam());

        BigDecimal capacityScore = this.capacityFitScore(task, remainCapacity, remainCapWeight, config);
        boolean mainGlueMatched = this.isSameNonBlank(task.getGlueCode(), tailMainGlueCode);
        Set<String> taskBaseGlues = ExtrusionBaseGlueCodeUtils.parseCodeSet(task.getBaseGlueCode());
        Set<String> tailBaseGlues = ExtrusionBaseGlueCodeUtils.parseCodeSet(tailBaseGlueCode);
        int baseGlueMatchedCount = mainGlueMatched ? 0
                : ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(taskBaseGlues, tailBaseGlues);
        boolean mouthPlateMatched = this.isSameNonBlank(task.getMouthPlateCode(), tailMouthPlateCode);
        BigDecimal mainGlueScore = mainGlueMatched ? mainGlueWeight : BigDecimal.ZERO;
        BigDecimal baseGlueScore = mainGlueMatched ? BigDecimal.ZERO
                : this.calculateSimilarityScore(taskBaseGlues, tailBaseGlues, baseGlueWeight);
        BigDecimal mouthPlateScore = mouthPlateMatched ? mouthPlateWeight : BigDecimal.ZERO;
        BigDecimal switchCostScore = switchCostWeight.subtract(this.nvl(candidate.getSwitchCostHours()))
                .max(BigDecimal.ZERO);
        BigDecimal fixedScore = Boolean.TRUE.equals(candidate.getFixedMachineMatched())
                ? fixedWeight : BigDecimal.ZERO;
        return new ScheduleChainSortScoreModel(mainGlueMatched ? 1 : 0, baseGlueMatchedCount,
                mouthPlateMatched ? 1 : 0, capacityScore, mainGlueScore, baseGlueScore, mouthPlateScore,
                switchCostScore, fixedScore);
    }

    /**
     * 计算产能适配分：TM 与 TC 统一按“足额按计划占比、不足额按承接率”计分。
     *
     * @param task           当前任务
     * @param remainCapacity 剩余产能
     * @param weight         权重
     * @param config         领域参数配置
     * @return 产能适配分
     */
    public BigDecimal capacityFitScore(ScheduleTaskDraftModel task,
                                       BigDecimal remainCapacity,
                                       BigDecimal weight,
                                       CandidateCapacityConfig config) {
        BigDecimal planQty = this.nvl(task.getPlanQty());
        BigDecimal normalizedRemainCapacity = this.nvl(remainCapacity);
        if (normalizedRemainCapacity.compareTo(BigDecimal.ZERO) <= 0 || planQty.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratio = normalizedRemainCapacity.compareTo(planQty) >= 0
                ? planQty.divide(normalizedRemainCapacity, config.getCalcScale(), RoundingMode.HALF_UP)
                : normalizedRemainCapacity.divide(planQty, config.getCalcScale(), RoundingMode.HALF_UP);
        return weight.multiply(ratio).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 将最终生效前序写入候选机台属性及证据中。
     *
     * @param task      当前任务
     * @param context   排程上下文
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @param <C>       上下文类型
     * @param <T>       任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void applyEffectivePredecessor(
            T task,
            C context,
            ScheduleMachineCandidateModel candidate,
            CandidateCapacityConfig config) {
        if (task == null || context == null || candidate == null) {
            return;
        }
        ScheduleTaskPredecessorModel predecessor = this.resolveEffectivePredecessor(
                context, candidate.getMachineCode(), task.getShiftOrder(), config);
        if (predecessor == null) {
            return;
        }
        candidate.setTailMainGlueCode(predecessor.getGlueCode());
        candidate.setTailBaseGlueCode(predecessor.getBaseGlueCode());
        candidate.setTailMouthPlateCode(predecessor.getMouthPlateCode());
        candidate.getEvidence().put(config.getPredecessorProductKey(), predecessor.getProcessCode());
        candidate.getEvidence().put("predecessorGlueCode", predecessor.getGlueCode());
        candidate.getEvidence().put("predecessorBaseGlueCode", predecessor.getBaseGlueCode());
        candidate.getEvidence().put("predecessorMouthPlateCode", predecessor.getMouthPlateCode());
        candidate.getEvidence().put("predecessorShiftOrder", predecessor.getShiftOrder());
        candidate.getEvidence().put("predecessorSequence", predecessor.getSequence());
    }

    /**
     * 汇总当班各机台当前前序产品编码，写入上下文供前端查看。
     *
     * @param context    排程上下文
     * @param shiftOrder 班次顺序
     * @param config     领域参数配置
     * @param <C>        上下文类型
     * @param <T>        任务类型
     * @return 机台到前序产品编码的映射
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> Map<String, String> summarizeMachinePredecessors(
            C context,
            Integer shiftOrder,
            CandidateCapacityConfig config) {
        if (context == null || CollUtil.isEmpty(context.getMachineCandidateList())) {
            return Collections.emptyMap();
        }
        Map<String, String> summary = new LinkedHashMap<>();
        for (ScheduleMachineCandidateModel candidate : context.getMachineCandidateList()) {
            if (candidate == null || StrUtil.isBlank(candidate.getMachineCode())) {
                continue;
            }
            ScheduleTaskPredecessorModel predecessor = this.resolveEffectivePredecessor(
                    context, candidate.getMachineCode(), shiftOrder, config);
            if (predecessor != null && StrUtil.isNotBlank(predecessor.getProcessCode())) {
                summary.put(candidate.getMachineCode(), predecessor.getProcessCode());
            }
        }
        return summary;
    }

    /**
     * 校验候选机台在当前班次是否开放生产。
     *
     * @param task      当前任务
     * @param context   排程上下文
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @return 开放返回 true
     */
    public boolean isMachineShiftOpen(ScheduleTaskDraftModel task,
                                      ScheduleContextModel<?, ?, ?, ?, ?> context,
                                      ScheduleMachineCandidateModel candidate,
                                      CandidateCapacityConfig config) {
        if (task == null || context == null || candidate == null) {
            return false;
        }
        int shiftOrder = this.normalizeShiftOrder(task.getShiftOrder(), config.getMaxShiftOrder());
        ScheduleShiftTimeWindowModel shiftWindow = context.getShiftTimeWindowMap() == null
                ? null : context.getShiftTimeWindowMap().get(shiftOrder);
        String currentShiftCode = shiftWindow == null ? null : shiftWindow.getShiftCode();
        if (StrUtil.isBlank(currentShiftCode)) {
            return false;
        }
        return MachineOpenShiftCodeUtil.isMachineShiftOpen(candidate.getOpenShiftCodes(), currentShiftCode);
    }

    /**
     * 当任务未指定机台但排程当天该产品已绑定机台时，只允许复用原绑定机台；
     * 若原绑定机台在目标班次发生单机停机且允许换机，则回退全部通过候选。
     *
     * @param task                       当前任务
     * @param context                    排程上下文
     * @param candidates                 全量候选机台
     * @param passedCandidates           通过过滤与评分的候选机台
     * @param config                     领域参数配置
     * @param engine                     公共机台分配引擎
     * @param sharedShiftMismatchChecker 共享机台错班检查器
     * @param <C>                        上下文类型
     * @param <T>                        任务类型
     * @param <M>                        候选机台类型
     * @return 约束后的候选机台列表
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> List<M> restrictPassedCandidatesByProductBinding(
            T task,
            C context,
            List<M> candidates,
            List<M> passedCandidates,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine,
            BiPredicate<M, String> sharedShiftMismatchChecker) {
        if (task == null || context == null) {
            return passedCandidates == null ? Collections.emptyList() : passedCandidates;
        }
        List<M> safePassed = passedCandidates == null ? Collections.emptyList() : passedCandidates;
        List<M> allCandidates = candidates == null ? Collections.emptyList() : candidates;
        int shiftOrder = this.normalizeShiftOrder(task.getShiftOrder(), config.getMaxShiftOrder());
        String bindingMachineCode = context.resolveProductMachineBinding(task.getProcessCode(), shiftOrder);
        if (context.isTwoPhaseEnabled() && task.getSettlementMode() == ScheduleSettlementMode.POST_LOSS_CARRY) {
            List<M> strictMatched = safePassed.stream()
                    .filter(candidate -> Objects.equals(task.getSettlementMachineCode(), candidate.getMachineCode())
                            || context.hasShutdownMachineHandover(task.getProcessCode(), shiftOrder,
                            task.getSettlementMachineCode(), candidate.getMachineCode()))
                    .filter(candidate -> !context.getProductMachineBindingHistoryMap().containsKey(task.getProcessCode())
                            || Objects.equals(bindingMachineCode, candidate.getMachineCode()))
                    .collect(Collectors.toList());
            if (!strictMatched.isEmpty()) {
                return strictMatched;
            }
            String referenceMachine = StrUtil.isNotBlank(bindingMachineCode)
                    ? bindingMachineCode : task.getSettlementMachineCode();
            return this.fallbackOnBoundMachineShutdown(
                    task, context, referenceMachine, allCandidates, safePassed, config, engine,
                    sharedShiftMismatchChecker);
        }
        if (context.isTwoPhaseEnabled()
                && context.getProductMachineBindingHistoryMap().containsKey(task.getProcessCode())) {
            List<M> strictMatched = safePassed.stream()
                    .filter(candidate -> Objects.equals(bindingMachineCode, candidate.getMachineCode()))
                    .collect(Collectors.toList());
            if (!strictMatched.isEmpty()) {
                return strictMatched;
            }
            return this.fallbackOnBoundMachineShutdown(
                    task, context, bindingMachineCode, allCandidates, safePassed, config, engine,
                    sharedShiftMismatchChecker);
        }
        if (StrUtil.isBlank(bindingMachineCode)) {
            return safePassed;
        }
        M bindingCandidate = engine.findCandidateByMachineCode(allCandidates, bindingMachineCode);
        if (bindingCandidate == null) {
            return safePassed;
        }
        M passedBindingCandidate = engine.findCandidateByMachineCode(safePassed, bindingMachineCode);
        if (passedBindingCandidate != null) {
            return Collections.singletonList(passedBindingCandidate);
        }
        if ("NO_REMAIN_CAPACITY".equals(bindingCandidate.getFilterReasonCode())
                && !this.isFullShiftMaintenanceBlocked(task, context, bindingCandidate, config, engine)) {
            return Collections.emptyList();
        }
        return safePassed;
    }

    /**
     * 两阶段原绑定机台未通过严格匹配时，仅在其命中单机停机事实时放行其余已通过候选。
     *
     * @param task                       当前任务
     * @param context                    排程上下文
     * @param referenceMachine           参考绑定机台编码
     * @param allCandidates              全量候选
     * @param passedCandidates           已通过过滤与评分的候选
     * @param config                     领域参数配置
     * @param engine                     公共机台分配引擎
     * @param sharedShiftMismatchChecker 共享机台错班检查器
     * @param <C>                        上下文类型
     * @param <T>                        任务类型
     * @param <M>                        候选机台类型
     * @return 允许继续分配的候选列表
     */
    private <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> List<M> fallbackOnBoundMachineShutdown(
            T task,
            C context,
            String referenceMachine,
            List<M> allCandidates,
            List<M> passedCandidates,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine,
            BiPredicate<M, String> sharedShiftMismatchChecker) {
        M boundCandidate = engine.findCandidateByMachineCode(allCandidates, referenceMachine);
        String shutdownReason = this.resolveBoundMachineShutdownReason(
                task, context, referenceMachine, boundCandidate, config, engine, sharedShiftMismatchChecker);
        if (StrUtil.isNotBlank(shutdownReason)) {
            return passedCandidates;
        }
        return Collections.emptyList();
    }

    /**
     * 查找当前任务在目标班次已绑定的候选机台（不要求通过过滤）。
     *
     * @param task          当前任务
     * @param context       排程上下文
     * @param candidates    全量候选机台
     * @param config        领域参数配置
     * @param engine        公共机台分配引擎
     * @param <C>           上下文类型
     * @param <T>           任务类型
     * @param <M>           候选机台类型
     * @return 绑定候选机台；未绑定或不在候选列表时返回 null
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> M findProductBindingCandidate(
            T task,
            C context,
            List<M> candidates,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        if (task == null || context == null || CollUtil.isEmpty(candidates)) {
            return null;
        }
        int shiftOrder = this.normalizeShiftOrder(task.getShiftOrder(), config.getMaxShiftOrder());
        String bindingMachineCode = context.resolveProductMachineBinding(task.getProcessCode(), shiftOrder);
        if (StrUtil.isBlank(bindingMachineCode)) {
            return null;
        }
        return engine.findCandidateByMachineCode(candidates, bindingMachineCode);
    }

    /**
     * 判断绑定机台在目标班次是否命中允许同日换机的单机停机事实。
     *
     * @param task                       当前任务
     * @param context                    排程上下文
     * @param boundMachineCode           当前有效绑定机台编码
     * @param boundCandidate             原绑定机台候选
     * @param config                     领域参数配置
     * @param engine                     公共机台分配引擎
     * @param sharedShiftMismatchChecker 共享机台错班检查器
     * @param <C>                        上下文类型
     * @param <T>                        任务类型
     * @param <M>                        候选机台类型
     * @return 单机停机原因码；不允许换机时返回 null
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> String resolveBoundMachineShutdownReason(
            T task,
            C context,
            String boundMachineCode,
            M boundCandidate,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine,
            BiPredicate<M, String> sharedShiftMismatchChecker) {
        if (task == null || context == null || StrUtil.isBlank(boundMachineCode)) {
            return null;
        }
        int shiftOrder = this.normalizeShiftOrder(task.getShiftOrder(), config.getMaxShiftOrder());
        if (context.getWorkCalendarStoppedShiftOrderSet() != null
                && context.getWorkCalendarStoppedShiftOrderSet().contains(shiftOrder)) {
            return null;
        }
        if (context.hasOtherPositiveMaterialAssignmentInShift(
                task.getProcessCode(), shiftOrder, task.getBusinessKey())) {
            return null;
        }
        M candidate = boundCandidate != null
                ? boundCandidate
                : engine.findCandidateByMachineCode(context.getMachineCandidateList(), boundMachineCode);
        if (candidate == null || Boolean.FALSE.equals(candidate.getEnabled())
                || "MACHINE_DISABLED".equals(candidate.getFilterReasonCode())) {
            return "MACHINE_DISABLED";
        }
        if ("MACHINE_SHIFT_NOT_OPEN".equals(candidate.getFilterReasonCode())) {
            return "MACHINE_SHIFT_NOT_OPEN";
        }
        ScheduleShiftTimeWindowModel shiftWindow = context.getShiftTimeWindowMap() == null
                ? null : context.getShiftTimeWindowMap().get(shiftOrder);
        String currentShiftCode = shiftWindow == null ? null : shiftWindow.getShiftCode();
        if (StrUtil.isNotBlank(currentShiftCode)
                && !MachineOpenShiftCodeUtil.isMachineShiftOpen(candidate.getOpenShiftCodes(), currentShiftCode)) {
            return "MACHINE_SHIFT_NOT_OPEN";
        }
        if (config.isSupportsSharedMachineShiftNotMatch()
                && ("SHARED_MACHINE_SHIFT_NOT_MATCH".equals(candidate.getFilterReasonCode())
                || (sharedShiftMismatchChecker != null && sharedShiftMismatchChecker.test(candidate, currentShiftCode)))) {
            return "SHARED_MACHINE_SHIFT_NOT_MATCH";
        }
        if (this.isFullShiftMaintenanceBlocked(task, context, candidate, config, engine)) {
            return "MACHINE_PLAN_SHUTDOWN";
        }
        return null;
    }

    /**
     * 落产后登记产品机台绑定；若因原绑定机台当班停机而切换至新机台，同步登记停机换机凭证并记录过程日志。
     *
     * @param context                    排程上下文
     * @param task                       已落产任务
     * @param shiftOrder                 落产班次序号
     * @param selectedMachineCode        实际承接机台编码
     * @param productLabel               产品代码标签
     * @param config                     领域参数配置
     * @param engine                     公共机台分配引擎
     * @param sharedShiftMismatchChecker 共享机台错班检查器
     * @param <C>                        上下文类型
     * @param <T>                        任务类型
     * @param <M>                        候选机台类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> void recordProductMachineBindingOrHandover(
            C context,
            T task,
            Integer shiftOrder,
            String selectedMachineCode,
            String productLabel,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine,
            BiPredicate<M, String> sharedShiftMismatchChecker) {
        if (context == null || task == null || StrUtil.isBlank(task.getProcessCode())
                || StrUtil.isBlank(selectedMachineCode) || shiftOrder == null) {
            return;
        }
        String previousMachine = context.resolveCurrentDayProductMachineBinding(task.getProcessCode(), shiftOrder);
        if (StrUtil.isNotBlank(previousMachine) && !Objects.equals(previousMachine, selectedMachineCode)) {
            String shutdownReason = this.resolveBoundMachineShutdownReason(
                    task, context, previousMachine, null, config, engine, sharedShiftMismatchChecker);
            if (StrUtil.isNotBlank(shutdownReason)) {
                context.recordShutdownMachineHandover(task.getProcessCode(), shiftOrder,
                        previousMachine, selectedMachineCode, shutdownReason);
                context.appendDeferredShiftProcessLog(shiftOrder,
                        "同日停机换机接力：" + productLabel + "={0}，班次={1}，原绑定机台={2}，停机原因={3}，接力新机台={4}（后续班次沿用新机台）。",
                        task.getProcessCode(), shiftOrder, previousMachine, shutdownReason, selectedMachineCode);
                return;
            }
        }
        context.recordProductMachineBinding(task.getProcessCode(), shiftOrder, selectedMachineCode);
    }

    /**
     * 解析当前班次的有效最大班产（滚动重算起始班同样按满班最大产能参与计算，不按剩余时间折算）。
     *
     * @param task      当前任务
     * @param context   排程上下文
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @return 有效最大产能
     */
    public BigDecimal resolveEffectiveShiftMaxCapacity(ScheduleTaskDraftModel task,
                                                       ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                       ScheduleMachineCandidateModel candidate,
                                                       CandidateCapacityConfig config) {
        return this.resolveMachineMaxCapacity(candidate, config);
    }

    /**
     * 解析机台最大班产，保留 TM（空值回退 remainCapacity）与 TC（空值回退 0）的差异。
     *
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @return 最大班产
     */
    public BigDecimal resolveMachineMaxCapacity(ScheduleMachineCandidateModel candidate,
                                                CandidateCapacityConfig config) {
        if (candidate == null) {
            return BigDecimal.ZERO;
        }
        if (candidate.getMaxCapacity() == null) {
            return config.isFallbackRemainOnNullMaxCapacity()
                    ? this.nvl(candidate.getRemainCapacity()) : BigDecimal.ZERO;
        }
        return this.nvl(candidate.getMaxCapacity());
    }

    /**
     * 解析机台生产速度。
     *
     * @param task      当前任务
     * @param candidate 候选机台
     * @param context   排程上下文
     * @param config    领域参数配置
     * @return 生产速度
     */
    public BigDecimal resolveMachineSpeed(ScheduleTaskDraftModel task,
                                          ScheduleMachineCandidateModel candidate,
                                          ScheduleContextModel<?, ?, ?, ?, ?> context,
                                          CandidateCapacityConfig config) {
        BigDecimal speed = candidate.getProcessSpeedMap().get(task.getProcessCode());
        if (speed != null && speed.compareTo(BigDecimal.ZERO) > 0) {
            return ScheduleSpeedUnits.withProof(task, speed,
                    candidate.getProcessSpeedRawMap().get(task.getProcessCode()), "PROCESS");
        }
        if (candidate.getMachineSpeed() != null && candidate.getMachineSpeed().compareTo(BigDecimal.ZERO) > 0) {
            return ScheduleSpeedUnits.withProof(task, candidate.getMachineSpeed(),
                    candidate.getMachineSpeedRawValue(), "MACHINE");
        }
        BigDecimal maxCapacity = this.resolveMachineMaxCapacity(candidate, config);
        BigDecimal shiftHours = this.nvl(context.getShiftHoursMap().get(task.getShiftOrder()));
        if (maxCapacity.compareTo(BigDecimal.ZERO) > 0 && shiftHours.compareTo(BigDecimal.ZERO) > 0) {
            return ScheduleSpeedUnits.withProof(task,
                    maxCapacity.divide(shiftHours, config.getCalcScale(), RoundingMode.HALF_UP),
                    null, "CAPACITY_SHIFT_HOURS");
        }
        return ScheduleSpeedUnits.withProof(task, BigDecimal.ZERO, null, "UNAVAILABLE");
    }

    /**
     * 计算合并到既有同产品任务时的剩余产能，合并数量不会新增切换损失。
     *
     * @param task         待合并任务
     * @param context      排程上下文
     * @param candidate    候选机台
     * @param machineSpeed 生产速度
     * @param config       领域参数配置
     * @param engine       公共机台分配引擎
     * @param <C>          上下文类型
     * @param <T>          任务类型
     * @param <M>          候选机台类型
     * @return 剩余产能
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> BigDecimal resolveRemainCapacityWithoutNewSwitch(
            T task,
            C context,
            M candidate,
            BigDecimal machineSpeed,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        BigDecimal maxCapacity = this.resolveEffectiveShiftMaxCapacity(task, context, candidate, config);
        BigDecimal maintenanceDeduct = this.resolveMaintenanceHours(task, candidate, config, engine)
                .multiply(this.nvl(machineSpeed));
        BigDecimal assignedPlanQty = this.resolveAssignedPlanQty(
                context, candidate.getMachineCode(), task.getShiftOrder());
        BigDecimal existingSwitchDeduct = this.resolveExistingSwitchDeduct(
                context, candidate.getMachineCode(), task.getShiftOrder());
        candidate.setSwitchCostHours(BigDecimal.ZERO);
        task.setPreviousSpecSwitchHours(BigDecimal.ZERO);
        task.setPreviousGlueSwitchHours(BigDecimal.ZERO);
        task.setPreviousGlueSwitchCapacityDeduct(BigDecimal.ZERO);
        this.recordCapacityEvidence(candidate, maxCapacity, maintenanceDeduct, assignedPlanQty,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                this.resolveExistingSwitchHours(context, candidate.getMachineCode(), task.getShiftOrder()),
                existingSwitchDeduct, BigDecimal.ZERO);
        return this.constraintCalculator.calculateRemainCapacity(maxCapacity, maintenanceDeduct, assignedPlanQty,
                existingSwitchDeduct, BigDecimal.ZERO);
    }

    /**
     * 计算顺延任务前插后的剩余产能，按前插后的完整链顺序重新折算切换损失。
     *
     * @param task         待前插任务
     * @param context      排程上下文
     * @param candidate    候选机台
     * @param machineSpeed 生产速度
     * @param config       领域参数配置
     * @param engine       公共机台分配引擎
     * @param <C>          上下文类型
     * @param <T>          任务类型
     * @param <M>          候选机台类型
     * @return 剩余产能
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> BigDecimal resolvePrependRemainCapacity(
            T task,
            C context,
            M candidate,
            BigDecimal machineSpeed,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        BigDecimal maxCapacity = this.resolveMachineMaxCapacity(candidate, config);
        BigDecimal maintenanceDeduct = this.resolveMaintenanceHours(task, candidate, config, engine)
                .multiply(this.nvl(machineSpeed));
        BigDecimal assignedPlanQty = this.resolveAssignedPlanQty(
                context, candidate.getMachineCode(), task.getShiftOrder());
        List<T> orderedTaskList = new ArrayList<>();
        orderedTaskList.add(task);
        ScheduleTaskLinkedList<T> chain = context.getTaskChain(candidate.getMachineCode(), task.getShiftOrder());
        if (chain != null && CollUtil.isNotEmpty(chain.toList())) {
            orderedTaskList.addAll(chain.toList().stream()
                    .map(ScheduleTaskNode::getTask)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList()));
        }
        ScheduleTaskPredecessorModel predecessor = this.resolvePreviousShiftPredecessor(
                context, candidate.getMachineCode(), task.getShiftOrder(), config);
        BigDecimal totalSwitchHours = BigDecimal.ZERO;
        BigDecimal totalSwitchDeduct = BigDecimal.ZERO;
        for (T currentTask : orderedTaskList) {
            BigDecimal currentSpeed = currentTask == task
                    ? this.nvl(machineSpeed) : this.nvl(currentTask.getMachineSpeed());
            if (this.nvl(currentTask.getPlanQty()).compareTo(BigDecimal.ZERO) <= 0
                    || currentSpeed.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal specSwitchHours = predecessor != null
                    && !Objects.equals(predecessor.getProcessCode(), currentTask.getProcessCode())
                    ? this.resolveSwitchParamHours(context, config.getSpecChangeMinutesParam())
                    : BigDecimal.ZERO;
            BigDecimal glueSwitchCapacityDeduct = predecessor != null
                    && engine.isGlueSwitch(predecessor.getGlueCode(), currentTask.getGlueCode())
                    ? this.resolveGlueSwitchCapacityDeduct(context, config.getGlueChangeCapacityParam())
                    : BigDecimal.ZERO;
            BigDecimal glueSwitchHours = this.convertCapacityDeductToHours(
                    glueSwitchCapacityDeduct, currentSpeed, config.getCalcScale());
            if (currentTask == task) {
                task.setPreviousSpecSwitchHours(specSwitchHours);
                task.setPreviousGlueSwitchHours(glueSwitchHours);
                task.setPreviousGlueSwitchCapacityDeduct(glueSwitchCapacityDeduct);
            }
            totalSwitchHours = totalSwitchHours.add(specSwitchHours).add(glueSwitchHours);
            totalSwitchDeduct = totalSwitchDeduct.add(specSwitchHours.multiply(currentSpeed))
                    .add(glueSwitchCapacityDeduct);
            predecessor = this.buildPredecessorFromTask(
                    candidate.getMachineCode(), currentTask.getShiftOrder(), currentTask);
        }
        candidate.setSwitchCostHours(totalSwitchHours);
        this.recordCapacityEvidence(candidate, maxCapacity, maintenanceDeduct, assignedPlanQty,
                this.nvl(task.getPreviousSpecSwitchHours()),
                this.nvl(task.getPreviousGlueSwitchHours()),
                this.nvl(task.getPreviousGlueSwitchCapacityDeduct()),
                totalSwitchHours, BigDecimal.ZERO, totalSwitchDeduct);
        return this.constraintCalculator.calculateRemainCapacity(maxCapacity, maintenanceDeduct, assignedPlanQty,
                BigDecimal.ZERO, totalSwitchDeduct);
    }

    /**
     * 计算机台当前剩余产能，并写入结构化扣减证据。
     *
     * @param task         当前任务
     * @param context      排程上下文
     * @param candidate    候选机台
     * @param machineSpeed 生产速度
     * @param config       领域参数配置
     * @param engine       公共机台分配引擎
     * @param <C>          上下文类型
     * @param <T>          任务类型
     * @param <M>          候选机台类型
     * @return 剩余产能
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> BigDecimal resolveRemainCapacity(
            T task,
            C context,
            M candidate,
            BigDecimal machineSpeed,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        BigDecimal maxCapacity = this.resolveEffectiveShiftMaxCapacity(task, context, candidate, config);
        BigDecimal maintenanceDeduct = this.resolveMaintenanceHours(task, candidate, config, engine)
                .multiply(this.nvl(machineSpeed));
        BigDecimal assignedPlanQty = this.resolveAssignedPlanQty(
                context, candidate.getMachineCode(), task.getShiftOrder());
        BigDecimal switchHours = this.resolveCurrentSwitchHours(task, context, candidate, config, engine);
        BigDecimal existingSwitchHours = this.resolveExistingSwitchHours(
                context, candidate.getMachineCode(), task.getShiftOrder());
        BigDecimal existingSwitchDeduct = this.resolveExistingSwitchDeduct(
                context, candidate.getMachineCode(), task.getShiftOrder());
        BigDecimal specSwitchDeduct = this.nvl(task.getPreviousSpecSwitchHours()).multiply(this.nvl(machineSpeed));
        BigDecimal glueSwitchDeduct = this.nvl(task.getPreviousGlueSwitchCapacityDeduct());
        BigDecimal switchDeduct = specSwitchDeduct.add(glueSwitchDeduct);
        candidate.setSwitchCostHours(switchHours);
        this.recordCapacityEvidence(candidate, maxCapacity, maintenanceDeduct, assignedPlanQty,
                this.nvl(task.getPreviousSpecSwitchHours()),
                this.nvl(task.getPreviousGlueSwitchHours()),
                glueSwitchDeduct,
                existingSwitchHours, existingSwitchDeduct, switchDeduct);
        return this.constraintCalculator.calculateRemainCapacity(maxCapacity, maintenanceDeduct, assignedPlanQty,
                existingSwitchDeduct, switchDeduct);
    }

    /**
     * 解析机台在任务当前班次的检修时长。
     *
     * @param task      当前任务
     * @param candidate 候选机台
     * @param config    领域参数配置
     * @param engine    公共机台分配引擎
     * @param <T>       任务类型
     * @param <M>       候选机台类型
     * @return 检修时长（小时）
     */
    public <T extends ScheduleTaskDraftModel, M extends ScheduleMachineCandidateModel> BigDecimal resolveMaintenanceHours(
            T task,
            M candidate,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<?, T, ?> engine) {
        return engine.resolveMaintenanceHours(task, candidate, config.getMaxShiftOrder());
    }

    /**
     * 汇总目标机台班次内已排任务计划量。
     *
     * @param context     排程上下文
     * @param machineCode 机台编码
     * @param shiftOrder  班次顺序
     * @param <T>         任务类型
     * @return 已排计划量
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal resolveAssignedPlanQty(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder) {
        ScheduleTaskLinkedList<T> chain = context.getTaskChain(machineCode, shiftOrder);
        if (chain == null || CollUtil.isEmpty(chain.toList())) {
            return BigDecimal.ZERO;
        }
        BigDecimal total = BigDecimal.ZERO;
        for (ScheduleTaskNode<T> node : chain.toList()) {
            if (node.getTask() != null && node.getTask().getPlanQty() != null) {
                total = total.add(node.getTask().getPlanQty());
            }
        }
        return total;
    }

    /**
     * 汇总目标机台班次内已发生切换的折算产能。
     *
     * @param context     排程上下文
     * @param machineCode 机台编码
     * @param shiftOrder  班次顺序
     * @param <T>         任务类型
     * @return 已发生切换折算量
     */
    public <T extends ScheduleTaskDraftModel> BigDecimal resolveExistingSwitchDeduct(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder) {
        return this.sumPositiveChainTaskMetrics(context, machineCode, shiftOrder,
                nodeTask -> this.nvl(nodeTask.getPreviousSpecSwitchHours())
                        .multiply(this.nvl(nodeTask.getMachineSpeed()))
                        .add(this.nvl(nodeTask.getPreviousGlueSwitchCapacityDeduct())));
    }

    /**
     * 按小胶种连续性偏好排序候选机台，同分或同类机台内优先复用已绑定机台。
     *
     * @param task             当前任务
     * @param context          排程上下文
     * @param passedCandidates 通过过滤并已评分的候选机台
     * @param <M>              候选机台类型
     * @return 排序后的候选机台
     */
    public <M extends ScheduleMachineCandidateModel> List<M> sortCandidatesForSmallGlue(
            ScheduleTaskDraftModel task,
            ScheduleContextModel<?, ?, ?, ?, ?> context,
            List<M> passedCandidates) {
        String boundMachineCode = this.resolveSmallGlueBoundMachine(task, context);
        if (StrUtil.isBlank(boundMachineCode) || CollUtil.isEmpty(passedCandidates)) {
            return passedCandidates;
        }
        boolean hasBoundCandidate = passedCandidates.stream()
                .anyMatch(candidate -> boundMachineCode.equals(candidate.getMachineCode()));
        if (!hasBoundCandidate) {
            return passedCandidates;
        }
        List<M> sortedCandidates = new ArrayList<>(passedCandidates);
        sortedCandidates.sort(Comparator.comparingInt(
                candidate -> boundMachineCode.equals(candidate.getMachineCode()) ? 0 : 1));
        return sortedCandidates;
    }

    /**
     * 解析小胶种任务已绑定的连续生产机台。
     *
     * @param task    当前任务
     * @param context 排程上下文
     * @return 绑定机台编码；未绑定时返回 null
     */
    public String resolveSmallGlueBoundMachine(ScheduleTaskDraftModel task,
                                               ScheduleContextModel<?, ?, ?, ?, ?> context) {
        if (!this.isSmallGlueTask(task) || context == null || context.getSmallGlueMachineMap() == null) {
            return null;
        }
        return context.getSmallGlueMachineMap().get(task.getGlueCode());
    }

    /**
     * 落产后绑定或切换小胶种连续生产机台，并记录连续生产轨迹。
     *
     * @param context             排程上下文
     * @param task                已落产任务
     * @param selectedMachineCode 本次选中机台编码
     * @param originalBoundCode   原绑定机台编码
     * @param candidates          候选机台列表
     * @param smallGlueParamCode  小胶种参数编码
     * @param traceSupplier       轨迹工厂
     * @param <R>                 轨迹类型
     */
    public <R extends ScheduleRuleTrace> void bindSmallGlueMachine(
            ScheduleContextModel<?, ?, R, ?, ?> context,
            ScheduleTaskDraftModel task,
            String selectedMachineCode,
            String originalBoundCode,
            List<? extends ScheduleMachineCandidateModel> candidates,
            String smallGlueParamCode,
            Supplier<R> traceSupplier) {
        if (!this.isSmallGlueTask(task) || context == null || StrUtil.isBlank(selectedMachineCode)) {
            return;
        }
        String glueCode = task.getGlueCode().trim();
        boolean switched = StrUtil.isNotBlank(originalBoundCode)
                && !Objects.equals(originalBoundCode, selectedMachineCode);
        String switchReason = switched ? this.resolveSmallGlueSwitchReason(originalBoundCode, candidates) : null;
        context.getSmallGlueMachineMap().put(glueCode, selectedMachineCode);
        ExtrusionAssignTraceSupport.addSmallGlueContinuousTrace(context, task, smallGlueParamCode,
                originalBoundCode, selectedMachineCode, switched, switchReason, traceSupplier);
    }

    /**
     * 将新任务追加到指定机台链尾并维护前序字段。
     *
     * @param task              待挂链任务
     * @param selectedCandidate 选中机台候选
     * @param context           排程上下文
     * @param chainService      任务链服务
     * @param config            领域参数配置
     * @param <C>               上下文类型
     * @param <T>               任务类型
     */
    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> void appendTaskNodeToChain(
            T task,
            ScheduleMachineCandidateModel selectedCandidate,
            C context,
            ExtrusionChainPort<C, T> chainService,
            CandidateCapacityConfig config) {
        this.applyEffectivePredecessor(task, context, selectedCandidate, config);
        chainService.appendAutoTask(task, selectedCandidate, context);
    }

    public <C extends ScheduleContextModel<T, ?, ?, ?, ?>, T extends ScheduleTaskDraftModel> boolean isFullShiftMaintenanceBlocked(
            T task,
            C context,
            ScheduleMachineCandidateModel candidate,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        if (task == null || context == null || candidate == null
                || candidate.getMaintenanceHoursByShift() == null
                || context.getShiftHoursMap() == null) {
            return false;
        }
        int shiftOrder = this.normalizeShiftOrder(task.getShiftOrder(), config.getMaxShiftOrder());
        BigDecimal maintenanceHours = candidate.getMaintenanceHoursByShift().get(shiftOrder);
        BigDecimal fullShiftHours = this.nvl(context.getShiftHoursMap().get(shiftOrder));
        return maintenanceHours != null
                && fullShiftHours.compareTo(BigDecimal.ZERO) > 0
                && maintenanceHours.compareTo(fullShiftHours) >= 0;
    }

    private <C extends ScheduleContextModel<T, ?, ?, ?, M>, T extends ScheduleTaskDraftModel,
            M extends ScheduleMachineCandidateModel> BigDecimal resolveCurrentSwitchHours(
            T task,
            C context,
            M candidate,
            CandidateCapacityConfig config,
            MachineAssignmentEngine<C, T, ?> engine) {
        ScheduleTaskPredecessorModel predecessor = this.resolveEffectivePredecessor(
                context, candidate.getMachineCode(), task.getShiftOrder(), config);
        BigDecimal specSwitchHours = BigDecimal.ZERO;
        BigDecimal glueSwitchHours = BigDecimal.ZERO;
        task.setPreviousGlueSwitchCapacityDeduct(BigDecimal.ZERO);
        if (predecessor != null) {
            if (!Objects.equals(predecessor.getProcessCode(), task.getProcessCode())) {
                specSwitchHours = this.resolveSwitchParamHours(context, config.getSpecChangeMinutesParam());
            }
            if (engine.isGlueSwitch(predecessor.getGlueCode(), task.getGlueCode())) {
                BigDecimal glueSwitchCapacityDeduct = this.resolveGlueSwitchCapacityDeduct(
                        context, config.getGlueChangeCapacityParam());
                task.setPreviousGlueSwitchCapacityDeduct(glueSwitchCapacityDeduct);
                glueSwitchHours = this.convertCapacityDeductToHours(glueSwitchCapacityDeduct,
                        this.resolveMachineSpeed(task, candidate, context, config), config.getCalcScale());
            }
        }
        task.setPreviousSpecSwitchHours(specSwitchHours);
        task.setPreviousGlueSwitchHours(glueSwitchHours);
        return specSwitchHours.add(glueSwitchHours);
    }

    private <T extends ScheduleTaskDraftModel> ScheduleTaskPredecessorModel resolveEffectivePredecessor(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder,
            CandidateCapacityConfig config) {
        int normalizedShiftOrder = this.normalizeShiftOrder(shiftOrder, config.getMaxShiftOrder());
        T currentShiftTail = this.findChainTailTask(context, machineCode, normalizedShiftOrder);
        if (currentShiftTail != null) {
            return this.buildPredecessorFromTask(machineCode, normalizedShiftOrder, currentShiftTail);
        }
        return this.resolvePreviousShiftPredecessor(context, machineCode, normalizedShiftOrder, config);
    }

    /**
     * 获取当前班次之前最近的有效链尾前驱（回退前日机台初始前驱）。
     *
     * <p>注意：该方法仅回溯本班之前的历史链尾，供班内顺序优化定位跨班衔接锚点，不可与包含本班链尾的
     * {@link #resolveEffectivePredecessor} 混用。</p>
     *
     * @param context     排程上下文
     * @param machineCode 机台编码
     * @param shiftOrder  当前班次
     * @param config      领域参数配置
     * @param <T>         任务草稿类型
     * @return 上一班有效链尾前驱；无时返回 null
     */
    public <T extends ScheduleTaskDraftModel> ScheduleTaskPredecessorModel resolvePreviousShiftPredecessor(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder,
            CandidateCapacityConfig config) {
        int normalizedShiftOrder = this.normalizeShiftOrder(shiftOrder, config.getMaxShiftOrder());
        for (int previousShiftOrder = normalizedShiftOrder - 1; previousShiftOrder >= 1; previousShiftOrder--) {
            T previousTail = this.findChainTailTask(context, machineCode, previousShiftOrder);
            if (previousTail != null) {
                return this.buildPredecessorFromTask(machineCode, previousShiftOrder, previousTail);
            }
        }
        return context.getMachinePredecessorMap().get(machineCode);
    }

    private <T extends ScheduleTaskDraftModel> T findChainTailTask(ScheduleContextModel<T, ?, ?, ?, ?> context,
                                                                   String machineCode,
                                                                   Integer shiftOrder) {
        ScheduleTaskLinkedList<T> chain = context.getTaskChain(machineCode, shiftOrder);
        if (chain == null || CollUtil.isEmpty(chain.toList())) {
            return null;
        }
        List<ScheduleTaskNode<T>> nodes = chain.toList();
        for (int nodeIndex = nodes.size() - 1; nodeIndex >= 0; nodeIndex--) {
            T task = nodes.get(nodeIndex).getTask();
            if (task != null && this.nvl(task.getPlanQty()).compareTo(BigDecimal.ZERO) > 0) {
                return task;
            }
        }
        return null;
    }

    private ScheduleTaskPredecessorModel buildPredecessorFromTask(String machineCode,
                                                                  Integer shiftOrder,
                                                                  ScheduleTaskDraftModel task) {
        ScheduleTaskPredecessorModel model = new ScheduleTaskPredecessorModel();
        model.setMachineCode(machineCode);
        model.setShiftOrder(shiftOrder);
        model.setProcessCode(task.getProcessCode());
        model.setGlueCode(task.getGlueCode());
        model.setBaseGlueCode(task.getBaseGlueCode());
        model.setMouthPlateCode(task.getMouthPlateCode());
        return model;
    }

    private String getParamValue(ScheduleContextModel<?, ?, ?, ?, ?> context, String paramCode) {
        if (context == null || context.getParamMap() == null || StrUtil.isBlank(paramCode)) {
            return null;
        }
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        return paramValue == null ? null : paramValue.getEffectiveValue();
    }

    private BigDecimal resolveScoreWeight(ScheduleContextModel<?, ?, ?, ?, ?> context, String paramCode) {
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        return new BigDecimal(paramValue.getEffectiveValue().trim());
    }

    private BigDecimal resolveGlueSwitchCapacityDeduct(ScheduleContextModel<?, ?, ?, ?, ?> context,
                                                       String paramCode) {
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        return new BigDecimal(paramValue.getEffectiveValue().trim()).max(BigDecimal.ZERO);
    }

    private BigDecimal convertCapacityDeductToHours(BigDecimal capacityDeduct,
                                                    BigDecimal machineSpeed,
                                                    int calcScale) {
        if (this.nvl(capacityDeduct).compareTo(BigDecimal.ZERO) <= 0
                || this.nvl(machineSpeed).compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        return capacityDeduct.divide(machineSpeed, calcScale, RoundingMode.HALF_UP);
    }

    private <T extends ScheduleTaskDraftModel> BigDecimal resolveExistingSwitchHours(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder) {
        return this.sumPositiveChainTaskMetrics(context, machineCode, shiftOrder,
                nodeTask -> this.nvl(nodeTask.getPreviousSpecSwitchHours())
                        .add(this.nvl(nodeTask.getPreviousGlueSwitchHours())));
    }

    private <T extends ScheduleTaskDraftModel> BigDecimal sumPositiveChainTaskMetrics(
            ScheduleContextModel<T, ?, ?, ?, ?> context,
            String machineCode,
            Integer shiftOrder,
            Function<T, BigDecimal> metricExtractor) {
        ScheduleTaskLinkedList<T> chain = context.getTaskChain(machineCode, shiftOrder);
        if (chain == null || CollUtil.isEmpty(chain.toList())) {
            return BigDecimal.ZERO;
        }
        return chain.toList().stream()
                .map(ScheduleTaskNode::getTask)
                .filter(Objects::nonNull)
                .map(metricExtractor)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void recordCapacityEvidence(ScheduleMachineCandidateModel candidate,
                                        BigDecimal maxCapacity,
                                        BigDecimal maintenanceDeduct,
                                        BigDecimal assignedPlanQty,
                                        BigDecimal specSwitchHours,
                                        BigDecimal glueSwitchHours,
                                        BigDecimal glueSwitchCapacityDeduct,
                                        BigDecimal accumulatedSwitchHours,
                                        BigDecimal existingSwitchCapacityDeduct,
                                        BigDecimal currentSwitchCapacityDeduct) {
        candidate.getEvidence().put("maxCapacity", this.nvl(maxCapacity));
        candidate.getEvidence().put("maintenanceCapacityDeduct", maintenanceDeduct);
        candidate.getEvidence().put("assignedPlanQty", assignedPlanQty);
        candidate.getEvidence().put("specSwitchHours", specSwitchHours);
        candidate.getEvidence().put("glueSwitchHours", glueSwitchHours);
        candidate.getEvidence().put("glueSwitchCapacityDeduct", glueSwitchCapacityDeduct);
        candidate.getEvidence().put("accumulatedSwitchHours", accumulatedSwitchHours);
        candidate.getEvidence().put("existingSwitchCapacityDeduct", existingSwitchCapacityDeduct);
        candidate.getEvidence().put("currentSwitchCapacityDeduct", currentSwitchCapacityDeduct);
    }

    private BigDecimal resolveSwitchParamHours(ScheduleContextModel<?, ?, ?, ?, ?> context, String paramCode) {
        ScheduleParamValueModel paramValue = context.getParamMap().get(paramCode);
        return new BigDecimal(paramValue.getEffectiveValue().trim())
                .divide(MINUTES_PER_HOUR, 6, RoundingMode.HALF_UP)
                .max(BigDecimal.ZERO);
    }

    private boolean isMouthPlateMatched(ScheduleTaskDraftModel task,
                                        ScheduleContextModel<?, ?, ?, ?, ?> context,
                                        ScheduleMachineCandidateModel candidate,
                                        MachineAssignmentEngine<?, ?, ?> engine) {
        if (StrUtil.isBlank(task.getMouthPlateCode())) {
            return true;
        }
        if (!engine.contains(context.getConfiguredMouthPlateCodeSet(), task.getMouthPlateCode())) {
            return true;
        }
        return engine.contains(candidate.getMouthPlateCodes(), task.getMouthPlateCode());
    }

    private boolean isGlueMachineMatched(ScheduleTaskDraftModel task,
                                         ScheduleContextModel<?, ?, ?, ?, ?> context,
                                         ScheduleMachineCandidateModel candidate,
                                         MachineAssignmentEngine<?, ?, ?> engine) {
        if (StrUtil.isBlank(task.getGlueCode())) {
            return true;
        }
        if (!engine.contains(context.getConfiguredGlueCodeSet(), task.getGlueCode())) {
            return true;
        }
        return engine.contains(candidate.getConfiguredGlueCodes(), task.getGlueCode());
    }

    public boolean isSmallGlueTask(ScheduleTaskDraftModel task) {
        return task != null && Boolean.TRUE.equals(task.getSmallGlueFlag()) && StrUtil.isNotBlank(task.getGlueCode());
    }

    public String resolveSmallGlueSwitchReason(String boundMachineCode,
                                                List<? extends ScheduleMachineCandidateModel> candidates) {
        if (CollUtil.isEmpty(candidates)) {
            return "BOUND_MACHINE_UNAVAILABLE";
        }
        ScheduleMachineCandidateModel boundCandidate = candidates.stream()
                .filter(candidate -> boundMachineCode.equals(candidate.getMachineCode()))
                .findFirst().orElse(null);
        if (boundCandidate == null) {
            return "BOUND_MACHINE_NOT_IN_CANDIDATES";
        }
        if (Boolean.TRUE.equals(boundCandidate.isFiltered())) {
            return StrUtil.blankToDefault(boundCandidate.getFilterReasonCode(), "BOUND_MACHINE_FILTERED");
        }
        return "BOUND_MACHINE_LOWER_PRIORITY_OR_CAPACITY";
    }

    private boolean isSameNonBlank(String left, String right) {
        return StrUtil.isNotBlank(left) && StrUtil.isNotBlank(right)
                && Objects.equals(left.trim(), right.trim());
    }

    private BigDecimal calculateSimilarityScore(Set<String> first, Set<String> second, BigDecimal weight) {
        if (first.isEmpty() || second.isEmpty()) {
            return BigDecimal.ZERO;
        }
        int intersection = ExtrusionBaseGlueCodeUtils.calculateIntersectionCount(first, second);
        if (intersection <= 0) {
            return BigDecimal.ZERO;
        }
        int union = first.size() + second.size() - intersection;
        return weight.multiply(BigDecimal.valueOf(intersection))
                .divide(BigDecimal.valueOf(union), 2, RoundingMode.HALF_UP);
    }

    private Integer normalizeShiftOrder(Integer shiftOrder, int maxShiftOrder) {
        if (shiftOrder == null || shiftOrder < 1) {
            return 1;
        }
        return Math.min(shiftOrder, maxShiftOrder);
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    /**
     * 候选机台产能与评分配置快照。
     */
    public static final class CandidateCapacityConfig {

        private final int maxShiftOrder;
        private final int calcScale;
        private final boolean zeroCapacityFitOnOverflow;
        private final boolean supportsSharedMachineShiftNotMatch;
        private final boolean fallbackRemainOnNullMaxCapacity;
        private final String predecessorProductKey;
        private final String specChangeMinutesParam;
        private final String glueChangeCapacityParam;
        private final String weightRemainCapParam;
        private final String weightMainGlueParam;
        private final String weightBaseGlueParam;
        private final String weightMouthPlateParam;
        private final String weightSwitchCostParam;
        private final String weightFixedMachineParam;

        /**
         * 构造候选机台产能与评分配置快照。
         */
        public CandidateCapacityConfig(int maxShiftOrder,
                                       int calcScale,
                                       boolean zeroCapacityFitOnOverflow,
                                       boolean supportsSharedMachineShiftNotMatch,
                                       boolean fallbackRemainOnNullMaxCapacity,
                                       String predecessorProductKey,
                                       String specChangeMinutesParam,
                                       String glueChangeCapacityParam,
                                       String weightRemainCapParam,
                                       String weightMainGlueParam,
                                       String weightBaseGlueParam,
                                       String weightMouthPlateParam,
                                       String weightSwitchCostParam,
                                       String weightFixedMachineParam) {
            this.maxShiftOrder = maxShiftOrder;
            this.calcScale = calcScale;
            this.zeroCapacityFitOnOverflow = zeroCapacityFitOnOverflow;
            this.supportsSharedMachineShiftNotMatch = supportsSharedMachineShiftNotMatch;
            this.fallbackRemainOnNullMaxCapacity = fallbackRemainOnNullMaxCapacity;
            this.predecessorProductKey = predecessorProductKey;
            this.specChangeMinutesParam = specChangeMinutesParam;
            this.glueChangeCapacityParam = glueChangeCapacityParam;
            this.weightRemainCapParam = weightRemainCapParam;
            this.weightMainGlueParam = weightMainGlueParam;
            this.weightBaseGlueParam = weightBaseGlueParam;
            this.weightMouthPlateParam = weightMouthPlateParam;
            this.weightSwitchCostParam = weightSwitchCostParam;
            this.weightFixedMachineParam = weightFixedMachineParam;
        }

        public int getMaxShiftOrder() {
            return this.maxShiftOrder;
        }

        public int getCalcScale() {
            return this.calcScale;
        }

        public boolean isZeroCapacityFitOnOverflow() {
            return this.zeroCapacityFitOnOverflow;
        }

        public boolean isSupportsSharedMachineShiftNotMatch() {
            return this.supportsSharedMachineShiftNotMatch;
        }

        public boolean isFallbackRemainOnNullMaxCapacity() {
            return this.fallbackRemainOnNullMaxCapacity;
        }

        public String getPredecessorProductKey() {
            return this.predecessorProductKey;
        }

        public String getSpecChangeMinutesParam() {
            return this.specChangeMinutesParam;
        }

        public String getGlueChangeCapacityParam() {
            return this.glueChangeCapacityParam;
        }

        public String getWeightRemainCapParam() {
            return this.weightRemainCapParam;
        }

        public String getWeightMainGlueParam() {
            return this.weightMainGlueParam;
        }

        public String getWeightBaseGlueParam() {
            return this.weightBaseGlueParam;
        }

        public String getWeightMouthPlateParam() {
            return this.weightMouthPlateParam;
        }

        public String getWeightSwitchCostParam() {
            return this.weightSwitchCostParam;
        }

        public String getWeightFixedMachineParam() {
            return this.weightFixedMachineParam;
        }
    }
}
