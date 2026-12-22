package com.newform.studio.platform;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

import static com.newform.studio.platform.Definition.require;

public record RefundPolicy(String price, String paid, String threshold, String discount, Method method) {
    public enum Method { PRORATE, REPRICE }

    void validate(Definition.Module module) {
        var ledger = module.ledger();
        var accounts = ledger.accounts();
        var states = module.states();
        require(method != null && ledger.reservation() == null && module.pattern() == null
                && accounts.size() == 3 && states.size() == 3 && module.actions().size() == 2,
                "满减退货需要普通分账、三个账户、三个状态和两个动作，且需选择退款制度");
        require(threshold != null && discount != null && threshold.matches("\\d{1,16}(\\.\\d{1,2})?")
                && discount.matches("\\d{1,16}(\\.\\d{1,2})?") && new BigDecimal(discount).signum() > 0
                && new BigDecimal(threshold).compareTo(new BigDecimal(discount)) > 0, "满减门槛须大于优惠，金额为正且最多两位小数");
        for (String key : new String[]{price, paid, ledger.quantity()}) {
            var f = module.field(key);
            require(f.type() == Definition.Kind.NUMBER && f.required() && f.visibleRole().isEmpty(),
                    "数量、单价和实付须为未另设可见岗位的必填数字");
        }
        require(!price.equals(paid) && !price.equals(ledger.quantity()) && !paid.equals(ledger.quantity()),
                "数量、单价和实付不能绑定同一字段");
        for (int i = 0; i < 2; i++) {
            var move = new Definition.Move(accounts.get(i), accounts.get(i + 1), i == 1);
            String from = states.get(i), to = states.get(i + 1);
            require(module.actions().stream().anyMatch(a -> from.equals(a.from()) && to.equals(a.to()) && move.equals(a.move())),
                    "满减退货须按状态和账户顺序，先全额售出，再分批退至待检");
        }
    }

    private BigDecimal payable(BigDecimal gross) {
        return gross.compareTo(new BigDecimal(threshold)) >= 0 ? gross.subtract(new BigDecimal(discount)) : gross;
    }

    BigDecimal due(Map<String, String> values, String quantity, BigDecimal remaining, BigDecimal returned) {
        var count = new BigDecimal(values.get(quantity));
        var unitPrice = new BigDecimal(values.get(price));
        var payment = new BigDecimal(values.get(paid));
        require(count.signum() > 0 && count.stripTrailingZeros().scale() <= 0
                && unitPrice.signum() > 0 && unitPrice.stripTrailingZeros().scale() <= 2
                && payable(count.multiply(unitPrice)).compareTo(payment) == 0, "请核对正整数件数、最多两位小数的单价和满减后实付金额");
        if (returned == null) return null;
        require(returned.stripTrailingZeros().scale() <= 0, "退货件数须为整数");
        var after = remaining.subtract(returned);
        // Subtract cumulative entitlements so a sequence of returns never loses a cent to rounding.
        var refund = method == Method.PRORATE
                ? payment.multiply(count.subtract(after)).divide(count, 2, RoundingMode.HALF_UP)
                    .subtract(payment.multiply(count.subtract(remaining)).divide(count, 2, RoundingMode.HALF_UP))
                : payable(remaining.multiply(unitPrice)).subtract(payable(after.multiply(unitPrice)));
        require(refund.signum() >= 0, "重算后需补收差价，不能自动登记退货");
        return refund;
    }
}
