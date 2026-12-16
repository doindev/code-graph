package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** One bounded, escaped presentation shared by desktop and browser notifications. */
final class ApprovalPresentation {
    private ApprovalPresentation(){}
    static ObjectNode safe(JsonNode source){
        ObjectNode out=Profiles.JSON.createObjectNode();
        for(String key:List.of("id","type","agentId","agentName","identityNotice","operation","permissionScope","approvalChoices","selectPermission","purpose","detail","project","projectId","environment","role","connectionName","database","schema","before","after","target","sql","parameters","classification","mutation","destructive","eligiblePersistentRead","scopeNotice","transactionNotice","expiresAt","requiresDriverInstall","statementCoverage","repositoryName","currentMode","modeChoices","allowChoices","safety","reviewReason"))
            if(source.has(key))out.set(key,source.path(key).deepCopy());
        scrub(out);return out;
    }
    private static void scrub(JsonNode node){
        if(node instanceof ObjectNode o){List<String> keys=new ArrayList<>();o.fieldNames().forEachRemaining(keys::add);
            for(String key:keys){String lower=key.toLowerCase(Locale.ROOT);
                if(lower.matches(".*(password|passphrase|secret|credentialref|vault|private.?key|token).*")&&!lower.equals("hascredential"))o.remove(key);
                else scrub(o.path(key));
            }
        }else if(node instanceof ArrayNode a)a.forEach(ApprovalPresentation::scrub);
    }
    static String escape(String s){return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");}
    /** Explain the actual offered choices, including transport/session restrictions after SQL classification. */
    static String reusableUnavailable(JsonNode request){
        if(request.path("selectPermission").path("eligible").asBoolean())return "";
        var reasons=new LinkedHashSet<String>();boolean hasReusable=false,anyEnabled=false;
        for(JsonNode choice:request.path("approvalChoices")){
            if(choice.path("action").asText().equals("approve_once"))continue;
            hasReusable=true;
            if(choice.path("enabled").asBoolean()){anyEnabled=true;continue;}
            String reason=choice.path("reason").asText();if(!reason.isBlank())reasons.add(reason);
        }
        if(!hasReusable||anyEnabled&&reasons.isEmpty())return "";
        String why=reasons.isEmpty()?"This request does not qualify for reusable approval.":String.join("; ",reasons);
        return anyEnabled?"Similar-statement rules are unavailable. "+why:"Only Allow once is available. "+why;
    }
    /** Everything needed to decide, in decision order, so the desktop prompt never requires a browser. */
    static String html(JsonNode source){
        JsonNode r=safe(source);StringBuilder s=new StringBuilder("<html><body style='font-family: sans-serif; color:#e8edf5; background-color:#202735; margin:14px'>");
        String env=r.path("environment").asText("").toUpperCase(Locale.ROOT);
        if(!env.isBlank()){
            String style=env.equals("PROD")?"color:#ffffff;background-color:#b83232":env.equals("STAGE")?"color:#1b1b1b;background-color:#e0b050":"color:#e8edf5;background-color:#2f4a66";
            s.append("<table width='100%' cellpadding='8' style='").append(style).append("'><tr><td style='font-size:16pt'><b>").append(escape(env)).append("</b>");
            String target=String.join(" · ",java.util.stream.Stream.of(r.path("connectionName").asText(""),r.path("repositoryName").asText("")).filter(v->!v.isBlank()).toList());
            if(!target.isBlank())s.append(" &nbsp; ").append(escape(target));
            s.append("</td></tr></table>");
        }
        field(s,"Agent",r.path("agentName").asText(r.path("agentId").asText()));
        field(s,"Purpose",r.path("purpose").asText());
        field(s,"Why this asks",r.path("reviewReason").asText());
        String where=String.join(" · ",java.util.stream.Stream.of(env.isBlank()?r.path("connectionName").asText(""):"",r.path("database").asText(""),r.path("schema").asText("")).filter(v->!v.isBlank()).toList());
        field(s,"Target",where);
        field(s,"SQL",r.path("sql").asText());
        if(r.path("statementCoverage").size()>1){
            s.append("<p><b>Statements</b></p><table cellpadding='3'>");int i=0;
            for(JsonNode unit:r.path("statementCoverage")){i++;boolean ok=unit.path("allowed").asBoolean();
                s.append("<tr><td valign='top' style='color:").append(ok?"#7fe0a8":"#ffcf8a").append("'><b>").append(ok?"✓ Already allowed":"● Needs approval").append("</b></td><td valign='top'>").append(i).append(".</td><td><code>").append(escape(unit.path("sql").asText())).append("</code></td></tr>");}
            s.append("</table>");
        }
        if(r.path("parameters").size()>0)field(s,"Parameters",r.path("parameters").toPrettyString());
        field(s,"Approval choices",reusableUnavailable(r));
        if(r.has("modeChoices"))field(s,"Approval mode",r.path("currentMode").path("label").asText("Default Approvals")+"\nDefault Approvals: ask for every request unless a rule allows it.\nAssisted Approvals: run verified reads (SELECT, EXPLAIN, SHOW) without asking; everything else still asks.\nFull Access: run anything without asking.\nModes apply to this agent session and the level you pick (schema, database, connection or every connection); change them any time here or in /dba → Permissions → Sessions.");
        if(r.has("allowChoices"))field(s,"What each choice allows","Allow once: this request only.\nThis exact statement: the identical SQL and parameters on this target, this session or always.\nSimilar statements: the same category of statement on this target.\nAll SELECT statements: any verified SELECT within the tables, schema, database or connection you pick.");
        if(r.has("operation")){field(s,"Operation category",r.path("operation").path("category").asText());field(s,"Limitations",r.path("operation").path("limitations").asText());}
        field(s,"Request",r.path("type").asText("live_sql").replace('_',' '));field(s,"Identity",r.path("identityNotice").asText());
        field(s,"Browser workspace",r.path("detail").asText());
        for(String key:List.of("project","role"))field(s,key,r.path(key).asText());
        for(String key:List.of("before","after","classification"))if(r.has(key))field(s,key,r.path(key).toPrettyString());
        if(r.has("permissionScope"))field(s,"Exact reusable scope",r.path("permissionScope").toPrettyString());
        field(s,"Transaction",r.path("transactionNotice").asText());
        return s.append("</body></html>").toString();
    }
    private static void field(StringBuilder s,String label,String value){
        if(value.isBlank())return;s.append("<p><b>").append(escape(label)).append("</b></p><pre>").append(escape(value)).append("</pre>");
    }
}
