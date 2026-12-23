package com.proofix.runner.polyglot;

import com.proofix.runner.scan.model.ScannedFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-language HTTP endpoint/route discovery using safe read-only source scanning.
 * Supports Java (Spring/JAX-RS), Python (FastAPI/Flask/Django), Node/TS (Express/Fastify/NestJS/Next.js),
 * Go (net/http/Gin/Fiber/Echo/Chi), and Rust (Actix/Axum/Rocket).
 */
public final class PolyglotEndpointScanner {
    private PolyglotEndpointScanner() {}

    private static final long MAX_FILE_BYTES = 512 * 1024;
    private static final int MAX_FILES_TO_SCAN = 1200;

    // --- Java / Spring ---
    private static final Pattern SPRING_CLASS_MAPPING = Pattern.compile(
            "@RequestMapping\\s*\\((?:[^)]*?(?:value|path)\\s*=\\s*)?\"([^\"]+)\"");
    private static final Pattern SPRING_METHOD_MAPPING = Pattern.compile(
            "@(Get|Post|Put|Delete|Patch)Mapping(?:\\s*\\((?:[^)]*?(?:value|path)\\s*=\\s*)?\"([^\"]*)\"[^)]*\\))?");
    private static final Pattern SPRING_REQUEST_MAPPING = Pattern.compile(
            "@RequestMapping\\s*\\(([^)]*)\\)");
    private static final Pattern QUOTED_STRING = Pattern.compile("\"([^\"]*)\"");
    private static final Pattern REQUEST_METHOD = Pattern.compile("RequestMethod\\.(GET|POST|PUT|DELETE|PATCH)");
    private static final Pattern JAVA_METHOD_DECL = Pattern.compile(
            "(?:public|protected|private)?\\s*[\\w<>\\[\\], ?]+\\s+(\\w+)\\s*\\(");

    // --- Python (FastAPI / Flask / Starlette / Django) ---
    private static final Pattern PY_DECORATOR_VERB = Pattern.compile(
            "@\\s*[\\w.]+\\.(get|post|put|delete|patch|options|head)\\s*\\(\\s*['\"]([^'\"]+)['\"]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PY_DECORATOR_ROUTE = Pattern.compile(
            "@\\s*[\\w.]+\\.(?:route|api_route)\\s*\\(\\s*['\"]([^'\"]+)['\"]([^)]*)\\)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PY_METHODS_LIST = Pattern.compile(
            "methods\\s*=\\s*\\[([^\\]]+)\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern PY_DEF = Pattern.compile(
            "(?:async\\s+)?def\\s+(\\w+)\\s*\\(");
    private static final Pattern DJANGO_PATH = Pattern.compile(
            "\\b(?:re_)?path\\s*\\(\\s*r?['\"]([^'\"]*)['\"]\\s*,\\s*([\\w.]+)");

    // --- Node / JS / TS (Express / Fastify / Koa / Hono / NestJS / Next.js) ---
    private static final Pattern NODE_VERB_ROUTE = Pattern.compile(
            "\\b(?:app|router|server|fastify|api|route|r|hono)\\.(get|post|put|delete|patch|all)\\s*\\(\\s*['\"`]([^'\"`]+)['\"`]");
    private static final Pattern NEST_CONTROLLER = Pattern.compile(
            "@Controller\\s*\\(\\s*['\"]([^'\"]*)['\"]\\s*\\)");
    private static final Pattern NEST_VERB = Pattern.compile(
            "@(Get|Post|Put|Delete|Patch)\\s*\\(\\s*(?:['\"]([^'\"]*)['\"])?\\s*\\)");
    private static final Pattern NEXT_APP_ROUTE = Pattern.compile(
            "(?:^|.*/)app(?:/(.*))?/route\\.(?:js|jsx|ts|tsx|mjs)$");
    private static final Pattern NEXT_PAGES_API = Pattern.compile(
            "(?:^|.*/)pages/api/(.*)\\.(?:js|jsx|ts|tsx|mjs)$");
    private static final Pattern NEXT_EXPORT_HANDLER = Pattern.compile(
            "export\\s+(?:async\\s+)?(?:function|const)\\s+(GET|POST|PUT|DELETE|PATCH)\\b");

    // --- Go (net/http, Gin, Fiber, Echo, Chi) ---
    private static final Pattern GO_HANDLE_FUNC = Pattern.compile(
            "\\.HandleFunc\\s*\\(\\s*\"([^\"]+)\"\\s*,\\s*([\\w.]+)?");
    private static final Pattern GO_ROUTER_VERB = Pattern.compile(
            "\\.(GET|POST|PUT|DELETE|PATCH|Get|Post|Put|Delete|Patch)\\s*\\(\\s*\"([^\"]+)\"");

    // --- Rust (Actix, Rocket, Axum) ---
    private static final Pattern RUST_ATTR_VERB = Pattern.compile(
            "#\\[\\s*(get|post|put|delete|patch)\\s*\\(\\s*\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern RUST_ROUTE_CALL = Pattern.compile(
            "\\.route\\s*\\(\\s*\"([^\"]+)\"\\s*,\\s*(?:web::)?(get|post|put|delete|patch)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RUST_FN = Pattern.compile("(?:pub\\s+)?(?:async\\s+)?fn\\s+(\\w+)\\s*\\(");

    public static List<PolyglotEndpoint> scan(Path repoRoot, List<ScannedFile> files) {
        Map<String, PolyglotEndpoint> found = new LinkedHashMap<>();
        int scannedCount = 0;

        for (ScannedFile file : files) {
            if (scannedCount >= MAX_FILES_TO_SCAN) break;
            String rel = file.path();
            if (isTestOrGenerated(rel)) continue;

            String ext = extension(file.fileName());
            if (!isSupportedSourceExt(ext)) continue;

            // Next.js file-based routing check
            if (ext.equals("js") || ext.equals("jsx") || ext.equals("ts") || ext.equals("tsx") || ext.equals("mjs")) {
                if (scanNextJsRouteFile(repoRoot, file, found)) {
                    scannedCount++;
                    continue;
                }
            }

            List<String> lines = readLinesSafe(repoRoot.resolve(rel));
            if (lines == null) continue;
            scannedCount++;

            switch (ext) {
                case "java", "kt" -> scanJava(rel, lines, found);
                case "py" -> scanPython(rel, lines, found);
                case "js", "jsx", "ts", "tsx", "mjs", "cjs" -> scanNode(rel, lines, found);
                case "go" -> scanGo(rel, lines, found);
                case "rs" -> scanRust(rel, lines, found);
                default -> { }
            }
        }

        List<PolyglotEndpoint> result = new ArrayList<>(found.values());
        result.sort(PolyglotEndpoint.ORDER);
        return List.copyOf(result);
    }

    private static void scanJava(String rel, List<String> lines, Map<String, PolyglotEndpoint> found) {
        String classPrefix = "";
        boolean sawClassDecl = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("//") || line.startsWith("*")) continue;

            if (!sawClassDecl && line.contains("@RequestMapping")) {
                Matcher cm = SPRING_CLASS_MAPPING.matcher(line);
                if (cm.find()) {
                    classPrefix = cm.group(1);
                }
            }
            if (!sawClassDecl && (line.contains(" class ") || line.contains(" interface ")
                    || line.startsWith("class ") || line.startsWith("public class ")
                    || line.startsWith("public interface "))) {
                sawClassDecl = true;
                continue;
            }

            Matcher mm = SPRING_METHOD_MAPPING.matcher(line);
            if (mm.find()) {
                String method = mm.group(1).toUpperCase(Locale.ROOT);
                String sub = mm.group(2) == null ? "" : mm.group(2);
                String fullPath = joinPaths(classPrefix, sub);
                String handler = findNextMatch(lines, i + 1, 4, JAVA_METHOD_DECL, 1);
                add(found, new PolyglotEndpoint(method, fullPath, rel, i + 1, "spring", handler));
                continue;
            }

            if (sawClassDecl && line.contains("@RequestMapping")) {
                Matcher rm = SPRING_REQUEST_MAPPING.matcher(line);
                if (rm.find()) {
                    String args = rm.group(1);
                    String sub = "";
                    Matcher q = QUOTED_STRING.matcher(args);
                    if (q.find()) sub = q.group(1);
                    String method = "GET";
                    Matcher m = REQUEST_METHOD.matcher(args);
                    if (m.find()) method = m.group(1);
                    String fullPath = joinPaths(classPrefix, sub);
                    String handler = findNextMatch(lines, i + 1, 4, JAVA_METHOD_DECL, 1);
                    add(found, new PolyglotEndpoint(method, fullPath, rel, i + 1, "spring", handler));
                }
            }
        }
    }

    private static void scanPython(String rel, List<String> lines, Map<String, PolyglotEndpoint> found) {
        boolean isDjangoUrls = rel.endsWith("urls.py");
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("#")) continue;

            Matcher vm = PY_DECORATOR_VERB.matcher(line);
            if (vm.find()) {
                String method = vm.group(1).toUpperCase(Locale.ROOT);
                String path = vm.group(2);
                String handler = findNextMatch(lines, i + 1, 4, PY_DEF, 1);
                add(found, new PolyglotEndpoint(method, path, rel, i + 1, "fastapi/flask", handler));
                continue;
            }

            Matcher rm = PY_DECORATOR_ROUTE.matcher(line);
            if (rm.find()) {
                String path = rm.group(1);
                String rest = rm.group(2);
                String handler = findNextMatch(lines, i + 1, 4, PY_DEF, 1);
                List<String> methods = extractPythonMethods(rest);
                for (String m : methods) {
                    add(found, new PolyglotEndpoint(m, path, rel, i + 1, "flask/fastapi", handler));
                }
                continue;
            }

            if (isDjangoUrls) {
                Matcher dm = DJANGO_PATH.matcher(line);
                // include(...) only mounts more pages, and the admin site is not the app's own page
                while (dm.find()) {
                    if (dm.group(2).equals("include") || dm.group(2).startsWith("admin.site")) continue;
                    String raw = dm.group(1).replace("^", "").replace("$", "");
                    String path = raw.isEmpty() ? "/" : "/" + raw;
                    add(found, new PolyglotEndpoint("GET", path, rel, i + 1, "django", dm.group(2)));
                }
            }
        }
    }

    private static List<String> extractPythonMethods(String rest) {
        if (rest == null || rest.isBlank()) return List.of("GET");
        Matcher m = PY_METHODS_LIST.matcher(rest);
        if (!m.find()) return List.of("GET");
        List<String> out = new ArrayList<>();
        Matcher q = Pattern.compile("['\"](GET|POST|PUT|DELETE|PATCH|OPTIONS|HEAD)['\"]", Pattern.CASE_INSENSITIVE)
                .matcher(m.group(1));
        while (q.find()) {
            out.add(q.group(1).toUpperCase(Locale.ROOT));
        }
        return out.isEmpty() ? List.of("GET") : out;
    }

    private static void scanNode(String rel, List<String> lines, Map<String, PolyglotEndpoint> found) {
        String nestPrefix = "";
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("//") || line.startsWith("*")) continue;

            Matcher nc = NEST_CONTROLLER.matcher(line);
            if (nc.find()) {
                nestPrefix = nc.group(1);
                continue;
            }
            Matcher nv = NEST_VERB.matcher(line);
            if (nv.find()) {
                String method = nv.group(1).toUpperCase(Locale.ROOT);
                String sub = nv.group(2) == null ? "" : nv.group(2);
                add(found, new PolyglotEndpoint(method, joinPaths(nestPrefix, sub), rel, i + 1, "nestjs", ""));
                continue;
            }

            Matcher em = NODE_VERB_ROUTE.matcher(line);
            if (em.find()) {
                String method = em.group(1).toUpperCase(Locale.ROOT);
                if (method.equals("ALL")) method = "GET";
                String path = em.group(2);
                if (path.startsWith("/") || path.equals("*")) {
                    add(found, new PolyglotEndpoint(method, path.equals("*") ? "/" : path, rel, i + 1, "express/node", ""));
                }
            }
        }
    }

    private static boolean scanNextJsRouteFile(Path repoRoot, ScannedFile file, Map<String, PolyglotEndpoint> found) {
        String rel = file.path();
        Matcher appMatcher = NEXT_APP_ROUTE.matcher(rel);
        if (appMatcher.matches()) {
            String sub = appMatcher.group(1);
            String routePath = (sub == null || sub.isBlank()) ? "/" : "/" + sub;
            List<String> lines = readLinesSafe(repoRoot.resolve(rel));
            boolean foundAny = false;
            if (lines != null) {
                for (int i = 0; i < lines.size(); i++) {
                    Matcher hm = NEXT_EXPORT_HANDLER.matcher(lines.get(i));
                    if (hm.find()) {
                        add(found, new PolyglotEndpoint(hm.group(1), routePath, rel, i + 1, "nextjs", hm.group(1)));
                        foundAny = true;
                    }
                }
            }
            if (!foundAny) {
                add(found, new PolyglotEndpoint("GET", routePath, rel, 1, "nextjs", "route"));
            }
            return true;
        }
        Matcher pagesMatcher = NEXT_PAGES_API.matcher(rel);
        if (pagesMatcher.matches()) {
            String sub = pagesMatcher.group(1);
            if (sub.endsWith("/index")) sub = sub.substring(0, sub.length() - "/index".length());
            else if (sub.equals("index")) sub = "";
            String routePath = sub.isEmpty() ? "/api" : "/api/" + sub;
            add(found, new PolyglotEndpoint("GET", routePath, rel, 1, "nextjs", "handler"));
            return true;
        }
        return false;
    }

    private static void scanGo(String rel, List<String> lines, Map<String, PolyglotEndpoint> found) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("//")) continue;

            Matcher hf = GO_HANDLE_FUNC.matcher(line);
            if (hf.find()) {
                String raw = hf.group(1).trim();
                String method = "GET";
                String path = raw;
                // Go 1.22+ pattern: "POST /items"
                int sp = raw.indexOf(' ');
                if (sp > 0) {
                    String maybeMethod = raw.substring(0, sp).toUpperCase(Locale.ROOT);
                    if (List.of("GET", "POST", "PUT", "DELETE", "PATCH").contains(maybeMethod)) {
                        method = maybeMethod;
                        path = raw.substring(sp + 1).trim();
                    }
                }
                String handler = hf.group(2) == null ? "" : hf.group(2);
                add(found, new PolyglotEndpoint(method, path, rel, i + 1, "go-http", handler));
                continue;
            }

            Matcher rv = GO_ROUTER_VERB.matcher(line);
            if (rv.find()) {
                String method = rv.group(1).toUpperCase(Locale.ROOT);
                String path = rv.group(2);
                if (path.startsWith("/")) {
                    add(found, new PolyglotEndpoint(method, path, rel, i + 1, "gin/fiber/echo", ""));
                }
            }
        }
    }

    private static void scanRust(String rel, List<String> lines, Map<String, PolyglotEndpoint> found) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.startsWith("//")) continue;

            Matcher am = RUST_ATTR_VERB.matcher(line);
            if (am.find()) {
                String method = am.group(1).toUpperCase(Locale.ROOT);
                String path = am.group(2);
                String handler = findNextMatch(lines, i + 1, 4, RUST_FN, 1);
                add(found, new PolyglotEndpoint(method, path, rel, i + 1, "actix/rocket", handler));
                continue;
            }

            Matcher rc = RUST_ROUTE_CALL.matcher(line);
            if (rc.find()) {
                String path = rc.group(1);
                String method = rc.group(2).toUpperCase(Locale.ROOT);
                add(found, new PolyglotEndpoint(method, path, rel, i + 1, "axum/actix", ""));
            }
        }
    }

    private static void add(Map<String, PolyglotEndpoint> found, PolyglotEndpoint ep) {
        found.putIfAbsent(ep.key(), ep);
    }

    private static String joinPaths(String prefix, String sub) {
        String a = prefix == null ? "" : prefix.trim();
        String b = sub == null ? "" : sub.trim();
        if (a.isEmpty() && b.isEmpty()) return "/";
        if (a.isEmpty()) return PolyglotEndpoint.normalizePath(b);
        if (b.isEmpty()) return PolyglotEndpoint.normalizePath(a);
        return PolyglotEndpoint.normalizePath(a + "/" + b);
    }

    private static String findNextMatch(List<String> lines, int start, int lookahead, Pattern p, int group) {
        int end = Math.min(lines.size(), start + lookahead);
        for (int j = start; j < end; j++) {
            Matcher m = p.matcher(lines.get(j));
            if (m.find()) return m.group(group);
        }
        return "";
    }

    private static boolean isSupportedSourceExt(String ext) {
        return switch (ext) {
            case "java", "kt", "py", "js", "jsx", "ts", "tsx", "mjs", "cjs", "go", "rs" -> true;
            default -> false;
        };
    }

    private static boolean isTestOrGenerated(String rel) {
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.contains("/src/test/") || lower.startsWith("src/test/")) return true;
        if (lower.contains("/__tests__/") || lower.contains("/tests/") || lower.startsWith("tests/")) return true;
        if (lower.endsWith(".min.js") || lower.endsWith(".d.ts") || lower.endsWith("_test.go")) return true;
        if (lower.endsWith("test.java") || lower.endsWith("tests.java")) return true;
        return false;
    }

    private static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static List<String> readLinesSafe(Path path) {
        try {
            if (!Files.isRegularFile(path)) return null;
            if (Files.size(path) > MAX_FILE_BYTES) return null;
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
