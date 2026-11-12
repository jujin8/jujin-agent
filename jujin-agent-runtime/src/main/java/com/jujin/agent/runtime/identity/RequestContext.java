package com.jujin.agent.runtime.identity;

import java.lang.ScopedValue;
import java.util.Objects;
import java.util.Optional;

/**
 * 请求级租户上下文。
 *
 * <p>用 JDK 25 {@link ScopedValue}，不用 ThreadLocal：
 * <ul>
 *   <li>HTTP 入口用 {@link #call(RequestAccount, ScopedValue.CallableOp)} 包住整次请求；</li>
 *   <li>业务代码通过 {@link #require()} 取账户，**缺失即失败**，绝不回落到 local；</li>
 *   <li>值只在该请求作用域内可见，虚拟线程子线程可按 JDK 语义继承；</li>
 *   <li>普通线程池不会自动继承，异步任务必须显式传 {@link RequestAccount}，
 *       或用 Freeway {@code ContextExecutor} 绑定 key。</li>
 * </ul>
 *
 * <p>刻意不提供可写的全局 current：入口层只能在一次请求边界内开作用域，
 * 这样两个用户并发时不可能互相覆盖账户。
 */
public final class RequestContext {

    private static final ScopedValue<RequestAccount> CURRENT = ScopedValue.newInstance();

    private RequestContext() { }

    /** 在账户作用域内执行有返回值的任务；嵌套调用会自然覆盖并在返回后恢复外层。 */
    public static <T, X extends Throwable> T call(
            RequestAccount account, ScopedValue.CallableOp<? extends T, X> work) throws X {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(work, "work");
        return ScopedValue.where(CURRENT, account).call(work);
    }

    /** 在账户作用域内执行无返回值任务。 */
    public static void run(RequestAccount account, Runnable work) {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(work, "work");
        ScopedValue.where(CURRENT, account).run(work);
    }

    /** 当前请求账户；没有作用域时为空。 */
    public static Optional<RequestAccount> current() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /**
     * 当前请求账户；没有作用域直接失败。
     *
     * <p>这是给 Handler/Service 用的硬约束：忘记绑定上下文必须立刻暴露，
     * 不能悄悄用一个默认账户继续跑。
     */
    public static RequestAccount require() {
        return current().orElseThrow(() ->
            new IllegalStateException("缺少请求级账户上下文（RequestContext.require）"));
    }
}
