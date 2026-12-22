alter table nf_proposal
    add column group_id uuid,
    add column group_size integer check (group_size between 1 and 20);

create index nf_proposal_group on nf_proposal(group_id) where group_id is not null;
