package com.guangxu.studio.release.core;

import com.guangxu.studio.ApiException;
import com.guangxu.studio.release.core.ReleaseAudioAssetStore.Asset;
import com.guangxu.studio.release.provider.AudioMediaProbe;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("release & user-api")
public class ReleaseProjectMusic {
    private final ReleaseAudioAssetStore assets;
    private final AudioMediaProbe probe;

    ReleaseProjectMusic(ReleaseAudioAssetStore assets, AudioMediaProbe probe) {
        this.assets = assets;
        this.probe = probe;
    }

    /** Stores audio from a file upload or music provider as a private, reusable project asset. */
    public Asset ingest(UUID owner, UUID project, byte[] bytes) {
        assets.requireProject(owner, project);
        if (bytes.length == 0 || bytes.length > ReleaseAudioAssetStore.MAX_MUSIC_BYTES) throw invalidMusic();
        byte[] fingerprint = fingerprint(bytes);
        var existing = assets.find(owner, project, "MUSIC", fingerprint);
        if (existing.isPresent()) return existing.orElseThrow();
        try {
            var audio = probe.uploadedMusic(bytes);
            return assets.saveMusic(owner, project, fingerprint, bytes, audio.contentType(), audio.durationMs());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ApiException(503, "AUDIO_UNAVAILABLE", "音频校验暂不可用，请稍后再试。");
        } catch (IOException decodeFailure) {
            throw invalidMusic();
        }
    }

    static byte[] fingerprint(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    static ApiException invalidMusic() {
        return new ApiException(400, "AUDIO_UPLOAD_INVALID", "请上传可播放的 MP3 或 WAV，单个文件最多 20 MiB、时长最多 10 分钟。");
    }
}
