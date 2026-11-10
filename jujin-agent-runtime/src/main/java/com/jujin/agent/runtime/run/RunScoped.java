package com.jujin.agent.runtime.run;

/**
 * "我这次调用属于哪条 run" —— 让执行方在图里认出自己。
 *
 * <h2>为什么不用新参数</h2>
 * 把 runId 一路传进 {@code DiagnosisPort.full(...)} 会改动端口签名，牵连所有假实现；
 * 而**监听器本来就是一次 run 一个**，它就是现成的"这次调用的身份"。
 * 实现方（`DiagnosisRunService`）让监听器同时实现本接口，图执行侧用
 * {@code listener instanceof RunScoped} 取 runId 写进 {@code FlowContext}，
 * 再由节点边界的取消检查读取。
 *
 * <p>这不是"隐式全局状态"：身份仍随调用传递，只是搭了已有的便车。
 */
public interface RunScoped {

    /** 本次调用所属的 run。 */
    RunId runId();
}
