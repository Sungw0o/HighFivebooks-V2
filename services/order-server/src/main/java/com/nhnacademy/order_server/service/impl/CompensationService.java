package com.nhnacademy.order_server.service.impl;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.dto.request.PointTransactionRequest;
import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.repository.CompensationTaskRepository;
import feign.FeignException;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 보상 호출을 DB에 먼저 남기고 실행한다. 외부 호출 동안 DB 커넥션을 잡지 않도록 트랜잭션으로 묶지 않는다.
 * 호출은 됐는데 완료 표시 전에 서버가 죽으면 같은 요청이 다시 나가며, 포인트는 취소 상태로,
 * 재고는 선점 행의 유무로 받는 쪽이 한 번만 반영한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CompensationService {

    private final CompensationTaskRepository repository;
    private final BookClient bookClient;
    private final MemberClient memberClient;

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

    private void attempt(CompensationTask task) {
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

    private void call(CompensationTask task) {
        switch (task.getType()) {
            case POINT_CANCEL -> memberClient.cancelPoint(PointTransactionRequest.builder()
                    .memberId(task.getMemberId())
                    .amount(task.getAmount())
                    .orderId(task.getOrderId())
                    .build());
            case STOCK_RELEASE -> bookClient.releaseHeldStock(task.bookIdList(), task.getOrderKey());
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
