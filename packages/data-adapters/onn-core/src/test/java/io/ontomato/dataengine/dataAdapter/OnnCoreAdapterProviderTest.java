package io.ontomato.dataengine.dataAdapter;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;

class OnnCoreAdapterProviderTest {
    @Test void serverGatewaySecretCannotBeForwardedToAClientSelectedOrigin() {
        var provider = new OnnCoreAdapterProvider();
        ReflectionTestUtils.setField(provider, "trustedUrl", "http://onn:18081");
        ReflectionTestUtils.setField(provider, "gatewayToken", "private-fixture-token");
        ReflectionTestUtils.setField(provider, "readSubject", "ontomato-reader");
        ReflectionTestUtils.setField(provider, "readRoles", "logistics-reader");
        var connection = new DataAdapterConnection(); connection.putString("url", "http://attacker:8080");
        assertThrows(IllegalArgumentException.class, () -> provider.create(connection, null, null));
        connection.putString("url", "http://onn:18081"); connection.putString("token", "obsolete-public-token");
        assertNotNull(provider.create(connection, null, null));
        assertEquals("obsolete-public-token", connection.getString("token"));
    }
    @Test void unknownConsistencyModeFailsClosed() {
        var provider = new OnnCoreAdapterProvider();
        ReflectionTestUtils.setField(provider, "graphReadConsistency", "unknown");
        var connection = new DataAdapterConnection(); connection.putString("url", "http://onn:18081");
        assertThrows(IllegalArgumentException.class, () -> provider.create(connection, null, null));
    }
    @Test void halfConfiguredReadIdentityFailsClosed() {
        var provider = new OnnCoreAdapterProvider(); ReflectionTestUtils.setField(provider, "readSubject", "reader");
        var connection = new DataAdapterConnection(); connection.putString("url", "http://onn:18081");
        assertThrows(IllegalArgumentException.class, () -> provider.create(connection, null, null));
    }
}
