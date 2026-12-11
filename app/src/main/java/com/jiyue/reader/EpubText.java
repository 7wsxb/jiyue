package com.jiyue.reader;

import android.text.Html;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Reads package metadata, spine documents and the optional cover. */
final class EpubText {
    private static final int METADATA_LIMIT = 2 * 1024 * 1024;
    private static final int CHAPTER_LIMIT = 4 * 1024 * 1024;
    private static final long TOTAL_LIMIT = 128L * 1024 * 1024;

    private final ZipFile archive;
    private long bytesRead;

    private EpubText(ZipFile archive) {
        this.archive = archive;
    }

    static String read(File file, ChapterWriter writer, String defaultTitle, File directory) throws IOException {
        try (ZipFile archive = new ZipFile(file)) {
            if (archive.size() > 50000) throw new IOException("EPUB 包含的文件过多。");
            EpubText epub = new EpubText(archive);
            PackageInfo info = epub.readPackage(defaultTitle);
            Set<String> encrypted = epub.encryptedPaths();
            epub.readChapters(writer, info, encrypted);
            epub.saveCover(directory, info, encrypted);
            return info.title;
        } catch (ZipException | XmlPullParserException | IllegalArgumentException e) {
            throw new IOException("无法解析 EPUB，请选择完整的电子书文件。", e);
        }
    }

    static void restoreCover(File source, File directory) throws IOException {
        try (ZipFile archive = new ZipFile(source)) {
            if (archive.size() > 50000) return;
            EpubText epub = new EpubText(archive);
            epub.saveCover(directory, epub.readPackage(""), epub.encryptedPaths());
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | XmlPullParserException | IllegalArgumentException ignored) {
            // A book imported by an earlier version already has a readable local copy.
        }
    }

    private byte[] entryBytes(String path, int limit) throws IOException {
        ZipEntry entry = archive.getEntry(path);
        if (entry == null || entry.isDirectory()) throw new IOException("EPUB 缺少文件：" + path);
        if (entry.getSize() > limit) throw new IOException("EPUB 中的单个章节或目录文件过大。");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = archive.getInputStream(entry)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) != -1) {
                BookImporter.checkInterrupted();
                bytesRead += count;
                if (out.size() + count > limit || bytesRead > TOTAL_LIMIT) {
                    throw new IOException("EPUB 正文超过可处理的大小。");
                }
                out.write(buffer, 0, count);
            }
        }
        return out.toByteArray();
    }

    private static XmlPullParser xml(byte[] data) throws XmlPullParserException {
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        if (parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        }
        parser.setInput(new ByteArrayInputStream(data), null);
        return parser;
    }

    private String packagePath() throws IOException, XmlPullParserException {
        XmlPullParser p = xml(entryBytes("META-INF/container.xml", METADATA_LIMIT));
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            BookImporter.checkInterrupted();
            if (p.getEventType() == XmlPullParser.START_TAG && "rootfile".equals(p.getName())) {
                String path = p.getAttributeValue(null, "full-path");
                if (path != null && !path.isEmpty()) {
                    if (archive.getEntry(path) != null) return path;
                    String decoded = resolvePath("", path);
                    if (archive.getEntry(decoded) != null) return decoded;
                }
            }
        }
        throw new IOException("EPUB 中找不到书籍目录。");
    }

    private Set<String> encryptedPaths() throws IOException, XmlPullParserException {
        Set<String> paths = new HashSet<>();
        if (archive.getEntry("META-INF/encryption.xml") != null) {
            XmlPullParser p = xml(entryBytes("META-INF/encryption.xml", METADATA_LIMIT));
            while (p.next() != XmlPullParser.END_DOCUMENT) {
                BookImporter.checkInterrupted();
                if (p.getEventType() == XmlPullParser.START_TAG && "CipherReference".equals(p.getName())) {
                    String ref = p.getAttributeValue(null, "URI");
                    if (ref != null) paths.add(resolvePath("", ref));
                }
            }
        }
        return paths;
    }

    private static final class PackageInfo {
        final String path;
        final Map<String, String> documents = new HashMap<>();
        final List<String> spine = new ArrayList<>();
        final Map<String, String> images = new HashMap<>();
        String title, coverImageId, legacyCoverId;

        PackageInfo(String path, String title) {
            this.path = path;
            this.title = title;
        }
    }

    private PackageInfo readPackage(String title) throws IOException, XmlPullParserException {
        PackageInfo info = new PackageInfo(packagePath(), title);
        XmlPullParser p = xml(entryBytes(info.path, METADATA_LIMIT));
        boolean foundTitle = false;
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            BookImporter.checkInterrupted();
            if (p.getEventType() != XmlPullParser.START_TAG) continue;
            switch (p.getName()) {
                case "title":
                    if (!foundTitle) {
                        String candidate = p.nextText().trim();
                        if (!candidate.isEmpty()) {
                            info.title = candidate;
                            foundTitle = true;
                        }
                    }
                    break;
                case "item":
                    String type = p.getAttributeValue(null, "media-type");
                    String id = p.getAttributeValue(null, "id");
                    String href = p.getAttributeValue(null, "href");
                    if (id == null || href == null) break;
                    if ("application/xhtml+xml".equals(type) || "text/html".equals(type)) {
                        info.documents.put(id, href);
                    } else if (type != null && type.startsWith("image/") && !"image/svg+xml".equals(type)) {
                        info.images.put(id, href);
                        String properties = p.getAttributeValue(null, "properties");
                        if (properties != null && Arrays.asList(properties.split("\\s+")).contains("cover-image")) {
                            info.coverImageId = id;
                        }
                    }
                    break;
                case "meta":
                    if ("cover".equals(p.getAttributeValue(null, "name"))) {
                        info.legacyCoverId = p.getAttributeValue(null, "content");
                    }
                    break;
                case "itemref":
                    if (!"no".equals(p.getAttributeValue(null, "linear"))) {
                        info.spine.add(p.getAttributeValue(null, "idref"));
                    }
                    break;
            }
        }
        return info;
    }

    private void readChapters(ChapterWriter writer, PackageInfo info, Set<String> encrypted) throws IOException {
        int section = 0;
        for (String id : info.spine) {
            String href = info.documents.get(id);
            if (href == null) continue; // For example, an image-only cover.
            String path = resolvePath(info.path, href);
            if (encrypted.contains(path)) throw new IOException("这本 EPUB 的正文已加密，无法导入。");
            byte[] data = entryBytes(path, CHAPTER_LIMIT);
            EpubChapter chapter = EpubChapter.parse(data);
            String text = chapter.body.toString().trim();
            if (text.isEmpty()) continue;
            section++;
            String heading = ChapterWriter.label(chapter.heading, chapter.documentTitle);
            writer.start(ChapterWriter.label(heading, "第 " + section + " 节"));
            writer.append(text);
        }
    }

    private void saveCover(File directory, PackageInfo info, Set<String> encrypted) throws IOException {
        String first = info.images.get(info.coverImageId);
        String legacy = info.images.get(info.legacyCoverId);
        if (first != null && saveImage(directory, info.path, first, encrypted)) return;
        if (legacy != null && !legacy.equals(first)) saveImage(directory, info.path, legacy, encrypted);
    }

    private boolean saveImage(File directory, String packagePath, String href, Set<String> encrypted) throws IOException {
        try {
            String path = resolvePath(packagePath, href);
            if (encrypted.contains(path)) return false;
            CoverThumbnail.write(directory, entryBytes(path, 6 * 1024 * 1024));
            return CoverThumbnail.file(directory).isFile();
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException | IllegalArgumentException ignored) {
            // An invalid or unsupported cover has no bearing on the imported text.
            return false;
        }
    }

    private static String resolvePath(String base, String href) throws IOException {
        try {
            URI relative = new URI(href.replace(" ", "%20"));
            if (relative.isAbsolute() || relative.getRawAuthority() != null) {
                throw new IOException("EPUB 章节引用了外部地址。");
            }
            String prefix = base.substring(0, base.lastIndexOf('/') + 1);
            String path = relative.getPath();
            if (path == null || path.isEmpty()) throw new IOException("EPUB 中有空的章节地址。");
            String combined = path.startsWith("/") ? path : prefix + path;
            ArrayDeque<String> parts = new ArrayDeque<>();
            for (String part : combined.split("/")) {
                if (part.isEmpty() || part.equals(".")) continue;
                if (part.equals("..")) {
                    if (parts.isEmpty()) throw new IOException("EPUB 中有无效的章节地址。");
                    parts.removeLast();
                } else {
                    parts.addLast(part);
                }
            }
            StringBuilder result = new StringBuilder();
            for (String part : parts) {
                if (result.length() > 0) result.append('/');
                result.append(part);
            }
            return result.toString();
        } catch (URISyntaxException e) {
            throw new IOException("EPUB 中的章节地址无效。", e);
        }
    }

    private static final class EpubChapter {
        final StringBuilder body = new StringBuilder();
        private final Map<String, String> entities = new HashMap<>();
        String documentTitle = "";
        String heading = "";

        static EpubChapter parse(byte[] data) throws IOException {
            EpubChapter chapter = new EpubChapter();
            try {
                chapter.readXml(xml(data));
                return chapter;
            } catch (XmlPullParserException e) {
                // Some older books put permissive HTML rather than XML in their spine.
                return fromHtml(data);
            }
        }

        private void readXml(XmlPullParser p) throws IOException, XmlPullParserException {
            int bodyDepth = -1, hiddenDepth = -1, headingDepth = -1, headingStart = 0;
            StringBuilder htmlTitle = new StringBuilder();
            boolean inTitle = false;
            int event;
            while ((event = p.nextToken()) != XmlPullParser.END_DOCUMENT) {
                BookImporter.checkInterrupted();
                if (hiddenDepth >= 0) {
                    if (event == XmlPullParser.END_TAG && p.getDepth() == hiddenDepth) hiddenDepth = -1;
                    continue;
                }
                if (event == XmlPullParser.START_TAG) {
                    String tag = p.getName().toLowerCase(Locale.ROOT);
                    if ("body".equals(tag)) bodyDepth = p.getDepth();
                    if ("title".equals(tag) && bodyDepth < 0) inTitle = true;
                    if (bodyDepth < 0) continue;
                    if (isHidden(tag) || p.getAttributeValue(null, "hidden") != null) {
                        hiddenDepth = p.getDepth();
                        continue;
                    }
                    if (isBlock(tag)) newLine();
                    if (heading.isEmpty() && headingDepth < 0 && isHeading(tag)) {
                        headingDepth = p.getDepth();
                        headingStart = body.length();
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    String tag = p.getName().toLowerCase(Locale.ROOT);
                    if (inTitle && "title".equals(tag)) {
                        documentTitle = htmlTitle.toString().trim();
                        inTitle = false;
                    }
                    if (bodyDepth < 0) continue;
                    if (p.getDepth() == headingDepth) {
                        heading = body.substring(headingStart).trim();
                        headingDepth = -1;
                    }
                    if (isBlock(tag)) newLine();
                    if (p.getDepth() == bodyDepth) bodyDepth = -1;
                } else if (event == XmlPullParser.TEXT || event == XmlPullParser.CDSECT
                        || event == XmlPullParser.ENTITY_REF) {
                    String value = p.getText();
                    if (value == null && event == XmlPullParser.ENTITY_REF) value = entity(p.getName());
                    if (value == null) continue;
                    if (inTitle && htmlTitle.length() < 200) htmlTitle.append(value);
                    if (bodyDepth >= 0) appendWords(value);
                }
            }
        }

        private void appendWords(String value) {
            for (int i = 0; i < value.length(); i++) {
                char ch = value.charAt(i);
                if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                    int len = body.length();
                    if (len > 0 && body.charAt(len - 1) != ' ' && body.charAt(len - 1) != '\n') {
                        body.append(' ');
                    }
                } else {
                    body.append(ch);
                }
            }
        }

        private void newLine() {
            int len = body.length();
            if (len > 0 && body.charAt(len - 1) == ' ') body.setLength(--len);
            if (len > 0 && body.charAt(len - 1) != '\n') body.append('\n');
        }

        private static boolean isHidden(String tag) {
            return "script".equals(tag) || "style".equals(tag) || "svg".equals(tag)
                    || "noscript".equals(tag) || "rt".equals(tag) || "rp".equals(tag);
        }

        private static boolean isHeading(String tag) {
            return tag.length() == 2 && tag.charAt(0) == 'h'
                    && tag.charAt(1) >= '1' && tag.charAt(1) <= '6';
        }

        private static boolean isBlock(String tag) {
            switch (tag) {
                case "p": case "div": case "section": case "article": case "br":
                case "li": case "blockquote": case "tr": case "hr": case "pre":
                    return true;
                default:
                    return isHeading(tag);
            }
        }

        @SuppressWarnings("deprecation")
        private String entity(String name) {
            if ("nbsp".equals(name)) return "\u00a0";
            String value = entities.get(name);
            if (value == null) {
                value = Html.fromHtml("&" + name + ";").toString();
                if (entities.size() < 128) entities.put(name, value);
            }
            return value;
        }

        @SuppressWarnings("deprecation")
        private static EpubChapter fromHtml(byte[] bytes) {
            String html = new String(bytes, StandardCharsets.UTF_8);
            html = html.replaceAll("(?is)<(head|script|style|svg|noscript)\\b[^>]*>.*?</\\1\\s*>", "");
            EpubChapter chapter = new EpubChapter();
            chapter.body.append(Html.fromHtml(html).toString().replace('\ufffc', ' '));
            return chapter;
        }
    }
}
