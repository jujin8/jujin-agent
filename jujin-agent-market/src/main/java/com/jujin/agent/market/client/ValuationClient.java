package com.jujin.agent.market.client;

import com.jujin.agent.storage.DataUtils;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 东财估值历史（日频 PE/PB/PS/PCF + 市值）— {@code RPT_VALUEANALYSIS_DET}。
 *
 * <h3>为什么值得采</h3>
 * <ul>
 *   <li><b>分位因子</b>：现在的 PE/PB 因子是绝对值（{@code FactorEngine} 用
 *       净利/BPS 和价格现算），"PE 12 倍"在 2015 和 2026 是两个完全不同的
 *       信号。有日频历史才能算"自身历史分位"，这是价值因子最经典的稳健化
 *       处理。</li>
 *   <li><b>交叉校验</b>：我们现算的 PE/PB 有了独立对账源（东财用 TTM 净利
 *       和 MRQ 净资产，口径已知），差异超阈值说明财务或价格链路有问题。</li>
 *   <li><b>免费源里回溯最深的估值库</b>：可回溯至 2016（实测 710 页）。</li>
 * </ul>
 */
public final class ValuationClient {

    private static final Logger LOG = LoggerFactory.getLogger(ValuationClient.class);

    private static final String URL =
        "https://datacenter-web.eastmoney.com/api/data/v1/get";

    /** 增量查询的单页大小（只需最近若干天）。 */
    private static final int PAGE_SIZE = 500;
    /** 深度查询的单页大小 —— 实测该报表接受 2000，足够覆盖单票全部历史（600519 共 2146 根）。 */
    private static final int PAGE_SIZE_DEEP = 2000;

    private final HttpGateway http;

    public ValuationClient(HttpGateway http) { this.http = http; }

    /**
     * 近 {@code days} 个自然日的估值序列（按日期升序）。
     *
     * @param code A 股代码（不带 sh/sz 前缀）
     */
    public List<Valuation> fetch(String code, int days)
            throws IOException, InterruptedException {
        int size = Math.min(Math.max(days, 1), PAGE_SIZE);
        String url = URL + "?reportName=RPT_VALUEANALYSIS_DET&columns=ALL"
            + "&filter=(SECURITY_CODE%3D%22" + code + "%22)"
            + "&sortColumns=TRADE_DATE&sortTypes=-1"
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
            throw new IOException("valuation API error " + resp.statusCode());
        }
        return parse(resp.body(), days);
    }

    /** 增量：只取 {@code after} 之后的新数据。 */
    public List<Valuation> fetchSince(String code, LocalDate after)
            throws IOException, InterruptedException {
        var all = fetch(code, 30);
        var out = new ArrayList<Valuation>();
        for (var v : all) if (v.date().isAfter(after)) out.add(v);
        return out;
    }

    /**
     * 首次全量深度 —— **翻页取到上游给的全部历史**（实测 600519 共 2146 根、最早 2018-01-02）。
     *
     * <p>旧实现只取一页 {@value #PAGE_SIZE} 根（≈2 年），于是估值分位因子
     * （{@code PE_PCTL}）的样本永远不够、覆盖率永远上不去。该接口的 pageSize 实测可放到
     * {@value #PAGE_SIZE_DEEP}，一次就能覆盖一只票的全部历史；这里仍按页循环兜底。
     */
    public List<Valuation> fetchDeep(String code) throws IOException, InterruptedException {
        var out = new ArrayList<Valuation>();
        int page = 1;
        while (page <= 10) {
            var batch = fetchPage(code, page, PAGE_SIZE_DEEP);
            if (batch.isEmpty()) break;
            out.addAll(batch);
            if (batch.size() < PAGE_SIZE_DEEP) break;
            page++;
        }
        out.sort(java.util.Comparator.comparing(Valuation::date));
        return out;
    }

    /** 取一页（{@code pageNumber} 从 1 起），接口倒序返回。 */
    private List<Valuation> fetchPage(String code, int pageNumber, int size)
            throws IOException, InterruptedException {
        String url = URL + "?reportName=RPT_VALUEANALYSIS_DET&columns=ALL"
            + "&filter=(SECURITY_CODE%3D%22" + code + "%22)"
            + "&sortColumns=TRADE_DATE&sortTypes=-1"
            + "&pageSize=" + size + "&pageNumber=" + pageNumber
            + "&source=WEB&client=WEB";
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();
        var resp = http.send(req);
        if (resp.statusCode() != 200) {
            throw new IOException("valuation API error " + resp.statusCode());
        }
        return parse(resp.body(), Integer.MAX_VALUE);
    }

    private List<Valuation> parse(String body, int days) {
        var out = new ArrayList<Valuation>();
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
                String ds = o.getString("TRADE_DATE");
                if (ds == null || ds.isBlank()) continue;
                out.add(new Valuation(
                    LocalDate.parse(ds.substring(0, 10)),
                    o.getBigDecimal("PE_TTM"),
                    o.getBigDecimal("PB_MRQ"),
                    o.getBigDecimal("PS_TTM"),
                    o.getBigDecimal("PCF_OCF_TTM"),
                    o.getBigDecimal("TOTAL_MARKET_CAP")));
            }
        } catch (Exception e) {
            LOG.warn("valuation parse failed: {} ({} chars)", e.getMessage(), body.length());
        }
        if (out.size() > days) return out.subList(out.size() - days, out.size());
        return out;
    }

    /**
     * 一日估值快照 — 金额单位元（市值），比率为倍。
     */
    public record Valuation(LocalDate date, BigDecimal peTtm, BigDecimal pbMrq,
                            BigDecimal psTtm, BigDecimal pcfOcfTtm, BigDecimal totalMcap) {}
}
