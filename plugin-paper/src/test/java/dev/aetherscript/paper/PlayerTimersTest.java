package dev.aetherscript.paper;

import dev.aetherscript.core.PersistentVariables;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PlayerTimersTest {
    @TempDir Path storage;

    @Test void deadlineSurvivesRestartAndCanOnlyBeClaimedOnce() throws Exception {
        var actor = UUID.randomUUID();
        var key = new PersistentVariables.Key("processing", actor, "batch");
        var unrelated = new PersistentVariables.Key("processing", UUID.randomUUID(), "batch");
        try (var timers = new PlayerTimers(storage)) {
            assertEquals(-1, timers.remaining(key, 1000));
            assertTrue(timers.start(key, 1000, 3));
            assertEquals(2, timers.remaining(key, 2050));
            assertFalse(timers.start(key, 2050, 3));
            assertFalse(timers.claim(key, 3999));
            assertEquals(-1, timers.remaining(unrelated, 3999));
        }
        try (var timers = new PlayerTimers(storage)) {
            assertEquals(0, timers.remaining(key, 5000));
            assertFalse(timers.start(key, 5000, 3));
            assertTrue(timers.claim(key, 5000));
            assertFalse(timers.claim(key, 5001));
            assertTrue(timers.start(key, 5001, 3));
        }
    }
}
