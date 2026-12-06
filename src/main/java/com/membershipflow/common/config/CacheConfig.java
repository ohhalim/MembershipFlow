package com.membershipflow.common.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.membershipflow.course.service.CourseService;
import java.time.Duration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class CacheConfig {

    static final Duration MARKET_CACHE_TTL = Duration.ofMinutes(5);
    static final long MARKET_CACHE_MAX_ENTRIES = 100;

    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager(
                CourseService.SUMMARY_CACHE,
                CourseService.RANKING_CACHE,
                CourseService.SOURCE_COMPARISON_CACHE,
                CourseService.LIST_CACHE);
        cacheManager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(MARKET_CACHE_MAX_ENTRIES)
                .expireAfterWrite(MARKET_CACHE_TTL)
                .recordStats());
        return cacheManager;
    }
}
