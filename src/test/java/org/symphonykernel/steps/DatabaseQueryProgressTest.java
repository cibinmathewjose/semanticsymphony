package org.symphonykernel.steps;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

class DatabaseQueryProgressTest {
    private static final String QUERY = "SELECT id\nFROM inventory";
    private final DatabaseStep step = new DatabaseStep();
    private final List<String> messages = new ArrayList<>();

    @Test
    void hidesSqlByDefault() {
        step.reportExecutingQuery(QUERY, messages::add);
        assertThat(messages).containsExactly("Executing database query...");
    }

    @Test
    void includesSqlWhenEnabled() {
        ReflectionTestUtils.setField(step, "streamQuery", true);
        step.reportExecutingQuery(QUERY, messages::add);
        assertThat(messages).containsExactly("Executing database query:\n" + QUERY);
    }

    @Test
    void doesNotEmitRejectedSql() {
        ReflectionTestUtils.setField(step, "streamQuery", true);
        assertThatThrownBy(() -> step.reportExecutingQuery("DELETE FROM inventory", messages::add))
                .isInstanceOf(SecurityException.class);
        assertThat(messages).isEmpty();
    }

    @Test
    void formatsDatabaseRowsAsMarkdownWithoutChangingData() {
        var rows = new ObjectMapper().createArrayNode();
        rows.addObject().put("product_name", "A | B\n<sample>").putObject("details").put("stock", 12);
        String original = rows.toString();

        assertThat(DatabaseStep.jsonArrayToMarkdownTable(rows)).isEqualTo(
                "| product\\_name | details |\n| --- | --- |\n| A \\| B &lt;sample&gt; | {\"stock\":12} |\n");
        assertThat(rows.toString()).isEqualTo(original);
    }
}