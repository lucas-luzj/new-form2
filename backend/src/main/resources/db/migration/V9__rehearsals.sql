create table nf_rehearsal (
    id uuid primary key,
    owner_id uuid not null references nf_user,
    expires_at timestamptz not null default current_timestamp + interval '2 hours'
);
create index nf_rehearsal_expiry on nf_rehearsal(expires_at);
