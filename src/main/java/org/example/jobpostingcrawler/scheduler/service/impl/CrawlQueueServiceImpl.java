package org.example.jobpostingcrawler.scheduler.service.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.model.CrawlUrl;
import org.example.jobpostingcrawler.scheduler.service.CrawlQueueService;
import org.example.jobpostingcrawler.utils.UrlUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class CrawlQueueServiceImpl implements CrawlQueueService {
  private final StringRedisTemplate redisTemplate;
  private final CrawlerProperties properties;

  private static final String PENDING_KEY = "crawler:url:pending";
  private static final String HTTP_PENDING_PREFIX = "crawler:url:pending:http:";
  private static final String RECRAWL_KEY = "crawler:url:recrawl";

  private final AtomicInteger httpTurn = new AtomicInteger();

  @Override
  public boolean push(CrawlUrl crawlUrl) {
    log.debug("(push) push url to redis: {}", crawlUrl.url());

    Boolean added = redisTemplate.opsForZSet()
        .add(pendingKey(crawlUrl.url()), crawlUrl.url(), crawlUrl.depth());

    return Boolean.TRUE.equals(added);
  }

  @Override
  public long pushAll(Collection<CrawlUrl> crawlUrls) {
    log.debug("(pushAll) url size: {}", crawlUrls.size());

    Set<ZSetOperations.TypedTuple<String>> tuples =
        crawlUrls.stream()
            .map(crawlUrl -> {
              return ZSetOperations.TypedTuple.of(
                  crawlUrl.url(),
                  (double) crawlUrl.depth()
              );
            })
            .collect(Collectors.toSet());

    Long added = redisTemplate.opsForZSet().add(PENDING_KEY, tuples);

    return added != null ? added : 0;
  }

  @Override
  public void pushShuffled(Collection<String> urls, int depth) {
    // The fraction only orders URLs of the same depth: pop() truncates the score back to the depth.
    Map<String, Set<ZSetOperations.TypedTuple<String>>> tuplesByKey = new HashMap<>();
    for (String url : urls) {
      tuplesByKey.computeIfAbsent(pendingKey(url), key -> new HashSet<>())
          .add(ZSetOperations.TypedTuple.of(url, depth + ThreadLocalRandom.current().nextDouble()));
    }
    tuplesByKey.forEach((key, tuples) -> redisTemplate.opsForZSet().add(key, tuples));
  }

  private String pendingKey(String url) {
    return properties.usesHttp(url) ? HTTP_PENDING_PREFIX + UrlUtils.extractDomain(url) : PENDING_KEY;
  }

  @Override
  public Optional<CrawlUrl> pop() {
    return pop(PENDING_KEY);
  }

  @Override
  public Optional<CrawlUrl> popHttp(Predicate<String> skipDomain) {
    List<String> domains = properties.httpDomains();
    for (int tried = 0; tried < domains.size(); tried++) {
      String domain = domains.get(Math.floorMod(httpTurn.getAndIncrement(), domains.size()));
      if (skipDomain.test(domain)) {
        continue;
      }
      Optional<CrawlUrl> next = pop(HTTP_PENDING_PREFIX + domain);
      if (next.isPresent()) {
        return next;
      }
    }
    return Optional.empty();
  }

  private Optional<CrawlUrl> pop(String key) {
    Set<ZSetOperations.TypedTuple<String>> result = redisTemplate.opsForZSet().popMin(key, 1);

    if (result == null || result.isEmpty()) {
      return Optional.empty();
    }

    ZSetOperations.TypedTuple<String> tuple = result.iterator().next();

    log.debug("(pop) url: {}", tuple.getValue());

    return Optional.of(
        new CrawlUrl(
            tuple.getValue(),
            Objects.requireNonNull(tuple.getScore()).intValue()
        )
    );
  }

  @Override
  public long size() {
    Long size = redisTemplate.opsForZSet().zCard(PENDING_KEY);
    return size != null ? size : 0;
  }

  @Override
  public long sizeHttp() {
    long total = 0;
    for (String domain : properties.httpDomains()) {
      Long size = redisTemplate.opsForZSet().zCard(HTTP_PENDING_PREFIX + domain);
      total += size != null ? size : 0;
    }
    return total;
  }

  @Override
  public boolean pushRecrawl(String url) {
    log.debug("(pushRecrawl) push url to redis: {}", url);

    Boolean added = redisTemplate.opsForZSet().add(RECRAWL_KEY, url, System.currentTimeMillis());

    return Boolean.TRUE.equals(added);
  }

  @Override
  public Optional<String> popRecrawl() {
    Set<ZSetOperations.TypedTuple<String>> result = redisTemplate.opsForZSet().popMin(RECRAWL_KEY, 1);

    if (result == null || result.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(result.iterator().next().getValue());
  }

  @Override
  public long sizeRecrawl() {
    Long size = redisTemplate.opsForZSet().zCard(RECRAWL_KEY);
    return size != null ? size : 0;
  }
}
