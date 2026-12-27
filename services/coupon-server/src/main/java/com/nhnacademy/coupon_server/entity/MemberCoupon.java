package com.nhnacademy.coupon_server.entity;

import com.nhnacademy.coupon_server.entity.state.Status;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.Objects;

@Entity
@Table(name = "member_coupon",
        uniqueConstraints = @UniqueConstraint(columnNames = {"user_id", "coupon_id"}))
@Getter
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Builder
public class MemberCoupon {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Setter
    @Column(name = "status", nullable = false)
    @Enumerated(EnumType.STRING)
    private Status status;

    @Setter
    @Column(name = "issue_at", nullable = false)
    private LocalDateTime issueAt;

    @Setter
    @Column(name = "used_at")
    private LocalDateTime usedAt;

    @Column(name = "expired_at")
    private LocalDateTime expiredAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "coupon_id", nullable = false)
    private Coupon coupon;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "order_id")
    private Long orderId;

    public void use(Long orderId) {
        // 재고 확정 실패 등으로 같은 주문의 결제 메시지가 다시 처리되면 이미 끝난 것으로 본다.
        if (this.status == Status.USED && Objects.equals(this.orderId, orderId)) {
            return;
        }
        validateUsable();
        this.status = Status.USED;
        this.orderId = orderId;
        this.usedAt = LocalDateTime.now();
    }

    public void cancel(Long orderId) {
        // 결제 전 취소나 취소 재시도처럼 되돌릴 사용 내역이 없으면 그대로 둔다.
        if (this.status != Status.USED) {
            return;
        }
        if (!Objects.equals(this.orderId, orderId)) {
            throw new IllegalStateException("다른 주문에서 사용한 쿠폰은 취소할 수 없습니다.");
        }
        this.status = Status.ISSUED;
        this.usedAt = null;
        this.orderId = null;
    }

    public void validateOwner(Long userId) {
        if (!this.userId.equals(userId)) {
            throw new IllegalArgumentException("해당 쿠폰의 소유자가 아닙니다.");
        }
    }

    public void validateUsable() {
        if (this.status != Status.ISSUED) {
            throw new IllegalStateException("이미 사용했거나 사용할 수 없는 쿠폰입니다.");
        }
        if (this.expiredAt != null && this.expiredAt.isBefore(LocalDateTime.now())) {
            throw new IllegalStateException("유효 기간이 지난 쿠폰입니다.");
        }
    }
}
