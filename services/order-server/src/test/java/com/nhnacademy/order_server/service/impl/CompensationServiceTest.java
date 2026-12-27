package com.nhnacademy.order_server.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.nhnacademy.order_server.adapter.BookClient;
import com.nhnacademy.order_server.adapter.MemberClient;
import com.nhnacademy.order_server.entity.CompensationTask;
import com.nhnacademy.order_server.entity.CompensationTask.Status;
import com.nhnacademy.order_server.repository.CompensationTaskRepository;
import feign.FeignException;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CompensationServiceTest {

    @InjectMocks private CompensationService service;
    @Mock private CompensationTaskRepository repository;
    @Mock private BookClient bookClient;
    @Mock private MemberClient memberClient;

    private final LocalDateTime now = LocalDateTime.now();
    private final CompensationTask point = CompensationTask.pointCancel("key", 77L, 1L, 1000L, now);
    private final CompensationTask stock = CompensationTask.stockRelease("key", List.of(3L, 5L), now);

    @BeforeEach
    void setUp() {
        lenient().when(repository.saveAll(anyList())).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("외부 호출보다 먼저 저장하고, 한 건이 실패해도 나머지는 실행한다")
    void recordsBeforeCallingAndIsolatesFailures() {
        willThrow(new RuntimeException("timeout")).given(memberClient).cancelPoint(any());

        service.compensate(List.of(point, stock));

        InOrder order = inOrder(repository, memberClient, bookClient);
        order.verify(repository).saveAll(anyList());
        order.verify(memberClient).cancelPoint(any());
        order.verify(bookClient).releaseHeldStock(List.of(3L, 5L), "key");
        assertThat(point.getStatus()).isEqualTo(Status.PENDING);
        assertThat(point.getAttempts()).isEqualTo(1);
        assertThat(stock.getStatus()).isEqualTo(Status.DONE);
    }

    @Test
    @DisplayName("저장에 실패해도 되돌리는 호출은 시도한다")
    void callsEvenIfRecordingFails() {
        given(repository.saveAll(anyList())).willThrow(new RuntimeException("DB down"));

        service.compensate(List.of(point, stock));

        verify(memberClient).cancelPoint(any());
        verify(bookClient).releaseHeldStock(anyList(), any());
    }

    @Test
    @DisplayName("예약 내역이 없다는 첫 404는 다시 확인하고, 재시도에서도 404면 끝낸다")
    void trustsNotFoundOnlyOnRetry() {
        // 서킷 브레이커가 감싼 예외에서도 원인을 찾는다.
        willThrow(new RuntimeException(mock(FeignException.NotFound.class))).given(memberClient).cancelPoint(any());

        service.compensate(List.of(point));
        assertThat(point.getStatus()).isEqualTo(Status.PENDING);

        given(repository.findTop50ByStatusAndNextAttemptAtLessThanEqualOrderById(any(), any()))
                .willReturn(List.of(point));
        service.retryPending();
        assertThat(point.getStatus()).isEqualTo(Status.DONE);
    }

    @Test
    @DisplayName("재시도 간격은 두 배씩 늘고 10번 실패하면 FAILED로 남긴다")
    void backsOffThenStops() {
        point.fail("e", now);
        assertThat(point.getNextAttemptAt()).isEqualTo(now.plusMinutes(1));
        point.fail("e", now);
        assertThat(point.getNextAttemptAt()).isEqualTo(now.plusMinutes(2));
        for (int i = 2; i < 9; i++) point.fail("e", now);
        assertThat(point.getNextAttemptAt()).isEqualTo(now.plusMinutes(60));
        assertThat(point.getStatus()).isEqualTo(Status.PENDING);
        point.fail("e", now);
        assertThat(point.getStatus()).isEqualTo(Status.FAILED);
    }
}
