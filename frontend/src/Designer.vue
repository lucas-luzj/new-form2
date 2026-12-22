<script setup lang="ts">
import { computed, ref } from 'vue'
import { Back, Plus, Delete, Download, VideoPlay, Check, View, MagicStick } from '@element-plus/icons-vue'
import AiStudio from './AiStudio.vue'
import { api, arithmetic, creditAccount, defaultColumns, directions, downloadDefinition, downloadJson, explain, field, formats, kinds, moduleOf, orderedFields, patterns, type Action, type Application, type Decision, type Definition,  type Field, type Layout, type Module, type PatternSuggestion, type Post, type ReleaseReview, type Sandbox, type Signoff, type StockEffect, type Version } from './platform'
import RuleEditor from './RuleEditor.vue'
import DecisionEditor from './DecisionEditor.vue'
import CalendarEditor from './CalendarEditor.vue'
import ReportEditor from './ReportEditor.vue'
import Rehearsal from './Rehearsal.vue'
import Scenarios from './Scenarios.vue'
import Trial from './Trial.vue'
import ReleaseReport from './ReleaseReport.vue'
import ColumnPicker from './ColumnPicker.vue'
import PatternLibrary from './PatternLibrary.vue'
import { pruneColumn, pruneField, pruneModule } from './prune'

const props = defineProps<{ initial: Application; signedIn: boolean; assistant?: boolean }>()
const studio = ref(!!props.assistant)
const emit = defineEmits<{ close: []; saved: [app: Application, publish: boolean]; login: [] }>()
const app = ref<Application>(JSON.parse(JSON.stringify(props.initial)))
const index = ref(0)
const mod = computed(() => app.value.definition.modules[index.value])
const dimensions = computed(() => mod.value.fields.filter(f => f.type === 'STATE'))
const optionsOf = (id: string) => dimensions.value.find(f => f.id===id)?.options ?? []
const tab = ref('字段')
const message = ref('')
const busy = ref(false)
const sandbox = ref<Sandbox>()
const saved = ref(JSON.stringify(app.value))
const dirty = computed(() => JSON.stringify(app.value) !== saved.value)
const preview = ref<HTMLDialogElement>()
const role = ref('')
const projection = ref<Definition>()
const previewError = ref('')
const previewModule = computed(() => projection.value ? projection.value.modules.find(m=>m.id===mod.value.id) : mod.value)
function previewColumns(view: Layout['view']) {
  const m = previewModule.value
  if (!m) return ''
  const layout = defaultColumns(m, view, projection.value ? m.layouts?.find(l => l.view===view)?.role ?? '*' : '*')
  return orderedFields(m.fields, layout.order).filter(f => !layout.hidden.includes(f.id)).map(f => f.label).join('、')
}
const openQuestions = computed(() => app.value.definition.decisions?.filter(d=>!d.answer.trim()).length ?? 0)
const library = ref<InstanceType<typeof PatternLibrary>>()
async function suggestPattern() {
  const text = app.value.definition.source
  if (busy.value || !text?.trim()) return
  busy.value = true
  message.value = '正在根据原始需求推荐模式…'
  try {
    const suggestion = await api<PatternSuggestion>('pattern-suggestions', { text })
    if (text !== app.value.definition.source) throw new Error('原始需求已变化，请重新推荐。')
    if ((app.value.definition.decisions?.length ?? 0) + suggestion.questions.length + 1 > 40) {
      throw new Error('加入建议后将超过 40 项待确认问题，请先整理已有问题。')
    }
    message.value = ''
    await library.value?.show(suggestion)
  } catch (e) { message.value = (e as Error).message }
  finally { busy.value = false }
}
async function previewRole() {
  busy.value = true
  previewError.value = ''
  try {
    projection.value = role.value ? await api<Definition>('preview', { definition: app.value.definition, role: role.value }) : undefined
  } catch (e) {
    previewError.value = (e as Error).message
  } finally { busy.value = false }
}
const versions = ref<Version[]>([])
const snapshots = ref<HTMLDialogElement>()
const releaseDialog = ref<HTMLDialogElement>()
const candidate = ref<ReleaseReview>()
const signoff = ref<Signoff>()
const reason = ref('')
const acceptDifferences = ref(false)
const acceptImpact = ref(false)
const hasDifferences = computed(() => candidate.value?.cases.some(item => item.differences.length))
const releaseError = ref('')
const migration = ref<HTMLDialogElement>()
const review = ref<{ id: string; label: string; type: 'NUMBER'|'DATE'|'DATETIME'; required: boolean; converted: number; empty: number; issues: {record:string; original:string}[] }>()
const replacements = ref<Record<string,string>>({})
const migrationError = ref('')
const resources = computed(() => mod.value.fields.filter(f => f.type === 'REFERENCE' && f.required && f.target && f.target !== mod.value.id && !f.visibleRole))
const resource = computed(() => app.value.definition.modules.find(m => m.id === resources.value.find(f => f.id === mod.value.ledger?.resource)?.target))
const quantities = computed(() => mod.value.fields.filter(f => f.required && !f.visibleRole && (f.type === 'NUMBER' || f.total)))
const dates = computed(() => mod.value.fields.filter(f => f.type === 'DATE' && !f.snapshot))
const snapshotActions = computed(() => mod.value.actions.filter(a => a.name && !a.approval && !a.move && !mod.value.allocation))
function snapshotInputs(output: Field) {
  return mod.value.fields.filter(f => f!==output && !f.snapshot && (f.type===output.type
    || (output.type==='TEXT' && ['CHOICE','DECISION'].includes(f.type))
    || (output.type==='NUMBER' && (f.type==='FORMULA' || f.type==='DURATION' || f.total))))
}
const origins = computed(() => mod.value.fields.filter(f=>f.type==='REFERENCE' && f.required && f.target && f.target!==mod.value.id))
const originStates = computed(() => app.value.definition.modules.find(m=>m.id===origins.value.find(f=>
  f.id===mod.value.reminder?.origin?.reference)?.target)?.states ?? [])
const operands = computed(() => mod.value.fields.filter(f => !f.snapshot && (f.type === 'NUMBER' || f.type === 'DURATION' || f.total)))
const activitySources = computed(() => app.value.definition.modules.filter(m => m.id!==mod.value.id
  && m.actions.length && m.fields.some(f=>f.target===mod.value.id)))
const activity = computed(() => activitySources.value.find(m=>m.id===mod.value.claim?.recycle?.source))
const visit = computed(() => app.value.definition.visitBinding)
const customerModule = computed(() => app.value.definition.modules.find(m=>m.id===origins.value.find(f=>f.id===visit.value?.customer)?.target))
const promiseModules = computed(() => app.value.definition.modules.filter(m=>m.reminder?.origin
  && m.fields.some(f=>f.id===m.reminder?.origin?.reference && f.target===mod.value.id)))
const visitFields = [
  { key:'contact', type:'TEXT', label:'联系人' }, { key:'date', type:'DATE', label:'拜访日期' },
  { key:'estimate', type:'NUMBER', label:'估计数量' }, { key:'unit', type:'TEXT', label:'数量单位' },
] as const
function bindingFields(m: Module | undefined, type: string) {
  return m?.fields.filter(f=>f.type===type && f.required && !f.visibleRole) ?? []
}
const sides = [{ key: 'demand', label: '需求方' }, { key: 'supply', label: '供给方' }] as const
const limits = computed(() => bindingFields(creditAccount(app.value.definition.modules, mod.value), 'NUMBER'))
const numeric = computed(() => quantities.value.filter(f => f.type === 'NUMBER'))
function endpointFields(reference: string, allowSnapshot = false) {
  const target = resources.value.find(f => f.id === reference)?.target
  return app.value.definition.modules.find(m => m.id === target)?.fields.filter(f =>
    (f.required || allowSnapshot && f.snapshot && f.type==='NUMBER') && !f.visibleRole) ?? []
}
function toggleAllocation() {
  if (mod.value.allocation) {
    mod.value.allocation = null
    return
  }
  const refs = resources.value
  const side = (f?: Field) => ({ reference: f?.id ?? '', total: '', match: null })
  mod.value.allocation = {
    demand: side(refs[0]), supply: side(refs.find(f => f.target !== refs[0].target)),
    quantity: numeric.value[0].id, unit: '', creditLimit: null,
  }
  if (!mod.value.actions.length) {
    addAction()
    mod.value.actions[0].name = '确认分配'
  }
}

async function rehearse() {
  busy.value = true
  message.value = ''
  try {
    sandbox.value = await api<Sandbox>('rehearsals', app.value.definition)
  } catch (e) {
    message.value = (e as Error).message
  } finally { busy.value = false }
}
async function showVersions() {
  busy.value = true
  message.value = ''
  try {
    versions.value = await api<Version[]>(`versions/${app.value.id}`)
    snapshots.value?.showModal()
  } catch (e) {
    message.value = (e as Error).message
  } finally { busy.value = false }
}
function restore(version: Version) {
  if (!confirm('用此快照替换当前编辑内容？只影响未保存的草稿，不会回退数据或在途审批。')) return
  app.value.definition = JSON.parse(JSON.stringify(version.definition))
  index.value = 0
  tab.value = '字段'
  snapshots.value?.close()
}
function toggleLedger(reserve = false) {
  if (mod.value.ledger) {
    if (!confirm('移除当前分账设置和动作的账户绑定？')) return
    mod.value.ledger = null
    mod.value.actions.forEach(a => {
      a.move = null
      if (a.approval) a.approval.partial = false
    })
  } else {
    mod.value.ledger = { resource: resources.value[0]?.id || '', opening: '', quantity: quantities.value[0]?.id || '', unit: '',
      accounts: reserve ? ['可用', '冻结', '已用'] : ['可用', '占用'], reservation: reserve ? { date: null, year: null } : null }
    if (!reserve) mod.value.actions.forEach(a => a.move = { from: '', to: '', partial: false })
  }
}

function close() {
  if (!dirty.value || confirm('尚有修改未保存，确定离开？')) emit('close')
}
function addModule() {
  index.value = app.value.definition.modules.push(moduleOf()) - 1
  tab.value = '字段'
}
const emptyStart = computed(() => {
  const first = props.initial.definition.modules[0]
  return !app.value.id && app.value.definition.modules.length === 1 && !first.name
    && JSON.stringify(mod.value) === JSON.stringify(first) && !app.value.definition.reports?.length
    && !app.value.definition.decisions?.some(d => d.module === first.id)
})
function applyDesign(definition: Definition) {
  const previous = app.value.definition.modules
  const selected = mod.value.id
  app.value.definition = JSON.parse(JSON.stringify(definition))
  const modules = app.value.definition.modules
  const added = modules.findIndex(m => !previous.some(p => p.id === m.id))
  index.value = added >= 0 ? added : Math.max(modules.findIndex(m => m.id === selected), 0)
}
function answerQuestions(answers: Decision[]) {
  for (const { question, answer } of answers) {
    const decision = app.value.definition.decisions?.find(d => d.question === question)
    if (decision) decision.answer = answer
  }
}
function insertPattern(modules: Module[], proposal?: PatternSuggestion) {
  const existing = emptyStart.value ? [] : app.value.definition.modules
  app.value.definition.modules = [...existing, ...modules]
  index.value = existing.length
  if (proposal) {
    const decisions = app.value.definition.decisions ??= []
    for (const question of ['所选模式及参数是否符合原始需求？', ...proposal.questions]) {
      decisions.push({ question, answer: '', module: modules[0].id, evidence: proposal.evidence })
    }
  }
  tab.value = proposal ? '需求与确认' : '字段'
  message.value = `已添加${modules.map(m => `「${m.name}」`).join('、')}。请核对字段、办理规则和岗位后再发布。`
}
function removeModule() {
  const next: Definition = JSON.parse(JSON.stringify(app.value.definition))
  const notes = pruneModule(next, mod.value.id)
  const impact = app.value.active ? '发布后，该模块的全部记录、附件和流水会被永久删除，发布时会列出影响范围供确认。' : ''
  if (!confirm([`删除模块「${mod.value.name || '未命名模块'}」？${impact}`, ...notes].join('\n'))) return
  app.value.definition = next
  index.value = 0
  message.value = '模块已从草稿删除，保存或发布后生效。'
}
function addLayout() {
  const layouts = mod.value.layouts ??= []
  const view = layouts.some(l => l.view==='DESKTOP' && l.role==='*') ? 'CARD' : 'DESKTOP'
  const role = layouts.some(l => l.view===view && l.role==='*') ? '' : '*'
  layouts.push({ view, role, order: mod.value.fields.map(f => f.id), hidden: [] })
}
function applyRemoval(prune: (definition: Definition) => string[]) {
  const next: Definition = JSON.parse(JSON.stringify(app.value.definition))
  const notes = prune(next)
  if (notes.length && !confirm(['删除后将同时调整：', ...notes].join('\n'))) return
  app.value.definition = next
}
function removeField(field: Field) {
  const module = mod.value.id
  applyRemoval(definition => pruneField(definition, module, field.id))
}
function setRequired(f: Field, required: boolean) {
  f.required = required
  if (required) {
    for (const layout of mod.value.layouts ?? []) layout.hidden = layout.hidden.filter(id => id !== f.id)
  }
}
function changeType(f: Field) {
  f.snapshot = null
  f.options = []
  f.target = null
  f.columns = f.type === 'DETAIL' ? [field('项目', 'TEXT', true), field('金额', 'NUMBER', true)] : []
  f.total = f.columns[1]?.id ?? null
  f.formula = f.type === 'FORMULA' ? { left: '', op: 'MULTIPLY', right: '' } : null
  f.numbering = null
  f.lookup = null
  f.dateSpan = f.type === 'DURATION'
    ? { from: '', to: '', unit: 'CALENDAR', includeStart: false, calendar: null } : null
  f.file = f.type === 'FILE' ? { accept: ['PDF', 'PNG', 'JPEG', 'TXT'], maxSizeKB: 2048, multiple: false } : null
  f.decision = f.type === 'DECISION'
    ? { hit: 'FIRST', fallback: '', rows: [{ conditions: [{field:'',op:'EQ',value:''}], result:'' }] } : null
  if (f.formula || f.dateSpan || f.decision || f.type==='STATE') f.required = false
}
const columnKinds = { TEXT: '文本', NUMBER: '数字', DATE: '日期', REFERENCE: '关联记录', FORMULA: '计算结果' }
const moduleById = (id: string | null | undefined) => app.value.definition.modules.find(m => m.id === id)
const numericColumn = (c: Field) => c.type === 'NUMBER' || c.type === 'FORMULA'
function columnType(detail: Field, column: Field) {
  column.target = null
  column.lookup = null
  column.formula = column.type === 'FORMULA' ? { left: '', op: 'MULTIPLY', right: '' } : null
  if (column.type === 'FORMULA') column.required = false
  clearLookups(detail, column.id)
  if (detail.total === column.id && !numericColumn(column)) detail.total = null
}
function clearLookups(detail: Field, reference: string) {
  for (const c of detail.columns) if (c.lookup?.column === reference) c.lookup = null
}
function removeColumn(detail: Field, column: Field) {
  const module = mod.value.id
  applyRemoval(definition => pruneColumn(definition, module, detail.id, column.id))
}
function columnOperands(detail: Field, column: Field) {
  const position = detail.columns.indexOf(column)
  return detail.columns.filter((c, n) => c.type === 'NUMBER' || c.type === 'FORMULA' && n < position)
}
function lookupSources(detail: Field, column: Field) {
  const target = detail.columns.find(c => c.id === column.lookup?.column)?.target
  return moduleById(target)?.fields.filter(f => !f.snapshot && (!f.visibleRole || f.visibleRole === '*')
    && (column.type === 'TEXT' ? f.type === 'TEXT' || f.type === 'CHOICE'
      : column.type === 'NUMBER' ? ['NUMBER', 'FORMULA', 'DURATION'].includes(f.type) : f.type === column.type)) ?? []
}
function setLookup(column: Field, reference: string) {
  column.lookup = reference ? { column: reference, field: '', editable: column.type === 'NUMBER' } : null
}
function stockDetails() {
  return mod.value.fields.filter(f => f.type === 'DETAIL' && f.columns.some(c => c.type === 'REFERENCE'))
}
function stockColumns(detail: string | null) {
  return mod.value.fields.find(f => f.id === detail)?.columns ?? []
}
function stockTargets(detail: string | null, item: string | null) {
  const target = stockColumns(detail).find(c => c.id === item)?.target
  return moduleById(target)?.fields.filter(f => f.type === 'NUMBER' && !f.snapshot && !f.visibleRole) ?? []
}
function stockDefaults(direction: StockEffect['direction']): StockEffect {
  const detail = stockDetails()[0]
  const item = detail?.columns.find(c => c.type === 'REFERENCE')?.id ?? null
  const quantity = detail?.columns.find(c => c.type === 'NUMBER' && !c.lookup)?.id ?? null
  return { detail: detail?.id ?? null, item, quantity, target: stockTargets(detail?.id ?? null, item).find(f => /库存|结存/.test(f.label))?.id ?? null, direction }
}
function toggleStock(action: Action) {
  action.stock = action.stock ? null : stockDefaults(stockDetails().length ? 'IN' : 'REVERSE')
}
function setDirection(action: Action, direction: StockEffect['direction']) {
  action.stock = direction !== 'REVERSE' && !action.stock?.detail ? stockDefaults(direction) : { ...action.stock!, direction }
}
const balanceFields = computed(() => mod.value.fields.filter(f => f.type === 'REFERENCE' && f.required && f.target && !f.snapshot && !f.visibleRole))
function toggleBalance() {
  mod.value.balance = mod.value.balance ? null : { keys: [] }
  if (mod.value.balance) mod.value.scope = 'ALL'
}
function toggleBalanceKey(id: string) {
  if (!mod.value.balance) return
  const keys = mod.value.balance.keys
  const at = keys.indexOf(id)
  if (at >= 0) keys.splice(at, 1)
  else if (keys.length < 3) keys.push(id)
}
const ledgers = computed(() => app.value.definition.modules.filter(m => m.id !== mod.value.id && (m.balance?.keys?.length ?? 0) > 0))
function ledgerOf(id: string | null | undefined) {
  return app.value.definition.modules.find(m => m.id === id)
}
function postTargets(ledger: string | null | undefined) {
  return ledgerOf(ledger)?.fields.filter(f => f.type === 'NUMBER' && !f.snapshot && !f.visibleRole) ?? []
}
function postBindings(ledger: string | null | undefined, detail: string | null | undefined, key: string) {
  const keyField = ledgerOf(ledger)?.fields.find(f => f.id === key)
  const target = keyField?.target
  const options: { value: string; label: string }[] = []
  if (!target) return options
  for (const f of mod.value.fields) {
    if (f.type === 'REFERENCE' && f.target === target && !f.snapshot && !f.visibleRole) options.push({ value: f.id, label: '表头·' + f.label })
  }
  const d = mod.value.fields.find(f => f.id === detail)
  for (const c of d?.columns ?? []) {
    if (c.type === 'REFERENCE' && c.target === target) options.push({ value: `${detail}.${c.id}`, label: '明细·' + c.label })
  }
  return options
}
function addPost(a: Action) {
  const ledger = ledgers.value[0]
  const detail = stockDetails()[0]
  a.post = [...(a.post ?? []), {
    ledger: ledger?.id ?? '', field: postTargets(ledger?.id)[0]?.id ?? '', lines: detail?.id ?? '',
    quantity: stockColumns(detail?.id ?? null).find(c => numericColumn(c))?.id ?? '', from: {}, to: {},
  }]
}
function dropPost(a: Action, i: number) {
  a.post?.splice(i, 1)
  if (!a.post?.length) a.post = null
}
function setPostLedger(p: Post, ledger: string) {
  p.ledger = ledger
  p.field = postTargets(ledger)[0]?.id ?? ''
  p.from = {}
  p.to = {}
}
function setPostBinding(p: Post, side: 'from' | 'to', key: string, value: string) {
  const map = { ...(p[side] ?? {}) }
  if (value) map[key] = value
  else delete map[key]
  p[side] = map
}
const postReverse = (a: Action) => !!a.post?.length && !!a.post[0].reverse
function togglePostReverse(a: Action) {
  a.post = postReverse(a) ? null : [{ ledger: '', field: '', lines: '', quantity: '', from: {}, to: {}, reverse: true }]
}
const postAllowed = (a: Action) => !mod.value.ledger && !mod.value.allocation && !a.stock && !a.approval && !a.move && !a.transitions?.length && !a.aiExposed
function renameState(i: number, value: string) {
  const old = mod.value.states[i]
  if (mod.value.reminder?.state === old) mod.value.reminder.state = value
  for (const m of app.value.definition.modules) {
    const origin = m.reminder?.origin
    if (origin?.state===old && m.fields.find(f=>f.id===origin.reference)?.target===mod.value.id) origin.state=value
  }
  for (const report of app.value.definition.reports ?? []) {
    for (const metric of report.metrics) if (metric.module===mod.value.id && metric.state===old) metric.state = value
  }
  for (const action of mod.value.actions) {
    if (action.from === old) action.from = value
    if (action.to === old) action.to = value
    if (action.approval?.approved === old) action.approval.approved = value
  }
  mod.value.states[i] = value
}
function addAction() {
  const states = mod.value.states
  if (states.length === 1 && (!dimensions.value.length || mod.value.ledger || mod.value.allocation)) states.push('已完成')
  const accounts = mod.value.ledger?.reservation ? null : mod.value.ledger?.accounts
  mod.value.actions.push({ name: '', from: states[0], to: states[1] ?? states[0], role: '', when: null,
    move: accounts ? { from: accounts[0], to: accounts[1], partial: false } : null })
}
async function reviewConversion() {
  busy.value = true
  message.value = migrationError.value = ''
  try {
    const { id, revision, definition } = app.value
    review.value = await api('conversion', { id, revision, definition })
    replacements.value = {}
    migration.value?.showModal()
  } catch (e) { message.value = (e as Error).message }
  finally { busy.value = false }
}
async function exportPackage() {
  if (!app.value.id || dirty.value || busy.value || !confirm('应用包包含已保存的需求原文、岗位、复核人和全部彩排案例。请确认仅含可分享的虚构材料。')) return
  busy.value = true
  message.value = ''
  try {
    const bundle = await api(`packages/${app.value.id}?revision=${app.value.revision}`)
    downloadJson(`${app.value.definition.name}.newform.json`, JSON.stringify(bundle))
  } catch (e) { message.value = (e as Error).message }
  finally { busy.value = false }
}
async function save(publish: boolean, migrate = false) {
  if (!props.signedIn) { emit('login'); return }
  busy.value = true
  message.value = publish ? '正在校验定义并回放已保存的案例…' : ''
  migrationError.value = ''
  try {
    const { id, revision, definition } = app.value
    const conversion = migrate ? { review: review.value?.id, replacements: replacements.value } : undefined
    if (publish) {
      candidate.value = await api<ReleaseReview>('release-reviews', { id, revision, definition, conversion })
      signoff.value = undefined
      reason.value = releaseError.value = message.value = ''
      acceptDifferences.value = acceptImpact.value = false
      releaseDialog.value?.showModal()
      return
    }
    app.value = await api<Application>('apps', { id, revision, definition })
    saved.value = JSON.stringify(app.value)
    message.value = '草稿已保存'
    emit('saved', app.value, false)
  } catch (e) {
    if (migrate) {
      message.value = ''
      migrationError.value = (e as Error).message
    } else message.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
async function updateSignoff() {
  if (!candidate.value?.signer || busy.value) return
  busy.value = true
  releaseError.value = ''
  try {
    const result = await api<Signoff>(`release-reviews/${candidate.value.id}/signoff`,
      signoff.value ? undefined : { reason: reason.value })
    signoff.value = result
    reason.value = result.reason
  } catch (e) { releaseError.value = (e as Error).message }
  finally { busy.value = false }
}
async function cancelReview() {
  if (!candidate.value || busy.value) return
  busy.value = true
  try {
    await api(`release-reviews/${candidate.value.id}/cancel`, {})
    releaseDialog.value?.close()
  } catch (e) { releaseError.value = (e as Error).message }
  finally { busy.value = false }
}
async function publishCandidate() {
  if (!candidate.value || busy.value) return
  busy.value = true
  releaseError.value = ''
  try {
    const published = await api<Application>('releases', {
      id: candidate.value.id, reason: reason.value, acceptDifferences: acceptDifferences.value,
      acceptImpact: acceptImpact.value,
    })
    emit('saved', published, true)
  } catch (e) {
    releaseError.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <AiStudio :open="studio && !sandbox" :definition="app.definition" :app-id="app.id" :blank="emptyStart"
    :locked="busy" :signed-in="signedIn" @close="studio=false" @login="emit('login')" @apply="applyDesign" @answer="answerQuestions" />
  <Rehearsal v-if="sandbox" :initial="sandbox" :app-id="app.id" @close="sandbox=undefined" />
  <template v-else>
  <div class="heading">
    <div><button class="link" @click="close"><Back />应用中心</button><h1>设计应用 <span class="badge">{{ dirty ? '未保存' : app.revision ? `修订 ${app.revision}` : '新建' }}</span></h1></div>
    <div class="actions">
      <button class="ai" :aria-pressed="studio" @click="studio=!studio"><MagicStick />AI 助手</button>
      <button v-if="app.active" :disabled="busy" @click="showVersions">发布历史</button>
      <Trial v-if="signedIn && !busy" :key="mod.id" :app="app" :module="mod" />
      <Scenarios v-if="signedIn && !busy && app.id" :app="app" />
      <button v-if="signedIn" :disabled="busy" @click="rehearse">发布前彩排</button>
      <button :disabled="busy" @click="role=''; projection=undefined; previewError=''; preview?.showModal()"><View />预览</button>
      <button @click="downloadDefinition(app.definition)"><Download />导出</button>
      <button v-if="signedIn && app.id" :disabled="busy || dirty" @click="exportPackage">导出应用包</button>
      <button :disabled="busy" @click="save(false)"><Check />保存草稿</button>
      <button class="primary" :disabled="busy" @click="save(true)"><VideoPlay />审阅发布</button>
    </div>
  </div>
  <p v-if="message" class="notice" role="alert">{{ message }}</p>
  <p v-if="openQuestions" class="notice">还有 {{ openQuestions }} 项业务口径需要确认，暂不能发布。<button class="link" @click="tab='需求与确认'">查看问题</button></p>
  <fieldset class="builder" :disabled="busy">
    <section class="card side">
      <label>应用名称<input v-model="app.definition.name" placeholder="例如：设备维修" maxlength="40"></label>
      <h3>业务模块</h3>
      <button v-for="(m,i) in app.definition.modules" :key="m.id" :aria-pressed="index === i" @click="index=i">
        {{ m.name || '未命名模块' }} <small>{{ m.fields.length }} 字段</small>
      </button>
      <button class="link" @click="addModule"><Plus />添加模块</button>
      <PatternLibrary ref="library" :existing="emptyStart ? [] : app.definition.modules" @insert="insertPattern" />
    </section>
    <section class="card design-panel">
      <div class="row-line">
        <label>模块名称<input v-model="mod.name" maxlength="40" placeholder="例如：维修工单"></label>
        <span v-if="mod.pattern" class="badge">{{ patterns[mod.pattern.kind] }} · v{{ mod.pattern.version }}</span>
        <button v-if="app.definition.modules.length > 1" @click="removeModule"><Delete />删除模块</button>
      </div>
      <div class="examples">
        <button v-for="v in ['字段','状态与动作','岗位权限','列表布局','待办与领取','分账','跨单分配','报表','需求与确认']" :key="v" :aria-pressed="tab === v" @click="tab=v">{{ v }}</button>
      </div>
      <template v-if="tab === '字段'">
        <p>每个字段都是表单中的一项，也会显示为列表的一列。</p>
        <div v-for="(f,i) in mod.fields" :key="f.id" class="field-row">
          <label>字段名称<input v-model="f.label" maxlength="40" placeholder="请输入名称"></label>
          <label>类型<select v-model="f.type" @change="changeType(f)">
            <option v-for="(label,type) in kinds" :key="type" :value="type">{{ label }}</option>
          </select></label>
          <label class="check"><input type="checkbox" :disabled="!!(f.formula || f.dateSpan || f.decision || f.snapshot || f.type==='STATE')"
            :checked="f.required" @change="setRequired(f,($event.target as HTMLInputElement).checked)">必填</label>
          <button :disabled="mod.fields.length === 1" :aria-label="'删除字段 '+f.label" @click="removeField(f)"><Delete /></button>
          <label v-if="f.type === 'CHOICE' || f.type === 'STATE'" class="full">{{ f.type==='STATE' ? '维度状态，用逗号隔开，首项为初始值。请在「状态与动作」中配置流转。' : '选项，用逗号隔开' }}
            <input :value="f.options.join('，')" @change="f.options=($event.target as HTMLInputElement).value.split(/[,，]/).map(s=>s.trim())">
          </label>
          <label v-if="f.type === 'REFERENCE'" class="full">关联到
            <select v-model="f.target"><option :value="null">请选择模块</option>
              <option v-for="m in app.definition.modules" :key="m.id" :value="m.id">{{ m.name }}</option>
            </select>
          </label>
          <DecisionEditor v-if="f.decision" v-model="f.decision" :fields="mod.fields" />
          <div v-if="f.snapshot || (snapshotActions.length && ['TEXT','NUMBER','DATE'].includes(f.type))" class="full">
            <button class="link" @click="f.snapshot=f.snapshot?null:{action:snapshotActions[0].name,source:''}; f.required=false">
              {{ f.snapshot ? '取消动作快照' : '设为动作快照' }}
            </button>
            <div v-if="f.snapshot" class="row-line">
              <label>快照动作<select v-model="f.snapshot.action">
                <option v-for="a in snapshotActions" :key="a.name">{{ a.name }}</option>
              </select></label>
              <label>快照来源<select v-model="f.snapshot.source">
                <option value="" disabled>请选择</option>
                <option v-if="f.type==='TEXT'" value="$actor">办理人账号</option>
                <option v-if="f.type==='TEXT'" value="$department">办理时所在部门</option>
                <option v-for="input in snapshotInputs(f)" :key="input.id" :value="input.id">{{ input.label }}</option>
              </select></label>
              <p>首次办理时写入，来源为空则不能办理。此后即使重新办理也不会覆盖。</p>
            </div>
          </div>
          <div v-if="f.file" class="full rule">
            <div class="row-line">
              <label v-for="(extensions,format) in formats" :key="format" class="check">
                <input type="checkbox" v-model="f.file.accept" :value="format">{{ extensions }}
              </label>
            </div>
            <div class="row-line">
              <label>单个附件上限（KB）<input type="number" min="1" max="5120" v-model.number="f.file.maxSizeKB"></label>
              <label class="check"><input type="checkbox" v-model="f.file.multiple">允许多文件（最多 5 个）</label>
            </div>
            <p>一次提交的附件合计不超过 10 MB。下载权限与本字段一致。</p>
          </div>
          <div v-if="f.formula" class="full row-line">
            <label>左侧数值<select v-model="f.formula.left"><option v-for="o in operands" :key="o.id" :value="o.id">{{ o.label }}</option></select></label>
            <label>运算<select v-model="f.formula.op"><option v-for="(label,k) in arithmetic" :key="k" :value="k">{{ label }}</option></select></label>
            <label>右侧数值<select v-model="f.formula.right"><option v-for="o in operands" :key="o.id" :value="o.id">{{ o.label }}</option></select></label>
          </div>
          <div v-if="f.dateSpan" class="full rule">
            <div class="row-line">
              <label>起始日期<select v-model="f.dateSpan.from">
                <option v-for="d in mod.fields.filter(field=>field.type===(f.dateSpan?.unit==='HOUR'?'DATETIME':'DATE'))" :key="d.id" :value="d.id">{{ d.label }}</option>
              </select></label>
              <label>结束日期<select v-model="f.dateSpan.to">
                <option v-for="d in mod.fields.filter(field=>field.type===(f.dateSpan?.unit==='HOUR'?'DATETIME':'DATE'))" :key="d.id" :value="d.id">{{ d.label }}</option>
              </select></label>
              <label>计数口径<select v-model="f.dateSpan.unit"
                @change="f.dateSpan.from=''; f.dateSpan.to=''; f.dateSpan.calendar=null; if(f.dateSpan.unit==='HOUR') f.dateSpan.includeStart=false">
                <option value="CALENDAR">自然日</option><option value="WORKDAY">工作日</option><option value="HOUR">小时</option>
              </select></label>
              <label v-if="f.dateSpan.unit!=='HOUR'" class="check"><input type="checkbox" v-model="f.dateSpan.includeStart">包含起始日</label>
            </div>
            <CalendarEditor v-if="f.dateSpan.unit==='WORKDAY'" v-model="f.dateSpan.calendar" />
            <p>结束日期早于起始日期会阻止保存；计算结果为只读数字，可直接用于判断表和审批条件。</p>
          </div>
          <div v-if="f.type==='DETAIL'" class="full rule">
            <div v-for="col in f.columns" :key="col.id" class="detail-column">
              <div class="row-line">
                <label>明细列名<input v-model="col.label" maxlength="40"></label>
                <label>类型<select v-model="col.type" @change="columnType(f,col)">
                  <option v-for="(label,k) in columnKinds" :key="k" :value="k">{{ label }}</option>
                </select></label>
                <label class="check"><input type="checkbox" v-model="col.required" :disabled="col.type==='FORMULA'">必填</label>
                <button :disabled="f.columns.length===1" @click="removeColumn(f,col)" :aria-label="'删除明细列 '+col.label"><Delete /></button>
              </div>
              <div v-if="col.type==='REFERENCE'" class="row-line">
                <label>{{ col.label }}关联到<select v-model="col.target" @change="clearLookups(f,col.id)"><option :value="null">请选择模块</option>
                  <option v-for="m in app.definition.modules" :key="m.id" :value="m.id">{{ m.name }}</option>
                </select></label>
              </div>
              <div v-else-if="col.type==='FORMULA' && col.formula" class="row-line">
                <label>左侧数值<select v-model="col.formula.left"><option v-for="o in columnOperands(f,col)" :key="o.id" :value="o.id">{{ o.label }}</option></select></label>
                <label>运算<select v-model="col.formula.op"><option v-for="(label,k) in arithmetic" :key="k" :value="k">{{ label }}</option></select></label>
                <label>右侧数值<select v-model="col.formula.right"><option v-for="o in columnOperands(f,col)" :key="o.id" :value="o.id">{{ o.label }}</option></select></label>
              </div>
              <div v-else-if="col.lookup || f.columns.some(c=>c.type==='REFERENCE')" class="row-line">
                <label>{{ col.label }}带出自<select :value="col.lookup?.column ?? ''" @change="setLookup(col,($event.target as HTMLSelectElement).value)">
                  <option value="">手工填写</option>
                  <option v-for="r in f.columns.filter(c=>c.type==='REFERENCE')" :key="r.id" :value="r.id">{{ r.label }}</option>
                </select></label>
                <template v-if="col.lookup">
                  <label>带出字段<select v-model="col.lookup.field"><option v-for="s in lookupSources(f,col)" :key="s.id" :value="s.id">{{ s.label }}</option></select></label>
                  <label class="check"><input type="checkbox" v-model="col.lookup.editable">允许修改</label>
                </template>
              </div>
            </div>
            <div class="row-line">
              <button class="link" @click="f.columns.push(field())"><Plus />添加明细列</button>
              <label>汇总列<select v-model="f.total"><option :value="null">不汇总</option>
                <option v-for="col in f.columns.filter(numericColumn)" :key="col.id" :value="col.id">{{ col.label }}</option>
              </select></label>
            </div>
          </div>
          <div v-if="f.type==='TEXT' && !f.snapshot" class="full row-line">
            <label class="check"><input type="checkbox" :checked="!!f.numbering"
              @change="f.numbering=($event.target as HTMLInputElement).checked ? {prefix:''} : null; if(f.numbering) f.required=false">自动编号</label>
            <label v-if="f.numbering">编号前缀<input v-model.trim="f.numbering.prefix" maxlength="10" placeholder="例如 CG，生成 CG20260101-0001"></label>
          </div>
        </div>
        <button class="link" @click="mod.fields.push(field())"><Plus />添加字段</button>
        <div v-if="!mod.ledger && !mod.allocation && !mod.claim && !mod.pattern && !mod.actions.length" class="full rule">
          <label class="check"><input type="checkbox" :checked="!!mod.balance" @change="toggleBalance">作为余额模块（按唯一键定位记录）</label>
          <template v-if="mod.balance">
            <p>选择 1–3 个必填公开的关联字段作为余额键。除键字段外不能有必填字段或自动编号字段；其他单据的动作可按这组键自动定位或新建本模块的余额记录。</p>
            <label v-for="f in balanceFields" :key="f.id" class="check"><input type="checkbox" :checked="mod.balance.keys.includes(f.id)" @change="toggleBalanceKey(f.id)">{{ f.label }}</label>
          </template>
        </div>
        <button v-if="app.active" class="link" @click="reviewConversion">预览文本类型迁移</button>
      </template>
      <template v-else-if="tab === '状态与动作'">
        <p>新建记录从第一个状态开始。只有初始状态可以修改字段。</p>
        <div class="states">
          <label v-for="(state,i) in mod.states" :key="i">{{ i ? `状态 ${i+1}` : '初始状态' }}
            <input :value="state" maxlength="40" @change="renameState(i,($event.target as HTMLInputElement).value.trim())">
            <button v-if="i" class="link" @click="mod.states.splice(i,1)">移除</button>
          </label>
          <button @click="mod.states.push('状态'+(mod.states.length+1))"><Plus />添加状态</button>
        </div>
        <div v-for="(a,i) in mod.actions" :key="i" class="rule">
          <div class="grid">
            <label>动作名称<input v-model="a.name" placeholder="例如：提交审核" maxlength="40"></label>
            <label>执行岗位<input v-model="a.role" placeholder="留空仅管理员，* 表示全部" maxlength="40"></label>
            <label>从<select v-model="a.from"><option v-for="s in mod.states" :key="s">{{ s }}</option></select></label>
            <label>转为<select v-model="a.to"><option v-for="s in mod.states" :key="s">{{ s }}</option></select></label>
          </div>
          <RuleEditor v-model="a.when" :fields="mod.fields" />
          <label v-if="a.aiExposed || (!mod.ledger && !mod.allocation && !a.stock && !a.post?.length)" class="check">
            <input type="checkbox" v-model="a.aiExposed">向执行岗位开放办理助手（需手动确认）
          </label>
          <div v-for="(t,n) in a.transitions" :key="n" class="row-line">
            <label>状态维度<select v-model="t.field" @change="t.from=optionsOf(t.field)[0]; t.to=optionsOf(t.field)[1]">
              <option v-for="d in dimensions" :key="d.id" :value="d.id">{{ d.label }}</option>
            </select></label>
            <label>维度起点<select v-model="t.from"><option v-for="s in optionsOf(t.field)" :key="s">{{ s }}</option></select></label>
            <label>维度终点<select v-model="t.to"><option v-for="s in optionsOf(t.field)" :key="s">{{ s }}</option></select></label>
            <button class="link" @click="a.transitions?.splice(n,1)">移除维度变更</button>
          </div>
          <button v-if="dimensions.length && !mod.ledger && !mod.allocation && !a.approval" class="link"
            :disabled="a.transitions?.length===dimensions.length"
            @click="(a.transitions ??= []).push({field:dimensions[0].id,from:dimensions[0].options[0],to:dimensions[0].options[1]})">+ 变更受控状态</button>
          <div v-if="a.move && mod.ledger" class="row-line">
            <label>来源账户<select v-model="a.move.from"><option v-for="s in mod.ledger.accounts" :key="s">{{ s }}</option></select></label>
            <label>去向账户<select v-model="a.move.to"><option v-for="s in mod.ledger.accounts" :key="s">{{ s }}</option></select></label>
            <label><input type="checkbox" v-model="a.move.partial">允许分批</label>
          </div>
          <div v-if="a.approval">
            <label>全部通过后转为<select v-model="a.approval.approved"><option v-for="s in mod.states" :key="s">{{ s }}</option></select></label>
            <p>从初始状态发起，退回时恢复初始状态。发起人不能自审；没有合格审批人时无法提交。</p>
            <div v-for="(step,n) in a.approval.steps" :key="n" class="approval-step">
              <div class="row-line">
                <label>第 {{ n+1 }} 步审批岗位<input v-model="step.role" maxlength="40"></label>
                <label>办理方式<select v-model="step.all"><option :value="false">任一人通过</option><option :value="true">全员会签</option></select></label>
                <label>超时挂起（小时）<input v-model.number="step.timeoutHours" type="number" min="1" max="8760" placeholder="不限制"></label>
                <button :disabled="a.approval.steps.length===1" @click="a.approval.steps.splice(n,1)">移除节点</button>
              </div>
              <RuleEditor v-model="step.when" :fields="mod.fields" />
            </div>
            <button class="link" @click="a.approval.steps.push({role:'',all:false,when:null,timeoutHours:null})">+ 添加审批节点</button>
          </div>
          <div v-if="a.stock" class="row-line">
            <label>库存过账<select :value="a.stock.direction" @change="setDirection(a,($event.target as HTMLSelectElement).value as StockEffect['direction'])">
              <option v-for="(label,k) in directions" :key="k" :value="k" :disabled="k!=='REVERSE' && !stockDetails().length">{{ label }}</option>
            </select></label>
            <template v-if="a.stock.direction!=='REVERSE'">
              <label>过账明细<select v-model="a.stock.detail" @change="a.stock.item=a.stock.quantity=a.stock.target=null">
                <option v-for="f in stockDetails()" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select></label>
              <label>物品列<select v-model="a.stock.item" @change="a.stock.target=null">
                <option v-for="c in stockColumns(a.stock.detail).filter(c=>c.type==='REFERENCE')" :key="c.id" :value="c.id">{{ c.label }}</option>
              </select></label>
              <label>数量列<select v-model="a.stock.quantity">
                <option v-for="c in stockColumns(a.stock.detail).filter(numericColumn)" :key="c.id" :value="c.id">{{ c.label }}</option>
              </select></label>
              <label>库存字段<select v-model="a.stock.target">
                <option :value="null" disabled>请选择</option>
                <option v-for="f in stockTargets(a.stock.detail,a.stock.item)" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select></label>
            </template>
          </div>
          <div v-if="a.post?.length" class="full">
            <template v-if="postReverse(a)">
              <p>撤销过账：撤销本单尚未撤销的全部过账流水。</p>
            </template>
            <template v-else>
              <div v-for="(p,pi) in a.post" :key="pi" class="rule">
                <div class="row-line">
                  <label>余额模块<select :value="p.ledger" @change="setPostLedger(p,($event.target as HTMLSelectElement).value)">
                    <option value="">请选择</option>
                    <option v-for="m in ledgers" :key="m.id" :value="m.id">{{ m.name }}</option>
                  </select></label>
                  <label>余额字段<select v-model="p.field"><option value="" disabled>请选择</option>
                    <option v-for="f in postTargets(p.ledger)" :key="f.id" :value="f.id">{{ f.label }}</option>
                  </select></label>
                  <label>过账明细<select v-model="p.lines"><option v-for="f in stockDetails()" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
                  <label>数量列<select v-model="p.quantity"><option v-for="c in stockColumns(p.lines).filter(numericColumn)" :key="c.id" :value="c.id">{{ c.label }}</option></select></label>
                </div>
                <div v-for="key in (ledgerOf(p.ledger)?.balance?.keys ?? [])" :key="key" class="row-line">
                  <label>键「{{ ledgerOf(p.ledger)?.fields.find(f=>f.id===key)?.label }}」来源<select :value="p.from?.[key] ?? ''" @change="setPostBinding(p,'from',key,($event.target as HTMLSelectElement).value)">
                    <option value="">不指定（入库侧）</option>
                    <option v-for="o in postBindings(p.ledger,p.lines,key)" :key="o.value" :value="o.value">{{ o.label }}</option>
                  </select></label>
                  <label>去向<select :value="p.to?.[key] ?? ''" @change="setPostBinding(p,'to',key,($event.target as HTMLSelectElement).value)">
                    <option value="">不指定（出库侧）</option>
                    <option v-for="o in postBindings(p.ledger,p.lines,key)" :key="o.value" :value="o.value">{{ o.label }}</option>
                  </select></label>
                </div>
                <p>只填去向为入库（找不到对应余额记录时自动新建）；只填来源为出库；两者都填为调拨。</p>
                <button class="link" @click="dropPost(a,pi)">移除该过账</button>
              </div>
              <button class="link" @click="addPost(a)">+ 添加过账</button>
            </template>
          </div>
          <div class="row-line">
            <button v-if="(!mod.ledger || mod.ledger.reservation) && !mod.allocation && !a.transitions?.length && !a.stock && !a.post?.length" class="link" @click="a.approval=a.approval?null:{approved:mod.states[2] || '',steps:[{role:'',all:false,when:null,timeoutHours:null}]}">{{ a.approval ? '取消审批' : '+ 发起审批' }}</button>
            <button v-if="a.stock || (!mod.ledger && !mod.allocation && !a.approval && !a.aiExposed && !a.post?.length)" class="link" @click="toggleStock(a)">{{ a.stock ? '取消库存过账' : '+ 库存过账' }}</button>
            <template v-if="a.post?.length">
              <button class="link" @click="a.post=null">取消数量过账</button>
            </template>
            <template v-else>
              <button v-if="postAllowed(a) && ledgers.length" class="link" @click="addPost(a)">+ 数量过账</button>
              <button v-if="postAllowed(a)" class="link" @click="togglePostReverse(a)">+ 撤销过账</button>
            </template>
            <button class="link" @click="mod.actions.splice(i,1)">删除动作</button></div>
          <p>{{ explain(mod,a) }}</p>
        </div>
        <button class="link" :disabled="!!(mod.allocation || mod.ledger?.reservation) && !!mod.actions.length" @click="addAction"><Plus />添加动作</button>
      </template>
      <ReportEditor v-else-if="tab==='报表'" :definition="app.definition" />
      <template v-else-if="tab==='列表布局'">
        <p>同一终端优先使用指定岗位的布局，否则使用全员默认（*）。未配置时按字段顺序显示。个人列设置可以覆盖布局，但不能改变权限。</p>
        <section v-for="(layout,i) in mod.layouts" :key="i" class="rule">
          <div class="row-line">
            <label>布局终端<select v-model="layout.view"><option value="DESKTOP">电脑列表</option><option value="CARD">手机卡片</option></select></label>
            <label>适用岗位<input v-model.trim="layout.role" maxlength="40" placeholder="* 表示全员默认"></label>
            <button @click="mod.layouts?.splice(i,1)">移除布局</button>
          </div>
          <ColumnPicker :fields="mod.fields" :model-value="layout" @update:model-value="Object.assign(layout,$event)" />
        </section>
        <button class="link" :disabled="(mod.layouts?.length ?? 0)>=40" @click="addLayout"><Plus />添加布局</button>
      </template>
      <template v-else-if="tab==='需求与确认'">
        <p>以下内容属于整个应用，保存在草稿和导出定义中。答复不会自动修改业务规则，请同步更新字段与动作。</p>
        <label>发布复核人账号（可选）<input v-model.trim="app.definition.releaseReviewer" maxlength="40" placeholder="留空由管理员自行审阅"></label>
        <p>指定其他成员后，须取得其同意才能发布。改人或取消须由原复核人同意。复核人能看到变更摘要、确认依据和案例差异，不自动获得业务权限。</p>
        <label>原始需求<textarea v-model="app.definition.source" maxlength="4000" rows="5"></textarea></label>
        <div v-if="signedIn" class="actions">
          <button :disabled="!app.definition.source?.trim()" @click="suggestPattern">AI 推荐业务模式</button>
          <small>仅将上方原文发送给已配置的模型，每次建议一个模块。仅使用虚构材料。</small>
        </div>
        <div class="rule" v-for="(item,n) in app.definition.decisions" :key="n">
          <label>问题 {{ n+1 }}<input v-model="item.question" maxlength="300"></label>
          <div class="row-line">
            <label>适用模块<select :value="item.module ?? ''" @change="item.module=($event.target as HTMLSelectElement).value || null">
              <option value="">整个应用</option>
              <option v-for="m in app.definition.modules" :key="m.id" :value="m.id">{{ m.name || '未命名模块' }}</option>
            </select></label>
            <label>需求依据（可选）<textarea :value="item.evidence" maxlength="300" placeholder="粘贴原始需求中的连续片段"
              @input="item.evidence=($event.target as HTMLTextAreaElement).value || null"></textarea></label>
          </div>
          <p v-if="item.evidence && !app.definition.source?.includes(item.evidence)" class="error">原始需求中找不到这段依据，请重新核对。</p>
          <label>确认结论<textarea v-model="item.answer" maxlength="1000" placeholder="未答复不能发布"></textarea></label>
          <button class="link" @click="app.definition.decisions?.splice(n,1)">移除问题</button>
        </div>
        <button class="link" @click="(app.definition.decisions ??= []).push({question:'',answer:''})">+ 添加待确认项</button>
      </template>
      <template v-else-if="tab==='待办与领取'">
        <h3>拜访助手</h3>
        <p>每个应用可绑定一个拜访模块。先在承诺模块启用日期待办，按来源关联拜访，两个状态均选初始状态。仅绑定未另设可见岗位的必填字段。</p>
        <button v-if="!visit" :disabled="!promiseModules.length || !origins.length"
          @click="app.definition.visitBinding={visit:mod.id,customer:'',customerName:'',contact:'',date:'',estimate:'',unit:'',promise:'',task:''}">启用拜访助手</button>
        <template v-else-if="visit.visit===mod.id">
          <button @click="app.definition.visitBinding=null">关闭拜访助手</button>
          <div class="grid">
            <label>客户关联<select v-model="visit.customer" @change="visit.customerName=''">
              <option v-for="f in origins.filter(f=>!f.visibleRole)" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label>客户名称字段<select v-model="visit.customerName">
              <option v-for="f in bindingFields(customerModule,'TEXT')" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label v-for="item in visitFields" :key="item.key">{{ item.label }}字段<select v-model="visit[item.key]">
              <option v-for="f in bindingFields(mod,item.type)" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label>承诺模块<select v-model="visit.promise" @change="visit.task=''">
              <option v-for="m in promiseModules" :key="m.id" :value="m.id">{{ m.name }}</option>
            </select></label>
            <label>承诺事项字段<select v-model="visit.task">
              <option v-for="f in bindingFields(promiseModules.find(m=>m.id===visit?.promise),'TEXT')" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
          </div>
        </template>
        <p v-else>已绑定「{{ app.definition.modules.find(m=>m.id===visit?.visit)?.name ?? '模块已删除' }}」。
          <button class="link" @click="app.definition.visitBinding=null">解除拜访绑定</button></p>
        <h3>日期待办</h3>
        <p>记录在指定状态且填写日期时，创建人的待办箱会显示该记录。改期自动更新，离开该状态后移除。</p>
        <button :disabled="!dates.length && !mod.reminder" @click="mod.reminder=mod.reminder?null:{date:dates[0].id,state:mod.states[0]}">{{ mod.reminder ? '关闭待办' : '启用日期待办' }}</button>
        <div class="grid" v-if="mod.reminder">
          <label>截止日期<select v-model="mod.reminder.date"><option v-for="f in dates" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
          <label>待办状态<select v-model="mod.reminder.state"><option v-for="s in mod.states" :key="s">{{ s }}</option></select></label>
        </div>
        <CalendarEditor v-if="mod.reminder" v-model="mod.reminder.calendar" />
        <div v-if="mod.reminder && (origins.length || mod.reminder.origin)" class="rule">
          <button class="link" @click="mod.reminder.origin=mod.reminder.origin?null:{reference:origins[0].id,state:''}">
            {{ mod.reminder.origin ? '解除来源限制' : '按关联来源状态限制待办' }}
          </button>
          <div v-if="mod.reminder.origin" class="grid">
            <label>待办来源<select v-model="mod.reminder.origin.reference" @change="mod.reminder.origin.state=''">
              <option v-for="f in origins" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label>来源有效状态<select v-model="mod.reminder.origin.state"><option v-for="s in originStates" :key="s">{{ s }}</option></select></label>
            <p class="full">只有关联记录可见且处于此状态时才显示待办。离开此状态后自动移除，恢复后重新显示。</p>
          </div>
        </div>
        <h3>共享池领取</h3>
        <p>面向本部门或全部记录。领取后只有持有人和管理员可以办理；退回共享池后释放名额。</p>
        <button :disabled="!!mod.ledger || !!mod.allocation || mod.actions.some(a=>a.approval)" @click="mod.claim=mod.claim?null:{role:mod.writeRole,limit:200}">{{ mod.claim ? '关闭领取' : '启用领取' }}</button>
        <div class="grid" v-if="mod.claim">
          <label>领取岗位<input v-model="mod.claim.role" maxlength="40"></label>
          <label>每人名额<input v-model.number="mod.claim.limit" type="number" min="1" max="100000"></label>
          <p class="full">自动回收需要另一个模块关联本模块并配置有效活动动作。仅持有人成功办理该动作时重置空闲期，按 24 小时计一天。</p>
          <button class="link" :disabled="!mod.claim.recycle && !activitySources.length"
            @click="mod.claim.recycle=mod.claim.recycle?null:{holdDays:7,idleDays:30,source:activitySources[0].id,reference:'',action:'',basis:'CLAIM_OR_ACTIVITY'}">
            {{ mod.claim.recycle ? '关闭后续领取的自动回收' : '启用自动回收' }}
          </button>
          <template v-if="mod.claim.recycle">
            <label class="full">活动来源<select v-model="mod.claim.recycle.source" @change="mod.claim.recycle.reference=''; mod.claim.recycle.action=''">
              <option v-for="source in activitySources" :key="source.id" :value="source.id">{{ source.name }}</option>
            </select></label>
            <label>关联字段<select v-model="mod.claim.recycle.reference">
              <option v-for="f in activity?.fields.filter(f=>f.target===mod.id)" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label>有效活动动作<select v-model="mod.claim.recycle.action">
              <option v-for="a in activity?.actions" :key="a.name">{{ a.name }}</option>
            </select></label>
            <label class="full">连续空闲起算
              <select v-model="mod.claim.recycle.basis">
                <option value="CLAIM_OR_ACTIVITY">取本轮领取与最近有效活动中较晚者</option>
                <option value="ACTIVITY">只看最近有效活动；缺少历史时待核实</option>
              </select>
            </label>
            <label>领取满多少天<input type="number" min="0" max="3650" v-model.number="mod.claim.recycle.holdDays"></label>
            <label>且连续空闲超过多少天<input type="number" min="1" max="3650" v-model.number="mod.claim.recycle.idleDays"></label>
          </template>
        </div>
      </template>
      <template v-else-if="tab==='分账'">
        <h3>共享额度与单据余额</h3>
        <p>先建立资源台账及必填数字期初量，再在本模块添加必填关联和数量。两个模块需使用相同查看岗位、全部记录范围；审批占用也可同为本部门。绑定字段不能另设可见岗位。</p>
        <button v-if="mod.ledger" @click="toggleLedger()">移除分账</button>
        <div v-else class="row-line">
          <button :disabled="!!mod.allocation || !!mod.claim || mod.actions.some(a=>a.approval) || !resources.length || !quantities.length" @click="toggleLedger()">启用分账</button>
          <button :disabled="!!mod.allocation || !!mod.claim || mod.actions.length!==1 || !mod.actions[0].approval || !resources.length || !quantities.length" @click="toggleLedger(true)">启用审批占用</button>
          <p>启用审批占用前，请在“状态与动作”中设置一个发起审批的动作，不要添加其他动作。</p>
        </div>
        <div v-if="mod.ledger" class="grid">
          <label>资源关联<select v-model="mod.ledger.resource" @change="mod.ledger.opening=''; if (mod.ledger.reservation) mod.ledger.reservation.year=null">
            <option v-for="f in resources" :key="f.id" :value="f.id">{{ f.label }}</option>
          </select></label>
          <label>台账期初量<select v-model="mod.ledger.opening">
            <option v-for="f in resource?.fields.filter(f=>f.type==='NUMBER' && f.required && !f.visibleRole)" :key="f.id" :value="f.id">{{ f.label }}</option>
          </select></label>
          <label>单据数量或合计<select v-model="mod.ledger.quantity">
            <option v-for="f in quantities" :key="f.id" :value="f.id">{{ f.label }}</option>
          </select></label>
          <label>单位<input v-model="mod.ledger.unit" maxlength="40" placeholder="件、元、小时…"></label>
          <label class="full">账户（首项为共享余额，其余按单隔离）
            <input :value="mod.ledger.accounts.join('，')" @change="mod.ledger.accounts=($event.target as HTMLInputElement).value.split(/[,，]/).map(s=>s.trim())">
          </label>
          <template v-if="mod.ledger.reservation">
            <p class="full">三个账户依次为可用、冻结、已用。提交审批时冻结，全部通过后转为已用，退回或撤回时释放。可成对指定日期与年度，防止跨年占错额度。</p>
            <label v-if="mod.actions[0]?.approval" class="full check">
              <input v-model="mod.actions[0].approval.partial" type="checkbox">允许终审部分核准（释放差额，会签须一致）
            </label>
            <label>业务发生日期<select v-model="mod.ledger.reservation.date">
              <option :value="null">不限制年度</option>
              <option v-for="f in dates.filter(f=>f.required && !f.visibleRole)" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <label>额度年度<select v-model="mod.ledger.reservation.year">
              <option :value="null">不限制年度</option>
              <option v-for="f in resource?.fields.filter(f=>f.type==='NUMBER' && f.required && !f.visibleRole && f.id!==mod.ledger?.opening)" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
          </template>
          <template v-else>
            <p class="full">在“状态与动作”中绑定转移方向。首次从共享账户全额转出；后续可分批，来源清零后才切换状态。发布后更换账户或单位会清除原流水并重置相关记录，发布时需确认。</p>
            <label class="check"><input type="checkbox" :checked="mod.ledger.stocktakeRole!=null"
              @change="mod.ledger.stocktakeRole=mod.ledger.stocktakeRole==null?'':null">启用共享账户盘点</label>
            <label v-if="mod.ledger.stocktakeRole!=null">盘点岗位<input v-model.trim="mod.ledger.stocktakeRole" placeholder="留空仅管理员，* 表示全部" maxlength="40"></label>
            <p v-if="mod.ledger.stocktakeRole!=null" class="full">从资源台账开始盘点，锁定截止时的共享余额。登记实盘量后只追加差异，不覆盖期间的业务。发布后取消盘点会删除盘点记录，发布时需确认。</p>
            <label v-if="!mod.pattern" class="check full"><input type="checkbox" :checked="!!mod.ledger.refund"
              @change="mod.ledger.refund=mod.ledger.refund ? null : {price:'',paid:'',threshold:'',discount:'',method:'PRORATE'}">启用同价商品满减退货</label>
            <template v-if="mod.ledger.refund">
              <p class="full">三个账户依次为可售、已售、待检。按三个状态的顺序配置两个动作：全额售出、分批退货。仅登记应退金额，不执行支付或退款。发布后更换账户或单位会重置流水，发布时需确认。</p>
              <label>单价字段<select v-model="mod.ledger.refund.price"><option v-for="f in numeric" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
              <label>实付字段<select v-model="mod.ledger.refund.paid"><option v-for="f in numeric" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
              <label>满减门槛（元）<input v-model="mod.ledger.refund.threshold" inputmode="decimal"></label>
              <label>优惠金额（元）<input v-model="mod.ledger.refund.discount" inputmode="decimal"></label>
              <label>退款制度<select v-model="mod.ledger.refund.method">
                <option value="PRORATE">按原实付分摊</option><option value="REPRICE">按剩余商品重算</option>
              </select></label>
            </template>
          </template>
        </div>
      </template>
      <template v-else-if="tab==='跨单分配'">
        <h3>把一笔供给分配给一笔需求</h3>
        <p>例如到账核销应收。先建两个台账，各设必填总量，再在新模块添加两个必填关联和一个必填数字。台账通常不设动作；需求方可选择普通动作生成的数字快照。若需先审批，只设一条有必经节点的送审路线，审批通过后可锁定应收或退回改单。三个模块须查看岗位一致、全部记录可见，绑定字段不能另设可见岗位。</p>
        <button :disabled="!mod.allocation && (!!mod.ledger || !!mod.claim || mod.actions.length>1 || mod.actions.some(a=>a.approval) || mod.states.length>2 || new Set(resources.map(f=>f.target)).size<2 || !numeric.length)"
          @click="toggleAllocation">{{ mod.allocation ? '移除跨单分配' : '启用跨单分配' }}</button>
        <template v-if="mod.allocation">
          <label class="check"><input type="checkbox" v-model="mod.allocation.fulfillment" @change="mod.allocation.creditLimit=null">数量交付：确认时扣减供给方库存，冲销时回补</label>
          <div class="rule" v-for="side in sides" :key="side.key">
            <div class="grid">
              <label>{{ side.label }}关联<select v-model="mod.allocation[side.key].reference"
                @change="mod.allocation[side.key].total=''; mod.allocation[side.key].match=null; mod.allocation.creditLimit=null">
                <option v-for="f in resources" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select></label>
              <label>{{ side.label }}总量<select v-model="mod.allocation[side.key].total">
                <option v-for="f in endpointFields(mod.allocation[side.key].reference,side.key==='demand' && !mod.allocation.fulfillment).filter(f=>f.type==='NUMBER' || f.total)" :key="f.id" :value="f.id">{{ f.label }}{{ f.snapshot ? '（动作快照）' : '' }}</option>
              </select></label>
              <label>{{ side.label }}匹配字段<select v-model="mod.allocation[side.key].match" @change="mod.allocation.creditLimit=null">
                <option :value="null">不限</option>
                <option v-for="f in endpointFields(mod.allocation[side.key].reference).filter(f=>['TEXT','CHOICE','REFERENCE'].includes(f.type))" :key="f.id" :value="f.id">{{ f.label }}</option>
              </select></label>
            </div>
          </div>
          <div class="grid">
            <label>分配量<select v-model="mod.allocation.quantity"><option v-for="f in numeric" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
            <label>分配单位<input v-model="mod.allocation.unit" maxlength="40" placeholder="元、件、小时…"></label>
          </div>
          <p>如需限定同一客户或物品，请成对选择匹配字段。“状态与动作”中唯一的动作负责扣减双方剩余量，可设置执行岗位与条件。管理员冲销后恢复双方余额。发布后更换绑定或单位会清除原分配并重置相关记录，发布时需确认。</p>
          <template v-if="!mod.allocation.fulfillment">
            <label>共享额度字段<select v-model="mod.allocation.creditLimit">
              <option :value="null">不限制</option>
              <option v-for="f in limits" :key="f.id" :value="f.id">{{ f.label }}</option>
            </select></label>
            <p>可选：需求方总量选动作快照，双方按同一台账的关联匹配。选择该台账的必填数字作为额度。锁定快照时占用，核销释放，冲销恢复占用，超额后不能新增占用。</p>
          </template>
        </template>
      </template>
      <template v-else>
        <p>填写与成员一致的岗位名称。留空仅管理员可用，* 表示所有登录成员。填报和执行动作也需要查看权限。</p>
        <div class="grid">
          <label>可查看岗位<input v-model="mod.readRole" maxlength="40"></label>
          <label>可新建及修改岗位<input v-model="mod.writeRole" maxlength="40"></label>
          <label class="full">可见记录<select v-model="mod.scope" :disabled="!!mod.balance && mod.scope === 'ALL'">
            <option value="OWN">本人创建</option><option value="DEPARTMENT">本部门</option><option value="ALL">全部记录</option>
          </select></label>
        </div>
        <p>管理员可查看全部记录。各动作的执行岗位在“状态与动作”中配置。</p>
        <h3>字段可见岗位</h3>
        <p>留空继承模块权限。指定岗位后，其他普通成员不能查看或填写该字段。</p>
        <div class="grid">
          <label v-for="f in mod.fields" :key="f.id">{{ f.label }}<input v-model="f.visibleRole" maxlength="40" placeholder="继承模块权限"></label>
        </div>
      </template>
    </section>
  </fieldset>
  <dialog ref="preview">
    <h2>{{ app.definition.name }} / {{ mod.name }} · 表单预览</h2>
    <div v-if="signedIn" class="row-line">
      <label>模拟岗位<input v-model.trim="role" maxlength="40" placeholder="留空预览管理员视图"></label>
      <button :disabled="busy" @click="previewRole">查看岗位视图</button>
    </div>
    <p v-if="previewError" class="error">{{ previewError }}</p>
    <template v-else-if="previewModule">
      <div class="grid">
        <label v-for="f in previewModule.fields" :key="f.id">{{ f.label }}{{ f.required ? ' *' : '' }}
          <input disabled :placeholder="f.type==='CHOICE' ? f.options.join(' / ') : kinds[f.type]">
        </label>
      </div>
      <p>电脑列表：{{ previewColumns('DESKTOP') }}</p>
      <p>手机卡片：{{ previewColumns('CARD') }}</p>
      <p>新记录的初始状态为「{{ previewModule.states[0] }}」。</p>
      <p v-for="a in previewModule.actions" :key="a.name">{{ explain(previewModule,a) }}</p>
    </template>
    <p v-else>此岗位无权查看本模块。</p>
    <button :disabled="busy" @click="preview?.close()">返回设计</button>
  </dialog>
  <dialog ref="migration" class="wide" @cancel="busy && $event.preventDefault()">
    <template v-if="review">
      <h2>{{ review.label }} · 文本转{{ kinds[review.type] }}</h2>
      <p>可转换 {{ review.converted }} 条，空值 {{ review.empty }} 条，异常 {{ review.issues.length }} 条。迁移会转换历史数据并发布全部草稿变更，请先备份。</p>
      <fieldset :disabled="busy">
        <div v-for="issue in review.issues" :key="issue.record" class="row-line">
          <label>{{ issue.record.slice(0,8) }} · 原值：{{ issue.original }}
            <input v-if="review.type==='NUMBER'" v-model="replacements[issue.record]" placeholder="填写替代数字" inputmode="decimal">
            <input v-else v-model="replacements[issue.record]" :type="review.type==='DATE'?'date':'datetime-local'"
              :aria-label="`填写替代${kinds[review.type]}`" step="1">
          </label>
          <button v-if="!review.required" @click="replacements[issue.record]=''">确认为空</button>
          <span v-if="!review.required && replacements[issue.record]===''">清空</span>
        </div>
        <p v-if="migrationError" role="alert" class="error">{{ migrationError }}</p>
        <div class="actions">
          <button @click="migration?.close()">关闭</button>
          <button class="primary" :disabled="review.issues.some(i=>replacements[i.record]===undefined || review?.required && !replacements[i.record].trim())" @click="save(true,true)">审阅迁移与发布</button>
        </div>
      </fieldset>
    </template>
  </dialog>
  <dialog ref="releaseDialog" class="wide" @cancel.prevent="cancelReview">
    <template v-if="candidate">
      <h2>{{ app.definition.name }} · {{ candidate.active ? `v${candidate.active} → ` : '首次发布 ' }}v{{ candidate.active + 1 }}</h2>
      <ReleaseReport :report="candidate" />
      <p v-if="migration?.open" class="notice">确认后将按上一步的处理结论转换历史数据并发布。</p>
      <fieldset :disabled="busy">
        <label v-if="hasDifferences" class="row-line"><input type="checkbox" v-model="acceptDifferences">我已核对并接受以上回放差异</label>
        <label v-if="candidate.impacts?.length" class="check"><input type="checkbox" v-model="acceptImpact">我已了解上述对已有数据的影响（不可撤销），确认继续</label>
        <label>发布原因<input v-model="reason" :readonly="!!signoff" maxlength="500" placeholder="说明业务变化及接受差异的原因"></label>
        <section v-if="candidate.signer" class="notice">
          <b>本次复核人：{{ candidate.signer }}</b>
          <p v-if="!signoff">发送后，该账号可在应用中心查看以上报告和发布原因。请核对接收人，发送后保留此窗口。</p>
          <p v-else-if="signoff.approved===null">等待复核。请对方在另一浏览器登录并打开应用中心的“发布复核”。</p>
          <p v-else>{{ signoff.approved ? '已同意' : '已退回' }}：{{ signoff.note }}</p>
          <button v-if="!signoff || signoff.approved===null" :disabled="!reason.trim()" @click="updateSignoff">
            {{ signoff ? '刷新复核结果' : '发送复核' }}
          </button>
        </section>
        <p>审阅结果 30 分钟内有效。确认后，已授权人员将使用新版本。</p>
        <p v-if="releaseError" role="alert" class="error">{{ releaseError }}</p>
        <div class="actions">
          <button @click="cancelReview">{{ signoff ? '取消本次审阅并返回' : '返回修改' }}</button>
          <button class="primary" :disabled="!reason.trim() || (!!candidate.signer && !signoff?.approved) || (hasDifferences && !acceptDifferences) || (!!candidate.impacts?.length && !acceptImpact)" @click="publishCandidate">确认发布并运行</button>
        </div>
      </fieldset>
    </template>
  </dialog>
  <dialog ref="snapshots" class="wide">
    <h2>发布历史</h2>
    <section v-for="v in versions" :key="v.version" class="rule">
      <b>v{{ v.version }} · {{ v.definition.name }} · 在途 {{ v.waiting }} 笔</b>
      <p>{{ v.publisher }} · {{ v.publishedAt.slice(0,19) }}</p>
      <p v-if="v.reason">发布原因：{{ v.reason }}</p>
      <details v-if="v.review">
        <summary>发布时的变更与回放结果</summary>
        <ReleaseReport :report="v.review" />
      </details>
      <details v-for="m in v.definition.modules" :key="m.id">
        <summary>{{ m.name }} · {{ m.fields.length }} 字段</summary>
        <p>{{ m.fields.map(f=>f.label).join('、') }}</p>
        <p v-for="a in m.actions" :key="a.name">{{ explain(m,a) }}</p>
      </details>
      <div class="actions"><button class="link" @click="downloadDefinition(v.definition)">导出快照</button><button class="link" @click="restore(v)">载入为草稿</button></div>
    </section>
    <button @click="snapshots?.close()">关闭</button>
  </dialog>
  </template>
</template>
