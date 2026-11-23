package com.zlt.aps.lh.engine.template;

import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.handler.ContinuousProductionHandler;
import com.zlt.aps.lh.service.impl.StructureEndingContinuationService;
import com.zlt.aps.lh.handler.DedicatedSupplyTransferHandler;
import com.zlt.aps.lh.handler.StructureSwitchProductionHandler;
import com.zlt.aps.lh.handler.StructureEndingContinuationHandler;
import com.zlt.aps.lh.handler.DataInitHandler;
import com.zlt.aps.lh.handler.DayPlanAdjustProductionHandler;
import com.zlt.aps.lh.handler.NewProductionHandler;
import com.zlt.aps.lh.handler.PreValidationHandler;
import com.zlt.aps.lh.handler.ResultValidationHandler;
import com.zlt.aps.lh.handler.ScheduleAdjustHandler;
import com.zlt.aps.lh.handler.SpecialMaterialSubstitutionHandler;
import com.zlt.aps.lh.handler.ShortageEndingExpansionHandler;
import com.zlt.aps.lh.handler.TrialVirtualMachineProductionHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/**
 * 硫化排程模板方法具体实现。
 *
 * <p>该类只负责把模板步骤绑定到实际 Handler：</p>
 * <ul>
 *   <li>{@link PreValidationHandler}：前置校验和批次号生成；</li>
 *   <li>{@link DataInitHandler}：基础数据、班次窗口和机台状态初始化；</li>
 *   <li>{@link ScheduleAdjustHandler}：月计划 SKU 归集、欠产传导、收尾和续作/新增分类；</li>
 *   <li>{@link ContinuousProductionHandler}：续作、换活字块、续作降模；</li>
 *   <li>{@link NewProductionHandler}：新增 SKU 选机、换模、首检、班次分配；</li>
 *   <li>{@link TrialVirtualMachineProductionHandler}：实际机台阶段结束后的试制/量试虚拟机台兜底；</li>
 *   <li>{@link ResultValidationHandler}：后置校验、换模计划、工单号和结果保存。</li>
 * </ul>
 *
 * <p>注意：该类不直接实现排程规则，新增规则应优先放入对应 Handler 或策略类。</p>
 *
 * @author APS
 */
@Slf4j
@Component
public class LhScheduleTemplateImpl extends AbsLhScheduleTemplate {

    @Resource
    private PreValidationHandler preValidationHandler;

    @Resource
    private DataInitHandler dataInitHandler;

    @Resource
    private ScheduleAdjustHandler scheduleAdjustHandler;

    @Resource
    private ContinuousProductionHandler continuousProductionHandler;

    @Resource
    private NewProductionHandler newProductionHandler;

    /**
     * 新增之前的专供转产处理器。
     */
    @Resource
    private DedicatedSupplyTransferHandler dedicatedSupplyTransferHandler;

    /**
     * 续作和换活字块之后的独立结构切换步骤。
     */
    @Resource
    private StructureSwitchProductionHandler structureSwitchProductionHandler;

    /**
     * 结构切换完成后执行续作增机和原机回补。
     */
    @Resource
    private StructureEndingContinuationHandler structureEndingContinuationHandler;

    /**
     * 使用实际增机结果确认续作阶段的原机释放。
     */
    @Resource
    private StructureEndingContinuationService structureEndingContinuationService;

    @Resource
    private DayPlanAdjustProductionHandler dayPlanAdjustProductionHandler;

    @Resource
    private SpecialMaterialSubstitutionHandler specialMaterialSubstitutionHandler;

    /**
     * 置换完成后的欠产增机入口。
     */
    @Resource
    private ShortageEndingExpansionHandler shortageEndingExpansionHandler;

    /**
     * 将真实剩余资源交给余量收尾需求。
     *
     * @param context 置换后的排程上下文
     */
    @Override
    protected void doShortageEndingExpansion(LhScheduleContext context) {
        shortageEndingExpansionHandler.handle(context);
    }

    @Resource
    private TrialVirtualMachineProductionHandler trialVirtualMachineProductionHandler;

    @Resource
    private ResultValidationHandler resultValidationHandler;

    /**
     * 执行专供转产独立步骤。
     *
     * @param context 当前排程上下文
     */
    @Override
    protected void doDedicatedSupplyTransfer(LhScheduleContext context) {
        dedicatedSupplyTransferHandler.handle(context);
    }

    @Override
    protected void doPreValidation(LhScheduleContext context) {
        preValidationHandler.handle(context);
    }

    @Override
    protected void doDataInitialization(LhScheduleContext context) {
        dataInitHandler.handle(context);
    }

    @Override
    protected void doAdjustAndGather(LhScheduleContext context) {
        scheduleAdjustHandler.handle(context);
    }

    /**
     * 在持久化前联合确认原机释放与新增物理机台，未兑现时重算相关排程阶段。
     *
     * @param context 已完成需求归集的批次上下文
     */
    @Override
    protected void doContinuationStages(LhScheduleContext context) {
        continuousProductionHandler.prepareInputs(context);
        structureEndingContinuationService.runConfirmedStages(context, () -> super.doContinuationStages(context));
    }

    @Override
    protected void doContinuousProduction(LhScheduleContext context) {
        continuousProductionHandler.handle(context);
    }

    @Override
    protected void doNewSpecProduction(LhScheduleContext context) {
        newProductionHandler.handle(context);
    }

    /**
     * 在普通新增之前调用结构切换处理器，无有效候选时直接跳过。
     *
     * @param context 续作和换活字块完成后的实时排程上下文
     */
    @Override
    protected void doStructureSwitchProduction(LhScheduleContext context) {
        structureSwitchProductionHandler.handleIfApplicable(context);
    }

    /**
     * 在结构切换与普通新增之间执行本轮接管的续作增机回补。
     *
     * @param context 实时排程上下文
     */
    @Override
    protected void doStructureEndingContinuation(LhScheduleContext context) {
        structureEndingContinuationHandler.handleIfApplicable(context);
    }

    @Override
    protected void doDayPlanAdjustProduction(LhScheduleContext context) {
        dayPlanAdjustProductionHandler.handle(context);
    }

    @Override
    protected void doSpecialMaterialSubstitution(LhScheduleContext context) {
        // S4.5.1 Handler 内部固定按“共用模具联动置换 -> 原特殊材料兜底置换”顺序执行。
        specialMaterialSubstitutionHandler.handle(context);
    }

    @Override
    protected void doTrialVirtualMachineProduction(LhScheduleContext context) {
        trialVirtualMachineProductionHandler.handle(context);
    }

    @Override
    protected void doResultValidationAndSave(LhScheduleContext context) {
        resultValidationHandler.handle(context);
    }
}
