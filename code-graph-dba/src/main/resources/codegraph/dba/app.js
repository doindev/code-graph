// Simplified DBA page: repositories and their connections, remembered permissions, MCP activity and settings.
// Connection editing, driver downloads and approval prompts reuse the shared modules.
import {approvalHeaders} from './approval-client.js';
import {connectionEditor} from './connection-editor.js';
import {installApprovalUI} from './approval-ui.js';
import {installDriverDownloadSettings} from './driver-download-settings.js';
import {readGrantSummary} from './read-permissions.js';
import {lucide} from './tree-icons.js';

const $=id=>document.getElementById(id);
const el=(tag,text,cls)=>{const n=document.createElement(tag);if(text!==undefined&&text!==null)n.textContent=text;if(cls)n.className=cls;return n;};
const ENVIRONMENTS=['DEV','TEST','STAGE','PROD'];
let csrf='',view={repositories:[],unassigned:[]},toastTimer=0;

async function api(path,method='GET',body){
  const response=await fetch('/api/dba'+path,{method,credentials:'same-origin',headers:{'Content-Type':'application/json','X-Dba-CSRF':csrf,...approvalHeaders(path)},body:body===undefined?undefined:JSON.stringify(body)});
  const data=await response.json().catch(()=>({}));
  if(!response.ok){
    if(response.status===403&&data.error==='DBA session expired'){const session=await api('/bootstrap','POST',{});csrf=session.csrf;return api(path,method,body);}
    const failure=new Error(data.error||'Request failed');failure.status=response.status;throw failure;
  }
  return data;
}
function toast(message){$('toast').textContent=message;$('toast').hidden=false;clearTimeout(toastTimer);toastTimer=setTimeout(()=>$('toast').hidden=true,6000);}
const safe=fn=>(...args)=>{if(args[0]?.type==='submit')args[0].preventDefault();return Promise.resolve().then(()=>fn(...args)).catch(e=>toast(e.message));};
function button(text,action,{title,cls}={}){const b=el('button',text,cls);b.type='button';if(title)b.title=title;b.onclick=safe(action);return b;}
// Icon-only refresh: the title and aria-label carry the name; the icon spins while it reloads.
function refreshButton(action,title='Refresh',b=el('button',null,'icon-button')){
  b.type='button';b.title=title;b.setAttribute('aria-label',title);b.replaceChildren(lucide('refresh-cw'));
  b.onclick=safe(async()=>{b.classList.add('spinning');b.disabled=true;try{await action();}finally{b.classList.remove('spinning');b.disabled=false;}});return b;
}
const when=ms=>ms?new Date(ms).toLocaleString():'—';
const bytes=n=>n>=1<<30?(n/(1<<30)).toFixed(1)+' GiB':n>=1<<20?(n/(1<<20)).toFixed(1)+' MiB':n>=1024?(n/1024).toFixed(0)+' KiB':n+' B';

// ---- Navigation -------------------------------------------------------------------------------
const loaders={repositories:loadRepositories,permissions:loadPermissions,activity:()=>loadActivity(true),settings:loadSettings};
function show(section){
  for(const b of document.querySelectorAll('#sections button')){if(b.dataset.section===section)b.setAttribute('aria-current','page');else b.removeAttribute('aria-current');}
  for(const page of document.querySelectorAll('.page'))page.hidden=page.id!==section;
  history.replaceState(null,'','#'+section);
  return loaders[section]();
}
for(const b of document.querySelectorAll('#sections button'))b.onclick=safe(()=>show(b.dataset.section));

// ---- Repositories and connections -------------------------------------------------------------
const editor=connectionEditor({api,toast,saved:()=>loadRepositories(),csrf:()=>csrf});
let connectionRules=null;const openRules=new Set();
async function loadRepositories(){
  view=await api('/repositories');
  // Best effort: the per-connection rule counts and sections; the repository list still loads if this fails.
  try{connectionRules=await collectRules();}catch{connectionRules=null;}
  $('repositories-warning').hidden=!view.warning;$('repositories-warning').textContent=view.warning||'';
  const list=$('repository-list');list.replaceChildren();
  if(!view.repositories.length){
    const empty=el('div',null,'empty');empty.append(el('p','No repositories yet. Add the application repository or directory your agents work in, then add its database connections.'));
    empty.append(button('Add repository',()=>editRepository(),{cls:'primary'}));list.append(empty);
  }
  for(const repo of view.repositories)list.append(repositoryCard(repo));
  $('unassigned').hidden=!view.unassigned?.length;
  const unassigned=$('unassigned-list');unassigned.replaceChildren();
  for(const profile of view.unassigned??[])unassigned.append(connectionRow(profile,null));
}
function repositoryCard(repo){
  const card=el('article',null,'repository');card.dataset.repository=repo.id;
  const head=el('header');const title=el('div');title.append(el('h2',repo.name),el('code',repo.path,'path'));
  const actions=el('div',null,'actions');
  actions.append(button('Add connection',()=>editor.open(null,{repositoryId:repo.id}),{cls:'primary'}),button('Rename',()=>editRepository(repo)),
    button('Install skill',()=>skillAction('install','claude,copilot,codex',repo.id,false),{title:'Add the code-graph agent skill to this repository (.claude, .github and .agents skills folders) so the team can commit it'}),
    button('Remove',async()=>{if((repo.connections??[]).length){toast('Remove or reassign this repository’s connections first.');return;}if(!confirm('Remove repository '+repo.name+'?'))return;await api('/repositories/'+repo.id,'DELETE');await loadRepositories();},{cls:'danger'}));
  head.append(title,actions);card.append(head);
  const connections=repo.connections??[];
  if(!connections.length)card.append(el('p','No connections yet. Agents will see this repository with no databases.','muted'));
  for(const env of ENVIRONMENTS){
    const group=connections.filter(c=>(c.environment||'').toUpperCase()===env);if(!group.length)continue;
    const section=el('section',null,'environment env-'+env.toLowerCase());section.append(el('h3',env));
    for(const profile of group)section.append(connectionRow(profile,repo));card.append(section);
  }
  return card;
}
function connectionRow(profile,repo){
  const row=el('div',null,'connection');
  const info=el('div');const name=el('strong',profile.name);info.append(name);
  const meta=[profile.templateId||profile.transport||'jdbc',profile.defaultSchema&&('schema '+profile.defaultSchema)].filter(Boolean).join(' · ');
  info.append(el('span',' '+meta,'muted'));
  if(profile.readOnly)info.append(el('span','Writes blocked','badge'));
  if(profile.notes)info.append(el('div',profile.notes,'notes'));
  const actions=el('div',null,'actions');
  actions.append(button('Test',()=>editor.testSaved(profile)),button('Edit',()=>editor.open(profile)));
  if(repo&&view.repositories.length>1){
    const move=el('select');move.title='Move to another repository';move.append(new Option('Move to…',''));
    for(const other of view.repositories)if(other.id!==repo.id)move.append(new Option(other.name,other.id));
    move.onchange=safe(async()=>{if(!move.value)return;await api('/connections/'+profile.id+'/assignment','PUT',{repositoryId:move.value,environment:profile.environment});await loadRepositories();});
    actions.append(move);
  }
  actions.append(button('Delete',async()=>{if(!confirm('Delete connection '+profile.name+'? Its saved credentials are removed too.'))return;await api('/connections/'+profile.id,'DELETE');await loadRepositories();},{cls:'danger'}));
  const panel=el('div',null,'connection-rules');panel.hidden=!openRules.has(profile.id);
  if(connectionRules){
    const count=connectionRules.agents.reduce((n,a)=>n+[...a.rules,...a.sessionModes].filter(r=>r.on.includes(profile.id)).length,0);
    const toggle=button('Rules'+(count?' ('+count+')':''),()=>{panel.hidden=!panel.hidden;if(panel.hidden)openRules.delete(profile.id);else{openRules.add(profile.id);renderConnectionRules(panel,profile);}toggle.setAttribute('aria-expanded',String(!panel.hidden));},{title:'Rules and approval modes that let agents run statements on this connection without asking'});
    toggle.setAttribute('aria-expanded',String(!panel.hidden));actions.prepend(toggle);
    if(!panel.hidden)renderConnectionRules(panel,profile);
  }
  row.append(info,actions);const block=el('div',null,'connection-block');block.append(row,panel);return block;
}
function editRepository(repo=null){
  const dialog=$('repository-dialog'),form=$('repository-form');form.reset();$('repository-error').textContent='';
  $('repository-dialog-title').textContent=repo?'Rename repository':'Add repository';
  form.elements.path.value=repo?.path??'';form.elements.path.readOnly=!!repo;form.elements.name.value=repo?.name??'';
  $('repository-browse').hidden=!!repo;dialog.returnValue='';dialog.showModal();
  form.onsubmit=async event=>{
    if(event.submitter?.value!=='save')return;event.preventDefault();
    try{
      const body={path:form.elements.path.value.trim(),name:form.elements.name.value.trim()};
      if(repo)await api('/repositories/'+repo.id,'PUT',{name:body.name});else await api('/repositories','POST',body);
      dialog.close();await loadRepositories();
    }catch(e){$('repository-error').textContent=e.message;}
  };
}
$('add-repository').onclick=()=>editRepository();
// Folder picker: the same picker as the graph page's "Add project" (same listing, layout and repo badges).
let browsePath=null;
function browseRow(icon,name,cls){const row=document.createElement('li');row.className=cls;const i=document.createElement('span');i.className='folder-icon';i.textContent=icon;const n=document.createElement('span');n.className='browse-name';n.textContent=name;row.append(i,n);return row;}
async function openBrowse(path){
  const error=$('browse-error');
  let listing;
  try{listing=await api('/browse'+(path?'?path='+encodeURIComponent(path):''));}
  catch(e){if(!$('browse-overlay').open){$('repository-error').textContent=e.message;return;}error.textContent=e.message;error.hidden=false;return;}
  error.hidden=true;browsePath=listing.path;$('browse-path').textContent=listing.path;
  const list=$('browse-list');list.replaceChildren();
  if(listing.parent){const up=browseRow('↰','..','browse-entry browse-up');up.onclick=()=>openBrowse(listing.parent);list.append(up);}
  for(const entry of listing.entries||[]){
    const row=browseRow('📁',entry.name,'browse-entry');
    if(entry.looksLikeRepo){const badge=document.createElement('span');badge.className='repo-badge';badge.textContent='repo';row.append(badge);}
    row.onclick=()=>openBrowse(entry.path);list.append(row);
  }
  if(!(listing.entries||[]).length){const empty=document.createElement('li');empty.className='browse-empty';empty.textContent='no subdirectories';list.append(empty);}
  if(!$('browse-overlay').open)$('browse-overlay').showModal();
}
$('repository-browse').onclick=()=>{$('repository-error').textContent='';openBrowse($('repository-form').elements.path.value.trim()||null);};
$('browse-cancel').onclick=()=>$('browse-overlay').close();
$('browse-overlay').onclick=event=>{if(event.target===$('browse-overlay'))$('browse-overlay').close();};
$('browse-add').onclick=()=>{
  if(!browsePath)return;const form=$('repository-form');form.elements.path.value=browsePath;
  $('browse-overlay').close();form.elements.name.focus();
};

// ---- Permissions ------------------------------------------------------------------------------
function describeRule(policy,names=new Map()){
  const scope=policy.scope??{};
  if(policy.kind==='approval_mode'){
    const name=scope.connectionName||names.get(scope.connectionId)||scope.connectionId;
    const target=policy.level==='session'?'Every connection':[name,policy.level!=='connection'?scope.database:null,policy.level==='schema'?scope.schema:null].filter(Boolean).join(' · ');
    return {kind:(policy.mode==='full'?'Full Access':'Assisted Approvals')+' ('+({schema:'schema',database:'database',connection:'connection',session:'every connection'}[policy.level]||policy.level)+')',target,
      what:policy.mode==='full'?'Runs anything without asking':'Runs verified reads (SELECT, EXPLAIN, SHOW) without asking; everything else asks'};
  }
  const target=[scope.connectionName||names.get(scope.connectionId)||scope.connectionId,scope.database,scope.schema].filter(Boolean).join(' · ');
  // Saved statement rules record how they match and how long they last, not the button that created them.
  const action=policy.action||(policy.match==='exact'?(policy.lifetime==='mcp_session'?'session_exact':'always_exact'):policy.match==='category'?(policy.lifetime==='mcp_session'?'session_similar':'always_similar'):'');
  const kind={always_exact:'This exact statement (always)',session_exact:'This exact statement (this session)',always_similar:'Similar statements (always)',session_similar:'Similar statements (this session)'}[action]||action||'Statement rule';
  return {kind,target,what:policy.statement||policy.category||policy.operation?.category||''};
}
// Each live agent session: its client, when it started and expires, and its approval mode, which the user can change
// here (including back from Full Access). Agents can never change a mode.
function modeForm(agent,session,connections){
  const form=el('form',null,'mode-form');
  const select=(label,options)=>{const l=el('label',label),sel=el('select');for(const [v,t] of options){const o=el('option',t);o.value=v;sel.append(o);}l.append(sel);form.append(l);return sel;};
  const mode=select('Mode',[['default','Default Approvals — remove all of this session’s modes'],['assisted','Assisted Approvals — verified reads run without asking'],['full','Full Access — anything runs without asking']]);
  const level=select('Applies to',[['schema','One schema'],['database','One database'],['connection','One connection'],['session','Every connection (this session only)']]);
  const connection=select('Connection',connections.map(c=>[c.id,c.name+(c.environment?' ('+c.environment+')':'')]));
  const dbLabel=el('label','Database'),database=el('input');database.required=false;dbLabel.append(database);form.append(dbLabel);
  const schemaLabel=el('label','Schema'),schema=el('input');schemaLabel.append(schema);form.append(schemaLabel);
  const lifetime=select('Lasts',[['mcp_session','This session'],['until_revoked','Until revoked (only if the connection allows it)']]);
  const apply=el('button','Apply','primary');apply.type='submit';
  const confirmBox=el('div',null,'approval-confirm');confirmBox.hidden=true;confirmBox.setAttribute('role','alert');
  form.append(apply,confirmBox);
  const sync=()=>{const d=mode.value==='default',all=level.value==='session';level.parentElement.hidden=d;connection.parentElement.hidden=d||all;lifetime.parentElement.hidden=d||all;dbLabel.hidden=d||!['schema','database'].includes(level.value);schemaLabel.hidden=d||level.value!=='schema';confirmBox.hidden=true;};
  mode.onchange=sync;level.onchange=sync;sync();
  const payload=()=>{const p={mode:mode.value};if(mode.value==='default')return p;p.level=level.value;p.lifetime=level.value==='session'?'mcp_session':lifetime.value;
    if(level.value!=='session')p.connectionId=connection.value;if(['schema','database'].includes(level.value))p.database=database.value.trim();if(level.value==='schema')p.schema=schema.value.trim();return p;};
  const send=async confirmed=>{await api('/agents/'+agent.id+'/sessions/'+session.label+'/mode','POST',confirmed?{...payload(),confirmed:true}:payload());toast('Approval mode changed');await loadPermissions();};
  form.onsubmit=safe(async()=>{
    const p=payload();
    // Full Access on PROD: the server words the warning; it is confirmed here, never in a browser dialog.
    if(p.mode==='full'){const {confirm:text}=await api('/approval-modes/confirmation','POST',p);if(text){confirmBox.replaceChildren(el('p',text),button('Confirm',()=>send(true),{cls:'danger'}),button('Cancel',()=>{confirmBox.hidden=true;}));confirmBox.hidden=false;return;}}
    await send(false);
  });
  return form;
}
function sessionsPanel(agent,sessions,data,connectionId){
  const box=el('section',null,'agent-sessions');box.append(el('h3','Sessions'));
  if(!sessions.length){box.append(el('p','No live agent sessions. Approval modes chosen in a prompt apply to the session that sent the request.','muted'));return box;}
  const body=[];
  for(const s of sessions){
    const tr=el('tr');tr.dataset.session=s.label;const formRow=el('tr',null,'mode-form-row'),cell=el('td');formRow.hidden=true;
    const modes=el('td',null,'session-modes');
    const shown=(s.modes??[]).filter(g=>appliesTo({on:ruleConnections({type:'statement',p:g})},connectionId));
    if(!shown.length)modes.append(el('span','Default Approvals','mode-pill mode-default'));
    for(const g of shown){const d=describeRule(g,data.names),line=el('div',null,'mode-line');line.append(el('span',d.kind+' · '+d.target,'mode-pill mode-'+g.mode),button('Remove',async()=>{await api('/agents/'+agent.id+'/policies/'+g.id,'DELETE');toast('Back to Default Approvals for '+d.target);await loadPermissions();},{title:'Back to Default Approvals for this target'}));modes.append(line);}
    const form=modeForm(agent,s,data.connections);
    const actions=el('td',null,'actions');actions.append(button('Change mode…',()=>{formRow.hidden=!formRow.hidden;}));
    tr.append(el('td',s.label,'mono'),el('td',[s.client,s.clientVersion].filter(Boolean).join(' ')||'—'),el('td',when(s.startedAt)),el('td',s.expires>8e15?'When the client disconnects':when(s.expires)),modes,actions);
    cell.colSpan=6;cell.append(form);formRow.append(cell);body.push(tr,formRow);
  }
  box.append(rulesTable(['Session','Client','Started','Expires','Approval mode',''],body));return box;
}
async function refreshModeWarning(){
  try{const s=await api('/settings');const n=s.fullAccessSessions||0,pill=$('full-access-warning');pill.hidden=!n;pill.textContent='Full Access on in '+n+' session'+(n===1?'':'s');}catch{}
}
// Everything that lets an agent statement run without a prompt, per agent, tagged with the connection ids it applies
// to ('*' = every connection). Session approval modes come from the live sessions; the rest from remembered rules.
function ruleConnections({type,p}){
  if(type==='select'){const s=p.selectors??[];return s.some(x=>x.level==='all')?['*']:[...new Set(s.map(x=>x.connectionId).filter(Boolean))];}
  if(type==='legacy')return [p.connectionId].filter(Boolean);
  if(p.kind==='approval_mode'&&p.level==='session')return ['*'];
  return [p.scope?.connectionId].filter(Boolean);
}
const appliesTo=(rule,id)=>!id||rule.on.includes('*')||rule.on.includes(id);
async function collectRules(){
  const names=new Map(),connections=[];
  const all=await api('/repositories');
  for(const repo of all.repositories??[])for(const c of repo.connections??[]){names.set(c.id,c.name);connections.push({...c,repositoryName:repo.name});}
  for(const c of all.unassigned??[]){names.set(c.id,c.name);connections.push(c);}
  const agents=[];
  for(const agent of await api('/agents')){
    const [permissions,sessions]=await Promise.all([api('/agents/'+agent.id+'/permissions'),api('/agents/'+agent.id+'/sessions').catch(()=>[])]);
    const remembered=(permissions.reusablePolicies??[]).filter(p=>!(p.kind==='approval_mode'&&p.lifetime==='mcp_session'));
    const rules=[...remembered.filter(p=>p.kind!=='select_read').map(p=>({type:'statement',p})),...remembered.filter(p=>p.kind==='select_read').map(p=>({type:'select',p})),...(permissions.readPolicies??[]).map(p=>({type:'legacy',p}))];
    for(const r of rules)r.on=ruleConnections(r);
    const sessionModes=sessions.flatMap(session=>(session.modes??[]).map(p=>({type:'statement',p,session,on:ruleConnections({type:'statement',p})})));
    agents.push({agent,rules,sessions,sessionModes});
  }
  return {agents,names,connections};
}
const agentName=agent=>agent.trustedLocal?'All local agents':agent.name||agent.id;
const ruleLifetime=(p,session)=>session?'Session '+session.label:p.lifetime==='mcp_session'?(p.sessionLabel?'Session '+p.sessionLabel:'This session'):'Until revoked';
// One table row for a rule or session mode, with its Disable/Enable and Revoke (or Remove) actions.
function ruleRow(agent,{type,p,session},names,reload,{showAgent=false}={}){
  const tr=el('tr');if(p.enabled===false)tr.className='disabled';tr.dataset.rule=p.id||'';
  if(showAgent)tr.append(el('td',agentName(agent)));
  const named=selectors=>(selectors??[]).map(s=>({...s,connectionName:s.connectionName||names.get(s.connectionId)}));
  if(type==='statement'){const d=describeRule(p,names);tr.append(el('td',d.kind),el('td',d.target),el('td',d.what,'sql'));}
  else if(type==='select'){const selectors=named(p.selectors);tr.append(el('td','SELECT permission'),el('td',[...new Set(selectors.map(s=>s.level==='all'?'Every connection':s.connectionName||s.connectionId).filter(Boolean))].join(', ')),el('td',readGrantSummary({selectors}),'sql'));}
  else tr.append(el('td','Read access (older rule)'),el('td',p.connectionName||names.get(p.connectionId)||p.connectionId||''),el('td',[p.capability==='*'?'all reads':p.capability,p.scope].filter(Boolean).join(' · '),'sql'));
  tr.append(el('td',type==='legacy'?'Until revoked':ruleLifetime(p,session)),el('td',when(p.createdAt)));
  const actions=el('td',null,'actions');
  if(p.id){
    // Session modes are removed (back to Default Approvals); older rules can only be revoked; the rest can also be paused.
    if(session)actions.append(button('Remove',async()=>{await api('/agents/'+agent.id+'/policies/'+p.id,'DELETE');toast('Back to Default Approvals');await reload();},{title:'Back to Default Approvals for this target'}));
    else{
      if(type!=='legacy')actions.append(button(p.enabled===false?'Enable':'Disable',async()=>{await api('/agents/'+agent.id+'/policies/'+p.id,'PATCH',{enabled:p.enabled===false});await reload();}));
      actions.append(button('Revoke',async()=>{if(!confirm('Revoke this permission? Matching requests will prompt again.'))return;await api('/agents/'+agent.id+'/policies/'+p.id,'DELETE');await reload();},{cls:'danger'}));
    }
  }
  tr.append(actions);return tr;
}
function rulesTable(head,rows){
  const table=el('table',null,'data');table.append(el('thead'));const tr=el('tr');for(const h of head)tr.append(el('th',h));table.tHead.append(tr);
  const body=el('tbody');body.append(...rows);table.append(body);return table;
}
// Repositories page: the rules and modes for one connection, across agents and sessions.
async function renderConnectionRules(panel,profile){
  const reload=async()=>{connectionRules=await collectRules();await renderConnectionRules(panel,profile);void refreshModeWarning();};
  const data=connectionRules??(connectionRules=await collectRules());
  const head=el('div',null,'connection-rules-head');head.append(el('strong','Rules and approval modes for '+profile.name),refreshButton(async()=>{await reload();},'Refresh rules for '+profile.name));
  panel.replaceChildren(head);
  const entries=data.agents.flatMap(({agent,rules,sessionModes})=>[...sessionModes,...rules].filter(r=>appliesTo(r,profile.id)).map(r=>({agent,r})));
  if(!entries.length){panel.append(el('p','No rules or approval modes apply here: every agent statement on this connection asks.','muted'));return;}
  panel.append(rulesTable(['Agent','Rule','Target','Statement / scope','Lifetime','Created',''],entries.map(({agent,r})=>ruleRow(agent,r,data.names,reload,{showAgent:true}))));
  // Bulk revoke covers only what targets this connection alone; rules for every connection or several connections stay.
  const own=entries.filter(({r})=>r.p.id&&r.on.length===1&&r.on[0]===profile.id),shared=entries.length-own.length;
  if(shared)panel.append(el('p',shared+' of these also apply to other connections. Change them on the Permissions page.','muted'));
  if(!own.length)return;
  const strip=el('div',null,'approval-confirm');strip.hidden=true;strip.setAttribute('role','alert');
  const revokeAll=button('Revoke all for this connection',()=>{
    strip.replaceChildren(el('p','Revoke '+(own.length===1?'the 1 rule or approval mode':'all '+own.length+' rules and approval modes')+' that apply only to '+profile.name+'? Matching agent statements will ask again.'),
      button('Revoke all',async()=>{for(const {agent,r} of own)await api('/agents/'+agent.id+'/policies/'+r.p.id,'DELETE').catch(e=>{if(e.status!==404)throw e;});toast('Revoked '+own.length+' for '+profile.name);await reload();},{cls:'danger'}),
      button('Cancel',()=>{strip.hidden=true;}));strip.hidden=false;
  },{cls:'danger'});
  panel.append(revokeAll,strip);
}
let permissionConnection='';
async function loadPermissions(){
  const list=$('permission-list');
  const data=await collectRules();void refreshModeWarning();
  // Connection filter: keep the choice across refreshes; drop it if that connection is gone.
  const filter=$('permission-connection');
  if(permissionConnection&&!data.connections.some(c=>c.id===permissionConnection))permissionConnection='';
  filter.replaceChildren(new Option('All connections',''),...data.connections.map(c=>new Option(c.name+' ('+[c.repositoryName,c.environment].filter(Boolean).join(' · ')+')',c.id)));
  filter.value=permissionConnection;
  list.replaceChildren();
  for(const {agent,rules,sessions,sessionModes} of data.agents){
    const card=el('article',null,'permissions');card.append(el('h2',agentName(agent)));
    card.append(sessionsPanel(agent,sessions,data,permissionConnection));
    card.append(el('h3','Rules'));
    const shown=rules.filter(r=>appliesTo(r,permissionConnection));
    if(!shown.length){card.append(el('p',permissionConnection?'No remembered rules apply to this connection.':'No remembered rules. Choose a rule from the Allow once ▾ menu in an approval prompt to add one.','muted'));list.append(card);continue;}
    card.append(rulesTable(['Rule','Target','Statement / scope','Lifetime','Created',''],shown.map(r=>ruleRow(agent,r,data.names,loadPermissions))));
    list.append(card);
  }
}
$('permission-connection').onchange=safe(()=>{permissionConnection=$('permission-connection').value;return loadPermissions();});
refreshButton(()=>loadPermissions(),'Refresh permissions',$('refresh-permissions'));


// ---- Activity ---------------------------------------------------------------------------------
let activityTable='calls',activityBefore=null,activityRepositoriesLoaded=false;
function activityQuery(){
  const f=$('activity-filter').elements,q=new URLSearchParams();
  if(f.repository.value)q.set('repository',f.repository.value==='__unattributed'?'':f.repository.value);
  for(const name of ['tool','status','client','q'])if(f[name].value.trim())q.set(name,f[name].value.trim());
  if(f.since.value)q.set('since',String(Date.now()-Number(f.since.value)));
  return q;
}
async function loadActivity(reset){
  let stats;
  try{stats=await api('/activity/stats');}catch(e){if(e.status===404||e.status===503){$('activity-unavailable').hidden=false;$('activity-table').hidden=true;return;}throw e;}
  $('activity-unavailable').hidden=true;$('activity-table').hidden=false;
  if(!activityRepositoriesLoaded){
    const select=$('activity-filter').elements.repository;
    for(const repo of await api('/activity/repositories'))select.append(new Option(repo.name+' ('+repo.calls+')',repo.id||'__unattributed'));
    activityRepositoriesLoaded=true;
  }
  const q=activityQuery();if(!reset&&activityBefore)q.set('before',String(activityBefore));
  const table=$('activity-table'),body=table.tBodies[0];if(reset)body.replaceChildren();
  if(activityTable==='failures'){
    table.tHead.innerHTML='<tr><th>Last seen</th><th>Tool</th><th>Count</th><th>Error</th><th>Hint</th><th>Repository</th></tr>';
    const groups=await api('/activity/failures?'+q);
    for(const g of groups.groups??[]){
      const tr=el('tr');const s=g.sample??{};
      tr.append(el('td',when(g.lastSeen)),el('td',g.tool),el('td',String(g.count)),el('td',s.errorMessage||g.signature,'error'),el('td',s.hint||''),el('td',s.repositoryName||'Unattributed'));
      tr.onclick=safe(()=>detail('failures',g.latestId));body.append(tr);
    }
    $('activity-more').hidden=true;
  }else{
    table.tHead.innerHTML='<tr><th>Time</th><th>Tool</th><th>Status</th><th>Duration</th><th>Repository</th><th>Client</th><th>Error</th></tr>';
    const page=await api('/activity?'+q);
    for(const row of page.items){
      const tr=el('tr');tr.dataset.status=row.status;
      tr.append(el('td',when(row.ts)),el('td',row.tool),el('td',row.status,'status '+row.status),el('td',row.durationMs+' ms'),el('td',row.repositoryName||'Unattributed'),el('td',[row.clientName,row.clientVersion].filter(Boolean).join(' ')),el('td',row.errorMessage||'','error'));
      tr.onclick=safe(()=>detail('calls',row.id));body.append(tr);
    }
    activityBefore=page.nextBefore??null;$('activity-more').hidden=!activityBefore;
  }
  $('activity-stats').textContent=`Log ${bytes(stats.liveBytes)} of ${bytes(stats.maxBytes)} · ${stats.callRows} requests since ${when(stats.oldestCall)} · ${stats.failureRows} failures kept ${stats.failureRetentionDays} days`+(stats.dropped?` · ${stats.dropped} entries dropped under load`:'')+(stats.lastError?` · last write error: ${stats.lastError}`:'');
}
async function detail(table,id){
  const row=await api('/activity/'+table+'/'+id);
  $('row-detail-title').textContent=row.tool+' · '+row.status+' · '+when(row.ts);
  $('row-detail-body').textContent=JSON.stringify(row,null,2);$('row-detail').showModal();
}
$('row-detail-close').onclick=()=>$('row-detail').close();
$('activity-filter').onsubmit=safe(()=>{activityBefore=null;return loadActivity(true);});
$('activity-more').onclick=safe(()=>loadActivity(false));
refreshButton(()=>loadActivity(true),'Refresh agent requests',$('refresh-activity'));
for(const [id,table] of [['activity-calls','calls'],['activity-failures','failures']])$(id).onclick=safe(()=>{activityTable=table;activityBefore=null;$('activity-calls').setAttribute('aria-selected',String(table==='calls'));$('activity-failures').setAttribute('aria-selected',String(table==='failures'));return loadActivity(true);});
async function exportActivity(format){
  const rows=[];const q=activityQuery();q.set('limit','500');let before=null;
  do{if(before)q.set('before',String(before));const page=await api('/activity?'+q);rows.push(...page.items);before=page.nextBefore;}while(before&&rows.length<20000);
  let text,type;
  if(format==='json'){text=JSON.stringify(rows,null,2);type='application/json';}
  else{const cols=['id','ts','tool','status','durationMs','repositoryName','clientName','errorCode','errorMessage','hint'];const cell=v=>{const s=v==null?'':String(v);return /[",\n]/.test(s)?'"'+s.replaceAll('"','""')+'"':s;};text=[cols.join(','),...rows.map(r=>cols.map(c=>cell(c==='ts'?new Date(r.ts).toISOString():r[c])).join(','))].join('\n');type='text/csv';}
  const link=el('a');link.href=URL.createObjectURL(new Blob([text],{type}));link.download='mcp-activity.'+format;link.click();setTimeout(()=>URL.revokeObjectURL(link.href),1000);
}
$('activity-export-json').onclick=safe(()=>exportActivity('json'));$('activity-export-csv').onclick=safe(()=>exportActivity('csv'));

// ---- Settings ---------------------------------------------------------------------------------
async function loadSettings(){
  const s=await api('/settings'),f=$('settings-form').elements;
  f.maxSqlKiB.value=Math.round(s.maxSqlBytes/1024);f.agentRows.value=s.agentRows;f.timeoutSeconds.value=s.timeoutSeconds;
  f.memory.value=s.memoryBudget?Math.round(s.memoryBudget/(1<<20))+'m':'';f.approvalTimeoutSeconds.value=s.approvalTimeoutSeconds??'';
  $('approval-mode').textContent=s.yolo?'YOLO mode is on: agent requests run without approval (startup flag).':'Agent statements that are not already allowed open an approval prompt.';
  const warning=[s.runtimeSettingsWarning,s.approvalSettingsWarning].filter(Boolean).join(' ');$('settings-overridden').hidden=!warning;$('settings-overridden').textContent=warning;
  await loadSkills();
  try{
    const a=await api('/activity/settings'),g=$('activity-settings').elements;
    g.maxMiB.value=Math.round(a.maxBytes/(1<<20));g.failureRetentionDays.value=a.failureRetentionDays;g.logArguments.checked=!!a.logArguments;
    const stats=await api('/activity/stats');$('activity-file').textContent=stats.file+' · '+bytes(stats.liveBytes)+' used';
    $('activity-settings').hidden=false;
  }catch{$('activity-settings').hidden=true;}
}
$('settings-form').onsubmit=safe(async()=>{
  const f=$('settings-form').elements,body={maxSqlBytes:Number(f.maxSqlKiB.value)*1024,agentRows:Number(f.agentRows.value),timeoutSeconds:Number(f.timeoutSeconds.value)};
  if(f.memory.value.trim())body.memory=f.memory.value.trim();if(f.approvalTimeoutSeconds.value)body.approvalTimeoutSeconds=Number(f.approvalTimeoutSeconds.value);
  await api('/settings','PUT',body);toast('Settings saved.');await loadSettings();
});
$('activity-settings').onsubmit=safe(async()=>{
  const g=$('activity-settings').elements;
  await api('/activity/settings','PUT',{maxBytes:Number(g.maxMiB.value)*(1<<20),failureRetentionDays:Number(g.failureRetentionDays.value),logArguments:g.logArguments.checked});
  toast('Activity log settings saved.');await loadSettings();
});
$('activity-clear').onclick=safe(async()=>{if(!confirm('Delete every recorded MCP request and failure?'))return;await api('/activity','DELETE');toast('Activity log cleared.');await loadSettings();});

// ---- Agent skills -----------------------------------------------------------------------------
const SKILL_STATE={missing:'Not installed',current:'Installed · up to date',outdated:'Update available',modified:'Edited by you',legacy:'Older version'};
async function loadSkills(){
  const box=$('skills-settings');let status;
  try{status=await api('/skills');}catch{box.hidden=true;return;}
  box.hidden=false;const body=$('skills-table').tBodies[0];body.replaceChildren();
  for(const row of status.clients){
    const tr=el('tr');tr.append(el('td',row.label),el('td',SKILL_STATE[row.state]||row.state,'skill-'+row.state),el('td',row.destination,'sql'));
    const actions=el('td',null,'actions');
    if(row.state!=='current')actions.append(button(row.state==='missing'?'Install':row.state==='modified'?'Replace (backs up yours)':row.state==='legacy'?'Update (keeps a backup)':'Update',()=>skillAction('install',row.client,null,row.state==='modified')));
    if(row.state!=='missing')actions.append(button('Remove',()=>skillAction('uninstall',row.client,null,row.state==='modified'),{cls:'danger'}));
    tr.append(actions);body.append(tr);
  }
}
async function skillAction(action,clients,repositoryId,force){
  if(force&&!confirm('Your edited copy is backed up under the code-graph home skill-backups folder before it is replaced or removed. Continue?'))return;
  const out=await api('/skills','POST',{action,clients,repositoryId,force});
  toast((out.results||[]).map(r=>r.client+': '+r.result).join(' · ')||'Done');
  if(!repositoryId)await loadSkills();
}
$('skills-install-all').onclick=safe(()=>skillAction('install','all',null,false));

// ---- Startup ----------------------------------------------------------------------------------
async function initialize(){
  const session=await api('/bootstrap','POST',{});csrf=session.csrf;
  $('yolo-warning').hidden=!session.yolo;
  $('full-access-warning').onclick=safe(()=>show('permissions'));void refreshModeWarning();setInterval(()=>{if(!document.hidden)void refreshModeWarning();},10000);
  installApprovalUI({api,button:$('agent-approvals')});
  installDriverDownloadSettings({api,toast});
  const section=location.hash.slice(1);
  await show(loaders[section]?section:'repositories');
}
initialize().catch(e=>toast(e.message));
