package fr.farmvivi.fluxcord.core.storage;

import fr.farmvivi.fluxcord.api.event.EventManager;
import fr.farmvivi.fluxcord.api.storage.DataStorageManager;
import fr.farmvivi.fluxcord.core.config.CoreSettings;
import fr.farmvivi.fluxcord.core.storage.db.DatabaseDataStorage;
import fr.farmvivi.fluxcord.core.storage.file.FileDataStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.SQLException;
import java.util.function.Supplier;

/**
 * Builds the key/value storage from {@code data.storage.*}: FILE, or DB. When the database cannot be reached at
 * boot, either falls back to FILE at once or waits for it, up to {@code data.storage.db.startup_wait_seconds}.
 */
public final class StorageFactory {
    private static final Logger logger = LoggerFactory.getLogger(StorageFactory.class);

    private static final long FIRST_DELAY_MS = 1_000;
    private static final long MAX_DELAY_MS = 15_000;

    private StorageFactory() {
    }

    /**
     * @throws IllegalStateException when the DB backend fails and {@code fallback} is off
     */
    public static DataStorageManager createStorageManager(CoreSettings.DataStorage settings, EventManager eventManager) {
        if (settings.type() == CoreSettings.DataBackend.DB) {
            try {
                // With a fallback there is somewhere to go at once; without one, giving up stops the bot.
                long waitMs = settings.fallback() ? 0 : settings.database().startupWaitSeconds() * 1000L;
                DatabaseDataStorage dbStorage = connect(
                        () -> new DatabaseDataStorage(settings.database(), eventManager), waitMs, Thread::sleep);
                logger.info("Using database storage");
                return new SimpleDataStorageManager(dbStorage);
            } catch (Exception e) {
                logger.error("Failed to initialize database storage: {}", e.getMessage());
                if (!settings.fallback()) {
                    throw new IllegalStateException("Database storage initialization failed and fallback is disabled", e);
                }
                logger.info("Falling back to file storage");
            }
        }
        return createFileStorageManager(settings, eventManager);
    }

    /** {@link Thread#sleep}, replaced in tests. */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * Opens the database, trying again for a while when it cannot be reached: started together with the bot, or
     * restarting, it is often a few seconds late.
     *
     * @param waitMs how long to wait between attempts, in total; 0 tries once
     * @throws RuntimeException what the last attempt failed with
     */
    static <T> T connect(Supplier<T> open, long waitMs, Sleeper sleeper) {
        long delay = FIRST_DELAY_MS;
        long left = waitMs;
        while (true) {
            try {
                return open.get();
            } catch (RuntimeException e) {
                if (left <= 0 || !mayPass(e)) {
                    throw e;
                }
                long pause = Math.min(delay, left);
                logger.warn("The database is not reachable yet ({}), trying again in {} ms", e.getMessage(), pause);
                try {
                    sleeper.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                left -= pause;
                delay = Math.min(delay * 2, MAX_DELAY_MS);
            }
        }
    }

    /** Whether waiting can help: only for a connection that failed, not for a wrong password or a wrong setting. */
    private static boolean mayPass(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) {
                String state = sql.getSQLState();
                // 08: connection. 57P: PostgreSQL starting or stopping. 53300: too many connections.
                // 90067: H2's own code for a broken connection.
                return state.startsWith("08") || state.startsWith("57P") || state.equals("53300")
                        || state.equals("90067");
            }
        }
        return false;
    }

    private static DataStorageManager createFileStorageManager(CoreSettings.DataStorage settings, EventManager eventManager) {
        File storageFolder = new File(settings.fileFolder(), "storage");
        if (!storageFolder.exists() && !storageFolder.mkdirs()) {
            logger.warn("Failed to create storage folder: {}", storageFolder.getAbsolutePath());
        }
        FileDataStorage fileStorage = new FileDataStorage(storageFolder, eventManager, settings.debounceMs());
        logger.info("Using file storage in {}", storageFolder.getAbsolutePath());
        return new SimpleDataStorageManager(fileStorage);
    }
}
