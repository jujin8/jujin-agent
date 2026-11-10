package com.jujin.agent.account;

import com.jujin.agent.storage.AtomicFile;

import com.jujin.agent.storage.StoreFormat;



import com.jujin.agent.storage.StoragePaths;


import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Simple price alert system. Alerts are checked during scheduled data collection.
 * When triggered, notifications are published via EventBus.
 */
public final class AlertService {

    private static final Logger LOG = LoggerFactory.getLogger(AlertService.class);

    /** 文件格式版本（见 {@link StoreFormat}），v1 起为对象包装 {@code {"v":1,"alerts":[...]}}；
     *  旧文件为裸数组 {@code [...]}，按 v1 兼容读取。 */
    public static final int FORMAT_VERSION = 1;

    /** 旧数据归入的账户（与诊断记忆/自选同一口径）。 */
    public static final String LEGACY_ACCOUNT = "local";

    public record Alert(String code, String name, BigDecimal targetPrice,
                        String direction, boolean triggered) {}

    /** 命中一条预警：**哪个账户的** + 那条预警本身（通知要发给它的主人）。 */
    public record Fired(String accountId, Alert alert) {}

    /** 账户 → 该账户的预警列表（懒加载，与目录一一对应）。 */
    private final Map<String, List<Alert>> byAccount = new ConcurrentHashMap<>();
    private final Path home;

    public AlertService(@Inject("homeDir") Path baseDir) {
        this.home = baseDir;
        migrateLegacyOnce();
    }

    /**
     * 加一条预警。
     *
     * <p><b>accountId 必填</b>：预警是"我的关注"，不是机器级配置。原来是单一全局
     * {@code store/alerts.json}，多账户下 A 设的预警会推给 B。
     */
    public void add(String accountId, String code, String name,
                    BigDecimal targetPrice, String direction) {
        var alerts = alertsOf(accountId);
        alerts.add(new Alert(code, name, targetPrice, direction, false));
        save(accountId, alerts);
    }

    public List<Alert> list(String accountId) { return List.copyOf(alertsOf(accountId)); }

    public void remove(String accountId, String code) {
        var alerts = alertsOf(accountId);
        alerts.removeIf(a -> a.code().equals(code));
        save(accountId, alerts);
    }

    /** Check alerts against current quotes. Returns triggered alerts. */
    public List<Fired> check(QuoteLookup quotes) {
        List<Fired> triggered = new ArrayList<>();
        for (String accountId : accounts()) {
            triggered.addAll(checkAccount(accountId, quotes));
        }
        return triggered;
    }

    /** 有预警文件的账户 —— 目录即事实（与诊断记忆同一口径）。 */
    public List<String> accounts() {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (var s = Files.list(root)) {
            s.filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .filter(StoragePaths::isValidAccountId)
                .sorted()
                .forEach(out::add);
        } catch (java.io.IOException e) {
            LOG.warn("[alerts] 列账户目录失败：{}", e.getMessage());
        }
        return out;
    }

    private List<Fired> checkAccount(String accountId, QuoteLookup quotes) {
        var alerts = alertsOf(accountId);
        List<Fired> triggered = new ArrayList<>();
        for (Alert a : alerts) {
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
                    alerts.remove(a);
                    alerts.add(triggeredAlert);
                    triggered.add(new Fired(accountId, triggeredAlert));
                }
            } catch (Exception e) {
                LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
            }
        }
        if (!triggered.isEmpty()) save(accountId, alerts);
        return triggered;
    }

    private Path fileOf(String accountId) {
        return home.resolve(StoragePaths.accountAlerts(accountId));
    }

    /** 某账户的预警列表（首次访问时从磁盘载入）。 */
    private List<Alert> alertsOf(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("预警必须指定账户（否则 A 的预警会推给 B）");
        }
        return byAccount.computeIfAbsent(accountId, this::load);
    }

    private List<Alert> load(String accountId) {
        var alerts = new CopyOnWriteArrayList<Alert>();
        Path file = fileOf(accountId);
        if (!Files.exists(file)) return alerts;
        try {
            String json = Files.readString(file);
            // v1+：对象包装 {"v":1,"alerts":[...]}；旧版：裸数组 [...]（v1 兼容）
            JsonArray arr;
            var obj = JsonUtils.parseObject(json);
            if (obj != null && obj.getArray("alerts") != null) {
                arr = obj.getArray("alerts");
            } else {
                arr = JsonUtils.parseArray(json);
            }
            for (int i = 0; i < arr.size(); i++) {
                JsonObject a = arr.getObject(i);
                alerts.add(new Alert(a.getString("code"), a.getString("name"),
                    new BigDecimal(a.getString("target")), a.getString("direction"),
                    Boolean.TRUE.equals(a.get("triggered"))));
            }
        } catch (Exception e) {
            LOG.warn("Failed to load alerts for {}: {}", accountId, e.getMessage());
        }
        return alerts;
    }

    private void save(String accountId, List<Alert> alerts) {
        Path file = fileOf(accountId);
        try {
            Files.createDirectories(file.getParent());
            var list = new ArrayList<Map<String, Object>>();
            for (var a : alerts) {
                list.add(Map.of("code", a.code(), "name", a.name(),
                    "target", a.targetPrice().toString(), "direction", a.direction(),
                    "triggered", a.triggered()));
            }
            var obj = new LinkedHashMap<String, Object>();
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            obj.put("alerts", list);
            AtomicFile.writeString(file, JsonUtils.stringify(obj));
        } catch (IOException e) {
            LOG.warn("[alerts] 保存 {} 失败：{}", accountId, e.getMessage());
        }
    }

    /** 旧位置（全局 store/alerts.json）搬进 local 账户，只做一次；目标已有文件就不动。 */
    private void migrateLegacyOnce() {
        Path legacy = home.resolve(StoragePaths.STORE_ALERTS);
        if (!Files.exists(legacy)) return;
        Path target = fileOf(LEGACY_ACCOUNT);
        try {
            if (Files.exists(target)) {
                LOG.info("[alerts] {} 已存在，跳过旧预警迁移（旧文件保留：{}）", target, legacy);
                return;
            }
            Files.createDirectories(target.getParent());
            Files.move(legacy, target);
            LOG.info("[alerts] 旧预警迁移：{} → {}（归入 {} 账户）", legacy, target, LEGACY_ACCOUNT);
        } catch (IOException e) {
            LOG.warn("[alerts] 旧预警迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }
}
