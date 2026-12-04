package org.icij.datashare.session;

import org.icij.datashare.user.ProjectScope;
import org.icij.datashare.user.User;
import java.util.Collection;
import java.util.Set;

public class ScopedUser extends NarrowedUser {
    public ScopedUser(DatashareUser user, Collection<String> projectIds) {
        super(user, projectIds);
    }

    @Override
    public ProjectScope scope() {
        Set<String> reachable = Set.copyOf(getProjectNames());
        return new ProjectScope.Only(reachable);
    }

    public static User unscoped(User user) {
        if (user instanceof ScopedUser scoped) {
            return scoped.delegate;
        }
        return user;
    }
}
