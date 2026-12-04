package dev.aetherscript.paper;

import dev.aetherscript.core.PersistentVariables;
import dev.aetherscript.core.SQLiteVariables;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Durable, player-scoped deadlines. All access runs on the bounded player-state worker. */
final class PlayerTimers implements AutoCloseable {
    private final SQLiteVariables storage;

    PlayerTimers(Path directory) throws IOException {
        storage = new SQLiteVariables(directory.resolve("timers"));
    }

    boolean start(PersistentVariables.Key key, long now, long seconds) throws IOException {
        var previous = storage.get(key);
        if (previous != null && previous.value().integer() != 0) return false;
        write(key, previous, Math.addExact(now, Math.multiplyExact(seconds, 1000)));
        return true;
    }

    long remaining(PersistentVariables.Key key, long now) throws IOException {
        var entry = storage.get(key);
        if (entry == null || entry.value().integer() == 0) return -1;
        long milliseconds = Math.max(0, entry.value().integer() - now);
        return Math.ceilDiv(milliseconds, 1000);
    }

    boolean claim(PersistentVariables.Key key, long now) throws IOException {
        var entry = storage.get(key);
        if (entry == null || entry.value().integer() == 0 || entry.value().integer() > now) return false;
        write(key, entry, 0);
        return true;
    }

    private void write(PersistentVariables.Key key, PersistentVariables.Entry previous, long expiry) throws IOException {
        storage.commit(List.of(new PersistentVariables.Mutation(key, previous == null ? 0 : previous.revision(),
            PersistentVariables.Value.integer(expiry))));
    }

    @Override public void close() throws IOException {
        storage.close();
    }
}
