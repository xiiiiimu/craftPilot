package com.craftpilot.runtime.external;

import org.apache.catalina.connector.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * The management port (contract 2.1): a second Tomcat connector, bound to the configured loopback address, that
 * serves {@code /internal/**} only ({@link InternalEndpointFilter} keeps the two ports apart). Not opened when
 * {@code craftpilot.internal.enabled} is off.
 */
@Component
public class InternalServer implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private static final Logger LOG = LoggerFactory.getLogger(InternalServer.class);

    private final InternalProperties properties;
    private volatile Connector connector;

    public InternalServer(InternalProperties properties) {
        this.properties = properties;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        if (!properties.enabled()) {
            return;
        }
        Connector internal = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
        internal.setPort(properties.port());
        internal.setProperty("address", properties.address());
        factory.addAdditionalConnectors(internal);
        this.connector = internal;
        LOG.info("internal_port_configured address={} port={}", properties.address(), properties.port());
    }

    public boolean enabled() {
        return connector != null;
    }

    /** The port the management connector actually listens on (useful when configured as 0); -1 when off. */
    public int localPort() {
        Connector current = connector;
        return current == null ? -1 : current.getLocalPort();
    }
}
