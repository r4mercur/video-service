package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.config.ImportProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;

/**
 * First-hop check of an import URL (CLAUDE.md 9.9). This is <em>not</em> the SSRF guard - yt-dlp's
 * generic extractor follows redirects and embedded iframes, which a check of the pasted URL
 * cannot see, and a hostname may resolve differently by the time yt-dlp connects. The guard is
 * the egress proxy (egress-proxy/squid.conf), which every yt-dlp request goes through and which
 * refuses the same address ranges as {@link #isForbidden}. This class exists so the obvious case -
 * an admin pasting an internal URL - fails at once with a clear message instead of a proxy error
 * deep inside a worker job, and so the two layers agree on what "internal" means.
 */
@Component
public class ImportUrlGuard {

    /** Resolves a hostname - a seam for tests, which must not depend on real DNS. */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final ImportProperties properties;
    private final HostResolver resolver;

    @Autowired
    public ImportUrlGuard(ImportProperties properties) {
        this(properties, InetAddress::getAllByName);
    }

    ImportUrlGuard(ImportProperties properties, HostResolver resolver) {
        this.properties = properties;
        this.resolver = resolver;
    }

    /**
     * @return the parsed URL, exactly as it will be handed to yt-dlp
     * @throws ImportFailedException INVALID_URL, FORBIDDEN_TARGET, or NETWORK if the host does not
     *                               resolve (transient - DNS hiccups happen)
     */
    public URI check(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL);
        }
        String trimmed = rawUrl.strip();
        if (trimmed.length() > properties.maxUrlLength()) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL,
                    "The link is longer than " + properties.maxUrlLength() + " characters.");
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL);
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL);
        }
        if (uri.getRawUserInfo() != null) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL,
                    "Links with embedded credentials are not supported.");
        }
        // Mirrors the proxy's port rule: anything else is refused there anyway.
        int port = uri.getPort();
        if (port != -1 && port != 80 && port != 443) {
            throw new ImportFailedException(ImportFailureReason.INVALID_URL,
                    "Only links on the standard ports 80 and 443 can be imported.");
        }

        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw new ImportFailedException(ImportFailureReason.NETWORK,
                    "The host " + host + " could not be resolved.");
        }
        if (addresses.length == 0 || Arrays.stream(addresses).anyMatch(ImportUrlGuard::isForbidden)) {
            throw new ImportFailedException(ImportFailureReason.FORBIDDEN_TARGET);
        }
        return uri;
    }

    /**
     * Loopback, private, link-local (incl. the cloud metadata service 169.254.169.254), CGNAT,
     * multicast and reserved ranges, IPv4 and IPv6 - keep in sync with the {@code internal} ACL in
     * egress-proxy/squid.conf.
     */
    static boolean isForbidden(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return isForbiddenIpv4(bytes);
        }
        if (address instanceof Inet6Address) {
            // fc00::/7 unique local
            if ((bytes[0] & 0xfe) == 0xfc) {
                return true;
            }
            // 64:ff9b::/96 (NAT64) and 2002::/16 (6to4) embed an IPv4 address - judge that one.
            if (isNat64(bytes)) {
                return isForbiddenIpv4(Arrays.copyOfRange(bytes, 12, 16));
            }
            if ((bytes[0] & 0xff) == 0x20 && (bytes[1] & 0xff) == 0x02) {
                return isForbiddenIpv4(Arrays.copyOfRange(bytes, 2, 6));
            }
        }
        return false;
    }

    private static boolean isForbiddenIpv4(byte[] bytes) {
        int a = bytes[0] & 0xff;
        int b = bytes[1] & 0xff;
        int c = bytes[2] & 0xff;
        return a == 0                                   // 0.0.0.0/8 "this network"
                || a == 10                              // 10.0.0.0/8
                || a == 127                             // loopback
                || (a == 100 && (b & 0xc0) == 64)       // 100.64.0.0/10 CGNAT
                || (a == 169 && b == 254)               // link-local, metadata service
                || (a == 172 && (b & 0xf0) == 16)       // 172.16.0.0/12 (Docker networks)
                || (a == 192 && b == 0 && c == 0)       // 192.0.0.0/24 IETF protocol assignments
                || (a == 192 && b == 168)               // 192.168.0.0/16
                || (a == 198 && (b == 18 || b == 19))   // 198.18.0.0/15 benchmarking
                || a >= 224;                            // multicast, reserved, broadcast
    }

    private static boolean isNat64(byte[] bytes) {
        if ((bytes[0] & 0xff) != 0x00 || (bytes[1] & 0xff) != 0x64
                || (bytes[2] & 0xff) != 0xff || (bytes[3] & 0xff) != 0x9b) {
            return false;
        }
        for (int i = 4; i < 12; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
