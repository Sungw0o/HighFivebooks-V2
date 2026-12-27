package com.nhnacademy.order_server.scheduler;

import com.nhnacademy.order_server.service.OrderService;
import com.nhnacademy.order_server.service.impl.CompensationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCancelScheduler {

    private final OrderService orderService;
    private final CompensationService compensationService;

    @Scheduled(cron = "0 0/10 * * * *")
    @SchedulerLock(name = "order.cancelExpiredOrders", lockAtMostFor = "PT9M", lockAtLeastFor = "PT30S")
    public void runOrderAutoCancel() {
        log.info("[Scheduler] payment-waiting order expiration cleanup started");
        orderService.cancelExpiredOrders();
        log.info("[Scheduler] payment-waiting order expiration cleanup completed");
    }

    // 한 번에 최대 50건이고 호출마다 길어야 5초(발행: 연결 2초, 확인 3초)에서 끊기므로 250초 안에 끝난다.
    @Scheduled(cron = "30 * * * * *")
    @SchedulerLock(name = "order.retryCompensation", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
    public void runCompensationRetry() {
        compensationService.retryPending();
    }

    @Scheduled(cron = "0 0 3 * * *")
    @SchedulerLock(name = "order.dailyStatusUpdate", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void runDailyOrderStatusUpdate() {
        log.info("[Scheduler] daily order status update started");
        orderService.autoCompleteDelivery();
        orderService.autoConfirmPurchase();
        log.info("[Scheduler] daily order status update completed");
    }
}
