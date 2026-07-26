package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 资金面详细数据客户端 — 融资融券/大宗交易/股东户数/分红送转。
 *
 * <p>全部使用东财 datacenter-web API（零鉴权），通过 EastMoneyRateLimiter 限流。
 */
public final class FundFlowDetailClient {

    private static final String DATACENTER_URL =
        "https://datacenter-web.eastmoney.com/api/data/v1/get";

    private final EastMoneyRateLimiter emLimiter;

    @Inject
    public FundFlowDetailClient(EastMoneyRateLimiter emLimiter) {
        this.emLimiter = emLimiter;
    }

    // ═══════════════════════════════════════════════════════════
    // 融资融券明细
    // ═══════════════════════════════════════════════════════════

    /** 融资融券记录 */
    public record MarginTrading(
        String date,
        double rzye,    // 融资余额(元)
        double rzmre,   // 融资买入额
        double rzche,   // 融资偿还额
        double rqye,    // 融券余额(元)
        double rqmcl,   // 融券卖出量
        double rqchl,   // 融券偿还量
        double rzrqye   // 两融余额合计
    ) {}

    /** 获取融资融券明细 */
    public List<MarginTrading> fetchMarginTrading(String code, int pageSize)
        throws IOException, InterruptedException {
        var data = fetchDatacenter("RPTA_WEB_RZRQ_GGMX",
            "(SCODE=\"" + code + "\")", pageSize, "DATE", "-1");
        List<MarginTrading> out = new ArrayList<>();
        for (var row : data) {
            out.add(new MarginTrading(
                str(row, "DATE").substring(0, Math.min(10, str(row, "DATE").length())),
                dbl(row, "RZYE"), dbl(row, "RZMRE"), dbl(row, "RZCHE"),
                dbl(row, "RQYE"), dbl(row, "RQMCL"), dbl(row, "RQCHL"),
                dbl(row, "RZRQYE")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // 大宗交易
    // ═══════════════════════════════════════════════════════════

    /** 大宗交易记录 */
    public record BlockTrade(
        String date,
        double price,       // 成交价
        double close,       // 收盘价
        double premiumPct,  // 溢价率%
        double vol,         // 成交量(股)
        double amount,      // 成交额(元)
        String buyer,       // 买方营业部
        String seller       // 卖方营业部
    ) {}

    /** 获取大宗交易记录 */
    public List<BlockTrade> fetchBlockTrades(String code, int pageSize)
        throws IOException, InterruptedException {
        var data = fetchDatacenter("RPT_DATA_BLOCKTRADE",
            "(SECURITY_CODE=\"" + code + "\")", pageSize, "TRADE_DATE", "-1");
        List<BlockTrade> out = new ArrayList<>();
        for (var row : data) {
            double close = dbl(row, "CLOSE_PRICE");
            double dealPrice = dbl(row, "DEAL_PRICE");
            double premium = close > 0 ? ((dealPrice / close - 1) * 100) : 0;
            out.add(new BlockTrade(
                str(row, "TRADE_DATE").substring(0, Math.min(10, str(row, "TRADE_DATE").length())),
                dealPrice, close, Math.round(premium * 100) / 100.0,
                dbl(row, "DEAL_VOLUME"), dbl(row, "DEAL_AMT"),
                str(row, "BUYER_NAME"), str(row, "SELLER_NAME")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // 股东户数变化
    // ═══════════════════════════════════════════════════════════

    /** 股东户数变化记录 */
    public record HolderNumChange(
        String date,
        double holderNum,      // 股东户数
        double changeNum,      // 变化数量
        double changeRatio,    // 环比变化%
        double avgShares       // 户均持股
    ) {}

    /** 获取股东户数变化 */
    public List<HolderNumChange> fetchHolderNumChange(String code, int pageSize)
        throws IOException, InterruptedException {
        var data = fetchDatacenter("RPT_HOLDERNUMLATEST",
            "(SECURITY_CODE=\"" + code + "\")", pageSize, "END_DATE", "-1");
        List<HolderNumChange> out = new ArrayList<>();
        for (var row : data) {
            out.add(new HolderNumChange(
                str(row, "END_DATE").substring(0, Math.min(10, str(row, "END_DATE").length())),
                dbl(row, "HOLDER_NUM"), dbl(row, "HOLDER_NUM_CHANGE"),
                dbl(row, "HOLDER_NUM_RATIO"), dbl(row, "AVG_FREE_SHARES")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // 分红送转历史
    // ═══════════════════════════════════════════════════════════

    /** 分红送转记录 */
    public record DividendHistory(
        String date,
        double bonusRmb,      // 每股派息(元)
        double transferRatio, // 转增比例
        double bonusRatio,    // 送股比例
        String progress       // 进度状态
    ) {}

    /** 获取分红送转历史 */
    public List<DividendHistory> fetchDividendHistory(String code, int pageSize)
        throws IOException, InterruptedException {
        var data = fetchDatacenter("RPT_SHAREBONUS_DET",
            "(SECURITY_CODE=\"" + code + "\")", pageSize, "PLAN_NOTICE_DATE", "-1");
        List<DividendHistory> out = new ArrayList<>();
        for (var row : data) {
            out.add(new DividendHistory(
                str(row, "PLAN_NOTICE_DATE").substring(0, Math.min(10, str(row, "PLAN_NOTICE_DATE").length())),
                dbl(row, "BONUS_RMB"), dbl(row, "TRANSFER_RATIO"),
                dbl(row, "BONUS_RATIO"), str(row, "PROGRESS")));
        }
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // 格式化输出
    // ═══════════════════════════════════════════════════════════

    public static String formatMarginTrading(List<MarginTrading> list) {
        if (list.isEmpty()) return "暂无融资融券数据。";
        var sb = new StringBuilder("融资融券明细:\n");
        for (var d : list)
            sb.append(String.format("  %s: 融资余额%.2f亿 买入%.2f亿 偿还%.2f亿 | 融券%.2f亿 | 合计%.2f亿%n",
                d.date(), d.rzye()/1e8, d.rzmre()/1e8, d.rzche()/1e8,
                d.rqye()/1e8, d.rzrqye()/1e8));
        return sb.toString();
    }

    public static String formatBlockTrades(List<BlockTrade> list) {
        if (list.isEmpty()) return "暂无大宗交易记录。";
        var sb = new StringBuilder("大宗交易记录:\n");
        for (var d : list)
            sb.append(String.format("  %s: 成交价%.2f(收盘%.2f) 溢价%.2f%% 量%.0f 额%.1f万 %s→%s%n",
                d.date(), d.price(), d.close(), d.premiumPct(),
                d.vol(), d.amount()/10000, d.seller(), d.buyer()));
        return sb.toString();
    }

    public static String formatHolderNumChange(List<HolderNumChange> list) {
        if (list.isEmpty()) return "暂无股东户数数据。";
        var sb = new StringBuilder("股东户数变化（筹码集中度）:\n");
        for (var d : list) {
            String signal = d.changeRatio() < -5 ? " ← 筹码集中" :
                d.changeRatio() > 5 ? " → 筹码分散" : "";
            sb.append(String.format("  %s: %.0f户 环比%.2f%% 户均%.0f股%s%n",
                d.date(), d.holderNum(), d.changeRatio(), d.avgShares(), signal));
        }
        return sb.toString();
    }

    public static String formatDividendHistory(List<DividendHistory> list) {
        if (list.isEmpty()) return "暂无分红送转记录。";
        var sb = new StringBuilder("分红送转历史:\n");
        for (var d : list) {
            var parts = new ArrayList<String>();
            if (d.bonusRmb() > 0) parts.add("派息" + d.bonusRmb() + "元");
            if (d.bonusRatio() > 0) parts.add("送股" + d.bonusRatio());
            if (d.transferRatio() > 0) parts.add("转增" + d.transferRatio());
            sb.append(String.format("  %s: %s [%s]%n", d.date(),
                String.join(" ", parts), d.progress()));
        }
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════
    // Internal: datacenter-web query
    // ═══════════════════════════════════════════════════════════

    private List<JsonObject> fetchDatacenter(String reportName, String filter,
                                              int pageSize, String sortCol, String sortType)
        throws IOException, InterruptedException {
        String url = DATACENTER_URL
            + "?reportName=" + reportName
            + "&columns=ALL"
            + "&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8)
            + "&pageNumber=1&pageSize=" + pageSize
            + "&sortColumns=" + sortCol + "&sortTypes=" + sortType
            + "&source=WEB&client=WEB";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseDatacenter(resp.body());
    }

    @SuppressWarnings("unchecked")
    private List<JsonObject> parseDatacenter(String body) {
        try {
            var root = JsonUtils.parseObject(body);
            if (root == null) return List.of();
            var result = root.getObject("result");
            if (result == null) return List.of();
            var data = result.getArray("data");
            if (data == null) return List.of();
            List<JsonObject> out = new ArrayList<>();
            for (int i = 0; i < data.size(); i++) {
                var item = data.getObject(i);
                if (item != null) out.add(item);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static double dbl(JsonObject obj, String key) {
        if (obj == null) return 0;
        var v = obj.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) {
            try { return Double.parseDouble(s); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null) return "";
        var v = obj.get(key);
        return v != null ? v.toString() : "";
    }
}
