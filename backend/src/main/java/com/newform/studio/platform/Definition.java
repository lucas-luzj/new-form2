package com.newform.studio.platform;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public record Definition(int bdl, String name, List<Module> modules, String source, List<Decision> decisions,
                         List<Report> reports, String releaseReviewer, VisitBinding visitBinding) {
    public Definition(int bdl, String name, List<Module> modules, String source, List<Decision> decisions,
                      List<Report> reports, String releaseReviewer) {
        this(bdl, name, modules, source, decisions, reports, releaseReviewer, null);
    }

    public record VisitBinding(String visit, String customer, String customerName, String contact, String date,
                               String estimate, String unit, String promise, String task) {
        void validate(Definition app) {
            var parent = app.module(visit);
            var child = app.module(promise);
            var ref = parent.binding(customer);
            require(ref.type == Kind.REFERENCE && !visit.equals(promise) && !visit.equals(ref.target)
                    && !promise.equals(ref.target), "拜访、客户和承诺必须是三个不同模块");
            require(app.module(ref.target).binding(customerName).type == Kind.TEXT
                    && parent.binding(contact).type == Kind.TEXT && parent.binding(date).type == Kind.DATE
                    && parent.binding(estimate).type == Kind.NUMBER && parent.binding(unit).type == Kind.TEXT
                    && !unit.equals(contact) && child.binding(task).type == Kind.TEXT,
                    "拜访助手须分别绑定客户名称、联系人、拜访日期、估计数量、单位和承诺事项");
            var reminder = child.reminder;
            require(reminder != null && reminder.origin != null && reminder.calendar == null
                    && visit.equals(child.binding(reminder.origin.reference).target)
                    && child.binding(reminder.date).type == Kind.DATE
                    && reminder.state.equals(child.states.getFirst()) && reminder.origin.state.equals(parent.states.getFirst()),
                    "承诺须按原日期提醒，待办与来源状态均选初始状态，来源关联拜访");
            checkInputs(parent, Set.of(customer, contact, date, estimate, unit));
            checkInputs(child, Set.of(task, reminder.origin.reference, reminder.date));
        }

        private static void checkInputs(Module m, Set<String> keys) {
            require(m.claim == null && m.ledger == null && m.allocation == null
                    && m.fields.stream().allMatch(f -> !f.required || keys.contains(f.id)),
                    m.name + "：拜访助手不能绑定领取、分账、分配或有其他必填字段的模块");
        }

        boolean allowed(Definition app, Platform.User user) {
            var parent = app.module(visit);
            var child = app.module(promise);
            return parent.readable(user) && child.readable(user) && user.allows(parent.writeRole)
                    && user.allows(child.writeRole) && app.module(parent.field(customer).target).readable(user);
        }
    }
    public record Decision(String question, String answer, String module, String evidence) {
        public Decision(String question, String answer) {
            this(question, answer, null, null);
        }
    }

    static void checkEvidence(String source, String evidence) {
        require(evidence != null && !evidence.isBlank() && evidence.length() <= 300 && source.contains(evidence),
                "需求依据必须是原始需求中连续的原文，最多 300 字");
    }

    public Definition(int bdl, String name, List<Module> modules) {
        this(bdl, name, modules, "", List.of());
    }

    public Definition(int bdl, String name, List<Module> modules, String source, List<Decision> decisions) {
        this(bdl, name, modules, source, decisions, List.of());
    }

    public Definition(int bdl, String name, List<Module> modules, String source, List<Decision> decisions,
                      List<Report> reports) {
        this(bdl, name, modules, source, decisions, reports, "");
    }

    public Definition {
        if (modules == null) modules = List.of();
        if (source == null) source = "";
        if (decisions == null) decisions = List.of();
        if (reports == null) reports = List.of();
        if (releaseReviewer == null) releaseReviewer = "";
    }

    public enum Kind { TEXT, MEMO, NUMBER, DATE, DATETIME, CHOICE, REFERENCE, DETAIL, FORMULA, DURATION, FILE, DECISION, STATE }
    public enum Format { PDF, PNG, JPEG, TXT }
    public record FilePolicy(List<Format> accept, int maxSizeKB, boolean multiple) {}
    public enum Scope { OWN, DEPARTMENT, ALL }
    public enum Operator { EQ, NE, GT, GE, LT, LE }
    public enum Arithmetic { ADD, SUBTRACT, MULTIPLY, DIVIDE }
    public enum Hit { FIRST, UNIQUE }
    public enum DayUnit { CALENDAR, WORKDAY, HOUR }
    public record Branch(List<Rule> conditions, String result) {}
    public record DecisionTable(Hit hit, List<Branch> rows, String fallback) {
        String evaluate(Module module, Map<String, String> values, String label) {
            String result = null;
            for (var row : rows) {
                if (!row.conditions.stream().allMatch(r -> r.matches(module, values))) continue;
                if (hit == Hit.FIRST) return row.result;
                require(result == null, label + "：唯一命中判断表同时命中多行");
                result = row.result;
            }
            return result == null ? fallback : result;
        }
    }

    public record Formula(String left, Arithmetic op, String right) {
        BigDecimal evaluate(Map<String, String> values) {
            if (!values.containsKey(left) || !values.containsKey(right)) return null;
            var a = new BigDecimal(values.get(left));
            var b = new BigDecimal(values.get(right));
            var result = switch (op) {
                case ADD -> a.add(b);
                case SUBTRACT -> a.subtract(b);
                case MULTIPLY -> a.multiply(b);
                case DIVIDE -> {
                    require(b.signum() != 0, "公式除数不能为零");
                    yield a.divide(b, 6, RoundingMode.HALF_UP);
                }
            };
            result = result.setScale(6, RoundingMode.HALF_UP);
            require(result.precision() <= 24, "计算结果超出 18 位整数范围");
            return result;
        }
    }

    public record DateSpan(String from, String to, DayUnit unit, boolean includeStart, WorkCalendar calendar) {
        BigDecimal evaluate(Map<String, String> values) {
            if (!values.containsKey(from) || !values.containsKey(to)) return null;
            if (unit == DayUnit.HOUR) {
                var first = LocalDateTime.parse(values.get(from).replace(' ', 'T'));
                var last = LocalDateTime.parse(values.get(to).replace(' ', 'T'));
                require(!last.isBefore(first), "结束时间不能早于起始时间");
                var elapsed = java.time.Duration.between(first, last);
                var seconds = BigDecimal.valueOf(elapsed.getSeconds())
                        .add(BigDecimal.valueOf(elapsed.getNano(), 9));
                return seconds.divide(BigDecimal.valueOf(3600), 6, RoundingMode.HALF_UP);
            }
            var first = LocalDate.parse(values.get(from));
            var last = LocalDate.parse(values.get(to));
            require(!last.isBefore(first), "结束日期不能早于起始日期");
            BigDecimal days = switch (unit) {
                case CALENDAR -> BigDecimal.valueOf(Math.toIntExact(
                        java.time.temporal.ChronoUnit.DAYS.between(first, last)) + (includeStart ? 1 : 0));
                case WORKDAY -> {
                    require(calendar != null, "工作日计算需要工作日历");
                    int total = 0;
                    LocalDate day = includeStart ? first : first.plusDays(1);
                    while (!day.isAfter(last)) {
                        if (calendar.working(day)) total++;
                        day = day.plusDays(1);
                    }
                    yield BigDecimal.valueOf(total);
                }
                case HOUR -> throw new IllegalStateException();
            };
            return days;
        }
    }

    public record Snapshot(String action, String source) {}
    /** 明细列从同一行关联列指向的记录带入字段值；editable 表示带入后允许改写。 */
    public record Carry(String column, String field, Boolean editable) {
        public Carry {
            if (editable == null) editable = false;
        }
    }
    public record Numbering(String prefix) {
        public Numbering {
            if (prefix == null) prefix = "";
        }
    }

    /** filter：关联字段可选范围，裸字段指候选记录，doc.* 指本单表头，line.* 指当前明细行。initial：新建默认值。 */
    public record Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                        String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file,
                        DecisionTable decision, Snapshot snapshot, DateSpan dateSpan, Carry lookup,
                        Numbering numbering, String filter, String initial) {
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file,
                     DecisionTable decision, Snapshot snapshot, DateSpan dateSpan, Carry lookup, Numbering numbering) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, file,
                    decision, snapshot, dateSpan, lookup, numbering, null, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file,
                     DecisionTable decision, Snapshot snapshot, DateSpan dateSpan) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, file,
                    decision, snapshot, dateSpan, null, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file,
                     DecisionTable decision, Snapshot snapshot) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, file,
                    decision, snapshot, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file, DecisionTable decision) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, file, decision, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, file, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total, Formula formula) {
            this(id, label, type, required, options, target, visibleRole, columns, total, formula, null);
        }
        public Field(String id, String label, Kind type, boolean required, List<String> options, String target) {
            this(id, label, type, required, options, target, "", List.of(), null);
        }

        public Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                     String visibleRole, List<Field> columns, String total) {
            this(id, label, type, required, options, target, visibleRole, columns, total, null);
        }

        public Field {
            if (visibleRole == null) visibleRole = "";
            if (options == null) options = List.of();
            if (columns == null) columns = List.of();
            filter = blankToNull(filter);
            initial = blankToNull(initial);
        }

        boolean visible(Platform.User user) {
            return visibleRole.isEmpty() || user.allows(visibleRole);
        }

        Field column(String key) {
            return columns.stream().filter(c -> c.id.equals(key)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(label + "：明细列不存在或已删除"));
        }

        boolean numeric() {
            return type == Kind.NUMBER || type == Kind.FORMULA;
        }

        void validateDetail(Definition app, Module module) {
            if (type != Kind.DETAIL) {
                require(columns.isEmpty() && total == null, "只有明细字段能定义子列和合计");
                return;
            }
            unique(columns, Field::id, 1, 20, "明细列标识");
            unique(columns, Field::label, 1, 20, "明细列名");
            var operands = new HashSet<String>();
            columns.stream().filter(c -> c.type == Kind.NUMBER).forEach(c -> operands.add(c.id));
            for (Field column : columns) {
                String at = label + "的「" + column.label + "」列：";
                checkFieldId(column, at);
                require((column.type == Kind.TEXT || column.type == Kind.NUMBER || column.type == Kind.DATE
                        || column.type == Kind.REFERENCE || column.type == Kind.FORMULA)
                        && column.columns.isEmpty() && column.visibleRole.isEmpty() && column.total == null
                        && column.file == null && column.decision == null && column.snapshot == null
                        && column.dateSpan == null && column.numbering == null && column.initial == null
                        && column.options != null && column.options.isEmpty(), "请检查明细列类型及配置");
                if (column.type == Kind.REFERENCE) app.module(column.target);
                else require(column.target == null, at + "只有关联列能指定关联模块");
                if (column.filter != null) {
                    require(column.type == Kind.REFERENCE, at + "只有关联列能设置可选条件");
                    Expr.parse(column.filter).condition(new Expr.Env(app, Expr.Shape.of(app.module(column.target)),
                            Map.of("doc", Expr.Shape.of(module), "line", Expr.Shape.columns(this))));
                }
                if (column.type == Kind.FORMULA) {
                    var rule = column.formula;
                    require(!column.required && rule != null && rule.op != null && operands.contains(rule.left)
                            && operands.contains(rule.right), at + "计算列不能必填，公式只能引用本明细的数字列或排在前面的计算列");
                    operands.add(column.id);
                } else require(column.formula == null, at + "只有计算列能配置公式");
                if (column.lookup != null) validateCarry(app, column, at);
            }
            require(total == null || columns.stream().anyMatch(c -> c.id.equals(total) && c.numeric()),
                    label + "：合计必须引用数字列或计算列");
        }

        private void validateCarry(Definition app, Field column, String at) {
            var carry = column.lookup;
            var reference = column(carry.column);
            require(reference.type == Kind.REFERENCE && (column.type == Kind.TEXT || column.type == Kind.NUMBER
                    || column.type == Kind.DATE), at + "只有文本、数字、日期列能从同一行的关联列带入");
            var source = app.module(reference.target).field(carry.field);
            boolean compatible = switch (column.type) {
                case TEXT -> source.type == Kind.TEXT || source.type == Kind.CHOICE;
                case NUMBER -> source.numeric();
                case DATE -> source.type == Kind.DATE;
                default -> false;
            };
            require(compatible && source.snapshot == null && (source.visibleRole.isEmpty() || source.visibleRole.equals("*")),
                    at + "带入来源须为关联模块中类型一致的公开字段");
        }

        Object parse(String value) {
            if (value == null || value.isBlank()) {
                require(!required, label + "必须填写");
                return null;
            }
            require(value.length() <= (type == Kind.MEMO ? 4000 : 300), label + "内容过长");
            try {
                return switch (type) {
                    case NUMBER, DETAIL, FORMULA, DURATION -> {
                        require(value.matches(type == Kind.NUMBER && snapshot == null ? "-?\\d{1,16}(\\.\\d{1,6})?" : "-?\\d{1,18}(\\.\\d{1,6})?"),
                                label + "请输入有效数字，单项最多 16 位整数、6 位小数");
                        yield new BigDecimal(value);
                    }
                    case DATE -> {
                        require(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && !value.startsWith("0000"), label + "日期无效");
                        yield LocalDate.parse(value);
                    }
                    case DATETIME -> {
                        require(value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}(:[0-9]{2})?")
                                && !value.startsWith("0000"), label + "日期时间无效");
                        yield LocalDateTime.parse(value);
                    }
                    case CHOICE, STATE -> {
                        require(options.contains(value), label + "不在可选范围内");
                        yield value;
                    }
                    case REFERENCE -> {
                        require(value.matches("[0-9a-f-]{36}"), label + "需要选择关联记录");
                        yield UUID.fromString(value);
                    }
                    default -> value;
                };
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException(label + "日期无效");
            }
        }
    }

    public record Rule(String field, Operator op, String value) {
        boolean matches(Module module, Map<String, String> values) {
            Field f = module.field(field);
            Object actual = f.parse(values.get(field));
            if (actual == null) return false;
            Object expected = f.parse(value);
            int diff = switch (f.type) {
                case NUMBER, DETAIL, FORMULA, DURATION -> ((BigDecimal) actual).compareTo((BigDecimal) expected);
                case DATE -> ((LocalDate) actual).compareTo((LocalDate) expected);
                case DATETIME -> ((LocalDateTime) actual).compareTo((LocalDateTime) expected);
                default -> actual.equals(expected) ? 0 : 1;
            };
            return switch (op) {
                case EQ -> diff == 0;
                case NE -> diff != 0;
                case GT -> diff > 0;
                case GE -> diff >= 0;
                case LT -> diff < 0;
                case LE -> diff <= 0;
            };
        }
    }

    public record Reservation(String date, String year) {}
    public record Ledger(String resource, String opening, String quantity, String unit, List<String> accounts,
                         Reservation reservation, String stocktakeRole, RefundPolicy refund) {
        public Ledger(String resource, String opening, String quantity, String unit, List<String> accounts,
                      Reservation reservation, String stocktakeRole) {
            this(resource, opening, quantity, unit, accounts, reservation, stocktakeRole, null);
        }
        public Ledger(String resource, String opening, String quantity, String unit, List<String> accounts,
                      Reservation reservation) {
            this(resource, opening, quantity, unit, accounts, reservation, null);
        }
        public Ledger(String resource, String opening, String quantity, String unit, List<String> accounts) {
            this(resource, opening, quantity, unit, accounts, null);
        }
        Ledger withStocktake(String role) {
            return new Ledger(resource, opening, quantity, unit, accounts, reservation, role, refund);
        }
    }
    public record Side(String reference, String total, String match) {}
    public record Allocation(Side demand, Side supply, String quantity, String unit, Boolean fulfillment, String creditLimit) {
        public Allocation {
            if (fulfillment == null) fulfillment = false;
        }
        public Allocation(Side demand, Side supply, String quantity, String unit, Boolean fulfillment) {
            this(demand, supply, quantity, unit, fulfillment, null);
        }
        public Allocation(Side demand, Side supply, String quantity, String unit) {
            this(demand, supply, quantity, unit, false);
        }
    }
    public record Move(String from, String to, boolean partial) {}
    public record Step(String role, boolean all, String when, Integer timeoutHours) {
        public Step {
            when = blankToNull(when);
        }
        public Step(String role, boolean all, String when) {
            this(role, all, when, null);
        }
    }
    public record Approval(String approved, List<Step> steps, Boolean partial) {
        public Approval {
            if (partial == null) partial = false;
        }
        public Approval(String approved, List<Step> steps) {
            this(approved, steps, false);
        }
    }
    public record Origin(String reference, String state) {}
    public record Reminder(String date, String state, WorkCalendar calendar, Origin origin) {
        public Reminder(String date, String state) {
            this(date, state, null);
        }
        public Reminder(String date, String state, WorkCalendar calendar) {
            this(date, state, calendar, null);
        }
        LocalDate due(LocalDate day) {
            return calendar == null ? day : calendar.due(day);
        }
    }
    public enum RecycleBasis { CLAIM_OR_ACTIVITY, ACTIVITY }
    public record Recycle(int holdDays, int idleDays, String source, String reference, String action,
                          RecycleBasis basis) {
        public Recycle {
            if (basis == null) basis = RecycleBasis.CLAIM_OR_ACTIVITY;
        }
        public Recycle(int holdDays, int idleDays, String source, String reference, String action) {
            this(holdDays, idleDays, source, reference, action, RecycleBasis.CLAIM_OR_ACTIVITY);
        }
    }
    public record Claim(String role, int limit, Recycle recycle) {
        public Claim(String role, int limit) {
            this(role, limit, null);
        }
    }

    public record Transition(String field, String from, String to) {}
    public enum EffectType { UPDATE, CREATE, REVERSE, NOTIFY, CUSTOM }
    public enum Op { SET, ADD, SUBTRACT }
    /** 目标字段赋值；字段 $state 表示记录主状态。 */
    public record Assignment(String field, Op op, String value) {
        public Assignment {
            if (op == null) op = Op.SET;
        }
        public Assignment(String field, String value) {
            this(field, Op.SET, value);
        }
    }
    /** 新建单据时，按来源明细逐行生成目标明细。 */
    public record EffectLines(String detail, String each, Map<String, String> set) {
        public EffectLines {
            if (set == null) set = Map.of();
        }
    }
    /**
     * 动作效果。UPDATE 按 record 表达式或 keys 定位目标记录并赋值（都为空且目标为本模块时改本单）；
     * CREATE 新建一张目标单据；REVERSE 撤销本单尚未撤销的效果；NOTIFY 通知岗位；CUSTOM 调用扩展。
     * each 指定明细字段时按行执行，表达式中用 line.* 取行值，target.* 取目标记录值。
     */
    public record Effect(EffectType type, String module, String each, String record, Map<String, String> keys,
                         Boolean create, String when, List<Assignment> set, Boolean allowNegative,
                         List<EffectLines> lines, String role, String message, String plugin,
                         Map<String, String> params) {
        public Effect {
            record = blankToNull(record);
            when = blankToNull(when);
            message = blankToNull(message);
            if (each != null && each.isBlank()) each = null;
            if (keys == null) keys = Map.of();
            if (create == null) create = false;
            if (set == null) set = List.of();
            if (allowNegative == null) allowNegative = false;
            if (lines == null) lines = List.of();
            if (params == null) params = Map.of();
        }
        public static Effect update(String module, String each, String record, Assignment... set) {
            return new Effect(EffectType.UPDATE, module, each, record, null, false, null, List.of(set), false,
                    null, null, null, null, null);
        }
        public static Effect balance(String module, String each, Map<String, String> keys, boolean create,
                                     Assignment... set) {
            return new Effect(EffectType.UPDATE, module, each, null, keys, create, null, List.of(set), false,
                    null, null, null, null, null);
        }
        public static Effect create(String module, List<Assignment> set, EffectLines... lines) {
            return new Effect(EffectType.CREATE, module, null, null, null, false, null, set, false,
                    List.of(lines), null, null, null, null);
        }
        public static Effect reverse() {
            return new Effect(EffectType.REVERSE, null, null, null, null, false, null, null, false,
                    null, null, null, null, null);
        }
        boolean adjusts() {
            return set.stream().anyMatch(a -> a.op != Op.SET);
        }
    }
    /** 保存记录时须成立的校验。 */
    public record Check(String expr, String message) {}
    /** 余额模块的唯一键：按这组字段定位唯一一条余额记录。 */
    public record Balance(List<String> keys) {
        public Balance {
            if (keys == null) keys = List.of();
        }
    }
    public record Action(String name, String from, String to, String role, String when, Move move, Approval approval,
                         List<Transition> transitions, Boolean aiExposed, List<Effect> effects) {
        public Action {
            when = blankToNull(when);
            if (transitions == null) transitions = List.of();
            if (aiExposed == null) aiExposed = false;
            if (effects == null) effects = List.of();
        }
        boolean permits(Expr.Context context) {
            return when == null || Expr.parse(when).test(context);
        }
        public Action(String name, String from, String to, String role, String when, Move move, Approval approval,
                      List<Transition> transitions, Boolean aiExposed) {
            this(name, from, to, role, when, move, approval, transitions, aiExposed, List.of());
        }
        public Action(String name, String from, String to, String role, String when, Move move, Approval approval,
                      List<Transition> transitions) {
            this(name, from, to, role, when, move, approval, transitions, false);
        }
        public Action(String name, String from, String to, String role, String when, Move move, Approval approval) {
            this(name, from, to, role, when, move, approval, List.of());
        }
        public Action(String name, String from, String to, String role, String when) {
            this(name, from, to, role, when, null, null);
        }
    }

    public enum View { DESKTOP, CARD }
    public record Layout(View view, String role, List<String> order, List<String> hidden) {
        private void validate(Module module) {
            require(view != null && validRole(role) && !role.isBlank(), "请选择布局终端及岗位");
            unique(order, Function.identity(), 1, 60, "布局字段");
            unique(hidden, Function.identity(), 0, 59, "隐藏列");
            for (String id : order) module.field(id);
            require(order.containsAll(hidden) && hidden.size() < module.fields.size()
                    && hidden.stream().noneMatch(id -> module.field(id).required), "布局不能隐藏必填字段、未配置字段或全部字段");
        }

        private Layout project(List<Field> allowed) {
            var ids = allowed.stream().map(Field::id).toList();
            var visibleOrder = order.stream().filter(ids::contains).toList();
            var omitted = hidden.stream().filter(ids::contains).toList();
            return new Layout(view, role, visibleOrder, omitted.size() == ids.size() ? List.of() : omitted);
        }
    }

    public record Module(String id, String name, List<Field> fields, List<String> states,
                         List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                         Reminder reminder, Claim claim, Allocation allocation, List<Layout> layouts, BusinessPattern pattern,
                         Balance balance, List<Check> checks) {
        public Module {
            if (fields == null) fields = List.of();
            if (states == null) states = List.of();
            if (actions == null) actions = List.of();
            if (layouts == null) layouts = List.of();
            if (checks == null) checks = List.of();
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                      Reminder reminder, Claim claim, Allocation allocation, List<Layout> layouts, BusinessPattern pattern,
                      Balance balance) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, reminder, claim, allocation,
                    layouts, pattern, balance, List.of());
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                      Reminder reminder, Claim claim, Allocation allocation, List<Layout> layouts, BusinessPattern pattern) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, reminder, claim, allocation, layouts, pattern, null);
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                      Reminder reminder, Claim claim, Allocation allocation, List<Layout> layouts) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, reminder, claim, allocation, layouts, null);
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                      Reminder reminder, Claim claim, Allocation allocation) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, reminder, claim, allocation, List.of());
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger,
                      Reminder reminder, Claim claim) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, reminder, claim, null);
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, null);
        }
        public Module(String id, String name, List<Field> fields, List<String> states,
                      List<Action> actions, String readRole, String writeRole, Scope scope, Ledger ledger) {
            this(id, name, fields, states, actions, readRole, writeRole, scope, ledger, null, null);
        }

        Field field(String key) {
            return fields.stream().filter(f -> f.id.equals(key)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(name + "：字段不存在或已删除"));
        }

        boolean readable(Platform.User user) {
            return user.allows(readRole) && fields.stream().anyMatch(f -> f.visible(user));
        }

        Module project(Platform.User user, Definition app) {
            var allowed = fields.stream().filter(f -> f.visible(user)
                    && (f.target == null || app.module(f.target).readable(user))).toList();
            var selected = new java.util.EnumMap<View, Layout>(View.class);
            for (var layout : layouts) {
                if (layout.role.equals("*")) selected.putIfAbsent(layout.view, layout);
                else if (!user.admin() && user.role().equals(layout.role)) selected.put(layout.view, layout);
            }
            var ids = allowed.stream().map(Field::id).collect(java.util.stream.Collectors.toSet());
            var hidden = fields.stream().map(Field::id).filter(f -> !ids.contains(f)).collect(java.util.stream.Collectors.toSet());
            return new Module(id, name, allowed, states, actions.stream()
                    .filter(a -> user.allows(a.role) && !mentions(a.when, hidden)
                            && a.transitions.stream().allMatch(t -> field(t.field).visible(user))
                            && (a.approval == null || a.approval.steps.stream().noneMatch(s -> mentions(s.when, hidden))))
                    .toList(),
                    readRole, writeRole, scope, ledger,
                    reminder != null && field(reminder.date).visible(user) && (reminder.origin == null
                            || allowed.contains(field(reminder.origin.reference))) ? reminder : null, claim, allocation,
                    selected.values().stream().map(layout -> layout.project(allowed)).toList(), pattern, balance, checks);
        }

        private static boolean mentions(String expression, Set<String> fields) {
            if (expression == null || fields.isEmpty()) return false;
            var parsed = Expr.parse(expression);
            return parsed.references(null).stream().anyMatch(fields::contains)
                    || parsed.references("doc").stream().anyMatch(fields::contains);
        }

        /** 按主状态和维度状态筛选可用动作；执行条件另由 {@link Action#permits} 判断。 */
        List<Action> available(String state, Map<String, String> values) {
            return actions.stream().filter(a -> a.from.equals(state)
                    && a.transitions.stream().allMatch(t -> t.from.equals(values.get(t.field)))).toList();
        }

        void compute(Map<String, String> values) {
            for (var f : fields) {
                if (f.dateSpan == null) continue;
                var result = f.dateSpan.evaluate(values);
                if (result == null) values.remove(f.id);
                else values.put(f.id, result.stripTrailingZeros().toPlainString());
            }
            for (var f : fields) {
                if (f.formula == null) continue;
                var result = f.formula.evaluate(values);
                if (result == null) values.remove(f.id);
                else values.put(f.id, result.stripTrailingZeros().toPlainString());
            }
            for (var f : fields) {
                if (f.decision != null) values.put(f.id, f.decision.evaluate(this, values, f.label));
            }
        }

        private void validateDecision(Field output) {
            var table = output.decision;
            require(!output.required && table.hit != null && table.rows != null
                    && !table.rows.isEmpty() && table.rows.size() <= 50, output.label + "：判断表须有 1 至 50 行并选择命中策略");
            checkLabel(table.fallback);
            var seen = new HashSet<Set<Rule>>();
            for (var row : table.rows) {
                require(row != null && row.conditions != null && !row.conditions.isEmpty() && row.conditions.size() <= 10,
                        output.label + "：每行须有 1 至 10 个条件");
                checkLabel(row.result);
                for (var rule : row.conditions) {
                    require(rule != null, "判断表条件不能为空");
                    validateRule(rule);
                    var input = field(rule.field);
                    require(input.decision == null && input.type != Kind.STATE && input.snapshot == null
                                    && (input.visibleRole.isEmpty() || input.visibleRole.equals("*")
                                    || input.visibleRole.equals(output.visibleRole)),
                            output.label + "：不能引用受控状态、动作快照、其他判断表或可见范围更窄的输入");
                }
                var conditions = Set.copyOf(row.conditions);
                require(conditions.size() == row.conditions.size() && seen.add(conditions), output.label + "：存在重复条件或重复行");
            }
        }

        private void validateSnapshot(Field output) {
            var binding = output.snapshot;
            var action = actions.stream().filter(a -> a.name.equals(binding.action)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(output.label + "：请选择快照动作"));
            require(!output.required && action.approval == null && ledger == null && allocation == null,
                    output.label + "：动作快照只读，仅支持普通流转");
            if ("$actor".equals(binding.source) || "$department".equals(binding.source)) {
                require(output.type == Kind.TEXT, "办理人和办理部门快照须使用单行文本");
                return;
            }
            var input = field(binding.source);
            boolean compatible = switch (output.type) {
                case TEXT -> input.type == Kind.TEXT || input.type == Kind.CHOICE || input.type == Kind.DECISION;
                case NUMBER -> input.type == Kind.NUMBER || input.type == Kind.FORMULA || input.type == Kind.DURATION || input.total != null;
                case DATE -> input.type == Kind.DATE;
                default -> false;
            };
            require(compatible && input.snapshot == null, output.label + "：快照来源类型不匹配或引用了另一快照");
            require(input.visibleRole.isEmpty() || input.visibleRole.equals("*")
                            || input.visibleRole.equals(output.visibleRole)
                            && (action.role == null || action.role.isEmpty() || input.visibleRole.equals(action.role)),
                    output.label + "：快照不能扩大来源字段的可见范围，执行岗位也须可读");
        }

        private void validateRule(Rule rule) {
            if (rule == null) return;
            Field f = field(rule.field);
            require(rule.op != null && f.type != Kind.REFERENCE && f.type != Kind.FILE && (f.type != Kind.DETAIL || f.total != null)
                            && f.parse(rule.value) != null, name + "：条件值不能为空或使用关联、附件字段");
            require(f.type == Kind.NUMBER || f.type == Kind.DATE || f.type == Kind.DATETIME
                            || f.type == Kind.DETAIL || f.type == Kind.FORMULA
                            || f.type == Kind.DURATION ||
                    rule.op == Operator.EQ || rule.op == Operator.NE, name + "：非数字和日期只支持等于或不等于");
        }

        private void validateLedger(Definition app) {
            checkLabel(ledger.unit);
            unique(ledger.accounts, Function.identity(), 2, 12, "账户");
            if (ledger.refund != null) ledger.refund.validate(this);
            Field ref = field(ledger.resource);
            Field amount = field(ledger.quantity);
            require(ref.type == Kind.REFERENCE && ref.required && ref.visibleRole.isEmpty()
                    && (amount.type == Kind.NUMBER || amount.type == Kind.DETAIL && amount.total != null)
                    && amount.required && amount.visibleRole.isEmpty(), "分账需要公开的必填关联和必填数量或明细合计");
            Module target = app.module(ref.target);
            Field opening = target.field(ledger.opening);
            require(target.ledger == null && target.allocation == null && target.balance == null
                    && target.scope == scope
                    && (scope == Scope.ALL || ledger.reservation != null && scope == Scope.DEPARTMENT)
                    && readRole.equals(target.readRole) && opening.type == Kind.NUMBER && opening.required
                    && opening.visibleRole.isEmpty(), "资源台账须有公开的必填数字期初量，两个模块须同查看岗位、同为全部记录或审批占用时同为本部门");
            require(actions.stream().anyMatch(a -> states.getFirst().equals(a.from)), "分账单据需要首次转出动作");
            if (ledger.stocktakeRole != null) {
                require(ledger.reservation == null && target.claim == null && target.actions.isEmpty()
                                && validRole(ledger.stocktakeRole) && (ledger.stocktakeRole.isEmpty()
                                || readRole.equals("*") || readRole.equals(ledger.stocktakeRole)),
                        "盘点仅适用于无领取、无动作的普通资源台账，盘点岗位须可查看台账");
            }
            var reservation = ledger.reservation;
            if (reservation != null) {
                require(ledger.accounts.size() == 3 && actions.size() == 1 && actions.getFirst().approval != null,
                        "审批占用需要可用、冻结、已用三个账户，以及唯一的发起审批动作");
                require((reservation.date == null) == (reservation.year == null), "请同时指定业务日期和额度年度");
                if (reservation.date != null) {
                    var date = binding(reservation.date);
                    var year = target.binding(reservation.year);
                    require(date.type == Kind.DATE && year.type == Kind.NUMBER && !year.id.equals(opening.id),
                            "年度占用须绑定业务日期和不同于期初量的年度数字");
                }
            }
        }

        private Field binding(String key) {
            var f = field(key);
            require(f.required && f.visibleRole.isEmpty(), name + "：绑定须为未另设可见岗位的必填字段");
            return f;
        }

        private void validateAllocation(Definition app, Set<String> endpoints) {
            checkLabel(allocation.unit);
            require(scope == Scope.ALL && ledger == null && claim == null && states.size() == 2 && actions.size() == 1
                    && actions.getFirst().approval == null && actions.getFirst().from.equals(states.getFirst()),
                    "分配单须为全部记录可见，仅设一个从初始状态出发的普通动作，不可同时分账或领取");
            require(binding(allocation.quantity).type == Kind.NUMBER, "分配量须为必填数字");
            require(allocation.demand != null && allocation.supply != null, "请指定需求方和供给方");
            require((allocation.demand.match == null) == (allocation.supply.match == null), "请同时指定双方匹配字段或同时留空");
            Field match = null;
            for (var side : List.of(allocation.demand, allocation.supply)) {
                var ref = binding(side.reference);
                require(ref.type == Kind.REFERENCE && endpoints.add(ref.target), "分配双方须关联不同的台账，每个台账只能参与一种分配");
                var target = app.module(ref.target);
                var total = target.field(side.total);
                boolean frozen = side == allocation.demand && !allocation.fulfillment && total.snapshot != null
                        && total.type == Kind.NUMBER && total.visibleRole.isEmpty();
                require(target.scope == Scope.ALL && readRole.equals(target.readRole) && target.ledger == null
                                && target.balance == null && target.claim == null && target.allocation == null
                                && (target.actions.isEmpty() || frozen),
                        "分配双方须同查看岗位、全部可见且无领取；仅需求方使用动作快照时可有动作");
                if (frozen) target.validateSnapshotApproval(total.snapshot);
                require(frozen || total.required && total.visibleRole.isEmpty()
                                && (total.type == Kind.NUMBER || total.type == Kind.DETAIL && total.total != null),
                        "分配总量须为公开的必填数字、明细合计或需求方的数字快照");
                if (side.match == null) continue;
                var key = target.binding(side.match);
                require(key.type == Kind.TEXT || key.type == Kind.CHOICE || key.type == Kind.REFERENCE,
                        "匹配字段须为文本、单选或关联");
                if (key.target != null) {
                    var linked = app.module(key.target);
                    require(linked.scope == Scope.ALL && linked.readRole.equals(readRole)
                            && linked.fields.stream().anyMatch(f -> f.visibleRole.isEmpty() && f.target == null),
                            "匹配关联须指向同查看岗位、全部记录可见且有公开普通字段的模块");
                }
                require(match == null || key.type == match.type && java.util.Objects.equals(key.target, match.target),
                        "双方匹配字段须同类型，关联须指向同一模块");
                match = key;
            }
            if (allocation.creditLimit != null) {
                var demand = app.module(field(allocation.demand.reference).target);
                require(match != null && match.type == Kind.REFERENCE && demand.field(allocation.demand.total).snapshot != null,
                        "共享额度需要需求方数字快照和双方指向同一台账的匹配关联");
                var account = app.module(match.target);
                require(endpoints.add(account.id) && account.ledger == null && account.claim == null
                                && account.allocation == null && account.balance == null && account.actions.isEmpty()
                                && account.binding(allocation.creditLimit).type == Kind.NUMBER,
                        "额度台账须独立、无动作且额度须为公开的必填数字");
            }
        }

        private void validateSnapshotApproval(Snapshot snapshot) {
            var submissions = actions.stream().filter(a -> a.approval != null).toList();
            if (submissions.isEmpty()) return;
            var flow = submissions.getFirst().approval;
            require(submissions.size() == 1 && flow.steps.stream().anyMatch(step -> step.when == null),
                    name + "：快照核销须使用一条送审路线并保留必经节点");
            for (var action : actions) {
                if (action.approval != null) continue;
                boolean capture = action.name.equals(snapshot.action);
                require(action.from.equals(flow.approved) && (capture
                                ? !action.to.equals(states.getFirst()) && !action.to.equals(flow.approved)
                                : action.to.equals(states.getFirst())),
                        name + "：普通动作只能从审批通过状态锁定应收或退回初始状态改单");
            }
        }

        private void validateEffect(Definition app, Action a) {
            require(!a.aiExposed || a.move == null && allocation == null && ledger == null,
                    "办理助手仅支持普通流转或不涉及分账的发起审批");
            if (!a.effects.isEmpty()) validateEffects(app, a);
            if (!a.transitions.isEmpty()) {
                require(a.approval == null && ledger == null && allocation == null, "受控状态只能由非分账、非分配的普通动作修改");
                unique(a.transitions, Transition::field, 1, 60, a.name + "的受控状态");
                for (var t : a.transitions) {
                    var f = field(t.field);
                    require(f.type == Kind.STATE && t.from != null && t.to != null && !t.from.equals(t.to)
                            && f.options.contains(t.from) && f.options.contains(t.to), a.name + "：请选择不同的有效维度状态");
                }
            }
            if (ledger != null && ledger.reservation == null) {
                Move move = a.move;
                require(move != null && a.approval == null && ledger.accounts.contains(move.from)
                        && ledger.accounts.contains(move.to) && !move.from.equals(move.to), a.name + "：请指定不同的来源和去向账户");
                boolean initial = a.from.equals(states.getFirst());
                require(initial == move.from.equals(ledger.accounts.getFirst()) && (!initial || !move.partial)
                        && !a.to.equals(states.getFirst()), "仅首次办理可从共享账户全额转出，不能转回初始状态");
                return;
            }
            require(a.move == null, "普通动作和审批不能手动指定账户转移");
            if (a.approval == null) return;
            Approval flow = a.approval;
            require(!flow.partial || ledger != null && ledger.reservation != null, "部分核准需要先启用审批占用");
            require(scope != Scope.OWN && a.from.equals(states.getFirst()) && flow.approved != null && states.contains(flow.approved)
                    && !a.from.equals(flow.approved) && !a.to.equals(flow.approved),
                    "审批须允许同部门或全部记录可见，从初始状态发起，并指定不同的等待、通过状态");
            require(actions.stream().noneMatch(other -> a.to.equals(other.from)
                    || other.approval == null && a.to.equals(other.to)
                    || other.approval != null && a.to.equals(other.approval.approved)), "等待审批状态不能用于其他普通流转");
            require(flow.steps != null && !flow.steps.isEmpty() && flow.steps.size() <= 12, "请配置 1 至 12 个审批节点");
            for (Step step : flow.steps) {
                require(step != null && validRole(step.role) && !step.role.isBlank() && !step.role.equals("*")
                        && (readRole.equals("*") || readRole.equals(step.role)), "请指定有查看权的审批岗位，不能为通配符");
                require(step.timeoutHours == null || step.timeoutHours > 0 && step.timeoutHours <= 8760,
                        "审批超时须为 1 至 8760 小时");
                if (step.when != null) condition(app, step.when, a.name + "的节点条件");
            }
        }

        private void condition(Definition app, String expression, String at) {
            try {
                Expr.parse(expression).condition(new Expr.Env(app, Expr.Shape.of(this),
                        Map.of("doc", Expr.Shape.of(this))));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(at + "：" + e.getMessage());
            }
        }

        private void validateEffects(Definition app, Action a) {
            require(a.effects.size() <= 12, a.name + "：一个动作最多配置 12 项效果");
            require(ledger == null && allocation == null && a.move == null,
                    a.name + "：分账和分配单据的动作不能配置效果");
            require(!a.aiExposed, a.name + "：带效果的动作不能开放办理助手");
            require(a.effects.size() == 1 || a.effects.stream().noneMatch(e -> e != null && e.type == EffectType.REVERSE),
                    a.name + "：撤销效果须单独配置");
            int index = 0;
            for (var effect : a.effects) {
                var at = a.name + " · 第 " + ++index + " 项效果";
                require(effect != null && effect.type != null, at + "：请选择效果类型");
                try {
                    validateEffect(app, effect);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(at + "：" + e.getMessage());
                }
            }
        }

        private void validateEffect(Definition app, Effect effect) {
            if (effect.type == EffectType.REVERSE) return;
            var env = new Expr.Env(app, Expr.Shape.of(this), Map.of("doc", Expr.Shape.of(this)));
            Field each = null;
            if (effect.each != null) {
                each = field(effect.each);
                require(each.type == Kind.DETAIL, "逐行执行须选择明细字段");
                env = env.with("line", Expr.Shape.columns(each));
            }
            if (effect.when != null) Expr.parse(effect.when).condition(env);
            switch (effect.type) {
                case NOTIFY -> {
                    require(effect.role != null && validRole(effect.role) && !effect.role.isBlank()
                            && !effect.role.equals("*"), "请指定通知岗位");
                    require(effect.message != null, "请填写通知内容");
                    Expr.parse(effect.message).check(env);
                }
                case CUSTOM -> {
                    var plugin = Extensions.effect(effect.plugin);
                    require(plugin != null, "扩展效果未安装：" + effect.plugin);
                    require(plugin.parameters().containsAll(effect.params.keySet()), "扩展效果参数无法识别");
                    for (var value : effect.params.values()) {
                        require(value != null && !value.isBlank(), "请填写扩展效果参数");
                        Expr.parse(value).check(env);
                    }
                }
                default -> validateWrite(app, effect, env, each);
            }
        }

        private void validateWrite(Definition app, Effect effect, Expr.Env env, Field each) {
            require(effect.module != null, "请选择目标模块");
            var target = app.module(effect.module);
            require(target.ledger == null && target.allocation == null, "分账和分配单据不能由效果写入");
            boolean creating = effect.type == EffectType.CREATE;
            if (creating) {
                require(effect.record == null && effect.keys.isEmpty() && effect.each == null,
                        "新建单据不需要定位目标记录或逐行执行");
                require(target.balance == null, "余额记录由按键过账自动建立，不能直接新建");
            } else {
                require(effect.lines.isEmpty(), "只有新建单据能生成明细");
                require(effect.record == null || effect.keys.isEmpty(), "目标记录用记录表达式或余额键二选一");
                require(effect.record != null || !effect.keys.isEmpty() || target.id.equals(id) && each == null,
                        "请指定要更新的目标记录");
                if (effect.record != null) {
                    var found = Expr.parse(effect.record).check(env);
                    require(found.kind() == Expr.Kind.REF && target.id.equals(found.target()),
                            "目标记录表达式须指向「" + target.name + "」的记录");
                }
                if (!effect.keys.isEmpty()) {
                    require(target.balance != null && effect.keys.keySet().equals(new HashSet<>(target.balance.keys())),
                            "按键定位须给出「" + target.name + "」的全部余额键");
                    for (var key : target.balance.keys()) {
                        requireAssignable(app, env, effect.keys.get(key), target.field(key),
                                "余额键「" + target.field(key).label + "」");
                    }
                }
                require(!effect.create || !effect.keys.isEmpty(), "只有按余额键定位时能自动新建记录");
                require(!effect.set.isEmpty(), "请至少配置一项字段赋值");
            }
            require(effect.set.size() <= 30, "最多配置 30 项字段赋值");
            unique(effect.set, s -> s == null ? null : s.field, 0, 30, "赋值字段");
            var values = env.with("target", Expr.Shape.of(target));
            for (var assignment : effect.set) {
                var value = assignment.value;
                require(value != null && !value.isBlank(), "请填写赋值内容");
                if (assignment.field.equals("$state")) {
                    require(!creating && assignment.op == Op.SET, "只能更新已有记录的主状态");
                    var expression = Expr.parse(value);
                    var type = expression.check(values);
                    require(type.kind() == Expr.Kind.TEXT
                                    && (expression.literal() == null || target.states.contains(expression.literal())),
                            "主状态须为「" + target.name + "」中的状态");
                    continue;
                }
                var written = target.writable(app, assignment.field, creating);
                if (assignment.op == Op.SET) {
                    requireAssignable(app, values, value, written, "字段「" + written.label + "」");
                } else {
                    require(!creating && written.type == Kind.NUMBER && written.visibleRole.isEmpty(),
                            "增减只能用于公开的数字字段：「" + written.label + "」");
                    var type = Expr.parse(value).check(values);
                    require(type.kind() == Expr.Kind.NUMBER, "增减量须为数字：「" + written.label + "」");
                }
            }
            if (creating) validateCreated(app, target, effect, env);
        }

        private void validateCreated(Definition app, Module target, Effect effect, Expr.Env env) {
            var assigned = effect.set.stream().map(Assignment::field).collect(java.util.stream.Collectors.toSet());
            var filled = new HashSet<String>();
            require(effect.lines.size() <= 6, "最多生成 6 组明细");
            for (var lines : effect.lines) {
                require(lines != null && lines.detail != null && lines.each != null, "请指定目标明细和来源明细");
                var detail = target.field(lines.detail);
                var source = field(lines.each);
                require(detail.type == Kind.DETAIL && source.type == Kind.DETAIL, "明细生成须在两个明细字段间进行");
                require(filled.add(detail.id), "同一目标明细只能生成一次");
                var rows = env.with("line", Expr.Shape.columns(source));
                for (var entry : lines.set.entrySet()) {
                    var column = detail.column(entry.getKey());
                    require(column.lookup == null && column.type != Kind.FORMULA, "带入和计算列自动生成：「" + column.label + "」");
                    requireAssignable(app, rows, entry.getValue(), column, "明细列「" + column.label + "」");
                }
                for (var column : detail.columns) {
                    require(!column.required || column.lookup != null || lines.set.containsKey(column.id),
                            "必填明细列「" + column.label + "」未赋值");
                }
            }
            for (var f : target.fields) {
                if (!f.required || assigned.contains(f.id) || filled.contains(f.id) || f.initial != null
                        || f.numbering != null || f.formula != null || f.dateSpan != null || f.decision != null
                        || f.snapshot != null) continue;
                require(false, "目标必填字段「" + f.label + "」未赋值");
            }
        }

        private Field writable(Definition app, String key, boolean creating) {
            var f = field(key);
            require(f.type != Kind.DETAIL && f.type != Kind.FILE && f.formula == null && f.dateSpan == null
                            && f.decision == null && f.snapshot == null && f.numbering == null,
                    "计算、自动编号、附件、明细和快照字段不能赋值：「" + f.label + "」");
            require(creating || balance == null || !balance.keys().contains(key), "不能改写余额键：「" + f.label + "」");
            require(app.modules.stream().noneMatch(m -> m.ledger != null
                            && id.equals(m.field(m.ledger.resource).target)
                            && (key.equals(m.ledger.opening)
                            || m.ledger.reservation != null && key.equals(m.ledger.reservation.year()))),
                    "分账台账的期初量和年度不能由效果改写：「" + f.label + "」");
            return f;
        }

        private static void requireAssignable(Definition app, Expr.Env env, String source, Field field, String at) {
            require(source != null && !source.isBlank(), at + "：请填写赋值内容");
            var expression = Expr.parse(source);
            var type = expression.check(env);
            boolean ok = switch (field.type) {
                case NUMBER, FORMULA, DURATION -> type.kind() == Expr.Kind.NUMBER;
                case DATE -> type.kind() == Expr.Kind.DATE;
                case DATETIME -> type.kind() == Expr.Kind.DATETIME;
                case REFERENCE -> type.kind() == Expr.Kind.REF && field.target.equals(type.target());
                case TEXT, MEMO -> type.kind() == Expr.Kind.TEXT;
                case CHOICE, STATE -> type.kind() == Expr.Kind.TEXT
                        && (expression.literal() == null || field.options.contains(expression.literal()));
                default -> false;
            };
            require(ok || type.kind() == Expr.Kind.NULL && !field.required,
                    at + "：结果类型（" + type.label() + "）与字段不匹配");
        }

        private void validateBalance() {
            require(ledger == null && allocation == null && claim == null && pattern == null && actions.isEmpty(),
                    name + "：余额模块不能启用分账、分配、领取、业务模式或配置动作");
            // 按键定位不区分可见范围：非全部可见时，入库自动建的行其他人看不到、手工又录不进同样的键。
            require(scope == Scope.ALL, name + "：余额模块须设为全部记录可见");
            var keys = balance.keys();
            require(!keys.isEmpty() && keys.size() <= 3 && keys.stream().distinct().count() == keys.size(),
                    name + "：余额键需要 1 至 3 个不重复字段");
            for (String key : keys) {
                var f = field(key);
                require(f.type == Kind.REFERENCE && f.required && f.target != null && f.snapshot == null
                                && f.visibleRole.isEmpty() && !id.equals(f.target),
                        name + "：余额键「" + f.label + "」须为指向其他模块的必填公开关联字段");
            }
            for (var f : fields) {
                if (keys.contains(f.id)) continue;
                require(!f.required, name + "：余额模块除键字段外不能有必填字段「" + f.label + "」");
                require(f.numbering == null, name + "：余额模块不能使用自动编号字段「" + f.label + "」");
            }
        }

        void validate(Definition app) {
            checkId(id);
            checkLabel(name);
            if (balance != null) validateBalance();
            require(scope != null && validRole(readRole) && validRole(writeRole), name + "：请检查权限范围");
            unique(fields, Field::id, 1, 60, name + "字段标识");
            unique(fields, Field::label, 1, 60, name + "字段名称");
            require(layouts.size() <= 40, "每个模块最多配置 40 份布局");
            var audiences = new HashSet<List<String>>();
            for (var layout : layouts) {
                require(layout != null, "布局不能为空");
                layout.validate(this);
                require(audiences.add(List.of(layout.view.name(), layout.role)), "同一终端和岗位不能重复配置布局");
            }
            unique(states, Function.identity(), 1, 30, name + "状态");
            unique(actions, Action::name, 0, 60, name + "动作");
            for (Field field : fields) {
                checkFieldId(field, "字段「" + field.label + "」的");
                require(field.type != null, "请选择字段类型");
                require(validRole(field.visibleRole), "字段岗位格式不正确");
                field.validateDetail(app, this);
                require(field.lookup == null, field.label + "：只有明细列能从关联记录带入");
                if (field.numbering != null) {
                    require(field.type == Kind.TEXT && field.snapshot == null
                                    && field.numbering.prefix.matches("[\\p{L}\\p{N}_-]{0,10}"),
                            field.label + "：自动编号仅支持单行文本，前缀最多 10 位字母、数字、汉字、下划线或短横线");
                }
                if (field.snapshot != null) validateSnapshot(field);
                require((field.type == Kind.DECISION) == (field.decision != null), field.label + "：判断字段须配置判断表");
                if (field.decision != null) validateDecision(field);
                require((field.type == Kind.FILE) == (field.file != null), field.label + "：附件须配置文件限制");
                if (field.file != null) {
                    unique(field.file.accept, Format::name, 1, Format.values().length, "附件格式");
                    require(field.file.maxSizeKB > 0 && field.file.maxSizeKB <= 5120, "单个附件大小须在 1 至 5120 KB 之间");
                }
                require((field.type == Kind.FORMULA) == (field.formula != null), field.label + "：计算字段需要公式");
                if (field.formula != null) {
                    var formula = field.formula;
                    require(!field.required && formula.op != null, "计算字段只读且必须选择运算符");
                    for (String key : new String[]{formula.left, formula.right}) {
                        Field source = field(key);
                        require(source.snapshot == null && (source.type == Kind.NUMBER || source.type == Kind.DURATION
                                        || source.type == Kind.DETAIL && source.total != null)
                                && (source.visibleRole.isEmpty() || source.visibleRole.equals("*")
                                || source.visibleRole.equals(field.visibleRole)),
                                field.label + "：公式只能引用有权读取的数字和明细合计，「" + source.label + "」不符合（计算字段不能再引用计算字段）");
                    }
                }
                require((field.type == Kind.DURATION) == (field.dateSpan != null), field.label + "：日期区间须配置起止日期");
                if (field.dateSpan != null) {
                    var span = field.dateSpan;
                    require(!field.required && span.unit != null, field.label + "：日期区间只读且须选择自然日或工作日");
                    for (String key : new String[]{span.from, span.to}) {
                        var source = field(key);
                        boolean compatible = span.unit == DayUnit.HOUR
                                ? source.type == Kind.DATETIME : source.type == Kind.DATE;
                        require(compatible && source.snapshot == null
                                        && (source.visibleRole.isEmpty() || source.visibleRole.equals("*")
                                        || source.visibleRole.equals(field.visibleRole)),
                                field.label + "：日期区间只能引用可读取的日期字段");
                    }
                    require(span.unit != DayUnit.WORKDAY || span.calendar != null,
                            field.label + "：工作日计算必须配置工作日历");
                    if (span.calendar != null) {
                        var calendar = new WorkCalendar(span.calendar.firstYear(), span.calendar.lastYear(),
                                span.calendar.weekdays(), span.calendar.holidays(), span.calendar.extraDays(), 0);
                        calendar.validate();
                    }
                    require(span.unit == DayUnit.WORKDAY || span.calendar == null,
                            field.label + "：自然日和小时计算不能配置工作日历");
                    require(span.unit != DayUnit.HOUR || !span.includeStart,
                            field.label + "：小时计算不使用包含起始日");
                }
                if (field.type == Kind.STATE) {
                    require(!field.required, field.label + "：受控状态自动初始化，不可设为必填");
                    unique(field.options, Function.identity(), 2, 30, field.label + "状态");
                } else if (field.type == Kind.CHOICE) {
                    unique(field.options, Function.identity(), 1, 100, field.label + "选项");
                } else {
                    require(field.options != null && field.options.isEmpty(), field.label + "不能配置选项");
                }
                if (field.type == Kind.REFERENCE) {
                    app.module(field.target);
                } else {
                    require(field.target == null, field.label + "不能配置关联模块");
                }
                if (field.filter != null) {
                    require(field.type == Kind.REFERENCE, field.label + "：只有关联字段能设置可选条件");
                    Expr.parse(field.filter).condition(new Expr.Env(app, Expr.Shape.of(app.module(field.target)),
                            Map.of("doc", Expr.Shape.of(this))));
                }
                if (field.initial != null) {
                    require(field.formula == null && field.dateSpan == null && field.decision == null
                                    && field.snapshot == null && field.numbering == null && field.type != Kind.STATE
                                    && field.type != Kind.FILE && field.type != Kind.DETAIL,
                            field.label + "：只读、计算、状态、附件和明细字段不能设置默认值");
                    requireAssignable(app, Expr.Env.of(app, this), field.initial, field,
                            field.label + "的默认值");
                }
            }
            if (ledger != null) validateLedger(app);
            if (reminder != null) {
                require(field(reminder.date).type == Kind.DATE && field(reminder.date).snapshot == null
                                && reminder.state != null && states.contains(reminder.state),
                        "待办需要有效的日期字段和状态");
                if (reminder.calendar != null) reminder.calendar.validate();
                if (reminder.origin != null) {
                    var ref = field(reminder.origin.reference);
                    require(ref.type == Kind.REFERENCE && ref.required && !id.equals(ref.target)
                                    && reminder.origin.state != null && app.module(ref.target).states.contains(reminder.origin.state),
                            "待办来源须为指向其他模块的必填关联，并选择有效来源状态");
                }
            }
            if (claim != null) {
                require(scope != Scope.OWN && ledger == null && actions.stream().noneMatch(a -> a.approval != null)
                        && validRole(claim.role) && !claim.role.isBlank() && (readRole.equals("*") || readRole.equals(claim.role))
                        && claim.limit > 0 && claim.limit <= 100000, "领取需要共享台账、可查看的领取岗位和 1 至 100000 的名额，不可同时启用分账或审批");
                if (claim.recycle != null) {
                    var rule = claim.recycle;
                    require(rule.holdDays >= 0 && rule.holdDays <= 3650 && rule.idleDays > 0 && rule.idleDays <= 3650,
                            "保护期为 0 至 3650 天，空闲期为 1 至 3650 天");
                    require(rule.basis != null, "请选择空闲起算口径");
                    var source = app.module(rule.source);
                    require(!source.id.equals(id) && id.equals(source.field(rule.reference).target)
                            && source.actions != null && source.actions.stream().anyMatch(a -> a != null && java.util.Objects.equals(a.name, rule.action)),
                            "请绑定关联模块、指回本模块的字段及有效活动动作");
                }
            }
            for (Action a : actions) {
                require(a.from != null && a.to != null && states.contains(a.from) && states.contains(a.to)
                                && (!a.from.equals(a.to) || !a.transitions.isEmpty() || !a.effects.isEmpty()),
                        a.name + "：请选择有效状态，至少改变一个状态维度或配置一项效果");
                require(validRole(a.role), a.name + "：请检查岗位");
                if (a.when != null) condition(app, a.when, a.name + "的执行条件");
                validateEffect(app, a);
            }
            require(checks.size() <= 10, name + "：最多配置 10 条校验");
            for (var check : checks) {
                require(check != null && check.expr != null && !check.expr.isBlank() && check.message != null
                        && !check.message.isBlank() && check.message.length() <= 100, name + "：请填写校验条件和 100 字以内的提示");
                condition(app, check.expr, name + "的校验");
            }
            var dimensions = fields.stream().filter(f -> f.type == Kind.STATE).toList();
            Set<String> reachable = new HashSet<>(List.of(states.getFirst()));
            var reached = new java.util.HashMap<String, Set<String>>();
            for (var f : dimensions) reached.put(f.id, new HashSet<>(List.of(f.options.getFirst())));
            boolean changed;
            do {
                changed = false;
                for (Action action : actions) {
                    if (reachable.contains(action.from) && action.transitions.stream().allMatch(t -> reached.get(t.field).contains(t.from))) {
                        changed |= reachable.add(action.to);
                        if (action.approval != null) changed |= reachable.add(action.approval.approved);
                        for (var t : action.transitions) changed |= reached.get(t.field).add(t.to);
                    }
                }
            } while (changed);
            for (String state : states) require(reachable.contains(state), name + "：没有动作能到达「" + state + "」");
            for (var f : dimensions) for (var option : f.options) {
                require(reached.get(f.id).contains(option), f.label + "：没有动作能到达「" + option + "」");
            }
        }
    }

    /** 该字段是否由某个动作效果按数量增减维护，维护中的字段不能在编辑记录时手工改写。 */
    boolean maintained(String module, String field) {
        return modules.stream().flatMap(m -> m.actions.stream()).flatMap(a -> a.effects.stream())
                .anyMatch(e -> module.equals(e.module) && e.set.stream()
                        .anyMatch(s -> s.op != Op.SET && field.equals(s.field)));
    }

    Module module(String id) {
        return modules.stream().filter(m -> m.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("找不到关联或目标模块"));
    }

    void validate() {
        require(bdl == 1, "仅支持 BDL 1");
        checkLabel(name);
        if (!releaseReviewer.isEmpty()) checkLabel(releaseReviewer);
        require(source.length() <= 4000 && decisions.size() <= 40, "原始需求最多 4000 字，待确认项最多 40 条");
        for (var d : decisions) {
            require(d != null && d.question != null && !d.question.isBlank() && d.question.length() <= 300
                    && d.answer != null && d.answer.length() <= 1000, "请填写问题，问题限 300 字，答复限 1000 字");
        }
        unique(modules, Module::id, 1, 24, "模块标识");
        unique(modules, Module::name, 1, 24, "模块名称");
        for (var d : decisions) {
            if (d.module != null) module(d.module);
            if (d.evidence != null) checkEvidence(source, d.evidence);
        }
        modules.forEach(m -> m.validate(this));
        if (visitBinding != null) visitBinding.validate(this);
        unique(reports, Report::id, 0, 24, "报表标识");
        unique(reports, Report::name, 0, 24, "报表名称");
        for (var report : reports) {
            checkId(report.id(), "报表「" + report.name() + "」的");
            report.validate(this);
        }
        var resources = new HashSet<String>();
        var endpoints = new HashSet<String>();
        for (var m : modules) {
            if (m.ledger != null) require(resources.add(m.field(m.ledger.resource).target), "同一资源台账只能绑定一个分账模块");
            if (m.allocation != null) m.validateAllocation(this, endpoints);
            if (m.pattern != null) m.pattern.validate(m);
        }
        require(java.util.Collections.disjoint(resources, endpoints), "分配台账不能同时作为共享分账资源");
    }

    void requireResolved() {
        for (var d : decisions) require(!d.answer.isBlank(), "E050：尚未确认「" + d.question + "」");
    }

    Definition project(Platform.User user) {
        var visible = modules.stream().filter(m -> m.readable(user))
                .map(m -> m.project(user, this)).filter(m -> !m.fields.isEmpty()).toList();
        return new Definition(bdl, name, visible, "", List.of(), reports.stream()
                .map(r -> r.project(visible)).filter(java.util.Objects::nonNull).toList(), "",
                visitBinding != null && visitBinding.allowed(this, user) ? visitBinding : null);
    }

    static <T> void unique(List<T> list, Function<T, String> key, int min, int max, String label) {
        require(list != null && list.size() >= min && list.size() <= max,
                label + "数量必须在 " + min + " 至 " + max + " 之间");
        var used = new HashSet<String>();
        for (T item : list) {
            require(item != null, label + "不能为空");
            String value = key.apply(item);
            checkLabel(value);
            require(used.add(value), label + "重复：" + value);
        }
    }

    private static boolean validRole(String value) {
        return value != null && value.length() <= 40 && value.equals(value.strip());
    }

    static void checkLabel(String value) {
        require(value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= 40,
                "名称、岗位和选项必须填写，不能有首尾空格，最多 40 字");
    }

    private static void checkId(String id) {
        checkId(id, "");
    }

    private static void checkId(String id, String at) {
        require(id != null && id.matches("[a-z][a-z0-9_]{0,19}"),
                at + "标识「" + id + "」须以小写字母开头，仅含小写字母、数字或下划线，最多 20 位");
    }

    /** 字段标识要能写进表达式：不能是关键字；可用点号取值的字段不能与 doc/line/target 前缀重名。 */
    private static void checkFieldId(Field field, String at) {
        checkId(field.id, at);
        require(!Set.of("and", "or", "not", "in", "true", "false", "null").contains(field.id)
                        && (field.type != Kind.REFERENCE && field.type != Kind.DETAIL
                        || !Set.of("doc", "line", "target").contains(field.id)),
                at + "标识「" + field.id + "」是表达式保留字，请更换");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
