create table nf_scenario (
    id uuid primary key,
    app_id uuid not null references nf_app,
    owner_id uuid not null references nf_user,
    title text not null,
    recorded_at timestamptz not null default current_timestamp,
    scenario jsonb not null,
    unique(app_id, title)
);
