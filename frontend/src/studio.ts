export interface BorrowSpec {
  pattern: 'borrow-return@1'
  name: string | null
  item: string | null
  borrower: string | null
  partialReturn: boolean | null
  returnTo: 'INSPECTION' | 'AVAILABLE' | null
  purchase: boolean | null
  freeDays: number | null
  dayUnit: 'NATURAL' | 'WORKING' | null
  includeStart: boolean | null
  repeatRoute: 'REVIEW' | 'SAME_LIMIT' | null
  approver: string | null
}

export interface Preview {
  spec: BorrowSpec
  questions: { code: string; field: keyof BorrowSpec; message: string }[]
  summary: string
  cases: { first: boolean; days: number; baseline: string; candidate: string }[]
}

export const sample: BorrowSpec = {
  pattern: 'borrow-return@1', name: '样品借还', item: '灯具', borrower: '客户',
  partialReturn: true, returnTo: 'INSPECTION', purchase: true,
  freeDays: 3, dayUnit: 'NATURAL', includeStart: false, repeatRoute: 'REVIEW', approver: '主管',
}

export const examples = [
  { title: '样品借还', spec: sample },
  { title: '工具借还', spec: { ...sample, name: '工具借还', item: '工具', borrower: '员工', purchase: false,
    partialReturn: false, returnTo: 'AVAILABLE', freeDays: 7 } },
  { title: '口径待确认', spec: { ...sample, dayUnit: null, includeStart: null } },
] satisfies { title: string; spec: BorrowSpec }[]

export async function request<T>(path: string, body?: string, signal?: AbortSignal): Promise<T> {
  const response = await fetch(`/api/studio/${path}`, {
    method: body === undefined ? 'GET' : 'POST',
    headers: { 'Content-Type': 'application/json' },
    body, signal,
  })
  if (!response.headers.get('content-type')?.includes('application/json')) {
    throw new Error('无法连接设计服务，请检查后端是否已启动。')
  }
  const result = await response.json()
  if (!response.ok) throw new Error(result.message || `请求失败（${response.status}）`)
  return result
}
