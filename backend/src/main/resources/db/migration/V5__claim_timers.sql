alter table nf_claim
    add column rule_release integer,
    add column hold_days integer,
    add column idle_days integer,
    add column source_module text,
    add column source_field text,
    add column source_action text,
    add column last_activity timestamptz,
    add foreign key (app_id,rule_release) references nf_release;

create index nf_activity_target on nf_claim(app_id,source_module,source_action,holder) where idle_days is not null;

create table nf_auto_release (
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    release integer not null,
    rule_release integer not null,
    former_holder uuid not null references nf_user,
    occurred_at timestamptz not null default current_timestamp,
    primary key (app_id,module_id,record_id,revision),
    foreign key (app_id,release) references nf_release,
    foreign key (app_id,rule_release) references nf_release
);
