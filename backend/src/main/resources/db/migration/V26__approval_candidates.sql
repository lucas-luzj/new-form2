create view nf_approval_candidate as
    select t.process_id,t.step,t.assignee,t.role_name,c.actor
    from nf_task t
    join nf_approval p on p.id=t.process_id and p.current_step=t.step
    cross join lateral (
        select t.assignee as actor
        union all
        select d.delegate from nf_live_delegation d
        where d.principal=t.assignee and d.role_name=t.role_name
    ) c
    where p.outcome is null and not p.suspended and t.decision is null
      and c.actor<>p.initiator
      and not exists (
          select 1 from nf_task signed
          where signed.process_id=t.process_id and signed.step=t.step
            and signed.decision is not null and coalesce(signed.decided_by,signed.assignee)=c.actor
      );
