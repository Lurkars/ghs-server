package de.champonthis.ghs.server.businesslogic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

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
}
