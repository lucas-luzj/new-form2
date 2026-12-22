<script setup lang="ts">
import { computed, ref } from 'vue'
import { Setting } from '@element-plus/icons-vue'
import { api } from './platform'

interface Status {
  endpoint: string; name: string; configured: boolean; temporary: boolean; persisted: boolean; message: string | null
}
const dialog = ref<HTMLDialogElement>()
const status = ref<Status>()
const endpoint = ref('')
const name = ref('')
const key = ref('')
const busy = ref(false)
const message = ref('')
const error = ref('')

const canReuseKey = computed(() => !!status.value?.persisted
  && status.value.endpoint === endpoint.value.trim()
  && status.value.name === name.value.trim())
const needsKey = computed(() => !canReuseKey.value
  && !/^http:\/\/(127\.0\.0\.1|localhost|\[::1\])(:\d+)?\//.test(endpoint.value.trim()))

async function update(action: 'read' | 'test' | 'save' | 'restore') {
  if (busy.value) return
  busy.value = true
  message.value = error.value = ''
  if (action === 'read') {
    status.value = undefined
    dialog.value?.showModal()
  }
  try {
    let result: Status
    if (action === 'read') {
      result = await api<Status>('model-settings')
    } else if (action === 'test') {
      result = await api<Status>('model-settings/test', {})
    } else if (action === 'restore') {
      result = await api<Status>('model-settings/restore', {})
    } else {
      result = await api<Status>('model-settings', { endpoint: endpoint.value, name: name.value, key: key.value })
    }
    status.value = result
    if (action !== 'test') {
      endpoint.value = result.endpoint
      name.value = result.name
    }
    if (action === 'restore') message.value = '已清除保存的模型配置，恢复启动配置。'
    if (action === 'test') message.value = '当前模型连接正常，已返回指定的 JSON。'
    if (action === 'save') message.value = `已测试并保存 ${result.name}，重启后继续生效。`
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
  <dialog ref="dialog" @cancel="busy && $event.preventDefault()" @close="key=''; status=undefined; message=''; error=''">
    <h2>模型设置</h2>
    <form @submit.prevent="update('save')" autocomplete="off">
      <fieldset v-if="status" :disabled="busy">
        <div class="rule">
          <b>当前模型：{{ status.configured ? status.name : '未配置' }}</b>
          <p v-if="status.message" class="error" role="alert">{{ status.message }}</p>
          <p v-else-if="status.persisted">已保存到系统设置，服务重启后继续生效。</p>
          <p v-else-if="status.temporary">使用服务端环境变量启动配置。</p>
          <p v-else>尚未配置模型，填写下方信息测试并保存后即可使用 AI 起草。</p>
          <div class="actions">
            <button v-if="status.configured" type="button" @click="update('test')">测试当前连接</button>
            <button v-if="status.persisted || status.temporary" type="button" @click="update('restore')">恢复默认配置</button>
          </div>
        </div>
        <h3>OpenAI 兼容接口</h3>
        <p>配置保存在系统设置表，键为 <code>model.endpoint</code>、<code>model.name</code>、<code>model.api_key</code>，也可在“系统设置”中查看和维护。</p>
        <div class="grid">
          <label>接口地址<input v-model.trim="endpoint" required maxlength="300" placeholder="https://api.deepseek.com/chat/completions"></label>
          <label>模型名称<input v-model.trim="name" required maxlength="100" placeholder="deepseek-flash"></label>
          <label>API Key
            <input v-model.trim="key" type="password" maxlength="512" autocomplete="new-password" spellcheck="false"
              :required="needsKey" :placeholder="canReuseKey ? '留空继续使用已保存的密钥' : (needsKey ? '输入 API Key' : '本机接口可留空')">
          </label>
        </div>
        <p>测试会发送一条固定的 JSON 请求，可能产生少量费用。测试通过后才会保存并切换模型。</p>
      </fieldset>
      <p v-if="busy" role="status">正在处理…</p>
      <p v-if="message" role="status">{{ message }}</p>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div class="actions">
        <button type="button" :disabled="busy" @click="dialog?.close()">关闭</button>
        <button v-if="status" class="primary" :disabled="busy || !name || !endpoint || (!key && needsKey)">测试并启用</button>
      </div>
    </form>
  </dialog>
</template>
