package com.nhnacademy.order_server.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.CartClient;
import com.nhnacademy.order_server.adapter.CouponClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.entity.Delivery;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.OrderItem;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.repository.OrderRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 주문 상세 조회, 취소, 구매 확정, 반품은 X-USER-ID가 주문한 회원일 때만 되는지 실제 DB(H2)로 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:order-owner-check;DB_CLOSE_DELAY=-1",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
class OrderOwnerCheckTest {

    private static final Long OWNER = 7L;
    private static final Long STRANGER = 8L;

    @MockitoBean private BookClient bookClient;
    @MockitoBean private CouponClient couponClient;
    @MockitoBean private MemberClient memberClient;
    @MockitoBean private CartClient cartClient;
    @MockitoBean private RabbitTemplate rabbitTemplate;

    @Autowired private MockMvc mockMvc;
    @Autowired private OrderRepository orderRepository;

    @ParameterizedTest
    @ValueSource(strings = {"detail", "cancel", "confirm"})
    @DisplayName("다른 회원의 주문은 없는 주문처럼 404로 거절하고 상태를 바꾸지 않는다")
    void rejectsStranger(String action) throws Exception {
        Long orderId = newOrder(OWNER);

        mockMvc.perform(request(action, orderId).header("X-USER-ID", STRANGER)).andExpect(status().isNotFound());

        assertThat(statusOf(orderId)).isEqualTo(DeliveryStatus.PAYMENT_WAITING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"detail", "cancel", "confirm"})
    @DisplayName("비회원 주문은 회원 번호로 접근할 수 없다")
    void rejectsGuestOrder(String action) throws Exception {
        Long orderId = newOrder(null);

        mockMvc.perform(request(action, orderId).header("X-USER-ID", STRANGER)).andExpect(status().isNotFound());

        assertThat(statusOf(orderId)).isEqualTo(DeliveryStatus.PAYMENT_WAITING);
    }

    @ParameterizedTest
    @ValueSource(strings = {"detail", "cancel", "confirm"})
    @DisplayName("회원 번호가 없으면 400으로 거절하고 상태를 바꾸지 않는다")
    void rejectsMissingUser(String action) throws Exception {
        Long orderId = newOrder(OWNER);

        mockMvc.perform(request(action, orderId)).andExpect(status().isBadRequest());

        assertThat(statusOf(orderId)).isEqualTo(DeliveryStatus.PAYMENT_WAITING);
    }

    @Test
    @DisplayName("주문한 회원은 조회, 취소, 구매 확정을 할 수 있다")
    void allowsOwner() throws Exception {
        Long canceled = newOrder(OWNER);
        mockMvc.perform(request("detail", canceled).header("X-USER-ID", OWNER)).andExpect(status().isOk());
        mockMvc.perform(request("cancel", canceled).header("X-USER-ID", OWNER)).andExpect(status().isOk());
        assertThat(statusOf(canceled)).isEqualTo(DeliveryStatus.CANCELED);

        Long confirmed = newOrder(OWNER);
        mockMvc.perform(request("confirm", confirmed).header("X-USER-ID", OWNER)).andExpect(status().isOk());
        assertThat(statusOf(confirmed)).isEqualTo(DeliveryStatus.PURCHASE_CONFIRMED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"eligibility", "return"})
    @DisplayName("반품 조회와 신청도 주문한 회원만 할 수 있다")
    void returnsAreOwnerOnly(String action) throws Exception {
        Long orderId = newDeliveredOrder(OWNER);
        Long guestOrderId = newDeliveredOrder(null);

        mockMvc.perform(returnRequest(action, orderId).header("X-USER-ID", STRANGER)).andExpect(status().isNotFound());
        mockMvc.perform(returnRequest(action, guestOrderId).header("X-USER-ID", STRANGER))
                .andExpect(status().isNotFound());
        mockMvc.perform(returnRequest(action, orderId)).andExpect(status().isBadRequest());
        assertThat(statusOf(orderId)).isEqualTo(DeliveryStatus.DELIVERY_COMPLETED);
        assertThat(statusOf(guestOrderId)).isEqualTo(DeliveryStatus.DELIVERY_COMPLETED);

        mockMvc.perform(returnRequest(action, orderId).header("X-USER-ID", OWNER)).andExpect(status().isOk());
        assertThat(statusOf(orderId)).isEqualTo("return".equals(action)
                ? DeliveryStatus.RETURN_REQUESTED : DeliveryStatus.DELIVERY_COMPLETED);
    }

    private MockHttpServletRequestBuilder returnRequest(String action, Long orderId) {
        return "eligibility".equals(action)
                ? get("/api/orders/{orderId}/returns/eligibility", orderId)
                : post("/api/orders/{orderId}/returns", orderId).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"returnReason\":\"PRODUCT_DEFECT\"}");
    }

    private MockHttpServletRequestBuilder request(String action, Long orderId) {
        return "detail".equals(action)
                ? get("/api/orders/{orderId}", orderId)
                : post("/api/orders/{orderId}/" + action, orderId);
    }

    private DeliveryStatus statusOf(Long orderId) {
        return orderRepository.findById(orderId).orElseThrow().getDeliveryStatus();
    }

    private Long newOrder(Long userId) {
        return orderRepository.save(order(userId, DeliveryStatus.PAYMENT_WAITING)).getId();
    }

    private Long newDeliveredOrder(Long userId) {
        Order order = order(userId, DeliveryStatus.DELIVERY_COMPLETED);
        ReflectionTestUtils.setField(order, "delivery", Delivery.builder().order(order)
                .requestDeliveryDate(LocalDate.now()).estimatedDeliveryDate(LocalDate.now())
                .actualShipDate(LocalDateTime.now().minusDays(2)).actualCompletionDate(LocalDateTime.now().minusDays(1))
                .build());
        return orderRepository.save(order).getId();
    }

    private Order order(Long userId, DeliveryStatus status) {
        Order order = Order.builder().orderKey(UUID.randomUUID().toString()).isMember(userId != null).userId(userId)
                .receiverName("tester").receiverAddress("서울").orderDate(LocalDateTime.now())
                .deliveryStatus(status).paymentAmount(50_000).productAmount(50_000)
                .wrappingFee(0).deliveryFee(0).build();
        order.addOrderItem(OrderItem.builder().bookId(1L).bookTitle("책").quantity(1).unitPrice(50_000).build());
        return order;
    }
}
