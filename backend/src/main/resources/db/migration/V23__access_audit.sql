create table nf_access_audit (
    seq bigint generated always as identity primary key,
    occurred_at timestamptz not null default clock_timestamp(),
    actor uuid not null references nf_user,
    department text not null,
    role_name text not null,
    event text not null check (event in ('LOGIN','LOGOUT','SWITCH','CSV','PRINT')),
    remote_address text,
    device text,
    app_id uuid,
    release integer,
    module_id text,
    resource text,
    selection text,
    record_ids uuid[] check (cardinality(record_ids) between 1 and 100),
    foreign key (app_id,release) references nf_release,
    check (case when event in ('CSV','PRINT')
        then num_nonnulls(app_id,release,module_id,resource,selection,record_ids) = 6
        else num_nonnulls(app_id,release,module_id,resource,selection,record_ids) = 0 end)
);

create index nf_access_audit_actor on nf_access_audit(actor,seq desc);
create index nf_access_audit_records on nf_access_audit using gin(record_ids);

create function nf_keep_access_audit() returns trigger language plpgsql as $$
begin
    raise exception '访问审计只允许追加';
end;
$$;
create trigger nf_access_audit_append_only before update or delete or truncate on nf_access_audit
    for each statement execute function nf_keep_access_audit();
