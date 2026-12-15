package com.digitallibrary.config;

import com.digitallibrary.service.impl.BookServiceImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.Cache;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;

import java.time.Duration;

/**
 * Cache setup.
 *
 * <ul>
 *   <li>Per-cache TTLs when Redis is the cache provider ({@code spring.cache.type=redis}).</li>
 *   <li>A {@link CacheErrorHandler} that logs and swallows cache failures: if Redis is
 *       down, cached methods simply run against PostgreSQL instead of failing the request.
 *       The cache is an optimisation, never a dependency.</li>
 * </ul>
 */
@Configuration
public class CacheConfig implements CachingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(CacheConfig.class);

    @Value("${app.cache.books-ttl:300}")
    private long booksTtlSeconds;

    @Value("${app.cache.plans-ttl:600}")
    private long plansTtlSeconds;

    @Bean
    public RedisCacheManagerBuilderCustomizer redisCacheTtls() {
        return builder -> builder
                .cacheDefaults(RedisCacheConfiguration.defaultCacheConfig()
                        .entryTtl(Duration.ofSeconds(booksTtlSeconds))
                        .disableCachingNullValues())
                .withCacheConfiguration(BookServiceImpl.CATALOG_CACHE,
                        RedisCacheConfiguration.defaultCacheConfig()
                                .entryTtl(Duration.ofSeconds(booksTtlSeconds))
                                .disableCachingNullValues())
                .withCacheConfiguration("subscriptionPlans",
                        RedisCacheConfiguration.defaultCacheConfig()
                                .entryTtl(Duration.ofSeconds(plansTtlSeconds))
                                .disableCachingNullValues());
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new LoggingCacheErrorHandler();
    }

    /** Fail-open cache: a cache outage degrades latency, not availability. */
    static class LoggingCacheErrorHandler implements CacheErrorHandler {
        @Override
        public void handleCacheGetError(RuntimeException e, Cache cache, Object key) {
            log.warn("Cache GET failed for {}::{} - falling back to the database: {}", cache.getName(), key, e.getMessage());
        }

        @Override
        public void handleCachePutError(RuntimeException e, Cache cache, Object key, Object value) {
            log.warn("Cache PUT failed for {}::{}: {}", cache.getName(), key, e.getMessage());
        }

        @Override
        public void handleCacheEvictError(RuntimeException e, Cache cache, Object key) {
            log.error("Cache EVICT failed for {}::{} - entry may be stale until its TTL expires: {}",
                    cache.getName(), key, e.getMessage());
        }

        @Override
        public void handleCacheClearError(RuntimeException e, Cache cache) {
            log.error("Cache CLEAR failed for {} - entries may be stale until their TTL expires: {}",
                    cache.getName(), e.getMessage());
        }
    }
}
