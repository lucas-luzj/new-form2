package com.newform.studio.platform;

import jakarta.servlet.http.HttpServletRequest;
import org.jooq.DSLContext;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static com.newform.studio.platform.Definition.require;
import static org.jooq.impl.DSL.condition;
import static org.jooq.impl.DSL.field;

final class AccessAudit {
    enum SessionEvent { LOGIN, LOGOUT, SWITCH }
    enum Change { MEMBER, GRANT, REVOKE, DELEGATE, UNDELEGATE }
    enum Design { DRAFT, INSTALL, REVIEW, REQUEST, SIGNOFF, CANCEL, RELEASE, MODEL, DELETE }

    record Event(long seq, OffsetDateTime time, String login, String department, String role,
                 String event, String resource, Integer release, String selection, Integer count,
                 String address, String device, String detail, UUID trace) {}
    record Query(Long before, String login, UUID record, OffsetDateTime start, OffsetDateTime end, UUID trace) {}

    static void design(DSLContext tx, Platform.User actor, Design event, UUID trace, String detail) {
        if (event != Design.SIGNOFF) actor.requireAdmin();
        tx.execute("""
                insert into nf_access_audit(actor,department,role_name,event,trace_id,change_detail) values(?,?,?,?,?,?)
                """, actor.id(), actor.department(), actor.role(), event.name(), trace, detail);
    }

    static void change(DSLContext tx, Platform.User admin, Change event, String detail) {
        admin.requireAdmin();
        tx.execute("""
                insert into nf_access_audit(actor,department,role_name,event,change_detail) values(?,?,?,?,?)
                """, admin.id(), admin.department(), admin.role(), event.name(), detail);
    }

    static void session(DSLContext db, Platform.User user, SessionEvent event, HttpServletRequest request) {
        var agent = request.getHeader("User-Agent");
        String device = agent == null || agent.isBlank() ? "未知"
                : agent.contains("Mobile") || agent.contains("Android") || agent.contains("iPad") ? "移动端" : "其他终端";
        db.execute("""
                insert into nf_access_audit(actor,department,role_name,event,remote_address,device) values(?,?,?,?,?,?)
                """, user.id(), user.department(), user.role(), event.name(), request.getRemoteAddr(), device);
    }

    static List<Event> list(DSLContext db, Platform.User user, Query query) {
        user.requireAdmin();
        require(query.start == null || query.end == null || query.start.isBefore(query.end), "结束时间须晚于开始时间");
        var where = field("a.seq", Long.class).lt(query.before == null ? Long.MAX_VALUE : query.before);
        if (query.login != null && !query.login.isBlank()) where = where.and(field("u.login", String.class).eq(query.login.strip()));
        if (query.record != null) where = where.and(condition("a.record_ids @> array[?]::uuid[]", query.record));
        if (query.trace != null) where = where.and(field("a.trace_id", UUID.class).eq(query.trace));
        var time = field("a.occurred_at", OffsetDateTime.class);
        if (query.start != null) where = where.and(time.ge(query.start));
        if (query.end != null) where = where.and(time.lt(query.end));
        return db.fetch("""
                select a.seq,a.occurred_at,u.login,a.department,a.role_name,a.event,
                       a.resource,a.release,a.selection,cardinality(a.record_ids),a.remote_address,a.device,a.change_detail,a.trace_id
                from nf_access_audit a join nf_user u on u.id=a.actor
                where {0} order by a.seq desc limit 50
                """, where).into(Event.class);
    }
}
