package com.newform.studio;

record BorrowSpec(String pattern, String name, String item, String borrower,
                  Boolean partialReturn, ReturnTo returnTo, Boolean purchase,
                  Integer freeDays, DayUnit dayUnit, Boolean includeStart,
                  RepeatRoute repeatRoute, String approver) {
    enum ReturnTo { INSPECTION, AVAILABLE }
    enum DayUnit { NATURAL, WORKING }
    enum RepeatRoute { REVIEW, SAME_LIMIT }

    String route(boolean first, int days) {
        if (days < 1) {
            throw new IllegalArgumentException("延期天数必须为正数");
        }
        boolean review = (!first && repeatRoute == RepeatRoute.REVIEW) || days > freeDays;
        return review ? approver + "审批" : "直接办理";
    }

    String describe() {
        return "%s借用%s，%s，归还后%s，%s。延期按%s计算，%s申请当天。%s，%s，需审批时由%s处理。".formatted(
                borrower, item, partialReturn ? "可分批归还" : "须一次归还",
                returnTo == ReturnTo.INSPECTION ? "进入待检" : "直接可用",
                purchase ? "允许转购" : "禁止转购",
                dayUnit == DayUnit.NATURAL ? "自然日" : "工作日",
                includeStart ? "包含" : "不含",
                freeDays == 0 ? "首次延期必须审批" : "首次延期不超过 " + freeDays + " 天免批",
                repeatRoute == RepeatRoute.REVIEW ? "再次延期必须审批" : "再次延期沿用首次额度", approver);
    }
}
