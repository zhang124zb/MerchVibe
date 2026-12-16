package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & user-api")
public class QwenDirectSpeech implements AudioSpeechProvider {
    private static final String MODEL = "qwen-audio-3.0-tts-plus";
    private static final URI ENDPOINT = URI.create("https://maas.qianwenaiapi.com" + DashScopeSpeechSse.PATH);
    private static final List<Voice> VOICES = List.of(new Voice("longanlufeng", "明朗男声 · 龙安鲁风"),
        new Voice("longanlingxin", "温暖女声 · 龙安灵心"));
    private final ObjectMapper mapper;
    private final String apiKey;

    @Autowired
    public QwenDirectSpeech(ObjectMapper mapper) {
        this(mapper, "");
    }

    private QwenDirectSpeech(ObjectMapper mapper, String apiKey) {
        this.mapper = mapper;
        this.apiKey = apiKey == null ? "" : apiKey.strip();
    }

    @Override public String id() { return "qwen-direct"; }
    @Override public boolean enabled() { return !apiKey.isEmpty() && !apiKey.toLowerCase(Locale.ROOT).startsWith("sk-sp-"); }
    @Override public List<Voice> voices() { return VOICES; }
    @Override public List<Double> rates() { return DashScopeSpeechSse.RATES; }
    @Override public String model() { return MODEL; }

    @Override
    public AudioSpeechProvider configured(String workspaceId, String apiKey) {
        return new QwenDirectSpeech(mapper, apiKey);
    }

    @Override
    public Result synthesize(String text, String voice, double rate) {
        if (!enabled()) throw new ApiException(503, "VOICE_PREVIEW_UNAVAILABLE", "商品口播语音服务尚未配置。");
        if (VOICES.stream().noneMatch(option -> option.id().equals(voice)) || !rates().contains(rate)) {
            throw new ApiException(400, "INVALID_REQUEST", "请选择有效的口播音色与语速。");
        }
        return DashScopeSpeechSse.synthesize(mapper, ENDPOINT, apiKey, MODEL, text, voice, rate, List.of());
    }
}
