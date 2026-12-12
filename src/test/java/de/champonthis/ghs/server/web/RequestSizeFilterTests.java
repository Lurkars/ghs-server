package de.champonthis.ghs.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.FilterChain;

class RequestSizeFilterTests {

	private static MockHttpServletRequest request(String body, boolean chunked) {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/game") {
			@Override
			public long getContentLengthLong() {
				return chunked ? -1 : super.getContentLengthLong();
			}
		};
		request.setContent(body.getBytes(StandardCharsets.UTF_8));
		return request;
	}

	private static final FilterChain READ_BODY = (request, response) -> request.getInputStream().readAllBytes();

	@Test
	void isUnlimitedWithNegativeSize() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		new RequestSizeFilter("-1").doFilter(request("x".repeat(4096), false), response, READ_BODY);
		assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
	}

	@Test
	void doesNotLimitBackups() throws Exception {
		MockHttpServletRequest request = request("x".repeat(2048), false);
		request.setRequestURI("/backup/ghs-autobackup.json");
		request.setServletPath("/backup/ghs-autobackup.json");
		MockHttpServletResponse response = new MockHttpServletResponse();
		new RequestSizeFilter("1KB").doFilter(request, response, READ_BODY);
		assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
	}

	@Test
	void acceptsRequestsWithinTheLimit() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		new RequestSizeFilter("1KB").doFilter(request("x".repeat(1024), true), response, READ_BODY);
		assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
	}

	@Test
	void rejectsTooLargeContentLength() throws Exception {
		MockHttpServletResponse response = new MockHttpServletResponse();
		new RequestSizeFilter("1KB").doFilter(request("x".repeat(1025), false), response, READ_BODY);
		assertThat(response.getStatus()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE.value());
	}

	@Test
	void rejectsTooLargeChunkedBody() {
		RequestSizeFilter filter = new RequestSizeFilter("1KB");
		assertThatThrownBy(
				() -> filter.doFilter(request("x".repeat(1025), true), new MockHttpServletResponse(), READ_BODY))
				.isInstanceOf(ResponseStatusException.class)
				.satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
						.isEqualTo(HttpStatus.CONTENT_TOO_LARGE));
	}

}
