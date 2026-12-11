package org.icij.datashare.project;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import org.icij.datashare.Repository;
import org.icij.datashare.session.DatashareUser;
import org.icij.datashare.text.Project;
import java.util.List;
import static org.icij.datashare.text.Project.ENTITIES_INDEX_SUFFIX;

/**
 * Service to access projects which takes into account the Channel
 */
@Singleton
public class ProjectAccessService {
    private final Repository repository;

    @Inject
    public ProjectAccessService(Repository repository) {
        this.repository = repository;
    }

    /**
     * Returns all the projects the user can access through this channel
     * @param user
     * @param channel
     * @return
     */
    public List<Project> readableProjects(DatashareUser user, ProjectAccessChannel channel) {
        return repository.getProjects(user.getProjectNames()).stream().filter(channel::canAccess).toList();
    }

    /**
     * Returns the project whose id is {@code projectId} for {@code user} accessed through the given {@code channel}.
     * @param projectId can be a derived form containing {@link Project#ENTITIES_INDEX_SUFFIX}
     * @throws ProjectNotReadable when {@code projectId} is not readable by inexistence or by inaccessibility
     */
    public Project getReadableProject(DatashareUser user, String projectId, ProjectAccessChannel channel) {
        String owningProjectId = owningProjectId(projectId);
        return readableProjects(user, channel).stream().filter(project -> project.getId().equals(owningProjectId))
                                              .findFirst()
                                              .orElseThrow(() -> new ProjectNotReadable(projectId, channel));
    }

    // "foo.entities" is granted to whoever is granted "foo": it must follow the rights of its project, not escape them
    private static String owningProjectId(String indexName) {
        if (!indexName.endsWith(ENTITIES_INDEX_SUFFIX)) {
            return indexName;
        }
        return indexName.substring(0, indexName.length() - ENTITIES_INDEX_SUFFIX.length());
    }
}
