package com.newform.studio.platform;

import java.time.LocalDate;
import java.util.Set;

import static com.newform.studio.platform.Definition.require;

public record WorkCalendar(int firstYear, int lastYear, Set<Integer> weekdays, Set<LocalDate> holidays,
                           Set<LocalDate> extraDays, int offset) {
    void validate() {
        require(firstYear >= 1 && lastYear <= 9999 && firstYear <= lastYear && lastYear - firstYear < 20,
                "请指定连续 1 至 20 年的日历维护范围");
        require(weekdays != null && !weekdays.isEmpty() && weekdays.stream().allMatch(d -> d != null && d >= 1 && d <= 7),
                "每周至少选择一个工作日");
        require(holidays != null && extraDays != null && holidays.size() + extraDays.size() <= 2000,
                "请填写休假和补班日期，合计最多 2000 天");
        for (var date : holidays) {
            check(date);
            require(!extraDays.contains(date), "同一天不能同时休假和补班：" + date);
        }
        extraDays.forEach(this::check);
        require(offset >= 0 && offset <= 365, "待办顺延天数必须为 0 至 365 个工作日");
    }

    private void check(LocalDate day) {
        require(day != null && day.getYear() >= firstYear && day.getYear() <= lastYear,
                "工作日历未维护到该日期：" + day);
    }

    boolean working(LocalDate day) {
        check(day);
        return extraDays.contains(day) || weekdays.contains(day.getDayOfWeek().getValue()) && !holidays.contains(day);
    }

    LocalDate due(LocalDate day) {
        check(day);
        int remaining = offset;
        while (remaining > 0) {
            day = day.plusDays(1);
            if (working(day)) remaining--;
        }
        while (!working(day)) day = day.plusDays(1);
        return day;
    }
}
