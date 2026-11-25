package com.zlt.aps.common.engine.schedule.template;

import cn.hutool.core.util.StrUtil;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.core.domain.vo.AutoScheduleResponseVo;
import com.zlt.aps.common.engine.enums.ScheduleIssueCategoryEnum;
import com.zlt.aps.common.engine.enums.ScheduleStepEnum;
import com.zlt.aps.common.engine.schedule.IScheduleProcessLogger;
import com.zlt.aps.common.engine.schedule.ScheduleDataLoader;
import com.zlt.aps.common.engine.schedule.ScheduleResultPersister;
import com.zlt.aps.common.engine.schedule.engine.AutoScheduleEngine;
import com.zlt.aps.common.engine.schedule.engine.AutoSchedulePolicy;
import com.zlt.aps.common.engine.schedule.engine.IScheduleInventoryPredictService;
import com.zlt.aps.common.engine.schedule.engine.IScheduleMachineAssignService;
import com.zlt.aps.common.engine.schedule.engine.ISchedulePlanCalcService;
import com.zlt.aps.common.engine.schedule.engine.IScheduleTaskSortService;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleMachineCandidateModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleRuleTrace;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;
import com.zlt.aps.common.engine.schedule.engine.StockForecast;
import com.zlt.aps.common.engine.schedule.log.ExtrusionProcessLogDomainAdapter;
import com.zlt.aps.common.engine.schedule.log.ExtrusionProcessLogRenderer;
import org.springframework.lang.Nullable;

/**
 * 压出（胎面/胎侧）自动排程模板公共骨架。
 *
 * <p>统一承载固定七步排程编排、步骤日志启停、过程明细渲染、异常归集与进度更新骨架，
 * 通过钩子方法保留 TM/TC 各自的进度曲线、性能计时及持久化步骤枚举差异。</p>
 *
 * @param <C> 排程上下文类型
 * @param <T> 排程任务草稿类型
 * @param <R> 规则证据类型
 * @param <M> 候选机台类型
 */
public abstract class AbstractExtrusionScheduleTemplate<
        C extends ScheduleContextModel<T, ?, R, StockForecast, M>,
        T extends ScheduleTaskDraftModel,
        R extends ScheduleRuleTrace,
        M extends ScheduleMachineCandidateModel>
        implements AutoSchedulePolicy<C, AutoScheduleResponseVo> {

    /**
     * 公共自动排程执行引擎。
     */
    private final AutoScheduleEngine<C, AutoScheduleResponseVo> autoScheduleEngine =
            new AutoScheduleEngine<>();

    /**
     * 数据加载步骤服务。
     */
    private final ScheduleDataLoader<C> dataLoader;

    /**
     * 库存预测步骤服务。
     */
    private final IScheduleInventoryPredictService<C> inventoryPredictService;

    /**
     * 计划组聚合与期初准备步骤服务。
     */
    private final ISchedulePlanCalcService<C, T> planCalcService;

    /**
     * 任务排序步骤服务。
     */
    private final IScheduleTaskSortService<C, T> taskSortService;

    /**
     * 机台分配步骤服务。
     */
    private final IScheduleMachineAssignService<C> machineAssignService;

    /**
     * 结果持久化步骤服务。
     */
    private final ScheduleResultPersister<C> resultPersister;

    /**
     * 过程日志写入端口，允许为空。
     */
    @Nullable
    private final IScheduleProcessLogger<C> processLogger;

    /**
     * 过程日志统一渲染器，构造时默认初始化以保障空服务依赖下的公式测试不报空指针。
     */
    private final ExtrusionProcessLogRenderer<C, T, R, M> processLogRenderer;

    /**
     * 创建压出自动排程模板公共骨架。
     *
     * @param dataLoader              数据加载服务
     * @param inventoryPredictService 库存预测步骤服务
     * @param planCalcService         计划组聚合与期初准备步骤服务
     * @param taskSortService         任务排序步骤服务
     * @param machineAssignService    机台分配步骤服务
     * @param resultPersister         结果持久化服务
     * @param processLogger           过程日志实现，允许为空
     * @param logDomainAdapter        过程日志领域适配器
     */
    protected AbstractExtrusionScheduleTemplate(ScheduleDataLoader<C> dataLoader,
                                                IScheduleInventoryPredictService<C> inventoryPredictService,
                                                ISchedulePlanCalcService<C, T> planCalcService,
                                                IScheduleTaskSortService<C, T> taskSortService,
                                                IScheduleMachineAssignService<C> machineAssignService,
                                                ScheduleResultPersister<C> resultPersister,
                                                @Nullable IScheduleProcessLogger<C> processLogger,
                                                ExtrusionProcessLogDomainAdapter<C, T> logDomainAdapter) {
        this.dataLoader = dataLoader;
        this.inventoryPredictService = inventoryPredictService;
        this.planCalcService = planCalcService;
        this.taskSortService = taskSortService;
        this.machineAssignService = machineAssignService;
        this.resultPersister = resultPersister;
        this.processLogger = processLogger;
        this.processLogRenderer = new ExtrusionProcessLogRenderer<>(logDomainAdapter);
    }

    /**
     * 执行自动排程主流程。
     *
     * @param context 排程上下文
     * @return 自动排程响应
     */
    public AutoScheduleResponseVo execute(C context) {
        return this.autoScheduleEngine.execute(context, this);
    }

    /**
     * 初始化数据装载。
     *
     * @param context 排程上下文
     */
    @Override
    public void bootstrap(C context) {
        this.runStep(context, ScheduleStepEnum.BOOTSTRAP, () -> this.dataLoader.load(context));
    }

    /**
     * 计算预计库存。
     *
     * @param context 排程上下文
     */
    @Override
    public void predictInventory(C context) {
        this.runStep(context, ScheduleStepEnum.INVENTORY_PREDICT,
                () -> this.inventoryPredictService.predict(context));
    }

    /**
     * 执行计划组聚合与期初准备。
     *
     * @param context 排程上下文
     */
    @Override
    public void calculatePlan(C context) {
        this.runStep(context, ScheduleStepEnum.PLAN_CALC, () -> this.planCalcService.prepare(context));
    }

    /**
     * 待排任务排序。
     *
     * @param context 排程上下文
     */
    @Override
    public void sortTasks(C context) {
        this.runStep(context, ScheduleStepEnum.TASK_SORT, () -> this.taskSortService.sort(context));
    }

    /**
     * 机台分配。
     *
     * @param context 排程上下文
     */
    @Override
    public void assignMachines(C context) {
        this.runStep(context, ScheduleStepEnum.MACHINE_ASSIGN, () -> this.machineAssignService.assign(context));
    }

    /**
     * 执行解释快照构建和落库。
     *
     * @param context 排程上下文
     */
    @Override
    public void buildSnapshotAndPersist(C context) {
        this.runStep(context, this.persistStepEnum(), () -> this.resultPersister.persist(context));
    }

    /**
     * 获取当前模板对应的过程日志统一渲染器。
     *
     * @return 过程日志渲染器
     */
    protected final ExtrusionProcessLogRenderer<C, T, R, M> getProcessLogRenderer() {
        return this.processLogRenderer;
    }

    /**
     * 获取当前领域对应的持久化步骤枚举。
     *
     * @return 持久化步骤枚举
     */
    protected abstract ScheduleStepEnum persistStepEnum();

    /**
     * 获取兜底任务执行失败的国际化消息键。
     *
     * @return 国际化消息键
     */
    protected abstract String defaultFailureMessageKey();

    /**
     * 步骤执行前的进度前置刷新钩子。
     *
     * @param context  排程上下文
     * @param stepEnum 当前步骤
     */
    protected abstract void beforeStepExecution(C context, ScheduleStepEnum stepEnum);

    /**
     * 步骤详情写入完成后的进度更新钩子。
     *
     * @param context  排程上下文
     * @param stepEnum 当前步骤
     */
    protected abstract void afterStepDetailAppended(C context, ScheduleStepEnum stepEnum);

    /**
     * 步骤成功完成后的扩展钩子（例如耗时日志输出）。
     *
     * @param context     排程上下文
     * @param stepEnum    当前步骤
     * @param stepStartMs 步骤开始时间戳（毫秒）
     */
    protected void onStepCompleted(C context, ScheduleStepEnum stepEnum, long stepStartMs) {
    }

    /**
     * 写入进度百分比、阶段编码和阶段名称。
     *
     * @param context  排程上下文
     * @param stepEnum 步骤枚举
     * @param progress 进度百分比
     */
    protected final void updateStage(C context, ScheduleStepEnum stepEnum, int progress) {
        if (context == null || context.getProgressListener() == null) {
            return;
        }
        context.getProgressListener().update(progress, stepEnum.getCode(), stepEnum.getDesc());
    }

    /**
     * 执行单个排程步骤并统一记录进度、过程明细与步骤日志。
     *
     * @param context  排程上下文
     * @param stepEnum 步骤枚举
     * @param runnable 步骤执行逻辑
     */
    private void runStep(C context, ScheduleStepEnum stepEnum, Runnable runnable) {
        long stepStartMs = System.currentTimeMillis();
        try {
            context.setCurrentProcessStep(stepEnum.getDesc());
            if (this.processLogger != null) {
                this.processLogger.logStepStart(context, stepEnum.getDesc(),
                        this.processLogRenderer.buildStepSummary(context, stepEnum, true));
            }
            this.beforeStepExecution(context, stepEnum);
            runnable.run();
            boolean completedInsideService = this.persistStepEnum() == stepEnum
                    && context.getCompletedProcessSteps().contains(stepEnum.getDesc());
            if (!completedInsideService) {
                this.processLogRenderer.appendStepCalculationDetail(context, stepEnum);
                this.afterStepDetailAppended(context, stepEnum);
                context.getCompletedProcessSteps().add(stepEnum.getDesc());
                if (this.processLogger != null) {
                    this.processLogger.logStepEnd(context, stepEnum.getDesc(),
                            this.processLogRenderer.buildStepSummary(context, stepEnum, false));
                }
                context.setCurrentProcessStep(null);
            }
            this.onStepCompleted(context, stepEnum, stepStartMs);
        } catch (RuntimeException exception) {
            this.recordStepFailure(context, stepEnum, exception);
            throw exception;
        }
    }

    /**
     * 记录当前排程步骤的阻断异常，已有结构化错误时不重复追加。
     *
     * @param context   排程上下文
     * @param stepEnum  排程步骤
     * @param exception 原始异常
     */
    private void recordStepFailure(C context, ScheduleStepEnum stepEnum, RuntimeException exception) {
        if (context == null || context.getIssueCollector() == null) {
            return;
        }
        boolean businessError = exception instanceof ServiceException;
        ScheduleIssueCategoryEnum category = businessError
                ? ScheduleIssueCategoryEnum.AUTO_SCHEDULE_BUSINESS_ERROR
                : ScheduleIssueCategoryEnum.AUTO_SCHEDULE_SYSTEM_ERROR;
        String message = StrUtil.blankToDefault(exception.getMessage(),
                I18nUtil.getMessage(this.defaultFailureMessageKey()));
        context.getIssueCollector().addFailureIssueIfAbsent(stepEnum, category, message);
    }
}
