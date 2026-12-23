-- 记录发起审批的动作名，审批通过时按名称执行该动作的效果。
alter table nf_approval add column action text;

update nf_approval p set action = (
    select h.payload->>'action' from nf_history h
    where h.app_id = p.app_id and h.module_id = p.module_id and h.record_id = p.record_id
      and h.payload->>'operation' = 'ACTION'
    order by h.revision desc limit 1)
where p.outcome is null;

-- 尚未应用的跨版本转换预览保存的是旧格式定义，须重新预览。
delete from nf_conversion where applied_at is null;
