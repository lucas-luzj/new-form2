<script setup lang="ts">
import { computed } from 'vue'
import { operators, type DecisionTable, type Field, type Rule } from './platform'

const props = defineProps<{ fields: Field[] }>()
const decision = defineModel<DecisionTable>({ required: true })
const eligible = computed(() => props.fields.filter(f =>
  !f.snapshot && !['DECISION', 'REFERENCE', 'FILE', 'STATE'].includes(f.type) && (f.type !== 'DETAIL' || f.total)))
function emptyRule(): Rule {
  return { field: eligible.value[0]?.id ?? '', op: 'EQ', value: '' }
}
function move(index: number) {
  const rows = decision.value.rows
  rows.splice(index - 1, 0, ...rows.splice(index, 1))
}
</script>

<template>
  <div class="full rule">
    <div class="grid">
      <label>命中策略<select v-model="decision.hit">
        <option value="FIRST">按顺序取首个匹配项</option>
        <option value="UNIQUE">同时匹配多行则拒绝保存记录</option>
      </select></label>
      <label>未命中时返回<input v-model="decision.fallback" maxlength="40"></label>
    </div>
    <p>同一行内的条件须全部满足。结果由系统计算，可用于办理条件或审批节点。</p>
    <div v-for="(row,i) in decision.rows" :key="i" class="rule">
      <div class="row-line">
        <b>第 {{ i + 1 }} 行</b>
        <button v-if="i" @click="move(i)">上移</button>
        <button :disabled="decision.rows.length===1" @click="decision.rows.splice(i,1)">删除判断行</button>
      </div>
      <div v-for="(rule,n) in row.conditions" :key="n" class="row-line">
        <label>当字段<select v-model="rule.field">
          <option v-for="f in eligible" :key="f.id" :value="f.id">{{ f.label }}</option>
        </select></label>
        <label>满足<select v-model="rule.op">
          <option v-for="(label,op) in operators" :key="op" :value="op">{{ label }}</option>
        </select></label>
        <label>条件值<input v-model="rule.value"></label>
        <button :disabled="row.conditions.length===1" @click="row.conditions.splice(n,1)">移除条件</button>
      </div>
      <div class="row-line">
        <button class="link" :disabled="!eligible.length || row.conditions.length>=10" @click="row.conditions.push(emptyRule())">+ 并且</button>
        <label>判断结果<input v-model="row.result" maxlength="40"></label>
      </div>
    </div>
    <button class="link" :disabled="!eligible.length || decision.rows.length>=50"
      @click="decision.rows.push({conditions:[emptyRule()],result:''})">+ 添加判断行</button>
  </div>
</template>
