alter table nf_approval
    add column suspended boolean not null default false;

alter table nf_task
    add column expires_at timestamptz,
    add column decided_by uuid references nf_user,
    add column timeout_hours integer check (timeout_hours between 1 and 8760);

create table nf_delegation (
    principal uuid not null references nf_user,
    delegate uuid not null references nf_user,
    role_name text not null,
    expires_at timestamptz not null,
    created_at timestamptz not null default current_timestamp,
    primary key (principal,delegate,role_name),
    check (principal <> delegate),
    check (expires_at > created_at)
);

create index nf_delegation_active
    on nf_delegation(delegate,role_name,expires_at);
