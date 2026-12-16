package com.jujin.bff.port;

import com.jujin.bff.model.BffTopup;

import java.io.IOException;

/**
 * 充值退款的原子状态 + 钱包资金操作。
 *
 * <p>退款跨“订单状态 + 钱包扣款 + 流水”三处写入，按语句逐步执行会出现崩溃窗口：
 * 例如订单已 REFUNDING 但钱包未扣，随后渠道 SUCCESS 回调把订单标 REFUNDED，
 * 等于凭空退款。实现必须在一个数据库事务内完成两步。
 */
public interface BffAtomicRefundStore {

    /**
     * PAID → REFUNDING 并且扣回钱包余额（同一事务）。
     *
     * <p>幂等：状态已是 REFUNDING/REFUNDED 时直接返回当前订单，不动钱包；
     * 非 PAID 也只返回当前订单，由服务层判定 409。余额不足抛
     * {@link com.jujin.bff.model.BffInsufficientFundsException}，整笔回滚，订单仍 PAID。
     */
    BffTopup beginRefundAndDebit(String id, String refundRef, String reason)
            throws IOException;

    /** 兼容旧调用：不记录退款原因。 */
    default BffTopup beginRefundAndDebit(String id, String refundRef) throws IOException {
        return beginRefundAndDebit(id, refundRef, "");
    }

    /**
     * REFUNDING → PAID 并且把退款扣掉的金额加回钱包（同一事务）。
     *
     * <p>幂等：状态不是 REFUNDING 时直接返回；钱包加回按 reference 去重。
     * 保留 refund_ref，晚到的 FAILED 回调仍能按退款号找到订单。
     *
     * <p>只有确实存在该次退款的扣款流水时才加回 —— 旧实现可能留下
     * “REFUNDING 但钱包未扣”的存量行，直接 credit 会凭空造钱。
     */
    BffTopup revertRefundAndCredit(String id) throws IOException;

    /** 带 refundRef 围栏的回滚：旧退款回调不得回滚新退款。 */
    default BffTopup revertRefundAndCredit(String id, String refundRef) throws IOException {
        return revertRefundAndCredit(id);
    }

    /**
     * generic（无外部渠道）退款的崩溃收尾（同一事务）。
     *
     * <p>REFUNDING 订单没有渠道可回查：按扣款流水是否存在决定终态 ——
     * 有扣款 → REFUNDED；没有扣款（旧代码崩溃留下的存量行）→ 直接回 PAID，
     * 绝不能标成已退款。
     */
    BffTopup reconcileGenericRefund(String id) throws IOException;

    default BffTopup reconcileGenericRefund(String id, String refundRef) throws IOException {
        return reconcileGenericRefund(id);
    }
}
