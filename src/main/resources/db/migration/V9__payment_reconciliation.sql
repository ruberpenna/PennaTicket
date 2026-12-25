-- 결제 결과 대사: PG에 승인을 요청하기 직전에 시각을 적고, 결과가 확실해지면 지운다.
-- 값이 남아 있다 = "PG에서 결제됐는지 아직 모른다" (타임아웃, 앱 종료, 환불 실패 등)
alter table reservation
    add column payment_requested_at timestamp;

-- 결과를 모르는 예매만 담는 부분 인덱스
create index idx_reservation_payment_unresolved on reservation (payment_requested_at)
    where payment_requested_at is not null;
