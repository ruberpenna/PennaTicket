-- 결제 시간이 지난 예매를 주기적으로 찾는다 → 결제 대기 행만 담는 부분 인덱스 (확정/취소가 쌓여도 커지지 않는다)
create index idx_reservation_pending on reservation (reserved_at) where status = 'PENDING';
