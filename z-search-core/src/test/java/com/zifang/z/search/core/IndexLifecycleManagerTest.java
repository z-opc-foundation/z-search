package com.zifang.z.search.core;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndexLifecycleManagerTest {

    @Test
    void 策略与索引创建时间在重启后保留() throws Exception {
        Path dir = Files.createTempDirectory("z-search-ilm-core");
        long created;
        try (CloseableEngine engine = new CloseableEngine(dir)) {
            Map<String, Object> policy = new LinkedHashMap<>();
            Map<String, Object> phases = new LinkedHashMap<>();
            Map<String, Object> deletePhase = new LinkedHashMap<>();
            deletePhase.put("min_age", "7d");
            deletePhase.put("actions", Map.of("delete", Map.of()));
            phases.put("delete", deletePhase);
            policy.put("policy", Map.of("phases", phases));
            engine.ilm().putPolicy("persist_policy", policy);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("settings", Map.of("index.lifecycle.name", "persist_policy"));
            engine.createIndex("persist_idx", body);
            engine.indexDoc("persist_idx", "1", Map.of("msg", "hello"));
            created = engine.requireHolder("persist_idx").creationDateMillis;
        }

        try (CloseableEngine engine = new CloseableEngine(dir)) {
            assertTrue(engine.ilm().getPolicy("persist_policy").containsKey("persist_policy"));
            assertEquals(created, engine.requireHolder("persist_idx").creationDateMillis);
            assertEquals(1, engine.requireHolder("persist_idx").data.getDocs().size());
            Map<String, Object> explain = engine.ilm().explain("persist_idx");
            @SuppressWarnings("unchecked")
            Map<String, Object> idxInfo = (Map<String, Object>) ((Map<String, Object>) explain.get("indices"))
                    .get("persist_idx");
            assertEquals(Boolean.TRUE, idxInfo.get("managed"));
            assertEquals("persist_policy", idxInfo.get("policy"));
            assertEquals("hot", idxInfo.get("phase"));
        }
    }

    /** SearchEngine.close 不抛受检异常；try-with-resources 包装仅用于确保关闭。 */
    private static final class CloseableEngine extends SearchEngine implements AutoCloseable {
        CloseableEngine(Path dataDir) {
            super(dataDir);
        }

        @Override
        public void close() {
            super.close();
        }
    }
}
