package com.nhnacademy.order_server.service.impl;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.dto.request.PointEarnRequest;
import com.nhnacademy.order_server.dto.request.PointTransactionRequest;
import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.entity.enums.DeliveryStatus;
import com.nhnacademy.order_server.repository.CompensationTaskRepository;
import com.nhnacademy.order_server.repository.OrderRepository;
import feign.FeignException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

/**
 * 보상 호출과 구매 적립 메시지를 DB에 먼저 남기고 실행한다. 외부 호출 동안 DB 커넥션을 잡지 않도록 트랜잭션으로 묶지 않는다.
 * 호출은 됐는데 완료 표시 전에 서버가 죽으면 같은 요청이 다시 나가며, 포인트는 취소 상태로,
 * 재고는 선점 행의 유무로, 구매 적립은 주문번호와 유형으로 받는 쪽이 한 번만 반영한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CompensationService {

    private final CompensationTaskRepository repository;
    private final BookClient bookClient;
    private final MemberClient memberClient;
    private final OrderRepository orderRepository;
    private final RabbitTemplate rabbitTemplate;

    public void compensate(List<CompensationTask> tasks) {
        List<CompensationTask> recorded = tasks;
        try {
            recorded = repository.saveAll(tasks);
        } catch (Exception e) {
            // 주문 DB가 멈춘 경우다. 기록은 못 해도 되돌리는 호출은 시도한다.
            log.error("보상 작업 저장 실패 - orderKey={}", tasks.getFirst().getOrderKey(), e);
        }
        recorded.forEach(this::attempt);
    }

    public void retryPending() {
        repository.findTop50ByStatusAndNextAttemptAtLessThanEqualOrderById(
                CompensationTask.Status.PENDING, LocalDateTime.now()).forEach(this::attempt);
    }

    void attempt(CompensationTask task) {
        try {
            call(task);
            task.succeed();
        } catch (Exception e) {
            if (isNothingToCancel(task, e)) {
                task.succeed();
            } else {
                task.fail(e.toString(), LocalDateTime.now());
                log.error("보상 호출 실패 - orderKey={}, type={}, attempts={}, status={}",
                        task.getOrderKey(), task.getType(), task.getAttempts(), task.getStatus(), e);
            }
        }
        try {
            repository.save(task);
        } catch (Exception e) {
            log.error("보상 결과 저장 실패 - orderKey={}, type={}", task.getOrderKey(), task.getType(), e);
        }
    }

    private void call(CompensationTask task) throws Exception {
        switch (task.getType()) {
            case POINT_CANCEL -> memberClient.cancelPoint(PointTransactionRequest.builder()
                    .memberId(task.getMemberId())
                    .amount(task.getAmount())
                    .orderId(task.getOrderId())
                    .build());
            case STOCK_RELEASE -> bookClient.releaseHeldStock(task.bookIdList(), task.getOrderKey());
            case POINT_EARN -> publishPointEarn(task);
        }
    }

    /** 브로커가 메시지를 큐에 받았다고 확인해야 성공이다. 큐가 없으면 확인은 오지만 메시지가 되돌아온다. */
    private void publishPointEarn(CompensationTask task) throws Exception {
        // 발행이 밀린 사이 취소되거나 반품이 끝났으면 적립을 회수할 기회가 이미 지났으므로 보내지 않는다.
        if (orderRepository.existsByIdAndDeliveryStatusIn(task.getOrderId(),
                List.of(DeliveryStatus.CANCELED, DeliveryStatus.RETURN_COMPLETED))) {
            return;
        }
        CorrelationData correlation = new CorrelationData();
        rabbitTemplate.convertAndSend("", "point-queue", PointEarnRequest.builder()
                .memberId(task.getMemberId())
                .eventType("EARN_ORDER")
                .pureAmount(task.getAmount().intValue())
                .orderId(task.getOrderId())
                .build(), correlation);
        CorrelationData.Confirm confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
        if (!confirm.isAck() || correlation.getReturned() != null) {
            throw new IllegalStateException("브로커가 적립 메시지를 받지 않음: " + confirm + ", " + correlation.getReturned());
        }
    }

    /**
     * 예약이 거절됐으면 취소할 내역이 없어 404가 온다. 예약 응답만 늦은 경우에도 처음에는 404일 수 있으므로
     * 첫 404는 믿지 않고, 재시도에서도 404일 때 끝낸다.
     */
    private boolean isNothingToCancel(CompensationTask task, Exception e) {
        if (task.getType() != CompensationTask.Type.POINT_CANCEL || task.getAttempts() == 0) {
            return false;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof FeignException.NotFound) {
                return true;
            }
        }
        return false;
    }
}
