package com.jiyue.reader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/** Standalone JNI binding. The caller loads libjiyue_tts and owns one active voice. */
public final class JiyueTts implements AutoCloseable {
    public interface Sink {
        /** Mono PCM16 at 16 kHz. Return false to stop. Offsets index the source string. */
        boolean onPcm(short[] pcm, int startUtf16, int endUtf16);
    }

    private long model;
    private boolean busy;

    public JiyueTts(int id, File file) throws IOException {
        this(id, map(file));
    }

    /** Load the remaining bytes of a mapped APK asset. Native code owns its copy. */
    public JiyueTts(int id, ByteBuffer packed) throws IOException {
        if (!packed.isDirect() || packed.remaining() < 16)
            throw new IOException("A direct voice model buffer is required");
        model = open(id, packed.slice());
        if (model == 0) throw new IOException("Invalid or mismatched voice model for " + id);
    }

    private static ByteBuffer map(File file) throws IOException {
        try (FileInputStream input = new FileInputStream(file)) {
            FileChannel channel = input.getChannel();
            return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
        }
    }

    /** Blocking. Use a worker thread. False means the sink cancelled. */
    public synchronized boolean speak(String text, float speed, float volume, Sink sink) {
        if (model == 0 || busy) throw new IllegalStateException("Closed or busy voice");
        if (sink == null || text.indexOf(0) >= 0) throw new IllegalArgumentException();
        busy = true;
        try {
            int rc = render(model, text.getBytes(StandardCharsets.UTF_8), speed, volume, sink);
            if (rc < 0) throw new IllegalArgumentException("Synthesis failed (" + rc + ")");
            return rc == 0;
        } finally {
            busy = false;
        }
    }

    @Override public synchronized void close() {
        if (busy) throw new IllegalStateException("Cancel by returning false from onPcm");
        if (model != 0) release(model);
        model = 0;
    }

    private static native long open(int id, ByteBuffer packed);
    private static native void release(long model);
    private static native int render(long model, byte[] utf8, float speed, float volume, Sink sink);
}
