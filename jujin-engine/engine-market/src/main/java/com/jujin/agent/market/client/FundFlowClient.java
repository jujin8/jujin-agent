package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;

/**
 * Fetches A-share fund flow and northbound capital data from East Money push2 API.
 * Zero auth required. Follows the same HTTP pattern as NewsClient and quote clients.
 */
public final class FundFlowClient {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(FundFlowClient.class);

    private static final String FUND_FLOW_API =
        "https://push2.eastmoney.com/api/qt/stock/fflow/daykline/get";
    private static final String NORTHBOUND_API =
        "https://push2.eastmoney.com/api/qt/kamt.kline/get";
    // 新浪资金流: push2 CDN封锁备份 — 返回主力净流入/流出/占比/强度
    private static final String SINA_FLOW_API =
        "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/MoneyFlow.ssl_qsfx_zjlrqs";

    private final HttpGateway http;
    private final EastMoneyRateLimiter emLimiter;

    @Inject
    public FundFlowClient(HttpGateway http, EastMoneyRateLimiter emLimiter) {
        this.http = http;
        this.emLimiter = emLimiter;
    }

    /**
     * Structured fund flow data for a CN stock.
     *
     * <p>字段不含北向资金：2024-08 起交易所停止披露北向实时/个股净买入，
     * 东财 {@code kamt.kline} 只返回当日且各序列恒为 0.00（假零，比缺数据
     * 更糟——会让 LLM 解读成"今日北向净流入 0 亿"）。个股北向字段与"市场
     * 北向"展示已一并移除，见 {@link #format}。
     */
    public record FundFlowData(
        String code,
        String name,
        BigDecimal curPrice,         // 现价
        BigDecimal mainFlow,          // 主力净流入(亿), positive=流入
        String mainDirection,         // 主力流入 / 主力流出 / 无明显信号
        BigDecimal totalShares,       // 总股本(亿股)
        BigDecimal turnover,          // 换手率(%)
        BigDecimal changePct          // 涨跌幅(%)
    ) {}

    /**
     * Fetch fund flow data for a CN stock code (e.g. "600519").
     */
    public FundFlowData fetch(String code) {
        try {
            String secid = secid(code);
            String url = FUND_FLOW_API + "?secid=" + secid +
                "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57&lmt=1";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://quote.eastmoney.com/")
                .GET().build();
            var resp = emLimiter.send(req);
            if (resp.statusCode() == 200) {
                var data = parseFundFlow(code, resp.body());
                if (data != null) return data;
            }
        } catch (Exception ignored) {}
        // push2 CDN 封锁 → 新浪备用
        return fetchSina(code);
    }

    /** 新浪资金流 API: push2 CDN 封锁时的备份。 */
    private FundFlowData fetchSina(String code) {
        try {
            String prefix = code.startsWith("6") || code.startsWith("9") ? "sh" : "sz";
            String url = SINA_FLOW_API + "?daima=" + prefix + code;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)")
                .GET().build();
            var resp = http.send(req);
            if (resp.statusCode() != 200) return null;
            return parseSinaFlow(code, resp.body());
        } catch (Exception e) {
            return null; // 新浪也挂了, 无数据
        }
    }

    private FundFlowData parseSinaFlow(String code, String body) {
        // 新浪返回 JSON 数组, 第一条最新
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(body);
            if (arr == null || arr.size() == 0) return null;
            var obj = arr.getObject(0);
            if (obj == null) return null;
            // r0_net: 主力净流入(元)
            String r0 = obj.getString("r0_net");
            BigDecimal mainFlow = r0 != null ? new BigDecimal(r0).divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            String direction = mainFlow.compareTo(BigDecimal.ZERO) > 0 ? "主力流入"
                : mainFlow.compareTo(BigDecimal.ZERO) < 0 ? "主力流出" : "无明显信号";
            return new FundFlowData(code, null, null, mainFlow, direction, null, null, null);
        } catch (Exception e) { return null; }
    }

    private FundFlowData parseFundFlow(String code, String body) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;

        String stockCode = data.getString("code");
        String stockName = data.getString("name");
        var klines = data.getArray("klines");
        if (klines == null || klines.size() == 0) return null;

        // kline format: "date,main_net,small,medium,large,super_large"
        // （f51 日期、f52 主力、f53 小单、f54 中单、f55 大单、f56 超大单；只用到 f[1]）
        String[] f = klines.getString(0).split(",");
        if (f.length < 6) return null;

        // f[1]: main force net flow (元 → 亿)
        BigDecimal mainFlow = bdDiv(f[1], 100000000);

        String direction;
        if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) > 0) direction = "主力流入";
        else if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) < 0) direction = "主力流出";
        else direction = "无明显信号";

        return new FundFlowData(stockCode, stockName, null, mainFlow, direction,
            null, null, null);
    }

    /**
     * Fetch daily northbound flow summary (沪股通 + 深股通 net inflow).
     *
     * <p><b>2026-10 起实测恒为假零</b>：交易所自 2024-08 停止披露北向实时/个股
     * 净买入后，该接口只返回当日一天且 {@code hk2sh}/{@code hk2sz} 净额恒为
     * {@code 0.00}（无任何历史）。旧实现把 0 当合法返回值往下传，
     * {@link #format} 于是输出"市场北向资金: 0.0亿"——LLM 会据此判断
     * "今日北向零流入"，是比缺数据更糟的假信号。
     *
     * <p>故检测到"全序列净额为 0"即判定上游停更，返回 {@code null}（不可用），
     * 由 {@link #format} 输出显式不可用说明。真出现"两市北向恰好同时为零"
     * 的机率可忽略——那种日子也没有信息量。
     *
     * @return 两市当日净流入合计（亿元）；上游不可用时 {@code null}
     */
    public BigDecimal fetchNorthboundNet() throws IOException, InterruptedException {
        String url = NORTHBOUND_API +
            "?fields1=f1,f2,f3,f4&fields2=f51,f52,f53,f54&klt=101&lmt=1";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();

        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return null;

        JsonObject root = JsonUtils.parseObject(resp.body());
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;

        // hk2sh: ["date,net_sh,balance_sh,accum_sh"]
        return marketNet(data.getArray("hk2sh"), data.getArray("hk2sz"));
    }

    /**
     * 由两序列算两市当日北向净额（亿元）。
     *
     * <p>抽出来是为了把"停更判定"与 HTTP 分离——可直接测：
     * 上游停更时两序列净额恒为 0.00，这里判 {@code null}（不可用），
     * 而不是把假零当数据往下传。真实"两市恰好同时为零"的机率可忽略，
     * 且那种日子也没有信息量。
     */
    static BigDecimal marketNet(JsonArray sh, JsonArray sz) {
        BigDecimal shNet = seriesNet(sh);
        BigDecimal szNet = seriesNet(sz);
        if (shNet == null && szNet == null) return null;   // 上游无数据
        BigDecimal net = (shNet != null ? shNet : BigDecimal.ZERO)
            .add(szNet != null ? szNet : BigDecimal.ZERO);
        if (net.signum() == 0) {
            LOG.debug("northbound feed returned all-zero nets — treating as unavailable");
            return null;
        }
        // Convert from 元 to 亿
        return net.divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP);
    }

    /** 取序列首行净额（元）；空序列/缺列/非数字返回 null。包内可见供测试直接调用。 */
    static BigDecimal seriesNet(JsonArray series) {
        if (series == null || series.size() == 0) return null;
        String[] parts = series.getString(0).split(",");
        if (parts.length < 2) return null;
        if (parts[1].isBlank() || "-".equals(parts[1])) return null;
        try { return new BigDecimal(parts[1]); } catch (NumberFormatException e) { return null; }
    }

    /**
     * Format fund flow data as structured text for LLM consumption.
     *
     * <p>{@code northboundMarket == null} 时输出<b>显式不可用</b>而非省略该行：
     * 省略会让 LLM 无从判断"没数据"还是"没这项"，显式说明才能让它
     * 不去基于不存在的北向信号做推理。
     */
    public static String format(FundFlowData d, BigDecimal northboundMarket) {
        if (d == null) return "资金流向数据暂不可用。";
        StringBuilder sb = new StringBuilder();
        sb.append("个股资金流向（来源：东方财富）:\n");
        if (d.name() != null) sb.append("  股票: ").append(d.name()).append(" (").append(d.code()).append(")\n");
        if (d.curPrice() != null) sb.append("  现价: ").append(d.curPrice()).append("元\n");
        if (d.mainDirection() != null) sb.append("  主力方向: ").append(d.mainDirection()).append("\n");
        if (d.turnover() != null) sb.append("  换手率: ").append(d.turnover()).append("%\n");
        if (d.changePct() != null) sb.append("  涨跌幅: ").append(d.changePct()).append("%\n");
        if (d.totalShares() != null) sb.append("  总股本: ").append(d.totalShares()).append("亿股\n");
        sb.append("\n市场北向资金: 不可用")
          .append("（交易所 2024-08 起停止披露北向实时/个股净买入，上游仅返回恒零值，")
          .append("不可作为信号；请改用主力资金流/龙虎榜/两融判断资金面）\n");
        return sb.toString();
    }

    // ── helpers ──────────────────────────────────────────────

    private static String secid(String code) {
        if (code.startsWith("6") || code.startsWith("9")) return "1." + code;
        return "0." + code;
    }

    /** Parse string to BigDecimal and divide by divisor. */
    private static BigDecimal bdDiv(String s, int divisor) {
        if (s == null || s.isBlank() || "-".equals(s)) return null;
        try {
            return new BigDecimal(s).divide(new BigDecimal(String.valueOf(divisor)),
                2, RoundingMode.HALF_UP);
        } catch (Exception e) { return null; }
    }

    private static BigDecimal bd(String s) {
        if (s == null || s.isBlank() || "-".equals(s)) return BigDecimal.ZERO;
        return new BigDecimal(s);
    }
}
