package com.jujin.agent.local.adapters.memory;

import com.jujin.agent.storage.memory.AgentMemoryStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 检索质量验收：沿用那份 24 条标注语料与查询集。
 *
 * <p>修复前（纯二元组、命中即相关）R@5 = 0.56 / P@5 = 0.50：
 * "亏多少要走"召回 0 条（库里有"亏损 8% 无条件离场"）、"用户说过什么"按新旧返回 5 条
 * （看起来像检索成功）、"5%" 把 15% / 500 亿 / 600519 全带出来。
 *
 * <p>这不是 benchmark，是**回归夹具**：每一条失败都能在打分规则上解释（IDF / 相对阈值 /
 * 数字边界 / 单字兜底门槛），改规则时先看这里的指标。
 */
class MemorySearchQualityTest {

    private static final String ACC = "local";

    private static final List<String> CORPUS = List.of(
        "用户只做中线，持仓周期 1–3 个月",
        "用户单票仓位不超过账户总市值的 20%",
        "用户不碰 ST 股，包括 *ST 与摘帽预期炒作",
        "用户最大可接受回撤 15%",
        "用户偏好高股息、低波动的蓝筹",
        "用户回避强周期资源股",
        "用户不做融资融券，不加杠杆",
        "用户习惯在收盘前 30 分钟决策",
        "用户要求所有建议都给止损位",
        "用户一年换手不超过 3 次",
        "用户持有 600519 作为底仓",
        "用户关注新能源车产业链",
        "用户对医药集采政策敏感",
        "用户要求先给结论再给论据",
        "用户不接受「保本」「稳赚」这类说法",
        "用户今年计划把仓位降到 60%",
        "用户上次说 20 日线跌破就减半",
        "用户偏好市值 500 亿以上的公司",
        "用户不买次新股与上市不满一年的标的",
        "用户要求比较同行业 3 家公司再决定",
        "用户对港股通有兴趣但暂不参与",
        "用户止损纪律：亏损 8% 无条件离场",
        "用户不追高，涨幅超过 5% 当天不买",
        "用户希望每月复盘一次持仓"
    );

    /** query → 期望被召回的语料下标（1-based）。空集 = 应该返回空。 */
    private static final Map<String, Set<Integer>> CASES = new LinkedHashMap<>();
    static {
        CASES.put("止损怎么执行", Set.of(9, 17, 22));
        CASES.put("我最多能亏多少", Set.of(4, 22));
        CASES.put("亏多少要走", Set.of(22));
        CASES.put("能不能加杠杆", Set.of(7));
        CASES.put("ST 股能买吗", Set.of(3));
        CASES.put("高分红", Set.of(5));
        CASES.put("茅台还在吗", Set.of(11));          // 已知缺口：实体名称↔代码（见类注释）
        CASES.put("仓位上限", Set.of(2));
        CASES.put("22 条里的 20% 是多少", Set.of(2));
        CASES.put("用户说过什么", Set.of());          // 元查询：没有实义、也没有"最近"语义
        CASES.put("光伏", Set.of());
        CASES.put("5%", Set.of(23));
        CASES.put("百分之二十", Set.of(2));
        CASES.put("亏损", Set.of(22));
        CASES.put("股", Set.of(3, 5, 19, 21));
    }

    @Test
    void macroMetricsOnLabeledSet(@TempDir Path home) {
        var store = store(home);
        double recallSum = 0;
        double precisionSum = 0;
        int counted = 0;
        var report = new StringBuilder();

        for (var c : CASES.entrySet()) {
            var ids = searchIds(store, c.getKey());
            Set<Integer> expected = c.getValue();
            long tp = ids.stream().filter(expected::contains).count();
            double recall = expected.isEmpty() ? 1.0 : (double) tp / expected.size();
            double precision;
            if (ids.isEmpty()) precision = expected.isEmpty() ? 1.0 : 0.0;
            else precision = (double) tp / ids.size();
            if (!expected.isEmpty()) {
                recallSum += recall;
                precisionSum += precision;
                counted++;
            }
            report.append(c.getKey()).append(" -> ").append(ids)
                .append(" 期望 ").append(expected)
                .append(" R=").append(String.format("%.2f", recall))
                .append(" P=").append(String.format("%.2f", precision)).append('\n');
        }

        double recall = recallSum / counted;
        double precision = precisionSum / counted;
        assertTrue(recall >= 0.85, "R@5 退化了：" + recall + "\n" + report);
        assertTrue(precision >= 0.70, "P@5 退化了：" + precision + "\n" + report);
    }

    /** 数字 token 必须有边界：5% 不能命中 15%、500 亿、600519。 */
    @Test
    void numericTokensRespectBoundaries(@TempDir Path home) {
        var store = store(home);
        assertEquals(List.of(23), searchIds(store, "5%"));
        assertEquals(List.of(2), searchIds(store, "20%"));
        assertEquals(List.of(2), searchIds(store, "百分之二十"));
    }

    /** 常见词不具区分度：元查询返回空，而不是"最新 5 条"假装检索成功。 */
    @Test
    void genericQueryReturnsNothingInsteadOfRecent(@TempDir Path home) {
        var store = store(home);
        assertTrue(searchIds(store, "用户说过什么").isEmpty());
        assertTrue(searchIds(store, "我").isEmpty(), "纯虚词查询不该回退成最近记忆");
    }

    /** 单字兜底只在必要时：两字查询不退化成单字（否则"美股"会命中所有带"股"的记忆）。 */
    @Test
    void unigramFallbackOnlyWhenNeeded(@TempDir Path home) {
        var store = store(home);
        assertTrue(searchIds(store, "美股").isEmpty(), "两字查询不该退到单字");
        assertTrue(searchIds(store, "亏多少要走").contains(22), "跨词边界的查询要能兜底");
        assertTrue(searchIds(store, "股").contains(3), "单字查询本身仍可用");
    }

    private static AgentMemoryStore store(Path home) {
        var store = new AgentMemoryStore(new FileAgentMemoryRepository(home));
        for (String text : CORPUS) store.remember(ACC, "preference", text, "probe");
        return store;
    }

    private static List<Integer> searchIds(AgentMemoryStore store, String query) {
        var out = new ArrayList<Integer>();
        for (var e : store.search(ACC, query, 5)) out.add(CORPUS.indexOf(e.text()) + 1);
        return out;
    }
}
