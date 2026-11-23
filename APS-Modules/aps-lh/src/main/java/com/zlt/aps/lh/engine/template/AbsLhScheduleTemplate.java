package com.zlt.aps.lh.engine.template;

import com.zlt.aps.lh.api.domain.dto.LhScheduleResponseDTO;
import com.zlt.aps.lh.api.enums.ScheduleStepEnum;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.exception.ScheduleException;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;

/**
 * 硫化排程模板方法抽象类。
 *
 * <p>业务职责：</p>
 * <ul>
 *   <li>固定硫化排程主流程顺序，保证前置校验、数据初始化、SKU归集、续作、新增和保存按约定执行；</li>
 *   <li>统一处理中断响应、领域异常响应和执行耗时日志；</li>
 *   <li>各步骤只暴露抽象方法，具体业务委托给对应 Handler，避免主流程与算法细节耦合。</li>
 * </ul>
 *
 * <pre>
 * 流程: S4.1前置校验 -> S4.2数据初始化 -> S4.3排程调整与SKU归集
 *       -> S4.4续作规格排产 -> S4.5新增规格排产 -> S4.5.2硫化日计划调整排产
 *       -> S4.5.1特殊材料硫化机置换 -> S4.5.3试制/量试虚拟机台排产
 *       -> S4.6结果校验与发布保存
 * </pre>
 *
 * @author APS
 */
@Slf4j
public abstract class AbsLhScheduleTemplate {

    /**
     * 执行排程模板方法。
     *
     * <p>该方法定义不可变的算法骨架：S4.1 校验通过后才允许加载数据，S4.2 数据完整后才归集 SKU，
     * S4.4 续作和换活字块必须先于 S4.5 新增规格执行，S4.6 负责最终校验、换模计划生成和持久化。</p>
     *
     * <p>方法会持续修改 {@link LhScheduleContext} 中的基础数据、机台状态、排程结果、未排结果、
     * 模具交替计划和日志列表。</p>
     *
     * @param context 排程上下文
     * @return 排程响应结果
     */
    public final LhScheduleResponseDTO execute(LhScheduleContext context) {
        long startTime = System.currentTimeMillis();
        log.info("========== 硫化排程开始, 工厂:{}, 目标日:{}, T日:{} ==========",
                context.getFactoryCode(),
                LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                LhScheduleTimeUtil.formatDate(context.getScheduleDate()));
        try {
            // S4.1 前置校验与数据清理
            context.setCurrentStep(ScheduleStepEnum.S4_1_PRE_VALIDATION.getCode());
            log.info(">>> 步骤 S4.1: {}", ScheduleStepEnum.S4_1_PRE_VALIDATION.getDescription());
            doPreValidation(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_1_PRE_VALIDATION);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            // S4.2 基础数据初始化
            context.setCurrentStep(ScheduleStepEnum.S4_2_DATA_INIT.getCode());
            log.info(">>> 步骤 S4.2: {}", ScheduleStepEnum.S4_2_DATA_INIT.getDescription());
            doDataInitialization(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_2_DATA_INIT);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            // S4.3 排程调整与SKU归集
            context.setCurrentStep(ScheduleStepEnum.S4_3_ADJUST_AND_GATHER.getCode());
            log.info(">>> 步骤 S4.3: {}", ScheduleStepEnum.S4_3_ADJUST_AND_GATHER.getDescription());
            doAdjustAndGather(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_3_ADJUST_AND_GATHER);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            // S4.4 续作规格排产：优先消费 MES 在机状态，必要时产生换活字块衔接结果。
            context.setCurrentStep(ScheduleStepEnum.S4_4_CONTINUOUS_PRODUCTION.getCode());
            log.info(">>> 步骤 S4.4: {}", ScheduleStepEnum.S4_4_CONTINUOUS_PRODUCTION.getDescription());
            this.doContinuationStages(context);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            doDedicatedSupplyTransfer(context);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            // S4.5 新增规格排产：只处理仍在新增待排列表中的 SKU，执行选机、换模、首检和班次分配。
            context.setCurrentStep(ScheduleStepEnum.S4_5_NEW_PRODUCTION.getCode());
            log.info(">>> 步骤 S4.5: {}", ScheduleStepEnum.S4_5_NEW_PRODUCTION.getDescription());
            doNewSpecProduction(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_5_NEW_PRODUCTION);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            /*
             * S4.5.2 硫化日计划调整排产：
             * 必须严格在 S4.5 新增排产全部完成后执行，基于新增排产后的实时机台/产能状态，
             * 只处理“本月没有正向月计划、但 t_lh_day_plan_adjust_require 存在且汇总调整量与
             * 硫化余量均大于0”的额外排产来源。历史指定承接已消费的数量沿共享账本扣除，
             * 本阶段仅排剩余量，避免重新建单或混入普通新增排产主循环。
             */
            context.setCurrentStep(ScheduleStepEnum.S4_5_2_DAY_PLAN_ADJUST.getCode());
            log.info(">>> 步骤 S4.5.2: {}", ScheduleStepEnum.S4_5_2_DAY_PLAN_ADJUST.getDescription());
            doDayPlanAdjustProduction(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_5_2_DAY_PLAN_ADJUST);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            /*
             * S4.5.1 置换后处理：
             * 先对所有“无空闲模具”的 SKU 执行共用模具 A/B 联动置换，
             * 再对剩余特殊材料执行原硫化机置换兜底；两类置换都只能使用 S4.5 前冻结的续作机台。
             */
            context.setCurrentStep(ScheduleStepEnum.S4_5_1_SPECIAL_MATERIAL_SUBSTITUTION.getCode());
            log.info(">>> 步骤 S4.5.1: {}", ScheduleStepEnum.S4_5_1_SPECIAL_MATERIAL_SUBSTITUTION.getDescription());
            doSpecialMaterialSubstitution(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_5_1_SPECIAL_MATERIAL_SUBSTITUTION);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            context.setCurrentStep(ScheduleStepEnum.S4_5_5_SHORTAGE_ENDING_EXPANSION.getCode());
            this.doShortageEndingExpansion(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_5_5_SHORTAGE_ENDING_EXPANSION);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            /*
             * S4.5.3 试制/量试虚拟机台最终兜底：
             * 必须在全部实际机台排产和置换结束后执行，只消费 S4.5 前冻结的新增候选快照，
             * 不向真实机台、模具、换活字块或首检资源账本写入任何虚拟资源。
             */
            context.setCurrentStep(ScheduleStepEnum.S4_5_3_TRIAL_VIRTUAL_MACHINE_PRODUCTION.getCode());
            log.info(">>> 步骤 S4.5.3: {}",
                    ScheduleStepEnum.S4_5_3_TRIAL_VIRTUAL_MACHINE_PRODUCTION.getDescription());
            doTrialVirtualMachineProduction(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_5_3_TRIAL_VIRTUAL_MACHINE_PRODUCTION);
            if (context.isInterrupted()) {
                return buildInterruptResponse(context);
            }

            // S4.6 结果校验与发布保存：生成换模计划、补全工单号，并原子替换目标日结果。
            context.setCurrentStep(ScheduleStepEnum.S4_6_RESULT_VALIDATION.getCode());
            log.info(">>> 步骤 S4.6: {}", ScheduleStepEnum.S4_6_RESULT_VALIDATION.getDescription());
            doResultValidationAndSave(context);
            logStepSnapshot(context, ScheduleStepEnum.S4_6_RESULT_VALIDATION);

            return buildSuccessResponse(context);
        } catch (ScheduleException e) {
            log.error("硫化排程领域异常, 当前步骤:{}", context.getCurrentStep(), e);
            String batchNo = context.getBatchNo();
            if (StringUtils.isEmpty(batchNo)) {
                batchNo = e.getBatchNo();
            }
            /*
             * 领域异常直接向上传播时，也必须把已收集的校验明细和提示信息带回接口，
             * 避免调用方只拿到一行摘要而必须翻日志堆栈才能定位具体机台、物料或模具。
             */
            LhScheduleResponseDTO response = LhScheduleResponseDTO.fail(batchNo, e.getMessage());
            this.fillValidationProblems(context, response);
            this.fillWarningMessages(context, response);
            return response;
        } catch (Exception e) {
            log.error("硫化排程执行异常, 当前步骤:{}", context.getCurrentStep(), e);
            return LhScheduleResponseDTO.fail(context.getBatchNo(), "排程执行异常: " + e.getMessage());
        } finally {
            long elapsed = System.currentTimeMillis() - startTime;
            log.info("========== 硫化排程结束, 批次号:{}, 排程结果:{}, 未排:{}, 模具计划:{}, 耗时:{}ms ==========",
                    context.getBatchNo(),
                    context.getScheduleResultList().size(),
                    context.getUnscheduledResultList().size(),
                    context.getMouldChangePlanList().size(),
                    elapsed);
        }
    }

    /** S4.1 前置校验与数据清理 */
    protected abstract void doPreValidation(LhScheduleContext context);

    /** S4.2 基础数据初始化 */
    protected abstract void doDataInitialization(LhScheduleContext context);

    /** S4.3 排程调整与SKU归集 */
    protected abstract void doAdjustAndGather(LhScheduleContext context);

    /**
     * 按正式顺序执行续作、换活字块、结构切换和结构收尾增机。
     *
     * @param context 本批共享排程上下文
     */
    protected void doContinuationStages(LhScheduleContext context) {
        this.doContinuousProduction(context);
        this.logStepSnapshot(context, ScheduleStepEnum.S4_4_CONTINUOUS_PRODUCTION);
        if (!context.isInterrupted()) {
            this.doStructureSwitchProduction(context);
        }
        if (!context.isInterrupted()) {
            this.doStructureEndingContinuation(context);
        }
    }

    /** S4.4 续作规格排产 */
    protected abstract void doContinuousProduction(LhScheduleContext context);

    /**
     * 提供结构切换步骤扩展入口，由正式模板绑定独立处理器。
     *
     * @param context 续作和换活字块完成后的实时上下文
     */
    protected void doStructureSwitchProduction(LhScheduleContext context) {
        // 默认空实现兼容只覆盖原模板步骤的测试替身，正式模板绑定独立Handler。
    }

    /**
     * 提供结构切换后的续作增机回补入口，由正式模板绑定独立处理器。
     *
     * @param context 结构切换完成后的实时上下文
     */
    protected void doStructureEndingContinuation(LhScheduleContext context) {
        // 原模板测试替身保持兼容，正式模板明确绑定独立步骤。
    }

    /** S4.5 新增规格排产 */
    protected abstract void doNewSpecProduction(LhScheduleContext context);

    /**
     * 结构收尾回补完成后处理专供机台转产，默认空实现兼容原模板替身。
     *
     * @param context 前置排产完成的共享上下文
     */
    protected void doDedicatedSupplyTransfer(LhScheduleContext context) {
        // 正式模板绑定独立处理器。
    }

    /** S4.5.2 硫化日计划调整排产 */
    protected abstract void doDayPlanAdjustProduction(LhScheduleContext context);

    /** S4.5.1 特殊材料硫化机置换 */
    protected abstract void doSpecialMaterialSubstitution(LhScheduleContext context);

    /**
     * 在置换后消耗余量收尾需求。
     *
     * @param context 已完成全部置换的排程上下文
     */
    protected void doShortageEndingExpansion(LhScheduleContext context) {
        // 正式模板绑定处理器，其他模板沿用原有步骤。
    }

    /** S4.5.3 试制/量试虚拟机台排产 */
    protected abstract void doTrialVirtualMachineProduction(LhScheduleContext context);

    /** S4.6 结果校验与发布保存 */
    protected abstract void doResultValidationAndSave(LhScheduleContext context);

    /**
     * 构建中断响应
     *
     * @param context 排程上下文
     * @return 中断响应DTO
     */
    private LhScheduleResponseDTO buildInterruptResponse(LhScheduleContext context) {
        log.warn("排程在步骤[{}]被中断, 原因: {}", context.getCurrentStep(), context.getInterruptReason());
        String message = "排程中断[" + context.getCurrentStep() + "]: " + context.getInterruptReason();
        LhScheduleResponseDTO response = LhScheduleResponseDTO.fail(context.getBatchNo(), message);
        this.fillValidationProblems(context, response);
        this.fillWarningMessages(context, response);
        return response;
    }

    /**
     * 构建成功响应
     *
     * @param context 排程上下文
     * @return 成功响应DTO
     */
    private LhScheduleResponseDTO buildSuccessResponse(LhScheduleContext context) {
        LhScheduleResponseDTO response = LhScheduleResponseDTO.success(context.getBatchNo(), "排程完成");
        response.setScheduleResultCount(context.getScheduleResultList().size());
        response.setUnscheduledCount(context.getUnscheduledResultList().size());
        response.setMouldChangePlanCount(context.getMouldChangePlanList().size());
        /*
         * 收尾均衡等最终校验属于“记录问题但不中断排程”的后置检查。
         * 因此成功响应也必须返回这些问题，不能只在中断响应中回传，否则调用方会误认为最终结果已全部满足约束。
         */
        this.fillValidationProblems(context, response);
        this.fillWarningMessages(context, response);
        return response;
    }

    /**
     * 将本次排程已发现的非阻断校验问题复制到响应对象。
     *
     * <p>上下文集合仍会继续用于过程日志及结果持久化，响应侧创建新集合，避免序列化或调用方修改响应时
     * 污染排程上下文中的共享对象。</p>
     *
     * @param context 排程上下文
     * @param response 排程响应对象
     * @return void
     */
    private void fillValidationProblems(LhScheduleContext context, LhScheduleResponseDTO response) {
        if (!CollectionUtils.isEmpty(context.getValidationErrorList())) {
            response.setValidationErrors(new ArrayList<>(context.getValidationErrorList()));
        }
        if (!CollectionUtils.isEmpty(context.getValidationErrorDetailList())) {
            response.setValidationErrorDetails(new ArrayList<>(context.getValidationErrorDetailList()));
        }
    }

    /**
     * 将本次排程收集到的非阻断提示信息复制到响应对象。
     *
     * <p>提示信息（如跨月排程时下月未定稿）不中断排程，成功响应也必须回传，
     * 供前端提示展示。响应侧创建新集合，避免调用方修改响应时污染排程上下文。</p>
     *
     * @param context 排程上下文
     * @param response 排程响应对象
     */
    private void fillWarningMessages(LhScheduleContext context, LhScheduleResponseDTO response) {
        if (!CollectionUtils.isEmpty(context.getWarningMessageList())) {
            response.setWarningMessages(new ArrayList<>(context.getWarningMessageList()));
        }
    }

    /**
     * 输出步骤执行后的关键上下文快照。
     *
     * <p>该日志用于定位排程在哪个阶段改变了 SKU 列表或结果数量。排查“为什么只排到某一步”
     * 或“续作/新增数量不一致”时，应重点关注批次号、机台数、续作SKU、新增SKU、排程结果和未排数量。</p>
     *
     * @param context 排程上下文
     * @param stepEnum 当前步骤
     * @return void
     */
    private void logStepSnapshot(LhScheduleContext context, ScheduleStepEnum stepEnum) {
        log.info("<<< 步骤 {} 完成, 工厂: {}, 目标日: {}, 批次号: {}, 机台数: {}, 续作SKU: {}, 新增SKU: {}, 排程结果: {}, 未排: {}",
                stepEnum.getCode(), context.getFactoryCode(),
                LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()),
                context.getBatchNo(), context.getMachineScheduleMap().size(),
                context.getContinuousSkuList().size(), context.getNewSpecSkuList().size(),
                context.getScheduleResultList().size(), context.getUnscheduledResultList().size());
    }
}
