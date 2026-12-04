package org.icij.datashare.text;

import org.icij.datashare.json.JsonObjectMapper;
import org.junit.Test;

import java.nio.file.Path;
import java.util.Date;

import static org.fest.assertions.Assertions.assertThat;
import static org.junit.Assert.fail;


public class ProjectTest {

    @Test()
    public void test_constructor_with_only_name_and_default_values() {
        Project project = new Project("local-datashare");
        assertThat(project.name).isEqualTo("local-datashare");
        assertThat(project.label).isEqualTo("local-datashare");
        assertThat(project.allowFromMask).isEqualTo("*.*.*.*");
    }
    @Test()
    public void test_constructor_with_all_values() {
        Project project = new Project(
                "local-datashare",
                "Local Datashare",
                "A sample project",
                Path.of("/vault/local-datashare"),
                "https://icij.org",
                "Jane Doe",
                "ICIJ",
                null,
                "*.*.*.*",
                new Date(),
                new Date());
        assertThat(project.name).isEqualTo("local-datashare");
        assertThat(project.label).isEqualTo("Local Datashare");
        assertThat(project.description).isEqualTo("A sample project");
        assertThat(project.sourceUrl).isEqualTo("https://icij.org");
        assertThat(project.maintainerName).isEqualTo("Jane Doe");
        assertThat(project.publisherName).isEqualTo("ICIJ");
        assertThat(project.allowFromMask).isEqualTo("*.*.*.*");
    }
    @Test
    public void test_a_project_is_not_readable_by_the_mcp_until_an_admin_allows_it() {
        assertThat(new Project("local-datashare").mcpReadable).isFalse();
    }

    @Test
    public void test_with_mcp_readable_copies_every_other_field() {
        Project project = new Project("local-datashare", "Local Datashare", "A sample project",
                                      Path.of("/vault/local-datashare"), "https://icij.org", "Jane Doe", "ICIJ",
                                      "https://icij.org/logo.png", "127.0.0.1", new Date(1000), new Date(2000));

        Project readable = project.withMcpReadable(true);

        assertThat(readable.mcpReadable).isTrue();
        assertThat(readable.label).isEqualTo("Local Datashare");
        assertThat(readable.description).isEqualTo("A sample project");
        assertThat(readable.sourcePath.toString()).isEqualTo("/vault/local-datashare");
        assertThat(readable.sourceUrl).isEqualTo("https://icij.org");
        assertThat(readable.maintainerName).isEqualTo("Jane Doe");
        assertThat(readable.publisherName).isEqualTo("ICIJ");
        assertThat(readable.logoUrl).isEqualTo("https://icij.org/logo.png");
        assertThat(readable.allowFromMask).isEqualTo("127.0.0.1");
        assertThat(readable.creationDate).isEqualTo(new Date(1000));
        assertThat(readable.updateDate).isEqualTo(new Date(2000));
    }

    @Test
    public void test_the_mcp_flag_is_shown_to_clients() throws Exception {
        String json = JsonObjectMapper.getMapper().writeValueAsString(new Project("foo").withMcpReadable(true));

        assertThat(json).contains("\"mcpReadable\":true");
    }

    @Test
    public void test_a_client_payload_cannot_set_the_mcp_flag() throws Exception {
        // the web client sends whole projects back on PUT: honoring this field would let any project editor
        // open a project to the MCP, whereas only the dedicated endpoint is meant to
        String payload = "{\"name\":\"foo\",\"sourcePath\":\"/vault/foo\",\"mcpReadable\":true}";

        Project project = JsonObjectMapper.getMapper().readValue(payload, Project.class);

        assertThat(project.mcpReadable).isFalse();
    }

    @Test
    public void test_entities_index_of_a_project() {
        assertThat(Project.entitiesIndex("foo")).isEqualTo("foo.entities");
    }

    @Test
    public void test_entities_index_rejects_a_null_project() {
        try {
            Project.entitiesIndex(null);
            fail("should have rejected a null project id");
        } catch (NullPointerException e) {
            assertThat(e.getMessage()).contains("projectId");
        }
    }
}
