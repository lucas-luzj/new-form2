<script setup lang="ts">
import type { ReleaseReview } from './platform'
defineProps<{ report: ReleaseReview }>()
</script>

<template>
  <p v-if="report.signoff">复核人：{{ report.signer }} · {{ report.signoff.decidedAt?.slice(0,19) }} · 同意：{{ report.signoff.note }}</p>
  <p>审阅时在途审批 {{ report.waiting }} 笔，原审批路线不变，办理时仍检查当前权限。</p>
  <div v-if="report.impacts?.length" class="notice">
    <b>对已有数据的影响</b>
    <ul>
      <li v-for="(impact, i) in report.impacts" :key="i">「{{ impact.module }}」{{ impact.item }}：{{ impact.effect }}（{{ impact.records }} 条记录）</li>
    </ul>
  </div>
  <h3>变更摘要</h3>
  <ul v-if="report.changes.length">
    <li v-for="(change, i) in report.changes" :key="i">{{ change }}</li>
  </ul>
  <p v-else>没有检测到主要业务规则变化。</p>
  <h3>案例回放 · {{ report.cases.length }}</h3>
  <p v-if="!report.cases.length" class="notice">尚未录制案例，本次未验证业务结果。</p>
  <section v-for="item in report.cases" :key="item.title" :class="item.differences.length ? 'notice' : 'rule'">
    <b>{{ item.title }} · {{ item.steps }} 步{{ item.differences.length ? '，结果有差异' : '与录制结果一致' }}</b>
    <p v-for="(line, i) in item.differences" :key="i">{{ line }}</p>
  </section>
</template>
