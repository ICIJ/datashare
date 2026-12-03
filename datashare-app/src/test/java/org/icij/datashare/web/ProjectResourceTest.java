package org.icij.datashare.web;

import net.codestory.http.filters.basic.BasicAuthFilter;
import net.codestory.http.security.Users;
import org.icij.datashare.PropertiesProvider;
import org.icij.datashare.Repository;
import org.icij.datashare.asynctasks.Task;
import org.icij.datashare.cli.Mode;
import org.icij.datashare.db.JooqRepository;
import org.icij.datashare.project.admin.ProjectAdminService;
import org.icij.datashare.project.admin.ProjectDeleteOptions;
import org.icij.datashare.project.admin.ProjectDeleted;
import org.icij.datashare.project.admin.ValidationException;
import org.icij.datashare.policies.*;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.session.LocalUserFilter;
import org.icij.datashare.session.ScopedUser;
import org.icij.datashare.session.YesBasicAuthFilter;
import org.icij.datashare.asynctasks.TaskManager;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.datashare.user.User;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static java.util.Arrays.asList;
import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.text.Project.project;
import static org.icij.datashare.user.User.localUser;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.initMocks;

public class ProjectResourceTest extends AbstractProdWebServerTest {
    @Mock Repository repository;
    @Mock JooqRepository jooqRepository;
    @Mock Indexer indexer;
    @Mock ProjectAdminService projectAdminService;
    @Mock
    TaskManager taskManager;
    PropertiesProvider propertiesProvider;
    Authorizer authorizer;
    @Mock
    CasbinRuleAdapter adapter;

    private Users get_datashare_users(String uid, List<String> groups) {
        User user = new User(new HashMap<>() {{
            put("uid", uid);
            put("groups_by_applications", Map.of("datashare", groups));
        }});
        return DatashareUser.singleUser(user);
    }

    private Users get_datashare_users(List<String> groups) {
        return get_datashare_users("local", groups);
    }

    @Test
    public void test_get_project() {
        Project project = new Project("projectId");
        when(repository.getProjects(any())).thenReturn(List.of(project));
        get("/api/project/projectId").should()
                .respond(200)
                .contain("\"name\":\"projectId\"")
                .contain("\"label\":\"projectId\"");
    }

    @Test
    public void test_cannot_get_unknown_project() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        get("/api/project/projectId").should().respond(404);
    }

    @Test
    public void test_get_project_with_more_properties() {
        Project project = new Project(
                "projectId",
                "Project ID",
                "A description",
                Path.of("/vault/project"),
                "https://icij.org",
                "Data Team",
                "ICIJ",
                null,
                "*",
                new Date(),
                new Date());
        when(repository.getProjects(any())).thenReturn(List.of(project));
        get("/api/project/projectId").should()
                .respond(200)
                .contain("\"name\":\"projectId\"")
                .contain("\"label\":\"Project ID\"")
                .contain("\"description\":\"A description\"")
                .contain("\"sourceUrl\":\"https://icij.org\"")
                .contain("\"maintainerName\":\"Data Team\"")
                .contain("\"publisherName\":\"ICIJ\"")
                .contain("\"label\":\"Project ID\"");
    }

    @Test
    public void test_get_all_project_in_local_mode() {
        Project foo = new Project("foo");
        Project bar = new Project("bar");
        when(repository.getProjects(any())).thenReturn(asList(foo, bar));
        get("/api/project/").should().respond(200)
                .contain("\"name\":\"foo\"")
                .contain("\"name\":\"bar\"");
    }

    @Test
    public void test_get_only_user_project_in_server_mode() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(new HashMap<>() {{
                put("mode", Mode.SERVER.name());
            }});
            ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);
            Users datashareUsers = get_datashare_users(asList("foo", "biz"));
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", datashareUsers);
            routes.filter(basicAuthFilter).add(projectResource);
        });

        Project foo = new Project("foo");
        Project bar = new Project("bar");
        when(repository.getProjects(any())).thenReturn(List.of(foo));
        when(repository.getProjects()).thenReturn(asList(foo, bar));
        get("/api/project/")
                .withPreemptiveAuthentication("local", "")
                .should()
                    .respond(200)
                    .contain("\"name\":\"foo\"")
                    .not().contain("\"name\":\"bar\"");
    }

    @Test
    public void test_create_project_with_name_and_label() throws IOException {
        String body = "{ \"name\": \"foo-bar\", \"label\": \"Foo Bar\", \"sourcePath\": \"/vault/foo\" }";
        when(indexer.createIndex("foo-bar")).thenReturn(true);
        when(indexer.createIndex("local-datashare")).thenReturn(true);
        when(repository.save((Project) any())).thenReturn(true);
        post("/api/project/", body)
                .should()
                    .respond(201)
                    .contain("\"name\":\"foo-bar\"")
                    .contain("\"label\":\"Foo Bar\"");
    }

    @Test
    public void test_create_project() throws IOException {
        String body = "{ \"name\": \"foo\", \"label\": \"Foo v2\", \"sourcePath\": \"/vault/foo\", \"publisherName\":\"ICIJ\" }";
        when(indexer.createIndex("foo")).thenReturn(true);
        when(repository.getProject("foo")).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);
        post("/api/project/", body).should().respond(201)
                .contain("\"name\":\"foo\"")
                .contain("\"label\":\"Foo v2\"")
                .contain("\"publisherName\":\"ICIJ\"")
                .contain("\"sourcePath\":\"file:///vault/foo\"");

        verify(projectAdminService).addProjectToWideAdminInventories("foo");
    }
    @Test
    public void test_create_project_undoes_the_row_when_the_index_cannot_be_created() throws IOException {
        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/vault/foo\" }";
        // the ES indexer reports a failure as ConfigurationException, a RuntimeException
        when(indexer.createIndex("foo")).thenThrow(new RuntimeException("ES down"));
        when(repository.getProject("foo")).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);

        post("/api/project/", body).should().respond(500);

        verify(repository).deleteAll("foo");
        verify(projectAdminService, never()).addProjectToWideAdminInventories(any());
    }

    @Test
    public void test_cannot_create_project_twice() throws IOException {
        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/vault/foo\" }";
        when(indexer.createIndex("foo")).thenReturn(true);
        when(repository.save((Project) any())).thenReturn(true);
        when(repository.getProject("foo")).thenReturn(null);
        post("/api/project/", body).should().respond(201);
        when(repository.getProject("foo")).thenReturn(new Project("foo"));
        post("/api/project/", body).should().respond(409);
    }

    @Test
    public void test_create_project_without_source_path_defaults_to_data_dir() throws IOException {
        String body = "{ \"name\": \"foo\", \"label\": \"Foo Bar\", \"publisherName\":\"ICIJ\" }";
        when(indexer.createIndex("foo")).thenReturn(true);
        when(repository.getProject("foo")).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);
        post("/api/project/", body).should().respond(201)
                .contain("\"name\":\"foo\"")
                .contain("\"publisherName\":\"ICIJ\"")
                .contain("\"sourcePath\":\"file:///vault\"");
    }

    @Test
    public void test_cannot_create_project_with_source_path_outside_data_dir() {
        String body = "{ \"name\": \"foo\", \"label\": \"Foo Bar\", \"sourcePath\": \"/home/foo\" }";
        when(repository.getProject("foo")).thenReturn(null);
        post("/api/project/", body).should().respond(400);
    }

    @Test
    public void test_can_create_project_with_source_path_using_data_dir() throws IOException {
        String body = "{ \"name\": \"foo\", \"label\": \"Foo Bar\", \"sourcePath\": \"/vault\" }";
        when(indexer.createIndex("foo")).thenReturn(true);
        when(repository.save((Project) any())).thenReturn(true);
        post("/api/project/", body).should().respond(201);
    }

    @Test
    public void test_cannot_create_project_without_name() {
        String body = "{ \"label\": \"Foo Bar\", \"sourcePath\": \"/vault/foo\" }";
        when(repository.getProject("foo")).thenReturn(null);
        post("/api/project/", body).should().respond(400);
    }

    @Test
    public void test_cannot_create_project_with_invalid_name() {
        String body = "{ \"name\": \"foo.entities\", \"label\": \"Foo Bar\", \"sourcePath\": \"/vault/foo\" }";
        when(repository.getProject("foo.entities")).thenReturn(null);
        post("/api/project/", body).should().respond(400);
    }

    @Test
    public void test_cannot_create_project_named_with_a_leading_underscore() {
        // "_all" granted to a user would let them read/close/open every index in the cluster
        String body = "{ \"name\": \"_all\", \"label\": \"Foo Bar\", \"sourcePath\": \"/vault/foo\" }";
        when(repository.getProject("_all")).thenReturn(null);
        post("/api/project/", body).should().respond(400);
    }

    @Test
    public void test_cannot_create_project_whose_name_is_not_a_usable_index_name() {
        // each of these reaches createIndexOnce and fails there, after repository.save has already
        // committed the row: the project is then permanently unreachable through the ES proxy
        when(repository.getProject(any())).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);

        post("/api/project/", "{ \"name\": \"foo,bar\", \"sourcePath\": \"/vault/foo\" }").should().respond(400);
        post("/api/project/", "{ \"name\": \"Foo\", \"sourcePath\": \"/vault/foo\" }").should().respond(400);
        post("/api/project/", "{ \"name\": \"foo bar\", \"sourcePath\": \"/vault/foo\" }").should().respond(400);
        post("/api/project/", "{ \"name\": \"-foo\", \"sourcePath\": \"/vault/foo\" }").should().respond(400);
    }

    @Test
    public void test_cannot_create_project_whose_entities_index_would_exceed_the_name_limit() {
        // 255 chars is a valid index name on its own, but the derived "<name>.entities" is 264 bytes,
        // past elasticsearch's 255-byte limit; Project.NAME_PATTERN caps the name at 64
        when(repository.getProject(any())).thenReturn(null);
        String body = "{ \"name\": \"" + "a".repeat(255) + "\", \"sourcePath\": \"/vault/foo\" }";
        post("/api/project/", body).should().respond(400);
    }

    @Test
    public void test_can_update_an_existing_project_whose_name_predates_the_name_guard() {
        // the guard is create-only: a legacy dotted or underscore-leading row must stay updatable
        Project legacy = new Project("foo.entities", Path.of("/vault/foo"));
        when(repository.getProject("foo.entities")).thenReturn(legacy);
        when(repository.getProjects(any())).thenReturn(List.of(legacy));
        when(repository.save((Project) any())).thenReturn(true);

        String body = "{ \"name\": \"foo.entities\", \"label\": \"Legacy\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/foo.entities", body).should().respond(200);
    }

    @Test
    public void test_cannot_create_project_with_underscore_in_name() {
        // Project.NAME_PATTERN rejects an underscore, so a project created here under one could
        // never be granted, revoked or deleted through the CLI, nor recreated by the admin service
        String body = "{ \"name\": \"my_project\", \"label\": \"Foo Bar\", \"sourcePath\": \"/vault/foo\" }";
        when(repository.getProject("my_project")).thenReturn(null);
        post("/api/project/", body).should().respond(400).contain("name");
    }

    @Test
    public void test_update_project() {
        Project oldFoo = new Project("foo", "Foo", Path.of("/vault/foo"), "", "", "", "", "*.*.*.*", null, null);
        when(repository.getProjects(any())).thenReturn(List.of(oldFoo));
        when(repository.getProject("foo")).thenReturn(oldFoo);
        when(repository.save((Project) any())).thenReturn(true);
        String body = "{ \"name\": \"foo\", \"label\": \"Foo v3\", \"sourcePath\": \"/vault/newFoo/test\"}";
        put("/api/project/foo", body).should().respond(200)
                .contain("\"name\":\"foo\"")
                .contain("\"label\":\"Foo v3\"")
                .contain("\"sourcePath\":\"file:///vault/newFoo/test\"");
    }

    @Test
    public void test_update_project_reports_the_mcp_flag_it_has_stored_when_closed() {
        Project closedFoo = new Project("foo", "Foo", Path.of("/vault/foo"), "", "", "", "", "*.*.*.*", null, null)
                .withMcpReadable(false);
        when(repository.getProject("foo")).thenReturn(closedFoo);
        when(repository.getProjects(any())).thenReturn(List.of(closedFoo));
        when(repository.save((Project) any())).thenReturn(true);

        // the web client sends the whole project back and cannot carry the flag: it must not read as open
        put("/api/project/foo", "{ \"name\": \"foo\", \"label\": \"Foo v5\" }").should().respond(200)
                .contain("\"label\":\"Foo v5\"").contain("\"mcpReadable\":false");
    }

    @Test
    public void test_update_project_reports_the_mcp_flag_it_has_stored_when_open() {
        Project openFoo = new Project("foo", "Foo", Path.of("/vault/foo"), "", "", "", "", "*.*.*.*", null, null)
                .withMcpReadable(true);
        when(repository.getProject("foo")).thenReturn(openFoo);
        when(repository.getProjects(any())).thenReturn(List.of(openFoo));
        when(repository.save((Project) any())).thenReturn(true);

        put("/api/project/foo", "{ \"name\": \"foo\", \"label\": \"Foo v6\" }").should().respond(200)
                .contain("\"mcpReadable\":true");
    }

    @Test
    public void test_update_existing_project_without_source_path_defaults_to_data_dir() {
        Project oldFoo = new Project("foo", "Foo", Path.of("/vault/foo"), "", "", "", "", "*.*.*.*", null, null);
        when(repository.getProjects(any())).thenReturn(List.of(oldFoo));
        when(repository.getProject("foo")).thenReturn(oldFoo);
        when(repository.save((Project) any())).thenReturn(true);
        String body = "{ \"name\": \"foo\", \"label\": \"Foo v4\" }";
        put("/api/project/foo", body).should().respond(200)
                .contain("\"label\":\"Foo v4\"")
                .contain("\"sourcePath\":\"file:///vault\"");
    }

    @Test
    public void test_put_creates_project_when_it_does_not_exist() throws IOException {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo")).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);
        when(indexer.createIndex("foo")).thenReturn(true);

        String body = "{ \"name\": \"foo\", \"label\": \"Foo\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/foo", body).should().respond(201)
                .contain("\"name\":\"foo\"")
                .contain("\"label\":\"Foo\"")
                .contain("\"sourcePath\":\"file:///vault/foo\"");

        verify(projectAdminService).addProjectToWideAdminInventories("foo");
    }

    @Test
    public void test_put_creates_project_without_source_path_defaults_to_data_dir() throws IOException {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo")).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);
        when(indexer.createIndex("foo")).thenReturn(true);

        String body = "{ \"name\": \"foo\", \"label\": \"Foo\" }";
        put("/api/project/foo", body).should().respond(201)
                .contain("\"name\":\"foo\"")
                .contain("\"sourcePath\":\"file:///vault\"");
    }

    @Test
    public void test_put_create_returns_400_when_source_path_outside_data_dir() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo")).thenReturn(null);

        String body = "{ \"name\": \"foo\", \"label\": \"Foo\", \"sourcePath\": \"/etc/passwd\"}";
        put("/api/project/foo", body).should().respond(400).contain("sourcePath");
    }

    @Test
    public void test_put_create_returns_400_when_name_empty() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo")).thenReturn(null);

        String body = "{ \"name\": \"\", \"label\": \"Foo\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/foo", body).should().respond(400).contain("name");
    }

    @Test
    public void test_put_create_returns_400_when_name_invalid() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo.entities")).thenReturn(null);

        String body = "{ \"name\": \"foo.entities\", \"label\": \"Foo\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/foo.entities", body).should().respond(400);
    }

    @Test
    public void test_put_create_returns_400_for_an_underscore() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("my_project")).thenReturn(null);

        String body = "{ \"name\": \"my_project\", \"label\": \"Foo\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/my_project", body).should().respond(400).contain("name");
    }

    @Test
    public void test_put_create_returns_400_for_a_leading_underscore() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("_all")).thenReturn(null);

        String body = "{ \"name\": \"_all\", \"label\": \"Foo\", \"sourcePath\": \"/vault/foo\"}";
        put("/api/project/_all", body).should().respond(400);
    }

    @Test
    public void test_put_returns_404_when_body_id_does_not_match_path_id() {
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject("foo")).thenReturn(null);

        // path id is "foo", body id is "bar"
        String body = "{ \"name\": \"bar\", \"label\": \"Bar\", \"sourcePath\": \"/vault/bar\"}";
        put("/api/project/foo", body).should().respond(404).contain("mismatch");
    }

    @Before
    public void setUp() throws IOException {
        initMocks(this);
        authorizer = new Authorizer(adapter);

        when(jooqRepository.getProjects()).thenReturn(new ArrayList<>());
        configure(routes -> {
            propertiesProvider = new PropertiesProvider(new HashMap<>() {{
                put("dataDir", "/vault");
                put("mode", "LOCAL");
            }});

            ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);
            routes.filter(new LocalUserFilter(propertiesProvider, jooqRepository)).add(projectResource);
        });
    }

    @Mock
    Users users;

    public User mockUser(String userId, String projectId, Role role) {
        Domain domain = Domain.DEFAULT;
        DatashareUser user = new DatashareUser(localUser(userId, List.of(projectId)));
        authorizer.addRoleForUserInProject(user, role, domain, project(projectId));
        user.addProject(projectId);
        when(jooqRepository.getProject(projectId)).thenReturn(project(projectId));
        when(users.find(user.id)).thenReturn(user);
        return user;
    }

    @Test
    public void test_update_project_in_server_mode_by_admin() {
        String projectId = "foo";
        //setup SERVER properties
        PropertiesProvider propertiesProvider = new PropertiesProvider(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("dataDir", "/my-dir");
        }});

        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);
        // add policies
        User john = mockUser("john", projectId, Role.PROJECT_ADMIN);
        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(john));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });

        Project foo = new Project(projectId, Path.of("/my-dir/foo"));
        when(repository.getProjects(any())).thenReturn(List.of(foo));

        when(repository.getProject(projectId)).thenReturn(foo);
        when(repository.save((Project) any())).thenReturn(true);
        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/my-dir/foo/test\", \"label\": \"Foo Hello\"}";
        put("/api/project/foo", body).withPreemptiveAuthentication("john", "pass").should().respond(200).contain("\"name\":\"foo\"")
                .contain("\"label\":\"Foo Hello\"")
                .contain("\"sourcePath\":\"file:///my-dir/foo/test\"");
    }

    @Test
    public void test_cannot_update_project_in_server_mode_by_non_admin() {
        String projectId = "foo";
        PropertiesProvider propertiesProvider =new PropertiesProvider(Collections.singletonMap("mode", Mode.SERVER.name()));
        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);

        User elios = mockUser("elios", projectId, Role.PROJECT_MEMBER);

        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(elios));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });
        when(repository.getProject(projectId)).thenReturn(new Project(projectId));
        when(repository.save((Project) any())).thenReturn(true);
        String body = "{ \"name\": \"foo\" }";
        put("/api/project/foo", body).withPreemptiveAuthentication("elios", "pass").should().respond(403);
    }

    @Test
    public void test_put_create_in_server_mode_by_instance_admin() throws IOException {
        String projectId = "foo";
        PropertiesProvider propertiesProvider = new PropertiesProvider(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("dataDir", "/my-dir");
        }});

        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);

        DatashareUser jane = new DatashareUser(localUser("jane"));
        authorizer.addRoleForUserInInstance(jane, Role.INSTANCE_ADMIN);
        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(jane));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });

        when(repository.getProjects(any())).thenReturn(new ArrayList<>());
        when(repository.getProject(projectId)).thenReturn(null);
        when(repository.save((Project) any())).thenReturn(true);
        when(indexer.createIndex(projectId)).thenReturn(true);

        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/my-dir/foo\", \"label\": \"Foo\"}";
        put("/api/project/foo", body).withPreemptiveAuthentication("jane", "pass").should().respond(201)
                .contain("\"name\":\"foo\"");
    }

    @Test
    public void test_put_create_in_server_mode_forbidden_for_project_admin_of_other_project() {
        PropertiesProvider propertiesProvider = new PropertiesProvider(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("dataDir", "/my-dir");
        }});
        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);

        // grant PROJECT_ADMIN on "bar", then PUT to "foo" (which does not exist)
        User john = mockUser("john", "bar", Role.PROJECT_ADMIN);
        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(john));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });

        when(repository.getProject("foo")).thenReturn(null);

        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/my-dir/foo\"}";
        put("/api/project/foo", body).withPreemptiveAuthentication("john", "pass").should().respond(403);
    }

    @Test
    public void test_put_update_still_requires_user_access() {
        PropertiesProvider propertiesProvider = new PropertiesProvider(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("dataDir", "/my-dir");
        }});
        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);

        // jane is INSTANCE_ADMIN so policy check passes, but getUserProject must still gate the update branch
        DatashareUser jane = new DatashareUser(localUser("jane"));
        authorizer.addRoleForUserInInstance(jane, Role.INSTANCE_ADMIN);
        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(jane));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });

        // project EXISTS in repo, but jane does NOT have it in her project list
        Project existingFoo = new Project("foo", Path.of("/my-dir/foo"));
        when(repository.getProject("foo")).thenReturn(existingFoo);
        when(repository.getProjects(any())).thenReturn(new ArrayList<>()); // jane sees no projects
        when(repository.save((Project) any())).thenReturn(true);

        String body = "{ \"name\": \"foo\", \"sourcePath\": \"/my-dir/foo\"}";
        put("/api/project/foo", body).withPreemptiveAuthentication("jane", "pass").should().respond(404).contain("Project not found");
    }

    private void configureServerModeAs(User user) {
        PropertiesProvider serverMode = new PropertiesProvider(new HashMap<>() {{
            put("mode", Mode.SERVER.name());
            put("dataDir", "/my-dir");
        }});
        ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, serverMode, projectAdminService);
        PolicyAnnotation policyAnnotation = new PolicyAnnotation(authorizer);

        configure(routes -> {
            BasicAuthFilter basicAuthFilter = new BasicAuthFilter("/", "icij", DatashareUser.singleUser(user));
            routes.filter(basicAuthFilter).registerAroundAnnotation(Policy.class, policyAnnotation).add(projectResource);
        });
    }

    @Test
    public void test_patch_mcp_opens_the_project_for_its_project_admin() {
        configureServerModeAs(mockUser("john", "foo", Role.PROJECT_ADMIN));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));
        when(repository.setProjectMcpReadable("foo", true)).thenReturn(true);

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").withPreemptiveAuthentication("john", "pass")
                .should().respond(200).contain("\"name\":\"foo\"").contain("\"mcpReadable\":true");

        verify(repository).setProjectMcpReadable("foo", true);
    }

    @Test
    public void test_patch_mcp_closes_the_project_and_answers_with_the_new_state() {
        configureServerModeAs(mockUser("john", "foo", Role.PROJECT_ADMIN));
        // the project read before the change is still open: the answer must show the state just written
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo").withMcpReadable(true)));
        when(repository.setProjectMcpReadable("foo", false)).thenReturn(true);

        patch("/api/project/foo/mcp", "{\"mcpReadable\": false}").withPreemptiveAuthentication("john", "pass")
                .should().respond(200).contain("\"mcpReadable\":false");

        verify(repository).setProjectMcpReadable("foo", false);
    }

    @Test
    public void test_patch_mcp_is_forbidden_below_project_admin() {
        configureServerModeAs(mockUser("elios", "foo", Role.PROJECT_EDITOR));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").withPreemptiveAuthentication("elios", "pass")
                .should().respond(403);

        verify(repository, never()).setProjectMcpReadable(any(), anyBoolean());
    }

    @Test
    public void test_patch_mcp_is_forbidden_for_the_project_admin_of_another_project() {
        configureServerModeAs(mockUser("john", "bar", Role.PROJECT_ADMIN));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").withPreemptiveAuthentication("john", "pass")
                .should().respond(403);

        verify(repository, never()).setProjectMcpReadable(any(), anyBoolean());
    }

    @Test
    public void test_patch_mcp_still_requires_user_access_to_the_project() {
        // jane is INSTANCE_ADMIN so the policy passes, but she is not granted foo
        DatashareUser jane = new DatashareUser(localUser("jane"));
        authorizer.addRoleForUserInInstance(jane, Role.INSTANCE_ADMIN);
        configureServerModeAs(jane);
        when(repository.getProjects(any())).thenReturn(new ArrayList<>());

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").withPreemptiveAuthentication("jane", "pass")
                .should().respond(404);

        verify(repository, never()).setProjectMcpReadable(any(), anyBoolean());
    }

    @Test
    public void test_patch_mcp_returns_404_when_the_project_row_is_gone_by_the_time_of_the_write() {
        configureServerModeAs(mockUser("john", "foo", Role.PROJECT_ADMIN));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));
        when(repository.setProjectMcpReadable("foo", true)).thenReturn(false);

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").withPreemptiveAuthentication("john", "pass")
                .should().respond(404);

        // without the write attempt, the 404 would only be the missing route
        verify(repository).setProjectMcpReadable("foo", true);
    }

    @Test
    public void test_patch_mcp_returns_400_when_the_flag_is_missing() {
        configureServerModeAs(mockUser("john", "foo", Role.PROJECT_ADMIN));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));

        patch("/api/project/foo/mcp", "{}").withPreemptiveAuthentication("john", "pass")
                .should().respond(400).contain("mcpReadable");

        verify(repository, never()).setProjectMcpReadable(any(), anyBoolean());
    }

    @Test
    public void test_patch_mcp_returns_400_when_the_body_is_not_json() {
        configureServerModeAs(mockUser("john", "foo", Role.PROJECT_ADMIN));
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));

        patch("/api/project/foo/mcp", "not json").withPreemptiveAuthentication("john", "pass")
                .should().respond(400);

        verify(repository, never()).setProjectMcpReadable(any(), anyBoolean());
    }

    @Test
    public void test_patch_mcp_in_local_mode_needs_no_policy() {
        when(repository.getProjects(any())).thenReturn(List.of(new Project("foo")));
        when(repository.setProjectMcpReadable("foo", true)).thenReturn(true);

        patch("/api/project/foo/mcp", "{\"mcpReadable\": true}").should().respond(200).contain("\"mcpReadable\":true");
    }

    @Test
    public void test_options_on_the_mcp_route_announces_patch_for_the_browser_preflight() {
        options("/api/project/foo/mcp").should().respond(200).haveHeader("Access-Control-Allow-Methods", "OPTIONS, PATCH");
    }

    @Test
    public void test_is_allowed() {
        Project project = new Project("local-datashare", "127.0.0.1");
        when(repository.getProject("local-datashare")).thenReturn(project);
        get("/api/project/isDownloadAllowed/local-datashare").should().respond(200);
    }

    @Test
    public void test_unknown_is_allowed() {
        get("/api/project/isDownloadAllowed/projectId").should().respond(200);
    }

    @Test
    public void test_is_not_allowed() {
        when(repository.getProject("local-datashare")).thenReturn(new Project("local-datashare", "127.0.0.2"));
        get("/api/project/isDownloadAllowed/local-datashare").should().respond(403);
    }

    @Test
    public void test_delete_project() throws Exception {
        Project foo = new Project("local-datashare");
        when(repository.getProjects(any())).thenReturn(List.of(foo));
        when(projectAdminService.deleteIfExists(eq("local-datashare"), any(ProjectDeleteOptions.class)))
                .thenReturn(fullyDeleted("local-datashare"));
        delete("/api/project/local-datashare").should().respond(204);
        delete("/api/project/local-datashare").should().respond(204);
    }

    @Test
    public void test_project_delete_routes_through_the_admin_service() throws Exception {
        // the resource must not run its own cascade: the service one also clears
        // casbin rows and inventories (see #2441)
        Project foo = new Project("to-delete");
        when(repository.getProjects(any())).thenReturn(List.of(foo));
        when(projectAdminService.deleteIfExists(eq("to-delete"), any(ProjectDeleteOptions.class)))
                .thenReturn(fullyDeleted("to-delete"));

        delete("/api/project/to-delete").should().respond(204);

        verify(projectAdminService).deleteIfExists(eq("to-delete"), eq(new ProjectDeleteOptions(false)));
    }

    @Test
    public void test_project_delete_reports_a_failed_cascade_step() throws Exception {
        // answering 204 while the grants, the row or the index survive shows the project as deleted
        // in the UI when it is not
        Project foo = new Project("to-delete");
        when(repository.getProjects(any())).thenReturn(List.of(foo));
        when(projectAdminService.deleteIfExists(eq("to-delete"), any(ProjectDeleteOptions.class)))
                .thenReturn(new ProjectDeleted("to-delete", true, true, false, true, true, true, true, true, false));

        delete("/api/project/to-delete").should().respond(500);
    }

    @Test
    public void test_project_delete_answers_400_on_a_name_no_project_can_have() throws Exception {
        Project legacy = new Project("Legacy_Name");
        when(repository.getProjects(any())).thenReturn(List.of(legacy));
        when(projectAdminService.deleteIfExists(eq("Legacy_Name"), any(ProjectDeleteOptions.class))).thenAnswer(
                invocation -> {
                    throw new ValidationException("name", "project name must match " + Project.NAME_REGEX);
                });

        delete("/api/project/Legacy_Name").should().respond(400);
    }

    @Test
    public void test_project_delete_reports_a_failed_task_step() throws Exception {
        // the CLI warns on this one, so answering 204 would make the two surfaces disagree about
        // what "deleted" means
        Project foo = new Project("to-delete");
        when(repository.getProjects(any())).thenReturn(List.of(foo));
        when(projectAdminService.deleteIfExists(eq("to-delete"), any(ProjectDeleteOptions.class)))
                .thenReturn(new ProjectDeleted("to-delete", true, true, true, true, true, true, true, false, false));

        delete("/api/project/to-delete").should().respond(500);
    }

    private static ProjectDeleted fullyDeleted(String name) {
        return new ProjectDeleted(name, true, true, true, true, true, true, true, true, false);
    }

    @Test
    public void test_delete_project_with_unauthorized_user() {
        configure(routes -> {
            PropertiesProvider propertiesProvider = new PropertiesProvider(Collections.singletonMap("mode", Mode.SERVER.name()));
            routes.filter(new YesBasicAuthFilter(propertiesProvider, null))
                    .add(new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService));
        });
        when(repository.deleteAll("hacker-datashare")).thenReturn(true);
        when(repository.deleteAll("projectId")).thenReturn(true);
        delete("/api/project/hacker-datashare").withPreemptiveAuthentication("hacker", "pass").should().respond(403);
        delete("/api/project/projectId").should().respond(401);
    }

    @Test
    public void test_delete_all_projects() throws Exception{
        Project foo = new Project("foo");
        Project bar = new Project("bar");
        Task<?> task = new Task<>("name", User.local(), new HashMap<>());
        when(repository.getProjects(any())).thenReturn(asList(foo, bar));
        when(projectAdminService.deleteIfExists(eq("foo"), any(ProjectDeleteOptions.class)))
                .thenReturn(fullyDeleted("foo"));
        when(projectAdminService.deleteIfExists(eq("bar"), any(ProjectDeleteOptions.class)))
                .thenReturn(fullyDeleted("bar"));
        when(taskManager.clearDoneTasks()).thenReturn(List.of(task)).thenReturn(List.of());
        delete("/api/project/").should().respond(204);
    }

    @Test
    public void test_scoped_user_cannot_delete_all_projects() throws Exception {
        configure(routes -> {
            ProjectResource projectResource = new ProjectResource(repository, indexer, taskManager, propertiesProvider, projectAdminService);
            routes.filter((uri, context, next) -> {
                Map<String, Object> groups = Map.of("datashare", List.of("p1", "p2"));
                DatashareUser cecile = new DatashareUser(Map.of("uid", "cecile", "groups_by_applications", groups));
                context.setCurrentUser(new ScopedUser(cecile, List.of("z")));
                return next.get();
            }).add(projectResource);
        });
        when(repository.getProjects(any())).thenReturn(List.of());

        delete("/api/project/").should().respond(403).contain("{\"error\":\"insufficient role\"}");

        verify(taskManager, never()).stopTasks(any(User.class));
        verify(taskManager, never()).clearDoneTasks();
    }

    @Test
    public void test_delete_all_projects_fails_when_interrupted_while_waiting_for_tasks() throws Exception {
        when(repository.getProjects(any())).thenReturn(List.of());
        when(taskManager.awaitTermination(anyInt(), any())).thenThrow(new InterruptedException());

        delete("/api/project/").should().respond(500);

        verify(taskManager, never()).clearDoneTasks();
    }

    @Test
    public void test_delete_all_projects_reports_a_failed_cascade_step() throws Exception {
        Project foo = new Project("foo");
        Project bar = new Project("bar");
        when(repository.getProjects(any())).thenReturn(asList(foo, bar));
        when(projectAdminService.deleteIfExists(eq("foo"), any(ProjectDeleteOptions.class)))
                .thenReturn(new ProjectDeleted("foo", true, true, false, true, true, true, true, true, false));
        when(projectAdminService.deleteIfExists(eq("bar"), any(ProjectDeleteOptions.class)))
                .thenReturn(fullyDeleted("bar"));

        delete("/api/project/").should().respond(500);

        // the failing project must not stop the others from being attempted
        verify(projectAdminService).deleteIfExists(eq("bar"), any(ProjectDeleteOptions.class));
    }

    @Test
    public void test_delete_project_not_existing_on_user_returns_401() {
        when(repository.getProjects(any())).thenReturn(List.of());
        delete("/api/project/unknown-project").should().respond(401);
    }
}
