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

package xyz.jonesdev.sonar.common.service;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.antibot.subnet.SubnetRange;
import xyz.jonesdev.sonar.api.antibot.subnet.SubnetRangeSet;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Loads lists of networks (datacenters and VPNs, countries) from the configured files and URLs into {@code AntiBot}.
 * <p>
 * Every line contains one IP address or CIDR range; everything after {@code #}, {@code ;} or a space is ignored,
 * so common public lists (e.g. Spamhaus DROP, ipdeny) can be used without changes.
 * Everything runs on a background thread; the URLs are downloaded again after the configured interval.
 * If a download fails, the networks of the last successful download are kept.
 * <p>
 * Lists are only downloaded using HTTPS, since everyone between the server and the list
 * could otherwise add networks to block real players.
 */
public final class SubnetListService {
  // Lists larger than this are most likely not a list of networks
  private static final long MAX_DOWNLOAD_BYTES = 64L * 1024L * 1024L;
  private static final ScheduledExecutorService SERVICE = Executors.newSingleThreadScheduledExecutor(runnable -> {
    final Thread thread = Executors.defaultThreadFactory().newThread(runnable);
    thread.setName("sonar-subnet-list-thread");
    thread.setDaemon(true);
    return thread;
  });
  // A single wrong line like "0.0.0.0/1" in a datacenter list would block half of the internet,
  // so networks wider than /8 (IPv4) or /16 (IPv6) are ignored
  private static final SubnetListService DATACENTER = new SubnetListService("datacenter", 8, 16,
    ranges -> Sonar.get0().getAntiBot().setDatacenterRanges(ranges));
  // Countries can own very large networks, so only networks that match (almost) everything are ignored
  private static final SubnetListService COUNTRY = new SubnetListService("country", 2, 2,
    ranges -> Sonar.get0().getAntiBot().setCountryRanges(ranges));

  private final String name;
  private final int minIpv4Prefix;
  private final int minIpv6Prefix;
  private final Consumer<SubnetRangeSet> target;
  // Networks of the last successful download per URL
  private final Map<String, List<SubnetRange>> downloaded = new ConcurrentHashMap<>();
  private @Nullable ScheduledFuture<?> refreshTask;

  private SubnetListService(final @NotNull String name,
                            final int minIpv4Prefix,
                            final int minIpv6Prefix,
                            final @NotNull Consumer<SubnetRangeSet> target) {
    this.name = name;
    this.minIpv4Prefix = minIpv4Prefix;
    this.minIpv6Prefix = minIpv6Prefix;
    this.target = target;
  }

  /**
   * (Re-)loads all lists using the current configuration; called on every reload
   */
  public static synchronized void apply() {
    final SonarConfiguration.Verification verification = Sonar.get0().getConfig().getVerification();
    DATACENTER.apply(verification.getDatacenter());
    COUNTRY.apply(verification.getCountry());
  }

  public static void stop() {
    SERVICE.shutdownNow();
  }

  private void apply(final SonarConfiguration.Verification.@NotNull SubnetList config) {
    if (refreshTask != null) {
      refreshTask.cancel(false);
      refreshTask = null;
    }
    // The lists of the configuration are replaced on every reload, so the task keeps its own snapshot
    final List<String> files = config.getFiles();
    final List<String> urls = config.getUrls();
    downloaded.keySet().retainAll(urls);
    if (files.isEmpty() && urls.isEmpty()) {
      target.accept(SubnetRangeSet.EMPTY);
      return;
    }
    final File pluginFolder = Sonar.get0().getConfig().getPluginFolder();
    refreshTask = SERVICE.scheduleWithFixedDelay(() -> load(pluginFolder, files, urls),
      0L, config.getRefreshInterval(), TimeUnit.HOURS);
  }

  private void load(final @NotNull File pluginFolder,
                    final @NotNull List<String> files,
                    final @NotNull List<String> urls) {
    final List<SubnetRange> ranges = new ArrayList<>();
    for (final String path : files) {
      final File file = new File(pluginFolder, path);
      try (final InputStream inputStream = Files.newInputStream(file.toPath())) {
        ranges.addAll(parse(inputStream, file.getAbsolutePath()));
      } catch (IOException exception) {
        Sonar.get0().getLogger().error("Could not read {} list {}: {}", name, file.getAbsolutePath(), exception);
      }
    }
    for (final String url : urls) {
      try {
        downloaded.put(url, download(url));
      } catch (IOException exception) {
        Sonar.get0().getLogger().error("Could not download {} list {}: {}", name, url, exception);
      }
      ranges.addAll(downloaded.getOrDefault(url, List.of()));
    }
    final SubnetRangeSet set = SubnetRangeSet.of(ranges);
    target.accept(set);
    Sonar.get0().getLogger().info("Loaded {} {} networks ({} after merging).", ranges.size(), name, set.size());
  }

  private @NotNull List<SubnetRange> download(final @NotNull String url) throws IOException {
    if (!url.toLowerCase(Locale.ROOT).startsWith("https://")) {
      throw new IOException("Only HTTPS URLs are allowed");
    }
    final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setConnectTimeout(15000);
    connection.setReadTimeout(30000);
    connection.setRequestProperty("User-Agent", "Sonar");
    try {
      final int responseCode = connection.getResponseCode();
      if (responseCode != HttpURLConnection.HTTP_OK) {
        throw new IOException("Unexpected response code " + responseCode);
      }
      if (connection.getContentLengthLong() > MAX_DOWNLOAD_BYTES) {
        throw new IOException("The list is larger than " + MAX_DOWNLOAD_BYTES + " bytes");
      }
      try (final InputStream inputStream = connection.getInputStream()) {
        return parse(inputStream, url);
      }
    } finally {
      connection.disconnect();
    }
  }

  private @NotNull List<SubnetRange> parse(final @NotNull InputStream inputStream,
                                           final @NotNull String source) throws IOException {
    final List<SubnetRange> ranges = new ArrayList<>();
    long bytes = 0L;
    int tooWide = 0;
    try (final BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        // Also limit lists without a content length (e.g. chunked responses)
        bytes += line.length() + 1;
        if (bytes > MAX_DOWNLOAD_BYTES) {
          throw new IOException("The list is larger than " + MAX_DOWNLOAD_BYTES + " bytes");
        }
        final String entry = stripComment(line);
        if (entry.isEmpty()) {
          continue;
        }
        final SubnetRange range = SubnetRange.parse(entry);
        if (range == null) {
          continue;
        }
        if (range.getPrefixLength() < (range.isIpv4() ? minIpv4Prefix : minIpv6Prefix)) {
          tooWide++;
          continue;
        }
        ranges.add(range);
      }
    }
    if (tooWide > 0) {
      Sonar.get0().getLogger().warn("Ignored {} networks of the {} list {} that are wider than /{} (IPv4) or /{} (IPv6).",
        tooWide, name, source, minIpv4Prefix, minIpv6Prefix);
    }
    return ranges;
  }

  private static @NotNull String stripComment(final @NotNull String line) {
    final String trimmed = line.trim();
    int end = trimmed.length();
    for (int i = 0; i < trimmed.length(); i++) {
      final char character = trimmed.charAt(i);
      if (character == '#' || character == ';' || Character.isWhitespace(character)) {
        end = i;
        break;
      }
    }
    return trimmed.substring(0, end);
  }
}
