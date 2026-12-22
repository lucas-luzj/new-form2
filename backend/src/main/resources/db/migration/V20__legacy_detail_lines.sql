-- Published V15 applications must be readable before the next definition release.
do $$
declare
    detail record;
begin
    for detail in
        select tablename from pg_tables
        where schemaname = current_schema() and tablename ~ '^lines_[0-9a-f]{32}$'
          and not exists (select 1 from information_schema.columns
                          where table_schema=current_schema() and table_name=tablename and column_name='line_id')
    loop
        execute format('alter table %I add column line_id uuid not null default gen_random_uuid()', detail.tablename);
        execute format('alter table %I alter column line_id drop default', detail.tablename);
        execute format('create unique index on %I (line_id)', detail.tablename);
    end loop;
end $$;

-- A single partial approval can split one of the 100 lines between used and released.
alter table nf_posting drop constraint nf_posting_line_check,
    add check (line between 1 and 101);
