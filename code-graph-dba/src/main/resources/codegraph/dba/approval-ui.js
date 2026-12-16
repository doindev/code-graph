import {editReadGrant} from './read-permissions.js';
import {ApprovalClient} from './approval-client.js';
import {lucide} from './tree-icons.js';
const el=(tag,text,cls)=>{const n=document.createElement(tag);if(text!==undefined)n.textContent=text;if(cls)n.className=cls;return n;};
const kindName=s=>s.replaceAll('_',' ').replace(/\b\w/g,c=>c.toUpperCase());
export function installApprovalUI({api,button,only=null}){
  const dialog=el('dialog',undefined,'agent-approval-dialog');dialog.id='agent-approval-dialog';dialog.setAttribute('aria-labelledby','agent-approval-title');
  const title=el('h2','Agent database approvals');title.id='agent-approval-title';
  const error=el('p','','context-error');error.setAttribute('role','alert');
  // One scrolling area: the header (title, Close) and footer (decision buttons) stay put; only the body scrolls.
  const list=el('div'),close=el('button','Close','approval-close');close.onclick=()=>dialog.close();
  const header=el('header',undefined,'approval-header'),heading=el('div');heading.append(title,el('p','Review the exact request and target. Dangerous and administrative operations require one-time approval.'));header.append(heading,close);
  const body=el('div',undefined,'approval-body');body.append(error,list);
  const footer=el('footer',undefined,'approval-footer');footer.hidden=true;
  dialog.append(header,body,footer);document.body.append(dialog);
  let active=null,opening=false,editing=false,requests=[],queued=[],refreshing=false;const deferred=new Set();
  const client=new ApprovalClient({api,reviewOnly:!!only,changed:(count,mode)=>{if(button){button.hidden=!!mode?.automatic;button.textContent=count?'Approvals ('+count+')':'Approvals';}},offer:id=>{if((!only||only===id)&&!deferred.has(id)&&!queued.includes(id)&&active!==id)queued.push(id);void present();},unavailable:e=>{error.textContent=e.message;for(const b of [...list.querySelectorAll('button'),...footer.querySelectorAll('button')])b.disabled=true;}});
  const safely=fn=>async()=>{try{error.textContent='';await fn();}catch(e){error.textContent=e.message;}};
  // A button (after an optional main button, as a split) that opens a compact menu. Rows are what a choice covers;
  // columns are how long it lasts (or which mode), so the menu stays short enough never to scroll. It opens as a
  // popover, above the dialog's own scrolling body rather than inside it. One line at the bottom describes the
  // focused choice; a choice that needs a PROD confirmation shows it there, never as a browser dialog.
  function menuButton({main,text,cls='',title,rows,columns,top=[],bottom=[],note,align,pick,current}){
    const wrap=el('span',undefined,'approval-split'+(align==='right'?' align-right':'')),arrow=el('button',text,cls),menu=el('div',undefined,'approval-choice-menu');
    arrow.title=title;arrow.setAttribute('aria-label',title);arrow.setAttribute('aria-haspopup','menu');arrow.setAttribute('aria-expanded','false');
    menu.setAttribute('role','menu');menu.setAttribute('aria-label',title);menu.popover='auto';
    const describe=el('div',undefined,'approval-menu-describe');describe.setAttribute('aria-live','polite');
    const cell=(choice,text)=>{
      const b=el('button',text,'approval-menu-item');b.setAttribute('role','menuitem');b.dataset.choice=choice.id;b.setAttribute('aria-disabled',String(!choice.enabled));
      if(current&&choice.id===current)b.setAttribute('aria-current','true');
      const explain=()=>describe.replaceChildren(el('span',choice.enabled?(choice.detail||choice.label):(choice.reason||'Not available for this request')));
      b.addEventListener('focus',explain);b.addEventListener('mouseenter',explain);
      b.onclick=safely(async()=>{
        if(!choice.enabled)return;
        if(choice.confirm){
          const yes=el('button','Confirm','approval-confirm-yes'),no=el('button','Cancel');
          no.onclick=()=>{describe.classList.remove('approval-confirm');explain();b.focus();};
          yes.onclick=safely(async()=>{menu.hidePopover();await pick(choice,true);});
          describe.classList.add('approval-confirm');describe.setAttribute('role','alert');describe.replaceChildren(el('p',choice.confirm),yes,no);yes.focus();return;
        }
        menu.hidePopover();await pick(choice,false);
      });
      return b;
    };
    let rowIndex=0;
    const wide=choice=>{const b=cell(choice,choice.label);b.classList.add('wide');b.dataset.row=rowIndex++;b.dataset.col=0;return b;};
    for(const choice of top)menu.append(wide(choice));
    const grid=el('div',undefined,'approval-menu-grid');grid.style.setProperty('--columns',columns.length);
    grid.append(el('span'));for(const c of columns)grid.append(el('span',c.title,'approval-menu-column'));
    for(const row of rows){
      if(row.heading){grid.append(el('div',row.heading,'approval-menu-heading'));if(row.note)grid.append(el('div',row.note,'approval-menu-heading-note'));continue;}
      grid.append(el('span',row.label,'approval-menu-label'));
      columns.forEach((c,i)=>{const choice=row.cells[c.key];if(!choice){grid.append(el('span','—','approval-menu-none'));return;}const b=cell(choice,c.short||c.title);b.title=c.title;b.dataset.row=rowIndex;b.dataset.col=i;grid.append(b);});rowIndex++;
    }
    menu.append(grid);
    for(const choice of bottom)menu.append(wide(choice));
    if(note)menu.append(el('p',note,'approval-menu-note'));
    menu.append(describe);
    const items=()=>[...menu.querySelectorAll('button.approval-menu-item')];
    // Fixed position next to the button, above it when there is room, clamped to the window. Opened above, it is
    // anchored by its bottom edge, so a longer description or a confirmation grows upward, away from the button.
    const place=()=>{
      const r=arrow.getBoundingClientRect(),m=menu.getBoundingClientRect(),gap=6,margin=8;
      const left=align==='right'?Math.min(r.right,innerWidth-margin)-m.width:Math.max(margin,r.left);
      menu.style.left=Math.max(margin,Math.min(left,innerWidth-margin-m.width))+'px';
      if(r.top-gap-m.height>=margin||r.bottom+gap+m.height>innerHeight-margin){menu.style.top='auto';menu.style.bottom=(innerHeight-r.top+gap)+'px';}
      else{menu.style.bottom='auto';menu.style.top=(r.bottom+gap)+'px';}
    };
    new ResizeObserver(()=>{if(menu.matches(':popover-open'))place();}).observe(menu);
    menu.addEventListener('toggle',event=>{
      const open=event.newState==='open';arrow.setAttribute('aria-expanded',String(open));
      if(open){describe.classList.remove('approval-confirm');describe.removeAttribute('role');describe.replaceChildren(el('span','Choose an option to see what it allows.','muted'));place();(menu.querySelector('[aria-current="true"]')||items().find(b=>b.getAttribute('aria-disabled')==='false'))?.focus();}
      else if(menu.contains(document.activeElement)||document.activeElement===document.body)arrow.focus();
    });
    // The button is the popover's invoker, so clicking it while open closes it instead of light-dismissing and reopening.
    arrow.popoverTargetElement=menu;arrow.popoverTargetAction='toggle';
    // Arrow keys move through the grid: up/down to the nearest choice in the next row, left/right within the order.
    menu.addEventListener('keydown',event=>{
      const all=items(),i=all.indexOf(document.activeElement);if(i<0)return;
      const at=b=>({row:+b.dataset.row,col:+b.dataset.col}),here=at(all[i]);let next=null;
      if(event.key==='ArrowLeft')next=all[i-1];else if(event.key==='ArrowRight')next=all[i+1];
      else if(event.key==='Home')next=all[0];else if(event.key==='End')next=all[all.length-1];
      else if(event.key==='ArrowDown'||event.key==='ArrowUp'){
        const step=event.key==='ArrowDown'?1:-1,rows=[...new Set(all.map(b=>at(b).row))].sort((x,y)=>x-y),target=rows[rows.indexOf(here.row)+step];
        if(target!==undefined){const inRow=all.filter(b=>at(b).row===target);next=inRow.reduce((best,b)=>Math.abs(at(b).col-here.col)<Math.abs(at(best).col-here.col)?b:best,inRow[0]);}
      }
      if(next){event.preventDefault();next.focus();}
    });
    if(main)wrap.append(main);wrap.append(arrow,menu);return wrap;
  }
  // The server's ordered choices, laid out as rows (what it covers) by columns (how long / which mode).
  const lifetimeOf=id=>id.endsWith(':always')?'always':'session';
  function allowMenu(choices){
    const rows=[],byKey=new Map(),row=(key,label)=>{if(!byKey.has(key)){const r={label,cells:{}};byKey.set(key,r);rows.push(r);}return byKey.get(key);};
    let heading=null;const bottom=[];
    for(const c of choices){
      if(c.id==='select:custom'){bottom.push(c);continue;}
      const key=c.id.replace(/:(session|always)$/,'');
      if(key.startsWith('select:')&&!heading){heading={heading:'All SELECT statements'};rows.push(heading);}
      row(key,c.group==='exact'||c.group==='similar'?c.label.split(' · ')[0]:c.label).cells[lifetimeOf(c.id)]=c;
    }
    // When no SELECT rule can be used for this request, say why under the heading (each row repeats it on focus).
    const selects=choices.filter(c=>c.id.startsWith('select:')&&c.id!=='select:custom');
    if(heading&&selects.length&&selects.every(c=>!c.enabled)&&new Set(selects.map(c=>c.reason)).size===1)heading.note=selects[0].reason;
    return {rows,bottom,columns:[{key:'session',title:'This session'},{key:'always',title:'Until revoked'}]};
  }
  function modeMenu(choices){
    const rows=[],byLevel=new Map(),top=[];let saved=false;
    for(const c of choices){
      if(c.id==='mode:default'){top.push(c);continue;}
      const [,mode,level,life]=c.id.split(':');if(life==='always')saved=true;
      if(!byLevel.has(level)){byLevel.set(level,{label:c.label,cells:{}});rows.push(byLevel.get(level));}
      byLevel.get(level).cells[mode+':'+life]=c;
    }
    // Until-revoked columns appear only when this connection allows saved modes.
    const columns=[{key:'assisted:session',title:'Assisted · this session',short:'Assisted'},{key:'full:session',title:'Full Access · this session',short:'Full Access'}];
    if(saved)columns.push({key:'assisted:always',title:'Assisted · until revoked',short:'Assisted'},{key:'full:always',title:'Full Access · until revoked',short:'Full Access'});
    return {rows,top,columns,note:'Assisted runs verified reads without asking; everything else still asks. Full Access runs anything without asking.'};
  }
  const json=(name,value)=>{const detail=el('details');detail.open=true;detail.append(el('summary',name),el('pre',JSON.stringify(value,null,2)));return detail;};
  function render(request){
    list.replaceChildren();footer.replaceChildren();footer.hidden=true;list.dataset.job=JSON.stringify(request?.job??null);if(!request){list.append(el('p','No pending agent database requests.'));return;}
    const row=el('article',undefined,'approval-request');row.dataset.approval=request.id;
    const h=el('h3');h.append(lucide(request.type?.startsWith('connection_')?'plug':'terminal'),document.createTextNode(kindName(request.type||'live_sql')));
    if(request.currentMode&&request.currentMode.mode!=='default'){const chip=el('span',request.currentMode.label,'approval-mode-chip mode-'+request.currentMode.mode);chip.title='This agent session’s approval mode for this target';h.append(chip);}
    row.append(h);
    // Summary first: where it runs, who asks and why it needs you; then the SQL; then the fine print, folded.
    const where=el('p',undefined,'approval-target');
    if(request.environment){const environment=el('span',request.environment.toUpperCase(),'approval-environment');environment.dataset.environment=request.environment;where.append(environment);}
    where.append(document.createTextNode([request.connectionName,request.database,request.schema!==request.database?request.schema:null].filter(Boolean).join(' · ')||'—'));
    const context=[request.repositoryName,request.project,request.role].filter(Boolean).join(' · ');
    if(context)where.append(el('span',context,'approval-context'));
    row.append(where);
    const who=el('p',undefined,'approval-agent');who.append(el('strong',request.agentName||request.agentId||'Agent'));
    if(request.purpose)who.append(document.createTextNode(' — '+request.purpose));
    if(request.state!=='awaiting_approval')who.append(document.createTextNode(' · '+request.state));
    row.append(who);
    if(request.reviewReason)row.append(el('p','Why this asks: '+request.reviewReason,'approval-review-reason'));
    if(request.safety)row.append(el('p','Statement check: '+({read:'verified read',change:'not a verified read',unknown:'could not be verified'}[request.safety.kind]||request.safety.kind)+(request.safety.reason&&request.safety.reason.toLowerCase()!=='verified read'?' — '+request.safety.reason:''),'approval-safety '+request.safety.kind));
    if(request.sql){
      const sql=el('pre',request.sql,'approval-sql');sql.setAttribute('aria-label','SQL awaiting approval');row.append(sql);
      const parameters=request.parameters;if(parameters&&(Array.isArray(parameters)?parameters.length:Object.keys(parameters).length))row.append(json('Parameters',parameters));
    }
    if(Array.isArray(request.statementCoverage)&&request.statementCoverage.length>1){
      const coverage=el('ol',undefined,'statement-coverage');coverage.setAttribute('aria-label','Statements in this script');
      for(const unit of request.statementCoverage){const li=el('li');const badge=el('span',unit.allowed?'Already allowed':'Needs approval','coverage-badge '+(unit.allowed?'allowed':'pending'));if(unit.rule)badge.title=unit.rule;li.append(badge,document.createTextNode(' '+unit.sql));coverage.append(li);}
      row.append(el('p','Statements in this script:','approval-coverage-heading'),coverage);
    }
    // Connection proposals: the configuration change is the substance of the request, so it stays visible.
    for(const key of ['before','after'])if(request[key])row.append(json(key==='before'?'Current configuration':'Proposed configuration',request[key]));
    if(request.job)row.append(json('Ephemeral test / execution status',request.job));
    const technical=el('details',undefined,'approval-technical');technical.append(el('summary','Technical details'));
    if(request.operation)technical.append(el('p','Category: '+request.operation.category+' · '+request.operation.reason),el('p',request.operation.limitations||''));
    if(request.permissionScope)technical.append(json('Exact reusable scope',request.permissionScope),el('p',request.identityNotice||''),el('p','Allow once ▾: rules for this exact statement, similar statements or (for SELECTs) all SELECT statements at the level you pick, for this session or until revoked in /dba → Permissions. The approval mode on the left applies to this whole agent session.'));
    if(request.target)technical.append(json('Exact target',request.target));
    for(const notice of [request.scopeNotice,request.transactionNotice])if(notice)technical.append(el('p',notice));
    if(technical.children.length>1)row.append(technical);
    if(request.state!=='awaiting_approval'){list.append(row);return;}
    const expires=el('span');expires.dataset.expires=request.expiresAt;
    const note=el('p',undefined,'approval-fineprint');note.append(expires,document.createTextNode(' · Choosing an approval action confirms the exact request, target, and displayed risks.'));
    row.append(note);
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
        title:'Approval mode for this agent session: '+(request.currentMode?.label||'Default Approvals'),align:'left',pick:setMode,current:request.currentMode?.id?['mode',request.currentMode.mode,request.currentMode.level,request.currentMode.lifetime==='until_revoked'?'always':'session'].join(':'):'mode:default',...modeMenu(request.modeChoices)}));
    }
    const reject=el('button','Deny','approval-deny');reject.onclick=safely(()=>decide('reject'));
    const once=el('button','Allow once','approval-allow-once');once.onclick=safely(()=>decide('approve_once'));
    const more=(request.allowChoices||[]).filter(c=>c.id!=='once');
    right.append(reject,more.length?menuButton({main:once,text:'▾',cls:'approval-allow-menu',title:'More ways to allow',align:'right',pick:rule,...allowMenu(more)}):once);
    actions.append(left,right);
    list.append(row);footer.append(actions);footer.hidden=false;countdown();
  }
  function countdown(){for(const node of list.querySelectorAll('[data-expires]')){const seconds=Math.max(0,Math.ceil((Number(node.dataset.expires)-Date.now())/1000));node.textContent=seconds+' seconds remaining';if(!seconds)for(const b of [...list.querySelectorAll('button'),...footer.querySelectorAll('button')])b.disabled=true;}}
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
