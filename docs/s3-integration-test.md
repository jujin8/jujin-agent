# S3/MinIO 集成测试

`S3ObjectStorageIntegrationTest` 默认跳过；只有显式配置 `jujin.s3.test.*` 才会访问真实端点。

## MinIO 本地验证

```bash
docker run --rm -p 9000:9000 \
  -e MINIO_ROOT_USER=minioadmin \
  -e MINIO_ROOT_PASSWORD=minioadmin \
  minio/minio server /data
```

先创建 bucket：

```bash
mc alias set local http://127.0.0.1:9000 minioadmin minioadmin
mc mb local/jujin-test
```

运行：

```bash
mvn -o -Dmaven.repo.local=/tmp/jujin-m2-current \
  -DskipFrontend=true \
  -pl jujin-cloud/cloud-core -am \
  -Dtest=S3ObjectStorageIntegrationTest \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Djujin.s3.test.endpoint=http://127.0.0.1:9000 \
  -Djujin.s3.test.region=us-east-1 \
  -Djujin.s3.test.bucket=jujin-test \
  -Djujin.s3.test.access-key=minioadmin \
  -Djujin.s3.test.secret-key=minioadmin \
  -Djujin.s3.test.path-style=true \
  test
```

## 验证内容

- SigV4 签名是否被真实服务端接受；
- PUT/GET/DELETE；
- 二进制 round-trip；
- getStream；
- ListObjectsV2 前缀查询；
- 中文 key 的 URL 编码。

测试只写入 `jujin-it-<uuid>` 前缀，并在结束时删除该前缀下的对象。

## AWS S3 / OSS

将 endpoint、region、bucket、credentials 替换为真实值即可。AWS 通常：

```text
endpoint=https://s3.<region>.amazonaws.com
path-style=false
```

MinIO 通常：

```text
endpoint=http://127.0.0.1:9000
path-style=true
```
