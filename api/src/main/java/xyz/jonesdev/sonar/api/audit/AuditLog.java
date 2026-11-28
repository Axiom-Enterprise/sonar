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

package xyz.jonesdev.sonar.api.audit;

import org.jetbrains.annotations.NotNull;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;
import xyz.jonesdev.sonar.api.webhook.DiscordWebhook;
import xyz.jonesdev.sonar.api.webhook.GenericWebhook;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Records who changed the protection (blacklist, verified players, allowlist, lockdown, configuration).
 * <p>
 * Every action is appended to {@code audit.log} inside the plugin folder.
 * Actions that weaken or lock the server can additionally be sent to the configured webhooks.
 */
public final class AuditLog {
  // Executor of actions that Sonar performs on its own (e.g. the automatic lockdown)
  public static final String AUTOMATIC = "Sonar";
  private static final String FILE_NAME = "audit.log";
  private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    .withZone(ZoneId.systemDefault());

  /**
   * @param executor Name of the player (or console) that performed the action
   * @param action   Description of the action, e.g. {@code blacklist add 1.2.3.4}
   * @param notify   Whether the action should also be sent to the webhooks
   */
  public static void record(final @NotNull String executor, final @NotNull String action, final boolean notify) {
    final SonarConfiguration config = Sonar.get0().getConfig();
    // Line breaks would allow forging additional entries
    final String safeExecutor = stripLineBreaks(executor);
    final String safeAction = stripLineBreaks(action);
    if (config.isAuditLogEnabled()) {
      append(new File(config.getPluginFolder(), FILE_NAME),
        DATE_FORMAT.format(Instant.now()) + " | " + safeExecutor + " | " + safeAction + System.lineSeparator());
    }
    if (notify) {
      postWebhooks(config.getWebhook(), safeExecutor, safeAction);
    }
  }

  private static synchronized void append(final @NotNull File file, final @NotNull String line) {
    try {
      Files.write(file.toPath(), line.getBytes(StandardCharsets.UTF_8),
        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException exception) {
      Sonar.get0().getLogger().error("Could not write to {}: {}", file.getAbsolutePath(), exception);
    }
  }

  private static void postWebhooks(final SonarConfiguration.@NotNull Webhook config,
                                   final @NotNull String executor,
                                   final @NotNull String action) {
    final long timestamp = System.currentTimeMillis() / 1000L;
    final DiscordWebhook discordWebhook = config.getDiscordWebhook();
    if (discordWebhook != null && config.isSecurityEmbedEnabled()) {
      discordWebhook.post(() -> {
        final SonarConfiguration.Webhook.Embed embed = config.getSecurityEmbed();
        final String description = embed.getDescription()
          .replace("<executor>", executor)
          .replace("<action>", action)
          .replace("<timestamp>", String.valueOf(timestamp));
        return new SonarConfiguration.Webhook.Embed(
          embed.getTitle(), embed.getTitleUrl(), description, embed.getR(), embed.getG(), embed.getB());
      });
    }
    final GenericWebhook genericWebhook = config.getGenericWebhook();
    if (genericWebhook != null) {
      final Map<String, Object> data = new LinkedHashMap<>();
      data.put("executor", executor);
      data.put("action", action);
      genericWebhook.post(GenericWebhook.SECURITY, data);
    }
  }

  private static @NotNull String stripLineBreaks(final @NotNull String value) {
    return value.replace('\n', ' ').replace('\r', ' ');
  }

  private AuditLog() {
    throw new UnsupportedOperationException("This is a utility class and cannot be instantiated");
  }
}
