package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Independently owned DBA runtime: the /dba management page (repositories, connections, permissions, activity,
 * settings) and the blocking agent database tools. No graph, MCP transport or visualization dependencies.
 */
public final class DbaRuntime implements AutoCloseable {
    private volatile DbaConfig config;
    private final AgentAuthorization authorization;
    private final Profiles profiles;
    private final BrowserAuth auth;
    private final AgentAccess agents;
    private final Connections connections;
    private final QueryJobs jobs;
    private final ApprovalSettings approvalSettings;
    private final McpSessionSettings mcpSessionSettings;
    private final RuntimeSettings runtimeSettings;
    private volatile ActivityLogSource activityLog;
    private final Repositories repositories;
    /** Supplied by the MCP module once its activity log is open. */
    public void activityLog(ActivityLogSource source){activityLog=source;}
    private volatile SkillSource skills;
    public void skills(SkillSource source){skills=source;}
    private volatile DirectoryBrowser directories;
    /** Supplied by the server so the repository picker lists folders exactly like the graph page's Add project picker. */
    public void directoryBrowser(DirectoryBrowser browser){directories=browser;}
    public ActivityLogSource activityLog(){return activityLog;}
    /** A registered repository, for activity attribution. */
    public record RepositoryRef(String id,String name){}
    /** Resolves the repository a call refers to (by repository id/name, connection, or a path inside it). */
    public Optional<RepositoryRef> repositoryAttribution(JsonNode args){
        Repositories r=repositories;if(r==null||args==null||!args.isObject())return Optional.empty();
        Optional<ObjectNode> found=Optional.empty();
        String repository=args.path("repository").asText("");if(!repository.isBlank())found=r.find(repository);
        if(found.isEmpty()){String connection=args.path("connection").asText(args.path("connectionId").asText(""));if(!connection.isBlank())found=connectionRepository(connection).flatMap(r::get);}
        if(found.isEmpty()){String path=args.path("path").asText("");if(!path.isBlank())found=r.containing(path);}
        return found.map(o->new RepositoryRef(o.path("id").asText(),o.path("name").asText()));
    }
    /** The repository of a connection given by id or (when unique across repositories) by name. */
    Optional<String> connectionRepository(String connection){
        String found=null;int matches=0;
        for(JsonNode p:profiles.list()){if(p.path("id").asText().equals(connection))return Optional.ofNullable(p.path("repositoryId").asText(null));if(Profiles.nameKey(p.path("name").asText()).equals(Profiles.nameKey(connection))){matches++;found=p.path("repositoryId").asText(null);}}
        return matches==1?Optional.ofNullable(found):Optional.empty();
    }
    private final ConnectionSetup setup;
    private final NativeOperations nativeOperations;
    private final ApprovalQueue approvals;
    private final AgentRequests agentRequests;
    private final ApprovalBroker broker;
    private final ApprovalReviewServer reviewServer;
    private final boolean uiEnabled;
    private volatile ProjectContextHost projects=ProjectContextHost.detached();
    private final WorkspaceDiscovery workspaceDiscovery=new WorkspaceDiscovery();
    private final java.util.concurrent.ScheduledExecutorService expiryTimer=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("approval-expiry").factory());
    private final Thread shutdownHook=new Thread(this::close,"dba-shutdown");
    private final ShutdownResources resources=new ShutdownResources();
    private final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
    public DbaRuntime(DbaConfig config)throws IOException {this(config,Vault.system(),true);}
    public DbaRuntime(DbaConfig config,boolean ui)throws IOException {this(config,Vault.system(),ui);}
    public DbaRuntime(DbaConfig config,Vault vault)throws IOException {this(config,vault,true);}
    public DbaRuntime(DbaConfig config,Vault vault,boolean ui)throws IOException {this(config,vault,ui,new DesktopApprovals());}
    DbaRuntime(DbaConfig config,Vault vault,boolean ui,ApprovalBroker.Desktop desktop)throws IOException {
        runtimeSettings=new RuntimeSettings(config.directory());config=runtimeSettings.overlay(config);
        this.config=config;this.uiEnabled=ui;
        resources.own("DBA expiry timer",ShutdownResources.STOP,()->expiryTimer.shutdownNow());
        try {
        authorization=new AgentAuthorization(config.yolo(),config.directory());
        if(config.yolo())System.err.println(AgentAuthorization.WARNING);
        if(!config.yolo()&&config.approvalMode().equals("browser")&&!ui)throw new IllegalArgumentException("Browser approval mode requires --viz");
        if(!config.yolo()&&config.approvalMode().equals("desktop")&&!desktop.available())throw new IllegalArgumentException("Desktop approval mode requires a usable graphical session");
        profiles=resources.own("DBA directory ownership lock",ShutdownResources.OWNERSHIP,new Profiles(config.directory(),vault));
        agents=new AgentAccess(profiles.directory(),authorization);agents.bindLegacyNames(profiles);auth=resources.own("browser sessions",ShutdownResources.FILES,ui?new BrowserAuth(profiles.directory()):null);
        connections=resources.own("connections",ShutdownResources.FILES,new Connections(profiles));jobs=resources.own("jobs",ShutdownResources.WORKERS,new QueryJobs(connections,config,this::ownerAlive));
        approvalSettings=new ApprovalSettings(profiles.directory());
        mcpSessionSettings=new McpSessionSettings(profiles.directory());
        setup=new ConnectionSetup(profiles,jobs,config.driverDownloads());
        repositories=new Repositories(profiles.directory());RepositoryMigration.fromBindingsFile(repositories,profiles,profiles.directory().resolve("project-contexts.json"));
        nativeOperations=resources.own("nativeOperations",ShutdownResources.FILES,new NativeOperations(profiles,jobs));
        approvals=resources.own("approvals",ShutdownResources.STOP,new ApprovalQueue(profiles,agents,jobs));jobs.readPermissions=approvals.reads;
        agentRequests=resources.own("agentRequests",ShutdownResources.STOP,new AgentRequests(profiles,setup,agents,jobs));
        var approvalCapacity=new java.util.concurrent.Semaphore(32);approvals.capacity(approvalCapacity);agentRequests.capacity(approvalCapacity);approvals.otherCount(agentRequests::count);agentRequests.otherCount(approvals::count);
        approvals.approvalTimeout(approvalSettings::timeoutSeconds);agentRequests.approvalTimeout(approvalSettings::timeoutSeconds);
        authorization.sessions(approvals.reusable.sessions);
        agentRequests.sessions(approvals.reusable.sessions);
        agentRequests.nativeOperations(nativeOperations);
        agentRequests.modes(approvals.modes);
        broker=resources.own("approval broker",ShutdownResources.STOP,new ApprovalBroker(config.yolo()?"none":config.approvalMode(),ui,new ApprovalBroker.Requests(){
            public JsonNode list(){return approvalList();}
            public JsonNode decide(String reviewer,String id,String action,boolean acknowledged,JsonNode options){
                boolean agentRequest=agentRequests.has(id);
                JsonNode outcome=agentRequest?agentRequests.decide(reviewer,id,action,acknowledged,options):approvals.decide(reviewer,id,action,acknowledged,options);
                // A mode change covers the session's other waiting requests too, and maybe the one on screen.
                if("mode".equals(action)){approvals.applyModes();agentRequests.applyModes();outcome=agentRequest?agentRequests.view(id):approvals.view(id);}
                return outcome;
            }
        },desktop,this::ownerAlive));
        reviewServer=resources.own("reviewServer",ShutdownResources.STOP,new ApprovalReviewServer(this,broker,config.directory()));
        broker.detailed(id->{if(uiEnabled&&browserAddress!=null)return new ApprovalBroker.Handoff(browserAddress.resolve("/dba#approval="+id),"");return reviewServer.open(id);});
        approvals.onPending(broker::published);agentRequests.onPending(broker::published);
        profiles.onAuthorizationChange(id->{approvals.reusable.invalidateConnection(id);nativeOperations.invalidate(id);});
        expiryTimer.scheduleWithFixedDelay(()->{try{approvals.tick();agentRequests.tick();nativeOperations.reap();}catch(Exception ignored){}},1,1,java.util.concurrent.TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch(IOException|RuntimeException|Error failure){
            ShutdownResources.failure("DBA startup",failure);resources.close();throw failure;
        }
    }
    private volatile java.net.URI browserAddress;
    public void browserAddress(java.net.URI address){browserAddress=address;broker.browserUri(address);}
    private boolean ownerAlive(String owner){return !closed.get()&&(agents.alive(owner)||(auth!=null&&auth.alive(owner))||(agentRequests!=null&&agentRequests.alive(owner))||(reviewServer!=null&&reviewServer.alive(owner)));}
    private ArrayNode approvalList(){ArrayNode all=Profiles.JSON.createArrayNode();approvals.list().forEach(all::add);agentRequests.list().forEach(all::add);return all;}
    void handleReview(HttpExchange x,BrowserAuth reviewAuth,String scope)throws IOException {handle(x,reviewAuth,scope);}
    /** Supplies the loaded code-graph projects: used by get_workspace_context and to fill in migrated repository paths. */
    public void attachProjectContext(ProjectContextHost host){projects=Objects.requireNonNull(host);try{RepositoryMigration.resolvePaths(repositories,host.projects());}catch(Exception e){System.err.println("code-graph-dba: repository path migration skipped: "+e.getMessage());}}
    public Repositories repositories(){return repositories;}
    Profiles profiles(){return profiles;}
    public static String projectContextId(String root){return Repositories.id(root);}
    public static boolean matches(String path){return path.equals("/dba")||path.startsWith("/dba/")||path.equals("/api/dba")||path.startsWith("/api/dba/");}
    public void handle(HttpExchange x)throws IOException {handle(x,auth,null);}
    private void handle(HttpExchange x,BrowserAuth auth,String scope)throws IOException {
        try{
            if(closed.get()){json(x,503,Map.of("error","DBA runtime is shutting down"));return;}
            if(auth==null){json(x,404,Map.of("error","DBA UI is disabled"));return;}
            BrowserAuth.local(x);
            x.getResponseHeaders().set("Cache-Control","no-store");
            x.getResponseHeaders().set("X-Content-Type-Options","nosniff");
            x.getResponseHeaders().set("Referrer-Policy","no-referrer");
            x.getResponseHeaders().set("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
            String path=x.getRequestURI().getPath(),method=x.getRequestMethod();
            if(method.equals("GET")&&(path.equals("/dba")||path.startsWith("/dba/"))){if(scope!=null&&!ApprovalReviewServer.assetAllowed(path))throw new SecurityException("Asset is outside this approval");asset(x,path);return;}
            if(scope==null&&path.equals("/api/dba/bootstrap")&&method.equals("POST")){
                body(x);var session=auth.bootstrap(x);
                x.getResponseHeaders().add("Set-Cookie","dba_session="+session.id()+"; Path=/api/dba/; HttpOnly; SameSite=Strict; Max-Age=3600");
                json(x,200,settings().put("csrf",session.csrf()).put("expires",session.expires()));return;
            }
            BrowserAuth.Session session=auth.require(x);
            if(scope!=null)ApprovalReviewServer.requireRoute(path,method,scope);
            if(path.equals("/api/dba/approvals/presence")&&method.equals("POST")){json(x,200,broker.poll(session.id(),body(x)));return;}
            if(path.equals("/api/dba/approvals/events")&&method.equals("GET")){
                String query=x.getRequestURI().getRawQuery();String tab=query!=null&&query.startsWith("tabId=")?java.net.URLDecoder.decode(query.substring(6),StandardCharsets.UTF_8):"";
                broker.events(x,session.id(),tab);return;
            }
            if(path.equals("/api/dba/approvals")&&method.equals("GET")){ArrayNode result=Profiles.JSON.createArrayNode();for(JsonNode r:approvalList())if(scope==null||r.path("id").asText().equals(scope)){ObjectNode item=broker.decorate(r);item.put("reviewRevision",ApprovalBroker.revision(r));result.add(item);}json(x,200,result);return;}
            if(path.startsWith("/api/dba/approvals/")){
                String tail=path.substring("/api/dba/approvals/".length());String[] parts=tail.split("/",-1);String id=parts[0];UUID.fromString(id);
                if(parts.length>3)throw new IllegalArgumentException("Unknown approval action");
                String operation=parts.length>=2?String.join("/",java.util.Arrays.copyOfRange(parts,1,parts.length)):"",tab=x.getRequestHeaders().getFirst("X-Dba-Tab"),lease=x.getRequestHeaders().getFirst("X-Dba-Review");
                if(operation.equals("claim")&&method.equals("POST")){body(x);json(x,200,broker.claim(session.id(),tab,id));return;}
                if(operation.equals("renew")&&method.equals("POST")){body(x);json(x,200,broker.renew(session.id(),tab,id,lease));return;}
                if(operation.equals("release")&&method.equals("POST")){body(x);broker.release(session.id(),tab,id,lease);json(x,200,Map.of("released",true));return;}
                broker.requireLease(session.id(),tab,id,lease);
                if(operation.equals("permission-targets")&&method.equals("POST")){json(x,200,permissionTargets(session.id(),id,body(x)));return;}
                if(operation.startsWith("permission-targets/")){
                    String jobId=operation.substring("permission-targets/".length());QueryJobs.Job job=jobs.require(session.id(),jobId);if(!job.permissionReview.equals(id))throw new SecurityException("Target picker job belongs to another review");
                    if(method.equals("GET")){json(x,200,job.json());return;}
                    if(method.equals("DELETE")){jobs.cancel(job);jobs.remove(session.id(),jobId);json(x,200,Map.of("released",true));return;}
                }
                if(operation.equals("mode")&&method.equals("POST")){JsonNode b=body(x);ReadPermissions.fields(b,Set.of("choice","confirmed"));json(x,200,broker.decide(session.id(),tab,id,lease,"mode",true,b));return;}
                if(operation.isEmpty()&&method.equals("POST")){JsonNode b=body(x);String action=b.has("action")?Profiles.text(b,"action",40):b.path("approved").asBoolean()?"approve_once":"reject";json(x,200,broker.decide(session.id(),tab,id,lease,action,b.path("acknowledged").asBoolean(),b));return;}
                throw new IllegalArgumentException("Unsupported approval operation");
            }
            if(path.equals("/api/dba/permissions/targets")&&method.equals("POST")){
                JsonNode input=body(x);json(x,200,permissionTargets(session.id(),"",input));return;
            }
            if(path.startsWith("/api/dba/agents/")&&path.endsWith("/sessions")&&method.equals("GET")){
                String id=path.substring("/api/dba/agents/".length(),path.length()-"/sessions".length());agents.agent(id);json(x,200,sessionsView(id));return;
            }
            if(path.equals("/api/dba/approval-modes/confirmation")&&method.equals("POST")){json(x,200,modeConfirmation(body(x)));return;}
            if(path.matches("/api/dba/agents/[^/]+/sessions/[0-9a-f]{12}/mode")&&method.equals("POST")){
                String[] parts=path.substring("/api/dba/agents/".length()).split("/");agents.agent(parts[0]);json(x,200,setSessionMode(parts[0],parts[2],body(x)));return;
            }
            if(path.startsWith("/api/dba/agents/")&&path.endsWith("/read-sessions")&&method.equals("GET")){
                String id=path.substring("/api/dba/agents/".length(),path.length()-"/read-sessions".length());agents.agent(id);json(x,200,approvals.reusable.sessions.list(id));return;
            }
            if(path.startsWith("/api/dba/agents/")&&path.endsWith("/policies")&&method.equals("POST")){
                String id=path.substring("/api/dba/agents/".length(),path.length()-"/policies".length());JsonNode input=body(x);
                String logical=input.path("lifetime").asText().equals("mcp_session")?approvals.reusable.sessions.resolve(id,input.path("sessionLabel").asText()):null;
                json(x,201,approvals.reads.save(session.id(),approvals.reads.prepare(id,logical,input,null,null),null));return;
            }
            if(path.startsWith("/api/dba/agents/")&&path.contains("/policies/")&&method.equals("PUT")){
                String[] parts=path.substring("/api/dba/agents/".length()).split("/policies/",2);JsonNode input=body(x);
                if(!input.path("revision").isIntegralNumber())throw new IllegalArgumentException("Expected permission revision");
                String logical=input.path("lifetime").asText().equals("mcp_session")?approvals.reusable.sessions.resolve(parts[0],input.path("sessionLabel").asText()):null;long revision=input.path("revision").asLong();
                json(x,200,approvals.reads.save(session.id(),approvals.reads.prepare(parts[0],logical,input,parts[1],revision),revision));return;
            }
            if(path.startsWith("/api/dba/agents/")&&path.endsWith("/permissions")&&method.equals("GET")){String id=path.substring("/api/dba/agents/".length(),path.length()-"/permissions".length());json(x,200,permissions(id));return;}
            if(path.startsWith("/api/dba/agents/")&&path.contains("/policies/")&&Set.of("DELETE","PATCH").contains(method)){String tail=path.substring("/api/dba/agents/".length());String[] parts=tail.split("/policies/",2);if(approvals.reusable.contains(parts[0],parts[1])){Boolean enabled=null;if(method.equals("PATCH")){JsonNode b=body(x);if(b.size()!=1||!b.path("enabled").isBoolean())throw new IllegalArgumentException("Expected enabled boolean only");enabled=b.path("enabled").asBoolean();}approvals.reusable.auditUse(parts[1],parts[0],enabled==null?"human_revoke_permission":enabled?"human_enable_permission":"human_disable_permission");JsonNode updated=approvals.reusable.change(parts[0],parts[1],enabled);approvals.readPermissionsChanged(parts[0]);json(x,200,updated);}else{if(!method.equals("DELETE"))throw new IllegalArgumentException("Legacy permissions support revocation only");json(x,200,agents.removePolicy(parts[0],parts[1]));}return;}

            if(path.equals("/api/dba/drivers/import")&&method.equals("POST")){
                if(!"application/java-archive".equals(x.getRequestHeaders().getFirst("Content-Type")))throw new IllegalArgumentException("JAR content type required; key uploads are not supported");
                Path temp=Files.createTempFile(setup.bundles.root(),".upload-",".part"),destination=null;
                try{
                    try(OutputStream out=Files.newOutputStream(temp)){byte[] buffer=new byte[65536];long total=0;int n;while((n=x.getRequestBody().read(buffer))!=-1){total+=n;if(total>128L<<20)throw new IllegalArgumentException("JAR upload exceeds 128 MiB");out.write(buffer,0,n);}}
                    try(var jar=new java.util.jar.JarFile(temp.toFile())){if(jar.getManifest()==null)throw new IllegalArgumentException("A valid JAR manifest is required");}
                    destination=setup.bundles.root().resolve("manual-"+UUID.randomUUID()+".jar");Files.move(temp,destination,StandardCopyOption.ATOMIC_MOVE);json(x,201,Map.of("path",destination.toString()));
                }finally{Files.deleteIfExists(temp);}return;
            }
            if(path.equals("/api/dba/templates")&&method.equals("GET")){json(x,200,DatabaseCatalog.json());return;}
            if(path.startsWith("/api/dba/setup/")&&method.equals("POST")){json(x,202,setup.operation(session.id(),path.substring("/api/dba/setup/".length()),body(x)));return;}
            if(path.equals("/api/dba/session")&&method.equals("GET")){json(x,200,settings().put("csrf",session.csrf()));return;}
            if(path.equals("/api/dba/logout")&&method.equals("POST")){jobs.cancelOwner(session.id());broker.forgetSession(session.id());auth.logout(session.id());json(x,200,Map.of("ok",true));return;}
            if(path.equals("/api/dba/activity")||path.startsWith("/api/dba/activity/")){handleActivity(x,path,method);return;}
            if(path.equals("/api/dba/skills")){
                SkillSource source=skills;if(source==null){json(x,404,Map.of("error","Agent skill management is not available in this server"));return;}
                // Project scope is addressed by registered repository id only, never by a raw browser-supplied path.
                java.util.function.Function<String,java.nio.file.Path> project=this::skillProject;
                if(method.equals("GET")){json(x,200,source.status(project.apply(query(x).get("repositoryId"))));return;}
                if(method.equals("POST")){JsonNode b=body(x);String action=b.path("action").asText();if(!Set.of("install","uninstall").contains(action))throw new IllegalArgumentException("action must be install or uninstall");
                    json(x,200,source.apply(action,b.path("clients").asText("all"),project.apply(b.path("repositoryId").asText(null)),b.path("force").asBoolean(false)));return;}
                throw new IllegalArgumentException("Unsupported skills method");
            }
            if(path.equals("/api/dba/browse")&&method.equals("GET")){
                DirectoryBrowser browser=directories;if(browser==null){json(x,404,Map.of("error","Folder browsing is not available in this server; type or paste the directory path."));return;}
                String requested=query(x).get("path");
                try{json(x,200,browser.list(requested==null||requested.isBlank()?null:requested));}
                catch(java.io.UncheckedIOException|java.nio.file.InvalidPathException|SecurityException unreadable){throw new IllegalArgumentException("Cannot open "+(requested==null?"the start folder":requested)+": "+unreadable.getMessage());}
                return;
            }
            if(path.equals("/api/dba/repositories")||path.startsWith("/api/dba/repositories/")){handleRepositories(x,path,method);return;}
            if(path.matches("/api/dba/connections/[0-9a-fA-F-]{36}/assignment")&&method.equals("PUT")){JsonNode b=body(x);String id=path.split("/")[4];String repo=b.path("repositoryId").asText("");if(repositories.get(repo).isEmpty())throw new IllegalArgumentException("Choose a registered repository");json(x,200,profiles.assign(id,repo,Profiles.text(b,"environment",16)));return;}
            if(path.equals("/api/dba/settings")){
                if(method.equals("PUT")){JsonNode b=body(x);if(b.has("yolo")||b.has("approvalMode")||b.has("effectiveApprovalBehavior"))throw new IllegalArgumentException("Authorization mode is startup-only");DbaConfig next=new DbaConfig(config.directory(),b.has("memory")?DbaConfig.budget(b.path("memory").asText()):config.memoryBytes(),b.path("concurrency").asInt(config.concurrency()),b.path("uiRows").asInt(config.uiRows()),b.path("agentRows").asInt(config.agentRows()),b.path("timeoutSeconds").asInt(config.timeoutSeconds()),b.path("decisionTimeoutSeconds").asInt(config.decisionTimeoutSeconds()),config.approvalMode(),config.yolo(),config.driverDownloads(),config.explicitFlags());if(b.has("maxSqlBytes")&&(!b.get("maxSqlBytes").isIntegralNumber()))throw new IllegalArgumentException("maxSqlBytes must be a whole number of bytes");if(b.has("maxSqlBytes"))DbaLimits.validateMaxSqlBytes(b.get("maxSqlBytes").asLong());if(b.has("approvalTimeoutSeconds"))ApprovalSettings.validate(b.get("approvalTimeoutSeconds"));if(b.has("mcpSessionIdleTimeoutMinutes"))McpSessionSettings.validate(b.get("mcpSessionIdleTimeoutMinutes"));if(b.has("approvalTimeoutSeconds"))approvalSettings.save(b.get("approvalTimeoutSeconds"));if(b.has("mcpSessionIdleTimeoutMinutes"))mcpSessionSettings.save(b.get("mcpSessionIdleTimeoutMinutes"));jobs.configure(next);config=next;runtimeSettings.save(next,b);}
                else if(!method.equals("GET"))throw new IllegalArgumentException("Unsupported settings method");
                json(x,200,settings());return;
            }
            if(path.equals("/api/dba/settings/driver-downloads")){
                if(method.equals("GET"))json(x,200,setup.bundles.settings.json());
                else if(method.equals("PUT"))json(x,200,setup.bundles.settings.save(body(x)));
                else throw new IllegalArgumentException("Unsupported driver settings method");
                return;
            }
            if(path.equals("/api/dba/agents")){
                if(method.equals("GET"))json(x,200,agents.list());
                else if(method.equals("POST"))json(x,201,agents.create(body(x),profiles));
                else throw new IllegalArgumentException("Unsupported agent method");return;
            }
            if(path.startsWith("/api/dba/agents/")&&method.equals("DELETE")){String id=path.substring("/api/dba/agents/".length());agents.remove(id);jobs.cancelOwner("agent:"+id);json(x,200,Map.of("revoked",true));return;}
            if(path.equals("/api/dba/connections")){
                if(method.equals("GET"))json(x,200,profiles.publicList());
                else if(method.equals("POST"))json(x,201,setup.save(session.id(),null,body(x)));
                else throw new IllegalArgumentException("Unsupported connections method");return;
            }
            if(path.matches("/api/dba/connections/[0-9a-fA-F-]{36}/appearance")&&method.equals("PUT")){String id=path.split("/")[4];json(x,200,profiles.appearance(id,body(x)));return;}
            if(path.matches("/api/dba/connections/[0-9a-fA-F-]{36}")){
                String id=path.substring("/api/dba/connections/".length());
                if(jobs.activeConnection(id)&&!method.equals("GET"))throw new IllegalArgumentException("Connection has active jobs; cancel them before editing/removing");
                if(method.equals("DELETE")){connections.remove(id);agents.removeConnection(id);profiles.remove(id);json(x,200,Map.of("removed",true));}
                else if(method.equals("PUT")){ObjectNode result=setup.save(session.id(),id,body(x));connections.remove(id);json(x,200,result);}
                else if(method.equals("GET"))json(x,200,Profiles.publicProfile(profiles.get(id)));
                else throw new IllegalArgumentException("Unsupported connection method");return;
            }
            if(path.startsWith("/api/dba/jobs/")){
                String id=path.substring("/api/dba/jobs/".length());
                if(id.endsWith("/cancel")&&method.equals("POST")){id=id.substring(0,id.length()-7);jobs.cancel(jobs.require(session.id(),id));json(x,200,Map.of("cancellationRequested",true));}
                else if(method.equals("GET"))json(x,200,jobs.status(session.id(),id));
                else if(method.equals("DELETE")){jobs.remove(session.id(),id);json(x,200,Map.of("released",true));}
                else throw new IllegalArgumentException("Unsupported job method");return;
            }
            json(x,404,Map.of("error","Unknown DBA endpoint"));
        }catch(ReadPermissions.Conflict e){json(x,409,Map.of("error",e.getMessage()));}
        catch(SecurityException e){json(x,403,Map.of("error",e.getMessage()));}
        catch(IllegalArgumentException e){json(x,400,Map.of("error",e.getMessage()==null?"Invalid request":e.getMessage()));}
        catch(Exception e){json(x,500,Map.of("error","DBA operation failed; check local configuration and vault availability"));}
        finally{x.close();}
    }
    private static String optional(JsonNode n,String key){return n.hasNonNull(key)?n.get(key).asText():null;}
    private ObjectNode settings(){ObjectNode n=jobs.telemetry().put("approvalMode",config.approvalMode()).put("approvalsEnabled",approvalsEnabled()).put("uiRows",config.uiRows()).put("agentRows",Math.min(100,config.agentRows())).put("timeoutSeconds",config.timeoutSeconds()).put("decisionTimeoutSeconds",config.decisionTimeoutSeconds()).put("approvalTimeoutSeconds",approvalSettings.timeoutSeconds()).put("approvalSettingsWarning",approvalSettings.warning()).put("mcpSessionIdleTimeoutMinutes",mcpSessionSettings.idleTimeoutMinutes()).put("mcpSessionSettingsWarning",mcpSessionSettings.warning()).put("pools",connections.count()).put("agentToolsEnabled",true).put("maxSqlBytes",DbaLimits.maxSqlBytes()).put("runtimeSettingsWarning",runtimeSettings.warning()).put("fullAccessSessions",approvals.modes.fullAccessSessions());n.set("overriddenByStartupFlags",Profiles.JSON.valueToTree(runtimeSettings.overridden(config)));n.set("nativeClients",nativeOperations.telemetry());return authorization.describe(n).put("reviewAvailable",broker.enabled());}
    public String authenticateAgent(String token){return agents.authenticate(token);}
    /** Only loopback-validated HTTP and local stdio transports may establish this identity. */
    public String trustedLocalAgent(){return agents.trustedLocal();}
    public boolean agentAlive(String id){return id!=null&&agents.alive("agent:"+id);}
    public boolean approvalsEnabled(){return authorization.automatic||broker.enabled();}
    private void requireApprovalAvailable(){if(!authorization.automatic)broker.requireAvailable();}
    private JsonNode permissionTargets(String owner,String review,JsonNode input){
        if(input.path("kind").asText().equals("connections")){
            ReadPermissions.fields(input,Set.of("kind"));ArrayNode items=Profiles.JSON.createArrayNode();for(JsonNode p:profiles.list())if(ReadQueries.VENDORS.contains(p.path("templateId").asText()))items.addObject().put("id",p.path("id").asText()).put("name",p.path("name").asText()).put("vendor",p.path("templateId").asText());
            return Profiles.JSON.createObjectNode().set("items",items);
        }
        String id=Profiles.text(input,"connectionId",36);if(!ReadQueries.VENDORS.contains(profiles.get(id).path("templateId").asText()))throw new IllegalArgumentException("Unsupported SELECT permission connection");
        ObjectNode result=jobs.permissionTargets(owner,id,input);QueryJobs.Job targetJob=jobs.require(owner,result.path("id").asText());targetJob.permissionReview=review;targetJob.permissionDiscovery=true;return result;
    }
    /** Remembered rules (the Permissions page's source), for tests in this package. */
    ReusableApprovals reusableApprovals(){return approvals.reusable;}
    /** Each live MCP session of an agent: label, client, start, expiry and its session approval modes (no session ids). */
    private ArrayNode sessionsView(String principal){
        ArrayNode out=approvals.reusable.sessions.list(principal);
        for(JsonNode row:out){String id=approvals.reusable.sessions.resolve(principal,row.path("label").asText());((ObjectNode)row).set("modes",approvals.modes.sessionGrants(principal,id));}
        return out;
    }
    /** /dba "Change mode" for a session: Default removes the session's modes; Assisted/Full set one at a chosen level. */
    private JsonNode setSessionMode(String principal,String label,JsonNode input){
        ReadPermissions.fields(input,Set.of("mode","level","connectionId","database","schema","lifetime","confirmed"));
        String session=approvals.reusable.sessions.resolve(principal,label),mode=Profiles.text(input,"mode",16);
        if(mode.equals(ApprovalModes.DEFAULT)){
            if(input.has("connectionId")){ObjectNode target=Profiles.JSON.createObjectNode().put("connectionId",Profiles.text(input,"connectionId",36));profiles.get(target.path("connectionId").asText());
                for(String key:List.of("database","schema"))if(!input.path(key).asText("").isBlank())target.put(key,Profiles.text(input,key,128));approvals.modes.set(principal,session,mode,"","",target,"",false);}
            else approvals.modes.clearSession(principal,session);
        }else{
            String level=Profiles.text(input,"level",16);ObjectNode target=Profiles.JSON.createObjectNode();String name="";
            if(!level.equals(ApprovalModes.SESSION)){String connection=Profiles.text(input,"connectionId",36);ObjectNode p=profiles.get(connection);name=p.path("name").asText();target.put("connectionId",connection);
                if(!level.equals(ApprovalModes.CONNECTION))target.put("database",Profiles.text(input,"database",128));if(level.equals(ApprovalModes.SCHEMA))target.put("schema",Profiles.text(input,"schema",128));}
            approvals.modes.set(principal,session,mode,level,input.path("lifetime").asText(ApprovalModes.SESSION_ONLY),target,name,input.path("confirmed").asBoolean(false));
        }
        approvals.reusable.auditUse("approval_mode:"+label,principal,"human_set_approval_mode_"+mode);
        approvals.applyModes();agentRequests.applyModes();
        ObjectNode out=Profiles.JSON.createObjectNode();out.set("sessions",sessionsView(principal));return out;
    }
    /** The server-built confirmation text for a /dba mode change, so the page never words a PROD warning itself. */
    private ObjectNode modeConfirmation(JsonNode input){
        String mode=input.path("mode").asText(),level=input.path("level").asText();ObjectNode target=Profiles.JSON.createObjectNode();String name="";
        if(input.has("connectionId")){ObjectNode p=profiles.get(Profiles.text(input,"connectionId",36));name=p.path("name").asText();target.put("connectionId",p.path("id").asText());for(String key:List.of("database","schema"))if(!input.path(key).asText("").isBlank())target.put(key,input.path(key).asText());}
        return Profiles.JSON.createObjectNode().put("confirm",approvals.modes.confirmation(mode,level,target,name));
    }
    private ObjectNode permissions(String principal){ObjectNode out=agents.permissions(principal);out.set("reusablePolicies",approvals.reusable.list(principal));return authorization.describe(out);}
    /** Read by HTTP transports for new sessions and activity renewals; in-flight leases stay protected. */
    public long mcpSessionIdleTimeoutMillis(){return mcpSessionSettings.idleTimeoutMillis();}
    /** Only trusted transports register the logical SDK session, never tool arguments. */
    public void registerMcpSession(String id,String principal,long expires){if(!agentAlive(principal))throw new SecurityException("Agent revoked");approvals.reusable.sessions.register(id,principal,expires);}
    /** Records the MCP client's self-reported name and version for the /dba Sessions panel (display only). */
    public void describeMcpSession(String id,String client,String version){if(id!=null)approvals.reusable.sessions.describe(id,client,version);}
    public void endMcpSession(String id){approvals.sessionEnded(id);agentRequests.sessionEnded(id);}
    /** The agent tool surface: blocking request/response calls, no job ids, polling or release. */
    public static final List<String> AGENT_TOOLS=List.of("dba_list_connections","dba_execute","dba_describe","dba_explain","dba_native_command","dba_test_connection");
    private volatile AgentCalls agentCalls;
    /** Concurrent blocking agent calls; further calls queue here instead of failing on full job slots. */
    private final java.util.concurrent.Semaphore agentSlots=new java.util.concurrent.Semaphore(16,true);
    private AgentCalls calls(){AgentCalls c=agentCalls;if(c==null)agentCalls=c=new AgentCalls(profiles,repositories,jobs);return c;}
    /**
     * Runs one blocking agent tool. {@code progress} receives keep-alive messages while waiting for an approval or the
     * database; {@code path} is the client's working directory/root when known (used only to pick a repository).
     */
    public JsonNode agentBlockingCall(String principal,String mcpSession,String operation,JsonNode args,java.util.function.BiConsumer<String,Long> progress){
        if(closed.get())throw new IllegalStateException("DBA runtime is shutting down");
        if(!agentAlive(principal))throw new SecurityException("Agent revoked");
        if(args==null||!args.isObject())throw new IllegalArgumentException("Bounded JSON object required");
        if(args.toString().length()>DbaLimits.maxSqlBytes()+65_536)throw new IllegalArgumentException("Request is too large; the SQL limit is "+DbaLimits.maxSqlBytes()+" bytes (DBA → Settings → Limits → Max SQL size)");
        authorization.requireSession(principal,mcpSession);
        if(mcpSession!=null&&!approvals.reusable.sessions.alive(mcpSession,principal))throw new SecurityException("MCP session expired");
        AgentCalls.Progress report=progress==null?AgentCalls.Progress.NONE:progress::accept;
        java.util.function.BooleanSupplier alive=()->!closed.get()&&agentAlive(principal)&&(mcpSession==null||approvals.reusable.sessions.alive(mcpSession,principal));
        String owner="agent:"+principal;AgentCalls c=calls();long started=c.now();
        if(operation.equals("dba_list_connections")){
            Optional<ObjectNode> only=Optional.empty();String repo=args.path("repository").asText("");
            if(!repo.isBlank())only=Optional.of(repositories.find(repo).orElseThrow(()->new IllegalArgumentException("Unknown repository '"+repo+"'")));
            else if(!args.path("path").asText("").isBlank())only=repositories.containing(args.path("path").asText());
            List<ObjectNode> visible=new ArrayList<>();
            for(JsonNode p:profiles.list())try{if(!authorization.automatic&&!agents.isTrustedLocal(principal))agents.requireName(principal,p.path("id").asText(),p.path("name").asText());visible.add((ObjectNode)p);}catch(SecurityException hidden){}
            ObjectNode out=AgentConnectionView.list(repositories,visible,only,args.path("environment").asText(""));
            if(only.isPresent())out.put("matchedRepository",only.get().path("name").asText());
            out.put("usage","Pass a connection name (and repository when names repeat across repositories) to dba_execute, dba_describe, dba_explain or dba_test_connection. "
                +"Connections are not read-only to you: any SQL may be submitted. Statements the user has not already allowed open an approval prompt and the call waits for the decision. "
                +"Never assume you lack write access; submit and let the user decide.");
            return out;
        }
        AgentCalls.Target target=c.resolve(args);
        boolean admitted=false;
        try{
            while(!(admitted=agentSlots.tryAcquire(2,java.util.concurrent.TimeUnit.SECONDS))){if(!alive.getAsBoolean())throw new SecurityException("MCP session ended while queued");report.report("Queued behind other database calls",c.now()-started);}
            return blockingOperation(principal,mcpSession,operation,args,report,alive,owner,c,started,target);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Interrupted while queued");}
        finally{if(admitted)agentSlots.release();}
    }
    private JsonNode blockingOperation(String principal,String mcpSession,String operation,JsonNode args,AgentCalls.Progress report,java.util.function.BooleanSupplier alive,String owner,AgentCalls c,long started,AgentCalls.Target target){
        String id=target.id();
        if(!authorization.automatic&&!agents.isTrustedLocal(principal))agents.requireName(principal,id,target.name());
        boolean nativeTarget=DatabaseTransport.of(target.profile())!=DatabaseTransport.JDBC;
        switch(operation){
            case "dba_test_connection"->{
                if(nativeTarget){requireApprovalAvailable();JsonNode request=c.admitted(()->broker.decorate(agentRequests.request(principal,mcpSession,"connection_test",Profiles.JSON.createObjectNode().put("requestId",UUID.randomUUID().toString()).put("purpose","Agent connection test").put("connectionId",id).put("connectionName",target.name()))));
                    String requestId=request.path("approvalId").asText();JsonNode done=c.await(()->agentRequests.get(principal,requestId),()->agentRequests.cancel(principal,requestId),alive,report);c.release(owner,done.path("jobId").asText(""));return AgentCalls.response(target,done,c.now()-started);}
                JsonNode job=c.admitted(()->jobs.testTarget(owner,id,optional(args,"database"),defaultSchema(args,target)));
                return testResponse(target,c.awaitJob(owner,job.path("id").asText(),alive,report),c.now()-started);
            }
            case "dba_describe"->{
                if(nativeTarget)throw new IllegalArgumentException("dba_describe supports SQL connections; use dba_native_command for MongoDB/Redis");
                JsonNode job=c.admitted(()->jobs.describe(owner,id,optional(args,"database"),optional(args,"schema"),optional(args,"object")));
                JsonNode done=c.awaitJob(owner,job.path("id").asText(),alive,report);
                return AgentCalls.response(target,Profiles.JSON.createObjectNode().put("state",done.path("state").asText()).put("authorizationReason","Metadata (no row data)").set("job",done),c.now()-started);
            }
            case "dba_native_command"->{
                if(!nativeTarget)throw new IllegalArgumentException("dba_native_command is for MongoDB/Redis connections; use dba_execute for SQL");
                if(!args.has("command"))throw new IllegalArgumentException("command is required");
                requireApprovalAvailable();
                ObjectNode input=Profiles.JSON.createObjectNode().put("requestId",UUID.randomUUID().toString()).put("purpose",args.path("purpose").asText("Agent native command")).put("connectionId",id).put("connectionName",target.name());
                input.set("command",args.path("command"));for(String key:List.of("database","collection"))if(args.hasNonNull(key))input.set(key,args.path(key));
                JsonNode request=c.admitted(()->broker.decorate(agentRequests.request(principal,mcpSession,"native_command",input)));
                String requestId=request.path("approvalId").asText();
                JsonNode done=c.await(()->agentRequests.get(principal,requestId),()->agentRequests.cancel(principal,requestId),alive,report);
                c.release(owner,done.path("jobId").asText(""));
                return AgentCalls.response(target,done,c.now()-started);
            }
            case "dba_execute","dba_explain"->{
                if(nativeTarget)throw new IllegalArgumentException("This is a "+AgentConnectionView.engine(target.profile())+" connection; use dba_native_command");
                String sql=DbaLimits.sql(args,"sql");boolean read=true;try{SqlReadGuard.validate(sql);}catch(IllegalArgumentException notRead){read=false;}
                if(operation.equals("dba_explain")&&!read)throw new IllegalArgumentException("dba_explain accepts a single SELECT statement");
                if(!read&&target.profile().path("readOnly").asBoolean(false)){
                    ObjectNode out=Profiles.JSON.createObjectNode().put("status","error");out.set("connection",target.view());
                    out.putObject("error").put("code","writes_blocked").put("message","The user has blocked writes on this connection (Block all writes in /dba). Ask the user to allow writes or run it themselves.");
                    return out;
                }
                ObjectNode input=Profiles.JSON.createObjectNode().put("requestId",UUID.randomUUID().toString()).put("purpose",args.path("purpose").asText("").isBlank()?"Agent "+(operation.equals("dba_explain")?"explain plan":"SQL"):Profiles.text(args,"purpose",2000))
                    .put("connectionId",id).put("connectionName",target.name()).put("sql",sql);
                if(target.repository()!=null)input.put("repositoryName",target.repository().path("name").asText(""));
                input.set("parameters",args.has("parameters")?args.path("parameters"):Profiles.JSON.createArrayNode());
                String database=optional(args,"database"),schema=defaultSchema(args,target);
                if(database==null&&optional(args,"schema")==null)input.put("targetDefaults",true);
                if(database==null||schema==null){String[] current=currentTarget(id,target);if(database==null)database=current[0];if(schema==null)schema=current[1];}
                if(database!=null)input.put("database",database);if(schema!=null)input.put("schema",schema);
                if(operation.equals("dba_execute")&&args.has("autoCommit"))input.put("autoCommit",args.path("autoCommit").asBoolean(false));
                requireApprovalAvailable();
                JsonNode request=c.admitted(()->broker.decorate(operation.equals("dba_explain")?approvals.planTool(principal,mcpSession,input,false,approvalsEnabled()):approvals.request(principal,mcpSession,input)));
                String requestId=request.path("approvalId").asText();
                if(!request.path("state").asText().equals("awaiting_approval"))report.report("Allowed by "+request.path("authorizationReason").asText("rule"),0);
                else report.report("Waiting for the user's decision in the approval prompt",0);
                JsonNode done=c.await(()->approvals.get(principal,requestId),()->approvals.cancel(principal,requestId),alive,report);
                c.release(owner,done.path("jobId").asText(""));
                String review=done.path("job").path("error").asText("");
                if(operation.equals("dba_execute")&&done.path("state").asText().equals("failed")&&review.startsWith(QueryJobs.REVIEW_PREFIX)){
                    // Allowed as a read, but the engine can't run it read-only (an H2 view): the user decides instead.
                    input.put("requestId",UUID.randomUUID().toString());
                    JsonNode again=c.admitted(()->broker.decorate(approvals.requestReview(principal,mcpSession,input,review.substring(QueryJobs.REVIEW_PREFIX.length()))));
                    String againId=again.path("approvalId").asText();report.report("Waiting for the user's decision in the approval prompt",0);
                    done=c.await(()->approvals.get(principal,againId),()->approvals.cancel(principal,againId),alive,report);
                    c.release(owner,done.path("jobId").asText(""));
                }
                ObjectNode out=AgentCalls.response(target,done,c.now()-started);
                return out;
            }
            default->throw new IllegalArgumentException("Unknown DBA tool: "+operation);
        }
    }
    /** Project scope for skill installs: a registered repository's own directory, or null for user scope. */
    java.nio.file.Path skillProject(String id){
        if(id==null||id.isBlank())return null;
        JsonNode repository=repositories.get(id).orElseThrow(()->new IllegalArgumentException("Unknown repository"));
        String directory=repository.path("path").asText("");
        if(directory.isBlank())throw new IllegalArgumentException("Repository "+repository.path("name").asText("")+" has no directory yet; set its path in Repositories before installing the skill there");
        return java.nio.file.Path.of(directory);
    }
    private final Map<String,String[]> currentTargets=new java.util.concurrent.ConcurrentHashMap<>();
    /** The connection's own catalog and schema, so agents need not name them. Cached per saved profile version. */
    private String[] currentTarget(String id,AgentCalls.Target target){
        String key=id+"#"+target.profile().toString().hashCode();
        String[] cached=currentTargets.get(key);if(cached!=null)return cached;
        String catalog=null,schema=null;
        try(java.sql.Connection c=connections.open(id)){
            try{catalog=c.getCatalog();}catch(java.sql.SQLException|AbstractMethodError ignored){}
            try{schema=c.getSchema();}catch(java.sql.SQLException|AbstractMethodError ignored){}
        }catch(java.sql.SQLException e){return new String[2];}
        String[] found={defaultCatalog(target.profile().path("templateId").asText(""),catalog,schema),schema};currentTargets.keySet().removeIf(k->k.startsWith(id+"#"));currentTargets.put(key,found);return found;
    }
    /**
     * The database to report when the agent named none. Only MySQL/MariaDB (databaseTerm=SCHEMA) name the database
     * as the schema; elsewhere, for example Oracle, a missing catalog means "connection default", never the schema.
     */
    static String defaultCatalog(String templateId,String catalog,String schema){
        if((catalog==null||catalog.isBlank())&&Set.of("mysql","mariadb").contains(templateId))catalog=schema;
        return catalog==null||catalog.isBlank()?null:catalog;
    }
    private static String defaultSchema(JsonNode args,AgentCalls.Target target){String schema=optional(args,"schema");if(schema==null){String saved=target.profile().path("defaultSchema").asText("");return saved.isBlank()?null:saved;}return schema;}
    private static ObjectNode testResponse(AgentCalls.Target target,JsonNode job,long elapsed){
        ObjectNode out=AgentCalls.response(target,Profiles.JSON.createObjectNode().put("state",job.path("state").asText()).put("authorizationReason","Connection test").set("job",job),elapsed);
        out.remove("approval");return out;
    }
    /** get_workspace_context: loaded code-graph projects plus the connections agents may use. Never connects to a database. */
    public JsonNode agentToolCall(String principal,String mcpSession,String operation,JsonNode args){
        if(closed.get())throw new IllegalStateException("DBA runtime is shutting down");
        if(!agentAlive(principal))throw new SecurityException("Agent revoked");
        if(args==null||!args.isObject()||args.toString().length()>65_536)throw new IllegalArgumentException("Bounded JSON object required");
        authorization.requireSession(principal,mcpSession);
        if(mcpSession!=null&&!approvals.reusable.sessions.alive(mcpSession,principal))throw new SecurityException("MCP session expired");
        if(!operation.equals("get_workspace_context"))throw new IllegalArgumentException("Unknown DBA tool: "+operation);
        authorization.audit(principal,mcpSession,operation,args);
        JsonNode listing=agentBlockingCall(principal,mcpSession,"dba_list_connections",Profiles.JSON.createObjectNode(),null);
        return workspaceDiscovery.page(principal,args,projects.projects(),listing);
    }
    private static JsonNode body(HttpExchange x)throws IOException {return body(x,131_072);}
    private static JsonNode body(HttpExchange x,int maximum)throws IOException {
        String type=x.getRequestHeaders().getFirst("Content-Type");if(type==null||!type.toLowerCase(Locale.ROOT).startsWith("application/json"))throw new IllegalArgumentException("JSON content type required");
        byte[] bytes=x.getRequestBody().readNBytes(maximum+1);if(bytes.length>maximum)throw new IllegalArgumentException("Request exceeds allowed size");
        try{JsonNode n=Profiles.JSON.readTree(bytes);if(n==null||!n.isObject())throw new IllegalArgumentException("JSON object required");return n;}
        catch(com.fasterxml.jackson.core.JacksonException e){throw new IllegalArgumentException("Invalid JSON");}
        finally{Arrays.fill(bytes,(byte)0);}
    }
    static void asset(HttpExchange x,String path)throws IOException {
        // Only the simplified /dba page, its shared modules and the approval-review page are served.
        String file=switch(path){case "/dba","/dba/"->"index.html";case "/dba/review"->"approval-review.html";case "/dba/app.js"->"app.js";case "/dba/approval-client.js"->"approval-client.js";case "/dba/approval-review.js"->"approval-review.js";case "/dba/approval-ui.js"->"approval-ui.js";case "/dba/connection-editor.js"->"connection-editor.js";case "/dba/driver-download-settings.js"->"driver-download-settings.js";case "/dba/native-connection-editor.js"->"native-connection-editor.js";case "/dba/read-permissions.js"->"read-permissions.js";case "/dba/tree-icons.js"->"tree-icons.js";case "/dba/style.css"->"style.css";case "/dba/simple.css"->"simple.css";case "/dba/workspace-theme.css"->"workspace-theme.css";case "/dba/database.svg"->"database.svg";default->null;};
        if(file==null){json(x,404,Map.of("error","Asset not found"));return;}
        try(InputStream in=DbaRuntime.class.getResourceAsStream("/codegraph/dba/"+file)){
            if(in==null){json(x,404,Map.of("error","Asset not found"));return;}
            x.getResponseHeaders().set("Content-Type",file.endsWith("js")?"application/javascript; charset=utf-8":file.endsWith("css")?"text/css; charset=utf-8":file.endsWith("svg")?"image/svg+xml":"text/html; charset=utf-8");
            byte[] bytes=in.readAllBytes();x.sendResponseHeaders(200,bytes.length);x.getResponseBody().write(bytes);
        }
    }
    private static void json(HttpExchange x,int status,Object data)throws IOException{byte[] bytes=Profiles.JSON.writeValueAsBytes(data);x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");x.sendResponseHeaders(status,bytes.length);x.getResponseBody().write(bytes);}
    private static void jsonBytes(HttpExchange x,int status,byte[] bytes)throws IOException{try{x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");x.sendResponseHeaders(status,bytes.length);x.getResponseBody().write(bytes);}finally{Arrays.fill(bytes,(byte)0);}}
    private void handleRepositories(HttpExchange x,String path,String method)throws IOException{
        String rest=path.substring("/api/dba/repositories".length());
        if(rest.isEmpty()&&method.equals("GET")){json(x,200,repositoryView());return;}
        if(rest.isEmpty()&&method.equals("POST")){json(x,200,repositories.add(body(x)));return;}
        if(rest.matches("/[0-9a-fA-F-]{36}")){
            String id=rest.substring(1);
            if(method.equals("PUT")){json(x,200,repositories.update(id,body(x)));return;}
            if(method.equals("DELETE")){for(JsonNode p:profiles.list())if(p.path("repositoryId").asText().equals(id))throw new IllegalArgumentException("Move or delete this repository's connections first");repositories.remove(id);json(x,200,repositoryView());return;}
        }
        throw new IllegalArgumentException("Unsupported repository request");
    }
    /** Repositories with their connections (public profile view: never credentials). */
    ObjectNode repositoryView(){
        ObjectNode out=Profiles.JSON.createObjectNode();ArrayNode repos=out.putArray("repositories");Map<String,ArrayNode> byRepo=new LinkedHashMap<>();
        for(JsonNode r:repositories.list()){ObjectNode copy=(ObjectNode)r.deepCopy();copy.put("exists",!r.path("path").asText("").isBlank()&&java.nio.file.Files.isDirectory(java.nio.file.Path.of(r.path("path").asText())));byRepo.put(r.path("id").asText(),copy.putArray("connections"));repos.add(copy);}
        ArrayNode unassigned=out.putArray("unassigned");
        for(JsonNode p:profiles.publicList()){ArrayNode target=byRepo.get(p.path("repositoryId").asText(""));if(target==null||p.path("environment").asText("").isBlank())unassigned.add(p);if(target!=null)target.add(p);}
        out.put("warning",repositories.warning());out.putArray("environments").addAll(ConnectionDraft.ENVIRONMENTS.stream().map(e->(JsonNode)Profiles.JSON.getNodeFactory().textNode(e)).toList());
        return out;
    }
    private void handleActivity(HttpExchange x,String path,String method)throws IOException{
        ActivityLogSource log=activityLog;
        if(log==null){json(x,503,Map.of("error","The MCP activity log is not available in this server process"));return;}
        try{
            String rest=path.substring("/api/dba/activity".length());
            if(rest.isEmpty()&&method.equals("GET")){json(x,200,log.list(query(x)));return;}
            if(rest.isEmpty()&&method.equals("DELETE")){log.clear();json(x,200,log.stats());return;}
            if(rest.equals("/failures")&&method.equals("GET")){json(x,200,log.failures(query(x)));return;}
            if(rest.equals("/repositories")&&method.equals("GET")){json(x,200,log.repositories());return;}
            if(rest.equals("/stats")&&method.equals("GET")){json(x,200,log.stats());return;}
            if(rest.equals("/settings")){if(method.equals("GET"))json(x,200,log.settings());else if(method.equals("PUT"))json(x,200,log.saveSettings(body(x)));else throw new IllegalArgumentException("Unsupported activity settings method");return;}
            if(rest.matches("/(calls|failures)/[0-9]{1,18}")&&method.equals("GET")){String[] parts=rest.split("/");JsonNode row=log.get(parts[1],Long.parseLong(parts[2]));if(row==null||row.isNull())json(x,404,Map.of("error","Not found"));else json(x,200,row);return;}
            throw new IllegalArgumentException("Unsupported activity request");
        }catch(IllegalArgumentException|IOException e){throw e;}
        catch(Exception e){throw new IOException("Activity log query failed: "+e.getMessage(),e);}
    }
    private static Map<String,String> query(HttpExchange x){
        Map<String,String> result=new HashMap<>();String raw=x.getRequestURI().getRawQuery();if(raw==null)return result;if(raw.length()>512)throw new IllegalArgumentException("Query too long");
        for(String item:raw.split("&")){String[] parts=item.split("=",2);if(parts.length==2)result.put(java.net.URLDecoder.decode(parts[0],StandardCharsets.UTF_8),java.net.URLDecoder.decode(parts[1],StandardCharsets.UTF_8));}return result;
    }
    @Override public void close(){
        if(!closed.compareAndSet(false,true))return;
        resources.close();
        if(Thread.currentThread()!=shutdownHook)try{Runtime.getRuntime().removeShutdownHook(shutdownHook);}catch(IllegalStateException ignored){}
    }
}
