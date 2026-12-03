package de.champonthis.ghs.server.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

import de.champonthis.ghs.server.model.GameModel;

class RequiredTypeAdapterFactoryTests {

	private final Gson gson = new GsonConfig().gson();

	@Test
	void rejectsMissingRequiredFields() {
		GameModel game = new GameModel();
		assertThatThrownBy(() -> gson.toJson(game)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("revision is null");
	}

	@Test
	void rejectsNullItemsOfRequiredLists() {
		GameModel game = new GameModel();
		game.setRevision(1L);
		game.getFigures().add(null);
		assertThatThrownBy(() -> gson.toJson(game)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("figures has null item");
	}

	@Test
	void serializesValidModels() {
		GameModel game = new GameModel();
		game.setRevision(1L);
		assertThat(gson.fromJson(gson.toJson(game), GameModel.class).getRevision()).isEqualTo(1L);
	}
}
