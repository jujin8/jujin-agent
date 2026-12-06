package com.jujin.agent.harness.ability;

import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.evidence.EvidenceAwareAbility;
import com.jujin.agent.runtime.evidence.EvidenceLedger;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;

/**
 * 能力目录（能力池）—— **它属于外壳层**，因为"手里有哪些能力"是 harness 的事实，
 * 不是某个能力自己的事实（solon 的 `HarnessEngine` 也是直接持有 14 个 talent 字段）。
 *
 * <pre>
 *   AbilityCatalog（全部能力，应用级单例）
 *     └── AbilityContext（账户 + 市场）
 *           └── ToolRegistry（本次请求可用的工具平表，带"工具→能力"归属）
 * </pre>
 *
 * <p><b>为什么能力本身无状态、按上下文生成工具</b>：工具闭包要捕获账户与市场
 * （改自选只作用于该账户分区、诊断只跑该市场）。让能力单例复用、工具按请求生成，
 * 才同时满足"不重复构造"和"账户隔离"。
 *
 * <p><b>为什么目录要知道全部能力</b>：编排需要"这个用户此刻到底能用什么"。
 * 这个答案必须来自一处，否则 web、TUI、shadow 各算一遍必然漂移。
 */
public final class AbilityCatalog {

    private final List<Ability> abilities;

    @Inject
    public AbilityCatalog(List<Ability> abilities) {
        this.abilities = abilities == null ? List.of() : List.copyOf(abilities);
    }

    /** 全部能力（按 id 排序，输出稳定）。 */
    public List<Ability> all() {
        return abilities.stream()
            .filter(Ability::isEnabled)
            .sorted(java.util.Comparator.comparing(Ability::id))
            .toList();
    }

    /** 某上下文下可用的注册表（工具平表 + 归属）。 */
    public ToolRegistry registryFor(AbilityContext ctx) {
        return registryFor(ctx, null);
    }

    /**
     * 带本轮证据账本的注册表。
     *
     * <p>证据型能力（web_search/web_fetch/doc_search）必须拿到同一个账本，
     * 才能让 [E1]/[E2] 跨工具调用连续；没有账本时仍然可用，只是编号退化为单次 [E1]。
     */
    public ToolRegistry registryFor(AbilityContext ctx, EvidenceLedger ledger) {
        var reg = new ToolRegistry();
        for (Ability a : all()) {
            if (ledger != null && a instanceof EvidenceAwareAbility aware) {
                reg.registerAbility(a, aware.toolsFor(ctx, ledger));
            } else {
                reg.registerAbility(a, ctx);
            }
        }
        return reg;
    }

    /** 能力清单摘要（运维/UI 用）。 */
    public List<java.util.Map<String, Object>> describe() {
        return all().stream().<java.util.Map<String, Object>>map(a -> {
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("id", a.id());
            m.put("name", a.name());
            m.put("description", a.description());
            if (a.whenToUse() != null) m.put("whenToUse", a.whenToUse());
            // 工具数按"本地上下文"探测即可（数量与上下文无关，作用域才相关）
            m.put("toolCount", a.toolsFor(AbilityContext.local("CN")).size());
            return m;
        }).toList();
    }
}
