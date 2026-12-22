<script setup lang="ts">
import { ref } from 'vue'
import { Tools } from '@element-plus/icons-vue'
import { api } from './platform'

interface Entry { key: string; value: string; updatedBy: string | null; updatedAt: string | null }
const dialog = ref<HTMLDialogElement>()
const entries = ref<Entry[]>([])
const newKey = ref('')
const newValue = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')

async function run(task: () => Promise<Entry[]>) {
  if (busy.value) return
  busy.value = true
  message.value = error.value = ''
  try {
    entries.value = await task()
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}

function open() {
  message.value = error.value = ''
  entries.value = []
  dialog.value?.showModal()
  run(() => api<Entry[]>('settings'))
}

function save(entry: Entry) {
  run(async () => {
    const result = await api<Entry[]>('settings', { key: entry.key, value: entry.value })
    message.value = `已保存 ${entry.key}。`
    return result
  })
}

function remove(entry: Entry) {
  if (!window.confirm(`确认删除设置项 ${entry.key}？`)) return
  run(async () => {
    const result = await api<Entry[]>('settings/delete', { key: entry.key })
    message.value = `已删除 ${entry.key}。`
    return result
  })
}

function add() {
  const key = newKey.value.trim()
  if (!key) return
  run(async () => {
    const result = await api<Entry[]>('settings', { key, value: newValue.value })
    message.value = `已添加 ${key}。`
    newKey.value = ''
    newValue.value = ''
    return result
  })
}
</script>

<template>
  <button class="link" @click="open"><Tools />系统设置</button>
  <dialog ref="dialog" @cancel="busy && $event.preventDefault()" @close="entries=[]; message=''; error=''">
    <h2>系统设置</h2>
    <p>统一维护 <code>nf_setting</code> 键值配置。模型配置对应 <code>model.endpoint</code>、<code>model.name</code>、<code>model.api_key</code>，保存后立即生效。API Key 以明文保存，仅管理员可查看。</p>
    <div v-if="entries.length" class="member-list">
      <div v-for="entry in entries" :key="entry.key" class="rule">
        <b>{{ entry.key }}</b>
        <div class="grid">
          <label>值<input v-model="entry.value" maxlength="10000"></label>
        </div>
        <p v-if="entry.updatedBy || entry.updatedAt">{{ entry.updatedBy || '系统' }} · {{ entry.updatedAt || '' }}</p>
        <div class="actions">
          <button type="button" :disabled="busy" @click="save(entry)">保存</button>
          <button type="button" :disabled="busy" @click="remove(entry)">删除</button>
        </div>
      </div>
    </div>
    <p v-else-if="!busy">暂无设置项。</p>
    <h3>新增设置项</h3>
    <div class="grid">
      <label>键<input v-model.trim="newKey" maxlength="100" placeholder="例如 feature.flag"></label>
      <label>值<input v-model="newValue" maxlength="10000" placeholder="设置值"></label>
    </div>
    <p v-if="busy" role="status">正在处理…</p>
    <p v-if="message" role="status">{{ message }}</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div class="actions">
      <button type="button" :disabled="busy" @click="dialog?.close()">关闭</button>
      <button type="button" :disabled="busy || !newKey" @click="add">添加</button>
    </div>
  </dialog>
</template>
