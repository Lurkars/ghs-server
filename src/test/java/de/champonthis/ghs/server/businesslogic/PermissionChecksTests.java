package de.champonthis.ghs.server.businesslogic;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedList;

import org.junit.jupiter.api.Test;

import com.google.gson.Gson;

import de.champonthis.ghs.server.TestUtils;
import de.champonthis.ghs.server.model.GameCharacterModel;
import de.champonthis.ghs.server.model.GameModel;
import de.champonthis.ghs.server.model.GameMonsterEntityModel;
import de.champonthis.ghs.server.model.GameMonsterModel;
import de.champonthis.ghs.server.model.GameState;
import de.champonthis.ghs.server.model.Identifier;
import de.champonthis.ghs.server.model.LootType;
import de.champonthis.ghs.server.model.MonsterType;
import de.champonthis.ghs.server.model.Party;
import de.champonthis.ghs.server.model.Permissions;
import de.champonthis.ghs.server.model.SummonState;
import de.champonthis.ghs.server.util.GsonConfig;

class PermissionChecksTests {

	private final Gson gson = new GsonConfig().gson();

	private GameCharacterModel character(String name) {
		GameCharacterModel character = gson.fromJson(TestUtils.buildMinimalCharacter(), GameCharacterModel.class);
		character.setName(name);
		return character;
	}

	private GameMonsterModel monster(String name, boolean entity) {
		GameMonsterModel monster = new GameMonsterModel();
		monster.setName(name);
		monster.setEdition("gh");
		if (entity) {
			GameMonsterEntityModel monsterEntity = new GameMonsterEntityModel();
			monsterEntity.setType(MonsterType.NORMAL);
			monsterEntity.setSummon(SummonState.FALSE);
			monster.getEntities().add(monsterEntity);
		}
		return monster;
	}

	private GameModel game() {
		GameModel game = new GameModel();
		game.setRevision(1L);
		game.getCharacters().add(character("brute"));
		game.getCharacters().add(character("spellweaver"));
		game.getMonsters().add(monster("bandit-guard", true));
		game.getMonsters().add(monster("bandit-archer", false));
		return game;
	}

	private GameModel copy(GameModel game) {
		return gson.fromJson(gson.toJson(game), GameModel.class);
	}

	private Identifier identifier(String name) {
		Identifier identifier = new Identifier();
		identifier.setName(name);
		identifier.setEdition("gh");
		return identifier;
	}

	@Test
	void allowsChangesOfPermittedCharactersOnly() {
		Permissions permissions = new Permissions();
		permissions.setCharacter(new LinkedList<>());
		permissions.getCharacter().add(identifier("brute"));

		GameModel update = copy(game());
		update.getCharacters().getFirst().setHealth(3);
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isNull();

		update = copy(game());
		update.getCharacters().getLast().setHealth(3);
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isEqualTo("Permission(s) missing: characters");
	}

	@Test
	void allowsInitiativesOfAllCharactersOnStateChangeWithRoundPermission() {
		Permissions permissions = new Permissions();
		permissions.setRound(true);
		GameModel game = game();
		game.setState(GameState.DRAW);

		GameModel update = copy(game);
		update.setState(GameState.NEXT);
		update.getCharacters().forEach(character -> character.setInitiative(42));
		assertThat(PermissionChecks.check(permissions, game, update, gson)).isNull();

		// the check applies the allowed values to the stored game
		game = game();
		game.setState(GameState.DRAW);
		update = copy(game);
		update.getCharacters().forEach(character -> character.setInitiative(42));
		assertThat(PermissionChecks.check(permissions, game, update, gson)).isEqualTo("Permission(s) missing: characters");
	}

	@Test
	void ignoresDisplayStateOfOtherCharacters() {
		Permissions permissions = new Permissions();
		permissions.setCharacter(new LinkedList<>());
		permissions.getCharacter().add(identifier("brute"));
		permissions.setRound(true);
		GameModel game = game();
		game.setState(GameState.NEXT);
		game.getCharacters().getLast().setAttackModifierDeckVisible(true);
		game.getCharacters().getLast().setLootCardsVisible(true);

		// the client resets the display state of all characters on round end
		GameModel update = copy(game);
		update.setState(GameState.DRAW);
		update.getCharacters().forEach(character -> {
			character.setAttackModifierDeckVisible(false);
			character.setLootCardsVisible(false);
			character.setItemsVisible(true);
		});
		assertThat(PermissionChecks.check(permissions, game, update, gson)).isNull();
		// other characters keep the stored display state, the permitted one gets the update
		assertThat(update.getCharacters().getLast().isAttackModifierDeckVisible()).isTrue();
		assertThat(update.getCharacters().getLast().isItemsVisible()).isFalse();
		assertThat(update.getCharacters().getFirst().isItemsVisible()).isTrue();
	}

	@Test
	void ignoresOrderOfLootEntries() {
		Permissions permissions = new Permissions();
		permissions.setCharacters(true);
		permissions.setMonsters(true);
		GameModel game = game();
		game.setParty(gson.fromJson("{\"loot\":{\"money\":1,\"hide\":2,\"axenut\":3,\"lumber\":4}}", Party.class));

		GameModel update = copy(game);
		update.setParty(gson.fromJson("{\"loot\":{\"lumber\":4,\"axenut\":3,\"hide\":2,\"money\":1}}", Party.class));
		assertThat(PermissionChecks.check(permissions, game, update, gson)).isNull();

		update.getParty().getLoot().put(LootType.HIDE, 5);
		assertThat(PermissionChecks.check(permissions, game, update, gson)).isEqualTo("Permission(s) missing: party");
	}

	@Test
	void checksChangedAndRemovedMonsters() {
		Permissions permissions = new Permissions();

		GameModel update = copy(game());
		update.getMonsters().getFirst().setLevel(5);
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isEqualTo("Permission(s) missing: monsters");

		update = copy(game());
		update.getMonsters().removeFirst();
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isEqualTo("Permission(s) missing: monsters");

		// monsters without entities get removed automatically
		update = copy(game());
		update.getMonsters().removeLast();
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isNull();
	}

	@Test
	void rejectsForbiddenGameFields() {
		Permissions permissions = new Permissions();
		permissions.setCharacters(true);
		permissions.setMonsters(true);

		GameModel update = copy(game());
		update.setEdition("fh");
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isEqualTo("Permission(s) missing: scenario");

		update = copy(game());
		update.setLevel(4);
		assertThat(PermissionChecks.check(permissions, game(), update, gson)).isEqualTo("Permission(s) missing: level");

		update = copy(game());
		update.getAllyAttackModifierDeck().setCurrent(3);
		assertThat(PermissionChecks.check(permissions, game(), update, gson))
				.isEqualTo("Permission(s) missing: attackModifiers");

		assertThat(PermissionChecks.check(permissions, game(), copy(game()), gson)).isNull();
	}
}
