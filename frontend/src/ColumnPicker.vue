<script setup lang="ts">
import { computed } from 'vue'
import { orderedFields, type Columns, type Field } from './platform'

const props = defineProps<{ fields: Field[] }>()
const columns = defineModel<Columns>({ required: true })
const order = computed(() => orderedFields(props.fields, columns.value.order))
function move(index: number, offset: number) {
  const ids = order.value.map(field => field.id)
  const [id] = ids.splice(index, 1)
  ids.splice(index + offset, 0, id)
  columns.value = { ...columns.value, order: ids }
}
function toggle(id: string) {
  const hidden = columns.value.hidden
  columns.value = { ...columns.value, order: order.value.map(f => f.id),
    hidden: hidden.includes(id) ? hidden.filter(key => key !== id) : [...hidden, id] }
}
</script>

<template>
  <div v-for="(f,i) in order" :key="f.id" class="row-line">
    <label class="check"><input type="checkbox" :checked="f.required || !columns.hidden.includes(f.id)" :disabled="f.required"
      @change="toggle(f.id)">{{ f.label }}{{ f.required ? '（必填）' : '' }}</label>
    <button :aria-label="`上移${f.label}`" :disabled="i===0" @click="move(i,-1)">上移</button>
    <button :aria-label="`下移${f.label}`" :disabled="i===order.length-1" @click="move(i,1)">下移</button>
  </div>
  <p v-if="order.every(f => !f.required && columns.hidden.includes(f.id))" class="error">请至少保留一个字段。</p>
</template>
