package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Action;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.newform.studio.platform.Definition.require;

final class ReleaseReview {
    record Case(String title, int steps, List<String> differences) {}
    record Report(UUID id, int active, int waiting, List<String> changes, List<Case> cases, String signer, Signoff signoff,
                  List<SchemaChange.Impact> impacts) {
        Report {
            if (impacts == null) impacts = List.of();
        }
    }
    record Approval(UUID id, String reason, boolean acceptDifferences, boolean acceptImpact) {
        Approval(UUID id, String reason, boolean acceptDifferences) {
            this(id, reason, acceptDifferences, false);
        }
    }
    record Request(String reason) {}
    record Signoff(String reason, Boolean approved, String note, String decidedAt) {}
    record Assignment(String application, String author, String reason, String expires, Report report) {}
    record Verdict(Boolean approved, String note) {}

    private final Platform platform;
    private final Scenarios scenarios;

    ReleaseReview(Platform platform, Scenarios scenarios) {
        this.platform = platform;
        this.scenarios = scenarios;
    }

    Report prepare(User user, Platform.Save candidate) {
        user.requireAdmin();
        var definition = candidate.definition();
        require(definition != null, "缺少发布定义");
        definition.validate();
        definition.requireResolved();
        int active = 0;
        int waiting = 0;
        Definition previous = null;
        var cases = new ArrayList<Case>();
        List<SchemaChange.Impact> impacts = List.of();
        if (candidate.id() == null) {
            require(candidate.revision() == 0 && candidate.conversion() == null, "新应用不能指定旧版本或迁移");
        } else {
            var current = platform.db.fetchOne("""
                    select active, (select count(*) from nf_approval where app_id=a.id and outcome is null),package_id
                    from nf_app a where id=? and revision=? and deleted_at is null
                    """, candidate.id(), candidate.revision());
            require(current != null, "草稿已变化，请重新打开应用");
            if (current.get(2) != null) AppPackages.checkDependencies(platform.db, user, definition);
            active = current.get(0, int.class);
            waiting = current.get(1, int.class);
            if (active > 0) {
                previous = platform.release(platform.db, candidate.id(), active);
                impacts = impacts(platform.db, candidate, previous);
            } else require(candidate.conversion() == null, "未发布的应用不能迁移");
            for (var row : platform.db.fetch("select title,scenario from nf_scenario where app_id=? order by recorded_at", candidate.id())) {
                var scenario = platform.mapper.readValue(row.get(1).toString(), Scenarios.Scenario.class);
                cases.add(new Case(row.get(0, String.class), scenario.steps().size(), scenarios.differences(user, definition, scenario)));
            }
        }
        String signer = previous != null && !previous.releaseReviewer().isEmpty()
                ? previous.releaseReviewer() : definition.releaseReviewer();
        for (var login : List.of(signer, definition.releaseReviewer()).stream().distinct().toList()) {
            if (!login.isEmpty()) require(platform.db.fetchOne(
                    "select id from nf_user where login=? and id<>?", login, user.id()) != null,
                    "发布复核人须为其他已存在的成员，请核对账号：" + login);
        }
        var report = new Report(UUID.randomUUID(), active, waiting, changes(previous, definition), cases, signer, null,
                impacts);
        platform.db.transaction(c -> {
            var tx = c.dsl();
            tx.execute("insert into nf_release_review(id,reviewer,candidate,report) values(?,?,?::jsonb,?::jsonb)",
                    report.id, user.id(), platform.mapper.writeValueAsString(candidate), platform.mapper.writeValueAsString(report));
            AccessAudit.design(tx, user, AccessAudit.Design.REVIEW, report.id,
                    definition.name() + " · " + (candidate.id() == null ? "新应用" : candidate.id())
                            + " · 基线 v" + report.active + " · 变更 " + report.changes.size() + " 项 · 回放 " + cases.size() + " 例");
        });
        return report;
    }

    private static String reason(String input) {
        require(input != null && !input.isBlank() && input.length() <= 500, "请填写发布原因，最多 500 字");
        return input.strip();
    }

    Signoff request(User user, UUID id, Request request) {
        user.requireAdmin();
        var reason = reason(request.reason);
        platform.db.transaction(c -> {
            var tx = c.dsl();
            var signer = tx.fetchOne("""
                    update nf_release_review r set signer=u.id, request_reason=? from nf_user u
                    where r.id=? and r.reviewer=? and r.signer is null and r.expires_at>clock_timestamp()
                      and u.login=r.report->>'signer' and u.id<>r.reviewer returning u.login
                    """, reason, id, user.id());
            require(signer != null, "无法发起复核，请检查复核人、审阅有效期和提交状态");
            AccessAudit.design(tx, user, AccessAudit.Design.REQUEST, id, "复核人：" + signer.get(0));
        });
        return new Signoff(reason, null, null, null);
    }

    List<Assignment> assignments(User user) {
        return platform.db.fetch("""
                select r.candidate->'definition'->>'name',u.login,r.request_reason,r.expires_at::text,r.report
                from nf_release_review r join nf_user u on u.id=r.reviewer
                where r.signer=? and r.approved is null and r.expires_at>clock_timestamp() order by r.expires_at
                """, user.id()).map(r -> new Assignment(r.get(0, String.class), r.get(1, String.class),
                r.get(2, String.class), r.get(3, String.class), platform.mapper.readValue(r.get(4).toString(), Report.class)));
    }

    void decide(User user, UUID id, Verdict verdict) {
        require(verdict.approved != null && verdict.note != null && !verdict.note.isBlank() && verdict.note.length() <= 500,
                "请选择复核结果并填写复核意见，最多 500 字");
        platform.db.transaction(c -> {
            var tx = c.dsl();
            int count = tx.execute("""
                    update nf_release_review set approved=?,signoff_note=?,decided_at=clock_timestamp()
                    where id=? and signer=? and reviewer<>? and approved is null and expires_at>clock_timestamp()
                    """, verdict.approved, verdict.note.strip(), id, user.id(), user.id());
            require(count == 1, "复核已过期、已处理或不属于当前成员");
            AccessAudit.design(tx, user, AccessAudit.Design.SIGNOFF, id, verdict.approved ? "同意" : "不同意");
        });
    }

    Signoff status(User user, UUID id) {
        user.requireAdmin();
        var row = platform.db.fetchOne("""
                select request_reason,approved,signoff_note,decided_at::text from nf_release_review
                where id=? and reviewer=? and signer is not null and expires_at>clock_timestamp()
                """, id, user.id());
        require(row != null, "未发起复核或审阅已失效，请重新审阅");
        return row.into(Signoff.class);
    }

    void cancel(User user, UUID id) {
        user.requireAdmin();
        platform.db.transaction(c -> {
            var tx = c.dsl();
            if (tx.execute("delete from nf_release_review where id=? and reviewer=?", id, user.id()) == 1) {
                AccessAudit.design(tx, user, AccessAudit.Design.CANCEL, id, "撤回审阅");
            }
        });
    }

    Platform.App approve(User user, Approval approval) {
        user.requireAdmin();
        var reason = reason(approval.reason);
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var row = tx.fetchOne("""
                    delete from nf_release_review where id=? and reviewer=? and expires_at>clock_timestamp()
                    returning candidate,report,request_reason,approved,signoff_note,decided_at::text
                    """, approval.id, user.id());
            require(row != null, "审阅已过期、已使用或不属于当前用户，请重新审阅");
            var input = platform.mapper.readValue(row.get(0).toString(), Platform.Save.class);
            var report = platform.mapper.readValue(row.get(1).toString(), Report.class);
            if (report.signer != null && !report.signer.isEmpty()) {
                require(Boolean.TRUE.equals(row.get(3, Boolean.class)), "未取得指定成员的复核同意");
                require(reason.equals(row.get(2, String.class)), "发布原因与复核时不一致，请重新审阅");
                var signature = new Signoff(reason, true, row.get(4, String.class), row.get(5, String.class));
                report = new Report(report.id, report.active, report.waiting, report.changes, report.cases, report.signer,
                        signature, report.impacts);
            }
            require(approval.acceptDifferences || report.cases.stream().allMatch(test -> test.differences.isEmpty()),
                    "存在回放差异，请确认后再发布");
            require(approval.acceptImpact || report.impacts.isEmpty(), "本次修改会影响已有数据，请确认影响范围后再发布");
            if (input.id() != null) {
                var current = tx.fetchOne("select package_id from nf_app where id=? and active=? and revision=? for update",
                        input.id(), report.active, input.revision());
                require(current != null, "审阅后草稿已变化，请重新打开应用");
                if (current.get(0) != null) {
                    tx.execute("lock table nf_membership in share mode");
                    AppPackages.checkDependencies(tx, user, input.definition());
                }
                var counts = tx.fetchSingle("""
                        select (select count(*) from nf_scenario where app_id=?),
                               (select count(*) from nf_approval where app_id=? and outcome is null)
                        """, input.id(), input.id());
                require(counts.get(0, int.class) == report.cases.size() && counts.get(1, int.class) == report.waiting,
                        "审阅后案例或在途数量已变化，请重新审阅");
                if (report.active > 0) {
                    require(report.impacts.equals(impacts(tx, input, platform.release(tx, input.id(), report.active))),
                            "审阅后数据已变化，请重新审阅");
                }
            }
            var published = new Platform(tx, platform.mapper).save(user, input, true, reason, report);
            AccessAudit.design(tx, user, AccessAudit.Design.RELEASE, report.id,
                    input.definition().name() + " · " + published.id() + " · 已激活 v" + published.active());
            return published;
        });
    }

    private static List<SchemaChange.Impact> impacts(DSLContext tx, Platform.Save candidate, Definition previous) {
        var target = candidate.conversion() == null ? null : Conversion.target(previous, candidate.definition());
        return SchemaChange.plan(tx, candidate.id(), previous, candidate.definition(), target).impacts();
    }

    private static String role(String role) {
        return role.isEmpty() ? "仅管理员" : role.equals("*") ? "全部成员" : role;
    }

    private static String access(Module m) {
        String scope = switch (m.scope()) {
            case OWN -> "本人";
            case DEPARTMENT -> "本部门";
            case ALL -> "全部记录";
        };
        return "查看：" + role(m.readRole()) + "，填报：" + role(m.writeRole()) + "，范围：" + scope;
    }

    /** 表达式中的字段标识换成中文名称，便于复核人阅读。 */
    private static String readable(Definition app, Module m, String expression) {
        var labels = new LinkedHashMap<String, String>(Map.of("line", "行", "doc", "本单", "target", "目标"));
        for (var module : app.modules()) {
            if (module != m) module.fields().forEach(f -> labels.putIfAbsent(f.id(), f.label()));
        }
        for (var f : m.fields()) f.columns().forEach(c -> labels.put(c.id(), c.label()));
        for (var f : m.fields()) labels.put(f.id(), f.label());
        var token = Pattern.compile("\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[\\p{L}_][\\p{L}\\p{N}_]*");
        return token.matcher(expression).replaceAll(match ->
                Matcher.quoteReplacement(labels.getOrDefault(match.group(), match.group())));
    }

    private static String condition(Definition app, Module m, String when) {
        return when == null ? "" : "，当 " + readable(app, m, when);
    }

    private static String describe(Definition app, Module m, Action action) {
        String description = role(action.role()) + "：" + action.from() + " → " + action.to()
                + condition(app, m, action.when()) + (action.aiExposed() ? "，开放办理助手" : "");
        var approval = action.approval();
        if (approval != null) {
            for (var step : approval.steps()) {
                description += " → " + role(step.role()) + (step.all() ? "会签" : "或签") + condition(app, m, step.when());
            }
            description += " → " + approval.approved() + (approval.partial() ? "，允许部分核准" : "");
        }
        if (action.move() != null) {
            var move = action.move();
            description += "，" + move.from() + " → " + move.to() + (move.partial() ? "（可分批）" : "（全额）");
        }
        for (var t : action.transitions()) {
            description += "，" + m.field(t.field()).label() + "：" + t.from() + " → " + t.to();
        }
        for (var effect : action.effects()) description += "；" + describe(app, m, effect);
        return description;
    }

    private static String describe(Definition app, Module m, Definition.Effect effect) {
        var each = effect.each() == null ? "" : "按「" + m.field(effect.each()).label() + "」逐行";
        String text = switch (effect.type()) {
            case REVERSE -> "撤销本单过账";
            case NOTIFY -> "通知 " + role(effect.role());
            case CUSTOM -> "执行扩展「" + effect.plugin() + "」";
            case CREATE -> each + "生成「" + app.module(effect.module()).name() + "」单据";
            case UPDATE -> {
                var target = effect.module() == null ? m : app.module(effect.module());
                var sets = effect.set().stream().map(a -> (a.field().equals("$state") ? "状态"
                        : target.field(a.field()).label()) + switch (a.op()) {
                    case SET -> " = ";
                    case ADD -> " += ";
                    case SUBTRACT -> " -= ";
                } + readable(app, m, a.value())).toList();
                var locator = !effect.keys().isEmpty()
                        ? "（按 " + String.join("、", target.balance().keys().stream()
                                .map(k -> target.field(k).label() + "=" + readable(app, m, effect.keys().get(k))).toList())
                                + (effect.create() ? "，不存在时新建" : "") + "）"
                        : effect.record() != null ? "（" + readable(app, m, effect.record()) + "）" : "";
                yield each + "更新「" + target.name() + "」" + locator + "：" + String.join("，", sets)
                        + (effect.allowNegative() ? "（允许负数）" : "");
            }
        };
        return text + condition(app, m, effect.when());
    }

    private static String balanceKeys(Module m) {
        if (m == null || m.balance() == null || m.balance().keys().isEmpty()) return "无";
        return String.join("、", m.balance().keys().stream().map(key -> m.field(key).label()).toList());
    }

    private static List<String> changes(Definition previous, Definition next) {
        var changes = new ArrayList<String>();
        if (!Objects.equals(previous == null ? null : previous.visitBinding(), next.visitBinding())) {
            var binding = next.visitBinding();
            changes.add(binding == null ? "关闭拜访助手" : "拜访助手绑定变化：确认后新建"
                    + next.module(binding.visit()).name() + "及关联的" + next.module(binding.promise()).name());
        }
        String oldReviewer = previous == null ? "" : previous.releaseReviewer();
        if (!oldReviewer.equals(next.releaseReviewer())) {
            changes.add("发布复核人：" + (oldReviewer.isEmpty() ? "未设置" : oldReviewer) + " → "
                    + (next.releaseReviewer().isEmpty() ? "取消复核" : next.releaseReviewer()));
        }
        if (previous != null) {
            if (!previous.name().equals(next.name())) changes.add("应用改名：" + previous.name() + " → " + next.name());
            if (!previous.source().equals(next.source())) changes.add("需求原文有变化");
            for (var d : previous.decisions()) {
                if (!next.decisions().contains(d)) changes.add("原确认已移除或修改：" + decision(previous, d));
            }
        }
        for (var d : next.decisions()) {
            if (previous == null || !previous.decisions().contains(d)) changes.add("确认结论：" + decision(next, d));
        }
        if (!next.reports().equals(previous == null ? List.of() : previous.reports())) changes.add("报表配置变化，现有 " + next.reports().size() + " 张");
        for (var m : next.modules()) {
            var old = previous == null ? null : previous.modules().stream().filter(x -> x.id().equals(m.id())).findFirst().orElse(null);
            if (m.equals(old)) continue;
            String prefix = m.name() + " · ";
            if (old == null) changes.add(prefix + "新增模块，" + m.fields().size() + " 个字段");
            else if (!m.name().equals(old.name())) changes.add(prefix + "原模块名：" + old.name());
            if (old == null && m.pattern() != null) {
                var pattern = m.pattern();
                String title = switch (pattern.kind()) {
                    case APPROVAL -> "逐级审批";
                    case RESERVATION -> "额度审批";
                    case POOL -> "共享领取";
                    case ALLOCATION -> "跨单分配";
                    case CUSTODY -> "借出归还，" + (pattern.inspection() ? "归还待检" : "直接回库")
                            + (pattern.purchase() ? "，允许转购" : "，不允许转购");
                };
                changes.add(prefix + "绑定业务模式 v" + pattern.version() + "：" + title);
            }
            if (old == null || !access(m).equals(access(old))) changes.add(prefix + (old == null ? "" : access(old) + " → ") + access(m));
            if (!balanceKeys(m).equals(balanceKeys(old))) {
                changes.add(prefix + "余额键：" + balanceKeys(old) + " → " + balanceKeys(m));
            }
            for (var f : m.fields()) {
                var before = old == null ? null : old.fields().stream().filter(x -> x.id().equals(f.id())).findFirst().orElse(null);
                String item = prefix + f.label() + "：";
                if (before == null && old != null) changes.add(item + "新增字段");
                if (before != null && !f.equals(before)) {
                    if (!before.label().equals(f.label())) changes.add(item + "原名称为“" + before.label() + "”");
                    if (before.type() != f.type()) changes.add(item + "类型由" + SchemaChange.label(before.type())
                            + "改为" + SchemaChange.label(f.type()));
                    if (before.required() != f.required()) changes.add(item + (f.required() ? "改为必填" : "改为选填"));
                    if (!Objects.equals(before.formula(), f.formula()) || !Objects.equals(before.dateSpan(), f.dateSpan())) {
                        changes.add(item + "计算规则有变化");
                    }
                    if (!before.columns().equals(f.columns())) changes.add(item + "明细列有变化");
                    if (!Objects.equals(before.target(), f.target())) changes.add(item + "关联模块有变化");
                    if (!Objects.equals(before.decision(), f.decision())) changes.add(item + "判断表规则有变化");
                    if (!before.options().equals(f.options())) changes.add(item + "选项或维度状态有变化");
                    if (!Objects.equals(before.filter(), f.filter())) changes.add(item + (f.filter() == null
                            ? "取消可选条件" : "可选条件：" + readable(next, m, f.filter())));
                    if (!Objects.equals(before.initial(), f.initial())) changes.add(item + "默认值有变化");
                }
                String from = before == null ? "" : before.visibleRole();
                if (!from.equals(f.visibleRole())) changes.add(item + "可见岗位 " + (from.isEmpty() ? "继承" : role(from))
                        + " → " + (f.visibleRole().isEmpty() ? "继承" : role(f.visibleRole())));
                if (before == null && f.snapshot() != null) changes.add(item + "首次“" + f.snapshot().action() + "”时锁定");
            }
            if (old != null) {
                for (var f : old.fields()) {
                    if (m.fields().stream().noneMatch(x -> x.id().equals(f.id()))) changes.add(prefix + "删除字段：" + f.label());
                }
                if (!old.states().equals(m.states())) {
                    changes.add(prefix + "状态：" + String.join("、", old.states()) + " → " + String.join("、", m.states()));
                }
                for (var a : old.actions()) {
                    if (m.actions().stream().noneMatch(x -> x.name().equals(a.name()))) changes.add(prefix + "移除动作：" + a.name());
                }
            }
            for (var a : m.actions()) {
                var before = old == null ? null : old.actions().stream().filter(x -> x.name().equals(a.name())).findFirst().orElse(null);
                if (a.equals(before)) continue;
                changes.add(prefix + a.name() + "：" + (before == null ? "新增 " : describe(previous, old, before) + " 改为 ")
                        + describe(next, m, a));
            }
            if (!Objects.equals(old == null ? List.of() : old.checks(), m.checks())) {
                changes.add(prefix + "校验规则：" + (m.checks().isEmpty() ? "无" : String.join("；", m.checks().stream()
                        .map(c -> readable(next, m, c.expr()) + "（" + c.message() + "）").toList())));
            }
            if (!Objects.equals(old == null ? null : old.reminder(), m.reminder())) changes.add(prefix + "待办口径变化，存量待办将按新规则显示");
            if (!Objects.equals(old == null ? null : old.claim(), m.claim())) changes.add(prefix + "领取或回收规则变化，请核对岗位与期限");
            if (!Objects.equals(old == null ? null : old.ledger(), m.ledger())) changes.add(prefix + "分账或盘点权限变化");
            if (old == null && m.ledger() != null && m.ledger().refund() != null) {
                var rule = m.ledger().refund();
                changes.add(prefix + "满 " + rule.threshold() + " 减 " + rule.discount()
                        + (rule.method() == RefundPolicy.Method.PRORATE ? "，按实付分摊" : "，按剩余商品重算") + "，仅登记应退");
            }
            if (old == null && m.allocation() != null) changes.add(prefix + (m.allocation().fulfillment()
                    ? "新增数量交付，确认扣减库存、冲销回补" : "新增跨单分配"));
            if (old == null && m.allocation() != null && m.allocation().creditLimit() != null) {
                changes.add(prefix + "按匹配关联共享额度，锁定快照时占用，核销释放，冲销恢复占用");
            }
            if (!m.layouts().equals(old == null ? List.of() : old.layouts())) {
                changes.add(prefix + "列表布局变化，现有 " + m.layouts().size() + " 份，不改变字段授权");
            }
        }
        if (previous != null) {
            for (var m : previous.modules()) {
                if (next.modules().stream().noneMatch(x -> x.id().equals(m.id()))) changes.add(m.name() + " · 删除模块");
            }
        }
        return changes;
    }

    private static String decision(Definition definition, Definition.Decision item) {
        return (item.module() == null ? "应用" : definition.module(item.module()).name()) + " · "
                + item.question() + " → " + item.answer()
                + (item.evidence() == null ? "" : "（依据：「" + item.evidence() + "」）");
    }
}
