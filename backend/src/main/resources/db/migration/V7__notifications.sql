create table nf_outbox (
    id uuid primary key default gen_random_uuid(),
    app_id uuid not null references nf_app,
    module_id text not null,
    record_id uuid not null,
    recipient uuid not null references nf_user,
    role_name text,
    subject text not null,
    created_at timestamptz not null default current_timestamp,
    next_attempt timestamptz not null default current_timestamp,
    attempts integer not null default 0,
    last_error text,
    delivered_at timestamptz,
    failed_at timestamptz
);
create index nf_outbox_due on nf_outbox(next_attempt,id) where delivered_at is null and failed_at is null;
create index nf_recipient on nf_outbox(recipient,created_at desc);

create table nf_notice (
    id uuid primary key references nf_outbox,
    read_at timestamptz
);
