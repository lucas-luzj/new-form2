<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, measures, type Application, type Metric, type ReportGroup } from './platform'

const props = defineProps<{ app: Application; prefix: string }>()
const emit = defineEmits<{ drill: [metric: Metric, group: ReportGroup, source: string] }>()
const dialog = ref<HTMLDialogElement>()
const index = ref(0)
const report = computed(() => props.app.definition.reports?.[index.value])
const rows = ref<{ group: ReportGroup; cells: string[] }[]>([])
const asOf = ref('')
const error = ref('')
const busy = ref(false)
const loadedPoint = ref('')
async function load() {
  if (!report.value || busy.value) return
  busy.value = true
  error.value = ''
  rows.value = []
  try {
    const query = new URLSearchParams({ release: String(props.app.active) })
    const point = asOf.value ? new Date(asOf.value).toISOString() : ''
    if (point) query.set('asOf', point)
    rows.value = await api(`${props.prefix}reports/${props.app.id}/${report.value.id}?${query}`)
    loadedPoint.value = point
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
function openSource(index: number, group: ReportGroup) {
  const selected = report.value
  const metric = selected?.metrics[index]
  if (!selected || !metric?.module) return
  const query = new URLSearchParams({ release: String(props.app.active), metric: String(index) })
  if (group.key !== null) query.set('key', group.key)
  if (group.month !== null) query.set('month', group.month)
  if (loadedPoint.value) query.set('asOf', loadedPoint.value)
  emit('drill', metric, group, `${props.prefix}reports/${props.app.id}/${selected.id}/sources?${query}`)
  dialog.value?.close()
}
function describe(m: Metric) {
  const source = props.app.definition.modules.find(s => s.id===m.module)
  if (!source || !m.measure) return ''
  const label = (id: string | null) => source.fields.find(f => f.id===id)?.label
  const snapshot = source.fields.find(f => [m.value,m.group,m.date].includes(f.id))?.snapshot
  return [source.name, snapshot && `首次${snapshot.action}快照`, m.state, label(m.value), measures[m.measure], label(m.group), label(m.date)].filter(Boolean).join(' · ')
}
</script>

<template>
  <button v-if="report" @click="dialog?.showModal(); load()">应用报表</button>
  <dialog v-if="report" ref="dialog" class="wide">
    <div class="row-line">
      <label>选择报表<select v-model="index" :disabled="busy" @change="load">
        <option v-for="(r,i) in app.definition.reports" :key="r.id" :value="i">{{ r.name }}</option>
      </select></label>
      <label>历史时点（仅快照指标）<input v-model="asOf" type="datetime-local"></label>
      <button :disabled="busy" @click="load">重新统计</button>
      <button @click="dialog?.close()">关闭</button>
    </div>
    <p>按当前身份可读的全部记录统计，不受列表筛选影响。点击数值查看来源记录。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-else-if="busy">正在统计…</p>
    <div v-else class="table-wrap">
      <table>
        <thead><tr>
          <th v-if="report.monthly">业务月份</th>
          <th v-if="report.dimension">{{ report.dimension }}</th>
          <th v-for="(m,i) in report.metrics" :key="i">{{ m.name }}{{ m.unit ? `（${m.unit}）` : '' }}<br><small>{{ describe(m) }}</small></th>
          <th v-if="report.ratio">{{ report.ratio }}<br><small>指标 1 ÷ 指标 2</small></th>
        </tr></thead>
        <tbody><tr v-for="(row,i) in rows" :key="i">
          <td v-if="report.monthly">{{ row.group.month ?? '未填日期' }}</td>
          <td v-if="report.dimension">{{ row.group.key ?? '未分组' }}</td>
          <td v-for="(cell,n) in row.cells" :key="n">
            <button v-if="report.metrics[n]?.module && cell!=='无数据'" class="link"
              @click="openSource(n,row.group)">{{ cell }}</button>
            <template v-else>{{ cell }}</template>
          </td>
        </tr></tbody>
      </table>
      <p v-if="!rows.length">没有可统计的记录。</p>
    </div>
  </dialog>
</template>
