package org.icij.datashare.project;

/**
 * Exception to throw when the project doesn't exist or is not readable through this channel
 */
public class ProjectNotReadable extends RuntimeException {
    public final String projectId;
    public final ProjectAccessChannel channel;

    public ProjectNotReadable(String projectId, ProjectAccessChannel channel) {
        super("project \"%s\" is not readable through %s".formatted(projectId, channel));
        this.projectId = projectId;
        this.channel = channel;
    }
}
