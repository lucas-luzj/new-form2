alter table nf_posting
    add column detail_id text,
    add column line_id uuid;

alter table nf_posting
    drop constraint nf_posting_app_id_module_id_record_id_reverses_key,
    drop constraint nf_posting_line_check,
    add unique(app_id,module_id,record_id,reverses,line),
    add check (line between 1 and 100);

create index nf_posting_source_line
    on nf_posting(app_id,module_id,record_id,line_id)
    where line_id is not null;
