package com.zlt.aps.lh.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.ruoyi.api.gateway.system.domain.ExportLog;
import com.ruoyi.api.gateway.system.domain.ImportErrorLog;
import com.ruoyi.api.gateway.system.domain.ImportLog;
import com.ruoyi.api.gateway.system.domain.vo.ImportContext;
import com.ruoyi.api.gateway.system.service.IExportLogService;
import com.ruoyi.api.gateway.system.service.IImportErrorLogService;
import com.ruoyi.api.gateway.system.service.IImportLogService;
import com.ruoyi.common.constant.HttpStatus;
import com.ruoyi.common.core.utils.DateUtils;
import com.ruoyi.common.core.utils.ServletUtils;
import com.ruoyi.common.core.utils.poi.ExcelUtil;
import com.ruoyi.common.core.web.domain.AjaxResult;
import com.ruoyi.common.core.web.domain.BaseEntity;
import com.ruoyi.common.core.web.page.TableDataInfo;
import com.ruoyi.common.exception.ServiceException;
import com.ruoyi.common.i18n.utils.I18nUtil;
import com.ruoyi.common.log.annotation.Log;
import com.ruoyi.common.log.enums.BusinessType;
import com.zlt.aps.autoLogin.feign.FeignTokenHelper;
import com.zlt.aps.autoLogin.loginUtils.annotation.AutoLoginLog;
import com.zlt.aps.common.core.constant.ApsConstant;
import com.zlt.aps.constant.FactoryConstant;
import com.zlt.aps.enums.ConstructionStageEnum;
import com.zlt.aps.itf.mes.IMesItfService;
import com.zlt.aps.lh.api.domain.dto.*;
import com.zlt.aps.lh.api.domain.entity.LhScheduleResult;
import com.zlt.aps.lh.api.domain.vo.LhEmbryoMachineMappingVO;
import com.zlt.aps.lh.api.domain.vo.LhScheduleResultTemplateImportVO;
import com.zlt.aps.lh.api.domain.vo.LhScheduleShiftDateVO;
import com.zlt.aps.lh.api.domain.vo.ScheduleSummaryReportVO;
import com.zlt.aps.lh.api.enums.DeleteFlagEnum;
import com.zlt.aps.lh.component.LhIssueFingerprintStore;
import com.zlt.aps.lh.component.ScheduleExecutionGuard;
import com.zlt.aps.lh.mapper.LhScheduleResultMapper;
import com.zlt.aps.lh.mapper.MdmMaterialInfoMapper;
import com.zlt.aps.lh.api.domain.entity.LhScheduleCheckResult;
import com.zlt.aps.lh.service.ILhScheduleCheckService;
import com.zlt.aps.lh.service.ILhScheduleResultService;
import com.zlt.aps.lh.service.ILhScheduleService;
import com.zlt.aps.lh.service.ILhDailyPlanProgressReportService;
import com.zlt.aps.lh.service.IScheduleSummaryReportService;
import com.zlt.aps.lh.util.LhScheduleTimeUtil;
import com.zlt.aps.lh.util.ShiftFieldUtil;
import com.zlt.aps.maindata.mapper.MdmSkuConstructionRefEntityMapper;
import com.zlt.aps.mdm.api.domain.entity.LhMachineInfo;
import com.zlt.aps.mdm.api.domain.entity.MdmMaterialInfo;
import com.zlt.aps.mp.api.domain.entity.LhScheduleResultIssue;
import com.zlt.aps.mp.api.domain.entity.MdmSkuConstructionRef;
import com.zlt.aps.redissonLock.annotation.DistributedLock;
import com.zlt.bill.common.controller.AbstractDocBizController;
import com.zlt.bill.common.service.IDocService;
import com.zlt.common.utils.ImportExcelUtils;
import com.zlt.common.utils.PubUtil;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 硫化排程对外接口控制器。
 *
 * <p>业务定位：</p>
 * <ul>
 *   <li>作为硫化排程接口入口，接收排程执行和排程发布请求；</li>
 *   <li>不承载排程算法，仅做请求日志记录并委托 {@link ILhScheduleService}；</li>
 *   <li>排程执行请求最终进入服务层构建 {@code LhScheduleContext}，再由模板链路执行 S4.1～S4.6；</li>
 *   <li>发布请求只按批次号发布已生成的硫化排程结果。</li>
 * </ul>
 *
 * <p>注意：该类不应加入 SKU 排序、机台选择、换模或班次分配等业务规则。</p>
 *
 * @author APS
 */
@Api(tags = "硫化排程接口")
@Slf4j
@RestController
@RequestMapping("/lhScheduleResult")
public class LhScheduleResultController extends AbstractDocBizController<LhScheduleResult> {

    @Autowired
    private ILhScheduleService lhScheduleService;

    @Autowired
    private LhScheduleResultMapper lhScheduleResultMapper;

    @Autowired
    private IExportLogService iExportLogService;

    @Autowired
    private IImportErrorLogService iImportErrorLogService;

    @Autowired
    private ILhScheduleResultService lhScheduleResultService;

    @Autowired
    private IMesItfService mesItfService;

    @Autowired
    private ScheduleExecutionGuard scheduleExecutionGuard;

    /**
     * 下发内容指纹存储组件：用于识别重复发布，避免生成内容相同的多个版本
     */
    @Autowired
    private LhIssueFingerprintStore lhIssueFingerprintStore;

    @Autowired
    private IScheduleSummaryReportService scheduleSummaryReportService;

    /**
     * 日排产进度报表服务
     */
    @Autowired
    private ILhDailyPlanProgressReportService dailyPlanProgressReportService;

    @Autowired
    private MdmMaterialInfoMapper mdmMaterialInfoMapper;

    @Autowired
    private MdmSkuConstructionRefEntityMapper mdmSkuConstructionRefEntityMapper;

    @Autowired
    private IImportLogService iImportLogService;

    @Autowired
    private LhMouldChangePlanController lhMouldChangePlanController;

    /**
     * 硫化排程结果合理性校验服务
     */
    @Autowired
    private ILhScheduleCheckService lhScheduleCheckService;

    /**
     * 获取排程日期对象列表
     *
     * @param query 排程请求参数
     * @return 排程响应结果
     */
    @PostMapping("/listScheduleShiftDates")
    @ApiOperation("排程日期对象列表")
    public List<LhScheduleShiftDateVO> listScheduleShiftDates(@RequestBody LhScheduleShiftDateQueryDTO query) {
        if (query == null) {
            return new ArrayList<>();
        }
        return lhScheduleService.listScheduleShiftDates(query.getScheduleDate());
    }

    /**
     * 查询指定工厂、排程日期及胎胚编号对应的硫化机编码。
     *
     * @param query 批量查询条件
     * @return 胎胚与硫化机编码映射列表
     * @throws RuntimeException 硫化服务查询失败时抛出
     */
    @PostMapping("/queryEmbryoMachineMappings")
    @ApiOperation("批量查询胎胚硫化机映射")
    @AutoLoginLog
    public List<LhEmbryoMachineMappingVO> queryEmbryoMachineMappings(
            @RequestBody LhEmbryoMachineMappingQueryDTO query) {
        int embryoCount = query == null || query.getEmbryoCodes() == null ? 0 : query.getEmbryoCodes().size();
        String factoryCode = query == null ? null : query.getFactoryCode();
        LocalDate scheduleDate = query == null ? null : query.getScheduleDate();
        log.info("[LH_EMBRYO_MACHINE_MAPPING] phase=REQUEST_RECEIVED, factoryCode={}, scheduleDate={}, embryoCount={}",
                factoryCode, scheduleDate, embryoCount);
        try {
            List<LhEmbryoMachineMappingVO> mappings = this.lhScheduleResultService.queryEmbryoMachineMappings(query);
            log.info("[LH_EMBRYO_MACHINE_MAPPING] phase=RESPONSE_BUILT, factoryCode={}, scheduleDate={}, "
                            + "responseType={}, mappingCount={}",
                    factoryCode, scheduleDate,
                    mappings == null ? "null" : mappings.getClass().getName(),
                    mappings == null ? null : mappings.size());
            return mappings;
        } catch (RuntimeException exception) {
            log.error("[LH_EMBRYO_MACHINE_MAPPING] phase=FAILED, factoryCode={}, scheduleDate={}, embryoCount={}, "
                            + "exceptionType={}",
                    factoryCode, scheduleDate, embryoCount, exception.getClass().getName(), exception);
            throw exception;
        }
    }


    /**
     * 执行自动排程。
     *
     * <p>入口只记录工厂和排程日期，实际业务由 {@link ILhScheduleService#executeSchedule(LhScheduleRequestDTO)}
     * 负责，包括排程锁、参数快照、基础数据初始化、续作、新增排产和结果保存。</p>
     *
     * @param request 排程请求参数
     * @return 排程响应结果
     */
    @PostMapping("/execute")
    @ApiOperation("执行自动排程")
    @DistributedLock(
            key = "'APS:LH:SCHEDULE:LOCK:' + #request.factoryCode + ':' + T(com.zlt.aps.lh.util.LhScheduleTimeUtil).getDateStr(T(com.zlt.aps.lh.util.LhScheduleTimeUtil).clearTime(#request.scheduleDate))",
            waitTime = 0,
            leaseTime = -1,
            failMsg = "ui.data.alert.distributed.lock.fail"
    )
    public LhScheduleResponseDTO executeSchedule(@RequestBody LhScheduleRequestDTO request) {
        log.info("收到排程请求, 工厂: {}, 日期: {}", request.getFactoryCode(), LhScheduleTimeUtil.formatDate(request.getScheduleDate()));
        return lhScheduleService.executeSchedule(request);
    }

    /**
     * 处理分布式锁获取失败的异常，返回前端可识别的 LhScheduleResponseDTO 格式
     */
    @ExceptionHandler(RuntimeException.class)
    public LhScheduleResponseDTO handleDistributedLockException(RuntimeException e) {
        log.warn("分布式锁获取失败: {}", e.getMessage());
        return LhScheduleResponseDTO.fail(e.getMessage());
    }

    /**
     * 发布排程结果到MES
     *
     * @param batchNo 批次号
     * @return 发布响应结果
     */
    @PostMapping("/publishSchedule/{batchNo}")
    @ApiOperation("发布排程结果到MES")
    public LhScheduleResponseDTO publishSchedule(@PathVariable("batchNo") String batchNo) {
        log.info("收到发布请求, 批次号: {}", batchNo);
        return lhScheduleService.publishSchedule(batchNo);
    }


    @ApiOperation("查询列表")
    @PostMapping("/list")
    @Override
    public TableDataInfo list(@RequestBody LhScheduleResult entity) {
        TableDataInfo tableDataInfo = super.list(entity);
        List<LhScheduleResult> list = (List<LhScheduleResult>) tableDataInfo.getRows();
        if (CollectionUtils.isNotEmpty(list)) {
            // 解码备注和原因分析字段的特殊字符
            list.forEach(this::decodeRemarkFields);
            // 构建硫化产量今天夜班Map（key: 工厂编码|物料编码）
            Map<String, Object> todayNightFinishQtyMap = lhScheduleService.buildTodayNightFinishQtyMap(list, entity.getScheduleDate());
            // 为每条排程结果设置今天夜班产量
            for (LhScheduleResult result : list) {
                String key = StringUtils.defaultString(result.getFactoryCode()).trim()
                        + "|" + StringUtils.defaultString(result.getMaterialCode()).trim();
                Object qty = todayNightFinishQtyMap.get(key);
                if (qty instanceof BigDecimal) {
                    result.setTodayNightFinishQty((BigDecimal) qty);
                }
            }
        }
        return tableDataInfo;
    }

    @ApiOperation("获取详细信息")
    @GetMapping(value = "/{billId}")
    @Override
    public LhScheduleResult getInfo(@PathVariable("billId") Long billId) {
        LhScheduleResult result = super.getInfo(billId);
        if (result != null) {
            decodeRemarkFields(result);
        }
        return result;
    }


    /**
     * 批量编辑
     */
    /**
     * 编辑
     */
    @Log(title = "ui.data.column.outDn.modelName", businessType = BusinessType.INSERT_OR_UPDATE)
    @ApiOperation(value = "编辑", hidden = true)
    @PostMapping("/save")
    @Override
    public AjaxResult save(@RequestBody LhScheduleResult entity) {
        try {
            return super.save(entity);
        } catch (Exception e) {
            logger.error(e.getMessage(), e);
            return AjaxResult.error(I18nUtil.getMessage("ui.data.save.error.msg"));
        }
    }

    /**
     * 删除
     */
    @Log(title = "ui.data.column.outDn.modelName", businessType = BusinessType.DELETE)
    @ApiOperation("删除")
    @DeleteMapping("/remove")
    @Override
    public AjaxResult removeByIds(@RequestBody List<Long> ids) {
        return super.removeByIds(ids);
    }


    /**
     * 导入数据
     *
     * @param importContext 导入上下文
     * @param updateSupport 已存在记录是否更新
     * @return 结果
     */
    @Log(title = "ui.data.column.port.modelName", businessType = BusinessType.IMPORT)
    @ApiOperation("导入数据")
    @PostMapping("/importData/{updateSupport}")
    @Override
    public AjaxResult importData(@RequestBody ImportContext importContext, @PathVariable("updateSupport") boolean updateSupport) throws Exception {
        return super.importData(importContext, updateSupport);
    }


    @NotNull
    private static LhChangePlanImportResult getLhChangePlanImportResult(AjaxResult ajaxResult, AjaxResult lhMouldChangePlanAjaxResult, ImportLog importLog) {
        List<ImportErrorLog> importErrorLogs = (List<ImportErrorLog>) ajaxResult.get(AjaxResult.DATA_TAG);
        importErrorLogs = importErrorLogs == null ? new ArrayList<>() : importErrorLogs;
        List<ImportErrorLog> lhMouldChangePlanImportErrorLogs = (List<ImportErrorLog>) lhMouldChangePlanAjaxResult.get(AjaxResult.DATA_TAG);
        lhMouldChangePlanImportErrorLogs = lhMouldChangePlanImportErrorLogs == null ? new ArrayList<>() : lhMouldChangePlanImportErrorLogs;
        importErrorLogs.addAll(lhMouldChangePlanImportErrorLogs);
        String msg = (String) ajaxResult.get(AjaxResult.MSG_TAG);
        String lhMouldChangePlanMsg = (String) lhMouldChangePlanAjaxResult.get(AjaxResult.MSG_TAG);
        String[] lhMouldChangePlanMessage = lhMouldChangePlanAjaxResult.get(AjaxResult.MSG_TAG).toString().split(",");
        switch (lhMouldChangePlanMessage.length) {
            case 2:
                importLog.setSuccessNum(importLog.getSuccessNum() + Long.parseLong(lhMouldChangePlanMessage[1]));
                importLog.setFailNum(importLog.getFailNum());
                lhMouldChangePlanAjaxResult.put("msg", com.ruoyi.common.utils.StringUtils.format(lhMouldChangePlanMessage[0], new Object[]{lhMouldChangePlanMessage[1]}));
                break;
            case 3:
                importLog.setSuccessNum(importLog.getSuccessNum() + Long.parseLong(lhMouldChangePlanMessage[1]));
                importLog.setFailNum(importLog.getFailNum() + Long.parseLong(lhMouldChangePlanMessage[2]));
                lhMouldChangePlanAjaxResult.put("msg", com.ruoyi.common.utils.StringUtils.format(lhMouldChangePlanMessage[0], new Object[]{lhMouldChangePlanMessage[1], lhMouldChangePlanMessage[2]}));
        }
        msg = StringUtils.defaultIfBlank(msg, "");
        String lhMouldChangePlanTitle = I18nUtil.getMessage("ui.data.column.lhMouldChangePlan.import.modelName");
        String lhResultPlanTitle = I18nUtil.getMessage("ui.data.column.lhScheduleResult.exportFileName");
        String message = lhResultPlanTitle + ":" + msg + "<br>" + lhMouldChangePlanTitle + ":" + lhMouldChangePlanMsg;
        LhChangePlanImportResult changePlanResult = new LhChangePlanImportResult(importErrorLogs, message);
        return changePlanResult;
    }

    /**
     * 导入数据
     *
     * @param updateSupport 已存在记录是否更新
     * @return 结果
     */
    @Log(title = "ui.data.column.port.modelName", businessType = BusinessType.IMPORT)
    @ApiOperation("导入数据")
    @PostMapping("/importDataByCust/{updateSupport}")
    public AjaxResult importDataByCust(@PathVariable("updateSupport") boolean updateSupport, @RequestBody LhScheduleImportDTO importDTO) throws Exception {
        Date beginTime = DateUtils.getNowDate();
        ImportContext importContext = importDTO.getImportContext();
        LhScheduleResult result = importDTO.getScheduleResult();
        byte[] fileBytes = importContext.getFileBytes();
        String sheetName = I18nUtil.getMessage("ui.data.column.scheduleResult.exportSheetName");
        ImportLog importLog = ImportExcelUtils.getImportLogAndUploadFile(importContext.getFileBytes(), importContext.getImportFilePath(), importContext.getProcedureCode(), importContext.getFunctionName(), importContext.getOriFileName(), 1);
        importLog = this.iImportLogService.add(importLog);
        ExcelUtil<LhScheduleResultTemplateImportVO> util = new ExcelUtil<>(LhScheduleResultTemplateImportVO.class);
        // 模板第1行为key表头，第6行开始是明细数据，因此表头行数传5，并关闭二级表头。
        List<LhScheduleResultTemplateImportVO> list = util.importExcel(
                sheetName, new ByteArrayInputStream(fileBytes), 0, 5, -1);
        AjaxResult ajaxResult = lhScheduleService.importScheduleTemplate(list, result, updateSupport, importLog.getId());
        // 硫化换模计划导入
        AjaxResult lhMouldChangePlanAjaxResult = lhMouldChangePlanController.importData(importDTO, Boolean.TRUE);

        Date endTime = DateUtils.getNowDate();
        importLog.setRowCount(list.size());
        importLog.setBeginTime(beginTime);
        importLog.setEndTime(endTime);
        importLog.setSpendTime(DateUtils.getDiffTime(endTime, beginTime));
        ImportExcelUtils.updateImportLogAndFormatMsg(importLog, ajaxResult, this.iImportLogService);
        ImportExcelUtils.saveImportErrorLogs(ajaxResult, this.iImportErrorLogService);

        LhChangePlanImportResult changePlanResult = getLhChangePlanImportResult(ajaxResult, lhMouldChangePlanAjaxResult, importLog);

        // 导入完成后触发排程结果合理性校验，校验异常不阻断导入主流程
        this.triggerImportScheduleCheck(result);

        ajaxResult.put(AjaxResult.DATA_TAG, changePlanResult.importErrorLogs);
        ajaxResult.put(AjaxResult.MSG_TAG, changePlanResult.message);
        ajaxResult.put("mouldImportCode", lhMouldChangePlanAjaxResult.get(AjaxResult.CODE_TAG));
        return ajaxResult;
    }

    private static class LhChangePlanImportResult {
        public final List<ImportErrorLog> importErrorLogs;
        public final String message;

        public LhChangePlanImportResult(List<ImportErrorLog> importErrorLogs, String message) {
            this.importErrorLogs = importErrorLogs;
            this.message = message;
        }
    }


    /**
     * 导入完成后触发排程结果合理性校验。
     *
     * <p>校验失败只记录日志，不阻断导入主流程；工厂或排程日期缺失时跳过。</p>
     *
     * @param result 导入请求携带的排程结果上下文（含工厂编号与排程日期）
     */
    private void triggerImportScheduleCheck(LhScheduleResult result) {
        if (result == null || StringUtils.isBlank(result.getFactoryCode()) || result.getScheduleDate() == null) {
            log.warn("[LH_SCHEDULE_CHECK] 导入触发校验跳过：工厂编号或排程日期为空");
            return;
        }
        try {
            this.lhScheduleCheckService.execute(result.getFactoryCode(), result.getScheduleDate(),
                    LhScheduleCheckResult.TRIGGER_TYPE_IMPORT);
        } catch (Exception exception) {
            log.error("[LH_SCHEDULE_CHECK] 导入触发校验失败，factoryCode={}, scheduleDate={}",
                    result.getFactoryCode(), result.getScheduleDate(), exception);
        }
    }

    @ApiOperation(value = "模板下载", notes = "导入模板下载（不含物料描述列，物料描述通过物料编码自动带出）")
    @PostMapping("/downloadTemplate/{fileName}")
    public byte[] downloadTemplate(@RequestBody LhScheduleResult queryVO, @PathVariable("fileName") String fileName,
                                   HttpServletResponse response) throws IOException {
        queryVO = queryVO == null ? new LhScheduleResult() : queryVO;
        return lhScheduleService.downloadImportTemplate(queryVO);
    }


    /**
     * 导出列表
     */
    @Log(title = "ui.data.column.lhScheduleResult.exportLogTitle", businessType = BusinessType.EXPORT)
    @ApiOperation("导出数据")
    @PostMapping("/exportData/{fileName}")
    @Override
    public byte[] exportData(@RequestBody LhScheduleResult queryVO, @PathVariable("fileName") String fileName,
                             HttpServletResponse response) throws IOException {
        Date beginTime = DateUtils.getNowDate();
        List<LhScheduleResult> list = this.listExportData(queryVO);
        byte[] resultBytes = lhScheduleService.exportData(list, queryVO);
        Date endTime = DateUtils.getNowDate();
        ExportLog exportLog = new ExportLog();
        exportLog.setProcedureCode("0");
        exportLog.setExportParams(queryVO.toString());
        String uri = ServletUtils.getRequest().getRequestURI();
        exportLog.setFunctionCode(uri.split("/")[1]);
        exportLog.setFunctionName(fileName);
        exportLog.setFileName(fileName + ".xlsx");
        exportLog.setRowCount(list.size());
        exportLog.setBeginTime(beginTime);
        exportLog.setEndTime(endTime);
        exportLog.setSpendTime(DateUtils.getDiffTime(endTime, beginTime));
        this.iExportLogService.add(exportLog);
        return resultBytes;
    }

    /**
     * 导出前处理班次显示数据：收尾班后续班次字段置空、计划量为0置空
     *
     * @param list 排程结果列表
     */
    private void processExportShiftDisplay(List<LhScheduleResult> list) {
        if (CollectionUtils.isEmpty(list)) {
            return;
        }
        for (LhScheduleResult result : list) {
            int referenceQty = resolveReferenceQty(result);
            if (referenceQty <= 0) {
                clearZeroPlanQty(result);
                continue;
            }
            int totalPlanQty = ShiftFieldUtil.resolveScheduledQty(result);
            if (totalPlanQty < referenceQty) {
                clearZeroPlanQty(result);
                continue;
            }
            int endingShift = resolveEndingShift(result, referenceQty);
            for (int i = 1; i <= 8; i++) {
                if (i > endingShift) {
                    ShiftFieldUtil.setShiftPlanQty(result, i, null, null, null);
                    ShiftFieldUtil.setShiftFinishQty(result, i, null);
                    ShiftFieldUtil.setShiftAnalysis(result, i, null);
                } else {
                    Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, i);
                    if (planQty == null || planQty == 0) {
                        ShiftFieldUtil.setShiftPlanQty(result, i, null,
                                ShiftFieldUtil.getShiftStartTime(result, i),
                                ShiftFieldUtil.getShiftEndTime(result, i));
                        ShiftFieldUtil.setShiftFinishQty(result, i, null);
                        ShiftFieldUtil.setShiftAnalysis(result, i, null);
                    }
                }
            }
        }
    }

    /**
     * 取硫化余量和胎胚库存中的较大值作为收尾判断基准量
     *
     * @param result 排程结果
     * @return 基准量
     */
    private int resolveReferenceQty(LhScheduleResult result) {
        int surplusQty = result.getMouldSurplusQty() != null ? result.getMouldSurplusQty() : 0;
        int embryoStock = result.getEmbryoStock() != null ? result.getEmbryoStock() : 0;
        return Math.max(surplusQty, embryoStock);
    }

    /**
     * 定位收尾班次：逐班扣减基准量，基准量耗尽的班次即为收尾班
     *
     * @param result     排程结果
     * @param surplusQty 基准量（硫化余量与胎胚库存的较大值）
     * @return 收尾班次索引（1~8），无收尾返回8
     */
    private int resolveEndingShift(LhScheduleResult result, int surplusQty) {
        int remaining = surplusQty;
        for (int i = 1; i <= 8; i++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, i);
            remaining -= (planQty != null ? planQty : 0);
            if (remaining <= 0) {
                return i;
            }
        }
        return 8;
    }

    /**
     * 将无排班班次的计划量、完成量、原因分析置空
     *
     * @param result 排程结果
     */
    private void clearZeroPlanQty(LhScheduleResult result) {
        for (int i = 1; i <= 8; i++) {
            Integer planQty = ShiftFieldUtil.getShiftPlanQty(result, i);
            if (planQty == null || planQty == 0) {
                ShiftFieldUtil.setShiftPlanQty(result, i, null,
                        ShiftFieldUtil.getShiftStartTime(result, i),
                        ShiftFieldUtil.getShiftEndTime(result, i));
                ShiftFieldUtil.setShiftFinishQty(result, i, null);
                ShiftFieldUtil.setShiftAnalysis(result, i, null);
            }
        }
    }

    @Override
    protected List<LhScheduleResult> listExportData(LhScheduleResult obj) {
        QueryWrapper<LhScheduleResult> wrapper = new QueryWrapper<>();
        wrapper.eq("IS_DELETE", DeleteFlagEnum.NORMAL.getCode());
        this.builderCondition(wrapper, obj);
        startPage(getOrderBy());
        return lhScheduleResultMapper.selectList(wrapper);
    }

    @Log(title = "ui.data.column.lhParams.modelName")
    @ApiOperation("插单查询可用机台列表")
    @PostMapping("/getScheduleMachineInfo")
    public List<LhMachineInfo> getScheduleMachineInfo(@RequestBody LhOrderInsertParamDTO insertParamDTO) {
        if (Objects.isNull(insertParamDTO)) {
            return Collections.emptyList();
        }
        //        return lhScheduleResultService.getScheduleMachineInfo(insertParamDTO);
        return buildMockScheduleMachineInfoList(insertParamDTO);
    }

    /**
     * 构造插单场景下可用硫化机台的联调测试数据（2 条），后续可替换为真实查询。
     *
     * @param param 插单查询参数（分厂与物料等用于对齐展示字段）
     * @return 模拟机台列表
     */
    private List<LhMachineInfo> buildMockScheduleMachineInfoList(LhOrderInsertParamDTO param) {
        String factoryCode = StringUtils.isNotEmpty(param.getFactoryCode())
                ? param.getFactoryCode()
                : MOCK_SCHEDULE_MACHINE_FACTORY_DEFAULT;

        List<LhMachineInfo> list = new ArrayList<>(2);

        LhMachineInfo first = new LhMachineInfo();
        first.setFactoryCode(factoryCode);
        first.setMachineCode(MOCK_SCHEDULE_MACHINE_CODE_ALL_STEEL);
        first.setMachineName("全钢液压硫化机-A线");
        first.setDimension(new BigDecimal("22.5"));
        first.setDimensionMinimum(new BigDecimal("20.0"));
        first.setDimensionMaximum(new BigDecimal("24.0"));
        first.setCentripetalMechanism(MOCK_SCHEDULE_MACHINE_IS_HAVE_YES);
        first.setClassShift(MOCK_SCHEDULE_MACHINE_CLASS_SHIFT_THREE);
        first.setMaxMoldNum(MOCK_SCHEDULE_MACHINE_MAX_MOLD_NUM);
        first.setQuota(MOCK_SCHEDULE_MACHINE_QUOTA_ALL_STEEL);
        first.setOpenMachineClass(MOCK_SCHEDULE_MACHINE_OPEN_CLASS_MORNING);
        first.setStatus(MOCK_SCHEDULE_MACHINE_STATUS_ENABLED);
        first.setMachineType(MOCK_SCHEDULE_MACHINE_TYPE_ALL_STEEL);
        first.setMachineOrder(10);
        first.setManufacturer("示例制造A");
        first.setHotPlateDiameter("1800");
//        first.setMouldSetCode("通用");
        list.add(first);

        LhMachineInfo second = new LhMachineInfo();
        second.setFactoryCode(factoryCode);
        second.setMachineCode(MOCK_SCHEDULE_MACHINE_CODE_HALF_STEEL);
        second.setMachineName("半钢机械硫化机-B线");
        second.setDimension(new BigDecimal("17.0"));
        second.setDimensionMinimum(new BigDecimal("15.0"));
        second.setDimensionMaximum(new BigDecimal("20.0"));
        second.setCentripetalMechanism(MOCK_SCHEDULE_MACHINE_IS_HAVE_NO);
        second.setClassShift(MOCK_SCHEDULE_MACHINE_CLASS_SHIFT_THREE);
        second.setMaxMoldNum(MOCK_SCHEDULE_MACHINE_MAX_MOLD_NUM);
        second.setQuota(MOCK_SCHEDULE_MACHINE_QUOTA_HALF_STEEL);
        second.setOpenMachineClass(MOCK_SCHEDULE_MACHINE_OPEN_CLASS_MIDDLE);
        second.setStatus(MOCK_SCHEDULE_MACHINE_STATUS_ENABLED);
        second.setMachineType(MOCK_SCHEDULE_MACHINE_TYPE_HALF_STEEL);
        second.setMachineOrder(20);
        second.setManufacturer("示例制造B");
        second.setHotPlateDiameter("1650");
//        second.setMouldSetCode("通用");
        list.add(second);

        return list;
    }

    /**
     * 插单可用机台模拟：请求未带分厂时的默认分厂编码
     */
    private static final String MOCK_SCHEDULE_MACHINE_FACTORY_DEFAULT = "116";

    /**
     * 解码备注字段中的特殊字符转义
     *
     * @param remark 备注内容
     * @return 解码后的备注内容
     */
    private String decodeRemark(String remark) {
        if (remark == null) {
            return null;
        }
        return remark.replace("__PERCENT__", "%")
                .replace("__AMP__", "&")
                .replace("__LT__", "<")
                .replace("__GT__", ">")
                .replace("__QUOT__", "\"")
                .replace("__APOS__", "'");
    }

    /**
     * 解码排程结果中需要转义的字段：备注 + 8个班次原因分析
     *
     * @param result 排程结果
     */
    private void decodeRemarkFields(LhScheduleResult result) {
        result.setRemark(decodeRemark(result.getRemark()));
        for (int i = 1; i <= 8; i++) {
            ShiftFieldUtil.setShiftAnalysis(result, i, decodeRemark(ShiftFieldUtil.getShiftAnalysis(result, i)));
        }
    }

    /**
     * 插单可用机台模拟：字典 sys_enable_disable 启用（1-启用，0-停用）
     */
    private static final String MOCK_SCHEDULE_MACHINE_STATUS_ENABLED = "1";
    /**
     * 插单可用机台模拟：字典 IS_HAVE 有向心机构
     */
    private static final String MOCK_SCHEDULE_MACHINE_IS_HAVE_YES = "1";
    /**
     * 插单可用机台模拟：字典 IS_HAVE 无向心机构
     */
    private static final String MOCK_SCHEDULE_MACHINE_IS_HAVE_NO = "0";
    /**
     * 插单可用机台模拟：字典 CLASS_SHIFT 三班制（示例值，以现场字典为准）
     */
    private static final String MOCK_SCHEDULE_MACHINE_CLASS_SHIFT_THREE = "1";
    /**
     * 插单可用机台模拟：字典 CLASS_NUM 早班（示例值）
     */
    private static final String MOCK_SCHEDULE_MACHINE_OPEN_CLASS_MORNING = "1";
    /**
     * 插单可用机台模拟：字典 CLASS_NUM 中班（示例值）
     */
    private static final String MOCK_SCHEDULE_MACHINE_OPEN_CLASS_MIDDLE = "2";
    /**
     * 插单可用机台模拟：字典 LH_MACHINE_TYPE 全钢（示例值）
     */
    private static final String MOCK_SCHEDULE_MACHINE_TYPE_ALL_STEEL = "1";
    /**
     * 插单可用机台模拟：字典 LH_MACHINE_TYPE 半钢（示例值）
     */
    private static final String MOCK_SCHEDULE_MACHINE_TYPE_HALF_STEEL = "2";
    private static final String MOCK_SCHEDULE_MACHINE_CODE_ALL_STEEL = "LH-VUL-001";
    private static final String MOCK_SCHEDULE_MACHINE_CODE_HALF_STEEL = "LH-VUL-002";
    private static final int MOCK_SCHEDULE_MACHINE_MAX_MOLD_NUM = 2;
    private static final int MOCK_SCHEDULE_MACHINE_QUOTA_ALL_STEEL = 120;
    private static final int MOCK_SCHEDULE_MACHINE_QUOTA_HALF_STEEL = 100;

    @Log(title = "ui.data.column.lhParams.modelName")
    @ApiOperation("插单校验")
    @PostMapping("/validateInsertOrder")
    public AjaxResult validateInsertOrder(@RequestBody LhOrderInsertDTO insertDTO) {
        LhInsertOrderValidateResultDTO result = lhScheduleResultService.validateInsertOrder(insertDTO);
        return AjaxResult.success(result);
    }

    @Log(title = "ui.data.column.lhParams.modelName")
    @ApiOperation("插单")
    @PostMapping("/insertOrder")
    public AjaxResult insertOrder(@RequestBody LhOrderInsertDTO insertDTO) {
        LhInsertOrderValidateResultDTO validateResult = lhScheduleResultService.validateInsertOrder(insertDTO);
        if (!validateResult.isValid()) {
            return AjaxResult.error(String.join(";", validateResult.getErrorMessages()));
        }
        lhScheduleResultService.insertOrder(insertDTO);
        return AjaxResult.success();
    }

    @ApiOperation("获取SKU关联数据（硫化余量/胎胚库存/硫化班产/示方类型）")
    @PostMapping("/getSkuRelatedData")
    public AjaxResult getSkuRelatedData(@RequestBody LhOrderInsertDTO insertDTO) {
        LhInsertOrderValidateResultDTO result = lhScheduleResultService.getSkuRelatedData(insertDTO);
        return AjaxResult.success(result);
    }


    /**
     * 转机台校验
     */
    @Log(title = "ui.data.column.lhParams.modelName")
    @PostMapping("/validateChangeMachine")
    @ApiOperation("硫化排程结果转机台校验")
    public AjaxResult validateChangeMachine(@RequestBody LhTransferDeskDTO dto) {
        return lhScheduleService.changeMachinePreCheck(dto);
    }

    /**
     * 转机台
     *
     * @param dto 请求参数
     * @return 结果
     */
    @PostMapping("/changeMachine")
    @ApiOperation("转机台")
    public AjaxResult changeMachine(@RequestBody LhTransferDeskDTO dto) {
        AjaxResult ajaxResult = lhScheduleService.changeMachinePreCheck(dto);
        if (ajaxResult.get(AjaxResult.CODE_TAG).equals(AjaxResult.Type.ERROR.value())) {
            return ajaxResult;
        }
        //调用转机台业务
        return lhScheduleService.changeMachine(dto);
    }

    /**
     * 转机台校验
     */
    @Log(title = "ui.data.column.lhParams.modelName")
    @PostMapping("/validateAdjustQuantity")
    @ApiOperation("硫化排程结果转机台校验")
    public AjaxResult validateAdjustQuantity(@RequestBody LhScheduleResultUpdateDTO dto) {
        return lhScheduleService.adjustQuantityPreCheck(dto);
    }

    @Log(title = "ui.data.column.lhParams.modelName")
    @PostMapping("/adjustQuantity")
    @ApiOperation("调量")
    public AjaxResult adjustQuantity(@RequestBody LhScheduleResultUpdateDTO dto) {
        AjaxResult ajaxResult = lhScheduleService.adjustQuantityPreCheck(dto);
        if (ajaxResult.get(AjaxResult.CODE_TAG).equals(AjaxResult.Type.ERROR.value())) {
            return ajaxResult;
        }
        //调用调量业务
        return lhScheduleService.adjustQuantity(dto);
    }

    /**
     * 文字示方调整
     *
     * @param dto
     * @return
     */
    @PostMapping("/adjustTextNo")
    @ApiOperation("文字示方调整")
    public AjaxResult adjustTextNo(@RequestBody LhTransferDeskDTO dto) {
        return AjaxResult.success();
    }

    /**
     * 文字示方更新。
     *
     * @param dto 生成入参
     * @return 处理结果
     */
    @PostMapping("/generateTextMouldChangePlan")
    @ApiOperation("文字示方更新")
    public AjaxResult generateTextMouldChangePlan(@RequestBody LhGenerateTextMouldPlanDTO dto) {
        return lhScheduleService.generateTextMouldChangePlan(dto);
    }

    /**
     * 计划更新。
     *
     * @param scheduleResultList 硫化排程结果列表
     * @return 处理结果
     */
    @PostMapping("/increaseMouldStartPlan")
    @ApiOperation("计划更新")
    public AjaxResult increaseMouldStartPlan(@RequestBody LhScheduleResult scheduleResultList) {
        return lhScheduleService.increaseMouldStartPlan(scheduleResultList);
    }

    /**
     * 批量计划更新。
     *
     * @param scheduleResultList 硫化排程结果列表
     * @return 处理结果
     */
    @PostMapping("/batchIncreaseMouldStartPlan")
    @ApiOperation("批量计划更新")
    public AjaxResult batchIncreaseMouldStartPlan(@RequestBody List<LhScheduleResult> scheduleResultList) {
        return lhScheduleService.batchIncreaseMouldStartPlan(scheduleResultList);
    }

    /**
     * 发布排程结果到MES（全量发布，不区分勾选与发布状态）
     * 发布流程：1.查询该排程日期+工厂下全部记录 → 2.调用issueToMes下发MES → 3.根据MES反馈更新发布状态
     * 业务规则：
     * 每条硫化排程结果自带8班数据，覆盖排程日期前2天到排程日期当天：
     * - T-2日（窗口首日）：更新夜早中3班
     * - T-1日（窗口次日）：更新夜早中3班
     * - T日（排程日期）：下发早中2班（夜班尚未排产）
     * 全量发布说明：每次发布都是该排程日期下所有排程数据的完整快照，下发到MES中间表时携带新的
     * DATA_VERSION版本号，同一业务键的历史版本保留仅供追溯，MES按最新版本号消费；
     * 因此勾不勾选数据均不影响发布范围，与勾选的数据无关。
     */
    @Log(title = "ui.data.column.lh.scheduleResult.modelName", businessType = BusinessType.PUBLISH)
    @ApiOperation("发布排程")
    @PostMapping("/publish")
    public AjaxResult publish(@RequestBody LhScheduleResult dto, @RequestParam(value = "ids", required = false) String ids) {
        if (dto.getScheduleDate() == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.errorPublish"));
        }

        // 全量发布：查询该排程日期+工厂下全部排程结果，不区分发布状态（与勾选无关）
        List<LhScheduleResult> filteredList = lhScheduleResultService.selectByDateAndFactory(
                dto.getScheduleDate(), dto.getFactoryCode());

        if (CollectionUtils.isEmpty(filteredList)) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.errorPublish"));
        }

        List<LhScheduleResult> invalidRecords = filteredList.stream()
                .filter(item -> StringUtils.isEmpty(item.getLhMachineCode()) || item.getLhMachineCode().contains(","))
                .collect(Collectors.toList());
        if (!invalidRecords.isEmpty()) {
            log.warn("排产发布校验失败，以下记录的硫化机台编码异常: {}",
                    invalidRecords.stream()
                            .map(item -> String.format("ID=%d, MaterialCode=%s, LhMachineCode=%s",
                                    item.getId(), item.getMaterialCode(), item.getLhMachineCode()))
                            .collect(Collectors.joining("; ")));
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.hasMultipleIds"));
        }

        List<Long> selectedIds = filteredList.stream().map(BaseEntity::getId).collect(Collectors.toList());
        log.info("开始硫化排程发布, scheduleDate={}, factoryCode={}, 待发布记录数={}",
                dto.getScheduleDate(), dto.getFactoryCode(), filteredList.size());

        int maxRetries = 3;
        int retryCount = 0;
        AjaxResult issueResult = null;

        while (retryCount < maxRetries) {
            try {
                String token = scheduleExecutionGuard.acquireIssueLock();
                if (token == null) {
                    log.warn("第{}次尝试获取下发锁失败，等待重试, retryCount={}", retryCount + 1, retryCount);
                    Thread.sleep(1000);
                    retryCount++;
                    continue;
                }

                try {
                    long startTime = System.currentTimeMillis();
                    log.info("第{}次尝试下发硫化排程结果到MES, 全量记录数={}", retryCount + 1, selectedIds.size());
                    issueResult = doIssueLhScheduleResultToMes(dto.getScheduleDate(), selectedIds);
                    long costTime = System.currentTimeMillis() - startTime;

                    if (issueResult != null && Objects.equals(HttpStatus.SUCCESS, issueResult.get(AjaxResult.CODE_TAG))) {
                        log.info("硫化排程发布成功, 耗时={}ms, 记录数={}", costTime, filteredList.size());
                        // 发布成功：该日期下全部记录置为已发布
                        filteredList.forEach(item -> item.setIsRelease(ApsConstant.IS_RELEASE));
                        lhScheduleResultService.batchUpdateReleaseStatus(filteredList);
                        // 透传下发接口的原始提示：内容未变化时为“数据未变化，无需重复下发”，正常下发时为“发布成功！”
                        Object issueMsg = issueResult.get(AjaxResult.MSG_TAG);
                        return AjaxResult.success(issueMsg == null
                                ? I18nUtil.getMessage("ui.data.column.scheduleResult.successPublish")
                                : String.valueOf(issueMsg));
                    } else {
                        log.warn("第{}次硫化排程发布失败, 耗时={}ms, 原因: {}", retryCount + 1, costTime, issueResult);
                        retryCount++;
                    }
                } finally {
                    scheduleExecutionGuard.releaseIssueLock(token);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.error("硫化排程发布被中断", e);
                break;
            } catch (Exception e) {
                log.error("第{}次硫化排程发布异常, retryCount={}", retryCount + 1, e);
                retryCount++;
            }
        }

        log.error("硫化排程发布最终失败，已重试{}次", maxRetries);
        // 发布失败：仅将原本非已发布的记录置为发布失败，已发布记录保持原状态（旧版本数据仍有效）
        List<LhScheduleResult> failedList = filteredList.stream()
                .filter(item -> !ApsConstant.IS_RELEASE.equals(item.getIsRelease()))
                .collect(Collectors.toList());
        if (!failedList.isEmpty()) {
            failedList.forEach(item -> item.setIsRelease(ApsConstant.FAILURE_RELEASE));
            lhScheduleResultService.batchUpdateReleaseStatus(failedList);
        }
        return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.failedPublish"));
    }


    /**
     * 硫化排程结果下发到MES
     * 背景逻辑（排程日期=T+1日，排程窗口T、T+1、T+2）：
     * 1. 每条硫化排程结果自带8班数据，覆盖排程窗口T、T+1、T+2三天
     * 2. 8班对应关系（使用aps-cx-lh-api实体）：
     * - 1-2班：T日的早、中班（窗口首日）
     * - 3-5班：T+1日的夜、早、中班（排程日期当天）
     * - 6-8班：T+2日的夜、早、中班（窗口第三日）
     * 3. 中间表映射：1班=夜班，2班=早班，3班=中班
     * 4. 全量下发该排程日期下全部记录（不区分发布状态），携带新DATA_VERSION版本号以版本化追加方式写入中间表
     *
     * @param scheduleDate 排程日期（T+1日）
     * @return 下发结果
     */
    @ApiOperation(value = "硫化排程结果下发到MES", notes = "将硫化排程结果下发到MES中间表，8班数据对应3天班次")
    @Log(title = "ui.data.column.lhScheduleResult.issueToMesLogTitle", businessType = BusinessType.PUBLISH)
    @PostMapping("/issueToMes")
    public AjaxResult issueLhScheduleResultToMes(@RequestParam(value = "scheduleDate", required = false) Date scheduleDate) {
        if (scheduleDate == null) {
            scheduleDate = java.sql.Date.valueOf(LocalDate.now());
        }
        String token = scheduleExecutionGuard.acquireIssueLock();
        if (token == null) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.issueInProgress"));
        }
        try {
            return doIssueLhScheduleResultToMes(scheduleDate, null);
        } finally {
            scheduleExecutionGuard.releaseIssueLock(token);
        }
    }

    /**
     * 执行硫化排程结果下发到MES（全量下发）
     * selectedIds为该排程日期+工厂下全部记录的ID列表（全量发布，不区分勾选与发布状态）；
     * selectedIds为空时（定时/自动触发场景），按排程日期查询该日期下全部记录
     *
     * @param scheduleDate 排程日期
     * @param selectedIds  全量记录ID列表，为空时按日期查询全部记录
     * @return 下发结果
     */
    private AjaxResult doIssueLhScheduleResultToMes(Date scheduleDate, List<Long> selectedIds) {
        LocalDate scheduleLocalDate = scheduleDate instanceof java.sql.Date
                ? ((java.sql.Date) scheduleDate).toLocalDate()
                : scheduleDate.toInstant().atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        // 排程日期为T+1日，排程窗口为T、T+1、T+2三天
        // day1=窗口首日(T日)=scheduleDate-1，day2=排程日期(T+1日)=scheduleDate，day3=窗口第三日(T+2日)=scheduleDate+1
        LocalDate day1 = scheduleLocalDate.minusDays(1);
        LocalDate day2 = scheduleLocalDate;
        LocalDate day3 = scheduleLocalDate.plusDays(1);

        List<LhScheduleResult> scheduleResultList;
        if (CollectionUtils.isNotEmpty(selectedIds)) {
            scheduleResultList = lhScheduleResultService.getCxLhScheduleResultListByIds(selectedIds);
        } else {
            // 全量下发：查询排程日期下全部记录，不区分发布状态
            scheduleResultList = lhScheduleResultService.getCxLhScheduleResultList(java.sql.Date.valueOf(scheduleLocalDate));
        }

        if (scheduleResultList.isEmpty()) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.noIssueData"));
        }

        List<LhScheduleResultIssue> day1IssueList = new ArrayList<>();
        List<LhScheduleResultIssue> day2IssueList = new ArrayList<>();
        List<LhScheduleResultIssue> day3IssueList = new ArrayList<>();

        for (LhScheduleResult source : scheduleResultList) {
            // day1对应源1、2班(早中)，同时为空则不下发T日
            if (!isLhQtyAllEmpty(source.getClass1PlanQty(), source.getClass2PlanQty())) {
                LhScheduleResultIssue day1Issue = convertToDay1IssueEntity(source, day1);
                if (day1Issue != null) {
                    day1IssueList.add(day1Issue);
                }
            }
            // day2对应源3、4、5班(夜早中)，同时为空则不下发T+1日
            if (!isLhQtyAllEmpty(source.getClass3PlanQty(), source.getClass4PlanQty(), source.getClass5PlanQty())) {
                LhScheduleResultIssue day2Issue = convertToDay2IssueEntity(source, day2);
                if (day2Issue != null) {
                    day2IssueList.add(day2Issue);
                }
            }
            // day3对应源6、7、8班(夜早中)，同时为空则不下发T+2日
            if (!isLhQtyAllEmpty(source.getClass6PlanQty(), source.getClass7PlanQty(), source.getClass8PlanQty())) {
                LhScheduleResultIssue day3Issue = convertToDay3IssueEntity(source, day3);
                if (day3Issue != null) {
                    day3IssueList.add(day3Issue);
                }
            }
        }

        if (day1IssueList.isEmpty() && day2IssueList.isEmpty() && day3IssueList.isEmpty()) {
            return AjaxResult.error(I18nUtil.getMessage("ui.data.column.scheduleResult.noIssueData"));
        }

        List<LhScheduleResultIssue> allIssueList = new ArrayList<>();
        allIssueList.addAll(day1IssueList);
        allIssueList.addAll(day2IssueList);
        allIssueList.addAll(day3IssueList);

        // 下发前补全MES物料编码和示方号（数据准备应在aps-lh模块完成，而非itf层）
        enrichMaterialAndExampleInfo(allIssueList);

        // 内容指纹校验：本次下发内容与上一次成功下发完全一致时跳过下发，
        // 避免重复点击发布等重复触发场景生成内容相同的多个DATA_VERSION版本
        String factoryCode = StringUtils.defaultIfBlank(allIssueList.get(0).getFactoryCode(),
                FactoryConstant.DEFAULT_FACTORY_CODE);
        String fingerprint = lhIssueFingerprintStore.computeFingerprint(allIssueList);
        String lastFingerprint = lhIssueFingerprintStore.getLastFingerprint(factoryCode, scheduleLocalDate);
        if (StringUtils.isNotBlank(lastFingerprint) && lastFingerprint.equals(fingerprint)) {
            log.info("硫化排程结果内容未变化，跳过下发MES，排程日期={}, 工厂={}, 记录数={}",
                    scheduleLocalDate, factoryCode, allIssueList.size());
            return AjaxResult.success(I18nUtil.getMessage("ui.data.column.scheduleResult.dataNotChanged"));
        }

        AjaxResult issueResult = FeignTokenHelper.callWithToken(() -> mesItfService.issueLhScheduleResult(allIssueList));
        // 仅下发成功时记录指纹；下发失败保留上一次指纹，保证重试仍能正常下发
        if (issueResult != null && Objects.equals(HttpStatus.SUCCESS, issueResult.get(AjaxResult.CODE_TAG))) {
            lhIssueFingerprintStore.saveFingerprint(factoryCode, scheduleLocalDate, fingerprint);
        }
        return issueResult;
    }


    /**
     * 判断硫化排程结果某天对应班次的计划量是否全为空(null或0)
     * 用于下发MES前过滤：某天班次组全空则不下发该天数据
     *
     * @param qtys 班次计划量（Integer）
     * @return true=全空，false=至少有一个班次有量
     */
    private boolean isLhQtyAllEmpty(Integer... qtys) {
        for (Integer qty : qtys) {
            if (qty != null && qty > 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 补全MES物料编码和示方号
     * 1. 通过物料编码关联物料信息表(MdmMaterialInfo)获取MES物料编码
     * 2. 通过物料编码关联SKU与示方书关系表(MdmSkuConstructionRef)获取硫化示方书号作为示方号
     * 3个班的示方号都取同一个值
     *
     * @param issueList 硫化排程结果下发列表
     */
    private void enrichMaterialAndExampleInfo(List<LhScheduleResultIssue> issueList) {
        if (CollectionUtils.isEmpty(issueList)) {
            return;
        }

        // 收集所有不重复的物料编码
        List<String> materialCodeList = issueList.stream()
                .map(LhScheduleResultIssue::getMaterialCode)
                .filter(StringUtils::isNotBlank)
                .distinct()
                .collect(Collectors.toList());

        if (CollectionUtils.isEmpty(materialCodeList)) {
            return;
        }

        // 获取分厂编码（同一批次下发的数据分厂编码相同，取第一条即可）
        String factoryCode = issueList.stream()
                .map(LhScheduleResultIssue::getFactoryCode)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(null);

        // 查询物料信息表，构建物料编码 -> MES物料编码的映射
        Map<String, String> materialCodeToMesCodeMap = getMaterialCodeToMesCodeMap(materialCodeList);

        // 查询SKU与示方书关系表，构建"物料编码+示方类型" -> 硫化示方书号的映射
        // 示方号需按示方类型(lhType)过滤：S-正规示方、T-量试示方、X-试验示方
        Map<String, String> materialCodeAndTypeToLhNoMap = getMaterialCodeAndTypeToLhNoMap(materialCodeList, factoryCode);

        // 补全每条记录的MES物料编码和示方号
        for (LhScheduleResultIssue item : issueList) {
            String materialCode = item.getMaterialCode();
            if (StringUtils.isNotBlank(materialCode)) {
                // 设置MES物料编码
                String mesMaterialCode = materialCodeToMesCodeMap.get(materialCode);
                if (StringUtils.isNotBlank(mesMaterialCode)) {
                    item.setMesMaterialCode(mesMaterialCode);
                }

                // 设置3个班的示方号（硫化示方书号），3个班的示方号都取同一个值
                // 根据施工阶段对应的示方类型精确匹配：正规取正规、量试取量试、试制取试制
                // 注意：T-2日无夜班时class1ExampleType为空，需从class2/class3中取第一个非空值
                String exampleType = Stream.of(
                                item.getClass1ExampleType(),
                                item.getClass2ExampleType(),
                                item.getClass3ExampleType())
                        .filter(StringUtils::isNotBlank)
                        .findFirst()
                        .orElse(null);
                if (StringUtils.isNotBlank(exampleType)) {
                    String compositeKey = materialCode + "_" + exampleType;
                    String lhNo = materialCodeAndTypeToLhNoMap.get(compositeKey);
                    if (StringUtils.isNotBlank(lhNo)) {
                        // 仅对有示方类型且有计划量的班次设置示方号
                        if (StringUtils.isNotBlank(item.getClass1ExampleType())) {
                            item.setClass1ExampleNo(lhNo);
                        }
                        if (StringUtils.isNotBlank(item.getClass2ExampleType())) {
                            item.setClass2ExampleNo(lhNo);
                        }
                        if (StringUtils.isNotBlank(item.getClass3ExampleType())) {
                            item.setClass3ExampleNo(lhNo);
                        }
                    } else {
                        log.warn("物料{}未找到示方类型{}对应的硫化示方书号, 请检查SKU与示方书关系表数据", materialCode, exampleType);
                    }
                }
            }
        }
    }

    /**
     * 获取物料编码到MES物料编码的映射
     * 通过物料编码关联物料信息表(MdmMaterialInfo)获取MES物料编码
     *
     * @param materialCodeList 物料编码列表
     * @return 物料编码 -> MES物料编码的映射
     */
    private Map<String, String> getMaterialCodeToMesCodeMap(List<String> materialCodeList) {
        if (CollectionUtils.isEmpty(materialCodeList)) {
            return new HashMap<>();
        }

        LambdaQueryWrapper<MdmMaterialInfo> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.in(MdmMaterialInfo::getMaterialCode, materialCodeList)
                .select(MdmMaterialInfo::getMaterialCode, MdmMaterialInfo::getMesMaterialCode);

        List<MdmMaterialInfo> materialInfoList = mdmMaterialInfoMapper.selectList(queryWrapper);

        if (CollectionUtils.isEmpty(materialInfoList)) {
            return new HashMap<>();
        }

        return materialInfoList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getMesMaterialCode()))
                .collect(Collectors.toMap(
                        MdmMaterialInfo::getMaterialCode,
                        MdmMaterialInfo::getMesMaterialCode,
                        (v1, v2) -> v1
                ));
    }

    /**
     * 获取"物料编码+示方类型"到硫化示方书号的映射
     * 通过物料编码关联SKU与示方书关系表(MdmSkuConstructionRef)获取硫化示方书号
     * 按示方类型(lhType)过滤：S-正规示方、T-量试示方、X-试验示方
     * 过滤条件：分厂编码 + 未删除
     * Map的key格式：物料编码_示方类型（如 "MAT001_S"）
     *
     * @param materialCodeList 物料编码列表
     * @param factoryCode      分厂编码
     * @return "物料编码_示方类型" -> 硫化示方书号的映射
     */
    private Map<String, String> getMaterialCodeAndTypeToLhNoMap(List<String> materialCodeList, String factoryCode) {
        if (CollectionUtils.isEmpty(materialCodeList)) {
            return new HashMap<>();
        }

        LambdaQueryWrapper<MdmSkuConstructionRef> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.in(MdmSkuConstructionRef::getMaterialCode, materialCodeList)
                .eq(StringUtils.isNotBlank(factoryCode), MdmSkuConstructionRef::getFactoryCode, factoryCode)
                .eq(MdmSkuConstructionRef::getIsDelete, 0)
                .isNotNull(MdmSkuConstructionRef::getLhType)
                .select(MdmSkuConstructionRef::getMaterialCode, MdmSkuConstructionRef::getLhNo, MdmSkuConstructionRef::getLhType);

        List<MdmSkuConstructionRef> constructionRefList = mdmSkuConstructionRefEntityMapper.selectList(queryWrapper);

        if (CollectionUtils.isEmpty(constructionRefList)) {
            return new HashMap<>();
        }

        return constructionRefList.stream()
                .filter(item -> StringUtils.isNotBlank(item.getLhNo()) && StringUtils.isNotBlank(item.getLhType()))
                .collect(Collectors.toMap(
                        item -> item.getMaterialCode() + "_" + item.getLhType(),
                        MdmSkuConstructionRef::getLhNo,
                        (v1, v2) -> v1
                ));
    }

    /**
     * 转换为窗口首日（T日，scheduleDate-1）的下发实体
     * 8班数据（2+3+3映射）：1班(早)、2班(中) -> 中间表：2班(早)=1班, 3班(中)=2班
     * 业务规则：窗口首日无夜班，只下发早中2班数据
     * 使用aps-lh-api实体（有8班数据）
     */
    private LhScheduleResultIssue convertToDay1IssueEntity(LhScheduleResult source, LocalDate scheduleDate) {
        if (source == null) {
            return null;
        }

        LhScheduleResultIssue target = new LhScheduleResultIssue();

        // 中间表id由数据库自增生成，不能直接使用APS排程结果表的主键id
        target.setId(null);
        target.setLhBatchNo(source.getBatchNo());
        target.setOrderNo(source.getOrderNo());
        target.setScheduleDate(scheduleDate.atStartOfDay());

        target.setLhMachineCode(source.getLhMachineCode());
        target.setLhMachineName(source.getLhMachineName());
        target.setLeftRightMold(source.getLeftRightMould());

        target.setMaterialCode(source.getMaterialCode());
        target.setMesMaterialCode(null);
        target.setSpecCode(source.getSpecCode());
        target.setSpecDesc(source.getSpecDesc());
        // 窗口首日日计划量 = 1班(早) + 2班(中)
        int day1DailyPlanQty = safeAdd(source.getClass1PlanQty(), source.getClass2PlanQty());
        target.setDailyPlanQty(day1DailyPlanQty);

        // 窗口首日无夜班，中间表1班(夜)不赋值

        // 示方类型：优先取班次维度的硫化示方类型(S/T/X)，无值或非法值时回退按施工阶段编码转换，
        // 施工阶段为空/无施工('00')/非法脏值时不下发示方类型，避免MES收到'00'
        String class2ExampleType = this.resolveExampleType(source.getClass1LhType(), source.getConstructionStage(), source.getMaterialCode());
        String class3ExampleType = this.resolveExampleType(source.getClass2LhType(), source.getConstructionStage(), source.getMaterialCode());

        // 中间表2班 = 早班（对应APS 1班）
        target.setClass2PlanQtySeq(2);
        target.setClass2AnalysisInput(null);
        target.setClass2Analysis(source.getClass1Analysis());
        target.setClass2PlanQty(source.getClass1PlanQty());
        target.setClass2ExampleType(class2ExampleType);
        target.setClass2ExampleNo(null);

        // 中间表3班 = 中班（对应APS 2班）
        target.setClass3PlanQtySeq(3);
        target.setClass3AnalysisInput(null);
        target.setClass3Analysis(source.getClass2Analysis());
        target.setClass3PlanQty(source.getClass2PlanQty());
        target.setClass3ExampleType(class3ExampleType);
        target.setClass3ExampleNo(null);

        target.setLhTime(source.getLhTime());

        target.setDataVersion(null);
        target.setCompanyCode(source.getFactoryCode());
        target.setFactoryCode(source.getFactoryCode());

        // 计划类型：各班次取对应APS班次的IS_END值（0-正常 1-收尾 2-量试 3-试制），下发前转换为MES计划类型（0-正常 1-首检 2-试验 3-收尾 4-量试）
        // 窗口首日无夜班，中间表1班(夜)不赋值
        target.setClass2PlanType(convertPlanTypeToMes(source.getClass1IsEnd()));
        target.setClass3PlanType(convertPlanTypeToMes(source.getClass2IsEnd()));

        return target;
    }

    /**
     * 转换为排程日期当天（T+1日，scheduleDate）的下发实体
     * 8班数据（2+3+3映射）：3班(夜)、4班(早)、5班(中) -> 中间表：1班(夜)=3班, 2班(早)=4班, 3班(中)=5班
     * 业务规则：更新夜早中3班数据（存在则更新，不存在则插入）
     * 使用aps-lh-api实体（有8班数据）
     */
    private LhScheduleResultIssue convertToDay2IssueEntity(LhScheduleResult source, LocalDate scheduleDate) {
        if (source == null) {
            return null;
        }

        LhScheduleResultIssue target = new LhScheduleResultIssue();

        // 中间表id由数据库自增生成，不能直接使用APS排程结果表的主键id
        target.setId(null);
        target.setLhBatchNo(source.getBatchNo());
        target.setOrderNo(source.getOrderNo());
        target.setScheduleDate(scheduleDate.atStartOfDay());

        target.setLhMachineCode(source.getLhMachineCode());
        target.setLhMachineName(source.getLhMachineName());
        target.setLeftRightMold(source.getLeftRightMould());

        target.setMaterialCode(source.getMaterialCode());
        target.setMesMaterialCode(null);
        target.setSpecCode(source.getSpecCode());
        target.setSpecDesc(source.getSpecDesc());
        // 窗口次日日计划量 = 3班(夜) + 4班(早) + 5班(中)
        int day2DailyPlanQty = safeAdd(source.getClass3PlanQty(), source.getClass4PlanQty(), source.getClass5PlanQty());
        target.setDailyPlanQty(day2DailyPlanQty);

        // 示方类型：优先取班次维度的硫化示方类型(S/T/X)，无值或非法值时回退按施工阶段编码转换，
        // 施工阶段为空/无施工('00')/非法脏值时不下发示方类型，避免MES收到'00'
        // 中间表1班 = 夜班（对应APS 3班）
        String class1ExampleType = this.resolveExampleType(source.getClass3LhType(), source.getConstructionStage(), source.getMaterialCode());
        String class2ExampleType = this.resolveExampleType(source.getClass4LhType(), source.getConstructionStage(), source.getMaterialCode());
        String class3ExampleType = this.resolveExampleType(source.getClass5LhType(), source.getConstructionStage(), source.getMaterialCode());

        target.setClass1PlanQtySeq(1);
        target.setClass1AnalysisInput(null);
        target.setClass1Analysis(source.getClass3Analysis());
        target.setClass1PlanQty(source.getClass3PlanQty());
        target.setClass1ExampleType(class1ExampleType);
        target.setClass1ExampleNo(null);

        // 中间表2班 = 早班（对应APS 4班）
        target.setClass2PlanQtySeq(2);
        target.setClass2AnalysisInput(null);
        target.setClass2Analysis(source.getClass4Analysis());
        target.setClass2PlanQty(source.getClass4PlanQty());
        target.setClass2ExampleType(class2ExampleType);
        target.setClass2ExampleNo(null);

        // 中间表3班 = 中班（对应APS 5班）
        target.setClass3PlanQtySeq(3);
        target.setClass3AnalysisInput(null);
        target.setClass3Analysis(source.getClass5Analysis());
        target.setClass3PlanQty(source.getClass5PlanQty());
        target.setClass3ExampleType(class3ExampleType);
        target.setClass3ExampleNo(null);

        target.setLhTime(source.getLhTime());

        target.setDataVersion(null);
        target.setCompanyCode(source.getFactoryCode());
        target.setFactoryCode(source.getFactoryCode());

        // 计划类型：各班次取对应APS班次的IS_END值（0-正常 1-收尾 2-量试 3-试制），下发前转换为MES计划类型（0-正常 1-首检 2-试验 3-收尾 4-量试）
        // 中间表1班(夜)=APS 3班, 2班(早)=APS 4班, 3班(中)=APS 5班
        target.setClass1PlanType(convertPlanTypeToMes(source.getClass3IsEnd()));
        target.setClass2PlanType(convertPlanTypeToMes(source.getClass4IsEnd()));
        target.setClass3PlanType(convertPlanTypeToMes(source.getClass5IsEnd()));

        return target;
    }

    /**
     * 转换为窗口第三日（T+2日，scheduleDate+1）的下发实体
     * 8班数据（2+3+3映射）：6班(夜)、7班(早)、8班(中) -> 中间表：1班(夜)=6班, 2班(早)=7班, 3班(中)=8班
     * 业务规则：更新夜早中3班数据（存在则更新，不存在则插入）
     * 使用aps-lh-api实体（有8班数据）
     */
    private LhScheduleResultIssue convertToDay3IssueEntity(LhScheduleResult source, LocalDate scheduleDate) {
        if (source == null) {
            return null;
        }

        LhScheduleResultIssue target = new LhScheduleResultIssue();

        // 中间表id由数据库自增生成，不能直接使用APS排程结果表的主键id
        target.setId(null);
        target.setLhBatchNo(source.getBatchNo());
        target.setOrderNo(source.getOrderNo());
        target.setScheduleDate(scheduleDate.atStartOfDay());

        target.setLhMachineCode(source.getLhMachineCode());
        target.setLhMachineName(source.getLhMachineName());
        target.setLeftRightMold(source.getLeftRightMould());

        target.setMaterialCode(source.getMaterialCode());
        target.setMesMaterialCode(null);
        target.setSpecCode(source.getSpecCode());
        target.setSpecDesc(source.getSpecDesc());
        // 窗口第三日日计划量 = 6班(夜) + 7班(早) + 8班(中)
        int day3DailyPlanQty = safeAdd(source.getClass6PlanQty(), source.getClass7PlanQty(), source.getClass8PlanQty());
        target.setDailyPlanQty(day3DailyPlanQty);

        // 示方类型：优先取班次维度的硫化示方类型(S/T/X)，无值或非法值时回退按施工阶段编码转换，
        // 施工阶段为空/无施工('00')/非法脏值时不下发示方类型，避免MES收到'00'
        // 中间表1班 = 夜班（对应APS 6班）
        String class1ExampleType = this.resolveExampleType(source.getClass6LhType(), source.getConstructionStage(), source.getMaterialCode());
        String class2ExampleType = this.resolveExampleType(source.getClass7LhType(), source.getConstructionStage(), source.getMaterialCode());
        String class3ExampleType = this.resolveExampleType(source.getClass8LhType(), source.getConstructionStage(), source.getMaterialCode());

        target.setClass1PlanQtySeq(1);
        target.setClass1AnalysisInput(null);
        target.setClass1Analysis(source.getClass6Analysis());
        target.setClass1PlanQty(source.getClass6PlanQty());
        target.setClass1ExampleType(class1ExampleType);
        target.setClass1ExampleNo(null);

        // 中间表2班 = 早班（对应APS 7班）
        target.setClass2PlanQtySeq(2);
        target.setClass2AnalysisInput(null);
        target.setClass2Analysis(source.getClass7Analysis());
        target.setClass2PlanQty(source.getClass7PlanQty());
        target.setClass2ExampleType(class2ExampleType);
        target.setClass2ExampleNo(null);

        // 中间表3班 = 中班（对应APS 8班）
        target.setClass3PlanQtySeq(3);
        target.setClass3AnalysisInput(null);
        target.setClass3Analysis(source.getClass8Analysis());
        target.setClass3PlanQty(source.getClass8PlanQty());
        target.setClass3ExampleType(class3ExampleType);
        target.setClass3ExampleNo(null);

        target.setLhTime(source.getLhTime());

        target.setDataVersion(null);
        target.setCompanyCode(FactoryConstant.DEFAULT_COMPANY_CODE);
        target.setFactoryCode(source.getFactoryCode());

        // 计划类型：各班次取对应APS班次的IS_END值（0-正常 1-收尾 2-量试 3-试制），下发前转换为MES计划类型（0-正常 1-首检 2-试验 3-收尾 4-量试）
        // 中间表1班(夜)=APS 6班, 2班(早)=APS 7班, 3班(中)=APS 8班
        target.setClass1PlanType(convertPlanTypeToMes(source.getClass6IsEnd()));
        target.setClass2PlanType(convertPlanTypeToMes(source.getClass7IsEnd()));
        target.setClass3PlanType(convertPlanTypeToMes(source.getClass8IsEnd()));

        return target;
    }

    /**
     * 解析下发MES的班次示方类型
     * 1. 优先取班次维度的硫化示方类型（classXLhType，值域S-正规/T-量试/X-试制），该值即MES字典值，可直接下发
     * 2. 班次示方类型为空或非法值时，回退按施工阶段编码转换：01(试制)→X、02(量试)→T、03(正式)→S
     * 3. 施工阶段为空、无施工('00')或非法脏值（如历史导入数据写入的'T'、'收尾'）时返回null，
     *    避免兜底逻辑将NO_CONSTRUCTION的标记'00'下发MES（修复CLASSx_EXAMPLE_TYPE传'00'的问题）
     *
     * @param classLhType       班次维度的硫化示方类型（S/T/X）
     * @param constructionStage 排程结果施工阶段编码（00/01/02/03，历史数据可能存在脏值）
     * @param materialCode      物料编码，仅用于异常日志定位
     * @return MES示方类型（S/T/X），无法解析时返回null
     */
    private String resolveExampleType(String classLhType, String constructionStage, String materialCode) {
        // 优先使用班次维度的硫化示方类型，非法值（如导入脏数据）告警后回退施工阶段转换
        if (StringUtils.isNotBlank(classLhType)) {
            if (ConstructionStageEnum.isValidMarkFlag(classLhType)) {
                return classLhType.toUpperCase();
            }
            log.warn("物料{}班次示方类型为非法值[{}]，回退按施工阶段转换，请检查排程数据", materialCode, classLhType);
        }
        // 施工阶段为空或非法值时getInstance会兜底返回NO_CONSTRUCTION，其标记为'00'，禁止下发
        ConstructionStageEnum stageEnum = ConstructionStageEnum.getInstance(constructionStage);
        if (ConstructionStageEnum.NO_CONSTRUCTION == stageEnum) {
            // 施工阶段为非空的非法脏值时告警，便于排查数据问题；空值/'00'属正常场景不打日志
            if (StringUtils.isNotBlank(constructionStage)
                    && !ConstructionStageEnum.NO_CONSTRUCTION.getStage().equals(constructionStage)) {
                log.warn("物料{}施工阶段为非法值[{}]，示方类型不下发，请检查排程数据", materialCode, constructionStage);
            }
            return null;
        }
        return stageEnum.getMarkFlag();
    }

    /**
     * 将APS班次计划类型（IS_END值域：0-正常 1-收尾 2-量试 3-试制）转换为MES计划类型（值域：0-正常 1-首检 2-试验 3-收尾 4-量试）
     * 转换规则：APS 0(正常)→MES 0(正常)、APS 1(收尾)→MES 3(收尾)、APS 2(量试)→MES 4(量试)、APS 3(试制)→MES 2(试验)
     * MES的首检(1)APS暂无对应来源，不下发；空值或未知值返回null
     *
     * @param apsIsEnd APS班次IS_END值（0-正常 1-收尾 2-量试 3-试制）
     * @return MES计划类型值（0-正常 1-首检 2-试验 3-收尾 4-量试），无对应转换时返回null
     */
    private String convertPlanTypeToMes(String apsIsEnd) {
        if (StringUtils.isBlank(apsIsEnd)) {
            return null;
        }
        switch (apsIsEnd) {
            case "0":
                // APS正常 → MES正常
                return "0";
            case "1":
                // APS收尾 → MES收尾
                return "3";
            case "2":
                // APS量试 → MES量试
                return "4";
            case "3":
                // APS试制 → MES试验
                return "2";
            default:
                // 未知值不下发，避免MES侧按错误计划类型消费
                return null;
        }
    }

    /**
     * 安全累加多个可能为null的Integer值
     *
     * @param values 待累加的Integer值列表
     * @return 累加结果，全为null时返回0
     */
    private int safeAdd(Integer... values) {
        int sum = 0;
        for (Integer v : values) {
            if (v != null) {
                sum += v;
            }
        }
        return sum;
    }


    /**
     * 查询条件拼接
     *
     * @param queryWrapper
     * @param queryVO
     */
    @Override
    protected void builderCondition(QueryWrapper<LhScheduleResult> queryWrapper, LhScheduleResult queryVO) {
        queryWrapper.eq(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("factoryCode")), "FACTORY_CODE", queryVO.getFieldValueByFieldName("factoryCode"));
        queryWrapper.eq(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("scheduleDate")), "SCHEDULE_DATE", queryVO.getFieldValueByFieldName("scheduleDate"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("lhMachineCode")), "LH_MACHINE_CODE", queryVO.getFieldValueByFieldName("lhMachineCode"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("materialCode")), "MATERIAL_CODE", queryVO.getFieldValueByFieldName("materialCode"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("materialDesc")), "MATERIAL_DESC", queryVO.getFieldValueByFieldName("materialDesc"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("mainMaterialDesc")), "MAIN_MATERIAL_DESC", queryVO.getFieldValueByFieldName("mainMaterialDesc"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("specCode")), "SPEC_CODE", queryVO.getFieldValueByFieldName("specCode"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("specDesc")), "SPEC_DESC", queryVO.getFieldValueByFieldName("specDesc"));
        queryWrapper.like(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("embryoCode")), "EMBRYO_CODE", queryVO.getFieldValueByFieldName("embryoCode"));
        queryWrapper.eq(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("isRelease")), "IS_RELEASE", queryVO.getFieldValueByFieldName("isRelease"));
        queryWrapper.eq(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("batchNo")), "BATCH_NO", queryVO.getFieldValueByFieldName("batchNo"));
        queryWrapper.eq(PubUtil.isNotEmpty(queryVO.getFieldValueByFieldName("orderNo")), "ORDER_NO", queryVO.getFieldValueByFieldName("orderNo"));
    }

    @Override
    protected IDocService getDocService() {
        return lhScheduleService;
    }


    @Override
    protected String getTypeCode() {
        return "LH_SCHEDULE_RESULT";
    }

    @Override
    protected String getOrderBy() {
        return "schedule_date desc, UPPER(lh_machine_code) asc";
    }

    /**
     * 排产小结报表导出
     *
     * @param queryVO  查询条件，包含排程日期和分厂编码
     * @param fileName 导出文件名
     * @return Excel文件字节数组
     */
    @Log(title = "ui.data.column.lhScheduleResult.exportSummaryLogTitle", businessType = BusinessType.EXPORT)
    @ApiOperation("排产小结报表导出")
    @PostMapping("/exportScheduleSummaryReport/{fileName}")
    public byte[] exportScheduleSummaryReport(@RequestBody ScheduleSummaryReportVO queryVO,
                                              @PathVariable("fileName") String fileName) {
        return scheduleSummaryReportService.exportScheduleSummaryReport(queryVO);
    }

    /**
     * 构建排产小结导出数据（tableMap + dataList），
     * 供成型日计划导出通过 Feign 远程调用，将排产小结作为子 sheet 嵌入 CxExport.xlsx。
     *
     * <p>排产小结已从硫化日计划导出迁移至成型日计划导出，本端点为迁移后成型侧的数据来源。</p>
     *
     * @param queryVO 查询条件，含 scheduleDate(yyyy-MM-dd)、factoryCode
     * @return Map，含 tableMap（模板占位符映射）、dataList（列表数据）
     */
    @ApiOperation("构建排产小结导出数据")
    @PostMapping("/buildScheduleSummaryExportData")
    public Map<String, Object> buildScheduleSummaryExportData(@RequestBody ScheduleSummaryReportVO queryVO) {
        if (queryVO == null || StringUtils.isBlank(queryVO.getScheduleDate())) {
            throw new ServiceException("排程日期不能为空");
        }
        // 远程接口用 String 传日期，内部服务用 Date，在此转换
        Date scheduleDate = cn.hutool.core.date.DateUtil.parse(queryVO.getScheduleDate(), "yyyy-MM-dd");
        String factoryCode = StringUtils.defaultString(queryVO.getFactoryCode(), FactoryConstant.DEFAULT_FACTORY_CODE);
        return scheduleSummaryReportService.buildScheduleSummaryExportData(scheduleDate, factoryCode);
    }

    /**
     * 日排产进度报表导出
     *
     * @param queryDTO 查询条件，包含排程日期和分厂编码
     * @param fileName 导出文件名
     * @return Excel文件字节数组
     */
    @Log(title = "ui.data.column.lhScheduleResult.exportDailyPlanProgressReportLogTitle",
            businessType = BusinessType.EXPORT)
    @ApiOperation("日排产进度报表导出")
    @PostMapping("/exportDailyPlanProgressReport/{fileName}")
    public byte[] exportDailyPlanProgressReport(@RequestBody LhDailyPlanProgressReportDTO queryDTO,
                                                @PathVariable("fileName") String fileName) {
        return dailyPlanProgressReportService.exportDailyPlanProgressReport(queryDTO);
    }

}
