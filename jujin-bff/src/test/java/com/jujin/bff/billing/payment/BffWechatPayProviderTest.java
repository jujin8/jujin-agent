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

    @Test
    void refundErrorClassificationKeepsRetryableErrorsUnknown() {
        assertTrue(BffWechatPayProvider.isUnknownRefundError(500, "SYSTEM_ERROR"));
        assertTrue(BffWechatPayProvider.isUnknownRefundError(429, "FREQUENCY_LIMITED"));
        assertTrue(BffWechatPayProvider.isUnknownRefundError(400, "SYSTEM_ERROR"));
        assertTrue(BffWechatPayProvider.isUnknownRefundError(408, "INVALID_REQUEST"));
        assertFalse(BffWechatPayProvider.isUnknownRefundError(400, "PARAM_ERROR"));
        assertFalse(BffWechatPayProvider.isUnknownRefundError(404, "RESOURCE_NOT_EXISTS"));
    }
}
