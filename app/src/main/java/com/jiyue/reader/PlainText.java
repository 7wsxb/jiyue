package com.jiyue.reader;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

final class PlainText {
    private static final Pattern HEADING = Pattern.compile(
            "^(?:第[零〇一二两三四五六七八九十百千万0-9０-９]+[章节卷回部篇](?:.{0,70})"
                    + "|(?:序章|序言|楔子|引子|尾声|后记|番外)(?:$|[\\s：:　].*)"
                    + "|chapter\\s+(?:\\d+|[ivxlcdm]+)\\b.*)$", Pattern.CASE_INSENSITIVE);

    static void read(File file, ChapterWriter writer) throws IOException {
        int a, b, c;
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(file))) {
            a = in.read();
            b = in.read();
            c = in.read();
        }
        Charset charset = StandardCharsets.UTF_8;
        int skip = 0;
        if (a == 0xff && b == 0xfe) {
            charset = StandardCharsets.UTF_16LE;
            skip = 2;
        } else if (a == 0xfe && b == 0xff) {
            charset = StandardCharsets.UTF_16BE;
            skip = 2;
        } else if (a == 0xef && b == 0xbb && c == 0xbf) {
            skip = 3;
        } else if (!validUtf8(file)) {
            charset = Charset.forName("GB18030");
        }
        try (FileInputStream in = new FileInputStream(file)) {
            for (int i = 0; i < skip; i++) in.read();
            try (Reader reader = new InputStreamReader(in, charset.newDecoder())) {
                readLines(reader, writer);
            }
        } catch (CharacterCodingException e) {
            throw new IOException("无法识别 TXT 编码。请将文件另存为 UTF-8 后重试。", e);
        }
    }

    private static boolean validUtf8(File file) throws IOException {
        try (Reader reader = new InputStreamReader(new FileInputStream(file),
                StandardCharsets.UTF_8.newDecoder())) {
            char[] probe = new char[8192];
            while (reader.read(probe) != -1) BookImporter.checkInterrupted();
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static void readLines(Reader reader, ChapterWriter writer) throws IOException {
        char[] buffer = new char[8192];
        StringBuilder line = new StringBuilder();
        boolean longLine = false;
        boolean lastWasCr = false;
        int count;
        while ((count = reader.read(buffer)) != -1) {
            BookImporter.checkInterrupted();
            for (int i = 0; i < count; i++) {
                char ch = buffer[i];
                if (ch == '\0') throw new IOException("文件含有非文本数据，请选择 TXT 或 EPUB 文件。");
                if (ch == '\n' && lastWasCr) {
                    lastWasCr = false;
                    continue;
                }
                lastWasCr = ch == '\r';
                if (ch == '\r' || ch == '\n') {
                    appendLine(writer, line, longLine);
                    writer.append("\n");
                    longLine = false;
                } else {
                    line.append(ch);
                    if (line.length() >= buffer.length) {
                        writer.append(line);
                        line.setLength(0);
                        longLine = true;
                    }
                }
            }
        }
        appendLine(writer, line, longLine);
    }

    private static void appendLine(ChapterWriter writer, StringBuilder line, boolean longLine) throws IOException {
        if (!longLine && line.length() > 0 && line.length() <= 100) {
            String title = line.toString().replace('　', ' ').trim();
            if (HEADING.matcher(title).matches()) writer.start(title);
        }
        writer.append(line);
        line.setLength(0);
    }
}
