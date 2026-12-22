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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QuantityPostingTest {
    static Definition definition() {
        var item = new Module("item", "物品资料", List.of(
                new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "*", "*", Scope.ALL);
        var warehouse = new Module("warehouse", "仓库资料", List.of(
                new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "*", "*", Scope.ALL);
        var stock = new Module("stock", "库存台账", List.of(
                new Field("item", "物品", Kind.REFERENCE, true, List.of(), "item"),
                new Field("warehouse", "仓库", Kind.REFERENCE, true, List.of(), "warehouse"),
                new Field("stock_qty", "库存数量", Kind.NUMBER, false, List.of(), null)),
                List.of("启用"), List.of(), "*", "*", Scope.ALL, null, null, null, null, List.of(), null,
                new Balance(List.of("item", "warehouse")));
        var lines = new Field("lines", "明细", Kind.DETAIL, true, List.of(), null, "", List.of(
                new Field("item", "物品", Kind.REFERENCE, true, List.of(), "item"),
                new Field("qty", "数量", Kind.NUMBER, true, List.of(), null)), null);
        var inbound = new Module("inbound", "入库单", List.of(
                new Field("warehouse", "入库仓库", Kind.REFERENCE, true, List.of(), "warehouse"), lines),
                List.of("草稿", "完成"), List.of(
                new Action("完成入库", "草稿", "完成", "", null, null, null, List.of(), false, null,
                        List.of(new Post("stock", "stock_qty", "lines", "qty", Map.of(),
                                Map.of("item", "lines.item", "warehouse", "warehouse")))),
                new Action("撤销入库", "完成", "草稿", "", null, null, null, List.of(), false, null,
                        List.of(new Post(null, null, null, null, null, null, true)))),
                "*", "*", Scope.ALL);
        var outbound = new Module("outbound", "出库单", List.of(
                new Field("warehouse", "出库仓库", Kind.REFERENCE, true, List.of(), "warehouse"), lines),
                List.of("草稿", "完成"), List.of(
                new Action("完成出库", "草稿", "完成", "", null, null, null, List.of(), false, null,
                        List.of(new Post("stock", "stock_qty", "lines", "qty",
                                Map.of("item", "lines.item", "warehouse", "warehouse"), Map.of()))),
                new Action("撤销出库", "完成", "草稿", "", null, null, null, List.of(), false, null,
                        List.of(new Post(null, null, null, null, null, null, true)))),
                "*", "*", Scope.ALL);
        var transfer = new Module("transfer", "调拨单", List.of(
                new Field("from_wh", "调出仓库", Kind.REFERENCE, true, List.of(), "warehouse"),
                new Field("to_wh", "调入仓库", Kind.REFERENCE, true, List.of(), "warehouse"), lines),
                List.of("草稿", "完成"), List.of(
                new Action("完成调拨", "草稿", "完成", "", null, null, null, List.of(), false, null,
                        List.of(new Post("stock", "stock_qty", "lines", "qty",
                                Map.of("item", "lines.item", "warehouse", "from_wh"),
                                Map.of("item", "lines.item", "warehouse", "to_wh")))),
                new Action("撤销调拨", "完成", "草稿", "", null, null, null, List.of(), false, null,
                        List.of(new Post(null, null, null, null, null, null, true)))),
                "*", "*", Scope.ALL);
        var definition = new Definition(1, "按仓库库存", List.of(item, warehouse, stock, inbound, outbound, transfer));
        definition.validate();
        return definition;
    }

    private static Command create(Map<String, String> input) {
        return create(1, input);
    }

    private static Command create(int release, Map<String, String> input) {
        return new Command(UUID.randomUUID(), release, Operation.CREATE, null, 0, input, null);
    }

    private static Command createWithLines(Map<String, String> input, List<Map<String, String>> lines) {
        return createWithLines(1, input, lines);
    }

    private static Command createWithLines(int release, Map<String, String> input, List<Map<String, String>> lines) {
        return new Command(UUID.randomUUID(), release, Operation.CREATE, null, 0, input, null, Map.of("lines", lines));
    }

    private static Command act(Records.Row row, String action) {
        return act(1, row, action);
    }

    private static Command act(int release, Records.Row row, String action) {
        return new Command(UUID.randomUUID(), release, Operation.ACTION, row.id(), row.revision(), Map.of(), action, Map.of(), null, null);
    }

    private interface Scenario {
        void run(Platform store, Platform.User admin) throws Exception;
    }

    private static void inSchema(Scenario scenario) throws Exception {
        String url = TestDatabase.url();
        String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, TestDatabase.user(), TestDatabase.password());
             var sql = db.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                var store = TestDatabase.open(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
                String pass = UUID.randomUUID().toString();
                scenario.run(store, store.account(new Account("管理员", pass, "总部", "平台"), true));
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    private static String stockOf(Records runtime, Platform.User admin, UUID app, UUID item, UUID warehouse) {
        return stockOf(runtime, admin, app, 1, item, warehouse);
    }

    private static String stockOf(Records runtime, Platform.User admin, UUID app, int release, UUID item, UUID warehouse) {
        var rows = runtime.list(admin, app, "stock", release);
        for (var row : rows) {
            if (item.toString().equals(row.values().get("item")) && warehouse.toString().equals(row.values().get("warehouse"))) {
                return row.values().get("stock_qty");
            }
        }
        return null;
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void postsByKeyCreatesRowsAndTransfers() throws Exception {
        inSchema((store, admin) -> {
            var runtime = new Records(store);
            var app = store.save(admin, new Save(null, 0, definition()), true).id();
            var item = runtime.execute(admin, app, "item", create(Map.of("name", "螺栓"))).id().toString();
            var w1 = runtime.execute(admin, app, "warehouse", create(Map.of("name", "一号仓"))).id().toString();
            var w2 = runtime.execute(admin, app, "warehouse", create(Map.of("name", "二号仓"))).id().toString();

            var in1 = runtime.execute(admin, app, "inbound", createWithLines(Map.of("warehouse", w1),
                    List.of(Map.of("item", item, "qty", "5"))));
            runtime.execute(admin, app, "inbound", act(in1, "完成入库"));
            assertThat(runtime.list(admin, app, "stock", 1)).hasSize(1);
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w1))).isEqualTo("5");
            assertThatThrownBy(() -> runtime.execute(admin, app, "stock",
                    create(Map.of("item", item, "warehouse", w1, "stock_qty", "1"))))
                    .hasMessageContaining("相同物品、仓库的记录已存在");

            var in2 = runtime.execute(admin, app, "inbound", createWithLines(Map.of("warehouse", w1),
                    List.of(Map.of("item", item, "qty", "3"))));
            runtime.execute(admin, app, "inbound", act(in2, "完成入库"));
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w1))).isEqualTo("8");

            var tooMuch = runtime.execute(admin, app, "outbound", createWithLines(Map.of("warehouse", w1),
                    List.of(Map.of("item", item, "qty", "10"))));
            assertThatThrownBy(() -> runtime.execute(admin, app, "outbound", act(tooMuch, "完成出库")))
                    .hasMessageContaining("第 1 行").hasMessageContaining("库存不足");

            var missing = runtime.execute(admin, app, "outbound", createWithLines(Map.of("warehouse", w2),
                    List.of(Map.of("item", item, "qty", "1"))));
            assertThatThrownBy(() -> runtime.execute(admin, app, "outbound", act(missing, "完成出库")))
                    .hasMessageContaining("库存不足");

            var out = runtime.execute(admin, app, "outbound", createWithLines(Map.of("warehouse", w1),
                    List.of(Map.of("item", item, "qty", "6"))));
            runtime.execute(admin, app, "outbound", act(out, "完成出库"));
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w1))).isEqualTo("2");

            var move = runtime.execute(admin, app, "transfer", createWithLines(Map.of("from_wh", w1, "to_wh", w2),
                    List.of(Map.of("item", item, "qty", "1"))));
            var moved = runtime.execute(admin, app, "transfer", act(move, "完成调拨"));
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w1))).isEqualTo("1");
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w2))).isEqualTo("1");

            runtime.execute(admin, app, "transfer", act(moved, "撤销调拨"));
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w1))).isEqualTo("2");
            assertThat(stockOf(runtime, admin, app, UUID.fromString(item), UUID.fromString(w2))).isEqualTo("0");

            var row = runtime.list(admin, app, "stock", 1).stream()
                    .filter(r -> w1.equals(r.values().get("warehouse"))).findFirst().orElseThrow();
            assertThatThrownBy(() -> runtime.execute(admin, app, "stock", new Command(UUID.randomUUID(), 1,
                    Operation.UPDATE, row.id(), row.revision(), Map.of("stock_qty", "999"), null)))
                    .hasMessageContaining("过账维护");
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void netsConsumptionAndProductionOnTheSameRow() throws Exception {
        inSchema((store, admin) -> {
            var columns = List.of(new Field("item", "物品", Kind.REFERENCE, true, List.of(), "item"),
                    new Field("qty", "数量", Kind.NUMBER, true, List.of(), null));
            var keys = Map.of("item", "materials.item", "warehouse", "warehouse");
            var rework = new Module("rework", "返工单", List.of(
                    new Field("warehouse", "仓库", Kind.REFERENCE, true, List.of(), "warehouse"),
                    new Field("materials", "用料", Kind.DETAIL, true, List.of(), null, "", columns, null),
                    new Field("products", "产出", Kind.DETAIL, true, List.of(), null, "", columns, null)),
                    List.of("草稿", "完成"), List.of(
                    new Action("完成返工", "草稿", "完成", "", null, null, null, List.of(), false, null, List.of(
                            new Post("stock", "stock_qty", "materials", "qty", keys, Map.of()),
                            new Post("stock", "stock_qty", "products", "qty", Map.of(),
                                    Map.of("item", "products.item", "warehouse", "warehouse")))),
                    new Action("撤销返工", "完成", "草稿", "", null, null, null, List.of(), false, null,
                            List.of(new Post(null, null, null, null, null, null, true)))),
                    "*", "*", Scope.ALL);
            var modules = new ArrayList<>(definition().modules());
            modules.add(rework);
            var runtime = new Records(store);
            var app = store.save(admin, new Save(null, 0, new Definition(1, "返工", modules)), true).id();
            var item = runtime.execute(admin, app, "item", create(Map.of("name", "螺栓"))).id();
            var w1 = runtime.execute(admin, app, "warehouse", create(Map.of("name", "一号仓"))).id();
            runtime.execute(admin, app, "stock", create(Map.of("item", item.toString(), "warehouse", w1.toString(),
                    "stock_qty", "2")));

            Function<List<String>, Records.Row> draft = quantities -> runtime.execute(admin, app, "rework",
                    new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of("warehouse", w1.toString()), null,
                            Map.of("materials", List.of(Map.of("item", item.toString(), "qty", quantities.get(0))),
                                    "products", List.of(Map.of("item", item.toString(), "qty", quantities.get(1))))));
            var done = runtime.execute(admin, app, "rework", act(draft.apply(List.of("3", "5")), "完成返工"));
            assertThat(stockOf(runtime, admin, app, item, w1)).isEqualTo("4");
            runtime.execute(admin, app, "rework", act(done, "撤销返工"));
            assertThat(stockOf(runtime, admin, app, item, w1)).isEqualTo("2");
            var short_ = draft.apply(List.of("10", "1"));
            assertThatThrownBy(() -> runtime.execute(admin, app, "rework", act(short_, "完成返工")))
                    .hasMessageContaining("库存不足");
        });
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void addsWarehouseKeyToAPublishedBalanceAndProtectsPostedKeys() throws Exception {
        inSchema((store, admin) -> {
            var next = definition();
            var stock = next.module("stock");
            var inbound = next.module("inbound");
            var byItem = new Module("stock", "库存台账",
                    stock.fields().stream().filter(f -> !f.id().equals("warehouse")).toList(), stock.states(), List.of(),
                    "*", "*", Scope.ALL, null, null, null, null, List.of(), null, new Balance(List.of("item")));
            var itemInbound = new Module("inbound", "入库单", List.of(inbound.fields().get(1)), inbound.states(), List.of(
                    new Action("完成入库", "草稿", "完成", "", null, null, null, List.of(), false, null,
                            List.of(new Post("stock", "stock_qty", "lines", "qty", Map.of(), Map.of("item", "lines.item")))),
                    inbound.actions().get(1)), "*", "*", Scope.ALL);
            var previous = new Definition(1, "按仓库库存",
                    List.of(next.module("item"), next.module("warehouse"), byItem, itemInbound));
            var runtime = new Records(store);
            var published = store.save(admin, new Save(null, 0, previous), true);
            var app = published.id();
            var item = runtime.execute(admin, app, "item", create(Map.of("name", "螺栓"))).id();
            var w1 = runtime.execute(admin, app, "warehouse", create(Map.of("name", "一号仓"))).id();
            var w2 = runtime.execute(admin, app, "warehouse", create(Map.of("name", "二号仓"))).id();
            var first = runtime.execute(admin, app, "inbound", createWithLines(Map.of(),
                    List.of(Map.of("item", item.toString(), "qty", "5"))));
            runtime.execute(admin, app, "inbound", act(first, "完成入库"));

            var upgrade = new Save(app, published.revision(), next);
            var review = new ReleaseReview(store, new Scenarios(store, new Rehearsals(store))).prepare(admin, upgrade);
            assertThat(review.changes()).anySatisfy(line -> assertThat(line).contains("余额键：物品 → 物品、仓库"))
                    .anySatisfy(line -> assertThat(line).contains("增加 物品=明细·物品、仓库=入库仓库"));
            store.save(admin, upgrade, true);

            var second = runtime.execute(admin, app, "inbound", createWithLines(2, Map.of("warehouse", w1.toString()),
                    List.of(Map.of("item", item.toString(), "qty", "3"))));
            runtime.execute(admin, app, "inbound", act(2, second, "完成入库"));
            assertThat(stockOf(runtime, admin, app, 2, item, w1)).isEqualTo("3");

            var old = runtime.list(admin, app, "stock", 2).stream()
                    .filter(r -> r.values().get("warehouse") == null).findFirst().orElseThrow();
            var filled = runtime.execute(admin, app, "stock", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                    old.id(), old.revision(), Map.of("warehouse", w2.toString()), null));
            assertThat(stockOf(runtime, admin, app, 2, item, w2)).isEqualTo("5");
            assertThatThrownBy(() -> runtime.execute(admin, app, "stock", new Command(UUID.randomUUID(), 2,
                    Operation.UPDATE, filled.id(), filled.revision(), Map.of("warehouse", w1.toString()), null)))
                    .hasMessageContaining("余额键");

            var plain = new Module("stock", "库存台账", stock.fields(), stock.states(), List.of(), "*", "*", Scope.ALL);
            var manual = store.save(admin, new Save(null, 0, new Definition(1, "手工台账",
                    List.of(next.module("item"), next.module("warehouse"), plain))), true);
            var bolt = runtime.execute(admin, manual.id(), "item", create(Map.of("name", "螺母"))).id().toString();
            var house = runtime.execute(admin, manual.id(), "warehouse", create(Map.of("name", "仓"))).id().toString();
            for (int i = 0; i < 2; i++) {
                runtime.execute(admin, manual.id(), "stock", create(Map.of("item", bolt, "warehouse", house)));
            }
            var keyed = new Definition(1, "手工台账", List.of(next.module("item"), next.module("warehouse"), stock));
            assertThatThrownBy(() -> store.save(admin, new Save(manual.id(), manual.revision(), keyed), true))
                    .hasMessageContaining("重复记录");
        });
    }
}
