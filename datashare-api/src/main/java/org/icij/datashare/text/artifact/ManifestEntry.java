package org.icij.datashare.text.artifact;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/** One artifact type's entry in a document's manifest.json. Single-file types use
 *  contentType/filename; paginated types use a Pages.
 *  <p>
 *  {@code fingerprint} was written {@code taskInput} before the rename. Both are read, and only
 *  {@code fingerprint} is written. {@code legacy} says the entry was read in the old shape, so a writer that
 *  keeps it can rewrite it in the current one; it is never serialized. */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record ManifestEntry(ManifestEntryStatus status, Map<String, Object> fingerprint, Pages pages, String contentType,
                            String filename, Double confidence, String label, String taskId,
                            @JsonIgnore boolean legacy) {
    static final String LEGACY_FINGERPRINT_KEY = "taskInput";

    public ManifestEntry(ManifestEntryStatus status, Map<String, Object> fingerprint, Pages pages, String contentType,
                         String filename, Double confidence, String label, String taskId) {
        this(status, fingerprint, pages, contentType, filename, confidence, label, taskId, false);
    }

    /** Reads both shapes. When both keys are present, {@code fingerprint} wins: it is the one a current writer
     *  produced. */
    @JsonCreator
    static ManifestEntry fromJson(@JsonProperty("status") ManifestEntryStatus status,
                                  @JsonProperty("fingerprint") Map<String, Object> fingerprint,
                                  @JsonProperty(LEGACY_FINGERPRINT_KEY) Map<String, Object> taskInput,
                                  @JsonProperty("pages") Pages pages, @JsonProperty("contentType") String contentType,
                                  @JsonProperty("filename") String filename,
                                  @JsonProperty("confidence") Double confidence, @JsonProperty("label") String label,
                                  @JsonProperty("taskId") String taskId) {
        boolean legacy = fingerprint == null && taskInput != null;
        return new ManifestEntry(status, legacy ? taskInput : fingerprint, pages, contentType, filename, confidence,
                                 label, taskId, legacy);
    }

    public static ManifestEntry singleFile(Map<String, Object> fingerprint, String contentType, String filename) {
        return new ManifestEntry(null, fingerprint, null, contentType, filename, null, null, null);
    }

    /** A payload split into one file per page (see {@link FilesystemPagination}). */
    public static ManifestEntry paginated(Map<String, Object> fingerprint, int total) {
        return new ManifestEntry(null, fingerprint, new Pages(total, new FilesystemPagination()), null, null, null, null,
                                 null);
    }

    /** A single content file split by half-open byte ranges, one per page. `total` is derived from the
     *  offsets themselves, so a producer cannot record a count that disagrees with the ranges it wrote. */
    public static ManifestEntry paginated(Map<String, Object> fingerprint, List<long[]> ranges) {
        return new ManifestEntry(null, fingerprint, new Pages(ranges.size(), new ByteRangePagination(ranges)), null, null,
                                 null, null, null);
    }

    /** A node that was processed but has no payload to serve from its own dir (e.g. a root
     *  document whose source is the on-disk original). Recorded so it is not reprocessed. */
    public static ManifestEntry empty(Map<String, Object> fingerprint) {
        return new ManifestEntry(ManifestEntryStatus.EMPTY, fingerprint, null, null, null, null, null, null);
    }

    public ManifestEntry withStatus(ManifestEntryStatus status) {
        return new ManifestEntry(status, fingerprint, pages, contentType, filename, confidence, label, taskId, legacy);
    }

    /** Stamps the id of the task that produced this entry, so an artifact can be traced back to its run.
     *  Not part of {@link #isCurrentFor}: keying skip-if-current on it would regenerate the whole corpus
     *  on every run, since every run has a new task id. */
    public ManifestEntry withTaskId(String taskId) {
        return new ManifestEntry(status, fingerprint, pages, contentType, filename, confidence, label, taskId, legacy);
    }

    /** Producers return EMPTY as-is; any other (status-less) entry becomes COMPLETE. Callers stamp
     *  only once the payload is written, so a crash mid-produce never leaves a "ready" lie. */
    public ManifestEntry withTerminalStatus() {
        return isTerminal() ? this : withStatus(ManifestEntryStatus.COMPLETE);
    }

    /** Whether this entry makes regeneration unnecessary: terminal, and produced with the exact same
     *  fingerprint (config + version). Compares from the argument side so an absent fingerprint does not NPE. */
    public boolean isCurrentFor(Map<String, Object> fingerprint) {
        return isTerminal() && fingerprint.equals(this.fingerprint);
    }

    /** Convenience predicate for callers, not part of the stored shape: the convention's entry
     *  carries `status`, and Jackson would otherwise write this getter as a `complete` field. */
    @JsonIgnore
    public boolean isComplete() {
        return status != null && status.isServable();
    }

    @JsonIgnore
    public boolean isTerminal() {
        return status != null && status.isTerminal();
    }
}
