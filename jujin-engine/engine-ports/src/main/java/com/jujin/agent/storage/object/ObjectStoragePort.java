package com.jujin.agent.storage.object;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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

    /** 分页列举的默认上限（新调用方不指定时使用）。 */
    int DEFAULT_LIST_LIMIT = 5_000;

    /**
     * 分页列举（可选能力）。
     *
     * <p>默认实现回退到 {@link #list(String, String)} 后内存切片，保持旧实现兼容；
     * 存储实现应覆盖为 SQL/服务端分页。{@code limit <= 0} 使用
     * {@link #DEFAULT_LIST_LIMIT}，{@code offset} 为跳过的条数。
     */
    default List<ObjectInfo> list(String bucket, String prefix, int limit, int offset)
            throws IOException {
        var all = list(bucket, prefix);
        int skip = Math.max(0, offset);
        int max = limit <= 0 ? DEFAULT_LIST_LIMIT : limit;
        if (skip >= all.size()) return List.of();
        int end = Math.min(all.size(), skip + max);
        return List.copyOf(all.subList(skip, end));
    }

    /**
     * 流式读取。调用方负责关闭返回的流。
     * 默认实现回退到 {@link #get}，文件实现会直接打开磁盘流。
     */
    default Optional<InputStream> getStream(String bucket, String key) throws IOException {
        return get(bucket, key).map(ByteArrayInputStream::new);
    }

    /**
     * 流式写入。默认实现读入 byte[] 后调用 {@link #put}；
     * 文件实现会边读边写临时文件、fsync 后原子替换。
     *
     * @param sizeHint 已知大小；未知传 -1
     */
    default void putStream(String bucket, String key, InputStream data, long sizeHint,
                           String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        var out = new ByteArrayOutputStream(sizeHint > 0 && sizeHint < Integer.MAX_VALUE
            ? (int) sizeHint : 8192);
        byte[] buffer = new byte[8192];
        int n;
        while ((n = data.read(buffer)) >= 0) out.write(buffer, 0, n);
        put(bucket, key, out.toByteArray(), contentType);
    }
}
