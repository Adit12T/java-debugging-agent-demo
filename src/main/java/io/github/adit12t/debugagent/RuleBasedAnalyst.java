package io.github.adit12t.debugagent;

import io.github.adit12t.debugagent.Model.Diagnosis;
import io.github.adit12t.debugagent.Model.ErrorGroup;
import io.github.adit12t.debugagent.Model.SourceSnippet;
import io.github.adit12t.debugagent.Model.StackFrame;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline analyst: a few rules for common exceptions. It needs no API key, so the demo runs anywhere.
 *
 * <p>With an {@link InputSynthesizer} it writes an executable regression test: the inputs come from the
 * method signature, and the test fails while the logged exception is still thrown. Without one, or when
 * no input can be built, it writes a skeleton for a developer to complete.
 */
public class RuleBasedAnalyst implements Analyst {

    private static final Pattern NULL_VARIABLE = Pattern.compile("because \"(.+?)\" is null");
    /** Exceptions for which "the input is rejected with a clear error" is an acceptable fix. */
    private static final Set<String> VALIDATION_IS_A_FIX = Set.of("NullPointerException", "ArithmeticException",
            "ArrayIndexOutOfBoundsException", "IndexOutOfBoundsException", "StringIndexOutOfBoundsException");

    private final InputSynthesizer synthesizer;

    public RuleBasedAnalyst() {
        this(null);
    }

    public RuleBasedAnalyst(InputSynthesizer synthesizer) {
        this.synthesizer = synthesizer;
    }

    @Override
    public Diagnosis diagnose(ErrorGroup group, SourceSnippet snippet) {
        String failingLine = snippet == null ? "" : snippet.failingLine().trim();
        String message = group.trace().exceptionMessage();
        String rootCause;
        String fix;
        String scenario;

        switch (group.trace().simpleType()) {
            case "NullPointerException" -> {
                Matcher m = NULL_VARIABLE.matcher(message);
                String variable = m.find() ? m.group(1) : "a value";
                rootCause = "`" + variable + "` is null when this line runs: `" + failingLine + "`. "
                        + "The code assumes the value is always present.";
                fix = "Handle the missing value before using it: return early, apply a default, "
                        + "or reject the input with a clear error.";
                scenario = "when" + capitalize(identifier(variable)) + "IsNull";
            }
            case "ArithmeticException" -> {
                boolean sizeDivisor = failingLine.contains(".size()") || failingLine.contains(".length");
                rootCause = "Integer division by zero at: `" + failingLine + "`."
                        + (sizeDivisor ? " The divisor is a collection size, so the input was empty." : "");
                fix = "Guard the divisor: return a defined result for the empty case before dividing.";
                scenario = sizeDivisor ? "whenInputIsEmpty" : "whenDivisorIsZero";
            }
            case "ArrayIndexOutOfBoundsException", "IndexOutOfBoundsException", "StringIndexOutOfBoundsException" -> {
                rootCause = "An index is outside the valid range at: `" + failingLine + "` (" + message + ").";
                fix = "Check the index against the size before the access, or iterate without manual indexes.";
                scenario = "whenIndexIsOutOfRange";
            }
            case "NumberFormatException" -> {
                rootCause = "Text that is not a number was parsed at: `" + failingLine + "` (" + message + ").";
                fix = "Validate or trim the input before parsing and return a clear validation error.";
                scenario = "whenInputIsNotNumeric";
            }
            default -> {
                rootCause = group.trace().simpleType() + " at: `" + failingLine + "` (" + message + "). "
                        + "No rule covers this exception type; review the snippet.";
                fix = "Review the failing line and its inputs.";
                scenario = "reproducesLoggedFailure";
            }
        }
        Optional<InputSynthesizer.Call> call = synthesizer == null ? Optional.empty()
                : synthesizer.synthesize(group.appFrame());
        String test = call.map(c -> executableTest(group, scenario, c)).orElseGet(() -> testSkeleton(group, scenario));
        return new Diagnosis(rootCause, fix, test, "rule-based (offline)");
    }

    private String executableTest(ErrorGroup group, String scenario, InputSynthesizer.Call call) {
        StackFrame frame = group.appFrame();
        String type = group.trace().exceptionType();
        String simpleType = group.trace().simpleType();
        String acceptable = VALIDATION_IS_A_FIX.contains(simpleType) ? """
                        } catch (IllegalArgumentException | IllegalStateException rejected) {
                            // Rejecting the input with a clear error is also a valid fix.
                """ : "";
        return """
                package %s;

                import org.junit.jupiter.api.Test;

                import static org.junit.jupiter.api.Assertions.fail;

                // Drafted by the debugging agent for %s in %s.%s (line %d).
                // Inputs were synthesised from the method signature (empty collections, an unknown key, zero).
                // While the bug is present this test fails; after the fix it passes.
                class %s%sRegressionTest {

                    @Test
                    void %s_%s() {
                        %s
                        try {
                            %s;
                        } catch (%s e) {
                            fail("Still throws the logged %s", e);
                %s        }
                    }
                }
                """.formatted(frame.packageName(), simpleType, frame.simpleClassName(), frame.method(), frame.line(),
                frame.simpleClassName(), capitalize(frame.method()), frame.method(), scenario,
                call.setup().isEmpty() ? "// static method: no instance needed" : call.setup(),
                call.invocation(), type, simpleType, acceptable);
    }

    private String testSkeleton(ErrorGroup group, String scenario) {
        StackFrame frame = group.appFrame();
        if (frame == null) {
            return null;
        }
        String className = frame.simpleClassName();
        return """
                package %s;

                import org.junit.jupiter.api.Test;

                import static org.junit.jupiter.api.Assertions.fail;

                // Drafted by the debugging agent for %s in %s.%s (line %d).
                class %s%sRegressionTest {

                    @Test
                    void %s_%s() {
                        // Arrange: build the input that reproduces the logged failure.
                        // Act + Assert: after the fix, calling %s must not throw %s.
                        fail("Complete the arrange step, then assert the fixed behaviour.");
                    }
                }
                """.formatted(frame.packageName(), group.trace().simpleType(), className, frame.method(),
                frame.line(), className, capitalize(frame.method()), frame.method(), scenario, frame.method(), group.trace().simpleType());
    }

    private static String identifier(String text) {
        String cleaned = text.replaceAll("[^A-Za-z0-9]", "");
        return cleaned.isEmpty() ? "value" : cleaned;
    }

    private static String capitalize(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
