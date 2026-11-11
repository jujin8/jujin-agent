package com.jujin.agent.storage.memory;

import com.jujin.agent.storage.AtomicFile;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * **跨会话的长期记忆** —— agent 记得住"你是谁、你在意什么、我们一起下过什么结论"。
 *
 * <h2>为什么必须补这一块</h2>
 * 在此之前，一次会话结束就等于失忆：{@code TurnRunner} 的历史只从会话事件流里读
 * {@code message} 事件，换个 sessionId 就是一张白纸。用户每次都要重新交代
 * "我做中线、不碰 ST、别给我讲道理只要结论" —— 这不是记性问题，是**产品形态**问题：
 * 一次性问答工具和长期助手的分界线就在这条。
 *
 * <h2>为什么住在 storage</h2>
 * 记忆要同时被三处读写：harness（每轮注入）、abilities（工具读写）、app（回合末抽取）。
 * storage 是全仓唯一"谁都依赖、自己不依赖任何人"的模块，把它放这里才不会制造反向依赖。
 *
 * <h2>为什么是"文本条目"而不是知识图谱</h2>
 * 条目小（≤{@value #MAX_TEXT_CHARS} 字）、条数少（≤{@value #MAX_ENTRIES} 条）、
 * 检索靠字面匹配就够用。这个量级上，任何向量库/图数据库都是在给一个 300 行的文件
 * 加运维负担。**先让它真的被用起来**，不够用再谈检索质量。
 *
 * <h2>作用域</h2>
 * {@code accounts/<id>/agent-memory/memory.json} —— 换账户即换记忆。
 * 已在 {@link MemoryCatalog} 登记（{@code agent-memory}），漏登记会被
 * {@code MemoryCatalogTest} 点名。
 */
public final class AgentMemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(AgentMemoryStore.class);

    /** 文件格式版本（见 {@link StoreFormat}），顶层 {@code "v": 1}。 */
    public static final int FORMAT_VERSION = 1;

    /** 条目数上限。超了按 {@code updatedAt} 淘汰最旧的 —— 记忆不是日志，不该无限长。 */
    public static final int MAX_ENTRIES = 300;

    /** 单条正文上限。长了就不是"记得住的事实"，是一段文档。 */
    public static final int MAX_TEXT_CHARS = 240;

    /** 注入提示词时的默认条数与预算。 */
    public static final int INJECT_ENTRIES = 12;
    public static final int INJECT_MAX_CHARS = 1_500;

    /** 合法的记忆种类（未知值一律落成 {@link #KIND_NOTE}，不拒绝写入）。 */
    public static final String KIND_PREFERENCE = "preference";
    public static final String KIND_FACT = "fact";
    public static final String KIND_DECISION = "decision";
    public static final String KIND_NOTE = "note";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 一条记忆。
     *
     * @param id        稳定标识（{@code memory_forget} 用它删）
     * @param kind      种类：preference / fact / decision / note
     * @param text      正文（用户/模型都能读的一句话）
     * @param createdAt 首次写入时间（展示用）
     * @param updatedAt 最后更新时间（淘汰与排序用）
     * @param source    谁写的：{@code tool} / {@code turn-end} / {@code manual}
     */
    public record Entry(String id, String kind, String text,
                        String createdAt, String updatedAt, String source) {

        public Entry {
            if (kind == null || kind.isBlank()) kind = KIND_NOTE;
            if (source == null) source = "manual";
        }
    }

    private final Path home;

    /** accountId → 条目表（一次性载入，写时同步回盘）。本地单用户，量小到不值得做增量加载。 */
    private final Map<String, List<Entry>> cache = new ConcurrentHashMap<>();

    /** 写锁：读-改-写整份文件必须串行，否则并发 remember 会互相覆盖（丢记忆且不报错）。 */
    private final Object lock = new Object();

    @Inject
    public AgentMemoryStore(@Inject("homeDir") Path home) {
        this.home = home;
    }

    /** 记忆文件：{@code accounts/<id>/agent-memory/memory.json}。 */
    public Path file(String accountId) {
        return home.resolve(StoragePaths.accountAgentMemory(accountId)).resolve("memory.json");
    }

    // ═══════════════════════════════════════════════════════════
    // 读
    // ═══════════════════════════════════════════════════════════

    /**
     * 全部条目：**最近写入的在前**。
     *
     * <p>按文件顺序倒排，而不是按 {@code updatedAt} 排 —— 时间戳只有毫秒精度，
     * 同一毫秒内写两条时排序会退化，表现为"刚记的排到了后面"（以及淘汰时删错人）。
     * 文件是 append-only 的，插入顺序就是年龄顺序，这个事实比时钟可靠。
     */
    public List<Entry> all(String accountId) {
        var list = new ArrayList<>(load(accountId));
        java.util.Collections.reverse(list);
        return List.copyOf(list);
    }

    public int count(String accountId) {
        return load(accountId).size();
    }

    public boolean isEmpty(String accountId) {
        return load(accountId).isEmpty();
    }

    /**
     * 按关键词检索。
     *
     * <p>中文没有空格，所以"分词"用**字符二元组**：{@code 高股息} → {@code 高股}、{@code 股息}。
     * 这在本项目的量级（几百条短句）上比任何现成分词器都稳 —— 没有词典就不存在"词典里没这个词"。
     * 英文/数字按连续字母数字串匹配。
     *
     * @param query 查询词（空 = 返回最近的）
     * @param limit 上限（≤0 用 8）
     */
    public List<Entry> search(String accountId, String query, int limit) {
        int cap = limit > 0 ? limit : 8;
        var entries = all(accountId);
        if (query == null || query.isBlank()) {
            return entries.stream().limit(cap).toList();
        }
        var terms = terms(query);
        if (terms.isEmpty()) return entries.stream().limit(cap).toList();

        record Scored(Entry entry, int score) { }
        // entries 已是"新的在前"，稳定排序下同分时仍然新的在前 —— 不需要再比时间戳
        return entries.stream()
            .map(e -> new Scored(e, score(e.text(), terms)))
            .filter(s -> s.score() > 0)
            .sorted(Comparator.comparingInt(Scored::score).reversed())
            .limit(cap)
            .map(Scored::entry)
            .toList();
    }

    /**
     * 渲染成可直接放进系统提示的一段（**没有记忆时返回空串**，不要占位噪声）。
     *
     * <p>只取最近 N 条而不是"全部相关"：提示词每轮都要发，塞满旧记忆等于用成本换噪声。
     * 需要深挖时模型可以自己调 {@code memory_search}。
     */
    public String digest(String accountId, int maxEntries, int maxChars) {
        int cap = maxEntries > 0 ? maxEntries : INJECT_ENTRIES;
        int budget = maxChars > 0 ? maxChars : INJECT_MAX_CHARS;
        var entries = all(accountId);
        if (entries.isEmpty()) return "";

        var sb = new StringBuilder();
        int used = 0;
        for (var e : entries) {
            String line = "- [" + kindLabel(e.kind()) + "] " + e.text() + "\n";
            if (used + line.length() > budget) break;
            if (--cap < 0) break;
            sb.append(line);
            used += line.length();
        }
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════
    // 写
    // ═══════════════════════════════════════════════════════════

    /**
     * 记一条。
     *
     * @return 新条目；正文为空、或与已有条目**去重后相同**时返回 {@code null}
     *         （重复写入不是错误，只是不需要第二次）
     */
    public Entry remember(String accountId, String kind, String text, String source) {
        String clean = clean(text);
        if (clean.isEmpty()) return null;
        String k = normalizeKind(kind);
        String src = source == null || source.isBlank() ? "manual" : source.strip();

        synchronized (lock) {
            var list = new ArrayList<>(load(accountId));
            String norm = normalizeForCompare(clean);
            for (var existing : list) {
                if (normalizeForCompare(existing.text()).equals(norm)) {
                    return null;   // 已经记住了
                }
            }
            String now = LocalDateTime.now().format(TS);
            var entry = new Entry("m-" + UUID.randomUUID().toString().substring(0, 8),
                k, clean, now, now, src);
            list.add(entry);
            if (list.size() > MAX_ENTRIES) {
                // 文件是 append-only：删除"最前面"的一段 = 删最旧的。不按时间戳排，
                // 因为同一毫秒内的多条会并列，并列时的排序结果不可依赖。
                list = new ArrayList<>(list.subList(list.size() - MAX_ENTRIES, list.size()));
            }
            save(accountId, list);
            return entry;
        }
    }

    /** 删一条。返回是否真的删掉了。 */
    public boolean forget(String accountId, String id) {
        if (id == null || id.isBlank()) return false;
        synchronized (lock) {
            var list = new ArrayList<>(load(accountId));
            boolean removed = list.removeIf(e -> e.id().equals(id));
            if (removed) save(accountId, list);
            return removed;
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════

    private List<Entry> load(String accountId) {
        if (accountId == null || accountId.isBlank()) return List.of();
        var cached = cache.get(accountId);
        if (cached != null) return cached;

        Path f = file(accountId);
        var list = new ArrayList<Entry>();
        if (Files.exists(f)) {
            try {
                JsonObject root = JsonUtils.parseObject(Files.readString(f));
                if (root != null) {
                    int v = StoreFormat.readVersion(root);
                    if (v > FORMAT_VERSION) {
                        LOG.warn("agent-memory 版本 {} 高于代码期望 {}（{}），按尽力解析处理",
                            v, FORMAT_VERSION, f);
                    }
                    JsonArray arr = root.getArray("entries");
                    if (arr != null) {
                        for (int i = 0; i < arr.size(); i++) {
                            JsonObject o = arr.getObject(i);
                            if (o == null) continue;
                            String text = clean(o.getString("text"));
                            if (text.isEmpty()) continue;
                            list.add(new Entry(
                                o.getString("id") == null ? "m-" + i : o.getString("id"),
                                normalizeKind(o.getString("kind")),
                                text,
                                orEmpty(o.getString("createdAt")),
                                orEmpty(o.getString("updatedAt")),
                                o.getString("source") == null ? "manual" : o.getString("source")));
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                // 坏文件不阻断对话：记忆是增强项，读不出来就当没有（但要说一句）
                LOG.warn("长期记忆读取失败（按空处理）{}: {}", f, e.getMessage());
            }
        }
        // 刻意**不排序**：文件顺序 = 插入顺序，是淘汰与"最近"判定的唯一依据
        var frozen = List.copyOf(list);
        cache.put(accountId, frozen);
        return frozen;
    }

    private void save(String accountId, List<Entry> list) {
        JsonObject root = JsonUtils.object();
        StoreFormat.putVersion(root, FORMAT_VERSION);
        JsonArray arr = root.newArray("entries");
        for (var e : list) {
            JsonObject o = arr.addObject();
            o.put("id", e.id());
            o.put("kind", e.kind());
            o.put("text", e.text());
            o.put("createdAt", e.createdAt());
            o.put("updatedAt", e.updatedAt());
            o.put("source", e.source());
        }
        try {
            AtomicFile.writeString(file(accountId), JsonUtils.stringifyPretty(root));
            cache.put(accountId, List.copyOf(list));
        } catch (IOException e) {
            LOG.warn("长期记忆写入失败（本轮不落盘）{}: {}", file(accountId), e.getMessage());
        }
    }

    /** 去掉换行与多余空白，并截断到 {@link #MAX_TEXT_CHARS}。 */
    static String clean(String text) {
        if (text == null) return "";
        String s = text.replace('\r', ' ').replace('\n', ' ').strip()
            .replaceAll("\\s{2,}", " ");
        return s.length() <= MAX_TEXT_CHARS ? s : s.substring(0, MAX_TEXT_CHARS) + "…";
    }

    static String normalizeKind(String kind) {
        if (kind == null) return KIND_NOTE;
        return switch (kind.strip().toLowerCase(Locale.ROOT)) {
            case KIND_PREFERENCE, "偏好" -> KIND_PREFERENCE;
            case KIND_FACT, "事实" -> KIND_FACT;
            case KIND_DECISION, "决策" -> KIND_DECISION;
            default -> KIND_NOTE;
        };
    }

    /** 空白/标点差异不算新记忆 —— "我偏好高股息" 与 "我偏好高股息。" 是同一条。 */
    private static String normalizeForCompare(String text) {
        if (text == null) return "";
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s，。、；：！？,.!?;:'\"（）()【】\\[\\]]", "");
    }

    static List<String> terms(String query) {
        var out = new LinkedHashSet<String>();
        String q = query.toLowerCase(Locale.ROOT);
        int i = 0;
        while (i < q.length()) {
            char c = q.charAt(i);
            if (isCjk(c)) {
                int j = i;
                while (j < q.length() && isCjk(q.charAt(j))) j++;
                String run = q.substring(i, j);
                if (run.length() == 1) {
                    out.add(run);
                } else {
                    for (int k = 0; k + 2 <= run.length(); k++) out.add(run.substring(k, k + 2));
                }
                i = j;
            } else if (Character.isLetterOrDigit(c)) {
                int j = i;
                while (j < q.length() && Character.isLetterOrDigit(q.charAt(j))
                    && !isCjk(q.charAt(j))) j++;
                out.add(q.substring(i, j));
                i = j;
            } else {
                i++;
            }
        }
        return List.copyOf(out);
    }

    static int score(String text, List<String> terms) {
        if (text == null) return 0;
        String t = text.toLowerCase(Locale.ROOT);
        int s = 0;
        for (String term : terms) {
            if (t.contains(term)) s += term.length();
        }
        return s;
    }

    private static boolean isCjk(char c) {
        return Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 给模型/界面看的中文标签。 */
    public static String kindLabel(String kind) {
        return switch (normalizeKind(kind)) {
            case KIND_PREFERENCE -> "偏好";
            case KIND_FACT -> "事实";
            case KIND_DECISION -> "决策";
            default -> "记录";
        };
    }
}
