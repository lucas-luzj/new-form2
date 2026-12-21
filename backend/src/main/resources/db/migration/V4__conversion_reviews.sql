create table nf_conversion (
    id uuid primary key,
    app_id uuid not null references nf_app,
    reviewer uuid not null references nf_user,
    draft_revision integer not null,
    release integer not null,
    candidate jsonb not null,
    module_id text not null,
    field_id text not null,
    row_count bigint not null,
    revision_sum bigint not null,
    reviewed_at timestamptz not null default current_timestamp,
    applied_at timestamptz,
    report jsonb
);
