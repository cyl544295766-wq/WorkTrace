<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'

const text = defineModel<string>({ required: true })
const props = defineProps<{ busy: boolean; warning: string; parent: string }>()
const emit = defineEmits<{ save: [keepOpen: boolean]; cancel: [] }>()
const input = ref<HTMLTextAreaElement>()
const count = computed(() => text.value.split(/\r?\n/).filter(line => line.trim()).length)
function focus() {
  input.value?.focus({ preventScroll: true })
  input.value?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
}
onMounted(focus)
watch(() => props.busy, busy => { if (!busy) focus() }, { flush: 'post' })
function handleKey(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229 || props.busy || e.repeat) return
  if (e.key === 'Escape') {
    e.preventDefault()
    emit('cancel')
  } else if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    if (!count.value) emit('cancel')
    else emit('save', !e.ctrlKey && !e.metaKey && count.value === 1)
  }
}
</script>

<template>
  <div class="child-editor" @click.stop @keydown.stop>
    <textarea ref="input" v-model="text" :readonly="busy" :aria-label="'为' + parent + '添加子任务'"
      :rows="Math.min(5, text.split('\n').length)" placeholder="输入标题，支持多行粘贴"
      @keydown="handleKey" />
    <div v-if="warning" role="alert" class="warning">{{ warning }}</div>
    <div class="child-controls">
      <span aria-live="polite">{{ busy ? '保存中…' : count > 1 ? '每行一项' : 'Enter 连续添加 · Esc 取消' }}</span>
      <button type="button" :disabled="busy" @click="emit('cancel')">取消</button>
      <button type="button" :disabled="busy || !count" class="save" title="保存并结束（Ctrl + Enter）"
        @click="emit('save', false)">{{ count > 1 ? '确认添加 ' + count + ' 条' : '保存' }}</button>
    </div>
  </div>
</template>

<style scoped>
.child-editor { margin: 7px 0 2px; padding: 6px; border: 1px solid #92bef6; border-radius: 9px;
  background: #f5f9ff; white-space: normal; font: 12px/1.5 system-ui; color: #4f6482; text-align: left; }
.child-editor:focus-within { border-color: #508be1; box-shadow: 0 0 0 2px #4084f51a; }
textarea { display: block; width: 100%; box-sizing: border-box; padding: 4px; resize: none;
  font: 14px/22px system-ui; border: 0; background: transparent; color: #19385f; outline: none; }
.child-controls { display: flex; gap: 4px; flex-wrap: wrap; justify-content: flex-end; align-items: center; margin-top: 4px; }
.child-controls span { margin-right: auto; }
button { background: transparent; border: 0; border-radius: 6px; font: inherit; color: inherit; padding: 5px 9px; cursor: pointer; }
button:hover { background: #dfebfc; }
button.save { color: white; background: #2368bf; }
button:disabled { opacity: .5; cursor: default; }
.warning { color: #a24714; overflow-wrap: anywhere; }
</style>
