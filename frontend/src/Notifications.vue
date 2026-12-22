<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { Bell, Refresh } from '@element-plus/icons-vue'
import { api, type Application, type Todo } from './platform'

interface Notice { id: string; app: string; module: string; record: string; subject: string; time: string }
interface Failure { id: string; subject: string; login: string; attempts: number; error: string; time: string }
interface Health { failed: number; overdue: number; suspended: number; expired: number }
const props = defineProps<{ apps: Application[]; admin: boolean }>()
const emit = defineEmits<{ open: [focus: Todo] }>()
const notices = ref<Notice[]>([])
const failures = ref<Failure[]>([])
const health = ref<Health>()
const busy = ref(false)
const error = ref('')
function moduleName(n: Notice) {
  return props.apps.find(a => a.id === n.app)?.definition.modules.find(m => m.id === n.module)?.name
}
async function update(action?: 'read' | 'retry', id?: string) {
  busy.value = true
  error.value = ''
  try {
    if (action === 'read') notices.value = await api(`notices/${id}/read`, {})
    else if (action === 'retry') failures.value = await api(`notices/${id}/retry`, {})
    else notices.value = await api('notices')
    if (props.admin && action !== 'read') {
      health.value = undefined
      if (!action) failures.value = await api('notices/failed')
      health.value = await api('notices/health')
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
onMounted(() => update())
</script>

<template>
  <section class="shelf">
    <div class="row-line">
      <h2><Bell />未读通知 <small>{{ notices.length === 100 ? '100+' : notices.length }}</small></h2>
      <button class="link" :disabled="busy" @click="update()"><Refresh />刷新通知</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="admin && health" :class="{ notice: health.failed || health.overdue || health.suspended || health.expired }">
      运行概况 · 通知失败 {{ health.failed }} · 逾期未投递（超过 1 分钟）{{ health.overdue }}
      · 审批挂起 {{ health.suspended }} · 超时未挂起（超过 2 分钟）{{ health.expired }}
    </p>
    <div v-if="failures.length" class="card">
      <h3>通知投递失败</h3>
      <div v-for="f in failures" :key="f.id" class="row-line">
        <span>{{ f.subject }} · {{ f.login }} · {{ f.attempts }} 次失败 · {{ f.error }} · {{ f.time.slice(0,19) }}</span>
        <button :disabled="busy" @click="update('retry', f.id)">重新投递</button>
      </div>
    </div>
    <div v-if="notices.length" class="card">
      <div v-for="n in notices" :key="n.id" class="row-line">
        <button class="link" :disabled="busy || !moduleName(n)"
          @click="emit('open', { app:n.app, module:n.module, record:n.record, title:n.subject, due:null })">
          {{ n.subject }} · {{ apps.find(a=>a.id===n.app)?.definition.name }} / {{ moduleName(n) }} · {{ n.record.slice(0,8) }}
        </button>
        <small>{{ n.time.slice(0,19) }}</small>
        <button :disabled="busy" @click="update('read', n.id)">标为已读</button>
      </div>
    </div>
  </section>
</template>
