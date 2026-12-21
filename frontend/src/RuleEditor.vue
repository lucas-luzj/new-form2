<script setup lang="ts">
import { computed } from 'vue'
import { operators, type Field, type Rule } from './platform'

const props = defineProps<{ fields: Field[] }>()
const rule = defineModel<Rule | null>({ required: true })
const eligible = computed(() => props.fields.filter(f => f.type !== 'REFERENCE' && f.type !== 'FILE' && (f.type !== 'DETAIL' || f.total)))
</script>

<template>
  <div v-if="rule" class="row-line">
    <label>当字段<select v-model="rule.field"><option v-for="f in eligible" :key="f.id" :value="f.id">{{ f.label }}</option></select></label>
    <label>满足<select v-model="rule.op"><option v-for="(op,k) in operators" :key="k" :value="k">{{ op }}</option></select></label>
    <label>条件值<input v-model="rule.value"></label>
  </div>
  <button type="button" class="link" :disabled="!eligible.length && !rule"
    @click="rule=rule ? null : {field:eligible[0].id,op:'EQ',value:''}">{{ rule ? '取消条件' : '+ 添加条件' }}</button>
</template>
