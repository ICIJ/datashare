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
 * The only projects that are allowed are the ones that were opened by admin to MCP use using PATCH on /projectID/mcp.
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
        context.setCurrentUser(scopedToOpenProjects(user));
        return nextFilter.get();
    }

    private ScopedUser scopedToOpenProjects(DatashareUser user) {
        List<String> openProjectIds = projectAccess.readableProjects(user, MCP).stream().map(Project::getId).toList();
        //Unscope first to avoid having nested ScopedUser
        return new ScopedUser((DatashareUser) ScopedUser.unscoped(user), openProjectIds);
    }
}
