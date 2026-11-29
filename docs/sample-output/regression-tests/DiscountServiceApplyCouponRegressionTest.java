package demo.orders;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

// Drafted by the debugging agent for NullPointerException in DiscountService.applyCoupon (line 17).
// Inputs were synthesised from the method signature (empty collections, an unknown key, zero).
// While the bug is present this test fails; after the fix it passes.
class DiscountServiceApplyCouponRegressionTest {

    @Test
    void applyCoupon_whenCouponIsNull() {
        DiscountService subject = new DiscountService(java.util.Map.of());
        try {
            subject.applyCoupon(new java.math.BigDecimal("100.00"), "UNKNOWN");
        } catch (java.lang.NullPointerException e) {
            fail("Still throws the logged NullPointerException", e);
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            // Rejecting the input with a clear error is also a valid fix.
        }
    }
}
