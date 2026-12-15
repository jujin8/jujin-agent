package com.jujin.agent.engine.testkit;

import com.jujin.agent.storage.object.ObjectStoragePort;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 供 engine/adapter contract test 使用的内存对象存储。 */
public final class InMemoryObjectStorage implements ObjectStoragePort {

    private record Entry(byte[] data, String contentType, Instant modifiedAt) {}

    private final Map<String, Entry> objects = new ConcurrentHashMap<>();

    @Override
    public Optional<byte[]> get(String bucket, String key) {
        var entry = objects.get(path(bucket, key));
        return entry == null ? Optional.empty() : Optional.of(entry.data().clone());
    }

    @Override
    public Optional<InputStream> getStream(String bucket, String key) {
        return get(bucket, key).map(ByteArrayInputStream::new);
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) {
        objects.put(path(bucket, key), new Entry(data.clone(), contentType, Instant.now()));
    }

    @Override
    public void delete(String bucket, String key) {
        objects.remove(path(bucket, key));
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix) {
        return list(bucket, prefix, Integer.MAX_VALUE, 0);
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix, int limit, int offset) {
        String p = bucket + "/" + (prefix == null ? "" : prefix);
        int max = limit <= 0 ? ObjectStoragePort.DEFAULT_LIST_LIMIT : limit;
        int skip = Math.max(0, offset);
        return objects.entrySet().stream()
            .filter(e -> e.getKey().startsWith(p))
            .map(e -> new ObjectInfo(e.getKey().substring(bucket.length() + 1),
                e.getValue().data().length, e.getValue().modifiedAt()))
            .sorted(Comparator.comparing(ObjectInfo::modifiedAt).reversed()
                .thenComparing(ObjectInfo::key))
            .skip(skip)
            .limit(max)
            .toList();
    }

    private static String path(String bucket, String key) {
        return bucket + "/" + key;
    }
}
