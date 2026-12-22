package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Module;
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
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class DetailLines {
    private static final org.jooq.Field<UUID> PARENT = field(name("parent_id"), UUID.class);
    private static final org.jooq.Field<Integer> POSITION = field(name("position"), Integer.class);
    private static final org.jooq.Field<UUID> LINE_ID = field(name("line_id"), UUID.class);
    static final String ID = "$line";

    private static Table<Record> lines(UUID app, Module module, Field detail) {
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

    static BigDecimal replace(DSLContext tx, UUID app, Module module, Field detail, UUID parent,
                              List<Map<String, String>> rows) {
        require(rows != null && rows.size() <= 100 && (!detail.required() || !rows.isEmpty()),
                detail.label() + "：请检查必填要求，明细不能超过 100 行");
        var table = lines(app, module, detail);
        var existing = tx.select(LINE_ID).from(table).where(PARENT.eq(parent)).fetchSet(LINE_ID);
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
                require(existing.contains(line), "明细行不存在于当前记录");
                require(submitted.add(line), "明细行不能重复");
            }
            if (line == null) line = UUID.randomUUID();
            data.put(LINE_ID, line);
            boolean filled = false;
            for (Field column : detail.columns()) {
                Object value;
                try {
                    value = column.parse(row.get(column.id()));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(detail.label() + "第 " + position + " 行：" + e.getMessage(), e);
                }
                if (value != null) {
                    filled = true;
                    if (column.id().equals(detail.total())) total = total.add((BigDecimal) value);
                }
                data.put(field(name("f_" + column.id()), Records.type(column)), value);
            }
            require(filled, detail.label() + "：第 " + position + " 行不能为空");
            tx.insertInto(table).set(data).execute();
        }
        return total;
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
