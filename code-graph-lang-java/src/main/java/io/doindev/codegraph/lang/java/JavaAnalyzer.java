package io.doindev.codegraph.lang.java;

import io.doindev.codegraph.parse.RefKind;
import io.doindev.codegraph.parse.Src;
import io.doindev.codegraph.parse.TreeWalkAnalyzer;
import org.treesitter.TSLanguage;
import org.treesitter.TSNode;
import org.treesitter.TreeSitterJava;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Java extraction over tree-sitter-java. Qualified names include the declared package. */
public final class JavaAnalyzer extends TreeWalkAnalyzer {

    @Override
    protected io.doindev.codegraph.parse.SemanticHints semanticHints(TSNode root, Src src) {
        return new JavaSemanticHints(root, src, packagePrefix(root, src), importsOf(root, src));
    }

    @Override
    public String languageId() {
        return "java";
    }

    @Override
    public Set<String> fileExtensions() {
        return Set.of("java");
    }

    @Override
    protected TSLanguage newLanguage() {
        return new TreeSitterJava();
    }

    @Override
    protected Set<String> typeDeclarationTypes() {
        return Set.of("class_declaration", "interface_declaration", "enum_declaration",
                "record_declaration", "annotation_type_declaration");
    }

    @Override
    protected Set<String> functionDeclarationTypes() {
        return Set.of("method_declaration", "constructor_declaration");
    }

    @Override
    protected Set<String> callTypes() {
        return Set.of("method_invocation", "object_creation_expression", "method_reference", "explicit_constructor_invocation");
    }

    @Override
    protected Set<String> fieldDeclarationTypes() {
        return Set.of("field_declaration");
    }

    @Override
    protected Set<String> branchTypes() {
        return Set.of("if_statement", "for_statement", "enhanced_for_statement", "while_statement",
                "do_statement", "catch_clause", "conditional_expression", "switch_label");
    }

    @Override
    protected CallSite callOf(TSNode call, Src src) {
        if (call.getType().equals("method_reference")) {
            // Foo::bar, this::bar, Foo::new: arity -1 (unknown) — every overload of the name is a candidate
            String text = src.text(call);
            int separator = text.lastIndexOf("::");
            if (separator < 0) {
                return null;
            }
            String receiver = text.substring(0, separator).trim();
            String name = text.substring(separator + 2).trim().replaceFirst("^<[^>]*>\\s*", "");
            if (name.equals("new")) {
                String type = receiver.replaceAll("<.*", "");
                name = type.substring(type.lastIndexOf('.') + 1);
            }
            return name.isEmpty() ? null : new CallSite(name, receiver, -1);
        }
        TSNode args = call.getChildByFieldName("arguments");
        int arity = args == null || args.isNull() ? 0 : args.getNamedChildCount();
        if (call.getType().equals("explicit_constructor_invocation")) {
            // this(...) or super(...): the resolver picks the constructor from the type and the arguments
            TSNode keyword = call.getChildByFieldName("constructor");
            return keyword == null || keyword.isNull() ? null : new CallSite(src.text(keyword), null, arity);
        }
        if (call.getType().equals("object_creation_expression")) {
            TSNode type = call.getChildByFieldName("type");
            if (type == null || type.isNull()) {
                return null;
            }
            String name = src.text(type);
            int generic = name.indexOf('<');
            if (generic > 0) {
                name = name.substring(0, generic);
            }
            int lastDot = name.lastIndexOf('.');
            return new CallSite(lastDot >= 0 ? name.substring(lastDot + 1) : name, null, arity);
        }
        TSNode name = call.getChildByFieldName("name");
        if (name == null || name.isNull()) {
            return null;
        }
        TSNode receiver = call.getChildByFieldName("object");
        String receiverHint = receiver == null || receiver.isNull() ? null : src.text(receiver);
        return new CallSite(src.text(name), receiverHint, arity);
    }

    @Override
    protected List<String> importsOf(TSNode root, Src src) {
        List<String> imports = new ArrayList<>();
        int count = root.getNamedChildCount();
        for (int i = 0; i < count; i++) {
            TSNode child = root.getNamedChild(i);
            if (!child.getType().equals("import_declaration")) {
                continue;
            }
            String declaration = src.text(child).replaceFirst("^import\\s+", "").replaceFirst(";\\s*$", "").trim();
            imports.add(declaration);
        }
        return imports;
    }

    @Override
    protected String packagePrefix(TSNode root, Src src) {
        int count = root.getNamedChildCount();
        for (int i = 0; i < count; i++) {
            TSNode child = root.getNamedChild(i);
            if (child.getType().equals("package_declaration")) {
                int named = child.getNamedChildCount();
                for (int j = 0; j < named; j++) {
                    TSNode part = child.getNamedChild(j);
                    if (part.getType().equals("scoped_identifier") || part.getType().equals("identifier")) {
                        return src.text(part);
                    }
                }
            }
        }
        return "";
    }

    @Override
    protected List<SuperRef> supertypesOf(TSNode typeDecl, Src src) {
        List<SuperRef> refs = new ArrayList<>();
        TSNode superclass = typeDecl.getChildByFieldName("superclass");
        if (superclass != null && !superclass.isNull()) {
            collectTypeIdentifiers(superclass, src, refs, RefKind.EXTENDS);
        }
        TSNode interfaces = typeDecl.getChildByFieldName("interfaces");
        if (interfaces != null && !interfaces.isNull()) {
            collectTypeIdentifiers(interfaces, src, refs, RefKind.IMPLEMENTS);
        }
        // interface Foo extends Bar — tree-sitter-java exposes extends_interfaces as a plain child
        int count = typeDecl.getNamedChildCount();
        for (int i = 0; i < count; i++) {
            TSNode child = typeDecl.getNamedChild(i);
            if (child.getType().equals("extends_interfaces")) {
                collectTypeIdentifiers(child, src, refs, RefKind.EXTENDS);
            }
        }
        return refs;
    }

    private static void collectTypeIdentifiers(TSNode node, Src src, List<SuperRef> into, RefKind kind) {
        if (node.getType().equals("type_identifier")) {
            into.add(new SuperRef(src.text(node), kind));
            return;
        }
        if (node.getType().equals("generic_type")) {
            // Foo<Bar> — the raw type is the reference that matters
            int count = node.getNamedChildCount();
            for (int i = 0; i < count; i++) {
                TSNode child = node.getNamedChild(i);
                if (child.getType().equals("type_identifier")) {
                    into.add(new SuperRef(src.text(child), kind));
                    return;
                }
            }
            return;
        }
        int count = node.getNamedChildCount();
        for (int i = 0; i < count; i++) {
            collectTypeIdentifiers(node.getNamedChild(i), src, into, kind);
        }
    }

    /** Supertype clauses: their types are reported by {@link #supertypesOf} as EXTENDS/IMPLEMENTS. */
    private static final Set<String> SUPERTYPE_CLAUSES = Set.of("superclass", "super_interfaces", "extends_interfaces");
    /** Packages whose types are never part of the analyzed project. */
    private static final List<String> EXTERNAL_PACKAGES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.");

    @Override
    protected String typeReferenceOf(TSNode node, Src src) {
        TSNode parent = node.getParent();
        String parentType = parent == null || parent.isNull() ? "" : parent.getType();
        return switch (node.getType()) {
            // a type written in code: declarations, generics, casts, instanceof, new, catch, throws
            case "type_identifier", "scoped_type_identifier" -> {
                String name = src.text(node);
                yield name.equals("var") || parentType.equals("type_parameter") || inSupertypeClause(node) ? null : name;
            }
            // a type used as a receiver: Foo.bar(), Foo.CONSTANT, Foo::bar
            case "identifier" -> {
                boolean receiver = switch (parentType) {
                    case "method_invocation", "field_access" -> same(parent.getChildByFieldName("object"), node);
                    case "method_reference" -> same(parent.getNamedChild(0), node);
                    default -> false;
                };
                String name = src.text(node);
                yield receiver && typeLike(name) || annotationName(parent, parentType, node) ? name : null;
            }
            case "scoped_identifier" -> annotationName(parent, parentType, node) ? src.text(node) : null;
            default -> null;
        };
    }

    @Override
    protected boolean externalTypeReference(String name, List<String> imports) {
        String first = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
        for (String imported : imports) {
            if (!imported.startsWith("static ") && (imported.endsWith("." + first) || imported.equals(name))) {
                return EXTERNAL_PACKAGES.stream().anyMatch(imported::startsWith);
            }
        }
        return EXTERNAL_PACKAGES.stream().anyMatch(name::startsWith);
    }

    /** True for the raw type of an extends/implements clause (also inside {@code Base<T>}); its arguments are usages. */
    private static boolean inSupertypeClause(TSNode node) {
        TSNode parent = node.getParent();
        if (parent != null && !parent.isNull() && parent.getType().equals("generic_type")) {
            if (!same(parent.getNamedChild(0), node)) {
                return false;
            }
            parent = parent.getParent();
        }
        if (parent != null && !parent.isNull() && parent.getType().equals("type_list")) {
            parent = parent.getParent();
        }
        return parent != null && !parent.isNull() && SUPERTYPE_CLAUSES.contains(parent.getType());
    }

    private static boolean annotationName(TSNode parent, String parentType, TSNode node) {
        return (parentType.equals("marker_annotation") || parentType.equals("annotation"))
                && same(parent.getChildByFieldName("name"), node);
    }

    /** Type names are capitalized; ALL_CAPS receivers are constants, not types. */
    private static boolean typeLike(String name) {
        return !name.isEmpty() && Character.isUpperCase(name.charAt(0)) && !name.equals(name.toUpperCase(java.util.Locale.ROOT));
    }

    private static boolean same(TSNode a, TSNode b) {
        return a != null && !a.isNull() && a.getStartByte() == b.getStartByte() && a.getEndByte() == b.getEndByte()
                && a.getType().equals(b.getType());
    }

    @Override
    protected List<String> fieldNamesOf(TSNode fieldDecl, Src src) {
        List<String> names = new ArrayList<>();
        int count = fieldDecl.getNamedChildCount();
        for (int i = 0; i < count; i++) {
            TSNode child = fieldDecl.getNamedChild(i);
            if (child.getType().equals("variable_declarator")) {
                TSNode name = child.getChildByFieldName("name");
                if (name != null && !name.isNull()) {
                    names.add(src.text(name));
                }
            }
        }
        return names;
    }
}
