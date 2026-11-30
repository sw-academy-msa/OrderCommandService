# 결제 전 주문 취소 운영 참고

API 상태별 응답과 동시성 계약은 [취소 계약](../contracts/order-cancellation.md)에 정리했다.
주문 서비스, PurchaseGateway, FE 순서로 반영하며 이전 서버의 404는 FE가 기존 이탈 방식으로 처리한다.
ORDER_LIFECYCLE 발행과 CouponService 소비가 켜져 있어야 쿠폰 잠금이 정상 반환된다.
정상 경로는 기본 1초 Saga 주기와 이벤트 처리 시간만큼 걸린다. 중간 장애 복구는 30초 임대와 기존 재시도 간격을 따른다.
FAILED 이벤트는 phase FAILED, failureCode BUYER_CANCELED, paymentStarted false이며 스키마 필드 추가는 없다.
알림 서비스에 새 실패 알림을 발행하지 않는다. FE 구매 내역은 기존 CONFIRMED 필터를 그대로 사용한다.
취소는 기존 실패 및 재고 반환 보상 지표에 포함되므로 5분 집계에서 증가한다. 취소만 별도 제외하지 않는다.
Gateway 코드 자체에 새로운 rate limit을 추가하지 않았고 기존 인증과 경로 제한을 유지한다.
롤백할 때는 먼저 FE 기능을 되돌리고 Gateway 경로와 주문 API 변경을 되돌린다.
이미 접수된 취소는 기존 RELEASING_STOCK 작업이므로 반환은 계속되지만 구버전은 BUYER_CANCELED 사유를 보존하지 않는다.
마이그레이션이 없어 DB 되돌리기는 필요 없다.
