alter table nf_release_review
    add column signer uuid references nf_user,
    add column request_reason text,
    add column approved boolean,
    add column signoff_note text,
    add column decided_at timestamptz,
    add constraint independent_signer check (signer <> reviewer),
    add constraint signoff_request check ((signer is null) = (request_reason is null)),
    add constraint signoff_decision check (
        (approved is null and signoff_note is null and decided_at is null)
        or (signer is not null and approved is not null and signoff_note is not null and decided_at is not null)
    );

create index nf_release_signer on nf_release_review(signer, expires_at) where approved is null;
