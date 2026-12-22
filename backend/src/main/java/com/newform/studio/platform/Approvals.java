package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import com.newform.studio.platform.Records.Operation;
import org.jooq.DSLContext;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.springframework.http.HttpStatus.FORBIDDEN;

final class Approvals {
    record Handoff(String from, String to, String reason) {}
    record Choices(List<String> assignees, List<String> replacements) {}
    private record Seats(UUID process, int step, String role, Choices choices) {}

    private static Seats seats(Platform platform, DSLContext tx, UUID app, Definition definition, Module module,
                               UUID record, String department) {
        var process = tx.fetchOne("""
                select id,current_step,release,initiator from nf_approval
                where app_id=? and module_id=? and record_id=? and outcome is null
                """, app, module.id(), record);
        require(process != null, "没有等待中的审批");
        var id = process.get(0, UUID.class);
        int step = process.get(1, int.class);
        var tasks = tx.fetch("""
                select u.login,t.role_name from nf_task t join nf_user u on u.id=t.assignee
                where t.process_id=? and t.step=? and t.decision is null order by u.login
                """, id, step);
        require(!tasks.isEmpty(), "当前节点没有可转交的任务");
        String role = tasks.getFirst().get(1, String.class);
        var original = platform.release(tx, app, process.get(2, int.class)).module(module.id());
        boolean all = original.scope() == Definition.Scope.ALL && module.scope() == Definition.Scope.ALL;
        var candidates = tx.fetch("""
                select distinct u.id,u.login,i.department,u.administrator from nf_identity i join nf_user u on u.id=i.id
                where i.role_name=? and (? or i.department=?) and u.id<>?
                  and not exists(select 1 from nf_task t where t.process_id=? and t.step=? and t.assignee=u.id)
                order by u.login
                """, role, all, department, process.get(3, UUID.class), id, step);
        var replacements = candidates.stream().map(r -> new User(r.get(0, UUID.class), r.get(1, String.class),
                        r.get(2, String.class), role, r.get(3, boolean.class)))
                .filter(u -> module.project(u, definition).readable(u)
                        && (module.scope() != Definition.Scope.OWN || tx.fetchExists(Records.tableFor(app, module),
                        Records.scope(u, module).and(org.jooq.impl.DSL.field("id", UUID.class).eq(record)))))
                .map(User::login).distinct().toList();
        return new Seats(id, step, role, new Choices(tasks.getValues(0, String.class), replacements));
    }

    static Choices choices(Platform platform, DSLContext tx, UUID app, Definition definition, Module module,
                           UUID record, String department) {
        return seats(platform, tx, app, definition, module, record, department).choices;
    }

    static void handoff(Platform platform, DSLContext tx, UUID app, Definition definition, Module module,
                        UUID record, String department, Handoff input) {
        require(input.reason != null && !input.reason.isBlank() && input.reason.length() <= 300, "请填写转交原因，最多 300 字");
        var seats = seats(platform, tx, app, definition, module, record, department);
        require(input.from != null && seats.choices.assignees.contains(input.from), "原审批人没有待处理任务");
        require(input.to != null && seats.choices.replacements.contains(input.to), "接收人不符合当前转交条件");
        var updated = tx.fetchOne("""
                update nf_task set assignee=(select id from nf_user where login=?)
                where process_id=? and step=? and assignee=(select id from nf_user where login=?) and decision is null
                returning assignee
                """, input.to, seats.process, seats.step, input.from);
        require(updated != null, "审批任务已变化，请刷新");
        tx.execute("""
                insert into nf_outbox(app_id,module_id,record_id,recipient,role_name,subject) values(?,?,?,?,?,?)
                """, app, module.id(), record, updated.get(0, UUID.class), seats.role, "收到转交的审批任务 · 第 " + seats.step + " 步");
        tx.execute("update nf_task set expires_at=null where process_id=? and step=?",
                seats.process, seats.step);
        tx.execute("update nf_approval set suspended=false where id=?", seats.process);
    }

    record Pending(int release, int step, String role, boolean unanimous, boolean assigned, boolean withdrawable,
                   Boolean partial, String agreed, boolean suspended) {
        Pending {
            if (partial == null) partial = false;
        }
    }

    static void start(DSLContext tx, UUID app, Module module, Records.Row row, int release, User user,
                      String department, Definition.Approval approval) {
        UUID process = UUID.randomUUID();
        tx.execute("""
                insert into nf_approval(id,app_id,module_id,record_id,release,initiator,returned_state,approved_state,partial_allowed)
                values(?,?,?,?,?,?,?,?,?)
                """, process, app, module.id(), row.id(), release, user.id(), row.state(), approval.approved(), approval.partial());
        int number = 0;
        for (var step : approval.steps()) {
            if (step.when() != null && !step.when().matches(module, row.values())) continue;
            int stepNumber = ++number;
            int count = tx.execute("""
                    insert into nf_task(process_id,step,assignee,role_name,unanimous,timeout_hours)
                    select distinct ?,?,id,role_name,?,?::integer
                    from nf_identity
                    where role_name=? and id<>? and (? or department=?)
                    """, process, stepNumber, step.all(), step.timeoutHours(),
                    step.role(), user.id(), module.scope() == Definition.Scope.ALL, department);
            require(count > 0, "没有可办理的「" + step.role() + "」，请检查成员、部门和岗位；发起人不能审批自己的申请");
        }
        require(number > 0, "未命中任何审批节点，不能自动通过");
        tx.execute("""
                update nf_task set expires_at=current_timestamp + timeout_hours * interval '1 hour'
                where process_id=? and step=1 and timeout_hours is not null
                """, process);
        Notifications.assigned(tx, process);
    }

    static Map<UUID, Pending> load(DSLContext tx, UUID app, Module module, List<Records.Row> rows, User user) {
        Map<UUID, Pending> result = new HashMap<>();
        if (rows.isEmpty()) return result;
        var pending = tx.fetch("""
                select p.record_id,p.release,p.current_step,t.role_name,t.unanimous,
                  not p.suspended and bool_or(t.decision is null and t.role_name=? and
                    (t.assignee=? or exists(select 1 from nf_delegation d
                      where d.principal=t.assignee and d.delegate=? and d.role_name=t.role_name
                        and d.expires_at>current_timestamp))) as assigned,
                  p.initiator=? and p.current_step=1 and bool_and(t.decision is null) as withdrawable,
                  p.partial_allowed and not exists(select 1 from nf_task n where n.process_id=p.id and n.step>p.current_step),
                  p.approved_quantity,p.suspended
                from nf_approval p join nf_task t on p.id=t.process_id and p.current_step=t.step
                where p.app_id=? and p.module_id=? and p.outcome is null and p.record_id=any(?::uuid[])
                group by p.id,t.role_name,t.unanimous
                """, user.role(), user.id(), user.id(), user.id(), app, module.id(),
                rows.stream().map(Records.Row::id).toArray(UUID[]::new));
        for (var r : pending) {
            var agreed = r.get(8, BigDecimal.class);
            result.put(r.get(0, UUID.class), new Pending(r.get(1, int.class), r.get(2, int.class), r.get(3, String.class),
                    r.get(4, boolean.class), r.get(5, boolean.class), r.get(6, boolean.class), r.get(7, boolean.class),
                    agreed == null ? null : agreed.stripTrailingZeros().toPlainString(), r.get(9, boolean.class)));
        }
        return result;
    }

    static String decide(DSLContext tx, UUID app, Module module, Records.Row row, User user, Operation operation, String input) {
        var p = tx.fetchOne("""
                select * from nf_approval where app_id=? and module_id=? and record_id=? and outcome is null for update
                """, app, module.id(), row.id());
        require(p != null, "没有等待中的审批");
        require(!p.get("suspended", boolean.class), "审批已超时挂起，请联系管理员转交");
        var id = p.get("id", UUID.class);
        int step = p.get("current_step", int.class);
        if (operation == Operation.WITHDRAW) {
            if (!user.id().equals(p.get("initiator")) || step != 1 || tx.fetchOne("""
                    select 1 from nf_task where process_id=? and decision is not null limit 1
                    """, id) != null) throw new ResponseStatusException(FORBIDDEN, "只有发起人可在首次处理前撤回");
        } else {
            var task = tx.fetchOne("""
                    update nf_task set decision=?,decided_at=current_timestamp,decided_by=?
                    where process_id=? and step=? and role_name=? and decision is null
                      and assignee=(select candidate.assignee from nf_task candidate
                        where candidate.process_id=? and candidate.step=? and candidate.role_name=? and candidate.decision is null
                          and (candidate.assignee=? or exists(select 1 from nf_delegation d
                            where d.principal=candidate.assignee and d.delegate=? and d.role_name=candidate.role_name
                              and d.expires_at>current_timestamp))
                        order by case when candidate.assignee=? then 0 else 1 end,candidate.assignee limit 1)
                    returning unanimous
                    """, operation.name(), user.id(), id, step, user.role(), id, step, user.role(),
                    user.id(), user.id(), user.id());
            if (task == null) throw new ResponseStatusException(FORBIDDEN, "不是当前审批人或已处理");
            if (operation == Operation.APPROVE) {
                boolean more = tx.fetchOne("select 1 from nf_task where process_id=? and step=? limit 1", id, step + 1) != null;
                if (!more && p.get("partial_allowed", boolean.class)) {
                    require(input != null && input.matches("\\d{1,18}(\\.\\d{1,6})?"), "请填写非负核准量，最多 6 位小数");
                    var amount = new BigDecimal(input);
                    var requested = new BigDecimal(row.values().get(module.ledger().quantity()));
                    require(amount.compareTo(requested) <= 0, "核准量不能大于申请量");
                    var agreed = p.get("approved_quantity", BigDecimal.class);
                    require(agreed == null || agreed.compareTo(amount) == 0, "会签核准量须一致，有异议请退回");
                    if (agreed == null) tx.execute("update nf_approval set approved_quantity=? where id=?", amount, id);
                } else require(input == null, "只有允许部分核准的终审节点可以填写核准量");
                if (task.get(0, boolean.class) && tx.fetchOne("""
                        select 1 from nf_task where process_id=? and step=? and decision is null limit 1
                        """, id, step) != null) return row.state();
                if (more) {
                    tx.execute("update nf_approval set current_step=current_step+1 where id=?", id);
                    tx.execute("""
                            update nf_task set expires_at=current_timestamp + timeout_hours * interval '1 hour'
                            where process_id=? and step=? and timeout_hours is not null
                            """, id, step + 1);
                    Notifications.assigned(tx, id);
                    return row.state();
                }
            }
        }
        tx.execute("update nf_approval set outcome=? where id=?", operation.name(), id);
        if (operation != Operation.WITHDRAW) {
            Notifications.send(tx, app, module.id(), row.id(), p.get("initiator", UUID.class),
                    operation == Operation.APPROVE ? "申请已通过" : "申请已退回");
        }
        return p.get(operation == Operation.APPROVE ? "approved_state" : "returned_state", String.class);
    }

    static int expire(Platform platform) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var processes = tx.fetch("""
                    select distinct p.id,p.app_id,p.module_id,p.record_id,p.initiator
                    from nf_approval p join nf_task t on p.id=t.process_id and p.current_step=t.step
                    where p.outcome is null and not p.suspended and t.decision is null
                      and t.expires_at is not null and t.expires_at<=current_timestamp
                    limit 50
                    """);
            int count = 0;
            for (var process : processes) {
                if (tx.execute("""
                        update nf_approval set suspended=true
                        where id=? and outcome is null and not suspended
                        """, process.get(0, UUID.class)) == 1) {
                    Notifications.send(tx, process.get(1, UUID.class), process.get(2, String.class),
                            process.get(3, UUID.class), process.get(4, UUID.class), "审批超时，已挂起待转交");
                    count++;
                }
            }
            return count;
        });
    }
}
