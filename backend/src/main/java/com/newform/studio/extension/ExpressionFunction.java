package com.newform.studio.extension;

import java.util.List;

/**
 * 扩展表达式函数。实现类注册为 Spring Bean 后即可在条件、默认值和动作取值中使用。
 * 参数与返回值类型：NUMBER=BigDecimal，TEXT=String，BOOL=Boolean，DATE=LocalDate，DATETIME=LocalDateTime。
 * 任一参数为空时不调用函数，结果视为空。函数应无副作用。
 */
public interface ExpressionFunction {
    enum Value { NUMBER, TEXT, BOOL, DATE, DATETIME }

    /** 函数名，字母开头，不能与内置函数重名。 */
    String name();

    List<Value> parameters();

    Value result();

    Object apply(List<Object> arguments);
}
