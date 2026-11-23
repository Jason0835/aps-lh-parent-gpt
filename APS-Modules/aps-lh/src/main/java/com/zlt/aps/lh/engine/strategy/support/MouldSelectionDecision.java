package com.zlt.aps.lh.engine.strategy.support;

import lombok.Getter;
import java.io.Serializable;
import java.util.*;

/**
 * 一次候选动作的完整模具决定，与候选时间轴一起冻结并精确提交。
 *
 * @author APS
 * @date 2026/11/17
 */
@Getter
public final class MouldSelectionDecision implements Serializable {
    /**
     * 序列化版本。
     */
    private static final long serialVersionUID = 1L;
    /**
     * 目标运行侧。
     */
    private final String machineCode;
    /**
     * 目标物料。
     */
    private final String materialCode;
    /**
     * 目标产品状态。
     */
    private final String productStatus;
    /**
     * 实际交替类型。
     */
    private final String actionType;
    /**
     * 动作前完整实际模具组。
     */
    private final List<String> originalMouldCodes;
    /**
     * 动作后完整实际模具组。
     */
    private final List<String> mouldCodes;
    /**
     * 每副模具的偏好来源；保留模具也包含在完整组内。
     */
    private final Map<String, String> sources;
    /**
     * 历史来源计划主键，无历史来源时为空。
     */
    private final Long historicalPlanId;
    /**
     * 资源预检时刻，单位毫秒。
     */
    private final long resourceTime;
    /**
     * 本方案的资源选择及回退原因。
     */
    private final String reason;

    /**
     * 冻结完整组合，防止后续候选重排或资源释放修改已选事实。
     *
     * @param machineCode 机台运行侧
     * @param materialCode 后物料
     * @param productStatus 后物料状态
     * @param actionType 实际动作
     * @param original 动作前完整组
     * @param selected 动作后完整组
     * @param sources 逐副来源
     * @param historicalPlanId 历史计划主键
     * @param resourceTime 资源时刻
     * @param reason 选择原因
     */
    public MouldSelectionDecision(String machineCode, String materialCode, String productStatus,
            String actionType, Collection<String> original, Collection<String> selected,
            Map<String, String> sources, Long historicalPlanId, long resourceTime, String reason) {
        this.machineCode = machineCode;
        this.materialCode = materialCode;
        this.productStatus = productStatus;
        this.actionType = actionType;
        this.originalMouldCodes = Collections.unmodifiableList(new ArrayList<>(original));
        this.mouldCodes = Collections.unmodifiableList(new ArrayList<>(selected));
        this.sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
        this.historicalPlanId = historicalPlanId;
        this.resourceTime = resourceTime;
        this.reason = reason;
    }

    /**
     * 在完整时间轴确认后补充真实资源时刻及此前方案的拒绝原因。
     *
     * @param actualTime 实际切换或恢复时刻
     * @param fallbackReason 前序完整方案的失败说明
     * @return 保留原组合及身份的新决定
     */
    public MouldSelectionDecision atTime(Date actualTime, String fallbackReason) {
        return new MouldSelectionDecision(machineCode, materialCode, productStatus, actionType,
                originalMouldCodes, mouldCodes, sources, historicalPlanId, actualTime.getTime(),
                reason + (fallbackReason.isEmpty() ? "" : "；时间轴回退=" + fallbackReason));
    }

    /**
     * 返回本次实际换入的模具，完整装机数量仍以 mouldCodes 为准。
     *
     * @return 相对原组新增的模具号
     */
    public List<String> getIncomingMouldCodes() {
        List<String> incoming = new ArrayList<>(mouldCodes);
        incoming.removeAll(originalMouldCodes);
        return incoming;
    }

    /**
     * 核对完整候选身份，避免不同产品状态借用相同物料的作用域。
     *
     * @param sku 当前候选物料状态
     * @param machine 当前运行侧
     * @return 物料、状态及运行侧是否一致
     */
    public boolean matches(com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO sku, String machine) {
        return sku != null && this.matches(sku.getMaterialCode(), machine)
                && Objects.equals(productStatus, sku.getProductStatus());
    }

    /**
     * 核对当前调用身份，避免同机台其他物料或状态误用决定。
     *
     * @param material 当前物料
     * @param machine 当前运行侧
     * @return 身份是否一致
     */
    public boolean matches(String material, String machine) {
        return Objects.equals(materialCode, material) && Objects.equals(machineCode, machine);
    }
}
