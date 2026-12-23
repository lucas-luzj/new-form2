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
        assertThat(definition.maintained("stock", "stock_qty")).isTrue();
        assertThat(definition.maintained("item", "name")).isFalse();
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
        var missing = withInbound(Effect.balance("stock", "lines", Map.of("item", "line.item"), true,
                new Assignment("stock_qty", Op.ADD, "line.qty")));
        assertThatThrownBy(missing::validate).hasMessageContaining("全部余额键");

        var mismatched = withInbound(Effect.balance("stock", "lines", Map.of("item", "warehouse", "warehouse", "warehouse"),
                true, new Assignment("stock_qty", Op.ADD, "line.qty")));
        assertThatThrownBy(mismatched::validate).hasMessageContaining("余额键「物品」").hasMessageContaining("不匹配");
    }

    @Test
    void rejectsKeyRewritesNonNumericDeltasAndMixedReversal() {
        var keys = Map.of("item", "line.item", "warehouse", "warehouse");
        assertThatThrownBy(withInbound(Effect.balance("stock", "lines", keys, true,
                new Assignment("item", "line.item")))::validate).hasMessageContaining("不能改写余额键");
        assertThatThrownBy(withInbound(Effect.balance("stock", "lines", keys, true,
                new Assignment("stock_qty", Op.ADD, "line.item")))::validate).hasMessageContaining("增减量须为数字");
        assertThatThrownBy(withInbound(QuantityPostingTest.add("lines", "warehouse"), Effect.reverse())::validate)
                .hasMessageContaining("撤销效果须单独配置");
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

    private static Definition withInbound(Effect... effects) {
        var base = QuantityPostingTest.definition();
        var inbound = base.module("inbound");
        var updated = new Module(inbound.id(), inbound.name(), inbound.fields(), inbound.states(),
                List.of(QuantityPostingTest.action("完成入库", "草稿", "完成", effects)),
                inbound.readRole(), inbound.writeRole(), inbound.scope());
        return new Definition(1, "入库", List.of(base.module("item"), base.module("warehouse"), base.module("stock"),
                updated));
    }
}
