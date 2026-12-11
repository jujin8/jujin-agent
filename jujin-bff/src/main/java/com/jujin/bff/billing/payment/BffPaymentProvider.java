package com.jujin.bff.billing.payment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/** 支付渠道适配器；业务层不依赖具体 SDK。 */
public interface BffPaymentProvider {

    record PayLink(String type, String url, String raw) { }
    record Notification(String eventId, String orderId, String status,
                        BigDecimal amount, String raw) { }
    record RefundResult(String refundId, String status, String raw) { }
    record RefundNotification(String eventId, String refundNo, String status, String raw) { }

    String id();

    boolean enabled();

    PayLink create(String orderId, BigDecimal amount, String description);

    /** headers + raw body + parsed form（Alipay 用 form，Wechat 用 body）。 */
    Notification verify(Map<String, String> headers, String body, Map<String, String> form);

    RefundResult refund(String orderId, String refundId, BigDecimal amount, String reason);

    /** 主动回查退款状态；不支持/未配置返回 null。 */
    default RefundResult queryRefund(String refundId) { return null; }

    RefundNotification verifyRefund(Map<String, String> headers, String body, Map<String, String> form);

    /** 渠道账单下载地址；不支持/未配置返回 null。 */
    String billUrl(LocalDate date);
}
