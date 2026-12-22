package io.labs64.paymentgateway.idempotency;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.springframework.util.StreamUtils;

public class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

    private byte[] cachedBody;

    public CachedBodyHttpServletRequest(final HttpServletRequest request) {
        super(request);
    }

    public CachedBodyHttpServletRequest(final HttpServletRequest request, final byte[] cachedBody) {
        super(request);
        this.cachedBody = cachedBody;
    }

    public byte[] getCachedBody() {
        if (cachedBody == null) {
            throw new IllegalStateException("Request body has not been cached.");
        }
        return cachedBody.clone();
    }

    public void cacheBody() throws IOException {
        if (cachedBody == null) {
            cachedBody = StreamUtils.copyToByteArray(super.getInputStream());
        }
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        return cachedBody == null ? super.getInputStream() : new CachedBodyServletInputStream(cachedBody);
    }

    @Override
    public BufferedReader getReader() throws IOException {
        return new BufferedReader(new InputStreamReader(getInputStream(), charset()));
    }

    private Charset charset() {
        final String encoding = getCharacterEncoding();
        return encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
    }

    private static class CachedBodyServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream source;

        CachedBodyServletInputStream(final byte[] cachedBody) {
            this.source = new ByteArrayInputStream(cachedBody);
        }

        @Override
        public boolean isFinished() {
            return source.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(final ReadListener readListener) {
            throw new UnsupportedOperationException("Async request body reading is not supported.");
        }

        @Override
        public int read() {
            return source.read();
        }
    }
}
