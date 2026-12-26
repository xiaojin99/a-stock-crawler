# 市场广度聚合接口：TDD 证据

## 用户旅程

- 作为市场情绪调用方，我希望一次刷新只请求涨跌分布和全市场总数，而不是抓取 56 页个股行情。
- 作为评分调用方，接口字段异常或日期过期时必须收到失败结果，不能基于残缺数据生成分数。

## RED / GREEN

| 阶段 | 命令 | 结果 |
|---|---|---|
| RED | `mvn -pl stock-crawler -Dtest=MarketBreadthServiceTest test` | 失败：旧实现仍读取分页 `data.diff`，9 个聚合契约用例全部失败。 |
| GREEN | 同一命令 | 通过：9 个测试。 |
| 全量回归 | `mvn -pl stock-crawler test` | 通过：125 个测试。 |
| 本地安装 | `mvn -pl stock-crawler -am install` | 通过：125 个测试，并安装 `stock-crawler:1.0-SNAPSHOT`。 |
| 真实契约 | `mvn -pl stock-crawler -Dintegration=true -Dtest=MarketBreadthServiceIntegrationTest test` | 聚合主链路在 10 秒内成功；涨跌停池临时返回 `rc=102`，相等性校验按外部接口不可用标记为跳过。 |

## 测试保证

| 保证 | 测试 |
|---|---|
| 单次刷新只请求涨跌分布和 `clist?pz=1` 两个接口 | `fetchesOnlyDistributionAndTotalThenBuildsVersionTwoSnapshot` |
| 主节点成功不重试，断流或 502 时仅在原预算内切换，风控和超时不切换 | `MarketTotalRetryTest` |
| 正确统计涨、跌、平盘、停牌、涨跌停和保守的极端分布 | `fetchesOnlyDistributionAndTotalThenBuildsVersionTwoSnapshot` |
| 缺少 `fenbu`、非法桶、负数、重复桶、非整数和过期 `qdate` 均失败 | `rejectsInvalidDistributionResponses` |
| 总数必须在 1000～10000，且不能小于活跃数 | `rejectsTotalOutsideExpectedRange`、`rejectsActiveCountGreaterThanTotalCount` |
| `averageChangePercent` 为 `null`，不使用区间中点伪造平均涨跌幅 | `fetchesOnlyDistributionAndTotalThenBuildsVersionTwoSnapshot` |
| 真实环境中总数合理，涨跌停统计与同一份分布的 `±11` 严格一致，检查同日涨跌停池的日期、总数和完整明细 | `MarketBreadthServiceIntegrationTest` |

## 实现备注

- 分布来源为 `push2ex.eastmoney.com/getTopicZDFenBu`。
- 总数默认请求 `push2delay.eastmoney.com`。发生断流或 HTTP 5xx 时，原有第二次尝试改用 `push2.eastmoney.com`，查询条件不变。成功时不探测备用节点。
- 两次尝试共用总数请求原有的 15 秒预算和同一次熔断计数，按实际主机选择限流组。遇到 4xx、风控、预算耗尽或取消时不再请求。线上可通过 `crawler_market_total_retry` 观察切换，联网测试单独输出广度耗时。
- 市场广度主请求不抓取涨跌停池，也不回退到分页抓取。调用方可独立调用 `getLimitPools(tradeDate)` 获取同日两池的完整名单、封单金额（元）和连续封板天数。任一侧响应异常、日期不符或明细不全时整组失败。

## 联网验证口径

- 按上海时间先验证服务会拒绝跨日分布。若行情日期早于今天，仅允许交易日历确认的最近一个交易日。交易日 09:30 起仍返回旧行情会失败。休市或盘前仅在测试中固定时钟回放同一份分布，生产服务继续执行当天日期校验。
- 涨停池和跌停池分别传入 `sort=fbt:asc`、`sort=fund:asc`。缺少排序参数时实测返回 `rc=102`，旧用例会跳过。现在响应异常、日期不符、缺少总数或分页不合法都会失败。
- 涨跌停池与涨跌分布是独立接口。同日两者数量不一致时，GitHub Actions 输出带日期和两个原始计数的警告。聚合值与原始分布不一致时测试失败。
