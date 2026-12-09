package com.zlt.aps.lh.api.domain.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.google.common.collect.Lists;
import com.ruoyi.common.core.annotation.Excel;
import com.ruoyi.common.core.web.domain.BaseEntity;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.apache.commons.lang3.StringUtils;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

/**
 * 硫化排程结果实体类
 *
 * @author 自动生成
 * @date 2026-03-23
 */
@ApiModel(value = "硫化排程结果对象", description = "硫化排程结果表实体对象")
@Data
@TableName(value = "T_LH_SCHEDULE_RESULT")
public class LhScheduleResult extends BaseEntity implements Serializable {

    private static final long serialVersionUID = 1L;


    /**
     * 分厂编号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.factoryCode")
    @ApiModelProperty(value = "分厂编号", name = "factoryCode")
    @TableField(value = "FACTORY_CODE")
    private String factoryCode;

    /**
     * 批次号（规则：LHPC+年月日+3位流水号）
     */
    @Excel(name = "ui.data.column.lhScheduleResult.batchNo")
    @ApiModelProperty(value = "批次号", name = "batchNo")
    @TableField(value = "BATCH_NO")
    private String batchNo;

    /**
     * 唯一工单号（规则：LHGD+年月日+3位流水号）
     */
    @Excel(name = "ui.data.column.lhScheduleResult.orderNo")
    @ApiModelProperty(value = "唯一工单号", name = "orderNo")
    @TableField(value = "ORDER_NO")
    private String orderNo;

    /**
     * 硫化机台编号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.lhMachineCode")
    @ApiModelProperty(value = "硫化机台编号", name = "lhMachineCode")
    @TableField(value = "LH_MACHINE_CODE")
    private String lhMachineCode;

    /**
     * 左右模（L:左模；R:右模；LR:双模）
     */
    @Excel(name = "ui.data.column.lhScheduleResult.leftRightMould")
    @ApiModelProperty(value = "左右模", name = "leftRightMould")
    @TableField(value = "LEFT_RIGHT_MOULD")
    private String leftRightMould;

    /**
     * 硫化机台名称
     */
    @Excel(name = "ui.data.column.lhScheduleResult.lhMachineName")
    @ApiModelProperty(value = "硫化机台名称", name = "lhMachineName")
    @TableField(value = "LH_MACHINE_NAME")
    private String lhMachineName;

    /**
     * 物料编号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.materialCode")
    @ApiModelProperty(value = "物料编号", name = "materialCode")
    @TableField(value = "MATERIAL_CODE")
    private String materialCode;

    /**
     * 规格代码
     */
    @Excel(name = "ui.data.column.lhScheduleResult.specCode")
    @ApiModelProperty(value = "规格代码", name = "specCode")
    @TableField(value = "SPEC_CODE")
    private String specCode;

    /**
     * 胎胚代码
     */
    @Excel(name = "ui.data.column.lhScheduleResult.embryoCode")
    @ApiModelProperty(value = "胎胚代码", name = "embryoCode")
    @TableField(value = "EMBRYO_CODE")
    private String embryoCode;

    /**
     * 产品结构
     */
    @Excel(name = "ui.data.column.lhScheduleResult.structureName")
    @ApiModelProperty(value = "产品结构", name = "structureName")
    @TableField(value = "STRUCTURE_NAME")
    private String structureName;

    /**
     * 物料描述
     */
    @Excel(name = "ui.data.column.lhScheduleResult.materialDesc")
    @ApiModelProperty(value = "物料描述", name = "materialDesc")
    @TableField(value = "MATERIAL_DESC")
    private String materialDesc;

    /**
     * 主物料(胎胚描述)
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mainMaterialDesc")
    @ApiModelProperty(value = "胎胚描述", name = "mainMaterialDesc")
    @TableField(value = "MAIN_MATERIAL_DESC")
    private String mainMaterialDesc;

    /**
     * 胎胚库存
     */
    @Excel(name = "ui.data.column.lhScheduleResult.embryoStock")
    @ApiModelProperty(value = "胎胚库存", name = "embryoStock")
    @TableField(value = "EMBRYO_STOCK")
    private Integer embryoStock;

    /**
     * 规格描述信息
     */
    @Excel(name = "ui.data.column.lhScheduleResult.specDesc")
    @ApiModelProperty(value = "规格描述信息", name = "specDesc")
    @TableField(value = "SPEC_DESC")
    private String specDesc;

    /**
     * 硫化时长 单位：秒
     */
    @Excel(name = "ui.data.column.lhScheduleResult.lhTime")
    @ApiModelProperty(value = "硫化时长（秒）", name = "lhTime")
    @TableField(value = "LH_TIME")
    private Integer lhTime;

    /**
     * 日计划数量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.dailyPlanQty")
    @ApiModelProperty(value = "日计划数量", name = "dailyPlanQty")
    @TableField(value = "DAILY_PLAN_QTY")
    private Integer dailyPlanQty;

    /**
     * 排程日期
     */
    @Excel(name = "ui.data.column.lhScheduleResult.scheduleDate")
    @JsonFormat(pattern = "yyyy-MM-dd")
    @ApiModelProperty(value = "排程日期", name = "scheduleDate")
    @TableField(value = "SCHEDULE_DATE")
    private Date scheduleDate;

    /**
     * 规格结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.specEndTime")
    @ApiModelProperty(value = "规格结束时间", name = "specEndTime")
    @TableField(value = "SPEC_END_TIME")
    private Date specEndTime;

    /**
     * 保养开始时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.maintenanceStartTime")
    @ApiModelProperty(value = "保养开始时间", name = "maintenanceStartTime")
    @TableField(value = "MAINTENANCE_START_TIME")
    private Date maintenanceStartTime;

    /**
     * 保养结束时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.maintenanceEndTime")
    @ApiModelProperty(value = "保养结束时间", name = "maintenanceEndTime")
    @TableField(value = "MAINTENANCE_END_TIME")
    private Date maintenanceEndTime;

    /**
     * 设备停机开始时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.shutdownStartTime")
    @ApiModelProperty(value = "设备停机开始时间", name = "shutdownStartTime")
    @TableField(value = "SHUTDOWN_START_TIME")
    private Date shutdownStartTime;

    /**
     * 设备停机结束时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.shutdownEndTime")
    @ApiModelProperty(value = "设备停机结束时间", name = "shutdownEndTime")
    @TableField(value = "SHUTDOWN_END_TIME")
    private Date shutdownEndTime;

    /**
     * 清洗开始时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.cleaningStartTime")
    @ApiModelProperty(value = "清洗开始时间", name = "cleaningStartTime")
    @TableField(value = "CLEANING_START_TIME")
    private Date cleaningStartTime;

    /**
     * 清洗结束时间
     */
    @Excel(name = "ui.data.column.lhScheduleResult.cleaningEndTime")
    @ApiModelProperty(value = "清洗结束时间", name = "cleaningEndTime")
    @TableField(value = "CLEANING_END_TIME")
    private Date cleaningEndTime;

    /**
     * 生产状态:0-未生产；1-生产中；2-生产完成
     */
    @Excel(name = "ui.data.column.lhScheduleResult.productionStatus")
    @ApiModelProperty(value = "生产状态:0-未生产；1-生产中；2-生产完成", name = "productionStatus")
    @TableField(value = "PRODUCTION_STATUS")
    private String productionStatus;

    /**
     * 1班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class1PlanQty")
    @ApiModelProperty(value = "1班计划量", name = "class1PlanQty")
    @TableField(value = "CLASS1_PLAN_QTY")
    private Integer class1PlanQty;

    /**
     * 1班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class1StartTime")
    @ApiModelProperty(value = "1班计划开始时间", name = "class1StartTime")
    @TableField(value = "CLASS1_START_TIME")
    private Date class1StartTime;

    /**
     * 1班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class1EndTime")
    @ApiModelProperty(value = "1班计划结束时间", name = "class1EndTime")
    @TableField(value = "CLASS1_END_TIME")
    private Date class1EndTime;

    /**
     * 1班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class1Analysis")
    @ApiModelProperty(value = "1班原因分析", name = "class1Analysis")
    @TableField(value = "CLASS1_ANALYSIS")
    private String class1Analysis;

    /**
     * 1班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class1FinishQty")
    @ApiModelProperty(value = "1班完成量", name = "class1FinishQty")
    @TableField(value = "CLASS1_FINISH_QTY")
    private Integer class1FinishQty;

    /**
     * 2班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class2PlanQty")
    @ApiModelProperty(value = "2班计划量", name = "class2PlanQty")
    @TableField(value = "CLASS2_PLAN_QTY")
    private Integer class2PlanQty;

    /**
     * 2班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class2StartTime")
    @ApiModelProperty(value = "2班计划开始时间", name = "class2StartTime")
    @TableField(value = "CLASS2_START_TIME")
    private Date class2StartTime;

    /**
     * 2班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class2EndTime")
    @ApiModelProperty(value = "2班计划结束时间", name = "class2EndTime")
    @TableField(value = "CLASS2_END_TIME")
    private Date class2EndTime;

    /**
     * 2班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class2Analysis")
    @ApiModelProperty(value = "2班原因分析", name = "class2Analysis")
    @TableField(value = "CLASS2_ANALYSIS")
    private String class2Analysis;

    /**
     * 2班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class2FinishQty")
    @ApiModelProperty(value = "2班完成量", name = "class2FinishQty")
    @TableField(value = "CLASS2_FINISH_QTY")
    private Integer class2FinishQty;

    /**
     * 3班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class3PlanQty")
    @ApiModelProperty(value = "3班计划量", name = "class3PlanQty")
    @TableField(value = "CLASS3_PLAN_QTY")
    private Integer class3PlanQty;

    /**
     * 3班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class3StartTime")
    @ApiModelProperty(value = "3班计划开始时间", name = "class3StartTime")
    @TableField(value = "CLASS3_START_TIME")
    private Date class3StartTime;

    /**
     * 3班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class3EndTime")
    @ApiModelProperty(value = "3班计划结束时间", name = "class3EndTime")
    @TableField(value = "CLASS3_END_TIME")
    private Date class3EndTime;

    /**
     * 3班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class3Analysis")
    @ApiModelProperty(value = "3班原因分析", name = "class3Analysis")
    @TableField(value = "CLASS3_ANALYSIS")
    private String class3Analysis;

    /**
     * 3班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class3FinishQty")
    @ApiModelProperty(value = "3班完成量", name = "class3FinishQty")
    @TableField(value = "CLASS3_FINISH_QTY")
    private Integer class3FinishQty;

    /**
     * 4班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class4PlanQty")
    @ApiModelProperty(value = "4班计划量", name = "class4PlanQty")
    @TableField(value = "CLASS4_PLAN_QTY")
    private Integer class4PlanQty;

    /**
     * 4班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class4StartTime")
    @ApiModelProperty(value = "4班计划开始时间", name = "class4StartTime")
    @TableField(value = "CLASS4_START_TIME")
    private Date class4StartTime;

    /**
     * 4班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class4EndTime")
    @ApiModelProperty(value = "4班计划结束时间", name = "class4EndTime")
    @TableField(value = "CLASS4_END_TIME")
    private Date class4EndTime;

    /**
     * 4班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class4Analysis")
    @ApiModelProperty(value = "4班原因分析", name = "class4Analysis")
    @TableField(value = "CLASS4_ANALYSIS")
    private String class4Analysis;

    /**
     * 4班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class4FinishQty")
    @ApiModelProperty(value = "4班完成量", name = "class4FinishQty")
    @TableField(value = "CLASS4_FINISH_QTY")
    private Integer class4FinishQty;

    /**
     * 5班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class5PlanQty")
    @ApiModelProperty(value = "5班计划量", name = "class5PlanQty")
    @TableField(value = "CLASS5_PLAN_QTY")
    private Integer class5PlanQty;

    /**
     * 5班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class5StartTime")
    @ApiModelProperty(value = "5班计划开始时间", name = "class5StartTime")
    @TableField(value = "CLASS5_START_TIME")
    private Date class5StartTime;

    /**
     * 5班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class5EndTime")
    @ApiModelProperty(value = "5班计划结束时间", name = "class5EndTime")
    @TableField(value = "CLASS5_END_TIME")
    private Date class5EndTime;

    /**
     * 5班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class5Analysis")
    @ApiModelProperty(value = "5班原因分析", name = "class5Analysis")
    @TableField(value = "CLASS5_ANALYSIS")
    private String class5Analysis;

    /**
     * 5班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class5FinishQty")
    @ApiModelProperty(value = "5班完成量", name = "class5FinishQty")
    @TableField(value = "CLASS5_FINISH_QTY")
    private Integer class5FinishQty;

    /**
     * 6班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class6PlanQty")
    @ApiModelProperty(value = "6班计划量", name = "class6PlanQty")
    @TableField(value = "CLASS6_PLAN_QTY")
    private Integer class6PlanQty;

    /**
     * 6班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class6StartTime")
    @ApiModelProperty(value = "6班计划开始时间", name = "class6StartTime")
    @TableField(value = "CLASS6_START_TIME")
    private Date class6StartTime;

    /**
     * 6班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class6EndTime")
    @ApiModelProperty(value = "6班计划结束时间", name = "class6EndTime")
    @TableField(value = "CLASS6_END_TIME")
    private Date class6EndTime;

    /**
     * 6班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class6Analysis")
    @ApiModelProperty(value = "6班原因分析", name = "class6Analysis")
    @TableField(value = "CLASS6_ANALYSIS")
    private String class6Analysis;

    /**
     * 6班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class6FinishQty")
    @ApiModelProperty(value = "6班完成量", name = "class6FinishQty")
    @TableField(value = "CLASS6_FINISH_QTY")
    private Integer class6FinishQty;

    /**
     * 7班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class7PlanQty")
    @ApiModelProperty(value = "7班计划量", name = "class7PlanQty")
    @TableField(value = "CLASS7_PLAN_QTY")
    private Integer class7PlanQty;

    /**
     * 7班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class7StartTime")
    @ApiModelProperty(value = "7班计划开始时间", name = "class7StartTime")
    @TableField(value = "CLASS7_START_TIME")
    private Date class7StartTime;

    /**
     * 7班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class7EndTime")
    @ApiModelProperty(value = "7班计划结束时间", name = "class7EndTime")
    @TableField(value = "CLASS7_END_TIME")
    private Date class7EndTime;

    /**
     * 7班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class7Analysis")
    @ApiModelProperty(value = "7班原因分析", name = "class7Analysis")
    @TableField(value = "CLASS7_ANALYSIS")
    private String class7Analysis;

    /**
     * 7班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class7FinishQty")
    @ApiModelProperty(value = "7班完成量", name = "class7FinishQty")
    @TableField(value = "CLASS7_FINISH_QTY")
    private Integer class7FinishQty;

    /**
     * 8班计划量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class8PlanQty")
    @ApiModelProperty(value = "8班计划量", name = "class8PlanQty")
    @TableField(value = "CLASS8_PLAN_QTY")
    private Integer class8PlanQty;

    /**
     * 8班计划开始时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class8StartTime")
    @ApiModelProperty(value = "8班计划开始时间", name = "class8StartTime")
    @TableField(value = "CLASS8_START_TIME")
    private Date class8StartTime;

    /**
     * 8班计划结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.class8EndTime")
    @ApiModelProperty(value = "8班计划结束时间", name = "class8EndTime")
    @TableField(value = "CLASS8_END_TIME")
    private Date class8EndTime;

    /**
     * 8班原因分析
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class8Analysis")
    @ApiModelProperty(value = "8班原因分析", name = "class8Analysis")
    @TableField(value = "CLASS8_ANALYSIS")
    private String class8Analysis;

    /**
     * 8班完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class8FinishQty")
    @ApiModelProperty(value = "8班完成量", name = "class8FinishQty")
    @TableField(value = "CLASS8_FINISH_QTY")
    private Integer class8FinishQty;


    /**
     * 1班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制；无计划量班次为空。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class1IsEnd")
    @ApiModelProperty(value = "1班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class1IsEnd")
    @TableField(value = "CLASS1_IS_END")
    private String class1IsEnd;

    /**
     * 2班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class2IsEnd")
    @ApiModelProperty(value = "2班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class2IsEnd")
    @TableField(value = "CLASS2_IS_END")
    private String class2IsEnd;

    /**
     * 3班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class3IsEnd")
    @ApiModelProperty(value = "3班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class3IsEnd")
    @TableField(value = "CLASS3_IS_END")
    private String class3IsEnd;

    /**
     * 4班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class4IsEnd")
    @ApiModelProperty(value = "4班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class4IsEnd")
    @TableField(value = "CLASS4_IS_END")
    private String class4IsEnd;

    /**
     * 5班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class5IsEnd")
    @ApiModelProperty(value = "5班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class5IsEnd")
    @TableField(value = "CLASS5_IS_END")
    private String class5IsEnd;

    /**
     * 6班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class6IsEnd")
    @ApiModelProperty(value = "6班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class6IsEnd")
    @TableField(value = "CLASS6_IS_END")
    private String class6IsEnd;

    /**
     * 7班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class7IsEnd")
    @ApiModelProperty(value = "7班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class7IsEnd")
    @TableField(value = "CLASS7_IS_END")
    private String class7IsEnd;

    /**
     * 8班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制
     */
    @Excel(name = "ui.data.column.lhScheduleResult.class8IsEnd")
    @ApiModelProperty(value = "8班排产状态标记：0-正规正常，1-正规收尾，2-量试，3-试验/试制", name = "class8IsEnd")
    @TableField(value = "CLASS8_IS_END")
    private String class8IsEnd;


    /**
     * 是否交期，0--否，1--是
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isDelivery")
    @ApiModelProperty(value = "是否交期，0--否，1--是", name = "isDelivery")
    @TableField(value = "IS_DELIVERY")
    private String isDelivery;

    /**
     * 是否发布，0-未发布，1-已发布，2-发布失败，3-超时失败，4-待发布
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isRelease")
    @ApiModelProperty(value = "是否发布，0-未发布，1-已发布，2-发布失败，3-超时失败，4-待发布", name = "isRelease")
    @TableField(value = "IS_RELEASE")
    private String isRelease;

    /**
     * 发布成功计数器
     */
    @Excel(name = "ui.data.column.lhScheduleResult.publishSuccessCount")
    @ApiModelProperty(value = "发布成功计数器", name = "publishSuccessCount")
    @TableField(value = "PUBLISH_SUCCESS_COUNT")
    private BigDecimal publishSuccessCount;

    /**
     * 保留最新的一次发布成功时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.newestPublishTime")
    @ApiModelProperty(value = "最新发布成功时间", name = "newestPublishTime")
    @TableField(value = "NEWEST_PUBLISH_TIME")
    private Date newestPublishTime;

    /**
     * 数据来源：0 自动排程；1 插单；2 导入
     */
    @Excel(name = "ui.data.column.lhScheduleResult.dataSource")
    @ApiModelProperty(value = "数据来源：0 自动排程；1 插单；2 导入", name = "dataSource")
    @TableField(value = "DATA_SOURCE")
    private String dataSource;

    /**
     * 使用模数
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mouldQty")
    @ApiModelProperty(value = "使用模数", name = "mouldQty")
    @TableField(value = "MOULD_QTY")
    private Integer mouldQty;

    /**
     * 单班硫化量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.singleMouldShiftQty")
    @ApiModelProperty(value = "单班硫化量", name = "singleMouldShiftQty")
    @TableField(value = "SINGLE_MOULD_SHIFT_QTY")
    private Integer singleMouldShiftQty;

    /**
     * 模具信息 JSON字符串
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mouldInfo")
    @ApiModelProperty(value = "模具信息 JSON字符串", name = "mouldInfo")
    @TableField(value = "MOULD_INFO")
    private String mouldInfo;

    /**
     * 硫化方式
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mouldMethod")
    @ApiModelProperty(value = "硫化方式", name = "mouldMethod")
    @TableField(value = "MOULD_METHOD")
    private String mouldMethod;

    /**
     * 施工阶段 00 无工艺 01 试制 02 量试 03 正式
     */
    @Excel(name = "ui.data.column.lhScheduleResult.constructionStage", dictType = "biz_construction_stage")
    @ApiModelProperty(value = "施工阶段 00 无工艺 01 试制 02 量试 03 正式", name = "constructionStage")
    @TableField(value = "CONSTRUCTION_STAGE")
    private String constructionStage;

    /**
     * 产品状态
     */
//    @Excel(name = "ui.data.column.lhScheduleResult.constructionStage", dictType = "biz_construction_stage")
    @ApiModelProperty(value = "产品状态 X 试验示方 T 量试示方 S 正规示方", name = "changedTrialStatus")
    @TableField(value = "CHANGED_TRIAL_STATUS")
    private String changedTrialStatus;

    /**
     * 制造示方书号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.embryoNo")
    @ApiModelProperty(value = "制造示方书号", name = "embryoNo")
    @TableField(value = "EMBRYO_NO")
    private String embryoNo;

    /**
     * 文字示方书号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.textNo")
    @ApiModelProperty(value = "文字示方书号", name = "textNo")
    @TableField(value = "TEXT_NO")
    private String textNo;

    /**
     * 硫化示方书号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.lhNo")
    @ApiModelProperty(value = "硫化示方书号", name = "lhNo")
    @TableField(value = "LH_NO")
    private String lhNo;

    /**
     * 月计划需求版本
     */
    @Excel(name = "ui.data.column.lhScheduleResult.monthPlanVersion")
    @ApiModelProperty(value = "月计划需求版本", name = "monthPlanVersion")
    @TableField(value = "MONTH_PLAN_VERSION")
    private String monthPlanVersion;

    /**
     * 机台排序号
     */
    @Excel(name = "ui.data.column.lhScheduleResult.machineOrder")
    @ApiModelProperty(value = "机台排序号", name = "machineOrder")
    @TableField(value = "MACHINE_ORDER")
    private Integer machineOrder;

    /**
     * 是否试制量试
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isTrial")
    @ApiModelProperty(value = "是否试制量试", name = "isTrial")
    @TableField(value = "IS_TRIAL")
    private String isTrial;

    /**
     * 实际排程日期
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.realScheduleDate")
    @ApiModelProperty(value = "实际排程日期", name = "realScheduleDate")
    @TableField(value = "REAL_SCHEDULE_DATE")
    private Date realScheduleDate;

    /**
     * T日规格结束时间
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.tdaySpecEndTime")
    @ApiModelProperty(value = "T日规格结束时间", name = "tdaySpecEndTime")
    @TableField(value = "TDAY_SPEC_END_TIME")
    private Date tdaySpecEndTime;

    /**
     * 是否首排
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isFirst")
    @ApiModelProperty(value = "是否首排", name = "isFirst")
    @TableField(value = "IS_FIRST")
    private String isFirst;

    /**
     * 硫化余量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mouldSurplusQty")
    @ApiModelProperty(value = "硫化余量", name = "mouldSurplusQty")
    @TableField(value = "MOULD_SURPLUS_QTY")
    private Integer mouldSurplusQty;

    /**
     * 是否收尾
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isEnd", dictType = "biz_end_type")
    @ApiModelProperty(value = "是否收尾", name = "isEnd")
    @TableField(value = "IS_END")
    private String isEnd;

    /**
     * 月计划排产版本
     */
    @Excel(name = "ui.data.column.lhScheduleResult.productionVersion")
    @ApiModelProperty(value = "月计划排产版本", name = "productionVersion")
    @TableField(value = "PRODUCTION_VERSION")
    private String productionVersion;

    /**
     * 模具号 多个以逗号分隔
     */
    @Excel(name = "ui.data.column.lhScheduleResult.mouldCode")
    @ApiModelProperty(value = "模具号 多个以逗号分隔", name = "mouldCode")
    @TableField(value = "MOULD_CODE")
    private String mouldCode;

    /**
     * 是否含特殊材料
     */
    @Excel(name = "ui.data.column.lhScheduleResult.hasSpecialMaterial", dictType = "biz_yes_no")
    @ApiModelProperty(value = "是否含特殊材料", name = "hasSpecialMaterial")
    @TableField(value = "HAS_SPECIAL_MATERIAL")
    private String hasSpecialMaterial;

    /**
     * 是否拆分
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isSplit")
    @ApiModelProperty(value = "是否拆分", name = "isSplit")
    @TableField(value = "IS_SPLIT")
    private String isSplit;

    /**
     * 排程顺序
     */
    @Excel(name = "ui.data.column.lhScheduleResult.scheduleOrder")
    @ApiModelProperty(value = "排程顺序", name = "scheduleOrder")
    @TableField(value = "SCHEDULE_ORDER")
    private String scheduleOrder;

    /**
     * 排程类型 01-续作 02-新增 03-换活字块
     */
    @Excel(name = "ui.data.column.lhScheduleResult.scheduleType")
    @ApiModelProperty(value = "排程类型 01-续作 02-新增 03-换活字块", name = "scheduleType")
    @TableField(value = "SCHEDULE_TYPE")
    private String scheduleType;

    /**
     * 排程结果的业务来源场景，编码01至08；未知来源使用08，不参与排程决策。
     */
    @ApiModelProperty(value = "场景类型：01续作、02换活字块、03历史交替计划、04结构切换、05普通完全新增、06续作新增、07换活字块新增、08其他",
        name = "sceneType", readOnly = true)
    @EqualsAndHashCode.Exclude
    @TableField(value = "SCENE_TYPE", insertStrategy = FieldStrategy.NOT_NULL, updateStrategy = FieldStrategy.NOT_NULL)
    private String sceneType;

    /**
     * 是否换模
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isChangeMould")
    @ApiModelProperty(value = "是否换模", name = "isChangeMould")
    @TableField(value = "IS_CHANGE_MOULD")
    private String isChangeMould;

    /**
     * 总计划数量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.totalDailyPlanQty")
    @ApiModelProperty(value = "总计划数量", name = "totalDailyPlanQty")
    @TableField(value = "TOTAL_DAILY_PLAN_QTY")
    private Integer totalDailyPlanQty;


    /**
     * 是否换活字块
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isTypeBlock")
    @ApiModelProperty(value = "是否换活字块", name = "isTypeBlock")
    @TableField(value = "IS_TYPE_BLOCK")
    private String isTypeBlock;


    /**
     * 产品状态（来自月计划）
     */
    @Excel(name = "ui.data.column.lhScheduleResult.productStatus", dictType = "lh_trial_status")
    @ApiModelProperty(value = "产品状态", name = "productStatus")
    @TableField(value = "PRODUCT_STATUS")
    private String productStatus;


    /**
     * 1班硫化示方书号
     */
    @ApiModelProperty(value = "1班硫化示方书号", name = "class1LhNo")
    @TableField(value = "CLASS1_LH_NO")
    private String class1LhNo;

    /**
     * 1班硫化示方书类型
     */
    @ApiModelProperty(value = "1班硫化示方书类型", name = "class1LhType")
    @TableField(value = "CLASS1_LH_TYPE")
    private String class1LhType;

    /**
     * 2班硫化示方书号
     */
    @ApiModelProperty(value = "2班硫化示方书号", name = "class2LhNo")
    @TableField(value = "CLASS2_LH_NO")
    private String class2LhNo;

    /**
     * 2班硫化示方书类型
     */
    @ApiModelProperty(value = "2班硫化示方书类型", name = "class2LhType")
    @TableField(value = "CLASS2_LH_TYPE")
    private String class2LhType;

    /**
     * 3班硫化示方书号
     */
    @ApiModelProperty(value = "3班硫化示方书号", name = "class3LhNo")
    @TableField(value = "CLASS3_LH_NO")
    private String class3LhNo;

    /**
     * 3班硫化示方书类型
     */
    @ApiModelProperty(value = "3班硫化示方书类型", name = "class3LhType")
    @TableField(value = "CLASS3_LH_TYPE")
    private String class3LhType;

    /**
     * 4班硫化示方书号
     */
    @ApiModelProperty(value = "4班硫化示方书号", name = "class4LhNo")
    @TableField(value = "CLASS4_LH_NO")
    private String class4LhNo;

    /**
     * 4班硫化示方书类型
     */
    @ApiModelProperty(value = "4班硫化示方书类型", name = "class4LhType")
    @TableField(value = "CLASS4_LH_TYPE")
    private String class4LhType;

    /**
     * 5班硫化示方书号
     */
    @ApiModelProperty(value = "5班硫化示方书号", name = "class5LhNo")
    @TableField(value = "CLASS5_LH_NO")
    private String class5LhNo;

    /**
     * 5班硫化示方书类型
     */
    @ApiModelProperty(value = "5班硫化示方书类型", name = "class5LhType")
    @TableField(value = "CLASS5_LH_TYPE")
    private String class5LhType;

    /**
     * 6班硫化示方书号
     */
    @ApiModelProperty(value = "6班硫化示方书号", name = "class6LhNo")
    @TableField(value = "CLASS6_LH_NO")
    private String class6LhNo;

    /**
     * 6班硫化示方书类型
     */
    @ApiModelProperty(value = "6班硫化示方书类型", name = "class6LhType")
    @TableField(value = "CLASS6_LH_TYPE")
    private String class6LhType;

    /**
     * 7班硫化示方书号
     */
    @ApiModelProperty(value = "7班硫化示方书号", name = "class7LhNo")
    @TableField(value = "CLASS7_LH_NO")
    private String class7LhNo;

    /**
     * 7班硫化示方书类型
     */
    @ApiModelProperty(value = "7班硫化示方书类型", name = "class7LhType")
    @TableField(value = "CLASS7_LH_TYPE")
    private String class7LhType;

    /**
     * 8班硫化示方书号
     */
    @ApiModelProperty(value = "8班硫化示方书号", name = "class8LhNo")
    @TableField(value = "CLASS8_LH_NO")
    private String class8LhNo;

    /**
     * 8班硫化示方书类型
     */
    @ApiModelProperty(value = "8班硫化示方书类型", name = "class8LhType")
    @TableField(value = "CLASS8_LH_TYPE")
    private String class8LhType;

    /**
     * 删除标识（0未删除；1已删除）
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isDelete")
    @ApiModelProperty(value = "删除标识（0未删除；1已删除）", name = "isDelete")
    @TableField(value = "IS_DELETE")
    private Integer isDelete;

    /**
     * 真实换模开始时间，用于本次排程运行期生成换模计划
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @Excel(name = "ui.data.column.lhScheduleResult.mouldChangeStartTime")
    @ApiModelProperty(value = "换模开始时间", name = "mouldChangeStartTime")
    @TableField(value = "MOULD_CHANGE_START_TIME")
    private Date mouldChangeStartTime;

    /**
     * T~T+2日计划量，多个以逗号分隔，来源于月计划 dayN
     */
    @Excel(name = "ui.data.column.lhScheduleResult.dayNRange")
    @ApiModelProperty(value = "T~T+2日计划量，多个以逗号分隔", name = "dayNRange")
    @TableField(value = "DAY_N_RANGE")
    private String dayNRange;

    /**
     * 月初至 T-1 日累计欠产量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.shortageQty")
    @ApiModelProperty(value = "月初至 T-1 日累计欠产量", name = "shortageQty")
    @TableField(value = "SHORTAGE_QTY")
    private Integer shortageQty;

    /**
     * 月累计已完成量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.totalFinishQty")
    @ApiModelProperty(value = "月累计已完成量", name = "totalFinishQty")
    @TableField(value = "TOTAL_FINISH_QTY")
    private Integer totalFinishQty;


    /**
     * 日标准产量
     */
    @Excel(name = "ui.data.column.lhScheduleResult.standardCapacity")
    @ApiModelProperty(value = "日标准产量", name = "standardCapacity")
    @TableField(value = "STANDARD_CAPACITY")
    private Integer standardCapacity;

    /**
     * SKU 提前生产标识 0-否 1-是（默认 0）。
     * <p>仅 {@code NewSpecProductionStrategy} 新增（02）结果在命中
     * {@code EarlyProductionDecision.earlyProduction && allowed} 时回写为 1，
     * 与提前生产备注 [结构切换]/[结构收尾] 同源；
     * 续作（01）、换活字块（03）、滚动继承结果一律为 0。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isEarlyProduction", dictType = "biz_yes_no")
    @ApiModelProperty(value = "SKU 提前生产标识 0-否 1-是", name = "isEarlyProduction")
    @TableField(value = "IS_EARLY_PRODUCTION")
    private String isEarlyProduction;


    /**
     * SKU 排序名次。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.skuSortRank")
    @ApiModelProperty(value = "SKU排序名次", name = "skuSortRank")
    @TableField(value = "SKU_SORT_RANK")
    private Integer skuSortRank;

    /**
     * SKU 排序描述。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.skuSortDesc")
    @ApiModelProperty(value = "SKU排序描述", name = "skuSortDesc")
    @TableField(value = "SKU_SORT_DESC")
    private String skuSortDesc;

    /**
     * 最早胎胚可供硫化时间。
     * <p>直接取排程上下文按结构加载的既有计算结果，无配置时保持为空。</p>
     */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    @ApiModelProperty(value = "最早胎胚可供硫化时间", name = "earliestEmbryoAvailableTime")
    @TableField(value = "EARLIEST_EMBRYO_AVAILABLE_TIME")
    private Date earliestEmbryoAvailableTime;

    /**
     * 轮到当前 SKU 选机时，实际命中机台在排程窗口内的前序 SKU 实时收尾明细。
     * <p>格式示例：{@code SKU1=2026-08-20 10:00:00,SKU2=2026-08-20 18:00:00}。</p>
     */
    @ApiModelProperty(value = "实时机台收尾时间", name = "realtimeMachineEndingInfo")
    @TableField(value = "REALTIME_MACHINE_ENDING_INFO")
    private String realtimeMachineEndingInfo;

    /**
     * 新增选机前排程窗口各班次已经落地的总计划量。
     * <p>格式：{@code c1=2000,c2=3000,...}。</p>
     */
    @ApiModelProperty(value = "实时班次总计划量", name = "realtimeShiftTotalPlanQty")
    @TableField(value = "REALTIME_SHIFT_TOTAL_PLAN_QTY")
    private String realtimeShiftTotalPlanQty;

    /**
     * 新增选机前排程窗口各班次已经正式占用的换模/换活字块次数。
     * <p>格式：{@code c1=1,c2=2,...}。</p>
     */
    @ApiModelProperty(value = "实时班次换模/换活字块次数", name = "realtimeShiftChangeoverCount")
    @TableField(value = "REALTIME_SHIFT_CHANGEOVER_COUNT")
    private String realtimeShiftChangeoverCount;

    /**
     * 按时间下机选定错班节点时实际使用的窗口三日换模次数快照，未进入判断时为空。
     * <p>格式：T=早班,中班,全天 T+1=早班,中班,全天 T+2=早班,中班,全天；全天为早班加中班。</p>
     */
    @ApiModelProperty(value = "按时间下机实时换模次数", name = "timedOffMouldChangeCount")
    @TableField(value = "TIMED_OFF_MOULD_CHANGE_COUNT")
    private String timedOffMouldChangeCount;

    /**
     * 新增选机前当前结构按排程班次已经占用的物理硫化机台数。
     * <p>格式：{@code c1=1,c2=2,...,c8=2}，单控 L/R 按物理整机去重。</p>
     */
    @ApiModelProperty(value = "实时结构已排硫化机台数", name = "realtimeStructureScheduledMachineCount")
    @TableField(value = "REALTIME_STRUCTURE_SCHEDULED_MACHINE_COUNT")
    private String realtimeStructureScheduledMachineCount;

    /**
     * 新增 SKU 选机时的正式候选机台顺序、正式可开产时间和软排序指标描述。
     */
    @ApiModelProperty(value = "SKU选机描述", name = "skuMachineSelectionDesc")
    @TableField(value = "SKU_MACHINE_SELECTION_DESC")
    private String skuMachineSelectionDesc;

    /**
     * 新增 SKU 在各排程日真正进入并命中新增选机流程的实时顺序。
     * <p>格式：{@code T=1,T+1=3}。</p>
     */
    @ApiModelProperty(value = "SKU实时选机顺序", name = "skuRealtimeSelectionOrder")
    @TableField(value = "SKU_REALTIME_SELECTION_ORDER")
    private String skuRealtimeSelectionOrder;

    /**
     * 结构计划硫化机台数，格式 {@code T=2,T+1=2,T+2=3}。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.structurePlanMachineCountRange")
    @ApiModelProperty(value = "结构计划硫化机台数", name = "structurePlanMachineCountRange")
    @TableField(value = "STRUCTURE_PLAN_MACHINE_COUNT_RANGE")
    private String structurePlanMachineCountRange;

    /**
     * 结构已排硫化机台数，格式 {@code T=2,T+1=2,T+2=3}。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.structureScheduledMachineCountRange")
    @ApiModelProperty(value = "结构已排硫化机台数", name = "structureScheduledMachineCountRange")
    @TableField(value = "STRUCTURE_SCHEDULED_MACHINE_COUNT_RANGE")
    private String structureScheduledMachineCountRange;

    /**
     * SKU 已排硫化机台数，格式 {@code T=2,T+1=2,T+2=3}。
     */
    @Excel(name = "ui.data.column.lhScheduleResult.skuScheduledMachineCountRange")
    @ApiModelProperty(value = "SKU已排硫化机台数", name = "skuScheduledMachineCountRange")
    @TableField(value = "SKU_SCHEDULED_MACHINE_COUNT_RANGE")
    private String skuScheduledMachineCountRange;

    /**
     * 本轮月计划中该物料和产品状态的逐日原始目标物理机台数，格式 {@code T=2,T+1=2,T+2=3}。
     */
    @ApiModelProperty(value = "物料每日月计划原始目标机台数", name = "dailyLhMachineCountRange")
    @TableField(value = "DAILY_LH_MACHINE_COUNT_RANGE")
    private String dailyLhMachineCountRange;

    /**
     * 月计划排产类型，取月计划 PRODUCTION_TYPE 原值：01-主销产品，02-常规产品。
     */
    @ApiModelProperty(value = "月计划排产类型：01-主销产品，02-常规产品", name = "productionType")
    @TableField(value = "PRODUCTION_TYPE")
    private String productionType;

    /**
     * 胎胚收尾标识 0-否 1-是（默认 0）。
     * <p>取值来源 {@code LhScheduleContext.embryoEndingFlagMap}（key=胎胚代码, value=1-收尾/0-非收尾），
     * 由 S4.6 保存前 {@code SchedulePersistenceService.fillEmbryoEndingAnalysis} 统一回写。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isEmbryoEnding", dictType = "biz_yes_no")
    @ApiModelProperty(value = "胎胚收尾标识 0-否 1-是", name = "isEmbryoEnding")
    @TableField(value = "IS_EMBRYO_ENDING")
    private String isEmbryoEnding;

    /**
     * 是否胎胚确认收尾 1-是 0-否（默认 0）。
     * <p>保存前按本工厂T至T+2的成型胎胚收尾快照匹配胎胚编码，存在记录为1，否则为0。
     * 已排程和预测记录均计入，与硫化胎胚收尾标识（IS_EMBRYO_ENDING）独立。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isEmbryoConfirmEnding", dictType = "biz_yes_no")
    @ApiModelProperty(value = "是否胎胚确认收尾 1-是 0-否", name = "isEmbryoConfirmEnding")
    @TableField(value = "IS_EMBRYO_CONFIRM_ENDING")
    private String isEmbryoConfirmEnding = "0";

    /**
     * 成型胎胚收尾班次：01-夜班、02-早班、03-中班。
     * <p>保存前取本工厂T至T+2同胎胚快照中归属日期及班次最晚记录的SHIFT_INDEX，
     * 无匹配时为空；本字段不是硫化窗口class1至class8序号。</p>
     */
    @ApiModelProperty(value = "成型胎胚收尾班次：01-夜班、02-早班、03-中班", name = "embryoEndingClass")
    @TableField(value = "EMBRYO_ENDING_CLASS")
    private String embryoEndingClass;

    /**
     * 结构收尾对齐标识：0-未命中，1-命中（复用原“结构最低机台数保留”字段）。
     * <p>新增排产物料选机时，若统计班次内同结构在机物理机台数小于结构最低硫化机台数-1，
     * 则触发结构收尾对齐约束；最终在候选机台前物料与待排SKU同结构的前提下选中该机台时，
     * 该结果行标记为1，并在首个生产班次原因分析追加“结构收尾对齐”。
     * 原“续作排产后结构停产保机”阶段判断、补零占位已废弃，历史数据中的旧标识仅表示
     * 历史批次曾命中停产保机，不再参与任何排程判断。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isStructureMinMachineRetained", dictType = "biz_yes_no")
    @ApiModelProperty(value = "结构收尾对齐标识 0-否 1-是", name = "isStructureMinMachineRetained")
    @TableField(value = "IS_STRUCTURE_MIN_MACHINE_RETAINED")
    private String isStructureMinMachineRetained = "0";


    /**
     * 非断点计划总量
     */
    @ApiModelProperty(value = "非断点计划总量", name = "monthPlanSumTotal")
    @TableField(value = "MONTH_PLAN_SUM_TOTAL")
    private Integer monthPlanSumTotal;

    /**
     * 是否前段欠产余量 1-是 0-否（默认 0）。
     * <p>取值来源 {@code SkuScheduleDTO#overdueSurplusFlag}：排程窗口内无月计划量
     * 且硫化余量仅由上月欠产构成为 1；由 S4.6 保存前统一回写，不影响排程流程。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.overdueSurplusFlag", dictType = "biz_yes_no")
    @ApiModelProperty(value = "是否前段欠产余量 1-是 0-否", name = "overdueSurplusFlag")
    @TableField(value = "OVERDUE_SURPLUS_FLAG")
    private String overdueSurplusFlag = "0";

    /**
     * 是否结构切换 1-是 0-否（默认 0）。
     * <p>排程运行期结果行绑定了结构切换冻结计划
     * （{@code LhScheduleContext#structureSwitchResultPlanMap}）时为 1。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.isStructureSwitch", dictType = "biz_yes_no")
    @ApiModelProperty(value = "是否结构切换 1-是 0-否", name = "isStructureSwitch")
    @TableField(value = "IS_STRUCTURE_SWITCH")
    private String isStructureSwitch = "0";

    /**
     * 结构切换描述：本次结构切换规则首班班次（含日期），含窗口前T日晚班。
     * <p>优先取同结构已提交的时间产能判定班次名称，取不到时读取冻结提案判定；
     * 非结构切换结果为空。</p>
     */
    @Excel(name = "ui.data.column.lhScheduleResult.structureSwitchDesc")
    @ApiModelProperty(value = "结构切换描述", name = "structureSwitchDesc")
    @TableField(value = "STRUCTURE_SWITCH_DESC")
    private String structureSwitchDesc;

    /**
     * 是否为滚动排程继承结果，仅用于本次排程运行期识别，不落库。
     */
    @TableField(exist = false)
    private boolean rollingInherited;

    /**
     * 目标业务日跨日准备来源日期，仅用于本次排程运行态重建目标机台数，不落库。
     * <p>换模在来源日完成、正式生产从紧邻下一夜班开始时使用。</p>
     */
    @JsonIgnore
    @TableField(exist = false)
    private Date sourceDayCrossDayPreparationDate;

    /**
     * 本次实际换模或换活字块首个计量班次的开始时间，只在运行期冻结，不落库、不返回前端。
     * <p>跨日续排、配对侧复制及回裁沿用该坐标，不能按剩余正量重新认定首班。</p>
     */
    @JsonIgnore
    @TableField(exist = false)
    private Date changeoverFirstShiftStartTime;

    /**
     * 新增物料首次分配正常生产量的起点，用于跨日续排、数量回裁及维修时间校正。
     */
    @JsonIgnore
    @TableField(exist = false)
    @EqualsAndHashCode.Exclude
    private Date normalProductionStartTime;

    /**
     * 多机台余量收尾中本运行侧绑定的计划性维修开始时刻，仅用作排程内部事实。
     */
    @JsonIgnore
    @TableField(exist = false)
    @EqualsAndHashCode.Exclude
    private Date plannedRepairEndingTime;

    /**
     * 本结果行首班含首检总量上限，只在运行期使用；单控整机预演按单侧折算，合计扣账时还原。
     */
    @JsonIgnore
    @TableField(exist = false)
    private Integer changeoverFirstShiftQtyLimit;

    /**
     * 跨日临时增量继承的供胚首班绝对时间，只在本次分班和扣账中使用，不落库、不返回前端。
     */
    @JsonIgnore
    @TableField(exist = false)
    private Date carryOverSupplyFirstShiftStartTime;

    /**
     * 原结果已消费供胚首班时间产能后，本临时结果最多可追加的含首检量；整机扣账按两侧合计。
     */
    @JsonIgnore
    @TableField(exist = false)
    private Integer carryOverSupplyFirstShiftQtyLimit;

    /**
     * 硫化产量今天夜班 - 列表接口动态赋值，不落库
     */
    @TableField(exist = false)
    private BigDecimal todayNightFinishQty;

    /**
     * 计划类型
     *
     * @return
     */
    public String getLhType() {
        List<String> allLhType = Lists.newArrayList();
        allLhType.add(class1LhType);
        allLhType.add(class2LhType);
        allLhType.add(class3LhType);
        allLhType.add(class4LhType);
        allLhType.add(class5LhType);
        allLhType.add(class6LhType);
        allLhType.add(class7LhType);
        allLhType.add(class8LhType);
        for (String singleClassLhType : allLhType) {
            if (StringUtils.isNotBlank(singleClassLhType)) {
                return singleClassLhType;
            }
        }
        return null;
    }

    /**
     * 获取物料+计划类型Key
     *
     * @return
     */
    public String getFactoryMaterialStatusKey() {
        String keyFormat = "%s|*|%s|*|%s";
        String trimmedProductStatus = StringUtils.trimToEmpty(getLhType());
        return String.format(keyFormat, factoryCode, materialCode, trimmedProductStatus);
    }
}
