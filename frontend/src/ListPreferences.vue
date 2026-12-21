<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { orderedFields, type Columns, type Field } from './platform'
import ColumnPicker from './ColumnPicker.vue'

const props = defineProps<{ fields: Field[]; storageKey: string | null; mobile: boolean; defaults: Columns }>()
const emit = defineEmits<{ change: [columns: Field[]] }>()
const dialog = ref<HTMLDialogElement>()
const editing = ref(false)
const columns = shallowRef<Columns>(props.defaults)
const error = ref('')
const selected = computed(() => orderedFields(props.fields, columns.value.order).filter(f => !columns.value.hidden.includes(f.id)))
function reset() {
  columns.value = props.defaults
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
    const order = orderedFields(props.fields, [...prior, ...props.defaults.order]).map(f => f.id)
    const hidden = props.fields.filter(f => !f.required &&
      (prior.has(f.id) ? saved.hidden : props.defaults.hidden).includes(f.id)).map(f => f.id)
    columns.value = { order, hidden }
    if (!selected.value.length) reset()
  } catch (e) {
    reset()
    error.value = `无法读取本机列设置，已恢复默认显示：${(e as Error).message}`
  }
}
watch(() => [props.storageKey, props.fields, props.mobile, props.defaults], () => {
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
      if (columns.value === props.defaults) localStorage.removeItem(props.storageKey)
      else localStorage.setItem(props.storageKey, JSON.stringify(columns.value))
      error.value = ''
    } catch (e) {
      error.value = `仅本次生效，无法保存到本机：${(e as Error).message}`
    }
  }
  emit('change', selected.value)
  dialog.value?.close()
}
</script>

<template>
  <button @click="show">列设置</button>
  <p v-if="error" role="alert" class="error">{{ error }}</p>
  <dialog v-if="editing" ref="dialog" @close="editing=false">
    <h2>{{ mobile ? '手机卡片' : '电脑列表' }} · 列设置</h2>
    <p>{{ storageKey ? '只保存在本机，电脑和手机分别设置。' : '彩排设置只在当前视图生效。' }}隐藏列不改变权限、表单、搜索或导出。</p>
    <ColumnPicker v-model="columns" :fields="fields" />
    <div class="actions">
      <button class="link" @click="reset">恢复默认</button>
      <button @click="dialog?.close()">取消</button>
      <button class="primary" :disabled="!selected.length" @click="apply">应用列设置</button>
    </div>
  </dialog>
</template>
