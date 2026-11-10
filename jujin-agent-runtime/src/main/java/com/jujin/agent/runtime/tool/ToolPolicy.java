package com.jujin.agent.runtime.tool;

/**
 * 工具执行的**时限**。
 *
 * <h2>为什么必须有时限</h2>
 * 模型调用有 deadline（连接 30s、发送 150s、请求 120s），而工具调用**没有任何超时**。
 * 一个卡在 socket read 里的工具会让整轮永远挂住 —— 而心跳照样健康（心跳只证明进程活着），
 * 界面上就是"永远在思考"，服务端日志一切正常。这是最难排查的一种故障。
 *
 * <h2>超时之后工具还在跑怎么办</h2>
 * 只能打断线程（{@code Future.cancel(true)}），而**阻塞 IO 未必响应中断**（比如某些本地调用）。
 * 所以这里只保证"这一轮不再等它"，不保证它停了 —— 真正的兜底是进展看门狗：
 * 超时后如果长时间没有任何实质事件，会话会被标记为"卡住"而不是"正在跑"。
 *
 * @param timeoutMs 单次工具调用时限（≤0 = 不限时，仅用于对照/调试）
 */
public record ToolPolicy(long timeoutMs) {

    /** 默认 120 秒：与模型请求超时同量级，比最慢的合法工具（全市场批量查询）留足余量。 */
    public static final ToolPolicy DEFAULT = new ToolPolicy(120_000);

    /** 不限时（对照用；生产不要用）。 */
    public static final ToolPolicy UNBOUNDED = new ToolPolicy(0);

    public boolean bounded() {
        return timeoutMs > 0;
    }
}
