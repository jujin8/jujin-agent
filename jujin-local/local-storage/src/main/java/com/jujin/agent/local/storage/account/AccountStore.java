package com.jujin.agent.local.storage.account;

import com.jujin.agent.account.port.AccountDirectoryPort;
import com.jujin.agent.config.AtomicFile;

import com.jujin.agent.config.StoreFormat;

import com.jujin.agent.config.StoragePaths;

import com.jujin.agent.storage.Market;

import com.jujin.agent.storage.AccountContext;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 账户目录 —— {@code accounts.json}：账户列表 + 当前账户。
 *
 * <p>设计要点（与"多账户 ≠ 多用户"一致）：
 * <ul>
 *   <li><b>首装种一个 {@code local}</b>：无登录也能直接用，TUI 与本地浏览器共享它。</li>
 *   <li><b>当前账户持久化</b>：切换后重启仍停在同一账户，否则每次启动都要重选。</li>
 *   <li><b>{@code operatorId} 恒为 null</b>：本地不伪造身份；上云时由身份层填充。</li>
 *   <li><b>不做权限校验</b>：账户切换是"换数据视角"，不是"提权"。</li>
 * </ul>
 *
 * <p>文件格式（{@code ~/.jujin-agent/accounts.json}）：
 * <pre>{@code
 * { "v": 1, "current": "local",
 *   "accounts": [ {"id":"local","name":"本地账户","defaultMarket":"CN"} ] }
 * }</pre>
 */
public final class AccountStore implements AccountDirectoryPort {

    private static final Logger LOG = LoggerFactory.getLogger(AccountStore.class);

    /** 文件格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    private final Path file;
    private final Object ioLock = new Object();

    private final List<AccountContext> accounts = new ArrayList<>();
    private String currentId = AccountContext.LOCAL_ID;
    /** 缓存当前上下文，避免每次取用都读盘/加锁。 */
    private volatile AccountContext current;

    public AccountStore(@Inject("homeDir") Path baseDir) {
        this.file = baseDir.resolve(StoragePaths.ACCOUNTS_FILE);
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            LOG.error("无法创建账户目录 {}", file.getParent(), e);
        }
        load();
    }

    /** 全部账户（按创建顺序）。 */
    @Override
    public List<AccountContext> list() {
        synchronized (ioLock) {
            return List.copyOf(accounts);
        }
    }

    /** 当前账户（永不返回 null：文件损坏/为空时回落到 local 并自愈）。 */
    public AccountContext current() {
        AccountContext c = current;
        if (c != null) return c;
        synchronized (ioLock) {
            if (current == null) current = resolveCurrentLocked();
            return current;
        }
    }

    /**
     * 当前账户 id — 只要 id 的调用点用这个，别写 {@code current().accountId()}。
     *
     * <p>两种写法结果完全相同，但后者让每个存储/handler 都多知道一层
     * {@link AccountContext} 的形状；而且一串表达式里调两次 {@code current()}
     * 读到的是两次快照（账户恰好在这之间切换时，同一行代码里两个 id 会不一致）。
     */
    public String currentId() {
        return current().accountId();
    }

    /** 按 id 查找。 */
    @Override
    public Optional<AccountContext> find(String accountId) {
        if (!StoragePaths.isValidAccountId(accountId)) return Optional.empty();
        synchronized (ioLock) {
            return accounts.stream().filter(a -> a.accountId().equals(accountId)).findFirst();
        }
    }

    /**
     * 切换当前账户并持久化。
     *
     * @throws IllegalArgumentException 账户不存在或 id 非法
     */
    public AccountContext switchTo(String accountId) {
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException("accountId 非法: " + accountId);
        }
        synchronized (ioLock) {
            var target = accounts.stream()
                .filter(a -> a.accountId().equals(accountId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("账户不存在: " + accountId));
            String previousId = currentId;
            AccountContext previous = current;
            currentId = target.accountId();
            current = target;
            try {
                saveLocked();
            } catch (RuntimeException e) {
                currentId = previousId;
                current = previous;
                throw e;
            }
            LOG.info("已切换账户: {} ({})", target.accountName(), target.accountId());
            return target;
        }
    }

    /**
     * 新建账户（同 id 已存在则直接返回既有，幂等）。
     *
     * @param accountId 账户 id（字母/数字/下划线/连字符）
     * @param name      展示名（为空则用 id）
     */
    public AccountContext create(String accountId, String name, Market defaultMarket) {
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException("accountId 非法: " + accountId);
        }
        synchronized (ioLock) {
            var existing = accounts.stream()
                .filter(a -> a.accountId().equals(accountId)).findFirst();
            if (existing.isPresent()) return existing.get();

            var created = new AccountContext(accountId,
                name == null || name.isBlank() ? accountId : name,
                null,
                defaultMarket == null ? Market.CN : defaultMarket);
            accounts.add(created);
            try {
                saveLocked();
            } catch (RuntimeException e) {
                accounts.remove(created);
                throw e;
            }
            LOG.info("已创建账户: {} ({})", created.accountName(), created.accountId());
            return created;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 持久化
    // ═══════════════════════════════════════════════════════════

    private void load() {
        synchronized (ioLock) {
            if (!Files.exists(file)) {
                seedLocked();
                return;
            }
            try {
                var obj = JsonUtils.parseObject(Files.readString(file));
                StoreFormat.readVersion(obj); // 版本记录（旧文件无 v 视为 v1）
                String cur = obj.getString("current");
                currentId = StoragePaths.isValidAccountId(cur) ? cur : AccountContext.LOCAL_ID;
                JsonArray arr = obj.getArray("accounts");
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) {
                        var a = arr.getObject(i);
                        String id = a.getString("id");
                        if (!StoragePaths.isValidAccountId(id)) {
                            LOG.warn("accounts.json 跳过非法账户 id: {}", id);
                            continue;
                        }
                        accounts.add(new AccountContext(id,
                            a.getString("name") == null ? id : a.getString("name"),
                            a.getString("operatorId"),
                            parseMarket(a.getString("defaultMarket"))));
                    }
                }
                if (accounts.isEmpty()) seedLocked();
            } catch (Exception e) {
                // 先在旁边留一份损坏原文件，再按单 local 账户启动/重写，
                // 避免 seedLocked() 的 saveLocked 把唯一副本直接覆盖掉。
                Path corruptBackup = file.resolveSibling(file.getFileName() + ".corrupt-"
                    + System.currentTimeMillis() + ".json");
                try {
                    Files.copy(file, corruptBackup);
                    LOG.error("accounts.json 无法解析（{}），已按单 local 账户启动；损坏原文件备份到 {}",
                        e.getMessage(), corruptBackup);
                } catch (IOException copyError) {
                    LOG.error("accounts.json 无法解析（{}），备份失败（{}）；仍按单 local 账户启动",
                        e.getMessage(), copyError.getMessage(), e);
                }
                accounts.clear();
                seedLocked();
            }
            current = resolveCurrentLocked();
        }
    }

    /** 首装/自愈：确保至少有一个 local 账户，并把它设为当前。 */
    private void seedLocked() {
        if (accounts.stream().noneMatch(a -> a.accountId().equals(AccountContext.LOCAL_ID))) {
            accounts.add(0, AccountContext.local());
        }
        if (accounts.stream().noneMatch(a -> a.accountId().equals(currentId))) {
            currentId = accounts.get(0).accountId();
        }
        current = resolveCurrentLocked();
        try {
            saveLocked();
        } catch (Exception e) {
            LOG.warn("accounts.json 首次写入失败: {}", e.getMessage());
        }
    }

    private AccountContext resolveCurrentLocked() {
        return accounts.stream()
            .filter(a -> a.accountId().equals(currentId))
            .findFirst()
            .orElseGet(() -> accounts.isEmpty() ? AccountContext.local() : accounts.get(0));
    }

    private void saveLocked() {
        try {
            var m = new java.util.LinkedHashMap<String, Object>();
            StoreFormat.putVersion(m, FORMAT_VERSION);
            m.put("current", currentId);
            m.put("accounts", accounts.stream().map(a -> {
                var e = new java.util.LinkedHashMap<String, Object>();
                e.put("id", a.accountId());
                e.put("name", a.accountName());
                if (a.operatorId() != null) e.put("operatorId", a.operatorId());
                e.put("defaultMarket", a.defaultMarket().name());
                return e;
            }).toList());
            AtomicFile.writeString(file, JsonUtils.toJson(m));
        } catch (IOException e) {
            LOG.error("accounts.json 保存失败 {} —— 本次账户变更未落盘", file, e);
            throw new com.jujin.agent.storage.DataWriteException(
                "accounts:" + file.getFileName(), "账户目录保存失败", e);
        }
    }

    private static Market parseMarket(String s) {
        if (s == null || s.isBlank()) return Market.CN;
        try {
            return Market.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return Market.CN;
        }
    }
}
