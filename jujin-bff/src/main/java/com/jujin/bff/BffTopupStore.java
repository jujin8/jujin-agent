package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/** 充值订单文件存储；accountId+idempotencyKey 创建幂等。 */
final class BffTopupStore implements BffTopupStorePort {

    private final Path file;
    private final Map<String, BffTopup> byId = new LinkedHashMap<>();
    private final Map<String, BffTopup> byKey = new LinkedHashMap<>();

    BffTopupStore(Path file) throws IOException {
        this.file = file;
        load();
    }

    public synchronized BffTopup create(String accountId, BigDecimal amount, String currency,
                                  String idempotencyKey) throws IOException {
        String key = accountId + "\u0000" + idempotencyKey;
        var existing = byKey.get(key);
        if (existing != null) return existing;
        var topup = new BffTopup("topup_" + java.util.UUID.randomUUID(), accountId,
            amount, currency == null ? "CNY" : currency, BffTopup.Status.PENDING,
            idempotencyKey, null, Instant.now(), null);
        byId.put(topup.id(), topup);
        byKey.put(key, topup);
        save();
        return topup;
    }

    public synchronized Optional<BffTopup> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public synchronized BffTopup markPaid(String id, String providerRef) throws IOException {
        var topup = byId.get(id);
        if (topup == null) throw new IllegalArgumentException("充值订单不存在: " + id);
        if (topup.status() == BffTopup.Status.PAID) return topup;
        var paid = new BffTopup(topup.id(), topup.accountId(), topup.amount(),
            topup.currency(), BffTopup.Status.PAID, topup.idempotencyKey(), providerRef,
            topup.createdAt(), Instant.now());
        byId.put(id, paid);
        byKey.put(topup.accountId() + "\u0000" + topup.idempotencyKey(), paid);
        save();
        return paid;
    }

    public synchronized BffTopup markFailed(String id) throws IOException {
        var topup = byId.get(id);
        if (topup == null) throw new IllegalArgumentException("充值订单不存在: " + id);
        if (topup.status() == BffTopup.Status.PAID
                || topup.status() == BffTopup.Status.FAILED) return topup;
        var failed = new BffTopup(topup.id(), topup.accountId(), topup.amount(),
            topup.currency(), BffTopup.Status.FAILED, topup.idempotencyKey(),
            topup.providerRef(), topup.createdAt(), topup.paidAt());
        byId.put(id, failed);
        byKey.put(topup.accountId() + "\u0000" + topup.idempotencyKey(), failed);
        save();
        return failed;
    }

    public synchronized List<BffTopup> list(String accountId, int limit) {
        int n = Math.max(0, Math.min(limit <= 0 ? 20 : limit, byId.size()));
        return byId.values().stream()
            .filter(t -> accountId.equals(t.accountId()))
            .sorted((a, b) -> b.createdAt().compareTo(a.createdAt()))
            .limit(n).toList();
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) return;
        var props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        }
        int count = Integer.parseInt(props.getProperty("topups", "0"));
        for (int i = 0; i < count; i++) {
            String p = "topup." + i + ".";
            String id = props.getProperty(p + "id");
            if (id == null || id.isBlank()) continue;
            var topup = new BffTopup(id, props.getProperty(p + "accountId"),
                new BigDecimal(props.getProperty(p + "amount", "0")),
                props.getProperty(p + "currency", "CNY"),
                BffTopup.Status.valueOf(props.getProperty(p + "status", "PENDING")),
                props.getProperty(p + "idempotencyKey", ""),
                props.getProperty(p + "providerRef"),
                Instant.parse(props.getProperty(p + "createdAt")),
                props.getProperty(p + "paidAt") == null ? null
                    : Instant.parse(props.getProperty(p + "paidAt")));
            byId.put(topup.id(), topup);
            byKey.put(topup.accountId() + "\u0000" + topup.idempotencyKey(), topup);
        }
    }

    private void save() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        var props = new Properties();
        props.setProperty("topups", Integer.toString(byId.size()));
        int i = 0;
        for (var t : byId.values()) {
            String p = "topup." + i + ".";
            props.setProperty(p + "id", t.id());
            props.setProperty(p + "accountId", t.accountId());
            props.setProperty(p + "amount", t.amount().toPlainString());
            props.setProperty(p + "currency", t.currency());
            props.setProperty(p + "status", t.status().name());
            props.setProperty(p + "idempotencyKey", t.idempotencyKey());
            if (t.providerRef() != null) props.setProperty(p + "providerRef", t.providerRef());
            props.setProperty(p + "createdAt", t.createdAt().toString());
            if (t.paidAt() != null) props.setProperty(p + "paidAt", t.paidAt().toString());
            i++;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            props.store(w, "jujin-bff topups");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
