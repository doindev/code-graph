package io.doindev.codegraph.analysis;

import io.doindev.codegraph.config.CodeGraphConfig;
import io.doindev.codegraph.graph.InMemoryCodeGraph;
import io.doindev.codegraph.model.Edge;
import io.doindev.codegraph.model.EdgeKind;
import io.doindev.codegraph.model.Metrics;
import io.doindev.codegraph.model.Node;
import io.doindev.codegraph.model.NodeKind;
import io.doindev.codegraph.model.SourceSpan;
import io.doindev.codegraph.model.SymbolId;
import io.doindev.codegraph.store.GraphDelta;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Liveness comes from callers outside a symbol, and code only dead code uses is dead too. */
class DeadCodeReachabilityTest {

    private final List<Node> nodes = new ArrayList<>();
    private final List<Edge> edges = new ArrayList<>();

    private SymbolId type(String lang, String path, String qname) {
        SymbolId id = new SymbolId(lang, path, qname, 0);
        nodes.add(new Node(id, NodeKind.TYPE, simple(id), simple(id),
                new SourceSpan(path, 1, 1, 30, 1), Metrics.NONE, Map.of()));
        return id;
    }

    private SymbolId method(SymbolId owner, String name, int arity, Map<String, String> attrs) {
        SymbolId id = new SymbolId(owner.lang(), owner.relPath(), owner.qualifiedName() + "." + name, arity);
        nodes.add(new Node(id, NodeKind.FUNCTION, name, name + "()",
                new SourceSpan(owner.relPath(), 2, 1, 5, 1), Metrics.NONE, attrs));
        edges.add(new Edge(owner, id, EdgeKind.CONTAINS));
        return id;
    }

    private SymbolId method(SymbolId owner, String name) {
        return method(owner, name, 0, Map.of());
    }

    private SymbolId privateMethod(SymbolId owner, String name) {
        return method(owner, name, 0, Map.of("java.private", "true"));
    }

    private void calls(SymbolId from, SymbolId to) {
        edges.add(new Edge(from, to, EdgeKind.CALLS));
    }

    private static String simple(SymbolId id) {
        String q = id.qualifiedName();
        return q.substring(q.lastIndexOf('.') + 1);
    }

    /** id -> confidence for every candidate. */
    private Map<String, String> run() {
        InMemoryCodeGraph graph = new InMemoryCodeGraph();
        graph.apply(new GraphDelta(1, List.of(), nodes, edges, List.of()));
        Map<String, String> found = new HashMap<>();
        new DeadCode(graph, CodeGraphConfig.defaults()).find(null, Set.of(NodeKind.FUNCTION, NodeKind.TYPE), 200)
                .forEach(c -> found.put(c.id(), c.confidence()));
        return found;
    }

    @Test
    void privateHelpersOfLiveCodeAreNotReported() {
        SymbolId app = type("java", "src/App.java", "App");
        SymbolId main = method(app, "main", 1, Map.of());
        SymbolId service = type("java", "src/Service.java", "Service");
        SymbolId run = method(service, "run");
        SymbolId helper = method(service, "helper");
        calls(main, run);
        calls(run, helper);
        Map<String, String> dead = run();
        assertNull(dead.get(helper.value()), "called from live code in its own file: " + dead);
        assertNull(dead.get(run.value()), dead.toString());
        assertNull(dead.get(service.value()), "a type whose member is used from outside is used: " + dead);
    }

    @Test
    void recursionAndSelfReferencesDoNotKeepCodeAlive() {
        SymbolId unused = type("java", "src/Unused.java", "Unused");
        SymbolId factory = privateMethod(unused, "create");
        SymbolId loop = method(unused, "loop");
        edges.add(new Edge(factory, unused, EdgeKind.REFERENCES)); // static Unused create()
        calls(loop, loop);                                            // recursion
        calls(factory, loop);
        Map<String, String> dead = run();
        assertEquals("high", dead.get(unused.value()), dead.toString());
        assertEquals("high", dead.get(factory.value()), dead.toString());
        assertEquals("medium", dead.get(loop.value()), "only called by dead code and itself: " + dead);
    }

    @Test
    void codeOnlyReachableFromDeadCodeIsDeadTransitively() {
        SymbolId tool = type("java", "src/Tool.java", "Tool");
        SymbolId app = type("java", "src/App.java", "App");
        SymbolId main = method(app, "main", 1, Map.of());
        calls(main, method(tool, "used"));
        SymbolId orphan = privateMethod(tool, "orphan");
        SymbolId first = method(tool, "first");
        SymbolId second = method(tool, "second");
        SymbolId shared = method(tool, "shared");
        calls(orphan, first);
        calls(first, second);
        calls(second, shared);
        calls(main, shared); // also used by live code
        Map<String, String> dead = run();
        assertEquals("high", dead.get(orphan.value()));
        assertEquals("medium", dead.get(first.value()));
        assertEquals("medium", dead.get(second.value()), "dead through a chain: " + dead);
        assertNull(dead.get(shared.value()), "one live caller keeps it alive: " + dead);
        assertNull(dead.get(tool.value()), dead.toString());
    }

    @Test
    void callsFromAnUnreferencedPublicMethodStillCount() {
        // e.g. a controller method only a framework calls: its callees must not all be reported
        SymbolId controller = type("java", "src/Controller.java", "Controller");
        SymbolId handle = method(controller, "handle");
        SymbolId service = type("java", "src/Service.java", "Service");
        SymbolId work = method(service, "work");
        calls(handle, work);
        Map<String, String> dead = run();
        assertEquals("high", dead.get(handle.value()), dead.toString());
        assertNull(dead.get(work.value()), dead.toString());
        assertNull(dead.get(service.value()), dead.toString());
    }

    @Test
    void typesUsedOnlyAsTypesAreLiveWhenTheLanguageRecordsTypeUsage() {
        SymbolId model = type("java", "src/Node.java", "Node");
        SymbolId app = type("java", "src/App.java", "App");
        SymbolId main = method(app, "main", 1, Map.of());
        edges.add(new Edge(main, model, EdgeKind.REFERENCES));
        SymbolId kotlin = type("kotlin", "src/Dto.kt", "Dto");
        Map<String, String> dead = run();
        assertNull(dead.get(model.value()), dead.toString());
        assertEquals("low", dead.get(kotlin.value()), "type usage is not indexed for Kotlin: " + dead);
    }

    @Test
    void overridesOfLibraryTypesAreLowConfidence() {
        // e.g. paintComponent of a Swing subclass: Swing calls it, the graph cannot see that
        SymbolId panel = type("java", "src/Panel.java", "Panel");
        SymbolId paint = method(panel, "paintComponent", 1, Map.of("java.override", "true"));
        SymbolId helper = method(panel, "unused", 0, Map.of("java.override", "false"));
        SymbolId app = type("java", "src/App.java", "App");
        edges.add(new Edge(method(app, "main", 1, Map.of()), panel, EdgeKind.REFERENCES));
        Map<String, String> dead = run();
        assertEquals("low", dead.get(paint.value()), dead.toString());
        assertEquals("high", dead.get(helper.value()), dead.toString());
    }

    @Test
    void methodsOfAnonymousClassesAreLowConfidence() {
        // new DefaultHandler() { void startElement(...) } inside parse(): the parser calls startElement
        SymbolId mappings = type("java", "src/Mappings.java", "Mappings");
        SymbolId parse = method(mappings, "parse");
        SymbolId app = type("java", "src/App.java", "App");
        calls(method(app, "main", 1, Map.of()), parse);
        SymbolId callback = new SymbolId("java", "src/Mappings.java", "Mappings.parse.startElement", 4);
        nodes.add(new Node(callback, NodeKind.FUNCTION, "startElement", "startElement()",
                new SourceSpan("src/Mappings.java", 3, 1, 4, 1), Metrics.NONE, Map.of()));
        edges.add(new Edge(parse, callback, EdgeKind.CONTAINS));
        Map<String, String> dead = run();
        assertEquals("low", dead.get(callback.value()), dead.toString());
    }

    @Test
    void methodsOfTypesWithExternalSupertypesAreMediumConfidence() {
        // class Source implements javax.sql.DataSource { getConnection() } — the JDK interface is not indexed
        SymbolId source = new SymbolId("java", "src/Source.java", "Source", 0);
        nodes.add(new Node(source, NodeKind.TYPE, "Source", "Source", new SourceSpan("src/Source.java", 1, 1, 9, 1),
                Metrics.NONE, Map.of("java.parents", "DataSource")));
        SymbolId implemented = method(source, "getConnection");
        SymbolId helper = method(source, "helper", 0, Map.of("java.private", "true"));
        SymbolId plain = type("java", "src/Plain.java", "Plain");
        SymbolId unused = method(plain, "unused");
        SymbolId app = type("java", "src/App.java", "App");
        SymbolId main = method(app, "main", 1, Map.of());
        edges.add(new Edge(main, source, EdgeKind.REFERENCES));
        edges.add(new Edge(main, plain, EdgeKind.REFERENCES));
        Map<String, String> dead = run();
        assertEquals("medium", dead.get(implemented.value()), dead.toString());
        assertEquals("high", dead.get(helper.value()), "a private method cannot implement DataSource: " + dead);
        assertEquals("high", dead.get(unused.value()), dead.toString());
    }

    @Test
    void enumConstructorsAreCalledByTheirConstants() {
        SymbolId mode = new SymbolId("java", "src/Mode.java", "Mode", 0);
        nodes.add(new Node(mode, NodeKind.TYPE, "Mode", "Mode", new SourceSpan("src/Mode.java", 1, 1, 5, 1),
                Metrics.NONE, Map.of("java.enum", "true")));
        SymbolId constructor = method(mode, "Mode", 1, Map.of("java.constructor", "true", "java.private", "false"));
        SymbolId app = type("java", "src/App.java", "App");
        edges.add(new Edge(method(app, "main", 1, Map.of()), mode, EdgeKind.REFERENCES));
        Map<String, String> dead = run();
        assertNull(dead.get(constructor.value()), dead.toString());
    }

    @Test
    void privateNoArgumentConstructorsAreInstantiationGuards() {
        SymbolId util = type("java", "src/Util.java", "Util");
        SymbolId guard = method(util, "Util", 0, Map.of("java.constructor", "true", "java.private", "true"));
        SymbolId unusedConstructor = method(util, "Util", 1, Map.of("java.constructor", "true", "java.private", "false"));
        SymbolId app = type("java", "src/App.java", "App");
        calls(method(app, "main", 1, Map.of()), method(util, "helper"));
        Map<String, String> dead = run();
        assertFalse(dead.containsKey(guard.value()), dead.toString());
        assertEquals("high", dead.get(unusedConstructor.value()), dead.toString());
    }

    @Test
    void javascriptEventHandlerPropertiesAreNotReportedAndOtherStoredFunctionsAreLow() {
        // el.onclick = () => ...; el.onNodeClick = ...; api = {render: function() {...}} inside setup()
        SymbolId ui = type("js", "ui.js", "Ui");
        SymbolId setup = method(ui, "setup");
        SymbolId onclick = method(setup, "onclick", 0, Map.of("ecma.assignedTo", "onclick"));
        SymbolId onNodeClick = method(setup, "onNodeClick", 1, Map.of("ecma.assignedTo", "onNodeClick"));
        SymbolId once = method(setup, "once", 0, Map.of("ecma.assignedTo", "once"));
        SymbolId render = method(setup, "render", 0, Map.of("ecma.assignedTo", "render"));
        SymbolId nested = method(setup, "step");
        Map<String, String> dead = run();
        assertFalse(dead.containsKey(onclick.value()), dead.toString());
        assertFalse(dead.containsKey(onNodeClick.value()), dead.toString());
        assertEquals("low", dead.get(once.value()), dead.toString());
        assertEquals("low", dead.get(render.value()), dead.toString());
        assertEquals("low", dead.get(nested.value()), dead.toString());
    }
}
