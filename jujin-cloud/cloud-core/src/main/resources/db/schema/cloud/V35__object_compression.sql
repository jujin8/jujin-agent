-- 小文本对象优先使用 LZ4 TOAST：解压更快、CPU 更低；已有较大对象在维护窗口
-- 重写表后才会重新压缩，新写入立即生效。
ALTER TABLE cloud_object
    ALTER COLUMN content SET COMPRESSION lz4;
ALTER TABLE cloud_object_archive
    ALTER COLUMN content SET COMPRESSION lz4;
