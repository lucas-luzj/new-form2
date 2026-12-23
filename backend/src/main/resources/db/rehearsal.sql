create sequence sim_order;
create table sim_clock (
    seq bigint primary key default nextval('sim_order'),
    moment timestamptz not null,
    hours integer not null,
    recycled integer not null default 0
);
create function sim_now() returns timestamptz language sql stable as
    'select moment from sim_clock order by seq desc limit 1';
alter table nf_user add column sim_seq bigint not null default nextval('sim_order');
alter table nf_history add column sim_seq bigint not null default nextval('sim_order'),
    alter column occurred_at set default sim_now();
alter table nf_claim alter column claimed_at set default sim_now();
alter table nf_auto_release alter column occurred_at set default sim_now();
alter table nf_outbox alter column created_at set default sim_now();
alter table nf_stocktake alter column occurred_at set default sim_now();
alter table nf_effect alter column occurred_at set default sim_now();
create or replace function app_now() returns timestamptz language sql stable as 'select sim_now()';
create table sim_failure (
    seq bigint primary key default nextval('sim_order'),
    actor uuid not null references nf_user,
    module_id text not null,
    payload jsonb not null,
    error text not null
);

create function sim_activity() returns trigger language plpgsql as $$
begin
    new.last_activity := sim_now();
    return new;
end
$$;
create trigger sim_activity_time before update of last_activity on nf_claim
    for each row execute function sim_activity();
