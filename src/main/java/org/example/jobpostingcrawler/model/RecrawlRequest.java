package org.example.jobpostingcrawler.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** Asks for a posting already on file to be fetched again, to notice an edit or an early removal. Sent by the backend. */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class RecrawlRequest {
    private String url;
}
