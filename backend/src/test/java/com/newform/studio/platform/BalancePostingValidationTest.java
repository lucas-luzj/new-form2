package com.newform.studio.platform;

import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BalancePostingValidationTest {
    @Test
    void acceptsPerWarehouseStockDefinition() {
        var definition = QuantityPostingTest.definition();
        definition.validate();
        assertThat(definition.stockTarget("stock", "stock_qty")).isTrue();
        assertThat(definition.stockTarget("item", "name")).isFalse();
    }

    @Test
    void rejectsRequiredFieldsBeyondBalanceKeys() {
        var item = new Module("item", "物品资料", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("启用"), List.of(), "*", "*", Scope.ALL);
        var stock = new Module("stock", "库存台账", List.of(
                new Field("item", "物品", Kind.REFERENCE, true, List.of(), "item"),
                new Field("note", "备注", Kind.TEXT, true, List.of(), null),
                new Field("stock_qty", "库存数量", Kind.NUMBER, false, List.of(), null)),
                List.of("启用"), List.of(), "*", "*", Scope.ALL, null, null, null, null, List.of(), null,
                new Balance(List.of("item")));
        assertThatThrownBy(() -> new Definition(1, "余额", List.of(item, stock)).validate())
                .hasMessageContaining("余额模块除键字段外不能有必填字段");
    }

    @Test
    void rejectsMissingKeyBindingAndMismatchedTarget() {
        var base = QuantityPostingTest.definition();
        var inbound = base.modules().stream().filter(m -> m.id().equals("inbound")).findFirst().orElseThrow();
        var badKey = replacePost(inbound, new Post("stock", "stock_qty", "lines", "qty", Map.of(),
                Map.of("item", "lines.item")));
        var missing = new Definition(1, "缺键", List.of(base.modules().get(0), base.modules().get(1), base.modules().get(2), badKey));
        assertThatThrownBy(missing::validate).hasMessageContaining("键必须与");

        var badBinding = replacePost(inbound, new Post("stock", "stock_qty", "lines", "qty", Map.of(),
                Map.of("item", "warehouse", "warehouse", "warehouse")));
        var mismatched = new Definition(1, "错键", List.of(base.modules().get(0), base.modules().get(1), base.modules().get(2), badBinding));
        assertThatThrownBy(mismatched::validate).hasMessageContaining("须绑定指向");
    }

    @Test
    void rejectsPostCombinedWithApproval() {
        var base = QuantityPostingTest.definition();
        var inbound = base.modules().stream().filter(m -> m.id().equals("inbound")).findFirst().orElseThrow();
        var post = inbound.actions().getFirst().post();
        var action = new Action("完成入库", "草稿", "完成", "", null, null,
                new Approval("完成", List.of(new Step("主管", false, null))), List.of(), false, null, post);
        var updated = new Module(inbound.id(), inbound.name(), inbound.fields(), inbound.states(), List.of(action),
                inbound.readRole(), inbound.writeRole(), inbound.scope(), null, null, null, null, List.of(), null, null);
        var definition = new Definition(1, "冲突", List.of(base.modules().get(0), base.modules().get(1), base.modules().get(2), updated));
        assertThatThrownBy(definition::validate).hasMessageContaining("数量过账仅支持普通动作");
    }

    @Test
    void requiresBalanceModulesToBeVisibleToEveryone() {
        var base = QuantityPostingTest.definition();
        var stock = base.module("stock");
        var own = new Module(stock.id(), stock.name(), stock.fields(), stock.states(), stock.actions(), stock.readRole(),
                stock.writeRole(), Scope.OWN, null, null, null, null, List.of(), null, stock.balance());
        var definition = new Definition(1, "范围", List.of(base.module("item"), base.module("warehouse"), own));
        assertThatThrownBy(definition::validate).hasMessageContaining("全部记录可见");
    }

    @Test
    void allowsSeveralPostsToOneBalanceFieldButNotExactDuplicates() {
        var base = QuantityPostingTest.definition();
        var inbound = base.module("inbound");
        var in = inbound.actions().getFirst().post().getFirst();
        var out = new Post("stock", "stock_qty", "lines", "qty", Map.of("item", "lines.item", "warehouse", "warehouse"),
                Map.of());
        new Definition(1, "扣料入库", List.of(base.module("item"), base.module("warehouse"), base.module("stock"),
                replacePost(inbound, out, in))).validate();
        var duplicated = new Definition(1, "重复", List.of(base.module("item"), base.module("warehouse"),
                base.module("stock"), replacePost(inbound, in, in)));
        assertThatThrownBy(duplicated::validate).hasMessageContaining("重复配置");
    }

    private static Module replacePost(Module module, Post... posts) {
        var action = new Action("完成入库", "草稿", "完成", "", null, null, null, List.of(), false, null, List.of(posts));
        return new Module(module.id(), module.name(), module.fields(), module.states(), List.of(action),
                module.readRole(), module.writeRole(), module.scope(), null, null, null, null, List.of(), null, null);
    }
}
