package com.jujin.agent.storage.object;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 二进制对象存储端口 —— 投喂文件、报告、导出物一律按 (bucket, key) 存取。
 *
 * <p>Local 实现是文件系统；cloud 实现可以是共享 Postgres 或外部对象存储
 * （S3/OSS）。调用方只认 key，不拿本地 {@link java.nio.file.Path}，否则
 * "同一份代码跑本地/云端"就会在路径上分叉。
 */
public interface ObjectStoragePort {

    record ObjectInfo(String key, long size, Instant modifiedAt) {}

    Optional<byte[]> get(String bucket, String key) throws IOException;

    void put(String bucket, String key, byte[] data, String contentType) throws IOException;

    void delete(String bucket, String key) throws IOException;

    /** 列出 bucket 下以 prefix 开头的对象。 */
    List<ObjectInfo> list(String bucket, String prefix) throws IOException;
}
