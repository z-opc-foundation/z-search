# z-search

自研 Java 17 全文检索与分析引擎，提供 Elasticsearch 风格的 REST API、Query DSL、聚合与内置控制台。
零外部中间件依赖：倒排索引、BM25 打分、词典、聚合、持久化全部在本进程内完成，单个可执行 jar 即可运行。

> 定位：轻量、可完全自主掌控的站内搜索/日志检索/文档检索内核。
> 支持 ILM 生命周期管理（rollover/readonly/delete）与主节点→副本节点的 HTTP 写复制；分片路由、共识与自动故障转移仍不提供（详见[边界与路线](#边界与路线)）；支持 `search_after` 与 `scroll` 深度分页。

## 模块

| 模块 | 说明 |
| --- | --- |
| `z-search-core` | 搜索引擎内核：分析器、Mapping、倒排索引、Query DSL、BM25、高亮、聚合、持久化与 translog |
| `z-search-web` | Spring Boot 自动装配与 ES 风格 REST 控制器、统一错误响应、可选 API Key 过滤器 |
| `z-search-admin` | 可执行 fat jar、默认配置与静态控制台（`/console/`） |

## 快速开始

```bash
mvn -o clean package
java -jar z-search-admin/target/z-search-admin-1.0.0.jar
```

默认监听 `8891` 端口，控制台地址：`http://localhost:8891/console/` 。

```bash
# 健康检查
curl http://localhost:8891/_cluster/health

# 创建索引（静态 mapping + 同义词）
curl -X PUT http://localhost:8891/books -H 'Content-Type: application/json' -d '{
  "settings": { "number_of_shards": 1, "synonyms": ["汽车,轿车=>car"] },
  "mappings": {
    "properties": {
      "title":   { "type": "text", "fields": { "keyword": { "type": "keyword" } } },
      "content": { "type": "text", "analyzer": "chinese" },
      "price":   { "type": "double" },
      "category":{ "type": "keyword" },
      "published": { "type": "date" }
    }
  }
}'

# 写入文档
curl -X PUT http://localhost:8891/books/_doc/1 -H 'Content-Type: application/json' -d '{
  "title": "Java Search Engine",
  "content": "上海是中国最大的城市",
  "price": 19.9,
  "category": "tech",
  "published": "2024-01-15"
}'

# 检索 + 高亮 + 聚合
curl -X POST http://localhost:8891/books/_search -H 'Content-Type: application/json' -d '{
  "query": { "match": { "title": "java" } },
  "highlight": { "fields": { "title": {} } },
  "aggs": { "by_cat": { "terms": { "field": "category" } } }
}'
```

## 配置

`application.yml` 或环境变量：

| 配置项 | 环境变量 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `server.port` | `SERVER_PORT` | `8891` | HTTP 端口 |
| `z-search.data-dir` | `Z_SEARCH_DATA_DIR` | `${user.home}/.z-search/data` | 索引数据目录 |
| `z-search.api-key` | `Z_SEARCH_API_KEY` | 空（不鉴权） | 设置后要求请求头 `Authorization: ApiKey <key>` 或 `X-API-Key: <key>` |
| `z-search.console-enabled` | — | `true` | 控制台开关配置项（控制台静态资源位于 admin 模块） |
| `z-search.ilm.enabled` | `Z_SEARCH_ILM_ENABLED` | `true` | 是否启用 ILM 后台调度 |
| `z-search.ilm.interval-ms` | `Z_SEARCH_ILM_INTERVAL_MS` | `60000` | ILM 后台调度间隔（毫秒，`0` 关闭） |
| `z-search.replica-peers` | `Z_SEARCH_REPLICA_PEERS` | 空 | 副本节点基地址，逗号分隔（如 `http://node2:8891,http://node3:8891`） |
| `z-search.replication-required` | `Z_SEARCH_REPLICATION_REQUIRED` | `false` | 副本推送失败时是否让写请求返回 503（默认尽力而为仅记日志） |
| `z-search.replication-timeout-ms` | `Z_SEARCH_REPLICATION_TIMEOUT_MS` | `5000` | 副本推送/探活超时（毫秒） |

> 设置 `Z_SEARCH_API_KEY` 时，`/console/**` 与 `/actuator/health` 豁免鉴权，避免页面本身无法打开。

## REST API

兼容常见 Elasticsearch 调用方式，错误响应统一为 `{"error":{"type":...,"reason":...},"status":...}`。

### 集群与索引

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/` | 引擎信息与能力列表 |
| `GET` | `/_cluster/health` | 集群健康（单节点恒为 green） |
| `GET` | `/_cluster/stats` | 集群统计 |
| `GET` | `/_cat/indices?format=json&v=true` | 索引列表（text / json） |
| `GET` | `/{index}/_stats`、`/_stats` | 索引统计 |
| `HEAD` | `/{index}` | 索引或别名是否存在 |
| `PUT` | `/{index}` | 创建索引（可带 `settings` / `mappings` / `aliases`） |
| `DELETE` | `/{index}` | 删除索引并清理相关别名 |
| `GET` | `/{index}/_mapping`、`/{index}/_mapping/field/{field}` | 查看 mapping |
| `PUT`/`POST` | `/{index}/_mapping` | 增量合并 mapping（类型冲突报 400） |
| `GET`/`PUT` | `/{index}/_settings` | 查看 / 更新 settings |
| `POST` | `/_refresh`、`/{index}/_refresh` | 刷盘（fsync translog） |

### 快照与恢复（本地文件快照）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `PUT` | `/_snapshot/{name}` | 创建本地快照；可选 `?indices=a,b` 或请求体 `{"indices":"a,b"}`（默认全部索引） |
| `GET` | `/_snapshot` | 列出快照（`snapshot` / `indices` / `created_millis` / `state`） |
| `GET` | `/_snapshot/{name}` | 查看单个快照元数据 |
| `POST` | `/_snapshot/{name}/_restore` | 从快照恢复索引；可选 `indices` / `overwrite: true`（已存在索引默认返回 409） |
| `DELETE` | `/_snapshot/{name}` | 删除快照 |

快照保存在 `dataDir/_snapshots/<name>/`（索引 `meta.json` + `translog.jsonl` 副本，写入时刷盘），
创建过程先写临时目录再原子移动；恢复后自动重建倒排索引与文档状态。

### 索引生命周期（ILM）与 rollover

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `PUT` | `/_ilm/policy/{name}` | 创建/覆盖策略，请求体 `{"policy":{"phases":{...}}}` |
| `GET` | `/_ilm/policy`、`/_ilm/policy/{name}` | 查看全部 / 单个策略（含 `version`、`modified_date`） |
| `DELETE` | `/_ilm/policy/{name}` | 删除策略 |
| `POST` | `/_ilm/run` | 立即执行一轮 ILM（返回 `executed`/`errors`） |
| `GET` | `/{index}/_ilm/explain` | 查看索引受管状态、当前阶段、下一步动作与条件状态 |
| `POST` | `/{alias}/_rollover`、`/{alias}/_rollover/{newIndex}` | 手动滚动（支持 `?dry_run=true` 与请求体条件 `max_docs` / `max_age`） |

- 策略阶段支持 `hot`、`warm`、`cold`、`delete`，阶段 `min_age` 从索引 `creation_date` 起算，时长单位 `ms`/`s`/`m`/`h`/`d`。
- 支持动作：`hot.rollover`（条件 `max_docs` / `max_age`，至少一个）、`warm`/`cold.readonly`（设置 `index.blocks.write=true` 并在写入/更新/删除/bulk/delete_by_query 处返回 403 `cluster_block_exception`）、`delete.delete`（删除索引并清理别名）。
- 索引通过 settings `index.lifecycle.name` 绑定策略；需要自动/手动 rollover 时再配置 `index.lifecycle.rollover_alias`。别名需只指向当前索引，滚动后新索引继承 mapping/settings（移除写阻断），别名切到新索引；后续 tick 不会对旧索引重复滚动。
- 示例：
  ```bash
  PUT /logs-000001  {"aliases":{"logs":{}},"mappings":{"properties":{"msg":{"type":"text"}}}}
  PUT /logs-000001/_settings {"index.lifecycle.name":"logs_policy","index.lifecycle.rollover_alias":"logs"}
  PUT /_ilm/policy/logs_policy {"policy":{"phases":{
    "hot":{"actions":{"rollover":{"max_docs":100000}}},
    "warm":{"min_age":"7d","actions":{"readonly":{}}},
    "delete":{"min_age":"30d","actions":{"delete":{}}}
  }}}
  POST /logs/_rollover?dry_run=true {"max_docs":100000}
  POST /_ilm/run
  ```
- 策略保存在 `dataDir/ilm_policies.json`，索引创建时间保存在各索引 `meta.json` 的 `creation_date`，重启后保留。

### 副本复制与集群视图

配置 `z-search.replica-peers` 后，本节点作为主节点把成功的写请求（索引/文档/bulk/别名/映射/设置/rollover 等）同步重放到各副本节点；搜索、计数、分析、刷新、快照与 `_ilm/run` 不转发。

- 自动生成 ID 的 `POST /{index}/_doc` 会用响应里的 `_id` 改写为显式 `PUT /{index}/_doc/{id}` 再推副本，保证两端文档 ID 一致。
- 转发请求携带 `X-Z-Search-Replicated: 1`，副本节点据此跳过再次转发，避免环路；副本节点也会校验 `Z_SEARCH_API_KEY`（若配置）。
- 默认 `z-search.replication-required=false`：副本失败只记 WARN 日志，本地写入仍成功；设为 `true` 时写请求返回 503 `replication_failure`。
- `GET /_cluster/health` 会探测副本可达性并更新 `number_of_nodes`/`number_of_data_nodes`，任一不可达时状态为 `yellow`；`GET /_cluster/nodes` 返回本地节点与副本节点列表（含 `reachable`、`name` 等）。
- 边界：这是单向全量主→副本复制，不做分片路由、分布式一致性、自动故障切换与副本读分流；客户端读仍访问所连节点。

### 文档

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `PUT`/`POST` | `/{index}/_doc/{id}` | 写入或覆盖文档（首次返回 201，更新返回 200） |
| `POST` | `/{index}/_doc` | 自动生成 ID 写入 |
| `GET`/`HEAD` | `/{index}/_doc/{id}` | 读取文档（不存在返回 404） |
| `DELETE` | `/{index}/_doc/{id}` | 删除文档（不存在返回 404 + `result:not_found`） |
| `POST` | `/{index}/_update/{id}` | 局部合并更新，支持 `doc_as_upsert`、`upsert` |
| `POST` | `/_bulk`、`/{index}/_bulk` | NDJSON 批量 `index`/`create`/`update`/`delete` |
| `POST` | `/{index}/_delete_by_query` | 按查询删除 |

写入未创建的索引时会自动建索引并动态推断 mapping（字符串→`text` + `keyword` 子字段、数字→`long`/`double`、日期字符串→`date`、对象展开为点分路径字段）；mapping 可设 `"dynamic": "strict"` 禁止新增字段。

### 检索与聚合

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET`/`POST` | `/{index}/_search`、`/_search` | 查询；支持请求体或 URL 参数 `q`、`size`、`from`、`sort`、`_source`、`min_score`、`track_total_hits`、`search_after`、`scroll` |
| `GET`/`POST` | `/_search/scroll` | 继续滚动（`scroll_id` + `scroll` 时长），返回下一页与更新后的 `_scroll_id` |
| `DELETE` | `/_search/scroll`、`/_search/scroll/{scrollId}` | 清理滚动游标（`scroll_id` 可为 `_all`） |
| `GET`/`POST` | `/{index}/_count`、`/_count` | 计数，支持 `q` 或请求体 `query` |
| `GET`/`POST` | `/{index}/_analyze`、`/_analyze` | 查看分词结果（`field` / `analyzer` / `text`） |
| `GET` | `/{index}/_aliases`、`/_aliases` | 查看别名 |
| `POST` | `/_aliases` | 增删别名（`add` / `remove`） |

**查询类型**：`match_all`、`match_none`、`match`（`operator`、`minimum_should_match`、`fuzziness`、`analyzer`）、`match_phrase`（`slop`）、`multi_match`（`fields` 支持通配符与 `field^boost`，`best_fields`/`most_fields`/`phrase`）、`term`、`terms`、`range`、`prefix`、`wildcard`、`regexp`、`exists`、`ids`、`bool`（`must`/`filter`/`should`/`must_not`/`minimum_should_match`/`boost`）、`constant_score`、`query_string` / `simple_query_string`。

`query_string` / `q` 支持：`field:value`、引号短语、`AND`/`OR`/`NOT`、括号、`field:(a OR b)` 字段分组、通配符、比较符 `>` `<` `>=` `<=`、`field^boost`、`*:*`。

**排序与分页**：`sort` 支持字符串（`price:asc`）、列表和对象写法（`{"price":{"order":"desc","missing":"_first"}}`），`_score`、`_doc` 和任意字段；`from + size` 受 `max_result_window`（默认 10000）限制。

**深度分页**：
- `search_after`：配合显式 `sort` 翻页，从命中的 `sort` 数组值之后继续取下一页（不占用 `max_result_window`）；
- `scroll`：搜索请求带 `scroll=1m` 时返回 `_scroll_id`，后续调用 `/_search/scroll` 分页遍历快照式结果；游标带 TTL（`ms`/`s`/`m`/`h`，默认 60s），过期自动清理，也可用 `DELETE /_search/scroll` 主动释放。

**高亮**：`highlight.fields`（支持 `*`）、`pre_tags`/`post_tags`（全局或字段级）、`fragment_size`、`number_of_fragments`、`require_field_match`。

**聚合**：
- 分桶：`terms`（`size`、`order`、`min_doc_count`、`missing`）、`range`、`histogram`、`date_histogram`（日历/固定间隔，UTC）、`top_hits`
- 指标：`avg`、`sum`、`min`、`max`、`value_count`、`cardinality`、`stats`、`extended_stats`
- 子聚合递归嵌套，支持跨索引聚合（准确结果，非近似）

### 分析器

内置 `standard`（默认，小写字母数字分词 + CJK 按单字）、`simple`、`whitespace`、`keyword`、`chinese`/`cjk`（中文二元切分）。索引 settings 可配置同义词：`{"synonyms": ["a,b=>c", "fast,quick"]}`（`=>` 为单向扩展，逗号为双向等价）。

### 字段类型

`text`、`keyword`、`long`、`integer`、`double`、`float`、`boolean`、`date`、`object`。`text` 支持 `analyzer`、`search_analyzer`、`fields` 多字段、`indexed`、`copy_to`、`boost`；`keyword` 支持 `ignore_above`。

## 架构

```
z-search-core
├── IndexLifecycleManager（ILM 策略持久化、阶段推进、rollover 条件与 explain）
├── analysis   AnalyzerRegistry / Token（分词 + 同义词）
├── mapping    FieldMapping / FieldType / IndexMapping / DateTimes（静态+动态 mapping）
├── index      FieldIndex（TreeMap 词典 + postings + positions + docValues）/ IndexData（文档、版本、字段索引）
├── query      QueryParser → QueryNode AST / EvalContext（BM25） / QueryNodes / AnalyzedQueries
├── search     SearchExecutor（多索引求值、排序、分页、_source、高亮、聚合） / Highlighter
├── agg        Aggregations（桶/指标/子聚合/跨索引）
└── SearchEngine（CRUD、bulk、别名、统计、meta.json + translog.jsonl 持久化）

z-search-web    SearchRestController / SearchAutoConfiguration / ApiKeyFilter / SearchExceptionHandler
                ReplicationClient + ReplicationFilter（主→副本写推送） / IlmScheduler（ILM 定时推进）
z-search-admin  ZSearchApplication / application.yml / static/console（零 CDN 单页控制台）
```

### 存储与持久化

- `dataDir/<index>/meta.json`：mapping 与 settings，写入采用临时文件 + 原子移动。
- `dataDir/<index>/translog.jsonl`：文档 `index`/`delete` 追加日志，单条写入后 fsync；启动时回放恢复。
- translog 操作数超过 `max(1000, docs * 2 + 100)` 时压缩重写为当前文档快照。
- `dataDir/aliases.json`：别名映射，原子写入。
- 并发：索引级 `ReentrantReadWriteLock`，搜索持读锁、写入/删除持写锁；写入串行且默认同步刷盘（`refresh` 仅做显式 fsync）。

### 匹配与打分

- 倒排索引记录 term → docId → 位置列表；`match`/`match_phrase`/`fuzzy` 基于位置和词典求值。
- BM25：`idf = ln(1 + (N - df + 0.5) / (df + 0.5))`，`k1 = 1.2`，`b = 0.75`，长度归一化基于字段平均长度。
- 数值/日期/布尔字段同时写入 docValues，用于排序、范围过滤与聚合。

## 测试

```bash
mvn -o clean test          # core 单测 + web 集成测试（API/滚动快照深分页/ILM/副本复制/API Key）
mvn -o clean package       # 产出 z-search-admin/target/z-search-admin-1.0.0.jar
```

## 边界与路线

当前明确**不提供**：
- 分片路由/分片分配、多节点 Raft 共识、自动故障切换、分布式跨节点聚合与副本读分流（`number_of_shards` 仅作为兼容字段保留，实际单索引单分片）
- 双向/自动断点续传复制（复制为写入时同步单向推送；主节点宕机后需人工切换读节点）
- `nested` 独立文档模型、painless 脚本、自定义插件
- 认证授权体系（仅可选的单 API Key 前置校验）；生产部署请置于内网或网关之后并启用 `Z_SEARCH_API_KEY`

已提供：ILM 策略/rollover/readonly/delete 自动调度、主→副本 HTTP 写复制与 `_cluster/health`/`_cluster/nodes` 节点视图。

后续可扩展方向：更多分析器（拼音、停用词、stemmer）、远端对象存储快照、向量字段与混合检索、分片路由与原生副本同步。

## License

Apache License 2.0，见 [LICENSE](LICENSE)。

---

## 文档目录

- [`_doc/001_arch/`](_doc/001_arch/) — 架构与设计文档

<!-- z-opc-foundation-sibling-registry:v1 -->
## 🔗 兄弟仓全景（z-opc-foundation 组织）

本仓隶属于 [z-opc-foundation](https://github.com/orgs/z-opc-foundation/repositories) 组织——一人公司基座的全部自研件（现存 93 仓，含私有仓；口径 2026-12-30 实读 lead 兄弟仓清单）。
> 产品成线后迁出本组织的仓（z-biz-erp / z-biz-rpa 迁入 [z-biz](https://github.com/orgs/z-biz) 组织）不在本清单内；已退役仓（z-agent-proxy / z-kb / z-ontology）迁至 [z-trash](https://github.com/z-trash) 组织 archived 只读。总清单权威持有处在 [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) `008_组织规范/005_兄弟仓清单.md`。

| 仓 | 一句话说明 |
|---|---|
| [z-agent](https://github.com/z-opc-foundation/z-agent) | 云端 Agent 平台的库与 starter——ReAct/Plan 实现 + 注册中心 + REST 网关 + 只读控制面 |
| [z-agent-kernel](https://github.com/z-opc-foundation/z-agent-kernel) | Agent 框架基座——消息/工具/记忆/provider/会话 SPI + 轻量默认实现（纯 POJO 无 Spring） |
| [z-arthas](https://github.com/z-opc-foundation/z-arthas) | 纯 z-util 生态的 Java 在线诊断工具（对标 Arthas；原名 arthas，2026-12-24 正名）——attach 运行中 JVM，watch/trace/stack/monitor/tt/jad/dump/redefine/mc/ext；1.5.0 纯反射接入 z-jvm guest VM |
| [z-asset](https://github.com/z-opc-foundation/z-asset) | 企业资产台账——实物设备全生命周期 + 域名/证书/许可到期提醒 |
| [z-beat](https://github.com/z-opc-foundation/z-beat) | 轻量服务端日志采集代理（Z-BEAT）——按 z-observer 帧协议采集上报，配 z-observer / z-olap 消费 |
| [z-biz](https://github.com/z-opc-foundation/z-biz) | 商务外壳域——客户/合同/票据/对账四聚合 |
| [z-boot](https://github.com/z-opc-foundation/z-boot) | Spring Boot Starter 聚合仓 + 版本权威（火车制）——唯一消费入口 z-boot-parent |
| [z-bot](https://github.com/z-opc-foundation/z-bot) | 本地 agent 应用——终端 CLI + HTTP/SSE web 控制台 + 多通道 gateway（飞书/钉钉/webhook） |
| [z-cache](https://github.com/z-opc-foundation/z-cache) | RESP2 协议兼容的分布式内存缓存——Java 8 + Netty，Redis 客户端零修改直连 |
| [z-camuda](https://github.com/z-opc-foundation/z-camuda) | 【已退役·归档】基于 Camunda 的工作流封装层（原 z-wf 改名，与现行 z-wf 无共同历史） |
| [z-chaos](https://github.com/z-opc-foundation/z-chaos) | 纯 z-util 生态的 Java 混沌工程/故障注入工具（对标 ChaosBlade 的 JVM 方法级注入面）——attach 运行中 JVM，不改代码不重启，对指定类/方法注入延迟/异常/返回空值/比例抽样故障，destroy/reset 秒级回滚字节码 |
| [z-cognition](https://github.com/z-opc-foundation/z-cognition) | 业务认知域/认知舱——术语/概念/证据链 + memory/kb/ontology 渐进式模块 |
| [z-community](https://github.com/z-opc-foundation/z-community) | 社区线——技术社区/学习专栏/市场资源（自 z-team-org-community 独立成仓） |
| [z-config](https://github.com/z-opc-foundation/z-config) | 分布式配置中心 + 服务注册中心（类 Nacos）——Netty 长连接推送 + React 控制台 |
| [z-coord](https://github.com/z-opc-foundation/z-coord) | 分布式协调基础层（Raft 共识 + MVCC KV + Lease + Watch + Txn + 选主/锁/服务注册 recipe）——对标 etcd/ZooKeeper 内核，z-opcs/z-rpc 已依赖 |
| [z-crm](https://github.com/z-opc-foundation/z-crm) | 客户关系管理（CRM）——客户/联系人/商机/跟进/线索/合同/回款/任务/工单 9 表 + 总览统计，一个依赖拿到全套 `/api/crm/**` 与 `/z-crm/*` 前端面 |
| [z-ctc](https://github.com/z-opc-foundation/z-ctc) | 4A 中心——认证/授权/账户/审计，多租户 JWT + SSO 跨子域 |
| [z-db](https://github.com/z-opc-foundation/z-db) | 自研 Java 17 嵌入式关系型数据库——SQL/索引/事务/WAL+快照持久化 + JDBC 驱动 |
| [z-depot](https://github.com/z-opc-foundation/z-depot) | 自研制品仓库——Maven/npm/OCI 镜像与通用制品托管，替代外部 Nexus（2026-12-30 建仓并推送骨架） |
| [z-dms](https://github.com/z-opc-foundation/z-dms) | 数据源管控底座——统一登记、统一建池、统一探活、变更统一推送 |
| [z-docdb](https://github.com/z-opc-foundation/z-docdb) | 轻量嵌入式文档数据库（JSON 文档 + 过滤器 + 更新算子 + 二级索引 + 聚合）——存储引擎复用 z-util-kv，零第三方运行时依赖 |
| [z-env](https://github.com/z-opc-foundation/z-env) | 本地中间件与基础设施环境——31 个 docker-compose 场景 + make 一键运维 |
| [z-erp](https://github.com/z-opc-foundation/z-erp) | 进销存（ERP）全栈独立仓——物料/供应商/仓库/库存/采购/销售/退货/调拨/盘点 17 表 + 总览，出入库校验库存走事务回滚（⚠ 2026-11-18 旧 z-erp 迁入 z-biz 更名 z-biz-erp；本仓为 2026-12-19 同名重建新仓，与旧仓无共同历史） |
| [z-etl](https://github.com/z-opc-foundation/z-etl) | ETL 引擎——DataX 式线性作业 + Flink 式 DAG 流管道（键控状态/水位/窗口） |
| [z-ext](https://github.com/z-opc-foundation/z-ext) | Java 扩展点框架——@ExtPoint/@ExtImpl 运行期选实现，五档侵入方式 |
| [z-fms](https://github.com/z-opc-foundation/z-fms) | 新制造财务管理系统（FMS）——总账/凭证/科目/账簿/结账/应收应付/往来/资金/费用/成本/固定资产/工资/预算/发票税务/报表/分析/驾驶舱 16 域 + z-meta 元数据仓，`/api/fms/**` 与 `/z-fms/*` |
| [z-frontend-chart](https://github.com/z-opc-foundation/z-frontend-chart) | 平台共享图表包 @yuku123/z-frontend-chart——自研零依赖 Canvas 2D 引擎（16 类图型）+ ECharts 适配层 + ChartOption 契约（2026-12-19 自 z-frontend-render 隔离；0.3.0 图型大扩展） |
| [z-frontend-common](https://github.com/z-opc-foundation/z-frontend-common) | 全仓共享前端基座——AppLayout/LoginPage 等前端规范的唯一承载 |
| [z-frontend-markdown](https://github.com/z-opc-foundation/z-frontend-markdown) | Markdown 通用共享组件包（npm）——MarkdownLiveEditor/NoteMarkdown/MermaidBlock 单一真源 |
| [z-frontend-render](https://github.com/z-opc-foundation/z-frontend-render) | 平台共享前端渲染引擎——后端 schema 是唯一事实源，报表与低代码共用 |
| [z-graph](https://github.com/z-opc-foundation/z-graph) | 独立图数据库——MVCC 版本链存储 + OpenCypher 子集 + Bolt 风格协议 + React 控制台 |
| [z-gw](https://github.com/z-opc-foundation/z-gw) | 自研高性能 API 网关——Netty 手写运行时，Route/Predicate/Filter 模型可嵌 Spring Boot |
| [z-indexer](https://github.com/z-opc-foundation/z-indexer) | 【已抛弃·不克隆】代码索引服务——仓库注册表 + 定时重建索引 + 符号/调用链查询（CEO 2026-12-16 口径已抛弃，能力归 z-cognition 承接） |
| [z-introduce](https://github.com/z-opc-foundation/z-introduce) | 组织仓库展示站——全仓实测元数据汇总成可搜索静态站点 |
| [z-jvm](https://github.com/z-opc-foundation/z-jvm) | 用 Java 写的迷你 JVM——自研类加载 + 字节码解释器 + 宿主互操作；1.1.0 带 guest 诊断桥（可被 z-arthas attach 观测与热替换） |
| [z-kv](https://github.com/z-opc-foundation/z-kv) | 自研 Java 17 嵌入式有序 KV 引擎——LSM-Tree/WAL/SSTable/Bloom 过滤/快照/写批/分级压缩，零第三方运行时依赖（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-laya](https://github.com/z-opc-foundation/z-laya) | 本地决策模型服务与语料/训练管理台——Jev 兼容的结构化判定（choice/score/noul 带概率），自养语料与模型（2026-12-30 建仓并推送；此前本地无 .git） |
| [z-lc](https://github.com/z-opc-foundation/z-lc) | 低代码平台——DB 驱动通用 CRUD 引擎 + 报表/模型设计框架 |
| [z-llm-agent](https://github.com/z-opc-foundation/z-llm-agent) | CLI Agent 服务化——把本机 CLI agent（CC/Hermes/Qoder 等）暴露成 OpenAI 兼容对话 API |
| [z-llm-gateway](https://github.com/z-opc-foundation/z-llm-gateway) | LLM 网关——OpenAI/Anthropic 双协议面 + 多 vendor 凭据池、限流与 token 记账 |
| [z-llm-msghub](https://github.com/z-opc-foundation/z-llm-msghub) | msgHub 中心消息路由——WebSocket 中心枢纽 + Agent 侧客户端 SDK |
| [z-mcp](https://github.com/z-opc-foundation/z-mcp) | MCP 服务端 + 上游聚合网关——Java 8 手写协议层，Spring Boot 自动装配 |
| [z-meta](https://github.com/z-opc-foundation/z-meta) | 元数据管理平台——租户/应用/接口清单登记 + @BizModel 业务模型采集 |
| [z-mill](https://github.com/z-opc-foundation/z-mill) | 资料磨坊——全格式文档转 Markdown/JSON/纯文本/HTML（对标 MinerU） |
| [z-mist](https://github.com/z-opc-foundation/z-mist) | KMS 分布式密钥/秘密管理平台——集中加密存储 + Netty 协议 + starter 嵌入 |
| [z-mq](https://github.com/z-opc-foundation/z-mq) | 自研分布式消息队列——NameServer+Broker+Store，形状对标 RocketMQ、自有 Netty 协议 |
| [z-msg](https://github.com/z-opc-foundation/z-msg) | 多通道消息 + WebSocket 实时下发基础设施——短信/邮件/站内信/Webhook/IM 平台 |
| [z-observer](https://github.com/z-opc-foundation/z-observer) | 可观测性域——指标/日志/链路 + 告警引擎 |
| [z-olap](https://github.com/z-opc-foundation/z-olap) | 自研 Java 17 嵌入式列式分析与日志数仓——时间分区/WAL/列式压缩段 + SQL 分析查询 + 保留与压缩 |
| [z-opc](https://github.com/z-opc-foundation/z-opc) | 一人公司统一后端+统一前端——单 JVM all-in-one 承载协作/Agent/RPA/交易/资产等业务域与自研中间件 |
| [z-opc-foundation-lead](https://github.com/z-opc-foundation/z-opc-foundation-lead) | 组织治理大脑——事实表、强制规范、跨仓工具集、新机器恢复钥匙（本清单权威持有处） |
| [z-opcs](https://github.com/z-opc-foundation/z-opcs) | 任务撮合/服务市场——用户付费发布诉求，持有者接单完成，金额自动瓜分 |
| [z-ops](https://github.com/z-opc-foundation/z-ops) | 个人公司运维平台——部署单元/镜像构建/WebShell/K8s 巡检 + Ops Agent 执行器 |
| [z-oss](https://github.com/z-opc-foundation/z-oss) | 对象存储服务——自持 local 后端 + aliyun/s3 对接层，starter 注入 OssTemplate |
| [z-product](https://github.com/z-opc-foundation/z-product) | 产品设计信息汇总仓（开发域 PM 工件） |
| [z-qa](https://github.com/z-opc-foundation/z-qa) | 步骤式 API 链路测试平台——用例/计划/执行/报告/质量看板（对标 TestRail·MeterSphere） |
| [z-rpc](https://github.com/z-opc-foundation/z-rpc) | Java 8 + Netty RPC 框架——微内核 + SPI 插件化，形状参照 Dubbo/gRPC |
| [z-rtc](https://github.com/z-opc-foundation/z-rtc) | 生产级实时音视频基础层（WebRTC 信令 + SDP/ICE 协商 + SFU 房间转发 + 媒体轨道模型）——对标 LiveKit/Janus 传输面，JDK 17 + Netty，与 z-voice-demo（ASR/TTS 对话）分工不重叠 |
| [z-schedule](https://github.com/z-opc-foundation/z-schedule) | 分布式任务调度中枢（对标 XXL-Job）——选主 + 时间环排期，starter 嵌入宿主 |
| [z-script](https://github.com/z-opc-foundation/z-script) | 多 DSL 脚本平台 + Mock 平台——沙箱执行/版本灰度/可注册 MCP Tool，starter 内嵌 |
| [z-search](https://github.com/z-opc-foundation/z-search) | 自研 Java 17 全文检索与分析引擎——ES 风格 REST API + 控制台 **（本仓）** |
| [z-security](https://github.com/z-opc-foundation/z-security) | 安全线缝合层（原名 z-biz-security，2026-12-15 正名）——场景化策略注册 + 四段流水线缝合与拦截判定 |
| [z-security-audit](https://github.com/z-opc-foundation/z-security-audit) | 审计与合规留痕（数据安全线留痕段）——事件模型 + 哈希链 + 事件出口 SPI + 留存期策略（原 z-audit，2026-12-21 核实 org 内已更名） |
| [z-security-baseline](https://github.com/z-opc-foundation/z-security-baseline) | 终端基线合规引擎（终端安全线预防面）——规则库 + 只读探针 + 判定 + 评分 + 报告 + CLI |
| [z-security-cloud](https://github.com/z-opc-foundation/z-security-cloud) | 云安全态势与权限治理工作台（安全线云原生面）——CSPM 配置检查 + CIEM 权限治理 + 暴露路径 |
| [z-security-compliance](https://github.com/z-opc-foundation/z-security-compliance) | 安全合规与治理工作台（安全线编排系统）——等保2.0/ISO27001 控制项 → 跨仓证据 → 四态评估 + 差距分析 |
| [z-security-detect](https://github.com/z-opc-foundation/z-security-detect) | 端点检测引擎（终端安全线判别面）——规则库 + 条件求值 + 窗口阈值 + 告警抑制 |
| [z-security-forensics](https://github.com/z-opc-foundation/z-security-forensics) | 终端取证引擎（终端安全线复盘面）——证据链 + 时间线 + 可核验取证包 |
| [z-security-llm](https://github.com/z-opc-foundation/z-security-llm) | LLM 应用安全守卫与评测工作台（安全线 AI 攻击面）——四点位护栏 + 工具分级策略 + 红队评测 |
| [z-security-mask](https://github.com/z-opc-foundation/z-security-mask) | 脱敏与遮蔽引擎（数据安全线脱敏段）——按敏感命中位置遮蔽，策略即数据（原 z-mask，2026-12-21 核实已更名） |
| [z-security-network](https://github.com/z-opc-foundation/z-security-network) | 网络安全策略审计台（安全线网络面）——规则表审计 + 遮蔽/冗余 + 推断暴露面 + 分段合规 |
| [z-security-redteam](https://github.com/z-opc-foundation/z-security-redteam) | 紫队与检测覆盖度工作台（安全线红队侧）——威胁画像 + 假设 + 覆盖度 + 检测工程待办 |
| [z-security-response](https://github.com/z-opc-foundation/z-security-response) | 响应处置引擎（终端安全线动手面）——剧本 + 审批闸 + 执行器 + 回滚 |
| [z-security-secret](https://github.com/z-opc-foundation/z-security-secret) | 凭据泄露检测台（安全线 secret 扫描面）——规则 + 掩码指纹 + 白名单 + 准入闸（不存原文不验活） |
| [z-security-sense](https://github.com/z-opc-foundation/z-security-sense) | 敏感识别与分类分级引擎（数据安全线底座）——规则目录 + 可插拔识别器 + 分类分级（原 z-sense，2026-12-21 核实已更名） |
| [z-security-supplychain](https://github.com/z-opc-foundation/z-security-supplychain) | 软件供应链安全与准入工作台（安全线供应链面）——SBOM + 依赖漏洞 + 许可证 + 制品验签 + 准入闸 |
| [z-security-telemetry](https://github.com/z-opc-foundation/z-security-telemetry) | 终端采集与遥测引擎（终端安全线事实来源）——事件模型 + 5 类探测器 + 编排 + 去重 + NDJSON 导出 |
| [z-security-threatintel](https://github.com/z-opc-foundation/z-security-threatintel) | 威胁情报与狩猎工作台（终端安全线情报面）——IOC 库 + 导入校验 + 指标比对 + 狩猎 |
| [z-security-threatmodel](https://github.com/z-opc-foundation/z-security-threatmodel) | 威胁建模与风险评估工作台（安全线设计期）——DFD + STRIDE + 攻击树 + DREAD + 覆盖矩阵 |
| [z-security-vuln](https://github.com/z-opc-foundation/z-security-vuln) | 脆弱性管理工作台（安全线处置闭环）——漏洞/资产目录 + 状态机 + SLA + 例外到期 + 逾期复测 |
| [z-security-watermark](https://github.com/z-opc-foundation/z-security-watermark) | 水印引擎（数据安全线水印段）——显式文字/图片隐写/盲水印，三种技术成对「打+验」（原 z-watermark，2026-12-21 核实已更名） |
| [z-skill](https://github.com/z-opc-foundation/z-skill) | Skill 平台聚合器——归一化各家 Skill 形状，再按各家 API 形状发回 |
| [z-surl](https://github.com/z-opc-foundation/z-surl) | 短网址服务——短码生成/解析/命中统计，starter 一行集成 |
| [z-task](https://github.com/z-opc-foundation/z-task) | 任务协作平台——项目空间/看板/任务卡片（看板范式，对标 Trello·Teambition） |
| [z-team](https://github.com/z-opc-foundation/z-team) | 数字员工协同域——全栈独立仓，自 z-opc 毕业 |
| [z-trade](https://github.com/z-opc-foundation/z-trade) | 交易域独立仓——自 z-opc reactor 迁出 |
| [z-training](https://github.com/z-opc-foundation/z-training) | 培训线——课程/路径/考试/素材/视频/积分（自 z-team-org-learning 独立成仓并更名 training） |
| [z-tsdb](https://github.com/z-opc-foundation/z-tsdb) | 自研 Java 17 嵌入式时序数据库——标签索引/时间分区/WAL/列式压缩段 + 降采样聚合 |
| [z-util](https://github.com/z-opc-foundation/z-util) | 底层 Java 工具库——89 个模块 POM，Java 8/17 口径，按需引用按需升级 |
| [z-vector](https://github.com/z-opc-foundation/z-vector) | 自研 Java 向量数据库——嵌入式+可独立部署，ANN+Payload 过滤，兼容 Qdrant REST |
| [z-voice-demo](https://github.com/z-opc-foundation/z-voice-demo) | 语音链路 demo——流式识别→kernel LLM→流式 TTS→可打断 的契约验证实现 |
| [z-webide](https://github.com/z-opc-foundation/z-webide) | 企业级 WebIDE 后端——Git 仓/共享目录秒变 code-server 实例，全生命周期管理 |
| [z-wf](https://github.com/z-opc-foundation/z-wf) | 自研流程引擎——不依赖 Camunda/Flowable，定义层与运行时全自研 |
