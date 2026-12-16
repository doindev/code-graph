package io.doindev.codegraph.lang.java;

import io.doindev.codegraph.model.*;
import io.doindev.codegraph.parse.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** A method used only as {@code X::name} is called; it must not look unused. */
class MethodReferencesTest {
    FileFragment parse(String path,String text){return new JavaAnalyzer().extract(new SourceFile(path,"java",text));}

    /** Resolved CALLS edges as "fromSimpleName->toSimpleName/arity". */
    Set<String> calls(FileFragment... files){
        var lookup=SymbolTable.of(List.of(files));var out=new TreeSet<String>();
        for(var file:files)for(var edge:NameResolver.resolve(file,lookup,new ArrayList<>()))
            if(edge.kind()==EdgeKind.CALLS&&edge.to() instanceof SymbolId to)out.add(simple(edge.from())+"->"+simple(to)+"/"+to.arity());
        return out;
    }
    static String simple(NodeId id){return id instanceof SymbolId s?s.qualifiedName().substring(s.qualifiedName().lastIndexOf('.')+1):id.value();}

    @Test void methodReferencesResolveThroughTheirReceiver(){
        var server=parse("p/Server.java","""
            package p;
            import java.util.function.*;
            class Server {
              private final Handler handler=new Handler();
              void start(){
                Consumer<String> own=this::handle;
                Consumer<String> other=handler::serve;
                Function<String,Integer> stat=Util::parse;
                Supplier<Item> made=Item::new;
                Function<String,Integer> jdk=String::length;
              }
              private void handle(String request){}
            }
            class Handler { void serve(String request){} void serve(int code){} }
            class Util { static int parse(String text){return 0;} }
            class Item { Item(){} }
            """);
        var found=calls(server);
        assertTrue(found.contains("start->handle/1"),found.toString());
        assertTrue(found.contains("start->serve/1"),"every overload is a candidate: "+found);
        assertTrue(found.contains("start->parse/1"),found.toString());
        assertTrue(found.contains("start->Item/0"),"Item::new calls the constructor: "+found);
        assertFalse(found.stream().anyMatch(c->c.contains("length")),found.toString());
    }

    @Test void thisAndSuperConstructorCallsAreCalls(){
        var file=parse("p/Config.java","""
            package p;
            class Base { Base(int size){} }
            class Config extends Base {
              Config(String name){ this(name, 1); }
              Config(String name, int size){ super(size); }
            }
            enum Mode { A(1); Mode(int code){} }
            """);
        var found=calls(file);
        assertTrue(found.contains("Config->Config/2"),"this(...) calls the two-argument constructor: "+found);
        assertTrue(found.contains("Config->Base/1"),"super(...) calls the superclass constructor: "+found);
        var mode=file.declarations().stream().filter(n->n.kind()==NodeKind.TYPE&&n.name().equals("Mode")).findFirst().orElseThrow();
        assertEquals("true",mode.attrs().get("java.enum"));
    }

    @Test void overridesAreMarked(){
        var file=parse("A.java","""
            class Painter extends javax.swing.JPanel {
              @Override protected void paintComponent(java.awt.Graphics g){}
              @java.lang.Override public String toString(){return "";}
              void plain(){}
            }
            """);
        var byName=new HashMap<String,String>();
        for(var node:file.declarations())if(node.kind()==NodeKind.FUNCTION)byName.put(node.name(),node.attrs().get("java.override"));
        assertEquals("true",byName.get("paintComponent"));
        assertEquals("true",byName.get("toString"));
        assertEquals("false",byName.get("plain"));
    }
}
