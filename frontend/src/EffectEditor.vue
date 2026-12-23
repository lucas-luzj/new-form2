<script lang="ts">
import { api, type Extensions } from './platform'

let catalog: Promise<Extensions> | undefined
function extensions() {
  return catalog ??= api<Extensions>('extensions').catch(e => { catalog = undefined; throw e })
}
</script>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { Delete } from '@element-plus/icons-vue'
import ExprInput from './ExprInput.vue'
import { effectEnv } from './expression'
import { assignOps, effect, effectTypes, type Action, type Definition, type Effect, type Field, type Module } from './platform'

const props = defineProps<{ definition: Definition; module: Module; action: Action }>()
const plugins = ref<Extensions['effects']>([])
extensions().then(c => plugins.value = c.effects).catch(() => plugins.value = [])

const effects = computed(() => props.action.effects ?? [])
const allowed = computed(() => !props.module.ledger && !props.module.allocation && !props.action.move && !props.action.aiExposed)
const moduleById = (id: string | null) => props.definition.modules.find(m => m.id === id)
const details = computed(() => props.module.fields.filter(f => f.type === 'DETAIL'))
const eachOf = (e: Effect) => props.module.fields.find(f => f.id === e.each)
const writableModules = (creating: boolean) =>
  props.definition.modules.filter(m => !m.ledger && !m.allocation && !(creating && m.balance))
const env = (e: Effect, target?: Module) => effectEnv(props.definition, props.module, eachOf(e), target)
const reverse = computed(() => effects.value.some(e => e.type === 'REVERSE'))

function add() {
  const next = effect('UPDATE')
  setModule(next, props.module.id)
  ;(props.action.effects ??= []).push(next)
}
function remove(i: number) {
  props.action.effects?.splice(i, 1)
}
function setType(i: number, type: Effect['type']) {
  const next = effect(type)
  next.when = type === 'REVERSE' ? null : effects.value[i]!.when
  if (type === 'UPDATE') setModule(next, props.module.id)
  if (type === 'REVERSE') props.action.effects = [next]
  else props.action.effects!.splice(i, 1, next)
}
/** 按引用关系猜测目标记录：本单关联字段，或逐行明细里的关联列。 */
function matching(target: string | null, each?: Field) {
  const column = each?.columns.find(c => c.type === 'REFERENCE' && c.target === target)
  if (column) return `line.${column.id}`
  return props.module.fields.find(f => f.type === 'REFERENCE' && f.target === target)?.id
}
function defaultKeys(e: Effect, target: Module) {
  const keys: Record<string, string> = {}
  for (const id of target.balance?.keys ?? []) {
    const source = matching(target.fields.find(f => f.id === id)?.target ?? null, eachOf(e))
    if (source) keys[id] = source
  }
  return keys
}
type Locate = 'SELF' | 'RECORD' | 'KEYS'
function locate(e: Effect): Locate {
  if (e.record !== null) return 'RECORD'
  if (Object.keys(e.keys).length || moduleById(e.module)?.balance) return 'KEYS'
  return e.module === props.module.id && !e.each ? 'SELF' : 'RECORD'
}
function setLocate(e: Effect, mode: Locate) {
  const target = moduleById(e.module)
  e.record = mode === 'RECORD' ? matching(e.module, eachOf(e)) ?? '' : null
  e.keys = mode === 'KEYS' && target ? defaultKeys(e, target) : {}
  e.create = false
}
function defaultLocate(e: Effect) {
  const target = moduleById(e.module)
  if (!target || e.type !== 'UPDATE') return
  setLocate(e, target.balance ? 'KEYS' : e.module === props.module.id && !e.each ? 'SELF' : 'RECORD')
}
function setModule(e: Effect, id: string | null) {
  e.module = id
  e.set = []
  e.lines = []
  e.record = null
  e.keys = {}
  e.create = false
  defaultLocate(e)
  if (e.type === 'UPDATE' && moduleById(id)) addSet(e)
}
function setEach(e: Effect, id: string) {
  e.each = id || null
  defaultLocate(e)
}
function setKey(e: Effect, key: string, value: string | null | undefined) {
  if (value) e.keys[key] = value
  else delete e.keys[key]
}
function writable(e: Effect) {
  const target = moduleById(e.module)
  if (!target) return []
  const reserved = props.definition.modules.flatMap(m =>
    m.ledger && m.fields.find(f => f.id === m.ledger!.resource)?.target === target.id
      ? [m.ledger.opening, m.ledger.reservation?.year] : [])
  return target.fields.filter(f => !['DETAIL', 'FILE'].includes(f.type) && !f.formula && !f.dateSpan && !f.decision
    && !f.snapshot && !f.numbering && !reserved.includes(f.id)
    && !(e.type === 'UPDATE' && target.balance?.keys.includes(f.id)))
}
function options(e: Effect, current: string) {
  const used = new Set(e.set.map(a => a.field))
  return [
    ...(e.type === 'UPDATE' ? [{ id: '$state', label: '主状态' }] : []),
    ...writable(e),
  ].filter(f => f.id === current || !used.has(f.id))
}
function numeric(e: Effect, id: string) {
  const f = writable(e).find(f => f.id === id)
  return e.type === 'UPDATE' && f?.type === 'NUMBER' && !f.visibleRole
}
function addSet(e: Effect) {
  const next = options(e, '').find(f => f.id !== '$state') ?? options(e, '')[0]
  if (next) e.set.push({ field: next.id, op: 'SET', value: '' })
}
function addLines(e: Effect) {
  const target = moduleById(e.module)
  const detail = target?.fields.find(f => f.type === 'DETAIL' && !e.lines.some(l => l.detail === f.id))
  const source = details.value[0]
  if (!detail || !source) return
  e.lines.push({ detail: detail.id, each: source.id, set: {} })
  fillColumns(e, e.lines.length - 1)
}
/** 同类型同名称（或同一关联模块）的列默认一一带过去。 */
function fillColumns(e: Effect, i: number) {
  const lines = e.lines[i]!
  const source = props.module.fields.find(f => f.id === lines.each)
  lines.set = {}
  for (const column of columns(e, lines.detail)) {
    const same = source?.columns.filter(c => (column.type === 'REFERENCE' ? c.target === column.target
      : c.type === column.type || column.type === 'NUMBER' && c.type === 'FORMULA')) ?? []
    const match = same.find(c => c.label === column.label) ?? (column.type === 'REFERENCE' ? same[0] : undefined)
    if (match) lines.set[column.id] = `line.${match.id}`
  }
}
function columns(e: Effect, detail: string) {
  return moduleById(e.module)?.fields.find(f => f.id === detail)?.columns.filter(c => !c.lookup && c.type !== 'FORMULA') ?? []
}
function linesEnv(source: string) {
  return effectEnv(props.definition, props.module, props.module.fields.find(f => f.id === source))
}
function setColumn(set: Record<string, string>, column: string, value: string | null | undefined) {
  if (value) set[column] = value
  else delete set[column]
}
const plugin = (e: Effect) => plugins.value.find(p => p.name === e.plugin)
</script>

<template>
  <div class="effects">
    <div v-for="(e,i) in effects" :key="i" class="effect">
      <div class="row-line">
        <label>第 {{ i+1 }} 项效果<select :value="e.type" @change="setType(i,($event.target as HTMLSelectElement).value as Effect['type'])">
          <option v-for="(label,k) in effectTypes" :key="k" :value="k">{{ label }}</option>
        </select></label>
        <template v-if="e.type==='UPDATE' || e.type==='CREATE'">
          <label>{{ e.type==='UPDATE' ? '更新哪个模块' : '生成哪个模块的单据' }}<select :value="e.module ?? ''" @change="setModule(e,($event.target as HTMLSelectElement).value || null)">
            <option value="">请选择</option>
            <option v-for="m in writableModules(e.type==='CREATE')" :key="m.id" :value="m.id">{{ m.id===module.id ? `本单（${m.name}）` : m.name }}{{ m.balance ? '（余额）' : '' }}</option>
          </select></label>
        </template>
        <label v-if="e.type==='UPDATE' || e.type==='NOTIFY' || e.type==='CUSTOM'">执行次数<select :value="e.each ?? ''" @change="setEach(e,($event.target as HTMLSelectElement).value)">
          <option value="">整单一次</option>
          <option v-for="d in details" :key="d.id" :value="d.id">按「{{ d.label }}」逐行</option>
        </select></label>
        <button :aria-label="`删除第 ${i+1} 项效果`" @click="remove(i)"><Delete /></button>
      </div>

      <p v-if="e.type==='REVERSE'">撤销本单之前执行过、尚未撤销的效果（改过的字段恢复原值，增减的数量冲回）。此类型须单独使用。</p>
      <ExprInput v-else v-model="e.when" :env="env(e)" label="执行条件（留空则总是执行）" placeholder="例如：数量 > 0" />

      <template v-if="e.type==='UPDATE' && moduleById(e.module)">
        <div class="row-line">
          <label>更新哪条记录<select :value="locate(e)" @change="setLocate(e,($event.target as HTMLSelectElement).value as Locate)">
            <option v-if="e.module===module.id && !e.each" value="SELF">本单自身</option>
            <option v-if="!moduleById(e.module)!.balance || e.record!==null" value="RECORD">关联字段指向的记录</option>
            <option v-if="moduleById(e.module)!.balance" value="KEYS">按余额键查找</option>
          </select></label>
          <label v-if="locate(e)==='KEYS'" class="check"><input type="checkbox" v-model="e.create">没有匹配记录时新建</label>
        </div>
        <ExprInput v-if="locate(e)==='RECORD'" :model-value="e.record" :env="env(e)" label="目标记录"
          :placeholder="`选择指向「${moduleById(e.module)!.name}」的关联字段`" @update:model-value="e.record=$event??''" />
        <template v-if="locate(e)==='KEYS'">
          <ExprInput v-for="key in moduleById(e.module)!.balance?.keys ?? []" :key="key" :env="env(e)"
            :label="`键「${moduleById(e.module)!.fields.find(f=>f.id===key)?.label}」取自`" :model-value="e.keys[key]"
            @update:model-value="setKey(e,key,$event)" />
        </template>
      </template>

      <template v-if="(e.type==='UPDATE' || e.type==='CREATE') && moduleById(e.module)">
        <div v-for="(a,n) in e.set" :key="n" class="row-line">
          <label>{{ e.type==='UPDATE' ? '修改字段' : '填写字段' }}<select v-model="a.field" @change="a.op='SET'; a.value=''">
            <option v-for="f in options(e,a.field)" :key="f.id" :value="f.id">{{ f.label }}</option>
          </select></label>
          <label class="op">方式<select v-model="a.op">
            <option value="SET">{{ assignOps.SET }}</option>
            <template v-if="numeric(e,a.field) || a.op!=='SET'">
              <option value="ADD">{{ assignOps.ADD }}</option>
              <option value="SUBTRACT">{{ assignOps.SUBTRACT }}</option>
            </template>
          </select></label>
          <ExprInput :model-value="a.value" :env="env(e,moduleById(e.module))" label="值"
            :placeholder="a.field==='$state' ? `例如：'${moduleById(e.module)!.states.at(-1)}'` : '字段、常量或计算式'"
            @update:model-value="a.value=$event??''" />
          <button :aria-label="'删除赋值'" @click="e.set.splice(n,1)"><Delete /></button>
        </div>
        <button class="link" :disabled="!options(e,'').length" @click="addSet(e)">+ {{ e.type==='UPDATE' ? '添加修改字段' : '添加填写字段' }}</button>
        <label v-if="e.set.some(a=>a.op!=='SET')" class="check"><input type="checkbox" v-model="e.allowNegative">允许结果为负数</label>
      </template>

      <template v-if="e.type==='CREATE' && moduleById(e.module)?.fields.some(f=>f.type==='DETAIL')">
        <div v-for="(l,n) in e.lines" :key="n" class="lines">
          <div class="row-line">
            <label>目标明细<select v-model="l.detail" @change="fillColumns(e,n)">
              <option v-for="d in moduleById(e.module)!.fields.filter(f=>f.type==='DETAIL')" :key="d.id" :value="d.id">{{ d.label }}</option>
            </select></label>
            <label>来源明细<select v-model="l.each" @change="fillColumns(e,n)">
              <option v-for="d in details" :key="d.id" :value="d.id">{{ d.label }}</option>
            </select></label>
            <button :aria-label="'删除明细生成'" @click="e.lines.splice(n,1)"><Delete /></button>
          </div>
          <ExprInput v-for="column in columns(e,l.detail)" :key="column.id" :env="linesEnv(l.each)"
            :label="`「${column.label}」取值${column.required ? '（必填）' : ''}`" :model-value="l.set[column.id]"
            @update:model-value="setColumn(l.set,column.id,$event)" />
        </div>
        <button v-if="details.length" class="link" @click="addLines(e)">+ 生成明细行</button>
      </template>

      <template v-if="e.type==='NOTIFY'">
        <label>通知岗位<input v-model="e.role" maxlength="40"></label>
        <ExprInput v-model="e.message" :env="env(e)" label="通知内容" placeholder="例如：concat('请发货：', 单号)" />
      </template>

      <template v-if="e.type==='CUSTOM'">
        <label>扩展<select :value="e.plugin ?? ''" @change="e.plugin=($event.target as HTMLSelectElement).value || null; e.params={}">
          <option value="">请选择</option>
          <option v-for="p in plugins" :key="p.name" :value="p.name">{{ p.label }}</option>
        </select></label>
        <p v-if="!plugins.length">服务器未安装扩展效果插件。</p>
        <ExprInput v-for="name in plugin(e)?.parameters ?? []" :key="name" :env="env(e)" :label="name" :model-value="e.params[name]"
          @update:model-value="setColumn(e.params,name,$event)" />
      </template>
    </div>
    <button v-if="allowed && !reverse && effects.length < 12" class="link" @click="add">+ 添加效果</button>
  </div>
</template>

<style scoped>
.effects { grid-column: 1 / -1; }
.effect { border-left: 3px solid var(--line); padding-left: 12px; margin: 14px 0; }
.effect .lines { margin-top: 10px; }
.row-line { margin-top: 10px; }
.row-line .op { flex: 0 0 90px; min-width: 90px; }
label.check { display: flex; flex-direction: row; align-items: center; gap: 8px; }
</style>
