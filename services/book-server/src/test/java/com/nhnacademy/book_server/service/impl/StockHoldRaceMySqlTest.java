package com.nhnacademy.book_server.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.nhnacademy.book_server.dto.request.StockRequest;
import com.nhnacademy.book_server.entity.Book;
import com.nhnacademy.book_server.exception.BusinessException;
import com.nhnacademy.book_server.exception.ErrorCode;
import com.nhnacademy.book_server.repository.BookRepository;
import com.nhnacademy.book_server.repository.StockHeldRepository;
import com.nhnacademy.book_server.service.StockService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 실제 MySQL에서 같은 책을 동시에 선점한다. STOCK_RACE_MYSQL_URL이 있을 때만 돈다.
 * 테이블을 지우고 다시 만들므로 DB 이름이 race인 버리는 DB에서만 실행된다.
 * 계정은 STOCK_RACE_MYSQL_USERNAME, STOCK_RACE_MYSQL_PASSWORD로 받는다.
 */
@DataJpaTest(properties = "spring.jpa.show-sql=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(StockServiceImpl.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "STOCK_RACE_MYSQL_URL", matches = ".+")
class StockHoldRaceMySqlTest {

    private static final int STOCK = 10;
    private static final int ROUNDS = 20;

    @Autowired StockService stockService;
    @Autowired BookRepository bookRepository;
    @Autowired StockHeldRepository stockHeldRepository;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        String url = System.getenv("STOCK_RACE_MYSQL_URL");
        if (!url.matches("jdbc:mysql://[^/]+/race(\\?.*)?")) {
            throw new IllegalStateException("create-drop으로 테이블을 지우므로 DB 이름은 race여야 합니다.");
        }
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("STOCK_RACE_MYSQL_USERNAME"));
        registry.add("spring.datasource.password", () -> System.getenv("STOCK_RACE_MYSQL_PASSWORD"));
        registry.add("spring.datasource.driverClassName", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MySQLDialect");
        registry.add("spring.datasource.dbcp2.max-total",
                () -> System.getenv().getOrDefault("STOCK_RACE_POOL", "8"));
    }

    @Test
    void 순차_주문은_재고만큼만_선점된다() {
        Book book = newBook(STOCK);
        int success = 0;
        for (int i = 0; i < 50; i++) {
            if (hold(book.getId(), UUID.randomUUID().toString())) success++;
        }
        System.out.printf("RACE sequential requests=50 success=%d held=%d%n", success, held(book));
        assertThat(held(book)).isEqualTo(STOCK);
    }

    @ParameterizedTest
    @ValueSource(ints = {11, 20, 50})
    void 동시_주문도_재고를_넘겨_선점하지_않는다(int requests) throws Exception {
        List<Integer> heldPerRound = new ArrayList<>();
        List<Integer> stockAfterConfirm = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            Book book = newBook(STOCK);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            List<String> confirmed = new ArrayList<>();
            try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
                for (int i = 0; i < requests; i++) {
                    String orderKey = UUID.randomUUID().toString();
                    futures.add(pool.submit(() -> {
                        start.await();
                        return hold(book.getId(), orderKey) ? orderKey : null;
                    }));
                }
                start.countDown();
                for (Future<String> future : futures) {
                    if (future.get() != null) confirmed.add(future.get());
                }
            }
            assertThat(held(book)).isEqualTo(confirmed.size());
            heldPerRound.add(held(book));
            // 확정은 한 건씩 처리해 선점 단계의 영향만 본다.
            confirmed.forEach(key -> stockService.confirmStockDeduction(key, List.of(book.getId())));
            stockAfterConfirm.add(bookRepository.findById(book.getId()).orElseThrow().getStock());
        }
        long over = heldPerRound.stream().filter(h -> h > STOCK).count();
        System.out.printf("RACE isolation=%s requests=%d stock=%d overRounds=%d/%d held=%s stockAfterConfirm=%s%n",
                jdbc.queryForObject("select @@transaction_isolation", String.class),
                requests, STOCK, over, ROUNDS, heldPerRound, stockAfterConfirm);
        assertThat(heldPerRound).allMatch(h -> h == STOCK);
    }

    @Test
    void 단건_선점도_재고를_넘기지_않는다() throws Exception {
        List<Integer> held = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            Book book = newBook(STOCK);
            runConcurrently(50, i -> {
                try {
                    stockService.holdStock(book.getId(), 1, UUID.randomUUID() + "-" + book.getId());
                } catch (BusinessException e) {
                    rethrowUnlessOutOfStock(e);
                }
            });
            held.add(held(book));
        }
        System.out.println("RACE single requests=50 held=" + held);
        assertThat(held).allMatch(h -> h == STOCK);
    }

    @Test
    void 여러_권을_반대_순서로_주문해도_교착이_없다() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            Book a = newBook(STOCK);
            Book b = newBook(STOCK);
            runConcurrently(50, i -> {
                List<StockRequest> items = new ArrayList<>(List.of(
                        new StockRequest(a.getId(), 1), new StockRequest(b.getId(), 1)));
                if (i % 2 == 1) Collections.reverse(items);
                try {
                    stockService.holdStockBatch(items, UUID.randomUUID().toString());
                } catch (BusinessException e) {
                    rethrowUnlessOutOfStock(e);
                }
            });
            assertThat(List.of(held(a), held(b))).containsExactly(STOCK, STOCK);
        }
        System.out.println("RACE reverse-order rounds=" + ROUNDS + " deadlock=0 held=10/10");
    }

    @Test
    void 선점과_확정과_복구가_겹쳐도_교착과_갱신_유실이_없다() throws Exception {
        AtomicInteger failed = new AtomicInteger();
        List<Integer> stockErrors = new ArrayList<>();
        for (int round = 0; round < ROUNDS; round++) {
            Book a = newBook(1_000);
            Book b = newBook(1_000);
            List<StockRequest> bThenA = List.of(new StockRequest(b.getId(), 1), new StockRequest(a.getId(), 1));
            List<String> orders = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                orders.add(UUID.randomUUID().toString());
                stockService.holdStockBatch(bThenA, orders.get(i));
            }
            runConcurrently(50, i -> {
                try {
                    if (i < 20) stockService.confirmStockDeduction(orders.get(i), List.of(b.getId(), a.getId()));
                    else if (i < 30) stockService.restoreStock(bThenA, "restore-" + UUID.randomUUID());
                    else stockService.holdStockBatch(bThenA, UUID.randomUUID().toString());
                } catch (DataAccessException e) {
                    failed.incrementAndGet();
                }
            });
            // 20권 확정, 10권 복구
            for (Book book : List.of(a, b)) {
                stockErrors.add(bookRepository.findById(book.getId()).orElseThrow().getStock() - 990);
            }
        }
        System.out.printf("RACE mixed requests=%d failed=%d stockErrors=%s%n", 50 * ROUNDS, failed.get(), stockErrors);
        assertThat(failed.get()).isZero();
        assertThat(stockErrors).allMatch(e -> e == 0);
    }

    /** 재고를 넉넉히 두어 고치기 전과 후가 같은 수의 선점을 저장하게 하고 시간을 잰다. */
    @ParameterizedTest
    @ValueSource(strings = {"same", "different"})
    void 처리_시간(String books) throws Exception {
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        List<Long> rounds = new ArrayList<>();
        for (int round = -5; round < ROUNDS; round++) { // 앞 5회는 예열
            List<Book> targets = new ArrayList<>();
            for (int i = 0; i < (books.equals("same") ? 1 : 50); i++) targets.add(newBook(100_000));
            boolean measured = round >= 0;
            long total = runConcurrently(50, i -> {
                long begin = System.nanoTime();
                assertThat(hold(targets.get(i % targets.size()).getId(), UUID.randomUUID().toString())).isTrue();
                if (measured) latencies.add(System.nanoTime() - begin);
            });
            if (measured) rounds.add(total);
        }
        Collections.sort(latencies);
        Collections.sort(rounds);
        System.out.printf("RACE time books=%s n=%d p50=%.1fms p95=%.1fms round50=%.1fms%n", books, latencies.size(),
                latencies.get(latencies.size() / 2) / 1e6, latencies.get(latencies.size() * 95 / 100) / 1e6,
                rounds.get(rounds.size() / 2) / 1e6);
    }

    private long runConcurrently(int requests, IntConsumer task) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    task.accept(index);
                    return null;
                }));
            }
            long begin = System.nanoTime();
            start.countDown();
            for (Future<?> future : futures) future.get();
            return System.nanoTime() - begin;
        }
    }

    private boolean hold(Long bookId, String orderKey) {
        try {
            stockService.holdStockBatch(List.of(new StockRequest(bookId, 1)), orderKey);
            return true;
        } catch (BusinessException e) {
            rethrowUnlessOutOfStock(e);
            return false;
        }
    }

    private void rethrowUnlessOutOfStock(BusinessException e) {
        if (e.getErrorCode() != ErrorCode.OUT_OF_STOCK) throw e;
    }

    private int held(Book book) {
        return stockHeldRepository.sumHeldQuantityByBookId(book.getId());
    }

    private Book newBook(int stock) {
        return bookRepository.saveAndFlush(Book.builder()
                .isbn13(UUID.randomUUID().toString()).title("race").price(1000)
                .content("race").publishedDate("2026-01-01").stock(stock).build());
    }
}
