create table nf_visit_proposal (
    id uuid primary key,
    actor uuid not null references nf_user,
    identity_context jsonb not null,
    app_id uuid not null,
    release integer not null,
    draft jsonb not null,
    expires_at timestamptz not null default current_timestamp + interval '30 minutes',
    foreign key(app_id,release) references nf_release
);
create index nf_visit_expiry on nf_visit_proposal(expires_at);
