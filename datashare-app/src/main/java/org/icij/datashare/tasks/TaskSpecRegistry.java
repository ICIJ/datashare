package org.icij.datashare.tasks;

import com.google.inject.Singleton;
import org.icij.datashare.extension.ExtensionLoader;
import java.io.FileNotFoundException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Singleton
public class TaskSpecRegistry {
    private final Map<String, TaskSpec> specs = new ConcurrentHashMap<>();

    public void register(TaskSpec spec) {
        specs.merge(spec.name(), spec, (existing, candidate) -> {
            if (existing.getClass() != candidate.getClass()) {
                throw new IllegalStateException(
                        "task spec " + candidate.name() + " is declared by both " + existing.getClass().getName() +
                        " and " + candidate.getClass().getName());
            }
            return candidate;
        });
    }

    public Optional<TaskSpec> find(String name) {
        return Optional.ofNullable(specs.get(name));
    }

    public void load(ExtensionLoader loader, Function<Class<? extends TaskSpec>, TaskSpec> factory) throws
            FileNotFoundException {
        loader.load(cls -> register(factory.apply(cls.asSubclass(TaskSpec.class))), TaskSpec.class::isAssignableFrom);
    }
}
