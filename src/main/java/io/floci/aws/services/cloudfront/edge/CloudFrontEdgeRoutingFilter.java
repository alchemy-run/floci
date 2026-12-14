package io.floci.aws.services.cloudfront.edge;

import io.floci.aws.services.cloudfront.CloudFrontDistributionFilter;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.Distribution;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;

/**
 * Routes {@code {distributionId}.cloudfront.net} — and any alternate domain
 * name attached to a distribution — to the emulated CloudFront edge.
 *
 * <p>Mirrors the execute-api and AppSync virtual-host filters: the client keeps
 * addressing the AWS hostname, the request is rewritten onto a path-style
 * internal route, and the original Host stays on the request so the edge can
 * build a faithful event object.
 *
 * <p>Marks routed requests so {@link io.floci.aws.services.s3.S3VirtualHostFilter}
 * leaves aliases such as {@code app.localhost} on the edge route.
 */
@Provider
@PreMatching
@Priority(4)
public class CloudFrontEdgeRoutingFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(CloudFrontEdgeRoutingFilter.class);

    static final String EDGE_PREFIX = "/_floci/cloudfront";

    /**
     * Looked up per request rather than injected directly: RESTEasy Reactive
     * builds every {@code @PreMatching} filter during static init, and
     * {@code CloudFrontService} is pinned to run-time initialization in the
     * native image (see {@code --initialize-at-run-time} in application.yml),
     * so holding its client proxy here would bake a run-time-initialized object
     * into the image heap and fail the native build.
     */
    private final Instance<CloudFrontService> service;

    @Inject
    public CloudFrontEdgeRoutingFilter(Instance<CloudFrontService> service) {
        this.service = service;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        URI original = requestContext.getUriInfo().getRequestUri();
        String path = original.getRawPath() == null ? "/" : original.getRawPath();
        if (path.startsWith(EDGE_PREFIX) || path.startsWith("/2020-05-31/") || path.startsWith("/_floci/")) {
            return;
        }
        String hostHeader = requestContext.getHeaderString("Host");
        String host = resolveHost(hostHeader, original);
        if (host == null) {
            return;
        }
        Distribution distribution = service.get().findDistributionByHost(stripPort(host));
        if (distribution == null || !requiresEdgeExecution(distribution)) {
            return;
        }
        if (hostHeader == null || hostHeader.isBlank()) {
            // Preserve HTTP/2 :authority for the function event before the rewrite replaces it with localhost.
            requestContext.getHeaders().putSingle("Host", host);
        }
        URI rewritten = UriBuilder.fromUri(original)
                .host("localhost")
                .replacePath(EDGE_PREFIX + "/" + distribution.getId() + path)
                .build();
        LOG.debugv("Routing CloudFront Host {0}{1} -> {2}", host, path, rewritten.getPath());
        requestContext.setProperty(CloudFrontDistributionFilter.ROUTED_PROPERTY, Boolean.TRUE);
        requestContext.setRequestUri(rewritten);
    }

    private static boolean requiresEdgeExecution(Distribution distribution) {
        if (distribution.getConfig() == null) {
            return false;
        }
        if (distribution.getConfig().getDefaultCacheBehavior() != null
                && distribution.getConfig().getDefaultCacheBehavior().getFunctionAssociations() != null
                && !distribution.getConfig().getDefaultCacheBehavior().getFunctionAssociations().isEmpty()) {
            return true;
        }
        if (distribution.getConfig().getCacheBehaviors() != null
                && distribution.getConfig().getCacheBehaviors().stream().anyMatch(behavior ->
                        behavior.getFunctionAssociations() != null && !behavior.getFunctionAssociations().isEmpty())) {
            return true;
        }
        // Custom origins that are endpoints of this Floci (execute-api, Web Functions, its own
        // listener) are served in-process by CloudFrontServingController without the edge.
        return distribution.getConfig().getOrigins() != null
                && distribution.getConfig().getOrigins().stream().anyMatch(origin -> origin.getVpcOriginConfig() != null);
    }

    /** HTTP/1.1 {@code Host}, else the request URI authority (HTTP/2 {@code :authority}). */
    static String resolveHost(String hostHeader, URI requestUri) {
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader;
        }
        return requestUri != null ? requestUri.getAuthority() : null;
    }

    static String stripPort(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        int colon = host.lastIndexOf(':');
        if (colon > 0) {
            String maybePort = host.substring(colon + 1);
            if (!maybePort.isEmpty() && maybePort.chars().allMatch(Character::isDigit)) {
                return host.substring(0, colon);
            }
        }
        return host;
    }
}
