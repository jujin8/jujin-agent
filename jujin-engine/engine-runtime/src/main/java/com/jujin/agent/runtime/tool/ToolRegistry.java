package com.jujin.agent.runtime.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.naming.NamingRules;

/**
 * Tool 注册表 —— 工具的唯一真相。
 *
 * <p><b>取代什么</b>：旧形态是「{@code static List<Tool>} 声明 + {@code if/else if}
 * 按名字分发 + 一段 {@code return "Unknown tool: " + name}」。三处各写一份工具名，
 * 改一处就静默失效；且所有异常路径曾统一报 "Unknown tool"，模型据此反复重试。
 *
 * <p><b>本类保证</b>：
 * <ul>
 *   <li><b>声明与执行同源</b>：{@link #specs()} 与 {@link #invoke} 走同一批 {@link Tool}。</li>
 *   <li><b>名字必须合规</b>：注册时拒绝驼峰、短横线、空段等非法工具名（见 {@link NamingRules}）。</li>
 *   <li><b>重名即失败</b>：注册时同一名字第二次注册抛异常（静默覆盖会让调错工具变成调对）。</li>
 *   <li><b>未知名可自助纠正</b>：{@link UnknownToolException} 带全部可用名单。</li>
 *   <li><b>必填项前置校验</b>：缺参数在进实现前就被拒，错误信息指明缺哪个。</li>
 *   <li><b>工具失败上抛原文</b>：不把业务失败伪装成"未知工具"。</li>
 * </ul>
 *
 * <p>线程安全：注册在装配期完成（构造后只读），执行期只读 —— 用不可变快照。
 */
public final class ToolRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRegistry.class);

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    /** 工具名 → 所属能力 id（层级归属，供 UI 分组与埋点使用）。 */
    private final Map<String, String> toolOwner = new LinkedHashMap<>();
    private volatile List<ToolSpec> specs;   // 惰性快照，注册期后不再变化

    /** 注册一个 ability。 */
    public ToolRegistry register(Tool ability) {
        if (ability == null) throw new IllegalArgumentException("ability 不得为 null");
        String name = ability.name();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ability.name() 不得为空: " + ability.getClass().getName());
        }
        NamingRules.requireToolName(name);
        var prev = tools.putIfAbsent(name, ability);
        if (prev != null) {
            throw new IllegalStateException("ability 重名: " + name
                + "（已注册 " + prev.getClass().getSimpleName()
                + "，又注册 " + ability.getClass().getSimpleName() + "）");
        }
        specs = null;   // 失效快照
        LOG.debug("registered ability: {}", name);
        return this;
    }

    /** 批量注册，便于装配期一行写完。 */
    public ToolRegistry registerAll(Collection<? extends Tool> list) {
        list.forEach(this::register);
        return this;
    }

    /** 全部声明（顺序 = 注册顺序，便于提示词稳定）。 */
    public List<ToolSpec> specs() {
        List<ToolSpec> s = specs;
        if (s == null) {
            var out = new ArrayList<ToolSpec>(tools.size());
            for (Tool t : tools.values()) out.add(t.spec());
            s = List.copyOf(out);
            specs = s;
        }
        return s;
    }

    /** 已注册的名字。 */
    public Collection<String> names() {
        return List.copyOf(tools.keySet());
    }

    /**
     * 取已注册的 ability（不存在返回 null）。
     *
     * <p>为什么需要：{@code AgentLoop} 的审批判定要拿到工具实例（看 sensitivity），
     * 只知道名字不够。只读语义 —— 不提供移除/替换，避免运行中被改掉。
     */
    public Tool get(String name) {
        return tools.get(name);
    }

    /**
     * 按副作用等级筛出工具名（编排/审批页用）。
     *
     * <p>为什么要有这个：前端要展示"哪些操作会改东西"，HITL 要一次列出"需要你点头的"，
     * 都不该自己遍历 spec 去猜 —— 判定逻辑只能有一份。
     */
    public List<String> namesBySensitivity(Sensitivity level) {
        return tools.values().stream()
            .filter(a -> a.sensitivity() == level)
            .map(Tool::name)
            .sorted()
            .toList();
    }

    /** 有副作用的工具名（WRITE + NETWORK）。 */
    public List<String> sideEffectingNames() {
        return tools.values().stream()
            .filter(a -> a.sensitivity().mayNeedApproval())
            .map(Tool::name)
            .sorted()
            .toList();
    }

    /**
     * 工具属于哪个能力（没有归属信息时返回 null）。
     *
     * <p>为什么要能查：UI 要按能力分组显示工具、埋点要知道"用户最常用哪种能力"、
     * 排障时要回答"这个工具是谁装进来的"。都不该靠名字前缀猜。
     */
    public String abilityOf(String toolName) {
        return toolOwner.get(toolName);
    }

    /** 按能力分组列出工具名（能力 id → 工具名列表）。 */
    public java.util.Map<String, List<String>> toolsByAbility() {
        var out = new java.util.LinkedHashMap<String, List<String>>();
        for (var e : toolOwner.entrySet()) {
            out.computeIfAbsent(e.getValue(), k -> new java.util.ArrayList<>()).add(e.getKey());
        }
        out.values().forEach(java.util.Collections::sort);
        return out;
    }

    /**
     * 把一个能力的全部工具登记进来，并记录归属。
     *
     * <p>重名保护与 {@link #register} 同一套：跨能力重名同样是 bug
     * （模型看到的是一张平表，重名会让它随机命中其中一个）。
     */
    public ToolRegistry registerAbility(Ability ability, AbilityContext ctx) {
        if (ability == null) return this;
        return registerAbility(ability, ability.toolsFor(ctx));
    }

    /** 已生成好的工具列表登记（带证据账本的能力走这条）。 */
    public ToolRegistry registerAbility(Ability ability, List<Tool> tools) {
        if (ability == null) return this;
        for (Tool t : tools == null ? List.<Tool>of() : tools) {
            if (t == null) continue;
            register(t);
            toolOwner.put(t.name(), ability.id());
        }
        return this;
    }

    /** 已登记的能力 id 列表（按登记顺序）。 */
    public List<String> abilityIds() {
        return toolOwner.values().stream().distinct().toList();
    }

    public boolean has(String name) {
        return tools.containsKey(name);
    }

    /**
     * 执行。
     *
     * @throws UnknownToolException 名字未注册（含可用名单）
     * @throws MissingToolArgsException 缺少必填参数
     * @throws ToolFailedException 工具自身抛错（保留原文）
     */
    public ToolResult invoke(String name, Map<String, Object> args) {
        Tool t = tools.get(name);
        if (t == null) throw new UnknownToolException(name, names());

        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        var missing = t.requiredParams().stream()
            .filter(p -> safeArgs.get(p) == null || String.valueOf(safeArgs.get(p)).isBlank())
            .toList();
        if (!missing.isEmpty()) {
            throw new MissingToolArgsException(name, missing);
        }
        try {
            var result = t.invoke(safeArgs);
            if (result == null) {
                throw new IllegalStateException("invoke 返回 null（工具：" + name + "）");
            }
            return result;
        } catch (UnknownToolException | MissingToolArgsException e) {
            throw e;
        } catch (Exception e) {
            throw new ToolFailedException(name, e);
        }
    }

    /** 缺必填参数。 */
    public static final class MissingToolArgsException extends RuntimeException {
        private final List<String> missing;
        public MissingToolArgsException(String name, List<String> missing) {
            super("Tool " + name + " 缺少必填参数: " + String.join(", ", missing));
            this.missing = List.copyOf(missing);
        }
        public List<String> missing() {
            return missing;
        }
    }

    /** 工具自身失败（保留原文，勿与"未知工具"混同）。 */
    public static final class ToolFailedException extends RuntimeException {
        public ToolFailedException(String name, Throwable cause) {
            super("Tool " + name + " failed: " + cause.getMessage(), cause);
        }
    }
}
