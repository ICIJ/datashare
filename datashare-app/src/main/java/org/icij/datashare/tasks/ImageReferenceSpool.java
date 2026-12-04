package org.icij.datashare.tasks;

import org.icij.datashare.Entity;
import org.icij.datashare.text.DocReference;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.indexing.Indexer;
import org.icij.extract.queue.DocumentQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.IOException;
import java.util.List;

/**
 * The references of a project's image documents, sorted by root. They are all spooled before any image is decoded:
 * a root walk can outlast any scroll keep-alive, so no scroll context stays open while images are decoded.
 */
class ImageReferenceSpool {
    private static final Logger LOGGER = LoggerFactory.getLogger(ImageReferenceSpool.class);
    private final DocumentQueue<String> queue;
    private final Indexer indexer;
    private final String projectName;

    ImageReferenceSpool(DocumentQueue<String> queue, Indexer indexer, String projectName) {
        this.queue = queue;
        this.indexer = indexer;
        this.projectName = projectName;
    }

    /** Replaces the spooled references with the current image documents of the project and returns their count. */
    long fill(String scrollDuration, int scrollSize) throws IOException {
        queue.clear();
        Indexer.Searcher searcher = imagesSortedByRoot(scrollSize);
        long total = addAllPages(searcher, scrollDuration);
        LOGGER.info("decoding QR codes in {} image document(s) of project {}", total, projectName);
        return total;
    }

    /** The next spooled reference, in root order, or null once they are all taken, like {@link java.util.Queue#poll}. */
    DocReference next() {
        String entry = queue.poll();
        if (entry == null) {
            return null;
        }
        return DocReference.parse(entry);
    }

    private Indexer.Searcher imagesSortedByRoot(int scrollSize) {
        List<String> indices = List.of(projectName);
        Indexer.QueryBuilderSearcher searcher = indexer.search(indices, Document.class);
        searcher.withPrefixQuery("contentType", "image/");
        searcher.withDocValues("rootDocument");
        searcher.limit(scrollSize);
        searcher.sort("rootDocument", Indexer.Searcher.SortOrder.ASC);
        return searcher;
    }

    private long addAllPages(Indexer.Searcher searcher, String scrollDuration) throws IOException {
        List<? extends Entity> page = searcher.scroll(scrollDuration).toList();
        while (!page.isEmpty()) {
            page.forEach(this::add);
            page = searcher.scroll(scrollDuration).toList();
        }
        long total = searcher.totalHits();
        searcher.clearScroll();
        return total;
    }

    private void add(Entity entity) {
        DocReference reference = DocReference.fromDocument((Document) entity);
        queue.add(reference.toQueueEntry());
    }
}
