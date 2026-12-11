package com.jujin.bff.billing;

/** 支付渠道配置；从环境/系统属性读取，未配置的渠道保持 disabled。 */
public record BffPaymentSettings(
    String wechatMchId, String wechatAppId, String wechatSerialNo,
    String wechatPrivateKeyPath, String wechatApiV3Key,
    String wechatNotifyUrl, String wechatRefundNotifyUrl,
    String alipayAppId, String alipayPrivateKey, String alipayPublicKey,
    String alipayGateway, String alipayNotifyUrl) {

    public static BffPaymentSettings fromEnvironment() {
        return new BffPaymentSettings(
            value("BFF_WECHAT_MCH_ID", ""), value("BFF_WECHAT_APP_ID", ""),
            value("BFF_WECHAT_SERIAL_NO", ""), value("BFF_WECHAT_PRIVATE_KEY_PATH", ""),
            value("BFF_WECHAT_API_V3_KEY", ""), value("BFF_WECHAT_NOTIFY_URL", ""),
            value("BFF_WECHAT_REFUND_NOTIFY_URL", ""),
            value("BFF_ALIPAY_APP_ID", ""), value("BFF_ALIPAY_PRIVATE_KEY", ""),
            value("BFF_ALIPAY_PUBLIC_KEY", ""),
            value("BFF_ALIPAY_GATEWAY", "https://openapi.alipay.com/gateway.do"),
            value("BFF_ALIPAY_NOTIFY_URL", ""));
    }

    private static String value(String key, String fallback) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v.strip();
    }
}
