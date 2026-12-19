package de.champonthis.ghs.server.businesslogic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientManagerTests {

	private ClientManager clientManager(String externalHost) {
		return new ClientManager(false, false, 8080, 8081, externalHost, false, false);
	}

	@Test
	void prefersTheExternalHost() {
		List<String> hosts = clientManager("ghs.example").getHosts();
		assertThat(hosts.get(0)).isEqualTo("ghs.example");
		assertThat(hosts.get(hosts.size() - 1)).isEqualTo("localhost");
		assertThat(hosts).doesNotHaveDuplicates();
	}

	@Test
	void doesNotDuplicateLocalhost() {
		assertThat(clientManager("localhost").getHosts()).containsOnlyOnce("localhost").doesNotHaveDuplicates();
	}

	@Test
	void endsWithLocalhost() {
		List<String> hosts = clientManager("").getHosts();
		assertThat(hosts).isNotEmpty().doesNotContain("").doesNotHaveDuplicates();
		assertThat(hosts.get(hosts.size() - 1)).isEqualTo("localhost");
	}

	private static ByteArrayInputStream zip(String... entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (String entry : entries) {
				zip.putNextEntry(new ZipEntry(entry));
				if (!entry.endsWith("/")) {
					zip.write(entry.getBytes(StandardCharsets.UTF_8));
				}
				zip.closeEntry();
			}
		}
		return new ByteArrayInputStream(bytes.toByteArray());
	}

	private File oldClient(Path folder) throws IOException {
		File client = folder.resolve("gloomhavensecretariat").toFile();
		client.mkdirs();
		Files.writeString(new File(client, "old.js").toPath(), "old");
		return client;
	}

	@Test
	void replacesTheClientAfterExtracting(@TempDir Path folder) throws IOException {
		File client = oldClient(folder);
		new ClientManager(false, false, 8080, 8081, "", true, false).installClient(zip("assets/", "assets/a.json", "index.html"),
				client);

		assertThat(new File(client, "old.js")).doesNotExist();
		assertThat(Files.readString(new File(client, "index.html").toPath())).isEqualTo("index.html");
		assertThat(Files.readString(new File(client, "assets/a.json").toPath())).isEqualTo("assets/a.json");
		assertThat(folder.toFile().list()).containsExactly("gloomhavensecretariat");
	}

	@Test
	void keepsTheOldClientIfTheDownloadFails(@TempDir Path folder) throws IOException {
		File client = oldClient(folder);
		ClientManager clientManager = new ClientManager(false, false, 8080, 8081, "", true, false);
		assertThatThrownBy(() -> clientManager.installClient(zip("index.html", "../evil.js"), client))
				.isInstanceOf(IOException.class);

		assertThat(Files.readString(new File(client, "old.js").toPath())).isEqualTo("old");
		assertThat(new File(client, "index.html")).doesNotExist();
		assertThat(folder.toFile().list()).containsExactly("gloomhavensecretariat");
	}
}
