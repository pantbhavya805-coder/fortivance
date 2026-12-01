package com.fortivance.vendor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A Hibernate lazy proxy is a subclass of Vendor with extra getters (hibernateLazyInitializer, handler) whose values
 * Jackson cannot serialise. GET /api/vendors/search returned 500 when a page held a fourth party and its parent,
 * because the parent came back as such a proxy. This stands in for the proxy without needing a database.
 */
class VendorJsonTest {

    /** What a lazy proxy adds on top of Vendor: two internal objects with nothing Jackson can write. */
    static class ProxyLikeVendor extends Vendor {
        public Object getHibernateLazyInitializer() { return new Object(); }
        public Object getHandler() { return new Object(); }
    }

    /** The same shape on a class without Vendor's annotation, to show the failure the annotation prevents. */
    static class Unprotected {
        public String getName() { return "x"; }
        public Object getHibernateLazyInitializer() { return new Object(); }
    }

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    @Test
    void proxyInternalsAreLeftOutOfVendorJson() throws Exception {
        String out = json.writeValueAsString(new ProxyLikeVendor());
        assertThat(out).doesNotContain("hibernateLazyInitializer").doesNotContain("handler");
    }

    @Test
    void withoutTheIgnoreTheSameShapeFails() {
        assertThatThrownBy(() -> json.writeValueAsString(new Unprotected()))
                .hasMessageContaining("No serializer found");
    }
}
