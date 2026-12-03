package org.icij.datashare.text;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Date;
import java.util.Objects;
import java.util.regex.Pattern;
import static com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING;
import static com.fasterxml.jackson.annotation.JsonCreator.Mode.PROPERTIES;
import static com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY;

public class Project extends ProjectProxy {
    private static final long serialVersionUID = 2568979856231459L;
    public static final String NAME_REGEX = "^[a-z0-9][a-z0-9-]{1,63}$";
    public static final String ALLOW_FROM_MASK_REGEX = "^[\\d*]{1,3}(\\.[\\d*]{1,3}){3}$";
    public static final Pattern NAME_PATTERN = Pattern.compile(NAME_REGEX);
    public static final Pattern ALLOW_FROM_MASK_PATTERN = Pattern.compile(ALLOW_FROM_MASK_REGEX);
    /** Suffix of an index derived from a project: "myproject.entities" is granted to whoever is granted "myproject". */
    public static final String ENTITIES_INDEX_SUFFIX = ".entities";

    public static String entitiesIndex(String projectId) {
        return Objects.requireNonNull(projectId, "projectId") + ENTITIES_INDEX_SUFFIX;
    }

    public final Path sourcePath;
    @JsonIgnore
    public final String allowFromMask;
    @JsonIgnore
    private final Pattern pattern;
    public final String label;
    public final String description;
    public final String publisherName;
    public final String maintainerName;
    public final String logoUrl;
    public final String sourceUrl;
    public final Date creationDate;
    public final Date updateDate;
    /**
     * Whether the MCP endpoint may reach this project: closed until a project admin opens it. Read-only for
     * Jackson, because the web client sends whole projects back on PUT and must not be able to flip it.
     */
    @JsonProperty(access = READ_ONLY)
    public final boolean mcpReadable;

    @JsonCreator(mode = DELEGATING)
    public Project(String name) {
        this(name, Paths.get("/vault").resolve(name), "*.*.*.*");
    }

    @JsonCreator(mode = PROPERTIES)
    public Project(@JsonProperty("name") String name, @JsonProperty("sourcePath") Path sourcePath) {
        this(name, sourcePath, "*.*.*.*");
    }

    public Project(String name, Path sourcePath, String allowFromMask) {
        this(name, name, null, sourcePath, null, null, null, null, allowFromMask, null, null);
    }

    public Project(String name, String label, Path sourcePath, String sourceUrl, String maintainerName,
                   String publisherName, String logoUrl, String allowFromMask, Date creationDate, Date updateDate) {
        this(name, label, null, sourcePath, sourceUrl, maintainerName, publisherName, logoUrl, allowFromMask,
             creationDate, updateDate);
    }

    public Project(String name, String label, String description, Path sourcePath, String sourceUrl,
                   String maintainerName, String publisherName, String logoUrl, String allowFromMask, Date creationDate,
                   Date updateDate) {
        this(name, label, description, sourcePath, sourceUrl, maintainerName, publisherName, logoUrl, allowFromMask,
             creationDate, updateDate, false);
    }

    private Project(String name, String label, String description, Path sourcePath, String sourceUrl,
                    String maintainerName, String publisherName, String logoUrl, String allowFromMask,
                    Date creationDate, Date updateDate, boolean mcpReadable) {
        super(name);
        this.mcpReadable = mcpReadable;
        this.label = label;
        this.description = description;
        this.sourcePath = sourcePath;
        this.sourceUrl = sourceUrl;
        this.maintainerName = maintainerName;
        this.publisherName = publisherName;
        this.logoUrl = logoUrl;
        this.allowFromMask = allowFromMask;
        this.creationDate = creationDate;
        this.updateDate = updateDate;
        this.pattern = Pattern.compile(allowFromMask.replace(".", "\\.").replace("*", "\\d{1,3}"));
    }

    public Project(String name, String allowFromMask) {
        this(name, Paths.get("/vault").resolve(name), allowFromMask);
    }

    public Project withMcpReadable(boolean mcpReadable) {
        return new Project(name, label, description, sourcePath, sourceUrl, maintainerName, publisherName, logoUrl,
                           allowFromMask, creationDate, updateDate, mcpReadable);
    }

    public boolean isAllowed(final InetSocketAddress socketAddress) {
        return pattern.matcher(socketAddress.getAddress().getHostAddress()).matches();
    }

    public static boolean isAllowed(Project project, InetSocketAddress socketAddress) {
        return project == null || project.isAllowed(socketAddress);
    }

    public String getName() {
        return name;
    }

    public String getLabel() {
        return label;
    }

    public String getDescription() {
        return description;
    }

    public String getMaintainerName() {
        return maintainerName;
    }

    public String getAllowFromMask() {
        return allowFromMask;
    }

    public String getLogoUrl() {
        return logoUrl;
    }

    public String getSourceUrl() {
        return sourceUrl;
    }

    public Path getSourcePath() {
        return sourcePath;
    }

    public String getPublisherName() {
        return publisherName;
    }

    public static Project project(final String projectName) {
        return new Project(projectName);
    }

    @Override
    public String toString() {
        return "Project{name='" + name + '\'' + '}';
    }
}
