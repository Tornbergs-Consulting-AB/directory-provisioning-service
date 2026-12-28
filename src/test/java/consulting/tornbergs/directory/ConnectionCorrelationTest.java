// Copyright 2026 Tornbergs Consulting AB
// SPDX-License-Identifier: Apache-2.0
package consulting.tornbergs.directory;

import io.vertx.core.http.HttpServerRequest;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionCorrelationTest {
    private final String auth="Basic "+Base64.getEncoder().encodeToString(
        "cn=svc,dc=example:synthetic".getBytes(StandardCharsets.UTF_8));

    private ProvisioningResource resource(AtomicReference<String> observed,Api.Failure failure,boolean tls) {
        var resource=new ProvisioningResource();
        resource.http=(HttpServerRequest)Proxy.newProxyInstance(HttpServerRequest.class.getClassLoader(),
            new Class<?>[]{HttpServerRequest.class},(p,m,a)->{
                if(m.getName().equals("isSSL"))return tls;
                throw new UnsupportedOperationException(m.getName());
            });
        resource.ldap=new LdapService(){
            @Override public void checkConnection(String username,String password,String correlation) {
                observed.set(correlation);
                if(failure!=null)throw failure;
            }
        };
        return resource;
    }

    @Test void connectionSuccessUsesCallerIdForLdapAndResponse() {
        var observed=new AtomicReference<String>();
        var response=resource(observed,null,true).connectionTest(auth,"load-demo-p1-1");
        assertEquals(200,response.getStatus());
        assertEquals("load-demo-p1-1",observed.get());
        assertEquals(observed.get(),response.getHeaderString("X-Correlation-ID"));
    }

    @Test void connectionFailurePreservesCallerIdAndBusyHeader() {
        var observed=new AtomicReference<String>();
        var response=resource(observed,new Api.Failure(503,"SERVICE_BUSY","Busy."),true)
            .connectionTest(auth,"load-demo-p5-1");
        assertEquals(503,response.getStatus());
        assertEquals("load-demo-p5-1",observed.get());
        assertEquals(observed.get(),response.getHeaderString("X-Correlation-ID"));
        assertEquals(observed.get(),((Api.Reply)response.getEntity()).requestId());
        assertEquals("1",response.getHeaderString("Retry-After"));
    }

    @Test void missingOrUnsafeIdsBecomeUuidBeforeReachingLdap() {
        for(String invalid:new String[]{null,"","unsafe value","bad\r\nheader","x".repeat(129)}) {
            var observed=new AtomicReference<String>();
            var response=resource(observed,null,true).connectionTest(auth,invalid);
            assertEquals(200,response.getStatus());
            assertDoesNotThrow(()->UUID.fromString(observed.get()));
            assertEquals(observed.get(),response.getHeaderString("X-Correlation-ID"));
        }
        String boundary="x".repeat(128);
        assertEquals(boundary,ProvisioningResource.correlationId(boundary));
    }

    @Test void preLdapFailuresAlsoPreserveValidCallerId() {
        var observed=new AtomicReference<String>();
        var response=resource(observed,null,false).connectionTest(auth,"load-no-tls");
        assertEquals(400,response.getStatus());
        assertNull(observed.get());
        assertEquals("load-no-tls",response.getHeaderString("X-Correlation-ID"));
        assertEquals("load-no-tls",((Api.Reply)response.getEntity()).requestId());
        response=resource(observed,null,true).connectionTest(null,"load-no-auth");
        assertEquals(401,response.getStatus());
        assertNull(observed.get());
        assertEquals("load-no-auth",response.getHeaderString("X-Correlation-ID"));
    }
}
