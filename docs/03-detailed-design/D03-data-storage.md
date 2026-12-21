# D03 数据与元数据存储

**基线 v1.0 · 2026-12-21**

相关文档：[D01 BDL](D01-bdl-language.md) · [D04 执行引擎](D04-runtime-engine.md) · [D09 版本](D09-versioning-release.md)

## 1. 原则

1. 业务数据使用真实关系表，不使用通用 EAV 表或单一 JSONB 大表存储业务记录。
2. 业务定义和体验定义使用 JSONB 按元素版本存储。
3. 库存、资金、保管等变化使用只追加的过账表。
4. 平台固定表由 Flyway 管理；业务表由发布迁移管理。
5. 物理表名和列名使用稳定 ID 派生，业务名称变化不影响数据库结构。
6. 业务人员和大模型都不能直接执行 SQL。

## 2. Schema 划分

| Schema | 主要表 | 管理方式 |
|---|---|---|
| `sys` | 用户、部门、角色、成员关系、会话、配置、外部身份 | Flyway |
| `meta` | 蓝图、元素版本、草稿、变更集、发布、激活记录 | Flyway |
| `biz` | 业务模块表和明细表 | 发布迁移 |
| `acct` | 账户余额、过账、分配、归属 | 平台表 Flyway；账户余额表由发布迁移创建 |
| `wf` | 流程实例、任务、义务、触发运行、调度任务 | Flyway |
| `rt` | 请求幂等、动作日志、业务事件、发件箱、编号序列 | Flyway |
| `audit` | 字段变化、登录、权限变化、导出、设计操作 | Flyway |
| `ai` | 会话、提议、模型调用、语音转写 | Flyway |
| `file` | 文件元数据 | Flyway |
| `sim` | 彩排会话元数据；每个沙箱一个临时 schema `sim_{id}` | Flyway 与运行时 |
| `rpt` | 只读视图，使用可读列名供外部报表工具 | 发布迁移 |

## 3. ID 与编号

### 3.1 记录 ID

- 由 128 位安全随机数生成，编码为 26 位 Crockford Base32 大写文本，例如 `7K3QZ9M2X8T4V1B6N5C0R2P8DW`。
- 数据库类型 `char(26)`，作为主键。
- 不包含时间、类型或顺序信息，不可猜测。
- 外部接口、界面和日志使用同一表示。
- 不可猜测不代表可公开；所有访问仍需权限检查。

### 3.2 定义元素 ID

格式 `{前缀}_{10 位 Base32}`，在一个实例内唯一。从模板或其他实例安装应用时保留原 ID，以便升级。

### 3.3 业务编号

业务编号由编号规则生成，存储在普通字段中。序列表 `rt.serial_counter(rule_id, period_key, next_value)` 在动作事务中使用行锁递增。

## 4. 动态业务表

### 4.1 命名

| 对象 | 规则 | 例子 |
|---|---|---|
| 模块表 | `biz.e_{元素 ID 后 10 位小写}` | `biz.e_loanorder1` |
| 字段列 | `f_{字段 ID 后 10 位小写}` | `f_customer01` |
| 账户余额表 | `acct.b_{账户 ID 后 10 位小写}` | `acct.b_samplecust` |
| 只读视图 | `rpt.{应用键}_{资料键}` | `rpt.sample_loan_loan_order` |

视图使用字段的英文键作为列名，供外部报表工具读取；视图仍要通过数据库账号权限限制访问，不对普通业务用户开放。

### 4.2 系统列

| 列 | 类型 | 说明 |
|---|---|---|
| `id` | char(26) | 主键 |
| `sys_no` | varchar(64) | 业务编号，可为空 |
| `sys_created_by` | char(26) | 创建人 |
| `sys_created_at` | timestamptz | 创建时间 |
| `sys_updated_by` | char(26) | 修改人 |
| `sys_updated_at` | timestamptz | 修改时间 |
| `sys_owner_user` | char(26) | 负责人 |
| `sys_owner_dept` | char(26) | 负责部门 |
| `sys_origin_dept` | char(26) | 发起部门 |
| `sys_approval` | varchar(16) | 审批状态 |
| `sys_state_{维度键}` | varchar(32) | 受控或计算状态，每个维度一列 |
| `sys_voided` | boolean | 是否作废 |
| `sys_version` | bigint | 乐观锁版本 |
| `sys_release` | varchar(40) | 最后一次动作使用的发布版本 |
| `sys_unknown` | text[] | 标记为未知的字段 ID |
| `sys_import_batch` | char(26) | 导入批次，可为空 |
| `sys_legacy_no` | varchar(128) | 旧系统编号，可为空 |

明细表增加：

| 列 | 说明 |
|---|---|
| `sys_parent` | 父记录 ID，外键 |
| `sys_line_no` | 行号，同一父记录内唯一 |

树形资料增加 `sys_tree_parent` 和 `sys_tree_path`。

### 4.3 字段类型映射

| BDL 类型 | PostgreSQL |
|---|---|
| text、phone、email、serial | varchar(n) |
| longText、richText | text |
| integer | bigint |
| decimal、percent | numeric(p, s) |
| money | numeric(p, s) + 币种列 `_{字段}_cur`（声明固定币种时不建列） |
| quantity | numeric(p, s) + 单位列（声明固定单位或单位来源字段时不建列） |
| boolean | boolean |
| date | date |
| datetime | timestamptz |
| time | time |
| period | 起始列 `_from` date、结束列 `_to` date |
| duration | numeric + 单位固定在定义中 |
| choice 单选 | varchar(32)，存选项 ID |
| choice 多选 | varchar(32)[] |
| reference、user、department 单选 | char(26)，建索引 |
| 多选引用 | 关联表 `biz.r_{字段}`(record_id, target_id, sort) |
| file、image | 关联表 `biz.r_{字段}` 指向 `file.object` |
| signature | char(26) 指向文件 |
| location | numeric 纬度、经度 + varchar 地址 |

引用字段不建立跨模块数据库外键，因为目标可能被作废或跨应用；引用完整性由动作引擎检查。明细到父记录建立外键。

### 4.4 约束与索引

- 主键、父外键、明细行号唯一、字段唯一约束由数据库实现。
- 必填、条件约束由执行引擎实现；无条件必填同时加 `NOT NULL`（新增字段时先允许空，回填后再加）。
- 自动索引：所有单值引用、负责人、负责部门、发起部门、审批状态、作废标记、编号、唯一约束字段、指标时间字段。

## 5. 账户、分配与归属表

### 5.1 余额表

每个账户一张余额表：

| 列 | 说明 |
|---|---|
| `id` | 主键 |
| `d_{维度键}` | 每个维度一列 |
| `dim_hash` | 维度值规范化后的哈希，唯一索引 |
| `q_{桶键}` | 每个桶一列，numeric |
| `version` | 更新次数 |
| `updated_at` | 最后更新时间 |

不变式在应用层检查，也尽量映射为数据库 `CHECK` 约束（如 `q_available >= 0`）作为最后保护。

### 5.2 过账表

所有账户共用 `acct.posting`，按月分区：

| 列 | 说明 |
|---|---|
| `id` | 主键 |
| `account_id` | 账户元素 ID |
| `balance_id` | 余额行 ID |
| `bucket` | 桶键 |
| `delta` | 增减量 |
| `unit` | 单位或币种 |
| `occurred_at` | 业务发生时间 |
| `recorded_at` | 登记时间 |
| `action_exec_id` | 动作执行记录 |
| `source_entity`、`source_record`、`source_line` | 来源 |
| `reverses` | 被冲销的过账 ID |
| `reversed_by` | 冲销它的过账 ID |
| `release_id` | 发布版本 |

过账只能插入；`reversed_by` 是唯一允许更新的列，且只能从空变为有值。

### 5.3 分配表

`acct.allocation`：分配定义 ID、需求记录、供给记录、数量或金额、动作执行记录、冲销关系、发生时间、登记时间。

### 5.4 归属表

`acct.assignment`：归属定义 ID、主体记录、持有人类型与 ID、开始时间、结束时间、原因、动作执行记录。排他归属使用 PostgreSQL 排除约束或部分唯一索引保证同一主体只有一条未结束记录。

`acct.assignment_counter`：归属定义 ID、持有人、当前有效数量。归属有数量上限时，动作锁定计数行后检查并更新，防止并发突破上限。

## 6. 运行时公共表

| 表 | 用途 |
|---|---|
| `rt.request` | 请求号、用户、动作、状态、结果、创建时间；请求号唯一 |
| `rt.action_exec` | 动作执行日志：动作、目标、输入摘要、身份上下文、当前部门、发布版本、结果 |
| `rt.event` | 业务事件，供触发和流程消费 |
| `rt.outbox` | 待发送消息和外部调用，状态、重试次数、下次时间 |
| `rt.job` | 后台任务队列，使用 `FOR UPDATE SKIP LOCKED` 领取 |
| `rt.serial_counter` | 编号序列 |
| `audit.field_change` | 字段变化：记录、字段、旧值、新值、动作执行记录 |

`rt.request` 和 `rt.event` 的保留期限可配置；审计和过账不自动删除。

## 7. 元数据表

| 表 | 内容 |
|---|---|
| `meta.app` | 应用 ID、键、名称、当前激活发布 |
| `meta.blueprint_item` | 业务蓝图条目：术语、参与者、场景、示例、问题、来源 |
| `meta.evidence` | 对话消息、附件、确认记录的引用 |
| `meta.element_revision` | 元素 ID、修订号、内容 JSONB、内容哈希、创建人、时间 |
| `meta.draft` | 草稿分支：基础发布、名称、负责人、状态 |
| `meta.draft_head` | 草稿中每个元素当前修订 |
| `meta.changeset` | 一次提交的补丁、原因、证据、作者、时间 |
| `meta.release` | 发布包清单、哈希、编译器版本、状态 |
| `meta.release_element` | 发布包包含的元素修订 |
| `meta.release_artifact` | IR、计划、迁移、报告等产物 |
| `meta.activation` | 激活历史：发布、生效时间、执行人 |
| `meta.case` | 业务案例定义 |
| `meta.case_run` | 案例运行结果 |

元素内容使用 JSONB 保存，便于查询和差异比较。发布后的修订不可修改。

## 8. 文件存储

- `file.object` 保存文件 ID、存储键、名称、类型、大小、哈希、上传人、时间、关联记录。
- 文件内容存储在本地目录或 S3 兼容存储中，路径不使用原始文件名。
- 下载时检查文件所关联记录和字段的权限。

## 9. 数据库账号

| 账号 | 权限 |
|---|---|
| `app_runtime` | 业务读写、运行时表读写；不能执行 DDL |
| `app_migrator` | 执行平台 Flyway 和发布迁移 DDL |
| `app_report` | 只读 `rpt` 视图（可选启用） |
| `app_backup` | 备份 |

应用启动时使用 `app_runtime`；发布迁移通过 `app_migrator` 的独立连接执行。

## 10. 数据保留

| 数据 | 默认保留 |
|---|---|
| 业务记录、过账、分配、归属 | 永久，只能作废或冲销 |
| 审计日志 | 永久，可归档 |
| 请求幂等记录 | 90 天 |
| 业务事件 | 180 天 |
| 发件箱已完成记录 | 30 天 |
| AI 会话与语音 | 由管理员配置，默认 180 天；原始音频默认 30 天 |
| 彩排沙箱 | 结束后 7 天删除 |
