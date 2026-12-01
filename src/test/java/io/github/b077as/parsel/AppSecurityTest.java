package io.github.b077as.parsel;

import io.github.b077as.jolt.SecurityPolicy;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppSecurityTest {

    /** The policy is Jolt's default with one source added: fail if a Jolt release changes what Parsel relies on. */
    @Test
    void thePageRunsOnlyItsOwnScriptsAndMayShowRemoteImages() {
        SecurityPolicy policy = App.security(false);
        String csp = policy.appContentSecurityPolicy();
        // the mail frame inherits this policy, so "Load images" needs https here
        assertTrue(csp.contains("img-src 'self' data: blob: https:;"), csp);
        assertTrue(csp.contains("script-src 'self' 'wasm-unsafe-eval'"), csp);
        // jolt.openWindow runs over a channel: without this source no pop-out window opens
        assertTrue(csp.contains("connect-src 'self' data: blob: ws://127.0.0.1:*;"), csp);
        assertEquals(SecurityPolicy.DEFAULT_HTML_CSP, policy.htmlContentSecurityPolicy());
        assertTrue(policy.blockDownloads());
        assertEquals(Set.of(), policy.trustedOrigins());
    }

    @Test
    void onlyDevModeTrustsTheDevServer() {
        assertEquals(Set.of("http://127.0.0.1:5173"), App.security(true).trustedOrigins());
    }
}
