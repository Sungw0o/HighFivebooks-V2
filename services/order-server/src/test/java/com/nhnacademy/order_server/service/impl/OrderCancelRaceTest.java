package com.nhnacademy.order_server.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.CartClient;
import com.nhnacademy.order_server.adapter.CouponClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.adapter.PaymentClient;
import com.nhnacademy.order_server.dto.request.OrderStatusUpdateRequest;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.OrderItem;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.repository.OrderRepository;
import com.nhnacademy.order_server.service.AdminOrderService;
import com.nhnacademy.order_server.service.OrderService;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 취소와 배송 시작이 겹쳐도 환불한 주문이 배송되거나 배송한 주문이 환불되지 않는지 실제 트랜잭션(H2)으로 확인한다. */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:order-cancel-race;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class OrderCancelRaceTest {

    @MockitoBean private BookClient bookClient;
    @MockitoBean private CouponClient couponClient;
    @MockitoBean private MemberClient memberClient;
    @MockitoBean private CartClient cartClient;
    @MockitoBean private PaymentClient paymentClient;
    @MockitoBean private RabbitTemplate rabbitTemplate;

    @Autowired private OrderService orderService;
    @Autowired private AdminOrderService adminOrderService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("환불하는 동안에는 배송 시작과 구매 확정을 거절하고 취소를 끝낸다")
    void rejectsShippingWhileCanceling() {
        Long orderId = newOrder(DeliveryStatus.PREPARING);
        AtomicReference<Throwable> shipping = new AtomicReference<>();
        AtomicReference<Throwable> confirming = new AtomicReference<>();
        willAnswer(invocation -> {
            shipping.set(catchThrowable(() -> ship(orderId)));
            confirming.set(catchThrowable(() -> orderService.purchaseConfirm(orderId)));
            return null;
        }).given(paymentClient).cancelPayment(any(), any());

        orderService.cancelOrder(orderId);

        assertThat(shipping.get()).isNotNull();
        assertThat(confirming.get()).isNotNull();
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.CANCELED);
    }

    @Test
    @DisplayName("배송 시작이 먼저 저장되면 취소는 환불하지 않고 거절한다")
    void rejectsCancelWhenShippingWins() throws Exception {
        Long orderId = newOrder(DeliveryStatus.PREPARING);
        AtomicReference<CompletableFuture<Throwable>> cancel = new AtomicReference<>();

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            ship(orderId);
            orderRepository.flush();
            cancel.set(CompletableFuture.supplyAsync(() -> catchThrowable(() -> orderService.cancelOrder(orderId))));
            // 커밋 전에 취소가 주문을 읽을 시간을 준다. 늦게 읽어도 결과는 같다.
            catchThrowable(() -> cancel.get().get(1, TimeUnit.SECONDS));
        });

        assertThat(cancel.get().get(15, TimeUnit.SECONDS)).isNotNull();
        verify(paymentClient, never()).cancelPayment(any(), any());
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.DELIVERING);
    }

    @Test
    @DisplayName("취소가 끝난 주문은 배송을 시작할 수 없다")
    void rejectsShippingCanceledOrder() {
        Long orderId = newOrder(DeliveryStatus.PREPARING);
        orderService.cancelOrder(orderId);

        assertThat(catchThrowable(() -> ship(orderId))).isNotNull();
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.CANCELED);
    }

    @Test
    @DisplayName("환불 결과를 모르면 배송을 막아 두고, 다시 취소하면 끝낸다")
    void keepsShippingBlockedUntilCancelIsRetried() {
        Long orderId = newOrder(DeliveryStatus.PREPARING);
        willThrow(new RuntimeException("Read timed out")).willDoNothing()
                .given(paymentClient).cancelPayment(any(), any());

        assertThat(catchThrowable(() -> orderService.cancelOrder(orderId))).hasMessage("Read timed out");
        assertThat(catchThrowable(() -> ship(orderId))).isNotNull();
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.PREPARING);

        orderService.cancelOrder(orderId);
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.CANCELED);
    }

    @Test
    @DisplayName("결제 전 취소가 실패하면 표시를 지워, 결제한 뒤 배송할 수 있다")
    void releasesUnpaidOrderAfterFailure() {
        Long orderId = newOrder(DeliveryStatus.PAYMENT_WAITING);
        willThrow(new RuntimeException("book down")).given(bookClient).releaseHeldStock(any(), any());

        assertThat(catchThrowable(() -> orderService.cancelOrder(orderId))).hasMessage("book down");

        ship(orderId);
        assertThat(status(orderId)).isEqualTo(DeliveryStatus.DELIVERING);
    }

    private void ship(Long orderId) {
        OrderStatusUpdateRequest request = new OrderStatusUpdateRequest();
        ReflectionTestUtils.setField(request, "status", "DELIVERING");
        ReflectionTestUtils.setField(request, "trackingNumber", "123");
        adminOrderService.updateOrderStatus(orderId, request);
    }

    private DeliveryStatus status(Long orderId) {
        return orderRepository.findById(orderId).orElseThrow().getDeliveryStatus();
    }

    private Long newOrder(DeliveryStatus status) {
        Order order = Order.builder().orderKey(UUID.randomUUID().toString()).isMember(true).userId(7L)
                .receiverName("tester").receiverAddress("서울").orderDate(LocalDateTime.now())
                .deliveryStatus(status).paymentKey("pg-key").paymentAmount(50_000).productAmount(50_000)
                .wrappingFee(0).deliveryFee(0).build();
        order.addOrderItem(OrderItem.builder().bookId(1L).bookTitle("책").quantity(1).unitPrice(50_000).build());
        return orderRepository.save(order).getId();
    }
}
