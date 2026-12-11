package org.icij.datashare.session;

import org.icij.datashare.user.ProjectScope;
import org.junit.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.fest.assertions.Assertions.assertThat;

public class McpUserTest {
    private final DatashareUser original = new DatashareUser(Map.of(
            "uid", "user",
            "groups_by_applications", Map.of("datashare", List.of("a", "b", "c"))));

    @Test
    public void test_only_the_open_projects_are_granted() {
        McpUser mcpUser = new McpUser(original, List.of("b", "z"));

        assertThat(mcpUser.getProjectNames()).containsOnly("b");
        assertThat(mcpUser.isGranted("a")).isFalse();
    }

    @Test
    public void test_details_project_list_is_narrowed() {
        McpUser mcpUser = new McpUser(original, List.of("b"));

        Map<?, ?> groups = (Map<?, ?>) mcpUser.getDetails().get("groups_by_applications");

        assertThat(groups.get("datashare")).isEqualTo(List.of("b"));
    }

    @Test
    public void test_the_user_it_wraps_is_not_mutated() {
        new McpUser(original, List.of("b"));

        assertThat(original.getProjectNames()).containsOnly("a", "b", "c");
    }

    @Test
    public void test_a_session_user_keeps_its_unrestricted_scope() {
        McpUser mcpUser = new McpUser(original, List.of("b"));

        assertThat(mcpUser.scope()).isSameAs(ProjectScope.ALL);
    }

    @Test
    public void test_an_api_key_keeps_its_scope() {
        ScopedUser key = new ScopedUser(original, List.of("a", "b"));
        McpUser mcpUser = new McpUser(key, List.of("b", "c"));

        assertThat(mcpUser.scope()).isEqualTo(new ProjectScope.Only(Set.of("a", "b")));
        assertThat(mcpUser.getProjectNames()).containsOnly("b");
    }
}
