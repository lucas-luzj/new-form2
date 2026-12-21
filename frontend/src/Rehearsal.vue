<script setup lang="ts">
import { ref } from 'vue'
import { api, type Sandbox } from './platform'
import Runtime from './Runtime.vue'

const props = defineProps<{ initial: Sandbox }>()
const emit = defineEmits<{ close: [] }>()
const session = ref(props.initial)
const root = `rehearsals/${props.initial.id}`
const error = ref('')
const busy = ref(false)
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
    <p>仅使用虚构数据。模拟账号、业务记录和附件与正式库隔离，退出或两小时到期后清除。通知仅登记，不投递。定时任务不运行。</p>
    <fieldset class="row-line" :disabled="busy">
      <label>彩排身份<select :value="session.actor.id" @change="switchTo(($event.target as HTMLSelectElement).value)">
        <option v-for="m in session.members" :key="m.id" :value="m.id">{{ m.login }} · {{ m.department }} · {{ m.role }}</option>
      </select></label>
      <button @click="switchTo(session.actor.id)">刷新模拟通知数 · {{ session.messages }}</button>
      <button @click="close">结束彩排</button>
    </fieldset>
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
  <Runtime v-if="session.app" :key="session.actor.id" :app="session.app" :user="session.actor"
    :sandbox="session.id" @close="close" />
  <p v-else class="empty">此模拟身份没有查看任何模块的权限。</p>
</template>
