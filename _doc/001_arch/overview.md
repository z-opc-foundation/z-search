# z-search 架构概览

## 目标与定位

z-search 是完全自研的 Java 17 全文检索与分析引擎，对外提供 Elasticsearch 风格的 JSON over HTTP 接口，内部不依赖 Lucene/ES 或任何外部中间件。适合站内搜索、内容检索、配置/文档检索等单节点场景。

## 模块划分

- **z-search-core**：引擎内核，纯 Java + Jackson + SLF4J。
- **z-search-web**：Spring Boot 自动装配（`SearchAutoConfiguration`，通过 `AutoConfiguration.imports` 注册）、`SearchRestController`、`SearchExceptionHandler`、可选 `ApiKeyFilter`。
- **z-search-admin**：可执行 fat jar（`ZSearchApplication`）、`application.yml`、静态控制台资源 `static/console/`。

## 核心数据流

### 写入路径

```
REST /_doc、/_bulk、_update
  → SearchEngine（索引写锁）
  → IndexData.indexDocument
      ├─ 旧文档删除（postings / docValues / docTerms）
      ├─ 源文档扁平化（对象→点分路径，列表展开）
      ├─ 动态 mapping 推断（文本/数字/日期/布尔/对象，可 strict 禁止）
      ├─ copy_to 字段复制
      ├─ 生成递增 docId，写 docs、versions
      └─ 按字段类型写入 FieldIndex（倒排 + 位置 + docValues）
  → translog.jsonl 追加（fsync）
  → mapping 变化时原子重写 meta.json
  → 操作数超阈值时压缩 translog
```

### 检索路径

```
REST /_search、/_count、/_delete_by_query
  → SearchEngine.search（解析索引表达式：逗号/通配符/别名/_all）
  → SearchExecutor.execute
      ├─ 逐索引加读锁（多索引各自独立求值）
      ├─ QueryParser.parse(query 或 q) → QueryNode AST
      ├─ 节点 evaluate(EvalContext) → Map<docId, score>
      ├─ min_score 过滤、sort 值计算
      ├─ 合并排序、max_result_window 校验、分页
      ├─ _source 过滤（true/false/包含/排除/点分路径）
      ├─ Highlighter 高亮（基于分析器 token 偏移，支持片段）
      └─ Aggregations.compute（基于 DocRef：index + docId，支持跨索引与子聚合）
```

### 读锁与写锁

- 每个索引持有 `ReentrantReadWriteLock`；文档读取、搜索、聚合持读锁；写入、删除、mapping 变更持写锁。
- 写入在持锁期间完成倒排索引更新与 translog 追加；translog 在内存数据变更之后同步刷盘。
- 启动时读取 `meta.json` 重建 mapping/settings，逐行回放 `translog.jsonl` 恢复文档，再以追加模式打开 translog；别名从 `aliases.json` 加载。

## 关键设计

### 倒排索引与打分

- `FieldIndex` 使用 `TreeMap<String, Map<Integer, List<Integer>>>` 存储 term → docId → 位置列表，因而前缀/通配符查询可通过 `subMap` 或词典扫描完成。
- `text` 字段按位置记录 token（多值字段之间插入 `position_increment_gap`），支持短语/slop 与模糊匹配。
- BM25 参数：`k1=1.2`、`b=0.75`，`idf = ln(1 + (N - df + 0.5)/(df + 0.5))`；数值/日期等精确字段走 docValues 归一化比较。

### 分析器与同义词

- `standard`/`default`：字母数字连续串小写化，CJK 字符按单字切分。
- `chinese`/`cjk`：ASCII 字母数字按词，连续 CJK 段按二元组切分（单字退化）。
- `simple`：仅字母数字小写；`whitespace`：空白切分；`keyword`：整串一个词元。
- 同义词表由索引 settings 解析（支持顶层 `synonyms`、`analysis.synonyms`、`analysis.filter.*.synonyms`），在分析阶段以相同词位追加同义词，因此短语与高亮可复用位置/偏移。

### Query AST

- `QueryParser` 将 JSON DSL 或 `query_string` 解析为 `QueryNode` 树，每种查询实现 `evaluate(EvalContext)` 与 `collectTerms(...)`。
- `BoolNode` 处理 must（得分相加）、filter（只过滤不改分）、should（可配置 `minimum_should_match`）、must_not（排除）与 boost。
- `query_string` 自带词法/语法解析器，支持字段限定、引号短语、逻辑运算、括号、`field:(...)` 分组、通配符、比较符与 `^boost`。

### Mapping

- `IndexMapping` 维护扁平字段表 `path -> FieldMapping`；对象字段以点分路径表示，`fields` 多字段同时以 `parent.sub` 形式进入字段表，序列化输出保持 ES 风格嵌套（子字段挂在父字段的 `fields` 下）。
- 显式 mapping 与动态推断合并时校验类型冲突；`dynamic: strict` 时未知字段写入报错，`false` 时忽略新增字段的索引但保留 `_source`。

### 高亮

- 对每个目标字段用字段分析器重新分析原始文本，按匹配 term 收集字符偏移，合并重叠区间，再渲染 `pre_tags`/`post_tags` 并按 `fragment_size`/`number_of_fragments` 截取片段（超长片段加省略号）。
- `keyword` 等精确类型直接整值匹配。

### 聚合

- `Aggregations` 以 `DocRef{IndexData index, int docId, float score}` 为输入，因此跨索引 `/_search` 的聚合结果准确。
- 桶聚合内部递归计算子聚合；`terms` 支持 `_count`/`_key` 排序与 `_key`/`_count` 方向；`histogram` 填充空桶；`date_histogram` 支持固定间隔与 `calendar_interval`（UTC，输出 `key_as_string`）。

### 错误与安全

- `SearchException` 携带 HTTP 状态码与 ES 风格 `type`（如 `index_not_found_exception`、`illegal_argument_exception`、`document_missing_exception`），`SearchExceptionHandler` 统一转换为 `{error,status}`。
- 未配置 `@CrossOrigin("*")`；如需跨域请显式配置允许源。
- 可选 `z-search.api-key`：`ApiKeyFilter` 使用常量时间比较校验 `Authorization: ApiKey <key>` 或 `X-API-Key`，豁免 `/console/**` 与 `/actuator/health`；未配置时不启用。
- 控制台仅将 API Key 保存在浏览器 `sessionStorage`，不使用 CDN，不向页面插入未转义 HTML（全部通过 `textContent` 渲染）。

## 已知边界

- 单节点：无分片、副本、集群发现与跨节点复制；`_shards` 字段仅作兼容回显。
- 无 scroll/search_after/PIT，深度分页受 `max_result_window` 限制。
- 无独立 nested 文档模型、脚本字段、向量字段与搜索插件机制。
- translog 回放为全量顺序回放；重启耗时与操作数线性相关，依赖压缩阈值控制规模。
