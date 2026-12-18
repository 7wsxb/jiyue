package com.jiyue.reader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.zip.CRC32;

/** Standalone JNI check. No Android service, audio device or network needed. */
public final class Smoke {
    static final String[] VOICES = {"yunlong", "guishu", "jialin", "linglan", "yaxin",
                                    "xiaoyan", "xiaozhang", "yifei", "shixiong", "shimei",
                                    "shixiong_22k", "shimei_22k"};
    static final int[] IDS = {10001, 10002, 10003, 20001, 20002, 50001, 50002, 50003,
                              100001, 100002, 100001, 100002};

    static final class Capture implements JiyueTts.Sink {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        long first;
        int blocks, last, peak;
        public boolean onPcm(short[] pcm, int start, int end) {
            if (blocks++ == 0) first = System.nanoTime();
            if (start < 0 || end <= start || end < last || pcm.length == 0) throw new AssertionError();
            last = end;
            for (short sample : pcm) {
                peak = Math.max(peak, Math.abs((int) sample));
                bytes.write(sample);
                bytes.write(sample >> 8);
            }
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(new File(args[0]).getAbsolutePath());
        HashSet<Long> checks = new HashSet<>();
        String text = "今天天气很好，我们一起去公园散步。\n他想了想说，我在这里等你回来。";
        for (int i = 0; i < VOICES.length; ++i) {
            String voice = VOICES[i];
            String suffix = IDS[i] >= 100001 ? ".jyt" : IDS[i] >= 50001 ? ".jyx" : ".jys";
            try (JiyueTts engine = new JiyueTts(IDS[i], new File(args[1], voice + suffix))) {
                int rate = engine.sampleRate();
                if (rate != (voice.endsWith("_22k") ? 22050 : 16000)) throw new AssertionError(voice);
                Capture data = new Capture();
                long start = System.nanoTime();
                if (!engine.speak(text, 1, 1, data)) throw new AssertionError();
                long done = System.nanoTime();
                if (data.last != text.length() || data.blocks < 3 || data.peak < 100 ||
                        data.bytes.size() < 32000) throw new AssertionError(voice);
                CRC32 crc = new CRC32();
                crc.update(data.bytes.toByteArray());
                if (!checks.add(crc.getValue())) throw new AssertionError("duplicate output");
                System.out.println(voice + " rate=" + rate + " first_ms=" + (data.first-start)/1000000 +
                    " compute_ms=" + (done-start)/1000000 + " audio_ms=" + data.bytes.size()*500L/rate +
                    " blocks=" + data.blocks + " peak=" + data.peak + " crc=" + crc.getValue());
                if (args.length > 2) {
                    try (FileOutputStream out = new FileOutputStream(new File(args[2], voice+".pcm"))) {
                        data.bytes.writeTo(out);
                    }
                }
                if (engine.speak("测试中止。", 1, 1, (p,a,b) -> false)) throw new AssertionError();
                String joined = "🌙天亮了。\u001f八点了。\u001f他去重庆银行。";
                int[] starts = {0, 7, 12};
                int[] heard = {-1};
                if (!engine.speak(joined, 1.5f, 1f, (pcm, a, b) -> {
                    if (heard[0] < 0 || starts[heard[0]] != a) ++heard[0];
                    if (heard[0] >= starts.length || starts[heard[0]] != a ||
                            b != (heard[0] == 2 ? joined.length() : starts[heard[0] + 1] - 1))
                        throw new AssertionError(voice + " range " + a + ".." + b);
                    return true;
                }) || heard[0] != 2) throw new AssertionError(voice + " joined speech");
            }
        }
    }
}
