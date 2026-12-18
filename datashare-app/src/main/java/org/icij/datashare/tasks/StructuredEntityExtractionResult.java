package org.icij.datashare.tasks;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.icij.datashare.tabular.StatementBuilder;
import java.io.Serializable;
import java.util.List;
import java.util.Map;

/** What one run of a mapping did. The skip counts travel with the rest because a run reporting rows
 *  read and statements written, and nothing else, presents a total loss as a clean import: a blank
 *  key column alone accounts for every row of a file. {@code clashing} holds the entity ids the
 *  project holds under two types: the statements are stored but the entities index was left as it
 *  was, until the documents holding them agree. */
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@type")
public record StructuredEntityExtractionResult(long rows, int retracted, int written, int indexed, Map<StatementBuilder.Skip, Long> skipped, List<String> clashing)
        implements Serializable {
    public StructuredEntityExtractionResult {
        skipped = Map.copyOf(skipped);
        clashing = clashing == null ? List.of() : List.copyOf(clashing);
    }
}
