-- ⚠️ 版本号段约定：本库只用 V400–V499。
-- 理由：_migrations 按**版本号**去重。旧迁移工具（H2→SQLite）会把多个库的脚本
-- 灌进同一个物理文件，若各库都从 V1 起，就会互相判成"重复版本 V1"。
-- 段位：quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx

-- event.db —— 事件流（新闻 / 公告）
-- 写者白名单：新闻采集 / 公告采集（不定时、多源）
-- 保留期 250 日：按 published_at 删除（历史新闻的边际价值低，体积会无限涨）
-- **主键去重**：重采同一条不会产生重复行（原 JSONL 追加模式的老问题在此消失）

CREATE TABLE IF NOT EXISTS news (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,                  -- 采集/发布日（ISO）
    id      TEXT NOT NULL,                  -- sha1(payload) 前 16 位：同一天多条新闻靠它区分
    payload TEXT NOT NULL,                  -- 原始一行 JSON（与旧 JSONL 同构）
    PRIMARY KEY (code, as_of, id)
) WITHOUT ROWID;

-- 按时间取全市场（日报/事件扫描）
CREATE INDEX IF NOT EXISTS idx_news_asof ON news(as_of);

CREATE TABLE IF NOT EXISTS announcements (
    code    TEXT NOT NULL,
    as_of   TEXT NOT NULL,
    id      TEXT NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (code, as_of, id)
) WITHOUT ROWID;

CREATE INDEX IF NOT EXISTS idx_ann_asof ON announcements(as_of);
