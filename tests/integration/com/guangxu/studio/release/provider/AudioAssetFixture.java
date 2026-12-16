package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

public final class AudioAssetFixture {
    public static void main(String[] args) throws Exception {
        var mapper = new ObjectMapper();
        var environment = new CosyVoiceSynthesis(mapper, "test-workspace", "fixture-cosyvoice");
        var direct = new QwenDirectSpeech(mapper);
        var configuredDirect = direct.configured("", "fixture-qwen-direct");
        if (!environment.enabled() || environment.configured("example.com/", "fixture-cosyvoice").enabled()
                || environment.configured("test-workspace", "").enabled() || direct.enabled()
                || !configuredDirect.enabled() || direct.configured("", "sk-sp-fixture").enabled()
                || !configuredDirect.model().equals("qwen-audio-3.0-tts-plus")
                || !configuredDirect.voices().stream().map(AudioSpeechProvider.Voice::id).toList()
                    .equals(List.of("longanlufeng", "longanlingxin"))) {
            throw new AssertionError("Speech adapter bindings, model or voices do not match their configured channel");
        }
        String first = "适合通勤。";
        String second = "保温六小时。";
        String start = event(mapper, Map.of("type", "sentence-begin", "original_text", first, "sentence", Map.of("index", 0)));
        String audio = event(mapper, Map.of("type", "sentence-synthesis", "audio",
            Map.of("data", Base64.getEncoder().encodeToString(new byte[48_000]))));
        String sentence = event(mapper, Map.of("type", "sentence-end", "original_text", first, "sentence",
            Map.of("index", 0, "words", List.of(word(0, 2, 60, 140), word(2, 4, 160, 440)))));
        String last = event(mapper, Map.of("type", "sentence-end", "original_text", second, "sentence",
            Map.of("index", 1, "words", List.of(word(0, 2, 510, 630), word(2, 5, 660, 930)))));
        String stop = event(mapper, Map.of("finish_reason", "stop"));
        String data = start + audio + sentence + last + stop;
        var result = DashScopeSpeechSse.decode(data, first + second, mapper);
        if (result.durationMs() != 1000 || result.wav().length != 48_044
                || !result.cues().stream().map(cue -> cue.text()).toList().equals(List.of(first, second))
                || result.cues().getFirst().startMs() != 60 || result.cues().getLast().endMs() != 930) {
            throw new AssertionError("Speech output did not preserve authored wording and actual audio timing");
        }
        rejects(() -> DashScopeSpeechSse.decode(start + audio + stop, first, mapper));
        rejects(() -> DashScopeSpeechSse.decode(start + audio + sentence, first, mapper));
        rejects(() -> DashScopeSpeechSse.decode(data, first + "不支持保温。", mapper));
        String urlOnly = event(mapper, Map.of("audio", Map.of("url", "https://example.invalid/audio.wav"),
            "finish_reason", "stop"));
        rejects(() -> DashScopeSpeechSse.decode(start + sentence + urlOnly, first, mapper));
        if (args.length > 0) {
            var probe = new AudioMediaProbe(args[0]);
            var wav = probe.uploadedMusic(result.wav());
            if (wav.durationMs() != 1000 || !wav.contentType().equals("audio/wav")) {
                throw new AssertionError("WAV probe measured the wrong format or duration");
            }
            try {
                probe.uploadedMusic("ID3 invalid audio".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                throw new AssertionError("Truncated MP3 was accepted");
            } catch (IOException expected) {
                // A file signature alone is insufficient.
            }
        }
        System.out.println("PASS audio probe, configured speech adapters, bounded voice stream and measured timestamp cues");
    }

    private static Map<String, Integer> word(int from, int to, int start, int end) {
        return Map.of("begin_index", from, "end_index", to, "begin_time", start, "end_time", end);
    }

    private static String event(ObjectMapper mapper, Map<String, Object> output) throws IOException {
        return "event:result\ndata:" + mapper.writeValueAsString(Map.of("output", output)) + "\n\n";
    }

    private interface Check { void run() throws IOException; }

    private static void rejects(Check check) throws IOException {
        try {
            check.run();
            throw new AssertionError("Invalid or partial synthesis was accepted");
        } catch (ApiException rejected) {
            if (!"VOICE_PREVIEW_UNAVAILABLE".equals(rejected.code())) throw rejected;
        }
    }
}
