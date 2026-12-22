<script setup lang="ts">
import { ref } from 'vue'
import { api } from './platform'

const labels = {
  LOGIN: '登录', LOGOUT: '退出登录', SWITCH: '切换身份', CSV: '发起导出', PRINT: '发起打印',
  MEMBER: '新建成员', GRANT: '添加身份', REVOKE: '撤销身份', DELEGATE: '保存委托', UNDELEGATE: '撤销委托',
  DRAFT: '保存草稿', INSTALL: '安装应用包', REVIEW: '审阅发布', REQUEST: '发送复核', SIGNOFF: '发布复核',
  CANCEL: '取消审阅', RELEASE: '激活版本', MODEL: '模型提议', DELETE: '删除应用',
}
interface Event {
  seq: number; time: string; login: string; department: string; role: string
  event: keyof typeof labels; resource: string | null; release: number | null; selection: string | null; count: number | null
  address: string | null; device: string | null; detail: string | null; trace: string | null
}
const dialog = ref<HTMLDialogElement>()
const entries = ref<Event[]>([])
const busy = ref(false)
const error = ref('')
const more = ref(false)
const filters = ref({ login: '', record: '', start: '', end: '', trace: '' })
let applied = ''
function open() {
  dialog.value?.showModal()
  traceEvents('')
}
function traceEvents(trace: string) {
  filters.value = { login: '', record: '', start: '', end: '', trace }
  load()
}
async function load(append = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  if (!append) {
    entries.value = []
    more.value = false
  }
  try {
    if (!append) {
      const { login, record, start, end, trace } = filters.value
      const query = new URLSearchParams()
      if (login.trim()) query.set('login', login.trim())
      if (record.trim()) query.set('record', record.trim())
      if (trace.trim()) query.set('trace', trace.trim())
      if (start) query.set('start', new Date(start).toISOString())
      if (end) query.set('end', new Date(end).toISOString())
      applied = query.toString()
    }
    const query = new URLSearchParams(applied)
    if (append) query.set('before', String(entries.value.at(-1)?.seq))
    const page = await api<Event[]>(`access-audit?${query}`)
    entries.value.push(...page)
    more.value = page.length === 50
  } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
</script>

<template>
  <button :disabled="busy" @click="open">访问审计</button>
  <dialog ref="dialog" class="wide">
    <h2>访问审计</h2>
    <p>导出和打印记录的是平台允许发起的请求，不代表文件已保存或打印完成。</p>
    <form @submit.prevent="load()">
      <fieldset class="grid" :disabled="busy">
        <label>审计账号（操作人）<input v-model="filters.login" maxlength="40" placeholder="完整账号"></label>
        <label>记录 UUID<input v-model="filters.record" pattern="[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"></label>
        <label>追踪号<input v-model="filters.trace" pattern="[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"></label>
        <label>开始时间<input v-model="filters.start" type="datetime-local"></label>
        <label>结束时间（不含）<input v-model="filters.end" type="datetime-local"></label>
        <button>查询审计</button>
        <button type="button" @click="traceEvents('')">清除条件</button>
      </fieldset>
    </form>
    <p v-for="item in entries" :key="item.seq" class="row-line">
      <small>{{ new Date(item.time).toLocaleString() }}</small>
      <span>{{ item.login }} · {{ item.department }} · {{ item.role }}</span>
      <b>{{ labels[item.event] }}</b>
      <span v-if="item.detail">{{ item.detail }}</span>
      <button v-if="item.trace" class="link" :disabled="busy" @click="traceEvents(item.trace)">追踪 {{ item.trace }}</button>
      <span v-if="item.address">{{ item.address }} · {{ item.device }}</span>
      <span v-if="item.resource">{{ item.resource }} v{{ item.release }} · {{ item.selection }} · {{ item.count }} 条</span>
    </p>
    <p v-if="busy">正在读取…</p>
    <p v-else-if="error" role="alert" class="error">{{ error }}</p>
    <p v-else-if="!entries.length">暂无记录</p>
    <div class="actions">
      <button v-if="more" :disabled="busy" @click="load(true)">更早记录</button>
      <button @click="dialog?.close()">关闭</button>
    </div>
  </dialog>
</template>
