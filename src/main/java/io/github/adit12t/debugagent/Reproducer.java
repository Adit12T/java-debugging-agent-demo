package io.github.adit12t.debugagent;

import io.github.adit12t.debugagent.InputSynthesizer.Call;
import io.github.adit12t.debugagent.Model.ErrorGroup;
import io.github.adit12t.debugagent.Model.Reproduction;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/**
 * Confirms that a synthesised call really triggers the logged failure, before anyone writes a fix.
 *
 * <p>This is the "fails before the fix" half of a regression test (the SWT-bench criterion): the
 * application source is compiled in a temporary folder with the JDK's own compiler, a small harness
 * runs the call, and the result is compared with the log: same exception type, thrown from the same
 * class, method and line. No JUnit or Maven is needed.
 *
 * <p>It runs your code, so it is opt-in ({@code --reproduce}). Use it on code with no side effects
 * at construction or call time (no database, network or file writes).
 */
public class Reproducer {

    private static final long TIMEOUT_SECONDS = 10;

    private final Path sourceRoot;

    public Reproducer(Path sourceRoot) {
        this.sourceRoot = sourceRoot;
    }

    public Reproduction reproduce(ErrorGroup group, Call call) {
        if (call == null) {
            return Reproduction.notChecked("no input could be synthesised for this method");
        }
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return Reproduction.notChecked("no Java compiler available (run on a JDK, not a JRE)");
        }
        Path work = null;
        try {
            work = Files.createTempDirectory("debug-agent-repro");
            Path harness = writeHarness(work, call);
            List<String> arguments = new ArrayList<>(List.of("-proc:none", "-nowarn", "-encoding", "UTF-8",
                    "-d", work.resolve("classes").toString()));
            try (Stream<Path> sources = Files.walk(sourceRoot)) {
                sources.filter(p -> p.toString().endsWith(".java")).forEach(p -> arguments.add(p.toString()));
            }
            arguments.add(harness.toString());
            ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
            if (compiler.run(null, null, diagnostics, arguments.toArray(String[]::new)) != 0) {
                return Reproduction.notChecked("the source does not compile on its own");
            }
            return run(group, work.resolve("classes"), call);
        } catch (IOException e) {
            return Reproduction.notChecked("could not prepare the harness: " + e.getMessage());
        } finally {
            deleteQuietly(work);
        }
    }

    private Reproduction run(ErrorGroup group, Path classes, Call call) throws IOException {
        String harnessName = (call.packageName().isEmpty() ? "" : call.packageName() + ".") + "AgentReproHarness";
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            @SuppressWarnings("unchecked")
            Callable<Void> harness = (Callable<Void>) loader.loadClass(harnessName).getDeclaredConstructor().newInstance();
            ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "debug-agent-repro");
                t.setDaemon(true);
                return t;
            });
            try {
                Future<Void> result = executor.submit(harness);
                result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return new Reproduction(true, false, "the synthesised call `" + call.invocation()
                        + "` completed without an exception, so it does not reproduce the logged failure");
            } catch (java.util.concurrent.ExecutionException e) {
                return compare(group, rootCause(e.getCause()), call);
            } catch (TimeoutException e) {
                return Reproduction.notChecked("the call did not finish within " + TIMEOUT_SECONDS + " s");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Reproduction.notChecked("interrupted");
            } finally {
                executor.shutdownNow();
            }
        } catch (ReflectiveOperationException e) {
            return Reproduction.notChecked("could not load the harness: " + e.getMessage());
        }
    }

    private static Reproduction compare(ErrorGroup group, Throwable thrown, Call call) {
        String expectedType = group.trace().exceptionType();
        String where = group.appFrame().file() + ":" + group.appFrame().line();
        if (!thrown.getClass().getName().equals(expectedType)) {
            return new Reproduction(true, false, "the call threw " + thrown.getClass().getName()
                    + " instead of the logged " + expectedType);
        }
        for (StackTraceElement element : thrown.getStackTrace()) {
            if (element.getClassName().equals(group.appFrame().className())
                    && element.getMethodName().equals(group.appFrame().method())) {
                boolean sameLine = element.getLineNumber() == group.appFrame().line();
                return new Reproduction(true, sameLine, sameLine
                        ? "`" + call.invocation() + "` throws " + thrown.getClass().getSimpleName() + " at " + where
                          + ", the same place as in the logs. The regression test fails on the current code, as it must."
                        : "same exception type, but thrown at line " + element.getLineNumber()
                          + " instead of " + group.appFrame().line() + " (the deployed code may differ from this source)");
            }
        }
        return new Reproduction(true, false, "same exception type, but not thrown from "
                + group.appFrame().simpleClassName() + "." + group.appFrame().method());
    }

    private static Path writeHarness(Path work, Call call) throws IOException {
        String source = (call.packageName().isEmpty() ? "" : "package " + call.packageName() + ";\n\n")
                + "public final class AgentReproHarness implements java.util.concurrent.Callable<Void> {\n"
                + "    @Override\n"
                + "    public Void call() throws Exception {\n"
                + (call.setup().isEmpty() ? "" : "        " + call.setup() + "\n")
                + "        " + call.invocation() + ";\n"
                + "        return null;\n"
                + "    }\n"
                + "}\n";
        Path dir = work.resolve("harness");
        Files.createDirectories(dir);
        return Files.writeString(dir.resolve("AgentReproHarness.java"), source);
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // temporary folder; the OS cleans it up eventually
        }
    }
}
