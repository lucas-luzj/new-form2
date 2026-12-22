alter table nf_claim
    add column idle_basis text not null default 'CLAIM_OR_ACTIVITY';

alter table nf_claim
    add constraint nf_claim_idle_basis
    check (idle_basis in ('CLAIM_OR_ACTIVITY','ACTIVITY'));
