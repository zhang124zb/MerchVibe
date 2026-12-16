package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Cue;
import com.guangxu.studio.release.provider.AudioSpeechProvider.Result;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** DashScope speech streams carry PCM and measured word timing in the same authenticated response. */
final class DashScopeSpeechSse {
    private static final int SAMPLE_RATE = 24_000;
    private static final int BYTE_RATE = SAMPLE_RATE * 2;
    private static final int MAX_PCM = BYTE_RATE * 60;
    private static final int MAX_STREAM_BYTES = 7 * 1024 * 1024;
    private static final int MAX_CUE_CHARACTERS = 26;

    static final String PATH = "/api/v1/services/audio/tts/SpeechSynthesizer";
    static final List<Double> RATES = List.of(0.85d, 1.0d, 1.15d);

    private DashScopeSpeechSse() {}

    static Result synthesize(ObjectMapper mapper, URI endpoint, String apiKey, String model, String text,
                             String voice, double rate, List<String> languageHints) {
        HttpURLConnection connection = null;
        try {
            var input = new LinkedHashMap<String, Object>();
            input.put("text", text);
            input.put("voice", voice);
            input.put("rate", rate);
            input.put("sample_rate", SAMPLE_RATE);
            input.put("format", "pcm");
            input.put("word_timestamp_enabled", true);
            if (!languageHints.isEmpty()) input.put("language_hints", languageHints);
            byte[] request = mapper.writeValueAsBytes(Map.of("model", model, "input", input));
            connection = (HttpURLConnection) endpoint.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(request.length);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(12000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "text/event-stream");
            connection.setRequestProperty("X-DashScope-SSE", "enable");
            connection.setRequestProperty("Authorization", "Bearer " + apiKey);
            long deadline = System.nanoTime() + Duration.ofSeconds(55).toNanos();
            try (var body = connection.getOutputStream()) { body.write(request); }
            if (connection.getResponseCode() != 200 || connection.getContentType() == null
                    || !connection.getContentType().startsWith("text/event-stream")) throw unavailable();
            var data = new ByteArrayOutputStream();
            try (var stream = connection.getInputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (System.nanoTime() >= deadline || data.size() + count > MAX_STREAM_BYTES) throw unavailable();
                    data.write(buffer, 0, count);
                }
            }
            return decode(data.toString(StandardCharsets.UTF_8), text, mapper);
        } catch (IOException | IllegalArgumentException failure) {
            throw unavailable();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static Result decode(String response, String requestedText, ObjectMapper mapper) throws IOException {
        var pcm = new ByteArrayOutputStream();
        var sentences = new TreeMap<Integer, Sentence>();
        boolean complete = false;
        for (String line : response.split("\\R")) {
            if (!line.startsWith("data:")) continue;
            JsonNode event = mapper.readTree(line.substring(5).strip());
            if (event == null || !event.isObject() || event.hasNonNull("code")) throw unavailable();
            JsonNode output = event.path("output");
            if (!output.isObject()) throw unavailable();
            String audio = output.path("audio").path("data").asText("");
            if (!audio.isEmpty()) {
                byte[] block = Base64.getDecoder().decode(audio);
                if (pcm.size() + block.length > MAX_PCM) throw unavailable();
                pcm.write(block);
            }
            JsonNode sentence = output.path("sentence");
            JsonNode index = sentence.path("index");
            if (index.isIntegralNumber() && index.intValue() >= 0 && index.intValue() < 200) {
                Sentence current = sentences.computeIfAbsent(index.intValue(), ignored -> new Sentence());
                String original = output.path("original_text").asText("").strip();
                if (!original.isEmpty()) current.original = original;
                if (output.hasNonNull("normalized_text")) current.normalized = output.path("normalized_text").asText().strip();
                for (JsonNode word : sentence.path("words")) {
                    int start = word.path("begin_time").asInt(-1);
                    int end = word.path("end_time").asInt(-1);
                    if (start >= 0 && end > start && end <= 60_000) {
                        int first = word.path("begin_index").asInt(-1);
                        int last = word.path("end_index").asInt(-1);
                        current.words.put(start, new Word(first, last, start, end));
                    }
                }
            }
            if ("stop".equals(output.path("finish_reason").asText())) {
                complete = true;
                break;
            }
        }
        int durationMs = (int) ((pcm.size() * 1000L + BYTE_RATE - 1) / BYTE_RATE);
        if (!complete || durationMs <= 0 || pcm.size() % 2 != 0 || sentences.isEmpty()) throw unavailable();
        var cues = new ArrayList<Cue>();
        var spoken = new StringBuilder();
        if (sentences.size() == 1 && sentences.firstEntry().getValue().original == null) {
            sentences.firstEntry().getValue().original = requestedText;
        }
        for (Sentence sentence : sentences.values()) {
            List<Word> words = List.copyOf(sentence.words.values());
            String original = sentence.original;
            if (words.isEmpty() || original == null) throw unavailable();
            spoken.append(original);
            if (codePoints(original) > MAX_CUE_CHARACTERS) {
                addAlignedCues(cues, original, sentence.normalized, words, durationMs);
            } else {
                addCue(cues, original, words.getFirst().startMs(), words.getLast().endMs(), durationMs);
            }
        }
        if (cues.isEmpty() || !withoutWhitespace(spoken.toString()).equals(withoutWhitespace(requestedText))) throw unavailable();
        return new Result(wav(pcm.toByteArray()), durationMs, List.copyOf(cues));
    }

    private static void addAlignedCues(List<Cue> cues, String text, String normalized, List<Word> words, int durationMs) {
        if (normalized != null && !text.equals(normalized)) throw splitNeeded();
        int from = 0;
        int group = 0;
        for (int cursor = 1; cursor <= words.size(); cursor++) {
            boolean last = cursor == words.size();
            Word next = last ? null : words.get(cursor);
            if (!last && (next.first() <= from || next.first() > text.length() || next.last() > text.length())) throw splitNeeded();
            int to = last ? text.length() : next.first();
            if (!last && codePoints(text.substring(from, next.last())) <= MAX_CUE_CHARACTERS) continue;
            if (to <= from || codePoints(text.substring(from, to)) > MAX_CUE_CHARACTERS) throw splitNeeded();
            addCue(cues, text.substring(from, to).strip(), words.get(group).startMs(), words.get(cursor - 1).endMs(), durationMs);
            from = to;
            group = cursor;
        }
    }

    private static void addCue(List<Cue> cues, String text, int start, int end, int durationMs) {
        if (!cues.isEmpty()) start = Math.max(start, cues.getLast().endMs());
        if (text.isBlank() || end > durationMs + 80 || Math.min(end, durationMs) <= start) throw unavailable();
        cues.add(new Cue(text, start, Math.min(end, durationMs)));
    }

    private static int codePoints(String value) {
        return value.codePointCount(0, value.length());
    }

    private static String withoutWhitespace(String value) {
        var plain = new StringBuilder(value.length());
        value.codePoints().filter(code -> !Character.isWhitespace(code) && !Character.isSpaceChar(code))
            .forEach(plain::appendCodePoint);
        return plain.toString();
    }

    private static byte[] wav(byte[] pcm) {
        return ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length)
            .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1)
            .putInt(SAMPLE_RATE).putInt(BYTE_RATE).putShort((short) 2).putShort((short) 16)
            .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length).put(pcm).array();
    }

    private static ApiException unavailable() {
        return new ApiException(502, "VOICE_PREVIEW_UNAVAILABLE", "未获得完整的口播音频和字幕时间，请稍后重试。");
    }

    private static ApiException splitNeeded() {
        return new ApiException(400, "VOICE_CAPTION_TOO_LONG", "请为较长的口播句子添加标点后重新试听。");
    }

    private static class Sentence {
        String original;
        String normalized;
        final TreeMap<Integer, Word> words = new TreeMap<>();
    }

    private record Word(int first, int last, int startMs, int endMs) {}
}
