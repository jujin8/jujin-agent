package com.jujin.agent.local.storage.db;

import com.jujin.freeway.db.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 已退场的表 —— **本类是"退场表名"的唯一合法落点**。
 *
 * <p>为什么单独一个类而不是散在各自的 store 里：`scripts/check-retired.sh` 会断言
 * "退场符号不得复活"。若清理逻辑写在别的类里，那条断言要么误报、要么被放宽成
 * "某行含 DROP TABLE 就豁免" —— 后者会让真正的复活也漏过去。
 *
 * <p>把清单集中到一处后，断言可以**只跳过这一个文件**，其余地方仍是零容忍。
 *
 * <p>当前清单：
 * <ul>
 *   <li>{@code shadow_turn} —— 已删除的对照实验（agent 能调同一个 DAG，没有第二条管线可对照）</li>
 * </ul>
 */
public final class LegacyTables {

    private static final Logger LOG = LoggerFactory.getLogger(LegacyTables.class);

    /** 已退场、需要清理的表名。新增一条就够，清理是幂等的。 */
    static final List<String> RETIRED = List.of("shadow_turn");

    private LegacyTables() {}

    /**
     * 清理已退场的表（幂等）。
     *
     * <p>表是纯观察数据、代码零引用；留着只会让下一个人以为"还有这东西"。
     * 删数据是不可逆的，所以这里只删**明确列入 {@link #RETIRED} 的**。
     */
    public static void cleanup(Database db) {
        for (String table : RETIRED) {
            try {
                db.execute("DROP TABLE IF EXISTS " + table);
                LOG.info("已清理退场表: {}", table);
            } catch (Exception e) {
                LOG.warn("清理退场表 {} 失败（不影响启动）: {}", table, e.getMessage());
            }
        }
    }
}
