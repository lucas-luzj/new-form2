-- 访问审计只追加且引用发布版本，应用行保留为删除标记，业务数据另行清除。
alter table nf_app add column deleted_at timestamptz;

alter table nf_access_audit
    drop constraint nf_access_audit_event_check,
    drop constraint nf_access_audit_trace_check,
    add constraint nf_access_audit_event_check check (event in
        ('LOGIN','LOGOUT','SWITCH','CSV','PRINT','MEMBER','GRANT','REVOKE','DELEGATE','UNDELEGATE',
         'DRAFT','INSTALL','REVIEW','REQUEST','SIGNOFF','CANCEL','RELEASE','MODEL','DELETE')),
    add constraint nf_access_audit_trace_check check (
        (event in ('DRAFT','INSTALL','REVIEW','REQUEST','SIGNOFF','CANCEL','RELEASE','MODEL','DELETE')) = (trace_id is not null));
