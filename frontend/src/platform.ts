import { effectEnv, readable, recordEnv, toLabels, type Env } from './expression'

export type Kind = 'TEXT' | 'MEMO' | 'NUMBER' | 'DATE' | 'DATETIME' | 'CHOICE' | 'REFERENCE' | 'DETAIL' | 'FORMULA' | 'DURATION' | 'FILE' | 'DECISION' | 'STATE'
export const formats = { PDF: '.pdf', PNG: '.png', JPEG: '.jpg,.jpeg', TXT: '.txt' }
export const kinds: Record<Kind, string> = {
  TEXT: '单行文本', MEMO: '多行文本', NUMBER: '数字', DATE: '日期', DATETIME: '日期时间', CHOICE: '单选', REFERENCE: '关联记录', DETAIL: '单据明细', FORMULA: '计算结果', FILE: '附件',
  DURATION: '日期区间天数', DECISION: '判断表结果', STATE: '受控状态',
}
export const arithmetic = { ADD: '加', SUBTRACT: '减', MULTIPLY: '乘', DIVIDE: '除以' }
export const operators = { EQ: '等于', NE: '不等于', GT: '大于', GE: '不小于', LT: '小于', LE: '不大于' }
export interface Field {
  id: string; label: string; type: Kind; required: boolean; options: string[]; target: string | null
  visibleRole: string; columns: Field[]; total: string | null
  formula?: { left: string; op: keyof typeof arithmetic; right: string } | null
  dateSpan?: { from: string; to: string; unit: 'CALENDAR'|'WORKDAY'|'HOUR'; includeStart: boolean; calendar?: WorkCalendar | null } | null
  file?: { accept: (keyof typeof formats)[]; maxSizeKB: number; multiple: boolean } | null
  decision?: DecisionTable | null
  snapshot?: { action: string; source: string } | null
  lookup?: { column: string; field: string; editable?: boolean } | null
  numbering?: { prefix: string } | null
  filter?: string | null
  initial?: string | null
}
export const effectTypes = {
  UPDATE: '更新记录', CREATE: '生成单据', REVERSE: '撤销本单已执行的效果', NOTIFY: '通知岗位', CUSTOM: '扩展效果',
}
export const assignOps = { SET: '设为', ADD: '增加', SUBTRACT: '减少' }
export interface Assignment { field: string; op: keyof typeof assignOps; value: string }
export interface EffectLines { detail: string; each: string; set: Record<string, string> }
export interface Effect {
  type: keyof typeof effectTypes; module: string | null; each: string | null; record: string | null
  keys: Record<string, string>; create: boolean; when: string | null; set: Assignment[]; allowNegative: boolean
  lines: EffectLines[]; role: string | null; message: string | null; plugin: string | null; params: Record<string, string>
}
export function effect(type: Effect['type']): Effect {
  return { type, module: null, each: null, record: null, keys: {}, create: false, when: null, set: [],
    allowNegative: false, lines: [], role: null, message: null, plugin: null, params: {} }
}
export interface Check { expr: string; message: string }
export interface Extensions {
  functions: { name: string; parameters: string[]; result: string }[]
  effects: { name: string; label: string; parameters: string[]; reversible: boolean }[]
}
/** 按 6 位小数定点解析，非法输入返回 null。 */
export function scaled(value: string) {
  const match = /^\s*(-?)(\d*)(?:\.(\d*))?\s*$/.exec(value)
  if (!match || !(match[2] || match[3])) return null
  const units = BigInt((match[2] || '0') + (match[3] ?? '').padEnd(6, '0').slice(0, 6))
  return match[1] ? -units : units
}
export function decimal(units: bigint) {
  const digits = (units < 0n ? -units : units).toString().padStart(7, '0')
  return (units < 0n ? '-' : '') + `${digits.slice(0, -6)}.${digits.slice(-6)}`.replace(/\.?0+$/, '')
}
function roundDivide(n: bigint, d: bigint) {
  const abs = (x: bigint) => x < 0n ? -x : x
  const quotient = n / d
  return abs(n % d) * 2n >= abs(d) ? quotient + ((n < 0n) === (d < 0n) ? 1n : -1n) : quotient
}
/** 预览明细行的计算列，规则与服务端一致（四舍五入到 6 位）。 */
export function lineValues(detail: Field, line: Record<string, string>) {
  const result: Record<string, string> = { ...line }
  for (const column of detail.columns) {
    if (column.type !== 'FORMULA' || !column.formula) continue
    const a = scaled(result[column.formula.left] ?? '')
    const b = scaled(result[column.formula.right] ?? '')
    const op = column.formula.op
    const value = a === null || b === null || (op === 'DIVIDE' && b === 0n) ? null
      : op === 'ADD' ? a + b : op === 'SUBTRACT' ? a - b
        : op === 'MULTIPLY' ? roundDivide(a * b, 1000000n) : roundDivide(a * 1000000n, b)
    if (value === null) delete result[column.id]
    else result[column.id] = decimal(value)
  }
  return result
}
export interface Rule { field: string; op: keyof typeof operators; value: string }
export interface DecisionTable { hit: 'FIRST' | 'UNIQUE'; rows: { conditions: Rule[]; result: string }[]; fallback: string }
export interface Ledger {
  resource: string; opening: string; quantity: string; unit: string; accounts: string[]
  reservation?: { date: string | null; year: string | null } | null
  stocktakeRole?: string | null
  refund?: { price: string; paid: string; threshold: string; discount: string; method: 'PRORATE' | 'REPRICE' } | null
}
export interface AllocationSide { reference: string; total: string; match: string | null }
export interface Allocation {
  demand: AllocationSide; supply: AllocationSide; quantity: string; unit: string
  fulfillment?: boolean; creditLimit?: string | null
}
export function creditAccount(modules: Module[], voucher: Module) {
  const demand = voucher.allocation?.demand
  if (!demand?.match) return
  const target = voucher.fields.find(f => f.id === demand.reference)?.target
  const account = modules.find(m => m.id === target)?.fields.find(f => f.id === demand.match)?.target
  return modules.find(m => m.id === account)
}
export interface Move { from: string; to: string; partial: boolean }
export interface Step { role: string; all: boolean; when: string | null; timeoutHours?: number | null }
export interface WorkCalendar {
  firstYear: number; lastYear: number; weekdays: number[]; holidays: string[]; extraDays: string[]; offset: number
}
export interface Balance { keys: string[] }
export interface Action {
  name: string; from: string; to: string; role: string
  when: string | null
  move?: Move | null
  transitions?: { field: string; from: string; to: string }[]
  aiExposed?: boolean
  approval?: { approved: string; steps: Step[]; partial?: boolean } | null
  effects?: Effect[]
}
export interface Columns { order: string[]; hidden: string[] }
export interface Layout extends Columns { view: 'DESKTOP' | 'CARD'; role: string }
export const patterns = {
  APPROVAL: '逐级审批', RESERVATION: '额度审批', POOL: '共享领取', CUSTODY: '借出归还', ALLOCATION: '跨单分配',
}
export interface BusinessPattern { kind: keyof typeof patterns; version: 1; inspection: boolean; purchase: boolean }
export interface PatternSuggestion {
  kind: keyof typeof patterns; name: string; evidence: string; questions: string[]
  resource: string | null; supply: string | null; unit: string | null
}
export interface Module {
  id: string; name: string; fields: Field[]; states: string[]; actions: Action[]
  readRole: string; writeRole: string; scope: 'OWN' | 'DEPARTMENT' | 'ALL'
  ledger?: Ledger | null
  balance?: Balance | null
  checks?: Check[]
  allocation?: Allocation | null
  layouts?: Layout[]
  pattern?: BusinessPattern | null
  reminder?: { date: string; state: string; calendar?: WorkCalendar | null; origin?: { reference: string; state: string } | null } | null
  claim?: { role: string; limit: number; recycle?: {holdDays:number; idleDays:number; source:string; reference:string; action:string; basis?:'CLAIM_OR_ACTIVITY'|'ACTIVITY'} | null } | null
}
export function orderedFields(fields: Field[], order: string[]) {
  const byId = new Map(fields.map(f => [f.id, f]))
  return [...new Set([...order, ...byId.keys()])].map(id => byId.get(id)).filter((f): f is Field => !!f)
}
export function defaultColumns(module: Module, view: Layout['view'], role: string): Columns {
  const layouts = module.layouts?.filter(layout => layout.view === view)
  const layout = layouts?.find(layout => layout.role === role) ?? layouts?.find(layout => layout.role === '*')
  const fields = orderedFields(module.fields, layout?.order ?? [])
  const hidden = fields.filter(f => !f.required && layout?.hidden.includes(f.id)).map(f => f.id)
  return { order: fields.map(f => f.id), hidden: hidden.length === fields.length ? [] : hidden }
}
export interface Decision {
  question: string; answer: string; module?: string | null; evidence?: string | null
}
export interface Definition {
  bdl: 1; name: string; modules: Module[]
  visitBinding?: {
    visit: string; customer: string; customerName: string; contact: string; date: string
    estimate: string; unit: string; promise: string; task: string
  } | null
  source?: string; decisions?: Decision[]
  releaseReviewer?: string
  reports?: Report[]
}
export const measures = { COUNT: '记录数', SUM: '合计', AVG: '平均值', MIN: '最小值', MAX: '最大值', DISTINCT: '去重计数' }
export interface Metric {
  name: string; module: string | null; measure: keyof typeof measures | null; value: string | null
  group: string | null; date: string | null; state: string | null; unit: string | null
}
export interface Report {
  id: string; name: string; dimension: string | null; monthly: boolean; metrics: Metric[]; ratio: string | null
}
export interface ReportGroup { key: string | null; month: string | null }
export interface Application { id: string | null; revision: number; active: number; definition: Definition; blockedCreates?: string[] }
export interface Impact { module: string; item: string; effect: string; records: number }
export interface Removal { id: string; name: string; revision: number; impacts: Impact[] }
export interface ReleaseReview {
  id: string; active: number; waiting: number; changes: string[]
  cases: { title: string; steps: number; differences: string[] }[]
  signer?: string | null; signoff?: Signoff | null
  impacts?: Impact[]
}
export interface Signoff { reason: string; approved: boolean | null; note: string | null; decidedAt: string | null }
export interface Version {
  version: number; publisher: string; publishedAt: string; waiting: number; definition: Definition
  reason: string | null; review: ReleaseReview | null
}
export interface User { id: string; login: string; department: string; role: string; admin: boolean }
export interface Sandbox { id: string; actor: User; members: User[]; app: Application | null; messages: number; clock: string; recycled: number }
export interface Scenario { id: string; title: string; steps: number }
export type Identity = Pick<User, 'department' | 'role'>
export interface Todo { app: string; module: string; record: string; title: string; due: string | null }
export type Details = Record<string, Record<string, string>[]>
export interface Row {
  id: string; revision: number; state: string; values: Record<string, string>; actions: string[]; details: Details
  position: { balances: Record<string, string>; reversible: number | null; refundDue?: string | null } | null
  allocation: { unit: string; remaining: string | null; reversible: number | null; allocated: string | null; progress: string | null } | null
  files: Record<string, { id: string; name: string; size: number }[]>
  pending: { release: number; step: number; role: string; unanimous: boolean; assigned: boolean; withdrawable: boolean; partial: boolean; agreed: string | null; suspended: boolean } | null
  holder: { login: string; mine: boolean; since: string; review: boolean } | null
  stock: { unit: string; available: string; allowed: boolean; cutoff: string | null; book: string | null } | null
}
export interface Handoff { from: string; to: string; reason: string }
export interface HistoryItem {
  login: string; operation: string; revision: number; release: number; time: string
  handoff: Handoff | null
  due: string | null
  channel: 'DESKTOP' | 'CARD' | 'SCAN' | null
  entry: { source: string; destination: string; amount: string; reverses: number | null; refundDue?: string | null } | null
}

export function field(label = '', type: Kind = 'TEXT', required = false, id = key()): Field {
  return { id, label, type, required, options: [], target: null, visibleRole: '', columns: [], total: null }
}
export function moduleOf(name = '', fields = [field('名称', 'TEXT', true)], id = key()): Module {
  return { name, id, fields, states: ['已登记'], actions: [], readRole: '', writeRole: '', scope: 'OWN' }
}
export function key() {
  return 'k' + crypto.randomUUID().replaceAll('-', '').slice(0, 16)
}
export function fresh(definition?: Definition): Application {
  return { id: null, active: 0, revision: 0, definition: definition ? JSON.parse(JSON.stringify(definition)) :
    { bdl: 1, name: '', modules: [moduleOf()] } }
}
export function can(user: User, role: string) {
  return user.admin || role === '*' || user.role === role
}
export function condition(module: Module, check: Rule) {
  const field = module.fields.find(f => f.id === check.field)
  return `${field?.label || '未选择字段'}${field?.total ? '合计' : ''}${operators[check.op]}「${check.value}」`
}
export function explain(module: Module, action: Action, definition?: Definition) {
  const env = recordEnv(definition ?? { bdl: 1, name: '', modules: [module] }, module)
  const when = action.when ? `，且 ${toLabels(action.when, env)}` : ''
  const start = `当状态为「${action.from}」${when}时，${action.role === '*' ? '所有有权查看者' : action.role || '管理员'}可执行「${action.name}」`
  if (module.allocation) {
    const rule = module.allocation
    const label = (id: string) => module.fields.find(f => f.id === id)?.label || '未选择字段'
    return `${start}，从「${label(rule.supply.reference)}」向「${label(rule.demand.reference)}」分配「${label(rule.quantity)}」（${rule.unit}），${rule.fulfillment ? '同时扣减库存，' : ''}${rule.supply.match ? '匹配字段须一致，' : ''}不得超过任一方剩余量，成功后转为「${action.to}」。`
  }
  if (action.move) {
    const m = action.move
    return `${start}，从「${m.from}」${m.partial ? '按输入量' : '全额'}转至「${m.to}」，${m.partial ? '来源清零后' : ''}转为「${action.to}」。`
  }
  if (action.approval) {
    const route = action.approval.steps.map(s => `${s.when ? `若 ${toLabels(s.when, env)} 则` : ''}${s.role || '未填写岗位'}${s.all ? '会签' : '或签'}`).join(' → ')
    const ledger = module.ledger
    const reservation = ledger?.reservation
      ? `同时从「${ledger.accounts[0]}」冻结申请量至「${ledger.accounts[1]}」，全部通过后${action.approval.partial ? '释放差额，核准量' : '全额'}转至「${ledger.accounts[2]}」，退回或撤回时释放。` : ''
    const after = action.effects?.length ? `全部通过后：${effectsText(env, module, action.effects)}。` : ''
    return `${start}，进入「${action.to}」：${route}。全部通过后转为「${action.approval.approved}」，退回则恢复「${action.from}」。${reservation}${after}`
  }
  const changes = action.transitions?.map(t => `${module.fields.find(f=>f.id===t.field)?.label || '未选择维度'}：${t.from} → ${t.to}`)
  const captures = module.fields.filter(f => f.snapshot?.action===action.name).map(f => f.label)
  const effects = action.effects?.length ? '，并' + effectsText(env, module, action.effects) : ''
  return `${start}，${action.from===action.to ? '主状态不变' : `转为「${action.to}」`}${changes?.length ? '，同时变更 ' + changes.join('、') : ''}${captures.length ? '，首次办理时锁定 ' + captures.join('、') : ''}${effects}。`
}
function effectsText(env: Env, module: Module, effects: Effect[]) {
  return effects.map(e => effectText(env, module, e)).join('；')
}
function effectText(env: Env, module: Module, e: Effect) {
  const definition = env.definition
  const each = module.fields.find(f => f.id === e.each)
  const target = definition.modules.find(m => m.id === e.module)
  const scope = target ? effectEnv(definition, module, each, target) : effectEnv(definition, module, each)
  const show = (text: string | null) => text ? toLabels(text, scope) : '未填写'
  const when = e.when ? `若 ${show(e.when)} 则` : ''
  if (e.type === 'REVERSE') return `${when}撤销本单尚未撤销的效果`
  if (e.type === 'NOTIFY') return `${when}通知「${e.role || '未填写岗位'}」${show(e.message)}`
  if (e.type === 'CUSTOM') return `${when}执行扩展「${e.plugin || '未选择'}」`
  const name = target?.name || '未选择模块'
  const assigned = e.set.map(a => {
    const label = a.field === '$state' ? '主状态' : target?.fields.find(f => f.id === a.field)?.label || '未选择字段'
    return `${label}${assignOps[a.op ?? 'SET']} ${show(a.value)}`
  }).join('、')
  if (e.type === 'CREATE') return `${when}生成一张「${name}」${assigned ? '（' + assigned + '）' : ''}`
  const rows = each ? `按「${each.label}」逐行` : ''
  const keys = Object.entries(e.keys ?? {})
  const locate = e.record ? `${show(e.record)} 指向的「${name}」记录`
    : keys.length ? `「${name}」中${keys.map(([k, v]) => `${target?.fields.find(f => f.id === k)?.label || k}为 ${show(v)}`).join('且')}的记录${e.create ? '（没有则新建）' : ''}`
      : '本单'
  return `${when}${rows}将${locate}的${assigned}`
}

export async function api<T>(path: string, body?: unknown): Promise<T> {
  const multipart = body instanceof FormData
  const response = await fetch('/api/platform/' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: multipart ? { 'X-NewForm-Upload': '1' } : { 'Content-Type': 'application/json' },
    body: multipart ? body : JSON.stringify(body),
  })
  if (!response.headers.get('content-type')?.includes('application/json')) throw new Error('无法连接平台服务')
  const data = await response.json()
  if (!response.ok) {
    const message = data.message || `操作失败 (${response.status})`
    const sent = body as { definition?: Definition; modules?: unknown } | undefined
    const definition = sent?.definition ?? (sent?.modules ? sent as Definition : undefined)
    throw new Error(definition ? readable(message, definition) : message)
  }
  return data
}

export interface ChatMessage { role: 'user' | 'assistant'; content: string }
export type AssistEvent =
  | { type: 'attempt'; n: number; max: number }
  | { type: 'thinking'; text: string }
  | { type: 'progress'; chars: number }
  | { type: 'issues'; n: number; list: string[] }
  | { type: 'result'; reply: string; definition?: Definition; changes: string[]; notes: string[] }
  | { type: 'failed'; message: string; issues: string[]; reply: string }
  | { type: 'error'; message: string }

export async function assist(body: { app: string | null; definition: Definition; messages: ChatMessage[]; thinking: boolean },
  signal: AbortSignal, receive: (event: AssistEvent) => void) {
  const response = await fetch('/api/platform/assist', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal,
  })
  const type = response.headers.get('content-type') ?? ''
  if (!response.ok || !response.body || !type.includes('ndjson')) {
    const data = type.includes('application/json') ? await response.json() : null
    throw new Error(data?.message || '无法连接平台服务')
  }
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader()
  let buffer = ''
  for (;;) {
    const { done, value } = await reader.read()
    const lines = (buffer + (value ?? '') + (done ? '\n' : '')).split('\n')
    buffer = lines.pop()!
    for (const line of lines) if (line.trim()) receive(JSON.parse(line))
    if (done) return
  }
}

export function downloadDefinition(definition: Definition) {
  downloadJson(`${definition.name || '应用'}.bdl.json`, JSON.stringify(definition, null, 2))
}

export function downloadJson(name: string, content: string) {
  const url = URL.createObjectURL(new Blob([content], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = name
  link.click()
  URL.revokeObjectURL(url)
}
