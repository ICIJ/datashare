package org.icij.datashare.project;

import org.icij.datashare.text.Project;

/**
 * Enum to differenciate the channels through which a project is accessed
 */
public enum ProjectAccessChannel {
    WEB, MCP;

    /**
     * @return whether a project can be accessed through this channel or not
     * @param project
     */
    boolean canAccess(Project project) {
        return switch (this) {
            case WEB -> true;
            case MCP -> project.mcpReadable;
        };
    }
}
