// 表达式按字段标识保存，界面上按字段名称显示和输入。这里负责两者互换，语法与服务端 Expr 一致。
import type { Definition, Field, Module } from './platform'

export interface Shape { fields: Field[]; states: string[] }
export type Root = 'doc' | 'line' | 'target'
export interface Env {
  definition: Definition; self: Shape; roots: Partial<Record<Root, Shape>>; selfTitle?: string
}

export const rootNames: Record<Root, string> = { doc: '本单', line: '本行', target: '目标' }

export const shapeOf = (m: Module): Shape => ({ fields: m.fields, states: m.states })
export const lineShape = (detail: Field): Shape => ({ fields: detail.columns, states: [] })

export function recordEnv(definition: Definition, m: Module): Env {
  return { definition, self: shapeOf(m), roots: { doc: shapeOf(m) } }
}
/** 关联字段（或明细关联列）的可选条件：裸字段指被选记录，本单/本行指当前单据。 */
export function filterEnv(definition: Definition, m: Module, target: Module, detail?: Field): Env {
  return { definition, self: shapeOf(target), selfTitle: '可选记录',
    roots: { doc: shapeOf(m), ...(detail ? { line: lineShape(detail) } : {}) } }
}
export function initialEnv(definition: Definition, m: Module): Env {
  return { definition, self: shapeOf(m), roots: {} }
}
export function effectEnv(definition: Definition, m: Module, each?: Field, target?: Module): Env {
  return { definition, self: shapeOf(m), roots: {
    doc: shapeOf(m), ...(each ? { line: lineShape(each) } : {}), ...(target ? { target: shapeOf(target) } : {}),
  } }
}

const pattern = /(\d+(?:\.\d+)?)|('(?:[^']|'')*'|"(?:[^"]|"")*")|(【[^】]*】)|([\p{L}_][\p{L}\p{N}_]*)|(\|\||&&|==|!=|<>|>=|<=|[=<>!+\-*/%()[\],.])/gu
interface Token { type: 'number' | 'string' | 'quoted' | 'name' | 'op'; text: string; start: number; end: number }
function lex(source: string): Token[] {
  return [...source.matchAll(pattern)].map(m => ({
    type: m[1] !== undefined ? 'number' : m[2] !== undefined ? 'string' : m[3] !== undefined ? 'quoted'
      : m[4] !== undefined ? 'name' : 'op',
    text: m[0], start: m.index, end: m.index + m[0].length,
  }))
}

const keywords = new Set(['and', 'or', 'not', 'in', 'true', 'false', 'null'])
const reserved = new Set(['本单', '本行', '目标', '主状态', 'state', 'id', 'doc', 'line', 'target'])
const aggregates = new Set(['sum', 'count', 'all', 'any'])
const plain = /^[\p{L}_][\p{L}\p{N}_]*$/u

function display(f: Field, shape: Shape) {
  const label = f.label
  if (!label || label.includes('】') || shape.fields.filter(o => o.label === label).length > 1) return f.id
  return plain.test(label) && !keywords.has(label.toLowerCase()) && !reserved.has(label) ? label : `【${label}】`
}

function rootOf(text: string, mode: 'labels' | 'ids'): Root | undefined {
  if (text === 'doc' || text === 'line' || text === 'target') return text
  if (mode === 'ids') return (Object.keys(rootNames) as Root[]).find(r => rootNames[r] === text)
}

interface Analysis { text: string; fields: Set<Field>; unknown: string[]; stateReads: StateRead[] }
/** 读取某模块主状态的路径，first/last 为首尾词法单元下标。 */
interface StateRead { first: number; last: number; states: string[] }

/** mode=labels：标识转名称；mode=ids：名称转标识。无法识别的部分原样保留，由服务端报错。 */
function analyze(source: string, env: Env, mode: 'labels' | 'ids'): Analysis {
  const tokens = lex(source)
  const edits: { token: Token; text: string }[] = []
  const fields = new Set<Field>()
  const unknown: string[] = []
  const stateReads: StateRead[] = []
  const frames: { fn: string; arg: number; detail?: Field }[] = []
  const moduleShape = (id: string | null) => {
    const m = env.definition.modules.find(m => m.id === id)
    return m && shapeOf(m)
  }
  const replace = (token: Token, text: string) => {
    if (token.text !== text) edits.push({ token, text })
  }
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i]!
    if (token.type === 'op') {
      if (token.text === '(' || token.text === '[') {
        const prev = tokens[i - 1]
        frames.push({ fn: token.text === '(' && prev?.type === 'name' ? prev.text : '', arg: 0 })
      } else if (token.text === ')' || token.text === ']') frames.pop()
      else if (token.text === ',' && frames.length) frames[frames.length - 1]!.arg++
      continue
    }
    if (token.type !== 'name' && token.type !== 'quoted') continue
    if (token.type === 'name' && (tokens[i + 1]?.text === '(' || keywords.has(token.text.toLowerCase()))) continue
    const start = i
    const parts = [token]
    while (tokens[i + 1]?.text === '.' && (tokens[i + 2]?.type === 'name' || tokens[i + 2]?.type === 'quoted')) {
      parts.push(tokens[i + 2]!)
      i += 2
    }
    let shape: Shape | undefined = env.self
    let index = 0
    const first = parts[0]!
    const root = parts.length > 1 && first.type === 'name' ? rootOf(first.text, mode) : undefined
    if (root) {
      const each = [...frames].reverse().find(f => f.detail && f.arg > 0)?.detail
      const rooted: Shape | undefined = root === 'line' && each ? lineShape(each) : env.roots[root]
      if (rooted) {
        shape = rooted
        index = 1
        replace(first, mode === 'labels' ? rootNames[root] : root)
      }
    }
    let found: Field | undefined
    for (; index < parts.length && shape; index++) {
      const part = parts[index]!
      const key = part.type === 'quoted' ? part.text.slice(1, -1) : part.text
      const last = index === parts.length - 1
      found = mode === 'ids' ? shape.fields.find(f => f.label === key) : undefined
      found ??= shape.fields.find(f => f.id === key)
      if (found) {
        fields.add(found)
        replace(part, mode === 'labels' ? display(found, shape) : found.id)
        shape = found.type === 'REFERENCE' ? moduleShape(found.target)
          : found.type === 'DETAIL' ? lineShape(found) : undefined
        continue
      }
      if (last && shape.states.length && (key === 'state' || mode === 'ids' && key === '主状态')) {
        replace(part, mode === 'labels' ? '主状态' : 'state')
        stateReads.push({ first: start, last: i, states: shape.states })
      } else if (!(last && key === 'id')) unknown.push(key)
      break
    }
    const frame = frames[frames.length - 1]
    if (frame && aggregates.has(frame.fn) && frame.arg === 0 && found?.type === 'DETAIL') frame.detail = found
  }
  let text = ''
  let from = 0
  for (const edit of edits.sort((a, b) => a.token.start - b.token.start)) {
    text += source.slice(from, edit.token.start) + edit.text
    from = edit.token.end
  }
  return { text: text + source.slice(from), fields, unknown, stateReads }
}

const equality = new Set(['==', '=', '!=', '<>'])
/**
 * 状态改名：替换与该模块主状态比较（含 in 列表）的文本常量。
 * assigned 表示整个表达式的结果就是该模块的状态，其中不参与比较的文本常量一并替换。
 */
export function renameStateLiteral(source: string, env: Env, states: string[], from: string, to: string,
  assigned: boolean) {
  const tokens = lex(source)
  const targets = new Set<number>()
  const listed = new Set<number>()
  for (let i = 0; i < tokens.length; i++) {
    if (tokens[i]!.text.toLowerCase() !== 'in' || tokens[i + 1]?.text !== '(') continue
    for (let j = i + 2; j < tokens.length && tokens[j]!.text !== ')'; j++) listed.add(j)
  }
  for (const read of analyze(source, env, 'labels').stateReads) {
    if (read.states !== states) continue
    if (equality.has(tokens[read.last + 1]?.text ?? '')) targets.add(read.last + 2)
    if (equality.has(tokens[read.first - 1]?.text ?? '')) targets.add(read.first - 2)
    let next = read.last + 1
    if (tokens[next]?.text.toLowerCase() === 'not') next++
    if (tokens[next]?.text.toLowerCase() === 'in' && tokens[next + 1]?.text === '(') {
      for (let j = next + 2; listed.has(j); j++) targets.add(j)
    }
  }
  if (assigned) {
    tokens.forEach((_, i) => {
      if (!listed.has(i) && !equality.has(tokens[i - 1]?.text ?? '') && !equality.has(tokens[i + 1]?.text ?? '')) {
        targets.add(i)
      }
    })
  }
  let text = ''
  let start = 0
  tokens.forEach((token, i) => {
    if (!targets.has(i) || token.type !== 'string') return
    const quote = token.text[0]!
    if (token.text.slice(1, -1).replaceAll(quote + quote, quote) !== from) return
    text += source.slice(start, token.start) + quote + to.replaceAll(quote, quote + quote) + quote
    start = token.end
  })
  return text + source.slice(start)
}

const halfWidth: Record<string, string> = {
  '（': '(', '）': ')', '，': ',', '＝': '=', '！': '!', '＞': '>', '＜': '<', '．': '.', '＋': '+', '－': '-',
  '×': '*', '÷': '/', '≥': '>=', '≤': '<=', '≠': '!=',
}
/** 引号和【】之外的全角符号转为半角。 */
function normalize(source: string) {
  let result = ''
  let closing = ''
  for (const c of source) {
    if (closing) {
      if (closing.includes(c)) {
        result += closing[0]
        closing = ''
      } else result += c
    } else if (c === "'" || c === '‘' || c === '’') {
      result += "'"
      closing = "'’‘"
    } else if (c === '"' || c === '“' || c === '”') {
      result += '"'
      closing = '"”“'
    } else {
      if (c === '【') closing = '】'
      result += halfWidth[c] ?? c
    }
  }
  return result
}

export const toLabels = (source: string, env: Env) => analyze(source, env, 'labels').text
export const toIds = (source: string, env: Env) => analyze(normalize(source), env, 'ids').text
export const unresolved = (source: string, env: Env) => analyze(source, env, 'labels').unknown
export const references = (source: string, env: Env) => analyze(source, env, 'labels').fields

/** 把服务端提示中的字段标识换成名称。 */
export function readable(message: string, definition: Definition) {
  const labels = new Map<string, string>()
  for (const m of definition.modules ?? []) {
    for (const f of m.fields) {
      labels.set(f.id, f.label)
      for (const c of f.columns ?? []) labels.set(c.id, c.label)
    }
  }
  const named = (text: string) => text.replace(/[\p{L}_][\p{L}\p{N}_]*/gu, word => labels.get(word) || word)
  return message.replace(/表达式「(.*?)」：/g, (_, source) => `表达式「${named(source)}」：`)
    .replace(/\bk[0-9a-f]{16}\b/g, id => labels.get(id) || id)
}

export interface Suggestions { group: string; items: { label: string; text: string }[] }
/** 可插入的字段、汇总和常用函数。 */
export function suggestions(env: Env): Suggestions[] {
  const moduleOfRef = (f: Field) => env.definition.modules.find(m => m.id === f.target)
  function list(shape: Shape, prefix: string) {
    const items: Suggestions['items'] = []
    const add = (text: string) => items.push({ label: text, text })
    if (shape.states.length) add(prefix + '主状态')
    for (const f of shape.fields) {
      if (f.type === 'FILE') continue
      const name = prefix + display(f, shape)
      if (f.type === 'DETAIL') {
        add(`count(${name})`)
        const columns = lineShape(f)
        for (const c of f.columns) {
          if (c.type === 'NUMBER' || c.type === 'FORMULA') add(`sum(${name}.${display(c, columns)})`)
        }
        continue
      }
      add(name)
      const target = f.type === 'REFERENCE' ? moduleOfRef(f) : undefined
      if (!target) continue
      const shaped = shapeOf(target)
      if (shaped.states.length > 1) add(`${name}.主状态`)
      for (const t of target.fields) {
        if (t.type !== 'FILE' && t.type !== 'DETAIL') add(`${name}.${display(t, shaped)}`)
      }
    }
    return items
  }
  const groups = [{ group: env.selfTitle ?? '本单字段', items: list(env.self, '') }]
  for (const root of Object.keys(env.roots) as Root[]) {
    const shape = env.roots[root]!
    if (shape.fields === env.self.fields) continue
    groups.push({ group: `${rootNames[root]}字段`, items: list(shape, rootNames[root] + '.') })
  }
  groups.push({ group: '常用函数', items: [
    ['今天', 'today()'], ['现在', 'now()'], ['当前用户', 'user()'], ['当前部门', 'department()'], ['当前岗位', 'role()'],
    ['是否为空', 'empty()'], ['条件取值', 'if(条件, 值1, 值2)'], ['拼接文本', 'concat(值1, 值2)'],
    ['四舍五入', 'round(数值, 2)'], ['在列表中', "值 in ('A', 'B')"],
  ].map(([label, text]) => ({ label: `${label} ${text}`, text: text! })) })
  return groups.filter(g => g.items.length)
}
