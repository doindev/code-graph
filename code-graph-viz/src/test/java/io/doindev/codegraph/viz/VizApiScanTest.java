package io.doindev.codegraph.viz;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.doindev.codegraph.config.CodeGraphConfig;
import io.doindev.codegraph.graph.InMemoryCodeGraph;
import io.doindev.codegraph.model.Direction;
import io.doindev.codegraph.model.Edge;
import io.doindev.codegraph.model.EdgeKind;
import io.doindev.codegraph.model.FileId;
import io.doindev.codegraph.model.Metrics;
import io.doindev.codegraph.model.Node;
import io.doindev.codegraph.model.NodeId;
import io.doindev.codegraph.model.NodeKind;
import io.doindev.codegraph.model.SourceSpan;
import io.doindev.codegraph.model.SymbolId;
import io.doindev.codegraph.query.ClosureResult;
import io.doindev.codegraph.query.GraphQuery;
import io.doindev.codegraph.query.IndexStatus;
import io.doindev.codegraph.store.GraphDelta;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The views built from sequential scans must match the per-node lookups they replace. */
class VizApiScanTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> MODULES = List.of("api", "core", "store");
    private static final int SYMBOLS_PER_FILE = 12;
    /** Above the file and module-pair counts, below the symbol count: forces the lookup fallbacks. */
    private static final int SMALL_LIMIT = 20;

    @Test
    void sequentialViewsMatchPerNodeLookups() throws Exception {
        InMemoryCodeGraph graph = graph();
        VizApi sequential = new VizApi(new VizControl.VizProject("demo", graph, CodeGraphConfig.defaults()));
        VizApi lookups = new VizApi(new VizControl.VizProject("demo", new Limited(graph, SMALL_LIMIT), CodeGraphConfig.defaults()));

        assertSame(sequential.overview(), lookups.overview(), "overview");
        for (String module : MODULES) assertSame(sequential.module(module), lookups.module(module), "module " + module);
        int checked = 0;
        for (int cap : List.of(5, 30, 1000)) {
            for (float minConfidence : List.of(0f, 0.8f)) {
                for (String lang : new String[] {null, "java", "python"}) {
                    for (String module : new String[] {null, "core"}) {
                        String sequentialGalaxy = sequential.galaxy(cap, lang, module, minConfidence);
                        assertSame(sequentialGalaxy, lookups.galaxy(cap, lang, module, minConfidence),
                                "galaxy cap=" + cap + " minConfidence=" + minConfidence + " lang=" + lang + " module=" + module);
                        if (JSON.readTree(sequentialGalaxy).get("links").size() > 0) checked++;
                    }
                }
            }
        }
        assertTrue(checked > 10, "the comparison must cover galaxies with links");
    }

    /** Same nodes in the same order, and the same links in any order (link order never affects the view). */
    private static void assertSame(String expected, String actual, String view) throws Exception {
        JsonNode left = JSON.readTree(expected);
        JsonNode right = JSON.readTree(actual);
        assertEquals(left.get("truncated"), right.get("truncated"), view);
        assertEquals(sorted(left.get("nodes")), sorted(right.get("nodes")), view + " nodes");
        assertEquals(sorted(left.get("links")), sorted(right.get("links")), view + " links");
        if (!view.startsWith("module")) assertEquals(left.get("nodes"), right.get("nodes"), view + " node order");
    }

    private static List<String> sorted(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.toString()));
        values.sort(Comparator.naturalOrder());
        return values;
    }

    private static InMemoryCodeGraph graph() {
        List<Node> nodes = new ArrayList<>();
        List<SymbolId> symbols = new ArrayList<>();
        for (String module : MODULES) {
            for (String file : List.of("A", "B")) {
                String lang = file.equals("A") ? "java" : "python";
                String path = module + "/" + file + (lang.equals("java") ? ".java" : ".py");
                nodes.add(new Node(new FileId(path), NodeKind.FILE, file, path, new SourceSpan(path, 1, 1, 90, 1),
                        new Metrics(90, 0, 0, 0, 0, 0, Float.NaN), Map.of()));
                for (int i = 0; i < SYMBOLS_PER_FILE; i++) {
                    SymbolId id = new SymbolId(lang, path, file + ".m" + i, 0);
                    symbols.add(id);
                    nodes.add(new Node(id, i % 4 == 0 ? NodeKind.TYPE : NodeKind.FUNCTION, "m" + i, "m" + i + "()",
                            new SourceSpan(path, i + 2, 1, i + 3, 1), Metrics.NONE, Map.of()));
                }
            }
        }
        List<Edge> edges = new ArrayList<>();
        EdgeKind[] kinds = {EdgeKind.CALLS, EdgeKind.REFERENCES, EdgeKind.IMPORTS, EdgeKind.EXTENDS, EdgeKind.CONTAINS};
        for (int i = 0; i < symbols.size() * 4; i++) {
            SymbolId from = symbols.get((i * 7) % symbols.size());
            SymbolId to = symbols.get((i * 13 + i / 5) % symbols.size());
            if (from.equals(to)) continue;
            edges.add(new Edge(from, to, kinds[i % kinds.length], i % 3 == 0 ? 0.5f : 1f, Map.of()));
        }
        InMemoryCodeGraph graph = new InMemoryCodeGraph();
        graph.apply(new GraphDelta(1, List.of(), nodes, edges, List.of()));
        return graph;
    }

    /** Delegates to a graph but reports a small materialization limit, like a large paged project. */
    private record Limited(GraphQuery graph, int limit) implements GraphQuery {
        @Override public int materializationLimit() { return limit; }
        @Override public void scanNodes(Set<NodeKind> kinds, Consumer<Node> visitor) { graph.scanNodes(kinds, visitor); }
        @Override public Optional<Node> node(NodeId id) { return graph.node(id); }
        @Override public List<Node> findSymbols(String pattern, Set<NodeKind> kinds, String lang, int max) { return graph.findSymbols(pattern, kinds, lang, max); }
        @Override public List<Edge> edges(NodeId id, Direction direction, Set<EdgeKind> kinds) { return graph.edges(id, direction, kinds); }
        @Override public void scanEdges(NodeId id, Direction direction, Set<EdgeKind> kinds, Consumer<Edge> visitor) { graph.scanEdges(id, direction, kinds, visitor); }
        @Override public ClosureResult closure(NodeId start, Direction direction, Set<EdgeKind> kinds, int maxDepth, int nodeLimit, float minConfidence) {
            return graph.closure(start, direction, kinds, maxDepth, nodeLimit, minConfidence);
        }
        @Override public List<Node> allNodes(Set<NodeKind> kinds) { return graph.allNodes(kinds); }
        @Override public IndexStatus status() { return graph.status(); }
    }
}
