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

package xyz.jonesdev.sonar.common;

import io.netty.channel.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.api.antibot.AntiBot;
import xyz.jonesdev.sonar.api.antibot.RiskSignal;
import xyz.jonesdev.sonar.api.antibot.protocol.ProtocolVersion;
import xyz.jonesdev.sonar.api.config.SonarConfiguration;
import xyz.jonesdev.sonar.api.fingerprint.FingerprintingUtil;
import xyz.jonesdev.sonar.common.netty.SonarTimeoutHandler;
import xyz.jonesdev.sonar.common.protocol.SonarPacket;
import xyz.jonesdev.sonar.common.protocol.SonarPacketEncoder;
import xyz.jonesdev.sonar.common.protocol.SonarPacketRegistry;
import xyz.jonesdev.sonar.common.statistics.GlobalSonarStatistics;
import xyz.jonesdev.sonar.common.util.EaglerUtil;
import xyz.jonesdev.sonar.common.util.GeyserUtil;
import xyz.jonesdev.sonar.common.util.ProtocolUtil;
import xyz.jonesdev.sonar.common.util.exception.QuietDecoderException;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static xyz.jonesdev.sonar.api.antibot.ChannelPipelines.*;
import static xyz.jonesdev.sonar.common.protocol.SonarPacketPreparer.*;

public abstract class InboundHandlerAdapter extends ChannelInboundHandlerAdapter {
  protected @Nullable String username;
  protected ProtocolVersion protocolVersion;
  protected @Nullable String handshakeHostname;
  protected @Nullable RemovalListener channelRemovalListener;

  /**
   * Validates and handles incoming handshake packets
   */
  protected final void handleHandshake(final @NotNull ChannelHandlerContext ctx,
                                       final @NotNull String hostname,
                                       final int protocol) throws Exception {
    // Check if the hostname is invalid
    if (hostname.isEmpty()) {
      throw QuietDecoderException.INSTANCE;
    }
    // Check if the player has already sent a handshake packet
    if (protocolVersion != null) {
      throw QuietDecoderException.INSTANCE;
    }
    protocolVersion = ProtocolVersion.fromId(protocol);
    handshakeHostname = hostname;
    ctx.pipeline().addFirst(SONAR_BANDWIDTH, BandwidthHandler.INSTANCE);
  }

  /**
   * Applies the honeypot hostnames, the hidden server list and the server list rate limit
   * and remembers that the address requested the server list (status handshake),
   * which is used by the server list ping check before letting new players join
   *
   * @param socketAddress The (potentially proxied) real address of the client
   * @param hostname      The hostname (server address) from the handshake packet
   * @return {@code false} if the connection has to be closed without answering
   */
  protected static boolean handleStatusHandshake(final @Nullable SocketAddress socketAddress,
                                                 final @Nullable String hostname) {
    if (socketAddress instanceof InetSocketAddress) {
      final InetAddress inetAddress = ((InetSocketAddress) socketAddress).getAddress();
      if (inetAddress != null) {
        final AntiBot antiBot = Sonar.get0().getAntiBot();
        if (!antiBot.isAllowlisted(inetAddress)) {
          // Real players never use the decoy hostnames, so this can only be a scanner or a bot
          if (antiBot.isHoneypotHostname(hostname)) {
            antiBot.blacklist(inetAddress);
            return false;
          }
          // Scanners usually ping raw IP addresses; not answering them hides the server
          if (Sonar.get0().getConfig().getVerification().getHostname().isHideServerList()
            && !antiBot.isHostnameAllowed(hostname)) {
            return false;
          }
        }
        if (!antiBot.attemptServerListRequest(inetAddress)) {
          return false;
        }
        antiBot.markServerListPing(inetAddress);
      }
    }
    return true;
  }

  /**
   * Validates and handles incoming login packets
   */
  protected final void handleLogin(final @NotNull ChannelHandlerContext ctx,
                                   final @NotNull Runnable initialLoginAction,
                                   final @NotNull String username,
                                   final @NotNull InetSocketAddress socketAddress) throws Exception {
    // Count every single attempted login
    GlobalSonarStatistics.countLogin();
    // Ensure that the player sent a handshake packet
    if (protocolVersion == null) {
      throw QuietDecoderException.INSTANCE;
    }
    // Connections from unknown protocol versions will be discarded
    // as this is the safest way of handling unwanted connections.
    // Sonar does not support snapshots or Minecraft versions older than 1.7.2
    if (protocolVersion.isUnknown()) {
      customDisconnect(ctx.channel(), unsupportedVersion, ProtocolVersion.MINECRAFT_1_7_2);
      return;
    }
    // Ensure that the player has not sent a login packet yet
    if (this.username != null) {
      throw QuietDecoderException.INSTANCE;
    }
    this.username = username;

    final InetAddress inetAddress = socketAddress.getAddress();
    ctx.pipeline().get(InboundHandler.class).setInetAddress(inetAddress);
    final AntiBot antiBot = Sonar.get0().getAntiBot();
    final SonarConfiguration.Verification verification = Sonar.get0().getConfig().getVerification();

    // Trusted addresses (staff, monitoring, backend servers) skip the blacklist, rate limit and verification
    if (antiBot.isAllowlisted(inetAddress)) {
      initialLogin(ctx.channel(), inetAddress, initialLoginAction);
      return;
    }

    // Check if Sonar is already verifying a player with the same IP address
    if (antiBot.getConnected().containsKey(inetAddress)) {
      customDisconnect(ctx.channel(), alreadyVerifying, protocolVersion);
      return;
    }

    // Check if the protocol ID of the player is not allowed to enter the server
    if (verification.getBlacklistedProtocols().contains(protocolVersion.getProtocol())) {
      customDisconnect(ctx.channel(), protocolBlacklisted, protocolVersion);
      return;
    }

    // Real players never use the decoy hostnames, so this can only be a scanner or a bot
    if (antiBot.isHoneypotHostname(handshakeHostname)) {
      antiBot.blacklist(inetAddress);
      customDisconnect(ctx.channel(), blacklisted, protocolVersion);
      return;
    }

    // Check if the player connected using one of the allowed hostnames (server addresses)
    if (!antiBot.isHostnameAllowed(handshakeHostname)) {
      customDisconnect(ctx.channel(), invalidHostname, protocolVersion);
      return;
    }

    // Check if the player (or their subnet) failed the verification too many times
    final int limit = verification.getBlacklistThreshold();
    if (limit > 0) {
      final Integer score = antiBot.getBlacklist().getIfPresent(antiBot.getBlacklistKey(inetAddress));
      if (score != null && score >= limit) {
        customDisconnect(ctx.channel(), blacklisted, protocolVersion);
        return;
      }
    }

    final String fingerprint = FingerprintingUtil.getFingerprint(username, inetAddress.getHostAddress());
    final boolean alreadyVerified = Sonar.get0().getVerifiedPlayerController().getCache().contains(fingerprint);

    // During a lockdown, only players that have been verified before are allowed to join
    if (!alreadyVerified && antiBot.isLockdownActive()) {
      customDisconnect(ctx.channel(), lockdown, protocolVersion);
      return;
    }

    // Don't continue the verification process if the verification is disabled
    if (!antiBot.shouldVerifyNewPlayers()) {
      initialLogin(ctx.channel(), inetAddress, initialLoginAction);
      return;
    }

    // Completely skip Geyser connections if configured
    final boolean geyser = GeyserUtil.isGeyserConnection(ctx.channel(), socketAddress);
    if (geyser && !verification.isCheckGeyser()) {
      initialLogin(ctx.channel(), inetAddress, initialLoginAction);
      return;
    }

    // Completely skip EaglercraftX connections if configured
    if (EaglerUtil.isEaglerConnection(ctx.channel()) && !verification.isCheckEagler()) {
      initialLogin(ctx.channel(), inetAddress, initialLoginAction);
      return;
    }

    // Make sure we actually have to verify the player
    if (alreadyVerified) {
      initialLogin(ctx.channel(), inetAddress, initialLoginAction);
      return;
    }

    // During an attack, bots often use the same name with different numbers (e.g. Bot_123, Bot_456)
    if (antiBot.isNamePatternBlocked(username)) {
      customDisconnect(ctx.channel(), namePatternBlocked, protocolVersion);
      return;
    }

    // A single address that keeps verifying new usernames is most likely creating bot accounts
    if (antiBot.isNameLimitReached(inetAddress, username)) {
      customDisconnect(ctx.channel(), nameLimitReached, protocolVersion);
      return;
    }

    // Many bots join directly without ever requesting the server list like a real client would
    if (antiBot.isMissingServerListPing(inetAddress)) {
      customDisconnect(ctx.channel(), serverListPingRequired, protocolVersion);
      return;
    }

    // Players from blocked countries (or outside the allowed countries) cannot join
    if (antiBot.isCountryBlocked(inetAddress)) {
      customDisconnect(ctx.channel(), countryBlocked, protocolVersion);
      return;
    }

    // Most bots run on rented servers, so datacenter and VPN networks can be blocked during attacks
    final boolean datacenter = antiBot.isDatacenter(inetAddress);
    if (datacenter && AntiBot.shouldPerform(verification.getDatacenter().getTiming())) {
      customDisconnect(ctx.channel(), datacenterBlocked, protocolVersion);
      return;
    }

    // Proxy pools often contain many addresses of the same subnet that join at the same time
    final String subnetKey = antiBot.getSubnetKey(inetAddress);
    final int verifyingInSubnet = antiBot.getVerifyingInSubnet(subnetKey);
    final SonarConfiguration.Verification.SubnetLimit subnetLimit = verification.getSubnetLimit();
    if (subnetLimit.getMaxVerifying() > 0 && verifyingInSubnet >= subnetLimit.getMaxVerifying()
      && AntiBot.shouldPerform(subnetLimit.getTiming())) {
      customDisconnect(ctx.channel(), subnetLimitReached, protocolVersion);
      return;
    }

    // Collect suspicious behavior that is not enough to disconnect the player on its own
    final Set<RiskSignal> riskSignals = EnumSet.noneOf(RiskSignal.class);
    if (!antiBot.hasRequestedServerList(inetAddress)) {
      riskSignals.add(RiskSignal.NO_SERVER_LIST_PING);
    }
    if (datacenter) {
      riskSignals.add(RiskSignal.DATACENTER);
    }
    if (verifyingInSubnet > 0) {
      riskSignals.add(RiskSignal.SUBNET_ACTIVITY);
    }
    if (antiBot.hasBadReputation(subnetKey)) {
      riskSignals.add(RiskSignal.BAD_REPUTATION);
    }

    // Check if the IP address is currently being rate-limited
    if (!antiBot.getRatelimiter().attempt(inetAddress)) {
      customDisconnect(ctx.channel(), reconnectedTooFast, protocolVersion);
      return;
    }

    // Remove all other pipelines that could still mess up something
    rewriteProtocol(ctx, channelRemovalListener);

    // Queue the connection for further processing
    antiBot.getQueue().getPlayers().compute(inetAddress, (__, runnable) -> {
      // Check if the player is already queued since we don't want bots to flood the queue
      if (runnable != null) {
        customDisconnect(ctx.channel(), alreadyQueued, protocolVersion);
        // Remove other instances of this IP address from the queue
        return null;
      }

      // Create an instance for the user and let the verification handler take over the channel
      return () -> new UserWrapper(ctx, inetAddress, protocolVersion, username, fingerprint, geyser,
        handshakeHostname, riskSignals);
    });
  }

  /**
   * Executes the maximum accounts per IP limit check before letting the player join
   */
  protected final void initialLogin(final @NotNull Channel channel,
                                    final @NotNull InetAddress inetAddress,
                                    final @NotNull Runnable loginPacket) throws Exception {
    final int maxOnlinePerIp = Sonar.get0().getConfig().getMaxOnlinePerIp();
    if (maxOnlinePerIp > 0) {
      final int newCount = Sonar.get0().getAntiBot().getOnline().compute(inetAddress,
        (__, count) -> count == null ? 1 : count + 1);
      if (newCount > maxOnlinePerIp) {
        customDisconnect(channel, tooManyOnlinePerIP, protocolVersion);
        return;
      }
    }
    loginPacket.run();
  }

  /**
   * Removes all pipelines and rewrites them using our custom handlers
   */
  private static void rewriteProtocol(final @NotNull ChannelHandlerContext ctx,
                                      final @Nullable RemovalListener removalListener) {
    for (final Map.Entry<String, ChannelHandler> entry : ctx.pipeline()) {
      // Don't accidentally remove Sonar's handlers
      if (entry.getKey().startsWith("sonar")
        // Don't remove floodgate's pipelines
        || entry.getKey().startsWith("geyser")
        || entry.getKey().startsWith("floodgate")
        || entry.getKey().startsWith("eagler")
        || entry.getKey().equals("DefaultChannelPipeline$TailContext#0")) {
        continue;
      }
      ctx.pipeline().remove(entry.getValue());
      if (removalListener != null) {
        removalListener.accept(ctx.pipeline(), entry.getKey(), entry.getValue());
      }
    }
    // Add our read/write timeout handler
    ctx.pipeline().addFirst(SONAR_TIMEOUT, new SonarTimeoutHandler(
      Sonar.get0().getConfig().getVerification().getReadTimeout(),
      Sonar.get0().getConfig().getVerification().getWriteTimeout(),
      TimeUnit.MILLISECONDS));
  }

  private static void customDisconnect(final @NotNull Channel channel,
                                       final @NotNull SonarPacket packet,
                                       final @NotNull ProtocolVersion protocolVersion) {
    if (channel.isActive()) {
      if (channel.eventLoop().inEventLoop()) {
        _customDisconnect(channel, packet, protocolVersion);
      } else {
        channel.eventLoop().execute(() -> _customDisconnect(channel, packet, protocolVersion));
      }
    }
  }

  /**
   * Disconnect the player before verification (during login)
   */
  private static void _customDisconnect(final @NotNull Channel channel,
                                        final @NotNull SonarPacket packet,
                                        final @NotNull ProtocolVersion protocolVersion) {
    // TODO: recode this
    // Remove the connection handler pipeline to completely take over the channel
    final String handler = Sonar.get0().getPlatform().getConnectionHandler();
    if (channel.pipeline().context(handler) != null) {
      channel.pipeline().remove(handler);
    }
    final String encoder = Sonar.get0().getPlatform().getEncoder().apply(channel.pipeline());
    final ChannelHandler currentEncoder = channel.pipeline().get(encoder);
    // Close the channel if no encoder exists
    if (currentEncoder != null) {
      // We don't need to update the encoder if it has already been replaced by Sonar
      if (!(currentEncoder instanceof SonarPacketEncoder)) {
        final SonarPacketEncoder newEncoder = new SonarPacketEncoder(protocolVersion);
        newEncoder.updateRegistry(SonarPacketRegistry.LOGIN);
        channel.pipeline().replace(encoder, SONAR_PACKET_ENCODER, newEncoder);
      }
      ProtocolUtil.closeWith(channel, protocolVersion, packet);
    } else {
      channel.close();
    }
  }

  @FunctionalInterface
  public interface RemovalListener {
    void accept(final @NotNull ChannelPipeline pipeline,
                final @NotNull String name,
                final @NotNull ChannelHandler handler);
  }

  public InboundHandlerAdapter(@Nullable final String username, final ProtocolVersion protocolVersion, @Nullable final String handshakeHostname, @Nullable final RemovalListener channelRemovalListener) {
    this.username = username;
    this.protocolVersion = protocolVersion;
    this.handshakeHostname = handshakeHostname;
    this.channelRemovalListener = channelRemovalListener;
  }

  public InboundHandlerAdapter() {
  }
}
