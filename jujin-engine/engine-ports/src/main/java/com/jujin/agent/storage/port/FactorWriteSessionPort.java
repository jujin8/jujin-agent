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
    }

    /** local/no-op：调用方仍直接写 SQLite。 */
    FactorWriteSessionPort INLINE = dataVersion -> new Session() {
        @Override public void commit() {}
        @Override public void fail(Throwable cause) {}
    };
}
