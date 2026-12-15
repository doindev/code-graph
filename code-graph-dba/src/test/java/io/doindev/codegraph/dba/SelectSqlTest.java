package io.doindev.codegraph.dba;

import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SelectSqlTest {
    @Test void duplicateColumnNamesAreLabelledByTheirOrigin(){
        var result=Profiles.JSON.createObjectNode();ArrayNode columns=result.putArray("columns");
        columns.addObject().put("id","c1").put("label","id");columns.addObject().put("id","c2").put("label","id");
        SelectSql.describeColumns("SELECT a.id,b.id FROM items a JOIN items b ON a.id=b.id",result);
        assertEquals("a.id",columns.get(0).path("displayLabel").asText());assertEquals("b.id",columns.get(1).path("displayLabel").asText());
        assertEquals("a.id",columns.get(0).path("sourceExpression").asText());
    }
    @Test void ambiguousOriginsFallBackToTheColumnId(){
        var result=Profiles.JSON.createObjectNode();ArrayNode columns=result.putArray("columns");
        columns.addObject().put("id","c1").put("label","id").put("table","items");columns.addObject().put("id","c2").put("label","id").put("table","items");
        SelectSql.describeColumns("SELECT * FROM items a JOIN items b ON a.id=b.id",result);
        assertEquals("id [c1]",columns.get(0).path("displayLabel").asText(),result.toString());
        SelectSql.describeColumns("DELETE FROM items",Profiles.JSON.createObjectNode());// not a SELECT: ignored, never thrown
    }
    @Test void parametersAreShownAsLiteralsWithoutTouchingStrings(){
        var values=Profiles.JSON.createArrayNode().add(7).add("O'Brien");
        assertEquals("SELECT id FROM items WHERE name = '?2' AND id = 7 AND note = 'O''Brien'",SelectSql.withLiterals("SELECT id FROM items WHERE name='?2' AND id=? AND note=?",values));
        assertEquals("SELECT version()",SelectSql.withLiterals("SELECT version()",Profiles.JSON.createArrayNode()));
    }
    @Test void onlyOneReadOnlySelectWithMatchingValuesIsAccepted(){
        var none=Profiles.JSON.createArrayNode();
        for(String sql:List.of("DELETE FROM items RETURNING id","SELECT id INTO other FROM items","SELECT id FROM items; DELETE FROM items","SELECT id FROM items FOR UPDATE","SELECT 1 UNION SELECT 2"))
            assertThrows(IllegalArgumentException.class,()->SelectSql.withLiterals(sql,none),sql);
        assertThrows(IllegalArgumentException.class,()->SelectSql.withLiterals("SELECT id FROM items WHERE id=?",none),"missing value");
        assertThrows(IllegalArgumentException.class,()->SelectSql.withLiterals("SELECT id FROM items WHERE id=:id",Profiles.JSON.createArrayNode().add(1)),"named parameter");
    }
}
