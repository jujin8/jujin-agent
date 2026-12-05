# jujin-cloud

Cloud application host. It depends on `jujin-engine` and owns:

- internal API;
- Cloud Worker;
- PostgreSQL adapters and migrations;
- PG / S3 object storage adapters (no local file volume);
- durable queue, lease and worker lifecycle.

对象边界、归档清理和旧文件导入见 `docs/cloud-object-storage.md`。
