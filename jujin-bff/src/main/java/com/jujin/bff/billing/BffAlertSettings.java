package com.jujin.bff.billing;

/** 账单超时告警配置；未配置 URL 时告警只记 ERROR 日志，不阻塞计费。 */
public record BffAlertSettings(String webhookUrl, String webhookSecret, int timeoutMinutes) {

    public BffAlertSettings {
        webhookUrl = webhookUrl == null ? "" : webhookUrl.strip();
        webhookSecret = webhookSecret == null ? "" : webhookSecret.strip();
        if (webhookSecret.length() > 0 && webhookSecret.length() < 16) {
            throw new IllegalArgumentException("BFF_ALERT_WEBHOOK_SECRET 至少 16 字符");
        }
        if (timeoutMinutes <= 0) timeoutMinutes = 60;
    }

    public static BffAlertSettings fromEnvironment() {
        int minutes;
        try {
            minutes = Integer.parseInt(value("BFF_BILL_RECONCILE_TIMEOUT_MINUTES", "60"));
        } catch (NumberFormatException e) {
            minutes = 60;
        }
        return new BffAlertSettings(value("BFF_ALERT_WEBHOOK_URL", ""),
            value("BFF_ALERT_WEBHOOK_SECRET", ""), minutes);
    }

    private static String value(String key, String fallback) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) v = System.getenv(key);
        return v == null || v.isBlank() ? fallback : v.strip();
    }
}
