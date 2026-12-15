package com.jujin.bff.billing.payment;

import com.wechat.pay.java.service.refund.model.Status;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffWechatPayProviderTest {

    @Test
    void refundStatusNormalizationTreatsClosedAndAbnormalAsFailed() {
        assertEquals("SUCCESS", BffWechatPayProvider.normalizeRefundStatus(Status.SUCCESS));
        assertEquals("PROCESSING", BffWechatPayProvider.normalizeRefundStatus(Status.PROCESSING));
        assertEquals("FAILED", BffWechatPayProvider.normalizeRefundStatus(Status.CLOSED));
        assertEquals("FAILED", BffWechatPayProvider.normalizeRefundStatus(Status.ABNORMAL));
        assertEquals("PROCESSING", BffWechatPayProvider.normalizeRefundStatus(null));
    }
}
