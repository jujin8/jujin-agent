package com.jujin.agent.storage.port;

/**
 * 业务口径标记的读写端口（如 {@code caliber:factors}）—— 与 DDL 版本分开。
 *
 * <p>实现方是存储层（{@code PublicDatabases}）；上层（quant/app）只依赖本端口，
 * 不 import 存储实现类。
 */
public interface CaliberPort {

    /** 读口径；缺省返回 null（表未建也返回 null，不抛）。 */
    String caliber(String dbName, String key);

    /** 写口径（幂等）。 */
    void putCaliber(String dbName, String key, String value);
}
