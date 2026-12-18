package com.jiyue.reader;

import android.os.Build;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offline choice between the two bundled Tencent models. No SDK or cloud overrides. */
final class TencentVoiceQuality {
    private TencentVoiceQuality() {}

    // Initialize only on the first preview or synthesis worker. Both use the same model.
    private static final class Device {
        static final int RATE = sampleRate(deviceScore(Build.HARDWARE,
                Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : "",
                path -> Files.newBufferedReader(Paths.get(path))));
    }

    static int sampleRate() { return Device.RATE; }

    // VoiceAI arm64 build 25be9fd, 0x63e724..0x63e730.
    static int sampleRate(int score) { return score < 45 ? 16000 : 22050; }

    interface CpuFiles {
        BufferedReader open(String path) throws IOException;
    }

    private static final Pattern UNISOC = Pattern.compile("(T\\d+|SC\\d+[A-Z]+\\d*)-Unisoc");
    private static final Pattern MT = Pattern.compile("MT(\\d+)[A-Za-z]*");
    private static final Pattern QUALCOMM = Pattern.compile("MSM[0-9A-Z]+|(?:SDM|APQ|SM)\\d+[A-Z]*");
    private static final String QCOM_PREFIX = "Qualcomm Technologies, Inc ";
    private static final String CPU_PATH = "/sys/devices/system/cpu/";

    // 0x51dedc checks hardware, then the Hardware line, ro.soc.model and hardware again.
    static int deviceScore(String hardware, String soc, CpuFiles files) {
        String model = hardware == null ? "" : hardware;
        boolean preferHardware = model.startsWith("kirin") || model.startsWith("hi");
        String fromProc = "";
        int processors = 0;
        try (BufferedReader reader = files.open("/proc/cpuinfo")) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("processor")) processors++;
                if (fromProc.isEmpty() && line.startsWith("Hardware")) {
                    Matcher unisoc = UNISOC.matcher(line);
                    int at = line.indexOf(QCOM_PREFIX);
                    Matcher mt = MT.matcher(line);
                    if (unisoc.find()) fromProc = unisoc.group(1);
                    else if (at >= 0) fromProc = line.substring(at + QCOM_PREFIX.length());
                    else if (mt.find()) fromProc = mt.group();
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Restricted devices still expose public Build fields.
        }
        if (!preferHardware) {
            if (!fromProc.isEmpty()) model = fromProc;
            else if (soc != null && !soc.isEmpty() && !"unknown".equalsIgnoreCase(soc)) model = soc;
        }
        int cores = Math.max(processors, 1);
        return score(model, () -> maxFrequency(files, cores));
    }

    // 0x51186c uses the maximum kHz over the processor entries, with two stats paths.
    private static int maxFrequency(CpuFiles files, int cores) {
        int max = 0;
        for (int i = 0; i < cores; i++) {
            String path = CPU_PATH + "cpu" + i + "/cpufreq/";
            int khz = readFrequency(files, path + "cpuinfo_max_freq");
            if (khz == 0) khz = readFrequency(files, CPU_PATH + "cpufreq/stats/cpu" + i + "/time_in_state");
            if (khz == 0) khz = readFrequency(files, path + "stats/time_in_state");
            max = Math.max(max, khz);
        }
        return max;
    }

    private static int readFrequency(CpuFiles files, String path) {
        int max = 0;
        try (BufferedReader reader = files.open(path)) {
            String line;
            while ((line = reader.readLine()) != null) {
                int end = 0;
                while (end < line.length() && Character.isDigit(line.charAt(end))) end++;
                if (end > 0) max = Math.max(max, Integer.parseInt(line.substring(0, end)));
            }
        } catch (IOException | SecurityException | NumberFormatException ignored) {
            // Try the next frequency source if this entry is missing or unreadable.
        }
        return max;
    }

    static int score(String model, int khz) { return score(model, () -> khz); }

    private static int score(String raw, IntSupplier maxKhz) {
        if (raw == null || raw.isEmpty()) return 0;
        String model = raw.toUpperCase(Locale.ROOT).replace(" ", "");
        Matcher mt = MT.matcher(model);
        Matcher qcom = QUALCOMM.matcher(model);
        if (mt.find()) model = mt.group();
        else if (qcom.find()) model = qcom.group();
        else if (model.startsWith("SAMSUNG")) model = model.substring(7);

        if ("SM8475".equals(model) && maxKhz.getAsInt() < 3_000_000) return 50;
        Integer known = SCORES.get(model);
        if (known != null) return known;
        try {
            int value = estimate(model, Math.max(0, maxKhz.getAsInt()));
            return Math.min(100, Math.max(0, value));
        } catch (NumberFormatException invalidModel) {
            return 0;
        }
    }

    // Offline fallbacks from 0x511e34..0x512f28. Clock frequencies are in kHz.
    private static int estimate(String model, int khz) {
        if (model.equals("QCOM") || model.startsWith("SM") || model.startsWith("SDM")
                || model.startsWith("MSM") || model.startsWith("APQ")) {
            if (khz <= 2_700_000 && model.matches("(SDM|MSM|APQ)\\d+.*")) {
                return Math.max(1, (khz - 1_500_000) / 60_000);
            }
            Matcher sm = Pattern.compile("SM(\\d)(\\d{3,})").matcher(model);
            if (sm.find()) {
                int tail = Integer.parseInt(sm.group(2));
                int adjustment = Integer.compare(tail % 100, 50);
                for (int i = 0; i <= 3 && tail >= 100; i++, tail -= 100) {
                    Integer base = SCORES.get("SM" + sm.group(1) + (tail / 100 * 100 + 50));
                    if (base != null) return base + adjustment + 2 * i;
                }
            }
            if (khz < 2_000_000) return 1;
            return khz > 4_000_000 ? 0 : interpolate(khz, 2_000_000, 2_000_000, 1, 40);
        }
        if (model.startsWith("MT")) {
            if (khz < 2_000_000) return 1;
            Matcher mt = MT.matcher(model);
            if (!mt.find()) return 0;
            int number = Integer.parseInt(mt.group(1));
            for (int i = 0; i < 10; i++) {
                Integer base = SCORES.get("MT" + (number - i));
                if (base != null) return base + i;
            }
            if (number >= 8000 && number < 9000) {
                return interpolate(khz, 2_001_000, 49_000, SCORES.get("MT8166"), SCORES.get("MT8789"));
            }
            if (number <= 7000 && (number >= 6830 || khz > 2_200_000)) {
                return interpolate(khz, 2_200_000, 2_010_000, SCORES.get("MT6833"), SCORES.get("MT6993"));
            }
            return interpolate(khz, 2_000_000, 200_000, 1, SCORES.get("MT6833"));
        }
        if (model.startsWith("KIRIN") || model.matches("HI\\d+.*")) {
            if (khz < 2_000_000) return 1;
            Matcher kirin = Pattern.compile("KIRIN(\\d+)([A-Z]*)").matcher(model);
            if (kirin.find()) {
                int number = Integer.parseInt(kirin.group(1));
                int adjustment = kirin.group(2).matches("E|L|SL") ? -2 : 0;
                for (int i = 0; i <= 3 && number >= 100; i++, number -= 10) {
                    Integer base = SCORES.get("KIRIN" + number);
                    if (base != null) return base + adjustment + i * 3;
                }
            }
            return khz >= 2_300_000 ? SCORES.get("KIRIN9010") + (khz - 2_300_000) / 50_000
                    : interpolate(khz, 2_000_000, 1_130_000, 1, SCORES.get("KIRIN9000"));
        }
        if (model.startsWith("EXYNOS") || model.startsWith("S5E")) {
            if (khz < 2_000_000) return 1;
            return khz > 4_000_000 ? 0 : interpolate(khz, 2_000_000, 1_300_000,
                    SCORES.get("EXYNOS7880"), SCORES.get("EXYNOS2600"));
        }
        if (model.startsWith("TENSOR") || model.startsWith("GS")) {
            if (khz < 2_000_000) return 1;
            Matcher tensor = Pattern.compile("TENSORG(\\d+)").matcher(model);
            if (tensor.find()) {
                int number = Integer.parseInt(tensor.group(1));
                for (int i = 0; i <= 4 && number >= 1; i++, number--) {
                    Integer base = SCORES.get("TENSORG" + number);
                    if (base != null) return base + i * 2;
                }
            }
            return interpolate(khz, 2_802_000, 980_000, SCORES.get("TENSOR"), SCORES.get("TENSORG5"));
        }
        if (Pattern.compile("T\\d+|SC\\d+[A-Z]+\\d*").matcher(model).find()) {
            if (khz < 1_800_000) return 1;
            Matcher unisoc = Pattern.compile("T(\\d+)").matcher(model);
            if (unisoc.find()) {
                int number = Integer.parseInt(unisoc.group(1));
                if (number > 1000) {
                    for (int i = 0; i <= 4; i++) {
                        Integer base = SCORES.get("T" + (number - i * 100));
                        if (base != null) return base + i * 3;
                    }
                }
            }
            return khz > 4_000_000 ? 0 : interpolate(khz, 1_800_000, 600_000,
                    SCORES.get("T310"), SCORES.get("T9300"));
        }
        return khz < 2_000_000 ? 1 : 0;
    }

    private static int interpolate(int khz, int start, int span, int low, int high) {
        return low + (int) ((long) (high - low) * (khz - start) / span);
    }

    // 0x51a788..0x51c4bc constructs 305 (model, score) pairs. KIRIN960 occurs twice.
    private static final Map<String, Integer> SCORES = new HashMap<>();

    private static void add(int score, String models) {
        for (String model : models.split(" ")) SCORES.put(model, score);
    }

    static {
        add(1, "KIRIN628 MT6795 MT6795M MT6795T");
        add(2, "MSM8X74AA MSM8X74AB MSM8X74AC MSM8917 MSM8920 SDM429 MT8166 MT8168M JLQ");
        add(3, "APQ8084 MSM8937 MSM8940 MT6750 MT8168 SC9832E");
        add(4, "MSM8952 EXYNOS7570 EXYNOS7580 MT8766 MT8768 SC9863A SC9863A1");
        add(5, "MSM8994 MSM8996 MSM8996PRO MSM8998 MSM8953 KIRIN620 KIRIN650 HI6250 MT6797 MT6797D");
        add(5, "MT6797T MT6797X MT8176");
        add(6, "MSM8956 MT6761 MT6761D");
        add(7, "MSM8992 MSM8953PRO MSM8976 MSM8976PRO EXYNOS7872 MT6755 MT6755M MT6755T MT6755S");
        add(8, "SDM450 EXYNOS7870 MT6762 MT6762G MT6762V");
        add(9, "SDM439 KIRIN950 MT6763 MT6757 T603");
        add(10, "EXYNOS7880 EXYNOS7884B MT6757CD MT6763T MT6765 MT6765G MT6765H MT6765V");
        add(11, "SDM630 EXYNOS850 EXYNOS7904 MT6758 T310");
        add(12, "SDM632 SM4250 BENGAL EXYNOS7885 MT6799");
        add(13, "SDM636 EXYNOS9610 EXYNOS9611 T7200 T606");
        add(14, "SDM6115 SDM665 SM6125 TRINKET BENGALP KIRIN710 KIRIN710A HI3650 EXYNOS7420 MT6768");
        add(14, "MT6771 MT6769 MT6769G MT6769H MT6769I MT6769J MT8786 T610 UMS512_1H10 T612 T7225 T615");
        add(14, "T7250 T510");
        add(15, "MT6769T MT6769V MT6769Z MT6771V T616 T7255 T618 T700 T7280 T7300");
        add(16, "MT6779");
        add(17, "EXYNOS8890 MT6779V");
        add(18, "SM6225 KHAJE MT6833 MT8789 T710");
        add(19, "SDM660 MT6835 MT6835T MT6835V T740 T7510");
        add(20, "SDM670 SM6150 EXYNOS8895 EXYNOS1280 S5E8825 EXYNOS1330 S5E8535 MT6781 MT6785 MT6853");
        add(20, "T750");
        add(21, "SDM710 SDM712 HI3660 HIKAY960Q4 KIRIN960 KIRIN970 MT6785V");
        add(22, "SM7125 SM4350 SM4635 ATOLL ATOLL-AB MT6785T MT6789 MT6789H T8100 T760 T7520 T8200 T765");
        add(23, "SM7150 SDMMAGPIE MT6853V MT6833P");
        add(24, "SM7225 SDM750G");
        add(25, "SM4375 SM4450 EXYNOS1380 S5E8835 MT6855");
        add(26, "SM6350 LAGOON KIRIN810 EXYNOS880 S5E8805 T8300");
        add(27, "SM7250 SDM768G SDM765 SDM765G LITO EXYNOS9810 MT6873");
        add(28, "SM6375 MT6855V T9100 T820");
        add(29, "KIRIN820 EXYNOS980 MT6875 MT6969T T770 UMS9620");
        add(30, "KIRIN985 EXYNOS1480 S5E8845 MT6877");
        add(31, "KIRIN980 KIRIN8000A MT6877T");
        add(32, "SM6450 MT6877V");
        add(33, "MT6879 MT6883Z");
        add(34, "SM6475 KIRIN8000 MT6878 MT6885Z MT6889");
        add(35, "SDM845 SM7435 EXYNOS9820 MT6878V T9300");
        add(36, "SM7325 SDM778G SDM782G SDM780G MT6889Z");
        add(38, "SDM855 SM8150 SM7350 MSMNILE KIRIN990E EXYNOS9825 MT6891 MT6891Z");
        add(39, "SM7550");
        add(40, "EXYNOS1080 S5E9815");
        add(41, "EXYNOS990");
        add(42, "KIRIN9000SL");
        add(43, "KIRIN990 EXYNOS2100 S5E9840 MT6893");
        add(44, "MT6886");
        add(45, "SM7450 MT6893Z TENSOR GS101");
        add(46, "KIRIN9010E KIRIN9010L");
        add(47, "SM6650 MT6895");
        add(48, "KIRIN9000 KIRIN9000E KIRIN9000S");
        add(49, "SM8250 KONA KONA-IOT");
        add(50, "SM7635 SM7750 KIRIN9010 MT6895Z");
        add(53, "SM8350 EXYNOS1580");
        add(54, "TENSORG2 GS201");
        add(55, "SM8450 SM7475 TARO KIRIN9020 KIRIN9020A MT6896 MT6896Z");
        add(57, "SM8475 EXYNOS2200 S5E9925 MT6983 MT6983Z MT6897 TENSORG3");
        add(58, "MT6897Z MT6983W");
        add(59, "SM7675 TENSORG4");
        add(60, "SM8550 KIRIN9030");
        add(62, "SM8635 KIRIN9030S MT6985 MT6985W TENSORG5");
        add(63, "EXYNOS2400 MT6899 MT6899Z");
        add(64, "SM8650 SM8735 EXYNOS2500 MT6989 MT6989W O1");
        add(65, "MT6991");
        add(66, "SM8845 EXYNOS2600 S5E9965");
        add(67, "SM8750");
        add(68, "MT6993");
        add(69, "SM8850");
    }
}
