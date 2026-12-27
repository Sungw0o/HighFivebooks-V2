package com.nhnacademy.order_server.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** 주문 DB 커밋과 별개로 끝까지 보내야 하는 외부 호출 한 건(보상, 구매 적립). 호출 전에 저장해 서버가 죽어도 남는다. */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "compensation_task",
        uniqueConstraints = @UniqueConstraint(name = "uk_compensation_order_type", columnNames = {"order_key", "type"}),
        indexes = @Index(name = "idx_compensation_status_next", columnList = "status, next_attempt_at"))
public class CompensationTask {

    public enum Type { POINT_CANCEL, STOCK_RELEASE, POINT_EARN }

    public enum Status { PENDING, DONE, FAILED }

    public static final int MAX_ATTEMPTS = 10;
    private static final int MAX_BACKOFF_MINUTES = 60;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_key", nullable = false, length = 36)
    private String orderKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, columnDefinition = "varchar(20)")
    private Type type;

    @Column(name = "order_id")
    private Long orderId;

    @Column(name = "member_id")
    private Long memberId;

    @Column(name = "amount")
    private Long amount;

    @Column(name = "book_ids", columnDefinition = "text")
    private String bookIds;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, columnDefinition = "varchar(20)")
    private Status status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "next_attempt_at", nullable = false)
    private LocalDateTime nextAttemptAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    private CompensationTask(String orderKey, Type type, LocalDateTime now) {
        this.orderKey = orderKey;
        this.type = type;
        this.status = Status.PENDING;
        // 저장 직후의 첫 호출과 스케줄러가 겹치지 않게 1분 뒤부터 재시도 대상으로 둔다.
        this.nextAttemptAt = now.plusMinutes(1);
    }

    public static CompensationTask pointCancel(String orderKey, Long orderId, Long memberId, Long amount,
                                               LocalDateTime now) {
        CompensationTask task = new CompensationTask(orderKey, Type.POINT_CANCEL, now);
        task.orderId = orderId;
        task.memberId = memberId;
        task.amount = amount;
        return task;
    }

    public static CompensationTask stockRelease(String orderKey, List<Long> bookIds, LocalDateTime now) {
        CompensationTask task = new CompensationTask(orderKey, Type.STOCK_RELEASE, now);
        task.bookIds = bookIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        return task;
    }

    public static CompensationTask pointEarn(String orderKey, Long orderId, Long memberId, Long paymentAmount,
                                             LocalDateTime now) {
        CompensationTask task = new CompensationTask(orderKey, Type.POINT_EARN, now);
        task.orderId = orderId;
        task.memberId = memberId;
        task.amount = paymentAmount;
        return task;
    }

    public List<Long> bookIdList() {
        return Arrays.stream(bookIds.split(",")).map(Long::valueOf).toList();
    }

    public void succeed() {
        attempts++;
        status = Status.DONE;
        lastError = null;
    }

    public void fail(String error, LocalDateTime now) {
        attempts++;
        lastError = error == null || error.length() <= 500 ? error : error.substring(0, 500);
        // 적립 발행은 브로커만 살아나면 성공하므로 포기하지 않고 최대 간격으로 계속 보낸다.
        if (attempts >= MAX_ATTEMPTS && type != Type.POINT_EARN) {
            status = Status.FAILED;
            return;
        }
        nextAttemptAt = now.plusMinutes(Math.min(MAX_BACKOFF_MINUTES, 1L << Math.min(attempts - 1, 6)));
    }
}
