package demo.orders;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

// Drafted by the debugging agent for ArithmeticException in OrderService.averageItemPriceCents (line 25).
// Inputs were synthesised from the method signature (empty collections, an unknown key, zero).
// While the bug is present this test fails; after the fix it passes.
class OrderServiceAverageItemPriceCentsRegressionTest {

    @Test
    void averageItemPriceCents_whenInputIsEmpty() {
        OrderService subject = new OrderService(new DiscountService(java.util.Map.of()));
        try {
            subject.averageItemPriceCents(java.util.List.of());
        } catch (java.lang.ArithmeticException e) {
            fail("Still throws the logged ArithmeticException", e);
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            // Rejecting the input with a clear error is also a valid fix.
        }
    }
}
