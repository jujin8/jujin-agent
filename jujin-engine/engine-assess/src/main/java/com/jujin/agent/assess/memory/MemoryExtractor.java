package com.jujin.agent.assess.memory;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.storage.memory.AgentMemoryPort;
import com.jujin.agent.storage.memory.MemoryEntryScope;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * **回合末记忆抽取** —— 把一轮对话里"值得长期记住的事"沉淀下来。
 *
 * <h2>为什么不能只靠 memory_write 工具</h2>
 * 工具要靠模型主动调。模型在忙着查行情、算仓位的时候，不会顺手记
 * "用户说他只做中线" —— 那条信息就随会话消失了。所以要有**兜底**：
 * 每轮结束看一遍，把稳定事实捞出来。两者分工：
 * <ul>
 *   <li>{@code memory_write}：用户明确说"记住"，立即写（模型主动）；</li>
 *   <li>本类：用户没要求，但说了长期偏好（系统兜底，异步、不打扰）。</li>
 * </ul>
 *
 * <h2>成本与噪声控制</h2>
 * <ul>
 *   <li><b>门槛</b>：本轮用户发言太短、且没有任何"长期信号词"时直接跳过
 *       （{@link #CUE_WORDS}）—— 不是每句"茅台多少钱"都值得一次模型调用；</li>
 *   <li><b>只给快档模型</b>：这是信息抽取，不是推理；</li>
 *   <li><b>只收 3 条</b>；单条 ≤120 字；同一内容由 store 去重；</li>
 *   <li><b>失败静默</b>：抽取失败只记 DEBUG，绝不影响对话。</li>
 * </ul>
 *
 * <h2>只记"关于用户的"</h2>
 * 不记行情数字（明天就错）、不记助手的推理（那是结论不是偏好）、不记一次性情绪。
 * 判据写进提示词，也在 {@link #looksDurable(String)} 里做一次字面兜底。
 */
public final class MemoryExtractor {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryExtractor.class);

    /** 一条记忆的字符上限（与 store 的展示口径一致）。 */
    private static final int MAX_ITEM_CHARS = 120;

    /** 每轮最多沉淀几条。 */
    private static final int MAX_PER_TURN = 3;

    /**
     * 告诉模型"已经记住什么"的条数/字符上限。
     *
     * <p>去重必须发生在**语义层**：{@code AgentMemoryStore.remember} 只能挡字面相同的条目，
     * 而"用户只做中线，持仓 1–3 个月"与"用户只做中线，持仓 1 到 3 个月"字面不同、意思一样。
     * 实测同一轮里 {@code memory_write} 与回合末抽取会各写一条近义记忆 ——
     * 把已有条目喂回给模型，让它自己判断"这条已经记过了"，比在代码里猜相似度可靠。
     */
    private static final int KNOWN_ENTRIES = 60;
    private static final int KNOWN_CHARS = 4_000;

    /** 用户发言低于这个长度、又没有信号词 → 跳过（省一次模型调用）。 */
    private static final int SHORT_TURN_CHARS = 40;

    /** A 股/港股常见 6 位代码；用于把"某只票的事实"自动归到 symbol scope。 */
    private static final java.util.regex.Pattern CODE =
        java.util.regex.Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");

    /**
     * 长期信号词 —— 出现任意一个才值得花一次模型调用。
     *
     * <p>刻意保守：宁可漏记（用户下次还会再说），也不要把每轮闲聊都送进抽取。
     */
    private static final List<String> CUE_WORDS = List.of(
        "记住", "以后", "往后", "今后", "长期", "一向", "从来不", "从不", "不碰", "别给",
        "我的风格", "我偏好", "我习惯", "我一般", "我说过", "之前说", "约定", "我的原则",
        "持仓周期", "止损", "仓位", "风险偏好", "不能接受", "不要买", "只做");

    /** 抽取提示词。**只输出 JSON**：解析失败能立刻发现，也不会把客套话当记忆。 */
    static final String PROMPT = """
        你是一个记忆提炼器。给你一段 A 股投资助手与用户的对话，请找出**值得跨会话长期记住**的、
        关于用户本人的信息。

        只输出 JSON，不要解释：
        {"memories":[{"kind":"preference|fact|decision","text":"..."}]}

        规则：
        1. 只记用户**自己陈述**的、**稳定的**内容：投资偏好、风险承受、投资期限、
           禁买/回避清单、止损与仓位纪律、常用的策略或标的类型、已经明确的决定。
        2. 不记：行情数字、某只票的短期看法、助手说的话、一次性的情绪、用户的提问本身。
        3. 一条只说一件事，写成陈述句，不超过 60 字。例：
           「用户只做中线，持仓周期 1–3 个月」
           「用户不碰 ST 股与次新股」
           「用户单票仓位上限 20%」
           涉及个股时**同时写名称与 6 位代码**（「用户持有贵州茅台（600519）」），
           否则用户问名称时查不到只写了代码的记忆。
           只写**当前值**；不要写「原 X%」「已改为」「从…下调到…」这类变更说明 ——
           旧值会被当成另一条约束。
        4. **已经记住的不要重复**：语义相同、只是换个说法的也不要再写。
        5. 没有值得记的就输出 {"memories":[]}。宁少勿多。
        6. 最多 3 条。
        """;

    private final LlmClient llm;
    private final AgentMemoryPort store;

    @Inject
    public MemoryExtractor(LlmClient llm, AgentMemoryPort store) {
        this.llm = llm;
        this.store = store;
    }

    /**
     * 抽取并写入。
     *
     * @return 实际新写入的条数（0 = 没抽到/重复/跳过）
     */
    public int extract(String accountId, String sessionId, List<AgentMessage> transcript) {
        if (llm == null || store == null || accountId == null || transcript == null) return 0;

        var userText = new StringBuilder();
        String assistantText = null;
        for (var m : transcript) {
            if (m == null) continue;
            if (m.role() == AgentMessage.Role.USER && m.text() != null) {
                userText.append(m.text()).append('\n');
            } else if (m.role() == AgentMessage.Role.ASSISTANT
                && m.text() != null && !m.text().isBlank()) {
                assistantText = m.text();   // 只留最后一条（本轮结论）
            }
        }
        String user = userText.toString().strip();
        if (user.isEmpty()) return 0;

        // 门槛：太短且没有长期信号 → 不值得一次模型调用
        if (user.length() < SHORT_TURN_CHARS && !hasCue(user)) {
            return 0;
        }

        // 已有记忆一起给它：去重要在语义层做（见 KNOWN_ENTRIES 注释）
        String known = store.digest(accountId, KNOWN_ENTRIES, KNOWN_CHARS);
        String payload = "### 用户这一轮说的话\n" + clip(user, 4_000)
            + (assistantText == null ? "" : "\n\n### 助手最后的回答\n" + clip(assistantText, 1_500))
            + (known.isBlank() ? "" : "\n\n### 已经记住的（不要重复，换个说法也不要）\n" + known);

        try (var llmScope = com.jujin.agent.runtime.identity.LlmAccountContext.open(accountId)) {
            JsonObject resp = llm.chatStructured(PROMPT, payload);
            if (resp == null) return 0;
            JsonArray arr = resp.getArray("memories");
            if (arr == null) return 0;

            int written = 0;
            for (int i = 0; i < arr.size() && written < MAX_PER_TURN; i++) {
                JsonObject o = arr.getObject(i);
                if (o == null) continue;
                String text = o.getString("text");
                if (text == null || text.isBlank()) continue;
                String clean = text.strip();
                if (clean.length() > MAX_ITEM_CHARS) clean = clean.substring(0, MAX_ITEM_CHARS) + "…";
                if (!looksDurable(clean)) {
                    LOG.debug("[memory] 跳过不像长期事实的条目: {}", clean);
                    continue;
                }
                String kind = o.getString("kind");
                String symbol = singleCode(clean);
                MemoryEntryScope scope = symbol.isBlank()
                    ? MemoryEntryScope.ACCOUNT : MemoryEntryScope.SYMBOL;
                String observedAt = java.time.Instant.now().toString();
                if (store.remember(accountId, kind, clean, "turn-end",
                        scope, symbol, observedAt, "") != null) {
                    written++;
                    LOG.info("[memory] 记住一条（{}，{}）: {}", sessionId, scope.wire(), clean);
                }
            }
            return written;
        } catch (Exception e) {
            // 抽取是旁路：失败只留痕，绝不向上抛
            LOG.debug("[memory] 抽取失败（本轮不沉淀）session={}: {}", sessionId, e.getMessage());
            return 0;
        }
    }

    /** 正文里恰好一个 6 位代码时返回它；多个标的故意不归 symbol（避免张冠李戴）。 */
    public static String singleCode(String text) {
        if (text == null) return "";
        var m = CODE.matcher(text);
        if (!m.find()) return "";
        String first = m.group();
        return m.find() ? "" : first;
    }

    /** 有没有"长期信号词"。 */
    public static boolean hasCue(String text) {
        if (text == null) return false;
        for (String cue : CUE_WORDS) {
            if (text.contains(cue)) return true;
        }
        return false;
    }

    /**
     * 字面兜底：挡掉明显的"一次性内容"。
     *
     * <p>提示词已经说了不要这些，但模型偶尔会把"今天茅台涨了 2%"写成"用户关注茅台"。
     * 这里不做语义理解，只挡两类最明显的：纯行情描述、以及问句。
     */
    public static boolean looksDurable(String text) {
        if (text == null || text.isBlank()) return false;
        if (text.length() < 4) return false;
        if (text.endsWith("?") || text.endsWith("？")) return false;
        String t = text.toLowerCase(Locale.ROOT);
        // 纯涨跌描述（"今日上涨 2.3%"）不记
        if ((t.contains("今天") || t.contains("今日") || t.contains("盘中"))
            && (t.contains("涨") || t.contains("跌")) && !t.contains("偏好")
            && !t.contains("不碰") && !t.contains("原则")) {
            return false;
        }
        return true;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n…（截断）";
    }

    /** 供装配层判断是否启用（默认启用；{@code agent.memory.extract=false} 关闭）。 */
    public static Map<String, Object> describe() {
        return Map.of("enabled", true, "maxPerTurn", MAX_PER_TURN, "cueWords", CUE_WORDS.size());
    }
}
