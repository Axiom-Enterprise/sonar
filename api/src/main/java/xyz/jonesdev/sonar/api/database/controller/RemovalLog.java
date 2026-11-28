/*
 * Copyright (C) 2026 Sonar Contributors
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

import com.j256.ormlite.dao.Dao;
import com.j256.ormlite.dao.DaoManager;
import com.j256.ormlite.stmt.DeleteBuilder;
import com.j256.ormlite.support.ConnectionSource;
import com.j256.ormlite.table.TableUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;
import xyz.jonesdev.sonar.api.database.model.Removal;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Shares removed entries (verified players or blacklisted addresses) between proxies that use the same database.
 * <p>
 * Every removal is written as a row; the other proxies read the rows they have not seen yet
 * during their periodic synchronization and remove the entry from their own cache.
 * The log is only active if {@code database.sync-interval} is enabled and the database can be shared.
 * This class is not thread-safe: every instance is only used by the database thread of its controller.
 */
public final class RemovalLog {
  public static final String VERIFIED = "verified";
  public static final String BLACKLIST = "blacklist";
  // Rows are only needed until every proxy has synchronized once
  private static final long MAX_AGE = TimeUnit.DAYS.toMillis(1L);

  private final @NotNull String type;
  private @Nullable Dao<Removal, Integer> dao;
  // Highest row that has already been applied
  private int lastId;
  // Rows written by this proxy, which do not have to be applied again
  private final Set<Integer> ownIds = new HashSet<>();

  /**
   * @param connectionSource The shared database connection or {@code null} if there is no database
   * @param type             {@link #VERIFIED} or {@link #BLACKLIST}
   */
  public RemovalLog(final @Nullable ConnectionSource connectionSource, final @NotNull String type) {
    this.type = type;
    final SonarConfiguration.Database database = Sonar.get0().getConfig().getDatabase();
    if (connectionSource == null || database.getSyncInterval() <= 0
      || database.getType() == SonarConfiguration.Database.Type.H2) {
      return;
    }
    try {
      TableUtils.createTableIfNotExists(connectionSource, Removal.class);
      final Dao<Removal, Integer> createdDao = DaoManager.createDao(connectionSource, Removal.class);
      final DeleteBuilder<Removal, Integer> deleteBuilder = createdDao.deleteBuilder();
      deleteBuilder.where().lt(Removal.TIMESTAMP_COLUMN, new Timestamp(System.currentTimeMillis() - MAX_AGE));
      deleteBuilder.delete();
      // The cache is loaded from the database after this, so older removals are already applied
      final Removal newest = createdDao.queryBuilder().orderBy(Removal.ID_COLUMN, false).queryForFirst();
      lastId = newest == null ? 0 : newest.getId();
      dao = createdDao;
    } catch (SQLException exception) {
      Sonar.get0().getLogger().error("Could not prepare the removals table: {}", exception);
    }
  }

  /**
   * Tells the other proxies that an entry has been removed
   *
   * @param entry The removed entry or {@link Removal#ALL}
   */
  public void record(final @NotNull String entry) throws SQLException {
    if (dao != null) {
      final Removal removal = new Removal(type, entry, System.currentTimeMillis());
      dao.create(removal);
      ownIds.add(removal.getId());
    }
  }

  /**
   * @return The entries that other proxies removed since the last call
   */
  public @NotNull List<String> poll() throws SQLException {
    if (dao == null) {
      return Collections.emptyList();
    }
    final List<Removal> removals = dao.queryBuilder().orderBy(Removal.ID_COLUMN, true).where()
      .gt(Removal.ID_COLUMN, lastId).and().eq(Removal.TYPE_COLUMN, type)
      .query();
    final List<String> entries = new ArrayList<>(removals.size());
    for (final Removal removal : removals) {
      lastId = removal.getId();
      if (!ownIds.remove(removal.getId())) {
        entries.add(removal.getEntry());
      }
    }
    return entries;
  }
}
