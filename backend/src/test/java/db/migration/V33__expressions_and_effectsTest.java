package db.migration;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

class V33__expressions_and_effectsTest {
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void convertsConditionsAndStockMovement() {
        var definition = (ObjectNode) mapper.readTree("""
                {"modules":[{"fields":[
                    {"id":"kind","type":"TEXT"},
                    {"id":"lines","type":"DETAIL","columns":[{"id":"item","type":"REFERENCE","target":"goods"}]}],
                  "actions":[{"when":{"field":"kind","op":"NE","value":"O'Neil"},
                    "stock":{"direction":"OUT","detail":"lines","item":"item","quantity":"qty","target":"stock"}}]}]}
                """);

        assertThat(V33__expressions_and_effects.convert(definition)).isTrue();

        assertThat(definition.at("/modules/0/actions/0")).isEqualTo(mapper.readTree("""
                {"when":"not empty(kind) and kind != 'O''Neil'",
                 "effects":[{"type":"UPDATE","module":"goods","each":"lines","record":"line.item",
                   "set":[{"field":"stock","op":"SUBTRACT","value":"line.qty"}]}]}
                """));
        assertThat(V33__expressions_and_effects.convert(definition)).isFalse();
    }
}
