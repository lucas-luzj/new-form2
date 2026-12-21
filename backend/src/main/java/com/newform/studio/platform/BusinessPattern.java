package com.newform.studio.platform;

import com.newform.studio.platform.Definition.Module;

import static com.newform.studio.platform.Definition.require;

public record BusinessPattern(Kind kind, int version, boolean inspection, boolean purchase) {
    public enum Kind { APPROVAL, RESERVATION, POOL, CUSTODY, ALLOCATION }

    void validate(Module module) {
        String prefix = module.name() + "：";
        require(version == 1 && kind != null, prefix + "不支持的业务模式或版本");
        require(kind == Kind.CUSTODY || !inspection && !purchase, prefix + "只有借还模式允许配置待检和转购");
        switch (kind) {
            case APPROVAL, RESERVATION -> {
                require(module.actions().size() == 1 && module.actions().getFirst().approval() != null
                                && module.actions().getFirst().approval().steps().stream().anyMatch(step -> step.when() == null),
                        prefix + "审批模式只允许一个送审动作，至少保留一个无条件审批节点");
                require(kind == Kind.APPROVAL ? module.ledger() == null
                                : module.ledger() != null && module.ledger().reservation() != null,
                        prefix + "不能改变审批模式的额度占用方式");
            }
            case POOL -> require(module.claim() != null && !module.claim().role().equals("*"),
                    prefix + "共享领取模式需要明确的领取岗位和名额");
            case ALLOCATION -> require(module.allocation() != null, prefix + "跨单分配模式必须保留双边分配绑定");
            case CUSTODY -> validateCustody(module);
        }
    }

    private void validateCustody(Module module) {
        var ledger = module.ledger();
        require(ledger != null && ledger.reservation() == null && module.states().size() == 3
                        && ledger.accounts().size() == 2 + (inspection ? 1 : 0) + (purchase ? 1 : 0)
                        && module.actions().size() == (purchase ? 3 : 2),
                module.name() + "：借还模式须保留三个状态和与待检、转购设置匹配的账户及动作");
        var accounts = ledger.accounts();
        var states = module.states();
        var destinations = new java.util.HashSet<String>();
        destinations.add(inspection ? accounts.get(2) : accounts.getFirst());
        if (purchase) destinations.add(accounts.getLast());
        for (var action : module.actions()) {
            var move = action.move();
            if (action.from().equals(states.getFirst())) {
                require(action.to().equals(states.get(1)) && move.to().equals(accounts.get(1)),
                        "借还模式首次只能从共享账户全额发到本单在外账户");
            } else {
                require(action.from().equals(states.get(1)) && action.to().equals(states.getLast())
                                && move.from().equals(accounts.get(1)) && destinations.remove(move.to()),
                        "借还模式只能从在外账户归还或按已启用的规则转购，不能重复或改道");
            }
        }
        require(destinations.isEmpty(), "借还模式缺少归还或已启用的转购动作");
    }
}
