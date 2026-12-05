package com.jujin.bff;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * 账户钱包 + 流水，本地 properties 文件实现；金额以 BigDecimal 字符串保存。
 * 单 BFF 实例内串行写入；多副本部署应替换为共享事务存储。
 */
final class BffWalletStore {

    static final class InsufficientFunds extends RuntimeException {
        final BigDecimal balance;
        InsufficientFunds(BigDecimal balance) {
            super("余额不足：当前 " + balance);
            this.balance = balance;
        }
    }

    private static final class Account {
        BigDecimal balance = BigDecimal.ZERO;
        Instant updatedAt = Instant.now();
        final List<BffWalletTransaction> transactions = new ArrayList<>();
        final Map<String, BffWalletTransaction> byReference = new LinkedHashMap<>();
    }

    private final Path file;
    private final Map<String, Account> accounts = new LinkedHashMap<>();

    BffWalletStore(Path file) throws IOException {
        this.file = file;
        load();
    }

    synchronized BffWallet wallet(String accountId) {
        var account = account(accountId);
        return new BffWallet(accountId, "CNY", account.balance, account.updatedAt);
    }

    synchronized BffWalletTransaction credit(String accountId, BigDecimal amount,
                                              String reference) throws IOException {
        return apply(accountId, amount, reference, true);
    }

    synchronized BffWalletTransaction debit(String accountId, BigDecimal amount,
                                             String reference) throws IOException {
        return apply(accountId, amount, reference, false);
    }

    synchronized List<BffWalletTransaction> transactions(String accountId, int limit) {
        var a = account(accountId);
        int n = Math.max(0, Math.min(limit <= 0 ? 50 : limit, a.transactions.size()));
        var out = new ArrayList<BffWalletTransaction>(n);
        for (int i = a.transactions.size() - 1; i >= 0 && out.size() < n; i--) {
            out.add(a.transactions.get(i));
        }
        return out;
    }

    private BffWalletTransaction apply(String accountId, BigDecimal amount, String reference,
                                       boolean credit) throws IOException {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("金额必须大于 0");
        }
        var a = account(accountId);
        if (reference != null && !reference.isBlank()) {
            var previous = a.byReference.get(reference);
            if (previous != null) {
                if (previous.amount().compareTo(amount) != 0) {
                    throw new IllegalArgumentException("reference 已被不同金额使用: " + reference);
                }
                return previous;
            }
        }
        BigDecimal next = credit ? a.balance.add(amount) : a.balance.subtract(amount);
        if (!credit && next.signum() < 0) throw new InsufficientFunds(a.balance);
        a.balance = next;
        a.updatedAt = Instant.now();
        var tx = new BffWalletTransaction("wt_" + UUID.randomUUID(), accountId,
            credit ? "CREDIT" : "DEBIT", amount, "CNY", next,
            reference == null ? "" : reference, a.updatedAt);
        a.transactions.add(tx);
        if (!tx.reference().isBlank()) a.byReference.put(tx.reference(), tx);
        save();
        return tx;
    }

    private Account account(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId 不能为空");
        }
        return accounts.computeIfAbsent(accountId, ignored -> new Account());
    }

    private void load() throws IOException {
        if (!Files.isRegularFile(file)) return;
        var props = new Properties();
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(r);
        }
        int count = Integer.parseInt(props.getProperty("accounts", "0"));
        for (int i = 0; i < count; i++) {
            String enc = props.getProperty("account." + i + ".key", "");
            if (enc.isBlank()) continue;
            String accountId = new String(Base64.getUrlDecoder().decode(enc), StandardCharsets.UTF_8);
            var a = account(accountId);
            a.balance = new BigDecimal(props.getProperty("account." + i + ".balance", "0"));
            a.updatedAt = Instant.parse(props.getProperty("account." + i + ".updatedAt",
                Instant.now().toString()));
            int txCount = Integer.parseInt(props.getProperty("account." + i + ".tx.count", "0"));
            for (int t = 0; t < txCount; t++) {
                String p = "account." + i + ".tx." + t + ".";
                var tx = new BffWalletTransaction(
                    props.getProperty(p + "id"), accountId, props.getProperty(p + "type"),
                    new BigDecimal(props.getProperty(p + "amount", "0")), "CNY",
                    new BigDecimal(props.getProperty(p + "balanceAfter", "0")),
                    props.getProperty(p + "reference", ""),
                    Instant.parse(props.getProperty(p + "createdAt")));
                a.transactions.add(tx);
                if (!tx.reference().isBlank()) a.byReference.put(tx.reference(), tx);
            }
        }
    }

    private void save() throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        var props = new Properties();
        props.setProperty("accounts", Integer.toString(accounts.size()));
        int i = 0;
        for (var e : accounts.entrySet()) {
            var a = e.getValue();
            String prefix = "account." + i + ".";
            props.setProperty(prefix + "key", Base64.getUrlEncoder().withoutPadding()
                .encodeToString(e.getKey().getBytes(StandardCharsets.UTF_8)));
            props.setProperty(prefix + "balance", a.balance.toPlainString());
            props.setProperty(prefix + "updatedAt", a.updatedAt.toString());
            props.setProperty(prefix + "tx.count", Integer.toString(a.transactions.size()));
            for (int t = 0; t < a.transactions.size(); t++) {
                var tx = a.transactions.get(t);
                String tp = prefix + "tx." + t + ".";
                props.setProperty(tp + "id", tx.id());
                props.setProperty(tp + "type", tx.type());
                props.setProperty(tp + "amount", tx.amount().toPlainString());
                props.setProperty(tp + "balanceAfter", tx.balanceAfter().toPlainString());
                props.setProperty(tp + "reference", tx.reference());
                props.setProperty(tp + "createdAt", tx.createdAt().toString());
            }
            i++;
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (var w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            props.store(w, "jujin-bff wallets and transactions");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
