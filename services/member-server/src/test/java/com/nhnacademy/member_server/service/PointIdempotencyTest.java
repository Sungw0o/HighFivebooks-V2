package com.nhnacademy.member_server.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.nhnacademy.member_server.dto.request.point.PointEarnRequest;
import com.nhnacademy.member_server.dto.request.point.PointTransactionCreateRequest;
import com.nhnacademy.member_server.entity.member.Grade;
import com.nhnacademy.member_server.entity.member.Member;
import com.nhnacademy.member_server.entity.member.Role;
import com.nhnacademy.member_server.entity.member.Status;
import com.nhnacademy.member_server.entity.point.PointEventType;
import com.nhnacademy.member_server.repository.GradeRepository;
import com.nhnacademy.member_server.repository.MemberRepository;
import com.nhnacademy.member_server.service.impl.social.PaycoLoginStrategy;
import com.nhnacademy.member_server.service.social.SocialLoginFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 같은 포인트 요청이 동시에 여러 번 와도 한 번만 반영되는지 확인한다.
 * 기본은 H2로 돈다. POINT_RACE_MYSQL_URL이 있으면 실제 MySQL(REPEATABLE READ)로 돌고,
 * 테이블을 지우고 다시 만들므로 DB 이름이 race인 버리는 DB만 허용한다.
 * RabbitMQ 테스트는 RUN_RABBITMQ_INTEGRATION=true일 때만 돌고 point-queue를 비우므로 버리는 브로커를 쓴다.
 */
@ActiveProfiles("test")
@SpringBootTest(properties = {"spring.jpa.show-sql=false", "spring.datasource.dbcp2.max-total=30"})
class PointIdempotencyTest {

    private static final String QUEUE = "point-queue";
    private static final String DEAD_LETTER_QUEUE = "high-five-point-dead-letter-queue";
    private static final int ROUNDS = 10;
    private static final int THREADS = 20;
    private static final long INITIAL_POINT = 10_000L;
    private static final long EARNED = 500L;

    @Autowired PointService pointService;
    @Autowired MemberRepository memberRepository;
    @Autowired GradeRepository gradeRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired RabbitListenerEndpointRegistry listenerRegistry;

    @MockitoBean RedisTemplate<String, Object> redisTemplate;
    @MockitoBean RedisConnectionFactory redisConnectionFactory;
    @MockitoBean ReactiveRedisConnectionFactory reactiveRedisConnectionFactory;
    @MockitoBean SocialLoginFactory socialLoginFactory;
    @MockitoBean PaycoLoginStrategy paycoLoginStrategy;
    @MockitoBean JavaMailSender javaMailSender;
    @MockitoBean DefaultRedisScript<Long> redisScript;

    private Grade grade;

    @DynamicPropertySource
    static void externalServers(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", () -> env("RABBITMQ_HOST", "localhost"));
        registry.add("spring.rabbitmq.port", () -> env("RABBITMQ_PORT", "5672"));
        registry.add("spring.rabbitmq.username", () -> env("RABBITMQ_USERNAME", "guest"));
        registry.add("spring.rabbitmq.password", () -> env("RABBITMQ_PASSWORD", "guest"));

        String url = System.getenv("POINT_RACE_MYSQL_URL");
        if (url == null) {
            registry.add("spring.datasource.url", () -> "jdbc:h2:mem:pointidem;MODE=MySQL;DB_CLOSE_DELAY=-1");
            return;
        }
        if (!url.matches("jdbc:mysql://[^/]+/race(\\?.*)?")) {
            throw new IllegalStateException("create-drop으로 테이블을 지우므로 DB 이름은 race여야 합니다.");
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("POINT_RACE_MYSQL_USERNAME"));
        registry.add("spring.datasource.password", () -> System.getenv("POINT_RACE_MYSQL_PASSWORD"));
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
    }

    @BeforeEach
    void setUp() {
        jdbc.update("delete from point_history");
        jdbc.update("delete from member");
        jdbc.update("delete from grade");
        grade = gradeRepository.save(Grade.builder()
                .gradeName("GENERAL").min(0).pointRate(new BigDecimal("0.01")).build());
    }

    @ParameterizedTest
    @EnumSource(value = PointEventType.class,
            names = {"EARN_ORDER", "EARN_REFUND", "USE_CANCEL_ORDER", "USE_CANCEL_RETURN", "EARN_CANCEL_RETURN"})
    void 같은_요청이_동시에_와도_한_번만_반영된다(PointEventType type) throws Exception {
        List<Long> applied = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            long orderId = round + 1L;
            Long memberId = newMember();
            if (type == PointEventType.EARN_CANCEL_RETURN) {
                pointService.createTransaction(request(memberId, PointEventType.EARN_ORDER, orderId));
            }
            runConcurrently(() -> pointService.createTransaction(request(memberId, type, orderId)));
            applied.add(historyCount(orderId, type));
            // 이력 건수와 잔액이 어긋나지 않는지도 본다.
            assertThat(balance(memberId)).isEqualTo(INITIAL_POINT + historySum(memberId));
        }
        System.out.printf("POINT db=%s type=%s concurrent=%d applied=%s%n", database(), type, THREADS, applied);
        assertThat(applied).allMatch(count -> count == 1);
    }

    @Test
    void 반품_승인을_처음부터_다시_해도_포인트는_그대로다() {
        Long memberId = newMember();
        pointService.createTransaction(request(memberId, PointEventType.EARN_ORDER, 1L));
        for (int attempt = 0; attempt < 2; attempt++) {
            pointService.createTransaction(request(memberId, PointEventType.EARN_REFUND, 1L));
            pointService.createTransaction(request(memberId, PointEventType.USE_CANCEL_RETURN, 1L));
            pointService.createTransaction(request(memberId, PointEventType.EARN_CANCEL_RETURN, 1L));
        }
        // 환불 50,000 + 사용 포인트 복구 50,000, 구매 적립 500은 회수
        assertThat(balance(memberId)).isEqualTo(INITIAL_POINT + 100_000L);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_RABBITMQ_INTEGRATION", matches = "true")
    void 같은_적립_메시지를_여러_소비자가_받아도_한_번만_적립한다() throws Exception {
        listenerRegistry.getListenerContainers()
                .forEach(c -> ((SimpleMessageListenerContainer) c).setConcurrentConsumers(4));
        Long memberId = newMember();
        runConcurrently(() -> rabbitTemplate.convertAndSend(QUEUE, earnMessage(memberId, 1L)));
        // 뒤에 보낸 다른 주문까지 처리되고 큐가 비면 앞의 메시지도 모두 소비된 것이다.
        rabbitTemplate.convertAndSend(QUEUE, earnMessage(memberId, 2L));
        await(() -> historyCount(2L, PointEventType.EARN_ORDER) == 1);
        Thread.sleep(1000);

        long balance = balance(memberId);
        System.out.printf("POINT rabbit sent=%d applied=%d balance=%d%n",
                THREADS, historyCount(1L, PointEventType.EARN_ORDER), balance);
        assertThat(balance).isEqualTo(INITIAL_POINT + EARNED * 2);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_RABBITMQ_INTEGRATION", matches = "true")
    void 적립에_실패한_메시지는_DLQ에_남고_다시_보내면_적립된다() {
        RabbitAdmin admin = new RabbitAdmin(rabbitTemplate);
        if (admin.getQueueProperties(DEAD_LETTER_QUEUE) != null) {
            admin.purgeQueue(DEAD_LETTER_QUEUE);
        }
        Long memberId = newMember();
        // 암호화된 이름을 깨뜨려 회원을 읽지 못하게 한다.
        String name = jdbc.queryForObject("select name from member where member_id = ?", String.class, memberId);
        jdbc.update("update member set name = 'broken' where member_id = ?", memberId);
        rabbitTemplate.convertAndSend(QUEUE, earnMessage(memberId, 1L));

        await(() -> admin.getQueueProperties(DEAD_LETTER_QUEUE) != null
                && admin.getQueueInfo(DEAD_LETTER_QUEUE).getMessageCount() == 1);
        assertThat(balance(memberId)).isEqualTo(INITIAL_POINT);

        jdbc.update("update member set name = ? where member_id = ?", name, memberId);
        Message dead = rabbitTemplate.receive(DEAD_LETTER_QUEUE);
        rabbitTemplate.send(QUEUE, dead);
        await(() -> balance(memberId) == INITIAL_POINT + EARNED);
    }

    private Long newMember() {
        return memberRepository.save(Member.builder()
                .loginId(UUID.randomUUID().toString()).name("tester").password("1234").phone("010-0000-0000")
                .email("test@test.com").birthDate(LocalDate.now()).lastLoginAt(LocalDateTime.now())
                .status(Status.ACTIVE).role(Role.USER).grade(grade).currentPoint(INITIAL_POINT).build()).getId();
    }

    private PointTransactionCreateRequest request(Long memberId, PointEventType type, long orderId) {
        return PointTransactionCreateRequest.builder()
                .memberId(memberId).orderId(orderId).amount(50_000L).pointEventType(type).build();
    }

    private PointEarnRequest earnMessage(Long memberId, long orderId) {
        return new PointEarnRequest(memberId, PointEventType.EARN_ORDER, 50_000L, orderId);
    }

    private void runConcurrently(Runnable task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    task.run();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("15초 안에 조건이 채워지지 않음").isLessThan(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private long historyCount(long orderId, PointEventType type) {
        return jdbc.queryForObject("select count(*) from point_history where order_id = ? and point_event_type = ?",
                Long.class, orderId, type.name());
    }

    private long historySum(Long memberId) {
        return jdbc.queryForObject("select coalesce(sum(amount), 0) from point_history where member_id = ?",
                Long.class, memberId);
    }

    private long balance(Long memberId) {
        return jdbc.queryForObject("select current_point from member where member_id = ?", Long.class, memberId);
    }

    private String database() {
        return jdbc.execute((java.sql.Connection c) -> c.getMetaData().getDatabaseProductName()
                + "/isolation=" + c.getTransactionIsolation());
    }

    private static String env(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }
}
