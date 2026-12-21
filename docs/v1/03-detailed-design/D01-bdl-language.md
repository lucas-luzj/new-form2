# D01 业务定义语言 BDL

**基线 v1.0 · 2026-12-21**

相关文档：[D02 编译器](D02-compiler.md) · [D04 执行引擎](D04-runtime-engine.md) · [D09 版本](D09-versioning-release.md)

## 1. 目标与边界

BDL（Business Definition Language）是平台中业务语义的唯一来源。它描述“业务是什么、允许做什么、做了以后发生什么”，不描述界面长什么样。

| 要求 | 规定 |
|---|---|
| 可读 | 每个构件可由编译器生成确定的中文说明 |
| 精确 | 所有值有类型；金额有币种和精度；数量有单位；时间有时区、日历和边界 |
| 可分析 | 无任意循环、递归、脚本、动态 SQL；集合计算只针对有界集合 |
| 可组合 | 通过构件、模式和能力组合复杂业务 |
| 可演进 | 元素有稳定 ID；语言本身有版本 |
| 可追溯 | 元素可关联来源证据、修改原因和确认人 |

BDL 不负责：页面布局、菜单、组件选择、术语显示（属于 [XDL](D07-experience-ui.md)）；具体 SQL、锁和事务实现（属于编译器和执行引擎）。

## 2. 表示形式

### 2.1 规范模型

规范模型是 JSON 格式的元素集合，是唯一权威形式。

```json
{
  "bdl": "1.0",
  "app": {
    "id": "app_1J8K4M2Q9X",
    "key": "sample_loan",
    "name": "样品借还",
    "description": "管理样品借出、归还、转购和延期"
  },
  "requires": [
    { "app": "crm", "elements": ["ent_CUSTOMER01"], "version": ">=1.0" }
  ],
  "elements": []
}
```

### 2.2 元素公共属性

| 属性 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 稳定 ID，创建后永不改变。格式 `{类型前缀}_{10 位 Base32}` |
| `kind` | 是 | 构件类型 |
| `key` | 是 | 英文标识，同一父元素内唯一，只能包含小写字母、数字和下划线 |
| `name` | 是 | 中文名称，可修改 |
| `description` | 否 | 业务说明 |
| `aiHint` | 否 | 供大模型理解的补充说明，例如同义词 |
| `parent` | 视类型 | 父元素 ID |
| `evidence` | 否 | 来源证据 ID 列表，指向业务蓝图中的对话、附件或确认 |
| `status` | 是 | `draft` 草稿、`confirmed` 已确认、`deprecated` 已停用 |
| `annotations` | 否 | 不影响语义的标注，如负责人、标签 |

编译器拒绝未知属性、重复属性和类型错误的值。

### 2.3 ID 前缀

| 前缀 | 构件 | 前缀 | 构件 |
|---|---|---|---|
| `app` | 应用 | `act` | 动作 |
| `ent` | 资料或单据 | `prc` | 流程 |
| `fld` | 字段 | `obl` | 义务 |
| `sta` | 状态维度 | `trg` | 触发 |
| `con` | 约束 | `pol` | 权限策略 |
| `dec` | 决策 | `met` | 指标 |
| `acc` | 账户 | `dim` | 共享维度 |
| `alc` | 分配 | `pat` | 业务模式实例 |
| `asg` | 归属 | `cap` | 能力引用 |

### 2.4 其他投影

| 投影 | 用途 | 生成方式 |
|---|---|---|
| 中文业务说明 | 阅读和确认 | 编译器按模板生成 |
| 表格与判断表 | 设计器编辑 | 设计中心读取规范模型 |
| 关系图、流程图、状态图 | 理解结构 | 设计中心读取规范模型 |
| BDL 文本 | 开发人员审阅 | 后续版本提供，规范见本文附录 A，当前为待验证 |

所有投影的修改都转换成规范模型上的补丁（见 [D09](D09-versioning-release.md)）。

## 3. 类型系统

### 3.1 基本类型

| 类型 | 参数 | 存储 | 说明 |
|---|---|---|---|
| `text` | `maxLength`，默认 200 | varchar | 单行文本 |
| `longText` | `maxLength`，默认 10000 | text | 多行文本 |
| `richText` | 无 | text | 经过白名单清理的 HTML |
| `integer` | `min`、`max` | bigint | 整数 |
| `decimal` | `precision`、`scale` | numeric | 小数，禁止二进制浮点 |
| `money` | `currency` 或 `currencyField`、`scale` 默认 2 | numeric + 币种 | 金额 |
| `quantity` | `unit` 或 `unitField`、`scale` | numeric + 单位 | 数量 |
| `percent` | `scale` | numeric | 以小数存储，0.15 显示为 15% |
| `boolean` | 无 | boolean | 是或否 |
| `date` | 无 | date | 业务日期，无时区 |
| `datetime` | 无 | timestamptz | 时间点，显示时按实例时区 |
| `time` | 无 | time | 一天中的时间 |
| `period` | `granularity`：年、季、月、周 | 起止日期 | 业务期间 |
| `duration` | `unit`：分钟、小时、自然日、工作日 | numeric + 单位 | 时长 |
| `choice` | `options`、`multiple` | varchar 或数组 | 选项，选项有稳定 ID |
| `reference` | `target`、`multiple` | 文本 ID | 引用资料或单据 |
| `user` | `multiple` | 文本 ID | 引用用户 |
| `department` | `multiple` | 文本 ID | 引用部门 |
| `file` | `accept`、`maxSize`、`multiple` | 文件 ID 数组 | 附件 |
| `image` | `maxSize`、`multiple` | 文件 ID 数组 | 图片 |
| `signature` | 无 | 文件 ID | 手写签名 |
| `location` | 无 | 经纬度与地址 | 地点 |
| `phone`、`email` | 无 | varchar | 带格式校验的文本 |
| `serial` | `pattern` | varchar | 编号，见 5.4 |

### 3.2 空值语义

| 情况 | 表示 | 说明 |
|---|---|---|
| 有值 | 普通值 | |
| 空 | 存储为 NULL | 未填写或无值 |
| 不适用 | 存储为 NULL，同时字段适用条件为假 | 显示“不适用”，不参与必填检查 |
| 未知 | 存储为 NULL，同时记录在系统列 `sys_unknown` | 只有声明 `allowUnknown` 的字段可用，表示“确认不知道” |
| 零 | 0 | 与空不同 |

表达式规则：

- 算术运算任一操作数为空，结果为空。
- 比较运算任一操作数为空，结果为空。
- 条件判断中，结果为空视为“不成立”。若操作数可能为空，编译器发出警告，要求使用 `为空时` 等函数显式处理。
- 汇总函数忽略空值；全部为空时 `求和` 返回 0，`平均` 返回空。

### 3.3 金额、数量与精度

- 金额和数量运算使用十进制运算。
- 不同币种不能直接相加；需使用汇率能力显式换算。
- 不同单位不能直接相加；需在商品或单位定义中提供换算规则。
- 每个金额或数量字段声明小数位。计算中间结果保留 18 位小数，赋值时按字段的舍入规则处理。
- 舍入方式：`HALF_UP`（四舍五入，默认）、`HALF_EVEN`、`UP`、`DOWN`。
- 汇总舍入点必须声明：先逐行舍入后汇总，或汇总后舍入。默认逐行舍入后汇总。

### 3.4 时间语义

- 每个实例有默认时区，默认 `Asia/Shanghai`。
- `date` 是业务日期；`datetime` 是时间点。
- 时长必须声明单位；工作日时长使用实例的工作日历（见 [D06](D06-process-automation.md)）。
- 比较边界必须明确：`大于`、`大于等于`、`小于`、`小于等于`。
- 相对日期（如“下周一”）在需求阶段就要转成具体规则，例如“提交日期后的第一个周一”，并说明基准时间。

## 4. 表达式语言

### 4.1 用途

表达式用于默认值、计算字段、适用条件、必填条件、约束、动作前提、决策输入和权限条件。

表达式是**纯函数**：只能读取当前上下文中的值，不能写数据，也不能调用外部服务。

### 4.2 文本语法

用户在公式编辑器中看到的是类似 Excel 的语法；存储时为抽象语法树，引用使用元素 ID。

```text
[数量] * [单价]
求和([样品行].[借出数量])
如果([金额] >= 5000, "总经理", "财务")
为空时([客户].[信用额度], 0)
加工作日([提交时间], 3)
且([首次延期], [延期天数] <= 3)
```

| 语法 | 说明 |
|---|---|
| `[字段]` | 当前记录字段 |
| `[关联字段].[字段]` | 沿引用读取，最多三层 |
| `[明细].[字段]` | 明细集合，只能用于汇总或集合函数 |
| `[@当前用户]`、`[@当前部门]`、`[@今天]`、`[@现在]` | 上下文值，彩排时由模拟上下文提供 |
| `+ - * /` | 算术 |
| `= <> > >= < <=` | 比较 |
| `且`、`或`、`非` | 逻辑，也接受 `AND`、`OR`、`NOT` |
| `&` | 文本连接 |

### 4.3 内置函数

| 类别 | 函数 |
|---|---|
| 逻辑 | 如果、多条件、为空、不为空、为空时、属于 |
| 数学 | 舍入、向上舍入、向下舍入、绝对值、最大、最小 |
| 文本 | 长度、左、右、包含、替换、大写、小写、去空格、格式化 |
| 日期 | 年、月、日、星期、日期差、加天、加月、月初、月末、期间 |
| 工作日 | 是工作日、加工作日、工作日数 |
| 集合 | 求和、计数、平均、最大值、最小值、存在、全部满足、去重计数 |
| 组织 | 部门负责人、上级部门、属于部门、拥有角色 |
| 转换 | 转文本、转数字、转日期、单位换算 |

函数在设计器中同时有中文名和英文名。只开放可以在公式和可视化编辑器之间无损互转的函数。

### 4.4 集合与关联的限制

- 集合函数只能作用于：当前记录的明细、通过引用反查的关联记录、账户余额和分配记录。
- 反查关联记录时必须有引用字段，编译器据此生成索引。
- 不能写任意循环或递归。
- 关联读取最多三层。需要更深层时，先在中间模块定义计算字段。

## 5. 资料与单据

### 5.1 结构

```json
{
  "id": "ent_LOANORDER1",
  "kind": "entity",
  "key": "loan_order",
  "name": "借样单",
  "entityType": "document",
  "numbering": { "field": "fld_LOANNO0001", "pattern": "JY{yyyy}{seq:4}", "reset": "yearly" },
  "titleField": "fld_LOANNO0001",
  "ownership": { "ownerDefault": "currentUser", "deptDefault": "currentDepartment" },
  "fields": ["fld_CUSTOMER01", "fld_WAREHOUSE1", "fld_RETURNDATE"],
  "details": ["ent_LOANLINE01"],
  "stateDimensions": ["sta_ISSUESTATE"],
  "aiHint": "客户借走试用的样品。用户说借样、试用、样灯时通常指这里"
}
```

| `entityType` | 含义 | 说明 |
|---|---|---|
| `master` | 资料 | 客户、商品、仓库 |
| `document` | 单据 | 报销单、借样单、销售订单 |
| `detail` | 明细 | 必须有 `parent`；一个父记录可以有多个不同用途的明细 |
| `tree` | 树形资料 | 有上级记录，如商品分类、费用科目 |

系统字段由平台自动提供，不在 `fields` 中声明，见 [D03](D03-data-storage.md)。

### 5.2 字段

```json
{
  "id": "fld_OUTQTY0001",
  "kind": "field",
  "key": "out_qty",
  "name": "在外数量",
  "parent": "ent_LOANLINE01",
  "type": "quantity",
  "typeParams": { "unitField": "fld_UNIT000001", "scale": 0 },
  "required": false,
  "derivation": {
    "mode": "stored",
    "expr": "账户余额(样品保管, 商品 = [商品], 保管方 = [@父记录].[客户], 来源行 = [@本行], 桶 = 在外)"
  }
}
```

| 属性 | 说明 |
|---|---|
| `type`、`typeParams` | 类型与参数 |
| `required` | `true`、`false` 或条件表达式 |
| `default` | 新建时的默认值表达式 |
| `applicable` | 适用条件；不适用时值清空 |
| `unique` | `{ scope: "global" \| "parent" \| 字段列表, normalize: "trim" \| "ignoreCase" }` |
| `validators` | 内置校验器，如手机号、邮箱、统一社会信用代码、身份证号、长度、正则（受限） |
| `derivation` | 计算方式，见 5.3 |
| `allowUnknown` | 是否允许标记“未知” |
| `sensitive` | 敏感级别：`none`、`personal`、`confidential`；用于掩码和 AI 外发控制 |
| `readonly` | 只能由动作或系统修改 |

正则校验使用不含回溯的正则引擎语义，长度不超过 200 字符。

### 5.3 计算字段

| 模式 | 含义 | 例子 |
|---|---|---|
| `live` | 查询时计算，不存储 | 距离到期天数 |
| `stored` | 依赖变化时重算并存储 | 订单金额、在外数量 |
| `snapshot` | 在指定时点取值后固定 | 下单时的商品单价 |

`snapshot` 必须声明时点：`onCreate`、`onAction:{动作ID}`，或 `onStateEnter:{状态值}`。`stored` 字段由引擎在同一事务中重算（见 [D04](D04-runtime-engine.md)）。

### 5.4 编号规则

模式中可用：`{yyyy}`、`{yy}`、`{mm}`、`{dd}`、`{seq:n}`、`{字段:key}`、固定文字。重置周期：`never`、`yearly`、`monthly`、`daily`。编号在动作事务中生成，作废不回收。

## 6. 状态维度

一个资料或单据可以有多个状态维度。

```json
{
  "id": "sta_FULFILL001",
  "kind": "stateDimension",
  "key": "fulfillment",
  "name": "履约进度",
  "parent": "ent_SALESORDER",
  "mode": "computed",
  "values": [
    { "id": "v_none", "name": "未交付" },
    { "id": "v_partial", "name": "部分交付" },
    { "id": "v_done", "name": "已交付" }
  ],
  "rule": "多条件(求和([明细].[已交付数量]) = 0, v_none, 全部满足([明细], [已交付数量] >= [数量]), v_done, v_partial)"
}
```

| 模式 | 含义 |
|---|---|
| `controlled` | 只能由动作的效果修改；可声明允许的迁移 |
| `computed` | 由事实计算，不能手工修改 |
| `approval` | 系统审批状态，由流程维护：草稿、审批中、已通过、已驳回、已撤回 |

`controlled` 状态声明：

```json
{
  "mode": "controlled",
  "initial": "v_draft",
  "transitions": [
    { "from": "v_valid", "to": "v_cancelled", "by": ["act_CANCEL0001"] }
  ],
  "terminal": ["v_cancelled", "v_closed"]
}
```

## 7. 约束

```json
{
  "id": "con_RETURNQTY",
  "kind": "constraint",
  "name": "退回数量不能超过在外数量",
  "parent": "act_RETURN0001",
  "condition": "[@输入].[数量] <= [@输入].[行].[在外数量]",
  "message": "只有 {[@输入].[行].[在外数量]} 件在客户处，不能退回 {[@输入].[数量]} 件",
  "severity": "error",
  "timing": "onAction"
}
```

| 属性 | 取值 |
|---|---|
| `parent` | 字段、资料、明细或动作 |
| `severity` | `error` 阻止；`warning` 需用户确认原因后继续 |
| `timing` | `onSave` 保存时、`onAction` 指定动作时、`always` 始终成立 |

`always` 约束只能用于本记录、明细汇总和账户余额，编译器根据它决定在哪些动作中检查。

## 8. 决策

```json
{
  "id": "dec_EXTEND0001",
  "kind": "decision",
  "name": "延期去向",
  "inputs": [
    { "key": "first", "name": "首次延期", "type": "boolean" },
    { "key": "days", "name": "延期天数", "type": "duration", "typeParams": { "unit": "naturalDay" } }
  ],
  "outputs": [
    { "key": "route", "name": "处理方式", "type": "choice", "typeParams": { "options": ["直接办理", "主管审批"] } }
  ],
  "hitPolicy": "unique",
  "rules": [
    { "when": { "first": "= 是", "days": "<= 3" }, "then": { "route": "直接办理" } },
    { "when": { "first": "= 是", "days": "> 3" }, "then": { "route": "主管审批" } },
    { "when": { "first": "= 否", "days": "-" }, "then": { "route": "主管审批" } }
  ]
}
```

| 命中策略 | 含义 | 编译检查 |
|---|---|---|
| `unique` | 每组输入只能命中一行 | 检查重叠和遗漏 |
| `first` | 按顺序命中第一行 | 检查永远不会命中的行和遗漏 |
| `priority` | 按输出优先级取最高 | 检查遗漏 |
| `collect` | 返回全部命中行，可求和、计数或列表 | 检查空结果处理 |

单元格条件支持：比较、区间、列表、`-`（任意）以及受限表达式。

## 9. 账户

账户用于库存、预算、信用额度、保管、积分、名额等需要守恒和不可篡改历史的数量或金额。

```json
{
  "id": "acc_SAMPLECUST",
  "kind": "account",
  "key": "sample_custody",
  "name": "样品保管",
  "dimensions": [
    { "key": "product", "name": "商品", "type": "reference", "target": "ent_PRODUCT001" },
    { "key": "holder_type", "name": "保管方类型", "type": "choice", "options": ["仓库", "客户"] },
    { "key": "holder", "name": "保管方", "type": "reference", "targets": ["ent_WAREHOUSE1", "ent_CUSTOMER01"] },
    { "key": "source_line", "name": "来源借样行", "type": "reference", "target": "ent_LOANLINE01", "optional": true }
  ],
  "measure": { "type": "quantity", "unitFrom": "product.base_unit", "scale": 0 },
  "buckets": [
    { "key": "available", "name": "可用" },
    { "key": "out", "name": "在外" },
    { "key": "inspect", "name": "待检" }
  ],
  "boundaries": ["采购入库", "报废", "转销售"],
  "invariants": ["可用 >= 0", "在外 >= 0", "待检 >= 0"]
}
```

| 概念 | 说明 |
|---|---|
| 维度 | 余额的键。相同维度值组合对应一条余额 |
| 桶 | 同一维度组合下的不同数量类别，如在库、预留、待检 |
| 不变式 | 余额必须始终满足的条件，可以跨桶，如 `在库 - 预留 >= 0` |
| 边界 | 允许数量进出账户的外部来源或去向；不是边界的过账必须守恒 |
| 过账 | 一笔变动：维度、桶、增减量、来源动作、来源记录、冲销关系 |

账户的效果写法见第 12 节，执行与并发见 [D04](D04-runtime-engine.md)。

## 10. 分配

分配用于把一方的数量或金额匹配到另一方，如收款核销应收、发货对应订单行、发票匹配入库。

```json
{
  "id": "alc_RECEIPT01",
  "kind": "allocation",
  "name": "收款核销",
  "demand": { "entity": "ent_RECEIVABLE", "amountField": "fld_RECAMOUNT1" },
  "supply": { "entity": "ent_PAYMENT001", "amountField": "fld_PAYAMOUNT1" },
  "measure": { "type": "money", "currencyMatch": true },
  "matchCondition": "[需求].[客户] = [供给].[客户]",
  "derived": {
    "demandRemaining": "fld_RECREMAIN1",
    "supplyRemaining": "fld_PAYREMAIN1"
  },
  "strategies": ["manual", "oldestFirst"]
}
```

引擎保证：任一方已分配合计不超过其总额；更正通过冲销原分配完成。

## 11. 归属

```json
{
  "id": "asg_CUSTOWNER",
  "kind": "assignment",
  "name": "客户归属",
  "subject": "ent_CUSTOMER01",
  "holder": { "type": "user" },
  "exclusive": true,
  "syncToField": "sys_owner_user",
  "limits": [
    { "name": "每人最多 200 个客户", "scope": "holder", "max": 200, "count": "当前有效归属" }
  ]
}
```

归属记录包含主体、持有人、开始时间、结束时间、原因和来源动作。`exclusive` 表示同一时刻只能有一个持有人。数量上限由引擎原子检查。

## 12. 动作

### 12.1 结构

```json
{
  "id": "act_RETURN0001",
  "kind": "action",
  "key": "return",
  "name": "退回",
  "target": "ent_LOANORDER1",
  "targetMode": "single",
  "inputs": [
    { "key": "line", "name": "样品行", "type": "reference", "target": "ent_LOANLINE01", "scope": "[@记录].[样品行]" },
    { "key": "qty", "name": "数量", "type": "quantity", "typeParams": { "unitFrom": "line.unit" }, "required": true },
    { "key": "location", "name": "去向", "type": "reference", "target": "ent_LOCATION01", "required": true }
  ],
  "preconditions": ["[发出状态] = 已发出"],
  "constraints": ["con_RETURNQTY"],
  "effects": [
    {
      "type": "transfer",
      "account": "acc_SAMPLECUST",
      "from": { "product": "[@输入].[行].[商品]", "holder": "[客户]", "source_line": "[@输入].[行]", "bucket": "out" },
      "to": { "product": "[@输入].[行].[商品]", "holder": "[@输入].[去向].[仓库]", "bucket": "inspect" },
      "quantity": "[@输入].[数量]"
    }
  ],
  "idempotency": { "scope": "request" },
  "confirmation": "standard",
  "aiExposed": true
}
```

| 属性 | 说明 |
|---|---|
| `target` | 动作作用的资料或单据；新建类动作可为空 |
| `targetMode` | `none`、`single`、`batch` |
| `inputs` | 用户或调用方提供的参数 |
| `preconditions` | 执行前必须满足的条件 |
| `constraints` | 执行时检查的约束 |
| `effects` | 有序效果列表，在一个事务中完成 |
| `afterCommit` | 提交后执行的异步效果，如通知、外部调用 |
| `idempotency` | `request`，或业务键表达式 |
| `confirmation` | `none`、`standard`、`strong`；语音和批量操作至少为 `standard` |
| `aiExposed` | 是否可以作为大模型工具；还需管理员授权 |

### 12.2 内置动作

每个资料和单据自动具有 `create` 新建、`update` 修改、`void` 作废、`delete` 删除草稿。业务搭建者可以禁用、改名或增加前提，但不能改变其基本语义。`delete` 只能删除从未提交且没有被引用的草稿记录；其他情况只能作废。

### 12.3 效果类型

| 效果 | 说明 |
|---|---|
| `set` | 设置当前记录字段或受控状态 |
| `create` | 新建记录，可包含明细 |
| `update` | 修改被引用的记录，需要该记录的动作权限或系统授权 |
| `post` | 单边过账，只能用于边界 |
| `transfer` | 账户内守恒转移 |
| `reverse` | 冲销指定过账或指定动作的全部过账 |
| `allocate`、`deallocate` | 分配与冲销分配 |
| `assign`、`unassign` | 开始或结束归属 |
| `startProcess` | 启动流程 |
| `createObligation`、`updateObligation`、`closeObligation` | 义务管理 |
| `forEach` | 对当前记录明细或输入集合逐项执行嵌套效果；集合必须有界 |
| `when` | 条件执行嵌套效果 |
| `decide` | 调用决策并把输出放入上下文 |
| `callCapability` | 调用能力包，必须满足能力合约 |
| `emit` | 发布业务事件，供触发使用 |
| `notify`（仅 `afterCommit`） | 发送站内、企业微信等消息 |
| `external`（仅 `afterCommit` 或流程节点） | 调用外部服务 |

动作中的所有同步效果要么全部生效，要么全部不生效。

## 13. 流程

流程描述需要等待和人员参与的过程。结构见 [D06](D06-process-automation.md)。BDL 中流程声明：

| 属性 | 说明 |
|---|---|
| `target` | 流程所属单据 |
| `startBy` | 启动的动作，如“提交” |
| `nodes` | 人工任务、动作、决策分支、并行、等待、结束 |
| `onApprove`、`onReject`、`onWithdraw` | 结束时执行的动作 |
| `editableFields` | 各人工节点可编辑的字段 |
| `pinVersion` | 默认 `true`，在途实例固定版本 |

## 14. 义务

```json
{
  "id": "obl_RETURNDUE",
  "kind": "obligation",
  "name": "按期归还",
  "source": "ent_LOANLINE01",
  "key": "[@本行]",
  "assignee": "[@父记录].[负责人]",
  "due": "[@父记录].[约定归还]",
  "openWhen": "[在外数量] > 0",
  "completeWhen": "[在外数量] = 0",
  "reminders": [{ "before": "1 自然日" }, { "after": "1 自然日", "escalateTo": "部门负责人([@父记录].[负责部门])" }]
}
```

同一来源和键只有一条有效义务。改期更新原义务并保留历史，不生成重复待办。

## 15. 触发

```json
{
  "id": "trg_POOLBACK1",
  "kind": "trigger",
  "name": "公海回收",
  "on": { "type": "schedule", "cron": "0 0 2 * * *" },
  "select": { "entity": "ent_CUSTOMER01", "where": "日期差([本轮领取时间], [@今天]) >= 7 且 日期差(最大([本轮领取时间], [最近有效跟进]), [@今天]) > 30" },
  "action": "act_RETURNPOOL",
  "actor": { "type": "system", "name": "公海回收任务" },
  "batchSize": 200
}
```

| 触发类型 | 说明 |
|---|---|
| `event` | 动作完成、字段变化、过账、流程结束等业务事件 |
| `schedule` | 定时 |
| `relativeTime` | 相对某记录的时间，如到期前一天 |

触发只能调用动作。系统身份的权限由管理员授予。编译器检查触发链是否可能循环。

## 16. 权限策略

权限策略由主体、操作、数据范围、字段和条件组成，详细规则见 [D05](D05-security-permission.md)。

```json
{
  "id": "pol_SALESLOAN",
  "kind": "policy",
  "effect": "allow",
  "subjects": [{ "type": "role", "id": "role_sales" }],
  "resource": "ent_LOANORDER1",
  "operations": ["read", "create", "action:act_APPLYEXT01"],
  "scope": { "type": "owner" },
  "fields": { "mode": "exclude", "list": ["fld_COSTPRICE1"] }
}
```

## 17. 指标

指标定义统计口径，详细规则见 [D10](D10-metrics-reporting.md)。

| 属性 | 说明 |
|---|---|
| `grain` | 每一行代表什么，如“一张赢单商机” |
| `measure` | 计数、求和、平均等 |
| `timeBasis` | 按哪个业务时间归期，禁止默认使用修改时间 |
| `attribution` | 按当时归属还是当前归属 |
| `filters` | 固定筛选 |
| `dimensions` | 可用于分组的共享维度 |

## 18. 能力引用与业务模式

- 能力引用声明使用哪个能力包、哪个版本以及参数绑定，见 [D11](D11-extension.md)。
- 业务模式实例声明使用的模式和参数，编译时展开为普通元素，展开结果对用户可见。

## 19. 确定性中文说明

编译器为每个构件按模板生成中文说明。模板与语言版本一起管理，生成结果不经过大模型。

| 构件 | 模板示例 |
|---|---|
| 必填条件 | “当{条件}时，{字段}必须填写。” |
| 计算字段 | “{字段}等于{表达式说明}。{保存方式}。” |
| 快照 | “{字段}在{时点}时取{来源}，之后不随来源变化。” |
| 约束 | “{时机}，{条件说明}；不满足时{阻止/提醒}：{提示}。” |
| 决策 | 生成判断表，并逐行说明“当……时，结果为……”。 |
| 动作 | “{角色}可以在{前提}时对{对象}执行{动作}。执行后：{效果列表}。” |
| 转移 | “把{数量}{单位}{物品}从{来源}的{桶}转到{去向}的{桶}。” |
| 义务 | “{对象}满足{开启条件}时，{负责人}应在{期限}前完成{名称}；{完成条件}时自动完成。” |
| 触发 | “{时间/事件}时，系统以{身份}对符合{条件}的{对象}执行{动作}。” |

例如“退回”动作生成：

> 销售和仓管可以在借样单已发出时执行“退回”。需要选择样品行、数量和去向。退回数量不能超过该行在客户处的数量。执行后，把退回数量从客户的“在外”转到去向仓库的“待检”。同一请求重复提交只生效一次。

## 20. 语言版本

- 规范模型中的 `bdl` 字段声明语言版本。
- 语言小版本只增加可选属性；大版本可以改变结构，但必须提供自动升级器。
- 每个语言版本有一套规范测试集，见 [D12](D12-rehearsal-quality.md)。

## 附录 A：BDL 文本语法（待验证）

文本语法用于开发人员审阅和 Git 差异，不是用户主要编辑方式。示例：

```bdl
单据 借样单 {
  客户: 引用 客户 必填
  发货仓: 引用 仓库 必填
  约定归还: 日期 必填
  发出状态: 受控状态(未发出, 已发出) 初值 未发出

  明细 样品行 {
    商品: 引用 商品 必填
    借出数量: 数量(单位 = 商品.基本单位) 必填 > 0
    派生 在外数量 = 账户余额(样品保管, 商品 = 商品, 保管方 = 父记录.客户, 来源行 = 本行, 桶 = 在外)
  }
}
```

文本与规范模型必须可以无损双向转换。是否采用中文关键字在 M1 的 T1.6 决定。

## 附录 B：样品借还完整定义

完整样例在开发任务 T1.5 中写入 `samples/sample-loan/bdl.json`，作为语言、编译器和执行引擎的第一套验收样板。其业务事实与[验收案例库](../04-development-plan.md#附录-a验收案例库)中的 C01、C02 一致。
