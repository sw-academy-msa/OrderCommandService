package com.msa.order.domain.order.command.service.impl;

import static com.msa.order.domain.order.entity.PurchaseOrder.State.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.msa.order.domain.inquiry.command.dto.request.InquiryRequests;
import com.msa.order.domain.inquiry.command.service.OrderInquiryService;
import com.msa.order.domain.inquiry.exception.InquiryException;
import com.msa.order.domain.order.client.HttpDependencyFixtures;
import com.msa.order.domain.order.client.dto.response.PaymentReply;
import com.msa.order.domain.order.command.dto.request.OrderRequests;
import com.msa.order.domain.order.command.dto.response.MembershipBenefit;
import com.msa.order.domain.order.command.service.*;
import com.msa.order.domain.order.entity.*;
import com.msa.order.domain.order.exception.OrderException;
import com.msa.order.domain.order.query.dto.response.CheckoutResponse;
import com.msa.order.domain.order.query.service.OrderStatusQueryService;
import com.msa.order.domain.order.repository.OrderRepository;
import com.msa.order.domain.order.saga.dto.response.SagaOutcome;
import com.msa.order.domain.order.saga.service.*;
import com.msa.order.global.config.database.OrderDatabaseTestSupport;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 실제 PostgreSQL·HTTP로 주문 멱등/영속 Saga/소유권을 검증합니다. 토스 실제 승인 테스트가 아닙니다. */
@SpringBootTest(
        properties = {
            "springdoc.api-docs.enabled=true",
            "springdoc.swagger-ui.enabled=true",
            "membership.shipping.enabled=true",
            "order.coupon.enabled=true",
            "order.lifecycle.enabled=true",
            "ORDER_ANALYTICS_ENABLED=true",
            "monitoring.saga-enabled=true",
            "monitoring.saga-poll-ms=3600000"
        })
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(OrderDatabaseTestSupport.Time.class)
class OrderCommandServiceImplTest extends OrderDatabaseTestSupport {
    static final HttpDependencyFixtures HTTP = new HttpDependencyFixtures();

    @DynamicPropertySource
    static void clients(DynamicPropertyRegistry r) {
        for (String name : List.of("product", "payment", "account", "coupon")) {
            r.add("order.clients." + name + ".enabled", () -> "true");
        }
        // Eureka 대신 Spring Cloud 단순 탐색에 fixture를 등록해 운영과 같은 LoadBalancer 선택 경로를 탑니다.
        for (String service :
                List.of("product-command-service", "account-service", "coupon-service")) {
            r.add(
                    "spring.cloud.discovery.client.simple.instances." + service + "[0].uri",
                    HTTP::url);
        }
        r.add("order.clients.coupon.token", () -> "fixture-coupon-token");
        r.add("order.clients.product.token", () -> "fixture-product-token");
        r.add("order.clients.payment.token", () -> "fixture-payment-token");
    }

    @Autowired com.msa.order.domain.order.client.ProductClient productClient;
    @Autowired OrderCommandService commands;
    @Autowired OrderStatusQueryService queries;
    @Autowired OrderRepository orders;
    @Autowired OrderJournal journal;
    @Autowired OrderSagaService saga;
    @Autowired SagaStore sagaStore;
    @Autowired OrderWriteStore writeStore;
    @Autowired OrderInquiryService inquiries;
    @Autowired MutableClock clock;

    @Autowired com.msa.order.domain.order.command.scheduling.PurchaseAutoConfirmJob autoConfirm;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired com.msa.order.domain.payment.service.PaymentResultService paymentResults;
    @Autowired io.micrometer.core.instrument.MeterRegistry meterRegistry;
    @Autowired com.msa.order.global.config.monitoring.SagaMetricsConfig sagaMetrics;

    /** 실제 DB 롤백과 오래된 임대 결과 재전달이 성공 카운터를 부풀리지 않는지 확인합니다. */
    @Test
    void sagaMetricsOnlyCountCommittedChangesOnceAndSnapshotUsesDatabase() {
        var order = new PurchaseOrder(UUID.randomUUID(), UUID.randomUUID(), "metrics", UUID.randomUUID(), clock.instant().minusSeconds(90));
        order.state = RELEASING_STOCK;
        order.reservationId = UUID.randomUUID();
        order.totalAmount = 100L;
        order.expiresAt = clock.instant().plusSeconds(10);
        order.nextAttemptAt = clock.instant();
        tx.executeWithoutResult(status -> orders.saveAndFlush(order));
        var task = sagaStore.claim(order.id);
        var transition = meterRegistry.get("stockdrop.saga.transitions").tags("from", "RELEASING_STOCK", "to", "FAILED").counter();
        var compensation = meterRegistry.get("stockdrop.saga.compensations").tag("step", "STOCK_RELEASE").counter();
        double before = transition.count(), beforeCompensation = compensation.count();
        tx.executeWithoutResult(status -> {
            sagaStore.complete(task, new SagaOutcome(FAILED, null, null, "TEST"));
            assertThat(transition.count()).isEqualTo(before);
            status.setRollbackOnly();
        });
        assertThat(transition.count()).isEqualTo(before);
        assertThat(compensation.count()).isEqualTo(beforeCompensation);
        sagaMetrics.sample();
        assertThat(meterRegistry.get("stockdrop.saga.orders").tag("state", "RELEASING_STOCK").gauge().value()).isEqualTo(1);
        assertThat(meterRegistry.get("stockdrop.saga.oldest.in.progress.seconds").gauge().value()).isEqualTo(90);
        sagaStore.complete(task, new SagaOutcome(FAILED, null, null, "TEST"));
        sagaStore.complete(task, new SagaOutcome(FAILED, null, null, "TEST"));
        assertThat(transition.count()).isEqualTo(before + 1);
        assertThat(compensation.count()).isEqualTo(beforeCompensation + 1);
        sagaMetrics.sample();
        assertThat(meterRegistry.get("stockdrop.saga.in.progress").gauge().value()).isZero();
    }
    UUID buyer;
    UUID product;
    UUID option;
    UUID address;

    @BeforeEach
    void setup() {

        clock.set(Instant.parse("2030-01-01T00:00:00Z"));
        HTTP.reset(clock);
        jdbc.update("delete from orders.payment_result_receipts");
        jdbc.update("delete from orders.payment_attempts");
        jdbc.update("delete from orders.outbox_events");
        jdbc.update("delete from orders.order_history");
        jdbc.update("delete from orders.inquiry_images");
        jdbc.update("delete from orders.order_inquiry_messages");
        jdbc.update("delete from orders.order_inquiries");
        tx.executeWithoutResult(s -> orders.deleteAll());
        buyer = UUID.randomUUID();
        product = UUID.randomUUID();
        option = UUID.randomUUID();
        address = UUID.randomUUID();
    }

    /** 다른 서버의 HELD 임대와 배송지 변경, 두 취소를 실제 행 잠금으로 검증합니다. */
    @Test
    void cancellationInvalidatesHeldLeaseAndSerializesAddressAndDuplicateRequests() throws Exception {
        var o = create();
        tx.executeWithoutResult(st -> orders.lock(o.orderId()).orElseThrow().nextAttemptAt = clock.instant());
        var stale = sagaStore.claim(o.orderId());
        assertThat(stale).isNotNull();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var first = pool.submit(() -> { start.await(); writeStore.cancel(buyer, o.orderId()); return true; });
            var second = pool.submit(() -> { start.await(); writeStore.cancel(buyer, o.orderId()); return true; });
            var address = pool.submit(() -> {
                start.await();
                try { writeStore.address(buyer, o.orderId(), new OrderRequests.Address(UUID.randomUUID(), o.version()), null); }
                catch (OrderException expected) { /* 취소가 먼저면 배송지 변경을 거절합니다. */ }
                return true;
            });
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(address.get(10, TimeUnit.SECONDS)).isTrue();
        }
        sagaStore.complete(stale, new SagaOutcome(EXPIRED, null, null, "STALE"));
        sagaStore.retry(stale, "STALE");
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(RELEASING_STOCK);
        saga.recover();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(FAILED);
        assertThat(jdbc.queryForObject("select count(*) from orders.order_history where action='BUYER_CANCELLATION_REQUESTED'", Long.class)).isEqualTo(1L);
    }

    /** 쿠폰 스냅샷과 실패 이벤트 계약 및 HTTP 인증 경계를 유지합니다. */
    @Test
    void buyerCancellationEndpointAndLifecycleContract() throws Exception {
        var r = request();
        var held = commands.create(buyer, new OrderRequests.Create(r.requestKey(), r.productId(), r.items(), r.addressId(), UUID.randomUUID()), "fixture-buyer-token");
        mvc.perform(post("/api/v1/orders/{id}/cancellation", held.orderId())).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/orders/{id}/cancellation", held.orderId())
                .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString())).authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/orders/{id}/cancellation", held.orderId())
                .with(jwt().jwt(j -> j.subject(buyer.toString())).authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                .andExpect(status().isAccepted()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.state").value("RELEASING_STOCK"));
        saga.recover();
        var payload = jdbc.queryForObject("select payload from orders.outbox_events where topic='stockdrop.orders.lifecycle.v1' and payload::jsonb->>'phase'='FAILED'", String.class);
        assertThat(payload).contains("\"failureCode\":\"BUYER_CANCELED\"", "\"paymentStarted\":false", "\"couponApplied\":true");
        assertThat(commandCount("APPROVE")).isZero();
    }

    /** 상품 원본이 결제 처리 중이면 불일치한 로컬 취소가 있어도 절대 반환하지 않습니다. */
    @Test
    void cancellationCannotReleasePaymentProcessingReservation() {
        var o = create();
        var reservation = HTTP.reservations.get(o.orderId());
        productClient.begin(reservation.id(), UUID.randomUUID());
        commands.cancel(buyer, o.orderId());
        saga.recover();
        assertThat(HTTP.reservations.get(o.orderId()).status()).isEqualTo("PAYMENT_PROCESSING");
        assertThat(HTTP.releaseCalls.get()).isZero();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(RELEASING_STOCK);
        assertThat(orders.findById(o.orderId()).orElseThrow().lastFailureCode).isEqualTo("BUYER_CANCELED");
    }

    /** 실제 DB 행 잠금으로 취소와 결제 시작이 한 쪽만 성공하는지 검증합니다. */
    @Test
    void cancellationAndPaymentRaceHasSingleWinner() throws Exception {
        for (int round = 0; round < 12; round++) {
            var o = create();
            var start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var cancel = pool.submit(() -> {
                    start.await();
                    try { writeStore.cancel(buyer, o.orderId()); return true; }
                    catch (OrderException e) { return false; }
                });
                var pay = pool.submit(() -> {
                    start.await();
                    try { writeStore.payment(buyer, o.orderId(), payment()); return true; }
                    catch (OrderException e) { return false; }
                });
                start.countDown();
                assertThat(cancel.get(10, TimeUnit.SECONDS) ^ pay.get(10, TimeUnit.SECONDS)).isTrue();
            }
            var saved = orders.findById(o.orderId()).orElseThrow();
            assertThat(saved.state).isIn(RELEASING_STOCK, STARTING_PAYMENT);
            if (saved.state == RELEASING_STOCK) {
                assertThat(saved.paymentAttemptId).isNull();
                saga.advance(o.orderId());
                assertThat(commandCount("APPROVE")).isZero();
            }
        }
    }

    /** 접수 이후 응답 유실과 재시작, 중복 완료에도 FAILED 이벤트는 하나만 남습니다. */
    @Test
    void cancellationIsAsynchronousIdempotentAndRecoversAfterLeaseLoss() {
        var o = create();
        int releases = HTTP.releaseCalls.get();
        assertThat(commands.cancel(buyer, o.orderId()).state()).isEqualTo(RELEASING_STOCK);
        assertThat(HTTP.releaseCalls.get()).isEqualTo(releases);
        commands.cancel(buyer, o.orderId());
        assertThatThrownBy(() -> commands.payment(buyer, o.orderId(), payment())).isInstanceOf(OrderException.class);
        assertThatThrownBy(() -> commands.cancel(UUID.randomUUID(), o.orderId())).isInstanceOf(OrderException.class);
        var stale = sagaStore.claim(o.orderId());
        sagaStore.retry(stale, "PRODUCT_UNAVAILABLE");
        assertThat(orders.findById(o.orderId()).orElseThrow().lastFailureCode).isEqualTo("BUYER_CANCELED");
        clock.set(o.expiresAt().plusSeconds(31));
        var lost = sagaStore.claim(o.orderId());
        // 상품 반환 직후 서버가 죽어 DB 완료를 기록하지 못한 경우도 같은 예약으로 복구합니다.
        productClient.release(lost.reservationId(), null, false);
        clock.set(clock.instant().plusSeconds(31));
        saga.recover();
        sagaStore.complete(lost, new SagaOutcome(EXPIRED, null, null, "STALE"));
        assertThat(commands.cancel(buyer, o.orderId()).state()).isEqualTo(FAILED);
        assertThat(HTTP.releaseCalls.get()).isEqualTo(releases + 1);
        assertThat(commandCount("APPROVE")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from orders.outbox_events where payload::jsonb ->> 'phase' = 'FAILED'", Long.class)).isEqualTo(1L);
        assertThat(orders.findById(o.orderId()).orElseThrow().lastFailureCode).isEqualTo("BUYER_CANCELED");
    }

    /** 예약 중과 만료 경계, 결제 시작 이후는 취소하지 않습니다. */
    @Test
    void cancellationRejectsReservingExpiredAndPaymentStarted() {
        UUID reserving = writeStore.create(buyer, request(), "hash", null);
        assertThatThrownBy(() -> commands.cancel(buyer, reserving)).isInstanceOf(OrderException.class);
        var o = create();
        writeStore.payment(buyer, o.orderId(), payment());
        assertThatThrownBy(() -> commands.cancel(buyer, o.orderId())).isInstanceOf(OrderException.class);
        var expiring = create();
        clock.set(expiring.expiresAt());
        var stale = sagaStore.claim(expiring.orderId());
        assertThatThrownBy(() -> commands.cancel(buyer, expiring.orderId())).isInstanceOf(OrderException.class);
        sagaStore.complete(stale, new SagaOutcome(EXPIRED, null, null, "PAYMENT_DEADLINE_EXCEEDED"));
        assertThatThrownBy(() -> commands.cancel(buyer, expiring.orderId())).isInstanceOf(OrderException.class);
    }

    @Test
    void legacyNoCouponRequestHashAndHeldPaymentRemainCompatible() throws Exception {
        var r = request();
        var held = commands.create(buyer, r, "fixture-buyer-token");
        String legacy =
                r.productId()
                        + ":"
                        + r.addressId()
                        + ":"
                        + r.items().stream()
                                .sorted(Comparator.comparing(OrderRequests.Item::optionId))
                                .map(i -> i.optionId() + "=" + i.quantity())
                                .toList();
        String hash =
                HexFormat.of()
                        .formatHex(
                                java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(
                                                legacy.getBytes(
                                                        java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(orders.findById(held.orderId()).orElseThrow().requestHash).isEqualTo(hash);
        assertThat(commands.create(buyer, r, "fixture-buyer-token").orderId())
                .isEqualTo(held.orderId());
        tx.executeWithoutResult(s -> orders.lock(held.orderId()).orElseThrow().itemsAmount = null);
        commands.payment(
                buyer,
                held.orderId(),
                new OrderRequests.Payment(
                        UUID.randomUUID(),
                        "fixture-payment-key",
                        true,
                        "checkout-v1",
                        new OrderRequests.Analytics(UUID.randomUUID(), "123.456", "123")));
        var command =
                jdbc.queryForObject(
                        "select payload from orders.outbox_events where"
                            + " topic='stockdrop.payment.commands.private.v1' and"
                            + " payload::jsonb->>'action'='APPROVE'",
                        String.class);
        assertThat(command).doesNotContain("analytics");
    }

    @Test
    void couponFollowsReservationAndMembershipDiscountAndLifecyclePreservesSnapshot() {
        var original = request();
        var request =
                new OrderRequests.Create(
                        original.requestKey(),
                        original.productId(),
                        original.items(),
                        original.addressId(),
                        UUID.randomUUID());
        var held =
                commands.create(
                        buyer,
                        request,
                        "fixture-buyer-token",
                        new MembershipBenefit(true, clock.instant().plusSeconds(600), 1));
        assertThat(held.state()).isEqualTo(HELD);
        assertThat(held.couponState()).isEqualTo("LOCKED");
        assertThat(held.itemsAmount()).isEqualTo(held.unitPrice() * 3);
        assertThat(held.totalAmount()).isEqualTo(Math.max(100, held.itemsAmount() - 3000));
        assertThat(HTTP.couponCalls.get()).isEqualTo(1);
        var lifecycle =
                jdbc.queryForObject(
                        "select payload from orders.outbox_events where"
                                + " topic='stockdrop.orders.lifecycle.v1' and"
                                + " payload::jsonb->>'phase'='HELD'",
                        String.class);
        assertThat(lifecycle)
                .contains("\"couponApplied\":true")
                .doesNotContain("address", "paymentKey");
        assertThat(
                        jdbc.queryForList(
                                "select distinct partition_key from orders.outbox_events where"
                                        + " topic='stockdrop.orders.lifecycle.v1' and"
                                        + " payload::jsonb->>'buyerId'=?",
                                String.class,
                                buyer.toString()))
                .containsExactly(buyer.toString());
        assertThatThrownBy(
                        () ->
                                commands.create(
                                        buyer,
                                        new OrderRequests.Create(
                                                request.requestKey(),
                                                request.productId(),
                                                request.items(),
                                                request.addressId(),
                                                UUID.randomUUID()),
                                        "fixture-buyer-token"))
                .isInstanceOf(OrderException.class);
        var payment =
                new OrderRequests.Payment(
                        UUID.randomUUID(),
                        "fixture-payment-key",
                        true,
                        "checkout-v1",
                        new OrderRequests.Analytics(UUID.randomUUID(), "123.456", "123"));
        commands.payment(buyer, held.orderId(), payment);
        var command =
                jdbc.queryForObject(
                        "select payload from orders.outbox_events where"
                                + " topic='stockdrop.payment.commands.private.v1' and"
                                + " payload::jsonb->>'action'='APPROVE'",
                        String.class);
        assertThat(command).contains("analyticsId", "couponDiscount");
        result(held.orderId(), PaymentReply.Status.APPROVED, clock.instant());
        saga.advance(held.orderId());
        var terminal =
                jdbc.queryForObject(
                        "select payload from orders.outbox_events where"
                                + " topic='stockdrop.orders.lifecycle.v1' and"
                                + " payload::jsonb->>'phase'='CONFIRMED'",
                        String.class);
        assertThat(terminal).contains("\"couponDiscount\":2900");
    }

    @Test
    void couponRejectionOrFourUnknownRepliesContinueWithoutCoupon() {
        for (String mode : List.of("REJECTED", "DOWN")) {
            HTTP.couponMode = mode;
            var original = request();
            var response =
                    commands.create(
                            buyer,
                            new OrderRequests.Create(
                                    UUID.randomUUID(),
                                    product,
                                    original.items(),
                                    address,
                                    UUID.randomUUID()),
                            "fixture-buyer-token");
            for (int i = 0; i < 3 && response.state() == RESERVING; i++) {
                clock.set(clock.instant().plusSeconds(61));
                saga.advance(response.orderId());
                response = queries.buyer(buyer, response.orderId());
            }
            assertThat(response.state()).isEqualTo(HELD);
            assertThat(response.couponState())
                    .isEqualTo(mode.equals("DOWN") ? "SKIPPED" : "REJECTED");
            assertThat(response.couponDiscount()).isZero();
            assertThat(response.totalAmount())
                    .isEqualTo(response.itemsAmount() + response.effectiveShippingFee());
        }
    }

    @Test
    void memberPriceAndQualificationAreFixedOnFirstRequest() {

        var request = request();
        var member = new MembershipBenefit(true, clock.instant().plusSeconds(60), 7);
        var first = commands.create(buyer, request, "fixture-buyer-token", member);
        assertThat(first.shippingFee()).isEqualTo(3000L);
        assertThat(first.originalShippingFee()).isEqualTo(3000L);
        assertThat(first.membershipShippingDiscount()).isEqualTo(3000L);
        assertThat(first.effectiveShippingFee()).isZero();
        assertThat(first.totalAmount()).isEqualTo(first.unitPrice() * 3);

        var replay = commands.create(buyer, request, "fixture-buyer-token");
        assertThat(replay.totalAmount()).isEqualTo(first.totalAmount());
        assertThat(orders.findById(first.orderId()).orElseThrow().membershipSourceVersion)
                .isEqualTo(7L);
    }

    OrderRequests.Create request() {
        return new OrderRequests.Create(
                UUID.randomUUID(),
                product,
                List.of(
                        new OrderRequests.Item(option, 2),
                        new OrderRequests.Item(UUID.randomUUID(), 1)),
                address);
    }

    CheckoutResponse create() {
        return commands.create(buyer, request(), "fixture-buyer-token");
    }

    OrderRequests.Payment payment() {
        return new OrderRequests.Payment(
                UUID.randomUUID(), "fixture-payment-key", true, "checkout-v1");
    }

    CheckoutResponse paid() {
        var o = create();
        commands.payment(buyer, o.orderId(), payment());
        return result(o.orderId(), PaymentReply.Status.APPROVED, clock.instant());
    }

    @Test
    void unexpectedTermsVersionCannotStartPayment() {
        var o = create();
        assertThatThrownBy(
                        () ->
                                commands.payment(
                                        buyer,
                                        o.orderId(),
                                        new OrderRequests.Payment(
                                                UUID.randomUUID(),
                                                "fixture-key",
                                                true,
                                                "unrecognized-version")))
                .isInstanceOf(OrderException.class);
        assertThat(HTTP.approveCalls.get()).isZero();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(HELD);
    }

    @Test
    void multipleOptionsUseSourcePriceAndOneShippingFee() {
        var o = create();
        assertThat(o.state()).isEqualTo(HELD);
        assertThat(o.items()).hasSize(2);
        assertThat(o.totalAmount()).isEqualTo(6000L);
        assertThat(o.shippingFee()).isEqualTo(3000L);
        assertThat(o.dispatchBusinessDays()).isEqualTo(3);
        assertThat(o.sellerId()).isEqualTo(HTTP.seller);
        assertThat(o.expiresAt()).isEqualTo(clock.instant().plusSeconds(300));
        assertThat(HTTP.productAuthenticated.get()).isTrue();
        assertThat(HTTP.accountAuthenticated.get()).isTrue();
    }

    @Test
    void duplicateOrderDoesNotExtendReservationAndChangedRequestIsRejected() {
        var r = request();
        var first = commands.create(buyer, r, "fixture-buyer-token");
        clock.set(clock.instant().plusSeconds(60));
        var second = commands.create(buyer, r, "fixture-buyer-token");
        assertThat(second.orderId()).isEqualTo(first.orderId());
        assertThat(second.expiresAt()).isEqualTo(first.expiresAt());
        assertThat(HTTP.reserveCalls.get()).isEqualTo(1);
        var changed =
                new OrderRequests.Create(
                        r.requestKey(),
                        product,
                        List.of(new OrderRequests.Item(option, 1)),
                        address);
        assertThatThrownBy(() -> commands.create(buyer, changed, "fixture-buyer-token"))
                .isInstanceOf(OrderException.class);
    }

    @Test
    void concurrentDuplicateCreatesOnlyOneOrderAndReservation() throws Exception {
        var r = request();
        var pool = Executors.newFixedThreadPool(5);
        try {
            List<Callable<UUID>> calls = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                calls.add(() -> commands.create(buyer, r, "fixture-buyer-token").orderId());
            }
            var ids = new HashSet<UUID>();
            for (var result : pool.invokeAll(calls)) {
                ids.add(result.get());
            }
            assertThat(ids).hasSize(1);
            assertThat(orders.count()).isEqualTo(1);
            assertThat(HTTP.reservations).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reserveResponseLossIsRecoveredWithSameOrderAndDeadline() {
        HTTP.reserveReplyLost = true;
        var first = create();
        if (first.state() == RESERVING) {
            clock.set(clock.instant().plusSeconds(65));
            saga.recover();
        }
        var restored = queries.buyer(buyer, first.orderId());
        assertThat(restored.state()).isEqualTo(HELD);
        assertThat(HTTP.reservations).hasSize(1);
        assertThat(restored.expiresAt()).isEqualTo(Instant.parse("2030-01-01T00:05:00Z"));
    }

    /** 주문 생성과 첫 Saga 전이가 같은 조회 버전으로 발행되지 않는지 실제 Outbox 행으로 확인합니다. */
    @Test
    void createThenHeldPublishesStrictlyIncreasingProjectionVersions() {
        var o = create();
        assertThat(o.state()).isEqualTo(HELD);
        assertThat(privateVersions(o.orderId()))
                .containsExactly(Map.entry(1L, "RESERVING"), Map.entry(2L, "HELD"));
        assertThat(orders.findById(o.orderId()).orElseThrow().projectionVersion).isEqualTo(2);
    }

    @Test
    void createThenFailedPublishesStrictlyIncreasingProjectionVersions() {
        HTTP.stockDenied = true;
        var o = create();
        assertThat(o.state()).isEqualTo(FAILED);
        assertThat(privateVersions(o.orderId()))
                .containsExactly(Map.entry(1L, "RESERVING"), Map.entry(2L, "FAILED"));
    }

    @Test
    void createThenRetryAndRecoveryKeepProjectionVersionsStrictlyIncreasing() {
        HTTP.reserveReplyLost = true;
        var o = create();
        assertThat(o.state()).isEqualTo(RESERVING);
        clock.set(clock.instant().plusSeconds(65));
        saga.recover();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(HELD);
        assertThat(privateVersions(o.orderId()))
                .containsExactly(
                        Map.entry(1L, "RESERVING"),
                        Map.entry(2L, "RESERVING"),
                        Map.entry(3L, "HELD"));
    }

    /** 결제 결과 반영처럼 한 요청이 여러 전이를 기록해도 버전은 빠짐없이 1씩 증가합니다. */
    @Test
    void paidOrderPublishesGaplessStrictlyIncreasingProjectionVersions() {
        var o = paid();
        saga.advance(o.orderId());
        var versions = privateVersions(o.orderId());
        assertThat(versions.getLast().getValue()).isEqualTo("CONFIRMED");
        assertThat(versions.stream().map(Map.Entry::getKey).toList())
                .isEqualTo(
                        java.util.stream.LongStream.rangeClosed(1, versions.size())
                                .boxed()
                                .toList());
        assertThat(orders.findById(o.orderId()).orElseThrow().projectionVersion)
                .isEqualTo(versions.size());
    }

    /** 조회 이벤트의 aggregateVersion과 상태를 버전 순으로 읽습니다. 같은 버전이 두 번 나오면 실패합니다. */
    List<Map.Entry<Long, String>> privateVersions(UUID orderId) {
        return jdbc.query(
                "select (payload::jsonb->>'aggregateVersion')::bigint as v,"
                        + " payload::jsonb->'order'->>'state' as s from orders.outbox_events"
                        + " where topic='stockdrop.orders.private.v1' and partition_key=?"
                        + " order by v",
                (rs, i) -> Map.entry(rs.getLong("v"), rs.getString("s")),
                orderId.toString());
    }

    @Test
    void stockRejectionNeverCallsPayment() {
        HTTP.stockDenied = true;
        var o = create();
        assertThat(o.state()).isEqualTo(FAILED);
        assertThat(HTTP.approveCalls.get()).isZero();
        assertThat(o.failureCode()).isEqualTo("PRODUCT_STOCK");
    }

    @Test
    void purchaseLimitRejectionPersistsDetailsForCheckoutPolling() {
        // 업무 거절은 재시도나 결제 없이 끝내며 폴링에도 원인을 유지합니다.
        HTTP.stockDenied = true;
        HTTP.stockDeniedCode = "PRODUCT_PURCHASE_LIMIT_EXCEEDED";
        var created = create();
        assertThat(created.state()).isEqualTo(FAILED);
        var checkout = queries.buyer(buyer, created.orderId());
        assertThat(checkout.failureCode()).isEqualTo("PRODUCT_PURCHASE_LIMIT_EXCEEDED");
        assertThat(checkout.purchaseLimit()).isEqualTo(3);
        assertThat(checkout.remainingPurchaseQuantity()).isEqualTo(1);
        clock.set(clock.instant().plusSeconds(65));
        saga.recover();
        assertThat(HTTP.reserveCalls.get()).isEqualTo(1);
        assertThat(HTTP.approveCalls.get()).isZero();
        assertThat(commandCount("APPROVE")).isZero();
    }

    @Test
    void sellerOwnProductRejectionFailsWithoutRetry() {
        HTTP.stockDenied = true;
        HTTP.stockDeniedCode = "PRODUCT_SELF_PURCHASE";
        var o = create();
        // 재시도 대상이 아니라 즉시 실패로 확정되어야 프론트가 바로 안내할 수 있습니다.
        assertThat(o.state()).isEqualTo(FAILED);
        assertThat(o.failureCode()).isEqualTo("PRODUCT_SELF_PURCHASE");
        assertThat(HTTP.approveCalls.get()).isZero();
        // 복구 작업이 돌아도 다시 확보하거나 결제 명령을 남기지 않습니다.
        clock.set(clock.instant().plusSeconds(65));
        saga.recover();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(FAILED);
        assertThat(HTTP.reserveCalls.get()).isEqualTo(1);
        assertThat(commandCount("APPROVE")).isZero();
    }

    @Test
    void mvcRejectsAdminOrderBeforeCreatingIt() throws Exception {
        long before = orders.count();
        mvc.perform(
                        post("/api/v1/orders")
                                .with(
                                        jwt().jwt(
                                                        j ->
                                                                j.subject(buyer.toString())
                                                                        .claim(
                                                                                "roles",
                                                                                List.of(
                                                                                        "ADMIN",
                                                                                        "BUYER")))
                                                .authorities(
                                                        new SimpleGrantedAuthority("ROLE_BUYER"),
                                                        new SimpleGrantedAuthority("ROLE_ADMIN")))
                                .contentType("application/json")
                                .content(json.writeValueAsString(request())))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ORDER_FORBIDDEN"));
        assertThat(orders.count()).isEqualTo(before);
        assertThat(HTTP.reserveCalls.get()).isZero();
    }

    @Test
    void accountFailureDoesNotCreateOrder() {
        HTTP.accountUnavailable = true;
        assertThatThrownBy(this::create)
                .isInstanceOf(com.msa.order.domain.order.client.RemoteFailure.class);
        assertThat(orders.count()).isZero();
        assertThat(HTTP.reserveCalls.get()).isZero();
    }

    @Test
    void duplicateOptionIsRejectedBeforeRemoteCalls() {
        var r =
                new OrderRequests.Create(
                        UUID.randomUUID(),
                        product,
                        List.of(
                                new OrderRequests.Item(option, 1),
                                new OrderRequests.Item(option, 2)),
                        address);
        assertThatThrownBy(() -> commands.create(buyer, r, "fixture-buyer-token"))
                .isInstanceOf(OrderException.class);
        assertThat(orders.count()).isZero();
        assertThat(HTTP.reserveCalls.get()).isZero();
    }

    @Test
    void paymentWithinDeadlineConfirmsOrderAndRetryDoesNotApproveAgain() {
        var o = create();
        var r = payment();
        commands.payment(buyer, o.orderId(), r);
        var done = result(o.orderId(), PaymentReply.Status.APPROVED, clock.instant());
        assertThat(done.state()).isEqualTo(CONFIRMED);
        assertThat(done.delivery()).isEqualTo(PurchaseOrder.Delivery.PREPARING);
        commands.payment(buyer, o.orderId(), r);
        assertThat(commandCount("APPROVE")).isEqualTo(1);
        assertThat(HTTP.reservations.get(o.orderId()).status()).isEqualTo("CONFIRMED");
        assertThat(orders.findById(o.orderId()).orElseThrow().paymentKey).isNull();
        assertThatThrownBy(
                        () ->
                                commands.payment(
                                        buyer,
                                        o.orderId(),
                                        new OrderRequests.Payment(
                                                r.requestKey(),
                                                "changed-key",
                                                true,
                                                r.termsVersion())))
                .isInstanceOf(OrderException.class);
    }

    @Test
    void approvalReplyLossQueriesResultWithoutApprovingAgain() {
        var o = create();
        // 결과 이벤트가 아직 도착하지 않은 상황을 재현합니다.
        var result = commands.payment(buyer, o.orderId(), payment());
        assertThat(result.state()).isEqualTo(VERIFYING_PAYMENT);
        clock.set(clock.instant().plusSeconds(65));
        saga.recover();
        result(o.orderId(), PaymentReply.Status.APPROVED, Instant.parse("2030-01-01T00:00:00Z"));
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(CONFIRMED);
        assertThat(commandCount("APPROVE")).isEqualTo(1);
        assertThat(commandCount("CHECK")).isGreaterThan(0);
    }

    @Test
    void uncertainPaymentIsNotReleasedEvenAfterFiveMinutesAndCanConfirmLateResponse() {
        var o = create();
        HTTP.paymentStatus = PaymentReply.Status.PENDING;
        var result = commands.payment(buyer, o.orderId(), payment());
        assertThat(result.state()).isEqualTo(VERIFYING_PAYMENT);
        clock.set(clock.instant().plusSeconds(301));
        saga.recover();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(VERIFYING_PAYMENT);
        assertThat(HTTP.releaseCalls.get()).isZero();
        assertThat(HTTP.reservations.get(o.orderId()).status()).isEqualTo("PAYMENT_PROCESSING");
        result(o.orderId(), PaymentReply.Status.APPROVED, Instant.parse("2030-01-01T00:00:00Z"));
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(CONFIRMED);
    }

    @Test
    void actualLateApprovalIsCompensatedBeforeRelease() {
        var o = create();
        commands.payment(buyer, o.orderId(), payment());
        var pending = result(o.orderId(), PaymentReply.Status.APPROVED, o.expiresAt());
        assertThat(pending.state()).isEqualTo(COMPENSATING_PAYMENT);
        var done = result(o.orderId(), PaymentReply.Status.CANCELED, o.expiresAt());
        assertThat(done.state()).isEqualTo(FAILED);
        assertThat(commandCount("CANCEL")).isEqualTo(1);
        assertThat(HTTP.releaseCalls.get()).isEqualTo(1);
        assertThat(HTTP.reservations.get(o.orderId()).status()).isEqualTo("RELEASED");
    }

    @Test
    void declinedPaymentReleasesStock() {
        var o = create();
        HTTP.paymentStatus = PaymentReply.Status.DECLINED;
        commands.payment(buyer, o.orderId(), payment());
        assertThat(result(o.orderId(), PaymentReply.Status.DECLINED, null).state())
                .isEqualTo(FAILED);
        assertThat(HTTP.releaseCalls.get()).isEqualTo(1);
    }

    @Test
    void noPaymentExpiresAndCannotStartPaymentAtBoundary() {
        var o = create();
        clock.set(o.expiresAt());
        assertThatThrownBy(() -> commands.payment(buyer, o.orderId(), payment()))
                .isInstanceOf(OrderException.class);
        saga.recover();
        assertThat(queries.buyer(buyer, o.orderId()).state()).isEqualTo(EXPIRED);
        assertThat(HTTP.approveCalls.get()).isZero();
    }

    @Test
    void crashedLeaseCanBeReclaimedAndStaleCompletionCannotOverwrite() {
        var r = request();
        UUID id =
                writeStore.create(
                        buyer,
                        r,
                        "synthetic-hash",
                        new ShippingAddress("테스트", "00000000000", "00000", "합성 주소", "", ""));
        var old = sagaStore.claim(id);
        assertThat(old).isNotNull();
        assertThat(sagaStore.claim(id)).isNull();
        clock.set(clock.instant().plusSeconds(31));
        saga.advance(id);
        assertThat(queries.buyer(buyer, id).state()).isEqualTo(HELD);
        sagaStore.complete(old, new SagaOutcome(FAILED, null, null, "STALE"));
        assertThat(queries.buyer(buyer, id).state()).isEqualTo(HELD);
    }

    @Test
    void buyerAndSellerOwnershipIsEnforced() {
        var o = create();
        assertThatThrownBy(() -> queries.buyer(UUID.randomUUID(), o.orderId()))
                .isInstanceOf(OrderException.class);
        assertThatThrownBy(() -> commands.payment(UUID.randomUUID(), o.orderId(), payment()))
                .isInstanceOf(OrderException.class);
        assertThatThrownBy(
                        () ->
                                commands.shipment(
                                        UUID.randomUUID(),
                                        o.orderId(),
                                        new OrderRequests.Shipment("테스트 택배", "12345", o.version())))
                .isInstanceOf(OrderException.class);
    }

    @Test
    void addressSnapshotCanChangeOnlyBeforePayment() {
        var o = create();
        commands.address(
                buyer,
                o.orderId(),
                new OrderRequests.Address(UUID.randomUUID(), o.version()),
                "fixture-buyer-token");
        var refreshed = queries.buyer(buyer, o.orderId());
        commands.payment(buyer, o.orderId(), payment());
        assertThatThrownBy(
                        () ->
                                commands.address(
                                        buyer,
                                        o.orderId(),
                                        new OrderRequests.Address(
                                                UUID.randomUUID(), refreshed.version()),
                                        "fixture-buyer-token"))
                .isInstanceOf(OrderException.class);
    }

    @Test
    void sellerShipmentThenManualDeliveryDoesNotMeanSettlement() {
        var o = paid();
        var request = new OrderRequests.Shipment("테스트 택배", "TEST-12345", o.version());
        var shipped = commands.shipment(HTTP.seller, o.orderId(), request);
        commands.shipment(HTTP.seller, o.orderId(), request);
        assertThat(shipped.delivery()).isEqualTo(PurchaseOrder.Delivery.SHIPPING);
        var done =
                commands.deliver(
                        HTTP.seller, o.orderId(), new OrderRequests.Delivery(shipped.version()));
        assertThat(done.delivery()).isEqualTo(PurchaseOrder.Delivery.DELIVERED);
        assertThat(done.state()).isEqualTo(CONFIRMED);
        assertThat(HTTP.compensationCalls.get()).isZero();
    }

    @Test
    void buyerConfirmsPurchaseOnlyAfterDeliveryAndOnce() {
        var o = paid();
        assertThatThrownBy(() -> commands.confirmPurchase(buyer, o.orderId()))
                .isInstanceOf(OrderException.class);
        var shipped =
                commands.shipment(
                        HTTP.seller,
                        o.orderId(),
                        new OrderRequests.Shipment("테스트 택배", "TEST-1", o.version()));
        commands.deliver(HTTP.seller, o.orderId(), new OrderRequests.Delivery(shipped.version()));
        assertThatThrownBy(() -> commands.confirmPurchase(UUID.randomUUID(), o.orderId()))
                .isInstanceOf(OrderException.class);
        var confirmed = commands.confirmPurchase(buyer, o.orderId());
        assertThat(confirmed.purchaseConfirmedAt()).isNotNull();
        var again = commands.confirmPurchase(buyer, o.orderId());
        assertThat(again.purchaseConfirmedAt()).isEqualTo(confirmed.purchaseConfirmedAt());
    }

    @Test
    void deliveredOrderIsAutoConfirmedOnlyAfterSevenDays() {
        var o = paid();
        var shipped =
                commands.shipment(
                        HTTP.seller,
                        o.orderId(),
                        new OrderRequests.Shipment("테스트 택배", "TEST-2", o.version()));
        commands.deliver(HTTP.seller, o.orderId(), new OrderRequests.Delivery(shipped.version()));
        clock.set(clock.instant().plus(java.time.Duration.ofDays(6)));
        autoConfirm.run();
        assertThat(queries.buyer(buyer, o.orderId()).purchaseConfirmedAt()).isNull();
        clock.set(clock.instant().plus(java.time.Duration.ofDays(2)));
        autoConfirm.run();
        assertThat(queries.buyer(buyer, o.orderId()).purchaseConfirmedAt()).isNotNull();
    }

    @Test
    void shipmentBeforePaymentAndSkippingDeliveryStatesAreRejected() {
        var o = create();
        assertThatThrownBy(
                        () ->
                                commands.shipment(
                                        HTTP.seller,
                                        o.orderId(),
                                        new OrderRequests.Shipment("택배", "123", o.version())))
                .isInstanceOf(OrderException.class);
        var p = commands.payment(buyer, o.orderId(), payment());
        assertThatThrownBy(
                        () ->
                                commands.deliver(
                                        HTTP.seller,
                                        p.orderId(),
                                        new OrderRequests.Delivery(p.version())))
                .isInstanceOf(OrderException.class);
    }

    @Test
    void inquiryIsPrivateAndSellerAnswersDoNotBecomeProductFaq() {
        var o = paid();
        var r = new InquiryRequests.Create(UUID.randomUUID(), "배송", "합성 문의", List.of());
        var inquiry = inquiries.create(buyer, o.orderId(), r);
        assertThat(inquiries.create(buyer, o.orderId(), r).id()).isEqualTo(inquiry.id());
        var answer = new InquiryRequests.Message(UUID.randomUUID(), "합성 답변");
        inquiries.message(HTTP.seller, o.orderId(), inquiry.id(), true, answer);
        var repeated = inquiries.message(HTTP.seller, o.orderId(), inquiry.id(), true, answer);
        assertThat(repeated.messages()).hasSize(2);
        assertThatThrownBy(() -> inquiries.get(UUID.randomUUID(), o.orderId(), inquiry.id(), false))
                .isInstanceOf(InquiryException.class);
        assertThat(
                        jdbc.queryForObject(
                                "select count(*) from orders.outbox_events where topic ="
                                        + " 'stockdrop.orders.inquiries.private.v1'",
                                Long.class))
                .isEqualTo(2);
    }

    @Test
    void orderAndOutboxRollbackTogetherAndSensitiveKeyIsExcluded() {
        var o = paid();
        String all =
                String.join(
                        "",
                        jdbc.queryForList(
                                "select payload from orders.outbox_events where topic <>"
                                        + " 'stockdrop.payment.commands.private.v1'",
                                String.class));
        assertThat(all)
                .doesNotContain("paymentKey", "fixture-payment-key", "leaseToken", "Authorization");
        long before = jdbc.queryForObject("select count(*) from orders.outbox_events", Long.class);
        assertThatThrownBy(
                        () ->
                                tx.executeWithoutResult(
                                        status -> {
                                            var entity = orders.lock(o.orderId()).orElseThrow();
                                            entity.carrier = "롤백 대상";
                                            journal.changed(entity, "ROLLBACK_TEST", buyer);
                                            throw new IllegalStateException("rollback");
                                        }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("select count(*) from orders.outbox_events", Long.class))
                .isEqualTo(before);
        assertThat(orders.findById(o.orderId()).orElseThrow().carrier).isNull();
    }

    @Test
    void mvcRejectsAnonymousWrongRoleInvalidInputAndForgedUserHeader() throws Exception {
        mvc.perform(
                        post("/api/v1/orders")
                                .header("X-User-Id", buyer)
                                .contentType("application/json")
                                .content(json.writeValueAsString(request())))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        post("/api/v1/orders")
                                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SELLER")))
                                .contentType("application/json")
                                .content(json.writeValueAsString(request())))
                .andExpect(status().isForbidden());
        var invalid =
                new OrderRequests.Create(
                        UUID.randomUUID(),
                        product,
                        List.of(new OrderRequests.Item(option, 0)),
                        address);
        mvc.perform(
                        post("/api/v1/orders")
                                .with(
                                        jwt().jwt(j -> j.subject(buyer.toString()))
                                                .authorities(
                                                        new SimpleGrantedAuthority("ROLE_BUYER")))
                                .contentType("application/json")
                                .content(json.writeValueAsString(invalid)))
                .andExpect(status().isBadRequest());
        mvc.perform(
                        get("/api/v1/orders")
                                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_BUYER"))))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void mvcCheckoutAndOpenApiContainOnlySupportedOperations() throws Exception {
        var o = create();
        mvc.perform(
                        get("/api/v1/orders/" + o.orderId() + "/checkout")
                                .with(
                                        jwt().jwt(j -> j.subject(buyer.toString()))
                                                .authorities(
                                                        new SimpleGrantedAuthority("ROLE_BUYER"))))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.data.totalAmount").value(6000));
        String spec =
                mvc.perform(get("/v3/api-docs"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(spec)
                .contains("/api/v1/orders", "/shipment", "/inquiries")
                .doesNotContain("/returns", "/cancellations", "arrivalDate", "firstComeRank");
        // 요청 주소 DTO와 응답 주소 DTO가 같은 Swagger 스키마로 합쳐지지 않게 검증합니다.
        var schemas = json.readTree(spec).path("components").path("schemas");
        assertThat(schemas.path("Address").path("properties").has("addressId")).isTrue();
        assertThat(schemas.path("ShippingAddressResponse").path("properties").has("recipientName"))
                .isTrue();
        var path = java.nio.file.Path.of("build/generated/order-command.openapi.json");
        java.nio.file.Files.createDirectories(path.getParent());
        java.nio.file.Files.writeString(path, spec);
    }

    CheckoutResponse result(UUID id, PaymentReply.Status status, Instant approvedAt) {
        var o = orders.findById(id).orElseThrow();
        long version =
                jdbc.queryForObject(
                        "select result_version + 1 from orders.payment_attempts where id = ?",
                        Long.class,
                        o.paymentAttemptId);
        var event =
                new com.msa.order.domain.payment.dto.response.PaymentResultEvent(
                        UUID.randomUUID(),
                        1,
                        "PAYMENT_RESULT",
                        id,
                        o.paymentAttemptId,
                        o.totalAmount,
                        version,
                        status,
                        approvedAt,
                        clock.instant());
        paymentResults.apply(o.paymentAttemptId.toString(), json.writeValueAsBytes(event));
        saga.advance(id);
        return queries.buyer(buyer, id);
    }

    long commandCount(String action) {
        return jdbc.queryForObject(
                "select count(*) from orders.outbox_events where topic ="
                    + " 'stockdrop.payment.commands.private.v1' and payload::jsonb->>'action' = ?",
                Long.class,
                action);
    }
}
