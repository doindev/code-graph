package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** Bounded, in-memory human approval queue for agent native commands and native connection tests. */
final class AgentRequests implements AutoCloseable {
    private java.util.function.IntSupplier approvalTimeout=()->ApprovalSettings.DEFAULT_SECONDS;
    synchronized void approvalTimeout(java.util.function.IntSupplier seconds){approvalTimeout=seconds;}
    private Consumer<String> onPending=id->{};
    private McpSessions sessions;
    private final RequestLedger ledger=new RequestLedger();
    void sessions(McpSessions sessions){this.sessions=sessions;}
    private ApprovalModes modes;
    /** The user's per-session approval modes (shared with SQL approvals). */
    void modes(ApprovalModes value){modes=value;}
    private void sessionValid(Request r){agents.authorization.requireSession(r.principal,r.mcpSession);if(r.mcpSession!=null&&sessions!=null&&!sessions.alive(r.mcpSession,r.principal))throw new SecurityException("Requesting MCP session expired");}
    synchronized void onPending(Consumer<String> listener){onPending=listener;}
    private record Owner(String principal,String session,long expires){}
    private final java.util.concurrent.ConcurrentHashMap<String,Owner> pendingOwners=new java.util.concurrent.ConcurrentHashMap<>();
    boolean alive(String owner){if(!owner.startsWith("approval:"))return false;Owner r=pendingOwners.get(owner.substring(9));return r!=null&&clock.getAsLong()<r.expires&&agents.alive("agent:"+r.principal)&&(r.session==null||sessions!=null&&sessions.alive(r.session,r.principal));}
    static final Set<String> TYPES=Set.of("connection_test","native_command");
    private NativeOperations nativeOperations;
    void nativeOperations(NativeOperations value){nativeOperations=value;}
    private final Profiles profiles;private final ConnectionSetup setup;private final AgentAccess agents;private final QueryJobs jobs;private final LongSupplier clock;private final Path audit;
    private final Map<String,Request> requests=new LinkedHashMap<>();private IntSupplier otherCount=()->0;
    static final class Request{
        final ObjectNode value,payload;final String principal,hash;String state="awaiting_approval",jobId="",modeId;JsonNode result;String mcpSession;boolean admitted;volatile boolean cancellationRequested;
        Request(ObjectNode value,ObjectNode payload,String principal,String hash){this.value=value;this.payload=payload;this.principal=principal;this.hash=hash;}
        void clear(){scrub(payload);}
    }
    AgentRequests(Profiles p,ConnectionSetup s,AgentAccess a,QueryJobs j){this(p,s,a,j,System::currentTimeMillis);}
    AgentRequests(Profiles p,ConnectionSetup s,AgentAccess a,QueryJobs j,LongSupplier clock){profiles=p;setup=s;agents=a;jobs=j;this.clock=clock;audit=p.directory().resolve("agent-administration-approvals.jsonl");}
    synchronized void otherCount(IntSupplier value){otherCount=value;}
    private volatile int retainedCount;
    private java.util.concurrent.Semaphore capacity=new java.util.concurrent.Semaphore(32);
    synchronized void capacity(java.util.concurrent.Semaphore shared){if(!requests.isEmpty())throw new IllegalStateException("Approval capacity must be set before requests");capacity=shared;}
    int count(){return retainedCount;}
    synchronized boolean has(String id){return requests.containsKey(id);}
    synchronized JsonNode request(String principal,String type,JsonNode input){return request(principal,null,type,input);}
    synchronized JsonNode request(String principal,String mcpSession,String type,JsonNode input){
        agents.authorization.requireSession(principal,mcpSession);
        if(!agents.alive("agent:"+principal))throw new SecurityException("Agent revoked");
        reap();if(!TYPES.contains(type))throw new IllegalArgumentException("Unsupported approval request type");
        String requestId=Profiles.text(input,"requestId",100),purpose=Profiles.text(input,"purpose",2000);
        ObjectNode payload=input.deepCopy();String hash=Hashes.hash(type+"\n"+payload.toString());
        String duplicate=ledger.lookup(principal,mcpSession,requestId,hash);if(duplicate!=null){Request previous=requests.get(duplicate);if(previous==null)throw new IllegalArgumentException("Request result expired; operation will not be replayed (request "+duplicate+")");return status(previous,false);}
        ObjectNode value=Profiles.JSON.createObjectNode().put("id",UUID.randomUUID().toString()).put("type",type).put("requestId",requestId).put("purpose",purpose).put("createdAt",clock.getAsLong()).put("expiresAt",clock.getAsLong()+approvalTimeout.getAsInt()*1000L).put("mutation",mutation(type));
        prepare(type,payload,value);
        if(type.equals("native_command"))value.set("approvalChoices",ApprovalQueue.choices(new ReusableOperation.Result(value.path("classification").path("category").asText(),false,false,"Native reusable permissions are not yet verified; exact one-time review is required"),false));
        value.set("allowChoices",ApprovalChoices.once());
        Request r=new Request(value,payload,principal,hash);r.mcpSession=mcpSession;if(!capacity.tryAcquire()){r.clear();throw new IllegalArgumentException("Approval queue is full");}r.admitted=true;
        try{ledger.reserve(principal,mcpSession,requestId,hash,value.path("id").asText());record(r,"requested","");}catch(RuntimeException e){releaseAdmission(r);r.clear();throw e;}
        requests.put(value.path("id").asText(),r);trimHistory();pendingOwners.put(value.path("id").asText(),new Owner(principal,mcpSession,value.path("expiresAt").asLong()));
        ObjectNode grant=agents.authorization.automatic?null:covering(r);
        if(agents.authorization.automatic){AgentAuthorization.approved(value);startAutomatic(r,"startup_yolo");}
        else if(grant!=null){useMode(r,grant);startAutomatic(r,"approval_mode");}
        else onPending.accept(value.path("id").asText());return status(r,false);
    }
    private void prepare(String type,ObjectNode payload,ObjectNode value){
        if(type.equals("native_command")){
            if(nativeOperations==null)throw new IllegalArgumentException("Native workflows are not available");
            value.setAll(nativeOperations.prepare(payload));
            return;
        }
        ObjectNode target=resolveTarget(payload);value.set("target",target);
        value.put("targetRevision",Hashes.revision(profiles.get(target.path("connectionId").asText())));
    }
    private ObjectNode resolveTarget(JsonNode input){
        String id=Profiles.text(input,"connectionId",36),name=Profiles.text(input,"connectionName",120);ObjectNode p=profiles.get(id);if(!(agents.authorization.automatic?p.path("name").asText().equals(name):Profiles.nameKey(p.path("name").asText()).equals(Profiles.nameKey(name))))throw new SecurityException("Connection name does not match its stable ID");return Profiles.JSON.createObjectNode().put("connectionId",id).put("connectionName",p.path("name").asText());
    }
    synchronized JsonNode decide(String session,String id,String action,boolean acknowledged,JsonNode options){
        reap();Request r=requests.get(id);if(r==null||!r.state.equals("awaiting_approval"))throw new IllegalArgumentException("Approval request expired or already consumed");
        if(action.equals("reject")){record(r,"rejected",session);r.state="rejected";pendingOwners.remove(id);r.clear();return status(r,true);}
        if(!acknowledged)throw new IllegalArgumentException("Acknowledge the exact target, diff and possible effects before approving");
        if(action.equals("mode")){
            if(modes==null)throw new IllegalArgumentException("Approval modes are not available");
            validate(r);String[] m=ApprovalModes.parse(options.path("choice").asText());
            modes.set(r.principal,r.mcpSession,m[0],m[1],m[2],target(r.value),connectionName(r.value),options.path("confirmed").asBoolean(false));
            record(r,"approval_mode_"+m[0],session);return status(r,true);
        }
        if(action.equals("rule")){if(!ApprovalChoices.ONCE.equals(options.path("choice").asText()))throw new IllegalArgumentException("Native commands and connection tests are approved one at a time");action="approve_once";}
        if(!action.equals("approve_once"))throw new IllegalArgumentException("Native commands and connection tests are approved one at a time");
        validate(r);
        record(r,"authorized",session);
        try{
            r.result=apply(session,r,options);pendingOwners.remove(id);r.state=r.jobId.isEmpty()?"complete":"submitted";record(r,action,session);if(r.jobId.isEmpty())r.clear();return status(r,true);
        }catch(Exception e){r.state="failed";pendingOwners.remove(id);r.clear();record(r,"failed",session);throw e instanceof RuntimeException re?re:new IllegalArgumentException(e.getMessage(),e);}
    }
    private JsonNode apply(String session,Request r,JsonNode options)throws Exception{
        ObjectNode job=r.value.path("type").asText().equals("native_command")
            ?nativeOperations.submit("agent:"+r.principal,r.value,r.payload,()->validate(r))
            :jobs.local("agent:"+r.principal,r.value.path("target").path("connectionId").asText(),j->testConnection(r,j),()->{});
        r.jobId=job.path("id").asText();return job;
    }
    private ObjectNode testConnection(Request r,QueryJobs.Job job)throws Exception{
        validate(r);
        ObjectNode result=setup.test("agent:"+r.principal,Profiles.JSON.createObjectNode().put("connectionId",r.value.path("target").path("connectionId").asText()),job);result.remove("receipt");return result;
    }
    private void validate(Request r){
        if(r.cancellationRequested)throw new java.util.concurrent.CancellationException();
        sessionValid(r);
        if(r.modeId!=null)modes.require(r.modeId,r.principal,r.mcpSession);
        if(r.value.has("connectionRevision")&&!Hashes.revision(profiles.get(r.value.path("connectionId").asText())).equals(r.value.path("connectionRevision").asText()))throw new IllegalArgumentException("Connection changed after request; submit a new request");
        if(!agents.alive("agent:"+r.principal))throw new SecurityException("Agent revoked");String type=r.value.path("type").asText();
        if(type.equals("native_command"))nativeOperations.validate(r.value,r.payload);
        if(type.equals("connection_test")){ObjectNode current=profiles.get(r.value.path("target").path("connectionId").asText());if(r.value.has("targetRevision")&&!Hashes.revision(current).equals(r.value.path("targetRevision").asText()))throw new IllegalArgumentException("Connection changed after review; submit a new request");}
    }
    synchronized JsonNode view(String id){Request r=requests.get(id);if(r==null)throw new IllegalArgumentException("Approval request expired");return status(r,true);}
    synchronized JsonNode list(){reap();ArrayNode out=Profiles.JSON.createArrayNode();for(Request r:requests.values())out.add(status(r,true));return out;}
    synchronized JsonNode get(String principal,String id){reap();Request r=require(principal,id);return status(r,false);}
    synchronized JsonNode cancel(String principal,String id){Request r=require(principal,id);r.cancellationRequested=true;if(r.state.equals("awaiting_approval")){r.state="cancelled";pendingOwners.remove(id);r.clear();record(r,"cancelled","");}else if(r.state.equals("submitted")&&!r.jobId.isEmpty()){try{jobs.cancel(jobs.require(jobOwner(r),r.jobId));}catch(Exception ignored){}record(r,"cancellation_requested","");}return status(r,false);}
    private String jobOwner(Request r){return "agent:"+r.principal;}
    private Request require(String principal,String id){Request r=requests.get(id);if(r==null||!r.principal.equals(principal))throw new SecurityException("Approval request is not owned by this agent");return r;}
    private ObjectNode status(Request r,boolean browser){ObjectNode out=r.value.deepCopy().put("approvalId",r.value.path("id").asText()).put("state",r.state);if(browser){out.put("agentId",r.principal);if(modes!=null&&r.mcpSession!=null&&r.state.equals("awaiting_approval")){out.set("currentMode",modes.current(r.principal,r.mcpSession,target(r.value),connectionName(r.value)));out.set("modeChoices",modes.choices(r.principal,r.mcpSession,target(r.value),connectionName(r.value),true));}}if(r.result!=null)out.set("result",r.result.deepCopy());if(!r.jobId.isEmpty()){out.put("jobId",r.jobId);try{JsonNode job=jobs.status(jobOwner(r),r.jobId);ObjectNode safe=job.deepCopy();if(safe.path("result").has("receipt"))((ObjectNode)safe.path("result")).remove("receipt");out.set("job",safe);String state=job.path("state").asText();if(Set.of("complete","failed","cancelled").contains(state)&&r.state.equals("submitted")){r.state=state;out.put("state",state);r.clear();releaseAdmission(r);record(r,state,"");}}catch(Exception e){out.put("jobExpired",true);}}return out;}
    private void reap(){if(sessions!=null)ledger.reap(sessions);for(Request r:requests.values())if(!Set.of("awaiting_approval","submitted").contains(r.state))releaseAdmission(r);long now=clock.getAsLong();var it=requests.values().iterator();while(it.hasNext()){Request r=it.next();if(r.state.equals("awaiting_approval")&&(now>=r.value.path("expiresAt").asLong()||!agents.alive("agent:"+r.principal))){r.state="expired";r.value.put("failureCode",clock.getAsLong()>=r.value.path("expiresAt").asLong()?"approval_timeout":"access_revoked");pendingOwners.remove(r.value.path("id").asText());r.clear();record(r,"expired","");}if(now-r.value.path("expiresAt").asLong()>3_600_000&&!r.state.equals("submitted")){r.clear();releaseAdmission(r);it.remove();retainedCount=requests.size();}}}
    synchronized void tick(){reap();for(Request r:requests.values())if(r.state.equals("submitted")){if(r.mcpSession!=null&&sessions!=null&&!sessions.alive(r.mcpSession,r.principal))cancel(r.principal,r.value.path("id").asText());status(r,false);}trimHistory();}
    private void releaseAdmission(Request r){if(r.admitted){r.admitted=false;capacity.release();}}
    private void trimHistory(){var it=requests.values().iterator();while(requests.size()>64&&it.hasNext()){Request r=it.next();if(!Set.of("awaiting_approval","submitted").contains(r.state)){r.clear();releaseAdmission(r);it.remove();}}retainedCount=requests.size();}
    synchronized void sessionEnded(String session){for(Request r:requests.values())if(Objects.equals(session,r.mcpSession)){if(r.state.equals("submitted"))cancel(r.principal,r.value.path("id").asText());else if(r.state.equals("awaiting_approval")){r.state="expired";r.value.put("failureCode",clock.getAsLong()>=r.value.path("expiresAt").asLong()?"approval_timeout":"access_revoked");r.clear();releaseAdmission(r);pendingOwners.remove(r.value.path("id").asText());}}}
    private void automaticStage(Request r,QueryJobs.Job job,String stage){
        if(job.cancelled)throw new java.util.concurrent.CancellationException();
        validate(r);job.progress=stage;
        agents.authorization.audit(r.principal,r.mcpSession,stage,r.value);
    }
    private static String connectionName(JsonNode value){return value.path("connectionName").asText(value.path("target").path("connectionName").asText());}
    /** Native reads Assisted Approvals may run: verified read commands with a reusable read adapter. */
    private static boolean verifiedRead(JsonNode value){JsonNode c=value.path("classification");return value.path("type").asText().equals("native_command")&&c.path("effect").asText().equals("read")&&c.path("reusableRead").asBoolean();}
    /** Full Access covers anything on its target (a connection test: any grant on its connection); Assisted covers verified native reads. */
    private ObjectNode covering(Request r){
        if(modes==null||r.mcpSession==null)return null;
        boolean test=r.value.path("type").asText().equals("connection_test");
        ObjectNode full=modes.covering(r.principal,r.mcpSession,target(r.value),StatementSafety.Reach.SCHEMA,ApprovalModes.FULL,test);
        if(full!=null||!verifiedRead(r.value))return full;
        return modes.covering(r.principal,r.mcpSession,target(r.value),StatementSafety.Reach.SCHEMA,ApprovalModes.ASSISTED,false);
    }
    private void useMode(Request r,JsonNode grant){r.modeId=grant.path("id").asText();AgentAuthorization.byMode(r.value,ApprovalModes.reason(grant,connectionName(r.value),grant.path("mode").asText().equals(ApprovalModes.ASSISTED))).put("approvalMode",grant.path("mode").asText());}
    /** The target an approval mode must cover: the connection, and a native command's database. */
    private static ObjectNode target(JsonNode value){
        return value.path("type").asText().equals("native_command")?BypassScope.nativeTarget(value.path("connectionId").asText(),value.path("database").asText(""))
            :BypassScope.nativeTarget(value.path("target").path("connectionId").asText(),null);
    }
    /** Approves the requests still waiting that the session's approval mode now covers (requests made before the change). */
    synchronized void applyModes(){
        if(modes==null)return;reap();
        for(Request r:List.copyOf(requests.values())){
            if(!r.state.equals("awaiting_approval"))continue;
            ObjectNode grant=covering(r);if(grant==null)continue;
            try{validate(r);}catch(RuntimeException stale){continue;} // leave it for review or expiry
            useMode(r,grant);
            try{startAutomatic(r,"approval_mode");}catch(RuntimeException failed){/* startAutomatic marked it failed */}
        }
    }
    private void startAutomatic(Request r,String reason){
        try{
            validate(r);record(r,"auto_authorized",reason);r.state="submitted";
            ObjectNode job=jobs.local("agent:"+r.principal,r.value.path("type").asText().equals("native_command")?r.value.path("connectionId").asText():r.value.path("target").path("connectionId").asText(),j->runAutomatic(r,j),()->{r.clear();pendingOwners.remove(r.value.path("id").asText());});
            r.jobId=job.path("id").asText();
        }catch(RuntimeException e){r.state="failed";r.clear();releaseAdmission(r);pendingOwners.remove(r.value.path("id").asText());throw e;}
    }
    private JsonNode runAutomatic(Request r,QueryJobs.Job job)throws Exception{
        automaticStage(r,job,"Validating exact target");
        if(r.value.path("type").asText().equals("native_command"))return nativeOperations.execute(job,r.value,r.payload,()->validate(r));
        return testConnection(r,job);
    }
    private void record(Request r,String action,String session){try{if(Files.exists(audit)&&Files.size(audit)>4L<<20)Files.move(audit,audit.resolveSibling("agent-administration-approvals.previous.jsonl"),StandardCopyOption.REPLACE_EXISTING);if(!Files.exists(audit)){Files.createFile(audit);Profiles.protect(audit);}ObjectNode row=Profiles.JSON.createObjectNode().put("at",clock.getAsLong()).put("request",r.value.path("id").asText()).put("agent",r.principal).put("type",r.value.path("type").asText()).put("action",action).put("humanSession",Set.of("startup_yolo","approval_mode").contains(session)?"":session).put("authorizationReason",r.value.path("authorizationReason").asText()).put("requestHash",r.hash);Files.writeString(audit,row+"\n",StandardCharsets.UTF_8,StandardOpenOption.APPEND);}catch(Exception e){throw new IllegalStateException("Approval audit could not be written; operation is not authorized",e);}}
    private static boolean mutation(String type){return type.equals("native_command");}
    private static void scrub(JsonNode n){if(n instanceof ObjectNode o){o.fields().forEachRemaining(e->{if(e.getValue().isContainerNode())scrub(e.getValue());});for(String key:List.of("password","passphrase","secretProperties","credentials","privateKey","private_key","private_key_file","private_key_pwd"))if(o.has(key)){JsonNode value=o.remove(key);if(value instanceof ObjectNode child)child.removeAll();}}else if(n instanceof ArrayNode a)a.forEach(AgentRequests::scrub);}
    public synchronized void close(){requests.values().forEach(r->{r.clear();releaseAdmission(r);});requests.clear();ledger.clear();retainedCount=0;pendingOwners.clear();}
}
