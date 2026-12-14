package com.jiyue.reader;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

final class SourceImportText {
    static final int MAX_BYTES = 1024 * 1024;

    private SourceImportText() { }

    static String read(InputStream in) throws IOException {
        return read(in, Long.MAX_VALUE);
    }

    private static String read(InputStream in, long deadline) throws IOException {
        byte[] bytes = NovelSearch.read(in, MAX_BYTES, deadline);
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return text.startsWith("\uFEFF") ? text.substring(1) : text;
        } catch (CharacterCodingException invalid) {
            throw new IOException("书源 JSON 需要使用 UTF-8 编码。", invalid);
        }
    }

    static URI address(String value) {
        String link = value.trim();
        if (link.isEmpty()) throw new IllegalArgumentException("请先粘贴书源网址。");
        if (link.startsWith("//")) link = "https:" + link;
        else if (!link.matches("^[A-Za-z][A-Za-z0-9+.-]*://.*")) link = "https://" + link;
        try {
            return checked(URI.create(link));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("请输入有效的 HTTPS 网址。", invalid);
        }
    }

    private static URI checked(URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawAuthority().endsWith(":") || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("请输入有效的 HTTPS 网址。");
        }
        String link = uri.normalize().toASCIIString();
        int hash = link.indexOf('#');
        return hash < 0 ? URI.create(link) : URI.create(link.substring(0, hash));
    }

    private static URI redirect(URI previous, String location) throws IOException {
        if (location != null && !location.trim().isEmpty()) {
            try {
                String next = location.trim();
                // URI.resolve drops the last path component for query-only references.
                URI target = next.startsWith("?") ? URI.create(siteAddress(previous) + next) : previous.resolve(next);
                return checked(target);
            } catch (IllegalArgumentException invalid) {
                throw new IOException("书源链接需要跳转至有效的 HTTPS 网址。", invalid);
            }
        }
        throw new IOException("书源链接的跳转地址无效。");
    }

    static String siteAddress(URI uri) {
        String link = uri.toASCIIString();
        int query = link.indexOf('?');
        return query < 0 ? link : link.substring(0, query);
    }

    static final class Download {
        final URI address;
        final String json;

        Download(URI address, String json) {
            this.address = address;
            this.json = json;
        }
    }

    static Download fetch(URI address) throws IOException {
        return fetch(address, uri -> (HttpURLConnection) uri.toURL().openConnection());
    }

    interface Connections {
        HttpURLConnection open(URI uri) throws IOException;
    }

    static Download fetch(URI address, Connections connections) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        for (int hop = 0; hop <= 5; hop++) {
            if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
                throw new InterruptedIOException("读取书源链接已中断或超时。");
            }
            HttpURLConnection connection = connections.open(address);
            try {
                int remaining = (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(Math.min(6000, remaining));
                connection.setReadTimeout(Math.min(6000, remaining));
                connection.setRequestProperty("Accept", "application/json, text/plain, text/html;q=0.8");
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    address = redirect(address, connection.getHeaderField("Location"));
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("书源链接返回 HTTP " + status + "。");
                try (BufferedInputStream in = new BufferedInputStream(connection.getInputStream())) {
                    // HTML only needs its opening tag; avoid downloading a site's entire homepage.
                    in.mark(512);
                    int first = in.read();
                    if (first == 0xEF && in.read() == 0xBB && in.read() == 0xBF) first = in.read();
                    for (int n = 0; n < 480 && (first == ' ' || first == '\r' || first == '\n' || first == '\t'); n++) {
                        first = in.read();
                    }
                    if (first == '<') return new Download(address, null);
                    in.reset();
                    if (connection.getContentLengthLong() > MAX_BYTES) throw new IOException("书源 JSON 超过 1 MiB。");
                    return new Download(address, read(in, deadline));
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("书源链接跳转次数过多。");
    }
}
