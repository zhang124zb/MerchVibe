package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseJobs;
import com.guangxu.studio.release.core.ReleaseJobs.PosterClaim;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

@Component
@Profile("release & worker")
final class ReleaseVideoPosterWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseVideoPosterWorker.class);
    private final ReleaseJobs jobs;
    private final ReleaseMediaStore media;
    private final VideoPosterExtractor extractor;
    private Instant retryExtractorAt = Instant.MIN;

    ReleaseVideoPosterWorker(ReleaseJobs jobs, ReleaseMediaStore media, VideoPosterExtractor extractor) {
        this.jobs = jobs;
        this.media = media;
        this.extractor = extractor;
    }

    @Scheduled(fixedDelayString = "${studio.release.video-poster-delay-ms:2000}", initialDelayString = "${studio.release.video-poster-delay-ms:2000}")
    void generatePoster() {
        if (Instant.now().isBefore(retryExtractorAt)) return;
        try {
            var claim = jobs.claimVideoPoster();
            if (claim.isPresent()) generatePoster(claim.get());
        } catch (DataAccessException | TransactionException unavailable) {
            LOG.warn("Video poster database work will retry");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void generatePoster(PosterClaim claim) throws InterruptedException {
        try {
            var source = media.posterSource(claim.id());
            var stage = media.stagePoster(claim.id());
            try {
                extractor.extract(source, stage);
                jobs.publishVideoPoster(claim, () -> media.publishPoster(claim.id(), stage));
            } finally {
                Files.deleteIfExists(stage);
            }
        } catch (VideoPosterExtractor.UnavailableException unavailable) {
            retryExtractorAt = Instant.now().plusSeconds(60);
            jobs.deferVideoPoster(claim);
            LOG.warn("FFmpeg is unavailable; video poster generation will retry");
        } catch (NoSuchFileException removed) {
            jobs.failVideoPoster(claim, true);
        } catch (IOException invalid) {
            jobs.failVideoPoster(claim, false);
            LOG.warn("Could not generate a poster for video task {} on attempt {}", claim.id(), claim.attempt());
        }
    }
}
