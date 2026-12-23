// 删除模块、字段或明细列时，同步清理依赖它们的配置。
// 直接修改传入的定义，返回需要让用户知晓的连带改动。
import { effectEnv, filterEnv, initialEnv, recordEnv, references, renameStateLiteral, type Env } from './expression'
import { creditAccount, type Action, type Definition, type Effect, type Field, type Module } from './platform'

export function pruneModule(definition: Definition, id: string): string[] {
  const notes: string[] = []
  const removed = definition.modules.find(m => m.id === id)
  if (!removed) return notes
  const others = definition.modules.filter(m => m.id !== id)
  removed.actions = []
  removed.checks = []
  pruneEffects(others, e => e.module === id, notes)
  for (const m of others) {
    for (const f of [...m.fields]) {
      if (f.type === 'REFERENCE' && f.target === id) {
        notes.push(`移除「${m.name}」的关联字段「${f.label}」`)
        pruneField(definition, m.id, f.id, notes)
      }
      for (const c of [...f.columns ?? []].filter(c => c.type === 'REFERENCE' && c.target === id)) {
        notes.push(`移除「${m.name}」明细「${f.label}」的关联列「${c.label}」`)
        pruneColumn(definition, m.id, f.id, c.id, notes)
      }
      if (f.type === 'DETAIL' && !f.columns.length) {
        notes.push(`移除「${m.name}」已无任何列的明细「${f.label}」`)
        pruneField(definition, m.id, f.id, notes)
      }
    }
    if (m.claim?.recycle?.source === id) {
      m.claim.recycle = null
      notes.push(`取消「${m.name}」基于「${removed.name}」活动的自动回收`)
    }
  }
  pruneReports(definition, metric => metric.module === id, notes)
  const decisions = definition.decisions ?? []
  const kept = decisions.filter(d => d.module !== id)
  if (kept.length < decisions.length) {
    definition.decisions = kept
    notes.push(`移除 ${decisions.length - kept.length} 个仅针对此模块的待确认问题`)
  }
  const visit = definition.visitBinding
  if (visit && (visit.visit === id || visit.promise === id)) dropVisit(definition, notes)
  definition.modules = definition.modules.filter(m => m.id !== id)
  return notes
}

export function pruneField(definition: Definition, moduleId: string, fieldId: string, notes: string[] = []): string[] {
  const m = definition.modules.find(m => m.id === moduleId)
  const removed = m?.fields.find(f => f.id === fieldId)
  if (!m || !removed) return notes
  // 这些绑定依赖被删字段才能定位，须在移除前处理。
  pruneExternal(definition, m, removed, notes)
  pruneExpressions(definition, removed, notes)
  pruneEffectFields(definition, m, removed, notes)
  m.fields = m.fields.filter(f => f !== removed)
  for (const layout of m.layouts ?? []) {
    layout.order = layout.order.filter(id => id !== fieldId)
    layout.hidden = layout.hidden.filter(id => id !== fieldId)
  }
  for (const f of m.fields) {
    const formula = f.formula
    if (formula && (formula.left === fieldId || formula.right === fieldId)) {
      if (formula.left === fieldId) formula.left = ''
      if (formula.right === fieldId) formula.right = ''
      notes.push(`「${m.name}」计算字段「${f.label}」需重新选择公式引用`)
    }
    const span = f.dateSpan
    if (span && (span.from === fieldId || span.to === fieldId)) {
      if (span.from === fieldId) span.from = ''
      if (span.to === fieldId) span.to = ''
      notes.push(`「${m.name}」日期区间「${f.label}」需重新选择日期`)
    }
    if (f.snapshot?.source === fieldId) {
      f.snapshot = null
      notes.push(`取消「${m.name}」字段「${f.label}」的动作快照`)
    }
    const conditions = f.decision?.rows.flatMap(row => row.conditions).filter(c => c.field === fieldId) ?? []
    if (conditions.length) {
      conditions.forEach(c => c.field = '')
      notes.push(`「${m.name}」判断字段「${f.label}」的判断表需重新选择条件字段`)
    }
  }
  for (const action of m.actions) {
    if (action.transitions?.some(t => t.field === fieldId)) {
      action.transitions = action.transitions.filter(t => t.field !== fieldId)
      notes.push(`「${m.name}」动作「${action.name}」去掉对「${removed.label}」的状态变更`)
    }
  }
  if (m.balance?.keys.includes(fieldId)) {
    m.balance = null
    notes.push(`取消「${m.name}」的余额键设置`)
    pruneEffects(definition.modules, e => e.module === m.id && Object.keys(e.keys).length > 0, notes)
  }
  if (m.reminder?.date === fieldId) {
    m.reminder = null
    notes.push(`取消「${m.name}」的日期待办`)
  } else if (m.reminder?.origin?.reference === fieldId) {
    m.reminder.origin = null
    notes.push(`取消「${m.name}」待办的来源关联`)
  }
  const ledger = m.ledger
  if (ledger) {
    if (ledger.resource === fieldId || ledger.quantity === fieldId) dropLedger(m, notes)
    else {
      if (ledger.reservation?.date === fieldId) ledger.reservation.date = ledger.reservation.year = null
      if (ledger.refund && (ledger.refund.price === fieldId || ledger.refund.paid === fieldId)) {
        ledger.refund = null
        notes.push(`取消「${m.name}」的满减退货制度`)
      }
    }
  }
  const allocation = m.allocation
  if (allocation && [allocation.quantity, allocation.demand.reference, allocation.supply.reference].includes(fieldId)) {
    dropAllocation(m, notes)
  }
  return notes
}

export function pruneColumn(definition: Definition, moduleId: string, detailId: string, columnId: string,
  notes: string[] = []): string[] {
  const m = definition.modules.find(m => m.id === moduleId)
  const detail = m?.fields.find(f => f.id === detailId)
  if (!m || !detail) return notes
  const removed = detail.columns.find(c => c.id === columnId)
  if (!removed) return notes
  pruneExpressions(definition, removed, notes)
  for (const e of definition.modules.flatMap(o => o.actions).flatMap(a => a.effects ?? [])) {
    for (const lines of e.module === moduleId ? e.lines : []) {
      if (lines.detail === detailId) delete lines.set[columnId]
    }
  }
  const label = removed.label
  detail.columns = detail.columns.filter(c => c.id !== columnId)
  for (const c of detail.columns) {
    if (c.lookup?.column === columnId) {
      c.lookup = null
      notes.push(`明细列「${c.label}」改为手工填写`)
    }
    if (c.formula && (c.formula.left === columnId || c.formula.right === columnId)) {
      if (c.formula.left === columnId) c.formula.left = ''
      if (c.formula.right === columnId) c.formula.right = ''
      notes.push(`明细计算列「${c.label}」需重新选择公式引用`)
    }
  }
  if (detail.total === columnId) {
    detail.total = null
    notes.push(`明细「${detail.label}」不再汇总「${label}」`)
  }
  return notes
}

// 其他模块中指向被删字段的配置。
function pruneExternal(definition: Definition, owner: Module, removed: Field, notes: string[]) {
  const id = removed.id
  const targets = (m: Module, reference: string | null | undefined) =>
    m.fields.find(f => f.id === reference)?.target === owner.id
  for (const m of definition.modules) {
    if (m.claim?.recycle?.source === owner.id && m.claim.recycle.reference === id) {
      m.claim.recycle = null
      notes.push(`取消「${m.name}」的自动回收`)
    }
    if (m.ledger && targets(m, m.ledger.resource)) {
      if (m.ledger.opening === id) dropLedger(m, notes)
      else if (m.ledger.reservation?.year === id) m.ledger.reservation.date = m.ledger.reservation.year = null
    }
    const allocation = m.allocation
    if (allocation) {
      if (allocation.creditLimit === id && creditAccount(definition.modules, m)?.id === owner.id) {
        allocation.creditLimit = null
        notes.push(`取消「${m.name}」的共享额度`)
      }
      for (const side of [allocation.demand, allocation.supply]) {
        if (!targets(m, side.reference)) continue
        if (side.total === id) {
          side.total = ''
          notes.push(`「${m.name}」跨单分配需重新选择总量字段`)
        }
        if (side.match === id) {
          allocation.demand.match = allocation.supply.match = null
          allocation.creditLimit = null
          notes.push(`「${m.name}」跨单分配取消匹配限制`)
        }
      }
    }
    for (const detail of m.fields) {
      for (const column of detail.columns ?? []) {
        const reference = detail.columns.find(c => c.id === column.lookup?.column)
        if (reference?.target === owner.id && column.lookup?.field === id) {
          column.lookup = null
          notes.push(`「${m.name}」明细列「${column.label}」不再自动带出「${removed.label}」`)
        }
      }
    }
  }
  pruneReports(definition, metric => metric.module === owner.id
    && [metric.value, metric.group, metric.date].includes(id), notes)
  const visit = definition.visitBinding
  if (!visit) return
  const parent = definition.modules.find(m => m.id === visit.visit)
  const used = owner.id === visit.visit && [visit.customer, visit.contact, visit.date, visit.estimate, visit.unit].includes(id)
    || owner.id === visit.promise && (visit.task === id || owner.reminder?.date === id || owner.reminder?.origin?.reference === id)
    || visit.customerName === id && parent?.fields.find(f => f.id === visit.customer)?.target === owner.id
  if (used) dropVisit(definition, notes)
}

function pruneReports(definition: Definition, stale: (metric: NonNullable<Definition['reports']>[number]['metrics'][number]) => boolean,
  notes: string[]) {
  for (const report of [...definition.reports ?? []]) {
    const kept = report.metrics.filter(metric => !stale(metric))
    if (kept.length === report.metrics.length) continue
    if (!kept.length) {
      definition.reports = definition.reports!.filter(r => r !== report)
      notes.push(`移除报表「${report.name}」`)
      continue
    }
    if (report.ratio && (kept[0] !== report.metrics[0] || kept[1] !== report.metrics[1])) report.ratio = null
    report.metrics = kept
    notes.push(`报表「${report.name}」移除相关指标`)
  }
}

/** assigns：表达式结果写入的状态所在模块。 */
interface Site { env: Env; text: string; drop: () => string | undefined; set: (text: string) => void; assigns?: string }

/** 模块状态改名后，同步更新表达式里与该状态比较或赋给该状态的文本。 */
export function renameStateInExpressions(definition: Definition, module: Module, from: string, to: string) {
  for (const site of expressionSites(definition)) {
    const text = renameStateLiteral(site.text, site.env, module.states, from, to, site.assigns === module.id)
    if (text !== site.text) site.set(text)
  }
}

function dropEffect(action: Action, effect: Effect) {
  if (!action.effects?.includes(effect)) return false
  action.effects = action.effects.filter(e => e !== effect)
  return true
}
const effectNote = (m: Module, action: Action) => `移除「${m.name}」动作「${action.name}」的相关效果`

function pruneEffects(modules: Module[], stale: (e: Effect) => boolean, notes: string[]) {
  for (const m of modules) {
    for (const action of m.actions) {
      for (const e of (action.effects ?? []).filter(stale)) {
        if (dropEffect(action, e)) addNote(notes, effectNote(m, action))
      }
    }
  }
}

function addNote(notes: string[], note: string | undefined) {
  if (note && !notes.includes(note)) notes.push(note)
}

/** 效果里按标识引用被删字段的部分：逐行明细、赋值字段和生成明细。 */
function pruneEffectFields(definition: Definition, owner: Module, removed: Field, notes: string[]) {
  const id = removed.id
  for (const m of definition.modules) {
    for (const action of m.actions) {
      for (const e of [...action.effects ?? []]) {
        const own = m.id === owner.id
        const writes = e.module === owner.id
        if (own && e.each === id) {
          if (dropEffect(action, e)) addNote(notes, effectNote(m, action))
          continue
        }
        const set = writes ? e.set.filter(a => a.field !== id) : e.set
        const lines = e.lines.filter(l => !(writes && l.detail === id) && !(own && l.each === id))
        if (set.length === e.set.length && lines.length === e.lines.length) continue
        e.set = set
        e.lines = lines
        if (e.type === 'UPDATE' && !set.length) dropEffect(action, e)
        addNote(notes, effectNote(m, action))
      }
    }
  }
}

/** 定义中的全部表达式，及其失效时的处理。 */
function expressionSites(definition: Definition): Site[] {
  const sites: Site[] = []
  const add = <K extends string>(env: Env, holder: { [P in K]?: string | null }, key: K, drop: Site['drop'],
    assigns?: string) => {
    const text = holder[key]
    if (text) sites.push({ env, text, drop, assigns, set: value => { (holder as Record<string, string>)[key] = value } })
  }
  const moduleById = (id: string | null) => definition.modules.find(m => m.id === id)
  for (const m of definition.modules) {
    const record = recordEnv(definition, m)
    for (const check of m.checks ?? []) {
      add(record, check, 'expr', () => {
        m.checks = m.checks!.filter(c => c !== check)
        return `移除「${m.name}」的保存校验「${check.message}」`
      })
    }
    for (const f of m.fields) {
      const target = moduleById(f.target)
      if (target) add(filterEnv(definition, m, target), f, 'filter', () => {
        f.filter = null
        return `清除「${m.name}」字段「${f.label}」的可选条件`
      })
      add(initialEnv(definition, m), f, 'initial', () => {
        f.initial = null
        return `清除「${m.name}」字段「${f.label}」的默认值`
      })
      for (const c of f.columns ?? []) {
        const source = moduleById(c.target)
        if (source) add(filterEnv(definition, m, source, f), c, 'filter', () => {
          c.filter = null
          return `清除「${m.name}」明细列「${c.label}」的可选条件`
        })
      }
    }
    for (const action of m.actions) {
      add(record, action, 'when', () => {
        action.when = null
        return `「${m.name}」动作「${action.name}」去掉执行条件`
      })
      for (const step of action.approval?.steps ?? []) {
        add(record, step, 'when', () => {
          step.when = null
          return `「${m.name}」动作「${action.name}」的审批节点去掉启用条件`
        })
      }
      for (const e of action.effects ?? []) {
        const each = m.fields.find(f => f.id === e.each)
        const env = effectEnv(definition, m, each)
        const drop = () => dropEffect(action, e) ? effectNote(m, action) : undefined
        for (const key of ['when', 'record', 'message'] as const) add(env, e, key, drop)
        for (const map of [e.keys, e.params]) {
          for (const key of Object.keys(map)) add(env, map, key, drop)
        }
        const values = effectEnv(definition, m, each, moduleById(e.module))
        for (const assignment of e.set) {
          add(values, assignment, 'value', () => {
            e.set = e.set.filter(a => a !== assignment)
            if (e.type === 'UPDATE' && !e.set.length) dropEffect(action, e)
            return effectNote(m, action)
          }, assignment.field === '$state' ? e.module ?? undefined : undefined)
        }
        for (const lines of e.lines) {
          const rows = effectEnv(definition, m, m.fields.find(f => f.id === lines.each))
          for (const column of Object.keys(lines.set)) {
            add(rows, lines.set, column, () => {
              delete lines.set[column]
              return effectNote(m, action)
            })
          }
        }
      }
    }
  }
  return sites
}

/** 须在字段仍存在时调用，才能解析出引用。 */
function pruneExpressions(definition: Definition, removed: Field, notes: string[]) {
  const stale = expressionSites(definition).filter(s => references(s.text, s.env).has(removed))
  for (const site of stale) addNote(notes, site.drop())
}

function dropLedger(m: Module, notes: string[]) {
  m.ledger = null
  m.pattern = null
  for (const action of m.actions) {
    action.move = null
    if (action.approval) action.approval.partial = false
  }
  notes.push(`取消「${m.name}」的分账设置`)
}

function dropAllocation(m: Module, notes: string[]) {
  m.allocation = null
  m.pattern = null
  notes.push(`取消「${m.name}」的跨单分配`)
}

function dropVisit(definition: Definition, notes: string[]) {
  definition.visitBinding = null
  notes.push('取消拜访助手绑定')
}
