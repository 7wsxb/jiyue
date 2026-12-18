package com.jiyue.reader;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;

import static com.jiyue.reader.TencentVoiceQuality.deviceScore;
import static com.jiyue.reader.TencentVoiceQuality.sampleRate;
import static com.jiyue.reader.TencentVoiceQuality.score;
import static org.junit.Assert.assertEquals;

public final class TencentVoiceQualityTest {
    @Test public void thresholdIsInclusiveAndAppliesToKnownSocScores() {
        assertEquals(16000, sampleRate(44));
        assertEquals(22050, sampleRate(45));
        assertEquals(44, score("MT6886", 3_000_000));
        assertEquals(45, score("MT6893Z", 0));
        assertEquals(45, score("sm7450", 0));
        assertEquals(16000, sampleRate(score("kirin9000SL", 0)));
        assertEquals(22050, sampleRate(score("tensor", 0)));
    }

    @Test public void recognizesAliasesAndTheSm8475FrequencyCorrection() {
        assertEquals(64, score("Qualcomm Technologies, Inc SM8650-AB", 0));
        assertEquals(49, score("Kona-IoT", 0));
        assertEquals(57, score("Samsung Exynos 2200", 0));
        assertEquals(54, score("Tensor G2", 0));
        assertEquals(35, score("T9300", 0));
        assertEquals(50, score("SM8475", 2_999_999));
        assertEquals(57, score("SM8475", 3_000_000));
    }

    @Test public void unlistedRevisionsUseTheirFamiliesAndMaxClock() {
        assertEquals(65, score("SM8675", 0));
        assertEquals(66, score("MT6992", 3_000_000));
        assertEquals(61, score("Kirin9040E", 3_000_000));
        assertEquals(64, score("Tensor G6", 3_000_000));
        assertEquals(38, score("T9400", 2_400_000));
        assertEquals(44, score("Exynos9999", 2_812_499));
        assertEquals(45, score("Exynos9999", 2_812_500));
        assertEquals(20, score("SDM999", 2_700_000));
        assertEquals(100, score("MT8500", 3_000_000));
    }

    @Test public void prefersKirinHardwareThenProcCpuInfoThenPublicSocThenHardware() {
        TencentVoiceQuality.CpuFiles qualcomm = path -> {
            assertEquals("/proc/cpuinfo", path);
            return reader("Hardware\t: Qualcomm Technologies, Inc SM8150\n");
        };
        assertEquals(48, deviceScore("kirin9000", "MT6993", qualcomm));
        assertEquals(38, deviceScore("qcom", "MT6993", qualcomm));
        assertEquals(68, deviceScore("qcom", "SM8150", path -> reader("Hardware: MT6993")));
        assertEquals(35, deviceScore("qcom", "MT6993", path -> reader("Hardware: T9300-Unisoc")));
        TencentVoiceQuality.CpuFiles denied = path -> { throw new SecurityException(); };
        assertEquals(68, deviceScore("qcom", "MT6993", denied));
        assertEquals(49, deviceScore("kona", "unknown", denied));
    }

    @Test public void highestCoreClockIncludesBothTimeInStatePaths() {
        Map<String, String> data = new HashMap<>();
        data.put("/proc/cpuinfo", "processor : 0\nprocessor : 1\nprocessor : 2\n");
        String cpu = "/sys/devices/system/cpu/";
        data.put(cpu + "cpu0/cpufreq/cpuinfo_max_freq", "1800000\n");
        data.put(cpu + "cpufreq/stats/cpu1/time_in_state", "2300000 1\n2900000 2\n");
        data.put(cpu + "cpu2/cpufreq/stats/time_in_state", "3000000 5\n2000000 1\n");
        TencentVoiceQuality.CpuFiles files = path -> {
            if (!data.containsKey(path)) throw new IOException();
            return reader(data.get(path));
        };
        assertEquals(57, deviceScore("qcom", "SM8475", files));
        data.remove(cpu + "cpu2/cpufreq/stats/time_in_state");
        assertEquals(48, deviceScore("exynos9999", "", files));
    }

    @Test public void unknownOrMalformedChipFallsBackToTheLowerRate() {
        assertEquals(0, score("", 0));
        assertEquals(1, score("unlisted", 0));
        assertEquals(0, score("unlisted", 3_000_000));
        assertEquals(16000, sampleRate(score("MT999999999999999", 3_000_000)));
        assertEquals(16000, sampleRate(deviceScore("unknown", "", path -> { throw new IOException(); })));
    }

    private static BufferedReader reader(String value) {
        return new BufferedReader(new StringReader(value));
    }
}
