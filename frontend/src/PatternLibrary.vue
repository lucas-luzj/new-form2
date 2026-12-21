<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { field, moduleOf, patterns, type BusinessPattern, type Module, type PatternSuggestion } from './platform'

const props = defineProps<{ existing: Module[] }>()
const emit = defineEmits<{ insert: [modules: Module[], proposal?: PatternSuggestion] }>()
const proposal = ref<PatternSuggestion>()
const dialog = ref<HTMLDialogElement>()
const open = ref(false)
const kind = ref<BusinessPattern['kind']>('APPROVAL')
const name = ref('')
const role = ref('')
const approver = ref('')
const resource = ref('')
const supply = ref('')
const unit = ref('')
const limit = ref(50)
const inspection = ref(false)
const purchase = ref(false)
const partial = ref(false)
const approvedScope = ref(false)
const approval = computed(() => kind.value === 'APPROVAL' || kind.value === 'RESERVATION')
const ledger = computed(() => kind.value === 'CUSTODY' || kind.value === 'RESERVATION')
const allocation = computed(() => kind.value === 'ALLOCATION')
const error = computed(() => {
  const names = [name.value]
  if (ledger.value || allocation.value) names.push(resource.value)
  if (allocation.value) names.push(supply.value)
  if (names.length + props.existing.length > 24) return '每个应用最多 24 个模块。'
  const used = new Set(props.existing.map(m => m.name))
  for (const label of names) {
    if (label && used.has(label)) return `模块名「${label}」已使用，请换一个名称。`
    used.add(label)
  }
  if (role.value === '*' || (approval.value && approver.value === '*')) return '请填写具体岗位，不使用通配符。'
  return ''
})
function reset() {
  name.value = role.value = approver.value = resource.value = supply.value = unit.value = ''
  limit.value = 50
  inspection.value = purchase.value = partial.value = approvedScope.value = false
}
async function show(suggestion?: PatternSuggestion) {
  reset()
  proposal.value = suggestion
  if (suggestion) {
    kind.value = suggestion.kind
    name.value = suggestion.name
    resource.value = suggestion.resource ?? ''
    supply.value = suggestion.supply ?? ''
    unit.value = suggestion.unit ?? ''
  }
  open.value = true
  await nextTick()
  dialog.value?.showModal()
}
defineExpose({ show })
function insert() {
  if (error.value) return
  const pattern: BusinessPattern = { kind: kind.value, version: 1, inspection: inspection.value, purchase: purchase.value }
  const modules: Module[] = []
  function add(title: string, label: string) {
    const m = moduleOf(title, [field(label, 'TEXT', true)])
    m.readRole = approval.value ? '*' : role.value
    m.writeRole = role.value
    m.scope = approval.value || kind.value === 'POOL' ? 'DEPARTMENT' : 'ALL'
    modules.push(m)
    return m
  }
  const main = add(name.value, kind.value === 'CUSTODY' ? '借用方' : '主题')
  main.pattern = pattern
  function bind(title: string, reference: string, total: string) {
    const target = add(title, '名称')
    const amount = field(total, 'NUMBER', true)
    target.fields.push(amount)
    const ref = field(reference, 'REFERENCE', true)
    ref.target = target.id
    main.fields.push(ref)
    return { reference: ref.id, total: amount.id, match: null }
  }
  if (approval.value) {
    main.states = ['草稿', '待审批', '已通过']
    main.actions.push({ name: '提交', from: '草稿', to: '待审批', role: role.value, when: null,
      approval: { approved: '已通过', steps: [{ role: approver.value, all: false, when: null }] } })
  }
  if (kind.value === 'POOL') main.claim = { role: role.value, limit: limit.value }
  if (allocation.value || ledger.value) {
    const quantity = field(allocation.value ? '分配量' : approval.value ? '申请量' : '数量', 'NUMBER', true)
    main.fields.push(quantity)
    const positive = { field: quantity.id, op: 'GT' as const, value: '0' }
    if (allocation.value) {
      main.allocation = { demand: bind(resource.value, '需求单', '需求总量'), supply: bind(supply.value, '供给单', '供给总量'),
        quantity: quantity.id, unit: unit.value }
      main.states = ['待分配', '已分配']
      main.actions.push({ name: '确认分配', from: '待分配', to: '已分配', role: role.value, when: positive })
    } else {
      const source = bind(resource.value, approval.value ? '所属额度' : '资源', '期初量')
      const accounts = approval.value ? ['可用', '冻结', '已用'] : ['可用', '在外']
      main.ledger = { resource: source.reference, opening: source.total, quantity: quantity.id, unit: unit.value, accounts }
      if (approval.value) {
        main.ledger.reservation = { date: null, year: null }
        main.actions[0].when = positive
        modules[1].writeRole = ''
      } else {
        if (inspection.value) accounts.push('待检')
        if (purchase.value) accounts.push('已转购')
        main.states = ['待发出', '借用中', '已结清']
        main.actions.push({ name: '发出', from: '待发出', to: '借用中', role: role.value, when: positive,
          move: { from: '可用', to: '在外', partial: false } })
        main.actions.push({ name: '归还', from: '借用中', to: '已结清', role: role.value, when: null,
          move: { from: '在外', to: inspection.value ? '待检' : '可用', partial: partial.value } })
        if (purchase.value) main.actions.push({ name: '转购', from: '借用中', to: '已结清', role: role.value, when: null,
          move: { from: '在外', to: '已转购', partial: true } })
      }
    }
  }
  emit('insert', modules, proposal.value)
  dialog.value?.close()
}
</script>

<template>
  <button class="link" @click="show()">从模式添加</button>
  <dialog ref="dialog" class="wide" @close="open=false">
    <form v-if="open" @submit.prevent="insert">
      <h2>业务模式库</h2>
      <p>添加到当前应用草稿。可以改名、扩展字段和调整规则；发布后不可解绑模式。</p>
      <section v-if="proposal" class="notice">
        <b>AI 建议：{{ patterns[proposal.kind] }} · {{ proposal.name }}</b>
        <p>依据：「{{ proposal.evidence }}」</p>
        <p>请自行填写岗位并核对参数。添加后须在“需求与确认”回答以下问题，才可发布。</p>
        <ul>
          <li>所选模式及参数是否符合原始需求？</li>
          <li v-for="(q,i) in proposal.questions" :key="i">{{ q }}</li>
        </ul>
      </section>
      <div class="grid">
        <label>业务模式<select v-model="kind" :disabled="!!proposal" @change="reset">
          <option v-for="(label,key) in patterns" :key="key" :value="key">{{ label }} · v1</option>
        </select></label>
        <label>主模块名称<input v-model.trim="name" required maxlength="40" placeholder="例如：用印申请"></label>
        <label>{{ approval ? '发起岗位' : '办理岗位' }}<input v-model.trim="role" required maxlength="40"></label>
        <label v-if="approval">必经审批岗位<input v-model.trim="approver" required maxlength="40"></label>
        <label v-if="kind==='POOL'">每人领取上限<input v-model.number="limit" type="number" min="1" max="100000" required></label>
        <label v-if="ledger || allocation">{{ allocation ? '需求台账名称' : approval ? '额度台账名称' : '资源台账名称' }}
          <input v-model.trim="resource" required maxlength="40">
        </label>
        <label v-if="allocation">供给台账名称<input v-model.trim="supply" required maxlength="40"></label>
        <label v-if="ledger || allocation">计量单位<input v-model.trim="unit" required maxlength="40" placeholder="小时、件、元…"></label>
      </div>
      <div v-if="kind==='CUSTODY'" class="actions">
        <label><input type="checkbox" v-model="partial">允许分批归还</label>
        <label><input type="checkbox" v-model="inspection">归还进入待检，不直接回库</label>
        <label><input type="checkbox" v-model="purchase">允许转购</label>
      </div>
      <template v-if="approval">
        <p>提交后由同部门的指定岗位审批，不能自审。可在“状态与动作”增加会签或条件节点。{{ ledger ? '额度由管理员维护，提交即冻结，退回时释放。' : '' }}</p>
        <label><input type="checkbox" required v-model="approvedScope">确认本部门所有成员均可查看该模式的记录</label>
      </template>
      <p v-else>仅办理岗位和管理员可查看、填报和办理{{ kind==='POOL' ? '本部门记录。领取人独占办理，退回后释放名额。' : '全部记录。' }}</p>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <div class="actions">
        <button type="button" @click="dialog?.close()">取消</button>
        <button class="primary" :disabled="!!error">添加到草稿</button>
      </div>
    </form>
  </dialog>
</template>
