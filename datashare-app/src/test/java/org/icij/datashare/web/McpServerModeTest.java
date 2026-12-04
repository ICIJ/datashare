package org.icij.datashare.web;

import org.icij.datashare.cli.DatashareCli;
import org.icij.datashare.mode.CommonMode;
import org.icij.datashare.session.UsersInDb;
import org.icij.datashare.user.ApiKeyRepository;
import org.icij.datashare.user.DatashareApiKey;
import org.icij.datashare.user.User;
import org.icij.datashare.Repository;
import org.icij.datashare.text.Project;
import org.icij.datashare.web.testhelpers.AbstractProdWebServerTest;
import org.junit.Before;
import org.junit.Test;

import javax.crypto.SecretKey;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.icij.datashare.user.User.localUser;

import static java.lang.String.format;

public class McpServerModeTest extends AbstractProdWebServerTest {
    private static final String LIST_PROJECTS = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                                + "\"params\":{\"name\":\"list_projects\"}}";
    private String apiKey;
    private CommonMode mode;

    @Before
    public void setUp() throws Exception {
        Path datashareHome = Files.createTempDirectory("datashare-");
        String[] args = {
                "--mode=SERVER",
                format("--dataSourceUrl=jdbc:sqlite:file:%s/db.db", datashareHome),
                format("--pluginsDir=%s", datashareHome),
                format("--extensionsDir=%s", datashareHome)
        };
        mode = CommonMode.create(new DatashareCli().parseArguments(args).properties);
        User alice = localUser("alice", "secret");
        mode.get(UsersInDb.class).save(alice);
        SecretKey secretKey = DatashareApiKey.generateSecretKey();
        mode.get(ApiKeyRepository.class).save(new DatashareApiKey(secretKey, alice));
        apiKey = DatashareApiKey.getBase64Encoded(secretKey);
        configure(mode.createWebConfiguration());
        waitForDatashare();
    }

    @Test
    public void test_post_with_api_key_only_is_not_blocked_by_csrf() {
        post("/api/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
                .withHeader("Authorization", "Bearer " + apiKey)
                .should().respond(200)
                .contain("\"jsonrpc\":\"2.0\"")
                .contain("\"id\":1")
                .contain("\"protocolVersion\"")
                .contain("\"name\":\"datashare\"")
                .contain("\"tools\"");
    }

    // Both calls are made by the same user with the same key: only the route differs, and so what the user reaches.
    @Test
    public void test_a_project_is_closed_to_the_mcp_until_it_is_opened_and_is_never_closed_to_the_web() {
        Repository repository = mode.get(Repository.class);
        repository.save(new Project("secret"));

        get("/api/project/").withHeader("Authorization", "Bearer " + apiKey).should().respond(200)
                            .contain("\"name\":\"secret\"");
        post("/api/mcp", LIST_PROJECTS).withHeader("Authorization", "Bearer " + apiKey).should().respond(200)
                                      .contain("\"text\":\"[]\"");

        repository.setProjectMcpReadable("secret", true);

        post("/api/mcp", LIST_PROJECTS).withHeader("Authorization", "Bearer " + apiKey).should().respond(200)
                                      .contain("secret");
    }

    @Test
    public void test_post_without_credentials_is_unauthorized() {
        post("/api/mcp", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}")
                .should().respond(401);
    }
}
