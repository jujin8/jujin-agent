package com.jujin.agent.quant.contract;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

/**
 * {@link StockScore} 的 JSON 解析 — 批量评分、回测缓存、荐股共用同一份兼容逻辑。
 *
 * <p>三处曾各写一份 {@code parseScoreLine/parseScoreJson}，字段映射与旧格式兜底
 * 逐渐漂移；其中一处曾把 bearStrike/roadmapStage 传错位置。这里保留唯一实现：
 * <ul>
 *   <li>{@code roadmapStage} 缺失才回退 10；0 是真实“出货期”信号，不能被吞；</li>
 *   <li>旧文件没有 value/momentum/garp 分时，用旧 compositeScore 或 50 补齐；</li>
 *   <li>旧 growthScore 并入 garpScore；</li>
 *   <li>旧文件没有 aigu 四字段时按 0（无基座，形态门控不通过）。</li>
 * </ul>
 */
public final class StockScoreJson {

    private StockScoreJson() {}

    /** 解析一行评分 JSON；格式错误返回 null（调用方过滤空行/坏行）。 */
    public static StockScore parse(String json) {
        try {
            return parse(JsonUtils.parseObject(json));
        } catch (Exception e) {
            return null;
        }
    }

    /** 从已解析对象构造评分；null 返回 null。 */
    public static StockScore parse(JsonObject obj) {
        if (obj == null) return null;
        String code = nvl(obj.getString("code"), "");
        String name = nvl(obj.getString("name"), "");
        String industry = nvl(obj.getString("industry"), "");
        double tech = ndv(obj.getDouble("techScore"));
        double fundamental = ndv(obj.getDouble("fundamentalScore"));
        double sentiment = ndv(obj.getDouble("sentimentScore"));
        double flow = ndv(obj.getDouble("flowScore"));

        // 旧格式没有风格分时，从旧 compositeScore 推算；growthScore 合并进 garp。
        double value = ndv(obj.getDouble("valueScore"));
        double momentum = ndv(obj.getDouble("momentumScore"));
        double garp = ndv(obj.getDouble("garpScore"));
        if (value == 0 && momentum == 0 && garp == 0) {
            double old = ndv(obj.getDouble("compositeScore"));
            value = momentum = garp = old > 0 ? old : 50;
        }
        if (garp == 0) garp = ndv(obj.getDouble("growthScore"));

        double aigu = ndv(obj.getDouble("aiguScore"));
        double valuation = ndv(obj.getDouble("valuationScore"));
        // roadmapStage=0 是真实信号；只有字段缺失才回退 10。
        Double roadmap = obj.getDouble("roadmapStage");
        return new StockScore(code, name, industry, tech, fundamental, sentiment, flow,
            value, momentum, garp, aigu, valuation,
            roadmap != null ? roadmap : 10,
            ndv(obj.getDouble("bearStrike")),
            ndv(obj.getDouble("counterStrike")),
            ndv(obj.getDouble("consolZone")),
            ndv(obj.getDouble("aiguBase")),
            ndv(obj.getDouble("aiguBear")),
            ndv(obj.getDouble("aiguStrike")),
            ndv(obj.getDouble("aiguPullback")));
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }
}
