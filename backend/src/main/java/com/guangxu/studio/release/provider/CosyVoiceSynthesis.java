package com.guangxu.studio.release.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("release & user-api")
public class CosyVoiceSynthesis implements AudioSpeechProvider {
    private static final String MODEL = "cosyvoice-v3-flash";
    private static final List<Voice> VOICES = List.of(new Voice("longanyang", "明朗男声"), new Voice("longanhuan", "活力女声"));
    private final ObjectMapper mapper;
    private final String apiKey;
    private final URI endpoint;

    public CosyVoiceSynthesis(ObjectMapper mapper, @Value("${STUDIO_COSYVOICE_WORKSPACE_ID:}") String workspace,
                               @Value("${STUDIO_COSYVOICE_API_KEY:}") String apiKey) {
        this.mapper = mapper;
        this.apiKey = apiKey == null ? "" : apiKey.strip();
        String workspaceId = workspace == null ? "" : workspace.strip();
        endpoint = workspaceId.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
            ? URI.create("https://" + workspaceId + ".cn-beijing.maas.aliyuncs.com" + DashScopeSpeechSse.PATH)
            : null;
    }

    @Override public String id() { return "cosyvoice"; }
    @Override public boolean enabled() { return endpoint != null && !apiKey.isEmpty(); }
    @Override public List<Voice> voices() { return VOICES; }
    @Override public List<Double> rates() { return DashScopeSpeechSse.RATES; }
    @Override public String model() { return MODEL; }

    @Override
    public AudioSpeechProvider configured(String workspaceId, String apiKey) {
        return new CosyVoiceSynthesis(mapper, workspaceId, apiKey);
    }

    @Override
    public Result synthesize(String text, String voice, double rate) {
        if (!enabled()) throw new ApiException(503, "VOICE_PREVIEW_UNAVAILABLE", "商品口播语音服务尚未配置。");
        if (VOICES.stream().noneMatch(option -> option.id().equals(voice)) || !rates().contains(rate)) {
            throw new ApiException(400, "INVALID_REQUEST", "请选择有效的口播音色与语速。");
        }
        return DashScopeSpeechSse.synthesize(mapper, endpoint, apiKey, MODEL, text, voice, rate, List.of("zh"));
    }
}
