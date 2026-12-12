package de.champonthis.ghs.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import de.champonthis.ghs.server.businesslogic.AccessGuard;
import de.champonthis.ghs.server.controller.GameBackupController;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class BackupTests {

	private static final String TOKEN = "secret";

	private static Path backupFolder;

	@LocalServerPort
	private int port;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) throws IOException {
		backupFolder = Files.createTempDirectory("ghs-backup").resolve("backups");
		Files.createDirectories(backupFolder);
		registry.add("ghs-server.backup.path", () -> backupFolder.toString());
		registry.add("ghs-server.backup.authorization", () -> TOKEN);
	}

	private ResponseEntity<String> post(String rawPath) {
		return post(rawPath, TOKEN);
	}

	private ResponseEntity<String> post(String rawPath, String token) {
		RestClient restClient = RestClient.builder().defaultStatusHandler(status -> true, (request, response) -> {
		}).build();
		return restClient.post().uri(URI.create("http://localhost:" + port + rawPath))
				.contentType(MediaType.APPLICATION_JSON)
				.headers(headers -> {
					if (token != null) {
						headers.set(HttpHeaders.AUTHORIZATION, token);
					}
				}).body("{}").retrieve().toEntity(String.class);
	}

	@Test
	void backupIsStoredInFolder() throws IOException {
		ResponseEntity<String> resp = post("/backup/ghs-autobackup.json");
		assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(backupFolder.resolve("ghs-autobackup.json")).hasContent("{}");
		try (var files = Files.list(backupFolder)) {
			assertThat(files.map(file -> file.getFileName().toString())).noneMatch(name -> name.endsWith(".tmp"));
		}
	}

	@Test
	void backupOutsideOfFolderIsRejected() {
		ResponseEntity<String> resp = post("/backup/..%5Cevil.json");
		assertThat(resp.getStatusCode().is4xxClientError()).isTrue();
		assertThat(backupFolder.getParent().resolve("evil.json")).doesNotExist();
		assertThat(backupFolder.resolve("..\\evil.json")).doesNotExist();
	}

	@Test
	void backupWithoutValidTokenIsRejected() {
		assertThat(post("/backup/no-token.json", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		assertThat(post("/backup/wrong-token.json", "wrong").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		assertThat(backupFolder.resolve("no-token.json")).doesNotExist();
	}

	@Test
	void backupWithoutConfiguredTokenIsRejected() {
		GameBackupController controller = new GameBackupController(backupFolder.toString(), "",
				new AccessGuard(0, 10, 0));
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/backup/unprotected.json");
		request.setContent("{}".getBytes(StandardCharsets.UTF_8));
		assertThatThrownBy(() -> controller.storeBackup(null, "unprotected.json", request))
				.isInstanceOf(ResponseStatusException.class)
				.satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
		assertThat(backupFolder.resolve("unprotected.json")).doesNotExist();
	}
}
