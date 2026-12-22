create table nf_setting (
    key text primary key,
    value text not null,
    updated_by uuid references nf_user(id),
    updated_at timestamptz not null default current_timestamp
);

drop table if exists nf_model_config;
