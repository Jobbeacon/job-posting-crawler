package org.example.jobpostingcrawler.config;

import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@RequiredArgsConstructor
public class RabbitMqConfig {

    private final CrawlerProperties crawlerProperties;

    @Value("${crawler.recrawl.request-queue}")
    private String recrawlRequestQueueName;

    @Value("${crawler.recrawl.removed-exchange}")
    private String removedExchangeName;

    @Value("${crawler.recrawl.removed-queue}")
    private String removedQueueName;

    @Value("${crawler.recrawl.removed-routing-key}")
    private String removedRoutingKey;

    @Bean
    public TopicExchange jobPostingExchange() {
        return new TopicExchange(crawlerProperties.rabbitmq().exchange());
    }

    @Bean
    public Queue jobPostingQueue() {
        return new Queue(crawlerProperties.rabbitmq().queue(), true);
    }

    @Bean
    public Binding jobPostingBinding(Queue jobPostingQueue, TopicExchange jobPostingExchange) {
        return BindingBuilder.bind(jobPostingQueue)
                .to(jobPostingExchange)
                .with(crawlerProperties.rabbitmq().routingKey());
    }

    /** The backend is the producer here (its own RabbitMQConfiguration declares the exchange and binding). */
    @Bean
    public Queue recrawlRequestQueue() {
        return new Queue(recrawlRequestQueueName, true);
    }

    @Bean
    public TopicExchange jobRemovedExchange() {
        return new TopicExchange(removedExchangeName);
    }

    @Bean
    public Queue jobRemovedQueue() {
        return new Queue(removedQueueName, true);
    }

    @Bean
    public Binding jobRemovedBinding(Queue jobRemovedQueue, TopicExchange jobRemovedExchange) {
        return BindingBuilder.bind(jobRemovedQueue)
                .to(jobRemovedExchange)
                .with(removedRoutingKey);
    }

    @Bean
    public JacksonJsonMessageConverter jacksonJsonMessageConverter() {
        return new JacksonJsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory,
                                         JacksonJsonMessageConverter jacksonJsonMessageConverter) {
        RabbitTemplate rabbitTemplate = new RabbitTemplate(connectionFactory);
        rabbitTemplate.setMessageConverter(jacksonJsonMessageConverter);
        return rabbitTemplate;
    }
}
