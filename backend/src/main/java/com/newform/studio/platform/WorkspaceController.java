package com.newform.studio.platform;

import com.newform.studio.ModelDrafts;
import com.newform.studio.SettingsStore;
import com.newform.studio.platform.Platform.Account;
import com.newform.studio.platform.Platform.User;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.newform.studio.platform.Definition.require;
import static org.springframework.http.HttpStatus.*;
import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@RestController
@EnableScheduling
@RequestMapping("/api/platform")
@ConditionalOnProperty(name = "platform.enabled", matchIfMissing = true)
class WorkspaceController {
    record Session(boolean setup, User user) {}
    record Login(String login, String password) {}
    record Prompt(String text) {}
    record Preview(Definition definition, String role) {}
    record SettingChange(String key, String value) {}

    private final Platform platform;
    private final Records records;
    private final Rehearsals rehearsals;
    private final Scenarios scenarios;
    private final AppPackages packages;
    private final ReleaseReview reviews;
    private final ModelDrafts model;
    private final SettingsStore settings;
    private final JsonMapper draftMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    WorkspaceController(DataSource dataSource, JsonMapper mapper, ModelDrafts model) {
        this.platform = new Platform(dataSource, mapper);
        this.records = new Records(platform);
        this.rehearsals = new Rehearsals(platform);
        this.scenarios = new Scenarios(platform, rehearsals);
        this.packages = new AppPackages(platform, scenarios);
        this.reviews = new ReleaseReview(platform, scenarios);
        this.model = model;
        this.settings = SettingsStore.open(dataSource);
    }

    private User current(HttpSession session) {
        UUID id = (UUID) session.getAttribute("user");
        if (id == null) throw new ResponseStatusException(UNAUTHORIZED, "请先登录");
        return platform.as(id, (Platform.Identity) session.getAttribute("identity"));
    }

    @Scheduled(fixedDelay = 60000)
    void recycleClaims() {
        Claims.recycle(platform);
        Approvals.expire(platform);
    }

    @Scheduled(fixedDelay = 300000)
    void expireProposals() {
        platform.db.execute("delete from nf_proposal where expires_at<=current_timestamp");
        platform.db.execute("delete from nf_visit_proposal where expires_at<=current_timestamp");
        platform.db.execute("delete from nf_release_review where expires_at<=clock_timestamp()");
    }

    @Scheduled(fixedDelay = 5000)
    void deliverNotices() {
        Notifications.dispatch(platform.db);
    }

    @Scheduled(fixedDelay = 60000)
    void expireRehearsals() {
        rehearsals.expire();
    }

    private User signIn(User user, HttpServletRequest request) {
        AccessAudit.session(platform.db, user, AccessAudit.SessionEvent.LOGIN, request);
        request.getSession().invalidate();
        request.getSession(true).setAttribute("user", user.id());
        return user;
    }

    @GetMapping("/session")
    Session session(HttpSession session) {
        if (session.getAttribute("user") == null) return new Session(platform.empty(), null);
        try {
            return new Session(false, current(session));
        } catch (ResponseStatusException e) {
            if (e.getStatusCode() != FORBIDDEN && e.getStatusCode() != UNAUTHORIZED) throw e;
            session.invalidate();
            return new Session(false, null);
        }
    }

    @PostMapping(value = "/setup", consumes = APPLICATION_JSON_VALUE)
    User setup(@RequestBody Account account, HttpServletRequest request) {
        return signIn(platform.account(account, true), request);
    }

    @PostMapping(value = "/login", consumes = APPLICATION_JSON_VALUE)
    User login(@RequestBody Login login, HttpServletRequest request) {
        return signIn(platform.login(login.login, login.password), request);
    }

    @PostMapping(value = "/logout", consumes = APPLICATION_JSON_VALUE)
    Session logout(HttpSession session, HttpServletRequest request) {
        try {
            if (session.getAttribute("user") != null) {
                var user = current(session);
                AccessAudit.session(platform.db, user, AccessAudit.SessionEvent.LOGOUT, request);
            }
        } catch (ResponseStatusException e) {
            if (e.getStatusCode() != FORBIDDEN && e.getStatusCode() != UNAUTHORIZED) throw e;
        } finally {
            session.invalidate();
        }
        return new Session(false, null);
    }

    @GetMapping("/access-audit")
    List<AccessAudit.Event> accessAudit(HttpSession session, @ModelAttribute AccessAudit.Query query) {
        return AccessAudit.list(platform.db, current(session), query);
    }

    @GetMapping("/users")
    List<User> users(HttpSession session) {
        return platform.users(current(session));
    }

    @PostMapping(value = "/users", consumes = APPLICATION_JSON_VALUE)
    User createUser(HttpSession session, @RequestBody Account account) {
        return platform.account(account, false, current(session));
    }

    @GetMapping("/identities")
    List<Platform.Identity> identities(HttpSession session, @RequestParam(required = false) UUID member) {
        var user = current(session);
        if (member != null) user.requireAdmin();
        return platform.identities(member == null ? user.id() : member);
    }

    @PostMapping(value = "/identities", consumes = APPLICATION_JSON_VALUE)
    List<Platform.Identity> membership(HttpSession session, @RequestBody Platform.Membership change) {
        return platform.membership(current(session), change);
    }

    @GetMapping("/delegations")
    List<Platform.Delegation> delegations(HttpSession session, @RequestParam String principal) {
        return platform.delegations(current(session), principal);
    }

    @PostMapping(value = "/delegations", consumes = APPLICATION_JSON_VALUE)
    List<Platform.Delegation> delegation(HttpSession session, @RequestBody Platform.DelegationChange change) {
        return platform.delegation(current(session), change);
    }

    @PostMapping(value = "/switch", consumes = APPLICATION_JSON_VALUE)
    User switchIdentity(HttpSession session, @RequestBody Platform.Identity identity, HttpServletRequest request) {
        var selected = platform.as(current(session).id(), identity);
        AccessAudit.session(platform.db, selected, AccessAudit.SessionEvent.SWITCH, request);
        session.setAttribute("identity", identity);
        return selected;
    }

    @GetMapping("/inbox")
    List<Records.Todo> inbox(HttpSession session) {
        return records.inbox(current(session));
    }

    @GetMapping("/notices")
    List<Notifications.Notice> notices(HttpSession session) {
        return Notifications.unread(platform, current(session));
    }

    @PostMapping(value = "/notices/{id}/read", consumes = APPLICATION_JSON_VALUE)
    List<Notifications.Notice> readNotice(HttpSession session, @PathVariable UUID id) {
        var user = current(session);
        Notifications.read(platform, user, id);
        return Notifications.unread(platform, user);
    }

    @GetMapping("/notices/failed")
    List<Notifications.Failure> failures(HttpSession session) {
        return Notifications.failures(platform.db, current(session));
    }

    @GetMapping("/notices/health")
    Notifications.Health health(HttpSession session) {
        return Notifications.health(platform.db, current(session));
    }

    @PostMapping(value = "/notices/{id}/retry", consumes = APPLICATION_JSON_VALUE)
    List<Notifications.Failure> retryNotice(HttpSession session, @PathVariable UUID id) {
        var user = current(session);
        Notifications.retry(platform.db, user, id);
        return Notifications.failures(platform.db, user);
    }

    @GetMapping("/apps")
    List<Platform.App> apps(HttpSession session, @RequestParam(defaultValue = "false") boolean design) {
        return platform.apps(current(session), design);
    }

    @GetMapping("/versions/{app}")
    List<Platform.Version> versions(HttpSession session, @PathVariable UUID app) {
        return platform.versions(current(session), app);
    }

    @GetMapping("/packages/{app}")
    AppPackages.Bundle exportPackage(HttpSession session, @PathVariable UUID app, @RequestParam int revision) {
        return packages.export(current(session), app, revision);
    }

    @PostMapping(value = "/packages", consumes = APPLICATION_JSON_VALUE)
    Platform.App installPackage(HttpSession session, @RequestBody AppPackages.Bundle bundle) {
        return packages.install(current(session), bundle);
    }

    @PostMapping(value = "/apps", consumes = APPLICATION_JSON_VALUE)
    Platform.App save(HttpSession session, @RequestBody Platform.Save save, @RequestParam(defaultValue = "false") boolean publish) {
        var user = current(session);
        require(!publish, "请先审阅发布内容，再确认发布");
        return platform.save(user, save, false);
    }

    @GetMapping("/apps/{app}/removal")
    Platform.Removal removal(HttpSession session, @PathVariable UUID app) {
        return platform.removal(current(session), app);
    }

    @PostMapping(value = "/apps/{app}/delete", consumes = APPLICATION_JSON_VALUE)
    Map<String, Boolean> deleteApp(HttpSession session, @PathVariable UUID app, @RequestBody Platform.Removal request) {
        platform.delete(current(session), app, request);
        return Map.of("deleted", true);
    }

    @PostMapping(value = "/release-reviews", consumes = APPLICATION_JSON_VALUE)
    ReleaseReview.Report prepare(HttpSession session, @RequestBody Platform.Save candidate) {
        return reviews.prepare(current(session), candidate);
    }

    @PostMapping(value = "/release-reviews/{id}/signoff", consumes = APPLICATION_JSON_VALUE)
    ReleaseReview.Signoff requestSignoff(HttpSession session, @PathVariable UUID id, @RequestBody ReleaseReview.Request request) {
        return reviews.request(current(session), id, request);
    }

    @GetMapping("/release-reviews/{id}/signoff")
    ReleaseReview.Signoff signoff(HttpSession session, @PathVariable UUID id) {
        return reviews.status(current(session), id);
    }

    @PostMapping(value = "/release-reviews/{id}/cancel", consumes = APPLICATION_JSON_VALUE)
    Map<String, Boolean> cancelReview(HttpSession session, @PathVariable UUID id) {
        reviews.cancel(current(session), id);
        return Map.of("closed", true);
    }

    @GetMapping("/release-signoffs")
    List<ReleaseReview.Assignment> signoffs(HttpSession session) {
        return reviews.assignments(current(session));
    }

    @PostMapping(value = "/release-signoffs/{id}", consumes = APPLICATION_JSON_VALUE)
    List<ReleaseReview.Assignment> decideSignoff(HttpSession session, @PathVariable UUID id,
                                                @RequestBody ReleaseReview.Verdict verdict) {
        var user = current(session);
        reviews.decide(user, id, verdict);
        return reviews.assignments(user);
    }

    @PostMapping(value = "/releases", consumes = APPLICATION_JSON_VALUE)
    Platform.App approve(HttpSession session, @RequestBody ReleaseReview.Approval approval) {
        return reviews.approve(current(session), approval);
    }

    @PostMapping(value = "/conversion", consumes = APPLICATION_JSON_VALUE)
    Conversion.Preview conversion(HttpSession session, @RequestBody Platform.Save save) {
        return platform.review(current(session), save);
    }

    @GetMapping("/extensions")
    Extensions.Info extensions(HttpSession session) {
        current(session);
        return Extensions.info();
    }

    @GetMapping("/settings")
    List<SettingsStore.Entry> settings(HttpSession session) {
        current(session).requireAdmin();
        return settings.list();
    }

    @PostMapping(value = "/settings", consumes = APPLICATION_JSON_VALUE)
    List<SettingsStore.Entry> saveSetting(HttpSession session, @RequestBody SettingChange change) {
        var user = current(session);
        user.requireAdmin();
        require(change != null && change.key != null && change.key.trim().matches("[a-zA-Z0-9._-]{1,100}"),
                "设置键只能包含字母、数字、点、下划线和短横线，最多 100 个字符");
        require(change.value != null && change.value.length() <= 10000, "设置值不能为空，最多 10000 个字符");
        settings.put(change.key.trim(), change.value, user.id());
        return settings.list();
    }

    @PostMapping(value = "/settings/delete", consumes = APPLICATION_JSON_VALUE)
    List<SettingsStore.Entry> deleteSetting(HttpSession session, @RequestBody SettingChange change) {
        current(session).requireAdmin();
        require(change != null && change.key != null && !change.key.isBlank(), "请选择要删除的设置项");
        settings.delete(change.key.trim());
        return settings.list();
    }

    @GetMapping("/model-settings")
    ModelDrafts.Status modelSettings(HttpSession session) {
        current(session).requireAdmin();
        return model.status();
    }

    @PostMapping(value = {"/model-settings", "/model-settings/deepseek"}, consumes = APPLICATION_JSON_VALUE)
    ModelDrafts.Status activateModel(HttpSession session, @RequestBody ModelDrafts.Settings settings) {
        var user = current(session);
        user.requireAdmin();
        return model.activate(user.id(), settings);
    }

    @PostMapping(value = "/model-settings/test", consumes = APPLICATION_JSON_VALUE)
    ModelDrafts.Status testModel(HttpSession session) {
        current(session).requireAdmin();
        return model.test();
    }

    @PostMapping(value = "/model-settings/restore", consumes = APPLICATION_JSON_VALUE)
    ModelDrafts.Status restoreModel(HttpSession session) {
        current(session).requireAdmin();
        return model.restore();
    }

    @PostMapping(value = "/pattern-suggestions", consumes = APPLICATION_JSON_VALUE)
    PatternSuggestion suggest(HttpSession session, @RequestBody Prompt prompt) {
        return modelProposal(current(session), prompt, "模式推荐", () -> suggestPattern(prompt));
    }

    private <T> T modelProposal(User user, Prompt prompt, String purpose, Supplier<T> generate) {
        user.requireAdmin();
        require(prompt.text != null && !prompt.text.isBlank() && prompt.text.length() <= 4000, "请填写 1 至 4000 字需求");
        var trace = UUID.randomUUID();
        AccessAudit.design(platform.db, user, AccessAudit.Design.MODEL, trace, purpose + " · 发起请求");
        long start = System.nanoTime();
        String outcome = "未完成";
        try {
            var result = generate.get();
            outcome = "提议通过校验，尚未人工确认";
            return result;
        } catch (ResponseStatusException e) {
            outcome = "失败 · HTTP " + e.getStatusCode().value();
            throw e;
        } finally {
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            AccessAudit.design(platform.db, user, AccessAudit.Design.MODEL, trace, purpose + " · " + outcome + " · " + elapsed + " ms");
        }
    }

    private PatternSuggestion suggestPattern(Prompt prompt) {
        var output = model.propose(PatternSuggestion.PROMPT, prompt.text);
        try {
            return PatternSuggestion.read(platform.mapper, output, prompt.text);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new ResponseStatusException(BAD_GATEWAY, "模型未返回可核对的模式建议，请检查原文或手动选择模式。");
        }
    }

    @PostMapping(value = "/assist", consumes = APPLICATION_JSON_VALUE)
    ResponseBodyEmitter assist(HttpSession session, @RequestBody DesignChat.Request request, HttpServletResponse response) {
        var user = current(session);
        user.requireAdmin();
        DesignChat.check(request);
        var release = released(request.app());
        var emitter = new ResponseBodyEmitter(Duration.ofMinutes(30).toMillis());
        var closed = new AtomicBoolean();
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));
        emitter.onCompletion(() -> closed.set(true));
        // 响应头在首个事件之前就会提交，类型必须提前声明
        response.setContentType(MediaType.APPLICATION_NDJSON_VALUE);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        Consumer<Map<String, Object>> sink = event -> {
            if (closed.get()) throw new UncheckedIOException(new IOException("客户端已断开"));
            try {
                emitter.send((platform.mapper.writeValueAsString(event) + "\n").getBytes(StandardCharsets.UTF_8),
                        MediaType.APPLICATION_NDJSON);
            } catch (IOException e) {
                closed.set(true);
                throw new UncheckedIOException(e);
            } catch (IllegalStateException e) {
                closed.set(true);
                throw new UncheckedIOException(new IOException(e));
            }
        };
        Thread.startVirtualThread(() -> {
            try {
                assist(user, request, release, sink);
            } finally {
                emitter.complete();
            }
        });
        return emitter;
    }

    record Released(Definition definition, int version) {}

    private Released released(UUID app) {
        if (app == null) return new Released(null, 0);
        var row = platform.db.fetchOne("select active from nf_app where id=? and deleted_at is null", app);
        if (row == null) throw new ResponseStatusException(NOT_FOUND, "应用不存在");
        int active = row.get(0, Integer.class);
        return new Released(active > 0 ? platform.release(platform.db, app, active) : null, active);
    }

    void assist(User user, DesignChat.Request request, Released release, Consumer<Map<String, Object>> sink) {
        var chat = new DesignChat(draftMapper, request, release.definition, release.version, model::converse, sink);
        var trace = UUID.randomUUID();
        AccessAudit.design(platform.db, user, AccessAudit.Design.MODEL, trace, "设计助手 · 发起请求");
        long start = System.nanoTime();
        String outcome = "未完成";
        try {
            outcome = switch (chat.run()) {
                case CHANGED -> "提议通过校验，尚未人工确认";
                case REPLIED -> "仅回复，未改动定义";
                case INVALID -> "提议未通过校验";
            };
        } catch (ResponseStatusException e) {
            outcome = "失败 · HTTP " + e.getStatusCode().value();
            report(sink, e.getReason());
        } catch (UncheckedIOException e) {
            outcome = "已中止";
        } catch (RuntimeException e) {
            outcome = "失败";
            LoggerFactory.getLogger(WorkspaceController.class).warn("design assistant failed", e);
            report(sink, "起草失败，请稍后重试");
        } finally {
            long elapsed = (System.nanoTime() - start) / 1_000_000;
            AccessAudit.design(platform.db, user, AccessAudit.Design.MODEL, trace, "设计助手 · " + outcome + " · " + elapsed + " ms");
        }
    }

    private static void report(Consumer<Map<String, Object>> sink, String message) {
        try {
            sink.accept(Map.of("type", "error", "message", message == null ? "起草失败，请稍后重试" : message));
        } catch (UncheckedIOException ignored) {
            // 用户已离开
        }
    }

    @PostMapping(value = "/check", consumes = APPLICATION_JSON_VALUE)
    Definition check(HttpSession session, @RequestBody Definition definition) {
        current(session).requireAdmin();
        definition.validate();
        return definition;
    }

    @PostMapping(value = "/preview", consumes = APPLICATION_JSON_VALUE)
    Definition preview(HttpSession session, @RequestBody Preview input) {
        var admin = current(session);
        admin.requireAdmin();
        require(input.definition != null, "缺少待预览的应用");
        input.definition.validate();
        Definition.checkLabel(input.role);
        require(!input.role.equals("*"), "请输入具体岗位");
        return input.definition.project(new User(admin.id(), admin.login(), admin.department(), input.role, false));
    }

    @PostMapping(value = "/compare", consumes = APPLICATION_JSON_VALUE)
    Platform.Comparison compare(HttpSession session, @RequestBody Platform.Trial trial) {
        return platform.compare(current(session), trial);
    }

    @PostMapping(value = "/rehearsals", consumes = APPLICATION_JSON_VALUE)
    Rehearsals.Session rehearse(HttpSession session, @RequestBody Definition definition) {
        return rehearsals.start(current(session), definition);
    }

    @PostMapping(value = "/rehearsals/{sandbox}/members", consumes = APPLICATION_JSON_VALUE)
    Rehearsals.Session addActor(HttpSession session, @PathVariable UUID sandbox, @RequestBody Rehearsals.Member member) {
        return rehearsals.add(current(session), sandbox, member);
    }

    @GetMapping("/rehearsals/{sandbox}/{actor}")
    Rehearsals.Session actor(HttpSession session, @PathVariable UUID sandbox, @PathVariable UUID actor) {
        return rehearsals.as(current(session), sandbox, actor);
    }

    @PostMapping(value = "/rehearsals/{sandbox}/{actor}/advance", consumes = APPLICATION_JSON_VALUE)
    Rehearsals.Session advance(HttpSession session, @PathVariable UUID sandbox, @PathVariable UUID actor,
                               @RequestBody Rehearsals.Advance advance) {
        return rehearsals.advance(current(session), sandbox, actor, advance);
    }

    @PostMapping(value = "/rehearsals/{sandbox}/scenarios", consumes = APPLICATION_JSON_VALUE)
    Scenarios.Summary saveScenario(HttpSession session, @PathVariable UUID sandbox, @RequestBody Scenarios.Save input) {
        return scenarios.save(current(session), sandbox, input);
    }

    @GetMapping("/scenarios/{app}")
    List<Scenarios.Summary> scenarios(HttpSession session, @PathVariable UUID app) {
        return scenarios.list(current(session), app);
    }

    @PostMapping(value = "/scenarios/{id}/compare", consumes = APPLICATION_JSON_VALUE)
    Scenarios.Result compareScenario(HttpSession session, @PathVariable UUID id, @RequestBody Scenarios.Compare input) {
        return scenarios.compare(current(session), id, input);
    }

    @PostMapping(value = "/rehearsals/{sandbox}/close", consumes = APPLICATION_JSON_VALUE)
    Map<String, Boolean> closeRehearsal(HttpSession session, @PathVariable UUID sandbox) {
        rehearsals.close(current(session), sandbox);
        return Map.of("closed", true);
    }

    private static final String LIVE = "/apps/{app}/{module}";
    private static final String SIM = "/rehearsals/{sandbox}/{actor}" + LIVE;

    private <T> T withRecords(User owner, Map<String, String> path, BiFunction<Records, User, T> task) {
        if (!path.containsKey("sandbox")) return task.apply(records, owner);
        return rehearsals.run(owner, UUID.fromString(path.get("sandbox")),
                isolated -> task.apply(new Records(isolated), isolated.user(UUID.fromString(path.get("actor")))));
    }

    @GetMapping({"/reports/{app}/{id}", "/rehearsals/{sandbox}/{actor}/reports/{app}/{id}"})
    List<Report.Row> report(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                            @PathVariable String id, @RequestParam int release,
                            @RequestParam(required = false) java.time.OffsetDateTime asOf) {
        return withRecords(current(session), path, (runtime, user) -> runtime.report(user, app, id, release, asOf));
    }

    @GetMapping({"/reports/{app}/{id}/sources", "/rehearsals/{sandbox}/{actor}/reports/{app}/{id}/sources"})
    List<Records.Row> reportSource(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                   @PathVariable String id, @RequestParam int release, @RequestParam int metric,
                                   @RequestParam(required = false) String month, @RequestParam(required = false) String key,
                                   @RequestParam(required = false) java.time.OffsetDateTime asOf) {
        return withRecords(current(session), path, (runtime, user) ->
                runtime.reportSource(user, app, id, release, metric, new Report.Group(month, key), asOf));
    }

    @GetMapping({LIVE, SIM})
    List<Records.Row> rows(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                           @PathVariable String module, @RequestParam int release) {
        return withRecords(current(session), path, (runtime, user) -> runtime.list(user, app, module, release));
    }

    @GetMapping({LIVE + "/page", SIM + "/page"})
    Records.Page page(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                      @PathVariable String module, @RequestParam int release,
                      @ModelAttribute Records.Filter filter,
                      @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "50") int size,
                      @RequestParam(required = false) String sort,
                      @RequestParam(defaultValue = "false") boolean descending) {
        return withRecords(current(session), path,
                (runtime, user) -> runtime.page(user, app, module, release, filter, page, size, sort, descending));
    }

    @GetMapping({LIVE + "/summary", SIM + "/summary"})
    List<Records.Summary> summary(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                  @PathVariable String module, @RequestParam int release,
                                  @ModelAttribute Records.Filter filter,
                                  @RequestParam(required = false) String measure) {
        return withRecords(current(session), path,
                (runtime, user) -> runtime.summary(user, app, module, release, filter, measure));
    }

    @PostMapping(value = {LIVE + "/output", SIM + "/output"}, consumes = APPLICATION_JSON_VALUE)
    Map<String, Integer> output(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                @PathVariable String module, @RequestParam int release, @ModelAttribute Records.Filter filter,
                                @RequestBody Records.OutputRequest request) {
        return withRecords(current(session), path, (runtime, user) ->
                Map.of("count", runtime.output(user, app, module, release, filter, request)));
    }

    @PostMapping(value = {LIVE + "/lookup", SIM + "/lookup"}, consumes = APPLICATION_JSON_VALUE)
    List<Records.Row> lookup(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                             @PathVariable String module, @RequestParam int release, @RequestBody Records.Lookup input) {
        return withRecords(current(session), path, (runtime, user) -> runtime.lookup(user, app, module, release, input));
    }

    @PostMapping(value = {LIVE + "/selected", SIM + "/selected"}, consumes = APPLICATION_JSON_VALUE)
    List<Records.Row> selected(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                               @PathVariable String module, @RequestParam int release, @RequestBody List<UUID> ids) {
        return withRecords(current(session), path, (runtime, user) -> runtime.selected(user, app, module, release, ids));
    }

    @PostMapping(value = {LIVE + "/choices", SIM + "/choices"}, consumes = APPLICATION_JSON_VALUE)
    Records.Page choices(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                         @PathVariable String module, @RequestBody Records.Choices input) {
        return withRecords(current(session), path, (runtime, user) -> runtime.choices(user, app, module, input));
    }

    @PostMapping(value = {LIVE + "/proposals", SIM + "/proposals"}, consumes = APPLICATION_JSON_VALUE)
    Records.Proposal proposeAction(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                   @PathVariable String module, @RequestBody Records.Suggestion input) {
        return withRecords(current(session), path, (runtime, user) -> runtime.propose(user, app, module, input));
    }

    @PostMapping(value = {LIVE + "/visits", SIM + "/visits"}, consumes = APPLICATION_JSON_VALUE)
    VisitNotes.Card visit(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                          @PathVariable String module, @RequestParam int release, @RequestBody Prompt input) {
        return withRecords(current(session), path, (runtime, user) ->
                runtime.proposeVisit(user, app, module, release, input.text(), path.containsKey("sandbox")));
    }

    @PostMapping(value = {LIVE + "/visits/{id}/confirm", SIM + "/visits/{id}/confirm"}, consumes = APPLICATION_JSON_VALUE)
    List<Records.Row> confirmVisit(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                   @PathVariable String module, @PathVariable UUID id, @RequestBody VisitNotes.Selection input) {
        return withRecords(current(session), path, (runtime, user) -> runtime.confirmVisit(user, app, module, id, input));
    }

    @PostMapping(value = {LIVE + "/proposal-batches", SIM + "/proposal-batches"}, consumes = APPLICATION_JSON_VALUE)
    Records.BatchProposal proposeActions(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                        @PathVariable String module, @RequestBody Records.BatchSuggestion input) {
        return withRecords(current(session), path, (runtime, user) -> runtime.propose(user, app, module, input));
    }

    @PostMapping(value = {LIVE + "/proposals/{id}/confirm", SIM + "/proposals/{id}/confirm"}, consumes = APPLICATION_JSON_VALUE)
    Records.Row confirm(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                        @PathVariable String module, @PathVariable UUID id) {
        return withRecords(current(session), path, (runtime, user) -> runtime.confirm(user, app, module, id));
    }

    @PostMapping(value = {LIVE + "/proposal-batches/{id}/confirm", SIM + "/proposal-batches/{id}/confirm"},
            consumes = APPLICATION_JSON_VALUE)
    List<Records.Row> confirmBatch(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                                   @PathVariable String module, @PathVariable UUID id) {
        return withRecords(current(session), path, (runtime, user) -> runtime.confirm(user, app, module, id, true));
    }

    @PostMapping(value = {LIVE, SIM}, consumes = APPLICATION_JSON_VALUE)
    Records.Row execute(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                        @PathVariable String module, @RequestBody Records.Command cmd) {
        var owner = current(session);
        try {
            return withRecords(owner, path, (runtime, user) -> runtime.execute(user, app, module, cmd));
        } catch (IllegalArgumentException | ResponseStatusException e) {
            if (path.containsKey("sandbox")) {
                rehearsals.failure(owner, UUID.fromString(path.get("sandbox")), UUID.fromString(path.get("actor")),
                        module, cmd, e instanceof ResponseStatusException ex ? ex.getReason() : e.getMessage());
            }
            throw e;
        }
    }

    @PostMapping(value = {LIVE, SIM}, consumes = MediaType.MULTIPART_FORM_DATA_VALUE, headers = "X-NewForm-Upload=1")
    Records.Row upload(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app, @PathVariable String module,
                       @RequestParam String command, @RequestParam MultiValueMap<String, MultipartFile> files) throws IOException {
        var user = current(session);
        Records.Command cmd;
        try {
            cmd = platform.mapper.readValue(command, Records.Command.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("附件提交的记录格式无效", e);
        }
        require(!files.isEmpty(), "没有上传附件");
        var uploads = new LinkedHashMap<String, List<Attachments.Upload>>();
        for (var entry : files.entrySet()) {
            require(entry.getKey().startsWith("file-"), "附件字段格式无效");
            var group = new ArrayList<Attachments.Upload>();
            for (var part : entry.getValue()) group.add(new Attachments.Upload(part.getOriginalFilename(), part.getBytes()));
            uploads.put(entry.getKey().substring(5), group);
        }
        return withRecords(user, path, (runtime, actor) -> runtime.execute(actor, app, module, cmd, uploads));
    }

    @GetMapping({LIVE + "/{id}/files/{field}/{file}", SIM + "/{id}/files/{field}/{file}"})
    ResponseEntity<byte[]> download(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app, @PathVariable String module,
                                    @PathVariable UUID id, @PathVariable String field, @PathVariable UUID file,
                                    @RequestParam int release) {
        var data = withRecords(current(session), path, (runtime, user) -> runtime.download(user, app, module, release, id, field, file));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition", ContentDisposition.attachment().filename(data.name(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff").header("Cache-Control", "private, no-store")
                .body(data.content());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> tooLarge() {
        return ResponseEntity.status(413).body(Map.of("message", "单个附件最多 5 MB，一次提交的附件最多 10 MB"));
    }

    @PostMapping(value = {LIVE + "/batch", SIM + "/batch"}, consumes = APPLICATION_JSON_VALUE)
    List<Records.Row> batch(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app, @PathVariable String module,
                            @RequestBody List<Records.Command> commands) {
        return withRecords(current(session), path, (runtime, user) -> runtime.batch(user, app, module, commands));
    }

    @GetMapping({LIVE + "/{id}/handoff", SIM + "/{id}/handoff"})
    Approvals.Choices handoff(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app,
                             @PathVariable String module, @PathVariable UUID id, @RequestParam int release) {
        return withRecords(current(session), path, (runtime, user) -> runtime.handoffChoices(user, app, module, release, id));
    }

    @GetMapping({LIVE + "/{id}/history", SIM + "/{id}/history"})
    List<Records.Event> history(HttpSession session, @PathVariable Map<String, String> path, @PathVariable UUID app, @PathVariable String module,
                                 @PathVariable UUID id, @RequestParam int release) {
        return withRecords(current(session), path, (runtime, user) -> runtime.history(user, app, module, release, id));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    ResponseEntity<?> invalid(Exception e) {
        String message = e instanceof HttpMessageNotReadableException ? "定义格式无效，请检查字段和数据类型" : e.getMessage();
        return ResponseEntity.badRequest().body(Map.of("message", message));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> failed(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason()));
    }
}
