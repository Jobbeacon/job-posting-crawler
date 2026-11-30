package org.example.jobpostingcrawler.scheduler.service;

import org.example.jobpostingcrawler.model.CrawlUrl;

import java.util.Collection;
import java.util.Optional;

public interface CrawlQueueService {

  boolean push(CrawlUrl url);

  long pushAll(Collection<CrawlUrl> urls);

  Optional<CrawlUrl> pop();

  long size();

  /** A url the backend already knows about and wants fetched again, separate from the discovery frontier above. */
  boolean pushRecrawl(String url);

  Optional<String> popRecrawl();

  long sizeRecrawl();
}
