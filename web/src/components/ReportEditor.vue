<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import request from '@/api/request'
import { ElMessage } from 'element-plus'

const props=defineProps<{modelValue:string;reportId:number;disabled:boolean}>()
const emit=defineEmits<{'update:modelValue':[value:string]}>()
const editor=ref<HTMLTextAreaElement>()
const question=ref(''), busy=ref(false), warning=ref('')
interface Reply {text:string;sources:{id:number;scope:string;title:string}[];partial:boolean}
const answer=ref<Reply>()
const preview=ref<{original:string;before:string;after:string;text:string}>()
const ready=computed(()=>!!props.reportId&&!props.disabled)
let version=0
function clear(){
  version++
  busy.value=false
  warning.value=''
  answer.value=undefined
  preview.value=undefined
}
watch(()=>props.reportId,()=>{clear();question.value=''},{flush:'sync'})
watch(()=>props.modelValue,()=>{
  const stale=busy.value||preview.value
  clear()
  if(stale)warning.value='正文已修改，旧建议已失效。'
},{flush:'sync'})
onBeforeUnmount(()=>{version++})
async function ask(rewrite:boolean){
  if(!ready.value||busy.value||!editor.value)return
  clear()
  const id=version, base=props.modelValue
  const {selectionStart:start,selectionEnd:end}=editor.value
  const selected=base.slice(start,end)
  if(rewrite&&(!selected.trim()||selected.length>4000)){
    warning.value='请在正文中选中 1 至 4000 字。'
    return
  }
  const prompt=question.value.trim()||(rewrite?'精简表达，保留事实和数字。':'')
  if(!prompt){warning.value='请输入想了解的进展。';return}
  busy.value=true
  try{
    const result=await request.post<unknown,Reply>('/assistant/report',{
      reportId:props.reportId,question:prompt,selection:rewrite?selected:null
    },{timeout:75000})
    if(id!==version||base!==props.modelValue)return
    if(rewrite)preview.value={original:selected,before:base.slice(0,start),after:base.slice(end),text:result.text}
    else answer.value=result
  }catch{if(id===version)warning.value='本次请求未完成，原文已保留，请稍后重试。'}
  finally{if(id===version)busy.value=false}
}
function apply(){
  const p=preview.value
  if(!p||!ready.value||p.before+p.original+p.after!==props.modelValue)return
  const next=p.before+p.text+p.after
  if(next.length>30000){warning.value='改写后超过 3 万字，请先精简。';return}
  clear()
  emit('update:modelValue',next)
  ElMessage.success('已替换选区，保存修改后写入历史')
}
</script>
<template>
  <textarea ref="editor" aria-label="报告正文" class="editor" :value="modelValue" rows="14"
    maxlength="30000" placeholder="正在生成报告…" @input="emit('update:modelValue',($event.target as HTMLTextAreaElement).value)"/>
  <div v-if="reportId" class="assist">
    <el-input v-model="question" maxlength="500" :disabled="busy" aria-label="追问或改写要求"
      placeholder="例如，新版发布进展如何？或选中文字后输入改写要求" @input="clear" />
    <div class="actions">
      <el-button :disabled="busy||!ready" @click="ask(false)">追问报告</el-button>
      <el-button :disabled="busy||!ready" @click="ask(true)">改写选区</el-button>
      <small v-if="busy" role="status">AI 正在处理…</small>
    </div>
    <small>追问使用已保存的报告、同范围周期任务标题和跟进摘要。改写只发送选区与要求，预览后再替换。</small>
    <p v-if="warning" role="alert">{{warning}}</p>
    <div v-if="answer">
      <p>{{answer.text}}</p>
      <small v-if="answer.partial">材料较长，本次仅使用部分记录。</small>
      <small v-if="!answer.sources.length">未匹配到可核对的任务。</small>
      <router-link v-for="s in answer.sources" :key="s.id" target="_blank" rel="noopener"
        :to="{path:'/tasks',query:{dockTask:(s.scope==='PERSONAL'?'p':'c')+s.id}}">{{s.title}} ↗</router-link>
    </div>
    <div v-if="preview">
      <h4>原文</h4><p>{{preview.original}}</p>
      <h4>改写预览</h4><p>{{preview.text}}</p>
      <el-button type="primary" :disabled="!ready" @click="apply">仅替换选区</el-button>
      <el-button @click="clear">保留原文</el-button>
    </div>
  </div>
</template>
<style scoped>
.editor{box-sizing:border-box;display:block;width:100%;resize:vertical;border:1px solid var(--el-border-color);border-radius:8px;padding:14px;font:inherit;line-height:1.65;color:inherit;background:var(--el-bg-color)}
.editor:focus{outline:1px solid var(--el-color-primary)}
.assist{margin:12px 0;padding:14px;background:var(--el-fill-color-light);border-radius:10px;overflow-wrap:anywhere}
.actions{display:flex;align-items:center;flex-wrap:wrap;margin:10px 0}
small{color:var(--el-text-color-secondary);line-height:1.6}
p{white-space:pre-wrap;line-height:1.65}
a{color:var(--el-color-primary);display:block;margin-top:6px}
</style>
