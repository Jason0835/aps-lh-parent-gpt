package com.zlt.aps.common.engine.domain;

import java.util.Map;

/**
 * 物料代号名称对照关系（编码↔名称双向映射）。
 * <p>
 * 数据源为物料代号名称对照表 T_MDM_MATERIAL_CODE_NAME，按「工厂 + 物料类型」加载一次后缓存于本对象，
 * 供导入补全、保存补全等场景按编码查名称、按名称查编码，避免在逐行循环中反复查询数据库。
 * 对照关系以外的值统一返回 {@code null}，由调用方决定是否保留原值或报错。
 * </p>
 */
public class MaterialCodeNamePair {

    /**
     * 物料代号 -> 物料名称
     */
    private final Map<String, String> nameByCode;

    /**
     * 物料名称 -> 物料代号
     */
    private final Map<String, String> codeByName;

    /**
     * 构造对照关系
     *
     * @param nameByCode 物料代号 -> 物料名称
     * @param codeByName 物料名称 -> 物料代号
     */
    public MaterialCodeNamePair(Map<String, String> nameByCode, Map<String, String> codeByName) {
        this.nameByCode = nameByCode;
        this.codeByName = codeByName;
    }

    /**
     * 按物料代号取物料名称
     *
     * @param materialCode 物料代号
     * @return 对应物料名称，对照表中不存在时返回 null
     */
    public String nameOf(String materialCode) {
        if (materialCode == null || nameByCode == null) {
            return null;
        }
        return nameByCode.get(materialCode);
    }

    /**
     * 按物料名称取物料代号
     *
     * @param materialName 物料名称
     * @return 对应物料代号，对照表中不存在时返回 null
     */
    public String codeOf(String materialName) {
        if (materialName == null || codeByName == null) {
            return null;
        }
        return codeByName.get(materialName);
    }

    /**
     * 对照关系是否为空（对照表无数据时视为空，调用方应先判断再逐行补全，避免把原值误清空）
     *
     * @return 双向映射都为空时返回 true
     */
    public boolean isEmpty() {
        boolean nameEmpty = nameByCode == null || nameByCode.isEmpty();
        boolean codeEmpty = codeByName == null || codeByName.isEmpty();
        return nameEmpty && codeEmpty;
    }
}
