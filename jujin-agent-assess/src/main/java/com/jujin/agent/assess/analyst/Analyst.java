package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.DagNode;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.freeway.flow.FlowContext;

/** A single node in the diagnosis DAG. Reads from FlowContext, writes results back. */
public interface Analyst extends DagNode {
    void analyze(FlowContext ctx);

    /**
     * **定向追问**：带着一个具体问题重新唤起本分析师。
     *
     * <p>与 {@link #analyze} 的关键区别：**不写任何 ctx 键**。
     * 管线契约是静态声明（每节点一套键），追问若回写会污染原始快照；
     * 答案只回到调用方（manager 的 LLM 对话）里。
     *
     * @return 一句话答案；失败时返回可读原因，**不抛**
     */
    String ask(FlowContext ctx, String question);

    /** DAG node name, e.g. "technical", "sentiment". */
    String role();

    /** Human-readable label; 唯一来源是 RoleCatalog。 */
    default String label() { return RoleCatalog.STANDARD.label(role()); }

    @Override default String node() { return role(); }
}
