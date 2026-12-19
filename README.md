# z-search

自研 Java 17 全文检索与分析引擎，提供 Elasticsearch 风格的 REST API、Query DSL、聚合与内置控制台。
零外部中间件依赖：倒排索引、BM25 打分、词典、聚合、持久化全部在本进程内完成，单个可执行 jar 即可运行。

> 定位：单节点、轻量、可完全自主掌控的站内搜索/日志检索/文档检索内核。
> 当前不提供分布式集群、分片路由与副本同步（详见[边界与路线](#边界与路线)）；支持 `search_after` 与 `scroll` 深度分页。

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
├── analysis   AnalyzerRegistry / Token（分词 + 同义词）
├── mapping    FieldMapping / FieldType / IndexMapping / DateTimes（静态+动态 mapping）
├── index      FieldIndex（TreeMap 词典 + postings + positions + docValues）/ IndexData（文档、版本、字段索引）
├── query      QueryParser → QueryNode AST / EvalContext（BM25） / QueryNodes / AnalyzedQueries
├── search     SearchExecutor（多索引求值、排序、分页、_source、高亮、聚合） / Highlighter
├── agg        Aggregations（桶/指标/子聚合/跨索引）
└── SearchEngine（CRUD、bulk、别名、统计、meta.json + translog.jsonl 持久化）

z-search-web    SearchRestController / SearchAutoConfiguration / ApiKeyFilter / SearchExceptionHandler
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
mvn -o clean test          # core 单测 + web 集成测试（随机端口 Tomcat + 临时数据目录） + API Key 过滤器单测
mvn -o clean package       # 产出 z-search-admin/target/z-search-admin-1.0.0.jar
```

## 边界与路线

当前明确**不提供**：
- 多节点集群、分片分配、副本与故障转移（`number_of_shards` 仅作为兼容字段保留，实际单索引单分片）
- `nested` 独立文档模型、painless 脚本、自定义插件
- 认证授权体系（仅可选的单 API Key 前置校验）；生产部署请置于内网或网关之后并启用 `Z_SEARCH_API_KEY`

后续可扩展方向：更多分析器（拼音、停用词、stemmer）、远端对象存储快照、向量字段与混合检索、只读副本、多节点集群与分片路由。

## License

Apache License 2.0，见 [LICENSE](LICENSE)。
