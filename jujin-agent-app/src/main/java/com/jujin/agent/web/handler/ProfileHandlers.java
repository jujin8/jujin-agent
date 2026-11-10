package com.jujin.agent.web.handler;

import com.jujin.agent.abilities.support.profile.*;
import com.jujin.agent.web.support.ApiSupport;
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
        private final com.jujin.agent.market.account.AccountStore accounts;

        public GetProfile(@Inject UserProfileStore store,
                          @Inject com.jujin.agent.market.account.AccountStore accounts) {
            this.store = store;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            // 兜底是**当前账户**，不是字面量 "default"：
            // 画像由 ProfileAbility.setup_profile 以 ctx.accountId() 写入，而账户 id 是
            // AccountContext.LOCAL_ID（"local"）—— 过去这里兜 "default"，导致不传 userId
            // 的 GET 必然 404，而画像其实存在。
            String userId = ctx.queryParam("userId").orElse(accounts.currentId());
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
        private final com.jujin.agent.market.account.AccountStore accounts;

        public PutProfile(@Inject UserProfileStore store,
                          @Inject com.jujin.agent.market.account.AccountStore accounts) {
            this.store = store;
            this.accounts = accounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) {
                throw ApiSupport.badRequest("需要 JSON 请求体");
            }

            // userId 缺省 = 当前账户（与 GET 同一规则）；显式传则按传入值写。
            String userId = ApiSupport.strField(body.get("userId"), "userId");
            if (userId == null || userId.isBlank()) {
                userId = accounts.currentId();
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

        /**
         * 解析枚举字段 —— <b>没传用默认值，传错必须报错</b>。
         *
         * <p>这两件事过去混在同一个 {@code return def} 里，后果是：传
         * {@code riskTolerance:"MODERATE"}（枚举里没有这个值）会返回
         * {@code 200 {"success":true}}，而落库的是 CONSERVATIVE。
         * 该字段会经画像进入选股口径（见 {@code StrategyPlugin}/{@code ScoreSlot}），客户端却没有任何
         * 手段发现自己传错了 —— 属于本项目反复踩过的"静默失败"。
         *
         * <p>与 {@code ApiSupport.market()} 同一口径：非法取值一律 400。
         */
        private static <E extends Enum<E>> E parseEnum(Class<E> type, Object raw, E def) {
            if (raw == null) return def;
            try {
                return Enum.valueOf(type, raw.toString().strip().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiSupport.badRequest("无效取值: " + raw + "（" + type.getSimpleName()
                    + " 可选 " + java.util.Arrays.toString(type.getEnumConstants()) + "）");
            }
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
