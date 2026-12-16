package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Transport-independent review and execution service; never creates permissions. */
final class NativeOperations implements AutoCloseable {
    private final Profiles profiles;
    private final NativeConnections connections;
    private final QueryJobs jobs;
    private final NativeMongoStreams streams=new NativeMongoStreams();
    private record Resolved(ObjectNode profile,NativeTarget target){}

    NativeOperations(Profiles profiles,QueryJobs jobs) { this.profiles=profiles;this.jobs=jobs;connections=new NativeConnections(profiles); }

    private Resolved resolve(JsonNode input){
        ObjectNode effective=input.deepCopy();
        ObjectNode profile=profiles.get(NativeTarget.text(effective,"connectionId",36));
        if(input.has("expectedTargetRevision")&&!Hashes.revision(profile).equals(NativeTarget.text(input,"expectedTargetRevision",128)))
            throw new IllegalArgumentException("Native connection changed since loading the value; reopen and reconcile before saving");
        return new Resolved(profile,NativeTarget.resolve(profile,effective));
    }
    private static ObjectNode scope(Resolved resolved){return resolved.target.json();}

    ObjectNode prepare(JsonNode input) {
        Resolved resolved=resolve(input);ObjectNode profile=resolved.profile;NativeTarget target=resolved.target;
        JsonNode command=input.path("command");
        NativeCommand.Classification classification=NativeCommand.classify(target,command);
        boolean mutation=classification.effect()!=NativeCommand.Effect.READ;
        if(mutation){
            if(profile.path("readOnly").asBoolean(false))throw new IllegalArgumentException("Writes are blocked by the user's setting for this connection (Block all writes)");
            NativeMutations.validate(target,command);
        }else if(!classification.reusableRead())throw new IllegalArgumentException("No verified native read adapter");
        NativeConnections.validateSupported(profile);
        ObjectNode review=Profiles.JSON.createObjectNode().put("connectionId",target.connectionId())
                .put("connectionName",target.connectionName()).put("database",target.database())
                .put("targetRevision",Hashes.revision(profile)).put("mutation",mutation)
                .put("destructive",classification.effect()==NativeCommand.Effect.DESTRUCTIVE)
                .put("eligiblePersistentRead",false).put("scopeNotice","Exact native target; no implicit browser selection or database fallback")
                .put("transactionNotice",mutation?"Native operations are not an atomic script. Successful writes may remain after errors or cancellation; reconcile uncertain outcomes before any retry. Values may be replaced or removed.":"Bounded live read, not a snapshot. Cancellation is best-effort; retained results are capped.");
        review.set("target",scope(resolved));review.set("classification",classification.json());
        review.set("after",Profiles.JSON.createObjectNode().set("nativeCommand",command.deepCopy()));
        review.put("commandHash",Hashes.hash(command.toString()));
        if(classification.category().equals("redis.transaction"))review.put("transactionNotice",classification.reason());
        if(classification.category().equals("redis.pipeline"))review.put("transactionNotice",NativeRedisPipelines.NOTICE);
        if(classification.category().startsWith("redis.value."))review.put("transactionNotice",NativeRedisValues.NOTICE);
        if(classification.category().equals("mongo.transaction"))review.put("transactionNotice",classification.reason());
        if(classification.category().equals("mongo.watch"))review.put("transactionNotice",NativeMongoStreams.NOTICE);
        if(classification.category().startsWith("redis.stream.")){review.put("transactionNotice",classification.reason());review.set("streamScope",NativeRedisStreams.scope(command));}
        if(target.transport()==DatabaseTransport.MONGODB&&command.has("renameCollection"))MongoCollectionRename.describe(review,command);
        if(target.transport()==DatabaseTransport.MONGODB&&MongoCollectionSettings.handles(command))MongoCollectionSettings.describe(review,target,command);
        return review;
    }

    void validate(JsonNode review,JsonNode input) {
        Resolved resolved=resolve(input);ObjectNode profile=resolved.profile;
        if(!Hashes.revision(profile).equals(review.path("targetRevision").asText()))throw new IllegalArgumentException("Native connection changed after review; prepare a new request");
        if(!scope(resolved).equals(review.path("target"))||!Hashes.hash(input.path("command").toString()).equals(review.path("commandHash").asText()))throw new IllegalArgumentException("Native target or command changed after review");
        NativeCommand.classify(resolved.target,input.path("command"));
    }

    ObjectNode submit(String owner,JsonNode review,JsonNode input,Runnable authorityCheck) {
        ObjectNode snapshot=input.deepCopy(),reviewed=review.deepCopy();
        return jobs.local(owner,review.path("connectionId").asText(),job->execute(job,reviewed,snapshot,authorityCheck),snapshot::removeAll);
    }

    JsonNode execute(QueryJobs.Job job,JsonNode review,JsonNode input,Runnable authorityCheck)throws Exception {
        authorityCheck.run();validate(review,input);
        if(job.cancelled)throw new CancellationException();
        NativeTarget target=resolve(input).target;
        try(var lease=connections.acquire(target.connectionId())) {
            authorityCheck.run();validate(review,input);
            if(!lease.revision.equals(review.path("targetRevision").asText()))throw new IllegalArgumentException("Native client revision changed; review again");
            job.progress="Executing bounded native read";
            if(target.transport()==DatabaseTransport.REDIS&&input.path("command").has("pipeline")){
                job.progress=review.path("mutation").asBoolean()?"Executing reviewed Redis pipeline":"Executing bounded Redis read pipeline";
                return NativeRedisPipelines.execute(lease,target,input.path("command"),job,()->{authorityCheck.run();validate(review,input);});
            }
            if(target.transport()==DatabaseTransport.REDIS&&NativeRedisStreams.handles(input.path("command")))return NativeRedisStreams.execute(lease,target,input.path("command"),job,()->{authorityCheck.run();validate(review,input);});
            if(target.transport()==DatabaseTransport.REDIS&&NativeRedisValues.handles(input.path("command")))return NativeRedisValues.execute(lease,target,input.path("command"),job,()->{authorityCheck.run();validate(review,input);});
            if(review.path("classification").path("category").asText().equals("mongo.watch"))return streams.execute(lease,target,input.path("command"),job,review,()->{authorityCheck.run();validate(review,input);});
            if(review.path("mutation").asBoolean()){
                job.progress="Executing reviewed native mutation";
                return NativeMutations.execute(lease,target,input.path("command"),job,()->{authorityCheck.run();validate(review,input);});
            }
            return NativeReadExecutor.execute(lease,target,input.path("command"),
                    new NativeReadExecutor.Limits(job.rowLimit,job.byteLimit,job.remainingSeconds()),()->job.cancelled);
        }
    }

    void remove(String id) { connections.remove(id); }
    void invalidate(String id){connections.invalidate(id);}
    synchronized void reap() {connections.reap(); }
    synchronized ObjectNode telemetry() { return connections.telemetry().put("activeChangeStreamCursors",streams.activeCursors()).put("retainedChangeSubscriptions",0); }
    public synchronized void close() {streams.close();connections.close(); }
}
