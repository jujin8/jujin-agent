package com.jujin.agent.market.client;

import com.jujin.agent.config.DataUtils;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A-stock limit-up / limit-down board data client (打板层).
 *
 * <p>Fetches from East Money push2ex API (涨停/炸板/跌停/昨涨停四池) and
 * 同花顺 10jqka (涨停原因题材). All endpoints are zero auth.
 *
 * <p><b>Usage pattern:</b> call {@link #fetchZTPool} etc. with date=YYYYMMDD.
 * Non-trading days return empty lists (push2ex data=null).
 */
public final class DabanClient {

    private static final Logger LOG = LoggerFactory.getLogger(DabanClient.class);

    private static final String PUSH2EX_BASE = "https://push2ex.eastmoney.com";
    private static final String ZTB_UT = "7eea3edcaed734bea9cbfc24409ed989";
    private static final String THS_LIMIT_UP_URL =
        "https://data.10jqka.com.cn/dataapi/limit_up/limit_up_pool";

    private final EastMoneyRateLimiter emLimiter;
    private final HttpGateway http;

    @Inject
    public DabanClient(EastMoneyRateLimiter emLimiter, HttpGateway http) {
        this.emLimiter = emLimiter;
        this.http = http;
    }

    // ═══════════════════════════════════════════════════════════
    // 按日缓存 — 打板池/情绪按交易日各一份，失败也标记（避免批量评分
    // 对每只股票重复请求东财；东财不可达时首只股票触发重试后全部快速降级）
    //
    // 并发语义（修复历史缺陷）：旧实现用"先 add attempted 再请求"，并发批量时
    // 后到者直接拿空（多数股票空数据），且失败当日永久标记。现改为
    // "每日期 in-flight future"：并发调用共享同一次请求并等待结果；
    // 失败进入冷却窗口（10 分钟），窗口内快速返回空，窗口后可重试。
    // ═══════════════════════════════════════════════════════════

    /** 失败冷却 — 避免对不可达数据源反复轰炸，同时允许短暂故障恢复后重试。 */
    private static final long FAILURE_COOLDOWN_MS = 10 * 60 * 1000L;

    private final java.util.concurrent.ConcurrentHashMap<String, List<ZTEntry>> ztCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, List<ZBEntry>> zbCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, List<DTEntry>> dtCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, List<YZTEntry>> yztCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, List<ThsLimitUpEntry>> thsCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Sentiment> sentimentCache =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<ZTEntry>>> ztInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<ZBEntry>>> zbInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<DTEntry>>> dtInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<YZTEntry>>> yztInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<List<ThsLimitUpEntry>>> thsInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Sentiment>> sentimentInFlight =
        new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> failedAt =
        new java.util.concurrent.ConcurrentHashMap<>();

    @FunctionalInterface
    private interface PoolFetcher<T> { List<T> fetch() throws Exception; }

    /**
     * 按日缓存 + 并发去重 + 失败冷却的通用入口。
     * 并发调用共享同一 in-flight future（等待结果而非拿空）；失败记录冷却时间。
     */
    private static String failedKey(String pool, String date) {
        return pool + "|" + date;
    }

    private <T> List<T> poolByDate(String pool, String date,
                                   java.util.concurrent.ConcurrentHashMap<String, List<T>> cache,
                                   java.util.concurrent.ConcurrentHashMap<String,
                                       java.util.concurrent.CompletableFuture<List<T>>> inFlight,
                                   PoolFetcher<T> fetcher) throws IOException, InterruptedException {
        var cached = cache.get(date);
        if (cached != null) return cached;
        String failKey = failedKey(pool, date);
        Long lastFail = failedAt.get(failKey);
        if (lastFail != null && System.currentTimeMillis() - lastFail < FAILURE_COOLDOWN_MS) {
            return List.of();  // 冷却窗口内快速降级，不再请求
        }
        var fut = inFlight.computeIfAbsent(date,
            d -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    var out = List.copyOf(fetcher.fetch());
                    cache.put(d, out);
                    return out;
                } catch (Exception e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            }));
        try {
            return fut.join();
        } catch (java.util.concurrent.CompletionException ce) {
            Throwable c = ce.getCause() != null ? ce.getCause() : ce;
            failedAt.put(failKey, System.currentTimeMillis());
            if (c instanceof IOException io) throw io;
            if (c instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (c instanceof RuntimeException re) throw re;
            throw new IOException(c);
        } finally {
            // 成功/失败都移除：否则每日期永久保留已完成的 future（含 null 值路径）。
            inFlight.remove(date, fut);
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 涨停池
    // ═══════════════════════════════════════════════════════════

    /** 涨停股票记录 */
    public record ZTEntry(
        String code, String name, double price, double pct, double amount,
        double floatCap, double turnover, int limitDays,
        String firstSeal, String lastSeal, double sealFund,
        int breakTimes, String industry, String ztStat
    ) {}

    /** Fetch 涨停池 (limit-up pool). date=YYYYMMDD. 结果按日缓存。 */
    public List<ZTEntry> fetchZTPool(String date) throws IOException, InterruptedException {
        return poolByDate("zt", date, ztCache, ztInFlight, () -> {
            var raw = fetchPush2ex("getTopicZTPool", "fbt:asc", date);
            List<ZTEntry> out = new ArrayList<>();
            for (var p : raw) {
                out.add(new ZTEntry(
                    str(p, "c"), str(p, "n"), dbl(p, "p", 1000),
                    round(dbl(p, "zdp", 1), 2), dbl(p, "amount", 1),
                    dbl(p, "ltsz", 1), round(dbl(p, "hs", 1), 2),
                    intv(p, "lbc"),
                    fmtTime(intv(p, "fbt")), fmtTime(intv(p, "lbt")),
                    dbl(p, "fund", 1), intv(p, "zbc"),
                    str(p, "hybk"), formatZtStat(p.getObject("zttj"))));
            }
            return out;
        });
    }

    // ═══════════════════════════════════════════════════════════
    // 炸板池
    // ═══════════════════════════════════════════════════════════

    /** 炸板股票记录 */
    public record ZBEntry(
        String code, String name, double price, double limitPrice,
        double pct, double turnover, String firstSeal, int breakTimes,
        double amplitude, double speed, String industry, String ztStat
    ) {}

    /** Fetch 炸板池 (limit-up opened). date=YYYYMMDD. 结果按日缓存。 */
    public List<ZBEntry> fetchZBPool(String date) throws IOException, InterruptedException {
        return poolByDate("zb", date, zbCache, zbInFlight, () -> {
            var raw = fetchPush2ex("getTopicZBPool", "fbt:asc", date);
            List<ZBEntry> out = new ArrayList<>();
            for (var p : raw) {
                out.add(new ZBEntry(
                    str(p, "c"), str(p, "n"), dbl(p, "p", 1000),
                    dbl(p, "ztp", 1000), round(dbl(p, "zdp", 1), 2),
                    round(dbl(p, "hs", 1), 2), fmtTime(intv(p, "fbt")),
                    intv(p, "zbc"), round(dbl(p, "zf", 1), 2),
                    round(dbl(p, "zs", 1), 2), str(p, "hybk"),
                    formatZtStat(p.getObject("zttj"))));
            }
            return out;
        });
    }

    // ═══════════════════════════════════════════════════════════
    // 跌停池
    // ═══════════════════════════════════════════════════════════

    /** 跌停股票记录 */
    public record DTEntry(
        String code, String name, double price, double pct,
        double turnover, Double pe, double sealFund,
        String lastSeal, Double boardAmount, Integer dtDays,
        Integer openTimes, String industry
    ) {}

    /** Fetch 跌停池 (limit-down pool). date=YYYYMMDD. 结果按日缓存。 */
    public List<DTEntry> fetchDTPool(String date) throws IOException, InterruptedException {
        return poolByDate("dt", date, dtCache, dtInFlight, () -> {
            var raw = fetchPush2ex("getTopicDTPool", "fund:asc", date);
            List<DTEntry> out = new ArrayList<>();
            for (var p : raw) {
                out.add(new DTEntry(
                    str(p, "c"), str(p, "n"), dbl(p, "p", 1000),
                    round(dbl(p, "zdp", 1), 2), round(dbl(p, "hs", 1), 2),
                    objDbl(p, "pe"), dbl(p, "fund", 1),
                    fmtTime(intv(p, "lbt")), objDbl(p, "fba"),
                    intv(p, "days"), intv(p, "oc"), str(p, "hybk")));
            }
            return out;
        });
    }

    // ═══════════════════════════════════════════════════════════
    // 昨日涨停池
    // ═══════════════════════════════════════════════════════════

    /** 昨日涨停今表现记录 */
    public record YZTEntry(
        String code, String name, double price, double pct,
        double turnover, double amplitude, double speed,
        String yFirstSeal, int yLimitDays, String industry, String ztStat
    ) {}

    /** Fetch 昨日涨停池 (yesterday's limit-up today performance). date=YYYYMMDD. 结果按日缓存。 */
    public List<YZTEntry> fetchYesterdayZTPool(String date) throws IOException, InterruptedException {
        return poolByDate("yzt", date, yztCache, yztInFlight, () -> {
            var raw = fetchPush2ex("getYesterdayZTPool", "zs:desc", date);
            List<YZTEntry> out = new ArrayList<>();
            for (var p : raw) {
                out.add(new YZTEntry(
                    str(p, "c"), str(p, "n"), dbl(p, "p", 1000),
                    round(dbl(p, "zdp", 1), 2), round(dbl(p, "hs", 1), 2),
                    round(dbl(p, "zf", 1), 2), round(dbl(p, "zs", 1), 2),
                    fmtTime(intv(p, "yfbt")), intv(p, "ylbc"),
                    str(p, "hybk"), formatZtStat(p.getObject("zttj"))));
            }
            return out;
        });
    }

    // ═══════════════════════════════════════════════════════════
    // 打板情绪速算
    // ═══════════════════════════════════════════════════════════

    /** 打板情绪温度计 */
    public record Sentiment(
        String date, int ztCount, int zbCount, int dtCount,
        double breakRate, int maxHeight, String ladder
    ) {}

    /**
     * 打板情绪速算：炸板率 + 连板高度 + 连板梯队。
     * date=YYYYMMDD（交易日），非交易日返回 null。结果按日缓存（失败也标记）。
     */
    public Sentiment calcSentiment(String date) {
        var cached = sentimentCache.get(date);
        if (cached != null) return cached;
        String failKey = failedKey("sentiment", date);
        Long lastFail = failedAt.get(failKey);
        if (lastFail != null && System.currentTimeMillis() - lastFail < FAILURE_COOLDOWN_MS) {
            return null;  // 冷却窗口内快速降级
        }
        var fut = sentimentInFlight.computeIfAbsent(date,
            d -> java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    var zt = fetchZTPool(date);
                    var zb = fetchZBPool(date);
                    var dt = fetchDTPool(date);
                    if (zt.isEmpty() && zb.isEmpty() && dt.isEmpty()) return null;

                    int ztN = zt.size(), zbN = zb.size();
                    double breakRate = (ztN + zbN) > 0
                        ? Math.round(zbN * 1000.0 / (ztN + zbN)) / 10.0 : 0;

                    // 连板梯队
                    var ladder = new java.util.TreeMap<Integer, Integer>();
                    for (var s : zt) {
                        int days = Math.max(1, s.limitDays());
                        ladder.put(days, ladder.getOrDefault(days, 0) + 1);
                    }
                    int maxHeight = ladder.isEmpty() ? 0 : ladder.lastKey();

                    var sb = new StringBuilder();
                    for (var e : ladder.entrySet())
                        sb.append(e.getKey()).append("板:").append(e.getValue()).append("家 ");

                    Sentiment s = new Sentiment(date, ztN, zbN, dt.size(), breakRate, maxHeight, sb.toString().trim());
                    sentimentCache.put(date, s);
                    return s;
                } catch (Exception e) {
                    throw new java.util.concurrent.CompletionException(e);
                }
            }));
        try {
            return fut.join();
        } catch (java.util.concurrent.CompletionException ce) {
            Throwable c = ce.getCause() != null ? ce.getCause() : ce;
            failedAt.put(failKey, System.currentTimeMillis());
            LOG.warn("calcSentiment failed for {}: {}", date, c.toString());
            return null;
        } finally {
            // 空池返回 null 的未来同样必须移除，否则该日期 sentiment 被永久钉死在 null。
            sentimentInFlight.remove(date, fut);
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 同花顺涨停揭秘（涨停原因题材）
    // ═══════════════════════════════════════════════════════════

    /** 同花顺涨停原因题材记录 */
    public record ThsLimitUpEntry(
        String code, String name, String price, String pct,
        String reason, String boardType, String sealRate,
        int breakTimes, String sealAmount, String highDays,
        String firstTime, String isAgain
    ) {}

    /**
     * 同花顺涨停揭秘 — 涨停原因题材 + 封板成功率 + 板型。
     * date=YYYYMMDD。返回每只涨停股的题材归因、封板质量等。
     * 可用于与东财涨停池联动：东财给"谁涨停了"，同花顺给"为什么涨停"。
     */
    public List<ThsLimitUpEntry> fetchThsLimitUp(String date) throws IOException, InterruptedException {
        return poolByDate("ths", date, thsCache, thsInFlight, () -> {
            String url = THS_LIMIT_UP_URL
                + "?page=1&limit=200"
                + "&field=199112,10,9001,330323,330324,330325,9002,330329,133971,133970,1968584,3475914,9003,9004"
                + "&filter=HS,GEM2STAR&order_field=330324&order_type=0&date=" + date;
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .GET().build();
            var resp = http.send(req);
            if (resp.statusCode() != 200) return List.of();
            return parseThsLimitUp(resp.body());
        });
    }

    private List<ThsLimitUpEntry> parseThsLimitUp(String body) {
        List<ThsLimitUpEntry> out = new ArrayList<>();
        try {
            var root = JsonUtils.parseObject(body);
            if (root == null) return out;
            var data = root.getObject("data");
            if (data == null) return out;
            var info = data.getArray("info");
            if (info == null) return out;
            for (int i = 0; i < info.size(); i++) {
                var it = info.getObject(i);
                if (it == null) continue;
                String ft = it.getString("first_limit_up_time");
                String firstTime = "";
                if (ft != null && !ft.isBlank()) {
                    try {
                        long ts = Long.parseLong(ft);
                        firstTime = Instant.ofEpochSecond(ts)
                            .atZone(ZoneId.of("Asia/Shanghai"))
                            .format(DateTimeFormatter.ofPattern("HH:mm:ss"));
                    } catch (Exception ignored) {}
                }
                out.add(new ThsLimitUpEntry(
                    DataUtils.nvs(it, "code"), DataUtils.nvs(it, "name"), DataUtils.nvs(it, "latest"),
                    DataUtils.nvs(it, "change_rate"), DataUtils.nvs(it, "reason_type"),
                    DataUtils.nvs(it, "limit_up_type"), DataUtils.nvs(it, "limit_up_suc_rate"),
                    intv(it, "open_num"), DataUtils.nvs(it, "order_amount"),
                    DataUtils.nvs(it, "high_days"), firstTime, DataUtils.nvs(it, "is_again_limit")));
            }
        } catch (Exception ignored) {}
        return out;
    }

    // ═══════════════════════════════════════════════════════════
    // 格式化输出
    // ═══════════════════════════════════════════════════════════

    /** Format 涨停池 as LLM text */
    public static String formatZTPool(List<ZTEntry> pool) {
        if (pool.isEmpty()) return "今日无涨停。";
        var sb = new StringBuilder("📈 今日涨停池 (" + pool.size() + " 只):\n");
        for (var s : pool)
            sb.append(String.format("  %s(%s) %s 封板%.1f亿 %s%n",
                s.name(), s.code(), s.ztStat(), s.sealFund() / 1e8, s.industry()));
        return sb.toString();
    }

    /** Format 炸板池 */
    public static String formatZBPool(List<ZBEntry> pool) {
        if (pool.isEmpty()) return "今日无炸板。";
        var sb = new StringBuilder("💥 今日炸板池 (" + pool.size() + " 只):\n");
        for (var s : pool)
            sb.append(String.format("  %s(%s) %.2f%% 振幅%.2f 炸板%d次%n",
                s.name(), s.code(), s.pct(), s.amplitude(), s.breakTimes()));
        return sb.toString();
    }

    /** Format 跌停池 */
    public static String formatDTPool(List<DTEntry> pool) {
        if (pool.isEmpty()) return "今日无跌停。";
        var sb = new StringBuilder("📉 今日跌停池 (" + pool.size() + " 只):\n");
        for (var s : pool)
            sb.append(String.format("  %s(%s) %.2f%% 封单%.1f亿 连跌%d天%n",
                s.name(), s.code(), s.pct(), s.sealFund() / 1e8,
                s.dtDays() != null ? s.dtDays() : 0));
        return sb.toString();
    }

    /** Format 昨日涨停今表现 */
    public static String formatYesterdayZTPool(List<YZTEntry> pool) {
        if (pool.isEmpty()) return "昨无涨停记录。";
        int win = 0;
        for (var s : pool) if (s.pct() >= 9.5) win++;
        var sb = new StringBuilder("📊 昨日涨停今表现 (" + pool.size() + " 只, 晋级" + win + "只):\n");
        for (var s : pool)
            sb.append(String.format("  %s(%s) %.2f%% 昨%d连板%n",
                s.name(), s.code(), s.pct(), s.yLimitDays()));
        return sb.toString();
    }

    /** Format 打板情绪 */
    public static String formatSentiment(Sentiment s) {
        if (s == null) return "今日非交易日或无打板数据。";
        return String.format(
            "🎯 打板情绪温度计 (%s):\n  涨停%d 炸板%d(炸板率%.1f%%) 跌停%d 最高%d连板\n  连板梯队: %s",
            s.date(), s.ztCount(), s.zbCount(), s.breakRate(),
            s.dtCount(), s.maxHeight(), s.ladder());
    }

    /** Format 同花顺涨停揭秘 */
    public static String formatThsLimitUp(List<ThsLimitUpEntry> pool) {
        if (pool.isEmpty()) return "暂无涨停原因数据。";
        var sb = new StringBuilder("🔍 涨停原因题材归因:\n");
        for (var s : pool)
            sb.append(String.format("  %s(%s) %s | %s | 板型:%s 封板率%s%n",
                s.name(), s.code(), s.highDays(), s.reason(),
                s.boardType(), s.sealRate()));
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════
    // Internals
    // ═══════════════════════════════════════════════════════════

    /** Query push2ex API — shared for all 4 pools. */
    private List<JsonObject> fetchPush2ex(String endpoint, String sort, String date)
        throws IOException, InterruptedException {
        String url = PUSH2EX_BASE + "/" + endpoint
            + "?ut=" + ZTB_UT + "&dpt=wz.ztzt&Pageindex=0&pagesize=10000"
            + "&sort=" + sort + "&date=" + date;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/")
            .GET().build();
        var resp = emLimiter.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parsePush2exPool(resp.body());
    }

    private List<JsonObject> parsePush2exPool(String body) {
        try {
            var root = JsonUtils.parseObject(body);
            if (root == null) return List.of();
            var data = root.getObject("data");
            if (data == null) return List.of();
            var pool = data.getArray("pool");
            if (pool == null) return List.of();
            List<JsonObject> out = new ArrayList<>();
            for (int i = 0; i < pool.size(); i++) {
                var item = pool.getObject(i);
                if (item != null) out.add(item);
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String formatZtStat(JsonObject zttj) {
        if (zttj == null) return "";
        String days = zttj.getString("days");
        String ct = zttj.getString("ct");
        return (days != null ? days : "?") + "天" + (ct != null ? ct : "?") + "板";
    }

    private static String fmtTime(int t) {
        String s = String.format("%06d", t);
        return s.substring(0, 2) + ":" + s.substring(2, 4) + ":" + s.substring(4, 6);
    }

    private static String str(JsonObject obj, String key) {
        return obj != null && obj.getString(key) != null ? obj.getString(key) : "";
    }

    private static double dbl(JsonObject obj, String key, double div) {
        if (obj == null) return 0;
        Double v = obj.getDouble(key);
        if (v != null) return v / div;
        Integer iv = obj.getInt(key);
        if (iv != null) return iv / div;
        return 0;
    }

    private static Double objDbl(JsonObject obj, String key) {
        if (obj == null) return null;
        Double v = obj.getDouble(key);
        if (v != null) return v;
        Integer iv = obj.getInt(key);
        return iv != null ? iv.doubleValue() : null;
    }

    private static int intv(JsonObject obj, String key) {
        if (obj == null) return 0;
        Integer v = obj.getInt(key);
        if (v != null) return v;
        Double dv = obj.getDouble(key);
        return dv != null ? dv.intValue() : 0;
    }

    private static double round(double v, int places) {
        double scale = Math.pow(10, places);
        return Math.round(v * scale) / scale;
    }

}
