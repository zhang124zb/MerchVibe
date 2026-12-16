package com.guangxu.studio.release;

import com.guangxu.studio.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;

public final class ReleaseCanvasVideoUpload {
    public static final String CONTENT_TYPE = "video/mp4";
    static final int MAX_BYTES = 25 * 1024 * 1024;
    private static final int FTYP = 0x66747970;
    private static final int QT = 0x71742020;
    private static final int MOOV = 0x6d6f6f76;
    private static final int MDAT = 0x6d646174;

    private ReleaseCanvasVideoUpload() {}

    public static boolean accepts(String header) {
        if (header == null) return false;
        try {
            return MediaType.valueOf(CONTENT_TYPE).includes(MediaType.parseMediaType(header));
        } catch (InvalidMediaTypeException invalid) {
            return false;
        }
    }

    public static byte[] read(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new ReleaseBoundary.RequestBodyTooLargeException();
        ByteBuffer data = ByteBuffer.wrap(bytes);
        boolean metadata = false;
        boolean payload = false;
        boolean first = true;
        while (data.remaining() >= 8) {
            int start = data.position();
            long size = Integer.toUnsignedLong(data.getInt());
            int type = data.getInt();
            if (size == 1L) {
                if (data.remaining() < 8) throw invalid();
                size = data.getLong();
            } else if (size == 0L) {
                size = data.limit() - start;
            }
            int headerSize = data.position() - start;
            if (size < headerSize || size > data.limit() - start) throw invalid();
            if (first && (type != FTYP || size < headerSize + 8 || data.getInt(data.position()) == QT)) throw invalid();
            first = false;
            metadata |= type == MOOV && size > headerSize;
            payload |= type == MDAT && size > headerSize;
            data.position(start + (int) size);
        }
        if (!metadata || !payload || data.hasRemaining()) throw invalid();
        return bytes;
    }

    private static ApiException invalid() {
        return new ApiException(400, "INVALID_CANVAS_VIDEO", "请选择可正常播放的 MP4 视频");
    }
}
