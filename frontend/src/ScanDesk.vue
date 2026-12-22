<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import type { Field, Row } from './platform'

const props = defineProps<{ fields: Field[]; lookup: (text: string, key: string) => Promise<Row[]>; busy: boolean }>()
const emit = defineEmits<{ found: [rows: Row[]] }>()
const selected = defineModel<string>({ required: true })
const input = ref<HTMLInputElement>()
const key = ref(props.fields[0].id)
const text = ref('')
const submitted = ref(false)
const matches = ref<Row[]>([])
const error = ref('')
function reset() {
  matches.value = []
  error.value = ''
  selected.value = ''
  submitted.value = false
}
function next() {
  reset()
  text.value = ''
  nextTick(() => input.value?.focus())
}
async function locate() {
  if (!text.value.trim() || props.busy) return
  reset()
  try {
    matches.value = await props.lookup(text.value, key.value)
    emit('found',matches.value)
    submitted.value = true
    selected.value = matches.value.length===1 ? matches.value[0].id : ''
  } catch (e) { error.value = (e as Error).message }
  await nextTick()
  input.value?.select()
}
onMounted(next)
</script>

<template>
  <section class="rule">
    <form class="row-line" @submit.prevent="locate">
      <label>匹配字段<select v-model="key" @change="next">
        <option v-for="f in fields" :key="f.id" :value="f.id">{{ f.label }}</option>
      </select></label>
      <label>扫码内容<input ref="input" v-model="text" autocomplete="off" placeholder="扫码枪输入或键入后回车" @input="reset"></label>
      <button type="submit" :disabled="!text.trim()">定位记录</button>
      <button type="button" @click="next">下一条</button>
    </form>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <p v-else-if="submitted && !matches.length" role="alert" class="error">没有完全匹配的可见记录，请核对字段和条码。</p>
    <label v-if="matches.length>1">有 {{ matches.length }} 条匹配，请核对后选择
      <select v-model="selected"><option value="">请选择记录</option>
        <option v-for="r in matches" :key="r.id" :value="r.id">{{ fields.map(f=>r.values[f.id]).filter(Boolean).join(' · ') }} · {{ r.state }} · {{ r.id.slice(0,8) }}</option>
      </select>
    </label>
    <p v-if="selected" role="status">已定位。请核对下方记录，再手动办理。</p>
    <p v-else-if="!submitted">在本模块全部可见记录中精确匹配，不会自动执行动作。</p>
  </section>
</template>
