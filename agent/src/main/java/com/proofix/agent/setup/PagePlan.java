package com.proofix.agent.setup;

import com.proofix.runner.facts.model.Endpoint;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which pages a load test sends requests to, from the code scan and {@code pages.*}:
 * <ul>
 *   <li>GET only by default (a mapping without a method counts as GET); {@code include} narrows the list;
 *       {@code exclude} removes pages;</li>
 *   <li>POST/PUT/PATCH/DELETE only when listed in {@code allowWrite}, with a warning that they create or change
 *       data and must run against a test database;</li>
 *   <li>path variables are filled from {@code samples} ("METHOD /path name" first, then the bare name); a page
 *       with a variable that has no value is skipped, and the reason is kept for the report;</li>
 *   <li>wildcard paths and paths the scan could not read are skipped with a reason.</li>
 * </ul>
 */
public final class PagePlan {
    private PagePlan() {}

    /** {@code page}: "GET /owners/{ownerId}"; {@code path}: what is sent ("/owners/1"); {@code body}: null for none. */
    public record Planned(String page, String method, String path, byte[] body, boolean writes) {
        @Override
        public String toString() {
            return page + " -> " + path;
        }
    }

    public record Skipped(String page, String reason) {}

    /** {@code warnings}: plain sentences to show before the test (the write-page warning). */
    public record Plan(List<Planned> pages, List<Skipped> skipped, List<String> warnings) {}

    static final Pattern VAR = Pattern.compile("\\{([^}:]+)(?::[^}]*)?}");
    static final int MAX_BODY_BYTES = 64 * 1024;

    /** {@code baseDir}: where body files are read from (the folder of devbuddy.yml). */
    public static Plan plan(List<Endpoint> endpoints, DevBuddyConfig.Pages cfg, Path baseDir) {
        Map<String, Endpoint> found = new LinkedHashMap<>();
        List<Skipped> skipped = new ArrayList<>();
        for (Endpoint e : endpoints) {
            if (e.path() == null) {
                skipped.add(new Skipped(e.method() + " (" + e.handler().replaceAll(".*\\.", "") + ")",
                        "its path could not be read from the code"));
                continue;
            }
            String m = e.method().equals("ANY") ? "GET" : e.method();
            found.putIfAbsent(m + " " + e.path(), e);
        }
        // pages named in the config but not found by the scan are still allowed (the scan may miss computed paths)
        List<String> wanted = new ArrayList<>();
        if (cfg.include().isEmpty()) {
            for (String p : found.keySet()) if (p.startsWith("GET ")) wanted.add(p);
        } else {
            wanted.addAll(cfg.include());
        }
        for (String w : cfg.allowWrite()) if (!wanted.contains(w)) wanted.add(w);

        List<Planned> out = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> writes = new ArrayList<>();
        for (String p : found.keySet()) {
            if (!p.startsWith("GET ") && !cfg.allowWrite().contains(p) && !wanted.contains(p) && !p.startsWith("HEAD ")
                    && !p.startsWith("OPTIONS ") && !p.startsWith("TRACE ")) {
                skipped.add(new Skipped(p, "it changes data; list it in pages.allowWrite to test it (test database only)"));
            }
        }
        for (String p : wanted) {
            if (cfg.exclude().contains(p)) {
                skipped.add(new Skipped(p, "excluded in pages.exclude"));
                continue;
            }
            String method = p.substring(0, p.indexOf(' '));
            String template = p.substring(p.indexOf(' ') + 1);
            boolean write = !method.equals("GET");
            if (write && !cfg.allowWrite().contains(p)) {
                skipped.add(new Skipped(p, "it changes data; list it in pages.allowWrite to test it (test database only)"));
                continue;
            }
            if (template.contains("*")) {
                skipped.add(new Skipped(p, "a wildcard path has no single address to send to"));
                continue;
            }
            StringBuilder path = new StringBuilder();
            Matcher m = VAR.matcher(template);
            String missing = null;
            while (m.find()) {
                String name = m.group(1).strip();
                String v = cfg.samples().get(p + " " + name);
                if (v == null) v = cfg.samples().get(name);
                if (v == null) {
                    missing = name;
                    break;
                }
                m.appendReplacement(path, Matcher.quoteReplacement(URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20")));
            }
            if (missing != null) {
                skipped.add(new Skipped(p, "no sample value for {" + missing + "} (add pages.samples." + missing + ")"));
                continue;
            }
            m.appendTail(path);
            byte[] body = null;
            String bodyFile = cfg.bodies().get(p);
            if (bodyFile != null) {
                body = readBody(baseDir.resolve(bodyFile));
                if (body == null) {
                    skipped.add(new Skipped(p, "its body file could not be read (a regular file of at most 64 KB)"));
                    continue;
                }
            }
            out.add(new Planned(p, method, path.toString(), body, write));
            if (write) writes.add(p);
        }
        if (!writes.isEmpty()) {
            warnings.add("WARNING: " + String.join(", ", writes) + (writes.size() == 1 ? " creates or changes" : " create or change")
                    + " data on every request. Run this only against a test database, never real data.");
        }
        return new Plan(List.copyOf(out), List.copyOf(skipped), List.copyOf(warnings));
    }

    private static byte[] readBody(Path f) {
        try {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.size(f) > MAX_BODY_BYTES) return null;
            return Files.readAllBytes(f);
        } catch (IOException e) {
            return null;
        }
    }
}
