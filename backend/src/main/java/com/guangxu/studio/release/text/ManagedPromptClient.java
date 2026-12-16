package com.guangxu.studio.release.text;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.ProviderHttp;
import java.io.IOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** A stored provider is selected on the server; callers cannot supply a model or URL. */
final class ManagedPromptClient {
    private final ProviderHttp http;
    private final ObjectMapper mapper;

    ManagedPromptClient(ProviderHttp http, ObjectMapper mapper) {
        this.http = http;
        this.mapper = mapper;
    }

    String optimize(ManagedProviders.Connection provider, String model, String key, String prompt, String type) {
        byte[] payload;
        try {
            boolean deepSeek = "api.deepseek.com".equals(URI.create(provider.baseUrl()).getHost());
            payload = mapper.writeValueAsBytes(payload(prompt, type, model, deepSeek));
        } catch (IOException | IllegalArgumentException failure) {
            throw unavailable();
        }
        final ProviderHttp.Response response;
        try {
            // No retries or redirect following. ProviderHttp validates and pins an approved external destination.
            response = http.request(provider, "POST", provider.chatPath(), payload, key, 128 * 1024, Duration.ofSeconds(27));
        } catch (HttpTimeoutException | SocketTimeoutException failure) {
            throw new ApiException(504, "PROMPT_OPTIMIZATION_TIMEOUT", "提示词优化超时，请稍后再试");
        } catch (IOException | IllegalArgumentException failure) {
            throw unavailable();
        }
        if (response.status() != 200) throw DeepSeekPromptClient.upstreamError(response.status());
        try {
            return DeepSeekPromptClient.readPrompt(mapper.readTree(response.body()));
        } catch (IOException failure) {
            throw new ApiException(502, "PROMPT_OPTIMIZATION_INVALID_RESPONSE", "未获得完整的优化提示词，请稍后再试");
        }
    }

    static Map<String, Object> payload(String prompt, String type, String model, boolean deepSeek) {
        Map<String, Object> request = new LinkedHashMap<>(DeepSeekPromptClient.payload(prompt, type));
        request.put("model", model);
        if (!deepSeek) request.remove("thinking");
        return request;
    }

    private static ApiException unavailable() {
        return new ApiException(502, "PROMPT_OPTIMIZATION_UNAVAILABLE", "提示词优化服务暂不可用，请稍后再试");
    }
}
