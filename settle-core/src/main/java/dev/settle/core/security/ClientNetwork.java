package dev.settle.core.security;

import java.net.InetAddress;
import java.util.HexFormat;

/**
 * Who a request is counted for. It is the address of the connection, or the one that Tomcat took from
 * {@code X-Forwarded-For} if, and only as far as, the request came through proxies it trusts.
 */
final class ClientNetwork {

    private ClientNetwork() {}

    /** An IPv4 address, or the first half of an IPv6 address, which is what one customer is given. */
    static String of(String address) {
        if (address == null) {
            return "";
        }
        if (!address.contains(":")) {
            return address;
        }
        try {
            byte[] bytes = InetAddress.ofLiteral(address).getAddress();
            return bytes.length == 4 ? address : HexFormat.of().formatHex(bytes, 0, 8);
        } catch (IllegalArgumentException e) {
            return address;
        }
    }
}
