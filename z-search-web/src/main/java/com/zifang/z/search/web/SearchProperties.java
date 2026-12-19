package com.zifang.z.search.web;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

@ConfigurationProperties(prefix = "z-search")
public class SearchProperties {
    private String dataDir = System.getProperty("user.home") + "/.z-search/data";
    private String apiKey = "";
    private boolean consoleEnabled = true;
    private boolean enabled = true;
    /** 嵌入宿主时的统一路径前缀（如 /api/search）；独立运行留空。 */
    private String basePath = "";
    /** 是否启用 ILM 后台调度（周期推进策略阶段）。 */
    private boolean ilmEnabled = true;
    /** ILM 后台调度间隔（毫秒，<=0 表示不调度）。 */
    private long ilmIntervalMs = 60000L;
    /** 副本节点基地址列表（如 http://node2:8891）；非空时所有写请求同步推送到这些节点。 */
    private List<String> replicaPeers = new ArrayList<>();
    /** 副本推送失败时是否让写请求失败（503）；false 为尽力而为。 */
    private boolean replicationRequired = false;
    /** 副本推送/探活超时（毫秒）。 */
    private long replicationTimeoutMs = 5000L;

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public boolean isConsoleEnabled() {
        return consoleEnabled;
    }

    public void setConsoleEnabled(boolean consoleEnabled) {
        this.consoleEnabled = consoleEnabled;
    }

    public String getBasePath() {
        return basePath;
    }

    public void setBasePath(String basePath) {
        this.basePath = basePath;
    }

    public boolean isIlmEnabled() {
        return ilmEnabled;
    }

    public void setIlmEnabled(boolean ilmEnabled) {
        this.ilmEnabled = ilmEnabled;
    }

    public long getIlmIntervalMs() {
        return ilmIntervalMs;
    }

    public void setIlmIntervalMs(long ilmIntervalMs) {
        this.ilmIntervalMs = ilmIntervalMs;
    }

    public List<String> getReplicaPeers() {
        return replicaPeers;
    }

    public void setReplicaPeers(List<String> replicaPeers) {
        this.replicaPeers = replicaPeers;
    }

    public boolean isReplicationRequired() {
        return replicationRequired;
    }

    public void setReplicationRequired(boolean replicationRequired) {
        this.replicationRequired = replicationRequired;
    }

    public long getReplicationTimeoutMs() {
        return replicationTimeoutMs;
    }

    public void setReplicationTimeoutMs(long replicationTimeoutMs) {
        this.replicationTimeoutMs = replicationTimeoutMs;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
