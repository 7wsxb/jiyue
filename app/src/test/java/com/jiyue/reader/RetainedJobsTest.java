package com.jiyue.reader;

import android.content.Context;
import android.net.Uri;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
@LooperMode(LooperMode.Mode.PAUSED)
public class RetainedJobsTest {
    private static class Observer implements PendingBook.Listener {
        final List<String> events = new ArrayList<>();
        @Override public void preview(PendingBook task) { events.add("preview"); }
        @Override public void finished(PendingBook task) { events.add("finish"); }
        @Override public void cacheFailed(Book book) { events.add("cache"); }
    }

    @Test public void openingCompletedBetweenScreensGoesToReplacementOnce() throws Exception {
        PendingBook task = PendingBook.stored(RuntimeEnvironment.getApplication(), "invalid");
        Observer first = new Observer(), next = new Observer();
        task.attach(first);
        task.detach(first);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (task.error == null && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        assertNotNull(task.error);
        task.attach(next);
        task.attach(next);
        assertTrue(first.events.isEmpty());
        assertEquals(Collections.singletonList("finish"), next.events);
    }

    @Test public void cancellationRejectsQueuedPreviewCompletionAndLateAttachment() {
        PendingBook task = PendingBook.stored(RuntimeEnvironment.getApplication(), "invalid");
        Observer observer = new Observer();
        task.attach(observer);
        task.firstPage("link", "序", "正文", 0);
        task.ready(Book.openingPage("序", 2), 0, "正文");
        task.cancel();
        task.attach(observer);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(observer.events.isEmpty());
        assertNull(task.pageText);
        assertNull(task.book);
    }

    @Test public void fileImportDefersResultUntilResumedAndDoesNotRepeatIt() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Uri document = Uri.parse("content://example.test/sources");
        Shadows.shadowOf(app.getContentResolver()).registerInputStreamSupplier(document,
                () -> new ByteArrayInputStream("invalid json".getBytes(StandardCharsets.UTF_8)));
        SourceFileJob job = new SourceFileJob(app, document);
        List<String> outcomes = new ArrayList<>();
        job.attach((result, error) -> fail("Detached listener received an import result"));
        job.detach();
        job.start();
        job.join(5000);
        assertFalse(job.isAlive());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        job.attach((result, error) -> {
            assertNull(result);
            assertNotNull(error);
            outcomes.add(error);
        });
        job.attach((result, error) -> fail("Repeated result"));
        assertEquals(1, outcomes.size());
    }
}
