package com.zlt.aps.lh.engine.strategy.support;

import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.api.domain.dto.MachineScheduleDTO;
import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;

import java.util.Date;
import java.time.LocalDate;
import java.util.Objects;

/**
 * 新增 SKU 跨业务日在机绑定。
 *
 * <p>绑定只缓存“哪个 SKU 已经在何机台形成有效新增结果”。机台当前物料、预计结束时间和
 * 结果真实性仍以排程上下文中的机台运行态和结果列表为准，日终会进行一致性校验。</p>
 *
 * @author APS
 */
public class ActiveMachineBinding {

    /** 物料和产品状态业务键 */
    private final String skuKey;
    /** 现有 SKU 运行态对象 */
    private final SkuScheduleDTO sku;
    /** 主机台编码；普通机台或单控单边场景只有该机台 */
    private final String machineCode;
    /** 单控整机场景的配对侧机台编码 */
    private final String pairMachineCode;
    /** 首次上机时生成、后续按天追加班次量的主结果 */
    private final LhScheduleResult scheduleResult;
    /** 单控整机配对侧结果 */
    private final LhScheduleResult pairScheduleResult;
    /**
     * 是否按收尾目标上机。
     *
     * <p>该字段在首次上机时固化业务判定，跨日续排不得再读取结果行 {@code isEnd}
     * 作为过程控制状态，避免窗口级最终收尾标记与当前日增量收口语义互相污染。</p>
     */
    private final boolean endingTarget;
    /** 前置成功绑定承接的需求起始业务日；只用于防止重复新开机台，不改变生产班次。 */
    private LocalDate machineDemandStartDate;

    /** 当前日收口后机台预计结束时间 */
    private Date estimatedEndTime;
    /** 已由前置执行完成的最后业务日；后续编排不得再次消费这些日期的产能和需求。 */
    private LocalDate preparedThroughDate;
    /**
     * 独立结构切换前置绑定，后续班次只能续排该绑定，不重复换模或首检。
     */
    private boolean structureSwitchBinding;

    /**
     * 核实本绑定的主侧和配对侧仍保留原结果且机台未换料。
     *
     * @param context 当前资源及结果
     * @return 绑定是否仍可续排
     */
    public boolean isCurrent(LhScheduleContext context) {
        return this.isCurrentSide(context, machineCode, scheduleResult)
                && (!this.hasPairMachine() || this.isCurrentSide(context, pairMachineCode, pairScheduleResult));
    }

    /**
     * 按结果对象身份检查单侧占用，排除已回滚或已换料的机台。
     *
     * @param context 当前资源及结果
     * @param code 运行态机台编号
     * @param result 本绑定原结果
     * @return 当前侧仍有效时为真
     */
    private boolean isCurrentSide(LhScheduleContext context, String code, LhScheduleResult result) {
        MachineScheduleDTO machine = context.getMachineScheduleMap().get(code);
        return machine != null && Objects.equals(machine.getCurrentMaterialCode(), sku.getMaterialCode())
                && result != null && context.getScheduleResultList().stream().anyMatch(row -> row == result);
    }

    /**
     * 判断当前绑定是否由独立结构切换步骤提交。
     *
     * @return 是否由结构切换步骤提交
     */
    public boolean isStructureSwitchBinding() {
        return structureSwitchBinding;
    }

    /**
     * 登记当前绑定的结构切换来源身份。
     *
     * @param value 是否由结构切换步骤提交
     */
    public void setStructureSwitchBinding(boolean value) {
        this.structureSwitchBinding = value;
    }

    /**
     * 读取前置绑定已承接需求的起始业务日。
     * @return 需求生效日；普通新增绑定为空
     */
    public LocalDate getMachineDemandStartDate() {
        return machineDemandStartDate;
    }

    /**
     * 冻结本次成功提交承接的需求日期，后续跨日续排不重新推算。
     * @param machineDemandStartDate 需求生效日
     */
    public void setMachineDemandStartDate(LocalDate machineDemandStartDate) {
        this.machineDemandStartDate = machineDemandStartDate;
    }

    /**
     * 读取前置执行已处理的业务日上界。
     * @return 已处理日期，普通首次新增为空
     */
    public LocalDate getPreparedThroughDate() {
        return preparedThroughDate;
    }

    /**
     * 登记前置执行完成的业务日，数量仍由原结果及统一账本保存。
     * @param date 已完成的业务日
     */
    public void setPreparedThroughDate(LocalDate date) {
        this.preparedThroughDate = date;
    }

    /**
     * 创建跨日在机绑定。
     *
     * @param skuKey SKU业务键
     * @param sku SKU运行态对象
     * @param machineCode 主机台编码
     * @param pairMachineCode 配对侧机台编码
     * @param scheduleResult 主结果
     * @param pairScheduleResult 配对侧结果
     * @param endingTarget 是否按收尾目标上机
     */
    public ActiveMachineBinding(String skuKey,
                                SkuScheduleDTO sku,
                                String machineCode,
                                String pairMachineCode,
                                LhScheduleResult scheduleResult,
                                LhScheduleResult pairScheduleResult,
                                boolean endingTarget) {
        this.skuKey = skuKey;
        this.sku = Objects.requireNonNull(sku, "在机绑定SKU不能为空");
        this.machineCode = machineCode;
        this.pairMachineCode = pairMachineCode;
        this.scheduleResult = Objects.requireNonNull(scheduleResult, "在机绑定结果不能为空");
        this.pairScheduleResult = pairScheduleResult;
        this.endingTarget = endingTarget;
        this.estimatedEndTime = scheduleResult.getSpecEndTime();
    }

    /**
     * 判断当前绑定是否为单控整机双侧结果。
     *
     * @return true-存在配对侧；false-普通机台或单控单边
     */
    public boolean hasPairMachine() {
        return Objects.nonNull(pairScheduleResult);
    }

    public String getSkuKey() {
        return skuKey;
    }

    public SkuScheduleDTO getSku() {
        return sku;
    }

    public String getMachineCode() {
        return machineCode;
    }

    public String getPairMachineCode() {
        return pairMachineCode;
    }

    public LhScheduleResult getScheduleResult() {
        return scheduleResult;
    }

    public LhScheduleResult getPairScheduleResult() {
        return pairScheduleResult;
    }

    public boolean isEndingTarget() {
        return endingTarget;
    }

    public Date getEstimatedEndTime() {
        return estimatedEndTime;
    }

    public void setEstimatedEndTime(Date estimatedEndTime) {
        this.estimatedEndTime = estimatedEndTime;
    }
}
