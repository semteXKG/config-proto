package com.example.configproto.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TemplateTest {

    private static ObjectNode doc(String json) {
        return (ObjectNode) Json.parse(json);
    }

    @Test
    void fillsPlaceholdersAndDropsOptionalPartsWithoutValue() {
        Template t = Template.parse("http://{host}[:{port}]");

        assertThat(t.sources()).containsExactly("host", "port");
        assertThat(t.render(doc("{\"host\":\"h\",\"port\":80}"))).contains("http://h:80");
        assertThat(t.render(doc("{\"host\":\"h\"}"))).contains("http://h");
        assertThat(t.render(doc("{\"host\":\"h\",\"port\":null}"))).contains("http://h");
    }

    @Test
    void hasNoValueWhenARequiredPlaceholderIsMissing() {
        assertThat(Template.parse("http://{host}[:{port}]").render(doc("{\"port\":80}"))).isEmpty();
    }

    @Test
    void backslashEscapesSpecialCharacters() {
        assertThat(Template.parse("\\[{host}\\] \\{x\\}").render(doc("{\"host\":\"::1\"}"))).contains("[::1] {x}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{host", "host}", "[{host}", "{host}]", "[a[{b}]]", "{}", "[x]{host}", "ohne", "{host}\\"})
    void rejectsMalformedTemplates(String text) {
        assertThatThrownBy(() -> Template.parse(text)).isInstanceOf(IllegalArgumentException.class);
    }
}
