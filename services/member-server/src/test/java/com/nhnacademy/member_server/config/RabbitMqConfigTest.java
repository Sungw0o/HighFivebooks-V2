package com.nhnacademy.member_server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.rabbitmq.client.Channel;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.aop.Advice;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RabbitMqConfigTest {
    private final RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
    private final AtomicInteger attempts = new AtomicInteger();
    private final Message message = new Message("{}".getBytes());

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RabbitMqConfig.class)
            .withBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class))
            .withBean(RabbitTemplate.class, () -> rabbitTemplate)
            .withPropertyValues("spring.rabbitmq.listener.simple.retry.initial-interval=1");

    @Test
    @DisplayName("point-queue는 기존 인자를 유지하고 DLQ를 따로 만든다")
    void queuesAreCreated() {
        contextRunner.run(context -> {
            Queue pointQueue = context.getBean("pointQueue", Queue.class);
            assertThat(pointQueue.getName()).isEqualTo("point-queue");
            assertThat(pointQueue.isDurable()).isTrue();
            assertThat(pointQueue.getArguments()).isEmpty();
            assertThat(context.getBean("pointDeadLetterQueue", Queue.class).isDurable()).isTrue();
            assertThat(context).hasSingleBean(Jackson2JsonMessageConverter.class);
        });
    }

    @Test
    @DisplayName("일시 오류는 재시도로 처리하고 DLQ로 보내지 않는다")
    void transientFailureIsRetried() {
        contextRunner.run(context -> {
            listenerFailing(context.getBean(SimpleRabbitListenerContainerFactory.class), 2)
                    .invokeListener(null, message);
            assertThat(attempts).hasValue(3);
            verify(rabbitTemplate, never()).send(any(), any(), any(Message.class));
        });
    }

    @Test
    @DisplayName("3번 모두 실패하면 DLQ로 옮긴다")
    void exhaustedMessageMovesToDeadLetterQueue() {
        contextRunner.run(context -> {
            listenerFailing(context.getBean(SimpleRabbitListenerContainerFactory.class), Integer.MAX_VALUE)
                    .invokeListener(null, message);
            assertThat(attempts).hasValue(3);
            verify(rabbitTemplate).send(eq(""), eq(RabbitMqConfig.POINT_DEAD_LETTER_QUEUE), any(Message.class));
        });
    }

    @Test
    @DisplayName("DLQ로 옮기지 못하면 예외를 던져 원본을 확인 처리하지 않는다")
    void republishFailureIsPropagated() {
        doThrow(new AmqpConnectException(new RuntimeException("broker down")))
                .when(rabbitTemplate).send(any(), any(), any(Message.class));
        contextRunner.run(context -> assertThatThrownBy(() ->
                listenerFailing(context.getBean(SimpleRabbitListenerContainerFactory.class), Integer.MAX_VALUE)
                        .invokeListener(null, message)).isInstanceOf(AmqpConnectException.class));
    }

    // 리스너 컨테이너가 재시도 어드바이스를 거는 호출과 같은 모양이다.
    interface Invocation {
        void invokeListener(Channel channel, Object message);
    }

    private Invocation listenerFailing(SimpleRabbitListenerContainerFactory factory, int failures) {
        ProxyFactory proxy = new ProxyFactory((Invocation) (channel, received) -> {
            if (attempts.incrementAndGet() <= failures) {
                throw new IllegalStateException("처리 실패");
            }
        });
        for (Advice advice : factory.getAdviceChain()) {
            proxy.addAdvice(advice);
        }
        return (Invocation) proxy.getProxy();
    }
}
