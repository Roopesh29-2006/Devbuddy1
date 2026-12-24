package com.proofix.agent.proof;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The per-test results of a test run, from the JUnit XML reports the build tools write:
 * Maven surefire and failsafe ({@code **}{@code /target/surefire-reports/TEST-*.xml},
 * {@code **}{@code /target/failsafe-reports/TEST-*.xml}) and Gradle
 * ({@code **}{@code /build/test-results/**}{@code /TEST-*.xml}). A proof reads them in a fresh copy, so
 * every report found was written by this run. The parser refuses DTDs and outside entities; file count
 * and size are capped.
 */
public final class JUnitReports {
    private JUnitReports() {}

    public enum Status { PASSED, FAILED, SKIPPED }

    static final int MAX_FILES = 5000;
    static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    static final int MAX_DEPTH = 16;

    /** Test id ({@code class#name}) -> its status; null when no report was found. */
    public static Map<String, Status> read(Path root) {
        List<Path> files = find(root);
        return files.isEmpty() ? null : read(files);
    }

    /** The same from one report file; empty when it can't be read. */
    static Map<String, Status> readFile(Path report) {
        return read(List.of(report));
    }

    private static Map<String, Status> read(List<Path> files) {
        Map<String, Status> out = new TreeMap<>();
        DocumentBuilder parser = parser();
        for (Path f : files) {
            try {
                if (Files.size(f) > MAX_FILE_BYTES) continue;
                Document d = parser.parse(f.toFile());
                for (Element c : testcases(d.getDocumentElement(), new ArrayList<>())) {
                    String id = c.getAttribute("classname") + "#" + c.getAttribute("name");
                    out.merge(id, status(c), (a, b) -> a.compareTo(b) <= 0 ? b : a); // the worse one wins
                }
            } catch (Exception e) {
                // an unreadable report counts as no tests from that file
            }
            parser.reset();
        }
        return out;
    }

    /** Every testcase element under {@code e} (suites may nest). */
    private static List<Element> testcases(Element e, List<Element> out) {
        if (e == null) return out;
        if (e.getNodeName().equals("testcase")) {
            out.add(e);
            return out;
        }
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element child) testcases(child, out);
        }
        return out;
    }

    private static Status status(Element c) {
        boolean failed = false;
        boolean skipped = false;
        for (Node n = c.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String tag = n.getNodeName();
            if (tag.equals("failure") || tag.equals("error")) failed = true;
            if (tag.equals("skipped")) skipped = true;
        }
        return failed ? Status.FAILED : skipped ? Status.SKIPPED : Status.PASSED;
    }

    static boolean isReport(Path rel) {
        String p = rel.toString().replace('\\', '/');
        String name = rel.getFileName().toString();
        if (!name.startsWith("TEST-") || !name.endsWith(".xml")) return false;
        return p.contains("target/surefire-reports/") || p.contains("target/failsafe-reports/") || p.contains("build/test-results/");
    }

    private static List<Path> find(Path root) {
        List<Path> found = new ArrayList<>();
        if (!Files.isDirectory(root)) return found;
        try {
            Files.walkFileTree(root, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class), MAX_DEPTH,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                            String n = dir.getFileName() == null ? "" : dir.getFileName().toString();
                            return n.equals(".git") || n.equals("node_modules") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                            if (a.isRegularFile() && isReport(root.relativize(f))) found.add(f);
                            return found.size() >= MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path f, IOException e) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            // what was found so far
        }
        found.sort(null);
        return found;
    }

    static DocumentBuilder parser() {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(new org.xml.sax.helpers.DefaultHandler()); // no "[Fatal Error]" lines on the console
            return b;
        } catch (Exception e) {
            throw new IllegalStateException("no safe XML parser", e);
        }
    }
}
