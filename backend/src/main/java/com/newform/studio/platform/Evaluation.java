package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.jooq.Record;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;

/** 表达式运行时上下文：把数据库记录接到表达式引擎。关联取值按系统身份读取。 */
final class Evaluation {
    private static final org.jooq.Field<UUID> ID = field(name("id"), UUID.class);

    private final DSLContext tx;
    private final UUID app;
    private final Definition definition;
    private final User user;
    private final Map<String, Expr.Values> cache = new HashMap<>();
    private LocalDateTime now;

    Evaluation(DSLContext tx, UUID app, Definition definition, User user) {
        this.tx = tx;
        this.app = app;
        this.definition = definition;
        this.user = user;
    }

    /** 演练环境用虚拟时钟替换 app_now()。 */
    LocalDateTime now() {
        if (now == null) {
            now = tx.fetchSingle("select app_now()::timestamp").get(0, LocalDateTime.class)
                    .truncatedTo(ChronoUnit.SECONDS);
        }
        return now;
    }

    /** self 为当前取值对象，同时可用 doc.* 引用。 */
    Expr.Context context(Expr.Values self) {
        return new Expr.Context(definition, self, Map.of("doc", self), user, now(), this::load);
    }

    Expr.Values values(Module module, UUID id, String state, Map<String, String> raw,
                       Map<String, List<Map<String, String>>> details) {
        return new Expr.Values(Expr.Shape.of(module), id, state, raw, detail -> details.containsKey(detail.id())
                || id == null ? details.getOrDefault(detail.id(), List.of())
                : DetailLines.load(tx, app, module, detail, List.of(id)).getOrDefault(id, List.of()));
    }

    Expr.Values stored(Module module, Record row) {
        return values(module, row.get(ID), row.get("state", String.class), Records.values(module.fields(), row), Map.of());
    }

    Expr.Values load(String key, UUID id) {
        var cacheKey = key + "/" + id;
        if (!cache.containsKey(cacheKey)) {
            var module = definition.module(key);
            var row = tx.select().from(Records.tableFor(app, module)).where(ID.eq(id)).fetchOne();
            cache.put(cacheKey, row == null ? null : stored(module, row));
        }
        return cache.get(cacheKey);
    }

    /** 写库后丢弃已缓存的记录。 */
    void forget() {
        cache.clear();
    }

    /** 可选条件：以候选记录为当前对象。 */
    boolean selectable(String filter, Expr.Values candidate, Map<String, Expr.Values> roots) {
        return candidate != null && Expr.parse(filter)
                .test(new Expr.Context(definition, candidate, roots, user, now(), this::load));
    }

    /** 按已填字段计算默认值。 */
    String initial(Module module, Definition.Field field, Map<String, String> values) {
        var self = values(module, null, module.states().getFirst(), values, Map.of());
        return Expr.format(Expr.parse(field.initial()).eval(context(self)));
    }

    /** 保存和效果写入后校验模块规则。 */
    void check(Module module, UUID id) {
        if (module.checks().isEmpty()) return;
        var row = tx.select().from(Records.tableFor(app, module)).where(ID.eq(id)).fetchSingle();
        var context = context(stored(module, row));
        for (var check : module.checks()) {
            if (!Expr.parse(check.expr()).test(context)) throw new IllegalArgumentException(check.message());
        }
    }
}
