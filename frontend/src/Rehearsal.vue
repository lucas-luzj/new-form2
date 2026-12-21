<script setup lang="ts">
import { ref } from 'vue'
import { api, type Sandbox, type Scenario } from './platform'
import Runtime from './Runtime.vue'

const props = defineProps<{ initial: Sandbox; appId: string | null }>()
const emit = defineEmits<{ close: [] }>()
const session = ref(props.initial)
const root = `rehearsals/${props.initial.id}`
const error = ref('')
const busy = ref(false)
const hours = ref(24)
const title = ref('')
const summary = ref('')
async function advance() {
  busy.value = true
  error.value = summary.value = ''
  try {
    session.value = await api<Sandbox>(`${root}/${session.value.actor.id}/advance`, { hours: hours.value, from: session.value.clock })
    summary.value = `本次快进回收 ${session.value.recycled} 条记录。`
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
async function save() {
  busy.value = true
  error.value = summary.value = ''
  try {
    const saved = await api<Scenario>(`${root}/scenarios`, { app: props.appId, title: title.value })
    summary.value = `已保存「${saved.title}」共 ${saved.steps} 步，可返回设计器回放。`
    title.value = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
const member = ref({ login: '', department: '模拟部门', role: '' })
async function switchTo(actor?: string) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    session.value = actor ? await api<Sandbox>(`${root}/${actor}`)
      : await api<Sandbox>(`${root}/members`, member.value)
    member.value.login = member.value.role = ''
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
async function close() {
  if (busy.value || !confirm('结束彩排并清除本次模拟成员、附件和全部业务记录？草稿将保留。')) return
  busy.value = true
  try {
    await api(`${root}/close`, {})
    emit('close')
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <section class="notice">
    <h2>隔离彩排 · 未发布</h2>
    <p>仅使用虚构数据。结束或两小时到期后清除临时空间，已保存案例保留。通知仅登记，不投递。快进只触发模拟领取回收。</p>
    <fieldset class="row-line" :disabled="busy">
      <label>彩排身份<select :value="session.actor.id" @change="switchTo(($event.target as HTMLSelectElement).value)">
        <option v-for="m in session.members" :key="m.id" :value="m.id">{{ m.login }} · {{ m.department }} · {{ m.role }}</option>
      </select></label>
      <button @click="switchTo(session.actor.id)">刷新模拟通知数 · {{ session.messages }}</button>
      <button @click="close">结束彩排</button>
    </fieldset>
    <details>
      <summary>模拟时间与案例 · {{ new Date(session.clock).toLocaleString() }}</summary>
      <fieldset class="row-line" :disabled="busy">
        <label>快进小时数<input v-model.number="hours" type="number" min="1" max="8784"></label>
        <button @click="advance">快进并执行回收</button>
      </fieldset>
      <template v-if="appId">
        <p>将本次模拟成员、成功的操作、数据和快进步骤保存为独立预期。最多 200 步，不含上传附件。更换名称可另存新案例。</p>
        <fieldset class="row-line" :disabled="busy">
          <label>案例名称<input v-model.trim="title" maxlength="40"></label>
          <button :disabled="!title" @click="save">保存为案例</button>
        </fieldset>
      </template>
      <p v-else>需要保存案例时，请先返回设计器保存应用草稿，再开始彩排。</p>
      <p v-if="summary" role="status">{{ summary }}</p>
    </details>
    <details>
      <summary>添加模拟成员</summary>
      <form class="row-line" @submit.prevent="switchTo()">
        <label>模拟姓名<input v-model.trim="member.login" required maxlength="40"></label>
        <label>模拟部门<input v-model.trim="member.department" required maxlength="40"></label>
        <label>模拟岗位<input v-model.trim="member.role" required maxlength="40"></label>
        <button :disabled="busy">添加并切换</button>
      </form>
    </details>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
  </section>
  <Runtime v-if="session.app" :key="session.actor.id+session.clock" :app="session.app" :user="session.actor"
    :sandbox="session.id" @close="close" />
  <p v-else class="empty">此模拟身份没有查看任何模块的权限。</p>
</template>
