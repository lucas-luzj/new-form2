<script setup lang="ts">
import { computed, ref } from 'vue'
import { api, type Application, type Module } from './platform'

const props = defineProps<{ app: Application; module: Module }>()
const dialog = ref<HTMLDialogElement>()
const state = ref('')
const role = ref('')
const values = ref<Record<string, string>>({})
const result = ref<{ published: string[]; draft: string[] }>()
const error = ref('')
const busy = ref(false)
const fields = computed(() => props.module.fields.filter(f => !f.target && !f.formula && !f.dateSpan && !f.decision && f.type !== 'FILE' && (f.type!=='DETAIL' || f.total)))
function open() {
  if (!props.module.states.includes(state.value)) state.value = props.module.states[0]
  result.value = undefined
  error.value = ''
  dialog.value?.showModal()
}
async function compare() {
  busy.value = true
  error.value = ''
  result.value = undefined
  try {
    result.value = await api('compare', {
      app: props.app.id, active: props.app.active, definition: props.app.definition, module: props.module.id,
      state: state.value, role: role.value, values: values.value,
    })
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <button @click="open">规则试算</button>
  <dialog ref="dialog" class="wide" @cancel="busy && $event.preventDefault()">
    <h2>{{ module.name }} · 规则试算</h2>
    <p>使用假设数据比较动作和审批条件。不写入业务数据，不检查实际人员、余额或关联记录。</p>
    <form @submit.prevent="compare" @input="result=undefined">
      <fieldset :disabled="busy" class="grid">
        <label>起始状态<select v-model="state"><option v-for="s in module.states" :key="s">{{ s }}</option></select></label>
        <label>试算岗位<input v-model.trim="role" placeholder="留空为管理员" maxlength="40"></label>
        <label v-for="f in fields" :key="f.id">{{ f.label }}{{ f.total ? '合计' : '' }}{{ f.required ? ' *' : '' }}
          <select v-if="f.type==='CHOICE' || f.type==='STATE'" v-model="values[f.id]"><option value="">{{ f.type==='STATE' ? `默认：${f.options[0]}` : '请选择' }}</option>
            <option v-for="option in f.options" :key="option">{{ option }}</option>
          </select>
          <input v-else v-model="values[f.id]" :type="f.type==='DATE'?'date':'text'">
        </label>
      </fieldset>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div v-if="result" class="grid" aria-live="polite">
        <div class="rule"><b>已发布{{ app.active ? ` v${app.active}` : '' }}</b>
          <p v-for="(line,i) in result.published" :key="i">{{ line }}</p>
        </div>
        <div class="rule"><b>当前草稿</b>
          <p v-for="(line,i) in result.draft" :key="i" :class="{notice:!result.published.includes(line)}">{{ line }}</p>
        </div>
      </div>
      <div class="actions">
        <button type="button" :disabled="busy" @click="dialog?.close()">返回设计</button>
        <button class="primary" :disabled="busy">开始试算</button>
      </div>
    </form>
  </dialog>
</template>
