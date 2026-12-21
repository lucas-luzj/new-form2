<script setup lang="ts">
import { ref } from 'vue'
import { api, type Application, type Scenario } from './platform'

const props = defineProps<{ app: Application }>()
const dialog = ref<HTMLDialogElement>()
const cases = ref<Scenario[]>([])
const id = ref('')
const busy = ref(false)
const error = ref('')
const result = ref<{ draft: string[]; published: string[] }>()
async function open() {
  dialog.value?.showModal()
  busy.value = true
  result.value = undefined
  error.value = ''
  cases.value = []
  try {
    cases.value = await api<Scenario[]>(`scenarios/${props.app.id}`)
    id.value = cases.value[0]?.id ?? ''
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
async function compare() {
  busy.value = true
  error.value = ''
  result.value = undefined
  try {
    result.value = await api(`scenarios/${id.value}/compare`, {
      app: props.app.id, active: props.app.active, definition: props.app.definition,
    })
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <button @click="open">案例回放</button>
  <dialog class="wide" ref="dialog" @cancel="busy && $event.preventDefault()">
    <h2>案例回放 · {{ app.definition.name }}</h2>
    <p>在独立空库中重做录制步骤，分别与录制时的结果对照。仅检查已记录的路径，未覆盖的业务不会自动判为正确。</p>
    <label v-if="cases.length">选择案例<select v-model="id" :disabled="busy" @change="result=undefined">
      <option v-for="c in cases" :key="c.id" :value="c.id">{{ c.title }} · {{ c.steps }} 步</option>
    </select></label>
    <p v-else-if="!busy && !error">请先在「发布前彩排 → 模拟时间与案例」中保存案例。</p>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <div class="grid" v-if="result">
      <div class="rule"><b>已发布{{ app.active ? ` v${app.active}` : '' }}</b>
        <p v-for="(line,i) in result.published" :key="i">{{ line }}</p>
      </div>
      <div class="rule"><b>当前草稿</b>
        <p v-for="(line,i) in result.draft" :key="i">{{ line }}</p>
      </div>
    </div>
    <div class="actions">
      <button :disabled="busy" @click="dialog?.close()">返回设计</button>
      <button :disabled="busy || !id" class="primary" @click="compare">{{ busy ? '处理中…' : '运行并对比' }}</button>
    </div>
  </dialog>
</template>
