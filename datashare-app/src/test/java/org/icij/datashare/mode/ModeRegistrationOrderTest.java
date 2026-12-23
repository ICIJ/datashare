package org.icij.datashare.mode;

import net.codestory.http.filters.Filter;
import net.codestory.http.routes.Routes;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.InOrder;
import org.icij.datashare.policies.Policy;
import org.icij.datashare.policies.PolicyAnnotation;
import org.icij.datashare.session.ApiKeyFilter;
import org.icij.datashare.session.CsrfFilter;
import org.icij.datashare.session.LocalUserFilter;
import org.icij.datashare.test.LogbackCapturingRule;

import java.nio.file.Path;

import static org.icij.datashare.mode.ModeFixtures.localMode;
import static org.icij.datashare.mode.ModeFixtures.serverMode;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.test.JarUtil.createJar;
import static org.junit.Assert.assertThrows;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// The order in which a mode registers filters, annotations and routes is behavior. fluent-http stores filters with
// Deque.addFirst and wraps them from head to tail, so the filter registered first is the outermost one and runs
// first: CsrfFilter reads the current user and the API key marker, so it must come last. Around-annotations
// (@Policy...) are bound to a route when it is added, so extensions must be added after them.
public class ModeRegistrationOrderTest {
    @Rule public TemporaryFolder home = new TemporaryFolder();
    @Rule public TemporaryFolder extensionsDir = new TemporaryFolder();
    @Rule public LogbackCapturingRule logback = new LogbackCapturingRule();

    @Test
    public void test_server_mode_runs_csrf_filter_after_authentication() {
        Routes routes = mock(Routes.class, RETURNS_SELF);

        serverMode(homePath(), extensionsPath()).addModeConfiguration(routes);

        InOrder order = inOrder(routes);
        order.verify(routes).filter(ApiKeyFilter.class);
        order.verify(routes).filter(Filter.class);
        order.verify(routes).filter(CsrfFilter.class);
    }

    @Test
    public void test_web_configuration_registers_mode_filters_once() {
        Routes routes = mock(Routes.class, RETURNS_SELF);

        serverMode(homePath(), extensionsPath()).createWebConfiguration().configure(routes);

        verify(routes, times(1)).filter(ApiKeyFilter.class);
        verify(routes, times(1)).filter(CsrfFilter.class);
    }

    @Test
    public void test_server_mode_adds_extensions_after_registering_policy_annotations() throws Exception {
        createJar(extensionsPath(), "extension", """
                package org.icij.datashare.ext.policy;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/") // extensions are only loaded when annotated at class level
                public class PolicyExtResource {
                    @Get("/policy-ext") public String url() { return "policy"; }
                }""");
        Routes routes = mock(Routes.class, RETURNS_SELF);

        serverMode(homePath(), extensionsPath()).createWebConfiguration().configure(routes);

        InOrder order = inOrder(routes);
        order.verify(routes).registerAroundAnnotation(eq(Policy.class), any(PolicyAnnotation.class));
        order.verify(routes).add(argThat((Class<?> c) -> c.getName().equals("org.icij.datashare.ext.policy.PolicyExtResource")));
    }

    @Test
    public void test_does_not_warn_about_an_extension_the_routes_rejected() throws Exception {
        createJar(extensionsPath(), "extension", """
                package org.icij.datashare.ext.rejected;
                import net.codestory.http.annotations.Get;
                import net.codestory.http.annotations.Prefix;
                @Prefix("/") // extensions are only loaded when annotated at class level
                public class RejectedExtResource {
                    @Get("/version") public String version() { return "rejected"; }
                }""");
        Routes routes = mock(Routes.class, RETURNS_SELF);
        when(routes.add(argThat((Class<?> c) -> c.getName().endsWith(".RejectedExtResource")))).thenThrow(new IllegalStateException("rejected"));

        assertThrows(IllegalStateException.class, () -> serverMode(homePath(), extensionsPath()).createWebConfiguration().configure(routes));
        assertThat(logback.logs(RouteOverlapDetector.class)).isEmpty();
    }

    @Test
    public void test_local_mode_runs_csrf_filter_after_the_user_filter() {
        Routes routes = mock(Routes.class, RETURNS_SELF);

        localMode(getClass().getResource("/extensions").getPath()).addModeConfiguration(routes);

        InOrder order = inOrder(routes);
        order.verify(routes).filter(LocalUserFilter.class);
        order.verify(routes).filter(CsrfFilter.class);
    }

    private Path homePath() {
        return home.getRoot().toPath();
    }

    private Path extensionsPath() {
        return extensionsDir.getRoot().toPath();
    }
}
