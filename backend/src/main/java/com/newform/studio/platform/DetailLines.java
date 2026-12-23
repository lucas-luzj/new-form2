package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Table;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class DetailLines {
    private static final org.jooq.Field<UUID> PARENT = field(name("parent_id"), UUID.class);
    private static final org.jooq.Field<Integer> POSITION = field(name("position"), Integer.class);
    private static final org.jooq.Field<UUID> LINE_ID = field(name("line_id"), UUID.class);
    static final String ID = "$line";

    static Table<Record> lines(UUID app, Module module, Field detail) {
        String key = app + ":" + module.id() + ":" + detail.id();
        return table(name("lines_" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "")));
    }

    static void create(DSLContext tx, UUID app, Module module, Field detail, Table<Record> parent) {
        var create = tx.createTable(lines(app, module, detail)).column(PARENT).column(POSITION)
                .column(LINE_ID, org.jooq.impl.SQLDataType.UUID.nullable(false));
        for (Field column : detail.columns()) {
            create.column(name("f_" + column.id()), Records.type(column).nullable(!column.required()));
        }
        create.primaryKey(PARENT, POSITION).constraint(foreignKey(PARENT).references(parent, field(name("id"), UUID.class))).execute();
        tx.execute("create unique index " + lineIndex(app, module, detail) + " on " + lines(app, module, detail)
                + "(line_id)");
    }

    static void ensure(DSLContext tx, UUID app, Module module, Field detail) {
        var table = lines(app, module, detail);
        if (tx.fetchExists(selectOne().from("information_schema.columns").where(
                "table_schema=current_schema() and table_name=? and column_name='line_id'", table.getName()))) return;
        tx.alterTable(table).addColumn(LINE_ID, org.jooq.impl.SQLDataType.UUID).execute();
        for (var row : tx.select(PARENT, POSITION).from(table).where(LINE_ID.isNull()).fetch()) {
            tx.update(table).set(LINE_ID, UUID.randomUUID()).where(PARENT.eq(row.value1()).and(POSITION.eq(row.value2())))
                    .execute();
        }
        tx.alterTable(table).alterColumn(LINE_ID).setNotNull().execute();
        tx.execute("create unique index if not exists " + lineIndex(app, module, detail) + " on " + table + "(line_id)");
    }

    static void append(DSLContext tx, UUID app, Module module, Field detail, List<Field> columns) {
        for (Field column : columns) {
            tx.alterTable(lines(app, module, detail)).addColumn(name("f_" + column.id()), Records.type(column).nullable(true))
                    .execute();
        }
    }

    static BigDecimal replace(DSLContext tx, UUID app, Definition definition, Module module, Field detail,
                              UUID parent, List<Map<String, String>> rows, User user, Set<String> headerChanges) {
        return replace(tx, app, definition, module, detail, parent, rows, user, false, headerChanges);
    }

    /** system：由效果生成的明细，关联记录只要求存在，不按当前用户可见范围限制。 */
    static BigDecimal replace(DSLContext tx, UUID app, Definition definition, Module module, Field detail,
                              UUID parent, List<Map<String, String>> rows, User user, boolean system) {
        return replace(tx, app, definition, module, detail, parent, rows, user, system, Set.of());
    }

    private static BigDecimal replace(DSLContext tx, UUID app, Definition definition, Module module, Field detail,
                                      UUID parent, List<Map<String, String>> rows, User user, boolean system,
                                      Set<String> headerChanges) {
        require(rows != null && rows.size() <= 100 && (!detail.required() || !rows.isEmpty()),
                detail.label() + "：请检查必填要求，明细不能超过 100 行");
        var table = lines(app, module, detail);
        var existing = new HashMap<UUID, Map<String, String>>();
        for (Record row : tx.select().from(table).where(PARENT.eq(parent)).fetch()) {
            existing.put(row.get(LINE_ID), Records.values(detail.columns(), row));
        }
        var references = new References(tx, app, definition, detail, user, system);
        var filters = new Filters(tx, app, definition, module, detail, parent, user);
        var submitted = new java.util.HashSet<UUID>();
        tx.deleteFrom(table).where(PARENT.eq(parent)).execute();
        var total = BigDecimal.ZERO;
        int position = 0;
        for (var row : rows) {
            require(row != null && row.keySet().stream().allMatch(k -> ID.equals(k)
                            || detail.columns().stream().anyMatch(c -> c.id().equals(k))),
                    "明细包含未定义的列");
            var data = new LinkedHashMap<org.jooq.Field<?>, Object>();
            data.put(PARENT, parent);
            data.put(POSITION, ++position);
            UUID line = null;
            if (row.containsKey(ID)) {
                try {
                    line = UUID.fromString(row.get(ID));
                } catch (Exception e) {
                    throw new IllegalArgumentException("明细行标识无效");
                }
                require(existing.containsKey(line), "明细行不存在于当前记录");
                require(submitted.add(line), "明细行不能重复");
            }
            var previous = line == null ? Map.<String, String>of() : existing.get(line);
            if (line == null) line = UUID.randomUUID();
            data.put(LINE_ID, line);
            var values = new HashMap<String, String>();
            var parsed = new HashMap<String, Object>();
            boolean filled = false;
            try {
                // 关联列先解析，带入列依赖它；计算列最后按定义顺序计算。
                for (Field column : detail.columns()) {
                    if (column.type() != Definition.Kind.REFERENCE) continue;
                    Object value = references.resolve(column, row.get(column.id()), previous.get(column.id()));
                    parsed.put(column.id(), value);
                    if (value != null) {
                        values.put(column.id(), value.toString());
                        filled = true;
                    }
                }
                for (Field column : detail.columns()) {
                    if (column.type() == Definition.Kind.REFERENCE || column.type() == Definition.Kind.FORMULA) continue;
                    var input = column.lookup() == null ? row.get(column.id())
                            : references.carry(column, row, previous, values);
                    Object value = column.parse(input);
                    parsed.put(column.id(), value);
                    if (value != null) {
                        values.put(column.id(), value instanceof BigDecimal n ? n.toPlainString() : value.toString());
                        filled = true;
                    }
                }
                for (Field column : detail.columns()) {
                    if (column.type() != Definition.Kind.FORMULA) continue;
                    var value = column.formula().evaluate(values);
                    parsed.put(column.id(), value);
                    if (value != null) values.put(column.id(), value.toPlainString());
                }
                for (Field column : detail.columns()) {
                    var value = values.get(column.id());
                    if (column.filter() == null || value == null
                            || unchanged(column, values, previous, headerChanges)) {
                        continue;
                    }
                    filters.require(column, value, values);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(detail.label() + "第 " + position + " 行：" + e.getMessage(), e);
            }
            require(filled, detail.label() + "：第 " + position + " 行不能为空");
            for (Field column : detail.columns()) {
                Object value = parsed.get(column.id());
                if (value != null && column.id().equals(detail.total())) total = total.add((BigDecimal) value);
                data.put(field(name("f_" + column.id()), Records.type(column)), value);
            }
            tx.insertInto(table).set(data).execute();
        }
        require(total.precision() - total.scale() <= 18, "合计超出 18 位整数范围");
        return total;
    }

    /** 引用值及条件依赖的表头、当前行字段都未改动时不复验，避免历史单据因候选记录变化而无法编辑。 */
    private static boolean unchanged(Field column, Map<String, String> values, Map<String, String> previous,
                                     Set<String> headerChanges) {
        if (!Objects.equals(values.get(column.id()), previous.get(column.id()))) return false;
        var filter = Expr.parse(column.filter());
        return filter.references("doc").stream().noneMatch(headerChanges::contains)
                && filter.references("line").stream()
                .allMatch(key -> Objects.equals(values.get(key), previous.get(key)));
    }

    /** 关联列可选条件：以候选记录为当前对象，doc.* 取本单表头，line.* 取当前行。 */
    private static final class Filters {
        private final DSLContext tx;
        private final UUID app;
        private final Definition definition;
        private final Module module;
        private final Field detail;
        private final UUID parent;
        private final Evaluation eval;
        private final User user;
        private Expr.Values header;

        Filters(DSLContext tx, UUID app, Definition definition, Module module, Field detail, UUID parent, User user) {
            this.tx = tx;
            this.app = app;
            this.definition = definition;
            this.module = module;
            this.detail = detail;
            this.parent = parent;
            this.user = user;
            this.eval = new Evaluation(tx, app, definition, user);
        }

        void require(Field column, String value, Map<String, String> line) {
            if (header == null) {
                var row = tx.select().from(Records.tableFor(app, module))
                        .where(field(name("id"), UUID.class).eq(parent)).fetchSingle();
                header = eval.stored(module, row);
            }
            var candidate = eval.load(column.target(), UUID.fromString(value));
            Definition.require(eval.selectable(column.filter(), candidate,
                    Map.of("doc", header, "line", Expr.Values.line(detail, line))), column.label() + "不符合可选条件");
        }
    }

    /** 解析明细行的关联列，并缓存当前用户可见的关联记录供带入。 */
    private static final class References {
        private final DSLContext tx;
        private final UUID app;
        private final Definition definition;
        private final Field detail;
        private final User user;
        private final boolean system;
        private final Map<String, Map<String, String>> cache = new HashMap<>();

        References(DSLContext tx, UUID app, Definition definition, Field detail, User user, boolean system) {
            this.tx = tx;
            this.app = app;
            this.definition = definition;
            this.detail = detail;
            this.user = user;
            this.system = system;
        }

        private Map<String, String> visible(Field column, String id) {
            var key = column.target() + "/" + id;
            if (!cache.containsKey(key)) {
                var target = definition.module(column.target());
                var match = field(name("id"), UUID.class).eq(UUID.fromString(id));
                var projected = system ? target : target.project(user, definition);
                var found = !system && !projected.readable(user) ? null : tx.select().from(Records.tableFor(app, target))
                        .where(system ? match : Records.scope(user, projected).and(match))
                        .fetchOne();
                cache.put(key, found == null ? null : Records.values(target.fields(), found));
            }
            return cache.get(key);
        }

        Object resolve(Field column, String input, String previous) {
            // 用户看不到的既有关联在提交时为空，须原样保留。
            if ((input == null || input.isBlank()) && previous != null && visible(column, previous) == null) {
                return UUID.fromString(previous);
            }
            Object value = column.parse(input);
            if (value != null && !value.toString().equals(previous)) {
                require(visible(column, value.toString()) != null, column.label() + "不存在或不可见");
            }
            return value;
        }

        String carry(Field column, Map<String, String> row, Map<String, String> previous,
                     Map<String, String> values) {
            var carry = column.lookup();
            var ref = values.get(carry.column());
            var input = row.get(column.id());
            if (carry.editable() && input != null && !input.isBlank()) return input;
            if (ref == null) return null;
            boolean same = ref.equals(previous.get(carry.column()));
            if (same && carry.editable() && row.containsKey(column.id())) return null;
            var kept = same ? previous.get(column.id()) : null;
            if (kept != null) return kept;
            var source = visible(detail.column(carry.column()), ref);
            return source == null ? null : source.get(carry.field());
        }
    }

    static Map<UUID, List<Map<String, String>>> load(DSLContext tx, UUID app, Module module, Field detail, List<UUID> ids) {
        Map<UUID, List<Map<String, String>>> result = new HashMap<>();
        var data = tx.select().from(lines(app, module, detail)).where(PARENT.in(ids)).orderBy(PARENT, POSITION).fetch();
        for (Record row : data) {
            var values = Records.values(detail.columns(), row);
            values.put(ID, row.get(LINE_ID).toString());
            result.computeIfAbsent(row.get(PARENT), unused -> new ArrayList<>()).add(values);
        }
        return result;
    }

    record Line(UUID id, int position, BigDecimal amount) {}

    static List<Line> amounts(DSLContext tx, UUID app, Module module, Field detail, UUID parent) {
        require(detail.total() != null, detail.label() + "：过账明细须配置数字合计");
        var amount = field(name("f_" + detail.total()), BigDecimal.class);
        return tx.select(LINE_ID, POSITION, amount).from(lines(app, module, detail)).where(PARENT.eq(parent))
                .orderBy(POSITION).fetch(row -> new Line(row.value1(), row.value2(), row.value3()));
    }

    private static String lineIndex(UUID app, Module module, Field detail) {
        return "ux_" + UUID.nameUUIDFromBytes((app + ":" + module.id() + ":" + detail.id() + ":line")
                .getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }
}
