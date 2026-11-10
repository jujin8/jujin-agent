package com.jujin.agent.storage.memory;

import com.jujin.agent.storage.StoragePaths;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 归属账本的**覆盖率与一致性** —— 新增一处落盘状态必须回答"它属于谁"。
 *
 * <p>这条测试的价值不在断言本身，而在它逼出来的那个动作：加一个 {@code STORE_FOO} 常量
 * 而没在 {@link MemoryCatalog} 登记时，构建会红并**点名**是哪个常量。
 * 没有它，作用域分类会在三个月内退化成一份过期文档。
 */
class MemoryCatalogTest {

    /** 需要回答归属的常量前缀；环境变量与 JDBC 前缀不是"状态"，排除。 */
    private static final List<String> STATE_PREFIXES =
        List.of("STORE_", "MARKET_", "RUNTIME_", "OUTPUTS_", "DB_", "ACCOUNTS_");

    @Test
    void everyStatePathIsClassified() throws Exception {
        List<String> unclassified = MemoryCatalog.unclassified(statePaths());
        assertTrue(unclassified.isEmpty(),
            "这些落盘位置没有登记归属（请在 MemoryCatalog 里补一条，说明 scope 与 owner）："
                + unclassified);
    }

    /** 账户作用域就该住在 accounts/ 下 —— 除了已登记风险的那几处。 */
    @Test
    void accountScopedDomainsLiveUnderAccountsDir() {
        List<String> violations = new ArrayList<>();
        for (var d : MemoryCatalog.ofScope(MemoryScope.ACCOUNT)) {
            if (d.hasRisk()) continue;                      // 现状未分区，已单独登记
            if (d.name().startsWith("legacy.")) continue;   // 迁移源头：只读旧位置，不是现行写入点
            // 账户根目录本身也算"住在 accounts/ 下"
            boolean underAccounts = d.path().equals(StoragePaths.ACCOUNTS_DIR)
                || d.path().startsWith(StoragePaths.ACCOUNTS_DIR + "/");
            if (!underAccounts) {
                violations.add(d.name() + " → " + d.path());
            }
        }
        assertTrue(violations.isEmpty(),
            "标成 ACCOUNT 却没住在 accounts/ 下：" + violations);
    }

    /**
     * 风险登记必须是"应为账户级、现状不是"这一类 —— 并且风险项的路径确实**还不在** accounts/ 下。
     *
     * <p>这是双向棘轮：修好之后路径会变，这条测试立刻红，逼着把 {@code risk} 清空；
     * 反过来，若把 scope 改成 PUBLIC 来"消除不一致"，{@link #accountScopedDomainsLiveUnderAccountsDir}
     * 与这里的 scope 断言会把它拦下。
     */
    @Test
    void riskEntriesDescribeAccountLeaksNotYetFixed() {
        var risks = MemoryCatalog.withRisk();
        // 三处串味 2026-11-11 已分区，risk 应为空；将来再出现"应为账户级但没分区"的，
        // 必须按同一格式登记（scope=ACCOUNT 且路径不在 accounts/ 下）。
        for (var d : risks) {
            assertEquals(MemoryScope.ACCOUNT, d.scope(),
                d.name() + " 的风险登记只描述「应为账户级但未分区」；其它问题不该占用这一栏");
            assertFalse(d.path().startsWith(StoragePaths.ACCOUNTS_DIR + "/"),
                d.name() + " 的路径已经在 accounts/ 下了 —— 说明已修好，请清空 risk");
        }
    }

    /** 一轮内的状态不落盘，所以账本里不该有 TURN 条目（有的话说明它其实该是别的scope）。 */
    @Test
    void nothingOnDiskIsTurnScoped() {
        assertTrue(MemoryCatalog.ofScope(MemoryScope.TURN).isEmpty(),
            "TURN 只活在 FlowContext 里；出现在账本里的说明它落盘了，作用域判错了");
    }

    @Test
    void lookupByPathWorks() {
        assertTrue(MemoryCatalog.ofPath(StoragePaths.STORE_DIAGNOSIS_MEMORY).isPresent());
        assertEquals(MemoryScope.PUBLIC,
            MemoryCatalog.ofPath(StoragePaths.DB_QUOTE).orElseThrow().scope());
        assertTrue(MemoryCatalog.ofPath("nope/not/registered").isEmpty());
    }

    /** 反射取 {@link StoragePaths} 里的状态常量值（测试用）。 */
    private static List<String> statePaths() throws Exception {
        List<String> values = new ArrayList<>();
        for (Field f : StoragePaths.class.getFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType() != String.class) continue;
            if (STATE_PREFIXES.stream().noneMatch(p -> f.getName().startsWith(p))) continue;
            values.add((String) f.get(null));
        }
        assertTrue(values.size() > 20, "只扫到 " + values.size() + " 个常量 —— 这条测试可能失效了");
        return values;
    }
}
