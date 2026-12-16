package com.jujin.agent.assess.store;

import java.util.List;
import java.util.Map;

/**
 * 诊断记忆的账户路由端口 —— 只负责“某账户的记忆 IO 从哪来”，
 * 不承载 TTL/轮转/反思等业务规则（那些在 {@link DiagnosisMemory}）。
 */
public interface DiagnosisMemoryStore {

    /** 某账户的记忆 IO。accountId 必填，实现负责校验/旧数据迁移。 */
    MemoryIO forAccount(String accountId);

    /** 有记忆的账户（定时反思逐账户遍历）。 */
    List<String> accounts();

    /** 记忆条目的稳定键（ticker 大写；style 为空则只按 ticker）。 */
    static String key(String ticker, String investStyle) {
        return ticker.toUpperCase()
            + (investStyle != null && !investStyle.isBlank() ? "_" + investStyle : "");
    }

    interface MemoryIO {
        Map<String, DiagnosisMemory.PastEntry> loadAll();

        Map<String, String> loadLastReflections();

        void save(DiagnosisMemory.PastEntry entry);

        void delete(String ticker, String investStyle);

        void saveLastReflections(Map<String, String> reflections);

        /**
         * 只更新一条反思。跨副本并发写入时不能整表覆盖；实现应按 key 原子落库。
         * 默认实现兼容旧替身：读取当前映射后单 key 更新再整表保存。
         */
        default void saveLastReflection(String key, String reflection) {
            if (key == null || key.isBlank() || reflection == null) return;
            var merged = new java.util.LinkedHashMap<>(loadLastReflections());
            merged.put(key, reflection);
            saveLastReflections(merged);
        }

        /** 只删除一条反思；默认实现兼容旧替身。 */
        default void deleteLastReflection(String key) {
            if (key == null || key.isBlank()) return;
            var merged = new java.util.LinkedHashMap<>(loadLastReflections());
            if (merged.remove(key) != null) saveLastReflections(merged);
        }
    }
}
