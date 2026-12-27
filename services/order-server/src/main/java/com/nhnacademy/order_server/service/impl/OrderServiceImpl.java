package com.nhnacademy.order_server.service.impl;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.CouponClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.dto.OrderCalculationData;
import com.nhnacademy.order_server.dto.OrderCancellationData;
import com.nhnacademy.order_server.dto.PaymentSuccessProcessingData;
import com.nhnacademy.order_server.dto.message.PaymentSuccessMessage;
import com.nhnacademy.order_server.dto.request.CouponCalculationRequest;
import com.nhnacademy.order_server.dto.request.MemberCouponUseRequest;
import com.nhnacademy.order_server.dto.request.OrderCreateRequest;
import com.nhnacademy.order_server.dto.request.PointTransactionRequest;
import com.nhnacademy.order_server.dto.request.StockRequest;
import com.nhnacademy.order_server.dto.response.CouponCalculationResponse;
import com.nhnacademy.order_server.dto.response.GuestOrderDetailResponse;
import com.nhnacademy.order_server.dto.response.OrderAggregationDto;
import com.nhnacademy.order_server.dto.response.OrderCreateResponse;
import com.nhnacademy.order_server.dto.response.OrderResponse;
import com.nhnacademy.order_server.dto.response.OrderValidationInfoResponse;
import com.nhnacademy.order_server.dto.response.external.BookInfoResponse;
import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.entity.Order;
import com.nhnacademy.order_server.entity.OrderItem;
import com.nhnacademy.order_server.entity.Wrapper;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.exception.OrderErrorCode;
import com.nhnacademy.order_server.exception.OrderException;
import com.nhnacademy.order_server.repository.OrderRepository;
import com.nhnacademy.order_server.repository.WrapperRepository;
import com.nhnacademy.order_server.observability.OrderCreateMetrics;
import com.nhnacademy.order_server.service.DeliveryService;
import com.nhnacademy.order_server.service.OrderService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    private final OrderRepository orderRepository;
    private final WrapperRepository wrapperRepository;
    private final DeliveryService deliveryService;
    private final BookClient bookClient;
    private final CouponClient couponClient;
    private final MemberClient memberClient;
    private final PasswordEncoder passwordEncoder;
    private final OrderCreateService orderCreateService;
    private final CompensationService compensationService;
    private final OrderCancelService orderCancelService;
    private final OrderStatusMutationService orderStatusMutationService;
    private final MemberGradeCacheService memberGradeCacheService;
    private final OrderCreateMetrics orderCreateMetrics;

    // =====================================================================================
    // 1. CREATE
    // =====================================================================================

    @Override
    public OrderCreateResponse createOrder(OrderCreateRequest request) {
        return orderCreateMetrics.record("total", () -> {
            String orderKey = UUID.randomUUID().toString();
            double earnRate = orderCreateMetrics.record("member_grade", () -> getMemberEarnRate(request.getUserId()));
            OrderCalculationData orderData = processOrderItemsAndHoldStock(request, earnRate, orderKey);
            int deliveryFee = orderCreateMetrics.record("delivery_fee",
                    () -> calculateDeliveryFee(orderData.totalProductAmount(), request.getReceiverAddress()));
            OrderCreateRequest.OrderCalculationResult result = calculateFinalAmounts(request, orderData, deliveryFee);

            AtomicReference<Long> reservedOrderId = new AtomicReference<>();
            OrderCreateResponse response;
            try {
                response = orderCreateMetrics.record("transaction_total",
                        () -> orderCreateService.createOrderInTransaction(request, orderKey, orderData, result, reservedOrderId));
            } catch (Exception e) {
                compensateTransaction(request, orderData, orderKey, reservedOrderId.get());
                throw e;
            }
            orderCreateService.clearCartAfterCommit(request.getUserId());
            return response;
        });
    }


    // =====================================================================================
    // 2. READ
    // =====================================================================================

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponse> getMyOrders(Long userId, Pageable pageable) {
        return orderRepository.findAllByUserId(userId, pageable).map(OrderResponse::from);
    }

    @Override
    @Transactional(readOnly = true)
    public void verifyOwner(Long orderId, Long userId) {
        if (!orderRepository.existsByIdAndUserId(orderId, userId)) {
            throw new OrderException(OrderErrorCode.ORDER_NOT_FOUND);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public OrderResponse getOrderDetail(Long orderId) {
        return orderRepository.findByIdWithItems(orderId).map(OrderResponse::from)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));
    }

    @Override
    @Transactional(readOnly = true)
    public GuestOrderDetailResponse getGuestOrder(Long orderId, String password) {
        Order order = orderRepository.findByIdWithItems(orderId)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));
        if (!passwordEncoder.matches(password, order.getOrderPassword())) {
            throw new OrderException(OrderErrorCode.ORDER_NOT_FOUND);
        }
        return GuestOrderDetailResponse.from(order);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderAggregationDto> getOrderAggregations(LocalDateTime start, LocalDateTime end) {
        return orderRepository.findOrderAggregations(start, end);
    }

    @Override
    @Transactional(readOnly = true)
    public Long getTotalPaymentAmount(Long userId, LocalDateTime since) {
        Long total = orderRepository.sumPaymentAmountByUserId(userId, since);
        return total != null ? total : 0L;
    }

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponse> getMyOrdersLast3Months(Long userId, Pageable pageable) {
        return orderRepository.findByUserIdAndOrderDateAfter(userId, LocalDateTime.now().minusMonths(3), pageable)
                .map(OrderResponse::from);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderValidationInfoResponse getValidationInfo(String orderKey) {
        return orderRepository.findByOrderKey(orderKey).map(OrderValidationInfoResponse::from)
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasPurchasedBook(Long memberId, Long bookId) {
        return orderRepository.hasPurchasedBook(memberId, bookId);
    }

    // =====================================================================================
    // 3. UPDATE
    // =====================================================================================

    @Override
    public void processPaymentSuccessMessage(PaymentSuccessMessage message) {
        Order order = orderRepository.findByIdWithItems(message.getOrderId())
                .orElseThrow(() -> new OrderException(OrderErrorCode.ORDER_NOT_FOUND));

        if (order.getDeliveryStatus() != DeliveryStatus.PAYMENT_WAITING) {
            return;
        }

        if (!Objects.equals(order.getPaymentAmount(), message.getTotalAmount().intValue())) {
            throw new OrderException(OrderErrorCode.INVALID_REQUEST);
        }

        PaymentSuccessProcessingData data = PaymentSuccessProcessingData.from(order);

        if (data.couponId() != null) {
            couponClient.useCoupon(data.userId(), new MemberCouponUseRequest(data.couponId(), data.orderId()));
        }

        finalizeExternalResources(data);
        orderStatusMutationService.markPaymentSuccess(data.orderId(), message.getPaymentKey(), data.paymentAmount());
    }

    @Override
    public void purchaseConfirm(Long orderId) {
        orderStatusMutationService.markPurchaseConfirmed(orderId)
                .ifPresent(compensationService::attempt);
    }

    // =====================================================================================
    // 4. CANCEL & BATCH
    // =====================================================================================

    @Override
    public void cancelOrder(Long orderId) {
        orderCancelService.cancelOrderTransactional(orderId);
    }

    @Override
    @Transactional
    public void autoCompleteDelivery() {
        LocalDateTime threshold = LocalDateTime.now().minusDays(3);
        orderRepository.findByDeliveryStatusAndDelivery_ActualShipDateBefore(DeliveryStatus.DELIVERING, threshold)
                .forEach(o -> {
                    o.updateStatus(DeliveryStatus.DELIVERY_COMPLETED);
                    if (o.getDelivery() != null) {
                        o.getDelivery().completeDelivery();
                    }
                });
    }

    @Override
    public void autoConfirmPurchase() {
        LocalDateTime threshold = LocalDateTime.now().minusDays(10);
        orderRepository.findByDeliveryStatusAndDelivery_ActualCompletionDateBefore(DeliveryStatus.DELIVERY_COMPLETED,
                        threshold)
                .forEach(o -> {
                    try {
                        purchaseConfirm(o.getId());
                    } catch (Exception e) {
                        log.error("자동 구매 확정 실패 - orderId={}", o.getId(), e);
                    }
                });
    }

    @Override
    public void cancelExpiredOrders() {
        LocalDateTime threshold = LocalDateTime.now().minusHours(24);

        orderRepository
                .findPaymentWaitingOrdersBeforeWithItems(threshold)
                .forEach(o -> {
                    try {
                        OrderCancellationData data = OrderCancellationData.from(o);
                        if (!orderStatusMutationService.beginCancel(data.orderId(), DeliveryStatus.PAYMENT_WAITING)) {
                            return;
                        }
                        processPaymentWaitingOrderCancellation(data);
                        orderStatusMutationService.markCanceled(data.orderId());
                    } catch (Exception e) {
                        orderStatusMutationService.cancelFailed(o.getId());
                        log.error("결제대기 주문 자동 취소 실패 - orderId={}", o.getId(), e);
                    }
                });
    }


    // =====================================================================================
    // 5. HELPERS
    // =====================================================================================

    private double getMemberEarnRate(Long userId) {
        if (userId == null) {
            return 0.0;
        }
        try {
            return memberGradeCacheService.getEarnRate(userId);
        } catch (Exception e) {
            log.warn("회원 적립률 조회 실패로 기본값을 적용합니다. userId={}", userId, e);
            return 0.0;
        }
    }

    private OrderCalculationData processOrderItemsAndHoldStock(OrderCreateRequest request, double earnRate,
                                                               String orderKey) {
        Map<Long, BookInfoResponse> bookInfoMap = getBookInfoMap(request.getOrderItems());
        Map<Long, Wrapper> wrapperMap = getWrapperMap(request.getOrderItems());
        List<OrderItem> finalOrderItems = new ArrayList<>();
        List<StockRequest> stockRequests = new ArrayList<>();
        int totalAmount = 0;
        int totalWrappingFee = 0;
        for (OrderCreateRequest.OrderItemRequest item : request.getOrderItems()) {
            BookInfoResponse book = bookInfoMap.get(item.getBookId());
            Wrapper wrap = item.getWrapperId() != null ? wrapperMap.get(item.getWrapperId()) : null;
            totalAmount += book.getPrice() * item.getQuantity();
            if (wrap != null) {
                totalWrappingFee += wrap.getWrapperPrice() * item.getQuantity();
            }

            finalOrderItems.add(OrderItem.builder().bookId(book.getBookId()).bookTitle(book.getTitle())
                    .quantity(item.getQuantity()).unitPrice(book.getPrice()).wrapper(wrap).isWrapped(wrap != null)
                    .key(UUID.randomUUID().toString()).build());
            stockRequests.add(new StockRequest(book.getBookId(), item.getQuantity()));
        }
        orderCreateMetrics.record("stock_hold", () -> bookClient.holdStockBatch(stockRequests, orderKey));
        return OrderCalculationData.builder().tempOrderItems(finalOrderItems).totalProductAmount(totalAmount)
                .totalWrappingFee(totalWrappingFee).totalEarnedPoint((int) (totalAmount * earnRate))
                .firstBookTitle(finalOrderItems.getFirst().getBookTitle()).build();
    }

    private OrderCreateRequest.OrderCalculationResult calculateFinalAmounts(OrderCreateRequest request,
                                                                            OrderCalculationData data,
                                                                            int deliveryFee) {
        int couponDiscount = calculateCouponDiscount(request, data.totalProductAmount());
        int usedPoint = request.getUsedPoint() != null ? request.getUsedPoint() : 0;
        int wrappingFee = data.totalWrappingFee();
        int finalPayment =
                Math.max(0, (data.totalProductAmount() + deliveryFee + wrappingFee) - couponDiscount - usedPoint);
        return OrderCreateRequest.OrderCalculationResult.builder()
                .productAmount(data.totalProductAmount())
                .deliveryFee(deliveryFee)
                .wrappingFee(wrappingFee)
                .couponDiscount(couponDiscount)
                .pointDiscount(usedPoint)
                .paymentAmount(finalPayment)
                .earnedPoint(data.totalEarnedPoint()).build();
    }

    private int calculateCouponDiscount(OrderCreateRequest request, int totalAmount) {
        if (request.getCouponId() == null || request.getUserId() == null) {
            return 0;
        }
        try {
            CouponCalculationResponse resp = orderCreateMetrics.record("coupon_calculation",
                    () -> couponClient.calculateCoupon(request.getUserId(),
                            new CouponCalculationRequest(request.getCouponId(), (long) totalAmount)));
            return resp.getDiscountAmount().intValue();
        } catch (Exception e) {
            throw new OrderException(OrderErrorCode.COUPON_SERVICE_ERROR);
        }
    }

    // [TCC Confirm] 결제 성공 후처리
    private void finalizeExternalResources(PaymentSuccessProcessingData data) {
        // 1. 재고 확정
        bookClient.confirmStockDeduction(data.stockDeductionBookIds(), data.orderKey());

        // 2. 포인트 사용 확정 (TCC Confirm) - [수정됨]
        if (data.pointDiscount() != null && data.pointDiscount() > 0) {
            memberClient.confirmPoint(PointTransactionRequest.builder()
                    .memberId(data.userId())
                    .amount(Long.valueOf(data.pointDiscount()))
                    .orderId(data.orderId())
                    .build());
        }
    }

    // [TCC Cancel] 결제 대기 중 취소/실패 시
    private void processPaymentWaitingOrderCancellation(OrderCancellationData data) {
        // 1. 포인트 사용 취소 (TCC Cancel) - [수정됨]
        if (data.pointDiscount() != null && data.pointDiscount() > 0) {
            memberClient.cancelPoint(PointTransactionRequest.builder()
                    .memberId(data.userId())
                    .amount(Long.valueOf(data.pointDiscount()))
                    .orderId(data.orderId())
                    .build());
        }
        // 2. 재고 선점 해제
        bookClient.releaseHeldStock(data.releaseBookIds(), data.orderKey());
    }

    // [Compensate] 주문 생성 중 에러 발생 시 보상 트랜잭션
    private void compensateTransaction(OrderCreateRequest request, OrderCalculationData data, String key,
                                       Long reservedOrderId) {
        LocalDateTime now = LocalDateTime.now();
        List<CompensationTask> tasks = new ArrayList<>();
        // 예약을 시도하지 않았으면 되돌릴 포인트가 없다.
        if (reservedOrderId != null) {
            tasks.add(CompensationTask.pointCancel(key, reservedOrderId, request.getUserId(),
                    Long.valueOf(request.getUsedPoint()), now));
        }
        tasks.add(CompensationTask.stockRelease(key,
                data.tempOrderItems().stream().map(OrderItem::getBookId).toList(), now));
        compensationService.compensate(tasks);
    }

    private Map<Long, BookInfoResponse> getBookInfoMap(List<OrderCreateRequest.OrderItemRequest> items) {
        return orderCreateMetrics.record("book_info", () -> Objects.requireNonNull(bookClient.getBooksBulk(
                                items.stream().map(OrderCreateRequest.OrderItemRequest::getBookId).distinct().toList())
                        .getBody()).stream()
                .collect(Collectors.toMap(BookInfoResponse::getBookId, Function.identity())));
    }

    private Map<Long, Wrapper> getWrapperMap(List<OrderCreateRequest.OrderItemRequest> items) {
        Set<Long> ids = items.stream().map(OrderCreateRequest.OrderItemRequest::getWrapperId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return orderCreateMetrics.record("wrapper_db", () -> wrapperRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(Wrapper::getId, Function.identity())));
    }

    private int calculateDeliveryFee(int amount, String addr) {
        return deliveryService.calculateDeliveryFee(amount, addr);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<Long, Long> getBulkTotalAmounts(List<Long> userIds, LocalDateTime since) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Object[]> results = orderRepository.sumPaymentAmountByUserIds(
                userIds,
                since
        );

        return results.stream()
                .filter(row -> row[0] != null && row[1] != null)
                .collect(Collectors.toMap(
                        row -> ((Number) row[0]).longValue(),
                        row -> ((Number) row[1]).longValue()
                ));
    }
}
