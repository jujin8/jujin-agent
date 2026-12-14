package com.jujin.agent.storage.port;

/**
 * 一次预计算写入的版本会话。
 *
 * <p>local 使用 {@link #INLINE}（写入原有 SQLite）；cloud 适配器把本次写入落到
 * 独立 ingest，全部成功后才 promote，失败则保留旧 active version。
 */
public interface FactorWriteSessionPort {

    Session begin(String dataVersion);

    interface Session {
        void commit();
        void fail(Throwable cause);

        /**
         * 在本次写入会话作用域内执行（如 writer 线程写入）。
         *
         * <p>会话状态按线程绑定（cloud 适配器用 ThreadLocal 区分 staging ingest），
         * 派生线程必须经此入口写入，否则会回落到 active ingest —— 旧实现下
         * pref-writer / tech-writer 的写入从未进入 staging。默认实现直接执行，
         * 对本地/无状态会话等价于 no-op。
         */
        default void runScoped(Runnable work) { work.run(); }
    }

    /** 无状态空会话（local / 未开启版本会话的调用）。 */
    Session INLINE_SESSION = new Session() {
        @Override public void commit() {}
        @Override public void fail(Throwable cause) {}
    };

    /** local/no-op：调用方仍直接写 SQLite。 */
    FactorWriteSessionPort INLINE = dataVersion -> INLINE_SESSION;
}
