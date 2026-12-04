package com.jujin.agent.market.client;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 巨潮公告类型码 → 官方分类名。
 *
 * <p>`hisAnnouncement/query` 的 `announcementTypeName` 常为空，但 `announcementType`
 * 会返回一组 `||` 分隔的层级码（如 `01010503||010112||010115||010301`）。本类把其中
 * **可判定的业务码**映射到巨潮公告分类（年报/权益分派/风险提示等），比标题关键词可靠。
 *
 * <p>码表来自巨潮公告页的分类过滤器逐类抽样（2026-11 实测）：一组公告会同时带
 * 通用格式码（01010503/010112/010115）和业务码，只有业务码能区分分类；同一公告带多个
 * 业务码时按 {@link #PRIORITY} 取更具体/风险更高的类别。
 */
public final class CninfoType {

    /** 未知/无业务码时返回空串，由调用方退回标题关键词。 */
    public static final String UNKNOWN = "";

    private static final Map<String, String> CODE = new HashMap<>();

    /** 多码冲突时的取类优先级：越靠前越具体/越重要。 */
    private static final List<String> PRIORITY = List.of(
        "年报", "半年报", "一季报", "三季报", "业绩预告", "权益分派",
        "退市整理期", "特别处理和退市", "澄清致歉", "风险提示",
        "补充更正", "监事会", "股东会", "公司治理", "日常经营", "中介报告",
        "股权变动", "股权激励", "董事会", "首发", "配股", "增发",
        "可转债", "公司债", "其他融资", "解禁"
    );

    static {
        put("年报", "010301");
        put("半年报", "010303");
        put("一季报", "010305");
        put("三季报", "010307");
        put("业绩预告", "012111");
        put("权益分派", "011301");
        put("退市整理期", "01011101", "012509");
        put("特别处理和退市", "012501", "012507", "012107");
        put("澄清致歉", "012101", "012102");
        put("风险提示", "011305", "012103", "012109");
        put("补充更正", "012703");
        put("监事会", "01010505", "01239910");
        put("股东会", "011903", "011906", "01010901");
        put("公司治理", "013101", "013103", "013105", "01011107");
        put("日常经营", "01011199", "012305", "012309", "012311", "011705");
        put("中介报告", "012913", "012903");
        put("股权变动", "011507", "011513");
        put("股权激励", "012325");
        put("董事会", "01239901", "012399");
        put("首发", "010203", "010205", "010207", "010211", "01021101",
            "01021110", "01021120", "010215", "010299");
        put("配股", "0105", "010505", "010507", "010509", "010511");
        put("增发", "010701", "010705", "010799");
        put("可转债", "010901", "010905", "010915", "010999");
        put("公司债", "013904", "013905", "013999");
        put("其他融资", "011103");
        put("解禁", "011303");
    }

    private CninfoType() {}

    private static void put(String category, String... codes) {
        for (String c : codes) CODE.put(c, category);
    }

    /** 从公告的 announcementType 码串判定官方分类；无法判定返回空串。 */
    public static String categoryOf(String typeCodes) {
        if (typeCodes == null || typeCodes.isBlank()) return UNKNOWN;
        String best = UNKNOWN;
        int bestRank = Integer.MAX_VALUE;
        for (String code : typeCodes.split("\\|\\|")) {
            String cat = CODE.get(code.strip());
            if (cat == null) continue;
            int rank = PRIORITY.indexOf(cat);
            if (rank >= 0 && rank < bestRank) {
                bestRank = rank;
                best = cat;
            }
        }
        return best;
    }
}
