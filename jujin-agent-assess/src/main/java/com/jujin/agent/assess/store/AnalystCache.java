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
 * 分析师结果缓存（按 股票×日期×角色，跨 investStyle 复用）。
 *
 * <p>8 位分析师（技术面/基本面/情绪/新闻/政策/解禁/游资）的输出只依赖
 * 市场数据 + LLM，与投资者画像（investStyle）无关。同一天对同一只股票
 * 用不同策略诊断时，直接复用已生成的分析师结果，跳过 LLM 调用。
 *
 * <p>文件：{@code store/diagnosis/analyst-cache/{MARKET}_{code}_{yyyyMMdd}_{style}_{model}@{provider}_{role}.json}
 * 每角色独立文件，避免并行写冲突。顶层 {@code "v": 1} 记录格式版本。
 */
public final class AnalystCache {

    private static final Logger LOG = LoggerFactory.getLogger(AnalystCache.class);

    /** 缓存条目格式版本（见 {@link StoreFormat}）。 */
    public static final int FORMAT_VERSION = 1;

    /** 惰性求值：
     * 布局在启动期才安装（{ StoragePaths.install}），静态初始化时拿到的会是默认根。 */
    private static Path dir() { return StoragePaths.home().resolve(StoragePaths.STORE_DIAGNOSIS_ANALYST_CACHE); }

    private AnalystCache() {}

    /** 缓存条目：summary + sentiment + confidence。 */
    public record Entry(String summary, String sentiment, int confidence) {}

    /** 命中返回 Entry，否则 null。任何异常按未命中处理（缓存是优化，不能影响主流程）。 */
    public static Entry load(String code, Market market, String role, LocalDate date, String style,
                             String model) {
        try {
            Path f = dir().resolve(fileName(market, code, date, role, style, model));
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
            return new Entry(summary, sentiment != null ? sentiment : "neutral", conf);
        } catch (Exception e) {
            LOG.debug("AnalystCache load miss {} {} {}: {}", code, role, date, e.getMessage());
            return null;
        }
    }

    /** 保存单角色缓存（每角色独立文件，7 位分析师并行写不冲突）。 */
    public static void save(String code, Market market, String role, LocalDate date,
                     String summary, String sentiment, int confidence, String style, String model) {
        try {
            Files.createDirectories(dir());
            var obj = JsonUtils.object();
            StoreFormat.putVersion(obj, FORMAT_VERSION);
            obj.put("summary", summary);
            obj.put("sentiment", sentiment);
            obj.put("confidence", confidence);
            // 写进正文只为人读：键由文件名承担，这里让"这条缓存是哪个模型产出的"可查
            if (model != null && !model.isBlank()) obj.put("model", model);
            com.jujin.agent.storage.AtomicFile.writeString(
                dir().resolve(fileName(market, code, date, role, style, model)), JsonUtils.stringify(obj));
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
        String m = model == null || model.isBlank() ? "unknown"
            : model.toLowerCase().replaceAll("[^a-z0-9]", "");
        return market.name() + "_" + code + "_" + date + "_" + s + "_" + m + "_" + role + ".json";
    }
}
