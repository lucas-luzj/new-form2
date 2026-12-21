import assert from 'node:assert/strict'

const base = {
  pattern: 'borrow-return@1', name: '样品借还', item: '灯具', borrower: '客户',
  partialReturn: true, purchase: true, returnTo: 'INSPECTION', freeDays: 3,
  dayUnit: 'NATURAL', includeStart: false, repeatRoute: 'REVIEW', approver: '主管',
}
const material = '应用名为样品借还。客户借用灯具，可分批归还，可转购，归还后待检。'
const extension = '首次延期不超过3天免批，按自然日计算，不含申请当天，再次延期必须审批，审批人是主管。'
const tasks = [
  [material + extension, {}],
  [material + extension.replace('3天', '7天'), { freeDays: 7 }],
  [material + extension.replace('3天', '1天'), { freeDays: 1 }],
  [material + extension.replace('3天', '365天'), { freeDays: 365 }],
  [material + extension.replace('首次延期不超过3天免批', '首次延期也必须审批'), { freeDays: 0 }],
  [material + extension.replace('自然日', '工作日'), { dayUnit: 'WORKING' }],
  [material + extension.replace('不含', '包含'), { includeStart: true }],
  [material + extension.replace('必须审批', '沿用首次额度'), { repeatRoute: 'SAME_LIMIT' }],
  [material + extension.replace('主管', '部门经理'), { approver: '部门经理' }],
  [material.replace('可分批归还', '必须一次归还') + extension, { partialReturn: false }],
  [material.replace('可转购', '严禁转购') + extension, { purchase: false }],
  [material.replace('待检', '直接可用') + extension, { returnTo: 'AVAILABLE' }],
  ['应用名为工具借还。员工借用工具，禁止分批归还和转购，退回直接可用。' + extension,
    { name: '工具借还', item: '工具', borrower: '员工', partialReturn: false, purchase: false, returnTo: 'AVAILABLE' }],
  [material + extension.replace('按自然日计算，', ''), { dayUnit: null }],
  [material + extension.replace('不含申请当天，', ''), { includeStart: null }],
  [material + extension.replace('审批人是主管。', ''), { approver: null }],
  [material + extension.replace('再次延期必须审批，', ''), { repeatRoute: null }],
  [material.replace('可转购，', '') + extension, { purchase: null }],
  [material + '首次延期超过3天要主管批，再次延期必须审批。', { dayUnit: null, includeStart: null }],
  [material + 'VIP 客户首次免批七天，其他客户首次免批三天。', null],
]

const live = process.argv.includes('--live')
const api = 'http://127.0.0.1:8080/api/studio'
if (live) {
  const status = await fetch(`${api}/status`)
  assert.ok(status.ok && (await status.json()).modelConfigured, '未配置模型，未发送评测任务。')
}

let passed = 0
let tested = 0
for (const [index, [text, changes]] of tasks.entries()) {
  if (!live && changes === null) continue
  tested++
  const expected = changes === null ? null : { ...base, ...changes }
  const response = await fetch(`${api}/${live ? 'generate' : 'preview'}`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(live ? { text } : expected),
  })
  const result = await response.json()
  try {
    if (!expected) {
      assert.equal(response.status, 422, '分级门槛应被明确拒绝')
    } else {
      assert.equal(response.status, 200, result.message)
      assert.deepEqual(result.spec, expected)
      const unknown = Object.keys(expected).filter(key => expected[key] === null)
      assert.deepEqual(result.questions.map(q => q.field).sort(), unknown.sort())
      assert.equal(result.cases.length, unknown.length ? 0 : 5)
    }
    passed++
  } catch (error) {
    if (!(error instanceof assert.AssertionError)) throw error
    console.error(`任务 ${index + 1}：${text}\n${error.message}`)
  }
}
console.log(`${live ? '模型单次生成与预期相符' : '离线预期定义校验（未调用模型）'}：${passed}/${tested}`)
if (passed !== tested) process.exitCode = 1
