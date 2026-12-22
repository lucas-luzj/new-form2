<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Close, Delete, MagicStick, Microphone, Promotion, RefreshLeft, VideoPause } from '@element-plus/icons-vue'
import { assist, type AssistEvent, type ChatMessage, type Decision, type Definition } from './platform'

const props = defineProps<{ open: boolean; definition: Definition; appId: string | null
  blank: boolean; locked: boolean; signedIn: boolean }>()
const emit = defineEmits<{ close: []; login: []; apply: [definition: Definition]; answer: [answers: Decision[]] }>()

interface Attempt { n: number; thinking: string; chars: number; issues: string[] }
interface Turn {
  text: string
  status: 'running' | 'done' | 'failed' | 'error' | 'stopped'
  max: number
  attempts: Attempt[]
  reply: string
  changes: string[]
  notes: string[]
  message: string
  applied?: boolean
  undone?: boolean
  before?: string
  after?: string
  pending?: Definition
}

const turns = ref<Turn[]>([])
const input = ref('')
const deep = ref(localStorage.getItem('newform.ai.deep') !== 'no')
const answers = ref<Record<string, string>>({})
const scroller = ref<HTMLElement>()
const box = ref<HTMLTextAreaElement>()
let controller: AbortController | undefined

const running = computed(() => turns.value.some(t => t.status === 'running'))
const undoable = computed(() => [...turns.value].reverse().find(t => t.applied && !t.undone && t.before))
const questions = computed(() => props.definition.decisions?.filter(d => !d.answer.trim()) ?? [])
const answered = computed(() => questions.value.some(q => answers.value[q.question]?.trim()))
const suggestions = computed(() => props.blank ? [
  '做一个设备维修应用：登记设备和报修单，主管派工后维修员填写处理结果。',
  '管理客户和跟进记录，记录下次联系日期，按月统计跟进次数。',
  '仓库管理：物品资料、入库单和出库单，单据带明细和金额合计。',
] : [
  `给「${props.definition.modules[0]?.name || '当前模块'}」补充常用字段`,
  '增加一个按月统计的报表',
  '检查当前设计还缺哪些业务环节，先给建议，不要修改',
])

const storageKey = () => props.appId && `newform.ai.${props.appId}`
function persist() {
  const key = storageKey()
  if (!key) return
  const kept = turns.value.slice(-30).map(({ before, after, pending, ...turn }) =>
    ({ ...turn, attempts: turn.attempts.map(a => ({ ...a, thinking: a.thinking.slice(-3000) })) }))
  // 超出浏览器配额时，会话只保留在当前页面
  try { sessionStorage.setItem(key, JSON.stringify(kept)) } catch { /* quota */ }
}
onMounted(() => {
  const key = storageKey()
  try { turns.value = JSON.parse((key && sessionStorage.getItem(key)) || '[]') } catch { turns.value = [] }
  for (const turn of turns.value) if (turn.status === 'running') turn.status = 'stopped'
  follow(true)
  if (props.open) box.value?.focus()
})
watch(() => props.appId, persist)
watch(deep, value => localStorage.setItem('newform.ai.deep', value ? 'yes' : 'no'))
watch(() => props.open, open => {
  if (!open) return stopVoice()
  nextTick(() => { box.value?.focus(); follow(true) })
})
onBeforeUnmount(() => { controller?.abort(); stopVoice() })

function follow(force = false) {
  const el = scroller.value
  if (el && (force || el.scrollHeight - el.scrollTop - el.clientHeight < 80)) {
    nextTick(() => { el.scrollTop = el.scrollHeight })
  }
}
const vTail = { updated: (el: HTMLElement, { value }: { value: boolean }) => { if (value) el.scrollTop = el.scrollHeight } }
const live = (turn: Turn, attempt: Attempt) => turn.status === 'running' && attempt === turn.attempts[turn.attempts.length - 1]

function summary(turn: Turn) {
  const parts = [turn.reply]
  if (turn.changes.length) parts.push(`本次改动：${turn.changes.join('；')}`)
  if (turn.status === 'failed') parts.push(`（本次改动未通过校验，没有应用。问题：${turn.attempts.at(-1)?.issues.join('；') ?? ''}）`)
  if (turn.status === 'error') parts.push(`（本次请求失败：${turn.message}）`)
  if (turn.status === 'stopped') parts.push('（用户中止了本次回复）')
  if (turn.undone) parts.push('（用户撤销了本次改动）')
  else if (turn.applied === false) parts.push('（用户尚未应用本次改动）')
  return parts.filter(Boolean).join('\n').slice(0, 8000) || '（没有回复内容）'
}
function history(reserved: number) {
  const messages: ChatMessage[] = []
  let total = reserved
  for (const turn of [...turns.value].reverse()) {
    const reply = summary(turn)
    total += turn.text.length + reply.length
    if (messages.length >= 20 || total > 50000) break
    messages.unshift({ role: 'user', content: turn.text }, { role: 'assistant', content: reply })
  }
  return messages
}

async function send(value = input.value) {
  const text = value.trim().slice(0, 4000)
  if (!text || running.value || !props.signedIn) return
  stopVoice()
  const definition: Definition = JSON.parse(JSON.stringify(props.definition))
  if (props.blank) definition.modules = []
  const base = JSON.stringify(props.definition)
  const messages: ChatMessage[] = [...history(text.length), { role: 'user', content: text }]
  turns.value.push({ text, status: 'running', max: 4, attempts: [], reply: '', changes: [], notes: [], message: '' })
  const turn = turns.value[turns.value.length - 1]
  if (value === input.value) input.value = ''
  const abort = controller = new AbortController()
  follow(true)
  try {
    await assist({ app: props.appId, definition, messages, thinking: deep.value }, abort.signal, event => {
      receive(turn, event, base)
      follow()
    })
    if (turn.status === 'running') {
      turn.status = 'error'
      turn.message = '连接中断，未收到完整结果。'
    }
  } catch (e) {
    turn.status = abort.signal.aborted ? 'stopped' : 'error'
    if (!abort.signal.aborted) turn.message = (e as Error).message
  } finally {
    persist()
    follow()
  }
}
function receive(turn: Turn, event: AssistEvent, base: string) {
  const attempt = turn.attempts[turn.attempts.length - 1]
  if (event.type === 'attempt') {
    turn.max = event.max
    turn.attempts.push({ n: event.n, thinking: '', chars: 0, issues: [] })
  } else if (event.type === 'thinking' && attempt) attempt.thinking += event.text
  else if (event.type === 'progress' && attempt) attempt.chars = event.chars
  else if (event.type === 'issues' && attempt) attempt.issues = event.list
  else if (event.type === 'result') {
    Object.assign(turn, { status: 'done', reply: event.reply, changes: event.changes, notes: event.notes })
    if (!event.definition) return
    // 生成期间草稿被手工改过或正在保存时，不覆盖用户的内容
    if (!props.locked && JSON.stringify(props.definition) === base) apply(turn, event.definition)
    else Object.assign(turn, { pending: event.definition, applied: false })
  } else if (event.type === 'failed') Object.assign(turn, { status: 'failed', reply: event.reply, message: event.message })
  else if (event.type === 'error') Object.assign(turn, { status: 'error', message: event.message })
}

function apply(turn: Turn, next: Definition) {
  const current = props.definition
  // 还在澄清需求时结果里没有模块，只带回名称和待确认问题
  const merged = next.modules.length ? next
    : { ...current, name: next.name || current.name, source: next.source, decisions: next.decisions }
  turn.before = JSON.stringify(current)
  turn.after = JSON.stringify(merged)
  turn.applied = true
  turn.pending = undefined
  emit('apply', merged)
}
function applyPending(turn: Turn) {
  if (props.locked || !turn.pending) return
  if (!confirm('应用本次结果会覆盖当前草稿中在此期间的修改。确认应用？')) return
  apply(turn, turn.pending)
  persist()
}
function undo(turn: Turn) {
  if (props.locked || !turn.before) return
  if (JSON.stringify(props.definition) !== turn.after
      && !confirm('应用本次修改后草稿又有变化，撤销会一并丢弃这些变化。确认撤销？')) return
  emit('apply', JSON.parse(turn.before))
  turn.undone = true
  persist()
}
function retry() {
  const turn = turns.value.pop()
  if (turn) send(turn.text)
}
function submitAnswers() {
  const list = questions.value.map(q => ({ question: q.question, answer: answers.value[q.question]?.trim() ?? '' }))
    .filter(a => a.answer)
  if (!list.length || running.value) return
  emit('answer', list)
  answers.value = {}
  send(`我对待确认问题的回答如下，请据此调整设计：\n${list.map(a => `- ${a.question}\n  回答：${a.answer}`).join('\n')}`)
}
function clear() {
  if (!confirm('清空本次会话记录？已应用到草稿的修改会保留。')) return
  controller?.abort()
  turns.value = []
  const key = storageKey()
  if (key) sessionStorage.removeItem(key)
}
function enter(event: KeyboardEvent) {
  // 中文输入法选词时的回车不发送
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  send()
}

type Recognition = {
  lang: string; continuous: boolean; interimResults: boolean; processLocally?: boolean
  onresult: (event: { results: ArrayLike<ArrayLike<{ transcript: string }> & { isFinal: boolean }> }) => void
  onerror: (event: { error: string }) => void
  onend: () => void
  start(): void; stop(): void; abort(): void
}
type SpeechAPI = {
  new(): Recognition
  available?: (options: { langs: string[]; processLocally: boolean }) => Promise<string>
  install?: (options: { langs: string[]; processLocally: boolean }) => Promise<boolean>
}
const browser = window as Window & { SpeechRecognition?: SpeechAPI; webkitSpeechRecognition?: SpeechAPI }
const speech = browser.SpeechRecognition ?? browser.webkitSpeechRecognition
const listening = ref(false)
const voiceNote = ref('')
let recognition: Recognition | undefined
let attemptId = 0

function stopVoice() {
  attemptId++
  const current = recognition
  recognition = undefined
  current?.abort()
  listening.value = false
}
async function localSpeech(api: SpeechAPI) {
  const options = { langs: ['zh-CN'], processLocally: true }
  if (!api.available) return false
  const status = await api.available(options).catch(() => 'unavailable')
  if (status === 'available') return true
  if (status === 'unavailable' || !api.install
      || !confirm('可下载浏览器的中文语音包，识别在本机完成，录音不会上传。现在下载？')) return false
  voiceNote.value = '正在下载中文语音包…'
  return api.install(options).catch(() => false)
}
async function toggleVoice() {
  if (listening.value) {
    recognition?.stop()
    listening.value = false
    return
  }
  stopVoice()
  voiceNote.value = ''
  if (!speech) {
    voiceNote.value = '此浏览器不支持语音识别。请把光标放在输入框，按 Win+H 使用系统听写。'
    return
  }
  const id = attemptId
  listening.value = true
  const offline = await localSpeech(speech)
  if (id !== attemptId) return
  voiceNote.value = ''
  if (!offline && localStorage.getItem('newform.ai.cloudVoice') !== 'yes') {
    if (!confirm('本机没有可用的离线中文语音包。浏览器在线识别会把录音发送给浏览器厂商，请只口述虚构内容。是否启用在线识别？')) {
      listening.value = false
      voiceNote.value = '未启用在线识别。也可以在输入框中按 Win+H 使用系统听写。'
      return
    }
    localStorage.setItem('newform.ai.cloudVoice', 'yes')
  }
  const mic = new speech()
  recognition = mic
  const before = input.value && !/[\s，。！？；：]$/.test(input.value) ? `${input.value}，` : input.value
  mic.lang = 'zh-CN'
  mic.continuous = true
  mic.interimResults = true
  if (offline) mic.processLocally = true
  mic.onresult = event => {
    if (recognition !== mic) return
    input.value = (before + Array.from(event.results, r => r[0].transcript).join('')).slice(0, 4000)
  }
  mic.onerror = event => {
    if (recognition !== mic || event.error === 'aborted' || event.error === 'no-speech') return
    voiceNote.value = event.error === 'not-allowed' ? '请允许浏览器使用麦克风后重试。'
      : `语音识别失败（${event.error}），可改用键盘或按 Win+H 系统听写。`
  }
  mic.onend = () => {
    if (recognition === mic) { recognition = undefined; listening.value = false; box.value?.focus() }
  }
  try {
    mic.start()
    voiceNote.value = offline ? '正在本机识别，说完后点“停止录音”，核对文字再发送。' : '正在在线识别，说完后点“停止录音”，核对文字再发送。'
  } catch (e) {
    stopVoice()
    voiceNote.value = `无法开始录音：${(e as Error).message}`
  }
}
watch(listening, on => { if (!on && voiceNote.value.startsWith('正在')) voiceNote.value = '' })
</script>

<template>
  <aside v-show="open" class="studio" :class="{ open }" aria-label="AI 设计助手">
    <div class="studio-head">
      <b><MagicStick />AI 设计助手</b>
      <label class="check" title="让模型先推理再给方案，更慢但更周全"><input type="checkbox" v-model="deep" :disabled="running">深度思考</label>
      <button class="link" :disabled="!turns.length" title="清空会话" aria-label="清空会话" @click="clear"><Delete /></button>
      <button class="link" title="收起" aria-label="收起助手" @click="emit('close')"><Close /></button>
    </div>
    <div ref="scroller" class="chat">
      <div v-if="!turns.length" class="welcome">
        <p>{{ blank ? '说说你的业务，我来起草应用。' : '告诉我要怎么改，我在当前设计上调整。' }}可以连续对话逐步完善，校验不通过时我会自己修正。</p>
        <button v-for="text in suggestions" :key="text" :disabled="!signedIn" @click="input=text; box?.focus()">{{ text }}</button>
      </div>
      <template v-for="(turn,i) in turns" :key="i">
        <div class="bubble">{{ turn.text }}</div>
        <div class="answer">
          <div v-for="attempt in turn.attempts" :key="attempt.n" class="attempt">
            <small v-if="turn.attempts.length > 1">第 {{ attempt.n }} 次尝试</small>
            <details v-if="attempt.thinking" :open="live(turn,attempt) && !attempt.chars">
              <summary>思考过程</summary>
              <pre v-tail="live(turn,attempt)">{{ attempt.thinking }}</pre>
            </details>
            <p v-if="live(turn,attempt) && !attempt.issues.length" class="working">
              {{ attempt.chars ? `正在生成设计，已写出 ${attempt.chars} 字…` : '正在思考…' }}
            </p>
            <div v-if="attempt.issues.length" class="issues">
              <b>{{ attempt.n < turn.max ? '校验未通过，已反馈给模型修正' : '校验未通过' }}</b>
              <ul><li v-for="issue in attempt.issues" :key="issue">{{ issue }}</li></ul>
            </div>
          </div>
          <p v-if="turn.status === 'running' && !turn.attempts.length" class="working">正在连接模型…</p>
          <p v-if="turn.reply" class="reply">{{ turn.reply }}</p>
          <ul v-if="turn.changes.length" class="changes"><li v-for="change in turn.changes" :key="change">{{ change }}</li></ul>
          <p v-for="note in turn.notes" :key="note" class="hint">{{ note }}</p>
          <p v-if="turn.message" class="error" role="alert">{{ turn.message }}</p>
          <p v-if="turn.status === 'stopped'" class="hint">已停止。</p>
          <p v-if="turn.applied !== undefined" class="hint">
            {{ turn.undone ? '已撤销本次修改。' : turn.applied ? '已应用到草稿，保存后生效。' : turn.pending ? '尚未应用到草稿。' : '本次修改未应用。' }}
          </p>
          <div class="turn-actions">
            <button v-if="turn.pending" class="primary" :disabled="locked" @click="applyPending(turn)">应用到草稿</button>
            <button v-if="turn === undoable" :disabled="locked || running" @click="undo(turn)"><RefreshLeft />撤销本次修改</button>
            <button v-if="turn.status === 'failed' && i === turns.length-1" @click="send('请针对上面的校验问题继续修正。')">让模型继续修正</button>
            <button v-if="(turn.status === 'error' || turn.status === 'stopped') && i === turns.length-1" @click="retry">重试</button>
          </div>
        </div>
      </template>
    </div>
    <div class="composer">
      <button v-if="!signedIn" class="primary" @click="emit('login')">登录管理员账号后使用</button>
      <template v-else>
        <details v-if="questions.length" class="open-questions">
          <summary>有 {{ questions.length }} 个业务问题等你确认</summary>
          <label v-for="q in questions" :key="q.question">{{ q.question }}
            <input v-model="answers[q.question]" maxlength="1000" placeholder="你的回答，可留空">
          </label>
          <button :disabled="running || !answered" @click="submitAnswers">提交回答并继续</button>
        </details>
        <textarea ref="box" v-model="input" maxlength="4000" rows="3" aria-label="对助手说"
          placeholder="描述需求或要调整的地方。Enter 发送，Shift+Enter 换行"
          @keydown.enter.exact="enter" @input="stopVoice"></textarea>
        <p v-if="voiceNote" class="hint" role="status">{{ voiceNote }}</p>
        <div class="composer-actions">
          <button :aria-pressed="listening" @click="toggleVoice"><Microphone />{{ listening ? '停止录音' : '语音输入' }}</button>
          <button v-if="running" class="primary" @click="controller?.abort()"><VideoPause />停止</button>
          <button v-else class="primary" :disabled="!input.trim()" @click="send()"><Promotion />发送</button>
        </div>
        <small>会话与当前应用定义会发送给已配置的模型，请仅使用虚构内容。结果不会自动保存或发布。</small>
      </template>
    </div>
  </aside>
</template>
