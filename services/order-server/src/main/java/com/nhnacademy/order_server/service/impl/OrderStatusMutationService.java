package com.nhnacademy.order_server.service.impl;

import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.exception.OrderErrorCode;
import com.nhnacademy.order_server.exception.OrderException;
import com.nhnacademy.order_server.repository.CompensationTaskRepository;
import com.nhnacademy.order_server.repository.OrderRepository;
import java.time.LocalDateTime;
import java.util.List;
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
        Order order = orderRepository.findByIdForUpdate(orderId)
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

    /**
     * 외부 환불을 부르기 전에 취소 처리 중으로 표시한다. 이후 배송 시작과 구매 확정은 거절된다.
     *
     * @return 이미 취소가 끝난 주문이면 false
     */
    @Transactional
    public boolean beginCancel(Long orderId, DeliveryStatus expectedStatus) {
        if (orderRepository.markCancelInProgress(orderId, expectedStatus) == 1) {
            return true;
        }
        if (orderRepository.existsByIdAndDeliveryStatusIn(orderId, List.of(DeliveryStatus.CANCELED))) {
            return false;
        }
        throw new OrderException(OrderErrorCode.CANNOT_CANCEL_ORDER);
    }

    /**
     * 취소가 실패했을 때 부른다. 결제 전 주문만 표시를 지운다.
     * 결제한 주문은 환불이 이미 됐을 수 있어, 다시 취소해 끝낼 때까지 배송을 막아 둔다.
     */
    @Transactional
    public void cancelFailed(Long orderId) {
        orderRepository.clearUnpaidCancelInProgress(orderId);
    }

    @Transactional
    public void markCanceled(Long orderId) {
        if (orderRepository.markCanceled(orderId) == 0) {
            throw new OrderException(OrderErrorCode.ORDER_NOT_FOUND);
        }
    }

    /** 상태 변경과 보낼 적립 작업을 한 트랜잭션에 저장한다. 발행은 커밋 뒤 호출한 쪽이 한다. */
    @Transactional
    public Optional<CompensationTask> markPurchaseConfirmed(Long orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));

        if (order.isCancelInProgress()) {
            throw new OrderException(OrderErrorCode.CANCEL_IN_PROGRESS);
        }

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
