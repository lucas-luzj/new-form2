package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;
import static org.springframework.http.HttpStatus.FORBIDDEN;

final class Claims {
    record Holder(String login, boolean mine, String since, boolean review) {}

    static Map<UUID, Holder> load(DSLContext tx, UUID app, Module module, List<Records.Row> rows, User user) {
        if (module.claim() == null) return Map.of();
        var holders = new HashMap<UUID, Holder>();
        var records = tx.fetch("""
                select c.record_id,u.login,c.holder=?,c.claimed_at::text,
                       c.idle_basis='ACTIVITY' and c.last_activity is null
                  from nf_claim c join nf_user u on c.holder=u.id
                where c.app_id=? and c.module_id=? and c.record_id=any(?::uuid[])
                """, user.id(), app, module.id(), rows.stream().map(Records.Row::id).toArray(UUID[]::new));
        for (var r : records) {
            holders.put(r.get(0, UUID.class), new Holder(r.get(1, String.class), r.get(2, boolean.class),
                    r.get(3, String.class), r.get(4, boolean.class)));
        }
        return holders;
    }

    static void apply(DSLContext tx, UUID app, Module module, Records.Row row, User user, Records.Operation operation, int release) {
        var rule = module.claim();
        require(rule != null, "模块未配置领取规则");
        var current = load(tx, app, module, List.of(row), user).get(row.id());
        if (operation == Records.Operation.CLAIM) {
            require(current == null, "记录已领取");
            if (!user.allows(rule.role())) throw new ResponseStatusException(FORBIDDEN, "没有领取权限");
            // Different records may compete for the same person's last available slot.
            tx.fetchOne("select id from nf_user where id=? for update", user.id());
            int used = tx.fetchOne("select count(*) from nf_claim where app_id=? and module_id=? and holder=?",
                    app, module.id(), user.id()).get(0, int.class);
            require(used < rule.limit(), "领取名额已达上限：" + rule.limit());
            var timer = rule.recycle();
            OffsetDateTime lastActivity = null;
            if (timer != null) {
                lastActivity = tx.fetchOne("""
                        select max(occurred_at) from nf_history
                        where app_id=? and module_id=? and operation=?
                          and result->'values'->>?=? and occurred_at<=clock_timestamp()
                        """, app, timer.source(), timer.action(), timer.reference(), row.id().toString())
                        .get(0, OffsetDateTime.class);
            }
            tx.execute("""
                    insert into nf_claim(app_id,module_id,record_id,holder,rule_release,hold_days,idle_days,
                                         source_module,source_field,source_action,last_activity,idle_basis)
                    values(?,?,?,?,?,?,?,?,?,?,?::timestamptz,?)
                    """, app, module.id(), row.id(), user.id(), release, timer == null ? null : timer.holdDays(),
                    timer == null ? null : timer.idleDays(), timer == null ? null : timer.source(),
                    timer == null ? null : timer.reference(), timer == null ? null : timer.action(), lastActivity,
                    timer == null ? Definition.RecycleBasis.CLAIM_OR_ACTIVITY.name() : timer.basis().name());
        } else if (operation == Records.Operation.RELEASE) {
            require(current != null, "记录尚未领取");
            if (!current.mine && !user.admin()) throw new ResponseStatusException(FORBIDDEN, "仅持有人或管理员可退回");
            tx.execute("delete from nf_claim where app_id=? and module_id=? and record_id=?", app, module.id(), row.id());
        } else if (current != null && !current.mine && !user.admin()) {
            throw new ResponseStatusException(FORBIDDEN, "记录已由其他成员领取");
        }
    }

    static void activity(DSLContext tx, UUID app, Module module, Records.Row row, User user, String action) {
        for (var reference : module.fields()) {
            if (reference.target() == null || !row.values().containsKey(reference.id())) continue;
            tx.execute("""
                    update nf_claim set last_activity=clock_timestamp()
                    where app_id=? and module_id=? and record_id=? and holder=? and idle_days is not null
                      and source_module=? and source_field=? and source_action=?
                    """, app, reference.target(), UUID.fromString(row.values().get(reference.id())), user.id(),
                    module.id(), reference.id(), action);
        }
    }

    static void checkBindings(DSLContext tx, UUID app, Definition next) {
        for (var r : tx.fetch("select distinct source_module,source_action from nf_claim where app_id=? and idle_days is not null", app)) {
            require(next.module(r.get(0, String.class)).actions().stream().anyMatch(a -> a.name().equals(r.get(1))),
                    "仍有领取记录按此动作计算空闲时间，不能删除或改名");
        }
    }

    private static final String DUE = """
            idle_days is not null
            and ?::timestamptz >= claimed_at + hold_days * interval '24 hours'
            and case
                when idle_basis='ACTIVITY' then
                    last_activity is not null
                    and ?::timestamptz > last_activity + idle_days * interval '24 hours'
                else
                    ?::timestamptz > greatest(claimed_at,last_activity) + idle_days * interval '24 hours'
            end
            """;

    static int recycle(Platform platform) {
        return recycle(platform, platform.db.fetchSingle("select current_timestamp").get(0, OffsetDateTime.class));
    }

    static int recycle(Platform platform, OffsetDateTime cutoff) {
        var candidates = platform.db.fetch("select app_id,module_id,record_id from nf_claim where " + DUE
                + " order by claimed_at limit 100", cutoff, cutoff, cutoff);
        int count = 0;
        for (var item : candidates) {
            var app = item.get(0, UUID.class);
            var key = item.get(1, String.class);
            var id = item.get(2, UUID.class);
            boolean done = platform.db.transactionResult(c -> {
                var tx = c.dsl();
                int release = tx.fetchSingle("select active from nf_app where id=? for share", app).get(0, int.class);
                var module = platform.release(tx, app, release).module(key);
                var table = Records.tableFor(app, module);
                var record = field(name("id"), UUID.class).eq(id);
                var revision = field(name("revision"), Integer.class);
                int next = tx.select(revision).from(table).where(record).forUpdate().fetchSingle(revision) + 1;
                var claim = tx.fetchOne("delete from nf_claim where app_id=? and module_id=? and record_id=? and "
                        + DUE + " returning holder,rule_release", app, key, id, cutoff, cutoff, cutoff);
                if (claim == null) return false;
                tx.update(table).set(revision, next).where(record).execute();
                tx.execute("""
                        insert into nf_auto_release(app_id,module_id,record_id,revision,release,former_holder,rule_release)
                        values(?,?,?,?,?,?,?)
                        """, app, key, id, next, release, claim.get(0), claim.get(1));
                Notifications.send(tx, app, key, id, claim.get(0, UUID.class), "领取已自动回收");
                return true;
            });
            if (done) count++;
        }
        return count;
    }
}
