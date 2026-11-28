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

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import org.jetbrains.annotations.NotNull;
import xyz.jonesdev.sonar.api.Sonar;
import xyz.jonesdev.sonar.common.netty.TailExceptionsHandler;
import xyz.jonesdev.sonar.common.statistics.GlobalSonarStatistics;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.function.Consumer;

public final class InboundHandler extends ChannelInboundHandlerAdapter {
  private final Consumer<ChannelPipeline> sonarPipelineInjector;
  private InetAddress inetAddress;
  // Subnet the player is counted in while being verified (see the subnet limit)
  private String verifyingSubnet;

  @Override
  public void channelActive(final @NotNull ChannelHandlerContext ctx) throws Exception {
    // Increase connections per second for the action bar verbose
    GlobalSonarStatistics.countConnection();
    // Make sure to let the server handle this
    ctx.fireChannelActive();
    // Close the connection before reading anything if the address opens too many connections
    final SocketAddress remoteAddress = ctx.channel().remoteAddress();
    if (remoteAddress instanceof InetSocketAddress) {
      final InetAddress remoteInetAddress = ((InetSocketAddress) remoteAddress).getAddress();
      if (remoteInetAddress != null && !Sonar.get0().getAntiBot().attemptConnection(remoteInetAddress)) {
        ctx.close();
        return;
      }
    }
    // Add the packet handler pipeline
    sonarPipelineInjector.accept(ctx.pipeline());
  }

  @Override
  public void channelInactive(final @NotNull ChannelHandlerContext ctx) throws Exception {
    // Make sure to let the server handle this
    ctx.fireChannelInactive();
    // The player can disconnect without sending the login packet first
    // Account for this by checking if the inetAddress has been set yet
    if (verifyingSubnet != null) {
      Sonar.get0().getAntiBot().removeVerifyingSubnet(verifyingSubnet);
      verifyingSubnet = null;
    }
    if (inetAddress != null) {
      // Remove the IP address from the queue
      Sonar.get0().getAntiBot().getQueue().getPlayers().compute(inetAddress, (ignored, action) -> {
        // The player is not queued, so we need to remove them from other maps as well
        if (action == null) {
          // Remove the IP address from the connected players, if needed
          Sonar.get0().getAntiBot().getConnected().compute(inetAddress, (__, v) -> {
            /*
             * Remove this account from the online players or decrement the number of accounts
             * with the same IP, but only if the player is logging into the backend server.
             * We don't need to decrement the count if the player was just verified since
             * we've never actually incremented it in the first place ¯\_(ツ)_/¯
             */
            if (v == null) {
              Sonar.get0().getAntiBot().getOnline().compute(inetAddress,
                (ignored1, count) -> count == null || count <= 1 ? null : count - 1);
            }
            return null;
          });
        }
        return null;
      });
    }
  }

  /*
   * We can override the default exceptionCaught method since this handler
   * will run before the connection knows that there has been an error.
   */
  @Override
  public void exceptionCaught(final @NotNull ChannelHandlerContext ctx, final Throwable cause) throws Exception {
    ctx.close();
    if (TailExceptionsHandler.LOG_EXCEPTIONS) {
      cause.printStackTrace(System.err);
    }
  }

  public InboundHandler(final Consumer<ChannelPipeline> sonarPipelineInjector) {
    this.sonarPipelineInjector = sonarPipelineInjector;
  }

  public void setInetAddress(final InetAddress inetAddress) {
    this.inetAddress = inetAddress;
  }

  public void setVerifyingSubnet(final String verifyingSubnet) {
    this.verifyingSubnet = verifyingSubnet;
  }

  public InetAddress getInetAddress() {
    return this.inetAddress;
  }
}
