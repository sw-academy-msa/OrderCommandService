package com.msa.order.domain.order.saga.service.impl;

import static com.msa.order.domain.order.entity.PurchaseOrder.State.*;

import com.msa.order.domain.order.command.service.OrderJournal;
import com.msa.order.domain.order.entity.*;
import com.msa.order.domain.order.repository.OrderRepository;
import com.msa.order.domain.order.saga.dto.response.*;
import com.msa.order.domain.order.saga.service.SagaStore;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.stream.Collectors;

/** 복제본/재시작 경합은 DB 임대 토큰으로 보호하고 오래된 HTTP 결과는 버립니다. */
@Service
@Transactional(timeout = 5)
public class SagaStoreImpl implements SagaStore {
    private final OrderRepository orders;
    private final OrderJournal journal;
    private final Clock clock;
    private final com.msa.order.global.config.monitoring.SagaMetricsConfig metrics;

    public SagaStoreImpl(OrderRepository orders, OrderJournal journal, Clock clock,
            com.msa.order.global.config.monitoring.SagaMetricsConfig metrics) {
        this.metrics = metrics;
        this.orders = orders;
        this.journal = journal;
        this.clock = clock;
    }

    public UUID nextDue() {
        return orders.findNextDueId(clock.instant()).orElse(null);
    }

    public SagaTask claim(UUID id) {
        var found = orders.lock(id);
        if (found.isEmpty()) {
            return null;
        }
        var o = found.get();
        Instant now = clock.instant();
        if (o.terminal()
                || o.nextAttemptAt == null
                || o.nextAttemptAt.isAfter(now)
                || o.leaseUntil != null && o.leaseUntil.isAfter(now)) {
            return null;
        }
        o.leaseToken = UUID.randomUUID();
        o.leaseUntil = now.plusSeconds(30);
        o.attempts++;
        return SagaTask.builder()
                .orderId(o.id)
                .leaseToken(o.leaseToken)
                .state(o.state)
                .productId(o.productId)
                .buyerId(o.buyerId)
                .items(o.items.stream().collect(Collectors.toMap(i -> i.optionId, i -> i.quantity)))
                .reservationId(o.reservationId)
                .expiresAt(o.expiresAt)
                .paymentAttemptId(o.paymentAttemptId)
                .totalAmount(o.totalAmount)
                .paymentKey(o.paymentKey)
                .couponIssueId(o.couponIssueId)
                .couponState(o.couponState)
                .buyerCanceled("BUYER_CANCELED".equals(o.lastFailureCode))
                .couponLockAttempts(o.couponLockAttempts)
                .approvedAt(o.paymentApprovedAt)
                .build();
    }

    public void complete(SagaTask task, SagaOutcome outcome) {
        var o = orders.lock(task.orderId()).orElseThrow();
        if (!Objects.equals(o.leaseToken, task.leaseToken()) || o.state != task.state()) {
            return;
        }
        var before = o.state;
        var r = outcome.stock();
        if (r != null && o.reservationId == null) {
            o.reservationId = r.id();
            o.sellerId = r.sellerId();
            o.productName = r.productName();
            o.brandOrStore = r.brandOrStore();
            o.dispatchBusinessDays = r.dispatchBusinessDays();
            o.unitPrice = r.unitPrice();
            o.shippingFee = r.shippingFee();
            o.originalShippingFee = r.shippingFee();
            o.membershipShippingDiscount = o.membershipDiscount(r.shippingFee());
            o.expiresAt = r.expiresAt();
            long count = o.items.stream().mapToLong(i -> i.quantity).sum();
            var coupon = outcome.coupon();
            o.couponDiscount = 0L;
            if (coupon != null) {
                o.couponState = coupon.state();
                o.couponRejectCode = coupon.rejectCode();
                o.couponDiscountType = coupon.discountType();
                o.couponAmount = coupon.amount();
                o.couponRateBps = coupon.rateBps();
                o.couponMaxDiscount = coupon.maxDiscount();
                o.couponMinItemsAmount = coupon.minItemsAmount();
                o.couponDefinitionVersion = coupon.definitionVersion();
            }
            try {
                o.itemsAmount = Math.multiplyExact(o.unitPrice, count);
                // 상품 최소 100원을 남긴 뒤 원 배송비와 회원 지원을 합산합니다.
                o.couponDiscount = coupon == null ? 0L : coupon.discount(o.itemsAmount);
                o.totalAmount =
                        Math.addExact(o.itemsAmount - o.couponDiscount, o.effectiveShippingFee());
            } catch (ArithmeticException overflow) {
                // 유효한 원본이라도 합계가 표현 범위를 넘으면 결제를 시작하지 않고 확보를 해제합니다.
                o.totalAmount = null;
            }
            o.items.forEach(i -> i.label = r.optionLabels().get(i.optionId));
        }
        if (outcome.payment() != null && outcome.payment().approvedAt() != null) {
            o.paymentApprovedAt = outcome.payment().approvedAt();
        }
        o.state = outcome.state();
        o.lastFailureCode = outcome.failure();
        // 구매 한도 계산 결과를 보존하여 재고 부족과 구분합니다.
        o.purchaseLimit = outcome.purchaseLimit();
        o.remainingPurchaseQuantity = outcome.remainingPurchaseQuantity();
        if (o.reservationId != null && o.totalAmount == null) {
            o.state = RELEASING_STOCK;
            o.lastFailureCode = "AMOUNT_OVERFLOW";
        }
        if (o.state == CONFIRMED) {
            o.confirmedAt = clock.instant();
            o.delivery = PurchaseOrder.Delivery.PREPARING;
        }
        if (o.terminal()) {
            o.paymentKey = null;
        }
        o.leaseToken = null;
        o.leaseUntil = null;
        o.nextAttemptAt = o.terminal() ? null : o.state == HELD ? o.expiresAt : clock.instant();
        journal.changed(o, "SAGA_" + o.state, null);
        // 임대 검증을 통과한 실제 변경만 커밋 이후 기록합니다.
        metrics.transition(before, o.state);
        metrics.compensation(before, o.state);
    }

    public void retry(SagaTask task, String failure) {
        var o = orders.lock(task.orderId()).orElseThrow();
        if (!Objects.equals(o.leaseToken, task.leaseToken()) || o.state != task.state()) {
            return;
        }
        var before = o.state;
        // 결과 미도착 시 승인 명령을 중복 생성하지 않고 로컬 결과와 Kafka CHECK로 복구합니다.
        if (o.state == APPROVING_PAYMENT) {
            o.state = VERIFYING_PAYMENT;
        }
        if (o.state == RESERVING && "COUPON_UNAVAILABLE".equals(failure)) {
            o.couponLockAttempts++;
        }
        // 취소 의도는 재시도 오류와 달리 재시작 후에도 보존합니다.
        if (!task.buyerCanceled()) {
            o.lastFailureCode = failure;
        }
        o.leaseToken = null;
        o.leaseUntil = null;
        o.nextAttemptAt = clock.instant().plusSeconds(Math.min(60, 1L << Math.min(6, o.attempts)));
        journal.changed(o, "RETRY_" + failure, null);
        metrics.transition(before, o.state);
    }
}
