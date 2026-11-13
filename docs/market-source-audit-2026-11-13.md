# 行情源端点校验（2026-11-13）

> 目的：确认 `jujin-agent-market` 里写死的上游 URL/参数是否仍然有效；只记录实测结果，
> 不把上游风控/网络故障当成“接口已下线”。

## 已更新的端点

| 源 | 旧 | 新/修复 | 实测 |
|---|---|---|---|
| 腾讯实时报价 | `http://qt.gtimg.cn/q=` | `https://qt.gtimg.cn/q=` | 200，CN/HK/US 均返回 |
| 同花顺强势股归因 | `http://zx.10jqka.com.cn/...` | `https://zx.10jqka.com.cn/...` | 200 |
| 东财股吧 | `searchapi.eastmoney.com/bussiness/Web/GetCMSSearchResult`（404） | `search-api-web.eastmoney.com/search/jsonp`，`type=gubaArticle` | 200，返回帖子与标题 |
| 东财龙虎榜 | `push2.eastmoney.com/api/qt/stock/lhb/his/get`（404） | `datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_DAILYBILLBOARD_DETAILSNEW` | 200，金额按“元 → 万”转换 |
| 东财个股所属板块 | `slist/get` 缺分页参数，返回 `rc=102` | 补 `pi/pz/po/np`，`spt=3` | 200，返回 31 个板块 |
| 东财 `f3` 涨跌幅 | 代码再除以 100 | `fltt=2` 下 `f3` 已是百分比，直接使用 | 0.88 显示为 0.88%，不再变成 0.0088% |

## 仍然可用（未改 URL）

| 源 | 端点 | 实测 |
|---|---|---|
| 腾讯前复权 K 线 | `ifzq.gtimg.cn/appstock/app/fqkline/get` | 200 |
| 新浪行情 | `hq.sinajs.cn` | 200（需 Referer） |
| 新浪美股 K 线 | `stock.finance.sina.com.cn/usstock/api/jsonp.php` | 200 |
| 雅虎 K 线 | `query2.finance.yahoo.com/v8/finance/chart` | 200（偶发 429，重试即可） |
| 东财 K 线成交额 | `push2his.eastmoney.com/api/qt/stock/kline/get` | 200 |
| 东财 datacenter | 估值/两融/财务/分红/龙虎榜报表 | 200 |
| 东财新闻搜索 | `search-api-web.eastmoney.com/search/jsonp` | 200 |
| 巨潮公告 | `www.cninfo.com.cn/new/fulltextSearch/full` | 200 |
| 财联社快讯 | `www.cls.cn/v1/roll/get_roll_list` + sign | 200 |
| 同花顺涨停池 | `data.10jqka.com.cn/dataapi/limit_up/limit_up_pool` | 200 |
| 同花顺概念 | `basic.10jqka.com.cn/fuyao/.../stock_concept_list` | 200 |
| TickFlow 免费 K 线 | `free-api.tickflow.org/v1/klines` | 200 |
| 东财涨停/炸板池 | `push2ex.eastmoney.com` | 200 |
| 东财资金流 | `push2.eastmoney.com/api/qt/stock/fflow/daykline/get` | 200 |
| 东财北向 | `kamt.kline/get` | 200，但交易所停更后为恒零，代码按不可用处理 |

## 已知不可用（非 URL 变更）

| 源 | 现象 | 处理 |
|---|---|---|
| 百度股市通 K 线 | `403 hit risk` / 风控页 | **已移除** `BaiduKLineClient` 及其兜底/测试 |
| Mootdx TCP | 免费服务器全部不可达 | **已移除** `MootdxClient`、`MootdxKLineAdapter` 及测试 |
| 东财 `push2 clist/get` | 部分时段 `Empty reply from server`（CDN/风控） | 保留 URL；股票列表有本地 `stocks.jsonl` 缓存兜底，板块有 DataFeed/降级路径，不伪造数据 |
| Infoway | 无 API key 返回 401 | 需要 `INFOWAY_API_KEY`，不是端点失效 |

## 复现命令

```bash
# 腾讯报价
curl -s 'https://qt.gtimg.cn/q=sh600519'

# 东财龙虎榜（001358 近期有记录）
curl -s 'https://datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_DAILYBILLBOARD_DETAILSNEW&columns=ALL&filter=(SECURITY_CODE%3D%22001358%22)&pageSize=3&pageNumber=1&sortColumns=TRADE_DATE&sortTypes=-1'

# 东财个股板块
curl -s 'https://push2.eastmoney.com/api/qt/slist/get?secid=1.600519&spt=3&fltt=2&invt=2&pi=0&pz=20&po=1&np=1&fields=f12,f14,f3,f104,f128'
```
