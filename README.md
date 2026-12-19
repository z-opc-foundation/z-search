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
