# 元数据 DSL 规范 v0.1

> **草案，不能据此直接实现。** [反方评审与纸面设计稿](designer-review.md)指出了库存、审批、权限、时点和迁移等反例。下文“引擎保证”指设计目标，不是已验证行为。样板保留原貌供对照。
>
> 用途：设计器编辑的就是这份定义，运行引擎读取的也是这份定义。
> 原则：只描述**做什么**，不描述**怎么做**。事务、加锁、冲销、权限过滤和公式计算顺序都由引擎保证。
> 格式：样板使用 YAML 编写，便于阅读；平台内部可存为 JSON。标识（key）使用英文，名称（name）使用中文。
> 约束：不提供脚本。新增扩展通过插件提供（见第 15 节）。

---

## 1. 顶层结构

```yaml
app:
  key: crm
  name: 客户管理
  dimensions: [...]     # 跨模块共享维度（报表与指标使用）
  modules: [...]        # 模块
  ledgers: [...]        # 台账
  conversions: [...]    # 单据转换规则
  workflows: [...]      # 审批流程
  automations: [...]    # 自动化
  metrics: [...]        # 指标
  reports: [...]        # 报表/仪表盘
  printTemplates: [...] # 打印模板
```

## 2. 模块

```yaml
- key: customer
  name: 客户
  kind: normal | tree | detail      # detail = 明细模块，必须声明 parent
  parent: sales_order               # 仅 detail 需要
  ai: "企业客户档案。用户说“客户”“公司”“单位”时通常指这里"   # 供语音助理理解
  numbering: { field: code, pattern: "KH{yyyy}{seq:5}", reset: yearly }
  titleField: name                  # 记录标题，用于关联显示、语音匹配和卡片标题
  fields: [...]
  validations: [...]
  linkages: [...]
  stateMachine: {...}
  postings: [...]                   # 台账登记规则
  actions: [...]                    # 按钮
  permissions: [...]
  views: { form, list, detail, card }
  features: { readReceipt: false, comments: true, attachments: true }
```

### 2.1 系统字段（每个模块自动拥有，不需要声明）
| key | 说明 |
|---|---|
| id | 不可猜测的字符串 ID，例如 ULID 加随机后缀；对外只暴露该 ID |
| created_by / created_at / updated_by / updated_at | 审计字段 |
| owner / owner_dept | 负责人和负责部门。新建记录时默认取当前用户和**当前部门** |
| flow_status | 审批状态：草稿、审批中、已通过、已驳回、已撤回 |
| biz_status | 业务状态，在声明状态机后启用 |
| version | 乐观锁版本号 |
| parent_id / line_no | 仅明细模块使用 |

## 3. 字段

```yaml
- key: amount
  name: 金额
  type: <见下表>
  required: true | <表达式>
  unique: true | { scope: [customer] }     # 可按维度组合唯一
  default: <常量或表达式>
  ai: "含税金额，单位元"
  # 按类型附加的属性见下表
```

| type | 附加属性 |
|---|---|
| text / textarea / richtext / phone / email / url / idcard | `maxLength`, `pattern` |
| number / money / percent | `precision`, `min`, `max`, `currency`（money） |
| date / datetime / time / daterange | `granularity` |
| select / multiselect | `options: [{value, label, color}]` 或 `dict: <字典key>` |
| bool | — |
| user / users / dept / depts / role | `scope`（可选范围） |
| **ref**（关联，多对一） | `module`, `display`（显示格式表达式）, `filter`（候选过滤表达式，可以引用 `$form`）, `carry: {本字段: 源字段}`（带出值）, `onDelete: restrict` |
| **lines**（明细，一对多） | `module`（一个 detail 模块）, `minRows`, `maxRows` |
| **rollup**（汇总） | `source: <模块>.<关联字段>`, `fn: sum/count/max/min/avg`, `field`, `where` |
| **lookup**（引用，不存储） | `path: customer.address` |
| **formula**（计算，物理存储） | `expr`, `mode: snapshot（只在指定时机计算）/ live（依赖变化即重算）`, `when: [create, submit]`（snapshot 时使用） |
| image / file / signature | `max`, `camera: true`, `watermark: true` |
| location / barcode | — |
| serial | 编号字段，由模块的 `numbering` 生成 |

## 4. 表达式语言（类 Excel）

- **引用：** 本记录字段写作 `amount`；关联路径写作 `customer.level`；明细集合写作 `lines`；在明细上下文中，用 `parent.xxx` 访问主表字段。
- **上下文：** `$user`（当前用户）、`$dept`（当前部门）、`$today`、`$now`、`$old.<字段>`（保存前的旧值）、`$form`（表单中尚未保存的值）。
- **运算符：** `+ - * / & = <> > < >= <= AND OR NOT`
- **函数（首批）：**
  - 逻辑：`IF`, `IFS`, `SWITCH`, `ISBLANK`, `COALESCE`
  - 数学：`ROUND`, `ABS`, `MIN`, `MAX`
  - 文本：`CONCAT`, `LEFT`, `RIGHT`, `LEN`, `CONTAINS`
  - 日期：`DATEDIF`, `ADDDAYS`, `YEAR`, `MONTH`, `EOMONTH`
  - 工作日：`WORKDAYS(开始, 结束)`, `ADDWORKDAYS(日期, n)`，均读取公共假期设置
  - 集合：`SUM(lines.amount)`, `COUNT(lines)`, `ANY(lines, 条件)`, `ALL(lines, 条件)`, `UNIQUE(lines.product)`
  - 跨模块查询：`LOOKUP(模块, 返回字段, 条件)`, `SUMIF(模块, 字段, 条件)`, `COUNTIF(模块, 条件)`
  - 台账：`BALANCE(台账, 维度映射, 度量)`
  - 组织：`DEPT_LEADER(部门)`, `IN_DEPT(用户, 部门, 含下级)`, `HAS_ROLE(用户, 角色)`
- **约束：** 不允许自定义函数、lambda 或循环。这样才能保证公式与可视化积木双向转换；新增函数只能通过插件。

## 5. 规则

```yaml
validations:
  - name: 结束时间晚于开始时间
    when: [save]                       # save | submit | transition:<转换key>
    expr: end_at > start_at
    message: "结束时间必须晚于开始时间"
  - builtin: no_overlap                # 内置规则：时间区间不重叠
    params: { start: start_at, end: end_at, groupBy: [room], where: "biz_status <> 'cancelled'" }
    message: "该会议室此时间段已被预订"

linkages:                              # 表单交互规则
  - when: type = 'travel'
    show: [destination, travel_days]
    require: [destination]
  - when: flow_status <> 'draft'
    readonly: all
```

## 6. 状态机

```yaml
stateMachine:
  initial: draft
  states:
    - { key: draft, name: 草稿 }
    - { key: confirmed, name: 已确认 }
    - { key: closed, name: 已关闭, final: true }
  transitions:
    - key: confirm
      from: [draft]
      to: confirmed
      button: 确认
      allow: { roles: [销售] }              # 也可以写 owner: true
      approval: order_approval              # 可选：先走审批，通过后才完成状态流转
      validate: [...]                       # 状态流转前的额外校验
      do: [...]                             # 状态流转同一事务内执行的步骤（见第 9 节）
  auto:                                     # 自动流转：每次保存或台账变化后重新评估条件
    - { from: [confirmed, partial], to: partial, when: "ANY(lines, shipped_qty > 0) AND ANY(lines, shipped_qty < qty)" }
```

## 7. 台账

```yaml
ledgers:
  - key: stock
    name: 库存
    dimensions: [{ key: product, ref: product }, { key: warehouse, ref: warehouse }]
    measures:   [{ key: qty, name: 数量, precision: 2 }]
    allowNegative: false
    alerts: [{ when: "qty < product.safety_stock", notify: { roles: [采购] } }]

# 在模块中声明登记规则
postings:
  - ledger: stock
    on: transition:post                 # 提交、审批通过或指定状态流转时登记
    foreach: lines                      # 每条明细登记一次
    dims: { product: line.product, warehouse: parent.warehouse }
    delta: { qty: "-line.qty" }
    reverseOn: [transition:void]        # 发生这些状态流转时自动生成反向流水
```

引擎保证：
1. 同一次操作中的所有登记，都与该操作在**同一事务**内执行。
2. 按维度组合排序后加行锁，避免死锁和超扣。
3. 余额不足时整单失败，并返回具体明细行。
4. 冲销时只追加反向流水，不修改或删除原流水。
5. 同一来源记录、同一触发点只登记一次，保证幂等。
6. 余额可以随时由流水重算核对。

## 8. 单据转换

```yaml
conversions:
  - key: order_to_outbound
    name: 生成出库单
    from: sales_order
    to: outbound
    allowWhen: "biz_status IN ('confirmed','partial')"
    header: { customer: customer, warehouse: warehouse, source_order: id }
    lines:
      from: lines
      to: lines
      map: { product: product, qty: "qty - shipped_qty", price: price, source_line: id }
      selectable: true                  # 用户可以勾选明细并修改数量
      qtyField: qty
      remaining: "qty - shipped_qty"    # 剩余可转换数量
      overflow: false                   # 不允许超量
    writeback:                          # 目标单据在何时回写来源单据
      on: transition:post
      reverseOn: [transition:void]
      set: { "source_line.shipped_qty": "+line.qty" }
```

引擎保证：回写与目标单据状态流转在同一事务内完成；检查超量时会给来源明细行加锁。

## 9. 步骤（自动化、按钮和状态流转共用）

| step | 参数 | 事务 |
|---|---|---|
| query | module, where, orderBy, limit → 输出列表 | 读 |
| create | module, values | 是 |
| update | target（记录或列表）, set | 是 |
| delete | target | 是 |
| transition | target, transition | 是 |
| convert | conversion, source | 是 |
| post | ledger, dims, delta | 是 |
| foreach | items, steps | 继承事务 |
| if | cond, then, else | 继承事务 |
| notify | to, title, content, channels | 提交后执行 |
| start_approval | workflow, target | 是 |
| assign | target, field, strategy（round_robin / least_load）, pool | 是 |
| plugin | plugin, params | 按插件声明 |
| wait | duration / until | 拆分事务 |

失败语义：一个触发的所有写入步骤在同一事务中执行，任一步失败即整体回滚。`notify` 和外部插件在提交后执行，失败时自动重试并记录日志。

## 10. 自动化

```yaml
automations:
  - key: return_to_pool
    name: 30 天未跟进退回公海
    trigger: { type: schedule, cron: "0 2 * * *" }
    # 其他 trigger.type: created / updated / field_changed / transition / approval_event /
    #                     date_relative(field, offset) / ledger_alert / button / webhook / plugin
    steps:
      - query: { module: customer, where: "owner IS NOT NULL AND DATEDIF(last_followup_at, $today) > 30", as: list }
      - update: { target: list, set: { owner: null, pool_reason: "'超30天未跟进'" } }
    runAs: system
```

## 11. 审批流程（钉钉式节点树）

```yaml
workflows:
  - key: expense_approval
    name: 报销审批
    module: expense
    nodes:
      - approver: { name: 部门负责人, who: { deptLeader: { of: initiator_dept, level: 1 } }, mode: or }
      - branch:
          - when: total > 5000
            nodes:
              - approver: { name: 总经理, who: { role: 总经理 }, mode: or }
          - else: []
      - approver:
          name: 财务审核
          who: { role: 财务 }
          mode: or
          fieldPerms: { actual_amount: edit, "*": read }
      - cc: { who: { field: owner } }
    options: { allowWithdraw: true, allowAddSign: true, returnTo: any, autoApproveSameUser: true }
    onApproved:  [{ transition: approve }]
    onRejected:  [{ transition: reject }]
```

审批人来源：指定人员、角色、部门负责人（逐级/第 N 级/直到某级）、表单字段中的人员、发起人自选、插件。

## 12. 权限

```yaml
permissions:
  - who: { role: 销售 }                      # role / user / dept / deptLeader / allUsers / anonymous
    can: [view, create, edit, export, "action:claim"]
    scope: owner                             # all / owner / creator / dept / deptTree / participated / expr
    fields: { cost_price: hidden }
  - who: { deptLeader: true }
    can: [view, edit, export]
    scope: deptTree
  - who: { role: 销售 }
    can: [view, "action:claim"]
    scope: { expr: "owner IS NULL" }         # 公海客户：所有销售可见、可领取
```

规则之间取**并集**，字段权限取**最宽松**的结果。列表、详情、导出、报表、附件、API 和语音助理统一经过该权限引擎。

## 13. 界面

```yaml
views:
  form:
    layout:
      - section: { title: 基本信息, columns: 2, items: [name, phone, level, owner] }
      - lines: { field: lines, columns: [product, qty, price, amount], mobile: card }
      - tabs: [{ title: 附件, items: [attachments] }]
  list:
    - key: default
      type: table                                # table / kanban / calendar / gantt / map
      columns: [code, name, level, owner, last_followup_at]
      filters: [level, owner, last_followup_at]
      quickFilters: [{ name: 我的, where: "owner = $user" }, { name: 公海, where: "owner IS NULL" }]
      sort: [{ field: last_followup_at, desc: true }]
      batchActions: [transfer, claim]
      summary: { amount: sum }
  detail:
    header: [name, level, owner]
    sections: [...]
    related: [{ module: followup, via: customer }, { module: opportunity, via: customer }]
    timeline: true
  card:                                          # cell
    title: name
    subtitle: "CONCAT(level, ' · ', owner.name)"
    tags: [level]
    fields: [phone, last_followup_at]
    image: logo
```

PC 和手机共用同一份界面定义：手机端自动把表单改成单列，把列表切换为 `card` 模板，把明细切换为卡片模式。只有确有必要时，才在 `mobile:` 中单独覆盖。

## 14. 指标与报表

```yaml
dimensions:                     # 应用级共享维度：不同来源都映射到同一组维度，才能放在一起对比
  - { key: month, type: month }
  - { key: dept,  type: dept }
  - { key: user,  type: user }

metrics:
  - key: won_amount
    name: 赢单金额
    source: opportunity
    measure: "SUM(amount)"
    filter: "biz_status = 'won'"
    dims: { month: won_date, dept: owner_dept, user: owner }
  - key: target_amount
    name: 目标金额
    source: sales_target
    measure: "SUM(amount)"
    dims: { month: month, dept: dept, user: user }
  - key: completion
    name: 目标完成率
    expr: "won_amount / target_amount"          # 由其他指标派生
    format: percent

reports:
  - key: perf
    name: 业绩达成
    type: chart                                  # chart / table / pivot / kpi / dashboard
    chart: bar_line
    metrics: [won_amount, target_amount, completion]
    rows: [dept]
    filters: [{ dim: month, default: this_year }]
```

引擎先**按来源分别聚合到共享维度，再合并结果**，避免一对多关联导致目标金额被重复累加。

## 15. 插件引用

插件通过 manifest 声明后，可以在下面这些位置使用：
- 字段：`type: plugin:<id>`
- 函数：在表达式中使用 `PLUGIN_FN(...)`
- 校验：`builtin: plugin:<id>`
- 步骤：`plugin: <id>`
- 触发器：`trigger.type: plugin:<id>`
- 审批人来源：`who: { plugin: <id> }`

---

## 16. 手写样板时发现的能力需求与候选表达（v0.1 修订记录）

### 16.1 原始规范中已经补入的能力
| # | 发现 | 补入方式 |
|---|---|---|
| G1 | 订单的“部分发货/已完成”状态由明细发货数量决定，无法通过按钮表达 | 状态机增加 `auto` 自动流转 |
| G2 | 年假需要每年按人员发放额度，没有来源单据 | 新增 `post` 步骤，台账也可以由自动化登记 |
| G3 | 预算需要初始额度 | 用“预算设置”模块的 posting 增加余额，不需要特殊机制 |
| G4 | 联系人只能选择当前客户下的联系人 | `ref.filter` 可以引用 `$form` |
| G5 | 明细中的商品不能重复 | 增加集合函数 `UNIQUE(lines.product)` |
| G6 | 业绩与目标对比时，目标会重复累加 | 引入共享维度和分来源聚合 |
| G7 | 价格表找不到时使用商品标准价 | `COALESCE(LOOKUP(...), product.price)` |
| G8 | 财务审批节点只能修改个别字段 | 审批节点增加 `fieldPerms` |
| G9 | 公海客户所有销售都可见，但只能看到部分字段 | 权限条件使用 `scope.expr`，并结合字段权限 |
| G10 | 审批通过后需要推动业务状态流转 | 增加 `onApproved` 和 `onRejected` 步骤 |

### 16.2 OA 样板发现
| # | 发现 | 补入方式 |
|---|---|---|
| G11 | 审批通过或驳回等流转不能显示为按钮 | 状态流转增加 `system: true`，只能由审批或自动化触发 |
| G12 | 年假发放需要遍历用户并读取入职日期 | 内置模块 `$users`、`$depts`、`$schedule`、`$todo` 可以被查询，也**可以扩展字段**（见 G16） |
| G13 | 公文签发后才能分配文号，否则会断号 | `numbering.assignOn` |
| G14 | 只有年假需要扣减余额 | posting 增加 `when` 条件 |
| G15 | 需要“待我审批”列表筛选 | 内置筛选宏 `$pendingForMe`、`$participated` |

### 16.3 CRM 样板发现
| # | 发现 | 补入方式 |
|---|---|---|
| G16 | 日程需要关联客户，用户需要入职日期 | `extend: true` 支持给内置模块或其他应用的模块追加字段，原模块定义不受影响 |
| G17 | 领取、退回公海、转移等操作不属于状态流转 | 增加 `actions`：`scope: form / record / batch`，并支持 `visibleWhen`、`validate`、`input` 弹窗参数和 `setForm` 表单填充 |
| G18 | 联系人的权限应跟随所属客户 | `scope: { inherit: <关联字段> }` |
| G19 | 同一用户对“自己的客户”能看到电话，对“公海客户”不能看到电话 | **字段权限按记录计算**：取命中该记录的规则的并集 |
| G20 | 需要在拜访前由 AI 汇总客户近况 | 内置 `ai_summary` / `ai_extract` 步骤，可接入已配置的大模型 |
| G21 | 赢单率需要按“进入赢单状态的时间”统计 | 引擎自动记录状态流转历史；新增函数 `STATE_TIME('won')` |
| G22 | 语音一句话需要同时新建客户、联系人和拜访记录 | 引擎提供**复合提交**：多条记录及相互引用在同一事务中提交（供 AI 和导入使用） |

### 16.4 销售与库存样板发现
| # | 发现 | 补入方式 |
|---|---|---|
| G23 | 订单需要引用 CRM 客户，并追加信用额度字段 | 支持跨应用引用 `crm.customer` 和跨应用 `extend` |
| G24 | 信用占用不能超过客户额度，但超额审批通过后允许超出 | 台账增加 `limit`（上限表达式）；posting 增加 `enforceLimit` 条件 |
| G25 | 只有超出信用额度时才需要审批 | 状态流转支持 `approval: { workflow, when }` 条件审批 |
| G26 | 实盘与过账之间可能发生出入库 | **原样板有反例。** 用旧实盘数覆盖过账时的余额会抹掉之后的出入库。需定义盘点截止点，核对截止后移动；时序不明时不能直接过账。 |
| G27 | 盘点需要带出账面库存，库存报表需要使用余额 | 台账可以作为只读数据源：`$ledger.stock` |
| G28 | 价格在下单时取值，之后价格表变化不影响；允许手工改价 | 公式字段支持 `snapshot` + `when: [create, field_changed:x]` + `editable` |
| G29 | 明细中的“当前库存”只显示，不存储 | 公式字段支持 `virtual: true` |
| G30 | 低于成本价时只提示，不禁止 | 校验支持 `level: warn` |
| G31 | 关闭订单时释放未发货金额 | 集合函数支持表达式形式：`SUM(lines, (qty - shipped_qty) * price)` |
| G32 | 手机扫码选择商品 | 关联字段支持 `scan: barcode` |
| G33 | 回写来源订单后，订单状态要自动推进 | 回写完成后，引擎在同一事务中重新评估来源记录的 `auto` 流转 |
| G34 | 表单动作需要用查询结果批量生成明细 | `setForm.lines.from + map` |

**结论修订：** 34 个条目记录了需求和候选设计，不代表 34 个问题已经解决。写得出样例、能无歧义执行、业务人员能独立改对是三项不同的要求。当前不能认定这套原语对 OA、CRM 或进销存已经闭合。

## 17. 仍待解决的问题
| # | 问题 | 倾向方案 |
|---|---|---|
| Q1 | 汇总字段（rollup）应同步更新还是异步更新 | 同一事务内同步更新，否则单据校验会读到旧值；大数据量时再优化 |
| Q2 | `live` 公式引用其他模块的字段时，源数据变化后如何反向找到受影响记录 | 发布时建立依赖索引；变化时异步重算，并标记“计算中” |
| Q3 | 模块发布时字段类型发生变化 | 只允许兼容变更，例如文本加长、数字转文本；不兼容变更需要新建字段并迁移数据 |
| Q4 | 在途审批使用哪个流程版本 | 继续使用发起时的流程版本；新单据使用新版本 |
| Q5 | 语音助理如何复用 DSL | `ai` 描述 + 字段类型 + 权限会自动生成工具定义；状态流转、动作按钮也会成为可调用动作 |
| Q6 | 半天假（上午/下午） | 新增函数 `LEAVEDAYS(开始日期, 开始时段, 结束日期, 结束时段)`；或者引入工作时间日历，按小时计算 |
| Q7 | 跨应用引用会形成应用之间的依赖 | 发布或卸载时检查依赖；应用模板安装时自动安装依赖应用 |

---

## 18. DSL → 设计器映射（易用性评估）

关键判断：**DSL 是给引擎读的；业务人员看到的是向导和自然语言界面，永远不会看到 YAML。**

| DSL 构件 | 设计器 | 业务人员看到的界面 | 层级 |
|---|---|---|---|
| fields / lines / ref | 表单设计器 | 从左侧拖入字段，右侧填写属性；拖入“明细表”后在其中继续拖字段 | L1 |
| ref.carry / ref.filter | 表单设计器 · 关联字段属性 | “选择客户后，自动带出 [地址] → [收货地址]”；“只显示满足条件的记录：[所属客户] 等于 [本表单.客户]” | L1 |
| rollup | 表单设计器 · 汇总字段 | “统计 [跟进记录] 中 [跟进时间] 的 [最大值]” | L1 |
| formula | 公式编辑器 | 字段以标签显示，支持函数补全和实时试算；也可以切换为积木 | L2 |
| LOOKUP 类公式 | **查表取值向导** | “从 [价格表] 中找到 商品=本行商品、等级=客户等级、日期在有效期内的 [价格]；找不到时用 [商品.标准售价]” | L2 |
| validations | 规则面板 | 内置规则勾选 + 条件积木 + 提示语；可以选择“禁止”或“仅提示” | L1/L2 |
| linkages | 规则面板 | “当 [类型] 等于 [差旅] 时，显示并必填 [目的地]” | L1 |
| numbering | 编号规则设计器 | 拼积木：[固定文字] [年份] [流水号 4 位]，并选择重置周期，实时预览 | L1 |
| stateMachine | **状态流设计器** | 画布上画状态卡片并连线，点连线设置按钮名、谁能点、前置条件和执行动作 | L2 |
| workflows | 审批流设计器 | 钉钉式竖向卡片 | L1 |
| actions | 按钮设计器 | “新增按钮 → 显示在哪里 → 点击后弹窗填写什么 → 执行哪些步骤” | L2 |
| automations | 自动化设计器 | “当……如果……就……”卡片，支持试运行 | L2 |
| ledgers + postings | **台账向导** | 选择模板，例如库存、预算、额度、积分、余额；再选择“哪张单据、哪个状态时、对每条明细、按 [商品] [仓库]、[减少] [数量]” | L2 |
| conversions | **单据转换向导** | “从 [销售订单] 生成 [出库单]”，左右两栏字段连线映射，并勾选“控制数量不超过 [数量 − 已发货]”和“出库后回写 [已发货数量]” | L2 |
| permissions | 权限矩阵 | 行是角色或人员，列是操作；数据范围用下拉选择，字段权限在单独的标签页中设置 | L1 |
| views.list / card | 列表设计器 | 所见即所得表格，可以拖动列，切换看板或日历；卡片模板拖字段到卡片位置 | L1 |
| metrics / reports | 报表设计器 | 先在指标库中定义口径（L2），再拖入指标和维度生成图表（L1） | L1/L2 |
| printTemplates | 打印设计器 | 上传 Word 模板并插入字段，或用所见即所得画布设计 | L1 |

### 让 L2 能被业务人员掌握的三种手段
1. **场景化向导，而不是通用编辑器。** 台账、单据转换、查表取值都用“填空句式”配置，业务人员只需要回答业务问题。
2. **应用模板自带范例。** 安装 OA、CRM、进销存模板后，所有 L2 配置都有现成样例，业务人员照着修改，比从零配置容易得多。
3. **AI 生成配置。** 例如用户说“出库时扣库存，库存不够就不让出库”，AI 先生成台账和登记规则草稿，再由向导展示给用户确认。
