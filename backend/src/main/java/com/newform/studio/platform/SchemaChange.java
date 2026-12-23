package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Kind;
import com.newform.studio.platform.Definition.Module;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Table;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import static org.jooq.impl.DSL.*;

/**
 * 比较已发布版本和新定义，列出会影响存量数据的改动，并在发布时迁移数据。
 * 计划阶段只读；预览与执行共用同一份逻辑。
 */
final class SchemaChange {
    record Impact(String module, String item, String effect, int records) {}

    private final DSLContext tx;
    private final UUID app;
    private final Definition next;
    private final Conversion.Target converted;
    private final List<Impact> impacts = new ArrayList<>();
    private final List<Runnable> before = new ArrayList<>();
    private final List<Runnable> after = new ArrayList<>();
    private final Map<String, Module> retained = new HashMap<>();

    private SchemaChange(DSLContext tx, UUID app, Definition next, Conversion.Target converted) {
        this.tx = tx;
        this.app = app;
        this.next = next;
        this.converted = converted;
    }

    static SchemaChange plan(DSLContext tx, UUID app, Definition previous, Definition next,
                             Conversion.Target converted) {
        var change = new SchemaChange(tx, app, next, converted);
        for (var old : previous.modules()) {
            var updated = module(next, old.id());
            if (updated == null) change.removeModule(old);
            else change.alterModule(previous, old, updated);
        }
        change.claimTimers();
        return change;
    }

    /**
     * 余额键变化时删除旧索引，新索引由 Records.migrate 在补齐列之后建立。
     * 键列已经存在时提前查重，让发布审阅就能发现重复数据；本次新增或重建的列还没有值，无需预查。
     */
    private void balanceIndex(Module old, Module updated) {
        var beforeKeys = old.balance() == null ? List.<String>of() : old.balance().keys();
        var keys = updated.balance() == null ? List.<String>of() : updated.balance().keys();
        if (keys.equals(beforeKeys)) return;
        if (!beforeKeys.isEmpty()) {
            before.add(() -> tx.execute("drop index if exists " + Records.balanceIndexName(app, old)));
        }
        boolean stored = keys.stream().allMatch(key -> {
            var was = find(old.fields(), key);
            return was != null && was.type() == Kind.REFERENCE
                    && Objects.equals(was.target(), updated.field(key).target());
        });
        if (!keys.isEmpty() && stored) Records.requireUniqueKeys(tx, app, updated);
    }

    List<Impact> impacts() {
        return List.copyOf(impacts);
    }

    /** 传给建表迁移的旧模块：已删除或需要重建的字段不再视为存在。 */
    Module retained(String module) {
        return retained.get(module);
    }

    void prepare() {
        before.forEach(Runnable::run);
    }

    void finish() {
        after.forEach(Runnable::run);
    }

    private void report(Module module, String item, String effect, int records) {
        if (records > 0) impacts.add(new Impact(module.name(), item, effect, records));
    }

    private static Module module(Definition definition, String id) {
        return definition.modules().stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
    }

    private static Field find(List<Field> fields, String id) {
        return fields.stream().filter(f -> f.id().equals(id)).findFirst().orElse(null);
    }

    private void removeModule(Module old) {
        int records = tx.fetchCount(Records.tableFor(app, old));
        report(old, "删除模块", "全部记录及其附件、审批、流水将永久删除，已过账到其他模块的库存数量保留", records);
        before.add(() -> purgeModule(tx, app, old));
    }

    private void alterModule(Definition previous, Module old, Module updated) {
        var table = Records.tableFor(app, old);
        var state = field(name("state"), String.class);
        var kept = new ArrayList<Field>();
        boolean recompute = !computed(old).equals(computed(updated));
        var replaced = new ArrayList<String>();

        var removedStates = old.states().stream().filter(s -> !updated.states().contains(s)).toList();
        boolean initialChanged = !old.states().getFirst().equals(updated.states().getFirst());
        String initial = updated.states().getFirst();

        for (var f : old.fields()) {
            var target = find(updated.fields(), f.id());
            boolean converting = converted != null && converted.module().equals(old.id())
                    && converted.field().equals(f.id());
            if (target == null) {
                dropField(old, f, "删除字段");
                recompute = true;
                replaced.add(f.id());
            } else if (converting) {
                kept.add(f);
                recompute = true;
            } else if (f.type() != target.type() || !Objects.equals(f.target(), target.target())) {
                recompute = true;
                if (structural(f) || structural(target)) {
                    dropField(old, f, "字段类型改为" + label(target.type()));
                    replaced.add(f.id());
                } else if (!storage(f).equals(storage(target)) || !Objects.equals(f.target(), target.target())) {
                    replaceColumn(old, f, target);
                    replaced.add(f.id());
                } else {
                    kept.add(f);
                    retype(old, f, target);
                }
            } else if (f.type() == Kind.DETAIL) {
                snapshot(old, f, target);
                var detail = alterDetail(old, f, target);
                kept.add(detail.retained());
                recompute |= detail.recompute();
            } else {
                kept.add(f);
                if (f.type() == Kind.CHOICE || f.type() == Kind.STATE) options(old, f, target);
                required(old, f, target);
                snapshot(old, f, target);
            }
        }
        for (var f : updated.fields()) {
            if (find(old.fields(), f.id()) == null && f.required() && f.type() != Kind.STATE) {
                boolean key = updated.balance() != null && updated.balance().keys().contains(f.id());
                report(updated, f.label(), key
                        ? "新增余额键，已有记录为空，过账匹配不到；请先补填再办理过账"
                        : "新增必填字段，已有记录为空，下次编辑时需补填", tx.fetchCount(table));
            }
        }

        boolean ledgerChanged = !Objects.equals(ledgerCore(old.ledger()), ledgerCore(updated.ledger()));
        boolean allocationChanged = !Objects.equals(allocationCore(old.allocation()), allocationCore(updated.allocation()));
        boolean booked = updated.ledger() != null || updated.allocation() != null;
        if (booked && (!removedStates.isEmpty() || initialChanged)) {
            ledgerChanged |= updated.ledger() != null;
            allocationChanged |= updated.allocation() != null;
        }
        ledgerChanged |= old.ledger() != null && (replaced.contains(old.ledger().resource())
                || replaced.contains(old.ledger().quantity()));
        allocationChanged |= old.allocation() != null && (replaced.contains(old.allocation().quantity())
                || replaced.contains(old.allocation().demand().reference())
                || replaced.contains(old.allocation().supply().reference()));

        // 审批步骤在发起时已固化；只有账本重置或用到的状态被删除时，在途审批才无法继续。
        var pending = affectedApprovals(old, removedStates, ledgerChanged || allocationChanged);
        if (!pending.isEmpty()) cancelApprovals(updated, pending);

        if (ledgerChanged || allocationChanged) resetBooks(old, updated, ledgerChanged, allocationChanged);
        else if (old.ledger() != null && updated.ledger() != null
                && !old.ledger().equals(updated.ledger()) && !sameExceptStocktake(old.ledger(), updated.ledger())) {
            report(updated, "分账规则", "已发生的流水保留，之后按新规则计算", tx.fetchCount(
                    table(name("nf_posting")), appModule(old.id())));
        }
        if (old.ledger() != null && old.ledger().stocktakeRole() != null
                && (updated.ledger() == null || updated.ledger().stocktakeRole() == null)) {
            var resource = old.field(old.ledger().resource()).target();
            var rows = appModule(resource);
            report(old, "盘点", "取消盘点后盘点记录删除，余额不再包含盘点调整",
                    tx.fetchCount(table(name("nf_stocktake")), rows));
            before.add(() -> tx.deleteFrom(table(name("nf_stocktake"))).where(rows).execute());
        }
        if (updated.ledger() != null && (ledgerChanged || old.ledger() == null)) fillOpening(updated);

        if (!removedStates.isEmpty()) {
            report(updated, "状态", "删除状态“" + String.join("、", removedStates) + "”，这些记录改为“" + initial + "”",
                    tx.fetchCount(table, state.in(removedStates)));
            before.add(() -> tx.update(table).set(state, initial).where(state.in(removedStates)).execute());
        }

        if (old.claim() != null && updated.claim() == null) {
            report(updated, "领取规则", "取消领取后现有持有人记录清除",
                    tx.fetchCount(table(name("nf_claim")), appModule(old.id())));
            before.add(() -> tx.deleteFrom(table(name("nf_claim"))).where(appModule(old.id())).execute());
        }

        retained.put(old.id(), new Module(old.id(), old.name(), kept, old.states(), old.actions(), old.readRole(),
                old.writeRole(), old.scope(), old.ledger(), old.reminder(), old.claim(), old.allocation(),
                old.layouts(), old.pattern(), old.balance(), old.checks()));
        balanceIndex(old, updated);

        for (var f : updated.fields()) {
            var before = find(old.fields(), f.id());
            if (before != null && f.decision() != null && !f.decision().equals(before.decision())) {
                report(updated, f.label(), "判断规则变化，已有记录保留原结果，执行动作前需重新保存", tx.fetchCount(table));
            }
        }

        // 只改判断表时保留历史结果，由记录的重新保存确认；公式变化才批量重算。
        if (recompute && updated.fields().stream().anyMatch(SchemaChange::isCalculated)) {
            report(updated, "计算字段", "按新的计算规则重算已有记录", tx.fetchCount(table));
            after.add(() -> recomputeAll(updated));
        }
    }

    private void dropField(Module module, Field f, String reason) {
        var table = Records.tableFor(app, module);
        if (f.type() == Kind.FILE) {
            var files = appModule(module.id()).and(field(name("field_id"), String.class).eq(f.id()));
            report(module, f.label(), reason + "，附件永久删除", tx.select(countDistinct(field(name("record_id"))))
                    .from(table(name("nf_attachment"))).where(files).fetchSingle().value1());
            before.add(() -> tx.deleteFrom(table(name("nf_attachment"))).where(files).execute());
            return;
        }
        var column = field(name("f_" + f.id()));
        if (f.type() == Kind.DETAIL) {
            var lines = DetailLines.lines(app, module, f);
            report(module, f.label(), reason + "，明细行永久删除",
                    tx.select(countDistinct(field(name("parent_id")))).from(lines).fetchSingle().value1());
            before.add(() -> {
                tx.dropTable(lines).execute();
                if (f.total() != null) tx.alterTable(table).dropColumn(column).execute();
            });
            return;
        }
        report(module, f.label(), reason + "，已填写的值永久删除", tx.fetchCount(table, column.isNotNull()));
        before.add(() -> {
            tx.alterTable(table).dropColumn(column).execute();
            if (f.numbering() != null) {
                tx.execute("delete from nf_serial where app_id=? and module_id=? and field_id=?",
                        app, module.id(), f.id());
            }
        });
        dropEffects(module, f);
    }

    private void dropEffects(Module module, Field f) {
        var effects = field(name("app_id"), UUID.class).eq(app)
                .and(field(name("target_module"), String.class).eq(module.id()))
                .and(field(name("field_id"), String.class).eq(f.id()));
        int count = tx.fetchCount(table(name("nf_effect")), effects);
        if (count == 0) return;
        report(module, f.label(), "相关过账流水删除", count);
        before.add(() -> tx.deleteFrom(table(name("nf_effect"))).where(effects).execute());
    }

    private void replaceColumn(Module module, Field from, Field to) {
        var table = Records.tableFor(app, module);
        var id = field(name("id"), UUID.class);
        var column = field(name("f_" + from.id()));
        var values = read(tx.select().from(table).where(column.isNotNull()).fetch(), from, id);
        reportConversion(module, from.label(), from, to, values.values());
        dropEffects(module, from);
        var saved = new LinkedHashMap<UUID, Object>();
        before.add(() -> {
            read(tx.select().from(table).where(column.isNotNull()).fetch(), from, id)
                    .forEach((key, raw) -> saved.put(key, convert(from, to, raw)));
            tx.alterTable(table).dropColumn(column).execute();
        });
        after.add(() -> saved.forEach((key, value) -> {
            if (value == null) return;
            tx.update(table).set(Map.of(field(name("f_" + to.id()), Records.type(to)), value))
                    .where(id.eq(key)).execute();
        }));
    }

    private void reportConversion(Module module, String item, Field from, Field to, Collection<String> values) {
        if (from.type() == Kind.REFERENCE && to.type() == Kind.REFERENCE) {
            report(module, item, "关联模块变更，原关联清空", values.size());
            return;
        }
        long lost = values.stream().filter(raw -> convert(from, to, raw) == null).count();
        report(module, item, "类型由" + label(from.type()) + "改为" + label(to.type()) + "，已有值转换"
                + (lost > 0 ? "，其中 " + lost + " 条无法转换将清空" : ""), values.size());
    }

    private static Map<UUID, String> read(List<Record> rows, Field f, org.jooq.Field<UUID> key) {
        var values = new LinkedHashMap<UUID, String>();
        for (var row : rows) {
            var raw = Records.values(List.of(f), row).get(f.id());
            if (raw != null) values.put(row.get(key), raw);
        }
        return values;
    }

    private static Object convert(Field from, Field to, String raw) {
        if (raw == null || from.type() == Kind.REFERENCE || to.type() == Kind.REFERENCE) return null;
        if (from.type() == Kind.DATETIME && to.type() == Kind.DATE) raw = raw.substring(0, 10);
        if (from.type() == Kind.DATE && to.type() == Kind.DATETIME) raw = raw + "T00:00";
        if (storage(to).equals("text")) return raw;
        try {
            return to.parse(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 同为文本存储的类型切换，列无需重建，只处理不再合法的值。 */
    private void retype(Module module, Field from, Field to) {
        var table = Records.tableFor(app, module);
        var column = field(name("f_" + from.id()), String.class);
        if (from.type() == Kind.STATE) before.add(() -> tx.alterTable(table).alterColumn(column).dropDefault().execute());
        if (to.type() == Kind.STATE) {
            var first = to.options().getFirst();
            var invalid = column.isNull().or(column.notIn(to.options()));
            report(module, to.label(), "改为受控状态，不在选项中的值改为“" + first + "”", tx.fetchCount(table, invalid));
            before.add(() -> {
                tx.update(table).set(column, first).where(invalid).execute();
                tx.alterTable(table).alterColumn(column).defaultValue(inline(first)).execute();
                tx.alterTable(table).alterColumn(column).setNotNull().execute();
            });
            return;
        }
        if (from.type() == Kind.STATE || !to.required()) {
            before.add(() -> tx.alterTable(table).alterColumn(column).dropNotNull().execute());
        }
        if (to.type() == Kind.CHOICE) {
            report(module, to.label(), "改为单选，不在选项中的原值保留，下次编辑时需重新选择",
                    tx.fetchCount(table, column.isNotNull().and(column.notIn(to.options()))));
        } else if (to.type() == Kind.TEXT && from.type() == Kind.MEMO) {
            report(module, to.label(), "超过 300 字的内容保留，下次编辑时需缩短",
                    tx.fetchCount(table, length(column).gt(300)));
        }
        required(module, from, to);
    }

    private void options(Module module, Field from, Field to) {
        var removed = from.options().stream().filter(o -> !to.options().contains(o)).toList();
        var table = Records.tableFor(app, module);
        var column = field(name("f_" + from.id()), String.class);
        if (to.type() == Kind.STATE) {
            var first = to.options().getFirst();
            if (!removed.isEmpty()) {
                report(module, to.label(), "删除状态“" + String.join("、", removed) + "”，这些记录改为“" + first + "”",
                        tx.fetchCount(table, column.in(removed)));
                before.add(() -> tx.update(table).set(column, first).where(column.in(removed)).execute());
            }
            if (!first.equals(from.options().getFirst())) {
                before.add(() -> tx.alterTable(table).alterColumn(column).defaultValue(inline(first)).execute());
            }
        } else if (!removed.isEmpty()) {
            report(module, to.label(), "删除选项“" + String.join("、", removed) + "”，原值保留，下次编辑时需重新选择",
                    tx.fetchCount(table, column.in(removed)));
        }
    }

    private void snapshot(Module module, Field from, Field to) {
        if (to.snapshot() != null && !to.snapshot().equals(from.snapshot())) {
            report(module, to.label(), "快照绑定变化，已办理记录保留原值，新的办理开始按新绑定锁定",
                    tx.fetchCount(Records.tableFor(app, module)));
        }
    }

    private void required(Module module, Field from, Field to) {
        if (from.required() == to.required() || to.type() == Kind.STATE || to.type() == Kind.FILE) return;
        var table = Records.tableFor(app, module);
        var column = field(name("f_" + from.id()));
        if (!to.required()) {
            before.add(() -> tx.alterTable(table).alterColumn(column).dropNotNull().execute());
        } else {
            report(module, to.label(), "改为必填，为空的记录下次编辑时需补填", tx.fetchCount(table, column.isNull()));
        }
    }

    private record Detail(Field retained, boolean recompute) {}

    private Detail alterDetail(Module module, Field from, Field to) {
        var lines = DetailLines.lines(app, module, from);
        var parent = field(name("parent_id"), UUID.class);
        var line = field(name("line_id"), UUID.class);
        var table = Records.tableFor(app, module);
        int documents = tx.select(countDistinct(parent)).from(lines).fetchSingle().value1();
        before.add(() -> DetailLines.ensure(tx, app, module, from));
        var kept = new ArrayList<Field>();
        boolean recalculate = !Objects.equals(from.total(), to.total());
        for (var column : from.columns()) {
            var updated = find(to.columns(), column.id());
            var name = field(name("f_" + column.id()));
            var item = from.label() + " · " + column.label();
            if (updated == null) {
                recalculate = true;
                report(module, item, "删除明细列，已填写的值永久删除", tx.fetchCount(lines, name.isNotNull()));
                before.add(() -> tx.alterTable(lines).dropColumn(name).execute());
                continue;
            }
            if (!Objects.equals(column.formula(), updated.formula())) recalculate = true;
            if (!storage(column).equals(storage(updated)) || !Objects.equals(column.target(), updated.target())) {
                recalculate = true;
                reportConversion(module, item, column, updated, tx.select().from(lines).where(name.isNotNull())
                        .fetch().stream().map(r -> Records.values(List.of(column), r).get(column.id())).toList());
                var saved = new LinkedHashMap<UUID, Object>();
                before.add(() -> {
                    read(tx.select().from(lines).where(name.isNotNull()).fetch(), column, line)
                            .forEach((key, raw) -> saved.put(key, convert(column, updated, raw)));
                    tx.alterTable(lines).dropColumn(name).execute();
                });
                after.add(() -> saved.forEach((key, value) -> {
                    if (value == null) return;
                    tx.update(lines).set(Map.of(field(name("f_" + updated.id()), Records.type(updated)), value))
                            .where(line.eq(key)).execute();
                }));
                continue;
            }
            kept.add(column);
            if (column.required() && !updated.required()) {
                before.add(() -> tx.alterTable(lines).alterColumn(name).dropNotNull().execute());
            } else if (!column.required() && updated.required()) {
                report(module, item, "改为必填，为空的明细行下次编辑时需补填", tx.fetchCount(lines, name.isNull()));
            }
        }
        for (var column : to.columns()) {
            if (find(from.columns(), column.id()) != null) continue;
            if (column.formula() != null) recalculate = true;
            if (column.required()) report(module, from.label() + " · " + column.label(),
                    "新增必填明细列，已有明细行为空，下次编辑时需补填", tx.fetchCount(lines));
        }
        if (from.total() != null && to.total() == null) {
            report(module, from.label(), "取消合计，合计值删除", tx.fetchCount(table,
                    field(name("f_" + from.id()), BigDecimal.class).ne(BigDecimal.ZERO)));
            before.add(() -> tx.alterTable(table).dropColumn(name("f_" + from.id())).execute());
        }
        if (!from.required() && to.required()) {
            report(module, to.label(), "改为必填，没有明细的记录下次编辑时需补填", tx.fetchCount(table) - documents);
        }
        if (recalculate) {
            report(module, to.label(), "按新的明细配置重算明细行和合计", documents);
            if (from.total() == null && to.total() != null) {
                after.add(() -> tx.alterTable(table).addColumn(name("f_" + to.id()),
                        Records.type(to).nullable(true)).execute());
            }
            after.add(() -> recomputeLines(module, to));
        }
        var retainedDetail = new Field(from.id(), from.label(), from.type(), from.required(), from.options(),
                from.target(), from.visibleRole(), kept, from.total(), from.formula(), from.file(), from.decision(),
                from.snapshot(), from.dateSpan(), from.lookup(), from.numbering(), from.filter(), from.initial());
        return new Detail(retainedDetail, recalculate);
    }

    private void recomputeLines(Module module, Field detail) {
        var lines = DetailLines.lines(app, module, detail);
        var line = field(name("line_id"), UUID.class);
        for (var row : tx.select().from(lines).fetch()) {
            var values = Records.values(detail.columns(), row);
            var data = new LinkedHashMap<org.jooq.Field<?>, Object>();
            for (var column : detail.columns()) {
                if (column.formula() == null) continue;
                BigDecimal result = null;
                try {
                    result = column.formula().evaluate(values);
                } catch (IllegalArgumentException ignored) {
                    // 无法计算的行留空，编辑时会再次校验。
                }
                if (result == null) values.remove(column.id());
                else values.put(column.id(), result.toPlainString());
                data.put(field(name("f_" + column.id()), BigDecimal.class), result);
            }
            if (!data.isEmpty()) tx.update(lines).set(data).where(line.eq(row.get(line))).execute();
        }
        if (detail.total() == null) return;
        var table = Records.tableFor(app, module);
        var amount = field(name("f_" + detail.total()), BigDecimal.class);
        var total = field(name("f_" + detail.id()), BigDecimal.class);
        var id = field(name("id"), UUID.class);
        tx.update(table).set(total, coalesce(field(select(sum(amount)).from(lines)
                .where(field(name("parent_id"), UUID.class).eq(field(table.getQualifiedName().append("id"), UUID.class)))),
                inline(BigDecimal.ZERO))).where(id.isNotNull()).execute();
    }

    private void recomputeAll(Module module) {
        var id = field(name("id"), UUID.class);
        for (var record : tx.select(id).from(Records.tableFor(app, module)).fetch(id)) {
            try {
                Records.recompute(tx, app, module, record);
            } catch (IllegalArgumentException ignored) {
                // 个别记录无法计算（如除数为零）时保留原值，编辑时会再次校验。
            }
        }
    }

    private List<Record> affectedApprovals(Module old, List<String> removedStates, boolean books) {
        if (!books && removedStates.isEmpty()) return List.of();
        var rows = tx.fetch("""
                select p.id,p.record_id,p.initiator,p.returned_state,p.approved_state,t.state
                from nf_approval p join {0} t on t.id=p.record_id
                where p.app_id={1} and p.module_id={2} and p.outcome is null
                """, Records.tableFor(app, old), val(app), val(old.id()));
        return rows.stream().filter(r -> books || Stream.of("returned_state", "approved_state", "state")
                .anyMatch(column -> removedStates.contains(r.get(column, String.class)))).toList();
    }

    private void cancelApprovals(Module updated, List<Record> pending) {
        report(updated, "审批流程", "审批中的申请撤销，需要重新发起", pending.size());
        var table = Records.tableFor(app, updated);
        before.add(() -> {
            for (var row : pending) {
                var state = row.get("returned_state", String.class);
                tx.execute("update nf_approval set outcome='CANCELLED' where id=?", row.get("id", UUID.class));
                tx.update(table).set(field(name("state"), String.class),
                                updated.states().contains(state) ? state : updated.states().getFirst())
                        .where(field(name("id"), UUID.class).eq(row.get("record_id", UUID.class))).execute();
                Notifications.send(tx, app, updated.id(), row.get("record_id", UUID.class),
                        row.get("initiator", UUID.class), "应用配置已修改，审批已撤销，请重新发起");
            }
        });
    }

    private void resetBooks(Module old, Module updated, boolean ledger, boolean allocation) {
        var rows = appModule(old.id());
        var table = Records.tableFor(app, updated);
        var state = field(name("state"), String.class);
        var initial = updated.states().getFirst();
        int postings = tx.fetchCount(table(name("nf_posting")), rows);
        if (allocation) postings += tx.fetchCount(table(name("nf_allocation")), rows);
        report(updated, ledger ? "分账规则" : "分配规则", "原流水与余额占用清除", postings);
        if (updated.ledger() != null || updated.allocation() != null) {
            var moved = state.in(old.states().stream().filter(s -> !s.equals(initial)).toList());
            report(updated, "单据状态", "按新规则重新办理，单据状态改回“" + initial + "”",
                    tx.fetchCount(Records.tableFor(app, old), moved));
            before.add(() -> tx.update(table).set(state, initial).where(state.ne(initial)).execute());
        }
        before.add(() -> {
            tx.deleteFrom(table(name("nf_posting"))).where(rows).execute();
            if (allocation) tx.deleteFrom(table(name("nf_allocation"))).where(rows).execute();
        });
    }

    private void fillOpening(Module voucher) {
        var resource = module(next, voucher.field(voucher.ledger().resource()).target());
        var opening = voucher.ledger().opening();
        after.add(() -> {
            var column = field(name("f_" + opening), BigDecimal.class);
            tx.update(Records.tableFor(app, resource)).set(column, BigDecimal.ZERO).where(column.isNull()).execute();
        });
    }

    /** 领取记录按动作计算空闲时间；来源动作删除后停止自动回收。 */
    private void claimTimers() {
        for (var r : tx.fetch("""
                select module_id,source_module,source_field,source_action,count(*) from nf_claim
                where app_id=? and idle_days is not null group by 1,2,3,4
                """, app)) {
            var claimed = module(next, r.get(0, String.class));
            if (claimed == null || claimed.claim() == null) continue;
            var source = module(next, r.get(1, String.class));
            var key = r.get(2, String.class);
            var action = r.get(3, String.class);
            if (source != null && find(source.fields(), key) != null
                    && source.actions().stream().anyMatch(a -> a.name().equals(action))) continue;
            report(claimed, "自动回收", "计时动作“" + action + "”已删除，现有领取不再自动回收", r.get(4, int.class));
            var sourceModule = r.get(1, String.class);
            before.add(() -> tx.execute("""
                    update nf_claim set hold_days=null,idle_days=null,source_module=null,source_field=null,
                           source_action=null,last_activity=null
                    where app_id=? and source_module=? and source_field=? and source_action=?
                    """, app, sourceModule, key, action));
        }
    }

    private org.jooq.Condition appModule(String module) {
        return field(name("app_id"), UUID.class).eq(app).and(field(name("module_id"), String.class).eq(module));
    }

    /** 删除应用前按模块列出将被永久清除的记录数。 */
    static List<Impact> removal(DSLContext tx, UUID app, Definition release) {
        return release.modules().stream()
                .map(module -> new Impact(module.name(), "全部记录", "永久删除（含附件、审批和流水）",
                        tx.fetchCount(Records.tableFor(app, module))))
                .filter(impact -> impact.records() > 0).toList();
    }

    /** 删除模块的数据表及其全部运行记录。 */
    static void purgeModule(DSLContext tx, UUID app, Module module) {
        for (var f : module.fields()) {
            if (f.type() == Kind.DETAIL) tx.dropTableIfExists(DetailLines.lines(app, module, f)).execute();
        }
        Table<Record> table = Records.tableFor(app, module);
        tx.dropTableIfExists(table).execute();
        tx.execute("""
                delete from nf_task where process_id in (select id from nf_approval where app_id=? and module_id=?)
                """, app, module.id());
        tx.execute("""
                delete from nf_notice where id in (select id from nf_outbox where app_id=? and module_id=?)
                """, app, module.id());
        for (var log : List.of("nf_approval", "nf_posting", "nf_stocktake", "nf_allocation", "nf_attachment",
                "nf_claim", "nf_auto_release", "nf_outbox", "nf_proposal", "nf_conversion", "nf_serial",
                "nf_history")) {
            tx.execute("delete from " + log + " where app_id=? and module_id=?", app, module.id());
        }
        // 保留其他模块单据的过账流水时，只清除与本模块相关的部分。
        tx.execute("delete from nf_effect where app_id=? and (source_module=? or target_module=?)",
                app, module.id(), module.id());
    }

    private static boolean structural(Field f) {
        return f.type() == Kind.DETAIL || f.type() == Kind.FILE;
    }

    private static String storage(Field f) {
        return switch (f.type()) {
            case NUMBER, FORMULA, DURATION -> "numeric";
            case DATE -> "date";
            case DATETIME -> "datetime";
            case REFERENCE -> "reference";
            case DETAIL, FILE -> "structure";
            default -> "text";
        };
    }

    static String label(Kind kind) {
        return switch (kind) {
            case TEXT -> "单行文本";
            case MEMO -> "多行文本";
            case NUMBER -> "数字";
            case DATE -> "日期";
            case DATETIME -> "日期时间";
            case CHOICE -> "单选";
            case REFERENCE -> "关联记录";
            case DETAIL -> "明细";
            case FORMULA -> "计算";
            case DURATION -> "时间区间";
            case FILE -> "附件";
            case DECISION -> "判断表";
            case STATE -> "受控状态";
        };
    }

    private static boolean isCalculated(Field f) {
        return f.formula() != null || f.dateSpan() != null;
    }

    private static List<List<Object>> computed(Module module) {
        return module.fields().stream().filter(SchemaChange::isCalculated)
                .map(f -> java.util.Arrays.<Object>asList(f.id(), f.formula(), f.dateSpan())).toList();
    }

    private static List<Object> ledgerCore(Definition.Ledger ledger) {
        return ledger == null ? null : java.util.Arrays.asList(ledger.resource(), ledger.opening(), ledger.quantity(),
                ledger.accounts(), ledger.reservation());
    }

    private static List<Object> allocationCore(Definition.Allocation a) {
        return a == null ? null : java.util.Arrays.asList(a.demand(), a.supply(), a.quantity(), a.creditLimit(),
                a.fulfillment());
    }

    private static boolean sameExceptStocktake(Definition.Ledger before, Definition.Ledger after) {
        return before.withStocktake(after.stocktakeRole()).equals(after);
    }
}
