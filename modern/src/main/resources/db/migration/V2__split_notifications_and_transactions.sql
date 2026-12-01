-- Intentional reset: existing delivery history and safeguard state are discarded.
drop table notification;

create domain notification_type as enum ('EMAIL', 'SMS', 'PUSH');
create domain notification_transaction_status as enum ('NEW', 'SENT', 'FAILED', 'UNSUPPORTED', 'REJECTED');

create table notification (
    id uuid default random_uuid(7) primary key,
    type notification_type not null,
    target varchar(255) not null,
    payload clob not null,
    hash varchar(64) not null,
    constraint uq_notification_hash unique (hash)
);

create table notification_transaction (
    id uuid default random_uuid(7) primary key,
    notification_id uuid not null references notification(id),
    status notification_transaction_status not null,
    blocked boolean not null,
    message varchar(255) not null,
    created_at timestamp(6) with time zone not null,
    updated_at timestamp(6) with time zone not null
);

create index ix_notification_target on notification (target);
create index ix_transaction_notification_created_at on notification_transaction (notification_id, created_at);
create index ix_transaction_created_at on notification_transaction (created_at);
create index ix_transaction_status_created_at on notification_transaction (status, created_at);
