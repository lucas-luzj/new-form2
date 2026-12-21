<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { api, type ReleaseReview } from './platform'
import ReleaseReport from './ReleaseReport.vue'

interface Assignment { application: string; author: string; reason: string; expires: string; report: ReleaseReview }
const items = ref<Assignment[]>([])
const notes = ref<Record<string, string>>({})
const busy = ref(false)
const error = ref('')
async function load(id?: string, approved?: boolean) {
  busy.value = true
  error.value = ''
  try {
    items.value = id ? await api(`release-signoffs/${id}`, { approved, note: notes.value[id] })
      : await api('release-signoffs')
    if (id) delete notes.value[id]
  } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
onMounted(() => load())
</script>

<template>
  <section class="shelf">
    <div class="row-line">
      <h2>发布复核 <small>{{ items.length }}</small></h2>
      <button class="link" :disabled="busy" @click="load()">刷新复核</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <details v-for="item in items" :key="item.report.id" class="card">
      <summary>{{ item.application }} · v{{ item.report.active+1 }} · {{ item.author }} 发起 · {{ item.expires.slice(0,19) }} 前有效</summary>
      <p>发布原因：{{ item.reason }}</p>
      <ReleaseReport :report="item.report" />
      <label>复核意见<textarea v-model="notes[item.report.id]" maxlength="500"></textarea></label>
      <p>同意后仍需管理员发布。退回后本次候选不可发布。</p>
      <div class="actions">
        <button :disabled="busy || !notes[item.report.id]?.trim()" @click="load(item.report.id,false)">退回修改</button>
        <button class="primary" :disabled="busy || !notes[item.report.id]?.trim()" @click="load(item.report.id,true)">同意发布</button>
      </div>
    </details>
  </section>
</template>
