package com.nhnacademy.order_server.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.CartClient;
import com.nhnacademy.order_server.adapter.CouponClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.dto.request.OrderStatusUpdateRequest;
import com.nhnacademy.order_server.dto.request.PointEarnRequest;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.repository.OrderRepository;
import com.nhnacademy.order_server.service.AdminOrderService;
import com.nhnacademy.order_server.service.OrderService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

/** 구매 확정이 커밋된 뒤 발행이 실패하거나 서버가 죽어도 적립 메시지가 남는지 실제 트랜잭션(H2)으로 확인한다. */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:point-earn-outbox;DB_CLOSE_DELAY=-1",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class PointEarnOutboxTest {

    private enum Broker { UP, DOWN, NACK, NO_QUEUE }

    @MockitoBean private BookClient bookClient;
    @MockitoBean private CouponClient couponClient;
    @MockitoBean private MemberClient memberClient;
    @MockitoBean private CartClient cartClient;
    @MockitoBean private RabbitTemplate rabbitTemplate;

    @Autowired private OrderService orderService;
    @Autowired private AdminOrderService adminOrderService;
    @Autowired private OrderStatusMutationService orderStatusMutationService;
    @Autowired private CompensationService compensationService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private JdbcTemplate jdbc;

    private final List<PointEarnRequest> delivered = new ArrayList<>();
    private Broker broker = Broker.UP;

    @BeforeEach
    void setUp() {
        jdbc.update("delete from compensation_task");
        // 수정 전후 코드가 부르는 convertAndSend 형태가 달라 둘 다 받는다.
        doAnswer(this::publish).when(rabbitTemplate).convertAndSend(any(String.class), any(Object.class));
        doAnswer(this::publish).when(rabbitTemplate)
                .convertAndSend(any(String.class), any(String.class), any(Object.class), any(CorrelationData.class));
    }

    @Test
    @DisplayName("발행에 실패해도 구매 확정은 성공하고, 브로커가 살아나면 다시 보낸다")
    void resendsAfterPublishFailure() {
        Long orderId = newOrder();
        broker = Broker.DOWN;

        Throwable thrown = catchThrowable(() -> orderService.purchaseConfirm(orderId));
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.PURCHASE_CONFIRMED);

        broker = Broker.UP;
        retryLater();
        assertEarnedOnce(orderId);
        assertThat(thrown).isNull();
    }

    @Test
    @DisplayName("상태 저장 뒤 발행 전에 서버가 죽어도 스케줄러가 보낸다")
    void resendsAfterCrashBeforePublish() {
        Long orderId = newOrder();
        // 커밋까지만 실행하고 발행 코드는 부르지 않는다.
        orderStatusMutationService.markPurchaseConfirmed(orderId);

        retryLater();
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("브로커가 거부하거나 큐가 없어 버려진 메시지는 보낸 것으로 치지 않는다")
    void retriesUntilBrokerAcceptsMessage() {
        Long orderId = newOrder();
        broker = Broker.NACK;
        orderService.purchaseConfirm(orderId);

        broker = Broker.NO_QUEUE;
        retryLater();
        assertThat(delivered).isEmpty();

        broker = Broker.UP;
        retryLater();
        retryLater();
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("브로커가 오래 멈춰 10번 넘게 실패해도 포기하지 않는다")
    void neverGivesUp() {
        Long orderId = newOrder();
        broker = Broker.DOWN;
        orderService.purchaseConfirm(orderId);
        for (int i = 0; i < 12; i++) {
            retryLater();
        }

        broker = Broker.UP;
        retryLater();
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("반품 거절 뒤 다시 구매 확정해도 적립 메시지는 한 번만 보낸다")
    void confirmsAgainAfterRejectedReturn() {
        Long orderId = newOrder();
        orderService.purchaseConfirm(orderId);
        jdbc.update("update orders set dlv_stat = 'DELIVERY_COMPLETED' where order_id = ?", orderId);

        orderService.purchaseConfirm(orderId);

        assertThat(status(orderId)).isEqualTo(DeliveryStatus.PURCHASE_CONFIRMED);
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("발행이 밀린 사이 반품이 끝난 주문에는 적립 메시지를 보내지 않는다")
    void skipsReturnedOrder() {
        Long orderId = newOrder();
        broker = Broker.DOWN;
        orderService.purchaseConfirm(orderId);
        jdbc.update("update orders set dlv_stat = 'RETURN_COMPLETED' where order_id = ?", orderId);

        broker = Broker.UP;
        retryLater();
        assertThat(delivered).isEmpty();
    }

    @Test
    @DisplayName("관리자가 구매 확정해도 스케줄러가 적립 메시지를 한 번 보낸다")
    void sendsWhenAdminConfirms() {
        Long orderId = newOrder();

        adminConfirm(orderId);

        assertThat(status(orderId)).isEqualTo(DeliveryStatus.PURCHASE_CONFIRMED);
        retryLater();
        retryLater();
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("반품 거절 뒤 관리자가 다시 구매 확정해도 적립 메시지는 한 번만 보낸다")
    void sendsOnceWhenAdminConfirmsAgain() {
        Long orderId = newOrder();
        orderService.purchaseConfirm(orderId);
        jdbc.update("update orders set dlv_stat = 'DELIVERY_COMPLETED' where order_id = ?", orderId);

        adminConfirm(orderId);

        assertThat(status(orderId)).isEqualTo(DeliveryStatus.PURCHASE_CONFIRMED);
        retryLater();
        assertEarnedOnce(orderId);
    }

    @Test
    @DisplayName("발행 전에 취소된 주문에는 적립 메시지를 보내지 않는다")
    void skipsCanceledOrder() {
        Long orderId = newOrder();
        adminConfirm(orderId);
        orderStatusMutationService.markCanceled(orderId);

        retryLater();
        assertThat(delivered).isEmpty();
    }

    private void adminConfirm(Long orderId) {
        OrderStatusUpdateRequest request = new OrderStatusUpdateRequest();
        ReflectionTestUtils.setField(request, "status", "PURCHASE_CONFIRMED");
        adminOrderService.updateOrderStatus(orderId, request);
    }

    private Object publish(InvocationOnMock call) {
        if (broker == Broker.DOWN) {
            throw new AmqpConnectException(new java.net.ConnectException("broker down"));
        }
        Object[] args = call.getArguments();
        if (args[args.length - 1] instanceof CorrelationData correlation) {
            if (broker == Broker.NO_QUEUE) {
                correlation.setReturned(new ReturnedMessage(Mockito.mock(Message.class), 312, "NO_ROUTE", "", "point-queue"));
            }
            correlation.getFuture().complete(new CorrelationData.Confirm(broker != Broker.NACK, null));
        }
        if (broker == Broker.UP) {
            delivered.add((PointEarnRequest) (args.length == 2 ? args[1] : args[2]));
        }
        return null;
    }

    private void retryLater() {
        jdbc.update("update compensation_task set next_attempt_at = ?", LocalDateTime.now().minusMinutes(1));
        compensationService.retryPending();
    }

    private void assertEarnedOnce(Long orderId) {
        assertThat(delivered).singleElement().satisfies(message -> {
            assertThat(message.getOrderId()).isEqualTo(orderId);
            assertThat(message.getMemberId()).isEqualTo(7L);
            assertThat(message.getPureAmount()).isEqualTo(50_000);
            assertThat(message.getEventType()).isEqualTo("EARN_ORDER");
        });
    }

    private DeliveryStatus status(Long orderId) {
        return orderRepository.findById(orderId).orElseThrow().getDeliveryStatus();
    }

    private Long newOrder() {
        return orderRepository.save(Order.builder().orderKey(UUID.randomUUID().toString()).isMember(true).userId(7L)
                .receiverName("tester").receiverAddress("서울").orderDate(LocalDateTime.now())
                .deliveryStatus(DeliveryStatus.DELIVERY_COMPLETED).paymentAmount(50_000).productAmount(50_000)
                .wrappingFee(0).deliveryFee(0).build()).getId();
    }
}
