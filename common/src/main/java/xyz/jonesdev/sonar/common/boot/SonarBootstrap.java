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

package xyz.jonesdev.sonar.common.boot;

import com.alessiodp.libby.LibraryManager;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.j256.ormlite.logger.Level;
import com.j256.ormlite.logger.Logger;
import org.jetbrains.annotations.NotNull;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.SonarPlatform;
import xyz.jonesdev.sonar.api.SonarSupplier;
import xyz.jonesdev.sonar.api.command.subcommand.SubcommandRegistry;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;
import xyz.jonesdev.sonar.api.database.controller.AttackHistoryController;
import xyz.jonesdev.sonar.api.database.controller.BlacklistController;
import xyz.jonesdev.sonar.api.database.controller.VerifiedPlayerController;
import xyz.jonesdev.sonar.api.fingerprint.FingerprintingUtil;
import xyz.jonesdev.sonar.api.notification.ActionBarNotificationHandler;
import xyz.jonesdev.sonar.api.notification.ChatNotificationHandler;
import xyz.jonesdev.sonar.api.statistics.SonarStatistics;
import xyz.jonesdev.sonar.api.timer.SystemTimer;
import xyz.jonesdev.sonar.common.metrics.SonarMetricsServer;
import xyz.jonesdev.sonar.common.protocol.SonarPacketPreparer;
import xyz.jonesdev.sonar.common.ratelimit.CaffeineCacheRatelimiter;
import xyz.jonesdev.sonar.common.ratelimit.NoopCacheRatelimiter;
import xyz.jonesdev.sonar.common.service.ScheduledServiceManager;
import xyz.jonesdev.sonar.common.service.SubnetListService;
import xyz.jonesdev.sonar.common.statistics.GlobalSonarStatistics;
import xyz.jonesdev.sonar.common.subcommand.*;
import xyz.jonesdev.sonar.common.util.ProtocolUtil;

import java.io.File;
import java.time.Duration;
import java.util.Collections;

public abstract class SonarBootstrap<T> implements Sonar {
  private T plugin;
  private ActionBarNotificationHandler actionBarNotificationHandler;
  private ChatNotificationHandler chatNotificationHandler;
  private SonarConfiguration config;
  private VerifiedPlayerController verifiedPlayerController;
  private BlacklistController blacklistController;
  private AttackHistoryController attackHistoryController;
  private final LibraryManager libraryManager;
  private final SonarStatistics statistics;
  private final SonarPlatform platform;
  private final SubcommandRegistry subcommandRegistry;
  private final SystemTimer launchTimer = new SystemTimer();
  private final SonarMetricsServer metricsServer = new SonarMetricsServer();
  // Windows the long-lived caches were created with, so a reload only resets them if the window changed
  private int nameLimitWindow = -1;
  private int reputationWindow = -1;

  public SonarBootstrap(final @NotNull T plugin,
                        final @NotNull SonarPlatform platform,
                        final @NotNull File dataDirectory,
                        final @NotNull LibraryManager libraryManager) {
    // Load all libraries before anything else
    // HACK:
    // We manually load the libraries on BungeeCord beforehand,
    // so we skip this call to avoid loading libraries twice.
    // See SonarBungeePlugin.java#L40
    if (platform != SonarPlatform.BUNGEE) {
      LibraryLoader.loadLibraries(libraryManager, platform);
    }
    this.libraryManager = libraryManager;
    // Check if Netty is up to date
    ProtocolUtil.checkNettyVersion();
    // Set the Sonar API
    SonarSupplier.set(this);
    // Set the plugin instance
    this.plugin = plugin;
    this.platform = platform;
    // Load the rest of the components
    this.statistics = new GlobalSonarStatistics();
    this.actionBarNotificationHandler = new ActionBarNotificationHandler();
    this.chatNotificationHandler = new ChatNotificationHandler();
    this.config = new SonarConfiguration(dataDirectory);
    // Register all subcommands
    this.subcommandRegistry = new SubcommandRegistry();
    this.subcommandRegistry.register(
      new BlacklistCommand(),
      new VerifiedCommand(),
      new StatisticsCommand(),
      new VerboseCommand(),
      new ReloadCommand(),
      new DumpCommand(),
      new NotifyCommand(),
      new LockdownCommand(),
      new AllowlistCommand(),
      new HistoryCommand());
    // Hide unnecessary debug information
    Logger.setGlobalLogLevel(Level.WARNING);
  }

  public final void initialize() {
    getLogger().info("Successfully booted in {}s!", launchTimer);
    getLogger().info("Initializing shared components...");

    // Reload configuration
    reload();

    getLogger().info("Successfully initialized components in {}s!", launchTimer);
    getLogger().info("Enabling all tasks and features...");

    try {
      // Run the per-platform initialization method
      enable();

      // Start threads
      getLogger().info("Starting all managed threads...");
      ScheduledServiceManager.start();

      // Done
      getLogger().info("Done ({}s)!", launchTimer);
    } catch (Throwable throwable) {
      // An error has occurred
      getLogger().error("An error has occurred while launching Sonar: {}", throwable);
      throwable.printStackTrace(System.err);
    }
  }

  public abstract void enable();

  public final void reload() {
    // Load the configuration
    getConfig().load();

    // Load (or generate) the secret key used for the fingerprints of verified players
    FingerprintingUtil.loadKey(getConfig().getPluginFolder());

    // Warn player if they reloaded and changed the database type
    if (verifiedPlayerController != null
      && verifiedPlayerController.getCachedDatabaseType() != getConfig().getDatabase().getType()) {
      getLogger().warn("Reloading after changing the database type is not recommended as it may cause data loss.");
    }

    // Prepare cached packets
    getLogger().info("Taking cached snapshots of all packets...");
    SonarPacketPreparer.prepare();

    // Update ratelimiter cache
    getAntiBot().setRatelimiter(getConfig().getVerification().getReconnectDelay() > 0L
      ? new CaffeineCacheRatelimiter(Duration.ofMillis(getConfig().getVerification().getReconnectDelay()))
      : NoopCacheRatelimiter.INSTANCE);

    // Update blacklist cache
    final long blacklistTime = getConfig().getVerification().getBlacklistTime();
    final boolean blacklistExists = getAntiBot().getBlacklist() != null;
    // Make sure the blacklist is only set when we need it to prevent data loss
    if (!blacklistExists // Make sure we create a new cache if it doesn't exist yet
      || getAntiBot().getBlacklistTime() != blacklistTime) {
      // Create a new cache with the configured blacklist time
      getAntiBot().setBlacklist(Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMillis(getConfig().getVerification().getBlacklistTime()))
        .ticker(Ticker.systemTicker())
        .maximumSize(1_000_000L)
        .build());
      // Store the new blacklist time, so we don't have to reset the blacklist every reload
      getAntiBot().setBlacklistTime(blacklistTime);
      // Warn the user about changing the expiry of the blacklist values
      if (blacklistExists) {
        getLogger().warn("The blacklist has been reset as the duration of entries has changed.");
      }
    }

    // Update the server list ping cache
    final long serverListPingMaxAge = getConfig().getVerification().getServerListPing().getMaxAge();
    if (getAntiBot().getServerListPings() == null || getAntiBot().getServerListPingMaxAge() != serverListPingMaxAge) {
      getAntiBot().setServerListPings(Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMillis(serverListPingMaxAge))
        .ticker(Ticker.systemTicker())
        // Limit the size since bots could flood the server with pings
        .maximumSize(250_000L)
        .build());
      getAntiBot().setServerListPingMaxAge(serverListPingMaxAge);
    }

    // Counters for the server list rate limit; entries expire a fixed time after the first request
    getAntiBot().setServerListRequests(Caffeine.newBuilder()
      .expireAfterWrite(Duration.ofMillis(getConfig().getServerListRateLimitWindow()))
      .ticker(Ticker.systemTicker())
      .maximumSize(250_000L)
      .build());

    // Counters for the username pattern check during attacks
    getAntiBot().setNamePatterns(Caffeine.newBuilder()
      .expireAfterWrite(Duration.ofMillis(getConfig().getVerification().getNamePattern().getWindow()))
      .ticker(Ticker.systemTicker())
      .maximumSize(100_000L)
      .build());

    // Counters for the TCP connection limit
    getAntiBot().setConnectionCounts(Caffeine.newBuilder()
      .expireAfterWrite(Duration.ofMillis(getConfig().getConnectionLimitWindow()))
      .ticker(Ticker.systemTicker())
      .maximumSize(250_000L)
      .build());

    // Usernames that have been verified per address (name limit)
    final int newNameLimitWindow = getConfig().getVerification().getNameLimit().getWindow();
    if (nameLimitWindow != newNameLimitWindow) {
      nameLimitWindow = newNameLimitWindow;
      getAntiBot().setVerifiedNames(Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(newNameLimitWindow))
        .ticker(Ticker.systemTicker())
        .maximumSize(100_000L)
        .build());
    }

    // Failed verifications per subnet (reputation)
    final int newReputationWindow = getConfig().getVerification().getReputation().getWindow();
    if (reputationWindow != newReputationWindow) {
      reputationWindow = newReputationWindow;
      getAntiBot().setFailedVerifications(Caffeine.newBuilder()
        .expireAfterWrite(Duration.ofMinutes(newReputationWindow))
        .ticker(Ticker.systemTicker())
        .maximumSize(250_000L)
        .build());
    }

    // Stop the blacklist and attack history controllers before their database connection is closed
    if (blacklistController != null) {
      blacklistController.close();
    }
    if (attackHistoryController != null) {
      attackHistoryController.close();
    }

    // Reinitialize database controller
    if (verifiedPlayerController != null) {
      // Close the old connection first
      verifiedPlayerController.close();
    }
    verifiedPlayerController = new VerifiedPlayerController(libraryManager);

    // Reinitialize the persistent blacklist (shares the connection of the verified players)
    blacklistController = new BlacklistController(getConfig().getDatabase().isPersistBlacklist()
      ? verifiedPlayerController.getConnectionSource() : null);
    blacklistController.load(getAntiBot().getBlacklist(), blacklistTime);

    // Reinitialize the attack history (shares the connection of the verified players)
    attackHistoryController = new AttackHistoryController(verifiedPlayerController.getConnectionSource(),
      getConfig().getAttackHistoryMaxEntries(),
      attackHistoryController == null ? Collections.emptyList() : attackHistoryController.getRecords());

    // Load the datacenter, VPN and country networks in the background
    SubnetListService.apply();

    // Start, restart or stop the metrics endpoint
    metricsServer.apply(getConfig().getMetrics());
  }

  public final void shutdown() {
    // Initialize the shutdown process
    getLogger().info("Starting shutdown process...");
    // Interrupt threads
    ScheduledServiceManager.stop();
    // Stop the metrics endpoint
    metricsServer.stop();
    // Stop downloading the lists of networks
    SubnetListService.stop();
    // Stop the blacklist and attack history controllers before closing the database connection
    if (blacklistController != null) {
      blacklistController.close();
    }
    if (attackHistoryController != null) {
      attackHistoryController.close();
    }
    // Close database connection if present
    if (verifiedPlayerController != null) {
      verifiedPlayerController.close();
    }
    // Run the per-platform disable method
    disable();
    // Thank the user for using Sonar
    getLogger().info("Successfully shut down. Goodbye!");
  }

  public abstract void disable();

  public T getPlugin() {
    return this.plugin;
  }

  public ActionBarNotificationHandler getActionBarNotificationHandler() {
    return this.actionBarNotificationHandler;
  }

  public ChatNotificationHandler getChatNotificationHandler() {
    return this.chatNotificationHandler;
  }

  public SonarConfiguration getConfig() {
    return this.config;
  }

  public VerifiedPlayerController getVerifiedPlayerController() {
    return this.verifiedPlayerController;
  }

  public BlacklistController getBlacklistController() {
    return this.blacklistController;
  }

  public AttackHistoryController getAttackHistoryController() {
    return this.attackHistoryController;
  }

  public LibraryManager getLibraryManager() {
    return this.libraryManager;
  }

  public SonarStatistics getStatistics() {
    return this.statistics;
  }

  public SonarPlatform getPlatform() {
    return this.platform;
  }

  public SubcommandRegistry getSubcommandRegistry() {
    return this.subcommandRegistry;
  }

  public SystemTimer getLaunchTimer() {
    return this.launchTimer;
  }

  public SonarBootstrap(final LibraryManager libraryManager, final SonarStatistics statistics, final SonarPlatform platform, final SubcommandRegistry subcommandRegistry) {
    this.libraryManager = libraryManager;
    this.statistics = statistics;
    this.platform = platform;
    this.subcommandRegistry = subcommandRegistry;
  }

  public void setActionBarNotificationHandler(final ActionBarNotificationHandler actionBarNotificationHandler) {
    this.actionBarNotificationHandler = actionBarNotificationHandler;
  }

  public void setChatNotificationHandler(final ChatNotificationHandler chatNotificationHandler) {
    this.chatNotificationHandler = chatNotificationHandler;
  }
}
