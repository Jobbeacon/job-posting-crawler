package org.example.jobpostingcrawler.sitemap;

import com.sun.net.httpserver.HttpServer;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.FetchMode;
import org.example.jobpostingcrawler.config.CrawlerProperties.SitemapProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.SourceProperties;
import org.example.jobpostingcrawler.exception.FetchException;
import org.example.jobpostingcrawler.extractor.UrlExtractor;
import org.example.jobpostingcrawler.fetcher.HttpFetcher;
import org.example.jobpostingcrawler.scheduler.service.CrawlCacheService;
import org.example.jobpostingcrawler.scheduler.service.CrawlQueueService;
import org.example.jobpostingcrawler.worker.DomainDelayService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Sitemap reading and the HTTP fetcher against a local server. */
class SitemapSchedulerTest {

    private final CrawlCacheService cache = mock(CrawlCacheService.class);
    private final CrawlQueueService queue = mock(CrawlQueueService.class);
    private final List<String> pushed = new ArrayList<>();
    private final List<Integer> depths = new ArrayList<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
        doAnswer(invocation -> {
            pushed.addAll(invocation.getArgument(0));
            depths.add(invocation.getArgument(1));
            return null;
        }).when(queue).pushShuffled(anyCollection(), anyInt());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void queuesUnseenJobsOfTheLastFilesOnly() throws IOException {
        serve("/index.xml.gz", gzip(index(base + "/old.xml", base + "/jobs.xml", "http://elsewhere.test/x.xml")));
        serve("/old.xml", bytes(urlset(entry(base + "/job/from-old-file", null))));
        serve("/jobs.xml", bytes(urlset(
                entry(base + "/job/new", "2999-01-01T00:00:00.000Z"),
                entry(base + "/job/no-date/", null),
                entry(base + "/job/stale", "2020-01-01"),
                entry(base + "/job/seen", null),
                entry(base + "/company/a", null))));
        when(cache.isSeen(base + "/job/seen")).thenReturn(true);

        scheduler(FetchMode.HTTP, new SitemapProperties(List.of(base + "/index.xml.gz"), 2, Duration.ofDays(60))).collect();

        assertEquals(List.of(base + "/job/new", base + "/job/no-date"), pushed);
        assertEquals(List.of(1), depths);
    }

    @Test
    void jobsOfABrowserSourceGoToTheEndOfItsQueue() {
        serve("/jobs.xml", bytes(urlset(entry(base + "/job/a", null))));

        scheduler(FetchMode.BROWSER, new SitemapProperties(List.of(base + "/missing.xml", base + "/jobs.xml"), 0, null)).collect();

        assertEquals(List.of(base + "/job/a"), pushed);
        assertEquals(List.of(5), depths);
    }

    @Test
    void aSiteThatRefusesIsLeftAlone() {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/job", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        HttpFetcher fetcher = new HttpFetcher(properties(FetchMode.HTTP, null));

        assertEquals(403, assertThrows(FetchException.class, () -> fetcher.getDocument(base + "/job/1")).getStatusCode());
        assertEquals(429, assertThrows(FetchException.class, () -> fetcher.getDocument(base + "/job/2")).getStatusCode());
        assertEquals(1, requests.get());
    }

    @Test
    void readsGzippedRobotsAndUnescapedUrls() throws IOException {
        serve("/robots.txt", gzip("User-agent: *\nDisallow: /private"));
        server.createContext("/job", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=UTF-8");
            send(exchange, bytes("<title>" + exchange.getRequestURI().getPath() + "</title>"));
        });
        HttpFetcher fetcher = new HttpFetcher(properties(FetchMode.HTTP, null));

        assertTrue(fetcher.isDisallowed(base + "/private/1"));
        assertFalse(fetcher.isDisallowed(base + "/job/thợ-–-điện"));
        assertEquals("/job/thợ-–-điện", fetcher.getDocument(base + "/job/thợ-–-điện").title());
    }

    private SitemapScheduler scheduler(FetchMode mode, SitemapProperties sitemap) {
        CrawlerProperties properties = properties(mode, sitemap);
        return new SitemapScheduler(properties,
                new SitemapReader(new HttpFetcher(properties), mock(DomainDelayService.class)),
                new UrlExtractor(), cache, queue);
    }

    private CrawlerProperties properties(FetchMode mode, SitemapProperties sitemap) {
        return new CrawlerProperties(null, null,
                new CrawlerProperties.WorkerProperties(true, 1, Duration.ofMillis(10), 5, 1, 1), null,
                List.of(new SourceProperties("TEST", true, null, base + "/job/", null, mode, sitemap)), null);
    }

    private void serve(String path, byte[] body) {
        server.createContext(path, exchange -> send(exchange, body));
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, byte[] body) throws IOException {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private static String index(String... urls) {
        StringBuilder xml = new StringBuilder("<sitemapindex xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">");
        for (String url : urls) {
            xml.append("<sitemap><loc>").append(url).append("</loc></sitemap>");
        }
        return xml.append("</sitemapindex>").toString();
    }

    private static String urlset(String... entries) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\" "
                + "xmlns:image=\"http://www.google.com/schemas/sitemap-image/1.1\">" + String.join("\n", entries) + "</urlset>";
    }

    private static String entry(String url, String lastModified) {
        return "<url><loc><![CDATA[" + url + "]]></loc>"
                + (lastModified == null ? "" : "<lastmod>" + lastModified + "</lastmod>")
                + "<image:image><image:loc>http://img.test/a.png</image:loc></image:image></url>";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(bytes(text));
        }
        return out.toByteArray();
    }
}
