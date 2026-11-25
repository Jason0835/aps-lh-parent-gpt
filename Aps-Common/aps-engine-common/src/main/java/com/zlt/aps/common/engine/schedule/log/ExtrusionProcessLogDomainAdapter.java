package com.zlt.aps.common.engine.schedule.log;

import com.zlt.aps.common.engine.enums.ScheduleStepEnum;
import com.zlt.aps.common.engine.schedule.engine.ScheduleContextModel;
import com.zlt.aps.common.engine.schedule.engine.ScheduleTaskDraftModel;

import java.math.BigDecimal;

/**
 * 压出排程过程日志领域适配接口。
 *
 * <p>以轻量只读方式隔离胎面（TM）与胎侧（TC）在过程日志文案、领域字段、标点符号、
 * 枚举映射及旧字段回退上的差异，使公共过程日志渲染器保持领域无关。</p>
 *
 * @param <C> 排程上下文类型
 * @param <T> 排程任务草稿类型
 */
public interface ExtrusionProcessLogDomainAdapter<
        C extends ScheduleContextModel<T, ?, ?, ?, ?>,
        T extends ScheduleTaskDraftModel> {

    /**
     * 获取产品中文名称（如“胎面”或“胎侧”）。
     *
     * @return 产品中文名称
     */
    String productName();

    /**
     * 获取计划量公式中的产品长度标签（如“胎面长”或“胎侧长”）。
     *
     * @return 产品长度标签
     */
    String productLengthLabel();

    /**
     * 获取收尾上限公式中的产品长度标签（如“胎面肩长”或“胎侧长”）。
     *
     * @return 收尾长度标签
     */
    String tailLengthLabel();

    /**
     * 获取计划结论日志中的产品编码字段标签（如“胎面代码”或“胎侧编码”）。
     *
     * @return 计划结论编码字段标签
     */
    String planConclusionCodeLabel();

    /**
     * 获取下游关联机台中文标签（如“硫化机”或“成型机”）。
     *
     * @return 下游机台标签
     */
    String downstreamMachineLabel();

    /**
     * 读取任务关联的下游机台编码文本。
     *
     * @param task 排程任务
     * @return 下游机台编码
     */
    String downstreamMachineCode(T task);

    /**
     * 读取任务对应的产品单条长度。
     *
     * @param task 排程任务
     * @return 产品单条长度
     */
    BigDecimal productLength(T task);

    /**
     * 读取任务收尾成型余量。
     *
     * @param task 排程任务
     * @return 收尾成型余量
     */
    BigDecimal tailRemainQty(T task);

    /**
     * 读取任务开产阈值截断调整量；不支持开产阈值的领域返回 {@code null}。
     *
     * @param task 排程任务
     * @return 开产阈值截断调整量或 {@code null}
     */
    BigDecimal startupThresholdAdjustQty(T task);

    /**
     * 解析卷长/成型余量取整调整项名称。
     *
     * @param task 排程任务
     * @return 调整项名称
     */
    String resolveRoundAdjustmentName(T task);

    /**
     * 判断任务是否标记为收尾任务。
     *
     * @param tailFlag 收尾标记编码
     * @return 为“是”返回 {@code true}
     */
    boolean isTailFlagYes(String tailFlag);

    /**
     * 判断收尾明细中是否始终追加上限来源与双候选说明。
     *
     * @return 始终追加返回 {@code true}，仅在具备双候选时追加返回 {@code false}
     */
    boolean alwaysAppendTailLimitSource();

    /**
     * 解析任务是否被保证范围库存覆盖（含领域回退逻辑）。
     *
     * @param task 排程任务
     * @return 库存覆盖标记
     */
    Boolean resolveStockCoverageCovered(T task);

    /**
     * 解析任务保证范围总需求量（含领域回退逻辑）。
     *
     * @param task 排程任务
     * @return 保证范围总需求量
     */
    BigDecimal resolveStockCoverageDemandQty(T task);

    /**
     * 获取库存抵扣公式中的逗号分隔符（TM 为全角“，”，TC 为半角“,”）。
     *
     * @return 逗号分隔符
     */
    String stockDeductFormulaComma();

    /**
     * 获取基础应排量公式中的当班成型需求标签（如“当班成型需求(结算值)”或“当班成型需求”）。
     *
     * @return 当班成型需求标签
     */
    String baseFormulaCurrentShiftDemandLabel();

    /**
     * 获取计划量前缀中的当前任务结算需求标签（如“当前任务结算成型需求”或“当前任务结算成型消耗”）。
     *
     * @return 当前任务结算需求标签
     */
    String currentTaskSettlementDemandLabel();

    /**
     * 获取分组归集时班次为空的兜底班次序号；返回 {@code null} 时直接按任务班次分组。
     *
     * @return 兜底班次序号或 {@code null}
     */
    Integer defaultShiftOrderWhenNull();

    /**
     * 获取快照构建与落库对应的步骤枚举。
     *
     * @return 快照落库步骤枚举
     */
    ScheduleStepEnum persistStepEnum();

    /**
     * 获取两阶段原因国际化 key 前缀。
     *
     * @return 国际化 key 前缀
     */
    String twoPhaseReasonI18nPrefix();

    /**
     * 根据未排原因编码解析中文说明。
     *
     * @param reasonCode 未排原因编码
     * @return 未排原因中文说明，未匹配时返回 {@code null}
     */
    String resolveUnplannedReasonDesc(String reasonCode);

    /**
     * 获取工装不足未排原因的中文说明。
     *
     * @return 工装不足中文说明
     */
    String toolNotEnoughReasonDesc();

    /**
     * 根据规则编码解析中文名称。
     *
     * @param ruleCode 规则编码
     * @return 规则中文名称，未匹配时返回“补充业务规则”
     */
    String resolveRuleName(String ruleCode);

    /**
     * 根据规则结果编码解析中文说明。
     *
     * @param resultCode 结果编码
     * @return 结果中文说明，未匹配时返回“未说明结果”
     */
    String resolveRuleResultName(String resultCode);

    /**
     * 判断规则编码是否属于班次工装预释放规则。
     *
     * @param ruleCode 规则编码
     * @return 属于班次工装预释放规则返回 {@code true}
     */
    boolean isToolShiftPreReleaseRule(String ruleCode);

    /**
     * 获取初始化全量日志的输入步骤说明。
     *
     * @return 初始化输入说明
     */
    String bootstrapFullInputDesc();

    /**
     * 获取初始化全量日志输出结尾的领域补充说明。
     *
     * @return 领域补充说明（无补充时返回空串）
     */
    String bootstrapFullOutputSuffix();

    /**
     * 获取机台分配全量日志的规则目标说明。
     *
     * @return 规则目标说明
     */
    String machineAssignFullTargetDesc();

    /**
     * 获取机台分配全量日志的动作说明。
     *
     * @return 动作说明
     */
    String machineAssignFullActionDesc();

    /**
     * 获取机台候选全量日志的输入证据说明。
     *
     * @return 输入证据说明
     */
    String machineCandidateFullEvidenceDesc();

    /**
     * 获取机台候选全量日志的规则判定说明。
     *
     * @return 规则判定说明
     */
    String machineCandidateFullRuleDesc();
}
