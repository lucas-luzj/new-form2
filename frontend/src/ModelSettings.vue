<script setup lang="ts">
import { ref } from 'vue'
import { Setting } from '@element-plus/icons-vue'
import { api } from './platform'

interface Status { provider: string; name: string; configured: boolean; temporary: boolean }
const dialog = ref<HTMLDialogElement>()
const status = ref<Status>()
const name = ref('')
const key = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')

async function update(action: 'read' | 'test' | 'deepseek' | 'restore') {
  if (busy.value) return
  busy.value = true
  message.value = error.value = ''
  if (action === 'read') {
    status.value = undefined
    dialog.value?.showModal()
  }
  try {
    const request = action === 'deepseek' ? { name: name.value, key: key.value } : {}
    const result = action === 'read' ? await api<Status>('model-settings')
      : await api<Status>(`model-settings/${action}`, request)
    status.value = result
    if (action !== 'test') name.value = result.provider === 'DeepSeek' ? result.name : 'deepseek-flash'
    if (action === 'restore') message.value = '已恢复启动配置。'
    if (action === 'test') message.value = '当前模型连接正常，已返回指定的 JSON。'
    if (action === 'deepseek') message.value = `已连接并启用 ${result.name}。`
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    key.value = ''
    busy.value = false
  }
}
</script>

<template>
  <button class="link" @click="update('read')"><Setting />模型设置</button>
  <dialog ref="dialog" @cancel="busy && $event.preventDefault()" @close="key=''; status=undefined">
    <h2>模型设置</h2>
    <form @submit.prevent="update('deepseek')" autocomplete="off">
      <fieldset v-if="status" :disabled="busy">
        <div class="rule">
          <b>当前模型：{{ status.configured ? `${status.provider} · ${status.name}` : '未配置' }}</b>
          <p>{{ status.temporary ? '临时配置，服务重启后恢复启动配置。' : '使用服务端启动配置。' }}</p>
          <div class="actions">
            <button v-if="status.configured" type="button" @click="update('test')">测试当前连接</button>
            <button v-if="status.temporary" type="button" @click="update('restore')">恢复启动配置</button>
          </div>
        </div>
        <h3>接入 DeepSeek</h3>
        <p>服务端直连 api.deepseek.com。仅用于平台的 AI 起草和业务模式推荐。密钥仅保留在服务内存，不随应用导出。</p>
        <div class="grid">
          <label>模型名称<input v-model.trim="name" required maxlength="100" placeholder="deepseek-flash"></label>
          <label>API Key<input v-model.trim="key" type="password" required maxlength="512" autocomplete="new-password" spellcheck="false" placeholder="输入新的密钥"></label>
        </div>
        <p>测试会发送一条固定的 JSON 请求，可能产生少量费用。测试通过才切换模型。</p>
      </fieldset>
      <p v-if="busy" role="status">正在处理…</p>
      <p v-if="message" role="status">{{ message }}</p>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div class="actions">
        <button type="button" :disabled="busy" @click="dialog?.close()">关闭</button>
        <button v-if="status" class="primary" :disabled="busy || !name || !key">测试并启用</button>
      </div>
    </form>
  </dialog>
</template>
