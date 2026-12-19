package com.zifang.z.search.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 索引生命周期管理（ILM）：策略 CRUD、按 min_age 推进 hot/warm/cold/delete 阶段、
 * 按 max_docs/max_age 触发 rollover、readonly 写阻断与 delete 清理。
 *
 * <p>策略与阶段进度保存在 {@code dataDir/ilm_policies.json}；索引创建时间保存在各自 meta.json 的
 * {@code creation_date} 字段。阶段 age 从索引创建时间起算。
 */
public class IndexLifecycleManager {

    private static final Pattern DURATION = Pattern.compile("^([0-9]+)(ms|s|m|h|d)$");
    private static final List<String> PHASE_ORDER = List.of("hot", "warm", "cold", "delete");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final SearchEngine engine;
    private final ObjectMapper mapper;
    private final Path policiesFile;
    private final Map<String, Map<String, Object>> policies = new ConcurrentHashMap<>();
    private final AtomicLong executions = new AtomicLong();

    public IndexLifecycleManager(SearchEngine engine) {
        this.engine = engine;
        this.mapper = engine.mapper();
        this.policiesFile = engine.getDataDir().resolve("ilm_policies.json");
        loadPolicies();
    }

    private void loadPolicies() {
        if (!Files.isRegularFile(policiesFile)) {
            return;
        }
        try {
            Map<String, Object> raw = mapper.readValue(policiesFile.toFile(), MAP_TYPE);
            for (Map.Entry<String, Object> e : raw.entrySet()) {
                if (e.getValue() instanceof Map) {
                    Map<String, Object> entry = castMap(e.getValue());
                    if (entry.get("policy") instanceof Map) {
                        policies.put(e.getKey(), new LinkedHashMap<>(entry));
                    }
                }
            }
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "读取 ilm_policies.json 失败: " + e.getMessage(), e);
        }
    }

    private synchronized void savePolicies() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(policies.keySet());
        Collections.sort(names);
        for (String n : names) {
            out.put(n, policies.get(n));
        }
        try {
            Path tmp = policiesFile.resolveSibling("ilm_policies.json.tmp");
            Files.write(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(out));
            try {
                Files.move(tmp, policiesFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(tmp, policiesFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new SearchException(500, "io_exception", "写 ilm_policies.json 失败: " + e.getMessage(), e);
        }
    }

    // ---------------- policy CRUD ----------------

    public synchronized Map<String, Object> putPolicy(String name, Map<String, Object> body) {
        validatePolicyName(name);
        if (body == null) {
            throw SearchException.badRequest("策略请求体不能为空");
        }
        Object raw = body.get("policy") != null ? body.get("policy") : body;
        if (!(raw instanceof Map)) {
            throw SearchException.badRequest("policy 必须是对象");
        }
        Map<String, Object> normalized = validatePolicy(castMap(raw));
        long now = System.currentTimeMillis();
        Map<String, Object> existing = policies.get(name);
        long version = existing != null && existing.get("version") instanceof Number
                ? ((Number) existing.get("version")).longValue() + 1 : 1;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("version", version);
        entry.put("modified_date", now);
        entry.put("policy", normalized);
        policies.put(name, entry);
        savePolicies();
        return Map.of("acknowledged", true);
    }

    public Map<String, Object> getPolicy(String name) {
        Map<String, Object> entry = policies.get(name);
        if (entry == null) {
            throw policyNotFound(name);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(name, entry);
        return out;
    }

    public Map<String, Object> listPolicies() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(policies.keySet());
        Collections.sort(names);
        for (String n : names) {
            out.put(n, policies.get(n));
        }
        return out;
    }

    public synchronized Map<String, Object> deletePolicy(String name) {
        validatePolicyName(name);
        if (policies.remove(name) == null) {
            throw policyNotFound(name);
        }
        savePolicies();
        return Map.of("acknowledged", true);
    }

    private static void validatePolicyName(String name) {
        if (name == null || name.isEmpty() || name.length() > 128
                || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw SearchException.badRequest("非法策略名: " + name);
        }
    }

    private static SearchException policyNotFound(String name) {
        return new SearchException(404, "resource_not_found_exception", "policy [" + name + "] not found");
    }

    private Map<String, Object> validatePolicy(Map<String, Object> policy) {
        Object phasesRaw = policy.get("phases");
        if (!(phasesRaw instanceof Map) || castMap(phasesRaw).isEmpty()) {
            throw SearchException.badRequest("策略必须包含非空 phases");
        }
        Map<String, Object> phases = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : castMap(phasesRaw).entrySet()) {
            String phaseName = e.getKey();
            if (!PHASE_ORDER.contains(phaseName)) {
                throw SearchException.badRequest("不支持的阶段: " + phaseName + "（支持 hot/warm/cold/delete）");
            }
            if (!(e.getValue() instanceof Map)) {
                throw SearchException.badRequest("阶段 " + phaseName + " 必须是对象");
            }
            Map<String, Object> phase = castMap(e.getValue());
            Map<String, Object> normalizedPhase = new LinkedHashMap<>();
            if (phase.get("min_age") != null) {
                long ms = parseDurationMs(phase.get("min_age"));
                normalizedPhase.put("min_age", phase.get("min_age"));
                normalizedPhase.put("min_age_millis", ms);
            }
            Object actionsRaw = phase.get("actions");
            if (!(actionsRaw instanceof Map)) {
                throw SearchException.badRequest("阶段 " + phaseName + " 缺少 actions 对象");
            }
            Map<String, Object> actions = castMap(actionsRaw);
            if (actions.isEmpty()) {
                throw SearchException.badRequest("阶段 " + phaseName + " 的 actions 不能为空");
            }
            Map<String, Object> normalizedActions = new LinkedHashMap<>();
            for (Map.Entry<String, Object> ae : actions.entrySet()) {
                String actionName = ae.getKey();
                if ("rollover".equals(actionName)) {
                    if (!"hot".equals(phaseName)) {
                        throw SearchException.badRequest("rollover 动作只能出现在 hot 阶段");
                    }
                    if (!(ae.getValue() instanceof Map)) {
                        throw SearchException.badRequest("rollover 动作必须是对象");
                    }
                    Map<String, Object> cfg = castMap(ae.getValue());
                    Map<String, Object> normCfg = new LinkedHashMap<>();
                    boolean hasCondition = false;
                    for (Map.Entry<String, Object> ce : cfg.entrySet()) {
                        if ("max_docs".equals(ce.getKey())) {
                            long v = parsePositiveLong(ce.getValue(), "rollover.max_docs");
                            normCfg.put("max_docs", v);
                            hasCondition = true;
                        } else if ("max_age".equals(ce.getKey())) {
                            long ms = parseDurationMs(ce.getValue());
                            if (ms <= 0) {
                                throw SearchException.badRequest("rollover.max_age 必须大于 0");
                            }
                            normCfg.put("max_age", ce.getValue());
                            normCfg.put("max_age_millis", ms);
                            hasCondition = true;
                        } else {
                            throw SearchException.badRequest("不支持的 rollover 条件: " + ce.getKey()
                                    + "（支持 max_docs/max_age）");
                        }
                    }
                    if (!hasCondition) {
                        throw SearchException.badRequest("rollover 至少需要一个条件（max_docs 或 max_age）");
                    }
                    normalizedActions.put("rollover", normCfg);
                } else if ("readonly".equals(actionName)) {
                    if (!"warm".equals(phaseName) && !"cold".equals(phaseName)) {
                        throw SearchException.badRequest("readonly 动作只能出现在 warm/cold 阶段");
                    }
                    normalizedActions.put("readonly", ae.getValue() instanceof Map
                            ? new LinkedHashMap<>(castMap(ae.getValue())) : new LinkedHashMap<>());
                } else if ("delete".equals(actionName)) {
                    if (!"delete".equals(phaseName)) {
                        throw SearchException.badRequest("delete 动作只能出现在 delete 阶段");
                    }
                    normalizedActions.put("delete", ae.getValue() instanceof Map
                            ? new LinkedHashMap<>(castMap(ae.getValue())) : new LinkedHashMap<>());
                } else {
                    throw SearchException.badRequest("不支持的动作: " + actionName
                            + "（支持 rollover/readonly/delete）");
                }
            }
            normalizedPhase.put("actions", normalizedActions);
            phases.put(phaseName, normalizedPhase);
        }
        Map<String, Object> deletePhase = phases.get("delete") instanceof Map
                ? castMap(phases.get("delete")) : null;
        if (deletePhase != null) {
            Map<String, Object> da = deletePhase.get("actions") instanceof Map
                    ? castMap(deletePhase.get("actions")) : Map.of();
            if (!da.containsKey("delete")) {
                throw SearchException.badRequest("delete 阶段必须包含 delete 动作");
            }
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("phases", phases);
        return normalized;
    }

    // ---------------- execution ----------------

    public Map<String, Object> run() {
        return runAt(System.currentTimeMillis());
    }

    public Map<String, Object> runAt(long nowMillis) {
        List<Map<String, Object>> executed = new ArrayList<>();
        List<Map<String, Object>> errors = new ArrayList<>();
        for (SearchEngine.IndexHolder h : engine.allHolders()) {
            Map<String, Object> settings = h.data.getSettings();
            String policyName = settingString(settings, "lifecycle.name");
            if (policyName == null) {
                continue;
            }
            Map<String, Object> entry = policies.get(policyName);
            if (entry == null || !(entry.get("policy") instanceof Map)) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("index", h.name);
                err.put("policy", policyName);
                err.put("reason", "policy not found");
                errors.add(err);
                continue;
            }
            Map<String, Object> phases = phasesOf(castMap(entry.get("policy")));
            long age = Math.max(0L, nowMillis - h.creationDateMillis);
            String phase = resolvePhase(phases, age);
            Map<String, Object> actions = phase == null ? Map.of() : actionsOf(phases, phase);
            try {
                if ("hot".equals(phase) && actions.get("rollover") instanceof Map) {
                    Map<String, Object> rolloverCfg = castMap(actions.get("rollover"));
                    String alias = settingString(settings, "lifecycle.rollover_alias");
                    if (alias == null || !engine.aliasPointsOnlyTo(alias, h.name)) {
                        continue;
                    }
                    ConditionResult cr = evaluateRolloverConditions(h, rolloverCfg, nowMillis);
                    if (!cr.met) {
                        continue;
                    }
                    Map<String, Object> res = engine.rollover(alias, null, false, rolloverCfg);
                    Map<String, Object> rec = new LinkedHashMap<>();
                    rec.put("index", h.name);
                    rec.put("policy", policyName);
                    rec.put("phase", phase);
                    rec.put("action", "rollover");
                    rec.put("old_index", res.get("old_index"));
                    rec.put("new_index", res.get("new_index"));
                    recorded(rec, executed);
                } else if ("delete".equals(phase) && actions.containsKey("delete")) {
                    if (engine.deleteIndex(h.name)) {
                        Map<String, Object> rec = new LinkedHashMap<>();
                        rec.put("index", h.name);
                        rec.put("policy", policyName);
                        rec.put("phase", phase);
                        rec.put("action", "delete");
                        recorded(rec, executed);
                    }
                } else if (("warm".equals(phase) || "cold".equals(phase))
                        && actions.containsKey("readonly")) {
                    if (!isWriteBlocked(settings)) {
                        engine.updateSettings(h.name, Map.of("index.blocks.write", true));
                        Map<String, Object> rec = new LinkedHashMap<>();
                        rec.put("index", h.name);
                        rec.put("policy", policyName);
                        rec.put("phase", phase);
                        rec.put("action", "readonly");
                        recorded(rec, executed);
                    }
                }
            } catch (SearchException e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("index", h.name);
                err.put("policy", policyName);
                err.put("phase", phase);
                err.put("reason", e.getMessage());
                errors.add(err);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("executed", executed);
        out.put("errors", errors);
        out.put("executed_count", executed.size());
        out.put("errors_count", errors.size());
        return out;
    }

    private void recorded(Map<String, Object> rec, List<Map<String, Object>> executed) {
        executions.incrementAndGet();
        executed.add(rec);
    }

    public long executionCount() {
        return executions.get();
    }

    public Map<String, Object> explain(String indexExpr) {
        long now = System.currentTimeMillis();
        Map<String, Object> indicesOut = new LinkedHashMap<>();
        for (String idx : engine.resolveIndices(indexExpr, false)) {
            SearchEngine.IndexHolder h = engine.requireHolder(idx);
            Map<String, Object> settings = h.data.getSettings();
            String policyName = settingString(settings, "lifecycle.name");
            long age = Math.max(0L, now - h.creationDateMillis);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("index", idx);
            info.put("lifecycle_date", h.creationDateMillis);
            info.put("age_in_millis", age);
            if (policyName == null) {
                info.put("managed", false);
                indicesOut.put(idx, info);
                continue;
            }
            info.put("policy", policyName);
            Map<String, Object> entry = policies.get(policyName);
            if (entry == null || !(entry.get("policy") instanceof Map)) {
                info.put("managed", false);
                info.put("failed", true);
                info.put("step_info", Map.of("type", "policy_not_found",
                        "reason", "policy [" + policyName + "] not found"));
                indicesOut.put(idx, info);
                continue;
            }
            info.put("managed", true);
            info.put("failed", false);
            Map<String, Object> phases = phasesOf(castMap(entry.get("policy")));
            String phase = resolvePhase(phases, age);
            info.put("phase", phase == null ? "hot" : phase);
            Map<String, Object> actions = phase == null ? Map.of() : actionsOf(phases, phase);
            if ("hot".equals(phase) && actions.get("rollover") instanceof Map) {
                String alias = settingString(settings, "lifecycle.rollover_alias");
                info.put("action", "rollover");
                info.put("rollover_alias", alias);
                if (alias != null && engine.aliasPointsOnlyTo(alias, h.name)) {
                    ConditionResult cr = evaluateRolloverConditions(h, castMap(actions.get("rollover")), now);
                    info.put("step", cr.met ? "rollover" : "check-rollover-ready");
                    info.put("condition_status", cr.details);
                } else {
                    info.put("step", "complete");
                }
            } else if ("delete".equals(phase) && actions.containsKey("delete")) {
                info.put("action", "delete");
                info.put("step", "delete");
            } else if (("warm".equals(phase) || "cold".equals(phase))
                    && actions.containsKey("readonly")) {
                info.put("action", "readonly");
                info.put("step", isWriteBlocked(settings) ? "complete" : "readonly");
            } else {
                info.put("action", "none");
                info.put("step", "complete");
            }
            indicesOut.put(idx, info);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("indices", indicesOut);
        out.put("operation_mode", "normal");
        return out;
    }

    // ---------------- helpers ----------------

    private static Map<String, Object> phasesOf(Map<String, Object> policy) {
        return policy.get("phases") instanceof Map ? castMap(policy.get("phases")) : Map.of();
    }

    private static Map<String, Object> actionsOf(Map<String, Object> phases, String phase) {
        Object p = phases.get(phase);
        if (!(p instanceof Map)) {
            return Map.of();
        }
        Object a = castMap(p).get("actions");
        return a instanceof Map ? castMap(a) : Map.of();
    }

    private static String resolvePhase(Map<String, Object> phases, long ageMillis) {
        String current = null;
        for (String p : PHASE_ORDER) {
            Object raw = phases.get(p);
            if (!(raw instanceof Map)) {
                continue;
            }
            long minAge = phaseMinAgeMillis(castMap(raw));
            if (ageMillis >= minAge) {
                current = p;
            }
        }
        return current;
    }

    private static long phaseMinAgeMillis(Map<String, Object> phase) {
        if (phase.get("min_age_millis") instanceof Number) {
            return ((Number) phase.get("min_age_millis")).longValue();
        }
        if (phase.get("min_age") != null) {
            return parseDurationMs(phase.get("min_age"));
        }
        return 0L;
    }

    private static String settingString(Map<String, Object> settings, String suffix) {
        Object v = settings.get("index." + suffix);
        if (v == null) {
            v = settings.get("index");
            if (v instanceof Map) {
                v = castMap(v).get(suffix);
            }
        }
        if (v == null) {
            v = settings.get(suffix);
        }
        return v == null ? null : String.valueOf(v);
    }

    static boolean isWriteBlocked(Map<String, Object> settings) {
        for (String key : List.of("index.blocks.write", "blocks.write")) {
            Object v = settings.get(key);
            if (Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v))) {
                return true;
            }
        }
        return false;
    }

    public static long parseDurationMs(Object raw) {
        if (raw == null) {
            throw SearchException.badRequest("时间值不能为空");
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        Matcher m = DURATION.matcher(s);
        if (!m.matches()) {
            throw SearchException.badRequest("非法时间表达: " + raw + "（示例: 500ms / 30s / 5m / 1h / 7d）");
        }
        long value;
        try {
            value = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            throw SearchException.badRequest("非法时间表达: " + raw);
        }
        switch (m.group(2)) {
            case "ms":
                return value;
            case "s":
                return value * 1000L;
            case "m":
                return value * 60_000L;
            case "h":
                return value * 3_600_000L;
            case "d":
                return value * 86_400_000L;
            default:
                throw SearchException.badRequest("非法时间单位: " + raw);
        }
    }

    private static long parsePositiveLong(Object raw, String field) {
        long v;
        if (raw instanceof Number) {
            v = ((Number) raw).longValue();
        } else {
            try {
                v = Long.parseLong(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw SearchException.badRequest(field + " 必须是正整数");
            }
        }
        if (v <= 0) {
            throw SearchException.badRequest(field + " 必须大于 0");
        }
        return v;
    }

    static final class ConditionResult {
        final boolean met;
        final Map<String, Object> details;

        ConditionResult(boolean met, Map<String, Object> details) {
            this.met = met;
            this.details = details;
        }
    }

    /** 评估 rollover 条件：所有给出的条件都满足才算 met；未知条件报 400。 */
    static ConditionResult evaluateRolloverConditions(SearchEngine.IndexHolder h,
                                                       Map<String, Object> conditions, long nowMillis) {
        Map<String, Object> details = new LinkedHashMap<>();
        if (conditions == null || conditions.isEmpty()) {
            return new ConditionResult(true, details);
        }
        conditions = supportedRolloverConditions(conditions);
        boolean met = true;
        long docs;
        h.lock.readLock().lock();
        try {
            docs = h.data.getDocs().size();
        } finally {
            h.lock.readLock().unlock();
        }
        for (Map.Entry<String, Object> e : conditions.entrySet()) {
            String key = e.getKey();
            if ("max_docs".equals(key)) {
                long max = parsePositiveLong(e.getValue(), "max_docs");
                boolean ok = docs >= max;
                details.put("[max_docs: " + max + "]", ok);
                met &= ok;
            } else if ("max_age".equals(key)) {
                long ms = parseDurationMs(e.getValue());
                long age = Math.max(0L, nowMillis - h.creationDateMillis);
                boolean ok = age >= ms;
                details.put("[max_age: " + e.getValue() + "]", ok);
                met &= ok;
            } else {
                throw SearchException.badRequest("不支持的 rollover 条件: " + key + "（支持 max_docs/max_age）");
            }
        }
        return new ConditionResult(met, details);
    }

    private static Map<String, Object> supportedRolloverConditions(Map<String, Object> conditions) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : conditions.entrySet()) {
            if ("max_docs".equals(e.getKey()) || "max_age".equals(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            } else if (!"max_age_millis".equals(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) {
        return (Map<String, Object>) o;
    }
}
