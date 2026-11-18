package com.jujin.agent.assess.core;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * Computes a change fingerprint for diagnosis caching.
 *
 * <p>Two components:
 * <ol>
 *   <li><b>logicHash</b> — changes when DAG, prompts, style, or config change</li>
 *   <li><b>dataFingerprint</b> — changes when new K-line, news, or announcements arrive</li>
 * </ol>
 *
 * <p>If both match a cached result from the same day, the diagnosis can be
 * served from cache without re-running the full DAG + LLM pipeline.
 */
public final class DiagnosisFreshness {

    private final KlineReadPort klineStore;
    private final NewsPort newsCache;
    private final AnnouncementPort announcementsCache;
    private final SectorPort sectorCache;
    /**
     * 三档模型 + 网关都进指纹：换模型/换供应商 = 结论不再等价（与分析师缓存键同一理由）。
     *
     * <p>用**配置符号**而不是注入 LlmClient：`core` 不该认识 `llm`（包级环守卫会红），
     * 而"这台机器用的是哪个模型、打到哪个网关"本身就是配置。
     */
    private final String modelKey;

    @Inject
    public DiagnosisFreshness(KlineReadPort klineStore, NewsPort newsCache,
                              AnnouncementPort announcementsCache, SectorPort sectorCache,
                              @Symbol("${LLM_FAST_MODEL:}") String fastModel,
                              @Symbol("${LLM_DEEP_MODEL:}") String deepModel,
                              @Symbol("${LLM_THINKING_MODEL:}") String thinkingModel,
                              @Symbol("${LLM_BASE_URL:}") String baseUrl) {
        this.klineStore = klineStore;
        this.newsCache = newsCache;
        this.announcementsCache = announcementsCache;
        this.sectorCache = sectorCache;
        this.modelKey = nz(fastModel) + ":" + nz(deepModel) + ":" + nz(thinkingModel)
            + "@" + nz(baseUrl)
            + fpOf(fastModel, baseUrl) + fpOf(deepModel, baseUrl) + fpOf(thinkingModel, baseUrl);
    }

    /**
     * Compute a combined change fingerprint for (code, market, investStyle, mode).
     * Returns empty if logic hash cannot be computed.
     */
    public Optional<String> fingerprint(String code, Market market, InvestStyle style,
                                         String dagJson, int debateRounds, int riskRounds, String mode) {
        String logic = logicHash(style, dagJson, debateRounds, riskRounds, mode);
        if (logic == null) return Optional.empty();
        String data = dataFingerprint(code, market);
        return Optional.of(sha256(logic + "|" + data));
    }

    /**
     * 诊断逻辑代际号 — prompt 模板/模型语义变化时人工 +1（如日期后缀）。
     * 缓存此前只覆盖 dag/风格/轮数/mode：改 prompt 或换模型不失效，
     * 当日重跑静默拿旧输出 — 版本常量把"什么时候该翻新"变成一处显式动作。
     */
    static final String LOGIC_VERSION = "2026-11-18.1";

    /**
     * Hash of diagnosis logic — changes on config deploy; prompt/model changes
     * require bumping {@link #LOGIC_VERSION}.
     * mode（light/full）必须入 hash：light 结果（无辩论/风险/催化剂）与 full 语义不同，
     * 同股同风格同日先 light 后 full 时，若 mode 不进指纹，full 会命中 light 缓存
     * 返回浅度结果。
     */
    String logicHash(InvestStyle style, String dagJson, int debateRounds, int riskRounds, String mode) {
        if (dagJson == null) return null;
        String input = LOGIC_VERSION + "|" + dagJson
            + "|" + style.id()
            + "|" + style.coreBelief()
            + "|" + style.decisionFrame()
            + "|" + debateRounds
            + "|" + riskRounds
            + "|" + (mode != null ? mode : "")
            // **模型也进指纹**：换模型/供应商后，同一天同一只票的旧结果不再等价。
            // 与分析师缓存键同一理由（2026-11-11 的桩污染事故）。
            + "|models=" + modelKey;
        return sha256(input);
    }

    /** Aggregate latest data dates for a stock. */
    String dataFingerprint(String code, Market market) {
        var sb = new StringBuilder();
        sb.append("kline:");
        klineStore.latestDate(code, market, KlinePeriod.DAILY)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|news:");
        newsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|announce:");
        announcementsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|sector:");
        latestSectorDate().ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        return sb.toString();
    }

    private Optional<LocalDate> latestSectorDate() {
        Optional<LocalDate> c = sectorCache.latestDate("eastmoney", "concept");
        Optional<LocalDate> i = sectorCache.latestDate("eastmoney", "industry");
        if (c.isPresent() && i.isPresent())
            return c.get().isAfter(i.get()) ? c : i;
        return c.isPresent() ? c : i;
    }

    /** 供应商给过指纹才有内容；没有就空串（不改变旧键的行为）。 */
    private static String fpOf(String model, String baseUrl) {
        String t = ModelVersion.tokenFor(model, baseUrl);
        return t != null && t.startsWith("fp:") ? "#" + t.substring(3) : "";
    }

    private static String nz(String s) {
        return s == null || s.isBlank() ? "unknown" : s.trim();
    }

    static String sha256(String input) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
