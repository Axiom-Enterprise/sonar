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

package xyz.jonesdev.sonar.api.fingerprint;

import org.jetbrains.annotations.NotNull;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

/**
 * Builds the fingerprint that identifies a verified player (username and IP address).
 * <p>
 * The fingerprint is an HMAC-SHA256 with a secret key that is generated on the first start
 * and stored in {@code secret.key} inside the plugin folder. Without the key, nobody can calculate
 * or guess fingerprints, even with access to the database.
 * Proxies that share the same database have to share the same key file.
 */
public final class FingerprintingUtil {
  private static final String ALGORITHM = "HmacSHA256";
  private static final String KEY_FILE = "secret.key";
  private static final int KEY_LENGTH = 32;
  // 16 bytes (128 bits) of the HMAC are stored as 32 hex characters
  private static final int FINGERPRINT_LENGTH = 16;
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private static volatile SecretKeySpec key;
  // Mac instances are not thread-safe and expensive to create, so every thread keeps its own instance
  private static final ThreadLocal<Mac> MAC = ThreadLocal.withInitial(FingerprintingUtil::createMac);

  /**
   * Reads the secret key or generates a new one if it does not exist yet.
   * The key is only loaded once; later calls (e.g. on reload) do nothing.
   *
   * @param pluginFolder The folder that contains {@code secret.key}
   */
  public static synchronized void loadKey(final @NotNull File pluginFolder) {
    if (key != null) {
      return;
    }
    final Path path = new File(pluginFolder, KEY_FILE).toPath();
    try {
      final byte[] bytes;
      if (Files.exists(path)) {
        bytes = Files.readAllBytes(path);
        if (bytes.length < KEY_LENGTH) {
          throw new IllegalStateException(KEY_FILE + " is damaged; delete it to generate a new key");
        }
      } else {
        bytes = new byte[KEY_LENGTH];
        new SecureRandom().nextBytes(bytes);
        Files.write(path, bytes);
        try {
          // Only the owner of the file may read the key
          Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
          // Not a POSIX file system (e.g. Windows)
        }
      }
      key = new SecretKeySpec(bytes, ALGORITHM);
    } catch (IOException exception) {
      throw new IllegalStateException("Could not read or create " + KEY_FILE, exception);
    }
  }

  private static @NotNull Mac createMac() {
    final SecretKeySpec currentKey = key;
    if (currentKey == null) {
      throw new IllegalStateException("The secret key has not been loaded yet");
    }
    try {
      final Mac mac = Mac.getInstance(ALGORITHM);
      mac.init(currentKey);
      return mac;
    } catch (GeneralSecurityException exception) {
      // HmacSHA256 has to be supported by every Java runtime
      throw new IllegalStateException(exception);
    }
  }

  public static @NotNull String getFingerprint(final @NotNull String username,
                                               final @NotNull String hostAddress) {
    final Mac mac = MAC.get();
    mac.update(username.getBytes(StandardCharsets.UTF_8));
    // Separate both values, so "ab" + "c" and "a" + "bc" never result in the same fingerprint
    mac.update((byte) 0);
    // Calculating the result also resets the instance for the next fingerprint
    final byte[] hash = mac.doFinal(hostAddress.getBytes(StandardCharsets.UTF_8));
    final char[] fingerprint = new char[FINGERPRINT_LENGTH * 2];
    for (int i = 0; i < FINGERPRINT_LENGTH; i++) {
      fingerprint[i * 2] = HEX[(hash[i] >> 4) & 0xF];
      fingerprint[i * 2 + 1] = HEX[hash[i] & 0xF];
    }
    return new String(fingerprint);
  }

  private FingerprintingUtil() {
    throw new UnsupportedOperationException("This is a utility class and cannot be instantiated");
  }
}
