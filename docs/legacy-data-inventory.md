# 旧数据只读盘点

`scripts/inventory-legacy-data.py` 用于迁移前确认本机或目标部署是否还有旧数据。
它**只读**：只做 `stat` / 目录遍历 / Properties 计数，不连数据库、不写文件、不打印密钥或账户明细。

## 检查内容

### BFF 旧 Properties

默认目录：

```text
$BFF_DATA_DIR
$JJ_BFF_DATA_DIR
~/.jujin-bff
```

检查文件：

```text
users.properties
wallet.properties
bills.properties
topups.properties
refresh-tokens.properties
```

只输出文件大小、用户数、钱包账户数、流水数、账单数、充值订单数、refresh token 数；
不输出用户名、accountId、token 或金额明细。

### Cloud 旧文件对象

默认根：

```text
$JJ_OBJECT_ROOT
$AGENT_OBJECT_ROOT
/mnt/jujin/objects
/data/jujin/objects
```

按 `<root>/<bucket>/<key>` 统计对象数和字节数，并单独统计 `.meta` / `.trash` 条目。
不读取对象内容。

## 用法

```bash
# 本机默认路径
python3 scripts/inventory-legacy-data.py

# 指定部署实际路径（推荐）
python3 scripts/inventory-legacy-data.py \
  --bff-dir /srv/bff/data \
  --object-root /mnt/jujin/objects

# 机器可读
python3 scripts/inventory-legacy-data.py --json > /tmp/legacy-inventory.json
```

`--bff-dir` / `--object-root` 可重复传多个路径。

## 在目标部署上执行

把脚本复制到目标机后执行，或通过 SSH 直接读取输出：

```bash
scp scripts/inventory-legacy-data.py <host>:/tmp/
ssh <host> 'python3 /tmp/inventory-legacy-data.py \
  --bff-dir /srv/bff/data --object-root /mnt/jujin/objects'
```

目标机没有 Python 3 时，按同样的只读原则手工执行：

```bash
find /srv/bff/data -maxdepth 1 -name '*.properties' -ls
find /mnt/jujin/objects -maxdepth 2 -type f | head
```

## 判定

- BFF 没有任何 properties：旧 BFF 文件迁移按 N/A 关闭；
- Cloud 对象根不存在或 `totalObjects=0`：没有旧对象需要导入；
- 发现数据：先 dry-run 对应导入工具，核对对象数/字节数/校验和，再正式迁移；
- 迁移和抽样验证完成前不要删除旧文件或旧对象卷。
