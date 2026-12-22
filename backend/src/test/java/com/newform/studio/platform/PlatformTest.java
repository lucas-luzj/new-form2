package com.newform.studio.platform;

import com.newform.studio.ModelDrafts;
import com.newform.studio.platform.Definition.*;
import com.newform.studio.platform.Definition.Module;
import com.newform.studio.platform.Platform.Account;
import com.newform.studio.platform.Platform.Save;
import com.newform.studio.platform.Records.Command;
import com.newform.studio.platform.Records.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlatformTest {
    private Definition repair(String label, Kind type) {
        var equipment = new Module("equipment", "设备", List.of(
                new Field("title", label, type, true, List.of(), null)),
                List.of("在用"), List.of(), "*", "维修员", Scope.DEPARTMENT);
        var job = new Module("job", "工单", List.of(
                new Field("fault", "故障", Kind.TEXT, true, List.of(), null),
                new Field("device", "设备", Kind.REFERENCE, true, List.of(), "equipment"),
                new Field("cost", "费用", Kind.NUMBER, true, List.of(), null)),
                List.of("待处理", "维修中"), List.of(new Action("接单", "待处理", "维修中", "维修员",
                new Rule("cost", Operator.GT, "0"))), "*", "维修员", Scope.OWN);
        return new Definition(1, "设备维修", List.of(equipment, job));
    }

    private Command create(Map<String, String> input) {
        return new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, input, null);
    }

    @Test
    void patternSuggestionsAreGroundedAndCannotSpecifyAccessOrAnswers() {
        var mapper = new JsonMapper();
        var source = "仪器库按台出借，归还时清点。";
        var response = mapper.readValue("""
                {"kind":"CUSTODY","name":"仪器领用","resource":"仪器库","unit":"台",
                 "evidence":"仪器库按台出借","questions":["允许分批归还吗？"]}
                """, ObjectNode.class);
        var suggestion = PatternSuggestion.read(mapper, response, source);
        assertThat(suggestion.questions()).containsExactly("允许分批归还吗？");
        for (var field : List.of("role", "readRole", "answer", "actions", "supply", "evidence", "resource", "unit")) {
            var invalid = response.deepCopy().put(field, "未提供");
            assertThatThrownBy(() -> PatternSuggestion.read(mapper, invalid, source))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        var answered = mapper.readTree("""
                {"kind":"POOL","name":"仪器","evidence":"仪器库","questions":[{"question":"岗位？","answer":"任何人"}]}
                """);
        assertThatThrownBy(() -> PatternSuggestion.read(mapper, answered, source)).hasMessageContaining("待确认项");
    }

    @Test
    void ambiguousDeadlinesNeedExplicitConfirmationEvenWhenModelOmitsQuestions() {
        String source = "延期超过 3 天要主管批。";
        var mapper = new JsonMapper();
        var proposal = PatternSuggestion.read(mapper, mapper.readTree("""
                {"kind":"APPROVAL","name":"延期审批","evidence":"延期超过 3 天","questions":[]}
                """), source);
        assertThat(proposal.questions()).containsExactly("按自然日还是工作日？是否包含申请当天？");
        var question = PatternSuggestion.deadlineQuestion(source);
        var definition = new Definition(1, "审批", repair("设备", Kind.TEXT).modules(), source, List.of(question));
        definition.validate();
        assertThatThrownBy(definition::requireResolved).hasMessageContaining("E050");
        assertThat(PatternSuggestion.deadlineQuestion("请假超过3个工作日须审核。").question()).isEqualTo("是否包含申请当天？");
        assertThat(PatternSuggestion.deadlineQuestion("延期超过3个自然日须审批，不含申请当天。")).isNull();
        assertThat(PatternSuggestion.deadlineQuestion("延期3个自然日，不包括申请当天，是否需要主管批？")).isNull();
        assertThat(PatternSuggestion.deadlineQuestion("延期3个工作日，计入起始日。")).isNull();
        assertThat(PatternSuggestion.deadlineQuestion("请假3天，从次日起算。").question()).isEqualTo("按自然日还是工作日？");
        assertThat(PatternSuggestion.deadlineQuestion("延期3天，不含申请当天，是否按工作日计算？").question())
                .isEqualTo("按自然日还是工作日？");
        for (String pending : List.of("含不含当天", "包括申请当天吗", "是否不含申请当日", "含当天还是不含当天", "表格包含日期")) {
            assertThat(PatternSuggestion.deadlineQuestion("延期3个工作日，" + pending + "？").question())
                    .isEqualTo("是否包含申请当天？");
        }
        assertThat(PatternSuggestion.deadlineQuestion("请假到3月5日。")).isNull();
        assertThat(PatternSuggestion.deadlineQuestion("延期3天，按自然日还是工作日，是否含当天？").question())
                .isEqualTo(question.question());
    }

    @Test
    void hourDurationRetainsSecondsBeforeRounding() {
        var span = new DateSpan("start", "end", DayUnit.HOUR, false, null);
        assertThat(span.evaluate(Map.of("start", "2027-03-05T09:00", "end", "2027-03-05T10:00:30")))
                .isEqualByComparingTo("1.008333");
    }

    @Test
    void evidenceRequiresMatchingSourceAndExistingModuleAndStaysOutOfRuntime() {
        var draft = repair("维修对象", Kind.TEXT);
        var linked = new Decision("何时接单？", "费用为正", "job", "费用大于零才接单");
        var source = "维修工单，费用大于零才接单。";
        var definition = new Definition(1, draft.name(), draft.modules(), source, List.of(linked));
        definition.validate();
        var member = new Platform.User(UUID.randomUUID(), "维修", "一部", "维修员", false);
        assertThat(definition.project(member).decisions()).isEmpty();
        assertThat(definition.project(member).source()).isEmpty();
        assertThatThrownBy(() -> new Definition(1, draft.name(), draft.modules(), "其他说明", List.of(linked)).validate())
                .hasMessageContaining("需求依据");
        assertThatThrownBy(() -> new Definition(1, draft.name(), List.of(draft.module("equipment")), source,
                List.of(linked)).validate()).hasMessageContaining("模块");
    }

    @Test
    void patternsCannotBeBypassedByOrdinaryActions() {
        var source = approval("5000").modules().getFirst();
        var pattern = new BusinessPattern(BusinessPattern.Kind.APPROVAL, 1, false, false);
        java.util.function.Function<List<Action>, Definition> bind = actions -> new Definition(1, "审批",
                List.of(new Module(source.id(), source.name(), source.fields(), source.states(), actions,
                        "*", "*", Scope.ALL, null, null, null, null, List.of(), pattern)));
        bind.apply(source.actions()).validate();
        var direct = new Action("绕过", "草稿", "已批准", "*", null);
        assertThatThrownBy(() -> bind.apply(List.of(source.actions().getFirst(), direct)).validate())
                .hasMessageContaining("审批模式");
        var conditional = new Action("提交", "草稿", "审批中", "*", null, null,
                new Approval("已批准", List.of(new Step("主管", false, new Rule("cost", Operator.GT, "0")))));
        assertThatThrownBy(() -> bind.apply(List.of(conditional)).validate()).hasMessageContaining("无条件审批节点");
        assertThatThrownBy(() -> new BusinessPattern(BusinessPattern.Kind.POOL, 2, false, false).validate(source))
                .hasMessageContaining("版本");
    }

    @Test
    void patternsRequireTheirUnderlyingRuntimeCapabilities() {
        var base = approval("5000").modules().getFirst();
        for (var kind : List.of(BusinessPattern.Kind.RESERVATION, BusinessPattern.Kind.ALLOCATION, BusinessPattern.Kind.POOL)) {
            var unbound = new Module(base.id(), base.name(), base.fields(), base.states(), base.actions(),
                    "*", "*", Scope.ALL, null, null, null, null, List.of(), new BusinessPattern(kind, 1, false, false));
            assertThatThrownBy(() -> new Definition(1, "无绑定", List.of(unbound)).validate())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("模式");
        }
        var everyone = new Module("tasks", "任务池", base.fields(), List.of("可领取"), List.of(),
                "*", "*", Scope.DEPARTMENT, null, null, new Claim("*", 5), null, List.of(),
                new BusinessPattern(BusinessPattern.Kind.POOL, 1, false, false));
        assertThatThrownBy(() -> new Definition(1, "共享任务", List.of(everyone)).validate())
                .hasMessageContaining("明确的领取岗位");
    }

    @Test
    void layoutsRespectFieldAccessAndNeverHideRequiredFields() {
        var fields = List.of(new Field("title", "标题", Kind.TEXT, true, List.of(), null),
                new Field("memo", "备注", Kind.TEXT, false, List.of(), null),
                new Field("cost", "费用", Kind.NUMBER, false, List.of(), null, "会计", List.of(), null));
        var order = List.of("cost", "memo", "title");
        var role = new Layout(View.DESKTOP, "主管", order, List.of("cost", "memo"));
        var general = new Layout(View.DESKTOP, "*", order, List.of());
        var mobile = new Layout(View.CARD, "会计", order, List.of("memo"));
        java.util.function.Function<List<Layout>, Definition> app = layouts -> new Definition(1, "测试",
                List.of(new Module("job", "工单", fields, List.of("登记"), List.of(), "*", "*", Scope.ALL,
                        null, null, null, null, layouts)));
        var definition = app.apply(List.of(role, general, mobile));
        definition.validate();
        var supervisor = new Platform.User(UUID.randomUUID(), "小王", "一部", "主管", false);
        var seen = definition.project(supervisor).module("job");
        assertThat(seen.fields()).extracting(Field::id).containsExactly("title", "memo");
        assertThat(seen.layouts()).containsExactly(new Layout(View.DESKTOP, "主管", List.of("memo", "title"), List.of("memo")));
        var accountant = new Platform.User(UUID.randomUUID(), "小林", "一部", "会计", false);
        assertThat(definition.project(accountant).module("job").layouts()).containsExactly(general, mobile);
        assertThatThrownBy(() -> app.apply(List.of(role, role)).validate()).hasMessageContaining("重复配置");
        assertThatThrownBy(() -> app.apply(List.of(new Layout(View.CARD, "*", order, List.of("title")))).validate())
                .hasMessageContaining("必填");
        assertThatThrownBy(() -> app.apply(List.of(new Layout(View.CARD, "*", List.of("unknown"), List.of()))).validate())
                .hasMessageContaining("字段不存在");
    }

    @Test
    void rejectsBrokenBindingsAndUnreachableStates() {
        var job = repair("设备名", Kind.TEXT).module("job");
        assertThatThrownBy(() -> new Definition(1, "维修", List.of(job)).validate())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("模块");
        var unreachable = new Module("one", "资料", job.fields().subList(0, 1),
                job.states(), List.of(), "", "", Scope.OWN);
        assertThatThrownBy(() -> new Definition(1, "维修", List.of(unreachable)).validate())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("到达");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
    void fourthAppRunsWithRealTablesVersioningAndPermissions() throws Exception {
        String url = TestDatabase.url();
        String user = TestDatabase.user();
        String password = TestDatabase.password();
        String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, user, password); var sql = db.createStatement()) {
            sql.execute("create schema " + schema);
            String scoped = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
            var store = TestDatabase.open(scoped);
            try {
                var runtime = new Records(store);
                String pass = UUID.randomUUID().toString();
                var admin = store.account(new Account("管理员", pass, "总部", "平台"), true);
                verifyDraftQuestions(scoped, admin);
                var worker = store.account(new Account("员工", pass, "一部", "维修员"), false);
                var other = store.account(new Account("乙", pass, "二部", "普通"), false);
                assertThat(store.login("员工", pass)).isEqualTo(worker);
                assertThat(store.users(admin)).hasSize(3);
                var draft = new Save(null, 0, repair("名称", Kind.TEXT));
                assertThatThrownBy(() -> store.save(worker, draft, true)).isInstanceOf(ResponseStatusException.class);
                var reviews = new ReleaseReview(store, new Scenarios(store, new Rehearsals(store)));
                assertThatThrownBy(() -> reviews.prepare(worker, draft)).isInstanceOf(ResponseStatusException.class);
                var candidate = reviews.prepare(admin, draft);
                assertThat(store.apps(admin, true)).isEmpty();
                var publish = new ReleaseReview.Approval(candidate.id(), "首次开放设备维修", false);
                assertThatThrownBy(() -> reviews.approve(worker, publish)).isInstanceOf(ResponseStatusException.class);
                assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(candidate.id(), " ", false)))
                        .hasMessageContaining("发布原因");
                var id = reviews.approve(admin, publish).id();
                assertThatThrownBy(() -> reviews.approve(admin, publish)).hasMessageContaining("已使用");
                var archived = store.versions(admin, id).getFirst();
                assertThat(archived.review()).isEqualTo(candidate);
                assertThat(archived.reason()).isEqualTo(publish.reason());
                var expired = reviews.prepare(admin, draft);
                store.db.execute("update nf_release_review set expires_at=current_timestamp where id=?", expired.id());
                assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(expired.id(), "过期", false)))
                        .hasMessageContaining("已过期");
                assertThat(store.apps(worker, false)).hasSize(1);
                var insert = create(Map.of("title", "一号机"));
                var item = runtime.execute(worker, id, "equipment", insert);
                verifyAccessAudit(store, runtime, admin, worker, other, id, item);
                assertThat(runtime.selected(worker, id, "equipment", 1, List.of(item.id()))).containsExactly(item);
                assertThat(runtime.selected(other, id, "equipment", 1, List.of(item.id()))).isEmpty();
                assertThat(runtime.summary(other, id, "equipment", 1, null, null, null)).isEmpty();
                assertThat(runtime.execute(worker, id, "equipment", insert)).isEqualTo(item);
                assertThat(runtime.list(other, id, "equipment", 1)).isEmpty();
                assertThatThrownBy(() -> runtime.execute(other, id, "equipment", insert)).isInstanceOf(ResponseStatusException.class);
                assertThatThrownBy(() -> runtime.execute(worker, id, "job", create(Map.of("cost", "10"))))
                        .isInstanceOf(IllegalArgumentException.class);
                var inputs = Map.of("fault", "停机", "cost", "0", "device", item.id().toString());
                var job = runtime.execute(worker, id, "job", create(inputs));
                assertThat(job.actions()).isEmpty();
                var denied = new Command(UUID.randomUUID(), 1, Operation.ACTION, job.id(), 1, Map.of(), "接单");
                assertThatThrownBy(() -> runtime.execute(worker, id, "job", denied)).isInstanceOf(ResponseStatusException.class);
                var edit = new Command(UUID.randomUUID(), 1, Operation.UPDATE, job.id(), 1,
                        Map.of("fault", "停机", "cost", "15.50", "device", item.id().toString()), null);
                assertThat(runtime.execute(worker, id, "job", edit).actions()).containsExactly("接单");
                var move = new Command(UUID.randomUUID(), 1, Operation.ACTION, job.id(), 2, Map.of(), "接单");
                try (var pool = Executors.newFixedThreadPool(2)) {
                    var first = pool.submit(() -> runtime.execute(worker, id, "job", move));
                    var second = pool.submit(() -> runtime.execute(worker, id, "job", move));
                    assertThat(first.get().state()).isEqualTo("维修中");
                    assertThat(second.get()).isEqualTo(first.get());
                }
                assertThat(runtime.history(worker, id, "job", 1, job.id())).hasSize(3);
                assertThatThrownBy(() -> runtime.history(other, id, "job", 1, job.id())).isInstanceOf(ResponseStatusException.class);
                var stale = reviews.prepare(admin, new Save(id, 1, repair("旧草稿", Kind.TEXT)));
                store.save(admin, new Save(id, 1, repair("新名称", Kind.TEXT)), false);
                assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(stale.id(), "改名", false)))
                        .hasMessageContaining("草稿已变化");
                assertThat(store.apps(admin, false).getFirst().definition().module("equipment").field("title").label()).isEqualTo("名称");
                store.save(admin, new Save(id, 2, repair("新名称", Kind.TEXT)), true);
                assertThatThrownBy(() -> runtime.list(worker, id, "job", 1)).isInstanceOf(ResponseStatusException.class);
                var reopened = TestDatabase.open(scoped);
                assertThat(new Records(reopened).list(worker, id, "equipment", 2)).containsExactly(item);
                var secondApp = store.save(admin, draft, true).id();
                assertThat(runtime.list(worker, secondApp, "equipment", 1)).isEmpty();
                assertThatThrownBy(() -> runtime.execute(worker, secondApp, "job", create(inputs)))
                        .isInstanceOf(IllegalArgumentException.class);
                verifyDetailsAndVisibility(store, runtime, admin, worker);
                verifyAttachments(store, runtime, admin, worker, other);
                verifyPostings(store, runtime, admin, worker);
                verifyAllocations(store, runtime, admin, worker, other);
                verifyDeliveryAndSales(store, runtime, admin, worker);
                verifySharedCredit(store, runtime, admin, worker);
                verifyReturns(store, runtime, admin, worker);
                verifyApprovals(store, runtime, admin, worker, other);
                verifyReservations(store, runtime, admin, worker);
                verifyAssignments(store, runtime, admin, worker, other);
                verifyRecycle(store, runtime, admin, worker);
                verifyNotifications(store, admin, worker, other);
                verifyRehearsal(store, admin, worker, id);
                verifyRehearsalDetails(store, admin);
                verifyInventory(store, runtime, admin);
                verifyCalculationsAndBatch(store, runtime, admin, worker);
                verifyDecisions(store, runtime, admin, worker);
                verifyConversion(store, runtime, admin, worker);
                verifySchemaChanges(reviews, store, runtime, admin, worker);
                verifyDimensionsAndDeadlines(store, runtime, admin, worker, other);
                verifyLinkedReminders(store, runtime, admin, worker);
                verifyVisitNotes(store, admin);
                verifyReports(store, runtime, admin, worker, other);
                verifyFrozenReports(store, runtime, admin, worker, other);
                verifyReleaseSignoffs(reviews, store, admin, worker, other);
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }

    private void verifyReleaseSignoffs(ReleaseReview reviews, Platform store, Platform.User admin,
                                       Platform.User worker, Platform.User other) {
        var base = repair("签批", Kind.TEXT);
        java.util.function.Function<String, Definition> policy = login ->
                new Definition(1, base.name(), base.modules(), "", List.of(), List.of(), login);
        assertThatThrownBy(() -> reviews.prepare(admin, new Save(null, 0, policy.apply(admin.login()))))
                .hasMessageContaining("其他已存在的成员");
        var report = reviews.prepare(admin, new Save(null, 0, policy.apply(worker.login())));
        var request = new ReleaseReview.Request("开放设备管理");
        var approve = new ReleaseReview.Approval(report.id(), request.reason(), false);
        assertThat(reviews.assignments(worker)).isEmpty();
        assertThatThrownBy(() -> reviews.approve(admin, approve)).hasMessageContaining("复核同意");
        reviews.request(admin, report.id(), request);
        assertThat(reviews.assignments(worker)).extracting(ReleaseReview.Assignment::report).containsExactly(report);
        assertThat(reviews.assignments(other)).isEmpty();
        var agree = new ReleaseReview.Verdict(true, "已核对岗位");
        for (var invalid : List.of(admin, other)) {
            assertThatThrownBy(() -> reviews.decide(invalid, report.id(), agree)).hasMessageContaining("不属于");
        }
        reviews.decide(worker, report.id(), agree);
        var signature = reviews.status(admin, report.id());
        assertThat(signature.approved()).isTrue();
        assertThat(signature.note()).isEqualTo(agree.note());
        assertThatThrownBy(() -> reviews.decide(worker, report.id(), agree)).hasMessageContaining("已处理");
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(report.id(), "不同原因", false)))
                .hasMessageContaining("发布原因与复核时不一致");
        var app = reviews.approve(admin, approve);
        var trace = AccessAudit.list(store.db, admin, new AccessAudit.Query(null, null, null, null, null, report.id()));
        assertThat(trace).extracting(AccessAudit.Event::event).containsExactly("RELEASE", "SIGNOFF", "REQUEST", "REVIEW");
        assertThat(trace.getFirst().detail()).contains(app.id().toString(), "已激活 v1");
        assertThat(trace.get(1).login()).isEqualTo(worker.login());
        assertThat(trace).allSatisfy(event -> assertThat(event.detail()).doesNotContain(request.reason(), agree.note()));
        assertThat(store.versions(admin, app.id()).getFirst().review().signoff()).isEqualTo(signature);
        assertThat(app.definition().project(other).releaseReviewer()).isEmpty();
        var remove = reviews.prepare(admin, new Save(app.id(), app.revision(), base));
        assertThat(remove.signer()).isEqualTo(worker.login());
        reviews.request(admin, remove.id(), request);
        reviews.decide(worker, remove.id(), new ReleaseReview.Verdict(false, "不能取消"));
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(remove.id(), request.reason(), false)))
                .hasMessageContaining("复核同意");
        var change = reviews.prepare(admin, new Save(app.id(), app.revision(), policy.apply(other.login())));
        reviews.request(admin, change.id(), request);
        assertThat(reviews.assignments(worker)).hasSize(1);
        reviews.cancel(admin, change.id());
        assertThat(reviews.assignments(worker)).isEmpty();
        assertThat(AccessAudit.list(store.db, admin, new AccessAudit.Query(null, null, null, null, null, change.id())))
                .extracting(AccessAudit.Event::event).containsExactly("CANCEL", "REQUEST", "REVIEW");
        assertThat(AccessAudit.list(store.db, admin, new AccessAudit.Query(null, null, null, null, null, remove.id())))
                .extracting(AccessAudit.Event::event).containsExactly("SIGNOFF", "REQUEST", "REVIEW");
    }

    private void verifyDraftQuestions(String url, Platform.User admin) {
        var source = "延期超过 3 天要主管批。";
        var model = mock(ModelDrafts.class);
        var mapper = new JsonMapper();
        var draft = mapper.readValue("""
                {"reply":"已起草","name":"延期","modules":[{"id":"request","name":"申请",
                 "fields":[{"id":"reason","label":"原因","type":"TEXT","required":true,"options":[]}],
                 "states":["草稿"],"actions":[],"readRole":"主管","scope":"ALL"}],
                 "decisions":[{"question":"按什么日历？","answer":"工作日"}]}
                """, ObjectNode.class);
        when(model.converse(anyList(), anyBoolean(), any()))
                .thenReturn(new ModelDrafts.Completion(draft.toString(), false));
        var session = new MockHttpSession();
        session.setAttribute("user", admin.id());
        var controller = new WorkspaceController(TestDatabase.dataSource(url), mapper, model);
        var released = new WorkspaceController.Released(null, 0);
        var events = new java.util.ArrayList<Map<String, Object>>();
        var empty = new Definition(1, "新应用", List.of());
        controller.assist(admin, ask(empty, source), released, events::add);
        var result = (Definition) events.getLast().get("definition");
        assertThat(result.source()).isEqualTo(source);
        assertThat(result.decisions()).containsExactly(new Decision("按什么日历？", ""),
                new Decision("按自然日还是工作日？是否包含申请当天？", "", null, "延期超过 3 天"));
        assertThat(result.modules().getFirst().readRole()).isEmpty();
        assertThat(result.modules().getFirst().scope()).isEqualTo(Scope.OWN);
        assertThatThrownBy(result::requireResolved).hasMessageContaining("E050");

        when(model.converse(anyList(), anyBoolean(), any()))
                .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY, "模型请求失败"));
        controller.assist(admin, ask(empty, source), released, events::add);
        assertThat(events.getLast()).containsEntry("type", "error").containsEntry("message", "模型请求失败");
        var calls = controller.accessAudit(session, new AccessAudit.Query(null, admin.login(), null, null, null, null));
        assertThat(calls).hasSize(4).allSatisfy(event -> {
            assertThat(event.event()).isEqualTo("MODEL");
            assertThat(event.detail()).doesNotContain(source, "工作日");
        });
        assertThat(calls.getFirst().detail()).contains("失败", "502");
        assertThat(calls.get(2).detail()).contains("尚未人工确认");
        assertThat(calls.getFirst().trace()).isEqualTo(calls.get(1).trace()).isNotEqualTo(calls.get(2).trace());

        var warehouse = """
                {"reply":"好的","modules":[{"id":"item","name":"物品资料","version":"1.0",
                 "fields":[{"id":"name","label":"物品名称","type":"TEXT","required":true,"description":"物品名称"}],
                 "states":["正常"],"actions":[],"notes":"自动生成"}]}
                """;
        var invalid = """
                {"modules":[{"id":"item","name":"物品资料","fields":[],"states":["正常"],"actions":[]}]}
                """;
        reset(model);
        when(model.converse(anyList(), anyBoolean(), any())).thenReturn(new ModelDrafts.Completion(warehouse, false));
        controller.assist(admin, ask(empty, "仓库管理，先增加一个物品资料记录"), released, events::add);
        assertThat(((Definition) events.getLast().get("definition")).modules()).hasSize(1);
        when(model.converse(anyList(), anyBoolean(), any())).thenReturn(new ModelDrafts.Completion(invalid, false));
        controller.assist(admin, ask(empty, "仓库管理"), released, events::add);
        assertThat(events.getLast()).containsEntry("type", "failed");
        assertThat(events.getLast().get("issues").toString()).contains("物品资料字段标识数量必须在 1 至 60 之间");
        verify(model, times(1 + DesignChat.ATTEMPTS)).converse(anyList(), anyBoolean(), any());
    }

    private static DesignChat.Request ask(Definition definition, String text) {
        return new DesignChat.Request(null, definition, List.of(new DesignChat.Message("user", text)), false);
    }

    private void verifyVisitNotes(Platform store, Platform.User admin) {
        var customer = new Module("company", "客户", List.of(new Field("title","公司",Kind.TEXT,true,List.of(),null),
                new Field("private","备注",Kind.TEXT,false,List.of(),null,"主管",List.of(),null)),
                List.of("有效"), List.of(), "*", "*", Scope.DEPARTMENT);
        var visit = new Module("meeting", "拜访", List.of(
                new Field("source","客户",Kind.REFERENCE,true,List.of(),"company"),
                new Field("person","联系人",Kind.TEXT,true,List.of(),null),
                new Field("day","日期",Kind.DATE,true,List.of(),null),
                new Field("qty","估数",Kind.NUMBER,true,List.of(),null),
                new Field("unit","单位",Kind.TEXT,true,List.of(),null)), List.of("有效"), List.of(), "*", "销售", Scope.OWN);
        var promise = new Module("todo", "承诺", List.of(
                new Field("action","事项",Kind.TEXT,true,List.of(),null),
                new Field("ref","来源",Kind.REFERENCE,true,List.of(),"meeting"),
                new Field("due","截止",Kind.DATE,true,List.of(),null)), List.of("待办"), List.of(), "*", "销售", Scope.OWN,
                null, new Reminder("due","待办",null,new Origin("ref","有效")),null);
        var binding = new VisitBinding("meeting","source","title","person","day","qty","unit","todo","action");
        var definition = new Definition(1,"外勤",List.of(customer,visit,promise),"",List.of(),List.of(),"",binding);
        var rehearsals = new Rehearsals(store);
        var session = rehearsals.start(admin, definition, java.time.OffsetDateTime.parse("2027-03-01T10:00:00Z"));
        try {
            rehearsals.run(admin, session.id(), p -> {
                var actor = Rehearsals.insert(p.db,new Rehearsals.Member("销售员","一部","销售"),false);
                var other = Rehearsals.insert(p.db,new Rehearsals.Member("其他","二部","其他"),false);
                var r = new Records(p);
                var app = session.app().id();
                var first = r.execute(actor,app,"company",create(Map.of("title","恒达")));
                var chosen = r.execute(actor,app,"company",create(Map.of("title","恒达")));
                var hidden = r.execute(other,app,"company",create(Map.of("title","恒达")));
                String input = "昨天见了恒达的李经理，50 台只是估数，先别建商机。我答应周三给报价，周五寄样。";
                assertThatThrownBy(() -> r.proposeVisit(actor,app,"meeting",1,input.replace("恒达","恒 达"),true))
                        .hasMessageContaining("未找到完全匹配");
                assertThatThrownBy(() -> r.proposeVisit(actor,app,"meeting",1,input.replace("50","5 0"),true))
                        .hasMessageContaining("请按示例");
                assertThat(definition.project(other).visitBinding()).isNull();
                assertThatThrownBy(() -> r.proposeVisit(other,app,"meeting",1,input,true)).isInstanceOf(ResponseStatusException.class);
                assertThatThrownBy(() -> r.proposeVisit(actor,app,"meeting",1,input.replace("寄样","不寄样"),true))
                        .hasMessageContaining("明确承诺");
                var card = r.proposeVisit(actor,app,"meeting",1,input,true);
                assertThat(card.proposal().candidates()).extracting(VisitNotes.Candidate::id)
                        .containsExactlyInAnyOrder(first.id(),chosen.id());
                assertThat(card.proposal().draft().date()).isEqualTo("2027-02-28");
                assertThat(card.proposal().draft().promises()).containsExactly(
                        new VisitNotes.Promise("给报价",LocalDate.parse("2027-03-03")),
                        new VisitNotes.Promise("寄样",LocalDate.parse("2027-03-05")));
                var choice = new VisitNotes.Selection(chosen.id());
                assertThatThrownBy(() -> r.confirmVisit(actor,app,"meeting",card.id(),new VisitNotes.Selection(hidden.id())))
                        .hasMessageContaining("候选客户");
                assertThatThrownBy(() -> r.confirmVisit(other,app,"meeting",card.id(),choice)).hasMessageContaining("身份不匹配");
                assertThat(r.list(actor,app,"meeting",1)).isEmpty();
                var stale = r.proposeVisit(actor,app,"meeting",1,input,true);
                r.execute(actor,app,"company",new Command(UUID.randomUUID(),1,Operation.UPDATE,first.id(),1,Map.of("title","更名"),null));
                assertThatThrownBy(() -> r.confirmVisit(actor,app,"meeting",stale.id(),new VisitNotes.Selection(first.id())))
                        .hasMessageContaining("客户已变化");
                p.db.execute("update nf_visit_proposal set expires_at=current_timestamp where id=?",stale.id());
                assertThatThrownBy(() -> r.confirmVisit(actor,app,"meeting",stale.id(),choice)).hasMessageContaining("已过期");
                var children = Records.tableFor(app,promise);
                p.db.query("alter table {0} add constraint simulate_failure check (f_action <> '寄样')", children).execute();
                assertThatThrownBy(() -> r.confirmVisit(actor,app,"meeting",card.id(),choice)).hasStackTraceContaining("simulate_failure");
                assertThat(r.list(actor,app,"meeting",1)).isEmpty();
                assertThat(r.list(actor,app,"todo",1)).isEmpty();
                p.db.query("alter table {0} drop constraint simulate_failure", children).execute();
                var rows = r.confirmVisit(actor,app,"meeting",card.id(),choice);
                assertThat(rows).hasSize(3);
                assertThat(rows.getFirst().values()).containsAllEntriesOf(Map.of("source",chosen.id().toString(),
                        "person","李经理","day","2027-02-28","qty","50","unit","台"));
                assertThatThrownBy(() -> r.confirmVisit(actor,app,"meeting",card.id(),choice)).hasMessageContaining("已完成");
                assertThat(r.list(actor,app,"meeting",1)).hasSize(1);
                assertThat(r.list(actor,app,"todo",1)).hasSize(2)
                        .allMatch(row -> row.values().get("ref").equals(rows.getFirst().id().toString()));
                assertThat(r.inbox(actor)).extracting(Records.Todo::due).containsExactly(LocalDate.parse("2027-03-03"),LocalDate.parse("2027-03-05"));
                assertThat(r.inbox(other)).isEmpty();
                var imported = create(Map.of("source.title","恒达","person","张经理","day","2027-03-01","qty","1","unit","台"));
                var forbidden = create(Map.of("source.private","备注","person","张经理","day","2027-03-01","qty","1","unit","台"));
                assertThatThrownBy(() -> r.batch(actor,app,"meeting",List.of(imported, forbidden)))
                        .hasMessageContaining("第 2 行").hasMessageContaining("字段不存在");
                assertThat(r.list(actor,app,"meeting",1)).hasSize(1);
                var saved = r.batch(actor,app,"meeting",List.of(imported));
                assertThat(saved.getFirst().values()).containsEntry("source", chosen.id().toString());
                r.execute(actor,app,"company",create(Map.of("title","恒达")));
                assertThat(r.batch(actor,app,"meeting",List.of(imported))).isEqualTo(saved);
                assertThatThrownBy(() -> r.batch(actor,app,"meeting",List.of(create(imported.values()))))
                        .hasMessageContaining("匹配到多条");
                assertThat(r.list(actor,app,"meeting",1)).hasSize(2);
                return null;
            });
        } finally {
            rehearsals.close(admin,session.id());
        }
    }

    private void verifyLinkedReminders(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var visit = new Module("visit", "拜访", List.of(new Field("topic", "主题", Kind.TEXT, true, List.of(), null)),
                List.of("有效", "已作废"), List.of(new Action("作废", "有效", "已作废", "*", null),
                new Action("恢复", "已作废", "有效", "*", null)), "*", "*", Scope.DEPARTMENT);
        var fields = List.of(new Field("visit", "来源", Kind.REFERENCE, true, List.of(), "visit"),
                new Field("day", "约定日期", Kind.DATE, true, List.of(), null));
        var source = new Origin("visit", "有效");
        java.util.function.Function<Reminder, Definition> rules = reminder -> new Definition(1, "承诺跟踪", List.of(visit,
                new Module("promise", "承诺", fields, List.of("待办"), List.of(), "*", "*", Scope.OWN, null, reminder, null)));
        assertThatThrownBy(() -> rules.apply(new Reminder("day", "待办", null, new Origin("visit", "不存在"))).validate())
                .hasMessageContaining("待办来源");
        var id = store.save(admin, new Save(null, 0, rules.apply(new Reminder("day", "待办", null, source))), true).id();
        var parent = runtime.execute(worker, id, "visit", create(Map.of("topic", "演示")));
        var promise = runtime.execute(worker, id, "promise", create(Map.of("visit", parent.id().toString(), "day", "2027-03-05")));
        runtime.execute(worker, id, "promise", new Command(UUID.randomUUID(), 1, Operation.UPDATE, promise.id(), 1,
                Map.of("day", "2027-03-09"), null));
        var due = LocalDate.of(2027, 3, 9);
        assertThat(runtime.inbox(worker)).filteredOn(t -> t.app().equals(id)).extracting(Records.Todo::due).containsExactly(due);
        var switched = new Platform.User(worker.id(), worker.login(), "二部", worker.role(), false);
        assertThat(runtime.inbox(switched)).noneMatch(t -> t.app().equals(id));
        assertThat(runtime.summary(switched,id,"promise",1,parent.id().toString(),null,null)).isEmpty();
        assertThat(runtime.page(worker,id,"promise",1,parent.id().toString(),null,1,10,"visit",false).total()).isOne();
        var canceled = runtime.execute(worker, id, "visit", act(parent, "作废", null));
        assertThat(runtime.inbox(worker)).noneMatch(t -> t.app().equals(id));
        runtime.execute(worker, id, "visit", act(canceled, "恢复", null));
        var calendar = new WorkCalendar(2027, 2027, Set.of(1,2,3,4,5), Set.of(), Set.of(), 1);
        store.save(admin, new Save(id, 1, rules.apply(new Reminder("day", "待办", calendar, source))), true);
        assertThat(runtime.inbox(worker)).filteredOn(t -> t.app().equals(id)).extracting(Records.Todo::due).containsExactly(due.plusDays(1));
        assertThat(runtime.history(worker, id, "promise", 2, promise.id())).extracting(Records.Event::due)
                .containsExactly(LocalDate.of(2027, 3, 5), due);
    }

    private void verifyReports(Platform store, Records runtime, Platform.User admin, Platform.User worker, Platform.User other) {
        var region = new Field("area", "地区", Kind.TEXT, false, List.of(), null);
        var day = new Field("day", "业务日期", Kind.DATE, false, List.of(), null);
        var sales = new Module("sales", "销售", List.of(region, day, new Field("income", "收入", Kind.NUMBER, true, List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.DEPARTMENT);
        var budget = new Module("budget", "目标", List.of(region, day,
                new Field("target", "目标金额", Kind.NUMBER, false, List.of(), null, worker.role(), List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var actual = new Report.Metric("实际", "sales", Report.Measure.SUM, "income", "area", "day", "登记", "元");
        var target = new Report.Metric("目标", "budget", Report.Measure.SUM, "target", "area", "day", null, "元");
        var report = new Report("regional", "分区业绩", "地区", true, List.of(actual, target), "完成率");
        var totals = new Report("totals", "总体", null, false, List.of(
                new Report.Metric("总数", "sales", Report.Measure.COUNT, null, null, null, null, "条"),
                new Report.Metric("地区数", "sales", Report.Measure.DISTINCT, "area", null, null, null, "个"),
                new Report.Metric("平均", "sales", Report.Measure.AVG, "income", null, null, null, "元")), null);
        var hidden = new Report("targets", "内部目标", "地区", true, List.of(target), null);
        var definition = new Definition(1, "业绩分析", List.of(sales, budget), "", List.of(), List.of(report, totals, hidden));
        var app = store.save(admin, new Save(null, 0, definition), true).id();
        for (var amount : List.of("20.1", "30.2")) {
            runtime.execute(worker, app, "sales", create(Map.of("area","A","day","2026-12-05","income",amount)));
        }
        runtime.execute(other, app, "sales", create(Map.of("area","A","day","2026-12-01","income","123")));
        runtime.execute(worker, app, "sales", create(Map.of("area","B","day","2026-12-02","income","0")));
        runtime.execute(worker, app, "sales", create(Map.of("income","4")));
        runtime.execute(worker, app, "budget", create(Map.of("area","A","day","2026-12-01","target","100")));
        runtime.execute(worker, app, "budget", create(Map.of("area","B","day","2026-12-01","target","0")));
        runtime.execute(worker, app, "budget", create(Map.of("area","A","day","2027-01-01","target","12")));
        assertThat(runtime.report(worker, app, "regional", 1)).containsExactly(
                new Report.Row(new Report.Group("2026-12","A"), List.of("50.3","100","50.30%")),
                new Report.Row(new Report.Group("2026-12","B"), List.of("0","0","无法计算")),
                new Report.Row(new Report.Group("2027-01","A"), List.of("无数据","12","无数据")),
                new Report.Row(new Report.Group(null,null), List.of("4","无数据","无数据")));
        assertThat(runtime.report(other, app, "regional", 1)).containsExactly(
                new Report.Row(new Report.Group("2026-12","A"), List.of("123","无权查看","无权查看")));
        assertThat(runtime.report(worker, app, "totals", 1).getFirst().cells()).containsExactly("4","2","13.575");
        assertThatThrownBy(() -> runtime.report(other, app, "targets", 1)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> runtime.report(worker, app, "regional", 2)).isInstanceOf(ResponseStatusException.class);
    }

    private Field capture(String id, Kind kind, String source, String role) {
        return new Field(id, id, kind, false, List.of(), null, role, List.of(), null, null, null, null, new Snapshot("赢单", source));
    }

    private void verifyAccessAudit(Platform store, Records runtime, Platform.User admin, Platform.User worker,
                                   Platform.User other, UUID app, Records.Row item) {
        var filter = new Records.Filter("一号机", null, false, null, null, null, null, null);
        var selection = new Records.BatchItem(item.id(), item.revision());
        var csv = new Records.OutputRequest(Records.Output.CSV, worker, List.of(selection));
        var all = new AccessAudit.Query(null, worker.login(), null, null, null, null);
        assertThatThrownBy(() -> AccessAudit.list(store.db, worker, all)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> runtime.output(other, app, "equipment", 1, filter, csv)).hasMessageContaining("当前身份");
        assertThatThrownBy(() -> runtime.output(other, app, "equipment", 1, filter,
                new Records.OutputRequest(Records.Output.CSV, other, csv.rows()))).hasMessageContaining("记录或权限");
        assertThatThrownBy(() -> runtime.output(worker, app, "equipment", 1, filter,
                new Records.OutputRequest(Records.Output.PRINT, worker, List.of(selection, selection)))).hasMessageContaining("重复");
        assertThatThrownBy(() -> runtime.output(worker, app, "equipment", 1, filter, new Records.OutputRequest(
                Records.Output.CSV, worker, List.of(new Records.BatchItem(item.id(), 99))))).hasMessageContaining("记录或权限");
        assertThatThrownBy(() -> runtime.output(worker, app, "equipment", 1,
                new Records.Filter("其他", null, false, null, null, null, null, null), csv)).hasMessageContaining("记录或权限");
        assertThat(AccessAudit.list(store.db, admin, all)).isEmpty();
        assertThat(runtime.output(worker, app, "equipment", 1, filter, csv)).isOne();
        assertThat(runtime.output(worker, app, "equipment", 1, filter,
                new Records.OutputRequest(Records.Output.PRINT, worker, csv.rows()))).isOne();
        var entries = AccessAudit.list(store.db, admin, all);
        assertThat(entries).extracting(AccessAudit.Event::event).containsExactly("PRINT", "CSV");
        assertThat(entries.getFirst().count()).isOne();
        assertThat(entries.getFirst().selection()).isEqualTo("关键词");
        assertThat(AccessAudit.list(store.db, admin, new AccessAudit.Query(entries.getFirst().seq(), worker.login(),
                item.id(), entries.getLast().time(), null, null))).containsExactly(entries.getLast());
        assertThat(AccessAudit.list(store.db, admin, new AccessAudit.Query(null, null, UUID.randomUUID(), null, null, null))).isEmpty();
        assertThat(AccessAudit.list(store.db, admin, new AccessAudit.Query(null, worker.login(), null, null, entries.getLast().time(), null))).isEmpty();
        assertThatThrownBy(() -> store.db.execute("delete from nf_access_audit")).hasMessageContaining("只允许追加");
        assertThatThrownBy(() -> store.db.execute("update nf_access_audit set selection='其他'")).hasMessageContaining("只允许追加");
        assertThatThrownBy(() -> store.db.execute("truncate nf_access_audit")).hasMessageContaining("只允许追加");
    }

    private void verifyFrozenReports(Platform store, Records runtime, Platform.User admin, Platform.User worker, Platform.User other) {
        var fields = List.of(new Field("day", "业务日期", Kind.DATE, false, List.of(), null),
                new Field("owner", "负责人", Kind.TEXT, true, List.of(), null),
                new Field("amount", "金额", Kind.NUMBER, true, List.of(), null, worker.role(), List.of(), null),
                capture("won", Kind.DATE, "day", ""), capture("rep", Kind.TEXT, "owner", ""),
                capture("income", Kind.NUMBER, "amount", worker.role()), capture("department", Kind.TEXT, "$department", ""),
                capture("operator", Kind.TEXT, "$actor", ""));
        var sales = new Module("sales", "订单", fields, List.of("洽谈", "已成交"), List.of(
                new Action("赢单", "洽谈", "已成交", worker.role(), null),
                new Action("重新洽谈", "已成交", "洽谈", "*", null)), "*", "*", Scope.ALL);
        var actual = new Report.Metric("首次成交", "sales", Report.Measure.SUM, "income", "rep", "won", null, "元");
        var report = new Report("wins", "按人统计", "人员", true, List.of(actual), null);
        var definition = new Definition(1, "业绩归属", List.of(sales), "", List.of(), List.of(report));
        var app = store.save(admin, new Save(null, 0, definition), true).id();
        var row = runtime.execute(worker, app, "sales", create(Map.of("owner", "甲", "amount", "3600")));
        assertThatThrownBy(() -> runtime.execute(worker, app, "sales", act(row, "赢单", null))).hasMessageContaining("来源为空");
        assertThat(runtime.report(worker, app, "wins", 1)).isEmpty();
        var ready = runtime.execute(worker, app, "sales", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), 1, Map.of("day", "2027-03-01"), null));
        var won = runtime.execute(worker, app, "sales", act(ready, "赢单", null));
        assertThat(won.values()).containsEntry("department", worker.department()).containsEntry("operator", worker.login());
        var reopened = runtime.execute(worker, app, "sales", act(won, "重新洽谈", null));
        assertThatThrownBy(() -> runtime.execute(worker, app, "sales", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), reopened.revision(), Map.of("income", "0"), null))).hasMessageContaining("动作快照");
        var changed = runtime.execute(worker, app, "sales", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), reopened.revision(), Map.of("day", "2027-04-01", "owner", "乙", "amount", "4000"), null));
        runtime.execute(admin, app, "sales", act(changed, "赢单", null));
        var extra = runtime.execute(worker, app, "sales", create(Map.of("owner", "甲", "day", "2027-03-05", "amount", "680")));
        runtime.execute(worker, app, "sales", act(extra, "赢单", null));
        runtime.execute(worker, app, "sales", create(Map.of("owner", "甲", "day", "2027-03-05", "amount", "100")));
        assertThat(runtime.report(worker, app, "wins", 1)).containsExactly(
                new Report.Row(new Report.Group("2027-03", "甲"), List.of("4280")));
        store.db.execute("""
                update nf_history set occurred_at=?::timestamptz
                where app_id=? and module_id='sales' and record_id=? and operation='赢单' and revision=?
                """, "2027-03-01T10:00:00+08:00", app, row.id(), won.revision());
        store.db.execute("""
                update nf_history set occurred_at=?::timestamptz
                where app_id=? and module_id='sales' and record_id=? and operation='赢单'
                """, "2027-03-05T10:00:00+08:00", app, extra.id());
        var cutoff = java.time.OffsetDateTime.parse("2027-03-02T00:00:00+08:00");
        var group = new Report.Group("2027-03", "甲");
        assertThat(runtime.report(worker, app, "wins", 1, cutoff)).containsExactly(new Report.Row(group, List.of("3600")));
        assertThat(runtime.reportSource(worker, app, "wins", 1, 0, group, cutoff))
                .extracting(Records.Row::id).containsExactly(row.id());
        assertThat(runtime.reportSource(worker, app, "wins", 1, 0, group, null))
                .extracting(Records.Row::id).containsExactlyInAnyOrder(row.id(), extra.id());
        var drill = new Records.Filter(null, null, false, "wins", 0, group.month(), group.key(), null);
        var page = runtime.page(worker, app, "sales", 1, drill, 2, 1, "income", false);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.rows()).extracting(Records.Row::id).containsExactly(row.id());
        var historical = new Records.Filter(null, null, false, "wins", 0, group.month(), group.key(), cutoff);
        assertThat(runtime.summary(worker, app, "sales", 1, historical, "income"))
                .containsExactly(new Records.Summary("已成交", 1, "3600"));
        assertThatThrownBy(() -> runtime.page(other, app, "sales", 1, drill, 1, 50, null, false))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(runtime.list(other, app, "sales", 1)).allSatisfy(r -> assertThat(r.values()).doesNotContainKeys("income", "amount"));
        assertThatThrownBy(() -> runtime.report(other, app, "wins", 1)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> runtime.reportSource(other, app, "wins", 1, 0, group, cutoff))
                .isInstanceOf(ResponseStatusException.class);
        var oldSales = new Module("sales", "订单", fields.stream().filter(f -> f.snapshot() == null).toList(),
                sales.states(), sales.actions(), "*", "*", Scope.ALL);
        var upgraded = store.save(admin, new Save(null, 0, new Definition(1, "旧业绩归属", List.of(oldSales))), true).id();
        var oldRow = runtime.execute(worker, upgraded, "sales", create(Map.of("owner", "甲", "day", "2027-03-01", "amount", "3600")));
        var oldWin = runtime.execute(worker, upgraded, "sales", act(oldRow, "赢单", null));
        var oldReopened = runtime.execute(worker, upgraded, "sales", act(oldWin, "重新洽谈", null));
        store.save(admin, new Save(upgraded, 1, definition), true);
        runtime.execute(worker, upgraded, "sales", new Command(UUID.randomUUID(), 2, Operation.ACTION,
                oldRow.id(), oldReopened.revision(), Map.of(), "赢单"));
        store.db.execute("update nf_history set occurred_at=case release when 1 then ?::timestamptz else ?::timestamptz end where app_id=?",
                "2027-03-01T10:00:00+08:00", "2027-03-05T10:00:00+08:00", upgraded);
        assertThat(runtime.report(worker, upgraded, "wins", 2, cutoff)).isEmpty();
        assertThat(runtime.report(worker, upgraded, "wins", 2)).containsExactly(new Report.Row(group, List.of("3600")));
        var mixed = new Report.Metric("混用", "sales", Report.Measure.SUM, "income", "owner", "won", null, "元");
        assertThatThrownBy(() -> mixed.validate(definition, report)).hasMessageContaining("同一动作");
        var invalid = new Module("sales", "订单", List.of(sales.field("amount"), capture("leak", Kind.NUMBER, "amount", "")),
                sales.states(), sales.actions(), "*", "*", Scope.ALL);
        assertThatThrownBy(() -> new Definition(1, "错误归属", List.of(invalid)).validate()).hasMessageContaining("可见范围");
    }

    private void verifyDimensionsAndDeadlines(Platform store, Records runtime, Platform.User admin, Platform.User worker, Platform.User other) {
        var friday = LocalDate.of(2027, 3, 5);
        var calendar = new WorkCalendar(2027, 2027, Set.of(1,2,3,4,5), Set.of(friday.plusDays(3)), Set.of(friday.plusDays(1)), 2);
        var date = new Field("day", "起算日", Kind.DATE, true, List.of(), null);
        var base = new Module("job", "订单", List.of(date), List.of("有效"), List.of(), "*", "*", Scope.ALL);
        var id = store.save(admin, new Save(null, 0, new Definition(1, "交付", List.of(base))), true).id();
        var old = runtime.execute(worker, id, "job", create(Map.of("day", friday.toString())));
        var ship = new Field("ship", "发货", Kind.STATE, false, List.of("待发", "已发"), null);
        var bill = new Field("bill", "开票", Kind.STATE, false, List.of("待开", "已开"), null, worker.role(), List.of(), null);
        var send = new Transition("ship", "待发", "已发");
        var issue = new Transition("bill", "待开", "已开");
        var module = new Module("job", "订单", List.of(date, ship, bill), base.states(), List.of(
                new Action("发货", "有效", "有效", "*", null, null, null, List.of(send), true),
                new Action("开票", "有效", "有效", "*", null, null, null, List.of(issue)),
                new Action("一并办理", "有效", "有效", "*", null, null, null, List.of(send, issue))),
                "*", "*", Scope.ALL, null, new Reminder("day", "有效", calendar), null);
        var definition = new Definition(1, "交付", List.of(module));
        store.save(admin, new Save(id, 1, definition), true);
        var visible = runtime.list(other, id, "job", 2).getFirst();
        assertThat(visible.values()).containsEntry("ship", "待发").doesNotContainKey("bill");
        assertThat(visible.actions()).containsExactly("发货");
        assertThat(runtime.inbox(worker)).filteredOn(t -> t.app().equals(id)).extracting(Records.Todo::due)
                .containsExactly(friday.plusDays(4));
        assertThatThrownBy(() -> runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                old.id(), 1, Map.of("day", "2027-12-31"), null))).hasMessageContaining("未维护");
        assertThatThrownBy(() -> runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                old.id(), 1, Map.of("ship", "已发"), null))).hasMessageContaining("受控状态");
        assertThatThrownBy(() -> runtime.propose(worker, id, "job", new Records.Suggestion(2, old.id(), 1, "开票")))
                .isInstanceOf(ResponseStatusException.class);
        var intent = new Records.Suggestion(2, old.id(), 1, "发货");
        var proposal = runtime.propose(other, id, "job", intent);
        assertThat(proposal.record().values()).doesNotContainKey("bill");
        assertThatThrownBy(() -> runtime.confirm(worker, id, "job", proposal.id())).isInstanceOf(ResponseStatusException.class);
        var expired = runtime.propose(other, id, "job", intent);
        store.db.execute("update nf_proposal set expires_at=current_timestamp where id=?", expired.id());
        assertThatThrownBy(() -> runtime.confirm(other, id, "job", expired.id())).hasMessageContaining("过期");
        var stale = runtime.propose(other, id, "job", intent);
        var sent = runtime.confirm(other, id, "job", proposal.id());
        assertThat(runtime.confirm(other, id, "job", proposal.id())).isEqualTo(sent);
        assertThatThrownBy(() -> runtime.confirm(other, id, "job", stale.id())).hasMessageContaining("记录已变化");
        assertThat(runtime.history(other, id, "job", 2, old.id())).hasSize(2);
        assertThat(sent.state()).isEqualTo("有效");
        assertThatThrownBy(() -> runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.ACTION,
                old.id(), 2, Map.of(), "一并办理"))).isInstanceOf(ResponseStatusException.class);
        var updated = runtime.list(worker, id, "job", 2).getFirst();
        assertThat(updated.values()).containsEntry("bill", "待开").containsEntry("ship", "已发");
        assertThat(updated.actions()).containsExactly("开票");
        var second = runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.CREATE, null, 0,
                Map.of("day", friday.toString()), null));
        var both = runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.ACTION, second.id(), 1, Map.of(), "一并办理"));
        assertThat(both.values()).containsEntry("bill", "已开").containsEntry("ship", "已发");
        assertThat(both.actions()).isEmpty();

        var batchA = runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.CREATE,
                null, 0, Map.of("day", friday.toString()), null));
        var batchB = runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.CREATE,
                null, 0, Map.of("day", friday.toString()), null));
        var batchInput = new Records.BatchSuggestion(2, List.of(
                new Records.BatchItem(batchA.id(), batchA.revision()),
                new Records.BatchItem(batchB.id(), batchB.revision())), "发货");
        var batch = runtime.propose(other, id, "job", batchInput);
        runtime.execute(other, id, "job", new Command(UUID.randomUUID(), 2, Operation.ACTION,
                batchA.id(), batchA.revision(), Map.of(), "发货"));
        assertThatThrownBy(() -> runtime.confirm(other, id, "job", batch.id(), true))
                .hasMessageContaining("记录已变化");
        var afterRollback = runtime.list(other, id, "job", 2);
        assertThat(afterRollback).filteredOn(row -> row.id().equals(batchB.id()))
                .singleElement().satisfies(row -> assertThat(row.values()).containsEntry("ship", "待发"));
        var batchC = runtime.execute(worker, id, "job", new Command(UUID.randomUUID(), 2, Operation.CREATE,
                null, 0, Map.of("day", friday.toString()), null));
        var validBatch = runtime.propose(other, id, "job", new Records.BatchSuggestion(2, List.of(
                new Records.BatchItem(batchB.id(), batchB.revision()),
                new Records.BatchItem(batchC.id(), batchC.revision())), "发货"));
        assertThat(runtime.confirm(other, id, "job", validBatch.id(), true))
                .hasSize(2).allSatisfy(row -> assertThat(row.values()).containsEntry("ship", "已发"));
    }

    private void verifyDetailsAndVisibility(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var detail = new Field("lines", "项目", Kind.DETAIL, true, List.of(), null, "",
                List.of(new Field("cost", "金额", Kind.NUMBER, true, List.of(), null)), "cost");
        var secret = new Field("phone", "联系电话", Kind.TEXT, false, List.of(), null, "会计", List.of(), null);
        var module = new Module("sheet", "维修清单", List.of(detail, secret), List.of("草稿", "生效"),
                List.of(new Action("确认", "草稿", "生效", "*", new Rule("lines", Operator.GT, "0.2"))),
                "*", "*", Scope.ALL);
        var id = store.save(admin, new Save(null, 0, new Definition(1, "维修清单", List.of(module))), true).id();
        var command = new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of("phone", "仅会计可见"),
                null, Map.of("lines", List.of(Map.of("cost", "0.1"), Map.of("cost", "0.2"))));
        var row = runtime.execute(admin, id, "sheet", command);
        assertThat(row.values().get("lines")).isEqualTo("0.3");
        assertThat(row.actions()).containsExactly("确认");
        assertThat(runtime.list(worker, id, "sheet", 1).getFirst().values()).doesNotContainKey("phone");
        assertThatThrownBy(() -> runtime.execute(worker, id, "sheet", command)).isInstanceOf(IllegalArgumentException.class);
        var invalid = new Command(UUID.randomUUID(), 1, Operation.UPDATE, row.id(), 1, Map.of(), null,
                Map.of("lines", List.of(Map.of("cost", "10"), Map.of("cost", "错误值"))));
        assertThatThrownBy(() -> runtime.execute(worker, id, "sheet", invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThat(runtime.list(admin, id, "sheet", 1)).containsExactly(row);
        for (var lines : List.of(List.<Map<String, String>>of(), List.of(Map.of("cost", "1.0000001")),
                List.of(Map.of("cost", "")), java.util.Collections.nCopies(101, Map.of("cost", "1")))) {
            var bad = new Command(UUID.randomUUID(), 1, Operation.UPDATE, row.id(), 1, Map.of(), null, Map.of("lines", lines));
            assertThatThrownBy(() -> runtime.execute(worker, id, "sheet", bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> runtime.execute(worker, id, "sheet", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), 1, Map.of("lines", "30"), null))).isInstanceOf(IllegalArgumentException.class);
        var preserved = runtime.execute(worker, id, "sheet", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), 1, Map.of(), null));
        assertThat(preserved.details()).isEqualTo(row.details());
        assertThat(preserved.values()).containsOnly(entry("lines", "0.3"));
        runtime.execute(worker, id, "sheet", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), 2, Map.of(), null, Map.of("lines", List.of(Map.of("cost", "0")))));
        var updated = runtime.list(admin, id, "sheet", 1).getFirst();
        assertThat(updated.values()).containsEntry("phone", "仅会计可见").containsEntry("lines", "0");
        assertThat(updated.actions()).isEmpty();
        var valid = new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of(), null,
                Map.of("lines", List.of(Map.of("cost", "0.1"), Map.of("cost", "0.2"))));
        var badDetail = new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of(), null, invalid.details());
        assertThatThrownBy(() -> runtime.batch(worker, id, "sheet", List.of(valid, badDetail)))
                .hasMessageContaining("第 2 行：项目第 2 行");
        assertThat(runtime.list(admin, id, "sheet", 1)).containsExactly(updated);
        assertThat(runtime.batch(worker, id, "sheet", List.of(valid))).singleElement()
                .satisfies(saved -> assertThat(saved.details().get("lines")).hasSize(2));
        assertThat(runtime.summary(worker, id, "sheet", 1, null, "草稿", "lines"))
                .containsExactly(new Records.Summary("草稿", 2, "0.3"));
        assertThatThrownBy(() -> runtime.summary(worker, id, "sheet", 1, null, null, "phone"))
                .hasMessageContaining("字段不存在");
        assertThat(runtime.lookup(worker,id,"sheet",1,new Records.Lookup(null,"仅会计可见"))).isEmpty();
        assertThatThrownBy(() -> runtime.lookup(worker,id,"sheet",1,new Records.Lookup("phone","仅会计可见")))
                .hasMessageContaining("字段不存在");
    }

    private void verifyAttachments(Platform store, Records runtime, Platform.User admin,
                                   Platform.User worker, Platform.User other) {
        var file = new Field("report", "检验报告", Kind.FILE, true, List.of(), null, worker.role(),
                List.of(), null, null, new FilePolicy(List.of(Format.TXT, Format.PDF), 1, true));
        var module = new Module("inspection", "检查", List.of(
                new Field("name", "名称", Kind.TEXT, true, List.of(), null), file),
                List.of("登记"), List.of(), "*", "*", Scope.DEPARTMENT);
        var app = store.save(admin, new Save(null, 0, new Definition(1, "检查记录", List.of(module))), true).id();
        var cmd = create(Map.of("name", "一号机"));
        var text = new Attachments.Upload("说明.txt", "检查合格".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var files = Map.of("report", List.of(text, new Attachments.Upload("副本.txt", text.content())));
        assertThatThrownBy(() -> runtime.execute(worker, app, module.id(), cmd)).hasMessageContaining("必须上传");
        for (var invalid : List.of(new Attachments.Upload("错误.pdf", text.content()),
                new Attachments.Upload("空.txt", new byte[0]), new Attachments.Upload("过大.txt", new byte[1025]),
                new Attachments.Upload("..\\目录.txt", text.content()))) {
            assertThatThrownBy(() -> runtime.execute(worker, app, module.id(), cmd, Map.of("report", List.of(invalid))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(runtime.list(worker, app, module.id(), 1)).isEmpty();
        var row = runtime.execute(worker, app, module.id(), cmd, files);
        assertThat(runtime.execute(worker, app, module.id(), cmd, files)).isEqualTo(row);
        assertThatThrownBy(() -> runtime.execute(worker, app, module.id(), cmd, Map.of("report", List.of(text))))
                .hasMessageContaining("请求号");
        assertThat(row.files().get("report")).extracting(Attachments.FileInfo::name).containsExactly("说明.txt", "副本.txt");
        var id = row.files().get("report").getFirst().id();
        assertThat(runtime.download(worker, app, module.id(), 1, row.id(), "report", id).content()).isEqualTo(text.content());
        var hidden = new Platform.User(worker.id(), worker.login(), worker.department(), "主管", false);
        assertThat(runtime.list(hidden, app, module.id(), 1).getFirst().files()).isEmpty();
        var outside = new Platform.User(other.id(), other.login(), other.department(), worker.role(), false);
        for (var denied : List.of(hidden, outside)) {
            assertThatThrownBy(() -> runtime.download(denied, app, module.id(), 1, row.id(), "report", id))
                    .isInstanceOf(ResponseStatusException.class);
        }
        var update = new Command(UUID.randomUUID(), 1, Operation.UPDATE, row.id(), 1, Map.of("name", "设备一"), null);
        assertThat(runtime.execute(hidden, app, module.id(), update).files()).isEmpty();
        assertThat(runtime.list(worker, app, module.id(), 1).getFirst().files()).isEqualTo(row.files());
        var replace = new Command(UUID.randomUUID(), 1, Operation.UPDATE, row.id(), 2, Map.of(), null);
        var changed = runtime.execute(worker, app, module.id(), replace, Map.of("report", List.of(text)));
        assertThat(changed.files().get("report")).hasSize(1);
        assertThatThrownBy(() -> runtime.download(worker, app, module.id(), 1, row.id(), "report", id))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> runtime.execute(worker, app, module.id(), new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                row.id(), 3, Map.of("report", ""), null))).hasMessageContaining("必须上传");
        assertThat(runtime.list(worker, app, module.id(), 1)).containsExactly(changed);
    }

    private Command act(Records.Row row, String action, String amount) {
        return new Command(UUID.randomUUID(), 1, Operation.ACTION, row.id(), row.revision(), Map.of(), action, Map.of(), amount, null);
    }

    private Command decide(Records.Row row, int release, Operation operation) {
        return new Command(UUID.randomUUID(), release, operation, row.id(), row.revision(), Map.of(), null, Map.of(),
                null, operation != Operation.REVERSE ? null
                        : row.position() != null ? row.position().reversible() : row.allocation().reversible());
    }

    private void race(Callable<Records.Row> a, Callable<Records.Row> b, String message) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            int successes = 0;
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var first = pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发测试启动超时");
                return a.call();
            });
            var second = pool.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("并发测试启动超时");
                return b.call();
            });
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var future : List.of(first, second)) {
                try {
                    future.get(30, TimeUnit.SECONDS);
                    successes++;
                } catch (java.util.concurrent.ExecutionException e) {
                    assertThat(e.getCause()).isInstanceOfAny(IllegalArgumentException.class, ResponseStatusException.class)
                            .hasMessageContaining(message);
                }
            }
            assertThat(successes).isOne();
        }
    }

    private void verifyPostings(Platform store, Records runtime, Platform.User admin, Platform.User worker) throws Exception {
        var inventory = new Module("resource", "设备", List.of(new Field("initial", "期初量", Kind.NUMBER, true, List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var document = new Module("doc", "领用单", List.of(
                new Field("item", "设备", Kind.REFERENCE, true, List.of(), "resource"),
                new Field("count", "领用数", Kind.NUMBER, true, List.of(), null)), List.of("新建", "在用", "结清"),
                List.of(new Action("领取", "新建", "在用", "*", null, new Move("可用", "在外", false), null),
                        new Action("退还", "在用", "结清", "*", null, new Move("在外", "待检", true), null),
                        new Action("买断", "在用", "结清", "*", null, new Move("在外", "已售", true), null)),
                "*", "*", Scope.ALL, new Ledger("item", "initial", "count", "件", List.of("可用", "在外", "待检", "已售")),
                null, null, null, List.of(), new BusinessPattern(BusinessPattern.Kind.CUSTODY, 1, true, true));
        var bypass = new Module(document.id(), document.name(), document.fields(), document.states(),
                List.of(document.actions().getFirst(), document.actions().getLast(),
                        new Action("退还", "在用", "结清", "*", null, new Move("在外", "可用", true), null)),
                "*", "*", Scope.ALL, document.ledger(), null, null, null, List.of(), document.pattern());
        assertThatThrownBy(() -> new Definition(1, "共享资产", List.of(inventory, bypass)).validate())
                .hasMessageContaining("不能重复或改道");
        var tools = new Module("tools", "工具领用", document.fields(), document.states(),
                List.of(document.actions().getFirst(),
                        new Action("退还", "在用", "结清", "*", null, new Move("在外", "可用", false), null)),
                "*", "*", Scope.ALL, new Ledger("item", "initial", "count", "台", List.of("可用", "在外")),
                null, null, null, List.of(), new BusinessPattern(BusinessPattern.Kind.CUSTODY, 1, false, false));
        var toolsId = store.save(admin, new Save(null, 0, new Definition(1, "工具管理", List.of(inventory, tools))), true).id();
        var tool = runtime.execute(worker, toolsId, "resource", create(Map.of("initial", "2")));
        var request = runtime.execute(worker, toolsId, "tools", create(Map.of("item", tool.id().toString(), "count", "2")));
        var out = runtime.execute(worker, toolsId, "tools", act(request, "领取", null));
        assertThatThrownBy(() -> runtime.execute(worker, toolsId, "tools", act(out, "买断", "1")))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> runtime.execute(worker, toolsId, "tools", act(out, "退还", "1")))
                .hasMessageContaining("不能指定办理数量");
        assertThat(runtime.execute(worker, toolsId, "tools", act(out, "退还", null)).position().balances())
                .isEqualTo(Map.of("可用", "2", "在外", "0"));
        var id = store.save(admin, new Save(null, 0, new Definition(1, "共享资产", List.of(inventory, document))), true).id();
        var item = runtime.execute(worker, id, "resource", create(Map.of("initial", "10")));
        var form = runtime.execute(worker, id, "doc", create(Map.of("item", item.id().toString(), "count", "3")));
        var issued = runtime.execute(worker, id, "doc", act(form, "领取", null));
        assertThatThrownBy(() -> runtime.execute(worker, id, "resource", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                item.id(), 1, Map.of("initial", "100"), null))).hasMessageContaining("期初");
        var retry = act(issued, "退还", "1");
        var returned = runtime.execute(worker, id, "doc", retry);
        var bought = runtime.execute(worker, id, "doc", act(returned, "买断", "1"));
        assertThat(bought.position().balances()).isEqualTo(Map.of("可用", "7", "在外", "1", "已售", "1", "待检", "1"));
        assertThat(runtime.execute(worker, id, "doc", retry)).isEqualTo(returned);
        for (String quantity : List.of("2", "-1", "0", "0.0000001")) {
            assertThatThrownBy(() -> runtime.execute(worker, id, "doc", act(bought, "退还", quantity)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        race(() -> runtime.execute(worker, id, "doc", act(bought, "退还", "1")),
                () -> runtime.execute(worker, id, "doc", act(bought, "买断", "1")), "记录已变化");
        var settled = runtime.list(admin, id, "doc", 1).getFirst();
        assertThat(settled.state()).isEqualTo("结清");
        var reverse = decide(settled, 1, Operation.REVERSE);
        assertThatThrownBy(() -> runtime.execute(worker, id, "doc", reverse)).isInstanceOf(ResponseStatusException.class);
        var restored = runtime.execute(admin, id, "doc", reverse);
        assertThat(restored.position().balances()).isEqualTo(bought.position().balances());
        assertThat(restored.state()).isEqualTo("在用");
        assertThatThrownBy(() -> runtime.execute(admin, id, "doc", new Command(UUID.randomUUID(), 1, Operation.REVERSE,
                restored.id(), restored.revision(), Map.of(), null, Map.of(), null, reverse.reverses()))).hasMessageContaining("冲销");
        assertThat(runtime.history(admin, id, "doc", 1, restored.id()).getLast().entry().reverses()).isEqualTo(settled.revision());
        var inputs = Map.of("item", item.id().toString(), "count", "5");
        var a = runtime.execute(worker, id, "doc", create(inputs));
        var b = runtime.execute(worker, id, "doc", create(inputs));
        race(() -> runtime.execute(worker, id, "doc", act(a, "领取", null)),
                () -> runtime.execute(worker, id, "doc", act(b, "领取", null)), "余额");
        assertThat(runtime.list(worker, id, "doc", 1)).allSatisfy(r -> assertThat(r.position().balances()).containsEntry("可用", "2"));

        var detail = new Field("lines", "领用明细", Kind.DETAIL, true, List.of(), null, "",
                List.of(new Field("amount", "数量", Kind.NUMBER, true, List.of(), null)), "amount");
        var loan = new Module("loan", "借样单", List.of(document.field("item"), detail), document.states(),
                document.actions(), "*", "*", Scope.ALL, new Ledger("item", "initial", "lines", "盏",
                document.ledger().accounts()), null, null, null, List.of(), document.pattern());
        var loanApp = store.save(admin, new Save(null, 0, new Definition(1, "样品借还", List.of(inventory, loan))), true).id();
        var lamp = runtime.execute(worker, loanApp, "resource", create(Map.of("initial", "10")));
        var sample = runtime.execute(worker, loanApp, "loan", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("item", lamp.id().toString()), null,
                Map.of("lines", List.of(Map.of("amount", "3")))));
        var sourceLine = UUID.fromString(sample.details().get("lines").getFirst().get(DetailLines.ID));
        var shipped = runtime.execute(worker, loanApp, "loan", act(sample, "领取", null));
        var returnOne = act(shipped, "退还", "1");
        var inspecting = runtime.execute(worker, loanApp, "loan", returnOne);
        var purchased = runtime.execute(worker, loanApp, "loan", act(inspecting, "买断", "1"));
        assertThat(purchased.position().balances()).isEqualTo(Map.of("可用","7","在外","1","待检","1","已售","1"));
        assertThatThrownBy(() -> runtime.execute(worker, loanApp, "loan", act(purchased, "退还", "2")))
                .hasMessageContaining("在外余额为 1 盏");
        assertThat(runtime.execute(worker, loanApp, "loan", returnOne)).isEqualTo(inspecting);
        assertThat(store.db.fetch("""
                select destination,line_id from nf_posting where app_id=? and record_id=? order by revision
                """, loanApp, sample.id())).extracting(r -> r.get("destination", String.class), r -> r.get("line_id", UUID.class))
                .containsExactly(tuple("在外", sourceLine), tuple("待检", sourceLine), tuple("已售", sourceLine));
        var lineDoc = new Module("line_doc", "多行领用单", List.of(
                new Field("item", "设备", Kind.REFERENCE, true, List.of(), "resource"),
                detail), List.of("新建", "在用", "结清"), List.of(
                new Action("领取", "新建", "在用", "*", null, new Move("可用", "在外", false), null),
                new Action("退还", "在用", "结清", "*", null, new Move("在外", "可用", true), null)),
                "*", "*", Scope.ALL, new Ledger("item", "initial", "lines", "件",
                List.of("可用", "在外")), null, null, null, List.of());
        var lineApp = store.save(admin, new Save(null, 0,
                new Definition(1, "多行库存", List.of(inventory, lineDoc))), true).id();
        var lineItem = runtime.execute(worker, lineApp, "resource", create(Map.of("initial", "10")));
        var lineForm = runtime.execute(worker, lineApp, "line_doc", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("item", lineItem.id().toString()), null,
                Map.of("lines", List.of(Map.of("amount", "3"), Map.of("amount", "4")))));
        var lineIds = lineForm.details().get("lines").stream().map(row -> row.get(DetailLines.ID)).toList();
        assertThat(lineIds).doesNotContainNull().hasSize(2).doesNotHaveDuplicates();
        var sameLines = runtime.execute(worker, lineApp, "line_doc", new Command(UUID.randomUUID(), 1,
                Operation.UPDATE, lineForm.id(), lineForm.revision(),
                Map.of("item", lineItem.id().toString()), null, lineForm.details()));
        assertThat(sameLines.details().get("lines")).extracting(row -> row.get(DetailLines.ID))
                .containsExactlyElementsOf(lineIds);
        var lineIssued = runtime.execute(worker, lineApp, "line_doc", act(sameLines, "领取", null));
        assertThat(store.db.fetch("""
                select detail_id,line_id,amount from nf_posting
                where app_id=? and module_id='line_doc' and record_id=? and revision=?
                order by line
                """, lineApp, lineIssued.id(), lineIssued.revision())).extracting(
                row -> row.get("detail_id", String.class),
                row -> row.get("line_id", UUID.class),
                row -> row.get("amount", BigDecimal.class).stripTrailingZeros().toPlainString())
                .containsExactly(tuple("lines", UUID.fromString(lineIds.getFirst()), "3"),
                        tuple("lines", UUID.fromString(lineIds.getLast()), "4"));
        var partial = runtime.execute(worker, lineApp, "line_doc", act(lineIssued, "退还", "2"));
        var complete = runtime.execute(worker, lineApp, "line_doc", act(partial, "退还", "5"));
        assertThat(complete.position().balances()).isEqualTo(Map.of("可用", "10", "在外", "0"));
        assertThat(store.db.fetch("""
                select line_id,amount from nf_posting
                where app_id=? and module_id='line_doc' and record_id=? and revision=?
                order by line
                """, lineApp, complete.id(), complete.revision())).extracting(
                row -> row.get("line_id", UUID.class),
                row -> row.get("amount", BigDecimal.class).stripTrailingZeros().toPlainString())
                .containsExactly(tuple(UUID.fromString(lineIds.getFirst()), "1"),
                        tuple(UUID.fromString(lineIds.getLast()), "4"));
        var reversible = runtime.list(admin, lineApp, "line_doc", 1).stream()
                .filter(row -> row.id().equals(complete.id())).findFirst().orElseThrow();
        var reversedLines = runtime.execute(admin, lineApp, "line_doc", decide(reversible, 1, Operation.REVERSE));
        assertThat(reversedLines.position().balances()).isEqualTo(Map.of("可用", "5", "在外", "5"));
        assertThat(store.db.fetchSingle("""
                select count(*) from nf_posting
                where app_id=? and module_id='line_doc' and record_id=? and revision=? and line_id is not null
                """, lineApp, complete.id(), reversedLines.revision()).get(0, int.class)).isEqualTo(2);

        var over = runtime.execute(worker, lineApp, "line_doc", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("item", lineItem.id().toString()), null,
                Map.of("lines", List.of(Map.of("amount", "6"), Map.of("amount", "5")))));
        assertThatThrownBy(() -> runtime.execute(worker, lineApp, "line_doc", act(over, "领取", null)))
                .hasMessageContaining("余额");
        assertThat(store.db.fetchSingle("""
                select count(*) from nf_posting where app_id=? and module_id='line_doc' and record_id=?
                """, lineApp, over.id()).get(0, int.class)).isZero();

        var reserveItem = runtime.execute(worker, lineApp, "resource", create(Map.of("initial", "10")));
        var six = runtime.execute(worker, lineApp, "line_doc", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("item", reserveItem.id().toString()), null,
                Map.of("lines", List.of(Map.of("amount", "3"), Map.of("amount", "3")))));
        var sixOut = runtime.execute(worker, lineApp, "line_doc", act(six, "领取", null));
        var sixBack = runtime.execute(worker, lineApp, "line_doc", act(sixOut, "退还", "6"));
        var consume = runtime.execute(worker, lineApp, "line_doc", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("item", reserveItem.id().toString()), null,
                Map.of("lines", List.of(Map.of("amount", "6")))));
        runtime.execute(worker, lineApp, "line_doc", act(consume, "领取", null));
        var reversibleSix = runtime.list(admin, lineApp, "line_doc", 1).stream()
                .filter(row -> row.id().equals(sixBack.id())).findFirst().orElseThrow();
        assertThatThrownBy(() -> runtime.execute(admin, lineApp, "line_doc",
                decide(reversibleSix, 1, Operation.REVERSE))).hasMessageContaining("共享余额");
        verifyStocktakes(store, runtime, admin, worker, inventory, document);
    }

    private Command postCount(Records.Row row, String amount) {
        return new Command(UUID.randomUUID(), 1, Operation.POST_COUNT, row.id(), row.revision(),
                Map.of(), null, Map.of(), amount, null);
    }

    private void verifyStocktakes(Platform store, Records runtime, Platform.User admin, Platform.User worker,
                                  Module inventory, Module document) throws Exception {
        var issues = new Module(document.id(), document.name(), document.fields(), document.states(), document.actions(),
                "*", "*", Scope.ALL, document.ledger().withStocktake(""));
        var definition = new Definition(1, "截止盘点", List.of(inventory, issues));
        var id = store.save(admin, new Save(null, 0, definition), true).id();
        for (boolean before : List.of(false, true)) {
            var item = runtime.execute(worker, id, "resource", create(Map.of("initial", "100")));
            var start = decide(item, 1, Operation.OPEN_COUNT);
            assertThatThrownBy(() -> runtime.execute(worker, id, "resource", start)).isInstanceOf(ResponseStatusException.class);
            var open = runtime.execute(admin, id, "resource", start);
            assertThat(open.stock().book()).isEqualTo("100");
            assertThat(open.stock().cutoff()).isNotNull();
            assertThatThrownBy(() -> runtime.execute(admin, id, "resource", decide(open, 1, Operation.OPEN_COUNT)))
                    .hasMessageContaining("进行中");
            assertThatThrownBy(() -> runtime.execute(worker, id, "resource", new Command(UUID.randomUUID(), 1,
                    Operation.UPDATE, item.id(), open.revision(), Map.of("initial", "101"), null))).hasMessageContaining("盘点");
            var form = runtime.execute(worker, id, "doc", create(Map.of("item", item.id().toString(), "count", "10")));
            var count = postCount(open, "98");
            if (before) runtime.execute(admin, id, "resource", count);
            var issued = runtime.execute(worker, id, "doc", act(form, "领取", null));
            assertThat(issued.position().balances().get("可用")).isEqualTo(before ? "88" : "90");
            if (!before) {
                for (var invalid : List.of("-1", "0", "2.0000001")) {
                    assertThatThrownBy(() -> runtime.execute(admin, id, "resource", postCount(open, invalid)))
                            .isInstanceOf(IllegalArgumentException.class);
                }
                var done = runtime.execute(admin, id, "resource", count);
                assertThat(done.stock().available()).isEqualTo("88");
                assertThat(runtime.execute(admin, id, "resource", count)).isEqualTo(done);
                assertThat(runtime.history(admin, id, "resource", 1, item.id())).hasSize(3).last()
                        .satisfies(e -> assertThat(e.operation()).contains("差异 -2"));
            }
            var current = runtime.list(admin, id, "resource", 1).stream().filter(r -> r.id().equals(item.id())).findFirst().orElseThrow();
            assertThat(current.stock().available()).isEqualTo("88");
            assertThat(current.stock().cutoff()).isNull();
            var again = runtime.execute(admin, id, "resource", decide(current, 1, Operation.OPEN_COUNT));
            var cancel = runtime.execute(admin, id, "resource", decide(again, 1, Operation.CANCEL_COUNT));
            assertThat(cancel.stock().available()).isEqualTo("88");
            var retry = runtime.execute(admin, id, "resource", decide(cancel, 1, Operation.OPEN_COUNT));
            race(() -> runtime.execute(admin, id, "resource", postCount(retry, "90")),
                    () -> runtime.execute(admin, id, "resource", postCount(retry, "90")), "记录已变化");
            assertThat(runtime.list(worker, id, "doc", 1)).filteredOn(r -> r.id().equals(form.id()))
                    .extracting(r -> r.position().balances().get("可用")).containsExactly("90");
        }
    }

    private void verifyAllocations(Platform store, Records runtime, Platform.User admin,
                                   Platform.User worker, Platform.User other) throws Exception {
        var fields = List.of(new Field("party", "往来方", Kind.TEXT, true, List.of(), null),
                new Field("value", "金额", Kind.NUMBER, true, List.of(), null));
        var demand = new Module("due", "应收", fields, List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var supply = new Module("paid", "到账", fields, List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var rule = new Allocation(new Side("invoice", "value", "party"), new Side("payment", "value", "party"), "amount", "元");
        var voucher = new Module("link", "核销", List.of(
                new Field("invoice", "应收单", Kind.REFERENCE, true, List.of(), "due"),
                new Field("payment", "到账单", Kind.REFERENCE, true, List.of(), "paid"),
                new Field("amount", "核销金额", Kind.NUMBER, true, List.of(), null)),
                List.of("草稿", "已核销"), List.of(new Action("确认", "草稿", "已核销", worker.role(), null)),
                "*", "*", Scope.ALL, null, null, null, rule, List.of(),
                new BusinessPattern(BusinessPattern.Kind.ALLOCATION, 1, false, false));
        var definition = new Definition(1, "到账核销", List.of(demand, supply, voucher));
        var id = store.save(admin, new Save(null, 0, definition), true).id();
        var invoice = runtime.execute(worker, id, "due", create(Map.of("party", "甲", "value", "180")));
        var payment = runtime.execute(worker, id, "paid", create(Map.of("party", "甲", "value", "100")));
        var another = runtime.execute(worker, id, "due", create(Map.of("party", "甲", "value", "30")));
        var wrong = runtime.execute(worker, id, "due", create(Map.of("party", "乙", "value", "100")));
        var link = runtime.execute(worker, id, "link", allocate(invoice, payment, "100"));
        var post = act(link, "确认", null);
        assertThatThrownBy(() -> runtime.execute(other, id, "link", post)).isInstanceOf(ResponseStatusException.class);
        var mismatch = runtime.execute(worker, id, "link", allocate(wrong, payment, "50"));
        assertThatThrownBy(() -> runtime.execute(worker, id, "link", act(mismatch, "确认", null))).hasMessageContaining("匹配");
        var over = runtime.execute(worker, id, "link", allocate(another, payment, "30.000001"));
        assertThatThrownBy(() -> runtime.execute(worker, id, "link", act(over, "确认", null))).hasMessageContaining("应收剩余");
        var posted = runtime.execute(worker, id, "link", post);
        assertThat(runtime.execute(worker, id, "link", post)).isEqualTo(posted);
        assertThat(posted.allocation().reversible()).isNull();
        assertThat(remaining(runtime, worker, id, "due", invoice)).isEqualTo("80");
        assertThat(remaining(runtime, worker, id, "paid", payment)).isEqualTo("0");
        assertThat(runtime.list(worker, id, "paid", 1).getFirst().allocation().progress()).isEqualTo("全部分配");
        var duplicate = runtime.execute(worker, id, "link", allocate(another, payment, "1"));
        assertThatThrownBy(() -> runtime.execute(worker, id, "link", act(duplicate, "确认", null))).hasMessageContaining("到账剩余");
        assertThat(runtime.history(worker, id, "link", 1, duplicate.id())).hasSize(1);
        for (var changes : List.of(Map.of("party", "乙"), Map.of("value", "50"))) {
            assertThatThrownBy(() -> runtime.execute(worker, id, "paid", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                    payment.id(), 1, changes, null))).hasMessageContaining("已有分配");
        }
        var active = runtime.list(admin, id, "link", 1).stream().filter(r -> r.id().equals(link.id())).findFirst().orElseThrow();
        var undo = decide(active, 1, Operation.REVERSE);
        assertThatThrownBy(() -> runtime.execute(worker, id, "link", undo)).isInstanceOf(ResponseStatusException.class);
        var restored = runtime.execute(admin, id, "link", undo);
        assertThat(restored.state()).isEqualTo("草稿");
        assertThat(runtime.execute(admin, id, "link", undo)).isEqualTo(restored);
        assertThat(runtime.history(admin, id, "link", 1, link.id()).getLast().entry().reverses()).isEqualTo(posted.revision());
        assertThat(remaining(runtime, worker, id, "due", invoice)).isEqualTo("180");
        assertThat(remaining(runtime, worker, id, "paid", payment)).isEqualTo("100");
        assertThat(runtime.list(worker, id, "paid", 1).getFirst().allocation().progress()).isEqualTo("未分配");
        assertThatThrownBy(() -> runtime.execute(admin, id, "link", new Command(UUID.randomUUID(), 1, Operation.REVERSE,
                link.id(), restored.revision(), Map.of(), null, Map.of(), null, posted.revision()))).hasMessageContaining("冲销");
        var second = runtime.execute(worker, id, "link", allocate(invoice, payment, "99.999999"));
        race(() -> runtime.execute(worker, id, "link", act(duplicate, "确认", null)),
                () -> runtime.execute(worker, id, "link", act(second, "确认", null)), "到账剩余");
        var remaining = remaining(runtime, worker, id, "paid", payment);
        assertThat(remaining).isIn("99", "0.000001");
        var extra = runtime.execute(worker, id, "paid", create(Map.of("party", "甲", "value", "200")));
        var extra2 = runtime.execute(worker, id, "paid", create(Map.of("party", "甲", "value", "200")));
        var first = runtime.execute(worker, id, "link", allocate(another, extra, "20"));
        var next = runtime.execute(worker, id, "link", allocate(another, extra2, "20"));
        race(() -> runtime.execute(worker, id, "link", act(first, "确认", null)),
                () -> runtime.execute(worker, id, "link", act(next, "确认", null)), "应收剩余");
        assertThat(remaining(runtime, worker, id, "due", another)).isEqualTo(remaining.equals("99") ? "9" : "10");
    }

    private void verifyReturns(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var inventory = new Module("inventory","库存",List.of(new Field("opening","可售",Kind.NUMBER,true,List.of(),null)),
                List.of("在库"),List.of(),"*","*",Scope.ALL);
        var fields = List.of(new Field("sku","商品",Kind.REFERENCE,true,List.of(),"inventory"),
                new Field("qty","件数",Kind.NUMBER,true,List.of(),null),
                new Field("price","单价",Kind.NUMBER,true,List.of(),null),
                new Field("paid","实付",Kind.NUMBER,true,List.of(),null));
        var actions = List.of(new Action("售出","登记","已售","*",null,new Move("可售","已售",false),null),
                new Action("退货","已售","已退清","*",null,new Move("已售","待检",true),null));
        java.util.function.Function<RefundPolicy.Method,Definition> rules = method -> new Definition(1,"门店"+method,
                List.of(inventory,new Module("ticket","小票",fields,List.of("登记","已售","已退清"),actions,"*","*",Scope.ALL,
                        new Ledger("sku","opening","qty","件",List.of("可售","已售","待检"),null,null,
                                new RefundPolicy("price","paid","600","60",method)))));
        for (var method : RefundPolicy.Method.values()) {
            var app = store.save(admin,new Save(null,0,rules.apply(method)),true).id();
            var sku = runtime.execute(worker,app,"inventory",create(Map.of("opening","10")));
            var row = runtime.execute(worker,app,"ticket",create(Map.of("sku",sku.id().toString(),"qty","3","price","200","paid","600")));
            assertThatThrownBy(() -> runtime.execute(worker,app,"ticket",act(row,"售出",null))).hasMessageContaining("实付");
            var corrected = runtime.execute(worker,app,"ticket",new Command(UUID.randomUUID(),1,Operation.UPDATE,
                    row.id(),1,Map.of("paid","540"),null));
            var sold = runtime.execute(worker,app,"ticket",act(corrected,"售出",null));
            assertThatThrownBy(() -> runtime.execute(worker,app,"ticket",act(sold,"退货","0.5"))).hasMessageContaining("整数");
            var request = act(sold,"退货","1");
            var returned = runtime.execute(worker,app,"ticket",request);
            String due = method == RefundPolicy.Method.PRORATE ? "180" : "140";
            assertThat(returned.position().refundDue()).isEqualTo(due);
            assertThat(runtime.execute(worker,app,"ticket",request)).isEqualTo(returned);
            assertThat(runtime.history(worker,app,"ticket",1,row.id()).getLast().entry().refundDue()).isEqualTo(due);
            assertThat(returned.position().balances()).isEqualTo(Map.of("可售","7","已售","2","待检","1"));
            assertThatThrownBy(() -> runtime.execute(worker,app,"ticket",act(returned,"退货","3"))).hasMessageContaining("超额");
            assertThatThrownBy(() -> runtime.execute(admin,app,"ticket",new Command(UUID.randomUUID(),1,Operation.REVERSE,
                    row.id(),returned.revision(),Map.of(),null,Map.of(),null,returned.revision()))).hasMessageContaining("原票");
            var other = method == RefundPolicy.Method.PRORATE ? RefundPolicy.Method.REPRICE : RefundPolicy.Method.PRORATE;
            assertThat(SchemaChange.plan(store.db, app, rules.apply(method), rules.apply(other), null).impacts())
                    .extracting(SchemaChange.Impact::item).contains("分账规则");
            var done = runtime.execute(worker,app,"ticket",act(returned,"退货","2"));
            assertThat(done.position().refundDue()).isEqualTo("540");
            assertThat(done.position().balances()).isEqualTo(Map.of("可售","7","已售","0","待检","3"));
            assertThat(done.actions()).isEmpty();
        }
        var prorate = new RefundPolicy("price","paid","3","1",RefundPolicy.Method.PRORATE);
        var values = Map.of("qty","3","price","1","paid","2");
        assertThat(prorate.due(values,"qty",BigDecimal.TWO,BigDecimal.ONE)).isEqualByComparingTo("0.66");
    }

    private void verifyDeliveryAndSales(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var number = new Field("amount", "数量", Kind.NUMBER, true, List.of(), null);
        var order = new Module("orders", "订单", List.of(number), List.of("生效"), List.of(), "*", "*", Scope.ALL);
        var stock = new Module("stock", "库存", List.of(number), List.of("入库"), List.of(), "*", "*", Scope.ALL);
        var shipment = new Module("ship", "交付单", List.of(
                new Field("invoice", "订单", Kind.REFERENCE, true, List.of(), order.id()),
                new Field("payment", "库存", Kind.REFERENCE, true, List.of(), stock.id()), number),
                List.of("草稿", "已发货"), List.of(new Action("发货", "草稿", "已发货", "*", null)),
                "*", "*", Scope.ALL, null, null, null, new Allocation(new Side("invoice","amount",null),
                new Side("payment","amount",null),"amount","件",true));
        var app = store.save(admin, new Save(null, 0, new Definition(1, "数量交付", List.of(order,stock,shipment))), true).id();
        var requested = runtime.execute(worker, app, "orders", create(Map.of("amount","10")));
        var inventory = runtime.execute(worker, app, "stock", create(Map.of("amount","15")));
        var first = runtime.execute(worker, app, "ship", allocate(requested, inventory, "6"));
        runtime.execute(worker, app, "ship", act(first,"发货",null));
        assertThat(runtime.list(worker, app, "orders", 1).getFirst().allocation().progress()).isEqualTo("部分交付");
        var second = runtime.execute(worker, app, "ship", allocate(requested, inventory, "4"));
        var sent = runtime.execute(admin, app, "ship", act(second,"发货",null));
        assertThat(runtime.list(worker, app, "orders", 1).getFirst().allocation().progress()).isEqualTo("已交付");
        assertThat(remaining(runtime, worker, app, "stock", inventory)).isEqualTo("5");
        var another = runtime.execute(worker, app, "orders", create(Map.of("amount","10")));
        var shortage = runtime.execute(worker, app, "ship", allocate(another, inventory, "6"));
        assertThatThrownBy(() -> runtime.execute(worker, app, "ship", act(shortage,"发货",null))).hasMessageContaining("库存剩余");
        assertThat(runtime.history(admin,app,"ship",1,shortage.id())).hasSize(1);
        assertThat(remaining(runtime,worker,app,"orders",another)).isEqualTo("10");
        assertThat(remaining(runtime,worker,app,"stock",inventory)).isEqualTo("5");
        var extra = runtime.execute(worker, app, "ship", allocate(requested, inventory, "1"));
        assertThatThrownBy(() -> runtime.execute(worker, app, "ship", act(extra,"发货",null))).hasMessageContaining("订单剩余");
        var undo = decide(sent, 1, Operation.REVERSE);
        runtime.execute(admin, app, "ship", undo);
        runtime.execute(admin, app, "ship", undo);
        var progress = runtime.selected(worker, app, "orders", 1, List.of(requested.id())).getFirst().allocation();
        assertThat(progress.progress()).isEqualTo("部分交付");
        assertThat(progress.allocated()).isEqualTo("6");
        assertThat(remaining(runtime, worker, app, "stock", inventory)).isEqualTo("9");
        assertThat(store.db.fetchSingle("""
                select count(*),sum(case when source='可用' then amount else -amount end)
                from nf_posting where app_id=? and resource_id=?
                """, app, inventory.id()).intoArray()).containsExactly(3L, new BigDecimal("6.000000"));
        assertThat(runtime.history(admin, app, "ship", 1, sent.id()).getLast().entry())
                .isEqualTo(new LedgerBook.Entry("已交付","可用","4",sent.revision()));

        var owner = new Field("owner","负责人",Kind.TEXT,true,List.of(),null);
        var day = new Field("day","业务日期",Kind.DATE,true,List.of(),null);
        var price = new Field("price","单价",Kind.NUMBER,true,List.of(),null);
        var value = new Field("value","金额",Kind.FORMULA,false,List.of(),null,"",List.of(),null,
                new Formula("amount",Arithmetic.MULTIPLY,"price"));
        var sales = new Module("orders","销售单",List.of(number, price, value, owner, day, capture("income",Kind.NUMBER,"value",""),
                capture("rep",Kind.TEXT,"owner",""), capture("won",Kind.DATE,"day",""),
                capture("dept",Kind.TEXT,"$department",""), new Field("note","备注",Kind.TEXT,false,List.of(),null)),
                List.of("洽谈","成交"),List.of(new Action("赢单","洽谈","成交","*",null),
                new Action("重谈","成交","洽谈","*",null)),"*","*",Scope.ALL);
        var payment = new Module("stock","到账", List.of(number), List.of("登记"), List.of(), "*","*", Scope.ALL);
        var receipt = new Module("receipt","核销",shipment.fields(),List.of("草稿","已核销"),
                List.of(new Action("核销","草稿","已核销","*",null)), "*","*",Scope.ALL,null,null,null,
                new Allocation(new Side("invoice","income",null),new Side("payment","amount",null),"amount","元"));
        var department = new Field("dept","部门",Kind.TEXT,true,List.of(),null);
        var target = new Module("goal","目标",List.of(department,day,number),List.of("登记"),List.of(),"*","*",Scope.ALL);
        var report = new Report("sales","成交对账","负责人",true,List.of(
                new Report.Metric("实际","orders",Report.Measure.SUM,"income","rep","won",null,"元")),null);
        var goals = new Report("goals","部门达成","部门",true,List.of(
                new Report.Metric("实际","orders",Report.Measure.SUM,"income","dept","won",null,"元"),
                new Report.Metric("目标","goal",Report.Measure.SUM,"amount","dept","day",null,"元")),null);
        var salesApp = store.save(admin,new Save(null,0,new Definition(1,"回款",List.of(sales,payment,receipt,target),
                "",List.of(),List.of(report,goals))),true).id();
        var invoice = runtime.execute(worker,salesApp,"orders",create(Map.of("day","2027-03-01","owner","甲","amount","20","price","180")));
        var addon = runtime.execute(worker,salesApp,"orders",create(Map.of("day","2027-03-05","owner","甲","amount","4","price","170")));
        runtime.execute(worker,salesApp,"goal",create(Map.of("day","2027-03-01","dept",worker.department(),"amount","5000")));
        var paid = runtime.execute(worker,salesApp,"stock",create(Map.of("amount","2000")));
        var voucher = runtime.execute(worker,salesApp,"receipt",allocate(invoice,paid,"2000"));
        var confirm = act(voucher,"核销",null);
        assertThatThrownBy(() -> runtime.execute(worker,salesApp,"receipt",confirm)).hasMessageContaining("尚未形成动作快照");
        var won = runtime.execute(worker,salesApp,"orders",act(invoice,"赢单",null));
        runtime.execute(worker,salesApp,"orders",act(addon,"赢单",null));
        runtime.execute(worker,salesApp,"receipt",confirm);
        var reopened = runtime.execute(worker,salesApp,"orders",act(won,"重谈",null));
        runtime.execute(worker,salesApp,"orders",new Command(UUID.randomUUID(),1,Operation.UPDATE,invoice.id(),
                reopened.revision(),Map.of("day","2027-04-01","owner","乙","amount","1","note","次月调整"),null));
        assertThat(runtime.list(worker,salesApp,"orders",1).stream().map(r -> new BigDecimal(r.allocation().remaining()))
                .reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("2280");
        assertThat(remaining(runtime,worker,salesApp,"stock",paid)).isEqualTo("0");
        assertThat(runtime.report(worker,salesApp,"sales",1)).containsExactly(
                new Report.Row(new Report.Group("2027-03","甲"),List.of("4280")));
        assertThat(runtime.report(worker,salesApp,"goals",1)).containsExactly(
                new Report.Row(new Report.Group("2027-03",worker.department()),List.of("4280","5000")));
    }

    private void verifySharedCredit(Platform store, Records runtime, Platform.User admin, Platform.User worker) throws Exception {
        var amount = new Field("amount", "金额", Kind.NUMBER, true, List.of(), null);
        var party = new Field("party", "客户", Kind.REFERENCE, true, List.of(), "clients");
        var clients = new Module("clients", "客户额度", List.of(amount), List.of("有效"), List.of(), "*", "", Scope.ALL);
        var orders = new Module("orders", "订单", List.of(amount, party, capture("income", Kind.NUMBER, "amount", "")),
                List.of("草稿", "已成交"), List.of(new Action("赢单", "草稿", "已成交", "*", null),
                new Action("重谈", "已成交", "草稿", "*", null)), "*", "*", Scope.ALL);
        var payments = new Module("paid", "到账", List.of(amount, party), List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var voucher = new Module("receipt", "核销", List.of(amount,
                new Field("invoice", "应收单", Kind.REFERENCE, true, List.of(), "orders"),
                new Field("payment", "到账单", Kind.REFERENCE, true, List.of(), "paid")),
                List.of("待核销", "已核销"), List.of(new Action("核销", "待核销", "已核销", "*", null)),
                "*", "*", Scope.ALL, null, null, null, new Allocation(new Side("invoice", "income", "party"),
                new Side("payment", "amount", "party"), "amount", "元", false, "amount"));
        var definition = new Definition(1, "共享额度", List.of(orders, payments, clients, voucher));
        var app = store.save(admin, new Save(null, 0, definition), true).id();
        assertThatThrownBy(() -> runtime.execute(admin, app, "clients", create(Map.of("amount", "-1"))))
                .hasMessageContaining("共享额度不能为负数");
        var client = runtime.execute(admin, app, "clients", create(Map.of("amount", "100")));
        var other = runtime.execute(admin, app, "clients", create(Map.of("amount", "100")));
        var input = Map.of("amount", "60", "party", client.id().toString());
        var first = runtime.execute(worker, app, "orders", create(input));
        var second = runtime.execute(worker, app, "orders", create(input));
        race(() -> runtime.execute(worker, app, "orders", act(first, "赢单", null)),
                () -> runtime.execute(worker, app, "orders", act(second, "赢单", null)), "超过共享额度");
        var rows = runtime.list(worker, app, "orders", 1);
        var won = rows.stream().filter(row -> row.values().containsKey("income")).findFirst().orElseThrow();
        var open = rows.stream().filter(row -> !row.values().containsKey("income")).findFirst().orElseThrow();
        assertThat(runtime.history(worker, app, "orders", 1, open.id())).hasSize(1);
        assertThat(remaining(runtime, worker, app, "clients", client)).isEqualTo("40");
        assertThat(remaining(runtime, worker, app, "clients", other)).isEqualTo("100");
        assertThatThrownBy(() -> runtime.execute(admin, app, "clients", new Command(UUID.randomUUID(), 1,
                Operation.UPDATE, client.id(), 1, Map.of("amount", "59.999999"), null))).hasMessageContaining("超过共享额度");
        var reopened = runtime.execute(worker, app, "orders", act(won, "重谈", null));
        assertThatThrownBy(() -> runtime.execute(worker, app, "orders", new Command(UUID.randomUUID(), 1,
                Operation.UPDATE, won.id(), reopened.revision(), Map.of("party", other.id().toString()), null)))
                .hasMessageContaining("不能更换匹配关联");
        var payment = runtime.execute(worker, app, "paid", create(input));
        var link = runtime.execute(worker, app, "receipt", allocate(won, payment, "20"));
        var posted = runtime.execute(worker, app, "receipt", act(link, "核销", null));
        assertThat(remaining(runtime, worker, app, "clients", client)).isEqualTo("60");
        runtime.execute(worker, app, "orders", act(open, "赢单", null));
        assertThat(remaining(runtime, worker, app, "clients", client)).isEqualTo("0");
        var reverse = decide(runtime.selected(admin, app, "receipt", 1, List.of(posted.id())).getFirst(), 1, Operation.REVERSE);
        runtime.execute(admin, app, "receipt", reverse);
        runtime.execute(admin, app, "receipt", reverse);
        assertThat(remaining(runtime, worker, app, "clients", client)).isEqualTo("-20");
        var extra = runtime.execute(worker, app, "orders", create(input));
        assertThatThrownBy(() -> runtime.execute(worker, app, "orders", act(extra, "赢单", null)))
                .hasMessageContaining("超过共享额度");
    }

    private Command allocate(Records.Row invoice, Records.Row payment, String amount) {
        return create(Map.of("invoice", invoice.id().toString(), "payment", payment.id().toString(), "amount", amount));
    }

    private String remaining(Records runtime, Platform.User user, UUID app, String key, Records.Row row) {
        return runtime.list(user, app, key, 1).stream().filter(r -> r.id().equals(row.id()))
                .findFirst().orElseThrow().allocation().remaining();
    }

    private Definition approval(String threshold) {
        var flow = new Approval("已批准", List.of(new Step("主管", true, null),
                new Step("维修员", false, new Rule("cost", Operator.GT, threshold))));
        return new Definition(1, "采购", List.of(new Module("order", "采购单",
                List.of(new Field("cost", "金额", Kind.NUMBER, true, List.of(), null)),
                List.of("草稿", "审批中", "已批准"), List.of(new Action("送审", "草稿", "审批中", "*", null, null, flow)),
                "*", "*", Scope.ALL)));
    }

    private void verifyApprovals(Platform store, Records runtime, Platform.User admin, Platform.User worker, Platform.User other) {
        var id = store.save(admin, new Save(null, 0, approval("5000")), true).id();
        var bill = runtime.execute(other, id, "order", create(Map.of("cost", "6000")));
        assertThatThrownBy(() -> runtime.execute(other, id, "order", act(bill, "送审", null))).hasMessageContaining("主管");
        var first = store.account(new Account("负责人甲", UUID.randomUUID().toString(), "一部", "主管"), false);
        var second = store.account(new Account("负责人乙", UUID.randomUUID().toString(), "二部", "主管"), false);
        var temporary = new Platform.Identity("二部", "主管");
        store.membership(admin, new Platform.Membership(other.id(), temporary, false));
        store.delegation(admin, new Platform.DelegationChange(first.login(), other.login(), "主管", 1, false));
        var sent = runtime.execute(other, id, "order", act(bill, "送审", null));
        assertThat(sent.pending().withdrawable()).isTrue();
        var initiator = store.as(other.id(), temporary);
        assertThat(runtime.inbox(initiator)).isEmpty();
        assertThat(runtime.list(initiator, id, "order", 1).getFirst().pending().assigned()).isFalse();
        assertThatThrownBy(() -> runtime.execute(initiator, id, "order", decide(sent, 1, Operation.APPROVE)))
                .hasMessageContaining("发起人不能审批自己的申请");
        assertThat(store.db.fetchSingle("select count(*) from nf_outbox where app_id=? and recipient=?", id, other.id())
                .get(0, int.class)).isZero();
        store.membership(admin, new Platform.Membership(other.id(), temporary, true));
        assertThat(store.delegations(admin, first.login())).isEmpty();
        var audit = AccessAudit.list(store.db, admin, new AccessAudit.Query(null, admin.login(), null, null, null, null));
        assertThat(audit).extracting(AccessAudit.Event::event).startsWith("UNDELEGATE", "REVOKE", "DELEGATE", "GRANT");
        assertThat(audit.getFirst().detail()).contains(first.login(), other.login(), "主管", "岗位撤销");
        store.membership(admin, new Platform.Membership(worker.id(), temporary, false));
        var proxy = store.as(worker.id(), temporary);
        store.delegation(admin, new Platform.DelegationChange(first.login(), worker.login(), "主管", 1, false));
        assertThat(runtime.inbox(proxy)).extracting(Records.Todo::record).containsExactly(sent.id());
        store.membership(admin, new Platform.Membership(worker.id(), temporary, true));
        assertThat(store.delegations(admin, first.login())).isEmpty();
        assertThatThrownBy(() -> runtime.output(proxy, id, "order", 1,
                new Records.Filter(null, null, null, null, null, null, null, null),
                new Records.OutputRequest(Records.Output.CSV, proxy, List.of(new Records.BatchItem(sent.id(), sent.revision())))))
                .hasMessageContaining("已撤销");
        assertThatThrownBy(() -> runtime.execute(proxy, id, "order", decide(sent, 1, Operation.APPROVE)))
                .hasMessageContaining("已撤销");
        store.db.execute("""
                insert into nf_delegation(principal,delegate,role_name,expires_at)
                values(?,?,'主管',current_timestamp + interval '1 day')
                """, first.id(), worker.id());
        store.membership(admin, new Platform.Membership(worker.id(), temporary, false));
        assertThat(store.delegations(admin, first.login())).isEmpty();
        assertThat(runtime.inbox(proxy)).isEmpty();
        assertThatThrownBy(() -> runtime.execute(proxy, id, "order", decide(sent, 1, Operation.APPROVE)))
                .hasMessageContaining("不是当前审批人");
        store.membership(admin, new Platform.Membership(worker.id(), temporary, true));
        var draft = runtime.execute(other, id, "order", decide(sent, 1, Operation.WITHDRAW));
        assertThat(draft.state()).isEqualTo("草稿");
        store.delegation(admin, new Platform.DelegationChange(second.login(), first.login(), "主管", 1, false));
        var again = runtime.execute(other, id, "order", act(draft, "送审", null));
        assertThat(store.db.fetchSingle("""
                select count(*) from nf_outbox where app_id=? and record_id=? and recipient=?
                """, id, again.id(), first.id()).get(0, int.class)).isEqualTo(2);
        var one = runtime.execute(first, id, "order", decide(again, 1, Operation.APPROVE));
        assertThat(one.pending().assigned()).isFalse();
        assertThat(runtime.inbox(first)).isEmpty();
        assertThat(runtime.summary(first, id, "order", 1,
                new Records.Filter(null, null, true, null, null, null, null, null), "cost")).isEmpty();
        assertThatThrownBy(() -> runtime.execute(first, id, "order", decide(one, 1, Operation.APPROVE)))
                .hasMessageContaining("不是当前审批人或已处理");
        store.delegation(admin, new Platform.DelegationChange(second.login(), first.login(), "主管", null, true));
        assertThatThrownBy(() -> runtime.execute(other, id, "order", decide(one, 1, Operation.WITHDRAW)))
                .isInstanceOf(ResponseStatusException.class);
        var two = runtime.execute(second, id, "order", decide(one, 1, Operation.APPROVE));
        assertThat(two.pending().step()).isEqualTo(2);
        var trial = new Platform.Trial(id, 1, approval("10000"), "order", "草稿", "普通", Map.of("cost", "6000"));
        var comparison = store.compare(admin, trial);
        assertThat(comparison.published()).containsExactly("送审：主管会签 → 维修员或签 → 已批准");
        assertThat(comparison.draft()).containsExactly("送审：主管会签 → 已批准");
        assertThatThrownBy(() -> store.compare(worker, trial)).isInstanceOf(ResponseStatusException.class);
        var reviews = new ReleaseReview(store, new Scenarios(store, new Rehearsals(store)));
        var change = reviews.prepare(admin, new Save(id, 1, approval("10000")));
        assertThat(change.waiting()).isOne();
        assertThat(change.changes()).anySatisfy(line -> assertThat(line).contains("金额大于5000", "金额大于10000"));
        reviews.approve(admin, new ReleaseReview.Approval(change.id(), "调整终审金额", false));
        var stale = reviews.prepare(admin, new Save(id, 2, approval("20000")));
        assertThat(store.versions(admin, id).getLast().waiting()).isOne();
        var waiting = runtime.list(worker, id, "order", 2).getFirst();
        assertThat(waiting.pending().release()).isOne();
        assertThat(waiting.pending().assigned()).isTrue();
        assertThat(runtime.inbox(worker)).extracting(Records.Todo::record).containsExactly(waiting.id());
        assertThat(runtime.inbox(other)).isEmpty();
        var changed = new Platform.User(worker.id(), worker.login(), worker.department(), "其他岗位", false);
        assertThatThrownBy(() -> runtime.execute(changed, id, "order", decide(waiting, 2, Operation.APPROVE)))
                .isInstanceOf(ResponseStatusException.class);
        var approved = runtime.execute(worker, id, "order", decide(waiting, 2, Operation.APPROVE));
        assertThat(approved.state()).isEqualTo("已批准");
        assertThat(approved.pending()).isNull();
        assertThat(store.versions(admin, id).getLast().waiting()).isZero();
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(stale.id(), "再次调整", false)))
                .hasMessageContaining("在途数量已变化");
        assertThat(runtime.inbox(worker)).isEmpty();

        var assigned = new Records.Filter(null, "审批中", true, null, null, null, null, null);
        for (var cost : List.of("6000", "6500")) {
            var fresh = runtime.execute(other, id, "order", new Command(UUID.randomUUID(), 2, Operation.CREATE,
                    null, 0, Map.of("cost", cost), null));
            runtime.execute(other, id, "order", new Command(UUID.randomUUID(), 2, Operation.ACTION,
                    fresh.id(), fresh.revision(), Map.of(), "送审"));
        }
        assertThat(runtime.summary(first, id, "order", 2, assigned, "cost"))
                .containsExactly(new Records.Summary("审批中", 2, "12500"));
        var last = runtime.page(first, id, "order", 2, assigned, 2, 1, "cost", true);
        assertThat(last.total()).isEqualTo(2);
        var fresh = last.rows().getFirst();
        assertThat(fresh.values()).containsEntry("cost", "6000");
        var signed = runtime.execute(first, id, "order", decide(fresh, 2, Operation.APPROVE));
        assertThat(runtime.summary(first, id, "order", 2, assigned, "cost"))
                .containsExactly(new Records.Summary("审批中", 1, "6500"));
        var finished = runtime.execute(second, id, "order", decide(signed, 2, Operation.APPROVE));
        assertThat(finished.state()).isEqualTo("已批准");
        assertThat(finished.pending()).isNull();
        assertThat(runtime.inbox(worker)).isEmpty();
        var remaining = runtime.page(first, id, "order", 2, assigned, 1, 1, "cost", false).rows().getFirst();
        runtime.execute(other, id, "order", decide(remaining, 2, Operation.WITHDRAW));
    }

    private void verifyReservations(Platform store, Records runtime, Platform.User admin, Platform.User worker) throws Exception {
        var budget = new Module("budget", "额度", List.of(
                new Field("year", "年度", Kind.NUMBER, true, List.of(), null),
                new Field("initial", "期初", Kind.NUMBER, true, List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.DEPARTMENT);
        var flow = new Approval("已批准", List.of(new Step("审核员", false, null), new Step("出纳", false, null)));
        var order = new Module("bill", "申请", List.of(
                new Field("date", "发生日期", Kind.DATE, true, List.of(), null),
                new Field("budget", "额度", Kind.REFERENCE, true, List.of(), "budget"),
                new Field("cost", "费用", Kind.NUMBER, true, List.of(), null)),
                List.of("草稿", "审批中", "已批准"), List.of(new Action("提交", "草稿", "审批中", "*", null, null, flow)),
                "*", "*", Scope.DEPARTMENT, new Ledger("budget", "initial", "cost", "元",
                List.of("可用", "冻结", "已用"), new Reservation("date", "year")), null, null, null, List.of(),
                new BusinessPattern(BusinessPattern.Kind.RESERVATION, 1, false, false));
        var definition = new Definition(1, "额度审批", List.of(budget, order));
        var id = store.save(admin, new Save(null, 0, definition), true).id();
        var old = runtime.execute(worker, id, "budget", create(Map.of("year", "2026", "initial", "5000")));
        var next = runtime.execute(worker, id, "budget", create(Map.of("year", "2027", "initial", "5000")));
        var bad = runtime.execute(worker, id, "bill", create(Map.of("budget", next.id().toString(),
                "cost", "3000", "date", "2026-12-28")));
        assertThatThrownBy(() -> runtime.execute(worker, id, "bill", act(bad, "提交", null))).hasMessageContaining("年度");
        var input = Map.of("budget", old.id().toString(), "cost", "3000", "date", "2026-12-28");
        var one = runtime.execute(worker, id, "bill", create(input));
        assertThatThrownBy(() -> runtime.execute(worker, id, "bill", act(one, "提交", null))).hasMessageContaining("审核员");
        assertThat(store.db.fetchSingle("select count(*) from nf_posting where app_id=?", id).get(0, int.class)).isZero();
        assertThat(store.db.fetchSingle("select count(*) from nf_outbox where app_id=?", id).get(0, int.class)).isZero();
        var reviewer = store.account(new Account("审核甲", UUID.randomUUID().toString(), worker.department(), "审核员"), false);
        var cashier = store.account(new Account("出纳乙", UUID.randomUUID().toString(), worker.department(), "出纳"), false);
        var substitute = store.account(new Account("审核代理", UUID.randomUUID().toString(), worker.department(), "审核员"), false);
        store.delegation(admin, new Platform.DelegationChange(reviewer.login(), substitute.login(), reviewer.role(), 1, false));
        var two = runtime.execute(worker, id, "bill", create(input));
        race(() -> runtime.execute(worker, id, "bill", act(one, "提交", null)),
                () -> runtime.execute(worker, id, "bill", act(two, "提交", null)), "可用额度");
        var rows = runtime.list(admin, id, "bill", 1);
        var held = rows.stream().filter(r -> r.pending() != null).findFirst().orElseThrow();
        assertThat(held.position().balances()).isEqualTo(Map.of("可用", "2000", "冻结", "3000", "已用", "0"));
        assertThat(held.position().reversible()).isNull();
        assertThat(rows.stream().filter(r -> r.id().equals(bad.id())).findFirst().orElseThrow()
                .position().balances()).containsEntry("可用", "5000");
        assertThatThrownBy(() -> runtime.execute(admin, id, "bill", new Command(UUID.randomUUID(), 1, Operation.REVERSE,
                held.id(), held.revision(), Map.of(), null, Map.of(), null, held.revision()))).hasMessageContaining("单独冲销");
        var withdrawn = runtime.execute(worker, id, "bill", decide(held, 1, Operation.WITHDRAW));
        assertThat(withdrawn.position().balances()).containsEntry("可用", "5000").containsEntry("冻结", "0");
        var resubmitted = runtime.execute(worker, id, "bill", act(withdrawn, "提交", null));
        assertThat(runtime.inbox(substitute)).anyMatch(todo -> todo.app().equals(id) && todo.record().equals(resubmitted.id()));
        var assigned = new Records.Filter(null, null, true, null, null, null, null, null);
        assertThat(runtime.page(substitute, id, "bill", 1, assigned, 1, 50, null, false).rows())
                .extracting(Records.Row::id).containsExactly(resubmitted.id());
        assertThat(runtime.summary(substitute, id, "bill", 1, assigned, "cost"))
                .containsExactly(new Records.Summary("审批中", 1, "3000"));
        assertThat(runtime.summary(cashier, id, "bill", 1, assigned, "cost")).isEmpty();
        var reviewed = runtime.execute(substitute, id, "bill", decide(resubmitted, 1, Operation.APPROVE));
        assertThat(runtime.summary(substitute, id, "bill", 1, assigned, "cost")).isEmpty();
        assertThat(store.db.fetchSingle("""
                select decided_by from nf_task where process_id=(
                  select id from nf_approval where app_id=? and record_id=? and outcome is null)
                  and step=1 and decided_by is not null
                """, id, resubmitted.id()).get(0, UUID.class)).isEqualTo(substitute.id());
        assertThat(reviewed.position()).isEqualTo(held.position());
        var rejected = runtime.execute(cashier, id, "bill", decide(reviewed, 1, Operation.REJECT));
        assertThat(rejected.position()).isEqualTo(withdrawn.position());
        var submitted = runtime.execute(worker, id, "bill", act(rejected, "提交", null));
        var checked = runtime.execute(reviewer, id, "bill", decide(submitted, 1, Operation.APPROVE));
        store.save(admin, new Save(id, 1, definition), true);
        var finish = decide(checked, 2, Operation.APPROVE);
        var approved = runtime.execute(cashier, id, "bill", finish);
        assertThat(runtime.execute(cashier, id, "bill", finish)).isEqualTo(approved);
        assertThat(approved.position().balances()).isEqualTo(Map.of("可用", "2000", "冻结", "0", "已用", "3000"));
        assertThat(approved.state()).isEqualTo("已批准");
        assertThat(runtime.history(worker, id, "bill", 2, approved.id()).getLast().entry().destination()).isEqualTo("已用");
        assertThatThrownBy(() -> runtime.execute(worker, id, "budget", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                old.id(), 1, Map.of("year", "2027"), null))).hasMessageContaining("年度");

        var committee = new Approval("已批准", List.of(new Step("审核员", false, null), new Step("出纳", true, null)), true);
        var bill = new Module("bill", "申请", order.fields(), order.states(),
                List.of(new Action("提交", "草稿", "审批中", "*", null, null, committee)),
                "*", "*", Scope.DEPARTMENT, order.ledger(), null, null, null, List.of(), order.pattern());
        var partialId = store.save(admin, new Save(null, 0, new Definition(1, "限额核准", List.of(budget, bill))), true).id();
        var second = store.account(new Account("出纳丙", UUID.randomUUID().toString(), worker.department(), "出纳"), false);
        var source = runtime.execute(worker, partialId, "budget", create(Map.of("year", "2026", "initial", "5000")));
        var request = runtime.execute(worker, partialId, "bill", create(Map.of("budget", source.id().toString(),
                "cost", "3000", "date", "2026-12-28")));
        var frozen = runtime.execute(worker, partialId, "bill", act(request, "提交", null));
        assertThatThrownBy(() -> runtime.execute(reviewer, partialId, "bill", approve(frozen, "1000"))).hasMessageContaining("终审");
        var firstStep = runtime.execute(reviewer, partialId, "bill", decide(frozen, 1, Operation.APPROVE));
        assertThat(firstStep.pending().partial()).isTrue();
        for (String invalid : List.of("-1","3000.01","0.0000001")) {
            assertThatThrownBy(() -> runtime.execute(cashier, partialId, "bill", approve(firstStep, invalid))).hasMessageContaining("核准量");
        }
        var voted = runtime.execute(cashier, partialId, "bill", approve(firstStep, "2000.5"));
        assertThat(voted.pending().agreed()).isEqualTo("2000.5");
        assertThat(voted.position().balances()).containsEntry("冻结", "3000");
        assertThatThrownBy(() -> runtime.execute(second, partialId, "bill", approve(voted, "2000"))).hasMessageContaining("须一致");
        var finalVote = approve(voted, "2000.50");
        var paid = runtime.execute(second, partialId, "bill", finalVote);
        assertThat(runtime.execute(second, partialId, "bill", finalVote)).isEqualTo(paid);
        assertThat(paid.position().balances()).isEqualTo(Map.of("可用", "2999.5", "冻结", "0", "已用", "2000.5"));
        assertThat(runtime.history(worker, partialId, "bill", 1, paid.id())).filteredOn(e -> e.revision() == paid.revision())
                .extracting(Records.Event::entry).containsExactly(new LedgerBook.Entry("冻结","已用","2000.5",null),
                        new LedgerBook.Entry("冻结","可用","999.5",null));
        store.delegation(admin, new Platform.DelegationChange(reviewer.login(), substitute.login(), reviewer.role(), null, true));

        var timeoutFlow = new Approval("已批准", List.of(
                new Step("审核员", false, null, 1), new Step("出纳", false, null, 1)));
        var timeoutBill = new Module("bill", "超时申请", order.fields(), order.states(),
                List.of(new Action("提交", "草稿", "审批中", "*", null, null, timeoutFlow)),
                "*", "*", Scope.DEPARTMENT, order.ledger(), null, null, null, List.of(), order.pattern());
        var timeoutId = store.save(admin, new Save(null, 0,
                new Definition(1, "超时审批", List.of(budget, timeoutBill))), true).id();
        var timeoutBudget = runtime.execute(worker, timeoutId, "budget",
                create(Map.of("year", "2026", "initial", "5000")));
        var timeoutRequest = runtime.execute(worker, timeoutId, "bill",
                create(Map.of("budget", timeoutBudget.id().toString(), "cost", "3000", "date", "2026-12-28")));
        var waiting = runtime.execute(worker, timeoutId, "bill", act(timeoutRequest, "提交", null));
        assertThat(store.db.fetchSingle("""
                select count(*)>0 and bool_and(expires_at is null) from nf_task where process_id=(
                  select id from nf_approval where app_id=? and record_id=?) and step=2
                """, timeoutId, timeoutRequest.id()).get(0, boolean.class)).isTrue();
        var timeoutReceiver = store.account(new Account("审核接手", UUID.randomUUID().toString(),
                worker.department(), "审核员"), false);
        store.db.execute("""
                update nf_task set expires_at=current_timestamp - interval '3 minutes'
                where process_id=(select id from nf_approval where app_id=? and record_id=?)
                """, timeoutId, timeoutRequest.id());
        assertThat(Notifications.health(store.db, admin).expired()).isOne();
        store.db.transaction(c -> {
            c.dsl().fetchSingle("select id from nf_approval where app_id=? and record_id=? for update",
                    timeoutId, timeoutRequest.id());
            assertThat(Approvals.expire(store)).isZero();
        });
        assertThat(Approvals.expire(store)).isOne();
        assertThat(Notifications.health(store.db, admin).expired()).isZero();
        assertThat(Notifications.health(store.db, admin).suspended()).isOne();
        var suspended = runtime.list(reviewer, timeoutId, "bill", 1).getFirst();
        assertThat(suspended.pending().suspended()).isTrue();
        assertThat(suspended.pending().assigned()).isFalse();
        assertThat(runtime.summary(reviewer, timeoutId, "bill", 1, assigned, "cost")).isEmpty();
        assertThat(suspended.position().balances()).containsEntry("冻结", "3000");
        assertThatThrownBy(() -> runtime.execute(reviewer, timeoutId, "bill",
                decide(suspended, 1, Operation.APPROVE))).hasMessageContaining("挂起");
        var handoffChoices = runtime.handoffChoices(admin, timeoutId, "bill", 1, waiting.id());
        assertThat(handoffChoices.assignees()).contains(reviewer.login(), substitute.login());
        assertThat(handoffChoices.replacements()).containsExactly(timeoutReceiver.login());
        var handed = runtime.execute(admin, timeoutId, "bill", new Command(UUID.randomUUID(), 1, Operation.HANDOFF,
                waiting.id(), waiting.revision(), Map.of(), null, Map.of(), null, null, null,
                new Approvals.Handoff(reviewer.login(), timeoutReceiver.login(), "审批席位超时")));
        assertThat(handed.pending().suspended()).isFalse();
        assertThat(Notifications.health(store.db, admin).suspended()).isZero();
        assertThat(Approvals.expire(store)).isZero();
        var nextStep = runtime.execute(timeoutReceiver, timeoutId, "bill", decide(handed, 1, Operation.APPROVE));
        assertThat(nextStep.pending().step()).isEqualTo(2);
        assertThat(store.db.fetchSingle("""
                select count(*)>0 and bool_and(expires_at>current_timestamp) from nf_task where process_id=(
                  select id from nf_approval where app_id=? and record_id=?) and step=2
                """, timeoutId, timeoutRequest.id()).get(0, boolean.class)).isTrue();
        var finished = runtime.execute(cashier, timeoutId, "bill", decide(nextStep, 1, Operation.APPROVE));
        assertThat(finished.position().balances()).isEqualTo(Map.of("可用", "2000", "冻结", "0", "已用", "3000"));
        var small = runtime.execute(worker, partialId, "bill", create(Map.of("budget", source.id().toString(),
                "cost", "100", "date", "2026-12-28")));
        var smallHeld = runtime.execute(worker, partialId, "bill", act(small, "提交", null));
        var smallStep = runtime.execute(reviewer, partialId, "bill", decide(smallHeld, 1, Operation.APPROVE));
        var zero = runtime.execute(cashier, partialId, "bill", approve(smallStep, "0"));
        store.save(admin, new Save(partialId, 1, definition), true);
        var replacement = store.account(new Account("出纳丁", UUID.randomUUID().toString(), worker.department(), "出纳"), false);
        var outsider = store.account(new Account("异地出纳", UUID.randomUUID().toString(), "外地", "出纳"), false);
        var choices = runtime.handoffChoices(admin, partialId, "bill", 2, zero.id());
        assertThat(choices.assignees()).containsExactly(second.login());
        assertThat(choices.replacements()).containsExactly(replacement.login());
        assertThatThrownBy(() -> runtime.handoffChoices(worker, partialId, "bill", 2, zero.id()))
                .isInstanceOf(ResponseStatusException.class);
        java.util.function.Function<String, Command> handoff = target -> new Command(UUID.randomUUID(), 2, Operation.HANDOFF,
                zero.id(), zero.revision(), Map.of(), null, Map.of(), null, null, null,
                new Approvals.Handoff(second.login(), target, "审批人调岗"));
        for (var invalid : List.of(cashier, worker, outsider, second)) {
            assertThatThrownBy(() -> runtime.execute(admin, partialId, "bill", handoff.apply(invalid.login())))
                    .hasMessageContaining("接收人");
        }
        var transfer = handoff.apply(replacement.login());
        assertThatThrownBy(() -> runtime.execute(second, partialId, "bill", transfer)).isInstanceOf(ResponseStatusException.class);
        var reassigned = runtime.execute(admin, partialId, "bill", transfer);
        assertThat(runtime.execute(admin, partialId, "bill", transfer)).isEqualTo(reassigned);
        assertThat(reassigned.pending().release()).isOne();
        assertThat(reassigned.pending().agreed()).isEqualTo("0");
        assertThat(reassigned.position()).isEqualTo(zero.position());
        assertThat(runtime.history(admin, partialId, "bill", 2, zero.id()).getLast().handoff()).isEqualTo(transfer.handoff());
        assertThat(runtime.history(worker, partialId, "bill", 2, zero.id()).getLast().handoff()).isNull();
        assertThat(runtime.inbox(second)).noneMatch(t -> t.record().equals(zero.id()));
        assertThat(runtime.inbox(replacement)).anyMatch(t -> t.record().equals(zero.id()));
        var finishTransferred = new Command(UUID.randomUUID(), 2, Operation.APPROVE,
                zero.id(), reassigned.revision(), Map.of(), null, Map.of(), "0", null);
        assertThatThrownBy(() -> runtime.execute(second, partialId, "bill", finishTransferred))
                .isInstanceOf(ResponseStatusException.class);
        var released = runtime.execute(replacement, partialId, "bill", finishTransferred);
        assertThat(released.position().balances()).isEqualTo(Map.of("可用", "2999.5", "冻结", "0", "已用", "0"));
    }

    private Command approve(Records.Row row, String amount) {
        return new Command(UUID.randomUUID(), 1, Operation.APPROVE, row.id(), row.revision(), Map.of(), null, Map.of(), amount, null);
    }

    private void verifyAssignments(Platform store, Records runtime, Platform.User admin, Platform.User worker,
                                   Platform.User other) throws Exception {
        var pool = new Module("pool", "报修池", List.of(new Field("issue", "故障", Kind.TEXT, true, List.of(), null),
                new Field("date", "期限", Kind.DATE, false, List.of(), null)), List.of("开放", "完成"),
                List.of(new Action("关闭", "开放", "完成", "*", null)), "*", "*", Scope.DEPARTMENT, null,
                new Reminder("date", "开放"), new Claim("维修员", 1), null, List.of(),
                new BusinessPattern(BusinessPattern.Kind.POOL, 1, false, false));
        var id = store.save(admin, new Save(null, 0, new Definition(1, "任务", List.of(pool))), true).id();
        var input = Map.of("issue", "异响", "date", "2027-03-05");
        var first = runtime.execute(worker, id, "pool", create(input));
        var second = runtime.execute(worker, id, "pool", create(Map.of("issue", "停机")));
        var extra = new Platform.Identity(worker.department(), "调度员");
        store.membership(admin, new Platform.Membership(other.id(), extra, false));
        var dispatcher = store.as(other.id(), extra);
        assertThat(runtime.list(other, id, "pool", 1)).isEmpty();
        assertThat(runtime.list(dispatcher, id, "pool", 1)).hasSize(2);
        assertThatThrownBy(() -> runtime.execute(dispatcher, id, "pool", decide(first, 1, Operation.CLAIM)))
                .isInstanceOf(ResponseStatusException.class);
        race(() -> runtime.execute(worker, id, "pool", decide(first, 1, Operation.CLAIM)),
                () -> runtime.execute(worker, id, "pool", decide(second, 1, Operation.CLAIM)), "名额");
        var held = runtime.list(dispatcher, id, "pool", 1).stream().filter(r -> r.holder() != null).findFirst().orElseThrow();
        assertThat(held.actions()).isEmpty();
        assertThatThrownBy(() -> runtime.execute(dispatcher, id, "pool", decide(held, 1, Operation.RELEASE)))
                .isInstanceOf(ResponseStatusException.class);
        runtime.execute(worker, id, "pool", decide(held, 1, Operation.RELEASE));
        var editable = runtime.list(worker, id, "pool", 1).stream().filter(r -> r.id().equals(first.id())).findFirst().orElseThrow();
        var moved = runtime.execute(worker, id, "pool", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                editable.id(), editable.revision(), Map.of("date", "2027-03-09"), null));
        assertThat(runtime.inbox(worker)).containsExactly(new Records.Todo(id, "pool", moved.id(), "异响", java.time.LocalDate.parse("2027-03-09")));
        runtime.execute(worker, id, "pool", act(moved, "关闭", null));
        assertThat(runtime.inbox(worker)).isEmpty();
        store.membership(admin, new Platform.Membership(other.id(), extra, true));
        assertThatThrownBy(() -> store.as(other.id(), extra)).isInstanceOf(ResponseStatusException.class);

        var capacity = new Module("customers", "客户公海", List.of(
                new Field("name", "客户", Kind.TEXT, true, List.of(), null)), List.of("公海"),
                List.of(), "*", "*", Scope.ALL, null, null, new Claim("维修员", 200), null,
                List.of(), new BusinessPattern(BusinessPattern.Kind.POOL, 1, false, false));
        var capacityApp = store.save(admin, new Save(null, 0,
                new Definition(1, "客户名额", List.of(capacity))), true).id();
        var records = new java.util.ArrayList<Records.Row>();
        for (int offset = 0; offset < 201; offset += 100) {
            int end = Math.min(offset + 100, 201);
            var batch = new java.util.ArrayList<Command>();
            for (int index = offset; index < end; index++) {
                batch.add(create(Map.of("name", "客户 " + index)));
            }
            records.addAll(runtime.batch(worker, capacityApp, "customers", batch));
        }
        assertThat(records).hasSize(201);
        for (var row : records.subList(0, 199)) {
            runtime.execute(worker, capacityApp, "customers", decide(row, 1, Operation.CLAIM));
        }
        var candidates = Set.copyOf(List.of(records.get(199).id(), records.get(200).id()));
        for (int round = 1; round <= 50; round++) {
            var current = runtime.list(worker, capacityApp, "customers", 1).stream()
                    .filter(row -> candidates.contains(row.id())).toList();
            assertThat(current).hasSize(2);
            race(() -> runtime.execute(worker, capacityApp, "customers", decide(current.get(0), 1, Operation.CLAIM)),
                    () -> runtime.execute(worker, capacityApp, "customers", decide(current.get(1), 1, Operation.CLAIM)), "名额");
            var claimed = runtime.list(worker, capacityApp, "customers", 1).stream()
                    .filter(row -> candidates.contains(row.id())).toList();
            assertThat(claimed).as("第 %s 轮仅一个候选记录可领取", round)
                    .filteredOn(row -> row.holder() != null).hasSize(1);
            var winner = claimed.stream().filter(row -> row.holder() != null).findFirst().orElseThrow();
            var loser = claimed.stream().filter(row -> row.holder() == null).findFirst().orElseThrow();
            assertThat(store.db.fetchOne(
                    "select count(*) from nf_claim where app_id=? and module_id=? and holder=?",
                    capacityApp, capacity.id(), worker.id()).get(0, int.class)).isEqualTo(200);
            assertThat(store.db.fetchOne(
                    "select count(*) from nf_history where app_id=? and module_id=? and record_id=any(?::uuid[]) and operation='领取'",
                    capacityApp, capacity.id(), candidates.toArray(UUID[]::new)).get(0, int.class)).isEqualTo(round);
            assertThat(loser.holder()).isNull();
            runtime.execute(worker, capacityApp, "customers", decide(winner, 1, Operation.RELEASE));
            assertThat(store.db.fetchOne(
                    "select count(*) from nf_claim where app_id=? and module_id=? and holder=?",
                    capacityApp, capacity.id(), worker.id()).get(0, int.class)).isEqualTo(199);
        }
        var firstPage = runtime.page(worker, capacityApp, "customers", 1, null, null, 1, 50, "name", false);
        assertThat(firstPage.total()).isEqualTo(201);
        assertThat(runtime.lookup(worker,capacityApp,"customers",1,new Records.Lookup("name","客户 200")))
                .singleElement().satisfies(r -> assertThat(r.values()).containsEntry("name","客户 200"));
        assertThat(runtime.summary(worker, capacityApp, "customers", 1, "客户", null, null))
                .containsExactly(new Records.Summary(capacity.states().getFirst(), 201, null));
        assertThat(runtime.summary(worker, capacityApp, "customers", 1, "客户 200", null, null))
                .containsExactly(new Records.Summary(capacity.states().getFirst(), 1, null));
        assertThat(firstPage.rows()).hasSize(50);
        assertThat(runtime.page(worker, capacityApp, "customers", 1, "客户 200", null, 1, 50, "name", false)
                .rows()).singleElement().extracting(row -> row.values().get("name")).isEqualTo("客户 200");
        var byRevision = runtime.list(worker, capacityApp, "customers", 1).stream()
                .sorted(java.util.Comparator.comparingInt(Records.Row::revision)).map(Records.Row::id).toList();
        for (int page = 1; page <= 2; page++) {
            assertThat(runtime.page(worker, capacityApp, "customers", 1, null, null, page, 25, "revision", false)
                   .rows()).extracting(Records.Row::id)
                   .containsExactlyElementsOf(byRevision.subList((page - 1) * 25, page * 25));
        }
        assertThat(runtime.page(worker, capacityApp, "customers", 1, null, null, Integer.MAX_VALUE, 100, null, false)
                .rows()).isEmpty();
        assertThatThrownBy(() -> runtime.page(worker, capacityApp, "customers", 1, null, "未知", 1, 50, null, false))
                .hasMessageContaining("状态");
    }

    private void verifyCalculationsAndBatch(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var formula = new Field("average", "均价", Kind.FORMULA, false, List.of(), null, "", List.of(), null,
                new Formula("price", Arithmetic.DIVIDE, "count"));
        var module = new Module("quotes", "报价", List.of(
                new Field("price", "总价", Kind.NUMBER, true, List.of(), null),
                new Field("count", "数量", Kind.NUMBER, true, List.of(), null), formula),
                List.of("草稿", "生效"), List.of(new Action("确认", "草稿", "生效", "*",
                new Rule("average", Operator.GE, "0.333333"))), "*", "*", Scope.ALL);
        var id = store.save(admin, new Save(null, 0, new Definition(1, "询价", List.of(module))), true).id();
        var one = create(Map.of("price", "1", "count", "3"));
        var bad = create(Map.of("price", "100", "count", "0"));
        assertThatThrownBy(() -> runtime.batch(worker, id, "quotes", List.of(one, bad))).hasMessageContaining("第 2 行");
        assertThat(runtime.list(worker, id, "quotes", 1)).isEmpty();
        var batch = List.of(one, create(Map.of("price", "1", "count", "6")));
        var saved = runtime.batch(worker, id, "quotes", batch);
        assertThat(runtime.batch(worker, id, "quotes", batch)).isEqualTo(saved);
        assertThat(saved.getFirst().values()).containsEntry("average", "0.333333");
        assertThat(saved.getFirst().actions()).containsExactly("确认");
        assertThat(saved.getLast().values()).containsEntry("average", "0.166667");
        assertThat(saved.getLast().actions()).isEmpty();
        assertThatThrownBy(() -> runtime.execute(worker, id, "quotes",
                create(Map.of("price", "1", "count", "6", "average", "3")))).hasMessageContaining("公式");
    }

    private Definition extension(String threshold, Hit hit) {
        var rules = new DecisionTable(hit, List.of(
                new Branch(List.of(new Rule("count", Operator.EQ, "1"), new Rule("days", Operator.GE, "1"),
                        new Rule("days", Operator.LE, threshold)), "直接办理"),
                new Branch(List.of(new Rule("days", Operator.GE, "1")), "主管审批")), "不允许");
        var route = new Field("route", "办理方式", Kind.DECISION, false, List.of(), null, "", List.of(), null, null, null, rules);
        var module = new Module("extension", "延期申请", List.of(
                new Field("count", "次数", Kind.NUMBER, true, List.of(), null),
                new Field("days", "天数", Kind.NUMBER, true, List.of(), null), route),
                List.of("申请", "审批中", "已办理"), List.of(
                new Action("直接延期", "申请", "已办理", "*", new Rule("route", Operator.EQ, "直接办理")),
                new Action("送审", "申请", "审批中", "*", new Rule("route", Operator.EQ, "主管审批"),
                        null, new Approval("已办理", List.of(new Step("主管", false, null))))),
                "*", "*", Scope.ALL);
        return new Definition(1, "延期规则", List.of(module));
    }

    private void verifyDecisions(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var original = extension("7", Hit.FIRST);
        var id = store.save(admin, new Save(null, 0, original), true).id();
        var input = Map.of("count", "1", "days", "4");
        var item = runtime.execute(worker, id, "extension", create(input));
        assertThat(item.actions()).containsExactly("直接延期");
        assertThat(runtime.execute(worker, id, "extension", create(Map.of("count", "1", "days", "3"))).actions())
                .containsExactly("直接延期");
        for (var other : List.of(Map.of("count", "1", "days", "8"), Map.of("count", "2", "days", "1"))) {
            assertThat(runtime.execute(worker, id, "extension", create(other)).actions()).containsExactly("送审");
        }
        assertThat(runtime.execute(worker, id, "extension", create(Map.of("count", "2", "days", "0"))).actions()).isEmpty();
        assertThatThrownBy(() -> runtime.execute(worker, id, "extension",
                create(Map.of("count", "2", "days", "8", "route", "直接办理")))).hasMessageContaining("判断结果");
        var next = extension("3", Hit.FIRST);
        var trial = store.compare(admin, new Platform.Trial(id, 1, next, "extension", "申请", worker.role(), input));
        assertThat(trial.published()).contains("办理方式：直接办理");
        assertThat(trial.draft()).contains("办理方式：主管审批");
        store.save(admin, new Save(id, 1, next), true);
        assertThatThrownBy(() -> runtime.execute(worker, id, "extension", new Command(UUID.randomUUID(), 2, Operation.ACTION,
                item.id(), 1, Map.of(), "直接延期"))).hasMessageContaining("重新保存");
        var revised = runtime.execute(worker, id, "extension", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                item.id(), 1, input, null));
        assertThat(revised.actions()).containsExactly("送审");
        var boundary = runtime.execute(worker, id, "extension", new Command(UUID.randomUUID(), 2, Operation.UPDATE,
                item.id(), 2, Map.of("days", "3"), null));
        assertThat(boundary.actions()).containsExactly("直接延期");
        var unique = store.save(admin, new Save(null, 0, extension("7", Hit.UNIQUE)), true).id();
        assertThatThrownBy(() -> runtime.execute(worker, unique, "extension", create(input))).hasMessageContaining("同时命中");
        assertThat(runtime.list(worker, unique, "extension", 1)).isEmpty();

        var table = new DecisionTable(Hit.FIRST, List.of(
                new Branch(List.of(new Rule("count", Operator.EQ, "1"),
                        new Rule("days", Operator.LE, "7")), "直接办理"),
                new Branch(List.of(new Rule("days", Operator.GT, "7")), "主管审批")), "不允许");
        var calendar = new WorkCalendar(2027, 2027, Set.of(1, 2, 3, 4, 5),
                Set.of(LocalDate.of(2027, 3, 8)), Set.of(), 0);
        var duration = new Field("days", "延期天数", Kind.DURATION, false, List.of(), null, "", List.of(), null,
                null, null, null, null, new DateSpan("start", "end", DayUnit.CALENDAR, false, null));
        var working = new Field("working_days", "工作日", Kind.DURATION, false, List.of(), null, "", List.of(), null,
                null, null, null, null, new DateSpan("start", "end", DayUnit.WORKDAY, false, calendar));
        var hours = new Field("hours", "日内工时", Kind.DURATION, false, List.of(), null, "", List.of(), null,
                null, null, null, null, new DateSpan("hour_start", "hour_end", DayUnit.HOUR, false, null));
        var route = new Field("route", "办理方式", Kind.DECISION, false, List.of(), null, "", List.of(), null,
                null, null, table, null, null);
        var dated = new Definition(1, "日期延期", List.of(new Module("extension", "延期申请", List.of(
                new Field("count", "次数", Kind.NUMBER, true, List.of(), null),
                new Field("start", "原到期日", Kind.DATE, true, List.of(), null),
                new Field("end", "新到期日", Kind.DATE, true, List.of(), null),
                new Field("hour_start", "开始时间", Kind.DATETIME, false, List.of(), null),
                new Field("hour_end", "结束时间", Kind.DATETIME, false, List.of(), null),
                duration, working, hours, route),
                List.of("申请", "审批中", "已办理"), List.of(
                new Action("直接延期", "申请", "已办理", "*", new Rule("route", Operator.EQ, "直接办理")),
                new Action("送审", "申请", "审批中", "*", new Rule("route", Operator.EQ, "主管审批"),
                        null, new Approval("已办理", List.of(new Step("主管", false, null))))),
                "*", "*", Scope.ALL)));
        var datedId = store.save(admin, new Save(null, 0, dated), true).id();
        var firstDates = Map.of("count", "1", "start", "2027-03-05", "end", "2027-03-09");
        var datedRow = runtime.execute(worker, datedId, "extension", create(firstDates));
        assertThat(datedRow.values()).containsEntry("days", "4").containsEntry("working_days", "1");
        assertThat(datedRow.actions()).containsExactly("直接延期");
        var changedDates = runtime.execute(worker, datedId, "extension", new Command(UUID.randomUUID(), 1,
                Operation.UPDATE, datedRow.id(), datedRow.revision(),
                Map.of("count", "1", "start", "2027-03-05", "end", "2027-03-13"), null));
        assertThat(changedDates.values()).containsEntry("days", "8").containsEntry("working_days", "4");
        assertThat(changedDates.actions()).containsExactly("送审");
        assertThatThrownBy(() -> runtime.execute(worker, datedId, "extension",
                create(Map.of("count", "1", "start", "2027-03-09", "end", "2027-03-05"))))
                .hasMessageContaining("结束日期");
        assertThatThrownBy(() -> runtime.execute(worker, datedId, "extension",
                create(java.util.stream.Stream.concat(firstDates.entrySet().stream(),
                        Map.of("days", "1").entrySet().stream())
                        .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)))))
                .hasMessageContaining("不能直接修改");
        var timed = runtime.execute(worker, datedId, "extension", create(Map.of(
                "count", "1", "start", "2027-03-05", "end", "2027-03-05",
                "hour_start", "2027-03-05T09:00", "hour_end", "2027-03-05T10:30")));
        assertThat(timed.values()).containsEntry("hours", "1.5");
        var timedSeconds = runtime.execute(worker, datedId, "extension", create(Map.of(
                "count", "1", "start", "2027-03-05", "end", "2027-03-05",
                "hour_start", "2027-03-05T09:00", "hour_end", "2027-03-05T10:00:30")));
        assertThat(timedSeconds.values()).containsEntry("hours", "1.008333");
    }

    private void verifyRecycle(Platform store, Records runtime, Platform.User admin, Platform.User worker) throws Exception {
        var timer = new Recycle(7, 30, "service", "machine", "巡检");
        var asset = new Module("asset", "资产", List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("在用"), List.of(), "*", "*", Scope.ALL, null, null, new Claim("维修员", 5, timer));
        var service = new Module("service", "维护", List.of(new Field("machine", "机器", Kind.REFERENCE, true, List.of(), "asset")),
                List.of("待检", "完成"), List.of(new Action("巡检", "待检", "完成", "维修员", null),
                        new Action("取消", "待检", "完成", "*", null)), "*", "*", Scope.ALL);
        var definition = new Definition(1, "资产巡检", List.of(asset, service));
        var id = store.save(admin, new Save(null, 0, definition), true).id();
        var rehearsals = new Rehearsals(store);
        var scenarios = new Scenarios(store, rehearsals);
        var reviews = new ReleaseReview(store, scenarios);
        var beforeRecording = reviews.prepare(admin, new Save(id, 1, definition));
        var sim = rehearsals.start(admin, definition);
        Scenarios.Summary recorded;
        try {
            var actor = sim.actor();
            var app = sim.app().id();
            var machine = rehearsals.run(admin, sim.id(), p -> {
                var records = new Records(p);
                var row = records.execute(actor, app, "asset", create(Map.of("name","模拟机器")));
                return records.execute(actor, app, "asset", decide(row, 1, Operation.CLAIM));
            });
            var advance = new Rehearsals.Advance(sim.clock(), 24 * 8);
            var after = rehearsals.advance(admin, sim.id(), actor.id(), advance);
            assertThatThrownBy(() -> rehearsals.advance(admin, sim.id(), actor.id(), advance)).hasMessageContaining("模拟时间已变化");
            rehearsals.run(admin, sim.id(), p -> {
                var records = new Records(p);
                var check = records.execute(actor, app, "service", create(Map.of("machine", machine.id().toString())));
                return records.execute(actor, app, "service", act(check, "巡检", null));
            });
            var boundary = rehearsals.advance(admin, sim.id(), actor.id(), new Rehearsals.Advance(after.clock(), 24 * 30));
            assertThat(boundary.recycled()).isZero();
            assertThat(rehearsals.advance(admin, sim.id(), actor.id(), new Rehearsals.Advance(boundary.clock(), 1)).recycled()).isOne();
            recorded = scenarios.save(admin, sim.id(), new Scenarios.Save(id, "重新计算回收期限"));
            assertThat(recorded.steps()).isEqualTo(7);
            assertThatThrownBy(() -> scenarios.save(admin, sim.id(), new Scenarios.Save(id, recorded.title()))).hasMessageContaining("同名案例");
        } finally {
            rehearsals.close(admin, sim.id());
        }
        assertThatThrownBy(() -> scenarios.list(worker, id)).isInstanceOf(ResponseStatusException.class);
        assertThat(scenarios.list(admin, id)).containsExactly(recorded);
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(beforeRecording.id(), "漏录案例", false)))
                .hasMessageContaining("案例或在途数量已变化");
        assertThat(runtime.list(admin, id, "asset", 1)).isEmpty();
        var item = runtime.execute(worker, id, "asset", create(Map.of("name", "压缩机")));
        var held = runtime.execute(worker, id, "asset", decide(item, 1, Operation.CLAIM));
        var start = java.time.OffsetDateTime.parse("2020-01-01T00:00:00Z");
        store.db.execute("update nf_claim set claimed_at=?::timestamptz where app_id=?", start, id);
        assertThat(Claims.recycle(store, start.plusDays(8))).isZero();
        assertThat(Claims.recycle(store, start.plusDays(30))).isZero();
        var ref = Map.of("machine", item.id().toString());
        var cancelled = runtime.execute(worker, id, "service", create(ref));
        runtime.execute(worker, id, "service", act(cancelled, "取消", null));
        var unrelated = runtime.execute(admin, id, "service", create(ref));
        runtime.execute(admin, id, "service", act(unrelated, "巡检", null));
        assertThat(store.db.fetchSingle("select last_activity is null from nf_claim where app_id=?", id).get(0, boolean.class)).isTrue();
        var check = runtime.execute(worker, id, "service", create(ref));
        runtime.execute(worker, id, "service", act(check, "巡检", null));
        assertThat(Claims.recycle(store)).isZero();
        var disabled = new Module("asset", "资产", asset.fields(), asset.states(), asset.actions(),
                "*", "*", Scope.ALL, null, null, new Claim("维修员", 5));
        var comparison = scenarios.compare(admin, recorded.id(), new Scenarios.Compare(id, 1,
                new Definition(1, "资产巡检", List.of(disabled, service))));
        assertThat(comparison.published()).containsExactly("7 步与录制结果一致");
        assertThat(comparison.draft()).anyMatch(line -> line.contains("自动回收 1 → 0"));
        assertThat(store.db.fetchSingle("select count(*) from nf_rehearsal").get(0, int.class)).isZero();
        var removed = new Module("service", "维护", service.fields(), service.states(),
                List.of(service.actions().getLast()), "*", "*", Scope.ALL);
        var invalid = new Definition(1, "资产巡检", List.of(disabled, removed));
        var report = reviews.prepare(admin, new Save(id, 1, new Definition(1, "资产巡检", List.of(disabled, service))));
        assertThat(report.cases().getFirst().differences()).isEqualTo(comparison.draft());
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(report.id(), "关闭回收", false)))
                .hasMessageContaining("回放差异");
        assertThat(store.versions(admin, id)).hasSize(1);
        reviews.approve(admin, new ReleaseReview.Approval(report.id(), "后续领取不再自动回收", true));
        assertThat(store.versions(admin, id).getFirst().review()).isEqualTo(report);
        store.db.execute("update nf_claim set last_activity=?::timestamptz where app_id=?", start.plusDays(2), id);
        assertThat(Claims.recycle(store, start.plusDays(32))).isZero();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var cutoff = start.plusDays(32).plusNanos(1000);
            var first = pool.submit(() -> Claims.recycle(store, cutoff));
            var second = pool.submit(() -> Claims.recycle(store, cutoff));
            assertThat(first.get() + second.get()).isOne();
        }
        assertThat(Claims.recycle(store)).isZero();
        var released = runtime.list(worker, id, "asset", 2).getFirst();
        assertThat(released.revision()).isEqualTo(held.revision()+1);
        assertThat(released.holder()).isNull();
        var audit = runtime.history(worker, id, "asset", 2, item.id()).getLast();
        assertThat(audit.login()).isEqualTo("系统");
        assertThat(audit.release()).isEqualTo(2);
        assertThat(audit.operation()).contains(worker.login(), "规则 v1");
        runtime.execute(worker, id, "asset", decide(released, 2, Operation.CLAIM));
        store.save(admin, new Save(id, 2, invalid), true);
        assertThat(Claims.recycle(store, start.plusYears(100))).isZero();
        var protectedAsset = new Module("asset", "资产", asset.fields(), asset.states(), asset.actions(),
                "*", "*", Scope.ALL, null, null, new Claim("维修员", 5, new Recycle(7, 1, "service", "machine", "巡检")));
        var secondId = store.save(admin, new Save(null, 0, new Definition(1, "保护期", List.of(protectedAsset, service))), true).id();
        var another = runtime.execute(worker, secondId, "asset", create(Map.of("name", "发电机")));
        runtime.execute(worker, secondId, "asset", decide(another, 1, Operation.CLAIM));
        store.db.execute("update nf_claim set claimed_at=?::timestamptz where app_id=?", start, secondId);
        assertThat(Claims.recycle(store, start.plusDays(7).minusNanos(1000))).isZero();
        assertThat(Claims.recycle(store, start.plusDays(7))).isOne();

        var historicalTimer = new Recycle(7, 30, "service", "machine", "巡检", RecycleBasis.ACTIVITY);
        var historicalAsset = new Module("asset", "历史客户", asset.fields(), asset.states(), asset.actions(),
                "*", "*", Scope.ALL, null, null, new Claim("维修员", 5, historicalTimer));
        var historicalId = store.save(admin, new Save(null, 0,
                new Definition(1, "按历史活动回收", List.of(historicalAsset, service))), true).id();
        var oldCustomer = runtime.execute(worker, historicalId, "asset", create(Map.of("name", "恒达")));
        var oldFollowUp = runtime.execute(worker, historicalId, "service",
                create(Map.of("machine", oldCustomer.id().toString())));
        runtime.execute(worker, historicalId, "service", act(oldFollowUp, "巡检", null));
        store.db.execute("""
                update nf_history set occurred_at=?::timestamptz
                where app_id=? and module_id='service' and operation='巡检'
                """, start.minusDays(45), historicalId);
        var historicalHeld = runtime.execute(worker, historicalId, "asset",
                decide(oldCustomer, 1, Operation.CLAIM));
        assertThat(historicalHeld.holder().review()).isFalse();
        assertThat(store.db.fetchSingle(
                "select last_activity from nf_claim where app_id=?",
                historicalId).get(0, java.time.OffsetDateTime.class)).isEqualTo(start.minusDays(45));
        store.db.execute("update nf_claim set claimed_at=?::timestamptz where app_id=?", start, historicalId);
        assertThat(Claims.recycle(store, start.plusDays(7).minusNanos(1000))).isZero();
        assertThat(Claims.recycle(store, start.plusDays(8))).isOne();

        var defaultId = store.save(admin, new Save(null, 0, definition), true).id();
        var defaultCustomer = runtime.execute(worker, defaultId, "asset", create(Map.of("name", "同一客户")));
        var defaultFollowUp = runtime.execute(worker, defaultId, "service",
                create(Map.of("machine", defaultCustomer.id().toString())));
        runtime.execute(worker, defaultId, "service", act(defaultFollowUp, "巡检", null));
        store.db.execute("""
                update nf_history set occurred_at=?::timestamptz
                where app_id=? and module_id='service' and operation='巡检'
                """, start.minusDays(45), defaultId);
        runtime.execute(worker, defaultId, "asset", decide(defaultCustomer, 1, Operation.CLAIM));
        store.db.execute("update nf_claim set claimed_at=?::timestamptz where app_id=?", start, defaultId);
        assertThat(Claims.recycle(store, start.plusDays(8))).isZero();
        assertThat(Claims.recycle(store, start.plusDays(30))).isZero();
        assertThat(Claims.recycle(store, start.plusDays(31))).isOne();

        var comparisonId = store.save(admin, new Save(null, 0, definition), true).id();
        var historySim = rehearsals.start(admin, definition);
        Scenarios.Summary historyCase;
        try {
            var actor = historySim.actor();
            var app = historySim.app().id();
            rehearsals.run(admin, historySim.id(), p -> {
                var records = new Records(p);
                var customer = records.execute(actor, app, "asset", create(Map.of("name", "彩排客户")));
                var visit = records.execute(actor, app, "service",
                        create(Map.of("machine", customer.id().toString())));
                return records.execute(actor, app, "service", act(visit, "巡检", null));
            });
            var old = rehearsals.advance(admin, historySim.id(), actor.id(),
                    new Rehearsals.Advance(historySim.clock(), 24 * 45));
            rehearsals.run(admin, historySim.id(), p -> {
                var records = new Records(p);
                var customer = records.list(actor, app, "asset", 1).getFirst();
                return records.execute(actor, app, "asset", decide(customer, 1, Operation.CLAIM));
            });
            assertThat(rehearsals.advance(admin, historySim.id(), actor.id(),
                    new Rehearsals.Advance(old.clock(), 24 * 8)).recycled()).isZero();
            historyCase = scenarios.save(admin, historySim.id(), new Scenarios.Save(comparisonId, "历史活动回收差异"));
        } finally {
            rehearsals.close(admin, historySim.id());
        }
        var activityComparison = scenarios.compare(admin, historyCase.id(),
                new Scenarios.Compare(comparisonId, 1,
                        new Definition(1, "资产巡检", List.of(historicalAsset, service))));
        assertThat(activityComparison.published()).containsExactly("6 步与录制结果一致");
        assertThat(activityComparison.draft()).anyMatch(line -> line.contains("自动回收 0 → 1"));

        var noHistory = runtime.execute(worker, historicalId, "asset", create(Map.of("name", "待核实")));
        var review = runtime.execute(worker, historicalId, "asset", decide(noHistory, 1, Operation.CLAIM));
        assertThat(review.holder().review()).isTrue();
        store.db.execute("""
                update nf_claim set claimed_at=?::timestamptz
                where app_id=? and record_id=?
                """, start, historicalId, noHistory.id());
        assertThat(Claims.recycle(store, start.plusYears(100))).isZero();
        assertThat(runtime.list(worker, historicalId, "asset", 1)).filteredOn(row -> row.id().equals(noHistory.id()))
                .singleElement().extracting(row -> row.holder().review()).isEqualTo(true);
    }

    private void verifyNotifications(Platform store, Platform.User admin, Platform.User worker, Platform.User other) throws Exception {
        var db = store.db;
        assertThat(Notifications.unread(store, worker)).isEmpty();
        int total = db.fetchSingle("select count(*) from nf_outbox").get(0, int.class);
        var failed = db.fetchSingle("select id from nf_outbox where recipient=? and subject='申请已退回'", worker.id())
                .get(0, UUID.class);
        assertThatThrownBy(() -> Notifications.health(db, worker)).isInstanceOf(ResponseStatusException.class);
        db.execute("update nf_outbox set next_attempt=current_timestamp - interval '2 minutes' where id=?", failed);
        assertThat(Notifications.health(db, admin).overdue()).isPositive();
        db.query("alter table nf_notice add constraint simulate_failure check (id <> {0})",
                org.jooq.impl.DSL.inline(failed)).execute();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> Notifications.dispatch(db));
            var second = pool.submit(() -> Notifications.dispatch(db));
            assertThat(first.get() + second.get()).isEqualTo(total);
        }
        assertThat(Notifications.dispatch(db)).isZero();
        assertThat(db.fetchSingle("select count(*) from nf_notice").get(0, int.class)).isEqualTo(total - 1);
        var unread = Notifications.unread(store, worker);
        assertThat(unread).extracting(Notifications.Notice::subject)
                .contains("领取已自动回收", "收到审批任务 · 第 2 步", "申请已通过").doesNotContain("申请已退回");
        var assignment = unread.stream().filter(n -> n.subject().contains("审批任务")).findFirst().orElseThrow();
        var switched = new Platform.User(worker.id(), worker.login(), "二部", "其他", false);
        assertThat(Notifications.unread(store, switched)).extracting(Notifications.Notice::subject)
                .doesNotContain(assignment.subject(), "申请已通过");
        assertThatThrownBy(() -> Notifications.read(store, other, assignment.id())).hasMessageContaining("不可见");
        Notifications.read(store, worker, assignment.id());
        assertThat(Notifications.unread(store, worker)).doesNotContain(assignment);
        assertThat(Notifications.failures(db, admin)).isEmpty();
        for (int i = 1; i < 5; i++) {
            assertThat(db.fetchSingle("""
                    select next_attempt > current_timestamp and attempts=? from nf_outbox where id=?
                    """, i, failed).get(0, boolean.class)).isTrue();
            db.execute("update nf_outbox set next_attempt=current_timestamp where id=?", failed);
            assertThat(Notifications.dispatch(db)).isOne();
        }
        assertThat(Notifications.failures(db, admin)).singleElement().satisfies(f -> {
            assertThat(f.id()).isEqualTo(failed);
            assertThat(f.attempts()).isEqualTo(5);
        });
        assertThat(Notifications.health(db, admin)).isEqualTo(new Notifications.Health(1, 0, 0, 0));
        assertThatThrownBy(() -> Notifications.retry(db, worker, failed)).isInstanceOf(ResponseStatusException.class);
        db.execute("alter table nf_notice drop constraint simulate_failure");
        Notifications.retry(db, admin, failed);
        assertThat(Notifications.dispatch(db)).isOne();
        assertThat(Notifications.failures(db, admin)).isEmpty();
        assertThat(Notifications.health(db, admin).failed()).isZero();
        assertThat(Notifications.unread(store, worker)).extracting(Notifications.Notice::id).containsOnlyOnce(failed);
    }

    private void verifyRehearsal(Platform store, Platform.User admin, Platform.User worker, UUID live) {
        var rehearsals = new Rehearsals(store);
        var count = store.apps(admin, false).size();
        var messages = store.db.fetchSingle("select count(*) from nf_outbox").get(0, int.class);
        assertThatThrownBy(() -> rehearsals.start(worker, approval("5000"))).isInstanceOf(ResponseStatusException.class);
        var session = rehearsals.start(admin, approval("5000"));
        var id = session.id();
        try {
            var manager = rehearsals.add(admin, id, new Rehearsals.Member("模拟主管", "模拟部门", "主管"));
            assertThat(manager.members()).hasSize(2);
            assertThatThrownBy(() -> rehearsals.as(worker, id, manager.actor().id())).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> rehearsals.run(admin, id, p -> new Records(p).list(session.actor(), live, "job", 2)))
                    .isInstanceOf(ResponseStatusException.class);
            UUID app = session.app().id();
            var submitted = rehearsals.run(admin, id, p -> {
                var runtime = new Records(p);
                var row = runtime.execute(session.actor(), app, "order", create(Map.of("cost", "4000")));
                return runtime.execute(session.actor(), app, "order", act(row, "送审", null));
            });
            assertThat(rehearsals.as(admin, id, manager.actor().id()).messages()).isOne();
            var done = rehearsals.run(admin, id, p -> new Records(p).execute(manager.actor(), app,
                    "order", decide(submitted, 1, Operation.APPROVE)));
            assertThat(done.state()).isEqualTo("已批准");
            assertThat(store.apps(admin, false)).hasSize(count);
            assertThat(store.db.fetchSingle("select count(*) from nf_outbox").get(0, int.class)).isEqualTo(messages);
            assertThatThrownBy(() -> new Records(store).list(admin, app, "order", 1)).isInstanceOf(ResponseStatusException.class);
            store.db.execute("update nf_rehearsal set expires_at=current_timestamp where id=?", id);
            assertThatThrownBy(() -> rehearsals.as(admin, id, manager.actor().id())).isInstanceOf(ResponseStatusException.class);
            rehearsals.expire();
            assertThat(store.db.fetchSingle("select to_regnamespace(?) is null", "sim_" + id.toString().replace("-", ""))
                    .get(0, boolean.class)).isTrue();
        } finally {
            rehearsals.close(admin, id);
        }

        var required = new Definition(1, "失败案例", List.of(new Module("item", "资料",
                List.of(new Field("name", "名称", Kind.TEXT, true, List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.ALL)));
        var caseApp = store.save(admin, new Save(null, 0, required), true).id();
        var failureSim = rehearsals.start(admin, required);
        Scenarios.Summary failureCase;
        try {
            var app = failureSim.app().id();
            var rejected = create(Map.of());
            var error = catchThrowable(() -> rehearsals.run(admin, failureSim.id(),
                    p -> new Records(p).execute(failureSim.actor(), app, "item", rejected)));
            assertThat(error).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("必须填写");
            rehearsals.failure(admin, failureSim.id(), failureSim.actor().id(), "item", rejected, error.getMessage());
            failureCase = new Scenarios(store, rehearsals).save(admin, failureSim.id(),
                    new Scenarios.Save(caseApp, "拒绝路径"));
        } finally {
            rehearsals.close(admin, failureSim.id());
        }
        var scenarios = new Scenarios(store, rehearsals);
        var same = scenarios.compare(admin, failureCase.id(),
                new Scenarios.Compare(caseApp, 1, required));
        assertThat(same.draft()).containsExactly(failureCase.steps() + " 步与录制结果一致");
        var optional = new Definition(1, "失败案例", List.of(new Module("item", "资料",
                List.of(new Field("name", "名称", Kind.TEXT, false, List.of(), null)),
                List.of("登记"), List.of(), "*", "*", Scope.ALL)));
        assertThat(scenarios.compare(admin, failureCase.id(),
                new Scenarios.Compare(caseApp, 1, optional)).draft())
                .anyMatch(line -> line.contains("原预期拒绝，但现在成功"));
        var packages = new AppPackages(store, scenarios);
        var bundle = packages.export(admin, caseApp, 1);
        var before = store.apps(admin, true).size();
        assertThatThrownBy(() -> packages.export(worker, caseApp, 1)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> packages.install(worker, bundle)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> packages.install(admin, new AppPackages.Bundle(2, UUID.randomUUID(), required, List.of())))
                .hasMessageContaining("版本 1");
        assertThatThrownBy(() -> packages.install(admin, new AppPackages.Bundle(1, UUID.randomUUID(), optional, bundle.cases())))
                .hasMessageContaining("原预期拒绝，但现在成功");
        var noReviewer = new Definition(1, required.name(), required.modules(), "", List.of(), List.of(), "不存在的账号");
        assertThatThrownBy(() -> packages.install(admin, new AppPackages.Bundle(1, UUID.randomUUID(), noReviewer, List.of())))
                .hasMessageContaining("发布复核人");
        assertThat(store.apps(admin, true)).hasSize(before);
        var copy = packages.install(admin, bundle);
        assertThat(copy.active()).isZero();
        assertThat(copy.id()).isNotEqualTo(caseApp);
        assertThat(copy.definition()).isEqualTo(required);
        assertThat(scenarios.list(admin, copy.id())).extracting(Scenarios.Summary::title).containsExactly("拒绝路径");
        assertThatThrownBy(() -> packages.install(admin, bundle)).hasMessageContaining("已安装");
        assertThat(store.apps(admin, true)).hasSize(before + 1);

        var role = new Platform.Identity("一部", "安装专岗");
        var dependent = new Definition(1, "外部应用", List.of(new Module("item", "资料",
                required.module("item").fields(), List.of("登记"), List.of(), "*", role.role(), Scope.ALL)));
        var incoming = new AppPackages.Bundle(1, UUID.randomUUID(), dependent, List.of());
        assertThatThrownBy(() -> packages.install(admin, incoming)).hasMessageContaining("安装专岗");
        store.membership(admin, new Platform.Membership(worker.id(), role, false));
        var draft = packages.install(admin, incoming);
        var reviews = new ReleaseReview(store, scenarios);
        var review = reviews.prepare(admin, new Save(draft.id(), draft.revision(), dependent));
        store.membership(admin, new Platform.Membership(worker.id(), role, true));
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(review.id(), "验证岗位", false)))
                .hasMessageContaining("安装专岗");
        assertThat(store.versions(admin, draft.id())).isEmpty();
    }

    private void verifyRehearsalDetails(Platform store, Platform.User admin) {
        var detail = new Field("lines", "项目", Kind.DETAIL, true, List.of(), null, "",
                List.of(new Field("amount", "数量", Kind.NUMBER, true, List.of(), null)), "amount");
        var module = new Module("sheet", "明细单", List.of(detail), List.of("草稿"), List.of(),
                "*", "*", Scope.ALL);
        var definition = new Definition(1, "明细回放", List.of(module));
        var app = store.save(admin, new Save(null, 0, definition), true).id();
        var rehearsals = new Rehearsals(store);
        var scenarios = new Scenarios(store, rehearsals);
        var session = rehearsals.start(admin, definition);
        Scenarios.Summary recorded;
        try {
            rehearsals.run(admin, session.id(), isolated -> {
                var runtime = new Records(isolated);
                var actor = session.actor();
                var row = runtime.execute(actor, session.app().id(), "sheet",
                        new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0, Map.of(), null,
                                Map.of("lines", List.of(Map.of("amount", "1")))));
                runtime.execute(actor, session.app().id(), "sheet",
                        new Command(UUID.randomUUID(), 1, Operation.UPDATE, row.id(), row.revision(), Map.of(), null,
                                Map.of("lines", List.of(Map.of(DetailLines.ID,
                                        row.details().get("lines").getFirst().get(DetailLines.ID), "amount", "2")))));
                return null;
            });
            recorded = scenarios.save(admin, session.id(), new Scenarios.Save(app, "明细行身份回放"));
        } finally {
            rehearsals.close(admin, session.id());
        }
        assertThat(scenarios.compare(admin, recorded.id(),
                new Scenarios.Compare(app, 1, definition)).draft()).containsExactly("2 步与录制结果一致");
        var packages = new AppPackages(store, scenarios);
        var bundle = packages.export(admin, app, 1);
        var copy = packages.install(admin, store.mapper.readValue(store.mapper.writeValueAsBytes(bundle), AppPackages.Bundle.class));
        var replay = scenarios.list(admin, copy.id()).getFirst();
        assertThat(scenarios.compare(admin, replay.id(), new Scenarios.Compare(copy.id(), 0, definition)).draft())
                .containsExactly("2 步与录制结果一致");
        var scenario = bundle.cases().getFirst().scenario();
        var orphan = new Scenarios.Scenario(scenario.start(), List.of(scenario.steps().getLast()), scenario.notices());
        assertThatThrownBy(() -> packages.install(admin, new AppPackages.Bundle(1, UUID.randomUUID(), definition,
                List.of(new AppPackages.Example("缺少原单", orphan))))).hasMessageContaining("案例格式不完整：缺少原单");
    }

    private Module stockDocument(String key, String title, String prefix, Direction direction) {
        var columns = List.of(
                new Field("item", "物品", Kind.REFERENCE, true, List.of(), "goods"),
                new Field("spec", "规格", Kind.TEXT, false, List.of(), null, "", List.of(), null, null, null, null,
                        null, null, new Carry("item", "spec", false), null),
                new Field("price", "单价", Kind.NUMBER, false, List.of(), null, "", List.of(), null, null, null,
                        null, null, null, new Carry("item", "price", true), null),
                new Field("qty", "数量", Kind.NUMBER, true, List.of(), null),
                new Field("amount", "金额", Kind.FORMULA, false, List.of(), null, "", List.of(), null,
                        new Formula("qty", Arithmetic.MULTIPLY, "price")));
        return new Module(key, title, List.of(
                new Field("code", "单号", Kind.TEXT, false, List.of(), null, "", List.of(), null, null, null, null,
                        null, null, null, new Numbering(prefix)),
                new Field("lines", "明细", Kind.DETAIL, true, List.of(), null, "", columns, "amount")),
                List.of("草稿", "已过账"), List.of(
                new Action("过账", "草稿", "已过账", "*", null, null, null, List.of(), false,
                        new StockEffect("lines", "item", "qty", "stock", direction)),
                new Action("撤销", "已过账", "草稿", "*", null, null, null, List.of(), false,
                        new StockEffect(null, null, null, null, Direction.REVERSE))),
                "*", "*", Scope.ALL);
    }

    private void verifyInventory(Platform store, Records runtime, Platform.User admin) {
        var goods = new Module("goods", "物品资料", List.of(
                new Field("title", "名称", Kind.TEXT, true, List.of(), null),
                new Field("spec", "规格", Kind.TEXT, false, List.of(), null),
                new Field("price", "参考价", Kind.NUMBER, false, List.of(), null),
                new Field("stock", "库存", Kind.NUMBER, false, List.of(), null)),
                List.of("在用"), List.of(), "*", "*", Scope.ALL);
        var definition = new Definition(1, "经销存", List.of(goods,
                stockDocument("receipt", "入库单", "RK", Direction.IN),
                stockDocument("issue", "出库单", "CK", Direction.OUT)));
        var app = store.save(admin, new Save(null, 0, definition), true).id();
        var bolt = runtime.execute(admin, app, "goods", create(Map.of("title", "螺栓", "spec", "M8", "price", "2", "stock", "5")));
        var item = bolt.id().toString();

        assertThatThrownBy(() -> runtime.execute(admin, app, "receipt", new Command(UUID.randomUUID(), 1,
                Operation.CREATE, null, 0, Map.of("code", "X"), null,
                Map.of("lines", List.of(Map.of("item", item, "qty", "1")))))).hasMessageContaining("自动编号");
        var receipt = runtime.execute(admin, app, "receipt", new Command(UUID.randomUUID(), 1, Operation.CREATE, null,
                0, Map.of(), null, Map.of("lines", List.of(
                Map.of("item", item, "qty", "3"),
                Map.of("item", item, "qty", "2", "price", "2.5", "spec", "伪造", "amount", "999")))));
        assertThat(receipt.values().get("code")).matches("RK\\d{8}-0001");
        assertThat(receipt.values().get("lines")).isEqualTo("11");
        assertThat(receipt.details().get("lines")).extracting(l -> l.get("spec"), l -> l.get("price"), l -> l.get("amount"))
                .containsExactly(tuple("M8", "2", "6"), tuple("M8", "2.5", "5"));

        var posted = runtime.execute(admin, app, "receipt", act(receipt, "过账", null));
        assertThat(runtime.list(admin, app, "goods", 1).getFirst().values()).containsEntry("stock", "10");
        assertThat(runtime.history(admin, app, "goods", 1, bolt.id())).extracting(Records.Event::operation)
                .anyMatch(o -> o.startsWith("库存 +3（入库单 RK"));
        var current = runtime.list(admin, app, "goods", 1).getFirst();
        assertThatThrownBy(() -> runtime.execute(admin, app, "goods", new Command(UUID.randomUUID(), 1,
                Operation.UPDATE, current.id(), current.revision(), Map.of("stock", "100"), null)))
                .hasMessageContaining("过账维护");

        var issue = runtime.execute(admin, app, "issue", new Command(UUID.randomUUID(), 1, Operation.CREATE, null, 0,
                Map.of(), null, Map.of("lines", List.of(Map.of("item", item, "qty", "11")))));
        assertThatThrownBy(() -> runtime.execute(admin, app, "issue", act(issue, "过账", null)))
                .hasMessageContaining("第 1 行「螺栓」库存不足");
        var fewer = runtime.execute(admin, app, "issue", new Command(UUID.randomUUID(), 1, Operation.UPDATE, issue.id(),
                issue.revision(), Map.of(), null, Map.of("lines", List.of(Map.of("item", item, "qty", "4")))));
        var shipped = runtime.execute(admin, app, "issue", act(fewer, "过账", null));
        assertThat(runtime.list(admin, app, "goods", 1).getFirst().values()).containsEntry("stock", "6");

        var reopened = runtime.execute(admin, app, "receipt", act(posted, "撤销", null));
        assertThat(runtime.list(admin, app, "goods", 1).getFirst().values()).containsEntry("stock", "1");
        runtime.execute(admin, app, "issue", act(shipped, "撤销", null));
        assertThat(runtime.list(admin, app, "goods", 1).getFirst().values()).containsEntry("stock", "5");

        var renamed = runtime.list(admin, app, "goods", 1).getFirst();
        runtime.execute(admin, app, "goods", new Command(UUID.randomUUID(), 1, Operation.UPDATE, renamed.id(),
                renamed.revision(), Map.of("spec", "M10"), null));
        var line = reopened.details().get("lines").getFirst();
        var edited = runtime.execute(admin, app, "receipt", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                reopened.id(), reopened.revision(), Map.of(), null, Map.of("lines", List.of(
                Map.of(DetailLines.ID, line.get(DetailLines.ID), "item", item, "qty", "4", "price", "2")))));
        assertThat(edited.details().get("lines").getFirst()).containsEntry("spec", "M8").containsEntry("amount", "8");

        var receiptModule = definition.module("receipt");
        var detail = receiptModule.field("lines");
        var columns = new java.util.ArrayList<>(detail.columns());
        columns.add(new Field("note", "备注", Kind.TEXT, false, List.of(), null));
        var extended = new Module("receipt", "入库单", List.of(receiptModule.field("code"),
                new Field("lines", "明细", Kind.DETAIL, true, List.of(), null, "", columns, "amount")),
                receiptModule.states(), receiptModule.actions(), "*", "*", Scope.ALL);
        var upgraded = new Definition(1, "经销存", List.of(goods, extended, definition.module("issue")));
        store.save(admin, new Save(app, 1, upgraded), true);
        assertThat(runtime.list(admin, app, "receipt", 2).getFirst().details().get("lines").getFirst())
                .containsEntry("spec", "M8");
    }

    private Definition quotes(Kind type) {
        return new Definition(1, "商机", List.of(new Module("offer", "报价",
                List.of(new Field("value", "预计金额", type, false, List.of(), null)), List.of("登记"),
                List.of(), "*", "*", Scope.ALL)));
    }

    private void verifySchemaChanges(ReleaseReview reviews, Platform store, Records runtime, Platform.User admin,
                                     Platform.User worker) {
        var price = new Field("price", "单价", Kind.NUMBER, false, List.of(), null);
        var count = new Field("qty", "数量", Kind.NUMBER, false, List.of(), null);
        var memo = new Field("memo", "备注", Kind.TEXT, false, List.of(), null);
        var order = new Module("order", "订单", List.of(price, count, memo), List.of("登记"), List.of(),
                "*", "*", Scope.ALL);
        var scrap = new Module("scrap", "废弃模块", List.of(memo), List.of("登记"), List.of(), "*", "*", Scope.ALL);
        var app = store.save(admin, new Save(null, 0, new Definition(1, "改版验证", List.of(order, scrap))), true);
        runtime.execute(worker, app.id(), "order", create(Map.of("price", "3", "qty", "4", "memo", "旧备注")));
        runtime.execute(worker, app.id(), "scrap", create(Map.of("memo", "垃圾")));

        var total = new Field("total", "金额", Kind.FORMULA, false, List.of(), null, "", List.of(), null,
                new Formula("price", Arithmetic.MULTIPLY, "qty"));
        var next = new Definition(1, "改版验证", List.of(new Module("order", "订单", List.of(price, count, total),
                List.of("登记"), List.of(), "*", "*", Scope.ALL)));
        var review = reviews.prepare(admin, new Save(app.id(), app.revision(), next));
        assertThat(review.impacts()).extracting(SchemaChange.Impact::item, SchemaChange.Impact::records)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("备注", 1),
                        org.assertj.core.groups.Tuple.tuple("计算字段", 1),
                        org.assertj.core.groups.Tuple.tuple("删除模块", 1));
        assertThatThrownBy(() -> reviews.approve(admin, new ReleaseReview.Approval(review.id(), "调整结构", true)))
                .hasMessageContaining("影响范围");
        var published = reviews.approve(admin, new ReleaseReview.Approval(review.id(), "调整结构", true, true));
        assertThat(runtime.list(worker, app.id(), "order", published.active())).singleElement()
                .satisfies(row -> assertThat(row.values()).containsEntry("total", "12").doesNotContainKey("memo"));
        assertThatThrownBy(() -> store.db.fetchCount(Records.tableFor(app.id(), scrap)))
                .isInstanceOf(org.jooq.exception.DataAccessException.class);

        var removal = store.removal(admin, app.id());
        assertThat(removal.impacts()).extracting(SchemaChange.Impact::module, SchemaChange.Impact::records)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("订单", 1));
        assertThatThrownBy(() -> store.removal(worker, app.id())).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> store.delete(admin, app.id(),
                new Platform.Removal(app.id(), "改版", removal.revision(), List.of()))).hasMessageContaining("应用名称");
        store.delete(admin, app.id(), removal);
        assertThat(store.apps(admin, true)).noneMatch(item -> item.id().equals(app.id()));
        assertThat(store.apps(worker, false)).noneMatch(item -> item.id().equals(app.id()));
        assertThatThrownBy(() -> store.db.fetchCount(Records.tableFor(app.id(), order)))
                .isInstanceOf(org.jooq.exception.DataAccessException.class);
        assertThatThrownBy(() -> store.save(admin, new Save(app.id(), removal.revision() + 1, next), false))
                .isInstanceOf(ResponseStatusException.class);
    }

    private void verifyConversion(Platform store, Records runtime, Platform.User admin, Platform.User worker) {
        var original = quotes(Kind.TEXT);
        var id = store.save(admin, new Save(null, 0, original), true).id();
        store.db.query("""
                insert into {0}(id,owner_id,department,revision,state,f_value)
                select gen_random_uuid(),{1},'一部',1,'登记',
                    case n when 1 then '约5万' when 2 then '面议' when 3 then null else n::text end
                from generate_series(1,1000) n
                """, Records.tableFor(id, original.module("offer")), org.jooq.impl.DSL.val(worker.id())).execute();
        var candidate = new Save(id, 1, quotes(Kind.NUMBER));
        assertThat(SchemaChange.plan(store.db, id, original, candidate.definition(), null).impacts())
                .extracting(SchemaChange.Impact::item, SchemaChange.Impact::effect, SchemaChange.Impact::records)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("预计金额",
                        "类型由单行文本改为数字，已有值转换，其中 2 条无法转换将清空", 999));
        assertThatThrownBy(() -> store.review(worker, candidate)).isInstanceOf(ResponseStatusException.class);
        var preview = store.review(admin, candidate);
        assertThat(preview.converted()).isEqualTo(997);
        assertThat(preview.empty()).isOne();
        assertThat(preview.issues()).extracting(Conversion.Issue::original).containsExactlyInAnyOrder("约5万", "面议");
        var consent = new Conversion.Consent(preview.id(), Map.of());
        assertThatThrownBy(() -> store.save(admin, new Save(id, 1, candidate.definition(), consent), true))
                .hasMessageContaining("逐条");
        var changed = preview.issues().getFirst().record();
        runtime.execute(worker, id, "offer", new Command(UUID.randomUUID(), 1, Operation.UPDATE,
                changed, 1, Map.of("value", "200"), null));
        assertThatThrownBy(() -> store.save(admin, new Save(id, 1, candidate.definition(), consent), true))
                .hasMessageContaining("重新预览");
        var fresh = store.review(admin, candidate);
        var fix = new Conversion.Consent(fresh.id(), Map.of(fresh.issues().getFirst().record(), "300.50"));
        store.save(admin, new Save(id, 1, candidate.definition(), fix), true);
        var rows = runtime.list(worker, id, "offer", 2);
        assertThat(rows).hasSize(1000);
        assertThat(rows.stream().filter(r -> r.values().isEmpty())).hasSize(1);
        assertThat(rows).extracting(r -> r.values().get("value")).contains("300.5", "1000");

        var dates = store.save(admin, new Save(null, 0, quotes(Kind.TEXT)), true).id();
        var dateRows = List.of(
                runtime.execute(worker, dates, "offer", create(Map.of("value", "2027-03-05"))),
                runtime.execute(worker, dates, "offer", create(Map.of("value", "三月五日"))),
                runtime.execute(worker, dates, "offer", create(Map.of())));
        var dateCandidate = new Save(dates, 1, quotes(Kind.DATE));
        // Warm the same query past the JDBC driver's server-side prepare threshold before changing its result type.
        for (int i = 0; i < 6; i++) {
            assertThat(runtime.list(worker, dates, "offer", 1)).hasSize(dateRows.size());
        }
        var datePreview = store.review(admin, dateCandidate);
        assertThat(datePreview.converted()).isOne();
        assertThat(datePreview.empty()).isOne();
        assertThat(datePreview.issues()).hasSize(1);
        store.save(admin, new Save(dates, 1, dateCandidate.definition(),
                new Conversion.Consent(datePreview.id(), Map.of(datePreview.issues().getFirst().record(), "2027-03-06"))), true);
        assertThat(runtime.list(worker, dates, "offer", 2)).extracting(row -> row.values().get("value"))
                .contains("2027-03-05", "2027-03-06", null);

        var times = store.save(admin, new Save(null, 0, quotes(Kind.TEXT)), true).id();
        runtime.execute(worker, times, "offer", create(Map.of("value", "2027-03-05T09:30")));
        var timeCandidate = new Save(times, 1, quotes(Kind.DATETIME));
        var timePreview = store.review(admin, timeCandidate);
        assertThat(timePreview.issues()).isEmpty();
        store.save(admin, new Save(times, 1, timeCandidate.definition(),
                new Conversion.Consent(timePreview.id(), Map.of())), true);
        assertThat(runtime.list(worker, times, "offer", 2).getFirst().values())
                .containsEntry("value", "2027-03-05T09:30");
    }
}
