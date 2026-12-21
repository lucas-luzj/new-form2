<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import type { Field } from './platform'

const props = defineProps<{ fields: Field[]; storageKey: string | null; mobile: boolean }>()
const emit = defineEmits<{ change: [columns: Field[]] }>()
const dialog = ref<HTMLDialogElement>()
const editing = ref(false)
const order = ref<Field[]>([])
const hidden = ref<string[]>([])
const error = ref('')
const selected = computed(() => order.value.filter(f => !hidden.value.includes(f.id)))
function reset() {
  order.value = [...props.fields]
  hidden.value = []
}
function load() {
  reset()
  error.value = ''
  if (!props.storageKey) return
  try {
    const raw = localStorage.getItem(props.storageKey)
    if (!raw) return
    const saved = JSON.parse(raw)
    if (!Array.isArray(saved?.order) || !Array.isArray(saved.hidden)) throw new Error('列设置格式不正确')
    const prior = new Set<string>(saved.order)
    const byId = new Map(props.fields.map(f => [f.id, f]))
    order.value = [...prior].map(id => byId.get(id)).filter((f): f is Field => !!f)
      .concat(props.fields.filter(f => !prior.has(f.id)))
    hidden.value = props.fields.filter(f => !f.required && saved.hidden.includes(f.id)).map(f => f.id)
    if (!selected.value.length) reset()
  } catch (e) {
    reset()
    error.value = `无法读取本机列设置，已恢复默认显示：${(e as Error).message}`
  }
}
watch(() => [props.storageKey, props.fields, props.mobile], () => {
  dialog.value?.close()
  load()
  emit('change', selected.value)
}, { immediate: true })
async function show() {
  load()
  editing.value = true
  await nextTick()
  dialog.value?.showModal()
}
function apply() {
  if (!selected.value.length) return
  if (props.storageKey) {
    try {
      localStorage.setItem(props.storageKey, JSON.stringify({ order: order.value.map(f => f.id), hidden: hidden.value }))
      error.value = ''
    } catch (e) {
      error.value = `仅本次生效，无法保存到本机：${(e as Error).message}`
    }
  }
  emit('change', selected.value)
  dialog.value?.close()
}
function move(index: number, offset: number) {
  const [field] = order.value.splice(index, 1)
  order.value.splice(index + offset, 0, field)
}
</script>

<template>
  <button @click="show">列设置</button>
  <p v-if="error" role="alert" class="error">{{ error }}</p>
  <dialog v-if="editing" ref="dialog" @close="editing=false">
    <h2>{{ mobile ? '手机卡片' : '电脑列表' }} · 列设置</h2>
    <p>{{ storageKey ? '只保存在本机，电脑和手机分别设置。' : '彩排设置只在当前视图生效。' }}隐藏列不改变权限、表单、搜索或导出。</p>
    <div v-for="(f,i) in order" :key="f.id" class="row-line">
      <label class="check"><input type="checkbox" :checked="!hidden.includes(f.id)" :disabled="f.required"
        @change="hidden=hidden.includes(f.id)?hidden.filter(id=>id!==f.id):[...hidden,f.id]">{{ f.label }}{{ f.required ? '（必填）' : '' }}</label>
      <button :aria-label="`上移${f.label}`" :disabled="i===0" @click="move(i,-1)">上移</button>
      <button :aria-label="`下移${f.label}`" :disabled="i===order.length-1" @click="move(i,1)">下移</button>
    </div>
    <p v-if="!selected.length" class="error">请至少保留一个字段。</p>
    <div class="actions">
      <button class="link" @click="reset">恢复默认</button>
      <button @click="dialog?.close()">取消</button>
      <button class="primary" :disabled="!selected.length" @click="apply">应用列设置</button>
    </div>
  </dialog>
</template>
