# D11 扩展、模式与能力包

**基线 v1.0 · 2026-12-21**

相关文档：[D01 BDL](D01-bdl-language.md) · [D02 编译器](D02-compiler.md) · [D04 执行引擎](D04-runtime-engine.md)

## 1. 扩展层级

| 层级 | 完成者 | 例子 | 是否需要编程 |
|---|---|---|---|
| 组合 | 业务搭建者 | 用资料、单据、账户、动作搭建设备借用 | 否 |
| 业务模式 | 实施顾问、行业专家 | “借还”“审批报销”“公海”模式 | 否，用 BDL 定义 |
| 能力包 | 能力开发者 | 库存预留、MRP、支付、OCR | 是，Java 实现 |
| 内核演进 | 平台团队 | 新构件、新语义 | 是，修改语言和编译器 |

无法用前两级表达时，先确认是否可以抽象为通用能力，避免为单一企业写专属代码。

## 2. 业务模式

### 2.1 定义

业务模式是带类型参数的 BDL 模板，展开后得到普通 BDL 元素。

```json
{
  "id": "pattern.borrow_return",
  "version": "1.0.0",
  "name": "借还",
  "parameters": [
    { "key": "item", "name": "物品", "type": "entityRef" },
    { "key": "borrower", "name": "借用方", "type": "entityRef" },
    { "key": "allowPartial", "name": "允许部分归还", "type": "boolean", "default": true },
    { "key": "freeExtendDays", "name": "首次延期免批天数", "type": "duration", "unit": "naturalDay" }
  ],
  "generates": ["account", "document", "detail", "actions", "decision", "obligation"],
  "template": "..."
}
```

### 2.2 规则

- 模式只能生成 BDL 元素，不能包含代码。
- 展开结果对用户可见，可在展开后单独修改；修改后的元素标记“已脱离模式”，升级模式时不会覆盖。
- 模式升级时，未脱离的元素按新模板重新展开，并生成语义差异。
- 模式有自己的案例，安装和升级时运行。

## 3. 能力包

### 3.1 能力合约

```yaml
id: capability.inventory.reserve
version: 1.2.0
name: 库存预留
kind: transactional          # transactional | async | query | function
inputs:
  product: { type: reference, target: role:product }
  warehouse: { type: reference, target: role:warehouse }
  quantity: { type: quantity }
  demandLine: { type: reference }
  policy: { type: choice, options: [reject, partial, backorder] }
outputs:
  reserved: { type: quantity }
  shortage: { type: quantity }
reads: [account:role:inventory]
writes: [account:role:inventory#reserved]
invariants:
  - available >= 0
  - one reservation per demandLine
lockOrder: account-key
failures:
  - code: INSUFFICIENT
    message: 可用库存不足
compensation: capability.inventory.release
simulation: supported
permissions: [inventory.reserve]
aiDescription: 为需求行保留可售库存，不代表已经出库
configUi: reserve-config-panel
tests: tests/reserve-cases.json
```

| 合约要素 | 说明 |
|---|---|
| `kind` | `transactional` 参与动作事务；`async` 只能在提交后或流程节点使用；`query` 只读；`function` 纯计算，可用于表达式 |
| 角色绑定 | 合约使用“产品”“仓库”“库存账户”等角色，安装时由业务搭建者绑定到具体资料和账户 |
| 读写声明 | 编译器用于依赖分析、锁顺序和影响分析 |
| 不变式 | 能力承诺保持的条件，测试必须覆盖 |
| 失败与补偿 | 失败码、中文提示和对应的补偿能力 |
| 彩排 | 是否支持沙箱；外部能力必须提供模拟实现 |
| 配置界面 | 设计器中的配置面板组件 |
| 测试 | 合约测试案例 |

### 3.2 Java SPI

```java
public interface Capability {
    CapabilityContract contract();
}

public interface TransactionalCapability extends Capability {
    CapabilityResult execute(CapabilityInvocation invocation, ExecutionContext ctx);
}

public interface AsyncCapability extends Capability {
    AsyncSubmission submit(CapabilityInvocation invocation, ExecutionContext ctx);
    AsyncStatus query(String externalCallId, ExecutionContext ctx);
}

public interface FunctionCapability extends Capability {
    Value evaluate(List<Value> args);
}
```

约束：

- 事务型能力只能通过 `ExecutionContext` 访问数据，并且只能访问合约声明的资源。运行时对数据访问进行检查。
- 能力不能直接开启事务、提交或回滚。
- 能力不能读取系统时钟和环境变量，只能使用上下文。
- 异步能力的外部调用必须支持调用 ID 幂等，或提供查询结果的方法，结果不明时先查询再决定重试。

### 3.3 打包与加载

- 能力包为 Jar 文件，包含合约文件、Java 实现、配置界面组件（前端包）、测试案例和说明。
- 放入实例的插件目录，重启后加载；首个版本不支持热加载。
- 加载时检查签名、平台版本兼容性、依赖和合约格式。
- 管理员启用后，业务搭建者才能在设计器中选用；开放给 AI 需要另行授权。

### 3.4 版本兼容

| 变化 | 版本号 |
|---|---|
| 修复缺陷，合约不变 | 补丁版本 |
| 增加可选输入或输出 | 次版本 |
| 改变输入、输出、语义或不变式 | 主版本 |

应用发布包记录所用能力的版本范围。升级能力包时，运行所有使用该能力的应用案例。

## 4. 首批能力

| 能力 | 类型 | 用途 |
|---|---|---|
| 查重匹配 | query | 客户、供应商、联系人查重 |
| 地址解析 | function | 地址标准化 |
| 文档生成 | async | Word 模板生成 PDF |
| 汇率换算 | function | 多币种 |
| OCR 识别 | async | 发票、名片 |
| 库存预留 | transactional | 销售、生产 |
| 优惠分摊 | function | 零售促销与退货 |

更多专业能力在 S1 至 S4 中开发。

## 5. 字段组件与界面插件

前端扩展同样通过注册表接入：字段组件、展示组件（甘特图、排班表、收银台）、设计器属性面板。界面插件只负责显示和输入，业务效果仍由动作和能力完成。

## 6. 不提供的扩展

- 任意 JavaScript、Groovy、Python 脚本节点。
- 任意 SQL 查询或更新。
- 在体验层插入业务逻辑。
- 绕过权限、审计和动作引擎的数据访问。
