create table nf_serial (
    app_id uuid not null,
    module_id text not null,
    field_id text not null,
    day date not null,
    value bigint not null,
    primary key (app_id, module_id, field_id, day)
);

create table nf_stock_move (
    id bigint generated always as identity primary key,
    app_id uuid not null,
    release integer not null,
    source_module text not null,
    source_id uuid not null,
    source_revision integer not null,
    source_label text not null,
    action text not null,
    target_module text not null,
    target_id uuid not null,
    target_revision integer not null,
    field_id text not null,
    line_no integer not null,
    delta numeric(24, 6) not null,
    reverses bigint unique references nf_stock_move,
    actor uuid not null references nf_user,
    occurred_at timestamptz not null default current_timestamp
);

create index ix_stock_move_source on nf_stock_move (app_id, source_module, source_id);
create index ix_stock_move_target on nf_stock_move (app_id, target_module, target_id);
