package com.jujin.agent.market.account;

import com.jujin.agent.storage.AtomicFile;

import com.jujin.agent.storage.StoreFormat;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.StockIdentity;

import com.jujin.agent.storage.StoragePaths;

import com.jujin.agent.market.client.TencentQuoteClient;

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

    public record Alert(String code, String name, BigDecimal targetPrice,
                        String direction, boolean triggered) {}

    private final List<Alert> alerts = new CopyOnWriteArrayList<>();
    private final Path file;

    public AlertService(@Inject("homeDir") Path baseDir) {
        this.file = baseDir.resolve(StoragePaths.STORE_ALERTS);
        load();
    }

    public void add(String code, String name, BigDecimal targetPrice, String direction) {
        alerts.add(new Alert(code, name, targetPrice, direction, false));
        save();
    }

    public List<Alert> list() { return List.copyOf(alerts); }

    public void remove(String code) {
        alerts.removeIf(a -> a.code().equals(code));
        save();
    }

    /** Check alerts against current quotes. Returns triggered alerts. */
    public List<Alert> check(TencentQuoteClient quoteClient) {
        List<Alert> triggered = new ArrayList<>();
        var toRemove = new ArrayList<Alert>();
        for (Alert a : alerts) {
            if (a.triggered()) continue;
            try {
                var q = quoteClient.fetchOne(StockIdentity.of(a.code(), Market.detect(a.code())));
                if (q == null || q.curPrice() == null) continue;
                BigDecimal price = q.curPrice();
                boolean hit = "above".equals(a.direction())
                    ? price.compareTo(a.targetPrice()) >= 0
                    : price.compareTo(a.targetPrice()) <= 0;
                if (hit) {
                    var triggeredAlert = new Alert(a.code(), a.name(), a.targetPrice(),
                        a.direction(), true);
                    alerts.remove(a);
                    alerts.add(triggeredAlert);
                    triggered.add(triggeredAlert);
                }
            } catch (Exception e) {
                LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
            }
        }
        if (!triggered.isEmpty()) save();
        return triggered;
    }

    private void load() {
        if (!Files.exists(file)) return;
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
            LOG.warn("Failed to load alerts: {}", e.getMessage());
        }
    }

    private void save() {
        try {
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
        } catch (IOException ignored) {}
    }
}
