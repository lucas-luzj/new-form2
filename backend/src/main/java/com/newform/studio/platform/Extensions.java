package com.newform.studio.platform;

import com.newform.studio.extension.EffectExtension;
import com.newform.studio.extension.ExpressionFunction;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 随服务部署的扩展点登记处；定义校验和运行时按名称查找。 */
@Component
public class Extensions {
    private static final Map<String, ExpressionFunction> FUNCTIONS = new ConcurrentHashMap<>();
    private static final Map<String, EffectExtension> EFFECTS = new ConcurrentHashMap<>();

    public Extensions(List<ExpressionFunction> functions, List<EffectExtension> effects) {
        functions.forEach(Extensions::register);
        effects.forEach(Extensions::register);
    }

    static void register(ExpressionFunction function) {
        var name = function.name();
        if (name == null || !name.matches("[\\p{L}_][\\p{L}\\p{N}_]{0,39}") || Expr.builtin(name)) {
            throw new IllegalStateException("扩展函数名无效或与内置函数重名：" + name);
        }
        var previous = FUNCTIONS.putIfAbsent(name, function);
        if (previous != null && previous.getClass() != function.getClass()) {
            throw new IllegalStateException("扩展函数重名：" + name);
        }
    }

    static void register(EffectExtension effect) {
        var name = effect.name();
        if (name == null || name.isBlank() || !name.equals(name.strip()) || name.length() > 40) {
            throw new IllegalStateException("扩展效果名须非空、无首尾空格且最多 40 字：" + effect.getClass().getName());
        }
        var previous = EFFECTS.putIfAbsent(name, effect);
        if (previous != null && previous.getClass() != effect.getClass()) {
            throw new IllegalStateException("扩展效果重名：" + name);
        }
    }

    static ExpressionFunction function(String name) {
        return FUNCTIONS.get(name);
    }

    static EffectExtension effect(String name) {
        return name == null ? null : EFFECTS.get(name);
    }

    public record Info(List<Function> functions, List<Effect> effects) {
        public record Function(String name, List<ExpressionFunction.Value> parameters, ExpressionFunction.Value result) {}
        public record Effect(String name, String label, List<String> parameters, boolean reversible) {}
    }

    static Info info() {
        return new Info(FUNCTIONS.values().stream()
                .map(f -> new Info.Function(f.name(), f.parameters(), f.result()))
                .sorted(java.util.Comparator.comparing(Info.Function::name)).toList(),
                EFFECTS.values().stream()
                        .map(e -> new Info.Effect(e.name(), e.label(), e.parameters(), e.reversible()))
                        .sorted(java.util.Comparator.comparing(Info.Effect::name)).toList());
    }
}
