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
}
export const directions = { IN: '入库（增加）', OUT: '出库（扣减，不允许为负）', REVERSE: '撤销本单过账' }
export interface StockEffect {
  detail: string | null; item: string | null; quantity: string | null; target: string | null; direction: keyof typeof directions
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
export interface Step { role: string; all: boolean; when: Rule | null; timeoutHours?: number | null }
export interface WorkCalendar {
  firstYear: number; lastYear: number; weekdays: number[]; holidays: string[]; extraDays: string[]; offset: number
}
export interface Balance { keys: string[] }
export interface Post {
  ledger: string; field: string; lines: string; quantity: string
  from: Record<string, string>; to: Record<string, string>; reverse?: boolean
}
export interface Action {
  name: string; from: string; to: string; role: string
  when: Rule | null
  move?: Move | null
  transitions?: { field: string; from: string; to: string }[]
  aiExposed?: boolean
  approval?: { approved: string; steps: Step[]; partial?: boolean } | null
  stock?: StockEffect | null
  post?: Post[] | null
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
export function explain(module: Module, action: Action) {
  const when = action.when ? `，且${condition(module, action.when)}` : ''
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
    const route = action.approval.steps.map(s => `${s.when ? `若${condition(module, s.when)}则` : ''}${s.role || '未填写岗位'}${s.all ? '会签' : '或签'}`).join(' → ')
    const ledger = module.ledger
    const reservation = ledger?.reservation
      ? `同时从「${ledger.accounts[0]}」冻结申请量至「${ledger.accounts[1]}」，全部通过后${action.approval.partial ? '释放差额，核准量' : '全额'}转至「${ledger.accounts[2]}」，退回或撤回时释放。` : ''
    return `${start}，进入「${action.to}」：${route}。全部通过后转为「${action.approval.approved}」，退回则恢复「${action.from}」。${reservation}`
  }
  const changes = action.transitions?.map(t => `${module.fields.find(f=>f.id===t.field)?.label || '未选择维度'}：${t.from} → ${t.to}`)
  const captures = module.fields.filter(f => f.snapshot?.action===action.name).map(f => f.label)
  if (action.post?.length) {
    if (action.post[0].reverse) {
      return `${start}，${action.from===action.to ? '主状态不变' : `转为「${action.to}」`}，并撤销本单已过账的数量变动。`
    }
    const parts = action.post.map(p => {
      const detail = module.fields.find(f => f.id === p.lines)
      const qty = detail?.columns.find(c => c.id === p.quantity)?.label || '未选择列'
      const hasFrom = Object.keys(p.from ?? {}).length > 0
      const hasTo = Object.keys(p.to ?? {}).length > 0
      const move = hasFrom && hasTo ? '调拨' : hasFrom ? '扣减' : '增加'
      return `按「${detail?.label || '未选择明细'}」每行的「${qty}」${move}余额记录`
    })
    return `${start}，${action.from===action.to ? '主状态不变' : `转为「${action.to}」`}${changes?.length ? '，同时变更 ' + changes.join('、') : ''}${captures.length ? '，首次办理时锁定 ' + captures.join('、') : ''}，${parts.join('；')}。`
  }
  const posting = action.stock ? stockText(module, action.stock) : ''
  return `${start}，${action.from===action.to ? '主状态不变' : `转为「${action.to}」`}${changes?.length ? '，同时变更 ' + changes.join('、') : ''}${captures.length ? '，首次办理时锁定 ' + captures.join('、') : ''}${posting}。`
}
function stockText(module: Module, stock: StockEffect) {
  if (stock.direction === 'REVERSE') return '，并撤销本单已过账的库存变动'
  const detail = module.fields.find(f => f.id === stock.detail)
  const label = (id: string | null) => detail?.columns.find(c => c.id === id)?.label || '未选择列'
  return `，并按「${detail?.label || '未选择明细'}」每行的「${label(stock.quantity)}」${stock.direction === 'IN' ? '增加' : '扣减'}所选「${label(stock.item)}」的库存`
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
  if (!response.ok) throw new Error(data.message || `操作失败 (${response.status})`)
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
