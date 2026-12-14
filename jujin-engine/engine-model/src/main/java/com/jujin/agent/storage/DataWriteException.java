package com.jujin.agent.storage;

/**
 * **写失败**（不是"写了 0 条"）。
 *
 * <p>为什么必须区分：存储层过去把写异常 catch 成返回 0；0 在下游的含义是
 * "这一批没有新数据 / 全部去重"，采集链于是把磁盘满、库损坏记成“采集成功”，
 * 报表与进度看起来完全正常。写失败必须让调用方看到失败，由它决定重试或降级。
 */
public final class DataWriteException extends RuntimeException {

    private final String target;

    public DataWriteException(String target, String message, Throwable cause) {
        super(message + "（写入目标: " + target + "）", cause);
        this.target = target;
    }

    /** 被写对象，如 {@code bars:600519}、{@code adj_factor:600519}。 */
    public String target() {
        return target;
    }
}
