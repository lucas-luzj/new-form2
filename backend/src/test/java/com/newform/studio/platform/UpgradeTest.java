package com.newform.studio.platform;

import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.sql.DriverManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "NEWFORM_TEST_URL", matches = "jdbc:postgresql:.*")
class UpgradeTest {
    @Test
    void publishedDetailsAndOutstandingReservationSurviveUpgrade() throws Exception {
        String url = System.getenv("NEWFORM_TEST_URL");
        String login = System.getenv("NEWFORM_DB_USER");
        String password = System.getenv("NEWFORM_DB_PASSWORD");
        String schema = "upgrade_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, login, password); var sql = connection.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                String scoped = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
                var source = new PGSimpleDataSource();
                source.setURL(scoped);
                source.setUser(login);
                source.setPassword(password);
                Flyway.configure().dataSource(source).target("15").load().migrate();
                var db = DSL.using(source, SQLDialect.POSTGRES);
                var old = new Platform(db, new JsonMapper());
                var admin = Rehearsals.insert(db, new Rehearsals.Member("管理", "总部", "管理员"), true);
                var reviewer = Rehearsals.insert(db, new Rehearsals.Member("审核", "总部", "主管"), false);
                var amount = new Field("amount", "金额", Kind.NUMBER, true, List.of(), null);
                var budget = new Module("budget", "预算", List.of(amount), List.of("有效"), List.of(), "*", "*", Scope.ALL);
                var item = new Field("items", "明细", Kind.DETAIL, true, List.of(), null, "", List.of(amount), "amount");
                var file = new Field("file", "凭证", Kind.FILE, false, List.of(), null, "", List.of(), null, null,
                        new FilePolicy(List.of(Format.TXT), 1, false));
                var flow = new Approval("通过", List.of(new Step("主管", false, null)), true);
                var bill = new Module("bill", "费用", List.of(item, file,
                        new Field("ref", "预算", Kind.REFERENCE, true, List.of(), "budget")),
                        List.of("草稿", "待审", "通过"), List.of(new Action("提交", "草稿", "待审", "*", null, null, flow)),
                        "*", "*", Scope.ALL, new Ledger("ref", "amount", "items", "元", List.of("可用", "冻结", "已用"),
                        new Reservation(null, null)));
                UUID app = old.save(admin, new Platform.Save(null, 0, new Definition(1, "升级测试", List.of(budget, bill))), true).id();
                UUID resource = UUID.randomUUID(), record = UUID.randomUUID(), process = UUID.randomUUID(), attachment = UUID.randomUUID();
                var lines = DSL.table(DSL.name(db.fetchSingle("select tablename from pg_tables where schemaname=current_schema() and tablename like 'lines_%'")
                        .get(0, String.class)));
                db.alterTable(lines).dropColumn("line_id").execute();
                db.query("insert into {0}(id,owner_id,department,revision,state,f_amount) values({1},{2},'总部',1,'有效',100)",
                        Records.tableFor(app, budget), DSL.val(resource), DSL.val(admin.id())).execute();
                db.query("insert into {0}(id,owner_id,department,revision,state,f_items,f_ref) values({1},{2},'总部',2,'待审',30,{3})",
                        Records.tableFor(app, bill), DSL.val(record), DSL.val(admin.id()), DSL.val(resource)).execute();
                db.query("insert into {0}(parent_id,position,f_amount) values({1},1,10),({1},2,20)", lines, DSL.val(record)).execute();
                db.execute("""
                        insert into nf_history(actor,request_id,app_id,release,module_id,record_id,revision,operation,payload,result)
                        values(?,gen_random_uuid(),?,1,'bill',?,2,'提交','{}','{}')
                        """, admin.id(), app, record);
                db.execute("""
                        insert into nf_attachment(id,app_id,module_id,record_id,field_id,revision,ordinal,filename,format,size_bytes,digest,content)
                        values(?,?,'bill',?,'file',2,1,'test.txt','TXT',3,'fixture',?)
                        """, attachment, app, record, new byte[]{65,66,67});
                db.execute("""
                        insert into nf_posting(app_id,module_id,record_id,revision,resource_id,source,destination,amount,previous_state)
                        values(?,'bill',?,2,?,'可用','冻结',30,'草稿')
                        """, app, record, resource);
                db.execute("""
                        insert into nf_approval(id,app_id,module_id,record_id,release,initiator,returned_state,approved_state)
                        values(?,?,'bill',?,1,?,'草稿','通过')
                        """, process, app, record, admin.id());
                db.execute("insert into nf_task(process_id,step,assignee,role_name,unanimous) values(?,1,?,'主管',false)",
                        process, reviewer.id());
                db.execute("insert into nf_membership(user_id,department,role_name) values(?,'分部','成员')", reviewer.id());

                Flyway.configure().dataSource(source).target("19").load().migrate();
                db.execute("alter table nf_posting rename constraint nf_posting_line_check to simulate_failure");
                assertThatThrownBy(() -> new Platform(scoped, login, password, new JsonMapper()))
                        .isInstanceOf(org.flywaydb.core.api.FlywayException.class).hasStackTraceContaining("nf_posting_line_check");
                assertThat(db.fetchSingle("select active from nf_app where id=?", app).get(0, int.class)).isOne();
                assertThat(db.fetchSingle("select max(installed_rank) from flyway_schema_history").get(0, int.class)).isEqualTo(19);
                assertThat(db.selectFrom(lines).fetch().fields()).extracting(org.jooq.Field::getName).doesNotContain("line_id");
                assertThat(db.fetchCount(lines)).isEqualTo(2);
                db.execute("alter table nf_posting rename constraint simulate_failure to nf_posting_line_check");
                try (var upgraded = new Platform(scoped, login, password, new JsonMapper())) {
                    var runtime = new Records(upgraded);
                    var row = runtime.list(reviewer, app, "bill", 1).getFirst();
                    assertThat(row.details().get("items")).extracting(line -> line.get(DetailLines.ID))
                            .hasSize(2).doesNotContainNull().doesNotHaveDuplicates();
                    assertThat(runtime.list(reviewer, app, "bill", 1).getFirst().details()).isEqualTo(row.details());
                    assertThat(upgraded.identities(reviewer.id())).contains(new Platform.Identity("分部", "成员"));
                    assertThat(row.pending().assigned()).isTrue();
                    assertThat(runtime.output(reviewer, app, "bill", 1,
                            new Records.Filter(null, null, true, null, null, null, null, null),
                            new Records.OutputRequest(Records.Output.PRINT, reviewer,
                                    List.of(new Records.BatchItem(record, row.revision()))))).isOne();
                    assertThat(row.position().balances()).containsEntry("冻结", "30");
                    assertThat(runtime.download(reviewer, app, "bill", 1, record, "file", attachment).content())
                            .containsExactly(65,66,67);
                    if (System.getenv("NEWFORM_RESTORE_BIN") != null) {
                        verifyRestore(upgraded, schema, url, login, password, app, admin, reviewer, row, attachment);
                    }
                    var approved = runtime.execute(reviewer, app, "bill", new Records.Command(UUID.randomUUID(), 1,
                            Records.Operation.APPROVE, record, 2, Map.of(), null));
                    assertThat(approved.position().balances()).isEqualTo(Map.of("可用","70","冻结","0","已用","30"));
                    assertThat(approved.pending()).isNull();
                    assertThat(approved.details()).isEqualTo(row.details());
                    var hundred = runtime.execute(admin, app, "bill", new Records.Command(UUID.randomUUID(), 1,
                            Records.Operation.CREATE, null, 0, Map.of("ref", resource.toString()), null,
                            Map.of("items", java.util.Collections.nCopies(100, Map.of("amount","0.5")))));
                    var held = runtime.execute(admin, app, "bill", new Records.Command(UUID.randomUUID(), 1,
                            Records.Operation.ACTION, hundred.id(), 1, Map.of(), "提交"));
                    var paid = runtime.execute(reviewer, app, "bill", new Records.Command(UUID.randomUUID(), 1,
                            Records.Operation.APPROVE, held.id(), 2, Map.of(), null, Map.of(), "49.75", null));
                    assertThat(paid.position().balances()).isEqualTo(Map.of("可用","20.25","冻结","0","已用","49.75"));
                    assertThat(db.fetchSingle("select count(*) from nf_posting where record_id=? and revision=3", held.id())
                            .get(0, int.class)).isEqualTo(101);
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    private static void verifyRestore(Platform original, String schema, String url, String login, String password,
                                      UUID app, Platform.User admin, Platform.User reviewer, Records.Row expected, UUID attachment) throws Exception {
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:55438/postgres");
        assertThat(login).isEqualTo("newform");
        String database = "restore_" + UUID.randomUUID().toString().replace("-", "");
        var packages = new AppPackages(original, new Scenarios(original, new Rehearsals(original)));
        var bundle = packages.export(admin, app, 1);
        var draft = packages.install(admin, bundle);
        original.membership(admin, new Platform.Membership(reviewer.id(), new Platform.Identity("总部", "复核"), false));
        var temporary = List.of("nf_rehearsal", "nf_proposal", "nf_visit_proposal", "nf_release_review");
        original.db.execute("insert into nf_rehearsal(id,owner_id) values(gen_random_uuid(),?)", reviewer.id());
        original.db.execute("""
                insert into nf_proposal(id,actor,identity_context,app_id,release,module_id,record_id,revision,action_name)
                values(gen_random_uuid(),?,'{}',?,1,'bill',?,2,'提交')
                """, reviewer.id(), app, expected.id());
        original.db.execute("""
                insert into nf_visit_proposal(id,actor,identity_context,app_id,release,draft)
                values(gen_random_uuid(),?,'{}',?,1,'{}')
                """, reviewer.id(), app);
        original.db.execute("""
                insert into nf_release_review(id,reviewer,candidate,report) values(gen_random_uuid(),?,'{}','{}')
                """, reviewer.id());
        Path dump = Files.createTempFile("newform-fixture-", ".dump");
        try {
            var options = new ArrayList<>(List.of("-d", "postgres", "-n", schema, "-Fc", "-f", dump.toString()));
            for (var name : temporary) options.add("--exclude-table-data=" + schema + "." + name);
            pg("pg_dump", options.toArray(String[]::new));
            long start = System.nanoTime();
            pg("createdb", "-T", "template0", database);
            try (var copy = restore(database, schema, dump, login, password)) {
                var reader = new Records(copy);
                assertThat(copy.identities(reviewer.id())).containsExactlyInAnyOrderElementsOf(original.identities(reviewer.id()));
                assertThat(reader.list(reviewer, app, "bill", 1)).containsExactly(expected);
                assertThat(reader.download(reviewer, app, "bill", 1, expected.id(), "file", attachment).content())
                        .containsExactly(65,66,67);
                for (String name : original.db.fetch("select tablename from pg_tables where schemaname=current_schema()")
                        .getValues(0, String.class)) {
                    var table = DSL.table(DSL.name(name)).as("t");
                    if (temporary.contains(name)) {
                        assertThat(original.db.fetchCount(table)).as(name).isOne();
                        assertThat(copy.db.fetchCount(table)).as(name).isZero();
                        continue;
                    }
                    var json = DSL.field("to_jsonb(t)::text", String.class);
                    assertThat(copy.db.select(json).from(table).fetch(json)).as(name)
                            .containsExactlyInAnyOrderElementsOf(original.db.select(json).from(table).fetch(json));
                }
                var restoredPackages = new AppPackages(copy, new Scenarios(copy, new Rehearsals(copy)));
                assertThat(restoredPackages.export(admin, draft.id(), 1).definition()).isEqualTo(bundle.definition());
                assertThatThrownBy(() -> restoredPackages.install(admin, bundle)).hasMessageContaining("已安装");
                var all = new AccessAudit.Query(null, null, null, null, null, null);
                var originalAudit = AccessAudit.list(original.db, admin, all);
                assertThat(originalAudit).extracting(AccessAudit.Event::event).containsExactly("GRANT", "INSTALL", "PRINT");
                copy.membership(admin, new Platform.Membership(reviewer.id(), new Platform.Identity("总部", "复核"), true));
                assertThat(AccessAudit.list(copy.db, admin, all)).extracting(AccessAudit.Event::event)
                        .containsExactly("REVOKE", "GRANT", "INSTALL", "PRINT");
                assertThat(AccessAudit.list(original.db, admin, all)).isEqualTo(originalAudit);
                assertThatThrownBy(() -> copy.db.execute("truncate nf_access_audit")).hasMessageContaining("只允许追加");
                var approved = reader.execute(reviewer, app, "bill", new Records.Command(UUID.randomUUID(), 1,
                        Records.Operation.APPROVE, expected.id(), expected.revision(), Map.of(), null));
                assertThat(approved.pending()).isNull();
                assertThat(approved.position().balances()).isEqualTo(Map.of("可用","70","冻结","0","已用","30"));
                assertThat(new Records(original).list(reviewer, app, "bill", 1)).containsExactly(expected);
                System.out.printf("RESTORE synthetic snapshot: %d bytes, %d ms including verification%n",
                        Files.size(dump), (System.nanoTime()-start)/1_000_000);
            } finally {
                pg("dropdb", database);
            }
        } finally {
            Files.deleteIfExists(dump);
        }
    }

    private static Platform restore(String database, String schema, Path dump, String login, String password) throws Exception {
        pg("pg_restore", "-d", database, "--single-transaction", "--no-owner", "--no-privileges", dump.toString());
        return new Platform("jdbc:postgresql://127.0.0.1:55438/" + database + "?currentSchema=" + schema,
                login, password, new JsonMapper());
    }

    private static void pg(String tool, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getenv("NEWFORM_RESTORE_BIN"), tool + ".exe").toString(),
                "-h", "127.0.0.1", "-p", "55438", "-U", "newform", "-w"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).inheritIO();
        process.environment().put("PGPASSWORD", System.getenv("NEWFORM_DB_PASSWORD"));
        assertThat(process.start().waitFor()).as(tool).isZero();
    }
}
