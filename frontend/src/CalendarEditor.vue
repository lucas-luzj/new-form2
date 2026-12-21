<script setup lang="ts">
import type { WorkCalendar } from './platform'

const calendar = defineModel<WorkCalendar | null>()
const year = new Date().getFullYear()
function dates(event: Event) {
  return (event.target as HTMLTextAreaElement).value.trim().split(/[,，\s]+/).filter(Boolean)
}
</script>

<template>
  <button class="link" @click="calendar=calendar ? null : {firstYear:year,lastYear:year,weekdays:[1,2,3,4,5],holidays:[],extraDays:[],offset:0}">
    {{ calendar ? '停用工作日历' : '启用工作日历' }}
  </button>
  <div v-if="calendar" class="rule">
    <p>以所选日期为起点，顺延时不含起始日。填 0 则仅将休息日推至下一个工作日。可在「规则试算」查看截止日。</p>
    <div class="grid">
      <label>维护起始年<input v-model.number="calendar.firstYear" type="number" min="1" max="9999"></label>
      <label>维护结束年<input v-model.number="calendar.lastYear" type="number" min="1" max="9999"></label>
      <label>顺延工作日数<input v-model.number="calendar.offset" type="number" min="0" max="365"></label>
      <div class="row-line full">
        <label v-for="(day,i) in ['一','二','三','四','五','六','日']" :key="day" class="check">
          <input v-model="calendar.weekdays" type="checkbox" :value="i+1">周{{ day }}
        </label>
      </div>
      <label>休假日期<textarea :value="calendar.holidays.join('\n')" @change="calendar.holidays=dates($event)" rows="3" placeholder="YYYY-MM-DD，可粘贴多行"></textarea></label>
      <label>补班日期<textarea :value="calendar.extraDays.join('\n')" @change="calendar.extraDays=dates($event)" rows="3" placeholder="YYYY-MM-DD，可粘贴多行"></textarea></label>
    </div>
    <p>请核实每年的休假、补班安排。日期和计算结果都须在维护范围内；发布后按新日历重算待办，不改原始日期。</p>
  </div>
</template>
