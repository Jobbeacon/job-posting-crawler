package org.example.jobpostingcrawler.config;

import org.example.jobpostingcrawler.utils.UrlUtils;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties(prefix = "crawler")
public record CrawlerProperties(
    SchedulerProperties scheduler,
    DedupProperties dedup,
    WorkerProperties worker,
    RabbitProperties rabbitmq,
    List<SourceProperties> sources,
    // how plain HTTP requests introduce themselves; the browser keeps its own
    String httpUserAgent
) {

  private static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (compatible; JobPostingCrawler/1.0)";

  public CrawlerProperties {
    httpUserAgent = httpUserAgent == null || httpUserAgent.isBlank() ? DEFAULT_USER_AGENT : httpUserAgent;
  }

  /** Whether this URL belongs to a source read with plain HTTP instead of the browser. */
  public boolean usesHttp(String url) {
    SourceProperties source = sourceOf(url);
    return source != null && source.usesHttp();
  }

  /** Whether the sitemap of its source already lists the jobs, so links between job pages need not be followed. */
  public boolean hasSitemap(String url) {
    SourceProperties source = sourceOf(url);
    return source != null && source.hasSitemap();
  }

  /** Domains of the enabled plain HTTP sources. */
  public List<String> httpDomains() {
    return sources == null ? List.of() : sources.stream()
        .filter(source -> source.enabled() && source.usesHttp() && source.domain() != null)
        .map(SourceProperties::domain)
        .distinct()
        .toList();
  }

  private SourceProperties sourceOf(String url) {
    String domain = UrlUtils.extractDomain(url);
    if (domain == null || sources == null) {
      return null;
    }
    return sources.stream()
        .filter(source -> source.enabled() && domain.equals(source.domain()))
        .findFirst()
        .orElse(null);
  }

  public record SchedulerProperties(
      boolean enabled,
      Duration seedInterval
  ) {
  }

  public record DedupProperties(
      Duration nonJobDedupTtl,
      String jobBloomFilterName
  ) {
  }

  public record WorkerProperties(
      boolean enabled,
      int poolSize,
      Duration idleInterval,
      int maxDepth,
      // A separate, small pool so a recrawl never waits behind an in-flight discovery fetch (which can take tens of
      // seconds): see CrawlWorker.runRecrawlLoop.
      int recrawlPoolSize,
      // Workers for the sources read with plain HTTP, which need no browser and have their own queue.
      int httpPoolSize
  ) {
  }

  public record RabbitProperties(
      String exchange,
      String queue,
      String routingKey
  ) {
  }

  public record SourceProperties(
      String name,
      boolean enabled,
      List<String> seeds,
      String jobPageUrlPrefix,
      Duration delay,
      FetchMode fetchMode,
      SitemapProperties sitemap
  ) {

    public SourceProperties {
      seeds = seeds == null ? List.of() : seeds;
      fetchMode = fetchMode == null ? FetchMode.BROWSER : fetchMode;
    }

    public boolean usesHttp() {
      return fetchMode == FetchMode.HTTP;
    }

    public boolean hasSitemap() {
      return sitemap != null && sitemap.urls() != null && !sitemap.urls().isEmpty();
    }

    private String domain() {
      if (jobPageUrlPrefix != null && !jobPageUrlPrefix.isBlank()) {
        return UrlUtils.extractDomain(jobPageUrlPrefix);
      }
      return seeds.isEmpty() ? null : UrlUtils.extractDomain(seeds.get(0));
    }
  }

  public enum FetchMode { BROWSER, HTTP }

  /**
   * @param urls      sitemaps or sitemap indexes listing the job pages
   * @param lastFiles of an index, read only its last files (0: all)
   * @param maxAge    skip entries whose lastmod is older; null keeps everything
   */
  public record SitemapProperties(
      List<String> urls,
      int lastFiles,
      Duration maxAge
  ) {
  }
}
