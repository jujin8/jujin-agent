package com.jujin.agent.cloud.adapter.market;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.source.MarketDataRefreshPort;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.KlineWritePort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Cloud 行情刷新：从腾讯日线接口拉取最近窗口，写入 active PostgreSQL K 线。
 * 只承诺 CN 日线；参考数据、财报、事件等有各自采集链路，不在此伪装成功。
 */
public final class CloudDataRefresh implements MarketDataRefreshPort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudDataRefresh.class);
    private static final String KLINE_URL =
        "https://ifzq.gtimg.cn/appstock/app/kline/kline?param=";
    private static final int LOOKBACK_DAYS = 45;

    /** Cloud 采集的基准指数；000001 同时是平安银行股票代码，指数单独按 is_index 写。 */
    private static final Set<String> INDEX_CODES = Set.of(
        "000001", "000016", "000300", "000905", "000906", "399001", "399006");

    private final KlineReadPort read;
    private final KlineWritePort write;
    private final StockCatalogPort catalog;
    private final HttpGateway http;
    private final CloudDerivedDataRefresherPort derived;

    public CloudDataRefresh(KlineReadPort read, KlineWritePort write,
                            StockCatalogPort catalog, HttpGateway http) {
        this(read, write, catalog, http, null);
    }

    @Inject
    public CloudDataRefresh(KlineReadPort read, KlineWritePort write,
                            StockCatalogPort catalog, HttpGateway http,
                            CloudDerivedDataRefresherPort derived) {
        this.read = read;
        this.write = write;
        this.catalog = catalog;
        this.http = http;
        this.derived = derived;
    }

    @Override public List<MarketDataFeed.SourceInfo> sources() {
        return List.of(new MarketDataFeed.SourceInfo(
            "tencent-kline", "tencent", SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.FREE,
            Set.of(Market.CN), Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            0, true, false, true, 0, 0, 0, null, null, null, null,
            null, "腾讯日线；支持 CN 日线与基准指数刷新"));
    }

    @Override public int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters) {
        return refreshOne(code, profile, skipAdapters, Set.of());
    }

    @Override public int refreshOne(String code, SourceRouteProfile profile, Set<String> skipAdapters,
                                    Set<String> onlyAdapters) {
        if (code == null || code.isBlank()) return 0;
        String normalized = code.strip();
        if (!normalized.matches("\\d{6}")) {
            throw new IllegalArgumentException("cloud 行情刷新只支持 6 位 CN 代码: " + code);
        }
        try {
            var to = MarketTime.today();
            var from = read.latestDate(normalized, Market.CN, KlinePeriod.DAILY)
                .map(d -> d.minusDays(3))
                .orElse(to.minusDays(LOOKBACK_DAYS));
            var bars = fetch(normalized, from, to, false);
            if (bars.isEmpty()) return 0;
            write.upsert(bars, normalized, Market.CN, KlinePeriod.DAILY);
            if (derived != null) {
                derived.schedule(bars.getFirst().date(), bars.getLast().date());
            }
            return bars.size();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("刷新 " + normalized + " 被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("刷新 " + normalized + " 失败: " + e.getMessage(), e);
        }
    }

    /** 刷新基准指数（日线，写 is_index=1）；返回写入的 bar 数。 */
    public int refreshIndexes() {
        int bars = 0;
        int failed = 0;
        for (String code : INDEX_CODES) {
            try {
                bars += refreshIndex(code);
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) break;
                failed++;
                LOG.warn("[cloud-refresh] 指数 {} 失败: {}", code, e.getMessage());
            }
        }
        if (failed > 0) {
            LOG.warn("[cloud-refresh] 指数刷新完成，{} 个失败，写入 {} 根", failed, bars);
        }
        return bars;
    }

    /** 刷新单个基准指数；只接受带 index 语义的代码。 */
    public int refreshIndex(String code) {
        if (code == null || code.isBlank()) return 0;
        var normalized = code.strip();
        if (!INDEX_CODES.contains(normalized)) {
            throw new IllegalArgumentException("不是 cloud 指数刷新代码: " + code);
        }
        try {
            var to = MarketTime.today();
            var from = lastIndexDate(normalized)
                .map(d -> d.minusDays(5))
                .orElse(to.minusDays(LOOKBACK_DAYS));
            var bars = fetch(normalized, from, to, true);
            if (bars.isEmpty()) return 0;
            write.upsertIndex(bars, normalized, Market.CN, KlinePeriod.DAILY);
            if (derived != null) {
                derived.schedule(bars.getFirst().date(), bars.getLast().date());
            }
            return bars.size();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("刷新指数 " + normalized + " 被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("刷新指数 " + normalized + " 失败: " + e.getMessage(), e);
        }
    }

    private Optional<LocalDate> lastIndexDate(String code) {
        var bars = read.queryIndex(code, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2000, 1, 1), MarketTime.today());
        return bars == null || bars.isEmpty()
            ? Optional.empty() : Optional.of(bars.getLast().date());
    }

    @Override public Result refreshAll(SourceRouteProfile profile, Set<String> skipAdapters) {
        return refreshAll(profile, skipAdapters, Set.of());
    }

    @Override public Result refreshAll(SourceRouteProfile profile, Set<String> skipAdapters,
                                       Set<String> onlyAdapters) {
        return refreshCodes(catalog.allCnCodes(), 0);
    }

    @Override public Result refreshAllIfStale(int maxAgeDays, SourceRouteProfile profile,
                                              Set<String> skipAdapters) {
        return refreshCodes(catalog.allCnCodes(), Math.max(0, maxAgeDays));
    }

    @Override public Result refreshAllIfStale(int maxAgeDays, SourceRouteProfile profile,
                                              Set<String> skipAdapters, Set<String> onlyAdapters) {
        return refreshCodes(catalog.allCnCodes(), Math.max(0, maxAgeDays));
    }

    private Result refreshCodes(List<String> codes, int maxAgeDays) {
        int bars = 0, succeeded = 0, failed = 0, skipped = 0, total = 0;
        LocalDate cutoff = maxAgeDays <= 0 ? null : MarketTime.today().minusDays(maxAgeDays);
        for (String code : codes) {
            total++;
            try {
                if (cutoff != null && read.latestDate(code, Market.CN, KlinePeriod.DAILY)
                        .filter(d -> !d.isBefore(cutoff)).isPresent()) {
                    skipped++;
                    continue;
                }
                int n = refreshOne(code, SourceRouteProfile.QUALITY, Set.of());
                if (n > 0) {
                    bars += n;
                    succeeded++;
                } else {
                    failed++;
                }
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) break;
                failed++;
                LOG.debug("[cloud-refresh] {} 失败: {}", code, e.getMessage());
            }
        }
        return new Result(bars, succeeded, failed, skipped, total);
    }

    private List<Bar> fetch(String code, LocalDate start, LocalDate end, boolean index)
            throws Exception {
        String symbol = symbol(code, index);
        String url = KLINE_URL + symbol + ",day," + start + "," + end + ",700";
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://gu.qq.com/")
            .GET().build();
        HttpResponse<String> response = http.send(req);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("腾讯日线返回 HTTP " + response.statusCode());
        }
        return parse(response.body(), symbol);
    }

    /** 腾讯符号：指数按 sh/sz 分；个股 6→sh、4/8/9→bj、其余→sz。 */
    private static String symbol(String code, boolean index) {
        if (index) return (code.startsWith("39") ? "sz" : "sh") + code;
        if (code.startsWith("6")) return "sh" + code;
        if (code.startsWith("4") || code.startsWith("8") || code.startsWith("9")) {
            return "bj" + code;
        }
        return "sz" + code;
    }

    private static List<Bar> parse(String body, String symbol) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null || root.getInt("code") == null || root.getInt("code") != 0) {
            return List.of();
        }
        JsonObject data = root.getObject("data");
        JsonObject stock = data == null ? null : data.getObject(symbol);
        JsonArray rows = stock == null ? null : stock.getArray("day");
        if (rows == null) return List.of();
        var out = new ArrayList<Bar>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            JsonArray row = rows.getArray(i);
            if (row == null || row.size() < 6) continue;
            try {
                BigDecimal open = new BigDecimal(row.getString(1));
                BigDecimal close = new BigDecimal(row.getString(2));
                BigDecimal high = new BigDecimal(row.getString(3));
                BigDecimal low = new BigDecimal(row.getString(4));
                long volume = (long) Double.parseDouble(row.getString(5));
                BigDecimal vwap = open.add(high).add(low).add(close)
                    .divide(BigDecimal.valueOf(4), 8, RoundingMode.HALF_UP);
                // 腾讯 volume 是手；cloud bars amt 口径是万元。
                BigDecimal amount = vwap.multiply(BigDecimal.valueOf(volume * 100L))
                    .divide(BigDecimal.valueOf(10_000), 4, RoundingMode.HALF_UP);
                out.add(new Bar(LocalDate.parse(row.getString(0)), open, high, low, close,
                    volume, amount));
            } catch (RuntimeException e) {
                LOG.debug("[cloud-refresh] parse row failed: {}", e.getMessage());
            }
        }
        return List.copyOf(out);
    }

    private record Bar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                       BigDecimal close, long volume, BigDecimal amount) implements KLineBar {}
}
