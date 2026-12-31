<script setup lang="ts">
import {onBeforeUnmount,ref,useId,watch} from 'vue'

type Options={title:string,detail:string,label:string,danger?:boolean}
const id=useId(),dialog=ref<HTMLDialogElement>(),dismiss=ref<HTMLButtonElement>()
const prompt=ref<Options>()
let resolve:((accepted:boolean)=>void)|undefined
let disposed=false,sequence=0

function ask(options:Options):Promise<boolean>{
  if(disposed || resolve) return Promise.resolve(false)
  return new Promise<boolean>(done=>{
    resolve=done
    sequence++
    prompt.value={...options}
  })
}
function finish(accepted:boolean){
  if(!resolve) return
  const done=resolve
  resolve=undefined
  prompt.value=undefined
  if(dialog.value?.open) dialog.value.close?.()
  done(accepted)
}
function cancel():void{finish(false)}
watch(prompt,value=>{
  if(!value) return
  const el=dialog.value
  if(!el) return cancel()
  try{
    if(el.showModal) el.showModal()
    else el.open=true
    dismiss.value?.focus()
  }catch{cancel()}
},{flush:'post'})
onBeforeUnmount(()=>{disposed=true;cancel()})
defineExpose({ask,cancel})
</script>

<template>
  <dialog v-if="prompt" :key="sequence" ref="dialog" :aria-labelledby="id" :aria-describedby="id+'-detail'"
    @cancel.prevent="cancel" @close="$event.target===dialog && cancel()">
    <h2 :id="id">{{prompt.title}}</h2>
    <div :id="id+'-detail'" class="detail">{{prompt.detail}}</div>
    <div class="actions">
      <button ref="dismiss" type="button" autofocus @click="cancel">取消</button>
      <button type="button" class="primary" :class="{danger:prompt.danger}" @click="finish(true)">{{prompt.label}}</button>
    </div>
  </dialog>
</template>

<style scoped>
dialog{box-sizing:border-box;width:min(540px,calc(100vw - 32px));max-height:calc(100dvh - 32px);padding:clamp(16px,4vw,24px);border:0;border-radius:16px;color:#153d36;background:white;overflow-wrap:anywhere;line-height:1.65}
dialog[open]{display:flex;flex-direction:column;gap:16px}
dialog::backdrop{background:#0d292581}
h2{margin:0;font-size:1.2rem}
.detail{white-space:pre-line;overflow:auto;overscroll-behavior:contain;color:#36574f}
.actions{display:flex;flex-wrap:wrap;gap:10px;justify-content:flex-end;border-top:1px solid #dce9e5;padding-top:16px}
button.danger{background:#ad342e;border-color:#ad342e;color:white}
button.danger:hover{background:#902820}
@media(max-width:440px){button{flex:1 1 auto;min-height:44px}}
</style>
