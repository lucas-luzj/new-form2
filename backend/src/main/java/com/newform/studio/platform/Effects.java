package com.newform.studio.platform;

import com.newform.studio.extension.EffectExtension;
import com.newform.studio.platform.Definition.Action;
import com.newform.studio.platform.Definition.Assignment;
import com.newform.studio.platform.Definition.Effect;
import com.newform.studio.platform.Definition.EffectType;
import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Kind;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Definition.Op;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.jooq.Record;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;

/**
 * 执行动作效果并记录可撤销的流水。写入按记录固定顺序加锁，先在内存中按效果顺序计算，最后统一写回，
 * 同一动作内的读取总能看到前面的写入。
 */
final class Effects {
    private static final org.jooq.Field<UUID> ID = field(name("id"), UUID.class);
    private static final org.jooq.Field<Integer> REV = field(name("revision"), Integer.class);
    private static final org.jooq.Field<String> STATE = field(name("state"), String.class);
    private static final String OUTSTANDING = """
            select * from nf_effect m where app_id=? and source_module=? and source_id=? and reverses is null
              and not exists(select 1 from nf_effect r where r.reverses=m.id)
            """;
    /** 累加、生成单据和可撤销扩展属于过账：撤销前不能修改本单或重复办理。 */
    private static final String POSTING = " and (kind in ('ADD', 'CREATE') or kind='CUSTOM' and checked)";

    static boolean posted(DSLContext tx, UUID app, String module, UUID id) {
        return !tx.fetch(OUTSTANDING + POSTING + " limit 1", app, module, id).isEmpty();
    }

    /** 本单的效果是否仍作用于其他记录；有则不能删除本单。 */
    static boolean affecting(DSLContext tx, UUID app, String module, UUID id) {
        return !tx.fetch(OUTSTANDING + " and not (target_module=source_module and target_id=source_id and kind='SET') limit 1",
                app, module, id).isEmpty();
    }

    /** 其他单据尚未撤销的字段修改是否作用于本记录；删除后对方将无法撤销。 */
    static boolean modified(DSLContext tx, UUID app, String module, UUID id) {
        return !tx.fetch("""
                select 1 from nf_effect m where app_id=? and target_module=? and target_id=? and kind='SET' and reverses is null
                  and not (source_module=target_module and source_id=target_id)
                  and not exists(select 1 from nf_effect r where r.reverses=m.id) limit 1
                """, app, module, id).isEmpty();
    }

    /** 记录是否收到过累加流水（含已撤销的）。 */
    static boolean received(DSLContext tx, UUID app, String module, UUID id) {
        return !tx.fetch("select 1 from nf_effect where app_id=? and target_module=? and target_id=? and kind='ADD' limit 1",
                app, module, id).isEmpty();
    }

    static void apply(DSLContext tx, JsonMapper mapper, UUID app, Definition definition, Module module, Action action,
                      UUID id, int revision, int release, User user, String label) {
        if (action.effects().isEmpty()) return;
        var run = new Effects(tx, mapper, app, definition, module, action.name(), id, revision, release, user, label);
        var effects = action.effects();
        if (effects.size() == 1 && effects.getFirst().type() == EffectType.REVERSE) {
            run.reverse();
        } else {
            boolean advances = action.approval() != null || !action.to().equals(action.from())
                    || !action.transitions().isEmpty();
            run.execute(effects, advances);
        }
    }

    static List<Records.Event> history(DSLContext tx, UUID app, Definition definition, User user, String key, UUID id) {
        var module = definition.module(key).project(user, definition);
        var readable = new HashMap<String, Boolean>();
        return tx.fetch("""
                select u.login, m.kind, m.field_id, m.delta, m.value, m.source_module, m.source_id, m.source_revision,
                       m.source_label, m.action, m.target_module, m.target_id, m.target_revision, m.release,
                       m.occurred_at::text, m.reverses
                from nf_effect m join nf_user u on m.actor=u.id
                where m.app_id=? and (m.target_module=? and m.target_id=?
                    or m.kind='CREATE' and m.source_module=? and m.source_id=?)
                order by m.id
                """, app, key, id, key, id).map(r -> {
            var kind = r.get("kind", String.class);
            boolean reversal = r.get("reverses") != null;
            boolean target = key.equals(r.get("target_module", String.class)) && id.equals(r.get("target_id", UUID.class));
            var fieldId = r.get("field_id", String.class);
            String operation;
            if (!target) {
                var created = r.get("target_module", String.class);
                var visible = definition.module(created).project(user, definition).readable(user);
                var caption = visible ? r.get("value", String.class) : null;
                operation = (reversal ? "撤销生成 " : "生成 ") + (caption == null ? "关联单据" : caption);
            } else {
                var source = r.get("source_module", String.class);
                var sourceId = r.get("source_id", UUID.class);
                boolean visible = readable.computeIfAbsent(source + "/" + sourceId,
                        unused -> visible(tx, app, definition, user, source, sourceId));
                var origin = "（" + (visible ? r.get("source_label", String.class) : "关联单据")
                        + " · " + r.get("action", String.class) + "）";
                Field changed = null;
                if ((kind.equals("ADD") || kind.equals("SET")) && !fieldId.equals("$state")) {
                    changed = module.fields().stream().filter(f -> f.id().equals(fieldId)).findFirst().orElse(null);
                    if (changed == null) return null;
                }
                operation = switch (kind) {
                    case "ADD" -> {
                        var delta = r.get("delta", BigDecimal.class);
                        yield (reversal ? "撤销过账 " : "过账 ") + changed.label() + " " + (delta.signum() > 0 ? "+" : "")
                                + delta.stripTrailingZeros().toPlainString() + origin;
                    }
                    case "SET" -> {
                        var value = r.get("value", String.class);
                        var shown = value == null ? "空" : changed != null && changed.type() == Kind.REFERENCE
                                ? "关联记录" : value;
                        yield (reversal ? "撤销：" : "") + (changed == null ? "状态" : changed.label())
                                + " 改为 " + shown + origin;
                    }
                    case "CREATE" -> (reversal ? "撤销生成" : "由单据生成") + origin;
                    default -> (reversal ? "撤销扩展效果" : "扩展效果") + origin;
                };
            }
            var rev = target ? r.get("target_revision", Integer.class) : r.get("source_revision", Integer.class);
            return new Records.Event(r.get("login", String.class), operation, rev, r.get("release", Integer.class),
                    r.get("occurred_at", String.class), null, null, null, null);
        }).stream().filter(Objects::nonNull).toList();
    }

    private static boolean visible(DSLContext tx, UUID app, Definition definition, User user, String key, UUID id) {
        var source = definition.modules().stream().filter(m -> m.id().equals(key)).findFirst().orElse(null);
        if (source == null) return false;
        var projected = source.project(user, definition);
        return projected.readable(user) && tx.fetchExists(Records.tableFor(app, source),
                Records.scope(user, projected).and(ID.eq(id)));
    }

    /** 内存中的一条待写记录。 */
    private static final class Working {
        final Module module;
        final UUID id;
        final boolean self;
        int revision;
        Map<String, String> before;
        Map<String, String> values;
        String state;
        final LinkedHashSet<String> dirty = new LinkedHashSet<>();
        boolean stateDirty;
        /** 按字段累计的增减，用于结余校验。 */
        final Map<String, Balance> balances = new LinkedHashMap<>();

        Working(Module module, UUID id, boolean self) {
            this.module = module;
            this.id = id;
            this.self = self;
        }

        void load(Record row) {
            before = Records.values(module.fields(), row);
            values = new LinkedHashMap<>(before);
            state = row.get(STATE);
            revision = row.get(REV);
        }

        boolean changed() {
            return !dirty.isEmpty() || stateDirty;
        }

        int newRevision() {
            return self || !changed() ? revision : revision + 1;
        }
    }

    private static final class Balance {
        BigDecimal base;
        final List<Change> changes = new ArrayList<>();
    }

    private record Change(BigDecimal delta, boolean checked, int line) {}

    private record Entry(String kind, Working target, String field, BigDecimal delta, String previous, String value,
                         boolean checked, Long reverses, int line) {}

    private record Line(int number, Field detail, Map<String, String> values) {}

    private record Row(Line line, Module target, UUID id) {}

    private final DSLContext tx;
    private final JsonMapper mapper;
    private final UUID app;
    private final Definition definition;
    private final Module source;
    private final String action;
    private final UUID sourceId;
    private final int revision;
    private final int release;
    private final User user;
    private final String label;
    private final Evaluation eval;
    private final TreeMap<String, Working> records = new TreeMap<>();
    private final List<Entry> journal = new ArrayList<>();
    private final Map<String, List<Line>> lines = new HashMap<>();
    private final Map<String, BigDecimal> moves = new HashMap<>();

    private Effects(DSLContext tx, JsonMapper mapper, UUID app, Definition definition, Module source, String action,
                    UUID sourceId, int revision, int release, User user, String label) {
        this.tx = tx;
        this.mapper = mapper;
        this.app = app;
        this.definition = definition;
        this.source = source;
        this.action = action;
        this.sourceId = sourceId;
        this.revision = revision;
        this.release = release;
        this.user = user;
        this.label = label;
        this.eval = new Evaluation(tx, app, definition, user);
    }

    /**
     * @param advances 动作是否推进单据状态。已过账单据只允许推进状态的其他动作继续过账（如发出后接收），
     *                 同一动作或状态不变的追加过账须先撤销。
     */
    private void execute(List<Effect> effects, boolean advances) {
        var posted = tx.fetch(OUTSTANDING + POSTING, app, source.id(), sourceId);
        require(posted.stream().noneMatch(r -> action.equals(r.get("action", String.class)))
                        && (posted.isEmpty() || advances || effects.stream().noneMatch(Effects::posting)),
                "本单已过账，请先撤销原过账");
        var self = new Working(source, sourceId, true);
        self.load(tx.select().from(Records.tableFor(app, source)).where(ID.eq(sourceId)).fetchSingle());
        records.put(key(source.id(), sourceId), self);

        // 按单据原值能确定的目标先按固定顺序加锁，避免并发办理互相等待；依赖前面效果写入的目标执行到时再加锁。
        var expected = new ArrayList<Row>();
        for (var effect : effects) {
            if (effect.type() != EffectType.UPDATE) continue;
            try {
                expected.addAll(resolve(effect, false));
            } catch (IllegalArgumentException e) {
                // 按执行顺序解析时再报告
            }
        }
        lock(expected, true);

        for (var effect : effects) {
            if (effect.type() == EffectType.UPDATE) {
                var rows = resolve(effect, true);
                lock(rows, false);
                for (var row : rows) update(effect, row);
            } else if (effect.type() == EffectType.CREATE) {
                create(effect);
            }
        }
        flush();
        for (var effect : effects) {
            if (effect.type() == EffectType.CUSTOM) custom(effect);
            else if (effect.type() == EffectType.NOTIFY) notify(effect);
        }
        write();
    }

    private static boolean posting(Effect effect) {
        return switch (effect.type()) {
            case UPDATE -> effect.adjusts();
            case CREATE -> true;
            case CUSTOM -> plugin(effect.plugin()).reversible();
            default -> false;
        };
    }

    private static String key(String module, UUID id) {
        return module + "/" + id;
    }

    private Expr.Values view(Working w) {
        return eval.values(w.module, w.id, w.state, w.values, Map.of());
    }

    private Expr.Context context(Line line) {
        var doc = view(records.get(key(source.id(), sourceId)));
        var context = new Expr.Context(definition, doc, Map.of("doc", doc), user, eval.now(), this::load);
        return line.number == 0 ? context : context.with("line", Expr.Values.line(line.detail, line.values));
    }

    private Expr.Values load(String module, UUID id) {
        var working = records.get(key(module, id));
        return working == null || working.values == null ? eval.load(module, id) : view(working);
    }

    private List<Line> lines(String each) {
        if (each == null) return List.of(new Line(0, null, null));
        return lines.computeIfAbsent(each, unused -> {
            var detail = source.field(each);
            var rows = DetailLines.load(tx, app, source, detail, List.of(sourceId)).getOrDefault(sourceId, List.of());
            require(!rows.isEmpty(), action + "：请先填写" + detail.label());
            var result = new ArrayList<Line>();
            for (var row : rows) result.add(new Line(result.size() + 1, detail, row));
            return result;
        });
    }

    private static String at(Line line) {
        return line.number == 0 ? "" : line.detail.label() + "第 " + line.number + " 行：";
    }

    private static boolean passes(Effect effect, Expr.Context context) {
        return effect.when() == null || Expr.parse(effect.when()).test(context);
    }

    private List<Row> resolve(Effect effect, boolean create) {
        var target = definition.module(effect.module());
        var rows = new ArrayList<Row>();
        for (var line : lines(effect.each())) {
            var context = context(line);
            if (!passes(effect, context)) continue;
            UUID id;
            if (effect.record() != null) {
                id = (UUID) Expr.parse(effect.record()).eval(context);
                require(id != null, at(line) + "没有要更新的「" + target.name() + "」记录，请先选择关联记录");
            } else if (!effect.keys().isEmpty()) {
                id = locate(effect, target, line, context, create);
                if (id == null) continue;
            } else {
                id = sourceId;
            }
            rows.add(new Row(line, target, id));
        }
        return rows;
    }

    /** 按余额键定位唯一记录；允许时自动建行（只填键字段、默认值和系统字段）。create 为否时只定位不建行。 */
    private UUID locate(Effect effect, Module ledger, Line line, Expr.Context context, boolean create) {
        var table = Records.tableFor(app, ledger);
        var condition = org.jooq.impl.DSL.noCondition();
        var keys = new LinkedHashMap<String, String>();
        for (String key : ledger.balance().keys()) {
            var keyField = ledger.field(key);
            var value = (UUID) Expr.parse(effect.keys().get(key)).eval(context);
            require(value != null, at(line) + "请选择" + keyField.label());
            condition = condition.and(field(name("f_" + key), UUID.class).eq(value));
            keys.put(key, value.toString());
        }
        var found = tx.select(ID).from(table).where(condition).fetchOne(ID);
        if (found != null) return found;
        if (!effect.create()) {
            boolean subtracting = effect.set().stream().anyMatch(a -> a.op() == Op.SUBTRACT);
            throw new IllegalArgumentException((line.number == 0 ? "" : line.detail.label() + "第 " + line.number + " 行"
                    + caption(line.detail, line.values)) + (subtracting ? "库存不足：" : "") + "没有对应的"
                    + ledger.name() + "记录");
        }
        if (!create) return null;
        var row = new LinkedHashMap<org.jooq.Field<?>, Object>();
        row.put(ID, UUID.randomUUID());
        row.put(field(name("owner_id"), UUID.class), user.id());
        row.put(field(name("department"), String.class), user.department());
        row.put(REV, 1);
        row.put(STATE, ledger.states().getFirst());
        keys.forEach((key, value) -> row.put(field(name("f_" + key), UUID.class), UUID.fromString(value)));
        var values = new LinkedHashMap<>(keys);
        for (var f : ledger.fields()) {
            if (f.initial() == null || keys.containsKey(f.id())) continue;
            var parsed = f.parse(eval.initial(ledger, f, values));
            row.put(field(name("f_" + f.id()), Records.type(f)), parsed);
        }
        tx.insertInto(table).set(row).onConflictDoNothing().execute();
        found = tx.select(ID).from(table).where(condition).fetchOne(ID);
        require(found != null, ledger.name() + "：无法创建余额记录");
        return found;
    }

    private static String caption(Field detail, Map<String, String> values) {
        for (var column : detail.columns()) {
            if (column.type() != Kind.TEXT) continue;
            var value = values.get(column.id());
            if (value != null && !value.isBlank()) return "「" + value + "」";
        }
        return "";
    }

    private void lock(List<Row> rows, boolean tolerant) {
        var missing = new TreeMap<String, Row>();
        for (var row : rows) {
            var key = key(row.target.id(), row.id);
            if (!records.containsKey(key)) missing.putIfAbsent(key, row);
        }
        missing.forEach((key, row) -> {
            var w = new Working(row.target, row.id, false);
            try {
                w.load(lockRecord(row.target, row.id, at(row.line)));
            } catch (IllegalArgumentException e) {
                if (tolerant) return;
                throw e;
            }
            records.put(key, w);
        });
    }

    private Record lockRecord(Module module, UUID id, String at) {
        var record = tx.select().from(Records.tableFor(app, module)).where(ID.eq(id)).forUpdate().fetchOne();
        require(record != null, at + "关联的记录已不存在");
        require(tx.fetch("select 1 from nf_approval where app_id=? and module_id=? and record_id=? and outcome is null",
                app, module.id(), id).isEmpty(), at + "「" + module.name() + "」记录正在审批，暂不能修改");
        return record;
    }

    private void update(Effect effect, Row row) {
        var w = records.get(key(row.target.id(), row.id));
        var context = context(row.line).with("target", view(w));
        var values = new ArrayList<>(effect.set().size());
        for (var assignment : effect.set()) values.add(Expr.parse(assignment.value()).eval(context));
        for (int i = 0; i < values.size(); i++) {
            var assignment = effect.set().get(i);
            if (assignment.op() == Op.SET) set(w, assignment, values.get(i), row.line);
            else adjust(effect, w, assignment, (BigDecimal) values.get(i), row.line);
        }
        // 后续效果读取公式、判断等派生值时须反映本次写入。
        if (!w.dirty.isEmpty()) w.module.compute(w.values);
    }

    private void set(Working w, Assignment assignment, Object value, Line line) {
        if (assignment.field().equals("$state")) {
            var state = Expr.format(value);
            require(state != null && w.module.states().contains(state),
                    at(line) + "「" + w.module.name() + "」没有状态「" + state + "」");
            if (state.equals(w.state)) return;
            journal.add(new Entry("SET", w, "$state", null, w.state, state, false, null, line.number));
            w.state = state;
            w.stateDirty = true;
            return;
        }
        var f = w.module.field(assignment.field());
        String text;
        try {
            text = normalize(f.parse(Expr.format(value)));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(at(line) + e.getMessage(), e);
        }
        requireLinked(f, text, at(line));
        var previous = w.values.get(f.id());
        if (Objects.equals(previous, text)) return;
        journal.add(new Entry("SET", w, f.id(), null, previous, text, false, null, line.number));
        put(w, f.id(), text);
        var balance = w.balances.get(f.id());
        if (balance != null) {
            balance.base = text == null ? BigDecimal.ZERO : new BigDecimal(text);
            balance.changes.clear();
        }
    }

    private void adjust(Effect effect, Working w, Assignment assignment, BigDecimal value, Line line) {
        var f = w.module.field(assignment.field());
        if (value == null) throw new IllegalArgumentException(at(line) + "请填写" + operand(assignment, line));
        var amount = value.setScale(6, RoundingMode.HALF_UP);
        require(amount.signum() >= 0, at(line) + "增减量不能为负数");
        if (amount.signum() == 0) return;
        var delta = assignment.op() == Op.SUBTRACT ? amount.negate() : amount;
        var move = effect.each() + "/" + line.number + "/" + key(w.module.id(), w.id) + "/" + f.id();
        var net = moves.merge(move, delta, BigDecimal::add);
        require(net.signum() != 0, at(line) + "来源和去向不能相同");
        add(w, f.id(), delta, !effect.allowNegative(), line.number);
        journal.add(new Entry("ADD", w, f.id(), delta, null, null, !effect.allowNegative(), null, line.number));
    }

    private static String operand(Assignment assignment, Line line) {
        if (line.number > 0) {
            var refs = Expr.parse(assignment.value()).references("line");
            if (refs.size() == 1) {
                var key = refs.iterator().next();
                var column = line.detail.columns().stream().filter(c -> c.id().equals(key)).findFirst().orElse(null);
                if (column != null) return column.label();
            }
        }
        return "数量";
    }

    private void add(Working w, String fieldId, BigDecimal delta, boolean checked, int line) {
        var current = new BigDecimal(w.values.getOrDefault(fieldId, "0"));
        var balance = w.balances.computeIfAbsent(fieldId, unused -> {
            var b = new Balance();
            b.base = current;
            return b;
        });
        balance.changes.add(new Change(delta, checked, line));
        var next = current.add(delta);
        require(next.precision() - next.scale() <= 16, w.module.field(fieldId).label() + "超出 16 位整数范围");
        put(w, fieldId, next.stripTrailingZeros().toPlainString());
    }

    private static void put(Working w, String fieldId, String value) {
        if (value == null) w.values.remove(fieldId);
        else w.values.put(fieldId, value);
        w.dirty.add(fieldId);
    }

    private static String normalize(Object value) {
        return value == null ? null : value instanceof BigDecimal n ? n.stripTrailingZeros().toPlainString()
                : value.toString();
    }

    private void requireLinked(Field f, String value, String at) {
        if (f.type() != Kind.REFERENCE || value == null) return;
        require(tx.fetchExists(Records.tableFor(app, definition.module(f.target())), ID.eq(UUID.fromString(value))),
                at + f.label() + "指向的记录不存在");
    }

    private void create(Effect effect) {
        var target = definition.module(effect.module());
        var header = new Line(0, null, null);
        var context = context(header);
        if (!passes(effect, context)) return;
        context = context.with("target", eval.values(target, null, target.states().getFirst(), Map.of(), Map.of()));
        var assigned = new LinkedHashMap<String, String>();
        for (var assignment : effect.set()) {
            assigned.put(assignment.field(), Expr.format(Expr.parse(assignment.value()).eval(context)));
        }
        var id = UUID.randomUUID();
        var row = new LinkedHashMap<org.jooq.Field<?>, Object>();
        row.put(ID, id);
        row.put(field(name("owner_id"), UUID.class), user.id());
        row.put(field(name("department"), String.class), user.department());
        row.put(REV, 1);
        row.put(STATE, target.states().getFirst());
        var values = new LinkedHashMap<String, String>();
        var prefix = "生成" + target.name() + "：";
        for (var f : target.fields()) {
            if (f.numbering() != null) {
                row.put(field(name("f_" + f.id()), String.class), Records.nextNumber(tx, app, target.id(), f));
                continue;
            }
            if (f.type() == Kind.DETAIL || f.type() == Kind.FILE || f.type() == Kind.STATE || f.formula() != null
                    || f.dateSpan() != null || f.decision() != null || f.snapshot() != null) continue;
            var input = assigned.containsKey(f.id()) || f.initial() == null ? assigned.get(f.id())
                    : eval.initial(target, f, values);
            Object parsed;
            try {
                parsed = f.parse(input);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(prefix + e.getMessage(), e);
            }
            if (parsed != null) values.put(f.id(), normalize(parsed));
            requireLinked(f, values.get(f.id()), prefix);
            row.put(field(name("f_" + f.id()), Records.type(f)), parsed);
        }
        LedgerBook.checkOpening(tx, app, definition, target, id, values, null);
        var table = Records.tableFor(app, target);
        tx.insertInto(table).set(row).execute();
        createLines(effect, target, id, prefix);
        Records.recompute(tx, app, target, id);
        var saved = tx.select().from(table).where(ID.eq(id)).fetchSingle();
        eval.forget();
        eval.check(target, id);
        checkReminder(target, Records.values(target.fields(), saved));
        AllocationBook.checkWrite(tx, app, definition, target, null, Records.projected(target, saved));
        var w = new Working(target, id, false);
        w.load(saved);
        records.put(key(target.id(), id), w);
        journal.add(new Entry("CREATE", w, null, null, null, Records.documentLabel(target, saved), false, null, 0));
    }

    private void createLines(Effect effect, Module target, UUID id, String prefix) {
        var filled = new HashMap<String, List<Map<String, String>>>();
        for (var lines : effect.lines()) {
            var column = lines(lines.each());
            var rows = new ArrayList<Map<String, String>>();
            for (var line : column) {
                var context = context(line);
                var row = new HashMap<String, String>();
                lines.set().forEach((key, expression) -> {
                    var value = Expr.format(Expr.parse(expression).eval(context));
                    if (value != null) row.put(key, value);
                });
                rows.add(row);
            }
            filled.put(lines.detail(), rows);
        }
        for (var detail : target.fields()) {
            if (detail.type() != Kind.DETAIL) continue;
            var rows = filled.getOrDefault(detail.id(), List.of());
            BigDecimal total;
            try {
                total = DetailLines.replace(tx, app, definition, target, detail, id, rows, user, true);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(prefix + e.getMessage(), e);
            }
            if (detail.total() != null) {
                tx.update(Records.tableFor(app, target)).set(field(name("f_" + detail.id()), BigDecimal.class), total)
                        .where(ID.eq(id)).execute();
            }
        }
    }

    /** 校验结余，写回字段，再按模块规则校验。 */
    private void flush() {
        var written = new ArrayList<Working>();
        for (var w : records.values()) {
            if (!w.changed()) continue;
            w.balances.forEach((fieldId, balance) -> checkBalance(w, fieldId, balance));
            var updates = new LinkedHashMap<org.jooq.Field<?>, Object>();
            for (var fieldId : w.dirty) {
                var f = w.module.field(fieldId);
                var value = w.values.get(fieldId);
                updates.put(field(name("f_" + fieldId), Records.type(f)),
                        value == null ? null : f.type() == Kind.NUMBER ? new BigDecimal(value) : f.parse(value));
            }
            if (w.stateDirty) updates.put(STATE, w.state);
            if (!w.self) updates.put(REV, w.revision + 1);
            var table = Records.tableFor(app, w.module);
            tx.update(table).set(updates).where(ID.eq(w.id)).execute();
            Records.recompute(tx, app, w.module, w.id);
            written.add(w);
        }
        eval.forget();
        for (var w : written) {
            var table = Records.tableFor(app, w.module);
            var saved = tx.select().from(table).where(ID.eq(w.id)).fetchSingle();
            if (!w.self) eval.check(w.module, w.id);
            checkReminder(w.module, Records.values(w.module.fields(), saved));
            AllocationBook.checkWrite(tx, app, definition, w.module, w.before, Records.projected(w.module, saved));
        }
    }

    private static void checkReminder(Module module, Map<String, String> values) {
        var reminder = module.reminder();
        if (reminder == null || reminder.calendar() == null) return;
        var day = values.get(reminder.date());
        if (day != null) reminder.due(LocalDate.parse(day));
    }

    private void checkBalance(Working w, String fieldId, Balance balance) {
        var running = balance.base;
        for (var change : balance.changes) {
            if (change.delta.signum() > 0) running = running.add(change.delta);
        }
        for (var change : balance.changes) {
            if (change.delta.signum() > 0) continue;
            running = running.add(change.delta);
            if (running.signum() < 0 && change.checked) {
                throw new IllegalArgumentException(shortage(w, fieldId, change.line, running.subtract(change.delta),
                        change.delta.negate()));
            }
        }
    }

    /** 只向能看到目标字段和记录的用户透露结余。 */
    private String shortage(Working w, String fieldId, int line, BigDecimal current, BigDecimal amount) {
        String subject = line == 0 ? "" : "第 " + line + " 行";
        var projected = w.module.project(user, definition);
        var shown = projected.fields().stream().filter(f -> f.id().equals(fieldId)).findFirst().orElse(null);
        if (projected.readable(user) && shown != null) {
            var record = tx.select().from(Records.tableFor(app, w.module))
                    .where(Records.scope(user, projected).and(ID.eq(w.id))).fetchOne();
            if (record != null) {
                var caption = projected.fields().stream()
                        .filter(f -> f.type() == Kind.TEXT)
                        .map(f -> record.get("f_" + f.id(), String.class))
                        .filter(Objects::nonNull).findFirst().orElse(null);
                return subject + (caption == null ? "" : "「" + caption + "」") + shown.label() + "不足：当前 "
                        + current.stripTrailingZeros().toPlainString() + "，本次扣减 "
                        + amount.stripTrailingZeros().toPlainString();
            }
        }
        return subject + "库存不足，无法扣减";
    }

    private Map<String, String> parameters(Effect effect, Line line) {
        var context = context(line);
        var params = new LinkedHashMap<String, String>();
        effect.params().forEach((key, value) -> params.put(key, Expr.format(Expr.parse(value).eval(context))));
        return params;
    }

    private static EffectExtension plugin(String name) {
        var plugin = Extensions.effect(name);
        require(plugin != null, "扩展效果未安装：" + name);
        return plugin;
    }

    private EffectExtension.Invocation invocation(Map<String, String> params) {
        return new EffectExtension.Invocation(tx, app, source.id(), sourceId, user.login(), params);
    }

    private void custom(Effect effect) {
        var plugin = plugin(effect.plugin());
        var self = records.get(key(source.id(), sourceId));
        for (var line : lines(effect.each())) {
            if (!passes(effect, context(line))) continue;
            var params = parameters(effect, line);
            plugin.apply(invocation(params));
            journal.add(new Entry("CUSTOM", self, effect.plugin(), null, null, mapper.writeValueAsString(params),
                    plugin.reversible(), null, line.number));
        }
    }

    private void notify(Effect effect) {
        for (var line : lines(effect.each())) {
            var context = context(line);
            if (!passes(effect, context)) continue;
            var message = Expr.format(Expr.parse(effect.message()).eval(context));
            if (message == null || message.isBlank()) continue;
            var subject = message.length() > 200 ? message.substring(0, 200) : message;
            for (var row : tx.fetch("select distinct id from nf_identity where role_name=?", effect.role())) {
                Notifications.send(tx, app, source.id(), sourceId, row.get(0, UUID.class), subject);
            }
        }
    }

    private void write() {
        for (var entry : journal) {
            var w = entry.target;
            tx.execute("""
                    insert into nf_effect(app_id, release, source_module, source_id, source_revision, source_label,
                        action, target_module, target_id, target_revision, line_no, kind, field_id, delta, previous,
                        value, checked, reverses, actor)
                    values(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, app, release, source.id(), sourceId, revision, label, action, w.module.id(), w.id,
                    entry.kind.equals("CREATE") ? 1 : w.newRevision(), entry.line, entry.kind, entry.field,
                    entry.delta, entry.previous, entry.value, entry.checked, entry.reverses, user.id());
        }
    }

    /** 按相反顺序撤销本单尚未撤销的全部效果。 */
    private void reverse() {
        var entries = tx.fetch(OUTSTANDING + " order by id desc", app, source.id(), sourceId);
        if (entries.isEmpty()) return;
        var self = new Working(source, sourceId, true);
        self.load(tx.select().from(Records.tableFor(app, source)).where(ID.eq(sourceId)).fetchSingle());
        records.put(key(source.id(), sourceId), self);
        var targets = new ArrayList<Row>();
        for (var entry : entries) {
            var kind = entry.get("kind", String.class);
            if (!kind.equals("ADD") && !kind.equals("SET")) continue;
            var module = definition.module(entry.get("target_module", String.class));
            int line = entry.get("line_no", Integer.class);
            targets.add(new Row(new Line(line, null, null), module, entry.get("target_id", UUID.class)));
        }
        lockReversal(targets);
        var custom = new ArrayList<Record>();
        for (var entry : entries) {
            switch (entry.get("kind", String.class)) {
                case "ADD" -> undoAdd(entry);
                case "SET" -> undoSet(entry);
                case "CREATE" -> undoCreate(entry);
                default -> custom.add(entry);
            }
        }
        flush();
        for (var entry : custom) undoCustom(entry, self);
        write();
    }

    private void lockReversal(List<Row> rows) {
        var missing = new TreeMap<String, Row>();
        for (var row : rows) {
            var key = key(row.target.id(), row.id);
            if (!records.containsKey(key)) missing.putIfAbsent(key, row);
        }
        missing.forEach((key, row) -> {
            var w = new Working(row.target, row.id, false);
            w.load(lockRecord(row.target, row.id, row.line.number == 0 ? "" : "第 " + row.line.number + " 行"));
            records.put(key, w);
        });
    }

    private Working target(Record entry) {
        return records.get(key(entry.get("target_module", String.class), entry.get("target_id", UUID.class)));
    }

    private void undoAdd(Record entry) {
        var w = target(entry);
        var fieldId = entry.get("field_id", String.class);
        var delta = entry.get("delta", BigDecimal.class).negate();
        boolean checked = entry.get("checked", Boolean.class);
        int line = entry.get("line_no", Integer.class);
        add(w, fieldId, delta, checked, line);
        journal.add(new Entry("ADD", w, fieldId, delta, null, null, checked, entry.get("id", Long.class), line));
    }

    private void undoSet(Record entry) {
        var w = target(entry);
        var fieldId = entry.get("field_id", String.class);
        var previous = entry.get("previous", String.class);
        var value = entry.get("value", String.class);
        int line = entry.get("line_no", Integer.class);
        if (fieldId.equals("$state")) {
            require(Objects.equals(w.state, value), "「" + w.module.name() + "」状态已被后续修改，不能撤销");
            w.state = previous;
            w.stateDirty = true;
        } else {
            var f = w.module.field(fieldId);
            require(Objects.equals(w.values.get(fieldId), value),
                    "「" + w.module.name() + "」的" + f.label() + "已被后续修改，不能撤销");
            put(w, fieldId, previous);
        }
        journal.add(new Entry("SET", w, fieldId, null, value, previous, false, entry.get("id", Long.class), line));
    }

    private void undoCreate(Record entry) {
        var module = definition.module(entry.get("target_module", String.class));
        var id = entry.get("target_id", UUID.class);
        var table = Records.tableFor(app, module);
        var record = tx.select().from(table).where(ID.eq(id)).forUpdate().fetchOne();
        var w = new Working(module, id, false);
        if (record != null) {
            w.load(record);
            boolean untouched = record.get(STATE).equals(module.states().getFirst())
                    && record.get(REV).equals(entry.get("target_revision", Integer.class))
                    && !posted(tx, app, module.id(), id)
                    && tx.fetch("select 1 from nf_approval where app_id=? and module_id=? and record_id=? and outcome is null",
                            app, module.id(), id).isEmpty()
                    && !Records.referenced(tx, app, definition, module, id);
            require(untouched, "生成的" + module.name() + "已办理、修改或被引用，不能撤销");
            Records.remove(tx, app, module, id);
        } else {
            w.revision = entry.get("target_revision", Integer.class);
        }
        journal.add(new Entry("CREATE", w, null, null, null, entry.get("value", String.class), false,
                entry.get("id", Long.class), 0));
    }

    private void undoCustom(Record entry, Working self) {
        var name = entry.get("field_id", String.class);
        var plugin = plugin(name);
        require(plugin.reversible(), plugin.label() + "不支持撤销");
        var params = mapper.readValue(entry.get("value", String.class), new TypeReference<Map<String, String>>() {});
        plugin.reverse(invocation(params));
        journal.add(new Entry("CUSTOM", self, name, null, null, entry.get("value", String.class), true,
                entry.get("id", Long.class), entry.get("line_no", Integer.class)));
    }
}
