package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/** 账单存储：以 sessionId+turnId 幂等，BFF 只记录 Agent 已计量的金额与状态。 */
final class BffBillStore implements BffBillStorePort {

    private final Path file;
    private final Map<String, BffBill> byId = new LinkedHashMap<>();
    private final Map<String, BffBill> byTurn = new LinkedHashMap<>();

    BffBillStore(Path file) throws IOException {
        this.file = file;
        load();
    }

    public synchronized BffBill create(String userId, String accountId, String sessionId, String turnId,
                                BigDecimal amount, String currency) throws IOException {
        String key = turnKey(sessionId, turnId);
        var existing = byTurn.get(key);
        if (existing != null) return existing;
        var bill = new BffBill("bill_" + java.util.UUID.randomUUID(), userId, accountId, sessionId,
            turnId, amount, currency == null ? "CNY" : currency, BffBill.Status.PENDING,
            Instant.now(), null, 0, null, "");
        byId.put(bill.id(), bill);
        byTurn.put(key, bill);
        save();
        return bill;
    }

    public synchronized Optional<BffBill> find(String sessionId, String turnId) {
        return Optional.ofNullable(byTurn.get(turnKey(sessionId, turnId)));
    }

    public synchronized Optional<BffBill> findById(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    public synchronized BffBill markRefunded(String id) throws IOException {
        var bill = byId.get(id);
        if (bill == null) throw new IllegalArgumentException("账单不存在: " + id);
        if (bill.status() == BffBill.Status.REFUNDED) return bill;
        var refunded = new BffBill(bill.id(), bill.userId(), bill.accountId(), bill.sessionId(),
            bill.turnId(), bill.amount(), bill.currency(), BffBill.Status.REFUNDED,
            bill.createdAt(), Instant.now(), bill.attempts(), bill.nextAttemptAt(), bill.lastError());
        byId.put(id, refunded);
        byTurn.put(turnKey(bill.sessionId(), bill.turnId()), refunded);
        save();
        return refunded;
    }

    public synchronized BffBill settle(String id) throws IOException {
        var bill = byId.get(id);
        if (bill == null) throw new IllegalArgumentException("账单不存在: " + id);
        return settleWithAmount(id, bill.amount(), bill.currency());
    }

    public synchronized BffBill settleWithAmount(String id, BigDecimal amount, String currency)
            throws IOException {
        var bill = byId.get(id);
        if (bill == null) throw new IllegalArgumentException("账单不存在: " + id);
        if (bill.status() == BffBill.Status.SETTLED) return bill;
        var settled = new BffBill(bill.id(), bill.userId(), bill.accountId(), bill.sessionId(),
            bill.turnId(), amount, currency == null ? bill.currency() : currency,
            BffBill.Status.SETTLED, bill.createdAt(), Instant.now(), bill.attempts(),
            null, "");
        byId.put(id, settled);
        byTurn.put(turnKey(bill.sessionId(), bill.turnId()), settled);
        save();
        return settled;
    }

    public synchronized BffBill markFailed(String id) throws IOException {
        var bill = byId.get(id);
        if (bill == null) throw new IllegalArgumentException("账单不存在: " + id);
        var failed = new BffBill(bill.id(), bill.userId(), bill.accountId(), bill.sessionId(),
            bill.turnId(), bill.amount(), bill.currency(), BffBill.Status.FAILED,
            bill.createdAt(), Instant.now(), bill.attempts(), null, bill.lastError());
        byId.put(id, failed);
        byTurn.put(turnKey(bill.sessionId(), bill.turnId()), failed);
        save();
        return failed;
    }

    /** 记录一次失败并安排下一次重试；达到 maxAttempts 后转 FAILED。 */
    public synchronized BffBill retryLater(String id, String error, int maxAttempts,
                                    Instant nextAttemptAt) throws IOException {
        var bill = byId.get(id);
        if (bill == null) throw new IllegalArgumentException("账单不存在: " + id);
        int attempts = bill.attempts() + 1;
        BffBill next;
        if (attempts >= Math.max(1, maxAttempts)) {
            next = new BffBill(bill.id(), bill.userId(), bill.accountId(), bill.sessionId(),
                bill.turnId(), bill.amount(), bill.currency(), BffBill.Status.FAILED,
                bill.createdAt(), Instant.now(), attempts, null,
                error == null ? "" : error);
        } else {
            next = new BffBill(bill.id(), bill.userId(), bill.accountId(), bill.sessionId(),
                bill.turnId(), bill.amount(), bill.currency(), BffBill.Status.PENDING,
                bill.createdAt(), bill.settledAt(), attempts, nextAttemptAt,
                error == null ? "" : error);
        }
        byId.put(id, next);
        byTurn.put(turnKey(bill.sessionId(), bill.turnId()), next);
        save();
        return next;
    }

    public synchronized List<BffBill> pendingDue(Instant now, int limit) {
        return byId.values().stream()
            .filter(b -> b.status() == BffBill.Status.PENDING)
            .filter(b -> b.nextAttemptAt() == null || !b.nextAttemptAt().isAfter(now))
            .sorted(Comparator.comparing(BffBill::createdAt))
            .limit(Math.max(1, limit))
            .toList();
    }

    public synchronized List<BffBill> pendingDue(String accountId, Instant now, int limit) {
        return pendingDue(now, Integer.MAX_VALUE).stream()
            .filter(b -> accountId.equals(b.accountId()))
            .limit(Math.max(1, limit))
            .toList();
    }

    public synchronized List<BffBill> pending(String accountId) {
        return byId.values().stream()
            .filter(b -> accountId.equals(b.accountId()))
            .filter(b -> b.status() == BffBill.Status.PENDING)
            .toList();
    }

    public synchronized List<BffBill> list(String accountId, int limit) {
        int n = Math.max(0, Math.min(limit <= 0 ? 50 : limit, byId.size()));
        return byId.values().stream()
            .filter(b -> accountId.equals(b.accountId()))
            .sorted(Comparator.comparing(BffBill::createdAt).reversed())
            .limit(n).toList();
    }

    private static String turnKey(String sessionId, String turnId) {
        return sessionId + "\u0000" + turnId;
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) return;
        var props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        }
        int count = Integer.parseInt(props.getProperty("bills", "0"));
        for (int i = 0; i < count; i++) {
            String p = "bill." + i + ".";
            String id = props.getProperty(p + "id");
            if (id == null || id.isBlank()) continue;
            var bill = new BffBill(id, props.getProperty(p + "userId"),
                props.getProperty(p + "accountId"),
                props.getProperty(p + "sessionId"), props.getProperty(p + "turnId"),
                new BigDecimal(props.getProperty(p + "amount", "0")),
                props.getProperty(p + "currency", "CNY"),
                BffBill.Status.valueOf(props.getProperty(p + "status", "PENDING")),
                Instant.parse(props.getProperty(p + "createdAt")),
                props.getProperty(p + "settledAt") == null ? null
                    : Instant.parse(props.getProperty(p + "settledAt")),
                Integer.parseInt(props.getProperty(p + "attempts", "0")),
                props.getProperty(p + "nextAttemptAt") == null ? null
                    : Instant.parse(props.getProperty(p + "nextAttemptAt")),
                props.getProperty(p + "lastError", ""));
            byId.put(bill.id(), bill);
            byTurn.put(turnKey(bill.sessionId(), bill.turnId()), bill);
        }
    }

    private void save() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        var props = new Properties();
        props.setProperty("bills", Integer.toString(byId.size()));
        int i = 0;
        for (var b : byId.values()) {
            String p = "bill." + i + ".";
            props.setProperty(p + "id", b.id());
            props.setProperty(p + "userId", b.userId());
            props.setProperty(p + "accountId", b.accountId());
            props.setProperty(p + "sessionId", b.sessionId());
            props.setProperty(p + "turnId", b.turnId());
            props.setProperty(p + "amount", b.amount().toPlainString());
            props.setProperty(p + "currency", b.currency());
            props.setProperty(p + "status", b.status().name());
            props.setProperty(p + "createdAt", b.createdAt().toString());
            if (b.settledAt() != null) props.setProperty(p + "settledAt", b.settledAt().toString());
            props.setProperty(p + "attempts", Integer.toString(b.attempts()));
            if (b.nextAttemptAt() != null) {
                props.setProperty(p + "nextAttemptAt", b.nextAttemptAt().toString());
            }
            props.setProperty(p + "lastError", b.lastError() == null ? "" : b.lastError());
            i++;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            props.store(w, "jujin-bff bills");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
