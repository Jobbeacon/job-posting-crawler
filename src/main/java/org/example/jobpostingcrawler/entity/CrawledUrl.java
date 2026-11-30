package org.example.jobpostingcrawler.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "crawled_url")
public class CrawledUrl {
    @Id
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "url")
    private String url;

    @Column(name = "url_hash")
    private String urlHash;

    @Column(name = "expired_at")
    private Instant expiredAt;

    @Column(name = "crawled_at")
    private Instant crawledAt;

    /** Fingerprint of the posting's own content as of the last successful fetch; what a recrawl compares against. */
    @Column(name = "content_hash")
    private String contentHash;

    /** Fetches in a row that found no posting here; reset on any successful fetch, read by JOB_REMOVED reporting. */
    @Column(name = "consecutive_miss_count")
    @Builder.Default
    private int consecutiveMissCount = 0;
}
