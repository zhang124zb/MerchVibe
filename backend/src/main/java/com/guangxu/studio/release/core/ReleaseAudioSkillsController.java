package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.auth.ReleaseIdentity;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Asset;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Cue;
import com.guangxu.studio.release.provider.AudioSpeechProvider;
import com.guangxu.studio.release.provider.VideoVoiceDraftMedia;
import com.guangxu.studio.release.text.VoiceDraftPromptClient;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.id;
import static com.guangxu.studio.release.core.ReleaseInput.invalid;
import static com.guangxu.studio.release.core.ReleaseProjectMusic.fingerprint;
import static com.guangxu.studio.release.core.ReleaseProjectMusic.invalidMusic;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH + "/{projectId}/audio")
class ReleaseAudioSkillsController {
    private final ReleaseIdentity identity;
    private final ReleaseAudioAssetStore assets;
    private final ReleaseProjectMusic projectMusic;
    private final ReleaseCommerce commerce;
    private final ReleaseSpeechConfigurations speechConfigurations;
    private final List<AudioSpeechProvider> speechProviders;
    private final AudioSpeechProvider environmentVoice;
    private final ReleaseJobs jobs;
    private final VideoVoiceDraftMedia draftMedia;
    private final VoiceDraftPromptClient draftPrompts;
    private final Semaphore uploads = new Semaphore(2);
    private final Semaphore previews = new Semaphore(3);
    private final Semaphore drafts = new Semaphore(2);

    ReleaseAudioSkillsController(ReleaseIdentity identity, ReleaseAudioAssetStore assets, ReleaseProjectMusic projectMusic,
                                 ReleaseCommerce commerce, ReleaseSpeechConfigurations speechConfigurations,
                                 List<AudioSpeechProvider> speechProviders, ReleaseJobs jobs, VideoVoiceDraftMedia draftMedia,
                                 VoiceDraftPromptClient draftPrompts,
                                 @Value("${STUDIO_AUDIO_SPEECH_PROVIDER:cosyvoice}") String voiceProvider) {
        this.identity = identity;
        this.assets = assets;
        this.projectMusic = projectMusic;
        this.commerce = commerce;
        this.speechConfigurations = speechConfigurations;
        this.speechProviders = List.copyOf(speechProviders);
        this.jobs = jobs;
        this.draftMedia = draftMedia;
        this.draftPrompts = draftPrompts;
        this.environmentVoice = speechProviders.stream().filter(provider -> provider.id().equals(voiceProvider))
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown audio speech provider"));
    }

    record VoiceModel(String id, String name, BigDecimal points, List<AudioSpeechProvider.Voice> voices, List<Double> rates) {}
    record Options(boolean voiceEnabled, List<AudioSpeechProvider.Voice> voices, List<Double> rates, int previewDailyLimit,
                   List<VoiceModel> models, String defaultModelId) {}
    record MusicView(UUID id, String url, int durationMs) {}
    record PreviewView(UUID id, String url, int durationMs, List<Cue> cues, String modelId) {}
    record DraftRequest(String itemId, String sourceId, String productInfo, JsonNode rate) {}
    record DraftView(String text, int durationMs, String source) {}
    record PreviewRequest(String text, String voice, JsonNode rate, String modelId) {}
    private record SelectedSpeech(AudioSpeechProvider provider, String cachePrefix) {}

    private AudioSpeechProvider provider(String id) {
        return speechProviders.stream().filter(item -> item.id().equals(id)).findFirst()
            .orElseThrow(() -> invalid("请选择已开放的语音模型。"));
    }

    private SelectedSpeech selectSpeech(String requestedModel) {
        var connection = (requestedModel == null ? speechConfigurations.active() : speechConfigurations.enabled(requestedModel)).orElse(null);
        if (connection != null) {
            return new SelectedSpeech(provider(connection.id()).configured(connection.workspaceId(), connection.apiKey()),
                "model\u0000managed\u0000" + connection.version() + "\u0000");
        }
        if (speechConfigurations.managed() || (requestedModel != null && !environmentVoice.id().equals(requestedModel))) {
            throw new ApiException(503, "VOICE_PREVIEW_UNAVAILABLE", "所选语音模型暂未开放，请重新选择。");
        }
        return new SelectedSpeech(environmentVoice, "model\u0000environment\u0000");
    }

    private VoiceModel voiceModel(AudioSpeechProvider voice, String name, BigDecimal points) {
        return new VoiceModel(voice.id(), name, points, voice.voices(), voice.rates());
    }

    @GetMapping("/options")
    Options options(HttpServletRequest request, @PathVariable String projectId) {
        assets.requireProject(identity.requireUser(request), id(projectId));
        var offered = speechConfigurations.offered();
        List<VoiceModel> models = offered.stream().map(item -> voiceModel(provider(item.id()), item.name(),
            item.points() == null ? commerce.voicePoints(item.id()) : item.points())).toList();
        if (models.isEmpty() && !speechConfigurations.managed() && environmentVoice.enabled()) {
            String label = ReleaseSpeechCatalog.find(environmentVoice.id()).map(ReleaseSpeechCatalog.Definition::label)
                .orElse(environmentVoice.model());
            models = List.of(voiceModel(environmentVoice, label, commerce.voicePoints(environmentVoice.id())));
        }
        // Offered models are ordered with the current default first.
        VoiceModel current = models.isEmpty() ? null : models.getFirst();
        return new Options(current != null, current == null ? environmentVoice.voices() : current.voices(),
            current == null ? environmentVoice.rates() : current.rates(), ReleaseAudioAssetStore.PREVIEW_DAILY_LIMIT,
            models, current == null ? null : current.id());
    }

    @PostMapping(value = "/music", consumes = {MediaType.APPLICATION_OCTET_STREAM_VALUE, "audio/mpeg", "audio/wav", "audio/x-wav"})
    MusicView music(HttpServletRequest request, @PathVariable String projectId) throws IOException {
        UUID owner = identity.requireUser(request);
        UUID project = id(projectId);
        assets.requireProject(owner, project);
        if (!uploads.tryAcquire()) throw new ApiException(429, "AUDIO_UPLOAD_BUSY", "音频正在处理中，请稍后重试。");
        try {
            int limit = ReleaseAudioAssetStore.MAX_MUSIC_BYTES;
            if (request.getContentLengthLong() > limit) throw invalidMusic();
            Asset asset = projectMusic.ingest(owner, project, request.getInputStream().readNBytes(limit + 1));
            return new MusicView(asset.id(), url(project, asset.id()), asset.durationMs());
        } finally {
            uploads.release();
        }
    }

    @GetMapping("/assets/{assetId}")
    ResponseEntity<Resource> content(HttpServletRequest request, @PathVariable String projectId, @PathVariable String assetId) {
        Asset asset = assets.read(identity.requireUser(request), id(projectId), id(assetId));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(asset.contentType()))
            .contentLength(asset.bytes().length).header("Cross-Origin-Resource-Policy", "same-origin")
            .body(new ByteArrayResource(asset.bytes()));
    }

    @PostMapping("/voice/draft")
    DraftView voiceDraft(HttpServletRequest request, @PathVariable String projectId, @RequestBody DraftRequest input) {
        UUID owner = identity.requireUser(request);
        UUID project = id(projectId);
        UUID item = id(input.itemId());
        UUID source = id(input.sourceId());
        String facts = input.productInfo() == null || input.productInfo().isBlank() ? ""
            : cleanText(input.productInfo(), 500, "请输入 500 字以内的商品信息。");
        BigDecimal rate = draftRate(input.rate());
        jobs.requireVoiceVideo(owner, project, item, source);
        if (!drafts.tryAcquire()) throw new ApiException(429, "VOICE_DRAFT_BUSY", "口播正在拟稿，请稍后重试。");
        try {
            UUID reservation = assets.reserveDraft(owner, project);
            try {
                int durationMs = draftMedia.durationMs(source);
                var visuals = draftMedia.visuals(source, durationMs);
                jobs.requireVoiceVideo(owner, project, item, source);
                String text = draftPrompts.draft(owner, durationMs, rate, facts, visuals.frames());
                jobs.requireVoiceVideo(owner, project, item, source);
                return new DraftView(text, durationMs, visuals.source());
            } catch (IOException mediaProblem) {
                throw new ApiException(409, "VOICE_DRAFT_MEDIA_UNAVAILABLE", "无法读取视频或封面，请选择其他视频。");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ApiException(503, "VOICE_DRAFT_UNAVAILABLE", "AI 拟稿暂不可用，请稍后重试。");
            } finally {
                assets.finishAttempt(owner, reservation);
            }
        } finally {
            drafts.release();
        }
    }

    private BigDecimal draftRate(JsonNode value) {
        if (value == null || value.isNull()) return BigDecimal.ONE;
        if (value.isNumber()) {
            BigDecimal requested = value.decimalValue();
            return environmentVoice.rates().stream().map(BigDecimal::valueOf)
                .filter(rate -> rate.compareTo(requested) == 0).findFirst()
                .orElseThrow(() -> invalid("请选择有效的口播语速。"));
        }
        throw invalid("请选择有效的口播语速。");
    }

    @PostMapping("/voice/previews")
    PreviewView preview(HttpServletRequest request, @PathVariable String projectId, @RequestBody PreviewRequest input) {
        UUID owner = identity.requireUser(request);
        UUID project = id(projectId);
        String text = cleanText(input.text(), 180, "请输入 180 字以内的口播稿。");
        double rate = input.rate() != null && input.rate().isNumber() ? input.rate().doubleValue() : -1;
        assets.requireProject(owner, project);
        SelectedSpeech speech = selectSpeech(input.modelId());
        AudioSpeechProvider voice = speech.provider();
        if (voice.voices().stream().noneMatch(item -> item.id().equals(input.voice())) || !voice.rates().contains(rate)) {
            throw invalid("请选择有效的口播音色与语速。");
        }
        String cacheKey = speech.cachePrefix()
            + String.join("\u0000", voice.id(), voice.model(), input.voice(), Double.toString(rate), text);
        byte[] fingerprint = fingerprint(cacheKey.getBytes(StandardCharsets.UTF_8));
        Asset cached = assets.find(owner, project, "VOICE", fingerprint).orElse(null);
        if (cached != null) return previewView(project, cached, voice.id());
        if (!voice.enabled()) throw new ApiException(503, "VOICE_PREVIEW_UNAVAILABLE", "商品口播语音服务尚未配置。");
        if (!previews.tryAcquire()) throw new ApiException(429, "VOICE_PREVIEW_BUSY", "口播正在处理中，请稍后重试。");
        try {
            ReleaseAudioAssetStore.PreviewReservation reserved = assets.reservePreview(owner, project, fingerprint);
            if (reserved.cached() != null) return previewView(project, reserved.cached(), voice.id());
            boolean completed = false;
            try {
                AudioSpeechProvider.Result result = voice.synthesize(text, input.voice(), rate);
                Asset asset = assets.completePreview(owner, project, reserved.id(), fingerprint,
                    result.wav(), result.durationMs(), result.cues(), voice.id());
                completed = true;
                return previewView(project, asset, voice.id());
            } finally {
                if (!completed) assets.finishAttempt(owner, reserved.id());
            }
        } finally {
            previews.release();
        }
    }

    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT5M")
    void cleanPreviewAttempts() { assets.cleanPreviewAttempts(); }

    private static PreviewView previewView(UUID project, Asset asset, String modelId) {
        return new PreviewView(asset.id(), url(project, asset.id()), asset.durationMs(), asset.cues(), modelId);
    }

    private static String url(UUID project, UUID asset) {
        return ReleaseCanvasController.PATH + "/" + project + "/audio/assets/" + asset;
    }

    private static String cleanText(String input, int max, String message) {
        if (input == null) throw invalid(message);
        String text = input.strip();
        if (text.isBlank() || text.codePointCount(0, text.length()) > max || text.codePoints().anyMatch(
            code -> (Character.isISOControl(code) && code != '\n' && code != '\r' && code != '\t')
                || Character.getType(code) == Character.FORMAT || Character.getType(code) == Character.SURROGATE)) {
            throw invalid(message);
        }
        return text;
    }

}
