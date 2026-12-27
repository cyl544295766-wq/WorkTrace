// Only measure foreground time for a visit initiated by this tab's portal exchange.
;(()=>{
 let state
 try{state=JSON.parse(sessionStorage.getItem('lifedock.visit'))}catch{return}
 if(!state||!state.id||window!==top)return
 const hub=location.protocol+'//'+location.hostname
 if(state.hub!==hub&&!(state.hub===hub+':5173'&&['127.0.0.1','localhost'].includes(location.hostname)))return
 let tick=0
 const stop=()=>{clearInterval(timer);sessionStorage.removeItem('lifedock.visit')}
 const timer=setInterval(async()=>{
   try{
    const raw=localStorage.getItem(state.key)
    if(!raw||Date.now()-state.at>43200000||state.user&&String(state.user)!==String(state.key==='worktrace:user'?JSON.parse(raw).user?.id:JSON.parse(raw).id))return stop()
    if(document.hidden||!document.hasFocus()){tick=0;return}
    if(++tick<3)return
    tick=0
    const r=await fetch(state.hub+'/sso/pulse',{method:'POST',credentials:'include',redirect:'error',headers:{'X-MyHub':'1','Content-Type':'application/json'},body:JSON.stringify({id:state.id})})
    if(r.status===403||r.status===401)stop()
   }catch{tick=0}
 },10000)
})()
