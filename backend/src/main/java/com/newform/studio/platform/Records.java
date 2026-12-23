package com.newform.studio.platform;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.DataType;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.TransactionalCallable;
import org.jooq.exception.IntegrityConstraintViolationException;
import org.jooq.impl.SQLDataType;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static com.newform.studio.platform.Definition.Kind.DETAIL;
import static com.newform.studio.platform.Definition.Kind.FILE;
import static org.jooq.impl.DSL.*;
import static org.springframework.http.HttpStatus.*;

class Records {
    enum Operation { CREATE, UPDATE, DELETE, ACTION, REVERSE, APPROVE, REJECT, WITHDRAW, HANDOFF, CLAIM, RELEASE, OPEN_COUNT, POST_COUNT, CANCEL_COUNT }
    enum Channel { DESKTOP, CARD, SCAN }
    record Command(UUID requestId, int release, Operation operation, UUID id, int revision,
                   Map<String, String> values, String action, Map<String, List<Map<String, String>>> details,
                   String amount, Integer reverses, @JsonInclude(JsonInclude.Include.NON_NULL) Channel channel,
                   @JsonInclude(JsonInclude.Include.NON_NULL) Approvals.Handoff handoff) {
        Command {
            if (details == null) details = Map.of();
        }
        Command(UUID requestId, int release, Operation operation, UUID id, int revision,
                Map<String, String> values, String action, Map<String, List<Map<String, String>>> details,
                String amount, Integer reverses, Channel channel) {
            this(requestId, release, operation, id, revision, values, action, details, amount, reverses, channel, null);
        }
        Command(UUID requestId, int release, Operation operation, UUID id, int revision,
                Map<String, String> values, String action, Map<String, List<Map<String, String>>> details,
                String amount, Integer reverses) {
            this(requestId, release, operation, id, revision, values, action, details, amount, reverses, null);
        }
        Command(UUID requestId, int release, Operation operation, UUID id, int revision, Map<String, String> values, String action) {
            this(requestId, release, operation, id, revision, values, action, Map.of());
        }
        Command(UUID requestId, int release, Operation operation, UUID id, int revision, Map<String, String> values,
                String action, Map<String, List<Map<String, String>>> details) {
            this(requestId, release, operation, id, revision, values, action, details, null, null);
        }
    }
    record Row(UUID id, int revision, String state, Map<String, String> values, List<String> actions,
               Map<String, List<Map<String, String>>> details, LedgerBook.Position position, Approvals.Pending pending,
               Claims.Holder holder, AllocationBook.Status allocation, Map<String, List<Attachments.FileInfo>> files,
               LedgerBook.Stock stock) {}
    record Event(String login, String operation, int revision, int release, String time, LedgerBook.Entry entry, LocalDate due,
                 String channel, Approvals.Handoff handoff) {}
    record Todo(UUID app, String module, UUID record, String title, LocalDate due) {}
    record Suggestion(int release, UUID record, int revision, String action) {}
    record Proposal(UUID id, String expires, Row record, Definition.Action action) {}
    record Page(List<Row> rows, int total, int page, int size) {}
    record Filter(String search, String state, Boolean assigned, String report, Integer metric,
                  String month, String key, OffsetDateTime asOf) {}
    record Summary(String state, int count, String total) {}
    record BatchItem(UUID record, int revision) {}
    enum Output { CSV, PRINT }
    record OutputRequest(Output kind, User identity, List<BatchItem> rows) {}
    record BatchSuggestion(int release, List<BatchItem> records, String action) {}
    record BatchProposal(UUID id, String expires, List<Row> records, Definition.Action action) {}

    private static final org.jooq.Field<UUID> ID = field(name("id"), UUID.class);
    private static final org.jooq.Field<UUID> OWNER = field(name("owner_id"), UUID.class);
    private static final org.jooq.Field<String> DEPT = field(name("department"), String.class);
    private static final org.jooq.Field<Integer> REV = field(name("revision"), Integer.class);
    private static final org.jooq.Field<String> STATE = field(name("state"), String.class);
    private final Platform platform;

    Records(Platform platform) {
        this.platform = platform;
    }

    static Table<Record> tableFor(UUID app, Module module) {
        return table(name("biz_" + app.toString().replace("-", "") + "_" + module.id()));
    }

    static DataType<?> type(Field f) {
        return switch (f.type()) {
            case DATE -> SQLDataType.LOCALDATE;
            case DATETIME -> SQLDataType.LOCALDATETIME;
            case NUMBER -> SQLDataType.NUMERIC(f.snapshot() == null ? 22 : 24, 6);
            case FORMULA, DURATION -> SQLDataType.NUMERIC(24, 6);
            case DETAIL -> SQLDataType.NUMERIC(24, 6).defaultValue(BigDecimal.ZERO);
            case REFERENCE -> SQLDataType.UUID;
            case STATE -> SQLDataType.VARCHAR.defaultValue(f.options().getFirst());
            default -> SQLDataType.VARCHAR;
        };
    }

    static void migrate(DSLContext tx, UUID app, Module module, Module before) {
        var table = tableFor(app, module);
        if (before == null) {
            tx.createTable(table).column(ID).column(OWNER)
                    .column(DEPT).column(REV).column(STATE).primaryKey(ID).execute();
        }
        for (Field f : module.fields()) {
            if (f.type() == FILE) continue;
            if (f.type() == DETAIL && before != null) {
                var old = before.fields().stream().filter(o -> o.id().equals(f.id())).findFirst().orElse(null);
                if (old != null) {
                    DetailLines.ensure(tx, app, module, f);
                    DetailLines.append(tx, app, module, f, f.columns().stream()
                            .filter(c -> old.columns().stream().noneMatch(o -> o.id().equals(c.id()))).toList());
                }
            }
            if (before == null || before.fields().stream().noneMatch(old -> old.id().equals(f.id()))) {
                if (f.type() == DETAIL) DetailLines.create(tx, app, module, f, table);
                if (f.type() == DETAIL && f.total() == null) continue;
                // 已有数据的表不能直接补非空列，必填由录入校验保证。
                var dataType = type(f).nullable(f.type() != Definition.Kind.STATE && (before != null || !f.required()));
                tx.alterTable(table).addColumn(name("f_" + f.id()), dataType).execute();
            }
        }
        var reminder = module.reminder();
        if (before != null && reminder != null && reminder.calendar() != null && !reminder.equals(before.reminder())) {
            var date = field(name("f_" + reminder.date()), LocalDate.class);
            var range = tx.select(min(date), max(date)).from(table).fetchSingle();
            if (range.value1() != null) {
                reminder.due(range.value1());
                reminder.due(range.value2());
            }
        }
        if (module.balance() != null && !module.balance().keys().isEmpty()) balanceIndex(tx, app, module);
    }

    static String balanceIndexName(UUID app, Module module) {
        return "ux_" + app.toString().replace("-", "") + "_" + module.id() + "_balance";
    }

    /** 余额模块按唯一键建唯一索引，供按键定位、自动建行和并发防重。 */
    private static void balanceIndex(DSLContext tx, UUID app, Module module) {
        var index = balanceIndexName(app, module);
        if (Boolean.TRUE.equals(tx.fetchOne("select to_regclass(?) is not null", index).get(0, Boolean.class))) return;
        requireUniqueKeys(tx, app, module);
        var cols = String.join(", ", module.balance().keys().stream().map(k -> "f_" + k).toList());
        tx.execute("create unique index if not exists " + index + " on " + tableFor(app, module).getName()
                + " (" + cols + ")");
    }

    static void requireUniqueKeys(DSLContext tx, UUID app, Module module) {
        var cols = module.balance().keys().stream().map(k -> "f_" + k).toList();
        // 唯一索引不限制空键，升级前尚未补填键的记录不算重复。
        int duplicates = tx.fetchOne("select count(*) from (select 1 from " + tableFor(app, module).getName()
                + " where " + String.join(" and ", cols.stream().map(c -> c + " is not null").toList())
                + " group by " + String.join(", ", cols) + " having count(*) > 1) d").get(0, Integer.class);
        require(duplicates == 0, "模块「" + module.name() + "」按余额键存在 " + duplicates + " 组重复记录，请先合并或删除后再发布");
    }

    static Condition scope(User user, Module module) {
        if (!module.readable(user)) {
            throw new ResponseStatusException(FORBIDDEN, "无权查看此模块");
        }
        if (user.admin()) return trueCondition();
        return switch (module.scope()) {
            case OWN -> OWNER.eq(user.id());
            case DEPARTMENT -> DEPT.eq(user.department());
            case ALL -> trueCondition();
        };
    }

    private Definition active(DSLContext tx, UUID app, int release) {
        var current = tx.fetchOne("select active from nf_app where id=? for share", app);
        if (current == null || current.get(0, int.class) != release || release < 1) {
            throw new ResponseStatusException(CONFLICT, "应用版本已变化，请重新打开");
        }
        return platform.release(tx, app, release);
    }

    static Map<String, String> values(List<Field> fields, Record row) {
        Map<String, String> values = new LinkedHashMap<>();
        for (Field f : fields) {
            if (f.type() == FILE || f.type() == DETAIL && f.total() == null) continue;
            Object value = row.get("f_" + f.id());
            if (value != null) {
                values.put(f.id(), value instanceof BigDecimal n ? n.stripTrailingZeros().toPlainString()
                        : value instanceof LocalDateTime time ? time.toString()
                        : value instanceof java.sql.Timestamp stamp ? stamp.toLocalDateTime().toString()
                        : value.toString());
            }
        }
        return values;
    }

    static Row projected(Module module, Record row) {
        var values = values(module.fields(), row);
        var actions = module.available(row.get(STATE), values).stream().map(Definition.Action::name).toList();
        return new Row(row.get(ID), row.get(REV), row.get(STATE), values, actions, new LinkedHashMap<>(),
                null, null, null, null, new LinkedHashMap<>(), null);
    }

    private static List<Row> hydrate(DSLContext tx, UUID app, Definition definition, Module module, List<Row> rows, User user) {
        if (rows.isEmpty()) return rows;
        for (Field detail : module.fields()) {
            if (detail.type() == Definition.Kind.REFERENCE) {
                var target = definition.module(detail.target());
                var ids = rows.stream().map(r -> r.values.get(detail.id())).filter(java.util.Objects::nonNull)
                        .map(UUID::fromString).distinct().toList();
                var allowed = tx.select(ID).from(tableFor(app, target)).where(scope(user, target).and(ID.in(ids))).fetchSet(ID);
                for (Row row : rows) {
                    String ref = row.values.get(detail.id());
                    if (ref != null && !allowed.contains(UUID.fromString(ref))) row.values.remove(detail.id());
                }
            }
            if (detail.type() != DETAIL) continue;
            var byParent = DetailLines.load(tx, app, module, detail, rows.stream().map(Row::id).toList());
            for (Row row : rows) row.details.put(detail.id(), byParent.getOrDefault(row.id(), List.of()));
            for (Field column : detail.columns()) {
                if (column.type() != Definition.Kind.REFERENCE) continue;
                var target = definition.module(column.target());
                var lines = byParent.values().stream().flatMap(List::stream).toList();
                var ids = lines.stream().map(line -> line.get(column.id())).filter(java.util.Objects::nonNull)
                        .map(UUID::fromString).distinct().toList();
                var allowed = ids.isEmpty() || !target.readable(user) ? java.util.Set.<UUID>of()
                        : tx.select(ID).from(tableFor(app, target)).where(scope(user, target).and(ID.in(ids))).fetchSet(ID);
                for (var line : lines) {
                    var ref = line.get(column.id());
                    if (ref != null && !allowed.contains(UUID.fromString(ref))) line.remove(column.id());
                }
            }
        }
        Map<UUID, LedgerBook.Position> balances = module.ledger() == null ? Map.of()
                : new LedgerBook(app, definition, module).load(tx, rows, user.admin());
        var pending = Approvals.load(tx, app, module, rows, user);
        var holders = Claims.load(tx, app, module, rows, user);
        var allocations = AllocationBook.load(tx, app, definition, module, rows, user.admin());
        var book = LedgerBook.stockBook(app, definition, module);
        Map<UUID, LedgerBook.Stock> stock = book == null ? Map.of() : book.stock(tx, rows, user);
        Attachments.load(tx, app, module, rows);
        var conditional = module.actions().stream().anyMatch(a -> a.when() != null);
        var eval = new Evaluation(tx, app, definition, user);
        return rows.stream().map(r -> new Row(r.id, r.revision, r.state, r.values,
                pending.containsKey(r.id) || holders.containsKey(r.id) && !holders.get(r.id).mine() && !user.admin()
                        ? List.of() : conditional ? permitted(eval, module, r) : r.actions,
                r.details, balances.get(r.id), pending.get(r.id), holders.get(r.id),
                allocations.get(r.id), r.files, stock.get(r.id))).toList();
    }

    /** 执行条件按完整的存储记录判断，不受当前用户可见字段影响。 */
    private static List<String> permitted(Evaluation eval, Module module, Row row) {
        var self = eval.load(module.id(), row.id);
        var context = eval.context(self);
        return row.actions.stream().filter(name -> module.actions().stream()
                .anyMatch(a -> a.name().equals(name) && a.from().equals(row.state) && a.permits(context))).toList();
    }

    /** 是否有其他记录的关联字段或明细关联列指向本记录。 */
    static boolean referenced(DSLContext tx, UUID app, Definition definition, Module module, UUID id) {
        for (var source : definition.modules()) {
            boolean own = source.id().equals(module.id());
            for (var f : source.fields()) {
                if (f.type() == Definition.Kind.REFERENCE && module.id().equals(f.target())) {
                    var match = field(name("f_" + f.id()), UUID.class).eq(id);
                    if (tx.fetchExists(tableFor(app, source), own ? match.and(ID.ne(id)) : match)) return true;
                }
                if (f.type() != DETAIL) continue;
                for (var column : f.columns()) {
                    if (column.type() != Definition.Kind.REFERENCE || !module.id().equals(column.target())) continue;
                    var match = field(name("f_" + column.id()), UUID.class).eq(id);
                    if (tx.fetchExists(DetailLines.lines(app, source, f),
                            own ? match.and(field(name("parent_id"), UUID.class).ne(id)) : match)) return true;
                }
            }
        }
        return false;
    }

    /** 物理删除记录及其明细、附件和领取信息；办理历史保留。 */
    static void remove(DSLContext tx, UUID app, Module module, UUID id) {
        for (var f : module.fields()) {
            if (f.type() != DETAIL) continue;
            tx.deleteFrom(DetailLines.lines(app, module, f)).where(field(name("parent_id"), UUID.class).eq(id)).execute();
        }
        tx.execute("delete from nf_attachment where app_id=? and module_id=? and record_id=?", app, module.id(), id);
        tx.execute("delete from nf_claim where app_id=? and module_id=? and record_id=?", app, module.id(), id);
        tx.deleteFrom(tableFor(app, module)).where(ID.eq(id)).execute();
    }

    private Row delete(DSLContext tx, User user, UUID app, Definition definition, Module module, Module projected,
                       Command cmd, org.jooq.Record existing) {
        var key = module.id();
        var id = cmd.id;
        var current = projected(projected, existing);
        require(current.state.equals(module.states().getFirst()), "只有初始状态的记录可以删除");
        require(Approvals.load(tx, app, module, List.of(current), user).isEmpty(), "审批期间不能删除");
        require(!Effects.affecting(tx, app, key, id), "本单已过账，请先撤销过账后再删除");
        require(!Effects.received(tx, app, key, id), "本记录已有过账流水，不能删除");
        require(!Effects.modified(tx, app, key, id), "本记录被其他单据修改过且尚未撤销，不能删除");
        for (var ledger : List.of("nf_posting", "nf_allocation", "nf_stocktake")) {
            require(tx.fetch("select 1 from " + ledger + " where app_id=? and module_id=? and record_id=? limit 1",
                    app, key, id).isEmpty(), "本记录已有台账流水，不能删除");
        }
        require(!referenced(tx, app, definition, module, id), "本记录已被其他单据引用，不能删除");
        var row = hydrate(tx, app, definition, projected, List.of(current), user).getFirst();
        remove(tx, app, module, id);
        return new Row(row.id, cmd.revision + 1, row.state, row.values, List.of(), row.details, row.position,
                null, null, row.allocation, new LinkedHashMap<>(), row.stock);
    }

    private static org.jooq.Select<org.jooq.Record3<UUID, String, UUID>> assignedTasks(User user) {
        return select(field(name("p", "app_id"), UUID.class), field(name("p", "module_id"), String.class),
                field(name("p", "record_id"), UUID.class))
                .from("nf_approval p join nf_approval_candidate c on c.process_id=p.id")
                .where("c.role_name=? and c.actor=?", user.role(), user.id());
    }

    List<Todo> inbox(User user) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var result = new ArrayList<Todo>();
            var waiting = tx.fetch(assignedTasks(user));
            for (var a : tx.fetch("select id, active from nf_app where active>0 order by id for share")) {
                var app = a.get(0, UUID.class);
                var definition = platform.release(tx, app, a.get(1, int.class));
                for (var original : definition.modules()) {
                    var m = original.project(user, definition);
                    if (!m.readable(user)) continue;
                    var ids = waiting.stream().filter(r -> r.get(0).equals(app) && r.get(1).equals(m.id()))
                            .map(r -> r.get(2, UUID.class)).toList();
                    var reminder = m.reminder();
                    if (ids.isEmpty() && reminder == null) continue;
                    var date = reminder == null ? inline((LocalDate) null, LocalDate.class)
                            : field(name("f_" + reminder.date()), LocalDate.class);
                    var due = reminder == null ? falseCondition()
                            : OWNER.eq(user.id()).and(STATE.eq(reminder.state())).and(date.isNotNull());
                    if (reminder != null && reminder.origin() != null) {
                        var source = reminder.origin();
                        var target = definition.module(m.field(source.reference()).target());
                        var ref = field(name("f_" + source.reference()), UUID.class);
                        due = due.and(ref.in(select(ID).from(tableFor(app, target))
                                .where(scope(user, target).and(STATE.eq(source.state())))));
                    }
                    var title = m.fields().stream().filter(f -> f.type() == Definition.Kind.TEXT)
                            .findFirst().map(f -> field(name("f_" + f.id()), String.class)).orElse(inline(m.name()));
                    var rows = tx.select(ID, title, date, due).from(tableFor(app, m))
                            .where(scope(user, m).and(ID.in(ids).or(due))).fetch();
                    for (var row : rows) {
                        var label = row.value2() == null ? m.name() : row.value2();
                        if (ids.contains(row.value1())) result.add(new Todo(app, m.id(), row.value1(), label, null));
                        if (row.value4()) result.add(new Todo(app, m.id(), row.value1(), label, reminder.due(row.value3())));
                    }
                }
            }
            result.sort(java.util.Comparator.comparing(Todo::due, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
            return result;
        });
    }

    private static Definition.VisitBinding visitBinding(Definition definition, User user, String key) {
        var binding = definition.visitBinding();
        if (binding == null || !binding.visit().equals(key) || !binding.allowed(definition, user)) {
            throw new ResponseStatusException(FORBIDDEN, "未向当前身份开放拜访助手");
        }
        return binding;
    }

    VisitNotes.Card proposeVisit(User user, UUID app, String key, int release, String text, boolean rehearsal) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var binding = visitBinding(definition, user, key);
            var today = tx.fetchSingle(rehearsal ? "select sim_now()::date" : "select current_date").get(0, LocalDate.class);
            var draft = VisitNotes.parse(text, today);
            var target = definition.module(definition.module(key).field(binding.customer()).target()).project(user, definition);
            var nameField = field(name("f_" + binding.customerName()), String.class);
            var candidates = tx.select().from(tableFor(app, target)).where(scope(user, target).and(nameField.eq(draft.customer())))
                    .orderBy(ID).limit(101).fetch(row -> {
                        var caption = target.fields().stream().filter(f -> f.type() == Definition.Kind.TEXT)
                                .map(f -> row.get("f_" + f.id(), String.class)).filter(java.util.Objects::nonNull)
                                .collect(java.util.stream.Collectors.joining(" · "));
                        return new VisitNotes.Candidate(row.get(ID), row.get(REV), caption);
                    });
            require(!candidates.isEmpty(), "未找到完全匹配的可见客户，请核对名称");
            require(candidates.size() <= 100, "同名客户超过 100 条，请改用手工办理");
            var proposal = new VisitNotes.Proposal(draft, candidates);
            var id = UUID.randomUUID();
            var expires = tx.fetchSingle("""
                    insert into nf_visit_proposal(id,actor,identity_context,app_id,release,draft)
                    values(?,?,?::jsonb,?,?,?::jsonb) returning expires_at::text
                    """, id, user.id(), platform.mapper.writeValueAsString(user), app, release,
                    platform.mapper.writeValueAsString(proposal)).get(0, String.class);
            return new VisitNotes.Card(id, expires, proposal);
        });
    }

    List<Row> confirmVisit(User user, UUID app, String key, UUID id, VisitNotes.Selection selection) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var saved = tx.fetchOne("""
                    delete from nf_visit_proposal where id=? and actor=? and identity_context=?::jsonb and app_id=?
                      and expires_at>clock_timestamp() returning release,draft
                    """, id, user.id(), platform.mapper.writeValueAsString(user), app);
            require(saved != null, "提议已过期、已完成或身份不匹配，请重新生成");
            int release = saved.get(0, int.class);
            var definition = active(tx, app, release);
            var binding = visitBinding(definition, user, key);
            var proposal = platform.mapper.readValue(saved.get(1).toString(), VisitNotes.Proposal.class);
            var candidate = proposal.candidates().stream().filter(item -> item.id().equals(selection.customer()))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("请从候选客户中选择一条"));
            var target = definition.module(definition.module(key).field(binding.customer()).target());
            require(tx.selectOne().from(tableFor(app, target)).where(scope(user, target).and(ID.eq(candidate.id()))
                    .and(REV.eq(candidate.revision()))).forShare().fetchOne() != null, "客户已变化或不可见，请重新生成");
            var draft = proposal.draft();
            var visit = new Command(id, release, Operation.CREATE, null, 0, Map.of(binding.customer(), candidate.id().toString(),
                    binding.contact(), draft.contact(), binding.date(), draft.date().toString(), binding.estimate(), draft.estimate(),
                    binding.unit(), draft.unit()), null);
            var parent = tx.transactionResult(command(user, app, key, visit, Map.of()));
            var result = new ArrayList<Row>();
            result.add(parent);
            var reminder = definition.module(binding.promise()).reminder();
            for (var task : draft.promises()) {
                var child = new Command(UUID.randomUUID(), release, Operation.CREATE, null, 0,
                        Map.of(reminder.origin().reference(), parent.id().toString(), binding.task(), task.task(),
                                reminder.date(), task.due().toString()), null);
                result.add(tx.transactionResult(command(user, app, binding.promise(), child, Map.of())));
            }
            return result;
        });
    }

    Proposal propose(User user, UUID app, String key, Suggestion input) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, input.release);
            var module = definition.module(key).project(user, definition);
            var action = module.actions().stream().filter(a -> a.aiExposed() && a.name().equals(input.action))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(FORBIDDEN, "未向办理助手开放该动作"));
            var row = tx.select().from(tableFor(app, module)).where(scope(user, module).and(ID.eq(input.record))).forShare().fetchOne();
            if (row == null) throw new ResponseStatusException(NOT_FOUND, "记录不存在或不可见");
            var current = hydrate(tx, app, definition, module, List.of(projected(module, row)), user).getFirst();
            require(current.revision == input.revision && current.actions.contains(input.action), "记录或可用动作已变化，请刷新后重新选择");
            var id = UUID.randomUUID();
            var expires = tx.fetchSingle("""
                    insert into nf_proposal(id,actor,identity_context,app_id,release,module_id,record_id,revision,action_name)
                    values(?,?,?::jsonb,?,?,?,?,?,?) returning expires_at::text
                    """, id, user.id(), platform.mapper.writeValueAsString(user), app, input.release, key,
                    input.record, input.revision, input.action).get(0, String.class);
            return new Proposal(id, expires, current, action);
        });
    }

    Row confirm(User user, UUID app, String key, UUID proposal) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var saved = tx.fetchOne("""
                    select release,record_id,revision,action_name from nf_proposal
                    where id=? and actor=? and identity_context=?::jsonb and app_id=? and module_id=?
                      and expires_at>clock_timestamp() for share
                    """, proposal, user.id(), platform.mapper.writeValueAsString(user), app, key);
            if (saved == null) throw new ResponseStatusException(CONFLICT, "提议已过期或身份不匹配，请重新生成");
            var cmd = new Command(proposal, saved.get(0, int.class), Operation.ACTION, saved.get(1, UUID.class),
                    saved.get(2, int.class), Map.of(), saved.get(3, String.class));
            return tx.transactionResult(command(user, app, key, cmd, Map.of()));
        });
    }

    BatchProposal propose(User user, UUID app, String key, BatchSuggestion input) {
        require(input != null && input.records != null && !input.records.isEmpty()
                && input.records.size() <= 20, "一次确认最多选择 20 条记录");
        require(input.records.stream().map(BatchItem::record).distinct().count() == input.records.size(),
                "不能重复选择同一记录");
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, input.release);
            var module = definition.module(key).project(user, definition);
            var action = module.actions().stream().filter(a -> a.aiExposed() && a.name().equals(input.action))
                    .findFirst().orElseThrow(() -> new ResponseStatusException(FORBIDDEN, "未向办理助手开放该动作"));
            var items = input.records.stream().sorted(java.util.Comparator.comparing(BatchItem::record)).toList();
            var ids = items.stream().map(BatchItem::record).toList();
            var stored = tx.select().from(tableFor(app, module)).where(scope(user, module).and(ID.in(ids)))
                    .orderBy(ID).forShare().fetch(row -> projected(module, row));
            require(stored.size() == items.size(), "部分记录不存在或不可见");
            var hydrated = hydrate(tx, app, definition, module, stored, user);
            var byId = hydrated.stream().collect(java.util.stream.Collectors.toMap(Row::id, java.util.function.Function.identity()));
            for (var item : items) {
                var row = byId.get(item.record);
                require(row != null && row.revision == item.revision && row.actions.contains(input.action),
                        "记录或可用动作已变化，请刷新后重新选择");
            }
            var group = UUID.randomUUID();
            String expires = null;
            for (var item : items) {
                var saved = tx.fetchSingle("""
                        insert into nf_proposal(id,group_id,actor,identity_context,app_id,release,module_id,
                                                record_id,revision,action_name,group_size)
                        values(?,?,?,?::jsonb,?,?,?,?,?,?,?) returning expires_at::text
                        """, UUID.randomUUID(), group, user.id(), platform.mapper.writeValueAsString(user),
                        app, input.release, key, item.record, item.revision, input.action, items.size());
                expires = saved.get(0, String.class);
            }
            return new BatchProposal(group, expires, hydrated, action);
        });
    }

    List<Row> confirm(User user, UUID app, String key, UUID group, boolean batch) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var saved = tx.fetch("""
                    select id,release,record_id,revision,action_name,group_size from nf_proposal
                    where group_id=? and actor=? and identity_context=?::jsonb and app_id=? and module_id=?
                      and expires_at>clock_timestamp() order by record_id for update
                    """, group, user.id(), platform.mapper.writeValueAsString(user), app, key);
            require(!saved.isEmpty(), "提议已过期、已完成或身份不匹配，请重新生成");
            require(saved.size() == saved.getFirst().get(5, int.class), "提议组不完整，请重新生成");
            var commands = saved.stream().map(r -> new Command(r.get(0, UUID.class),
                            r.get(1, int.class), Operation.ACTION, r.get(2, UUID.class), r.get(3, int.class),
                            Map.of(), r.get(4, String.class)))
                    .toList();
            var result = new ArrayList<Row>();
            for (var command : commands) result.add(tx.transactionResult(command(user, app, key, command, Map.of())));
            tx.execute("delete from nf_proposal where group_id=?", group);
            return result;
        });
    }

    List<Report.Row> report(User user, UUID app, String id, int release) {
        return report(user, app, id, release, null);
    }

    List<Report.Row> report(User user, UUID app, String id, int release, OffsetDateTime asOf) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            return Report.run(tx, active(tx, app, release).project(user), user, app, id, asOf);
        });
    }

    List<Row> reportSource(User user, UUID app, String id, int release, int metricIndex, Report.Group group,
                           OffsetDateTime asOf) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var projected = definition.project(user);
            var report = Report.visibleReport(projected, id);
            var metric = report.visibleMetric(metricIndex);
            var module = projected.module(metric.module());
            var where = report.sourceFilter(user, app, module, metric, asOf).and(Report.groupFilter(metric, group));
            var rows = tx.select().from(tableFor(app, module)).where(where).orderBy(ID).forShare()
                    .fetch(row -> projected(module, row));
            return hydrate(tx, app, definition, module, rows, user);
        });
    }

    List<Row> list(User user, UUID app, String key, int release) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            Definition definition = active(tx, app, release);
            Module module = definition.module(key).project(user, definition);
            var rows = tx.select().from(tableFor(app, module)).where(scope(user, module)).orderBy(ID).forShare()
                    .fetch(row -> projected(module, row));
            return hydrate(tx, app, definition, module, rows, user);
        });
    }

    List<Row> selected(User user, UUID app, String key, int release, List<UUID> ids) {
        require(ids != null && !ids.isEmpty() && ids.size() <= 100, "请选择 1 至 100 条记录");
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var module = definition.module(key).project(user, definition);
            var rows = tx.select().from(tableFor(app, module)).where(scope(user, module).and(ID.in(ids)))
                    .orderBy(ID).forShare().fetch(row -> projected(module, row));
            return hydrate(tx, app, definition, module, rows, user);
        });
    }

    record Lookup(String field, String text) {}

    List<Row> lookup(User user, UUID app, String key, int release, Lookup input) {
        require(input.text != null && !input.text.isBlank() && input.text.length() <= 300, "请输入最多 300 字的匹配内容");
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var module = definition.module(key).project(user, definition);
            var where = scope(user, module);
            Condition matching = falseCondition();
            var fields = input.field == null ? module.fields() : List.of(module.field(input.field));
            for (var f : fields) {
                var column = name("f_" + f.id());
                var value = switch (f.type()) {
                    case TEXT, CHOICE -> field(column, String.class);
                    case NUMBER -> field("trim_scale({0})::text", String.class, field(column));
                    case DATE -> field("to_char({0}, 'YYYY-MM-DD')", String.class, field(column));
                    default -> null;
                };
                if (value != null) matching = matching.or(value.eq(input.text));
                else require(input.field == null, "不支持此匹配字段");
            }
            var rows = tx.select().from(tableFor(app,module)).where(where.and(matching)).orderBy(ID)
                    .limit(101).forShare().fetch(row -> projected(module, row));
            require(rows.size() <= 100, "完全匹配超过 100 条，请使用更明确的标识或从列表办理");
            return hydrate(tx, app, definition, module, rows, user);
        });
    }

    private static org.jooq.Field<?> visibleColumn(User user, UUID app, Definition definition, Field f) {
        var column = field(name("f_" + f.id()), type(f));
        if (f.type() != Definition.Kind.REFERENCE) return column;
        var target = definition.module(f.target());
        var ref = field(name("f_" + f.id()), UUID.class);
        return when(ref.in(select(ID).from(tableFor(app, target)).where(scope(user, target))), ref);
    }

    private static Condition filtered(User user, UUID app, Definition definition, Module module, Filter filter) {
        var where = scope(user, module);
        if (Boolean.TRUE.equals(filter.assigned)) {
            where = where.and(row(val(app), val(module.id()), ID).in(assignedTasks(user)));
        }
        if (filter.report != null) {
            var report = Report.visibleReport(definition.project(user), filter.report);
            require(filter.metric != null, "请选择下钻指标");
            var metric = report.visibleMetric(filter.metric);
            require(module.id().equals(metric.module()), "指标来源与模块不符");
            where = where.and(report.sourceFilter(user, app, module, metric, filter.asOf))
                    .and(Report.groupFilter(metric, new Report.Group(filter.month, filter.key)));
        } else {
            require(filter.metric == null && filter.month == null && filter.key == null && filter.asOf == null,
                    "下钻筛选必须指定报表");
        }
        var state = filter.state;
        var search = filter.search;
        if (state != null && !state.isBlank()) {
            require(module.states().contains(state), "筛选状态不存在");
            where = where.and(STATE.eq(state));
        }
        if (search != null && !search.isBlank()) {
            String term = search.trim().toLowerCase(java.util.Locale.ROOT);
            Condition matching = falseCondition();
            for (var f : module.fields()) {
                if (f.type() == FILE || f.type() == DETAIL && f.total() == null) continue;
                matching = matching.or(lower(visibleColumn(user, app, definition, f).cast(String.class)).contains(term));
            }
            where = where.and(matching);
        }
        return where;
    }

    List<Summary> summary(User user, UUID app, String key, int release, String search, String state, String measure) {
        return summary(user, app, key, release, new Filter(search, state, false, null, null, null, null, null), measure);
    }

    List<Summary> summary(User user, UUID app, String key, int release, Filter filter, String measure) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var module = definition.module(key).project(user, definition);
            var where = filtered(user, app, definition, module, filter);
            org.jooq.Field<BigDecimal> total = inline((BigDecimal) null);
            if (measure != null && !measure.isBlank()) {
                var f = module.field(measure);
                require(f.type() == Definition.Kind.NUMBER || f.type() == Definition.Kind.FORMULA
                        || f.type() == Definition.Kind.DURATION || f.type() == DETAIL && f.total() != null,
                        "只能汇总数字、计算值或明细合计");
                total = sum(field(name("f_" + f.id()), BigDecimal.class));
            }
            return tx.select(STATE, count(), total).from(tableFor(app, module)).where(where).groupBy(STATE)
                    .fetch(r -> new Summary(r.value1(), r.value2(),
                            r.value3() == null ? null : r.value3().stripTrailingZeros().toPlainString()));
        });
    }

    Page page(User user, UUID app, String key, int release, String search, String state, int page, int size,
              String sort, boolean descending) {
        return page(user, app, key, release, new Filter(search, state, false, null, null, null, null, null),
                page, size, sort, descending);
    }

    Page page(User user, UUID app, String key, int release, Filter filter, int page, int size,
              String sort, boolean descending) {
        require(page >= 1 && size >= 1 && size <= 100, "分页须从第 1 页开始，每页最多 100 条");
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            Definition definition = active(tx, app, release);
            Module module = definition.module(key).project(user, definition);
            var table = tableFor(app, module);
            var where = filtered(user, app, definition, module, filter);
            org.jooq.Field<?> ordering = ID;
            if (sort != null && !sort.isBlank()) {
                if (sort.equals("revision")) ordering = REV;
                else {
                    var f = module.field(sort);
                    require(f.type() != FILE && (f.type() != DETAIL || f.total() != null),
                            "排序字段不存在或不可排序");
                    ordering = visibleColumn(user, app, definition, f);
                }
            }
            int total = tx.fetchCount(table, where);
            if ((page - 1L) * size >= total) return new Page(List.of(), total, page, size);
            var direction = descending ? ordering.desc() : ordering.asc();
            var order = ordering.equals(ID) ? List.of(direction) : List.of(direction, ID.asc());
            var rows = tx.select().from(table).where(where)
                    .orderBy(order).limit(size).offset((page - 1) * size).forShare()
                    .fetch(row -> projected(module, row));
            return new Page(hydrate(tx, app, definition, module, rows, user), total, page, size);
        });
    }

    record Choices(int release, String field, String column, Map<String, String> values, Map<String, String> line,
                   String search, int page, int size) {}

    /** 关联字段或明细关联列的可选记录：当前用户可见且满足可选条件。 */
    Page choices(User user, UUID app, String key, Choices query) {
        require(query != null && query.field != null && query.page >= 1 && query.size >= 1 && query.size <= 100,
                "分页须从第 1 页开始，每页最多 100 条");
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, query.release);
            var module = definition.module(key);
            require(module.project(user, definition).readable(user) || user.allows(module.writeRole()), "模块不可见");
            var field = module.field(query.field);
            require(field.visible(user), "字段无效或未授权");
            var detail = query.column == null ? null : field;
            var reference = detail == null ? field : detail.column(query.column);
            require(reference.type() == Definition.Kind.REFERENCE, "只有关联字段有可选记录");
            var target = definition.module(reference.target()).project(user, definition);
            if (!target.readable(user)) return new Page(List.of(), 0, query.page, query.size);
            var where = filtered(user, app, definition, target,
                    new Filter(query.search, null, false, null, null, null, null, null));
            var eval = new Evaluation(tx, app, definition, user);
            var roots = new LinkedHashMap<String, Expr.Values>();
            roots.put("doc", eval.values(module, null, module.states().getFirst(), filled(query.values), Map.of()));
            if (detail != null) roots.put("line", Expr.Values.line(detail, filled(query.line)));
            var table = tableFor(app, target);
            int total;
            List<UUID> slice;
            long offset = (query.page - 1L) * query.size;
            if (reference.filter() == null) {
                total = tx.fetchCount(table, where);
                slice = offset >= total ? List.of()
                        : tx.select(ID).from(table).where(where).orderBy(ID).limit(query.size).offset(offset).fetch(ID);
            } else {
                var full = definition.module(target.id());
                List<UUID> ids;
                try (var candidates = tx.select().from(table).where(where).orderBy(ID).fetchSize(500).fetchStream()) {
                    ids = candidates.filter(row -> eval.selectable(reference.filter(), eval.stored(full, row), roots))
                            .map(row -> row.get(ID)).toList();
                }
                total = ids.size();
                slice = offset >= total ? List.of()
                        : ids.subList((int) offset, (int) Math.min(total, offset + query.size));
            }
            var rows = tx.select().from(table).where(ID.in(slice)).orderBy(ID)
                    .fetch(row -> projected(target, row));
            return new Page(hydrate(tx, app, definition, target, rows, user), total, query.page, query.size);
        });
    }

    private static Map<String, String> filled(Map<String, String> values) {
        var result = new LinkedHashMap<String, String>();
        if (values != null) {
            values.forEach((k, v) -> {
                if (v != null && !v.isBlank()) result.put(k, v);
            });
        }
        return result;
    }

    int output(User user, UUID app, String key, int release, Filter filter, OutputRequest request) {
        require(request != null && request.kind != null && request.rows != null
                && !request.rows.isEmpty() && request.rows.size() <= 100, "请选择 1 至 100 条输出记录");
        require(user.equals(request.identity), "当前身份已变化，请重新打开应用");
        var revisions = new LinkedHashMap<UUID, Integer>();
        for (var item : request.rows) {
            require(item != null && item.record != null && revisions.put(item.record, item.revision) == null,
                    "输出记录无效或重复");
        }
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            Platform.confirmIdentity(tx, user);
            var definition = active(tx, app, release);
            var module = definition.module(key).project(user, definition);
            var where = filtered(user, app, definition, module, filter);
            var current = tx.select(ID, REV).from(tableFor(app, module)).where(where.and(ID.in(revisions.keySet())))
                    .orderBy(ID).forShare().fetchMap(ID, REV);
            require(current.equals(revisions), "记录或权限已变化，请刷新列表后重新操作");
            var selection = new ArrayList<String>();
            if (Boolean.TRUE.equals(filter.assigned)) selection.add("待我审批");
            if (filter.report != null) selection.add(filter.asOf == null ? "报表下钻" : "时点下钻");
            if (filter.search != null && !filter.search.isBlank()) selection.add("关键词");
            if (filter.state != null && !filter.state.isBlank()) selection.add("状态");
            tx.execute("""
                    insert into nf_access_audit(actor,department,role_name,event,app_id,release,module_id,resource,selection,record_ids)
                    values(?,?,?,?,?,?,?,?,?,?)
                    """, user.id(), user.department(), user.role(), request.kind.name(), app, release, key,
                    definition.name() + " / " + module.name(), selection.isEmpty() ? "当前记录" : String.join("、", selection),
                    current.keySet().toArray(UUID[]::new));
            return current.size();
        });
    }

    Attachments.Upload download(User user, UUID app, String key, int release, UUID id, String fieldId, UUID fileId) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var module = definition.module(key).project(user, definition);
            var visible = scope(user, module);
            if (module.fields().stream().noneMatch(f -> f.id().equals(fieldId) && f.type() == FILE)
                    || tx.selectOne().from(tableFor(app, module)).where(visible.and(ID.eq(id))).forShare().fetchOne() == null) {
                throw new ResponseStatusException(NOT_FOUND, "附件不存在或不可见");
            }
            var file = tx.fetchOne("""
                    select filename,content from nf_attachment where id=? and app_id=? and module_id=? and record_id=?
                    and field_id=? and replaced_at_revision is null
                    """, fileId, app, key, id, fieldId);
            if (file == null) throw new ResponseStatusException(NOT_FOUND, "附件不存在或不可见");
            return new Attachments.Upload(file.get(0, String.class), file.get(1, byte[].class));
        });
    }

    Approvals.Choices handoffChoices(User user, UUID app, String key, int release, UUID id) {
        user.requireAdmin();
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var definition = active(tx, app, release);
            var module = definition.module(key);
            var row = tx.select(DEPT).from(tableFor(app, module)).where(ID.eq(id)).forShare().fetchOne();
            if (row == null) throw new ResponseStatusException(NOT_FOUND, "记录不存在");
            return Approvals.choices(platform, tx, app, definition, module, id, row.value1());
        });
    }

    List<Event> history(User user, UUID app, String key, int release, UUID id) {
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            Definition definition = active(tx, app, release);
            Module module = definition.module(key).project(user, definition);
            if (!tx.fetchExists(tableFor(app, module), scope(user, module).and(ID.eq(id)))) {
                throw new ResponseStatusException(NOT_FOUND, "记录不存在或不可见");
            }
            var reminders = new LinkedHashMap<Integer, Definition.Reminder>();
            if (module.reminder() != null) {
                for (var r : tx.fetch("""
                        select version,definition from nf_release where app_id=? and version in
                        (select release from nf_history where app_id=? and module_id=? and record_id=?)
                        """, app, app, key, id)) {
                    int version = r.get(0, int.class);
                    var original = platform.mapper.readValue(r.get(1).toString(), Definition.class);
                    var previous = original.module(key).project(user, original);
                    if (previous.readable(user) && previous.reminder() != null
                            && module.reminder().date().equals(previous.reminder().date())) reminders.put(version, previous.reminder());
                }
            }
            var events = new ArrayList<>(tx.fetch("""
                    select u.login, h.operation, h.revision, h.release, coalesce(s.occurred_at,h.occurred_at)::text,
                           coalesce(p.source,case when a.reverses is null then a.supply_id else a.demand_id end::text) as source,
                           coalesce(p.destination,case when a.reverses is null then a.demand_id else a.supply_id end::text) as destination,
                           coalesce(p.amount,a.amount) as amount,coalesce(p.reverses,a.reverses) as reverses,p.line,
                           h.result->'values'->>?::text as original_date,h.result->>'state' as original_state,
                           coalesce(h.payload->>'channel', h.payload->'command'->>'channel') as channel,
                           case when ? then h.payload->'handoff' end as handoff,p.refund_due
                    from nf_history h join nf_user u on h.actor=u.id
                    left join nf_posting p using (app_id,module_id,record_id,revision)
                    left join nf_allocation a using (app_id,module_id,record_id,revision)
                    left join nf_stocktake s using (app_id,module_id,record_id,revision)
                    where h.app_id=? and h.module_id=? and h.record_id=?
                    union all
                    select '系统','自动回收 · 原持有人：' || u.login || ' · 规则 v' || rule_release,
                           revision,release,occurred_at::text,null,null,null,null,null,null,null,null,null,null
                    from nf_auto_release join nf_user u on former_holder=u.id
                    where app_id=? and module_id=? and record_id=? order by revision,line
                    """, module.reminder() == null ? null : module.reminder().date(), user.admin(), app, key, id, app, key, id).map(r -> {
                int version = r.get(3, int.class);
                var reminder = reminders.get(version);
                var date = r.get("original_date", String.class);
                var due = reminder != null && date != null && reminder.state().equals(r.get("original_state"))
                        ? reminder.due(LocalDate.parse(date)) : null;
                return new Event(r.get(0, String.class), r.get(1, String.class), r.get(2, int.class), version,
                        r.get(4, String.class), LedgerBook.entry(r), due, r.get("channel", String.class),
                        r.get("handoff") == null ? null : platform.mapper.readValue(r.get("handoff").toString(), Approvals.Handoff.class));
            }));
            events.addAll(Effects.history(tx, app, definition, user, key, id));
            events.sort(java.util.Comparator.comparingInt(Event::revision));
            return events;
        });
    }

    List<Row> batch(User user, UUID app, String key, List<Command> commands) {
        require(commands != null && !commands.isEmpty() && commands.size() <= 100, "每批只能导入 1 至 100 行");
        return platform.db.transactionResult(c -> {
            var result = new ArrayList<Row>();
            var ids = new java.util.HashSet<UUID>();
            for (var cmd : commands) {
                require(cmd != null && cmd.operation == Operation.CREATE && ids.add(cmd.requestId),
                        "批量操作仅支持请求号唯一的新建记录");
                try {
                    result.add(c.dsl().transactionResult(command(user, app, key, cmd, Map.of())));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("第 " + (result.size() + 1) + " 行：" + e.getMessage(), e);
                }
            }
            return result;
        });
    }

    Row execute(User user, UUID app, String key, Command cmd) {
        return execute(user, app, key, cmd, Map.of());
    }

    Row execute(User user, UUID app, String key, Command cmd, Map<String, List<Attachments.Upload>> uploads) {
        return platform.db.transactionResult(command(user, app, key, cmd, uploads));
    }

    private static Map<String, String> resolveReferences(DSLContext tx, User user, UUID app, Definition definition,
                                                         Module module, Map<String, String> values) {
        if (values.keySet().stream().noneMatch(key -> key.contains("."))) return values;
        var resolved = new LinkedHashMap<>(values);
        for (var key : values.keySet()) {
            int separator = key.indexOf('.');
            if (separator < 0) continue;
            var reference = module.field(key.substring(0, separator));
            require(reference.type() == Definition.Kind.REFERENCE && !resolved.containsKey(reference.id()),
                    reference.label() + "：请只指定一种关联方式");
            var target = definition.module(reference.target()).project(user, definition);
            var match = target.field(key.substring(separator + 1));
            require(match.type() == Definition.Kind.TEXT, "关联匹配仅支持单行文本");
            var text = resolved.remove(key);
            if (text == null || text.isBlank()) {
                resolved.put(reference.id(), null);
                continue;
            }
            var matches = tx.select(ID).from(tableFor(app, target)).where(scope(user, target))
                    .and(field(name("f_" + match.id()), String.class).eq((String) match.parse(text)))
                    .orderBy(ID).limit(2).forShare().fetch(ID);
            require(!matches.isEmpty(), reference.label() + "：未找到完全匹配的可见记录");
            require(matches.size() == 1, reference.label() + "：匹配到多条记录，请改用唯一编号或记录 UUID");
            resolved.put(reference.id(), matches.getFirst().toString());
        }
        return resolved;
    }

    static void recompute(DSLContext tx, UUID app, Module module, UUID id) {
        if (module.fields().stream().noneMatch(f -> f.formula() != null || f.dateSpan() != null || f.decision() != null)) {
            return;
        }
        var table = tableFor(app, module);
        var input = values(module.fields(), tx.select().from(table).where(ID.eq(id)).fetchSingle());
        module.compute(input);
        var calculated = new LinkedHashMap<org.jooq.Field<?>, Object>();
        for (var f : module.fields()) {
            if (f.formula() != null || f.dateSpan() != null) {
                calculated.put(field(name("f_" + f.id()), BigDecimal.class),
                        input.containsKey(f.id()) ? new BigDecimal(input.get(f.id())) : null);
            } else if (f.decision() != null) {
                calculated.put(field(name("f_" + f.id()), String.class), input.get(f.id()));
            }
        }
        tx.update(table).set(calculated).where(ID.eq(id)).execute();
    }

    static String nextNumber(DSLContext tx, UUID app, String module, Field field) {
        var next = tx.fetchSingle("""
                insert into nf_serial(app_id, module_id, field_id, day, value) values(?, ?, ?, current_date, 1)
                on conflict (app_id, module_id, field_id, day) do update set value=nf_serial.value+1
                returning to_char(day, 'YYYYMMDD'), value
                """, app, module, field.id());
        return field.numbering().prefix() + next.get(0, String.class) + "-"
                + String.format("%04d", next.get(1, Long.class));
    }

    /** 过账流水中标识来源单据：模块名加单号或首个公开文本字段。 */
    static String documentLabel(Module module, Record row) {
        var open = module.fields().stream().filter(f -> f.visibleRole().isEmpty()
                && f.type() == Definition.Kind.TEXT).toList();
        var caption = open.stream().filter(f -> f.numbering() != null).findFirst()
                .or(() -> open.stream().findFirst())
                .map(f -> row.get("f_" + f.id(), String.class)).orElse(null);
        return caption == null ? module.name() : module.name() + " " + caption;
    }

    private TransactionalCallable<Row> command(User user, UUID app, String key, Command cmd,
                                                Map<String, List<Attachments.Upload>> uploads) {
        require(cmd != null && cmd.requestId != null && cmd.operation != null && cmd.values != null, "请求号、操作和数据不能为空");
        boolean writing = cmd.operation == Operation.CREATE || cmd.operation == Operation.UPDATE;
        require(writing || cmd.values.isEmpty() && cmd.details.isEmpty() && uploads.isEmpty(), "办理时不能同时修改字段");
        require((cmd.operation == Operation.ACTION) == (cmd.action != null)
                && (cmd.operation == Operation.HANDOFF) == (cmd.handoff != null)
                && (cmd.operation == Operation.ACTION || cmd.operation == Operation.APPROVE || cmd.operation == Operation.POST_COUNT || cmd.amount == null)
                && (cmd.operation == Operation.REVERSE) == (cmd.reverses != null), "办理参数与操作不匹配");
        return c -> {
            var tx = c.dsl();
            var definition = active(tx, app, cmd.release);
            Module module = definition.module(key);
            var table = tableFor(app, module);
            Module projected = module.project(user, definition);
            var visibility = scope(user, projected);
            if ((writing || cmd.operation == Operation.DELETE) && !user.allows(module.writeRole())) {
                throw new ResponseStatusException(FORBIDDEN, "没有填报权限");
            }
            if (cmd.operation == Operation.REVERSE || cmd.operation == Operation.HANDOFF) user.requireAdmin();
            var metadata = Attachments.validate(projected, uploads);
            var payload = platform.mapper.writeValueAsString(metadata.isEmpty() ? cmd : Map.of("command", cmd, "files", metadata));
            var context = platform.mapper.writeValueAsString(user);
            tx.fetch("select pg_advisory_xact_lock(?)", cmd.requestId.getLeastSignificantBits());
            var prior = tx.fetchOne("""
                    select record_id, result, app_id=? and module_id=? and payload=?::jsonb as same, access_context=?::jsonb as authorized
                    from nf_history where actor=? and request_id=?
                    """, app, key, payload, context, user.id(), cmd.requestId);
            if (prior != null) {
                require(prior.get("same", Boolean.class), "同一请求号不能用于不同操作");
                if (!Boolean.TRUE.equals(prior.get("authorized", Boolean.class)) || cmd.operation != Operation.DELETE
                        && !tx.fetchExists(table, visibility.and(ID.eq(prior.get("record_id", UUID.class))))) {
                    throw new ResponseStatusException(FORBIDDEN, "记录已不可见");
                }
                return platform.mapper.readValue(prior.get("result").toString(), Row.class);
            }
            var changes = new LinkedHashMap<org.jooq.Field<?>, Object>();
            String state = module.states().getFirst();
            String operation;
            UUID id;
            Map<String, String> before = null;
            Definition.Action effected = null;
            var eval = new Evaluation(tx, app, definition, user);
            if (cmd.operation == Operation.CREATE) {
                require(cmd.id == null && cmd.revision == 0, "新建记录不能指定既有记录");
                id = UUID.randomUUID();
                changes.put(ID, id);
                changes.put(OWNER, user.id());
                changes.put(DEPT, user.department());
                operation = "新建";
            } else {
                id = cmd.id;
                var existing = tx.select().from(table).where(visibility.and(ID.eq(id))).forUpdate().fetchOne();
                if (existing == null) throw new ResponseStatusException(NOT_FOUND, "记录不存在或不可见");
                var current = projected(projected, existing);
                before = current.values;
                if (current.revision != cmd.revision) throw new ResponseStatusException(CONFLICT, "记录已变化，请刷新后再操作");
                boolean claiming = cmd.operation == Operation.CLAIM || cmd.operation == Operation.RELEASE;
                if (claiming || module.claim() != null) Claims.apply(tx, app, module, current, user, cmd.operation, cmd.release);
                if (cmd.operation == Operation.ACTION || writing) {
                    require(Approvals.load(tx, app, module, List.of(current), user).isEmpty(), "审批期间不能修改或执行其他动作");
                }
                if (cmd.operation == Operation.DELETE) {
                    var result = delete(tx, user, app, definition, module, projected, cmd, existing);
                    recordHistory(tx, user, app, key, cmd, result, "删除", payload, context);
                    return result;
                }
                if (cmd.operation == Operation.OPEN_COUNT || cmd.operation == Operation.POST_COUNT || cmd.operation == Operation.CANCEL_COUNT) {
                    var book = LedgerBook.stockBook(app, definition, module);
                    require(book != null, "此台账未启用盘点");
                    state = current.state;
                    operation = book.count(tx, user, existing, cmd);
                } else if (claiming) {
                    state = current.state;
                    operation = cmd.operation == Operation.CLAIM ? "领取" : "退回共享池";
                } else if (cmd.operation == Operation.ACTION) {
                    if (!current.actions.contains(cmd.action)
                            || permitted(eval, projected, current).stream().noneMatch(cmd.action::equals)) {
                        throw new ResponseStatusException(FORBIDDEN, "状态、权限或业务条件不允许此操作");
                    }
                    if (state.equals(current.state) && module.fields().stream().anyMatch(f -> f.decision() != null)) {
                        var snapshot = values(module.fields(), existing);
                        var revised = new LinkedHashMap<>(snapshot);
                        module.compute(revised);
                        require(snapshot.equals(revised), "判断表结果已变化，请先重新保存记录并核对结果");
                    }
                    var action = projected.actions().stream().filter(a -> a.name().equals(cmd.action)).findFirst().orElseThrow();
                    require(action.move() != null || cmd.amount == null, "此动作不需要数量");
                    state = action.move() == null ? action.to() : new LedgerBook(app, definition, module).move(tx, current, action, cmd.amount);
                    for (var change : action.transitions()) {
                        changes.put(field(name("f_" + change.field()), String.class), change.to());
                    }
                    for (var output : module.fields()) {
                        var snapshot = output.snapshot();
                        if (snapshot == null || !snapshot.action().equals(cmd.action) || existing.get("f_" + output.id()) != null) continue;
                        var value = switch (snapshot.source()) {
                            case "$actor" -> user.login();
                            case "$department" -> user.department();
                            default -> existing.get("f_" + snapshot.source());
                        };
                        require(value != null, output.label() + "：快照来源为空，请先补全记录");
                        changes.put(field(name("f_" + output.id()), type(output)), value);
                    }
                    if (module.allocation() != null) AllocationBook.apply(tx, app, definition, module, current, null);
                    if (action.approval() != null) {
                        if (module.ledger() != null) {
                            new LedgerBook(app, definition, module).reserve(tx, current, existing.get(DEPT));
                        }
                        Approvals.start(tx, app, module, current, cmd.release, user, existing.get(DEPT), action, eval);
                    }
                    operation = cmd.action;
                    if (action.approval() == null) {
                        effected = module.actions().stream().filter(a -> a.name().equals(cmd.action)).findFirst().orElseThrow();
                    }
                } else if (cmd.operation == Operation.HANDOFF) {
                    Approvals.handoff(platform, tx, app, definition, module, id, existing.get(DEPT), cmd.handoff);
                    state = current.state;
                    operation = "审批转交";
                } else if (cmd.operation == Operation.REVERSE) {
                    if (module.allocation() != null) {
                        AllocationBook.apply(tx, app, definition, module, current, cmd.reverses);
                    } else {
                        require(module.ledger() != null, "此模块不支持冲销");
                        state = new LedgerBook(app, definition, module).reverse(tx, current, cmd.reverses);
                    }
                    operation = "冲销";
                } else if (cmd.operation == Operation.UPDATE) {
                    require(state.equals(current.state), "仅初始状态允许修改数据");
                    require(!Effects.posted(tx, app, key, id), "本单已过账，请先撤销过账后再修改");
                    operation = "修改";
                } else {
                    var pending = tx.fetchOne("""
                            select action from nf_approval where app_id=? and module_id=? and record_id=? and outcome is null
                            """, app, key, id);
                    state = Approvals.decide(tx, app, module, current, user, cmd.operation, cmd.amount);
                    if (module.ledger() != null && !state.equals(current.state)) {
                        new LedgerBook(app, definition, module).settle(tx, current, cmd.operation == Operation.APPROVE, cmd.amount);
                    }
                    if (cmd.operation == Operation.APPROVE && !state.equals(current.state)) {
                        effected = approvedAction(module, pending == null ? null : pending.get(0, String.class),
                                current.state, state);
                    }
                    operation = switch (cmd.operation) {
                        case APPROVE -> cmd.amount == null ? "审批通过" : "审批通过 · 核准 " + cmd.amount + " " + module.ledger().unit();
                        case REJECT -> "审批退回";
                        case WITHDRAW -> "撤回申请";
                        default -> throw new IllegalArgumentException("不支持的办理操作");
                    };
                }
            }
            var filtered = new ArrayList<Field>();
            if (writing) {
                // Resolve only after checking the original request so a retry cannot bind to a renamed record.
                var inputs = cmd.operation == Operation.CREATE
                        ? resolveReferences(tx, user, app, definition, projected, cmd.values) : cmd.values;
                LedgerBook.checkOpening(tx, app, definition, module, id, inputs, before);
                var supplied = new LinkedHashMap<String, String>();
                inputs.forEach((k, v) -> {
                    if (v != null && !v.isBlank()) supplied.put(k, v);
                });
                for (String field : inputs.keySet()) {
                    var f = projected.field(field);
                    require(f.snapshot() == null, "不能直接修改动作快照");
                    require(f.type() != Definition.Kind.STATE, "受控状态只能通过动作修改");
                    require(f.type() != DETAIL && f.formula() == null && f.dateSpan() == null && f.decision() == null,
                            "不能直接修改合计、公式、日期区间或判断结果");
                }
                for (String field : cmd.details.keySet()) {
                    var f = module.field(field);
                    require(f.visible(user) && f.type() == DETAIL, "明细字段无效或未授权");
                }
                for (Field f : module.fields()) {
                    if (f.numbering() != null) {
                        var input = inputs.get(f.id());
                        if (input != null && input.isBlank()) input = null;
                        if (cmd.operation == Operation.CREATE) {
                            require(input == null, f.label() + "由系统自动编号，无需填写");
                            changes.put(field(name("f_" + f.id()), String.class), nextNumber(tx, app, key, f));
                        } else require(!inputs.containsKey(f.id()) || java.util.Objects.equals(input, before.get(f.id())),
                                f.label() + "由系统自动编号，不能修改");
                        continue;
                    }
                    boolean defaulted = cmd.operation == Operation.CREATE && f.initial() != null
                            && !supplied.containsKey(f.id());
                    if (!defaulted && !projected.fields().contains(f)) {
                        require(cmd.operation != Operation.CREATE || !f.required(), "存在无权填写的必填字段");
                        continue;
                    }
                    if (f.type() == DETAIL || f.type() == FILE || f.type() == Definition.Kind.STATE
                            || f.formula() != null || f.dateSpan() != null || f.decision() != null || f.snapshot() != null) continue;
                    if (cmd.operation == Operation.UPDATE && !inputs.containsKey(f.id())) continue;
                    var input = inputs.get(f.id());
                    if (defaulted) {
                        input = eval.initial(module, f, supplied);
                        if (input != null) supplied.put(f.id(), input);
                    }
                    Object value = f.parse(input);
                    if (f.filter() != null && value != null) filtered.add(f);
                    if (cmd.operation == Operation.UPDATE && definition.maintained(key, f.id())) {
                        var old = before.get(f.id());
                        require(value == null ? old == null
                                        : old != null && ((BigDecimal) value).compareTo(new BigDecimal(old)) == 0,
                                f.label() + "由业务动作自动维护，不能直接修改");
                    }
                    if (cmd.operation == Operation.UPDATE && module.balance() != null
                            && module.balance().keys().contains(f.id())) {
                        var old = before.get(f.id());
                        // 空键允许补填（升级前的旧记录）；有流水后改键等于无凭据地搬走库存。
                        require(old == null || old.equals(String.valueOf(value)) || !Effects.received(tx, app, key, id),
                                f.label() + "是余额键，本记录已有过账流水，不能修改");
                    }
                    if (value instanceof UUID target) {
                        var linked = definition.module(f.target());
                        require(tx.fetchExists(tableFor(app, linked),
                                        defaulted ? ID.eq(target) : scope(user, linked).and(ID.eq(target))),
                                f.label() + "不存在或不可见");
                        if (module.ledger() != null && module.scope() == Definition.Scope.DEPARTMENT
                                && f.id().equals(module.ledger().resource())) {
                            String department = cmd.operation == Operation.CREATE ? user.department()
                                    : tx.select(DEPT).from(table).where(ID.eq(id)).fetchSingle(DEPT);
                            require(tx.fetchExists(tableFor(app, linked), ID.eq(target).and(DEPT.eq(department))),
                                    "额度台账和申请的负责部门不一致");
                        }
                    }
                    changes.put(field(name("f_" + f.id()), type(f)), value);
                }
            }
            changes.put(STATE, state);
            changes.put(REV, cmd.revision + 1);
            try {
                if (cmd.operation == Operation.CREATE) tx.insertInto(table).set(changes).execute();
                else tx.update(table).set(changes).where(ID.eq(id)).execute();
            } catch (IntegrityConstraintViolationException e) {
                if (module.balance() == null || !"23505".equals(e.sqlState())) throw e;
                throw new IllegalArgumentException(module.name() + "：相同" + String.join("、", module.balance().keys()
                        .stream().map(k -> module.field(k).label()).toList()) + "的记录已存在");
            }
            var headerChanges = new HashSet<String>();
            if (writing) {
                if (before != null) {
                    var saved = values(module.fields(), tx.select().from(table).where(ID.eq(id)).fetchSingle());
                    for (var f : module.fields()) {
                        if (!Objects.equals(before.get(f.id()), saved.get(f.id()))) headerChanges.add(f.id());
                    }
                }
                Attachments.replace(tx, app, projected, id, cmd, uploads, metadata);
                for (var f : projected.fields()) {
                    if (f.type() != DETAIL) continue;
                    if (cmd.operation == Operation.UPDATE && !cmd.details.containsKey(f.id())) continue;
                    var lines = cmd.details.getOrDefault(f.id(), List.of());
                    var total = DetailLines.replace(tx, app, definition, module, f, id, lines, user, headerChanges);
                    if (f.total() != null) {
                        tx.update(table).set(field(name("f_" + f.id()), BigDecimal.class), total).where(ID.eq(id)).execute();
                    }
                }
                recompute(tx, app, module, id);
            }
            eval.forget();
            if (!filtered.isEmpty()) {
                var row = tx.select().from(table).where(ID.eq(id)).fetchSingle();
                var header = eval.stored(module, row);
                for (var f : filtered) {
                    // 未改动的引用不复验，避免候选记录后来作废导致历史单据无法编辑。
                    if (before != null && !headerChanges.contains(f.id())
                            && Expr.parse(f.filter()).references("doc").stream().noneMatch(headerChanges::contains)) {
                        continue;
                    }
                    var target = row.get("f_" + f.id(), UUID.class);
                    require(eval.selectable(f.filter(), eval.load(f.target(), target), Map.of("doc", header)),
                            f.label() + "不符合可选条件");
                }
            }
            if (effected != null && !effected.effects().isEmpty()) {
                var label = documentLabel(module, tx.select().from(table).where(ID.eq(id)).fetchSingle());
                Effects.apply(tx, platform.mapper, app, definition, module, effected, id, cmd.revision + 1,
                        cmd.release, user, label);
            }
            if (writing || cmd.operation == Operation.ACTION || cmd.operation == Operation.APPROVE) {
                eval.forget();
                eval.check(module, id);
            }
            var stored = tx.select().from(table).where(ID.eq(id)).fetchSingle();
            var reminder = module.reminder();
            if (writing && reminder != null && reminder.calendar() != null) {
                var day = stored.get("f_" + reminder.date(), LocalDate.class);
                if (day != null) reminder.due(day);
            }
            Row saved = projected(projected, stored);
            if (writing || cmd.operation == Operation.ACTION) AllocationBook.checkWrite(tx, app, definition, module, before, saved);
            Row result = hydrate(tx, app, definition, projected, List.of(saved), user).getFirst();
            if (cmd.operation == Operation.ACTION) Claims.activity(tx, app, projected, result, user, cmd.action);
            recordHistory(tx, user, app, key, cmd, result, operation, payload, context);
            return result;
        };
    }

    /** 优先按发起审批的动作名取动作；发布后改名时仅在状态唯一匹配时沿用。 */
    private static Definition.Action approvedAction(Module module, String name, String waiting, String approved) {
        var named = module.actions().stream().filter(a -> a.approval() != null && a.name().equals(name)).findFirst();
        if (named.isPresent()) return named.get();
        var matches = module.actions().stream().filter(a -> a.approval() != null && a.to().equals(waiting)
                && a.approval().approved().equals(approved)).toList();
        require(matches.size() <= 1 || matches.stream().allMatch(a -> a.effects().isEmpty()),
                "发起审批的动作已不存在，无法确定要执行的效果，请退回后重新提交");
        return matches.isEmpty() ? null : matches.getFirst();
    }

    private void recordHistory(DSLContext tx, User user, UUID app, String key, Command cmd, Row result,
                               String operation, String payload, String context) {
        tx.execute("""
                insert into nf_history(actor, request_id, app_id, release, module_id, record_id, revision, operation, payload, result,access_context)
                values(?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb)
                """, user.id(), cmd.requestId, app, cmd.release, key, result.id, result.revision, operation, payload,
                platform.mapper.writeValueAsString(result), context);
    }
}
