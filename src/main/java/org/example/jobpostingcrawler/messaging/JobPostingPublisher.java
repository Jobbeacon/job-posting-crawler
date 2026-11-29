package org.example.jobpostingcrawler.messaging;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.config.CrawlerProperties;
import org.example.jobpostingcrawler.model.JobPosting;
import org.example.jobpostingcrawler.model.JobRemoved;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Slf4j
@Component
@RequiredArgsConstructor
public class JobPostingPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final CrawlerProperties crawlerProperties;

    @Value("${crawler.recrawl.removed-exchange}")
    private String removedExchange;

    @Value("${crawler.recrawl.removed-routing-key}")
    private String removedRoutingKey;

    public void push(JobPosting jobPosting) {
        jobPosting.setCrawledAt(LocalDateTime.now());
        CrawlerProperties.RabbitProperties rabbit = crawlerProperties.rabbitmq();
        rabbitTemplate.convertAndSend(rabbit.exchange(), rabbit.routingKey(), jobPosting);
        log.info("Pushed job posting to RabbitMQ: {}", jobPosting.getUrl());
    }

    /** A recrawl confirmed this url no longer has a posting (see CrawlWorker.handleRecrawl). */
    public void pushRemoved(String url) {
        rabbitTemplate.convertAndSend(removedExchange, removedRoutingKey, new JobRemoved(url, LocalDateTime.now()));
        log.info("Pushed job removed to RabbitMQ: {}", url);
    }
}
