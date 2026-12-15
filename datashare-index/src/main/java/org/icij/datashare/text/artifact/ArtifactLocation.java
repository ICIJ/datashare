package org.icij.datashare.text.artifact;

import java.nio.file.Path;
import java.util.Optional;
import org.icij.datashare.text.indexing.elasticsearch.ArtifactPath;

public final class ArtifactLocation {
    private static final ArtifactLocation NONE = new ArtifactLocation(null);
    private final Path artifactDir;

    private ArtifactLocation(Path dir) {
        this.artifactDir = dir;
    }

    public static ArtifactLocation of(Path dir) {
        return new ArtifactLocation(dir);
    }

    public static ArtifactLocation none() {
        return NONE;
    }

    public Optional<Path> dir() {
        return Optional.ofNullable(artifactDir);
    }

    public Path requireDir() {
        return dir().orElseThrow(() -> new IllegalArgumentException("no artifactDir is configured"));
    }

    public Path projectRoot(String project) {
        return ArtifactPath.projectRoot(requireDir(), project);
    }
}
