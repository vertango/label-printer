package io.github.vertango.labelprinter;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** Order numbers from Click & Drop label text and Shopify file names, matched like Outlet's keys. */
public class RefsTest {
    @Test public void findsReferences() {
        assertEquals(Arrays.asList("202-6283137-4383547"),
                OrderLookup.amazonOrdersIn("Customer Ref:\n5585 / 202-6283137-4383547\nPost by the end of 09.12.2026"));
        assertTrue(OrderLookup.amazonOrdersIn("11-084 3B2 874 YD 0955 7317 9GB").isEmpty());
        assertEquals("1013", OrderLookup.shopifyOrderFrom("shipping_label_thermal_1013_8764580364672.pdf"));
        assertNull(OrderLookup.shopifyOrderFrom("orders-2026-12-02-18-20-18-label.pdf"));
        assertNull(OrderLookup.ebayOrderFrom("shipping_label_thermal_1013_8764580364672.pdf"));
    }

    @Test public void matchesOutletKeys() {
        String secret = "test-secret-abc";
        Map<String, String> orders = new HashMap<>();
        orders.put(OrderLookup.key(secret, "amazon", "202-6283137-4383547"), "2× 189in · 81in");
        orders.put(OrderLookup.key(secret, "shopify", "1013"), "503in");
        List<String[]> amazon = new ArrayList<>();
        amazon.add(new String[]{"amazon", "202-6283137-4383547"});
        assertEquals("2× 189in · 81in", OrderLookup.stampForRefs(secret, orders, amazon));
        List<String[]> shop = new ArrayList<>();
        shop.add(new String[]{"shopify", "1013"});
        assertEquals("503in", OrderLookup.stampForRefs(secret, orders, shop));
        List<String[]> none = new ArrayList<>();
        none.add(new String[]{"shopify", "1014"});
        assertEquals("", OrderLookup.stampForRefs(secret, orders, none));
    }
}
