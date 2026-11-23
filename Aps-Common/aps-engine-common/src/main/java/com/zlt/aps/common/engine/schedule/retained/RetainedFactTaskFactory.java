package com.zlt.aps.common.engine.schedule.retained;

import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

/**
 * 保留事实到领域任务草稿的工厂接口。
 *
 * @param <C> 领域排程上下文类型
 * @param <T> 领域任务草稿类型
 */
public interface RetainedFactTaskFactory<C extends ScheduleContextModel<T, ?, ?, ?, ?>,
        T extends ScheduleTaskDraftModel> {

    /**
     * 根据标准保留事实构造已设置为 {@code RETAINED_FACT} 的领域任务草稿。
     *
     * @param context 排程上下文
     * @param fact    标准保留事实
     * @return 领域任务草稿
     */
    T createRetainedTask(C context, ScheduleRetainedFact fact);
}
