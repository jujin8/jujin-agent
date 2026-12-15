package com.jujin.bff.billing.payment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/** 支付渠道适配器；业务层不依赖具体 SDK。 */
public interface BffPaymentProvider {

    record PayLink(String type, String url, String raw) { }
    record Notification(String eventId, String orderId, String status,
                        BigDecimal amount, String raw) { }
    /**
     * 退款结果。status 语义（服务层统一按大写比较）：
     * <ul>
     *   <li>{@code SUCCESS}：渠道确认已退款；</li>
     *   <li>{@code PROCESSING}：渠道已受理处理中；</li>
     *   <li>{@code FAILED}：渠道明确拒绝或终态失败，可安全回退钱包；</li>
     *   <li>{@code NOT_FOUND}：仅查询结果，渠道查无此退款单。</li>
     * </ul>
     * 空状态或其他值视为结果未知；抛出异常表示网络/超时/5xx/系统错误等未知结果，
     * 调用方必须保持 REFUNDING，不得按失败回退钱包。
     */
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

    /**
     * 带订单号的退款状态回查（支付宝按 out_trade_no + out_request_no 查询）。
     * 默认回落到单参实现，保持各渠道适配器兼容。
     */
    default RefundResult queryRefund(String orderId, String refundId) {
        return queryRefund(refundId);
    }

    RefundNotification verifyRefund(Map<String, String> headers, String body, Map<String, String> form);

    /** 渠道账单下载地址；不支持/未配置返回 null。 */
    String billUrl(LocalDate date);
}
