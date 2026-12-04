package com.jujin.agent.assess.store;

import com.jujin.agent.assess.core.KEY;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 诊断记忆的**账户路由** —— 一处记忆属于哪个账户，由它回答。
 *
 * <p>存储本身走 {@link DiagnosisMemoryStore}：本地实现落在
 * {@code accounts/<id>/diagnosis/memory/}，cloud 实现落在共享 Postgres。
 * 本类只按账户缓存 {@link DiagnosisMemory} 实例，业务规则（TTL、轮转、反思）
 * 仍在 {@link DiagnosisMemory} 里，两种存储共用同一份逻辑。
 */
public final class DiagnosisMemories {

    /** 旧数据归入的账户（与自选/组合迁移同一口径）。 */
    public static final String LEGACY_ACCOUNT = "local";

    private final DiagnosisMemoryStore store;
    private final int maxEntries;
    private final Clock clock;
    private final Map<String, DiagnosisMemory> byAccount = new ConcurrentHashMap<>();

    @Inject
    public DiagnosisMemories(DiagnosisMemoryStore store,
                             @Symbol("${MEMORY_MAX_ENTRIES:50}") int maxEntries,
                             Clock clock) {
        this.store = store;
        this.maxEntries = maxEntries;
        this.clock = clock;
    }

    /** 测试/旧调用便捷构造：直接使用本地文件实现。 */
    public DiagnosisMemories(Path home, int maxEntries, Clock clock) {
        this(new FileDiagnosisMemoryStore(home, clock), maxEntries, clock);
    }

    /** 某账户的记忆。第一次访问时由存储端口建目录/载入。 */
    public DiagnosisMemory forAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            // 宁可响亮失败：静默回落到 local 会让"串味"以另一种形式回来
            throw new IllegalArgumentException(
                "诊断记忆必须指定账户（没有 accountId 就无法回答这条经验属于谁）");
        }
        return byAccount.computeIfAbsent(accountId,
            id -> new DiagnosisMemory(store.forAccount(id), maxEntries, clock));
    }

    /** 管线内的捷径：账户就写在 FlowContext 里（{@code runGraph} 入口已归一化）。 */
    public DiagnosisMemory of(FlowContext ctx) {
        return forAccount(ctx.getAs(KEY.ACCOUNT_ID));
    }

    /** 有记忆的账户（定时复盘逐账户遍历；由存储端口回答）。 */
    public List<String> accounts() {
        return store.accounts();
    }
}
