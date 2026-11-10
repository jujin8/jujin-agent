package com.jujin.agent.abilities.support.briefing;

import com.jujin.agent.market.client.GlobalQuote;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.storage.db.PayloadStore;
import com.jujin.agent.storage.db.QuoteBars;
import com.jujin.agent.market.account.WatchlistStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * **收盘简报** —— 把"今天市场怎么样、我的票怎么样"压成一条能直接读的文本。
 *
 * <h2>为什么它是"构件"而不是"prompt 里拼一拼"</h2>
 * 简报的价值在**结构固定**：每天同一形状，用户扫一眼就知道今天要不要细看。
 * 让模型自由发挥，第二天就变形了 —— 这属于产物的接口，不该是自由文本。
 *
 * <h2>字段来源（都要能追到真值）</h2>
 * <ul>
 *   <li>指数：`quote.db.bars`（is_index=1）——**自己的库**，不依赖第三方在线</li>
 *   <li>个股现价/涨跌/额/换手/市值：腾讯实时报价（收盘后即为收盘值）</li>
 *   <li>量比：`bars` 近 5 日均量（自算，可核对）</li>
 *   <li>公告：`event.db.announcements` 近 N 日</li>
 * </ul>
 *
 * <h2>缺失字段一律省略，不填 0</h2>
 * "换手 0.00%" 与"换手未知"是两件事。前者会让用户以为这票没人交易。
 */
public final class DailyBriefing {

    private static final Logger LOG = LoggerFactory.getLogger(DailyBriefing.class);

    private static final DateTimeFormatter DATE_FMT =
        DateTimeFormatter.ofPattern("yyyy-MM-dd EEEE", Locale.CHINA);

    /** 大盘指数（顺序即展示顺序）——缺数据的跳过，不占位。 */
    /** {腾讯符号（含市场前缀）, code, 名称} —— 指数必须带前缀，见 {@link TencentQuoteClient#fetchBySymbols}。 */
    private static final List<String[]> INDEXES = List.of(
        new String[]{"sh000001", "000001", "上证指数"},
        new String[]{"sz399001", "399001", "深证成指"},
        new String[]{"sz399006", "399006", "创业板指"});

    private final QuoteBars bars;
    private final TencentQuoteClient quotes;
    private final PayloadStore payload;
    private final WatchlistStore watchlist;
    private final com.jujin.agent.storage.db.PublicDatabases dbs;
    /** 公告在线来源（Cindy 也是现取东财/巨潮，不依赖本地库）。 */
    private final com.jujin.agent.market.client.CninfoClient announcements;

    @Inject
    public DailyBriefing(QuoteBars bars, TencentQuoteClient quotes, PayloadStore payload,
                         WatchlistStore watchlist, com.jujin.agent.storage.db.PublicDatabases dbs,
                         com.jujin.agent.market.client.CninfoClient announcements) {
        this.announcements = announcements;
        this.bars = bars;
        this.quotes = quotes;
        this.payload = payload;
        this.watchlist = watchlist;
        this.dbs = dbs;
    }

    /**
     * 生成简报。
     *
     * @param accountId 账户（决定自选股）
     * @param asOf      数据日期；null = 用行情库最新交易日
     * @param maxCodes  最多展示多少只自选股（0 = 全部，默认 20，避免刷屏）
     */
    public String build(String accountId, LocalDate asOf, int maxCodes) {
        var sb = new StringBuilder();
        LocalDate day = asOf != null ? asOf : latestTradeDay();
        sb.append("📈 **每日股票简报 · 收盘复盘** · ")
          .append(day == null ? "（无行情）" : day.format(DATE_FMT)).append('\n').append('\n');

        appendIndexes(sb, day);

        // WatchlistStore 按市场存（账户即进程当前账户），返回已去重集合
        List<String> codes = new ArrayList<>(watchlist.load(Market.CN));
        if (maxCodes > 0 && codes.size() > maxCodes) codes = codes.subList(0, maxCodes);
        // 报价只取一次：个股行与公告行都用它取名称 —— 两次请求可能拿到不同快照，
        // 名称不一致比"没有名称"更让人困惑
        var quoteMap = fetchQuotes(codes);
        appendWatchlist(sb, codes, day, quoteMap);
        appendAnnouncements(sb, codes, day, quoteMap);

        sb.append('\n').append("数据来源：腾讯实时行情 + 巨潮公告（在线取数，本地库仅作回退）· 生成于 ")
          .append(java.time.LocalTime.now().withNano(0)).append('\n');
        return sb.toString();
    }

    // ── 大盘 ────────────────────────────────────────────────

    /**
     * 大盘：**走报价源，不走 bars**。
     *
     * <p>踩过：`bars` 里指数的 `amt` 是"成交量×价格"推算出来的（指数没有股本概念），
     * 显示成"成交 634 万亿"。报价源里成交额是上游给的真值（万元口径，解析处已换成元）。
     */
    private void appendIndexes(StringBuilder sb, LocalDate day) {
        var symbols = INDEXES.stream().map(ix -> ix[0]).toList();
        java.util.Map<String, com.jujin.agent.market.client.GlobalQuote> quoteMap;
        try {
            quoteMap = quotes.fetchBySymbols(symbols);
        } catch (RuntimeException e) {
            quoteMap = java.util.Map.of();
        }
        var parts = new ArrayList<String>();
        for (var ix : INDEXES) {
            var q = quoteMap.get(ix[1]);
            if (q == null || q.curPrice() == null) continue;      // 缺就跳过
            double close = q.curPrice().doubleValue();
            String pct = q.changePct() != null
                ? String.format(Locale.ROOT, " %+.2f%%", q.changePct().doubleValue()) : "";
            String amount = q.amount() != null && q.amount().doubleValue() > 0
                ? String.format(Locale.ROOT, "（成交%.2f亿）", q.amount().doubleValue() / 1e8) : "";
            parts.add(ix[2] + " " + fmt(close) + pct + amount);
        }
        if (parts.isEmpty()) {
            sb.append("【大盘】 指数报价暂时取不到（网络或上游异常），本节跳过。\n\n");
        } else {
            sb.append("【大盘】 ").append(String.join("　", parts)).append('\n').append('\n');
        }
    }

    // ── 自选股 ──────────────────────────────────────────────

    private void appendWatchlist(StringBuilder sb, List<String> codes, LocalDate day,
                                 java.util.Map<String, GlobalQuote> quoteMap) {
        if (codes.isEmpty()) {
            sb.append("【自选股】 自选列表为空 —— 加几只再来看。\n");
            return;
        }
        int up = 0, down = 0;
        double sum = 0;
        int n = 0;
        var lines = new ArrayList<String>();
        for (String code : codes) {
            var q = quoteMap.get(code);
            if (q == null) continue;
            double pct = q.changePct() == null ? 0 : q.changePct().doubleValue();
            if (pct > 0) up++;
            else if (pct < 0) down++;
            sum += pct;
            n++;
            lines.add(formatStock(code, q, day));
        }
        if (n == 0) {
            sb.append("【自选股】 报价暂时取不到（网络或上游异常），本次不展示个股明细。\n");
            return;
        }
        sb.append(String.format(Locale.ROOT, "【自选股 %d 只】涨%d 跌%d，平均%+.2f%%%n",
            n, up, down, sum / n));
        lines.forEach(l -> sb.append(l).append('\n'));
        sb.append('\n');
    }

    private String formatStock(String code, GlobalQuote q, LocalDate day) {
        var sb = new StringBuilder();
        // 腾讯的指数/部分个股名称带空格（「五 粮 液」）—— 展示前压掉，别让它看着像错位
        String name = q.name() == null ? code : q.name().replaceAll("\\s+", "");
        sb.append(name).append(' ').append(code).append(' ');
        sb.append(fmt(q.curPrice() == null ? 0 : q.curPrice().doubleValue()));
        if (q.changePct() != null) {
            sb.append(String.format(Locale.ROOT, " %+.2f%%", q.changePct().doubleValue()));
        }
        var extras = new ArrayList<String>();
        if (q.high() != null && q.low() != null) {
            extras.add("高" + fmt(q.high().doubleValue()) + " 低" + fmt(q.low().doubleValue()));
        }
        if (q.amount() != null && q.amount().doubleValue() > 0) {
            extras.add("额" + String.format(Locale.ROOT, "%.2f亿", q.amount().doubleValue() / 1e8));
        }
        if (q.turnover() > 0) {
            extras.add(String.format(Locale.ROOT, "换手%.2f%%", q.turnover()));
        }
        double volRatio = volumeRatio(code, day, q.volume());
        if (volRatio > 0) {
            extras.add(String.format(Locale.ROOT, "量比%.2f", volRatio));
        }
        if (q.totalValue() != null && q.totalValue().doubleValue() > 0) {
            // totalValue 的单位已经是「亿」
            extras.add(String.format(Locale.ROOT, "市值%.2f亿", q.totalValue().doubleValue()));
        }
        if (!extras.isEmpty()) sb.append('｜').append(String.join("｜", extras));
        return sb.toString();
    }

    // ── 公告 ────────────────────────────────────────────────

    private void appendAnnouncements(StringBuilder sb, List<String> codes, LocalDate day,
                                     java.util.Map<String, GlobalQuote> quoteMap) {
        if (day == null) return;
        int count = 0;
        var lines = new ArrayList<String>();
        // **每只最多 2 条**：否则"近 2 日公告"会被同一只票刷满（实测 5 条里 3 条是立讯），
        // 简报要的是"我的票里谁有事"，不是"某一只票的全部公告"。
        final int PER_STOCK = 2, TOTAL = 6;
        // ① 在线优先（与简报其他字段同源：有网就能出，不依赖本地是否采过）
        for (String code : codes) {
            int perStock = 0;
            try {
                for (var a : announcements.fetch(code, 5)) {
                    var d = a.date();
                    if (d == null || d.isBefore(day.minusDays(2))) continue;
                    lines.add("  " + displayName(code, quoteMap) + " " + code + " "
                        + d + " " + cleanTitle(a.title()));
                    count++;
                    perStock++;
                    if (perStock >= PER_STOCK || count >= TOTAL) break;
                }
            } catch (Exception e) {
                LOG.debug("[briefing] 公告在线取失败 {}: {}", code, e.getMessage());
            }
            if (count >= TOTAL) break;
        }
        // ② 回退：本地 event.db
        if (count == 0) {
            for (String code : codes) {
                for (var row : payload.queryAsOf("announcements", code, day)) {
                    if (row.asOf().isBefore(day.minusDays(2))) continue;
                    lines.add("  " + displayName(code, quoteMap) + " " + code + " " + row.payload());
                    count++;
                    if (count >= 5) break;
                }
                if (count >= 5) break;
            }
        }
        if (count == 0) {
            sb.append("【公告·近2日】 无新公告\n");
        } else {
            sb.append("【公告·近2日】 ").append(count).append(" 条\n");
            lines.forEach(l -> sb.append(l).append('\n'));
        }
    }

    // ── 数据小工具 ──────────────────────────────────────────

    /**
     * 最新交易日：取**个股**行情里的最大日期，而不是"某只指数"。
     *
     * <p>踩过：原来写死 `000001`（上证指数），而库里没有该指数的 bar → 返回 null →
     * 大盘段与公告段**整段为空**，用户看到的是"简报缺内容"，而不是"缺指数数据"。
     */
    private LocalDate latestTradeDay() {
        try {
            var rows = dbs.db(StoragePaths.DB_QUOTE)
                .query("SELECT MAX(d) AS d FROM bars WHERE is_index = 0 AND period = 'D'")
                .one(com.jujin.freeway.db.Row.class).orElse(null);
            long d = rows == null ? 0 : rows.longValue("d");
            return d > 0 ? LocalDate.ofEpochDay(d) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private double prevClose(String code, LocalDate day) {
        var rows = bars.query(code, Market.CN, "D", day.minusDays(10), day.minusDays(1), true);
        return rows.isEmpty() ? 0 : rows.get(rows.size() - 1).close().doubleValue();
    }

    /**
     * 量比 = 当日量 ÷ 近 5 日均量。
     *
     * <p><b>在线优先、本地回退</b>：简报要"有网就能出"，不能因为本地库没采到就缺这一栏。
     * 上游 K 线与报价同源，量能口径一致；本地 `bars` 作为离线回退。
     */
    private double volumeRatio(String code, LocalDate day, long todayVolume) {
        if (todayVolume <= 0) return 0;
        // ① 在线：近 6 个交易日（含当日）→ 用前 5 日做分母
        var online = quotes.fetchDailyVolumes(code, Market.CN, 6);
        if (online.size() >= 3) {
            int last = online.size() - 1;
            int from = Math.max(0, last - 5);
            double sum = 0;
            for (int i = from; i < last; i++) sum += parseLong(online.get(i)[1]);
            double avg = (last - from) > 0 ? sum / (last - from) : 0;
            return avg > 0 ? todayVolume / avg : 0;
        }
        // ② 回退：本地行情库
        if (day == null) return 0;
        var rows = bars.query(code, Market.CN, "D", day.minusDays(15), day.minusDays(1), false);
        if (rows.size() < 3) return 0;
        int from = Math.max(0, rows.size() - 5);
        double sum = 0;
        for (int i = from; i < rows.size(); i++) sum += rows.get(i).volume();
        double avg = sum / (rows.size() - from);
        return avg > 0 ? todayVolume / avg : 0;
    }

    private static long parseLong(String s) {
        try {
            return (long) Double.parseDouble(s.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private java.util.Map<String, GlobalQuote> fetchQuotes(List<String> codes) {
        try {
            return quotes.fetch(new ArrayList<>(codes), Market.CN);
        } catch (Exception e) {
            LOG.warn("[briefing] 取报价失败: {}", e.getMessage());
            return java.util.Map.of();
        }
    }

    /** 代码 → 展示名（取不到名称就退回代码，绝不编）。 */
    private static String displayName(String code, java.util.Map<String, GlobalQuote> quoteMap) {
        var q = quoteMap.get(code);
        if (q == null || q.name() == null || q.name().isBlank()) return code;
        return q.name().replaceAll("\\s+", "");
    }

    /**
     * 公告标题清洗：去掉上游的 `<em>` 高亮标签与「公司名：」前缀。
     *
     * <p>上游（巨潮/东财）返回的是**搜索结果**，标题里带 HTML 高亮与公司名前缀 ——
     * 直接展示会变成 `<em>立讯精密</em>：关于…`，看着像程序 bug。
     */
    private static String cleanTitle(String title) {
        if (title == null) return "";
        String t = title.replaceAll("<[^>]+>", "").replace("&nbsp;", " ").strip();
        int colon = t.indexOf('：');
        if (colon > 0 && colon < 12) t = t.substring(colon + 1).strip();   // 去掉「公司名：」
        return trim(t, 40);
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
