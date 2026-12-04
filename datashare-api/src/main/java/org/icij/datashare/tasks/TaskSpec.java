package org.icij.datashare.tasks;

import org.icij.datashare.policies.Role;
import org.icij.datashare.user.User;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface TaskSpec {
    String name();

    default Role requiredRole() {
        return Role.PROJECT_EDITOR;
    }

    default Optional<String> group() {
        return Optional.empty();
    }

    List<String> projects(Map<String, Object> args);

    Map<String, Object> prepare(Map<String, Object> args, User user) throws InvalidTaskArgs;
}
