package eu.pajonti.yolk.security;

import eu.pajonti.yolk.config.YolkProperties;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;

/**
 * 4-level SSRF protection inspired by Bindery & Grimmory:
 * - STRICT: blocks loopback, RFC1918, link-local, cloud metadata, multicast, CG-NAT, IPv6 ULA.
 * - LAN: allows RFC1918 private LAN, blocks loopback, link-local, cloud metadata.
 * - LAN_LOOPBACK: allows RFC1918 + loopback, blocks link-local & cloud metadata.
 * - SERVICE: allows admin-configured services (RFC1918 + loopback, plus link-local ONLY when
 *   YOLK_ALLOW_LINK_LOCAL_SERVICES=true for Podman rootless pasta 169.254.1.2, ALWAYS blocking 169.254.169.254).
 */
@Component
public class SsrfGuard {

    public enum Policy {
        STRICT,
        LAN,
        LAN_LOOPBACK,
        SERVICE
    }

    private final YolkProperties properties;

    public SsrfGuard(YolkProperties properties) {
        this.properties = properties;
    }

    public void validateUri(URI uri, Policy policy) {
        if (uri == null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Target URL must specify a valid host");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("Only http and https URLs are permitted");
        }
        String host = uri.getHost().toLowerCase();
        if (host.equals("metadata.google.internal") || host.equals("metadata.goog")) {
            throw new SecurityException("Blocked cloud metadata host: " + host);
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Unable to resolve host: " + host, e);
        }
        if (addresses.length == 0) {
            throw new IllegalArgumentException("Host resolved to no addresses: " + host);
        }

        for (InetAddress addr : addresses) {
            if (!isAddressAllowed(addr, policy)) {
                throw new SecurityException("SSRF policy " + policy + " blocked address " + addr.getHostAddress() + " for host " + host);
            }
        }
    }

    public boolean isAddressAllowed(InetAddress address, Policy policy) {
        if (address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        if (isCloudMetadataIp(address)) {
            return false;
        }
        if (isCarrierGradeNat(address)) {
            return policy != Policy.STRICT;
        }
        if (address.isLoopbackAddress()) {
            return policy == Policy.LAN_LOOPBACK || policy == Policy.SERVICE;
        }
        if (address.isLinkLocalAddress()) {
            return policy == Policy.SERVICE && properties.ssrf().allowLinkLocalServices();
        }
        if (address.isSiteLocalAddress() || isIpv6UniqueLocal(address)) {
            return policy != Policy.STRICT;
        }
        return true;
    }

    private boolean isCloudMetadataIp(InetAddress addr) {
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            // 169.254.169.254 (AWS/GCP/Azure/OpenStack metadata) & 100.100.100.200 (Alibaba)
            return ((b[0] & 0xFF) == 169 && (b[1] & 0xFF) == 254 && (b[2] & 0xFF) == 169 && (b[3] & 0xFF) == 254)
                    || ((b[0] & 0xFF) == 100 && (b[1] & 0xFF) == 100 && (b[2] & 0xFF) == 100 && (b[3] & 0xFF) == 200);
        }
        if (addr instanceof Inet6Address) {
            // fd00:ec2::254 (AWS IMDSv2 IPv6)
            return Arrays.equals(addr.getAddress(), new byte[]{
                    (byte) 0xfd, 0x00, 0x0e, (byte) 0xc2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02, 0x54
            });
        }
        return false;
    }

    private boolean isCarrierGradeNat(InetAddress addr) {
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            return (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64; // 100.64.0.0/10
        }
        return false;
    }

    private boolean isIpv6UniqueLocal(InetAddress addr) {
        if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            return (b[0] & 0xFE) == 0xFC; // fc00::/7
        }
        return false;
    }
}
