package com.jujin.agent.watch;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.account.service.AlertService;
import com.jujin.agent.account.port.WatchlistPort;
import com.jujin.agent.market.client.CninfoClient;
import com.jujin.agent.market.client.FundFlowClient;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.client.WebhookClient;
import com.jujin.agent.market.event.NotifyEvent;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 内部盯盘事件源扫描器。
 *
 * <p>数据源：
 * <ul>
 *   <li>价格：{@link AlertService} 的阈值预警（原有能力，改为更频繁的扫描）；</li>
 *   <li>公告/财报：巨潮 {@link CninfoClient}（只 A 股；标题含财报关键词归 EARNINGS）；</li>
 *   <li>资金流：东财 {@link FundFlowClient} 主力净流入，超过阈值才产生事件。</li>
 * </ul>
 *
 * <p>事件是**线索**，不是结论：扫描器只做结构化提取和阈值判断，不在这里调用 LLM。
 * 真正的只读复核由 {@link WatchService} 合并后异步执行。
 */
public final class WatchScanner {

    private static final Logger LOG = LoggerFactory.getLogger(WatchScanner.class);
    private static final int MAX_NEW_PER_SCAN = 3;

    private final AccountDirectoryPort accounts;
    private final WatchlistPort watchlist;
    private final AlertService alerts;
    private final LatestQuotePort quotes;
    private final CninfoClient cninfo;
    private final FundFlowClient fundFlows;
    private final WatchService watch;
    private final EventBus bus;
    private final WebhookClient webhook;
    private final Clock clock;
    private final double minFundFlowYi;
    private final int announcementLookbackDays;

    @Inject
    public WatchScanner(AccountDirectoryPort accounts, WatchlistPort watchlist,
                        AlertService alerts, LatestQuotePort quotes,
                        CninfoClient cninfo, FundFlowClient fundFlows,
                        WatchService watch, EventBus bus, WebhookClient webhook, Clock clock,
                        @Symbol("${agent.watch.fund-flow.min-yi:1.0}") double minFundFlowYi,
                        @Symbol("${agent.watch.announcement.lookback-days:1}")
                        int announcementLookbackDays) {
        this.accounts = accounts;
        this.watchlist = watchlist;
        this.alerts = alerts;
        this.quotes = quotes;
        this.cninfo = cninfo;
        this.fundFlows = fundFlows;
        this.watch = watch;
        this.bus = bus;
        this.webhook = webhook;
        this.clock = clock == null ? Clock.system(MarketTime.CN_ZONE) : clock;
        this.minFundFlowYi = Math.max(0, minFundFlowYi);
        this.announcementLookbackDays = Math.max(0, announcementLookbackDays);
    }

    /** 一次完整扫描；每个数据源失败互不影响。 */
    public void scan() {
        // 重启后从事件流恢复未复核 pending；watch 允许为 null（纯扫描测试/装配）。
        if (watch != null) {
            try {
                watch.resumePending();
            } catch (RuntimeException e) {
                LOG.warn("[watch] 恢复 pending 失败: {}", e.getMessage());
            }
        }
        scanPriceAlerts();
        for (var account : accounts.list()) {
            scanAnnouncements(account);
            scanFundFlows(account);
        }
    }

    /**
     * 价格预警：沿用原来的报价查询与通知，但把命中同时送进盯盘事件流。
     *
     * <p>collect 与 watch 任务都调用它 —— AlertService 命中后会移除该预警，
     * 所以重复调用不会重复触发；事件 ID 再做一层幂等。
     */
    public void scanPriceAlerts() {
        try {
            var triggered = alerts.check(code -> {
                try {
                    var q = quotes.latest(com.jujin.agent.storage.StockIdentity.of(
                        code, Market.detect(code)));
                    return q == null ? null : q.curPrice();
                } catch (java.io.IOException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    return null;
                }
            });
            for (var fired : triggered) {
                var a = fired.alert();
                boolean fresh = watch.ingest(WatchEvent.price(fired, clock.instant()));
                if (!fresh) continue;
                bus.publishEvent(new NotifyEvent.PriceAlert(fired.accountId(), a.code(), a.name(), a.direction(),
                    a.targetPrice(), "预警[" + fired.accountId() + "]: " + a.name()
                        + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice()));
                webhook.send("价格预警[" + fired.accountId() + "]: " + a.name()
                    + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice());
            }
        } catch (RuntimeException e) {
            LOG.warn("[watch] 价格预警扫描失败: {}", e.getMessage());
        }
    }

    private void scanAnnouncements(AccountContext account) {
        int emitted = 0;
        LocalDate since = LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai")))
            .minusDays(announcementLookbackDays);
        for (String code : watchlist.load(account.accountId(), Market.CN)) {
            if (emitted >= MAX_NEW_PER_SCAN) return;
            try {
                var list = cninfo.fetch(code, 5);
                for (var a : list) {
                    if (a.date() == null || a.date().isBefore(since)) continue;
                    if (a.title() == null || a.title().isBlank()) continue;
                    if (watch.ingest(WatchEvent.announcement(account.accountId(), a,
                            clock.instant()))) {
                        emitted++;
                    }
                    if (emitted >= MAX_NEW_PER_SCAN) break;
                }
            } catch (Exception e) {
                LOG.debug("[watch] 公告扫描失败 {}: {}", code, e.getMessage());
            }
        }
    }

    private void scanFundFlows(AccountContext account) {
        if (!tradingHours()) return;
        int emitted = 0;
        for (String code : watchlist.load(account.accountId(), Market.CN)) {
            if (emitted >= MAX_NEW_PER_SCAN) return;
            try {
                var data = fundFlows.fetch(code);
                if (data == null || data.mainFlow() == null) continue;
                if (data.mainFlow().abs().compareTo(BigDecimal.valueOf(minFundFlowYi)) < 0) {
                    continue;
                }
                if (watch.ingest(WatchEvent.fundFlow(account.accountId(), data,
                        clock.instant()))) {
                    emitted++;
                }
            } catch (RuntimeException e) {
                LOG.debug("[watch] 资金流扫描失败 {}: {}", code, e.getMessage());
            }
        }
    }

    /** 资金流只在工作日 09:30–15:05 扫描；公告不受此限制。 */
    boolean tradingHours() {
        var now = java.time.ZonedDateTime.now(clock).withZoneSameInstant(
            ZoneId.of("Asia/Shanghai"));
        var day = now.getDayOfWeek();
        if (day == java.time.DayOfWeek.SATURDAY || day == java.time.DayOfWeek.SUNDAY) {
            return false;
        }
        var t = now.toLocalTime();
        boolean morning = !t.isBefore(LocalTime.of(9, 30)) && t.isBefore(LocalTime.of(11, 30));
        boolean afternoon = !t.isBefore(LocalTime.of(13, 0)) && !t.isAfter(LocalTime.of(15, 5));
        return morning || afternoon;
    }
}
