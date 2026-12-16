package com.guangxu.studio.release.provider;

import com.guangxu.studio.release.core.ReleaseJobs;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("release & worker")
final class ReleaseMediaCleanup {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseMediaCleanup.class);
    private final ReleaseJobs jobs;
    private final ReleaseMediaStore media;

    ReleaseMediaCleanup(ReleaseJobs jobs, ReleaseMediaStore media) {
        this.jobs = jobs;
        this.media = media;
    }

    @Scheduled(fixedDelayString = "${studio.release.media-cleanup-delay-ms:15000}")
    void cleanup() {
        final List<UUID> due;
        try {
            due = jobs.claimMediaCleanup();
        } catch (DataAccessException unavailable) {
            LOG.warn("Could not reserve expired result cleanup; the next pass will retry");
            return;
        }
        for (UUID id : due) {
            try {
                media.removePublished(id);
                jobs.completeMediaCleanup(id);
            } catch (IOException | DataAccessException unavailable) {
                LOG.warn("Result cleanup will retry: job={} error={}", id, unavailable.getClass().getSimpleName());
            }
        }
    }
}
