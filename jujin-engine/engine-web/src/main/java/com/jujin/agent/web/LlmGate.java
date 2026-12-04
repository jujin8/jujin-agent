package com.jujin.agent.web;

import com.jujin.agent.runtime.config.LocalProfile;
import com.jujin.freeway.http.route.PathPattern;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * LLM 门控 —— 未配置模型时，对**依赖模型的端点**统一返回 503。
 *
 * <h2>清单从注册表派生，不手写</h2>
 * 此前这里是两张手写清单：26 条 {@code PathPattern} 白名单 + 8 条硬编码例外
 * （{@code /api/analysis/history} 这类静态路径会被 {@code /api/analysis/{code}}
 * 模板吞掉，于是要为它们开洞）。代价是**新增一个 LLM 端点要改两处** ——
 * 路由和清单；漏了清单，线上就是"没配 key 时这个端点 500 而不是 503+指引"。
 *
 * <p>现在只剩一处：{@code HttpModule.addLlm(...)} 注册时记下路径，
 * 启动钩子把所有已注册路由交给 {@link #install}，本类据此生成匹配器。
 * 静态例外也自动得出 —— 已注册且不是 LLM 路由的路径，精确匹配即放行。
 */
public final class LlmGate {

    private LlmGate() {}

    /** 统一帮助文案 — 未配置 LLM 时的 503 响应体。 */
    public static final Map<String, Object> HELP = buildHelp();

    private static Map<String, Object> buildHelp() {
        var m = new LinkedHashMap<String, Object>();
        m.put("error", "LLM not configured");
        // 稳定机器码：前端/客户端不应靠英文文案判断该走 setup 还是提示管理员。
        m.put("code", "LLM_NOT_CONFIGURED");
        if (LocalProfile.isLocal()) {
            m.put("help", "请打开 /setup 完成模型设置（测试连接后保存到当前账户，立即生效）；"
                + "也可以到「设置 → API 密钥」修改账户或全局配置");
            m.put("setupUrl", "/setup");
        } else {
            m.put("help", "企业版由运维配置模型：请设置环境变量 LLM_API_KEY / LLM_BASE_URL / "
                + "LLM_FAST_MODEL / LLM_DEEP_MODEL / LLM_BACKUP_URL，或联系管理员");
        }
        return Map.copyOf(m);
    }

    /** 依赖模型的路径模板（由 addLlm 注册时收集）。 */
    private static volatile List<String> llmPaths = List.of();
    /** 已注册的**全部**路径；用于精确命中优先于模板匹配。 */
    private static volatile Set<String> registeredPaths = Set.of();
    private static volatile List<PathPattern> llmPatterns = List.of();
    private static volatile boolean installed;

    /**
     * 安装路由清单 —— 启动钩子里调一次。
     *
     * @param llmPaths        经 {@code addLlm} 注册的路径（有序）
     * @param allRegisteredPaths 全部已注册路由路径（含静态端点）
     */
    public static synchronized void install(Collection<String> llmPaths,
                                            Collection<String> allRegisteredPaths) {
        LlmGate.llmPaths = List.copyOf(llmPaths);
        LlmGate.registeredPaths = Set.copyOf(allRegisteredPaths);
        LlmGate.llmPatterns = LlmGate.llmPaths.stream().map(PathPattern::new).toList();
        installed = true;
    }

    /** LLM 依赖路径原文（只读；供路由守护测试比对）。 */
    public static List<String> llmPathStrings() {
        return llmPaths;
    }

    /**
     * 判断请求路径是否依赖 LLM。
     *
     * <p>顺序：**精确命中已注册的非 LLM 路径 → 放行**（这条替代了旧的 8 条硬编码例外），
     * 否则看是否匹配某个 LLM 模板。
     */
    public static boolean isLlmPath(String path) {
        String p = normalize(path);
        if (p == null) return false;
        if (!installed) return false;            // 未安装 = 门控不生效（只在启动早期）
        if (registeredPaths.contains(p) && !llmPaths.contains(p)) return false;
        for (var pattern : llmPatterns) {
            if (pattern.match(p) != null) return true;
        }
        return false;
    }

    /** 去尾斜杠（/api/analysis/history/ 与无斜杠同义）。 */
    private static String normalize(String path) {
        if (path == null) return null;
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }
}
