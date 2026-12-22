package com.newform.studio.platform;

import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class Notifications {
    record Notice(UUID id, UUID app, String module, UUID record, String subject, String time) {}
    record Failure(UUID id, String subject, String login, int attempts, String error, String time) {}
    record Health(long failed, long overdue, long suspended, long expired) {}

    static Health health(DSLContext db, User admin) {
        admin.requireAdmin();
        return db.fetchSingle("""
                select (select count(*) from nf_outbox where failed_at is not null),
                       (select count(*) from nf_outbox where delivered_at is null and failed_at is null
                          and next_attempt < current_timestamp - interval '1 minute'),
                       (select count(*) from nf_approval where outcome is null and suspended),
                       (select count(*) from nf_approval p where p.outcome is null and not p.suspended
                          and exists(select 1 from nf_task t where t.process_id=p.id and t.step=p.current_step
                             and t.decision is null and t.expires_at < current_timestamp - interval '2 minutes'))
                """).into(Health.class);
    }

    static void assigned(DSLContext tx, UUID process) {
        tx.execute("""
                insert into nf_outbox(app_id,module_id,record_id,recipient,role_name,subject)
                select p.app_id,p.module_id,p.record_id,c.actor,c.role_name,
                    case when bool_or(c.actor=c.assignee) then '收到审批任务' else '收到委托的审批任务' end
                    || ' · 第 ' || p.current_step || ' 步'
                from nf_approval p join nf_approval_candidate c on c.process_id=p.id
                where p.id=? group by p.id,c.actor,c.role_name
                """, process);
    }

    static void send(DSLContext tx, UUID app, String module, UUID record, UUID recipient, String subject) {
        tx.execute("""
                insert into nf_outbox(app_id,module_id,record_id,recipient,subject) values(?,?,?,?,?)
                """, app, module, record, recipient, subject);
    }

    static int dispatch(DSLContext db) {
        int count = 0;
        while (count < 50) {
            boolean found = db.transactionResult(c -> {
                var tx = c.dsl();
                var job = tx.fetchOne("""
                        select id,attempts from nf_outbox where delivered_at is null and failed_at is null
                        and next_attempt<=current_timestamp order by next_attempt,id limit 1 for update skip locked
                        """);
                if (job == null) return false;
                var id = job.get(0, UUID.class);
                try {
                    // A savepoint lets the worker record a failed delivery without giving up the job lock.
                    tx.transaction(inner -> inner.dsl().execute(
                            "insert into nf_notice(id) values(?) on conflict (id) do nothing", id));
                } catch (DataAccessException e) {
                    int attempt = job.get(1, int.class) + 1;
                    LoggerFactory.getLogger(Notifications.class).error("Notice {} attempt {} failed", id, attempt, e);
                    tx.execute("""
                            update nf_outbox set attempts=?,last_error=?,
                              next_attempt=current_timestamp + ? * interval '1 minute',
                              failed_at=case when ? then current_timestamp end where id=?
                            """, attempt, e.sqlState(), 1 << (attempt - 1), attempt >= 5, id);
                    return true;
                }
                tx.execute("update nf_outbox set delivered_at=current_timestamp,attempts=attempts+1,last_error=null where id=?", id);
                return true;
            });
            if (!found) break;
            count++;
        }
        return count;
    }

    static List<Notice> unread(Platform platform, User user) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var notices = tx.fetch("""
                    select o.id,o.app_id,o.module_id,o.record_id,o.subject,o.created_at::text
                    from nf_notice n join nf_outbox o using(id) where n.read_at is null
                      and o.recipient=? and (o.role_name is null or o.role_name=?)
                    order by o.created_at desc,o.id
                    """, user.id(), user.role()).into(Notice.class);
            if (notices.isEmpty()) return List.of();
            var visible = new HashSet<UUID>();
            var apps = notices.stream().map(Notice::app).distinct().toArray(UUID[]::new);
            for (var a : tx.fetch("select id,active from nf_app where id=any(?::uuid[]) order by id for share", (Object) apps)) {
                var app = a.get(0, UUID.class);
                var definition = platform.release(tx, app, a.get(1, int.class)).project(user);
                for (var module : definition.modules()) {
                    var group = notices.stream().filter(n -> app.equals(n.app) && module.id().equals(n.module)).toList();
                    if (group.isEmpty()) continue;
                    var key = field(name("id"), UUID.class);
                    var ids = tx.select(key).from(Records.tableFor(app, module)).where(Records.scope(user, module)
                            .and(key.in(group.stream().map(Notice::record).toList()))).fetchSet(key);
                    for (var n : group) if (ids.contains(n.record)) visible.add(n.id);
                }
            }
            return notices.stream().filter(n -> visible.contains(n.id)).limit(100).toList();
        });
    }

    static void read(Platform platform, User user, UUID id) {
        platform.db.transaction(c -> {
            var tx = c.dsl();
            var row = tx.fetchOne("""
                    select a.id,a.active,o.module_id,o.record_id from nf_outbox o join nf_app a on a.id=o.app_id
                    where o.id=? and o.recipient=? and (o.role_name is null or o.role_name=?) for share of a
                    """, id, user.id(), user.role());
            require(row != null, "通知不存在或不可见");
            UUID app = row.get(0, UUID.class);
            var module = platform.release(tx, app, row.get(1, int.class)).project(user).module(row.get(2, String.class));
            require(tx.fetchExists(Records.tableFor(app, module), Records.scope(user, module)
                    .and(field(name("id"), UUID.class).eq(row.get(3, UUID.class)))), "通知不存在或不可见");
            require(tx.execute("update nf_notice set read_at=coalesce(read_at,current_timestamp) where id=?", id) == 1,
                    "通知不存在或不可见");
        });
    }

    static List<Failure> failures(DSLContext db, User user) {
        user.requireAdmin();
        return db.fetch("""
                select o.id,o.subject,u.login,o.attempts,o.last_error,o.failed_at::text
                from nf_outbox o join nf_user u on o.recipient=u.id where failed_at is not null
                order by failed_at limit 100
                """).into(Failure.class);
    }

    static void retry(DSLContext db, User user, UUID id) {
        user.requireAdmin();
        require(db.execute("""
                update nf_outbox set attempts=0,failed_at=null,next_attempt=current_timestamp
                where id=? and failed_at is not null and delivered_at is null
                """, id) == 1, "通知不在失败队列中");
    }
}
