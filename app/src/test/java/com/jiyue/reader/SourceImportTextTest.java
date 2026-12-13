package com.jiyue.reader;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class SourceImportTextTest {
    private static final URI LINK = URI.create("https://rules.example/import.json?old=1");

    @Test public void fileAndResponseUseTheSameUtf8AndSizeLimits() throws Exception {
        String rule = "{\"name\":\"书库\"}";
        assertEquals(rule, SourceImportText.read(stream("\uFEFF" + rule)));
        assertThrows(IOException.class, () -> SourceImportText.read(new ByteArrayInputStream(new byte[]{(byte) 0xff})));
        assertThrows(IOException.class, () -> SourceImportText.read(new ByteArrayInputStream(new byte[SourceImportText.MAX_BYTES + 1])));
    }

    @Test public void pastedAddressAcceptsBareDomainsAndPreservesConfigurationQuery() {
        URI address = SourceImportText.address(" rules.example:8443/lib/../import?q=https://elsewhere.example/#section ");
        assertEquals("https://rules.example:8443/import?q=https://elsewhere.example/", address.toString());
        assertEquals("https://rules.example:8443/import", SourceImportText.siteAddress(address));
        for (String invalid : Arrays.asList("http://rules.example/", "file:/rules", "https:/rules",
                "https://user@rules.example/", "https://rules.example:0/")) {
            assertThrows(IllegalArgumentException.class, () -> SourceImportText.address(invalid));
        }
    }

    @Test public void remoteJsonFollowsRelativeRedirectAndRetainsTheFileForQueryRedirects() throws Exception {
        List<URI> requested = new ArrayList<>();
        String rules = "[{\"name\":\"书库\"}]";
        SourceImportText.Download result = SourceImportText.fetch(LINK, uri -> {
            requested.add(uri);
            switch (requested.size()) {
                case 1: return new Response(uri, 302, "v2/rules.json", "");
                case 2: return new Response(uri, 307, "?token=abc#ignored", "");
                default: return new Response(uri, 200, null, "\uFEFF" + rules);
            }
        });
        assertEquals(Arrays.asList(LINK, URI.create("https://rules.example/v2/rules.json"),
                URI.create("https://rules.example/v2/rules.json?token=abc")), requested);
        assertEquals(requested.get(2), result.address);
        assertEquals(rules, result.json);
    }

    @Test public void htmlResponseUsesFinalWebsiteAndDoesNotParseMarkupAsJson() throws Exception {
        SourceImportText.Download site = SourceImportText.fetch(LINK, uri -> uri.equals(LINK)
                ? new Response(uri, 301, "https://books.example/zh/", "")
                : new Response(uri, 200, null, "\uFEFF \n <!doctype html><title>书库</title>"));
        assertEquals("https://books.example/zh/", site.address.toString());
        assertNull(site.json);
    }

    @Test public void failsOnUnusableResponseOrRedirectBeforeFollowingAnUnsafeScheme() {
        for (String target : Arrays.asList("http://other.example/", "file:/rules", null)) {
            assertThrows(IOException.class, () -> SourceImportText.fetch(LINK, uri -> {
                assertEquals(LINK, uri);
                return new Response(uri, 302, target, "");
            }));
        }
        assertThrows(IOException.class, () -> SourceImportText.fetch(LINK, uri -> new Response(uri, 302, "/again", "")));
        assertThrows(IOException.class, () -> SourceImportText.fetch(LINK, uri -> new Response(uri, 404, null, "")));
    }

    private static ByteArrayInputStream stream(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    private static final class Response extends HttpURLConnection {
        final String location, body;

        Response(URI uri, int status, String location, String body) throws IOException {
            super(uri.toURL());
            responseCode = status;
            this.location = location;
            this.body = body;
        }

        @Override public int getResponseCode() { return responseCode; }
        @Override public String getHeaderField(String name) { return "Location".equalsIgnoreCase(name) ? location : null; }
        @Override public InputStream getInputStream() { return stream(body); }
        @Override public void disconnect() { }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() { }
    }
}
