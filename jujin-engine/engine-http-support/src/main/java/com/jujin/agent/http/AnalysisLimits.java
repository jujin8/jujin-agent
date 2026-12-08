package com.jujin.agent.http;

import com.jujin.agent.http.support.ApiSupport;

/**
 * 分析类请求的规模上限 —— <b>单点定义</b>。
 *
 * <p>为什么集中：批量诊断与跨股对比是两处独立 handler，历史上各自维护过上限
 * （都是 10），两份常量必然漂移 —— 与 {@link LlmGate} 类注释记录的
 * "两份 503 路径清单漂移"是同一类问题。上限只该有一个真相。
 *
 * <p>为什么是 5：每只股票触发一次完整诊断（full 档 27 次 LLM 调用、2–5 分钟）。
 * 一次 10 只会把单次请求拉到半小时量级并成倍放大费用，而用户真正的用法是
 * "看几只重点票"，不是全自选批量跑。超过上限时**显式拒绝**而不是静默截断 ——
 * 截断会让调用方以为"跑全了"，是 jujin 反复出现过的降级陷阱。
 */
public final class AnalysisLimits {

    private AnalysisLimits() {}

    /** 单次请求允许的完整诊断只数上限（批量诊断 / 跨股对比共用）。 */
    public static final int MAX_DIAGNOSIS_CODES = 5;

    /**
     * 校验诊断只数。
     *
     * @param count 本次请求涉及的股票数
     * @param what  用于错误文案的动作名（如"自选股批量诊断"）
     * @throws ApiException 400，附带上限与替代建议
     */
    public static void requireDiagnosisBatch(int count, String what) {
        if (count > MAX_DIAGNOSIS_CODES) {
            throw ApiSupport.badRequest(
                what + " 涉及 " + count + " 只，超限（最多 " + MAX_DIAGNOSIS_CODES
                    + " 只）—— 每只一次完整 LLM 诊断（2–5 分钟/只），请分批；"
                    + "只需排序/筛选请改用批量评分（不调 LLM）");
        }
    }
}
