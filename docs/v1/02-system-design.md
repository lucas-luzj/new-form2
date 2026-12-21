# 02 系统设计

**基线 v1.0 · 2026-12-21**

本文给出系统的总体结构、模块划分和必须遵守的原则。各核心的具体设计见[详细设计索引](03-detailed-design/README.md)。

## 1. 架构总览

### 1.1 五层定义

```mermaid
flowchart LR
    A["L0 业务蓝图<br/>对话 · 资料 · 示例 · 待决问题"] --> B["L1 业务定义 BDL"]
    B --> D["编译器"]
    C["L2 体验定义 XDL"] --> D
    D --> E["L3 中间表示 IR"]
    E --> F["L4 发布包"]
    F --> G["业务执行引擎"]
    F --> H["界面渲染器"]
    G --> I[(PostgreSQL)]
    H --> G

    style B fill:#dbeafe,stroke:#2563eb
    style C fill:#ede9fe,stroke:#7c3aed
    style F fill:#d1fae5,stroke:#059669
```

| 层 | 内容 | 生成方式 | 可否执行 |
|---|---|---|---|
| L0 业务蓝图 | 术语、参与者、场景、示例、来源、待决问题 | 用户与大模型 | 否 |
| L1 业务定义 | 资料、单据、动作、规则、账户、流程、权限、指标 | 用户确认，大模型可起草 | 编译后执行 |
| L2 体验定义 | 菜单、工作台、页面、组件、术语、交互方式 | 自动生成后由用户调整 | 渲染后使用 |
| L3 中间表示 | 类型完整的语义图、依赖图、执行计划 | 编译器 | 是 |
| L4 发布包 | IR、数据库迁移、SQL 模板、权限计划、界面、AI 工具、测试结果 | 编译器，发布人批准 | 是 |

### 1.2 运行结构

```mermaid
flowchart TB
    subgraph CLIENT["访问端"]
        PC[电脑浏览器]
        MOBILE[手机浏览器]
        IM[企业微信等]
        EXT[外部接口]
    end

    subgraph WEB["前端 Vue 3"]
        STUDIO[设计中心]
        APPS[应用运行端]
        ASSIST[助手]
        ADMIN[管理中心]
        RENDER[共享渲染器与组件库]
    end

    subgraph SERVER["后端 Spring Boot 模块化单体"]
        API[接口层]
        DESIGN[设计服务]
        COMPILER[编译器]
        RUNTIME[执行引擎]
        PROCESS[流程与自动化]
        SECURITY[身份与权限]
        AI[大模型与语音]
        EXTENSION[扩展与能力]
        PLATFORM[平台服务]
    end

    subgraph STORE["存储与外部服务"]
        PG[(PostgreSQL)]
        FILES[(文件存储)]
        LLM[大模型]
        ASR[语音识别]
        CHANNEL[企业微信等渠道]
    end

    CLIENT --> WEB --> API
    EXT --> API
    API --> DESIGN & RUNTIME & AI & PLATFORM
    DESIGN --> COMPILER
    RUNTIME --> SECURITY & PROCESS & EXTENSION & PLATFORM
    PROCESS --> RUNTIME
    AI --> DESIGN & RUNTIME
    SERVER --> PG
    PLATFORM --> FILES & CHANNEL
    AI --> LLM & ASR
```

## 2. 不可违反的原则

| 编号 | 原则 | 具体要求 |
|---|---|---|
| P1 | 业务定义是唯一事实来源 | 页面、导入、语音、接口、报表和 AI 工具都从已发布的定义生成 |
| P2 | 所有写入经过动作引擎 | 页面保存、导入、流程、触发、语音、接口均调用同一个动作执行入口 |
| P3 | 默认不授权 | 没有明确授予的读取、修改、执行、导出、语音权限一律不可用 |
| P4 | 后端是最终裁判 | 前端提示只为体验，权限、校验和计算必须由后端执行 |
| P5 | 短事务与长流程分离 | 一个动作是一个短数据库事务；审批、等待和外部调用由流程和发件箱处理 |
| P6 | 事实不可篡改 | 库存、资金、保管等变化用过账和冲销表达，不覆盖历史 |
| P7 | 发布包不可变 | 修改定义只能产生新版本；已办业务记录使用的版本可追溯 |
| P8 | 界面不能改变业务 | XDL 只能引用已发布的字段和动作，不能定义业务效果 |
| P9 | 大模型不越过编译器 | 大模型只能提交补丁和动作提议，不能生成可直接执行的 SQL、代码或 IR |
| P10 | 彩排与正式执行同源 | 彩排使用相同的执行计划，只替换时钟、数据和外部网关 |
| P11 | 不提供任意脚本 | 特殊需求通过业务模式或带合约的插件扩展 |
| P12 | 模块单向依赖 | 各后端模块只能通过公开接口调用，禁止循环依赖和跨模块直接访问表 |

## 3. 技术选型

| 领域 | 选择 | 说明 |
|---|---|---|
| 后端语言 | Java LTS | M0 确定 21 或 25；以 Spring Boot 当时支持的版本为准 |
| 后端框架 | Spring Boot | 模块化单体；使用 ArchUnit 或 Spring Modulith 检查模块依赖 |
| 构建 | Maven | 单仓库、多模块 |
| 数据库 | PostgreSQL 16 或以上 | 业务表、元数据、流程、任务队列、发件箱都放在同一个数据库 |
| 平台表迁移 | Flyway | 只管理平台固定表 |
| 动态 SQL | jOOQ 开源版 | 根据发布包生成参数化 SQL；不接受外部 SQL |
| 表达式解析 | ANTLR 4 | 用于公式文本；运行时执行编译后的表达式树 |
| 认证 | Sa-Token 或 Spring Security | M0 确定；权限判断由自研权限引擎负责 |
| 流程 | 自研流程运行时 | 见 ADR-010 |
| 前端 | Vue 3、TypeScript、Vite、Pinia、Vue Router | 单个前端工程，按功能分包 |
| 组件库 | Element Plus | 电脑和手机共用；手机端自封装卡片列表、底部选择器、单列表单 |
| 图表 | ECharts | 报表与工作台 |
| 流程编辑 | Vue Flow 等 | M9 前评估 |
| 大模型框架 | LangChain4j 或 Spring AI | M0 确定；所有模型调用通过平台适配层 |
| 语音识别 | 云服务或 FunASR / SenseVoice | 通过适配层配置 |
| 文件预览、文档生成 | kkFileView、poi-tl 等 | 在相应任务中评估 |
| 测试 | JUnit 5、Testcontainers、Vitest、Playwright | 后端集成测试必须使用真实 PostgreSQL |
| 部署 | Docker Compose | Nginx、应用、PostgreSQL；文件存储可选本地或 S3 兼容存储 |

所有第三方组件在引入前检查许可证、维护状态和替换成本。

## 4. 代码仓库结构

```text
new-form2/
├── docs/                     正式文档
├── backend/
│   ├── pom.xml
│   ├── app/                  Spring Boot 启动、配置、接口装配
│   ├── common/               基础类型、错误、ID、时间、金额、工具
│   ├── definition/           BDL/XDL 规范模型、序列化、蓝图
│   ├── compiler/             校验、规范化、IR、计划生成、中文说明
│   ├── runtime/              动作、查询、表达式、账户、分配、事件
│   ├── security/             身份、组织、权限
│   ├── process/              流程、义务、触发、日历、任务调度
│   ├── versioning/           草稿、变更集、发布、迁移
│   ├── reporting/            指标、报表查询
│   ├── simulation/           彩排沙箱、模拟时钟、案例库
│   ├── ai/                   模型与语音适配、工具、提议
│   ├── extension/            SPI、插件加载、能力注册
│   ├── platform/             文件、消息、审计、导入导出、渠道
│   └── plugins/              官方插件和能力包
├── frontend/
│   ├── package.json
│   └── src/
│       ├── core/             接口、认证、状态、工具
│       ├── render/           XDL 渲染器和运行时组件
│       ├── components/       字段组件、关联选择、明细、签名等
│       ├── studio/           设计中心
│       ├── apps/             员工使用端、工作台
│       ├── mobile/           手机专用组件和布局
│       ├── assistant/        助手与语音
│       └── admin/            管理中心
├── samples/                  BDL 样板应用和验收案例
├── deploy/                   Docker Compose、Nginx、备份脚本
└── tools/                    开发辅助脚本
```

## 5. 后端模块与依赖

```mermaid
flowchart BT
    common --> definition
    common --> security
    definition --> compiler
    common --> runtime
    compiler --> runtime
    security --> runtime
    extension --> runtime
    runtime --> process
    runtime --> reporting
    runtime --> simulation
    compiler --> versioning
    runtime --> versioning
    runtime --> ai
    versioning --> ai
    runtime --> platform
    process & reporting & simulation & versioning & ai & platform --> app
```

箭头表示被依赖方向，例如 `compiler` 依赖 `definition`。`runtime` 需要启动流程、发送消息时，只调用自己声明的接口（如 `ProcessStarter`、`OutboxWriter`），由 `process` 和 `platform` 实现，避免循环依赖。

| 模块 | 职责 | 不得做的事 |
|---|---|---|
| common | ID、金额、数量、时间、错误、结果类型 | 依赖业务模块 |
| definition | 规范模型、JSON 读写、模型元素、蓝图 | 访问数据库业务表 |
| compiler | 规范化、校验、诊断、IR、计划、中文说明 | 执行业务动作 |
| security | 用户、部门、角色、会话、权限求值 | 写业务数据 |
| runtime | 动作执行、查询、账户、分配、派生字段、事件 | 解释未编译的原始定义 |
| process | 流程实例、任务、义务、触发、日历、调度 | 绕过 runtime 修改业务表 |
| versioning | 草稿、变更集、发布、迁移和生效 | 修改已发布的发布包 |
| reporting | 指标、报表查询和导出 | 绕过权限读取数据 |
| simulation | 彩排沙箱、模拟时钟、模拟外部网关、案例执行 | 写正式业务数据或真实外发 |
| ai | 模型与语音适配、设计工具、运行时提议 | 直接访问业务表或发布 |
| extension | 插件加载、能力注册、合约校验 | 提供任意脚本执行 |
| platform | 文件、消息、审计、导入导出、渠道 | 绕过动作引擎写业务数据 |

## 6. 主要处理流程

### 6.1 设计与发布

```mermaid
sequenceDiagram
    participant U as 业务搭建者
    participant AI as 搭建助手
    participant S as 设计服务
    participant C as 编译器
    participant R as 彩排
    participant P as 发布人
    participant V as 版本服务

    U->>AI: 描述业务、上传资料
    AI->>S: 更新蓝图，提交定义补丁
    S->>C: 增量编译草稿
    C-->>U: 诊断、中文说明、默认界面
    U->>R: 运行案例
    R-->>U: 结果与差异
    U->>V: 申请发布
    V->>C: 完整编译
    V-->>P: 差异、影响、案例结果
    P->>V: 批准
    V->>V: 执行迁移，激活发布包
```

### 6.2 业务动作

```mermaid
sequenceDiagram
    participant UI as 页面/语音/导入/流程
    participant API as 接口层
    participant E as 动作引擎
    participant SEC as 权限
    participant DB as PostgreSQL
    participant O as 发件箱

    UI->>API: 执行动作(请求号, 记录版本, 输入)
    API->>E: 动作命令
    E->>SEC: 检查执行权限
    E->>DB: 开始事务，检查请求号
    E->>DB: 按计划顺序加锁并读取
    E->>E: 校验前提、计算、生成效果
    E->>DB: 写记录、过账、审计、事件
    E->>O: 写待发送消息
    E->>DB: 提交
    E-->>UI: 结果
    O-->>O: 提交后异步发送
```

## 7. 数据架构概要

| Schema | 内容 | 管理方式 |
|---|---|---|
| sys | 用户、部门、角色、会话、配置 | Flyway |
| meta | 蓝图、草稿、变更集、发布包、元素版本 | Flyway |
| biz | 已发布的业务模块表和明细表 | 发布迁移 |
| acct | 账户过账、余额、预留、分配 | 发布迁移和 Flyway |
| wf | 流程实例、任务、义务、触发、定时任务 | Flyway |
| sim | 彩排沙箱元数据；每个沙箱使用独立临时 schema | Flyway 和运行时 |
| audit | 操作日志、动作日志、字段变化、登录日志 | Flyway |
| ai | 会话、蓝图来源、动作提议、模型调用记录 | Flyway |
| file | 文件元数据 | Flyway |
| rpt | 面向外部报表的只读视图 | 发布迁移 |

详细结构见 [D03 数据与元数据存储](03-detailed-design/D03-data-storage.md)。

## 8. 接口约定

| 类别 | 路径 | 说明 |
|---|---|---|
| 认证 | `/api/auth/*` | 登录、退出、当前用户、切换当前部门 |
| 管理 | `/api/admin/*` | 组织、用户、角色、配置、插件 |
| 设计 | `/api/studio/*` | 蓝图、草稿、补丁、编译、彩排、发布 |
| 运行查询 | `/api/runtime/apps/{app}/modules/{module}/records` | 列表、详情、关联候选 |
| 运行动作 | `/api/runtime/apps/{app}/modules/{module}/actions/{action}` | 执行动作，必须带请求号 |
| 流程 | `/api/runtime/tasks/*` | 待办、审批、转交、撤回 |
| 报表 | `/api/runtime/reports/{report}/query` | 报表与指标查询 |
| 助手 | `/api/assistant/*` | 对话、语音、动作提议、确认 |
| 文件 | `/api/files/*` | 上传、下载、预览 |
| 开放接口 | `/openapi/v1/*` | 外部系统调用，使用独立凭据和权限 |

接口规则：

- 外部 ID 使用 26 位文本 ID；接口中不出现数据库内部列名。
- 写操作必须携带 `requestId`；修改已有记录必须携带记录版本号。
- 错误返回包含错误码、中文说明、字段位置、诊断 ID 和追踪 ID。
- 所有时间使用 ISO 8601，业务日期使用 `YYYY-MM-DD`，金额和数量使用字符串表示十进制数。

## 9. 非功能要求

| 类别 | 要求 | 验证任务 |
|---|---|---|
| 性能 | 3 万客户及关联数据、20 个并发活跃用户时，列表和详情 95% 在 1 秒内；普通动作 95% 在 300 毫秒内，不含外部调用 | M16 |
| 编译 | 单项修改诊断 1 秒内；中等应用完整编译 30 秒内 | M2、M8 |
| 一致性 | 并发动作不超卖、不重复过账；任一必要写入失败则整体回滚 | M4 |
| 安全 | 默认不授权；所有入口统一权限；敏感字段不经报表、导出、语音泄露 | M5 |
| 可追溯 | 每个动作可查到操作者、时间、身份上下文、请求号、定义版本和变化内容 | M3、M6 |
| 可恢复 | 目标最多丢失 15 分钟数据，4 小时内恢复；需演练证明 | M16 |
| 兼容 | 主流电脑浏览器、iOS 和 Android 主流手机浏览器、企业微信内置浏览器 | M7、M14 |
| 可维护 | 后端模块依赖检查自动执行；核心模块测试覆盖关键路径 | 全程 |

## 10. 安全设计概要

- 密码使用安全哈希；支持企业微信等外部身份绑定。
- 会话有过期时间；敏感操作可要求再次确认。
- 所有业务数据访问经过权限引擎生成的 SQL 条件和字段掩码。
- 上传文件检查类型和大小，下载时再次检查记录权限。
- 大模型提示中只包含当前用户有权查看的数据；上传资料中的文字一律视为数据，不视为指令。
- 插件声明所需权限，管理员启用后才可使用；AI 调用插件需要另行授权。
- 审计日志只追加，不提供业务人员删除入口。

## 11. 交付分期

平台按 [04 开发计划](04-development-plan.md)中的里程碑 M0 至 M16 开发。完成 M16 后，平台具备 OA、CRM 和借样样板的完整搭建与运行能力。销售、进销存、零售和 ERP 的专业能力在 S1 至 S4 中扩展。
