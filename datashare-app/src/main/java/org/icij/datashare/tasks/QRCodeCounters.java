package org.icij.datashare.tasks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.concurrent.atomic.AtomicLong;

/** What happened to each image document of one QRCODES run. */
class QRCodeCounters {
    private static final Logger LOGGER = LoggerFactory.getLogger(QRCodeCounters.class);
    private final AtomicLong updated = new AtomicLong();
    private final AtomicLong withoutCode = new AtomicLong();
    private final AtomicLong alreadyDecoded = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    void countUpdated() {
        updated.incrementAndGet();
    }

    void countWithoutCode() {
        withoutCode.incrementAndGet();
    }

    void countAlreadyDecoded() {
        alreadyDecoded.incrementAndGet();
    }

    void countFailed(long documents) {
        failed.addAndGet(documents);
    }

    /** Images this run decoded without an error, the ones without a code included. */
    long decodedCount() {
        return updated.get() + withoutCode.get();
    }

    void logSummary(String projectName) {
        LOGGER.info("QR code decoding done: {} updated, {} without code, {} already decoded, {} failed", updated.get(),
                    withoutCode.get(), alreadyDecoded.get(), failed.get());
        if (failed.get() == 0) {
            return;
        }
        LOGGER.error("{} document(s) failed QR code decoding in project {}, re-run the QRCODES stage for them",
                     failed.get(), projectName);
    }
}
