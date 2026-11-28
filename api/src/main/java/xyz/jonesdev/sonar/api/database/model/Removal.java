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

package xyz.jonesdev.sonar.api.database.model;

import com.j256.ormlite.field.DatabaseField;
import com.j256.ormlite.table.DatabaseTable;
import org.jetbrains.annotations.NotNull;

import java.sql.Timestamp;

/**
 * Entry that has been removed from the verified players or the blacklist.
 * Other proxies that share the same database read these rows to remove the entry from their own cache.
 */
@DatabaseTable(tableName = "sonar_removals")
public final class Removal {
  // Entry used when everything has been removed at once ('clear')
  public static final String ALL = "*";
  public static final String ID_COLUMN = "id";
  public static final String TYPE_COLUMN = "type";
  public static final String TIMESTAMP_COLUMN = "timestamp";

  @DatabaseField(columnName = ID_COLUMN, generatedId = true)
  private int id;

  @DatabaseField(columnName = TYPE_COLUMN, canBeNull = false, width = 16)
  private String type;

  @DatabaseField(columnName = "entry", canBeNull = false, width = 64)
  private String entry;

  @DatabaseField(columnName = TIMESTAMP_COLUMN, canBeNull = false)
  private Timestamp timestamp;

  /**
   * Required by ORMLite to create instances through reflection
   */
  Removal() {
  }

  public Removal(final @NotNull String type, final @NotNull String entry, final long timestamp) {
    this.type = type;
    this.entry = entry;
    this.timestamp = new Timestamp(timestamp);
  }

  public int getId() {
    return id;
  }

  public String getEntry() {
    return entry;
  }
}
