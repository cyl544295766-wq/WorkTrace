<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import request from '@/api/request'
import { ElMessage } from 'element-plus'

const props=defineProps<{parent:number;title:string;scope:string}>()
const emit=defineEmits<{close:[];refresh:[id:number]}>()
const goal=ref(props.title), ticket=ref(''), error=ref('')
const rows=ref<{index:number;title:string;checked:boolean}[]>([])
const selected=computed(()=>rows.value.filter(r=>r.checked).map(({index,title})=>({index,title:title.trim()})))
const busy=ref(false), committing=ref(false)
let alive=true
onBeforeUnmount(()=>{alive=false})
function reset(){ticket.value='';rows.value=[];error.value=''}
async function preview(){
  if(busy.value||!goal.value.trim())return
  reset()
  busy.value=true
  try{
    const data=await request.post<unknown,{ticket:string;titles:string[]}>('/assistant/split',{
      parent:props.parent,scope:props.scope,goal:goal.value.trim()
    },{timeout:75000})
    if(!alive)return
    ticket.value=data.ticket
    rows.value=data.titles.map((title,index)=>({index,title,checked:false}))
  }catch{if(alive)error.value='生成失败，请检查模型配置、父任务和网络后重试。'}
  finally{if(alive)busy.value=false}
}
async function confirm(){
  if(busy.value||!ticket.value||!selected.value.length)return
  const titles=selected.value.map(x=>x.title)
  if(titles.some(t=>!t)||new Set(titles).size!==titles.length){error.value='请去掉空白或重复的标题。';return}
  busy.value=committing.value=true
  error.value=''
  try{
    const ids=await request.post<unknown,number[]>('/assistant/confirm',{
      ticket:ticket.value,choices:selected.value,confirmed:true
    },{timeout:30000})
    if(!alive)return
    ElMessage.success('已添加 '+ids.length+' 条子任务')
    emit('refresh',props.parent)
    emit('close')
  }catch{
    if(!alive)return
    ticket.value=''
    error.value='未确认保存成功。请先核对任务列表，避免重复添加。'
    emit('refresh',props.parent)
  }finally{if(alive)busy.value=committing.value=false}
}
</script>
<template>
  <el-dialog :model-value="true" title="AI 拆解任务" width="min(550px, 94vw)" :show-close="!committing"
    :close-on-click-modal="false" :close-on-press-escape="!committing" @close="emit('close')">
    <p>父任务 · {{title}}</p>
    <el-input v-model="goal" aria-label="拆解目标" type="textarea" :rows="2" maxlength="500" :disabled="busy" @input="reset" />
    <p>仅发送父任务标题与拆解目标给 AI。可修改并勾选，预览五分钟内有效。</p>
    <el-button :loading="busy&&!committing" :disabled="busy||!goal.trim()" @click="preview">{{ticket?'重新生成':'生成预览'}}</el-button>
    <div v-for="r in rows" :key="r.index" class="choice">
      <el-checkbox v-model="r.checked" :disabled="busy" :aria-label="'选择子任务 '+(r.index+1)" />
      <el-input v-model="r.title" :aria-label="'子任务 '+(r.index+1)" maxlength="100" :disabled="busy" />
    </div>
    <p v-if="error" role="alert">{{error}}</p>
    <template #footer>
      <el-button :disabled="committing" @click="emit('close')">取消</el-button>
      <el-button type="primary" :disabled="busy||!ticket||!selected.length" :loading="committing" @click="confirm">确认添加 {{selected.length}} 项</el-button>
    </template>
  </el-dialog>
</template>
<style scoped>
.choice{display:flex;gap:12px;align-items:center;margin-top:12px}
p{line-height:1.65;overflow-wrap:anywhere;margin:10px 0}
[role=alert]{color:var(--el-color-danger)}
</style>
