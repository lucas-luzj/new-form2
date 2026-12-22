alter table nf_access_audit
    drop constraint nf_access_audit_event_check,
    drop constraint nf_access_audit_detail_check,
    add column trace_id uuid,
    add constraint nf_access_audit_event_check check (event in
        ('LOGIN','LOGOUT','SWITCH','CSV','PRINT','MEMBER','GRANT','REVOKE','DELEGATE','UNDELEGATE',
         'DRAFT','INSTALL','REVIEW','REQUEST','SIGNOFF','CANCEL','RELEASE','MODEL')),
    add constraint nf_access_audit_detail_check check (
        (event not in ('LOGIN','LOGOUT','SWITCH','CSV','PRINT')) = (change_detail is not null)),
    add constraint nf_access_audit_trace_check check (
        (event in ('DRAFT','INSTALL','REVIEW','REQUEST','SIGNOFF','CANCEL','RELEASE','MODEL')) = (trace_id is not null));

create index nf_access_audit_trace on nf_access_audit(trace_id,seq desc) where trace_id is not null;
