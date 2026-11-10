package com.jujin.agent.assess.flow;

import com.jujin.freeway.flow.Graph;
import com.jujin.freeway.flow.GraphSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * 图定义**从哪来** —— 只负责把 classpath 上的 JSON 读成 {@link Graph}，
 * 并回答"这张图引用了哪些 {@code @name}"。
 *
 * <h2>为什么单独一个类</h2>
 * 原先读 JSON、缓存、交叉校验、注册 handler 全挤在 `PipelineAssembly` 里，而它同时握着
 * 20 个具体节点 —— "图没被正确加载"和"某个节点没被注册"两种错混在一条异常里。
 * 拆开之后：**图是数据**（本类），**谁来实现名字**是装配（`PipelineAssembly`）。
 *
 * <p>{@link #validateAgainst} 刻意把"供给集合"当参数传进来，而不是自己去问节点：
 * 这样换一张图（JSON）不需要动任何节点代码，只有引用了没有的名字时才在装配期报错，
 * 且报错里直接列出缺的名字 —— 这类错 90% 是"轮数配置与图不一致"。
 */
public final class GraphSource {

    private static final Logger LOG = LoggerFactory.getLogger(GraphSource.class);

    /** 默认图资源（可换成别的图，或测试里换成小图）。 */
    public static final String DEFAULT_RESOURCE = "graphs/stock-diagnosis.json";

    private final String resource;
    private volatile String json;
    private volatile Graph graph;

    public GraphSource() {
        this(DEFAULT_RESOURCE);
    }

    public GraphSource(String resource) {
        this.resource = resource;
    }

    /** 加载并缓存图（首次调用读 classpath；并发首诊由 synchronized 串行）。 */
    public synchronized Graph graph() {
        Graph g = graph;
        if (g != null) return g;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("图定义不存在：" + resource
                    + "（打包后应位于 BOOT-INF/classes 下）");
            }
            json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            graph = GraphSpec.fromText(json).create();
            LOG.info("[flow] 已加载图 {}（{} 个节点）", resource, graph.nodes().size());
            return graph;
        } catch (IOException e) {
            throw new IllegalStateException("读取图定义失败：" + resource, e);
        }
    }

    /** 原始 JSON（界面展示 / 缓存重放用），随 {@link #graph()} 一起就绪。 */
    public String json() {
        graph();
        return json;
    }

    /** 图里 {@code @name} 引用到的全部任务名（{@code @} 前缀已去掉）。 */
    public Set<String> referencedTasks() {
        Set<String> names = new HashSet<>();
        for (var node : graph().nodes().values()) {
            var task = node.task();
            if (task != null && task.isHandlerRef()) {
                names.add(task.description().substring(1));
            }
        }
        return names;
    }

    /**
     * 交叉校验：图引用的每个名字都必须有人供给。
     *
     * @param supplied 装配期实际能提供的名字集合
     * @throws IllegalStateException 缺名字时抛出，消息里列全（排障时最想知道的就是"缺哪几个"）
     */
    public void validateAgainst(Set<String> supplied) {
        var missing = new HashSet<>(referencedTasks());
        missing.removeAll(supplied);
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                "图 " + resource + " 引用了没有实现的任务：" + missing
                    + "。常见原因：DIAGNOSIS_DEBATE_ROUNDS / DIAGNOSIS_RISK_ROUNDS "
                    + "与图定义的轮数不一致，或新增节点后忘了 contribute 它的 TaskProvider。");
        }
    }
}
