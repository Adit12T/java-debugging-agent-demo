package io.github.adit12t.debugagent;

import io.github.adit12t.debugagent.Model.Finding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The SWT-bench criterion for a regression test: it must fail on the buggy code and pass once the bug is fixed.
 * The drafted tests are compiled and run against the sample app as it is, then against a fixed copy.
 */
class RegressionTestFailToPassTest {

    /** The minimal fixes a developer would make for the two sample bugs. */
    private static final Map<String, String[]> FIXES = Map.of(
            "demo/orders/DiscountService.java", new String[]{
                    "Coupon coupon = coupons.get(couponCode);",
                    "Coupon coupon = coupons.get(couponCode);\n        if (coupon == null) { return total; }"},
            "demo/orders/OrderService.java", new String[]{
                    "return sum / itemPricesCents.size();",
                    "return itemPricesCents.isEmpty() ? 0 : sum / itemPricesCents.size();"});

    @TempDir
    Path work;

    @Test
    void draftedTestsFailOnTheBugAndPassAfterTheFix() throws Exception {
        Path source = Path.of("sample-app/src/main/java");
        Path outDir = work.resolve("out");
        List<Finding> findings = DebugAgent.run(Path.of("sample-data/logs-before.ndjson"), null, source,
                "demo.orders", new RuleBasedAnalyst(new InputSynthesizer(source)));
        new ReportWriter().write(findings, outDir);
        Path tests = outDir.resolve("regression-tests");

        Path fixed = work.resolve("fixed");
        copyTree(source, fixed);
        for (Map.Entry<String, String[]> fix : FIXES.entrySet()) {
            Path file = fixed.resolve(fix.getKey());
            String text = Files.readString(file);
            assertTrue(text.contains(fix.getValue()[0]), "sample app changed; update the fix for " + fix.getKey());
            Files.writeString(file, text.replace(fix.getValue()[0], fix.getValue()[1]));
        }

        Map<String, Integer> beforeFix = runAll(source, tests, work.resolve("buggy-classes"));
        Map<String, Integer> afterFix = runAll(fixed, tests, work.resolve("fixed-classes"));

        int testsRun = beforeFix.get("tests");
        int failedBeforeFix = beforeFix.get("failed");
        int failedAfterFix = afterFix.get("failed");
        assertEquals(2, testsRun);
        assertEquals(2, failedBeforeFix, "both drafted tests must fail while the bugs are present");
        assertEquals(0, failedAfterFix, "both drafted tests must pass once the bugs are fixed");
    }

    /** Compiles app + drafted tests and runs every @Test method; counts failures. */
    private static Map<String, Integer> runAll(Path appSource, Path testSource, Path classes) throws Exception {
        List<String> args = new ArrayList<>(List.of("-proc:none", "-nowarn", "-d", classes.toString(),
                "-cp", System.getProperty("java.class.path")));
        try (Stream<Path> files = Stream.concat(Files.walk(appSource), Files.walk(testSource))) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(p -> args.add(p.toString()));
        }
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler().run(null, null, errors, args.toArray(String[]::new));
        assertEquals(0, status, "drafted tests must compile: " + errors);

        int run = 0;
        int failed = 0;
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                RegressionTestFailToPassTest.class.getClassLoader())) {
            try (Stream<Path> compiled = Files.list(testSource)) {
                for (Path test : compiled.toList()) {
                    String name = "demo.orders." + test.getFileName().toString().replace(".java", "");
                    Class<?> type = loader.loadClass(name);
                    Object instance = construct(type);
                    for (Method method : type.getDeclaredMethods()) {
                        if (!method.isAnnotationPresent(Test.class)) {
                            continue;
                        }
                        run++;
                        method.setAccessible(true);
                        try {
                            method.invoke(instance);
                        } catch (InvocationTargetException e) {
                            assertNotNull(e.getCause());
                            failed++;
                        }
                    }
                }
            }
        }
        return Map.of("tests", run, "failed", failed);
    }

    private static Object construct(Class<?> type) throws ReflectiveOperationException {
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        return constructor.newInstance();
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (Stream<Path> paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path target = to.resolve(from.relativize(path).toString().replace(File.separatorChar, '/'));
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }
    }
}
