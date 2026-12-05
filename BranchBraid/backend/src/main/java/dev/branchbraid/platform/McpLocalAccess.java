package dev.branchbraid.platform;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "branchbraid.mcp.enabled", havingValue = "true")
class McpLocalAccess {
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1");
    private static final String IPV4_OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern IPV4 = Pattern.compile(IPV4_OCTET + "(?:\\." + IPV4_OCTET + "){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:]{2,45}");
    private final InetAddress trustedPeer;

    McpLocalAccess(@Value("${branchbraid.mcp.trusted-peer:}") String trustedPeer) {
        this.trustedPeer = trustedPeer.isBlank() ? null : literalAddress(trustedPeer.strip());
        if (!trustedPeer.isBlank() && (this.trustedPeer == null || this.trustedPeer.isAnyLocalAddress()
                || this.trustedPeer.isMulticastAddress())) {
            throw new IllegalArgumentException("The trusted MCP peer must be a single IP address");
        }
    }

    boolean allows(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (!LOOPBACK.contains(request.getServerName()) ||
                (!LOOPBACK.contains(remote) && (trustedPeer == null || !trustedPeer.equals(literalAddress(remote))))) return false;
        var origins = Collections.list(request.getHeaders(HttpHeaders.ORIGIN));
        if (origins.isEmpty()) return true;
        if (origins.size() != 1) return false;
        try {
            URI origin = URI.create(origins.getFirst());
            return ("http".equals(origin.getScheme()) || "https".equals(origin.getScheme()))
                && origin.getHost() != null && LOOPBACK.contains(origin.getHost())
                && origin.getRawUserInfo() == null && "".equals(origin.getRawPath())
                && origin.getRawQuery() == null && origin.getRawFragment() == null
                && origin.getPort() <= 65535;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static InetAddress literalAddress(String address) {
        if (!IPV4.matcher(address).matches() && !(address.contains(":") && IPV6.matcher(address).matches())) return null;
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException malformed) {
            return null;
        }
    }
}
