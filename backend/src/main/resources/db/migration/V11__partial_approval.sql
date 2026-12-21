alter table nf_approval
    add column partial_allowed boolean not null default false,
    add column approved_quantity numeric(24,6) check (approved_quantity >= 0);

alter table nf_posting drop constraint nf_posting_app_id_module_id_record_id_reverses_fkey;
alter table nf_posting drop constraint nf_posting_pkey,
    add column line smallint not null default 1 check (line in (1,2));
alter table nf_posting add primary key(app_id,module_id,record_id,revision,line);
alter table nf_posting add foreign key(app_id,module_id,record_id,reverses,line)
    references nf_posting(app_id,module_id,record_id,revision,line);
