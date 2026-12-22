package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Kind;
import com.newform.studio.platform.Definition.Module;
import org.jooq.DSLContext;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class Conversion {
    record Target(String module, String field) {}
    record Issue(UUID record, String original) {}
    record Preview(UUID id, String label, Kind type, boolean required, int converted, int empty, List<Issue> issues) {}
    record Consent(UUID review, Map<UUID, String> replacements) {}
    private record Scan(Preview preview, int count, long revisions, Map<UUID, Object> expected) {}

    static Target target(Definition previous, Definition next) {
        Target target = null;
        for (var before : previous.modules()) {
            var after = next.modules().stream().filter(m -> m.id().equals(before.id())).findFirst().orElse(null);
            if (after == null) continue;
            for (var old : before.fields()) {
                var updated = after.fields().stream().filter(f -> f.id().equals(old.id())).findFirst().orElse(null);
                if (updated == null || old.type() != Kind.TEXT || updated.type() != Kind.NUMBER
                        && updated.type() != Kind.DATE && updated.type() != Kind.DATETIME) continue;
                require(target == null, "每次迁移仅支持一个单行文本字段转数字、日期或日期时间");
                target = new Target(before.id(), old.id());
            }
        }
        require(target != null, "请先将一个已发布的单行文本字段改为数字、日期或日期时间");
        return target;
    }

    private static Scan scan(DSLContext tx, UUID review, UUID app, Module module, Field field) {
        require(tx.fetchOne("select 1 from nf_approval where app_id=? and module_id=? and outcome is null limit 1",
                app, module.id()) == null, "模块存在在途审批，不能变更字段类型");
        var column = field(name("f_" + field.id()), String.class);
        var rows = tx.select(field(name("id"), UUID.class), field(name("revision"), Integer.class), column)
                .from(Records.tableFor(app, module)).orderBy(field(name("id"))).fetch();
        var issues = new ArrayList<Issue>();
        var expected = new LinkedHashMap<UUID, Object>();
        long revisions = 0;
        int empty = 0;
        for (var row : rows) {
            revisions += row.value2();
            try {
                var parsed = field.parse(row.value3());
                if (parsed == null) empty++;
                expected.put(row.value1(), parsed);
            } catch (IllegalArgumentException e) {
                issues.add(new Issue(row.value1(), row.value3()));
            }
        }
        var preview = new Preview(review, module.name() + " · " + field.label(), field.type(), field.required(),
                expected.size() - empty, empty, issues);
        return new Scan(preview, rows.size(), revisions, expected);
    }

    static Preview review(DSLContext tx, Platform.User admin, Platform.Save input, int active,
                          Definition previous, JsonMapper mapper) {
        var target = target(previous, input.definition());
        var module = input.definition().module(target.module);
        var scan = scan(tx, UUID.randomUUID(), input.id(), module, module.field(target.field));
        tx.execute("""
                insert into nf_conversion(id,app_id,reviewer,draft_revision,release,candidate,module_id,field_id,row_count,revision_sum)
                values(?,?,?,?,?,?::jsonb,?,?,?,?)
                """, scan.preview.id, input.id(), admin.id(), input.revision(), active, mapper.writeValueAsString(input.definition()),
                target.module, target.field, scan.count, scan.revisions);
        return scan.preview;
    }

    static void apply(DSLContext tx, Platform.User user, Platform.Save input, int active,
                      Definition previous, JsonMapper mapper) {
        var consent = input.conversion();
        var target = target(previous, input.definition());
        var module = input.definition().module(target.module);
        var field = module.field(target.field);
        var review = tx.fetchOne("""
                select row_count,revision_sum from nf_conversion where id=? and app_id=? and reviewer=? and draft_revision=?
                  and release=? and candidate=?::jsonb and applied_at is null for update
                """, consent.review, input.id(), user.id(), input.revision(), active, mapper.writeValueAsString(input.definition()));
        require(review != null, "迁移预览与当前版本或定义不匹配，请重新预览");
        var scan = scan(tx, consent.review, input.id(), module, field);
        require(scan.count == review.get(0, int.class) && scan.revisions == review.get(1, long.class),
                "预览后业务记录发生变化，请重新预览");
        var replacements = consent.replacements;
        require(replacements != null && replacements.size() == scan.preview.issues.size(), "必须逐条确认异常值");
        var table = Records.tableFor(input.id(), module);
        var id = field(name("id"), UUID.class);
        var column = field(name("f_" + field.id()), String.class);
        for (var issue : scan.preview.issues) {
            String value = replacements.get(issue.record);
            require(value != null, "缺少异常值的处理结论");
            var parsed = field.parse(value);
            scan.expected.put(issue.record, parsed);
            tx.update(table).set(column, parsed == null ? null : parsed.toString()).where(id.eq(issue.record)).execute();
        }
        String sqlType = switch (field.type()) {
            case NUMBER -> "numeric(22,6)";
            case DATE -> "date";
            case DATETIME -> "timestamp without time zone";
            default -> throw new IllegalStateException("不支持的迁移类型");
        };
        tx.query("alter table {0} alter column {1} type " + sqlType + " using {1}::" + sqlType, table, column).execute();
        var converted = tx.select(id, field(column.getQualifiedName(), Records.type(field))).from(table).fetch();
        require(converted.size() == scan.count, "迁移前后记录数量不一致");
        for (var row : converted) {
            var expected = scan.expected.get(row.value1());
            require(expected == null ? row.value2() == null
                            : expected instanceof BigDecimal number
                            ? number.compareTo((BigDecimal) row.value2()) == 0
                            : expected.equals(row.value2()),
                    "迁移后值对账不一致");
        }
        tx.execute("update nf_conversion set applied_at=current_timestamp, report=?::jsonb where id=?",
                mapper.writeValueAsString(Map.of("preview", scan.preview, "replacements", replacements)), consent.review);
    }
}
