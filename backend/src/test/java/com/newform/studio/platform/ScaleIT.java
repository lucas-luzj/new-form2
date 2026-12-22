package com.newform.studio.platform;

import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.json.JsonMapper;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "NEWFORM_SCALE", matches = "isolated")
class ScaleIT {
    @Test
    void concurrentListDetailAndAction() throws Exception {
        var url = System.getenv("NEWFORM_TEST_URL");
        assertThat(url).isEqualTo("jdbc:postgresql://127.0.0.1:55438/postgres");
        var user = System.getenv("NEWFORM_DB_USER");
        var password = System.getenv("NEWFORM_DB_PASSWORD");
        var schema = "scale_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, user, password); var sql = db.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                var store = new Platform(url + "?currentSchema=" + schema, user, password, new JsonMapper());
                var runtime = new Records(store);
                var admin = Rehearsals.insert(store.db, new Rehearsals.Member("管理", "总部", "管理员"), true);
                var name = new Field("name", "名称", Kind.TEXT, true, List.of(), null);
                var client = new Module("client", "客户", List.of(name), List.of("有效"), List.of(), "*", "*", Scope.DEPARTMENT);
                var contact = new Module("contact", "联系", List.of(name,
                        new Field("ref", "客户", Kind.REFERENCE, true, List.of(), client.id())), List.of("未完成", "完成"),
                        List.of(new Action("完成联系","未完成","完成","销售",null)), "*","销售",Scope.DEPARTMENT);
                UUID app = store.save(admin, new Platform.Save(null,0,new Definition(1,"规模验证",List.of(client,contact))),true).id();
                var clients = Records.tableFor(app, client);
                var contacts = Records.tableFor(app, contact);
                store.db.query("""
                        insert into {0}(id,owner_id,department,revision,state,f_name)
                        select gen_random_uuid(),{1},'总部',1,'有效','客户'||i from generate_series(1,30000) i
                        """, clients, org.jooq.impl.DSL.val(admin.id())).execute();
                store.db.query("""
                        insert into {0}(id,owner_id,department,revision,state,f_name,f_ref)
                        select gen_random_uuid(),owner_id,department,1,'未完成',f_name||'联系',id from {1}
                        """, contacts, clients).execute();
                store.db.query("analyze {0}", clients).execute();
                store.db.query("analyze {0}", contacts).execute();
                var ids = store.db.select(org.jooq.impl.DSL.field("id", UUID.class)).from(contacts).orderBy(1).limit(420)
                        .fetch(0,UUID.class);
                var start = new CountDownLatch(1);
                var ready = new CountDownLatch(20);
                var tasks = new ArrayList<Callable<long[][]>>();
                for (int i=0; i<20; i++) {
                    var actor = Rehearsals.insert(store.db, new Rehearsals.Member("员工" + i, "总部", "销售"), false);
                    int offset = i * 21;
                    tasks.add(() -> {
                        var times = new long[20][3];
                        ready.countDown();
                        start.await();
                        for (int n=0; n<=20; n++) {
                            var id = ids.get(offset + n);
                            var command = new Records.Command(UUID.randomUUID(),1,Records.Operation.ACTION,id,1,Map.of(),"完成联系");
                            long a = System.nanoTime();
                            var page = runtime.page(actor, app, "contact", 1, null, null, n + 1, 50, null, false);
                            long b = System.nanoTime();
                            var detail = runtime.selected(actor, app, "contact", 1, List.of(id));
                            long c = System.nanoTime();
                            var moved = runtime.execute(actor, app, "contact", command);
                            long d = System.nanoTime();
                            assertThat(page.total()).isEqualTo(30000);
                            assertThat(detail.getFirst().values()).containsKey("ref");
                            assertThat(moved.state()).isEqualTo("完成");
                            if (n > 0) times[n-1] = new long[]{b-a,c-b,d-c};
                        }
                        return times;
                    });
                }
                var results = new ArrayList<long[]>();
                try (var pool = Executors.newFixedThreadPool(20)) {
                    var runs = tasks.stream().map(pool::submit).toList();
                    boolean allReady = ready.await(30,TimeUnit.SECONDS);
                    start.countDown();
                    assertThat(allReady).isTrue();
                    for (var run : runs) results.addAll(List.of(run.get(180,TimeUnit.SECONDS)));
                }
                assertThat(results).hasSize(400);
                System.out.printf("SCALE %s, %d CPUs, 20 users, 400 samples per operation, 0 errors%n",
                        System.getProperty("os.name"), Runtime.getRuntime().availableProcessors());
                for (int i=0; i<3; i++) {
                    int index = i;
                    long p95 = results.stream().mapToLong(row -> row[index]).sorted().toArray()[379];
                    System.out.printf("SCALE %s P95 %.2f ms%n", List.of("page","detail","action").get(i),p95/1e6);
                    assertThat(p95).isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(i==2 ? 300 : 1000));
                }
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }
}
