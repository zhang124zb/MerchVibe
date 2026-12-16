package com.guangxu.studio.release.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.guangxu.studio.ApiException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** Synthetic media completion through the real transactional service and worker database role. */
public final class JobFinishFixture {
    @Configuration
    @EnableTransactionManagement
    @Import({ReleaseJobs.class, ReleaseCatalog.class, ReleaseJson.class, ReleaseCanvasProjects.class,
        ReleaseCommerce.class, ReleaseCommerceLogoStore.class, ReleaseSkillPricing.class,
        ManagedProviders.class, ProviderSecretCipher.class, ProviderHttp.class})
    static class Config {
        @Bean DriverManagerDataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("STUDIO_JDBC_URL"), System.getenv("STUDIO_DB_USER"), System.getenv("STUDIO_DB_PASSWORD"));
        }
        @Bean JdbcTemplate jdbc(DriverManagerDataSource source) { return new JdbcTemplate(source); }
        @Bean PlatformTransactionManager transactionManager(DriverManagerDataSource source) { return new DataSourceTransactionManager(source); }
        @Bean ObjectMapper mapper() { return new ObjectMapper().findAndRegisterModules(); }
    }

    public static void main(String[] args) throws Exception {
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE"))) throw new IllegalArgumentException("Test marker required");
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("release");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic-test-fixture",
                Map.of("studio.release.provider-aliases", "ark-fixture")));
            context.register(Config.class);
            context.refresh();
            ReleaseJobs jobs = context.getBean(ReleaseJobs.class);
            var claim = jobs.claim().orElseThrow();
            if (!claim.id().toString().equals(args[0])) throw new AssertionError("Unexpected claimed job");
            if ("true".equals(System.getenv("STUDIO_TEST_FAIL_TASK"))) {
                if (jobs.fail(claim.id(), UUID.randomUUID(), "FIXTURE_FAILURE")) throw new AssertionError("Foreign lease settled a task");
                if (!jobs.fail(claim.id(), claim.lease(), "FIXTURE_FAILURE")) throw new AssertionError("Failure did not release the hold");
                if (jobs.fail(claim.id(), claim.lease(), "FIXTURE_FAILURE")) throw new AssertionError("Duplicate failure released twice");
                return;
            }
            if ("true".equals(System.getenv("STUDIO_TEST_FAIL_CANVAS_EDIT"))) {
                if (claim.regionEdit() == null || !claim.regionEdit().autoReplace() || claim.optimizerId() == null
                        || claim.optimizerVersion() == null || !"UNDERSTANDING".equals(jobs.userTask(claim.owner(), claim.id()).get("stage"))) {
                    throw new AssertionError("Canvas edit did not pin the optimizer and start understanding");
                }
                if (!jobs.fail(claim.id(), claim.lease(), "FIXTURE_EDIT_FAILURE")) {
                    throw new AssertionError("Synthetic canvas edit failure was not settled");
                }
                return;
            }
            if (args.length > 1) {
                verifyProductClaim(jobs, claim, args[1], context.getBean(JdbcTemplate.class));
                return;
            }
            String imageOptimizer = System.getenv("STUDIO_TEST_EXPECTED_IMAGE_OPTIMIZER");
            if (imageOptimizer != null) {
                verifyOptimizedImageClaim(jobs, claim, context.getBean(JdbcTemplate.class), imageOptimizer);
                return;
            }
            String assetDigest = System.getenv("STUDIO_TEST_CANVAS_ASSET_SHA256");
            if (assetDigest != null) {
                if ((!claim.hasReferenceImage() && (claim.regionEdit() == null || !claim.regionEdit().usesSnapshot()))
                        || claim.optimizerId() == null || claim.optimizerVersion() == null) {
                    throw new AssertionError("Project asset was not prepared for image understanding");
                }
                var input = jobs.taskInput(claim.id(), claim.lease());
                if (!assetDigest.equals(sha256(input.bytes()))) throw new AssertionError("Project asset snapshot differed from upload");
            }
            String videoEditSource = System.getenv("STUDIO_TEST_VIDEO_EDIT_SOURCE");
            if (videoEditSource != null) {
                UUID source = UUID.fromString(videoEditSource);
                if (claim.videoEdit() == null || !source.equals(claim.videoEdit().sourceId())
                        || jobs.canReadVideoEditSource(claim.id(), UUID.randomUUID(), source)
                        || jobs.canReadVideoEditSource(claim.id(), claim.lease(), UUID.randomUUID())
                        || !jobs.canReadVideoEditSource(claim.id(), claim.lease(), source)) {
                    throw new AssertionError("Video edit source was not scoped to the matching worker lease");
                }
            }
            List<String> urls = List.of("/api/v1/generation/tasks/" + claim.id() + "/media/0");
            if (jobs.succeed(claim.id(), UUID.randomUUID(), urls)) throw new AssertionError("Foreign lease settled a task");
            if (!jobs.succeed(claim.id(), claim.lease(), urls)) throw new AssertionError("Success was not captured");
            if (jobs.succeed(claim.id(), claim.lease(), urls)) throw new AssertionError("Duplicate success captured twice");
            if (jobs.fail(claim.id(), claim.lease(), "FIXTURE_LATE_FAILURE")) throw new AssertionError("Late failure overwrote success");
            if (assetDigest != null) verifySnapshotCleaned(context.getBean(JdbcTemplate.class), claim.id());
        }
    }

    private static void verifyOptimizedImageClaim(ReleaseJobs jobs, ReleaseJobs.Claim claim, JdbcTemplate db,
            String expectedProviderModel) {
        if (claim.hasReferenceImage() || claim.optimizerId() == null || claim.optimizerVersion() == null
                || !"OPTIMIZING_PROMPT".equals(jobs.userTask(claim.owner(), claim.id()).get("stage"))) {
            throw new AssertionError("Text-to-image claim did not pin the expected text optimizer and mark preparation");
        }
        String actualProviderModel = db.queryForObject("select provider_model from studio_model_revision where id = ?",
                String.class, claim.optimizerId());
        if (!expectedProviderModel.equals(actualProviderModel)) throw new AssertionError("Unexpected text optimizer model");
        if (!jobs.markGenerating(claim.id(), claim.lease())
                || !"GENERATING".equals(jobs.userTask(claim.owner(), claim.id()).get("stage"))) {
            throw new AssertionError("Prepared text-to-image task did not mark generation");
        }
        if (!jobs.fail(claim.id(), claim.lease(), "FIXTURE_IMAGE_FAILURE")) {
            throw new AssertionError("Synthetic text-to-image failure was not settled");
        }
    }

    private static void verifyProductClaim(ReleaseJobs jobs, ReleaseJobs.Claim claim, String digest, JdbcTemplate db) throws Exception {
        boolean firstFrame = "true".equals(System.getenv("STUDIO_TEST_VIDEO_FIRST_FRAME"));
        if (claim.referenceImageId() == null || (firstFrame
                ? !"VIDEO".equals(claim.type()) || claim.optimizerId() != null || claim.optimizerVersion() != null
                : claim.optimizerId() == null || claim.optimizerVersion() == null || claim.optimizerVersion() < 1)) {
            throw new AssertionError("Product claim did not pin both inputs");
        }
        if (!"UNDERSTANDING".equals(jobs.userTask(claim.owner(), claim.id()).get("stage"))) {
            throw new AssertionError("Product claim did not mark understanding");
        }
        UUID wrongLease = UUID.randomUUID();
        try {
            jobs.taskInput(claim.id(), wrongLease);
            throw new AssertionError("Snapshot readable without its lease");
        } catch (ApiException e) {
            if (!"REFERENCE_IMAGE_UNAVAILABLE".equals(e.code())) throw e;
        }
        var input = jobs.taskInput(claim.id(), claim.lease());
        if (!(firstFrame ? "image/png" : "image/jpeg").equals(input.contentType()) || !digest.equals(sha256(input.bytes()))) {
            throw new AssertionError("Task snapshot differed from the removed original");
        }
        if (jobs.markGenerating(claim.id(), wrongLease) || !jobs.markGenerating(claim.id(), claim.lease())) {
            throw new AssertionError("Worker stage lease validation failed");
        }
        if (!"GENERATING".equals(jobs.userTask(claim.owner(), claim.id()).get("stage"))) {
            throw new AssertionError("Prepared product task did not mark generation");
        }
        if (!jobs.fail(claim.id(), claim.lease(), "FIXTURE_PRODUCT_FAILURE")) {
            throw new AssertionError("Synthetic failure was not settled");
        }
        verifySnapshotCleaned(db, claim.id());
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void verifySnapshotCleaned(JdbcTemplate db, UUID task) {
        if (!Integer.valueOf(0).equals(db.queryForObject(
                "select count(*) from studio_task_reference_image where task_id = ?", Integer.class, task))) {
            throw new AssertionError("Terminal task retained the private snapshot");
        }
    }
}
