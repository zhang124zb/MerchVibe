package com.guangxu.studio.release.core;

import com.guangxu.studio.release.auth.ReleaseIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.guangxu.studio.release.core.ReleaseInput.id;

@RestController
@Profile("release & user-api")
@RequestMapping(ReleaseCanvasController.PATH + "/{projectId}/commerce")
class ReleaseCanvasCommerce {
    private final ReleaseIdentity identity;
    private final ReleaseJobs jobs;

    ReleaseCanvasCommerce(ReleaseIdentity identity, ReleaseJobs jobs) {
        this.identity = identity;
        this.jobs = jobs;
    }

    record QuoteRequest(String itemId, String sourceId, Integer mediaIndex, Map<String, Object> commerce) {}

    @PostMapping("/quotes")
    Map<String, Object> quote(HttpServletRequest request, @PathVariable String projectId, @RequestBody QuoteRequest input) {
        return jobs.quoteCommerce(identity.requireUser(request), id(projectId), id(input.itemId()),
            input.sourceId() == null ? null : id(input.sourceId()), input.mediaIndex(), input.commerce());
    }
}
