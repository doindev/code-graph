package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.schema.*;
import net.sf.jsqlparser.expression.Function;
import java.lang.reflect.Modifier;
import java.util.*;

/** Version two read grammar. Legacy approval grammar deliberately does not call this class. */
final class ReadQueries {
    static final Set<String> VENDORS=Set.of("postgresql","mysql","mariadb","oracle","h2");
    /** Engines whose unquoted identifiers fold to upper case. */
    private static final Set<String> UPPER=Set.of("oracle","h2");
    /**
     * Built-in, side-effect-free functions a verified read may call, with their argument counts (max -1 = any).
     * Everything else (user functions, file/network/sleep/sequence functions, string builders that can allocate
     * without bound such as REPEAT or LPAD) needs one-time review. Unqualified built-in names cannot be shadowed:
     * PostgreSQL calls are rewritten to pg_catalog and run with search_path = pg_catalog, and PostgreSQL and
     * Oracle check before running that no custom function or synonym uses one of these names.
     */
    private static final Map<String,int[]> COMMON=Map.ofEntries(
        Map.entry("COUNT",new int[]{1,1}),Map.entry("SUM",new int[]{1,1}),Map.entry("AVG",new int[]{1,1}),Map.entry("MIN",new int[]{1,1}),Map.entry("MAX",new int[]{1,1}),
        Map.entry("COALESCE",new int[]{1,-1}),Map.entry("NULLIF",new int[]{2,2}),Map.entry("GREATEST",new int[]{1,-1}),Map.entry("LEAST",new int[]{1,-1}),
        Map.entry("ABS",new int[]{1,1}),Map.entry("ROUND",new int[]{1,2}),Map.entry("FLOOR",new int[]{1,1}),Map.entry("CEIL",new int[]{1,1}),Map.entry("MOD",new int[]{2,2}),
        Map.entry("POWER",new int[]{2,2}),Map.entry("SQRT",new int[]{1,1}),Map.entry("SIGN",new int[]{1,1}),Map.entry("STDDEV",new int[]{1,1}),Map.entry("VARIANCE",new int[]{1,1}),
        Map.entry("LOWER",new int[]{1,1}),Map.entry("UPPER",new int[]{1,1}),Map.entry("LENGTH",new int[]{1,1}),Map.entry("LTRIM",new int[]{1,2}),Map.entry("RTRIM",new int[]{1,2}),
        Map.entry("REPLACE",new int[]{2,3}),Map.entry("SUBSTR",new int[]{2,3}),Map.entry("CONCAT",new int[]{1,-1}));
    private static final Map<String,Map<String,int[]>> VENDOR_FUNCTIONS=Map.of(
        "postgresql",Map.ofEntries(Map.entry("CHAR_LENGTH",new int[]{1,1}),Map.entry("CEILING",new int[]{1,1}),Map.entry("SUBSTRING",new int[]{2,3}),Map.entry("TRUNC",new int[]{1,2}),
            Map.entry("DATE_TRUNC",new int[]{2,3}),Map.entry("DATE_PART",new int[]{2,2}),Map.entry("TO_CHAR",new int[]{2,2}),Map.entry("TO_DATE",new int[]{2,2}),Map.entry("TO_NUMBER",new int[]{2,2}),
            Map.entry("TO_TIMESTAMP",new int[]{1,2}),Map.entry("NOW",new int[]{0,0}),Map.entry("STRING_AGG",new int[]{2,2}),Map.entry("ARRAY_AGG",new int[]{1,1}),Map.entry("BOOL_AND",new int[]{1,1}),
            Map.entry("BOOL_OR",new int[]{1,1}),Map.entry("AGE",new int[]{1,2}),Map.entry("LEFT",new int[]{2,2}),Map.entry("RIGHT",new int[]{2,2}),Map.entry("INITCAP",new int[]{1,1}),
            Map.entry("SPLIT_PART",new int[]{3,3}),Map.entry("STRPOS",new int[]{2,2}),Map.entry("BTRIM",new int[]{1,2})),
        "mysql",mysql(),"mariadb",mysql(),
        "oracle",Map.ofEntries(Map.entry("CONCAT",new int[]{2,2}),Map.entry("NVL",new int[]{2,2}),Map.entry("NVL2",new int[]{3,3}),Map.entry("DECODE",new int[]{3,-1}),Map.entry("TO_CHAR",new int[]{1,3}),
            Map.entry("TO_DATE",new int[]{1,3}),Map.entry("TO_NUMBER",new int[]{1,3}),Map.entry("TRUNC",new int[]{1,2}),Map.entry("INSTR",new int[]{2,4}),Map.entry("INITCAP",new int[]{1,1}),
            Map.entry("ADD_MONTHS",new int[]{2,2}),Map.entry("MONTHS_BETWEEN",new int[]{2,2}),Map.entry("LAST_DAY",new int[]{1,1})),
        "h2",Map.ofEntries(Map.entry("CHAR_LENGTH",new int[]{1,1}),Map.entry("CEILING",new int[]{1,1}),Map.entry("SUBSTRING",new int[]{2,3}),Map.entry("IFNULL",new int[]{2,2}),Map.entry("NVL",new int[]{2,2}),
            Map.entry("LEFT",new int[]{2,2}),Map.entry("RIGHT",new int[]{2,2}),Map.entry("TRUNC",new int[]{1,2}),Map.entry("TO_CHAR",new int[]{1,3}),Map.entry("DATE_TRUNC",new int[]{2,2}),
            Map.entry("YEAR",new int[]{1,1}),Map.entry("MONTH",new int[]{1,1}),Map.entry("DAY",new int[]{1,1})));
    private static Map<String,int[]> mysql(){
        return Map.ofEntries(Map.entry("CHAR_LENGTH",new int[]{1,1}),Map.entry("CEILING",new int[]{1,1}),Map.entry("SUBSTRING",new int[]{2,3}),Map.entry("IFNULL",new int[]{2,2}),Map.entry("IF",new int[]{3,3}),
            Map.entry("DATE_FORMAT",new int[]{2,2}),Map.entry("DATE",new int[]{1,1}),Map.entry("YEAR",new int[]{1,1}),Map.entry("MONTH",new int[]{1,1}),Map.entry("DAY",new int[]{1,1}),
            Map.entry("NOW",new int[]{0,0}),Map.entry("CURDATE",new int[]{0,0}),Map.entry("DATEDIFF",new int[]{2,2}),Map.entry("LEFT",new int[]{2,2}),Map.entry("RIGHT",new int[]{2,2}),
            Map.entry("STR_TO_DATE",new int[]{2,2}),Map.entry("LOCATE",new int[]{2,3}),Map.entry("INSTR",new int[]{2,2}),Map.entry("TRUNCATE",new int[]{2,2}));
    }
    /** Window functions (OVER ...); aggregates above may also be used as window functions. */
    private static final Set<String> WINDOW=Set.of("ROW_NUMBER","RANK","DENSE_RANK","NTILE","LAG","LEAD","FIRST_VALUE","LAST_VALUE","CUME_DIST","PERCENT_RANK");
    /** PostgreSQL spells these as SQL syntax, not pg_catalog functions; they are never rewritten. */
    private static final Set<String> KEYWORD_FUNCTIONS=Set.of("COALESCE","NULLIF","GREATEST","LEAST");
    /** Built-in scalar types a verified read may cast to (with numeric length/precision arguments only). */
    private static final Set<String> CAST_TYPES=Set.of("INT","INTEGER","BIGINT","SMALLINT","INT2","INT4","INT8","NUMERIC","DECIMAL","NUMBER","REAL","FLOAT","FLOAT4","FLOAT8",
        "DOUBLE","DOUBLE PRECISION","VARCHAR","VARCHAR2","CHAR","CHARACTER","CHARACTER VARYING","TEXT","DATE","TIME","TIMESTAMP","TIMESTAMPTZ","TIMESTAMP WITH TIME ZONE",
        "TIMESTAMP WITHOUT TIME ZONE","BOOLEAN","BOOL","SIGNED","UNSIGNED","SIGNED INTEGER","UNSIGNED INTEGER","INTERVAL");
    private static final Set<String> TIME_KEYS=Set.of("CURRENT_DATE","CURRENT_TIMESTAMP","CURRENT_TIME","LOCALTIME","LOCALTIMESTAMP","SYSDATE","SYSTIMESTAMP");
    static Map<String,int[]> functions(String vendor){Map<String,int[]> all=new HashMap<>(COMMON);all.putAll(VENDOR_FUNCTIONS.getOrDefault(vendor,Map.of()));return all;}
    /** Every function name a verified read on this engine may call, for the database-side shadowing checks. */
    static Set<String> functionNames(String vendor){Set<String> names=new TreeSet<>(functions(vendor).keySet());names.addAll(WINDOW);names.removeAll(KEYWORD_FUNCTIONS);return names;}
    private static final Set<String> NODES=Set.of("PlainSelect","Values","SelectItem","ParenthesedSelect","SetOperationList","UnionOp",
        "Table","Column","Database","Alias","LongValue","DoubleValue","StringValue","NullValue","BooleanValue","JdbcParameter",
        "AllColumns","AllTableColumns","Join","OrderByElement","Limit","Offset","Fetch","Distinct","GroupByElement","Function",
        "CaseExpression","WhenClause","EqualsTo","NotEqualsTo","GreaterThan","GreaterThanEquals","MinorThan","MinorThanEquals",
        "AndExpression","OrExpression","NotExpression","Between","InExpression","IsNullExpression","LikeExpression","Addition",
        "Subtraction","Multiplication","Division","Modulo","SignedExpression","ExistsExpression","ParenthesedExpressionList",
        "ExpressionList","DateValue","TimeValue","TimestampValue",
        // Read-only syntax real queries use: casts to built-in types, ||, window functions, date/time keywords and
        // extraction, intervals, TRIM, IS TRUE/FALSE, = ANY (subquery), and parenthesised joins.
        "CastExpression","ColDataType","Concat","AnalyticExpression","WindowDefinition","OrderByClause","PartitionByClause","WindowElement",
        "WindowOffset","WindowRange","TimeKeyExpression","ExtractExpression","IntervalExpression","TrimFunction","IsBooleanExpression",
        "AnyComparisonExpression","ParenthesedFromItem");
    record Relation(String database,String schema,String object) {
        ObjectNode json(){return Profiles.JSON.createObjectNode().put("database",database).put("schema",schema).put("object",object);}
    }
    record Analysis(String sql,List<Relation> relations,boolean functions) {
        ArrayNode json(){ArrayNode a=Profiles.JSON.createArrayNode();relations.forEach(r->a.add(r.json()));return a;}
    }
    static Analysis analyze(String sql,JsonNode scope){
        String vendor=scope.path("vendor").asText();
        if(!VENDORS.contains(vendor))throw new IllegalArgumentException("Verified reads need a PostgreSQL, MySQL, MariaDB, Oracle or H2 connection");
        if(scope.path("database").asText().isBlank()||scope.path("schema").asText().isBlank())throw new IllegalArgumentException("Select an explicit database and schema");
        DbaLimits.sql(sql);
        // Dialect escapes and executable comments must never bypass the positive AST grammar.
        if(sql.contains("\\")||sql.contains("@")||sql.contains("/*!" )||sql.toUpperCase(Locale.ROOT).contains("/*M!"))throw new IllegalArgumentException("Dialect escapes, variables and executable comments require one-time review");
        StatementSafety.lexical(sql,vendor);
        Analysis first=parse(sql,scope);
        // Parser differential guard: the canonical SQL (the only text ever executed) must parse back to itself.
        Analysis again;try{again=parse(first.sql(),scope);}catch(IllegalArgumentException e){throw new IllegalArgumentException("The canonical form of this SELECT does not re-parse identically");}
        if(!again.sql().equals(first.sql())||!again.relations().equals(first.relations())||again.functions()!=first.functions())throw new IllegalArgumentException("The canonical form of this SELECT does not re-parse identically");
        return first;
    }
    private static Analysis parse(String sql,JsonNode scope){
        try{
            var statements=CCJSqlParserUtil.parseStatements(sql,p->p.withTimeOut(500));
            if(statements.size()!=1||!(statements.get(0) instanceof Select select))throw new IllegalArgumentException("Exactly one read-only SELECT is required");
            Walker w=new Walker(scope);w.walk(select,Set.of(),0);
            return new Analysis(select.toString(),List.copyOf(w.relations),w.functions);
        }catch(IllegalArgumentException e){throw e;}catch(Exception e){throw new IllegalArgumentException("Unsupported read-only SELECT syntax",e);}
    }
    static Analysis inspection(String sql,JsonNode scope){
        if(!Set.of("mysql","mariadb").contains(scope.path("vendor").asText()))throw new IllegalArgumentException("This inspection needs a supported metadata tool");
        var m=java.util.regex.Pattern.compile("(?is)^SHOW\\s+CREATE\\s+(DATABASE|TABLE|VIEW|FUNCTION|PROCEDURE)\\s+(.+?)\\s*;?$").matcher(sql.trim());
        if(!m.matches())throw new IllegalArgumentException("Only supported SHOW CREATE statements qualify for metadata permission");
        String kind=m.group(1).toUpperCase(Locale.ROOT),name=m.group(2);
        var parsed=analyze("SELECT * FROM "+name,scope);
        if(parsed.relations().size()!=1)throw new IllegalArgumentException("An exact object is required");
        Relation r=parsed.relations().getFirst();
        if(kind.equals("DATABASE"))r=new Relation(r.object(),"","");
        else if(Set.of("FUNCTION","PROCEDURE").contains(kind))r=new Relation(r.database(),r.schema(),"");
        return new Analysis(sql,List.of(r),false);
    }
    static String identifier(String raw,String vendor){
        if(raw==null)return "";
        if(raw.length()>1&&((raw.startsWith("\"")&&raw.endsWith("\""))||(raw.startsWith("`")&&raw.endsWith("`")))){
            String q=raw.substring(0,1);return raw.substring(1,raw.length()-1).replace(q+q,q);
        }
        return vendor.equals("postgresql")?raw.toLowerCase(Locale.ROOT):UPPER.contains(vendor)?raw.toUpperCase(Locale.ROOT):raw;
    }
    private static final class Walker {
        final JsonNode scope;final String vendor;final Set<Relation> relations=new LinkedHashSet<>();
        final Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<>());boolean functions;
        Walker(JsonNode scope){this.scope=scope;vendor=scope.path("vendor").asText();}
        void walk(Object value,Set<String> ctes,int depth)throws Exception{
            if(value==null||value instanceof String||value instanceof Number||value instanceof Boolean||value instanceof Enum<?>)return;
            if(depth>128||seen.size()>10000)throw new IllegalArgumentException("SELECT complexity limit exceeded");
            if(!seen.add(value))return;
            if(value instanceof Iterable<?> values){for(Object v:values)walk(v,ctes,depth+1);return;}
            if(value instanceof Map<?,?> values){for(Object v:values.values())walk(v,ctes,depth+1);return;}
            if(value.getClass().isArray()){for(int i=0;i<java.lang.reflect.Array.getLength(value);i++)walk(java.lang.reflect.Array.get(value,i),ctes,depth+1);return;}
            Class<?> type=value.getClass();if(!type.getPackageName().startsWith("net.sf.jsqlparser"))return;
            if(!NODES.contains(type.getSimpleName()))throw new IllegalArgumentException("Unsupported read-only SELECT construct: "+type.getSimpleName());
            if(value instanceof Select s){
                if(s.getForMode()!=null||s.getForUpdateTable()!=null||s.getForClause()!=null)throw new IllegalArgumentException("Locking SELECTs require one-time review");
                if(s instanceof PlainSelect p&&(p.getIntoTables()!=null||p.getIntoTempTable()!=null))throw new IllegalArgumentException("SELECT INTO is not a read permission");
                if(s.getWithItemsList()!=null){
                    Set<String> local=new HashSet<>(ctes);
                    for(var item:s.getWithItemsList()){
                        if(item.isRecursive()||!(item.getParenthesedStatement() instanceof ParenthesedSelect))throw new IllegalArgumentException("Only nonrecursive read-only CTEs are supported");
                        walk(item.getParenthesedStatement(),local,depth+1);
                        local.add(identifier(item.getAliasName(),vendor));
                    }
                    ctes=local;
                }
            }
            if(value instanceof Column column){
                // Oracle (and H2's compatibility modes) read seq.NEXTVAL as a sequence call, which writes.
                if(Set.of("NEXTVAL","CURRVAL").contains(identifier(column.getColumnName(),vendor).toUpperCase(Locale.ROOT)))throw new IllegalArgumentException("Sequence pseudocolumns require one-time review");
                return; // Column qualifiers are aliases, not relation reads.
            }
            if(value instanceof Table t){
                String object=identifier(t.getName(),vendor),schema=identifier(t.getSchemaName(),vendor);
                if(schema.isEmpty()&&ctes.contains(object))return;
                if(t.getDatabase()!=null&&t.getDatabase().getDatabaseName()!=null)throw new IllegalArgumentException("Three-part and remote relation names require one-time review");
                if(schema.isEmpty())schema=scope.path("schema").asText();
                String database=Set.of("postgresql","oracle","h2").contains(vendor)?scope.path("database").asText():schema;
                if(relations.size()>=256)throw new IllegalArgumentException("At most 256 referenced relations are supported");
                relations.add(new Relation(database,schema,object));
                String quote=Character.toString(Set.of("mysql","mariadb").contains(vendor)?96:34);t.setSchemaName(quote+schema.replace(quote,quote+quote)+quote);
            }
            if(value instanceof Function f){
                String name=f.getName();String canonical=name.toUpperCase(Locale.ROOT);
                if(canonical.startsWith("PG_CATALOG.")&&vendor.equals("postgresql"))canonical=canonical.substring(11);
                int[] arity=functions(vendor).get(canonical);
                if(arity==null)throw new IllegalArgumentException("Unverified function requires one-time review: "+name);
                int arguments=f.getParameters()==null?0:f.getParameters().size();
                if(arguments<arity[0]||arity[1]>=0&&arguments>arity[1])throw new IllegalArgumentException("Unverified function signature requires one-time review: "+name);
                functions=true;
                if(vendor.equals("postgresql")&&!KEYWORD_FUNCTIONS.contains(canonical))f.setName(List.of("pg_catalog",canonical.toLowerCase(Locale.ROOT)));
            }
            if(value instanceof net.sf.jsqlparser.expression.AnalyticExpression a){
                String canonical=Objects.toString(a.getName(),"").toUpperCase(Locale.ROOT);
                if(!WINDOW.contains(canonical)&&!functions(vendor).containsKey(canonical))throw new IllegalArgumentException("Unverified window function requires one-time review: "+a.getName());
                if(a.getKeep()!=null)throw new IllegalArgumentException("KEEP clauses require one-time review");
                functions=true;
            }
            if(value instanceof net.sf.jsqlparser.expression.CastExpression cast){
                // The parser may keep the length in the type name ("VARCHAR (10)"); split it off and require plain numbers.
                var t=cast.getColDataType();String raw=t==null?"":Objects.toString(t.getDataType(),"").toUpperCase(Locale.ROOT).replaceAll("\\s+"," ").trim();
                var sized=java.util.regex.Pattern.compile("^([A-Z][A-Z0-9 ]*?)\\s*(?:\\(([^()]*)\\))?$").matcher(raw);
                String typeName=sized.matches()?sized.group(1).trim():raw;List<String> arguments=new ArrayList<>();
                if(sized.matches()&&sized.group(2)!=null)arguments.addAll(List.of(sized.group(2).split(",",-1)));
                if(t!=null&&t.getArgumentsStringList()!=null)arguments.addAll(t.getArgumentsStringList());
                if(!sized.matches()||!CAST_TYPES.contains(typeName)||arguments.stream().anyMatch(arg->!arg.trim().matches("\\d{1,4}")))
                    throw new IllegalArgumentException("Casts to "+(typeName.isEmpty()?"this type":typeName)+" require one-time review");
                functions=true; // pins PostgreSQL's search_path so the type and cast resolve to built-ins
            }
            if(value instanceof net.sf.jsqlparser.expression.TimeKeyExpression key&&!TIME_KEYS.contains(Objects.toString(key.getStringValue(),"").toUpperCase(Locale.ROOT).replaceAll("\\(\\d*\\)$","")))
                throw new IllegalArgumentException("Unverified keyword requires one-time review: "+key.getStringValue());
            for(Class<?> c=type;c!=null&&c.getPackageName().startsWith("net.sf.jsqlparser");c=c.getSuperclass()){
                if(c.getSimpleName().equals("ASTNodeAccessImpl"))break;
                for(var field:c.getDeclaredFields()){
                    if(Modifier.isStatic(field.getModifiers())||field.isSynthetic()||field.getName().equals("withItemsList"))continue;
                    field.setAccessible(true);walk(field.get(value),ctes,depth+1);
                }
            }
        }
    }
}
