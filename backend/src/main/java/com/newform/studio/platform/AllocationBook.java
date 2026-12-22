package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Definition.Side;
import org.jooq.DSLContext;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.*;

final class AllocationBook {
    record Status(String unit, String remaining, Integer reversible, String allocated, String progress) {}

    private record Endpoint(Module voucher, Side side, String column) {
        String moduleId() {
            return voucher.field(side.reference()).target();
        }

        Map<UUID, BigDecimal> used(DSLContext tx, UUID app, List<UUID> ids) {
            var key = field(name(column), UUID.class);
            var delta = field("case when reverses is null then amount else -amount end", BigDecimal.class);
            return tx.select(key, sum(delta)).from(table(name("nf_allocation")))
                    .where(field(name("app_id"), UUID.class).eq(app))
                    .and(field(name("module_id"), String.class).eq(voucher.id()))
                    .and(key.in(ids)).groupBy(key).fetchMap(key, sum(delta));
        }

        String lockAndCheck(DSLContext tx, UUID app, Definition definition, UUID id, BigDecimal amount, boolean reversing) {
            var target = definition.module(moduleId());
            var record = tx.select().from(Records.tableFor(app, target))
                    .where(field(name("id"), UUID.class).eq(id)).forUpdate().fetchOne();
            require(record != null, target.name() + "：关联记录不存在");
            var match = side.match() == null ? null : record.get("f_" + side.match(), String.class);
            if (reversing) return match;
            var total = record.get("f_" + side.total(), BigDecimal.class);
            require(total != null, target.name() + "尚未形成动作快照，不能分配");
            var remaining = total.subtract(used(tx, app, List.of(id)).getOrDefault(id, BigDecimal.ZERO));
            require(amount.compareTo(remaining) <= 0, target.name() + "剩余 " + decimal(remaining)
                    + " " + voucher.allocation().unit() + "，不能超额分配");
            return match;
        }
    }

    private record Credit(Module voucher, Module demand, Module account) {
        static Credit of(Definition definition, Module voucher) {
            var side = voucher.allocation().demand();
            var demand = definition.module(voucher.field(side.reference()).target());
            return new Credit(voucher, demand, definition.module(demand.field(side.match()).target()));
        }

        static Credit forAccount(Definition definition, Module module) {
            for (var voucher : definition.modules()) {
                if (voucher.allocation() == null || voucher.allocation().creditLimit() == null) continue;
                var credit = of(definition, voucher);
                if (credit.account.id().equals(module.id())) return credit;
            }
            return null;
        }

        BigDecimal lock(DSLContext tx, UUID app, UUID id) {
            var limit = field(name("f_" + voucher.allocation().creditLimit()), BigDecimal.class);
            return tx.select(limit).from(Records.tableFor(app, account))
                    .where(field(name("id"), UUID.class).eq(id)).forUpdate().fetchSingle(limit);
        }

        Map<UUID, BigDecimal> outstanding(DSLContext tx, UUID app, List<UUID> ids) {
            var side = voucher.allocation().demand();
            var key = field(name("d", "f_" + side.match()), UUID.class);
            var total = field(name("d", "f_" + side.total()), BigDecimal.class);
            var paid = select(sum(field("case when reverses is null then amount else -amount end", BigDecimal.class)))
                    .from("nf_allocation").where("app_id=? and module_id=? and demand_id=d.id", app, voucher.id());
            var balance = sum(total.minus(coalesce(field(paid), BigDecimal.ZERO)));
            return tx.select(key, balance).from(Records.tableFor(app, demand).as("d"))
                    .where(key.in(ids).and(total.isNotNull())).groupBy(key).fetchMap(key, balance);
        }

        void check(DSLContext tx, UUID app, UUID id, BigDecimal limit) {
            require(limit.signum() >= 0, "共享额度不能为负数");
            var used = outstanding(tx, app, List.of(id)).getOrDefault(id, BigDecimal.ZERO);
            require(used.compareTo(limit) <= 0, account.name() + "：未核销总额 " + decimal(used)
                    + " 超过共享额度 " + decimal(limit) + " " + voucher.allocation().unit());
        }
    }

    private static Endpoint endpoint(Definition definition, Module module) {
        for (var m : definition.modules()) {
            var rule = m.allocation();
            if (rule == null) continue;
            var demand = new Endpoint(m, rule.demand(), "demand_id");
            var supply = new Endpoint(m, rule.supply(), "supply_id");
            if (module.id().equals(demand.moduleId())) return demand;
            if (module.id().equals(supply.moduleId())) return supply;
        }
        return null;
    }

    static void checkExisting(DSLContext tx, UUID app, Definition definition, Module voucher) {
        var rule = voucher.allocation();
        for (var side : List.of(rule.demand(), rule.supply())) {
            var target = definition.module(voucher.field(side.reference()).target());
            require(!tx.fetchExists(Records.tableFor(app, target),
                    field(name("f_" + side.total()), BigDecimal.class).lt(BigDecimal.ZERO)),
                    target.name() + "存在负数总量，不能启用分配");
        }
    }

    static void checkWrite(DSLContext tx, UUID app, Definition definition, Module module,
                           Map<String, String> before, Records.Row saved) {
        var account = Credit.forAccount(definition, module);
        if (account != null) {
            String key = account.voucher.allocation().creditLimit();
            if (before == null || !Objects.equals(before.get(key), saved.values().get(key))) {
                account.check(tx, app, saved.id(), new BigDecimal(saved.values().get(key)));
            }
            return;
        }
        var endpoint = endpoint(definition, module);
        if (endpoint == null) return;
        var side = endpoint.side();
        String amount = saved.values().get(side.total());
        if (amount == null && module.field(side.total()).snapshot() != null) return;
        require(new BigDecimal(amount).signum() >= 0, "分配总量不能为负数");
        if (before == null) return;
        var rule = endpoint.voucher.allocation();
        if (rule.creditLimit() != null && side == rule.demand()) {
            if (before.get(side.total()) == null) {
                var credit = Credit.of(definition, endpoint.voucher);
                var id = UUID.fromString(saved.values().get(side.match()));
                // Serialize by account before reading the committed balances of other demands.
                credit.check(tx, app, id, credit.lock(tx, app, id));
            } else {
                require(Objects.equals(before.get(side.match()), saved.values().get(side.match())),
                        "已占用共享额度，不能更换匹配关联");
            }
        }
        if (!Objects.equals(before.get(side.total()), amount)
                || side.match() != null && !before.get(side.match()).equals(saved.values().get(side.match()))) {
            require(endpoint.used(tx, app, List.of(saved.id())).isEmpty(), "已有分配流水，不能修改总量或匹配字段");
        }
    }

    static void apply(DSLContext tx, UUID app, Definition definition, Module voucher, Records.Row row, Integer reverses) {
        var rule = voucher.allocation();
        var demand = UUID.fromString(row.values().get(rule.demand().reference()));
        var supply = UUID.fromString(row.values().get(rule.supply().reference()));
        var amount = new BigDecimal(row.values().get(rule.quantity()));
        require(amount.signum() > 0, "分配量必须为正数");
        if (reverses != null) {
            require(reverses == row.revision() && tx.fetchOne("""
                    select 1 from nf_allocation where app_id=? and module_id=? and record_id=? and revision=?
                    and demand_id=? and supply_id=? and amount=? and reverses is null
                    """, app, voucher.id(), row.id(), reverses, demand, supply, amount) != null, "只能冲销当前生效的分配");
        }
        // One rule per endpoint makes demand-before-supply a consistent lock order, including reversals.
        var left = new Endpoint(voucher, rule.demand(), "demand_id")
                .lockAndCheck(tx, app, definition, demand, amount, reverses != null);
        var right = new Endpoint(voucher, rule.supply(), "supply_id")
                .lockAndCheck(tx, app, definition, supply, amount, reverses != null);
        require(Objects.equals(left, right), "分配双方的匹配字段不一致");
        if (rule.creditLimit() != null) Credit.of(definition, voucher).lock(tx, app, UUID.fromString(left));
        tx.execute("""
                insert into nf_allocation(app_id,module_id,record_id,revision,demand_id,supply_id,amount,reverses)
                values(?,?,?,?,?,?,?,?)
                """, app, voucher.id(), row.id(), row.revision() + 1, demand, supply, amount, reverses);
        if (rule.fulfillment()) {
            tx.execute("""
                    insert into nf_posting(app_id,module_id,record_id,revision,resource_id,source,destination,
                                           amount,previous_state,reverses)
                    values(?,?,?,?,?,?,?,?,?,?)
                    """, app, voucher.id(), row.id(), row.revision() + 1, supply,
                    reverses == null ? "可用" : "已交付", reverses == null ? "已交付" : "可用", amount, row.state(), reverses);
        }
    }

    static Map<UUID, Status> load(DSLContext tx, UUID app, Definition definition, Module module,
                                  List<Records.Row> rows, boolean admin) {
        var result = new HashMap<UUID, Status>();
        if (module.allocation() != null) {
            for (var row : rows) {
                boolean posted = !row.state().equals(module.states().getFirst());
                result.put(row.id(), new Status(module.allocation().unit(), null, admin && posted ? row.revision() : null, null, null));
            }
            return result;
        }
        var credit = Credit.forAccount(definition, module);
        if (credit != null) {
            var rule = credit.voucher.allocation();
            var outstanding = credit.outstanding(tx, app, rows.stream().map(Records.Row::id).toList());
            for (var row : rows) {
                var used = outstanding.getOrDefault(row.id(), BigDecimal.ZERO);
                var remaining = new BigDecimal(row.values().get(rule.creditLimit())).subtract(used);
                result.put(row.id(), new Status(rule.unit(), decimal(remaining), null, decimal(used),
                        remaining.signum() < 0 ? "已超额" : remaining.signum() == 0 ? "已用尽" : "可用"));
            }
            return result;
        }
        var endpoint = endpoint(definition, module);
        if (endpoint == null) return Map.of();
        var used = endpoint.used(tx, app, rows.stream().map(Records.Row::id).toList());
        for (var row : rows) {
            var raw = row.values().get(endpoint.side().total());
            if (raw == null) {
                result.put(row.id(), new Status(endpoint.voucher().allocation().unit(), null, null, null, "待生成快照"));
                continue;
            }
            var total = new BigDecimal(raw);
            var allocated = used.getOrDefault(row.id(), BigDecimal.ZERO);
            var remaining = total.subtract(allocated);
            String progress = allocated.signum() == 0 ? "未分配" : remaining.signum() == 0 ? "全部分配" : "部分分配";
            if (endpoint.voucher().allocation().fulfillment()) {
                progress = allocated.signum() == 0 ? "未交付" : remaining.signum() == 0 ? "已交付" : "部分交付";
            }
            result.put(row.id(), new Status(endpoint.voucher().allocation().unit(), decimal(remaining), null, decimal(allocated), progress));
        }
        return result;
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
