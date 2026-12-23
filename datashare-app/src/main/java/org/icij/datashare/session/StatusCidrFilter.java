package org.icij.datashare.session;

import com.google.inject.Inject;
import net.codestory.http.Context;
import net.codestory.http.filters.Filter;
import net.codestory.http.filters.PayloadSupplier;
import net.codestory.http.payload.Payload;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.web.StatusResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * HTTP filter that allows unauthenticated access to the {@code /api/status} endpoint
 * from trusted networks defined by CIDR notation.
 *
 * Authenticated users can reach the status endpoint from any IP address.
 * Unauthenticated requests are only allowed if the client IP belongs to one of the
 * configured CIDR subnets (localhost by default). All other unauthenticated requests
 * are rejected with a 403 response.
 *
 * This filter must be placed first in the filter chain so it can bypass
 * authentication for trusted networks.
 *
 * @see StatusResource
 */
public class StatusCidrFilter implements Filter {
    private static final Logger logger = LoggerFactory.getLogger(StatusCidrFilter.class);
    static final String STATUS_PATH = "/api/status";
    private final StatusResource statusResource;
    private final AllowedNetworks allowedNetworks;

    /**
     * Creates a new filter with CIDR subnets read from the {@code statusAllowedNets} property.
     * All CIDR entries are parsed and validated eagerly at construction time.
     *
     * @param propertiesProvider provides the comma-separated CIDR list (defaults to {@code 127.0.0.0/8,::1/128})
     * @param statusResource     the resource called directly when access is granted
     * @throws AllowedNetworks.InvalidCidrException if any CIDR entry is invalid
     */
    @Inject
    public StatusCidrFilter(PropertiesProvider propertiesProvider, StatusResource statusResource) {
        this.statusResource = statusResource;
        this.allowedNetworks = new AllowedNetworks(propertiesProvider);
        logger.info("Status endpoint allows unauthenticated access from CIDRs: {}", allowedNetworks.asCidrBlocks());
    }

    /**
     * Returns {@code true} only for the exact {@code /api/status} path.
     */
    @Override
    public boolean matches(String uri, Context context) {
        return STATUS_PATH.equals(uri);
    }

    /**
     * Applies the CIDR-based access control logic.
     *
     * If the user is already authenticated, delegates to the next filter.
     * If the client IP matches an allowed CIDR, calls StatusResource.getStatus directly,
     * bypassing the rest of the filter chain.
     * Otherwise, returns a 403 JSON error response.
     */
    @Override
    public Payload apply(String uri, Context context, PayloadSupplier nextFilter) throws Exception {
        if (context.currentUser() != null) {
            return nextFilter.get();
        }
        InetSocketAddress socketAddress = context.request().clientAddress();
        if (socketAddress != null) {
            InetAddress clientAddr = socketAddress.getAddress();
            if (clientAddr != null && this.allowedNetworks.isAllowed(clientAddr)) {
                return statusResource.getStatus(context);
            }
        }
        String clientIp = socketAddress != null && socketAddress.getAddress() != null ?
                          socketAddress.getAddress().getHostAddress() : "unknown";
        logger.info("denied unauthenticated access to {} from {}", STATUS_PATH, clientIp);
        return new Payload("application/json", "{\"error\":\"Not authorized\"}", 403);
    }

}
