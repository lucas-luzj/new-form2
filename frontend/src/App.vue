<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElInputNumber } from 'element-plus'
import { ArrowRight, Box, CircleCheck, DataAnalysis, Download, MagicStick, Operation, Upload, Warning } from '@element-plus/icons-vue'
import { examples, request, sample, type BorrowSpec, type Preview } from './studio'

const spec = ref<BorrowSpec>({ ...sample })
const preview = ref<Preview>()
const error = ref('')
const loadError = ref('')
const loading = ref(false)
const source = ref('样品借还')
const modelReady = ref(false)
const modelError = ref('')
const prompt = ref('')
const assistant = ref<HTMLDialogElement>()
const fileInput = ref<HTMLInputElement>()
const changed = computed(() => preview.value?.cases.filter(row => row.baseline !== row.candidate).length ?? 0)
const sameCalendar = computed(() => spec.value.dayUnit === 'NATURAL' && spec.value.includeStart === false)

request<{ modelConfigured: boolean }>('status')
  .then(status => { modelReady.value = status.modelConfigured })
  .catch(e => { modelError.value = e.message })

watch(spec, (draft, _, onCleanup) => {
  const controller = new AbortController()
  preview.value = undefined
  error.value = ''
  const timer = window.setTimeout(async () => {
    try {
      const result = await request<Preview>('preview', JSON.stringify(draft), controller.signal)
      if (!controller.signal.aborted) preview.value = result
    } catch (e) {
      if (!controller.signal.aborted) error.value = e instanceof Error ? e.message : '预演失败'
    }
  }, 180)
  onCleanup(() => {
    window.clearTimeout(timer)
    controller.abort()
  })
}, { deep: true, immediate: true })

function useExample(example: typeof examples[number]) {
  spec.value = { ...example.spec }
  source.value = example.title
  loadError.value = ''
}

async function loadDraft(file?: File) {
  loading.value = true
  loadError.value = ''
  try {
    if (file && file.size > 32_768) throw new Error('借还定义文件不能超过 32 KB。')
    const result = file
      ? await request<Preview>('preview', await file.text())
      : await request<Preview>('generate', JSON.stringify({ text: prompt.value }))
    spec.value = result.spec
    source.value = file ? '导入草稿' : 'AI 提议'
    assistant.value?.close()
  } catch (e) {
    loadError.value = e instanceof Error ? e.message : '读取草稿失败'
  } finally {
    loading.value = false
    if (fileInput.value) fileInput.value.value = ''
  }
}

function download() {
  const url = URL.createObjectURL(new Blob([JSON.stringify(spec.value, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `${spec.value.name || '借还草稿'}.json`
  link.click()
  URL.revokeObjectURL(url)
}
</script>

<template>
  <header>
    <div class="wrap bar">
      <div class="brand"><span class="logo"><i></i><i></i><i></i></span>NewForm</div>
      <span class="breadcrumb"><ArrowRight /> <a href="/">返回应用中心</a></span>
      <div class="actions">
        <input ref="fileInput" type="file" accept=".json" hidden
          @change="fileInput?.files?.[0] && loadDraft(fileInput.files[0])" />
        <button :disabled="loading" @click="fileInput?.click()"><Upload />导入</button>
        <button class="primary" :disabled="!preview || loading" @click="download"><Download />导出草稿</button>
      </div>
    </div>
  </header>
  <main class="wrap">
    <div class="heading">
      <div>
        <h1>借还规则设计 <span class="badge">草稿</span></h1>
        <p>调整业务参数，对照原规则查看延期处理结果。草稿仅保留在当前页面。</p>
      </div>
      <button class="ai" :disabled="loading" @click="loadError = ''; assistant?.showModal()">
        <MagicStick /> AI 起草
      </button>
    </div>
    <p v-if="loadError && !assistant?.open" class="error" role="alert">{{ loadError }}</p>
    <div class="workspace">
      <section class="card editor">
        <div class="card-title"><h2><Operation />业务参数</h2><small>借还模式 · v1</small></div>
        <fieldset :disabled="loading">
          <div class="examples" aria-label="载入示例">
            <button v-for="example in examples" :key="example.title" :aria-pressed="source === example.title"
              @click="useExample(example)">{{ example.title }}</button>
          </div>
          <div class="grid">
            <label class="full">应用名称<input :value="spec.name" placeholder="待确认" maxlength="40"
              @input="spec.name = ($event.target as HTMLInputElement).value.trim() || null" /></label>
            <label>借用方<input :value="spec.borrower" placeholder="待确认" maxlength="40"
              @input="spec.borrower = ($event.target as HTMLInputElement).value.trim() || null" /></label>
            <label>借用物品<input :value="spec.item" placeholder="待确认" maxlength="40"
              @input="spec.item = ($event.target as HTMLInputElement).value.trim() || null" /></label>
          </div>
          <h3><Box />归还与转购</h3>
          <div class="grid">
            <label>归还方式<select v-model="spec.partialReturn">
              <option :value="null">待确认</option><option :value="true">可分批归还</option><option :value="false">一次归还</option>
            </select></label>
            <label>归还去向<select v-model="spec.returnTo">
              <option :value="null">待确认</option><option value="INSPECTION">进入待检</option><option value="AVAILABLE">直接可用</option>
            </select></label>
            <label class="full">转购规则<select v-model="spec.purchase">
              <option :value="null">待确认</option><option :value="true">允许转购</option><option :value="false">禁止转购</option>
            </select></label>
          </div>
          <h3><Operation />延期审批</h3>
          <div class="grid">
            <label>首次免批天数
              <ElInputNumber v-model="spec.freeDays" :min="0" :max="365" step-strictly
                :value-on-clear="null" placeholder="待确认" aria-label="首次免批天数" />
            </label>
            <label>审批岗位<input :value="spec.approver" maxlength="40" placeholder="待确认"
              @input="spec.approver = ($event.target as HTMLInputElement).value.trim() || null" /></label>
            <label>计时口径<select v-model="spec.dayUnit">
              <option :value="null">待确认</option><option value="NATURAL">自然日</option><option value="WORKING">工作日</option>
            </select></label>
            <label>起算方式<select v-model="spec.includeStart">
              <option :value="null">待确认</option><option :value="false">不含申请当天</option><option :value="true">含申请当天</option>
            </select></label>
            <label class="full">再次延期<select v-model="spec.repeatRoute">
              <option :value="null">待确认</option><option value="REVIEW">必须审批</option><option value="SAME_LIMIT">沿用首次额度</option>
            </select></label>
          </div>
        </fieldset>
      </section>
      <aside aria-live="polite">
        <div class="summary">
          <div class="card-title"><h2>规则说明</h2><span>{{ source }} · 未发布</span></div>
          <p>{{ error || preview?.summary || '正在检查定义…' }}</p>
        </div>
        <section v-if="preview?.questions.length" class="card questions">
          <h2><Warning />待确认 · {{ preview.questions.length }}</h2>
          <p v-for="q in preview.questions" :key="q.field"><small>{{ q.code }}</small>{{ q.message }}</p>
        </section>
        <section v-else-if="preview" class="card results">
          <div class="card-title"><h2><DataAnalysis />延期预演</h2><span class="ready"><CircleCheck />定义完整</span></div>
          <p>基准 R1：首次 7 天内免批，再次延期须主管审批。</p>
          <div class="metric">
            <b>{{ preview.cases.length }}</b> 个案例 <i></i>
            <b>{{ changed }}</b> 项变化 <i></i>
            <b>{{ preview.cases.length - changed }}</b> 项不变
          </div>
          <table>
            <thead><tr><th>延期场景</th><th>基准 R1</th><th>当前草稿</th></tr></thead>
            <tbody>
              <tr v-for="row in preview.cases" :key="`${row.first}-${row.days}`" :class="{ changed: row.baseline !== row.candidate }">
                <td>{{ row.first ? '首次' : '再次' }} {{ row.days }} 天</td>
                <td>{{ row.baseline }}</td>
                <td><span>{{ row.candidate }}</span><small v-if="row.baseline !== row.candidate">变化</small></td>
              </tr>
            </tbody>
          </table>
          <p class="note">{{ sameCalendar ? '按已计算的延期天数预演，不会发起真实审批。' : '与基准的计时口径不同。仅比较相同天数，不代表相同日期区间。' }}</p>
        </section>
        <button v-if="error" @click="spec = { ...spec }">重新检查</button>
        <p v-if="source === 'AI 提议'" class="note">模型生成的内容尚未确认，请逐项核对原始需求。</p>
      </aside>
    </div>
  </main>
  <dialog ref="assistant" aria-labelledby="assistant-title" @cancel="loading && $event.preventDefault()">
    <h2 id="assistant-title"><MagicStick />从业务说明起草</h2>
    <p v-if="!modelReady">{{ modelError || '尚未配置模型。请在后端设置 STUDIO_MODEL_URL 和 STUDIO_MODEL_NAME 后重启服务，或关闭此窗口手动编辑。' }}</p>
    <template v-else>
      <p>只使用虚构资料。生成时将说明发给配置的模型，成功后替换当前草稿，请先导出需要保留的内容。</p>
      <textarea v-model="prompt" aria-label="业务说明" maxlength="4000" placeholder="例如：客户借用灯具，可以分批归还，退回后待检……"></textarea>
      <p v-if="loadError" class="error" role="alert">{{ loadError }}</p>
    </template>
    <div class="actions">
      <button :disabled="loading" @click="assistant?.close(); loadError = ''">关闭</button>
      <button v-if="modelReady" class="primary" :disabled="loading || !prompt.trim()" @click="loadDraft()">
        {{ loading ? '起草中…' : '生成草稿' }}
      </button>
    </div>
  </dialog>
</template>
