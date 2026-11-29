package io.github.adit12t.debugagent;

import io.github.adit12t.debugagent.Model.Finding;
import io.github.adit12t.debugagent.Model.StackFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReproductionTest {

    private static final Path SAMPLE = Path.of("sample-app/src/main/java");

    @Test
    void synthesisesNestedConstructorsAndEdgeInputs() {
        var call = new InputSynthesizer(SAMPLE)
                .synthesize(new StackFrame("demo.orders.OrderService", "averageItemPriceCents", "OrderService.java", 25))
                .orElseThrow();
        assertEquals("OrderService subject = new OrderService(new DiscountService(java.util.Map.of()));", call.setup());
        assertEquals("subject.averageItemPriceCents(java.util.List.of())", call.invocation());
    }

    @Test
    void parsesGenericParameterLists() {
        assertEquals(List.of("Map<String, Coupon>", "List<Integer>", "String"),
                InputSynthesizer.parameterTypes("final Map<String, Coupon> a, @Valid List<Integer> b, String c"));
    }

    @Test
    void givesUpOnInnerClassesInsteadOfGuessing() {
        assertTrue(new InputSynthesizer(SAMPLE)
                .synthesize(new StackFrame("demo.orders.DiscountService$Coupon", "percentOff", "DiscountService.java", 22))
                .isEmpty());
    }

    @Test
    void confirmsBothSampleBugsAtTheLoggedLine() throws IOException {
        InputSynthesizer synthesizer = new InputSynthesizer(SAMPLE);
        List<Finding> findings = DebugAgent.run(Path.of("sample-data/logs-before.ndjson"), null, SAMPLE,
                "demo.orders", new RuleBasedAnalyst(synthesizer), synthesizer, new Reproducer(SAMPLE));
        assertEquals(2, findings.size());
        for (Finding finding : findings) {
            assertTrue(finding.reproduction().checked(), finding.reproduction().detail());
            assertTrue(finding.reproduction().reproduced(), finding.reproduction().detail());
        }
    }

    @Test
    void reportsNotReproducedWhenTheCodeIsAlreadyFixed(@TempDir Path dir) throws IOException {
        Path pkg = Files.createDirectories(dir.resolve("demo/orders"));
        Files.writeString(pkg.resolve("OrderService.java"), """
                package demo.orders;

                import java.util.List;

                public class OrderService {
                    public int averageItemPriceCents(List<Integer> itemPricesCents) {
                        return itemPricesCents.isEmpty() ? 0 : itemPricesCents.get(0);
                    }
                }
                """);
        InputSynthesizer synthesizer = new InputSynthesizer(dir);
        Finding divide = DebugAgent.run(Path.of("sample-data/logs-before.ndjson"), null, dir, "demo.orders",
                        new RuleBasedAnalyst(synthesizer), synthesizer, new Reproducer(dir)).stream()
                .filter(f -> f.group().trace().simpleType().equals("ArithmeticException"))
                .findFirst().orElseThrow();
        assertTrue(divide.reproduction().checked());
        assertFalse(divide.reproduction().reproduced());
    }
}
