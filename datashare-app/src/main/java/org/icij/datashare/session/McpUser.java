package org.icij.datashare.session;

import org.icij.datashare.user.ProjectScope;
import java.util.Collection;

/**
 * The user seen through the MCP endpoint: same user, but only the projects opened to the MCP are visible. Only the
 * projects and the details change, everything else is the wrapped user's
 */
public class McpUser extends NarrowedUser {
    public McpUser(DatashareUser user, Collection<String> openProjectIds) {
        super(user, openProjectIds);
    }

    @Override
    public ProjectScope scope() {
        return delegate.scope();
    }
}
