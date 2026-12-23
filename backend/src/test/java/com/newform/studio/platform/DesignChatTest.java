package com.newform.studio.platform;

import com.newform.studio.ModelDrafts;
import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class DesignChatTest {
    private final JsonMapper mapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private final List<List<ModelDrafts.Turn>> requests = new ArrayList<>();
    private final List<Map<String, Object>> events = new ArrayList<>();

    private final Module item = new Module("item", "物品资料", List.of(
            new Field("name", "名称", Kind.TEXT, true, List.of(), null),
            new Field("cost", "成本", Kind.NUMBER, false, List.of(), null, "财务", List.of(), null)),
            List.of("草稿", "待审", "通过"), List.of(new Action("送审", "草稿", "待审", "", null, null,
                    new Approval("通过", List.of(new Step("主管", false, null))))),
            "*", "仓管", Scope.DEPARTMENT);
    private final Definition app = new Definition(1, "进销存", List.of(item));

    private Definition converse(Definition current, Definition published, String... replies) {
        var queue = new ArrayDeque<>(List.of(replies));
        var request = new DesignChat.Request(null, current, List.of(
                new DesignChat.Message("user", "建一个进销存"),
                new DesignChat.Message("assistant", "已建物品资料"),
                new DesignChat.Message("user", "增加采购单")), true);
        new DesignChat(mapper, request, published, 1, (turns, thinking, delta) -> {
            requests.add(turns);
            delta.accept(new ModelDrafts.Delta(true, "分析需求"));
            return new ModelDrafts.Completion(queue.remove(), false);
        }, events::add).run();
        return (Definition) events.getLast().get("definition");
    }

    @Test
    void feedsValidationProblemsBackUntilTheModelFixesThem() {
        var broken = """
                {"reply":"采购单","modules":[{"id":"purchase","name":"采购单","fields":[
                 {"id":"qty","label":"数量","type":"NUMBER"},{"id":"price","label":"单价","type":"NUMBER"},
                 {"id":"amount","label":"金额","type":"FORMULA","formula":{"left":"qty","op":"MULTIPLY","right":"price"}},
                 {"id":"tax","label":"税额","type":"FORMULA","formula":{"left":"amount","op":"MULTIPLY","right":"price"}}],
                 "states":["草稿"],"actions":[]}]}
                """;
        var fixed = broken.replace("\"left\":\"amount\"", "\"left\":\"qty\"");
        var result = converse(app, null, broken, fixed);
        assertThat(result.modules()).extracting(Module::id).containsExactly("item", "purchase");
        assertThat(events).extracting(e -> e.get("type"))
                .containsExactly("attempt", "thinking", "issues", "attempt", "thinking", "result");
        assertThat(requests.getFirst()).extracting(ModelDrafts.Turn::role)
                .containsExactly("system", "user", "assistant", "user");
        assertThat(requests.getFirst().get(2).content()).isEqualTo("{\"reply\":\"已建物品资料\"}");
        assertThat(requests.getFirst().getLast().content()).contains("物品资料", "增加采购单").doesNotContain("仓管", "财务");
        assertThat(requests.getLast().getLast().content()).contains("系统校验未通过", "税额", "计算字段不能再引用计算字段");
        assertThat(events.getLast().get("changes").toString()).contains("新增模块「采购单」");
    }

    @Test
    void keepsAdministratorConfigurationWhenTheModelEditsAModule() {
        var result = converse(app, null, """
                {"reply":"加规格","modules":[{"id":"item","name":"物品资料","readRole":"","scope":"ALL","fields":[
                 {"id":"name","label":"名称"},{"id":"cost","label":"成本价","type":"NUMBER"},
                 {"id":"spec","label":"规格","type":"TEXT","visibleRole":"任何人"}],
                 "states":["草稿","待审","通过"],"actions":[]}]}
                """);
        var changed = result.modules().getFirst();
        assertThat(changed.readRole()).isEqualTo("*");
        assertThat(changed.writeRole()).isEqualTo("仓管");
        assertThat(changed.scope()).isEqualTo(Scope.DEPARTMENT);
        assertThat(changed.fields().get(0).required()).isTrue();
        assertThat(changed.fields().get(1).visibleRole()).isEqualTo("财务");
        assertThat(changed.fields().get(2).visibleRole()).isEmpty();
        assertThat(changed.actions()).isEqualTo(item.actions());
        assertThat(events.getLast().get("changes").toString()).contains("新增字段「规格」", "调整字段「成本价」")
                .doesNotContain("动作");
    }

    @Test
    void newActionsGetAnEmptyRoleInsteadOfFailingValidation() {
        var goods = new Module("item", "物品资料", List.of(
                new Field("name", "名称", Kind.TEXT, true, List.of(), null),
                new Field("stock", "库存数量", Kind.NUMBER, false, List.of(), null)),
                List.of("启用"), List.of(), "", "", Scope.ALL);
        var result = converse(new Definition(1, "进销存", List.of(goods)), null, """
                {"reply":"已添加入库单","modules":[{"id":"inbound","name":"入库单","fields":[
                 {"id":"warehouse","label":"仓库","type":"TEXT","required":true},
                 {"id":"lines","label":"明细","type":"DETAIL","required":true,"columns":[
                  {"id":"goods","label":"物品","type":"REFERENCE","target":"item","required":true},
                  {"id":"qty","label":"数量","type":"NUMBER","required":true}]}],
                 "states":["草稿","完成"],
                 "actions":[{"name":"确认入库","from":"草稿","to":"完成","when":null,
                  "effects":[{"type":"UPDATE","module":"item","each":"lines","record":"line.goods",
                    "set":[{"field":"stock","op":"ADD","value":"line.qty"}]}]}]}]}
                """);
        var inbound = result.modules().get(1);
        assertThat(inbound.actions()).hasSize(1);
        assertThat(inbound.actions().getFirst().role()).isEmpty();
        assertThat(inbound.actions().getFirst().effects().getFirst().set().getFirst().op()).isEqualTo(Op.ADD);
        assertThat(events).extracting(e -> e.get("type")).doesNotContain("issues");
    }

    @Test
    void keepsExistingActionRoleAndDefaultsOnlyNewOnes() {
        var doc = new Module("doc", "单据", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("草稿", "完成"), List.of(new Action("完成", "草稿", "完成", "仓管", null, null, null)),
                "*", "*", Scope.ALL);
        var result = converse(new Definition(1, "进销存", List.of(doc)), null, """
                {"reply":"加撤销","modules":[{"id":"doc","name":"单据","fields":[
                 {"id":"name","label":"名称"}],"states":["草稿","完成"],
                 "actions":[{"name":"完成","from":"草稿","to":"完成","when":null,"role":"其他人"},
                  {"name":"撤销","from":"完成","to":"草稿","when":null,"role":"其他人"}]}]}
                """);
        var actions = result.modules().getFirst().actions();
        assertThat(actions).extracting(Action::name).containsExactly("完成", "撤销");
        assertThat(actions).extracting(Action::role).containsExactly("仓管", "");
    }

    @Test
    void namesTheOffendingFieldAndIdWhenAnIdentifierIsInvalid() {
        var goods = new Module("item", "物品资料", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "", "", Scope.ALL);
        var queue = new ArrayDeque<>(List.of("""
                {"reply":"加规格","modules":[{"id":"item","name":"物品资料","fields":[
                 {"id":"name","label":"名称"},{"id":"specName","label":"规格","type":"TEXT"}],
                 "states":["启用"],"actions":[]}]}
                """, """
                {"reply":"改为小写","modules":[{"id":"item","name":"物品资料","fields":[
                 {"id":"name","label":"名称"},{"id":"spec_name","label":"规格","type":"TEXT"}],
                 "states":["启用"],"actions":[]}]}
                """));
        var request = new DesignChat.Request(null, new Definition(1, "进销存", List.of(goods)), List.of(
                new DesignChat.Message("user", "给物品资料加规格")), true);
        new DesignChat(mapper, request, null, 1, (turns, thinking, delta) -> {
            delta.accept(new ModelDrafts.Delta(true, "分析需求"));
            return new ModelDrafts.Completion(queue.remove(), false);
        }, events::add).run();
        assertThat(events).extracting(e -> e.get("type"))
                .containsExactly("attempt", "thinking", "issues", "attempt", "thinking", "result");
        assertThat(events.get(2).get("list").toString())
                .contains("模块「物品资料」（item）", "字段「规格」的标识「specName」", "须以小写字母开头");
    }

    @Test
    void buildsPerWarehouseStockWithBalanceKeysAndPosts() {
        var goods = new Module("item", "物品资料", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "", "", Scope.ALL);
        var house = new Module("warehouse", "仓库资料", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "", "", Scope.ALL);
        var result = converse(new Definition(1, "仓库管理", List.of(goods, house)), null, """
                {"reply":"已加库存台账和入库单","modules":[
                 {"id":"stock","name":"库存台账","fields":[
                   {"id":"item","label":"物品","type":"REFERENCE","target":"item","required":true},
                   {"id":"warehouse","label":"仓库","type":"REFERENCE","target":"warehouse","required":true},
                   {"id":"stock_qty","label":"库存数量","type":"NUMBER"}],
                  "states":["启用"],"actions":[],"balance":{"keys":["item","warehouse"]}},
                 {"id":"inbound","name":"入库单","fields":[
                   {"id":"warehouse","label":"入库仓库","type":"REFERENCE","target":"warehouse","required":true},
                   {"id":"lines","label":"明细","type":"DETAIL","required":true,"columns":[
                     {"id":"item","label":"物品","type":"REFERENCE","target":"item","required":true},
                     {"id":"qty","label":"数量","type":"NUMBER","required":true}]}],
                  "states":["草稿","完成"],"actions":[
                   {"name":"完成入库","from":"草稿","to":"完成","when":null,
                    "effects":[{"type":"UPDATE","module":"stock","each":"lines",
                      "keys":{"item":"line.item","warehouse":"warehouse"},"create":true,
                      "set":[{"field":"stock_qty","op":"ADD","value":"line.qty"}]}]},
                   {"name":"撤销入库","from":"完成","to":"草稿","when":null,"effects":[{"type":"REVERSE"}]}]}]}
                """);
        var stock = result.modules().stream().filter(m -> m.id().equals("stock")).findFirst().orElseThrow();
        assertThat(stock.balance().keys()).containsExactly("item", "warehouse");
        assertThat(stock.scope()).isEqualTo(Scope.ALL);
        var inbound = result.modules().stream().filter(m -> m.id().equals("inbound")).findFirst().orElseThrow();
        assertThat(inbound.actions().getFirst().effects()).hasSize(1);
        assertThat(inbound.actions().getFirst().role()).isEmpty();
        assertThat(inbound.actions().get(1).effects().getFirst().type()).isEqualTo(EffectType.REVERSE);
        assertThat(events).extracting(e -> e.get("type")).doesNotContain("issues");
    }

    @Test
    void keepsDetailColumnSettingsWhenTheModelOnlyNamesThem() {
        var columns = List.of(new Field("goods", "物品", Kind.REFERENCE, true, List.of(), "item"),
                new Field("label", "品名", Kind.TEXT, false, List.of(), null, "", List.of(), null, null, null, null,
                        null, null, new Carry("goods", "name", false), null));
        var purchase = new Module("purchase", "采购单", List.of(
                new Field("lines", "明细", Kind.DETAIL, true, List.of(), null, "", columns, null)),
                List.of("草稿"), List.of(), "*", "*", Scope.ALL);
        var result = converse(new Definition(1, "进销存", List.of(item, purchase)), null, """
                {"reply":"加备注","modules":[{"id":"purchase","name":"采购单","fields":[
                 {"id":"lines","label":"明细","columns":[{"id":"goods","label":"物品"},{"id":"label","label":"品名"},
                 {"id":"note","label":"备注","type":"TEXT"}]}],"states":["草稿"],"actions":[]}]}
                """);
        var changed = result.modules().get(1).fields().getFirst().columns();
        assertThat(changed).hasSize(3);
        assertThat(changed.subList(0, 2)).isEqualTo(columns);
    }

    @Test
    void allowsChangingPublishedStructureAndTellsTheModelAboutImpact() {
        var result = converse(app, app, """
                {"reply":"已删除成本，会影响已有数据。","modules":[{"id":"item","name":"物品资料",
                 "fields":[{"id":"name","label":"名称"}]}]}
                """);
        assertThat(result.modules().getFirst().fields()).extracting(Field::id).containsExactly("name");
        assertThat(events).extracting(e -> e.get("type")).doesNotContain("issues");
        assertThat(events.getLast().get("changes").toString()).contains("删除字段「成本」");
        assertThat(requests.getFirst().getFirst().content()).contains("已发布版本 1", "受影响的记录数");
    }
}
