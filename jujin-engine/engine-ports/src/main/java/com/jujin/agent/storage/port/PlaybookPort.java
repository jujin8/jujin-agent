package com.jujin.agent.storage.port;

import java.util.List;

/**
 * 心法库读取端口 —— 分析师拿"最近学到的经验"进上下文。
 *
 * <p>只暴露读：心法的沉淀（候选生成、验证、激活）发生在别处，
 * 分析师那侧不该写它 —— 那会让"经验"变成自己给自己发的奖状。
 */
public interface PlaybookPort {

    /** 某角色当前可注入的心法（已激活）。 */
    List<String> activeLines(String accountId, String role);
}
