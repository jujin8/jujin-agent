package com.jujin.agent.runtime.billing;

import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 侧价格表与计价。
 *
 * <p>价格不内置任何“默认值”：没配置模型价格就不出账单（返回 null），
 * 由调用方展示“未计费”，不能猜一个数字。配置形态：
 *
 * <pre>
 * agent.billing.prices = {
 *   "stub-model": {"currency":"CNY","inputPer1m":"1.00",
 *                  "outputPer1m":"2.00","cacheHitPer1m":"0.10"}
 * }
 * agent.billing.price-version = 2026-11-15
 * </pre>
 */
public final class AgentBilling {

    public record Price(String currency, BigDecimal inputPer1m,
                        BigDecimal outputPer1m, BigDecimal cacheHitPer1m) {
        public Price {
            if (currency == null || !currency.matches("[A-Z]{3}")) {
                throw new IllegalArgumentException("价格币种必须是三个大写字母: " + currency);
            }
            if (inputPer1m == null || outputPer1m == null || cacheHitPer1m == null
                    || inputPer1m.signum() < 0 || outputPer1m.signum() < 0
                    || cacheHitPer1m.signum() < 0) {
                throw new IllegalArgumentException("价格必须非负");
            }
        }
    }

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    private static final AgentBilling NONE = new AgentBilling(Map.of(), "unversioned");

    private final Map<String, Price> prices;
    private final String priceVersion;

    private AgentBilling(Map<String, Price> prices, String priceVersion) {
        this.prices = Map.copyOf(prices);
        this.priceVersion = priceVersion == null || priceVersion.isBlank()
            ? "unversioned" : priceVersion.strip();
    }

    public static AgentBilling none() {
        return NONE;
    }

    /** 空 JSON = 不出账单；有配置但格式非法则启动失败，不能静默按免费跑。 */
    public static AgentBilling fromJson(String json, String priceVersion) {
        if (json == null || json.isBlank()) return NONE;
        JsonObject root = JsonUtils.parseObject(json);
        if (root == null) throw new IllegalArgumentException("agent.billing.prices 不是 JSON 对象");
        var out = new LinkedHashMap<String, Price>();
        for (String model : root.keySet()) {
            JsonObject item = root.getObject(model);
            if (item == null) throw new IllegalArgumentException("模型价格必须是对象: " + model);
            String currency = value(item, "currency", "CNY");
            out.put(model, new Price(currency,
                decimal(item, "inputPer1m"),
                decimal(item, "outputPer1m"),
                decimal(item, "cacheHitPer1m")));
        }
        return out.isEmpty() ? NONE : new AgentBilling(out, priceVersion);
    }

    /** 本轮没有可计费用量时返回 null；未知模型也返回 null（不猜价格）。 */
    public AgentBill quote(String model, ModelUsage usage) {
        if (usage == null || model == null || model.isBlank()) return null;
        if (usage.inputTokens() <= 0 && usage.outputTokens() <= 0
                && usage.cacheCreationTokens() <= 0 && usage.cacheReadTokens() <= 0) {
            return null;
        }
        Price price = prices.get(model);
        if (price == null) return null;

        long input = Math.max(0, usage.inputTokens());
        long cacheRead = Math.min(input, Math.max(0, usage.cacheReadTokens()));
        long nonCached = Math.max(0, input - cacheRead);
        BigDecimal amount = price.inputPer1m().multiply(BigDecimal.valueOf(nonCached))
            .add(price.outputPer1m().multiply(BigDecimal.valueOf(
                Math.max(0, usage.outputTokens()))))
            .add(price.cacheHitPer1m().multiply(BigDecimal.valueOf(cacheRead)))
            .divide(MILLION, 8, RoundingMode.HALF_UP);
        return new AgentBill(amount, price.currency(), priceVersion, usage,
            List.of(new AgentBill.ModelUsageLine(model, usage)));
    }

    public String priceVersion() {
        return priceVersion;
    }

    private static BigDecimal decimal(JsonObject o, String key) {
        String raw = o.getString(key);
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("缺少价格字段: " + key);
        try {
            return new BigDecimal(raw.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("价格字段不是数字: " + key + "=" + raw);
        }
    }

    private static String value(JsonObject o, String key, String fallback) {
        String v = o.getString(key);
        return v == null || v.isBlank() ? fallback : v.strip();
    }
}
