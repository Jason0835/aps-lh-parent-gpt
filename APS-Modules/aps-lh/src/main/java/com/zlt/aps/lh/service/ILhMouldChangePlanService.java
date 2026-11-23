package com.zlt.aps.lh.service;

import com.ruoyi.common.core.web.domain.AjaxResult;
import com.zlt.aps.lh.api.domain.entity.LhMouldChangePlan;
import com.zlt.aps.lh.api.domain.vo.LhMouldChangePlanVo;
import com.zlt.bill.common.service.IDocService;

import java.util.Date;
import java.util.List;

/**
 * 模具交替计划Service接口
 *
 * @author APS Team
 * @since 2026/04/01 11:
 */
public interface ILhMouldChangePlanService extends IDocService<LhMouldChangePlan> {

    String[] getQueryFormulas();

    /**
     * 根据原始换模计划和关联硫化排程结果，准备导出下机方式及首检备注。
     *
     * @param sourceList 原始换模计划列表
     * @param exportList 待回填导出字段的视图列表
     */
    void prepareExportDisplayFields(List<LhMouldChangePlan> sourceList,
                                    List<LhMouldChangePlanVo> exportList);

    /**
     * 解析模具交替计划最终展示的模具号。
     *
     * <p>方法按计划记录的分厂和排程日期匹配模具号，并将原模具号与匹配结果取并集后回填。</p>
     *
     * @param planList 模具交替计划列表
     * @return 回填最终模具号后的模具交替计划列表
     */
    List<LhMouldChangePlan> resolveMouldCode(List<LhMouldChangePlan> planList);

    /**
     * 按当前下机方式、实际模具和前日计划补齐基础备注，并保留已有业务说明。
     *
     * @param planList 已确定实际模具的交替计划列表，备注按分号完整项去重
     */
    void appendBaseRemarks(List<LhMouldChangePlan> planList);

    /**
     * 用换模计划已确定的模具号同步备注项，保留其余业务说明。
     *
     * @param planList 模具号已经收口的换模计划
     */
    void synchronizeMouldCodeRemarks(List<LhMouldChangePlan> planList);

    /**
     * 刷新指定分厂、排程日期和硫化结果批次的模具号，自动换模保留保存值。
     *
     * @param factoryCode     工厂编码
     * @param scheduleDate    排程日期
     * @param lhResultBatchNo 硫化结果批次号
     */
    void refreshMouldCode(String factoryCode, Date scheduleDate, String lhResultBatchNo);

    /**
     * 按默认业务规则排序模具交替计划，并按关联硫化排程结果补充班次计划量比较值。
     *
     * @param planList 待排序的模具交替计划列表
     * @return 排序后的模具交替计划列表；入参为空时返回空列表
     */
    List<LhMouldChangePlan> sortByDefaultOrder(List<LhMouldChangePlan> planList);

    /**
     * 按默认业务规则排序模具交替计划导出视图。
     *
     * @param planList 待排序的导出视图列表
     * @return 排序后的导出视图列表
     */
    List<LhMouldChangePlanVo> sortVoByDefaultOrder(List<LhMouldChangePlanVo> planList);

    /**
     * 排程发布
     * @param ids 记录ID列表
     * @return 发布结果
     */
    AjaxResult issueSchedule(List<Long> ids);
}
