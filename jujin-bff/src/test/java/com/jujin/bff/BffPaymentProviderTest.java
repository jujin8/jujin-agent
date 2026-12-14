package com.jujin.bff;

import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.billing.BffPaymentSettings;
import com.jujin.bff.billing.payment.BffAlipayProvider;
import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.billing.payment.BffWechatPayProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffPaymentProviderTest {

    @Test
    void unconfiguredProvidersStayDisabledAndCannotCreateLinks() {
        var settings = new BffPaymentSettings("", "", "", "", "", "", "",
            "", "", "", "https://openapi.alipay.com/gateway.do", "", 300);
        var wechat = new BffWechatPayProvider(settings);
        var alipay = new BffAlipayProvider(settings);
        var registry = new BffPaymentProviderRegistry(wechat, alipay);

        assertFalse(wechat.enabled());
        assertFalse(alipay.enabled());
        assertTrue(registry.enabled("wechat").isEmpty());
        assertTrue(registry.enabled("alipay").isEmpty());
        assertThrows(BffPaymentException.class, () ->
            wechat.create("t1", new java.math.BigDecimal("1.00"), "topup"));
        assertThrows(BffPaymentException.class, () ->
            alipay.create("t1", new java.math.BigDecimal("1.00"), "topup"));
    }
}
