package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Definition.Move;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;
import static org.springframework.http.HttpStatus.FORBIDDEN;

final class LedgerBook {
    record Entry(String source, String destination, String amount, Integer reverses, String refundDue) {
        Entry(String source, String destination, String amount, Integer reverses) {
            this(source, destination, amount, reverses, null);
        }
    }
    record Position(Map<String, String> balances, Integer reversible, String refundDue) {}
    record Stock(String unit, String available, boolean allowed, String cutoff, String book) {}

    private final UUID app;
    private final Module module;
    private final Module resource;
    private final Definition.Ledger ledger;
    private final String pool;

    LedgerBook(UUID app, Definition definition, Module module) {
        this.app = app;
        this.module = module;
        ledger = module.ledger();
        resource = definition.module(module.field(ledger.resource()).target());
        pool = ledger.accounts().getFirst();
    }

    static LedgerBook stockBook(UUID app, Definition definition, Module resource) {
        for (var m : definition.modules()) {
            var ledger = m.ledger();
            if (ledger != null && ledger.stocktakeRole() != null && m.field(ledger.resource()).target().equals(resource.id())) {
                return new LedgerBook(app, definition, m);
            }
        }
        return null;
    }

    static void checkOpening(DSLContext tx, UUID app, Definition definition, Module resource, UUID id,
                             Map<String, String> input, Map<String, String> previous) {
        for (var m : definition.modules()) {
            var ledger = m.ledger();
            if (ledger == null || !m.field(ledger.resource()).target().equals(resource.id())) continue;
            var year = ledger.reservation() == null ? null : ledger.reservation().year();
            for (var key : new String[]{ledger.opening(), year}) {
                if (key == null || previous != null && !input.containsKey(key)) continue;
                var value = (BigDecimal) resource.field(key).parse(input.get(key));
                if (key.equals(year)) {
                    require(value.stripTrailingZeros().scale() <= 0 && value.compareTo(BigDecimal.valueOf(1000)) >= 0
                            && value.compareTo(BigDecimal.valueOf(9999)) <= 0, "额度年度须为四位整数");
                } else require(value.signum() >= 0, "期初量不能为负数");
                if (previous != null && value.compareTo(new BigDecimal(previous.get(key))) != 0) {
                    require(tx.fetchOne("select 1 from nf_posting where app_id=? and module_id=? and resource_id=? limit 1",
                            app, m.id(), id) == null, "已有流水，不能改动期初量或年度");
                    require(tx.fetchOne("select 1 from nf_stocktake where app_id=? and module_id=? and record_id=? limit 1",
                            app, resource.id(), id) == null, "已有盘点，不能改动期初量");
                }
            }
        }
    }

    private UUID resourceId(Records.Row row) {
        return UUID.fromString(row.values().get(ledger.resource()));
    }

    private Record lockResource(DSLContext tx, UUID resourceId) {
        return tx.select().from(Records.tableFor(app, resource))
                .where(field(name("id"), UUID.class).eq(resourceId)).forUpdate().fetchSingle();
    }

    private Map<UUID, BigDecimal> sharedBalances(DSLContext tx, List<UUID> ids) {
        var id = field(name("id"), UUID.class);
        var opening = field(name("f_" + ledger.opening()), BigDecimal.class);
        var balances = tx.select(id, opening).from(Records.tableFor(app, resource)).where(id.in(ids))
                .orderBy(id).forShare().fetchMap(id, opening);
        var key = field(name("resource_id"), UUID.class);
        var movement = field("case when source={0} then -amount when destination={0} then amount else 0 end", BigDecimal.class, val(pool));
        for (var row : tx.select(key, sum(movement)).from(table(name("nf_posting")))
                .where(field(name("app_id"), UUID.class).eq(app)).and(field(name("module_id"), String.class).eq(module.id()))
                .and(key.in(ids)).groupBy(key).fetch()) {
            balances.merge(row.value1(), row.value2(), BigDecimal::add);
        }
        if (ledger.stocktakeRole() != null) {
            var record = field(name("record_id"), UUID.class);
            var delta = field(name("delta"), BigDecimal.class);
            for (var row : tx.select(record, sum(delta)).from(table(name("nf_stocktake")))
                    .where(field(name("app_id"), UUID.class).eq(app)).and(field(name("module_id"), String.class).eq(resource.id()))
                    .and(record.in(ids)).and(delta.isNotNull()).groupBy(record).fetch()) {
                balances.merge(row.value1(), row.value2(), BigDecimal::add);
            }
        }
        return balances;
    }

    private BigDecimal available(DSLContext tx, Record locked) {
        var id = locked.get("id", UUID.class);
        return sharedBalances(tx, List.of(id)).get(id);
    }

    private Map<UUID, Record> openCounts(DSLContext tx, List<UUID> ids) {
        var record = field(name("record_id"), UUID.class);
        return tx.select().from(table(name("nf_stocktake")).as("s"))
                .where(field(name("app_id"), UUID.class).eq(app)).and(field(name("module_id"), String.class).eq(resource.id()))
                .and(record.in(ids)).and("s.closes is null and not exists (select 1 from nf_stocktake c where " +
                        "(c.app_id,c.module_id,c.record_id,c.closes)=(s.app_id,s.module_id,s.record_id,s.revision))")
                .fetchMap(record);
    }

    Map<UUID, Stock> stock(DSLContext tx, List<Records.Row> rows, Platform.User user) {
        var ids = rows.stream().map(Records.Row::id).toList();
        var balances = sharedBalances(tx, ids);
        var open = openCounts(tx, ids);
        var result = new HashMap<UUID, Stock>();
        for (var id : ids) {
            var count = open.get(id);
            result.put(id, new Stock(ledger.unit(), decimal(balances.get(id)), user.allows(ledger.stocktakeRole()),
                    count == null ? null : count.get("occurred_at", java.time.OffsetDateTime.class).toString(),
                    count == null ? null : decimal(count.get("book", BigDecimal.class))));
        }
        return result;
    }

    String count(DSLContext tx, Platform.User user, Record locked, Records.Command cmd) {
        if (!user.allows(ledger.stocktakeRole())) throw new ResponseStatusException(FORBIDDEN, "没有盘点权限");
        var id = cmd.id();
        var open = openCounts(tx, List.of(id)).get(id);
        var balance = available(tx, locked);
        if (cmd.operation() == Records.Operation.OPEN_COUNT) {
            require(open == null, "已有进行中的盘点");
            tx.execute("insert into nf_stocktake(app_id,module_id,record_id,revision,book) values(?,?,?,?,?)",
                    app, resource.id(), id, cmd.revision() + 1, balance);
            return "开始盘点 · 截止账面 " + decimal(balance) + " " + ledger.unit();
        }
        require(open != null, "没有进行中的盘点");
        BigDecimal delta = null;
        String operation = "取消盘点";
        if (cmd.operation() == Records.Operation.POST_COUNT) {
            require(cmd.amount() != null && cmd.amount().matches("\\d{1,18}(\\.\\d{1,6})?"), "实盘量须为非负数，最多 6 位小数");
            var actual = new BigDecimal(cmd.amount());
            delta = actual.subtract(open.get("book", BigDecimal.class));
            require(balance.add(delta).signum() >= 0, "盘点差异会使当前余额为负，请核对截止后的流水");
            operation = "盘点入账 · 实盘 " + decimal(actual) + " · 差异 " + decimal(delta) + " " + ledger.unit();
        }
        tx.execute("insert into nf_stocktake(app_id,module_id,record_id,revision,closes,delta) values(?,?,?,?,?,?)",
                app, resource.id(), id, cmd.revision() + 1, open.get("revision"), delta);
        return operation;
    }

    private BigDecimal local(DSLContext tx, UUID id, String account) {
        return tx.fetchOne("""
                select coalesce(sum(case when source=? then -amount when destination=? then amount else 0 end),0)
                from nf_posting where app_id=? and module_id=? and record_id=?
                """, account, account, app, module.id(), id).get(0, BigDecimal.class);
    }

    private record Movement(String detail, UUID line, BigDecimal amount) {}

    private List<Movement> movements(DSLContext tx, Records.Row row, String account, BigDecimal requested) {
        var binding = module.field(ledger.quantity());
        if (binding.type() != Definition.Kind.DETAIL) {
            return List.of(new Movement(null, null, requested));
        }
        // An outstanding pre-V17 balance has no per-line attribution. Keep it on that basis.
        if (!account.equals(pool) && tx.fetchOne("""
                select 1 from nf_posting where app_id=? and module_id=? and record_id=? and line_id is null
                having sum(case when destination=? then amount when source=? then -amount else 0 end) > 0
                """, app, module.id(), row.id(), account, account) != null) {
            return List.of(new Movement(null, null, requested));
        }
        var available = account.equals(pool) ? Map.<UUID, BigDecimal>of() :
                tx.select(field(name("line_id"), UUID.class),
                        sum(field("case when source={0} then -amount when destination={0} then amount else 0 end",
                                BigDecimal.class, val(account), val(account))))
                        .from(table(name("nf_posting")))
                        .where(field(name("app_id"), UUID.class).eq(app))
                        .and(field(name("module_id"), String.class).eq(module.id()))
                        .and(field(name("record_id"), UUID.class).eq(row.id()))
                        .and(field(name("detail_id"), String.class).eq(binding.id()))
                        .groupBy(field(name("line_id"), UUID.class))
                        .fetchMap(field(name("line_id"), UUID.class),
                                sum(field("case when source={0} then -amount when destination={0} then amount else 0 end",
                                        BigDecimal.class, val(account), val(account))));
        var result = new java.util.ArrayList<Movement>();
        var remaining = requested;
        for (var line : DetailLines.amounts(tx, app, module, binding, row.id())) {
            var balance = account.equals(pool) ? line.amount() : available.getOrDefault(line.id(), BigDecimal.ZERO);
            require(line.amount() != null && line.amount().signum() > 0 && balance.signum() >= 0, "明细数量须为正数");
            var take = remaining.min(balance);
            if (take.signum() > 0) {
                result.add(new Movement(binding.id(), line.id(), take));
                remaining = remaining.subtract(take);
            }
        }
        require(remaining.signum() == 0, "明细行余额不足，无法原子办理");
        return List.copyOf(result);
    }

    private void append(DSLContext tx, Records.Row row, String from, String to, Movement movement,
                        Integer reverses, int line) {
        append(tx, row, from, to, movement, reverses, line, null);
    }

    private void append(DSLContext tx, Records.Row row, String from, String to, Movement movement,
                        Integer reverses, int line, BigDecimal refundDue) {
        tx.execute("""
                insert into nf_posting(app_id,module_id,record_id,revision,resource_id,source,destination,amount,
                                       previous_state,reverses,line,detail_id,line_id,refund_due)
                values(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, app, module.id(), row.id(), row.revision() + 1, resourceId(row), from, to, movement.amount(),
                row.state(), reverses, line, movement.detail(), movement.line(), refundDue);
    }

    private void appendAll(DSLContext tx, Records.Row row, String from, String to, BigDecimal amount,
                           Integer reverses) {
        int line = 0;
        for (var movement : movements(tx, row, from, amount)) append(tx, row, from, to, movement, reverses, ++line);
    }

    String move(DSLContext tx, Records.Row row, Definition.Action action, String input) {
        Move move = action.move();
        var shared = available(tx, lockResource(tx, resourceId(row)));
        boolean first = pool.equals(move.from());
        var balance = first ? shared : local(tx, row.id(), move.from());
        BigDecimal amount;
        if (move.partial()) {
            require(input != null && input.matches("\\d{1,18}(\\.\\d{1,6})?"), "请填写正数，最多 6 位小数");
            amount = new BigDecimal(input);
        } else {
            require(input == null, "此动作不能指定办理数量");
            amount = first ? new BigDecimal(row.values().get(ledger.quantity())) : balance;
        }
        require(amount.signum() > 0 && amount.compareTo(balance) <= 0,
                move.from() + "余额为 " + decimal(balance) + " " + ledger.unit() + "，办理量须为正且不能超额");
        if (ledger.refund() == null) appendAll(tx, row, move.from(), move.to(), amount, null);
        else {
            var due = ledger.refund().due(row.values(), ledger.quantity(), balance, first ? null : amount);
            append(tx, row, move.from(), move.to(), new Movement(null, null, amount), null, 1, due);
        }
        return !first && amount.compareTo(balance) < 0 ? row.state() : action.to();
    }

    void reserve(DSLContext tx, Records.Row row, String department) {
        var locked = lockResource(tx, resourceId(row));
        require(module.scope() != Definition.Scope.DEPARTMENT || department.equals(locked.get("department")),
                "额度台账和申请的负责部门不一致");
        var rule = ledger.reservation();
        if (rule.date() != null) {
            int year = java.time.LocalDate.parse(row.values().get(rule.date())).getYear();
            require(locked.get("f_" + rule.year(), BigDecimal.class).compareTo(BigDecimal.valueOf(year)) == 0,
                    "额度年度须与业务发生日期一致：" + year);
        }
        var amount = new BigDecimal(row.values().get(ledger.quantity()));
        var remaining = available(tx, locked);
        require(amount.signum() > 0 && amount.compareTo(remaining) <= 0,
                "申请量须为正数且不能超过可用额度 " + decimal(remaining) + " " + ledger.unit());
        appendAll(tx, row, pool, ledger.accounts().get(1), amount, null);
    }

    void settle(DSLContext tx, Records.Row row, boolean approved, String input) {
        lockResource(tx, resourceId(row));
        var frozen = ledger.accounts().get(1);
        var amount = local(tx, row.id(), frozen);
        require(amount.signum() > 0 && amount.compareTo(new BigDecimal(row.values().get(ledger.quantity()))) == 0,
                "冻结余额与申请量不一致，不能结算");
        var used = !approved ? BigDecimal.ZERO : input == null ? amount : new BigDecimal(input);
        require(used.signum() >= 0 && used.compareTo(amount) <= 0, "核准量超出冻结范围");
        var movements = movements(tx, row, frozen, amount);
        var pending = used;
        int line = 0;
        for (var movement : movements) {
            var consumed = pending.min(movement.amount());
            if (consumed.signum() > 0) {
                append(tx, row, frozen, ledger.accounts().get(2),
                        new Movement(movement.detail(), movement.line(), consumed), null, ++line);
                pending = pending.subtract(consumed);
            }
            var released = movement.amount().subtract(consumed);
            if (released.signum() > 0) {
                append(tx, row, frozen, pool,
                        new Movement(movement.detail(), movement.line(), released), null, ++line);
            }
        }
    }

    String reverse(DSLContext tx, Records.Row row, int revision) {
        require(ledger.reservation() == null, "审批占用不能单独冲销");
        require(ledger.refund() == null, "销售退货须按原票登记，不能直接冲销");
        BigDecimal shared = available(tx, lockResource(tx, resourceId(row)));
        var latest = tx.fetchOne("""
                select max(p.revision) from nf_posting p where app_id=? and module_id=? and record_id=?
                and reverses is null and not exists (select 1 from nf_posting r
                    where r.app_id=p.app_id and r.module_id=p.module_id and r.record_id=p.record_id
                      and r.reverses=p.revision and r.line=p.line)
                """, app, module.id(), row.id()).get(0, Integer.class);
        require(latest != null, "没有可冲销的流水");
        var originals = tx.fetch("""
                select * from nf_posting where app_id=? and module_id=? and record_id=? and revision=?
                order by line
                """, app, module.id(), row.id(), latest);
        require(!originals.isEmpty() && latest == revision, "只能冲销本单最近一笔未冲销的流水");
        var sharedRequired = originals.stream()
                .filter(original -> pool.equals(original.get("destination", String.class)))
                .map(original -> original.get("amount", BigDecimal.class))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        require(sharedRequired.compareTo(shared) <= 0, "共享余额已被占用，无法冲销全部明细");
        for (var original : originals) {
            String from = original.get("destination", String.class);
            var amount = original.get("amount", BigDecimal.class);
            if (!pool.equals(from)) {
                require(localLine(tx, row.id(), from, original.get("detail_id", String.class),
                        original.get("line_id", UUID.class)).compareTo(amount) >= 0,
                        "余额已被占用，无法冲销");
            }
        }
        for (var original : originals) {
            append(tx, row, original.get("destination", String.class), original.get("source", String.class),
                    new Movement(original.get("detail_id", String.class), original.get("line_id", UUID.class),
                            original.get("amount", BigDecimal.class)),
                    revision, original.get("line", int.class));
        }
        return originals.getFirst().get("previous_state", String.class);
    }

    private BigDecimal localLine(DSLContext tx, UUID id, String account, String detail, UUID line) {
        if (line == null) return local(tx, id, account);
        return tx.fetchOne("""
                select coalesce(sum(case when source=? then -amount when destination=? then amount else 0 end),0)
                from nf_posting where app_id=? and module_id=? and record_id=? and detail_id=? and line_id=?
                """, account, account, app, module.id(), id, detail, line).get(0, BigDecimal.class);
    }

    Map<UUID, Position> load(DSLContext tx, List<Records.Row> rows, boolean admin) {
        var ids = rows.stream().map(this::resourceId).distinct().toList();
        var shared = sharedBalances(tx, ids);
        var local = new HashMap<UUID, Map<String, BigDecimal>>();
        var active = new HashMap<UUID, java.util.Deque<Integer>>();
        var refunds = new HashMap<UUID, BigDecimal>();
        for (var p : tx.select().from(table(name("nf_posting"))).where(field(name("app_id"), UUID.class).eq(app))
                .and(field(name("module_id"), String.class).eq(module.id()))
                .and(field(name("record_id"), UUID.class).in(rows.stream().map(Records.Row::id).toList()))
                .orderBy(field(name("revision"))).fetch()) {
            var recordId = p.get("record_id", UUID.class);
            var due = p.get("refund_due", BigDecimal.class);
            if (due != null) refunds.merge(recordId, due, BigDecimal::add);
            var values = local.computeIfAbsent(recordId, unused -> new HashMap<>());
            var amount = p.get("amount", BigDecimal.class);
            String from = p.get("source", String.class), to = p.get("destination", String.class);
            if (!pool.equals(from)) values.merge(from, amount.negate(), BigDecimal::add);
            if (!pool.equals(to)) values.merge(to, amount, BigDecimal::add);
            var stack = active.computeIfAbsent(recordId, unused -> new java.util.ArrayDeque<>());
            if (p.get("reverses") == null) stack.push(p.get("revision", Integer.class));
            else stack.pop();
        }
        var result = new HashMap<UUID, Position>();
        for (var row : rows) {
            var values = local.getOrDefault(row.id(), Map.of());
            var balances = new LinkedHashMap<String, String>();
            for (var account : ledger.accounts()) {
                balances.put(account, decimal(pool.equals(account) ? shared.get(resourceId(row))
                        : values.getOrDefault(account, BigDecimal.ZERO)));
            }
            var stack = active.get(row.id());
            result.put(row.id(), new Position(balances, admin && ledger.reservation() == null
                    && ledger.refund() == null && stack != null ? stack.peek() : null,
                    refunds.containsKey(row.id()) ? decimal(refunds.get(row.id())) : null));
        }
        return result;
    }

    static Entry entry(Record record) {
        if (record.get("amount") == null) return null;
        var due = record.get("refund_due", BigDecimal.class);
        return new Entry(record.get("source", String.class), record.get("destination", String.class),
                decimal(record.get("amount", BigDecimal.class)), record.get("reverses", Integer.class),
                due == null ? null : decimal(due));
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
