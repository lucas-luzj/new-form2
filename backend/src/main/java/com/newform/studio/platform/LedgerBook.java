package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Definition.Move;
import org.jooq.DSLContext;
import org.jooq.Record;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class LedgerBook {
    record Entry(String source, String destination, String amount, Integer reverses) {}
    record Position(Map<String, String> balances, Integer reversible) {}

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

    private BigDecimal available(DSLContext tx, Record locked) {
        var initial = locked.get("f_" + ledger.opening(), BigDecimal.class);
        var delta = tx.fetchOne("""
                select coalesce(sum(case when source=? then -amount when destination=? then amount else 0 end),0)
                from nf_posting where app_id=? and module_id=? and resource_id=?
                """, pool, pool, app, module.id(), locked.get("id")).get(0, BigDecimal.class);
        return initial.add(delta);
    }

    private BigDecimal local(DSLContext tx, UUID id, String account) {
        return tx.fetchOne("""
                select coalesce(sum(case when source=? then -amount when destination=? then amount else 0 end),0)
                from nf_posting where app_id=? and module_id=? and record_id=?
                """, account, account, app, module.id(), id).get(0, BigDecimal.class);
    }

    private void append(DSLContext tx, Records.Row row, String from, String to, BigDecimal amount, Integer reverses) {
        append(tx, row, from, to, amount, reverses, 1);
    }

    private void append(DSLContext tx, Records.Row row, String from, String to, BigDecimal amount, Integer reverses, int line) {
        tx.execute("""
                insert into nf_posting(app_id,module_id,record_id,revision,resource_id,source,destination,amount,previous_state,reverses,line)
                values(?,?,?,?,?,?,?,?,?,?,?)
                """, app, module.id(), row.id(), row.revision() + 1, resourceId(row), from, to, amount, row.state(), reverses, line);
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
        append(tx, row, move.from(), move.to(), amount, null);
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
        append(tx, row, pool, ledger.accounts().get(1), amount, null);
    }

    void settle(DSLContext tx, Records.Row row, boolean approved, String input) {
        lockResource(tx, resourceId(row));
        var frozen = ledger.accounts().get(1);
        var amount = local(tx, row.id(), frozen);
        require(amount.signum() > 0 && amount.compareTo(new BigDecimal(row.values().get(ledger.quantity()))) == 0,
                "冻结余额与申请量不一致，不能结算");
        var used = !approved ? BigDecimal.ZERO : input == null ? amount : new BigDecimal(input);
        require(used.signum() >= 0 && used.compareTo(amount) <= 0, "核准量超出冻结范围");
        if (used.signum() > 0) append(tx, row, frozen, ledger.accounts().get(2), used, null);
        var released = amount.subtract(used);
        if (released.signum() > 0) append(tx, row, frozen, pool, released, null, used.signum() > 0 ? 2 : 1);
    }

    String reverse(DSLContext tx, Records.Row row, int revision) {
        require(ledger.reservation() == null, "审批占用不能单独冲销");
        BigDecimal shared = available(tx, lockResource(tx, resourceId(row)));
        var original = tx.fetchOne("""
                select * from nf_posting p where app_id=? and module_id=? and record_id=? and reverses is null
                and not exists (select 1 from nf_posting r where r.app_id=p.app_id and r.module_id=p.module_id
                  and r.record_id=p.record_id and r.reverses=p.revision)
                order by revision desc limit 1
                """, app, module.id(), row.id());
        require(original != null && original.get("revision", int.class) == revision, "只能冲销本单最近一笔未冲销的流水");
        String from = original.get("destination", String.class);
        var amount = original.get("amount", BigDecimal.class);
        require((pool.equals(from) ? shared : local(tx, row.id(), from)).compareTo(amount) >= 0, "余额已被占用，无法冲销");
        append(tx, row, from, original.get("source", String.class), amount, revision);
        return original.get("previous_state", String.class);
    }

    Map<UUID, Position> load(DSLContext tx, List<Records.Row> rows, boolean admin) {
        var ids = rows.stream().map(this::resourceId).distinct().toList();
        var shared = new HashMap<UUID, BigDecimal>();
        var id = field(name("id"), UUID.class);
        var opening = field(name("f_" + ledger.opening()), BigDecimal.class);
        for (var record : tx.select(id, opening).from(Records.tableFor(app, resource)).where(id.in(ids)).forShare().fetch()) {
            shared.put(record.get(id), record.get(opening));
        }
        var local = new HashMap<UUID, Map<String, BigDecimal>>();
        var active = new HashMap<UUID, java.util.Deque<Integer>>();
        for (var p : tx.select().from(table(name("nf_posting"))).where(field(name("app_id"), UUID.class).eq(app))
                .and(field(name("module_id"), String.class).eq(module.id()))
                .and(field(name("resource_id"), UUID.class).in(ids)).orderBy(field(name("revision"))).fetch()) {
            var resourceId = p.get("resource_id", UUID.class);
            var recordId = p.get("record_id", UUID.class);
            var values = local.computeIfAbsent(recordId, unused -> new HashMap<>());
            var amount = p.get("amount", BigDecimal.class);
            String from = p.get("source", String.class), to = p.get("destination", String.class);
            if (pool.equals(from)) shared.merge(resourceId, amount.negate(), BigDecimal::add);
            else values.merge(from, amount.negate(), BigDecimal::add);
            if (pool.equals(to)) shared.merge(resourceId, amount, BigDecimal::add);
            else values.merge(to, amount, BigDecimal::add);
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
            result.put(row.id(), new Position(balances, admin && ledger.reservation() == null && stack != null ? stack.peek() : null));
        }
        return result;
    }

    static Entry entry(Record record) {
        if (record.get("amount") == null) return null;
        return new Entry(record.get("source", String.class), record.get("destination", String.class),
                decimal(record.get("amount", BigDecimal.class)), record.get("reverses", Integer.class));
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
