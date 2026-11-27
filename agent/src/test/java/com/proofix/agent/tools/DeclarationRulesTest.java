package com.proofix.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.FunctionDeclaration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every tool declaration is one the Gemini API accepts (the real-run 400 was list_pages' empty OBJECT). */
class DeclarationRulesTest {

    @Test
    void everyToolDeclarationIsValidForGemini() {
        List<String> bad = new ArrayList<>();
        for (AgentTool t : NeutralWordsTest.everyTool()) {
            FunctionDeclaration d = t.declaration().orElseThrow();
            for (String b : DeclarationRules.check(d)) bad.add(b);
        }
        assertEquals(List.of(), bad);
        assertEquals(7, NeutralWordsTest.everyTool().size());
    }

    @Test
    void aToolWithoutParametersSendsNoParameters() {
        AgentTool listPages = NeutralWordsTest.everyTool().get(0);
        assertEquals("list_pages", listPages.name());
        assertTrue(listPages.declaration().orElseThrow().parameters().isEmpty());
        assertFalse(listPages.declaration().orElseThrow().toJson().contains("properties"));
    }

    private static List<String> check(String json) throws Exception {
        return DeclarationRules.check(new ObjectMapper().readTree(json));
    }

    @Test
    void theRulesCatchWhatGeminiRefuses() throws Exception {
        assertEquals(List.of("t.parameters: an OBJECT needs non-empty properties"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":{}}}"));
        assertEquals(List.of("t.parameters.a: anyOf is not accepted", "t.parameters.a: type '' is not accepted"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":"
                        + "{\"a\":{\"anyOf\":[{\"type\":\"STRING\"}]}}}}"));
        assertEquals(List.of("t.parameters: required names unknown property b"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":"
                        + "{\"a\":{\"type\":\"STRING\"}},\"required\":[\"b\"]}}"));
        assertEquals(List.of("t.parameters.a: an ARRAY needs \"items\""),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":"
                        + "{\"a\":{\"type\":\"ARRAY\"}}}}"));
        assertEquals(List.of("t.parameters.a: enum is only for STRING"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":"
                        + "{\"a\":{\"type\":\"INTEGER\",\"enum\":[\"1\"]}}}}"));
        assertEquals(List.of("t.parameters.properties.a.description: null value"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":{\"type\":\"OBJECT\",\"properties\":"
                        + "{\"a\":{\"type\":\"STRING\",\"description\":null}}}}"));
        String deep = "{\"type\":\"OBJECT\",\"properties\":{\"x\":{\"type\":\"STRING\"}}}";
        for (int i = 0; i < 5; i++) deep = "{\"type\":\"OBJECT\",\"properties\":{\"n\":" + deep + "}}";
        assertEquals(List.of("t.parameters.n.n.n.n.n: more than 5 OBJECT levels nested"),
                check("{\"name\":\"t\",\"description\":\"d\",\"parameters\":" + deep + "}"));
        assertEquals(List.of("name 'bad name' is not a valid function name", "bad name: description is empty"),
                check("{\"name\":\"bad name\",\"description\":\"\"}"));
    }
}
