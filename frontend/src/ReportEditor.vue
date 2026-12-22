<script setup lang="ts">
import { key, measures, type Definition, type Field, type Metric, type Report } from './platform'

const props = defineProps<{ definition: Definition }>()
function source(m: Metric) {
  return props.definition.modules.find(s => s.id===m.module)
}
function fields(m: Metric) {
  return source(m)?.fields ?? []
}
function caption(f: Field) {
  return f.snapshot ? `${f.label}（${f.snapshot.action}快照）` : f.label
}
function metric(): Metric {
  return { name:'', module:props.definition.modules[0].id, measure:'COUNT', value:null, group:null, date:null, state:null, unit:'条' }
}
function add() {
  const reports = props.definition.reports ??= []
  reports.push({ id:key(), name:'', dimension:null, monthly:false, metrics:[metric()], ratio:null })
}
function toggleGroup(report: Report) {
  report.dimension = report.dimension===null ? '' : null
  for (const m of report.metrics) m.group=null
}
</script>

<template>
  <h3>应用报表</h3>
  <p>每个指标按来源记录独立统计，再按相同的分组值、业务月份合并。请选择含义一致的字段；不分组时汇总全表。</p>
  <div v-for="(report,i) in definition.reports" :key="report.id" class="rule">
    <div class="row-line">
      <label>报表名称<input v-model.trim="report.name" maxlength="40"></label>
      <button class="link" @click="definition.reports?.splice(i,1)">移除报表</button>
    </div>
    <div class="row-line">
      <label class="check"><input type="checkbox" :checked="report.dimension!==null" @change="toggleGroup(report)">按共享维度分组</label>
      <label v-if="report.dimension!==null">维度名称<input v-model.trim="report.dimension" maxlength="40" placeholder="例如：区域"></label>
      <label class="check"><input v-model="report.monthly" type="checkbox" @change="report.metrics.forEach(m=>m.date=null)">按业务月份分组</label>
    </div>
    <div v-for="(m,n) in report.metrics" :key="n" class="approval-step">
      <div class="row-line">
        <b>指标 {{ n+1 }}</b>
        <button class="link" :disabled="report.metrics.length===1" @click="report.metrics.splice(n,1); report.ratio=null">移除指标</button>
      </div>
      <div class="grid">
        <label>指标名称<input v-model.trim="m.name" maxlength="40"></label>
        <label>来源模块<select v-model="m.module" @change="m.value=m.date=m.group=m.state=null">
          <option v-for="s in definition.modules" :key="s.id" :value="s.id">{{ s.name }}</option>
        </select></label>
        <label>统计方式<select v-model="m.measure" @change="m.value=null">
          <option v-for="(label,id) in measures" :key="id" :value="id">{{ label }}</option>
        </select></label>
        <label v-if="m.measure!=='COUNT'">统计字段<select v-model="m.value">
          <option v-for="f in fields(m).filter(f=>f.total || ['NUMBER','FORMULA','DURATION'].includes(f.type) || (m.measure==='DISTINCT' && !['FILE','REFERENCE','DETAIL'].includes(f.type)))" :key="f.id" :value="f.id">{{ caption(f) }}</option>
        </select></label>
        <label>指标单位<input v-model.trim="m.unit" maxlength="40"></label>
        <label>仅统计状态<select v-model="m.state">
          <option :value="null">全部状态</option><option v-for="s in source(m)?.states" :key="s">{{ s }}</option>
        </select></label>
        <label v-if="report.dimension!==null">分组字段<select v-model="m.group">
          <option v-for="f in fields(m).filter(f=>['TEXT','CHOICE','STATE','DECISION'].includes(f.type))" :key="f.id" :value="f.id">{{ caption(f) }}</option>
        </select></label>
        <label v-if="report.monthly">归期日期<select v-model="m.date">
          <option v-for="f in fields(m).filter(f=>f.type==='DATE')" :key="f.id" :value="f.id">{{ caption(f) }}</option>
        </select></label>
      </div>
      <p v-if="fields(m).some(f=>f.snapshot)">历史指标请选择同一动作的快照字段，状态选“全部状态”。尚未产生快照的记录不计入。</p>
    </div>
    <button class="link" :disabled="report.metrics.length>=12" @click="report.metrics.push(metric())">+ 添加指标</button>
    <div v-if="report.metrics.length>=2" class="row-line">
      <label class="check"><input type="checkbox" :checked="report.ratio!==null" @change="report.ratio=report.ratio===null?'':null">计算百分比（指标 1 ÷ 指标 2）</label>
      <label v-if="report.ratio!==null">百分比名称<input v-model.trim="report.ratio" maxlength="40"></label>
    </div>
  </div>
  <button class="link" :disabled="(definition.reports?.length ?? 0)>=24" @click="add">+ 新增报表</button>
</template>
