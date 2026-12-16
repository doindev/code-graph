package io.doindev.codegraph.lang.java;

import io.doindev.codegraph.model.*;
import io.doindev.codegraph.parse.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Type usage in Java code is a reference: without it every type used only in signatures looks unused. */
class TypeReferencesTest {
    FileFragment parse(String path,String text){return new JavaAnalyzer().extract(new SourceFile(path,"java",text));}

    /** Resolved REFERENCES edges as "fromSimpleName->toSimpleName". */
    Set<String> references(FileFragment... files){
        var lookup=SymbolTable.of(List.of(files));var out=new TreeSet<String>();
        for(var file:files)for(var edge:NameResolver.resolve(file,lookup,new ArrayList<>()))
            if(edge.kind()==EdgeKind.REFERENCES)out.add(simple(edge.from())+"->"+simple(edge.to()));
        return out;
    }
    static String simple(NodeId id){return id instanceof SymbolId s?s.qualifiedName().substring(s.qualifiedName().lastIndexOf('.')+1):id.value();}

    @Test void typesUsedInCodeAreReferencedFromTheEnclosingSymbol(){
        var model=parse("p/model/Model.java","""
            package p.model;
            public class Node { public static Node of(){return null;} }
            class Edge {}
            class Kind { static final int A=1; }
            class Holder {}
            @interface Marker {}
            class Factory { static Holder make(){return null;} }
            """);
        var user=parse("p/app/User.java","""
            package p.app;
            import p.model.*;
            import java.util.List;
            @Marker
            class User {
              private List<Edge> edges;
              Node read(Holder holder){
                Object o=Node.of();
                int k=Kind.A;
                Runnable r=Factory::make;
                return (Node) o;
              }
            }
            """);
        var refs=references(model,user); // a field type is a reference from the type that declares the field
        for(String expected:List.of("User->Marker","User->Edge","read->Node","read->Holder","read->Kind","read->Factory"))
            assertTrue(refs.contains(expected),expected+" missing from "+refs);
        assertFalse(refs.stream().anyMatch(r->r.endsWith("->List")),"JDK types are not project references: "+refs);
    }

    @Test void nestedAndLocalTypesResolveFromInsideMethods(){
        var file=parse("p/Outer.java","""
            package p;
            class Outer {
              enum Mode { A }
              Mode pick(){ return Mode.A; }
              int count(){
                record Step(int n) {}
                Step first=new Step(1);
                return first.n();
              }
            }
            """);
        var refs=references(file);
        assertTrue(refs.contains("pick->Mode"),refs.toString());
        assertTrue(refs.contains("count->Step"),"a record declared inside the method: "+refs);
    }

    @Test void supertypeClausesAndTypeParametersAreNotDuplicatedAsReferences(){
        var file=parse("A.java","""
            class Base<T> {}
            interface Contract {}
            class Value {}
            class Child extends Base<Value> implements Contract {
              <T extends Value> T pick(T one, T other){ return one; }
            }
            """);
        var refs=references(file);
        assertFalse(refs.contains("Child->Base"),refs.toString());
        assertFalse(refs.contains("Child->Contract"),refs.toString());
        assertTrue(refs.contains("Child->Value"),"generic argument of a supertype is a usage: "+refs);
        assertTrue(refs.contains("pick->Value"),"type parameter bound is a usage: "+refs);
        assertFalse(refs.stream().anyMatch(r->r.endsWith("->T")),refs.toString());
    }

    @Test void eachTypeIsRecordedOncePerEnclosingSymbolAndConstantsAreNotTypes(){
        var file=parse("A.java","""
            class Value { static final Value EMPTY=null; }
            class Use {
              static final Value MAX=null;
              Value a(Value x, Value y){ Value z=MAX; Object o=MAX.toString(); return Value.EMPTY; }
            }
            """);
        long typeRefs=file.rawRefs().stream().filter(r->r.kind()==RefKind.TYPE_REF&&r.name().equals("Value")&&simple(r.from()).equals("a")).count();
        assertEquals(1,typeRefs);
        assertFalse(file.rawRefs().stream().anyMatch(r->r.kind()==RefKind.TYPE_REF&&r.name().equals("MAX")));
    }
}
