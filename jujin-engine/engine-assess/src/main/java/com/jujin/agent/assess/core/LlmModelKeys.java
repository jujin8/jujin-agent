package com.jujin.agent.assess.core;

import com.jujin.agent.llm.ModelVersion;

/**
 * 诊断缓存指纹里的模型键拼接 —— 全局基线与账户生效键共用，避免两处漂移。
 */
public final class LlmModelKeys {

    private LlmModelKeys() {}

    /** 与历史 DiagnosisFreshness 完全相同的拼接格式。 */
    public static String compose(String fastModel, String deepModel, String thinkingModel,
                                 String baseUrl) {
        return nz(fastModel) + ":" + nz(deepModel) + ":" + nz(thinkingModel)
            + "@" + nz(baseUrl)
            + fpOf(fastModel, baseUrl) + fpOf(deepModel, baseUrl) + fpOf(thinkingModel, baseUrl);
    }

    /** 供应商给过指纹才有内容；没有就空串（不改变旧键的行为）。 */
    private static String fpOf(String model, String baseUrl) {
        String t = ModelVersion.tokenFor(model, baseUrl);
        return t != null && t.startsWith("fp:") ? "#" + t.substring(3) : "";
    }

    static String nz(String s) {
        return s == null || s.isBlank() ? "unknown" : s.trim();
    }
}
