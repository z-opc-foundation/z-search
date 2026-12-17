package com.zifang.z.search.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class ApiKeyFilterTest {

    @Test
    void rejectsMissingOrWrongKeyAndAllowsValidOrExemptPaths() throws Exception {
        ApiKeyFilter filter = new ApiKeyFilter("secret-key");

        MockHttpServletRequest bad = new MockHttpServletRequest("GET", "/articles/_search");
        MockHttpServletResponse badRes = new MockHttpServletResponse();
        MockFilterChain badChain = new MockFilterChain();
        filter.doFilter(bad, badRes, badChain);
        assertEquals(401, badRes.getStatus());
        assertNull(badChain.getRequest());
        assertTrue(badRes.getContentAsString().contains("security_exception"));

        MockHttpServletRequest wrong = new MockHttpServletRequest("GET", "/");
        wrong.addHeader("X-API-Key", "nope");
        MockHttpServletResponse wrongRes = new MockHttpServletResponse();
        filter.doFilter(wrong, wrongRes, new MockFilterChain());
        assertEquals(401, wrongRes.getStatus());

        MockHttpServletRequest good = new MockHttpServletRequest("GET", "/_cluster/health");
        good.addHeader("Authorization", "ApiKey secret-key");
        MockHttpServletResponse goodRes = new MockHttpServletResponse();
        MockFilterChain goodChain = new MockFilterChain();
        filter.doFilter(good, goodRes, goodChain);
        assertEquals(200, goodRes.getStatus());
        assertNotNull(goodChain.getRequest());

        MockHttpServletRequest console = new MockHttpServletRequest("GET", "/console/index.html");
        MockHttpServletResponse consoleRes = new MockHttpServletResponse();
        MockFilterChain consoleChain = new MockFilterChain();
        filter.doFilter(console, consoleRes, consoleChain);
        assertEquals(200, consoleRes.getStatus());
        assertNotNull(consoleChain.getRequest());

        ApiKeyFilter disabled = new ApiKeyFilter("");
        MockHttpServletRequest open = new MockHttpServletRequest("GET", "/");
        MockHttpServletResponse openRes = new MockHttpServletResponse();
        MockFilterChain openChain = new MockFilterChain();
        disabled.doFilter(open, openRes, openChain);
        assertEquals(200, openRes.getStatus());
        assertNotNull(openChain.getRequest());
    }
}
