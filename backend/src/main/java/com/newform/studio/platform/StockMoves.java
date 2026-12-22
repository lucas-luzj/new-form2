package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Action;
import com.newform.studio.platform.Definition.Direction;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.jooq.Record;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;

/** 按单据明细增减关联记录上的数量，并保留可撤销的过账流水。 */
final class StockMoves {
    private static final String OUTSTANDING = """
            select id, line_no, target_module, target_id, field_id, delta from nf_stock_move m
            where app_id=? and source_module=? and source_id=? and reverses is null
              and not exists(select 1 from nf_stock_move r where r.reverses=m.id)
            order by id
            """;

    private record Change(String module, UUID target, String field, BigDecimal delta, Long reverses, int line) {}

    static boolean posted(DSLContext tx, UUID app, String module, UUID id) {
        return !tx.fetch(OUTSTANDING + " limit 1", app, module, id).isEmpty();
    }

    static List<Records.Event> history(DSLContext tx, UUID app, Definition definition, User user, String module, UUID id) {
        var visible = new java.util.HashMap<String, Boolean>();
        return tx.fetch("""
                select u.login, m.delta, m.source_label, m.source_module, m.source_id, m.action, m.target_revision,
                       m.release, m.occurred_at::text, m.reverses
                from nf_stock_move m join nf_user u on m.actor=u.id
                where m.app_id=? and m.target_module=? and m.target_id=? order by m.id
                """, app, module, id).map(r -> {
            var source = r.get("source_module", String.class);
            var sourceId = r.get("source_id", UUID.class);
            boolean readable = visible.computeIfAbsent(source + "/" + sourceId,
                    unused -> visible(tx, app, definition, user, source, sourceId));
            var delta = r.get("delta", BigDecimal.class);
            var operation = (r.get("reverses") == null ? "库存 " : "撤销过账 ") + (delta.signum() > 0 ? "+" : "")
                    + delta.stripTrailingZeros().toPlainString() + "（" + (readable ? r.get("source_label", String.class)
                    : "关联单据") + " · " + r.get("action", String.class) + "）";
            return new Records.Event(r.get("login", String.class), operation, r.get("target_revision", Integer.class),
                    r.get("release", Integer.class), r.get("occurred_at", String.class), null, null, null, null);
        });
    }

    private static boolean visible(DSLContext tx, UUID app, Definition definition, User user, String key, UUID id) {
        var source = definition.modules().stream().filter(m -> m.id().equals(key)).findFirst().orElse(null);
        if (source == null) return false;
        var projected = source.project(user, definition);
        return projected.readable(user) && tx.fetchExists(Records.tableFor(app, source),
                Records.scope(user, projected).and(field(name("id"), UUID.class).eq(id)));
    }

    static void apply(DSLContext tx, UUID app, Definition definition, Module module, Action action, UUID id,
                      int revision, int release, User user, String label) {
        var effect = action.stock();
        var outstanding = tx.fetch(OUTSTANDING, app, module.id(), id);
        var changes = new ArrayList<Change>();
        if (effect.direction() == Direction.REVERSE) {
            for (Record row : outstanding) {
                changes.add(new Change(row.get("target_module", String.class), row.get("target_id", UUID.class),
                        row.get("field_id", String.class), row.get("delta", BigDecimal.class).negate(),
                        row.get("id", Long.class), row.get("line_no", Integer.class)));
            }
        } else {
            require(outstanding.isEmpty(), "本单已过账，请先撤销原过账");
            var detail = module.field(effect.detail());
            var item = detail.column(effect.item());
            var lines = DetailLines.load(tx, app, module, detail, List.of(id)).getOrDefault(id, List.of());
            require(!lines.isEmpty(), action.name() + "：请先填写" + detail.label());
            int line = 0;
            for (var values : lines) {
                ++line;
                var target = values.get(item.id());
                var quantity = values.get(effect.quantity());
                require(target != null && quantity != null && new BigDecimal(quantity).signum() > 0,
                        detail.label() + "第 " + line + " 行：请选择" + item.label() + "并填写大于 0 的数量");
                var delta = new BigDecimal(quantity);
                changes.add(new Change(item.target(), UUID.fromString(target), effect.target(),
                        effect.direction() == Direction.IN ? delta : delta.negate(), null, line));
            }
        }
        post(tx, app, definition, module, action, id, revision, release, user, label, changes);
    }

    private static void post(DSLContext tx, UUID app, Definition definition, Module source, Action action,
                             UUID sourceId, int revision, int release, User user, String label, List<Change> changes) {
        var grouped = new LinkedHashMap<String, List<Change>>();
        changes.stream().sorted((a, b) -> (a.module + a.target).compareTo(b.module + b.target))
                .forEach(c -> grouped.computeIfAbsent(c.module + "/" + c.target, unused -> new ArrayList<>()).add(c));
        var idField = field(name("id"), UUID.class);
        var revField = field(name("revision"), Integer.class);
        for (var group : grouped.values()) {
            var first = group.getFirst();
            var target = definition.module(first.module);
            var table = Records.tableFor(app, target);
            var record = tx.select().from(table).where(idField.eq(first.target)).forUpdate().fetchOne();
            require(record != null, "第 " + first.line + " 行关联的记录已不存在");
            var before = Records.values(target.fields(), record);
            var values = new LinkedHashMap<>(before);
            var updates = new LinkedHashMap<org.jooq.Field<?>, Object>();
            for (var change : group) {
                var current = new BigDecimal(values.getOrDefault(change.field, "0"));
                var next = current.add(change.delta);
                if (change.delta.signum() < 0 && next.signum() < 0) {
                    throw new IllegalArgumentException(shortage(tx, app, definition, target, first.target, user,
                            change, current));
                }
                require(next.precision() - next.scale() <= 16, "库存超出 16 位整数范围");
                values.put(change.field, next.toPlainString());
                updates.put(field(name("f_" + change.field), BigDecimal.class), next);
            }
            int next = record.get("revision", Integer.class) + 1;
            updates.put(revField, next);
            tx.update(table).set(updates).where(idField.eq(first.target)).execute();
            Records.recompute(tx, app, target, first.target);
            var saved = tx.select().from(table).where(idField.eq(first.target)).fetchSingle();
            AllocationBook.checkWrite(tx, app, definition, target, before, Records.projected(target, saved));
            for (var change : group) {
                tx.execute("""
                        insert into nf_stock_move(app_id, release, source_module, source_id, source_revision,
                            source_label, action, target_module, target_id, target_revision, field_id, line_no,
                            delta, reverses, actor)
                        values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, app, release, source.id(), sourceId, revision, label, action.name(), change.module,
                        change.target, next, change.field, change.line, change.delta, change.reverses, user.id());
            }
        }
    }

    private static String shortage(DSLContext tx, UUID app, Definition definition, Module target, UUID id, User user,
                                   Change change, BigDecimal current) {
        String subject = "第 " + change.line + " 行";
        var projected = target.project(user, definition);
        if (projected.readable(user) && projected.fields().stream().anyMatch(f -> f.id().equals(change.field))) {
            var record = tx.select().from(Records.tableFor(app, target))
                    .where(Records.scope(user, projected).and(field(name("id"), UUID.class).eq(id))).fetchOne();
            if (record != null) {
                var caption = projected.fields().stream()
                        .filter(f -> f.type() == Definition.Kind.TEXT)
                        .map(f -> record.get("f_" + f.id(), String.class))
                        .filter(java.util.Objects::nonNull).findFirst().orElse(null);
                return subject + (caption == null ? "" : "「" + caption + "」") + "库存不足：当前 "
                        + current.stripTrailingZeros().toPlainString() + "，本次扣减 "
                        + change.delta.negate().stripTrailingZeros().toPlainString();
            }
        }
        return subject + "库存不足，无法扣减";
    }
}
