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
    record Pending(int release, int step, String role, boolean unanimous, boolean assigned, boolean withdrawable,
                   Boolean partial, String agreed) {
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
            int count = tx.execute("""
                    insert into nf_task(process_id,step,assignee,role_name,unanimous)
                    select distinct ?,?,id,role_name,? from nf_identity
                    where role_name=? and id<>? and (? or department=?)
                    """, process, ++number, step.all(), step.role(), user.id(), module.scope() == Definition.Scope.ALL, department);
            require(count > 0, "没有可办理的「" + step.role() + "」，请检查成员、部门和岗位；发起人不能审批自己的申请");
        }
        require(number > 0, "未命中任何审批节点，不能自动通过");
        Notifications.assigned(tx, process);
    }

    static Map<UUID, Pending> load(DSLContext tx, UUID app, Module module, List<Records.Row> rows, User user) {
        Map<UUID, Pending> result = new HashMap<>();
        if (rows.isEmpty()) return result;
        var pending = tx.fetch("""
                select p.record_id,p.release,p.current_step,t.role_name,t.unanimous,
                  bool_or(t.assignee=? and t.role_name=? and t.decision is null) as assigned,
                  p.initiator=? and p.current_step=1 and bool_and(t.decision is null) as withdrawable,
                  p.partial_allowed and not exists(select 1 from nf_task n where n.process_id=p.id and n.step>p.current_step),
                  p.approved_quantity
                from nf_approval p join nf_task t on p.id=t.process_id and p.current_step=t.step
                where p.app_id=? and p.module_id=? and p.outcome is null and p.record_id=any(?::uuid[])
                group by p.id,t.role_name,t.unanimous
                """, user.id(), user.role(), user.id(), app, module.id(), rows.stream().map(Records.Row::id).toArray(UUID[]::new));
        for (var r : pending) {
            var agreed = r.get(8, BigDecimal.class);
            result.put(r.get(0, UUID.class), new Pending(r.get(1, int.class), r.get(2, int.class), r.get(3, String.class),
                    r.get(4, boolean.class), r.get(5, boolean.class), r.get(6, boolean.class), r.get(7, boolean.class),
                    agreed == null ? null : agreed.stripTrailingZeros().toPlainString()));
        }
        return result;
    }

    static String decide(DSLContext tx, UUID app, Module module, Records.Row row, User user, Operation operation, String input) {
        var p = tx.fetchOne("""
                select * from nf_approval where app_id=? and module_id=? and record_id=? and outcome is null for update
                """, app, module.id(), row.id());
        require(p != null, "没有等待中的审批");
        var id = p.get("id", UUID.class);
        int step = p.get("current_step", int.class);
        if (operation == Operation.WITHDRAW) {
            if (!user.id().equals(p.get("initiator")) || step != 1 || tx.fetchOne("""
                    select 1 from nf_task where process_id=? and decision is not null limit 1
                    """, id) != null) throw new ResponseStatusException(FORBIDDEN, "只有发起人可在首次处理前撤回");
        } else {
            var task = tx.fetchOne("""
                    update nf_task set decision=?,decided_at=current_timestamp
                    where process_id=? and step=? and assignee=? and role_name=? and decision is null returning unanimous
                    """, operation.name(), id, step, user.id(), user.role());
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
}
