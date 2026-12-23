package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 把已存定义改为表达式条件和动作效果，库存过账流水并入效果流水。 */
public class V33__expressions_and_effects extends BaseJavaMigration {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Map<String, String> OPERATORS = Map.of(
            "EQ", "==", "NE", "!=", "GT", ">", "GE", ">=", "LT", "<", "LE", "<=");
    private static final Set<String> NUMERIC = Set.of("NUMBER", "FORMULA", "DURATION", "DETAIL");

    @Override
    public void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        rewrite(connection, "select id, 0, draft::text from nf_app",
                "update nf_app set draft=?::jsonb where id=? and ?=0");
        rewrite(connection, "select app_id, version, definition::text from nf_release",
                "update nf_release set definition=?::jsonb where app_id=? and version=?");
        try (var statement = connection.createStatement()) {
            // 发布审查中的候选定义是临时数据，旧格式无法继续审批。
            statement.execute("delete from nf_release_review");
            statement.execute("""
                    insert into nf_effect(id, app_id, release, source_module, source_id, source_revision, source_label,
                        action, target_module, target_id, target_revision, line_no, kind, field_id, delta, checked,
                        reverses, actor, occurred_at)
                    overriding system value
                    select id, app_id, release, source_module, source_id, source_revision, source_label,
                        action, target_module, target_id, target_revision, line_no, 'ADD', field_id, delta, true,
                        reverses, actor, occurred_at
                    from nf_stock_move order by id
                    """);
            statement.execute("""
                    select setval(pg_get_serial_sequence('nf_effect', 'id'), coalesce(max(id), 0) + 1, false)
                    from nf_effect
                    """);
            statement.execute("drop table nf_stock_move");
        }
    }

    private static void rewrite(Connection connection, String select, String update) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(select);
             var write = connection.prepareStatement(update)) {
            while (rows.next()) {
                var definition = (ObjectNode) MAPPER.readTree(rows.getString(3));
                if (!convert(definition)) continue;
                write.setString(1, MAPPER.writeValueAsString(definition));
                write.setObject(2, rows.getObject(1));
                write.setInt(3, rows.getInt(2));
                write.executeUpdate();
            }
        }
    }

    static boolean convert(ObjectNode definition) {
        boolean changed = false;
        for (var module : definition.path("modules")) {
            for (var node : module.path("actions")) {
                if (!(node instanceof ObjectNode action)) continue;
                changed |= condition(module, action);
                for (var step : action.path("approval").path("steps")) {
                    if (step instanceof ObjectNode s) changed |= condition(module, s);
                }
                if (action.has("stock") || action.has("post")) {
                    var effects = MAPPER.createArrayNode();
                    if (action.path("stock") instanceof ObjectNode stock) stock(module, stock, effects);
                    posts(action.path("post"), effects);
                    action.remove(List.of("stock", "post"));
                    if (!effects.isEmpty()) action.set("effects", effects);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean condition(JsonNode module, ObjectNode owner) {
        if (!(owner.path("when") instanceof ObjectNode rule)) return false;
        var id = rule.path("field").asString();
        var field = find(module.path("fields"), id);
        var raw = rule.path("value").asString("");
        var value = NUMERIC.contains(field.path("type").asString(""))
                ? new BigDecimal(raw.strip()).toPlainString() : "'" + raw.replace("'", "''") + "'";
        var op = rule.path("op").asString();
        var expression = id + " " + OPERATORS.get(op) + " " + value;
        // 旧条件在字段为空时一律不成立。
        owner.put("when", op.equals("NE") ? "not empty(" + id + ") and " + expression : expression);
        return true;
    }

    private static void stock(JsonNode module, ObjectNode stock, ArrayNode effects) {
        if (stock.path("direction").asString().equals("REVERSE")) {
            effects.addObject().put("type", "REVERSE");
            return;
        }
        var detail = stock.path("detail").asString();
        var item = stock.path("item").asString();
        var target = find(find(module.path("fields"), detail).path("columns"), item).path("target").asString();
        var effect = effects.addObject().put("type", "UPDATE").put("module", target).put("each", detail)
                .put("record", "line." + item);
        effect.putArray("set").addObject().put("field", stock.path("target").asString())
                .put("op", stock.path("direction").asString().equals("IN") ? "ADD" : "SUBTRACT")
                .put("value", "line." + stock.path("quantity").asString());
    }

    private static void posts(JsonNode posts, ArrayNode effects) {
        for (var post : posts) {
            if (post.path("reverse").asBoolean(false)) {
                effects.addObject().put("type", "REVERSE");
                continue;
            }
            balance(post, post.path("from"), "SUBTRACT", effects);
            balance(post, post.path("to"), "ADD", effects);
        }
    }

    private static void balance(JsonNode post, JsonNode side, String op, ArrayNode effects) {
        if (side.isEmpty()) return;
        var effect = effects.addObject().put("type", "UPDATE").put("module", post.path("ledger").asString())
                .put("each", post.path("lines").asString()).put("create", op.equals("ADD"));
        var keys = effect.putObject("keys");
        for (var entry : side.properties()) {
            var binding = entry.getValue().asString();
            int dot = binding.indexOf('.');
            keys.put(entry.getKey(), dot < 0 ? binding : "line." + binding.substring(dot + 1));
        }
        effect.putArray("set").addObject().put("field", post.path("field").asString()).put("op", op)
                .put("value", "line." + post.path("quantity").asString());
    }

    private static JsonNode find(JsonNode array, String id) {
        for (var item : array) if (item.path("id").asString("").equals(id)) return item;
        throw new IllegalStateException("无法转换定义：找不到字段 " + id);
    }
}
