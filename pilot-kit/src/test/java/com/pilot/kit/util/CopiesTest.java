package com.pilot.kit.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class CopiesTest {
    @Test
    void collectionsNormalizeNullAndProduceImmutableCopies() {
        assertTrue(Copies.list(null).isEmpty());
        assertTrue(Copies.list(new ArrayList<>()).isEmpty());
        assertTrue(Copies.set(null).isEmpty());
        assertTrue(Copies.set(new HashSet<>()).isEmpty());
        assertTrue(Copies.map(null).isEmpty());
        assertTrue(Copies.map(new HashMap<>()).isEmpty());

        List<String> srcList = new ArrayList<>(List.of("a", "b"));
        List<String> copiedList = Copies.list(srcList);
        srcList.add("c");
        assertEquals(List.of("a", "b"), copiedList);
        assertThrows(UnsupportedOperationException.class, () -> copiedList.add("x"));

        Set<String> srcSet = new HashSet<>(Set.of("k1"));
        Set<String> copiedSet = Copies.set(srcSet);
        srcSet.add("k2");
        assertEquals(Set.of("k1"), copiedSet);
        assertThrows(UnsupportedOperationException.class, () -> copiedSet.add("x"));

        Map<String, Integer> srcMap = new HashMap<>(Map.of("a", 1));
        Map<String, Integer> copiedMap = Copies.map(srcMap);
        srcMap.put("b", 2);
        assertEquals(Map.of("a", 1), copiedMap);
        assertThrows(UnsupportedOperationException.class, () -> copiedMap.put("x", 9));
    }

    @Test
    void textHelpersHandleNullWhitespaceAndFallback() {
        assertEquals("", Copies.text(null));
        assertEquals(" keep ", Copies.text(" keep "));

        assertEquals("", Copies.trimmed(null));
        assertEquals("", Copies.trimmed("  \t\n "));
        assertEquals("abc", Copies.trimmed(" \u3000abc\n "));

        assertEquals("0.1.0", Copies.trimmedOr(null, "0.1.0"));
        assertEquals("0.1.0", Copies.trimmedOr("   ", "0.1.0"));
        assertEquals("", Copies.trimmedOr("   ", null));
        assertEquals("1.2.3", Copies.trimmedOr(" 1.2.3 ", "0.1.0"));
    }
}
