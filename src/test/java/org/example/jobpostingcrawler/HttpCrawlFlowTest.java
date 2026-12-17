package org.example.jobpostingcrawler;

import com.sun.net.httpserver.HttpServer;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.extractor.UrlExtractor;
import org.example.jobpostingcrawler.messaging.JobPostingPublisher;
import org.example.jobpostingcrawler.model.JobPosting;
import org.example.jobpostingcrawler.repository.CrawledUrlRepository;
import org.example.jobpostingcrawler.repository.DomainExtractorConfigRepository;
import org.example.jobpostingcrawler.scheduler.service.CrawlCacheService;
import org.example.jobpostingcrawler.scheduler.service.impl.CrawlQueueServiceImpl;
import org.example.jobpostingcrawler.sitemap.SitemapScheduler;
import org.example.jobpostingcrawler.storage.CrawledUrlService;
import org.example.jobpostingcrawler.worker.CrawlWorker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A sitemap job goes through the real queue, worker, fetcher and extractor; Redis, RabbitMQ and the DB are mocks. */
@SpringJUnitConfig(classes = HttpCrawlFlowTest.Config.class, initializers = ConfigDataApplicationContextInitializer.class)
class HttpCrawlFlowTest {

    private static HttpServer server;
    private static String base;

    @Configuration
    @EnableConfigurationProperties
    @Import({org.example.jobpostingcrawler.config.AppConfig.class, org.example.jobpostingcrawler.config.CrawlerConfiguration.class,
            UrlExtractor.class, CrawlQueueServiceImpl.class})
    @ComponentScan({"org.example.jobpostingcrawler.fetcher", "org.example.jobpostingcrawler.sitemap",
            "org.example.jobpostingcrawler.extractor", "org.example.jobpostingcrawler.worker"})
    static class Config {
        @Bean
        io.micrometer.core.instrument.MeterRegistry meterRegistry() {
            return new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        }
    }

    @MockitoBean
    private StringRedisTemplate redis;
    @MockitoBean
    private CrawlCacheService cache;
    @MockitoBean
    private CrawledUrlService crawledUrls;
    @MockitoBean
    private JobPostingPublisher publisher;
    @MockitoBean
    private DomainExtractorConfigRepository configRepository;
    @MockitoBean
    private CrawledUrlRepository crawledUrlRepository;

    @Autowired
    private SitemapScheduler scheduler;
    @Autowired
    private CrawlWorker worker;
    @Autowired
    private CrawlerProperties properties;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        page("/robots.txt", "text/plain", "User-agent: *\nDisallow: /job/private");
        page("/sitemap.xml", "application/xml", "<urlset><url><loc>" + base + "/job/open</loc></url><url><loc>" + base
                + "/job/private</loc></url></urlset>");
        page("/job/open", "text/html", """
                <a href="/job/related">x</a><script type="application/ld+json">{"@type":"JobPosting","title":"Kế toán",
                "description":"d","jobLocation":{"address":{"addressRegion":"Hà Nội"}}}</script>""");
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @DynamicPropertySource
    static void source(DynamicPropertyRegistry registry) {
        registry.add("spring.profiles.active", () -> "test");
        registry.add("crawler.worker.enabled", () -> "true");
        registry.add("crawler.worker.idle-interval", () -> "20ms");
        registry.add("crawler.sources[0].name", () -> "TEST");
        registry.add("crawler.sources[0].enabled", () -> "true");
        registry.add("crawler.sources[0].fetch-mode", () -> "http");
        registry.add("crawler.sources[0].job-page-url-prefix", () -> base + "/job/");
        registry.add("crawler.sources[0].sitemap.urls[0]", () -> base + "/sitemap.xml");
    }

    @Test
    void aSitemapJobIsPublishedWithoutFollowingItsLinks() throws Exception {
        TreeMapRedis fake = new TreeMapRedis(redis);
        worker.stop();
        worker.start();

        scheduler.collect();

        ArgumentCaptor<JobPosting> job = ArgumentCaptor.forClass(JobPosting.class);
        verify(publisher, timeout(5000)).push(job.capture());
        verify(cache, timeout(5000)).markSeenNonJob(base + "/job/private");
        worker.stop();
        assertEquals("Kế toán", job.getValue().getTitle());
        assertEquals(Set.of("crawler:url:pending:http:127.0.0.1"), fake.written);
        assertFalse(fake.everQueued.contains(base + "/job/related"));
        assertEquals(1, properties.sources().size());
    }

    @Test
    void aJobThatCannotBePublishedIsNotMarkedSeenAndIsTriedAgain() {
        new TreeMapRedis(redis);
        doThrow(new AmqpConnectException(new IOException("broker down"))).doNothing().when(publisher).push(any());
        worker.stop();
        worker.start();

        scheduler.collect();

        verify(cache, timeout(5000)).markSeenJob(base + "/job/open");
        worker.stop();
        InOrder order = inOrder(publisher, crawledUrls, cache);
        order.verify(publisher, times(2)).push(any());
        order.verify(crawledUrls).save(anyString(), any(), any());
        order.verify(cache).markSeenJob(base + "/job/open");
    }

    private static void page(String path, String type, String body) {
        server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", type);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    /** Just enough of Redis sorted sets for the queue. */
    private static final class TreeMapRedis {
        private final java.util.Map<String, TreeMap<String, Double>> sets = new ConcurrentHashMap<>();
        private final Set<String> written = ConcurrentHashMap.newKeySet();
        private final Set<String> everQueued = ConcurrentHashMap.newKeySet();

        @SuppressWarnings("unchecked")
        TreeMapRedis(StringRedisTemplate redis) {
            ZSetOperations<String, String> zSets = mock(ZSetOperations.class);
            when(zSets.add(anyString(), anyString(), anyDouble()))
                    .thenAnswer(i -> add(i.getArgument(0), i.getArgument(1), i.getArgument(2)));
            when(zSets.add(anyString(), anySet())).thenAnswer(i -> {
                Set<ZSetOperations.TypedTuple<String>> tuples = i.getArgument(1);
                tuples.forEach(tuple -> add(i.getArgument(0), tuple.getValue(), tuple.getScore()));
                return (long) tuples.size();
            });
            when(zSets.popMin(anyString(), anyLong())).thenAnswer(i -> pop(i.getArgument(0)));
            when(redis.opsForZSet()).thenReturn(zSets);
        }

        private synchronized boolean add(String key, String url, double score) {
            written.add(key);
            everQueued.add(url);
            return sets.computeIfAbsent(key, k -> new TreeMap<>()).put(url, score) == null;
        }

        private synchronized Set<ZSetOperations.TypedTuple<String>> pop(String key) {
            TreeMap<String, Double> set = sets.getOrDefault(key, new TreeMap<>());
            return set.entrySet().stream().min(java.util.Map.Entry.comparingByValue()).map(first -> {
                set.remove(first.getKey());
                return Set.of(ZSetOperations.TypedTuple.of(first.getKey(), first.getValue()));
            }).orElse(Set.of());
        }
    }
}
