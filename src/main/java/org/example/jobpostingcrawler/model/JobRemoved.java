package org.example.jobpostingcrawler.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** A recrawl confirmed this posting is gone from its source (repeated 404 / no longer a job page), sent to the backend. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class JobRemoved {
    private String url;
    private LocalDateTime removedAt;
}
