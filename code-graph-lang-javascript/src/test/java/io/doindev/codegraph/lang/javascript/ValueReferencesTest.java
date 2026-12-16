package io.doindev.codegraph.lang.javascript;

import io.doindev.codegraph.model.*;
import io.doindev.codegraph.parse.*;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Functions and classes used as values (callbacks, handlers, exports through objects) are references. */
class ValueReferencesTest {
    private static FileFragment js(String path, String source) {
        return new JavaScriptAnalyzer().extract(new SourceFile(path, "js", source));
    }

    private static List<Edge> resolve(FileFragment input, FileFragment... other) {
        var files = new ArrayList<>(List.of(other));
        files.add(input);
        return NameResolver.resolve(input, SymbolTable.of(files), new ArrayList<>());
    }

    /** "from->to" for each REFERENCES edge, by qualified name; the file itself shows as its path. */
    private static Set<String> references(List<Edge> edges) {
        return edges.stream().filter(e -> e.kind() == EdgeKind.REFERENCES)
                .map(e -> name(e.from()) + "->" + name(e.to())).collect(Collectors.toSet());
    }

    private static String name(NodeId id) {
        return id instanceof SymbolId s ? s.qualifiedName() : id.value();
    }

    @Test
    void callbacksAndHandlersPassedAsArgumentsAreReferences() {
        var file = js("app.js", """
                function zoomIn() {}
                function handleNodeClick(node) {}
                function save() {}
                function init() {
                  document.getElementById('z').addEventListener('click', zoomIn);
                  graph.onNodeClick(handleNodeClick);
                  const bound = save.bind(null);
                }
                """);
        assertEquals(Set.of("init->zoomIn", "init->handleNodeClick", "init->save"), references(resolve(file)));
    }

    @Test
    void valuesStoredInObjectsArraysAndReturnsAreReferences() {
        var file = js("lib.js", """
                function icons() {}
                class Settings {}
                function fallback() {}
                function first() {}
                Object.assign(window, {Settings, rootIcons: icons});
                function pick(custom) { return custom || fallback; }
                function all() { return [first]; }
                """);
        assertEquals(Set.of("file:lib.js->Settings", "file:lib.js->icons", "pick->fallback", "all->first"),
                references(resolve(file)));
    }

    @Test
    void ordinaryVariablesMethodsAndOtherFilesNamesAreNotReferences() {
        var file = js("main.js", """
                class Box { open() {} }
                function run(data) {
                  const open = 1;
                  helper(data, open);
                  return elsewhere;
                }
                """);
        // 'open' is a method name, 'data' a parameter, 'elsewhere' is declared only in another file: no edges
        var other = js("other.js", "function elsewhere() {}");
        assertEquals(Set.of(), references(resolve(file, other)));
    }

    @Test
    void importedFunctionsPassedAsValuesResolveThroughTheirBinding() {
        var target = js("handlers.js", "export function onSave() {}");
        var input = js("main.js", "import {onSave} from './handlers.js'; function wire(b){ b.addEventListener('click', onSave); }");
        var edges = resolve(input, target);
        var reference = edges.stream().filter(e -> e.kind() == EdgeKind.REFERENCES).toList();
        assertEquals(1, reference.size(), edges.toString());
        assertEquals("handlers.js", ((SymbolId) reference.getFirst().to()).relPath());
        assertEquals("module-binding", reference.getFirst().attrs().get("resolution"));
    }

    @Test
    void newExpressionAlsoReachesTheClassConstructor() {
        var settings = js("settings.js", "class RootSettings { constructor(options) {} }");
        var app = js("app.js", "const s = new RootSettings({});");
        var targets = resolve(app, settings).stream().filter(e -> e.kind() == EdgeKind.CALLS)
                .map(e -> name(e.to())).collect(Collectors.toSet());
        assertEquals(Set.of("RootSettings", "RootSettings.constructor"), targets);
    }

    @Test
    void functionsStoredInPropertiesAreMarked() {
        var file = js("ui.js", """
                function setup(el) {
                  el.onclick = () => {};
                  const api = {render: function() {}};
                }
                """);
        Map<String, String> stored = file.declarations().stream()
                .filter(n -> n.attrs().containsKey("ecma.assignedTo"))
                .collect(Collectors.toMap(n -> n.name(), n -> n.attrs().get("ecma.assignedTo")));
        assertEquals(Map.of("onclick", "onclick", "render", "render"), stored);
    }
}
