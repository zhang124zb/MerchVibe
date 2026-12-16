package com.guangxu.studio.release.provider;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseJobs;
import com.guangxu.studio.release.core.ReleaseJobs.Claim;
import com.guangxu.studio.release.core.ManagedProviders;
import com.guangxu.studio.release.core.MediaProviderRules;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore;
import com.guangxu.studio.release.core.ReleaseTaskTimings;
import com.guangxu.studio.release.text.ProductPromptClient;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

@Component
@Profile("release & worker")
final class ReleaseWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseWorker.class);
    private static final Duration VIDEO_POLL_INTERVAL = Duration.ofSeconds(10);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    private final Semaphore mediaAdaptationSlots = new Semaphore(2, true);
    private final ReleaseJobs jobs;
    private final ArkCredentials credentials;
    private final ArkClient ark;
    private final TokenPlanClient tokenPlan;
    private final ExternalMediaClient externalMedia;
    private final ReleaseMediaStore media;
    private final ManagedProviders providers;
    private final ProductPromptClient productPrompts;
    private final VideoSegmentProcessor videoSegments;
    private final CommerceVideoRenderer commerceVideo;
    private final CommerceImageRenderer commerceImage;
    private final ReleaseAudioAssetStore audioAssets;
    private final ReleaseTaskTimings timings;
    private final ScheduledThreadPoolExecutor dispatch;
    private final int highSpeedConcurrency;
    private final long dispatchDelayMs;

    ReleaseWorker(ReleaseJobs jobs, ArkCredentials credentials, ArkClient ark, ReleaseMediaStore media,
            ManagedProviders providers, TokenPlanClient tokenPlan, ExternalMediaClient externalMedia,
            ProductPromptClient productPrompts, ReleaseTaskTimings timings, VideoSegmentProcessor videoSegments,
            CommerceVideoRenderer commerceVideo, CommerceImageRenderer commerceImage, ReleaseAudioAssetStore audioAssets,
            @Value("${studio.release.high-speed-concurrency:3}") int highSpeedConcurrency,
            @Value("${studio.release.worker-delay-ms:1500}") long dispatchDelayMs) {
        if (highSpeedConcurrency < 1 || highSpeedConcurrency > 8 || dispatchDelayMs < 1) {
            throw new IllegalArgumentException("High speed concurrency must be 1–8 and worker delay must be positive");
        }
        this.jobs = jobs;
        this.credentials = credentials;
        this.ark = ark;
        this.tokenPlan = tokenPlan;
        this.externalMedia = externalMedia;
        this.media = media;
        this.providers = providers;
        this.productPrompts = productPrompts;
        this.videoSegments = videoSegments;
        this.commerceVideo = commerceVideo;
        this.commerceImage = commerceImage;
        this.audioAssets = audioAssets;
        this.timings = timings;
        this.highSpeedConcurrency = highSpeedConcurrency;
        this.dispatchDelayMs = dispatchDelayMs;
        this.dispatch = new ScheduledThreadPoolExecutor(highSpeedConcurrency + 1,
            Thread.ofPlatform().daemon(false).name("generation-worker-", 1).factory());
    }

    @EventListener(ApplicationReadyEvent.class)
    void startDispatch() {
        scheduleLane("ECONOMY");
        for (int slot = 0; slot < highSpeedConcurrency; slot++) scheduleLane("HIGH_SPEED");
    }

    @Scheduled(fixedDelay = 5000)
    void expireRunningTasks() {
        // Settlement locks one job at a time and uses the existing refund transaction.
        for (int count = 0; count < 16 && jobs.expireOneRunningTask(); count++) { }
    }

    private void scheduleLane(String mode) {
        dispatch.scheduleWithFixedDelay(() -> {
            try {
                jobs.claim(mode).ifPresent(this::execute);
            } catch (RuntimeException unavailable) {
                LOG.warn("Generation dispatch failed: mode={} error={}", mode, unavailable.getClass().getSimpleName());
            }
        }, 0, dispatchDelayMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stopDispatch() {
        dispatch.shutdownNow();
        try {
            dispatch.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void execute(Claim claim) {
        String upstreamId = claim.upstreamJobId();
        boolean poll = upstreamId != null;
        boolean commerce = isCommerce(claim);
        if (claim.regionEdit() != null && (!claim.regionEdit().autoReplace() || !"IMAGE".equals(claim.type())
                || poll || claim.optimizerId() == null || claim.optimizerVersion() == null)) {
            fail(claim, "REGION_EDIT_MODEL_UNAVAILABLE");
            return;
        }
        try {
            if (!jobs.renew(claim.id(), claim.lease())) return;
            if ((commerce || claim.commerceSource() != null) && resumeCommerce(claim)) return;
            if (!poll && claim.attempts() > 1) {
                fail(claim, "PROVIDER_SUBMISSION_UNCONFIRMED");
                return;
            }
            if (!poll && commerce) checkCommerceReady(claim);
            String key;
            var connection = providers.byAlias(claim.providerAlias()).orElse(null);
            try {
                if (connection != null && !providers.configured(connection.id())) throw new IOException("Provider disabled");
                key = connection == null ? credentials.read(claim.providerAlias()) : providers.readKey(connection.id());
            } catch (IOException | ApiException invalidConnection) {
                if (poll) jobs.defer(claim.id(), claim.lease(), upstreamId, RETRY_DELAY);
                else fail(claim, "PROVIDER_UNCONFIGURED");
                return;
            }
            MediaRoute route = mediaRoute(connection);
            boolean qwen = route == MediaRoute.QWEN;
            List<String> nativeRatios = claim.adaptAspectRatio()
                    ? AspectRatioPolicy.nativeRatios(claim.type(), connection == null ? null : connection.apiMode(), claim.providerModel())
                    : List.of();
            if (claim.videoEdit() != null && (!qwen || !"VIDEO".equals(claim.type())
                    || !TokenPlanClient.VIDEO_EDIT_MODEL.equals(claim.providerModel()))) {
                fail(claim, "VIDEO_EDIT_MODEL_UNAVAILABLE");
                return;
            }
            if (poll) {
                var status = switch (route) {
                    case QWEN -> tokenPlan.pollVideo(connection, key, upstreamId);
                    case ARK -> ark.pollVideo(connection, key, upstreamId);
                    case EXTERNAL -> externalMedia.pollVideo(connection, key, upstreamId);
                };
                if (status.finished()) {
                    if (!timings.startDelivery(claim.id(), claim.lease())) return;
                    // The edit is already a full source-sized splice; do not normalize the whole movie again.
                    String deliveryRatio = claim.videoEdit() == null ? deliveryRatio(claim, nativeRatios) : null;
                    receive(claim, true, deliveryRatio, null, stage -> {
                        if (claim.videoEdit() != null) receiveVideoEdit(claim, connection, status.url(), stage);
                        else switch (route) {
                            case QWEN -> tokenPlan.downloadVideo(connection, status.url(), stage);
                            case ARK -> ark.downloadVideo(status.url(), stage);
                            case EXTERNAL -> externalMedia.downloadVideo(connection, key, upstreamId, status, stage);
                        }
                        return true;
                    });
                } else {
                    jobs.defer(claim.id(), claim.lease(), upstreamId, VIDEO_POLL_INTERVAL);
                }
            } else if (claim.videoEdit() != null) {
                submitVideoEdit(claim, connection, key);
            } else {
                if (qwen && (claim.hasReferenceImage() || claim.regionEdit() != null)) tokenPlan.requireSubmission(connection);
                GenerationInput input = claim.regionEdit() == null ? prepare(claim, qwen) : prepareRegionEdit(claim, connection);
                if (input != null) {
                    String deliveryRatio = deliveryRatio(claim, nativeRatios);
                    generate(claim, route, connection, key, input, deliveryRatio, nativeRatios);
                }
            }
        } catch (ArkClient.Rejected rejection) {
            if (poll && "PROVIDER_AUTH_FAILED".equals(rejection.code)) jobs.defer(claim.id(), claim.lease(), upstreamId, RETRY_DELAY);
            else fail(claim, rejection.code);
        } catch (IOException unavailable) {
            if (poll) jobs.defer(claim.id(), claim.lease(), upstreamId, RETRY_DELAY);
            else fail(claim, "PROVIDER_SUBMISSION_UNCONFIRMED");
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    private enum MediaRoute { QWEN, ARK, EXTERNAL }

    private static MediaRoute mediaRoute(ManagedProviders.Connection connection) {
        if (connection == null || MediaProviderRules.isArkMedia(connection.apiMode())
                || "OPENAI_COMPATIBLE".equals(connection.apiMode())) return MediaRoute.ARK;
        if (MediaProviderRules.isQwenMedia(connection.apiMode())) return MediaRoute.QWEN;
        return MediaRoute.EXTERNAL;
    }

    private void submitVideoEdit(Claim claim, ManagedProviders.Connection connection, String key)
            throws IOException, InterruptedException {
        tokenPlan.requireSubmission(connection);
        if (!timings.startPreparation(claim.id(), claim.lease())) return;
        var edit = claim.videoEdit();
        Path source = videoEditSource(claim);
        Path stage = media.stage(claim.id());
        final byte[] clip;
        try {
            clip = videoSegments.extract(source, stage, edit.startMs(), edit.endMs());
        } catch (VideoSegmentProcessor.UnavailableException unavailable) {
            throw new ArkClient.Rejected("VIDEO_EDIT_TRANSCODER_UNAVAILABLE");
        } catch (IOException unavailable) {
            throw new ArkClient.Rejected("VIDEO_EDIT_SOURCE_INVALID");
        } finally {
            Files.deleteIfExists(stage);
        }

        String instruction = claim.prompt();
        if (claim.optimizerId() != null && claim.optimizerVersion() != null) {
            try {
                instruction = productPrompts.prepareVideoEdit(claim.owner(), claim.optimizerId(), claim.optimizerVersion(),
                        instruction, edit.endMs() - edit.startMs());
            } catch (IOException | ApiException | DataAccessException | TransactionException unavailable) {
                throw preparationFailure(claim, unavailable);
            }
        }
        String prompt = "编辑视频1，只输出与视频1对应的新片段，不延长、不续写、不插入额外镜头。"
                + "保留片段开头和结尾的构图、主体位置与运动趋势，使修改后的片段能够与原视频前后衔接。"
                + "保持未要求改变的商品外观、包装文字和镜头连续性。仅修改画面，原视频声音将在本地保留。修改要求：\n"
                + instruction;
        if (!jobs.markGenerating(claim.id(), claim.lease())) return;
        String id = tokenPlan.createVideoEdit(connection, key, claim.providerModel(), prompt, claim.params(),
                edit.durationSeconds(), clip);
        jobs.defer(claim.id(), claim.lease(), id, VIDEO_POLL_INTERVAL);
    }

    private void receiveVideoEdit(Claim claim, ManagedProviders.Connection connection, String url, Path stage)
            throws IOException, InterruptedException {
        var edit = claim.videoEdit();
        Path source = videoEditSource(claim);
        Path replacement = media.stage(claim.id());
        try {
            tokenPlan.downloadVideo(connection, url, replacement);
            try {
                videoSegments.splice(source, replacement, stage, edit.startMs(), edit.endMs());
            } catch (VideoSegmentProcessor.UnavailableException unavailable) {
                throw new ArkClient.Rejected("VIDEO_EDIT_TRANSCODER_UNAVAILABLE");
            } catch (IOException invalid) {
                throw new ArkClient.Rejected("VIDEO_EDIT_SPLICE_FAILED");
            }
        } finally {
            Files.deleteIfExists(replacement);
        }
    }

    private Path videoEditSource(Claim claim) throws IOException {
        var source = claim.videoEdit().sourceId();
        if (!jobs.canReadVideoEditSource(claim.id(), claim.lease(), source)) {
            throw new ArkClient.Rejected("VIDEO_EDIT_SOURCE_UNAVAILABLE");
        }
        try {
            return media.posterSource(source);
        } catch (IOException unavailable) {
            throw new ArkClient.Rejected("VIDEO_EDIT_SOURCE_UNAVAILABLE");
        }
    }

    private GenerationInput prepare(Claim claim, boolean qwen) throws IOException {
        if (claim.optimizesTextPrompt()) {
            if (!timings.startPreparation(claim.id(), claim.lease())) return null;
            try {
                String prompt = productPrompts.prepareText(claim.owner(), claim.optimizerId(), claim.optimizerVersion(),
                        claim.type(), claim.prompt(), claim.params());
                return new GenerationInput(prompt, null);
            } catch (IOException | ApiException | DataAccessException | TransactionException unavailable) {
                throw preparationFailure(claim, unavailable);
            }
        }
        if (!claim.hasReferenceImage()) return new GenerationInput(claim.prompt(), null);
        if (!qwen) throw new ArkClient.Rejected("REFERENCE_MODEL_UNSUPPORTED");
        if (!timings.startPreparation(claim.id(), claim.lease())) return null;
        final String image;
        try {
            var source = jobs.taskInput(claim.id(), claim.lease());
            image = "data:" + source.contentType() + ";base64," + Base64.getEncoder().encodeToString(source.bytes());
        } catch (ApiException unavailable) {
            throw new ArkClient.Rejected("REFERENCE_IMAGE_UNAVAILABLE");
        }
        if (claim.optimizerId() == null || claim.optimizerVersion() == null) {
            if ("VIDEO".equals(claim.type()) && claim.optimizerId() == null && claim.optimizerVersion() == null) {
                return new GenerationInput(claim.prompt(), image);
            }
            throw new ArkClient.Rejected("VISION_MODEL_UNAVAILABLE");
        }
        final String prompt;
        try {
            prompt = productPrompts.prepare(claim.owner(), claim.optimizerId(), claim.optimizerVersion(),
                    claim.type(), claim.prompt(), claim.params(), image);
        } catch (IOException | ApiException | DataAccessException | TransactionException unavailable) {
            throw preparationFailure(claim, unavailable);
        }
        return new GenerationInput(prompt, image);
    }

    private GenerationInput prepareRegionEdit(Claim claim, ManagedProviders.Connection connection) throws IOException {
        if (connection == null || !TokenPlanClient.matches(connection.apiMode(), connection.baseUrl())
                || !TokenPlanClient.IMAGE_REFERENCE_MODEL.equals(claim.providerModel())) {
            throw new ArkClient.Rejected("REGION_EDIT_MODEL_UNAVAILABLE");
        }
        var edit = claim.regionEdit();
        if (!timings.startPreparation(claim.id(), claim.lease())) return null;
        RegionImageTools.Patch input;
        try {
            input = RegionImageTools.preparePatch(regionSource(claim), edit.rect(),
                    AspectRatioPolicy.nativeRatios("IMAGE", connection.apiMode(), claim.providerModel()));
        } catch (IOException | ApiException unavailable) {
            throw new ArkClient.Rejected("REGION_EDIT_SOURCE_INVALID");
        }
        try {
            var specs = new HashMap<>(claim.params());
            specs.put("ratio", input.ratio());
            String prompt = productPrompts.prepareRegionEdit(claim.owner(), claim.optimizerId(), claim.optimizerVersion(),
                    claim.prompt(), specs, input.region(), input.image());
            return new GenerationInput(prompt, input.image(), input);
        } catch (IOException | ApiException | DataAccessException | TransactionException unavailable) {
            throw preparationFailure(claim, unavailable);
        }
    }

    private byte[] regionSource(Claim claim) throws IOException {
        var edit = claim.regionEdit();
        if (edit.usesSnapshot()) return jobs.taskInput(claim.id(), claim.lease()).bytes();
        if ("TASK".equals(edit.sourceType()) && jobs.canReadMedia(claim.owner(), edit.sourceId(), edit.mediaIndex())) {
            return RegionImageTools.readSource(media.openStoredImage(edit.sourceId(), edit.mediaIndex()));
        }
        throw new IOException("Image edit source unavailable");
    }

    private static ArkClient.Rejected preparationFailure(Claim claim, Exception failure) {
        String reason = failure instanceof ApiException api ? api.code() : failure.getClass().getSimpleName();
        LOG.warn("Generation preparation failed: job={} reason={}", claim.id(), reason);
        return new ArkClient.Rejected(claim.optimizesTextPrompt() ? "PROMPT_OPTIMIZATION_FAILED" : "PRODUCT_UNDERSTANDING_FAILED");
    }

    private String deliveryRatio(Claim claim, List<String> nativeRatios) throws IOException {
        if (!claim.adaptAspectRatio() || claim.videoEdit() != null) return null;
        String wanted = String.valueOf(claim.params().get("ratio"));
        if (!AspectRatioPolicy.ADAPTIVE.equals(wanted) || nativeRatios.contains(wanted)) return wanted;
        if (!claim.hasReferenceImage()) return AspectRatioPolicy.DEFAULT_VIDEO_RATIO;
        try {
            return AspectRatioPolicy.boundedReferenceRatio(RegionImageTools.displayAspect(jobs.taskInput(claim.id(), claim.lease()).bytes()));
        } catch (ApiException | IOException invalid) {
            throw new ArkClient.Rejected("REFERENCE_IMAGE_UNAVAILABLE");
        }
    }

    private static Map<String, Object> supplierParameters(Claim claim, String ratio, List<String> nativeRatios) throws IOException {
        String nativeRatio = ratio == null ? null : AspectRatioPolicy.nearestNativeRatio(ratio, nativeRatios);
        if (ratio != null && nativeRatio == null) throw new ArkClient.Rejected("UNSUPPORTED_PARAMETERS");
        boolean changesRatio = nativeRatio != null && !nativeRatio.equals(claim.params().get("ratio"));
        if (!changesRatio && !claim.params().containsKey("commerce") && !claim.params().containsKey("videoAudio")) return claim.params();
        var parameters = new HashMap<>(claim.params());
        if (changesRatio) parameters.put("ratio", nativeRatio);
        parameters.remove("commerce");
        parameters.remove("videoAudio");
        return parameters;
    }

    private void generate(Claim claim, MediaRoute route, ManagedProviders.Connection connection, String key,
            GenerationInput input, String ratio, List<String> nativeRatios) throws IOException, InterruptedException {
        var supplier = new HashMap<>(supplierParameters(claim, ratio, nativeRatios));
        if (input.patch() != null) supplier.put("ratio", input.patch().ratio());
        if ("IMAGE".equals(claim.type())) {
            receive(claim, false, ratio, input.patch(), stage -> {
                if (!jobs.markGenerating(claim.id(), claim.lease())) return false;
                if (route == MediaRoute.QWEN) {
                    var url = tokenPlan.requestImage(connection, key, claim.providerModel(), input.prompt(),
                            supplier, input.image(), claim.optimizesTextPrompt());
                    if (!timings.startDelivery(claim.id(), claim.lease())) return false;
                    tokenPlan.downloadImage(connection, url, stage);
                } else {
                    if (route == MediaRoute.ARK) ark.createImage(connection, key, claim.providerModel(), input.prompt(), supplier, stage);
                    else externalMedia.createImage(connection, key, claim.providerModel(), input.prompt(), supplier, stage);
                    if (!timings.startDelivery(claim.id(), claim.lease())) return false;
                }
                return true;
            });
        } else if ("VIDEO".equals(claim.type())) {
            if (!jobs.markGenerating(claim.id(), claim.lease())) return;
            String id = switch (route) {
                case QWEN -> tokenPlan.createVideo(connection, key, claim.providerModel(), input.prompt(), supplier, input.image());
                case ARK -> ark.createVideo(connection, key, claim.providerModel(), input.prompt(), supplier, claim.owner());
                case EXTERNAL -> externalMedia.createVideo(connection, key, claim.providerModel(), input.prompt(), supplier);
            };
            jobs.defer(claim.id(), claim.lease(), id, VIDEO_POLL_INTERVAL);
        } else {
            fail(claim, "PROVIDER_TYPE_UNSUPPORTED");
        }
    }

    private boolean adaptForDelivery(Claim claim, Path stage, boolean video, String ratio, RegionImageTools.Patch patch)
            throws IOException, InterruptedException {
        String quality = String.valueOf(claim.params().get("quality"));
        if (patch == null && ratio == null && (video || !"4K".equals(quality))) return true;
        while (!mediaAdaptationSlots.tryAcquire(20, TimeUnit.SECONDS)) {
            if (!jobs.renew(claim.id(), claim.lease())) return false;
        }
        try {
            if (!jobs.renew(claim.id(), claim.lease())) return false;
            Path converted = media.stage(claim.id());
            try {
                boolean replaced;
                if (patch != null) {
                    RegionImageTools.composePatch(regionSource(claim), claim.regionEdit().rect(), stage, converted, patch);
                    replaced = true;
                } else if (ratio == null) {
                    RegionImageTools.enlargeForDelivery(stage, converted, String.valueOf(claim.params().get("ratio")));
                    replaced = true;
                } else if (video) {
                    replaced = videoSegments.normalizeForDelivery(stage, converted, ratio, quality);
                } else {
                    replaced = RegionImageTools.normalizeForDelivery(stage, converted, ratio, quality);
                }
                if (replaced) {
                    Files.move(converted, stage, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(converted);
            }
            return true;
        } catch (IOException failure) {
            throw new ArkClient.Rejected(patch != null ? "REGION_EDIT_OUTPUT_INVALID"
                    : video ? "VIDEO_OUTPUT_INVALID" : "IMAGE_OUTPUT_INVALID");
        } finally {
            mediaAdaptationSlots.release();
        }
    }

    private record GenerationInput(String prompt, String image, RegionImageTools.Patch patch) {
        GenerationInput(String prompt, String image) {
            this(prompt, image, null);
        }
        @Override public String toString() { return "GenerationInput[redacted]"; }
    }

    private void receive(Claim claim, boolean video, String ratio, RegionImageTools.Patch patch, MediaTransfer transfer)
            throws IOException, InterruptedException {
        Path stage = media.stage(claim.id());
        try {
            if (!transfer.receive(stage) || !adaptForDelivery(claim, stage, video, ratio, patch)) return;
            if (!jobs.renew(claim.id(), claim.lease())) return;
            if (isCommerce(claim)) {
                final Path original;
                try {
                    original = media.storeCommerceSource(claim.id(), stage, video);
                } catch (IOException unavailable) {
                    failCommerce(claim);
                    return;
                }
                completeCommerce(claim, original);
            } else {
                publishCompleted(claim, stage, video);
            }
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    private static boolean isCommerce(Claim claim) {
        return claim.params().containsKey("commerce") && switch (claim.type()) {
            case "VIDEO" -> claim.videoEdit() == null;
            case "IMAGE" -> claim.regionEdit() == null;
            default -> false;
        };
    }

    private boolean resumeCommerce(Claim claim) throws InterruptedException {
        var selection = claim.commerceSource();
        boolean video = "VIDEO".equals(claim.type());
        if (selection != null && !timings.startDelivery(claim.id(), claim.lease())) return true;
        try {
            Path original = media.commerceSource(claim.id(), video);
            if (original == null && selection != null) {
                if (!jobs.canReadCommerceSource(claim.id(), claim.lease(), selection)) {
                    fail(claim, "COMMERCE_ORIGINAL_UNAVAILABLE");
                    return true;
                }
                final Path input;
                try {
                    input = media.openCommerceInput(selection.sourceId(), selection.mediaIndex(), video, selection.alreadyComposed());
                } catch (IOException unavailable) {
                    fail(claim, "COMMERCE_ORIGINAL_UNAVAILABLE");
                    return true;
                }
                Path stage = media.stage(claim.id());
                try {
                    try (var bytes = Files.newInputStream(input, LinkOption.NOFOLLOW_LINKS)) {
                        Files.copy(bytes, stage, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (!jobs.renew(claim.id(), claim.lease())) return true;
                    original = media.storeCommerceSource(claim.id(), stage, video);
                } finally {
                    Files.deleteIfExists(stage);
                }
            }
            if (original == null) return false;
            completeCommerce(claim, original);
            return true;
        } catch (IOException unavailable) {
            failCommerce(claim);
            return true;
        }
    }

    private void checkCommerceReady(Claim claim) throws IOException, InterruptedException {
        Object settings = claim.params().get("commerce");
        try {
            if ("VIDEO".equals(claim.type())) {
                var options = CommerceVideoRenderer.Options.from(settings);
                commerceVideo.checkReady(options, commerceLogo(claim, options.brand()));
            } else {
                var brand = CommerceImageRenderer.options(settings);
                commerceImage.checkReady(brand, commerceLogo(claim, brand));
            }
        } catch (IOException | ApiException unavailable) {
            throw new ArkClient.Rejected("VIDEO".equals(claim.type()) ? "COMMERCE_RENDER_UNAVAILABLE" : "COMMERCE_IMAGE_RENDER_UNAVAILABLE");
        }
    }

    private byte[] commerceLogo(Claim claim, CommerceArtwork.Brand brand) {
        return brand.uploaded() ? jobs.taskCommerceLogo(claim.id(), claim.lease()) : null;
    }

    private CommerceVideoRenderer.Audio commerceAudio(Claim claim) throws IOException {
        if (!claim.params().containsKey("videoAudio")) return CommerceVideoRenderer.Audio.NONE;
        if (!(claim.params().get("videoAudio") instanceof Map<?, ?> settings) || claim.commerceSource() == null) {
            throw new IOException("Invalid project video audio configuration");
        }
        var project = claim.commerceSource().projectId();
        var music = readAudioAsset(claim.owner(), project, settings.get("musicAssetId"), "MUSIC");
        var voice = readAudioAsset(claim.owner(), project, settings.get("voiceAssetId"), "VOICE");
        return new CommerceVideoRenderer.Audio(music, voice, Boolean.TRUE.equals(settings.get("muteOriginal")));
    }

    private ReleaseAudioAssetStore.Asset readAudioAsset(UUID owner, UUID project, Object value, String kind) throws IOException {
        if (value == null) return null;
        if (!(value instanceof String id)) throw new IOException("Invalid project audio asset identifier");
        final UUID asset;
        try {
            asset = UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid project audio asset identifier", invalid);
        }
        return audioAssets.require(owner, project, asset, kind);
    }

    private void completeCommerce(Claim claim, Path source) throws InterruptedException {
        while (!mediaAdaptationSlots.tryAcquire(20, TimeUnit.SECONDS)) {
            if (!jobs.renew(claim.id(), claim.lease())) return;
        }
        try {
            if (!jobs.renew(claim.id(), claim.lease())) return;
            boolean video = "VIDEO".equals(claim.type());
            media.sweepCommerceStages(claim.id());
            if (media.commerceResultStored(claim.id(), video)) {
                // An earlier lease may have published the finished media before settling the task.
                settlePublished(claim);
                return;
            }
            Path composed = media.stage(claim.id());
            try {
                Object settings = claim.params().get("commerce");
                try {
                    if (video) {
                        var options = CommerceVideoRenderer.Options.from(settings);
                        commerceVideo.render(source, composed, options, commerceLogo(claim, options.brand()), commerceAudio(claim));
                    } else {
                        var brand = CommerceImageRenderer.options(settings);
                        commerceImage.render(source, composed, brand, commerceLogo(claim, brand));
                    }
                } catch (ApiException unavailable) {
                    failCommerce(claim);
                    return;
                }
                if (jobs.renew(claim.id(), claim.lease())) publishCompleted(claim, composed, video);
            } finally {
                Files.deleteIfExists(composed);
            }
        } catch (IOException unavailable) {
            failCommerce(claim);
        } finally {
            mediaAdaptationSlots.release();
        }
    }

    private void failCommerce(Claim claim) {
        String reason = "VIDEO".equals(claim.type()) ? "COMMERCE_RENDER_FAILED" : "COMMERCE_IMAGE_RENDER_FAILED";
        if (!jobs.fail(claim.id(), claim.lease(), reason)) return;
        LOG.warn("Commerce composition failed: job={}", claim.id());
        try {
            media.removePublished(claim.id());
        } catch (IOException unavailable) {
            LOG.warn("Commerce media cleanup failed: job={}", claim.id());
        }
    }

    private void publishCompleted(Claim claim, Path stage, boolean video) throws IOException {
        media.publish(claim.id(), stage, video);
        settlePublished(claim);
    }

    private void settlePublished(Claim claim) {
        var result = "/api/v1/generation/tasks/" + claim.id() + "/media/0";
        jobs.succeed(claim.id(), claim.lease(), List.of(result));
    }

    private void fail(Claim claim, String reason) {
        if (jobs.fail(claim.id(), claim.lease(), reason)) LOG.warn("Generation failed: job={} code={}", claim.id(), reason);
    }

    @FunctionalInterface
    private interface MediaTransfer {
        boolean receive(Path stage) throws IOException, InterruptedException;
    }
}
