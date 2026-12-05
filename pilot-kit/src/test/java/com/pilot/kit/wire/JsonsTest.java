package com.pilot.kit.wire;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JsonsTest {
    @Test
    void sharesImmutableMapperAndRoundTripsValues(@TempDir Path temp) throws Exception {
        assertSame(Jsons.mapper(), Jsons.mapper());
        String json = Jsons.toJson(Map.of("name", "pilot", "count", 3));
        assertEquals("pilot", Jsons.readTree(json).path("name").asString());
        assertEquals(3, Jsons.mapper().readValue(json, Map.class).get("count"));

        Path file = temp.resolve("settings.json");
        assertNull(Jsons.readMapFile(file));
        Files.writeString(file, "{\"timeoutSeconds\": \"45\", \"command\": \" npm test \"}");
        Map<?, ?> loaded = Jsons.readMapFile(file);
        assertEquals("npm test", Jsons.asText(loaded.get("command")));
        assertEquals(45L, Jsons.asLong(loaded.get("timeoutSeconds"), 0L));
        assertEquals(12L, Jsons.asLong("not-a-number", 12L));
        assertEquals("", Jsons.asText(null));
    }
}
