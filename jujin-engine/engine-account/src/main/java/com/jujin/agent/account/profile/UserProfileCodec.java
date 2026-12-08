package com.jujin.agent.account.profile;

import com.jujin.freeway.commons.json.JsonObject;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.regex.Pattern;

/** Pure profile schema validation and JSON codec shared by local and cloud stores. */
public final class UserProfileCodec {

    public static final int FORMAT_VERSION = 1;
    private static final Pattern USER_ID_PATTERN =
        Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    private UserProfileCodec() {}

    public static boolean isValidUserId(String userId) {
        return userId != null && USER_ID_PATTERN.matcher(userId).matches();
    }

    public static InvestorProfile parseProfile(Object jsonObj) {
        if (!(jsonObj instanceof JsonObject json)) {
            throw new IllegalArgumentException("Expected JsonObject, got: " + jsonObj.getClass());
        }
        String userId = text(json, "userId");
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("profile 缺 userId");
        return new InvestorProfile(
            userId,
            enumOrNull(InvestorProfile.RiskTolerance.class, text(json, "riskTolerance")),
            enumOrNull(InvestorProfile.InvestmentHorizon.class, text(json, "horizon")),
            styleOrNull(text(json, "style")),
            decimalOrNull(text(json, "totalCapital")),
            decimalOrNull(text(json, "maxSinglePosition")),
            dateOrNull(text(json, "createdAt")),
            dateOrNull(text(json, "updatedAt"))
        );
    }

    private static String text(JsonObject json, String key) {
        Object value = json.get(key);
        if (value == null) return null;
        String text = String.valueOf(value);
        return text.isBlank() || "null".equals(text) ? null : text;
    }

    private static <E extends Enum<E>> E enumOrNull(Class<E> type, String raw) {
        if (raw == null) return null;
        try { return Enum.valueOf(type, raw); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("未知枚举值 " + type.getSimpleName() + ": " + raw, e);
        }
    }

    private static InvestorProfile.InvestmentStyle styleOrNull(String raw) {
        if (raw == null) return null;
        if ("BALANCED".equals(raw)) return InvestorProfile.InvestmentStyle.TREND;
        return enumOrNull(InvestorProfile.InvestmentStyle.class, raw);
    }

    private static BigDecimal decimalOrNull(String raw) {
        if (raw == null) return null;
        try { return new BigDecimal(raw); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("非法数值: " + raw, e); }
    }

    private static LocalDateTime dateOrNull(String raw) {
        if (raw == null) return null;
        try { return LocalDateTime.parse(raw); }
        catch (RuntimeException e) { return null; }
    }
}
