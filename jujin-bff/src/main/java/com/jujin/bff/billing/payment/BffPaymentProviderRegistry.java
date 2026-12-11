package com.jujin.bff.billing.payment;


import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 按 provider id 路由；未启用的渠道返回空。 */
public final class BffPaymentProviderRegistry {

    private final Map<String, BffPaymentProvider> providers = new LinkedHashMap<>();

    public BffPaymentProviderRegistry(BffWechatPayProvider wechat, BffAlipayProvider alipay) {
        providers.put(wechat.id(), wechat);
        providers.put(alipay.id(), alipay);
    }

    /** 测试/嵌入：任意渠道实现。 */
    public BffPaymentProviderRegistry(java.util.List<BffPaymentProvider> providers) {
        if (providers != null) {
            for (var provider : providers) this.providers.put(provider.id(), provider);
        }
    }

    public Optional<BffPaymentProvider> enabled(String id) {
        if (id == null) return Optional.empty();
        var provider = providers.get(id.strip().toLowerCase(java.util.Locale.ROOT));
        return provider != null && provider.enabled() ? Optional.of(provider) : Optional.empty();
    }

    public Optional<BffPaymentProvider> any(String id) {
        return id == null ? Optional.empty()
            : Optional.ofNullable(providers.get(id.strip().toLowerCase(java.util.Locale.ROOT)));
    }
}
