package org.icij.datashare.mode;

import org.icij.datashare.cli.DatashareCli;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static java.lang.String.format;
import static org.icij.datashare.EnvUtils.resolveUri;

/** Modes built the way the tests of this package need them. */
final class ModeFixtures {
    private ModeFixtures() {}

    /** SERVER mode on a sqlite database in {@code home}, also used as plugins folder. */
    static CommonMode serverMode(Path home, Path extensionsDir) {
        String[] args = {"--mode=SERVER", format("--dataSourceUrl=jdbc:sqlite:file:%s/db.db", home),
                format("--pluginsDir=%s", home), format("--extensionsDir=%s", extensionsDir)};
        return CommonMode.create(new DatashareCli().parseArguments(args).properties);
    }

    static Map<String, Object> localModeProperties(String extensionsDir) {
        return new HashMap<>(Map.of(
                "mode", "LOCAL",
                "dataDir", ModeFixtures.class.getResource("/data").getPath(),
                "extensionsDir", extensionsDir,
                "pluginsDir", ModeFixtures.class.getResource("/plugins").getPath(),
                "redisAddress", resolveUri("redis", "redis://redis:6379"),
                "elasticsearchAddress", resolveUri("elasticsearch", "http://elasticsearch:9200"),
                "messageBusAddress", "amqp://admin:s3cret@rabbitmq:5672"));
    }
}
