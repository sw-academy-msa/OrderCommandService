# 결제 전 구매자 취소

POST /api/v1/orders/{id}/cancellation. 본인 BUYER JWT, 본문 없음, no-store, 기존 ApiResponse<CheckoutResponse>, 202.
HELD이며 expiresAt 전이고 paymentAttemptId가 없을 때만 RELEASING_STOCK으로 전환한다.
RESERVING은 예약 응답과 쿠폰 잠금 경합을 피하려고 409 ORDER_STATE로 거절한다.
만료 경계 및 처리 중, STARTING_PAYMENT 이후, CONFIRMED, 다른 원인의 FAILED/EXPIRED도 409 ORDER_STATE다.
BUYER_CANCELED의 RELEASING_STOCK/FAILED 재요청은 202 현재 상태를 돌려준다. 타인은 403 ORDER_OWNER, 없는 주문은 404 ORDER_NOT_FOUND다.

주문 행 잠금이 payment-attempts, 주소 변경, Saga claim/complete와 직렬화한다. 취소 접수는 기존 leaseToken을 지워 오래된 결과를 무효화한다.
HTTP는 상품을 호출하지 않고 기본 1초 Saga 복구 주기가 null paymentAttemptId와 paymentFailureConfirmed=false로 반환한다.
상품 PAYMENT_PROCESSING은 이 인자로 반환할 수 없다. 프로세스 중단은 30초 임대 만료 후 같은 예약으로 재개한다.
BUYER_CANCELED는 재시도에도 보존하고 시간이 만료되어도 최종 FAILED다.

기존 ORDER_LIFECYCLE의 필드, 결정적 eventId, 구매자 파티션을 유지한다. FAILED 전이는 하나이고 outbox 재전송은 소비자 멱등 처리가 필요하다.
CouponService의 FAILED/EXPIRED는 finish RELEASED 경로이며 AIService는 기존 checkout_abandoned 계약을 사용한다.
ORDER_LIFECYCLE 활성화와 소비자 처리 지연에 따라 쿠폰 반환 시간이 달라진다. FAILED 알림은 기존 발행 대상이 아니므로 새 결제 실패 알림은 없다.
모니터링에는 RELEASING_STOCK -> FAILED 실패 전이와 STOCK_RELEASE 보상으로 집계되며 기존 5분 실패 및 보상 집계에 포함된다.
마이그레이션, 새 상태, ProductCommandService 변경은 없다.
