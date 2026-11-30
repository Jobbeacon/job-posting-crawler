package org.example.jobpostingcrawler.messaging;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.jobpostingcrawler.model.RecrawlRequest;
import org.example.jobpostingcrawler.scheduler.service.CrawlQueueService;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/** Hands a url the backend wants re-fetched to CrawlWorker, through its own queue (see CrawlQueueService.pushRecrawl). */
@Slf4j
@Component
@RequiredArgsConstructor
public class RecrawlRequestListener {

    private final CrawlQueueService queueService;

    @RabbitListener(queues = "${crawler.recrawl.request-queue}")
    public void handleRecrawlRequest(RecrawlRequest request) {
        log.debug("(handleRecrawlRequest) url={}", request.getUrl());
        queueService.pushRecrawl(request.getUrl());
    }
}
