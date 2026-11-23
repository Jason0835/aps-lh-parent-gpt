package com.zlt.aps.lh.util;

import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.enums.MouldChangeTypeEnum;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 以同批自动排程的实际动作索引保护交替计划模具，不把插单或导入候选当作分配事实。
 *
 * @author APS
 * @date 2026/11/17
 */
@Slf4j
public final class ActualMouldPlanSupport {
    /**
     * 自动排程与计划同事务保存的换模输出记录标题。
     */
    public static final String REGULAR_OUTPUT_TITLE = "自动换模指定输出";

    /**
     * 记录自动计划的稳定身份和指定值，刷新时核对插单覆盖或导入重建。
     *
     * @param plan 已归并并确定指定值的换模计划
     * @return 可按批次对账的计划快照
     */
    public static String regularOutputSnapshot(LhMouldChangePlan plan) {
        return cn.hutool.json.JSONUtil.toJsonStr(Arrays.asList(plan.getOrderNo(), plan.getPlanOrder(),
                plan.getLhMachineCode(), plan.getLeftRightMould(), plan.getBeforeMaterialCode(),
                plan.getAfterMaterialCode(), plan.getProductStatus(), plan.getClassIndex(),
                plan.getPlanDate() == null ? null : cn.hutool.core.date.DateUtil.formatDateTime(plan.getPlanDate()),
                StringUtils.defaultString(plan.getMouldCode())));
    }

    /**
     * 禁止实例化。
     */
    private ActualMouldPlanSupport() {
    }

    /**
     * 判断计划是否为实际换模或换块，纯清洗仍沿原规则处理。
     *
     * @param plan 交替计划
     * @return 是否实际生产切换
     */
    public static boolean isProductionChange(LhMouldChangePlan plan) {
        return plan != null && MouldChangeTypeEnum.containsAnyCode(plan.getChangeMouldType(),
                MouldChangeTypeEnum.REGULAR.getCode(), MouldChangeTypeEnum.TYPE_BLOCK.getCode());
    }

    /**
     * 按精确动作一次建索引并回填；有自动来源但数量或组合有歧义时保留原值，禁止随机改写。
     * 同一动作跨日结果必须拥有相同完整组，L/R 归并仍按原机台及动作范围核对。
     *
     * @param plans 待生成或刷新的计划
     * @param results 同批候选结果
     * @return 已由自动动作保护的计划身份集合
     */
    public static Set<LhMouldChangePlan> apply(List<LhMouldChangePlan> plans, List<LhScheduleResult> results) {
        Map<List<Object>, List<LhScheduleResult>> index = new HashMap<>();
        if (results != null) {
            results.stream().filter(Objects::nonNull)
                    .filter(result -> "0".equals(result.getDataSource()) && "1".equals(result.getIsChangeMould()))
                    .filter(result -> result.getMouldChangeStartTime() != null && ShiftFieldUtil.resolveScheduledQty(result) > 0)
                    .forEach(result -> index.computeIfAbsent(key(result.getFactoryCode(), result.getBatchNo(),
                            result.getScheduleDate(), result.getLhMachineCode(), result.getMaterialCode(),
                            result.getProductStatus(), result.getMouldChangeStartTime(),
                            "1".equals(result.getIsTypeBlock()) ? MouldChangeTypeEnum.TYPE_BLOCK.getCode()
                                    : MouldChangeTypeEnum.REGULAR.getCode()), ignored -> new ArrayList<>()).add(result));
        }
        Set<LhMouldChangePlan> protectedPlans = Collections.newSetFromMap(new IdentityHashMap<>());
        for (LhMouldChangePlan plan : plans) {
            if (!isProductionChange(plan)) {
                continue;
            }
            List<LhScheduleResult> matched = index.get(key(plan.getFactoryCode(), plan.getLhResultBatchNo(),
                    plan.getScheduleDate(), plan.getLhMachineCode(), plan.getAfterMaterialCode(),
                    plan.getProductStatus(), plan.getPlanDate(), plan.getChangeMouldType()));
            if (matched == null || matched.isEmpty()) {
                continue;
            }
            protectedPlans.add(plan);
            List<LinkedHashSet<String>> groups = matched.stream()
                    .map(result -> LhMouldCodeUtil.splitMouldCode(result.getMouldCode())).collect(Collectors.toList());
            boolean valid = !groups.get(0).isEmpty() && groups.stream().allMatch(groups.get(0)::equals);
            for (int indexNumber = 0; indexNumber < matched.size(); indexNumber++) {
                Integer required = matched.get(indexNumber).getMouldQty();
                valid &= required != null && required > 0 && required == groups.get(indexNumber).size();
            }
            if (valid) {
                plan.setMouldCode(LhMouldCodeUtil.joinMouldCode(groups.get(0)));
            } else {
                log.warn("交替计划实际模具关联有歧义，保留原值并跳过推算, factoryCode: {}, batchNo: {}, machineCode: {}, "
                                + "materialCode: {}, productStatus: {}, actionTime: {}, matchedCount: {}",
                        plan.getFactoryCode(), plan.getLhResultBatchNo(), plan.getLhMachineCode(), plan.getAfterMaterialCode(),
                        plan.getProductStatus(), plan.getPlanDate(), matched.size());
            }
        }
        return protectedPlans;
    }

    /**
     * 构造完整动作身份，避免不同批次、运行侧、状态或同机多次切换串号。
     *
     * @param factory 工厂
     * @param batch 批次
     * @param scheduleDate 保存日期
     * @param machine 运行侧
     * @param material 后物料
     * @param status 产品状态
     * @param actionTime 实际切换时刻
     * @param actionType 实际动作类型
     * @return 具有值相等语义的键
     */
    private static List<Object> key(String factory, String batch, Date scheduleDate, String machine,
            String material, String status, Date actionTime, String actionType) {
        return Arrays.asList(factory, batch, scheduleDate == null ? null : LhScheduleTimeUtil.clearTime(scheduleDate),
                machine, material, StringUtils.defaultIfBlank(status, "S"), actionTime, actionType);
    }
}
