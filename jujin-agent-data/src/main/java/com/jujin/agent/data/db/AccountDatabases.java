package com.jujin.agent.data.db;

import com.jujin.agent.data.StoragePaths;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * **账户私有库**解析器 —— 每个 accountId 一个 {@code store/accounts/<id>/account.db}。
 *
 * <p><b>为什么私有数据要独立成库（而不是加一列 account_id 了事）</b>：
 * <ol>
 *   <li><b>备份策略不同</b>：公开库（行情/财务/因子）可以整体重采，丢了能重建；
 *       账户库（决策账本/归因/组合/画像）**不可重建** —— 混在一起就没法分开备份</li>
 *   <li><b>可替换性</b>：换数据源要重建公开库，不该碰到用户资产</li>
 *   <li><b>隔离</b>：多账户时各库可独立迁移/导出/删除；一级目录就能看清"谁的数据在哪"</li>
 * </ol>
 *
 * <p><b>为什么不把 3.2GB 的公开数据搬来搬去</b>：搬迁只有成本没有收益。
 * 所以本类只管"私有那一半"，公开库保持原位。
 *
 * <p><b>为什么同时保留 account_id 列</b>：分库解决"文件边界"，account_id 解决
 * "迁移/合并/跨库查询时的身份"。两者不是替代关系 —— 分库后若没有列，
 * 一旦有人把库合并或导出，身份就又丢了。
 *
 * <p>参考 cindy 的做法：accountId 贯穿每一层（`selectAccount(loginTicket, accountId)`），
 * 而不是靠"文件恰好放在哪个目录"来隐式表达归属。
 */
public final class AccountDatabases {

    private static final Logger LOG = LoggerFactory.getLogger(AccountDatabases.class);

    /** 账户库文件名。 */
    public static final String DB_FILE = "account.db";

    private final Path appDir;
    private final Map<String, Database> open = new ConcurrentHashMap<>();

    @Inject
    public AccountDatabases(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path appDir) {
        this.appDir = appDir;
    }

    /**
     * 取某账户的库（首次访问时创建目录与库文件）。
     *
     * <p>惰性打开：不预先为所有账户建库 —— 只诊断过一个账户的人不该在磁盘上留下空库。
     */
    public Database forAccount(String accountId) {
        if (!StoragePaths.isValidAccountId(accountId)) {
            throw new IllegalArgumentException("accountId 非法: " + accountId);
        }
        return open.computeIfAbsent(accountId, id -> {
            Path file = appDir.resolve(StoragePaths.accountPath(id, DB_FILE));
            try {
                // 目录必须先建好：sqlite 的 pool warm-up 不会替你建父目录，
                // 失败信息是 "Failed to warm up connection pool"（看不出是缺目录）
                java.nio.file.Files.createDirectories(file.getParent());
                LOG.info("打开账户私有库: {}", file);
                return Database.create(PoolConfig.defaults(
                    StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, ""));
            } catch (java.io.IOException e) {
                throw new IllegalStateException("无法创建账户库目录 " + file.getParent()
                    + ": " + e.getMessage(), e);
            } catch (RuntimeException e) {
                throw new IllegalStateException("无法打开账户库 " + file + ": " + e.getMessage(), e);
            }
        });
    }

    /** 已打开的账户（观测用）。 */
    public java.util.Set<String> openedAccounts() {
        return java.util.Set.copyOf(open.keySet());
    }

    public void close() {
        open.values().forEach(db -> {
            try {
                db.close();
            } catch (Exception e) {
                LOG.debug("关闭账户库失败: {}", e.getMessage());
            }
        });
        open.clear();
    }
}
