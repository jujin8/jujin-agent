package com.jujin.agent.web.handler;

import com.jujin.agent.abilities.support.profile.*;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 画像相关的HTTP端点
 */
public final class ProfileHandlers {

    private ProfileHandlers() {}

    /**
     * 获取用户画像 GET /api/profile
     */
    public static final class GetProfile implements RouteHandler {
        private final UserProfileStore store;

        public GetProfile(@Inject UserProfileStore store) {
            this.store = store;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String userId = ctx.queryParam("userId").orElse("default");
            if (!UserProfileStore.isValidUserId(userId)) {
                throw ApiSupport.badRequest("userId 非法");
            }

            var profile = store.load(userId);
            if (profile.isEmpty()) {
                throw ApiSupport.notFound("画像不存在: " + userId);
            }

            ctx.sendJson(200, profile.get());
        }
    }

    /**
     * 保存用户画像 PUT /api/profile
     */
    public static final class PutProfile implements RouteHandler {
        private final UserProfileStore store;

        public PutProfile(@Inject UserProfileStore store) {
            this.store = store;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                throw ApiSupport.badRequest("需要 JSON 请求体");
            }

            // 简单验证（实际应该用完整的反序列化）
            String userId = ApiSupport.strField(body.get("userId"), "userId");
            if (userId == null || userId.isBlank()) {
                throw ApiSupport.badRequest("缺少 userId");
            }
            if (!UserProfileStore.isValidUserId(userId)) {
                throw ApiSupport.badRequest("userId 非法");
            }

            var now = LocalDateTime.now();
            var profile = new InvestorProfile(
                userId,
                parseEnum(InvestorProfile.RiskTolerance.class, body.get("riskTolerance"),
                    InvestorProfile.RiskTolerance.CONSERVATIVE),
                parseEnum(InvestorProfile.InvestmentHorizon.class, body.get("horizon"),
                    InvestorProfile.InvestmentHorizon.LONG_TERM),
                parseEnum(InvestorProfile.InvestmentStyle.class, body.get("style"),
                    InvestorProfile.InvestmentStyle.VALUE),
                toBigDecimal(body.get("totalCapital"), 100),
                toBigDecimal(body.get("maxSinglePosition"), 20),
                now, now);
            if (!profile.isValid()) {
                throw ApiSupport.badRequest(
                    "画像校验失败: totalCapital>0 且 maxSinglePosition<=totalCapital");
            }
            store.save(profile);
            ctx.sendJson(200, Map.of("success", true));
        }

        private static <E extends Enum<E>> E parseEnum(Class<E> type, Object raw, E def) {
            if (raw == null) return def;
            try { return Enum.valueOf(type, raw.toString().toUpperCase()); }
            catch (Exception e) { return def; }
        }

        private static BigDecimal toBigDecimal(Object raw, double def) {
            if (raw instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
            if (raw instanceof String s && !s.isBlank()) {
                try { return new BigDecimal(s); } catch (Exception ignored) {}
            }
            return BigDecimal.valueOf(def);
        }
    }


    // ── 2026-11-05：多轮引导状态机已退场 ──────────────────────
    // 原先这里有 StartGuidance / AnswerGuidance / ConfirmProfile 三个 handler，
    // 背后是 ProfileGuidanceAgent（390 行固定问卷脚本）+ ConversationSession（服务端存"第几步"）。
    // agent 化后由模型从对话里提取字段、一次写画像（见 ProfileAbility.setup_profile），
    // 不再需要"服务端记进度"这条平行路径 —— 两套画像逻辑必然漂移。
}
