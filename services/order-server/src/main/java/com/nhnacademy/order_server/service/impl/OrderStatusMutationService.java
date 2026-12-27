package com.nhnacademy.order_server.service.impl;

import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.exception.OrderErrorCode;
import com.nhnacademy.order_server.exception.OrderException;
import com.nhnacademy.order_server.repository.CompensationTaskRepository;
import com.nhnacademy.order_server.repository.OrderRepository;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OrderStatusMutationService {

    private final OrderRepository orderRepository;
    private final CompensationTaskRepository compensationTaskRepository;

    @Transactional
    public void markPaymentSuccess(Long orderId, String paymentKey, Integer expectedPaymentAmount) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));

        if (order.getDeliveryStatus() != DeliveryStatus.PAYMENT_WAITING) {
            return;
        }

        if (!Objects.equals(order.getPaymentAmount(), expectedPaymentAmount)) {
            throw new OrderException(OrderErrorCode.INVALID_REQUEST);
        }

        order.updateStatus(DeliveryStatus.PREPARING);
        order.setPaymentKey(paymentKey);
    }

    @Transactional
    public void markCanceled(Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));

        if (order.getDeliveryStatus() == DeliveryStatus.CANCELED) {
            return;
        }

        order.updateStatus(DeliveryStatus.CANCELED);
    }

    /** 상태 변경과 보낼 적립 작업을 한 트랜잭션에 저장한다. 발행은 커밋 뒤 호출한 쪽이 한다. */
    @Transactional
    public Optional<CompensationTask> markPurchaseConfirmed(Long orderId) {
        Order order = orderRepository.findById(orderId)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));

        if (order.getDeliveryStatus() == DeliveryStatus.PURCHASE_CONFIRMED ||
                order.getDeliveryStatus() == DeliveryStatus.CANCELED ||
                order.getDeliveryStatus() == DeliveryStatus.RETURN_COMPLETED) {
            throw new OrderException(OrderErrorCode.ALREADY_PROCESSED);
        }

        if (order.getDelivery() != null && order.getDelivery().getActualCompletionDate() == null) {
            order.getDelivery().completeDelivery();
        }

        order.updateStatus(DeliveryStatus.PURCHASE_CONFIRMED);

        if (order.getUserId() == null || order.getPaymentAmount() == null) {
            return Optional.empty();
        }

        // 반품이 거절되면 같은 주문을 다시 구매 확정할 수 있다. 적립 작업은 처음 한 번만 남긴다.
        if (compensationTaskRepository.existsByOrderKeyAndType(order.getOrderKey(), CompensationTask.Type.POINT_EARN)) {
            return Optional.empty();
        }

        return Optional.of(compensationTaskRepository.save(CompensationTask.pointEarn(order.getOrderKey(),
                order.getId(), order.getUserId(), order.getPaymentAmount().longValue(), LocalDateTime.now())));
    }
}
