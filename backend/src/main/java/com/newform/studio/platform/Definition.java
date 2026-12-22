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

    public record Field(String id, String label, Kind type, boolean required, List<String> options, String target,
                        String visibleRole, List<Field> columns, String total, Formula formula, FilePolicy file,
                        DecisionTable decision, Snapshot snapshot, DateSpan dateSpan, Carry lookup,
                        Numbering numbering) {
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

        void validateDetail(Definition app) {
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
                checkId(column.id, at);
                require((column.type == Kind.TEXT || column.type == Kind.NUMBER || column.type == Kind.DATE
                        || column.type == Kind.REFERENCE || column.type == Kind.FORMULA)
                        && column.columns.isEmpty() && column.visibleRole.isEmpty() && column.total == null
                        && column.file == null && column.decision == null && column.snapshot == null
                        && column.dateSpan == null && column.numbering == null
                        && column.options != null && column.options.isEmpty(), "请检查明细列类型及配置");
                if (column.type == Kind.REFERENCE) app.module(column.target);
                else require(column.target == null, at + "只有关联列能指定关联模块");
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
    public record Step(String role, boolean all, Rule when, Integer timeoutHours) {
        public Step(String role, boolean all, Rule when) {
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
    public enum Direction { IN, OUT, REVERSE }
    /** 动作按明细逐行增减关联记录上的数量字段；REVERSE 撤销本单尚未撤销的过账。 */
    public record StockEffect(String detail, String item, String quantity, String target, Direction direction) {}
    /** 余额模块的唯一键：按这组字段定位唯一一条余额记录。 */
    public record Balance(List<String> keys) {
        public Balance {
            if (keys == null) keys = List.of();
        }
    }
    /** 动作的数量过账：按键定位余额记录，只写 to 为入库、只写 from 为出库、都写为调拨；reverse 为撤销本单过账。 */
    public record Post(String ledger, String field, String lines, String quantity, Map<String, String> from,
                       Map<String, String> to, Boolean reverse) {
        public Post {
            if (reverse == null) reverse = false;
            if (from == null) from = Map.of();
            if (to == null) to = Map.of();
        }
        public Post(String ledger, String field, String lines, String quantity, Map<String, String> from,
                    Map<String, String> to) {
            this(ledger, field, lines, quantity, from, to, false);
        }
    }
    public record Action(String name, String from, String to, String role, Rule when, Move move, Approval approval,
                         List<Transition> transitions, Boolean aiExposed, StockEffect stock, List<Post> post) {
        public Action {
            if (transitions == null) transitions = List.of();
            if (aiExposed == null) aiExposed = false;
            if (post == null) post = List.of();
        }
        public Action(String name, String from, String to, String role, Rule when, Move move, Approval approval,
                      List<Transition> transitions, Boolean aiExposed, StockEffect stock) {
            this(name, from, to, role, when, move, approval, transitions, aiExposed, stock, List.of());
        }
        public Action(String name, String from, String to, String role, Rule when, Move move, Approval approval,
                      List<Transition> transitions, Boolean aiExposed) {
            this(name, from, to, role, when, move, approval, transitions, aiExposed, null);
        }
        public Action(String name, String from, String to, String role, Rule when, Move move, Approval approval,
                      List<Transition> transitions) {
            this(name, from, to, role, when, move, approval, transitions, false);
        }
        public Action(String name, String from, String to, String role, Rule when, Move move, Approval approval) {
            this(name, from, to, role, when, move, approval, List.of());
        }
        public Action(String name, String from, String to, String role, Rule when) {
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
                         Balance balance) {
        public Module {
            if (fields == null) fields = List.of();
            if (states == null) states = List.of();
            if (actions == null) actions = List.of();
            if (layouts == null) layouts = List.of();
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
            return new Module(id, name, allowed, states, actions.stream()
                    .filter(a -> user.allows(a.role) && (a.when == null || field(a.when.field).visible(user))
                            && a.transitions.stream().allMatch(t -> field(t.field).visible(user))
                            && (a.approval == null || a.approval.steps.stream()
                            .allMatch(s -> s.when == null || field(s.when.field).visible(user)))).toList(),
                    readRole, writeRole, scope, ledger,
                    reminder != null && field(reminder.date).visible(user) && (reminder.origin == null
                            || allowed.contains(field(reminder.origin.reference))) ? reminder : null, claim, allocation,
                    selected.values().stream().map(layout -> layout.project(allowed)).toList(), pattern, balance);
        }

        List<Action> available(String state, Map<String, String> values) {
            return actions.stream().filter(a -> a.from.equals(state)
                    && a.transitions.stream().allMatch(t -> t.from.equals(values.get(t.field)))
                    && (a.when == null || a.when.matches(this, values))).toList();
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

        private void validateStock(Definition app, Action a) {
            var effect = a.stock;
            require(ledger == null && allocation == null && a.move == null && a.approval == null && !a.aiExposed
                            && a.post.isEmpty(),
                    a.name + "：库存过账仅支持普通动作，不能同时分账、分配、审批、数量过账或开放办理助手");
            require(effect.direction != null, a.name + "：请选择入库、出库或撤销");
            if (effect.direction == Direction.REVERSE) return;
            var detail = field(effect.detail);
            require(detail.type == Kind.DETAIL, a.name + "：请选择过账明细");
            var item = detail.column(effect.item);
            var quantity = detail.column(effect.quantity);
            require(item.type == Kind.REFERENCE && quantity.numeric(), a.name + "：请选择明细中的物品关联列和数量列");
            var stocked = app.module(item.target);
            require(!stocked.id.equals(id) && stocked.ledger == null && stocked.allocation == null
                            && stocked.balance == null,
                    a.name + "：库存须记在另一个未启用分账、分配或余额键的模块上");
            var target = stocked.field(effect.target);
            require(target.type == Kind.NUMBER && target.snapshot == null && target.visibleRole.isEmpty(),
                    a.name + "：库存字段须为「" + stocked.name + "」中公开的数字字段");
            require(app.modules.stream().noneMatch(m -> m.ledger != null
                            && stocked.id.equals(m.field(m.ledger.resource).target)
                            && (target.id.equals(m.ledger.opening)
                            || m.ledger.reservation != null && target.id.equals(m.ledger.reservation.year()))),
                    a.name + "：分账台账的期初量不能同时做库存过账");
        }

        private void validatePosts(Definition app, Action a) {
            require(a.stock == null, a.name + "：不能同时配置库存过账和数量过账");
            require(ledger == null && allocation == null && a.move == null && a.approval == null
                            && a.transitions.isEmpty() && !a.aiExposed,
                    a.name + "：数量过账仅支持普通动作，不能同时分账、分配、审批、状态维度或开放办理助手");
            if (a.post.size() == 1 && Boolean.TRUE.equals(a.post.getFirst().reverse())) return;
            var seen = new HashSet<Post>();
            for (Post p : a.post) {
                require(p != null && !Boolean.TRUE.equals(p.reverse()), a.name + "：撤销过账必须单独配置为唯一的反向条目");
                require(p.ledger != null && !p.ledger.equals(id), a.name + "：请选择其他模块作为余额模块");
                var stocked = app.module(p.ledger);
                require(stocked.balance != null && !stocked.balance.keys().isEmpty(),
                        a.name + "：「" + stocked.name() + "」未声明余额键，不能按键过账");
                var target = stocked.field(p.field);
                require(target.type == Kind.NUMBER && target.snapshot == null && target.visibleRole.isEmpty(),
                        a.name + "：余额字段须为「" + stocked.name() + "」中公开的数字字段");
                var detail = field(p.lines);
                require(detail.type == Kind.DETAIL, a.name + "：请选择过账明细");
                var quantity = detail.column(p.quantity);
                require(quantity.numeric(), a.name + "：请选择明细中的数量列");
                require(seen.add(p), a.name + "：同一过账条目重复配置");
                require(!p.from.isEmpty() || !p.to.isEmpty(), a.name + "：请至少指定来源键或去向键");
                for (var side : List.of(p.from, p.to)) {
                    if (side.isEmpty()) continue;
                    require(side.keySet().equals(new HashSet<>(stocked.balance.keys())),
                            a.name + "：来源和去向的键必须与「" + stocked.name() + "」的余额键一致");
                    for (var key : stocked.balance.keys()) {
                        var keyField = stocked.field(key);
                        var linked = app.module(keyField.target);
                        var binding = side.get(key);
                        require(binding != null && !binding.isBlank(),
                                a.name + "：请为余额键「" + keyField.label + "」指定来源");
                        if (binding.contains(".")) {
                            var parts = binding.split("\\.", -1);
                            require(parts.length == 2 && parts[0].equals(detail.id),
                                    a.name + "：键「" + keyField.label + "」须绑定本明细的关联列");
                            var column = detail.column(parts[1]);
                            require(column.type == Kind.REFERENCE && keyField.target.equals(column.target),
                                    a.name + "：键「" + keyField.label + "」须绑定指向「" + linked.name() + "」的关联列");
                        } else {
                            var header = fields.stream().filter(f -> f.id.equals(binding)).findFirst()
                                    .orElseThrow(() -> new IllegalArgumentException(
                                            a.name + "：键「" + keyField.label + "」绑定了不存在的字段 " + binding));
                            require(header.type == Kind.REFERENCE && header.target != null
                                            && keyField.target.equals(header.target) && header.snapshot == null
                                            && header.visibleRole.isEmpty(),
                                    a.name + "：键「" + keyField.label + "」须绑定指向「" + linked.name() + "」的公开表头关联字段");
                        }
                    }
                }
            }
        }

        private void validateEffect(Definition app, Action a) {
            require(!a.aiExposed || a.move == null && allocation == null && ledger == null,
                    "办理助手仅支持普通流转或不涉及分账的发起审批");
            if (a.stock != null) validateStock(app, a);
            if (!a.post.isEmpty()) validatePosts(app, a);
            if (!a.transitions.isEmpty()) {
                require(a.approval == null && ledger == null && allocation == null, "受控状态只能由非分账、非分配的普通动作修改");
                unique(a.transitions, Transition::field, 1, 60, a.name + "的受控状态");
                for (var t : a.transitions) {
                    var f = field(t.field);
                    require(f.type == Kind.STATE && t.from != null && t.to != null && !t.from.equals(t.to)
                            && f.options.contains(t.from) && f.options.contains(t.to), a.name + "：请选择不同的有效维度状态");
                    require(a.when == null || !t.field.equals(a.when.field) || a.when.matches(this, Map.of(t.field, t.from)),
                            a.name + "：动作条件与维度起点冲突");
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
                validateRule(step.when);
            }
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
                checkId(field.id, "字段「" + field.label + "」的");
                require(field.type != null, "请选择字段类型");
                require(validRole(field.visibleRole), "字段岗位格式不正确");
                field.validateDetail(app);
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
                                && (!a.from.equals(a.to) || !a.transitions.isEmpty()),
                        a.name + "：请选择有效状态，至少改变一个状态维度");
                require(validRole(a.role), a.name + "：请检查岗位");
                validateRule(a.when);
                validateEffect(app, a);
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

    /** 该字段是否由某个出入库动作维护，维护中的字段不能在编辑记录时手工改写。 */
    boolean stockTarget(String module, String field) {
        return modules.stream().anyMatch(source -> source.actions.stream().anyMatch(a ->
                a.stock != null && a.stock.direction != Direction.REVERSE && field.equals(a.stock.target)
                        && module.equals(source.field(a.stock.detail).column(a.stock.item).target)
                || a.post.stream().anyMatch(p -> !Boolean.TRUE.equals(p.reverse())
                        && module.equals(p.ledger) && field.equals(p.field))));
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

    static void require(boolean valid, String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
