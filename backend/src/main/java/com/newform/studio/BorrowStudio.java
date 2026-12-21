package com.newform.studio;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;

@Service
class BorrowStudio {
    record Question(String code, String field, String message) {}
    record Comparison(boolean first, int days, String baseline, String candidate) {}
    record Preview(BorrowSpec spec, List<Question> questions, String summary, List<Comparison> cases) {}

    private final JsonMapper mapper;
    private final JsonNode contract;
    private final Schema schema;

    BorrowStudio(JsonMapper mapper) throws IOException {
        this.mapper = mapper;
        try (var input = new ClassPathResource("borrow.schema.json").getInputStream()) {
            contract = mapper.readTree(input);
        }
        schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(contract);
    }

    String schemaText() {
        return contract.toString();
    }

    Preview preview(JsonNode input) {
        var errors = schema.validate(input);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("定义格式不符合借还合约，请检查字段：" + errors.getFirst().getInstanceLocation());
        }
        var questions = input.properties().stream()
                .filter(entry -> entry.getValue().isNull())
                .map(entry -> new Question("E050", entry.getKey(),
                        contract.path("properties").path(entry.getKey()).path("description").asString()))
                .toList();
        var spec = mapper.treeToValue(input, BorrowSpec.class);
        if (!questions.isEmpty()) {
            return new Preview(spec, questions, "请补齐待确认项，再预演延期规则。", List.of());
        }
        return new Preview(spec, List.of(), spec.describe(), List.of(
                new Comparison(true, 3, "直接办理", spec.route(true, 3)),
                new Comparison(true, 4, "直接办理", spec.route(true, 4)),
                new Comparison(true, 7, "直接办理", spec.route(true, 7)),
                new Comparison(true, 8, "主管审批", spec.route(true, 8)),
                new Comparison(false, 1, "主管审批", spec.route(false, 1))));
    }
}
