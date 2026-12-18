package com.jiyue.reader;

import android.media.audiofx.LoudnessEnhancer;

/** Exercise the real audio sessions without writing any audio or changing system volume. */
public final class DeviceAudioCheck {
    public static void main(String[] args) throws Exception {
        System.out.println("Tencent offline rate=" + TencentVoiceQuality.sampleRate());
        for (int rate : new int[]{16000, 22050}) {
            int sid = rate == 16000 ? 3 : 8;
            SpeechPcmPlayer.Output output = SpeechPcmPlayer.openOutput(rate);
            LoudnessEnhancer effect = null;
            try {
                effect = VoiceLoudness.attach(output::audioSessionId, sid);
                String status = "original PCM";
                if (effect != null && effect.getEnabled()) status = "gain_mB=" + effect.getTargetGain();
                try {
                    output.setSpeed(.75f);
                    status += " speed=0.75";
                } catch (SpeechPcmPlayer.SpeedRejected e) {
                    status += " native speed fallback";
                }
                System.out.println("AudioTrack rate=" + rate + " " + status);
            } finally {
                VoiceLoudness.release(effect);
                output.close(false);
            }
        }
    }
}
