package io.github.lightrag.storage.jdbc;

import java.io.IOException;
import java.io.Reader;
import java.util.Objects;

final class SurrogateBoundarySafeReader extends Reader {

    private final Reader delegate;
    private final char[] pending = new char[2];
    private int pendingIndex;
    private int pendingCount;
    private boolean closed;

    SurrogateBoundarySafeReader(Reader delegate) {
        this.delegate = Objects.requireNonNull(delegate, "reader");
    }

    @Override
    public int read(char[] buffer, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) {
            return 0;
        }
        if (closed) {
            throw new IOException("reader is closed");
        }
        int written = copyPending(buffer, offset, length);
        if (written == length) {
            return written;
        }
        int read = delegate.read(buffer, offset + written, length - written);
        if (read < 0) {
            return written > 0 ? written : -1;
        }
        written += read;
        if (length == 1) {
            return written;
        }
        while (written < length && Character.isHighSurrogate(buffer[offset + written - 1])) {
            int next = delegate.read();
            if (next < 0) {
                return written;
            }
            buffer[offset + written++] = (char) next;
        }
        if (written == length && Character.isHighSurrogate(buffer[offset + written - 1])) {
            int next = delegate.read();
            if (next >= 0) {
                if (Character.isLowSurrogate((char) next)) {
                    pending[0] = buffer[offset + written - 1];
                    pending[1] = (char) next;
                    pendingIndex = 0;
                    pendingCount = 2;
                    written--;
                } else {
                    pending[0] = (char) next;
                    pendingIndex = 0;
                    pendingCount = 1;
                }
            }
        }
        return written;
    }

    private int copyPending(char[] buffer, int offset, int length) {
        if (pendingCount == 0) {
            return 0;
        }
        int copied = Math.min(length, pendingCount - pendingIndex);
        System.arraycopy(pending, pendingIndex, buffer, offset, copied);
        pendingIndex += copied;
        if (pendingIndex == pendingCount) {
            pendingIndex = 0;
            pendingCount = 0;
        }
        return copied;
    }

    @Override
    public boolean ready() throws IOException {
        return pendingCount > pendingIndex || delegate.ready();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        delegate.close();
    }
}
