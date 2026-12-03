package de.champonthis.ghs.server.businesslogic.json;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Locale;

import org.junit.jupiter.api.Test;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import de.champonthis.ghs.server.model.CharacterProgress;
import de.champonthis.ghs.server.model.LootType;
import de.champonthis.ghs.server.model.Party;
import de.champonthis.ghs.server.model.ScenarioStats;
import de.champonthis.ghs.server.util.GsonConfig;

class LootMapAdapterTests {

	private final Gson gson = new GsonConfig().gson();

	@Test
	void readsLowerCaseLootTypesAndInvalidAmountsAsZero() {
		Party party = gson.fromJson("{\"loot\":{\"lumber\":3,\"random_item\":1,\"hide\":{}}}", Party.class);
		assertThat(party.getLoot()).containsEntry(LootType.LUMBER, 3).containsEntry(LootType.RANDOM_ITEM, 1)
				.containsEntry(LootType.HIDE, 0).hasSize(3);
	}

	@Test
	void writesLowerCaseLootTypes() {
		CharacterProgress progress = new CharacterProgress();
		progress.getLoot().put(LootType.METAL, 2);
		progress.getLoot().put(LootType.SNOWTHISTLE, null);
		JsonObject loot = JsonParser.parseString(gson.toJson(progress)).getAsJsonObject().getAsJsonObject("loot");
		assertThat(loot.get("metal").getAsInt()).isEqualTo(2);
		assertThat(loot.get("snowthistle").getAsInt()).isEqualTo(0);
	}

	@Test
	void roundTripsNestedLoot() {
		String json = "{\"loot\":{\"money\":5},\"summons\":{}}";
		ScenarioStats stats = gson.fromJson(json, ScenarioStats.class);
		assertThat(stats.getLoot()).containsEntry(LootType.MONEY, 5);
		ScenarioStats roundTrip = gson.fromJson(gson.toJson(stats), ScenarioStats.class);
		assertThat(roundTrip.getLoot()).isEqualTo(stats.getLoot());
	}

	@Test
	void readsNonNumericAmountsAsZero() {
		Party party = gson.fromJson("{\"loot\":{\"lumber\":\"abc\"}}", Party.class);
		assertThat(party.getLoot()).containsEntry(LootType.LUMBER, 0);
	}

	@Test
	void writesSameEntriesInSameOrder() {
		String forward = gson.toJson(gson.fromJson("{\"loot\":{\"money\":1,\"hide\":2,\"axenut\":3}}", Party.class));
		String reversed = gson.toJson(gson.fromJson("{\"loot\":{\"axenut\":3,\"hide\":2,\"money\":1}}", Party.class));
		assertThat(forward).isEqualTo(reversed);
	}

	@Test
	void readsAndWritesIndependentOfDefaultLocale() {
		Locale defaultLocale = Locale.getDefault();
		try {
			Locale.setDefault(Locale.forLanguageTag("tr-TR"));
			Party party = gson.fromJson("{\"loot\":{\"random_item\":1}}", Party.class);
			assertThat(party.getLoot()).containsEntry(LootType.RANDOM_ITEM, 1);
			JsonObject loot = JsonParser.parseString(gson.toJson(party)).getAsJsonObject().getAsJsonObject("loot");
			assertThat(loot.has("random_item")).isTrue();
		} finally {
			Locale.setDefault(defaultLocale);
		}
	}

	@Test
	void readsMissingAndNullLootAsEmpty() {
		assertThat(gson.fromJson("{}", Party.class).getLoot()).isEmpty();
		assertThat(gson.fromJson("{\"loot\":null}", Party.class).getLoot()).isEmpty();
	}
}
