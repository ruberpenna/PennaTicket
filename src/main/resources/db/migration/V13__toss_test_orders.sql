alter table reservation
    add column toss_order_id varchar(64) unique,
    alter column payment_key type varchar(200);
