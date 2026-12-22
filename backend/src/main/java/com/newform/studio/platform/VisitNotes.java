package com.newform.studio.platform;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.newform.studio.platform.Definition.require;

final class VisitNotes {
    record Promise(String task, LocalDate due) {}
    record Draft(String customer, String contact, LocalDate date, String estimate, String unit, List<Promise> promises) {}
    record Candidate(UUID id, int revision, String label) {}
    record Proposal(Draft draft, List<Candidate> candidates) {}
    record Card(UUID id, String expires, Proposal proposal) {}
    record Selection(UUID customer) {}

    private static final Pattern VISIT = Pattern.compile(
            "(今天|昨天|前天)\\s*见了\\s*([^，。的]{1,80})的([^，。]{1,40})，\\s*([1-9][0-9]{0,11})\\s*(台|件|个|套|箱|盏)\\s*只是估数，\\s*先别建商机。\\s*我答应(.+)");
    private static final Pattern TASK = Pattern.compile("周([一二三四五六日天])([\\p{IsHan}a-zA-Z0-9]{1,60})");

    static Draft parse(String text, LocalDate today) {
        require(text != null && text.length() <= 400, "拜访指令最多 400 字");
        var visit = VISIT.matcher(text.strip().replace(',', '，').replace('.', '。').replaceFirst("。$", ""));
        require(visit.matches(), "请按示例填写拜访、估计数量和承诺，其他意图请手工办理");
        String customer = visit.group(2).strip(), contact = visit.group(3).strip();
        require(!customer.isEmpty() && !contact.isEmpty(), "请明确客户名称和联系人");
        int days = switch (visit.group(1)) {
            case "今天" -> 0;
            case "昨天" -> 1;
            default -> 2;
        };
        var tasks = visit.group(6).split("[，、]", -1);
        require(tasks.length <= 10, "一次最多登记 10 项承诺");
        var promises = new ArrayList<Promise>();
        for (var task : tasks) {
            var match = TASK.matcher(task.strip());
            require(match.matches() && !task.matches(".*(不|别|取消|可能|也许|或者|大概|商机|订单|周.{1,}周).*"),
                    "请明确承诺事项和星期，不能包含否定、猜测或其他业务指令");
            var day = DayOfWeek.of("一二三四五六日".indexOf(match.group(1).replace('天', '日')) + 1);
            promises.add(new Promise(match.group(2), today.with(TemporalAdjusters.nextOrSame(day))));
        }
        return new Draft(customer, contact, today.minusDays(days), visit.group(4), visit.group(5), promises);
    }
}
