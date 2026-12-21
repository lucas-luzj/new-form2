create table nf_proposal (
    id uuid primary key,
    actor uuid not null references nf_user,
    identity_context jsonb not null,
    app_id uuid not null,
    release integer not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    action_name text not null,
    expires_at timestamptz not null default current_timestamp + interval '30 minutes',
    foreign key(app_id,release) references nf_release
);
create index nf_proposal_expiry on nf_proposal(expires_at);
