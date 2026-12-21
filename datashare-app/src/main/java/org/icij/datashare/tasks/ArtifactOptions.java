package org.icij.datashare.tasks;

import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import static java.util.Optional.ofNullable;
import org.icij.datashare.text.artifact.ArtifactType;
import static org.icij.datashare.cli.DatashareCliOptions.DEFAULT_DEFAULT_PROJECT;

/** Shared artifact-stage configuration for the INDEX and ARTIFACT stages, so the two stages resolve
 *  the project and the force flag the same way and cannot drift. The artifact directory is not here: it
 *  is the process's, see {@code ArtifactPath}. */
@JsonIgnoreProperties(ignoreUnknown = true) // payloads of in-flight tasks still carry the retired artifactDir
public record ArtifactOptions(String projectName, String defaultProject, boolean force, List<ArtifactType> artifacts, int parallelism) {
    public ArtifactOptions(String projectName, String defaultProject, boolean force, List<ArtifactType> artifacts,
                           int parallelism) {
        this.projectName = ofNullable(projectName).orElse(ofNullable(defaultProject).orElse(DEFAULT_DEFAULT_PROJECT));
        this.defaultProject = defaultProject;
        this.force = force;
        this.artifacts = artifacts;
        this.parallelism = parallelism == 0 ? 1 : parallelism;
    }

    @JsonCreator
    public ArtifactOptions(@JsonProperty("projectName") String projectName,
                           @JsonProperty("defaultProject") String defaultProject, @JsonProperty("force") boolean force,
                           @JsonProperty("artifacts") Object artifacts, @JsonProperty("parallelism") int parallelism) {
        this(projectName, defaultProject, force, parseArtifacts(artifacts), parallelism);
    }

    /** Accepts both forms the record meets: the --artifacts string from the properties, and the list of
     *  types the record itself serializes to (what Temporal hands back to the activity). */
    private static List<ArtifactType> parseArtifacts(Object artifacts) {
        if (artifacts instanceof Collection<?> types)
            return types.stream().map(type -> ArtifactType.fromToken(type.toString())).toList();
        if (artifacts == null || artifacts.toString().isBlank())
            return List.of();
        if ("true".equals(artifacts.toString()))
            return List.of(ArtifactType.values());
        return Arrays.stream(artifacts.toString().split(",")).filter(token -> !token.isBlank())
                     .map(ArtifactType::fromToken).toList();
    }
}
