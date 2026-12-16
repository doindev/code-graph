package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.sql.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

/** Fixed admission queue, bounded result retention and no result files. */
final class QueryJobs implements AutoCloseable {
    ReadPermissions readPermissions;
    private static final long JOB_RESERVATION=12L<<20;
    private static final int MAX_CELL=8192,MAX_COLUMNS=256;
    final class Job {
        final String id=UUID.randomUUID().toString(),owner,connection;
        volatile Set<String> participatingConnections=Set.of();
        int rowLimit;
        final int byteLimit;
        final long created=System.currentTimeMillis();
        volatile long started,finished,bytes;
        volatile long reservation=JOB_RESERVATION;
        volatile String state="queued",error="";
        volatile Statement statement;
        volatile String progress="";
        volatile String operation="",cancellationReason="",failureCode="";
        volatile String failureContext;
        volatile ObjectNode comparisonProgress;
        final int statementTimeoutSeconds=config.timeoutSeconds();
        volatile int overallTimeoutSeconds;
        private Job parentJob;
        private final Set<Job> children=ConcurrentHashMap.newKeySet();
        volatile Thread thread;
        volatile boolean cancelled;
        volatile JsonNode result;
        volatile Runnable accessCheck=()->{};
        volatile String permissionReview="";
        volatile boolean permissionDiscovery,releaseOnFinish;
        volatile JsonNode exception;
        // Retained workflow targets are server-only; never accepted from an agent's comparison payload.
        volatile ObjectNode schemaScope,schemaRequest;
        volatile ObjectNode planScope,planRequest;
        // Guarded by QueryJobs: retained consumers keep the original reservation accounted.
        private int retainedUses;
        volatile ObjectNode decision;
        volatile String outcome="";
        boolean designerPlanUsed;
        private String decisionAction="";
        private ScheduledFuture<?> activeDeadline;
        private long activeRemainingNanos,activeStartedNanos;
        Job(String owner,String connection){this.owner=owner;this.connection=connection;rowLimit=owner.startsWith("agent:")?Math.min(100,config.agentRows()):config.uiRows();byteLimit=owner.startsWith("agent:")?1<<20:4<<20;}
        private record Observation(String state,long started,long finished,long bytes,String error,String progress,
                                   String outcome,boolean cancelled,boolean result,boolean exception,String decision) {}
        private Observation observed;
        private long revision;
        private final Object revisionLock=new Object();
        long revision(){return json().path("revision").asLong();}
        ObjectNode json(){
            accessCheck.run();
            synchronized(revisionLock){
                // Derive the revision from the exact captured response, never from an earlier field read.
                // finished is the volatile publication fence for terminal output.
                long completed=finished;String visibleState=state;
                if(completed==0&&Set.of("complete","failed","cancelled").contains(visibleState))visibleState="running";
                ObjectNode n=Profiles.JSON.createObjectNode().put("id",id).put("cancellationRequested",cancelled)
                        .put("state",visibleState).put("created",created).put("started",started).put("finished",completed)
                        .put("bytes",bytes).put("error",error).put("progress",progress);
                if(!operation.isEmpty()){n.put("operation",operation).put("timeoutSeconds",overallTimeoutSeconds);if(!failureCode.isEmpty())n.put("errorCode",failureCode);ObjectNode visibleProgress=comparisonProgress;if(visibleProgress!=null)n.set("comparisonProgress",visibleProgress.deepCopy());}
                String capturedOutcome=outcome;JsonNode capturedResult=result,capturedException=exception;ObjectNode capturedDecision=decision;
                if(!capturedOutcome.isEmpty())n.put("outcome",capturedOutcome);
                if(capturedResult!=null)n.set("result",capturedResult);
                if(capturedException!=null)n.set("exception",capturedException);
                if(capturedDecision!=null)n.set("decision",capturedDecision.deepCopy());
                var current=new Observation(n.path("state").asText(),n.path("started").asLong(),completed,n.path("bytes").asLong(),
                        n.path("error").asText(),n.path("progress").asText(),capturedOutcome,n.path("cancellationRequested").asBoolean(),
                        capturedResult!=null,capturedException!=null,n.path("decision").path("id").asText());
                if(!current.equals(observed)){observed=current;revision++;}
                return n.put("revision",revision);
            }
        }
        synchronized void beginActiveBudget(int seconds){activeRemainingNanos=TimeUnit.SECONDS.toNanos(seconds);resumeActiveBudget();}
        synchronized void pauseActiveBudget(){if(activeStartedNanos==0)return;activeRemainingNanos=Math.max(0,activeRemainingNanos-(System.nanoTime()-activeStartedNanos));activeStartedNanos=0;if(activeDeadline!=null)activeDeadline.cancel(false);activeDeadline=null;}
        synchronized void resumeActiveBudget(){if(cancelled)return;if(activeRemainingNanos<=0){QueryJobs.this.cancel(this,"deadline_exceeded");return;}activeStartedNanos=System.nanoTime();activeDeadline=timer.schedule(()->QueryJobs.this.cancel(this,"deadline_exceeded"),activeRemainingNanos,TimeUnit.NANOSECONDS);}
        synchronized void stopActiveBudget(){pauseActiveBudget();activeRemainingNanos=0;}
        int remainingSeconds(){
            if(parentJob!=null){if(cancelled)throw new CancellationException();return parentJob.remainingSeconds();}
            synchronized(this){
            if(cancelled)throw new CancellationException();
            if(activeRemainingNanos==0&&activeStartedNanos==0)return statementTimeoutSeconds;
            long remaining=activeRemainingNanos;if(activeStartedNanos!=0)remaining-=System.nanoTime()-activeStartedNanos;
            if(remaining<=0){QueryJobs.this.cancel(this,"deadline_exceeded");throw new CancellationException();}
            return (int)Math.max(1,Math.min(statementTimeoutSeconds,TimeUnit.NANOSECONDS.toSeconds(remaining+999_999_999L)));
            }
        }
        void comparisonProgress(String phase,String side,String object,int processed,int total){
            comparisonProgress=Profiles.JSON.createObjectNode().put("phase",phase).put("side",side).put("object",object).put("processed",processed).put("total",total);
            progress=phase+(side.isEmpty()?"":" · "+side)+(object.isEmpty()?"":" · "+object)+(total>0?" · "+processed+" / "+total:"");
            if(parentJob!=null){parentJob.comparisonProgress=comparisonProgress.deepCopy();parentJob.progress=progress;}
        }
        synchronized String awaitDecision(ObjectNode prompt,int seconds)throws InterruptedException {
            pauseActiveBudget();decisionAction="";long expires=System.currentTimeMillis()+seconds*1000L;prompt.put("expiresAt",expires);decision=prompt;state="awaiting_decision";
            while(decisionAction.isEmpty()&&!cancelled){long remaining=expires-System.currentTimeMillis();if(remaining<=0)break;wait(remaining);}
            String action=cancelled||decisionAction.isEmpty()?"cancel":decisionAction;if(decisionAction.isEmpty())cancelled=true;decision=null;decisionAction="";
            if(!cancelled){state="running";resumeActiveBudget();}return action;
        }
        synchronized void decide(String decisionId,String action){if(decision==null||!state.equals("awaiting_decision"))throw new IllegalArgumentException("Job is not awaiting a decision");if(!decision.path("id").asText().equals(decisionId))throw new IllegalArgumentException("Stale SQL error decision");boolean allowed=false;for(JsonNode candidate:decision.path("actions"))if(candidate.asText().equals(action)){allowed=true;break;}if(!allowed)throw new IllegalArgumentException("Decision is not safe for this statement");decisionAction=action;notifyAll();}
    }
    interface Task {JsonNode run(Job job,Connection connection)throws Exception;}
    private interface CatalogTask extends Task {}
    interface LocalTask {JsonNode run(Job job)throws Exception;}
    private final Connections connections;
    private final Predicate<String> alive;
    private final Map<String,Job> jobs=new LinkedHashMap<>();
    private final ThreadPoolExecutor workers;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("dba-deadlines").factory());
    private volatile DbaConfig config;
    QueryJobs(Connections connections,DbaConfig config,Predicate<String> alive){this.connections=connections;this.config=config;this.alive=alive;
        workers=new ThreadPoolExecutor(config.concurrency(),config.concurrency(),30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(16),Thread.ofVirtual().name("dba-query-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
        timer.scheduleAtFixedRate(this::reap,1,1,TimeUnit.SECONDS);
    }
    synchronized ObjectNode submit(String owner,String connection,Task task) {
        reap();if(jobs.size()>=32 || reservedBytes()+JOB_RESERVATION>config.memoryBytes())throw new IllegalArgumentException("DBA result allowance full; close results before submitting more work");
        Job job=new Job(owner,connection);jobs.put(job.id,job);
        try{workers.execute(new QueuedTask(()->run(job,task),()->{job.state="cancelled";job.finished=System.currentTimeMillis();}));}catch(RejectedExecutionException e){jobs.remove(job.id);throw new IllegalArgumentException("DBA queue full");}
        return job.json();
    }
    private void run(Job job,Task task){
        if(job.cancelled||!alive.test(job.owner)){job.state="cancelled";job.finished=System.currentTimeMillis();return;}
        job.started=System.currentTimeMillis();job.state="running";
        ScheduledFuture<?> deadline=timer.schedule(()->cancel(job),config.timeoutSeconds(),TimeUnit.SECONDS);
        try(Connection c=connections.open(job.connection)){
            if(job.cancelled)throw new CancellationException();
            c.setAutoCommit(false);
            // CatalogTask accepts no supplied SQL: its fixed catalog reads remain safe on drivers
            // that cannot change JDBC readOnly (notably SQLite and DuckDB).
            if(!(task instanceof CatalogTask))c.setReadOnly(true);
            boolean postgres=c.getMetaData().getDatabaseProductName().equalsIgnoreCase("PostgreSQL");
            if(postgres){try(Statement setup=c.createStatement()){setup.execute("SET LOCAL statement_timeout = "+(config.timeoutSeconds()*1000));setup.execute("SET LOCAL lock_timeout = 3000");setup.execute("SET TRANSACTION READ ONLY");if(job.owner.startsWith("agent:"))setup.execute("SET LOCAL search_path = pg_catalog");}}
            try {JsonNode result=task.run(job,c);if(job.cancelled||!alive.test(job.owner))throw new CancellationException();byte[] serialized=Profiles.JSON.writeValueAsBytes(result);
                if(serialized.length>job.byteLimit)throw new IllegalArgumentException("Result exceeds byte limit");
                job.bytes=serialized.length;job.result=result;job.state="complete";
            }finally{c.rollback();}
        }catch(Exception e){job.result=null;job.bytes=0;job.state=job.cancelled?"cancelled":"failed";
            // SQLException messages can contain passwords and driver URLs: FailureDetails redacts vault values and URL credentials.
            job.exception=failure(job.connection,e);
            job.error=job.cancelled?"Cancelled or timed out":e instanceof IllegalArgumentException?e.getMessage():job.exception.path("summary").asText();
        }finally{deadline.cancel(false);job.statement=null;job.finished=System.currentTimeMillis();}
    }
    synchronized ObjectNode local(String owner,LocalTask task,Runnable cleanup){
        return local(owner,"",task,cleanup);
    }
    /** Draft tests have no saved profile; reserve native decoding before opening their client. */
    synchronized void reserveNative(Job job){
        if(jobs.get(job.id)!=job||job.finished!=0||job.cancelled||!alive.test(job.owner))
            throw new CancellationException("Connection test no longer owns an active job");
        long required=64L<<20;
        if(job.reservation>=required)return;
        if(reservedBytes()+required-job.reservation>config.memoryBytes())
            throw new IllegalArgumentException("DBA allowance full; native connection tests require 64 MiB including temporary decoding. Release completed jobs or increase the DBA allowance.");
        job.reservation=required;
    }
    synchronized ObjectNode local(String owner,String connection,LocalTask task,Runnable cleanup){
        return local(owner,connection,task,cleanup,config.timeoutSeconds());
    }
    static final int FILE_SELECTION_TIMEOUT_SECONDS=90;
    synchronized ObjectNode fileSelection(String owner,LocalTask task,Runnable cleanup){
        return local(owner,"",task,cleanup,FILE_SELECTION_TIMEOUT_SECONDS);
    }
    private synchronized ObjectNode local(String owner,String connection,LocalTask task,Runnable cleanup,int timeoutSeconds){
        return local(owner,connection,task,cleanup,timeoutSeconds,"");
    }
    private synchronized ObjectNode local(String owner,String connection,LocalTask task,Runnable cleanup,int timeoutSeconds,String operation){
        long reservation=!connection.isEmpty()&&DatabaseTransport.of(connections.profile(connection))!=DatabaseTransport.JDBC?64L<<20:owner.startsWith("agent:")?AGENT_RESERVATION:JOB_RESERVATION;
        reap();if(jobs.size()>=32||reservedBytes()+reservation>config.memoryBytes()){cleanup.run();throw new IllegalArgumentException("DBA allowance full; release completed jobs (native operations reserve 64 MiB including temporary decoding)");}
        Job job=new Job(owner,connection);job.operation=operation;job.overallTimeoutSeconds=timeoutSeconds;job.reservation=reservation;jobs.put(job.id,job);
        try{workers.execute(new QueuedTask(()->{
            job.started=System.currentTimeMillis();job.state="running";job.thread=Thread.currentThread();
            var deadline=operation.isEmpty()?timer.schedule(()->cancel(job,"deadline_exceeded"),timeoutSeconds,TimeUnit.SECONDS):null;
            if(!operation.isEmpty())job.beginActiveBudget(timeoutSeconds);
            try{if(job.cancelled||!alive.test(owner))throw new CancellationException();JsonNode result=task.run(job);
                if((job.cancelled||!alive.test(owner))&&!"commit_acknowledged".equals(job.outcome))throw new CancellationException();byte[] bytes=Profiles.JSON.writeValueAsBytes(result);
                if(bytes.length>job.byteLimit)throw new IllegalArgumentException("Setup result too large");job.bytes=bytes.length;job.result=result;job.state="complete";
            }catch(Exception e){job.state=job.cancelled?"cancelled":"failed";ObjectNode described=failure(connection,e);job.error=job.cancelled?"Cancelled or deadline exceeded; a driver may take time to stop":e instanceof IllegalArgumentException?e.getMessage():described.path("summary").asText();job.exception=described;}
            finally{if(deadline!=null)deadline.cancel(false);if(!operation.isEmpty())job.stopActiveBudget();job.thread=null;Thread.interrupted();try{cleanup.run();}finally{job.reservation=JOB_RESERVATION;job.finished=System.currentTimeMillis();}}
        },()->{try{cleanup.run();}finally{job.state="cancelled";job.reservation=JOB_RESERVATION;job.finished=System.currentTimeMillis();}}));}catch(RejectedExecutionException e){jobs.remove(job.id);cleanup.run();throw new IllegalArgumentException("DBA queue full");}return job.json();
    }
    /** Only ApprovalQueue calls this after an authenticated human consumes a stored request. */
    ObjectNode approved(String principal,JsonNode request,Runnable validate,Runnable completed){
        if(request.has("planSql"))return approvedPlan(principal,request,validate,completed);
        String id=request.path("connectionId").asText();
        return local("agent:"+principal,id,job->{
            boolean checkedRead=request.has("readPermissionProof")||request.path("readVerified").asBoolean();
            if(checkedRead)job.accessCheck=validate;
            validate.run();boolean attempted=false,committing=false;Connection c=null;
            Connections.Target target=null;
            try{JsonNode scoped=request.has("reusableScope")?request.path("reusableScope"):request;target=connections.target(id,scoped.path("database").asText());
                c=target.connection();if(!c.getAutoCommit())c.rollback();c.setAutoCommit(true);Connections.selectSchema(c,scoped.path("schema").asText());boolean transactions=c.getMetaData().supportsTransactions();boolean verifiedRead=request.path("authorizationReason").asText().startsWith("Legacy read policy")||request.path("reusableRead").asBoolean();boolean autoCommit=verifiedRead?false:request.path("autoCommit").asBoolean()||!transactions;
                if(request.has("reusableScope")){
                    // Set even when getSchema already matches: PostgreSQL may otherwise retain
                    // extra search_path entries and resolve unqualified names outside this scope.
                    if(Set.of("postgresql","h2").contains(scoped.path("vendor").asText()))c.setSchema(scoped.path("schema").asText());
                    verifyReusableTarget(c,scoped,job);
                }
                if(verifiedRead&&scoped.path("vendor").asText().equals("oracle")){if(!request.has("reusableScope"))OracleReads.verifyTarget(job,c,scoped);}
                else if(verifiedRead&&checkedRead&&c.getMetaData().getDatabaseProductName().equalsIgnoreCase("h2")){
                    // H2 has no read-only transactions: the statement runs only against verified base tables (checked
                    // below) inside a transaction that is always rolled back.
                    if(!transactions)throw new IllegalArgumentException("This driver has no transactions to roll back; request one-time review instead");
                }
                else if(verifiedRead){String product=c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);if(!product.contains("postgresql")&&!product.equals("h2")&&!product.contains("mysql")&&!product.contains("mariadb"))throw new IllegalArgumentException("This driver has no verified read-only session implementation; request one-time review instead");try{c.setReadOnly(true);}catch(SQLException e){throw new IllegalArgumentException("The driver could not establish a verified read-only session");}if(!c.isReadOnly())throw new IllegalArgumentException("The driver did not confirm read-only session mode");}
                else if(transactions)try{c.setReadOnly(false);}catch(SQLFeatureNotSupportedException ignored){}if(transactions)c.setAutoCommit(autoCommit);
                boolean h2=c.getMetaData().getDatabaseProductName().equalsIgnoreCase("h2");
                if(request.path("reusableRead").asBoolean()&&!h2)try(Statement st=c.createStatement()){
                    // Do not rely on JDBC's advisory flag or configurable readOnlyPropagatesToServer.
                    job.statement=st;st.setQueryTimeout(job.remainingSeconds());st.execute("SET TRANSACTION READ ONLY");
                }finally{job.statement=null;}
                if(c.getMetaData().getDatabaseProductName().equalsIgnoreCase("PostgreSQL"))try(Statement st=c.createStatement()){st.execute((autoCommit?"SET ":"SET LOCAL ")+"statement_timeout = "+config.timeoutSeconds()*1000);st.execute((autoCommit?"SET ":"SET LOCAL ")+"lock_timeout = 3000");}
                validate.run();if(job.cancelled||!alive.test(job.owner))throw new CancellationException();
                if(checkedRead){verifyReadReferences(c,request,job);if(h2)verifyBaseTables(c,request,job);
                    // A lone PostgreSQL SHOW reads no relation; it must report the session's real settings.
                    if(scoped.path("vendor").asText().equals("postgresql")&&(!request.path("readRelations").isEmpty()||request.path("readFunctions").asBoolean()))try(Statement safePath=c.createStatement()){safePath.execute("SET LOCAL search_path = pg_catalog");}}
                else if(request.has("reusableScope"))verifyReusableReferences(c,request,job);
                validate.run();if(job.cancelled||!alive.test(job.owner))throw new CancellationException();
                ObjectNode result=Profiles.JSON.createObjectNode();ArrayNode results=result.putArray("results");long affected=0;int remaining=job.rowLimit;
                JsonNode parameters=request.path("parameters");List<SqlScript.Unit> units=agentUnits(job,c,request,parameters.size());result.put("statementCount",units.size());int parameterOffset=0,count=0;
                for(SqlScript.Unit unit:units){
                count=0;
                try(PreparedStatement statement=c.prepareStatement(unit.sql())){
                    job.statement=statement;statement.setQueryTimeout(config.timeoutSeconds());statement.setFetchSize(64);statement.setMaxRows(job.rowLimit+1);
                    for(int i=0;i<unit.parameters();i++)statement.setObject(i+1,Profiles.JSON.convertValue(parameters.get(parameterOffset+i),Object.class));
                    attempted=true;boolean hasRows;
                    try{hasRows=statement.execute();}catch(SQLException failed){if(units.size()==1)throw failed;throw new SQLException("Statement "+unit.index()+" of "+units.size()+" failed: "+failed.getMessage()+(unit.index()>1&&c.getAutoCommit()?" (earlier statements were committed)":" (earlier statements are rolled back unless they committed implicitly, e.g. DDL)"),failed.getSQLState(),failed.getErrorCode(),failed);}
                    while(true){
                        if(job.cancelled||!alive.test(job.owner))throw new CancellationException();if(++count>64)throw new IllegalArgumentException("Too many statement results");
                        if(hasRows){try(ResultSet rs=statement.getResultSet()){ObjectNode data=rows(rs,remaining,Math.max(8192,job.byteLimit/2));if(units.size()>1)data.put("statementIndex",unit.index());remaining=Math.max(0,remaining-data.path("rows").size());validate.run();results.add(data);}}
                        else{long n=statement.getLargeUpdateCount();if(n==-1)break;affected+=n;ObjectNode entry=results.addObject().put("affectedRows",n);if(units.size()>1)entry.put("statementIndex",unit.index());}
                        if(result.toString().length()*2L>job.byteLimit-16384)throw new IllegalArgumentException("Approved query result exceeds the agent result allowance");
                        hasRows=statement.getMoreResults(Statement.CLOSE_CURRENT_RESULT);
                    }
                }
                parameterOffset+=unit.parameters();
                }
                validate.run();if(job.cancelled||!alive.test(job.owner))throw new CancellationException();committing=true;
                // A verified read never commits: whatever it might have touched is rolled back.
                if(transactions&&!autoCommit){if(checkedRead)c.rollback();else c.commit();}
                job.outcome=autoCommit?"auto_commit_completed":"commit_acknowledged";return result.put("affectedRows",affected).put("outcome",job.outcome);
            }catch(Exception e){job.outcome=!attempted?"not_started":committing?"unknown":"partial_or_unknown";if(c!=null&&!committing)try{if(!c.isClosed()&&!c.getAutoCommit()){c.rollback();job.outcome="rollback_requested";}}catch(SQLException ignored){}throw e;
            }finally{job.statement=null;try{if(target!=null)target.close();}finally{/* Completion runs in the job wrapper, including pre-execution cancellation. */}}
        },completed);
    }

    private ObjectNode approvedPlan(String principal,JsonNode request,Runnable validate,Runnable completed){
        String id=request.path("connectionId").asText();ObjectNode scope=(ObjectNode)request.path("planScope"),targetRequest=(ObjectNode)request.path("planRequest");
        String sql=request.path("planSql").asText();JsonNode values=request.path("parameters").deepCopy();
        return local("agent:"+principal,id,job->{
            validate.run();Connections.Target target=null;Connection c=null;
            try{target=connections.target(id,scope.path("database").asText());c=target.connection();if(!c.getAutoCommit())c.rollback();c.setAutoCommit(false);c.setReadOnly(true);Connections.selectSchema(c,scope.path("schema").asText());
                validate.run();job.planScope=scope.deepCopy();job.planRequest=targetRequest.deepCopy();
                ObjectNode result=ExplainPlans.collect(job,c,sql,values,connections.driverLoader(id));if(request.path("planAnalyze").asBoolean())QueryPlanAnalysis.attach(result);else result.put("analysisIncluded",false);
                c.rollback();return result;
            }finally{job.statement=null;if(target!=null)target.close();}
        },completed);
    }


    private static void verifyReadReferences(Connection c,JsonNode request,Job job)throws SQLException{
        JsonNode scope=request.path("reusableScope");if(scope.path("vendor").asText().equals("oracle")){OracleReads.verifyReferences(job,c,request);return;}if(!scope.path("vendor").asText().equals("postgresql"))return;
        if(request.path("readFunctions").asBoolean())try(PreparedStatement check=c.prepareStatement("SELECT 1 FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='pg_catalog' AND p.oid>=16384 AND p.proname IN ("+ReadQueries.functionNames("postgresql").stream().map(n->"'"+n.toLowerCase(Locale.ROOT)+"'").collect(java.util.stream.Collectors.joining(","))+")")){
            // Bootstrap built-ins use reserved OIDs below FirstNormalObjectId. A user-defined
            // overload in the system namespace must not inherit the built-in's permission.
            job.statement=check;check.setQueryTimeout(3);
            try(ResultSet rows=check.executeQuery()){if(rows.next())throw new IllegalArgumentException("Custom pg_catalog function overloads require one-time review; built-in resolution is not verified");}
            finally{job.statement=null;}
        }
        for(JsonNode relation:request.path("readRelations")){
            String schema=relation.path("schema").asText(),name=relation.path("object").asText();
            String q=Character.toString(34),quoted=q+schema.replace(q,q+q)+q+"."+q+name.replace(q,q+q)+q;
            try(PreparedStatement check=c.prepareStatement("SELECT n.nspname, c.relname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE c.oid=pg_catalog.to_regclass(?)")){
                job.statement=check;check.setQueryTimeout(3);check.setString(1,quoted);
                try(ResultSet rows=check.executeQuery()){if(!rows.next()||!schema.equals(rows.getString(1))||!name.equals(rows.getString(2)))throw new SecurityException("Relation resolves outside the SELECT permission");}
                finally{job.statement=null;}
            }
            if(request.path("readFunctions").asBoolean())try(PreparedStatement check=c.prepareStatement("SELECT 1 FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid=a.atttypid JOIN pg_catalog.pg_namespace n ON n.oid=t.typnamespace WHERE a.attrelid=pg_catalog.to_regclass(?) AND a.attnum>0 AND NOT a.attisdropped AND n.nspname<>'pg_catalog'")){
                check.setQueryTimeout(3);check.setString(1,quoted);try(ResultSet rows=check.executeQuery()){if(rows.next())throw new IllegalArgumentException("Custom column types require one-time review when invoking built-in functions");}
            }
        }
    }
    /** Prefix of a verified read's failure that the user should review instead (the agent call re-submits it as a prompt). */
    static final String REVIEW_PREFIX="Needs review: ";
    /** Engines without read-only transactions: every relation must be a base table (views and linked tables can run code). */
    private static void verifyBaseTables(Connection c,JsonNode request,Job job)throws SQLException{
        for(JsonNode relation:request.path("readRelations")){
            if(job.cancelled)throw new CancellationException();
            String database=relation.path("database").asText(),schema=relation.path("schema").asText(),object=relation.path("object").asText();
            if(object.isEmpty())continue;
            boolean found=false;
            try(ResultSet rows=c.getMetaData().getTables(database,schema,object,null)){
                while(rows.next()){
                    if(!object.equals(rows.getString("TABLE_NAME"))||!schema.equals(rows.getString("TABLE_SCHEM")))continue;
                    String type=Objects.toString(rows.getString("TABLE_TYPE"),"").toUpperCase(Locale.ROOT);
                    if(!Set.of("TABLE","BASE TABLE","SYSTEM TABLE").contains(type))throw new IllegalArgumentException(REVIEW_PREFIX+schema+"."+object+" is a "+type.toLowerCase(Locale.ROOT)+"; on this engine only base tables are read without review");
                    found=true;
                }
            }
            if(!found)throw new IllegalArgumentException(REVIEW_PREFIX+schema+"."+object+" was not found as a base table in the approved scope");
        }
    }
    private static void verifyReusableReferences(Connection c,JsonNode request,Job job)throws SQLException{
        JsonNode scope=request.path("reusableScope");
        if(!scope.path("vendor").asText().equals("postgresql"))return;
        // PostgreSQL implicitly searches pg_catalog/pg_temp even after setSchema. Resolve
        // unqualified references through the real session, then verify their actual schema.
        List<String> statements=new ArrayList<>();
        if(request.has("scriptUnits"))request.path("scriptUnits").forEach(unit->statements.add(unit.asText()));else statements.add(request.path("sql").asText());
        for(String statementSql:statements)
        for(var reference:ReusableOperation.classify(statementSql,scope).references()){
            if(job.cancelled)throw new CancellationException();
            String quoted="\""+reference.name().replace("\"","\"\"")+"\"";
            if(reference.qualified())quoted="\""+scope.path("schema").asText().replace("\"","\"\"")+"\"."+quoted;
            try(PreparedStatement check=c.prepareStatement("SELECT n.nspname FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE c.oid=pg_catalog.to_regclass(?)")){
                job.statement=check;check.setQueryTimeout(3);check.setString(1,quoted);
                try(ResultSet rows=check.executeQuery()){if(!rows.next()||!scope.path("schema").asText().equals(rows.getString(1)))throw new SecurityException("Referenced relation is missing or resolves outside the approved schema; use explicit qualification or one-time review");}
                finally{job.statement=null;}
            }
        }
    }
    /** Engines verifyReusableTarget can check (Oracle additionally needs 19c or later at run time). */
    static boolean verifiableTarget(String vendor){return Set.of("postgresql","mysql","mariadb","h2","oracle").contains(vendor);}
    private static void verifyReusableTarget(Connection c,JsonNode scope,Job job)throws SQLException{
        String product=c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT),vendor=scope.path("vendor").asText();
        boolean supported=switch(vendor){case "postgresql"->product.equals("postgresql");case "mysql"->product.contains("mysql");case "mariadb"->product.contains("mariadb")||product.contains("mysql");case "h2"->product.equals("h2");case "oracle"->product.contains("oracle")&&c.getMetaData().getDatabaseMajorVersion()>=19;default->false;};
        if(!supported)throw new SecurityException("Actual database product does not match the reviewed reusable capability");
        if(vendor.equals("oracle")){OracleReads.verifyTarget(job,c,scope);return;}
        if(!scope.path("database").asText().equals(Objects.toString(c.getCatalog(),"")))throw new SecurityException("Effective database differs from permission scope");
        String schema=(vendor.equals("mysql")||vendor.equals("mariadb"))?c.getCatalog():c.getSchema();
        if(!scope.path("schema").asText().equals(Objects.toString(schema,"")))throw new SecurityException("Effective schema differs from permission scope");
    }

    /** Pattern-redacted failure description for callers without a connection context. */
    static ObjectNode exceptionInfo(Throwable error){return FailureDetails.describe(error,null);}
    /** Failure description with this connection's vault secrets redacted from driver text. */
    ObjectNode failure(String connection,Throwable error){return FailureDetails.describe(error,text->connections.redact(connection,text));}

    ObjectNode test(String owner,String id){return submit(owner,id,(job,c)->Profiles.JSON.createObjectNode().put("connected",true).put("database",c.getMetaData().getDatabaseProductName()).put("version",c.getMetaData().getDatabaseProductVersion()));}
    ObjectNode permissionTargets(String owner,String connection,JsonNode input){
        ReadPermissions.fields(input,Set.of("connectionId","kind","database","schema","offset"));
        String kind=Profiles.text(input,"kind",24);if(!Set.of("databases","schemas","objects").contains(kind))throw new IllegalArgumentException("Unknown target level");
        int offset=input.path("offset").asInt();if(offset<0||offset>1000000||input.has("offset")&&(!input.path("offset").isIntegralNumber()||!input.path("offset").canConvertToInt()))throw new IllegalArgumentException("Invalid target position");
        ObjectNode scope=Profiles.JSON.createObjectNode();if(!kind.equals("databases"))scope.put("database",Profiles.text(input,"database",128));
        if(kind.equals("objects"))Profiles.text(input,"schema",128);
        return catalogRead(owner,connection,scope,(job,c)->{
            ObjectNode result=Profiles.JSON.createObjectNode();ArrayNode items=result.putArray("items");
            DatabaseMetaData md=c.getMetaData();String database=scope.path("database").asText(),schema=input.path("schema").asText();
            boolean oracle=OracleDialect.isOracle(c);
            if(oracle&&kind.equals("databases")){if(offset==0)items.addObject().put("name",OracleDialect.target(job,c,config.timeoutSeconds()).database()).put("type","databases");return result;}
            String catalog=oracle?null:database;
            String escape=md.getSearchStringEscape();String pattern=schema.replace(escape,escape+escape).replace("%",escape+"%").replace("_",escape+"_");
            try(ResultSet rs=kind.equals("databases")?md.getCatalogs():kind.equals("schemas")?md.getSchemas(catalog,null):md.getTables(catalog,pattern,"%",new String[]{"TABLE","VIEW","MATERIALIZED VIEW"})){
                int skipped=0;while(rs.next()){
                    if(job.cancelled)throw new java.util.concurrent.CancellationException();
                    if(skipped++<offset)continue;
                    if(items.size()>=200){result.put("hasMore",true).put("nextOffset",offset+items.size());break;}
                    items.addObject().put("name",rs.getString(kind.equals("databases")?"TABLE_CAT":kind.equals("schemas")?"TABLE_SCHEM":"TABLE_NAME")).put("type",kind.equals("objects")?rs.getString("TABLE_TYPE"):kind);
                }
            }
            return result;
        });
    }
    private static final java.util.concurrent.locks.ReentrantLock[] DESIGNER_LOCKS=java.util.stream.IntStream.range(0,64).mapToObj(i->new java.util.concurrent.locks.ReentrantLock()).toArray(java.util.concurrent.locks.ReentrantLock[]::new);
    private ObjectNode catalogRead(String owner,String id,ObjectNode request,Task catalogTask){
        int timeout=config.timeoutSeconds();
        return submit(owner,id,(CatalogTask)(job,c)->{
            String database=request.path("database").asText("");
            if(OracleDialect.isOracle(c)){
                OracleDialect.Target target=OracleDialect.target(job,c,timeout);
                if(!target.matches(database))throw new SQLException("Oracle connection targets a different service/PDB; choose its own connection");
                return catalogTask.run(job,c);
            }
            if(database.isEmpty()||database.equals(c.getCatalog()))return catalogTask.run(job,c);
            if(!c.getMetaData().getDatabaseProductName().equalsIgnoreCase("PostgreSQL")){
                String original=c.getCatalog();
                // Pool proxies can cache the requested catalog even when a driver silently ignores it.
                Connection physical=c.unwrap(Connection.class);
                try{c.setCatalog(database);if(!database.equals(physical.getCatalog()))throw new SQLFeatureNotSupportedException("This driver cannot switch databases; create a separate connection for this database");return crossCatalogResult(catalogTask.run(job,c));}
                finally{try{c.rollback();c.setCatalog(original);if(!Objects.equals(original,physical.getCatalog()))throw new SQLException("Driver failed to restore the original database");}catch(SQLException failedRestore){connections.discard(id,c);throw failedRestore;}}
            }
            try(PreparedStatement allowed=c.prepareStatement("SELECT 1 FROM pg_catalog.pg_database WHERE datname=? AND datallowconn AND pg_catalog.has_database_privilege(oid,'CONNECT')")){
                job.statement=allowed;allowed.setQueryTimeout(timeout);allowed.setString(1,database);try(ResultSet rs=allowed.executeQuery()){if(!rs.next())throw new IllegalArgumentException("Database is unavailable or CONNECT permission is missing");}finally{job.statement=null;}
            }
            try(var other=connections.openDatabase(id,database,timeout)){
                if(job.cancelled)throw new CancellationException();Connection target=other.connection();target.setReadOnly(true);target.setAutoCommit(false);
                try{return crossCatalogResult(catalogTask.run(job,target));}finally{target.rollback();}
            }
        });
    }
    static final long AGENT_RESERVATION=2L<<20;
    /** Splits approved agent SQL like the editor does, so every engine runs scripts statement by statement. */
    private static List<SqlScript.Unit> agentUnits(Job job,Connection c,JsonNode request,int parameterCount)throws Exception{
        if(request.has("scriptUnits")){
            // A script authorized statement by statement runs exactly the statements that were checked.
            List<SqlScript.Unit> checked=new ArrayList<>();for(JsonNode unit:request.path("scriptUnits"))checked.add(new SqlScript.Unit(checked.size()+1,unit.asText(),0));
            return checked;
        }
        String sql=request.path("readExecutionSql").asText(request.path("sql").asText());
        List<SqlScript.Unit> single=List.of(new SqlScript.Unit(1,sql,parameterCount));
        if(request.has("readExecutionSql"))return single;
        try{
            String engine=ExplainPlans.engine(c.getMetaData());
            List<SqlScript.Unit> units=MysqlDialect.supports(engine)?MysqlScript.extract(sql,DbaLimits.maxSqlBytes(),MysqlScript.Mode.parse(MysqlDialect.mode(job,c))):SqlScript.extract(sql,engine);
            if(units.isEmpty()||units.stream().mapToInt(SqlScript.Unit::parameters).sum()!=parameterCount)return single;
            return units;
        }catch(IllegalArgumentException unsplittable){return single;}
    }
    /** Runs a task on the same open path agents use for SQL: pool, catalog switch, default schema. */
    ObjectNode targeted(String owner,String id,String database,String schema,Task task){
        return local(owner,id,job->{
            try(Connections.Target target=connections.target(id,database==null?"":database)){
                Connection c=target.connection();if(!c.getAutoCommit())c.rollback();
                if(schema!=null&&!schema.isBlank())Connections.selectSchema(c,schema);
                try{c.setReadOnly(true);}catch(SQLException unsupported){/* metadata reads only */}
                try{return task.run(job,c);}finally{try{if(!c.getAutoCommit())c.rollback();}catch(SQLException ignored){}try{c.setReadOnly(false);}catch(SQLException ignored){}}
            }
        },()->{});
    }
    /** Agent dba_test_connection: validity, product and the catalog/schema actually selected. */
    ObjectNode testTarget(String owner,String id,String database,String schema){
        return targeted(owner,id,database,schema,(job,c)->{
            if(!c.isValid(Math.max(1,Math.min(15,job.remainingSeconds()))))throw new SQLException("Connection is not valid");
            DatabaseMetaData m=c.getMetaData();ObjectNode out=Profiles.JSON.createObjectNode().put("ok",true)
                .put("product",m.getDatabaseProductName()).put("version",m.getDatabaseProductVersion());
            try{String catalog=c.getCatalog();if(catalog!=null)out.put("database",catalog);}catch(SQLException ignored){}
            try{String current=c.getSchema();if(current!=null)out.put("schema",current);}catch(SQLException|AbstractMethodError ignored){}
            return out;
        });
    }
    /** Agent dba_describe: schemas, then tables/views, then columns, keys and indexes of one object. */
    ObjectNode describe(String owner,String id,String database,String schema,String object){
        if(schema!=null&&schema.length()>128||object!=null&&object.length()>128||database!=null&&database.length()>128)throw new IllegalArgumentException("Identifier too long (maximum 128 characters)");
        return targeted(owner,id,database,null,(job,c)->{
            DatabaseMetaData m=c.getMetaData();
            // MySQL/MariaDB call a database a schema but JDBC reports it as the catalog and ignores schemaPattern.
            boolean mysql=MysqlDialect.supports(ExplainPlans.engine(m));
            String catalog=database!=null&&!database.isBlank()?database:mysql&&schema!=null&&!schema.isBlank()?schema:c.getCatalog();int limit=Math.max(50,Math.min(1000,job.rowLimit*5)),bytes=job.byteLimit/4;
            ObjectNode out=Profiles.JSON.createObjectNode();
            if(schema==null||schema.isBlank()){
                out.put("level","schemas");try(ResultSet rs=m.getSchemas()){out.set("schemas",rows(rs,limit,bytes));}
                if(out.path("schemas").path("rowCount").asInt()==0)try(ResultSet rs=m.getCatalogs()){out.set("catalogs",rows(rs,limit,bytes));}
                return out;
            }
            String s=storedCase(m,c,catalog,schema,null);
            if(object==null||object.isBlank()){
                out.put("level","objects").put("schema",s);
                try(ResultSet rs=m.getTables(catalog,literal(m,s),"%",null)){out.set("objects",rows(rs,limit,bytes));}
                return out;
            }
            String o=storedCase(m,c,catalog,s,object);
            out.put("level","object").put("schema",s).put("object",o);
            try(ResultSet rs=m.getTables(catalog,literal(m,s),literal(m,o),null)){out.set("object",rows(rs,5,bytes));}
            try(ResultSet rs=m.getColumns(catalog,literal(m,s),literal(m,o),"%")){out.set("columns",rows(rs,limit,bytes));}
            try(ResultSet rs=m.getPrimaryKeys(catalog,s,o)){out.set("primaryKey",rows(rs,64,bytes));}catch(SQLException|UnsupportedOperationException ignored){}
            try(ResultSet rs=m.getImportedKeys(catalog,s,o)){out.set("foreignKeys",rows(rs,256,bytes));}catch(SQLException|UnsupportedOperationException ignored){}
            try(ResultSet rs=m.getIndexInfo(catalog,s,o,false,true)){out.set("indexes",rows(rs,256,bytes));}catch(SQLException|UnsupportedOperationException ignored){}
            if(out.path("columns").path("rowCount").asInt()==0)out.put("message","No columns found for "+s+"."+o+"; check the name with dba_describe on the schema");
            return out;
        });
    }
    /** Identifiers as the database stores them: exact match first, then the database's default case. */
    private static String storedCase(DatabaseMetaData m,Connection c,String catalog,String schema,String object)throws SQLException{
        String name=object==null?schema:object;
        for(String candidate:new LinkedHashSet<>(List.of(name,name.toUpperCase(Locale.ROOT),name.toLowerCase(Locale.ROOT)))){
            if(object==null){try(ResultSet rs=m.getSchemas(catalog,literal(m,candidate))){if(rs.next())return candidate;}catch(SQLException|AbstractMethodError unsupported){return name;}}
            else try(ResultSet rs=m.getTables(catalog,literal(m,schema),literal(m,candidate),null)){if(rs.next())return candidate;}
        }
        return name;
    }
    private static String literal(DatabaseMetaData m,String s)throws SQLException {String e=m.getSearchStringEscape();return s.replace(e,e+e).replace("%",e+"%").replace("_",e+"_");}
    private static JsonNode crossCatalogResult(JsonNode result){if(result instanceof ObjectNode object&&object.has("canDelete"))object.put("canDelete",false).put("canRename",false).put("canTruncate",false).put("canRefresh",false).put("reason","Use a saved connection targeting this database before changing its objects. Browsing does not retarget execution.");return result;}
    static ObjectNode rows(ResultSet rs,int limit)throws Exception{
        return rows(rs,limit,4<<20);
    }
    static ObjectNode rows(ResultSet rs,int limit,int byteLimit)throws Exception{
        ObjectNode result=Profiles.JSON.createObjectNode();ArrayNode cols=result.putArray("columns"),rows=result.putArray("rows");
        ResultSetMetaData m=rs.getMetaData();int count=m.getColumnCount();if(count>MAX_COLUMNS)throw new IllegalArgumentException("Maximum 256 result columns");
        for(int i=1;i<=count;i++){
            var col=cols.addObject().put("id","c"+i).put("label",m.getColumnLabel(i)).put("type",m.getColumnTypeName(i)).put("jdbcType",m.getColumnType(i));
            // Optional JDBC provenance: drivers may omit or not implement these fields.
            try{col.put("name",m.getColumnName(i)).put("table",m.getTableName(i)).put("schema",m.getSchemaName(i));}catch(SQLException|AbstractMethodError unsupported){}
        }
        long bytes=Profiles.JSON.writeValueAsBytes(cols).length;boolean truncated=false,cellsTruncated=false;
        while(rs.next()){
            if(rows.size()>=limit || (rows.size()+1L)*count>16_384){truncated=true;break;}
            ArrayNode row=Profiles.JSON.createArrayNode();
            for(int i=1;i<=count;i++){
                int type=m.getColumnType(i);
                if(type==Types.BINARY||type==Types.VARBINARY||type==Types.LONGVARBINARY||type==Types.BLOB){row.add("[binary preview omitted]");cellsTruncated=true;continue;}
                // MariaDB (among others) does not implement character streams for numeric values.
                // Scalar types have bounded representations; retain streaming only for text/LOBs.
                if(Set.of(Types.BOOLEAN,Types.BIT,Types.TINYINT,Types.SMALLINT,Types.INTEGER,Types.BIGINT,Types.FLOAT,Types.REAL,Types.DOUBLE,Types.NUMERIC,Types.DECIMAL,Types.DATE,Types.TIME,Types.TIMESTAMP,Types.TIME_WITH_TIMEZONE,Types.TIMESTAMP_WITH_TIMEZONE).contains(type)){
                    if(m.getPrecision(i)>MAX_CELL){row.add("[oversized numeric preview omitted]");cellsTruncated=true;continue;}
                    String value=rs.getString(i);if(value==null)row.addNull();else{if(value.length()>MAX_CELL){value=value.substring(0,MAX_CELL);cellsTruncated=true;}row.add(value);}continue;
                }
                try(Reader reader=ExplainPlans.textReader(rs,i,MAX_CELL)){
                    if(reader==null){row.addNull();continue;}
                    char[] buffer=new char[MAX_CELL+1];int offset=0,n;while(offset<buffer.length&&(n=reader.read(buffer,offset,buffer.length-offset))>0)offset+=n;
                    if(offset>MAX_CELL){offset=MAX_CELL;cellsTruncated=true;}row.add(new String(buffer,0,offset));
                }
            }
            long size=Profiles.JSON.writeValueAsBytes(row).length;
            if(bytes+size>byteLimit-32_768L){truncated=true;break;}
            rows.add(row);bytes+=size;
        }
        return result.put("truncated",truncated).put("cellsTruncated",cellsTruncated).put("rowCount",rows.size());
    }
    synchronized Job require(String owner,String id){Job job=jobs.get(id);if(job==null||!job.owner.equals(owner))throw new IllegalArgumentException("Unknown job");return job;}
    synchronized ObjectNode status(String owner,String id){return require(owner,id).json();}
    private final Semaphore statusWaiters=new Semaphore(4);
    ObjectNode status(String owner,String id,JsonNode args,Runnable validate){
        long wait=statusNumber(args,"waitMillis",0,5000);
        long after=statusNumber(args,"afterRevision",-1,Long.MAX_VALUE);
        if(wait>0&&after<0)throw new IllegalArgumentException("waitMillis requires afterRevision from a previous job status");
        boolean admitted=false;long start=System.nanoTime(),deadline=start+wait*1_000_000L;
        try {
            validate.run();Job job=require(owner,id);
            if(after>job.revision())throw new IllegalArgumentException("afterRevision is ahead of this job; use its current revision");
            if(wait>0){if(!statusWaiters.tryAcquire())throw new IllegalArgumentException("job_wait_limit: four status waits are already active");admitted=true;}
            while(true){
                if(Thread.currentThread().isInterrupted())throw new CancellationException("Job status wait cancelled");
                validate.run();if(!alive.test(owner))throw new SecurityException("Job owner is no longer active");
                if(require(owner,id)!=job)throw new IllegalArgumentException("Unknown job");
                long current=job.revision(),now=System.nanoTime();boolean changed=after<0||current>after,terminal=job.finished!=0;
                if(changed||terminal||wait==0||now>=deadline){
                    validate.run();ObjectNode out=job.json();
                    boolean finalChanged=after<0||out.path("revision").asLong()>after,finalTerminal=out.path("finished").asLong()!=0;
                    return out.put("revisionChanged",finalChanged).put("terminal",finalTerminal)
                            .put("timedOut",wait>0&&!finalChanged&&!finalTerminal).put("waitedMillis",Math.max(0,(System.nanoTime()-start)/1_000_000));
                }
                java.util.concurrent.locks.LockSupport.parkNanos(Math.min(50_000_000L,deadline-now));
            }
        }finally{if(admitted)statusWaiters.release();}
    }
    private static long statusNumber(JsonNode args,String key,long fallback,long max){
        if(!args.has(key))return fallback;JsonNode value=args.path(key);
        if(!value.isIntegralNumber()||!value.canConvertToLong()||value.asLong()<0||value.asLong()>max)
            throw new IllegalArgumentException(key+" must be an integer between 0 and "+max);
        return value.asLong();
    }
    synchronized void remove(String owner,String id){Job job=require(owner,id);if(job.finished==0&&job.permissionDiscovery){job.releaseOnFinish=true;cancel(job);return;}if(job.finished==0)throw new IllegalArgumentException("Cancel and wait for completion before releasing this job");if(job.retainedUses>0)throw new IllegalArgumentException("Result is in use by a workflow; wait for it to finish before releasing");jobs.remove(id);}
    void cancel(Job job){cancel(job,"user_cancelled");}
    private void cancel(Job job,String reason){
        synchronized(job){if(job.cancelled||job.finished!=0||job.state.equals("complete"))return;job.cancellationReason=reason;job.cancelled=true;if(job.activeDeadline!=null)job.activeDeadline.cancel(false);job.notifyAll();}
        for(Job child:job.children)cancel(child,reason);Thread thread=job.thread;Statement statement=job.statement;
        if(statement==null){if(thread!=null)thread.interrupt();return;}
        // Give JDBC cancellation a chance to reach the server before interrupting a socket read.
        // Interrupting Oracle first can close its socket while the server continues executing DDL.
        if(thread!=null)try{timer.schedule(()->{if(job.thread==thread&&job.finished==0&&!job.state.equals("complete"))thread.interrupt();},500,TimeUnit.MILLISECONDS);}
        catch(RejectedExecutionException stopping){thread.interrupt();}
        Thread.startVirtualThread(()->{try{statement.cancel();}catch(SQLException ignored){}});
    }
    synchronized void cancelOwner(String owner){jobs.values().stream().filter(j->j.owner.equals(owner)).forEach(this::cancel);}
    synchronized boolean activeConnection(String id){return jobs.values().stream().anyMatch(j->(j.connection.equals(id)||j.participatingConnections.contains(id))&&j.finished==0);}
    synchronized void reap(){long now=System.currentTimeMillis();for(Job j:jobs.values())if(!alive.test(j.owner)&&j.finished==0)cancel(j);jobs.values().removeIf(j->j.finished!=0&&j.retainedUses==0&&(j.releaseOnFinish||!alive.test(j.owner)||now-j.finished>300_000));}
    synchronized void configure(DbaConfig next){int n=next.concurrency();if(n>workers.getMaximumPoolSize()){workers.setMaximumPoolSize(n);workers.setCorePoolSize(n);}else{workers.setCorePoolSize(n);workers.setMaximumPoolSize(n);}config=next;}
    private long reservedBytes(){return jobs.values().stream().mapToLong(job->job.reservation).sum();}
    synchronized ObjectNode telemetry(){return Profiles.JSON.createObjectNode().put("memoryBudget",config.memoryBytes()).put("reservedBytes",reservedBytes()).put("retainedResultBytes",jobs.values().stream().mapToLong(j->j.bytes).sum()).put("activeJobs",workers.getActiveCount()).put("queuedJobs",workers.getQueue().size()).put("retainedJobs",jobs.size()).put("concurrency",config.concurrency()).put("heapUsed",Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory()).put("hardProcessLimit",false);}
    private static final class QueuedTask implements Runnable {
        private final java.util.concurrent.atomic.AtomicBoolean claimed=new java.util.concurrent.atomic.AtomicBoolean();
        private final Runnable task,discard;
        QueuedTask(Runnable task,Runnable discard){this.task=task;this.discard=discard;}
        public void run(){if(claimed.compareAndSet(false,true))task.run();}
        void discard(){if(claimed.compareAndSet(false,true))discard.run();}
    }
    public void close(){
        synchronized(this){jobs.values().forEach(this::cancel);}
        for(Runnable task:workers.shutdownNow())if(task instanceof QueuedTask queued)ShutdownResources.close("queued job cleanup",queued::discard);
        try{if(!workers.awaitTermination(5,TimeUnit.SECONDS))System.err.println("code-graph: DBA workers did not stop within 5 seconds; closing owned file handles and pools; a driver may still be stopping");}
        catch(InterruptedException e){Thread.currentThread().interrupt();}
        finally{timer.shutdownNow();}
    }
}
