create table nf_release_review (
    id uuid primary key,
    reviewer uuid not null references nf_user,
    candidate jsonb not null,
    report jsonb not null,
    expires_at timestamptz not null default clock_timestamp() + interval '30 minutes'
);
create index nf_release_review_expiry on nf_release_review(expires_at);

alter table nf_release add column reason text, add column review jsonb;
