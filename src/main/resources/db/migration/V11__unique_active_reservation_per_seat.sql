-- 환불이 끝나기 전까지 좌석을 점유한다. 취소 이력은 같은 좌석에 여러 건 남길 수 있다.
create unique index uk_active_reservation_seat
    on reservation (seat_id)
    where status <> 'CANCELLED';
