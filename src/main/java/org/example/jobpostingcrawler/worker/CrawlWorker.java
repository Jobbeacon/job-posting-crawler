package org.example.jobpostingcrawler.worker;

import com.microsoft.playwright.PlaywrightException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.extractor.JobPostingExtractor;
import org.example.jobpostingcrawler.exception.FetchException;
import org.example.jobpostingcrawler.extractor.UrlExtractor;
import org.example.jobpostingcrawler.extractor.html.DomainConfigProvider;
import org.example.jobpostingcrawler.fetcher.Fetcher;
import org.example.jobpostingcrawler.messaging.JobPostingPublisher;
import org.example.jobpostingcrawler.model.CrawlUrl;
import org.example.jobpostingcrawler.model.JobPosting;
import org.example.jobpostingcrawler.scheduler.service.CrawlCacheService;
import org.example.jobpostingcrawler.scheduler.service.CrawlQueueService;
import org.example.jobpostingcrawler.storage.CrawledUrlService;
import org.example.jobpostingcrawler.utils.JobPostingHasher;
import org.example.jobpostingcrawler.utils.UrlUtils;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import org.jsoup.nodes.Document;
import org.springframework.amqp.AmqpException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "crawler.worker", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CrawlWorker implements SmartLifecycle {

    private final CrawlerProperties properties;
    private final CrawlQueueService queueService;
    private final CrawlCacheService cacheService;
    private final CrawledUrlService crawledUrlService;
    private final Fetcher fetcher;
    private final JobPostingExtractor jobPostingExtractor;
    private final UrlExtractor urlExtractor;
    private final JobPostingPublisher jobPostingPublisher;
    private final DomainDelayService domainDelayService;
    private final DomainConfigProvider domainConfigProvider;
    private final MeterRegistry meterRegistry;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);
    private final AtomicInteger activeRecrawlWorkers = new AtomicInteger(0);
    private ExecutorService executor;
    // Separate pool so a recrawl never waits behind an in-flight discovery fetch (which can take tens of seconds):
    // see runRecrawlLoop.
    private ExecutorService recrawlExecutor;
    private ExecutorService httpExecutor;
    private Set<String> allowedDomains = Set.of();
    // Browser failures per URL since its last successful fetch; in memory only, so a restart resets them.
    private final Map<String, Integer> fetchAttempts = new ConcurrentHashMap<>();
    private static final int MAX_FETCH_ATTEMPTS = 3;
    /** Nothing to read there: not found, gone, not an HTML page. */
    private static final Set<Integer> GONE_STATUSES = Set.of(404, 410, 415);

    private static final String URLS_CRAWLED = "crawler.urls.crawled";
    private static final String JOBS_EXTRACTED = "crawler.jobs.extracted";
    private static final String ERRORS = "crawler.errors";
    // errors that happen outside of a known URL (failed cycle)
    private static final String UNKNOWN_DOMAIN = "unknown";

    @PostConstruct
    void registerMetrics() {
        Gauge.builder("crawler.workers.active", activeWorkers, AtomicInteger::get)
                .description("Number of workers currently processing a URL")
                .register(meterRegistry);
        Gauge.builder("crawler.queue.size", queueService, service -> (double) service.size())
                .description("Number of URLs pending in the crawl frontier")
                .register(meterRegistry);
        Gauge.builder("crawler.http.queue.size", queueService, service -> (double) service.sizeHttp())
                .description("Number of urls pending for the sources read with plain HTTP")
                .register(meterRegistry);
        Gauge.builder("crawler.recrawl.workers.active", activeRecrawlWorkers, AtomicInteger::get)
                .description("Number of recrawl workers currently processing a url")
                .register(meterRegistry);
        Gauge.builder("crawler.recrawl.queue.size", queueService, service -> (double) service.sizeRecrawl())
                .description("Number of urls pending recrawl")
                .register(meterRegistry);
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            // Before any worker runs: crawling against an incomplete filter would publish known jobs again.
            cacheService.restoreSeenJobs();
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        allowedDomains = Set.copyOf(loadAllowedDomains());
        // every source shows up in Grafana from the start, at 0 until its first page
        allowedDomains.forEach(domain -> {
            counterOfDomain(URLS_CRAWLED, domain);
            counterOfDomain(JOBS_EXTRACTED, domain);
        });
        int poolSize = properties.worker().poolSize();
        executor = Executors.newFixedThreadPool(poolSize);
        log.info("Starting crawl worker pool with {} threads", poolSize);
        for (int i = 0; i < poolSize; i++) {
            int workerId = i;
            executor.submit(() -> runCrawlLoop("crawl-worker-" + workerId, queueService::pop));
        }

        int httpPoolSize = properties.worker().httpPoolSize();
        if (httpPoolSize > 0) {
            httpExecutor = Executors.newFixedThreadPool(httpPoolSize);
            log.info("Starting http crawl worker pool with {} threads", httpPoolSize);
            for (int i = 0; i < httpPoolSize; i++) {
                int workerId = i;
                httpExecutor.submit(() -> runCrawlLoop("http-worker-" + workerId,
                        () -> queueService.popHttp(fetcher::isCoolingDown)));
            }
        }

        int recrawlPoolSize = properties.worker().recrawlPoolSize();
        recrawlExecutor = Executors.newFixedThreadPool(recrawlPoolSize);
        log.info("Starting recrawl worker pool with {} threads", recrawlPoolSize);
        for (int i = 0; i < recrawlPoolSize; i++) {
            int workerId = i;
            recrawlExecutor.submit(() -> runRecrawlLoop(workerId));
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        shutdown(executor, "Crawl worker pool");
        shutdown(httpExecutor, "Http crawl worker pool");
        shutdown(recrawlExecutor, "Recrawl worker pool");
    }

    private void shutdown(ExecutorService pool, String name) {
        if (pool == null) {
            return;
        }
        pool.shutdownNow();
        try {
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("{} did not terminate in time", name);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    // Stop before Redis/RabbitMQ SmartLifecycle beans (default phase 0).
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    /** One loop for both kinds of workers; they only differ by the queue they take URLs from. */
    private void runCrawlLoop(String name, Supplier<Optional<CrawlUrl>> queue) {
        Thread.currentThread().setName(name);
        log.info("Worker {} started", name);
        Duration idle = properties.worker().idleInterval();
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    boolean crawled = crawlOnce(queue);
                    if (!crawled) {
                        sleepIfRunning(idle);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!running.get() || Thread.currentThread().isInterrupted()) {
                        log.debug("Worker {} exiting during shutdown", name);
                        break;
                    }
                    log.error("Worker {} failed a cycle", name, e);
                    countError(null, "cycle");
                    try {
                        sleepIfRunning(idle);
                    } catch (InterruptedException interruptedException) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            fetcher.closeForCurrentThread();
        }
        log.info("Worker {} stopped", name);
    }

    /** Mirrors {@link #runCrawlLoop}, but over its own pool and queue so discovery's fetches never delay it. */
    private void runRecrawlLoop(int workerId) {
        Thread.currentThread().setName("recrawl-worker-" + workerId);
        log.info("Recrawl worker {} started", workerId);
        Duration idle = properties.worker().idleInterval();
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    boolean processed = recrawlOnce();
                    if (!processed) {
                        sleepIfRunning(idle);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!running.get() || Thread.currentThread().isInterrupted()) {
                        log.debug("Recrawl worker {} exiting during shutdown", workerId);
                        break;
                    }
                    log.error("Recrawl worker {} failed a cycle", workerId, e);
                    countError(null, "cycle");
                    try {
                        sleepIfRunning(idle);
                    } catch (InterruptedException interruptedException) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            fetcher.closeForCurrentThread();
        }
        log.info("Recrawl worker {} stopped", workerId);
    }

    private boolean recrawlOnce() throws InterruptedException {
        if (!running.get()) {
            return false;
        }
        Optional<String> recrawlUrl = queueService.popRecrawl();
        if (recrawlUrl.isEmpty()) {
            return false;
        }
        activeRecrawlWorkers.incrementAndGet();
        try {
            handleRecrawl(recrawlUrl.get());
        } finally {
            activeRecrawlWorkers.decrementAndGet();
        }
        return true;
    }

    private void sleepIfRunning(Duration idle) throws InterruptedException {
        if (!running.get()) {
            return;
        }
        Thread.sleep(idle.toMillis());
    }

    private boolean crawlOnce(Supplier<Optional<CrawlUrl>> queue) throws InterruptedException {
        if (!running.get()) {
            return false;
        }

        Optional<CrawlUrl> next = queue.get();
        if (next.isEmpty()) {
            return false;
        }

        activeWorkers.incrementAndGet();
        try {
            CrawlUrl crawlUrl = next.get();
            String url = crawlUrl.url();

            if (cacheService.isSeen(url)) {
                log.debug("Skip cached url={}", url);
                return true;
            }

            if (!properties.usesHttp(url) && domainConfigProvider.isPaused(DomainConfigProvider.domainKey(url))) {
                // first structure discovery of the domain is pending: drop without marking it seen, the
                // coordinator pushes the seeds again once it is done
                log.debug("Skip url of a domain waiting for HTML structure discovery: {}", url);
                return true;
            }

            Document document;
            try {
                if (fetcher.isDisallowed(url)) {
                    log.debug("Skip url disallowed by robots.txt: {}", url);
                    cacheAsNonJob(url);
                    return true;
                }
                domainDelayService.await(url);
                document = fetcher.getDocument(url);
            } catch (FetchException e) {
                fetchAttempts.remove(url);
                if (GONE_STATUSES.contains(e.getStatusCode())) {
                    // or every sitemap reading would bring it back
                    cacheAsNonJob(url);
                }
                countFetchError(url, e.getStatusCode(), "Fetch failed url={} status={}");
                return true;
            } catch (PlaywrightException e) {
                handleBrowserFailure(crawlUrl, e);
                return true;
            }
            fetchAttempts.remove(url);

            counter(URLS_CRAWLED, url).increment();

            boolean jobPage = isJobPageUrl(url);
            if (jobPage) {
                log.info("Extract job by url: {}", url);
                JobPosting jobPosting = jobPostingExtractor.extract(document, url);
                if (jobPosting != null) {
                    // Publish first: a job marked as seen but never sent would be lost for good. Sent twice is
                    // harmless, the backend upserts.
                    try {
                        jobPostingPublisher.push(jobPosting);
                    } catch (AmqpException e) {
                        queueService.push(crawlUrl);
                        throw e;
                    }
                    crawledUrlService.save(url, JobPostingHasher.hash(jobPosting), jobPosting.getExpiredDate());
                    cacheService.markSeenJob(url);
                    counter(JOBS_EXTRACTED, url).increment();
                } else {
                    log.info("Failed to extract job posting, treating as non-job url: {}", url);
                    cacheAsNonJob(url);
                }
            } else {
                log.info("Url is not a job page: {}", url);
                cacheAsNonJob(url);
            }

            if (jobPage && properties.hasSitemap(url)) {
                return true;
            }

            List<String> extractedUrls = urlExtractor.extractUrls(document).stream()
                    .filter(extractedUrl -> allowedDomains.contains(UrlUtils.extractDomain(extractedUrl)))
                    .toList();

            int nextDepth = crawlUrl.depth() + 1;
            if (nextDepth > properties.worker().maxDepth()) {
                return true;
            }

            for (String extractedUrl : extractedUrls) {
                if (cacheService.isSeen(extractedUrl)) {
                    continue;
                }
                queueService.push(new CrawlUrl(extractedUrl, nextDepth));
            }
            return true;
        } finally {
            activeWorkers.decrementAndGet();
        }
    }

    /**
     * A posting already on file, re-fetched at the backend's request (see RecrawlRequestListener). Unlike
     * {@link #crawlOnce()} this never checks {@link CrawlCacheService#isSeen}: revisiting a known url is the point.
     * A transient failure (network, browser, a non-404 status) is simply dropped; the backend will ask again at the
     * posting's next scheduled check, since it only advances that schedule once it hears back.
     */
    private void handleRecrawl(String url) throws InterruptedException {
        domainDelayService.await(url);

        Document document;
        try {
            document = fetcher.getDocument(url);
        } catch (FetchException e) {
            if (e.getStatusCode() == 404 || e.getStatusCode() == 410) {
                onRecrawlMiss(url);
            } else {
                countFetchError(url, e.getStatusCode(),
                        "(handleRecrawl) transient fetch error url={} status={}, will retry next cycle");
            }
            return;
        } catch (PlaywrightException e) {
            log.warn("(handleRecrawl) browser error url={}, will retry next cycle: {}", url, e.getMessage());
            countError(url, "browser");
            fetcher.recoverFromFailure(e);
            return;
        }

        if (!isJobPageUrl(url)) {
            // The source redirected its own posting url elsewhere: as good as a 404 for this purpose.
            onRecrawlMiss(url);
            return;
        }

        JobPosting jobPosting = jobPostingExtractor.extract(document, url);
        if (jobPosting == null) {
            onRecrawlMiss(url);
            return;
        }

        boolean changed = crawledUrlService.recordRecrawlSuccess(url, JobPostingHasher.hash(jobPosting), jobPosting.getExpiredDate());
        if (changed) {
            log.info("(handleRecrawl) content changed url={}", url);
            jobPostingPublisher.push(jobPosting);
        } else {
            log.info("(handleRecrawl) unchanged url={}", url);
        }
    }

    private void onRecrawlMiss(String url) {
        int misses = crawledUrlService.recordRecrawlMiss(url);
        log.info("(handleRecrawl) miss url={} count={}", url, misses);
        if (misses >= 3) {
            jobPostingPublisher.pushRemoved(url);
        }
    }

    /**
     * Navigation failed inside the browser (proxy down, timeout, crash): the browser of this thread is replaced,
     * with another proxy when the proxy was the cause, and the URL goes back to the frontier instead of being lost.
     */
    private void handleBrowserFailure(CrawlUrl crawlUrl, PlaywrightException e) {
        String url = crawlUrl.url();
        countError(url, "browser");
        boolean proxyFailure = Fetcher.isProxyFailure(e);
        fetcher.recoverFromFailure(e);

        int attempts = fetchAttempts.merge(url, 1, Integer::sum);
        String reason = firstLine(e.getMessage());
        if (attempts >= MAX_FETCH_ATTEMPTS) {
            fetchAttempts.remove(url);
            log.warn("Dropping url={} after {} failed attempts (proxy={}): {}", url, attempts, proxyFailure, reason);
            return;
        }
        queueService.push(crawlUrl);
        log.warn("Fetch attempt {}/{} failed, url requeued={} (proxy={}): {}",
                attempts, MAX_FETCH_ATTEMPTS, url, proxyFailure, reason);
    }

    private Counter counter(String name, String url) {
        return counterOfDomain(name, domainTag(url));
    }

    private Counter counterOfDomain(String name, String domain) {
        return Counter.builder(name)
                .description(URLS_CRAWLED.equals(name)
                        ? "Number of URLs fetched by the crawler, per domain"
                        : "Number of job postings extracted, per domain")
                .tag("domain", domain)
                .register(meterRegistry);
    }

    /**
     * HTTP 429 means the site throttles us: expected while crawling, so it is logged at INFO and counted as
     * {@code rate_limited}, which the "Crawler lỗi nhiều" alert leaves out. Other statuses stay WARN + {@code http}.
     */
    private void countFetchError(String url, int statusCode, String message) {
        if (statusCode == 429) {
            log.info(message, url, statusCode);
            countError(url, "rate_limited");
        } else {
            log.warn(message, url, statusCode);
            countError(url, "http");
        }
    }

    private void countError(String url, String type) {
        Counter.builder(ERRORS)
                .description("Number of crawl errors, per domain and type (http, browser, cycle)")
                .tag("domain", domainTag(url))
                .tag("type", type)
                .register(meterRegistry)
                .increment();
    }

    private static String domainTag(String url) {
        String domain = url == null ? null : UrlUtils.extractDomain(url);
        return domain == null ? UNKNOWN_DOMAIN : domain;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "";
        }
        return message.lines().map(String::strip).filter(line -> line.startsWith("message="))
                .findFirst().orElse(message.lines().findFirst().orElse(""));
    }

    private Set<String> loadAllowedDomains() {
        Set<String> domains = new HashSet<>();
        if (properties.sources() == null) {
            return domains;
        }

        properties.sources().stream()
                .filter(CrawlerProperties.SourceProperties::enabled)
                .forEach(source -> {
                    if (source.seeds() != null) {
                        source.seeds().forEach(seed -> addDomain(domains, seed));
                    }
                    addDomain(domains, source.jobPageUrlPrefix());
                });
        return domains;
    }

    private void addDomain(Set<String> domains, String url) {
        String domain = UrlUtils.extractDomain(url);
        if (domain != null) {
            domains.add(domain);
        }
    }

    private void cacheAsNonJob(String url) {
        if (!isSeedUrl(url)) {
            cacheService.markSeenNonJob(url);
        }
    }

    private boolean isSeedUrl(String url) {
        if (properties.sources() == null) {
            return false;
        }

        return properties.sources().stream()
                .filter(CrawlerProperties.SourceProperties::enabled)
                .map(CrawlerProperties.SourceProperties::seeds)
                .filter(Objects::nonNull)
                .anyMatch(seeds -> seeds.contains(url));
    }

    private boolean isJobPageUrl(String url) {
        if (properties.sources() == null) {
            return false;
        }

        String cleanUrl = UrlUtils.stripWww(url);

        return properties.sources().stream()
                .filter(CrawlerProperties.SourceProperties::enabled)
                .map(CrawlerProperties.SourceProperties::jobPageUrlPrefix)
                .filter(prefix -> prefix != null && !prefix.isBlank())
                .map(UrlUtils::stripWww)
                .anyMatch(cleanUrl::startsWith);
    }
}
