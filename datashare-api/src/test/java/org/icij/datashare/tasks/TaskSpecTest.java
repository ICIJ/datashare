package org.icij.datashare.tasks;

import org.icij.datashare.policies.Role;
import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.fest.assertions.Assertions.assertThat;

public class TaskSpecTest {
    @Test
    public void test_defaults_are_editor_role_and_no_group() {
        TaskSpec spec = new TaskSpec() {
            @Override
            public String name() {
                return "test";
            }

            @Override
            public List<String> projects(Map<String, Object> args) {
                return List.of();
            }

            @Override
            public Map<String, Object> prepare(Map<String, Object> args, org.icij.datashare.user.User user) {
                return args;
            }
        };

        assertThat(spec.requiredRole()).isEqualTo(Role.PROJECT_EDITOR);
        assertThat(spec.group()).isEqualTo(Optional.empty());
    }

    @Test
    public void test_invalid_task_args_keeps_its_message() {
        assertThat(new InvalidTaskArgs("missing docs").getMessage()).isEqualTo("missing docs");
    }
}
