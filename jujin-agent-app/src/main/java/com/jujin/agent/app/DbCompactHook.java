package com.jujin.agent.app;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * H2 库文件空洞回收 — 应用启动早期(连接池建连之前)对超过阈值的库执行 {@code SHUTDOWN COMPACT}。
 *
 * <p><b>背景:</b> H2 MVStore 对覆盖写/删除<b>不收缩文件</b>。因子预计算的全市场重算
 * 每次以 MERGE 覆盖 687 万行,历次语义版本重算(V4→V5→V6)留下大量不可达页,
 * 库文件可膨胀至逻辑数据的 10 倍以上(实测 27.2G → SHUTDOWN COMPACT 后 2.27G,仅 ~35s)。
 *
 * <p><b>设计:</b>
 * <ul>
 *   <li>在<b>启动早期</b>执行 — 此时连接池尚未建立连接(freeway.db.migration 之前),
 *       SHUTDOWN COMPACT 不会撞上活跃会话;收缩后后续连接直接打开新文件。</li>
 *   <li>仅当文件大小超过阈值(默认 4G,可配 {@code agent.db.compact-threshold-mb})才执行,
 *       正常体量启动零开销。</li>
 *   <li>失败仅告警不阻断启动 — 收缩是磁盘优化,不是正确性依赖。</li>
 *   <li>运行期空洞无法在线回收(H2 限制),由 cleanup 任务检测并提示,下次重启自动收缩。</li>
 * </ul>
 */
public final class DbCompactHook implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(DbCompactHook.class);

    /** 超过该字节数的库文件在启动时执行 compact(默认 4G,可配 agent.db.compact-threshold-mb)。 */
    private final long thresholdBytes;

    public DbCompactHook(long thresholdBytes) {
        this.thresholdBytes = thresholdBytes;
    }

    @Override
    public void start(Container container) {
        // 主库 URL 以配置为准(用户可能在 config.json 覆盖 freeway.db.url),
        // 市场库 URL 固定由 StoragePaths 派生。
        // 凭据同样走配置（与 AppModule.pool 同源；旧实现硬编码 sa/""，改密后 compact 只告警跳过）。
        compactIfNeeded("主库(fundamentals)", ConfigBootstrap.resolve("freeway.db.url"),
            dbUser(), dbPassword());
        compactIfNeeded("市场快照库(market)", MarketDailyStore.jdbcUrl(StoragePaths.ROOT),
            dbUser(), dbPassword());
    }

    private static String dbUser() {
        String v = ConfigBootstrap.resolve("freeway.db.username");
        return v != null && !v.isBlank() ? v : "sa";
    }

    private static String dbPassword() {
        String v = ConfigBootstrap.resolve("freeway.db.password");
        return v != null ? v : "";
    }

    @Override
    public void stop(Container container) {
        // 关闭时序中连接池仍持有连接, SHUTDOWN COMPACT 会使其全部失效,
        // 与 container.close() 冲突 — 故仅在启动时收缩,运行期空洞由下次启动回收。
    }

    /** 阈值判断 + SHUTDOWN COMPACT。包可见以便集成测试直接验证。 */
    void compactIfNeeded(String tag, String url, String username, String password) {
        if (url == null || url.isBlank()) {
            LOG.warn("[db-compact] {} 跳过: 未配置 JDBC URL", tag);
            return;
        }
        Path file = dbFileFromUrl(url);
        if (file == null || !Files.exists(file)) {
            return; // 首次启动,库尚未创建
        }
        long size;
        try {
            size = Files.size(file);
        } catch (Exception e) {
            LOG.warn("[db-compact] {} 读取文件大小失败: {}", tag, e.getMessage());
            return;
        }
        if (size <= thresholdBytes) {
            return; // 未超阈值,无需收缩
        }
        long t0 = System.currentTimeMillis();
        try (Connection conn = DriverManager.getConnection(url + ";DB_CLOSE_ON_EXIT=FALSE", username, password);
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN COMPACT");
            long after = Files.size(file);
            LOG.info("[db-compact] {} 空洞回收: {}MB -> {}MB ({}ms)",
                tag, size / 1048576, after / 1048576, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            // 收缩失败不影响启动: 可能是 AUTO_SERVER 下其他进程正连着库,
            // 或权限/磁盘问题 — 记录后继续,下次启动再试。
            LOG.warn("[db-compact] {} 收缩失败(跳过,下次启动重试): {}", tag, e.getMessage());
        }
    }

    /** 从 JDBC URL 解析库文件路径: {@code jdbc:h2:file:/path/name;params...} → {@code /path/name.mv.db}。 */
    private static Path dbFileFromUrl(String url) {
        final String prefix = "jdbc:h2:file:";
        if (!url.startsWith(prefix)) return null;
        String p = url.substring(prefix.length());
        int semi = p.indexOf(';');
        if (semi >= 0) p = p.substring(0, semi);
        if (p.isBlank()) return null;
        // URL 可能带 file: 前缀或目录形式,仅处理普通文件路径
        Path path = Path.of(p);
        return Path.of(p + ".mv.db");
    }
}
