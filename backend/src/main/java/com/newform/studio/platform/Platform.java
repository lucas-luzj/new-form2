package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.springframework.http.HttpStatus.*;

class Platform {
    record User(UUID id, String login, String department, String role, boolean admin) {
        boolean allows(String granted) {
            return admin || "*".equals(granted) || role.equals(granted);
        }

        void requireAdmin() {
            if (!admin) throw new ResponseStatusException(FORBIDDEN, "仅管理员可操作");
        }
    }

    record Account(String login, String password, String department, String role) {}
    record Identity(String department, String role) {}
    record Membership(UUID user, Identity identity, boolean remove) {}
    record Delegation(String principal, String delegate, String role, String expires) {}
    record DelegationChange(String principal, String delegate, String role, Integer days, boolean remove) {}
    record App(UUID id, int revision, int active, Definition definition, List<String> blockedCreates) {}
    record Save(UUID id, int revision, Definition definition, Conversion.Consent conversion) {
        Save(UUID id, int revision, Definition definition) {
            this(id, revision, definition, null);
        }
    }
    record Version(int version, String publisher, String publishedAt, int waiting, Definition definition,
                   String reason, ReleaseReview.Report review) {}
    record Trial(UUID app, int active, Definition definition, String module, String state, String role,
                 Map<String, String> values) {}
    record Comparison(List<String> draft, List<String> published) {}
    record Removal(UUID id, String name, int revision, List<SchemaChange.Impact> impacts) {}

    final DSLContext db;
    final JsonMapper mapper;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(12);

    Platform(DSLContext scoped, JsonMapper mapper) {
        this.db = scoped;
        this.mapper = mapper;
    }

    Platform(DataSource dataSource, JsonMapper mapper) {
        this.db = DSL.using(dataSource, SQLDialect.POSTGRES);
        this.mapper = mapper;
    }

    boolean empty() {
        return !db.fetchExists(DSL.table("nf_user"));
    }

    User account(Account account, boolean first) {
        return account(account, first, null);
    }

    User account(Account account, boolean first, User admin) {
        if (admin != null) admin.requireAdmin();
        Definition.checkLabel(account.login);
        Definition.checkLabel(account.department);
        Definition.checkLabel(account.role);
        require(!account.role.equals("*"), "岗位不能为通配符");
        require(account.password != null && !account.password.isBlank() && account.password.length() >= 8
                && account.password.getBytes(StandardCharsets.UTF_8).length <= 72, "密码至少 8 个字符，最多 72 字节");
        var hash = passwords.encode(account.password);
        return db.transactionResult(c -> {
            var tx = c.dsl();
            if (first) {
                tx.execute("lock table nf_user in exclusive mode");
                if (tx.fetchExists(DSL.table("nf_user"))) throw new ResponseStatusException(CONFLICT, "管理员已创建");
            }
            var id = UUID.randomUUID();
            int created = tx.execute("""
                    insert into nf_user(id, login, password_hash, department, role_name, administrator)
                    values(?, ?, ?, ?, ?, ?) on conflict (login) do nothing
                    """, id, account.login, hash, account.department, account.role, first);
            require(created == 1, "账号已存在");
            if (admin != null) AccessAudit.change(tx, admin, AccessAudit.Change.MEMBER,
                    account.login + " · " + account.department + " · " + account.role);
            return new User(id, account.login, account.department, account.role, first);
        });
    }

    User login(String login, String password) {
        var row = db.fetchOne("select id, password_hash from nf_user where login = ?", login);
        if (row == null || password == null || password.getBytes(StandardCharsets.UTF_8).length > 72
                || !passwords.matches(password, row.get("password_hash", String.class))) {
            throw new ResponseStatusException(UNAUTHORIZED, "账号或密码错误");
        }
        return user(row.get("id", UUID.class));
    }

    User user(UUID id) {
        var row = db.fetchOne("select id, login, department, role_name, administrator from nf_user where id = ?", id);
        if (row == null) throw new ResponseStatusException(UNAUTHORIZED, "请重新登录");
        return row.into(User.class);
    }

    User as(UUID id, Identity identity) {
        var primary = user(id);
        if (identity == null) return primary;
        if (!identities(id).contains(identity)) throw new ResponseStatusException(FORBIDDEN, "该身份未授权或已撤销，请重新登录");
        return new User(id, primary.login, identity.department, identity.role, primary.admin);
    }

    List<Identity> identities(UUID id) {
        return db.fetch("select department,role_name from nf_identity where id=? order by department,role_name", id).into(Identity.class);
    }

    static void confirmIdentity(DSLContext tx, User user) {
        // Membership changes lock this same user before updating the identity list.
        if (tx.fetchOne("select id from nf_user where id=? and login=? and administrator=? for share",
                user.id, user.login, user.admin) == null || tx.fetchOne(
                "select 1 from nf_identity where id=? and department=? and role_name=?",
                user.id, user.department, user.role) == null) {
            throw new ResponseStatusException(FORBIDDEN, "该身份未授权或已撤销，请重新登录");
        }
    }

    List<Identity> membership(User admin, Membership change) {
        admin.requireAdmin();
        require(change.user != null && change.identity != null, "请选择成员和身份");
        var target = user(change.user);
        var identity = change.identity;
        Definition.checkLabel(identity.department);
        Definition.checkLabel(identity.role);
        require(!identity.role.equals("*") && !target.admin && !identity.equals(new Identity(target.department, target.role)),
                "不能修改主身份、管理员或使用通配符");
        db.transaction(c -> {
            var tx = c.dsl();
            tx.fetchSingle("select id from nf_user where id=? for update", target.id);
            // Old installations could retain delegations after the last identity was revoked.
            boolean restoringRole = !change.remove && tx.fetchOne(
                    "select 1 from nf_identity where id=? and role_name=? limit 1", target.id, identity.role) == null;
            int count = change.remove
                    ? tx.execute("delete from nf_membership where user_id=? and department=? and role_name=?",
                        target.id, identity.department, identity.role)
                    : tx.execute("insert into nf_membership values(?,?,?) on conflict do nothing",
                        target.id, identity.department, identity.role);
            require(count == 1, change.remove ? "身份不存在" : "身份已存在");
            AccessAudit.change(tx, admin, change.remove ? AccessAudit.Change.REVOKE : AccessAudit.Change.GRANT,
                    target.login + " · " + identity.department + " · " + identity.role);
            if (change.remove || restoringRole) {
                var revoked = tx.fetch("""
                        delete from nf_delegation d using nf_user p,nf_user r
                        where p.id=d.principal and r.id=d.delegate and ? in (p.id,r.id) and d.role_name=?
                          and (? or not exists(select 1 from nf_identity where id=? and role_name=d.role_name))
                        returning p.login,r.login,d.expires_at::text
                        """, target.id, identity.role, restoringRole, target.id);
                for (var row : revoked) AccessAudit.change(tx, admin, AccessAudit.Change.UNDELEGATE,
                        row.get(0) + " → " + row.get(1) + " · " + identity.role + " · 原截止 " + row.get(2)
                                + (restoringRole ? " · 清理失效委托" : " · 岗位撤销"));
            }
        });
        return identities(target.id);
    }

    List<User> users(User user) {
        user.requireAdmin();
        return db.fetch("select id, login, department, role_name, administrator from nf_user order by login").into(User.class);
    }

    List<Delegation> delegations(User admin, String principal) {
        admin.requireAdmin();
        return db.fetch("""
                select p.login,d.login,t.role_name,t.expires_at::text
                from nf_delegation t
                join nf_user p on p.id=t.principal
                join nf_user d on d.id=t.delegate
                where p.login=?
                order by d.login,t.role_name
                """, principal).into(Delegation.class);
    }

    List<Delegation> delegation(User admin, DelegationChange change) {
        admin.requireAdmin();
        Definition.checkLabel(change.principal);
        Definition.checkLabel(change.delegate);
        Definition.checkLabel(change.role);
        var principal = db.fetchOne("select id from nf_user where login=?", change.principal);
        var delegate = db.fetchOne("select id from nf_user where login=?", change.delegate);
        require(principal != null && delegate != null, "请选择有效的委托人和接收人");
        var from = principal.get(0, UUID.class);
        var to = delegate.get(0, UUID.class);
        require(!from.equals(to), "不能委托给本人");
        db.transaction(c -> {
            var tx = c.dsl();
            tx.fetch("select id from nf_user where id in (?,?) order by id for update", from, to);
            var previous = tx.fetchOne("select expires_at::text from nf_delegation where principal=? and delegate=? and role_name=?",
                    from, to, change.role);
            String detail = change.principal + " → " + change.delegate + " · " + change.role
                    + (previous == null ? "" : " · 原截止 " + previous.get(0));
            if (change.remove) {
                require(tx.execute("delete from nf_delegation where principal=? and delegate=? and role_name=?",
                        from, to, change.role) == 1, "委托不存在");
                AccessAudit.change(tx, admin, AccessAudit.Change.UNDELEGATE, detail);
            } else {
                var eligible = tx.fetch("select id from nf_identity where id in (?,?) and role_name=?", from, to, change.role)
                        .getValues(0, UUID.class);
                require(eligible.contains(from), "委托人未拥有该审批岗位");
                require(eligible.contains(to), "接收人未拥有该审批岗位");
                require(change.days != null && change.days > 0 && change.days <= 365, "委托有效期须为 1 至 365 天");
                var saved = tx.fetchSingle("""
                        insert into nf_delegation(principal,delegate,role_name,expires_at)
                        values(?,?,?,current_timestamp + ? * interval '1 day')
                        on conflict(principal,delegate,role_name) do update
                        set expires_at=excluded.expires_at,created_at=current_timestamp returning expires_at::text
                        """, from, to, change.role, change.days);
                AccessAudit.change(tx, admin, AccessAudit.Change.DELEGATE, detail + " · 截止 " + saved.get(0));
            }
        });
        return delegations(admin, change.principal);
    }

    List<App> apps(User user, boolean design) {
        if (design) user.requireAdmin();
        var rows = design ? db.fetch("select id, revision, active, draft from nf_app where deleted_at is null order by draft->>'name'")
                : db.fetch("""
                select a.id, a.active, a.active, r.definition from nf_app a
                join nf_release r on a.id=r.app_id and a.active=r.version order by r.definition->>'name'
                """);
        return rows.stream().map(row -> {
            var original = mapper.readValue(row.get(3).toString(), Definition.class);
            var def = original;
            List<String> blocked = List.of();
            if (!design) {
                def = original.project(user);
                blocked = def.modules().stream().filter(m -> original.module(m.id()).fields().stream()
                        .anyMatch(f -> f.required() && !m.fields().contains(f))).map(Module::id).toList();
            }
            return new App(row.get(0, UUID.class), row.get(1, Integer.class), row.get(2, Integer.class), def, blocked);
        }).filter(app -> !app.definition.modules().isEmpty()).toList();
    }

    List<Version> versions(User user, UUID app) {
        user.requireAdmin();
        return db.fetch("""
                select r.version,u.login,r.published_at::text,
                    (select count(*) from nf_approval p where p.app_id=r.app_id and p.release=r.version and p.outcome is null),
                    r.definition,r.reason,r.review
                from nf_release r join nf_user u on r.publisher=u.id where r.app_id=? order by r.version desc
                """, app).map(r -> new Version(r.get(0, int.class), r.get(1, String.class), r.get(2, String.class),
                r.get(3, int.class), mapper.readValue(r.get(4).toString(), Definition.class), r.get(5, String.class),
                r.get(6) == null ? null : mapper.readValue(r.get(6).toString(), ReleaseReview.Report.class)));
    }

    Removal removal(User user, UUID id) {
        user.requireAdmin();
        var row = db.fetchOne("select revision, active, draft from nf_app where id=? and deleted_at is null", id);
        require(row != null, "应用不存在或已删除");
        var draft = mapper.readValue(row.get(2).toString(), Definition.class);
        int active = row.get(1, int.class);
        List<SchemaChange.Impact> impacts = active == 0 ? List.of()
                : SchemaChange.removal(db, id, release(db, id, active));
        return new Removal(id, draft.name(), row.get(0, int.class), impacts);
    }

    void delete(User user, UUID id, Removal request) {
        user.requireAdmin();
        db.transaction(c -> {
            var tx = c.dsl();
            var row = tx.fetchOne("select revision, active, draft from nf_app where id=? and deleted_at is null for update", id);
            if (row == null || row.get(0, int.class) != request.revision) {
                throw new ResponseStatusException(CONFLICT, "应用已变化，请刷新后重新确认删除");
            }
            var draft = mapper.readValue(row.get(2).toString(), Definition.class);
            require(draft.name().equals(request.name), "请输入应用名称以确认删除");
            int active = row.get(1, int.class);
            if (active > 0) {
                var release = release(tx, id, active);
                release.modules().forEach(module -> SchemaChange.purgeModule(tx, id, module));
            }
            for (var table : List.of("nf_scenario", "nf_conversion", "nf_visit_proposal")) {
                tx.execute("delete from " + table + " where app_id=?", id);
            }
            tx.execute("delete from nf_release_review where candidate->>'id'=?", id.toString());
            // 修订号递增使打开中的设计器和审阅全部失效；清空应用包标识允许重新安装。
            tx.execute("update nf_app set deleted_at=current_timestamp, active=0, package_id=null, revision=revision+1 where id=?", id);
            AccessAudit.design(tx, user, AccessAudit.Design.DELETE, id, draft.name() + " · 删除应用及其全部数据");
        });
    }

    Comparison compare(User admin, Trial trial) {
        admin.requireAdmin();
        require(trial.definition != null && trial.values != null && trial.role != null && !trial.role.equals("*"),
                "请填写有效试算条件");
        trial.definition.validate();
        trial.definition.requireResolved();
        if (!trial.role.isEmpty()) Definition.checkLabel(trial.role);
        User actor = trial.role.isEmpty() ? admin : new User(admin.id, admin.login, admin.department, trial.role, false);
        var draft = simulate(trial.definition, trial, actor);
        if (trial.app == null || trial.active == 0) return new Comparison(draft, List.of("尚未发布"));
        var row = db.fetchOne("select active from nf_app where id=?", trial.app);
        require(row != null && row.get(0, int.class) == trial.active, "发布基线已变化，请重新打开应用");
        return new Comparison(draft, simulate(release(db, trial.app, trial.active), trial, actor));
    }

    private List<String> simulate(Definition definition, Trial trial, User actor) {
        try {
            var module = definition.module(trial.module).project(actor, definition);
            if (!module.readable(actor)) return List.of("该岗位不可见");
            if (trial.state == null || !module.states().contains(trial.state)) return List.of("此版本没有所选状态");
            var values = new LinkedHashMap<String, String>();
            var lines = new ArrayList<String>();
            for (var field : module.fields()) {
                if (field.target() != null || field.formula() != null || field.decision() != null || field.type() == Definition.Kind.FILE
                        || field.type() == Definition.Kind.DETAIL && field.total() == null) continue;
                var input = trial.values.get(field.id());
                if (field.type() == Definition.Kind.STATE && (input == null || input.isBlank())) input = field.options().getFirst();
                if (field.parse(input) != null) values.put(field.id(), input);
            }
            module.compute(values);
            var reminder = module.reminder();
            if (reminder != null && reminder.state().equals(trial.state) && values.containsKey(reminder.date())) {
                var origin = reminder.origin();
                var condition = origin == null ? "" : "（仅当关联「" + module.field(origin.reference()).label()
                        + "」可见且处于「" + origin.state() + "」）";
                lines.add("待办截止：" + reminder.due(java.time.LocalDate.parse(values.get(reminder.date()))) + condition);
            }
            for (var field : module.fields()) {
                if ((field.formula() != null || field.decision() != null) && values.containsKey(field.id()))
                    lines.add(field.label() + "：" + values.get(field.id()));
            }
            var self = new Expr.Values(Expr.Shape.of(module), null, trial.state, values, detail -> List.of());
            var context = new Expr.Context(definition, self, Map.of("doc", self), actor,
                    new Evaluation(db, trial.app, definition, actor).now(), (key, id) -> null);
            var candidates = module.available(trial.state, values);
            var available = new ArrayList<Definition.Action>();
            for (var action : candidates) {
                if (action.when() != null && Expr.parse(action.when()).needsRecords(module.fields())) {
                    lines.add(action.name() + "：无法试算（办理条件依赖关联记录或明细，请在实际记录上核验）");
                } else if (action.permits(context)) {
                    available.add(action);
                }
            }
            if (available.isEmpty() && lines.stream().noneMatch(line -> line.contains("无法试算"))) lines.add("没有可用动作");
            for (var action : available) {
                String effect = action.to();
                for (var change : action.transitions()) {
                    effect += "，" + module.field(change.field()).label() + "：" + change.from() + " → " + change.to();
                }
                if (action.approval() != null) {
                    if (action.approval().steps().stream().anyMatch(s -> s.when() != null
                            && Expr.parse(s.when()).needsRecords(module.fields()))) {
                        lines.add(action.name() + "：无法试算审批路线（节点条件依赖关联记录或明细）");
                        continue;
                    }
                    var route = action.approval().steps().stream()
                            .filter(s -> s.when() == null || Expr.parse(s.when()).test(context))
                            .map(s -> s.role() + (s.all() ? "会签" : "或签")).toList();
                    effect = route.isEmpty() ? "未命中审批节点，不能提交"
                            : String.join(" → ", route) + " → " + action.approval().approved();
                } else if (action.move() != null) {
                    var move = action.move();
                    effect = move.from() + " → " + move.to() + (move.partial() ? "，清零后" : "，全额后") + action.to();
                } else if (module.allocation() != null) {
                    effect = "双方匹配及剩余量需在办理时核验，通过后转为" + action.to();
                }
                lines.add(action.name() + "：" + effect);
            }
            return lines;
        } catch (IllegalArgumentException e) {
            return List.of("无法试算：" + e.getMessage());
        }
    }

    Conversion.Preview review(User user, Save input) {
        user.requireAdmin();
        require(input.id != null && input.definition != null, "请选择已发布应用");
        input.definition.validate();
        input.definition.requireResolved();
        return db.transactionResult(c -> {
            var tx = c.dsl();
            var row = tx.fetchOne("select active from nf_app where id=? and revision=? and active>0 for update", input.id, input.revision);
            require(row != null, "未发布或草稿已变化，请重新打开应用");
            int active = row.get(0, int.class);
            return Conversion.review(tx, user, input, active, release(tx, input.id, active), mapper);
        });
    }

    App save(User user, Save input, boolean publish) {
        return save(user, input, publish, null, null);
    }

    App save(User user, Save input, boolean publish, String reason, ReleaseReview.Report report) {
        user.requireAdmin();
        require(input.definition != null, "缺少应用定义");
        require(input.conversion == null || publish && input.id != null, "迁移只能在发布已有应用时执行");
        input.definition.validate();
        if (publish) input.definition.requireResolved();
        return db.transactionResult(c -> {
            var tx = c.dsl();
            var id = input.id == null ? UUID.randomUUID() : input.id;
            String json = mapper.writeValueAsString(input.definition);
            if (input.id == null) {
                require(input.revision == 0, "新建应用不能指定旧版本");
                tx.execute("insert into nf_app(id, draft, revision) values (?, ?::jsonb, 0)", id, json);
            }
            var current = tx.fetchOne("select revision, active from nf_app where id=? and deleted_at is null for update", id);
            if (current == null || current.get(0, int.class) != input.revision) {
                throw new ResponseStatusException(CONFLICT, "草稿已变更，请刷新后重新打开");
            }
            int active = current.get(1, int.class);
            if (publish) {
                Definition previous = active == 0 ? null : release(tx, id, active);
                SchemaChange change = null;
                if (input.conversion != null) {
                    require(previous != null, "没有可迁移的版本");
                    change = SchemaChange.plan(tx, id, previous, input.definition,
                            Conversion.target(previous, input.definition));
                    Conversion.apply(tx, user, input, active, previous, mapper);
                } else if (previous != null) {
                    change = SchemaChange.plan(tx, id, previous, input.definition, null);
                }
                if (change != null) change.prepare();
                for (Module module : input.definition.modules()) {
                    Records.migrate(tx, id, module, change == null ? null : change.retained(module.id()));
                }
                if (change != null) change.finish();
                for (Module module : input.definition.modules()) {
                    if (module.allocation() != null && previous != null && previous.modules().stream()
                            .noneMatch(m -> m.id().equals(module.id()) && module.allocation().equals(m.allocation()))) {
                        AllocationBook.checkExisting(tx, id, input.definition, module);
                    }
                }
                active++;
                tx.execute("""
                        insert into nf_release(app_id, version, definition, publisher, reason, review)
                        values (?, ?, ?::jsonb, ?, ?, ?::jsonb)
                        """, id, active, json, user.id, reason, report == null ? null : mapper.writeValueAsString(report));
            }
            tx.execute("update nf_app set draft=?::jsonb, revision=revision+1, active=? where id=?", json, active, id);
            if (!publish) AccessAudit.design(tx, user, AccessAudit.Design.DRAFT, id,
                    input.definition.name() + " · 修订 " + (input.revision + 1) + " · " + input.definition.modules().size() + " 个模块");
            return new App(id, input.revision + 1, active, input.definition, List.of());
        });
    }

    Definition release(DSLContext tx, UUID app, int version) {
        var row = tx.fetchOne("select definition from nf_release where app_id=? and version=?", app, version);
        if (row == null) throw new ResponseStatusException(NOT_FOUND, "应用尚未发布");
        return mapper.readValue(row.get(0).toString(), Definition.class);
    }
}
