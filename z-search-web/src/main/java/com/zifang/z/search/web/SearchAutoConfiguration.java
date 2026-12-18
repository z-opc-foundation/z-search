package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchEngine;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.nio.file.Path;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SearchProperties.class)
@ConditionalOnProperty(prefix = "z-search", name = "enabled", havingValue = "true", matchIfMissing = true)
@Import({SearchRestController.class, ConsoleController.class, SearchExceptionHandler.class})
public class SearchAutoConfiguration {

    @Bean(destroyMethod = "close")
    public SearchEngine searchEngine(SearchProperties props) {
        Path dir = Path.of(props.getDataDir()).toAbsolutePath().normalize();
        return new SearchEngine(dir);
    }

    @Bean
    public FilterRegistrationBean<ApiKeyFilter> zSearchApiKeyFilter(SearchProperties props) {
        FilterRegistrationBean<ApiKeyFilter> reg = new FilterRegistrationBean<>(new ApiKeyFilter(props.getApiKey()));
        reg.addUrlPatterns("/*");
        reg.setOrder(-100);
        return reg;
    }
}
