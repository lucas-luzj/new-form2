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

    private static Table<Record> lines(UUID app, Module module, Field detail) {
        String key = app + ":" + module.id() + ":" + detail.id();
        return table(name("lines_" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "")));
    }

    static void create(DSLContext tx, UUID app, Module module, Field detail, Table<Record> parent) {
        var create = tx.createTable(lines(app, module, detail)).column(PARENT).column(POSITION);
        for (Field column : detail.columns()) {
            create.column(name("f_" + column.id()), Records.type(column).nullable(!column.required()));
        }
        create.primaryKey(PARENT, POSITION).constraint(foreignKey(PARENT).references(parent, field(name("id"), UUID.class))).execute();
    }

    static BigDecimal replace(DSLContext tx, UUID app, Module module, Field detail, UUID parent,
                              List<Map<String, String>> rows) {
        require(rows != null && rows.size() <= 100 && (!detail.required() || !rows.isEmpty()),
                detail.label() + "：请检查必填要求，明细不能超过 100 行");
        var table = lines(app, module, detail);
        tx.deleteFrom(table).where(PARENT.eq(parent)).execute();
        var total = BigDecimal.ZERO;
        int position = 0;
        for (var row : rows) {
            require(row != null && row.keySet().stream().allMatch(k -> detail.columns().stream().anyMatch(c -> c.id().equals(k))),
                    "明细包含未定义的列");
            var data = new LinkedHashMap<org.jooq.Field<?>, Object>();
            data.put(PARENT, parent);
            data.put(POSITION, ++position);
            boolean filled = false;
            for (Field column : detail.columns()) {
                var value = column.parse(row.get(column.id()));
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
            result.computeIfAbsent(row.get(PARENT), unused -> new ArrayList<>()).add(values);
        }
        return result;
    }
}
