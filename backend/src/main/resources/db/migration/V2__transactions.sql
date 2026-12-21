alter table nf_history add column access_context jsonb;

create table nf_posting (
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    resource_id uuid not null,
    source text not null,
    destination text not null,
    amount numeric(24,6) not null check (amount > 0),
    previous_state text not null,
    reverses integer,
    check (source <> destination),
    primary key (app_id, module_id, record_id, revision),
    foreign key (app_id, module_id, record_id, revision)
        references nf_history(app_id, module_id, record_id, revision) deferrable initially deferred,
    unique (app_id, module_id, record_id, reverses),
    foreign key (app_id, module_id, record_id, reverses)
        references nf_posting(app_id, module_id, record_id, revision)
);
create index nf_resource_postings on nf_posting(app_id, module_id, resource_id);

create table nf_approval (
    id uuid primary key,
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    release integer not null,
    initiator uuid not null references nf_user,
    returned_state text not null,
    approved_state text not null,
    current_step integer not null default 1,
    outcome text,
    foreign key (app_id, release) references nf_release
);
create unique index nf_waiting on nf_approval(app_id, module_id, record_id) where outcome is null;

create table nf_task (
    process_id uuid not null references nf_approval,
    step integer not null,
    assignee uuid not null references nf_user,
    role_name text not null,
    unanimous boolean not null,
    decision text,
    decided_at timestamptz,
    primary key(process_id, step, assignee)
);
create index nf_inbox on nf_task(assignee, process_id) where decision is null;
