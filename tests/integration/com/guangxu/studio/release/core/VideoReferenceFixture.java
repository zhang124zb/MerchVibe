package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.ReferenceImageStore;
import com.guangxu.studio.release.ReferenceImageStore.TaskInput;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

/** In-process first-frame regression: real image validation, no database or provider requests. */
public final class VideoReferenceFixture {
    private static final UUID OWNER = UUID.randomUUID();
    private static final UUID TASK = UUID.randomUUID();
    private static final UUID LEASE = UUID.randomUUID();
    private static int checks;

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("merchvibe-video-reference-");
        try {
            var storeConstructor = ReferenceImageStore.class.getDeclaredConstructor(String.class);
            storeConstructor.setAccessible(true);
            var store = storeConstructor.newInstance(work.toString());
            var bytes = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(260, 260, BufferedImage.TYPE_INT_RGB), "png", bytes);
            Method save = ReferenceImageStore.class.getDeclaredMethod("save", UUID.class, java.io.InputStream.class);
            save.setAccessible(true);
            Object image = save.invoke(store, OWNER, new ByteArrayInputStream(bytes.toByteArray()));
            Method imageId = image.getClass().getDeclaredMethod("id");
            imageId.setAccessible(true);
            UUID reference = (UUID) imageId.invoke(image);
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("references", store);
            var catalog = new Catalog();
            var jobs = new Jobs(catalog, beans, store.snapshot(OWNER, reference, true));
            Method optimizer = ReleaseJobs.class.getDeclaredMethod("generationOptimizer", UUID.class,
                ReleaseCatalog.Model.class, UUID.class, ReleaseJobs.AssetReference.class, boolean.class);
            optimizer.setAccessible(true);
            for (String apiMode : List.of("TOKEN_PLAN", "QWEN_METERED")) {
                var video = model("VIDEO", apiMode, "wan3.0-video");
                check(invoke(optimizer, jobs, OWNER, video, reference, null, false) == null, "direct first frame needs no analyzer");
                check(invoke(optimizer, jobs, OWNER, video, reference, null, true) == null, "missing optional analyzer falls back before billing");
                expect("REFERENCE_IMAGE_NOT_FOUND", () -> invoke(optimizer, jobs, UUID.randomUUID(), video, reference, null, true));
            }
            var imageModel = model("IMAGE", "TOKEN_PLAN", "qwen-image-3.0-pro");
            expect("VISION_MODEL_UNAVAILABLE", () -> invoke(optimizer, jobs, OWNER, imageModel, reference, null, false));
            expect("REFERENCE_MODEL_UNSUPPORTED", () -> invoke(optimizer, jobs, OWNER,
                model("VIDEO", "TOKEN_PLAN", "happyhorse-1.1-t2v"), reference, null, true));
            var analyzer = model("PROMPT", "OPENAI_COMPATIBLE", "fixture-vision");
            catalog.vision = List.of(analyzer);
            var video = model("VIDEO", "TOKEN_PLAN", "wan3.0-video");
            check(invoke(optimizer, jobs, OWNER, video, reference, null, true) == analyzer, "optional available analyzer is pinned");
            check(invoke(optimizer, jobs, OWNER, video, reference, null, false) == null, "direct video stays free of analysis even when available");
            check(invoke(optimizer, jobs, OWNER, imageModel, reference, null, false) == analyzer, "image contract retains required analyzer");
            workerChecks(jobs, reference, bytes.toByteArray());
            System.out.println("Video reference checks passed: " + checks + " (no database or network)");
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void workerChecks(Jobs jobs, UUID reference, byte[] bytes) throws Exception {
        Class<?> workerClass = Class.forName("com.guangxu.studio.release.provider.ReleaseWorker");
        var constructor = workerClass.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var timings = new ReleaseTaskTimings(null) {
            @Override public boolean startPreparation(UUID id, UUID lease) { return true; }
        };
        Object worker = constructor.newInstance(jobs, null, null, null, null, null, null, null,
            timings, null, null, null, null, 1, 1500L);
        Method prepare = workerClass.getDeclaredMethod("prepare", ReleaseJobs.Claim.class, boolean.class);
        prepare.setAccessible(true);
        try {
            Object input = invoke(prepare, worker, claim("VIDEO", reference, LEASE), true);
            Method prompt = input.getClass().getDeclaredMethod("prompt");
            Method image = input.getClass().getDeclaredMethod("image");
            prompt.setAccessible(true);
            image.setAccessible(true);
            check("Keep the product; move the camera".equals(prompt.invoke(input)), "worker retains the original video prompt");
            check(("data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)).equals(image.invoke(input)),
                "worker retains the complete first-frame snapshot without an analyzer");
            expect("REFERENCE_MODEL_UNSUPPORTED", () -> invoke(prepare, worker, claim("VIDEO", reference, LEASE), false));
            expect("REFERENCE_IMAGE_UNAVAILABLE", () -> invoke(prepare, worker, claim("VIDEO", reference, UUID.randomUUID()), true));
            expect("VISION_MODEL_UNAVAILABLE", () -> invoke(prepare, worker, claim("IMAGE", reference, LEASE), true));
        } finally {
            Method stop = workerClass.getDeclaredMethod("stopDispatch");
            stop.setAccessible(true);
            stop.invoke(worker);
        }
    }

    private static ReleaseJobs.Claim claim(String type, UUID reference, UUID lease) {
        return new ReleaseJobs.Claim(TASK, lease, OWNER, "fixture", "fixture", "wan3.0-video", type, "ECONOMY",
            "Keep the product; move the camera", Map.of("ratio", "16:9", "quality", "480P", "duration", 4),
            null, 1, reference, true, null, null, null, null, true);
    }

    private static ReleaseCatalog.Model model(String type, String apiMode, String providerModel) {
        return new ReleaseCatalog.Model(UUID.randomUUID(), OWNER, UUID.randomUUID(), "fixture", providerModel,
            "Fixture", "PRO", type, "ECONOMY", BigDecimal.ONE, "16:9", "480P", 4, "PUBLISHED",
            1, 0, 1, false, false, null, null, null, apiMode);
    }

    private static final class Catalog extends ReleaseCatalog {
        List<Model> vision = List.of();
        Catalog() { super(null, "fixture", null, null); }
        @Override public List<Model> visionPromptCandidates(UUID account) { return vision; }
        @Override public boolean referenceImageSupported(Model model) {
            return MediaProviderRules.supportsReferenceImage(model.providerApiMode(), model.providerModel(), model.type());
        }
    }

    private static final class Jobs extends ReleaseJobs {
        private final TaskInput input;
        Jobs(Catalog catalog, DefaultListableBeanFactory beans, TaskInput input) {
            super(null, catalog, new ReleaseJson(new ObjectMapper()), null, beans.getBeanProvider(ReferenceImageStore.class),
                null, null, null, null, null, 1, 1, "");
            this.input = input;
        }
        @Override public TaskInput taskInput(UUID id, UUID lease) {
            if (!TASK.equals(id) || !LEASE.equals(lease)) throw new ApiException(404, "REFERENCE_IMAGE_UNAVAILABLE", "Fixture lease mismatch");
            return input;
        }
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            throw failure;
        }
    }

    private interface Action { void run() throws Exception; }

    private static void expect(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (ApiException failure) { check(code.equals(failure.code()), "API rejection: " + code); }
        catch (java.io.IOException failure) {
            var field = failure.getClass().getDeclaredField("code");
            field.setAccessible(true);
            check(code.equals(field.get(failure)), "worker rejection: " + code);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
