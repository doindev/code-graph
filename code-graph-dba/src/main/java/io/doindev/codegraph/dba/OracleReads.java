package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.sql.*;
import java.util.*;

/** Verified Oracle SELECT sessions and fixed, owner-scoped catalog statements. */
final class OracleReads {
    private OracleReads(){}
    static void verifyTarget(QueryJobs.Job job,Connection c,JsonNode scope)throws SQLException{
        if(!OracleDialect.isOracle(c)||c.getMetaData().getDatabaseMajorVersion()<19)throw new SecurityException("Oracle SELECT permissions require an observed Oracle 19c or newer connection");
        OracleDialect.Target target=OracleDialect.target(job,c,job==null?5:job.remainingSeconds());
        if(target.user().equals("SYS"))throw new IllegalArgumentException("Oracle SYS does not support read-only transactions; use an ordinary account or exact one-time review");
        if(!target.database().equals(scope.path("database").asText())||!target.schema().equals(scope.path("schema").asText()))throw new SecurityException("Resolved Oracle PDB/owner differs from the SELECT permission target");
    }
    static void verifyReferences(QueryJobs.Job job,Connection c,JsonNode request)throws SQLException{
        if(request.has("readCatalog"))return; // Fixed SYS catalog reads are validated and filtered separately.
        JsonNode scope=request.path("reusableScope");
        if(request.path("readFunctions").asBoolean()){
            // Every function name a verified Oracle read may call: a schema function or synonym with one of these names would shadow the built-in.
            String names="("+ReadQueries.functionNames("oracle").stream().map(n->"'"+n+"'").collect(java.util.stream.Collectors.joining(","))+")";
            String sql="SELECT 1 FROM SYS.ALL_PROCEDURES WHERE OWNER=? AND OBJECT_NAME IN "+names+" UNION ALL SELECT 1 FROM SYS.ALL_SYNONYMS WHERE OWNER IN (?, 'PUBLIC') AND SYNONYM_NAME IN "+names;
            try(PreparedStatement st=c.prepareStatement(sql)){
                job.statement=st;st.setQueryTimeout(job.remainingSeconds());st.setMaxRows(1);st.setString(1,scope.path("schema").asText());st.setString(2,scope.path("schema").asText());
                try(ResultSet rs=st.executeQuery()){if(rs.next())throw new IllegalArgumentException("Custom Oracle function resolution requires exact one-time review");}
            }finally{job.statement=null;}
        }
        for(JsonNode relation:request.path("readRelations")){
            job.progress="Validating Oracle SELECT relation "+relation.path("schema").asText()+"."+relation.path("object").asText();
            if(job.cancelled)throw new java.util.concurrent.CancellationException();
            if(!scope.path("database").equals(relation.path("database")))throw new SecurityException("Oracle relation belongs to a different PDB");
            String owner=relation.path("schema").asText(),name=relation.path("object").asText();
            String sql="""
                SELECT 1 FROM SYS.ALL_TABLES t WHERE t.OWNER=? AND t.TABLE_NAME=? AND t.TEMPORARY='N' AND t.NESTED='NO' AND t.SECONDARY='N'
                  AND NOT EXISTS (SELECT 1 FROM SYS.ALL_EXTERNAL_TABLES e WHERE e.OWNER=t.OWNER AND e.TABLE_NAME=t.TABLE_NAME)
                  AND NOT EXISTS (SELECT 1 FROM SYS.ALL_TAB_COLS c WHERE c.OWNER=t.OWNER AND c.TABLE_NAME=t.TABLE_NAME AND (c.DATA_TYPE_OWNER IS NOT NULL OR c.VIRTUAL_COLUMN='YES'))
                  AND NOT EXISTS (SELECT 1 FROM SYS.ALL_INDEXES i WHERE i.TABLE_OWNER=t.OWNER AND i.TABLE_NAME=t.TABLE_NAME AND i.INDEX_TYPE LIKE 'DOMAIN%')
                  AND NOT EXISTS (SELECT 1 FROM SYS.ALL_POLICIES p WHERE p.OBJECT_OWNER=t.OWNER AND p.OBJECT_NAME=t.TABLE_NAME AND p.ENABLE='YES')
                """;
            try(PreparedStatement st=c.prepareStatement(sql)){
                job.statement=st;st.setQueryTimeout(job.remainingSeconds());st.setMaxRows(1);st.setString(1,owner);st.setString(2,name);
                try(ResultSet rs=st.executeQuery()){if(!rs.next())throw new IllegalArgumentException("Oracle SELECT permission requires an exact ordinary table; synonyms, views, virtual/custom columns, external tables, domain indexes and row policies require one-time review");}
            }finally{job.statement=null;}
        }
    }
}
