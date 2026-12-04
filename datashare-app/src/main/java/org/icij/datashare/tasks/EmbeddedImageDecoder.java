package org.icij.datashare.tasks;

import org.apache.tika.exception.TikaException;
import org.icij.datashare.text.Document;
import org.icij.datashare.text.Project;
import org.icij.datashare.text.indexing.elasticsearch.SourceExtractor;
import org.icij.extract.qrcode.QRCodeDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.SAXException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decodes embedded images, given in root order. A cached raw payload is decoded right away. Other images wait for
 * the next root, so that each root is parsed once for all of its images.
 */
class EmbeddedImageDecoder {
    private static final Logger LOGGER = LoggerFactory.getLogger(EmbeddedImageDecoder.class);
    private final SourceExtractor sourceExtractor;
    private final Project project;
    private final QRCodeSaver saver;
    private final QRCodeCounters counters;
    private final List<Document> imagesOfPendingRoot = new ArrayList<>();

    EmbeddedImageDecoder(SourceExtractor sourceExtractor, Project project, QRCodeSaver saver, QRCodeCounters counters) {
        this.sourceExtractor = sourceExtractor;
        this.project = project;
        this.saver = saver;
        this.counters = counters;
    }

    void decode(Document image) {
        Optional<Path> cachedSource = sourceExtractor.cachedEmbeddedSourcePath(project, image);
        cachedSource.ifPresentOrElse(source -> decodeFile(image, source), () -> addToPendingRoot(image));
    }

    /** Parses the pending root once for all its waiting images. Call it once more after the last image. */
    void decodePendingRoot() {
        if (imagesOfPendingRoot.isEmpty()) {
            return;
        }
        Document firstImage = imagesOfPendingRoot.get(0);
        Map<String, Document> imagesById = imagesOfPendingRootById();
        imagesOfPendingRoot.clear();
        decodeImagesOfRoot(firstImage, imagesById);
    }

    private void decodeFile(Document image, Path source) {
        List<String> values = QRCodeDecoder.decode(source);
        saver.save(image, values);
    }

    private void addToPendingRoot(Document image) {
        if (!belongsToPendingRoot(image)) {
            decodePendingRoot();
        }
        imagesOfPendingRoot.add(image);
    }

    private boolean belongsToPendingRoot(Document image) {
        if (imagesOfPendingRoot.isEmpty()) {
            return true;
        }
        String pendingRoot = imagesOfPendingRoot.get(0).getRootDocument();
        return pendingRoot.equals(image.getRootDocument());
    }

    private Map<String, Document> imagesOfPendingRootById() {
        Map<String, Document> imagesById = new HashMap<>();
        imagesOfPendingRoot.forEach(image -> imagesById.put(image.getId(), image));
        return imagesById;
    }

    // Tika parsers throw unchecked exceptions on a corrupt root too: its images count as failed and the run goes on,
    // the summary asks for a re-run.
    private void decodeImagesOfRoot(Document firstImage, Map<String, Document> imagesById) {
        try {
            walkRoot(firstImage, imagesById);
            countNotFound(firstImage, imagesById);
        } catch (TikaException | IOException | SAXException | RuntimeException e) {
            LOGGER.error("cannot parse root {} of {} image(s) in project {}, counting them as failed",
                         firstImage.getRootDocument(), imagesById.size(), project.getId(), e);
            counters.countFailed(imagesById.size());
        }
    }

    // the spooled bytes are deleted once the visitor returns, so each image is decoded and saved inside it
    private void walkRoot(Document firstImage, Map<String, Document> imagesById) throws TikaException, IOException,
            SAXException {
        Set<String> ids = Set.copyOf(imagesById.keySet());
        sourceExtractor.forEachEmbed(project, firstImage, ids, (id, bytes) -> decodeVisited(imagesById, id, bytes));
    }

    private void decodeVisited(Map<String, Document> imagesById, String id, Path bytes) {
        Document image = imagesById.remove(id);
        decodeFile(image, bytes);
    }

    private void countNotFound(Document firstImage, Map<String, Document> imagesById) {
        if (imagesById.isEmpty()) {
            return;
        }
        LOGGER.error("{} image(s) not found when parsing root {} in project {}, counting them as failed: {}",
                     imagesById.size(), firstImage.getRootDocument(), project.getId(), imagesById.keySet());
        counters.countFailed(imagesById.size());
    }
}
