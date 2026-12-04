package org.icij.datashare.session;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import net.codestory.http.Context;
import net.codestory.http.filters.Filter;
import net.codestory.http.filters.PayloadSupplier;
import net.codestory.http.payload.Payload;
import org.icij.datashare.project.ProjectAccessService;
import org.icij.datashare.text.Project;
import org.icij.datashare.web.McpResource;
import java.util.List;
import static org.icij.datashare.project.ProjectAccessChannel.MCP;

/**
 * Limits the projects the user has access to when making the request through the MCP endpoint.
 * The projects that are allowed are the ones that were not closed to MCP use by an admin using PATCH on /projectID/mcp.
 * <p>
 * This hides closed projects from the MCP tools only, it is not an access control: the filter applies to
 * {@code /api/mcp} and nothing else, so whoever holds the same API key or session can still reach a closed project
 * through the regular REST routes.
 * See also {@link org.icij.datashare.web.ProjectResource#projectMcpReadableUpdate(String, Context)}.
 */
@Singleton
public class McpProjectScopeFilter implements Filter {
    private final ProjectAccessService projectAccess;

    @Inject
    public McpProjectScopeFilter(ProjectAccessService projectAccess) {
        this.projectAccess = projectAccess;
    }

    @Override
    public boolean matches(String uri, Context context) {
        return uri.startsWith(McpResource.PATH);
    }

    @Override
    public Payload apply(String uri, Context context, PayloadSupplier nextFilter) throws Exception {
        DatashareUser user = (DatashareUser) context.currentUser();
        context.setCurrentUser(openProjectsOf(user));
        return nextFilter.get();
    }

    private McpUser openProjectsOf(DatashareUser user) {
        List<String> openProjectIds = projectAccess.readableProjects(user, MCP).stream().map(Project::getId).toList();
        return new McpUser(user, openProjectIds);
    }
}
