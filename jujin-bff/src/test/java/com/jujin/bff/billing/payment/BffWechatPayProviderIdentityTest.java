package com.jujin.bff.billing.payment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 微信回调渠道身份判定（mchid + appid）。
 *
 * <p>verify() 需要真实商户私钥/APIv3 key 才能构造 NotificationParser，HTTP 层难以
 * 直接注入伪造通知；因此把判定抽成可测的静态方法，锁定“缺失/不匹配一律 false”。
 */
class BffWechatPayProviderIdentityTest {

    @Test
    void acceptsWhenMerchantAndAppBothMatch() {
        assertTrue(BffWechatPayProvider.identityMatches(
            "1900000109", "wx-app-0001", "1900000109", "wx-app-0001"));
    }

    @Test
    void rejectsMerchantIdMismatch() {
        assertFalse(BffWechatPayProvider.identityMatches(
            "1900000109", "wx-app-0001", "1900000999", "wx-app-0001"));
    }

    @Test
    void rejectsAppIdMismatch() {
        assertFalse(BffWechatPayProvider.identityMatches(
            "1900000109", "wx-app-0001", "1900000109", "wx-other-app"));
    }

    @Test
    void rejectsMissingNotifiedIdentity() {
        assertFalse(BffWechatPayProvider.identityMatches("1900000109", "wx-app-0001", null, "wx-app-0001"));
        assertFalse(BffWechatPayProvider.identityMatches("1900000109", "wx-app-0001", "1900000109", null));
        assertFalse(BffWechatPayProvider.identityMatches("1900000109", "wx-app-0001", "", ""));
    }

    @Test
    void rejectsBlankConfiguredIdentityEvenIfNotificationBlank() {
        // fail-closed：配置缺失时不能因为“通知也是空”就放行。
        assertFalse(BffWechatPayProvider.identityMatches("", "", "", ""));
        assertFalse(BffWechatPayProvider.identityMatches(null, null, null, null));
        assertFalse(BffWechatPayProvider.identityMatches("1900000109", "", "1900000109", ""));
    }
}
