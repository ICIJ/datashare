package org.icij.datashare.web;

import java.util.HashSet;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.tasks.TaskFinder;
import org.icij.datashare.user.User;

final class McpTasks {
    private McpTasks() {}

    static boolean isReadableBy(User mcpUser, Task<?> task) {
        // Wrapped in Hashset to improve perfs of containsAll
        return new HashSet<>(mcpUser.getProjectNames()).containsAll(TaskFinder.projectIdsOf(task));
    }
}
