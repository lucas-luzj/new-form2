<script setup lang="ts">
import { computed, ref } from 'vue'
import { suggestions, toIds, toLabels, unresolved, type Env } from './expression'

const props = defineProps<{ env: Env; label: string; placeholder?: string }>()
const model = defineModel<string | null | undefined>({ required: true })
const input = ref<HTMLInputElement>()
const display = computed(() => model.value ? toLabels(model.value, props.env) : '')
const unknown = computed(() => model.value ? unresolved(model.value, props.env) : [])
const groups = computed(() => suggestions(props.env))
function commit(text: string) {
  model.value = text.trim() ? toIds(text.trim(), props.env) : null
}
function insert(event: Event) {
  const select = event.target as HTMLSelectElement
  const element = input.value!
  const start = element.selectionStart ?? element.value.length
  const end = element.selectionEnd ?? start
  commit(element.value.slice(0, start) + select.value + element.value.slice(end))
  select.value = ''
}
</script>

<template>
  <div class="expr">
    <label>{{ label }}<input ref="input" :value="display" :placeholder="placeholder" maxlength="1000" spellcheck="false"
      @change="commit(($event.target as HTMLInputElement).value)"></label>
    <select :aria-label="`向「${label}」插入字段或函数`" value="" @change="insert">
      <option value="" disabled>插入…</option>
      <optgroup v-for="g in groups" :key="g.group" :label="g.group">
        <option v-for="item in g.items" :key="item.text" :value="item.text">{{ item.label }}</option>
      </optgroup>
    </select>
    <small v-if="unknown.length">无法识别：{{ unknown.join('、') }}</small>
  </div>
</template>

<style scoped>
.expr { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 6px; flex: 1; min-width: 220px; }
.expr label { flex: 1; min-width: 180px; }
.expr select { width: 88px; }
.expr small { flex-basis: 100%; color: #b42318; }
</style>
