package com.newform.studio.platform;

import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.Account;
import com.newform.studio.platform.Platform.Save;
import com.newform.studio.platform.Records.Command;
import com.newform.studio.platform.Records.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.QuantityPostingTest.action;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EffectsTest {
    private static Field field(String id, String label, Kind type, boolean required, String target,
                               List<String> options, String filter, String initial) {
        return new Field(id, label, type, required, options, target, "", List.of(), null, null, null, null, null,
                null, null, null, filter, initial);
    }

    private static Field text(String id, String label) {
        return field(id, label, Kind.TEXT, false, null, List.of(), null, null);
    }

    private static Field number(String id, String label, String initial) {
        return field(id, label, Kind.NUMBER, false, null, List.of(), null, initial);
    }

    private static Definition definition() {
        var item = new Module("item", "物品资料", List.of(text("name", "名称"),
                field("category", "类型", Kind.CHOICE, true, null, List.of("成品", "原料"), null, null)),
                List.of("启用", "作废"), List.of(action("作废", "启用", "作废")), "*", "*", Scope.ALL);
        var customer = new Module("customer", "客户", List.of(text("name", "名称"),
                number("total", "累计金额", "0"), text("level", "等级")),
                List.of("启用"), List.of(), "*", "*", Scope.ALL);
        var columns = List.of(
                field("item", "物品", Kind.REFERENCE, true, "item", List.of(),
                        "state == '启用' and category == '成品'", null),
                field("qty", "数量", Kind.NUMBER, true, null, List.of(), null, null),
                field("price", "单价", Kind.NUMBER, true, null, List.of(), null, null));
        var delivery = new Module("delivery", "发货单", List.of(
                field("customer", "客户", Kind.REFERENCE, true, "customer", List.of(), null, null),
                new Field("items", "发货明细", Kind.DETAIL, true, List.of(), null, "", List.of(
                        field("item", "物品", Kind.REFERENCE, true, "item", List.of(), null, null),
                        field("qty", "数量", Kind.NUMBER, true, null, List.of(), null, null)), null)),
                List.of("待发货", "已发货"), List.of(action("发货", "待发货", "已发货")), "*", "*", Scope.ALL);
        var order = new Module("order", "销售单", List.of(
                field("customer", "客户", Kind.REFERENCE, true, "customer", List.of(), null, null),
                field("day", "日期", Kind.DATE, true, null, List.of(), null, "today()"),
                new Field("lines", "明细", Kind.DETAIL, true, List.of(), null, "", columns, null)),
                List.of("草稿", "确认"), List.of(
                action("确认", "草稿", "确认",
                        Effect.update("customer", null, "customer",
                                new Assignment("total", Op.ADD, "sum(lines, line.qty * line.price)")),
                        Effect.update("customer", null, "customer",
                                new Assignment("level", "if(target.total >= 100, '大客户', '普通')")),
                        Effect.create("delivery", List.of(new Assignment("customer", "doc.customer")),
                                new EffectLines("items", "lines", Map.of("item", "line.item", "qty", "line.qty")))),
                action("撤销确认", "确认", "草稿", Effect.reverse())),
                "*", "*", Scope.ALL, null, null, null, null, List.of(), null, null,
                List.of(new Check("all(lines, line.qty > 0)", "数量须大于零")));
        var definition = new Definition(1, "销售", List.of(item, customer, delivery, order));
        definition.validate();
        return definition;
    }

    private static Command create(Map<String, String> input) {
        return new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, input, null);
    }

    private static Command command(Records.Row row, Operation operation, String action) {
        return new Command(UUID.randomUUID(), 1, operation, row.id(), row.revision(), Map.of(), action);
    }

    private static Command order(UUID customer, UUID item, String qty) {
        return new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of("customer", customer.toString()),
                null, Map.of("lines", List.of(Map.of("item", item.toString(), "qty", qty, "price", "20"))));
    }

    @Test
    void rejectsExpressionsThatDoNotFitTheTarget() {
        var base = definition();
        var order = base.module("order");
        var broken = new Module("order", order.name(), order.fields(), order.states(), List.of(
                action("确认", "草稿", "确认", Effect.update("customer", null, "customer",
                        new Assignment("total", Op.ADD, "doc.customer.name")))),
                "*", "*", Scope.ALL);
        var modules = new ArrayList<>(base.modules());
        modules.set(3, broken);
        assertThatThrownBy(() -> new Definition(1, "销售", modules).validate())
                .hasMessageContaining("增减量须为数字");
    }

    private static Definition postingDefinition() {
        var counter = new Module("counter", "计数器", List.of(text("name", "名称"), number("total", "累计", "0")),
                List.of("启用", "作废"), List.of(action("作废", "启用", "作废")), "*", "*", Scope.ALL);
        var stock = new Module("stock", "台账", List.of(
                field("item", "计数器", Kind.REFERENCE, true, "counter", List.of(), null, null), text("note", "备注")),
                List.of("启用"), List.of(), "*", "*", Scope.ALL, null, null, null, null, List.of(), null,
                new Balance(List.of("item")), List.of());
        var flow = new Approval("已批准", List.of(new Step("主管", false, null)));
        var ticket = new Module("ticket", "单据", List.of(
                field("counter", "计数器", Kind.REFERENCE, true, "counter", List.of(), "state == '启用'", null),
                field("picked", "所选", Kind.REFERENCE, false, "counter", List.of(), null, null),
                text("memo", "摘要")),
                List.of("草稿", "审批中", "已批准", "已办", "已复核"), List.of(
                approval("送审", flow, count("counter", "1")),
                approval("加急送审", flow, count("counter", "100")),
                action("记账", "草稿", "草稿", Effect.balance("stock", null, Map.of("item", "counter"), true,
                        new Assignment("note", "doc.memo"))),
                action("办理", "草稿", "已办",
                        Effect.update("ticket", null, null, new Assignment("picked", "doc.counter")),
                        count("picked", "5")),
                action("追加", "已办", "已办", count("counter", "1")),
                action("复核", "已办", "已复核", count("counter", "10"))),
                "*", "*", Scope.ALL);
        var definition = new Definition(1, "过账", List.of(counter, stock, ticket));
        definition.validate();
        return definition;
    }

    private static Effect count(String record, String amount) {
        return Effect.update("counter", null, record, new Assignment("total", Op.ADD, amount));
    }

    private static Action approval(String name, Approval flow, Effect effect) {
        return new Action(name, "草稿", "审批中", "*", null, null, flow, List.of(), false, List.of(effect));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void guardsPostingApprovalAndDeletion() throws Exception {
        inSchema((store, admin) -> {
            var runtime = new Records(store);
            var app = store.save(admin, new Save(null, 0, postingDefinition()), true).id();
            var counter = runtime.execute(admin, app, "counter", create(Map.of("name", "甲")));
            var ref = counter.id().toString();

            var reviewer = store.account(new Account("主管甲", UUID.randomUUID().toString(), "总部", "主管"), false);
            var urgent = runtime.execute(admin, app, "ticket", create(Map.of("counter", ref)));
            var waiting = runtime.execute(admin, app, "ticket", command(urgent, Operation.ACTION, "加急送审"));
            runtime.execute(reviewer, app, "ticket", new Command(UUID.randomUUID(), 1, Operation.APPROVE, waiting.id(),
                    waiting.revision(), Map.of(), null));
            assertThat(total(runtime, admin, app)).isEqualTo("100");

            var draft = runtime.execute(admin, app, "ticket", create(Map.of("counter", ref)));
            var done = runtime.execute(admin, app, "ticket", command(draft, Operation.ACTION, "办理"));
            assertThat(total(runtime, admin, app)).isEqualTo("105");
            assertThatThrownBy(() -> runtime.execute(admin, app, "ticket", command(done, Operation.ACTION, "追加")))
                    .hasMessageContaining("本单已过账");
            runtime.execute(admin, app, "ticket", command(done, Operation.ACTION, "复核"));
            assertThat(total(runtime, admin, app)).isEqualTo("115");

            var noted = runtime.execute(admin, app, "ticket", create(Map.of("counter", ref, "memo", "盘点")));
            runtime.execute(admin, app, "ticket", command(noted, Operation.ACTION, "记账"));
            var entry = runtime.list(admin, app, "stock", 1).getFirst();
            assertThatThrownBy(() -> runtime.execute(admin, app, "stock", command(entry, Operation.DELETE, null)))
                    .hasMessageContaining("其他单据修改过");

            var kept = runtime.execute(admin, app, "ticket", create(Map.of("counter", ref)));
            var current = runtime.list(admin, app, "counter", 1).getFirst();
            runtime.execute(admin, app, "counter", command(current, Operation.ACTION, "作废"));
            var edited = runtime.execute(admin, app, "ticket", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                    kept.id(), kept.revision(), Map.of("counter", ref, "memo", "改摘要"), null));
            assertThat(edited.values()).containsEntry("memo", "改摘要");
            assertThatThrownBy(() -> runtime.execute(admin, app, "ticket", create(Map.of("counter", ref))))
                    .hasMessageContaining("不符合可选条件");
        });
    }

    private static String total(Records runtime, Platform.User admin, UUID app) {
        return runtime.list(admin, app, "counter", 1).getFirst().values().get("total");
    }

    @Test
    void treatsDateLiteralsConsistentlyAcrossBranches() {
        var definition = definition();
        var env = new Expr.Env(definition, Expr.Shape.of(definition.module("order")), Map.of());
        var self = new Expr.Values(env.self(), null, "草稿", Map.of("day", "2026-03-01"), null);
        var context = new Expr.Context(definition, self, Map.of(), null, LocalDateTime.of(2026, 3, 5, 8, 0), null);
        for (var source : List.of("if(true, '2026-01-01', today())", "if(false, today(), '2026-01-01')",
                "coalesce('2026-01-01', today())", "min(today(), '2026-01-01')")) {
            assertThat(Expr.parse(source).check(env).kind()).as(source).isEqualTo(Expr.Kind.DATE);
            assertThat(Expr.parse("addDays(" + source + ", 1) == '2026-01-02'").test(context)).as(source).isTrue();
        }
        assertThatThrownBy(() -> Expr.parse("coalesce('无效', today())").check(env)).hasMessageContaining("不是有效的");
    }

    private interface Scenario {
        void run(Platform store, Platform.User admin);
    }

    private static void inSchema(Scenario scenario) throws Exception {
        String url = TestDatabase.url();
        String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, TestDatabase.user(), TestDatabase.password());
             var sql = db.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                var store = TestDatabase.open(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
                scenario.run(store, store.account(new Account("管理员", UUID.randomUUID().toString(), "总部", "平台"), true));
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void filtersUpdatesGeneratesReversesAndDeletes() throws Exception {
        inSchema(EffectsTest::run);
    }

    private static void run(Platform store, Platform.User admin) {
        var runtime = new Records(store);
        var app = store.save(admin, new Save(null, 0, definition()), true).id();
        var good = runtime.execute(admin, app, "item", create(Map.of("name", "成品A", "category", "成品"))).id();
        var raw = runtime.execute(admin, app, "item", create(Map.of("name", "原料B", "category", "原料"))).id();
        var voided = runtime.execute(admin, app, "item", create(Map.of("name", "旧品", "category", "成品")));
        runtime.execute(admin, app, "item", command(voided, Operation.ACTION, "作废"));
        var customer = runtime.execute(admin, app, "customer", create(Map.of("name", "甲"))).id();

        var choices = runtime.choices(admin, app, "order",
                new Records.Choices(1, "lines", "item", Map.of(), Map.of(), null, 1, 50));
        assertThat(choices.rows()).extracting(Records.Row::id).containsExactly(good);
        for (var rejected : List.of(raw, voided.id())) {
            assertThatThrownBy(() -> runtime.execute(admin, app, "order", order(customer, rejected, "1")))
                    .hasMessageContaining("物品");
        }
        assertThatThrownBy(() -> runtime.execute(admin, app, "order", order(customer, good, "0")))
                .hasMessageContaining("数量须大于零");

        var draft = runtime.execute(admin, app, "order", order(customer, good, "6"));
        assertThat(draft.values()).containsEntry("day", LocalDate.now().toString());
        var confirmed = runtime.execute(admin, app, "order", command(draft, Operation.ACTION, "确认"));
        assertThat(runtime.list(admin, app, "customer", 1)).singleElement().satisfies(row ->
                assertThat(row.values()).containsEntry("total", "120").containsEntry("level", "大客户"));
        assertThat(runtime.list(admin, app, "delivery", 1)).singleElement().satisfies(row -> {
            assertThat(row.state()).isEqualTo("待发货");
            assertThat(row.details().get("items")).singleElement()
                    .satisfies(line -> assertThat(line).containsEntry("item", good.toString()).containsEntry("qty", "6"));
        });
        assertThatThrownBy(() -> runtime.execute(admin, app, "order", command(confirmed, Operation.DELETE, null)))
                .hasMessageContaining("初始状态");

        var reverted = runtime.execute(admin, app, "order", command(confirmed, Operation.ACTION, "撤销确认"));
        assertThat(runtime.list(admin, app, "delivery", 1)).isEmpty();
        assertThat(runtime.list(admin, app, "customer", 1)).singleElement()
                .satisfies(row -> assertThat(row.values()).containsEntry("total", "0").doesNotContainKey("level"));

        var buyer = runtime.list(admin, app, "customer", 1).getFirst();
        assertThatThrownBy(() -> runtime.execute(admin, app, "customer", command(buyer, Operation.DELETE, null)))
                .hasMessageContaining("不能删除");
        runtime.execute(admin, app, "order", command(reverted, Operation.DELETE, null));
        assertThat(runtime.list(admin, app, "order", 1)).isEmpty();
    }
}
