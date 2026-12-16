package com.jujin.agent.market.client;

import com.jujin.agent.config.DataUtils;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.model.FinIndicator;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fetches key financial indicators from East Money datacenter.
 * CN: RPT_LICO_FN_CPD via SECURITY_CODE.
 * US/HK: RPT_USF10/HKF10_FN_GMAININDICATOR via SECUCODE.
 */
public final class FundamentalsClient {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsClient.class);

    private static final String DATACENTER_URL = "https://datacenter.eastmoney.com/api/data/v1/get";

    /**
     * 单次抓取的报表期数上限 —— 上游单页上限实测 ≥200，取 200 即"一只能有的全部历史"
     * （600519 共 104 期，1998 → 2026）。
     *
     * <p>为什么不是 20：20 期 ≈ 5 年，会让"去年同一报告期"在窗口外，成长因子直接为空
     * （见 {@link #fetch} 里的说明）。请求数不变（仍是每只 1 次），只多传字节。
     */
    private static final int HISTORY_PAGE_SIZE = 200;


    public FundamentalsClient() {
    }

    /**
     * Compute trailing 12-month EPS for A-share stocks by decomposing cumulative
     * quarterly reports into single-quarter EPS and summing the most recent 4 quarters.
     * Returns null when data is insufficient.
     */
    public BigDecimal computeTtmEps(String code) {
        try {
            String url = DATACENTER_URL + "?reportName=RPT_LICO_FN_CPD"
                + "&columns=REPORTDATE,BASIC_EPS"
                + "&filter=(SECURITY_CODE=%22" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "%22)"
                + "&pageNumber=1&pageSize=20&sortColumns=REPORTDATE&sortTypes=-1"
                + "&source=HSF10&client=PC";
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;

            JsonObject root = JsonUtils.parseObject(resp.body());
            if (root == null) return null;
            JsonObject result = root.getObject("result");
            if (result == null) return null;
            JsonArray data = result.getArray("data");
            if (data == null || data.size() < 5) return null;

            // Gather (date, cumulative EPS) pairs, oldest first
            var rows = new ArrayList<Map.Entry<String, Double>>();
            for (int i = 0; i < data.size(); i++) {
                JsonObject r = data.getObject(i);
                if (r == null) continue;
                String d = r.getString("REPORTDATE");
                Object epsObj = r.get("BASIC_EPS");
                if (d == null || epsObj == null) continue;
                try { rows.add(Map.entry(d, Double.parseDouble(epsObj.toString()))); }
                catch (NumberFormatException ignored) { }
            }
            rows.sort(Map.Entry.comparingByKey());

            // Decompose cumulative EPS → single-quarter EPS
            var quarters = new ArrayList<Double>();
            Double prevQ1 = null, prevH1Cum = null, prevQ3Cum = null;
            String prevYear = null;
            for (var row : rows) {
                String d = row.getKey();
                double cumEps = row.getValue();
                String y = d.substring(0, 4);
                String mmdd = d.substring(5, 10);

                // Reset per-year accumulators when year changes
                if (!y.equals(prevYear)) { prevQ1 = null; prevH1Cum = null; prevQ3Cum = null; prevYear = y; }

                double singleQ;
                switch (mmdd) {
                    case "03-31" -> { singleQ = cumEps; prevQ1 = cumEps; }
                    case "06-30" -> {
                        if (prevQ1 == null) continue;
                        singleQ = cumEps - prevQ1;
                        prevH1Cum = cumEps;
                    }
                    case "09-30" -> {
                        if (prevH1Cum == null) continue;
                        singleQ = cumEps - prevH1Cum;
                        prevQ3Cum = cumEps;
                    }
                    case "12-31" -> {
                        if (prevQ3Cum == null) continue;
                        singleQ = cumEps - prevQ3Cum;
                    }
                    default -> { continue; }
                }
                // 保留负的单季 EPS：亏损季度不能当成 0，否则 TTM 被系统性高估。
                quarters.add(singleQ);
            }

            if (quarters.size() < 4) return null;
            // Sum last 4 single-quarter EPS
            double ttm = 0;
            for (int i = quarters.size() - 4; i < quarters.size(); i++) ttm += quarters.get(i);
            return BigDecimal.valueOf(Math.round(ttm * 100.0) / 100.0);
        } catch (Exception e) {
            return null; // graceful degradation — TTM PE is optional
        }
    }

    /** 获取基本面财务指标。 */
    public List<FinIndicator> fetch(StockIdentity stock) throws IOException, InterruptedException {
        String code = stock.code(); Market market = stock.market();
        String apiCode, reportName, filterField;

        if (market == Market.CN) {
            apiCode = code;
            reportName = "RPT_LICO_FN_CPD";
            filterField = "SECURITY_CODE";
        } else {
            apiCode = toSecuCode(code, market);
            String prefix = market == Market.HK ? "HK" : "US";
            reportName = "RPT_" + prefix + "F10_FN_GMAININDICATOR";
            filterField = "SECUCODE";
        }

        String url = fundamentalsUrl(reportName, filterField, apiCode, market);

        if (market != Market.CN) {
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = HttpExecutor.send(req,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return List.of();
            return parseGmain(JsonUtils.parseObject(resp.body()));
        }

        // CN: 东财优先；不可达/空结果时回退新浪财务 JSON。
        // 东财 datacenter-web 在部分出口 443 超时，但新浪 quotes.sina.cn 可达。
        try {
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = HttpExecutor.send(req,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 200) {
                var indicators = parseLicp(JsonUtils.parseObject(resp.body()));
                if (!indicators.isEmpty()) {
                    var bs = fetchBalanceSheet(apiCode);
                    if (!bs.isEmpty()) indicators = mergeBalanceSheet(indicators, bs);
                    return indicators;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            LOG.debug("[fundamentals] 东财不可用，回退新浪: {}", e.getMessage());
        }
        return fetchSina(code);
    }

    /** 新浪财务 JSON（免 token）：东财 datacenter 不可用时的 CN 备用源。 */
    List<FinIndicator> fetchSina(String code) throws IOException, InterruptedException {
        String symbol = code.startsWith("6") ? "sh" + code
            : (code.startsWith("4") || code.startsWith("8") || code.startsWith("9"))
                ? "bj" + code : "sz" + code;
        String url = "https://quotes.sina.cn/cn/api/openapi.php/"
            + "CompanyFinanceService.getFinanceReport2022?paperCode=" + symbol
            + "&source=gjzb&type=0&page=1&num=100";
        try {
            var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(12))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://finance.sina.com.cn/").GET().build();
            var resp = HttpExecutor.send(req,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return List.of();
            var rows = parseSina(JsonUtils.parseObject(resp.body()));
            LOG.info("[fundamentals] 新浪备用源 {} 返回 {} 期", code, rows.size());
            return rows;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            LOG.debug("[fundamentals] 新浪备用源失败 {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** 解析新浪 getFinanceReport2022；字段按 FinIndicator 语义归一。 */
    static List<FinIndicator> parseSina(JsonObject root) {
        if (root == null) return List.of();
        var result = root.getObject("result");
        var data = result == null ? null : result.getObject("data");
        if (data == null) return List.of();
        var dates = data.getArray("report_date");
        var reports = data.getObject("report_list");
        if (dates == null || reports == null) return List.of();
        var out = new ArrayList<FinIndicator>();
        for (int i = 0; i < dates.size(); i++) {
            var meta = dates.getObject(i);
            if (meta == null) continue;
            String rawDate = meta.getString("date_value");
            var report = rawDate == null ? null : reports.getObject(rawDate);
            if (report == null) continue;
            var values = new java.util.HashMap<String, Double>();
            var items = report.getArray("data");
            if (items != null) {
                for (int j = 0; j < items.size(); j++) {
                    var item = items.getObject(j);
                    if (item == null) continue;
                    String field = item.getString("item_field");
                    if (field == null || field.isBlank()) continue;
                    var value = item.getBigDecimal("item_value");
                    if (value != null) values.put(field, value.doubleValue());
                }
            }
            out.add(new FinIndicator(
                formatSinaDate(rawDate),
                formatSinaDate(report.getString("publish_date")),
                meta.getString("date_description"),
                values.get("BIZTOTINCO"), values.get("TAGRT"),
                values.get("PARENETP"), values.get("NPGRT"),
                values.get("SGPMARGIN"), values.get("SNPMARGINCONMS"),
                values.get("ROEWEIGHTED"), values.get("ROA"),
                values.get("EPSBASIC"), values.get("NAPS"),
                values.get("ASSLIABRT"), values.get("CURRENTRT"),
                values.get("OPNCFPS"),
                null, values.get("RIGHAGGR")));
        }
        return out;
    }

    private static String formatSinaDate(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        if (s.length() == 8 && s.chars().allMatch(Character::isDigit)) {
            return s.substring(0, 4) + "-" + s.substring(4, 6) + "-" + s.substring(6, 8);
        }
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    /** 资产负债表条目: debtRatio, currentRatio, totalAssets, totalEquity。 */
    /**
     * 构造基本面抓取 URL。
     *
     * <p>曾固定 {@code pageSize=20} 且 CN 不带排序 ⇒ 每只股票**只存最近 20 期**（约 5 年）。
     * 后果不是"少点历史"，而是 2022 年的 {@code EPS_GROWTH/REV_GROWTH/GROWTH_ACCEL} 全为空：
     * 它们要和"去年同一报告期"比，而 2021Q1–Q3 恰好掉在 20 期窗口外
     *（实测 fin_data 2021 年只有年报：Q1 41 只 / Q2 70 / Q3 59 / Q4 5025）。
     * 上游单次可取全（pageSize=200 ⇒ 600519 一期不落，104 期回到 1998），
     * 请求数不变、只多传字节；限流按请求数计（2 req/s），所以不增加耗时。
     *
     * <p>主机用 {@code datacenter.eastmoney.com}：同内容但 CDN 可达性更好；
     * {@code datacenter-web.eastmoney.com} 在部分出口会 443 超时。
     *
     * <p>独立成方法是为了让 {@code FundamentalsClientUrlTest} 能断言这两点 ——
     * 否则"某次清理把 pageSize 改回 20"不会有任何测试变红。
     */
    static String fundamentalsUrl(String reportName, String filterField, String apiCode, Market market) {
        return DATACENTER_URL + "?reportName=" + reportName
            + "&columns=ALL"
            + "&filter=(" + filterField + "=%22" + URLEncoder.encode(apiCode, StandardCharsets.UTF_8) + "%22)"
            + "&pageNumber=1&pageSize=" + HISTORY_PAGE_SIZE
            + (market == Market.CN
                ? "&sortColumns=REPORTDATE&sortTypes=-1&source=HSF10&client=PC"
                : "&sortColumns=REPORT_DATE&sortTypes=-1&source=WEB&client=WEB");
    }

    private record BsEntry(Double debtRatio, Double currentRatio, Double totalAssets, Double totalEquity) {}

    /** CN 资产负债表: RPT_DMSK_FN_BALANCE。 */
    private Map<String, BsEntry> fetchBalanceSheet(String code) {
        try {
            String url = DATACENTER_URL + "?reportName=RPT_DMSK_FN_BALANCE&columns=ALL"
                + "&filter=(SECURITY_CODE=%22" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "%22)"
                + "&pageNumber=1&pageSize=" + HISTORY_PAGE_SIZE
                + "&sortColumns=REPORT_DATE&sortTypes=-1&source=HSF10&client=PC";
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return Map.of();
            return parseBalanceSheet(JsonUtils.parseObject(resp.body()));
        } catch (Exception e) {
            LOG.warn("Balance sheet fetch failed for {}: {}", code, e.getMessage());
            return Map.of();
        }
    }

    private Map<String, BsEntry> parseBalanceSheet(JsonObject root) {
        var map = new LinkedHashMap<String, BsEntry>();
        if (root == null) return map;
        JsonObject result = root.getObject("result");
        if (result == null) return map;
        JsonArray data = result.getArray("data");
        if (data == null) return map;
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            String date = r.getString("REPORT_DATE");
            if (date == null) continue;
            map.put(date, new BsEntry(
                DataUtils.dblOrNull(r, "DEBT_ASSET_RATIO"),
                // 东财 RPT_DMSK_FN_BALANCE 的 CURRENT_RATIO 是百分比（813.55 = 8.14 倍），
                // 不 ÷100 会得到 96% 股票饱和在 100 的退化因子
                DataUtils.dblOrNull(r, "CURRENT_RATIO") != null ? DataUtils.dblOrNull(r, "CURRENT_RATIO") / 100.0 : null,
                DataUtils.dblOrNull(r, "TOTAL_ASSETS"),
                DataUtils.dblOrNull(r, "TOTAL_EQUITY")
            ));
        }
        return map;
    }

    /** 用资产负债表数据 fill BS 字段。按最接近的报告期匹配（±120天）。 */
    private static List<FinIndicator> mergeBalanceSheet(List<FinIndicator> indicators,
                                                         Map<String, BsEntry> bs) {
        // 预解析所有 BS 日期用于 closest-match
        var bsDates = bs.keySet().stream()
            .filter(k -> k.length() >= 10)
            .map(k -> LocalDate.parse(k.substring(0, 10)))
            .sorted()
            .toList();
        return indicators.stream().map(ind -> {
            String date = ind.reportDate();
            if (date == null || date.length() < 10) return ind;
            LocalDate indDate = LocalDate.parse(date.substring(0, 10));
            // 找最近的 BS 日期（优先精确匹配）
            String bestKey = null;
            long bestDiff = Long.MAX_VALUE;
            for (String k : bs.keySet()) {
                if (k.length() < 10) continue;
                LocalDate bsDate = LocalDate.parse(k.substring(0, 10));
                long diff = Math.abs(bsDate.toEpochDay() - indDate.toEpochDay());
                if (diff < bestDiff) { bestDiff = diff; bestKey = k; }
            }
            // 只接受 ±120 天内的匹配
            if (bestKey != null && bestDiff <= 120) {
                BsEntry b = bs.get(bestKey);
                return new FinIndicator(
                    ind.reportDate(), ind.noticeDate(), ind.reportType(),
                    ind.revenue(), ind.revenueYoy(),
                    ind.netProfit(), ind.netProfitYoy(),
                    ind.grossMargin(), ind.netMargin(),
                    ind.roe(), ind.roa(),
                    ind.eps(), ind.bps(),
                    b.debtRatio(), b.currentRatio(),
                    ind.opCashFlowPerShare(),
                    b.totalAssets(), b.totalEquity()
                );
            }
            return ind;
        }).toList();
    }

    /** Parse RPT_LICO_FN_CPD (CN stocks — new API). */
    public List<FinIndicator> parseLicp(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<FinIndicator> items = new ArrayList<>();
        // **不设上限**：解析曾硬编码 Math.min(size, 20)，即使请求 pageSize=200 也只留 20 期 ——
        // 与抓取层的 20 期窗口叠在一起，造就"库里永远只有 5 年财报"的双层截断。
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            Double rev = DataUtils.dblOrNull(r, "TOTAL_OPERATE_INCOME");
            Double np = DataUtils.dblOrNull(r, "PARENT_NETPROFIT");
            // RPT_LICO_FN_CPD 无 netMargin/debtRatio/currentRatio
            // netMargin 可从 netProfit/revenue 可靠推导（不含 noise 问题）
            Double netMargin = (rev != null && rev > 0 && np != null) ? np / rev * 100 : null;
            items.add(new FinIndicator(
                r.getString("REPORTDATE"), r.getString("NOTICE_DATE"), "年报/季报",
                rev, DataUtils.dblOrNull(r, "YSTZ"),
                np, DataUtils.dblOrNull(r, "SJLTZ"),
                DataUtils.dblOrNull(r, "XSMLL"), netMargin,
                DataUtils.dblOrNull(r, "WEIGHTAVG_ROE"), null,
                DataUtils.dblOrNull(r, "BASIC_EPS"), DataUtils.dblOrNull(r, "BPS"),
                null, null,
                DataUtils.dblOrNull(r, "MGJYXJJE"), // 每股经营现金流
                null, null          // totalAssets/totalEquity 由 BS API 合并
            ));
        }
        return items;
    }

    /** Parse RPT_*F10_FN_GMAININDICATOR (US/HK stocks — old API). */
    public List<FinIndicator> parseGmain(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<FinIndicator> items = new ArrayList<>();
        // 同上：解析不设 20 期上限，抓多少留多少。
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            items.add(new FinIndicator(
                r.getString("REPORT_DATE"), r.getString("NOTICE_DATE"), r.getString("REPORT_TYPE"),
                DataUtils.dblOrNull(r, "OPERATE_INCOME"), DataUtils.dblOrNull(r, "OPERATE_INCOME_YOY"),
                firstNonNull(DataUtils.dblOrNull(r, "PARENT_HOLDER_NETPROFIT"),
                    DataUtils.dblOrNull(r, "HOLDER_PROFIT")),
                firstNonNull(DataUtils.dblOrNull(r, "PARENT_HOLDER_NETPROFIT_YOY"),
                    DataUtils.dblOrNull(r, "HOLDER_PROFIT_YOY")),
                DataUtils.dblOrNull(r, "GROSS_PROFIT_RATIO"), DataUtils.dblOrNull(r, "NET_PROFIT_RATIO"),
                DataUtils.dblOrNull(r, "ROE_AVG"), DataUtils.dblOrNull(r, "ROA"),
                DataUtils.dblOrNull(r, "BASIC_EPS"), DataUtils.dblOrNull(r, "BPS"),
                DataUtils.dblOrNull(r, "DEBT_ASSET_RATIO"), DataUtils.dblOrNull(r, "CURRENT_RATIO"),
                null,  // US/HK 无 MGJYXJJE
                null, null  // totalAssets/totalEquity (US/HK API 另有 endpoint)
            ));
        }
        return items;
    }

    public static String format(List<FinIndicator> indicators) {
        if (indicators.isEmpty()) return "暂无财务指标数据。";
        StringBuilder sb = new StringBuilder("关键财务指标 (最近4期):\n");
        sb.append("报告期 | 营收(亿) | 营收YoY% | 净利(亿) | 净利YoY% | 毛利率% | ROE% | EPS | 资产负债率% | 流动比率\n");
        for (var ind : indicators) {
            Double rev = ind.revenue() != null ? ind.revenue() / 1e8 : null;
            Double np = ind.netProfit() != null ? ind.netProfit() / 1e8 : null;
            sb.append(ind.reportDate()).append(" | ")
              .append(fmt(rev)).append(" | ").append(fmtPct(ind.revenueYoy())).append(" | ")
              .append(fmt(np)).append(" | ").append(fmtPct(ind.netProfitYoy())).append(" | ")
              .append(fmtPct(ind.grossMargin())).append(" | ")
              .append(fmtPct(ind.roe())).append(" | ")
              .append(fmt(ind.eps())).append(" | ").append(fmtPct(ind.debtRatio())).append(" | ")
              .append(fmt(ind.currentRatio())).append("\n");
        }
        return sb.toString();
    }

    private static Double firstNonNull(Double first, Double second) {
        return first != null ? first : second;
    }

    private static String toSecuCode(String code, Market market) {
        return switch (market) {
            case US -> code + (code.length() <= 4 ? ".O" : ".N");
            case HK -> code + ".HK";
            case CN -> (code.startsWith("6") ? "SH" : "SZ") + code;
        };
    }

    private static String fmt(Double v) { return v != null ? String.format("%.2f", v) : "-"; }
    private static String fmtPct(Double v) { return v != null ? String.format("%.1f%%", v) : "-"; }
}
