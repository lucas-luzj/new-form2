<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { api, explain, type Action, type Definition, type Field, type Module, type Row, type User } from './platform'

type Recognition = {
  lang: string; processLocally: boolean
  onresult: (event: { results: ArrayLike<ArrayLike<{ transcript: string }>> }) => void
  onerror: (event: { error: string }) => void
  onend: () => void
  start(): void; abort(): void
}
type SpeechAPI = {
  new(): Recognition
  available?: (options: { langs: string[]; processLocally: boolean }) => Promise<string>
}
const local = window as Window & { SpeechRecognition?: SpeechAPI; webkitSpeechRecognition?: SpeechAPI }
const speech = local.SpeechRecognition ?? local.webkitSpeechRecognition
const props = defineProps<{ module: Module; definition: Definition; path: string; release: number; user: User; visits: boolean
  lookup: (text: string) => Promise<Row[]>; display: (f: Field, row: Row) => string }>()
const emit = defineEmits<{ completed: []; search: [value: string] }>()
const actions = computed(() => props.module.actions.filter(a=>a.aiExposed))
const fields = computed(() => props.module.fields.filter(f=>['TEXT','CHOICE','NUMBER','DATE'].includes(f.type)))
const dialog = ref<HTMLDialogElement>()
const input = ref('')
const error = ref('')
const busy = ref(false)
const listening = ref(false)
const selected = ref<string[]>([])
const matchedAction = ref<Action>()
const proposal = ref<{ id: string; expires: string; records: Row[]; action: Action }>()
const candidates = ref<Row[]>([])
interface VisitCard {
  id: string; expires: string
  proposal: {
    draft: { customer: string; contact: string; date: string; estimate: string; unit: string; promises: { task: string; due: string }[] }
    candidates: { id: string; label: string; revision: number }[]
  }
}
const visit = ref<VisitCard>()
const customer = ref('')
let recognition: Recognition | undefined
function stop() {
  const running = recognition
  recognition = undefined
  running?.abort()
  listening.value = false
}
onBeforeUnmount(stop)
function reset() {
  matchedAction.value = proposal.value = undefined
  visit.value = undefined
  customer.value = ''
  candidates.value = []
  error.value = ''
  selected.value = []
}
async function listen() {
  reset()
  if (!speech?.available) {
    error.value = '此浏览器不支持离线识别，请键入指令。'
    return
  }
  listening.value = true
  try {
    const mic = new speech()
    recognition = mic
    const status = await speech.available({ langs:['zh-CN'], processLocally:true })
    if (recognition !== mic) return
    if (status!=='available' || !('processLocally' in mic)) throw new Error('未找到本机中文语音包。请在浏览器中安装或改用键盘输入。')
    mic.processLocally = true
    mic.lang = 'zh-CN'
    mic.onresult = event => {
      if (recognition===mic) input.value = event.results[0][0].transcript
    }
    mic.onerror = event => {
      if (recognition===mic) error.value = `未能识别语音（${event.error}），请重试或改用键盘输入。`
    }
    mic.onend = () => {
      if (recognition===mic) { recognition=undefined; listening.value=false }
    }
    mic.start()
  } catch (e) {
    error.value = (e as Error).message
    stop()
  }
}
async function parse() {
  reset()
  const text = input.value.trim().replace(/[。.]$/, '')
  if (text.startsWith('查找') && text.slice(2).trim()) {
    const keyword = text.slice(2).trim()
    const relative = { 今天: 0, 明天: 1, 后天: 2, 大后天: 3, 昨天: -1, 前天: -2 }[keyword]
    if (relative !== undefined) {
      const day = new Date()
      day.setDate(day.getDate() + relative)
      emit('search', day.toLocaleDateString('sv-SE'))
    } else emit('search', keyword)
    dialog.value?.close()
    return
  }
  if (props.visits && !text.startsWith('对')) {
    busy.value = true
    try {
      visit.value = await api<VisitCard>(`${props.path}/visits?release=${props.release}`, { text })
      const matches = visit.value.proposal.candidates
      if (matches.length===1) customer.value = matches[0].id
    } catch (e) { error.value = (e as Error).message }
    finally { busy.value = false }
    return
  }
  const parts = /^对([^，。；,;\n]+?)[，, ]?执行([^，。；,;\n]+)$/.exec(text)
  const action = actions.value.find(a=>a.name===parts?.[2].trim())
  if (!parts || !action || /不|别|取消|不要|可能|也许|估计|大概|或者|执行.*执行/.test(text)) {
    error.value = '无法确定唯一、肯定且已开放的动作。请使用「对记录名称执行动作名」，或直接在列表操作。'
    return
  }
  const keyword = parts[1].trim()
  busy.value = true
  try {
    const records = await props.lookup(keyword)
    candidates.value = records.filter(r => r.actions.includes(action.name))
    matchedAction.value = action
    if (!candidates.value.length) error.value = '未找到完全匹配且允许执行该动作的记录，请核对名称、状态或刷新列表。'
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
async function review() {
  const records = candidates.value.filter(r=>selected.value.includes(r.id))
  if (!records.length || !matchedAction.value || busy.value) return
  error.value = ''
  busy.value = true
  try {
    proposal.value = await api(`${props.path}/proposal-batches`, {
      release: props.release,
      records: records.map(record => ({ record: record.id, revision: record.revision })),
      action: matchedAction.value.name,
    })
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
async function confirmProposal() {
  if (busy.value || (!proposal.value && !visit.value)) return
  busy.value = true
  error.value = ''
  try {
    if (visit.value) await api(`${props.path}/visits/${visit.value.id}/confirm`, { customer: customer.value })
    else if (proposal.value) await api(`${props.path}/proposal-batches/${proposal.value.id}/confirm`, {})
    dialog.value?.close()
    emit('completed')
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <button v-if="actions.length || visits" @click="dialog?.showModal()">办理助手</button>
  <dialog ref="dialog" class="wide" @cancel="busy && $event.preventDefault()" @close="stop(); reset(); input=''">
    <h2>办理助手 · {{ module.name }}</h2>
    <p>本机识别，不上传音频。语音只填入文字，不自动执行。可输入「查找关键词」。</p>
    <p v-if="actions.length">可输入「对记录名称执行动作名」。匹配当前模块全部可见记录。已开放：{{ actions.map(a=>a.name).join('、') }}。</p>
    <p v-if="visits">拜访示例：昨天见了甲公司的李经理，50 台只是估数，先别建商机。我答应周三给报价，周五寄样。星期按今天起最近一次计算。修改指令后重新解析。</p>
    <label>办理指令<input v-model="input" maxlength="400" :disabled="busy || listening" @input="reset" placeholder="例如：对一号机执行完工"></label>
    <div class="actions">
      <button :disabled="busy" @click="listening ? stop() : listen()">{{ listening ? '停止识别' : '本机语音输入' }}</button>
      <button :disabled="busy || listening || !input.trim()" @click="parse">解析指令</button>
    </div>
    <section class="rule" v-if="visit">
      <b>拜访确认卡 · {{ visit.proposal.draft.date }} · {{ visit.proposal.draft.contact }}</b>
      <label>选择客户（{{ visit.proposal.candidates.length }} 条）
        <select v-model="customer" :disabled="busy">
          <option value="" disabled>同名客户，请核对后选择</option>
          <option v-for="item in visit.proposal.candidates" :key="item.id" :value="item.id">
            {{ item.label }} · {{ item.id.slice(0,8) }} · 修订 {{ item.revision }}
          </option>
        </select>
      </label>
      <p>估计数量：{{ visit.proposal.draft.estimate }} {{ visit.proposal.draft.unit }}。不建商机或订单。</p>
      <p>承诺负责人：{{ user.login }} · {{ user.department }} · {{ user.role }}</p>
      <p v-for="(task,i) in visit.proposal.draft.promises" :key="i">{{ task.due }} · {{ task.task }}</p>
      <p>将一并保存拜访和 {{ visit.proposal.draft.promises.length }} 项承诺。有效至 {{ visit.expires.slice(0,19) }}。</p>
    </section>
    <template v-if="candidates.length">
      <label>选择匹配记录（{{ candidates.length }} 条）
        <select v-model="selected" multiple :size="Math.min(6,candidates.length)" :disabled="busy"
          @change="proposal=undefined; error=''">
          <option value="" disabled>请核对并选择，可同时选择多条</option>
          <option v-for="r in candidates" :value="r.id" :key="r.id">
            {{ fields.map(f=>display(f,r)).filter(Boolean).join(' · ') }} · {{ r.state }} · {{ r.id.slice(0,8) }}
          </option>
        </select>
      </label>
      <button v-if="!proposal" :disabled="!selected.length || busy" @click="review">生成确认卡</button>
      <small>已选择 {{ selected.length }} 条</small>
    </template>
    <section class="rule" v-if="proposal">
      <b>{{ user.login }} · {{ user.department }} · {{ user.role }} · 共 {{ proposal.records.length }} 条</b>
      <p>{{ explain(module,proposal.action,definition) }}</p>
      <p v-if="proposal.action.approval">将向命中的审批人发出任务通知。</p>
      <details v-for="record in proposal.records" :key="record.id">
        <summary>{{ fields.map(f=>display(f,record)).filter(Boolean).join(' · ') }} · 修订 {{ record.revision }}</summary>
        <div v-for="f in module.fields" :key="f.id">{{ f.label }}：{{ display(f,record) || '—' }}</div>
      </details>
      <p>提议有效至 {{ proposal.expires.slice(0,19) }}。更改指令或记录后需重新核对。</p>
    </section>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <div class="actions">
      <button :disabled="busy" @click="dialog?.close()">取消</button>
      <button v-if="proposal || visit" class="primary" :disabled="busy || (!!visit && !customer)" @click="confirmProposal">确认执行</button>
    </div>
  </dialog>
</template>
