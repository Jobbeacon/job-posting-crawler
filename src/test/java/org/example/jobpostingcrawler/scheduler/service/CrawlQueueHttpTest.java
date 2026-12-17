package org.example.jobpostingcrawler.scheduler.service;

import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.FetchMode;
import org.example.jobpostingcrawler.config.CrawlerProperties.SourceProperties;
import org.example.jobpostingcrawler.scheduler.service.impl.CrawlQueueServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The plain HTTP sources take turns, and one that is left alone keeps its URLs without blocking the others. */
class CrawlQueueHttpTest {

    @Test
    void sitesTakeTurnsAndASkippedOneIsPassedOver() {
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> zSets = mock(ZSetOperations.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForZSet()).thenReturn(zSets);
        when(zSets.popMin(anyString(), eq(1L))).thenReturn(Set.of());
        for (String site : List.of("a.vn", "c.vn")) {
            when(zSets.popMin("crawler:url:pending:http:" + site, 1))
                    .thenReturn(Set.of(ZSetOperations.TypedTuple.of(site, 1.5)));
        }
        CrawlQueueService queue = new CrawlQueueServiceImpl(redis, new CrawlerProperties(null, null, null, null,
                Stream.of("a.vn", "b.vn", "c.vn").map(CrawlQueueHttpTest::source).toList(), null));

        assertEquals(List.of("a.vn", "c.vn", "a.vn", "c.vn"), pop(queue, 4, ""));
        assertEquals(List.of("c.vn", "c.vn"), pop(queue, 2, "a.vn"));
        assertEquals(List.of(), queue.popHttp(site -> true).stream().toList());
    }

    private static List<String> pop(CrawlQueueService queue, int times, String skipped) {
        return Stream.generate(() -> queue.popHttp(skipped::equals).orElseThrow().url()).limit(times).toList();
    }

    private static SourceProperties source(String domain) {
        return new SourceProperties(domain, true, null, "https://www." + domain + "/job/", null, FetchMode.HTTP, null);
    }
}
