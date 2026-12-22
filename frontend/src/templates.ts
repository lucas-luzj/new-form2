import { field, moduleOf, type Definition } from './platform'

export const templates: Definition[] = [
  {
    bdl: 1, name: '客户跟进',
    visitBinding: { visit: 'meeting', customer: 'client', customerName: 'name', contact: 'contact', date: 'day',
      estimate: 'estimate', unit: 'unit', promise: 'promise', task: 'task' },
    modules: [
      { ...moduleOf('客户', [
        field('客户名称', 'TEXT', true, 'name'), field('联系人'), field('联系电话'),
        { ...field('客户等级', 'CHOICE'), options: ['重点', '普通', '潜在'] },
      ], 'client'), readRole: '销售', writeRole: '销售', scope: 'DEPARTMENT', claim: { role: '销售', limit: 200,
        recycle: { holdDays: 7, idleDays: 30, source: 'visit', reference: 'customer', action: '完成跟进', basis: 'CLAIM_OR_ACTIVITY' as const } } },
      { ...moduleOf('跟进记录', [
        field('主题', 'TEXT', true), { ...field('关联客户', 'REFERENCE', true, 'customer'), target: 'client' },
        field('跟进内容', 'MEMO', true), field('下次联系', 'DATE', false, 'next'),
      ], 'visit'), readRole: '销售', writeRole: '销售', states: ['待跟进', '已完成'],
        reminder: { date: 'next', state: '待跟进' },
        actions: [{ name: '完成跟进', from: '待跟进', to: '已完成', role: '销售', when: null }] },
      { ...moduleOf('客户拜访', [
        { ...field('客户', 'REFERENCE', true, 'client'), target: 'client' }, field('联系人', 'TEXT', true, 'contact'),
        field('拜访日期', 'DATE', true, 'day'), field('估计数量', 'NUMBER', true, 'estimate'), field('单位', 'TEXT', true, 'unit'),
      ], 'meeting'), readRole: '销售', writeRole: '销售', states: ['有效', '已作废'],
        actions: [{ name: '作废拜访', from: '有效', to: '已作废', role: '销售', when: null }] },
      { ...moduleOf('承诺', [
        field('事项', 'TEXT', true, 'task'), { ...field('来源拜访', 'REFERENCE', true, 'meeting'), target: 'meeting' },
        field('期限', 'DATE', true, 'due'),
      ], 'promise'), readRole: '销售', writeRole: '销售', states: ['待办', '已完成'],
        reminder: { date: 'due', state: '待办', origin: { reference: 'meeting', state: '有效' } },
        actions: [{ name: '兑现承诺', from: '待办', to: '已完成', role: '销售', when: null }] },
    ],
  },
  {
    bdl: 1, name: '费用申请',
    modules: [{
      ...moduleOf('费用单', [field('用途', 'TEXT', true),
        { ...field('费用明细', 'DETAIL', true, 'amount'), total: 'cost', columns: [
          field('项目', 'TEXT', true), field('发生日期', 'DATE', true), field('金额', 'NUMBER', true, 'cost'),
        ] }, { ...field('费用类型', 'CHOICE'), options: ['差旅', '办公', '其他'] },
        field('备注', 'MEMO')], 'expense'),
      readRole: '*', writeRole: '员工', scope: 'DEPARTMENT', states: ['草稿', '待审核', '已通过'],
      actions: [
        { name: '提交', from: '草稿', to: '待审核', role: '员工', when: { field: 'amount', op: 'GT', value: '0' },
          approval: { approved: '已通过', steps: [
            { role: '主管', all: false, when: null },
            { role: '总经理', all: false, when: { field: 'amount', op: 'GT', value: '5000' } },
          ] } },
      ],
    }],
  },
  {
    bdl: 1, name: '物品借还',
    modules: [{
      ...moduleOf('物品台账', [field('物品名称', 'TEXT', true), field('期初数量', 'NUMBER', true, 'opening')], 'stock'),
      readRole: '仓管', writeRole: '仓管', scope: 'ALL',
    }, {
      ...moduleOf('借用登记', [{ ...field('物品', 'REFERENCE', true, 'item'), target: 'stock' }, field('借用人', 'TEXT', true),
        field('数量', 'NUMBER', true, 'quantity'), field('应还日期', 'DATE', true, 'due')], 'loan'),
      readRole: '仓管', writeRole: '仓管', scope: 'ALL', states: ['待发出', '借用中', '已结清'],
      reminder: { date: 'due', state: '借用中' },
      ledger: { resource: 'item', opening: 'opening', quantity: 'quantity', unit: '件', accounts: ['可用', '在外', '待检', '已转购'] },
      actions: [
        { name: '发出', from: '待发出', to: '借用中', role: '仓管', when: { field: 'quantity', op: 'GT', value: '0' },
          move: { from: '可用', to: '在外', partial: false } },
        { name: '归还', from: '借用中', to: '已结清', role: '仓管', when: null, move: { from: '在外', to: '待检', partial: true } },
        { name: '转购', from: '借用中', to: '已结清', role: '仓管', when: null, move: { from: '在外', to: '已转购', partial: true } },
      ],
    }],
  },
  {
    bdl: 1, name: '销售报价',
    modules: [
      { ...moduleOf('报价单', [
        field('报价编号', 'TEXT', true, 'code'), { ...field('客户', 'REFERENCE', true, 'client'), target: 'clients' },
        { ...field('原报价', 'REFERENCE', false, 'previous'), target: 'orders' },
        field('负责人', 'TEXT', true, 'owner'), field('业务日期', 'DATE', true, 'day'),
        field('单价', 'NUMBER', true, 'price'),
        { ...field('订单明细', 'DETAIL', true, 'items'), total: 'quantity', columns: [
          field('品名', 'TEXT', true, 'product'), field('数量', 'NUMBER', true, 'quantity'),
        ] },
        { ...field('报价金额', 'FORMULA', false, 'amount'), formula: { left: 'items', op: 'MULTIPLY', right: 'price' } },
        { ...field('成交单价', 'NUMBER', false, 'unitprice'), snapshot: { action: '客户接受', source: 'price' } },
        { ...field('应收金额', 'NUMBER', false, 'income'), snapshot: { action: '客户接受', source: 'amount' } },
        { ...field('成交归属', 'TEXT', false, 'rep'), snapshot: { action: '客户接受', source: 'owner' } },
        { ...field('成交日期', 'DATE', false, 'won'), snapshot: { action: '客户接受', source: 'day' } },
      ], 'orders'), readRole: '*', writeRole: '销售', scope: 'ALL', states: ['草稿', '待审核', '已批准', '已成交'],
        actions: [
          { name: '提交报价', from: '草稿', to: '待审核', role: '销售', when: { field: 'price', op: 'GT', value: '0' },
            approval: { approved: '已批准', steps: [
              { role: '主管', all: false, when: null },
              { role: '总经理', all: false, when: { field: 'amount', op: 'GT', value: '3500' } },
            ] } },
          { name: '退回改单', from: '已批准', to: '草稿', role: '销售', when: null },
          { name: '客户接受', from: '已批准', to: '已成交', role: '销售', when: { field: 'amount', op: 'GT', value: '0' } },
        ] },
      { ...moduleOf('到账', [
        field('到账编号', 'TEXT', true, 'code'), { ...field('客户', 'REFERENCE', true, 'client'), target: 'clients' }, field('到账金额', 'NUMBER', true, 'amount'),
      ], 'payments'), readRole: '*', writeRole: '财务', scope: 'ALL' },
      { ...moduleOf('核销单', [
        { ...field('成交单', 'REFERENCE', true, 'invoice'), target: 'orders' },
        { ...field('到账记录', 'REFERENCE', true, 'payment'), target: 'payments' },
        field('核销金额', 'NUMBER', true, 'amount'),
      ], 'receipts'), readRole: '*', writeRole: '财务', scope: 'ALL', states: ['待核销', '已核销'],
        actions: [{ name: '确认核销', from: '待核销', to: '已核销', role: '财务', when: null }],
        allocation: { demand: { reference: 'invoice', total: 'income', match: 'client' },
          supply: { reference: 'payment', total: 'amount', match: 'client' }, quantity: 'amount', unit: '元', creditLimit: 'credit' } },
      { ...moduleOf('客户额度', [
        field('客户编号', 'TEXT', true, 'code'), field('信用额度', 'NUMBER', true, 'credit'),
      ], 'clients'), readRole: '*', writeRole: '财务', scope: 'ALL' },
    ],
    reports: [{ id: 'sales', name: '月度成交', dimension: '负责人', monthly: true, ratio: null, metrics: [
      { name: '成交额', module: 'orders', measure: 'SUM', value: 'income', group: 'rep', date: 'won', state: null, unit: '元' },
    ] }],
  },
]
