<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, type Field, type Module, type Row } from './platform'

const props = defineProps<{
  module: Module; modules: Module[]; rows: Row[]; path: string; release: number; canCreate: boolean
  filter?: Record<string, string>
  display: (field: Field, row: Row) => string
}>()
const emit = defineEmits<{ filter: [state: string]; imported: []; export: [run: () => void] }>()
const report = ref<HTMLDialogElement>()
const upload = ref<HTMLDialogElement>()
const measure = ref('')
const text = ref('')
const error = ref('')
const busy = ref(false)
const numeric = computed(() => props.module.fields.filter(f => f.type==='NUMBER' || f.type==='FORMULA' || f.type==='DURATION' || f.total))
const writable = computed(() => props.module.fields.filter(f => !f.snapshot && !f.numbering && !['FORMULA', 'DURATION', 'FILE', 'DECISION', 'STATE'].includes(f.type)))
const canImport = computed(() => props.canCreate && writable.value.length && !props.module.fields.some(f => f.required && !f.numbering && !writable.value.includes(f)))
const headers = computed(() => writable.value.flatMap(f => f.type === 'DETAIL'
  ? f.columns.filter(c => c.type !== 'FORMULA' && !(c.lookup && !c.lookup.editable)).map(c => `${f.label}.1.${c.label}`) : [f.label]))
const references = computed(() => writable.value.filter(f => f.type === 'REFERENCE').map(field => ({
  field, options: props.modules.find(m => m.id === field.target)?.fields.filter(f => f.type === 'TEXT') ?? [],
})).filter(item => item.options.length))
const matchBy = ref<Record<string, string>>(Object.fromEntries(references.value.map(({field}) => [field.id, ''])))
const summary = ref<{ state: string; count: number; total: string | null }[]>([])
const groups = computed(() => props.module.states.map(state => {
  if (props.filter) {
    const item = summary.value.find(group => group.state === state)
    return { state, count: item?.count ?? 0, total: item?.total ?? '—' }
  }
  const rows = props.rows.filter(row => row.state===state)
  return { state, count: rows.length, total: sum(rows.map(r=>r.values[measure.value]).filter(v=>v!=null)) }
}))

async function summarize() {
  error.value = ''
  if (!props.filter) return
  busy.value = true
  summary.value = []
  try {
    const query = new URLSearchParams({ release: String(props.release), ...props.filter, measure: measure.value })
    summary.value = await api(`${props.path}/summary?${query}`)
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}

function sum(values: string[]) {
  if (!values.length) return '—'
  let total = 0n
  for (const value of values) {
    const [whole, fraction = ''] = value.split('.')
    total += BigInt(whole + fraction.padEnd(6,'0'))
  }
  const digits = (total < 0n ? -total : total).toString().padStart(7,'0')
  return (total < 0n ? '-' : '') + `${digits.slice(0,-6)}.${digits.slice(-6)}`.replace(/\.?0+$/,'')
}
function csv() {
  const fields = props.module.fields
  const data = [fields.map(f=>f.label).concat('状态'), ...props.rows.map(row =>
    fields.map(f=>props.display(f,row)).concat(row.state))]
  const encoded = data.map(row=>row.map(value => {
    const safe = /^\s*[=+\-@]/.test(value) ? "'" + value : value
    return `"${safe.replaceAll('"','""')}"`
  }).join(',')).join('\r\n')
  const link = document.createElement('a')
  link.download = `${props.module.name}.csv`
  link.href = URL.createObjectURL(new Blob(['\uFEFF', encoded], { type: 'text/csv;charset=utf-8' }))
  link.click()
  URL.revokeObjectURL(link.href)
}
let ids: string[] = []
watch([text, matchBy], () => { ids = []; error.value = '' }, { deep: true })
async function submit() {
  if (busy.value) return
  busy.value = true
  try {
    const [header, ...rows] = text.value.replace(/\r\n?/g,'\n').replace(/\n+$/,'').split('\n')
    if (!rows.length || rows.length>100) throw new Error('请粘贴一行表头和 1 至 100 条数据。')
    const columns = header.split('\t').map(raw => {
      const label = raw.trim()
      const field = writable.value.find(f=>f.label===label)
      if (field) return { field, index: 0, column: undefined }
      for (const detail of writable.value.filter(f => f.type==='DETAIL')) {
        if (!label.startsWith(`${detail.label}.`)) continue
        const match = /^([1-9]\d?|100)\.(.+)$/.exec(label.slice(detail.label.length + 1))
        const column = detail.columns.find(c=>c.label===match?.[2])
        if (match && column) return { field: detail, index: Number(match[1])-1, column }
      }
      throw new Error(`无法填报「${label}」，请检查表头。`)
    })
    const keys = columns.map(c => `${c.field.id}:${c.index}:${c.column?.id ?? ''}`)
    if (new Set(keys).size!==keys.length) throw new Error('表头不能重复。')
    if (columns.some(c => c.column && columns.some(other => other.field===c.field && !other.column))) {
      throw new Error('同一明细不能混用整列和分行表头。')
    }
    const commands = rows.map((line,i) => {
      const cells = line.split('\t')
      if (cells.length!==columns.length) throw new Error(`第 ${i+1} 行列数与表头不符。`)
      const values: Record<string,string> = {}
      const details: Record<string, Record<string,string>[]> = {}
      columns.forEach(({field: input, index, column},j) => {
        const id = input.id
        if (input.type !== 'DETAIL') {
          const match = input.type === 'REFERENCE' && matchBy.value[id]
          values[match ? `${id}.${match}` : id] = cells[j]
          return
        }
        if (column) {
          const lines = details[id] ??= []
          if (cells[j].trim()) (lines[index] ??= {})[column.id] = cells[j]
          return
        }
        try {
          const parsed = JSON.parse(cells[j] || '[]')
          if (!Array.isArray(parsed) || parsed.some(row=>!row || typeof row!=='object' || Array.isArray(row))) {
            throw new Error()
          }
          details[id] = parsed
        } catch {
          throw new Error(`第 ${i+1} 行「${input.label}」不是有效的明细 JSON。`)
        }
      })
      for (const [id, lines] of Object.entries(details)) {
        for (let n = 0; n < lines.length; n++) {
          if (!lines[n]) throw new Error(`第 ${i+1} 行「${props.module.fields.find(f=>f.id===id)?.label}」明细第 ${n+1} 行为空。`)
        }
      }
      return { requestId: ids[i] ??= crypto.randomUUID(), release: props.release, operation: 'CREATE', revision: 0, values, details }
    })
    await api(`${props.path}/batch`, commands)
    upload.value?.close()
    text.value = ''
    emit('imported')
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <button @click="measure=numeric[0]?.id || ''; report?.showModal(); summarize()">汇总分析</button>
  <button :disabled="!rows.length" @click="emit('export', csv)">导出当前页</button>
  <button v-if="canImport" @click="error=''; upload?.showModal()">批量新建</button>
  <dialog ref="report" @cancel="busy && $event.preventDefault()">
    <h2>{{ module.name }} · {{ filter ? '当前筛选的全部页' : '当前显示记录' }}</h2>
    <label v-if="numeric.length">汇总字段<select v-model="measure" aria-label="汇总字段" :disabled="busy" @change="summarize">
      <option v-for="f in numeric" :key="f.id" :value="f.id">{{ f.label }}</option>
    </select></label>
    <p>选择状态查看对应记录。没有数值时显示“—”。</p>
    <p v-if="busy">正在统计…</p>
    <p v-else-if="error" role="alert" class="error">{{ error }}</p>
    <div v-for="group in busy || error ? [] : groups" :key="group.state" class="row-line">
      <button class="link" @click="emit('filter',group.state); report?.close()">{{ group.state }}</button>
      <span>{{ group.count }} 条</span><b v-if="measure">合计 {{ group.total }}</b>
    </div>
    <button :disabled="busy" @click="report?.close()">关闭</button>
  </dialog>
  <dialog ref="upload" class="wide" @cancel="busy && $event.preventDefault()">
    <h2>批量新建{{ module.name }}</h2>
    <p>从表格复制，首行为字段名，列用制表符分隔，单元格不要换行。每次最多 100 条，任一行失败均不写入。</p>
    <label v-for="{field, options} in references" :key="field.id">{{ field.label }}匹配方式
      <select v-model="matchBy[field.id]" :disabled="busy">
        <option value="">记录 UUID</option>
        <option v-for="f in options" :key="f.id" :value="f.id">{{ f.label }}</option>
      </select>
    </label>
    <p v-if="writable.some(f => f.type==='REFERENCE')">关联列默认填记录 UUID。按文本匹配时须唯一且完全匹配当前可见记录。</p>
    <p v-if="writable.some(f=>f.type==='DETAIL')">每行一张单据。明细列用“明细名.行号.列名”，复制第 1 行的表头并把行号改为 2、3… 即可增加明细。尾部空行可省略。</p>
    <p>可填列：{{ headers.join('、') }}</p>
    <button :disabled="busy || !!text" @click="text=headers.join('\t')+'\n'">插入表头</button>
    <label>表格数据<textarea v-model="text" :disabled="busy" rows="8"></textarea></label>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <button :disabled="busy" @click="upload?.close()">取消</button>
      <button class="primary" :disabled="busy || !text" @click="submit">确认导入</button>
    </div>
  </dialog>
</template>
