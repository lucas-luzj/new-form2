create table nf_allocation (
    app_id uuid not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    demand_id uuid not null,
    supply_id uuid not null,
    amount numeric(22,6) not null check (amount > 0),
    reverses integer,
    primary key (app_id, module_id, record_id, revision),
    foreign key (app_id, module_id, record_id, revision)
        references nf_history(app_id, module_id, record_id, revision) deferrable initially deferred,
    unique (app_id, module_id, record_id, reverses),
    foreign key (app_id, module_id, record_id, reverses)
        references nf_allocation(app_id, module_id, record_id, revision)
);
create index nf_allocated_demand on nf_allocation(app_id, module_id, demand_id);
create index nf_allocated_supply on nf_allocation(app_id, module_id, supply_id);
