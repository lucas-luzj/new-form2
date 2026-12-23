<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted } from 'vue'
import { Back, Plus, Refresh, Clock, EditPen } from '@element-plus/icons-vue'
import RecordTools from './RecordTools.vue'
import Reports from './Reports.vue'
import Assistant from './Assistant.vue'
import ListPreferences from './ListPreferences.vue'
import ScanDesk from './ScanDesk.vue'
import type { Handoff, Metric, ReportGroup } from './platform'
import { filterEnv, references } from './expression'
import { api, can, condition, creditAccount, decimal, defaultColumns, explain, formats, lineValues, scaled, type Application, type Details, type Field, type HistoryItem, type Module, type Row, type Todo, type User } from './platform'

interface RowPage { rows: Row[]; total: number; page: number; size: number }
const props = defineProps<{ app: Application; user: User; focus?: Todo; sandbox?: string }>()
defineEmits<{ close: [] }>()
const modules = props.app.definition.modules
const mod = ref(modules.find(m=>m.id===props.focus?.module) ?? modules[0])
const viewport = window.matchMedia('(max-width: 570px)')
const mobile = ref(viewport.matches)
function resize() { mobile.value = viewport.matches }
onMounted(() => viewport.addEventListener('change', resize))
onUnmounted(() => viewport.removeEventListener('change', resize))
const channels = { DESKTOP: '电脑列表', CARD: '手机卡片', SCAN: '扫码工作台' }
const scanning = ref(false)
const scanned = ref('')
const scanSession = ref(0)
const scanFields = computed(() => mod.value.fields.filter(f => ['TEXT','NUMBER','CHOICE'].includes(f.type)))
const layoutKey = computed(() => {
  if (props.sandbox) return null
  const key = `newform:columns:${props.user.id}:${props.app.id}:${mod.value.id}:${mobile.value ? 'card' : 'desktop'}`
  const specific = mod.value.layouts?.some(l => l.view === (mobile.value ? 'CARD' : 'DESKTOP') && l.role === props.user.role)
  return !props.user.admin && specific ? `${key}:${props.user.role}` : key
})
const defaults = computed(() => defaultColumns(mod.value, mobile.value ? 'CARD' : 'DESKTOP', props.user.admin ? '*' : props.user.role))
const columns = ref(mod.value.fields)
const shown = computed(() => scanning.value ? mod.value.fields : columns.value)
const focused = ref(props.focus?.record)
const rows = ref<Row[]>([])
const page = ref(1)
const pageSize = ref(50)
const total = ref(0)
const sort = ref('')
const descending = ref(false)
const related = ref<Record<string, Row[]>>({})
const search = ref('')
const appliedSearch = ref('')
const status = ref('')
const drill = ref<{ metric: Metric; group: ReportGroup; source: Record<string, string> }>()
function switchModule(next: Module) {
  if (mod.value.id !== next.id) sort.value = ''
  mod.value = next
  scanning.value = false
  scanned.value = ''
  search.value = status.value = ''
  assigned.value = false
  focused.value = undefined
  page.value = 1
}
function selectModule(next: Module) {
  switchModule(next)
  drill.value = undefined
  refresh()
}
function toggleScan() {
  scanning.value = !scanning.value
  scanned.value = ''
  page.value = 1
  refresh()
}
function openSource(metric: Metric, group: ReportGroup, source: Record<string, string>) {
  const module = modules.find(m=>m.id===metric.module)
  if (!module) return
  switchModule(module)
  drill.value = { metric, group, source }
  refresh()
}
const busy = ref(false)
const error = ref('')
const form = ref<HTMLDialogElement>()
const transfer = ref<HTMLDialogElement>()
const handoffDialog = ref<HTMLDialogElement>()
const handoff = ref<{ row: Row; assignees: string[]; replacements: string[]; input: Handoff }>()
const partial = ref<{ row: Row; action?: string; source: string; amount: string; counting?: boolean }>()
const assigned = ref(false)
const fullList = computed(() => scanning.value || !!focused.value)
const listFilter = computed(() => ({
  ...drill.value?.source, search: appliedSearch.value, state: status.value, assigned: String(assigned.value),
}))
const timeline = ref<HTMLDialogElement>()
const history = ref<HistoryItem[]>([])
function decimalSum(left: string, right: string) {
  return decimal((scaled(left) ?? 0n) + (scaled(right) ?? 0n))
}
const historyView = computed(() => {
  const grouped: HistoryItem[] = []
  for (const event of history.value) {
    if (!event.entry) { grouped.push(event); continue }
    const previous = grouped.find(item => item.revision === event.revision
      && item.login === event.login && item.operation === event.operation
      && item.entry?.source === event.entry?.source && item.entry?.destination === event.entry?.destination
      && item.entry?.reverses === event.entry?.reverses)
    if (!previous) grouped.push({ ...event, entry: event.entry ? { ...event.entry } : null })
    else if (previous.entry && event.entry) previous.entry.amount = decimalSum(previous.entry.amount, event.entry.amount)
  }
  return grouped
})
const editing = ref<Row>()
const values = ref<Record<string, string>>({})
const details = ref<Details>({})
const uploads = ref<Record<string, File[]>>({})
const fileFields = computed(() => mod.value.fields.filter(f => f.file))
const lines = computed(() => mod.value.fields.filter(f => f.type === 'DETAIL'))
const lineReferences = computed(() => lines.value.flatMap(detail => detail.columns
  .filter(c => c.type === 'REFERENCE').map(column => ({ detail: detail.id, column }))))
// 由动作效果按增减维护的字段，修改记录时只读。
const maintained = computed(() => new Set(modules.flatMap(m => m.actions.flatMap(a => a.effects ?? []))
  .filter(e => e.module === mod.value.id).flatMap(e => e.set).filter(s => s.op !== 'SET').map(s => s.field)))
function referenced(target: string, record?: Record<string, string>, rows?: Details) {
  return [...mod.value.fields.filter(f => f.target === target).map(f => record?.[f.id]),
    ...lineReferences.value.filter(r => r.column.target === target)
      .flatMap(r => rows?.[r.detail]?.map(line => line[r.column.id]) ?? [])]
    .filter((id): id is string => !!id)
}
function referenceTargets() {
  return new Set([...mod.value.fields, ...lineReferences.value.map(r => r.column)].map(f => f.target).filter((id): id is string => !!id))
}
function lineText(c: Field, line: Record<string, string>) {
  const raw = line[c.id]
  if (c.type !== 'REFERENCE' || !raw || !c.target) return raw || '—'
  const linked = related.value[c.target]?.find(r => r.id === raw) ?? choices.value[c.target]?.rows.find(r => r.id === raw)
  return linked ? caption(c.target, linked) : '关联记录不可见'
}
function pickReference(detail: Field, line: Record<string, string>, column: Field) {
  const source = options(detail, column, line).find(r => r.id === line[column.id])
  for (const c of detail.columns) {
    if (c.lookup?.column !== column.id) continue
    const value = source?.values[c.lookup.field]
    if (value) line[c.id] = value
    else delete line[c.id]
  }
}
function lineTotal(detail: Field) {
  return decimal((details.value[detail.id] ?? []).reduce((sum, line) =>
    sum + (scaled(lineValues(detail, line)[detail.total!] ?? '') ?? 0n), 0n))
}
const regular = computed(() => mod.value.fields.filter(f => !f.snapshot && !['DETAIL','FORMULA','DURATION','FILE','DECISION','STATE'].includes(f.type)))
const decisions = computed(() => mod.value.fields.filter(f => f.decision))
const needs = (f: Field) => f.required && !(f.initial && !editing.value)
const canWrite = computed(() => can(props.user, mod.value.writeRole))
const canCreate = computed(() => canWrite.value && !props.app.blockedCreates?.includes(mod.value.id))
const voucher = computed(() => modules.find(m => m.allocation && m.fields.some(f => f.target === mod.value.id
  && (f.id === m.allocation?.demand.reference || f.id === m.allocation?.supply.reference))))
const credit = computed(() => modules.find(m => m.allocation?.creditLimit && creditAccount(modules, m)?.id === mod.value.id))
const allocationUnit = computed(() => (credit.value ?? voucher.value)?.allocation?.unit)
const delivered = computed(() => voucher.value?.allocation?.fulfillment)
const progressLabel = computed(() => credit.value ? '额度使用' : delivered.value ? '交付进度' : '分配进度')
const remainingLabel = computed(() => credit.value ? '可用额度' : !delivered.value ? '待分配' :
  voucher.value?.fields.find(f => f.id===voucher.value?.allocation?.supply.reference)?.target===mod.value.id ? '可用库存' : '待交付')
const prefix = props.sandbox ? `rehearsals/${props.sandbox}/${props.user.id}/` : ''
const path = (key: string) => `${prefix}apps/${props.app.id}/${key}`
const selectRows = (key: string, ids: string[]) => api<Row[]>(`${path(key)}/selected?release=${props.app.active}`, ids)
const visible = computed(() => rows.value.filter(row => scanning.value ? row.id===scanned.value :
  (!focused.value || row.id===focused.value) && (!assigned.value || row.pending?.assigned)
    && (!fullList.value || (!status.value || row.state === status.value) && (!search.value.trim() || mod.value.fields.some(f =>
      display(f, row).toLowerCase().includes(search.value.trim().toLowerCase()))))))

async function output(kind: 'PRINT' | 'CSV', run: () => void) {
  if (busy.value || !visible.value.length) return
  busy.value = true
  error.value = ''
  try {
    const query = new URLSearchParams({ release: String(props.app.active), ...(fullList.value ? {} : listFilter.value) })
    const selected = visible.value
    const items = selected.map(row => ({ record: row.id, revision: row.revision }))
    const result = await api<{ count: number }>(`${path(mod.value.id)}/output?${query}`, {
      kind, identity: props.user, rows: items,
    })
    if (result.count !== items.length || visible.value !== selected) throw new Error('输出记录已变化，请刷新重试')
    if (form.value?.isConnected) run()
  } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
function printList() { output('PRINT', () => window.print()) }

function caption(id: string, row: Row) {
  const label = modules.find(m => m.id === id)?.fields.find(f => f.type !== 'REFERENCE')
  return (label && row.values[label.id]) || row.id.slice(0, 8)
}
function display(f: Field, row: Row) {
  const raw = row.values[f.id]
  if (f.file) return row.files[f.id]?.map(file => file.name).join('、') ?? ''
  if (f.type === 'DETAIL') return `${row.details[f.id].length} 行${f.total ? ` · 合计 ${raw}` : ''}`
  if (f.type !== 'REFERENCE' || !raw || !f.target) return raw ?? ''
  const linked = related.value[f.target]?.find(r => r.id === raw)
  return linked ? caption(f.target, linked) : '关联记录不可见'
}
async function resolveLinks(records: Row[]) {
  for (const id of referenceTargets()) {
    const known = new Map((related.value[id] ?? []).map(row => [row.id, row]))
    const ids = [...new Set(records.flatMap(row => referenced(id, row.values, row.details)).filter(key=>!known.has(key)))]
    for (let offset = 0; offset < ids.length; offset += 100) {
      for (const row of await selectRows(id, ids.slice(offset, offset + 100))) known.set(row.id,row)
    }
    related.value[id] = [...known.values()]
  }
}
async function lookup(text: string, field?: string) {
  busy.value = true
  try {
    const found = await api<Row[]>(`${path(mod.value.id)}/lookup?release=${props.app.active}`, { text, field })
    await resolveLinks(found)
    return found
  } finally { busy.value = false }
}
async function refresh() {
  busy.value = true
  error.value = ''
  rows.value = []
  related.value = {}
  try {
    if (scanning.value) {
      scanned.value = ''
      scanSession.value++
      return
    }
    if (focused.value) {
      rows.value = await selectRows(mod.value.id, [focused.value])
      total.value = rows.value.length
    } else {
      appliedSearch.value = search.value.trim()
      const query = new URLSearchParams({
        ...listFilter.value,
        release: String(props.app.active), page: String(page.value), size: String(pageSize.value),
        descending: String(descending.value),
      })
      if (sort.value) query.set('sort', sort.value)
      let result = await api<RowPage>(`${path(mod.value.id)}/page?${query}`)
      const lastPage = Math.max(1, Math.ceil(result.total / result.size))
      if (result.page > lastPage) {
        query.set('page', String(lastPage))
        result = await api<RowPage>(`${path(mod.value.id)}/page?${query}`)
      }
      rows.value = result.rows
      total.value = result.total
      page.value = result.page
    }
    await resolveLinks(rows.value)
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(refresh)

const choices = ref<Record<string, RowPage & { search: string; applied: string }>>({})
async function loadChoices(id: string, number: number, term = '', selected = referenced(id, values.value, details.value)) {
  const query = new URLSearchParams({ release: String(props.app.active), page: String(number), size: '50', search: term })
  const result = await api<RowPage>(`${path(id)}/page?${query}`)
  const retained = [...(choices.value[id]?.rows ?? []), ...(related.value[id] ?? [])]
    .filter(row => selected.includes(row.id))
  const options = new Map([...retained, ...result.rows].map(row=>[row.id,row]))
  choices.value[id] = { ...result, rows: [...options.values()], search: term, applied: term }
}
async function changeChoices(id: string, number: number, term: string) {
  busy.value = true
  error.value = ''
  try { await loadChoices(id,number,term) }
  catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}

// 带可选条件的关联字段按当前单据内容向服务端取候选，请求内容即缓存键。
const editorOpen = ref(false)
const filtered = ref<Record<string, RowPage>>({})
const terms = ref<Record<string, { search: string; applied: string; page: number }>>({})
const loading = new Set<string>()
const pickerId = (field: Field, column?: Field) => column ? `${field.id}.${column.id}` : field.id
const unfilteredTargets = computed(() => new Set([...mod.value.fields, ...lineReferences.value.map(r => r.column)]
  .filter(f => f.type === 'REFERENCE' && !f.filter).map(f => f.target)))
const dependencies = computed(() => {
  const result: Record<string, Set<string>> = {}
  const add = (field: Field, column?: Field) => {
    const reference = column ?? field
    const target = modules.find(m => m.id === reference.target)
    if (!reference.filter || !target) return
    const env = filterEnv(props.app.definition, mod.value, target, column ? field : undefined)
    result[pickerId(field, column)] = new Set([...references(reference.filter, env)].map(f => f.id))
  }
  for (const f of mod.value.fields) if (f.type === 'REFERENCE') add(f)
  for (const r of lineReferences.value) add(mod.value.fields.find(f => f.id === r.detail)!, r.column)
  return result
})
function choiceKey(field: Field, column?: Field, line?: Record<string, string>) {
  const id = pickerId(field, column)
  const used = dependencies.value[id]
  const own = (column ?? field).id
  const pick = (source: Record<string, string>, fields: Field[]) => Object.fromEntries(fields
    .filter(f => f.id !== own && used?.has(f.id) && source[f.id]).map(f => [f.id, source[f.id]]))
  const term = terms.value[id]
  return JSON.stringify({
    release: props.app.active, field: field.id, column: column?.id ?? null,
    values: pick(values.value, mod.value.fields),
    line: column && line ? pick(lineValues(field, line), field.columns) : null,
    search: term?.applied ?? '', page: term?.page ?? 1, size: 50,
  })
}
function options(field: Field, column?: Field, line?: Record<string, string>) {
  const reference = column ?? field
  const target = reference.target!
  if (!reference.filter) return choices.value[target]?.rows ?? []
  const rows = filtered.value[choiceKey(field, column, line)]?.rows ?? []
  const current = column ? line?.[column.id] : values.value[field.id]
  if (!current || rows.some(r => r.id === current)) return rows
  const known = [...(choices.value[target]?.rows ?? []), ...(related.value[target] ?? []),
    ...Object.values(filtered.value).flatMap(p => p.rows)].find(r => r.id === current)
  return known ? [known, ...rows] : rows
}
const filteredPickers = computed(() => {
  const headers = mod.value.fields.filter(f => f.type === 'REFERENCE' && f.filter)
    .map(f => ({ id: f.id, label: f.label, keys: [choiceKey(f)] }))
  const columns = lineReferences.value.filter(r => r.column.filter).map(r => {
    const detail = mod.value.fields.find(f => f.id === r.detail)!
    return { id: pickerId(detail, r.column), label: `${detail.label} · ${r.column.label}`,
      keys: (details.value[r.detail] ?? []).map(line => choiceKey(detail, r.column, line)) }
  })
  return [...headers, ...columns].map(p => ({
    ...p, total: Math.max(0, ...p.keys.map(key => filtered.value[key]?.total ?? 0)),
  }))
})
const wanted = computed(() => editorOpen.value
  ? [...new Set(filteredPickers.value.flatMap(p => p.keys))].join('\n') : '')
let timer: ReturnType<typeof setTimeout> | undefined
watch(wanted, () => {
  clearTimeout(timer)
  timer = setTimeout(loadFiltered, 250)
})
onUnmounted(() => clearTimeout(timer))
async function loadFiltered() {
  const cache = filtered.value
  for (const key of wanted.value.split('\n')) {
    if (!key || cache[key] || loading.has(key)) continue
    loading.add(key)
    try {
      cache[key] = await api<RowPage>(`${path(mod.value.id)}/choices`, JSON.parse(key))
    } catch (e) { error.value = (e as Error).message }
    finally { loading.delete(key) }
  }
}
function searchFiltered(id: string, number: number, applied: string) {
  Object.assign(terms.value[id]!, { page: number, applied })
}
function closeEditor() {
  editorOpen.value = false
  error.value = ''
  uploads.value = {}
}
async function edit(row?: Row) {
  busy.value = true
  choices.value = {}
  filtered.value = {}
  loading.clear()
  terms.value = Object.fromEntries([...mod.value.fields.filter(f => f.filter).map(f => f.id),
    ...lineReferences.value.filter(r => r.column.filter).map(r => `${r.detail}.${r.column.id}`)]
    .map(id => [id, { search: '', applied: '', page: 1 }]))
  values.value = { ...row?.values }
  try {
    for (const id of Object.keys(related.value)) await loadChoices(id, 1, '', referenced(id, row?.values, row?.details))
  } catch (e) {
    error.value = (e as Error).message
    return
  } finally { busy.value = false }
  form.value?.querySelectorAll<HTMLInputElement>('input[type=file]').forEach(input => input.value = '')
  uploads.value = {}
  editing.value = row
  for (const f of mod.value.fields) if (f.formula || f.dateSpan || f.decision || f.snapshot || f.numbering || f.type==='STATE') delete values.value[f.id]
  details.value = {}
  for (const f of lines.value) {
    delete values.value[f.id]
    details.value[f.id] = row ? row.details[f.id].map(line => ({ ...line })) : f.required ? [{}] : []
  }
  error.value = ''
  form.value?.showModal()
  editorOpen.value = true
}
function chooseFiles(f: Field, input: HTMLInputElement) {
  lastRequest = undefined
  delete values.value[f.id]
  delete uploads.value[f.id]
  error.value = ''
  const files = Array.from(input.files ?? [])
  if (!f.file || !files.length) return
  const limit = f.file.maxSizeKB * 1024
  if (files.length > 5 || files.some(file => !file.size || file.size > limit)) {
    error.value = `${f.label}：文件为空、超过 ${f.file.maxSizeKB} KB 或数量超过 5 个`
    input.value = ''
    return
  }
  uploads.value[f.id] = files
}
function act(row: Row, action: string) {
  const move = mod.value.actions.find(a => a.name === action)?.move
  if (move?.partial) {
    error.value = ''
    partial.value = { row, action, source: move.from, amount: '' }
    transfer.value?.showModal()
  } else execute(row, action)
}
const operations = { DELETE: '删除', APPROVE: '审批通过', REJECT: '审批退回', WITHDRAW: '撤回申请', HANDOFF: '审批转交', REVERSE: '冲销', CLAIM: '领取', RELEASE: '退回共享池',
  OPEN_COUNT: '开始盘点', POST_COUNT: '盘点入账', CANCEL_COUNT: '取消盘点' }
function count(row: Row) {
  error.value = ''
  partial.value = { row, source: '', amount: '', counting: true }
  transfer.value?.showModal()
}
function approve(row: Row) {
  if (!row.pending?.partial || !mod.value.ledger) return execute(row,undefined,'APPROVE')
  error.value = ''
  const source = mod.value.ledger.accounts[1]
  partial.value = { row, source, amount: row.pending.agreed ?? row.position?.balances[source] ?? '' }
  transfer.value?.showModal()
}
async function startHandoff(row: Row) {
  busy.value = true
  error.value = ''
  try {
    const choices = await api<{ assignees: string[]; replacements: string[] }>(`${path(mod.value.id)}/${row.id}/handoff?release=${props.app.active}`)
    handoff.value = { row, ...choices, input: { from: '', to: '', reason: '' } }
    handoffDialog.value?.showModal()
  } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
let lastRequest: { key: string; id: string } | undefined
async function execute(row?: Row, action?: string, special?: keyof typeof operations, amount?: string) {
  const label = special ? operations[special] : action
  const unit = row?.stock?.unit ?? mod.value.ledger?.unit
  const question = special === 'DELETE' ? '确认删除这条记录？删除后无法恢复。' : `确认执行「${label}」${amount ? ` ${amount} ${unit}` : ''}？`
  if (busy.value || (label && !confirm(question))) return
  busy.value = true
  error.value = ''
  try {
    const command = {
      release: props.app.active, operation: special ?? (action ? 'ACTION' : row ? 'UPDATE' : 'CREATE'),
      channel: scanning.value ? 'SCAN' : mobile.value ? 'CARD' : 'DESKTOP',
      action: action ?? null, values: label ? {} : values.value, id: row?.id ?? null, revision: row?.revision ?? 0,
      details: label ? {} : details.value, amount, reverses: special === 'REVERSE' ? row?.position?.reversible ?? row?.allocation?.reversible : undefined,
      handoff: special === 'HANDOFF' ? handoff.value?.input : undefined,
    }
    const key = mod.value.id + JSON.stringify(command)
    if (lastRequest?.key !== key) lastRequest = { key, id: crypto.randomUUID() }
    const request = { ...command, requestId: lastRequest.id }
    if (!label && Object.keys(uploads.value).length) {
      const data = new FormData()
      data.append('command', JSON.stringify(request))
      let total = 0
      for (const [id, files] of Object.entries(uploads.value)) {
        for (const file of files) {
          total += file.size
          data.append(`file-${id}`, file)
        }
      }
      if (total > 10 * 1024 * 1024) throw new Error('一次提交的附件不能超过 10 MB')
      await api<Row>(path(mod.value.id), data)
    } else await api<Row>(path(mod.value.id), request)
    lastRequest = undefined
    form.value?.close()
    transfer.value?.close()
    handoffDialog.value?.close()
    search.value = ''
    status.value = ''
    await refresh()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function showHistory(row: Row) {
  error.value = ''
  busy.value = true
  try {
    history.value = await api<HistoryItem[]>(`${path(mod.value.id)}/${row.id}/history?release=${props.app.active}`)
    timeline.value?.showModal()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="heading">
    <div><button class="link" @click="$emit('close')"><Back />{{ sandbox ? '返回设计' : '应用中心' }}</button>
      <h1>{{ app.definition.name }} <span class="badge">{{ sandbox ? '彩排中' : `运行中 · v${app.active}` }}</span></h1>
    </div>
    <button v-if="canCreate && !scanning" class="primary" :disabled="busy" @click="edit()"><Plus />新建{{ mod.name }}</button>
  </div>
  <fieldset :disabled="busy" class="card runtime">
    <div class="tabs">
      <button v-for="m in modules" :key="m.id" :aria-pressed="mod.id===m.id" @click="selectModule(m)">{{ m.name }}</button>
      <button v-if="scanFields.length" :aria-pressed="scanning" @click="toggleScan">{{ scanning ? '退出扫码' : '扫码工作台' }}</button>
      <Reports v-if="!scanning" :app="app" :prefix="prefix" @drill="openSource" />
      <Assistant v-if="!scanning" :key="mod.id" :module="mod" :definition="app.definition" :display="display" :path="path(mod.id)" :release="app.active" :user="user"
        :visits="app.definition.visitBinding?.visit===mod.id" :lookup="lookup"
        @completed="refresh" @search="drill=undefined; focused=undefined; assigned=false; status=''; search=$event; page=1; refresh()" />
    </div>
    <ScanDesk v-if="scanning" :key="scanSession" v-model="scanned" :fields="scanFields" :lookup="lookup" :busy="busy" @found="rows=$event" />
    <p v-if="drill && !scanning" class="notice">报表来源：{{ drill.metric.name }} · {{ drill.group.month }} {{ drill.group.key }} {{ drill.metric.state }}
      <button class="link" @click="drill=undefined; page=1; refresh()">清除报表筛选</button>
    </p>
    <div v-show="!scanning" class="filters">
      <input v-model="search" placeholder="搜索记录" aria-label="搜索记录" @keyup.enter="page=1; refresh()">
      <select v-model="status" aria-label="筛选状态" @change="page=1; refresh()">
        <option value="">全部状态</option><option v-for="s in mod.states" :key="s">{{ s }}</option>
      </select>
      <select v-model="sort" :disabled="fullList" aria-label="排序字段" @change="page=1; refresh()">
        <option value="">按记录</option><option value="revision">按修订</option>
        <option v-for="f in mod.fields.filter(f=>f.type!=='FILE' && (f.type!=='DETAIL' || f.total))" :key="f.id" :value="f.id">{{ f.label }}</option>
      </select>
      <button class="link" :disabled="fullList" @click="descending=!descending; page=1; refresh()">{{ descending ? '降序' : '升序' }}</button>
      <button class="link" :disabled="!visible.length" @click="printList">打印</button>
      <button @click="refresh"><Refresh />刷新</button>
      <ListPreferences :fields="mod.fields" :mobile="mobile" :storage-key="layoutKey" :defaults="defaults" @change="columns=$event" />
      <button v-if="focused" @click="focused=undefined; page=1; refresh()">显示全部记录</button>
      <button :aria-pressed="assigned"
        @click="assigned=!assigned; page=1; refresh()">待我审批{{ assigned ? ` · ${fullList ? visible.length : total}` : '' }}</button>
      <RecordTools :key="mod.id" :module="mod" :modules="modules" :rows="visible" :display="display" :path="path(mod.id)" :release="app.active" :can-create="canCreate"
        :filter="fullList ? undefined : listFilter"
        @export="output('CSV', $event)"
        @filter="if (!fullList) search=appliedSearch; status=$event; page=1; refresh()"
        @imported="focused=undefined; assigned=false; search=''; status=''; page=1; refresh()" />
      <small v-if="fullList">共 {{ visible.length }} 条</small>
      <small v-else>第 {{ page }} 页 · 共 {{ total }} 条</small>
    </div>
    <p v-if="error && !form?.open && !transfer?.open && !handoffDialog?.open" class="error" role="alert">{{ error }}</p>
    <div v-if="!scanning || scanned" class="table-wrap">
      <table>
        <thead><tr><th v-for="f in shown" :key="f.id">{{ f.label }}</th><th v-if="mod.ledger">余额（{{ mod.ledger.unit }}）</th><th v-if="allocationUnit">{{ remainingLabel }}（{{ allocationUnit }}）</th><th v-if="allocationUnit">{{ progressLabel }}</th><th>状态</th><th>操作</th></tr></thead>
        <tbody><tr v-for="row in visible" :key="row.id">
          <td v-for="f in shown" :key="f.id" :data-label="f.label">
            <details v-if="f.type==='DETAIL' && row.details[f.id].length">
              <summary>{{ display(f,row) }}</summary>
              <p v-for="(line,n) in row.details[f.id]" :key="n">{{ f.columns.map(c=>`${c.label}：${lineText(c,line)}`).join(' · ') }}</p>
            </details>
            <template v-else-if="f.file && row.files[f.id]?.length">
              <div v-for="file in row.files[f.id]" :key="file.id">
                <a :href="`/api/platform/${path(mod.id)}/${row.id}/files/${f.id}/${file.id}?release=${app.active}`"
                  :download="file.name">{{ file.name }}</a> <small>{{ Math.ceil(file.size/1024) }} KB</small>
              </div>
            </template>
            <template v-else>{{ display(f,row) || '—' }}</template>
          </td>
          <td v-if="mod.ledger && row.position" :data-label="`余额（${mod.ledger.unit}）`">
            <div v-for="(account,n) in mod.ledger.accounts" :key="account">{{ account }}{{ n ? '' : '（共享）' }}：{{ row.position.balances[account] }}</div>
            <div v-if="row.position.refundDue!=null">累计应退：{{ row.position.refundDue }} 元（未执行退款）</div>
          </td>
          <td v-if="allocationUnit" :data-label="`${remainingLabel}（${allocationUnit}）`">{{ row.allocation?.remaining ?? '—' }}</td>
          <td v-if="allocationUnit" :data-label="progressLabel">{{ row.allocation?.progress }}<template v-if="row.allocation?.allocated != null"> · {{ credit ? '已占用' : delivered ? '已交付' : '已分配' }} {{ row.allocation.allocated }} {{ allocationUnit }}</template></td>
          <td data-label="状态"><span class="badge">{{ row.state }}</span>
            <p v-if="row.pending">v{{ row.pending.release }} · 第 {{ row.pending.step }} 步 · {{ row.pending.role }}{{ row.pending.unanimous ? '会签' : '或签' }}{{ row.pending.suspended ? ' · 已超时挂起，待管理员转交' : '' }}</p>
            <p v-if="mod.claim">{{ row.holder ? `持有人：${row.holder.login}${row.holder.review ? ' · 自动回收待核实' : ''}` : '共享池' }}</p>
            <template v-if="row.stock">
              <p>共享余额：{{ row.stock.available }} {{ row.stock.unit }}</p>
              <p v-if="row.stock.cutoff">盘点中 · 截止 {{ row.stock.cutoff }} · 账面 {{ row.stock.book }} {{ row.stock.unit }}</p>
            </template>
          </td>
          <td><div class="tabs">
            <button v-if="canWrite && !row.pending && (!row.holder || row.holder.mine || user.admin) && row.state===mod.states[0]" class="link" @click="edit(row)"><EditPen />修改</button>
            <button v-if="canWrite && !row.pending && (!row.holder || row.holder.mine || user.admin) && row.state===mod.states[0]" class="link" @click="execute(row,undefined,'DELETE')">删除</button>
            <button v-if="mod.claim && !row.holder && can(user,mod.claim.role)" @click="execute(row,undefined,'CLAIM')">领取</button>
            <button v-if="row.holder && (row.holder.mine || user.admin)" @click="execute(row,undefined,'RELEASE')">退回共享池</button>
            <button v-for="action in row.actions" :key="action" @click="act(row,action)">{{ action }}</button>
            <template v-if="row.pending?.assigned">
              <button class="primary" @click="approve(row)">审批通过</button>
              <button @click="execute(row,undefined,'REJECT')">审批退回</button>
            </template>
            <button v-if="row.pending?.withdrawable" @click="execute(row,undefined,'WITHDRAW')">撤回申请</button>
            <button v-if="user.admin && row.pending" @click="startHandoff(row)">转交审批</button>
            <button v-if="row.position?.reversible" @click="execute(row,undefined,'REVERSE')">冲销第 {{ row.position.reversible }} 版流水</button>
            <button v-if="row.allocation?.reversible" @click="execute(row,undefined,'REVERSE')">冲销分配</button>
            <template v-if="row.stock?.allowed">
              <button v-if="!row.stock.cutoff" @click="execute(row,undefined,'OPEN_COUNT')">开始盘点</button>
              <template v-else>
                <button @click="count(row)">登记实盘</button>
                <button @click="execute(row,undefined,'CANCEL_COUNT')">取消盘点</button>
              </template>
            </template>
            <button class="link" @click="showHistory(row)"><Clock />历史</button>
          </div></td>
        </tr></tbody>
      </table>
    </div>
    <div v-if="!scanning && !visible.length && !error" class="empty">{{ busy ? '正在加载…' : search || status ? '没有匹配的记录' : '暂无记录' }}</div>
    <div v-if="!fullList && total>pageSize" class="actions">
      <button :disabled="page===1 || busy" @click="page--; refresh()">上一页</button>
      <select v-model.number="pageSize" @change="page=1; refresh()"><option :value="25">25 条/页</option><option :value="50">50 条/页</option><option :value="100">100 条/页</option></select>
      <button :disabled="page*pageSize>=total || busy" @click="page++; refresh()">下一页</button>
    </div>
    <details v-if="mod.actions.length || decisions.length"><summary>查看业务规则</summary>
      <div v-for="f in decisions" :key="f.id">
        <b>{{ f.label }} · {{ f.decision?.hit === 'FIRST' ? '从上到下取首个匹配项' : '只允许命中一行' }}</b>
        <p v-for="(row,n) in f.decision?.rows" :key="n">
          {{ n+1 }}. 当{{ row.conditions.map(rule=>condition(mod,rule)).join('，且') }}时，结果为「{{ row.result }}」。
        </p>
        <p>都不匹配时，结果为「{{ f.decision?.fallback }}」。</p>
      </div>
      <p v-for="a in mod.actions" :key="a.name">{{ explain(mod,a,app.definition) }}</p>
    </details>
  </fieldset>
  <dialog ref="form" :class="{wide:lines.length}" @cancel="busy && $event.preventDefault()" @close="closeEditor">
    <form @submit.prevent="execute(editing)">
      <h2>{{ editing ? '修改' : '新建' }}{{ mod.name }}</h2>
      <fieldset :disabled="busy" class="grid">
        <template v-for="(options,id) in choices" :key="id">
          <div v-if="unfilteredTargets.has(id) && (options.total>options.size || options.applied)" class="full row-line">
            <label>查找关联的{{ modules.find(m=>m.id===id)?.name }}<input v-model="options.search"
              @keydown.enter.prevent="changeChoices(id,1,options.search)"></label>
            <button type="button" @click="changeChoices(id,1,options.search)">查找候选</button>
            <button type="button" :disabled="options.page===1" @click="changeChoices(id,options.page-1,options.applied)">上页</button>
            <span>第 {{ options.page }} 页 · 匹配 {{ options.total }} 条，保留已选记录</span>
            <button type="button" :disabled="options.page*options.size>=options.total" @click="changeChoices(id,options.page+1,options.applied)">下页</button>
          </div>
        </template>
        <template v-for="p in filteredPickers" :key="p.id">
          <div v-if="terms[p.id] && (p.total>50 || terms[p.id].applied)" class="full row-line">
            <label>查找{{ p.label }}的可选记录<input v-model="terms[p.id].search"
              @keydown.enter.prevent="searchFiltered(p.id,1,terms[p.id].search)"></label>
            <button type="button" @click="searchFiltered(p.id,1,terms[p.id].search)">查找候选</button>
            <button type="button" :disabled="terms[p.id].page===1" @click="searchFiltered(p.id,terms[p.id].page-1,terms[p.id].applied)">上页</button>
            <span>第 {{ terms[p.id].page }} 页 · 匹配 {{ p.total }} 条</span>
            <button type="button" :disabled="terms[p.id].page*50>=p.total" @click="searchFiltered(p.id,terms[p.id].page+1,terms[p.id].applied)">下页</button>
          </div>
        </template>
        <label v-for="f in regular" :key="f.id" :class="{full:f.type==='MEMO'}">
          {{ f.label }}{{ needs(f) ? ' *' : '' }}<small v-if="!editing && f.initial">（留空使用默认值）</small>
          <textarea v-if="f.type==='MEMO'" v-model="values[f.id]" :required="needs(f)" maxlength="4000"></textarea>
          <select v-else-if="f.type==='CHOICE'" v-model="values[f.id]" :required="needs(f)">
            <option value="">请选择</option><option v-for="o in f.options" :key="o">{{ o }}</option>
          </select>
          <select v-else-if="f.type==='REFERENCE' && f.target" v-model="values[f.id]" :required="needs(f)">
            <option value="">请选择</option>
            <option v-for="r in options(f)" :key="r.id" :value="r.id">{{ caption(f.target,r) }} · {{ r.id.slice(0,6) }}{{ r.allocation?.remaining != null ? ` · 剩余 ${r.allocation.remaining} ${r.allocation.unit}` : '' }}</option>
          </select>
          <input v-else-if="f.numbering" :value="editing?.values[f.id] ?? ''" placeholder="保存时自动编号" readonly>
          <input v-else v-model="values[f.id]" :type="f.type==='DATE'?'date':f.type==='DATETIME'?'datetime-local':'text'" :inputmode="f.type==='NUMBER'?'decimal':'text'"
            :required="needs(f)" maxlength="300" :readonly="!!editing && maintained.has(f.id)"
            :title="editing && maintained.has(f.id) ? '由业务动作自动维护' : undefined">
        </label>
        <section v-for="f in fileFields" :key="f.id" class="full">
          <label>{{ f.label }}{{ f.required ? ' *' : '' }}
            <input type="file" :multiple="f.file?.multiple" :accept="f.file?.accept.map(k=>formats[k]).join(',')"
              :required="f.required && !editing?.files[f.id]?.length" @change="chooseFiles(f,$event.target as HTMLInputElement)">
          </label>
          <small>每个文件最多 {{ f.file?.maxSizeKB }} KB，选择新文件将替换原附件。</small>
          <div v-if="editing?.files[f.id]?.length && !uploads[f.id]">
            {{ display(f, editing) }}
            <label class="check" v-if="!f.required"><input type="checkbox" :checked="values[f.id]===''"
              @change="($event.target as HTMLInputElement).checked ? values[f.id]='' : delete values[f.id]">清空附件</label>
          </div>
        </section>
        <section class="full" v-for="f in lines" :key="f.id">
          <h3>{{ f.label }}{{ f.required ? ' *' : '' }}</h3>
          <div v-if="details[f.id]?.length" class="table-wrap">
            <table class="line-table">
              <thead><tr><th>#</th><th v-for="c in f.columns" :key="c.id">{{ c.label }}{{ c.required ? ' *' : '' }}</th><th></th></tr></thead>
              <tbody><tr v-for="(line,n) in details[f.id]" :key="n">
                <td>{{ n+1 }}</td>
                <td v-for="c in f.columns" :key="c.id">
                  <select v-if="c.type==='REFERENCE' && c.target" v-model="line[c.id]" :required="c.required"
                    :aria-label="`第 ${n+1} 行${c.label}`" @change="pickReference(f,line,c)">
                    <option :value="undefined">请选择</option>
                    <option v-for="r in options(f,c,line)" :key="r.id" :value="r.id">{{ caption(c.target,r) }} · {{ r.id.slice(0,6) }}</option>
                  </select>
                  <output v-else-if="c.type==='FORMULA'" :aria-label="`第 ${n+1} 行${c.label}`">{{ lineValues(f,line)[c.id] ?? '—' }}</output>
                  <input v-else-if="c.lookup && !c.lookup.editable" :value="line[c.id] ?? ''" readonly :aria-label="`第 ${n+1} 行${c.label}`" title="随关联记录带出">
                  <input v-else v-model="line[c.id]" :required="c.required && !c.lookup" :type="c.type==='DATE' ? 'date' : 'text'"
                    :inputmode="c.type==='NUMBER'?'decimal':'text'" :aria-label="`第 ${n+1} 行${c.label}`">
                </td>
                <td><button type="button" class="link" @click="details[f.id].splice(n,1)">移除</button></td>
              </tr></tbody>
            </table>
          </div>
          <div class="row-line">
            <button class="link" type="button" :disabled="details[f.id]?.length>=100" @click="(details[f.id] ??= []).push({})"><Plus />添加一行</button>
            <b v-if="f.total">合计：{{ lineTotal(f) }}</b>
          </div>
        </section>
      </fieldset>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <div class="actions"><button type="button" :disabled="busy" @click="form?.close()">取消</button><button :disabled="busy" class="primary">保存记录</button></div>
    </form>
  </dialog>
  <dialog ref="transfer" @cancel="busy && $event.preventDefault()" @close="error=''; partial=undefined">
    <form v-if="partial" @submit.prevent="execute(partial.row,partial.action,partial.counting ? 'POST_COUNT' : partial.action ? undefined : 'APPROVE',partial.amount)">
      <template v-if="partial.counting && partial.row.stock">
        <h2>登记截止时的实盘量</h2>
        <p>截止 {{ partial.row.stock.cutoff }} · 账面 {{ partial.row.stock.book }} {{ partial.row.stock.unit }}。仅将实盘与截止账面的差额计入当前余额。</p>
      </template>
      <template v-else>
        <h2>{{ partial.action || '终审核准' }}</h2>
        <p>{{ partial.source }}余额：{{ partial.row.position?.balances[partial.source] }} {{ mod.ledger?.unit }}</p>
        <p v-if="mod.ledger?.refund">满 {{ mod.ledger.refund.threshold }} 减 {{ mod.ledger.refund.discount }} 元，{{ mod.ledger.refund.method==='PRORATE' ? '按原实付分摊' : '按剩余商品重算' }}。退至待检，仅登记应退金额，不操作资金。</p>
        <p v-if="!partial.action">{{ partial.row.pending?.agreed != null ? '请确认会签核准量，有异议请取消并退回。' : '核准量可为 0，不能超过申请量。审批完成后释放未核准部分。' }}</p>
      </template>
      <label>{{ partial.counting ? '实盘量' : partial.action ? '办理数量' : '核准量' }}<input v-model="partial.amount" :readonly="partial.row.pending?.agreed != null" required inputmode="decimal" maxlength="25"></label>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <div class="actions"><button type="button" :disabled="busy" @click="transfer?.close()">取消</button><button :disabled="busy" class="primary">确认办理</button></div>
    </form>
  </dialog>
  <dialog ref="handoffDialog" @cancel="busy && $event.preventDefault()" @close="error=''; handoff=undefined">
    <form v-if="handoff" @submit.prevent="execute(handoff.row,undefined,'HANDOFF')">
      <h2>转交审批 · 第 {{ handoff.row.pending?.step }} 步</h2>
      <p>只替换一个未处理的「{{ handoff.row.pending?.role }}」席位，不改变已签意见、审批路线或冻结量。</p>
      <label>原审批人<select v-model="handoff.input.from" required>
        <option value="" disabled>请选择未处理的审批人</option>
        <option v-for="name in handoff.assignees" :key="name">{{ name }}</option>
      </select></label>
      <template v-if="handoff.replacements.length">
        <label>接收人<select v-model="handoff.input.to" required>
          <option value="" disabled>请选择接收人</option>
          <option v-for="name in handoff.replacements" :key="name">{{ name }}</option>
        </select></label>
        <label>转交原因<input v-model.trim="handoff.input.reason" maxlength="300" required></label>
      </template>
      <p v-else class="notice">暂无符合条件的其他成员。请先在成员管理中核对部门和岗位。发起人、本节点已有成员不能接手。</p>
      <p v-if="error" role="alert" class="error">{{ error }}</p>
      <div class="actions">
        <button type="button" :disabled="busy" @click="handoffDialog?.close()">取消</button>
        <button class="primary" :disabled="busy || !handoff.input.from || !handoff.input.to || !handoff.input.reason">确认转交</button>
      </div>
    </form>
  </dialog>
  <dialog ref="timeline"><h2>操作历史</h2>
    <p v-for="(event,i) in historyView" :key="i"><b>{{ event.login }} · {{ event.operation }}</b><br>
      <span v-if="event.handoff">{{ event.handoff.from }} → {{ event.handoff.to }} · {{ event.handoff.reason }}<br></span>
      <span v-if="event.due">当时的截止日：{{ event.due }}<br></span>
      <span v-if="event.entry?.refundDue!=null">本次应退：{{ event.entry.refundDue }} 元（未执行退款）<br></span>
      <span v-if="event.entry">{{ event.entry.source }} → {{ event.entry.destination }} · {{ event.entry.amount }} {{ mod.ledger?.unit ?? mod.allocation?.unit }}{{ event.entry.reverses ? ` · 冲销修订 ${event.entry.reverses}` : '' }}<br></span>
      {{ event.time.slice(0,19) }} · 应用 v{{ event.release }} · 记录修订 {{ event.revision }}{{ event.channel ? ` · ${channels[event.channel]}` : '' }}</p>
    <button @click="timeline?.close()">关闭</button>
  </dialog>
</template>
