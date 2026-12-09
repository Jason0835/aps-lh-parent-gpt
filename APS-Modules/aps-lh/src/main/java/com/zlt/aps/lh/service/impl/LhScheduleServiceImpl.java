package com.zlt.aps.lh.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.date.DateUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.ruoyi.api.gateway.system.domain.ImportErrorLog;
import com.ruoyi.api.gateway.system.service.ISysDictDataCacheService;
import com.ruoyi.common.core.domain.SysDictData;
import com.ruoyi.common.core.web.domain.AjaxResult;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.zlt.aps.common.core.constant.ApsConstant;
import com.zlt.aps.common.core.domain.ExcelStyleVo;
import com.zlt.aps.common.core.utils.ExcelUtils;
import com.zlt.aps.cx.entity.CxStock;
import com.zlt.aps.cx.entity.schedule.CxScheduleResult;
import com.zlt.aps.cx.service.ICxScheduleResultService;
import com.zlt.aps.lh.api.constant.LhScheduleConstant;
import com.zlt.aps.lh.api.domain.dto.*;
import com.zlt.aps.lh.api.domain.entity.*;
import com.zlt.aps.lh.api.domain.vo.LhMouldChangePlanVo;
import com.zlt.aps.lh.api.domain.vo.LhScheduleResultTemplateImportVO;
import com.zlt.aps.lh.api.domain.vo.LhScheduleShiftDateVO;
import com.zlt.aps.lh.api.domain.vo.LhShiftConfigVO;
import com.zlt.aps.lh.api.enums.DeleteFlagEnum;
import com.zlt.aps.lh.api.enums.ReleaseStatusEnum;
import com.zlt.aps.lh.api.enums.TrialStatusEnum;
import com.zlt.aps.enums.ConstructionStageEnum;
import com.zlt.aps.lh.component.MonthPlanDateResolver;
import com.zlt.aps.lh.component.LhScheduleConfigResolver;
import com.zlt.aps.lh.component.LhScheduleContextInitializer;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.controller.LhMouldChangePlanController;
import com.zlt.aps.lh.engine.decorator.IScheduleExecutor;
import com.zlt.aps.lh.engine.observer.ScheduleEvent;
import com.zlt.aps.lh.engine.observer.ScheduleEventPublisher;
import com.zlt.aps.lh.exception.ScheduleException;
import com.zlt.aps.lh.mapper.*;
import com.zlt.aps.lh.service.ILhBaseDataService;
import com.zlt.aps.lh.service.ILhMouldChangePlanService;
import com.zlt.aps.lh.service.ILhScheduleCheckService;
import com.zlt.aps.lh.service.ILhScheduleResultService;
import com.zlt.aps.lh.service.ILhScheduleService;
import com.zlt.aps.lh.util.*;
import com.zlt.aps.mdm.api.domain.entity.*;
import com.zlt.aps.mp.api.domain.entity.FactoryMonthPlanProductionFinalResult;
import com.zlt.aps.mp.api.domain.entity.MpFactoryProductionVersion;
import com.zlt.aps.utils.AppUtils;
import com.zlt.aps.utils.BeanCopyUtils;
import com.zlt.aps.utils.ImportExcelValidatedUtils;
import com.zlt.bill.common.service.AbstractDocService;
import com.zlt.common.utils.PubUtil;
import com.zlt.sysdef.domain.SysDocType;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 硫化排程主服务实现。
 *
 * <p>主要职责：</p>
 * <ul>
 *   <li>接收控制器传入的排程请求，构建本次排程上下文；</li>
 *   <li>解析并固化本次排程参数快照，保证一次排程内规则口径稳定；</li>
 *   <li>同工厂同目标日的并发排程由 Controller 层 {@link com.zlt.aps.redissonLock.annotation.DistributedLock} 注解控制；</li>
 *   <li>委托 {@link IScheduleExecutor} 进入模板链路，执行基础数据初始化、SKU归集、续作、新增和结果校验保存；</li>
 *   <li>按批次号发布已保存的排程结果并触发发布事件。</li>
 * </ul>
 *
 * <p>该类位于整体流程的服务入口层，只做流程编排和边界控制，不直接实现 SKU 排序、机台匹配、
 * 班次排量、换模或换活字块算法。</p>
 *
 * @author APS
 */
@Slf4j
@Service
public class LhScheduleServiceImpl extends AbstractDocService<LhScheduleResult> implements ILhScheduleService {

    /**
     * 硫化排程导入模板首条明细所在 Excel 行号。
     */
    private static final int LH_SCHEDULE_IMPORT_DATA_START_ROW = 6;

    /** 新开规格历史生产检查天数。 */
    private static final int NEW_SPEC_HISTORY_DAYS = 4;

    /** 收尾备注显示机台编码的最少物理机台数。 */
    private static final int ENDING_REMARK_MACHINE_CODE_MIN_COUNT = 2;

    /** 导出备注分隔符：同一单元格中的多条说明分行显示。 */
    private static final String EXPORT_REMARK_SEPARATOR = "\n";

    /** 新开规格导出备注国际化Key。 */
    private static final String NEW_SPEC_REMARK_KEY = "ui.data.column.lhScheduleResult.remark.newSpec";

    /** 物料余量收尾导出备注国际化Key。 */
    private static final String MATERIAL_ENDING_REMARK_KEY = "ui.data.column.lhScheduleResult.remark.materialEnding";

    /** 胎胚库存收尾导出备注国际化Key。 */
    private static final String EMBRYO_ENDING_REMARK_KEY = "ui.data.column.lhScheduleResult.remark.embryoEnding";

    /** 收尾备注中机台编码说明国际化Key。 */
    private static final String MACHINE_CODE_REMARK_KEY = "ui.data.column.lhScheduleResult.remark.sameSpecMachine";

    @Resource
    private IScheduleExecutor scheduleExecutor;

    @Resource
    private LhScheduleConfigResolver scheduleConfigResolver;

    /**
     * 排程上下文时间轴初始化器（与报表等只读入口共用同一套 T/T+1/T+2 口径）
     */
    @Resource
    private LhScheduleContextInitializer scheduleContextInitializer;

    @Resource
    private LhScheduleResultMapper scheduleResultMapper;

    @Resource
    private LhRepairCapsuleMapper lhRepairCapsuleMapper;

    /**
     * 为导出核对栏加载前日的公共硫化余量。
     */
    @Resource
    private ILhBaseDataService lhBaseDataService;

    @Resource
    private LhDayFinishQtyMapper lhDayFinishQtyMapper;

    @Resource
    private LhScheFinishQtyMapper lhScheFinishQtyMapper;

    @Resource
    private LhMouldChangePlanEntityMapper lhMouldChangePlanMapper;

    @Resource
    private ICxScheduleResultService cxScheduleResultService;

    /**
     * 成型排程结果Mapper（aps-lh模块内直接查询，避免Feign反序列化List失败）
     */
    @Resource
    private CxScheduleResultMapper cxScheduleResultMapper;

    @Resource
    private CxStockMapper cxStockMapper;

    @Resource
    private ScheduleEventPublisher scheduleEventPublisher;

    @Resource
    private LhTextMouldChangePlanGenerator textMouldChangePlanGenerator;

    @Resource
    private LhIncreaseMouldStartPlanService increaseMouldStartPlanService;

    @Autowired
    private LhMouldChangePlanController lhMouldChangePlanController;

    @Autowired
    private ISysDictDataCacheService sysDictDataCacheService;

    @Resource
    private ILhScheduleResultService lhScheduleResultService;

    @Resource
    private ILhMouldChangePlanService lhMouldChangePlanService;

    @Resource
    private MdmSkuMouldRelMapper mdmSkuMouldRelMapper;


    @Resource
    private MdmModelInfoMapper mdmModelInfoMapper;

    @Resource
    private LhMachineInfoMapper lhMachineInfoMapper;

    @Resource
    private MpFactoryProductionVersionMapper mpFactoryProductionVersionMapper;

    @Resource
    private FactoryMonthPlanProductionFinalResultMapper monthPlanMapper;

    @Resource
    private MdmSkuConstructionRefMapper mdmSkuConstructionRefMapper;

    @Resource
    private MdmSkuLhCapacityMapper mdmSkuLhCapacityMapper;

    @Resource
    private MdmWorkCalendarMapper mdmWorkCalendarMapper;

    /**
     * 排程结果合理性校验服务（排程成功/数据导入后触发，失败不阻断主流程）
     */
    @Resource
    private ILhScheduleCheckService lhScheduleCheckService;

    @Override
    public LhScheduleResponseDTO executeSchedule(LhScheduleRequestDTO request) {
        log.info("接收排程请求, 工厂: {}, 日期: {}, 月计划版本: {}, 生产版本: {}",
                request.getFactoryCode(), LhScheduleTimeUtil.formatDate(request.getScheduleDate()),
                request.getMonthPlanVersion(), request.getProductionVersion());
        // 排程耗时统计起点：自服务接收请求起计时，覆盖上下文构建与引擎执行，换算为整秒写入响应
        long startTime = System.currentTimeMillis();
        LhScheduleContext context = buildContext(request);
        try {
            LhScheduleResponseDTO response = scheduleExecutor.execute(context);
            // 引擎执行完成即写入耗时，后续校验触发属非阻断后置动作，不纳入接口耗时口径
            response.setCostSeconds(this.calculateCostSeconds(startTime));
            log.info("排程服务执行完成, 工厂: {}, 批次号: {}, 成功: {}, 排程结果数: {}, 未排产数: {}, 模具计划数: {}, 耗时: {}秒",
                    context.getFactoryCode(), response.getBatchNo(), response.isSuccess(),
                    response.getScheduleResultCount(), response.getUnscheduledCount(), response.getMouldChangePlanCount(),
                    response.getCostSeconds());
            // 排程成功后同步触发结果合理性校验（幂等替换），异常不阻断排程返回。
            // 校验键必须与排程结果落库日期一致：结果行按 scheduleTargetDate 写入，页面也按该日期查询。
            // 前端多段编排时可传 skipScheduleCheck=1，由编排终点统一 rerun，避免中间态误报成型未排产。
            if (response.isSuccess() && !this.isSkipScheduleCheck(request)) {
                this.triggerScheduleCheck(context.getFactoryCode(), context.getScheduleTargetDate(),
                        LhScheduleCheckResult.TRIGGER_TYPE_SCHEDULE);
            }
            return response;
        } catch (ScheduleException e) {
            log.warn("排程请求被拒绝, 工厂: {}, 日期: {}, 原因: {}",
                    context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()), e.getMessage());
            return this.buildFailResponse(context.getBatchNo(), e.getMessage(), startTime);
        } catch (Exception e) {
            log.error("排程服务入口异常, 工厂: {}, 日期: {}",
                    context.getFactoryCode(), LhScheduleTimeUtil.formatDate(context.getScheduleTargetDate()), e);
            return this.buildFailResponse(context.getBatchNo(),
                    I18nUtil.getMessage("ui.data.column.lhScheduleResult.scheduleExecuteError") + e.getMessage(), startTime);
        }
    }

    /**
     * 构建失败响应并写入排程耗时。
     *
     * @param batchNo 批次号
     * @param message 失败原因
     * @param startTime 排程耗时统计起点时间戳（毫秒）
     * @return 已写入耗时（单位：秒）的失败响应
     */
    private LhScheduleResponseDTO buildFailResponse(String batchNo, String message, long startTime) {
        LhScheduleResponseDTO response = LhScheduleResponseDTO.fail(batchNo, message);
        response.setCostSeconds(this.calculateCostSeconds(startTime));
        return response;
    }

    /**
     * 计算排程耗时并四舍五入到整秒。
     *
     * <p>毫秒差加 500 后整除 1000，实现半舍入到整数秒，避免截断导致耗时系统性偏小。</p>
     *
     * @param startTime 排程耗时统计起点时间戳（毫秒）
     * @return 排程耗时（单位：秒，四舍五入到整数）
     */
    private long calculateCostSeconds(long startTime) {
        return (System.currentTimeMillis() - startTime + 500) / 1000;
    }

    /**
     * 通用导入入口：导入排程结果后触发合理性校验。
     *
     * <p>导入为覆盖式写入，一次导入可能涉及多个「工厂 + 业务排程日」，按组合去重后逐个触发。</p>
     *
     * @param list 导入的排程结果
     * @param updateSupport 是否支持更新已存在数据
     * @param importLogId 导入日志ID
     * @return 导入结果
     */
    @Override
    public AjaxResult importData(List<LhScheduleResult> list, boolean updateSupport, Long importLogId) {
        AjaxResult ajaxResult = super.importData(list, updateSupport, importLogId);
        if (list == null || list.isEmpty()) {
            return ajaxResult;
        }
        // 按工厂 + 业务排程日去重后触发校验
        Map<String, LhScheduleResult> factoryDateMap = new LinkedHashMap<>();
        for (LhScheduleResult result : list) {
            if (StringUtils.isBlank(result.getFactoryCode()) || result.getScheduleDate() == null) {
                continue;
            }
            String uniqueKey = result.getFactoryCode() + "|" + DateUtil.formatDate(result.getScheduleDate());
            factoryDateMap.putIfAbsent(uniqueKey, result);
        }
        for (LhScheduleResult sample : factoryDateMap.values()) {
            this.triggerScheduleCheck(sample.getFactoryCode(), sample.getScheduleDate(),
                    LhScheduleCheckResult.TRIGGER_TYPE_IMPORT);
        }
        return ajaxResult;
    }

    /**
     * 触发排程结果合理性校验（异常仅记录日志，不阻断主流程）。
     *
     * @param factoryCode 工厂编号
     * @param scheduleDate 排程日期（与排程结果行落库的 SCHEDULE_DATE 一致，即页面排程目标日）
     * @param triggerType 触发类型
     */
    private void triggerScheduleCheck(String factoryCode, Date scheduleDate, String triggerType) {
        if (StringUtils.isBlank(factoryCode) || scheduleDate == null) {
            return;
        }
        try {
            lhScheduleCheckService.execute(factoryCode, scheduleDate, triggerType);
        } catch (Exception e) {
            log.error("触发硫化排程结果校验失败, factoryCode={}, scheduleDate={}, triggerType={}",
                    factoryCode, LhScheduleTimeUtil.formatDate(scheduleDate), triggerType, e);
        }
    }

    /**
     * 是否跳过本次排程成功后的结果合理性校验。
     *
     * @param request 排程请求
     * @return true-跳过（由前端编排终点统一 rerun）
     */
    private boolean isSkipScheduleCheck(LhScheduleRequestDTO request) {
        return request != null && "1".equals(StringUtils.trimToEmpty(request.getSkipScheduleCheck()));
    }

    @Override
    public LhScheduleResponseDTO publishSchedule(String batchNo) {
        log.info("发布排程结果, 批次号: {}", batchNo);
        try {
            // 1. 查询批次号对应的排程结果
            List<LhScheduleResult> results = scheduleResultMapper.selectList(new LambdaQueryWrapper<LhScheduleResult>()
                    .eq(LhScheduleResult::getBatchNo, batchNo)
                    .eq(LhScheduleResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
            if (results == null || results.isEmpty()) {
                log.warn("发布排程结果失败, 未查询到有效排程结果, 批次号: {}", batchNo);
                return LhScheduleResponseDTO.fail(batchNo,
                        String.format(I18nUtil.getMessage("ui.data.column.lhScheduleResult.batchNoResultNotFound"), batchNo));
            }

            // 2. 更新发布状态为"已发布"（1）
            for (LhScheduleResult result : results) {
                result.setIsRelease(ReleaseStatusEnum.RELEASED.getCode());
            }
            scheduleResultMapper.update(null, new LambdaUpdateWrapper<LhScheduleResult>()
                    .set(LhScheduleResult::getIsRelease, ReleaseStatusEnum.RELEASED.getCode())
                    .eq(LhScheduleResult::getBatchNo, batchNo)
                    .eq(LhScheduleResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));

            // 3. 发布排程结果发布事件（通知MES系统）
            LhScheduleContext publishContext = new LhScheduleContext();
            publishContext.setBatchNo(batchNo);
            publishContext.setScheduleResultList(results);
            scheduleEventPublisher.publish(ScheduleEvent.published(publishContext));

            log.info("排程结果发布成功, 批次号: {}, 发布记录数: {}", batchNo, results.size());
            return LhScheduleResponseDTO.success(batchNo,
                    String.format(I18nUtil.getMessage("ui.data.column.lhScheduleResult.publishSuccess"), results.size()));

        } catch (Exception e) {
            log.error("发布排程结果异常, 批次号: {}", batchNo, e);
            return LhScheduleResponseDTO.fail(batchNo,
                    I18nUtil.getMessage("ui.data.column.lhScheduleResult.publishFailed") + e.getMessage());
        }
    }

    /**
     * 构建排程上下文。
     *
     * <p>处理流程：</p>
     * <ol>
     *   <li>写入工厂、操作人、月计划版本等请求参数；</li>
     *   <li>将请求日期标准化为排程目标日；</li>
     *   <li>解析硫化参数形成 {@code LhScheduleConfig} 快照；</li>
     *   <li>根据 {@code SCHEDULE_DAYS} 反推出窗口起点 T 日，供班次、日计划 dayN 和基础数据加载使用。</li>
     * </ol>
     *
     * <p>该方法会修改并返回新建的 {@link LhScheduleContext}，不访问排程结果表，也不触发算法计算。</p>
     *
     * @param request 排程请求
     * @return 排程上下文
     */
    private LhScheduleContext buildContext(LhScheduleRequestDTO request) {
        LhScheduleContext context = new LhScheduleContext();
        context.setMonthPlanVersion(StringUtils.isNotEmpty(request.getMonthPlanVersion())
                ? request.getMonthPlanVersion().trim() : request.getMonthPlanVersion());
        context.setOperator(StringUtils.isNotEmpty(request.getOperator()) ? request.getOperator().trim() : request.getOperator());
        // 更新结构最早可供硫化时间：勾选时胎胚最早可供硫化时间会合并「窗口中间日（目标日）」成型批次，
        // 用今天刚排出的成型数据更新与窗口第一天批次的重叠结构
        context.setUpdateStructureLhTimeEnabled("1".equals(request.getUpdateStructureLhTime()));
        // 工厂信息、参数快照与 T/T+1/T+2 时间轴统一由初始化器构建，
        // 保证正式排程与报表等只读入口使用同一套口径。
        scheduleContextInitializer.initialize(context, request.getFactoryCode(), request.getScheduleDate());
        log.info("排程上下文构建完成, 局部搜索: {}, 定点机台规则: {}",
                context.getScheduleConfig().isLocalSearchEnabled(),
                context.getScheduleConfig().isSpecifyMachineRuleEnabled());
        return context;
    }

    @Override
    public String getDocTypeCode() {
        return "OUT2046";
    }


    @Override
    protected SysDocType getSysDocType() {
        SysDocType sysDocType = new SysDocType();
        sysDocType.setDocTypeCode("OUT2046");
        return sysDocType;
    }


    @Override
    public List<LhScheduleShiftDateVO> listScheduleShiftDates(Date scheduleDate) {
        if (Objects.isNull(scheduleDate)) {
            log.warn("listScheduleShiftDates: scheduleDate 为空");
            return new ArrayList<>();
        }
        // 前端传递 T+1 日期，向前偏移一天使排程窗口覆盖 T、T+1、T+2
        Date end = DateUtil.beginOfDay(DateUtil.offsetDay(scheduleDate, 1));
        Date start = DateUtil.offsetDay(end, -(LhScheduleConstant.SCHEDULE_DAYS - 1));
        List<LhScheduleShiftDateVO> result = new ArrayList<>(LhScheduleConstant.MAX_SHIFT_SLOT_COUNT);
        int shiftNo = 1;
        for (int dayIndex = 0; dayIndex < LhScheduleConstant.SCHEDULE_DAYS; dayIndex++) {
            int shiftsThisDay = dayIndex == 0
                    ? LhScheduleConstant.SCHEDULE_SHIFT_DATE_WINDOW_FIRST_DAY_SHIFT_COUNT
                    : LhScheduleConstant.SCHEDULE_SHIFT_DATE_WINDOW_OTHER_DAY_SHIFT_COUNT;
            Date current = DateUtil.offsetDay(start, dayIndex);
            String shiftDateStr = DateUtil.format(current, LhScheduleConstant.SCHEDULE_SHIFT_DATE_DISPLAY_PATTERN);
            for (int i = 0; i < shiftsThisDay; i++) {
                LhScheduleShiftDateVO vo = new LhScheduleShiftDateVO();
                vo.setShift(shiftNo);
                vo.setShiftDate(shiftDateStr);
                result.add(vo);
                shiftNo++;
            }
        }
        return result;
    }

    /**
     * 转机台前校验接口
     *
     * @param dto 参数
     * @return 结果
     */
    @Override
    public AjaxResult changeMachinePreCheck(LhTransferDeskDTO dto) {
        if (dto.getId() == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.selectRequired"));
        }
        if (dto.getLhMachineCode() == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.newMachineCodeRequired"));
        }

        Long ids = dto.getId();
        String newMachineCode = dto.getLhMachineCode();
        List<LhScheduleResult> existResultList = scheduleResultMapper.changeMachinePreCheck(Collections.singletonList(ids), newMachineCode);

        List<String> errorMessages = new ArrayList<>();
        for (LhScheduleResult existResult : existResultList) {
            String existScheduleDate = DateUtil.format(existResult.getScheduleDate(), "yyyy-MM-dd");
            String existMachineCode = existResult.getLhMachineCode();
            String existMaterialCode = existResult.getMaterialCode();
            errorMessages.add(MessageFormat.format(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.conflictExists"), existScheduleDate, existMaterialCode, existMachineCode));
        }
        if (CollUtil.isNotEmpty(errorMessages)) {
            return AjaxResult.error(String.join(";", errorMessages));
        }
        return AjaxResult.success();
    }

    /**
     * 转机台操作
     *
     * @param dto 参数
     * @return 结果
     */
    @Override
    public AjaxResult changeMachine(LhTransferDeskDTO dto) {
        if (dto.getId() == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.selectRequired"));
        }
        if (dto.getLhMachineCode() == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.newMachineCodeRequired"));
        }

        // 检查所有记录是否已发布
        LhScheduleResult record = scheduleResultMapper.selectById(dto.getId());

        // 更新机台信息
        String oldMachine = record.getLhMachineCode();
        record.setLhMachineCode(dto.getLhMachineCode());
        record.setLhMachineName(dto.getLhMachineName());

        // 更新备注
        String remark = record.getRemark() != null ? record.getRemark() : "";
        record.setRemark(remark + MessageFormat.format(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.remarkTemplate"), DateUtil.now(), oldMachine, dto.getLhMachineCode()));

        // 发布状态是已发布的话，需要更新为待发布
        if (ReleaseStatusEnum.RELEASED.getCode().equals(record.getIsRelease())) {
            record.setIsRelease(ReleaseStatusEnum.PENDING_RELEASE.getCode());
        }

        scheduleResultMapper.updateById(record);
        return AjaxResult.success(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.changeMachine.success"));
    }

    /**
     * 调量前校验
     *
     * @param dto 参数
     * @return 结果
     */
    @Override
    public AjaxResult adjustQuantityPreCheck(LhScheduleResultUpdateDTO dto) {
        if (Objects.isNull(dto) || Objects.isNull(dto.getId())) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.selectRequired"));
        }

        LhScheduleResult record = scheduleResultMapper.selectById(dto.getId());
        if (Objects.isNull(record)) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.recordNotFound"));
        }

        Date now = new Date();
        LhScheduleContext shiftContext = buildAdjustQuantityShiftContext(record);
        boolean hasAdjustField = false;
        List<String> errorMessages = new ArrayList<>();
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer adjustPlanQty = getAdjustPlanQty(dto, shiftIndex);
            if (Objects.isNull(adjustPlanQty)) {
                continue;
            }
            hasAdjustField = true;
            if (adjustPlanQty < 0) {
                errorMessages.add(MessageFormat.format(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.planQtyNegative"), shiftIndex));
            }
            // 历史班次允许调量低于完成量，非历史班次仍需保护完成量下限。
            boolean historyShift = isHistoryShift(record, shiftIndex, now, shiftContext);
            Integer finishQty = Optional.ofNullable(ShiftFieldUtil.getShiftFinishQty(record, shiftIndex))
                    .orElse(0);
            if (!historyShift && adjustPlanQty < finishQty) {
                errorMessages.add(MessageFormat.format(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.planQtyLessThanFinish"), shiftIndex, finishQty));
            }
        }

        if (!hasAdjustField) {
            errorMessages.add(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.noAdjustableField"));
        }
        if (CollUtil.isNotEmpty(errorMessages)) {
            return AjaxResult.error(String.join("；", errorMessages));
        }
        return AjaxResult.success();
    }

    /**
     * 判断指定班次是否已经成为历史班次。
     *
     * @param record     排程结果记录
     * @param shiftIndex 班次索引（1~8）
     * @param now        当前校验时间
     * @param context    轻量排程上下文
     * @return true表示班次结束时间已到或已过，false表示无法推导结束时间或班次尚未结束
     */
    private boolean isHistoryShift(LhScheduleResult record, int shiftIndex, Date now, LhScheduleContext context) {
        Date shiftEndTime = resolveAdjustQuantityShiftEndTime(record, shiftIndex, context);
        if (Objects.isNull(shiftEndTime) || Objects.isNull(now)) {
            return false;
        }
        return !now.before(shiftEndTime);
    }

    /**
     * 获取调量校验使用的班次结束时间。
     * <p>优先使用排程结果中已有的班次结束时间；历史数据缺失时，根据排程目标日、硫化参数和默认班次窗口推导结束时间。</p>
     *
     * @param record     排程结果记录
     * @param shiftIndex 班次索引（1~8）
     * @param context    轻量排程上下文
     * @return 班次结束时间，无法获取或推导时返回 null
     */
    private Date resolveAdjustQuantityShiftEndTime(LhScheduleResult record, int shiftIndex, LhScheduleContext context) {
        if (Objects.isNull(record) || shiftIndex < 1 || shiftIndex > LhScheduleConstant.MAX_SHIFT_SLOT_COUNT) {
            return null;
        }
        Date shiftEndTime = ShiftFieldUtil.getShiftEndTime(record, shiftIndex);
        if (Objects.nonNull(shiftEndTime)) {
            return shiftEndTime;
        }
        if (Objects.isNull(record.getScheduleDate())) {
            return null;
        }
        Date scheduleBaseDate = resolveScheduleBaseDate(record.getScheduleDate(), context);
        LhShiftConfigVO shift = LhScheduleTimeUtil.getShiftByIndex(context, scheduleBaseDate, shiftIndex);
        return Objects.nonNull(shift) ? shift.getShiftEndDateTime() : null;
    }

    /**
     * 构建调量历史班次判断所需的轻量排程上下文。
     * <p>仅解析硫化参数配置，用于让班次开始时间、结束时间与当前工厂参数保持一致。</p>
     *
     * @param record 排程结果记录
     * @return 轻量排程上下文
     */
    private LhScheduleContext buildAdjustQuantityShiftContext(LhScheduleResult record) {
        LhScheduleContext context = new LhScheduleContext();
        context.setFactoryCode(record.getFactoryCode());
        if (StringUtils.isNotEmpty(record.getFactoryCode())) {
            scheduleConfigResolver.resolveAndAttach(context);
        }
        return context;
    }

    /**
     * 根据排程目标日反推班次窗口起点 T 日。
     *
     * @param scheduleTargetDate 排程目标日
     * @param context            轻量排程上下文
     * @return 班次窗口起点 T 日
     */
    private Date resolveScheduleBaseDate(Date scheduleTargetDate, LhScheduleContext context) {
        int scheduleDays = LhScheduleTimeUtil.getScheduleDays(context);
        int offsetDays = Math.max(0, scheduleDays - 1);
        return DateUtil.offsetDay(DateUtil.beginOfDay(scheduleTargetDate), -offsetDays);
    }

    /**
     * 调量操作
     *
     * @param dto 参数
     * @return 结果
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public AjaxResult adjustQuantity(LhScheduleResultUpdateDTO dto) {
        AjaxResult preCheck = adjustQuantityPreCheck(dto);
        if (preCheck.get(AjaxResult.CODE_TAG).equals(AjaxResult.Type.ERROR.value())) {
            return preCheck;
        }

        LhScheduleResult record = scheduleResultMapper.selectById(dto.getId());
        if (Objects.isNull(record)) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.recordNotFound"));
        }

        // 手工调量只更新计划量和调量分析，计划量清零时保留原班次辅助字段及排程类型。
        for (int shiftIndex = 1; shiftIndex <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shiftIndex++) {
            Integer adjustPlanQty = getAdjustPlanQty(dto, shiftIndex);
            if (Objects.nonNull(adjustPlanQty)) {
                setAdjustPlanQty(record, shiftIndex, adjustPlanQty);
                setAdjustAnalysis(record, shiftIndex, getAdjustAnalysis(dto, shiftIndex));
            }
        }

        // 调量后同步汇总计划量，并回置为未发布状态，确保后续重新发布
        ShiftFieldUtil.syncDailyPlanQty(record);
        // 发布状态不是未发布的话，需要更新为待发布
        if (!ReleaseStatusEnum.NOT_RELEASED.getCode().equals(record.getIsRelease())) {
            record.setIsRelease(ReleaseStatusEnum.PENDING_RELEASE.getCode());
        }

        int updateCount = scheduleResultMapper.updateById(record);
        if (updateCount <= 0) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.failRetry"));
        }

        return AjaxResult.success(I18nUtil.getMessage("ui.data.alert.lhScheduleResult.adjustQuantity.success"));
    }

    /**
     * 根据单条排程结果文字示方更新。
     *
     * @param dto 生成入参
     * @return 处理结果
     */
    @Override
    public AjaxResult generateTextMouldChangePlan(LhGenerateTextMouldPlanDTO dto) {
        return textMouldChangePlanGenerator.generate(dto);
    }

    /**
     * 计划更新。
     *
     * @param scheduleResult 当前硫化排程结果
     * @return 处理结果
     */
    @Override
    public AjaxResult increaseMouldStartPlan(LhScheduleResult scheduleResult) {
        return increaseMouldStartPlanService.increase(scheduleResult);
    }

    /**
     * 批量计划更新。
     *
     * @param scheduleResultList 硫化排程结果列表
     * @return 处理结果
     */
    @Override
    public AjaxResult batchIncreaseMouldStartPlan(List<LhScheduleResult> scheduleResultList) {
        return increaseMouldStartPlanService.batchIncrease(scheduleResultList);
    }

    /**
     * 获取指定班次的调量计划值。
     *
     * @param dto        调量参数
     * @param shiftIndex 班次索引（1~8）
     * @return 班次计划量，未传入返回null
     */
    private Integer getAdjustPlanQty(LhScheduleResultUpdateDTO dto, int shiftIndex) {
        switch (shiftIndex) {
            case 1:
                return dto.getClass1PlanQty();
            case 2:
                return dto.getClass2PlanQty();
            case 3:
                return dto.getClass3PlanQty();
            case 4:
                return dto.getClass4PlanQty();
            case 5:
                return dto.getClass5PlanQty();
            case 6:
                return dto.getClass6PlanQty();
            case 7:
                return dto.getClass7PlanQty();
            case 8:
                return dto.getClass8PlanQty();
            default:
                return null;
        }
    }

    /**
     * 设置指定班次计划量。
     *
     * @param record     排程结果
     * @param shiftIndex 班次索引（1~8）
     * @param planQty    调整后的计划量
     */
    private void setAdjustPlanQty(LhScheduleResult record, int shiftIndex, Integer planQty) {
        switch (shiftIndex) {
            case 1:
                record.setClass1PlanQty(planQty);
                break;
            case 2:
                record.setClass2PlanQty(planQty);
                break;
            case 3:
                record.setClass3PlanQty(planQty);
                break;
            case 4:
                record.setClass4PlanQty(planQty);
                break;
            case 5:
                record.setClass5PlanQty(planQty);
                break;
            case 6:
                record.setClass6PlanQty(planQty);
                break;
            case 7:
                record.setClass7PlanQty(planQty);
                break;
            case 8:
                record.setClass8PlanQty(planQty);
                break;
            default:
                break;
        }
    }

    /**
     * 获取指定班次的调量原因分析。
     *
     * @param dto        调量参数
     * @param shiftIndex 班次索引（1~8）
     * @return 原因分析，未传入返回null
     */
    private String getAdjustAnalysis(LhScheduleResultUpdateDTO dto, int shiftIndex) {
        switch (shiftIndex) {
            case 1:
                return dto.getClass1Analysis();
            case 2:
                return dto.getClass2Analysis();
            case 3:
                return dto.getClass3Analysis();
            case 4:
                return dto.getClass4Analysis();
            case 5:
                return dto.getClass5Analysis();
            case 6:
                return dto.getClass6Analysis();
            case 7:
                return dto.getClass7Analysis();
            case 8:
                return dto.getClass8Analysis();
            default:
                return null;
        }
    }

    /**
     * 设置指定班次原因分析。
     *
     * @param record     排程结果
     * @param shiftIndex 班次索引（1~8）
     * @param analysis   原因分析，为null时保留原值
     */
    private void setAdjustAnalysis(LhScheduleResult record, int shiftIndex, String analysis) {
        if (Objects.isNull(analysis)) {
            return;
        }
        ShiftFieldUtil.setShiftAnalysis(record, shiftIndex, analysis);
    }

    /**
     * 导出数据
     *
     * @param list 数据列表
     * @return 导出数据
     */
    @Override
    public byte[] exportData(List<LhScheduleResult> list, LhScheduleResult result) {
        // 节点1：读取固定导出模板。硫化计划导出不再走多语言表头加载，
        // 导出专用模板在原硫化日计划末尾追加七个核对栏。
        InputStream inputStream = this.getClass().getClassLoader().getResourceAsStream("excelModel/lhjhExport.xlsx");
        if (Objects.isNull(inputStream)) {
            throw new ServiceException(I18nUtil.getMessage("ui.data.column.lhScheduleResult.exportTemplateNotFound"));
        }

        // 节点1.5：在 writeMultiList 处理模板之前，先扫描模板占位符行，
        // 建立 占位符名称→列索引 的映射，供后续 fillExportSummaryFormulas 动态定位列位置，
        // 避免因模板列增删（如新增胎胚编码列、调整备注列位置）导致硬编码列索引失效。
        byte[] templateBytes;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int len;
            while ((len = inputStream.read(buffer)) != -1) {
                baos.write(buffer, 0, len);
            }
            templateBytes = baos.toByteArray();
        } catch (IOException e) {
            throw new ServiceException(I18nUtil.getMessage("ui.data.column.lhScheduleResult.exportTemplateReadFailed"));
        }
        Map<String, Integer> placeholderMap = ExcelUtils.scanTemplateRowPlaceholders(
                new ByteArrayInputStream(templateBytes), 0);

        // 节点2：兼容查询结果为空的场景，后续表头仍可根据 scheduleDate 回填日期，
        // 明细区域则保持为空，避免空指针影响模板导出。
        List<LhScheduleResult> exportList = Objects.isNull(list)
                ? Collections.emptyList()
                : list.stream()
                .filter(resultItem -> !isVirtualMachineCode(resultItem.getLhMachineCode()))
                .collect(Collectors.toList());

        // 已启用但本次没有排程结果的实体机台也需要出现在硫化计划页中。
        // 占位结果只承载机台编码及近7天最近收尾的前物料，其他导出字段保持为空。
        List<LhScheduleResult> enabledUnscheduledMachineResultList =
                this.buildEnabledUnscheduledMachineResultList(exportList, result);
        Set<LhScheduleResult> enabledUnscheduledMachineResultSet =
                Collections.newSetFromMap(new IdentityHashMap<>());
        enabledUnscheduledMachineResultSet.addAll(enabledUnscheduledMachineResultList);
        List<LhScheduleResult> exportDetailList = Stream.concat(
                        exportList.stream(), enabledUnscheduledMachineResultList.stream())
                .collect(Collectors.toList());

        // 明细行统一按导出顺序排序（机台升序 → 同机台收尾班次序号升序 → 物料编码升序）。
        // 该顺序同时用于 buildExportDataList 填充明细和 fillExportSummaryFormulas 按行匹配收尾标识。
        List<LhScheduleResult> sortedExportList = sortExportList(exportDetailList);

        // 节点3：模板表头数据只负责替换普通占位符，例如排程日期、版本、批次号、
        // 以及 8 个班次标题里的 shiftDate1 ~ shiftDate8。
        Map<String, Object> tableMap = buildExportTableMap(exportList, result.getScheduleDate());

        // 当前日换模计划同时用于硫化计划的一班顺序和换模计划Sheet导出，查询一次后复用。
        LhMouldChangePlan mouldChangePlan = BeanCopyUtils.copyBean(result, LhMouldChangePlan.class);
        // LhScheduleResult 的 mouldCode 是硫化结果字段，不是换模计划的派生模具号查询条件。
        mouldChangePlan.setMouldCode(null);
        QueryWrapper<LhMouldChangePlan> wrapper = new QueryWrapper<>();
        lhMouldChangePlanController.builderCondition(wrapper, mouldChangePlan);
        List<LhMouldChangePlan> mouldChangePlanList = lhMouldChangePlanMapper.selectList(wrapper);
        // 硫化日计划导出的换模计划页同样需要对比前日计划。
        Set<String> previousDayPlanKeySet = null;
        Map<String, List<Date>> previousPlanDateMap = Collections.emptyMap();
        Date scheduleDate = mouldChangePlan.getScheduleDate();
        if (scheduleDate != null) {
            // 前日比较仅使用分厂和排程日期，保留调整前的计划记录。
            LambdaQueryWrapper<LhMouldChangePlan> previousDayWrapper = new LambdaQueryWrapper<>();
            previousDayWrapper.eq(LhMouldChangePlan::getFactoryCode, mouldChangePlan.getFactoryCode())
                    .eq(LhMouldChangePlan::getScheduleDate, DateUtil.offsetDay(scheduleDate, -1));
            List<LhMouldChangePlan> previousDayPlanList = lhMouldChangePlanMapper.selectList(previousDayWrapper);
            previousDayPlanKeySet = lhMouldChangePlanController.buildMouldChangePlanKeySet(previousDayPlanList);
            previousPlanDateMap = lhMouldChangePlanController.buildPreviousPlanDateMap(previousDayPlanList);
        }

        // 节点4：模板第 7 行为 {.xxx} 明细模板行，writeMultiList 会从该行开始复制填充。
        // 当前只有一个明细列表，因此只放入一个 List<Map<String,Object>>。
        List<List<Map<String, Object>>> excelDataList = new ArrayList<>();
        ExportDataBuildResult exportDataBuildResult = buildExportDataList(
                sortedExportList, result.getScheduleDate(), mouldChangePlanList,
                enabledUnscheduledMachineResultSet);
        List<Map<String, Object>> exportDataList = exportDataBuildResult.getDataList();
        excelDataList.add(exportDataList);

        // 节点5：硫化计划数据位于模板第 0 个 sheet（下标 0）的“硫化计划”页。
        byte[] exportBytes = ExcelUtils.writeMultiList(new ByteArrayInputStream(templateBytes), 0, tableMap, excelDataList);

        //1.获取导出数据
        AppUtils.formatData(mouldChangePlanList, lhMouldChangePlanController.getQueryFormulas());
        List<LhMouldChangePlanVo> mouldChangePlanExportList = lhMouldChangePlanController.buildLhMouldChangePlanVoList(mouldChangePlanList, mouldChangePlan);
        lhMouldChangePlanService.prepareExportDisplayFields(mouldChangePlanList, mouldChangePlanExportList);

        Map<String, Object> mouldChangePlanTableMap = lhMouldChangePlanController.buildExportTableMap(result.getScheduleDate());
        lhMouldChangePlanController.setExportTitleFieldName(mouldChangePlanTableMap);
        List<List<Map<String, Object>>> mouldChangePlanExcelDataList = new ArrayList<>();
        mouldChangePlanExcelDataList.add(lhMouldChangePlanController.buildExportDataList(
                mouldChangePlanExportList, mouldChangePlan, previousDayPlanKeySet, previousPlanDateMap));

        inputStream = new ByteArrayInputStream(exportBytes);
        exportBytes = ExcelUtils.writeMultiList(inputStream, 1, mouldChangePlanTableMap, mouldChangePlanExcelDataList);
        // 重命名 Sheet 0（硫化日计划）和 Sheet 1（硫化换模计划）为国际化名称，
        // 使导入时能按 i18n sheetName 匹配模板中的工作表
        exportBytes = renameImportSheets(exportBytes);

        // 排产小结已迁移至成型日计划导出（aps-cx 通过 Feign 调用 buildScheduleSummaryExportData），
        // 硫化日计划导出不再写入排产小结 sheet。
        return this.fillExportSummaryFormulas(exportBytes, exportDataList.size(), placeholderMap,
                exportDataBuildResult.getAlignedExportList(),
                exportDataBuildResult.getFormulaSkippedRowIndexSet(), tableMap);
    }

    /**
     * 下载导入模板（不含物料描述列）
     * <p>物料描述通过物料编码自动带出，导入时用户无需填写物料描述</p>
     * <p>模板下载只填充表头占位符（日期、班次等），不查询数据库中的业务数据，
     * 确保2个Sheet（硫化计划、硫化换模计划）均为空模板。</p>
     * <p>排产小结已迁移至成型日计划导出，不再包含在硫化导入模板中。</p>
     *
     * @param result 查询条件（工厂、排程日期等）
     * @return 导入模板Excel字节数组
     */
    @Override
    public byte[] downloadImportTemplate(LhScheduleResult result) {
        // 读取固定导出模板
        InputStream inputStream = this.getClass().getClassLoader().getResourceAsStream("excelModel/lhjhtemplate.xlsx");
        if (Objects.isNull(inputStream)) {
            throw new ServiceException(I18nUtil.getMessage("ui.data.column.lhScheduleResult.exportTemplateNotFound"));
        }
        byte[] templateBytes;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int len;
            while ((len = inputStream.read(buffer)) != -1) {
                baos.write(buffer, 0, len);
            }
            templateBytes = baos.toByteArray();
        } catch (IOException e) {
            throw new ServiceException(I18nUtil.getMessage("ui.data.column.lhScheduleResult.exportTemplateReadFailed"));
        }

        // Sheet 0 - 硫化计划：只填充表头占位符，明细数据传空列表
        Map<String, Object> scheduleTableMap = buildExportTableMap(Collections.emptyList(), result.getScheduleDate());
        List<List<Map<String, Object>>> scheduleDataList = new ArrayList<>();
        scheduleDataList.add(new ArrayList<>());
        byte[] exportBytes = ExcelUtils.writeMultiList(new ByteArrayInputStream(templateBytes), 0, scheduleTableMap, scheduleDataList);

        // Sheet 1 - 硫化换模计划：只填充表头占位符，不查询数据库，明细数据传空列表
        Map<String, Object> mouldChangePlanTableMap = new HashMap<>();
        lhMouldChangePlanController.setExportTitleFieldName(mouldChangePlanTableMap);
        List<List<Map<String, Object>>> mouldChangePlanDataList = new ArrayList<>();
        mouldChangePlanDataList.add(new ArrayList<>());
        exportBytes = ExcelUtils.writeMultiList(new ByteArrayInputStream(exportBytes), 1, mouldChangePlanTableMap, mouldChangePlanDataList);

        // 排产小结已迁移至成型日计划导出，硫化导入模板不再包含排产小结 sheet。

        // 重命名 Sheet 0（硫化计划）和 Sheet 1（硫化换模计划）为国际化名称
        // 使导入时能按 i18n sheetName 匹配模板中的工作表
        exportBytes = renameImportSheets(exportBytes);

        // 移除物料描述列
        return removeMaterialDescColumn(exportBytes);
    }

    /**
     * 从Excel中移除物料描述列
     * <p>扫描模板占位符行定位materialDesc列索引，然后删除该列的所有单元格</p>
     *
     * @param excelBytes 原始Excel字节数组
     * @return 移除物料描述列后的Excel字节数组
     */
    private byte[] removeMaterialDescColumn(byte[] excelBytes) {
        if (Objects.isNull(excelBytes) || excelBytes.length == 0) {
            return excelBytes;
        }
        try (ByteArrayInputStream inputStream = new ByteArrayInputStream(excelBytes);
             XSSFWorkbook workbook = new XSSFWorkbook(inputStream);
             ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.getSheetAt(0);
            Map<String, Integer> placeholderMap = ExcelUtils.scanTemplateRowPlaceholders(
                    new ByteArrayInputStream(excelBytes), 0);
            Integer materialDescCol = placeholderMap.get("materialDesc");
            if (Objects.isNull(materialDescCol) || materialDescCol < 0) {
                log.warn("未在模板中找到materialDesc列，跳过移除操作");
                return excelBytes;
            }
            log.info("开始移除导入模板中的物料描述列，列索引: {}", materialDescCol);
            for (Row row : sheet) {
                Cell cell = row.getCell(materialDescCol);
                if (Objects.nonNull(cell)) {
                    row.removeCell(cell);
                }
                shiftCellsLeft(row, materialDescCol);
            }
            workbook.write(outputStream);
            log.info("成功移除导入模板中的物料描述列");
            return outputStream.toByteArray();
        } catch (IOException e) {
            log.error("移除物料描述列失败", e);
            throw new ServiceException("生成导入模板失败");
        }
    }

    /**
     * 将指定列索引右侧的所有单元格左移一位
     *
     * @param row      当前行
     * @param colIndex 被删除列的索引
     */
    private void shiftCellsLeft(Row row, int colIndex) {
        int lastCellNum = row.getLastCellNum();
        for (int col = colIndex + 1; col < lastCellNum; col++) {
            Cell sourceCell = row.getCell(col);
            Cell targetCell = row.getCell(col - 1);
            if (Objects.nonNull(sourceCell)) {
                if (Objects.isNull(targetCell)) {
                    targetCell = row.createCell(col - 1, sourceCell.getCellType());
                }
                copyCellValue(sourceCell, targetCell);
                row.removeCell(sourceCell);
            } else if (Objects.nonNull(targetCell)) {
                row.removeCell(targetCell);
            }
        }
    }

    /**
     * 复制源单元格的值和样式到目标单元格
     *
     * @param source 源单元格
     * @param target 目标单元格
     */
    private void copyCellValue(Cell source, Cell target) {
        CellStyle style = source.getCellStyle();
        if (Objects.nonNull(style)) {
            target.setCellStyle(style);
        }
        CellType cellType = source.getCellType();
        if (CellType.FORMULA.equals(cellType)) {
            target.setCellFormula(source.getCellFormula());
            return;
        }
        if (CellType.STRING.equals(cellType)) {
            target.setCellValue(source.getRichStringCellValue());
            return;
        }
        if (CellType.NUMERIC.equals(cellType)) {
            target.setCellValue(source.getNumericCellValue());
            return;
        }
        if (CellType.BOOLEAN.equals(cellType)) {
            target.setCellValue(source.getBooleanCellValue());
            return;
        }
        if (CellType.BLANK.equals(cellType)) {
            target.setBlank();
        }
    }

    /**
     * 将 Sheet 0（硫化计划）和 Sheet 1（硫化换模计划）重命名为国际化名称，
     * 使导入时能按 i18n sheetName 匹配模板中的工作表。
     */
    private byte[] renameImportSheets(byte[] excelBytes) {
        try (ByteArrayInputStream bais = new ByteArrayInputStream(excelBytes);
             XSSFWorkbook workbook = new XSSFWorkbook(bais);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            workbook.setSheetName(0, I18nUtil.getMessage("ui.data.column.scheduleResult.exportSheetName"));
            workbook.setSheetName(1, I18nUtil.getMessage("ui.data.column.lhMouldChangePlan.import.modelName"));
            workbook.write(baos);
            return baos.toByteArray();
        } catch (IOException e) {
            log.error("重命名导入模板Sheet失败", e);
            throw new ServiceException("生成导入模板失败");
        }
    }

    /**
     * 回填导出结果中的明细行公式。
     * <p>通用模板写入工具在复制列表行时，只会识别字符串占位符；遇到公式单元格时不会复制公式，
     * 因此 J/BZ/CA/CB 这几个模板公式在生成阶段会被清掉。这里在最终 xlsx 字节生成后重新打开工作簿，
     * 按实际数据行数逐行写回公式，保证用户下载后的文件仍然保留 Excel 公式。</p>
     * <p>所有列位置均通过 placeholderMap 动态获取，不再硬编码列索引，
     * 模板增删列后只需更新模板中的占位符，代码无需修改。</p>
     *
     * @param exportBytes    Excel 导出字节
     * @param dataRowCount   明细数据行数
     * @param placeholderMap 占位符名称→列索引（0起始）的映射，由 exportData 在模板扫描阶段生成
     * @param exportList     按导出顺序排列的排程结果列表，用于按行匹配收尾标识（淡橙标记）
     * @param tableMap       表头普通占位符及对应渲染值
     * @return 已回填公式的 Excel 导出字节
     */
    private byte[] fillExportSummaryFormulas(byte[] exportBytes, int dataRowCount, Map<String, Integer> placeholderMap,
                                             List<LhScheduleResult> exportList,
                                             Set<Integer> formulaSkippedRowIndexSet,
                                             Map<String, Object> tableMap) {
        if (Objects.isNull(exportBytes) || exportBytes.length == 0 || dataRowCount <= 0) {
            return exportBytes;
        }

        // 从占位符映射中获取各列的动态索引，替代原先的硬编码列号。
        int dailyPlanQtyCol = placeholderMap.getOrDefault("dailyPlanQty", -1);
        int sameMaterialPlanQtyTotalCol = placeholderMap.getOrDefault("sameMaterialPlanQtyTotal", -1);
        int materialCodeCol = placeholderMap.getOrDefault("materialCode", -1);
        int totalDailyPlanQtyCol = placeholderMap.getOrDefault("totalDailyPlanQty", -1);
        int todayNightFinishQtyCol = placeholderMap.getOrDefault("todayNightFinishQty", -1);
        // T+2日合计计划量 / T+2日合计完成量 / 1~8班总计划量公式列，模板中以特殊占位符标记
        int nightPlanQtyTotalCol = placeholderMap.getOrDefault("nightPlanQtyTotal", -1);
        int nightFinishQtyTotalCol = placeholderMap.getOrDefault("nightFinishQtyTotal", -1);
        int totalPlanQtyFormulaCol = placeholderMap.getOrDefault("totalPlanQtyFormula", -1);
        int[] t2PlanQtyCols = this.resolveShiftColumnIndexes(placeholderMap, "PlanQty", 6, 8);
        int[] t2FinishQtyCols = this.resolveShiftColumnIndexes(placeholderMap, "FinishQty", 6, 8);
        int[] allPlanQtyCols = this.resolveShiftColumnIndexes(placeholderMap, "PlanQty", 1, 8);
        // 占位符行在模板中的 POI 行号，writeMultiList 处理后数据行从此位置开始
        int startRowIndex = placeholderMap.getOrDefault("_templateRowIndex", 6);
        int startExcelRowNum = startRowIndex + 1;
        int endExcelRowNum = startRowIndex + dataRowCount;
        Set<LhScheduleResult> embryoStockHighlightResultSet =
                this.buildEmbryoStockHighlightResultSet(exportList);

        try (ByteArrayInputStream inputStream = new ByteArrayInputStream(exportBytes);
             XSSFWorkbook workbook = new XSSFWorkbook(inputStream);
             ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            Sheet sheet = workbook.getSheetAt(0);
            this.fillExportHeaderPlaceholders(sheet, tableMap);
            for (int rowIndex = startRowIndex; rowIndex < startRowIndex + dataRowCount; rowIndex++) {
                int excelRowNum = rowIndex + 1;
                Row row = sheet.getRow(rowIndex);
                if (Objects.isNull(row)) {
                    row = sheet.createRow(rowIndex);
                }
                LhScheduleResult rowResult = rowIndex - startRowIndex < exportList.size()
                        ? exportList.get(rowIndex - startRowIndex) : null;
                int dataRowIndex = rowIndex - startRowIndex;
                if (formulaSkippedRowIndexSet.contains(dataRowIndex)) {
                    continue;
                }
                // B/C列按T+2日的6~8班写入计划、实际合计公式，D列按1~8班写入总计划公式。
                this.fillPlanFinishSummaryFormulas(row, excelRowNum,
                        nightPlanQtyTotalCol, nightFinishQtyTotalCol, totalPlanQtyFormulaCol,
                        t2PlanQtyCols, t2FinishQtyCols, allPlanQtyCols);
                this.fillSameMaterialPlanQtyTotalFormula(row, excelRowNum,
                        startExcelRowNum, endExcelRowNum,
                        sameMaterialPlanQtyTotalCol, materialCodeCol, totalPlanQtyFormulaCol);
                if (Objects.isNull(rowResult)) {
                    continue;
                }

                // 日计划量列（原 J 列，现 F 列）：后续需要参与导入，不能保留公式；
                // 按模板公式逻辑 todayNightFinishQty - totalDailyPlanQty 写入静态数值。
                if (dailyPlanQtyCol >= 0 && todayNightFinishQtyCol >= 0 && totalDailyPlanQtyCol >= 0) {
                    BigDecimal dailyPlanValue = readNumericCell(row.getCell(todayNightFinishQtyCol))
                            .subtract(readNumericCell(row.getCell(totalDailyPlanQtyCol)));
                    // 20260810+ 合计余量为 0 时导出为空，不为 0 时写静态数值（后续需要参与导入，不能保留公式）。
                    if (dailyPlanValue.compareTo(BigDecimal.ZERO) == 0) {
                        setEmptyCell(row, dailyPlanQtyCol);
                    } else {
                        setNumericCell(row, dailyPlanQtyCol, dailyPlanValue);
                    }
                    // 20260911+ 余量收尾只判断主字段 isEnd=1，命中时标记“合计余量”列；
                    // 胎胚确认收尾或已收尾只在同组最后有量行标记库存；余量标色独立判断。
                    byte[] endingHighlightColor = new byte[]{(byte) 0xFC, (byte) 0xD5, (byte) 0xB4};
                    if (ApsConstant.APS_STRING_1.equals(rowResult.getIsEnd()) && dailyPlanQtyCol >= 0) {
                        this.applyRowForegroundColor(workbook, row, dailyPlanQtyCol, endingHighlightColor);
                    }
                    if (embryoStockHighlightResultSet.contains(rowResult)) {
                        int embryoStockCol = this.resolveExportColorColumn(placeholderMap, "embryoStock",
                                dailyPlanQtyCol);
                        // 胎胚库存为空（0按空导出）时不标色，避免出现没有内容的橙色格。
                        if (embryoStockCol >= 0 && hasExportCellValue(row.getCell(embryoStockCol))) {
                            this.applyRowForegroundColor(workbook, row, embryoStockCol, endingHighlightColor);
                        }
                    }
                }

            }
            this.fillExportBalanceChecks(sheet, startRowIndex, exportList, placeholderMap);
            this.normalizeExportBlankCells(workbook);
            workbook.setForceFormulaRecalculation(true);
            sheet.setForceFormulaRecalculation(true);
            workbook.setActiveSheet(0);
            workbook.write(outputStream);
            return removeCalcChain(outputStream.toByteArray());
        } catch (Exception e) {
            throw new ServiceException("硫化计划导出公式回填失败");
        }
    }

    /**
     * 为真实排程明细填充三班产量和余量核对列，按分厂和排程日期批量读取来源。
     *
     * @param sheet 硫化日计划工作表
     * @param firstRow 明细起始行下标
     * @param results 与导出行对齐的结果，参考行和占位行为 null
     * @param columns 导出模板的字段列号
     */
    private void fillExportBalanceChecks(Sheet sheet, int firstRow, List<LhScheduleResult> results,
                                         Map<String, Integer> columns) {
        Map<String, Map<Date, List<Integer>>> rowGroups = new HashMap<>();
        for (int index = 0; index < results.size(); index++) {
            LhScheduleResult result = results.get(index);
            if (result != null && result.getScheduleDate() != null
                    && StringUtils.isNotBlank(result.getFactoryCode()) && StringUtils.isNotBlank(result.getMaterialCode())) {
                rowGroups.computeIfAbsent(result.getFactoryCode(), key -> new HashMap<>())
                        .computeIfAbsent(DateUtil.beginOfDay(result.getScheduleDate()), key -> new ArrayList<>()).add(index);
            } else {
                // 参考行、占位行和查询条件不全的明细也属于导出的行，仅补核对栏中的空值。
                Row row = sheet.getRow(firstRow + index);
                for (String key : Arrays.asList("previousCureBalance", "previousMorningOutput", "previousMiddleOutput",
                        "currentNightOutput", "threeShiftOutput", "currentCureBalance", "cureBalanceDifference")) {
                    int column = columns.get(key);
                    Cell cell = row.getCell(column, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                    if (cell == null || (cell.getCellType() == CellType.STRING && StringUtils.isBlank(cell.getStringCellValue()))) {
                        setNumericCell(row, column, BigDecimal.ZERO);
                    }
                }
            }
        }
        rowGroups.forEach((factory, dates) -> dates.forEach((date, indices) ->
                fillPreviousDayBalance(sheet, firstRow, results, columns, factory,
                        DateUtil.offsetDay(date, -1), indices)));
        // 全部来源写入后共用一个工作簿计算器，缺少历史查询条件的真实明细也要显示核对结果。
        FormulaEvaluator evaluator = sheet.getWorkbook().getCreationHelper().createFormulaEvaluator();
        for (int index = 0; index < results.size(); index++) {
            if (results.get(index) != null) {
                fillExportBalanceTotals(sheet.getRow(firstRow + index), columns, evaluator);
            }
        }
    }

    /**
     * 批量读取前日排产及三班实报，按物料和各班示方类型汇总后写入对应产品状态的明细行。
     *
     * @param sheet 硫化日计划工作表
     * @param firstRow 首条明细行下标
     * @param results 与工作表行对齐的排程结果
     * @param columns 导出模板的字段列号
     * @param factory 工厂编码
     * @param previousDate 导出排程日的前一自然日，兼作余量目标日及夜班回报日期
     * @param indices 当前工厂和日期的明细下标
     */
    private void fillPreviousDayBalance(Sheet sheet, int firstRow, List<LhScheduleResult> results,
                                        Map<String, Integer> columns, String factory, Date previousDate,
                                        List<Integer> indices) {
        Set<String> materials = indices.stream().map(results::get)
                .map(LhScheduleResult::getMaterialCode).collect(Collectors.toSet());
        // 整厂查询确保筛选导出时仍能区分未排物料与全厂无排程，沿用历史结果的有效性口径。
        List<LhScheduleResult> previous = lhScheduleResultService.selectPreviousSchedule(previousDate, factory);
        Set<String> plannedMaterials = previous.stream().filter(LhScheduleServiceImpl::hasAnyPlanQty)
                .map(LhScheduleResult::getMaterialCode).collect(Collectors.toSet());
        Set<String> requestedSkus = indices.stream().map(results::get)
                .filter(row -> plannedMaterials.contains(row.getMaterialCode()))
                .map(row -> MonthPlanDateResolver.buildMaterialStatusKey(row.getMaterialCode(), row.getProductStatus()))
                .collect(Collectors.toSet());
        Map<String, Integer> surplus = Collections.emptyMap();
        // 前一目标日的窗口起点对应本次 T−1；复用同一工厂配置和余量上下文。
        LhScheduleContext context = new LhScheduleContext();
        scheduleContextInitializer.initialize(context, factory, previousDate);
        Date dayShiftDate = context.getScheduleDate();
        if (!requestedSkus.isEmpty()) {
            surplus = lhBaseDataService.loadExportSkuSurplus(context, requestedSkus);
        }

        List<LhScheFinishQty> reports = lhScheFinishQtyMapper.selectList(new LambdaQueryWrapper<>(new LhScheFinishQty())
                .select(LhScheFinishQty::getScheduleDate, LhScheFinishQty::getMaterialCode,
                        LhScheFinishQty::getClass2LhType, LhScheFinishQty::getClass2FinishQty,
                        LhScheFinishQty::getClass3LhType, LhScheFinishQty::getClass3FinishQty,
                        LhScheFinishQty::getClass1LhType, LhScheFinishQty::getClass1FinishQty)
                .eq(LhScheFinishQty::getFactoryCode, factory)
                .in(LhScheFinishQty::getScheduleDate, dayShiftDate, previousDate)
                .in(LhScheFinishQty::getMaterialCode, materials));
        Map<String, BigDecimal> morningBySku = new HashMap<>();
        Map<String, BigDecimal> middleBySku = new HashMap<>();
        Map<String, BigDecimal> nightBySku = new HashMap<>();
        for (LhScheFinishQty report : reports) {
            String material = report.getMaterialCode();
            // 同一回报各班可能切换示方类型；日期重合时仍需分别归集三个班次。
            if (dayShiftDate.equals(report.getScheduleDate())) {
                this.addShiftOutput(morningBySku, material, report.getClass2LhType(), report.getClass2FinishQty());
                this.addShiftOutput(middleBySku, material, report.getClass3LhType(), report.getClass3FinishQty());
            }
            if (previousDate.equals(report.getScheduleDate())) {
                this.addShiftOutput(nightBySku, material, report.getClass1LhType(), report.getClass1FinishQty());
            }
        }

        for (int index : indices) {
            LhScheduleResult result = results.get(index);
            String material = result.getMaterialCode();
            String sku = MonthPlanDateResolver.buildMaterialStatusKey(material, result.getProductStatus());
            Row row = sheet.getRow(firstRow + index);
            BigDecimal balance = BigDecimal.ZERO;
            if (plannedMaterials.contains(material)) {
                Integer value = surplus.get(sku);
                if (value != null) {
                    balance = BigDecimal.valueOf(value).abs().negate();
                }
            } else if (!previous.isEmpty()) {
                balance = readNumericCell(row.getCell(columns.get("dailyPlanQty")));
            }
            setNumericCell(row, columns.get("previousCureBalance"), balance);
            setNumericCell(row, columns.get("previousMorningOutput"), morningBySku.getOrDefault(sku, BigDecimal.ZERO));
            setNumericCell(row, columns.get("previousMiddleOutput"), middleBySku.getOrDefault(sku, BigDecimal.ZERO));
            setNumericCell(row, columns.get("currentNightOutput"), nightBySku.getOrDefault(sku, BigDecimal.ZERO));
        }
    }

    /**
     * 将具有明确示方类型的当班完成量计入对应物料和状态的跨机台合计。
     *
     * @param outputBySku 当前班次的物料状态合计
     * @param material 物料编码
     * @param shiftType 当班硫化示方类型
     * @param quantity 当班回报完成量
     */
    private void addShiftOutput(Map<String, BigDecimal> outputBySku, String material, String shiftType,
                                BigDecimal quantity) {
        if (StringUtils.isNotBlank(shiftType) && quantity != null) {
            outputBySku.merge(MonthPlanDateResolver.buildMaterialStatusKey(material, shiftType), quantity, BigDecimal::add);
        }
    }

    /**
     * 为真实排程明细写入三项核对公式及缓存值，缺失的子项按零参与计算。
     *
     * @param row 硫化日计划明细行
     * @param columns 模板字段对应的列下标
     * @param evaluator 当前工作簿共用的公式计算器
     */
    private void fillExportBalanceTotals(Row row, Map<String, Integer> columns, FormulaEvaluator evaluator) {
        int excelRow = row.getRowNum() + 1;
        int total = columns.get("threeShiftOutput");
        int today = columns.get("currentCureBalance");
        setEvaluatedFormulaCell(row, total, buildRowSumFormula(excelRow, columns.get("previousMorningOutput"),
                columns.get("previousMiddleOutput"), columns.get("currentNightOutput")), evaluator);
        setEvaluatedFormulaCell(row, today,
                buildRowSumFormula(excelRow, columns.get("previousCureBalance"), total), evaluator);
        String difference = columnIndexToLetter(columns.get("dailyPlanQty")) + excelRow
                + "-" + columnIndexToLetter(today) + excelRow;
        setEvaluatedFormulaCell(row, columns.get("cureBalanceDifference"), difference, evaluator);
    }

    /**
     * 按原样式写入导出公式，并将该公式的计算结果存入单元格缓存。
     *
     * @param row 导出明细行
     * @param column 公式列下标
     * @param formula 不含等号的 Excel 公式
     * @param evaluator 当前工作簿共用的公式计算器
     */
    private void setEvaluatedFormulaCell(Row row, int column, String formula, FormulaEvaluator evaluator) {
        // 在原单元格上设置公式，使共享计算器持有的单元格引用始终有效。
        Cell cell = row.getCell(column, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
        cell.setCellFormula(formula);
        evaluator.evaluateFormulaCell(cell);
    }

    /**
     * 将硫化导出工作簿中显示为空的字符串单元格转换为真正的空白单元格。
     * <p>模板写入工具会把空字符串保存为字符串类型单元格，Excel 状态栏会将其计入“计数”。
     * 最终写盘前统一转换为 BLANK，保留单元格样式；公式单元格不处理，避免删除有效公式。</p>
     *
     * @param workbook 硫化导出工作簿
     */
    private void normalizeExportBlankCells(Workbook workbook) {
        if (Objects.isNull(workbook)) {
            return;
        }
        for (int sheetIndex = 0; sheetIndex < workbook.getNumberOfSheets(); sheetIndex++) {
            Sheet exportSheet = workbook.getSheetAt(sheetIndex);
            for (Row row : exportSheet) {
                for (Cell cell : row) {
                    if (CellType.STRING.equals(cell.getCellType())
                            && StringUtils.isBlank(cell.getStringCellValue())) {
                        cell.setBlank();
                    }
                }
            }
        }
    }

    /**
     * 回填模板中与固定文字混排的普通表头占位符。
     * <p>部分xlsx单元格以inlineStr保存时，公共模板工具未替换`{yearmonthday}`、
     * `{productionVersion}`、`{shiftDate1}`等混排占位符，因此在最终工作簿中统一兜底替换。</p>
     *
     * @param sheet    硫化计划工作表
     * @param tableMap 普通占位符及渲染值
     */
    private void fillExportHeaderPlaceholders(Sheet sheet, Map<String, Object> tableMap) {
        if (Objects.isNull(sheet) || Objects.isNull(tableMap) || tableMap.isEmpty()) {
            return;
        }
        for (Row row : sheet) {
            for (Cell cell : row) {
                if (!CellType.STRING.equals(cell.getCellType())) {
                    continue;
                }
                String originalValue = cell.getStringCellValue();
                if (StringUtils.isBlank(originalValue) || !originalValue.contains("{")) {
                    continue;
                }
                String renderedValue = originalValue;
                for (Map.Entry<String, Object> entry : tableMap.entrySet()) {
                    String placeholder = "{" + entry.getKey() + "}";
                    if (renderedValue.contains(placeholder)) {
                        renderedValue = renderedValue.replace(
                                placeholder, Objects.toString(entry.getValue(), ""));
                    }
                }
                if (!originalValue.equals(renderedValue)) {
                    cell.setCellValue(renderedValue);
                }
            }
        }
    }

    /**
     * 写入相同物料跨机台的总计划量公式。
     *
     * @param row                         Excel明细行
     * @param excelRowNum                 当前Excel行号（1起始）
     * @param startExcelRowNum            明细起始Excel行号（1起始）
     * @param endExcelRowNum              明细结束Excel行号（1起始）
     * @param sameMaterialPlanQtyTotalCol 相同物料总计划量列
     * @param materialCodeCol             物料号列
     * @param totalPlanQtyFormulaCol      单行总计划量列
     */
    private void fillSameMaterialPlanQtyTotalFormula(
            Row row, int excelRowNum, int startExcelRowNum, int endExcelRowNum,
            int sameMaterialPlanQtyTotalCol, int materialCodeCol, int totalPlanQtyFormulaCol) {
        if (sameMaterialPlanQtyTotalCol < 0 || materialCodeCol < 0 || totalPlanQtyFormulaCol < 0) {
            return;
        }
        String materialCodeColumn = this.columnIndexToLetter(materialCodeCol);
        String totalPlanQtyColumn = this.columnIndexToLetter(totalPlanQtyFormulaCol);
        String formula = "SUMIF($" + materialCodeColumn + "$" + startExcelRowNum
                + ":$" + materialCodeColumn + "$" + endExcelRowNum
                + "," + materialCodeColumn + excelRowNum
                + ",$" + totalPlanQtyColumn + "$" + startExcelRowNum
                + ":$" + totalPlanQtyColumn + "$" + endExcelRowNum + ")";
        this.setFormulaCell(row, sameMaterialPlanQtyTotalCol, formula);
    }

    /**
     * 为导出明细行写入B/C列的T+2日合计公式及D列的1~8班总计划公式。
     *
     * @param row                    Excel明细行
     * @param excelRowNum            Excel行号（1起始）
     * @param planQtyTotalCol        计划合计列
     * @param finishQtyTotalCol      实际合计列
     * @param totalPlanQtyFormulaCol 总计划量公式列
     * @param t2PlanQtyCols          T+2日（6~8班）计划量列
     * @param t2FinishQtyCols        T+2日（6~8班）实际量列
     * @param allPlanQtyCols         1~8班计划量列
     */
    private void fillPlanFinishSummaryFormulas(
            Row row, int excelRowNum,
            int planQtyTotalCol, int finishQtyTotalCol, int totalPlanQtyFormulaCol,
            int[] t2PlanQtyCols, int[] t2FinishQtyCols, int[] allPlanQtyCols) {
        if (planQtyTotalCol >= 0 && Arrays.stream(t2PlanQtyCols).allMatch(columnIndex -> columnIndex >= 0)) {
            this.setFormulaCell(row, planQtyTotalCol,
                    this.buildRowSumFormula(excelRowNum, t2PlanQtyCols));
        }
        if (finishQtyTotalCol >= 0 && Arrays.stream(t2FinishQtyCols).allMatch(columnIndex -> columnIndex >= 0)) {
            this.setFormulaCell(row, finishQtyTotalCol,
                    this.buildRowSumFormula(excelRowNum, t2FinishQtyCols));
        }
        if (totalPlanQtyFormulaCol >= 0
                && Arrays.stream(allPlanQtyCols).allMatch(columnIndex -> columnIndex >= 0)) {
            this.setFormulaCell(row, totalPlanQtyFormulaCol,
                    this.buildRowSumFormula(excelRowNum, allPlanQtyCols));
        }
    }

    /**
     * 获取指定班次范围内某字段的Excel列索引。
     *
     * @param placeholderMap 占位符名称到列索引的映射
     * @param fieldSuffix    班次字段后缀
     * @param startShift     起始班次
     * @param endShift       结束班次
     * @return 按班次范围排列的列索引
     */
    private int[] resolveShiftColumnIndexes(
            Map<String, Integer> placeholderMap, String fieldSuffix, int startShift, int endShift) {
        return IntStream.rangeClosed(startShift, endShift)
                .map(shift -> placeholderMap.getOrDefault("class" + shift + fieldSuffix, -1))
                .toArray();
    }

    /**
     * 构建同一Excel行多个单元格的SUM公式。
     * <p>使用SUM而不是单元格直接相加，避免班次计划量或实际量为文本空格时产生#VALUE!。</p>
     *
     * @param excelRowNum Excel行号（1起始）
     * @param columnIndexes 列索引集合（0起始）
     * @return 不带等号的Excel公式
     */
    private String buildRowSumFormula(int excelRowNum, int... columnIndexes) {
        return Arrays.stream(columnIndexes)
                .mapToObj(columnIndex -> this.columnIndexToLetter(columnIndex) + excelRowNum)
                .collect(Collectors.joining(",", "SUM(", ")"));
    }

    /**
     * 将 POI 列索引（0起始）转换为 Excel 列字母（A, B, ..., Z, AA, AB, ...）。
     *
     * @param columnIndex 列索引，0 起始
     * @return Excel 列字母
     */
    private String columnIndexToLetter(int columnIndex) {
        StringBuilder letter = new StringBuilder();
        int col = columnIndex;
        while (col >= 0) {
            letter.insert(0, (char) ('A' + col % 26));
            col = col / 26 - 1;
        }
        return letter.toString();
    }

    /**
     * 移除 xlsx 中的计算链文件及其引用。
     * <p>导出工具先基于模板生成明细，再由 POI 二次回填公式。此时模板或生成结果中残留的
     * calcChain.xml 可能仍指向旧公式单元格，Excel 打开文件时会按旧计算链校验，导致提示
     * “已删除的记录: /xl/calcChain.xml 部分的 公式(计算属性)”。删除计算链后，Excel 会根据
     * 当前单元格公式重新计算并重建计算链，避免修复提示。</p>
     *
     * @param xlsxBytes 已写入公式的 xlsx 字节
     * @return 已清理计算链的 xlsx 字节
     * @throws IOException zip 包读写异常
     */
    private byte[] removeCalcChain(byte[] xlsxBytes) throws IOException {
        try (ByteArrayInputStream inputStream = new ByteArrayInputStream(xlsxBytes);
             ZipInputStream zipInputStream = new ZipInputStream(inputStream);
             ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
             ZipOutputStream zipOutputStream = new ZipOutputStream(outputStream)) {
            ZipEntry entry;
            byte[] buffer = new byte[4096];
            while (Objects.nonNull(entry = zipInputStream.getNextEntry())) {
                String entryName = entry.getName();
                if ("xl/calcChain.xml".equals(entryName)) {
                    zipInputStream.closeEntry();
                    continue;
                }
                byte[] entryBytes = readZipEntryBytes(zipInputStream, buffer);
                if ("xl/_rels/workbook.xml.rels".equals(entryName)) {
                    entryBytes = removeCalcChainRelationship(entryBytes);
                } else if ("[Content_Types].xml".equals(entryName)) {
                    entryBytes = removeCalcChainContentType(entryBytes);
                }
                ZipEntry newEntry = new ZipEntry(entryName);
                newEntry.setTime(entry.getTime());
                zipOutputStream.putNextEntry(newEntry);
                zipOutputStream.write(entryBytes);
                zipOutputStream.closeEntry();
                zipInputStream.closeEntry();
            }
            zipOutputStream.finish();
            return outputStream.toByteArray();
        }
    }

    /**
     * 读取 zip 当前条目的完整字节。
     *
     * @param zipInputStream zip 输入流
     * @param buffer         复用缓冲区
     * @return 当前条目字节
     * @throws IOException zip 读取异常
     */
    private byte[] readZipEntryBytes(ZipInputStream zipInputStream, byte[] buffer) throws IOException {
        ByteArrayOutputStream entryOutputStream = new ByteArrayOutputStream();
        int length;
        while ((length = zipInputStream.read(buffer)) > -1) {
            entryOutputStream.write(buffer, 0, length);
        }
        return entryOutputStream.toByteArray();
    }

    /**
     * 从 workbook 关系文件中移除计算链关系。
     *
     * @param entryBytes workbook.xml.rels 字节
     * @return 移除计算链关系后的字节
     */
    private byte[] removeCalcChainRelationship(byte[] entryBytes) {
        String xml = new String(entryBytes, StandardCharsets.UTF_8);
        xml = xml.replaceAll("(?s)<Relationship\\b(?=[^>]*Type=\"http://schemas\\.openxmlformats\\.org/officeDocument/2006/relationships/calcChain\")[^>]*/>", "");
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 从内容类型文件中移除 calcChain.xml 的 Override 声明。
     *
     * @param entryBytes [Content_Types].xml 字节
     * @return 移除计算链内容类型后的字节
     */
    private byte[] removeCalcChainContentType(byte[] entryBytes) {
        String xml = new String(entryBytes, StandardCharsets.UTF_8);
        xml = xml.replaceAll("(?s)<Override\\b(?=[^>]*PartName=\"/xl/calcChain\\.xml\")[^>]*/>", "");
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 设置公式单元格。
     *
     * @param row         当前数据行
     * @param columnIndex 公式所在列下标，POI 从 0 开始计数
     * @param formula     Excel 公式内容，不包含等号
     */
    private void setFormulaCell(Row row, int columnIndex, String formula) {
        Cell cell = row.getCell(columnIndex);
        CellStyle cellStyle = Objects.nonNull(cell) ? cell.getCellStyle() : null;
        if (Objects.nonNull(cell)) {
            row.removeCell(cell);
        }
        cell = row.createCell(columnIndex);
        if (Objects.nonNull(cellStyle)) {
            cell.setCellStyle(cellStyle);
        }
        cell.setCellFormula(formula);
    }

    /**
     * 设置数值单元格。
     * <p>用于导出后还会被系统再次导入的列，避免 Excel 公式在导入端无法计算或公式缓存为空。</p>
     *
     * @param row         当前数据行
     * @param columnIndex 数值所在列下标，POI 从 0 开始计数
     * @param value       写入的数值
     */
    private void setNumericCell(Row row, int columnIndex, BigDecimal value) {
        Cell cell = row.getCell(columnIndex);
        CellStyle cellStyle = Objects.nonNull(cell) ? cell.getCellStyle() : null;
        if (Objects.nonNull(cell)) {
            row.removeCell(cell);
        }
        cell = row.createCell(columnIndex);
        if (Objects.nonNull(cellStyle)) {
            cell.setCellStyle(cellStyle);
        }
        cell.setCellValue(Objects.nonNull(value) ? value.doubleValue() : BigDecimal.ZERO.doubleValue());
    }

    /**
     * 将单元格设置为真正的空白单元格（保留原样式）。
     * <p>用于合计余量为 0 时导出为空，避免明细行出现无意义的 0，
     * 同时避免空字符串被 Excel 状态栏计入“计数”。</p>
     *
     * @param row         当前数据行
     * @param columnIndex 列下标，POI 从 0 开始计数
     */
    private void setEmptyCell(Row row, int columnIndex) {
        Cell cell = row.getCell(columnIndex);
        CellStyle cellStyle = Objects.nonNull(cell) ? cell.getCellStyle() : null;
        if (Objects.nonNull(cell)) {
            row.removeCell(cell);
        }
        cell = row.createCell(columnIndex);
        if (Objects.nonNull(cellStyle)) {
            cell.setCellStyle(cellStyle);
        }
        cell.setBlank();
    }

    /**
     * 为Excel明细行指定列写入前景色（纯色填充）。
     *
     * @param workbook 当前工作簿，用于创建单元格样式
     * @param row      目标行
     * @param colIndex 目标列索引（0起始）
     * @param rgb      前景色RGB字节数组
     */
    private void applyRowForegroundColor(XSSFWorkbook workbook, Row row, int colIndex, byte[] rgb) {
        if (Objects.isNull(workbook) || Objects.isNull(row) || colIndex < 0 || Objects.isNull(rgb)) {
            return;
        }
        Cell cell = row.getCell(colIndex);
        if (Objects.isNull(cell)) {
            return;
        }
        XSSFColor color = new XSSFColor(rgb, null);
        XSSFCellStyle style = workbook.createCellStyle();
        style.cloneStyleFrom(cell.getCellStyle());
        style.setFillForegroundColor(color);
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        cell.setCellStyle(style);
    }

    /**
     * 判断导出单元格是否存在可展示数值。
     * <p>胎胚库存按 0 导出为空字符串，最终写盘前再转成空白单元格，
     * 因此空单元格与 0 都视为“空”，不参与着色。</p>
     *
     * @param cell 目标单元格
     * @return true 表示单元格存在非 0 数值
     */
    private boolean hasExportCellValue(Cell cell) {
        return readNumericCell(cell).compareTo(BigDecimal.ZERO) != 0;
    }

    /**
     * 解析导出颜色的目标列：优先使用指定业务列，缺失时回退到默认列。
     *
     * @param placeholderMap 占位符名称→列索引（0起始）的映射
     * @param columnKey      目标列占位符名称
     * @param defaultCol     默认列索引
     * @return 解析出的目标列索引
     */
    private int resolveExportColorColumn(Map<String, Integer> placeholderMap, String columnKey, int defaultCol) {
        if (StringUtils.isBlank(columnKey) || Objects.isNull(placeholderMap)) {
            return defaultCol;
        }
        return Math.max(placeholderMap.getOrDefault(columnKey, -1), defaultCol);
    }

    /**
     * 安全读取单元格数值。
     * <p>模板写入后的 CE/CF 可能是数字，也可能因为占位符替换被写成字符串；
     * 这里统一转换为 BigDecimal，转换失败时按 0 处理，保证 J 列静态值可稳定生成。</p>
     *
     * @param cell 待读取的单元格
     * @return 单元格数值，读取不到时返回 0
     */
    private BigDecimal readNumericCell(Cell cell) {
        if (Objects.isNull(cell)) {
            return BigDecimal.ZERO;
        }
        try {
            CellType cellType = cell.getCellType();
            if (CellType.FORMULA.equals(cellType)) {
                cellType = cell.getCachedFormulaResultType();
            }
            if (CellType.NUMERIC.equals(cellType)) {
                return BigDecimal.valueOf(cell.getNumericCellValue());
            }
            if (CellType.STRING.equals(cellType)) {
                String value = StringUtils.trimToEmpty(cell.getStringCellValue());
                return StringUtils.isNotBlank(value) ? new BigDecimal(value) : BigDecimal.ZERO;
            }
            if (CellType.BOOLEAN.equals(cellType)) {
                return cell.getBooleanCellValue() ? BigDecimal.ONE : BigDecimal.ZERO;
            }
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.ZERO;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public AjaxResult importScheduleTemplate(List<LhScheduleResultTemplateImportVO> list, LhScheduleResult result, boolean updateSupport, Long id) {

        if (Objects.isNull(result) || StringUtils.isBlank(result.getFactoryCode()) || Objects.isNull(result.getScheduleDate())) {
            return AjaxResult.error("导入条件中的工厂和排程日期不能为空");
        }
        if (Objects.isNull(list)) {
            return AjaxResult.error("导入文件未读取到有效明细行");
        }

        Date scheduleDate = DateUtil.beginOfDay(result.getScheduleDate());
        String factoryCode = result.getFactoryCode().trim();
        List<ImportErrorLog> importErrorLogs = new ArrayList<>();
        int successNum = 0;
        int failureNum = 0;

        list.stream()
                .filter(Objects::nonNull)
                .filter(this::hasImportPlanValue)
                .forEach(this::fillImportChangedTrialStatus);
        // 先按模板中的物料描述和胎胚描述反显编码，再执行编码及描述必填校验。
        AppUtils.formatData(list.stream()
                .filter(Objects::nonNull)
                .filter(this::hasImportPlanValue)
                .collect(Collectors.toList()), getQueryFormulasByDesc());
        // 第一轮：注解必填和Excel内重复校验（模板数据从第6行开始）
        for (int i = 0; i < list.size(); i++) {
            int rowNum = i + LH_SCHEDULE_IMPORT_DATA_START_ROW;
            LhScheduleResultTemplateImportVO row = list.get(i);
            if (row != null && !this.hasImportPlanValue(row)) {
                continue;
            }
            if (Objects.isNull(row)) {
                failureNum++;
                ImportExcelValidatedUtils.addImportErrorLog(id, rowNum,
                        buildRequiredMessage(rowNum, "ui.data.column.import.errorRow", "row"), importErrorLogs);
                continue;
            }
            row.setFactoryCode(factoryCode);
            row.setScheduleDate(scheduleDate);
            row.setLeftRightMould(this.resolveImportLeftRightMould(row));
            // 模板导入阶段先将 Excel 传入的单班硫化量置空，统一由系统按 SKU 硫化产能主数据及单双模机台口径回填
            row.setSingleMouldShiftQty(null);
            List<ImportErrorLog> validated = ImportExcelValidatedUtils.validated(id, rowNum, row);
            if (PubUtil.isNotEmpty(validated)) {
                failureNum++;
                row.setId(-999L);
                importErrorLogs.addAll(validated);
            }
        }
        Map<Integer, Date[]> shiftTimeMap = buildShiftTimeMap(scheduleDate);
        Set<String> importUniqueKeys = new HashSet<>();

        boolean hasValidBaseRow = list.stream()
                .filter(Objects::nonNull)
                .filter(this::hasImportPlanValue)
                .anyMatch(item -> !Objects.equals(item.getId(), -999L));
        ImportScheduleValidationContext validationContext = new ImportScheduleValidationContext();
        if (hasValidBaseRow) {
            // 业务主数据校验必须在删除旧排程之前执行。
            // 原因：模板导入是按“工厂+排程日期”整体覆盖，如果先删除旧排程，再发现月计划、
            // 工作日历等全局前置条件不满足，会导致原有排程被误清空。
            // 这里先批量加载后续逐行校验所需的主数据上下文；只有全局前置条件通过，并且最终
            // 生成了至少一条可导入记录时，才会在下方执行旧排程逻辑删除。
            validationContext = buildImportScheduleValidationContext(list, factoryCode, scheduleDate);
            if (CollUtil.isNotEmpty(validationContext.globalErrors)) {
                failureNum += (int) list.stream()
                        .filter(Objects::nonNull)
                        .filter(this::hasImportPlanValue)
                        .filter(item -> !Objects.equals(item.getId(), -999L))
                        .count();
                ImportExcelValidatedUtils.addImportErrorLog(id, 0,
                        String.join(";", validationContext.globalErrors), importErrorLogs);
                return AjaxResult.error(I18nUtil.getMessage("ui.message.import.fail") + "," + successNum + "," + failureNum, importErrorLogs);
            }
        }
        List<LhScheduleResult> insertList = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            LhScheduleResultTemplateImportVO row = list.get(i);
            int rowNum = i + LH_SCHEDULE_IMPORT_DATA_START_ROW;
            if (row != null && !this.hasImportPlanValue(row)) {
                continue;
            }
            if (Objects.isNull(row) || Objects.equals(row.getId(), -999L)) {
                continue;
            }
            List<String> rowErrors = validateImportRow(row, factoryCode, scheduleDate, importUniqueKeys, rowNum);
            if (!rowErrors.isEmpty()) {
                failureNum++;
                importErrorLogs.add(new ImportErrorLog(id, rowNum, String.join(";", rowErrors)));
                continue;
            }
            List<String> businessErrors = validateImportBusinessRow(row, validationContext);
            if (!businessErrors.isEmpty()) {
                failureNum++;
                importErrorLogs.add(new ImportErrorLog(id, rowNum, String.join(";", businessErrors)));
                continue;
            }

            LhScheduleResult target = new LhScheduleResult();
            target.setIsRelease(ReleaseStatusEnum.NOT_RELEASED.getCode());
            target.setDataSource("2");
            target.setFactoryCode(factoryCode);
            target.setScheduleDate(scheduleDate);
            target.setLhMachineCode(row.getLhMachineCode().trim());
            target.setMaterialCode(row.getMaterialCode().trim());

            copyImportRowToEntity(row, target);
            fillShiftTimes(target, shiftTimeMap);

            insertList.add(target);
            successNum++;
        }

        // 校验失败的行不能被当作 Excel 删除行，否则会误清空数据库中的计划量。
        if (failureNum > 0) {
            return AjaxResult.error(I18nUtil.getMessage("ui.message.import.fail") + ",0," + failureNum, importErrorLogs);
        }

        if (CollUtil.isNotEmpty(insertList)) {
            // 补齐月计划、班次及主数据字段后再匹配，确保描述字段与数据库使用同一口径。
            lhScheduleResultService.fillScheduleResultFields(insertList, scheduleDate);
            AppUtils.formatData(insertList, getQueryFormulas());
            this.fillMissingImportEmbryoStock(insertList, factoryCode, scheduleDate);
        }

        List<LhScheduleResult> existingList = scheduleResultMapper.selectList(new LambdaQueryWrapper<LhScheduleResult>()
                .eq(LhScheduleResult::getFactoryCode, factoryCode)
                .eq(LhScheduleResult::getScheduleDate, scheduleDate));
        Map<String, List<LhScheduleResult>> existingByKey = existingList.stream()
                .collect(Collectors.groupingBy(this::buildImportUniqueKey));
        Set<String> importedKeys = new HashSet<>();
        List<LhScheduleResult> newList = new ArrayList<>();
        List<LhScheduleResult> updateList = new ArrayList<>();
        Set<Long> matchedIds = new HashSet<>();
        for (LhScheduleResult candidate : insertList) {
            String key = this.buildImportUniqueKey(candidate);
            if (!importedKeys.add(key)) {
                importErrorLogs.add(new ImportErrorLog(id, 0,
                        I18nUtil.getMessage("ui.data.message.lhScheduleResult.import.excel.repeat.key")));
                failureNum++;
                continue;
            }
            List<LhScheduleResult> matches = existingByKey.getOrDefault(key, Collections.emptyList());
            if (matches.size() > 1) {
                importErrorLogs.add(new ImportErrorLog(id, 0,
                        I18nUtil.getMessage("ui.data.message.lhScheduleResult.import.database.duplicateKey")));
                failureNum++;
                continue;
            }
            if (matches.isEmpty()) {
                newList.add(candidate);
            } else {
                LhScheduleResult existing = matches.get(0);
                candidate.setId(existing.getId());
                candidate.setBatchNo(existing.getBatchNo());
                candidate.setOrderNo(existing.getOrderNo());
                candidate.setIsRelease(this.hasChangedLhPlan(candidate, existing)
                        ? ReleaseStatusEnum.NOT_RELEASED.getCode() : existing.getIsRelease());
                candidate.setDataSource(existing.getDataSource());
                updateList.add(candidate);
                matchedIds.add(existing.getId());
            }
        }

        if (failureNum > 0) {
            return AjaxResult.error(I18nUtil.getMessage("ui.message.import.fail") + ",0," + failureNum, importErrorLogs);
        }

        if (CollUtil.isNotEmpty(newList)) {
            List<String> batchNos = existingList.stream()
                    .map(LhScheduleResult::getBatchNo)
                    .filter(StringUtils::isNotBlank)
                    .distinct()
                    .collect(Collectors.toList());
            if (batchNos.size() > 1) {
                importErrorLogs.add(new ImportErrorLog(id, 0,
                        I18nUtil.getMessage("ui.data.message.lhScheduleResult.import.database.multipleBatches")));
                return AjaxResult.error(I18nUtil.getMessage("ui.message.import.fail") + ",0,1", importErrorLogs);
            }
            String batchNo = batchNos.isEmpty()
                    ? lhScheduleResultService.generateNextBatchNo(scheduleDate, factoryCode) : batchNos.get(0);
            newList.forEach(item -> {
                item.setBatchNo(batchNo);
                item.setOrderNo(lhScheduleResultService.generateInsertOrderNo(scheduleDate));
            });
        }

        // 导入空班次视为 0：updateById 默认忽略 null，需先补 0 才能覆盖库中旧值
        updateList.forEach(this::fillNullClassPlanQtyWithZero);
        updateList.forEach(scheduleResultMapper::updateById);
        if (CollUtil.isNotEmpty(newList)) {
            this.baseDao.saveBatch(newList);
        }
        List<?> zeroPlanIds = existingList.stream()
                .filter(item -> !matchedIds.contains(item.getId()))
                .filter(this::hasPositiveStoredLhPlan)
                .map(LhScheduleResult::getId)
                .collect(Collectors.toList());
        if (CollUtil.isNotEmpty(zeroPlanIds)) {
            scheduleResultMapper.update(null, new LambdaUpdateWrapper<LhScheduleResult>()
                    .in(LhScheduleResult::getId, zeroPlanIds)
                    .set(LhScheduleResult::getDailyPlanQty, 0)
                    .set(LhScheduleResult::getIsRelease, ReleaseStatusEnum.NOT_RELEASED.getCode())
                    .set(LhScheduleResult::getClass1PlanQty, 0)
                    .set(LhScheduleResult::getClass2PlanQty, 0)
                    .set(LhScheduleResult::getClass3PlanQty, 0)
                    .set(LhScheduleResult::getClass4PlanQty, 0)
                    .set(LhScheduleResult::getClass5PlanQty, 0)
                    .set(LhScheduleResult::getClass6PlanQty, 0)
                    .set(LhScheduleResult::getClass7PlanQty, 0)
                    .set(LhScheduleResult::getClass8PlanQty, 0));
        }
        return AjaxResult.success(I18nUtil.getMessage("ui.message.import.success") + "," + successNum);
    }

    /**
     * 将导入行中为空的 1~8 班计划量补为 0，保证 updateById 能覆盖库中旧值。
     *
     * @param row 排程结果
     */
    private void fillNullClassPlanQtyWithZero(LhScheduleResult row) {
        if (row.getClass1PlanQty() == null) {
            row.setClass1PlanQty(0);
        }
        if (row.getClass2PlanQty() == null) {
            row.setClass2PlanQty(0);
        }
        if (row.getClass3PlanQty() == null) {
            row.setClass3PlanQty(0);
        }
        if (row.getClass4PlanQty() == null) {
            row.setClass4PlanQty(0);
        }
        if (row.getClass5PlanQty() == null) {
            row.setClass5PlanQty(0);
        }
        if (row.getClass6PlanQty() == null) {
            row.setClass6PlanQty(0);
        }
        if (row.getClass7PlanQty() == null) {
            row.setClass7PlanQty(0);
        }
        if (row.getClass8PlanQty() == null) {
            row.setClass8PlanQty(0);
        }
    }

    private boolean hasImportPlanValue(LhScheduleResultTemplateImportVO row) {
        return IntStream.rangeClosed(1, LhScheduleConstant.MAX_SHIFT_SLOT_COUNT)
                .mapToObj(index -> (Integer) row.getFieldValueByFieldName(String.format("class%dPlanQty", index)))
                .anyMatch(Objects::nonNull);
    }

    private boolean hasChangedLhPlan(LhScheduleResult candidate, LhScheduleResult existing) {
        int incomingDaily = candidate.getDailyPlanQty() == null ? 0 : candidate.getDailyPlanQty();
        int storedDaily = existing.getDailyPlanQty() == null ? 0 : existing.getDailyPlanQty();
        if (incomingDaily != storedDaily) {
            return true;
        }
        return IntStream.rangeClosed(1, LhScheduleConstant.MAX_SHIFT_SLOT_COUNT).anyMatch(index -> {
            String field = String.format("class%dPlanQty", index);
            Integer incoming = (Integer) candidate.getFieldValueByFieldName(field);
            Integer stored = (Integer) existing.getFieldValueByFieldName(field);
            return !Objects.equals(incoming == null ? 0 : incoming, stored == null ? 0 : stored);
        });
    }

    private boolean hasPositiveStoredLhPlan(LhScheduleResult row) {
        if (row.getDailyPlanQty() != null && row.getDailyPlanQty() > 0) {
            return true;
        }
        return IntStream.rangeClosed(1, LhScheduleConstant.MAX_SHIFT_SLOT_COUNT)
                .mapToObj(index -> (Integer) row.getFieldValueByFieldName(String.format("class%dPlanQty", index)))
                .anyMatch(qty -> qty != null && qty > 0);
    }

    /**
     * 回填模板导入中缺失的 T 日胎胚库存。
     *
     * <p>Excel 已填写的库存保持不变；仅对库存为空且胎胚编码有效的记录，按工厂、
     * 排程日期前一天和胎胚编码查询 {@code T_CX_STOCK}，同一胎胚存在多条记录时汇总库存量。
     * 未查询到库存记录时按自动排程现有口径回填为 0。</p>
     *
     * @param resultList  本次待写入的导入排程结果
     * @param factoryCode 分厂编号
     * @param scheduleDate Excel 排程日期，即 T+1 日
     */
    private void fillMissingImportEmbryoStock(List<LhScheduleResult> resultList,
                                               String factoryCode,
                                               Date scheduleDate) {
        Set<String> embryoCodes = resultList.stream()
                .filter(Objects::nonNull)
                .filter(item -> Objects.isNull(item.getEmbryoStock()))
                .map(LhScheduleResult::getEmbryoCode)
                .filter(StringUtils::isNotBlank)
                .map(StringUtils::trim)
                .collect(Collectors.toSet());
        if (CollUtil.isEmpty(embryoCodes)) {
            return;
        }

        Date tDay = DateUtil.offsetDay(scheduleDate, -1);
        List<CxStock> stockList = cxStockMapper.selectList(new LambdaQueryWrapper<CxStock>()
                .eq(CxStock::getFactoryCode, factoryCode)
                .eq(CxStock::getStockDate, tDay)
                .in(CxStock::getEmbryoCode, embryoCodes));
        Map<String, Integer> embryoStockMap = stockList.stream()
                .filter(Objects::nonNull)
                .filter(stock -> StringUtils.isNotBlank(stock.getEmbryoCode()))
                .collect(Collectors.groupingBy(
                        stock -> stock.getEmbryoCode().trim(),
                        Collectors.summingInt(stock -> Objects.isNull(stock.getStockNum())
                                ? 0 : stock.getStockNum())));

        resultList.stream()
                .filter(Objects::nonNull)
                .filter(item -> Objects.isNull(item.getEmbryoStock()))
                .filter(item -> StringUtils.isNotBlank(item.getEmbryoCode()))
                .forEach(item -> item.setEmbryoStock(
                        embryoStockMap.getOrDefault(item.getEmbryoCode().trim(), 0)));
    }

    /**
     * 构建导入模板业务校验上下文。
     * <p>
     * 该方法只做批量数据加载和全局前置条件校验，不直接决定某一行是否可导入。
     * 这样可以避免在逐行校验时反复访问数据库，也可以把“月计划是否定稿”“工作日历是否生成”
     * 这类整批导入共用的失败原因提前返回。
     * </p>
     * <p>
     * 当前导入业务要求所有 SKU、物料编码相关匹配都必须叠加 factoryCode。
     * 因此上下文中的 Map/Set key 均使用 factoryCode + 业务编码拼接，避免不同工厂同编码数据串用。
     * </p>
     *
     * @param list         Excel 模板解析后的导入行，包含前一轮注解必填校验结果
     * @param factoryCode  本次导入选择的工厂编码
     * @param scheduleDate 本次导入选择的排程日期
     * @return 导入业务校验上下文，包含全局错误和逐行校验所需的主数据缓存
     */
    private ImportScheduleValidationContext buildImportScheduleValidationContext(List<LhScheduleResultTemplateImportVO> list,
                                                                                 String factoryCode,
                                                                                 Date scheduleDate) {
        ImportScheduleValidationContext context = new ImportScheduleValidationContext();
        // 按自然月解析排程日期所属月份，26 号不算跨月。
        int[] yearMonth = resolveImportPlanYearMonth(scheduleDate);
        context.year = yearMonth[0];
        context.month = yearMonth[1];

        // 排程窗口覆盖 scheduleDate-1 到 scheduleDate+1。
        // SKU 可能根据提前生产参数将窗口结束日之后的计划量提前排入当前窗口，
        // 因此导入月计划校验截止日还需叠加提前生产天数。
        Date windowEndDate = DateUtil.offsetDay(scheduleDate, LhScheduleConstant.SCHEDULE_DAYS - 2);
        int earlyProductionDaysThreshold = resolveImportEarlyProductionDaysThreshold(factoryCode);
        Date importPlanEndDate = DateUtil.offsetDay(windowEndDate, earlyProductionDaysThreshold);
        int[] endYearMonth = resolveImportPlanYearMonth(importPlanEndDate);
        context.nextMonthYear = endYearMonth[0];
        context.nextMonthMonth = endYearMonth[1];
        context.crossMonth = (context.year != context.nextMonthYear) || (context.month != context.nextMonthMonth);
        // 窗口开始日期（scheduleDate-1）也可能与 scheduleDate 不在同一自然月，
        // 此时需同时加载上个月的定稿月计划明细，否则向左跨月的物料会被误报。
        Date windowStartDate = DateUtil.offsetDay(scheduleDate, -(LhScheduleConstant.SCHEDULE_DAYS - 2));
        int[] startYearMonth = resolveImportPlanYearMonth(windowStartDate);
        context.prevMonthYear = startYearMonth[0];
        context.prevMonthMonth = startYearMonth[1];
        context.crossMonthPrev = (context.year != context.prevMonthYear) || (context.month != context.prevMonthMonth);

        // 仅基于第一轮基础校验通过的行提取批量查询条件；
        // 必填缺失、Excel 内重复等基础错误行已经标记为 -999，不参与业务主数据校验。
        List<LhScheduleResultTemplateImportVO> validRows = list.stream()
                .filter(Objects::nonNull)
                .filter(this::hasImportPlanValue)
                .filter(row -> !Objects.equals(row.getId(), -999L))
                .collect(Collectors.toList());
        Set<String> materialCodes = validRows.stream()
                .map(LhScheduleResultTemplateImportVO::getMaterialCode)
                .filter(StringUtils::isNotBlank)
                .map(StringUtils::trim)
                .collect(Collectors.toSet());
        Set<String> machineCodes = validRows.stream()
                .map(LhScheduleResultTemplateImportVO::getLhMachineCode)
                .filter(StringUtils::isNotBlank)
                .map(StringUtils::trim)
                .collect(Collectors.toSet());

        // 全局校验 1：排程日期对应业务月必须存在定稿生产版本。
        // 后续月计划明细和字段补全均依赖这个 productionVersion。
        context.finalVersion = getImportFinalProductionVersion(factoryCode, context.year, context.month);
        if (Objects.isNull(context.finalVersion) || StringUtils.isBlank(context.finalVersion.getProductionVersion())) {
            context.globalErrors.add(String.format("工厂%s，%s年%s月月计划未定稿", factoryCode, context.year, context.month));
            return context;
        }

        // 全局校验 1.1：跨月时窗口结束日期所在月也必须存在定稿生产版本。
        if (context.crossMonth) {
            context.finalVersionNextMonth = getImportFinalProductionVersion(factoryCode, context.nextMonthYear, context.nextMonthMonth);
            if (Objects.isNull(context.finalVersionNextMonth) || StringUtils.isBlank(context.finalVersionNextMonth.getProductionVersion())) {
                context.globalErrors.add(String.format("工厂%s，%s年%s月月计划未定稿（跨月）", factoryCode, context.nextMonthYear, context.nextMonthMonth));
                return context;
            }
        }
        // 全局校验 1.2：向左跨月时窗口开始日期所在月也必须存在定稿生产版本。
        if (context.crossMonthPrev) {
            context.finalVersionPrevMonth = getImportFinalProductionVersion(factoryCode, context.prevMonthYear, context.prevMonthMonth);
            if (Objects.isNull(context.finalVersionPrevMonth) || StringUtils.isBlank(context.finalVersionPrevMonth.getProductionVersion())) {
                context.globalErrors.add(String.format("工厂%s，%s年%s月月计划未定稿（左跨月）", factoryCode, context.prevMonthYear, context.prevMonthMonth));
                return context;
            }
        }

        // 全局校验 2：工作日历中必须已经生成硫化工序日历。
        // 硫化工序编码固定为 02，与 MdmWorkCalendar.procCode 字典保持一致。
        if (!hasLhWorkCalendar(factoryCode, context.year, context.month)) {
            context.globalErrors.add(String.format("工厂%s，%s年%s月工作日历中硫化工序未生成", factoryCode, context.year, context.month));
            return context;
        }
        // 全局校验 2.1：跨月时窗口结束日期所在月也必须已生成硫化工序日历。
        if (context.crossMonth && !hasLhWorkCalendar(factoryCode, context.nextMonthYear, context.nextMonthMonth)) {
            context.globalErrors.add(String.format("工厂%s，%s年%s月工作日历中硫化工序未生成（跨月）", factoryCode, context.nextMonthYear, context.nextMonthMonth));
            return context;
        }
        // 全局校验 2.2：向左跨月时窗口开始日期所在月也必须已生成硫化工序日历。
        if (context.crossMonthPrev && !hasLhWorkCalendar(factoryCode, context.prevMonthYear, context.prevMonthMonth)) {
            context.globalErrors.add(String.format("工厂%s，%s年%s月工作日历中硫化工序未生成（左跨月）", factoryCode, context.prevMonthYear, context.prevMonthMonth));
            return context;
        }

        // 批量加载逐行校验所需数据：
        // 1. 月计划定稿明细：用于确认 SKU 是否在月计划中，并取得产品状态 productStatus；
        // 2. 机台台账：用于确认机台存在且状态启用；
        // 3. 模具台账可用集合：用于确认 SKU 关联的模具号可用；
        // 4. SKU-模具关系：用于从物料编码找到应校验的模具号；
        // 5. SKU-示方关系：用于按物料编码+产品状态确认硫化示方号；
        // 6. SKU 双模日硫化能力：用于确认班产 classCapacity 有值。
        context.monthPlanMap = loadImportMonthPlanMap(factoryCode, context.year, context.month,
                context.finalVersion.getProductionVersion(), materialCodes);
        // 向右跨月时同时加载窗口结束日期所在月份的定稿月计划明细。
        if (context.crossMonth) {
            context.monthPlanMapNextMonth = loadImportMonthPlanMap(factoryCode, context.nextMonthYear, context.nextMonthMonth,
                    context.finalVersionNextMonth.getProductionVersion(), materialCodes);
        }
        // 向左跨月时同时加载窗口开始日期所在月份的定稿月计划明细。
        if (context.crossMonthPrev) {
            context.monthPlanMapPrevMonth = loadImportMonthPlanMap(factoryCode, context.prevMonthYear, context.prevMonthMonth,
                    context.finalVersionPrevMonth.getProductionVersion(), materialCodes);
        }
        context.machineInfoMap = loadImportMachineInfoMap(factoryCode, machineCodes);
        context.availableMouldCodeSet = loadImportAvailableMouldCodeSet(factoryCode, materialCodes);
        context.materialMouldRelMap = loadImportMaterialMouldRelMap(factoryCode, materialCodes);
        context.constructionRefMap = loadImportConstructionRefMap(factoryCode, materialCodes);
        context.classCapacityMaterialSet = loadImportClassCapacityMaterialSet(factoryCode, materialCodes);
        return context;
    }

    /**
     * 获取导入校验使用的 SKU 提前生产天数。
     * <p>
     * 复用自动排程参数解析口径，参数编码为 SYS0304028，缺失或非法时使用默认值 2。
     * </p>
     *
     * @param factoryCode 工厂编码
     * @return SKU 提前生产天数
     */
    private int resolveImportEarlyProductionDaysThreshold(String factoryCode) {
        LhScheduleContext context = new LhScheduleContext();
        context.setFactoryCode(factoryCode);
        scheduleConfigResolver.resolveAndAttach(context);
        return context.getScheduleConfig().getEarlyProductionDaysThreshold();
    }

    /**
     * 校验单行导入数据是否满足硫化排程导入业务前置条件。
     * <p>
     * 该方法只读取 {@link ImportScheduleValidationContext} 中已经批量加载好的缓存，
     * 不再直接访问数据库，避免导入行数较多时产生 N+1 查询。
     * </p>
     * <p>
     * 返回错误时，该行不会进入 insertList；返回空集合时，该行才会被转换为 LhScheduleResult。
     * 这对应需求中的“只导入存在硫化示方号的 SKU”“只导入存在班产的 SKU”。
     * </p>
     *
     * @param row     当前导入行
     * @param context 批量导入校验上下文
     * @return 当前行业务错误列表，空集合表示可以导入
     */
    private List<String> validateImportBusinessRow(LhScheduleResultTemplateImportVO row,
                                                   ImportScheduleValidationContext context) {
        List<String> errors = new ArrayList<>();
        String factoryCode = StringUtils.trim(row.getFactoryCode());
        String materialCode = StringUtils.trim(row.getMaterialCode());
        String machineCode = StringUtils.trim(row.getLhMachineCode());
        String materialKey = buildMaterialFactoryKey(factoryCode, materialCode);

        // 校验机台是否可用：
        // 先按 factoryCode + machineCode 找硫化机台台账，再按 sys_enable_disable 字典判断启用状态。
        LhMachineInfo machineInfo = context.machineInfoMap.get(buildMachineFactoryKey(factoryCode, machineCode));
        if (Objects.isNull(machineInfo)) {
            errors.add(String.format("机台%s不存在", machineCode));
        } else if (!MachineStatusUtil.isEnabled(machineInfo.getStatus())) {
            errors.add(String.format("机台%s状态不可用", machineCode));
        }

        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Integer planQty = (Integer) row.getFieldValueByFieldName(String.format("class%dPlanQty", shift));
            if (planQty == null || planQty <= 0) {
                continue;
            }
            String side = StringUtils.trimToEmpty((String) row.getFieldValueByFieldName(
                    String.format("class%dLeftRightMould", shift)));
            String recipeType = (String) row.getFieldValueByFieldName(String.format("class%dLhType", shift));
            if (StringUtils.isBlank(recipeType)) {
                errors.add(MessageFormat.format(I18nUtil.getMessage("ui.lh.import.shift.recipeRequired"), shift));
            }
            if (machineInfo == null) {
                continue;
            }
            Integer mouldCount = machineInfo.getMaxMoldNum();
            boolean validSide = Integer.valueOf(2).equals(mouldCount) && "LR".equals(side)
                    || Integer.valueOf(1).equals(mouldCount) && ("L".equals(side) || "R".equals(side));
            if (!validSide) {
                errors.add(MessageFormat.format(I18nUtil.getMessage("ui.lh.import.shift.mouldSideInvalid"), shift));
            } else if (Integer.valueOf(1).equals(mouldCount)
                    && (machineCode.endsWith("L") && !"L".equals(side)
                    || machineCode.endsWith("R") && !"R".equals(side))) {
                errors.add(MessageFormat.format(I18nUtil.getMessage("ui.lh.import.shift.machineSideMismatch"), shift));
            }
        }

        // 校验模具号是否可用：
        // 先通过 SKU-模具关系表按 factoryCode + materialCode 找到所有模具号，
        // 再到模具台账可用集合中确认这些模具号是否存在且 mouldStatus=1。
//        List<String> mouldCodes = context.materialMouldRelMap.getOrDefault(materialKey, Collections.emptyList());
//        if (CollUtil.isEmpty(mouldCodes)) {
//            errors.add(String.format("SKU%s未维护模具关系", materialCode));
//        } else {
//            List<String> unavailableMouldCodes = mouldCodes.stream()
//                    .filter(mouldCode -> !context.availableMouldCodeSet.contains(buildMouldFactoryKey(factoryCode, mouldCode)))
//                    .distinct()
//                    .collect(Collectors.toList());
//            if (CollUtil.isNotEmpty(unavailableMouldCodes)) {
//                errors.add(String.format("SKU%s模具号不可用：%s", materialCode, String.join(",", unavailableMouldCodes)));
//            }
//        }

        // 校验硫化示方号是否存在：
        // 需求要求“通过月计划中物料编码+产品状态到 SKU 与示方关系校验硫化示方号”。
        // 因此这里先从月计划明细拿 productStatus，再通过 SkuConstructionRefResolverUtil 统一降级匹配
        // （正规S→量试T→试制X；量试T→试制X；试制X 不降级），与自动排程和 SkuConstructionValidator 使用同一套规则。
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = context.monthPlanMap.get(materialKey);
        // 向右跨月时，如果主月定稿表中找不到，尝试从窗口结束日期所在月份的定稿表中查找
        if (CollUtil.isEmpty(monthPlanList) && context.crossMonth) {
            monthPlanList = context.monthPlanMapNextMonth.get(materialKey);
        }
        // 向左跨月时，如果主月和右跨月定稿表中都找不到，尝试从窗口开始日期所在月份的定稿表中查找
        if (CollUtil.isEmpty(monthPlanList) && context.crossMonthPrev) {
            monthPlanList = context.monthPlanMapPrevMonth.get(materialKey);
        }
        if (CollUtil.isEmpty(monthPlanList)) {
            errors.add(String.format("月计划中不存在SKU%s", materialCode));
        } else {
            boolean hasValidRef = monthPlanList.stream()
                    .anyMatch(mp -> SkuConstructionRefResolverUtil
                            .resolveCuringRecipeRef(materialCode, mp.getProductStatus(),
                                    context.constructionRefMap) != null);
            if (!hasValidRef) {
                errors.add(String.format("SKU%s不存在硫化示方号", materialCode));
            }
        }

        // 校验班产是否有值：
        // MdmSkuLhCapacity.classCapacity 必须存在且大于 0，否则该 SKU 不导入，仅输出错误提示。
        if (!context.classCapacityMaterialSet.contains(materialKey)) {
            errors.add(String.format("SKU%s未维护班产", materialCode));
        }
        return errors;
    }

    /**
     * 根据排程日期解析对应的自然年月。
     * <p>
     * 按自然月计算，26 号不算跨月。
     * 排程窗口 t-1~t+1 的跨月判断由调用方通过比较 scheduleDate 和 windowEndDate 的自然月实现。
     * </p>
     *
     * @param scheduleDate 排程日期
     * @return int[0]=自然年份，int[1]=自然月份
     */
    private int[] resolveImportPlanYearMonth(Date scheduleDate) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(scheduleDate);
        return new int[]{calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1};
    }

    /**
     * 查询导入排程日期对应业务月的定稿生产版本。
     * <p>
     * 月计划明细表按 productionVersion 匹配；如果这里没有定稿版本，则整批导入无法继续。
     * 多条定稿数据异常存在时，取更新时间和 ID 最新的一条，与字段补全服务中的查询策略保持一致。
     * </p>
     *
     * @param factoryCode 工厂编码
     * @param year        业务年份
     * @param month       业务月份
     * @return 定稿生产版本，未找到返回 null
     */
    private MpFactoryProductionVersion getImportFinalProductionVersion(String factoryCode, int year, int month) {
        return mpFactoryProductionVersionMapper.selectOne(new LambdaQueryWrapper<MpFactoryProductionVersion>()
                .eq(MpFactoryProductionVersion::getFactoryCode, factoryCode)
                .eq(MpFactoryProductionVersion::getYear, year)
                .eq(MpFactoryProductionVersion::getMonth, month)
                .eq(MpFactoryProductionVersion::getIsFinal, "1")
                .eq(MpFactoryProductionVersion::getIsDelete, DeleteFlagEnum.NORMAL.getCode())
                .orderByDesc(MpFactoryProductionVersion::getUpdateTime)
                .orderByDesc(MpFactoryProductionVersion::getId)
                .last("LIMIT 1"));
    }

    /**
     * 判断指定工厂、业务年月是否已经生成硫化工作日历。
     * <p>
     * MdmWorkCalendar.procCode=02 表示硫化工序。这里只校验是否存在有效记录，
     * 不逐日校验开停产标识；导入前置条件关注的是该月该工序日历是否已生成。
     * </p>
     *
     * @param factoryCode 工厂编码
     * @param year        业务年份
     * @param month       业务月份
     * @return true 表示已生成硫化工序日历
     */
    private boolean hasLhWorkCalendar(String factoryCode, int year, int month) {
        return mdmWorkCalendarMapper.selectCount(new LambdaQueryWrapper<MdmWorkCalendar>()
                .eq(MdmWorkCalendar::getFactoryCode, factoryCode)
                .eq(MdmWorkCalendar::getYear, year)
                .eq(MdmWorkCalendar::getMonth, month)
                .eq(MdmWorkCalendar::getProcCode, "02")
                .eq(MdmWorkCalendar::getIsDelete, DeleteFlagEnum.NORMAL.getCode())) > 0;
    }

    /**
     * 加载本次导入 SKU 在定稿月计划中的明细。
     * <p>
     * 返回结果按 factoryCode + materialCode 组织，逐行校验时用于确认 SKU 是否属于定稿月计划，
     * 同时提供 productStatus 给“SKU 与示方关系”校验使用。
     * </p>
     *
     * @param factoryCode       工厂编码
     * @param year              业务年份
     * @param month             业务月份
     * @param productionVersion 定稿生产版本
     * @param materialCodes     本次导入涉及的物料编码集合
     * @return key=factoryCode|materialCode，value=月计划定稿明细
     */
    private Map<String, List<FactoryMonthPlanProductionFinalResult>> loadImportMonthPlanMap(String factoryCode,
                                                                                            int year,
                                                                                            int month,
                                                                                            String productionVersion,
                                                                                            Set<String> materialCodes) {
        if (CollUtil.isEmpty(materialCodes)) {
            return Collections.emptyMap();
        }
        List<FactoryMonthPlanProductionFinalResult> monthPlanList = monthPlanMapper.selectList(new LambdaQueryWrapper<FactoryMonthPlanProductionFinalResult>()
                .eq(FactoryMonthPlanProductionFinalResult::getFactoryCode, factoryCode)
                .eq(FactoryMonthPlanProductionFinalResult::getYear, year)
                .eq(FactoryMonthPlanProductionFinalResult::getMonth, month)
                .eq(FactoryMonthPlanProductionFinalResult::getProductionVersion, productionVersion)
                .in(FactoryMonthPlanProductionFinalResult::getMaterialCode, materialCodes)
                .eq(FactoryMonthPlanProductionFinalResult::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return monthPlanList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .collect(Collectors.groupingBy(item -> buildMaterialFactoryKey(item.getFactoryCode(), item.getMaterialCode())));
    }

    /**
     * 加载本次导入涉及的硫化机台台账。
     * <p>
     * 这里只加载存在的机台记录，是否启用在逐行校验中通过 MachineStatusUtil 判断。
     * </p>
     *
     * @param factoryCode  工厂编码
     * @param machineCodes 本次导入涉及的机台编码集合
     * @return key=factoryCode|machineCode，value=机台台账
     */
    private Map<String, LhMachineInfo> loadImportMachineInfoMap(String factoryCode, Set<String> machineCodes) {
        if (CollUtil.isEmpty(machineCodes)) {
            return Collections.emptyMap();
        }
        List<LhMachineInfo> machineInfoList = lhMachineInfoMapper.selectList(new LambdaQueryWrapper<LhMachineInfo>()
                .eq(LhMachineInfo::getFactoryCode, factoryCode)
                .in(LhMachineInfo::getMachineCode, machineCodes)
                .eq(LhMachineInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return machineInfoList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMachineCode()))
                .collect(Collectors.toMap(item -> buildMachineFactoryKey(item.getFactoryCode(), item.getMachineCode()),
                        item -> item, (a, b) -> a));
    }

    /**
     * 加载 SKU 与模具号关系。
     * <p>
     * 一个 SKU 可能关联多个模具号，所以返回值是 List。逐行校验时会检查该 SKU 的所有关联模具号
     * 是否均存在于“可用模具集合”中。
     * </p>
     *
     * @param factoryCode   工厂编码
     * @param materialCodes 本次导入涉及的物料编码集合
     * @return key=factoryCode|materialCode，value=该 SKU 关联的模具号列表
     */
    private Map<String, List<String>> loadImportMaterialMouldRelMap(String factoryCode, Set<String> materialCodes) {
        if (CollUtil.isEmpty(materialCodes)) {
            return Collections.emptyMap();
        }
        List<MdmSkuMouldRel> mouldRelList = mdmSkuMouldRelMapper.selectList(new LambdaQueryWrapper<MdmSkuMouldRel>()
                .eq(MdmSkuMouldRel::getFactoryCode, factoryCode)
                .in(MdmSkuMouldRel::getMaterialCode, materialCodes)
                .eq(MdmSkuMouldRel::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return mouldRelList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .filter(item -> StringUtils.isNotBlank(item.getMouldCode()))
                .collect(Collectors.groupingBy(item -> buildMaterialFactoryKey(item.getFactoryCode(), item.getMaterialCode()),
                        Collectors.mapping(item -> StringUtils.trim(item.getMouldCode()), Collectors.toList())));
    }

    /**
     * 加载本次导入 SKU 关联的可用模具号集合。
     * <p>
     * 查询步骤：
     * 1. 通过 MdmSkuMouldRel 找出本次导入物料编码关联的所有模具号；
     * 2. 通过 MdmModelInfo 按 factoryCode + mouldCode 查询模具台账；
     * 3. 只保留 mouldStatus=1 的可用模具。
     * </p>
     *
     * @param factoryCode   工厂编码
     * @param materialCodes 本次导入涉及的物料编码集合
     * @return key=factoryCode|mouldCode 的可用模具集合
     */
    private Set<String> loadImportAvailableMouldCodeSet(String factoryCode, Set<String> materialCodes) {
        Map<String, List<String>> materialMouldRelMap = loadImportMaterialMouldRelMap(factoryCode, materialCodes);
        Set<String> mouldCodes = materialMouldRelMap.values().stream()
                .flatMap(Collection::stream)
                .filter(StringUtils::isNotBlank)
                .collect(Collectors.toSet());
        if (CollUtil.isEmpty(mouldCodes)) {
            return Collections.emptySet();
        }
        List<MdmModelInfo> mouldInfoList = mdmModelInfoMapper.selectList(new LambdaQueryWrapper<MdmModelInfo>()
                .eq(MdmModelInfo::getFactoryCode, factoryCode)
                .in(MdmModelInfo::getMouldCode, mouldCodes)
                .eq(MdmModelInfo::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return mouldInfoList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMouldCode()))
                .filter(item -> MouldStatusUtil.isEnabled(item.getMouldStatus()))
                .map(item -> buildMouldFactoryKey(item.getFactoryCode(), item.getMouldCode()))
                .collect(Collectors.toSet());
    }

    /**
     * 加载存在有效硫化示方号的 SKU 与示方书关系 Map。
     * <p>
     * 只有 MdmSkuConstructionRef.lhNo 不为空的记录才视为“硫化示方号存在”。
     * key 为 materialCode + "::" + trialStatus，与 SkuConstructionRefResolverUtil 约定一致，
     * 供校验阶段统一降级匹配使用。
     * </p>
     *
     * @param factoryCode   工厂编码
     * @param materialCodes 本次导入涉及的物料编码集合
     * @return key=materialCode::trialStatus 的示方关系 Map
     */
    private Map<String, MdmSkuConstructionRef> loadImportConstructionRefMap(String factoryCode, Set<String> materialCodes) {
        if (CollUtil.isEmpty(materialCodes)) {
            return Collections.emptyMap();
        }
        List<MdmSkuConstructionRef> refList = mdmSkuConstructionRefMapper.selectList(new LambdaQueryWrapper<MdmSkuConstructionRef>()
                .eq(MdmSkuConstructionRef::getFactoryCode, factoryCode)
                .in(MdmSkuConstructionRef::getMaterialCode, materialCodes)
                .eq(MdmSkuConstructionRef::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return refList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .filter(item -> StringUtils.isNotBlank(item.getLhNo()))
                .collect(Collectors.toMap(
                        item -> item.getMaterialCode() + "::" + StringUtils.trimToEmpty(item.getTrialStatus()),
                        item -> item,
                        (a, b) -> a));
    }

    /**
     * 加载已维护有效班产的 SKU 集合。
     * <p>
     * MdmSkuLhCapacity.classCapacity 为空或小于等于 0 都视为未维护有效班产。
     * 这类 SKU 会写入导入失败日志，不进入本次排程结果。
     * </p>
     *
     * @param factoryCode   工厂编码
     * @param materialCodes 本次导入涉及的物料编码集合
     * @return key=factoryCode|materialCode 的有效班产 SKU 集合
     */
    private Set<String> loadImportClassCapacityMaterialSet(String factoryCode, Set<String> materialCodes) {
        if (CollUtil.isEmpty(materialCodes)) {
            return Collections.emptySet();
        }
        List<MdmSkuLhCapacity> capacityList = mdmSkuLhCapacityMapper.selectList(new LambdaQueryWrapper<MdmSkuLhCapacity>()
                .eq(MdmSkuLhCapacity::getFactoryCode, factoryCode)
                .in(MdmSkuLhCapacity::getMaterialCode, materialCodes)
                .eq(MdmSkuLhCapacity::getIsDelete, DeleteFlagEnum.NORMAL.getCode()));
        return capacityList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .filter(item -> Objects.nonNull(item.getClassCapacity()) && item.getClassCapacity() > 0)
                .map(item -> buildMaterialFactoryKey(item.getFactoryCode(), item.getMaterialCode()))
                .collect(Collectors.toSet());
    }

    /**
     * 构建物料维度缓存 key。
     * <p>所有 SKU/物料编码匹配均叠加 factoryCode，避免跨工厂同物料编码误匹配。</p>
     */
    private String buildMaterialFactoryKey(String factoryCode, String materialCode) {
        return StringUtils.trimToEmpty(factoryCode) + "|" + StringUtils.trimToEmpty(materialCode);
    }

    /**
     * 构建机台维度缓存 key。
     * <p>机台编码按工厂隔离，避免不同工厂同机台编码误匹配。</p>
     */
    private String buildMachineFactoryKey(String factoryCode, String machineCode) {
        return StringUtils.trimToEmpty(factoryCode) + "|" + StringUtils.trimToEmpty(machineCode);
    }

    /**
     * 构建模具维度缓存 key。
     * <p>模具号可用性校验必须叠加 factoryCode。</p>
     */
    private String buildMouldFactoryKey(String factoryCode, String mouldCode) {
        return StringUtils.trimToEmpty(factoryCode) + "|" + StringUtils.trimToEmpty(mouldCode);
    }

    /**
     * 导入模板业务校验上下文。
     * <p>
     * 该对象只在一次 importScheduleTemplate 调用内使用，用于保存整批导入共用的校验结果和主数据缓存。
     * globalErrors 表示整批导入无法继续的错误；其余 Map/Set 供逐行校验使用。
     * </p>
     */
    private static class ImportScheduleValidationContext {
        /**
         * 按 26 号切月规则解析得到的月计划业务年份。
         */
        private int year;
        /**
         * 按 26 号切月规则解析得到的月计划业务月份。
         */
        private int month;
        /**
         * 当前工厂、业务年月对应的定稿生产版本。
         */
        private MpFactoryProductionVersion finalVersion;
        /**
         * 排程窗口结束日期对应的业务年份（跨月时与 year 不同）。
         */
        private int nextMonthYear;
        /**
         * 排程窗口结束日期对应的业务月份（跨月时与 month 不同）。
         */
        private int nextMonthMonth;
        /**
         * 排程窗口开始日期对应的业务年份（左跨月时与 year 不同）。
         */
        private int prevMonthYear;
        /**
         * 排程窗口开始日期对应的业务月份（左跨月时与 month 不同）。
         */
        private int prevMonthMonth;
        /**
         * 是否向右跨月（窗口结束日期所在月份与 scheduleDate 所在月份不同）。
         */
        private boolean crossMonth;
        /**
         * 是否向左跨月（窗口开始日期所在月份与 scheduleDate 所在月份不同）。
         */
        private boolean crossMonthPrev;
        /**
         * 向右跨月时窗口结束日期所在月份的定稿生产版本。
         */
        private MpFactoryProductionVersion finalVersionNextMonth;
        /**
         * 向左跨月时窗口开始日期所在月份的定稿生产版本。
         */
        private MpFactoryProductionVersion finalVersionPrevMonth;
        /**
         * 整批导入级错误，例如月计划未定稿、硫化工作日历未生成。
         */
        private List<String> globalErrors = new ArrayList<>();
        /**
         * 定稿月计划明细缓存，key=factoryCode|materialCode，同物料（不同产品状态）全部保留。
         */
        private Map<String, List<FactoryMonthPlanProductionFinalResult>> monthPlanMap = new HashMap<>();
        /**
         * 向右跨月时窗口结束日期所在月份的定稿月计划明细缓存，key=factoryCode|materialCode。
         */
        private Map<String, List<FactoryMonthPlanProductionFinalResult>> monthPlanMapNextMonth = new HashMap<>();
        /**
         * 向左跨月时窗口开始日期所在月份的定稿月计划明细缓存，key=factoryCode|materialCode。
         */
        private Map<String, List<FactoryMonthPlanProductionFinalResult>> monthPlanMapPrevMonth = new HashMap<>();
        /**
         * 硫化机台台账缓存，key=factoryCode|machineCode。
         */
        private Map<String, LhMachineInfo> machineInfoMap = new HashMap<>();
        /**
         * SKU 与模具关系缓存，key=factoryCode|materialCode，value=模具号列表。
         */
        private Map<String, List<String>> materialMouldRelMap = new HashMap<>();
        /**
         * 可用模具号集合，key=factoryCode|mouldCode。
         */
        private Set<String> availableMouldCodeSet = new HashSet<>();
        /**
         * 有效硫化示方关系 Map，key=materialCode::trialStatus，value=MdmSkuConstructionRef。
         */
        private Map<String, MdmSkuConstructionRef> constructionRefMap = new HashMap<>();
        /**
         * 已维护有效班产的 SKU 集合，key=factoryCode|materialCode。
         */
        private Set<String> classCapacityMaterialSet = new HashSet<>();
    }

    private List<String> validateImportRow(LhScheduleResultTemplateImportVO row,
                                           String factoryCode,
                                           Date scheduleDate,
                                           Set<String> importUniqueKeys,
                                           Integer rowNum) {
        List<String> errors = new ArrayList<>();
        if (Objects.isNull(row)) {
            errors.add(buildRequiredMessage(rowNum, "ui.data.column.import.errorRow", "row"));
            return errors;
        }
        if (StringUtils.isBlank(row.getLhMachineCode())) {
            errors.add(buildRequiredMessage(rowNum, "ui.data.column.lhScheduleResult.lhMachineCode", "lhMachineCode"));
        }
        if (StringUtils.isBlank(row.getMaterialCode())) {
            errors.add(buildRequiredMessage(rowNum, "ui.data.column.lhScheduleResult.materialCode", "materialCode"));
        }
        if (errors.isEmpty()) {
            String uniqueKey = this.buildImportUniqueKey(factoryCode, scheduleDate, row.getLhMachineCode(),
                    row.getMaterialCode(), row.getLeftRightMould(), row.getMaterialDesc(),
                    row.getMainMaterialDesc(), row.getChangedTrialStatus());
            if (!importUniqueKeys.add(uniqueKey)) {
                errors.add(I18nUtil.getMessage("ui.data.message.lhScheduleResult.import.excel.repeat.key"));
            }
        }
        return errors;
    }

    private String buildRequiredMessage(Integer rowNum, String fieldI18nKey, String fallbackFieldName) {
        String requiredMsg = I18nUtil.getMessage("import.validated.required");
        String fieldName = I18nUtil.getMessage(fieldI18nKey);
        if (StringUtils.isBlank(fieldName) || StringUtils.equals(fieldName, fieldI18nKey)) {
            fieldName = fallbackFieldName;
        }
        return String.format(requiredMsg, rowNum, fieldName);
    }


    private String buildImportUniqueKey(LhScheduleResult result) {
        return this.buildImportUniqueKey(result.getFactoryCode(), result.getScheduleDate(),
                result.getLhMachineCode(), result.getMaterialCode(), result.getLeftRightMould(),
                result.getMaterialDesc(), result.getMainMaterialDesc(), result.getChangedTrialStatus());
    }

    private String buildImportUniqueKey(String factoryCode, Date scheduleDate, String lhMachineCode,
                                        String materialCode, String leftRightMould, String materialDesc,
                                        String mainMaterialDesc, String changedTrialStatus) {
        return StringUtils.defaultString(factoryCode).trim() + "|"
                + DateUtil.format(DateUtil.beginOfDay(scheduleDate), "yyyy-MM-dd") + "|"
                + StringUtils.defaultString(lhMachineCode).trim() + "|"
                + StringUtils.defaultString(materialCode).trim() + "|"
                + StringUtils.defaultString(leftRightMould).trim() + "|"
                + StringUtils.defaultString(materialDesc).trim() + "|"
                + StringUtils.defaultString(mainMaterialDesc).trim() + "|"
                + StringUtils.defaultString(changedTrialStatus).trim();
    }

    private String resolveImportLeftRightMould(LhScheduleResultTemplateImportVO row) {
        return Stream.of(row.getLeftRightMould(), row.getClass1LeftRightMould(), row.getClass2LeftRightMould(),
                row.getClass3LeftRightMould(), row.getClass4LeftRightMould(),
                row.getClass5LeftRightMould(), row.getClass6LeftRightMould(),
                row.getClass7LeftRightMould(), row.getClass8LeftRightMould())
                .filter(StringUtils::isNotBlank).findFirst().orElse(null);
    }

    private void fillImportChangedTrialStatus(LhScheduleResultTemplateImportVO row) {
        if (Objects.isNull(row)) {
            return;
        }
        String changedTrialStatus = Stream.of(
                row.getClass1IsEnd(),
                row.getClass2IsEnd(),
                row.getClass3IsEnd(),
                row.getClass4IsEnd(),
                row.getClass5IsEnd(),
                row.getClass6IsEnd(),
                row.getClass7IsEnd(),
                row.getClass8IsEnd()
        ).filter(StringUtils::isNotBlank).findFirst().orElse(null);
        if (StringUtils.isNotBlank(changedTrialStatus)) {
            row.setChangedTrialStatus(this.resolveImportProductStatus(changedTrialStatus));
        }
    }

    /**
     * 将 Excel 班次类型转换为导入唯一性使用的产品状态。
     *
     * @param changedTrialStatus Excel 类型：0-正常、1-收尾、2-量试、3-试验/试制
     * @return 产品状态：S-正规、T-量试、X-试制；未知类型返回空
     */
    private String resolveImportProductStatus(String changedTrialStatus) {
        switch (changedTrialStatus) {
            case "0":
            case "1":
                return TrialStatusEnum.FORMAL.getCode();
            case "2":
                return TrialStatusEnum.MASS_TRIAL.getCode();
            case "3":
                return TrialStatusEnum.TRIAL.getCode();
            default:
                return null;
        }
    }

    private void copyImportRowToEntity(LhScheduleResultTemplateImportVO source, LhScheduleResult target) {
        target.setLhMachineName(source.getLhMachineName());
        // 模板按 8 个班次分别维护示方类型，导入时取第一个合法的示方类型(S/T/X)作为主业务口径。
        // 兜底顺序：CLASSx_LH_TYPE（硫化示方书类型）→ CHANGED_TRIAL_STATUS（类型栏位，0/1/2/3 由
        // fillImportChangedTrialStatus 转成产品状态 S/T/X）。
        // 仅接受合法标记值（忽略大小写，统一转大写），Excel 误填的中文/脏值（如'收尾'）不作为产品状态，
        // 避免污染 PRODUCT_STATUS（历史缺陷：脏值直写后导致下发MES示方类型传'00'）
        String scheduleType = Stream.of(
                source.getClass1LhType(),
                source.getClass2LhType(),
                source.getClass3LhType(),
                source.getClass4LhType(),
                source.getClass5LhType(),
                source.getClass6LhType(),
                source.getClass7LhType(),
                source.getClass8LhType(),
                source.getChangedTrialStatus()
        ).filter(ConstructionStageEnum::isValidMarkFlag).findFirst().map(String::toUpperCase).orElse(null);
        target.setProductStatus(scheduleType);

        target.setLeftRightMould(this.resolveImportLeftRightMould(source));

        target.setSpecCode(source.getSpecCode());
        target.setEmbryoCode(source.getEmbryoCode());
        target.setStructureName(source.getStructureName());
        target.setMaterialDesc(source.getMaterialDesc());
        target.setMainMaterialDesc(source.getMainMaterialDesc());
        target.setEmbryoStock(source.getEmbryoStock());
        target.setSpecDesc(source.getSpecDesc());
        target.setLhTime(source.getLhTime());
        target.setMouldSurplusQty(source.getMouldSurplusQty());
        // 忽略 Excel N 列静态硫化班产，显式置空后交由 fillScheduleResultFields 统一按系统主数据回填
        target.setSingleMouldShiftQty(null);
        target.setDailyPlanQty(source.getDailyPlanQty());
        target.setTotalDailyPlanQty(source.getDailyPlanQty());
        target.setRemark(source.getRemark());
        target.setChangedTrialStatus(source.getChangedTrialStatus());

        target.setClass1PlanQty(source.getClass1PlanQty());
        target.setClass1FinishQty(source.getClass1FinishQty());
        target.setClass1Analysis(source.getClass1Analysis());
        target.setClass1IsEnd(source.getClass1IsEnd());
        target.setClass1LhType(source.getClass1LhType());
        target.setClass2PlanQty(source.getClass2PlanQty());
        target.setClass2FinishQty(source.getClass2FinishQty());
        target.setClass2Analysis(source.getClass2Analysis());
        target.setClass2IsEnd(source.getClass2IsEnd());
        target.setClass2LhType(source.getClass2LhType());
        target.setClass3PlanQty(source.getClass3PlanQty());
        target.setClass3FinishQty(source.getClass3FinishQty());
        target.setClass3Analysis(source.getClass3Analysis());
        target.setClass3IsEnd(source.getClass3IsEnd());
        target.setClass3LhType(source.getClass3LhType());
        target.setClass4PlanQty(source.getClass4PlanQty());
        target.setClass4FinishQty(source.getClass4FinishQty());
        target.setClass4Analysis(source.getClass4Analysis());
        target.setClass4IsEnd(source.getClass4IsEnd());
        target.setClass4LhType(source.getClass4LhType());
        target.setClass5PlanQty(source.getClass5PlanQty());
        target.setClass5FinishQty(source.getClass5FinishQty());
        target.setClass5Analysis(source.getClass5Analysis());
        target.setClass5IsEnd(source.getClass5IsEnd());
        target.setClass5LhType(source.getClass5LhType());
        target.setClass6PlanQty(source.getClass6PlanQty());
        target.setClass6FinishQty(source.getClass6FinishQty());
        target.setClass6Analysis(source.getClass6Analysis());
        target.setClass6IsEnd(source.getClass6IsEnd());
        target.setClass6LhType(source.getClass6LhType());
        target.setClass7PlanQty(source.getClass7PlanQty());
        target.setClass7FinishQty(source.getClass7FinishQty());
        target.setClass7Analysis(source.getClass7Analysis());
        target.setClass7IsEnd(source.getClass7IsEnd());
        target.setClass7LhType(source.getClass7LhType());
        target.setClass8PlanQty(source.getClass8PlanQty());
        target.setClass8FinishQty(source.getClass8FinishQty());
        target.setClass8Analysis(source.getClass8Analysis());
        target.setClass8IsEnd(source.getClass8IsEnd());
        target.setClass8LhType(source.getClass8LhType());

        target.setScheduleType(normalizeScheduleTypeCode(source.getScheduleType()));
        if (StringUtils.isNotBlank(source.getIsFirst())) {
            target.setIsFirst(source.getIsFirst());
        }
        if (StringUtils.isNotBlank(source.getIsEnd())) {
            target.setIsEnd(source.getIsEnd());
        }
        // 施工阶段：由班次示方类型(S/T/X)转换为施工阶段编码(S→03、T→02、X→01)后写入，
        // 不再将标记值原样写入 CONSTRUCTION_STAGE（历史缺陷：标记值'T'/'收尾'等直写后，
        // 下发MES时 getInstance 兜底成 NO_CONSTRUCTION 导致示方类型传'00'）；
        // 示方类型全空或非法时不写，交由 fillScheduleResultFields 按月计划口径回填
        String constructionStage = Stream.of(
                source.getClass1LhType(),
                source.getClass2LhType(),
                source.getClass3LhType(),
                source.getClass4LhType(),
                source.getClass5LhType(),
                source.getClass6LhType(),
                source.getClass7LhType(),
                source.getClass8LhType()
        ).filter(ConstructionStageEnum::isValidMarkFlag).findFirst().map(ConstructionStageEnum::markFlagToStage).orElse(null);
        if (constructionStage != null) {
            target.setConstructionStage(constructionStage);
        }
        if (StringUtils.isNotBlank(source.getScheduleOrder())) {
            target.setScheduleOrder(source.getScheduleOrder());
        }
    }

    private String normalizeScheduleTypeCode(String scheduleType) {
        if (StringUtils.isBlank(scheduleType)) {
            return scheduleType;
        }
        String value = scheduleType.trim();
        if ("01".equals(value) || "1".equals(value) || "\u7eed\u4f5c".equals(value)) {
            return "01";
        }
        if ("02".equals(value) || "2".equals(value) || "\u65b0\u589e".equals(value)) {
            return "02";
        }
        return convertScheduleTypeCode(value);
    }

    private String convertScheduleTypeCode(String scheduleType) {
        if (StringUtils.isBlank(scheduleType)) {
            return scheduleType;
        }
        String value = scheduleType.trim();
        if ("续作".equals(value)) {
            return "01";
        }
        if ("新增".equals(value)) {
            return "02";
        }
        return value;
    }

    private Map<Integer, Date[]> buildShiftTimeMap(Date scheduleDate) {
        Map<Integer, Date[]> shiftTimeMap = new HashMap<>(16);
        List<LhScheduleShiftDateVO> shiftDates = listScheduleShiftDates(scheduleDate);
        for (LhScheduleShiftDateVO shiftDateVO : shiftDates) {
            if (Objects.isNull(shiftDateVO) || Objects.isNull(shiftDateVO.getShift())) {
                continue;
            }
            int shift = shiftDateVO.getShift();
            Date shiftDate = parseShiftDate(scheduleDate, shiftDateVO.getShiftDate());
            if (Objects.isNull(shiftDate)) {
                continue;
            }
            Date[] shiftRange = resolveShiftRange(shift, shiftDate);
            shiftTimeMap.put(shift, shiftRange);
        }
        return shiftTimeMap;
    }

    private Date parseShiftDate(Date scheduleDate, String monthDay) {
        if (StringUtils.isBlank(monthDay)) {
            return null;
        }
        Date reference = DateUtil.beginOfDay(scheduleDate);
        Date parsed = DateUtil.parse(DateUtil.year(reference) + "/" + monthDay.trim(), "yyyy/MM/dd");
        // 班次标题只有“MM/dd”，年份需按排程窗口归属：窗口为排程日期前 1 天至后 1 天，
        // 取与排程日期最接近的年份即可同时覆盖跨年（12/31、01/01）。
        // 不能因为日期晚于排程日期就整体减一年，否则窗口内第三天（如排程日期次日）的
        // 班次时间会被算到上一年，导入后 class6~class8 的时间出现去年的年份。
        Date nearestDate = DateUtil.beginOfDay(parsed);
        long nearestDiff = Math.abs(nearestDate.getTime() - reference.getTime());
        for (int yearOffset : new int[]{-1, 1}) {
            Date candidate = DateUtil.beginOfDay(DateUtil.offsetYear(parsed, yearOffset));
            long diff = Math.abs(candidate.getTime() - reference.getTime());
            if (diff < nearestDiff) {
                nearestDate = candidate;
                nearestDiff = diff;
            }
        }
        return nearestDate;
    }

    private Date[] resolveShiftRange(int shift, Date shiftDate) {
        boolean nightShift = shift == 3 || shift == 6;
        boolean morningShift = shift == 1 || shift == 4 || shift == 7;
        boolean afternoonShift = shift == 2 || shift == 5 || shift == 8;

        if (nightShift) {
            Date start = DateUtil.offsetHour(DateUtil.offsetDay(shiftDate, -1), LhScheduleConstant.NIGHT_SHIFT_START_HOUR);
            Date end = DateUtil.offsetHour(shiftDate, LhScheduleConstant.MORNING_SHIFT_START_HOUR);
            return new Date[]{start, end};
        }
        if (morningShift) {
            Date start = DateUtil.offsetHour(shiftDate, LhScheduleConstant.MORNING_SHIFT_START_HOUR);
            Date end = DateUtil.offsetHour(shiftDate, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR);
            return new Date[]{start, end};
        }
        if (afternoonShift) {
            Date start = DateUtil.offsetHour(shiftDate, LhScheduleConstant.AFTERNOON_SHIFT_START_HOUR);
            Date end = DateUtil.offsetHour(shiftDate, LhScheduleConstant.NIGHT_SHIFT_START_HOUR);
            return new Date[]{start, end};
        }
        return new Date[]{null, null};
    }

    private void fillShiftTimes(LhScheduleResult target, Map<Integer, Date[]> shiftTimeMap) {
        setShiftTime(target, 1, shiftTimeMap.get(1));
        setShiftTime(target, 2, shiftTimeMap.get(2));
        setShiftTime(target, 3, shiftTimeMap.get(3));
        setShiftTime(target, 4, shiftTimeMap.get(4));
        setShiftTime(target, 5, shiftTimeMap.get(5));
        setShiftTime(target, 6, shiftTimeMap.get(6));
        setShiftTime(target, 7, shiftTimeMap.get(7));
        setShiftTime(target, 8, shiftTimeMap.get(8));
    }

    private void setShiftTime(LhScheduleResult target, int shift, Date[] range) {
        Date start = Objects.nonNull(range) ? range[0] : null;
        Date end = Objects.nonNull(range) ? range[1] : null;
        switch (shift) {
            case 1:
                target.setClass1StartTime(start);
                target.setClass1EndTime(end);
                break;
            case 2:
                target.setClass2StartTime(start);
                target.setClass2EndTime(end);
                break;
            case 3:
                target.setClass3StartTime(start);
                target.setClass3EndTime(end);
                break;
            case 4:
                target.setClass4StartTime(start);
                target.setClass4EndTime(end);
                break;
            case 5:
                target.setClass5StartTime(start);
                target.setClass5EndTime(end);
                break;
            case 6:
                target.setClass6StartTime(start);
                target.setClass6EndTime(end);
                break;
            case 7:
                target.setClass7StartTime(start);
                target.setClass7EndTime(end);
                break;
            case 8:
                target.setClass8StartTime(start);
                target.setClass8EndTime(end);
                break;
            default:
                break;
        }
    }

    /**
     * 构建模板表头数据
     *
     * @param list         排程结果列表
     * @param scheduleDate 排程日期
     * @return 模板表头数据
     */
    private Map<String, Object> buildExportTableMap(List<LhScheduleResult> list, Date scheduleDate) {
        Map<String, Object> tableMap = new HashMap<>(16);

        // 有导出数据时使用结果中的实际排程日期，保证标题与明细一致；
        // 空结果场景再回退前端查询日期，使空模板仍能展示所选日期。
        Date exportScheduleDate = list.stream()
                .map(LhScheduleResult::getScheduleDate)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(scheduleDate);

        // 班次标题不能写死。这里复用 listScheduleShiftDates 的排班日历规则，
        // 将 1~8 班对应的 MM/dd 回填到模板中的 {shiftDate1} ~ {shiftDate8}。
        List<LhScheduleShiftDateVO> shiftDateList = listScheduleShiftDates(exportScheduleDate);
        for (int i = 0; i < LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; i++) {
            String shiftDate = i < shiftDateList.size() ? shiftDateList.get(i).getShiftDate() : "";
            tableMap.put("shiftDate" + (i + 1), shiftDate);
        }

        // 换模次数属于模板表头数据，不随明细行逐行复制。
        // 这里把每个班次“左右模/Khuôn trái phải”列上方需要展示的次数写入 tableMap。
        tableMap.putAll(buildMouldChangeCountTableMap(list, exportScheduleDate, shiftDateList));

        // 固定表头字段沿用模板占位符，避免再通过 loadExportI18nTableName 动态改列名。
        // 表头日期按导出排程日期顺延 1 天展示。
        tableMap.put("yearmonthday", Objects.isNull(exportScheduleDate)
                ? "" : DateUtil.format(DateUtil.offsetDay(exportScheduleDate, 1), "yyyy年MM月dd日"));
        tableMap.put("productionVersion", PubUtil.isNotEmpty(list) ? list.get(0).getProductionVersion() : "");
        tableMap.put("batchNo", PubUtil.isNotEmpty(list) ? list.get(0).getBatchNo() : "");
        return tableMap;
    }

    /**
     * 构建模板表头中的换模次数。
     * <p>模板“换模次数”显示在各班次“左右模/Khuôn trái phải”列上方，因此这里按班次生成
     * mouldChangeCount1 ~ mouldChangeCount6，交给 tableMap 替换。换模计划来源按当前导出明细的
     * batchNo + factoryCode 批量查询，再按班次标题日期 + classIndex 统计：</p>
     * <p>只统计早班和中班：第1天早/中、第2天早/中、第3天早/中依次对应 1~6；夜班没有对应 classIndex，不生成占位符。</p>
     *
     * @param list               排程结果列表
     * @param exportScheduleDate 导出排程日期
     * @param shiftDateList      班次标题日期列表
     * @return 换模次数表头Map
     */
    private Map<String, Object> buildMouldChangeCountTableMap(List<LhScheduleResult> list,
                                                              Date exportScheduleDate,
                                                              List<LhScheduleShiftDateVO> shiftDateList) {
        Map<String, Object> resultMap = new HashMap<>(16);

        // 先初始化 6 个占位符，保证没有换模计划时模板不会残留 {mouldChangeCountX}。
        for (int index = 1; index <= LhScheduleConstant.SCHEDULE_DAYS * 2; index++) {
            resultMap.put("mouldChangeCount" + index, "");
        }
        if (PubUtil.isEmpty(list) || Objects.isNull(exportScheduleDate) || PubUtil.isEmpty(shiftDateList)) {
            return resultMap;
        }

        // 查询来源按“导出结果中的批次号+工厂”确定，先拆成 in 条件降低数据库查询范围。
        // 后续仍会用 batchFactoryKeySet 做精确二次过滤，避免 A工厂批次 + B工厂批次交叉误算。
        List<String> batchNos = list.stream()
                .map(LhScheduleResult::getBatchNo)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
        List<String> factoryCodes = list.stream()
                .map(LhScheduleResult::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
        if (batchNos.isEmpty() || factoryCodes.isEmpty()) {
            return resultMap;
        }
        Set<String> batchFactoryKeySet = list.stream()
                .filter(item -> StringUtils.isNotBlank(item.getBatchNo()))
                .filter(item -> StringUtils.isNotBlank(item.getFactoryCode()))
                .map(item -> buildBatchFactoryKey(item.getBatchNo(), item.getFactoryCode()))
                .collect(Collectors.toSet());

        // 班次标题日期来自 listScheduleShiftDates，例如 04/27、04/28。
        // 这里转回完整 Date，用于限定换模计划查询日期范围，减少无关历史数据进入内存聚合。
        List<Date> shiftDates = shiftDateList.stream()
                .map(item -> parseShiftDate(exportScheduleDate, item.getShiftDate()))
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (shiftDates.isEmpty()) {
            return resultMap;
        }
        Date minScheduleDate = shiftDates.stream().min(Date::compareTo).orElse(exportScheduleDate);
        Date maxScheduleDate = shiftDates.stream().max(Date::compareTo).orElse(exportScheduleDate);

        // 一次性查出导出窗口内的换模计划。换模次数最终只统计数量，
        // 不区分左右模具体值；展示位置由模板的“左右模”列决定。
        List<LhMouldChangePlan> mouldChangePlanList = lhMouldChangePlanMapper.selectList(
                new LambdaQueryWrapper<LhMouldChangePlan>()
                        .in(LhMouldChangePlan::getLhResultBatchNo, batchNos)
                        .in(LhMouldChangePlan::getFactoryCode, factoryCodes)
                        .ge(LhMouldChangePlan::getPlanDate, DateUtil.beginOfDay(minScheduleDate))
                        .lt(LhMouldChangePlan::getPlanDate, DateUtil.offsetDay(DateUtil.beginOfDay(maxScheduleDate), 1)));
        if (PubUtil.isEmpty(mouldChangePlanList)) {
            return resultMap;
        }

        // 按“计划日期 + 班次编码”聚合换模次数。
        // 业务要求 classIndex 只取 02早班、03中班，夜班没有换模次数口径。
        Map<String, Long> countMap = mouldChangePlanList.stream()
                .filter(item -> batchFactoryKeySet.contains(buildBatchFactoryKey(item.getLhResultBatchNo(), item.getFactoryCode())))
                .filter(item -> Objects.nonNull(item.getScheduleDate()))
                .filter(item -> StringUtils.isNotBlank(item.getClassIndex()))
                .collect(Collectors.groupingBy(
                        item -> buildMouldChangeCountKey(item.getScheduleDate(), item.getClassIndex()),
                        Collectors.counting()
                ));

        // 把聚合结果写回模板占位符：
        // 只为早班/中班生成连续序号，避免第三天早班被写成 mouldChangeCount7。
        int mouldChangeIndex = 1;
        for (int i = 0; i < LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; i++) {
            LhScheduleShiftDateVO shiftDateVO = i < shiftDateList.size() ? shiftDateList.get(i) : null;
            if (Objects.isNull(shiftDateVO)) {
                continue;
            }
            String classIndex = buildMouldChangeClassIndex(shiftDateVO.getShift());
            Date shiftDate = parseShiftDate(exportScheduleDate, shiftDateVO.getShiftDate());
            if (StringUtils.isBlank(classIndex) || Objects.isNull(shiftDate)) {
                continue;
            }
            Long count = countMap.get(buildMouldChangeCountKey(shiftDate, classIndex));
            resultMap.put("mouldChangeCount" + mouldChangeIndex, Objects.nonNull(count) && count > 0 ? count : "");
            mouldChangeIndex++;
        }
        return resultMap;
    }

    /**
     * 根据模板班次序号换算换模计划班次。
     *
     * @param shift 模板班次序号
     * @return 换模计划班次编码，02=早班，03=中班
     */
    private String buildMouldChangeClassIndex(Integer shift) {
        if (Objects.isNull(shift)) {
            return "";
        }
        if (shift == 1 || shift == 4 || shift == 7) {
            return ApsConstant.CLASS_INDEX_MORNING_SHIFT;
        }
        if (shift == 2 || shift == 5 || shift == 8) {
            return ApsConstant.CLASS_INDEX_MIDDLE_SHIFT;
        }
        return "";
    }

    /**
     * 构建换模次数聚合Key。
     *
     * @param scheduleDate 排程日期
     * @param classIndex   班次编码
     * @return 聚合Key
     */
    private String buildMouldChangeCountKey(Date scheduleDate, String classIndex) {
        return DateUtil.formatDate(DateUtil.beginOfDay(scheduleDate)) + "|" + StringUtils.defaultString(classIndex).trim();
    }

    /**
     * 构建批次工厂匹配Key。
     *
     * @param batchNo     批次号
     * @param factoryCode 工厂编号
     * @return 批次工厂匹配Key
     */
    private String buildBatchFactoryKey(String batchNo, String factoryCode) {
        return StringUtils.defaultString(batchNo).trim() + "|" + StringUtils.defaultString(factoryCode).trim();
    }

    /**
     * 值为 0 时导出为空字符串，避免明细行出现无意义的 0。
     * <p>应用于合计余量、胎胚库存、硫化班产、各班计划量/完成量等导出列。</p>
     *
     * @param value 数值
     * @return value 为 0 时返回空字符串，否则原样返回
     */
    private static Object zeroToEmpty(Integer value) {
        return Objects.nonNull(value) && value.intValue() == 0 ? "" : value;
    }

    /**
     * 按导出顺序排序排程结果。
     * <p>先按物理硫化机台升序（去除单控L/R后缀、忽略大小写），再按同物理机台下物料首次有计划量的实际开始时间升序，
     * 接着按首次计划班次、原始硫化机台编码（保留L/R）和物料编码升序。导出明细仍展示带L/R的原始机台编码。</p>
     *
     * @param list 排程结果列表
     * @return 排序后的列表
     */
    private List<LhScheduleResult> sortExportList(List<LhScheduleResult> list) {
        return list.stream()
                .sorted(Comparator
                        .comparing((LhScheduleResult r) -> StringUtils.defaultString(this.normalizePhysicalMachineCode(r.getLhMachineCode())), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(this::findFirstPlannedStartTime, Comparator.nullsLast(Date::compareTo))
                        .thenComparingInt(this::findFirstPlannedShift)
                        .thenComparing(r -> StringUtils.defaultString(r.getLhMachineCode()), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(r -> StringUtils.defaultString(r.getMaterialCode())))
                .collect(Collectors.toList());
    }

    /**
     * 判断机台编码是否为虚拟机台。
     * <p>导出时过滤掉以 V 开头的虚拟机台，数据库原始排程数据不做删除。
     * 统一委托 {@link LhSingleControlMachineUtil#isVirtualMachineCode(String)}，
     * 与排产小结统计共用同一口径。</p>
     *
     * @param machineCode 机台编码
     * @return true-虚拟机台；false-实体机台或编码为空
     */
    private static boolean isVirtualMachineCode(String machineCode) {
        return LhSingleControlMachineUtil.isVirtualMachineCode(machineCode);
    }

    /**
     * 构建模板列表数据
     *
     * @param list         排程结果列表（已按导出顺序排序）
     * @param scheduleDate 导出入口传入的排程日期，用于固定 T 日完成量查询口径
     * @return 模板列表数据及与Excel行对齐的排程结果
     */
    private ExportDataBuildResult buildExportDataList(List<LhScheduleResult> list,
                                                      Date scheduleDate,
                                                      List<LhMouldChangePlan> mouldChangePlanList,
                                                      Set<LhScheduleResult> enabledUnscheduledMachineResultSet) {
        List<Map<String, Object>> dataList = new ArrayList<>(list.size() + 1);
        List<LhScheduleResult> alignedExportList = new ArrayList<>(list.size() + 1);
        Set<Integer> formulaSkippedRowIndexSet = new HashSet<>();
        List<LhScheduleResult> scheduledResultList = list.stream()
                .filter(result -> !enabledUnscheduledMachineResultSet.contains(result))
                .collect(Collectors.toList());
        Map<String, LhRepairCapsule> capsuleMap = buildRepairCapsuleExportMap(scheduledResultList);
        Map<String, Object> todayNightFinishQtyMap = buildTodayNightFinishQtyExportMap(
                scheduledResultList, scheduleDate);
        Map<String, String> recipeTypeMap = loadLhTrialStatusDictMap();
        Map<String, String> endTypeMap = loadBizEndTypeDictMap();
        Map<String, LhScheduleResult> beforeMaterialResultMap = this.buildBeforeMaterialResultMap(
                scheduledResultList, scheduleDate);
        List<LhScheduleResult> cxMachineLookupList = new ArrayList<>(scheduledResultList);
        cxMachineLookupList.addAll(beforeMaterialResultMap.values());
        Map<Long, String> cxMachineCodeMap = buildCxMachineCodeExportMap(cxMachineLookupList);

        // 导出顺序由 sortExportList 统一排序（机台升序 → 同机台物料首次生产时间升序 → 物料编码升序），
        // 此处直接按传入顺序遍历。
        List<LhScheduleResult> sortedList = list;

        // 前规格参考行代表该机台已先生产过一个物料，参与机台内物料上机顺序编号。
        List<LhScheduleResult> shiftOrderSourceList = new ArrayList<>(scheduledResultList);
        shiftOrderSourceList.addAll(beforeMaterialResultMap.values());
        Map<String, Map<Integer, Integer>> shiftOrderMap = buildContinuousShiftOrderMap(shiftOrderSourceList);
        Map<LhScheduleResult, ExportRowStyleFlag> rowStyleFlagMap =
                buildMachinePostCloseOutStyleFlagMap(scheduledResultList);
        Map<LhScheduleResult, LinkedHashSet<String>> exportRemarkMap = this.buildExportRemarkMap(
                scheduledResultList, scheduleDate, mouldChangePlanList);
        Set<String> insertedReferenceMachineCodes = new HashSet<>();

        for (LhScheduleResult result : sortedList) {
            if (enabledUnscheduledMachineResultSet.contains(result)) {
                formulaSkippedRowIndexSet.add(dataList.size());
                dataList.add(this.buildEnabledUnscheduledMachineRow(result));
                alignedExportList.add(null);
                continue;
            }
            LhScheduleResult beforeMaterialResult = beforeMaterialResultMap.get(result.getLhMachineCode());
            boolean hasBeforeMaterialReference = this.isBeforeMaterialTriggerResult(result)
                    && Objects.nonNull(beforeMaterialResult);
            if (hasBeforeMaterialReference
                    && insertedReferenceMachineCodes.add(result.getLhMachineCode())) {
                Map<String, Object> referenceRow = this.buildBeforeMaterialReferenceRow(beforeMaterialResult,
                        cxMachineCodeMap, recipeTypeMap, endTypeMap);
                dataList.add(referenceRow);
                alignedExportList.add(null);
            }
            Map<String, Object> row = new HashMap<>(112);
            row.put("lhMachineCode", result.getLhMachineCode());
            row.put("materialCode", result.getMaterialCode());
            row.put("embryoCode", result.getEmbryoCode());
            row.put("materialDesc", result.getMaterialDesc());
            row.put("mainMaterialDesc", result.getMainMaterialDesc());
//            row.put("scheduleType", buildScheduleTypeName(result.getScheduleType()));

            // 胶囊使用次数来自 T_LH_REPAIR_CAPSULE，同机台同日期优先；
            // 如果排程日没有采集记录，则取该机台距离排程日最近的一条记录。
            LhRepairCapsule repairCapsule = capsuleMap.get(buildCapsuleExportKey(result));
            row.put("replaceCapsuleCount", Objects.nonNull(repairCapsule) ? repairCapsule.getReplaceCapsuleCount() : "");
            row.put("replaceCapsuleCount2", Objects.nonNull(repairCapsule) ? repairCapsule.getReplaceCapsuleCount2() : "");
            row.put("replaceCapsuleCountLeftRight", buildCapsuleCountLeftRight(repairCapsule));

            // 成型机台号来自成型排程结果的 LH_SCHEDULE_IDS 反查，多个成型机台用分号拼接。
            row.put("cxMachineCode", cxMachineCodeMap.get(result.getId()));
            row.put("todayNightFinishQty", zeroToEmpty(result.getTotalFinishQty()));
            row.put("mouldSurplusQty", result.getMouldSurplusQty());
            row.put("embryoStock", zeroToEmpty(result.getEmbryoStock()));
            row.put("singleMouldShiftQty", zeroToEmpty(result.getSingleMouldShiftQty()));
            row.put("leftRightMould", result.getLeftRightMould());
            row.put("mouldMethod", result.getMouldMethod());
            row.put("structureName", result.getStructureName());
            row.put("totalFinishQty", sumFinishQty(result));
            row.put("isEnd", buildUnifiedShiftType(result, endTypeMap));
            row.put("trialStatus", buildUnifiedLhType(result, recipeTypeMap));

            // 明细行的 dailyPlanQty 已按需求从 totalDailyPlanQty 改为 dailyPlanQty。
            // totalPlanQty 只是模板“总计”占位符，为了明细行保持同一日计划量展示，
            // 当前同步写入 dailyPlanQty；首行汇总会在 buildSummaryRow 中单独计算。
            // 20260810+ 合计余量为 0 时导出为空。
            int dailyPlanQty = (Objects.isNull(result.getTotalFinishQty()) ? 0 : result.getTotalFinishQty())
                    - (Objects.isNull(result.getTotalDailyPlanQty()) ? 0 : result.getTotalDailyPlanQty());
            row.put("dailyPlanQty", dailyPlanQty == 0 ? "" : dailyPlanQty);
            row.put("totalPlanQty", result.getDailyPlanQty());
            row.put("totalDailyPlanQty", result.getTotalDailyPlanQty());
            row.put("monthPlanSumTotal", result.getMonthPlanSumTotal());
            String exportRemark = this.mergeExportRemarks(result.getRemark(), exportRemarkMap.get(result));
            row.put("remark", exportRemark);
            row.put("height", this.calculateExportRemarkRowHeight(exportRemark));

            // 公式列占位符：模板中 BZ/CA/CB 列使用 {.nightPlanQtyTotal} / {.nightFinishQtyTotal} /
            // {.totalPlanQtyFormula} 占位符标记列位置，writeMultiList 会将其替换为空字符串，
            // 后续由 fillExportSummaryFormulas 根据占位符映射动态定位并写入实际值/公式。
            row.put("sameMaterialPlanQtyTotal", "");
            row.put("nightPlanQtyTotal", "");
            row.put("nightFinishQtyTotal", "");
            row.put("totalPlanQtyFormula", "");

            // 8 个班次字段结构完全一致，通过 class{班次号}xxx 统一组装，
            // 与模板中的 {.class1PlanQty}、{.class8Analysis} 等占位符一一对应。
            for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
                row.put("class" + shift + "LeftRightMould", buildShiftLeftRightMould(result, shift));
                row.put("class" + shift + "Order", getContinuousShiftOrder(shiftOrderMap, result, shift));
                row.put("class" + shift + "PlanQty", zeroToEmpty(getClassPlanQty(result, shift)));
                row.put("class" + shift + "FinishQty", zeroToEmpty(getClassFinishQty(result, shift)));
                Object shiftType = buildShiftType(result, shift, endTypeMap);
                Object shiftLhType = buildShiftMouldMethod(result, shift, recipeTypeMap);
                Object shiftProductStatus = buildShiftProductStatus(result, shift, recipeTypeMap);
                row.put("class" + shift + "IsEnd", shiftType);
                row.put("class" + shift + "Type", shiftType);
                row.put("class" + shift + "LhType", shiftProductStatus);
                row.put("class" + shift + "MouldMethod", shiftLhType);
                row.put("class" + shift + "Analysis", getClassAnalysis(result, shift));
                row.put("class" + shift + "Dot", "");
            }

            // 导出着色规则
            applyExportRowStyle(row, rowStyleFlagMap.get(result));

            dataList.add(row);
            alignedExportList.add(result);
        }
        return new ExportDataBuildResult(dataList, alignedExportList, formulaSkippedRowIndexSet);
    }

    /**
     * 构建硫化计划导出备注。
     * <p>先追加新开规格，再处理胎胚多机台库存收尾，最后处理物料多机台余量收尾。
     * 同一行命中胎胚收尾时只追加“把胎胚干完”，不追加“确认收尾”，原备注保留。</p>
     *
     * @param sortedList   当前排程日结果
     * @param scheduleDate 排程日期
     * @return 排程结果对应的新增备注集合
     */
    private Map<LhScheduleResult, LinkedHashSet<String>> buildExportRemarkMap(
            List<LhScheduleResult> sortedList,
            Date scheduleDate,
            List<LhMouldChangePlan> mouldChangePlanList) {
        Map<LhScheduleResult, LinkedHashSet<String>> remarkMap = new IdentityHashMap<>(sortedList.size());
        if (PubUtil.isEmpty(sortedList)) {
            return remarkMap;
        }
        Set<String> recentlyProducedMaterialCodeSet = this.loadRecentlyProducedMaterialCodeSet(
                sortedList, scheduleDate);
        Set<String> mouldChangeAfterMaterialKeySet = this.buildMouldChangeAfterMaterialKeySet(
                mouldChangePlanList);
        this.appendNewSpecExportRemarks(sortedList, recentlyProducedMaterialCodeSet,
                mouldChangeAfterMaterialKeySet, remarkMap);
        this.appendEndingExportRemarks(sortedList, remarkMap);
        return remarkMap;
    }

    /**
     * 查询排程日T-4至T-1期间在任一硫化机台存在计划量的物料。
     */
    private Set<String> loadRecentlyProducedMaterialCodeSet(List<LhScheduleResult> resultList,
                                                            Date scheduleDate) {
        Date targetScheduleDate = resultList.stream()
                .map(LhScheduleResult::getScheduleDate)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(scheduleDate);
        if (Objects.isNull(targetScheduleDate)) {
            return Collections.emptySet();
        }
        Date historyEndDate = DateUtil.beginOfDay(targetScheduleDate);
        Date historyStartDate = DateUtil.offsetDay(historyEndDate, -NEW_SPEC_HISTORY_DAYS);
        Map<String, List<String>> factoryMaterialCodeMap = resultList.stream()
                .filter(LhScheduleServiceImpl::hasAnyPlanQty)
                .filter(result -> StringUtils.isNotBlank(result.getFactoryCode()))
                .filter(result -> StringUtils.isNotBlank(result.getMaterialCode()))
                .collect(Collectors.groupingBy(
                        LhScheduleResult::getFactoryCode,
                        LinkedHashMap::new,
                        Collectors.mapping(LhScheduleResult::getMaterialCode,
                                Collectors.collectingAndThen(Collectors.toCollection(LinkedHashSet::new), ArrayList::new))));
        Set<String> producedMaterialCodeSet = new HashSet<>();
        factoryMaterialCodeMap.forEach((factoryCode, materialCodeList) -> {
            List<String> producedMaterialCodeList = scheduleResultMapper.selectProducedMaterialCodes(
                    factoryCode, historyStartDate, historyEndDate, materialCodeList);
            if (CollUtil.isNotEmpty(producedMaterialCodeList)) {
                producedMaterialCodeSet.addAll(producedMaterialCodeList);
            }
        });
        return producedMaterialCodeSet;
    }

    /**
     * 追加新开规格备注：当前物料在T-4至T-1所有硫化机台均无计划量。
     * <p>不限制当前物料从哪个班次开始排产，也不依赖前规格收尾标识。</p>
     */
    private void appendNewSpecExportRemarks(List<LhScheduleResult> sortedList,
                                            Set<String> recentlyProducedMaterialCodeSet,
                                            Set<String> mouldChangeAfterMaterialKeySet,
                                            Map<LhScheduleResult, LinkedHashSet<String>> remarkMap) {
        for (LhScheduleResult result : sortedList) {
            if (!hasAnyPlanQty(result)) {
                continue;
            }
            String materialCode = StringUtils.trimToEmpty(result.getMaterialCode());
            if (StringUtils.isBlank(materialCode)) {
                continue;
            }
            String mouldChangeAfterMaterialKey = this.buildMouldChangeAfterMaterialKey(result.getBatchNo(),
                    result.getScheduleDate(), result.getLhMachineCode(), materialCode);
            if (!recentlyProducedMaterialCodeSet.contains(materialCode)
                    || mouldChangeAfterMaterialKeySet.contains(mouldChangeAfterMaterialKey)) {
                this.appendExportRemark(remarkMap, result, I18nUtil.getMessage(NEW_SPEC_REMARK_KEY));
            }
        }
    }

    /**
     * 构建当前批次模具交替计划中的后规格命中键。
     * <p>同一批次、同一排程日、同一机台的交替计划后规格，视为该机台新增上机物料，
     * 即使物料在其他机台近期生产过，也必须标记“新开规格”。</p>
     *
     * @param mouldChangePlanList 当前导出批次的模具交替计划
     * @return 批次+排程日+机台+后物料命中键集合
     */
    private Set<String> buildMouldChangeAfterMaterialKeySet(List<LhMouldChangePlan> mouldChangePlanList) {
        if (CollUtil.isEmpty(mouldChangePlanList)) {
            return Collections.emptySet();
        }
        return mouldChangePlanList.stream()
                .filter(plan -> StringUtils.isNotBlank(plan.getLhResultBatchNo()))
                .filter(plan -> Objects.nonNull(plan.getScheduleDate()))
                .filter(plan -> StringUtils.isNotBlank(plan.getLhMachineCode()))
                .filter(plan -> StringUtils.isNotBlank(plan.getAfterMaterialCode()))
                .filter(plan -> !StringUtils.equals(StringUtils.trimToEmpty(plan.getBeforeMaterialCode()),
                        StringUtils.trimToEmpty(plan.getAfterMaterialCode())))
                .map(plan -> this.buildMouldChangeAfterMaterialKey(plan.getLhResultBatchNo(),
                        plan.getScheduleDate(), plan.getLhMachineCode(), plan.getAfterMaterialCode()))
                .collect(Collectors.toSet());
    }

    /**
     * 构建模具交替计划后规格与排程结果的匹配键。
     */
    private String buildMouldChangeAfterMaterialKey(String batchNo, Date scheduleDate,
                                                     String machineCode, String materialCode) {
        return StringUtils.defaultString(batchNo).trim() + "|"
                + (Objects.nonNull(scheduleDate)
                    ? DateUtil.formatDate(DateUtil.beginOfDay(scheduleDate)) : "") + "|"
                + StringUtils.defaultString(machineCode).trim() + "|"
                + StringUtils.defaultString(materialCode).trim();
    }

    /**
     * 收尾说明按胎胚整体备注一次；机台编码按同胎胚下的各物料分别备注。
     * <p>只处理硫化收尾（主字段 {@code isEnd=1}）的行：胎胚已收尾备注“把胎胚干完”，
     * 窗口期确认收尾备注“确认收尾”。机台编码备注在编码后追加中越双语“同规格机台”提示。</p>
     *
     * @param sortedList 当前排程的真实结果行
     * @param remarkMap 结果行对应的导出备注
     */
    private void appendEndingExportRemarks(
            List<LhScheduleResult> sortedList,
            Map<LhScheduleResult, LinkedHashSet<String>> remarkMap) {
        Comparator<LhScheduleResult> plannedShiftComparator = this.buildExportLastPlannedShiftComparator();
        this.buildEmbryoEndingExportGroupMap(sortedList).values().forEach(embryoResultList -> {
            boolean embryoEnded = embryoResultList.stream()
                    .anyMatch(result -> ApsConstant.APS_STRING_1.equals(result.getIsEmbryoEnding()));
            String remarkKey = embryoEnded ? EMBRYO_ENDING_REMARK_KEY : MATERIAL_ENDING_REMARK_KEY;
            embryoResultList.stream().max(plannedShiftComparator).ifPresent(lastEmbryoResult ->
                    this.appendExportRemark(remarkMap, lastEmbryoResult,
                            StringUtils.stripEnd(I18nUtil.getMessage(remarkKey), "\r\n")));
            Map<String, List<LhScheduleResult>> materialResultMap = embryoResultList.stream()
                    .collect(Collectors.groupingBy(result -> StringUtils.trimToEmpty(result.getMaterialCode()),
                            LinkedHashMap::new, Collectors.toList()));
            materialResultMap.values().forEach(materialResultList -> {
                Set<String> materialMachineCodes = this.collectMachineCodeSet(materialResultList);
                if (materialMachineCodes.size() < ENDING_REMARK_MACHINE_CODE_MIN_COUNT) {
                    return;
                }
                materialResultList.stream().max(plannedShiftComparator).ifPresent(lastMaterialResult ->
                        materialResultList.stream()
                                .filter(result -> result != lastMaterialResult)
                                .findFirst().ifPresent(machineCodeResult ->
                                        this.appendExportRemark(remarkMap, machineCodeResult,
                                                this.buildEndingMachineCodeRemark(
                                                        String.join("/", materialMachineCodes)))));
            });
        });
    }

    /**
     * 构建收尾备注中的机台编码说明：机台编码 + 中越双语“同规格机台”提示。
     *
     * @param machineCodeText 已按物理机台去重排序的机台编码文本
     * @return 导出备注文本
     */
    private String buildEndingMachineCodeRemark(String machineCodeText) {
        String machineCodeRemarkSuffix = StringUtils.stripEnd(
                "Chạy cùng quy cách", "\r\n");
        return StringUtils.isBlank(machineCodeRemarkSuffix)
                ? machineCodeText : machineCodeText + " " + machineCodeRemarkSuffix;
    }

    /**
     * 按胎胚选择最后有量行，供收尾备注与库存标色共用。
     * <p>只纳入硫化收尾（主字段 {@code isEnd=1}）且胎胚已收尾或窗口期确认收尾的行，
     * 不要求硫化班次标记为收尾；在这些行中比较最后有计划量的班次，
     * 班次越晚越优先，同班次取该班计划量最大的一行，仍相同时沿用导出顺序首行。</p>
     *
     * @param resultList 当前真实排程行，Excel对齐列表中的参考行/占位行用null表示
     * @return 最后有量行及其共用胎胚的硫化收尾结果
     */
    private Map<LhScheduleResult, List<LhScheduleResult>> buildEmbryoEndingExportGroupMap(
            List<LhScheduleResult> resultList) {
        Map<LhScheduleResult, List<LhScheduleResult>> endingGroupMap = new IdentityHashMap<>();
        Map<List<String>, List<LhScheduleResult>> embryoGroupMap = resultList.stream()
                .filter(Objects::nonNull)
                .filter(LhScheduleServiceImpl::hasAnyPlanQty)
                .filter(LhScheduleServiceImpl::isCureEndingRow)
                .filter(result -> StringUtils.isNotBlank(result.getEmbryoCode()))
                .collect(Collectors.groupingBy(result -> Arrays.asList(
                        result.getFactoryCode(), result.getBatchNo(),
                        Objects.nonNull(result.getScheduleDate()) ? DateUtil.formatDate(result.getScheduleDate()) : "",
                        StringUtils.trimToEmpty(result.getEmbryoCode()))));
        Comparator<LhScheduleResult> endingComparator = this.buildExportLastPlannedShiftComparator();
        embryoGroupMap.values().forEach(group -> {
            boolean embryoEnding = group.stream().anyMatch(result ->
                    ApsConstant.APS_STRING_1.equals(result.getIsEmbryoEnding())
                            || ApsConstant.APS_STRING_1.equals(result.getIsEmbryoConfirmEnding()));
            if (embryoEnding) {
                group.stream()
                        .max(endingComparator)
                        .ifPresent(result -> endingGroupMap.put(result, group));
            }
        });
        return endingGroupMap;
    }

    /**
     * 判断结果行是否为硫化收尾：主字段 {@code isEnd=1}。
     *
     * @param result 排程结果
     * @return true 表示该行硫化收尾
     */
    private static boolean isCureEndingRow(LhScheduleResult result) {
        return Objects.nonNull(result) && ApsConstant.APS_STRING_1.equals(result.getIsEnd());
    }

    /**
     * 共用胎胚选收尾文案/库存标色行、各物料选机台编码行时统一比较最后有量班次和该班计划量。
     *
     * @return 同班次下计划量大的行优先的比较器
     */
    private Comparator<LhScheduleResult> buildExportLastPlannedShiftComparator() {
        return Comparator.comparingInt(ShiftFieldUtil::resolveLastPlannedShiftIndex)
                .thenComparingInt(result -> ShiftFieldUtil.getShiftPlanQty(
                        result, ShiftFieldUtil.resolveLastPlannedShiftIndex(result)));
    }

    /**
     * 硫化收尾且胎胚已收尾或窗口期（T～T+2）确认收尾时，只标记同组最终有量行的库存；
     * 胎胚库存本身为空（0按空导出）的行不标色。
     *
     * @param resultList 与Excel对齐的真实排程结果
     * @return 需要标记库存淡橙色的结果行，使用对象身份匹配Excel行
     */
    private Set<LhScheduleResult> buildEmbryoStockHighlightResultSet(List<LhScheduleResult> resultList) {
        return this.buildEmbryoEndingExportGroupMap(resultList)
                .entrySet().stream()
                .filter(entry -> entry.getValue().stream().anyMatch(result ->
                        ApsConstant.APS_STRING_1.equals(result.getIsEmbryoConfirmEnding())
                                || ApsConstant.APS_STRING_1.equals(result.getIsEmbryoEnding())))
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(() -> Collections.newSetFromMap(new IdentityHashMap<>())));
    }

    /**
     * 按物理机台收集并排序去重硫化机台编码。
     * <p>单控机台L/R两侧按一台物理机台计数；两侧同时存在时显示为K1501L/R，
     * 普通机台及单控单侧保持原运行态编码。</p>
     */
    private Set<String> collectMachineCodeSet(List<LhScheduleResult> resultList) {
        Map<String, Set<String>> physicalMachineCodeMap = resultList.stream()
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .collect(Collectors.groupingBy(
                        LhSingleControlMachineUtil::resolvePhysicalMachineCode,
                        () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER),
                        Collectors.toCollection(() -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER))));
        return physicalMachineCodeMap.entrySet().stream()
                .map(entry -> this.buildEndingMachineDisplayCode(entry.getKey(), entry.getValue()))
                .collect(Collectors.toCollection(() -> new TreeSet<>(String.CASE_INSENSITIVE_ORDER)));
    }

    /**
     * 构建收尾备注中的物理机台展示编码。
     */
    private String buildEndingMachineDisplayCode(String physicalMachineCode,
                                                 Set<String> runtimeMachineCodeSet) {
        String leftMachineCode = physicalMachineCode + LhScheduleConstant.LEFT_MOULD;
        String rightMachineCode = physicalMachineCode + LhScheduleConstant.RIGHT_MOULD;
        boolean hasLeftMachine = runtimeMachineCodeSet.stream()
                .anyMatch(machineCode -> StringUtils.equalsIgnoreCase(machineCode, leftMachineCode));
        boolean hasRightMachine = runtimeMachineCodeSet.stream()
                .anyMatch(machineCode -> StringUtils.equalsIgnoreCase(machineCode, rightMachineCode));
        if (hasLeftMachine && hasRightMachine) {
            return physicalMachineCode + LhScheduleConstant.LEFT_MOULD
                    + "/" + LhScheduleConstant.RIGHT_MOULD;
        }
        return runtimeMachineCodeSet.stream().findFirst().orElse(physicalMachineCode);
    }

    /**
     * 为指定结果追加一条导出备注。
     */
    private void appendExportRemark(Map<LhScheduleResult, LinkedHashSet<String>> remarkMap,
                                    LhScheduleResult result,
                                    String remark) {
        if (StringUtils.isBlank(remark)) {
            return;
        }
        remarkMap.computeIfAbsent(result, key -> new LinkedHashSet<>()).add(remark);
    }

    /**
     * 合并导出备注，隐藏结构计划机台数片段，已有相同文案时不重复追加。
     * <p>仅处理Excel展示文本，不回写原备注，不调整提前生产的结构机台数判断。</p>
     * <p>新增SKU、换活字块两条提前生产链路已不再向结果备注写入该文案，
     * 这里的剔除只用于兼容历史批次结果。</p>
     */
    private String mergeExportRemarks(String originalRemark, LinkedHashSet<String> exportRemarkSet) {
        String mergedRemark = StringUtils.trimToEmpty(originalRemark);
        if (StringUtils.contains(mergedRemark, "结构计划硫化机台数")) {
            // 同步去掉该片段所属的提前生产场景前缀及其后分隔符，保留其他备注内容。
            mergedRemark = mergedRemark.replaceAll(
                    "(?:\\[(?:结构切换|结构收尾)\\]\\s*)?结构计划硫化机台数[：:]\\s*\\d+"
                            + "(?:\\s*[,，]\\s*\\d+)*(?:[；;]|\\r?\\n)?", "");
            mergedRemark = StringUtils.stripEnd(mergedRemark, "；;\r\n \t");
        }
        if (CollUtil.isEmpty(exportRemarkSet)) {
            return mergedRemark;
        }
        for (String exportRemark : exportRemarkSet) {
            if (StringUtils.contains(mergedRemark, exportRemark)) {
                continue;
            }
            mergedRemark = StringUtils.isBlank(mergedRemark)
                    ? exportRemark
                    : mergedRemark + EXPORT_REMARK_SEPARATOR + exportRemark;
        }
        return mergedRemark;
    }

    /**
     * 按备注中的换行数计算导出行高，避免多条备注换行后内容被遮挡。
     *
     * @param remark 导出备注
     * @return Excel 行高，单位为点
     */
    private float calculateExportRemarkRowHeight(String remark) {
        String normalizedRemark = StringUtils.replace(StringUtils.defaultString(remark), "\r\n", "\n");
        int lineCount = normalizedRemark.isEmpty() ? 1 : normalizedRemark.split("\n", -1).length;
        return Math.max(17F, lineCount * 17F);
    }

    /**
     * 构建前规格参考行。
     * <p>参考行沿用历史收尾记录的规格及状态信息；8个班次的顺序、计划量、实际量，
     * 以及当前计划相关的汇总量、库存、胶囊次数、产量和备注字段不写入，保持为空。</p>
     *
     * @param beforeMaterialResult 前规格历史排程记录
     * @param cxMachineCodeMap     成型机台映射
     * @param recipeTypeMap        示方类型字典
     * @param endTypeMap           收尾类型字典
     * @return 前规格参考行
     */
    private Map<String, Object> buildBeforeMaterialReferenceRow(
            LhScheduleResult beforeMaterialResult,
            Map<Long, String> cxMachineCodeMap,
            Map<String, String> recipeTypeMap,
            Map<String, String> endTypeMap) {
        Map<String, Object> referenceRow = new HashMap<>(96);
        referenceRow.put("height", 17F);
        referenceRow.put("lhMachineCode", beforeMaterialResult.getLhMachineCode());
        referenceRow.put("materialCode", beforeMaterialResult.getMaterialCode());
        referenceRow.put("materialDesc", beforeMaterialResult.getMaterialDesc());
        referenceRow.put("embryoCode", beforeMaterialResult.getEmbryoCode());
        referenceRow.put("mainMaterialDesc", beforeMaterialResult.getMainMaterialDesc());
        referenceRow.put("structureName", beforeMaterialResult.getStructureName());
        referenceRow.put("cxMachineCode", cxMachineCodeMap.get(beforeMaterialResult.getId()));
        // 前规格参考行仅用于展示历史物料，不属于当前排程，不继承历史收尾备注。
        referenceRow.put("remark", "");
        referenceRow.put("mouldSurplusQty", beforeMaterialResult.getMouldSurplusQty());
        referenceRow.put("leftRightMould", beforeMaterialResult.getLeftRightMould());
        referenceRow.put("mouldMethod", beforeMaterialResult.getMouldMethod());
        referenceRow.put("isEnd", this.buildUnifiedShiftType(beforeMaterialResult, endTypeMap));
        referenceRow.put("trialStatus", this.buildUnifiedLhType(beforeMaterialResult, recipeTypeMap));
        referenceRow.put("monthPlanSumTotal", beforeMaterialResult.getMonthPlanSumTotal());

        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            referenceRow.put("class" + shift + "LeftRightMould",
                    this.buildShiftLeftRightMould(beforeMaterialResult, shift));
            Object shiftType = this.buildShiftType(beforeMaterialResult, shift, endTypeMap);
            referenceRow.put("class" + shift + "IsEnd", shiftType);
            referenceRow.put("class" + shift + "Type", shiftType);
            referenceRow.put("class" + shift + "LhType",
                    this.buildShiftProductStatus(beforeMaterialResult, shift, recipeTypeMap));
            referenceRow.put("class" + shift + "MouldMethod",
                    this.buildShiftMouldMethod(beforeMaterialResult, shift, recipeTypeMap));
            referenceRow.put("class" + shift + "Analysis", this.getClassAnalysis(beforeMaterialResult, shift));
            referenceRow.put("class" + shift + "Dot", "");
        }
        return referenceRow;
    }

    /**
     * 构建已启用未排程机台的导出占位行。
     * <p>只展示机台编码、前物料编码和前物料描述，其他模板字段及汇总公式均保持为空。</p>
     *
     * @param result 已启用未排程机台占位结果
     * @return 导出占位行
     */
    private Map<String, Object> buildEnabledUnscheduledMachineRow(LhScheduleResult result) {
        Map<String, Object> row = new HashMap<>(4);
        row.put("height", 17F);
        row.put("lhMachineCode", result.getLhMachineCode());
        row.put("materialCode", result.getMaterialCode());
        row.put("materialDesc", result.getMaterialDesc());
        return row;
    }

    /**
     * 构建已启用但当前未排程的实体机台占位结果。
     * <p>前物料沿用导出既有口径，按机台查询排程日前7天内最近一次收尾物料；
     * 没有历史前物料时仍保留机台，物料编码和描述为空。</p>
     *
     * @param scheduledResultList 当前硫化计划页排程结果
     * @param queryResult         导出查询条件
     * @return 已启用未排程机台占位结果
     */
    private List<LhScheduleResult> buildEnabledUnscheduledMachineResultList(
            List<LhScheduleResult> scheduledResultList,
            LhScheduleResult queryResult) {
        String factoryCode = Stream.concat(
                        Stream.of(queryResult), scheduledResultList.stream())
                .filter(Objects::nonNull)
                .map(LhScheduleResult::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(null);
        if (StringUtils.isBlank(factoryCode)) {
            return Collections.emptyList();
        }
        // 已排程机台集合按物理机台编码归一：单控机台排程使用 L/R 运行码（如 K1501L/K1501R），
        // 而机台主数据可能同时存在物理码（如 K1501）；两侧统一归一到物理码后再比对，
        // 避免物理码被误判为"已启用未排程"而多补一行占位（同一台单控机在明细中出现 3 行）。
        Set<String> scheduledMachineCodeSet = scheduledResultList.stream()
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotBlank)
                .map(this::normalizePhysicalMachineCode)
                .collect(Collectors.toSet());
        List<LhMachineInfo> unscheduledMachineInfoList = lhMachineInfoMapper.selectList(
                        new LambdaQueryWrapper<LhMachineInfo>()
                                .eq(LhMachineInfo::getFactoryCode, factoryCode))
                .stream()
                .filter(machineInfo -> MachineStatusUtil.isEnabled(machineInfo.getStatus()))
                .filter(machineInfo -> StringUtils.isNotBlank(machineInfo.getMachineCode()))
                .filter(machineInfo -> !isVirtualMachineCode(machineInfo.getMachineCode()))
                .filter(machineInfo -> !scheduledMachineCodeSet.contains(
                        this.normalizePhysicalMachineCode(machineInfo.getMachineCode())))
                .collect(Collectors.toList());
        if (CollUtil.isEmpty(unscheduledMachineInfoList)) {
            return Collections.emptyList();
        }

        Date scheduleDate = Stream.concat(
                        Stream.of(queryResult), scheduledResultList.stream())
                .filter(Objects::nonNull)
                .map(LhScheduleResult::getScheduleDate)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        Map<String, LhScheduleResult> beforeMaterialResultMap =
                this.buildUnscheduledMachineBeforeMaterialResultMap(
                        unscheduledMachineInfoList, factoryCode, scheduleDate);
        return unscheduledMachineInfoList.stream()
                .map(machineInfo -> {
                    String machineCode = StringUtils.trim(machineInfo.getMachineCode());
                    LhScheduleResult placeholderResult = new LhScheduleResult();
                    placeholderResult.setFactoryCode(factoryCode);
                    placeholderResult.setScheduleDate(scheduleDate);
                    placeholderResult.setLhMachineCode(machineCode);
                    LhScheduleResult beforeMaterialResult = beforeMaterialResultMap.get(
                            this.normalizeMachineCode(machineCode));
                    if (Objects.nonNull(beforeMaterialResult)) {
                        placeholderResult.setMaterialCode(beforeMaterialResult.getMaterialCode());
                        placeholderResult.setMaterialDesc(beforeMaterialResult.getMaterialDesc());
                    }
                    return placeholderResult;
                })
                .collect(Collectors.toList());
    }

    /**
     * 批量查询未排程机台近7天最近一次收尾的前物料。
     *
     * @param machineInfoList 未排程机台
     * @param factoryCode     分厂编号
     * @param scheduleDate    导出排程日期
     * @return key=标准化机台编码，value=前物料历史排程结果
     */
    private Map<String, LhScheduleResult> buildUnscheduledMachineBeforeMaterialResultMap(
            List<LhMachineInfo> machineInfoList,
            String factoryCode,
            Date scheduleDate) {
        if (CollUtil.isEmpty(machineInfoList) || Objects.isNull(scheduleDate)) {
            return Collections.emptyMap();
        }
        Date closeOutBefore = DateUtil.beginOfDay(scheduleDate);
        Map<String, Date> machineCloseOutBeforeMap = machineInfoList.stream()
                .map(LhMachineInfo::getMachineCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toMap(
                        machineCode -> machineCode,
                        machineCode -> closeOutBefore,
                        (first, second) -> first,
                        LinkedHashMap::new));
        if (CollUtil.isEmpty(machineCloseOutBeforeMap)) {
            return Collections.emptyMap();
        }
        List<LhScheduleResult> beforeMaterialResultList = scheduleResultMapper
                .selectLatestCloseOutBeforeMaterial(
                        factoryCode, closeOutBefore, machineCloseOutBeforeMap);
        if (CollUtil.isEmpty(beforeMaterialResultList)) {
            return Collections.emptyMap();
        }
        return beforeMaterialResultList.stream()
                .filter(result -> StringUtils.isNotBlank(result.getLhMachineCode()))
                .collect(Collectors.toMap(
                        result -> this.normalizeMachineCode(result.getLhMachineCode()),
                        result -> result,
                        (first, second) -> first));
    }

    /**
     * 标准化机台编码，用于忽略首尾空格和大小写进行匹配。
     *
     * @param machineCode 机台编码
     * @return 标准化机台编码
     */
    private String normalizeMachineCode(String machineCode) {
        return StringUtils.trimToEmpty(machineCode).toUpperCase(Locale.ROOT);
    }

    /**
     * 归一为物理机台编码后标准化。
     * <p>在 {@link #normalizeMachineCode(String)} 基础上，将单控 L/R 运行码（如 K1501L/K1501R）
     * 归并到物理机台码（如 K1501），用于"已排程机台 vs 主数据机台"的归属比对，
     * 与排产小结的机台归并口径保持一致。</p>
     *
     * @param machineCode 机台编码
     * @return 物理机台编码（大写、去首尾空格）
     */
    private String normalizePhysicalMachineCode(String machineCode) {
        String normalized = this.normalizeMachineCode(machineCode);
        String physicalCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(normalized);
        return StringUtils.isNotBlank(physicalCode) ? physicalCode : normalized;
    }

    /**
     * 导出明细构建结果。
     */
    private static class ExportDataBuildResult {

        /** Excel模板明细数据。 */
        private final List<Map<String, Object>> dataList;

        /** 与Excel明细行对齐的排程结果，前规格参考行对应null。 */
        private final List<LhScheduleResult> alignedExportList;

        /** 不回填汇总公式的明细行下标集合，当前用于已启用未排程机台占位行。 */
        private final Set<Integer> formulaSkippedRowIndexSet;

        /**
         * 构造导出明细构建结果。
         *
         * @param dataList         Excel模板明细数据
         * @param alignedExportList 与Excel明细行对齐的排程结果
         */
        private ExportDataBuildResult(List<Map<String, Object>> dataList,
                                      List<LhScheduleResult> alignedExportList,
                                      Set<Integer> formulaSkippedRowIndexSet) {
            this.dataList = dataList;
            this.alignedExportList = alignedExportList;
            this.formulaSkippedRowIndexSet = formulaSkippedRowIndexSet;
        }

        /** @return Excel模板明细数据 */
        private List<Map<String, Object>> getDataList() {
            return dataList;
        }

        /** @return 与Excel明细行对齐的排程结果 */
        private List<LhScheduleResult> getAlignedExportList() {
            return alignedExportList;
        }

        /** @return 不回填汇总公式的明细行下标集合 */
        private Set<Integer> getFormulaSkippedRowIndexSet() {
            return formulaSkippedRowIndexSet;
        }
    }

    /**
     * 批量查询早班换模或换活字块机台近7天最近一次收尾的前规格物料。
     * <p>先从当前导出明细中收集命中机台，再通过一条SQL按机台分组取最近收尾记录，
     * 避免逐台查询。未命中机台、导出日期为空或工厂为空时不访问数据库。</p>
     *
     * @param list         当前导出排程结果
     * @param scheduleDate 当前导出排程日期
     * @return key=硫化机台编号，value=前规格历史排程记录
     */
    private Map<String, LhScheduleResult> buildBeforeMaterialResultMap(
            List<LhScheduleResult> list, Date scheduleDate) {
        if (CollUtil.isEmpty(list) || Objects.isNull(scheduleDate)) {
            return Collections.emptyMap();
        }
        Set<String> multiMaterialMachineCodeSet = this.buildMultiMaterialMachineCodeSet(list);
        List<LhScheduleResult> triggerResults = list.stream()
                .filter(this::isBeforeMaterialTriggerResult)
                .filter(result -> !multiMaterialMachineCodeSet.contains(result.getLhMachineCode()))
                .collect(Collectors.toList());
        if (CollUtil.isEmpty(triggerResults)) {
            return Collections.emptyMap();
        }
        String factoryCode = triggerResults.stream()
                .map(LhScheduleResult::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(null);
        if (StringUtils.isBlank(factoryCode)) {
            return Collections.emptyMap();
        }
        Map<String, Date> machineCloseOutBeforeMap = triggerResults.stream()
                .filter(result -> StringUtils.isNotBlank(result.getLhMachineCode()))
                .filter(result -> Objects.nonNull(result.getClass1StartTime()))
                .collect(Collectors.toMap(
                        LhScheduleResult::getLhMachineCode,
                        LhScheduleResult::getClass1StartTime,
                        (firstStartTime, secondStartTime) -> firstStartTime.before(secondStartTime)
                                ? firstStartTime : secondStartTime,
                        LinkedHashMap::new));
        if (CollUtil.isEmpty(machineCloseOutBeforeMap)) {
            return Collections.emptyMap();
        }
        List<LhScheduleResult> beforeMaterialList = scheduleResultMapper
                .selectLatestCloseOutBeforeMaterial(
                        factoryCode, scheduleDate, machineCloseOutBeforeMap);
        if (CollUtil.isEmpty(beforeMaterialList)) {
            return Collections.emptyMap();
        }
        return beforeMaterialList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getLhMachineCode()))
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .collect(Collectors.toMap(
                        LhScheduleResult::getLhMachineCode,
                        item -> item,
                        (first, second) -> first));
    }

    /**
     * 收集当前排程日同机台存在多个物料的硫化机台编码。
     * <p>前物料已出现在当前排程日明细中时，不再查询历史前规格，避免重复插入参考行。</p>
     *
     * @param list 当前排程日排程结果
     * @return 同机台物料编码去重后大于1台的硫化机台编码集合
     */
    private Set<String> buildMultiMaterialMachineCodeSet(List<LhScheduleResult> list) {
        if (CollUtil.isEmpty(list)) {
            return Collections.emptySet();
        }
        return list.stream()
                .filter(item -> StringUtils.isNotBlank(item.getLhMachineCode()))
                .filter(item -> StringUtils.isNotBlank(item.getMaterialCode()))
                .collect(Collectors.groupingBy(
                        LhScheduleResult::getLhMachineCode,
                        Collectors.mapping(LhScheduleResult::getMaterialCode, Collectors.toSet())))
                .entrySet().stream()
                .filter(entry -> entry.getValue().size() > 1)
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
    }

    /**
     * 判断排程结果是否触发前规格物料查询。
     *
     * @param result 排程结果
     * @return true-早班有计划量且排程类型为换模或换活字块
     */
    private boolean isBeforeMaterialTriggerResult(LhScheduleResult result) {
        if (Objects.isNull(result) || Objects.isNull(result.getClass1PlanQty())
                || result.getClass1PlanQty() <= 0) {
            return false;
        }
        return "02".equals(result.getScheduleType()) || "03".equals(result.getScheduleType());
    }

    /**
     * 构建导出用胶囊使用次数Map。
     * <p>key 按导出明细行维度生成，保证同一机台在不同排程日期导出时可以分别匹配。</p>
     *
     * @param list 排程结果列表
     * @return 胶囊使用次数Map，key=工厂|硫化机台|排程日期
     */
    private Map<String, LhRepairCapsule> buildRepairCapsuleExportMap(List<LhScheduleResult> list) {
        if (PubUtil.isEmpty(list)) {
            return Collections.emptyMap();
        }
        List<String> machineCodes = list.stream()
                .map(LhScheduleResult::getLhMachineCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
        if (machineCodes.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> factoryCodes = list.stream()
                .map(LhScheduleResult::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());

        LambdaQueryWrapper<LhRepairCapsule> queryWrapper = new LambdaQueryWrapper<LhRepairCapsule>()
                .in(LhRepairCapsule::getLhCode, machineCodes)
                .eq(LhRepairCapsule::getIsDelete, DeleteFlagEnum.NORMAL.getCode());
        if (!factoryCodes.isEmpty()) {
            queryWrapper.in(LhRepairCapsule::getFactoryCode, factoryCodes);
        }
        List<LhRepairCapsule> capsuleList = lhRepairCapsuleMapper.selectList(queryWrapper);
        if (PubUtil.isEmpty(capsuleList)) {
            return Collections.emptyMap();
        }

        Map<String, List<LhRepairCapsule>> machineCapsuleMap = capsuleList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getLhCode()))
                .collect(Collectors.groupingBy(item -> buildCapsuleMachineKey(item.getFactoryCode(), item.getLhCode())));
        Map<String, LhRepairCapsule> resultMap = new HashMap<>(list.size());
        for (LhScheduleResult result : list) {
            List<LhRepairCapsule> sameMachineCapsules = machineCapsuleMap.get(buildCapsuleMachineKey(result.getFactoryCode(), result.getLhMachineCode()));
            LhRepairCapsule matched = matchRepairCapsuleByScheduleDate(sameMachineCapsules, result.getScheduleDate());
            if (Objects.nonNull(matched)) {
                resultMap.put(buildCapsuleExportKey(result), matched);
            }
        }
        return resultMap;
    }

    /**
     * 按排程日期匹配胶囊使用次数，取排程日期前一天（T-1日）的记录。
     *
     * @param capsuleList  同一硫化机台下的胶囊使用次数列表
     * @param scheduleDate 排程日期
     * @return 匹配到的胶囊使用次数，无对应记录返回null
     */
    private LhRepairCapsule matchRepairCapsuleByScheduleDate(List<LhRepairCapsule> capsuleList, Date scheduleDate) {
        if (PubUtil.isEmpty(capsuleList) || Objects.isNull(scheduleDate)) {
            return null;
        }
        Date targetDay = DateUtil.beginOfDay(DateUtil.offsetDay(scheduleDate, -1));
        return capsuleList.stream()
                .filter(item -> Objects.nonNull(item.getObtainTime()) && DateUtil.isSameDay(item.getObtainTime(), targetDay))
                .findFirst()
                .orElse(null);
    }

    /**
     * 构建胶囊L/R次数展示值。
     * <p>模板只有一个“胶囊次数L/R”单元格，因此导出时组合为“左次数/右次数”。</p>
     *
     * @param repairCapsule 胶囊使用次数
     * @return 胶囊L/R次数展示值
     */
    private String buildCapsuleCountLeftRight(LhRepairCapsule repairCapsule) {
        if (Objects.isNull(repairCapsule)) {
            return "";
        }
        String leftCount = Objects.nonNull(repairCapsule.getReplaceCapsuleCount())
                ? String.valueOf(repairCapsule.getReplaceCapsuleCount()) : "";
        String rightCount = Objects.nonNull(repairCapsule.getReplaceCapsuleCount2())
                ? String.valueOf(repairCapsule.getReplaceCapsuleCount2()) : "";
        if (StringUtils.isBlank(leftCount) && StringUtils.isBlank(rightCount)) {
            return "";
        }
        return leftCount + "/" + rightCount;
    }

    /**
     * 构建导出用成型机台Map。
     * <p>通过成型排程结果 LH_SCHEDULE_IDS 反查当前硫化排程结果ID，一个硫化ID可能关联多个成型机台。</p>
     *
     * @param list 排程结果列表
     * @return 成型机台Map，key=硫化排程结果ID，value=成型机台号
     */
    private Map<Long, String> buildCxMachineCodeExportMap(List<LhScheduleResult> list) {
        List<Long> lhScheduleIds = list.stream()
                .map(LhScheduleResult::getId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (lhScheduleIds.isEmpty()) {
            log.warn("buildCxMachineCodeExportMap: 导出列表中所有记录的ID为空，无法查询成型机台号");
            return Collections.emptyMap();
        }
        log.debug("buildCxMachineCodeExportMap: 准备查询成型机台号，硫化排程ID数量={}", lhScheduleIds.size());
        List<CxScheduleResult> cxScheduleResults;
        try {
            // 直接通过Mapper查询，避免Feign反序列化List<CxScheduleResult>失败
            cxScheduleResults = queryCxScheduleResultByLhScheduleIds(lhScheduleIds);
        } catch (Exception e) {
            log.error("buildCxMachineCodeExportMap: 查询成型排程结果失败，硫化排程ID数量={}，成型机台号列将为空", lhScheduleIds.size(), e);
            return Collections.emptyMap();
        }
        if (PubUtil.isEmpty(cxScheduleResults)) {
            log.warn("buildCxMachineCodeExportMap: 未查询到关联的成型排程结果，硫化排程ID数量={}，成型机台号列将为空", lhScheduleIds.size());
            return Collections.emptyMap();
        }
        log.debug("buildCxMachineCodeExportMap: 查询到成型排程结果数量={}", cxScheduleResults.size());

        Set<Long> exportIdSet = new HashSet<>(lhScheduleIds);
        Map<Long, LinkedHashSet<String>> machineCodeMap = new HashMap<>(lhScheduleIds.size());
        int skippedBlankMachineCode = 0;
        int skippedBlankLhScheduleIds = 0;
        for (CxScheduleResult cxScheduleResult : cxScheduleResults) {
            if (StringUtils.isBlank(cxScheduleResult.getCxMachineCode())) {
                skippedBlankMachineCode++;
                continue;
            }
            if (StringUtils.isBlank(cxScheduleResult.getLhScheduleIds())) {
                skippedBlankLhScheduleIds++;
                continue;
            }
            List<Long> parsedIds = parseLhScheduleIds(cxScheduleResult.getLhScheduleIds());
            if (parsedIds.isEmpty()) {
                log.warn("buildCxMachineCodeExportMap: 成型排程结果ID={}的LH_SCHEDULE_IDS='{}'解析后为空",
                        cxScheduleResult.getId(), cxScheduleResult.getLhScheduleIds());
                continue;
            }
            for (Long lhScheduleId : parsedIds) {
                if (!exportIdSet.contains(lhScheduleId)) {
                    continue;
                }
                machineCodeMap.computeIfAbsent(lhScheduleId, key -> new LinkedHashSet<>())
                        .add(cxScheduleResult.getCxMachineCode().trim());
            }
        }
        if (skippedBlankMachineCode > 0) {
            log.warn("buildCxMachineCodeExportMap: 跳过{}条成型机台号为空的成型排程结果", skippedBlankMachineCode);
        }
        if (skippedBlankLhScheduleIds > 0) {
            log.warn("buildCxMachineCodeExportMap: 跳过{}条硫化排程ID为空的成型排程结果", skippedBlankLhScheduleIds);
        }
        log.debug("buildCxMachineCodeExportMap: 最终匹配到成型机台号的硫化排程ID数量={}/{}", machineCodeMap.size(), lhScheduleIds.size());
        return machineCodeMap.entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> String.join(";", entry.getValue()),
                        (oldValue, newValue) -> oldValue,
                        HashMap::new
                ));
    }

    /**
     * 解析成型排程结果中的硫化排程ID字符串。
     * <p>兼容逗号、中文逗号、斜杠、分号和空白分隔，避免历史数据分隔符不一致导致反查失败。</p>
     *
     * @param lhScheduleIds 硫化排程ID字符串
     * @return 硫化排程ID列表
     */
    private List<Long> parseLhScheduleIds(String lhScheduleIds) {
        if (StringUtils.isBlank(lhScheduleIds)) {
            return Collections.emptyList();
        }
        List<Long> result = new ArrayList<>();
        for (String token : lhScheduleIds.split("[,，/;；\\s]+")) {
            if (StringUtils.isBlank(token)) {
                continue;
            }
            try {
                result.add(Long.valueOf(token.trim()));
            } catch (NumberFormatException ignored) {
                // 历史脏数据不影响导出，无法解析的片段直接跳过。
            }
        }
        return result;
    }

    /**
     * 根据硫化排程结果ID列表查询关联的成型排程结果。
     * <p>LH_SCHEDULE_IDS 字段保存为逗号分隔字符串，使用 FIND_IN_SET 进行匹配，
     * 兼容历史数据中的中文逗号、斜杠、分号等分隔符。</p>
     * <p>直接通过本地Mapper查询，避免Feign反序列化 List&lt;CxScheduleResult&gt; 时
     * 出现"Cannot deserialize from Object value"错误。</p>
     *
     * @param lhScheduleIds 硫化排程结果ID列表
     * @return 成型排程结果列表
     */
    private List<CxScheduleResult> queryCxScheduleResultByLhScheduleIds(List<Long> lhScheduleIds) {
        if (lhScheduleIds == null || lhScheduleIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> queryIds = lhScheduleIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (queryIds.isEmpty()) {
            return Collections.emptyList();
        }
        QueryWrapper<CxScheduleResult> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("IS_DELETE", "0");
        queryWrapper.and(wrapper -> {
            boolean first = true;
            for (Long lhScheduleId : queryIds) {
                // LH_SCHEDULE_IDS 主要保存为逗号分隔字符串，同时兼容历史数据中的中文逗号、斜杠和分号。
                // 统一转成英文逗号后再使用 FIND_IN_SET，避免 ID=1 误匹配 10、11。
                String findInSetSql = "FIND_IN_SET({0}, REPLACE(REPLACE(REPLACE(REPLACE(REPLACE(LH_SCHEDULE_IDS, '，', ','), '/', ','), '；', ','), ';', ','), ' ', ''))";
                if (first) {
                    wrapper.apply(findInSetSql, String.valueOf(lhScheduleId));
                    first = false;
                } else {
                    wrapper.or().apply(findInSetSql, String.valueOf(lhScheduleId));
                }
            }
        });
        return cxScheduleResultMapper.selectList(queryWrapper);
    }

    /**
     * 构建导出用“硫化产量今天夜班”Map。
     * <p>按用户要求，使用 T_LH_DAY_FINISH_QTY 中同工厂、同物料从当月 1 日到排程日当天的
     * DAY_FINISH_QTY 汇总值，再叠加 T_LH_SCHE_FINISH_QTY 中排程日当天同工厂、同物料的
     * CLASS1_FINISH_QTY 之和。两个来源都先一次性查出导出列表涉及的数据，再在内存中按
     * “工厂+物料”聚合，避免逐行查询数据库。</p>
     *
     * @param list 排程结果列表
     * @return 硫化产量今天夜班Map，key=工厂|物料编码
     */
    /**
     * 构建硫化产量今天夜班的Map（供导出和列表展示用）
     * <p>计算逻辑：从本月1日到最大排程日期当天的日产量（LhDayFinishQty.DAY_FINISH_QTY）
     * + 最大排程日期当天的1班完成量（LhScheFinishQty.CLASS1_FINISH_QTY）
     *
     * @param list 排程结果列表，用于提取工厂和物料查询范围
     * @return key=工厂编码|物料编码，value=今天夜班总产量BigDecimal
     */
    // scheduleDate 用于固定 T 日口径；为空时兼容旧调用，回退为列表最大排程日期。
    private Map<String, Object> buildTodayNightFinishQtyExportMap(List<LhScheduleResult> list, Date scheduleDate) {
        if (PubUtil.isEmpty(list)) {
            return Collections.emptyMap();
        }
        List<String> factoryCodes = list.stream()
                .map(LhScheduleResult::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
        List<String> materialCodes = list.stream()
                .map(LhScheduleResult::getMaterialCode)
                .filter(StringUtils::isNotBlank)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
        if (factoryCodes.isEmpty() || materialCodes.isEmpty()) {
            log.warn("buildTodayNightFinishQtyExportMap: 工厂编码或物料编码为空，工厂数={}, 物料数={}", factoryCodes.size(), materialCodes.size());
            return Collections.emptyMap();
        }

        // 优先使用入参 scheduleDate，从班次日历取第一个班次的日期作为 T 日
        // 硫化产量今天夜班 = 1号到T-1日的日完成量总和 + T-2日夜班班次完成量
        Date baseScheduleDate = Objects.nonNull(scheduleDate)
                ? DateUtil.beginOfDay(scheduleDate)
                : list.stream()
                .map(LhScheduleResult::getScheduleDate)
                .filter(Objects::nonNull)
                .max(Date::compareTo)
                .map(DateUtil::beginOfDay)
                .orElse(DateUtil.beginOfDay(DateUtil.date()));
        List<LhScheduleShiftDateVO> shiftDateList = listScheduleShiftDates(baseScheduleDate);
        String firstShiftDateStr = PubUtil.isNotEmpty(shiftDateList) ? shiftDateList.get(0).getShiftDate() : null;
        Date targetScheduleDate = null;
        if (StringUtils.isNotBlank(firstShiftDateStr)) {
            // 先解析月日
            Date parsed = DateUtil.parse(firstShiftDateStr, "MM/dd");
            if (parsed != null) {
                int baseYear = DateUtil.year(baseScheduleDate);
                int baseMonth = DateUtil.month(baseScheduleDate) + 1;
                int parsedMonth = DateUtil.month(parsed) + 1;
                int parsedDay = DateUtil.dayOfMonth(parsed);
                // 跨年判断：如果解析的月份小于基准日期的月份，说明是去年
                if (parsedMonth < baseMonth) {
                    targetScheduleDate = DateUtil.parse(baseYear - 1 + "-" + firstShiftDateStr.replace("/", "-"), "yyyy-MM-dd");
                } else {
                    targetScheduleDate = DateUtil.parse(baseYear + "-" + firstShiftDateStr.replace("/", "-"), "yyyy-MM-dd");
                }
            }
        }
        if (targetScheduleDate == null) {
            targetScheduleDate = baseScheduleDate;
        }
        // 硫化产量今天夜班 = 1号到T-1日的日完成量总和 + T日class1FinishQty
        Date nextDayStart = DateUtil.offsetDay(targetScheduleDate, 1);
        Date monthStart = DateUtil.beginOfMonth(targetScheduleDate);
        log.debug("buildTodayNightFinishQtyExportMap: T日={}, T+1日={}, 月初={}, 工厂数={}, 物料数={}",
                DateUtil.formatDate(targetScheduleDate), DateUtil.formatDate(nextDayStart),
                DateUtil.formatDate(monthStart),
                factoryCodes.size(), materialCodes.size());

        // 日完成量查询：1号到T-1日
        List<LhDayFinishQty> finishQtyList = lhDayFinishQtyMapper.selectList(
                new LambdaQueryWrapper<LhDayFinishQty>()
                        .in(LhDayFinishQty::getFactoryCode, factoryCodes)
                        .in(LhDayFinishQty::getMaterialCode, materialCodes)
                        .ge(LhDayFinishQty::getFinishDate, monthStart)
                        .lt(LhDayFinishQty::getFinishDate, targetScheduleDate));
        log.debug("buildTodayNightFinishQtyExportMap: T_LH_DAY_FINISH_QTY查询结果数量={}", finishQtyList.size());
        Map<String, BigDecimal> finishQtyMap = new HashMap<>(16);
        for (LhDayFinishQty finishQty : finishQtyList) {
            if (StringUtils.isBlank(finishQty.getFactoryCode()) || StringUtils.isBlank(finishQty.getMaterialCode())) {
                continue;
            }
            BigDecimal dayFinishQty = Objects.nonNull(finishQty.getDayFinishQty())
                    ? finishQty.getDayFinishQty() : BigDecimal.ZERO;
            finishQtyMap.merge(
                    buildMaterialFactoryExportKey(finishQty.getFactoryCode(), finishQty.getMaterialCode()),
                    dayFinishQty,
                    BigDecimal::add);
        }

        // 排程完成量查询：T日class1FinishQty（夜班完成量）
        LambdaQueryWrapper<LhScheFinishQty> query = new LambdaQueryWrapper<>();
        query.in(LhScheFinishQty::getFactoryCode, factoryCodes)
                .in(LhScheFinishQty::getMaterialCode, materialCodes)
                .eq(LhScheFinishQty::getScheduleDate, targetScheduleDate);
        List<LhScheFinishQty> scheFinishQtyList = lhScheFinishQtyMapper.selectList(query);
        log.debug("buildTodayNightFinishQtyExportMap: T_LH_SCHE_FINISH_QTY查询结果数量={}", scheFinishQtyList.size());
        for (LhScheFinishQty finishQty : scheFinishQtyList) {
            if (StringUtils.isBlank(finishQty.getFactoryCode()) || StringUtils.isBlank(finishQty.getMaterialCode())) {
                continue;
            }
            BigDecimal class1FinishQty = Objects.nonNull(finishQty.getClass1FinishQty())
                    ? finishQty.getClass1FinishQty() : BigDecimal.ZERO;
            finishQtyMap.merge(
                    buildMaterialFactoryExportKey(finishQty.getFactoryCode(), finishQty.getMaterialCode()),
                    class1FinishQty,
                    BigDecimal::add);
        }
        log.debug("buildTodayNightFinishQtyExportMap: 最终聚合结果key数量={}", finishQtyMap.size());
        return new HashMap<>(finishQtyMap);
    }

    @Override
    public Map<String, Object> buildTodayNightFinishQtyMap(List<LhScheduleResult> list) {
        // 供列表接口调用，查询排程页面显示的"硫化产量今天夜班"字段
        return buildTodayNightFinishQtyExportMap(list, null);
    }

    @Override
    public Map<String, Object> buildTodayNightFinishQtyMap(List<LhScheduleResult> list, Date scheduleDate) {
        // 列表接口传入查询条件中的排程日期时，按该日期作为 T 日查询今天夜班完成量。
        return buildTodayNightFinishQtyExportMap(list, scheduleDate);
    }

    /**
     * 构建物料工厂匹配key。
     *
     * @param factoryCode  工厂编号
     * @param materialCode 物料编码
     * @return 物料工厂匹配key
     */
    private String buildMaterialFactoryExportKey(String factoryCode, String materialCode) {
        return StringUtils.defaultString(factoryCode).trim() + "|" + StringUtils.defaultString(materialCode).trim();
    }

    /**
     * 构建胶囊导出明细行key。
     *
     * @param result 排程结果
     * @return 明细行key
     */
    private String buildCapsuleExportKey(LhScheduleResult result) {
        String scheduleDay = Objects.nonNull(result.getScheduleDate()) ? DateUtil.formatDate(result.getScheduleDate()) : "";
        return buildCapsuleMachineKey(result.getFactoryCode(), result.getLhMachineCode()) + "|" + scheduleDay;
    }

    /**
     * 构建胶囊机台匹配key。
     *
     * @param factoryCode   工厂编号
     * @param lhMachineCode 硫化机台编号
     * @return 机台匹配key
     */
    private String buildCapsuleMachineKey(String factoryCode, String lhMachineCode) {
        return StringUtils.defaultString(factoryCode).trim() + "|" + StringUtils.defaultString(lhMachineCode).trim();
    }


    /**
     * 构建导出首行汇总数据
     *
     * @param list 排程结果列表
     * @return 汇总行数据
     */
    private Map<String, Object> buildSummaryRow(List<LhScheduleResult> list) {
        Map<String, Object> row = new HashMap<>(96);
        int totalPlanQty = 0;

        // 首行汇总按班次横向展示：每个班的计划量、完成量都取所有明细的纵向合计。
        // 例如 class1PlanQty = 所有明细的 1 班计划量之和。
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            int classPlanQty = sumPlanQtyByShift(list, shift);
            int classFinishQty = sumFinishQtyByShift(list, shift);
            row.put("class" + shift + "PlanQty", classPlanQty);
            row.put("class" + shift + "FinishQty", classFinishQty);
            totalPlanQty += classPlanQty;
        }

        // 模板最后区域有两个不同口径：
        // dailyPlanQty 对应“合计”的计划量，只统计 6、7、8 班；
        // totalFinishQty 对应“合计”的实际量，也只统计 6、7、8 班；
        // totalPlanQty 对应“总计”，统计 1~8 班的全部计划量。
        row.put("dailyPlanQty", sumPlanQtyByShift(list, 6)
                + sumPlanQtyByShift(list, 7)
                + sumPlanQtyByShift(list, 8));
        row.put("totalFinishQty", sumFinishQtyByShift(list, 6)
                + sumFinishQtyByShift(list, 7)
                + sumFinishQtyByShift(list, 8));
        row.put("totalPlanQty", totalPlanQty);
        row.put("totalDailyPlanQty", sumTotalDailyPlanQty(list));
        return row;
    }

    /**
     * 汇总明细行订单总计划数量。
     * <p>模板 CE 列使用 totalDailyPlanQty，和日计划 dailyPlanQty、总计 totalPlanQty 是不同展示口径，
     * 因此这里单独按明细上的 TOTAL_DAILY_PLAN_QTY 求和。</p>
     *
     * @param list 排程结果列表
     * @return 订单总计划数量合计
     */
    private int sumTotalDailyPlanQty(List<LhScheduleResult> list) {
        return list.stream()
                .map(LhScheduleResult::getTotalDailyPlanQty)
                .filter(Objects::nonNull)
                .mapToInt(Integer::intValue)
                .sum();
    }

    /**
     * 汇总指定班次计划量
     *
     * @param list  排程结果列表
     * @param shift 班次序号
     * @return 计划量合计
     */
    private int sumPlanQtyByShift(List<LhScheduleResult> list, int shift) {
        return list.stream()
                .map(result -> getClassPlanQty(result, shift))
                .filter(Objects::nonNull)
                .mapToInt(Integer::intValue)
                .sum();
    }

    /**
     * 汇总指定班次完成量
     *
     * @param list  排程结果列表
     * @param shift 班次序号
     * @return 完成量合计
     */
    private int sumFinishQtyByShift(List<LhScheduleResult> list, int shift) {
        return list.stream()
                .map(result -> getClassFinishQty(result, shift))
                .filter(Objects::nonNull)
                .mapToInt(Integer::intValue)
                .sum();
    }

    /**
     * 构建班次顺序
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return 班次顺序
     * @deprecated 已被 {@link #buildContinuousShiftOrderMap} + {@link #getContinuousShiftOrder} 替代，
     * 不再使用数据库字段 scheduleOrder，改为同一机台按物料上机先后连续编排
     */
    @Deprecated
    private Object buildShiftOrder(LhScheduleResult result, int shift) {
        Integer planQty = getClassPlanQty(result, shift);
        return Objects.nonNull(planQty) && planQty > 0 ? result.getScheduleOrder() : "";
    }

    /**
     * 构建同一机台内物料上机顺序映射。
     * <p>编排规则：按硫化机台分组，同机台物料按首次有计划量的实际开始时间排序并从1编号；
     * 同一物料一旦取得顺序号，其所有有计划量班次均沿用该顺序号。</p>
     *
     * @param scheduleResultList 排程结果列表，包含导出明细及需要参与顺序计算的前规格参考结果
     * @return key=物料编码|排程结果ID，value=该记录在各班次的顺序值Map（班次号→顺序值）
     */
    private Map<String, Map<Integer, Integer>> buildContinuousShiftOrderMap(
            List<LhScheduleResult> scheduleResultList) {
        Map<String, Map<Integer, Integer>> resultMap = new HashMap<>(scheduleResultList.size());
        if (PubUtil.isEmpty(scheduleResultList)) {
            return resultMap;
        }

        Map<String, List<LhScheduleResult>> machineGroupMap = scheduleResultList.stream()
                .collect(Collectors.groupingBy(
                        result -> StringUtils.defaultString(result.getLhMachineCode()),
                        LinkedHashMap::new,
                        Collectors.toList()));

        machineGroupMap.values().forEach(machineResultList -> {
            List<LhScheduleResult> orderedResultList = machineResultList.stream()
                    .filter(result -> this.findFirstPlannedShift(result) <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT)
                    .sorted(Comparator
                            .comparing(this::findFirstPlannedStartTime, Comparator.nullsLast(Date::compareTo))
                            .thenComparingInt(this::findFirstPlannedShift)
                            .thenComparing(result -> StringUtils.defaultString(result.getMaterialCode())))
                    .collect(Collectors.toList());
            Map<String, Integer> materialOrderMap = new LinkedHashMap<>();
            int nextOrder = 1;

            for (LhScheduleResult result : orderedResultList) {
                String materialCode = StringUtils.defaultString(result.getMaterialCode());
                Integer materialOrder = materialOrderMap.get(materialCode);
                if (Objects.isNull(materialOrder)) {
                    materialOrder = nextOrder++;
                    materialOrderMap.put(materialCode, materialOrder);
                }
                for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
                    Integer planQty = getClassPlanQty(result, shift);
                    if (Objects.nonNull(planQty) && planQty > 0) {
                        resultMap.computeIfAbsent(buildShiftOrderMapKey(result), key -> new HashMap<>())
                                .put(shift, materialOrder);
                    }
                }
            }
        });
        return resultMap;
    }

    /**
     * 查找排程结果首个有计划量班次的实际开始时间。
     *
     * @param result 排程结果
     * @return 首次生产开始时间；无有效开始时间时返回null
     */
    private Date findFirstPlannedStartTime(LhScheduleResult result) {
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Integer planQty = getClassPlanQty(result, shift);
            if (Objects.nonNull(planQty) && planQty > 0) {
                Date startTime = ShiftFieldUtil.getShiftStartTime(result, shift);
                if (Objects.nonNull(startTime)) {
                    return startTime;
                }
            }
        }
        return null;
    }

    /**
     * 查找排程结果首个有计划量的班次序号。
     *
     * @param result 排程结果
     * @return 首个有计划量班次；无计划量时返回最大班次数加1
     */
    private int findFirstPlannedShift(LhScheduleResult result) {
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Integer planQty = getClassPlanQty(result, shift);
            if (Objects.nonNull(planQty) && planQty > 0) {
                return shift;
            }
        }
        return LhScheduleConstant.MAX_SHIFT_SLOT_COUNT + 1;
    }

    // ==================== 导出着色规则 ====================

    /**
     * 灰底样式（交替前后标识）。
     */
    private static final ExcelStyleVo GRAY_STYLE = createGrayStyle();

    /**
     * 淡橙底样式（余量不足标识）。
     */
    private static final ExcelStyleVo ORANGE_STYLE = createOrangeStyle();

    private static ExcelStyleVo createGrayStyle() {
        ExcelStyleVo vo = new ExcelStyleVo();
        vo.setRgbColor(new ExcelStyleVo.RgbColor(0xD9, 0xD9, 0xD9));
        return vo;
    }

    private static ExcelStyleVo createOrangeStyle() {
        ExcelStyleVo vo = new ExcelStyleVo();
        vo.setRgbColor(new ExcelStyleVo.RgbColor(0xFC, 0xD5, 0xB4));
        return vo;
    }
    /**
     * 为导出明细行应用着色规则。
     *
     * <p>规则：同一机台发生收尾后，后续再次排产的规格视为收尾后的新开规格或再生产，
     * 机台/物料号/物料描述列涂灰；同时把对应收尾行的机台列涂灰。</p>
     * <p>规则 3（已移至 exportData 方法）：主字段 isEnd=1 的余量收尾行，
     * dailyPlanQty（合计余量）列涂淡橙；isEmbryoConfirmEnding=1 的行胎胚库存列涂淡橙。</p>
     *
     * @param row       导出行数据
     * @param styleFlag 导出行样式标记
     */
    private void applyExportRowStyle(Map<String, Object> row, ExportRowStyleFlag styleFlag) {
        if (Objects.isNull(styleFlag)) {
            return;
        }
        if (styleFlag.isMachineCodeGray()) {
            row.put("style_lhMachineCode", GRAY_STYLE);
        }
        if (styleFlag.isMaterialInfoGray()) {
            row.put("style_materialCode", GRAY_STYLE);
            row.put("style_materialDesc", GRAY_STYLE);
        }
        if (isHasMorePlanQty(row)) {
            row.put("style_totalDailyPlanQty", GRAY_STYLE);
        }
    }

    /**
     * 构建导出明细行的同机台收尾后涂灰标记。
     *
     * <p>入参需使用最终导出顺序。同一机台出现收尾行时，先暂存该收尾行；
     * 后续同机台仍有计划量的行，标记为收尾后的新开规格或再生产，导出时机台/物料号/物料描述列统一涂灰；
     * 同时回标暂存收尾行的机台列涂灰。若收尾后没有后续计划量，则收尾行不涂灰。</p>
     *
     * @param sortedList 已按导出顺序排序的排程结果
     * @return 每条排程结果的导出样式标记
     */
    private static Map<LhScheduleResult, ExportRowStyleFlag> buildMachinePostCloseOutStyleFlagMap(List<LhScheduleResult> sortedList) {
        if (PubUtil.isEmpty(sortedList)) {
            return Collections.emptyMap();
        }
        Map<LhScheduleResult, ExportRowStyleFlag> styleFlagMap = new IdentityHashMap<>(sortedList.size());
        Map<String, LhScheduleResult> pendingCloseOutRowMap = new HashMap<>(sortedList.size());
        for (LhScheduleResult result : sortedList) {
            ExportRowStyleFlag styleFlag = new ExportRowStyleFlag();
            styleFlagMap.put(result, styleFlag);

            String machineCode = StringUtils.trimToEmpty(result.getLhMachineCode());
            if (StringUtils.isBlank(machineCode)) {
                continue;
            }

            LhScheduleResult pendingCloseOutRow = pendingCloseOutRowMap.get(machineCode);
            if (Objects.nonNull(pendingCloseOutRow) && hasAnyPlanQty(result)) {
                // 同物料不同产品状态切换（如正规→量试→试制）不是新开规格，不涂灰
                if (!StringUtils.equals(result.getMaterialCode(), pendingCloseOutRow.getMaterialCode())) {
                    styleFlag.setMachineCodeGray(true);
                    styleFlag.setMaterialInfoGray(true);
                    ExportRowStyleFlag closeOutStyleFlag = styleFlagMap.get(pendingCloseOutRow);
                    if (Objects.nonNull(closeOutStyleFlag)) {
                        closeOutStyleFlag.setMachineCodeGray(true);
                    }
                }
            }

            if (isCloseOutSku(result)) {
                pendingCloseOutRowMap.put(machineCode, result);
            }
        }
        return styleFlagMap;
    }

    /**
     * 判断是否为收尾行：任一班次 classXIsEnd 为收尾、量试或试验标记。
     *
     * <p>取值含义：0-正规正常，1-正规收尾，2-量试，3-试验/试制。</p>
     *
     * @param result 排程结果
     * @return true 表示该行存在收尾班次
     */
    private static boolean isCloseOutSku(LhScheduleResult result) {
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Object isEndValue = BeanUtil.getProperty(result, "class" + shift + "IsEnd");
            String isEnd = StringUtils.trimToEmpty(Objects.toString(isEndValue, ""));
            if (ApsConstant.APS_STRING_1.equals(isEnd)
                    || ApsConstant.APS_STRING_2.equals(isEnd)
                    || ApsConstant.APS_STRING_3.equals(isEnd)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 20260710+ 是否还有断点后的计划量
     *
     * @param row
     * @return
     */
    private boolean isHasMorePlanQty(Map<String, Object> row) {
        Integer totalDailyPlanQty = (Integer) row.get("totalDailyPlanQty");
        Integer monthPlanSumTotal = (Integer) row.get("monthPlanSumTotal");
        if (null == monthPlanSumTotal || monthPlanSumTotal == BigDecimal.ZERO.intValue()) {
            monthPlanSumTotal = totalDailyPlanQty;
        }
        return !monthPlanSumTotal.equals(totalDailyPlanQty);
    }

    /**
     * 判断排程结果是否存在任一有计划量班次。
     *
     * @param result 排程结果
     * @return true 表示存在计划量大于 0 的班次
     */
    private static boolean hasAnyPlanQty(LhScheduleResult result) {
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, shift);
            if (Objects.nonNull(planQty) && planQty > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 导出明细行样式标记。
     */
    private static class ExportRowStyleFlag {

        /**
         * 是否涂灰机台列。
         */
        private boolean machineCodeGray;

        /**
         * 是否涂灰物料号和物料描述列。
         */
        private boolean materialInfoGray;

        private boolean isMachineCodeGray() {
            return machineCodeGray;
        }

        private void setMachineCodeGray(boolean machineCodeGray) {
            this.machineCodeGray = machineCodeGray;
        }

        private boolean isMaterialInfoGray() {
            return materialInfoGray;
        }

        private void setMaterialInfoGray(boolean materialInfoGray) {
            this.materialInfoGray = materialInfoGray;
        }
    }
    /**
     * 构建顺序值映射的key。
     *
     * @param result 排程结果
     * @return key = 物料编码|排程结果ID
     */
    private String buildShiftOrderMapKey(LhScheduleResult result) {
        return StringUtils.defaultString(result.getMaterialCode()) + "|" + result.getId();
    }

    /**
     * 从连续顺序值映射中获取指定记录指定班次的顺序值。
     *
     * @param shiftOrderMap 顺序值映射
     * @param result        排程结果
     * @param shift         班次序号
     * @return 顺序值（有计划量时返回数字，无计划量时返回空字符串）
     */
    private Object getContinuousShiftOrder(Map<String, Map<Integer, Integer>> shiftOrderMap,
                                           LhScheduleResult result, int shift) {
        Integer planQty = getClassPlanQty(result, shift);
        if (Objects.isNull(planQty) || planQty <= 0) {
            return "";
        }
        String key = buildShiftOrderMapKey(result);
        Map<Integer, Integer> orderMap = shiftOrderMap.get(key);
        if (Objects.isNull(orderMap)) {
            return "";
        }
        Integer order = orderMap.get(shift);
        return Objects.nonNull(order) ? order : "";
    }

    /**
     * 构建班次维度的左右模导出值。
     * <p>前端列表的 shiftLeftRightMouldFormatter 会按班次判断是否展示左右模：
     * 如果当前班次已经超过收尾位置，或者当前班次没有计划量，则显示为空；只有当前班次确实有排产时，
     * 才展示排程结果上的左右模值。模板导出需要与列表显示保持一致，所以这里也按同一规则生成
     * class1LeftRightMould ~ class8LeftRightMould。</p>
     *
     * @param result 排程结果明细
     * @param shift  班次序号，范围 1~8
     * @return 当前班次左右模导出值
     */
    private Object buildShiftLeftRightMould(LhScheduleResult result, int shift) {
        if (Objects.isNull(result) || isShiftAfterEnding(result, shift)) {
            return "";
        }
        Integer planQty = getClassPlanQty(result, shift);
        if (Objects.isNull(planQty) || planQty <= 0) {
            return "";
        }
        return StringUtils.defaultString(result.getLeftRightMould());
    }

    /**
     * 判断指定班次是否已经超过收尾位置。
     * <p>该逻辑对齐前端 curingSchedule/index.vue 中的 isShiftAfterEnding：
     * 以各班次的 classXIsEnd 字段作为收尾标识，值为 "1" 的班次视为收尾位置，
     * 收尾位置之后的班次返回 true，导出时隐藏左右模等展示值。</p>
     *
     * @param result     排程结果明细
     * @param shiftIndex 当前班次序号
     * @return true 表示当前班次在收尾之后，需要隐藏左右模等班次展示值
     */
    private boolean isShiftAfterEnding(LhScheduleResult result, int shiftIndex) {
        if (Objects.isNull(result)) {
            return false;
        }
        // 以 classXIsEnd = "1" 的班次作为收尾位置，收尾之后的班次返回 true
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            String isEnd = ShiftFieldUtil.getShiftIsEnd(result, shift);
            if ("1".equals(isEnd)) {
                return shiftIndex > shift;
            }
        }
        return false;
    }

    /**
     * 将空数量按前端空值兜底规则转换为 0。
     *
     * @param value 数量值
     * @return 非空数量，空值返回 0
     */
    private int defaultZero(Integer value) {
        return Objects.isNull(value) ? 0 : value;
    }

    /**
     * 构建班次类型
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return 班次类型
     */
    private String buildShiftType(LhScheduleResult result, int shift, Map<String, String> endTypeMap) {
        if (isShiftAfterEnding(result, shift)) {
            return "";
        }
        Integer planQty = getClassPlanQty(result, shift);
        if (Objects.isNull(planQty) || planQty <= 0) {
            return "";
        }

        // 对齐前端 curingSchedule/index.vue 的 calcShiftIsEnd：
        // 该列展示 biz_end_type 字典含义，0=正常、1=收尾；空班次和收尾后的班次不展示。
        // 直接使用排程结果中已落库的 classXIsEnd，避免导出时重新推算导致与页面/导入数据不一致。
        String isEnd = StringUtils.defaultIfBlank(ShiftFieldUtil.getShiftIsEnd(result, shift), "0");
        return endTypeMap.getOrDefault(isEnd, isEnd);
    }

    /**
     * 构建班次维度的示方类型导出值。
     * <p>模板当前列占位符是 mouldMethod，使用新字典 lh_trial_status（S=正规示方、T=量试示方、X=试验示方）。
     * 数据库字段 constructionStage 存储的是施工阶段编码（00/01/02/03），
     * 需要先转换为标记值（S/X/T），再通过字典翻译为对应的中文展示文本。
     * 收尾后的班次不展示；没有计划量的班次不展示。</p>
     *
     * @param result 排程结果明细
     * @param shift  班次序号，范围 1~8
     * @param recipeTypeMap lh_trial_status 字典映射，key=标记值(S/X/T)，value=字典标签
     * @return 当前班次示方类型展示值
     */
    /**
     * 构建模板导入行使用的统一收尾类型。
     * <p>模板首行用于反向导入，收尾类型不再按 8 个班次分别导入，因此导出时也提供统一字段。
     * 优先取主字段 isEnd；旧数据未写主字段时，回退取第一个有计划量班次的 classXIsEnd。</p>
     *
     * @param result     排程结果
     * @param endTypeMap biz_end_type 字典映射
     * @return 收尾类型显示值
     */
    private String buildUnifiedShiftType(LhScheduleResult result, Map<String, String> endTypeMap) {
        if (Objects.isNull(result)) {
            return "";
        }
        String isEnd = StringUtils.trimToEmpty(result.getIsEnd());
        if (StringUtils.isBlank(isEnd)) {
            for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
                if (defaultZero(getClassPlanQty(result, shift)) <= 0) {
                    continue;
                }
                isEnd = ShiftFieldUtil.getShiftIsEnd(result, shift);
                break;
            }
        }
        isEnd = StringUtils.defaultIfBlank(isEnd, "0");
        return endTypeMap.getOrDefault(isEnd, isEnd);
    }

    private Object buildShiftMouldMethod(LhScheduleResult result, int shift, Map<String, String> recipeTypeMap) {
        if (Objects.isNull(result) || isShiftAfterEnding(result, shift)) {
            return "";
        }
        Integer planQty = getClassPlanQty(result, shift);
        if (Objects.isNull(planQty) || planQty <= 0) {
            return "";
        }
        // 直接使用班次维度的硫化示方类型 classXLhType，避免所有班次共用 constructionStage。
        String lhType = getClassLhType(result, shift);
        if (StringUtils.isBlank(lhType)) {
            return "";
        }
        return recipeTypeMap.getOrDefault(lhType, lhType);
    }

    /**
     * 构建班次维度的产品状态展示文本。
     * <p>参照 buildShiftMouldMethod 的判定逻辑：仅当该班次在收尾班次之前且计划量大于 0 时，
     * 才返回产品状态（productStatus）对应的 lh_trial_status 字典中文描述；其余情况返回空字符串。</p>
     *
     * @param result        排程结果
     * @param shift         班次序号
     * @param recipeTypeMap lh_trial_status 字典映射
     * @return 产品状态展示文本
     */
    private Object buildShiftProductStatus(LhScheduleResult result, int shift, Map<String, String> recipeTypeMap) {
        if (Objects.isNull(result) || isShiftAfterEnding(result, shift)) {
            return "";
        }
        Integer planQty = getClassPlanQty(result, shift);
        if (Objects.isNull(planQty) || planQty <= 0) {
            return "";
        }
        // 产品状态（S/T/X）直接对应 lh_trial_status 字典值，转换为中文描述。
        String productStatus = result.getProductStatus();
        if (StringUtils.isBlank(productStatus)) {
            return "";
        }
        return recipeTypeMap.getOrDefault(productStatus, productStatus);
    }

    /**
     * 将施工阶段编码转换为 lh_trial_status 字典的展示文本。
     * <p>constructionStage 编码与 lh_trial_status 标记值的对应关系：
     * 00/0 → 无工艺（不在字典中，直接返回"无工艺"）
     * 01 → X（试验示方）
     * 02 → T（量试示方）
     * 03 → S（正规示方）
     * 先将 constructionStage 转为标记值，再从字典映射中取标签。</p>
     *
     * @param constructionStage 施工阶段字典值
     * @param recipeTypeMap lh_trial_status 字典映射
     * @return 示方类型展示文本
     */
    /**
     * 构建模板导入行使用的统一示方类型。
     * <p>模板首行用于反向导入，示方类型不再按 8 个班次分别导入，因此导出时也提供统一字段。
     * 优先取第一个有计划量班次的 classXLhType；没有班次值时回退使用 constructionStage。</p>
     *
     * @param result        排程结果
     * @param recipeTypeMap lh_trial_status 字典映射
     * @return 示方类型显示值
     */
    private String buildUnifiedLhType(LhScheduleResult result, Map<String, String> recipeTypeMap) {
        if (Objects.isNull(result)) {
            return "";
        }
        String lhType = "";
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            if (defaultZero(getClassPlanQty(result, shift)) <= 0) {
                continue;
            }
            lhType = getClassLhType(result, shift);
            if (StringUtils.isNotBlank(lhType)) {
                break;
            }
        }
        if (StringUtils.isBlank(lhType)) {
            return buildLhTrialStatusName(result.getConstructionStage(), recipeTypeMap);
        }
        return recipeTypeMap.getOrDefault(lhType, lhType);
    }

    private String buildLhTrialStatusName(String constructionStage, Map<String, String> recipeTypeMap) {
        String dictValue = StringUtils.defaultIfBlank(constructionStage, "00");
        String markFlag = convertConstructionStageToMarkFlag(dictValue);
        if ("00".equals(markFlag)) {
            return "无工艺";
        }
        return recipeTypeMap.getOrDefault(markFlag, markFlag);
    }

    /**
     * 将施工阶段编码转换为 lh_trial_status 字典的标记值。
     * <p>映射关系：00/0→00（无工艺），01→X（试验），02→T（量试），03→S（正规）</p>
     *
     * @param constructionStage 施工阶段编码
     * @return 标记值（S/X/T/00）
     */
    private String convertConstructionStageToMarkFlag(String constructionStage) {
        if ("0".equals(constructionStage) || "00".equals(constructionStage)) {
            return "00";
        }
        if ("01".equals(constructionStage)) {
            return "X";
        }
        if ("02".equals(constructionStage)) {
            return "T";
        }
        if ("03".equals(constructionStage)) {
            return "S";
        }
        return constructionStage;
    }

    /**
     * 加载硫化示方类型字典（lh_trial_status），构建标记值→标签的映射。
     * <p>字典值：S=正规示方、T=量试示方、X=试验示方</p>
     *
     * @return 标记值→标签映射
     */
    /**
     * 获取指定班次的硫化示方类型。
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return class1LhType~class8LhType 的字段值
     */
    private String getClassLhType(LhScheduleResult result, int shift) {
        if (Objects.isNull(result)) {
            return "";
        }
        switch (shift) {
            case 1:
                return result.getClass1LhType();
            case 2:
                return result.getClass2LhType();
            case 3:
                return result.getClass3LhType();
            case 4:
                return result.getClass4LhType();
            case 5:
                return result.getClass5LhType();
            case 6:
                return result.getClass6LhType();
            case 7:
                return result.getClass7LhType();
            case 8:
                return result.getClass8LhType();
            default:
                return "";
        }
    }

    /**
     * 加载收尾类型字典（biz_end_type），构建字典值→标签的映射。
     *
     * @return 字典值→标签映射
     */
    private Map<String, String> loadBizEndTypeDictMap() {
        List<SysDictData> dictList = sysDictDataCacheService.getType("biz_end_type");
        if (dictList == null || dictList.isEmpty()) {
            Map<String, String> defaultMap = new HashMap<>(4);
            defaultMap.put("0", "正常");
            defaultMap.put("1", "收尾");
            return defaultMap;
        }
        return dictList.stream()
                .filter(d -> StringUtils.isNotEmpty(d.getDictValue()))
                .collect(Collectors.toMap(SysDictData::getDictValue, SysDictData::getDictLabel,
                        (a, b) -> a, LinkedHashMap::new));
    }

    private Map<String, String> loadLhTrialStatusDictMap() {
        List<SysDictData> dictList = sysDictDataCacheService.getType("lh_trial_status");
        if (dictList == null || dictList.isEmpty()) {
            return Collections.emptyMap();
        }
        return dictList.stream()
                .filter(d -> StringUtils.isNotEmpty(d.getDictValue()))
                .collect(Collectors.toMap(SysDictData::getDictValue, SysDictData::getDictLabel,
                        (a, b) -> a, LinkedHashMap::new));
    }

    /**
     * 汇总实际完成量
     *
     * @param result 排程结果
     * @return 实际完成量合计
     */
    private int sumFinishQty(LhScheduleResult result) {
        int total = 0;
        for (int shift = 1; shift <= LhScheduleConstant.MAX_SHIFT_SLOT_COUNT; shift++) {
            Integer finishQty = getClassFinishQty(result, shift);
            total += Objects.isNull(finishQty) ? 0 : finishQty;
        }
        return total;
    }

    /**
     * 获取指定班次计划量
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return 计划量
     */
    private Integer getClassPlanQty(LhScheduleResult result, int shift) {
        switch (shift) {
            case 1:
                return result.getClass1PlanQty();
            case 2:
                return result.getClass2PlanQty();
            case 3:
                return result.getClass3PlanQty();
            case 4:
                return result.getClass4PlanQty();
            case 5:
                return result.getClass5PlanQty();
            case 6:
                return result.getClass6PlanQty();
            case 7:
                return result.getClass7PlanQty();
            case 8:
                return result.getClass8PlanQty();
            default:
                return null;
        }
    }

    /**
     * 获取指定班次完成量
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return 完成量
     */
    private Integer getClassFinishQty(LhScheduleResult result, int shift) {
        switch (shift) {
            case 1:
                return result.getClass1FinishQty();
            case 2:
                return result.getClass2FinishQty();
            case 3:
                return result.getClass3FinishQty();
            case 4:
                return result.getClass4FinishQty();
            case 5:
                return result.getClass5FinishQty();
            case 6:
                return result.getClass6FinishQty();
            case 7:
                return result.getClass7FinishQty();
            case 8:
                return result.getClass8FinishQty();
            default:
                return null;
        }
    }

    /**
     * 获取指定班次原因分析
     *
     * @param result 排程结果
     * @param shift  班次序号
     * @return 原因分析
     */
    private String getClassAnalysis(LhScheduleResult result, int shift) {
        switch (shift) {
            case 1:
                return result.getClass1Analysis();
            case 2:
                return result.getClass2Analysis();
            case 3:
                return result.getClass3Analysis();
            case 4:
                return result.getClass4Analysis();
            case 5:
                return result.getClass5Analysis();
            case 6:
                return result.getClass6Analysis();
            case 7:
                return result.getClass7Analysis();
            case 8:
                return result.getClass8Analysis();
            default:
                return null;
        }
    }

    @Override
    public String[] getQueryFormulas() {
        return new String[]{
                "embryoCode,structureName,mainMaterialDesc->getcolsvaluewithcondition(T_MDM_MATERIAL_INFO, [EMBRYO_CODE,STRUCTURE_NAME,EMBRYO_DESC], MATERIAL_CODE, materialCode, IS_DELETE=0)"
        };
    }


    @Override
    public String[] getQueryFormulasByDesc() {
        return new String[]{
                "materialCode->getcolvaluewithcondition(T_MDM_MATERIAL_INFO, MATERIAL_CODE, MATERIAL_DESC, materialDesc, IS_DELETE=0)",
                "embryoCode->getcolvaluewithcondition(T_MDM_MATERIAL_INFO, EMBRYO_CODE, EMBRYO_DESC, mainMaterialDesc, IS_DELETE=0)"
        };
    }

}
