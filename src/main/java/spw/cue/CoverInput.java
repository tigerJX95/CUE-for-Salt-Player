package spw.cue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import javax.imageio.stream.ImageInputStreamImpl;

// ImageIO seeks while probing headers and consumes PNG data in small chunks.
// Keep one window per open file. Library artwork already has a byte array.
final class CoverInput extends ImageInputStreamImpl {
    private final FileChannel file;
    private final byte[] data;
    private long start;
    private int count;

    CoverInput(Path path) throws IOException {
        data = new byte[64 * 1024];
        file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    CoverInput(byte[] bytes) {
        file = null;
        data = bytes;
        count = bytes.length;
    }

    @Override public long length() {
        if (file == null) return data.length;
        try {
            return file.size();
        } catch (IOException ignored) {
            return -1;
        }
    }

    private int offset() throws IOException {
        checkClosed();
        bitOffset = 0;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if (streamPos < start || streamPos - start >= count) {
            if (file == null) return -1;
            count = file.read(ByteBuffer.wrap(data), streamPos);
            start = streamPos;
            if (count <= 0) return -1;
        }
        return (int) (streamPos - start);
    }

    @Override public int read() throws IOException {
        int from = offset();
        if (from < 0) return -1;
        streamPos++;
        return data[from] & 255;
    }

    @Override public int read(byte[] dst, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, dst.length);
        if (len == 0) {
            checkClosed();
            return 0;
        }
        int from = offset();
        if (from < 0) return -1;
        int n = Math.min(count - from, len);
        System.arraycopy(data, from, dst, off, n);
        streamPos += n;
        return n;
    }

    @Override public void close() throws IOException {
        try {
            super.close();
        } finally {
            if (file != null) file.close();
        }
    }
}
