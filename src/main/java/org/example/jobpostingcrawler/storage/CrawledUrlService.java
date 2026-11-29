package org.example.jobpostingcrawler.storage;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Consumer;

public interface CrawledUrlService {

    void save(String url, String contentHash, LocalDateTime expiredDate);

    boolean exists(String url);

    /** Hands every crawled url to {@code consumer}, in batches. */
    void forEachBatch(int batchSize, Consumer<List<String>> consumer);

    /**
     * Records a recrawl that found the posting. Resets the miss streak either way, and returns whether the content
     * differs from what was on file (or nothing was on file yet) — the signal to publish an update.
     */
    boolean recordRecrawlSuccess(String url, String contentHash, LocalDateTime expiredDate);

    /** Records a recrawl that found nothing at the url. Returns the new length of the miss streak. */
    int recordRecrawlMiss(String url);
}
