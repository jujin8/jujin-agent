package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 融资融券明细 — 东方财富 datacenter（个股维度，日级）。
 *
 * <p>免费源里唯一的结构化杠杆数据：融资余额/买入/偿还、融券余量与卖出，
 * 以及上游直接算好的 1/3/5/10 日融资净买入。A 股散户杠杆情绪的核心观察口，
 * 也是北向资金停披后资金面少数还有信息量的增量维度之一。
 *
 * <h3>字段口径（元 → 亿元，除标注外）</h3>
 * <ul>
 *   <li>{@link #financeBal()} 融资余额 — 杠杆存量</li>
 *   <li>{@link #financeBuy()} 当日融资买入额</li>
 *   <li>{@link #financeNetBuy()} 当日融资净买入（买入−偿还）</li>
 *   <li>{@link #financeNetBuy5D()} 5 日融资净买入 — 上游预算，因子直接用</li>
 *   <li>{@link #financeBalRatio()} 融资余额/流通市值（%）— 杠杆拥挤度</li>
 *   <li>{@link #secBal()} 融券余量金额 — 做空压力</li>
 * </ul>
 */
public final class MarginClient {

    private static final Logger LOG = LoggerFactory.getLogger(MarginClient.class);

    private static final String URL =
        "https://datacenter-web.eastmoney.com/api/data/v1/get";

    /** 单次最多取多少自然日（超过则翻页，由调用方决定是否继续）。 */
    private static final int MAX_PAGE_SIZE = 200;

    private final HttpGateway http;

    public MarginClient(HttpGateway http) { this.http = http; }

    /** 近 {@code days} 个自然日的两融明细，按日期升序（老→新）。 */
    public List<MarginData> fetch(String code, int days) throws IOException, InterruptedException {
        int size = Math.min(Math.max(days, 1), MAX_PAGE_SIZE);
        String url = URL + "?reportName=RPTA_WEB_RZRQ_GGMX&columns=ALL"
            + "&filter=(scode%3D%22" + code + "%22)"
            + "&sortColumns=date&sortTypes=-1"
            + "&pageSize=" + size + "&pageNumber=1"
            + "&source=WEB&client=WEB";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();
        var resp = http.send(req);
        if (resp.statusCode() != 200) {
            throw new IOException("margin API error " + resp.statusCode());
        }
        return parse(resp.body(), days);
    }

    /** 取上一次采集之后的新数据（增量）— 日期严格大于 {@code after}。 */
    public List<MarginData> fetchSince(String code, LocalDate after)
            throws IOException, InterruptedException {
        var all = fetch(code, 60);
        var out = new ArrayList<MarginData>();
        for (var m : all) if (m.date().isAfter(after)) out.add(m);
        return out;
    }

    private List<MarginData> parse(String body, int days) {
        var out = new ArrayList<MarginData>();
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return out;
            JsonObject result = root.getObject("result");
            if (result == null) return out;
            JsonArray data = result.getArray("data");
            if (data == null) return out;
            for (int i = data.size() - 1; i >= 0; i--) {   // 接口倒序 → 翻转为升序
                JsonObject o = data.getObject(i);
                if (o == null) continue;
                String ds = o.getString("DATE");
                if (ds == null || ds.isBlank()) continue;
                LocalDate date = LocalDate.parse(ds.substring(0, 10));
                out.add(new MarginData(
                    date,
                    o.getString("SECNAME"),
                    yi(o.getBigDecimal("RZYE")),        // 融资余额
                    yi(o.getBigDecimal("RZMRE")),       // 融资买入额
                    yi(o.getBigDecimal("RZCHE")),       // 融资偿还额
                    yi(o.getBigDecimal("RZJME")),       // 当日融资净买入
                    yi(o.getBigDecimal("RZJME3D")),     // 3 日
                    yi(o.getBigDecimal("RZJME5D")),     // 5 日
                    yi(o.getBigDecimal("RZJME10D")),    // 10 日
                    o.getBigDecimal("RZYEZB"),          // 融资余额占流通市值 %
                    yi(o.getBigDecimal("RQYE")),        // 融券余量金额
                    o.getBigDecimal("RQYL"),            // 融券余量（股）
                    yi(o.getBigDecimal("RQMCL"))));     // 融券卖出额
            }
        } catch (Exception e) {
            LOG.warn("margin parse failed: {} (body={} chars)", e.getMessage(), body.length());
        }
        if (out.size() > days) return out.subList(out.size() - days, out.size());
        return out;
    }

    private static BigDecimal yi(BigDecimal yuan) {
        return yuan == null ? null
            : yuan.divide(BigDecimal.valueOf(100_000_000), 4, RoundingMode.HALF_UP);
    }

    /**
     * 一条两融明细 — 金额单位统一为<b>亿元</b>（{@code ratioPct} 为百分比原值）。
     */
    public record MarginData(
        LocalDate date,
        String name,
        BigDecimal financeBal,      // 融资余额(亿)
        BigDecimal financeBuy,      // 当日融资买入额(亿)
        BigDecimal financeRepay,    // 当日融资偿还额(亿)
        BigDecimal financeNetBuy,   // 当日融资净买入(亿)
        BigDecimal financeNetBuy3D, // 3日融资净买入(亿)
        BigDecimal financeNetBuy5D, // 5日融资净买入(亿)
        BigDecimal financeNetBuy10D,// 10日融资净买入(亿)
        BigDecimal ratioPct,        // 融资余额/流通市值(%)
        BigDecimal secBal,          // 融券余量金额(亿)
        BigDecimal secQty,          // 融券余量(股)
        BigDecimal secSell          // 当日融券卖出额(亿)
    ) {}

    /** LLM 消费的结构化文本（与 FundFlowClient.format 同风格）。 */
    public static String format(String code, List<MarginData> rows) {
        if (rows == null || rows.isEmpty()) return "";
        var latest = rows.get(rows.size() - 1);
        var sb = new StringBuilder();
        sb.append("融资融券（来源：东方财富，单位亿元）:\n");
        sb.append("  日期: ").append(latest.date()).append("\n");
        if (latest.financeBal() != null) sb.append("  融资余额: ").append(latest.financeBal()).append("亿\n");
        if (latest.financeBuy() != null) sb.append("  当日融资买入: ").append(latest.financeBuy()).append("亿\n");
        if (latest.financeNetBuy() != null) sb.append("  当日融资净买入: ").append(latest.financeNetBuy()).append("亿\n");
        if (latest.financeNetBuy5D() != null) sb.append("  5日融资净买入: ").append(latest.financeNetBuy5D()).append("亿\n");
        if (latest.ratioPct() != null) sb.append("  融资余额占流通市值: ").append(latest.ratioPct()).append("%\n");
        if (latest.secBal() != null) sb.append("  融券余量: ").append(latest.secBal()).append("亿\n");
        // 趋势：最近几条的净买入方向
        var recent = rows.subList(Math.max(0, rows.size() - 5), rows.size());
        long up = recent.stream().filter(m -> m.financeNetBuy() != null
            && m.financeNetBuy().signum() > 0).count();
        sb.append("  近").append(recent.size()).append("日中融资净流入天数: ").append(up).append("\n");
        return sb.toString();
    }
}
