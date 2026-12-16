package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Cue;
import java.util.List;

/** Speech adapters return one WAV and subtitle cues measured against that exact audio. */
public interface AudioSpeechProvider {
    record Voice(String id, String label) {}
    record Result(byte[] wav, int durationMs, List<Cue> cues) {}

    String id();
    String model();
    boolean enabled();
    List<Voice> voices();
    List<Double> rates();
    AudioSpeechProvider configured(String workspaceId, String apiKey);
    Result synthesize(String text, String voiceId, double rate);
}
