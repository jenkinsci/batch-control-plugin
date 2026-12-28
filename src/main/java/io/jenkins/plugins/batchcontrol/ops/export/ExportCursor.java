package io.jenkins.plugins.batchcontrol.ops.export;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Util;
import io.jenkins.plugins.batchcontrol.store.DurableFiles;
import io.jenkins.plugins.batchcontrol.store.PathCodec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * D-89: the cursors of one record export target, {@code export/targets/<encoded name>.xml}
 * (docs/DESIGN-RECORD-EXPORT.md section 4): per stream, the first month it reads and, per month
 * file, the byte offset of the next unread line with the hash of the line before it; the snapshot
 * pass still owed; the month a lost position is sent from again. Written atomically (a forced
 * temporary file moved into place).
 */
final class ExportCursor {

    /** The three streams, in merge-tie order. */
    static final String[] STREAMS = {"runs", "changes", "entities"};

    /** Where a stream stands in one month file. */
    record Pos(long offset, String hash) {
    }

    /** One stream: the first month read, and the position in each month file read so far. */
    static final class StreamCursor {
        YearMonth base;
        final TreeMap<YearMonth, Pos> files = new TreeMap<>();

        StreamCursor(YearMonth base) {
            this.base = base;
        }

        long offset(YearMonth month) {
            Pos p = files.get(month);
            return p == null ? 0 : p.offset();
        }

        StreamCursor copy() {
            StreamCursor c = new StreamCursor(base);
            c.files.putAll(files);
            return c;
        }
    }

    final String target;
    Instant createdAt;
    final Map<String, StreamCursor> streams = new LinkedHashMap<>();
    /** A snapshot pass is owed. */
    boolean snapshotPending;
    /** The pass sends open entities only (start point "from now"). */
    boolean snapshotOpenOnly;
    /** The pass sends closed entities whose last activity is in this month or later; {@code null}: every entity. */
    @CheckForNull
    YearMonth snapshotSince;
    /** The month a lost position is sent from again, until the target catches up. */
    @CheckForNull
    YearMonth positionLostFrom;

    ExportCursor(String target, Instant createdAt) {
        this.target = target;
        this.createdAt = createdAt;
    }

    StreamCursor stream(String name) {
        return streams.get(name);
    }

    ExportCursor copy() {
        ExportCursor c = new ExportCursor(target, createdAt);
        for (Map.Entry<String, StreamCursor> e : streams.entrySet()) {
            c.streams.put(e.getKey(), e.getValue().copy());
        }
        c.snapshotPending = snapshotPending;
        c.snapshotOpenOnly = snapshotOpenOnly;
        c.snapshotSince = snapshotSince;
        c.positionLostFrom = positionLostFrom;
        return c;
    }

    /** The cursor file of {@code target}: its name encoded by {@link PathCodec}, the one place that does. */
    static Path file(Path exportDir, String target) {
        return PathCodec.resolveUnder(exportDir.resolve("targets"), PathCodec.encode(target) + ".xml");
    }

    // ------------------------------------------------------------------ writing

    String toXml() {
        StringBuilder x = new StringBuilder("<?xml version='1.0' encoding='UTF-8'?>\n<exportCursor>\n");
        x.append("  <target>").append(Util.xmlEscape(target)).append("</target>\n");
        x.append("  <createdAt>").append(createdAt).append("</createdAt>\n");
        for (Map.Entry<String, StreamCursor> e : streams.entrySet()) {
            x.append("  <stream name=\"").append(e.getKey()).append("\" base=\"").append(e.getValue().base).append("\">\n");
            for (Map.Entry<YearMonth, Pos> f : e.getValue().files.entrySet()) {
                x.append("    <file month=\"").append(f.getKey()).append("\" offset=\"").append(f.getValue().offset())
                        .append("\" lastLineHash=\"").append(f.getValue().hash()).append("\"/>\n");
            }
            x.append("  </stream>\n");
        }
        if (snapshotPending) {
            x.append("  <snapshot openOnly=\"").append(snapshotOpenOnly).append('"');
            if (snapshotSince != null) {
                x.append(" since=\"").append(snapshotSince).append('"');
            }
            x.append("/>\n");
        }
        if (positionLostFrom != null) {
            x.append("  <positionLostFrom>").append(positionLostFrom).append("</positionLostFrom>\n");
        }
        return x.append("</exportCursor>\n").toString();
    }

    /** Writes the cursor atomically: a forced temporary file, moved into place. */
    void write(Path exportDir) throws IOException {
        Path file = file(exportDir, target);
        Path dir = file.getParent();
        if (dir == null) {
            throw new IOException("A cursor file needs a directory");
        }
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "cursor", ".tmp");
        boolean moved = false;
        try {
            DurableFiles.writeForced(tmp, toXml().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            DurableFiles.forceDirectory(dir);
        } finally {
            if (!moved) {
                Files.deleteIfExists(tmp);
            }
        }
    }

    static void delete(Path exportDir, String target) throws IOException {
        Files.deleteIfExists(file(exportDir, target));
    }

    // ------------------------------------------------------------------ reading

    /** Thrown for a cursor file that is not a cursor of this target. */
    static final class Unreadable extends Exception {
        private static final long serialVersionUID = 1L;

        Unreadable(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * The stored cursor of {@code target}, or {@code null} when there is no file.
     *
     * @throws Unreadable for a file that is not a cursor of this target
     */
    @CheckForNull
    static ExportCursor read(Path exportDir, String target) throws Unreadable {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file(exportDir, target));
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new Unreadable("cannot be read (" + e.getClass().getSimpleName() + ")");
        }
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setExpandEntityReferences(false);
            f.setXIncludeAware(false);
            DocumentBuilder b = f.newDocumentBuilder();
            b.setErrorHandler(null);
            Document d = b.parse(new ByteArrayInputStream(bytes));
            Element root = d.getDocumentElement();
            if (!"exportCursor".equals(root.getTagName())) {
                throw new Unreadable("is not a cursor");
            }
            // Compared exactly, without trimming (security-42 S-42-03): the name rule allows no
            // white space, and a cursor must name its own target letter for letter.
            String name = rawText(root, "target");
            if (!target.equals(name)) {
                throw new Unreadable("names another target");
            }
            String created = text(root, "createdAt");
            ExportCursor c = new ExportCursor(target, created == null ? Instant.EPOCH : Instant.parse(created));
            NodeList streams = root.getElementsByTagName("stream");
            for (int i = 0; i < streams.getLength(); i++) {
                Element s = (Element) streams.item(i);
                StreamCursor sc = new StreamCursor(YearMonth.parse(s.getAttribute("base")));
                NodeList files = s.getElementsByTagName("file");
                for (int j = 0; j < files.getLength(); j++) {
                    Element fe = (Element) files.item(j);
                    long offset = Long.parseLong(fe.getAttribute("offset"));
                    if (offset < 0) {
                        throw new Unreadable("has a negative offset");
                    }
                    sc.files.put(YearMonth.parse(fe.getAttribute("month")), new Pos(offset, fe.getAttribute("lastLineHash")));
                }
                c.streams.put(s.getAttribute("name"), sc);
            }
            for (String stream : STREAMS) {
                if (!c.streams.containsKey(stream)) {
                    throw new Unreadable("has no " + stream + " cursor");
                }
            }
            NodeList snapshot = root.getElementsByTagName("snapshot");
            if (snapshot.getLength() > 0) {
                Element s = (Element) snapshot.item(0);
                c.snapshotPending = true;
                c.snapshotOpenOnly = Boolean.parseBoolean(s.getAttribute("openOnly"));
                String since = s.getAttribute("since");
                c.snapshotSince = since == null || since.isEmpty() ? null : YearMonth.parse(since);
            }
            String lost = text(root, "positionLostFrom");
            c.positionLostFrom = lost == null ? null : YearMonth.parse(lost);
            return c;
        } catch (ParserConfigurationException | SAXException | IOException | RuntimeException e) {
            throw new Unreadable("is not a cursor (" + e.getClass().getSimpleName() + ")");
        }
    }

    @CheckForNull
    private static String text(Element root, String tag) {
        String t = rawText(root, tag);
        return t == null ? null : t.trim();
    }

    @CheckForNull
    private static String rawText(Element root, String tag) {
        NodeList l = root.getElementsByTagName(tag);
        return l.getLength() == 0 ? null : l.item(0).getTextContent();
    }
}
