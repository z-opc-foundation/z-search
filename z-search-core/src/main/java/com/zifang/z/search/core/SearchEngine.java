package com.zifang.z.search.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zifang.z.search.core.analysis.AnalyzerRegistry;
import com.zifang.z.search.core.analysis.Token;
import com.zifang.z.search.core.index.IndexData;
import com.zifang.z.search.core.mapping.FieldMapping;
import com.zifang.z.search.core.mapping.IndexMapping;
import com.zifang.z.search.core.query.EvalContext;
import com.zifang.z.search.core.query.QueryNode;
import com.zifang.z.search.core.query.QueryParser;
import com.zifang.z.search.core.search.SearchExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * z-search 搜索引擎内核。
 * 单节点、多索引；每个索引内存倒排 + translog/meta 落盘，重启自动恢复。
 */
public class SearchEngine {
    private static final Logger log = LoggerFactory.getLogger(SearchEngine.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final Path dataDir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ConcurrentHashMap<String, IndexHolder> indices = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ScrollCursor> scrolls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> aliases = new ConcurrentHashMap<>();
    private final AtomicLong searchCount = new AtomicLong();
    private final AtomicLong indexedCount = new AtomicLong();
    private final long startedAt = System.currentTimeMillis();
    private volatile boolean closed = false;
    private final IndexLifecycleManager ilm;

    public static final class IndexHolder {
        public final String name;
        public final Path dir;
        public final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        public volatile IndexData data;
        public FileChannel translog;
        public long translogOps;
        public volatile long creationDateMillis;

        IndexHolder(String name, Path dir, IndexData data) {
            this.name = name;
            this.dir = dir;
            this.data = data;
        }
    }

    public SearchEngine(Path dataDir) {
        if (dataDir == null) {
            throw new IllegalArgumentException("dataDir 不能为空");
        }
        this.dataDir = dataDir.toAbsolutePath();
        try {
            Files.createDirectories(this.dataDir);
            loadAliases();
            loadIndices();
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "初始化数据目录失败: " + e.getMessage(), e);
        }
        this.ilm = new IndexLifecycleManager(this);
    }

    public IndexLifecycleManager ilm() {
        return ilm;
    }

    public Path getDataDir() {
        return dataDir;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    // ---------------- index lifecycle ----------------

    private void loadIndices() throws IOException {
        try (Stream<Path> stream = Files.list(dataDir)) {
            List<Path> dirs = new ArrayList<>();
            stream.filter(Files::isDirectory).forEach(dirs::add);
            dirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
            for (Path dir : dirs) {
                Path meta = dir.resolve("meta.json");
                if (!Files.isRegularFile(meta)) {
                    continue;
                }
                String name = dir.getFileName().toString();
                IndexHolder holder = loadIndexDir(name, dir);
                indices.put(name, holder);
                log.info("loaded index [{}] docs={} fields={}", name,
                        holder.data.getDocs().size(), holder.data.getMapping().getFields().size());
            }
        }
    }

    private IndexHolder loadIndexDir(String name, Path dir) throws IOException {
        Map<String, Object> metaMap = mapper.readValue(dir.resolve("meta.json").toFile(), MAP_TYPE);
        Map<String, Object> mappingMap = metaMap.get("mapping") instanceof Map
                ? castMap(metaMap.get("mapping")) : new LinkedHashMap<>();
        Map<String, Object> settings = metaMap.get("settings") instanceof Map
                ? castMap(metaMap.get("settings")) : new LinkedHashMap<>();
        IndexData data = new IndexData(name, IndexMapping.fromMap(mappingMap), settings);
        replayTranslog(dir.resolve("translog.jsonl"), data);
        IndexHolder holder = new IndexHolder(name, dir, data);
        holder.translog = openTranslog(dir.resolve("translog.jsonl"));
        long lines = 0;
        if (Files.isRegularFile(dir.resolve("translog.jsonl"))) {
            try (Stream<String> ls = Files.lines(dir.resolve("translog.jsonl"))) {
                lines = ls.filter(l -> !l.isBlank()).count();
            }
        }
        holder.translogOps = lines;
        holder.creationDateMillis = metaMap.get("creation_date") instanceof Number
                ? ((Number) metaMap.get("creation_date")).longValue()
                : Files.getLastModifiedTime(dir.resolve("meta.json")).toMillis();
        return holder;
    }

    private void replayTranslog(Path file, IndexData data) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (Stream<String> lines = Files.lines(file, StandardCharsets.UTF_8)) {
            lines.filter(l -> !l.isBlank()).forEach(line -> {
                try {
                    Map<String, Object> op = mapper.readValue(line, MAP_TYPE);
                    String opName = String.valueOf(op.get("op"));
                    String id = String.valueOf(op.get("id"));
                    if ("delete".equals(opName)) {
                        data.deleteDocument(id);
                    } else if ("index".equals(opName)) {
                        Map<String, Object> source = op.get("source") instanceof Map
                                ? castMap(op.get("source")) : new LinkedHashMap<>();
                        data.indexDocument(id, source);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException("translog 行解析失败: " + e.getMessage() + " line=" + line, e);
                }
            });
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "读取 translog 失败: " + e.getMessage(), e);
        }
    }

    private FileChannel openTranslog(Path file) throws IOException {
        return FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private void loadAliases() throws IOException {
        Path file = dataDir.resolve("aliases.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<String, Object> raw = mapper.readValue(file.toFile(), MAP_TYPE);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            Set<String> target = ConcurrentHashMap.newKeySet();
            if (e.getValue() instanceof List) {
                for (Object o : (List<?>) e.getValue()) {
                    target.add(String.valueOf(o));
                }
            }
            aliases.put(e.getKey(), target);
        }
    }

    private void saveAliases() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : aliases.entrySet()) {
            List<String> list = new ArrayList<>(e.getValue());
            Collections.sort(list);
            out.put(e.getKey(), list);
        }
        try {
            atomicWrite(dataDir.resolve("aliases.json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(out));
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "写 aliases.json 失败: " + e.getMessage(), e);
        }
    }

    public synchronized void createIndex(String name, Map<String, Object> body) {
        validateIndexName(name);
        if (indices.containsKey(name)) {
            throw SearchException.alreadyExists(name);
        }
        Map<String, Object> req = body == null ? new LinkedHashMap<>() : body;
        Map<String, Object> settings = extractSettings(req.get("settings"));
        Map<String, Object> mappingMap = new LinkedHashMap<>();
        if (req.get("mappings") instanceof Map) {
            mappingMap.putAll(castMap(req.get("mappings")));
        } else if (req.containsKey("properties") && req.get("properties") instanceof Map) {
            mappingMap.put("properties", req.get("properties"));
        }
        IndexMapping mapping;
        try {
            mapping = IndexMapping.fromMap(mappingMap);
        } catch (IllegalArgumentException e) {
            throw SearchException.badRequest(e.getMessage());
        }
        IndexData data = new IndexData(name, mapping, settings);
        Path dir = dataDir.resolve(name);
        try {
            Files.createDirectories(dir);
            IndexHolder holder = new IndexHolder(name, dir, data);
            holder.creationDateMillis = System.currentTimeMillis();
            writeMeta(holder);
            holder.translog = openTranslog(dir.resolve("translog.jsonl"));
            indices.put(name, holder);
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "创建索引目录失败: " + e.getMessage(), e);
        }
        if (req.get("aliases") instanceof Map) {
            for (String alias : castMap(req.get("aliases")).keySet()) {
                addAlias(alias, name);
            }
        }
    }

    public synchronized void ensureIndex(String name) {
        validateIndexName(name);
        if (!indices.containsKey(name)) {
            createIndex(name, new LinkedHashMap<>());
        }
    }

    public synchronized boolean deleteIndex(String name) {
        IndexHolder holder = indices.remove(name);
        if (holder == null) {
            return false;
        }
        holder.lock.writeLock().lock();
        try {
            closeQuietly(holder.translog);
            deleteRecursively(holder.dir);
        } finally {
            holder.lock.writeLock().unlock();
        }
        boolean aliasChanged = false;
        Iterator<Map.Entry<String, Set<String>>> it = aliases.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Set<String>> e = it.next();
            if (e.getValue().remove(name)) {
                aliasChanged = true;
                if (e.getValue().isEmpty()) {
                    it.remove();
                }
            }
        }
        if (aliasChanged) {
            saveAliases();
        }
        return true;
    }

    public boolean indexExists(String name) {
        return indices.containsKey(name) || aliases.containsKey(name);
    }

    public Set<String> indexNames() {
        List<String> list = new ArrayList<>(indices.keySet());
        Collections.sort(list);
        return new LinkedHashSet<>(list);
    }

    public List<IndexHolder> allHolders() {
        List<IndexHolder> out = new ArrayList<>();
        for (String name : indexNames()) {
            IndexHolder h = indices.get(name);
            if (h != null) {
                out.add(h);
            }
        }
        return out;
    }

    public IndexHolder holder(String name) {
        return indices.get(name);
    }

    public IndexHolder requireHolder(String name) {
        IndexHolder h = indices.get(name);
        if (h == null) {
            throw SearchException.indexNotFound(name);
        }
        return h;
    }

    /** 解析索引表达式（逗号分隔 / 通配符 / 别名 / _all）。显式索引不存在时报 404。 */
    public List<String> resolveIndices(String expr, boolean ignoreUnavailable) {
        Set<String> out = new LinkedHashSet<>();
        if (expr == null || expr.isEmpty() || "_all".equals(expr) || "*".equals(expr)) {
            out.addAll(indexNames());
            return new ArrayList<>(out);
        }
        for (String rawPart : expr.split(",")) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (part.contains("*")) {
                String regex = part.replace(".", "\\.").replace("*", ".*");
                boolean matched = false;
                for (String idx : indexNames()) {
                    if (idx.matches(regex)) {
                        out.add(idx);
                        matched = true;
                    }
                }
                for (Map.Entry<String, Set<String>> e : aliases.entrySet()) {
                    if (e.getKey().matches(regex)) {
                        for (String target : e.getValue()) {
                            if (indices.containsKey(target)) {
                                out.add(target);
                                matched = true;
                            }
                        }
                    }
                }
                if (!matched && !ignoreUnavailable && !hasWildcardIndex(regex)) {
                    // 通配符无命中在 ES 中允许返回空结果，不抛错
                }
                continue;
            }
            if (indices.containsKey(part)) {
                out.add(part);
            } else if (aliases.containsKey(part)) {
                for (String target : aliases.get(part)) {
                    if (indices.containsKey(target)) {
                        out.add(target);
                    }
                }
            } else if (!ignoreUnavailable) {
                throw SearchException.indexNotFound(part);
            }
        }
        return new ArrayList<>(out);
    }

    private boolean hasWildcardIndex(String regex) {
        for (String idx : indexNames()) {
            if (idx.matches(regex)) {
                return true;
            }
        }
        return false;
    }

    public String resolveSingleIndex(String expr) {
        if (expr == null || expr.isEmpty()) {
            throw SearchException.badRequest("缺少索引名");
        }
        if (indices.containsKey(expr)) {
            return expr;
        }
        if (aliases.containsKey(expr)) {
            List<String> targets = new ArrayList<>(aliases.get(expr));
            if (targets.size() == 1) {
                return targets.get(0);
            }
            throw SearchException.badRequest("别名 [" + expr + "] 指向多个索引，不能写操作");
        }
        throw SearchException.indexNotFound(expr);
    }

    public static void validateIndexName(String name) {
        if (name == null || name.isEmpty()) {
            throw SearchException.badRequest("索引名不能为空");
        }
        if (name.startsWith("_") || name.startsWith("-") || name.startsWith("+")) {
            throw SearchException.badRequest("索引名不能以 _ - + 开头: " + name);
        }
        if (".".equals(name) || "..".equals(name)) {
            throw SearchException.badRequest("非法索引名: " + name);
        }
        if (!name.equals(name.toLowerCase())) {
            throw SearchException.badRequest("索引名必须小写: " + name);
        }
        if (!name.matches("[a-z0-9][a-z0-9._-]*")) {
            throw SearchException.badRequest("索引名只能包含小写字母、数字、. _ -: " + name);
        }
        if (name.length() > 255) {
            throw SearchException.badRequest("索引名过长");
        }
    }

    // ---------------- mapping / settings ----------------

    public Map<String, Object> getMapping(String index) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        h.lock.readLock().lock();
        try {
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("mappings", h.data.getMapping().toMap());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(idx, inner);
            return out;
        } finally {
            h.lock.readLock().unlock();
        }
    }

    public Map<String, Object> getFieldMapping(String index, String field) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        h.lock.readLock().lock();
        try {
            FieldMapping fm = h.data.getMapping().get(field);
            Map<String, Object> fieldInfo = new LinkedHashMap<>();
            if (fm != null) {
                fieldInfo.put("full_name", field);
                Map<String, Object> spec = new LinkedHashMap<>();
                spec.put(field, fm.toMap(true));
                fieldInfo.put("mapping", spec);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(idx, Map.of("mappings", Map.of(field, fieldInfo)));
            return out;
        } finally {
            h.lock.readLock().unlock();
        }
    }

    public Map<String, Object> putMapping(String index, Map<String, Object> body) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        IndexMapping incoming = IndexMapping.fromMap(body);
        h.lock.writeLock().lock();
        try {
            boolean changed;
            try {
                changed = h.data.getMapping().merge(incoming);
            } catch (IllegalArgumentException e) {
                throw SearchException.badRequest(e.getMessage());
            }
            if (changed) {
                writeMeta(h);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("acknowledged", true);
            return out;
        } finally {
            h.lock.writeLock().unlock();
        }
    }

    public Map<String, Object> getSettings(String index) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        h.lock.readLock().lock();
        try {
            Map<String, Object> indexSettings = new LinkedHashMap<>();
            indexSettings.put("number_of_shards", 1);
            indexSettings.put("number_of_replicas", 0);
            indexSettings.put("provided_name", idx);
            for (Map.Entry<String, Object> e : h.data.getSettings().entrySet()) {
                if ("index".equals(e.getKey()) && e.getValue() instanceof Map) {
                    indexSettings.putAll(castMap(e.getValue()));
                } else {
                    indexSettings.put(e.getKey(), e.getValue());
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put(idx, Map.of("settings", Map.of("index", indexSettings)));
            return out;
        } finally {
            h.lock.readLock().unlock();
        }
    }

    public Map<String, Object> updateSettings(String index, Map<String, Object> body) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        Map<String, Object> incoming = extractSettings(body);
        h.lock.writeLock().lock();
        try {
            Map<String, Object> merged = new LinkedHashMap<>(h.data.getSettings());
            merged.putAll(incoming);
            h.data.setSettings(merged);
            writeMeta(h);
            return Map.of("acknowledged", true);
        } finally {
            h.lock.writeLock().unlock();
        }
    }

    private static Map<String, Object> extractSettings(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map) {
            Map<String, Object> m = castMap(raw);
            if (m.get("index") instanceof Map) {
                out.putAll(castMap(m.get("index")));
                for (Map.Entry<String, Object> e : m.entrySet()) {
                    if (!"index".equals(e.getKey())) {
                        out.put(e.getKey(), e.getValue());
                    }
                }
            } else {
                out.putAll(m);
            }
        }
        return out;
    }

    // ---------------- document CRUD ----------------

    public Map<String, Object> indexDoc(String index, String id, Map<String, Object> source) {
        return indexDoc(index, id, source, false);
    }

    public Map<String, Object> indexDoc(String index, String id, Map<String, Object> source, boolean createOnly) {
        validateIndexName(index);
        ensureIndex(index);
        IndexHolder h = requireHolder(index);
        String docId = id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
        h.lock.writeLock().lock();
        try {
            ensureWritable(h);
            if (createOnly && h.data.getDocs().containsKey(docId)) {
                throw SearchException.conflict("[" + docId + "]: version conflict, document already exists");
            }
            return doIndex(h, docId, source, true, true);
        } finally {
            h.lock.writeLock().unlock();
        }
    }

    private Map<String, Object> doIndex(IndexHolder h, String docId, Map<String, Object> source,
                                        boolean force, boolean persistMetaNow) throws SearchException {
        boolean existed = h.data.getDocs().containsKey(docId);
        String beforeMapping = safeJson(h.data.getMapping().toMap());
        long version;
        try {
            version = h.data.indexDocument(docId, source);
        } catch (IllegalArgumentException e) {
            throw SearchException.badRequest(e.getMessage());
        }
        String afterMapping = safeJson(h.data.getMapping().toMap());
        boolean mappingChanged = !beforeMapping.equals(afterMapping);
        appendTranslog(h, Map.of("op", "index", "id", docId, "source", source == null ? Map.of() : source), force);
        if (mappingChanged && persistMetaNow) {
            writeMeta(h);
        }
        indexedCount.incrementAndGet();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("_index", h.name);
        res.put("_id", docId);
        res.put("_version", version);
        res.put("result", existed ? "updated" : "created");
        res.put("_shards", shards(1));
        if (!persistMetaNow && mappingChanged) {
            h.translogOps += 0; // no-op; caller persists meta after bulk
        }
        return res;
    }

    public Map<String, Object> getDoc(String index, String id) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        h.lock.readLock().lock();
        try {
            Map<String, Object> src = h.data.getDocs().get(id);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("_index", idx);
            res.put("_id", id);
            if (src == null) {
                res.put("found", false);
                return res;
            }
            res.put("_version", h.data.getVersions().getOrDefault(id, 1L));
            res.put("_seq_no", 0);
            res.put("_primary_term", 1);
            res.put("found", true);
            res.put("_source", src);
            return res;
        } finally {
            h.lock.readLock().unlock();
        }
    }

    public Map<String, Object> deleteDoc(String index, String id) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        h.lock.writeLock().lock();
        try {
            ensureWritable(h);
            boolean removed = h.data.deleteDocument(id);
            if (!removed) {
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("_index", idx);
                res.put("_id", id);
                res.put("_version", 1);
                res.put("result", "not_found");
                res.put("_shards", shards(1));
                return res;
            }
            appendTranslog(h, Map.of("op", "delete", "id", id), true);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("_index", idx);
            res.put("_id", id);
            res.put("_version", 1);
            res.put("result", "deleted");
            res.put("_shards", shards(1));
            return res;
        } finally {
            h.lock.writeLock().unlock();
        }
    }

    public Map<String, Object> updateDoc(String index, String id, Map<String, Object> body) {
        String idx = resolveSingleIndex(index);
        IndexHolder h = requireHolder(idx);
        Object docRaw = body == null ? null : body.get("doc");
        Map<String, Object> doc = docRaw instanceof Map ? castMap(docRaw) : null;
        boolean docAsUpsert = body != null && Boolean.parseBoolean(String.valueOf(body.get("doc_as_upsert")));
        Map<String, Object> upsert = body != null && body.get("upsert") instanceof Map ? castMap(body.get("upsert")) : null;
        h.lock.writeLock().lock();
        try {
            ensureWritable(h);
            Map<String, Object> existing = h.data.getDocs().get(id);
            boolean existed = existing != null;
            Map<String, Object> merged;
            if (!existed) {
                if (docAsUpsert && doc != null) {
                    merged = new LinkedHashMap<>(doc);
                } else if (upsert != null) {
                    merged = new LinkedHashMap<>(upsert);
                } else {
                    throw SearchException.docMissing(idx, id);
                }
            } else {
                merged = deepMerge(existing, doc == null ? Map.of() : doc);
            }
            Map<String, Object> res = doIndex(h, id, merged, true, true);
            res.put("result", existed ? "updated" : "created");
            return res;
        } finally {
            h.lock.writeLock().unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deepMerge(Map<String, Object> base, Map<String, Object> patch) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            Object old = out.get(e.getKey());
            if (old instanceof Map && e.getValue() instanceof Map) {
                out.put(e.getKey(), deepMerge((Map<String, Object>) old, (Map<String, Object>) e.getValue()));
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    // ---------------- bulk ----------------

    public Map<String, Object> bulk(String ndjson) {
        long t0 = System.currentTimeMillis();
        List<String> lines = new ArrayList<>();
        if (ndjson != null) {
            for (String line : ndjson.split("\n")) {
                if (!line.trim().isEmpty()) {
                    lines.add(line.trim());
                }
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        boolean hadErrors = false;
        Map<String, IndexHolder> dirtyMeta = new LinkedHashMap<>();
        Set<IndexHolder> dirtyForce = new LinkedHashSet<>();
        int i = 0;
        while (i < lines.size()) {
            Map<String, Object> actionLine;
            try {
                actionLine = mapper.readValue(lines.get(i), MAP_TYPE);
            } catch (IOException e) {
                throw SearchException.badRequest("bulk 第 " + (i + 1) + " 行不是合法 JSON: " + e.getMessage());
            }
            i++;
            if (actionLine.isEmpty()) {
                throw SearchException.badRequest("bulk action 行为空");
            }
            String action = actionLine.keySet().iterator().next();
            Map<String, Object> meta = actionLine.get(action) instanceof Map
                    ? castMap(actionLine.get(action)) : new LinkedHashMap<>();
            String index = meta.get("_index") == null ? null : String.valueOf(meta.get("_index"));
            String id = meta.get("_id") == null ? null : String.valueOf(meta.get("_id"));
            String effectiveId = id == null || id.isEmpty() ? UUID.randomUUID().toString() : id;
            Map<String, Object> item = new LinkedHashMap<>();
            try {
                if ("index".equals(action) || "create".equals(action)) {
                    if (i >= lines.size()) {
                        throw SearchException.badRequest("bulk [" + action + "] 缺少文档行");
                    }
                    Map<String, Object> source = mapper.readValue(lines.get(i++), MAP_TYPE);
                    validateIndexName(index);
                    ensureIndex(index);
                    IndexHolder h = requireHolder(index);
                    h.lock.writeLock().lock();
                    try {
                        ensureWritable(h);
                        if ("create".equals(action) && h.data.getDocs().containsKey(effectiveId)) {
                            throw SearchException.conflict("[" + effectiveId + "]: version conflict, document already exists");
                        }
                        Map<String, Object> res = doIndex(h, effectiveId, source, false, false);
                        dirtyMeta.put(index, h);
                        dirtyForce.add(h);
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("_index", index);
                        entry.put("_id", effectiveId);
                        entry.put("_version", res.get("_version"));
                        entry.put("result", res.get("result"));
                        entry.put("_shards", shards(1));
                        entry.put("status", "created".equals(res.get("result")) ? 201 : 200);
                        item.put(action, entry);
                    } finally {
                        h.lock.writeLock().unlock();
                    }
                } else if ("update".equals(action)) {
                    if (i >= lines.size()) {
                        throw SearchException.badRequest("bulk [update] 缺少文档行");
                    }
                    Map<String, Object> body = mapper.readValue(lines.get(i++), MAP_TYPE);
                    if (index == null || !indices.containsKey(index)) {
                        throw SearchException.indexNotFound(String.valueOf(index));
                    }
                    IndexHolder h = requireHolder(index);
                    h.lock.writeLock().lock();
                    try {
                        ensureWritable(h);
                        Map<String, Object> existing = h.data.getDocs().get(effectiveId);
                        Object docRaw = body.get("doc");
                        Map<String, Object> doc = docRaw instanceof Map ? castMap(docRaw) : null;
                        boolean docAsUpsert = Boolean.parseBoolean(String.valueOf(body.get("doc_as_upsert")));
                        Map<String, Object> upsert = body.get("upsert") instanceof Map ? castMap(body.get("upsert")) : null;
                        boolean existed = existing != null;
                        Map<String, Object> merged;
                        if (!existed) {
                            if (docAsUpsert && doc != null) {
                                merged = new LinkedHashMap<>(doc);
                            } else if (upsert != null) {
                                merged = new LinkedHashMap<>(upsert);
                            } else {
                                throw SearchException.docMissing(index, effectiveId);
                            }
                        } else {
                            merged = deepMerge(existing, doc == null ? Map.of() : doc);
                        }
                        Map<String, Object> res = doIndex(h, effectiveId, merged, false, false);
                        dirtyMeta.put(index, h);
                        dirtyForce.add(h);
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("_index", index);
                        entry.put("_id", effectiveId);
                        entry.put("_version", res.get("_version"));
                        entry.put("result", existed ? "updated" : "created");
                        entry.put("_shards", shards(1));
                        entry.put("status", existed ? 200 : 201);
                        item.put("update", entry);
                    } finally {
                        h.lock.writeLock().unlock();
                    }
                } else if ("delete".equals(action)) {
                    if (index == null || !indices.containsKey(index)) {
                        throw SearchException.indexNotFound(String.valueOf(index));
                    }
                    IndexHolder h = requireHolder(index);
                    h.lock.writeLock().lock();
                    try {
                        ensureWritable(h);
                        boolean removed = h.data.deleteDocument(effectiveId);
                        if (removed) {
                            appendTranslog(h, Map.of("op", "delete", "id", effectiveId), false);
                            dirtyForce.add(h);
                        }
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("_index", index);
                        entry.put("_id", effectiveId);
                        entry.put("_version", 1);
                        entry.put("result", removed ? "deleted" : "not_found");
                        entry.put("_shards", shards(1));
                        entry.put("status", removed ? 200 : 404);
                        item.put("delete", entry);
                        if (!removed) {
                            hadErrors = true;
                        }
                    } finally {
                        h.lock.writeLock().unlock();
                    }
                } else {
                    throw SearchException.badRequest("不支持的 bulk 动作: " + action);
                }
            } catch (Exception e) {
                hadErrors = true;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("_index", index);
                entry.put("_id", effectiveId);
                int status = e instanceof SearchException ? ((SearchException) e).getStatus() : 400;
                String type = e instanceof SearchException ? ((SearchException) e).getType() : "illegal_argument_exception";
                entry.put("status", status);
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("type", type);
                err.put("reason", e.getMessage());
                entry.put("error", err);
                item.put(action, entry);
            }
            items.add(item);
        }
        // 批量结束后统一刷盘与持久化映射
        for (Map.Entry<String, IndexHolder> e : dirtyMeta.entrySet()) {
            IndexHolder h = e.getValue();
            h.lock.writeLock().lock();
            try {
                writeMetaIfChanged(h);
            } finally {
                h.lock.writeLock().unlock();
            }
        }
        for (IndexHolder h : dirtyForce) {
            h.lock.writeLock().lock();
            try {
                forceQuietly(h.translog);
                maybeCompact(h);
            } finally {
                h.lock.writeLock().unlock();
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("took", System.currentTimeMillis() - t0);
        res.put("errors", hadErrors);
        res.put("items", items);
        return res;
    }

    // ---------------- search / count / delete_by_query ----------------

    public Map<String, Object> search(String indexExpr, Map<String, Object> request) {
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> out = SearchExecutor.execute(this, indexExpr, request);
            searchCount.incrementAndGet();
            out.put("took", System.currentTimeMillis() - t0);
            return out;
        } catch (IllegalArgumentException e) {
            throw SearchException.badRequest(e.getMessage());
        }
    }

    // ---------------- scroll ----------------

    private static final class ScrollCursor {
        final String indexExpr;
        final Map<String, Object> baseRequest;
        final int pageSize;
        int nextFrom;
        long expiresAt;
        long ttlMillis;

        ScrollCursor(String indexExpr, Map<String, Object> baseRequest, int pageSize, long ttlMillis) {
            this.indexExpr = indexExpr;
            this.baseRequest = baseRequest;
            this.pageSize = pageSize;
            this.ttlMillis = ttlMillis;
            this.nextFrom = pageSize;
            this.expiresAt = System.currentTimeMillis() + ttlMillis;
        }
    }

    /**
     * 带 scroll 的检索：返回首批结果与 _scroll_id。scroll 游标记录查询与偏移，
     * 后续用 {@link #continueScroll(String, String)} 翻页（绕过 max_result_window）。
     */
    public Map<String, Object> searchScroll(String indexExpr, Map<String, Object> request, String scroll) {
        cleanupExpiredScrolls();
        long ttl = parseScrollTtl(scroll);
        Map<String, Object> req = request == null ? new LinkedHashMap<>() : new LinkedHashMap<>(request);
        req.remove("scroll");
        int size = intValOr(req.get("size"), 10);
        if (size <= 0) {
            throw SearchException.badRequest("scroll 的 size 必须为正");
        }
        req.put("from", 0);
        req.put("size", size);
        req.put("_scroll_bypass_window", true);
        Map<String, Object> out = search(indexExpr, req);
        String id = "zscroll-" + UUID.randomUUID();
        scrolls.put(id, new ScrollCursor(indexExpr, req, size, ttl));
        out.put("_scroll_id", id);
        return out;
    }

    public Map<String, Object> continueScroll(String scrollId, String scroll) {
        cleanupExpiredScrolls();
        if (scrollId == null || scrollId.isBlank()) {
            throw SearchException.badRequest("缺少 scroll_id");
        }
        ScrollCursor cursor = scrolls.get(scrollId);
        if (cursor == null) {
            throw SearchException.badRequest("scroll_id 不存在或已过期: " + scrollId);
        }
        Map<String, Object> req = new LinkedHashMap<>(cursor.baseRequest);
        synchronized (cursor) {
            if (System.currentTimeMillis() > cursor.expiresAt) {
                scrolls.remove(scrollId);
                throw SearchException.badRequest("scroll_id 已过期: " + scrollId);
            }
            req.put("from", cursor.nextFrom);
            req.put("size", cursor.pageSize);
            req.put("_scroll_bypass_window", true);
            cursor.nextFrom += cursor.pageSize;
            long ttl = scroll == null || scroll.isBlank() ? cursor.ttlMillis : parseScrollTtl(scroll);
            cursor.ttlMillis = ttl;
            cursor.expiresAt = System.currentTimeMillis() + ttl;
        }
        Map<String, Object> out = search(cursor.indexExpr, req);
        List<?> hits = out.get("hits") instanceof Map
                ? (List<?>) ((Map<?, ?>) out.get("hits")).get("hits") : null;
        if (hits == null || hits.isEmpty()) {
            scrolls.remove(scrollId);
        }
        out.put("_scroll_id", scrollId);
        return out;
    }

    public Map<String, Object> clearScroll(String scrollId) {
        int freed = 0;
        if ("_all".equals(scrollId)) {
            freed = scrolls.size();
            scrolls.clear();
        } else if (scrollId != null && scrolls.remove(scrollId) != null) {
            freed = 1;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("succeeded", true);
        out.put("num_freed", freed);
        return out;
    }

    private void cleanupExpiredScrolls() {
        long now = System.currentTimeMillis();
        scrolls.entrySet().removeIf(e -> now > e.getValue().expiresAt);
    }

    static long parseScrollTtl(String scroll) {
        if (scroll == null || scroll.isBlank()) {
            return 60_000L;
        }
        String s = scroll.trim().toLowerCase();
        try {
            if (s.endsWith("ms")) {
                return Math.max(1000L, Long.parseLong(s.substring(0, s.length() - 2)));
            }
            if (s.endsWith("s")) {
                return Math.max(1000L, Long.parseLong(s.substring(0, s.length() - 1)) * 1000L);
            }
            if (s.endsWith("m")) {
                return Math.max(1000L, Long.parseLong(s.substring(0, s.length() - 1)) * 60_000L);
            }
            if (s.endsWith("h")) {
                return Math.max(1000L, Long.parseLong(s.substring(0, s.length() - 1)) * 3_600_000L);
            }
            return Math.max(1000L, Long.parseLong(s));
        } catch (NumberFormatException e) {
            throw SearchException.badRequest("scroll TTL 格式非法（如 1m / 30s / 500ms）: " + scroll);
        }
    }

    private static int intValOr(Object v, int fallback) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v == null) return fallback;
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public Map<String, Object> count(String indexExpr, Object queryObj) {
        List<String> names = resolveIndices(indexExpr, false);
        long total = 0;
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("query", queryObj);
        for (String name : names) {
            IndexHolder h = requireHolder(name);
            h.lock.readLock().lock();
            try {
                QueryNode node = QueryParser.parse(queryObj, h.data);
                total += node.evaluate(new EvalContext(h.data)).size();
            } finally {
                h.lock.readLock().unlock();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", total);
        out.put("_shards", shards(names.size()));
        return out;
    }

    public Map<String, Object> deleteByQuery(String indexExpr, Object queryObj) {
        long t0 = System.currentTimeMillis();
        List<String> names = resolveIndices(indexExpr, false);
        long deleted = 0;
        for (String name : names) {
            IndexHolder h = requireHolder(name);
            h.lock.writeLock().lock();
            try {
                ensureWritable(h);
                QueryNode node = QueryParser.parse(queryObj, h.data);
                Set<Integer> docIds = node.evaluate(new EvalContext(h.data)).keySet();
                for (Integer d : docIds) {
                    String id = h.data.getIntToId().get(d);
                    if (id != null && h.data.deleteDocument(id)) {
                        appendTranslog(h, Map.of("op", "delete", "id", id), false);
                        deleted++;
                    }
                }
                forceQuietly(h.translog);
                maybeCompact(h);
            } finally {
                h.lock.writeLock().unlock();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("took", System.currentTimeMillis() - t0);
        out.put("total", deleted);
        out.put("deleted", deleted);
        out.put("batches", names.isEmpty() ? 0 : 1);
        out.put("version_conflicts", 0);
        out.put("failures", List.of());
        return out;
    }

    // ---------------- analyze ----------------

    public Map<String, Object> analyze(String index, Map<String, Object> body) {
        Map<String, Object> req = body == null ? new LinkedHashMap<>() : body;
        String text = req.get("text") == null ? "" : String.valueOf(req.get("text"));
        String analyzer = req.get("analyzer") == null ? null : String.valueOf(req.get("analyzer"));
        IndexData data = null;
        if (index != null && !index.isEmpty() && !"_all".equals(index)) {
            for (String idx : resolveIndices(index, true)) {
                IndexHolder h = indices.get(idx);
                if (h != null) {
                    data = h.data;
                    break;
                }
            }
        }
        if (req.get("field") != null) {
            String field = String.valueOf(req.get("field"));
            if (data == null) {
                throw SearchException.indexNotFound(String.valueOf(index));
            }
            FieldMapping fm = data.getMapping().get(field);
            if (fm == null) {
                throw SearchException.badRequest("字段 [" + field + "] 未映射");
            }
            analyzer = fm.effectiveAnalyzer();
        }
        if (analyzer == null) {
            analyzer = AnalyzerRegistry.STANDARD;
        }
        if (!AnalyzerRegistry.isBuiltIn(analyzer)) {
            throw SearchException.badRequest("未知分析器: " + analyzer);
        }
        List<Token> tokens = AnalyzerRegistry.analyze(analyzer, text, data == null ? null : data.getSynonyms());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Token t : tokens) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("token", t.getTerm());
            m.put("start_offset", t.getStartOffset());
            m.put("end_offset", t.getEndOffset());
            m.put("type", "word");
            m.put("position", t.getPosition());
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("tokens", out);
        return res;
    }

    // ---------------- aliases ----------------

    public Map<String, Object> getAliases(String indexExpr) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String idx : resolveIndices(indexExpr, true)) {
            Map<String, Object> aliasMap = new LinkedHashMap<>();
            for (Map.Entry<String, Set<String>> e : aliases.entrySet()) {
                if (e.getValue().contains(idx)) {
                    aliasMap.put(e.getKey(), new LinkedHashMap<>());
                }
            }
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("aliases", aliasMap);
            out.put(idx, inner);
        }
        return out;
    }

    public Map<String, Object> updateAliases(Map<String, Object> body) {
        if (body == null || !(body.get("actions") instanceof List)) {
            throw SearchException.badRequest("_aliases 需要 actions 数组");
        }
        for (Object actionObj : (List<?>) body.get("actions")) {
            if (!(actionObj instanceof Map)) {
                continue;
            }
            Map<String, Object> action = castMap(actionObj);
            if (action.get("add") instanceof Map) {
                Map<String, Object> add = castMap(action.get("add"));
                String alias = requiredString(add.get("alias"), "alias");
                List<String> targetIndices = aliasTargets(add);
                for (String idx : targetIndices) {
                    requireHolder(idx);
                    addAlias(alias, idx);
                }
            } else if (action.get("remove") instanceof Map) {
                Map<String, Object> rem = castMap(action.get("remove"));
                String alias = requiredString(rem.get("alias"), "alias");
                if (rem.get("index") == null && rem.get("indices") == null) {
                    aliases.remove(alias);
                } else {
                    Set<String> targets = aliases.get(alias);
                    if (targets == null) {
                        throw SearchException.aliasNotFound(alias);
                    }
                    for (String idx : aliasTargets(rem)) {
                        targets.remove(idx);
                    }
                    if (targets.isEmpty()) {
                        aliases.remove(alias);
                    }
                }
            } else {
                throw SearchException.badRequest("不支持的 alias action");
            }
        }
        saveAliases();
        return Map.of("acknowledged", true);
    }

    private List<String> aliasTargets(Map<String, Object> m) {
        List<String> out = new ArrayList<>();
        if (m.get("index") != null) {
            for (String s : String.valueOf(m.get("index")).split(",")) {
                if (!s.trim().isEmpty()) {
                    out.add(s.trim());
                }
            }
        }
        if (m.get("indices") instanceof List) {
            for (Object o : (List<?>) m.get("indices")) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    private void addAlias(String alias, String index) {
        if (indices.containsKey(alias)) {
            throw SearchException.badRequest("别名不能与已有索引同名: " + alias);
        }
        aliases.computeIfAbsent(alias, k -> ConcurrentHashMap.newKeySet()).add(index);
    }

    private static String requiredString(Object raw, String name) {
        if (raw == null || String.valueOf(raw).trim().isEmpty()) {
            throw SearchException.badRequest("缺少 " + name);
        }
        return String.valueOf(raw);
    }

    // ---------------- rollover / write block ----------------

    public boolean aliasPointsOnlyTo(String alias, String index) {
        Set<String> targets = aliases.get(alias);
        return targets != null && targets.size() == 1 && targets.contains(index);
    }

    private void ensureWritable(IndexHolder h) {
        if (IndexLifecycleManager.isWriteBlocked(h.data.getSettings())) {
            throw new SearchException(403, "cluster_block_exception",
                    "index [" + h.name + "] blocked by: [FORBIDDEN/8/index write (api)]");
        }
    }

    /**
     * 将写入别名滚动到新索引：新索引继承源索引 mapping/settings（去掉写阻断），
     * 别名从旧索引切到新索引。conditions 为空表示无条件滚动。
     */
    public synchronized Map<String, Object> rollover(String alias, String newIndexName, boolean dryRun,
                                                      Map<String, Object> conditions) {
        if (alias == null || alias.isEmpty()) {
            throw SearchException.badRequest("rollover alias 不能为空");
        }
        Set<String> targets = aliases.get(alias);
        if (targets == null || targets.isEmpty()) {
            throw SearchException.aliasNotFound(alias);
        }
        if (targets.size() > 1) {
            throw SearchException.badRequest("rollover 别名 [" + alias + "] 指向多个索引，无法确定滚动源");
        }
        String oldIndex = targets.iterator().next();
        IndexHolder src = requireHolder(oldIndex);
        long now = System.currentTimeMillis();
        Map<String, Object> requestConditions = conditions == null ? Map.of() : conditions;
        IndexLifecycleManager.ConditionResult cr =
                IndexLifecycleManager.evaluateRolloverConditions(src, requestConditions, now);
        String targetName = (newIndexName == null || newIndexName.isBlank())
                ? nextRolloverIndexName(alias, oldIndex) : newIndexName.trim();
        validateIndexName(targetName);
        boolean rolled = false;
        if (cr.met && !dryRun) {
            if (indices.containsKey(targetName)) {
                throw SearchException.alreadyExists(targetName);
            }
            Map<String, Object> settingsCopy = new LinkedHashMap<>(src.data.getSettings());
            settingsCopy.remove("index.blocks.write");
            settingsCopy.remove("blocks.write");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("settings", settingsCopy);
            body.put("mappings", src.data.getMapping().toMap());
            createIndex(targetName, body);
            targets.clear();
            targets.add(targetName);
            saveAliases();
            rolled = true;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("acknowledged", rolled);
        out.put("shards_acknowledged", rolled);
        out.put("old_index", oldIndex);
        out.put("new_index", targetName);
        out.put("rolled_over", cr.met);
        out.put("dry_run", dryRun);
        if (!requestConditions.isEmpty()) {
            out.put("conditions", cr.details);
        }
        return out;
    }

    private static String nextRolloverIndexName(String alias, String oldIndex) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.*?)(\\d+)$").matcher(oldIndex);
        String base;
        long num;
        int width;
        if (m.matches()) {
            base = m.group(1);
            String digits = m.group(2);
            width = digits.length();
            try {
                num = Long.parseLong(digits) + 1;
            } catch (NumberFormatException e) {
                throw SearchException.badRequest("rollover 源索引序号过大: " + oldIndex);
            }
        } else {
            base = oldIndex.equals(alias) ? alias + "-" : oldIndex + "-";
            num = 1;
            width = 6;
        }
        String next = String.format("%0" + width + "d", num);
        return base + next;
    }

    // ---------------- cluster / stats / cat ----------------

    public Map<String, Object> info() {
        Map<String, Object> version = new LinkedHashMap<>();
        version.put("number", "1.0.0");
        version.put("build_flavor", "default");
        version.put("engine", "z-search");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", "z-search-node");
        out.put("cluster_name", "z-search");
        out.put("cluster_uuid", "z-search-single-node");
        out.put("version", version);
        out.put("tagline", "自研 Java 全文检索与分析引擎");
        out.put("capabilities", List.of(
                "inverted-index", "bm25", "analysis", "query-dsl", "bool-query", "phrase-query", "fuzzy-query",
                "highlight", "aggregations", "sorting", "pagination", "bulk", "aliases", "mapping",
                "dynamic-mapping", "synonyms", "delete-by-query", "translog-persistence",
                "ilm", "rollover", "snapshots"));
        return out;
    }

    public Map<String, Object> clusterHealth() {
        int n = indices.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_name", "z-search");
        out.put("status", "green");
        out.put("timed_out", false);
        out.put("number_of_nodes", 1);
        out.put("number_of_data_nodes", 1);
        out.put("active_primary_shards", n);
        out.put("active_shards", n);
        out.put("relocating_shards", 0);
        out.put("initializing_shards", 0);
        out.put("unassigned_shards", 0);
        out.put("delayed_unassigned_shards", 0);
        out.put("number_of_pending_tasks", 0);
        out.put("number_of_in_flight_fetch", 0);
        out.put("task_max_waiting_in_queue_millis", 0);
        out.put("active_shards_percent_as_number", 100.0);
        return out;
    }

    public List<Map<String, Object>> catIndices() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String name : indexNames()) {
            IndexHolder h = indices.get(name);
            if (h == null) {
                continue;
            }
            long docs;
            long size;
            int fields;
            long terms;
            h.lock.readLock().lock();
            try {
                docs = h.data.getDocs().size();
                fields = h.data.getMapping().getFields().size();
                terms = 0;
                for (var fi : h.data.getFieldIndexes().values()) {
                    terms += fi.getPostings().size();
                }
                size = dirSize(h.dir);
            } finally {
                h.lock.readLock().unlock();
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("health", "green");
            row.put("status", "open");
            row.put("index", name);
            row.put("pri", "1");
            row.put("rep", "0");
            row.put("docs.count", String.valueOf(docs));
            row.put("docs.deleted", "0");
            row.put("store.size", String.valueOf(size));
            row.put("field.count", String.valueOf(fields));
            row.put("term.count", String.valueOf(terms));
            rows.add(row);
        }
        return rows;
    }

    public Map<String, Object> clusterStats() {
        long docs = 0;
        long size = 0;
        long fields = 0;
        long terms = 0;
        for (IndexHolder h : allHolders()) {
            h.lock.readLock().lock();
            try {
                docs += h.data.getDocs().size();
                fields += h.data.getMapping().getFields().size();
                size += dirSize(h.dir);
                for (var fi : h.data.getFieldIndexes().values()) {
                    terms += fi.getPostings().size();
                }
            } finally {
                h.lock.readLock().unlock();
            }
        }
        Map<String, Object> indicesStats = new LinkedHashMap<>();
        indicesStats.put("count", indices.size());
        indicesStats.put("docs", Map.of("count", docs));
        indicesStats.put("store", Map.of("size_in_bytes", size));
        indicesStats.put("field_count", fields);
        indicesStats.put("term_count", terms);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_name", "z-search");
        out.put("status", "green");
        out.put("uptime_in_millis", System.currentTimeMillis() - startedAt);
        out.put("indices", indicesStats);
        out.put("search_total", searchCount.get());
        out.put("index_total", indexedCount.get());
        return out;
    }

    public Map<String, Object> indexStats(String indexExpr) {
        Map<String, Object> indicesMap = new LinkedHashMap<>();
        for (String idx : resolveIndices(indexExpr, false)) {
            IndexHolder h = requireHolder(idx);
            h.lock.readLock().lock();
            try {
                long terms = 0;
                for (var fi : h.data.getFieldIndexes().values()) {
                    terms += fi.getPostings().size();
                }
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("docs", Map.of("count", h.data.getDocs().size()));
                info.put("store", Map.of("size_in_bytes", dirSize(h.dir)));
                info.put("field_count", h.data.getMapping().getFields().size());
                info.put("term_count", terms);
                indicesMap.put(idx, info);
            } finally {
                h.lock.readLock().unlock();
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("_shards", shards(indicesMap.size()));
        out.put("indices", indicesMap);
        return out;
    }

    public Map<String, Object> refresh(String indexExpr) {
        List<String> names = resolveIndices(indexExpr, true);
        for (String name : names) {
            IndexHolder h = indices.get(name);
            if (h != null) {
                h.lock.writeLock().lock();
                try {
                    forceQuietly(h.translog);
                } finally {
                    h.lock.writeLock().unlock();
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("_shards", shards(names.size()));
        return out;
    }

    // ---------------- persistence helpers ----------------

    private void writeMeta(IndexHolder h) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", h.name);
        meta.put("creation_date", h.creationDateMillis);
        meta.put("mapping", h.data.getMapping().toMap());
        meta.put("settings", h.data.getSettings());
        try {
            atomicWrite(h.dir.resolve("meta.json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(meta));
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "写 meta.json 失败: " + e.getMessage(), e);
        }
    }

    private void writeMetaIfChanged(IndexHolder h) {
        // 动态映射可能已变化；比对文件内容可避免无谓写盘
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", h.name);
        meta.put("creation_date", h.creationDateMillis);
        meta.put("mapping", h.data.getMapping().toMap());
        meta.put("settings", h.data.getSettings());
        try {
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(meta);
            Path file = h.dir.resolve("meta.json");
            if (!Files.isRegularFile(file) || Files.size(file) != bytes.length) {
                atomicWrite(file, bytes);
            } else {
                byte[] old = Files.readAllBytes(file);
                if (!java.util.Arrays.equals(old, bytes)) {
                    atomicWrite(file, bytes);
                }
            }
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "写 meta.json 失败: " + e.getMessage(), e);
        }
    }

    private void appendTranslog(IndexHolder h, Map<String, Object> op, boolean force) {
        try {
            byte[] line = (mapper.writeValueAsString(op) + "\n").getBytes(StandardCharsets.UTF_8);
            ByteBuffer buf = ByteBuffer.wrap(line);
            while (buf.hasRemaining()) {
                h.translog.write(buf);
            }
            if (force) {
                h.translog.force(false);
            }
            h.translogOps++;
            maybeCompact(h);
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "写 translog 失败: " + e.getMessage(), e);
        }
    }

    private void maybeCompact(IndexHolder h) {
        long threshold = Math.max(1000L, h.data.getDocs().size() * 2L + 100L);
        if (h.translogOps <= threshold) {
            return;
        }
        try {
            Path tmp = h.dir.resolve("translog.jsonl.tmp");
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                for (Map.Entry<String, Map<String, Object>> e : h.data.getDocs().entrySet()) {
                    Map<String, Object> op = new LinkedHashMap<>();
                    op.put("op", "index");
                    op.put("id", e.getKey());
                    op.put("source", e.getValue());
                    byte[] bytes = (mapper.writeValueAsString(op) + "\n").getBytes(StandardCharsets.UTF_8);
                    ByteBuffer buf = ByteBuffer.wrap(bytes);
                    while (buf.hasRemaining()) {
                        ch.write(buf);
                    }
                }
                ch.force(false);
            }
            closeQuietly(h.translog);
            atomicMove(tmp, h.dir.resolve("translog.jsonl"));
            h.translog = openTranslog(h.dir.resolve("translog.jsonl"));
            h.translogOps = h.data.getDocs().size();
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "压缩 translog 失败: " + e.getMessage(), e);
        }
    }

    private void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        Files.write(tmp, bytes);
        atomicMove(tmp, target);
    }

    private void atomicMove(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void forceQuietly(FileChannel ch) {
        if (ch != null) {
            try {
                ch.force(false);
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static long dirSize(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0L;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0L;
                }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static Map<String, Object> shards(int total) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", total);
        m.put("successful", total);
        m.put("failed", 0);
        return m;
    }

    private String safeJson(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            return String.valueOf(o);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }

    // ---------------- snapshots ----------------

    private Path snapshotsDir() {
        return dataDir.resolve("_snapshots");
    }

    private static void validateSnapshotName(String name) {
        if (name == null || name.isEmpty()) {
            throw SearchException.badRequest("快照名不能为空");
        }
        if (name.length() > 128 || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw SearchException.badRequest("非法快照名: " + name);
        }
    }

    private List<String> snapshotTargetIndices(String expr) {
        if (expr == null || expr.isBlank() || "*".equals(expr.trim())) {
            List<String> all = new ArrayList<>(indices.keySet());
            Collections.sort(all);
            return all;
        }
        List<String> out = new ArrayList<>();
        for (String part : expr.split(",")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if ("*".equals(p)) {
                List<String> all = new ArrayList<>(indices.keySet());
                Collections.sort(all);
                for (String n : all) if (!out.contains(n)) out.add(n);
                continue;
            }
            for (String idx : resolveIndices(p, false)) {
                if (!out.contains(idx)) out.add(idx);
            }
        }
        return out;
    }

    /** 创建本地快照：复制所选索引的 meta.json 与 translog.jsonl（含刷盘）。 */
    public synchronized Map<String, Object> snapshot(String name, String indicesExpr) {
        validateSnapshotName(name);
        List<String> targets = snapshotTargetIndices(indicesExpr);
        if (targets.isEmpty()) {
            throw SearchException.badRequest("没有可快照的索引");
        }
        Path root = snapshotsDir();
        Path finalDir = root.resolve(name);
        if (Files.exists(finalDir)) {
            throw new SearchException(400, "snapshot_already_exists_exception", "快照 [" + name + "] 已存在");
        }
        Path tmp = root.resolve(".tmp-" + UUID.randomUUID());
        try {
            Files.createDirectories(tmp.resolve("indices"));
            for (String idx : targets) {
                IndexHolder h = indices.get(idx);
                if (h == null) {
                    throw SearchException.indexNotFound(idx);
                }
                h.lock.readLock().lock();
                try {
                    forceQuietly(h.translog);
                    Path src = h.dir;
                    Path dst = tmp.resolve("indices").resolve(idx);
                    Files.createDirectories(dst);
                    Files.copy(src.resolve("meta.json"), dst.resolve("meta.json"),
                            StandardCopyOption.REPLACE_EXISTING);
                    if (Files.isRegularFile(src.resolve("translog.jsonl"))) {
                        Files.copy(src.resolve("translog.jsonl"), dst.resolve("translog.jsonl"),
                                StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        Files.createFile(dst.resolve("translog.jsonl"));
                    }
                } finally {
                    h.lock.readLock().unlock();
                }
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("snapshot", name);
            meta.put("indices", targets);
            meta.put("created_millis", System.currentTimeMillis());
            meta.put("state", "SUCCESS");
            Files.write(tmp.resolve("snapshot.json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(meta));
            try {
                Files.move(tmp, finalDir, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, finalDir);
            }
        } catch (IOException e) {
            deleteRecursively(tmp);
            throw new SearchException(500, "io_exception", "创建快照失败: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteRecursively(tmp);
            throw e;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", name);
        out.put("indices", targets);
        out.put("accepted", true);
        return out;
    }

    public synchronized Map<String, Object> listSnapshots() {
        List<Map<String, Object>> list = new ArrayList<>();
        Path root = snapshotsDir();
        if (Files.isDirectory(root)) {
            try (Stream<Path> stream = Files.list(root)) {
                List<Path> dirs = new ArrayList<>();
                stream.filter(Files::isDirectory)
                        .filter(p -> !p.getFileName().toString().startsWith("."))
                        .forEach(dirs::add);
                dirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
                for (Path dir : dirs) {
                    Map<String, Object> meta = readSnapshotMeta(dir);
                    if (meta != null) list.add(meta);
                }
            } catch (IOException e) {
                throw new SearchException(500, "io_exception", "列出快照失败: " + e.getMessage(), e);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshots", list);
        return out;
    }

    public synchronized Map<String, Object> getSnapshot(String name) {
        validateSnapshotName(name);
        Path dir = snapshotsDir().resolve(name);
        Map<String, Object> meta = readSnapshotMeta(dir);
        if (meta == null) {
            throw new SearchException(404, "snapshot_missing_exception", "快照 [" + name + "] 不存在");
        }
        return meta;
    }

    public synchronized Map<String, Object> restoreSnapshot(String name, String indicesExpr,
                                                             boolean overwrite) {
        validateSnapshotName(name);
        Path snapDir = snapshotsDir().resolve(name);
        Map<String, Object> meta = readSnapshotMeta(snapDir);
        if (meta == null) {
            throw new SearchException(404, "snapshot_missing_exception", "快照 [" + name + "] 不存在");
        }
        List<String> available = new ArrayList<>();
        if (meta.get("indices") instanceof List) {
            for (Object o : (List<?>) meta.get("indices")) available.add(String.valueOf(o));
        }
        List<String> targets;
        if (indicesExpr == null || indicesExpr.isBlank()) {
            targets = available;
        } else {
            targets = new ArrayList<>();
            for (String p : indicesExpr.split(",")) {
                String idx = p.trim();
                if (idx.isEmpty()) continue;
                if (!available.contains(idx)) {
                    throw SearchException.indexNotFound(idx);
                }
                targets.add(idx);
            }
        }
        if (targets.isEmpty()) {
            throw SearchException.badRequest("没有可恢复的索引");
        }
        List<String> restored = new ArrayList<>();
        try {
            for (String idx : targets) {
                Path srcDir = snapDir.resolve("indices").resolve(idx);
                if (!Files.isRegularFile(srcDir.resolve("meta.json"))) {
                    throw new SearchException(500, "snapshot_corrupt_exception",
                            "快照 [" + name + "] 缺少索引 [" + idx + "] 数据");
                }
                IndexHolder old = indices.get(idx);
                if (old != null && !overwrite) {
                    throw new SearchException(409, "resource_already_exists_exception",
                            "索引 [" + idx + "] 已存在，恢复时需 overwrite=true");
                }
                if (old != null) {
                    indices.remove(idx);
                    old.lock.writeLock().lock();
                    try {
                        closeQuietly(old.translog);
                        deleteRecursively(old.dir);
                    } finally {
                        old.lock.writeLock().unlock();
                    }
                }
                Path dest = dataDir.resolve(idx);
                Files.createDirectories(dest);
                Files.copy(srcDir.resolve("meta.json"), dest.resolve("meta.json"),
                        StandardCopyOption.REPLACE_EXISTING);
                if (Files.isRegularFile(srcDir.resolve("translog.jsonl"))) {
                    Files.copy(srcDir.resolve("translog.jsonl"), dest.resolve("translog.jsonl"),
                            StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.createFile(dest.resolve("translog.jsonl"));
                }
                indices.put(idx, loadIndexDir(idx, dest));
                restored.add(idx);
            }
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "恢复快照失败: " + e.getMessage(), e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", name);
        out.put("indices", restored);
        out.put("accepted", true);
        return out;
    }

    public synchronized Map<String, Object> deleteSnapshot(String name) {
        validateSnapshotName(name);
        Path dir = snapshotsDir().resolve(name);
        if (!Files.isDirectory(dir)) {
            throw new SearchException(404, "snapshot_missing_exception", "快照 [" + name + "] 不存在");
        }
        deleteRecursively(dir);
        return Map.of("acknowledged", true);
    }

    private Map<String, Object> readSnapshotMeta(Path dir) {
        Path metaFile = dir.resolve("snapshot.json");
        if (!Files.isRegularFile(metaFile)) {
            return null;
        }
        try {
            return mapper.readValue(metaFile.toFile(), MAP_TYPE);
        } catch (IOException e) {
            return null;
        }
    }

    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (IndexHolder h : indices.values()) {
            h.lock.writeLock().lock();
            try {
                forceQuietly(h.translog);
                closeQuietly(h.translog);
            } finally {
                h.lock.writeLock().unlock();
            }
        }
        saveAliases();
    }
}
