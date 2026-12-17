package org.example.jobpostingcrawler.sitemap;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.SitemapProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.SourceProperties;
import org.example.jobpostingcrawler.extractor.JobFieldParser;
import org.example.jobpostingcrawler.extractor.UrlExtractor;
import org.example.jobpostingcrawler.scheduler.service.CrawlCacheService;
import org.example.jobpostingcrawler.scheduler.service.CrawlQueueService;
import org.example.jobpostingcrawler.utils.UrlUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the sitemaps of the sources that declare some and queues the job URLs not crawled yet, with the same dedup as
 * the links found while crawling. A URL still waiting in the queue is not duplicated.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "crawler.scheduler", name = "enabled", havingValue = "true")
public class SitemapScheduler {

    private static final int PUSH_BATCH = 500;

    private final CrawlerProperties properties;
    private final SitemapReader sitemapReader;
    private final UrlExtractor urlExtractor;
    private final CrawlCacheService cacheService;
    private final CrawlQueueService queueService;

    // The initial delay leaves the workers time to restore the Bloom filter the dedup relies on.
    @Scheduled(initialDelayString = "${crawler.scheduler.sitemap-initial-delay:1m}",
            fixedDelayString = "${crawler.scheduler.sitemap-interval:6h}")
    public void collect() {
        for (SourceProperties source : properties.sources()) {
            if (!source.enabled() || !source.hasSitemap()) {
                continue;
            }
            for (String sitemapUrl : source.sitemap().urls()) {
                try {
                    collect(source, sitemapUrl);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    log.warn("(collect) {} failed, tried again at the next run: {}", sitemapUrl, e.getMessage());
                }
            }
        }
    }

    private void collect(SourceProperties source, String sitemapUrl) throws InterruptedException {
        SitemapProperties sitemap = source.sitemap();
        LocalDateTime oldest = sitemap.maxAge() == null
                ? null
                : LocalDateTime.now(JobFieldParser.VIETNAM_ZONE).minus(sitemap.maxAge());
        String prefix = UrlUtils.stripWww(source.jobPageUrlPrefix());
        // Plain HTTP sources have their own queue, where these come before the links found by crawling. In the
        // browser's queue they come last, so thousands of them do not hold up the other sources.
        int depth = source.usesHttp() ? 1 : properties.worker().maxDepth();

        int[] counts = new int[2];
        List<String> batch = new ArrayList<>(PUSH_BATCH);
        sitemapReader.read(sitemapUrl, sitemap.lastFiles(), entry -> {
            if (oldest != null && entry.lastModified() != null && entry.lastModified().isBefore(oldest)) {
                return;
            }
            String url = urlExtractor.normalize(entry.url());
            if (url == null || !UrlUtils.stripWww(url).startsWith(prefix)) {
                return;
            }
            counts[0]++;
            if (cacheService.isSeen(url)) {
                return;
            }
            counts[1]++;
            batch.add(url);
            if (batch.size() == PUSH_BATCH) {
                queueService.pushShuffled(batch, depth);
                batch.clear();
            }
        });
        if (!batch.isEmpty()) {
            queueService.pushShuffled(batch, depth);
        }
        log.info("(collect) {} {}: {} job urls, {} not crawled yet", source.name(), sitemapUrl, counts[0], counts[1]);
    }
}
