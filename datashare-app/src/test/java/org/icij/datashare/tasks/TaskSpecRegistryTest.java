package org.icij.datashare.tasks;

import org.icij.datashare.extension.ExtensionLoader;
import org.icij.datashare.user.User;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.fest.assertions.Assertions.assertThat;
import static org.icij.datashare.test.JarUtil.createJar;
import static org.junit.Assert.assertThrows;

public class TaskSpecRegistryTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private TaskSpecRegistry registry;

    @Before
    public void setUp() {
        registry = new TaskSpecRegistry();
    }

    @Test
    public void test_find_registered_spec() {
        FooSpec spec = new FooSpec();
        registry.register(spec);
        assertThat(registry.find("foo").get()).isSameAs(spec);
    }

    @Test
    public void test_find_unknown_spec_is_empty() {
        assertThat(registry.find("unknown").isPresent()).isFalse();
    }

    @Test
    public void test_register_same_spec_class_twice_keeps_one() {
        FooSpec second = new FooSpec();
        registry.register(new FooSpec());
        registry.register(second);
        assertThat(registry.find("foo").get()).isSameAs(second);
    }

    @Test
    public void test_register_two_classes_with_same_name_fails() {
        registry.register(new FooSpec());
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> registry.register(new OtherFooSpec()));
        assertThat(e.getMessage()).contains("foo");
        assertThat(e.getMessage()).contains(FooSpec.class.getName());
        assertThat(e.getMessage()).contains(OtherFooSpec.class.getName());
    }

    @Test
    public void test_load_spec_from_extension_jar() throws IOException {
        createJar(folder.getRoot().toPath(), "extension", EXTENSION_SPEC_SOURCE);
        registry.load(new ExtensionLoader(folder.getRoot().toPath()), TaskSpecRegistryTest::newInstance);
        assertThat(registry.find("ext.task").isPresent()).isTrue();
    }

    private static TaskSpec newInstance(Class<? extends TaskSpec> cls) {
        try {
            return cls.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    public static class FooSpec implements TaskSpec {
        @Override public String name() { return "foo"; }
        @Override public List<String> projects(Map<String, Object> args) { return List.of(); }
        @Override public Map<String, Object> prepare(Map<String, Object> args, User user) { return args; }
    }

    public static class OtherFooSpec extends FooSpec {}

    private static final String EXTENSION_SPEC_SOURCE = "package org.icij.datashare.tasks.ext;\n" +
            "\n" +
            "import org.icij.datashare.tasks.TaskSpec;\n" +
            "import org.icij.datashare.user.User;\n" +
            "\n" +
            "import java.util.List;\n" +
            "import java.util.Map;\n" +
            "\n" +
            "public class ExtensionTaskSpec implements TaskSpec {\n" +
            "    public ExtensionTaskSpec() {}\n" +
            "    @Override\n" +
            "    public String name() {\n" +
            "        return \"ext.task\";\n" +
            "    }\n" +
            "    @Override\n" +
            "    public List<String> projects(Map<String, Object> args) {\n" +
            "        return List.of();\n" +
            "    }\n" +
            "    @Override\n" +
            "    public Map<String, Object> prepare(Map<String, Object> args, User user) {\n" +
            "        return args;\n" +
            "    }\n" +
            "}\n";
}
