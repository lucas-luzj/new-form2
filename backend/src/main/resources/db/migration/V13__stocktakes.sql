create table nf_stocktake (
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    occurred_at timestamptz not null default clock_timestamp(),
    book numeric(30,6),
    closes integer,
    delta numeric(30,6),
    primary key (app_id,module_id,record_id,revision),
    foreign key (app_id,module_id,record_id,revision)
        references nf_history(app_id,module_id,record_id,revision) deferrable initially deferred,
    foreign key (app_id,module_id,record_id,closes)
        references nf_stocktake(app_id,module_id,record_id,revision),
    unique (app_id,module_id,record_id,closes),
    check ((closes is null and book is not null and book >= 0 and delta is null)
        or (closes is not null and closes < revision and book is null))
);
