alter table reservation
    add column payment_retry_count integer not null default 0,
    add column payment_retry_at timestamp;

create index idx_reservation_payment_due
    on reservation (coalesce(payment_retry_at, payment_requested_at), id)
    where payment_requested_at is not null;

drop index idx_reservation_payment_unresolved;
