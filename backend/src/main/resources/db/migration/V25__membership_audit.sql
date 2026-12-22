alter table nf_access_audit
    drop constraint nf_access_audit_event_check,
    add column change_detail text,
    add constraint nf_access_audit_event_check check (event in
        ('LOGIN','LOGOUT','SWITCH','CSV','PRINT','MEMBER','GRANT','REVOKE','DELEGATE','UNDELEGATE')),
    add constraint nf_access_audit_detail_check check (
        (event in ('MEMBER','GRANT','REVOKE','DELEGATE','UNDELEGATE')) = (change_detail is not null));

create view nf_live_delegation as
    select d.* from nf_delegation d
    where d.expires_at > current_timestamp
      and exists(select 1 from nf_identity i where i.id=d.principal and i.role_name=d.role_name)
      and exists(select 1 from nf_identity i where i.id=d.delegate and i.role_name=d.role_name);
