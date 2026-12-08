# jujin8 PostgreSQL 接入（本机）

当前状态（2026-11-12）：

- 角色 `dzb`：超级用户，已设置密码（本机开发用；不要交给应用）。
- 角色 `app`：应用角色，非超级用户，可登录；开发环境密码为 `root`，同时保存在
  `~/.jujin-agent/secrets/postgres-app-password`（600）。
- `app` 已有 `jujin8` 的 connect、public schema usage/create、现有表/序列/函数权限，
  并设置了默认权限。
- `pg_hba.conf` **尚未应用**新规则，仍是 localhost trust；本机 JDBC 测试不受影响。

## 应用 / 回滚

已应用。需要再次应用/回滚时：

```bash
# 审阅 staged 规则
cat deploy/postgres/pg_hba.conf.jujin8-app

# 重新应用（自动备份当前 pg_hba.conf）
bash deploy/postgres/apply-jujin8-hba.sh

# 回滚（使用 apply 打印的备份路径）
bash deploy/postgres/rollback-jujin8-hba.sh /opt/homebrew/var/postgresql@18/pg_hba.conf.bak-YYYYmmdd-HHMMSS
```

本次回滚命令：

```bash
bash deploy/postgres/rollback-jujin8-hba.sh \
  /opt/homebrew/var/postgresql@18/pg_hba.conf.bak-20261112-231256
```

## 注意

- 规则只允许 `app` 从 `127.0.0.1/32` 和 `10.0.0.0/8` 连接；其他来源 reject。
- 当前 `listen_addresses = localhost`，内网/容器要访问必须先改监听并配置防火墙。
- `dzb` 只允许本机 TCP；不要远程暴露超级用户。
- 应用连接串建议：
  `jdbc:postgresql://127.0.0.1:5432/jujin8`，用户 `app`，密码读取上面的 secrets 文件。
- 本机 `PostgresIntegrationTest` 现在需要显式设置 dzb 密码：
  `JJ_TEST_POSTGRES_PASSWORD=root`（或改用 app 角色）。
- 当前仍是开发环境，`app`/`dzb` 都使用 `root`；上云时由运维统一改密码与密钥管理。

## 应用配置

生产 cloud 入口读取：

```text
agent.cloud.postgres.url
agent.cloud.postgres.username
agent.cloud.postgres.password
```

对应环境变量：

```text
JJ_CLOUD_POSTGRES_URL
JJ_CLOUD_POSTGRES_USERNAME
JJ_CLOUD_POSTGRES_PASSWORD
```

测试默认值在 `jujin-cloud/cloud-core/src/test/resources/postgres-test.properties`；
可用 `JJ_TEST_POSTGRES_*` 覆盖。
