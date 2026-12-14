package com.jiyue.reader;

import android.content.DialogInterface;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w412dp-h850dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class OnlineBookFlowTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final CountDownLatch directoryRequested = new CountDownLatch(1);
    private final CountDownLatch allowDirectory = new CountDownLatch(1);
    private SSLServerSocket server;
    private Thread siteThread;
    private volatile IOException serverError;
    private SSLSocketFactory previousFactory;
    private ActivityController<MainActivity> controller;
    private MainActivity activity;

    @After public void close() throws Exception {
        allowDirectory.countDown();
        try {
            if (controller != null) controller.pause().stop().destroy();
        } finally {
            if (previousFactory != null) HttpsURLConnection.setDefaultSSLSocketFactory(previousFactory);
            if (server != null) server.close();
            if (siteThread != null) siteThread.join(5000);
        }
    }

    @Test public void searchTwoSourcesSelectEditionRotateDuringDownloadAndReopenFromShelfOffline() throws Exception {
        startSite();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        String site = "https://127.0.0.1:" + server.getLocalPort() + "/";
        for (NovelSearch.Source source : NovelSearch.loadSources(activity)) {
            if (source.id.equals("so-2")) NovelSearch.saveSource(activity, source, site + "shuhaige/", true);
            if (source.id.equals("so-10")) NovelSearch.saveSource(activity, source, site, true);
        }

        click("搜索书名或作者");
        ((EditText) view(EditText.class::isInstance)).setText("林舟");
        click("搜索");
        await(() -> label("找到 2 条结果") != null);
        assertTrue(requests.contains("POST /shuhaige/search.html"));
        assertTrue(requests.contains("POST /s.php"));
        ListView results = (ListView) view(ListView.class::isInstance);
        assertEquals(2, results.getCount());
        assertEquals("2 / 2 个书源成功  ▾", results.getItemAtPosition(1));
        chooseFirst(results);
        ActionSheet details = (ActionSheet) ShadowDialog.getLatestDialog();
        RadioGroup editions = (RadioGroup) find(details.getWindow().getDecorView(), RadioGroup.class::isInstance);
        assertEquals(2, editions.getChildCount());
        RadioButton chosen = (RadioButton) find(editions, v -> v instanceof RadioButton
                && ((RadioButton) v).getText().toString().startsWith("笔趣阁365"));
        assertNotNull(chosen);
        editions.check(chosen.getId());
        details.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
        assertTrue(directoryRequested.await(5, TimeUnit.SECONDS));
        controller.recreate();
        activity = controller.get();
        allowDirectory.countDown();

        await(() -> label("第一章 出港") != null);
        Library shelf = new Library(activity);
        Book book = Book.load(activity, shelf.active());
        assertEquals("海上来信", book.title);
        assertEquals(2, book.chapterCount());
        assertEquals("木舟驶出港口。", book.readChapter(0));
        assertEquals("灯塔亮起来了。", book.readChapter(1));
        assertEquals(5, requests.size());

        server.close();
        activity.onBackPressed();
        idle();
        controller.pause().stop().destroy();
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        ListView books = (ListView) view(ListView.class::isInstance);
        assertEquals(1, books.getCount());
        chooseFirst(books);
        await(() -> label("第一章 出港") != null);
        assertEquals(book.id, new Library(activity).active());
    }

    private void startSite() throws Exception {
        File keys = new File(temporary.getRoot(), "site.p12");
        String password = "test-only";
        // Generate a fresh localhost identity for this test. The client trusts only that certificate.
        String keytool = new File(System.getProperty("java.home"), "bin/keytool").getPath();
        Process generate = new ProcessBuilder(keytool, "-genkeypair", "-alias", "site", "-keystore",
                keys.getPath(), "-storetype", "PKCS12", "-storepass", password, "-keypass", password,
                "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext",
                "SAN=ip:127.0.0.1", "-validity", "2").redirectErrorStream(true).start();
        String result = read(generate.getInputStream());
        assertEquals(result, 0, generate.waitFor());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keys)) { store.load(in, password.toCharArray()); }
        KeyManagerFactory key = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        key.init(store, password.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(key.getKeyManagers(), trust.getTrustManagers(), null);
        server = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        siteThread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(10000);
                    respond(socket);
                } catch (IOException error) {
                    if (!server.isClosed()) serverError = error;
                    return;
                }
            }
        }, "novel-fixture-site");
        siteThread.start();
        previousFactory = HttpsURLConnection.getDefaultSSLSocketFactory();
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.getSocketFactory());
    }

    private void respond(Socket socket) throws IOException {
        BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String[] request = input.readLine().split(" ");
        String method = request[0], path = request[1];
        requests.add(method + " " + path);
        String header;
        int length = 0;
        while ((header = input.readLine()) != null && !header.isEmpty()) {
            if (header.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                length = Integer.parseInt(header.substring(15).trim());
            }
        }
        char[] form = new char[length];
        int offset = 0, count;
        while (offset < length && (count = input.read(form, offset, length - offset)) >= 0) offset += count;
        String body = URLDecoder.decode(new String(form, 0, offset), "UTF-8");
        String html = null;
        if (path.equals("/shuhaige/search.html") && method.equals("POST") && body.contains("searchkey=林舟")) {
            html = "<div id=sitembox><dl><dd><h3><a href='/other/'>海上来信</a></h3></dd>"
                    + "<dd></dd><dd><span>作者：林舟</span></dd></dl></div>";
        } else if (path.equals("/s.php") && method.equals("POST") && body.contains("s=林舟")) {
            html = "<div class=menu><div><ul><li><span class=name><a href='/book/7/'>海上来信</a></span>"
                    + "<span class=zuo><a>林舟</a></span></li></ul></div></div>";
        } else if (path.equals("/newbook/7/") && method.equals("GET")) {
            directoryRequested.countDown();
            try {
                if (allowDirectory.await(6, TimeUnit.SECONDS)) {
                    html = "<div class=menu><div class=border><ul><li><a href='/one'>第一章 出港</a></li>"
                            + "<li><a href='/two'>第二章 归航</a></li></ul></div></div>";
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        } else if (path.equals("/one") || path.equals("/two")) {
            boolean first = path.equals("/one");
            html = "<div id=neirong><h1>" + (first ? "第一章 出港" : "第二章 归航")
                    + "</h1><div id=txt>" + (first ? "木舟驶出港口。" : "灯塔亮起来了。") + "</div></div>";
        }
        byte[] data = (html == null ? "" : html).getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + (html == null ? "404 Not Found" : "200 OK")
                + "\r\nContent-Type: text/html; charset=UTF-8\r\nContent-Length: " + data.length + "\r\nConnection: close\r\n\r\n";
        OutputStream output = socket.getOutputStream();
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    private static String read(InputStream input) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return bytes.toString("UTF-8");
        }
    }

    private void chooseFirst(ListView list) {
        list.performItemClick(list.getAdapter().getView(0, null, list), 0, 0);
        idle();
    }

    private static void idle() { shadowOf(Looper.getMainLooper()).idle(); }

    private void await(BooleanSupplier predicate) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        do {
            idle();
            if (serverError != null) throw new AssertionError("测试站点未完成请求", serverError);
            if (predicate.getAsBoolean()) return;
            Thread.sleep(15);
        } while (System.nanoTime() < end);
        fail("等待界面超时，已收到的请求为 " + requests);
    }

    private void click(String name) {
        View target = label(name);
        assertNotNull(name, target);
        assertTrue(name, target.performClick());
        idle();
    }

    private View label(String text) {
        return view(v -> text.contentEquals(String.valueOf(v.getContentDescription()))
                || (v instanceof TextView && text.contentEquals(((TextView) v).getText())));
    }

    private View view(Predicate<View> test) {
        return find(activity.findViewById(android.R.id.content), test);
    }

    private static View find(View view, Predicate<View> test) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (test.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), test);
                if (found != null) return found;
            }
        }
        return null;
    }
}
