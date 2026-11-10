package com.jujin.agent.assess.store;

import com.jujin.agent.assess.store.DiagnosisMemories;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 诊断记忆的**账户路由** —— 一处记忆属于哪个账户，由它回答。
 *
 * <h2>为什么要有这一层</h2>
 * `DiagnosisMemory` 原来是全容器唯一一份，落盘在 `store/diagnosis/memory/` —— **没有账户维度**。
 * 后果不是"不好看"：A 账户的诊断会成为 B 账户 prompt 里的"上次分析"，
 * 而 B 的反思还会写回同一条记录。多账户下这是**互相污染判断**。
 *
 * <p>现在账户维度由目录承载：`accounts/<id>/diagnosis/memory/`。
 * 本类只做三件事：按账户开出（并缓存）一份 `DiagnosisMemory`、一次性迁移旧数据、
 * 列出"有记忆的账户"（定时复盘要遍历它们）。
 *
 * <h2>旧数据搬到哪</h2>
 * 搬进 `local` 账户 —— 与自选、组合的迁移口径一致（`WatchlistStore`/`PortfolioService`）。
 * 旧数据本来就没有账户信息，机器级迁移只能选一个确定答案；选 `local` 是因为
 * 那是单用户安装的默认账户，也是原有调用方默认落在的地方。
 */
public final class DiagnosisMemories {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemories.class);

    /** 旧数据归入的账户（与自选/组合迁移同一口径）。 */
    public static final String LEGACY_ACCOUNT = "local";

    private final Path home;
    private final int maxEntries;
    private final Clock clock;
    private final Map<String, DiagnosisMemory> byAccount = new ConcurrentHashMap<>();
    private final AtomicBoolean migrated = new AtomicBoolean();

    @Inject
    public DiagnosisMemories(@Inject("homeDir") Path home,
                             @Symbol("${MEMORY_MAX_ENTRIES:50}") int maxEntries,
                             Clock clock) {
        this.home = home;
        this.maxEntries = maxEntries;
        this.clock = clock;
        migrateLegacyOnce();
    }

    /** 某账户的记忆。第一次访问时建目录并载入。 */
    public DiagnosisMemory forAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            // 宁可响亮失败：静默回落到 local 会让"串味"以另一种形式回来
            throw new IllegalArgumentException(
                "诊断记忆必须指定账户（没有 accountId 就无法回答这条经验属于谁）");
        }
        return byAccount.computeIfAbsent(accountId, this::open);
    }

    /** 管线内的捷径：账户就写在 FlowContext 里（{@code runGraph} 入口已归一化）。 */
    public DiagnosisMemory of(FlowContext ctx) {
        return forAccount(ctx.getAs(KEY.ACCOUNT_ID));
    }

    /** 有记忆目录的账户（定时复盘逐账户遍历；目录即事实，不做额外索引）。 */
    public List<String> accounts() {
        Path root = home.resolve(StoragePaths.ACCOUNTS_DIR);
        List<String> out = new ArrayList<>();
        if (!Files.isDirectory(root)) return out;
        try (var s = Files.list(root)) {
            s.filter(Files::isDirectory)
                .filter(p -> StoragePaths.isValidAccountId(p.getFileName().toString()))
                .forEach(p -> out.add(p.getFileName().toString()));
        } catch (IOException e) {
            LOG.warn("[memory] 列账户目录失败 {}：{}", root, e.getMessage());
        }
        out.sort(String::compareTo);
        return out;
    }

    private DiagnosisMemory open(String accountId) {
        var dir = home.resolve(StoragePaths.accountDiagnosisMemory(accountId));
        var memories = new DiagnosisMemory(dir, maxEntries, clock);
        memories.migrateFromMarketMemory(home);   // 更老的位置：market/memory
        return memories;
    }

    /**
     * 把全局的 {@code store/diagnosis/memory} 搬进 {@code local} 账户，**只做一次**。
     *
     * <p>条件与 {@code WatchlistStore} 一致：目标已有数据就不动（宁可不迁，也不要覆盖）；
     * 搬完删掉旧目录，避免下次启动重复判断。
     */
    private void migrateLegacyOnce() {
        if (!migrated.compareAndSet(false, true)) return;
        Path legacy = home.resolve(StoragePaths.STORE_DIAGNOSIS_MEMORY);
        if (!Files.isDirectory(legacy)) return;
        Path target = home.resolve(StoragePaths.accountDiagnosisMemory(LEGACY_ACCOUNT));
        try {
            if (Files.isDirectory(target) && Files.list(target).findAny().isPresent()) {
                LOG.info("[memory] {} 已有账户数据，跳过旧记忆迁移（旧目录保留：{}）", target, legacy);
                return;
            }
            Files.createDirectories(target);
            int moved = 0;
            try (var files = Files.list(legacy)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    if (!f.getFileName().toString().endsWith(".json")) continue;
                    Path dest = target.resolve(f.getFileName());
                    if (Files.exists(dest)) continue;           // 不覆盖
                    Files.move(f, dest);
                    moved++;
                }
            }
            LOG.info("[memory] 旧诊断记忆迁移 {} 个文件：{} → {}（归入 {} 账户）",
                moved, legacy, target, LEGACY_ACCOUNT);
            // 只在搬空后删目录：留着空目录会让人以为还有数据
            try (var rest = Files.list(legacy)) {
                if (rest.findAny().isEmpty()) Files.delete(legacy);
            }
        } catch (IOException e) {
            LOG.warn("[memory] 旧诊断记忆迁移失败（不影响新位置使用）：{}", e.getMessage());
        }
    }
}
