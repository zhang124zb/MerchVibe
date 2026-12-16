package com.guangxu.studio.release.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Two worker instances share a disposable database and never call a provider. */
public final class HighSpeedDispatchFixture {
    private final JdbcTemplate owner;
    private final UUID admin = UUID.randomUUID();
    private final UUID account = UUID.randomUUID();
    private final UUID primary = UUID.randomUUID();
    private final UUID secondary = UUID.randomUUID();

    private HighSpeedDispatchFixture(String url) {
        owner = new JdbcTemplate(new DriverManagerDataSource(url,
            System.getenv("STUDIO_TEST_DB_USER"), System.getenv("STUDIO_TEST_DB_PASSWORD")));
    }

    public static void main(String[] args) throws Exception {
        String url = System.getenv("STUDIO_JDBC_URL");
        if (!"true".equals(System.getenv("STUDIO_TEST_ALLOW_DATABASE_CREATE")) || url == null
                || !url.matches("jdbc:postgresql://(127[.]0[.]0[.]1|localhost):[0-9]+/guangxu_test_[a-z0-9]+")) {
            throw new IllegalArgumentException("Only a marked disposable loopback test database is permitted");
        }
        var fixture = new HighSpeedDispatchFixture(url);
        try {
            fixture.check();
        } finally {
            fixture.cleanup();
        }
    }

    private void check() throws Exception {
        owner.update("insert into studio_admin_account(id,email,name,password_hash) values (?,?,'Dispatch fixture','unused')",
            admin, admin + "@dispatch.example.test");
        owner.update("insert into studio_account(id,email,name,password_hash) values (?,?,'Dispatch fixture','unused')",
            account, account + "@dispatch.example.test");
        owner.update("insert into studio_wallet(account_id,plan,credits,held) values (?,'PRO',20,0)", account);
        owner.update("insert into studio_provider_connection(id,name,alias) values (?,'Primary fixture','dispatch-primary'), (?,'Secondary fixture','dispatch-secondary')", primary, secondary);
        UUID image = model(primary, "IMAGE", "HIGH_SPEED");
        UUID video = model(primary, "VIDEO", "HIGH_SPEED");
        UUID otherVideo = model(secondary, "VIDEO", "HIGH_SPEED");
        UUID economy = model(primary, "VIDEO", "ECONOMY");
        UUID firstVideo = task(video, "HIGH_SPEED");
        UUID waitingVideo = task(video, "HIGH_SPEED");
        UUID firstImage = task(image, "HIGH_SPEED");
        UUID waitingImage = task(image, "HIGH_SPEED");
        UUID secondProviderVideo = task(otherVideo, "HIGH_SPEED");
        UUID economyVideo = task(economy, "ECONOMY");

        try (var one = worker(); var two = worker(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            ReleaseJobs first = one.getBean(ReleaseJobs.class);
            ReleaseJobs second = two.getBean(ReleaseJobs.class);
            CountDownLatch go = new CountDownLatch(1);
            var a = pool.submit(() -> { go.await(); return first.claim("HIGH_SPEED").orElseThrow(); });
            var b = pool.submit(() -> { go.await(); return second.claim("HIGH_SPEED").orElseThrow(); });
            go.countDown();
            var claims = List.of(a.get(), b.get());
            equal(Set.of(firstImage, firstVideo), Set.of(claims.get(0).id(), claims.get(1).id()));
            var videoClaim = claims.stream().filter(item -> item.id().equals(firstVideo)).findFirst().orElseThrow();
            var imageClaim = claims.stream().filter(item -> item.id().equals(firstImage)).findFirst().orElseThrow();
            equal(false, videoClaim.adaptAspectRatio());
            equal(false, imageClaim.adaptAspectRatio());
            equal(true, first.markGenerating(videoClaim.id(), videoClaim.lease()));
            equal(true, first.defer(videoClaim.id(), videoClaim.lease(), "fixture-video-id", Duration.ofMinutes(1)));
            equal(secondProviderVideo, second.claim("HIGH_SPEED").orElseThrow().id());
            equal(Optional.empty(), first.claim("HIGH_SPEED"));
            equal(economyVideo, second.claim("ECONOMY").orElseThrow().id());
            equal(true, first.fail(imageClaim.id(), imageClaim.lease(), "FIXTURE_IMAGE_FINISHED"));
            equal(waitingImage, second.claim("HIGH_SPEED").orElseThrow().id());

            owner.update("update studio_generation_task set available_at = clock_timestamp() where id = ?", firstVideo);
            var poll = first.claim("HIGH_SPEED").orElseThrow();
            equal(firstVideo, poll.id());
            equal("fixture-video-id", poll.upstreamJobId());
            equal(2, poll.attempts());
            var timings = one.getBean(ReleaseTaskTimings.class);
            equal(false, timings.startDelivery(firstVideo, videoClaim.lease()));
            equal(true, timings.startDelivery(firstVideo, poll.lease()));
            equal(true, first.succeed(firstVideo, poll.lease(), List.of("/api/v1/generation/tasks/" + firstVideo + "/media/0")));
            equal(waitingVideo, second.claim("HIGH_SPEED").orElseThrow().id());
            var task = first.adminTasks().stream().filter(row -> row.id().equals(firstVideo)).findFirst().orElseThrow();
            var adminView = task.view("test-reference", true);
            if (!(adminView.get("timings") instanceof Map<?, ?> stages)) throw new AssertionError("Missing task timings");
            for (String phase : List.of("queueMs", "providerGenerationMs", "deliveryMs")) {
                if (!(stages.get(phase) instanceof Number millis) || millis.longValue() < 0) throw new AssertionError("Missing " + phase);
            }
            equal(false, stages.containsKey("productPreparationMs"));
            equal(false, task.userView().containsKey("timings"));

            owner.update("update studio_model_revision set ratio_options = '[\"1:1\",\"16:9\"]'::jsonb where id = ?", image);
            ReleaseCatalog.Model existingModel = one.getBean(ReleaseCatalog.class).get(image);
            equal("1:1", existingModel.ratios().getFirst());
            equal(true, existingModel.ratios().contains("9:21"));
            equal(true, existingModel.supportsTaskRatio(Map.of("ratio", "9:21"), true));
            equal(false, existingModel.supportsTaskRatio(Map.of("ratio", "9:21"), false));
        }
    }

    private UUID model(UUID provider, String type, String mode) {
        UUID model = UUID.randomUUID();
        boolean video = "VIDEO".equals(type);
        owner.update("""
            insert into studio_model_revision(id,created_by,provider_id,provider_model,name,tier,type,mode,cost,ratio,quality,duration,status)
            values (?, ?, ?, 'ep-dispatch-fixture', 'Dispatch fixture', 'PRO', ?, ?, 1, '1:1', ?, ?, 'PUBLISHED')
            """, model, admin, provider, type, mode, video ? "480P" : "2K", video ? 4 : null);
        return model;
    }

    private UUID task(UUID model, String mode) {
        UUID quote = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        owner.update("""
            insert into studio_generation_quote(id,account_id,model_id,model_version,prompt,params,points,expires_at,generation_mode)
            select ?,?,m.id,1,'Dispatch fixture',
                jsonb_strip_nulls(jsonb_build_object('ratio',m.ratio,'quality',m.quality,'duration',m.duration,'quantity',1)),
                1,clock_timestamp()+interval '5 minutes',?
            from studio_model_revision m where m.id=?
            """, quote, account, mode, model);
        owner.update("""
            insert into studio_generation_task(id,account_id,quote_id,idempotency_key,generation_plan)
            values (?,?,?,?,'PRO')
            """, task, account, quote, task.toString());
        owner.update("update studio_wallet set held=held+1 where account_id=?", account);
        owner.update("insert into studio_wallet_ledger(account_id,task_id,operation,amount) values (?,?,'HOLD',1)", account,task);
        return task;
    }

    private static AnnotationConfigApplicationContext worker() {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().setActiveProfiles("release", "worker");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("dispatch-fixture", Map.of(
            "studio.release.provider-aliases", "dispatch-primary,dispatch-secondary",
            "studio.release.high-speed-provider-limits", "dispatch-primary:1:1")));
        context.register(JobFinishFixture.Config.class, ReleaseTaskTimings.class);
        context.refresh();
        return context;
    }

    private void cleanup() {
        owner.update("delete from studio_wallet_ledger where account_id=?", account);
        owner.update("delete from studio_generation_task where account_id=?", account);
        owner.update("delete from studio_generation_quote where account_id=?", account);
        owner.update("delete from studio_wallet where account_id=?", account);
        owner.update("delete from studio_account where id=?", account);
        owner.update("delete from studio_model_revision where created_by=?", admin);
        owner.update("delete from studio_provider_connection where id in (?,?)", primary, secondary);
        owner.update("delete from studio_admin_account where id=?", admin);
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
