package com.proofix.agent.ui;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The page's own files: what index.html loads is shipped and on the server's list; nothing inline (the CSP
 * would block it anyway), no outside address, no way to turn event text into markup, and the design
 * system's colours live in app.css only.
 */
class PageFilesTest {

    static String file(String name) throws IOException {
        try (InputStream in = UiServer.class.getResourceAsStream("/ui/" + name)) {
            assertNotNull(in, name + " is shipped");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static List<String> shipped() throws IOException {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String[]> e : UiServer.FILES.entrySet()) {
            if (UiServer.class.getResource("/ui/" + e.getValue()[0]) != null) out.add(e.getValue()[0]);
        }
        return out;
    }

    @Test
    void everythingThePageLoadsIsShippedAndListed() throws IOException {
        String html = file("index.html");
        Matcher m = Pattern.compile("(?:src|href)=\"([^\"]+)\"").matcher(html);
        int n = 0;
        while (m.find()) {
            String ref = m.group(1);
            assertTrue(UiServer.FILES.containsKey("/" + ref), ref + " is on the server's list");
            file(ref);
            n++;
        }
        assertTrue(n >= 3, "the stylesheet and the scripts");
    }

    @Test
    void nothingInlineNothingOutsideNoMarkupFromText() throws IOException {
        Pattern inlineScript = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>", Pattern.CASE_INSENSITIVE);
        Pattern inlineStyle = Pattern.compile("\\sstyle=|<style", Pattern.CASE_INSENSITIVE);
        Pattern handler = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
        Pattern outside = Pattern.compile("(?i)(https?:)?//[a-z0-9.-]+\\.[a-z]{2,}|@import|url\\(");
        Pattern markup = Pattern.compile("innerHTML|outerHTML|insertAdjacentHTML|document\\.write|\\beval\\(|new Function|setAttribute\\(\"style\"");
        for (String f : shipped()) {
            String s = file(f);
            if (f.endsWith(".html")) {
                assertTrue(!inlineScript.matcher(s).find(), f + ": no inline script");
                assertTrue(!inlineStyle.matcher(s).find(), f + ": no inline style");
                assertTrue(!handler.matcher(s).find(), f + ": no inline handler");
            }
            String withoutNamespace = s.replace("\"http://www.w3.org/2000/svg\"", ""); // SVG's namespace name, never fetched
            assertTrue(!outside.matcher(withoutNamespace).find(), f + ": no outside address");
            if (f.endsWith(".js")) assertTrue(!markup.matcher(s).find(), f + ": text never becomes markup");
        }
    }

    @Test
    void theColoursAreTheDesignSystemsAndLiveInTheStylesheetOnly() throws IOException {
        String css = file("app.css");
        for (String c : List.of("#F7F7F5", "#FFFFFF", "#E4E4E0", "#1A1A18", "#6B6B66", "#9A9A94", "#1F5FBF", "#1E7F4F", "#B7791F",
                "#B42318", "#E8F3EC", "#FBF3E3", "#FBEAE8")) {
            assertTrue(css.contains(c), c);
        }
        Pattern hex = Pattern.compile("#[0-9A-Fa-f]{6}\\b");
        for (String f : shipped()) {
            if (f.endsWith(".css")) continue;
            assertEquals(List.of(), hex.matcher(file(f)).results().map(java.util.regex.MatchResult::group).toList(), f + " takes colours from app.css");
        }
        assertTrue(!css.contains("gradient") && !css.contains("backdrop-filter") && !css.contains("@font-face"), "no gradients, glass or web fonts");
    }

    @Test
    void noTextIsSmallerThan13px() throws IOException {
        Pattern decl = Pattern.compile("font(?:-size)?\\s*:\\s*([^;}]*)");
        Pattern px = Pattern.compile("(\\d+(?:\\.\\d+)?)px");
        List<String> small = new ArrayList<>();
        int sizes = 0;
        for (String f : shipped()) {
            if (f.endsWith(".html")) continue;
            for (String line : file(f).split("\\R")) {
                if (f.endsWith(".js") && !line.contains("font")) continue;
                Matcher d = decl.matcher(line);
                while (d.find()) {
                    Matcher m = px.matcher(d.group(1));
                    while (m.find()) {
                        sizes++;
                        if (Double.parseDouble(m.group(1)) < 13) small.add(f + ": " + line.strip());
                    }
                }
            }
        }
        assertTrue(sizes > 10, "the stylesheet's font sizes were read: " + sizes);
        assertEquals(List.of(), small, "every text at least 13px");
    }
}
