package com.jujin.agent.market.collect;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.port.EventBackfillPort;

import com.jujin.agent.market.client.CninfoClient;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.AnnouncementWritePort;
import com.jujin.agent.storage.port.NewsWritePort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 事件数据回填 —— 把公告/新闻从"少量自选股"铺到全市场。
 *
 * <p>两个阶段刻意分开：
 * <ul>
 *   <li><b>公告</b>：巨潮按**日期**批量拉全市场（每天约 50 页），从 5000 次点查降到几十次，
 *       适合一次回填最近 N 天；</li>
 *   <li><b>新闻</b>：东财按股票搜索，没有全市场批量接口，只能逐股拉；限速 2 req/s，
 *       5000 只约 40 分钟，因此放在后台跑、进度可查、可中断。</li>
 * </ul>
 *
 * <p><b>为什么放后台</b>：新闻全量一次要几十分钟，同步等待会让 HTTP 客户端超时；
 * 这里只负责启动与进度，工具/页面查 {@link #status()}。进度落盘，重启后能看到上次结果
 * （但不会自动续跑；需要再次触发）。
 */
public final class EventBackfillService implements com.jujin.agent.market.port.EventBackfillPort {

    private static final Logger LOG = LoggerFactory.getLogger(EventBackfillService.class);
    private static final long CNINFO_DELAY_MS = 120;
    private static final long NEWS_DELAY_MS = 450;

    private final CninfoClient cninfo;
    private final NewsClient news;
    private final AnnouncementWritePort announcements;
    private final NewsWritePort newsCache;
    private final StockCatalogPort index;
    private final EventBackfillStateStore stateStore;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;
    private volatile EventBackfillPort.Progress progress;

    @Inject
    public EventBackfillService(CninfoClient cninfo, NewsClient news,
                                AnnouncementWritePort announcements, NewsWritePort newsCache,
                                StockCatalogPort index, EventBackfillStateStore stateStore) {
        this.cninfo = cninfo;
        this.news = news;
        this.announcements = announcements;
        this.newsCache = newsCache;
        this.index = index;
        this.stateStore = stateStore;
    }

    /** 启动一次后台回填；已在跑时直接返回当前进度。 */
    public synchronized Progress start(EventBackfillPort.Options options) {
        if (running.get()) return status();
        LocalDate to = options.to() != null ? options.to() : MarketTime.today();
        LocalDate from = options.from() != null ? options.from() : to.minusDays(30);
        if (!to.isAfter(from.minusDays(1))) {
            throw new IllegalArgumentException("from 不能晚于 to。");
        }
        var opts = new EventBackfillPort.Options(from, to, options.announcements(), options.news(),
            Math.max(0, options.newsLimit()));
        cancelled = false;
        running.set(true);
        var previous = progress;
        var initial = new EventBackfillPort.Progress(true, "starting", 0, "准备开始", from, to, 0, 0,
            java.time.Instant.now().toString());
        progress = initial;
        try {
            persist(initial);
            Thread.ofVirtual().name("event-backfill").start(() -> run(opts));
        } catch (RuntimeException | Error e) {
            progress = previous;
            running.set(false);
            throw e;
        }
        return initial;
    }

    public EventBackfillPort.Progress status() {
        var p = progress;
        if (p != null) return p;
        var loaded = stateStore.load();
        return loaded != null ? loaded : idle();
    }

    private static EventBackfillPort.Progress idle() {
        return new EventBackfillPort.Progress(false, "idle", 0, "尚未运行",
            null, null, 0, 0, null);
    }

    public void stop() {
        cancelled = true;
    }

    // ── 执行 ────────────────────────────────────────────────

    private void run(Options opts) {
        try {
            if (opts.announcements()) {
                runAnnouncements(opts);
            }
            if (!cancelled && opts.news()) {
                runNews(opts);
            }
            finish(cancelled ? "已停止（再次触发可继续）" : "完成");
        } catch (Exception e) {
            LOG.warn("事件回填失败: {}", e.getMessage(), e);
            finish("失败：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            running.set(false);
        }
    }

    private void runAnnouncements(Options opts) throws InterruptedException {
        var dates = new ArrayList<LocalDate>();
        for (LocalDate d = opts.from(); !d.isAfter(opts.to()); d = d.plusDays(1)) {
            if (d.isAfter(MarketTime.today())) break;
            dates.add(d);
        }
        int done = 0;
        for (LocalDate date : dates) {
            if (cancelled) return;
            int page = 1, collected = 0, total = 0;
            while (page <= 300 && !cancelled) {
                CninfoClient.Page p;
                try {
                    p = cninfo.fetchByDatePage(date, page, 30);
                } catch (Exception e) {
                    LOG.warn("公告回填 {} 第 {} 页失败: {}", date, page, e.getMessage());
                    break;
                }
                if (p.items().isEmpty()) break;
                total = p.total();
                for (var a : p.items()) {
                    if (a.secCode() == null || a.secCode().isBlank()) continue;
                    try {
                        announcements.append(a.secCode(), List.of(a), date);
                    } catch (Exception e) {
                        LOG.debug("公告写入失败 {} {}: {}", a.secCode(), date, e.getMessage());
                    }
                    collected++;
                }
                if (total > 0 && collected >= total) break;
                page++;
                Thread.sleep(CNINFO_DELAY_MS);
            }
            done++;
            update(new EventBackfillPort.Progress(true, "announcements",
                dates.isEmpty() ? 100 : (int) (done * 100L / dates.size()),
                date + " 公告 " + collected + " 条", opts.from(), opts.to(),
                done, dates.size(), java.time.Instant.now().toString()));
        }
    }

    private void runNews(Options opts) throws InterruptedException {
        index.ensureLoaded();
        var codes = index.allCnCodes();
        if (codes.isEmpty()) return;
        int n = codes.size();
        // 每次从上次游标继续，避免反复抓前 N 只：5000 只分多批也能逐步铺满。
        int start = stateStore.readNewsCursor(n);
        int take = opts.newsLimit() > 0 ? Math.min(opts.newsLimit(), n) : n;
        int done = 0;
        for (int k = 0; k < take; k++) {
            if (cancelled) return;
            int idx = (start + k) % n;
            String code = codes.get(idx);
            try {
                String name = code;
                var id = index.getIdentity(code);
                if (id != null) name = id.name();
                var articles = news.fetch(code, name, Market.CN);
                if (articles != null && !articles.isEmpty()) {
                    newsCache.append(code, articles, MarketTime.today());
                }
            } catch (Exception e) {
                LOG.debug("新闻回填 {} 失败: {}", code, e.getMessage());
            }
            done++;
            if (done % 20 == 0 || done == take) {
                stateStore.writeNewsCursor((start + done) % n);
                update(new EventBackfillPort.Progress(true, "news", (int) (done * 100L / Math.max(1, take)),
                    code + "（本批 " + done + "/" + take + "，全市场游标 "
                        + ((start + done) % n) + "/" + n + "）",
                    opts.from(), opts.to(), done, take,
                    java.time.Instant.now().toString()));
            }
            Thread.sleep(NEWS_DELAY_MS);
        }
        stateStore.writeNewsCursor((start + take) % n);
    }

    private void finish(String message) {
        var p = progress;
        var done = new EventBackfillPort.Progress(false, p == null ? "idle" : p.phase(), 100, message,
            p == null ? null : p.from(), p == null ? null : p.to(),
            p == null ? 0 : p.done(), p == null ? 0 : p.total(),
            java.time.Instant.now().toString());
        update(done);
    }

    // ── 进度落盘 ────────────────────────────────────────────

    private void update(Progress p) {
        // 先落盘再发布：调用方看到新状态时，持久化必须已经完成（temp-dir 清理/重启测试）。
        persist(p);
        progress = p;
    }

    private void persist(Progress p) {
        stateStore.save(p);
    }

}
