package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("release & user-api")
final class CommerceMusicController {
    @GetMapping(value = "/api/v1/generation/commerce/music/{track}", produces = "audio/mpeg")
    Resource preview(@PathVariable String track) {
        return switch (track) {
            case "bright", "tech", "premium", "warm" -> new ClassPathResource("commerce-music/" + track + ".mp3");
            default -> throw new ApiException(404, "COMMERCE_TRACK_NOT_FOUND", "未找到这首配乐");
        };
    }
}
