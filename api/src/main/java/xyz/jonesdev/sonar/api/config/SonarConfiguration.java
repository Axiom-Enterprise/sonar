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

package xyz.jonesdev.sonar.api.config;

import com.alessiodp.libby.Library;
import com.j256.ormlite.db.DatabaseType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.antibot.RiskSignal;
import xyz.jonesdev.sonar.api.antibot.subnet.SubnetRange;
import xyz.jonesdev.sonar.api.antibot.subnet.SubnetRangeSet;
import xyz.jonesdev.sonar.api.command.SonarCommand;
import xyz.jonesdev.sonar.api.database.ormlite.H2DatabaseTypeAdapter;
import xyz.jonesdev.sonar.api.database.ormlite.MariaDbDatabaseTypeAdapter;
import xyz.jonesdev.sonar.api.database.ormlite.MysqlDatabaseTypeAdapter;
import xyz.jonesdev.sonar.api.database.ormlite.PostgresDatabaseTypeAdapter;
import xyz.jonesdev.sonar.api.webhook.DiscordWebhook;
import xyz.jonesdev.sonar.api.webhook.GenericWebhook;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SonarConfiguration {
  private final SimpleYamlConfig generalConfig;
  private final SimpleYamlConfig messagesConfig;
  private final SimpleYamlConfig webhookConfig;
  private final File languageFile;
  private final File pluginFolder;
  private Language language;

  public SonarConfiguration(final @NotNull File pluginFolder) {
    this.pluginFolder = pluginFolder;
    this.messagesConfig = new SimpleYamlConfig(new File(pluginFolder, "messages.yml"));
    this.generalConfig = new SimpleYamlConfig(new File(pluginFolder, "config.yml"));
    this.webhookConfig = new SimpleYamlConfig(new File(pluginFolder, "webhook.yml"));
    this.languageFile = new File(pluginFolder, "language.properties");
  }

  private static final Language DEFAULT_FALLBACK_LANGUAGE = Language.EN;

  private Language getPreferredLanguage() {
    if (!languageFile.exists()) {
      final URL defaultLanguageFile = Sonar.class.getResource("/assets/language.properties");
      // Make sure the file actually exists before trying to copy it
      if (defaultLanguageFile == null) {
        Sonar.get0().getLogger().error("Cannot check for custom language (is the file missing?)");
        return DEFAULT_FALLBACK_LANGUAGE;
      }
      // Copy the file to the plugin data directory
      try (final InputStream inputStream = defaultLanguageFile.openStream()) {
        Files.copy(inputStream, languageFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException exception) {
        Sonar.get0().getLogger().error("Error copying file: {}", exception);
        return DEFAULT_FALLBACK_LANGUAGE;
      }
    }

    // Try to read the property from the file
    try (final InputStream input = new FileInputStream(languageFile)) {
      final Properties properties = new Properties();
      properties.load(input);
      final String property = properties.getProperty("language");
      try {
        // Try parsing the property as a language
        return Language.fromCode(property);
      } catch (Throwable throwable) {
        Sonar.get0().getLogger().error("Could not find requested language: {}", throwable);
        Sonar.get0().getLogger().error("You can view a full list of valid language codes here:");
        Sonar.get0().getLogger().error("https://en.wikipedia.org/wiki/List_of_ISO_639_language_codes");
        Sonar.get0().getLogger().error("If a translation does not exist yet, Sonar will use English (en).");
      }
    } catch (IOException exception) {
      Sonar.get0().getLogger().error("Error reading language file: {}", exception);
    }
    return DEFAULT_FALLBACK_LANGUAGE;
  }

  public void load() {
    // Make sure the plugin folder actually exists before trying to copy files into it
    if (!pluginFolder.exists() && !pluginFolder.mkdirs()) {
      throw new IllegalStateException("Could not create plugin folder (insufficient permissions?)");
    }

    // Generate the language file and check what it's set to
    language = getPreferredLanguage();
    if (language == Language.SYSTEM) {
      try {
        // Try using the system language to determine the language file
        final String property = System.getProperty("user.language", "en");
        language = Language.fromCode(property);
        // Make sure the user knows that we're using the system language for translations
        Sonar.get0().getLogger().info("Using system language ({}) for translations.", language);
      } catch (Exception exception) {
        Sonar.get0().getLogger().warn("Could not use system language for translations.");
        Sonar.get0().getLogger().warn("Using default language ({}) for translations.", language);
      }
    } else {
      Sonar.get0().getLogger().info("Using custom language ({}) for translations.", language);
    }

    // Load all configurations
    try {
      generalConfig.load(getAsset("config", language));
      messagesConfig.load(getAsset("messages", language));
      webhookConfig.load(getAsset("webhook", language));
    } catch (Exception exception) {
      throw new IllegalStateException("Error loading configuration", exception);
    }

    // Load all values
    loadValues();
  }

  public void loadValues() {
    // Since we are loading from a file, we don't need to provide default values

    // General settings
    logPlayerAddresses = generalConfig.getBoolean("general.log-player-addresses");
    maxOnlinePerIp = clamp(generalConfig.getInt("general.max-online-per-ip"), -1, 99);
    loadAllowlist();
    serverListRateLimitMaxPings = clamp(generalConfig.getInt("general.server-list-rate-limit.max-pings"), 0, 1000);
    serverListRateLimitWindow = clamp(generalConfig.getInt("general.server-list-rate-limit.window"), 1000, 600000);
    connectionLimitMaxConnections = clamp(generalConfig.getInt("general.connection-limit.max-connections"), 0, 10000);
    connectionLimitWindow = clamp(generalConfig.getInt("general.connection-limit.window"), 100, 600000);

    // Lockdown
    lockdownDefaultDuration = clamp(generalConfig.getInt("lockdown.default-duration"), 1, 10080);
    autoLockdownJoinsPerSecond = clamp(generalConfig.getInt("lockdown.automatic.joins-per-second"), 0, 1000000);
    autoLockdownDuration = clamp(generalConfig.getInt("lockdown.automatic.duration"), 1, 10080);

    // Audit log
    auditLogEnabled = generalConfig.getBoolean("audit-log.enabled");

    // Attack history
    attackHistoryMaxEntries = clamp(generalConfig.getInt("attack-history.max-entries"), 0, 10000);

    // Metrics
    metrics.enabled = generalConfig.getBoolean("metrics.enabled");
    metrics.host = generalConfig.getString("metrics.host");
    metrics.port = clamp(generalConfig.getInt("metrics.port"), 1, 65535);
    metrics.token = resolveEnvironment(generalConfig.getString("metrics.token"));
    // Without a token, everyone who can reach the endpoint can read the statistics
    if (metrics.enabled && metrics.token.isEmpty() && !isLoopback(metrics.host)) {
      Sonar.get0().getLogger().warn("The metrics endpoint listens on {} without a token.", metrics.host);
      Sonar.get0().getLogger().warn("Set 'metrics.token' or change 'metrics.host' to 127.0.0.1 to protect it.");
    }

    // Attack tracker
    minPlayersForAttack = clamp(generalConfig.getInt("attack-tracker.min-players-for-attack"), 2, 1024);
    minAttackDuration = clamp(generalConfig.getInt("attack-tracker.min-attack-duration"), 1000, 900000);
    minAttackThreshold = clamp(generalConfig.getInt("attack-tracker.min-attack-threshold"), 0, 20);
    attackCooldownDelay = clamp(generalConfig.getInt("attack-tracker.attack-cooldown-delay"), 100, 30000);
    adaptiveAttackDetection = generalConfig.getBoolean("attack-tracker.adaptive.enabled");
    adaptiveAttackMultiplier = Math.min(Math.max(generalConfig.getDouble("attack-tracker.adaptive.multiplier"), 1D), 100D);

    // Database
    database.type = Database.Type.valueOf(generalConfig.getString("database.type").toUpperCase());
    database.maximumAge = clamp(generalConfig.getInt("database.maximum-age"), 1, 365);
    database.persistBlacklist = generalConfig.getBoolean("database.persist-blacklist");
    database.syncInterval = clamp(generalConfig.getInt("database.sync-interval"), 0, 3600);

    // Queue
    queue.maxQueuePolls = clamp(generalConfig.getInt("queue.max-polls"), 1, 1000);

    // Verification
    verification.timing = Verification.Timing.valueOf(generalConfig.getString("verification.timing"));
    // Warn the user if the verification timing is set to NEVER
    if (verification.timing == Verification.Timing.NEVER) {
      Sonar.get0().getLogger().warn(" ");
      Sonar.get0().getLogger().warn("You have set the verification timing to 'NEVER'.");
      Sonar.get0().getLogger().warn("Sonar will NOT perform the bot verification at all, therefore making it useless.");
      Sonar.get0().getLogger().warn("It is highly suggested to set this option to either 'DURING_ATTACK' or 'ALWAYS'.");
      Sonar.get0().getLogger().warn("Please only edit this option if you really know what you are doing.");
      Sonar.get0().getLogger().warn(" ");
    }

    verification.gravity.timing = Verification.Timing.valueOf(generalConfig.getString("verification.checks.gravity.timing"));
    verification.gravity.collisionTiming = Verification.Timing.valueOf(generalConfig.getString("verification.checks.collision.timing"));
    verification.gravity.captchaOnFail = generalConfig.getBoolean("verification.checks.gravity.captcha-on-fail");
    verification.gravity.maxMovementTicks = clamp(generalConfig.getInt("verification.checks.gravity.max-movement-ticks"), 2, 100);

    verification.vehicle.timing = Verification.Timing.valueOf(generalConfig.getString("verification.checks.vehicle.timing"));
    verification.vehicle.minimumPackets = clamp(generalConfig.getInt("verification.checks.vehicle.minimum-packets"), 0, 20);

    verification.map.timing = Verification.Timing.valueOf(generalConfig.getString("verification.checks.map-captcha.timing"));
    verification.map.precomputeAmount = clamp(generalConfig.getInt("verification.checks.map-captcha.precompute"), 10, 5000);
    verification.map.maxDuration = clamp(generalConfig.getInt("verification.checks.map-captcha.max-duration"), 5000, 360000);
    verification.map.maxTries = clamp(generalConfig.getInt("verification.checks.map-captcha.max-tries"), 1, 100);
    verification.map.alphabet = generalConfig.getString("verification.checks.map-captcha.alphabet");
    verification.map.backgroundImage = null;
    verification.map.placeInOffhand = generalConfig.getBoolean("verification.checks.map-captcha.place-in-offhand");

    final String backgroundPath = generalConfig.getString("verification.checks.map-captcha.background");
    if (!backgroundPath.isEmpty()) {
      final File backgroundFile = new File(pluginFolder, backgroundPath);
      if (backgroundFile.exists()) {
        verification.map.backgroundImage = backgroundFile;
      } else {
        Sonar.get0().getLogger().error("Could not find background image {}", backgroundFile.getAbsolutePath());
      }
    }

    verification.serverListPing.timing = Verification.Timing.valueOf(generalConfig.getString("verification.checks.server-list-ping.timing"));
    verification.serverListPing.maxAge = clamp(generalConfig.getInt("verification.checks.server-list-ping.max-age"), 1000, 3600000);

    verification.hostname.enabled = generalConfig.getBoolean("verification.checks.hostname.enabled");
    verification.hostname.allowed = trimmedList("verification.checks.hostname.allowed", true);
    verification.hostname.hideServerList = generalConfig.getBoolean("verification.checks.hostname.hide-server-list");
    verification.hostname.honeypot = trimmedList("verification.checks.hostname.honeypot", true);

    verification.namePattern.enabled = generalConfig.getBoolean("verification.checks.name-pattern.enabled");
    verification.namePattern.threshold = clamp(generalConfig.getInt("verification.checks.name-pattern.threshold"), 2, 1000);
    verification.namePattern.window = clamp(generalConfig.getInt("verification.checks.name-pattern.window"), 1000, 600000);

    verification.brand.enabled = generalConfig.getBoolean("verification.checks.client-brand.enabled");
    verification.brand.validRegex = Pattern.compile(generalConfig.getString("verification.checks.client-brand.valid-regex"));
    verification.brand.maxLength = generalConfig.getInt("verification.checks.client-brand.max-length");

    verification.clientInformation.enabled = generalConfig.getBoolean("verification.checks.client-information.enabled");
    verification.clientInformation.validLocaleRegex = Pattern.compile(
      generalConfig.getString("verification.checks.client-information.valid-locale-regex"));

    loadSubnetList(verification.datacenter, "verification.checks.datacenter");
    loadSubnetList(verification.country, "verification.checks.country");
    verification.country.allowlistMode = "ALLOWLIST".equalsIgnoreCase(
      generalConfig.getString("verification.checks.country.mode").trim());

    verification.nameLimit.maxNames = clamp(generalConfig.getInt("verification.checks.name-limit.max-names"), 0, 1000);
    verification.nameLimit.window = clamp(generalConfig.getInt("verification.checks.name-limit.window"), 1, 10080);

    verification.reputation.failedThreshold = clamp(generalConfig.getInt("verification.checks.reputation.failed-threshold"), 0, 1000);
    verification.reputation.window = clamp(generalConfig.getInt("verification.checks.reputation.window"), 1, 10080);

    verification.subnetLimit.timing = Verification.Timing.valueOf(generalConfig.getString("verification.checks.subnet-limit.timing"));
    verification.subnetLimit.maxVerifying = clamp(generalConfig.getInt("verification.checks.subnet-limit.max-verifying"), 0, 1000);
    verification.subnetLimit.ipv4Prefix = clamp(generalConfig.getInt("verification.checks.subnet-limit.ipv4-prefix"), 8, 32);
    verification.subnetLimit.ipv6Prefix = clamp(generalConfig.getInt("verification.checks.subnet-limit.ipv6-prefix"), 32, 128);

    verification.latency.maxPing = clamp(generalConfig.getInt("verification.checks.latency.max-ping"), 0, 30000);
    verification.latency.suspiciousPing = clamp(generalConfig.getInt("verification.checks.latency.suspicious-ping"), 0, 30000);

    verification.riskScore.enabled = generalConfig.getBoolean("verification.risk-score.enabled");
    verification.riskScore.threshold = clamp(generalConfig.getInt("verification.risk-score.threshold"), 1, 100);
    for (final RiskSignal signal : RiskSignal.values()) {
      verification.riskScore.weights.put(signal,
        clamp(generalConfig.getInt("verification.risk-score.weights." + signal.getConfigKey()), 0, 100));
    }

    verification.timeOfDay = clamp(generalConfig.getInt("verification.time-of-day"), 0, 24000);
    verification.gamemode = Verification.Gamemode.valueOf(generalConfig.getString("verification.gamemode"));
    verification.validNameRegex = Pattern.compile(generalConfig.getString("verification.checks.valid-name-regex"));

    verification.checkGeyser = generalConfig.getBoolean("verification.check-geyser-players");
    verification.checkEagler = generalConfig.getBoolean("verification.check-eagler-players");
    verification.logConnections = generalConfig.getBoolean("verification.log-connections");
    verification.logDuringAttack = generalConfig.getBoolean("verification.log-during-attack");
    verification.debugXYZPositions = generalConfig.getBoolean("verification.debug-xyz-positions");
    verification.readTimeout = clamp(generalConfig.getInt("verification.read-timeout"), 1000, 30000);
    verification.writeTimeout = clamp(generalConfig.getInt("verification.write-timeout"), 1000, 30000);
    verification.maxPacketCount = clamp(generalConfig.getInt("verification.max-packets"), 200, 9999);
    verification.reconnectDelay = clamp(generalConfig.getInt("verification.rejoin-delay"), 0, 100000);
    verification.rememberTime = clamp(generalConfig.getInt("verification.remember-time"), 0, 86400000);
    verification.blacklistTime = clamp(generalConfig.getInt("verification.blacklist-time"), 0, 86400000);
    verification.blacklistThreshold = clamp(generalConfig.getInt("verification.blacklist-threshold"), 0, 100);
    verification.blacklistIpv4Prefix = clamp(generalConfig.getInt("verification.blacklist-ipv4-prefix"), 8, 32);
    verification.blacklistIpv6Prefix = clamp(generalConfig.getInt("verification.blacklist-ipv6-prefix"), 32, 128);
    verification.blacklistedProtocols.clear();
    verification.blacklistedProtocols.addAll(generalConfig.getIntList("verification.blacklisted-protocols"));

    // Webhooks
    webhook.url = resolveEnvironment(webhookConfig.getString("webhook.url"));
    webhook.username = webhookConfig.getString("webhook.username");
    webhook.avatarUrl = webhookConfig.getString("webhook.avatar-url");
    webhook.content = webhookConfig.getString("webhook.content");
    webhook.footer.text = webhookConfig.getString("webhook.embed.footer.text");
    webhook.footer.iconUrl = webhookConfig.getString("webhook.embed.footer.icon-url");
    webhook.embed.title = webhookConfig.getString("webhook.embed.title");
    webhook.embed.titleUrl = webhookConfig.getString("webhook.embed.title-url");
    webhook.embed.description = String.join("\n", webhookConfig.getStringList("webhook.embed.description"));
    webhook.embed.r = webhookConfig.getInt("webhook.embed.color.red");
    webhook.embed.g = webhookConfig.getInt("webhook.embed.color.green");
    webhook.embed.b = webhookConfig.getInt("webhook.embed.color.blue");
    webhook.startEmbedEnabled = webhookConfig.getBoolean("webhook.attack-start-embed.enabled");
    webhook.startEmbed.title = webhookConfig.getString("webhook.attack-start-embed.title");
    webhook.startEmbed.titleUrl = webhookConfig.getString("webhook.attack-start-embed.title-url");
    webhook.startEmbed.description = String.join("\n", webhookConfig.getStringList("webhook.attack-start-embed.description"));
    webhook.startEmbed.r = webhookConfig.getInt("webhook.attack-start-embed.color.red");
    webhook.startEmbed.g = webhookConfig.getInt("webhook.attack-start-embed.color.green");
    webhook.startEmbed.b = webhookConfig.getInt("webhook.attack-start-embed.color.blue");
    webhook.securityEmbedEnabled = webhookConfig.getBoolean("webhook.security-embed.enabled");
    webhook.securityEmbed.title = webhookConfig.getString("webhook.security-embed.title");
    webhook.securityEmbed.titleUrl = webhookConfig.getString("webhook.security-embed.title-url");
    webhook.securityEmbed.description = String.join("\n", webhookConfig.getStringList("webhook.security-embed.description"));
    webhook.securityEmbed.r = webhookConfig.getInt("webhook.security-embed.color.red");
    webhook.securityEmbed.g = webhookConfig.getInt("webhook.security-embed.color.green");
    webhook.securityEmbed.b = webhookConfig.getInt("webhook.security-embed.color.blue");

    final String genericWebhookUrl = resolveEnvironment(webhookConfig.getString("generic-webhook.url")).trim();
    webhook.genericWebhook = genericWebhookUrl.isEmpty() ? null : new GenericWebhook(genericWebhookUrl);

    if (!webhook.url.isEmpty()) {
      if (webhook.username.isEmpty()) {
        throw new IllegalStateException("Webhook username cannot be empty");
      }
      webhook.discordWebhook = new DiscordWebhook(webhook.url);
    } else if (webhook.discordWebhook != null) {
      // Reset if Discord webhooks were disabled
      webhook.discordWebhook = null;
    }

    // Messages
    prefix = MiniMessage.miniMessage().deserialize(messagesConfig.getString("prefix"));

    final String noPermissionMessage = messagesConfig.getString("commands.no-permission");
    if (noPermissionMessage.isEmpty()) {
      noPermission = null;
    } else {
      noPermission = MiniMessage.miniMessage().deserialize(noPermissionMessage,
        Placeholder.component("prefix", prefix));
    }

    SonarCommand.prepareCachedTabSuggestions();

    supportUrl = messagesConfig.getString("support-url")
      .replace("jonesdev.xyz", "sonar.top") // Migration: Replace legacy URL
      .trim();
    if (supportUrl.contains("://sonar.top/")) {
      Sonar.get0().getLogger().warn("Consider entering a custom support URL (if applicable).");
    }
    header = MiniMessage.miniMessage().deserialize(
      String.join("<newline>", messagesConfig.getStringList("header")),
      Placeholder.unparsed("support-url", supportUrl),
      Placeholder.component("prefix", prefix));
    footer = MiniMessage.miniMessage().deserialize(
      String.join("<newline>", messagesConfig.getStringList("footer")),
      Placeholder.unparsed("support-url", supportUrl),
      Placeholder.component("prefix", prefix));

    tooManyOnlinePerIp = deserializeDisconnectMessage("too-many-online-per-ip");
    verification.currentlyPreparing = deserializeDisconnectMessage("verification.currently-preparing");
    verification.unsupportedVersion = deserializeDisconnectMessage("verification.unsupported-version");
    verification.tooFastReconnect = deserializeDisconnectMessage("verification.too-fast-reconnect");
    verification.alreadyVerifying = deserializeDisconnectMessage("verification.already-verifying");
    verification.alreadyQueued = deserializeDisconnectMessage("verification.already-queued");
    verification.blacklisted = deserializeDisconnectMessage("verification.blacklisted");
    verification.invalidUsername = deserializeDisconnectMessage("verification.invalid-username");
    verification.protocolBlacklisted = deserializeDisconnectMessage("verification.blacklisted-protocol");
    verification.verificationSuccess = deserializeDisconnectMessage("verification.success");
    verification.verificationFailed = deserializeDisconnectMessage("verification.failed");
    verification.serverListPingRequired = deserializeDisconnectMessage("verification.server-list-ping-required");
    verification.invalidHostname = deserializeDisconnectMessage("verification.invalid-hostname");
    verification.namePatternBlocked = deserializeDisconnectMessage("verification.name-pattern-blocked");
    verification.lockdown = deserializeDisconnectMessage("verification.lockdown");
    verification.datacenterBlocked = deserializeDisconnectMessage("verification.datacenter-blocked");
    verification.subnetLimitReached = deserializeDisconnectMessage("verification.subnet-limit");
    verification.countryBlocked = deserializeDisconnectMessage("verification.country-blocked");
    verification.nameLimitReached = deserializeDisconnectMessage("verification.name-limit");

    verboseAnimation = Collections.unmodifiableList(messagesConfig.getStringList("verbose.animation"));
  }

  /**
   * @param path      Path of a list inside config.yml
   * @param lowerCase Whether the entries should be converted to lower case
   * @return The trimmed entries of the list without empty entries
   */
  private @NotNull List<String> trimmedList(final @NotNull String path, final boolean lowerCase) {
    final List<String> entries = new ArrayList<>();
    for (final String raw : generalConfig.getStringList(path)) {
      final String entry = raw.trim();
      if (!entry.isEmpty()) {
        entries.add(lowerCase ? entry.toLowerCase(Locale.ROOT) : entry);
      }
    }
    return Collections.unmodifiableList(entries);
  }

  private void loadSubnetList(final Verification.@NotNull SubnetList list, final @NotNull String path) {
    list.timing = Verification.Timing.valueOf(generalConfig.getString(path + ".timing"));
    list.files = trimmedList(path + ".files", false);
    list.urls = trimmedList(path + ".urls", false);
    list.refreshInterval = clamp(generalConfig.getInt(path + ".refresh-interval"), 1, 720);
  }

  private static final Pattern ENVIRONMENT_VARIABLE = Pattern.compile("^\\$\\{([A-Za-z_][A-Za-z0-9_]*)}$");

  /**
   * Allows secrets to be kept out of the configuration files:
   * a value like {@code ${SONAR_DB_PASSWORD}} is replaced by the environment variable of that name.
   *
   * @param value The value from the configuration
   * @return The value of the environment variable, or the given value if it is not a placeholder
   */
  public static @NotNull String resolveEnvironment(final @NotNull String value) {
    final Matcher matcher = ENVIRONMENT_VARIABLE.matcher(value.trim());
    if (!matcher.matches()) {
      return value;
    }
    final String resolved = System.getenv(matcher.group(1));
    if (resolved == null) {
      Sonar.get0().getLogger().warn("The environment variable {} is not set.", matcher.group(1));
      return "";
    }
    return resolved;
  }

  private static boolean isLoopback(final @NotNull String host) {
    final String trimmed = host.trim();
    return trimmed.startsWith("127.") || trimmed.equals("::1") || trimmed.equalsIgnoreCase("localhost");
  }

  /**
   * Parses all allowlist entries; invalid entries are skipped and reported in the console.
   */
  private void loadAllowlist() {
    final List<SubnetRange> ranges = new ArrayList<>();
    for (final String raw : generalConfig.getStringList("general.allowlist")) {
      final SubnetRange range = SubnetRange.parse(raw);
      if (range == null) {
        Sonar.get0().getLogger().error("Invalid allowlist entry '{}' (expected an IP address or CIDR range)", raw);
        continue;
      }
      // A prefix of 0 matches every address, which would disable the entire protection
      if (range.getPrefixLength() == 0) {
        Sonar.get0().getLogger().warn("The allowlist entry '{}' matches EVERY address and disables Sonar!", raw);
      }
      ranges.add(range);
    }
    allowlist = Collections.unmodifiableList(ranges);
    allowlistSet = SubnetRangeSet.of(ranges);
    if (!allowlist.isEmpty()) {
      Sonar.get0().getLogger().info("Loaded {} allowlist entries.", allowlist.size());
    }
  }

  /**
   * Adds an entry to the allowlist, saves it to the configuration file and applies it immediately.
   *
   * @param raw The IP address or CIDR range as typed by the user
   * @return {@code false} if the entry is invalid or already on the allowlist
   * @throws Exception if the configuration file could not be saved
   */
  public synchronized boolean addToAllowlist(final @NotNull String raw) throws Exception {
    final SubnetRange range = SubnetRange.parse(raw);
    if (range == null || allowlist.contains(range)) {
      return false;
    }
    final List<String> entries = generalConfig.getStringList("general.allowlist");
    entries.add(raw.trim());
    saveAllowlist(entries);
    return true;
  }

  /**
   * Removes every entry that describes the same network as the given one,
   * saves the configuration file and applies the change immediately.
   *
   * @param raw The IP address or CIDR range as typed by the user
   * @return {@code false} if the entry is invalid or not on the allowlist
   * @throws Exception if the configuration file could not be saved
   */
  public synchronized boolean removeFromAllowlist(final @NotNull String raw) throws Exception {
    final SubnetRange range = SubnetRange.parse(raw);
    if (range == null) {
      return false;
    }
    final List<String> entries = generalConfig.getStringList("general.allowlist");
    // Entries are compared by their network, so "10.0.0.1/8" also removes "10.0.0.0/8"
    if (!entries.removeIf(entry -> range.equals(SubnetRange.parse(entry)))) {
      return false;
    }
    saveAllowlist(entries);
    return true;
  }

  private void saveAllowlist(final @NotNull List<String> entries) throws Exception {
    generalConfig.set("general.allowlist", entries);
    generalConfig.save();
    loadAllowlist();
  }

  private @NotNull Component deserializeDisconnectMessage(final String path) {
    return MiniMessage.miniMessage().deserialize(
      String.join("<newline>", messagesConfig.getStringList(path)),
      Placeholder.component("prefix", prefix),
      Placeholder.component("header", header),
      Placeholder.component("footer", footer),
      Placeholder.unparsed("support-url", supportUrl));
  }

  private @NotNull URL getAsset(final String url, final @NotNull Language language) {
    final String resourceName = url + "/" + language.getCode() + ".yml";
    URL result = Sonar.class.getResource("/assets/" + resourceName);
    if (result == null) {
      Sonar.get0().getLogger().warn("Could not find " + resourceName + "! Using en.yml!");
      result = Objects.requireNonNull(Sonar.class.getResource("/assets/" + url + "/en.yml"));
    }
    return result;
  }

  private static int clamp(final int v, final int max, final int min) {
    final int output = Math.max(Math.min(v, min), max);
    if (output != v) {
      Sonar.get0().getLogger().warn("Clamped configuration value {} to {}", v, output);
    }
    return output;
  }

  public @NotNull String formatAddress(final @NotNull InetAddress inetAddress) {
    return logPlayerAddresses ? inetAddress.getHostAddress() : "<ip address withheld>";
  }

  private final Queue queue = new Queue();
  private final Verification verification = new Verification();
  private final Database database = new Database();
  private final Webhook webhook = new Webhook();

  private Component prefix;
  private String supportUrl;
  private Component header;
  private Component footer;
  private Component noPermission;
  private boolean logPlayerAddresses;
  private int maxOnlinePerIp;
  private List<SubnetRange> allowlist = Collections.emptyList();
  // Same networks as the allowlist, prepared for fast lookups on every connection
  private volatile SubnetRangeSet allowlistSet = SubnetRangeSet.EMPTY;
  private int connectionLimitMaxConnections;
  private int connectionLimitWindow;
  private int autoLockdownJoinsPerSecond;
  private int autoLockdownDuration;
  private boolean auditLogEnabled;
  private int minPlayersForAttack;
  private int minAttackDuration;
  private int minAttackThreshold;
  private int attackCooldownDelay;
  private boolean adaptiveAttackDetection;
  private double adaptiveAttackMultiplier;
  private int serverListRateLimitMaxPings;
  private int serverListRateLimitWindow;
  private int lockdownDefaultDuration;
  private int attackHistoryMaxEntries;
  private final Metrics metrics = new Metrics();
  private Component tooManyOnlinePerIp;
  private List<String> verboseAnimation;

  public static final class Metrics {
    private boolean enabled;
    private String host;
    private int port;
    private String token;

    public boolean isEnabled() {
      return this.enabled;
    }

    public String getHost() {
      return this.host;
    }

    public int getPort() {
      return this.port;
    }

    public String getToken() {
      return this.token;
    }

    private Metrics() {
    }
  }

  public static final class Queue {
    private int maxQueuePolls;

    public int getMaxQueuePolls() {
      return this.maxQueuePolls;
    }

    private Queue() {
    }
  }

  public static final class Verification {
    private Timing timing;

    public enum Timing {
      ALWAYS("Always"),
      DURING_ATTACK("During Attack"),
      NEVER("Never");

      private final String displayName;

      public String getDisplayName() {
        return this.displayName;
      }

      private Timing(final String displayName) {
        this.displayName = displayName;
      }
    }

    private final Map map = new Map();
    private final Gravity gravity = new Gravity();
    private final Vehicle vehicle = new Vehicle();
    private final Brand brand = new Brand();
    private final ServerListPing serverListPing = new ServerListPing();
    private final Hostname hostname = new Hostname();
    private final NamePattern namePattern = new NamePattern();
    private final ClientInformation clientInformation = new ClientInformation();
    private final Datacenter datacenter = new Datacenter();
    private final Country country = new Country();
    private final NameLimit nameLimit = new NameLimit();
    private final Reputation reputation = new Reputation();
    private final SubnetLimit subnetLimit = new SubnetLimit();
    private final Latency latency = new Latency();
    private final RiskScore riskScore = new RiskScore();

    public static final class Map {
      private Timing timing;
      private int precomputeAmount;
      private int maxDuration;
      private int maxTries;
      private String alphabet;
      private File backgroundImage;
      private boolean placeInOffhand;

      public Timing getTiming() {
        return this.timing;
      }

      public int getPrecomputeAmount() {
        return this.precomputeAmount;
      }

      public int getMaxDuration() {
        return this.maxDuration;
      }

      public int getMaxTries() {
        return this.maxTries;
      }

      public String getAlphabet() {
        return this.alphabet;
      }

      public File getBackgroundImage() {
        return this.backgroundImage;
      }

      public boolean isPlaceInOffhand() {
        return this.placeInOffhand;
      }
    }

    public static final class Gravity {
      private Timing timing;
      private Timing collisionTiming;
      private boolean captchaOnFail;
      private int maxMovementTicks;

      public Timing getTiming() {
        return this.timing;
      }

      public Timing getCollisionTiming() {
        return this.collisionTiming;
      }

      public boolean isCaptchaOnFail() {
        return this.captchaOnFail;
      }

      public int getMaxMovementTicks() {
        return this.maxMovementTicks;
      }
    }

    public static final class Vehicle {
      private Timing timing;
      private int minimumPackets;

      public Timing getTiming() {
        return this.timing;
      }

      public int getMinimumPackets() {
        return this.minimumPackets;
      }
    }

    public static final class ServerListPing {
      private Timing timing;
      private int maxAge;

      public Timing getTiming() {
        return this.timing;
      }

      public int getMaxAge() {
        return this.maxAge;
      }
    }

    public static final class Hostname {
      private boolean enabled;
      // Lower case hostnames; entries starting with "*." allow all subdomains
      private List<String> allowed = Collections.emptyList();
      // Close server list requests that use a hostname that is not allowed without answering
      private boolean hideServerList;
      // Lower case decoy hostnames; addresses that use them are blacklisted immediately
      private List<String> honeypot = Collections.emptyList();

      public boolean isEnabled() {
        return this.enabled;
      }

      public List<String> getAllowed() {
        return this.allowed;
      }

      public boolean isHideServerList() {
        return this.hideServerList;
      }

      public List<String> getHoneypot() {
        return this.honeypot;
      }
    }

    public static final class NamePattern {
      private boolean enabled;
      private int threshold;
      private int window;

      public boolean isEnabled() {
        return this.enabled;
      }

      public int getThreshold() {
        return this.threshold;
      }

      public int getWindow() {
        return this.window;
      }
    }

    public static final class Brand {
      private boolean enabled;
      private int maxLength;
      private Pattern validRegex;

      public boolean isEnabled() {
        return this.enabled;
      }

      public int getMaxLength() {
        return this.maxLength;
      }

      public Pattern getValidRegex() {
        return this.validRegex;
      }
    }

    public static final class ClientInformation {
      private boolean enabled;
      private Pattern validLocaleRegex;

      public boolean isEnabled() {
        return this.enabled;
      }

      public Pattern getValidLocaleRegex() {
        return this.validLocaleRegex;
      }
    }

    /**
     * List of networks that is loaded from files and URLs (see the datacenter and the country check)
     */
    public static class SubnetList {
      Timing timing;
      // Files inside the plugin folder and URLs; one IP address or CIDR range per line
      List<String> files = Collections.emptyList();
      List<String> urls = Collections.emptyList();
      // Hours between two downloads of the URLs
      int refreshInterval;

      public Timing getTiming() {
        return this.timing;
      }

      public List<String> getFiles() {
        return this.files;
      }

      public List<String> getUrls() {
        return this.urls;
      }

      public int getRefreshInterval() {
        return this.refreshInterval;
      }

      private SubnetList() {
      }
    }

    public static final class Datacenter extends SubnetList {
    }

    public static final class Country extends SubnetList {
      // true: only the listed networks can join; false: the listed networks cannot join
      private boolean allowlistMode;

      public boolean isAllowlistMode() {
        return this.allowlistMode;
      }
    }

    public static final class NameLimit {
      // Maximum number of different verified usernames per IP address (0 = disabled)
      private int maxNames;
      // Minutes the usernames of an IP address are remembered
      private int window;

      public int getMaxNames() {
        return this.maxNames;
      }

      public int getWindow() {
        return this.window;
      }
    }

    public static final class Reputation {
      // Failed verifications from which a subnet has a bad reputation (0 = disabled)
      private int failedThreshold;
      // Minutes the failed verifications of a subnet are remembered
      private int window;

      public int getFailedThreshold() {
        return this.failedThreshold;
      }

      public int getWindow() {
        return this.window;
      }
    }

    public static final class SubnetLimit {
      private Timing timing;
      private int maxVerifying;
      private int ipv4Prefix;
      private int ipv6Prefix;

      public Timing getTiming() {
        return this.timing;
      }

      public int getMaxVerifying() {
        return this.maxVerifying;
      }

      public int getIpv4Prefix() {
        return this.ipv4Prefix;
      }

      public int getIpv6Prefix() {
        return this.ipv6Prefix;
      }
    }

    public static final class Latency {
      // Both values are in milliseconds; 0 disables them
      private int maxPing;
      private int suspiciousPing;

      public int getMaxPing() {
        return this.maxPing;
      }

      public int getSuspiciousPing() {
        return this.suspiciousPing;
      }
    }

    public static final class RiskScore {
      private boolean enabled;
      private int threshold;
      private final java.util.Map<RiskSignal, Integer> weights = new EnumMap<>(RiskSignal.class);

      public boolean isEnabled() {
        return this.enabled;
      }

      public int getThreshold() {
        return this.threshold;
      }

      public int getWeight(final @NotNull RiskSignal signal) {
        return this.weights.getOrDefault(signal, 0);
      }
    }

    private Gamemode gamemode;

    public enum Gamemode {
      NOT_SET(-1),
      SURVIVAL(0),
      CREATIVE(1),
      ADVENTURE(2);

      private final int id;

      public boolean isSurvivalOrAdventure() {
        return this == SURVIVAL || this == ADVENTURE;
      }

      public int getId() {
        return this.id;
      }

      private Gamemode(final int id) {
        this.id = id;
      }
    }

    private int timeOfDay;
    private boolean checkGeyser;
    private boolean checkEagler;
    private boolean logConnections;
    private boolean logDuringAttack;
    private boolean debugXYZPositions;
    private Pattern validNameRegex;

    private int readTimeout;
    private int writeTimeout;
    private int maxPacketCount;
    private int reconnectDelay;
    private int rememberTime;
    private int blacklistTime;
    private int blacklistThreshold;
    private int blacklistIpv4Prefix;
    private int blacklistIpv6Prefix;
    private final Collection<Integer> blacklistedProtocols = new HashSet<>(0);

    private Component tooFastReconnect;
    private Component invalidUsername;
    private Component verificationSuccess;
    private Component verificationFailed;
    private Component alreadyVerifying;
    private Component alreadyQueued;
    private Component blacklisted;
    private Component protocolBlacklisted;
    private Component currentlyPreparing;
    private Component unsupportedVersion;
    private Component serverListPingRequired;
    private Component invalidHostname;
    private Component namePatternBlocked;
    private Component lockdown;
    private Component datacenterBlocked;
    private Component subnetLimitReached;
    private Component countryBlocked;
    private Component nameLimitReached;

    public Timing getTiming() {
      return this.timing;
    }

    public Map getMap() {
      return this.map;
    }

    public Gravity getGravity() {
      return this.gravity;
    }

    public Vehicle getVehicle() {
      return this.vehicle;
    }

    public Brand getBrand() {
      return this.brand;
    }

    public ServerListPing getServerListPing() {
      return this.serverListPing;
    }

    public Hostname getHostname() {
      return this.hostname;
    }

    public NamePattern getNamePattern() {
      return this.namePattern;
    }

    public ClientInformation getClientInformation() {
      return this.clientInformation;
    }

    public Datacenter getDatacenter() {
      return this.datacenter;
    }

    public Country getCountry() {
      return this.country;
    }

    public NameLimit getNameLimit() {
      return this.nameLimit;
    }

    public Reputation getReputation() {
      return this.reputation;
    }

    public SubnetLimit getSubnetLimit() {
      return this.subnetLimit;
    }

    public Latency getLatency() {
      return this.latency;
    }

    public RiskScore getRiskScore() {
      return this.riskScore;
    }

    public Gamemode getGamemode() {
      return this.gamemode;
    }

    public int getTimeOfDay() {
      return this.timeOfDay;
    }

    public boolean isCheckGeyser() {
      return this.checkGeyser;
    }

    public boolean isCheckEagler() {
      return this.checkEagler;
    }

    public boolean isLogConnections() {
      return this.logConnections;
    }

    public boolean isLogDuringAttack() {
      return this.logDuringAttack;
    }

    public boolean isDebugXYZPositions() {
      return this.debugXYZPositions;
    }

    public Pattern getValidNameRegex() {
      return this.validNameRegex;
    }

    public int getReadTimeout() {
      return this.readTimeout;
    }

    public int getWriteTimeout() {
      return this.writeTimeout;
    }

    public int getMaxPacketCount() {
      return this.maxPacketCount;
    }

    public int getReconnectDelay() {
      return this.reconnectDelay;
    }

    public int getRememberTime() {
      return this.rememberTime;
    }

    public int getBlacklistTime() {
      return this.blacklistTime;
    }

    public int getBlacklistThreshold() {
      return this.blacklistThreshold;
    }

    public int getBlacklistIpv4Prefix() {
      return this.blacklistIpv4Prefix;
    }

    public int getBlacklistIpv6Prefix() {
      return this.blacklistIpv6Prefix;
    }

    public Collection<Integer> getBlacklistedProtocols() {
      return this.blacklistedProtocols;
    }

    public Component getTooFastReconnect() {
      return this.tooFastReconnect;
    }

    public Component getInvalidUsername() {
      return this.invalidUsername;
    }

    public Component getVerificationSuccess() {
      return this.verificationSuccess;
    }

    public Component getVerificationFailed() {
      return this.verificationFailed;
    }

    public Component getAlreadyVerifying() {
      return this.alreadyVerifying;
    }

    public Component getAlreadyQueued() {
      return this.alreadyQueued;
    }

    public Component getBlacklisted() {
      return this.blacklisted;
    }

    public Component getProtocolBlacklisted() {
      return this.protocolBlacklisted;
    }

    public Component getCurrentlyPreparing() {
      return this.currentlyPreparing;
    }

    public Component getUnsupportedVersion() {
      return this.unsupportedVersion;
    }

    public Component getServerListPingRequired() {
      return this.serverListPingRequired;
    }

    public Component getInvalidHostname() {
      return this.invalidHostname;
    }

    public Component getNamePatternBlocked() {
      return this.namePatternBlocked;
    }

    public Component getLockdown() {
      return this.lockdown;
    }

    public Component getDatacenterBlocked() {
      return this.datacenterBlocked;
    }

    public Component getSubnetLimitReached() {
      return this.subnetLimitReached;
    }

    public Component getCountryBlocked() {
      return this.countryBlocked;
    }

    public Component getNameLimitReached() {
      return this.nameLimitReached;
    }

    private Verification() {
    }
  }

  public static final class Database {

    public enum Type {
      MYSQL("MySQL", "jdbc:mysql://%s:%d/%s%s", new MysqlDatabaseTypeAdapter(),
        Library.builder()
          .groupId("com{}mysql")
          .artifactId("mysql-connector-j")
          .version("9.0.0")
          .relocate("com{}mysql", "xyz{}jonesdev{}sonar{}libs{}mysql")
          .build()),
      MARIADB("MariaDB", "jdbc:mariadb://%s:%d/%s%s", new MariaDbDatabaseTypeAdapter(),
        Library.builder()
          .groupId("org{}mariadb{}jdbc")
          .artifactId("mariadb-java-client")
          .version("3.4.1")
          .relocate("org{}mariadb", "xyz{}jonesdev{}sonar{}libs{}mariadb")
          .build()),
      H2("H2", "jdbc:h2:file:%s", new H2DatabaseTypeAdapter(),
        Library.builder()
          .groupId("com{}h2database")
          .artifactId("h2")
          .version("2.2.220")
          .relocate("org{}h2", "xyz{}jonesdev{}sonar{}libs{}h2")
          .build()),
      POSTGRESQL("PostgreSQL", "jdbc:postgresql://%s:%d/%s%s", new PostgresDatabaseTypeAdapter(),
        Library.builder()
          .groupId("org{}postgresql")
          .artifactId("postgresql")
          .version("42.7.8")
          .relocate("org{}postgresql", "xyz{}jonesdev{}sonar{}libs{}postgresql")
          .build()),
      NONE("None", null, null, null);

      private final String displayName;
      private final String connectionString;
      private final DatabaseType databaseType;
      private final Library databaseDriver;
      private boolean loaded;

      public String getDisplayName() {
        return this.displayName;
      }

      public String getConnectionString() {
        return this.connectionString;
      }

      public DatabaseType getDatabaseType() {
        return this.databaseType;
      }

      public Library getDatabaseDriver() {
        return this.databaseDriver;
      }

      public boolean isLoaded() {
        return this.loaded;
      }

      private Type(final String displayName, final String connectionString, final DatabaseType databaseType, final Library databaseDriver) {
        this.displayName = displayName;
        this.connectionString = connectionString;
        this.databaseType = databaseType;
        this.databaseDriver = databaseDriver;
      }

      public void setLoaded(final boolean loaded) {
        this.loaded = loaded;
      }
    }

    private Type type;
    private int maximumAge;
    private boolean persistBlacklist;
    // Seconds between two reads of the entries written by other proxies; 0 disables the synchronization
    private int syncInterval;

    public Type getType() {
      return this.type;
    }

    public int getMaximumAge() {
      return this.maximumAge;
    }

    public boolean isPersistBlacklist() {
      return this.persistBlacklist;
    }

    public int getSyncInterval() {
      return this.syncInterval;
    }

    private Database() {
    }
  }

  public static final class Webhook {
    private String url;
    private String username;
    private String avatarUrl;
    private String content;

    private final Footer footer = new Footer();

    public static final class Footer {
      private String text;
      private String iconUrl;

      public String getText() {
        return this.text;
      }

      public String getIconUrl() {
        return this.iconUrl;
      }

      private Footer() {
      }
    }

    private final Embed embed = new Embed();
    private final Embed startEmbed = new Embed();
    private boolean startEmbedEnabled;
    // Sent when someone changes the protection (lockdown, allowlist, clearing the blacklist, ...)
    private final Embed securityEmbed = new Embed();
    private boolean securityEmbedEnabled;

    public static final class Embed {
      private String title;
      private String titleUrl;
      private String description;
      private int r;
      private int g;
      private int b;

      public String getTitle() {
        return this.title;
      }

      public String getTitleUrl() {
        return this.titleUrl;
      }

      public String getDescription() {
        return this.description;
      }

      public int getR() {
        return this.r;
      }

      public int getG() {
        return this.g;
      }

      public int getB() {
        return this.b;
      }

      public Embed() {
      }

      public Embed(final String title, final String titleUrl, final String description, final int r, final int g, final int b) {
        this.title = title;
        this.titleUrl = titleUrl;
        this.description = description;
        this.r = r;
        this.g = g;
        this.b = b;
      }

      public void setDescription(final String description) {
        this.description = description;
      }
    }

    private @Nullable DiscordWebhook discordWebhook;
    private @Nullable GenericWebhook genericWebhook;

    public String getUrl() {
      return this.url;
    }

    public String getUsername() {
      return this.username;
    }

    public String getAvatarUrl() {
      return this.avatarUrl;
    }

    public String getContent() {
      return this.content;
    }

    public Footer getFooter() {
      return this.footer;
    }

    public Embed getEmbed() {
      return this.embed;
    }

    public Embed getStartEmbed() {
      return this.startEmbed;
    }

    public boolean isStartEmbedEnabled() {
      return this.startEmbedEnabled;
    }

    public Embed getSecurityEmbed() {
      return this.securityEmbed;
    }

    public boolean isSecurityEmbedEnabled() {
      return this.securityEmbedEnabled;
    }

    private Webhook() {
    }

    @Nullable
    public DiscordWebhook getDiscordWebhook() {
      return this.discordWebhook;
    }

    @Nullable
    public GenericWebhook getGenericWebhook() {
      return this.genericWebhook;
    }
  }

  public SimpleYamlConfig getGeneralConfig() {
    return this.generalConfig;
  }

  public SimpleYamlConfig getMessagesConfig() {
    return this.messagesConfig;
  }

  public SimpleYamlConfig getWebhookConfig() {
    return this.webhookConfig;
  }

  public File getLanguageFile() {
    return this.languageFile;
  }

  public File getPluginFolder() {
    return this.pluginFolder;
  }

  public Language getLanguage() {
    return this.language;
  }

  public Queue getQueue() {
    return this.queue;
  }

  public Verification getVerification() {
    return this.verification;
  }

  public Database getDatabase() {
    return this.database;
  }

  public Webhook getWebhook() {
    return this.webhook;
  }

  public Component getPrefix() {
    return this.prefix;
  }

  public Component getNoPermission() {
    return this.noPermission;
  }

  public int getMaxOnlinePerIp() {
    return this.maxOnlinePerIp;
  }

  public List<SubnetRange> getAllowlist() {
    return this.allowlist;
  }

  public boolean isAdaptiveAttackDetection() {
    return this.adaptiveAttackDetection;
  }

  public double getAdaptiveAttackMultiplier() {
    return this.adaptiveAttackMultiplier;
  }

  public int getServerListRateLimitMaxPings() {
    return this.serverListRateLimitMaxPings;
  }

  public int getServerListRateLimitWindow() {
    return this.serverListRateLimitWindow;
  }

  public int getLockdownDefaultDuration() {
    return this.lockdownDefaultDuration;
  }

  public int getAttackHistoryMaxEntries() {
    return this.attackHistoryMaxEntries;
  }

  public SubnetRangeSet getAllowlistSet() {
    return this.allowlistSet;
  }

  public int getConnectionLimitMaxConnections() {
    return this.connectionLimitMaxConnections;
  }

  public int getConnectionLimitWindow() {
    return this.connectionLimitWindow;
  }

  public int getAutoLockdownJoinsPerSecond() {
    return this.autoLockdownJoinsPerSecond;
  }

  public int getAutoLockdownDuration() {
    return this.autoLockdownDuration;
  }

  public boolean isAuditLogEnabled() {
    return this.auditLogEnabled;
  }

  public Metrics getMetrics() {
    return this.metrics;
  }

  public int getMinPlayersForAttack() {
    return this.minPlayersForAttack;
  }

  public int getMinAttackDuration() {
    return this.minAttackDuration;
  }

  public int getMinAttackThreshold() {
    return this.minAttackThreshold;
  }

  public int getAttackCooldownDelay() {
    return this.attackCooldownDelay;
  }

  public Component getTooManyOnlinePerIp() {
    return this.tooManyOnlinePerIp;
  }

  public List<String> getVerboseAnimation() {
    return this.verboseAnimation;
  }
}
