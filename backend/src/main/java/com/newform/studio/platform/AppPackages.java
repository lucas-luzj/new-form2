package com.newform.studio.platform;

import org.jooq.DSLContext;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;

final class AppPackages {
    record Example(String title, Scenarios.Scenario scenario) {}
    record Bundle(int format, UUID packageId, Definition definition, List<Example> cases) {}

    private final Platform platform;
    private final Scenarios scenarios;

    AppPackages(Platform platform, Scenarios scenarios) {
        this.platform = platform;
        this.scenarios = scenarios;
    }

    Bundle export(Platform.User admin, UUID app, int revision) {
        admin.requireAdmin();
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var row = tx.fetchOne("select draft from nf_app where id=? and revision=? and deleted_at is null for share", app, revision);
            require(row != null, "草稿已变化，请重新打开应用");
            var cases = tx.fetch("select title,scenario from nf_scenario where app_id=? order by recorded_at,id limit 21", app)
                    .map(r -> new Example(r.get(0, String.class),
                            platform.mapper.readValue(r.get(1).toString(), Scenarios.Scenario.class)));
            var bundle = new Bundle(1, UUID.randomUUID(), platform.mapper.readValue(row.get(0).toString(), Definition.class), cases);
            checkFormat(bundle);
            return bundle;
        });
    }

    private void checkFormat(Bundle bundle) {
        require(bundle != null && bundle.format == 1 && bundle.packageId != null && bundle.definition != null,
                "请选择版本 1 的应用包，单独的定义请使用“导入定义”");
        bundle.definition.validate();
        bundle.definition.requireResolved();
        Definition.unique(bundle.cases, Example::title, 0, 20, "应用包案例");
        require(platform.mapper.writeValueAsBytes(bundle).length <= 5_000_000, "应用包不能超过 5 MB");
        for (var item : bundle.cases) {
            var scenario = item.scenario;
            String message = "案例格式不完整：" + item.title;
            require(scenario != null && scenario.start() != null && scenario.notices() != null && scenario.steps() != null
                    && !scenario.steps().isEmpty() && scenario.steps().size() <= 200, message);
            var actors = new HashSet<String>();
            var records = new HashSet<UUID>();
            actors.add(Rehearsals.ADMIN_LOGIN);
            boolean hasCommand = false;
            for (var step : scenario.steps()) {
                require(step != null, message);
                if (step.member() != null) {
                    require(step.command() == null && step.expected() == null && step.error() == null
                            && step.hours() == 0 && step.member().login() != null
                            && step.member().login().equals(step.login()) && actors.add(step.login()), message);
                } else if (step.hours() > 0) {
                    require(step.command() == null && step.expected() == null && step.error() == null
                            && step.hours() <= 8784 && step.recycled() >= 0, message);
                } else {
                    var command = step.command();
                    var expected = step.expected();
                    require(actors.contains(step.login()) && command != null && command.operation() != null
                            && command.values() != null && validDetails(command.details()) && step.module() != null
                            && step.operation() != null && step.hours() == 0 && command.release() == 1, message);
                    if (expected == null) {
                        require(step.error() != null && !step.error().isBlank(), message);
                    } else {
                        require(step.error() == null && expected.id() != null && expected.state() != null
                                && expected.actions() != null && expected.values() != null && validDetails(expected.details())
                                && expected.revision() == command.revision() + 1, message);
                        if (command.operation() == Records.Operation.CREATE) {
                            require(command.id() == null && records.add(expected.id()), message);
                        } else {
                            require(expected.id().equals(command.id()) && records.contains(command.id()), message);
                        }
                    }
                    hasCommand = true;
                }
            }
            require(hasCommand, message);
        }
    }

    private static boolean validDetails(Map<String, List<Map<String, String>>> details) {
        return details != null && details.values().stream().allMatch(lines -> lines != null
                && lines.stream().allMatch(line -> line != null));
    }

    static void checkDependencies(DSLContext db, Platform.User admin, Definition definition) {
        var missing = new TreeSet<String>();
        for (var module : definition.modules()) {
            missing.add(module.readRole());
            missing.add(module.writeRole());
            module.fields().forEach(field -> missing.add(field.visibleRole()));
            module.layouts().forEach(layout -> missing.add(layout.role()));
            if (module.claim() != null) missing.add(module.claim().role());
            if (module.ledger() != null && module.ledger().stocktakeRole() != null) missing.add(module.ledger().stocktakeRole());
            for (var action : module.actions()) {
                missing.add(action.role());
                if (action.approval() != null) action.approval().steps().forEach(step -> missing.add(step.role()));
            }
        }
        missing.removeAll(List.of("", "*"));
        missing.removeAll(db.fetch("select distinct role_name from nf_identity").getValues(0, String.class));
        require(missing.isEmpty(), "请在成员管理中补齐岗位：" + String.join("、", missing));
        String reviewer = definition.releaseReviewer();
        require(reviewer.isEmpty() || db.fetchOne("select id from nf_user where login=? and id<>?", reviewer, admin.id()) != null,
                "请指定其他已存在的发布复核人：" + reviewer);
    }

    Platform.App install(Platform.User admin, Bundle bundle) {
        admin.requireAdmin();
        checkFormat(bundle);
        checkDependencies(platform.db, admin, bundle.definition);
        for (var item : bundle.cases) {
            var differences = scenarios.differences(admin, bundle.definition, item.scenario);
            if (!differences.isEmpty()) throw new IllegalArgumentException("案例「" + item.title + "」：" + differences.getFirst());
        }
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            tx.execute("lock table nf_membership in share mode");
            checkDependencies(tx, admin, bundle.definition);
            var id = UUID.randomUUID();
            require(tx.execute("""
                    insert into nf_app(id,draft,revision,package_id) values(?,?::jsonb,1,?)
                    on conflict(package_id) do nothing
                    """, id, platform.mapper.writeValueAsString(bundle.definition), bundle.packageId) == 1,
                    "此应用包已安装，请从应用中心打开原草稿");
            for (var item : bundle.cases) {
                tx.execute("insert into nf_scenario(id,app_id,owner_id,title,scenario) values(?,?,?,?,?::jsonb)",
                        UUID.randomUUID(), id, admin.id(), item.title, platform.mapper.writeValueAsString(item.scenario));
            }
            AccessAudit.design(tx, admin, AccessAudit.Design.INSTALL, id,
                    bundle.definition.name() + " · 应用包 " + bundle.packageId + " · 回放 " + bundle.cases.size() + " 例");
            return new Platform.App(id, 1, 0, bundle.definition, List.of());
        });
    }
}
