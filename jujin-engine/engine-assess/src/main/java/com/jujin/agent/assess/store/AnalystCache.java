package com.jujin.agent.assess.store;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.storage.StoreFormat;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

/**
 * 分析师结果缓存（按 账户×股票×日期×角色×风格×模型）。
 *
 * <p>同一账户、同一标的、同一风格与模型，同一天内复用已生成的分析师结果，
 * 跳过重复 LLM 调用。缓存键必须包含**账户**：分析师 prompt 会注入账户记忆
 * 与心法，跨账户复用会把 A 的经验带进 B 的判断。
 *
 * <p>文件：{@code accounts/<id>/diagnosis/analyst-cache/{MARKET}_{code}_{yyyyMMdd}_{style}_{model}_{role}.json}
 * 每角色独立文件，避免并行写冲突。顶层 {@code "v": 1} 记录格式版本。
 *
 * <p><b>账户维度</b>：分析师 prompt 会注入该账户的诊断记忆/心法，
 * 因此缓存键必须包含 accountId —— 否则 A 的分析结果会被 B 复用。
 */
public final class AnalystCache {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystCache.class);

    /** 缓存条目格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    /** 账户下的缓存目录；accountId 由调用方从 FlowContext 取。 */
    private static Path dir(String accountId) {
        return StoragePaths.home().resolve(StoragePaths.accountDiagnosisAnalystCache(accountId));
    }

    private AnalystCache() {}

    /** 缓存条目：summary + sentiment + confidence。 */
    public record Entry(String summary, String sentiment, int confidence) {
        /** 失败态不能作为“当天已有分析”复用；旧版本曾把降级文案写进缓存。 */
        public boolean usable() {
            if (summary == null || summary.isBlank() || confidence <= 0) return false;
            String low = summary.toLowerCase(java.util.Locale.ROOT);
            for (String marker : FAILURE_MARKERS) {
                if (low.contains(marker)) return false;
            }
            return true;
        }
    }

    /** 旧缓存/异常文本的失败标记；命中只代表“不要复用”，不是业务拒绝。 */
    private static final java.util.List<String> FAILURE_MARKERS = java.util.List.of(
        "分析失败", "分析暂不可用", "暂不可用", "无法获取", "retry exhausted",
        "模型拒答", "llm 超时", "unparseable llm output");

    /** 命中返回 Entry，否则 null。任何异常按未命中处理（缓存是优化，不能影响主流程）。 */
    public static Entry load(String accountId, String code, Market market, String role, LocalDate date,
                             String style, String model) {
        try {
            Path f = dir(accountId).resolve(fileName(market, code, date, role, style, model));
            if (!Files.exists(f)) return null;
            var obj = JsonUtils.parseObject(Files.readString(f));
            if (obj == null) return null;
            if (StoreFormat.readVersion(obj) > FORMAT_VERSION) {
                LOG.warn("AnalystCache {}: 格式 v{} > 代码 v{}，按未命中处理", f.getFileName(),
                    StoreFormat.readVersion(obj), FORMAT_VERSION);
                return null;
            }
            String summary = obj.getString("summary");
            if (summary == null || summary.isBlank()) return null;
            String sentiment = obj.getString("sentiment");
            Object c = obj.get("confidence");
            int conf = 50;
            if (c != null) { try { conf = Integer.parseInt(c.toString()); } catch (NumberFormatException ignored) {} }
            var entry = new Entry(summary, sentiment != null ? sentiment : "neutral", conf);
            if (!entry.usable()) {
                LOG.info("AnalystCache {}: 命中失败态缓存，按未命中处理（会重新调用）", f.getFileName());
                return null;
            }
            return entry;
        } catch (Exception e) {
            LOG.debug("AnalystCache load miss {} {} {}: {}", code, role, date, e.getMessage());
            return null;
        }
    }

    /** 保存单角色缓存（每角色独立文件，7 位分析师并行写不冲突）。 */
    public static void save(String accountId, String code, Market market, String role, LocalDate date,
                     String summary, String sentiment, int confidence, String style, String model) {
        var entry = new Entry(summary, sentiment, confidence);
        if (!entry.usable()) {
            // 失败态写入缓存会在同一天被复用，等于把“这次没分析出来”伪装成“已有结论”。
            LOG.warn("AnalystCache 拒绝写入失败态缓存 {} {} {}（confidence={}）",
                code, role, date, confidence);
            return;
        }
        try {
            Path d = dir(accountId);
            Files.createDirectories(d);
            var obj = JsonUtils.object();
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            obj.put("summary", summary);
            obj.put("sentiment", sentiment);
            obj.put("confidence", confidence);
            // 写进正文只为人读：键由文件名承担，这里让"这条缓存是哪个模型产出的"可查
            if (model != null && !model.isBlank()) obj.put("model", model);
            com.jujin.agent.storage.AtomicFile.writeString(
                d.resolve(fileName(market, code, date, role, style, model)), JsonUtils.toJson(obj));
        } catch (IOException e) {
            LOG.warn("AnalystCache save failed {} {} {}: {}", code, role, date, e.getMessage());
        }
    }

    // style 是键维度：分析师输入含流派导语（按流派权重与视角组织结论），
    // 同一天跨流派复用 value 导向的摘要会让 momentum/quant 的诊断拿错尺子。
    private static String fileName(Market market, String code, LocalDate date, String role,
                                   String style, String model) {
        String s = style == null || style.isBlank() ? "default"
            : style.toLowerCase().replaceAll("[^a-z0-9]", "");
        // **模型也在键里**：换模型/换供应商/用桩做注入测试，旧输出都不再等价。
        // 空模型（测试替身）统一落成 "model" 段 —— 保持可读，也避免文件名里出现空段。
        String raw = model == null ? "" : model;
        String cleaned = raw.toLowerCase().replaceAll("[^a-z0-9]", "");
        // 清洗会删标点：gpt-4o 与 gpt4o、不同网关可能落到同一个文件名。
        // 附上原始 modelKey 的短哈希，保证“换模型/换网关”一定换文件。
        String m = (cleaned.isEmpty() ? "unknown" : cleaned) + "-" + shortHash(raw);
        return market.name() + "_" + code + "_" + date + "_" + s + "_" + m + "_" + role + ".json";
    }

    private static String shortHash(String input) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash).substring(0, 8);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
