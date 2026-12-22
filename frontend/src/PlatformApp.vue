<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Box, Check, Collection, Connection, Delete, EditPen, Grid, MagicStick, Plus, Right, SwitchButton, Tickets, Upload, User as UserIcon, VideoPlay } from '@element-plus/icons-vue'
import Designer from './Designer.vue'
import Runtime from './Runtime.vue'
import Notifications from './Notifications.vue'
import AccessAudit from './AccessAudit.vue'
import ReleaseSignoffs from './ReleaseSignoffs.vue'
import ModelSettings from './ModelSettings.vue'
import Settings from './Settings.vue'
import { api, fresh, type Application, type Definition, type Identity, type Removal, type Todo, type User } from './platform'
import { templates } from './templates'

interface Delegation { principal: string; delegate: string; role: string; expires: string }

const session = ref<{ setup: boolean; user: User | null }>()
const user = computed(() => session.value?.user)
const busy = ref(false)
const error = ref('')
const published = ref<Application[]>([])
const drafts = ref<Application[]>([])
const design = ref<Application>()
const running = ref<Application>()
const panel = ref<HTMLDialogElement>()
const mode = ref<'login' | 'users'>('login')
const assisting = ref(false)
const members = ref<User[]>([])
const identities = ref<Identity[]>([])
const member = ref<User>()
const assigned = ref<Identity[]>([])
const delegations = ref<Delegation[]>([])
const delegation = ref({ delegate: '', role: '', days: 30 })
const todos = ref<Todo[]>([])
const focus = ref<Todo>()
const identityIndex = computed(() => identities.value.findIndex(i => i.role===user.value?.role && i.department===user.value.department))
const credentials = ref({ login: '', password: '', department: '', role: '' })
const importing = ref<HTMLInputElement>()
const installing = ref(false)
const removal = ref<Removal>()
const removalDialog = ref<HTMLDialogElement>()
const confirmName = ref('')
const cards = [
  { icon: Connection, text: '关联客户资料和每次跟进，记录下次联系日期。' },
  { icon: Tickets, text: '按明细合计提交，同部门主管审批，超过 5000 还需总经理。请先添加相应成员。' },
  { icon: Box, text: '从物品台账发出，分批归还到待检或转购，按单核对余额。' },
  { icon: Tickets, text: '先登记客户额度，再报价、改单重审、成交和核销。示例记录全员可见，仅用虚构数据。' },
]
async function perform(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await task() } catch (e) { error.value = (e as Error).message }
  finally { busy.value = false }
}
async function reload() {
  published.value = []
  drafts.value = []
  todos.value = []
  identities.value = []
  if (!user.value) return
  const [apps, designs, inbox, roles] = await Promise.all([
    api<Application[]>('apps'), user.value.admin ? api<Application[]>('apps?design=true') : [],
    api<Todo[]>('inbox'), api<Identity[]>('identities'),
  ])
  published.value = apps
  drafts.value = designs
  todos.value = inbox
  identities.value = roles
}
function switchIdentity(index: number) {
  perform(async () => {
    session.value = { setup: false, user: await api<User>('switch', identities.value[index]) }
    await reload()
  })
}
function editMember(target?: User) {
  perform(async () => {
    assigned.value = target ? await api<Identity[]>(`identities?member=${target.id}`) : []
    member.value = target
    delegations.value = target ? await api<Delegation[]>(`delegations?principal=${encodeURIComponent(target.login)}`) : []
    delegation.value = { delegate: '', role: '', days: 30 }
    credentials.value = { login: '', password: '', department: '', role: '' }
  })
}
async function changeIdentity(identity: Identity, remove: boolean) {
  if (remove && assigned.value.filter(i => i.role === identity.role).length === 1
      && !confirm('撤销此岗位的最后一个身份会同时撤销该成员在此岗位的所有审批委托。确认撤销？')) return
  assigned.value = await api<Identity[]>('identities', { user: member.value?.id, identity, remove })
  if (remove && member.value) {
    delegations.value = await api(`delegations?principal=${encodeURIComponent(member.value.login)}`)
    delegation.value.role = ''
  }
  credentials.value.department = credentials.value.role = ''
}
async function changeDelegation(remove = false, value?: Delegation) {
  delegations.value = await api<Delegation[]>('delegations', {
    principal: member.value?.login,
    delegate: value?.delegate ?? delegation.value.delegate,
    role: value?.role ?? delegation.value.role,
    days: delegation.value.days,
    remove,
  })
}
onMounted(() => {
  perform(async () => {
    session.value = await api('session')
    await reload()
  })
})
function open(modeName: typeof mode.value) {
  credentials.value = { login: '', password: '', department: session.value?.setup ? '总部' : '', role: session.value?.setup ? '管理员' : '' }
  error.value = ''
  member.value = undefined
  mode.value = modeName
  panel.value?.showModal()
  if (modeName === 'users') perform(async () => { members.value = await api('users') })
}
function submit() {
  perform(async () => {
    const { login, password } = credentials.value
    if (mode.value === 'users') {
      if (member.value) {
        const { department, role } = credentials.value
        await changeIdentity({ department, role }, false)
        return
      }
      members.value.push(await api<User>('users', credentials.value))
      credentials.value = { login: '', password: '', department: '', role: '' }
      return
    }
    const account = session.value?.setup ? await api<User>('setup', credentials.value) : await api<User>('login', { login, password })
    session.value = { setup: false, user: account }
    credentials.value.password = ''
    if (!account.admin) design.value = undefined
    await reload()
    panel.value?.close()
  })
}
function logout() {
  perform(async () => {
    session.value = await api('logout', {})
    design.value = running.value = undefined
    members.value = []
    assigned.value = []
    member.value = focus.value = undefined
    for (const key of Object.keys(sessionStorage)) if (key.startsWith('newform.ai.')) sessionStorage.removeItem(key)
    await reload()
  })
}
function start(definition?: Definition, assistant = false) {
  error.value = ''
  assisting.value = assistant
  design.value = fresh(definition)
}
function edit(app: Application) {
  assisting.value = false
  design.value = app
}
function askRemoval(app: Application) {
  perform(async () => {
    removal.value = await api<Removal>(`apps/${app.id}/removal`)
    confirmName.value = ''
    removalDialog.value?.showModal()
  })
}
function removeApp() {
  const target = removal.value
  if (!target || confirmName.value !== target.name) return
  perform(async () => {
    await api(`apps/${target.id}/delete`, target)
    removalDialog.value?.close()
    await reload()
  })
}
function chooseFile(install: boolean) {
  installing.value = install
  importing.value?.click()
}
function importFile(file: File) {
  perform(async () => {
    if (importing.value) importing.value.value = ''
    const install = installing.value
    if (file.size > (install ? 5_000_000 : 1_000_000)) throw new Error(install ? '应用包不能超过 5 MB' : '应用定义文件过大')
    if (install && !confirm('仅安装可信的虚构应用包。将按名称核对岗位和复核账号，并隔离回放案例。成功后只保存新草稿，发布前请核对同名岗位的部门和成员。')) return
    const result = await fetch(install ? '/api/platform/packages' : '/api/platform/check', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: await file.text(),
    })
    const data = await result.json()
    if (!result.ok) throw new Error(data.message || '无法读取应用定义')
    if (install) edit(data)
    else start(data)
  })
}
function saved(app: Application, publish: boolean) {
  if (publish) {
    design.value = undefined
    running.value = app
  }
}
function home() {
  focus.value = undefined
  design.value = running.value = undefined
  perform(reload)
}
</script>

<template>
  <div class="platform">
    <header><div class="wrap bar">
      <div class="brand"><span class="logo"><i></i><i></i><i></i></span>NewForm</div>
      <span class="breadcrumb">零代码应用平台</span>
      <div class="actions" v-if="session">
        <template v-if="user">
          <Settings v-if="user.admin" />
          <ModelSettings v-if="user.admin" />
          <button v-if="user.admin" class="link" :disabled="busy" @click="open('users')"><UserIcon />成员管理</button>
          <select v-if="identities.length>1 && !running && !design" aria-label="切换身份" :disabled="busy" :value="identityIndex"
            @change="switchIdentity(Number(($event.target as HTMLSelectElement).value))">
            <option v-for="(identity,i) in identities" :key="i" :value="i">{{ identity.department }} · {{ identity.role }}</option>
          </select>
          <span>{{ user.login }}</span>
          <button aria-label="退出登录" class="link" :disabled="busy" @click="logout"><SwitchButton /></button>
        </template>
        <button v-else :disabled="busy" @click="open('login')"><UserIcon />{{ session.setup ? '创建管理员' : '登录' }}</button>
      </div>
    </div></header>
    <main class="wrap" :inert="busy">
      <p v-if="error && !panel?.open && !removalDialog?.open" role="alert" class="notice">{{ error }}</p>
      <Designer v-if="design" :initial="design" :signed-in="!!user?.admin" :assistant="assisting" @login="open('login')" @close="home" @saved="saved" />
      <Runtime v-else-if="running && user" :app="running" :user="user" :focus="focus" @close="home" />
      <template v-else>
        <div class="heading">
          <div><h1>应用中心</h1><p>{{ user ? `${user.department} · ${user.role}` : '可直接体验设计。保存、发布和使用应用需要登录。' }}</p></div>
          <div v-if="!user || user.admin" class="actions">
            <AccessAudit v-if="user" />
            <input ref="importing" type="file" accept=".json" hidden @change="importing?.files?.[0] && importFile(importing.files[0])">
            <button v-if="user" :disabled="busy" @click="chooseFile(false)"><Upload />导入定义</button>
            <button v-if="user" :disabled="busy" @click="chooseFile(true)">安装应用包</button>
            <button class="ai" @click="user ? start(undefined, true) : open('login')"><MagicStick />AI 起草</button>
            <button class="primary" @click="start()"><Plus />新建应用</button>
          </div>
        </div>
        <section v-if="user && todos.length" class="shelf">
          <h2><Tickets />我的待办 <small>{{ todos.length }}</small></h2>
          <div class="card inbox">
            <button v-for="todo in todos" :key="todo.record+todo.due" class="row-line"
              @click="focus=todo; running=published.find(a=>a.id===todo.app)">
              <span class="badge">{{ todo.due || '待审批' }}</span>{{ todo.title }}
              <small>{{ published.find(a=>a.id===todo.app)?.definition.name }}</small><Right />
            </button>
          </div>
        </section>
        <Notifications v-if="user && !busy" :apps="published" :admin="user.admin"
          @open="focus=$event; running=published.find(a=>a.id===$event.app)" />
        <ReleaseSignoffs v-if="user && !user.admin && !busy" />
        <section v-if="user" class="shelf">
          <h2><Grid />我的应用 <small>{{ user.admin ? drafts.length : published.length }}</small></h2>
          <div class="gallery">
            <article v-for="app in user.admin ? drafts : published" :key="app.id!" class="card">
              <h2>{{ app.definition.name }} <span class="badge">{{ app.active ? `v${app.active}` : '草稿' }}</span></h2>
              <p>{{ app.definition.modules.map(m=>m.name).join(' · ') }}</p>
              <div class="tabs">
                <button v-if="user.admin" @click="edit(app)"><EditPen />设计</button>
                <button v-if="app.active" class="primary" @click="running=published.find(a=>a.id===app.id)"><VideoPlay />运行</button>
                <button v-if="user.admin" class="link" :disabled="busy" :aria-label="'删除应用 '+app.definition.name" @click="askRemoval(app)"><Delete />删除</button>
              </div>
            </article>
          </div>
          <div v-if="!(user.admin ? drafts : published).length" class="empty card">{{ user.admin ? '还没有应用。可以从空白开始，也可以选用下方示例。' : '暂无获授权的应用，请联系管理员。' }}</div>
        </section>
        <template v-if="!user || user.admin">
          <button v-if="!drafts.length" class="hero" @click="start()">
            <div><span>从空白开始</span><h2>把你的业务变成应用</h2>
              <p>定义要记录的资料、办理规则和可操作的岗位，自动生成可用的表单与清单。</p>
              <strong>进入设计器 <Right /></strong>
            </div>
            <div class="flow"><span>01　业务字段</span><span>02　状态与动作</span><span>03　发布运行</span></div>
          </button>
          <section class="shelf">
            <h2><Collection />从示例搭建</h2>
            <p>每个示例都是一份可修改的应用定义，不会创建业务数据。</p>
            <div class="gallery">
              <button v-for="(template,i) in templates" :key="template.name" class="card template" @click="start(template)">
                <component :is="cards[i].icon" /><b>{{ template.name }}</b>
                <p>{{ cards[i].text }}</p><span>{{ template.modules.length }} 个模块 <Right /></span>
              </button>
            </div>
          </section>
        </template>
      </template>
    </main>
    <dialog ref="removalDialog" @cancel="busy && $event.preventDefault()" @close="error=''; removal=undefined">
      <form v-if="removal" @submit.prevent="removeApp">
        <h2>删除应用「{{ removal.name }}」</h2>
        <p class="notice">应用及其全部设计、数据、附件和审批记录将被永久删除，无法恢复。</p>
        <ul v-if="removal.impacts.length">
          <li v-for="(impact, i) in removal.impacts" :key="i">「{{ impact.module }}」{{ impact.records }} 条记录</li>
        </ul>
        <p v-else>当前没有业务数据。</p>
        <label>输入应用名称以确认<input v-model="confirmName" autocomplete="off" :placeholder="removal.name"></label>
        <p v-if="error" role="alert" class="error">{{ error }}</p>
        <div class="actions">
          <button type="button" :disabled="busy" @click="removalDialog?.close()">取消</button>
          <button class="primary" :disabled="busy || confirmName !== removal.name"><Delete />{{ busy ? '删除中…' : '永久删除' }}</button>
        </div>
      </form>
    </dialog>
    <dialog ref="panel" @cancel="busy && $event.preventDefault()" @close="error=''; credentials.password=''">
      <form @submit.prevent="submit">
        <h2>{{ mode==='users' ? '成员管理' : session?.setup ? '创建首位管理员' : '登录' }}</h2>
          <div v-if="mode==='users' && !member" class="member-list">
            <div v-for="m in members" :key="m.id" class="row-line">
              <span>{{ m.login }} · {{ m.department }} · {{ m.role }}</span>
              <button v-if="!m.admin" type="button" class="link" :disabled="busy" @click="editMember(m)">管理身份</button>
            </div>
          </div>
          <div v-if="member">
            <h3>{{ member.login }}</h3>
            <div v-for="(identity,i) in assigned" :key="i" class="row-line">
              <span>{{ identity.department }} · {{ identity.role }}</span>
              <button v-if="identity.department!==member.department || identity.role!==member.role" type="button"
                class="link" :disabled="busy" @click="perform(()=>changeIdentity(identity,true))">撤销身份</button>
              <small v-else>主身份</small>
            </div>
            <h4>审批委托</h4>
            <div v-for="item in delegations" :key="item.delegate+item.role" class="row-line">
              <span>{{ item.delegate }} · {{ item.role }} · 至 {{ item.expires.slice(0,10) }}</span>
              <button type="button" class="link" :disabled="busy" @click="perform(()=>changeDelegation(true,item))">撤销委托</button>
            </div>
            <div class="row-line">
              <select v-model="delegation.delegate" aria-label="审批代理人">
                <option value="" disabled>选择代理人</option>
                <option v-for="candidate in members.filter(m=>!m.admin && m.id!==member?.id)" :key="candidate.id" :value="candidate.login">{{ candidate.login }}</option>
              </select>
              <select v-model="delegation.role" aria-label="审批委托角色">
                <option value="" disabled>选择角色</option>
                <option v-for="role in [...new Set(assigned.map(i=>i.role))]" :key="role">{{ role }}</option>
              </select>
              <label>有效天数<input v-model.number="delegation.days" type="number" min="1" max="365"></label>
              <button type="button" :disabled="busy || !delegation.delegate || !delegation.role"
                @click="perform(()=>changeDelegation())">保存委托</button>
            </div>
            <button type="button" class="link" :disabled="busy" @click="editMember()">返回成员列表</button>
          </div>
          <p v-if="mode==='login' && session?.setup">首次使用，创建本机平台管理员。登录后请再次点击保存或发布。</p>
          <fieldset class="grid" :disabled="busy">
            <label v-if="!member">账号<input v-model.trim="credentials.login" autocomplete="username" required maxlength="40"></label>
            <label v-if="!member">密码<input v-model="credentials.password" type="password" :autocomplete="mode==='login' && !session?.setup?'current-password':'new-password'" required minlength="8" placeholder="至少 8 位"></label>
            <template v-if="mode==='users' || session?.setup">
              <label>部门<input v-model.trim="credentials.department" required maxlength="40"></label>
              <label>岗位<input v-model.trim="credentials.role" required maxlength="40" placeholder="例如：主管"></label>
            </template>
          </fieldset>
        <p v-if="error" role="alert" class="error">{{ error }}</p>
        <div class="actions">
          <button type="button" :disabled="busy" @click="panel?.close()">关闭</button>
          <button class="primary" :disabled="busy"><Check />{{ busy ? '处理中…' : member ? '添加身份' : mode==='users' ? '添加成员' : '确认' }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>
