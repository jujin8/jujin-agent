package com.jujin.agent.account.service;

import com.jujin.agent.account.port.QuoteLookup;
import com.jujin.agent.account.port.AlertStorePort;
import com.jujin.agent.account.model.Alert;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Simple price alert system. Alerts are checked during scheduled data collection.
 * When triggered, notifications are published via EventBus.
 *
 * <p>存储走 {@link AlertStorePort}：本地是 {@code accounts/<id>/alerts.json}，
 * cloud 是共享 Postgres。本类只保留业务语义（何时触发、触发后怎么改状态），
 * 不再直接读写文件。
 */
public final class AlertService {

    private static final Logger LOG = LoggerFactory.getLogger(AlertService.class);

    /** 旧数据归入的账户（与诊断记忆/自选同一口径）。 */
    public static final String LEGACY_ACCOUNT = "local";

    /** 命中一条预警：**哪个账户的** + 那条预警本身 + 触发时价格（通知/复核要用）。 */
    public record Fired(String accountId, Alert alert, BigDecimal price) {}

    private final AlertStorePort store;

    @Inject
    public AlertService(AlertStorePort store) {
        this.store = store;
    }

    /**
     * 加一条预警。
     *
     * <p><b>accountId 必填</b>：预警是"我的关注"，不是机器级配置。原来是单一全局
     * {@code store/alerts.json}，多账户下 A 设的预警会推给 B。
     */
    public void add(String accountId, String code, String name,
                    BigDecimal targetPrice, String direction) {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("预警缺少股票代码");
        if (targetPrice == null || targetPrice.signum() <= 0) {
            throw new IllegalArgumentException("预警目标价必须大于 0");
        }
        if (!"above".equals(direction) && !"below".equals(direction)) {
            throw new IllegalArgumentException("预警方向必须是 above 或 below");
        }
        requireAccount(accountId);
        store.update(accountId, alerts -> {
            var next = new ArrayList<>(alerts);
            next.add(new Alert(code, name == null || name.isBlank() ? code : name,
                targetPrice, direction, false));
            return next;
        });
    }

    public List<Alert> list(String accountId) {
        return List.copyOf(alertsOf(accountId));
    }

    public void remove(String accountId, String code) {
        requireAccount(accountId);
        store.update(accountId, alerts -> {
            var next = new ArrayList<>(alerts);
            next.removeIf(a -> a.code().equals(code));
            return next;
        });
    }

    /** Check alerts against current quotes. Returns triggered alerts. */
    public List<Fired> check(QuoteLookup quotes) {
        List<Fired> triggered = new ArrayList<>();
        for (String accountId : accounts()) {
            triggered.addAll(checkAccount(accountId, quotes));
        }
        return triggered;
    }

    /** 有预警数据的账户 —— 由存储端口回答（本地目录 / cloud 表）。 */
    public List<String> accounts() {
        return store.accounts();
    }

    private List<Fired> checkAccount(String accountId, QuoteLookup quotes) {
        if (accountId == null || accountId.isBlank()) return List.of();
        List<Fired> triggered = new ArrayList<>();
        store.update(accountId, alerts -> {
            var next = new ArrayList<>(alerts);
            for (int i = 0; i < next.size(); i++) {
                Alert a = next.get(i);
                if (a.triggered()) continue;
                try {
                    BigDecimal price = quotes.latestPrice(a.code());
                    if (price == null) continue;
                    boolean hit = "above".equals(a.direction())
                        ? price.compareTo(a.targetPrice()) >= 0
                        : price.compareTo(a.targetPrice()) <= 0;
                    if (hit) {
                        var triggeredAlert = new Alert(a.code(), a.name(), a.targetPrice(),
                            a.direction(), true);
                        next.set(i, triggeredAlert);
                        triggered.add(new Fired(accountId, triggeredAlert, price));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
                }
            }
            return next;
        });
        return triggered;
    }

    private static void requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("预警必须指定账户（否则 A 的预警会推给 B）");
        }
    }

    /** 某账户的预警列表；存储端口负责账户校验与旧格式兼容。 */
    private List<Alert> alertsOf(String accountId) {
        requireAccount(accountId);
        return new ArrayList<>(store.load(accountId));
    }
}
