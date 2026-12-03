package org.icij.datashare.project;

import org.icij.datashare.Repository;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.session.ScopedUser;
import org.icij.datashare.text.Project;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import java.util.List;
import java.util.stream.Stream;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.project.ProjectAccessChannel.MCP;
import static org.icij.datashare.project.ProjectAccessChannel.WEB;
import static org.icij.datashare.user.User.localUser;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.initMocks;


public class ProjectAccessServiceTest {
    private static final Project OPEN = new Project("open-project").withMcpReadable(true);
    private static final Project CLOSED = new Project("closed-project").withMcpReadable(false);
    private static final DatashareUser USER = new DatashareUser(localUser("jane", "open-project", "closed-project"));

    @Mock Repository repository;
    private ProjectAccessService access;

    @Before
    public void setUp() {
        initMocks(this);
        access = new ProjectAccessService(repository);
        when(repository.getProjects(anyList())).thenAnswer(call -> projectsInDatabaseAmong(call.getArgument(0)));
    }


    private static List<Project> projectsInDatabaseAmong(List<String> projectIds) {
        return Stream.of(OPEN, CLOSED).filter(project -> projectIds.contains(project.getId())).toList();
    }

    @Test
    public void test_the_web_lists_every_project_the_user_is_granted_whatever_the_mcp_flag() {
        assertThat(access.readableProjects(USER, WEB)).containsOnly(OPEN, CLOSED);
    }

    @Test
    public void test_the_mcp_lists_only_the_granted_projects_opened_to_it() {
        assertThat(access.readableProjects(USER, MCP)).containsOnly(OPEN);
    }


    @Test
    public void test_a_key_scoped_user_lists_only_the_projects_of_its_key_that_are_opened_to_the_mcp() {
        // OPEN is opened to the MCP and granted to jane, but the key does not reach it: neither right is enough alone
        DatashareUser keyReachingOnlyTheClosedProject = new ScopedUser(USER, List.of("closed-project"));

        assertThat(access.readableProjects(keyReachingOnlyTheClosedProject, MCP)).isEmpty();
        assertThat(access.readableProjects(keyReachingOnlyTheClosedProject, WEB)).containsOnly(CLOSED);
    }

    @Test
    public void test_a_key_scoped_user_keeps_the_projects_of_its_key_opened_to_the_mcp() {
        DatashareUser keyReachingOnlyTheOpenProject = new ScopedUser(USER, List.of("open-project"));

        assertThat(access.readableProjects(keyReachingOnlyTheOpenProject, MCP)).containsOnly(OPEN);
    }

    @Test
    public void test_get_readable_project_refuses_a_project_outside_the_scope_of_the_key() {
        DatashareUser keyReachingOnlyTheClosedProject = new ScopedUser(USER, List.of("closed-project"));

        try {
            access.getReadableProject(keyReachingOnlyTheClosedProject, "open-project", MCP);
            fail("a project outside the scope of the key must not be readable even when opened to the MCP");
        } catch (ProjectNotReadable e) {
            assertThat(e.projectId).isEqualTo("open-project");
        }
    }

    @Test
    public void test_get_readable_project_returns_the_project_opened_to_the_mcp() {
        assertThat(access.getReadableProject(USER, "open-project", MCP)).isSameAs(OPEN);
    }

    @Test
    public void test_get_readable_project_refuses_a_project_closed_to_the_mcp_and_names_it() {
        try {
            access.getReadableProject(USER, "closed-project", MCP);
            fail("a project closed to the MCP must not be readable through it");
        } catch (ProjectNotReadable e) {
            assertThat(e.projectId).isEqualTo("closed-project");
            assertThat(e.channel).isEqualTo(MCP);
        }
    }

    @Test
    public void test_get_readable_project_still_serves_the_same_closed_project_to_the_web() {
        assertThat(access.getReadableProject(USER, "closed-project", WEB)).isSameAs(CLOSED);
    }

    @Test
    public void test_get_readable_project_refuses_an_existing_project_the_user_is_not_granted() {
        DatashareUser outsider = new DatashareUser(localUser("john", "other-project"));

        try {
            access.getReadableProject(outsider, "open-project", WEB);
            fail("an existing project outside the user's grants must not be readable");
        } catch (ProjectNotReadable e) {
            assertThat(e.projectId).isEqualTo("open-project");
            assertThat(e.channel).isEqualTo(WEB);
        }
    }

    @Test
    public void test_get_readable_project_refuses_a_project_not_in_DB() {
        try {
            access.getReadableProject(USER, "unknown-project", WEB);
            fail("a project that does not exist must not be readable");
        } catch (ProjectNotReadable e) {
            assertThat(e.projectId).isEqualTo("unknown-project");
            assertThat(e.channel).isEqualTo(WEB);
        }
    }

    @Test
    public void test_a_granted_project_without_a_row_in_database_is_open_to_the_mcp() {
        // OAuth group projects often have no row: no admin ever closed them, so they stay open
        DatashareUser groupMember = new DatashareUser(localUser("jane", "open-project", "group-project"));

        assertThat(access.getReadableProject(groupMember, "group-project", MCP).getId()).isEqualTo("group-project");
        assertThat(access.readableProjects(groupMember, MCP)).hasSize(2);
    }

    @Test
    public void test_the_entities_index_is_read_with_the_rights_of_its_project() {
        // myproject.entities is granted to whoever is granted myproject, so it must follow the same flag
        assertThat(access.getReadableProject(USER, "open-project.entities", MCP)).isSameAs(OPEN);
        try {
            access.getReadableProject(USER, "closed-project.entities", MCP);
            fail("the entities index of a project closed to the MCP must not be readable through it");
        } catch (ProjectNotReadable e) {
            assertThat(e.projectId).isEqualTo("closed-project.entities");
        }
    }
}
