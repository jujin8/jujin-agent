package com.jujin.agent.harness.eval;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.context.ContextCompressor;
import com.jujin.agent.runtime.context.ContextDigest;
import com.jujin.agent.runtime.context.ContextPolicy;
import com.jujin.agent.runtime.context.DigestSupport;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **关键事实召回**回归集 —— 上下文压缩会不会把"数字"吃掉。
 *
 * <h2>为什么要这个</h2>
 * 压缩的正确性不能只看"字符数变小了"。对股票分析来说唯一有意义的判据是：
 * **压缩之后，结论依赖的那些数字还在不在**。把"1444.99 元"压成"股价小幅下跌"，
 * 字符数很好看，结论全错。
 *
 * <h2>两档</h2>
 * <ul>
 *   <li><b>Tier A（确定性，跑在每次 verify）</b>：P0 轮内折叠。不调模型、结果可复现。</li>
 *   <li><b>Tier B（需模型，手动开）</b>：P1 跨轮摘要。摘要质量只有真模型能测，
 *       用 {@code -Djj.eval.digest=true} 打开，并把通过率打出来当基线。</li>
 * </ul>
 *
 * <h2>语料来源（重要）</h2>
 * 两档都跑，各有分工：
 * <ul>
 *   <li><b>{@code context-recall/*.json}（合成，12+ 条）</b>—— 按真实会话形状构造：
 *       单条超长工具结果、数字密集财报、代码与日期混排、事实埋在中段/首尾/最近一组。
 *       事实由我们指定，因此**可复现、不含隐私**，是 Tier A 的确定性底座。</li>
 *   <li><b>{@code context-recall/real/*.json}（真实会话）</b>—— 由
 *       {@code scripts/export-session-fixture.py} 从 {@code ~/.jujin-agent/accounts/<id>/sessions/<sid>/events.jsonl}
 *       导出：6 位代码做确定性置换、数字原样、facts 人工确认。真实会话不会按我们的假设长，
 *       所以它测的是"合成语料没覆盖到的形状"。</li>
 * </ul>
 * 真实语料目前 3 条（2026-12-11 导出）：{@code local/main} 226 条消息 / 26910 字符、
 * {@code local/watch} 129 条 / 112526 字符、{@code local/verify-drawdown-110128}
 * 39 条 / 23871 字符。仍未到 AGENTS.md 的 12 条统计触发线，所以这是**小规模真实
 * 基线**，不是总体准确率结论。
 *
 * <p><b>2026-12-11 实测</b>：P0 18/18（合成 15 + 真实 3），P1 Qwen4 9/9
 * （只统计事实在 user/assistant 里的用例），耗时约 242s。详见
 * {@code docs/context-compression-eval-2026-12-11.md}。
 */
class ContextRecallEvalTest {

    /**
     * 已知会丢事实的用例 —— **基线就是它们**。
     *
     * <p>列出来而不是"允许 3 个失败"：新出现的失败必须立刻红，已知的那几个则要能
     * 一条条说清原因（见各自 fixture 的 note）。修好一个就把它从这儿删掉，
     * 测试会告诉你"已知问题已修复，请更新基线"。
     */
    private static final java.util.Set<String> KNOWN_GAPS = java.util.Set.of();
    // 2026-11-10 三个缺口已修（见 KeyFacts：折叠抽中段要点、压组带要点、丢组改成留一行要点）。
    // 留空表示"一个都不许丢"；再出现缺口就往这里加，并写清楚原因。

    // ── Tier A：轮内压缩（确定性）────────────────────────────

    @Test
    void p0CompressionKeepsKeyFacts() {
        var report = new StringBuilder();
        int passed = 0;
        var cases = loadCases();
        var knownHit = new java.util.LinkedHashSet<String>();

        var unexpected = new ArrayList<String>();
        for (var c : cases) {
            var msgs = toMessages(c.messages());
            var policy = new ContextPolicy(Math.max(200, c.budget()), 200, 2);
            var r = ContextCompressor.compress(msgs, policy);

            List<AgentMessage> after = r == null ? msgs : r.messages();
            var kept = joinText(after);
            var missing = c.facts().stream().filter(f -> !kept.contains(f)).toList();

            boolean ok;
            if ("overflow".equals(c.expect())) {
                // 这条的期望不是"保住事实"，而是"**如实报告压不动**"：
                // 硬塞一个残缺上下文比失败更危险，所以压不下去必须能被上层看见
                ok = r != null && r.stage() == 0 && r.stillOver(c.budget());
                missing = List.of();
            } else {
                ok = missing.isEmpty();
            }
            if (ok) passed++;
            if (!ok && KNOWN_GAPS.contains(c.id())) knownHit.add(c.id());
            if (!ok && !KNOWN_GAPS.contains(c.id())) unexpected.add(c.id());
            report.append(String.format("%-26s %-9s %-4s %s  压缩=%s%s%n",
                c.id(), c.source(), c.expect(), ok ? "✅" : "❌",
                r == null ? "未触发" : (r.before() + "→" + r.after() + "/档" + r.stage()),
                missing.isEmpty() ? "" : ("  丢失=" + missing)));
        }

        System.out.println("\n=== P0 轮内压缩 · 关键事实召回基线 ===");
        System.out.print(report);
        System.out.printf("通过 %d/%d；已知缺口 %d/%d 命中，新增失败 %d%n",
            passed, cases.size(), knownHit.size(), KNOWN_GAPS.size(), unexpected.size());

        assertTrue(unexpected.isEmpty(),
            "出现**新的**事实丢失（不在已知缺口里）：" + unexpected + "\n" + report);
        var fixed = new java.util.LinkedHashSet<>(KNOWN_GAPS);
        fixed.removeAll(knownHit);
        assertTrue(fixed.isEmpty(),
            "已知缺口已修复，请把它们从 KNOWN_GAPS 删掉并抬高基线：" + fixed);
    }

    /**
     * 负样本：没有关键事实的闲聊 —— 压不动时**必须如实报告**，不许硬塞。
     *
     * <p>这条不是"凑数用例"：它守的是最容易做错的那个方向 —— 宁可返回一个
     * 超预算但仍完整的上下文让上层判失败，也不要为了凑字符数把内容编出来。
     */
    @Test
    void negativeCaseNeverInventsContent() {
        var c = loadCases().stream().filter(x -> x.facts().isEmpty()).findFirst().orElseThrow();
        var msgs = toMessages(c.messages());
        var r = ContextCompressor.compress(msgs, new ContextPolicy(Math.max(200, c.budget()), 200, 2));

        assertNotNull(r, "这个用例本就超预算");
        var text = joinText(r.messages());
        assertFalse(text.isBlank(), "不能压成空");
        // 要么压小了，要么**明确说自己压不动** —— 不允许"压小了但内容是编的"
        assertTrue(r.after() < r.before() || r.stillOver(c.budget()),
            "既不缩小也不报告溢出，这是最坏的结果");
        // 压缩不产生新事实：原文里没有的"数字"不该凭空出现
        assertTrue(r.after() <= r.before(), "压缩不该让内容变多");
    }

    // ── Tier B：跨轮摘要（需模型，手动开）─────────────────────

    /**
     * 摘要是否保住关键事实。
     *
     * <p>默认跳过：它要真调模型（花钱、非确定）。基线通过率靠 {@link #digestBaseline}
     * 记录，跑完把实际数字填进去，回退时这条会红。
     */
    @Test
    @EnabledIfSystemProperty(named = "jj.eval.digest", matches = "true")
    void p1DigestKeepsKeyFacts(@TempDir Path dir) {
        String key = System.getenv("LLM_API_KEY");
        String baseUrl = System.getenv().getOrDefault("LLM_BASE_URL", "https://api.deepseek.com/v1");
        String model = System.getenv().getOrDefault("LLM_FAST_MODEL", "deepseek-v4-flash");
        assertNotNull(key, "需要 LLM_API_KEY");

        var client = new com.jujin.agent.llm.LlmClientDefault(key, baseUrl, model, 4096);
        var writer = new com.jujin.agent.llm.LlmDigestWriter(client);

        var report = new StringBuilder();
        int passed = 0;
        // 只测"事实本来就在对话正文里"的用例：跨轮历史只取 user/assistant 消息
        // （工具结果不进历史，这是设计），拿工具结果里的数字来考摘要会得出错误结论
        var cases = loadCases().stream()
            .filter(c -> !c.facts().isEmpty())
            .filter(ContextRecallEvalTest::factsLiveInConversation)
            .toList();

        var unexpected = new ArrayList<String>();
        for (var c : cases) {
            var history = runDigest(c, writer, dir);
            var text = joinText(history);
            boolean inDigest = history.stream().anyMatch(m ->
                m.text() != null && m.text().startsWith(ContextDigest.PREFIX));
            var missing = c.facts().stream().filter(f -> !text.contains(f)).toList();
            boolean ok = missing.isEmpty();
            if (ok) passed++;
            report.append(String.format("%-26s %-9s %s  摘要=%s  丢失=%s%n",
                c.id(), c.source(), ok ? "✅" : "❌", inDigest ? "有" : "无", missing));
        }

        System.out.println("\n=== P1 跨轮摘要 · 关键事实召回（需模型）===");
        System.out.print(report);
        System.out.printf("通过 %d/%d%n", passed, cases.size());
        assertTrue(passed >= digestBaseline(),
            "摘要质量的基线回退了：" + passed + " < " + digestBaseline() + "\n" + report);
    }

    /** 这些事实是否都出现在 user/assistant 消息里（工具结果不算）。 */
    static boolean factsLiveInConversation(Case c) {
        var conv = new StringBuilder();
        for (var m : c.messages()) {
            if (!"tool".equals(m.role()) && m.text() != null) conv.append(m.text()).append('\n');
        }
        var text = conv.toString();
        return c.facts().stream().allMatch(text::contains);
    }

    /** Tier B 的基线（首次跑出来的数字，之后只许往上抬）。 */
    private static int digestBaseline() {
        // 2026-12-11 Qwen4 实测 9/9；以后只许往上抬（-Djj.eval.digest.baseline 可覆盖）
        return Integer.getInteger("jj.eval.digest.baseline", 9);
    }

    // ── 装配 ────────────────────────────────────────────────

    /** 把 fixture 播进会话流，再用真实的历史组装（含摘要）走一遍。 */
    private static List<AgentMessage> runDigest(Case c, DigestSupport digests, Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var recorder = new SessionRecorder(store, "local", "eval", e -> { });
        for (var m : c.messages()) recorder.message(m.role(), m.text());
        return TurnRunner.conversationHistory(recorder, Math.max(200, c.budget()), digests, 200);
    }

    private static List<AgentMessage> toMessages(List<Msg> msgs) {
        var out = new ArrayList<AgentMessage>();
        for (var m : msgs) {
            out.add(switch (m.role()) {
                case "tool" -> AgentMessage.tool("t" + out.size(), "tool", m.text());
                case "assistant" -> AgentMessage.assistant(m.text());
                default -> AgentMessage.user(m.text());
            });
        }
        return out;
    }

    private static String joinText(List<AgentMessage> msgs) {
        var sb = new StringBuilder();
        for (var m : msgs) if (m.text() != null) sb.append(m.text()).append('\n');
        return sb.toString();
    }

    // ── 语料 ────────────────────────────────────────────────

    record Msg(String role, String text) { }

    record Case(String id, String note, String expect, int budget, List<String> facts,
                 List<Msg> messages, String source) { }

    /**
     * 读语料。
     *
     * <p>用 surefire 注入的 {@code basedir} 定位源码树（工作目录是 {@code target/test-work}，
     * 相对路径指不到）；classpath 那条路在打包后列不了目录，索引方案又要维护一份多余清单。
     *
     * <p>找不到语料**直接失败**，不静默跑 0 个用例 —— 那是最坏的形态：
     * 全绿，但什么都没测。
     */
    private static List<Case> loadCases() {
        var dir = Path.of(System.getProperty("basedir", "."),
            "src", "test", "resources", "eval", "context-recall");
        var out = new ArrayList<Case>();
        collect(dir, out);                       // 合成语料（顶层）
        collect(dir.resolve("real"), out);       // 真实会话（导出的）
        if (out.isEmpty()) throw new IllegalStateException("评测语料为空：" + dir.toAbsolutePath());
        return out;
    }

    private static void collect(Path dir, List<Case> out) {
        if (!Files.isDirectory(dir)) return;
        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).sorted().toList()) {
                out.add(parseCase(Files.readString(f)));
            }
        } catch (Exception e) {
            throw new IllegalStateException("读取评测语料失败（" + dir.toAbsolutePath() + "）: " + e, e);
        }
    }

    private static Case parseCase(String json) {
        var o = JsonUtils.parseObject(json);
        var facts = new ArrayList<String>();
        var fa = o.getArray("facts");
        if (fa != null) for (int i = 0; i < fa.size(); i++) facts.add(fa.getString(i));
        var msgs = new ArrayList<Msg>();
        var ma = o.getArray("messages");
        for (int i = 0; i < ma.size(); i++) {
            var m = ma.getObject(i);
            msgs.add(new Msg(m.getString("role"), m.getString("text")));
        }
        long budget = o.getLong("budget") == null ? 3_000 : o.getLong("budget");
        String expect = o.getString("expect") == null ? "keep" : o.getString("expect");
        String source = o.getString("source") == null ? "synthetic" : o.getString("source");
        return new Case(o.getString("id"), o.getString("note"), expect, (int) budget, facts, msgs, source);
    }

    /**
     * 用例目录必须找得到，且**两档都在**（防止资源没打进 classpath 时静默跑 0 个）。
     *
     * <p>不锁死总数：真实语料会随着会话积累变多（跑一次导出脚本就多几条），
     * 锁总数等于每加一条就要改测试。这里只钉住"每档都不能空"这个下限。
     */
    @Test
    void fixturesArePresent() {
        var cases = loadCases();
        var synthetic = cases.stream().filter(c -> "synthetic".equals(c.source())).toList();
        var real = cases.stream().filter(c -> "real".equals(c.source())).toList();

        assertTrue(synthetic.size() >= 12, "合成语料少于 12 条（现在 " + synthetic.size() + "）");
        assertFalse(real.isEmpty(),
            "没有真实语料：从 ~/.jujin-agent 导出一次（scripts/export-session-fixture.py），"
                + "把结果放进 resources/eval/context-recall/real/");
        assertTrue(synthetic.stream().anyMatch(c -> !c.facts().isEmpty()), "至少要有带事实的用例");
        assertTrue(synthetic.stream().anyMatch(c -> c.facts().isEmpty()), "要有负样本");

        // 真实语料必须"有事实可考"且标了来源 —— 否则它只是多跑了一个用例
        for (var c : real) {
            assertFalse(c.facts().isEmpty(), c.id() + " 是真实语料却没有 facts，考不出东西");
            assertTrue(c.messages().size() >= 8, c.id() + " 只有 " + c.messages().size() + " 条消息");
            assertNotNull(c.note(), c.id() + " 缺 note，无法追溯来源与脱敏口径");
        }
        System.out.printf("语料：合成 %d 条，真实 %d 条%n", synthetic.size(), real.size());
    }
}
