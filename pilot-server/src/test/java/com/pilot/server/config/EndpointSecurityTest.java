package com.pilot.server.config;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 验证出站端点同源校验与云元数据地址防护边界。 */
class EndpointSecurityTest {

    @Test
    void detectsCloudMetadataHostsAndUrlsAcrossFormats() {
        assertTrue(EndpointSecurity.isCloudMetadataHost("169.254.169.254"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("169.254.170.2"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("169.254.0.1"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("[fd00:ec2::254]"));
        assertTrue(EndpointSecurity.isCloudMetadataHost("METADATA.GOOGLE.INTERNAL.."));
        assertTrue(EndpointSecurity.isCloudMetadataHost("metadata."));
        assertTrue(EndpointSecurity.isCloudMetadataUrl("http://169.254.169.254/latest/meta-data/"));
        assertTrue(EndpointSecurity.isCloudMetadataUrl("https://[fd00:ec2::254]/latest"));

        assertFalse(EndpointSecurity.isCloudMetadataHost(null));
        assertFalse(EndpointSecurity.isCloudMetadataHost("   "));
        assertFalse(EndpointSecurity.isCloudMetadataHost("api.example.com"));
        assertFalse(EndpointSecurity.isCloudMetadataUrl(null));
        assertFalse(EndpointSecurity.isCloudMetadataUrl("not a valid uri ://"));
        assertFalse(EndpointSecurity.isCloudMetadataUrl("https://api.example.com/v1"));
    }

    @Test
    void comparesOriginsIncludingImplicitDefaultPortsAndBlankHandling() {
        assertTrue(EndpointSecurity.sameOrigin("https://api.example.com/v1", "https://API.EXAMPLE.COM:443/v2"));
        assertTrue(EndpointSecurity.sameOrigin("http://localhost/a", "http://localhost:80/b"));
        assertFalse(EndpointSecurity.sameOrigin("https://api.example.com", "http://api.example.com"));
        assertFalse(EndpointSecurity.sameOrigin("http://localhost:8080", "http://localhost:8081"));
        assertFalse(EndpointSecurity.sameOrigin("http://localhost", "not a uri"));
        assertFalse(EndpointSecurity.sameOrigin(null, "http://localhost"));

        assertTrue(EndpointSecurity.sameOriginOrBothBlank(null, "  "));
        assertTrue(EndpointSecurity.sameOriginOrBothBlank("https://api.example.com/a", "https://api.example.com:443/b"));
        assertFalse(EndpointSecurity.sameOriginOrBothBlank("https://api.example.com", ""));
        assertFalse(EndpointSecurity.sameOriginOrBothBlank("", "https://api.example.com"));
    }
}
