import {editReadGrant} from './read-permissions.js';
import {ApprovalClient} from './approval-client.js';
import {lucide} from './tree-icons.js';
const el=(tag,text,cls)=>{const n=document.createElement(tag);if(text!==undefined)n.textContent=text;if(cls)n.className=cls;return n;};
const kindName=s=>s.replaceAll('_',' ').replace(/\b\w/g,c=>c.toUpperCase());
export function installApprovalUI({api,button,only=null}){
  const dialog=el('dialog',undefined,'agent-approval-dialog');dialog.id='agent-approval-dialog';dialog.setAttribute('aria-labelledby','agent-approval-title');
  const title=el('h2','Agent database approvals');title.id='agent-approval-title';
  const error=el('p','','context-error');error.setAttribute('role','alert');
  const list=el('div'),close=el('button','Close');close.onclick=()=>dialog.close();
  dialog.append(title,el('p','Review the exact request and target. Dangerous and administrative operations require one-time approval.'),error,list,close);document.body.append(dialog);
  let active=null,opening=false,editing=false,requests=[],queued=[],refreshing=false;const deferred=new Set();
  const client=new ApprovalClient({api,reviewOnly:!!only,changed:(count,mode)=>{if(button){button.hidden=!!mode?.automatic;button.textContent=count?'Approvals ('+count+')':'Approvals';}},offer:id=>{if((!only||only===id)&&!deferred.has(id)&&!queued.includes(id)&&active!==id)queued.push(id);void present();},unavailable:e=>{error.textContent=e.message;for(const b of list.querySelectorAll('button'))b.disabled=true;}});
  const safely=fn=>async()=>{try{error.textContent='';await fn();}catch(e){error.textContent=e.message;}};
  // A button (after an optional main button, as a split) that opens a grouped menu. Arrow keys, Home/End and Escape
  // move and close. Choices that need a PROD confirmation show it inside the menu, never as a browser dialog.
  function menuButton({main,text,cls='',title,choices,headings={},align,pick}){
    const wrap=el('span',undefined,'approval-split'+(align==='right'?' align-right':'')),arrow=el('button',text,cls),menu=el('div',undefined,'approval-choice-menu');
    arrow.title=title;arrow.setAttribute('aria-label',title);arrow.setAttribute('aria-haspopup','menu');arrow.setAttribute('aria-expanded','false');menu.setAttribute('role','menu');menu.hidden=true;
    const dismiss=()=>{menu.hidden=true;arrow.setAttribute('aria-expanded','false');menu.querySelector('.approval-confirm')?.remove();};
    let group=null;
    for(const choice of choices){
      if(choice.group!==group){group=choice.group;if(menu.childElementCount)menu.append(el('hr'));if(headings[group])menu.append(el('div',headings[group],'approval-menu-heading'));}
      const item=el('button',undefined,'approval-menu-item');item.setAttribute('role','menuitem');item.dataset.choice=choice.id;item.setAttribute('aria-disabled',String(!choice.enabled));
      item.append(el('span',choice.label,'approval-menu-label'),el('small',choice.enabled?(choice.detail||''):(choice.reason||'Not available for this request'),'approval-menu-detail'));
      item.onclick=safely(async()=>{
        if(!choice.enabled)return;
        if(choice.confirm){
          menu.querySelector('.approval-confirm')?.remove();
          const strip=el('div',undefined,'approval-confirm'),yes=el('button','Confirm','approval-confirm-yes'),no=el('button','Cancel');strip.setAttribute('role','alert');
          yes.onclick=safely(async()=>{dismiss();await pick(choice,true);});no.onclick=()=>{strip.remove();item.focus();};
          strip.append(el('p',choice.confirm),yes,no);item.after(strip);yes.focus();return;
        }
        dismiss();await pick(choice,false);
      });
      menu.append(item);
    }
    arrow.onclick=()=>{if(menu.hidden){menu.hidden=false;arrow.setAttribute('aria-expanded','true');menu.querySelector('button[aria-disabled="false"]')?.focus();}else dismiss();};
    wrap.addEventListener('keydown',event=>{const items=[...menu.querySelectorAll('button')];if(event.key==='Escape'&&!menu.hidden){event.preventDefault();event.stopPropagation();dismiss();arrow.focus();}else if(['ArrowDown','ArrowUp','Home','End'].includes(event.key)&&!menu.hidden){event.preventDefault();let i=items.indexOf(document.activeElement);i=event.key==='Home'?0:event.key==='End'?items.length-1:(i+(event.key==='ArrowDown'?1:-1)+items.length)%items.length;items[i]?.focus();}});
    wrap.addEventListener('focusout',event=>{if(!wrap.contains(event.relatedTarget))dismiss();});
    if(main)wrap.append(main);wrap.append(arrow,menu);return wrap;
  }
  const json=(name,value)=>{const detail=el('details');detail.open=true;detail.append(el('summary',name),el('pre',JSON.stringify(value,null,2)));return detail;};
  function render(request){
    list.replaceChildren();list.dataset.job=JSON.stringify(request?.job??null);if(!request){list.append(el('p','No pending agent database requests.'));return;}
    const row=el('article',undefined,'approval-request');row.dataset.approval=request.id;
    const h=el('h3');h.append(lucide(request.type?.startsWith('connection_')?'plug':'terminal'),document.createTextNode(kindName(request.type||'live_sql')));
    if(request.currentMode&&request.currentMode.mode!=='default'){const chip=el('span',request.currentMode.label,'approval-mode-chip mode-'+request.currentMode.mode);chip.title='This agent session’s approval mode for this target';h.append(chip);}
    row.append(h);
    row.append(el('p','Agent: '+(request.agentName||request.agentId)+' · '+request.state),el('p',request.purpose||''),el('p',[request.repositoryName,request.project,request.environment,request.role,request.connectionName,request.database,request.schema].filter(Boolean).join(' · ')));
    if(request.environment){const environment=el('p','Environment: '+request.environment.toUpperCase(),'approval-environment');environment.dataset.environment=request.environment;row.append(environment);}
    if(request.operation)row.append(el('p','Category: '+request.operation.category+' · '+request.operation.reason),el('p',request.operation.limitations||''));
    if(request.reviewReason)row.append(el('p','Why this asks: '+request.reviewReason,'approval-review-reason'));
    if(request.safety)row.append(el('p','Statement check: '+({read:'verified read',change:'not a verified read',unknown:'could not be verified'}[request.safety.kind]||request.safety.kind)+(request.safety.reason&&request.safety.reason.toLowerCase()!=='verified read'?' — '+request.safety.reason:''),'approval-safety '+request.safety.kind));
    if(request.permissionScope)row.append(json('Exact reusable scope',request.permissionScope),el('p',request.identityNotice||''),el('p','Allow once ▾: rules for this exact statement, similar statements or (for SELECTs) all SELECT statements at the level you pick, for this session or until revoked in /dba → Permissions. The approval mode on the left applies to this whole agent session.'));
    for(const key of ['target','before','after'])if(request[key])row.append(json(key==='target'?'Exact target':key==='before'?'Current configuration':'Proposed configuration',request[key]));
    if(Array.isArray(request.statementCoverage)&&request.statementCoverage.length>1){
      const coverage=el('ol',undefined,'statement-coverage');coverage.setAttribute('aria-label','Statements in this script');
      for(const unit of request.statementCoverage){const li=el('li');const badge=el('span',unit.allowed?'Already allowed':'Needs approval','coverage-badge '+(unit.allowed?'allowed':'pending'));if(unit.rule)badge.title=unit.rule;li.append(badge,document.createTextNode(' '+unit.sql));coverage.append(li);}
      row.append(el('p','Statements in this script:'),coverage);
    }
    if(request.sql){const sql=el('textarea');sql.readOnly=true;sql.spellcheck=false;sql.value=request.sql;sql.setAttribute('aria-label','SQL awaiting approval');row.append(sql,json('Parameters',request.parameters),el('p',request.scopeNotice||''),el('p',request.transactionNotice||''));}
    if(request.job)row.append(json('Ephemeral test / execution status',request.job));
    if(request.state!=='awaiting_approval'){list.append(row);return;}
    const expires=el('p');expires.dataset.expires=request.expiresAt;row.append(expires);
    row.append(el('p','Choosing an approval action confirms the exact request, target, and displayed risks.'));
    const actions=el('div',undefined,'approval-actions');
    // The explicit approval click is the acknowledgement; rendering or dismissing is not.
    const done=async outcome=>{render(outcome);client.leases.delete(request.id);client.active=null;active=null;await refresh();await present();};
    const decide=async(action,extra={})=>done(await api('/approvals/'+request.id,'POST',{action,acknowledged:action!=='reject',...extra}));
    // A mode applies to this agent session. The prompt stays open (same lease) when the new mode doesn't cover this request.
    const setMode=async(choice,confirmed)=>{const outcome=await api('/approvals/'+request.id+'/mode','POST',{choice:choice.id,confirmed});if(outcome.state==='awaiting_approval')render(outcome);else await done(outcome);};
    const rule=async(choice,confirmed)=>{
      if(choice.id==='select:custom'){editing=true;try{await editReadGrant({api,identity:request.agentName||request.agentId,initial:{selectors:request.selectPermission?.selectors||[],lifetime:'mcp_session'},request,onSave:readGrant=>decide('allow_selects',{readGrant})});}finally{editing=false;}return;}
      await decide('rule',{choice:choice.id,confirmed});
    };
    const left=el('div',undefined,'approval-actions-left'),right=el('div',undefined,'approval-actions-right');
    if(request.modeChoices?.length){
      const mode=request.currentMode?.mode||'default';
      left.append(menuButton({text:({full:'Full Access',assisted:'Assisted Approvals'}[mode]||'Default Approvals')+' ▾',cls:'approval-mode-button mode-'+mode,
        title:'Approval mode for this agent session: '+(request.currentMode?.label||'Default Approvals'),choices:request.modeChoices,align:'left',pick:setMode,
        headings:{assisted:'Assisted Approvals — runs verified reads without asking',full:'Full Access — runs anything without asking'}}));
    }
    const reject=el('button','Deny','approval-deny');reject.onclick=safely(()=>decide('reject'));
    const once=el('button','Allow once','approval-allow-once');once.onclick=safely(()=>decide('approve_once'));
    const more=(request.allowChoices||[]).filter(c=>c.id!=='once');
    right.append(reject,more.length?menuButton({main:once,text:'▾',cls:'approval-allow-menu',title:'More ways to allow',choices:more,align:'right',pick:rule,
      headings:{select_session:'All SELECT statements · this session',select_always:'All SELECT statements · until revoked'}}):once);
    actions.append(left,right);
    row.append(actions);list.append(row);countdown();
  }
  function countdown(){for(const node of list.querySelectorAll('[data-expires]')){const seconds=Math.max(0,Math.ceil((Number(node.dataset.expires)-Date.now())/1000));node.textContent=seconds+' seconds remaining';if(!seconds)for(const b of list.querySelectorAll('button'))b.disabled=true;}}
  async function refresh(){
    if(refreshing)return;refreshing=true;
    try{requests=(await api('/approvals')).filter(r=>!only||r.id===only);if(button){const count=requests.filter(r=>r.state==='awaiting_approval').length;button.textContent=count?'Approvals ('+count+')':'Approvals';}
      if(active){const request=requests.find(r=>r.id===active);if(!request||request.state!=='awaiting_approval'){await client.release(active).catch(()=>{});active=null;render(request);}else if(dialog.open&&JSON.stringify(request.job??null)!==list.dataset.job){list.dataset.job=JSON.stringify(request.job??null);render(request);}}
    }finally{refreshing=false;}
  }
  async function present(force=false){
    if(opening||editing||document.hidden||document.querySelector('dialog[open]:not(#agent-approval-dialog)'))return;
    if(active&&!force)return;opening=true;
    try{
      await refresh();const pending=requests.filter(r=>r.state==='awaiting_approval').sort((a,b)=>a.createdAt-b.createdAt);
      const id=only??queued.find(id=>pending.some(r=>r.id===id))??(force?pending[0]?.id:null);
      if(!id){if(force){render(null);if(!dialog.open)dialog.showModal();}return;}
      const lease=await client.claim(id);active=id;queued=queued.filter(x=>x!==id);
      const latest=(await api('/approvals')).find(r=>r.id===id);
      if(!latest||latest.reviewRevision!==lease.reviewRevision){await client.release(id);active=null;throw new Error('Proposal changed. Open it again to review the updated details.');}
      render(latest);if(!dialog.open)dialog.showModal();
    }catch(e){error.textContent=e.message;if(force&&!dialog.open)dialog.showModal();}
    finally{opening=false;}
  }
  dialog.addEventListener('close',()=>{if(!editing&&active){deferred.add(active);void client.release(active).catch(()=>{});active=null;queued=[];}});
  if(button)button.onclick=safely(()=>{deferred.clear();return present(true);});
  const pendingLink=location.hash.match(/^#approval=([a-f0-9-]{36})$/);if(pendingLink){queued.push(pendingLink[1]);history.replaceState(null,'',location.pathname+location.search);}
  if(only)queued.push(only);
  const tick=setInterval(()=>{countdown();if(dialog.open&&!editing)void refresh().catch(e=>error.textContent=e.message);if(!active)void present();},1000);
  void client.ready.then(()=>present()).catch(e=>error.textContent=e.message);
  window.addEventListener('pagehide',()=>{clearInterval(tick);client.dispose();},{once:true});
  return {open:()=>present(true),dispose:()=>{clearInterval(tick);client.dispose();dialog.remove();}};
}
