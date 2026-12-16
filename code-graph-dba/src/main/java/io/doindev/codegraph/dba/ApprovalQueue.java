package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Human authority is a separate channel. No agent-supplied boolean can grant execution. */
final class ApprovalQueue implements AutoCloseable {
    private java.util.function.IntSupplier approvalTimeout=()->ApprovalSettings.DEFAULT_SECONDS;
    synchronized void approvalTimeout(java.util.function.IntSupplier seconds){approvalTimeout=seconds;}
    private final Profiles profiles;private final AgentAccess agents;private final QueryJobs jobs;
    final ReusableApprovals reusable;
    final ReadPermissions reads;
    final ApprovalModes modes;
    private final RequestLedger ledger=new RequestLedger();
    private final Map<String,Request> requests=new LinkedHashMap<>();private final LongSupplier clock;private final Path audit;
    private java.util.function.Consumer<String> onPending=id->{};
    synchronized void onPending(java.util.function.Consumer<String> listener){onPending=listener;}
    private IntSupplier otherCount=()->0;
    static final class Request{
        final ObjectNode value;final String principal;final AutoCloseable hold;String state="awaiting_approval",jobId="";boolean released,admitted;
        String mcpSession,policyId,modeId; ObjectNode target; StatementSafety.Reach reach; StatementSafety.Verdict safety; ReadQueries.Analysis readAnalysis; List<ReadQueries.Analysis> readUnits; ArrayNode readProof; ObjectNode scope; ReusableOperation.Result operation;
        List<UnitCover> unitCover;
        Request(ObjectNode v,String p,AutoCloseable h){value=v;principal=p;hold=h;}
        synchronized void release(){if(!released){released=true;try{hold.close();}catch(Exception ignored){}}}
    }
    ApprovalQueue(Profiles p,AgentAccess a,QueryJobs j){this(p,a,j,System::currentTimeMillis);}
    ApprovalQueue(Profiles p,AgentAccess a,QueryJobs j,LongSupplier clock){profiles=p;agents=a;jobs=j;this.clock=clock;audit=p.directory().resolve("agent-approvals.jsonl");try{reusable=new ReusableApprovals(p.directory(),clock);}catch(java.io.IOException e){throw new java.io.UncheckedIOException(e);}reads=new ReadPermissions(reusable,p,a);modes=new ApprovalModes(reusable,p);j.readPermissions=reads;reads.onChange(this::readPermissionsChanged);}
    synchronized void otherCount(IntSupplier value){otherCount=value;}
    private volatile int retainedCount;
    private java.util.concurrent.Semaphore capacity=new java.util.concurrent.Semaphore(32);
    synchronized void capacity(java.util.concurrent.Semaphore shared){if(!requests.isEmpty())throw new IllegalStateException("Approval capacity must be set before requests");capacity=shared;}
    int count(){return retainedCount;}
    synchronized JsonNode request(String principal,JsonNode input){
        return request(principal,null,input);
    }
    synchronized JsonNode request(String principal,String mcpSession,JsonNode input){
        return request(principal,mcpSession,input,false);
    }
    synchronized JsonNode planTool(String principal,String mcpSession,JsonNode input,boolean analyze,boolean allowReview){
        ObjectNode approval=((ObjectNode)input).deepCopy();String sql=DbaLimits.sql(input,"sql");approval.put("sql","EXPLAIN "+sql);
        return request(principal,mcpSession,approval,!allowReview,r->{
            r.value.put("planSql",sql).put("planAnalyze",analyze);r.value.set("planScope",r.scope.deepCopy());
            ObjectNode target=Profiles.JSON.createObjectNode();for(String key:List.of("connectionId","connectionName","database","schema"))if(input.has(key))target.set(key,input.get(key));r.value.set("planRequest",target);
        });
    }
    /** A verified read the database could not run read-only (e.g. an H2 view): ask the user, with Allow once only. */
    synchronized JsonNode requestReview(String principal,String mcpSession,JsonNode input,String why){
        return request(principal,mcpSession,input,false,r->r.value.put("reviewReason",why),true);
    }
    private JsonNode request(String principal,String mcpSession,JsonNode input,boolean requireReusableRead){
        return request(principal,mcpSession,input,requireReusableRead,null);
    }
    private JsonNode request(String principal,String mcpSession,JsonNode input,boolean requireReusableRead,java.util.function.Consumer<Request> initialize){
        return request(principal,mcpSession,input,requireReusableRead,initialize,false);
    }
    private JsonNode request(String principal,String mcpSession,JsonNode input,boolean requireReusableRead,java.util.function.Consumer<Request> initialize,boolean forceExactReview){
        reap();Set<String> keys=Set.of("connectionId","connectionName","database","schema","sql","parameters","purpose","autoCommit","requestId","repositoryName","targetDefaults");input.fieldNames().forEachRemaining(k->{if(!keys.contains(k))throw new IllegalArgumentException("Unexpected live request field: "+k);});
        if(mcpSession!=null&&!reusable.sessions.alive(mcpSession,principal))throw new SecurityException("MCP session expired");
        agents.authorization.requireSession(principal,mcpSession);
        if(!agents.alive("agent:"+principal))throw new SecurityException("Agent revoked");
        ObjectNode b=Profiles.JSON.createObjectNode().put("connectionId",Profiles.text(input,"connectionId",36));
        ObjectNode p=profiles.get(b.path("connectionId").asText());
        if(!Profiles.nameKey(p.path("name").asText()).equals(Profiles.nameKey(Profiles.text(input,"connectionName",120))))throw new SecurityException("Connection name does not match its stable ID");
        String sql=DbaLimits.sql(input,"sql"),purpose=Profiles.text(input,"purpose",2000),requestId=Profiles.text(input,"requestId",100);
        JsonNode parameters=input.has("parameters")?input.path("parameters"):Profiles.JSON.createArrayNode();HumanSql.checkParameters(parameters);
        if(agents.authorization.automatic&&!forceExactReview){var units=SqlScript.extract(sql);if(units.stream().mapToInt(SqlScript.Unit::parameters).sum()!=parameters.size())throw new IllegalArgumentException("SQL parameter marker/value counts differ; nothing was executed");}
        ObjectNode fingerprintInput=((ObjectNode)input).deepCopy();String hash=Hashes.hash(fingerprintInput.toString());
        ObjectNode permissionScope=agents.authorization.scope(p,input);
        ReusableOperation.Result operation=ReusableOperation.classify(sql,permissionScope);
        ObjectNode value=Profiles.JSON.createObjectNode().put("id",UUID.randomUUID().toString()).put("requestId",requestId).put("requestHash",hash)
            .put("connectionId",b.path("connectionId").asText()).put("connectionName",p.path("name").asText()).put("database",b.path("database").asText()).put("schema",b.path("schema").asText())
            .put("type","live_sql").put("sql",sql).put("purpose",purpose).put("autoCommit",input.path("autoCommit").asBoolean(false)).put("createdAt",clock.getAsLong()).put("expiresAt",clock.getAsLong()+approvalTimeout.getAsInt()*1000L)
            .put("profileRevision",Hashes.revision(p));value.set("parameters",parameters.deepCopy());value.set("classification",classify(sql));
        {if(!p.path("environment").asText("").isBlank())value.put("environment",ConnectionDraft.environment(p.path("environment").asText()));
            // Display only: the server-resolved repository the agent addressed (never part of the permission scope).
            if(!input.path("repositoryName").asText("").isBlank())value.put("repositoryName",Profiles.text(input,"repositoryName",200));
            value.put("database",input.path("database").asText("")).put("schema",input.path("schema").asText(""));value.putObject("target").put("connectionId",p.path("id").asText()).put("connectionName",p.path("name").asText()).put("database",permissionScope.path("database").asText("Saved connection default (connection default)"));}
        value.set("operation",operation.json());value.set("permissionScope",ApprovalScope.display(permissionScope));value.put("agentName",agents.isTrustedLocal(principal)?"Trusted local agents":agents.agent(principal).path("name").asText());
        value.put("identityNotice",agents.isTrustedLocal(principal)?"Persistent grants are shared by Trusted local agents. Session grants apply only to this logical MCP session.":"Permissions belong to this agent identity; temporary grants apply only to this logical MCP session.");
        boolean live=mcpSession!=null&&reusable.sessions.alive(mcpSession,principal);
        value.set("approvalChoices",choices(operation,live&&!forceExactReview));
        // What an approval mode would cover: the target, and how far the statement's references reach from it.
        ObjectNode target=BypassScope.sql(permissionScope);
        StatementSafety.Verdict safety=agents.authorization.automatic||forceExactReview?null:StatementSafety.classify(sql,permissionScope);
        StatementSafety.Reach reach=safety!=null&&safety.read()?StatementSafety.reach(safety.relations(),target):BypassScope.reach(sql,target);
        if(safety!=null)value.putObject("safety").put("kind",safety.kind().name().toLowerCase(Locale.ROOT)).put("reason",safety.reason());
        boolean verifiedRead=false;try{SqlReadGuard.validate(sql);verifiedRead=Set.of("postgresql","h2","mysql","mariadb").contains(p.path("templateId").asText());}catch(IllegalArgumentException ignored){}value.put("eligiblePersistentRead",verifiedRead).put("readCapability","query");
        value.put("scopeNotice","Standalone connection: use the saved connection's configured database and schema. No project is required. Review every referenced target; qualified SQL and routines may affect other objects allowed by the database account.");
        value.put("transactionNotice","Rollback depends on the database and statement. DDL, explicit commits, routines and external effects may commit independently. Unknown outcomes are never automatically replayed.");
        ReadQueries.Analysis readAnalysis=null;List<ReadQueries.Analysis> readUnits=null;String notVerified=null;
        ObjectNode readChoice=value.putObject("selectPermission").put("eligible",false);
        if(!forceExactReview)try{
            try{readAnalysis=ReadQueries.analyze(sql,permissionScope);}catch(IllegalArgumentException unsupported){try{readAnalysis=ReadQueries.inspection(sql,permissionScope);}catch(IllegalArgumentException notInspection){
                // A script made only of SELECTs is offered the same SELECT permissions; each statement is verified on its own.
                readUnits=scriptReads(sql,permissionScope,parameters.size());if(readUnits==null)throw unsupported;
                Set<ReadQueries.Relation> all=new LinkedHashSet<>();boolean functions=false;for(var u:readUnits){all.addAll(u.relations());functions|=u.functions();}
                readAnalysis=new ReadQueries.Analysis(null,List.copyOf(all),functions);
            }}
            readChoice.put("eligible",mcpSession!=null&&reusable.sessions.alive(mcpSession,principal));
            readChoice.put("reason",readChoice.path("eligible").asBoolean()?"Read-only SELECTs and metadata within your chosen targets":"SELECT permissions require an active MCP session; Allow once remains available");value.put("mutation",false);
            ArrayNode defaults=readChoice.putArray("selectors");
            for(var relation:readAnalysis.relations()){
                ObjectNode d=defaults.addObject().put("connectionId",permissionScope.path("connectionId").asText()).put("level",relation.schema().isEmpty()?"database":relation.object().isEmpty()?"schema":"object").put("database",relation.database());
                if(!relation.schema().isEmpty())d.put("schema",relation.schema());if(!relation.object().isEmpty())d.put("object",relation.object());
            }
            if(defaults.isEmpty()){
                ObjectNode d=defaults.addObject().put("connectionId",permissionScope.path("connectionId").asText()).put("level","schema").put("database",permissionScope.path("database").asText()).put("schema",permissionScope.path("schema").asText());
            }
        }catch(IllegalArgumentException unsupported){readChoice.put("reason",unsupported.getMessage());if(onlySelects(sql,permissionScope))notVerified=unsupported.getMessage();}
        ObjectNode matched=forceExactReview||agents.authorization.automatic?null:reusable.match(principal,mcpSession,value,permissionScope,operation);
        List<UnitCover> unitCover=null;
        ArrayNode readProof=readAnalysis==null||readUnits!=null||forceExactReview||agents.authorization.automatic?null:
            reads.match(principal,mcpSession,permissionScope,readAnalysis.relations());
        if(!forceExactReview&&!agents.authorization.automatic&&matched==null&&readProof==null&&parameters.isEmpty()){
            unitCover=coverUnits(principal,mcpSession,value,permissionScope,sql);
            if(unitCover==null){ArrayNode coverage=statementCoverage(principal,mcpSession,value,permissionScope,sql);if(coverage.size()>1)value.set("statementCoverage",coverage);}
        }
        boolean prod="PROD".equals(value.path("environment").asText());
        value.set("allowChoices",forceExactReview?ApprovalChoices.once():ApprovalChoices.allow(operation,live,readAnalysis,permissionScope,p.path("name").asText(),prod,safety!=null&&safety.read(),notVerified));
        // Explicit rules first; then Full Access; then Assisted Approvals for verified reads.
        boolean ruled=matched!=null||readProof!=null||unitCover!=null;
        ObjectNode full=ruled||safety==null?null:modes.covering(principal,mcpSession,target,reach,ApprovalModes.FULL,false);
        ObjectNode assisted=ruled||full!=null||safety==null||!safety.read()?null:modes.covering(principal,mcpSession,target,reach,ApprovalModes.ASSISTED,false);
        if(requireReusableRead&&!agents.authorization.automatic&&full==null&&assisted==null&&(matched==null&&readProof==null))throw new SecurityException("No reusable read permission matches; enable an approval channel to review this request");
        Request r=new Request(value,principal,()->{});r.mcpSession=mcpSession;r.scope=permissionScope;r.operation=operation;r.readAnalysis=readAnalysis;r.readUnits=readUnits;if(safety!=null){r.target=target;r.reach=reach;r.safety=safety;}if(initialize!=null)initialize.accept(r);
        hash=Hashes.hash(hash);value.put("requestHash",hash);
        String duplicate;try{duplicate=ledger.lookup(principal,mcpSession,requestId,hash);}catch(RuntimeException invalid){r.release();throw invalid;}
        if(duplicate!=null){r.release();Request previous=requests.get(duplicate);if(previous==null)throw new IllegalArgumentException("Request result expired; operation will not be replayed (request "+duplicate+")");return status(previous,false);}
        if(!capacity.tryAcquire()){r.release();throw new IllegalArgumentException("Approval queue is full");}r.admitted=true;
        try{ledger.reserve(principal,mcpSession,requestId,hash,value.path("id").asText());record(r,"requested","");}catch(RuntimeException e){releaseAdmission(r);r.release();throw e;}
        requests.put(value.path("id").asText(),r);trimHistory();
        if(agents.authorization.automatic){AgentAuthorization.approved(value);try{validate(r);agents.authorization.audit(principal,mcpSession,value.path("type").asText(),r.scope);submit(r,"startup_yolo");}catch(RuntimeException failure){r.state="failed_to_submit";r.release();releaseAdmission(r);throw failure;}}
        else if(readProof!=null){useReadPolicy(r,readProof);submit(r,"select_permission");}
        else if(matched!=null){usePolicy(r,matched);submit(r,"reusable_policy");}
        else if(unitCover!=null){useScriptCover(r,unitCover);submit(r,"script_permissions");}
        // targetDefaults: the server filled in the connection's own database/schema; the agent named no target.
        else if(!forceExactReview&&verifiedRead&&(input.path("targetDefaults").asBoolean(false)||!input.has("database")&&!input.has("schema"))&&agents.permitsRead(principal,"query",b)){value.put("authorizationReason","Legacy read policy (unchanged scope)");submit(r,"legacy_policy");}
        else if(full!=null){useMode(r,full,false);submit(r,"approval_mode");}
        else if(assisted!=null){useMode(r,assisted,true);submit(r,"approval_mode");}
        if(r.state.equals("awaiting_approval"))onPending.accept(value.path("id").asText());return status(r,false);
    }
    /** A statement of a multi-statement script that an existing rule already covers. */
    record UnitCover(String sql,ObjectNode value,ReusableOperation.Result operation,String policyId,String match,ArrayNode readProof,ReadQueries.Analysis read){}
    /** A reusable decision must be one the reviewer was actually offered (some reviews offer only Allow once). */
    private static boolean offered(Request r,String action){
        for(JsonNode choice:r.value.path("approvalChoices"))if(choice.path("action").asText().equals(action))return choice.path("enabled").asBoolean()&&(ReusableApprovals.exact(action)||r.operation.eligible());
        return false;
    }
    static ArrayNode choices(ReusableOperation.Result op,boolean sessionAlive){
        ArrayNode out=Profiles.JSON.createArrayNode();
        String[] labels={"Allow once","Always allow this session","Always allow","Allow similar statements this session","Always allow similar statements"};
        String[] actions={"approve_once",ReusableApprovals.SESSION_EXACT,ReusableApprovals.EXACT,ReusableApprovals.SESSION,ReusableApprovals.SIMILAR};
        String[] lifetimes={"once","mcp_session","until_revoked","mcp_session","until_revoked"};
        for(int i=0;i<actions.length;i++){
            boolean exact=i<3,enabled=i==0||sessionAlive&&(exact||op.eligible());
            String reason=i==0?"Run this request once":!sessionAlive?"A live MCP session is required":exact?(i==1?"Run this exact statement again without asking until this agent session ends":"Run this exact statement against this target without asking, for all local agents, until revoked"):op.eligible()?op.reason():op.reason();
            out.addObject().put("action",actions[i]).put("label",labels[i]).put("enabled",enabled).put("reason",reason).put("lifetime",lifetimes[i]).put("match",i==0?"request":exact?"exact":"category");
        }
        return out;
    }
    /**
     * Per-statement coverage of a script, with the same execution safeguards as a single covered statement.
     * Either every statement is a SELECT inside the agent's SELECT permissions (the script then runs in a
     * verified read-only session with every relation checked, like one SELECT), or every statement matches a
     * saved statement rule (target and references verified like a single matched statement). Anything else,
     * including a mix of the two, goes to the approval prompt. The statements checked here are exactly the
     * statements executed: QueryJobs runs scriptUnits instead of re-splitting the SQL.
     */
    /** Each statement of a script that is made only of verified SELECTs, or null when this is not a multi-statement script. */
    private static List<ReadQueries.Analysis> scriptReads(String sql,ObjectNode scope,int parameters){
        List<SqlScript.Unit> units;
        try{units=SqlScript.extract(sql,scope.path("vendor").asText(""));}catch(RuntimeException unsplittable){return null;}
        if(units.size()<2)return null;
        if(parameters>0)throw new IllegalArgumentException("Scripts with bound parameters require one-time review");
        List<ReadQueries.Analysis> out=new ArrayList<>();
        for(SqlScript.Unit unit:units)try{out.add(ReadQueries.analyze(unit.sql(),scope));}catch(IllegalArgumentException e){throw new IllegalArgumentException("Statement "+unit.index()+": "+e.getMessage());}
        return out;
    }
    private static final java.util.regex.Pattern SELECT_START=java.util.regex.Pattern.compile("(?is)^(?:\\s|--[^\\n]*\\n|/\\*.*?\\*/|\\()*(SELECT|WITH)\\b.*");
    /** Whether every statement starts as a SELECT (or WITH ... SELECT): the SELECT rows are then shown, disabled when not verified. */
    private static boolean onlySelects(String sql,ObjectNode scope){
        try{List<SqlScript.Unit> units=SqlScript.extract(sql,scope.path("vendor").asText(""));return !units.isEmpty()&&units.stream().allMatch(u->SELECT_START.matcher(u.sql()).matches());}
        catch(RuntimeException unsplittable){return SELECT_START.matcher(sql).matches();}
    }
    private List<UnitCover> coverUnits(String principal,String mcpSession,ObjectNode value,ObjectNode scope,String sql){
        List<SqlScript.Unit> units;
        try{units=SqlScript.extract(sql,scope.path("vendor").asText(""));}catch(RuntimeException unsplittable){return null;}
        if(units.size()<2||units.stream().anyMatch(unit->unit.parameters()>0))return null;
        List<UnitCover> selects=new ArrayList<>();
        for(SqlScript.Unit unit:units){
            try{
                ReadQueries.Analysis a=ReadQueries.analyze(unit.sql(),scope);
                ArrayNode proof=reads.match(principal,mcpSession,scope,a.relations());if(proof==null)break;
                selects.add(new UnitCover(unit.sql(),null,null,null,null,proof,a));
            }catch(IllegalArgumentException notCoveredRead){break;}
        }
        if(selects.size()==units.size())return selects;
        List<UnitCover> out=new ArrayList<>();
        for(SqlScript.Unit unit:units){
            String u=unit.sql();
            ObjectNode unitValue=value.deepCopy().put("sql",u);unitValue.set("parameters",Profiles.JSON.createArrayNode());
            ReusableOperation.Result op=ReusableOperation.classify(u,scope);
            ObjectNode policy=reusable.match(principal,mcpSession,unitValue,scope,op);
            if(policy==null)return null;
            out.add(new UnitCover(u,unitValue,op,policy.path("id").asText(),policy.path("match").asText(),null,null));
        }
        return out;
    }
    /** Coverage of each statement for the approval prompt's per-statement badges. */
    private ArrayNode statementCoverage(String principal,String mcpSession,ObjectNode value,ObjectNode scope,String sql){
        ArrayNode out=Profiles.JSON.createArrayNode();List<SqlScript.Unit> units;
        try{units=SqlScript.extract(sql,scope.path("vendor").asText(""));}catch(RuntimeException unsplittable){return out;}
        for(SqlScript.Unit unit:units){
            ObjectNode row=out.addObject().put("index",unit.index()).put("sql",ReusableApprovals.abbreviated(unit.sql())).put("allowed",false);
            try{ReadQueries.Analysis a=ReadQueries.analyze(unit.sql(),scope);row.put("kind","select");if(!a.functions()&&reads.match(principal,mcpSession,scope,a.relations())!=null){row.put("allowed",true).put("rule","SELECT permission");continue;}}catch(IllegalArgumentException notRead){row.put("kind","statement");}
            if(unit.parameters()==0){ObjectNode unitValue=value.deepCopy().put("sql",unit.sql());unitValue.set("parameters",Profiles.JSON.createArrayNode());ObjectNode policy=reusable.match(principal,mcpSession,unitValue,scope,ReusableOperation.classify(unit.sql(),scope));if(policy!=null)row.put("allowed",true).put("rule",policy.path("match").asText().equals("exact")?"Always allow (exact)":"Always allow similar");}
        }
        return out;
    }
    private void usePolicy(Request r,JsonNode policy){
        r.policyId=policy.path("id").asText();r.value.set("matchedPolicy",policy.deepCopy());r.value.put("authorizationReason","Matched "+policy.path("match").asText()+" permission within the exact target scope");
        // Engines without a verified target check can only hold exact-statement rules (similar rules need
        // ReusableOperation's verified grammar); those re-run the approved statement like Allow once.
        if(QueryJobs.verifiableTarget(r.scope.path("vendor").asText())||!policy.path("match").asText().equals("exact")){r.value.set("reusableScope",r.scope.deepCopy());r.value.put("reusableRead",r.operation.readOnly());}
    }
    private void useScriptCover(Request r,List<UnitCover> cover){
        r.unitCover=cover;ArrayNode units=r.value.putArray("scriptUnits");
        if(cover.getFirst().readProof()!=null){
            ArrayNode proof=Profiles.JSON.createArrayNode(),relations=Profiles.JSON.createArrayNode();
            for(UnitCover u:cover){proof.addAll(u.readProof());relations.addAll(u.read().json());units.add(u.read().sql());reads.used(r.principal,u.readProof(),"select_or_metadata");}
            r.value.put("readSession",r.mcpSession);r.value.set("readPermissionProof",proof);r.value.set("reusableScope",r.scope.deepCopy());
            r.value.put("reusableRead",true).put("readFunctions",cover.stream().anyMatch(u->u.read().functions())).put("authorizationReason","Every statement is a SELECT within your SELECT permissions");r.value.set("readRelations",relations);
        }else{
            boolean readOnly=true;for(UnitCover u:cover){units.add(u.sql());readOnly&=u.operation().readOnly();}
            boolean exactOnly=cover.stream().allMatch(u->"exact".equals(u.match()));
            if(QueryJobs.verifiableTarget(r.scope.path("vendor").asText())||!exactOnly){r.value.set("reusableScope",r.scope.deepCopy());r.value.put("reusableRead",readOnly);}
            r.value.put("authorizationReason","Every statement is covered by a saved rule");
        }
    }
    /**
     * Authorized by the session's approval mode. Full Access runs the request like Allow once; Assisted runs the
     * canonical read statements in a verified read-only session, like a SELECT permission. The grant is checked
     * again right before execution, so changing the mode stops queued work.
     */
    private void useMode(Request r,JsonNode grant,boolean read){
        r.modeId=grant.path("id").asText();
        AgentAuthorization.byMode(r.value,ApprovalModes.reason(grant,r.value.path("connectionName").asText(),read)).put("approvalMode",grant.path("mode").asText());
        if(!read||r.value.has("planSql"))return;
        r.value.set("reusableScope",r.scope.deepCopy());r.value.put("reusableRead",true).put("readVerified",true).put("readFunctions",r.safety.functions());
        ArrayNode relations=r.value.putArray("readRelations");r.safety.relations().forEach(x->relations.add(x.json()));
        if(r.safety.units().size()==1)r.value.put("readExecutionSql",r.safety.units().getFirst());
        else{ArrayNode units=r.value.putArray("scriptUnits");r.safety.units().forEach(units::add);}
    }
    /** Approves the requests still waiting that the session's approval mode now covers (requests made before the change). */
    synchronized void applyModes(){
        reap();
        for(Request r:List.copyOf(requests.values())){
            if(!r.state.equals("awaiting_approval")||r.target==null)continue;
            ObjectNode full=modes.covering(r.principal,r.mcpSession,r.target,r.reach,ApprovalModes.FULL,false);
            ObjectNode grant=full!=null?full:r.safety.read()?modes.covering(r.principal,r.mcpSession,r.target,r.reach,ApprovalModes.ASSISTED,false):null;
            if(grant==null)continue;
            try{validate(r);}catch(RuntimeException stale){continue;} // changed connection or ended session: leave it for review or expiry
            useMode(r,grant,full==null);
            try{submit(r,"approval_mode");}catch(RuntimeException failed){/* submit marked it failed_to_submit */}
        }
    }
    /** The browser view of one request (after a mode change re-evaluated it). */
    synchronized JsonNode view(String id){Request r=requests.get(id);if(r==null)throw new IllegalArgumentException("Approval request expired");return status(r,true);}
    synchronized boolean has(String id){return requests.containsKey(id);}
    private void useReadPolicy(Request r,ArrayNode proof){
        r.readProof=proof;r.value.put("readSession",r.mcpSession);r.value.set("readPermissionProof",proof.deepCopy());r.value.set("reusableScope",r.scope.deepCopy());r.value.put("reusableRead",true).put("authorizationReason","Scoped SELECT permission");
        r.value.put("readExecutionSql",r.readAnalysis.sql());r.value.set("readRelations",r.readAnalysis.json());r.value.put("readFunctions",r.readAnalysis.functions());
        reads.used(r.principal,proof,"select_or_metadata");
    }
    synchronized void readPermissionsChanged(String principal){
        for(Request r:requests.values())if(r.principal.equals(principal)&&r.readProof!=null)try{reads.require(r.principal,r.mcpSession,r.readProof);}catch(RuntimeException revoked){
            if(!r.jobId.isEmpty())try{jobs.cancel(jobs.require("agent:"+r.principal,r.jobId));}catch(IllegalArgumentException ignored){}
        }
    }
    static ObjectNode classify(String sql){ObjectNode out=Profiles.JSON.createObjectNode().put("approvalRequired",true).put("scopeVerified",false);try{
        var statements=net.sf.jsqlparser.parser.CCJSqlParserUtil.parseStatements(sql,p->p.withTimeOut(500));ArrayNode names=out.putArray("statements");boolean destructive=false;
        for(var statement:statements){String name=statement.getClass().getSimpleName();names.add(name);if(Set.of("Drop","Delete","Truncate","Alter","Merge","Update","Grant","Revoke").contains(name))destructive=true;}
        out.put("risk",destructive?"destructive":"review_required").put("parsed",true);
    }catch(Exception e){out.put("risk","unknown_native_statement").put("parsed",false);}
        return out;
    }
    synchronized JsonNode list(){reap();ArrayNode out=Profiles.JSON.createArrayNode();for(Request r:requests.values())out.add(status(r,true));return out;}
    synchronized JsonNode get(String principal,String id){reap();Request r=require(principal,id);authorize(r);return status(r,false);}
    synchronized JsonNode decide(String session,String id,boolean approved,boolean acknowledged){
        return decide(session,id,approved?"approve_once":"reject",acknowledged);
    }
    synchronized JsonNode decide(String session,String id,String action,boolean acknowledged){return decide(session,id,action,acknowledged,Profiles.JSON.createObjectNode());}
    synchronized JsonNode decide(String session,String id,String action,boolean acknowledged,JsonNode options){
        reap();Request r=requests.get(id);if(r==null||!r.state.equals("awaiting_approval"))throw new IllegalArgumentException("Approval request expired or already consumed");
        if(action.equals("reject")){record(r,"rejected",session);r.state="rejected";r.release();return status(r,true);}
        if(action.equals(ReadPermissions.ACTION)){
            if(!acknowledged||r.readAnalysis==null||!r.value.path("selectPermission").path("eligible").asBoolean())throw new IllegalArgumentException("This request is not eligible for SELECT permissions");
            validate(r);ObjectNode prepared=reads.prepare(r.principal,r.mcpSession,options.path("readGrant"),null,null);
            List<ObjectNode> candidates=new ArrayList<>(reads.active(r.principal,r.mcpSession,r.scope));candidates.add(prepared);
            if(r.readUnits!=null){
                // A script of SELECTs: the new permission (with any existing ones) must cover every statement.
                List<UnitCover> cover=new ArrayList<>();
                for(var u:r.readUnits){ArrayNode proof=reads.match(candidates,r.scope,u.relations());if(proof==null)throw new IllegalArgumentException("The selected permission does not cover every statement in this script");cover.add(new UnitCover(u.sql(),null,null,null,null,proof,u));}
                reads.save(session,prepared,null);useScriptCover(r,cover);record(r,"authorized_select_permission",session);submit(r,session);return status(r,true);
            }
            ArrayNode proof=reads.match(candidates,r.scope,r.readAnalysis.relations());
            if(proof==null)throw new IllegalArgumentException("The selected permission does not cover every referenced object");
            reads.save(session,prepared,null);useReadPolicy(r,proof);record(r,"authorized_select_permission",session);submit(r,session);return status(r,true);
        }
        if(ReusableApprovals.ACTIONS.contains(action)){
            if(!acknowledged)throw new IllegalArgumentException("An explicit human approval decision is required");
            validate(r);if(!offered(r,action))throw new IllegalArgumentException("Reusable approval unavailable: "+(ReusableApprovals.exact(action)?"this request only offers Allow once":r.operation.reason()));
            record(r,"authorized_"+action,session);
            ObjectNode policy=reusable.grant(r.principal,r.mcpSession,action,r.value,r.scope,r.operation);usePolicy(r,policy);submit(r,session);return status(r,true);
        }
        if(action.equals("mode")){
            // Changes the session's approval mode; this request runs only if the new mode covers it (callers re-evaluate).
            if(r.target==null)throw new IllegalArgumentException("Approval modes are not available for this request");
            validate(r);String[] m=ApprovalModes.parse(options.path("choice").asText());
            modes.set(r.principal,r.mcpSession,m[0],m[1],m[2],r.target,r.value.path("connectionName").asText(),options.path("confirmed").asBoolean(false));
            record(r,"approval_mode_"+m[0],session);return status(r,true);
        }
        if(action.equals("rule")){
            JsonNode choice=ApprovalChoices.find(r.value,options.path("choice").asText());
            if(choice.has("confirm")&&!options.path("confirmed").asBoolean(false))throw new IllegalArgumentException("Confirm this PROD rule first");
            String mapped=choice.path("action").asText(choice.path("id").asText().equals(ApprovalChoices.ONCE)?"approve_once":"");
            if(mapped.isEmpty())throw new IllegalArgumentException("Use Choose tables… for a custom selection");
            ObjectNode extra=Profiles.JSON.createObjectNode();
            if(mapped.equals(ReadPermissions.ACTION))extra.putObject("readGrant").put("lifetime",choice.path("lifetime").asText()).set("selectors",choice.path("selectors").deepCopy());
            return decide(session,id,mapped,true,extra);
        }
        if(!action.equals("approve_once"))throw new IllegalArgumentException("Use the scoped reusable approval choices; legacy SQL grants cannot be created by a new approval");
        if(!acknowledged)throw new IllegalArgumentException("Acknowledge the exact SQL, target and possible effects before approving");validate(r);
        record(r,"authorized",session);
        submit(r,session);
        return status(r,true);
    }
    private void submit(Request r,String session){record(r,"approved",session);r.state="approved";try{ObjectNode job=jobs.approved(r.principal,r.value,()->validate(r),r::release);r.jobId=job.path("id").asText();r.state="submitted";record(r,"submitted",session);}catch(Exception e){r.state="failed_to_submit";releaseAdmission(r);r.release();record(r,"failed_to_submit",session);throw e;}}
    private void authorize(Request r){if(!agents.alive("agent:"+r.principal))throw new SecurityException("Agent revoked");}
    private void validate(Request r){
        agents.authorization.requireSession(r.principal,r.mcpSession);
        if(r.mcpSession!=null&&!reusable.sessions.alive(r.mcpSession,r.principal))throw new IllegalArgumentException("Requesting MCP session expired; request approval again");
        authorize(r);if(!Hashes.revision(profiles.get(r.value.path("connectionId").asText())).equals(r.value.path("profileRevision").asText()))throw new IllegalArgumentException("Connection changed after request; submit a new request for review");
        if(r.readProof!=null)reads.require(r.principal,r.mcpSession,r.readProof);
        if(r.policyId!=null)reusable.require(r.policyId,r.principal,r.mcpSession,r.value,r.scope,r.operation);
        if(r.modeId!=null)modes.require(r.modeId,r.principal,r.mcpSession);
        if(r.unitCover!=null)for(UnitCover u:r.unitCover){if(u.readProof()!=null)reads.require(r.principal,r.mcpSession,u.readProof());else reusable.require(u.policyId(),r.principal,r.mcpSession,u.value(),r.scope,u.operation());}
    }
    synchronized JsonNode cancel(String principal,String id){Request r=require(principal,id);if(r.state.equals("awaiting_approval")){r.state="cancelled";r.release();record(r,"cancelled","");}else if(!r.jobId.isEmpty()&&r.state.equals("submitted")){jobs.cancel(jobs.require("agent:"+principal,r.jobId));record(r,"cancellation_requested","");}return status(r,false);}
    private Request require(String principal,String id){Request r=requests.get(id);if(r==null||!r.principal.equals(principal))throw new SecurityException("Approval request is not owned by this agent");return r;}
    private ObjectNode status(Request r,boolean browser){ObjectNode out=r.value.deepCopy().put("approvalId",r.value.path("id").asText());out.remove(List.of("profileRevision","requestHash","reusableScope","readExecutionSql","readRelations","readFunctions","readCatalog","readPermissionProof","readSession","scriptUnits"));out.put("state",r.state);if(browser){out.put("agentId",r.principal);if(r.target!=null&&r.state.equals("awaiting_approval")){String name=r.value.path("connectionName").asText();out.set("currentMode",modes.current(r.principal,r.mcpSession,r.target,name));out.set("modeChoices",modes.choices(r.principal,r.mcpSession,r.target,name,false));}}if(!r.jobId.isEmpty()){out.put("jobId",r.jobId);try{JsonNode job=jobs.status("agent:"+r.principal,r.jobId);if(browser){ObjectNode summary=((ObjectNode)job).deepCopy();summary.remove(List.of("result","exception"));out.set("job",summary);}else out.set("job",job);String state=job.path("state").asText();if(Set.of("complete","failed","cancelled").contains(state)&&!r.state.equals(state)){r.state=state;r.release();out.put("state",state);record(r,state,"");}}catch(Exception e){out.put("jobExpired",true);if(r.state.equals("submitted")){r.state="result_expired";r.release();out.put("state",r.state);record(r,r.state,"");}}}return out;}
    private void reap(){ledger.reap(reusable.sessions);for(Request r:requests.values())if(!Set.of("awaiting_approval","approved","submitted").contains(r.state))releaseAdmission(r);long now=clock.getAsLong();var iterator=requests.values().iterator();while(iterator.hasNext()){Request r=iterator.next();if(r.state.equals("awaiting_approval")&&(now>=r.value.path("expiresAt").asLong()||!agents.alive("agent:"+r.principal)||r.mcpSession!=null&&!reusable.sessions.alive(r.mcpSession,r.principal))){r.state="expired";r.value.put("failureCode",clock.getAsLong()>=r.value.path("expiresAt").asLong()?"approval_timeout":"access_revoked");r.release();record(r,"expired","");}if(now-r.value.path("expiresAt").asLong()>3600000&&!r.state.equals("submitted")){r.release();releaseAdmission(r);iterator.remove();retainedCount=requests.size();}}}
    private void releaseAdmission(Request r){if(r.admitted){r.admitted=false;capacity.release();}}
    private void trimHistory(){var it=requests.values().iterator();while(requests.size()>64&&it.hasNext()){Request r=it.next();if(!Set.of("awaiting_approval","approved","submitted").contains(r.state)){r.release();releaseAdmission(r);it.remove();}}retainedCount=requests.size();}
    private void record(Request r,String action,String session){try{if(Files.exists(audit)&&Files.size(audit)>4L<<20)Files.move(audit,audit.resolveSibling("agent-approvals.previous.jsonl"),StandardCopyOption.REPLACE_EXISTING);if(!Files.exists(audit)){Files.createFile(audit);Profiles.protect(audit);}ObjectNode row=Profiles.JSON.createObjectNode().put("at",clock.getAsLong()).put("request",r.value.path("id").asText()).put("agent",r.principal).put("binding",r.value.path("bindingId").asText()).put("connection",r.value.path("connectionId").asText()).put("action",action).put("humanSession",session.equals("startup_yolo")?"":session).put("authorizationReason",r.value.path("authorizationReason").asText()).put("sqlHash",Hashes.hash(r.value.path("sql").asText())).put("job",r.jobId).put("policy",r.policyId==null?"":r.policyId).put("category",r.operation==null?"":r.operation.category()).put("scopeHash",r.scope==null?"":Hashes.hash(r.scope.toString()));Files.writeString(audit,row+"\n",StandardCharsets.UTF_8,StandardOpenOption.APPEND);}catch(Exception e){throw new IllegalStateException("Approval audit could not be written; execution is not authorized",e);}}
    synchronized void tick(){reap();for(String principal:requests.values().stream().filter(r->r.readProof!=null).map(r->r.principal).distinct().toList())readPermissionsChanged(principal);for(Request r:requests.values())if(r.state.equals("submitted"))status(r,false);trimHistory();}
    synchronized void sessionEnded(String id){
        reusable.sessions.remove(id);
        for(Request r:requests.values())if(Objects.equals(id,r.mcpSession)){
            if(r.state.equals("awaiting_approval")){r.state="expired";r.value.put("failureCode",clock.getAsLong()>=r.value.path("expiresAt").asLong()?"approval_timeout":"access_revoked");r.release();record(r,"session_expired","");}
            else if(r.state.equals("submitted")&&!r.jobId.isEmpty())try{jobs.cancel(jobs.require("agent:"+r.principal,r.jobId));}catch(IllegalArgumentException ignored){}
        }
    }
    public synchronized void close(){requests.values().forEach(r->{r.release();releaseAdmission(r);});requests.clear();ledger.clear();retainedCount=0;reusable.close();}
}
