
const $=s=>document.querySelector(s), statusBox=$('[role=status]')
let token=''
function node(tag,text){const el=document.createElement(tag);el.textContent=text;return el}
async function api(path,options={}){
 const res=await fetch('/api/'+path,{...options,headers:{Authorization:'Bearer '+token,...options.headers}})
 if(res.status===401)throw Error('Invalid owner token.')
 if(res.status===429)throw Error('Limit reached. Check the library quota or try later.')
 if(!res.ok)throw Error(res.status===400?await res.text():'Request failed. Check the server and Codex login.')
 return res.json()
}
async function run(message,task){
 statusBox.textContent=message
 document.querySelectorAll('button,input').forEach(el=>el.disabled=true)
 try{await task();statusBox.textContent=''}catch(e){statusBox.textContent=e.message}
 finally{document.querySelectorAll('button,input').forEach(el=>el.disabled=false)}
}
$('#jd').onchange=e=>run('Comparing all resumes…',async()=>{
 const file=e.target.files[0]
 e.target.value=''
 if(!file)return
 const ranking=$('#ranking')
 ranking.replaceChildren()
 if(file.size>5242880)throw Error('Job description exceeds 5 MB.')
 const data=new FormData()
 data.append('file',file)
 const rows=await api('jobs/match',{method:'POST',body:data})
 if(!rows.length)ranking.append(node('p','Add a resume first.'))
 rows.forEach((row,i)=>{
  const item=node('article','')
  item.append(node('strong',(i+1)+'. '+row.filename+' · Score '+row.score.toFixed(4)),
              node('small','Cosine similarity '+row.semanticSimilarity.toFixed(4)),
              node('div',[row.name,row.email,row.phone].filter(Boolean).join(' · ')),
              node('b',row.skillMatchPercentage===null?'No required skills detected':'Skill coverage '+row.skillMatchPercentage+'%'),
              node('div','Matched: '+(row.matchingSkills.join(', ')||'None detected')),
              node('div','Missing from profile: '+(row.missingSkills.join(', ')||'None')))
  ranking.append(item)
 })
})
function show(files){
 $('#ranking').replaceChildren()
 $('ul').replaceChildren()
 for(const name of files){
  const item=node('li',name),remove=node('button','Remove')
  remove.onclick=()=>run('Removing…',async()=>show(await api('files?name='+encodeURIComponent(name),{method:'DELETE'})))
  item.append(remove);$('ul').append(item)
 }
}
$('aside input').onchange=e=>run('Extracting details with Codex and indexing…',async()=>{
 const files=Array.from(e.target.files);e.target.value=''
 for(const file of files){
  if(file.size>5242880)throw Error(file.name+' exceeds 5 MB.')
  const data=new FormData();data.append('file',file)
  show(await api('files',{method:'POST',body:data}))
 }
})
$('form').onsubmit=e=>{
 e.preventDefault()
 const question=$('textarea').value.trim(),mode=$('select').value
 run('Waiting for Codex…',async()=>{
  const result=await api('ask',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({question,mode})})
  const card=node('article','')
  const answer=node('p','')
  result.answer.split(/\*\*([^*]+)\*\*/g).forEach((part,i)=>answer.append(i%2?node('strong',part):part))
  card.append(node('b',result.route),node('h3',question),answer)
  const d=result.diagnostics
  const timing=node('details','')
  timing.append(node('summary',d.mode+' → '+result.route+' · '+d.selectedChunks+' excerpts · '+(d.totalMs/1000).toFixed(2)+' s'))
  const stats=['Decision: '+d.decision]
  if(d.indexedChunks!==null)stats.push('Selected '+d.selectedChunks+' of '+d.indexedChunks+' chunks (limit '+d.topK+', minimum cosine '+d.minCosine+')')
  stats.push('Routing: '+d.routingMs.toFixed(1)+' ms · Embedding: '+d.embeddingMs.toFixed(1)+' ms · Search: '+d.searchMs.toFixed(1)+' ms · Answer: '+d.llmMs.toFixed(1)+' ms')
  if(d.decision==='direct_answer')stats.push('Routing and answer generation shared one call, counted under Answer.')
  timing.append(node('p',stats.join('\n')))
  card.append(timing)
  result.sources.forEach((s,i)=>{
   const d=node('details','')
   d.append(node('summary','['+(i+1)+'] '+s.file+' · page '+s.page+' · cosine '+s.cosine.toFixed(3)),node('p',s.text));card.append(d)
  })
  $('#answers').prepend(card)
  if($('textarea').value.trim()===question)$('textarea').value=''
 })
}
$('#unlock').onclick=()=>run('Loading…',async()=>{
 token=$('#token').value.trim()
 $('#token').value=''
 show(await api('files'))
 $('#access').hidden=true
 $('#desk').hidden=false
})
$('#lock').onclick=()=>location.reload()
