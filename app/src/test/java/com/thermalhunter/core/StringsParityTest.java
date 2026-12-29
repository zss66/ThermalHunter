package com.thermalhunter.core;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class StringsParityTest {

    private static final List<String> LOCALES = Arrays.asList(
            "values",
            "values-zh",
            "values-b+zh+Hant",
            "values-ja",
            "values-ko",
            "values-ru",
            "values-de",
            "values-fr"
    );

    private static final Pattern FORMAT_SPEC = Pattern.compile("%(?:(\\d+)\\$)?([-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z%])");
    private static final Pattern TK_CALL = Pattern.compile("\\bT\\.k\\(\\s*\"([^\"]+)\"");

    private static final class StringEntry {
        final String value;
        final boolean formatted;

        StringEntry(String value, boolean formatted) {
            this.value = value;
            this.formatted = formatted;
        }
    }

    private static File projectRoot() {
        File cwd = new File(System.getProperty("user.dir", ".")).getAbsoluteFile();
        if (new File(cwd, "src/main/res/values/strings.xml").isFile()) {
            return cwd.getParentFile();
        }
        return cwd;
    }

    private static Map<String, StringEntry> parseStrings(File xmlFile) throws Exception {
        assertTrue("Missing strings.xml: " + xmlFile, xmlFile.isFile());
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        Document doc = factory.newDocumentBuilder().parse(xmlFile);
        NodeList nodes = doc.getDocumentElement().getElementsByTagName("string");
        Map<String, StringEntry> out = new LinkedHashMap<>();
        for (int i = 0; i < nodes.getLength(); i++) {
            Element el = (Element) nodes.item(i);
            String name = el.getAttribute("name");
            assertFalse("Blank string name in " + xmlFile, name == null || name.isEmpty());
            assertFalse("Duplicate string key '" + name + "' in " + xmlFile, out.containsKey(name));
            String formattedAttr = el.getAttribute("formatted");
            boolean formatted = !"false".equals(formattedAttr);
            out.put(name, new StringEntry(el.getTextContent(), formatted));
        }
        return out;
    }

    private static List<String> extractFormatTokens(String text) {
        List<String> tokens = new ArrayList<>();
        Matcher m = FORMAT_SPEC.matcher(text);
        while (m.find()) {
            String full = m.group(0);
            if ("%%".equals(full)) continue;
            tokens.add(full);
        }
        Collections.sort(tokens);
        return tokens;
    }

    @Test
    public void allEightLocalesHaveIdenticalKeysAndMatchingFormatSpecifiers() throws Exception {
        File resDir = new File(projectRoot(), "app/src/main/res");
        Map<String, Map<String, StringEntry>> all = new LinkedHashMap<>();
        for (String loc : LOCALES) {
            File f = new File(new File(resDir, loc), "strings.xml");
            all.put(loc, parseStrings(f));
        }

        Map<String, StringEntry> base = all.get("values");
        Set<String> baseKeys = new TreeSet<>(base.keySet());
        assertFalse("Base values/strings.xml should not be empty", baseKeys.isEmpty());

        for (String loc : LOCALES) {
            Map<String, StringEntry> cur = all.get(loc);
            Set<String> curKeys = new TreeSet<>(cur.keySet());
            if (!baseKeys.equals(curKeys)) {
                Set<String> missing = new TreeSet<>(baseKeys);
                missing.removeAll(curKeys);
                Set<String> extra = new TreeSet<>(curKeys);
                extra.removeAll(baseKeys);
                fail("Key mismatch in " + loc + "/strings.xml: missing=" + missing + ", extra=" + extra);
            }
            for (String key : baseKeys) {
                StringEntry b = base.get(key);
                StringEntry c = cur.get(key);
                assertEquals("formatted attribute mismatch for '" + key + "' in " + loc,
                        b.formatted, c.formatted);
                if (!b.formatted) continue;
                List<String> bFmt = extractFormatTokens(b.value);
                List<String> cFmt = extractFormatTokens(c.value);
                assertEquals("Format specifier mismatch for '" + key + "' in " + loc
                        + " (base=" + bFmt + ", " + loc + "=" + cFmt + ")", bFmt, cFmt);
            }
        }
    }

    @Test
    public void allRootTokensExistAndUseStringPlaceholdersOnly() throws Exception {
        File root = projectRoot();
        File baseXml = new File(root, "app/src/main/res/values/strings.xml");
        Map<String, StringEntry> base = parseStrings(baseXml);

        File rootJavaDir = new File(root, "app/src/main/java/com/thermalhunter/root");
        File[] files = rootJavaDir.listFiles((dir, name) -> name.endsWith(".java"));
        assertTrue("Expected root java sources in " + rootJavaDir, files != null && files.length > 0);

        Set<String> tkKeys = new LinkedHashSet<>();
        for (File f : files) {
            String src = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Matcher m = TK_CALL.matcher(src);
            while (m.find()) {
                tkKeys.add(m.group(1));
            }
        }
        assertFalse("Expected T.k(...) references in root sources", tkKeys.isEmpty());

        for (String key : tkKeys) {
            StringEntry entry = base.get(key);
            if (entry == null) {
                fail("T.k(\"" + key + "\") is missing from values/strings.xml");
            }
            if (!entry.formatted) continue;
            List<String> tokens = extractFormatTokens(entry.value);
            for (String tok : tokens) {
                assertTrue("Root token '" + key + "' uses non-%s placeholder '" + tok
                        + "' (L.tr passes String[] args, so use %N$s)", tok.endsWith("s"));
            }
        }

        // Also guard all r_* keys in values/strings.xml against non-%s placeholders.
        for (Map.Entry<String, StringEntry> e : base.entrySet()) {
            if (!e.getKey().startsWith("r_") || !e.getValue().formatted) continue;
            for (String tok : extractFormatTokens(e.getValue().value)) {
                assertTrue("String '" + e.getKey() + "' uses non-%s placeholder '" + tok
                        + "' (r_* tokens must use %N$s)", tok.endsWith("s"));
            }
        }
    }
}
