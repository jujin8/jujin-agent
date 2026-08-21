package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 东方财富分红送转记录客户端（方案 A 复权因子来源）。
 *
 * <p>接口: {@code datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_SHAREBONUS_DET}
 * 返回历史分红送转（含除权除息日、送股/转增/派息比例）。
 *
 * <p>东财口径（原始字段）:
 * <ul>
 *   <li>{@code BONUS_IT_RATIO} / {@code TRANSFER_IT_RATIO} — 每 10 股送/转股数</li>
 *   <li>{@code PRETAX_BONUS_RMB} — 每 10 股派息金额（元）</li>
 * </ul>
 * 换算为每股（除以 10）。
 */
public final class EastMoneyDividendClient {

    private static final String URL =
        "https://datacenter-web.eastmoney.com/api/data/v1/get";
    private static final Logger LOG = LoggerFactory.getLogger(EastMoneyDividendClient.class);

    /** 除权除息记录（每股口径）。 */
    public record DividendRecord(LocalDate exDate, double bonusPerShare,
                                 double transferPerShare, double dividendPerShare) {}

    /** 拉取某 A 股全部分红送转记录（含除权除息日）。 */
    public List<DividendRecord> fetchDividends(String code) throws IOException, InterruptedException {
        var records = new ArrayList<DividendRecord>();
        int page = 1;
        while (true) {
            String qs = "reportName=RPT_SHAREBONUS_DET&columns=ALL"
                + "&filter=" + URLEncoder.encode("(SECURITY_CODE=\"" + code + "\")", StandardCharsets.UTF_8)
                + "&pageSize=50&pageNumber=" + page
                + "&sortColumns=EX_DIVIDEND_DATE&sortTypes=-1";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(URL + "?" + qs))
                .timeout(Duration.ofSeconds(15))
                .header("Referer", "https://data.eastmoney.com/")
                .header("User-Agent", "Mozilla/5.0")
                .GET().build();
            var resp = HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                LOG.debug("EastMoneyDividend {} HTTP {}", code, resp.statusCode());
                break;
            }
            var parsed = parse(resp.body());
            records.addAll(parsed);
            if (parsed.size() < 50) break;
            page++;
        }
        return List.copyOf(records);
    }

    private List<DividendRecord> parse(String body) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();

        var list = new ArrayList<DividendRecord>();
        for (int i = 0; i < data.size(); i++) {
            JsonObject r = data.getObject(i);
            if (r == null) continue;
            String ex = r.getString("EX_DIVIDEND_DATE");
            if (ex == null || ex.isBlank()) continue;   // 无除权日（如未实施的分配预案）跳过
            try {
                list.add(new DividendRecord(
                    LocalDate.parse(ex.substring(0, 10)),
                    perShare(r, "BONUS_IT_RATIO"),
                    perShare(r, "TRANSFER_IT_RATIO"),
                    perShare(r, "PRETAX_BONUS_RMB")
                ));
            } catch (Exception e) {
                LOG.debug("EastMoneyDividend parse row: {}", e.getMessage());
            }
        }
        return list;
    }

    private static double perShare(JsonObject r, String key) {
        Double v = r.getDouble(key);
        if (v == null) return 0.0;
        return v / 10.0;   // 东财口径：每 10 股 → 每股
    }
}
