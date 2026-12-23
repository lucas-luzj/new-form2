package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Field;
import com.newform.studio.platform.Definition.Module;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 统一表达式：动作与审批节点条件、默认值、校验、关联可选范围、动作取值共用。
 * 表达式中使用字段标识；关联字段可用点号向下取值。空值参与比较大小和运算时结果为空或不成立。
 */
final class Expr {
    static final int MAX_LENGTH = 500;

    enum Kind { NUMBER, TEXT, BOOL, DATE, DATETIME, REF, NULL }

    record Type(Kind kind, String target, List<String> options) {
        static final Type NUMBER = of(Kind.NUMBER);
        static final Type TEXT = of(Kind.TEXT);
        static final Type BOOL = of(Kind.BOOL);
        static final Type DATE = of(Kind.DATE);
        static final Type DATETIME = of(Kind.DATETIME);
        static final Type NULL = of(Kind.NULL);

        static Type of(Kind kind) {
            return new Type(kind, null, List.of());
        }

        static Type ref(String target) {
            return new Type(Kind.REF, target, List.of());
        }

        static Type of(Field f) {
            return switch (f.type()) {
                case NUMBER, FORMULA, DURATION -> NUMBER;
                case DETAIL -> f.total() == null ? null : NUMBER;
                case DATE -> DATE;
                case DATETIME -> DATETIME;
                case REFERENCE -> ref(f.target());
                case CHOICE, STATE -> new Type(Kind.TEXT, null, f.options());
                case TEXT, MEMO, DECISION -> TEXT;
                case FILE -> null;
            };
        }

        boolean compatible(Type other) {
            return kind == Kind.NULL || other.kind == Kind.NULL
                    || kind == other.kind && (kind != Kind.REF || Objects.equals(target, other.target));
        }

        String label() {
            return switch (kind) {
                case NUMBER -> "数字";
                case TEXT -> "文本";
                case BOOL -> "真假";
                case DATE -> "日期";
                case DATETIME -> "日期时间";
                case REF -> "关联记录";
                case NULL -> "空值";
            };
        }
    }

    /** 可取值的一组字段：模块记录（module 非空）或明细行。 */
    record Shape(String module, List<Field> fields, List<String> states) {
        static Shape of(Module module) {
            return new Shape(module.id(), module.fields(), module.states());
        }

        static Shape columns(Field detail) {
            return new Shape(null, detail.columns(), List.of());
        }
    }

    record Env(Definition app, Shape self, Map<String, Shape> roots) {
        static Env of(Definition app, Module module) {
            return new Env(app, Shape.of(module), Map.of());
        }

        Env with(String name, Shape shape) {
            var next = new java.util.HashMap<>(roots);
            next.put(name, shape);
            return new Env(app, self, Map.copyOf(next));
        }
    }

    /** 运行时的一条记录或明细行；值以界面字符串形式保存。 */
    record Values(Shape shape, UUID id, String state, Map<String, String> raw,
                  Function<Field, List<Map<String, String>>> lines) {
        static Values line(Field detail, Map<String, String> line) {
            return new Values(Shape.columns(detail), null, null, line, null);
        }
    }

    interface Loader {
        Values load(String module, UUID record);
    }

    record Context(Definition app, Values self, Map<String, Values> roots, Platform.User user, LocalDateTime now,
                   Loader loader) {
        Context with(String name, Values values) {
            var next = new java.util.HashMap<>(roots);
            next.put(name, values);
            return new Context(app, self, next, user, now, loader);
        }
    }

    private sealed interface Node {}
    private record Literal(Object value) implements Node {}
    private record Path(List<String> parts) implements Node {}
    private record Unary(String op, Node value) implements Node {}
    private record Binary(String op, Node left, Node right) implements Node {}
    private record In(Node value, List<Node> items, boolean negated) implements Node {}
    private record Call(String name, List<Node> args) implements Node {}

    private static final Set<String> BUILTINS = Set.of("if", "coalesce", "empty", "round", "abs", "floor", "ceil",
            "min", "max", "concat", "contains", "startsWith", "len", "today", "now", "user", "role", "department",
            "days", "addDays", "year", "month", "sum", "count", "all", "any");
    private static final Set<String> KEYWORDS = Set.of("and", "or", "not", "in", "true", "false", "null");

    static boolean builtin(String name) {
        return BUILTINS.contains(name) || KEYWORDS.contains(name.toLowerCase(java.util.Locale.ROOT));
    }

    private final String source;
    private final Node root;

    private Expr(String source, Node root) {
        this.source = source;
        this.root = root;
    }

    static Expr parse(String source) {
        if (source == null || source.isBlank()) throw error(source, "表达式不能为空");
        if (source.length() > MAX_LENGTH) throw error(source.substring(0, 40) + "…", "表达式最多 " + MAX_LENGTH + " 字");
        var parser = new Parser(source);
        var node = parser.or();
        if (parser.peek() != null) throw error(source, "多余的内容「" + parser.peek() + "」");
        return new Expr(source, node);
    }

    String source() {
        return source;
    }

    /** 整个表达式是文本字面量时返回其内容。 */
    String literal() {
        return root instanceof Literal(Object value) && value instanceof String text ? text : null;
    }

    Type check(Env env) {
        return new Checker(env).check(root);
    }

    /** 检查结果须为真假值，用于条件。 */
    void condition(Env env) {
        var type = check(env);
        if (type.kind != Kind.BOOL && type.kind != Kind.NULL) throw error(source, "条件须得出是或否，实际为" + type.label());
    }

    Object eval(Context context) {
        return new Evaluator(context).eval(root);
    }

    boolean test(Context context) {
        return Boolean.TRUE.equals(eval(context));
    }

    /** 引用到的字段标识。scope 为 null 表示不带前缀的引用，否则为指定前缀下的引用。 */
    Set<String> references(String scope) {
        var found = new LinkedHashSet<String>();
        collect(root, scope, found);
        return found;
    }

    private static void collect(Node node, String scope, Set<String> found) {
        switch (node) {
            case Literal l -> {}
            case Path p -> {
                boolean rooted = p.parts.size() > 1 && Set.of("doc", "line", "target").contains(p.parts.getFirst());
                if (scope == null && !rooted) found.add(p.parts.getFirst());
                if (scope != null && rooted && p.parts.getFirst().equals(scope)) found.add(p.parts.get(1));
            }
            case Unary u -> collect(u.value, scope, found);
            case Binary b -> {
                collect(b.left, scope, found);
                collect(b.right, scope, found);
            }
            case In in -> {
                collect(in.value, scope, found);
                in.items.forEach(i -> collect(i, scope, found));
            }
            case Call c -> c.args.forEach(a -> collect(a, scope, found));
        }
    }

    /** 是否依赖关联字段或明细行；没有实际记录时无法求值。 */
    boolean needsRecords(List<Field> fields) {
        return needsRecords(root, fields);
    }

    private static boolean needsRecords(Node node, List<Field> fields) {
        return switch (node) {
            case Literal l -> false;
            case Path p -> {
                var key = p.parts.size() > 1 && p.parts.getFirst().equals("doc") ? p.parts.get(1) : p.parts.getFirst();
                yield fields.stream().anyMatch(f -> f.id().equals(key) && f.type() == Definition.Kind.REFERENCE);
            }
            case Unary u -> needsRecords(u.value, fields);
            case Binary b -> needsRecords(b.left, fields) || needsRecords(b.right, fields);
            case In in -> needsRecords(in.value, fields) || in.items.stream().anyMatch(i -> needsRecords(i, fields));
            case Call c -> Set.of("sum", "count", "all", "any").contains(c.name)
                    || c.args.stream().anyMatch(a -> needsRecords(a, fields));
        };
    }

    static String format(Object value) {
        return switch (value) {
            case null -> null;
            case BigDecimal n -> n.setScale(6, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
            default -> value.toString();
        };
    }

    private static IllegalArgumentException error(String source, String message) {
        return new IllegalArgumentException("表达式「" + source + "」：" + message);
    }

    private static final Pattern TOKEN = Pattern.compile(
            "\\s*(?:(\\d+(?:\\.\\d+)?)|('(?:[^']|'')*'|\"(?:[^\"]|\"\")*\")|([\\p{L}_][\\p{L}\\p{N}_]*)"
                    + "|(\\|\\||&&|==|!=|<>|>=|<=|[=<>!+\\-*/%()\\[\\],.]))");

    private static final class Parser {
        private final String source;
        private final List<String> tokens = new ArrayList<>();
        private int position;
        private int depth;

        Parser(String source) {
            this.source = source;
            var matcher = TOKEN.matcher(source);
            int end = 0;
            while (end < source.length()) {
                if (source.substring(end).isBlank()) break;
                if (!matcher.find(end) || matcher.start() != end) {
                    throw error(source, "无法识别「" + source.substring(end).strip() + "」");
                }
                tokens.add(matcher.group().strip());
                end = matcher.end();
            }
        }

        String peek() {
            return position < tokens.size() ? tokens.get(position) : null;
        }

        private boolean accept(String... options) {
            var next = peek();
            if (next == null) return false;
            for (var option : options) {
                if (next.equalsIgnoreCase(option)) {
                    position++;
                    return true;
                }
            }
            return false;
        }

        private void expect(String token) {
            if (!accept(token)) throw error(source, "缺少「" + token + "」");
        }

        private String next() {
            var token = peek();
            if (token == null) throw error(source, "表达式不完整");
            position++;
            return token;
        }

        Node or() {
            if (++depth > 40) throw error(source, "嵌套层次过深");
            var node = and();
            while (accept("||", "or")) node = new Binary("||", node, and());
            depth--;
            return node;
        }

        private Node and() {
            var node = not();
            while (accept("&&", "and")) node = new Binary("&&", node, not());
            return node;
        }

        private Node not() {
            if (accept("!", "not")) {
                if (++depth > 40) throw error(source, "嵌套层次过深");
                var node = new Unary("!", not());
                depth--;
                return node;
            }
            return comparison();
        }

        private Node comparison() {
            var node = additive();
            var op = peek();
            if (op == null) return node;
            if (accept("==", "=", "!=", "<>", ">", ">=", "<", "<=")) {
                var normalized = switch (op) {
                    case "=" -> "==";
                    case "<>" -> "!=";
                    default -> op;
                };
                return new Binary(normalized, node, additive());
            }
            boolean negated = op.equalsIgnoreCase("not") && position + 1 < tokens.size()
                    && tokens.get(position + 1).equalsIgnoreCase("in");
            if (negated) position++;
            if (accept("in")) {
                var close = accept("[") ? "]" : ")";
                if (close.equals(")")) expect("(");
                var items = new ArrayList<Node>();
                do items.add(additive()); while (accept(","));
                expect(close);
                return new In(node, items, negated);
            }
            return node;
        }

        private Node additive() {
            var node = multiplicative();
            while (true) {
                if (accept("+")) node = new Binary("+", node, multiplicative());
                else if (accept("-")) node = new Binary("-", node, multiplicative());
                else return node;
            }
        }

        private Node multiplicative() {
            var node = unary();
            while (true) {
                if (accept("*")) node = new Binary("*", node, unary());
                else if (accept("/")) node = new Binary("/", node, unary());
                else if (accept("%")) node = new Binary("%", node, unary());
                else return node;
            }
        }

        private Node unary() {
            if (accept("-")) {
                if (++depth > 40) throw error(source, "嵌套层次过深");
                var node = new Unary("-", unary());
                depth--;
                return node;
            }
            return primary();
        }

        private Node primary() {
            var token = next();
            char first = token.charAt(0);
            if (Character.isDigit(first)) return new Literal(new BigDecimal(token));
            if (first == '\'' || first == '"') {
                var quote = String.valueOf(first);
                return new Literal(token.substring(1, token.length() - 1).replace(quote + quote, quote));
            }
            if (token.equals("(")) {
                var node = or();
                expect(")");
                return node;
            }
            if (!Character.isLetter(first) && first != '_') throw error(source, "此处不能使用「" + token + "」");
            var lower = token.toLowerCase(java.util.Locale.ROOT);
            if (lower.equals("true")) return new Literal(true);
            if (lower.equals("false")) return new Literal(false);
            if (lower.equals("null")) return new Literal(null);
            if (KEYWORDS.contains(lower)) throw error(source, "此处不能使用「" + token + "」");
            if (accept("(")) {
                var args = new ArrayList<Node>();
                if (!accept(")")) {
                    do args.add(or()); while (accept(","));
                    expect(")");
                }
                return new Call(token, args);
            }
            var parts = new ArrayList<String>();
            parts.add(token);
            while (accept(".")) {
                var part = next();
                if (!Character.isLetter(part.charAt(0)) && part.charAt(0) != '_') throw error(source, "点号后须为字段标识");
                parts.add(part);
            }
            if (parts.size() > 5) throw error(source, "关联取值最多 5 层");
            return new Path(List.copyOf(parts));
        }
    }

    private final class Checker {
        private final Env env;

        Checker(Env env) {
            this.env = env;
        }

        private Type check(Node node) {
            return switch (node) {
                case Literal l -> l.value == null ? Type.NULL : l.value instanceof BigDecimal ? Type.NUMBER
                        : l.value instanceof Boolean ? Type.BOOL : Type.TEXT;
                case Path p -> path(p);
                case Unary u -> {
                    var type = check(u.value);
                    var expected = u.op.equals("!") ? Type.BOOL : Type.NUMBER;
                    requireType(type, expected);
                    yield expected;
                }
                case Binary b -> binary(b);
                case In in -> {
                    var value = check(in.value);
                    for (var item : in.items) match(in.value, value, item, check(item));
                    yield Type.BOOL;
                }
                case Call c -> call(c);
            };
        }

        private Type binary(Binary b) {
            var left = check(b.left);
            var right = check(b.right);
            return switch (b.op) {
                case "||", "&&" -> {
                    requireType(left, Type.BOOL);
                    requireType(right, Type.BOOL);
                    yield Type.BOOL;
                }
                case "==", "!=" -> {
                    match(b.left, left, b.right, right);
                    yield Type.BOOL;
                }
                case ">", ">=", "<", "<=" -> {
                    match(b.left, left, b.right, right);
                    var kind = left.kind == Kind.NULL || literalCoerced(b.left, left, right) ? right.kind : left.kind;
                    if (kind != Kind.NUMBER && kind != Kind.DATE && kind != Kind.DATETIME && kind != Kind.NULL) {
                        throw error(source, "只有数字、日期能比较大小");
                    }
                    yield Type.BOOL;
                }
                default -> {
                    requireType(left, Type.NUMBER);
                    requireType(right, Type.NUMBER);
                    yield Type.NUMBER;
                }
            };
        }

        /** 文本常量与日期、日期时间比较时按目标类型解释，与选项字段比较时必须是已有选项。 */
        private void match(Node leftNode, Type left, Node rightNode, Type right) {
            if (literalCoerced(leftNode, left, right) || literalCoerced(rightNode, right, left)) return;
            if (!left.compatible(right)) throw error(source, "不能比较" + left.label() + "和" + right.label());
            option(leftNode, right);
            option(rightNode, left);
        }

        private boolean literalCoerced(Node node, Type type, Type other) {
            if (type.kind != Kind.TEXT || other.kind != Kind.DATE && other.kind != Kind.DATETIME) return false;
            if (!(node instanceof Literal l) || !(l.value instanceof String text)) return false;
            try {
                if (other.kind == Kind.DATE) LocalDate.parse(text);
                else LocalDateTime.parse(text.replace(' ', 'T'));
            } catch (DateTimeParseException e) {
                throw error(source, "「" + text + "」不是有效的" + other.label());
            }
            return true;
        }

        private void option(Node node, Type other) {
            if (other.options.isEmpty() || !(node instanceof Literal l) || !(l.value instanceof String text)) return;
            if (!other.options.contains(text)) {
                throw error(source, "「" + text + "」不在可选值 " + String.join("、", other.options) + " 中");
            }
        }

        private void requireType(Type actual, Type expected) {
            if (actual.kind != Kind.NULL && actual.kind != expected.kind) {
                throw error(source, "需要" + expected.label() + "，实际为" + actual.label());
            }
        }

        private Type path(Path path) {
            var parts = path.parts;
            var shape = env.self;
            int index = 0;
            if (parts.size() > 1 && env.roots.containsKey(parts.getFirst())) {
                shape = env.roots.get(parts.getFirst());
                index = 1;
            }
            while (true) {
                var key = parts.get(index);
                boolean last = index == parts.size() - 1;
                var field = shape.fields.stream().filter(f -> f.id().equals(key)).findFirst().orElse(null);
                if (field == null) {
                    if (last && key.equals("state") && !shape.states.isEmpty()) {
                        return new Type(Kind.TEXT, null, shape.states);
                    }
                    if (last && key.equals("id") && shape.module != null) return Type.ref(shape.module);
                    throw error(source, "字段「" + key + "」不存在");
                }
                if (field.type() == Definition.Kind.FILE) throw error(source, "不能引用附件字段「" + field.label() + "」");
                if (last) {
                    var type = Type.of(field);
                    if (type == null) throw error(source, "明细「" + field.label() + "」没有合计列，请使用 sum/count/all/any");
                    return type;
                }
                if (field.type() != Definition.Kind.REFERENCE) {
                    throw error(source, field.type() == Definition.Kind.DETAIL
                            ? "明细「" + field.label() + "」请使用 sum/count/all/any 读取"
                            : "「" + field.label() + "」不是关联字段，不能用点号取值");
                }
                shape = Shape.of(env.app.module(field.target()));
                index++;
            }
        }

        private Field detail(Node node) {
            if (node instanceof Path p) {
                var shape = env.self;
                var parts = p.parts;
                if (parts.size() == 2 && env.roots.containsKey(parts.getFirst())) {
                    shape = env.roots.get(parts.getFirst());
                    parts = parts.subList(1, 2);
                }
                if (parts.size() == 1) {
                    var key = parts.getFirst();
                    var field = shape.fields.stream().filter(f -> f.id().equals(key)).findFirst().orElse(null);
                    if (field != null && field.type() == Definition.Kind.DETAIL) return field;
                }
            }
            throw error(source, "请指定明细字段");
        }

        private Type call(Call c) {
            var args = c.args;
            switch (c.name) {
                case "if" -> {
                    count(c, 3, 3);
                    requireType(check(args.get(0)), Type.BOOL);
                    var yes = check(args.get(1));
                    var no = check(args.get(2));
                    match(args.get(1), yes, args.get(2), no);
                    if (isTemporal(yes) || isTemporal(no)) return isTemporal(yes) ? yes : no;
                    return yes.kind == Kind.NULL ? no : yes;
                }
                case "coalesce" -> {
                    count(c, 2, 10);
                    var types = args.stream().map(this::check).toList();
                    var result = branchType(types);
                    for (int i = 0; i < args.size(); i++) {
                        var type = types.get(i);
                        if (!literalCoerced(args.get(i), type, result) && !result.compatible(type)) {
                            throw error(source, "coalesce 的参数类型须一致");
                        }
                    }
                    return result;
                }
                case "empty" -> {
                    count(c, 1, 1);
                    check(args.getFirst());
                    return Type.BOOL;
                }
                case "round" -> {
                    count(c, 1, 2);
                    args.forEach(a -> requireType(check(a), Type.NUMBER));
                    return Type.NUMBER;
                }
                case "abs", "floor", "ceil" -> {
                    count(c, 1, 1);
                    requireType(check(args.getFirst()), Type.NUMBER);
                    return Type.NUMBER;
                }
                case "min", "max" -> {
                    count(c, 2, 10);
                    var types = args.stream().map(this::check).toList();
                    var result = branchType(types);
                    for (int i = 0; i < args.size(); i++) {
                        var type = types.get(i);
                        boolean coerced = literalCoerced(args.get(i), type, result);
                        if (!coerced && (!result.compatible(type) || type.kind != Kind.NUMBER && !isTemporal(type)
                                && type.kind != Kind.NULL)) {
                            throw error(source, c.name + " 的参数须为同一类数字或日期");
                        }
                    }
                    return result;
                }
                case "concat" -> {
                    count(c, 1, 20);
                    for (var arg : args) {
                        if (check(arg).kind == Kind.REF) throw error(source, "拼接关联记录请取其文本字段");
                    }
                    return Type.TEXT;
                }
                case "contains", "startsWith" -> {
                    count(c, 2, 2);
                    args.forEach(a -> requireType(check(a), Type.TEXT));
                    return Type.BOOL;
                }
                case "len" -> {
                    count(c, 1, 1);
                    requireType(check(args.getFirst()), Type.TEXT);
                    return Type.NUMBER;
                }
                case "today" -> {
                    count(c, 0, 0);
                    return Type.DATE;
                }
                case "now" -> {
                    count(c, 0, 0);
                    return Type.DATETIME;
                }
                case "user", "role", "department" -> {
                    count(c, 0, 0);
                    return Type.TEXT;
                }
                case "days" -> {
                    count(c, 2, 2);
                    args.forEach(a -> temporal(check(a)));
                    return Type.NUMBER;
                }
                case "addDays" -> {
                    count(c, 2, 2);
                    var date = check(args.get(0));
                    temporal(date);
                    requireType(check(args.get(1)), Type.NUMBER);
                    return date;
                }
                case "year", "month" -> {
                    count(c, 1, 1);
                    temporal(check(args.getFirst()));
                    return Type.NUMBER;
                }
                case "sum" -> {
                    count(c, 1, 2);
                    if (args.size() == 1) {
                        if (!(args.getFirst() instanceof Path p) || p.parts.size() < 2) {
                            throw error(source, "sum 的写法为 sum(明细.数字列) 或 sum(明细, 每行算式)");
                        }
                        var lines = detail(new Path(p.parts.subList(0, p.parts.size() - 1)));
                        var column = lines.columns().stream().filter(f -> f.id().equals(p.parts.getLast())).findFirst()
                                .orElseThrow(() -> error(source, "明细列不存在"));
                        if (!column.numeric()) throw error(source, "只能汇总数字列");
                    } else {
                        var lines = detail(args.get(0));
                        requireType(new Checker(env.with("line", Shape.columns(lines))).check(args.get(1)), Type.NUMBER);
                    }
                    return Type.NUMBER;
                }
                case "count" -> {
                    count(c, 1, 1);
                    detail(args.getFirst());
                    return Type.NUMBER;
                }
                case "all", "any" -> {
                    count(c, 2, 2);
                    var lines = detail(args.get(0));
                    requireType(new Checker(env.with("line", Shape.columns(lines))).check(args.get(1)), Type.BOOL);
                    return Type.BOOL;
                }
                default -> {
                    var function = Extensions.function(c.name);
                    if (function == null) throw error(source, "未知函数 " + c.name);
                    count(c, function.parameters().size(), function.parameters().size());
                    for (int i = 0; i < args.size(); i++) {
                        var type = check(args.get(i));
                        var expected = Type.of(Kind.valueOf(function.parameters().get(i).name()));
                        requireType(type, expected);
                    }
                    return Type.of(Kind.valueOf(function.result().name()));
                }
            }
        }

        private boolean isTemporal(Type type) {
            return type.kind == Kind.DATE || type.kind == Kind.DATETIME;
        }

        /** 合并多个分支的结果类型：有日期分支时取日期（文本常量按日期解释），与分支顺序无关。 */
        private Type branchType(List<Type> types) {
            return types.stream().filter(this::isTemporal).findFirst()
                    .or(() -> types.stream().filter(t -> t.kind != Kind.NULL).findFirst())
                    .orElse(Type.NULL);
        }

        private void temporal(Type type) {
            if (!isTemporal(type) && type.kind != Kind.NULL) {
                throw error(source, "需要日期，实际为" + type.label());
            }
        }

        private void count(Call c, int min, int max) {
            if (c.args.size() < min || c.args.size() > max) {
                throw error(source, c.name + (min == max ? " 需要 " + min + " 个参数" : " 需要 " + min + " 至 " + max + " 个参数"));
            }
        }
    }

    private final class Evaluator {
        private final Context context;

        Evaluator(Context context) {
            this.context = context;
        }

        private Object eval(Node node) {
            return switch (node) {
                case Literal l -> l.value;
                case Path p -> path(p);
                case Unary u -> {
                    var value = eval(u.value);
                    if (u.op.equals("!")) yield !Boolean.TRUE.equals(value);
                    yield value == null ? null : number(value).negate();
                }
                case Binary b -> binary(b);
                case In in -> {
                    var value = eval(in.value);
                    boolean found = in.items.stream().anyMatch(item -> equal(value, eval(item)));
                    yield found != in.negated;
                }
                case Call c -> call(c);
            };
        }

        private Object binary(Binary b) {
            if (b.op.equals("||")) return Boolean.TRUE.equals(eval(b.left)) || Boolean.TRUE.equals(eval(b.right));
            if (b.op.equals("&&")) return Boolean.TRUE.equals(eval(b.left)) && Boolean.TRUE.equals(eval(b.right));
            var left = eval(b.left);
            var right = eval(b.right);
            return switch (b.op) {
                case "==" -> equal(left, right);
                case "!=" -> !equal(left, right);
                case ">", ">=", "<", "<=" -> {
                    if (left == null || right == null) yield false;
                    int diff = compare(left, right);
                    yield switch (b.op) {
                        case ">" -> diff > 0;
                        case ">=" -> diff >= 0;
                        case "<" -> diff < 0;
                        default -> diff <= 0;
                    };
                }
                default -> {
                    if (left == null || right == null) yield null;
                    var x = number(left);
                    var y = number(right);
                    var result = switch (b.op) {
                        case "+" -> x.add(y);
                        case "-" -> x.subtract(y);
                        case "*" -> x.multiply(y);
                        default -> {
                            if (y.signum() == 0) throw error(source, "除数不能为零");
                            yield b.op.equals("/") ? x.divide(y, 6, RoundingMode.HALF_UP) : x.remainder(y);
                        }
                    };
                    yield bounded(result);
                }
            };
        }

        private BigDecimal bounded(BigDecimal value) {
            if (value.precision() - value.scale() > 30) throw error(source, "计算结果超出范围");
            return value.scale() > 12 ? value.setScale(12, RoundingMode.HALF_UP) : value;
        }

        private BigDecimal number(Object value) {
            return (BigDecimal) value;
        }

        private boolean equal(Object left, Object right) {
            if (left == null || right == null) return left == null && right == null;
            if (left.getClass() == right.getClass() && !(left instanceof BigDecimal)) return left.equals(right);
            return compare(left, right) == 0;
        }

        @SuppressWarnings("unchecked")
        private int compare(Object left, Object right) {
            if (left instanceof String s && right instanceof LocalDate) left = LocalDate.parse(s);
            if (right instanceof String s && left instanceof LocalDate) right = LocalDate.parse(s);
            if (left instanceof String s && right instanceof LocalDateTime) left = LocalDateTime.parse(s.replace(' ', 'T'));
            if (right instanceof String s && left instanceof LocalDateTime) right = LocalDateTime.parse(s.replace(' ', 'T'));
            if (left.getClass() != right.getClass()) return 1;
            return ((Comparable<Object>) left).compareTo(right);
        }

        private Object path(Path path) {
            var parts = path.parts;
            var values = context.self;
            int index = 0;
            if (parts.size() > 1 && context.roots.containsKey(parts.getFirst())) {
                values = context.roots.get(parts.getFirst());
                index = 1;
            }
            while (values != null) {
                var key = parts.get(index);
                boolean last = index == parts.size() - 1;
                var field = values.shape.fields.stream().filter(f -> f.id().equals(key)).findFirst().orElse(null);
                if (field == null) {
                    if (key.equals("state")) return values.state;
                    if (key.equals("id")) return values.id;
                    return null;
                }
                var raw = values.raw.get(key);
                if (raw == null || raw.isBlank()) return null;
                if (last) return parsed(field, raw);
                var id = UUID.fromString(raw);
                values = context.loader == null ? null : context.loader.load(field.target(), id);
                index++;
            }
            return null;
        }

        private Object parsed(Field field, String raw) {
            return switch (field.type()) {
                case NUMBER, FORMULA, DURATION, DETAIL -> new BigDecimal(raw);
                case DATE -> LocalDate.parse(raw);
                case DATETIME -> LocalDateTime.parse(raw.replace(' ', 'T'));
                case REFERENCE -> UUID.fromString(raw);
                default -> raw;
            };
        }

        private List<Values> lines(Node node) {
            var parts = ((Path) node).parts;
            var values = context.self;
            if (parts.size() == 2 && context.roots.containsKey(parts.getFirst())) {
                values = context.roots.get(parts.getFirst());
                parts = parts.subList(1, 2);
            }
            var key = parts.getFirst();
            var field = values.shape.fields.stream().filter(f -> f.id().equals(key)).findFirst().orElse(null);
            if (field == null || values.lines == null) return List.of();
            return values.lines.apply(field).stream().map(line -> Values.line(field, line)).toList();
        }

        private Object with(Values line, Node node) {
            return new Evaluator(context.with("line", line)).eval(node);
        }

        private Object call(Call c) {
            var args = c.args;
            return switch (c.name) {
                case "if" -> Boolean.TRUE.equals(eval(args.get(0))) ? eval(args.get(1)) : eval(args.get(2));
                case "coalesce" -> {
                    Object result = null;
                    for (var arg : args) {
                        result = eval(arg);
                        if (result != null && !"".equals(result)) break;
                    }
                    yield result;
                }
                case "empty" -> {
                    var value = eval(args.getFirst());
                    yield value == null || "".equals(value);
                }
                case "round" -> {
                    var value = eval(args.getFirst());
                    var digits = args.size() > 1 ? eval(args.get(1)) : BigDecimal.ZERO;
                    yield value == null || digits == null ? null
                            : number(value).setScale(Math.max(0, Math.min(6, number(digits).intValue())), RoundingMode.HALF_UP);
                }
                case "abs", "floor", "ceil" -> {
                    var value = eval(args.getFirst());
                    if (value == null) yield null;
                    yield switch (c.name) {
                        case "abs" -> number(value).abs();
                        case "floor" -> number(value).setScale(0, RoundingMode.FLOOR);
                        default -> number(value).setScale(0, RoundingMode.CEILING);
                    };
                }
                case "min", "max" -> {
                    Object result = null;
                    for (var arg : args) {
                        var value = eval(arg);
                        if (value == null) yield null;
                        if (result == null || (c.name.equals("min") ? compare(value, result) < 0 : compare(value, result) > 0)) {
                            result = value;
                        }
                    }
                    yield result;
                }
                case "concat" -> {
                    var text = new StringBuilder();
                    for (var arg : args) {
                        var value = eval(arg);
                        if (value != null) text.append(format(value));
                        if (text.length() > 4000) throw error(source, "拼接结果过长");
                    }
                    yield text.toString();
                }
                case "contains", "startsWith" -> {
                    var text = (String) eval(args.get(0));
                    var part = (String) eval(args.get(1));
                    yield text != null && part != null
                            && (c.name.equals("contains") ? text.contains(part) : text.startsWith(part));
                }
                case "len" -> {
                    var text = (String) eval(args.getFirst());
                    yield text == null ? null : BigDecimal.valueOf(text.length());
                }
                case "today" -> context.now.toLocalDate();
                case "now" -> context.now.withNano(0);
                case "user" -> context.user == null ? null : context.user.login();
                case "role" -> context.user == null ? null : context.user.role();
                case "department" -> context.user == null ? null : context.user.department();
                case "days" -> {
                    var from = eval(args.get(0));
                    var to = eval(args.get(1));
                    yield from == null || to == null ? null
                            : BigDecimal.valueOf(ChronoUnit.DAYS.between(date(from), date(to)));
                }
                case "addDays" -> {
                    var from = eval(args.get(0));
                    var days = eval(args.get(1));
                    if (from == null || days == null) yield null;
                    long amount = number(days).setScale(0, RoundingMode.DOWN).longValue();
                    if (Math.abs(amount) > 100_000) throw error(source, "日期偏移过大");
                    yield temporal(from) instanceof LocalDateTime time ? time.plusDays(amount) : date(from).plusDays(amount);
                }
                case "year", "month" -> {
                    var value = eval(args.getFirst());
                    yield value == null ? null : BigDecimal.valueOf(c.name.equals("year")
                            ? date(value).getYear() : date(value).getMonthValue());
                }
                case "sum" -> {
                    var total = BigDecimal.ZERO;
                    if (args.size() == 1) {
                        var parts = ((Path) args.getFirst()).parts;
                        var column = parts.getLast();
                        for (var line : lines(new Path(parts.subList(0, parts.size() - 1)))) {
                            var raw = line.raw.get(column);
                            if (raw != null && !raw.isBlank()) total = total.add(new BigDecimal(raw));
                        }
                    } else {
                        for (var line : lines(args.get(0))) {
                            var value = with(line, args.get(1));
                            if (value != null) total = total.add(number(value));
                        }
                    }
                    yield bounded(total);
                }
                case "count" -> BigDecimal.valueOf(lines(args.getFirst()).size());
                case "all" -> lines(args.get(0)).stream().allMatch(line -> Boolean.TRUE.equals(with(line, args.get(1))));
                case "any" -> lines(args.get(0)).stream().anyMatch(line -> Boolean.TRUE.equals(with(line, args.get(1))));
                default -> extension(c);
            };
        }

        private LocalDate date(Object value) {
            return temporal(value) instanceof LocalDateTime time ? time.toLocalDate() : (LocalDate) temporal(value);
        }

        /** if/coalesce 等分支可能直接返回日期文本常量。 */
        private Object temporal(Object value) {
            if (!(value instanceof String text)) return value;
            return text.length() > 10 ? LocalDateTime.parse(text.replace(' ', 'T')) : LocalDate.parse(text);
        }

        private Object extension(Call c) {
            var function = Extensions.function(c.name);
            if (function == null) throw error(source, "扩展函数 " + c.name + " 未部署");
            var values = new ArrayList<>();
            for (var arg : c.args) {
                var value = eval(arg);
                if (value == null) return null;
                values.add(value);
            }
            var result = function.apply(List.copyOf(values));
            if (result == null) return null;
            boolean valid = switch (function.result()) {
                case NUMBER -> result instanceof BigDecimal;
                case TEXT -> result instanceof String;
                case BOOL -> result instanceof Boolean;
                case DATE -> result instanceof LocalDate;
                case DATETIME -> result instanceof LocalDateTime;
            };
            if (!valid) throw new IllegalStateException("扩展函数 " + c.name + " 返回类型与声明不符");
            return result;
        }
    }
}
