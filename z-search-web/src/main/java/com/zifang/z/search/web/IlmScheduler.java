package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 周期性推进 ILM 策略的后台调度器（守护线程）。 */
public class IlmScheduler implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(IlmScheduler.class);

    private final ScheduledExecutorService executor;

    public IlmScheduler(SearchEngine engine, boolean enabled, long intervalMs) {
        if (!enabled || intervalMs <= 0) {
            this.executor = null;
            return;
        }
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "z-search-ilm");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(() -> {
            try {
                engine.ilm().run();
            } catch (RuntimeException e) {
                log.warn("z-search ILM 调度执行失败: {}", e.getMessage());
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
