package de.champonthis.ghs.server.businesslogic;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import de.champonthis.ghs.server.entity.Game;
import de.champonthis.ghs.server.entity.GameCode;
import de.champonthis.ghs.server.entity.Setting;
import de.champonthis.ghs.server.model.GameModel;
import de.champonthis.ghs.server.model.Permissions;
import de.champonthis.ghs.server.model.Settings;
import de.champonthis.ghs.server.repository.GameCodeRepository;
import de.champonthis.ghs.server.repository.GameRepository;
import de.champonthis.ghs.server.repository.SettingRepository;

@Component
public class Manager implements SmartInitializingSingleton {

	private final Gson gson;
	private final GameRepository gameRepository;
	private final GameCodeRepository gameCodeRepository;
	private final SettingRepository settingRepository;
	private final boolean gameCodesDump;
	private final ConcurrentHashMap<Long, Object> gameLocks = new ConcurrentHashMap<>();
	private final Map<Long, String> gameCache;

	private static final List<String> SAME_STATE_IGNORED = List.of("revision", "revisionOffset", "playSeconds",
			"server", "serverPing");

	// far below 2^53, clients store revisions as javascript numbers and must still be able to increment them
	public static final long MAX_REVISION = 1L << 50;

	public Manager(
			@Value("${ghs-server.gameCodesDump:true}") boolean gameCodesDump,
			@Value("${ghs-server.gameCacheSize:50}") int gameCacheSize,
			Gson gson,
			GameRepository gameRepository,
			GameCodeRepository gameCodeRepository,
			SettingRepository settingRepository) {
		this.gson = gson;
		this.gameRepository = gameRepository;
		this.gameCodeRepository = gameCodeRepository;
		this.settingRepository = settingRepository;
		this.gameCodesDump = gameCodesDump;
		this.gameCache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
				return size() > gameCacheSize;
			}
		});
	}

	@Override
	public void afterSingletonsInstantiated() {
		if (gameCodesDump) {
			List<GameCode> gameCodes = gameCodes();
			if (gameCodes != null) {
				for (GameCode gameCode : gameCodes) {
					String code = gameCode.getGameCode();
					String jsonPath = gameCode.getJsonPath();
					if (jsonPath == null) {
						jsonPath = "[ALL]";
					}
					Long gameId = gameCode.getGameId();

					boolean game = gameRepository.existsById(gameId);
					boolean settings = settingRepository.existsById(gameId);

					if (!game) {
						System.err.println("NO GAME for GAMECODE '" + code + "' found!");
					} else {
						System.out.println(
								"\nGAMECODE '" + code + "' GRANTING '" + jsonPath + "' ON GAME '" + gameId
										+ (settings ? "' WITH SETTINGS" : "'") + "\n");
					}
				}
			}
		}
	}

	public List<GameCode> gameCodes() {
		try {
			return gameCodeRepository.findAll();
		} catch (Exception e) {
			System.err.println(e.getMessage());
		}
		return null;
	}

	public long countGameCodes() {
		return gameCodeRepository.count();
	}

	public static boolean validRevision(Long revision) {
		return revision != null && revision <= MAX_REVISION;
	}

	public boolean sameState(GameModel game, GameModel other) {
		JsonObject gameJson = gson.toJsonTree(game).getAsJsonObject();
		JsonObject otherJson = gson.toJsonTree(other).getAsJsonObject();
		SAME_STATE_IGNORED.forEach(key -> {
			gameJson.remove(key);
			otherJson.remove(key);
		});
		return gameJson.equals(otherJson);
	}

	// guards read-check-write of a game, concurrent updates with the same revision must not both be accepted
	public Object gameLock(long gameId) {
		return gameLocks.computeIfAbsent(gameId, id -> new Object());
	}

	// creates the game only once, even if several clients connect with a new code at the same time
	public synchronized Long createGameForCode(String code, GameModel gameModel) {
		Long gameId = getGameIdByGameCode(code);
		if (gameId != null) {
			return gameId;
		}
		if (gameModel.getRevision() == null) {
			gameModel.setRevision(-1L);
		}
		gameId = createGame(gameModel);
		createGameCode(code, gameId);
		return gameId;
	}

	public void createGameCode(String code, long gameId) {
		GameCode gameCode = new GameCode();
		gameCode.setGameCode(code);
		gameCode.setGameId(gameId);
		gameCodeRepository.save(gameCode);
	}

	public void saveGameCode(String code, String permissions, long gameId) {
		GameCode gameCode = new GameCode();
		gameCode.setGameCode(code);
		gameCode.setJsonPath(permissions);
		gameCode.setGameId(gameId);
		gameCodeRepository.save(gameCode);
	}

	public GameCode getGameCode(String code) {
		return gameCodeRepository.findById(code).orElse(null);
	}

	public Long getGameIdByGameCode(String code) {
		GameCode gameCode = getGameCode(code);
		return gameCode != null ? gameCode.getGameId() : null;
	}

	public Permissions getPermissionsByGameCode(String code) {
		return getPermissions(getGameCode(code));
	}

	// null for the root game code without restrictions
	public Permissions getPermissions(GameCode gameCode) {
		if (gameCode != null && StringUtils.hasText(gameCode.getJsonPath())) {
			return gson.fromJson(gameCode.getJsonPath(), Permissions.class);
		}
		return null;
	}

	// a new instance for each call, callers may modify it
	public GameModel getGame(long id) {
		String json = gameCache.get(id);

		if (json == null) {
			Game game = gameRepository.findById(id).orElse(null);
			if (game == null || !StringUtils.hasText(game.getGame())) {
				return null;
			}
			json = game.getGame();

			String cached = gameCache.putIfAbsent(id, json);
			if (cached != null) {
				json = cached;
			}
		}

		return gson.fromJson(json, GameModel.class);
	}

	public Long createGame(GameModel gameModel) {
		Game game = new Game();
		game.setGame(gson.toJson(gameModel));
		game = gameRepository.save(game);
		gameCache.put(game.getId(), game.getGame());
		return game.getId();
	}

	public void setGame(long id, GameModel gameModel) {
		String json = gson.toJson(gameModel);
		if (gameRepository.updateGame(id, json) > 0) {
			gameCache.put(id, json);
		}
	}

	public Settings getSettings(long gameId) {
		Setting setting = settingRepository.findById(gameId).orElse(null);

		if (setting != null && StringUtils.hasText(setting.getSettings())) {
			return gson.fromJson(setting.getSettings(), Settings.class);
		}

		return null;
	}

	public void createSettings(Settings settings, long gameId) {
		Setting setting = new Setting();
		setting.setSettings(gson.toJson(settings));
		setting.setGameId(gameId);
		settingRepository.save(setting);
	}

	public void setSettings(Settings settings, long gameId) {
		Setting setting = settingRepository.findById(gameId).orElse(null);

		if (settings != null && setting != null) {
			setting.setSettings(gson.toJson(settings));
			settingRepository.save(setting);
		}
	}

}
