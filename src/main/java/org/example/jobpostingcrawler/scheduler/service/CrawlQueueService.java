package org.example.jobpostingcrawler.scheduler.service;

import org.example.jobpostingcrawler.model.CrawlUrl;

import java.util.Collection;
import java.util.Optional;
import java.util.function.Predicate;

public interface CrawlQueueService {

  boolean push(CrawlUrl url);

  long pushAll(Collection<CrawlUrl> urls);

  Optional<CrawlUrl> pop();

  /**
   * Same as {@link #pop()} for the sources read with plain HTTP. Each has its own queue and they take turns, so a
   * slow or large one does not hold up the others.
   *
   * @param skipDomain domains whose URLs stay in the queue for now
   */
  Optional<CrawlUrl> popHttp(Predicate<String> skipDomain);

  /**
   * Queues many URLs at one depth in random order. URLs of equal score come out alphabetically, i.e. one whole site
   * after the other; mixing the sites lets the workers use the delay of one to fetch another.
   */
  void pushShuffled(Collection<String> urls, int depth);

  long size();

  long sizeHttp();

  /** A url the backend already knows about and wants fetched again, separate from the discovery frontier above. */
  boolean pushRecrawl(String url);

  Optional<String> popRecrawl();

  long sizeRecrawl();
}
