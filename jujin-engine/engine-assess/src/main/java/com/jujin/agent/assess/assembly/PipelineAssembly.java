package com.jujin.agent.assess.assembly;

import com.jujin.agent.assess.analyst.Analyst;
import com.jujin.agent.assess.contract.PipelineContract;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.TaskProvider;
import com.jujin.agent.assess.flow.GraphSource;
import com.jujin.agent.assess.flow.TaskGraphDriver;
import com.jujin.agent.assess.node.NodeTasks;
import com.jujin.freeway.flow.Graph;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 诊股管线的**装配器** —— 把"图引用的名字"与"容器里的实现"对上，然后把名字表
 * 一次性提交给 {@link TaskGraphDriver}。
 *
 * <h2>从"认识 20 个节点"到"认识两个接口"</h2>
 * 旧 `PipelineAssembly` 的构造器逐个注入 7 个分析师 + 13 个节点，`plannedHandlers()` 里再手写
 * 20 行名字映射。那意味着**加一个分析师要改装配器**，而装配器是 `flow` 的邻居 ——
 * 图与节点的边界就这样被一处手工表抹掉了。
 *
 * <p>现在装配器只认两样东西：
 * <ul>
 *   <li>{@code List<Analyst>} —— 容器里已有的分析师池（接线时 {@code contribute} 的），
 *       自动展开成 {@code analyst:<role>}；</li>
 *   <li>{@code List<TaskProvider>} —— 其余节点自己声明名字（见 {@code node.NodeTasks}）。</li>
 * </ul>
 * 于是"加一个分析师"= 写一个类 + 接线里 contribute，"加一个任务"= 写一个 provider +
 * contribute；**本类不用动**。
 *
 * <h2>校验顺序（为什么不反过来）</h2>
 * 先在计划集上完成全部校验，再一次性提交注册。旧顺序（register → validate）失败后
 * handler 已入表而 {@code ready=false}，此后每次重试都死于"already registered"，
 * 真因永久隐身。
 */
public final class PipelineAssembly {

    private static final Logger LOG = LoggerFactory.getLogger(PipelineAssembly.class);

    private final TaskGraphDriver driver;
    private final GraphSource source;
    private final List<TaskProvider> providers;
    private final List<Analyst> analysts;
    /** 轮数真值 —— 图里 {@code @debate:bull_N} 的数量由它决定，ResultAssembler 也读它。 */
    private final NodeTasks roundSource;

    private volatile boolean ready;

    @Inject
    public PipelineAssembly(TaskGraphDriver driver,
                            GraphSource source,
                            List<TaskProvider> providers,
                            List<Analyst> analysts,
                            NodeTasks roundSource) {
        this.driver = driver;
        this.source = source;
        this.providers = providers;
        this.analysts = analysts;
        this.roundSource = roundSource;
    }

    /**
     * 装配就绪：合并名字表 → 与图交叉校验 → 契约校验 → 一次性注册。幂等。
     *
     * <p>拦截器链在 bind 期贡献（引擎加载后不可变），这里只管任务表。
     */
    public void ensureReady() {
        if (ready) return;
        synchronized (this) {
            if (ready) return;
            // 先加载图（顺带把 dagJson 就绪），外部在诊断前读 getDagJson() 才不会拿到 null
            source.graph();
            var planned = plannedTasks();
            source.validateAgainst(planned.keySet());
            // 契约校验：每个节点"声明产出/消费的键"必须自洽。
            // 历史上这条曾因 nodeContract 的重复 key 抛异常而"看起来挂起"，已修复去重。
            PipelineContract.validate(planned.keySet());
            planned.forEach(driver::register);
            ready = true;
            LOG.info("[pipeline] 装配完成：{} 个任务（{} 个分析师，{} 个提供者）",
                planned.size(), analysts.size(), providers.size());
        }
    }

    public String getDagJson() { return source.json(); }
    public Graph getGraph()    { return source.graph(); }
    public int debateRounds()  { return roundSource.debateRounds(); }
    public int riskRounds()    { return roundSource.riskRounds(); }

    // ── 名字表 ──────────────────────────────────────────────

    /** 合并全部提供者与分析师池；**同名即抛**（覆盖会让"跑的是哪个"变成运气）。 */
    private Map<String, TaskHandler> plannedTasks() {
        var m = new LinkedHashMap<String, TaskHandler>();
        for (var provider : providers) {
            var tasks = provider.tasks();
            if (tasks == null || tasks.isEmpty()) {
                throw new IllegalStateException(
                    "TaskProvider " + provider.getClass().getName() + " 没有提供任何任务 —— 接线错误");
            }
            for (var e : tasks.entrySet()) {
                putUnique(m, e.getKey(), e.getValue(), provider.getClass().getName());
            }
        }
        for (var a : analysts) {
            RoleCatalog.STANDARD.validateAnalystRole(a.role());
            String name = "analyst:" + shortRole(a.role());
            putUnique(m, name, (c, n) -> a.analyze(c), a.getClass().getName());
        }
        return m;
    }

    private static void putUnique(Map<String, TaskHandler> m, String name,
                                  TaskHandler handler, String owner) {
        var previous = m.putIfAbsent(name, handler);
        if (previous != null) {
            throw new IllegalStateException(
                "任务名 '" + name + "' 被重复提供（第二次来自 " + owner
                    + "）—— 每个 @name 必须恰好一个实现");
        }
    }

    /**
     * 分析师角色 → 图里的短名：{@code analyst_technical} → {@code technical}。
     *
     * <p>图用的是短名（{@code analyst:technical}），角色常量带 {@code analyst_} 前缀
     * （权重表按它查）。这一处映射是全管线唯一一次"两种名字"的换算，
     * 放在装配器里而不是散在两边。
     */
    private static String shortRole(String role) {
        if (role == null || role.isBlank()) {
            throw new IllegalStateException("分析师没有声明角色名 —— 无法在图上定位它");
        }
        return com.jujin.agent.assess.core.AnalystRole.shortName(role);
    }
}
