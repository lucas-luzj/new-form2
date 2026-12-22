import { field, moduleOf, type Definition } from './platform'

export const templates: Definition[] = [
  {
    bdl: 1, name: '客户跟进',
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
]
