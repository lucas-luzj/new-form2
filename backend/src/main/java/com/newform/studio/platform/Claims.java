package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.springframework.http.HttpStatus.FORBIDDEN;

final class Claims {
    record Holder(String login, boolean mine, String since) {}

    static Map<UUID, Holder> load(DSLContext tx, UUID app, Module module, List<Records.Row> rows, User user) {
        if (module.claim() == null) return Map.of();
        var holders = new HashMap<UUID, Holder>();
        var records = tx.fetch("""
                select c.record_id,u.login,c.holder=?,c.claimed_at::text from nf_claim c join nf_user u on c.holder=u.id
                where c.app_id=? and c.module_id=? and c.record_id=any(?::uuid[])
                """, user.id(), app, module.id(), rows.stream().map(Records.Row::id).toArray(UUID[]::new));
        for (var r : records) {
            holders.put(r.get(0, UUID.class), new Holder(r.get(1, String.class), r.get(2, boolean.class), r.get(3, String.class)));
        }
        return holders;
    }

    static void apply(DSLContext tx, UUID app, Module module, Records.Row row, User user, Records.Operation operation) {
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
            tx.execute("insert into nf_claim(app_id,module_id,record_id,holder) values(?,?,?,?)", app, module.id(), row.id(), user.id());
        } else if (operation == Records.Operation.RELEASE) {
            require(current != null, "记录尚未领取");
            if (!current.mine && !user.admin()) throw new ResponseStatusException(FORBIDDEN, "仅持有人或管理员可退回");
            tx.execute("delete from nf_claim where app_id=? and module_id=? and record_id=?", app, module.id(), row.id());
        } else if (current != null && !current.mine && !user.admin()) {
            throw new ResponseStatusException(FORBIDDEN, "记录已由其他成员领取");
        }
    }
}
