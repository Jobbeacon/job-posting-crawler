package org.example.jobpostingcrawler;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.config.CrawlerProperties.SourceProperties;
import org.example.jobpostingcrawler.extractor.JobPostingExtractor;
import org.example.jobpostingcrawler.extractor.UrlExtractor;
import org.example.jobpostingcrawler.extractor.health.ExtractionHealthMonitor;
import org.example.jobpostingcrawler.extractor.html.HtmlJobPostingExtractor;
import org.example.jobpostingcrawler.extractor.jsonld.JsonLdJobPostingExtractor;
import org.example.jobpostingcrawler.fetcher.HttpFetcher;
import org.example.jobpostingcrawler.model.JobPosting;
import org.example.jobpostingcrawler.sitemap.SitemapReader;
import org.example.jobpostingcrawler.utils.UrlUtils;
import org.example.jobpostingcrawler.worker.DomainDelayService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Reads a few real job pages of every {@code fetch-mode: http} source of application.yaml. Off by default, needs the
 * network: {@code HTTP_SOURCES_LIVE=true ./mvnw test -Dtest=HttpSourcesLiveTest}.
 */
@EnabledIfEnvironmentVariable(named = "HTTP_SOURCES_LIVE", matches = "true")
class HttpSourcesLiveTest {

    private static final int SAMPLES = 4;

    @Test
    void everyHttpSourceGivesJobs() throws Exception {
        StandardEnvironment environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"))
                .forEach(environment.getPropertySources()::addLast);
        CrawlerProperties properties = Binder.get(environment).bind("crawler", CrawlerProperties.class).get();

        HttpFetcher fetcher = new HttpFetcher(properties);
        SitemapReader sitemaps = new SitemapReader(fetcher, mock(DomainDelayService.class));
        UrlExtractor urlExtractor = new UrlExtractor();
        JobPostingExtractor extractor = new JobPostingExtractor(new JsonLdJobPostingExtractor(new ObjectMapper()),
                mock(HtmlJobPostingExtractor.class), mock(ExtractionHealthMonitor.class));

        List<String> failed = new ArrayList<>();
        for (SourceProperties source : properties.sources()) {
            if (!source.enabled() || !(source.usesHttp() || source.hasSitemap())) {
                continue;
            }
            List<String> urls = new ArrayList<>(jobUrls(source, sitemaps, fetcher, urlExtractor));
            System.out.printf("== %s: %d job urls%n", source.name(), urls.size());
            if (!source.usesHttp()) {
                continue;
            }
            int extracted = 0;
            int step = Math.max(1, urls.size() / SAMPLES);
            for (int i = 0; i < urls.size() && i < step * SAMPLES; i += step) {
                Thread.sleep(1000);
                String url = urls.get(i);
                try {
                    assertTrue(!fetcher.isDisallowed(url), "disallowed by robots.txt");
                    JobPosting job = extractor.extract(fetcher.getDocument(url), url);
                    extracted += job == null ? 0 : 1;
                    System.out.println(job == null ? "   no job  " + url : "   %s | %s | %s | %s-%s %s | %s -> %s | skills %s"
                            .formatted(job.getTitle(), job.getCompanyName(), job.getLocation(), job.getMinSalary(),
                                    job.getMaxSalary(), job.getCurrency(), job.getPostedDate(), job.getExpiredDate(),
                                    job.getSkills()));
                } catch (RuntimeException | AssertionError e) {
                    System.out.println("   failed  " + url + ": " + e.getMessage());
                }
            }
            if (extracted == 0) {
                failed.add(source.name());
            }
        }
        assertTrue(failed.isEmpty(), "no job extracted from " + failed);
    }

    private static Set<String> jobUrls(SourceProperties source, SitemapReader sitemaps, HttpFetcher fetcher,
                                       UrlExtractor urlExtractor) throws InterruptedException {
        String prefix = UrlUtils.stripWww(source.jobPageUrlPrefix());
        Set<String> urls = new LinkedHashSet<>();
        if (source.hasSitemap()) {
            for (String sitemap : source.sitemap().urls()) {
                sitemaps.read(sitemap, source.sitemap().lastFiles(), entry -> {
                    String url = urlExtractor.normalize(entry.url());
                    if (url != null && UrlUtils.stripWww(url).startsWith(prefix)) {
                        urls.add(url);
                    }
                });
            }
        }
        for (String seed : source.seeds()) {
            if (source.usesHttp()) {
                urlExtractor.extractUrls(fetcher.getDocument(seed)).stream()
                        .filter(url -> UrlUtils.stripWww(url).startsWith(prefix)).forEach(urls::add);
            }
        }
        return urls;
    }
}
