package com.nhnacademy.member_server.listener;

import com.nhnacademy.member_server.config.RabbitMqConfig;
import com.nhnacademy.member_server.dto.request.point.PointEarnRequest;
import com.nhnacademy.member_server.dto.request.point.PointTransactionCreateRequest;
import com.nhnacademy.member_server.service.PointService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class PointMessageListener {
    private final PointService pointService;

    @RabbitListener(queues = RabbitMqConfig.POINT_QUEUE)
    public void receiveMessage(PointEarnRequest requestDto){
        // 예외를 잡지 않아야 재시도 후 DLQ로 옮겨진다. (RabbitMqConfig)
        log.info("RabbitMQ 메시지 수신: type=[{}], memberId=[{}], amount=[{}]",
                requestDto.getEventType(), requestDto.getMemberId(), requestDto.getPureAmount());

        PointTransactionCreateRequest createRequest = PointTransactionCreateRequest.builder()
                .memberId(requestDto.getMemberId())
                .amount(requestDto.getPureAmount())
                .orderId(requestDto.getOrderId())
                .pointEventType(requestDto.getEventType())
                .build();

        pointService.createTransaction(createRequest);

        log.info("포인트 적립 완료");
    }
}
