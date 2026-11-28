/*
 * Copyright (C) 2025 Sonar Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package xyz.jonesdev.sonar.api.database.controller;

import com.alessiodp.libby.LibraryManager;
import com.j256.ormlite.dao.Dao;
import com.j256.ormlite.dao.DaoManager;
import com.j256.ormlite.jdbc.JdbcConnectionSource;
import com.j256.ormlite.jdbc.JdbcPooledConnectionSource;
import com.j256.ormlite.stmt.DeleteBuilder;
import com.j256.ormlite.support.ConnectionSource;
import com.j256.ormlite.table.TableUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Range;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;
import xyz.jonesdev.sonar.api.database.model.Removal;
import xyz.jonesdev.sonar.api.database.model.VerifiedPlayer;
import xyz.jonesdev.sonar.api.fingerprint.FingerprintingUtil;

import java.io.File;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class VerifiedPlayerController {
  private final Set<String> cache = Collections.synchronizedSet(new HashSet<>());
  private @Nullable ConnectionSource connectionSource;
  private Dao<VerifiedPlayer, Integer> dao;
  private RemovalLog removals;
  private final @NotNull SonarConfiguration.Database.Type cachedDatabaseType;
  private final ScheduledExecutorService updateService = Executors.newSingleThreadScheduledExecutor();
  private int maximumAge;
  // Entries written up to this long before the last synchronization are read again,
  // since players are saved with the time they joined, which can be minutes before the actual write
  private static final long SYNC_OVERLAP = TimeUnit.MINUTES.toMillis(10L);
  private long lastSync;

  public VerifiedPlayerController(final @NotNull LibraryManager libraryManager) {
    final SonarConfiguration.Database database = Sonar.get0().getConfig().getDatabase();
    cachedDatabaseType = database.getType();

    if (cachedDatabaseType == SonarConfiguration.Database.Type.NONE) {
      Sonar.get0().getLogger().warn("Configure a database to save verified players.");
      return;
    }

    // Make sure to only load the driver once per database type
    if (!cachedDatabaseType.isLoaded()) {
      Sonar.get0().getLogger().info("Loading {} driver version {}",
        cachedDatabaseType.getDatabaseType().getDatabaseName(),
        cachedDatabaseType.getDatabaseDriver().getVersion());
      libraryManager.loadLibrary(cachedDatabaseType.getDatabaseDriver());
      cachedDatabaseType.setLoaded(true);
    }

    try {
      final String jdbcURL;

      // H2 has a different JDBC URL layout
      // https://www.codejava.net/java-se/jdbc/connect-to-h2-database-examples
      if (cachedDatabaseType == SonarConfiguration.Database.Type.H2) {
        final File file = new File(Sonar.get0().getConfig().getPluginFolder(),
          Sonar.get0().getConfig().getGeneralConfig().getString("database.filename"));
        jdbcURL = String.format(cachedDatabaseType.getConnectionString(), file.getAbsolutePath());
      } else {
        // Normal JDBC URL layout for MySQL/MariaDB/...
        // Credentials can be placeholders for environment variables, e.g. '${SONAR_DB_PASSWORD}'
        jdbcURL = String.format(cachedDatabaseType.getConnectionString(),
          SonarConfiguration.resolveEnvironment(
            Sonar.get0().getConfig().getGeneralConfig().getString("database.host")),
          Sonar.get0().getConfig().getGeneralConfig().getInt("database.port"),
          SonarConfiguration.resolveEnvironment(
            Sonar.get0().getConfig().getGeneralConfig().getString("database.name")),
          "?autoReconnect=true");
      }

      final String user = SonarConfiguration.resolveEnvironment(
        Sonar.get0().getConfig().getGeneralConfig().getString("database.username"));
      final String pass = SonarConfiguration.resolveEnvironment(
        Sonar.get0().getConfig().getGeneralConfig().getString("database.password"));
      connectionSource = cachedDatabaseType == SonarConfiguration.Database.Type.H2
        ? new JdbcConnectionSource(jdbcURL, user, pass, cachedDatabaseType.getDatabaseType())
        : new JdbcPooledConnectionSource(jdbcURL, user, pass, cachedDatabaseType.getDatabaseType());

      try {
        TableUtils.createTableIfNotExists(connectionSource, VerifiedPlayer.class);
      } catch (SQLException ignored) {
        /*
         * This is caused by a duplicate index;
         * I know this isn't the best method of handling it,
         * but I don't know how else I could address this issue.
         */
      }

      dao = DaoManager.createDao(connectionSource, VerifiedPlayer.class);
      removals = new RemovalLog(connectionSource, RemovalLog.VERIFIED);
      maximumAge = database.getMaximumAge();

      // Make sure to run the clean task and the caching task in the same thread
      // https://github.com/jonesdevelopment/sonar/issues/150
      updateService.execute(() -> {
        if (connectionSource != null) {
          try {
            lastSync = System.currentTimeMillis();
            // Make sure to clear all outdated entries first
            clearOld(maximumAge, false);
            // Add all entries from the database to the cache
            for (final VerifiedPlayer verifiedPlayer : dao.queryForAll()) {
              cache.add(verifiedPlayer.getFingerprint());
            }
          } catch (SQLException exception) {
            exception.printStackTrace(System.err);
          }
        }
      });

      // Read the players verified by other proxies that share the same database
      // H2 is a local file that cannot be shared, so there is nothing to synchronize
      final int syncInterval = database.getSyncInterval();
      if (syncInterval > 0 && cachedDatabaseType != SonarConfiguration.Database.Type.H2) {
        updateService.scheduleWithFixedDelay(this::sync, syncInterval, syncInterval, TimeUnit.SECONDS);
      }
    } catch (SQLException exception) {
      exception.printStackTrace(System.err);
    }
  }

  /**
   * Closes the connection if instantiated
   */
  public void close() {
    // The connection source will always be null if the database type is NONE.
    if (connectionSource != null) {
      // Shut down the update service before letting it re-use the connection.
      updateService.shutdown();
      try {
        connectionSource.close();
      } catch (Exception exception) {
        exception.printStackTrace(System.err);
      }
      // Make sure not to reuse a closed connection
      connectionSource = null;
    }
  }

  /**
   * Adds all players that have been verified since the last synchronization to the local cache
   * and removes the players that have been removed by other proxies.
   */
  private void sync() {
    if (connectionSource == null) {
      return;
    }
    try {
      final long now = System.currentTimeMillis();
      // Removals are applied first, so players that were verified again afterwards are added back below
      for (final String fingerprint : removals.poll()) {
        if (Removal.ALL.equals(fingerprint)) {
          cache.clear();
        } else {
          cache.remove(fingerprint);
        }
      }
      final List<VerifiedPlayer> players = dao.queryBuilder().where()
        .ge("timestamp", new Timestamp(lastSync - SYNC_OVERLAP))
        .query();
      lastSync = now;
      for (final VerifiedPlayer player : players) {
        cache.add(player.getFingerprint());
      }
    } catch (SQLException exception) {
      Sonar.get0().getLogger().error("Could not synchronize verified players: {}", exception);
    }
  }

  /**
   * Clear all old entries using the given timestamp
   */
  public void clearOld(final @Range(from = 1, to = 365) int maximumAge,
                       final boolean removeExisting) throws SQLException {
    final long timestamp = Instant.now().minus(maximumAge, ChronoUnit.DAYS).getEpochSecond() * 1000L;

    final Timestamp oldest = new Timestamp(timestamp);

    if (removeExisting) {
      for (final VerifiedPlayer player : dao.queryBuilder().where().lt("timestamp", oldest).query()) {
        cache.remove(player.getFingerprint());
      }
    }

    // Delete all old entries with a single statement instead of one statement per entry
    final DeleteBuilder<VerifiedPlayer, Integer> deleteBuilder = dao.deleteBuilder();
    deleteBuilder.where().lt("timestamp", oldest);
    final int removed = deleteBuilder.delete();
    if (removed > 0) {
      Sonar.get0().getLogger().info("Removed {} database entries older than {} days.", removed, maximumAge);
    }
  }

  /**
   * First, remove the player from the local cache and then,
   * secondly, asynchronously remove the player from the database.
   *
   * @param fingerprint Fingerprint of the verified player
   */
  public void remove(final @NotNull String fingerprint) {
    cache.remove(fingerprint);

    // Don't try to update the column if the database type is NONE
    if (cachedDatabaseType == SonarConfiguration.Database.Type.NONE) {
      return;
    }

    updateService.execute(() -> {
      if (connectionSource != null) {
        try {
          final DeleteBuilder<VerifiedPlayer, Integer> deleteBuilder = dao.deleteBuilder();
          deleteBuilder.where().eq("fingerprint", fingerprint);
          deleteBuilder.delete();
          // Let the other proxies know after the entry is gone
          removals.record(fingerprint);
        } catch (SQLException exception) {
          exception.printStackTrace(System.err);
        }
      }
    });
  }

  /**
   * Creates a new VerifiedPlayer model from the given username, host address, and timestamp
   */
  public void add(final @NotNull String username, final @NotNull String hostAddress, final long timestamp) {
    final String fingerprint = FingerprintingUtil.getFingerprint(username, hostAddress);
    // Add a new VerifiedPlayer object from the given parameters to the database
    add(new VerifiedPlayer(fingerprint, timestamp));
  }

  /**
   * Caches the player locally and then adds the player to the database
   */
  public void add(final @NotNull VerifiedPlayer player) {
    cache.add(player.getFingerprint());

    // Don't try to update the column if the database type is NONE
    if (cachedDatabaseType == SonarConfiguration.Database.Type.NONE) {
      return;
    }

    updateService.execute(() -> {
      if (connectionSource != null) {
        try {
          dao.createIfNotExists(player);
        } catch (SQLException exception) {
          exception.printStackTrace(System.err);
        }
      }
    });
  }

  /**
   * Clear the local cache, and, if the database type is set,
   * asynchronously remove all entries from the database.
   */
  public void clearAll() {
    cache.clear();

    // Don't try to clear the table if the database type is NONE
    if (cachedDatabaseType == SonarConfiguration.Database.Type.NONE) {
      return;
    }

    updateService.execute(() -> {
      if (connectionSource != null) {
        try {
          dao.deleteBuilder().delete();
          removals.record(Removal.ALL);
        } catch (SQLException exception) {
          exception.printStackTrace(System.err);
        }
      }
    });
  }

  public Set<String> getCache() {
    return this.cache;
  }

  @Nullable
  public ConnectionSource getConnectionSource() {
    return this.connectionSource;
  }

  @NotNull
  public SonarConfiguration.Database.Type getCachedDatabaseType() {
    return this.cachedDatabaseType;
  }

  public int getMaximumAge() {
    return this.maximumAge;
  }
}
