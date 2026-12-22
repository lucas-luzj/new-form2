create table nf_model_config (
    id integer primary key check (id = 1),
    provider text not null,
    endpoint text not null,
    model text not null,
    api_key text not null,
    updated_by uuid references nf_user(id),
    updated_at timestamptz not null default current_timestamp
);
