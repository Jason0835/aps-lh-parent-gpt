package com.zlt.aps.common.engine.schedule.engine;

import cn.hutool.core.util.StrUtil;

import java.util.*;

/**
 * 压出工序（胎面/胎侧）基部胶编码解析与归一化公共工具。
 *
 * <p>仅负责基部胶编码集合解析、交集计数、对称差计数与归一化键生成，不承载供料阈值与紧急度判定。</p>
 */
public final class ExtrusionBaseGlueCodeUtils {

    private ExtrusionBaseGlueCodeUtils() {
    }

    /**
     * 将逗号分隔的基部胶编码字符串解析为去重集合（保持首次出现顺序）。
     *
     * @param rawCodes 原始基部胶编码字符串
     * @return 去空、去首尾空白并去重后的编码集合；空或全空白时返回空集合
     */
    public static Set<String> parseCodeSet(String rawCodes) {
        if (StrUtil.isBlank(rawCodes)) {
            return Collections.emptySet();
        }
        Set<String> codes = new LinkedHashSet<>();
        for (String token : rawCodes.split(",")) {
            if (StrUtil.isNotBlank(token)) {
                codes.add(token.trim());
            }
        }
        return codes;
    }

    /**
     * 计算两个基部胶编码集合的交集元素个数。
     *
     * @param first  第一个编码集合
     * @param second 第二个编码集合
     * @return 交集元素个数；任一为空时返回 0
     */
    public static int calculateIntersectionCount(Set<String> first, Set<String> second) {
        if (first == null || second == null || first.isEmpty() || second.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String item : first) {
            if (second.contains(item)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 计算两个基部胶编码集合的对称差元素个数（仅存在于其一的元素总数）。
     *
     * @param first  第一个编码集合
     * @param second 第二个编码集合
     * @return 对称差元素个数；空或 null 按空集处理
     */
    public static int calculateSymmetricDiffCount(Set<String> first, Set<String> second) {
        int firstSize = first == null ? 0 : first.size();
        int secondSize = second == null ? 0 : second.size();
        if (firstSize == 0) {
            return secondSize;
        }
        if (secondSize == 0) {
            return firstSize;
        }
        int intersection = calculateIntersectionCount(first, second);
        return firstSize + secondSize - 2 * intersection;
    }

    /**
     * 将基部胶编码归一化为按字典序排序并以逗号拼接的标准键。
     *
     * <p>空、全空白或解析后为空集合时返回 {@code null}（不返回空串），
     * 以保持排序比较器与快照 {@code nullsLast} 契约。</p>
     *
     * @param rawBaseGlue 原始基部胶编码字符串
     * @return 归一化后的基部胶键；无有效编码时返回 {@code null}
     */
    public static String normalizeBaseGlueKey(String rawBaseGlue) {
        Set<String> codeSet = parseCodeSet(rawBaseGlue);
        if (codeSet.isEmpty()) {
            return null;
        }
        List<String> sortedCodes = new ArrayList<>(codeSet);
        Collections.sort(sortedCodes);
        return String.join(",", sortedCodes);
    }
}
