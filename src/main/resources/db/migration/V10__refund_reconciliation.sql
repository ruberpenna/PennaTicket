alter table reservation
    add column refund_retry_at timestamp,
    add constraint reservation_refund_state check (
        (status = 'REFUND_PENDING' and payment_key is not null and refund_retry_at is not null)
        or (status <> 'REFUND_PENDING' and refund_retry_at is null)
    );

create index idx_reservation_refund_retry on reservation (refund_retry_at, id)
    where refund_retry_at is not null;

-- 모의 PG의 원장. 예약 트랜잭션과 별개로 HTTP 요청마다 저장한다.
create table mock_pg_payment (
    order_id text primary key,
    payment_key text not null unique,
    amount bigint not null,
    approved_at timestamp not null,
    cancelled boolean not null default false
);
