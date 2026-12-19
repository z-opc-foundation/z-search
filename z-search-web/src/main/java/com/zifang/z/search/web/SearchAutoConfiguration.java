package com.zifang.z.search.web;

import com.zifang.z.search.core.SearchEngine;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.method.HandlerTypePredicate;
import org.springframework.web.servlet.config.annotation.PathMatchConfigurer;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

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
    public WebMvcConfigurer zSearchWebMvcConfigurer(SearchProperties props) {
        return new WebMvcConfigurer() {
            @Override
            public void configurePathMatch(PathMatchConfigurer configurer) {
                String base = normalizeBasePath(props.getBasePath());
                if (!base.isEmpty()) {
                    configurer.addPathPrefix(base, HandlerTypePredicate
                            .forAssignableType(SearchRestController.class)
                            .or(HandlerTypePredicate.forAssignableType(ConsoleController.class)));
                }
            }

            @Override
            public void addResourceHandlers(ResourceHandlerRegistry registry) {
                String base = normalizeBasePath(props.getBasePath());
                if (!base.isEmpty() && props.isConsoleEnabled()) {
                    registry.addResourceHandler(base + "/console/**")
                            .addResourceLocations("classpath:/META-INF/resources/console/");
                }
            }
        };
    }

    private static String normalizeBasePath(String basePath) {
        if (basePath == null) {
            return "";
        }
        String p = basePath.trim();
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        if (!p.isEmpty() && !p.startsWith("/")) {
            p = "/" + p;
        }
        return p;
    }

    @Bean
    public IlmScheduler zSearchIlmScheduler(SearchEngine engine, SearchProperties props) {
        return new IlmScheduler(engine, props.isIlmEnabled(), props.getIlmIntervalMs());
    }

    @Bean
    public ReplicationClient zSearchReplicationClient(SearchEngine engine, SearchProperties props) {
        return new ReplicationClient(engine.mapper(), props);
    }

    @Bean
    public FilterRegistrationBean<ReplicationFilter> zSearchReplicationFilter(ReplicationClient client,
                                                                              SearchEngine engine) {
        FilterRegistrationBean<ReplicationFilter> reg =
                new FilterRegistrationBean<>(new ReplicationFilter(client, engine.mapper()));
        reg.addUrlPatterns("/*");
        reg.setOrder(0);
        return reg;
    }

    @Bean
    public FilterRegistrationBean<ApiKeyFilter> zSearchApiKeyFilter(SearchProperties props) {
        FilterRegistrationBean<ApiKeyFilter> reg = new FilterRegistrationBean<>(new ApiKeyFilter(props.getApiKey()));
        reg.addUrlPatterns("/*");
        reg.setOrder(-100);
        return reg;
    }
}
