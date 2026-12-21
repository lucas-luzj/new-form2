create table nf_attachment (
    id uuid primary key default gen_random_uuid(),
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    field_id text not null,
    revision integer not null,
    ordinal integer not null,
    replaced_at_revision integer,
    filename text not null,
    format text not null,
    size_bytes integer not null check (size_bytes between 1 and 5242880),
    digest text not null,
    content bytea not null check (octet_length(content) = size_bytes),
    unique(app_id,module_id,record_id,field_id,revision,ordinal),
    foreign key (app_id,module_id,record_id,revision)
        references nf_history(app_id,module_id,record_id,revision) deferrable initially deferred,
    foreign key (app_id,module_id,record_id,replaced_at_revision)
        references nf_history(app_id,module_id,record_id,revision) deferrable initially deferred
);
create index nf_current_attachment on nf_attachment(app_id,module_id,record_id,field_id) where replaced_at_revision is null;
