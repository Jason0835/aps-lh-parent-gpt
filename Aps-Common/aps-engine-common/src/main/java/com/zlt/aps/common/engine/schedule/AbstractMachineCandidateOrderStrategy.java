package com.zlt.aps.common.engine.schedule;

import com.zlt.aps.common.engine.schedule.assign.ExtrusionShiftChainSequenceOptimizer;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 公共候选机台排序算法模板。
 *
 * <p>模板统一处理候选列表复制、足额承接优先、默认评分降序、机台编码升序以及首选机台置顶。
 * 领域统一复用足额承接优先模板（{@link #sortByFullCapacityThenScore(Object, List)}），仅可覆盖取数钩子，
 * 不能改变首选机台置顶和空列表处理方式。</p>
 *
 * @param <T> 待排任务类型
 * @param <M> 候选机台类型
 */
public abstract class AbstractMachineCandidateOrderStrategy<T, M> {

    /**
     * 按公共默认口径排序候选机台。
     *
     * @param candidates 候选机台列表
     * @return 新的可变排序列表；输入列表不会被修改
     */
    public final List<M> sort(List<M> candidates) {
        List<M> sortedCandidates = this.copyCandidates(candidates);
        sortedCandidates.sort(this.buildDefaultComparator());
        return sortedCandidates;
    }

    /**
     * 按任务和领域扩展口径排序候选机台。
     *
     * @param task 当前任务
     * @param candidates 候选机台列表
     * @return 新的可变排序列表；输入列表不会被修改
     */
    public final List<M> sortForTask(T task, List<M> candidates) {
        List<M> sortedCandidates = this.copyCandidates(candidates);
        this.sortForTaskInternal(task, sortedCandidates);
        return sortedCandidates;
    }

    /**
     * 在任务排序结果基础上将已选机台置于首位。
     *
     * @param task 当前任务
     * @param candidates 候选机台列表
     * @param selectedCandidate 已选机台
     * @return 新的可变排序列表；输入列表不会被修改
     */
    public final List<M> sortSelectedFirst(T task, List<M> candidates, M selectedCandidate) {
        List<M> sortedCandidates = this.sortForTask(task, candidates);
        if (selectedCandidate == null || this.isBlank(this.getMachineCode(selectedCandidate))) {
            return sortedCandidates;
        }
        sortedCandidates.sort((left, right) -> {
            boolean leftSelected = this.isSameMachine(selectedCandidate, left);
            boolean rightSelected = this.isSameMachine(selectedCandidate, right);
            if (leftSelected == rightSelected) {
                return 0;
            }
            return leftSelected ? -1 : 1;
        });
        return sortedCandidates;
    }

    /**
     * 执行领域任务排序扩展；默认复用公共评分排序。
     *
     * @param task 当前任务
     * @param candidates 可变候选机台列表
     */
    protected void sortForTaskInternal(T task, List<M> candidates) {
        candidates.sort(this.buildDefaultComparator());
    }

    /**
     * 按足额承接优先模板排序：先排足额承接机台，再按默认评分降序与机台编码升序排序。
     *
     * @param task       当前任务
     * @param candidates 可变候选机台列表
     */
    protected void sortByFullCapacityThenScore(T task, List<M> candidates) {
        BigDecimal requiredQty = this.getRequiredQty(task);
        if (requiredQty == null || requiredQty.compareTo(BigDecimal.ZERO) <= 0) {
            candidates.sort(this.buildDefaultComparator());
            return;
        }
        Comparator<M> fullFirst = Comparator.comparing(
                (M candidate) -> this.canFullyAccommodate(candidate, requiredQty), Comparator.reverseOrder());
        candidates.sort(fullFirst.thenComparing(this.buildDefaultComparator()));
    }

    /**
     * 获取任务本班所需承接量，默认读取草稿模型计划量。
     *
     * @param task 当前任务
     * @return 所需承接量
     */
    protected BigDecimal getRequiredQty(T task) {
        if (task instanceof ScheduleTaskDraftModel) {
            return ((ScheduleTaskDraftModel) task).getPlanQty();
        }
        return null;
    }

    /**
     * 获取候选机台剩余产能。
     *
     * @param candidate 候选机台
     * @return 剩余产能
     */
    protected BigDecimal getRemainCapacity(M candidate) {
        if (candidate instanceof ScheduleMachineCandidateModel) {
            return ((ScheduleMachineCandidateModel) candidate).getRemainCapacity();
        }
        return null;
    }

    /**
     * 判断候选机台能否足额承接当前任务（严格比较，仅保留浮点误差容差）。
     *
     * @param candidate   候选机台
     * @param requiredQty 任务所需量
     * @return 能足额承接返回 true
     */
    protected boolean canFullyAccommodate(M candidate, BigDecimal requiredQty) {
        if (requiredQty == null || requiredQty.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        BigDecimal remainCapacity = this.getRemainCapacity(candidate);
        if (remainCapacity == null || remainCapacity.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        return remainCapacity.add(ExtrusionShiftChainSequenceOptimizer.FULL_CAPACITY_EPSILON)
                .compareTo(requiredQty) >= 0;
    }

    /**
     * 构建公共默认排序比较器。
     *
     * @return 评分降序、机台编码升序比较器
     */
    protected Comparator<M> buildDefaultComparator() {
        return Comparator.comparing((M candidate) -> this.getScore(candidate),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(candidate -> this.getMachineCode(candidate),
                        Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /**
     * 获取候选机台评分。
     *
     * @param candidate 候选机台
     * @return 评分，默认从候选机台模型获取
     */
    protected BigDecimal getScore(M candidate) {
        if (candidate instanceof ScheduleMachineCandidateModel) {
            return ((ScheduleMachineCandidateModel) candidate).getScore();
        }
        return null;
    }

    /**
     * 获取候选机台编码。
     *
     * @param candidate 候选机台
     * @return 机台编码，默认从候选机台模型获取
     */
    protected String getMachineCode(M candidate) {
        if (candidate instanceof ScheduleMachineCandidateModel) {
            return ((ScheduleMachineCandidateModel) candidate).getMachineCode();
        }
        return null;
    }

    /**
     * 判断两个候选机台是否为同一机台。
     *
     * @param selectedCandidate 已选机台
     * @param candidate 待比较机台
     * @return 编码一致返回 true
     */
    protected boolean isSameMachine(M selectedCandidate, M candidate) {
        return selectedCandidate != null && candidate != null
                && java.util.Objects.equals(this.getMachineCode(selectedCandidate), this.getMachineCode(candidate));
    }

    /**
     * 复制候选列表，避免排序改变领域上下文中的原始候选顺序。
     *
     * @param candidates 原始候选列表
     * @return 可变候选列表
     */
    protected List<M> copyCandidates(List<M> candidates) {
        return new ArrayList<>(candidates == null ? Collections.emptyList() : candidates);
    }

    /**
     * 判断字符串是否为空。
     *
     * @param value 待判断字符串
     * @return 为空或全空白返回 true
     */
    protected boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
