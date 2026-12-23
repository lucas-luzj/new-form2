package com.newform.studio.extension;

import org.jooq.DSLContext;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 扩展动作效果。实现类注册为 Spring Bean 后，可在动作的效果列表中按名称选用。
 * 效果在动作所在的数据库事务内执行，抛出 IllegalArgumentException 会回滚整个办理并向用户显示信息。
 */
public interface EffectExtension {
    record Invocation(DSLContext tx, UUID app, String module, UUID record, String actor,
                      Map<String, String> parameters) {}

    String name();

    /** 设计器和发布审查中显示的名称。 */
    String label();

    /** 参数名；取值由表达式给出。 */
    default List<String> parameters() {
        return List.of();
    }

    void apply(Invocation invocation);

    /** 支持撤销时返回 true 并实现 {@link #reverse}。 */
    default boolean reversible() {
        return false;
    }

    /** 撤销时传入执行时记录的参数值。 */
    default void reverse(Invocation invocation) {
        throw new IllegalArgumentException(label() + "不支持撤销");
    }
}
