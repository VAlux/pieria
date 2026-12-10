package dev.alvo.pieria.tools.net;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.function.Consumer;

/**
 * Keeps a fetcher off private and loopback addresses, so a link or redirect on a public page can't
 * reach services on the user's machine or network. The check happens before each request; a name that
 * changes its answer between this check and the connection is not caught.
 */
public final class AddressGuard implements Consumer<String> {

  /** Which addresses a host may resolve to. */
  public enum Mode {
    /** Only public addresses. */
    PUBLIC_ONLY,
    /** Public addresses plus site-local and unique-local ones; loopback, link-local, multicast and reserved stay blocked. */
    LOCAL_NETWORK,
    /** Anything. */
    ANY
  }

  private final Mode mode;

  public AddressGuard(Mode mode) {
    this.mode = mode;
  }

  public AddressGuard(boolean allowPrivate) {
    this(allowPrivate ? Mode.ANY : Mode.PUBLIC_ONLY);
  }

  @Override
  public void accept(String host) {
    if (mode == Mode.ANY) {
      return;
    }
    String name = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    InetAddress[] addresses;
    try {
      addresses = InetAddress.getAllByName(name);
    } catch (UnknownHostException e) {
      throw new BlockedAddressException(host + " did not resolve");
    }
    for (InetAddress address : addresses) {
      boolean blocked = mode == Mode.LOCAL_NETWORK ? isBlockedOutsideLan(address) : isBlocked(address);
      if (blocked) {
        throw new BlockedAddressException(host + (mode == Mode.LOCAL_NETWORK
          ? " is not a public or local-network address"
          : " is a private or loopback address; set allowPrivate to crawl it"));
      }
    }
  }

  private static InetAddress embeddedIpv4(byte[] bytes) {
    try {
      return InetAddress.getByAddress(Arrays.copyOfRange(bytes, 12, 16));
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  public static boolean isBlocked(InetAddress address) {
    if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isLinkLocalAddress()
      || address.isSiteLocalAddress() || address.isMulticastAddress()) {
      return true;
    }
    byte[] bytes = address.getAddress();
    if (address instanceof Inet6Address v6) {
      return (bytes[0] & 0xFE) == 0xFC || (v6.isIPv4CompatibleAddress() && isBlocked(embeddedIpv4(bytes)));
    }
    int first = bytes[0] & 0xFF;
    boolean thisNetwork = first == 0;
    boolean sharedAddressSpace = first == 100 && (bytes[1] & 0xC0) == 0x40;
    boolean protocolAssignments = first == 192 && bytes[1] == 0 && bytes[2] == 0;
    boolean reserved = (first & 0xF0) == 0xF0;
    return thisNetwork || sharedAddressSpace || protocolAssignments || reserved;
  }

  /** Like {@link #isBlocked} but lets site-local (10/8, 172.16/12, 192.168/16) and unique-local (fc00::/7) through. */
  static boolean isBlockedOutsideLan(InetAddress address) {
    if (address.isSiteLocalAddress()) {
      return false;
    }
    if (address instanceof Inet6Address) {
      byte[] bytes = address.getAddress();
      if ((bytes[0] & 0xFE) == 0xFC) {
        return false;
      }
    }
    return isBlocked(address);
  }
}
