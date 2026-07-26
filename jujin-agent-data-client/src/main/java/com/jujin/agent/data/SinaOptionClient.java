package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ETF 期权数据客户端 — 合约清单/T型报价/希腊字母+隐含波动率。
 *
 * <p>数据源：新浪财经 hq.sinajs.cn（零鉴权，GBK 编码，逗号分隔）。
 * 支持 50ETF(510050)、300ETF(510300)、科创50ETF(588000)、500ETF(510500)。
 * 所有数据由交易所预先计算，无需本地 BSM 模型。
 */
public final class SinaOptionClient {

    private static final String HQ_URL = "https://hq.sinajs.cn/list=";
    private static final String CONTRACT_API =
        "https://stock.finance.sina.com.cn/futures/api/openapi.php/StockOptionService.getStockName";
    private static final Charset GBK = Charset.forName("GBK");
    private static final String REFERER = "https://stock.finance.sina.com.cn/";

    private final HttpClient http;

    @Inject
    public SinaOptionClient() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    // ═══════════════════════════════════════════════════════════
    // 合约清单
    // ═══════════════════════════════════════════════════════════

    /** ETF 期权合约清单：{月份YYMM: [合约代码, ...]} */
    public Map<String, List<String>> fetchContractCodes(String underlying, boolean call)
        throws IOException, InterruptedException {
        String cate = switch (underlying) {
            case "510050" -> "50ETF";
            case "510300" -> "300ETF";
            case "588000" -> "科创50ETF";
            case "510500" -> "500ETF";
            default -> "50ETF";
        };

        // 1. 获取合约月份
        String url = CONTRACT_API + "?exchange=null&cate=" + cate;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", REFERER)
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return Map.of();

        List<String> months = parseMonths(resp.body());
        if (months.isEmpty()) return Map.of();

        // 2. 取每个月份的合约代码
        String flag = call ? "OP_UP_" : "OP_DOWN_";
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (String m : months) {
            String param = flag + underlying + m;
            List<String> codes = fetchContractList(param);
            if (!codes.isEmpty()) result.put(m, codes);
        }
        return result;
    }

    private List<String> parseMonths(String body) {
        try {
            var root = JsonUtils.parseObject(body);
            if (root == null) return List.of();
            var result = root.getObject("result");
            if (result == null) return List.of();
            var data = result.getObject("data");
            if (data == null) return List.of();
            var contractMonth = data.getArray("contractMonth");
            if (contractMonth == null || contractMonth.size() < 2) return List.of();
            // Skip first (current month?), convert YYYY-MM → YYMM
            List<String> months = new ArrayList<>();
            for (int i = 1; i < contractMonth.size(); i++) {
                String m = contractMonth.getString(i);
                if (m != null) months.add(m.replace("-", "").substring(2));
            }
            return months;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<String> fetchContractList(String param) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder().uri(URI.create(HQ_URL + param))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", REFERER)
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        if (resp.statusCode() != 200) return List.of();
        return parseCommaList(resp.body(), "CON_OP_");
    }

    // ═══════════════════════════════════════════════════════════
    // T型报价
    // ═══════════════════════════════════════════════════════════

    /** 期权 T 型报价 */
    public record TQuote(
        double bidVol, double bid, double last, double ask, double askVol,
        double openInterest, double pct, double strike, double prevClose,
        double open, double limitUp, double limitDown,
        String name, double amplitude, double high, double low,
        double volume, double amount
    ) {}

    /** 获取期权 T 型报价 */
    public TQuote fetchTQuote(String code) throws IOException, InterruptedException {
        var raw = fetchSinajs("CON_OP_" + code);
        if (raw.size() < 43) return null;
        return new TQuote(
            optF(raw.get(0)), optF(raw.get(1)), optF(raw.get(2)), optF(raw.get(3)),
            optF(raw.get(4)), optF(raw.get(5)), optF(raw.get(6)), optF(raw.get(7)),
            optF(raw.get(8)), optF(raw.get(9)), optF(raw.get(10)), optF(raw.get(11)),
            safeStr(raw, 37), optF(safeStr(raw, 38)), optF(safeStr(raw, 39)),
            optF(safeStr(raw, 40)), optF(safeStr(raw, 41)), optF(safeStr(raw, 42)));
    }

    // ═══════════════════════════════════════════════════════════
    // 希腊字母 + 隐含波动率
    // ═══════════════════════════════════════════════════════════

    /** 期权希腊字母 + IV */
    public record OptionGreeks(
        String name, double volume, double delta, double gamma,
        double theta, double vega, double iv, double high, double low,
        String tradeCode, double strike, double last, double theory
    ) {}

    /** 获取期权希腊字母 + 隐含波动率 */
    public OptionGreeks fetchGreeks(String code) throws IOException, InterruptedException {
        var raw = fetchSinajs("CON_SO_" + code);
        // ⚠️ raw[1:4] are 3 empty strings, must skip them
        if (raw.size() < 16) return null;
        // Reconstruct: name + raw[4:]
        List<String> v = new ArrayList<>();
        v.add(raw.get(0));
        for (int i = 4; i < raw.size(); i++) v.add(raw.get(i));
        if (v.size() < 13) return null;
        return new OptionGreeks(
            v.get(0), optF(v.get(1)), optF(v.get(2)), optF(v.get(3)),
            optF(v.get(4)), optF(v.get(5)), optF(v.get(6)), optF(v.get(7)),
            optF(v.get(8)), v.get(9), optF(v.get(10)), optF(v.get(11)), optF(v.get(12)));
    }

    // ═══════════════════════════════════════════════════════════
    // 格式化输出
    // ═══════════════════════════════════════════════════════════

    public static String formatContractCodes(Map<String, List<String>> codes) {
        if (codes.isEmpty()) return "暂无期权合约数据。";
        var sb = new StringBuilder("ETF 期权合约清单:\n");
        for (var e : codes.entrySet())
            sb.append("  近月" + e.getKey() + ": " + e.getValue().size() + "档\n");
        return sb.toString();
    }

    public static String formatTQuote(TQuote q) {
        if (q == null) return "暂无T型报价。";
        return String.format(
            "T型报价 %s: 行权价%.3f 最新%.3f 涨跌%.2f%% 买%.3f×%d 卖%.3f×%d 持仓%.0f 量%.0f 额%.0f",
            q.name(), q.strike(), q.last(), q.pct(),
            q.bid(), (int)q.bidVol(), q.ask(), (int)q.askVol(),
            q.openInterest(), q.volume(), q.amount());
    }

    public static String formatGreeks(OptionGreeks g) {
        if (g == null) return "暂无希腊字母数据。";
        return String.format(
            "希腊字母 %s: Delta=%.4f Gamma=%.4f Theta=%.4f Vega=%.4f IV=%.2f%% 理论价=%.3f",
            g.name(), g.delta(), g.gamma(), g.theta(), g.vega(), g.iv() * 100, g.theory());
    }

    // ═══════════════════════════════════════════════════════════
    // Internal helpers
    // ═══════════════════════════════════════════════════════════

    /** 从新浪 hq.sinajs.cn 取值（GBK，逗号分隔，去 var hq_str_XXX="..." 壳）。 */
    private List<String> fetchSinajs(String param) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder().uri(URI.create(HQ_URL + param))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", REFERER)
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(GBK));
        if (resp.statusCode() != 200) return List.of();
        return parseCsvList(resp.body());
    }

    /** Parse `var hq_str_XXX="a,b,c,..."` into list */
    private static List<String> parseCsvList(String text) {
        int start = text.indexOf('"');
        int end = text.lastIndexOf('"');
        if (start < 0 || end <= start) return List.of();
        String body = text.substring(start + 1, end);
        return List.of(body.split(",", -1));
    }

    /** Parse `var hq_str_XXX="CON_OP_code1;CON_OP_code2;..."` and filter by prefix */
    private static List<String> parseCommaList(String text, String prefix) {
        int start = text.indexOf('"');
        int end = text.lastIndexOf('"');
        if (start < 0 || end <= start) return List.of();
        String body = text.substring(start + 1, end);
        List<String> result = new ArrayList<>();
        for (String s : body.split(";", -1)) {
            s = s.trim();
            if (s.startsWith("CON_OP_")) {
                result.add(s.replace("CON_OP_", ""));
            }
        }
        return result;
    }

    private static double optF(String x) {
        if (x == null || x.isBlank()) return 0;
        try { return Double.parseDouble(x); } catch (NumberFormatException e) { return 0; }
    }

    private static String safeStr(List<String> list, int index) {
        return index < list.size() ? list.get(index) : "";
    }
}
