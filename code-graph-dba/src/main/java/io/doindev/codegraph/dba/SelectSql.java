package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.*;
import net.sf.jsqlparser.statement.select.*;

/** Parsed single-SELECT helpers: where each result column comes from, and parameters shown as literals. No database access. */
final class SelectSql {
    /** Labels duplicate result columns by their origin (a.id, b.id) so readers can tell them apart. Best effort. */
    static void describeColumns(String sql,ObjectNode result){
        JsonNode columns=result.path("columns");if(!columns.isArray()||columns.size()>256)return;
        try{
            if(!(CCJSqlParserUtil.parse(sql,p->p.withTimeOut(500)) instanceof PlainSelect select))return;
            Map<String,Integer> counts=new HashMap<>();for(var column:columns)counts.merge(column.path("label").asText(),1,Integer::sum);
            for(int i=0;i<columns.size();i++){
                var column=(ObjectNode)columns.get(i);String label=column.path("label").asText();
                try{String origin=resolve(select,i,label,columns).toString();column.put("sourceExpression",origin);if(counts.get(label)>1)column.put("displayLabel",origin);}
                catch(IllegalArgumentException ambiguous){if(counts.get(label)>1)column.put("displayLabel",label+" ["+column.path("id").asText()+"]");}
            }
        }catch(Exception unsupported){/* Provenance is optional; never prevent ordinary human SQL. */}
    }
    /** The SELECT with its positional parameters shown as literals, for engines whose EXPLAIN cannot bind values. */
    static String withLiterals(String sql,JsonNode values){
        OracleSql.checkInputParameters(values);
        try{
            var statements=CCJSqlParserUtil.parseStatements(sql,p->p.withTimeOut(500));
            if(statements.size()!=1||!(statements.get(0) instanceof PlainSelect select))throw invalid("Parameters can only be shown for a single SELECT");
            Set<Object> nodes=Collections.newSetFromMap(new IdentityHashMap<>());inspect(select,nodes,0);
            var params=nodes.stream().filter(JdbcParameter.class::isInstance).map(JdbcParameter.class::cast).toList();
            if(params.size()!=values.size())throw invalid("Prepared values do not match the statement");
            for(var parameter:params){if(parameter.isUseFixedIndex()||!"?".equals(parameter.getParameterCharacter())||parameter.getIndex()==null||parameter.getIndex()<1||parameter.getIndex()>values.size())throw invalid("Only positional JDBC parameters are supported");parameter.setUseFixedIndex(true);}
            return SqlScript.displayIndexed(select.toString(),values);
        }catch(IllegalArgumentException e){throw e;}catch(Exception e){throw invalid("The statement cannot be shown with literal parameters");}
    }
    private static Column resolve(PlainSelect select,int index,String label,JsonNode columns){
        if(index<0||index>=256)throw invalid("Invalid result column");var items=select.getSelectItems();
        var sources=new ArrayList<FromItem>();if(select.getFromItem()!=null)sources.add(select.getFromItem());if(select.getJoins()!=null)for(var join:select.getJoins())sources.add(join.getRightItem());
        long stars=items.stream().filter(i->i.getExpression() instanceof AllColumns).count();
        if(stars>0&&columns.isArray()&&columns.size()<=256&&index<columns.size()){
            if(stars!=1)throw invalid("Multiple wildcards cannot be mapped reliably. Select qualified columns explicitly.");
            int start=0;for(var item:items){if(item.getExpression() instanceof AllColumns)break;start++;}
            int width=columns.size()-items.size()+1;
            if(index>=start&&index<start+width){
                Expression star=items.get(start).getExpression();FromItem source=null;
                if(star instanceof AllTableColumns qualified){String qualifier=qualified.getTable().getFullyQualifiedName();source=sources.stream().filter(s->key(sourceName(s)).equals(key(qualifier))).findFirst().orElseThrow(()->invalid("Unknown wildcard qualifier"));}
                else if(sources.size()==1)source=sources.get(0);
                else source=sourceFromMetadata(sources,columns.get(index));
                String name=columns.get(index).path("name").asText(label);
                if(source instanceof ParenthesedSelect)name=label;
                if(name.isBlank())name=label;
                return new Column(sources.size()==1&&source.getAlias()==null?null:sourceQualifier(source,sources),identifier(name));
            }
            int itemIndex=index<start?index:index-width+1;
            if(itemIndex<0||itemIndex>=items.size()||!(items.get(itemIndex).getExpression() instanceof Column column))throw invalid("Expression columns require explicit SQL editing");
            return qualify(column,sources,columns.get(index));
        }
        if(items.size()==1&&items.get(0).getExpression() instanceof AllColumns&&select.getFromItem() instanceof Table table&&(select.getJoins()==null||select.getJoins().isEmpty())){
            // A JDBC result label is data, not SQL. The simple-star path only accepts ordinary identifiers.
            if(!label.matches("[A-Za-z_][A-Za-z0-9_$]*"))throw invalid("Quote this column explicitly in the SELECT");
            return new Column(table.getAlias()==null?null:sourceQualifier(table,sources),label);
        }
        if(items.stream().anyMatch(i->i.getExpression() instanceof AllColumns)||index>=items.size()||!(items.get(index).getExpression() instanceof Column column))throw invalid("Select this column explicitly; expression, aggregate and expanded wildcard columns cannot be resolved safely");
        return qualify(column,sources,columns.isArray()&&index<columns.size()?columns.get(index):null);
    }
    private static Column qualify(Column column,List<FromItem> sources,JsonNode metadata){
        if(column.getTable()!=null&&!column.getTable().getFullyQualifiedName().isEmpty())return column;
        if(sources.size()<=1)return column;
        FromItem source=sourceFromMetadata(sources,metadata);
        return new Column(sourceQualifier(source,sources),column.getColumnName());
    }
    private static FromItem sourceFromMetadata(List<FromItem> sources,JsonNode metadata){
        String name=metadata==null?"":metadata.path("table").asText(),schema=metadata==null?"":metadata.path("schema").asText();
        var matches=sources.stream().filter(s->s instanceof Table t&&!name.isBlank()&&(t.getUnquotedName().equals(name)||key(t.getName()).equals(key(name)))&&(schema.isBlank()||t.getSchemaName()==null||t.getUnquotedSchemaName().equals(schema)||key(t.getSchemaName()).equals(key(schema)))).toList();
        if(matches.size()!=1)throw invalid("Column origin is ambiguous (duplicate names, self-join or subquery). Select the column with its table/subquery alias explicitly.");
        return matches.get(0);
    }
    private static String sourceName(FromItem source){if(source.getAlias()!=null)return source.getAlias().getName();if(source instanceof Table t)return t.getFullyQualifiedName();throw invalid("Give this subquery an alias");}
    private static Table sourceQualifier(FromItem source,List<FromItem> sources){
        // Preserve parsed identifier parts: Table(String) splits dotted names and can corrupt quotes.
        // Aliases are single identifiers; dotted aliases also hit a parser round-trip limitation.
        if(source.getAlias()!=null){
            String alias=source.getAlias().getName();
            if(alias.contains("."))throw invalid("An alias containing a dot cannot be resolved safely");
            return singleIdentifier(alias);
        }
        if(source instanceof Table table){
            // A unique table name is sufficient; same-named tables in different schemas need all parts.
            long matches=sources.stream().filter(s->(s instanceof Table t&&t.getUnquotedName().equals(table.getUnquotedName()))||(s.getAlias()!=null&&key(s.getAlias().getName()).equals(key(table.getName())))).count();
            return matches==1&&!table.getUnquotedName().contains(".")?singleIdentifier(table.getName()):table;
        }
        throw invalid("Give this subquery an alias");
    }
    private static Table singleIdentifier(String name){var table=new Table();table.getNameParts().add(name);return table;}
    private static String identifier(String name){if(name.matches("[a-z_][a-z0-9_$]*"))return name;return "\""+name.replace("\"","\"\"")+"\"";}
    private static String key(String value){if(value==null)return "";return value.startsWith("\"")||value.startsWith("`")||value.startsWith("[")?value:value.toLowerCase(Locale.ROOT);}
    private static void inspect(Object value,Set<Object> seen,int depth)throws ReflectiveOperationException{
        if(value==null||value instanceof String||value instanceof Number||value instanceof Boolean||value instanceof Enum<?>)return;
        if(depth>100||seen.size()>8000)throw invalid("SQL is too complex to analyze");if(!seen.add(value))return;
        if(value instanceof Iterable<?> list){for(Object item:list)inspect(item,seen,depth+1);return;}
        if(value instanceof net.sf.jsqlparser.statement.Statement&&!(value instanceof Select))throw invalid("Data-modifying statements and CTEs are not supported here");
        if(value instanceof PlainSelect s&&(s.getIntoTables()!=null||s.getIntoTempTable()!=null||s.getForMode()!=null||s.getForUpdateTable()!=null))throw invalid("SELECT INTO and locking queries are not supported here");
        if(value instanceof JdbcNamedParameter||value instanceof SetOperationList)throw invalid("Named parameters and set queries are not supported here");
        for(Class<?> c=value.getClass();c!=null&&c.getPackageName().startsWith("net.sf.jsqlparser");c=c.getSuperclass()){
            if(c.getSimpleName().equals("ASTNodeAccessImpl"))break;
            for(var field:c.getDeclaredFields()){if(java.lang.reflect.Modifier.isStatic(field.getModifiers())||field.isSynthetic())continue;field.setAccessible(true);inspect(field.get(value),seen,depth+1);}
        }
    }
    private static IllegalArgumentException invalid(String message){return new IllegalArgumentException(message);}
    private SelectSql(){}
}
