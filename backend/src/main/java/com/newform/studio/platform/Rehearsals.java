package com.newform.studio.platform;

import com.newform.studio.platform.Platform.User;
import org.jooq.DSLContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.name;
import static org.springframework.http.HttpStatus.NOT_FOUND;

final class Rehearsals {
    record Session(UUID id, User actor, List<User> members, Platform.App app, int messages) {}
    record Member(String login, String department, String role) {}

    private final Platform platform;

    Rehearsals(Platform platform) {
        this.platform = platform;
    }

    private static String schema(UUID id) {
        return "sim_" + id.toString().replace("-", "");
    }

    private Platform select(DSLContext tx, UUID id) {
        // Never include the live schema as a fallback. SET LOCAL lasts only until this transaction ends.
        tx.query("set local search_path to {0}", name(schema(id))).execute();
        require(schema(id).equals(tx.fetchSingle("select current_schema()").get(0, String.class)), "彩排空间不可用");
        return new Platform(tx, platform.mapper);
    }

    Session start(User owner, Definition definition) {
        owner.requireAdmin();
        definition.validate();
        definition.requireResolved();
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            var id = UUID.randomUUID();
            tx.fetchSingle("select id from nf_user where id=? for update", owner.id());
            require(tx.fetchSingle("select count(*) from nf_rehearsal where owner_id=? and expires_at>current_timestamp",
                    owner.id()).get(0, int.class) < 5, "最多同时打开 5 个彩排，请先结束旧彩排或等待到期");
            var scripts = tx.fetch("""
                    select script from flyway_schema_history where success and type='SQL' order by installed_rank
                    """).getValues(0, String.class);
            tx.execute("insert into nf_rehearsal(id,owner_id) values(?,?)", id, owner.id());
            tx.createSchema(name(schema(id))).execute();
            var isolated = select(tx, id);
            tx.connection(connection -> {
                try (var statement = connection.createStatement()) {
                    for (var script : scripts) {
                        require(script.matches("V[0-9]+__[a-z0-9_]+\\.sql"), "不支持的彩排初始化脚本");
                        var migration = new ClassPathResource("db/migration/" + script);
                        statement.execute(migration.getContentAsString(StandardCharsets.UTF_8));
                    }
                }
            });
            var actor = insert(tx, new Member("彩排管理员", "模拟部门", "管理员"), true);
            isolated.save(actor, new Platform.Save(null, 0, definition), true);
            return snapshot(isolated, id, actor);
        });
    }

    private static User insert(DSLContext tx, Member member, boolean admin) {
        Definition.checkLabel(member.login);
        Definition.checkLabel(member.department);
        Definition.checkLabel(member.role);
        require(!member.role.equals("*"), "模拟岗位不能为通配符");
        UUID id = UUID.randomUUID();
        require(tx.execute("""
                insert into nf_user(id,login,password_hash,department,role_name,administrator)
                values(?,?,'!',?,?,?) on conflict (login) do nothing
                """, id, member.login, member.department, member.role, admin) == 1, "模拟成员名称已存在");
        return new User(id, member.login, member.department, member.role, admin);
    }

    private static Session snapshot(Platform isolated, UUID id, User actor) {
        var members = isolated.db.fetch("""
                select id,login,department,role_name,administrator from nf_user order by administrator desc,login
                """).into(User.class);
        var apps = isolated.apps(actor, false);
        int messages = isolated.db.fetchSingle("select count(*) from nf_outbox").get(0, int.class);
        return new Session(id, actor, members, apps.isEmpty() ? null : apps.getFirst(), messages);
    }

    <T> T run(User owner, UUID id, Function<Platform, T> task) {
        owner.requireAdmin();
        return platform.db.transactionResult(c -> {
            var tx = c.dsl();
            if (tx.fetchOne("""
                    select id from nf_rehearsal where id=? and owner_id=? and expires_at>current_timestamp for share
                    """, id, owner.id()) == null) throw new ResponseStatusException(NOT_FOUND, "彩排不存在或已到期");
            return task.apply(select(tx, id));
        });
    }

    Session add(User owner, UUID id, Member member) {
        return run(owner, id, isolated -> snapshot(isolated, id, insert(isolated.db, member, false)));
    }

    Session as(User owner, UUID id, UUID actor) {
        return run(owner, id, isolated -> snapshot(isolated, id, isolated.user(actor)));
    }

    void close(User owner, UUID id) {
        owner.requireAdmin();
        platform.db.transaction(c -> {
            var tx = c.dsl();
            if (tx.execute("delete from nf_rehearsal where id=? and owner_id=?", id, owner.id()) == 1) {
                tx.dropSchemaIfExists(name(schema(id))).cascade().execute();
            }
        });
    }

    void expire() {
        platform.db.transaction(c -> {
            var tx = c.dsl();
            for (var r : tx.fetch("""
                    delete from nf_rehearsal where id in (select id from nf_rehearsal where expires_at<=current_timestamp
                    order by expires_at limit 10 for update skip locked) returning id
                    """)) {
                tx.dropSchemaIfExists(name(schema(r.get(0, UUID.class)))).cascade().execute();
            }
        });
    }
}
