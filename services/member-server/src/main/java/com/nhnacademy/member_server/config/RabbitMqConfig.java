package com.nhnacademy.member_server.config;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecoverer;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitMqConfig {
    public static final String POINT_QUEUE = "point-queue";
    public static final String POINT_DEAD_LETTER_QUEUE = "high-five-point-dead-letter-queue";

    // 이미 운영에 있고 book-server도 같은 인자로 선언한다.
    // x-dead-letter-* 인자를 붙이면 재선언이 PRECONDITION_FAILED로 실패하므로 인자를 바꾸지 않는다.
    @Bean
    public Queue pointQueue() {
        return new Queue(POINT_QUEUE, true);
    }

    @Bean
    public Queue pointDeadLetterQueue() {
        return new Queue(POINT_DEAD_LETTER_QUEUE, true);
    }

    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            ConnectionFactory connectionFactory,
            MessageConverter messageConverter,
            RabbitTemplate rabbitTemplate,
            @Value("${spring.rabbitmq.listener.simple.auto-startup:true}") boolean autoStartup,
            @Value("${spring.rabbitmq.listener.simple.retry.max-attempts:3}") int maxAttempts,
            @Value("${spring.rabbitmq.listener.simple.retry.initial-interval:1000}") long initialInterval,
            @Value("${spring.rabbitmq.listener.simple.retry.multiplier:2.0}") double multiplier,
            @Value("${spring.rabbitmq.listener.simple.retry.max-interval:10000}") long maxInterval
    ) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter);
        factory.setAutoStartup(autoStartup);
        factory.setAcknowledgeMode(AcknowledgeMode.AUTO);
        // 큐 인자 대신 소비자가 직접 DLQ로 옮긴다. 옮기기가 실패하면 원본 메시지는 큐로 되돌아간다.
        factory.setAdviceChain(RetryInterceptorBuilder.stateless()
                .maxAttempts(maxAttempts)
                .backOffOptions(initialInterval, multiplier, maxInterval)
                .recoverer(new RepublishMessageRecoverer(rabbitTemplate, "", POINT_DEAD_LETTER_QUEUE))
                .build());
        return factory;
    }
}
