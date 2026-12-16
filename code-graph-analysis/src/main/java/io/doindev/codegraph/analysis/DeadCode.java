package io.doindev.codegraph.analysis;

import io.doindev.codegraph.config.CodeGraphConfig;
import io.doindev.codegraph.model.Direction;
import io.doindev.codegraph.model.Edge;
import io.doindev.codegraph.model.EdgeKind;
import io.doindev.codegraph.model.Node;
import io.doindev.codegraph.model.NodeId;
import io.doindev.codegraph.model.NodeKind;
import io.doindev.codegraph.model.SymbolId;
import io.doindev.codegraph.query.GraphQuery;
import io.doindev.codegraph.util.Globs;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static dead-code candidates. Reflection, DI and serialization references are invisible to a
 * static graph, so every result carries a confidence tier and the response carries explicit
 * caveats — low confidence is never presented as fact.
 *
 * <ul>
 *   <li><strong>Unreferenced</strong> — no inbound CALLS/REFERENCES/EXTENDS/IMPLEMENTS/IMPORTS edge
 *       from outside the symbol. A symbol's references to itself (recursion) or from its own members
 *       do not count, and a type counts as used when one of its members is used from outside it.</li>
 *   <li><strong>Referenced only by dead code</strong> — every reference comes from an unreferenced
 *       private method, or from code already found dead this way, transitively (the helpers of an
 *       unused private method are dead too). Reported as medium confidence. Unreferenced public code is
 *       not followed: a framework or reflection may call it, and its callees would all look dead.</li>
 * </ul>
 *
 * <p><strong>Hierarchy awareness.</strong> A method with no direct caller is often still reached
 * through dynamic dispatch. So for functions the detector inspects the type hierarchy
 * (EXTENDS/IMPLEMENTS): a method that overrides a supertype method which itself has callers is
 * <em>excluded</em> (it is invoked polymorphically); a method that otherwise participates in an
 * override/implements relationship (overrides an uncalled base, or is a base/interface method
 * with implementations) is <em>downgraded</em> to low confidence rather than reported as a firm
 * hit. Low-confidence candidates are treated as live callers, so they never make other code dead.
 *
 * <p><strong>JavaScript/TypeScript.</strong> A function passed or stored as a value is referenced, not called;
 * the analyzer records that. A function expression stored in an event-handler property ({@code el.onclick = ...},
 * {@code {onClick: ...}}) is called by the runtime and never reported; one stored in another property is low.
 */
public final class DeadCode {

    /** Names that are externally invoked entry points regardless of graph edges. */
    private static final Set<String> ENTRY_NAMES = Set.of("main", "__main__", "__init__", "index", "handler");

    /** Event-handler property names ({@code onclick}, {@code onNodeClick}); not {@code once}. */
    private static final java.util.regex.Pattern EVENT_HANDLER = java.util.regex.Pattern.compile("on([a-z]{4,}|[A-Z]\\w*)");

    /** Type-hierarchy edge kinds used to reason about dynamic dispatch. */
    private static final Set<EdgeKind> HIERARCHY_KINDS = Set.of(EdgeKind.EXTENDS, EdgeKind.IMPLEMENTS);

    /**
     * Languages whose analyzer records type usage (fields, parameters, generics, static receivers) as
     * REFERENCES. Elsewhere a type used only in signatures has no inbound edge, so an unreferenced type
     * is reported at low confidence.
     */
    private static final Set<String> TYPE_USAGE_LANGUAGES = Set.of("java");

    private static final Set<NodeKind> SYMBOL_KINDS = Set.of(NodeKind.FUNCTION, NodeKind.TYPE, NodeKind.VARIABLE);

    /** How deep nested members are followed when deciding whether a type is used. */
    private static final int MEMBER_DEPTH = 4;

    private static final float CONFIDENT = 0.8f;

    public record Candidate(String id, String kind, String confidence, String reason) {
    }

    public static final List<String> CAVEATS = List.of(
            "reflection/DI/serialization references are not modeled",
            "framework entry points may appear unreferenced; tune deadCode.entryPoints",
            "public API of a library is reported low-confidence (external consumers invisible)",
            "override/interface methods reached via dynamic dispatch are excluded or lowered");

    /** Whether a method participates in dynamic dispatch, and how confidently that makes it live. */
    private enum Poly { REACHABLE_OVERRIDE, HIERARCHY, EXTERNAL_SUPERTYPE, NONE }

    /** Declared supertype names an analyzer records on a type node, tab separated ("?" when too many to list). */
    private static final List<String> PARENT_ATTRS = List.of("java.parents", "nominal.parents", "dynamic.parents");

    private final GraphQuery graph;
    private final CodeGraphConfig config;

    public DeadCode(GraphQuery graph, CodeGraphConfig config) {
        this.graph = graph;
        this.config = config.withDefaults();
    }

    public List<Candidate> find(String scopeGlob, Set<NodeKind> kinds, int limit) {
        Set<NodeKind> effective = kinds == null || kinds.isEmpty() ? SYMBOL_KINDS : kinds;
        // Liveness is decided over the whole graph (a caller outside the scope still keeps code alive);
        // only the report is narrowed to the requested kinds and scope.
        Map<String, Candidate> found = new LinkedHashMap<>();
        // Callers whose references don't count: unreferenced private methods (nothing outside their type can call
        // them), then whatever only they use. An unreferenced public method is not one: a framework may call it.
        Set<String> dead = new java.util.HashSet<>();
        Map<String, Set<NodeId>> referenced = new LinkedHashMap<>(); // id -> outside sources, for propagation
        Map<String, Node> nodes = new HashMap<>();
        for (Node node : graph.allNodes(SYMBOL_KINDS)) {
            String relPath = node.relPath();
            if (relPath == null || Globs.matchesAny(config.deadCode().exclude(), relPath)
                    || Globs.matchesAny(config.tests().globs(), relPath)) {
                continue; // excluded and test code is never reported and always counts as a live caller
            }
            boolean entryPoint = Globs.matchesAny(config.deadCode().entryPoints(), relPath)
                    || ENTRY_NAMES.contains(node.name());
            if (entryPoint) {
                continue;
            }
            Set<NodeId> sources = outsideSources(node);
            if (!sources.isEmpty()) {
                if (node.kind() != NodeKind.VARIABLE) {
                    referenced.put(node.id().value(), sources);
                    nodes.put(node.id().value(), node);
                }
                continue;
            }
            Candidate candidate = unreferenced(node);
            if (candidate != null) {
                found.put(node.id().value(), candidate);
                if (candidate.confidence().equals("high") && "true".equals(node.attrs().get("java.private"))) {
                    dead.add(node.id().value());
                }
            }
        }
        // Code referenced only by dead code is dead too; repeat until nothing changes.
        for (boolean changed = true; changed; ) {
            changed = false;
            for (var it = referenced.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                if (entry.getValue().stream().allMatch(source -> dead.contains(source.value()))) {
                    Node node = nodes.get(entry.getKey());
                    String example = entry.getValue().iterator().next().value();
                    found.put(entry.getKey(), new Candidate(entry.getKey(), kindName(node), "medium",
                            "referenced only by unreferenced code (" + entry.getValue().size() + " site(s), e.g. "
                                    + example + ")"));
                    dead.add(entry.getKey());
                    it.remove();
                    changed = true;
                }
            }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Candidate candidate : found.values()) {
            Node node = nodes.containsKey(candidate.id()) ? nodes.get(candidate.id())
                    : graph.node(NodeId.parse(candidate.id())).orElse(null);
            if (node != null && effective.contains(node.kind())
                    && (scopeGlob == null || Globs.matches(scopeGlob, node.relPath()))) {
                candidates.add(candidate);
            }
        }
        candidates.sort(Comparator.comparingInt(c -> switch (c.confidence()) {
            case "high" -> 0;
            case "medium" -> 1;
            default -> 2;
        }));
        return candidates.size() > limit ? List.copyOf(candidates.subList(0, limit)) : candidates;
    }

    /** The tier for a symbol nothing outside it refers to, or null when it is not a candidate at all. */
    private Candidate unreferenced(Node node) {
        String id = node.id().value();
        String kind = kindName(node);
        return switch (node.kind()) {
            case VARIABLE -> new Candidate(id, kind, "low", "no inbound references; field reads/writes are not yet modeled");
            case FUNCTION -> {
                if (instantiationGuard(node) || enumConstructor(node)) {
                    yield null; // a private no-argument guard, or called by the enum's constants
                }
                Poly poly = polymorphism(node);
                if (poly == Poly.REACHABLE_OVERRIDE) {
                    yield null; // overrides a called supertype method — reached via dynamic dispatch
                }
                if (poly == Poly.HIERARCHY) {
                    yield new Candidate(id, kind, "low", "no direct calls, but overrides or is overridden in a type hierarchy; "
                            + "may be invoked via dynamic dispatch");
                }
                String property = node.attrs().get("ecma.assignedTo");
                if (property != null && EVENT_HANDLER.matcher(property).matches()) {
                    yield null; // el.onclick = ... / {onClick: ...}: the browser or UI framework calls it
                }
                if (property != null) {
                    yield new Candidate(id, kind, "low", "no direct calls, but stored in property '" + property
                            + "'; may be called through it");
                }
                if (insideFunction(node)) {
                    // an anonymous class has no type node: its methods sit directly in the enclosing function
                    yield new Candidate(id, kind, "low", node.id() instanceof SymbolId sym && sym.lang().equals("java")
                            ? "no direct calls, but declared in an anonymous class or closure; "
                                    + "called through the type it implements or the callback it is passed as"
                            : "no direct calls, but declared inside another function; may be called through a value "
                                    + "it is passed or stored as");
                }
                if (poly == Poly.EXTERNAL_SUPERTYPE && implementable(node)) {
                    yield new Candidate(id, kind, "medium", "no direct calls; may implement a method of "
                            + externalSupertypes(ownerType(node)) + ", which is outside the indexed code");
                }
                if ("true".equals(node.attrs().get("java.override"))) {
                    yield new Candidate(id, kind, "low", "no direct calls, but @Override of a supertype outside the indexed "
                            + "code; that library or framework may call it");
                }
                yield new Candidate(id, kind, "high", "0 inbound calls/references; not an entry point; not a test");
            }
            default -> node.id() instanceof SymbolId sym && !TYPE_USAGE_LANGUAGES.contains(sym.lang())
                    ? new Candidate(id, kind, "low", "no calls to its members; type usage in signatures is not indexed for "
                            + sym.lang())
                    : new Candidate(id, kind, "high", "0 inbound calls/references; not an entry point; not a test");
        };
    }

    /**
     * Sources of inbound references from outside {@code node}: its own references (recursion) and those
     * from its members are dropped. For a type, references into its members from outside count too.
     */
    private Set<NodeId> outsideSources(Node node) {
        Set<NodeId> sources = new LinkedHashSet<>();
        collectSources(node, node, sources, node.kind() == NodeKind.TYPE ? MEMBER_DEPTH : 0);
        return sources;
    }

    private void collectSources(Node target, Node owner, Set<NodeId> into, int depth) {
        for (Edge edge : graph.edges(target.id(), Direction.IN, BlastScore.IMPACT_KINDS)) {
            if (!within(edge.from(), owner)) {
                into.add(edge.from());
            }
        }
        if (depth <= 0) {
            return;
        }
        for (Edge edge : graph.edges(target.id(), Direction.OUT, Set.of(EdgeKind.CONTAINS))) {
            Node member = graph.node(edge.to()).orElse(null);
            if (member != null && SYMBOL_KINDS.contains(member.kind())) {
                collectSources(member, owner, into, depth - 1);
            }
        }
    }

    /** Whether {@code source} is {@code owner} itself or declared inside it. */
    private static boolean within(NodeId source, Node owner) {
        if (source.equals(owner.id())) {
            return true;
        }
        return source instanceof SymbolId from && owner.id() instanceof SymbolId self
                && from.relPath().equals(self.relPath())
                && from.qualifiedName().startsWith(self.qualifiedName() + ".");
    }

    private boolean insideFunction(Node node) {
        for (Edge edge : graph.edges(node.id(), Direction.IN, Set.of(EdgeKind.CONTAINS))) {
            Node parent = graph.node(edge.from()).orElse(null);
            if (parent != null && parent.kind() == NodeKind.FUNCTION) {
                return true;
            }
        }
        return false;
    }

    private boolean enumConstructor(Node node) {
        if (!"true".equals(node.attrs().get("java.constructor"))) {
            return false;
        }
        Node owner = ownerType(node);
        return owner != null && "true".equals(owner.attrs().get("java.enum"));
    }

    private static boolean instantiationGuard(Node node) {
        var attrs = node.attrs();
        return "true".equals(attrs.get("java.constructor")) && "true".equals(attrs.get("java.private"))
                && node.id() instanceof SymbolId sym && sym.arity() == 0;
    }

    /**
     * Classify a caller-less method by its place in the type hierarchy:
     * <ul>
     *   <li>{@code REACHABLE_OVERRIDE} — it overrides a supertype method that has callers, so a
     *       call through the base type dispatches here; treat as live.</li>
     *   <li>{@code HIERARCHY} — it overrides an uncalled base, or it is itself a base/interface
     *       method with implementations; dynamic dispatch is plausible, so lower confidence.</li>
     *   <li>{@code NONE} — no override relationship; a firm candidate.</li>
     * </ul>
     */
    private Poly polymorphism(Node method) {
        if (!(method.id() instanceof SymbolId sym)) {
            return Poly.NONE;
        }
        Node owner = ownerType(method);
        if (owner == null) {
            return Poly.NONE;
        }
        String name = method.name();
        int arity = sym.arity();
        boolean hierarchy = false;

        // any transitive supertype/interface this method may override
        for (Node superType : relatedTypes(owner, Direction.OUT)) {
            Node base = memberMethod(superType, name, arity);
            if (base != null) {
                hierarchy = true;
                if (!graph.edges(base.id(), Direction.IN, BlastScore.IMPACT_KINDS).isEmpty()) {
                    return Poly.REACHABLE_OVERRIDE; // a called base → the override is reached via dispatch
                }
            }
        }
        // any transitive subtype overrides this (i.e. this is a base/interface method with impls)
        for (Node subType : relatedTypes(owner, Direction.IN)) {
            if (memberMethod(subType, name, arity) != null) {
                hierarchy = true;
                break;
            }
        }
        if (hierarchy) {
            return Poly.HIERARCHY;
        }
        // a supertype outside the indexed code (a JDK or library interface) may declare it
        if (externalSupertype(owner)) {
            return Poly.EXTERNAL_SUPERTYPE;
        }
        for (Node superType : relatedTypes(owner, Direction.OUT)) {
            if (externalSupertype(superType)) {
                return Poly.EXTERNAL_SUPERTYPE;
            }
        }
        return Poly.NONE;
    }

    /** Private, static and constructor declarations cannot implement a supertype's method. */
    private static boolean implementable(Node method) {
        var attrs = method.attrs();
        return !"true".equals(attrs.get("java.private")) && !"true".equals(attrs.get("java.static"))
                && !"true".equals(attrs.get("java.constructor"));
    }

    /** The declared supertype names of {@code type} (and its indexed supertypes) that are not indexed, for the reason text. */
    private String externalSupertypes(Node type) {
        Set<String> names = new java.util.TreeSet<>();
        List<Node> types = new ArrayList<>();
        if (type != null) {
            types.add(type);
            types.addAll(relatedTypes(type, Direction.OUT));
        }
        for (Node current : types) {
            Set<String> resolved = new java.util.HashSet<>();
            for (Edge edge : graph.edges(current.id(), Direction.OUT, HIERARCHY_KINDS)) {
                graph.node(edge.to()).ifPresent(n -> resolved.add(n.name()));
            }
            for (String key : PARENT_ATTRS) {
                for (String parent : current.attrs().getOrDefault(key, "").split("\t")) {
                    String simple = parent.replaceAll("<.*", "").trim();
                    simple = simple.substring(simple.lastIndexOf('.') + 1);
                    if (!simple.isEmpty() && !simple.equals("?") && !resolved.contains(simple)) {
                        names.add(simple);
                    }
                }
            }
        }
        return names.isEmpty() ? "a supertype" : String.join(", ", names);
    }

    /** Whether {@code type} declares more supertypes than resolve to indexed types. */
    private boolean externalSupertype(Node type) {
        int declared = 0;
        for (String key : PARENT_ATTRS) {
            String parents = type.attrs().get(key);
            if (parents == null || parents.isBlank()) {
                continue;
            }
            if (parents.equals("?")) {
                return true;
            }
            declared = Math.max(declared, (int) java.util.Arrays.stream(parents.split("\t")).filter(p -> !p.isBlank()).count());
        }
        return declared > graph.edges(type.id(), Direction.OUT, HIERARCHY_KINDS).size();
    }

    /**
     * Transitive closure of a type's supertypes ({@link Direction#OUT}) or subtypes
     * ({@link Direction#IN}) over confident EXTENDS/IMPLEMENTS edges. Bounded so a pathological
     * hierarchy can't run away.
     */
    private List<Node> relatedTypes(Node start, Direction direction) {
        List<Node> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<Node> queue = new java.util.ArrayDeque<>();
        seen.add(start.id().value());
        queue.add(start);
        while (!queue.isEmpty() && result.size() < 256) {
            Node current = queue.poll();
            for (Edge edge : graph.edges(current.id(), direction, HIERARCHY_KINDS)) {
                if (edge.confidence() < CONFIDENT) {
                    continue;
                }
                io.doindev.codegraph.model.NodeId nextId =
                        direction == Direction.OUT ? edge.to() : edge.from();
                if (!seen.add(nextId.value())) {
                    continue;
                }
                Node next = graph.node(nextId).orElse(null);
                if (next != null && next.kind() == NodeKind.TYPE) {
                    result.add(next);
                    queue.add(next);
                }
            }
        }
        return result;
    }

    /** The TYPE that directly contains {@code method}, or {@code null}. */
    private Node ownerType(Node method) {
        for (Edge edge : graph.edges(method.id(), Direction.IN, Set.of(EdgeKind.CONTAINS))) {
            Node parent = graph.node(edge.from()).orElse(null);
            if (parent != null && parent.kind() == NodeKind.TYPE) {
                return parent;
            }
        }
        return null;
    }

    /** A method member of {@code type} with the given simple name and arity, or {@code null}. */
    private Node memberMethod(Node type, String name, int arity) {
        if (type == null || type.kind() != NodeKind.TYPE) {
            return null;
        }
        for (Edge edge : graph.edges(type.id(), Direction.OUT, Set.of(EdgeKind.CONTAINS))) {
            Node member = graph.node(edge.to()).orElse(null);
            if (member != null && member.kind() == NodeKind.FUNCTION && member.name().equals(name)
                    && member.id() instanceof SymbolId s && s.arity() == arity) {
                return member;
            }
        }
        return null;
    }

    private static String kindName(Node node) {
        return node.kind().name().toLowerCase();
    }
}
