package com.zlt.aps.lh.component;

import com.zlt.aps.lh.api.domain.dto.SkuScheduleDTO;
import com.zlt.aps.lh.context.LhScheduleContext;
import com.zlt.aps.lh.context.StructureDedicatedMachineContext;
import com.zlt.aps.lh.util.LhSingleControlMachineUtil;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 按批次配置和已有转产结构快照计算成型机到硫化机的物流优先级。
 *
 * @author APS
 * @date 2026/11/22
 */
@Slf4j
public final class LightweightLogisticsMatchService {
    /**
     * 机台编码前缀支持字母、数字、下划线和连字符。
     */
    private static final Pattern MACHINE_PREFIX = Pattern.compile("[A-Z0-9_-]+");

    /**
     * 按配置顺序保存的成型机前缀。
     */
    private final List<String> formingPrefixes;

    /**
     * 按优先级排列的硫化机前缀。
     */
    private final List<String> curingPrefixes;

    /**
     * 以年月版本隔离的结构快照为键；空列表表示该结构已确认无命中。
     */
    private final Map<StructureDedicatedMachineContext, List<Match>> matchesByStructure = new ConcurrentHashMap<>();

    /**
     * 保存一次解析得到的前缀，供本批各次试排共享。
     *
     * @param formingPrefixes 成型机前缀
     * @param curingPrefixes 按优先顺序去重后的硫化机前缀
     */
    private LightweightLogisticsMatchService(List<String> formingPrefixes, List<String> curingPrefixes) {
        this.formingPrefixes = formingPrefixes;
        this.curingPrefixes = curingPrefixes;
    }

    /**
     * 解析一条物流配置，空配置或任一侧格式错误时停用本批软优先级。
     *
     * @param value 已区分缺行默认值与显式空值的工厂参数
     * @return 本批次匹配服务
     */
    public static LightweightLogisticsMatchService parse(String value) {
        if (StringUtils.isNotBlank(value)) {
            String[] sides = value.replace('，', ',').split("~", -1);
            if (sides.length == 2) {
                List<String> forming = parsePrefixes(sides[0]);
                List<String> curing = parsePrefixes(sides[1]);
                if (!forming.isEmpty() && !curing.isEmpty()) {
                    return new LightweightLogisticsMatchService(forming, curing);
                }
            }
            log.warn("轻量化物流配置格式无效，本批按原优先级排产, value={}", value);
        }
        return new LightweightLogisticsMatchService(Collections.emptyList(), Collections.emptyList());
    }

    /**
     * 清理机台前缀并按首次出现的顺序去重。
     *
     * @param side 分隔符一侧的前缀列表
     * @return 有序前缀，存在非法或空前缀时返回空集合
     */
    private static List<String> parsePrefixes(String side) {
        Set<String> prefixes = new LinkedHashSet<>();
        for (String token : side.split(",", -1)) {
            String prefix = StringUtils.strip(token).toUpperCase(Locale.ROOT);
            if (!MACHINE_PREFIX.matcher(prefix).matches()) {
                return Collections.emptyList();
            }
            prefixes.add(prefix);
        }
        return new ArrayList<>(prefixes);
    }

    /**
     * 获取物理硫化机命中的首个配置前缀名次，整机和同机两侧共用名次。
     *
     * @param context 本批排程上下文
     * @param machineCode 运行态硫化机编码
     * @return 从一开始的名次，未命中返回整数最大值
     */
    public static int machineRank(LhScheduleContext context, String machineCode) {
        if (context == null || context.getScheduleConfig() == null) {
            return Integer.MAX_VALUE;
        }
        List<String> prefixes = context.getScheduleConfig().getLightweightLogistics().curingPrefixes;
        String physicalCode = LhSingleControlMachineUtil.resolvePhysicalMachineCode(machineCode);
        for (int index = 0; index < prefixes.size(); index++) {
            if (StringUtils.startsWith(physicalCode, prefixes.get(index))) {
                return index + 1;
            }
        }
        return Integer.MAX_VALUE;
    }

    /**
     * 判断当前阶段真实候选所属结构是否命中任一成型机前缀。
     *
     * @param context 本批排程上下文
     * @param sku 当前候选物料
     * @return 该结构存在物流优先的成型机时返回真
     */
    public static boolean matchesStructure(LhScheduleContext context, SkuScheduleDTO sku) {
        return !structureMatches(context, sku).isEmpty();
    }

    /**
     * 读取机台和候选物料共同命中的物流依据，用于合法提案的排序和日志。
     *
     * @param context 本批排程上下文
     * @param machineCode 运行态硫化机编码
     * @param sku 当前候选物料
     * @return 含配置名次的命中依据，任一侧未命中时返回空
     */
    public static Match match(LhScheduleContext context, String machineCode, SkuScheduleDTO sku) {
        int rank = machineRank(context, machineCode);
        if (rank == Integer.MAX_VALUE) {
            return null;
        }
        List<Match> matches = structureMatches(context, sku);
        return matches.isEmpty() ? null : matches.get(rank - 1);
    }

    /**
     * 读取当前物料所属年月和版本的结构快照，只对实际存在的结构计算一次匹配。
     *
     * @param context 本批排程上下文
     * @param sku 当前候选物料
     * @return 按硫化机名次排列的命中依据，未命中时返回空集合
     */
    private static List<Match> structureMatches(LhScheduleContext context, SkuScheduleDTO sku) {
        if (context == null || context.getScheduleConfig() == null) {
            return Collections.emptyList();
        }
        LightweightLogisticsMatchService logistics = context.getScheduleConfig().getLightweightLogistics();
        if (logistics.formingPrefixes.isEmpty()) {
            return Collections.emptyList();
        }
        StructureDedicatedMachineContext structure = LhMachineSupplyStructureRule.findStructureSnapshot(context, sku);
        return structure == null ? Collections.emptyList()
                : logistics.matchesByStructure.computeIfAbsent(structure, logistics::buildMatches);
    }

    /**
     * 从该结构的全部成型机中选取稳定的日志证据，并为各硫化机前缀生成可复用的命中结果。
     *
     * @param structure 转产表生成的只读结构快照
     * @return 按硫化机名次排列的命中依据
     */
    private List<Match> buildMatches(StructureDedicatedMachineContext structure) {
        for (String formingPrefix : this.formingPrefixes) {
            String formingMachine = structure.getFormingMachines().stream()
                    .filter(code -> StringUtils.startsWith(code, formingPrefix))
                    .min(String::compareTo).orElse(null);
            if (formingMachine != null) {
                List<Match> matches = new ArrayList<>(this.curingPrefixes.size());
                for (String curingPrefix : this.curingPrefixes) {
                    matches.add(new Match(structure.getStructure(), formingMachine,
                            formingPrefix, curingPrefix, matches.size() + 1));
                }
                return matches;
            }
        }
        return Collections.emptyList();
    }

    /**
     * 一次结构和硫化机前缀共同命中的排序与审计依据。
     *
     * @author APS
     * @date 2026/11/22
     */
    public static final class Match {
        /**
         * 当前月计划版本中的结构名称。
         */
        private final String structure;
        /**
         * 结构关联的实际成型机编码。
         */
        private final String formingMachine;
        /**
         * 命中的成型机前缀。
         */
        private final String formingPrefix;
        /**
         * 命中的硫化机前缀。
         */
        private final String curingPrefix;
        /**
         * 硫化机前缀在配置中的一基名次。
         */
        @Getter
        private final int rank;

        /**
         * 冻结一条可复用的物流匹配依据。
         *
         * @param structure 结构名称
         * @param formingMachine 关联的实际成型机
         * @param formingPrefix 成型机前缀
         * @param curingPrefix 硫化机前缀
         * @param rank 配置名次
         */
        private Match(String structure, String formingMachine, String formingPrefix, String curingPrefix, int rank) {
            this.structure = structure;
            this.formingMachine = formingMachine;
            this.formingPrefix = formingPrefix;
            this.curingPrefix = curingPrefix;
            this.rank = rank;
        }

        /**
         * 给出正式提交日志使用的物流匹配明细。
         *
         * @return 命中结构、成型机、两侧前缀及名次
         */
        @Override
        public String toString() {
            return "结构=" + this.structure + ",成型机=" + this.formingMachine + ",成型机前缀=" + this.formingPrefix
                    + ",硫化机前缀=" + this.curingPrefix + ",优先级=" + this.rank;
        }
    }
}
