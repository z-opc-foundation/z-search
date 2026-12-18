package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchEngine;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class SearchAutoConfigurationToggleTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SearchAutoConfiguration.class));

    @Test
    void autoConfiguredByDefault() {
        runner.withPropertyValues("z-search.data-dir=" + System.getProperty("java.io.tmpdir") + "/z-search-toggle-on")
                .run(ctx -> assertNotNull(ctx.getBean(SearchEngine.class)));
    }

    @Test
    void canBeDisabled() {
        runner.withPropertyValues("z-search.enabled=false")
                .run(ctx -> assertNull(ctx.getBeanProvider(SearchEngine.class).getIfAvailable()));
    }
}
