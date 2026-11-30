package com.msa.order.domain.order.command.service.impl;

import static com.msa.order.domain.order.entity.PurchaseOrder.State.*;

import com.msa.order.domain.order.command.dto.request.OrderRequests;
import com.msa.order.domain.order.command.dto.response.MembershipBenefit;
import com.msa.order.domain.order.command.service.*;
import com.msa.order.domain.order.entity.*;
import com.msa.order.domain.order.exception.OrderErrorCode;
import com.msa.order.domain.order.exception.OrderException;
import com.msa.order.domain.order.repository.OrderAnalyticsContextRepository;
import com.msa.order.domain.order.repository.OrderRepository;
import com.msa.order.global.config.membership.MembershipShippingProperties;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.*;

/** 외부 호출 없는 짧은 DB 트랜잭션입니다. 같은 요청 키는 advisory lock과 유일 제약으로 보호합니다. */
@Service
@Transactional(timeout = 5)
public class OrderWriteStoreImpl implements OrderWriteStore {
    private final com.msa.order.domain.terms.query.service.CheckoutTermsService terms;
    private final OrderRepository orders;
    private final OrderJournal journal;
    private final Clock clock;
    private final com.msa.order.domain.withdrawal.service.WithdrawalGateService withdrawal;
    private final MembershipShippingProperties membershipShipping;
    private final OrderAnalyticsContextRepository analytics;
    private final boolean analyticsEnabled;
    private final com.msa.order.global.config.monitoring.SagaMetricsConfig metrics;

    public OrderWriteStoreImpl(
            com.msa.order.domain.withdrawal.service.WithdrawalGateService withdrawal,
            OrderRepository orders,
            OrderJournal journal,
            Clock clock,
            com.msa.order.domain.terms.query.service.CheckoutTermsService terms,
            MembershipShippingProperties membershipShipping,
            OrderAnalyticsContextRepository analytics,
            @Value("${ORDER_ANALYTICS_ENABLED:false}") boolean analyticsEnabled,
            com.msa.order.global.config.monitoring.SagaMetricsConfig metrics) {
        this.metrics = metrics;
        this.analytics = analytics;
        this.analyticsEnabled = analyticsEnabled;
        this.membershipShipping = membershipShipping;
        this.withdrawal = withdrawal;
        this.orders = orders;
        this.journal = journal;
        this.clock = clock;
        this.terms = terms;
    }

    public UUID existing(UUID buyer, UUID key, String hash) {
        var o = orders.findByBuyerIdAndRequestKey(buyer, key);
        if (o.isEmpty()) {
            return null;
        }
        if (!o.get().requestHash.equals(hash)) {
            fail(OrderErrorCode.DUPLICATE);
        }
        return o.get().id;
    }

    public UUID create(UUID buyer, OrderRequests.Create r, String hash, ShippingAddress address) {
        return create(buyer, r, hash, address, MembershipBenefit.none());
    }

    public UUID create(
            UUID buyer,
            OrderRequests.Create r,
            String hash,
            ShippingAddress address,
            MembershipBenefit membership) {
        withdrawal.requireOpen(buyer);
        orders.lockRequestCreation(buyer + ":" + r.requestKey());
        UUID old = existing(buyer, r.requestKey(), hash);
        if (old != null) {
            return old;
        }
        var o =
                PurchaseOrder.builder()
                        .buyer(buyer)
                        .key(r.requestKey())
                        .hash(hash)
                        .product(r.productId())
                        .now(clock.instant())
                        .build();
        r.items().stream()
                .sorted(Comparator.comparing(OrderRequests.Item::optionId))
                .forEach(
                        i ->
                                o.items.add(
                                        OrderItem.builder()
                                                .id(i.optionId())
                                                .quantity(i.quantity())
                                                .build()));
        o.address = address;
        o.couponIssueId = r.couponIssueId();
        o.couponState = r.couponIssueId() == null ? "NONE" : "REQUESTED";
        // 같은 요청 키는 기존 주문을 먼저 반환하여 자격과 금액을 다시 평가하지 않습니다.
        o.membershipEvaluatedAt = clock.instant();
        o.membershipEligible =
                membershipShipping.enabled()
                        && membership.active()
                        && o.membershipEvaluatedAt.isBefore(membership.validUntil());
        o.membershipEntitlementUntil = membership.validUntil();
        o.membershipSourceVersion = membership.version();
        o.shippingPolicyVersion = membershipShipping.policyVersion();
        o.membershipRateBps =
                "RATE".equals(membershipShipping.mode()) ? membershipShipping.rateBps() : null;
        o.membershipAmount = membershipShipping.amount();
        // UUID를 직접 할당하고 @Version이 원시형이라 Spring Data는 새 주문도 merge로 저장합니다.
        // merge는 별도 관리 엔티티를 돌려주므로 반환값에 조회 버전을 올려야 DB에 1이 남고 첫 Saga 전이가 2로 발행됩니다.
        var saved = orders.saveAndFlush(o);
        journal.changed(saved, "ORDER_CREATED", buyer);
        return saved.id;
    }

    public void address(UUID buyer, UUID id, OrderRequests.Address r, ShippingAddress address) {
        var o = owned(id, buyer, false);
        if (o.state != HELD
                || !clock.instant().isBefore(o.expiresAt)
                || o.version != r.expectedVersion()) {
            fail(OrderErrorCode.STATE);
        }
        o.address = address;
        journal.changed(o, "ADDRESS_CHANGED", buyer);
    }

    public void cancel(UUID buyer, UUID id) {
        var o = owned(id, buyer, false);
        // 응답 유실 및 동시 재요청은 최초 취소 상태를 그대로 반환합니다.
        if ("BUYER_CANCELED".equals(o.lastFailureCode)
                && (o.state == RELEASING_STOCK || o.state == FAILED)) {
            return;
        }
        if (o.state != HELD || o.paymentAttemptId != null || o.expiresAt == null
                || !clock.instant().isBefore(o.expiresAt)) {
            fail(OrderErrorCode.STATE);
        }
        o.state = RELEASING_STOCK;
        o.lastFailureCode = "BUYER_CANCELED";
        // 오래된 만료 작업은 임대 토큰과 상태 검증에서 거절됩니다.
        o.leaseToken = null;
        o.leaseUntil = null;
        o.nextAttemptAt = clock.instant();
        journal.changed(o, "BUYER_CANCELLATION_REQUESTED", buyer);
        metrics.transition(HELD, RELEASING_STOCK);
    }

    public void payment(UUID buyer, UUID id, OrderRequests.Payment r) {
        var o = owned(id, buyer, false);
        if (o.paymentAttemptId != null) {
            if (!o.paymentAttemptId.equals(r.requestKey())
                    || !Objects.equals(o.termsVersion, r.termsVersion())
                    || !Objects.equals(o.paymentKeyHash, paymentHash(r.paymentKey()))) {
                fail(OrderErrorCode.DUPLICATE);
            }
            return;
        }
        if (!terms.current().version().equals(r.termsVersion())) {
            fail(OrderErrorCode.INVALID);
        }
        if (o.state != HELD
                || o.expiresAt == null
                || !clock.instant().isBefore(o.expiresAt)
                || !r.agreed()
                || o.totalAmount == null) {
            fail(OrderErrorCode.STATE);
        }
        // 과거 HELD 주문은 상품 금액 스냅샷이 없으므로 분석보다 결제 호환을 우선합니다.
        if (analyticsEnabled && r.analytics() != null && o.itemsAmount != null) {
            analytics.save(
                    OrderAnalyticsContext.builder()
                            .orderId(o.id)
                            .analyticsId(r.analytics().analyticsId())
                            .clientId(r.analytics().clientId())
                            .sessionId(r.analytics().sessionId())
                            .createdAt(clock.instant())
                            .build());
        }
        o.paymentAttemptId = r.requestKey();
        o.paymentKey = r.paymentKey();
        o.paymentKeyHash = paymentHash(r.paymentKey());
        o.termsVersion = r.termsVersion();
        o.consentedAt = clock.instant();
        o.state = STARTING_PAYMENT;
        o.nextAttemptAt = clock.instant();
        journal.changed(o, "PAYMENT_REQUESTED", buyer);
        // 중복 결제 요청은 위에서 반환되므로 전이를 다시 계수하지 않습니다.
        metrics.transition(HELD, STARTING_PAYMENT);
    }

    public void shipment(UUID seller, UUID id, OrderRequests.Shipment r) {
        var o = owned(id, seller, true);
        if (o.delivery == PurchaseOrder.Delivery.SHIPPING
                && Objects.equals(o.carrier, r.carrier().trim())
                && Objects.equals(o.trackingNumber, r.trackingNumber())) {
            return;
        }
        if (o.state != CONFIRMED
                || o.delivery != PurchaseOrder.Delivery.PREPARING
                || o.version != r.expectedVersion()) {
            fail(OrderErrorCode.STATE);
        }
        o.carrier = r.carrier().trim();
        o.trackingNumber = r.trackingNumber();
        o.delivery = PurchaseOrder.Delivery.SHIPPING;
        o.shippedAt = clock.instant();
        journal.changed(o, "SHIPMENT_REGISTERED", seller);
    }

    public void deliver(UUID seller, UUID id, OrderRequests.Delivery r) {
        var o = owned(id, seller, true);
        if (o.delivery == PurchaseOrder.Delivery.DELIVERED) {
            return;
        }
        if (o.state != CONFIRMED
                || o.delivery != PurchaseOrder.Delivery.SHIPPING
                || o.version != r.expectedVersion()) {
            fail(OrderErrorCode.STATE);
        }
        o.delivery = PurchaseOrder.Delivery.DELIVERED;
        o.deliveredAt = clock.instant();
        journal.changed(o, "DELIVERY_MANUALLY_COMPLETED", seller);
    }

    public void confirmPurchase(UUID buyer, UUID id) {
        var o = owned(id, buyer, false);
        if (o.purchaseConfirmedAt != null) {
            return;
        }
        if (o.state != CONFIRMED || o.delivery != PurchaseOrder.Delivery.DELIVERED) {
            fail(OrderErrorCode.STATE);
        }
        o.purchaseConfirmedAt = clock.instant();
        journal.changed(o, "PURCHASE_CONFIRMED", buyer);
    }

    public void autoConfirmPurchase(UUID id, java.time.Instant before) {
        var o = orders.lock(id).orElse(null);
        if (o == null
                || o.purchaseConfirmedAt != null
                || o.state != CONFIRMED
                || o.delivery != PurchaseOrder.Delivery.DELIVERED
                || o.deliveredAt == null
                || !o.deliveredAt.isBefore(before)) {
            return;
        }
        o.purchaseConfirmedAt = clock.instant();
        journal.changed(o, "PURCHASE_AUTO_CONFIRMED", null);
    }

    private PurchaseOrder owned(UUID id, UUID actor, boolean seller) {
        var o = orders.lock(id).orElseThrow(() -> new OrderException(OrderErrorCode.NOT_FOUND));
        if (!actor.equals(seller ? o.sellerId : o.buyerId)) {
            fail(OrderErrorCode.OWNER);
        }
        return o;
    }

    private void fail(OrderErrorCode code) {
        throw new OrderException(code);
    }

    private String paymentHash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            java.security.MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            value.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 미지원");
        }
    }
}
