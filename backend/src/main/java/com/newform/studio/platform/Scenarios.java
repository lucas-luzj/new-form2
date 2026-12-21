package com.newform.studio.platform;

import com.newform.studio.platform.Platform.User;
import com.newform.studio.platform.Records.Command;
import com.newform.studio.platform.Records.Row;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;

final class Scenarios {
    record Save(UUID app, String title) {}
    record Summary(UUID id, String title, int steps) {}
    record Compare(UUID app, int active, Definition definition) {}
    record Result(List<String> draft, List<String> published) {}
    record Step(String login, Rehearsals.Member member, int hours, int recycled, String module,
                String operation, Command command, Row expected) {}
    record Notice(String recipient, String subject) {}
    record Scenario(OffsetDateTime start, List<Step> steps, List<Notice> notices) {}

    private final Platform platform;
    private final Rehearsals rehearsals;

    Scenarios(Platform platform, Rehearsals rehearsals) {
        this.platform = platform;
        this.rehearsals = rehearsals;
    }

    private static List<Notice> notices(Platform p) {
        return p.db.fetch("""
                select u.login,o.subject from nf_outbox o join nf_user u on u.id=o.recipient order by u.login,o.subject
                """).into(Notice.class);
    }

    private static Scenario capture(Platform isolated) {
        var start = isolated.db.fetchSingle("select moment from sim_clock where hours=0").get(0, OffsetDateTime.class);
        var steps = new ArrayList<Step>();
        var events = isolated.db.fetch("""
                select sim_seq,login,department,role_name,0,0,null::text,null::text,null::jsonb,null::jsonb
                    from nf_user where not administrator
                union all select seq,null,null,null,hours,recycled,null,null,null,null from sim_clock where hours>0
                union all select h.sim_seq,u.login,null,null,0,0,h.module_id,h.operation,h.payload,h.result
                    from nf_history h join nf_user u on u.id=h.actor
                order by 1 limit 201
                """);
        require(events.size() <= 200, "单个案例最多记录 200 步（含添加成员和快进）");
        for (var event : events) {
            String login = event.get(1, String.class);
            var member = event.get(2) == null ? null : new Rehearsals.Member(login, event.get(2, String.class), event.get(3, String.class));
            Command command = null;
            Row result = null;
            if (event.get(8) != null) {
                var payload = isolated.mapper.readTree(event.get(8).toString());
                require(!payload.has("files"), "含上传附件的彩排不能保存为回放案例");
                command = isolated.mapper.treeToValue(payload, Command.class);
                result = isolated.mapper.readValue(event.get(9).toString(), Row.class);
            }
            steps.add(new Step(login, member, event.get(4, int.class), event.get(5, int.class), event.get(6, String.class),
                    event.get(7, String.class), command, result));
        }
        require(steps.stream().anyMatch(s -> s.command != null), "请先在彩排中办理业务");
        return new Scenario(start, steps, notices(isolated));
    }

    Summary save(User owner, UUID sandbox, Save input) {
        owner.requireAdmin();
        Definition.checkLabel(input.title);
        require(platform.db.fetchOne("select id from nf_app where id=?", input.app) != null, "请先保存应用草稿");
        var scenario = rehearsals.run(owner, sandbox, Scenarios::capture);
        UUID id = UUID.randomUUID();
        require(platform.db.execute("""
                insert into nf_scenario(id,app_id,owner_id,title,scenario) values(?,?,?,?,?::jsonb)
                on conflict(app_id,title) do nothing
                """, id, input.app, owner.id(), input.title, platform.mapper.writeValueAsString(scenario)) == 1,
                "该应用已有同名案例，请更换名称保留原预期");
        return new Summary(id, input.title, scenario.steps.size());
    }

    List<Summary> list(User owner, UUID app) {
        owner.requireAdmin();
        return platform.db.fetch("""
                select id,title,jsonb_array_length(scenario->'steps') from nf_scenario where app_id=? order by recorded_at desc
                """, app).into(Summary.class);
    }

    Result compare(User owner, UUID id, Compare input) {
        owner.requireAdmin();
        require(input.definition != null, "请选择待比较的草稿");
        var row = platform.db.fetchOne("""
                select a.active,s.scenario from nf_scenario s join nf_app a on a.id=s.app_id where s.id=? and a.id=?
                """, id, input.app);
        require(row != null && row.get(0, int.class) == input.active, "案例不存在或发布基线已变化，请重新打开应用");
        var scenario = platform.mapper.readValue(row.get(1).toString(), Scenario.class);
        var draft = comparison(owner, input.definition, scenario);
        var published = input.active == 0 ? List.of("尚未发布")
                : comparison(owner, platform.release(platform.db, input.app, input.active), scenario);
        return new Result(draft, published);
    }

    private List<String> comparison(User owner, Definition definition, Scenario scenario) {
        var changes = differences(owner, definition, scenario);
        return changes.isEmpty() ? List.of(scenario.steps.size() + " 步与录制结果一致") : changes;
    }

    List<String> differences(User owner, Definition definition, Scenario scenario) {
        var session = rehearsals.start(owner, definition, scenario.start);
        try {
            return rehearsals.run(owner, session.id(), isolated -> {
                var runtime = new Records(isolated);
                var users = new HashMap<String, User>();
                users.put(session.actor().login(), session.actor());
                var ids = new HashMap<UUID, UUID>();
                var differences = new ArrayList<String>();
                var now = scenario.start;
                int index = 0;
                for (var step : scenario.steps) {
                    var label = "第 " + (++index) + " 步 · ";
                    if (step.member != null) {
                        users.put(step.login, Rehearsals.insert(isolated.db, step.member, false));
                    } else if (step.hours > 0) {
                        int count = Rehearsals.advance(isolated, new Rehearsals.Advance(now, step.hours));
                        if (count != step.recycled) differences.add(label + "自动回收 " + step.recycled + " → " + count);
                        now = now.plusHours(step.hours);
                    } else {
                        label += step.login + " · " + step.operation + "：";
                        try {
                            var module = definition.module(step.module);
                            var cmd = step.command;
                            var request = new Command(UUID.randomUUID(), 1, cmd.operation(), ids.get(cmd.id()), cmd.revision(),
                                    remap(module, cmd.values(), ids), cmd.action(), cmd.details(), cmd.amount(), cmd.reverses(), cmd.channel(), cmd.handoff());
                            var actual = runtime.execute(users.get(step.login), session.app().id(), step.module, request);
                            var expected = step.expected;
                            ids.put(expected.id(), actual.id());
                            if (!expected.state().equals(actual.state())) differences.add(label + expected.state() + " → " + actual.state());
                            if (!remap(module, expected.values(), ids).equals(actual.values()) || !expected.details().equals(actual.details()))
                                differences.add(label + "字段值或明细变化");
                            if (!expected.actions().equals(actual.actions())) differences.add(label + "可用动作 " + expected.actions() + " → " + actual.actions());
                            if (!Objects.equals(expected.position(), actual.position()) || !Objects.equals(expected.allocation(), actual.allocation())
                                    || !Objects.equals(expected.stock(), actual.stock()))
                                differences.add(label + "余额或分配结果变化");
                            if (!Objects.equals(expected.pending(), actual.pending()) || !Objects.equals(expected.holder(), actual.holder()))
                                differences.add(label + "审批或领取情况变化");
                        } catch (IllegalArgumentException | ResponseStatusException e) {
                            differences.add(label + "回放中止，" + (e instanceof ResponseStatusException ex ? ex.getReason() : e.getMessage()));
                            return differences;
                        }
                    }
                }
                if (!scenario.notices.equals(notices(isolated))) differences.add("模拟通知的收件人、主题或数量变化");
                return differences;
            });
        } finally {
            rehearsals.close(owner, session.id());
        }
    }

    private static Map<String, String> remap(Definition.Module module, Map<String, String> values, Map<UUID, UUID> ids) {
        var mapped = new LinkedHashMap<>(values);
        for (var f : module.fields()) {
            String raw = values.get(f.id());
            if (f.target() == null || raw == null || raw.isBlank()) continue;
            var id = ids.get(UUID.fromString(raw));
            require(id != null, f.label() + "：找不到对应的彩排记录");
            mapped.put(f.id(), id.toString());
        }
        return mapped;
    }
}
