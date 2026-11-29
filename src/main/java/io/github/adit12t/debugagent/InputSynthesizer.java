package io.github.adit12t.debugagent;

import io.github.adit12t.debugagent.Model.StackFrame;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds a call that is likely to reproduce a logged failure, from the source alone.
 *
 * <p>It reads the failing method's signature and the class's constructor, then picks "edge" inputs
 * by type: empty collections, an unknown key ({@code "UNKNOWN"}), zero for numbers. Classes from the
 * same source tree are built the same way, up to three levels deep. Empty collections make map lookups
 * return null and sizes zero, which is exactly where the common runtime exceptions come from.
 *
 * <p>If any part cannot be built (private method, inner class, a type it does not know), it returns
 * nothing and the analyst falls back to a test skeleton. It never guesses with {@code null}, because a
 * null argument would cause a different failure than the one in the logs.
 */
public class InputSynthesizer {

    private static final int MAX_DEPTH = 3;
    private static final Pattern MODIFIERS = Pattern.compile(
            "^\\s*(?:(?:public|protected|private|static|final|synchronized|abstract|default)\\s+)*");

    private final Path sourceRoot;

    public InputSynthesizer(Path sourceRoot) {
        this.sourceRoot = sourceRoot;
    }

    /** A call to the failing method: statements that build the receiver, then the invocation expression. */
    public record Call(String packageName, String className, String setup, String invocation) {}

    public Optional<Call> synthesize(StackFrame frame) {
        if (frame == null || frame.className().contains("$") || !Character.isJavaIdentifierStart(frame.method().charAt(0))) {
            return Optional.empty();
        }
        try {
            String className = frame.simpleClassName();
            String pkg = frame.packageName();
            List<String> lines = readSource(pkg, className);
            if (lines == null) {
                return Optional.empty();
            }
            Declaration method = findMethod(lines, frame.method(), frame.line());
            if (method == null || method.header().contains("private ")) {
                return Optional.empty();
            }
            List<String> args = new ArrayList<>();
            for (String type : parameterTypes(method.parameters())) {
                String value = valueFor(type, pkg, 0);
                if (value == null) {
                    return Optional.empty();
                }
                args.add(value);
            }
            String argList = String.join(", ", args);
            if (method.header().contains("static ")) {
                return Optional.of(new Call(pkg, className, "", className + "." + frame.method() + "(" + argList + ")"));
            }
            String receiver = construct(className, pkg, 0);
            if (receiver == null) {
                return Optional.empty();
            }
            return Optional.of(new Call(pkg, className,
                    className + " subject = " + receiver + ";",
                    "subject." + frame.method() + "(" + argList + ")"));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    // --- Values ------------------------------------------------------------------------------------

    private String valueFor(String rawType, String pkg, int depth) throws IOException {
        String type = rawType.trim();
        if (type.endsWith("...")) {
            type = type.substring(0, type.length() - 3) + "[]";
        }
        if (type.endsWith("[]")) {
            return "new " + eraseGenerics(type.substring(0, type.length() - 2)) + "[0]";
        }
        String base = eraseGenerics(type);
        String simple = base.substring(base.lastIndexOf('.') + 1);
        return switch (simple) {
            case "int", "short", "byte", "Integer", "Short", "Byte" -> "0";
            case "long", "Long" -> "0L";
            case "double", "Double" -> "0.0";
            case "float", "Float" -> "0.0f";
            case "boolean", "Boolean" -> "false";
            case "char", "Character" -> "'a'";
            case "String", "CharSequence" -> "\"UNKNOWN\"";
            case "BigDecimal" -> "new java.math.BigDecimal(\"100.00\")";
            case "BigInteger" -> "java.math.BigInteger.ZERO";
            case "List", "Collection", "Iterable" -> "java.util.List.of()";
            case "Set" -> "java.util.Set.of()";
            case "Map" -> "java.util.Map.of()";
            case "Optional" -> "java.util.Optional.empty()";
            default -> depth < MAX_DEPTH ? construct(simple, pkg, depth + 1) : null;
        };
    }

    /** {@code new Type(args)} for a class or record in the same package of the source tree. */
    private String construct(String simpleName, String pkg, int depth) throws IOException {
        List<String> lines = readSource(pkg, simpleName);
        if (lines == null) {
            return null;
        }
        String source = String.join("\n", lines);
        if (Pattern.compile("\\b(abstract\\s+class|interface|enum)\\s+" + simpleName + "\\b").matcher(source).find()) {
            return null;
        }
        String parameters = null;
        Matcher record = Pattern.compile("\\brecord\\s+" + simpleName + "\\s*\\(([^)]*)\\)").matcher(source);
        if (record.find()) {
            parameters = record.group(1);
        } else {
            // The non-private constructor with the fewest parameters; none declared means the default one.
            Matcher ctor = Pattern.compile("(?m)^\\s*((?:public|protected|private)\\s+)?" + simpleName
                    + "\\s*\\(([^)]*)\\)\\s*(?:throws[^{]+)?\\{").matcher(source);
            int best = Integer.MAX_VALUE;
            boolean any = false;
            while (ctor.find()) {
                any = true;
                if ("private".equals(ctor.group(1) == null ? "" : ctor.group(1).trim())) {
                    continue;
                }
                int count = parameterTypes(ctor.group(2)).size();
                if (count < best) {
                    best = count;
                    parameters = ctor.group(2);
                }
            }
            if (any && parameters == null) {
                return null;
            }
            if (parameters == null) {
                parameters = "";
            }
        }
        List<String> args = new ArrayList<>();
        for (String type : parameterTypes(parameters)) {
            String value = valueFor(type, pkg, depth);
            if (value == null) {
                return null;
            }
            args.add(value);
        }
        return "new " + simpleName + "(" + String.join(", ", args) + ")";
    }

    // --- Source parsing ----------------------------------------------------------------------------

    private record Declaration(String header, String parameters) {}

    /** The last declaration of {@code name} that starts at or before the failing line (handles overloads). */
    private static Declaration findMethod(List<String> lines, String name, int failingLine) {
        Pattern start = Pattern.compile("[\\w<>\\[\\]?,. ]+\\s+" + Pattern.quote(name) + "\\s*\\(");
        Declaration found = null;
        int limit = Math.min(failingLine, lines.size());
        for (int i = 0; i < limit; i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (trimmed.startsWith("return") || trimmed.startsWith("//") || trimmed.startsWith("*")
                    || line.contains("=") || line.contains(" new ") || line.contains(".")
                    && !trimmed.matches(".*\\)\\s*(throws[^{]*)?\\{?\\s*$")) {
                continue;
            }
            Matcher m = start.matcher(line);
            if (!m.find() || !MODIFIERS.matcher(line).lookingAt()) {
                continue;
            }
            StringBuilder declaration = new StringBuilder(line);
            for (int j = i + 1; j < lines.size() && declaration.indexOf(")") < 0; j++) {
                declaration.append(' ').append(lines.get(j).trim());
            }
            String text = declaration.toString();
            int open = text.indexOf('(', m.end() - 1);
            int close = text.indexOf(')', open);
            if (open < 0 || close < 0) {
                continue;
            }
            found = new Declaration(" " + text.substring(0, open), text.substring(open + 1, close));
        }
        return found;
    }

    /** Parameter types from a parameter list, ignoring annotations, {@code final} and names. */
    static List<String> parameterTypes(String parameters) {
        List<String> types = new ArrayList<>();
        int depth = 0;
        StringBuilder current = new StringBuilder();
        for (char c : parameters.toCharArray()) {
            if (c == '<') depth++;
            if (c == '>') depth--;
            if (c == ',' && depth == 0) {
                addType(types, current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        addType(types, current.toString());
        return types;
    }

    private static void addType(List<String> types, String parameter) {
        String cleaned = parameter.replaceAll("@\\w+(\\([^)]*\\))?", "").replaceAll("\\bfinal\\b", "").trim();
        if (cleaned.isEmpty()) {
            return;
        }
        int lastSpace = cleaned.lastIndexOf(' ');
        types.add(lastSpace < 0 ? cleaned : cleaned.substring(0, lastSpace).trim());
    }

    private static String eraseGenerics(String type) {
        int lt = type.indexOf('<');
        return (lt < 0 ? type : type.substring(0, lt)).trim();
    }

    private List<String> readSource(String pkg, String simpleName) throws IOException {
        Path file = sourceRoot.resolve((pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + simpleName + ".java");
        return Files.isRegularFile(file) ? Files.readAllLines(file) : null;
    }
}
