package de.champonthis.ghs.server.web;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Rejects request bodies larger than {@code ghs-server.maxRequestSize}
 * (default {@code 10MB}), a negative size disables the limit. Backups are not
 * limited, they are streamed to disk after the authorization.
 */
@Component
public class RequestSizeFilter extends OncePerRequestFilter {

	private final long maxRequestSize;

	public RequestSizeFilter(@Value("${ghs-server.maxRequestSize:10MB}") String maxRequestSize) {
		this.maxRequestSize = DataSize.parse(maxRequestSize.trim()).toBytes();
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return maxRequestSize < 0 || request.getServletPath().startsWith("/backup/");
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
			throws ServletException, IOException {
		if (request.getContentLengthLong() > maxRequestSize) {
			response.sendError(HttpStatus.CONTENT_TOO_LARGE.value());
			return;
		}
		// chunked bodies have no content length, they are counted while read
		filterChain.doFilter(new LimitedRequest(request, maxRequestSize), response);
	}

	private static class LimitedRequest extends HttpServletRequestWrapper {

		private final long limit;
		private ServletInputStream inputStream;

		LimitedRequest(HttpServletRequest request, long limit) {
			super(request);
			this.limit = limit;
		}

		@Override
		public ServletInputStream getInputStream() throws IOException {
			if (inputStream == null) {
				inputStream = new LimitedInputStream(super.getInputStream(), limit);
			}
			return inputStream;
		}
	}

	private static class LimitedInputStream extends ServletInputStream {

		private final ServletInputStream delegate;
		private final long limit;
		private long count = 0;

		LimitedInputStream(ServletInputStream delegate, long limit) {
			this.delegate = delegate;
			this.limit = limit;
		}

		@Override
		public int read() throws IOException {
			int value = delegate.read();
			if (value != -1) {
				count(1);
			}
			return value;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			int read = delegate.read(buffer, offset, length);
			if (read > 0) {
				count(read);
			}
			return read;
		}

		private void count(int read) {
			count += read;
			if (count > limit) {
				throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "request too large");
			}
		}

		@Override
		public boolean isFinished() {
			return delegate.isFinished();
		}

		@Override
		public boolean isReady() {
			return delegate.isReady();
		}

		@Override
		public void setReadListener(ReadListener readListener) {
			delegate.setReadListener(readListener);
		}
	}

}
