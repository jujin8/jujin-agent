package com.jujin.agent.runtime.billing;

import com.jujin.agent.runtime.core.ModelUsage;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Agent 侧一轮的账单 —— 契约见 {@code docs/bff-agent-chat-contract.md} 的
 * {@code turn_end.billing}。
 *
 * <p>为什么账单在 Agent：只有 Agent 看得到每次 provider 调用的真实 usage；
 * BFF 只负责钱包入账，不再重新计价。金额用 {@link BigDecimal}，不经过浮点。
 *
 * <p>这是 V1 的**计价落点**：本轮所有 LLM 调用的聚合用量 + 按 Agent 价格表算出的金额。
 * 具体价格表/账本实现可以后置，但金额、币种、价格版本和用量明细必须在同一个值对象里，
 * 不能把“用了多少”和“该收多少”拆成两份各自演化。
 */
public record AgentBill(BigDecimal amount, String currency, String priceVersion,
                        ModelUsage usage, List<ModelUsageLine> usageByModel) {

    public AgentBill {
        if (amount == null || amount.signum() < 0) {
            throw new IllegalArgumentException("账单金额必须非负");
        }
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("币种必须是三个大写字母: " + currency);
        }
        if (priceVersion == null || priceVersion.isBlank()) {
            throw new IllegalArgumentException("价格版本不能为空");
        }
        usage = usage == null ? ModelUsage.empty() : usage;
        if (usageByModel == null) {
            usageByModel = List.of();
        } else {
            for (var line : usageByModel) {
                if (line == null) {
                    throw new IllegalArgumentException("用量明细不能包含 null");
                }
            }
            usageByModel = List.copyOf(usageByModel);
        }
    }

    /** 一条按模型拆分的用量；fallback / 多模型时使用。 */
    public record ModelUsageLine(String model, ModelUsage usage) {
        public ModelUsageLine {
            if (model == null || model.isBlank()) {
                throw new IllegalArgumentException("用量明细缺少模型名");
            }
            if (usage == null) {
                throw new IllegalArgumentException("用量明细缺少 usage: " + model);
            }
        }
    }

    /** 契约里的 `billing` 对象；金额用十进制字符串。usage 由 turn_end 另带。 */
    public Map<String, Object> toMap() {
        return Map.of(
            "amount", amount.toPlainString(),
            "currency", currency,
            "priceVersion", priceVersion);
    }

}
