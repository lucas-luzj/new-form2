package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Kind;
import com.newform.studio.platform.Definition.Module;
import org.jooq.DSLContext;
import org.jooq.GroupField;
import org.jooq.Record4;
import org.jooq.Select;
import org.jooq.impl.DSL;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import static com.newform.studio.platform.Definition.*;
import static org.jooq.impl.DSL.*;
import static org.springframework.http.HttpStatus.NOT_FOUND;

public record Report(String id, String name, String dimension, boolean monthly, List<Metric> metrics, String ratio) {
    public enum Measure { COUNT, SUM, AVG, MIN, MAX, DISTINCT }
    public record Metric(String name, String module, Measure measure, String value, String group, String date,
                         String state, String unit) {
        void validate(Definition app, Report report) {
            var source = app.module(module);
            checkLabel(unit);
            require(measure != null && (measure == Measure.COUNT) == (value == null), name + "：请选择统计口径和对应字段");
            if (value != null) {
                var f = source.field(value);
                boolean numeric = f.type() == Kind.NUMBER || f.type() == Kind.FORMULA
                        || f.type() == Kind.DURATION || f.total() != null;
                require(numeric || measure == Measure.DISTINCT && f.type() != Kind.REFERENCE && f.type() != Kind.DETAIL
                        && f.type() != Kind.FILE, name + "：请选择可统计的字段");
            }
            require((group != null) == (report.dimension != null) && report.monthly == (date != null),
                    name + "：各指标必须映射相同的维度");
            if (group != null) {
                var type = source.field(group).type();
                require(type == Kind.TEXT || type == Kind.CHOICE || type == Kind.STATE || type == Kind.DECISION,
                        name + "：分组仅支持单行文本、单选、受控状态和判断表结果");
            }
            if (date != null) require(source.field(date).type() == Kind.DATE, name + "：请选择业务日期");
            require(state == null || source.states().contains(state), name + "：筛选状态不存在");
            var inputs = Stream.of(value, group, date).filter(java.util.Objects::nonNull).map(source::field).toList();
            var captures = inputs.stream().map(Field::snapshot).filter(java.util.Objects::nonNull).toList();
            if (!captures.isEmpty()) {
                require(captures.size() == inputs.size() && captures.stream().map(Snapshot::action).distinct().count() == 1
                                && state == null,
                        name + "：历史指标只能使用同一动作的快照字段，不能按当前状态筛选");
            }
        }

        boolean visible(List<Module> modules) {
            return modules.stream().anyMatch(m -> m.id().equals(module) && Stream.of(value, group, date)
                    .allMatch(key -> key == null || m.fields().stream().anyMatch(f -> f.id().equals(key))));
        }
    }

    void validate(Definition app) {
        if (dimension != null) checkLabel(dimension);
        unique(metrics, Metric::name, 1, 12, name + "指标");
        for (var metric : metrics) metric.validate(app, this);
        if (ratio != null) {
            checkLabel(ratio);
            require(metrics.size() >= 2 && metrics.getFirst().unit.equals(metrics.get(1).unit)
                    && metrics.stream().noneMatch(m -> m.name.equals(ratio)), "百分比须使用同单位的前两项指标且名称不能重复");
        }
    }

    Report project(List<Module> modules) {
        if (metrics.stream().noneMatch(m -> m.visible(modules))) return null;
        var masked = new Metric("无权查看", null, null, null, null, null, null, null);
        return new Report(id, name, dimension, monthly, metrics.stream().map(m -> m.visible(modules) ? m : masked).toList(), ratio);
    }

    record Group(String month, String key) {}
    record Row(Group group, List<String> cells) {}

    static List<Row> run(DSLContext tx, Definition projected, Platform.User user, UUID app, String id,
                         OffsetDateTime asOf) {
        var report = projected.reports().stream().filter(r -> r.id.equals(id)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "报表不存在或不可见"));
        // One statement gives every independently grouped source the same database snapshot.
        Select<Record4<Integer, String, String, BigDecimal>> union = null;
        for (int i = 0; i < report.metrics.size(); i++) {
            var m = report.metrics.get(i);
            if (m.module == null) continue;
            var source = projected.module(m.module);
            var where = Records.scope(user, source);
            if (asOf != null) {
                var captures = Stream.of(m.value, m.group, m.date).filter(java.util.Objects::nonNull)
                        .map(source::field).map(Field::snapshot).filter(java.util.Objects::nonNull).toList();
                require(!captures.isEmpty(), report.name + "：时点统计仅支持动作快照指标");
                var action = captures.getFirst().action();
                where = where.and(exists(selectOne().from(table(DSL.name("nf_history")).as("snapshot_history"))
                        .where(field(DSL.name("snapshot_history", "app_id"), UUID.class).eq(app))
                        .and(field(DSL.name("snapshot_history", "module_id"), String.class).eq(source.id()))
                        .and(field(DSL.name("snapshot_history", "record_id"), UUID.class)
                                .eq(field(DSL.name("id"), UUID.class)))
                        .and(field(DSL.name("snapshot_history", "operation"), String.class).eq(action))
                        .and(field(DSL.name("snapshot_history", "occurred_at"), OffsetDateTime.class).le(asOf))));
            }
            if (m.state != null) where = where.and(field(DSL.name("state"), String.class).eq(m.state));
            for (var key : new String[]{m.value, m.group, m.date}) {
                if (key != null && source.field(key).snapshot() != null) {
                    where = where.and(field(DSL.name("f_" + key)).isNotNull());
                }
            }
            var group = m.group == null ? inline((String) null) : field(DSL.name("f_" + m.group), String.class);
            var month = m.date == null ? inline((String) null) : field("to_char({0}, 'YYYY-MM')", String.class,
                    field(DSL.name("f_" + m.date), LocalDate.class));
            var keys = new ArrayList<GroupField>();
            if (m.group != null) keys.add(group);
            if (m.date != null) keys.add(month);
            var number = field(DSL.name("f_" + m.value), BigDecimal.class);
            org.jooq.Field<BigDecimal> amount = switch (m.measure) {
                case COUNT -> count().cast(BigDecimal.class);
                case DISTINCT -> countDistinct(field(DSL.name("f_" + m.value))).cast(BigDecimal.class);
                case SUM -> sum(number);
                case AVG -> round(avg(number), 6);
                case MIN -> min(number);
                case MAX -> max(number);
            };
            var query = tx.select(inline(i), month, group, amount).from(Records.tableFor(app, source)).where(where);
            var grouped = keys.isEmpty() ? query : query.groupBy(keys);
            union = union == null ? grouped : union.unionAll(grouped);
        }
        var order = Comparator.nullsLast(Comparator.<String>naturalOrder());
        var groups = new TreeMap<Group, BigDecimal[]>(Comparator.comparing(Group::month, order).thenComparing(Group::key, order));
        var combined = union.asTable("metrics", "idx", "month", "key", "amount");
        for (var row : tx.selectFrom(combined).limit(1000 * report.metrics.size() + 1).fetch()) {
            var key = new Group(row.value2(), row.value3());
            groups.computeIfAbsent(key, k -> new BigDecimal[report.metrics.size()])[row.value1()] = row.value4();
            require(groups.size() <= 1000, "报表超过 1000 组，请调整分组维度或筛选状态");
        }
        var result = new ArrayList<Row>();
        groups.forEach((group, amounts) -> {
            var cells = new ArrayList<String>();
            for (int i = 0; i < amounts.length; i++) {
                cells.add(report.metrics.get(i).module == null ? "无权查看" : amounts[i] == null ? "无数据"
                        : amounts[i].stripTrailingZeros().toPlainString());
            }
            if (report.ratio != null) {
                if (report.metrics.getFirst().module == null || report.metrics.get(1).module == null) cells.add("无权查看");
                else if (amounts[0] == null || amounts[1] == null) cells.add("无数据");
                else if (amounts[1].signum() == 0) cells.add("无法计算");
                else cells.add(amounts[0].movePointRight(2).divide(amounts[1], 2, RoundingMode.HALF_UP).toPlainString() + "%");
            }
            result.add(new Row(group, cells));
        });
        return result;
    }
}
