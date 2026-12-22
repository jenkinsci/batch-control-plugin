package io.jenkins.plugins.batchcontrol;

import com.michelin.cio.hudson.plugins.rolestrategy.PermissionEntry;
import com.michelin.cio.hudson.plugins.rolestrategy.Role;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleBasedAuthorizationStrategy;
import com.michelin.cio.hudson.plugins.rolestrategy.RoleMap;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.HudsonPrivateSecurityRealm;
import io.jenkins.plugins.batchcontrol.security.BatchControlRoleBasedAuthorizationStrategy;
import java.lang.reflect.Method;
import java.net.URL;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Issue #166, D-35f: role-strategy 928 and later add a user and group search to Assign Roles. The
 * page reads {@code strategy.descriptor.principalSearchAvailable} and calls
 * {@code /descriptor/<strategy class>/searchPrincipals}; under the Batch Control strategy both are
 * forwarded to role-strategy's own descriptor. Matrix rows T-02-220 and T-02-221 (note 427).
 *
 * <p>The default build uses role-strategy 927 (D-35g), which has no search: T-02-221 is skipped
 * there by an assumption and runs in the weekly role-strategy-latest job, which builds against the
 * newest release and runs {@code Role*Test}.
 */
@WithJenkins
public class RolePrincipalSearchTest {

    private static final String SEARCH = "descriptor/" + BatchControlRoleBasedAuthorizationStrategy.class.getName()
            + "/searchPrincipals?q=ali";

    private JenkinsRule j;

    @BeforeEach
    public void setUp(JenkinsRule rule) throws Exception {
        this.j = rule;
        HudsonPrivateSecurityRealm realm = new HudsonPrivateSecurityRealm(false, false, null);
        for (String u : new String[] {"admin", "reader", "alice"}) {
            realm.createAccount(u, u);
        }
        j.jenkins.setSecurityRealm(realm);
        TreeMap<Role, Set<PermissionEntry>> global = new TreeMap<>();
        global.put(new Role("admin", Pattern.compile(".*"), Set.of(Jenkins.ADMINISTER), ""),
                new HashSet<>(Set.of(PermissionEntry.user("admin"))));
        global.put(new Role("reader", Pattern.compile(".*"), Set.of(Jenkins.READ), ""),
                new HashSet<>(Set.of(PermissionEntry.user("reader"), PermissionEntry.user("alice"))));
        Map<String, RoleMap> m = new HashMap<>();
        m.put(RoleBasedAuthorizationStrategy.GLOBAL, new RoleMap(global));
        m.put(RoleBasedAuthorizationStrategy.PROJECT, new RoleMap(new TreeMap<>()));
        m.put(RoleBasedAuthorizationStrategy.SLAVE, new RoleMap(new TreeMap<>()));
        j.jenkins.setAuthorizationStrategy(new BatchControlRoleBasedAuthorizationStrategy(m, Collections.emptySet()));
    }

    /**
     * T-02-220: a user with only Overall/Read is refused the search (403), whatever role-strategy
     * is installed. On a role-strategy without the search (927), the administrator is told there is
     * none: {@code principalSearchAvailable} is false and the URL answers 404, as under the plain
     * strategy. Guard: the administrator is not refused with 403.
     */
    @Test
    public void t_02_220_searchIsRefusedWithoutPermissionAndAbsentOn927() throws Exception {
        assertEquals(403, get("reader", SEARCH).getStatusCode(), "Overall/Read alone must not search the realm");
        int admin = get("admin", SEARCH).getStatusCode();
        assertTrue(admin != 403, "guard: the administrator must not be refused with 403, got " + admin);
        if (!roleStrategyHasSearch()) {
            assertFalse(availableAs("admin"), "role-strategy without a search: principalSearchAvailable must be false");
            assertEquals(404, admin, "role-strategy without a search: the URL must answer 404");
        }
    }

    /**
     * T-02-221 (role-strategy 928 and later): for the administrator, {@code principalSearchAvailable}
     * is role-strategy's own answer, and the search answers 200 with a JSON result list by GET (as the
     * page calls it) and by POST with a crumb; when the search is available, "ali" finds alice.
     */
    @Test
    public void t_02_221_searchIsForwardedToRoleStrategy() throws Exception {
        assumeTrue(roleStrategyHasSearch(), "the installed role-strategy has no principal search (927, D-35g)");
        boolean plain;
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            plain = Boolean.TRUE.equals(RoleBasedAuthorizationStrategy.DescriptorImpl.class
                    .getMethod("isPrincipalSearchAvailable").invoke(RoleBasedAuthorizationStrategy.DESCRIPTOR));
        }
        assertEquals(plain, availableAs("admin"), "principalSearchAvailable must be role-strategy's own answer");

        WebResponse byGet = get("admin", SEARCH);
        assertEquals(200, byGet.getStatusCode(), "the search must answer by GET: " + byGet.getContentAsString());
        assertTrue(byGet.getContentAsString().contains("\"results\""), "a JSON result list: " + byGet.getContentAsString());
        if (plain) {
            assertTrue(byGet.getContentAsString().contains("alice"), "'ali' must find alice: " + byGet.getContentAsString());
        }
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        wc.login("admin");
        WebRequest post = new WebRequest(wc.createCrumbedUrl(SEARCH.substring(0, SEARCH.indexOf('?'))), HttpMethod.POST);
        assertEquals(200, wc.getPage(post).getWebResponse().getStatusCode(), "the search must answer by POST with a crumb too");
    }

    private WebResponse get(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withThrowExceptionOnFailingStatusCode(false);
        wc.login(user);
        return wc.getPage(new WebRequest(new URL(j.getURL(), path), HttpMethod.GET)).getWebResponse();
    }

    /** The page's {@code strategy.descriptor.principalSearchAvailable}, looked up by name as the page does. */
    private boolean availableAs(String user) throws Exception {
        Object d = j.jenkins.getDescriptorByType(BatchControlRoleBasedAuthorizationStrategy.DescriptorImpl.class);
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return Boolean.TRUE.equals(d.getClass().getMethod("isPrincipalSearchAvailable").invoke(d));
        }
    }

    private static boolean roleStrategyHasSearch() {
        for (Method m : RoleBasedAuthorizationStrategy.DescriptorImpl.class.getMethods()) {
            if (m.getName().equals("doSearchPrincipals")) {
                return true;
            }
        }
        return false;
    }
}
